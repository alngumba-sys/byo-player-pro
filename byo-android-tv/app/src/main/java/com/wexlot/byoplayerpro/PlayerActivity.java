package com.wexlot.byoplayerpro;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Build;
import android.util.Base64;
import android.view.PixelCopy;
import android.view.SurfaceView;
import java.io.ByteArrayOutputStream;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.ui.PlayerView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Native full-screen player for EVERYTHING on Android: live channels, movies, episodes, catch-up,
 * from Emby/Jellyfin, Xtream or any M3U playlist.
 *
 * "Plays like YouTube, never pauses":
 *  - deep buffer (VOD: up to 5 min ahead; live: sits ~20 s behind the edge as a safety runway)
 *  - adaptive quality: HLS/DASH sources with several variants are switched automatically by a
 *    conservative ABR (uses 70% of measured bandwidth, slow to go up, quick to go down)
 *  - if it still stalls, quality is capped down instead of pausing again
 *  - Emby/Jellyfin: extra server-made levels (1080p/720p/480p/360p) when the original is too heavy
 *  - automatic reconnect on network errors; live: rejoin the live edge when it falls behind
 * Result extras: status ("ok"|"ended"|"error"), posMs, durMs, chIndex.
 */
@OptIn(markerClass = UnstableApi.class)
public class PlayerActivity extends Activity {

    public static final String EXTRA_URL = "url", EXTRA_TITLE = "title", EXTRA_SUB = "sub", EXTRA_START = "startMs",
            EXTRA_QUALITIES = "qualities", EXTRA_LIVE = "live", EXTRA_CHANNELS = "channels", EXTRA_CH_INDEX = "chIndex", EXTRA_HEADERS = "headers", EXTRA_DRM = "drm", EXTRA_EPISODES = "episodes", EXTRA_META = "meta", EXTRA_GUARD = "guard", EXTRA_ORIG_BITRATE = "origBitrate";

    private static class Q { String label; String url; long bitrate; Q(String l, String u, long b){ label=l; url=u; bitrate=b; } }
    private static class Ch { String title, sub, url; JSONObject headers, drm; JSONArray quals; long bitrate; Ch(String t, String s, String u, JSONObject h, JSONObject d){ title=t; sub=s; url=u; headers=h; drm=d; } }
    // ClearKey protection for the current item: {type, keys:[{kid,key}] (hex), licenseUrl}
    private JSONObject baseDrm, curDrm;
    // Per-stream HTTP headers from the playlist (#EXTVLCOPT / #EXTHTTP / KODIPROP / url|User-Agent=...).
    private DefaultHttpDataSource.Factory http;
    private JSONObject baseHeaders;
    private static final String DEFAULT_UA = "BYOPlayerPro/3 (Linux; Android) ExoPlayer";

    private final List<Q> qualities = new ArrayList<>();   // Emby levels: [0]=original
    private final List<Ch> channels = new ArrayList<>();   // live zapping list
    // Series: the episodes that follow the one being played, so the player rolls on to the next one.
    private static class Ep { String title, sub, url; long startMs; Ep(String t, String s, String u, long st){ title=t; sub=s; url=u; startMs=st; } }
    private final List<Ep> nextEps = new ArrayList<>();
    // What's playing (for the pause info card): type, plot, poster, season/episode label, year.
    private JSONObject meta = new JSONObject();
    private final List<JSONObject> nextMeta = new ArrayList<>();
    private int epAdvanced = 0;          // how many episodes we've moved on from the one we were opened with
    private int qIndex = 0, chIndex = 0;
    private boolean live = false, autoQuality = true;
    private long capBitrate = Long.MAX_VALUE;               // ABR cap after stalls (any adaptive source)

    private ExoPlayer player;
    private DefaultTrackSelector selector;
    private DefaultBandwidthMeter meter;
    private StreamTuning.ContinuityLoadControl loadCtl;
    private TextView favBtn; private boolean favOn = false, favChanged = false;   // ★ Favourite (movie, or the series of an episode)
    private boolean slowNoteShown = false;
    private long lastStallAt = 0;              // last time playback stalled after it had started
    private boolean waitingNet = false;        // the internet dropped: waiting for it to come back
    private android.net.ConnectivityManager.NetworkCallback netCb;
    private PlayerView view;
    private View topBar;
    private TextView titleView, subView, errorText, qualityBtn;
    private ProgressBar spinner;
    private boolean finishing = false, everPlayed = false;
    private final List<Long> rebuffers = new ArrayList<>();
    private long lastSeekAt = 0, bufferingSince = 0, lastSwitchAt = 0;
    private int retries = 0;
    private final Handler h = new Handler(Looper.getMainLooper());

    private int ACC = 0x22DDE2, ACC2 = 0x2FD4E8, PBG = 0x0B1220;
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        hideSystemUi();

        Intent in = getIntent();
        // New look: the web side records the chosen look; the player follows it (amber on graphite).
        try { if ("c".equals(getSharedPreferences("byo_ui", MODE_PRIVATE).getString("look", ""))) { ACC = 0xFFB020; ACC2 = 0xFFB020; PBG = 0x17191D; lookC = isTvDevice(); } } catch (Exception ignored) {}
        try { String gj = in.getStringExtra(EXTRA_GUARD); if (gj != null) guard = new JSONObject(gj); } catch (Exception ignored) {}
        if (guard != null) h.postDelayed(accessCheck, 20000);
        String url = in.getStringExtra(EXTRA_URL);
        String title = in.getStringExtra(EXTRA_TITLE);
        String sub = in.getStringExtra(EXTRA_SUB);
        long startMs = in.getLongExtra(EXTRA_START, 0);
        live = in.getBooleanExtra(EXTRA_LIVE, false);
        qualities.add(new Q("Original", url, Long.MAX_VALUE));
        try { String qj = in.getStringExtra(EXTRA_QUALITIES);
            if (qj != null) { JSONArray a = new JSONArray(qj);
                for (int i = 0; i < a.length(); i++) { JSONObject o = a.getJSONObject(i);
                    qualities.add(new Q(o.optString("label"), o.optString("url"), o.optLong("bitrate"))); } }
        } catch (Exception ignored) {}
        // The page may know roughly how heavy the chosen file is (from its 4K/1080p/HD tag). If the
        // line measured last time can't carry it, open on the lightest copy that fits instead of
        // stalling first and dropping later; a faster line steps back up through upgradeCheck.
        try { long orig = in.getLongExtra(EXTRA_ORIG_BITRATE, 0);
            if (orig > 0) qualities.get(0).bitrate = orig;
            long bw = StreamTuning.savedBandwidth(this);
            if (orig > 0 && bw > 0 && qualities.size() > 1 && orig > bw * 0.8) {
                for (int i = 1; i < qualities.size(); i++) if (qualities.get(i).bitrate <= bw * 0.65) { qIndex = i; url = qualities.get(i).url; break; }
                if (qIndex == 0) { qIndex = qualities.size() - 1; url = qualities.get(qIndex).url; } }
        } catch (Exception ignored) {}
        try { String cj = in.getStringExtra(EXTRA_CHANNELS);
            if (cj != null) { JSONArray a = new JSONArray(cj);
                for (int i = 0; i < a.length(); i++) { JSONObject o = a.getJSONObject(i);
                    Ch ch = new Ch(o.optString("title"), o.optString("sub"), o.optString("url"), o.optJSONObject("headers"), o.optJSONObject("drm"));
                    ch.quals = o.optJSONArray("qualities"); ch.bitrate = o.optLong("bitrate", 0); channels.add(ch); } }
            chIndex = in.getIntExtra(EXTRA_CH_INDEX, 0);
        } catch (Exception ignored) {}

        try { String ej = in.getStringExtra(EXTRA_EPISODES);
            if (ej != null && !live) { JSONArray a = new JSONArray(ej);
                for (int i = 0; i < a.length(); i++) { JSONObject o = a.getJSONObject(i);
                    if (o.optString("url").length() > 0) { nextEps.add(new Ep(o.optString("title"), o.optString("sub"), o.optString("url"), o.optLong("startMs", 0))); JSONObject m = o.optJSONObject("meta"); nextMeta.add(m != null ? m : new JSONObject()); } } }
        } catch (Exception ignored) {}
        try { String mj = in.getStringExtra(EXTRA_META); if (mj != null && mj.length() > 2) meta = new JSONObject(mj); } catch (Exception ignored) {}
        try { allEps = meta.optJSONArray("allEps"); curEp = meta.optInt("curEp", -1); meta.remove("allEps"); if (allEps != null && (allEps.length() < 2 || curEp < 0)) allEps = null; } catch (Exception ignored) { allEps = null; }
        try { String dj = in.getStringExtra(EXTRA_DRM); if (dj != null && dj.length() > 2) baseDrm = new JSONObject(dj); } catch (Exception ignored) {}
        try { String hj = in.getStringExtra(EXTRA_HEADERS); if (hj != null && hj.length() > 2) baseHeaders = new JSONObject(hj); } catch (Exception ignored) {}
        buildUi(title, sub);

        // ---- engine ----
        http = new DefaultHttpDataSource.Factory()
                .setUserAgent(DEFAULT_UA)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15000)
                .setReadTimeoutMs(25000);
        DefaultMediaSourceFactory msf = new DefaultMediaSourceFactory(new DefaultDataSource.Factory(this, http));
        msf.setLoadErrorHandlingPolicy(new StreamTuning.ContinuityErrorPolicy());
        final androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider drmDefault = new androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider();
        drmDefault.setDrmHttpDataSourceFactory(http);
        msf.setDrmSessionManagerProvider(mediaItem -> {
            // ClearKey keys given in the playlist: answer the licence request locally.
            try {
                if (curDrm != null && "clearkey".equals(curDrm.optString("type")) && curDrm.optString("licenseUrl").isEmpty()) {
                    JSONArray ks = curDrm.optJSONArray("keys");
                    if (ks != null && ks.length() > 0) {
                        JSONArray out = new JSONArray();
                        for (int i = 0; i < ks.length(); i++) { JSONObject k = ks.getJSONObject(i);
                            out.put(new JSONObject().put("kty", "oct").put("kid", b64url(k.optString("kid"))).put("k", b64url(k.optString("key")))); }
                        byte[] resp = new JSONObject().put("keys", out).put("type", "temporary").toString().getBytes("UTF-8");
                        return new androidx.media3.exoplayer.drm.DefaultDrmSessionManager.Builder()
                                .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, androidx.media3.exoplayer.drm.FrameworkMediaDrm.DEFAULT_PROVIDER)
                                .build(new androidx.media3.exoplayer.drm.LocalMediaDrmCallback(resp));
                    }
                }
            } catch (Exception ignored) {}
            return drmDefault.get(mediaItem);
        });
        DefaultRenderersFactory rf = new DefaultRenderersFactory(this)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
                .setEnableDecoderFallback(true);
        // Buffer, ABR and segment-error rules live in StreamTuning (see the notes there for the numbers).
        loadCtl = StreamTuning.buildLoadControl(this, live);
        meter = StreamTuning.buildBandwidthMeter(this);
        selector = StreamTuning.buildTrackSelector(this);
        // The audio language picked last time is preferred whenever a stream offers it.
        try { String al = getSharedPreferences("byo_player", MODE_PRIVATE).getString("audioLang", ""); if (al.length() > 0) selector.setParameters(selector.buildUponParameters().setPreferredAudioLanguage(al)); } catch (Exception ignored) {}
        player = new ExoPlayer.Builder(this, rf)
                .setMediaSourceFactory(msf)
                .setLoadControl(loadCtl)
                .setBandwidthMeter(meter)
                .setTrackSelector(selector)
                .setSeekBackIncrementMs(10000)
                .setSeekForwardIncrementMs(10000)
                .build();
        player.setVideoScalingMode(C.VIDEO_SCALING_MODE_SCALE_TO_FIT);
        view.setPlayer(player);
        player.addListener(listener);

        watchNetwork();
        h.postDelayed(upgradeCheck, 10000);
        load(url, startMs);
    }

    // ---------------------------------------------------------------- playback

    private static String b64url(String hex) {
        try { hex = hex.replace("-", ""); byte[] b = new byte[hex.length() / 2];
            for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
            return android.util.Base64.encodeToString(b, android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP);
        } catch (Exception e) { return ""; }
    }

    private MediaItem item(String url) {
        MediaItem.Builder b = new MediaItem.Builder().setUri(Uri.parse(url));
        if (url != null && url.toLowerCase().contains(".mpd")) b.setMimeType(androidx.media3.common.MimeTypes.APPLICATION_MPD);
        if (curDrm != null && "clearkey".equals(curDrm.optString("type"))) {
            MediaItem.DrmConfiguration.Builder d = new MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID);
            String lic = curDrm.optString("licenseUrl");
            if (!lic.isEmpty()) d.setLicenseUri(lic);
            b.setDrmConfiguration(d.build());
        }
        if (live) b.setLiveConfiguration(new MediaItem.LiveConfiguration.Builder()
                .setTargetOffsetMs(20000).setMinOffsetMs(8000)
                .setMinPlaybackSpeed(0.97f).setMaxPlaybackSpeed(1.03f).build());
        return b.build();
    }

    private void applyHeaders(JSONObject hdr) {
        if (http == null) return;
        String ua = useBrowserUa ? browserUa() : DEFAULT_UA;
        java.util.Map<String, String> props = new java.util.HashMap<>();
        if (hdr != null) {
            java.util.Iterator<String> it = hdr.keys();
            while (it.hasNext()) { String k = it.next(); String v = hdr.optString(k, "");
                if (k == null || v == null || v.isEmpty()) continue;
                if (k.equalsIgnoreCase("User-Agent")) ua = v; else props.put(k, v); }
        }
        http.setUserAgent(ua);
        http.setDefaultRequestProperties(props);
    }

    private void load(String url, long posMs) {
        if (errorText != null) errorText.setVisibility(View.GONE);
        unavailableShown = false;
        h.removeCallbacks(startTimeout);   // no start deadline: slow channels (VPN, distant servers) get all the time they need, as before
        // Event channels ("... @ 10 Oct 11:00 AM") carry video only while the event is on; give those
        // 10 s instead of 25 s before saying so, since a dead one never comes up no matter how long we wait.
        h.removeCallbacks(slowHint); if (live) { String tn = titleView != null ? String.valueOf(titleView.getText()) : "";
            boolean ev = tn.matches("(?s).*@\\s*\\d{1,2}[ /.-]\\w{2,9}.*") || tn.matches("(?s).*@\\s*\\w{3,4}\\.?\\s+\\d{1,2}.*");
            h.postDelayed(slowHint, ev ? 10000 : 25000); }
        curDrm = (live && !channels.isEmpty() && chIndex < channels.size()) ? channels.get(chIndex).drm : baseDrm;
        applyHeaders(live && !channels.isEmpty() && chIndex < channels.size() && channels.get(chIndex).headers != null ? channels.get(chIndex).headers : (live && !channels.isEmpty() && chIndex < channels.size() ? null : baseHeaders));
        if (posMs > 0 && !live) player.setMediaItem(item(url), posMs); else player.setMediaItem(item(url));
        player.prepare();
        player.setPlayWhenReady(true);
    }

    private final Player.Listener listener = new Player.Listener() {
        @Override public void onPlaybackStateChanged(int state) {
            spinner.setVisibility(state == Player.STATE_BUFFERING ? View.VISIBLE : View.GONE);
            if (state == Player.STATE_BUFFERING && everPlayed && !live) { h.removeCallbacks(cushionTick); h.post(cushionTick); }
            else { h.removeCallbacks(cushionTick); if (cushionShown) { cushionShown = false; errorText.setVisibility(View.GONE); } }
            if (state == Player.STATE_READY) { everPlayed = true; retries = 0; if (waitingNet) { waitingNet = false; h.removeCallbacks(netPoll); } errorText.setVisibility(View.GONE); unavailableShown = false; bufferingSince = 0; h.removeCallbacks(stallCheck); h.removeCallbacks(startTimeout); h.removeCallbacks(slowHint); }
            if (state == Player.STATE_ENDED) { if (live) reconnect("Reconnecting…"); else if (epAdvanced < nextEps.size()) showUpNext(); else finishWith("ended"); }
            if (state == Player.STATE_BUFFERING && everPlayed) {
                long now = System.currentTimeMillis();
                if (now - lastSeekAt > 4000 && now - lastSwitchAt > 8000) {
                    rebuffers.add(now); bufferingSince = now; lastStallAt = now; if (loadCtl != null) { loadCtl.noteStall(); noteDeficit(); }
                    h.removeCallbacks(stallCheck); h.postDelayed(stallCheck, 5000);
                    int recent = 0; for (long t : rebuffers) if (now - t < 120000) recent++;
                    if (recent >= 2) stepDown();
                    // No lighter copy to switch to (most provider movies, episodes and many channels exist in one quality
                    // only): say so once, and let the player wait for a bigger head start so it then plays for longer.
                    if (recent >= 2 && !slowNoteShown && qualities.size() <= 1 && videoFormats().size() <= 1) {
                        slowNoteShown = true;
                        Toast.makeText(PlayerActivity.this, live ? "Your internet is slower than this channel needs. Waiting a little longer each time so it stops less often."
                                : "Your internet is slower than this video needs and there is no lighter copy. Building a bigger head start so it plays longer without stopping.", Toast.LENGTH_LONG).show();
                    }
                }
            }
        }
        @Override public void onIsPlayingChanged(boolean isPlaying) { }
        @Override public void onPlayWhenReadyChanged(boolean pwr, int reason) { h.post(() -> { if (!pwr && view != null) view.showController(); if (!pwr) cShow(); }); }
        @Override public void onPositionDiscontinuity(Player.PositionInfo o, Player.PositionInfo n, int reason) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) lastSeekAt = System.currentTimeMillis();
        }
        @Override public void onTracksChanged(Tracks tracks) { updateQualityLabel(); }
        @Override public void onPlayerError(PlaybackException error) {
            spinner.setVisibility(View.GONE);
            try { int hs0 = httpStatus(error); String u0 = curUrl();
                String host = ""; try { host = android.net.Uri.parse(u0).getHost(); } catch (Exception ignored) {}
                lastErr = error.getErrorCodeName().replace("ERROR_CODE_", "") + (hs0 > 0 ? " HTTP " + hs0 : "") + (host != null && !host.isEmpty() ? " @ " + host : ""); } catch (Exception ignored) {}
            // Live fell behind the playlist window → simply rejoin the live edge.
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                player.seekToDefaultPosition(); player.prepare(); return; }
            // Internet gone: don't burn retries or show an error. Wait for it to come back, then carry on.
            if (isNetworkError(error) && !online()) { waitForNetwork(); return; }
            // Emby: a level failed → try the next lighter one.
            if (qualities.size() > 1 && (qIndex > 0 || !everPlayed) && qIndex + 1 < qualities.size()) {
                switchTo(qIndex + 1, qIndex == 0 ? "Optimising stream" : "Trying a lighter stream"); return; }
            // Live channel that never started: only hand over to the web player when the stream format is
            // the problem (it has its own decoders). If the server refused it or isn't answering, the web
            // player would just sit on "Getting it ready…", so say so here and let the user change channel.
            // Live channel that never started. Many IPTV servers refuse unknown players (HTTP 4xx for an
            // "ExoPlayer" user agent), so first retry once as a normal browser; if it still won't open,
            // hand over to the app's web player (as before), which plays most of these channels.
            if (live && !everPlayed) {
                int hs = httpStatus(error);
                if (!useBrowserUa && hs >= 400 && hs < 500 && !hasCustomUa()) { useBrowserUa = true; retries = 0; reconnect(null); return; }
                // A clear refusal (4xx) won't change by retrying: move on straight away (alternates / web player).
                if (retries < 1 && !(hs >= 400 && hs < 500)) { reconnect(null); return; }
                finishWith("error"); return; }
            // Never started at all → let the web player try (its own recovery / transcode path).
            if (!everPlayed && retries >= 1) { finishWith("error"); return; }
            // Connection too slow for this quality: drop a level first, then retry at the same spot.
            if (isNetworkError(error) && everPlayed) stepDown();
            // Network blip → reconnect quietly at the same spot (up to 6 times), like a streaming app.
            if (retries < 6) { reconnect(null); return; }
            errorText.setText("This stream isn't responding right now.\nTap back to return" + (live ? ", or change channel." : "."));
            errorText.setVisibility(View.VISIBLE);
        }
    };

    private static boolean isFormatError(PlaybackException e) {
        int c = e.errorCode;
        return (c >= 3000 && c < 4000)   // parsing: container / manifest unsupported or malformed
            || (c >= 4000 && c < 5000);  // decoding: codec not supported on this TV
    }
    private int httpStatus(PlaybackException e) {
        Throwable t = e.getCause();
        while (t != null) {
            if (t instanceof androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)
                return ((androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) t).responseCode;
            t = t.getCause();
        }
        return 0;
    }
    // A clear "this channel isn't working" card instead of an endless spinner.
    private void showUnavailable(PlaybackException e) {
        spinner.setVisibility(View.GONE); h.removeCallbacks(startTimeout);
        String why;
        int code = e == null ? 0 : httpStatus(e);
        CharSequence ttl = titleView != null ? titleView.getText() : "";
        boolean geo = ttl != null && ttl.toString().contains("\u24BC");   // Ⓖ = marked geo-blocked by the playlist
        if (code == 403 || code == 451 || geo) why = "The provider is blocking it from your location" + (geo ? " (this channel is marked \u24BC, region-locked)." : ".");
        else if (code == 404 || code == 410) why = "Its stream link no longer works (the channel moved or went off air).";
        else if (code >= 500) why = "The channel's server is having problems right now.";
        else if (e == null) why = "It isn't sending any video.";
        else why = "It isn't responding.";
        errorText.setText("This channel isn't available right now.\n" + why + "\n\n" + (channels.size() > 1 ? "UP / DOWN for another channel  \u00B7  OK to try again  \u00B7  BACK to return" : "OK to try again  \u00B7  BACK to return"));
        errorText.setVisibility(View.VISIBLE);
        unavailableShown = true;
    }
    private boolean unavailableShown = false;
    // A live channel still not sending video after 25 s: say so (it keeps trying behind the card).
    // Event channels ("... @ 18 Oct 10:00 AM") only carry video while that event is on.
    private final Runnable slowHint = () -> {
        if (player == null || !live || everPlayed || finishing || unavailableShown) return;
        String t = titleView != null ? String.valueOf(titleView.getText()) : "", sb = subView != null ? String.valueOf(subView.getText()) : "";
        boolean event = t.matches("(?s).*@\\s*\\d{1,2}[ /.-]\\w{2,9}.*") || sb.toLowerCase().contains("event") || t.toLowerCase().contains("ppv");
        errorText.setText((event
                ? "This event channel isn't sending video.\nEvent channels only play while the event is live. Check the date and time in its name."
                : "This channel isn't sending video yet.\nIt may be off air right now, or the provider is slow.")
            + "\n\nStill trying\u2026  " + (channels.size() > 1 ? "UP / DOWN for another channel  \u00B7  BACK to return" : "BACK to return"));
        errorText.setVisibility(View.VISIBLE);
        unavailableShown = true;
    };
    // Support can disable this TV from the console: check every 20 s while playing and stop if it is.
    private JSONObject guard;
    private final Runnable accessCheck = new Runnable() { @Override public void run() {
        if (guard == null || finishing) return;
        final String base = guard.optString("url"), anon = guard.optString("anon"), key = guard.optString("key");
        new Thread(() -> {
            String state = "";
            try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(base + "/rest/v1/rpc/byo_device_flags").openConnection();
                c.setRequestMethod("POST"); c.setConnectTimeout(8000); c.setReadTimeout(8000); c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json"); c.setRequestProperty("apikey", anon); c.setRequestProperty("Authorization", "Bearer " + anon);
                c.getOutputStream().write(new JSONObject().put("p_device_key", key).toString().getBytes("UTF-8"));
                if (c.getResponseCode() == 200) {
                    java.io.InputStream is = c.getInputStream(); java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(); byte[] buf = new byte[2048]; int n;
                    while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
                    JSONObject f = new JSONObject(bo.toString("UTF-8")); JSONObject a = f.optJSONObject("access"); if (a != null) state = a.optString("state", "");
                }
            } catch (Exception ignored) {}
            final String st = state;
            h.post(() -> {
                if (finishing) return;
                if ("blocked".equals(st) || "ended".equals(st)) {
                    if (player != null) player.stop();
                    android.widget.Toast.makeText(PlayerActivity.this, "blocked".equals(st) ? "BYO Player has been paused on this TV." : "Your access has ended.", android.widget.Toast.LENGTH_LONG).show();
                    finishWith("paused");
                } else h.postDelayed(accessCheck, 20000);
            });
        }).start();
    } };
    // Live channel still not playing after 20 s of trying: tell the user (it keeps trying behind the card).
    private final Runnable startTimeout = () -> { if (player != null && live && !everPlayed && !finishing) finishWith("error"); };   // let the web player try
    // Sticky for this session: once a provider has needed a browser user agent, keep using it.
    private boolean useBrowserUa = false;   // per channel: reset whenever the channel changes
    private String browserUa() { try { return android.webkit.WebSettings.getDefaultUserAgent(this); } catch (Exception e) { return "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"; } }
    private boolean hasCustomUa() { JSONObject hd = (live && !channels.isEmpty() && chIndex < channels.size() && channels.get(chIndex).headers != null) ? channels.get(chIndex).headers : baseHeaders;
        if (hd == null) return false; java.util.Iterator<String> it = hd.keys(); while (it.hasNext()) if ("user-agent".equalsIgnoreCase(it.next())) return true; return false; }

    /** The stream in use: the quality level picked (live: the channel or one of its lighter copies). */
    private String curUrl() {
        if (!qualities.isEmpty() && qIndex > 0 && qIndex < qualities.size()) return qualities.get(qIndex).url;
        if (live && !channels.isEmpty() && chIndex < channels.size()) return channels.get(chIndex).url;
        return qualities.isEmpty() ? "" : qualities.get(qIndex).url;
    }

    private void reconnect(String msg) {
        retries++;
        // First attempt on a movie/episode is a soft retry: re-prepare the same item where it stopped. It
        // keeps the bandwidth estimate and track choice and is quicker than reloading from scratch.
        if (retries == 1 && !live && everPlayed && player != null && player.getPlaybackState() == Player.STATE_IDLE) {
            spinner.setVisibility(View.VISIBLE);
            h.postDelayed(() -> { if (player != null && player.getPlaybackState() == Player.STATE_IDLE) player.prepare(); }, 600);
            return; }
        final long pos = live ? 0 : Math.max(0, player.getCurrentPosition());
        spinner.setVisibility(View.VISIBLE);
        if (msg != null) Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
        h.postDelayed(() -> { if (player != null) { load(curUrl(), pos); } },
                Math.min(1000L * retries * retries, 8000L));
    }

    // ---------------------------------------------------------------- network fault recovery

    private static boolean isNetworkError(PlaybackException e) {
        int c = e.errorCode;
        return c >= 2000 && c < 3000;   // IO errors: no connection, timeouts, dropped downloads, HTTP errors
    }
    private boolean online() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            android.net.NetworkInfo ni = cm == null ? null : cm.getActiveNetworkInfo();
            return ni == null || ni.isConnected();   // unknown counts as online, so we never wait forever by mistake
        } catch (Exception e) { return true; }
    }
    private void waitForNetwork() {
        if (waitingNet) return;
        waitingNet = true;
        spinner.setVisibility(View.VISIBLE);
        errorText.setText("Waiting for your internet connection\u2026\nPlayback carries on by itself as soon as it's back.");
        errorText.setVisibility(View.VISIBLE);
        h.postDelayed(netPoll, 3000);   // backup in case the system callback doesn't fire on this TV
    }
    private void networkBack() {
        if (!waitingNet || finishing || player == null) return;
        waitingNet = false; retries = 0; h.removeCallbacks(netPoll);
        errorText.setVisibility(View.GONE);
        if (live) { load(curUrl(), 0); return; }
        if (player.getPlaybackState() == Player.STATE_IDLE) player.prepare(); else player.play();
    }
    private final Runnable netPoll = () -> { if (!waitingNet) return; if (online()) networkBack(); else h.postDelayed(this.netPoll, 3000); };
    private void watchNetwork() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return;
            netCb = new android.net.ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(android.net.Network n) { h.postDelayed(() -> networkBack(), 1500); }   // give DNS a moment
            };
            cm.registerNetworkCallback(new android.net.NetworkRequest.Builder()
                    .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), netCb);
        } catch (Exception ignored) { netCb = null; }
    }
    private void unwatchNetwork() {
        try { if (netCb != null) ((android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE)).unregisterNetworkCallback(netCb); } catch (Exception ignored) {}
        netCb = null;
    }

    /**
     * Step quality back UP once the connection has recovered (it used to stay lowered for the rest of
     * the title). Checked every 10 s, and only when all of these hold:
     *  - quality is on Auto and was lowered earlier,
     *  - no stall for 90 s (Emby server levels: 3 min, since that switch reloads the stream),
     *  - at least 20 s is buffered ahead,
     *  - 65% of the measured bandwidth covers the next level up with 20% to spare (30% for Emby).
     * One level at a time, so a short burst of speed can't push it straight back to the top.
     */
    private final Runnable upgradeCheck = new Runnable() { @Override public void run() {
        if (player == null || finishing) return;
        h.postDelayed(this, 10000);
        if (!autoQuality || !player.isPlaying() || waitingNet) return;
        long now = System.currentTimeMillis();
        long est = meter != null ? meter.getBitrateEstimate() : 0;
        long ahead = player.getTotalBufferedDuration();
        if (est <= 0 || ahead < 20000) return;
        if (qualities.size() > 1 && (qIndex > 1 || (live && qIndex == 1))) {   // Emby: back to the next server level (never straight to Original); live: back up to the channel's original too
            Q up = qualities.get(qIndex - 1);
            if (now - lastStallAt > 180000 && now - lastSwitchAt > 180000 && up.bitrate < Long.MAX_VALUE && est * 0.65 >= up.bitrate * 1.3)
                switchTo(qIndex - 1, "Quality improved to " + up.label);
            return;
        }
        if (capBitrate == Long.MAX_VALUE || now - lastStallAt < 90000 || now - lastSwitchAt < 90000) return;
        long next = Long.MAX_VALUE;                        // the next rendition above the current cap
        for (Format f : videoFormats()) if (f.bitrate > capBitrate && f.bitrate < next) next = f.bitrate;
        if (next == Long.MAX_VALUE) { capBitrate = Long.MAX_VALUE; }
        else if (est * 0.65 >= next * 1.2) {
            boolean top = true; for (Format f : videoFormats()) if (f.bitrate > next) top = false;
            capBitrate = top ? Long.MAX_VALUE : next;
        } else return;
        lastSwitchAt = now; if (loadCtl != null) loadCtl.reset();
        selector.setParameters(selector.buildUponParameters().setMaxVideoBitrate((int) Math.min(capBitrate, Integer.MAX_VALUE)));
    } };

    private boolean cushionShown = false;

    /** After a stall on a single-quality movie: work out how big a head start the line needs. */
    private void noteDeficit() {
        try {
            if (live || player == null || loadCtl == null || meter == null) return;
            long line = meter.getBitrateEstimate();
            Format vf = player.getVideoFormat(), af = player.getAudioFormat();
            long vb = (vf != null && vf.bitrate > 0 ? vf.bitrate : 0) + (af != null && af.bitrate > 0 ? af.bitrate : 0);
            long dur = player.getDuration();
            if (dur <= 0) return;
            loadCtl.noteDeficit(line, vb, Math.max(0, dur - player.getCurrentPosition()));
        } catch (Exception ignored) {}
    }

    /** While waiting after a stall, show real progress instead of a bare spinner. */
    private final Runnable cushionTick = new Runnable() { @Override public void run() {
        if (player == null || loadCtl == null || player.getPlaybackState() != Player.STATE_BUFFERING || live) return;
        long have = player.getTotalBufferedDuration(), need = loadCtl.resumeThresholdMs();
        if (need >= 12_000 && have < need) {
            int pct = (int) Math.min(99, have * 100 / Math.max(1, need));
            errorText.setText("Weak connection. Getting ahead so it plays without stopping.\n" + pct + "% ready  \u00B7  " + (have / 1000) + "s of " + (need / 1000) + "s");
            errorText.setVisibility(View.VISIBLE); cushionShown = true;
        }
        h.postDelayed(this, 1000);
    } };

    /** Single long stall (5 s) → act now rather than waiting for a second one. */
    private final Runnable stallCheck = () -> {
        if (player != null && player.getPlaybackState() == Player.STATE_BUFFERING && bufferingSince > 0) stepDown();
    };

    /** YouTube-style: step down to what the connection sustains instead of pausing again. */
    private void stepDown() {
        if (!autoQuality) return;
        long now = System.currentTimeMillis();
        if (now - lastSwitchAt < 15000) return;
        long est = meter != null ? meter.getBitrateEstimate() : 0;
        // (1) Emby/Jellyfin: server-made lighter levels
        if (qualities.size() > 1) {
            int target = -1;
            for (int i = Math.max(qIndex + 1, 1); i < qualities.size(); i++)
                if (est <= 0 || qualities.get(i).bitrate <= est * 0.65) { target = i; break; }
            if (target < 0) target = Math.min(qIndex + 1, qualities.size() - 1);
            if (target > qIndex) { rebuffers.clear(); switchTo(target, "Adjusted to " + qualities.get(target).label + " for smooth playback"); }
            return;
        }
        // (2) Any adaptive HLS/DASH playlist: cap the ABR below the current variant
        List<Format> v = videoFormats();
        if (v.size() > 1) {
            Format cur = player.getVideoFormat();
            long curBr = cur != null && cur.bitrate > 0 ? cur.bitrate : Long.MAX_VALUE;
            long cap = Math.min(curBr - 1, est > 0 ? (long) (est * 0.65) : curBr - 1);
            long lowest = Long.MAX_VALUE; for (Format f : v) if (f.bitrate > 0) lowest = Math.min(lowest, f.bitrate);
            if (lowest != Long.MAX_VALUE) cap = Math.max(cap, lowest);
            if (cap < capBitrate) {
                capBitrate = cap; lastSwitchAt = now; rebuffers.clear();
                selector.setParameters(selector.buildUponParameters().clearOverridesOfType(C.TRACK_TYPE_VIDEO).setMaxVideoBitrate((int) Math.min(cap, Integer.MAX_VALUE)));
                Toast.makeText(this, "Lowered quality for smooth playback", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void switchTo(int idx, String msg) {
        if (player == null || idx < 0 || idx >= qualities.size()) return;
        long pos = live ? 0 : Math.max(0, player.getCurrentPosition());
        qIndex = idx; lastSwitchAt = System.currentTimeMillis(); bufferingSince = 0;
        h.removeCallbacks(stallCheck);
        load(qualities.get(idx).url, pos);
        updateQualityLabel();
        if (msg != null) Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private void zap(int delta) {
        if (channels.size() < 2) return;
        switchTo((chIndex + delta + channels.size()) % channels.size());
    }

    private void switchTo(int idx) {
        if (idx != chIndex) prevCh = chIndex; chIndex = idx; cBrowse = -1; useBrowserUa = false; lastErr = "";
        Ch c = channels.get(chIndex);
        titleView.setText(c.title); subView.setText(c.sub); subView.setVisibility(c.sub.isEmpty() ? View.GONE : View.VISIBLE);
        everPlayed = false; retries = 0; capBitrate = Long.MAX_VALUE; rebuffers.clear(); lastStallAt = 0; slowNoteShown = false; if (loadCtl != null) loadCtl.reset();
        selector.setParameters(selector.buildUponParameters().clearOverridesOfType(C.TRACK_TYPE_VIDEO).setMaxVideoBitrate(Integer.MAX_VALUE));
        qualities.clear(); qualities.add(new Q("Original", c.url, c.bitrate > 0 ? c.bitrate : Long.MAX_VALUE)); qIndex = 0;
        try { if (c.quals != null) for (int i = 0; i < c.quals.length(); i++) { JSONObject q = c.quals.getJSONObject(i);
            qualities.add(new Q(q.optString("label"), q.optString("url"), q.optLong("bitrate"))); } } catch (Exception ignored) {}
        if (lookC && live && player != null) {
            // New look: drop the old channel at once (picture and connection), then open the one the highlight rests on.
            // Quick presses through the list only open the last one.
            try { player.stop(); player.clearMediaItems(); } catch (Exception ignored) {}
            if (errorText != null) errorText.setVisibility(View.GONE); unavailableShown = false;
            if (spinner != null) spinner.setVisibility(View.VISIBLE);
            h.removeCallbacks(zapLoad); h.postDelayed(zapLoad, 350);
        } else load(c.url, 0);
        view.showController(); cShow();
    }
    private final Runnable zapLoad = new Runnable() { @Override public void run() {
        if (finishing || player == null || channels.isEmpty() || chIndex < 0 || chIndex >= channels.size()) return;
        load(channels.get(chIndex).url, 0); } };

    // ---------------------------------------------------------------- quality menu

    private List<Format> videoFormats() {
        List<Format> out = new ArrayList<>();
        if (player == null) return out;
        for (Tracks.Group g : player.getCurrentTracks().getGroups())
            if (g.getType() == C.TRACK_TYPE_VIDEO) for (int i = 0; i < g.length; i++) if (g.isTrackSupported(i)) out.add(g.getTrackFormat(i));
        return out;
    }

    private void updateQualityLabel() {
        if (qualityBtn == null || player == null) return;
        List<Format> v = videoFormats();
        boolean show = qualities.size() > 1 || v.size() > 1;
        qualityBtn.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        String cur;
        if (qualities.size() > 1) cur = qualities.get(qIndex).label;
        else { Format f = player.getVideoFormat(); cur = f != null && f.height > 0 ? f.height + "p" : ""; }
        qualityBtn.setText(autoQuality ? ("Auto" + (cur.isEmpty() ? "" : " · " + cur)) : cur);
    }

    private void showQualityMenu() {
        if (qualities.size() > 1) {            // Emby/Jellyfin server levels
            final String[] items = new String[qualities.size() + 1];
            items[0] = "Auto (smooth, no pausing)";
            for (int i = 0; i < qualities.size(); i++) items[i + 1] = qualities.get(i).label + (i == 0 ? " (best picture)" : "");
            new AlertDialog.Builder(this).setTitle("Quality")
                    .setSingleChoiceItems(items, autoQuality ? 0 : qIndex + 1, (d, w) -> { d.dismiss();
                        if (w == 0) autoQuality = true; else { autoQuality = false; if (w - 1 != qIndex) switchTo(w - 1, null); }
                        updateQualityLabel(); hideSystemUi(); })
                    .show();
            return;
        }
        // Adaptive playlist variants
        final List<Tracks.Group> groups = new ArrayList<>(); final List<Integer> idx = new ArrayList<>(); final List<String> labels = new ArrayList<>();
        labels.add("Auto (smooth, no pausing)");
        for (Tracks.Group g : player.getCurrentTracks().getGroups()) if (g.getType() == C.TRACK_TYPE_VIDEO)
            for (int i = 0; i < g.length; i++) if (g.isTrackSupported(i)) { Format f = g.getTrackFormat(i);
                groups.add(g); idx.add(i);
                labels.add((f.height > 0 ? f.height + "p" : "Stream " + (i + 1)) + (f.bitrate > 0 ? String.format("  ·  %.1f Mbps", f.bitrate / 1e6) : "")); }
        new AlertDialog.Builder(this).setTitle("Quality")
                .setItems(labels.toArray(new String[0]), (d, w) -> {
                    if (w == 0) { autoQuality = true; capBitrate = Long.MAX_VALUE;
                        selector.setParameters(selector.buildUponParameters().clearOverridesOfType(C.TRACK_TYPE_VIDEO).setMaxVideoBitrate(Integer.MAX_VALUE)); }
                    else { autoQuality = false; Tracks.Group g = groups.get(w - 1);
                        selector.setParameters(selector.buildUponParameters().setMaxVideoBitrate(Integer.MAX_VALUE)
                                .setOverrideForType(new TrackSelectionOverride(g.getMediaTrackGroup(), idx.get(w - 1)))); }
                    updateQualityLabel(); hideSystemUi(); })
                .show();
    }

    // ---------------------------------------------------------------- UI

    private void buildUi(String title, String sub) {
        FrameLayout root = new FrameLayout(this);
        rootLayout = root;
        root.setBackgroundColor(Color.BLACK);
        view = new PlayerView(this);
        view.setShowSubtitleButton(true);
        view.setKeepContentOnPlayerReset(true);
        view.setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER);
        view.setControllerShowTimeoutMs(HIDE_MS);
        view.setControllerHideOnTouch(true);
        root.addView(view, new FrameLayout.LayoutParams(-1, -1));

        spinner = new ProgressBar(this);
        root.addView(spinner, new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER));
        errorText = new TextView(this);
        errorText.setTextColor(Color.WHITE); errorText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        errorText.setGravity(Gravity.CENTER); errorText.setPadding(dp(28), dp(22), dp(28), dp(22)); errorText.setVisibility(View.GONE);
        errorText.setLineSpacing(0, 1.2f);
        { GradientDrawable eb = new GradientDrawable(); eb.setColor((0xE6000000 | PBG)); eb.setCornerRadius(dp(18)); eb.setStroke(dp(1), (0x55000000 | ACC)); errorText.setBackground(eb); }
        { FrameLayout.LayoutParams elp = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER); elp.setMargins(dp(40), 0, dp(40), 0); root.addView(errorText, elp); }

        // Minimal top bar: back arrow, a single compact title badge, favourite icon - nothing else
        // competing for attention. Dark slate/navy glass instead of the plain black fade used before.
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL); bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(10), dp(12), dp(14), dp(16));
        bar.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{(0xB3000000 | PBG), PBG}));
        bar.addView(pill("‹", 30, v -> finishWith("ok"), false), new LinearLayout.LayoutParams(dp(44), dp(44)));
        LinearLayout texts = new LinearLayout(this); texts.setOrientation(LinearLayout.VERTICAL);
        titleView = new TextView(this); titleView.setText(title == null ? "" : title); titleView.setTextColor(Color.WHITE);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16); titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setMaxLines(1); titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(titleView);
        subView = new TextView(this); subView.setText(sub == null ? "" : sub); subView.setTextColor((0xFF000000 | ACC2));
        subView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12); subView.setVisibility(sub == null || sub.isEmpty() ? View.GONE : View.VISIBLE);
        texts.addView(subView);
        bar.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));
        if (live && channels.size() > 1) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2); lp.setMargins(0, 0, dp(8), 0);
            bar.addView(pill("▲ Ch", 13, v -> zap(-1), true), lp);
            bar.addView(pill("Ch ▼", 13, v -> zap(1), true), lp);
        }
        qualityBtn = pill("Auto", 13, v -> showQualityMenu(), true);
        qualityBtn.setVisibility(View.GONE);
        bar.addView(qualityBtn, new LinearLayout.LayoutParams(-2, -2));
        // Favourite: a single star icon on the far right, not a wide text pill - saved when the
        // player closes, so it shows under Favourites in Movies / Series.
        // Picture in picture (phones and tablets): keep watching in a small window over other apps.
        if (pipSupported()) {
            TextView pipBtn = pill("⧉", 20, v -> enterPip(), false);
            pipBtn.setContentDescription("Picture in picture");
            pipBtn.setPadding(dp(10), 0, dp(10), 0);
            bar.addView(pipBtn, new LinearLayout.LayoutParams(dp(44), dp(44)));
        }
        favBtn = pill("☆", 20, v -> toggleFav(), false);
        favBtn.setPadding(dp(10), 0, dp(10), 0);
        favBtn.setVisibility(meta != null && meta.optString("favKind").length() > 0 ? View.VISIBLE : View.GONE);
        favOn = meta != null && meta.optBoolean("fav", false); paintFav();
        bar.addView(favBtn, new LinearLayout.LayoutParams(dp(44), dp(44)));
        topBar = bar;
        root.addView(bar, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));
        seekFlash = new TextView(this); seekFlash.setTextColor(Color.WHITE); seekFlash.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        seekFlash.setTypeface(Typeface.DEFAULT_BOLD); seekFlash.setPadding(dp(18), dp(12), dp(18), dp(12)); seekFlash.setAlpha(0f);
        GradientDrawable sb = new GradientDrawable(); sb.setColor(0x99000000); sb.setCornerRadius(dp(28)); seekFlash.setBackground(sb);
        root.addView(seekFlash, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL | Gravity.START));
        // Paused state stays clean: no floating "now playing" card over the video — the thin bottom
        // bar (time + controls) and the slim top bar are the only UI, so the frame itself stays visible.
        setContentView(root);
        promoInit();
        addControlButtons();
        view.setControllerVisibilityListener((PlayerView.ControllerVisibilityListener) visibility -> {
            topBar.setVisibility(visibility); if (visibility != View.VISIBLE) hideSystemUi(); else armAutoHide(); });
        if (lookC) { try { buildC(); } catch (Exception ex) { lookC = false; cOv = null; try { view.setUseController(true); } catch (Exception ignored) {} } }
    }

    // ---- Extra controls inside the player bar (reachable with the remote) + a clear focus highlight ----
    private TextView displayBtn;
    private static final int[] RESIZE = { androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT, androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM, androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL };
    private static final String[] RESIZE_LABEL = { "Fit", "Fill screen", "Stretch" };
    private int resizeIdx = 0;
    private void addControlButtons() {
        try { resizeIdx = getSharedPreferences("byo_player", MODE_PRIVATE).getInt("resize", 0); if (resizeIdx < 0 || resizeIdx >= RESIZE.length) resizeIdx = 0; } catch (Exception ignored) {}
        view.setResizeMode(RESIZE[resizeIdx]);
        LinearLayout basic = view.findViewById(androidx.media3.ui.R.id.exo_basic_controls);
        if (basic != null) {
            String type = meta.optString("type", "");
            if (!live && ("episode".equals(type) || "movie".equals(type))) {
                boolean isEpisode = "episode".equals(type);
                // Icon only, same square size as the other player buttons (language/display/subtitle/settings/fullscreen)
                // so the row reads as one consistent set of controls instead of a wide text pill breaking the rhythm.
                TextView pick = ctrlPill("\u2630", v -> { if (isEpisode) { if (allEps != null) showEpisodes(); else finishWith("browse"); } else finishWith("browse"); });
                pick.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17); pick.setPadding(0, 0, 0, 0);
                pick.setContentDescription(isEpisode ? "Episodes" : "More movies");
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(ICON_DP(), ICON_DP()); plp.setMargins(dp(3), 0, dp(3), 0); plp.gravity = Gravity.CENTER_VERTICAL;
                basic.addView(pick, 0, plp);
            }
            // Next episode: its own button, so the remote can reach it without opening the episode list.
            if (!live && "episode".equals(type) && (!nextEps.isEmpty() || allEps != null)) {
                TextView nx = ctrlPill("\u23ED", v -> { if (epAdvanced < nextEps.size()) playNextEpisode(); else if (allEps != null) showEpisodes(); });
                nx.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17); nx.setPadding(0, 0, 0, 0); nx.setContentDescription("Next episode");
                focusNames.put(nx, "Next episode");
                LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(ICON_DP(), ICON_DP()); nlp.setMargins(dp(3), 0, dp(3), 0); nlp.gravity = Gravity.CENTER_VERTICAL;
                basic.addView(nx, 1, nlp);
            }
            // Audio language: globe icon; lists the languages this stream carries.
            android.widget.ImageButton langBtn = new android.widget.ImageButton(this);
            langBtn.setImageResource(R.drawable.ic_language); langBtn.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
            langBtn.setBackgroundColor(0); langBtn.setFocusable(true); langBtn.setContentDescription("Audio language");
            langBtn.setOnClickListener(v -> showAudioLanguages());
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(ICON_DP(), ICON_DP()); llp.setMargins(dp(3), 0, dp(3), 0); llp.gravity = Gravity.CENTER_VERTICAL;
            basic.addView(langBtn, (!live && ("episode".equals(type) || "movie".equals(type))) ? (("episode".equals(type) && (!nextEps.isEmpty() || allEps != null)) ? 2 : 1) : 0, llp);
            // Icon only (no "Fit" text), same round size as the other player buttons; the mode name shows when pressed.
            displayBtn = ctrlPill("\u26F6", v -> cycleResize());
            displayBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17); displayBtn.setPadding(0, 0, 0, 0);
            displayBtn.setContentDescription("Display: " + RESIZE_LABEL[resizeIdx]);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(ICON_DP(), ICON_DP()); dlp.setMargins(dp(3), 0, dp(3), 0); dlp.gravity = Gravity.CENTER_VERTICAL;
            basic.addView(displayBtn, dlp);
            // Media3's own icon buttons (subtitles / settings / fullscreen) to the same compact size,
            // and plain-English names for the focus label.
            int[] ids = { androidx.media3.ui.R.id.exo_subtitle, androidx.media3.ui.R.id.exo_settings, androidx.media3.ui.R.id.exo_fullscreen };
            String[] names = { "Subtitles", "Quality & speed", "Full screen" };
            for (int i = 0; i < ids.length; i++) { View b = view.findViewById(ids[i]); if (b == null) continue;
                android.view.ViewGroup.LayoutParams lp = b.getLayoutParams();
                if (lp != null) { lp.width = ICON_DP(); lp.height = ICON_DP(); b.setLayoutParams(lp); }
                if (b instanceof android.widget.ImageView) ((android.widget.ImageView) b).setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
                if (b.getContentDescription() == null || b.getContentDescription().length() == 0) b.setContentDescription(names[i]);
                focusNames.put(b, names[i]); }
        }
        // Declutter the center of the screen while paused: no full-screen dim scrim behind the
        // controls (the video frame itself should stay visible), no prev/next (not used for a
        // single movie/episode), and the bottom bar + its thin progress line get their own
        // dark-slate/navy glass treatment instead of inheriting the default black bar.
        View controlsBg = view.findViewById(androidx.media3.ui.R.id.exo_controls_background);
        if (controlsBg != null) controlsBg.setBackgroundColor(Color.TRANSPARENT);
        view.setShowPreviousButton(false);
        view.setShowNextButton(false);
        View bottomBar = view.findViewById(androidx.media3.ui.R.id.exo_bottom_bar);
        if (bottomBar != null) bottomBar.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{PBG, (0xE6000000 | PBG)}));
        androidx.media3.ui.DefaultTimeBar timeBar = view.findViewById(androidx.media3.ui.R.id.exo_progress);
        if (timeBar != null) {
            timeBar.setPlayedColor((0xFF000000 | ACC2)); timeBar.setScrubberColor((0xFF000000 | ACC2));
            timeBar.setBufferedColor((0x55000000 | ACC2)); timeBar.setUnplayedColor(0x33FFFFFF);
        }
        highlightFocus(view);
    }
    private TextView ctrlPill(String text, View.OnClickListener l) {
        TextView t = new TextView(this); t.setText(text); t.setTextColor(Color.WHITE); t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14); t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER); t.setPadding(dp(18), 0, dp(18), 0); t.setFocusable(true); t.setClickable(true); t.setOnClickListener(l); return t; }
    private void cycleResize() {
        resizeIdx = (resizeIdx + 1) % RESIZE.length; view.setResizeMode(RESIZE[resizeIdx]);
        if (displayBtn != null) displayBtn.setContentDescription("Display: " + RESIZE_LABEL[resizeIdx]);
        try { getSharedPreferences("byo_player", MODE_PRIVATE).edit().putInt("resize", resizeIdx).apply(); } catch (Exception ignored) {}
        Toast.makeText(this, "Display: " + RESIZE_LABEL[resizeIdx], Toast.LENGTH_SHORT).show(); armAutoHide();
    }
    // Every button in the player gets a bright cyan ring and a slight zoom when the remote is on it.
    private void highlightFocus(View v) {
        if (v instanceof android.view.ViewGroup) { android.view.ViewGroup g = (android.view.ViewGroup) v; for (int i = 0; i < g.getChildCount(); i++) highlightFocus(g.getChildAt(i)); }
        if (v == view || !v.isFocusable() || v instanceof android.view.SurfaceView || v instanceof android.view.TextureView) return;
        if (v instanceof androidx.media3.ui.DefaultTimeBar) return;
        android.graphics.drawable.StateListDrawable sl = new android.graphics.drawable.StateListDrawable();
        // Pill/circle ring drawn a few dp INSIDE the button's own bounds, so nothing around it can cut it off.
        GradientDrawable on = new GradientDrawable(); on.setColor((0x55000000 | ACC2)); on.setStroke(dp(3), (0xFF000000 | ACC2)); on.setCornerRadius(dp(999));
        GradientDrawable off = new GradientDrawable(); off.setColor(v instanceof TextView && v != displayBtn ? 0x33FFFFFF : 0x00000000); off.setCornerRadius(dp(999));
        int ins = dp(3);
        sl.addState(new int[]{ android.R.attr.state_focused }, new android.graphics.drawable.InsetDrawable(on, ins)); sl.addState(new int[]{}, new android.graphics.drawable.InsetDrawable(off, ins));
        v.setBackground(sl); v.setClipToOutline(false); v.setOutlineProvider(null); v.setScaleX(1f); v.setScaleY(1f);
        // round icon buttons: keep them square so the ring is a clean circle
        if (v instanceof android.widget.ImageButton) { int pd = dp(8); v.setPadding(pd, pd, pd, pd); }
        final View.OnFocusChangeListener prev = v.getOnFocusChangeListener();
        // No zoom: a zoomed button spills past the control bar and gets cut off top and bottom.
        // The ring is drawn inside the button's own bounds, and parents are told not to clip.
        for (android.view.ViewParent pp = v.getParent(); pp instanceof android.view.ViewGroup; pp = pp.getParent()) { ((android.view.ViewGroup) pp).setClipChildren(false); ((android.view.ViewGroup) pp).setClipToPadding(false); }
        v.setOnFocusChangeListener((vv, has) -> { if (prev != null) prev.onFocusChange(vv, has); if (has) armAutoHide(); showFocusHint(vv, has); });
    }
    // ---- Focus label: the control's name appears just above the bar while the remote is on it ----
    private int ICON_DP() { return dp(40); }
    private final java.util.Map<View, String> focusNames = new java.util.HashMap<>();
    private TextView focusHint;
    private final Runnable hideHint = () -> { if (focusHint != null) focusHint.animate().alpha(0f).setDuration(150).start(); };
    private void showFocusHint(View v, boolean has) {
        try {
            if (!has) { h.removeCallbacks(hideHint); h.postDelayed(hideHint, 120); return; }
            String name = focusNames.get(v);
            if (name == null && v.getContentDescription() != null) name = v.getContentDescription().toString();
            if (name == null && v instanceof TextView) { CharSequence t = ((TextView) v).getText(); if (t != null && t.length() > 0 && t.length() < 24 && Character.isLetter(t.charAt(0))) name = t.toString(); }
            if (name == null || name.isEmpty() || rootLayout == null) return;
            if (focusHint == null) {
                focusHint = new TextView(this); focusHint.setTextColor(Color.WHITE); focusHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14); focusHint.setTypeface(Typeface.DEFAULT_BOLD);
                focusHint.setPadding(dp(14), dp(7), dp(14), dp(7)); focusHint.setAlpha(0f);
                GradientDrawable bg = new GradientDrawable(); bg.setColor((0xE6000000 | PBG)); bg.setStroke(dp(1), 0x33FFFFFF); bg.setCornerRadius(dp(999)); focusHint.setBackground(bg);
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START); lp.bottomMargin = dp(96); lp.leftMargin = dp(24);
                rootLayout.addView(focusHint, lp);
            }
            focusHint.setText(name);
            // sit the label right above the focused control
            int[] loc = new int[2]; v.getLocationInWindow(loc); int[] rl = new int[2]; rootLayout.getLocationInWindow(rl);
            focusHint.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
            int x = loc[0] - rl[0] + v.getWidth() / 2 - focusHint.getMeasuredWidth() / 2;
            x = Math.max(dp(12), Math.min(x, rootLayout.getWidth() - focusHint.getMeasuredWidth() - dp(12)));
            FrameLayout.LayoutParams lp2 = (FrameLayout.LayoutParams) focusHint.getLayoutParams();
            lp2.leftMargin = x; lp2.bottomMargin = rootLayout.getHeight() - (loc[1] - rl[1]) + dp(8); focusHint.setLayoutParams(lp2);
            h.removeCallbacks(hideHint); focusHint.animate().alpha(1f).setDuration(120).start();
        } catch (Exception ignored) {}
    }
    // ---- Score alerts from the app (followed matches): a card in the top-right corner.
    //      OK on the remote switches to the match channel; BACK or a few seconds hides it.
    private static java.lang.ref.WeakReference<PlayerActivity> currentRef;
    public static PlayerActivity current() { return currentRef == null ? null : currentRef.get(); }
    /** True while this player is the screen in front. */
    public static boolean isOpen() { return current() != null; }
    private FrameLayout rootLayout;
    private LinearLayout alertBox;
    private String alertUrl, alertTitle;
    private final Runnable hideAlert = () -> { if (alertBox != null) alertBox.animate().alpha(0f).translationX(dp(40)).setDuration(220).withEndAction(() -> { if (alertBox != null) alertBox.setVisibility(View.GONE); }).start(); alertUrl = null; };
    private boolean alertShowing() { return alertBox != null && alertBox.getVisibility() == View.VISIBLE && alertUrl != null; }

    public void showAlert(String msg, String chName, String url) {
        if (rootLayout == null || isFinishing()) return;
        if (alertBox == null) {
            alertBox = new LinearLayout(this); alertBox.setOrientation(LinearLayout.VERTICAL);
            alertBox.setPadding(dp(18), dp(14), dp(18), dp(14));
            GradientDrawable bg = new GradientDrawable(); bg.setColor((0xEE000000 | PBG)); bg.setCornerRadius(dp(16)); bg.setStroke(dp(2), (0xFF000000 | ACC));
            alertBox.setBackground(bg); alertBox.setElevation(dp(12));
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(360), -2, Gravity.TOP | Gravity.END);
            lp.setMargins(0, dp(24), dp(24), 0);
            rootLayout.addView(alertBox, lp);
        }
        alertBox.removeAllViews();
        TextView t = new TextView(this); t.setTextColor(Color.WHITE); t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16); t.setTypeface(Typeface.DEFAULT_BOLD); t.setText(msg);
        alertBox.addView(t);
        boolean canWatch = url != null && url.startsWith("http");
        if (canWatch) {
            TextView w = new TextView(this); w.setTextColor((0xFF000000 | ACC)); w.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14); w.setTypeface(Typeface.DEFAULT_BOLD);
            w.setText("Press OK to watch" + (chName != null && !chName.isEmpty() ? " on " + chName : "")); w.setPadding(0, dp(8), 0, 0);
            alertBox.addView(w);
            alertBox.setOnClickListener(v -> watchAlert());
        } else alertBox.setOnClickListener(v -> h.post(hideAlert));
        alertUrl = canWatch ? url : ""; alertTitle = chName;
        alertBox.setVisibility(View.VISIBLE); alertBox.setAlpha(0f); alertBox.setTranslationX(dp(40));
        alertBox.animate().alpha(1f).translationX(0).setDuration(220).start();
        h.removeCallbacks(hideAlert); h.postDelayed(hideAlert, 12000);
    }

    // ---- Series auto-play: when an episode ends, count down and roll on to the next one.
    //      OK plays it now, BACK stops (returns to the app).
    private LinearLayout upNextBox;
    private TextView upNextCount;
    private int upNextSecs = 0;
    private final Runnable upNextTick = new Runnable() { public void run() {
        if (upNextBox == null || upNextBox.getVisibility() != View.VISIBLE) return;
        upNextSecs--;
        if (upNextSecs <= 0) { playNextEpisode(); return; }
        upNextCount.setText("Playing in " + upNextSecs + "s  ·  OK to play now  ·  BACK to stop");
        h.postDelayed(this, 1000);
    } };
    private boolean upNextShowing() { return upNextBox != null && upNextBox.getVisibility() == View.VISIBLE; }
    private void showUpNext() {
        if (rootLayout == null || isFinishing() || finishing) return;
        Ep n = nextEps.get(epAdvanced);
        if (upNextBox == null) {
            upNextBox = new LinearLayout(this); upNextBox.setOrientation(LinearLayout.VERTICAL);
            upNextBox.setPadding(dp(22), dp(16), dp(22), dp(16));
            GradientDrawable bg = new GradientDrawable(); bg.setColor((0xEE000000 | PBG)); bg.setCornerRadius(dp(16)); bg.setStroke(dp(2), (0xFF000000 | ACC));
            upNextBox.setBackground(bg); upNextBox.setElevation(dp(12));
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(440), -2, Gravity.BOTTOM | Gravity.END);
            lp.setMargins(0, 0, dp(32), dp(40));
            rootLayout.addView(upNextBox, lp);
            upNextBox.setOnClickListener(v -> playNextEpisode());
        }
        upNextBox.removeAllViews();
        TextView lab = new TextView(this); lab.setTextColor((0xFF000000 | ACC)); lab.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13); lab.setTypeface(Typeface.DEFAULT_BOLD); lab.setText("UP NEXT");
        TextView t = new TextView(this); t.setTextColor(Color.WHITE); t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18); t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setText(n.sub == null || n.sub.isEmpty() ? n.title : n.sub); t.setPadding(0, dp(4), 0, 0);
        TextView st = new TextView(this); st.setTextColor(0xCCFFFFFF); st.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14); st.setText(n.title == null ? "" : n.title);
        upNextCount = new TextView(this); upNextCount.setTextColor(0xCCFFFFFF); upNextCount.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14); upNextCount.setPadding(0, dp(10), 0, 0);
        upNextBox.addView(lab); upNextBox.addView(t); upNextBox.addView(st); upNextBox.addView(upNextCount);
        upNextSecs = 10; upNextCount.setText("Playing in 10s  ·  OK to play now  ·  BACK to stop");
        upNextBox.setVisibility(View.VISIBLE); upNextBox.setAlpha(0f); upNextBox.animate().alpha(1f).setDuration(220).start();
        if (view != null) view.hideController();
        h.removeCallbacks(upNextTick); h.postDelayed(upNextTick, 1000);
    }
    private void hideUpNext() { h.removeCallbacks(upNextTick); if (upNextBox != null) upNextBox.setVisibility(View.GONE); }
    private void playNextEpisode() {
        if (epAdvanced >= nextEps.size() || player == null || finishing) return;
        hideUpNext();
        Ep n = nextEps.get(epAdvanced); epAdvanced++;
        try { if (epAdvanced - 1 < nextMeta.size()) { meta = nextMeta.get(epAdvanced - 1); } } catch (Exception ignored) {}
        if (titleView != null) titleView.setText(n.title == null ? "" : n.title);
        if (subView != null) subView.setText(n.sub == null ? "" : n.sub);
        qualities.clear(); qualities.add(new Q("Original", n.url, Long.MAX_VALUE)); qIndex = 0;
        everPlayed = false; retries = 0; rebuffers.clear(); bufferingSince = 0;
        errorText.setVisibility(View.GONE);
        load(n.url, n.startMs);
    }

    private void watchAlert() {
        String url = alertUrl, name = alertTitle; h.removeCallbacks(hideAlert); hideAlert.run();
        if (url == null || url.isEmpty()) return;
        int idx = -1; for (int i = 0; i < channels.size(); i++) if (url.equals(channels.get(i).url)) { idx = i; break; }
        if (idx < 0) { channels.add(new Ch(name == null ? "Live" : name, "", url, null, null)); idx = channels.size() - 1; }
        live = true; switchTo(idx);
    }

    // ---- Controls fade away after a few seconds of playback, even on TVs where the
    //      built-in timer never fires (some TVs run accessibility services that keep it open).
    private static final int HIDE_MS = 3000;
    private final Runnable autoHide = new Runnable() { @Override public void run() {
        if (view == null) return;
        if (player != null && player.isPlaying() && view.isControllerFullyVisible()) view.hideController();
        else if (view.isControllerFullyVisible()) h.postDelayed(this, HIDE_MS);
    } };
    private void armAutoHide() { h.removeCallbacks(autoHide); h.postDelayed(autoHide, HIDE_MS); }

    // ---- Audio language picker ----
    private static String langName(Format f, int n) {
        String lang = f.language; String name = null;
        if (lang != null && lang.length() > 0 && !"und".equals(lang)) { try { String d = new java.util.Locale(lang).getDisplayLanguage(java.util.Locale.ENGLISH); if (d != null && d.length() > 0 && !d.equalsIgnoreCase(lang)) name = d; } catch (Exception ignored) {} if (name == null) name = lang.toUpperCase(java.util.Locale.ROOT); }
        if (f.label != null && f.label.trim().length() > 0 && (name == null || !f.label.toLowerCase(java.util.Locale.ROOT).contains(name.toLowerCase(java.util.Locale.ROOT)))) name = name == null ? f.label.trim() : name + " \u00B7 " + f.label.trim();
        if (name == null) name = "Audio " + n;
        if (f.channelCount >= 6) name += "  (5.1)"; else if (f.channelCount == 2) name += "  (Stereo)";
        return name;
    }
    private void showAudioLanguages() {
        if (player == null || rootLayout == null || finishing) return;
        final List<Tracks.Group> groups = new ArrayList<>(); final List<Integer> idx = new ArrayList<>(); final List<String> labels = new ArrayList<>(); int sel = -1;
        for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
            if (g.getType() != C.TRACK_TYPE_AUDIO) continue;
            for (int i = 0; i < g.length; i++) { if (!g.isTrackSupported(i)) continue;
                groups.add(g); idx.add(i); labels.add(langName(g.getTrackFormat(i), labels.size() + 1)); if (g.isTrackSelected(i)) sel = labels.size() - 1; }
        }
        if (labels.size() <= 1) { Toast.makeText(this, labels.isEmpty() ? "No audio tracks found yet" : "This only comes in one language: " + labels.get(0), Toast.LENGTH_LONG).show(); armAutoHide(); return; }
        hideEpisodes(); if (view != null) view.hideController();
        epPanel = new FrameLayout(this); epPanel.setBackgroundColor(0x99000000); epPanel.setClickable(true); epPanel.setOnClickListener(v -> hideEpisodes());
        LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setClickable(true);
        GradientDrawable bg = new GradientDrawable(); bg.setColor(0xF2101521); bg.setCornerRadius(dp(18)); box.setBackground(bg); box.setPadding(dp(22), dp(20), dp(22), dp(16));
        TextView head = new TextView(this); head.setText("Audio language"); head.setTextColor(Color.WHITE); head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20); head.setTypeface(Typeface.DEFAULT_BOLD); head.setPadding(dp(6), 0, 0, dp(10)); box.addView(head);
        android.widget.ScrollView sc = new android.widget.ScrollView(this); LinearLayout list = new LinearLayout(this); list.setOrientation(LinearLayout.VERTICAL); sc.addView(list);
        View focusMe = null;
        for (int k = 0; k < labels.size(); k++) {
            final int kk = k; boolean on = k == sel;
            TextView row = new TextView(this); row.setText((on ? "\u2713  " : "     ") + labels.get(k)); row.setTextColor(on ? (0xFF000000 | ACC2) : Color.WHITE); row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
            row.setTypeface(on ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT); row.setFocusable(true); row.setClickable(true); row.setPadding(dp(14), dp(12), dp(14), dp(12));
            android.graphics.drawable.StateListDrawable sl = new android.graphics.drawable.StateListDrawable();
            GradientDrawable fo = new GradientDrawable(); fo.setColor((0x55000000 | ACC2)); fo.setStroke(dp(2), (0xFF000000 | ACC2)); fo.setCornerRadius(dp(12));
            GradientDrawable no = new GradientDrawable(); no.setColor(0); no.setCornerRadius(dp(12));
            sl.addState(new int[]{ android.R.attr.state_focused }, fo); sl.addState(new int[]{}, no); row.setBackground(sl);
            row.setOnClickListener(v -> {
                try { Tracks.Group g = groups.get(kk); int ti = idx.get(kk);
                    selector.setParameters(selector.buildUponParameters().setOverrideForType(new TrackSelectionOverride(g.getMediaTrackGroup(), ti)));
                    String lang = g.getTrackFormat(ti).language;
                    if (lang != null && lang.length() > 0 && !"und".equals(lang)) getSharedPreferences("byo_player", MODE_PRIVATE).edit().putString("audioLang", lang).apply();
                    Toast.makeText(this, "Audio: " + labels.get(kk), Toast.LENGTH_SHORT).show();
                } catch (Exception ignored) {}
                hideEpisodes(); });
            list.addView(row, new LinearLayout.LayoutParams(-1, -2));
            if (on || focusMe == null) focusMe = row;
        }
        box.addView(sc, new LinearLayout.LayoutParams(-1, -2));
        TextView hint = new TextView(this); hint.setText("OK to choose  \u00B7  BACK to close"); hint.setTextColor(0xFF8C97AB); hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12); hint.setPadding(dp(6), dp(10), 0, 0); box.addView(hint);
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(Math.min(dm.widthPixels - dp(32), dp(420)), -2, Gravity.CENTER);
        epPanel.addView(box, blp); rootLayout.addView(epPanel, new FrameLayout.LayoutParams(-1, -1));
        final View f = focusMe; epPanel.post(() -> { if (f != null) f.requestFocus(); });
    }

    // ---- Episode list inside the player ----
    private JSONArray allEps = null; private int curEp = -1, pickIdx = -1;
    private FrameLayout epPanel = null;
    private boolean epPanelShowing() { return epPanel != null && epPanel.getVisibility() == View.VISIBLE; }
    private void hideEpisodes() { if (epPanel != null) { rootLayout.removeView(epPanel); epPanel = null; } }
    private void showEpisodes() {
        if (allEps == null || rootLayout == null || finishing) return;
        hideEpisodes(); if (view != null) view.hideController();
        final int now = Math.min(allEps.length() - 1, curEp + epAdvanced);
        epPanel = new FrameLayout(this); epPanel.setBackgroundColor(0x99000000); epPanel.setClickable(true);
        epPanel.setOnClickListener(v -> hideEpisodes());
        LinearLayout side = new LinearLayout(this); side.setOrientation(LinearLayout.VERTICAL); side.setClickable(true);
        GradientDrawable bg = new GradientDrawable(); bg.setColor(0xF2101521); side.setBackground(bg); side.setPadding(dp(22), dp(22), dp(22), dp(16));
        TextView head = new TextView(this); head.setText("Episodes"); head.setTextColor(Color.WHITE); head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22); head.setTypeface(Typeface.DEFAULT_BOLD);
        side.addView(head);
        String series = meta.optString("series", ""); if (series.length() > 0) { TextView sv = new TextView(this); sv.setText(series); sv.setTextColor(0xFFA9B4C8); sv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14); sv.setPadding(0, dp(2), 0, dp(12)); side.addView(sv); }
        android.widget.ScrollView sc = new android.widget.ScrollView(this); sc.setFillViewport(false); sc.setVerticalScrollBarEnabled(false);
        LinearLayout list = new LinearLayout(this); list.setOrientation(LinearLayout.VERTICAL); sc.addView(list);
        View focusMe = null; String lastSeason = null;
        for (int i = 0; i < allEps.length(); i++) {
            JSONObject o = allEps.optJSONObject(i); if (o == null) continue;
            String sn = o.optString("s", "");
            if (!sn.equals(lastSeason)) { lastSeason = sn; TextView sh = new TextView(this); sh.setText(sn.length() > 0 ? "SEASON " + sn : "EPISODES");
                sh.setTextColor((0xFF000000 | ACC2)); sh.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12); sh.setTypeface(Typeface.DEFAULT_BOLD); sh.setLetterSpacing(0.12f); sh.setPadding(dp(6), dp(14), 0, dp(6)); list.addView(sh); }
            final int idx = i; boolean isNow = i == now; double w = o.optDouble("w", 0);
            LinearLayout row = new LinearLayout(this); row.setOrientation(LinearLayout.VERTICAL); row.setFocusable(true); row.setClickable(true); row.setPadding(dp(14), dp(10), dp(14), dp(10));
            android.graphics.drawable.StateListDrawable sl = new android.graphics.drawable.StateListDrawable();
            GradientDrawable fo = new GradientDrawable(); fo.setColor((0x55000000 | ACC2)); fo.setStroke(dp(2), (0xFF000000 | ACC2)); fo.setCornerRadius(dp(12));
            GradientDrawable no = new GradientDrawable(); no.setColor(isNow ? (0x33000000 | ACC2) : 0x00000000); no.setCornerRadius(dp(12));
            sl.addState(new int[]{ android.R.attr.state_focused }, fo); sl.addState(new int[]{}, no); row.setBackground(sl);
            TextView t1 = new TextView(this); String tt = o.optString("t", "");
            t1.setText("E" + o.optString("n", String.valueOf(i + 1)) + (tt.length() > 0 ? "  \u00B7  " + tt : "")); t1.setTextColor(Color.WHITE); t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            t1.setTypeface(isNow ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT); t1.setMaxLines(1); t1.setEllipsize(android.text.TextUtils.TruncateAt.END); row.addView(t1);
            String st = isNow ? "\u25B6 Now playing" : (w >= 1 ? "\u2713 Watched" : (w > 0 ? Math.round(w * 100) + "% watched" : ""));
            if (st.length() > 0) { TextView t2 = new TextView(this); t2.setText(st); t2.setTextColor(isNow ? (0xFF000000 | ACC2) : 0xFF8C97AB); t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12); t2.setPadding(0, dp(2), 0, 0); row.addView(t2); }
            row.setOnClickListener(v -> { if (idx == now) { hideEpisodes(); return; } pickIdx = idx; hideEpisodes(); finishWith("pickEp"); });
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2); rlp.setMargins(0, dp(2), 0, dp(2)); list.addView(row, rlp);
            if (isNow) focusMe = row;
        }
        side.addView(sc, new LinearLayout.LayoutParams(-1, 0, 1f));
        TextView hint = new TextView(this); hint.setText("OK to play  \u00B7  BACK to keep watching"); hint.setTextColor(0xFF8C97AB); hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12); hint.setPadding(dp(6), dp(10), 0, 0); side.addView(hint);
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int pw = Math.min(dm.widthPixels, Math.max(dp(300), Math.min(dp(460), Math.round(dm.widthPixels * 0.42f))));
        epPanel.addView(side, new FrameLayout.LayoutParams(pw, -1, Gravity.END));
        rootLayout.addView(epPanel, new FrameLayout.LayoutParams(-1, -1));
        final View f = focusMe; final android.widget.ScrollView fsc = sc;
        epPanel.post(() -> { if (f != null) { f.requestFocus(); fsc.scrollTo(0, Math.max(0, f.getTop() - dp(120))); } else if (list.getChildCount() > 1) list.getChildAt(1).requestFocus(); });
    }

    private static boolean isInside(View v, View ancestor) {
        for (View q = v; q != null; q = (q.getParent() instanceof View) ? (View) q.getParent() : null) if (q == ancestor) return true;
        return false;
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int kc = e.getKeyCode();
        if ((pmOn || pmHeld) && pmKey(e)) return true;
        if (epPanelShowing()) {
            if (kc == KeyEvent.KEYCODE_BACK || kc == KeyEvent.KEYCODE_ESCAPE) { if (e.getAction() == KeyEvent.ACTION_UP) hideEpisodes(); return true; }
            if (kc == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE && e.getAction() == KeyEvent.ACTION_UP && player != null) { player.setPlayWhenReady(!player.getPlayWhenReady()); return true; }
            return super.dispatchKeyEvent(e);
        }
        if (upNextShowing()) {
            if (e.getAction() == KeyEvent.ACTION_UP) {
                if (kc == KeyEvent.KEYCODE_BACK) { hideUpNext(); finishWith("ended"); }
                else if (kc == KeyEvent.KEYCODE_DPAD_CENTER || kc == KeyEvent.KEYCODE_ENTER || kc == KeyEvent.KEYCODE_MEDIA_NEXT
                        || kc == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || kc == KeyEvent.KEYCODE_MEDIA_PLAY) playNextEpisode();
            }
            return true;
        }
        if (kc == KeyEvent.KEYCODE_MEDIA_NEXT && !live && epAdvanced < nextEps.size()) { if (e.getAction() == KeyEvent.ACTION_UP) playNextEpisode(); return true; }
        if (unavailableShown && !(lookC && cOv != null && live)) {
            boolean up = kc == KeyEvent.KEYCODE_DPAD_UP || kc == KeyEvent.KEYCODE_CHANNEL_UP, down = kc == KeyEvent.KEYCODE_DPAD_DOWN || kc == KeyEvent.KEYCODE_CHANNEL_DOWN;
            if (live && channels.size() > 1 && (up || down)) { if (e.getAction() == KeyEvent.ACTION_DOWN) zap(up ? -1 : 1); return true; }
            if (kc == KeyEvent.KEYCODE_DPAD_CENTER || kc == KeyEvent.KEYCODE_ENTER) {
                if (e.getAction() == KeyEvent.ACTION_UP) { retries = 0; everPlayed = false; spinner.setVisibility(View.VISIBLE);
                    load(live && !channels.isEmpty() ? channels.get(chIndex).url : qualities.get(qIndex).url, 0); }
                return true; }
        }
        if (alertShowing() && (kc == KeyEvent.KEYCODE_DPAD_CENTER || kc == KeyEvent.KEYCODE_ENTER || kc == KeyEvent.KEYCODE_BACK)) {
            if (e.getAction() == KeyEvent.ACTION_UP) {
                if (kc == KeyEvent.KEYCODE_BACK) { h.removeCallbacks(hideAlert); hideAlert.run(); }
                else if (!alertUrl.isEmpty()) watchAlert(); else hideAlert.run();
            }
            return true;
        }
        if (lookC && cOv != null) return cKey(e);
        // Remote, movies and episodes: Down from the play row lands on the long seek bar (Left/Right then scrub),
        // Down again reaches the button row, and Up walks back the same way. Without this the seek bar was skipped.
        if (e.getAction() == KeyEvent.ACTION_DOWN && !live && view != null && view.isControllerFullyVisible() && (kc == KeyEvent.KEYCODE_DPAD_UP || kc == KeyEvent.KEYCODE_DPAD_DOWN)) {
            View f = getCurrentFocus();
            View tb = view.findViewById(androidx.media3.ui.R.id.exo_progress);
            View basic = view.findViewById(androidx.media3.ui.R.id.exo_basic_controls);
            View centre = view.findViewById(androidx.media3.ui.R.id.exo_play_pause);
            boolean inTop = f != null && topBar != null && isInside(f, topBar);
            boolean onTb = f != null && tb != null && f == tb;
            boolean inBasic = f != null && basic != null && isInside(f, basic);
            if (tb != null && tb.getVisibility() == View.VISIBLE) {
                if (kc == KeyEvent.KEYCODE_DPAD_DOWN && !inTop && !onTb && !inBasic) { tb.requestFocus(); armAutoHide(); return true; }
                if (kc == KeyEvent.KEYCODE_DPAD_UP && inBasic) { tb.requestFocus(); armAutoHide(); return true; }
                if (kc == KeyEvent.KEYCODE_DPAD_UP && onTb && centre != null && centre.getVisibility() == View.VISIBLE) { centre.requestFocus(); armAutoHide(); return true; }
                if (kc == KeyEvent.KEYCODE_DPAD_DOWN && onTb && basic instanceof android.view.ViewGroup) {
                    android.view.ViewGroup bg = (android.view.ViewGroup) basic;
                    for (int i = 0; i < bg.getChildCount(); i++) { View c = bg.getChildAt(i); if (c.getVisibility() == View.VISIBLE && c.isFocusable()) { c.requestFocus(); armAutoHide(); return true; } }
                }
            }
        }
        // Remote: Up reaches the top bar (back, quality, favourite star); Down returns to the controls.
        if (e.getAction() == KeyEvent.ACTION_DOWN && topBar != null && view != null && (kc == KeyEvent.KEYCODE_DPAD_UP || kc == KeyEvent.KEYCODE_DPAD_DOWN)) {
            View f = getCurrentFocus(); boolean inBar = false;
            for (View q = f; q != null; q = (q.getParent() instanceof View) ? (View) q.getParent() : null) { if (q == topBar) { inBar = true; break; } }
            if (kc == KeyEvent.KEYCODE_DPAD_UP && !inBar && (!live || view.isControllerFullyVisible())) {
                if (!view.isControllerFullyVisible()) view.showController();
                View t = (favBtn != null && favBtn.getVisibility() == View.VISIBLE) ? favBtn : ((android.view.ViewGroup) topBar).getChildAt(0);
                if (t != null) { final View tt = t; tt.requestFocus(); view.post(() -> tt.requestFocus()); armAutoHide(); return true; }
            } else if (kc == KeyEvent.KEYCODE_DPAD_DOWN && inBar) {
                view.requestFocus(); armAutoHide(); return true;
            }
        }
        boolean r = super.dispatchKeyEvent(e);
        if (e.getAction() == KeyEvent.ACTION_DOWN && view != null && view.isControllerFullyVisible()) armAutoHide();
        return r;
    }


    // ---- Tap left / right side of the screen = rewind / forward 10 s (movies & episodes) ----
    private TextView seekFlash;
    private boolean sideGesture = false; private float downX, downY; private long downT;
    private int seekAccum = 0; private long lastSideTap = 0; private int lastSide = 0;
    private final Runnable hideFlash = () -> { if (seekFlash != null) seekFlash.animate().alpha(0f).setDuration(200).start(); seekAccum = 0; };

    private int sideOf(float x, float y) {
        View r = getWindow().getDecorView(); int w = r.getWidth(), hgt = r.getHeight(); if (w <= 0 || hgt <= 0) return 0;
        if (y < hgt * 0.16f || y > hgt * 0.80f) return 0;            // keep the top bar and the timeline / bottom buttons working
        if (x < w * 0.30f) return -1; if (x > w * 0.70f) return 1; return 0;
    }

    // Press and HOLD a side to scrub: the longer the finger stays down, the further it goes (released = one seek).
    private boolean holding = false; private int holdSide = 0; private long holdStart = 0; private double holdSecs = 0;
    private final Runnable holdTick = new Runnable() { public void run() {
        if (!sideGesture || player == null) return;
        holding = true;
        double held = (System.currentTimeMillis() - holdStart) / 1000.0;
        double rate = held < 2.5 ? 20 : (held < 5 ? 60 : 180);           // seconds of video per second held
        holdSecs += rate * 0.1;
        long cur = player.getCurrentPosition(), dur = player.getDuration();
        double maxBack = cur / 1000.0, maxFwd = (dur != C.TIME_UNSET && dur > 0) ? Math.max(0, (dur - cur - 1000) / 1000.0) : 36000;
        if (holdSide < 0 && holdSecs > maxBack) holdSecs = maxBack;
        if (holdSide > 0 && holdSecs > maxFwd) holdSecs = maxFwd;
        showFlash(holdSide, (long) holdSecs, true);
        h.postDelayed(this, 100);
    } };

    private String fmtSecs(long s) { long m = s / 60, r = s % 60; if (m >= 60) return (m / 60) + ":" + String.format("%02d:%02d", m % 60, r); return m > 0 ? (m + ":" + String.format("%02d", r)) : (s + "s"); }

    private void showFlash(int side, long secs, boolean hold) {
        if (seekFlash == null) return;
        String amt = fmtSecs(secs);
        seekFlash.setText(side < 0 ? ("\u23EA  " + (hold ? "-" : "") + amt) : ((hold ? "+" : "") + amt + "  \u23E9"));
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) seekFlash.getLayoutParams();
        lp.gravity = Gravity.CENTER_VERTICAL | (side < 0 ? Gravity.START : Gravity.END); lp.setMargins(dp(40), 0, dp(40), 0); seekFlash.setLayoutParams(lp);
        seekFlash.animate().cancel(); seekFlash.setAlpha(1f); seekFlash.setVisibility(View.VISIBLE);
        h.removeCallbacks(hideFlash); if (!hold) h.postDelayed(hideFlash, 700);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        if (view != null && view.isControllerFullyVisible()) armAutoHide();
        if (live || player == null) return super.dispatchTouchEvent(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                holdSide = sideOf(e.getX(), e.getY()); sideGesture = holdSide != 0;
                downX = e.getX(); downY = e.getY(); downT = System.currentTimeMillis();
                if (sideGesture) { holding = false; holdSecs = 0; holdStart = downT + 450; h.removeCallbacks(holdTick); h.postDelayed(holdTick, 450); return true; }
                break;
            case MotionEvent.ACTION_MOVE:
                if (sideGesture) return true;
                break;
            case MotionEvent.ACTION_UP:
                if (sideGesture) { sideGesture = false; h.removeCallbacks(holdTick);
                    if (holding) { holding = false;
                        long pos = player.getCurrentPosition() + (long) (holdSide * holdSecs * 1000), dur = player.getDuration();
                        if (pos < 0) pos = 0; if (dur != C.TIME_UNSET && dur > 0 && pos > dur - 1000) pos = dur - 1000;
                        player.seekTo(pos); lastSeekAt = System.currentTimeMillis(); h.removeCallbacks(hideFlash); h.postDelayed(hideFlash, 600);
                    } else {
                        boolean tap = Math.abs(e.getX() - downX) < dp(24) && Math.abs(e.getY() - downY) < dp(24);
                        if (tap) sideSeek(holdSide);
                    }
                    return true; }
                break;
            case MotionEvent.ACTION_CANCEL:
                if (sideGesture) { sideGesture = false; holding = false; h.removeCallbacks(holdTick); h.postDelayed(hideFlash, 200); return true; }
                break;
        }
        return super.dispatchTouchEvent(e);
    }

    private void sideSeek(int side) {
        if (side == 0 || player == null) return;
        long now = System.currentTimeMillis();
        if (side != lastSide || now - lastSideTap > 1200) seekAccum = 0;
        lastSide = side; lastSideTap = now; seekAccum += 10;
        long dur = player.getDuration(); long pos = player.getCurrentPosition() + side * 10000L;
        if (pos < 0) pos = 0; if (dur != C.TIME_UNSET && dur > 0 && pos > dur - 1000) pos = dur - 1000;
        player.seekTo(pos); lastSeekAt = now;
        showFlash(side, seekAccum, false);
    }

    private TextView pill(String text, int sp, View.OnClickListener l, boolean boxed) {
        TextView t = new TextView(this);
        t.setText(text); t.setTextColor(Color.WHITE); t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTypeface(Typeface.DEFAULT_BOLD); t.setGravity(Gravity.CENTER);
        if (boxed) { t.setPadding(dp(12), dp(7), dp(12), dp(7)); GradientDrawable b = new GradientDrawable(); b.setColor(0x33FFFFFF); b.setCornerRadius(dp(16)); t.setBackground(b); }
        else t.setPadding(dp(8), 0, dp(14), dp(4));
        t.setOnClickListener(l); t.setFocusable(true); t.setClickable(true);
        { // visible highlight when the remote lands on it
            android.graphics.drawable.StateListDrawable sl = new android.graphics.drawable.StateListDrawable();
            GradientDrawable fo = new GradientDrawable(); fo.setColor((0x66000000 | ACC)); fo.setCornerRadius(dp(16)); fo.setStroke(dp(2), (0xFF000000 | ACC));
            sl.addState(new int[]{android.R.attr.state_focused}, fo);
            android.graphics.drawable.Drawable base = t.getBackground();
            sl.addState(new int[]{}, base != null ? base : new android.graphics.drawable.ColorDrawable(0));
            t.setBackground(sl); }
        return t;
    }

    // ---------------------------------------------------------------- lifecycle

    private String lastErr = "";
    private void paintFav() { if (favBtn == null) return; favBtn.setText(favOn ? "\u2605" : "\u2606");
        favBtn.setContentDescription(favOn ? "In favourites" : "Add to favourites"); favBtn.setTextColor(favOn ? 0xFFF5C451 : Color.WHITE); }
    private void toggleFav() { favOn = !favOn; favChanged = true; paintFav();
        boolean ep = meta != null && "series".equals(meta.optString("favKind"));
        Toast.makeText(this, favOn ? (ep ? "Series added to favourites" : "Added to favourites") : "Removed from favourites", Toast.LENGTH_SHORT).show(); }

    private void finishWith(String status) {
        if (finishing) return;
        if ("error".equals(status) && lastErr.length() > 0) { try { MainActivity.noteIssue(this, "TV player could not open " + (titleView != null ? titleView.getText() : "") + ": " + lastErr); } catch (Exception ignored) {} }
        finishing = true;
        final Intent r = new Intent();
        r.putExtra("status", status);
        long pos = 0, dur = 0;
        if (player != null) { pos = Math.max(0, player.getCurrentPosition()); long d = player.getDuration(); dur = (d == C.TIME_UNSET || live) ? 0 : d; }
        r.putExtra("played", everPlayed); r.putExtra("fav", favChanged ? (favOn ? "1" : "0") : ""); r.putExtra("posMs", pos); r.putExtra("durMs", dur); r.putExtra("chIndex", chIndex); r.putExtra("epIndex", epAdvanced); r.putExtra("err", lastErr); r.putExtra("pick", pickIdx);
        // Movies/episodes: grab the frame we stopped on → "Continue watching" shows exactly where you are.
        if (!live && everPlayed && Build.VERSION.SDK_INT >= 24 && view != null && view.getVideoSurfaceView() instanceof SurfaceView
                && player != null && player.getVideoSize().width > 0) {
            try {
                int vw = player.getVideoSize().width, vh = player.getVideoSize().height;
                int w = 480, hgt = Math.max(1, Math.round(480f * vh / vw));
                final Bitmap bmp = Bitmap.createBitmap(w, hgt, Bitmap.Config.ARGB_8888);
                final boolean[] done = {false};
                final Runnable finishNow = () -> { if (done[0]) return; done[0] = true; setResult(RESULT_OK, r); finish(); };
                PixelCopy.request((SurfaceView) view.getVideoSurfaceView(), bmp, result -> {
                    if (result == PixelCopy.SUCCESS) {
                        try { ByteArrayOutputStream bo = new ByteArrayOutputStream();
                            bmp.compress(Bitmap.CompressFormat.JPEG, 68, bo);
                            r.putExtra("thumb", "data:image/jpeg;base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP));
                        } catch (Exception ignored) {}
                    }
                    finishNow.run();
                }, h);
                h.postDelayed(finishNow, 800);   // never hang on exit
                return;
            } catch (Exception ignored) {}
        }
        setResult(RESULT_OK, r);
        finish();
    }

    @Override public void onBackPressed() { if (epPanelShowing()) { hideEpisodes(); return; } if (upNextShowing()) { hideUpNext(); finishWith("ended"); return; } finishWith("ok"); }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (upNextShowing()) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_MEDIA_NEXT || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY) { playNextEpisode(); return true; }
            if (keyCode == KeyEvent.KEYCODE_BACK) { hideUpNext(); finishWith("ended"); return true; }
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_MEDIA_NEXT && !live && epAdvanced < nextEps.size()) { playNextEpisode(); return true; }
        if (unavailableShown && (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)) {
            retries = 0; everPlayed = false; spinner.setVisibility(View.VISIBLE);
            load(live && !channels.isEmpty() ? channels.get(chIndex).url : qualities.get(qIndex).url, 0); return true; }
        if (alertShowing()) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) { if (!alertUrl.isEmpty()) watchAlert(); else hideAlert.run(); return true; }
            if (keyCode == KeyEvent.KEYCODE_BACK) { h.removeCallbacks(hideAlert); hideAlert.run(); return true; }
        }
        if (keyCode == KeyEvent.KEYCODE_BACK) { finishWith("ok"); return true; }
        if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE && player != null) { player.setPlayWhenReady(!player.getPlayWhenReady()); return true; }
        if (live && (keyCode == KeyEvent.KEYCODE_CHANNEL_UP || (keyCode == KeyEvent.KEYCODE_DPAD_UP && !view.isControllerFullyVisible()))) { zap(-1); return true; }
        if (live && (keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN || (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && !view.isControllerFullyVisible()))) { zap(1); return true; }
        if (!view.isControllerFullyVisible() && (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)) { view.showController(); return true; }
        return super.onKeyDown(keyCode, event);
    }

    // ---- Picture in picture (phones and tablets only; TVs keep the full-screen player) ----
    private boolean inPip = false;
    private boolean isTvDevice() {
        try { android.app.UiModeManager um = (android.app.UiModeManager) getSystemService(UI_MODE_SERVICE);
            if (um != null && um.getCurrentModeType() == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION) return true; } catch (Exception ignored) {}
        try { if (getPackageManager().hasSystemFeature("android.software.leanback")) return true; } catch (Exception ignored) {}
        return false;
    }
    private boolean pipSupported() {
        if (Build.VERSION.SDK_INT < 26 || isTvDevice()) return false;
        try { return getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE); } catch (Exception e) { return false; }
    }
    @android.annotation.TargetApi(26)
    private android.app.PictureInPictureParams pipParams() {
        android.app.PictureInPictureParams.Builder b = new android.app.PictureInPictureParams.Builder();
        int w = 16, hh = 9;
        try { if (player != null && player.getVideoSize().width > 0 && player.getVideoSize().height > 0) { w = player.getVideoSize().width; hh = player.getVideoSize().height; } } catch (Exception ignored) {}
        float r = (float) w / hh; if (r > 2.39f) { w = 239; hh = 100; } else if (r < 0.42f) { w = 42; hh = 100; }
        b.setAspectRatio(new android.util.Rational(w, hh));
        if (Build.VERSION.SDK_INT >= 31) { b.setSeamlessResizeEnabled(true); b.setAutoEnterEnabled(everPlayed && player != null && player.getPlayWhenReady()); }
        return b.build();
    }
    @android.annotation.TargetApi(26)
    private void enterPip() {
        if (!pipSupported() || finishing) return;
        try { if (view != null) view.hideController(); enterPictureInPictureMode(pipParams()); }
        catch (Exception e) { Toast.makeText(this, "Picture in picture is not available on this device", Toast.LENGTH_SHORT).show(); }
    }
    // Home button or switching apps while something plays: carry on in a small window.
    @Override protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (pipSupported() && Build.VERSION.SDK_INT < 31 && player != null && player.isPlaying() && !finishing) enterPip();
    }
    @Override public void onPictureInPictureModeChanged(boolean isInPip, android.content.res.Configuration cfg) {
        super.onPictureInPictureModeChanged(isInPip, cfg);
        inPip = isInPip;
        if (view != null) { view.setUseController(!isInPip); if (isInPip) view.hideController(); }
        if (topBar != null) topBar.setVisibility(isInPip ? View.GONE : View.VISIBLE);
        if (!isInPip) hideSystemUi();
    }
    @Override protected void onStop() {
        super.onStop();
        // The small window was closed (swiped away or X): stop and hand back to the app.
        if (inPip && !isChangingConfigurations() && !finishing) finishWith("ok");
    }

    @Override protected void onPause() { if (current() == this) currentRef = null; super.onPause();
        boolean pip = Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode();
        if (player != null && !pip) player.pause();
        if (Build.VERSION.SDK_INT >= 31 && pipSupported() && !pip) { try { setPictureInPictureParams(pipParams()); } catch (Exception ignored) {} } }
    @Override protected void onResume() { super.onResume(); currentRef = new java.lang.ref.WeakReference<>(this); hideSystemUi(); if (player != null && everPlayed) player.play();
        if (Build.VERSION.SDK_INT >= 31 && pipSupported()) h.postDelayed(() -> { try { if (!finishing) setPictureInPictureParams(pipParams()); } catch (Exception ignored) {} }, 4000); }
    @Override protected void onDestroy() { pmCloseBig(); pmWebDrop(); if (current() == this) currentRef = null; h.removeCallbacksAndMessages(null); StreamTuning.saveBandwidth(this, meter); unwatchNetwork(); if (player != null) { player.release(); player = null; } super.onDestroy(); }

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    // ================================================================= New look player (Option C, TVs only)
    // With the new look switched on, the stock controller is replaced by this layer: a graphite panel along the
    // bottom with word buttons (movies and series: time line, Back 10 s / Play / Forward 10 s, Subtitles, Audio,
    // Speed, Episodes, Up next; live TV: channel name, Guide / Favourite / Subtitles / Audio / Multi-View /
    // Record reminder / Last channel, and a channel list on the left that Up and Down zap through).
    private boolean lookC = false;
    private FrameLayout cOv; private LinearLayout cBottom, cList, cNextRow; private CSeek cSeek;
    private TextView cClock, cTitle, cSubT, cTimeL, cTimeR, cPlay, cSubs, cAudio, cSpeed, cQual, cFav, cChName, cChMeta, cNow, cNextT, cLast;
    private View cDefault; private int prevCh = -1, cListFor = -2, cStartCh = -1, cSpeedIdx = 0, cBrowse = -1; private boolean cBtnMode = false;
    private static final float[] C_SPEEDS = { 1f, 1.25f, 1.5f, 2f, 0.75f };
    private static final int C_TXT = 0xFFF5F5F3, C_MUTE = 0xFFB3B6BC, C_AMB = 0xFFFFB020, C_DARK = 0xFF1D1300, C_TILE = 0xFF22252B, C_PANEL = 0xF21A1C20, C_LINE = 0xFF30343C;
    private GradientDrawable cBg(int color, int radiusDp) { GradientDrawable g = new GradientDrawable(); g.setColor(color); g.setCornerRadius(dp(radiusDp)); return g; }
    private TextView cText(String s, float sizeDp, int color, boolean bold) {
        TextView t = new TextView(this); t.setText(s == null ? "" : s); t.setTextColor(color); t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, sizeDp);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD); t.setMaxLines(1); t.setEllipsize(android.text.TextUtils.TruncateAt.END); t.setIncludeFontPadding(false); return t; }
    /** A word button: flat until the remote lands on it, then amber with dark text. */
    private TextView cBtn(String s, boolean boxed, View.OnClickListener l) {
        final TextView b = cText(s, 12f, C_TXT, true); b.setGravity(Gravity.CENTER); b.setPadding(dp(11), dp(8), dp(11), dp(8));
        final int rest = boxed ? C_TILE : 0x00000000; b.setBackground(cBg(rest, 6));
        b.setFocusable(true); b.setFocusableInTouchMode(false); b.setClickable(true);
        b.setOnClickListener(v -> { cArm(); try { l.onClick(v); } catch (Exception ignored) {} cTick.run(); });
        b.setOnFocusChangeListener((v, has) -> { b.setBackground(cBg(has ? C_AMB : rest, 6)); b.setTextColor(has ? C_DARK : C_TXT); });
        return b; }
    /** Margins already in real pixels, for the L-frame, which works in the stylesheet's own units. */
    private LinearLayout.LayoutParams cLpPx(int w, int hgt, float weight, int ml, int mt, int mr, int mb) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, hgt, weight); lp.setMargins(ml, mt, mr, mb); return lp; }
    private LinearLayout.LayoutParams cLp(int w, int hgt, float weight, int ml, int mt, int mr, int mb) { LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, hgt, weight); lp.setMargins(dp(ml), dp(mt), dp(mr), dp(mb)); return lp; }
    /** The time line: a thin track with an amber played part and a knob; Left and Right move 10 s when it has focus. */
    private class CSeek extends View {
        float frac = 0f; final android.graphics.Paint pt = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        CSeek(android.content.Context c) { super(c); setFocusable(true); setOnFocusChangeListener((v, has) -> invalidate()); }
        @Override protected void onDraw(android.graphics.Canvas cv) {
            float w = getWidth(), hh = getHeight(), cy = hh / 2f, th = dp(3), r = dp(isFocused() ? 8 : 6), x0 = r, x1 = w - r, x = x0 + (x1 - x0) * Math.max(0f, Math.min(1f, frac));
            pt.setStyle(android.graphics.Paint.Style.FILL);
            pt.setColor(C_LINE); cv.drawRoundRect(new android.graphics.RectF(x0, cy - th / 2f, x1, cy + th / 2f), th, th, pt);
            pt.setColor(C_AMB); cv.drawRoundRect(new android.graphics.RectF(x0, cy - th / 2f, x, cy + th / 2f), th, th, pt);
            cv.drawCircle(x, cy, r, pt);
            if (isFocused()) { pt.setStyle(android.graphics.Paint.Style.STROKE); pt.setStrokeWidth(dp(2)); pt.setColor(C_TXT); cv.drawCircle(x, cy, r + dp(2), pt); }
        }
    }
    private void buildC() {
        view.setUseController(false); if (topBar != null) topBar.setVisibility(View.GONE);
        cStartCh = chIndex;
        cOv = new FrameLayout(this);
        // ---- top row: Back, title, clock ----
        LinearLayout top = new LinearLayout(this); top.setOrientation(LinearLayout.HORIZONTAL); top.setGravity(Gravity.CENTER_VERTICAL); top.setPadding(dp(36), dp(22), dp(36), dp(30));
        top.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{ 0xCC0B0C0F, 0x000B0C0F }));
        cClock = cText("", 17f, C_TXT, true); cClock.setPadding(dp(11), dp(7), dp(11), dp(7)); cClock.setBackground(cBg(C_TILE, 6));
        if (!live) {
            top.addView(cBtn("Back", true, v -> finishWith("ok")), cLp(-2, -2, 0, 0, 0, 12, 0));
            LinearLayout tx = new LinearLayout(this); tx.setOrientation(LinearLayout.VERTICAL);
            cTitle = cText("", 20f, C_TXT, true); cSubT = cText("", 11.5f, C_MUTE, false); tx.addView(cTitle); tx.addView(cSubT, cLp(-2, -2, 0, 0, 2, 0, 0));
            top.addView(tx, cLp(0, -2, 1f, 0, 0, 16, 0));
        } else top.addView(new View(this), cLp(0, 1, 1f, 0, 0, 0, 0));
        top.addView(cClock, cLp(-2, -2, 0, 0, 0, 0, 0));
        cOv.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));
        // ---- live: the channel list on the left ----
        if (live && channels.size() > 1) {
            cList = new LinearLayout(this); cList.setOrientation(LinearLayout.VERTICAL); cList.setPadding(dp(8), dp(10), dp(8), dp(8)); cList.setBackground(cBg(C_PANEL, 10));
            FrameLayout.LayoutParams llp = new FrameLayout.LayoutParams(dp(246), -2, Gravity.TOP | Gravity.START); llp.setMargins(dp(36), dp(20), 0, 0); cOv.addView(cList, llp); cList.setFocusable(true); cList.setFocusableInTouchMode(true);
        }
        // ---- bottom panel ----
        cBottom = new LinearLayout(this); cBottom.setOrientation(LinearLayout.VERTICAL); cBottom.setBackgroundColor(C_PANEL); cBottom.setPadding(dp(36), dp(16), dp(36), dp(20));
        LinearLayout row = new LinearLayout(this); row.setOrientation(LinearLayout.HORIZONTAL); row.setGravity(Gravity.CENTER_VERTICAL);
        if (!live) {
            LinearLayout tl = new LinearLayout(this); tl.setOrientation(LinearLayout.HORIZONTAL); tl.setGravity(Gravity.CENTER_VERTICAL);
            cTimeL = cText("0:00", 16f, C_TXT, true); cTimeR = cText("", 16f, C_MUTE, true); cTimeR.setGravity(Gravity.END);
            cSeek = new CSeek(this);
            tl.addView(cTimeL, cLp(dp(66), -2, 0, 0, 0, 0, 0)); tl.addView(cSeek, cLp(0, dp(22), 1f, 0, 0, 0, 0)); tl.addView(cTimeR, cLp(dp(76), -2, 0, 0, 0, 0, 0));
            cBottom.addView(tl, cLp(-1, -2, 0, 0, 0, 0, 8));
            row.addView(cBtn("Back 10 s", false, v -> cSeekBy(-10000)), cLp(-2, -2, 0, 0, 0, 4, 0));
            cPlay = cBtn("Play", false, v -> { if (player != null) player.setPlayWhenReady(!player.getPlayWhenReady()); }); cPlay.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f); cPlay.setMinWidth(dp(72));
            row.addView(cPlay, cLp(-2, -2, 0, 0, 0, 4, 0)); cDefault = cPlay;
            row.addView(cBtn("Forward 10 s", false, v -> cSeekBy(10000)), cLp(-2, -2, 0, 0, 0, 0, 0));
            row.addView(new View(this), cLp(0, 1, 1f, 0, 0, 0, 0));
            cSubs = cBtn("Subtitles: Off", false, v -> cCycleSubs()); row.addView(cSubs, cLp(-2, -2, 0, 4, 0, 0, 0));
            cAudio = cBtn("Audio", false, v -> showAudioLanguages()); row.addView(cAudio, cLp(-2, -2, 0, 4, 0, 0, 0));
            cSpeed = cBtn("Speed: 1x", false, v -> { cSpeedIdx = (cSpeedIdx + 1) % C_SPEEDS.length; if (player != null) player.setPlaybackSpeed(C_SPEEDS[cSpeedIdx]); }); row.addView(cSpeed, cLp(-2, -2, 0, 4, 0, 0, 0));
            cQual = cBtn("Quality", false, v -> showQualityMenu()); cQual.setVisibility(View.GONE); row.addView(cQual, cLp(-2, -2, 0, 4, 0, 0, 0));
            String type = meta.optString("type", ""); final boolean isEp = "episode".equals(type);
            if (isEp || "movie".equals(type)) row.addView(cBtn(isEp ? "Episodes" : "More movies", false, v -> { if (isEp && allEps != null) showEpisodes(); else finishWith("browse"); }), cLp(-2, -2, 0, 4, 0, 0, 0));
            if (favBtn != null && favBtn.getVisibility() == View.VISIBLE) { cFav = cBtn("Favourite", false, v -> toggleFav()); row.addView(cFav, cLp(-2, -2, 0, 4, 0, 0, 0)); }
            cBottom.addView(row, cLp(-1, -2, 0, 0, 0, 0, 0));
            // Up next (series): the next episode and a button to play it now.
            cNextRow = new LinearLayout(this); cNextRow.setOrientation(LinearLayout.HORIZONTAL); cNextRow.setGravity(Gravity.CENTER_VERTICAL); cNextRow.setPadding(dp(12), dp(9), dp(11), dp(9)); cNextRow.setBackground(cBg(C_TILE, 8));
            LinearLayout nt = new LinearLayout(this); nt.setOrientation(LinearLayout.VERTICAL);
            TextView nk = cText("UP NEXT", 10f, C_MUTE, true); nk.setLetterSpacing(0.14f); cNextT = cText("", 14f, C_TXT, true); nt.addView(nk); nt.addView(cNextT, cLp(-2, -2, 0, 0, 3, 0, 0));
            cNextRow.addView(nt, cLp(0, -2, 1f, 0, 0, 12, 0));
            TextView pn = cBtn("Play next episode", false, v -> { if (epAdvanced < nextEps.size()) playNextEpisode(); }); pn.setBackground(cBg(0xFF17191D, 6));
            pn.setOnFocusChangeListener((v, has) -> { pn.setBackground(cBg(has ? C_AMB : 0xFF17191D, 6)); pn.setTextColor(has ? C_DARK : C_TXT); });
            cNextRow.addView(pn, cLp(-2, -2, 0, 0, 0, 0, 0)); cNextRow.setVisibility(View.GONE);
            cBottom.addView(cNextRow, cLp(-1, -2, 0, 0, 10, 0, 0));
        } else {
            LinearLayout nm = new LinearLayout(this); nm.setOrientation(LinearLayout.HORIZONTAL); nm.setGravity(Gravity.BOTTOM);
            cChName = cText("", 22f, C_TXT, true); cChMeta = cText("", 12f, C_MUTE, false);
            nm.addView(cChName, cLp(-2, -2, 0, 0, 0, 10, 0)); nm.addView(cChMeta, cLp(0, -2, 1f, 0, 0, 0, 2));
            cBottom.addView(nm, cLp(-1, -2, 0, 0, 0, 0, 0));
            cNow = cText("", 14f, C_TXT, false); cBottom.addView(cNow, cLp(-1, -2, 0, 0, 5, 0, 0));
            View line = new View(this); line.setBackgroundColor(C_LINE); cBottom.addView(line, cLp(-1, dp(2), 0, 0, 10, 0, 10));
            TextView g = cBtn("Guide", false, v -> finishWith("cguide")); row.addView(g, cLp(-2, -2, 0, 0, 0, 4, 0)); cDefault = g;
            if (favBtn != null && favBtn.getVisibility() == View.VISIBLE) { cFav = cBtn("Favourite", false, v -> toggleFav()); row.addView(cFav, cLp(-2, -2, 0, 0, 0, 4, 0)); }
            cSubs = cBtn("Subtitles: Off", false, v -> cCycleSubs()); row.addView(cSubs, cLp(-2, -2, 0, 0, 0, 4, 0));
            cAudio = cBtn("Audio", false, v -> showAudioLanguages()); row.addView(cAudio, cLp(-2, -2, 0, 0, 0, 4, 0));
            cQual = cBtn("Quality", false, v -> showQualityMenu()); cQual.setVisibility(View.GONE); row.addView(cQual, cLp(-2, -2, 0, 0, 0, 4, 0));
            row.addView(cBtn("Multi-View", false, v -> finishWith("cmulti")), cLp(-2, -2, 0, 0, 0, 4, 0));
            row.addView(cBtn("Record reminder", false, v -> finishWith("cremind")), cLp(-2, -2, 0, 0, 0, 4, 0));
            row.addView(new View(this), cLp(0, 1, 1f, 0, 0, 0, 0));
            cLast = cBtn("Last channel", false, v -> { if (prevCh >= 0 && prevCh < channels.size() && prevCh != chIndex) switchTo(prevCh); }); row.addView(cLast, cLp(-2, -2, 0, 0, 0, 0, 0));
            cBottom.addView(row, cLp(-1, -2, 0, 0, 0, 0, 0));
        }
        cOv.addView(cBottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        rootLayout.addView(cOv, 1, new FrameLayout.LayoutParams(-1, -1));   // above the picture, below the spinner, messages and pop-ups
        h.post(cTick); h.post(this::cShow);
    }
    private boolean cShown() { return cOv != null && cOv.getVisibility() == View.VISIBLE; }
    private void cShow() { if (!lookC || cOv == null) return; boolean was = cShown(); cOv.setVisibility(View.VISIBLE); if (!was) cTickNow();
        View f = getCurrentFocus();
        if (live && !cBtnMode && !epPanelShowing()) { if (cList != null) { if (f != cList) cList.requestFocus(); } else if (f != null && isInside(f, cOv)) f.clearFocus(); }
        else if ((f == null || !isInside(f, cOv)) && !epPanelShowing()) cFocusDefault();
        cArm(); }
    private int cSel() { return (live && cBrowse >= 0 && cBrowse < channels.size()) ? cBrowse : chIndex; }
    private void cBrowseReset() { cBrowse = -1; cBtnMode = false; }
    private void cFocusDefault() { final View d = (live && !cBtnMode && cList != null) ? cList : cDefault; if (d != null) { d.requestFocus(); d.post(d::requestFocus); } }
    private final Runnable cHide = new Runnable() { @Override public void run() {
        if (cOv == null || finishing) return;
        if (player != null && player.getPlayWhenReady() && !epPanelShowing() && !unavailableShown) { cOv.setVisibility(View.GONE); cBrowseReset(); hideSystemUi(); }
        else h.postDelayed(this, 4000); } };
    private void cArm() { h.removeCallbacks(cHide); h.postDelayed(cHide, live ? 6000 : 5000); }
    private void cSeekBy(long ms) { if (player == null || live) return; long d = player.getDuration(); long to = Math.max(0, player.getCurrentPosition() + ms); if (d > 0 && d != C.TIME_UNSET) to = Math.min(to, Math.max(0, d - 1000)); lastSeekAt = System.currentTimeMillis(); player.seekTo(to); cTickNow(); }
    private String cClockStr(long ms) { long s = Math.max(0, ms / 1000); return fmtSecs(s); }
    private void cCycleSubs() {
        if (player == null) return; List<Tracks.Group> tg = new ArrayList<>();
        for (Tracks.Group g : player.getCurrentTracks().getGroups()) if (g.getType() == C.TRACK_TYPE_TEXT && g.length > 0) tg.add(g);
        if (tg.isEmpty()) { Toast.makeText(this, "No subtitles come with this " + (live ? "channel" : "video"), Toast.LENGTH_SHORT).show(); return; }
        boolean off = player.getTrackSelectionParameters().disabledTrackTypes.contains(C.TRACK_TYPE_TEXT); int cur = -1;
        if (!off) for (int i = 0; i < tg.size(); i++) if (tg.get(i).isSelected()) { cur = i; break; }
        int nx = cur + 1;
        androidx.media3.common.TrackSelectionParameters.Builder b = player.getTrackSelectionParameters().buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT);
        if (nx >= tg.size()) b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true);
        else b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).setOverrideForType(new TrackSelectionOverride(tg.get(nx).getMediaTrackGroup(), 0));
        player.setTrackSelectionParameters(b.build());
    }
    private String cShortLang(Format f, String fallback) {
        try { String lang = f.language; if (lang != null && lang.length() > 0 && !"und".equals(lang)) { String d = new java.util.Locale(lang).getDisplayLanguage(java.util.Locale.ENGLISH); if (d != null && d.length() > 0) return d.equalsIgnoreCase(lang) ? lang.toUpperCase(java.util.Locale.ROOT) : d; }
            if (f.label != null && f.label.trim().length() > 0) return f.label.trim(); } catch (Exception ignored) {}
        return fallback; }
    private void cTickNow() { h.removeCallbacks(cTick); cTick.run(); }
    private final Runnable cTick = new Runnable() { @Override public void run() {
        if (cOv == null || finishing) return;
        h.removeCallbacks(this); h.postDelayed(this, 500);
        if (!cShown() || player == null) return;
        try {
            cClock.setText(new java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(new java.util.Date()));
            String subOff = "Subtitles: Off", aud = "Audio"; boolean off = player.getTrackSelectionParameters().disabledTrackTypes.contains(C.TRACK_TYPE_TEXT); int nText = 0;
            for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
                if (g.getType() == C.TRACK_TYPE_TEXT && g.length > 0) { nText++; if (!off && g.isSelected()) subOff = "Subtitles: " + cShortLang(g.getTrackFormat(0), "On"); }
                if (g.getType() == C.TRACK_TYPE_AUDIO) for (int i = 0; i < g.length; i++) if (g.isTrackSelected(i)) aud = "Audio: " + cShortLang(g.getTrackFormat(i), "Original"); }
            if (cSubs != null) cSubs.setText(subOff); if (cAudio != null) cAudio.setText(aud);
            if (cQual != null && qualityBtn != null) { boolean q = qualityBtn.getVisibility() == View.VISIBLE; cQual.setVisibility(q ? View.VISIBLE : View.GONE); if (q) cQual.setText("Quality: " + qualityBtn.getText()); }
            if (cFav != null) { cFav.setText(favOn ? "In favourites" : "Favourite"); if (live) cFav.setVisibility(chIndex == cStartCh ? View.VISIBLE : View.GONE); }
            if (!live) {
                cTitle.setText(titleView.getText()); cSubT.setText(subView.getText()); cSubT.setVisibility(subView.getText().length() > 0 ? View.VISIBLE : View.GONE);
                long pos = Math.max(0, player.getCurrentPosition()), dur = player.getDuration(); boolean known = dur > 0 && dur != C.TIME_UNSET;
                cTimeL.setText(cClockStr(pos)); cTimeR.setText(known ? "-" + cClockStr(Math.max(0, dur - pos)) : "");
                cSeek.frac = known ? (float) pos / (float) dur : 0f; cSeek.invalidate();
                cPlay.setText(player.getPlayWhenReady() ? "Pause" : "Play");
                float sp = C_SPEEDS[cSpeedIdx]; cSpeed.setText("Speed: " + (sp == Math.round(sp) ? String.valueOf(Math.round(sp)) : String.valueOf(sp)) + "x");
                boolean nx = epAdvanced < nextEps.size();
                if (nx) { Ep n = nextEps.get(epAdvanced); String a = n.sub != null && n.sub.length() > 0 ? n.sub : (n.title == null ? "" : n.title); cNextT.setText(a); }
                cNextRow.setVisibility(nx ? View.VISIBLE : View.GONE);
            } else {
                Ch c = (!channels.isEmpty() && chIndex < channels.size()) ? channels.get(chIndex) : null;
                cChName.setText(c != null ? c.title : titleView.getText());
                int vh = player.getVideoSize().height; String q = vh >= 2000 ? "4K" : vh >= 1000 ? "Full HD" : vh >= 700 ? "HD" : vh > 0 ? "SD" : "";
                String st = unavailableShown ? "Not available right now" : (player.getPlaybackState() == Player.STATE_BUFFERING ? "Loading" : (player.isPlaying() ? "Stream is steady" : ""));
                String m = channels.size() > 1 ? String.valueOf(chIndex + 1) : ""; if (q.length() > 0) m += (m.length() > 0 ? ". " : "") + q; if (st.length() > 0) m += (m.length() > 0 ? ". " : "") + st;
                cChMeta.setText(m);
                String sb = c != null ? c.sub : String.valueOf(subView.getText()); cNow.setText(sb == null ? "" : sb); cNow.setVisibility(sb != null && sb.length() > 0 ? View.VISIBLE : View.GONE);
                if (cLast != null) cLast.setVisibility(prevCh >= 0 && prevCh != chIndex ? View.VISIBLE : View.INVISIBLE);
                if (cList != null && cListFor != cSel()) cFillList();
            }
        } catch (Exception ignored) {}
    } };
    private void cFillList() {
        final int sel = cSel(); cListFor = sel; cList.removeAllViews();
        TextView hd = cText("CHANNELS. UP, DOWN, THEN OK", 9.5f, C_MUTE, true); hd.setLetterSpacing(0.12f); cList.addView(hd, cLp(-1, -2, 0, 9, 2, 9, 6));
        int n = channels.size(), show = Math.min(6, n), from = Math.max(0, Math.min(sel - 2, n - show));
        for (int i = from; i < from + show; i++) { Ch c = channels.get(i); boolean on = i == sel;
            LinearLayout r = new LinearLayout(this); r.setOrientation(LinearLayout.HORIZONTAL); r.setGravity(Gravity.CENTER_VERTICAL); r.setPadding(dp(9), dp(7), dp(9), dp(7)); if (on) r.setBackground(cBg(C_AMB, 6));
            TextView num = cText(String.valueOf(i + 1), 11f, on ? C_DARK : C_MUTE, true); r.addView(num, cLp(dp(34), -2, 0, 0, 0, 0, 0));
            LinearLayout tx = new LinearLayout(this); tx.setOrientation(LinearLayout.VERTICAL);
            tx.addView(cText(c.title, 13f, on ? C_DARK : C_TXT, true)); if (i == chIndex && sel != chIndex) tx.addView(cText("Playing now", 10.5f, C_AMB, true), cLp(-2, -2, 0, 0, 1, 0, 0)); if (c.sub != null && c.sub.length() > 0) tx.addView(cText(c.sub, 10.5f, on ? C_DARK : C_MUTE, false), cLp(-2, -2, 0, 0, 1, 0, 0));
            r.addView(tx, cLp(0, -2, 1f, 0, 0, 0, 0)); cList.addView(r, cLp(-1, -2, 0, 0, 0, 0, 0)); }
    }
    /** Remote keys in the new look. Hidden layer: any arrow or OK brings it back (Up/Down zap on live, Left/Right skip 10 s on video). */
    private boolean cKey(KeyEvent e) {
        int kc = e.getKeyCode(); boolean down = e.getAction() == KeyEvent.ACTION_DOWN, up = e.getAction() == KeyEvent.ACTION_UP;
        boolean ok = kc == KeyEvent.KEYCODE_DPAD_CENTER || kc == KeyEvent.KEYCODE_ENTER || kc == KeyEvent.KEYCODE_NUMPAD_ENTER;
        boolean arrow = kc == KeyEvent.KEYCODE_DPAD_LEFT || kc == KeyEvent.KEYCODE_DPAD_RIGHT || kc == KeyEvent.KEYCODE_DPAD_UP || kc == KeyEvent.KEYCODE_DPAD_DOWN;
        if (kc == KeyEvent.KEYCODE_BACK || kc == KeyEvent.KEYCODE_ESCAPE) { if (up) { if (cShown() && player != null && player.getPlayWhenReady() && everPlayed) { cOv.setVisibility(View.GONE); h.removeCallbacks(cHide); cBrowseReset(); } else finishWith("ok"); } return true; }
        if (kc == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || kc == KeyEvent.KEYCODE_MEDIA_PLAY || kc == KeyEvent.KEYCODE_MEDIA_PAUSE) {
            if (up && player != null) { player.setPlayWhenReady(kc == KeyEvent.KEYCODE_MEDIA_PLAY ? true : kc == KeyEvent.KEYCODE_MEDIA_PAUSE ? false : !player.getPlayWhenReady()); cShow(); } return true; }
        if (!live && (kc == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD || kc == KeyEvent.KEYCODE_MEDIA_REWIND)) { if (down) { cSeekBy(kc == KeyEvent.KEYCODE_MEDIA_REWIND ? -10000 : 10000); cShow(); } return true; }
        boolean chUp = kc == KeyEvent.KEYCODE_CHANNEL_UP || kc == KeyEvent.KEYCODE_DPAD_UP, chDown = kc == KeyEvent.KEYCODE_CHANNEL_DOWN || kc == KeyEvent.KEYCODE_DPAD_DOWN;
        if (live) {
            boolean lr = kc == KeyEvent.KEYCODE_DPAD_LEFT || kc == KeyEvent.KEYCODE_DPAD_RIGHT;
            // The remote's own channel keys still change channel at once.
            if (kc == KeyEvent.KEYCODE_CHANNEL_UP || kc == KeyEvent.KEYCODE_CHANNEL_DOWN) { if (channels.size() > 1 && down && e.getRepeatCount() == 0) { cBrowseReset(); zap(chUp ? -1 : 1); } return true; }
            // Up and Down only move the highlight. What is playing carries on until OK.
            if (kc == KeyEvent.KEYCODE_DPAD_UP || kc == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (down) { int n = channels.size(); cBtnMode = false;
                    if (n > 1) { int base = cSel(); cBrowse = (base + (chUp ? -1 : 1) + n) % n; }
                    cShow(); if (cList != null) { cList.requestFocus(); cFillList(); } }
                return true; }
            if (ok && !cBtnMode) {
                if (down && e.getRepeatCount() == 0) {
                    if (!cShown()) cShow();
                    else if (cBrowse >= 0 && cBrowse != chIndex && cBrowse < channels.size()) { int to = cBrowse; cBrowseReset(); switchTo(to); }
                    else if (player != null && player.getPlayWhenReady() && everPlayed) { cOv.setVisibility(View.GONE); h.removeCallbacks(cHide); cBrowseReset(); }
                    else if (unavailableShown && !channels.isEmpty()) { retries = 0; everPlayed = false; if (spinner != null) spinner.setVisibility(View.VISIBLE); load(channels.get(chIndex).url, 0); cArm(); }
                    else cArm(); }
                return true; }
            // Left or Right is the deliberate step onto the buttons (Guide, Favourite and the rest).
            if (lr && !cBtnMode) { if (down && e.getRepeatCount() == 0) { if (!cShown()) cShow(); else { cBtnMode = true; cFocusDefault(); cArm(); } } return true; }
        }
        if (!arrow && !ok) return super.dispatchKeyEvent(e);
        if (!cShown()) {
            if (down && e.getRepeatCount() == 0) { cShow();
                if (!live && (kc == KeyEvent.KEYCODE_DPAD_LEFT || kc == KeyEvent.KEYCODE_DPAD_RIGHT)) cSeekBy(kc == KeyEvent.KEYCODE_DPAD_LEFT ? -10000 : 10000);
                else if (!live && ok && player != null) player.setPlayWhenReady(!player.getPlayWhenReady()); }
            else if (down && !live && (kc == KeyEvent.KEYCODE_DPAD_LEFT || kc == KeyEvent.KEYCODE_DPAD_RIGHT)) cSeekBy(kc == KeyEvent.KEYCODE_DPAD_LEFT ? -10000 : 10000);
            return true; }
        if (down) cArm();
        View f = getCurrentFocus();
        if (f == null || !isInside(f, cOv)) { if (down) cFocusDefault(); return true; }
        if (f == cSeek && (kc == KeyEvent.KEYCODE_DPAD_LEFT || kc == KeyEvent.KEYCODE_DPAD_RIGHT)) {
            if (down) { int rp = e.getRepeatCount(); long step = rp > 12 ? 60000 : rp > 4 ? 30000 : 10000; cSeekBy(kc == KeyEvent.KEYCODE_DPAD_LEFT ? -step : step); } return true; }
        return super.dispatchKeyEvent(e);
    }

    // ---------------------------------------------------------------- promo banner
    // An advert strip at the bottom of the picture, shown every so often while something is actually playing.
    // Texts and timing come from the app (ByoAndroid.setPromo -> prefs "byo_ui" / "promo"); the built-in values are
    // PROMO_DEFAULTS in byo-player-pro.html and the support console overrides them. It is never focusable, never
    // pauses or reloads the stream, only counts playing time, and stays away while the player's own panels are open.
    private LinearLayout pmView; private JSONObject pmCfg; private boolean pmTop = false;
    private FrameLayout pmLf; private boolean pmIsLf = false, pmHeld = false; private android.graphics.Bitmap pmQrBm;
    private FrameLayout.LayoutParams pmVideoFull; private long pmPlayed = 0, pmNextAt = 0, pmHideAt = 0; private boolean pmOn = false;
    private String pmBuiltFrom = "";
    // The L-frame is the shared stage (assets/promo-stage.html, written from promo-stage.js) in a see-through
    // WebView over the picture: the very drawing the support console previews and the web app shows, so the three
    // cannot differ. The Java panels further down are kept only for a TV whose WebView will not start.
    private android.webkit.WebView pmWeb; private boolean pmWebReady = false, pmWebWaiting = false; private int pmWebTries = 0;
    private int pmAmb = 0xFFFFB020; private boolean pmOnLight = false;
    /** Support pressed "Show on that TV": take the newest settings and put the banner up now, today's limit aside. */
    public static void requestPromoShow() {
        final PlayerActivity a = current();
        if (a == null) return;
        a.h.post(new Runnable() { @Override public void run() { try {
            a.promoEnsureLatest();
            if (a.pmCfg == null || a.pmOn || a.pmHeld) return;
            a.pmForce = true; a.pmNextAt = a.pmPlayed;     // due now: the next tick puts it up, as long as the picture is playing
        } catch (Exception ignored) {} } });
    }
    private boolean pmForce = false; private int pmPoke = 0;
    /** WebView saved new promo settings: rebuild before the next show (no TV restart). */
    public static void requestPromoReload() {
        final PlayerActivity a = current();
        if (a == null) return;
        a.h.post(new Runnable() { @Override public void run() { a.promoEnsureLatest(); } });
    }
    private android.graphics.drawable.GradientDrawable pmBg(int color, float l, float r) { android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable(); g.setColor(color); g.setCornerRadii(new float[]{ l, l, r, r, r, r, l, l }); return g; }
    /** The app sends the QR as "size:rowbits|rowbits|...", so no QR encoder is needed here. */
    private android.graphics.Bitmap pmQr(String m, int px) {
        try {
            if (m == null || m.indexOf(':') < 0) return null;
            String[] p = m.split(":", 2); int n = Integer.parseInt(p[0]); String[] rows = p[1].split("\\|");
            if (n < 8 || rows.length < n) return null;
            int quiet = 3, total = n + quiet * 2, cell = Math.max(2, px / total), size = cell * total;
            android.graphics.Bitmap bm = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas cv = new android.graphics.Canvas(bm); cv.drawColor(0xFFFFFFFF);
            android.graphics.Paint pt = new android.graphics.Paint(); pt.setColor(0xFF000000);
            for (int r = 0; r < n; r++) { String row = rows[r];
                for (int c = 0; c < n && c < row.length(); c++) if (row.charAt(c) == '1')
                    cv.drawRect((c + quiet) * cell, (r + quiet) * cell, (c + quiet + 1) * cell, (r + quiet + 1) * cell, pt); }
            return bm;
        } catch (Exception e) { return null; }
    }
    private int pmHex(String s, int fallback) { try { if (s != null && s.matches("#[0-9a-fA-F]{6}")) return android.graphics.Color.parseColor(s); } catch (Exception ignored) {} return fallback; }
    private boolean pmLight(int c) { return (0.2126f * android.graphics.Color.red(c) + 0.7152f * android.graphics.Color.green(c) + 0.0722f * android.graphics.Color.blue(c)) / 255f > 0.55f; }
    /** Blank in the console means "work it out from the style", which is what every TV did before these settings. */
    private int pmSec(JSONObject c, boolean onLight) {
        String v = c.optString("secondary", ""); if (v.matches("#[0-9a-fA-F]{6}")) return pmHex(v, 0xFF1D1300);
        return onLight ? 0xFFE7E7E4 : ("amber".equals(c.optString("style", "amber")) ? 0xFF1D1300 : 0xFF17191D);
    }
    private int pmBack(JSONObject c) { String v = c.optString("backdrop", ""); return v.matches("#[0-9a-fA-F]{6}") ? pmHex(v, 0xFF0A0C0E) : 0xFF0A0C0E; }
    private int pmTx(JSONObject c, int bg) {
        String v = c.optString("text_colour", ""); if (v.matches("#[0-9a-fA-F]{6}")) return pmHex(v, 0xFFF5F5F3);
        String t = c.optString("text_theme", "auto");
        if ("light".equals(t)) return 0xFFF5F5F3; if ("dark".equals(t)) return 0xFF17191D;
        return pmLight(bg) ? 0xFF1D1300 : 0xFFF5F5F3;
    }
    /** Per-line size in points from text_sizes ("h:40;l:22"), scaled by Small/Medium/Large. */
    private float pmSz(JSONObject c, String key, float def, float sk) {
        try {
            String raw = c.optString("text_sizes", "");
            if (raw != null && !raw.isEmpty()) {
                for (String part : raw.split(";")) {
                    String[] kv = part.trim().split(":");
                    if (kv.length == 2 && kv[0].equals(key)) {
                        int n = Integer.parseInt(kv[1].trim());
                        if (n >= 8 && n <= 120) return n * sk;
                    }
                }
            }
        } catch (Exception ignored) {}
        return def * sk;
    }
    /** A short word or two above the headline: pill, ribbon or bordered. */
    private TextView pmBadge(JSONObject c, int AMB, float sp, int surface) {
        String t = c.optString("badge_text", ""), st = c.optString("badge_style", "none");
        if (t.isEmpty() || "none".equals(st)) return null;
        boolean bord = "bordered".equals(st);
        // On a panel already in the accent colour the badge would vanish, so it flips to the ink colour.
        boolean same = (surface | 0xFF000000) == (AMB | 0xFF000000);
        int ink2 = pmLight(AMB) ? 0xFF1D1300 : 0xFFF5F5F3;
        int mark = same ? ink2 : AMB, on = same ? AMB : ink2;
        TextView v = pmText(t.toUpperCase(java.util.Locale.US), sp, bord ? mark : on, true);
        v.setLetterSpacing(0.14f); v.setPadding(dp(12), dp(4), dp(12), dp(5));
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        if (bord) { g.setColor(0x00000000); g.setStroke(dp(2), mark); g.setCornerRadius(dp(6)); }
        else { g.setColor(mark); g.setCornerRadius("pill".equals(st) ? dp(40) : dp(3)); }
        v.setBackground(g); return v;
    }
    /** Which part of the artwork to keep when it is cropped. 0 middle, 1 top, 2 bottom, 3 left, 4 right. */
    private int pmArtPos(JSONObject c) { String p = c.optString("art_pos", "center");
        return "top".equals(p) ? 1 : ("bottom".equals(p) ? 2 : ("left".equals(p) ? 3 : ("right".equals(p) ? 4 : 0))); }
    /** How much the picture itself is dimmed. */
    /** "h:#ffffff;p:#ffb020" gives one line of writing a colour of its own. Blank keeps the words tone. */
    private int pmTcol(JSONObject c, String key, int fallback) {
        try {
            String all = c.optString("text_colours", ""); if (all.isEmpty()) return fallback;
            for (String part : all.split(";")) {
                String p = part.trim(); int i = p.indexOf(':');
                if (i > 0 && p.substring(0, i).trim().equals(key)) return pmHex(p.substring(i + 1).trim(), fallback);
            }
        } catch (Exception ignored) {}
        return fallback;
    }
    private float pmDim(JSONObject c) {
        String s = c.optString("art_scrim", "none");
        return "light".equals(s) ? 0.82f : ("medium".equals(s) ? 0.62f : ("heavy".equals(s) ? 0.45f : 1f));
    }
    /** "h:12,-4;l:0,8" says where each piece of writing sits, as a share of its panel. */
    private void pmPiece(View v, String key, String spec, int W, int H) {
        try { if (v == null || spec == null || spec.isEmpty()) return;
            for (String part : spec.split(";")) {
                String[] kv = part.trim().split(":"); if (kv.length != 2 || !kv[0].equals(key)) continue;
                String[] xy = kv[1].split(","); if (xy.length != 2) continue;
                int x = Integer.parseInt(xy[0].trim()), y = Integer.parseInt(xy[1].trim());
                v.setTranslationX(W * x / 100f); v.setTranslationY(H * y / 100f); return;
            }
        } catch (Exception ignored) {}
    }
    /** Move a panel's words by a share of the panel, so a picture over them can be worked around. */
    private void pmWordShift(View words, int px, int py, int W, int H) {
        try { if (words == null || (px == 0 && py == 0)) return;
            words.setTranslationX(W * px / 100f); words.setTranslationY(H * py / 100f);
        } catch (Exception ignored) {}
    }
    private TextView pmText(String t, float px, int color, boolean bold) { TextView v = new TextView(this); v.setText(t == null ? "" : t); v.setTextSize(TypedValue.COMPLEX_UNIT_PX, px); v.setTextColor(color); v.setSingleLine(true); v.setEllipsize(android.text.TextUtils.TruncateAt.END); v.setIncludeFontPadding(false); if (bold) v.setTypeface(Typeface.DEFAULT_BOLD); return v; }
    private void pmLog(String m) { try { getSharedPreferences("byo_ui", MODE_PRIVATE).edit().putString("promo_log", m).apply(); } catch (Exception ignored) {} }
    private void promoTeardown() {
        try {
            pmCloseBig(); pmOn = false; pmHeld = false; pmWebDrop();
            if (pmLf != null && pmLf.getParent() instanceof android.view.ViewGroup) ((android.view.ViewGroup) pmLf.getParent()).removeView(pmLf);
            if (pmView != null && pmView.getParent() instanceof android.view.ViewGroup) ((android.view.ViewGroup) pmView.getParent()).removeView(pmView);
        } catch (Exception ignored) {}
        pmLf = null; pmView = null; pmCfg = null; pmQrBm = null; pmArtA = null; pmArtB = null; pmLayerA = null; pmLayerB = null;
        pmSideWrap = null; pmSideTx = null; pmBotTx = null; pmIsLf = false; pmBuiltFrom = "";
        try { h.removeCallbacks(pmTick); } catch (Exception ignored) {}
    }
    /** The shared L-frame drawing in a see-through layer over the picture. It never takes focus, keys or touches. */
    private void pmWebBuild(JSONObject c) {
        pmWebDrop();
        try {
            final android.webkit.WebView w = new android.webkit.WebView(this) {
                @Override public boolean onTouchEvent(MotionEvent e) { return false; }
                @Override public boolean dispatchTouchEvent(MotionEvent e) { return false; }
                @Override public boolean dispatchGenericMotionEvent(MotionEvent e) { return false; }
                @Override public boolean dispatchKeyEvent(KeyEvent e) { return false; }
            };
            w.setBackgroundColor(Color.TRANSPARENT);
            w.setFocusable(false); w.setFocusableInTouchMode(false); w.setClickable(false); w.setLongClickable(false);
            w.setVerticalScrollBarEnabled(false); w.setHorizontalScrollBarEnabled(false); w.setOverScrollMode(View.OVER_SCROLL_NEVER);
            w.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            android.webkit.WebSettings st = w.getSettings();
            st.setJavaScriptEnabled(true); st.setTextZoom(100); st.setSupportZoom(false); st.setBuiltInZoomControls(false);
            final String js = pmSetJs(c);
            w.setWebViewClient(new android.webkit.WebViewClient() {
                @Override public void onPageFinished(final android.webkit.WebView v, String url) {
                    try { v.evaluateJavascript(js, new android.webkit.ValueCallback<String>() { @Override public void onReceiveValue(String r) {
                        if (v != pmWeb) return; pmWebReady = r != null && r.contains("ok");
                        if (!pmWebReady) pmLog("the shared L-frame page answered " + r); } }); } catch (Throwable t) { pmLog("the shared L-frame page could not be filled: " + t); }
                }
                @Override public boolean onRenderProcessGone(android.webkit.WebView v, android.webkit.RenderProcessGoneDetail d) {
                    h.post(new Runnable() { @Override public void run() { if (pmOn && pmIsLf) { try { promoHide(); } catch (Exception ignored) {} } pmWebDrop(); } }); return true; }
            });
            // invisible, not gone: it is laid out at full size, so the page knows its size and has its pictures ready
            w.setAlpha(0f); w.setVisibility(View.INVISIBLE);
            addContentView(w, new FrameLayout.LayoutParams(-1, -1));
            pmWeb = w;
            w.loadUrl("file:///android_asset/promo-stage.html");
        } catch (Throwable t) { pmWebDrop(); pmLog("shared L-frame view unavailable, using the built-in panels: " + t); }
    }
    /** The script line that hands the settings to the shared drawing. They are plain JSON; the two line-separator
        characters are legal in JSON but not in a script, so they are written out. */
    private static String pmSetJs(JSONObject c) {
        return "(function(){try{return PromoStageHost.set(" + c.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029") + ");}catch(e){return 'err:'+e;}})()";
    }
    /** New settings arrived while the L-frame is on screen: redraw it where it stands instead of waiting for the next
        showing. Only when it is still an L-frame for this TV; anything else is picked up once the banner has gone. */
    private boolean pmLiveSwap(String js) {
        try {
            if (!pmOn || pmHeld || !pmIsLf || pmWeb == null || !pmWebReady || js == null || js.isEmpty()) return false;
            JSONObject c = new JSONObject(js);
            if (!c.optBoolean("show", false) || c.optString("headline").isEmpty() || !"l_frame".equals(c.optString("layout_mode", "overlay"))) return false;
            pmWeb.evaluateJavascript(pmSetJs(c), null);
            pmCfg = c; pmBuiltFrom = js; pmBackdrop(pmBack(c));
            pmQrBm = c.optBoolean("qr_enabled", false) ? pmQr(c.optString("qr_m", ""), dp(190)) : null;
            pmLog("new look from support drawn straight away");
            return true;
        } catch (Exception e) { return false; }
    }
    private void pmWebDrop() {
        final android.webkit.WebView w = pmWeb; pmWeb = null; pmWebReady = false; pmWebWaiting = false; pmWebTries = 0;
        if (w == null) return;
        try { w.animate().cancel(); if (w.getParent() instanceof android.view.ViewGroup) ((android.view.ViewGroup) w.getParent()).removeView(w); } catch (Throwable ignored) {}
        try { w.stopLoading(); w.setWebViewClient(new android.webkit.WebViewClient()); w.destroy(); } catch (Throwable ignored) {}
    }
    /** Whichever layer draws the L-frame on this TV: the shared drawing, or the built-in panels if that could not start. */
    private View pmLfLayer() { return pmWeb != null ? pmWeb : pmLf; }
    /** If support saved a new look, rebuild from prefs while the banner is not on screen. Keeps the play timer. */
    private void promoEnsureLatest() {
        try {
            String js = getSharedPreferences("byo_ui", MODE_PRIVATE).getString("promo", ""); if (js == null) js = "";
            if (js.equals(pmBuiltFrom)) return;
            // the banner is on screen right now: redraw it in place if that is possible, otherwise wait until it has gone
            if (pmOn || pmHeld) { pmLiveSwap(js); return; }
            long keptPlayed = pmPlayed, keptNext = pmNextAt, keptShown = pmShown;
            promoTeardown();
            promoInit();
            pmPlayed = keptPlayed; pmNextAt = keptNext; pmShown = (int) keptShown;
        } catch (Exception ignored) {}
    }
    private void promoInit() {
        try {
            String js = getSharedPreferences("byo_ui", MODE_PRIVATE).getString("promo", ""); if (js == null || js.isEmpty()) { pmLog("no settings reached the player"); pmBuiltFrom = ""; return; }
            pmBuiltFrom = js;
            JSONObject c = new JSONObject(js); if (!c.optBoolean("show", false) || c.optString("headline").isEmpty()) { pmLog("switched off for this TV"); return; }
            final int AMB = pmHex(c.optString("accent"), 0xFFFFB020);
            final int INK = pmLight(AMB) ? 0xFF1D1300 : 0xFFF5F5F3, GRAPH = 0xFF17191D;
            String style = c.optString("style", "amber"); boolean onLight = "light".equals(style), plain = !"amber".equals(style);
            // The same look on live TV, movies and series (asked for on 2026-12-13; it used to be live only).
            pmIsLf = "l_frame".equals(c.optString("layout_mode", "overlay"));
            final int TXT = onLight ? 0xFF17191D : 0xFFF5F5F3;
            float sc = "s".equals(c.optString("size", "m")) ? 0.84f : ("l".equals(c.optString("size", "m")) ? 1.18f : 1f);
            float rad = dp(Math.max(0, Math.min(40, c.optInt("radius", 18)))) / 2f;
            int bw = Math.max(0, Math.min(6, c.optInt("border", 0))); if ("outline".equals(style)) bw = Math.max(2, bw);
            int barBg = onLight ? 0xFFF5F5F3 : ("outline".equals(style) ? 0xBC0A0C0E : ("dark".equals(style) ? 0xF0101215 : AMB));
            pmView = new LinearLayout(this); pmView.setOrientation(LinearLayout.HORIZONTAL); pmView.setFocusable(false); pmView.setClickable(false); pmView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            if (Build.VERSION.SDK_INT >= 21) pmView.setElevation(dp(12));
            android.graphics.drawable.GradientDrawable bar = new android.graphics.drawable.GradientDrawable();
            bar.setColor(barBg); bar.setCornerRadius(rad); if (bw > 0) bar.setStroke(dp(bw), AMB);
            pmView.setBackground(bar); pmView.setClipToOutline(true);
            LinearLayout brand = new LinearLayout(this); brand.setOrientation(LinearLayout.HORIZONTAL); brand.setGravity(Gravity.CENTER_VERTICAL); brand.setPadding(dp(17), 0, dp(17), 0); if (!plain) brand.setBackground(pmBg(GRAPH, rad, 0));
            View logo = new View(this) { final android.graphics.Paint pt = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG); final android.graphics.Path ph = new android.graphics.Path();
                @Override protected void onDraw(android.graphics.Canvas cv) { float k = getWidth() / 48f; ph.reset(); ph.moveTo(11 * k, 7.5f * k); ph.lineTo(11 * k, 40.5f * k); ph.lineTo(43 * k, 24 * k); ph.close();
                    pt.setStyle(android.graphics.Paint.Style.STROKE); pt.setStrokeWidth(6 * k); pt.setStrokeJoin(android.graphics.Paint.Join.ROUND); pt.setColor(0xFF1AD9E6); cv.drawPath(ph, pt); } };
            brand.addView(logo, new LinearLayout.LayoutParams(Math.round(dp(34) * sc), Math.round(dp(34) * sc)));
            TextView bn = pmText(c.optString("brand", "BYO Player"), 21f * sc, plain ? TXT : 0xFFF5F5F3, true); LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(-2, -2); bl.leftMargin = dp(9); brand.addView(bn, bl);
            pmView.addView(brand, new LinearLayout.LayoutParams(-2, -1));
            LinearLayout mid = new LinearLayout(this); mid.setOrientation(LinearLayout.VERTICAL); mid.setGravity(Gravity.CENTER_VERTICAL); mid.setPadding(dp(16), 0, dp(16), 0);
            boolean hasC = !c.optString("phone").isEmpty() || !c.optString("email").isEmpty();
            if (!plain) mid.setBackground(pmBg(AMB, 0, hasC ? 0 : rad));
            int midTx = plain ? TXT : pmTx(c, AMB);
            TextView bdg = pmBadge(c, AMB, 9f * sc, plain ? 0 : AMB);
            if (bdg != null) { LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-2, -2); bp.bottomMargin = dp(3); mid.addView(bdg, bp); }
            mid.addView(pmText(c.optString("headline"), 19f * sc, midTx, true)); TextView ln = pmText(c.optString("line"), 12.5f * sc, midTx, true); if (!c.optString("line").isEmpty()) mid.addView(ln);
            pmView.addView(mid, new LinearLayout.LayoutParams(0, -1, 1f));
            if (hasC) { LinearLayout ct = new LinearLayout(this); ct.setOrientation(LinearLayout.VERTICAL); ct.setGravity(Gravity.CENTER_VERTICAL | Gravity.END); ct.setPadding(dp(18), 0, dp(18), 0); if (!plain) ct.setBackground(pmBg(pmSec(c, onLight), 0, rad));
                if (!c.optString("label").isEmpty()) { TextView lb = pmText(c.optString("label").toUpperCase(), 10f * sc, plain ? (onLight ? 0xB317191D : 0xDBF5F5F3) : 0xFFF5F5F3, true); lb.setLetterSpacing(0.14f); lb.setGravity(Gravity.END); ct.addView(lb, new LinearLayout.LayoutParams(-2, -2)); }
                if (!c.optString("phone").isEmpty()) { TextView ph2 = pmText(c.optString("phone"), 25f * sc, onLight ? 0xFF17191D : AMB, true); ct.addView(ph2, new LinearLayout.LayoutParams(-2, -2)); }
                if (!c.optString("email").isEmpty()) { TextView em = pmText(c.optString("email"), 10.5f * sc, plain ? (onLight ? 0xB317191D : 0xDBF5F5F3) : 0xFFF5F5F3, true); ct.addView(em, new LinearLayout.LayoutParams(-2, -2)); }
                for (int i = 0; i < ct.getChildCount(); i++) ((LinearLayout.LayoutParams) ct.getChildAt(i).getLayoutParams()).gravity = Gravity.END;
                pmView.addView(ct, new LinearLayout.LayoutParams(-2, -1)); }
            if (pmQrBm != null) { LinearLayout qw = new LinearLayout(this); qw.setOrientation(LinearLayout.VERTICAL); qw.setGravity(Gravity.CENTER); qw.setPadding(dp(10), 0, dp(10), 0);
                android.widget.ImageView qi = new android.widget.ImageView(this); qi.setImageBitmap(pmQrBm);
                android.graphics.drawable.GradientDrawable qb = new android.graphics.drawable.GradientDrawable(); qb.setColor(0xFFFFFFFF); qb.setCornerRadius(dp(5));
                qi.setBackground(qb); qi.setPadding(dp(3), dp(3), dp(3), dp(3));
                int qs = Math.round(dp(48) * sc); qw.addView(qi, new LinearLayout.LayoutParams(qs, qs));
                if (!c.optString("qr_label").isEmpty()) { TextView ql = pmText(c.optString("qr_label"), 9f * sc, plain ? TXT : INK, true); ql.setGravity(Gravity.CENTER); qw.addView(ql, cLp(-2, -2, 0, 0, 3, 0, 0)); }
                if ("left".equals(c.optString("qr_position", "right"))) pmView.addView(qw, 0, new LinearLayout.LayoutParams(-2, -1)); else pmView.addView(qw, new LinearLayout.LayoutParams(-2, -1)); }
            pmView.setVisibility(View.GONE);
            pmQrBm = c.optBoolean("qr_enabled", false) ? pmQr(c.optString("qr_m", ""), dp(190)) : null;
            if (pmIsLf) { pmCfg = c; pmAmb = AMB; pmOnLight = onLight; pmWebBuild(c); if (pmWeb == null) pmBuildLf(c, AMB, onLight); pmNextAfter(c); return; }
            boolean atTop = "top".equals(c.optString("position", "bottom")); pmTop = atTop;
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, Math.round(dp(68) * sc), atTop ? Gravity.TOP : Gravity.BOTTOM);
            lp.setMargins(dp(48), atTop ? dp(27) : 0, dp(48), atTop ? 0 : dp(27));
            addContentView(pmView, lp);
            pmCfg = c; pmNextAfter(c);
        } catch (Exception e) { pmCfg = null; pmLog("could not build it: " + e); }
    }
    /** Artwork for the L-frame panels: fetched once, kept in the app's own folder, applied when it arrives. */
    private void pmArt(final String url, final View target, final boolean contain, final int scrim, final int pos) {
        if (url == null || url.length() < 8 || target == null) return;
        try {
            final java.io.File f = new java.io.File(getCacheDir(), "promo_" + Integer.toHexString(url.hashCode()) + ".img");
            if (f.exists() && f.length() > 0) { if (target instanceof android.widget.ImageView) pmArtPlace(f, (android.widget.ImageView) target); else pmArtSet(f, target, contain, scrim, pos); return; }
            new Thread(new Runnable() { @Override public void run() {
                java.io.InputStream in = null; java.io.FileOutputStream out = null;
                try {
                    java.net.HttpURLConnection cn = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                    cn.setConnectTimeout(8000); cn.setReadTimeout(12000); cn.setInstanceFollowRedirects(true);
                    cn.setRequestProperty("User-Agent", "BYOPlayer");
                    if (cn.getResponseCode() / 100 != 2) return;
                    in = cn.getInputStream(); out = new java.io.FileOutputStream(f);
                    byte[] buf = new byte[8192]; int n, total = 0;
                    while ((n = in.read(buf)) > 0) { total += n; if (total > 6 * 1024 * 1024) { out.close(); f.delete(); return; } out.write(buf, 0, n); }
                    out.flush(); out.close(); out = null;
                    h.post(new Runnable() { @Override public void run() { if (target instanceof android.widget.ImageView) pmArtPlace(f, (android.widget.ImageView) target); else pmArtSet(f, target, contain, scrim, pos); } });
                } catch (Exception ignored) { try { f.delete(); } catch (Exception e2) {} }
                finally { try { if (in != null) in.close(); } catch (Exception e3) {} try { if (out != null) out.close(); } catch (Exception e4) {} }
            } }).start();
        } catch (Exception ignored) {}
    }
    /** The whole picture, at the chosen size, nudged by the chosen amounts. It may run past the panel. */
    private void pmArtPlace(java.io.File f, android.widget.ImageView iv) {
        try {
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inJustDecodeBounds = true; android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            int sample = 1; while (o.outWidth / sample > 2400) sample *= 2;
            android.graphics.BitmapFactory.Options o2 = new android.graphics.BitmapFactory.Options(); o2.inSampleSize = sample;
            android.graphics.Bitmap bm = android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath(), o2);
            if (bm == null) return;
            iv.setImageBitmap(bm);
            iv.setTag(new int[]{ bm.getWidth(), bm.getHeight() });
            pmArtLayout(iv);
        } catch (Exception ignored) {}
    }
    private void pmArtLayout(android.widget.ImageView iv) {
        try {
            if (iv == null || !(iv.getTag() instanceof int[])) return;
            int[] nat = (int[]) iv.getTag(); if (nat[0] <= 0 || nat[1] <= 0) return;
            View wrap = (View) iv.getParent(); if (wrap == null) return;
            int W = wrap.getWidth(), H = wrap.getHeight();
            if (W <= 0 || H <= 0) { FrameLayout.LayoutParams wl = (FrameLayout.LayoutParams) wrap.getLayoutParams(); if (wl != null) { W = wl.width; H = wl.height; } }
            if (W <= 0 || H <= 0) return;
            int[] p = (iv == pmArtB) ? pmPlaceB : pmPlaceA;
            int z = p != null ? p[0] : 100, ax = p != null ? p[1] : 0, ay = p != null ? p[2] : 0;
            float fit = Math.min(W / (float) nat[0], H / (float) nat[1]) * (z / 100f);
            int w = Math.max(1, Math.round(nat[0] * fit)), hh = Math.max(1, Math.round(nat[1] * fit));
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, hh);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.leftMargin = Math.round((W - w) / 2f + W * ax / 100f);
            lp.topMargin = Math.round((H - hh) / 2f + H * ay / 100f);
            iv.setLayoutParams(lp);
        } catch (Exception ignored) {}
    }
    private void pmArtSet(java.io.File f, View target, boolean contain, int scrim, int pos) {
        try {
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inJustDecodeBounds = true; android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            int want = Math.max(640, target.getWidth() > 0 ? target.getWidth() : 900), sample = 1;
            while (o.outWidth / sample > want * 2) sample *= 2;
            android.graphics.BitmapFactory.Options o2 = new android.graphics.BitmapFactory.Options(); o2.inSampleSize = sample;
            android.graphics.Bitmap bm = android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath(), o2);
            if (bm == null) return;
            android.graphics.drawable.Drawable base;
            if (contain) { android.graphics.drawable.BitmapDrawable d = new android.graphics.drawable.BitmapDrawable(getResources(), bm);
                d.setGravity(pos == 1 ? Gravity.TOP : (pos == 2 ? Gravity.BOTTOM : (pos == 3 ? Gravity.START : (pos == 4 ? Gravity.END : Gravity.CENTER)))); base = d; }
            else base = new pmCropDrawable(bm, pos);
            if (scrim != 0) base = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{ base, new android.graphics.drawable.ColorDrawable(scrim) });
            target.setBackground(base);
        } catch (Exception ignored) {}
    }
    /** Fills the panel and crops the overflow, the way background-size: cover does on the web. */
    private class pmCropDrawable extends android.graphics.drawable.Drawable {
        private final android.graphics.Bitmap bm; private final int pos; private final android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG);
        pmCropDrawable(android.graphics.Bitmap b, int focal) { bm = b; pos = focal; }
        @Override public void draw(android.graphics.Canvas cv) {
            android.graphics.Rect b = getBounds(); if (b.width() <= 0 || b.height() <= 0 || bm == null) return;
            float s = Math.max(b.width() / (float) bm.getWidth(), b.height() / (float) bm.getHeight());
            float w = bm.getWidth() * s, hh = bm.getHeight() * s;
            float ex = b.width() - w, ey = b.height() - hh;
            float ox = pos == 3 ? 0 : (pos == 4 ? ex : ex / 2f), oy = pos == 1 ? 0 : (pos == 2 ? ey : ey / 2f);
            cv.save(); cv.clipRect(b);
            cv.drawBitmap(bm, null, new android.graphics.RectF(b.left + ox, b.top + oy, b.left + ox + w, b.top + oy + hh), p);
            cv.restore();
        }
        @Override public void setAlpha(int a) {} @Override public void setColorFilter(android.graphics.ColorFilter c) {}
        @Override public int getOpacity() { return android.graphics.PixelFormat.OPAQUE; }
    }
    /** OK while the promo is up: a bigger card with the QR, held until Back. */
    private FrameLayout pmBig;
    private void pmOpenBig() {
        try {
            if (pmCfg == null || pmQrBm == null || pmBig != null) return;
            int AMB = pmHex(pmCfg.optString("accent"), 0xFFFFB020);
            pmBig = new FrameLayout(this); pmBig.setBackgroundColor(0xDB080A0C); pmBig.setFocusable(false);
            LinearLayout card = new LinearLayout(this); card.setOrientation(LinearLayout.VERTICAL); card.setGravity(Gravity.CENTER_HORIZONTAL);
            card.setPadding(dp(30), dp(26), dp(30), dp(24));
            android.graphics.drawable.GradientDrawable cb = new android.graphics.drawable.GradientDrawable();
            cb.setColor(0xFF17191D); cb.setCornerRadius(dp(14)); cb.setStroke(dp(2), AMB); card.setBackground(cb);
            TextView t = pmText(pmCfg.optString("headline"), 24f, 0xFFF5F5F3, true); t.setGravity(Gravity.CENTER); t.setSingleLine(false); t.setMaxLines(2); card.addView(t);
            if (!pmCfg.optString("line").isEmpty()) { TextView l = pmText(pmCfg.optString("line"), 13f, 0xFFB3B6BC, false); l.setGravity(Gravity.CENTER); l.setSingleLine(false); l.setMaxLines(3); card.addView(l, cLp(-2, -2, 0, 0, 6, 0, 0)); }
            android.widget.ImageView qi = new android.widget.ImageView(this); qi.setImageBitmap(pmQrBm);
            android.graphics.drawable.GradientDrawable qb = new android.graphics.drawable.GradientDrawable(); qb.setColor(0xFFFFFFFF); qb.setCornerRadius(dp(9));
            qi.setBackground(qb); qi.setPadding(dp(7), dp(7), dp(7), dp(7));
            card.addView(qi, cLp(dp(150), dp(150), 0, 0, 14, 0, 8));
            if (!pmCfg.optString("qr_label").isEmpty()) { TextView ql = pmText(pmCfg.optString("qr_label"), 12f, 0xFFF5F5F3, true); ql.setGravity(Gravity.CENTER); card.addView(ql); }
            if (!pmCfg.optString("phone").isEmpty()) { TextView ph = pmText(pmCfg.optString("phone"), 26f, AMB, true); ph.setGravity(Gravity.CENTER); card.addView(ph, cLp(-2, -2, 0, 0, 6, 0, 0)); }
            TextView x = pmText("Press Back to carry on watching", 11f, 0xFFB3B6BC, false); x.setGravity(Gravity.CENTER); card.addView(x, cLp(-2, -2, 0, 0, 8, 0, 0));
            FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER); pmBig.addView(card, cp);
            addContentView(pmBig, new FrameLayout.LayoutParams(-1, -1));
            pmHeld = true;
        } catch (Exception ignored) { pmBig = null; }
    }
    private void pmCloseBig() { try { if (pmBig != null && pmBig.getParent() instanceof android.view.ViewGroup) ((android.view.ViewGroup) pmBig.getParent()).removeView(pmBig); } catch (Exception ignored) {} pmBig = null; pmHeld = false; }
    /** Back closes the promo at once; OK holds it open with the bigger card. Returns true when the key was used. */
    private boolean pmKey(KeyEvent e) {
        if (!pmOn && !pmHeld) return false;
        int kc = e.getKeyCode(); boolean up = e.getAction() == KeyEvent.ACTION_UP;
        if (kc == KeyEvent.KEYCODE_BACK || kc == KeyEvent.KEYCODE_ESCAPE) { if (up) { pmCloseBig(); promoHide(); } return true; }
        // OK is left to the player. The bigger QR card it used to open is never shown any more (asked for on
        // 2026-12-12): the banner itself carries the QR code.
        return false;
    }
    /** L-frame: a column on the left and a strip along the bottom; the picture shrinks into the top right. */
    private void pmBuildLf(JSONObject c, int AMB, boolean onLight) {
        int ink = pmLight(AMB) ? 0xFF1D1300 : 0xFFF5F5F3;
        boolean amber = "amber".equals(c.optString("style", "amber"));
        int sideBg = pmHex(c.optString("side_colour", ""), onLight ? 0xFFF5F5F3 : (amber ? AMB : 0xFF101215));
        int botBg = pmSec(c, onLight);
        // An arm set to "picture" is not painted, so its words sit on the backdrop and an automatic
        // text colour has to be read from that instead.
        boolean sidePic = "picture".equals(c.optString("side_fill", "colour"));
        boolean botPic = "picture".equals(c.optString("bottom_fill", "colour"));
        int sideUnder = sidePic ? pmBack(c) : sideBg, botUnder = botPic ? pmBack(c) : botBg;
        int sideTx = pmTx(c, sideUnder);
        int botTx = pmTx(c, botUnder);
        boolean secSet = c.optString("secondary", "").matches("#[0-9a-fA-F]{6}");
        String clay = c.optString("content_layout", "bullets");
        // Same Small/Medium/Large scale as the overlay and the console preview.
        final float sk = "s".equals(c.optString("size", "m")) ? 0.84f : ("l".equals(c.optString("size", "m")) ? 1.18f : 1f);
        /* The stylesheet lays the L-frame out on a 1920 by 1080 stage, and the console preview is
           that same stage scaled down. Work in those design pixels here too, scaled to this screen,
           rather than in sp, which follows the TV's density and the viewer's font scale and so can
           never line up with the preview. */
        android.util.DisplayMetrics dm0 = getResources().getDisplayMetrics();
        final float u = Math.max(0.2f, Math.max(640, dm0.widthPixels) / 1920f);
        pmLf = new FrameLayout(this); pmLf.setFocusable(false); pmLf.setVisibility(View.GONE);
        pmLf.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);

        boolean artOnly = "only".equals(c.optString("image_mode", "background"));
        boolean contain = "contain".equals(c.optString("image_fit", "cover"));
        // A tint of brightness(x) on the web is the same as a black sheet at 1 - x over the picture here.
        float fdim = pmDim(c);
        int fScrim = fdim >= 1f ? 0 : (Math.round((1f - fdim) * 255f) << 24);
        String aPos = c.optString("art_pos", "center");
        int fPos = "top".equals(aPos) ? 1 : ("bottom".equals(aPos) ? 2 : ("left".equals(aPos) ? 3 : ("right".equals(aPos) ? 4 : 0)));
        String sImg = c.optString("side_image", ""), bImg = c.optString("bottom_image", "");
        final FrameLayout sideWrap = new FrameLayout(this); sideWrap.setBackgroundColor(sidePic ? 0x00000000 : sideBg);
        // an arm set to a picture is filled with its own, cropped or fitted to the arm
        if (sidePic) pmArt(c.optString("side_fill_image", ""), sideWrap, contain, fScrim, fPos);
        pmSideWrap = sideWrap;
        final LinearLayout side = new LinearLayout(this); side.setOrientation(LinearLayout.VERTICAL);
        side.setPadding(Math.round(40 * sk * u), Math.round(96 * sk * u), Math.round(40 * sk * u), Math.round(40 * sk * u));
        boolean sideText = !(artOnly && !sImg.isEmpty());
        TextView lfb = null, hd = null, ln = null; LinearLayout bulletBox = null;
        if (sideText) {
        lfb = pmBadge(c, AMB, pmSz(c, "b", 19f, sk) * u, sideUnder);
        if (lfb != null) { int bc = pmTcol(c, "b", 0); if (bc != 0) lfb.setTextColor(bc); }
        if (lfb != null) { LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(-2, -2); lp2.bottomMargin = Math.round(14 * sk * u); side.addView(lfb, lp2); }
        hd = pmText(c.optString("headline"), pmSz(c, "h", 40f, sk) * u, pmTcol(c, "h", sideTx), true); hd.setSingleLine(false); hd.setMaxLines(4); side.addView(hd, cLpPx(-1, -2, 0, 0, 0, 0, Math.round(12 * sk * u)));
        if (!c.optString("line").isEmpty()) { ln = pmText(c.optString("line"), pmSz(c, "l", 22f, sk) * u, pmTcol(c, "l", sideTx), false); ln.setSingleLine(false); ln.setMaxLines(4); side.addView(ln, cLpPx(-1, -2, 0, 0, 0, 0, Math.round(12 * sk * u))); }
        bulletBox = new LinearLayout(this); bulletBox.setOrientation(LinearLayout.VERTICAL); side.addView(bulletBox, cLp(-1, -2, 0, 0, 0, 0, 0));
        final LinearLayout bb = bulletBox;
        try { JSONArray hi = "headline".equals(clay) ? null : c.optJSONArray("highlights");
            boolean two = "two_col".equals(clay); LinearLayout pair = null;
            float uSp = pmSz(c, "u", 22f, sk) * u;
            for (int i = 0; hi != null && i < hi.length() && i < 4; i++) {
                LinearLayout r = new LinearLayout(this); r.setOrientation(LinearLayout.HORIZONTAL); r.setGravity(Gravity.CENTER_VERTICAL);
                View dot = new View(this); android.graphics.drawable.GradientDrawable dg = new android.graphics.drawable.GradientDrawable();
                dg.setColor(amber && !secSet ? ink : AMB); dg.setCornerRadius(5 * sk * u); dot.setBackground(dg);
                r.addView(dot, new LinearLayout.LayoutParams(Math.round(10 * sk * u), Math.round(10 * sk * u)));
                TextView t = pmText(hi.optString(i), two ? uSp * 0.86f : uSp, pmTcol(c, "u", sideTx), true); r.addView(t, cLpPx(-2, -2, 0, Math.round(12 * sk * u), 0, 0, 0));
                if (two) { if (i % 2 == 0) { pair = new LinearLayout(this); pair.setOrientation(LinearLayout.HORIZONTAL); bb.addView(pair, cLpPx(-1, -2, 0, 0, 0, 0, Math.round(12 * sk * u))); }
                    pair.addView(r, new LinearLayout.LayoutParams(0, -2, 1f)); }
                else bb.addView(r, cLpPx(-1, -2, 0, 0, 0, 0, Math.round(12 * sk * u))); } } catch (Exception ignored) {}
        }
        View spacer = new View(this); side.addView(spacer, cLp(-1, 0, 1f, 0, 0, 0, 0));
        LinearLayout qrBox = new LinearLayout(this); qrBox.setOrientation(LinearLayout.VERTICAL); side.addView(qrBox, cLp(-2, -2, 0, 0, 0, 0, 0));
        if (pmQrBm != null) {
            android.widget.ImageView qi = new android.widget.ImageView(this); qi.setImageBitmap(pmQrBm);
            android.graphics.drawable.GradientDrawable qb = new android.graphics.drawable.GradientDrawable(); qb.setColor(0xFFFFFFFF); qb.setCornerRadius(14 * sk * u);
            qi.setBackground(qb); int qp = Math.round(12 * sk * u); qi.setPadding(qp, qp, qp, qp);
            int qs = Math.round((168 + 24) * sk * u);
            qrBox.addView(qi, cLpPx(qs, qs, 0, 0, 0, 0, Math.round(10 * sk * u)));
            if (!c.optString("qr_label").isEmpty()) qrBox.addView(pmText(c.optString("qr_label"), pmSz(c, "q", 19f, sk) * u, pmTcol(c, "q", sideTx), true), cLp(-2, -2, 0, 0, 0, 0, 0));
        }
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int scW = Math.max(640, dm.widthPixels), scH = Math.max(360, dm.heightPixels);
        pmLf.setClipChildren(false); pmLf.setClipToPadding(false);
        // Panel colour only — words are added after the pictures so they stay on top.
        pmLf.addView(sideWrap, new FrameLayout.LayoutParams(Math.round(scW * 0.26f), -1, Gravity.START));

        final FrameLayout botWrap = new FrameLayout(this); botWrap.setBackgroundColor(botPic ? 0x00000000 : botBg);
        if (botPic) pmArt(c.optString("bottom_fill_image", ""), botWrap, contain, fScrim, fPos);
        LinearLayout bot = new LinearLayout(this); bot.setOrientation(LinearLayout.HORIZONTAL); bot.setGravity(Gravity.CENTER_VERTICAL);
        bot.setPadding(Math.round(48 * sk * u), 0, Math.round(48 * sk * u), 0);
        boolean botText = !(artOnly && !bImg.isEmpty());
        LinearLayout ph = null, rt = null;
        if (botText) {
        ph = new LinearLayout(this); ph.setOrientation(LinearLayout.VERTICAL);
        if (!c.optString("label").isEmpty()) { TextView lb = pmText(c.optString("label").toUpperCase(java.util.Locale.US), pmSz(c, "n", 17f, sk) * u, pmTcol(c, "n", AMB), true); lb.setLetterSpacing(0.16f); ph.addView(lb); }
        if (!c.optString("phone").isEmpty()) ph.addView(pmText(c.optString("phone"), pmSz(c, "p", 52f, sk) * u, pmTcol(c, "p", AMB), true));
        bot.addView(ph, cLp(-2, -2, 0, 0, 0, 0, 0));
        View gap = new View(this); bot.addView(gap, cLp(0, 1, 1f, 0, 0, 0, 0));
        rt = new LinearLayout(this); rt.setOrientation(LinearLayout.VERTICAL); rt.setGravity(Gravity.END);
        if (!c.optString("email").isEmpty()) { TextView em = pmText(c.optString("email"), pmSz(c, "e", 22f, sk) * u, pmTcol(c, "e", botTx), true); em.setGravity(Gravity.END); rt.addView(em); }
        if (!c.optString("footer_note").isEmpty()) { TextView fn = pmText(c.optString("footer_note"), pmSz(c, "f", 22f, sk) * u, pmTcol(c, "f", botTx), false); fn.setGravity(Gravity.END); rt.addView(fn); }
        bot.addView(rt, cLp(-2, -2, 0, 0, 0, 0, 0));
        }
        FrameLayout.LayoutParams bLp = new FrameLayout.LayoutParams(-1, Math.round(scH * 0.22f), Gravity.BOTTOM);
        bLp.leftMargin = Math.round(scW * 0.26f); pmLf.addView(botWrap, bLp);
        // Pictures next, over the panel colour. They may run past the panel edge.
        float dim = pmDim(c);
        if (!sImg.isEmpty()) {
            FrameLayout.LayoutParams ra = new FrameLayout.LayoutParams(Math.round(scW * 0.26f), -1, Gravity.START | Gravity.TOP);
            pmArtA = pmArtAdd(true, ra, sImg, dim, c.optInt("art_zoom", 100), c.optInt("art_x", 0), c.optInt("art_y", 0)); }
        if (!bImg.isEmpty()) {
            FrameLayout.LayoutParams rb = new FrameLayout.LayoutParams(-1, Math.round(scH * 0.22f), Gravity.BOTTOM);
            rb.leftMargin = Math.round(scW * 0.26f);
            pmArtB = pmArtAdd(false, rb, bImg, dim, c.optInt("art_zoom2", 100), c.optInt("art_x2", 0), c.optInt("art_y2", 0)); }
        // Words and the QR code last of all, so a picture never covers them.
        pmSideTx = side; pmBotTx = bot;
        pmLf.addView(side, new FrameLayout.LayoutParams(Math.round(scW * 0.26f), -1, Gravity.START));
        FrameLayout.LayoutParams botTxLp = new FrameLayout.LayoutParams(-1, Math.round(scH * 0.22f), Gravity.BOTTOM);
        botTxLp.leftMargin = Math.round(scW * 0.26f); pmLf.addView(bot, botTxLp);
        pmWordShift(side, c.optInt("text_x", 0), c.optInt("text_y", 0), Math.round(scW * 0.26f), scH);
        pmWordShift(bot, c.optInt("text_x2", 0), c.optInt("text_y2", 0), scW - Math.round(scW * 0.26f), Math.round(scH * 0.22f));
        // each piece of writing where it was put
        String tp = c.optString("text_pos", ""); if (!(";" + tp).contains(";v:2,")) tp = "";   // nudges saved the old way are not a share of the panel
        int sw = Math.round(scW * 0.26f), bw = scW - sw, bh = Math.round(scH * 0.22f);
        pmPiece(lfb, "b", tp, sw, scH); pmPiece(hd, "h", tp, sw, scH); pmPiece(ln, "l", tp, sw, scH);
        pmPiece(bulletBox, "u", tp, sw, scH); pmPiece(qrBox, "q", tp, sw, scH);
        pmPiece(ph, "p", tp, bw, bh); pmPiece(rt, "e", tp, bw, bh);

        addContentView(pmLf, new FrameLayout.LayoutParams(-1, -1));
        pmLfFit();
    }
    /** What shows around the shrunk picture. */
    private void pmBackdrop(int colour) { try { if (view != null && view.getParent() instanceof View) ((View) view.getParent()).setBackgroundColor(colour); } catch (Exception ignored) {} }
    /** A picture behind a panel's words, kept whole, placed by zoom and the two nudges. */
    private android.widget.ImageView pmArtA, pmArtB;
    private int[] pmPlaceA = { 100, 0, 0 }, pmPlaceB = { 100, 0, 0 };
    private FrameLayout pmSideWrap, pmLayerA, pmLayerB;
    private View pmSideTx, pmBotTx;
    private android.widget.ImageView pmArtAdd(boolean side, FrameLayout.LayoutParams rect, String url, float dim, int z, int ax, int ay) {
        try {
            FrameLayout layer = new FrameLayout(this); layer.setClipChildren(false); layer.setClipToPadding(false);
            layer.setFocusable(false); layer.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            android.widget.ImageView iv = new android.widget.ImageView(this);
            iv.setScaleType(android.widget.ImageView.ScaleType.FIT_XY);
            if (side) { pmPlaceA = new int[]{ z, ax, ay }; pmLayerA = layer; } else { pmPlaceB = new int[]{ z, ax, ay }; pmLayerB = layer; }
            if (dim < 1f) { android.graphics.ColorMatrix m = new android.graphics.ColorMatrix(); m.setScale(dim, dim, dim, 1f);
                iv.setColorFilter(new android.graphics.ColorMatrixColorFilter(m)); }
            layer.addView(iv, new FrameLayout.LayoutParams(1, 1));
            pmLf.addView(layer, rect);
            pmArt(url, iv, true, 0, 0);
            return iv;
        } catch (Exception e) { return null; }
    }
    /** Keep the panels in step with the real screen size once it is known. */
    private void pmLfFit() {
        try { if (pmLf == null || pmLf.getChildCount() < 2) return;
            View parent = (View) pmLf.getParent(); int W = parent != null ? parent.getWidth() : 0, H = parent != null ? parent.getHeight() : 0;
            if (W <= 0 || H <= 0) { android.util.DisplayMetrics dm = getResources().getDisplayMetrics(); W = dm.widthPixels; H = dm.heightPixels; }
            View side = pmLf.getChildAt(0), bot = pmLf.getChildAt(1);
            FrameLayout.LayoutParams a = (FrameLayout.LayoutParams) side.getLayoutParams(); a.width = Math.round(W * 0.26f); side.setLayoutParams(a);
            FrameLayout.LayoutParams b = (FrameLayout.LayoutParams) bot.getLayoutParams(); b.height = Math.round(H * 0.22f); b.leftMargin = Math.round(W * 0.26f); bot.setLayoutParams(b);
            final int fw = W, fh = H;
            if (pmLayerA != null) { FrameLayout.LayoutParams la = (FrameLayout.LayoutParams) pmLayerA.getLayoutParams(); la.width = Math.round(fw * 0.26f); pmLayerA.setLayoutParams(la); }
            if (pmLayerB != null) { FrameLayout.LayoutParams lb = (FrameLayout.LayoutParams) pmLayerB.getLayoutParams(); lb.height = Math.round(fh * 0.22f); lb.leftMargin = Math.round(fw * 0.26f); pmLayerB.setLayoutParams(lb); }
            if (pmSideTx != null) { FrameLayout.LayoutParams st = (FrameLayout.LayoutParams) pmSideTx.getLayoutParams(); st.width = Math.round(fw * 0.26f); pmSideTx.setLayoutParams(st); }
            if (pmBotTx != null) { FrameLayout.LayoutParams bt = (FrameLayout.LayoutParams) pmBotTx.getLayoutParams(); bt.height = Math.round(fh * 0.22f); bt.leftMargin = Math.round(fw * 0.26f); pmBotTx.setLayoutParams(bt); }
            h.post(new Runnable() { @Override public void run() { pmArtLayout(pmArtA); pmArtLayout(pmArtB); } });
        } catch (Exception ignored) {}
    }
    /** Shrink the picture into the top right, or put it back. */
    private void pmVideo(final boolean small) {
        try {
            if (view == null || !(view.getLayoutParams() instanceof FrameLayout.LayoutParams)) return;
            final View parent = (View) view.getParent(); if (parent == null) return;
            final int W = parent.getWidth(), H = parent.getHeight(); if (W <= 0 || H <= 0) return;
            FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(-1, -1);
            if (small && pmWeb == null) { p = new FrameLayout.LayoutParams(Math.round(W * 0.74f), Math.round(H * 0.78f));
                p.leftMargin = Math.round(W * 0.26f); p.topMargin = 0; }
            else if (small) {
                // the stage is 1920 by 1080, kept in shape and centred; its picture window starts 499 across and is 842 tall
                float sc = Math.min(W / 1920f, H / 1080f); int ox = Math.round((W - 1920f * sc) / 2f), oy = Math.round((H - 1080f * sc) / 2f);
                int l = (int) Math.floor(ox + 499f * sc), t = oy, r = Math.min(W, (int) Math.ceil(ox + 1920f * sc)), b = Math.min(H, (int) Math.ceil(oy + 842f * sc));
                p = new FrameLayout.LayoutParams(Math.max(1, r - l), Math.max(1, b - t)); p.leftMargin = l; p.topMargin = t; }
            p.gravity = Gravity.TOP | Gravity.START;
            view.setLayoutParams(p);
        } catch (Exception ignored) {}
    }
    private void pmNextAfter(JSONObject c) {
        int first = c.optInt("first_min", 0), every = Math.max(1, c.optInt("every_min", 20));
        pmNextAt = (first > 0 ? first : every) * 60L; pmPlayed = 0;
        h.postDelayed(pmTick, 1000);
        pmLog("ready: first after " + (pmNextAt / 60) + " min, waiting" + (pmIsLf ? " (L-frame)" : ""));
    }
    /** Most times a day on this TV, counted across channels. */
    private boolean pmCapHit() {
        try { int cap = pmCfg == null ? 0 : pmCfg.optInt("max_per_day", 0); if (cap <= 0) return false;
            android.content.SharedPreferences sp = getSharedPreferences("byo_ui", MODE_PRIVATE);
            String day = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(new java.util.Date());
            if (!day.equals(sp.getString("promo_day", ""))) { sp.edit().putString("promo_day", day).putInt("promo_n", 0).apply(); return false; }
            return sp.getInt("promo_n", 0) >= cap;
        } catch (Exception e) { return false; }
    }
    private void pmCapAdd() {
        try { android.content.SharedPreferences sp = getSharedPreferences("byo_ui", MODE_PRIVATE);
            String day = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(new java.util.Date());
            int n = day.equals(sp.getString("promo_day", "")) ? sp.getInt("promo_n", 0) : 0;
            sp.edit().putString("promo_day", day).putInt("promo_n", n + 1).apply();
        } catch (Exception ignored) {}
    }
    private boolean pmBusy() { return (lookC && cShown()) || (!lookC && view != null && view.isControllerFullyVisible()) || epPanelShowing() || upNextShowing() || unavailableShown || inPip; }
    private int pmShown = 0;
    private void promoShow() {
        if (pmIsLf) {
            // The shared drawing is loaded when the player opens, minutes before it is needed. If it is somehow not
            // ready yet, wait up to three seconds, then give up on it and draw the built-in panels instead.
            if (pmWeb != null && !pmWebReady) {
                if (pmWebTries < 15) { pmWebTries++;
                    if (!pmWebWaiting) { pmWebWaiting = true; h.postDelayed(new Runnable() { @Override public void run() { pmWebWaiting = false; if (!pmOn && pmIsLf && pmCfg != null) promoShow(); } }, 200); }
                    return; }
                pmLog("the shared L-frame page did not come up, using the built-in panels"); pmWebDrop();
            }
            if (pmWeb == null && pmLf == null && pmCfg != null) pmBuildLf(pmCfg, pmAmb, pmOnLight);
            if (pmLfLayer() == null) return;
        } else if (pmView == null) return;
        pmOn = true; pmShown++; pmCapAdd();
        pmLog("shown " + pmShown + (pmShown == 1 ? " time" : " times") + ", last after " + pmPlayed + " s of playing" + (pmIsLf ? (pmWeb != null ? " (L-frame, shared drawing)" : " (L-frame, built-in panels)") : ""));
        pmHideAt = pmPlayed + Math.max(5, pmCfg.optInt("show_sec", 12));
        if (pmIsLf) { final View lay = pmLfLayer(); if (lay == pmLf) pmLfFit(); pmBackdrop(pmBack(pmCfg));
            // make sure the drawing is fitted to the screen as it is right now
            if (pmWeb != null) { try { pmWeb.evaluateJavascript("try{PromoStageHost.redraw()}catch(e){}", null); } catch (Throwable ignored) {} }
            lay.animate().cancel(); lay.setAlpha(0f); lay.setVisibility(View.VISIBLE); lay.animate().alpha(1f).setDuration(300).start();
            h.postDelayed(new Runnable() { @Override public void run() { if (pmOn) pmVideo(true); } }, 60); return; }
        pmView.setAlpha(0f); pmView.setTranslationY(pmTop ? -dp(40) : dp(40)); pmView.setVisibility(View.VISIBLE); pmView.animate().alpha(1f).translationY(0).setDuration(450).start();
        try { if (view != null && view.getSubtitleView() != null) view.getSubtitleView().setBottomPaddingFraction(0.2f); } catch (Exception ignored) {} }
    private void promoHide() {
        if (pmIsLf) { pmOn = false; pmHeld = false; pmNextAt = pmPlayed + Math.max(1, pmCfg.optInt("every_min", 20)) * 60L;
            final View lay = pmLfLayer();
            if (lay != null) lay.animate().alpha(0f).setDuration(260).withEndAction(new Runnable() { @Override public void run() { if (!pmOn) lay.setVisibility(lay instanceof android.webkit.WebView ? View.INVISIBLE : View.GONE); } }).start();
            pmVideo(false); h.postDelayed(new Runnable() { @Override public void run() { if (!pmOn) pmBackdrop(0xFF000000); } }, 320); return; }
        if (pmView == null) return; pmOn = false; pmHeld = false; pmNextAt = pmPlayed + Math.max(1, pmCfg.optInt("every_min", 20)) * 60L;
        pmView.animate().alpha(0f).translationY(pmTop ? -dp(40) : dp(40)).setDuration(350).withEndAction(() -> { if (!pmOn && pmView != null) pmView.setVisibility(View.GONE); }).start();
        try { if (view != null && view.getSubtitleView() != null) view.getSubtitleView().setBottomPaddingFraction(androidx.media3.ui.SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION); } catch (Exception ignored) {} }
    private final Runnable pmTick = new Runnable() { @Override public void run() {
        if (finishing) return; h.postDelayed(this, 1000);
        try {
            // Every 20 seconds of live TV, have the app page behind this player check in with support, so a Save or
            // "Show on that TV" in the console gets here even if Android is slowing the hidden page's own timer.
            if (live && (++pmPoke % 20) == 0) MainActivity.pagePoke("try{window.__byoQuick&&window.__byoQuick()}catch(e){}");
            if (!pmOn && !pmHeld) promoEnsureLatest();
            if (pmCfg == null) return;
            boolean playing = player != null && player.isPlaying(), busy = pmBusy();
            if (pmOn) { if (pmHeld) return; if (!playing || (busy && !pmIsLf) || pmPlayed >= pmHideAt) promoHide(); else pmPlayed++; return; }
            if (!playing) return; pmPlayed++;
            if (pmPlayed == pmNextAt && busy) pmLog("due at " + pmPlayed + " s but the on-screen panels were open");
            if (pmPlayed == pmNextAt && pmCapHit()) pmLog("due at " + pmPlayed + " s but today's limit was reached");
            if (pmPlayed >= pmNextAt && !busy && (pmForce || !pmCapHit())) { pmForce = false; promoShow(); }
        } catch (Exception ignored) {} } };

    private int dp(int v) { return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics())); }
}
