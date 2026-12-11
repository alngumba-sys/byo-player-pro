    /* ============================================================================
       Multi-connection library. When "Combine connections" is on, every saved
       connection that is switched on (M3U, Xtream, Emby, Jellyfin) is loaded and
       merged into one Live / Movies / Series library:
       - the same movie or series from two sources shows ONCE (TMDB / IMDb id,
         else cleaned title + year), the same live channel shows once (tvg-id,
         else cleaned channel name);
       - the copy from the highest connection in the list is the one that plays,
         the other copies are kept as backups for automatic failover;
       - a series that exists on two sources shows every season and episode from
         both, without repeats;
       - each item remembers its own source so playback, seasons and episodes
         are always fetched from the right server.
       ============================================================================ */
    // Xtream category names: { live:{id:name}, vod:{...}, series:{...} } (empty maps on failure, never blocks for long)
    function xtreamCats(api, cb){ var maps={live:{},vod:{},series:{}}, left=3, fired=false;
        var t=setTimeout(function(){ if(!fired){ fired=true; cb(maps); } }, 20000);
        [['live','get_live_categories'],['vod','get_vod_categories'],['series','get_series_categories']].forEach(function(k){
            Net.fetchJSON(api.cats(k[1]), function(arr){ if(Array.isArray(arr)) arr.forEach(function(c){ if(c&&c.category_id!=null&&c.category_name) maps[k[0]][String(c.category_id)]=String(c.category_name).trim(); }); fin(); }, function(){ fin(); }); });
        function fin(){ if(--left===0&&!fired){ fired=true; clearTimeout(t); cb(maps); } } }
    function catApply(list, m){ var n=0; if(!list||!m) return 0; for(var i=0;i<list.length;i++){ var it=list[i], g=String(it.genre||''), mm=g.match(/^Cat (.+)$/); if(mm&&m[mm[1]]){ it.genre=m[mm[1]]; n++; } } return n; }
    window.__byoXtreamCats=function(api, done){ xtreamCats(api, function(m){ var n=catApply(S.live,m.live)+catApply(S.movies,m.vod)+catApply(S.series,m.series); done&&done(n); }); };
    var Multi=(function(){
        var REG={};                 // emby/jellyfin item id -> api of the server it belongs to
        var report=[];              // last load result per source
        var curLoad=null, loading=false, tok=0, lastList=null, lastResults=null, lastTok=0, lastOnly=null;
        function st(){ return Store.settings||(Store.settings={}); }
        function on(){ return !!st().combineSources; }
        function keyOf(pl){ return pl.mode+'|'+(pl.mode==='m3u'?(pl.url||''):((pl.server||'')+'|'+(pl.user||''))); }
        function included(){ return (Store.savedPlaylists||[]).filter(function(p){ return !p.off; }); }
        function plName(pl){ if(pl.mode==='plex'&&!pl.name) return 'Plex: '+(pl.user||'account'); if(pl.mode==='stalker'&&!pl.name){ try{ return 'MAG portal: '+new URL(pl.server).host; }catch(e){ return 'MAG portal'; } } return pl.name||(pl.mode==='xtream'?'Xtream: '+(pl.user||''):(isEmbyMode(pl.mode)?embyLabel(pl.mode)+': '+(pl.user||''):'M3U playlist')); }
        function kindOf(pl){ return isEmbyMode(pl.mode)?'emby':(pl.mode==='xtream'?'xtream':(pl.mode==='stalker'?'stalker':(pl.mode==='plex'?'plex':'m3u'))); }
        function reg(id){ return REG[id]||null; }
        function n(x){ return (x||0).toLocaleString(); }

        // ---------- saved copy of the library: instant start, quiet refresh ----------
        // After a full load the library is kept on the TV (IndexedDB). On the next launch it is shown
        // straight away; it is only downloaded again when the copy is more than 6 hours old, and then
        // quietly in the background, swapped in when you are not in the middle of browsing.
        var lastKeyAt=0;
        // How old the saved library may get before a quiet refresh at start. Settings > Playlists > Refresh library.
        function snapMaxAge(){ var v=''; try{ v=st().libRefresh||''; }catch(_e){} return v==='start'?0:v==='day'?24*3600e3:v==='manual'?Infinity:7*24*3600e3; }
        try{ document.addEventListener('keydown',function(){ lastKeyAt=Date.now(); },true); document.addEventListener('pointerdown',function(){ lastKeyAt=Date.now(); },true); }catch(_e){}
        var Snap={
            open:function(cb){ try{ if(!window.indexedDB) return cb(null); var r=indexedDB.open('byo_lib',1); r.onupgradeneeded=function(){ try{ r.result.createObjectStore('snap'); }catch(_e){} }; r.onsuccess=function(){ cb(r.result); }; r.onerror=function(){ cb(null); }; r.onblocked=function(){ cb(null); }; }catch(e){ cb(null); } },
            put:function(v,cb,key){ Snap.open(function(db){ if(!db) return cb&&cb(false); try{ var tx=db.transaction('snap','readwrite'); tx.objectStore('snap').put(v,key||'lib'); tx.oncomplete=function(){ try{ db.close(); }catch(_e){} cb&&cb(true); }; tx.onerror=tx.onabort=function(){ try{ db.close(); }catch(_e){} cb&&cb(false); }; }catch(e){ cb&&cb(false); } }); },
            get:function(cb,key){ Snap.open(function(db){ if(!db) return cb(null); try{ var rq=db.transaction('snap','readonly').objectStore('snap').get(key||'lib'); rq.onsuccess=function(){ try{ db.close(); }catch(_e){} cb(rq.result||null); }; rq.onerror=function(){ try{ db.close(); }catch(_e){} cb(null); }; }catch(e){ cb(null); } }); } };
        function snapOk(pl){ return pl&&(pl.mode==='m3u'||pl.mode==='xtream'); }   // sources whose items play straight from the saved copy
        function libSig(list){ return (on()?'C:':'S:')+list.map(keyOf).join('\n'); }
        function bootList(){ if(on()) return included(); var c=Store.cfg||{}; if(!c.mode||c.mode==='multi') return [];
            return [{mode:c.mode,url:c.url,epg:c.epg,server:c.server,user:c.user,pass:c.pass,name:c.name}]; }
        function libFingerprint(a){ a=a||[]; var h=a.length+'|', step=Math.max(1,Math.floor(a.length/200));
            for(var i=0;i<a.length;i+=step){ var x=a[i]; h+=(x.id||'')+(x.url||'')+(x.title||x.name||'')+'|'; } return h; }
        // Launch diagnostics (shown in Settings > About as "Library:") -- says whether the saved copy
        // was used, how long it took to read, or why it was downloaded again instead.
        function libLog(msg){ try{ var t=new Date(); function p2(n){ return (n<10?'0':'')+n; } (S._libLog=S._libLog||[]).push(p2(t.getHours())+':'+p2(t.getMinutes())+':'+p2(t.getSeconds())+' '+msg); if(S._libLog.length>10) S._libLog.shift(); }catch(e){} }
        // The saved copy is kept small: empty fields and the default channel text are left out, and the long
        // start of every link and picture address (server, username, password) is stored once in a table.
        // Smaller copy = less memory while saving (a big save could close the screen engine on a TV) and a faster start.
        var snapT=null, snapAtNext=0;   // snapAtNext: keep the copy's age when playlists were kept from it, so they still refresh after a day
        function saveSnap(list){ if(!list.length||!list.some(snapOk)) return;
            clearTimeout(snapT); snapT=setTimeout(function(){ snapT=null; try{
                if(S._libHead&&!pendingSwap) return;          // only the small quick-start lists are loaded right now: never save those as the library
                var lib=pendingSwap||S; var t0=Date.now();
                function packer(){ var pre=[], preIx={}, keys=[], keyIx={};
                    function shrink(u){ u=String(u); var c=u.lastIndexOf('/'); if(c<8) return u; var h=u.slice(0,c+1), n=preIx[h]; if(n==null){ n=preIx[h]=pre.length; pre.push(h); } return '^'+n+'^'+u.slice(c+1); }
                    function rep(k,v){
                        if(k==='_src'){ if(!(v&&v.key)) return undefined; var si=keyIx[v.key]; if(si==null){ si=keyIx[v.key]=keys.length; keys.push(v.key); } return si; }
                        if(k.length>1&&k.charAt(0)==='_'&&k.charAt(1)==='_') return undefined;     // per-session caches
                        if(k==='_mergedSeasons'||k==='_bdTried'||k==='_bd'||k==='_origIdx') return undefined;
                        if(v===null||v==='') return (/^\d+$/.test(k))?v:undefined;
                        if((k==='url'||k==='logo'||k==='thumb'||k==='art')&&typeof v==='string'&&v.length>40&&v.charAt(0)!=='^') return shrink(v);
                        if(k==='desc'&&typeof v==='string'&&/^(Live channel|Channel) from /.test(v)) return undefined;
                        return v; }
                    return { pre:pre, keys:keys, rep:rep }; }
                var pk=packer(), pre=pk.pre, keys=pk.keys;
                var json=JSON.stringify({live:lib.live,movies:lib.movies,series:lib.series}, pk.rep);
                var mb=(json.length/1048576).toFixed(1);
                var part={}; Object.keys(PARTIAL).forEach(function(k){ var P=PARTIAL[k]; if(!P) return; part[k]={ cats:P.cats||null, lim:P.lim, web:!!P.web,
                    movies:P.movies?{ full:P.movies.full, kept:P.movies.kept, total:P.movies.total }:null, series:P.series?{ full:P.series.full, kept:P.series.kept, total:P.series.total }:null }; });
                Snap.put({ v:2, sig:libSig(list), at:(snapAtNext||Date.now()), pre:pre, keys:keys, part:part, json:json }, function(ok){ libLog(ok?('saved copy '+mb+' MB in '+(Date.now()-t0)+'ms'):('saving copy FAILED ('+mb+' MB)')); });
                json=null;
                // Quick-start copy: only the titles Home showed (a few hundred KB), so Home can open at once on the next
                // launch while the whole library is still being read. Written only when Home has been drawn this session.
                try{ var seen=S._homeSeen; if(seen&&((seen.m&&seen.m.length)||(seen.s&&seen.s.length))){
                    var inLib=function(arr,pool){ var ok={}; pool.forEach(function(x){ ok[x.id]=1; }); return (arr||[]).filter(function(x){ return x&&ok[x.id]; }); };
                    var seenM=[], seenS=[], dupM={}, dupS={};
                    inLib(seen.m,lib.movies).forEach(function(x){ if(!dupM[x.id]){ dupM[x.id]=1; seenM.push(x); } }); inLib(seen.s,lib.series).forEach(function(x){ if(!dupS[x.id]){ dupS[x.id]=1; seenS.push(x); } });
                    if(seenM.length+seenS.length>=8){ var hp=packer(); var hj=JSON.stringify({live:[],movies:seenM,series:seenS}, hp.rep);
                        Snap.put({ v:1, sig:libSig(list), at:Date.now(), pre:hp.pre, keys:hp.keys, json:hj }, function(ok2){ libLog(ok2?('quick start copy '+(hj.length/1024).toFixed(0)+' KB'):'quick start copy FAILED'); }, 'head'); } } }catch(_e){}
            }catch(e){ libLog('saving copy threw '+(e&&e.message||e)); } }, 6000); }
        function srcMapFor(list){ var m={}; list.forEach(function(pl,i){ var k=keyOf(pl), sc={ idx:i, key:k, name:plName(pl), kind:kindOf(pl), api:null };
            if(pl.mode==='xtream'){ try{ sc.api=xtreamApi(pl.server,pl.user,pl.pass); }catch(_e){} }
            else if(pl.mode==='m3u'){ var sx=window.__splitXtream&&window.__splitXtream(pl.url||''); if(sx){ try{ sc.api=xtreamApi(sx.server,sx.user,sx.pass); }catch(_e){} } } m[k]=sc; }); return m; }
        function revive(d, list, pre, part, keys){ var m=srcMapFor(list); pre=pre||[]; keys=keys||[];
            function grow(u){ if(typeof u!=='string'||u.charAt(0)!=='^') return u; var e=u.indexOf('^',1); if(e<0) return u; var h=pre[+u.slice(1,e)]; return h==null?u:h+u.slice(e+1); }
            function fix(it){ if(!it) return; if(typeof it._src==='number') it._src=m[keys[it._src]]; else if(typeof it._src==='string') it._src=m[it._src];
                if(it.url) it.url=grow(it.url); if(it.logo) it.logo=grow(it.logo); if(it.thumb) it.thumb=grow(it.thumb); if(it.art) it.art=grow(it.art);
                (it._alts||[]).forEach(fix); (it.seasons||[]).forEach(function(se){ (se&&se.episodes||[]).forEach(fix); }); }
            d.live.forEach(function(c){ fix(c); if(c.desc==null&&c._src) c.desc='Live channel from '+c._src.name+'.'; if(c.epgGenre===undefined) c.epgGenre=null; if(c.tvgId===undefined) c.tvgId=''; });
            d.movies.forEach(fix); d.series.forEach(function(x){ fix(x); if(x.seasons===undefined) x.seasons=null; });
            // titles that were cut at load time stay reachable after a restart (genre loading and full search)
            PARTIAL={}; Object.keys(part||{}).forEach(function(k){ var p=part[k], sc=m[k]; if(!p||!sc||!sc.api) return;
                var out={ movies:d.movies.filter(function(x){ return x._src===sc; }), series:d.series.filter(function(x){ return x._src===sc; }) };
                PARTIAL[k]={ api:sc.api, src:sc, idx:sc.idx, out:out, lim:p.lim||8, cats:p.cats||null, web:!!p.web,
                    movies:p.movies?{ full:p.movies.full, kept:p.movies.kept, total:p.movies.total, done:{}, searched:{} }:null,
                    series:p.series?{ full:p.series.full, kept:p.series.kept, total:p.series.total, done:{}, searched:{} }:null }; });
            var fx=null; list.forEach(function(pl){ if(pl.mode==='xtream'&&!fx){ var sc=m[keyOf(pl)]; fx=sc&&sc.api; } }); return fx; }
        // Fresh data from a background refresh: swap it in only when it changed, and only when the viewer is
        // not mid-browse (watching something, in Settings, or no button pressed for 15 s).
        var pendingSwap=null, swapT=null;
        function trySwap(){ clearTimeout(swapT); if(!pendingSwap) return;
            var av=document.querySelector('.view.active-view'), id=av?av.id:'';
            var busy=Date.now()-lastKeyAt<15000 && !/view-(player|settings|mvplay)/.test(id);
            if(busy){ swapT=setTimeout(trySwap,5000); return; }
            var p=pendingSwap; pendingSwap=null;
            S.live=p.live; S.movies=p.movies; S.series=p.series; S.replay=[]; S.emby=p.emby; S.xtream=p.xtream;
            try{ renderAll(); }catch(_e){} try{ window.__byoLibTick&&window.__byoLibTick(); }catch(_e){} }

        // ---------- title matching ----------
        function normTitle(t){ t=String(t||'').replace(/^\s*(\[[A-Z]{2,3}\]|\|[A-Z]{2,3}\||[A-Z]{2,3}\s*[|\-]\s+)\s*/,'').toLowerCase();   // "EN | ", "[EN]", "|EN|", "FR - "
            t=t.replace(/\((19|20)\d\d\)|\[(19|20)\d\d\]/g,' ');
            t=t.replace(/\b(4k|uhd|hdr|fhd|hd|sd|1080p?|720p?|480p?|multi[- ]?sub|multi|vostfr|dubbed|subbed|x26[45]|hevc)\b/g,' ');
            t=t.replace(/&/g,' and ').replace(/[^a-z0-9]+/g,' ').replace(/^the /,'').trim();
            return t; }
        function yearOf(it){ var y=String(it.year||'').match(/(19|20)\d\d/); if(y) return y[0];
            var m=String(it.title||'').match(/[\(\[]((19|20)\d\d)[\)\]]/); return m?m[1]:''; }

        // ---------- loading one source ----------
        function tagItems(arr, idx, src){ arr.forEach(function(it){ if(idx) it.id=String(it.id)+'~'+idx; it._src=src; }); return arr; }
        // ---------- crash guard ----------
        // A connection too big for this device (e.g. a huge provider playlist on a TV) can crash the web engine
        // while it is read, and the app would then reload and crash again forever. The loading steps and the
        // connections in flight are written through the Android app (kept even if the engine crashes); on the
        // next start a connection that was being read during a crash gets a strike, and after 2 it is switched
        // off and reported to support ("Closed the app while loading"). Retry from support switches it back on.
        var AB=window.ByoAndroid, inflight={};
        function crumb(m){ try{ if(AB&&AB.crumb) AB.crumb(String(m)); }catch(e){} try{ libLog(m); }catch(e){} }
        function phase(key, ph){ if(ph) inflight[key]=ph; else delete inflight[key]; try{ if(AB&&AB.setMark) AB.setMark('inflight', JSON.stringify(inflight)); }catch(e){} }
        function strikesGet(){ try{ return JSON.parse((AB&&AB.getMark&&AB.getMark('strikes'))||'{}')||{}; }catch(e){ return {}; } }
        function strikesSet(o){ try{ if(AB&&AB.setMark) AB.setMark('strikes', JSON.stringify(o)); }catch(e){} }
        var CRASH_ERR='Closed the app while loading (too big for this device). Retry to load it again.';
        function crashCheck(){ try{ if(!(AB&&AB.getMark)) return;
            var gone=+AB.getMark('engineGoneAt')||0, prev={}; try{ prev=JSON.parse(AB.getMark('inflight')||'{}')||{}; }catch(e){}
            AB.setMark('inflight','{}');
            if(!gone||Date.now()-gone>10*60000||!Object.keys(prev).length) return;
            AB.setMark('engineGoneAt','');
            var keys=Object.keys(prev), sus=keys.filter(function(k){ return prev[k]==='read'; }); // only a connection being read into the page can close it; downloads run outside the page
            // Closed while a connection's movies and series were being read (live TV was already in): keep the
            // connection on, and load half as many titles for it from now on (newest first; the rest stay
            // reachable by category and search).
            var vods=keys.filter(function(k){ return prev[k]==='vod'; });
            if(vods.length){ var vc=vodCuts(); vods.forEach(function(k){ vc[k]=Math.min(3,(vc[k]||0)+1); var nm1=k.split('|')[0]; (Store.savedPlaylists||[]).forEach(function(pl){ if(keyOf(pl)===k) nm1=plName(pl); });
                    crumb('app closed while reading movies and series for '+nm1+': loading fewer titles from now on (step '+vc[k]+')'); }); vodCutsSet(vc); }
            if(!sus.length){ if(!vods.length) crumb('app closed while connections were downloading (none blamed)'); return; }
            var st=strikesGet(), changed=false;
            sus.forEach(function(k){ st[k]=(st[k]||0)+1; var nm0=k.split('|')[0]; (Store.savedPlaylists||[]).forEach(function(pl){ if(keyOf(pl)===k) nm0=plName(pl); }); crumb('crash while loading '+nm0+' (strike '+st[k]+')');
                if(st[k]>=2){ (Store.savedPlaylists||[]).forEach(function(pl){ if(keyOf(pl)===k&&!pl.off){ pl.off=true; pl.crashErr=CRASH_ERR; changed=true; crumb('switched off '+plName(pl)+' after 2 crashes');
                    setTimeout(function(){ try{ setToast(plName(pl)+' was switched off: it closed the app while loading.'); }catch(_e){} },4000); } }); } });
            strikesSet(st); if(changed) Store.save();
        }catch(e){} }
        function vodCuts(){ try{ return JSON.parse((AB&&AB.getMark&&AB.getMark('vodcut'))||'{}')||{}; }catch(e){ return {}; } }
        function vodCutsSet(o){ try{ if(AB&&AB.setMark) AB.setMark('vodcut', JSON.stringify(o)); }catch(e){} }
        function strikeClear(key){ var st=strikesGet(); if(st[key]){ delete st[key]; strikesSet(st); } }
        // M3U in the Android app: download natively to a file, check its size against what this device can hold,
        // trim huge playlists to live channels natively, and only then read it into the page.
        function m3uText(url, src, ok, bad){
            var MB=1048576;
            function readFile(path, sz){ phase(src.key,'read'); crumb('reading '+src.name+': '+(sz/MB).toFixed(1)+' MB');
                var x=new XMLHttpRequest(); try{ x.open('GET',path,true); }catch(e){ return bad(window.__netErrText('read')); }
                x.onload=function(){ var t=x.responseText; x=null; if(t&&t.length) ok(t); else bad('The playlist is empty.'); };
                x.onerror=function(){ bad('Could not read the downloaded playlist.'); }; x.send(); }
            if(!(AB&&AB.fetchToFile&&window.__nativeFetch)){
                return Net.fetchText(url,function(txt){ crumb('downloaded '+src.name+': '+(String(txt).length/MB).toFixed(1)+' MB'); phase(src.key,'read'); ok(txt); },bad); }
            var lim=8; try{ lim=+AB.m3uLimitMb()||8; }catch(e){}
            var started=window.__nativeFetch(url,function(st,detail,path){
                if(st!=='ok'||!path) return bad(window.__netErrText(detail));
                var sz=+((String(detail||'').match(/size:(\d+)/)||[])[1])||0;
                crumb('downloaded '+src.name+': '+(sz/MB).toFixed(1)+' MB (this device reads up to '+lim+' MB)');
                if(!sz||sz<=lim*MB||!AB.slimM3U) {
                    if(sz>lim*MB) return bad('This playlist is too big for this device ('+Math.round(sz/MB)+' MB). Add it with the provider\'s Xtream login instead.');
                    return readFile(path,sz); }
                phase(src.key,'slim'); crumb('trimming '+src.name+' to fit this device');
                var id='s'+Date.now()+Math.floor(Math.random()*1e6);
                window.__byoFetchCbs[id]=function(s2,d2,p2){
                    if(s2!=='ok'||!p2) return bad('This playlist is too big for this device ('+Math.round(sz/MB)+' MB). Add it with the provider\'s Xtream login instead.');
                    function num(k){ return +((String(d2).match(new RegExp(k+':(\\d+)'))||[])[1])||0; }
                    var nsz=num('size'), kept=num('kept')+num('movies')+num('series'), dropped=num('dropped');
                    crumb('trimmed '+src.name+': '+(nsz/MB).toFixed(1)+' MB, '+num('kept')+' live, '+num('movies')+' movies, '+num('series')+' episodes kept, '+dropped+' left out');
                    if(!kept) return bad('This playlist has no live channels this device can hold ('+Math.round(sz/MB)+' MB of movies and series). Add it with the provider\'s Xtream login instead.');
                    if(nsz>lim*2*MB) return bad('This playlist is too big for this device even with live channels only ('+Math.round(nsz/MB)+' MB). Add it with the provider\'s Xtream login instead.');
                    out_trim[src.key]=dropped; readFile(p2,nsz); };
                try{ AB.slimM3U(id,path,lim*2*MB); }catch(e){ delete window.__byoFetchCbs[id]; bad('This playlist is too big for this device.'); } });
            if(!started) Net.fetchText(url,function(txt){ phase(src.key,'read'); ok(txt); },bad);
        }
        var out_trim={};
        // A trimmed M3U from an Xtream panel (get.php?username=..&password=..): its movies and series come from the
        // provider's own lists instead. Those lists are far smaller (no episodes until a show is opened).
        function nativeJSON(url, maxMB, ok, bad){
            if(!(AB&&AB.fetchToFile&&window.__nativeFetch)) return Net.fetchJSON(url,ok,bad);
            if(!window.__nativeFetch(url,function(st,detail,path){
                if(/^too-big:/.test(String(detail||''))) return bad('too-big:'+((+String(detail).slice(8))/1048576).toFixed(1));
                if(st!=='ok'||!path) return bad(detail);
                var sz=+((String(detail||'').match(/size:(\d+)/)||[])[1])||0;
                if(sz>maxMB*1048576) return bad('too-big:'+(sz/1048576).toFixed(1));
                var x=new XMLHttpRequest(); try{ x.open('GET',path,true); }catch(e){ return bad('read'); }
                x.onload=function(){ var j=null; try{ j=JSON.parse(x.responseText); }catch(e){} x=null; if(j) ok(j); else bad('json'); };
                x.onerror=function(){ bad('read'); }; x.send(); }, maxMB*1048576)) Net.fetchJSON(url,ok,bad); }
        // A reload brings the live channels first; this connection's movies and series follow some seconds later.
        // Until they arrive, the titles it supplied last time stay in the library (and in the saved copy), so
        // Movies and Series do not empty out on every refresh. If the new lists never arrive, the old ones remain.
        // What the loading screen shows while movies and series load behind live TV: one state per kind.
        var VS=window.__byoVod={ n:0, refresh:false, movies:null, series:null };
        function vodStat(kind, st, meta){ if(kind) VS[kind]={ st:st, kept:(meta&&meta.kept)||0, total:(meta&&meta.total)||0 };
            try{ if(window.__byoVodTick) window.__byoVodTick(); }catch(e){} }
        function holdVod(src, out){
            if(S._libHead||out.movies.length||out.series.length) return;
            var k=src.key, own=function(x){ return x&&x._src&&x._src.key===k; };
            var m=(S.movies||[]).filter(own), se=(S.series||[]).filter(own);
            if(!m.length&&!se.length) return;
            out.movies=m; out.series=se; out._held={ movies:m.length>0, series:se.length>0 }; VS.refresh=true;
            crumb(src.name+': keeping '+m.length+' movies and '+se.length+' series on screen while the new lists load'); }
        // The old titles are let go just before the new list is read into memory, never earlier and never later:
        // a TV with little memory cannot hold two copies of a 95,000-title list at once.
        function dropHeld(src, out, kind){
            if(!(out._held&&out._held[kind])) return; out._held[kind]=false; out[kind]=[];
            var k=src.key; S[kind]=(S[kind]||[]).filter(function(x){ return !(x&&x._src&&x._src.key===k); }); }
        function vodLater(pl, src, out, idx){
            VS.n++; VS.movies={ st:'load' }; VS.series={ st:'load' }; vodStat();
            // One heavy job at a time where possible: give the other connections up to 30 seconds to finish their own
            // load first (a TV with little memory closed the screen when these lists were read while another connection
            // was still coming in). Never longer: a connection that hangs must not hold movies and series back.
            var myTok=tok, waited=0; (function wait(){ if(loading&&myTok===tok&&waited++<15) return setTimeout(wait,2000); if(waited>1) crumb('movies and series for '+src.name+' waited '+(waited*2)+'s for the other connections'); go(); })();
            // Put what has arrived into the library. `fin` = both lists are in (also saves the copy on the TV); otherwise it
            // is the series list on its own, shown as soon as it is read instead of waiting for the much larger movie list.
            // While another connection is still loading, the lists go into that load's results straight away (a slow
            // or hanging connection used to keep movies and series off screen until it gave up, up to 10 minutes).
            function show(fin, n){
                var arr=null, lst=null, only;
                if(lastResults&&lastResults.indexOf(out)>=0&&lastTok===tok){ arr=lastResults; lst=lastList; }
                else if(lastOnly&&lastOnly.results.indexOf(out)>=0&&lastOnly.tok===tok){ arr=lastOnly.results; lst=lastOnly.list; only=lastOnly.cfg; }
                if(arr&&!loading){
                    if(apply(arr, { quiet:true, keepFilters:true, only:only })&&fin) saveSnap(lst);
                    renderPlaylists(); renderActive(); if(fin) publish();
                    try{ setToast((fin?'Movies and series':'Series')+' added from '+src.name+'.'); }catch(_e){} return; }
                if(loading&&curLoad&&curLoad.tok===tok&&!curLoad.opts.refresh&&curLoad.results.indexOf(out)>=0){
                    try{ apply(curLoad.results.filter(Boolean), { quiet:true, keepFilters:true, only:curLoad.opts.only }); renderActive();
                        crumb((fin?'movies and series':'series')+' for '+src.name+' shown while other connections still load');
                        setToast((fin?'Movies and series':'Series')+' added from '+src.name+'.'); }catch(_e){} return; }   // the load's own finish saves the copy
                if(n<(fin?60:6)) setTimeout(function(){ show(fin, n+1); }, 5000); }
            function go(){ vodViaXtream(pl, src, out, idx, function(){ phase(src.key,null); VS.n=Math.max(0,VS.n-1); if(!VS.n) VS.refresh=false; vodStat();
                if(!(out.movies.length||out.series.length)) return;
                show(true, 0); }, function(){ if(out.series.length) show(false, 0); }); } }
        // Provider list (Xtream JSON) in the Android app: downloaded natively, made compact natively (short keys, no
        // plots, newest titles first when it is over budget), then read into the page.
        function listViaNative(url, kind, budgetMB, src, ok, bad, fullName, pre){
            if(!(AB&&AB.slimXtream&&window.__nativeFetch)) return Net.fetchJSON(url,function(a){ ok(a,''); },bad);
            var MB=1048576;
            if(!window.__nativeFetch(url,function(st,detail,path){
                if(st!=='ok'||!path) return bad(detail||st);
                var id='x'+Date.now()+Math.floor(Math.random()*1e6);
                window.__byoFetchCbs[id]=function(s2,d2,p2){
                    if(s2!=='ok'||!p2) return bad(d2||'slim');
                    function num(k){ return +((String(d2).match(new RegExp(k+':(\\d+)'))||[])[1])||0; }
                    var note=num('kept')<num('total')?(' (newest '+num('kept')+' of '+num('total')+')'):'';
                    crumb(src.name+' '+kind+': '+num('kept')+' of '+num('total')+', '+(num('size')/MB).toFixed(1)+' MB');
                    phase(src.key, kind==='live'?'read':'vod'); if(pre){ try{ pre(); }catch(e){} }
                    var x=new XMLHttpRequest(); try{ x.open('GET',p2,true); }catch(e){ return bad('read'); }
                    x.onload=function(){ var a=null; try{ a=JSON.parse(x.responseText); }catch(e){} x=null; if(Array.isArray(a)) ok(a,note,{kept:num('kept'),total:num('total')}); else bad('json'); };
                    x.onerror=function(){ bad('read'); }; x.send(); };
                try{ if(fullName&&AB.slimXtreamFull) AB.slimXtreamFull(id,path,kind,budgetMB*MB,fullName); else AB.slimXtream(id,path,kind,budgetMB*MB); }catch(e){ delete window.__byoFetchCbs[id]; bad('slim'); } }, 600*MB)) Net.fetchJSON(url,function(a){ ok(a,''); },bad); }
        function cimg(u){ u=u||''; return u.charAt(0)==='~'?('https://image.tmdb.org/t/p/w342/'+u.slice(1)):u; }
        function cx(o){ return { n:(o.n!=null?o.n:o.name)||'', i:(o.i!=null?o.i:(o.stream_id!=null?o.stream_id:o.series_id)), c:(o.c!=null?o.c:o.category_id),
            l:cimg(o.l!=null?o.l:(o.stream_icon||o.cover||'')), x:(o.x||o.container_extension||''), e:(o.e!=null?o.e:(o.epg_channel_id||'')),
            y:(o.y||o.year||o.releaseDate||''), r:(o.r||o.rating||'–'), t:(o.t||o.tmdb_id||o.tmdb||''), g:(o.g||o.genre||'') }; }
        function xLimits(){ var lim=8; try{ lim=+AB.m3uLimitMb()||8; }catch(e){} return lim; }
        function mapX(kind, api, o0, i){ var o=cx(o0);
            if(kind==='movies') return {id:'movie-'+(o.i||i),title:o.n||'Movie',genre:'Cat '+(o.c||''),year:o.y,rating:o.r,plot:'',gi:i,order:i,streamId:o.i,tmdb:o.t,logo:o.l,url:api.vodUrl(o.i,o.x)};
            return {id:'series-'+(o.i||i),title:o.n||'Series',genre:'Cat '+(o.c||''),year:o.y,rating:o.r,plot:'',gi:i,order:i,seasons:null,seriesId:o.i,tmdb:o.t,logo:o.l}; }
        function fullNameOf(src, kind){ var h=0, k=String(src.key); for(var i=0;i<k.length;i++){ h=((h<<5)-h+k.charCodeAt(i))|0; } return kind+'_'+(h>>>0).toString(36); }
        // ---------- titles the TV could not hold at load time ----------
        // PARTIAL[key].movies / .series is set when a provider list was cut to the newest titles. The rest stay
        // reachable: opening a category fetches that whole category, and search looks through the full list
        // kept on the TV. Whatever is found is added to the library for this session.
        var PARTIAL={};
        function partials(kind){ var a=[]; Object.keys(PARTIAL).forEach(function(k){ var P=PARTIAL[k]; if(P&&P[kind]&&!(P.src&&isOffKey(k))) a.push(P); }); return a; }
        function isOffKey(k){ var off=false; (Store.savedPlaylists||[]).forEach(function(pl){ if(keyOf(pl)===k&&pl.off) off=true; }); return off; }
        // ---------- web version (iPhone and browsers) ----------
        // No Android side here: nothing can be trimmed or kept on disk, and a phone browser cannot hold a provider's
        // 100,000-title lists. Live channels load at once (as HLS, which iPhone plays); movies and series load one
        // genre at a time when it is opened. On iPhone, titles in formats Safari cannot play (MKV, AVI) are left out.
        var WEB=!(AB&&AB.fetchToFile), IOS=/iP(hone|od|ad)/.test(navigator.userAgent||'')||(/Macintosh/.test(navigator.userAgent||'')&&('ontouchend' in document));
        window.__byoIsIOSWeb=WEB&&IOS;
        function iosPlayable(u){ return !/\.(mkv|avi|mpg|mpeg|wmv|flv|divx|xvid|ts)(\?|$)/i.test(String(u||'')); }
        window.__byoIosPlayable=iosPlayable;
        function webXtream(sx, pl, src, out, idx, end, fallback){
            var api; try{ api=xtreamApi(sx.server,sx.user,sx.pass); }catch(e){ return fallback(); }
            src.api=api; var base=sx.server.replace(/\/+$/,'');
            function lurl(id){ return base+'/live/'+encodeURIComponent(sx.user)+'/'+encodeURIComponent(sx.pass)+'/'+id+'.m3u8'; }
            var left=2, xcats=null, live=null, failed='';
            crumb('loading '+src.name+' (web) through the provider lists');
            function one(){ if(--left) return;
                if(!live){ crumb(src.name+': provider lists did not answer ('+failed+')'); src.api=null; return fallback(); }
                if(xcats) catApply(live, xcats.live);
                out.live=live; out.movies=[]; out.series=[]; out.ok=true;
                PARTIAL[src.key]={ api:api, src:src, idx:idx, out:out, lim:8, cats:xcats, web:true,
                    movies:{ full:null, kept:0, total:1, done:{}, searched:{} }, series:{ full:null, kept:0, total:1, done:{}, searched:{} } };
                end(); }
            xtreamCats(api, function(m){ xcats=m; one(); });
            Net.fetchJSON(api.liveStreams, function(arr){
                    if(!Array.isArray(arr)){ failed='not a list'; return one(); }
                    live=tagItems(arr.map(function(o0,i){ var o=cx(o0); return {id:'live-'+(o.i||i),name:o.n||'Channel',genre:'Cat '+(o.c||''),logo:o.l,url:lurl(o.i),streamId:o.i,tvgId:o.e,epgGenre:null,order:i,desc:'Live channel from '+src.name+'.'}; }), idx, src);
                    arr=null; one(); },
                function(e){ failed=String(e||'error'); one(); });
        }
        // Web: open Movies / Series and titles simply appear. Genres load one after another in the background
        // until there are enough to browse (on iPhone only the playable ones count).
        var autoBusy={};
        window.__byoAutoFill=function(kind, done){ if(autoBusy[kind]) return; autoBusy[kind]=1;
            var queue=[]; partials(kind).forEach(function(P){ var m=catNamesOf(P,kind); Object.keys(m).forEach(function(id){ if(!P[kind].done[id]) queue.push({P:P,id:id}); }); });
            var tried=0;
            (function next(){ var have=(kind==='movies'?S.movies:S.series).length;
                if(!queue.length||have>=240||tried>=40){ autoBusy[kind]=0; try{ if(kind==='movies') renderMovies(); else renderSeries(); }catch(_e){} if(done) done(have); return; }
                var j=queue.shift(); tried++; j.P[kind].done[j.id]=1;
                var url=(kind==='movies'?j.P.api.vodStreams:j.P.api.seriesList)+'&category_id='+encodeURIComponent(j.id);
                listViaNative(url, kind==='movies'?'movie':'series', j.P.lim, j.P.src, function(arr){ var n=addFound(j.P,kind,arr); arr=null;
                    if(n){ clearTimeout(autoBusy['t'+kind]); autoBusy['t'+kind]=setTimeout(function(){ try{ if(kind==='movies'&&typeof renderMovies==='function') renderMovies(); if(kind==='series'&&typeof renderSeries==='function') renderSeries(); }catch(_e){} },250); }
                    next(); }, function(){ j.P[kind].done[j.id]=0; next(); }); })(); };
        window.__byoWebLazy=function(kind){ return partials(kind).some(function(P){ return P.web; }); };
        function addFound(P, kind, arr){ var listOut=P.out[kind], have={}, idf=kind==='movies'?'streamId':'seriesId', added=[];
            for(var i=0;i<listOut.length;i++) have[String(listOut[i][idf])]=1;
            var base=listOut.length;
            var skipped=0;
            arr.forEach(function(o0,i){ var it=mapX(kind,P.api,o0,base+i); if(have[String(it[idf])]) return; have[String(it[idf])]=1;
                if(IOS&&WEB&&kind==='movies'&&!iosPlayable(it.url)){ skipped++; return; } added.push(it); });
            if(skipped){ P._skipped=(P._skipped||0)+skipped; if(!WEB) try{ setToast(skipped+' '+(skipped===1?'movie is':'movies are')+' in a format iPhone cannot play (MKV) and '+(skipped===1?'is':'are')+' left out. They play on the TV and Android app.'); }catch(_e){} }
            if(!added.length) return 0;
            tagItems(added, P.idx, P.src);
            if(P.cats) catApply(added, kind==='movies'?P.cats.vod:P.cats.series);
            added.forEach(function(it){ listOut.push(it); (kind==='movies'?S.movies:S.series).push(it); });
            try{ Search.invalidate&&Search.invalidate(); }catch(_e){}
            return added.length; }
        function catNamesOf(P, kind){ var m=P.cats&&(kind==='movies'?P.cats.vod:P.cats.series); return m||{}; }
        // Category names the loaded titles do not cover yet, so the genre picker still offers them.
        function extraGenres(kind){ var out=[]; var Ps=partials(kind); if(!Ps.length) return out;
            var seen={}; (kind==='movies'?S.movies:S.series).forEach(function(x){ if(x&&x.genre) seen[String(x.genre).trim().toLowerCase()]=1; });
            Ps.forEach(function(P){ var m=catNamesOf(P,kind); Object.keys(m).forEach(function(id){ var nm=m[id]; if(nm&&!seen[nm.trim().toLowerCase()]){ seen[nm.trim().toLowerCase()]=1; out.push(nm); } }); });
            return out; }
        function fillGenre(kind, genre, cb){ cb=cb||function(){}; if(!genre||genre==='All') return cb(0);
            var Ps=partials(kind), jobs=[];
            Ps.forEach(function(P){ var m=catNamesOf(P,kind), st=P[kind];
                Object.keys(m).forEach(function(id){ var nm=m[id]; if(st.done[id]) return;
                    var hit=false; try{ hit=(typeof matchGenre==='function')?matchGenre({genre:nm},genre):(nm.toLowerCase()===String(genre).toLowerCase()); }catch(e){ hit=nm.toLowerCase()===String(genre).toLowerCase(); }
                    if(hit) jobs.push({P:P,id:id,name:nm}); }); });
            if(!jobs.length) return cb(0);
            var total=0, left=jobs.length; if(!WEB) try{ setToast('Loading all '+(kind==='movies'?'movies':'series')+' in '+genre+'…'); }catch(_e){}
            jobs.forEach(function(j){ j.P[kind].done[j.id]=1;
                var url=(kind==='movies'?j.P.api.vodStreams:j.P.api.seriesList)+'&category_id='+encodeURIComponent(j.id);
                listViaNative(url, kind==='movies'?'movie':'series', j.P.lim, j.P.src, function(arr){ total+=addFound(j.P,kind,arr); arr=null; fin(); },
                    function(e){ j.P[kind].done[j.id]=0; crumb('category '+j.name+' did not load ('+e+')'); fin(); }); });
            function fin(){ if(--left) return; crumb(genre+': '+total+' more '+kind+' loaded'); cb(total); } }
        var deepCache={};
        function deepSearch(q, cb){ q=String(q||'').trim().toLowerCase(); if(q.length<3||!(AB&&AB.searchFull)) return cb(0);
            var jobs=[]; ['movies','series'].forEach(function(kind){ partials(kind).forEach(function(P){ if(!P[kind].searched[q]) jobs.push({P:P,kind:kind}); }); });
            if(!jobs.length) return cb(0);
            var total=0, left=jobs.length;
            jobs.forEach(function(j){ j.P[j.kind].searched[q]=1;
                var id='q'+Date.now()+Math.floor(Math.random()*1e6);
                window.__byoFetchCbs[id]=function(st,detail,path){
                    if(st!=='ok'||!path) return fin();
                    var x=new XMLHttpRequest(); try{ x.open('GET',path,true); }catch(e){ return fin(); }
                    x.onload=function(){ var a=null; try{ a=JSON.parse(x.responseText); }catch(e){} if(Array.isArray(a)) total+=addFound(j.P,j.kind,a); fin(); };
                    x.onerror=fin; x.send(); };
                try{ AB.searchFull(id, j.P[j.kind].full, q, 300); }catch(e){ delete window.__byoFetchCbs[id]; fin(); } });
            function fin(){ if(--left) return; cb(total); } }
        window.__byoExtraGenres=extraGenres;
        window.__byoFillGenre=function(kind, genre){ fillGenre(kind, genre, function(n){ if(!n) return;
            try{ if(kind==='movies'&&S.moviesGenre===genre&&typeof renderMovies==='function') renderMovies(); if(kind==='series'&&S.seriesGenre===genre&&typeof renderSeries==='function') renderSeries(); }catch(_e){}
            if(!WEB) try{ setToast(n+' more '+(kind==='movies'?'movies':'series')+' in '+genre+'.'); }catch(_e){} }); };
        window.__byoDeepSearch=deepSearch;
        // Pictures for the title screen, best first: [url, isWide]. Small list posters are asked for at full size.
        window.__byoHeroArt=function(x){ var out=[]; if(!x) return out;
            function big(u, w){ u=String(u||''); if(/image\.tmdb\.org\/t\/p\//.test(u)) return u.replace(/\/t\/p\/[^\/]+\//,'/t/p/'+w+'/'); if(/[?&]maxWidth=\d+/.test(u)) return u.replace(/maxWidth=\d+/,'maxWidth='+(w==='original'?1400:1920)); return u; }
            var bd=x.backdrop; if(Array.isArray(bd)) bd=bd[0]; if(typeof bd==='string'&&/^https?:/.test(bd)) out.push([big(bd,(window.innerWidth>1100?'original':'w1280')),true]);
            if(x.logo&&/\/Items\/[^\/]+\/Images\/Primary/.test(x.logo)) out.push([x.logo.replace('/Images/Primary','/Images/Backdrop').replace(/maxWidth=\d+/,'maxWidth=1920').replace(/([?&])tag=[^&]*&?/,'$1'),true]);
            try{ var ep=null; (x.seasons||[]).some(function(se){ return (se.episodes||[]).some(function(e){ if(e&&e.thumb&&e.thumb!==x.logo&&e.thumb!==e.art&&/image\.tmdb\.org/.test(e.thumb)){ ep=e; return true; } return false; }); });
                if(ep) out.push([big(ep.thumb,'w1280'),true]); }catch(e){}
            if(x.logo){ var bp=big(x.logo,'original'); if(bp!==x.logo) out.push([bp,false]); out.push([x.logo,false]); }
            return out; };

        // Home banner picture: a wide backdrop fills the banner; a poster is never stretched. It is shown at its real
        // size (never larger) in front of a blurred copy of itself, so nothing is ever pixelated.
        window.__byoHeroHTML=function(src,wide){ if(!src) return ''; var e=function(x){ return String(x).replace(/&/g,'&amp;').replace(/"/g,'&quot;').replace(/</g,'&lt;'); };
            // A wide picture is only stretched across the banner when it is big enough to take it. A small one (some
            // providers send a ~400px "backdrop") is shown at no more than 1.4x its real size over a blurred copy of
            // itself, so it stays clean instead of turning to mush.
            if(wide) return '<img class="h2-feat-bgblur" src="'+e(src)+'" alt="" onerror="this.remove()"/>'
                +'<img class="h2-feat-img wide" src="'+e(src)+'" alt="" onload="var w=this.naturalWidth||0,h=this.naturalHeight||0,c=(this.parentNode&&this.parentNode.clientWidth)||1920; if(w&&c/w>1.45){ this.classList.add(\'soft\'); this.style.width=Math.round(w*1.4)+\'px\'; this.style.maxWidth=\'90%\'; var b=this.previousSibling; if(b&&b.classList) b.classList.add(\'ok\'); } this.classList.add(\'ok\')" onerror="this.remove()"/>';
            return '<img class="h2-feat-bgblur" src="'+e(src)+'" alt="" onload="this.classList.add(\'ok\')" onerror="this.remove()"/>'
                +'<img class="h2-feat-fg" src="'+e(src)+'" alt="" onload="var h=this.naturalHeight||0,w=this.naturalWidth||0; if(h&&h<260||w&&w<170){ this.parentNode.classList.add(\'tiny\'); } this.style.maxHeight=Math.max(120,h)+\'px\'; this.classList.add(\'ok\')" onerror="this.remove()"/>'; };
        // Featured title on Home: find its sharpest picture. Provider movies are asked for their details (wide
        // backdrop, plot) first; otherwise the title-screen list is tried (Emby backdrop, full-size poster).
        window.__byoFeatArt=function(m, done){ if(!m) return;
            function tryList(list){ var i=0; (function next(){ if(i>=list.length) return; var it=list[i++]; if(!it||!it[0]) return next(); var pre=new Image();
                pre.onload=function(){ if(pre.naturalWidth<(it[1]?1000:300)||(it[1]&&pre.naturalWidth<pre.naturalHeight*1.3)) return next(); if(it[1]) m._bd=it[0]; else m._bigPoster=it[0]; done(); };
                pre.onerror=next; pre.src=it[0]; })(); }
            function rest(){ var c=(window.__byoHeroArt?window.__byoHeroArt(m):[]).filter(function(x){ return x[0]!==m.logo; }); tryList(c); if(!m.backdrop) setTimeout(probe, 1500); }
            // This title has no wide picture: look for top-rated titles that do, and show one of them instead
            // (straight away while the viewer is still on the Featured banner, otherwise next time Home opens).
            function probe(){ if(window.__byoFeatProbing) return; window.__byoFeatProbing=1;
                var pool=(S.movies||[]).filter(function(x){ return x&&x.logo&&!x._vf&&!x._bd&&x._src&&x._src.api&&x._src.api.seriesInfo&&x.streamId!=null; });
                pool.sort(function(a,b){ return (parseFloat(b.rating)||0)-(parseFloat(a.rating)||0); }); pool=pool.slice(0,60);
                var pick=[]; while(pool.length&&pick.length<8){ pick.push(pool.splice(Math.floor(Math.random()*pool.length),1)[0]); }
                var left=pick.length, swapped=false; if(!left){ window.__byoFeatProbing=0; return; }
                pick.forEach(function(x){ x._vf=1; var u=x._src.api.seriesInfo(0).replace(/action=get_series_info&series_id=0$/,'action=get_vod_info&vod_id='+encodeURIComponent(x.streamId));
                    Net.fetchJSON(u,function(j){ var i=(j&&j.info)||{}, bd=i.backdrop_path; if(Array.isArray(bd)) bd=bd[0];
                        if(!x.plot&&i.plot) x.plot=String(i.plot);
                        if(typeof bd==='string'&&/^https?:/.test(bd)){ x.backdrop=bd; var big=bd.replace(/\/t\/p\/[^\/]+\//,'/t/p/w1280/'); var pre=new Image();
                            pre.onload=function(){ if(pre.naturalWidth<640||pre.naturalWidth<pre.naturalHeight) return; x._bd=big;
                                if(swapped) return; swapped=true;
                                try{ var hv=document.getElementById('view-home'), cur=Nav.current; if(hv&&hv.classList.contains('active-view')&&(!cur||cur.closest('.h2-feat')||cur===document.body)&&typeof renderHome==='function'){ S._heroBad=S._heroBad||{}; renderHome(); } }catch(_e){} };
                            pre.src=big; } fin(); }, fin); });
                function fin(){ if(--left<=0) window.__byoFeatProbing=0; } }
            if(m._bd) return;
            var api=m._src&&m._src.api;
            if(api&&api.seriesInfo&&m.streamId!=null&&m.seasons===undefined&&!m._vf){ m._vf=1;
                var u=api.seriesInfo(0).replace(/action=get_series_info&series_id=0$/,'action=get_vod_info&vod_id='+encodeURIComponent(m.streamId));
                Net.fetchJSON(u,function(j){ var i=(j&&j.info)||{}; var bd=i.backdrop_path; if(Array.isArray(bd)) bd=bd[0];
                    if(!m.plot&&i.plot) m.plot=String(i.plot); if(!m.cast&&i.cast) m.cast=String(i.cast);
                    if(typeof bd==='string'&&/^https?:/.test(bd)){ m.backdrop=bd; }
                    rest(); }, rest);
                return; }
            rest(); };
        // Connections whose movies / series / live channels are switched off by the per-connection sections
        // (set from the support console), so an empty screen can say why and switch them back on.
        window.__byoSectionsOff=function(kind){ var k=kind==='movies'?'movies':(kind==='series'?'series':'live'), out=[];
            (Store.savedPlaylists||[]).forEach(function(pl){ if(pl&&!pl.off&&pl.use&&pl.use[k]===false) out.push({ id:pl.id, name:plName(pl) }); }); return out; };
        window.__byoSectionsOn=function(kind, cb){ var k=kind==='movies'?'movies':(kind==='series'?'series':'live');
            (Store.savedPlaylists||[]).forEach(function(pl){ if(pl&&pl.use&&pl.use[k]===false) pl.use[k]=true; }); Store.save(); try{ rebuildForUse(); }catch(e){} try{ publish(); }catch(e){} if(cb) setTimeout(cb,300); };
        window.__byoCounts=function(){ return { live:(S.live||[]).length, movies:(S.movies||[]).length, series:(S.series||[]).length, mg:S.moviesGenre, sg:S.seriesGenre, pm:profFilter(S.movies||[]).length }; };
        window.__byoLibLog=function(){ return (S._libLog||[]).slice(); };
        function vodViaXtream(pl, src, out, idx, done, part){
            var sx=window.__splitXtream&&window.__splitXtream(pl.url||''); if(!sx){ crumb(src.name+': movies and series left out (not an Xtream link)'); return done(); }
            var api; try{ api=xtreamApi(sx.server,sx.user,sx.pass); }catch(e){ return done(); }
            src.api=api; var lim=xLimits(); try{ var cut=vodCuts()[src.key]||0; if(cut){ lim=Math.max(2, Math.floor(lim/Math.pow(2,cut))); crumb(src.name+': reading up to '+lim+' MB per list on this TV'); } }catch(_c){}
            var left=3, xcats=null, mv=null, se=null; crumb('loading movies and series for '+src.name+' from the provider lists');
            function one(){ if(--left) return;
                if(mv) out.movies=mv; if(se) out.series=se;
                if(xcats){ catApply(out.movies,xcats.vod); catApply(out.series,xcats.series); }
                crumb(src.name+': '+out.movies.length+' movies, '+out.series.length+' series'); done(); }
            xtreamCats(api, function(m){ xcats=m; if(PARTIAL[src.key]) PARTIAL[src.key].cats=m; one(); });
            var P=PARTIAL[src.key]={ api:api, src:src, idx:idx, out:out, lim:lim, cats:null, movies:null, series:null };
            function movies(){ listViaNative(api.vodStreams, 'movie', lim, src, function(arr,note,meta){ mv=tagItems(arr.map(function(o0,i){ return mapX('movies',api,o0,i); }), idx, src); arr=null;
                    if(meta&&meta.kept<meta.total) P.movies={ full:fullNameOf(src,'movies'), kept:meta.kept, total:meta.total, done:{}, searched:{} }; vodStat('movies','ready',{ kept:mv.length, total:(meta&&meta.total)||mv.length }); one(); },
                function(e){ crumb(src.name+': movies not loaded ('+e+')'); vodStat('movies','fail'); one(); }, fullNameOf(src,'movies'), function(){ dropHeld(src,out,'movies'); }); }
            // Series first (the smaller list), movies only once series are in: never two big lists in memory at once.
            var mvGo=false; function then(){ if(mvGo) return; mvGo=true; setTimeout(movies, 1500); }
            listViaNative(api.seriesList, 'series', lim, src, function(arr,note,meta){ se=tagItems(arr.map(function(o0,i){ return mapX('series',api,o0,i); }), idx, src); arr=null;
                    if(meta&&meta.kept<meta.total) P.series={ full:fullNameOf(src,'series'), kept:meta.kept, total:meta.total, done:{}, searched:{} }; vodStat('series','ready',{ kept:se.length, total:(meta&&meta.total)||se.length });
                    try{ if(left>1&&se.length){ out.series=se; if(xcats) catApply(out.series,xcats.series); if(out._held) out._held.series=false; if(part) part(); } }catch(_p){}
                    one(); then(); },
                function(e){ crumb(src.name+': series not loaded ('+e+')'); vodStat('series','fail'); one(); then(); }, fullNameOf(src,'series'), function(){ dropHeld(src,out,'series'); });
        }
        // An M3U link from an Xtream panel (get.php?username=..&password=..) in the Android app: load it through the
        // provider's lists instead of the playlist file (which can be hundreds of MB). Live channels first; movies and
        // series follow in the background. Falls back to the playlist file if the lists do not answer.
        function xtreamFromM3U(pl, src, out, idx, end, fallback){
            var sx=window.__splitXtream(pl.url||''), api; try{ api=xtreamApi(sx.server,sx.user,sx.pass); }catch(e){ return fallback(); }
            src.api=api; var ext=/output=(m3u8|hls)/i.test(pl.url||'')?'m3u8':'ts', base=sx.server.replace(/\/+$/,'');
            function lurl(id){ return base+'/live/'+encodeURIComponent(sx.user)+'/'+encodeURIComponent(sx.pass)+'/'+id+'.'+ext; }
            var left=2, xcats=null, live=null, failed='';
            crumb('loading '+src.name+' through the provider lists');
            function one(){ if(--left) return;
                if(!live){ crumb(src.name+': provider lists did not answer ('+failed+'), using the playlist file'); src.api=null; return fallback(); }
                if(xcats) catApply(live,xcats.live);
                out.live=live; out.ok=true; holdVod(src,out); end();
                setTimeout(function(){ vodLater(pl, src, out, idx); }, 2000); }
            xtreamCats(api, function(m){ xcats=m; one(); });
            listViaNative(api.liveStreams, 'live', xLimits()*2, src, function(arr){
                    live=tagItems(arr.map(function(o0,i){ var o=cx(o0); return {id:'live-'+(o.i||i),name:o.n||'Channel',genre:'Cat '+(o.c||''),logo:o.l,url:lurl(o.i),streamId:o.i,tvgId:o.e,epgGenre:null,order:i,desc:'Live channel from '+src.name+'.'}; }), idx, src);
                    arr=null; one(); },
                function(e){ failed=String(e||''); one(); });
        }
        function loadOne(pl, idx, cb){
            var src={ idx:idx, key:keyOf(pl), name:plName(pl), kind:kindOf(pl), api:null };
            var out={ ok:false, src:src, live:[], movies:[], series:[], err:'' };
            var finished=false; function fin(){ if(finished) return; finished=true; phase(src.key,null);
                crumb((out.ok?'loaded ':'did not load ')+src.name+(out.ok?(': '+out.live.length+' ch, '+out.movies.length+' movies, '+out.series.length+' series'):(' ('+String(out.err||'').slice(0,40)+')')));
                if(out.ok) strikeClear(src.key); cb(out); }
            phase(src.key,'download'); crumb('loading '+src.name+' ('+pl.mode+')');
            // Big provider playlists (live + movies + series in one file) can take minutes to download and sort on a phone.
            var guard=setTimeout(function(){ if(!out.ok&&!out.err) out.err='Timed out'; fin(); }, 300000);
            function end(){ clearTimeout(guard); fin(); }
            try{
            if(pl.mode==='m3u'){
                if(AB&&AB.slimXtream&&window.__splitXtream&&window.__splitXtream(pl.url||'')) return xtreamFromM3U(pl, src, out, idx, end, doM3U);
                if(WEB&&window.__splitXtream){ var _sx=window.__splitXtream(pl.url||''); if(_sx) return webXtream(_sx, pl, src, out, idx, end, doM3U); }
                return doM3U(); }
            if(pl.mode==='xtream'&&WEB&&IOS) return webXtream({ server:pl.server, user:pl.user, pass:pl.pass }, pl, src, out, idx, end, function(){ out.err='Could not load the provider lists.'; end(); });
            function doM3U(){
                m3uText(pl.url,src,function(txt){
                    if(String(txt).indexOf('#EXTINF')===-1){ out.err='Not an M3U playlist'; return end(); }
                    var cls=Net.classifyM3U(Net.parseM3U(txt));
                    out.live=tagItems(cls.live.map(function(c,i){ c.id='live-'+i; c.order=i; c.epgGenre=null; c.desc='Channel from '+src.name+'.'; return c; }), idx, src);
                    out.movies=tagItems(cls.movies||[], idx, src);
                    out.series=tagItems(cls.series||[], idx, src);
                    if(idx) out.series.forEach(function(s){ (s.seasons||[]).forEach(function(se){ (se.episodes||[]).forEach(function(ep){ ep.id=String(ep.id)+'~'+idx; }); }); });
                    var _later=!!(out_trim[src.key]&&window.__splitXtream&&window.__splitXtream(pl.url||'')); if(_later) holdVod(src,out);
                    out.ok=true; txt=null; end();
                    // Live channels are ready now; movies and series are added in the background when they arrive.
                    if(_later) setTimeout(function(){ vodLater(pl, src, out, idx); }, 3000);
                },function(err){ out.err=String(err||'Could not load'); end(); }); }
            if(pl.mode==='plex'){
                Plex.loadAll(pl.pass, function(e, r){ if(e){ out.err=e; return end(); }
                    out.movies=tagItems(r.movies, idx, src); out.series=tagItems(r.series, idx, src); out.ok=true; end(); });
                return; }
            if(pl.mode==='stalker'){
                Stalker.open(pl.server, pl.user, function(e1, sess){
                    if(e1){ out.err=e1; return end(); }
                    Stalker.live(sess, function(e2, chans){ if(e2){ out.err=e2; return end(); }
                        out.live=tagItems(chans, idx, src); out.ok=true; end(); }); });
                return; }
            if(pl.mode==='xtream'){
                var api=xtreamApi(pl.server,pl.user,pl.pass); src.api=api; var left=4, okAny=false, xcats=null;
                // Many Xtream servers leave category_name out of the stream lists, so fetch the
                // category lists too and turn "Cat 162" into the provider's real group name.
                xtreamCats(api, function(m){ xcats=m; one(); });
                function one(){ if(--left===0){ if(xcats){ catApply(out.live,xcats.live); catApply(out.movies,xcats.vod); catApply(out.series,xcats.series); } out.ok=okAny; if(!okAny&&!out.err) out.err='The server did not answer'; end(); } }
                Net.fetchJSON(api.liveStreams,function(arr){ if(arr&&!Array.isArray(arr)&&arr.user_info&&String(arr.user_info.auth)==='0') out.err='Wrong username or password'; if(Array.isArray(arr)){ okAny=true; out.live=tagItems(arr.map(function(o,i){ return {id:'live-'+(o.stream_id||i),name:o.name||'Channel',genre:o.category_name||('Cat '+(o.category_id||'')),logo:o.stream_icon||'',url:api.liveUrl(o.stream_id),streamId:o.stream_id,tvgId:o.epg_channel_id||'',epgGenre:null,order:i,desc:'Live channel from '+src.name+'.'}; }), idx, src); } one(); },function(e){ out.err=String(e||''); one(); });
                Net.fetchJSON(api.vodStreams,function(arr){ phase(src.key,'read'); if(Array.isArray(arr)){ okAny=true; out.movies=tagItems(arr.map(function(o,i){ return {id:'movie-'+(o.stream_id||i),title:o.name||'Movie',genre:o.category_name||('Cat '+(o.category_id||'')),year:(o.year||''),rating:(o.rating||o.rating_5based||'–'),plot:o.plot||o.description||'',gi:i,order:i,streamId:o.stream_id,tmdb:(o.tmdb||o.tmdb_id||''),
                    logo:(o.stream_icon||o.cover||o.cover_big||o.movie_image||''),url:api.vodUrl(o.stream_id,o.container_extension)}; }), idx, src); } one(); },function(){ one(); });
                Net.fetchJSON(api.seriesList,function(arr){ if(Array.isArray(arr)){ okAny=true; out.series=tagItems(arr.map(function(o,i){ return {id:'series-'+(o.series_id||i),title:o.name||'Series',genre:o.category_name||('Cat '+(o.category_id||'')),year:(o.year||o.releaseDate||''),rating:(o.rating||'–'),plot:o.plot||'',gi:i,order:i,seasons:null,seriesId:o.series_id,tmdb:(o.tmdb||o.tmdb_id||''),
                    logo:(o.cover||o.cover_big||o.series_image||'')}; }), idx, src); } one(); },function(){ one(); });
                return; }
            // Emby / Jellyfin
            var eapi=embyApi(pl.server,pl.user,pl.pass); src.api=eapi; var label=embyLabel(pl.mode);
            eapi.authenticate(function(){
                var left2=3;
                function one2(){ if(--left2===0){ out.ok=true; end(); } }
                function firstGenre(it){ return (it.Genres&&it.Genres[0])||'Uncategorised'; }
                function pid(o,k){ var p=o.ProviderIds||{}; return p[k]||p[k.toLowerCase()]||p[k.toUpperCase()]||''; }
                function dedupe(items){ var seen={}, out2=[]; (items||[]).forEach(function(o){ if(!o||!o.Id||seen[o.Id]) return; seen[o.Id]=1; out2.push(o); }); return out2; }
                function img(o){ return (o.ImageTags&&o.ImageTags.Primary)?eapi.imageUrl(o.Id,o.ImageTags.Primary):''; }
                eapi.movies(function(res){ phase(src.key,'read'); crumb('downloaded '+src.name+': '+((res&&res.Items)||[]).length+' movies'); out.movies=tagItems(dedupe(res&&res.Items).map(function(o,i){ REG[o.Id]=eapi; var ct=(o.Container||'').split(',')[0]||'mp4';
                    return {id:'movie-'+o.Id,title:o.Name||'Movie',genre:firstGenre(o),year:(o.ProductionYear||''),rating:(o.CommunityRating?Math.round(o.CommunityRating*10)/10:'–'),plot:o.Overview||'',gi:i,order:i,embyId:o.Id,embyContainer:ct,tmdb:pid(o,'Tmdb'),imdb:pid(o,'Imdb'),
                        logo:img(o), url:eapi.streamUrl(o.Id,ct)}; }), idx, src); one2(); }, function(){ one2(); });
                eapi.series(function(res){ out.series=tagItems(dedupe(res&&res.Items).map(function(o,i){ REG[o.Id]=eapi;
                    return {id:'series-'+o.Id,title:o.Name||'Series',genre:firstGenre(o),year:(o.ProductionYear||''),rating:(o.CommunityRating?Math.round(o.CommunityRating*10)/10:'–'),plot:o.Overview||'',gi:i,order:i,seasons:null,embySeriesId:o.Id,tmdb:pid(o,'Tmdb'),imdb:pid(o,'Imdb'),
                        logo:img(o)}; }), idx, src); one2(); }, function(){ one2(); });
                eapi.liveChannels(function(res){ out.live=tagItems(dedupe(res&&res.Items).map(function(o,i){ REG[o.Id]=eapi;
                    return {id:'live-'+o.Id,name:o.Name||('Channel '+(o.ChannelNumber||i)),genre:(o.ChannelType==='Radio'?'Radio':'Live TV'),logo:img(o),url:eapi.liveUrl(o.Id),embyId:o.Id,epgGenre:null,order:i,desc:o.Overview||('Live channel from '+label+'.')}; }), idx, src); one2(); }, function(){ one2(); });
            }, function(err){ out.err=String(err||'Could not sign in'); end(); });
            }catch(e){ out.err=String(e&&e.message||e); end(); }
        }

        // ---------- merging ----------
        function adopt(keep, other){ // fill gaps in the kept copy from the duplicate
            ['logo','plot','year','tmdb','imdb'].forEach(function(k){ if(!keep[k]&&other[k]) keep[k]=other[k]; });
            if((keep.rating==='–'||!keep.rating)&&other.rating&&other.rating!=='–') keep.rating=other.rating;
            (keep._alts=keep._alts||[]).push(other); }
        function mergeVod(lists){
            var out=[], byTmdb={}, byImdb={}, byTY={}, byT={}, dup=0;
            lists.forEach(function(list,li){ list.forEach(function(it){
                var tm=it.tmdb?String(it.tmdb):'', im=it.imdb?String(it.imdb).toLowerCase():'', t=normTitle(it.title), y=yearOf(it);
                var hit=null;
                function other(e){ return e&&e.li!==li?e:null; }
                if(tm) hit=other(byTmdb[tm]); if(!hit&&im) hit=other(byImdb[im]);
                if(!hit&&t&&y) hit=other(byTY[t+'|'+y]);
                if(!hit&&t&&byT[t]){ // one side has no year: match on title alone
                    var c=byT[t].filter(function(e){ return e.li!==li && (!y || !e.y); }); if(c.length===1) hit=c[0]; }
                if(hit&&!(tm&&hit.item.tmdb&&String(hit.item.tmdb)!==tm)){ adopt(hit.item,it); dup++; return; }
                var e={item:it, li:li, y:y}; out.push(it);
                if(tm&&!byTmdb[tm]) byTmdb[tm]=e; if(im&&!byImdb[im]) byImdb[im]=e;
                if(t&&y&&!byTY[t+'|'+y]) byTY[t+'|'+y]=e; if(t) (byT[t]=byT[t]||[]).push(e);
            }); });
            out.forEach(function(it,i){ it.gi=i; it.order=i; });
            return {items:out, dup:dup}; }
        function mergeLive(lists){
            var out=[], byId={}, byName={}, dup=0;
            lists.forEach(function(list,li){ list.forEach(function(c){
                var id=c.tvgId?String(c.tvgId).toLowerCase():'', nk=liveMatchKey(c.name||'');
                var hit=null; if(id&&byId[id]&&byId[id].li!==li) hit=byId[id]; if(!hit&&nk&&nk.length>1&&byName[nk]&&byName[nk].li!==li) hit=byName[nk];
                if(hit){ (hit.item._alts=hit.item._alts||[]).push(c); if(!hit.item.logo&&c.logo) hit.item.logo=c.logo; dup++; return; }
                var e={item:c, li:li}; out.push(c); if(id&&!byId[id]) byId[id]=e; if(nk&&!byName[nk]) byName[nk]=e;
            }); });
            out.forEach(function(c,i){ c.order=i; });
            return {items:out, dup:dup}; }

        // ---------- apply ----------
        function apply(results, opts){
            var ok=results.filter(function(r){ return r.ok; });
            report=results.map(function(r){ return { key:r.src.key, name:r.src.name, ok:r.ok, err:r.err, live:r.live.length, movies:r.movies.length, series:r.series.length }; });
            if(!ok.length){ return false; }
            // Movies / series: media servers (Emby, Jellyfin, Plex) first, then Xtream, then M3U. When the same title
            // is in several, the first copy is kept (its poster, details and playback) and the others become its
            // backups, so the server's clean artwork wins over a playlist's.
            var RK={ emby:0, plex:0, xtream:1, stalker:2, m3u:2 };
            function rk(r){ var k=r&&r.src&&r.src.kind; return (k in RK)?RK[k]:2; }
            var vod=ok.map(function(r,i){ return { r:r, i:i }; }).sort(function(a,b){ return (rk(a.r)-rk(b.r))||(a.i-b.i); }).map(function(x){ return x.r; });
            // Sections per connection (set from the support console): e.g. Emby for movies and series only, an M3U for live TV only.
            var USE={}; (Store.savedPlaylists||[]).forEach(function(p){ if(p&&p.use) USE[keyOf(p)]=p.use; });
            function part(r, k){ var u=USE[r.src.key]; return (u&&u[k]===false)?[]:r[k]; }
            var L=mergeLive(ok.map(function(r){ return part(r,'live'); })), M=mergeVod(vod.map(function(r){ return part(r,'movies'); })), SR=mergeVod(vod.map(function(r){ return part(r,'series'); }));
            var nl=L.items, nm=(typeof dedupeVod==='function')?dedupeVod(M.items,false):M.items, ns=(typeof dedupeVod==='function')?dedupeVod(SR.items,true):SR.items;
            var fe=null, fx=null; ok.forEach(function(r){ if(r.src.kind==='emby'&&!fe) fe=r.src.api; if(r.src.kind==='xtream'&&!fx) fx=r.src.api; });
            report.dup=L.dup+M.dup+SR.dup;
            if(opts&&opts.refresh){   // background refresh after an instant start from the saved copy
                if(libFingerprint(nl)===libFingerprint(S.live)&&libFingerprint(nm)===libFingerprint(S.movies)&&libFingerprint(ns)===libFingerprint(S.series)){
                    if(fx) S.xtream=fx; if(fe) S.emby=fe; return true; }                 // nothing changed: keep what is on screen
                pendingSwap={ live:nl, movies:nm, series:ns, emby:fe, xtream:fx }; trySwap(); return true; }
            S.live=nl; S.movies=nm; S.series=ns; S.replay=[];
            S.emby=fe; S.xtream=fx;
            if(!(opts&&opts.keepFilters)){ S.liveGenre='All'; S.liveQ=''; S.moviesGenre='All'; S.moviesQ=''; S.seriesGenre='All'; S.seriesQ=''; }
            renderAll();
            return true; }
        function summary(){ var okN=report.filter(function(r){ return r.ok; }).length;
            var s='Combined '+okN+' connection'+(okN===1?'':'s')+': Live '+n(S.live.length)+' · Movies '+n(S.movies.length)+' · Series '+n(S.series.length)+'.';
            if(report.dup) s+=' '+n(report.dup)+' duplicates shown once.';
            var bad=report.filter(function(r){ return !r.ok; }); if(bad.length) s+=' Could not load: '+bad.map(function(r){ return r.name; }).join(', ')+'.';
            return s; }
        function cfgKeep(extra){ var c=Store.cfg||{}, o={}; ['resumeLast','lastChannelId','epgTz','providerTz'].forEach(function(k){ if(c[k]!=null) o[k]=c[k]; }); for(var k in extra) o[k]=extra[k]; return o; }

        // A connection that failed for a reason that can pass (timeout, network, server busy) is worth another try.
        function retryable(r){ return !/wrong username|refused access|not an m3u|not found|not valid|could not find|too big|no live channels this device/i.test(String((r&&r.err)||'')); }
        // Combined library: connections that still failed after a load are retried quietly on their own a few
        // more times (1, 3 and 10 minutes later). The ones that loaded are kept as they are, so nothing is
        // downloaded twice. A newer load of the library cancels this.
        var BG_DELAYS=[60000, 180000, 600000];
        function bgRetry(list, results, my, attempt){
            var failed=[]; results.forEach(function(r,i){ if(r&&!r.ok&&retryable(r)) failed.push(i); });
            if(!failed.length||attempt>=BG_DELAYS.length) return;
            setTimeout(function(){ if(my!==tok||loading) return;
                failed=failed.filter(function(i){ return results[i]&&!results[i].ok; }); if(!failed.length) return;   // fixed meanwhile (e.g. support pressed Retry)
                libLog('retrying '+failed.length+' connection(s) that did not load (try '+(attempt+1)+')');
                var left=failed.length, fixed=[];
                failed.forEach(function(i){ loadOne(list[i], i, function(r){ if(my!==tok) return;
                    if(r&&r.ok){ results[i]=r; fixed.push(i); } else if(r) results[i]=r;
                    if(--left>0) return;
                    if(fixed.length){
                        var done=apply(results, { quiet:true, keepFilters:true });
                        if(done){ Store.cfg=cfgKeep({mode:'multi',name:'All connections'}); Store.save();
                            if(results.every(function(x){ return x&&x.ok; })) saveSnap(list);
                            try{ setToast('Loaded '+fixed.map(function(k){ return plName(list[k]); }).join(', ')+'.'); }catch(_e){}
                            fixed.forEach(function(k){ try{ window.__byoConnRecovered&&window.__byoConnRecovered(list[k], resultFor(list[k])); }catch(_e){} }); }
                        renderPlaylists(); renderActive(); publish(); }
                    bgRetry(list, results, my, attempt+1); }); });
            }, BG_DELAYS[attempt]); }
        // Which sections one connection supplies ({ live, movies, series }). The library is rebuilt from what is
        // already downloaded when possible, so nothing is fetched again.
        function setUse(id, use){ var pl=null; (Store.savedPlaylists||[]).forEach(function(x){ if(x.id===id) pl=x; }); if(!pl) return false;
            var u={ live:use.live!==false, movies:use.movies!==false, series:use.series!==false };
            if(u.live&&u.movies&&u.series) delete pl.use; else pl.use=u; Store.save(); return true; }
        function rebuildForUse(){
            if(on()&&lastList&&lastResults&&lastTok===tok&&!loading){ if(apply(lastResults, { quiet:true, keepFilters:true })) saveSnap(lastList); renderPlaylists(); renderActive(); publish(); return; }
            var c=Store.cfg||{}, cur=null; if(!on()) (Store.savedPlaylists||[]).forEach(function(x){ if(c.mode&&keyOf(x)===keyOf(c)) cur=x; });
            reload(on()?{ quiet:true, keepFilters:true }:{ quiet:true, keepFilters:true, only:cur||undefined }); }
        // Load ONE saved connection again (support's Retry / Refresh). Combined library: only that connection
        // is downloaded and merged with the others already loaded. One-at-a-time: it becomes the active one.
        function retry(id, cb){ cb=cb||function(){};
            var pl=null; (Store.savedPlaylists||[]).forEach(function(x){ if(x.id===id) pl=x; });
            if(!pl) return cb({ ok:false, err:'That connection is no longer on this TV' });
            if(loading) return cb({ ok:false, err:'The TV is still loading its connections. Try again in a minute.' });
            if(pl.off||pl.crashErr){ pl.off=false; delete pl.crashErr; Store.save(); } strikeClear(keyOf(pl));
            if(!on()) return addFromPhone({ mode:pl.mode, name:pl.name, url:pl.url, epg:pl.epg, server:pl.server, user:pl.user, pass:pl.pass, via:'support' }, cb);
            var k=keyOf(pl), idx=-1;
            if(lastList&&lastResults&&lastTok===tok) lastList.forEach(function(x,i){ if(keyOf(x)===k) idx=i; });
            // Not part of the last combined load (or the library changed since): rebuild the combined library.
            if(idx<0){ reload({ quiet:true, keepFilters:true, noPublish:true, done:function(){ cb(resultFor(pl)); publish(); } }); return; }
            var my=tok; setToast('Loading '+plName(pl)+' again…'); libLog('support asked to load '+plName(pl)+' again');
            loadOne(lastList[idx], idx, function(r){ if(my!==tok) return cb({ ok:false, err:'The library was reloaded meanwhile' });
                lastResults[idx]=r;
                var done=apply(lastResults, { quiet:true, keepFilters:true });
                if(done){ Store.cfg=cfgKeep({mode:'multi',name:'All connections'}); Store.save();
                    if(lastResults.every(function(x){ return x&&x.ok; })) saveSnap(lastList); }
                setToast(r&&r.ok?('Loaded '+plName(pl)+'.'):('Could not load '+plName(pl)+'.'));
                renderPlaylists(); renderActive(); publish();
                cb(resultFor(pl)); }); }
        // Load every included source (combined mode), or just `only` (single-source relaunch).
        function fromScreen(pl, i){ try{ var k=keyOf(pl), src=null;
                function mine(a){ return (a||[]).filter(function(x){ if(x&&x._src&&x._src.key===k){ if(!src) src=x._src; return true; } return false; }); }
                var lv=mine(S.live), mv=mine(S.movies), sr=mine(S.series); if(!src||!(lv.length||mv.length||sr.length)) return null;
                src.idx=i; return { ok:true, src:src, live:lv, movies:mv, series:sr, err:'' }; }catch(e){ return null; } }
        function reload(opts){ opts=opts||{};
            var list=opts.only?[opts.only]:included();
            if(!list.length){ if(!opts.quiet) setStatus('Switch on at least one saved connection.','err'); return; }
            var my=++tok; loading=true; var mtok=null;
            if(!opts.quiet){ setStatus('Loading '+list.length+' connection'+(list.length===1?'':'s')+'…','info'); mtok=showConnectModal(); }
            else if(!opts.only&&!opts.silent){ setToast('Loading your connections…'); }
            if(!opts.only) renderPlaylists();
            var results=new Array(list.length), left=list.length; curLoad={ results:results, tok:my, opts:opts };
            if(!opts.silent&&(!opts.only||opts.quiet)){ window.__byoLib={ total:list.length, done:0, failed:0 }; try{ window.__byoLibTick&&window.__byoLibTick(); }catch(_e){} }
            var early=false;
            list.forEach(function(pl,i){ (function(run){
                // Start from the saved copy with a media server in the mix: playlists and provider accounts keep what is
                // already on screen (nothing is downloaded for them); only the other connections are loaded.
                var kept=(opts.keepSnap&&snapOk(pl))?fromScreen(pl,i):null;
                // A media server (Emby, Jellyfin) kept from the saved copy only signs in again, so its titles play.
                // Its library is not downloaded at every start (on a TV with little memory that download, on top of
                // a large playlist, got the screen closed and reloaded by Android); it refreshes with the daily refresh.
                var keptMs=(!kept&&opts.keepSnap&&isEmbyMode(pl.mode))?fromScreen(pl,i):null;
                if(kept){ kept._kept=true; crumb('kept '+kept.src.name+' from the saved copy: '+kept.live.length+' ch, '+kept.movies.length+' movies, '+kept.series.length+' series'); setTimeout(function(){ run(kept); },0); }
                else if(keptMs){ keptMs._kept=true; var gone=false, fin2=function(okIn){ if(gone) return; gone=true; crumb((okIn?'signed in to ':'could not sign in to ')+keptMs.src.name+'; kept its '+(keptMs.movies.length+keptMs.series.length)+' titles from the saved copy'); run(keptMs); };
                    try{ var ea=embyApi(pl.server,pl.user,pl.pass); ea.authenticate(function(){ try{ keptMs.src.api=ea;
                                [keptMs.live,keptMs.movies,keptMs.series].forEach(function(a){ a.forEach(function(x){ if(x.embyId) REG[x.embyId]=ea; (x.seasons||[]).forEach(function(se){ (se.episodes||[]).forEach(function(ep){ if(ep.embyId) REG[ep.embyId]=ea; }); }); }); }); }catch(_e){} fin2(true); }, function(){ fin2(false); }); }catch(_e){ fin2(false); }
                    setTimeout(function(){ fin2(false); }, 25000); }
                else loadOne(pl, i, run); })(function(r){ results[i]=r; try{ if(window.__byoLib){ window.__byoLib.done++; if(!(r&&r.ok)) window.__byoLib.failed++; window.__byoLibTick&&window.__byoLibTick(); } }catch(_e){} if(--left>0){
                    // First connection ready while others still load: show it now, add the rest when they arrive.
                    if(opts.early&&!opts.refresh&&!early&&r&&r.ok&&my===tok){ early=true; try{ apply(results.filter(Boolean), opts); opts.keepFilters=true; if(opts.onEarly) opts.onEarly(); setToast('Ready. Loading '+left+' more connection'+(left===1?'':'s')+' in the background\u2026'); }catch(_e){} }
                    return; }
                if(my!==tok) return;
                // A source that failed on a network hiccup (often because several connections were loading at the
                // same time) gets one more quiet try on its own before the library is built.
                var again=[]; if(!opts.noRetry) results.forEach(function(r,i){ if(r&&!r.ok&&retryable(r)) again.push(i); });
                if(again.length){ var k=0; (function step(){ if(my!==tok) return; if(k>=again.length) return finish(); var i=again[k++];
                        setTimeout(function(){ if(my!==tok) return; loadOne(list[i], i, function(r){ if(r&&r.ok) results[i]=r; step(); }); }, 3000); })(); return; }
                finish(); }); });
            function finish(){
                loading=false; if(curLoad&&curLoad.tok===my) curLoad=null; if(mtok!==null&&mtok!==_connectToken){ renderPlaylists(); return; }
                // Everything was kept from the saved copy: nothing to merge or save again, only the sessions to set.
                if(opts.keepSnap&&results.length&&results.every(function(r){ return r&&r._kept; })){
                    try{ results.forEach(function(r){ if(r.src.kind==='emby'&&r.src.api&&!S.emby) S.emby=r.src.api; }); }catch(_e){}
                    lastList=list; lastResults=results; lastTok=my; crumb('library kept as saved; no download at this start'); return; }
                var done=apply(results, opts); snapAtNext=(opts.keepSnap&&S._snapAt)?S._snapAt:0;
                if(done&&results.every(function(r,i){ return (r&&r.ok)||!snapOk(list[i]); })) saveSnap(list);
                if(!opts.only){ if(done) Store.cfg=cfgKeep({mode:'multi',name:'All connections'}); Store.save(); }
                if(mtok!==null) hideConnectModal();
                if(!opts.only){ if(done){ setStatus(summary(), report.some(function(r){ return !r.ok; })?'info':'ok'); if(opts.quiet&&!opts.silent) setToast(summary()); }
                    else setStatus('None of your connections could be loaded. Check them and try again.','err');
                    renderPlaylists(); if(done&&opts.goHome) goTo('home'); }
                try{ if(opts.done) opts.done(results, done); }catch(_e){}
                renderActive(); if(!opts.noPublish) publish();
                if(!opts.only){ lastList=list; lastResults=results; lastTok=my; }
                else { lastOnly={ list:list, results:results, tok:my, cfg:opts.only }; }
                if(!opts.only&&!opts.noRetry) bgRetry(list, results, my, 0);
            } }

        // ---------- per-item routing ----------
        function useSourceOf(it){ if(!it||!it._src||!it._src.api) return; if(it._src.kind==='emby') S.emby=it._src.api; else if(it._src.kind==='xtream'||it._src.api.seriesInfo) S.xtream=it._src.api; }
        function mergeSeasons(base, add, src){ base.seasons=base.seasons||[];
            (add||[]).forEach(function(se){ var bs=null; base.seasons.forEach(function(x){ if(x.n===se.n) bs=x; });
                if(!bs){ bs={n:se.n, episodes:[]}; base.seasons.push(bs); }
                var have={}; bs.episodes.forEach(function(e){ have[e.n]=1; });
                se.episodes.forEach(function(ep){ if(have[ep.n]&&ep.n) return; ep.id=String(ep.id)+'~a'+src.idx; ep._src=src; if(ep.embyId&&src.api) REG[ep.embyId]=src.api; bs.episodes.push(ep); have[ep.n]=1; });
                bs.episodes.sort(function(a,b){ return a.n-b.n; }); });
            base.seasons.sort(function(a,b){ return a.n-b.n; });
            base.epCount=base.seasons.reduce(function(a,x){ return a+x.episodes.length; },0); }
        function ensureSeries(s, cb, orig0){
            var orig=function(x,c){ if(x._plex&&!x.seasons) return Plex.seasons(x,function(se){ x.seasons=se; x.epCount=se.reduce(function(a,y){ return a+y.episodes.length; },0); c(); }); return orig0(x,c); };
            if(!s._src&&!(s._alts&&s._alts.length)) return orig(s,cb);
            if(s._mergedSeasons&&s.seasons){ return cb(); }
            var prevE=S.emby, prevX=S.xtream;
            useSourceOf(s);
            orig(s,function(){
                (s.seasons||[]).forEach(function(se){ (se.episodes||[]).forEach(function(ep){ if(ep.embyId&&s._src&&s._src.api) REG[ep.embyId]=s._src.api; }); });
                var alts=(s._alts||[]).slice(), i=0;
                function next(){ if(i>=alts.length){ s._mergedSeasons=true; S.emby=prevE||S.emby; S.xtream=prevX||S.xtream; return cb(); }
                    var a=alts[i++]; useSourceOf(a);
                    orig(a,function(){ try{ mergeSeasons(s, a.seasons, a._src||{idx:0}); }catch(e){} next(); }); }
                next(); }); }
        function altUrls(c){ var o=(c&&c.opts)||{}, out=[];
            function scan(list,match){ (list||[]).forEach(function(it){ if(match(it)) (it._alts||[]).forEach(function(a){ if(a.url) out.push(a.url); }); }); }
            if(o.type==='live') scan(S.live,function(ch){ return (o.channelId&&ch.id===o.channelId)||ch.url===c.url; });
            else if(o.type==='movie') scan(S.movies,function(m){ return (o.embyId&&m.embyId===o.embyId)||m.url===c.url||(c.title&&m.title===c.title); });
            return out; }

        // ---------- settings UI ----------
        function ensureCard(){ var cur=$('playlist-current'); if(!cur) return null; var card=$('multi-card');
            if(!card){ card=document.createElement('div'); card.id='multi-card'; card.className='multi-card'; cur.parentNode.insertBefore(card,cur); }
            var saved=Store.savedPlaylists||[];
            card.innerHTML='<div class="toggle-row"><button class="toggle'+(on()?' on':'')+'" id="multi-toggle" data-focusable="true" tabindex="0"><i></i></button><span class="t-label">Combine all my connections</span></div>'+
                '<p class="sec-sub mc-sub">Show movies, series and channels from every connection switched on below, as one library. Anything that exists on more than one connection appears once and plays from the connection highest in the list. The other copies are kept as backups.</p>';
            $('multi-toggle').addEventListener('click',function(){ setOn(!on()); });
            return card; }
        function setOn(v){
            if(v){ if(!(Store.savedPlaylists||[]).length){ setStatus('Add at least one connection first.','err'); setToast('Add a connection first, then switch this on.'); return; }
                st().combineSources=true; Store.save(); reload({goHome:false}); renderPlaylists(); }
            else { st().combineSources=false; Store.save();
                var first=included()[0]||(Store.savedPlaylists||[])[0];
                if(first){ Store.cfg=cfgKeep({}); try{ activateSavedPlaylist(first); connect(); }catch(e){} }
                renderPlaylists(); } }
        function statusFor(pl){ var r=null; report.forEach(function(x){ if(x.key===keyOf(pl)) r=x; });
            if(pl.off) return '<span class="mc-st off">Off</span>';
            if(loading) return '<span class="mc-st">Loading…</span>';
            if(!r) return '<span class="mc-st">Not loaded yet</span>';
            if(!r.ok) return '<span class="mc-st bad">Could not load'+(r.err?': '+esc(String(r.err).slice(0,60)):'')+'</span>';
            var bits=[]; if(r.live) bits.push(n(r.live)+' live'); if(r.movies) bits.push(n(r.movies)+' movies'); if(r.series) bits.push(n(r.series)+' series');
            return '<span class="mc-st ok">'+(bits.join(' · ')||'Connected, nothing found')+'</span>'; }
        function render(){ // returns true when it rendered the page itself (combined mode)
            ensureCard(); renderActive(); if(!on()) return false;
            var cur=$('playlist-current'); var inc=included().length;
            cur.innerHTML='<div class="plc-tag">Currently active</div><div class="plc-name">All connections</div><div class="plc-url">'+inc+' of '+(Store.savedPlaylists||[]).length+' connections switched on'+(report.length&&!loading?(' · Live '+n(S.live.length)+' · Movies '+n(S.movies.length)+' · Series '+n(S.series.length)):'')+'</div>';
            var rb=document.createElement('button'); rb.className='s-btn plc-disconnect'; rb.setAttribute('data-focusable','true'); rb.tabIndex=0; rb.innerHTML=icon('i-reload')+'Reload library';
            rb.addEventListener('click',function(e){ e.stopPropagation(); reload({}); }); cur.appendChild(rb);
            var list=$('playlist-list'); list.innerHTML='';
            var saved=Store.savedPlaylists||[];
            if(!saved.length){ list.innerHTML='<div class="section-empty">'+icon('i-info')+'No saved connections yet. Add one and it appears here.</div>'; return true; }
            saved.forEach(function(pl,i){
                var item=document.createElement('div'); item.className='pl-item mc-item'+(pl.off?' mc-off':' active-pl');
                var sub=pl.mode==='m3u'?(pl.url||''):(pl.server||'');
                item.innerHTML='<div class="mc-rank">'+(i+1)+'</div><div class="pli-main"><div class="pli-name">'+esc(plName(pl))+(pl.managed?' <span class="mg-tag">'+icon('i-lock')+'Set up by BYO support</span>':'')+'</div>'+
                    (pl.managed?window.__managedSub(pl):'<div class="pli-sub">'+esc(window.__maskUrl?window.__maskUrl(sub):sub)+'</div>')+statusFor(pl)+'</div>';
                var acts=document.createElement('div'); acts.className='mc-acts';
                function btn(cls,html,label,fn,dis){ var b=document.createElement('button'); b.className='mc-btn '+cls; b.setAttribute('data-focusable','true'); b.tabIndex=0; b.innerHTML=html; b.setAttribute('aria-label',label); b.title=label; if(dis) b.disabled=true;
                    b.addEventListener('click',function(e){ e.stopPropagation(); fn(); }); acts.appendChild(b); return b; }
                btn('mc-onoff'+(pl.off?'':' on'),'<i></i>',pl.off?'Switch on':'Switch off',function(){ setOnPl(pl, !!pl.off); });
                btn('mc-up','▲','Move up',function(){ if(i===0) return; var a=Store.savedPlaylists; a.splice(i-1,0,a.splice(i,1)[0]); Store.save(); renderPlaylists(); reload({}); }, i===0);
                btn('mc-down','▼','Move down',function(){ var a=Store.savedPlaylists; if(i>=a.length-1) return; a.splice(i+1,0,a.splice(i,1)[0]); Store.save(); renderPlaylists(); reload({}); }, i===saved.length-1);
                btn('pli-del',icon('i-trash'),'Remove',function(){ Store.savedPlaylists=Store.savedPlaylists.filter(function(x){ return x!==pl; }); Store.save(); renderPlaylists(); if(included().length) reload({}); });
                item.appendChild(acts); list.appendChild(item); });
            return true; }

        // A connection sent from the phone (QR pairing page). In combined mode it is saved and joins the
        // library without replacing anything; several sends in a row are batched into one reload.
        var phoneT=null, phoneRids=[], phoneGen=0, results={};
        function entryFrom(p){ var e={mode:p.mode}; if(p.mode==='m3u'){ e.url=p.text?(SmartPaste.savePasted(String(p.text).slice(0,600000), p.name||'Playlist from phone')||''):(window.__directLink?window.__directLink(p.url):p.url); e.epg=p.epg||''; if(p.text) e.name=p.name||'Playlist from phone'; } else { e.server=p.server; e.user=p.user||''; e.pass=p.pass||''; } e.name=(p.name&&!p.text?String(p.name).slice(0,60):"")||e.name||plName(e); if(p.via==='support') e.managed=true; return e; }
        function saveEntry(e){ var saved=Store.savedPlaylists||[]; var k=keyOf(e), found=null; saved.forEach(function(x){ if(keyOf(x)===k) found=x; });
            if(found){ found.off=false; if(e.managed) found.managed=true; if(e.pass) found.pass=e.pass; if(e.epg!=null&&e.mode==='m3u') found.epg=e.epg; Store.save(); return found; }
            e.id='pl'+Date.now().toString(36)+Math.floor(Math.random()*1e3); saved.push(e); Store.savedPlaylists=saved; Store.save(); return e; }
        function resultFor(pl){ var r=null; report.forEach(function(x){ if(x.key===keyOf(pl)) r=x; });
            return r?{ ok:r.ok, err:r.ok?'':(r.err||'Could not load'), name:plName(pl), live:r.live, movies:r.movies, series:r.series, at:Date.now() }:{ ok:false, err:'Not loaded', name:plName(pl), at:Date.now() }; }
        function useSaved(e){ setToast('Loading '+plName(e)+'…');
            reload({quiet:true, only:e, noPublish:true, done:function(res, ok){
                if(ok){ Store.cfg=cfgKeep({mode:e.mode, url:e.url, epg:e.epg, server:e.server, user:e.user, pass:e.pass, name:plName(e), managed:!!e.managed}); Store.save();
                    try{ restoreConfig(); }catch(_e){} setToast('Connected to '+plName(e)+'.'); renderPlaylists(); }
                else setToast('Could not load '+plName(e)+'.'); publish(); }}); }
        function addFromPhone(p, cb){
            var e=saveEntry(entryFrom(p)); var rid=p.rid||null; var via=(p.via==='support')?' (remote help)':' from your phone';
            if(on()){
                setToast('Adding '+plName(e)+via+'…');
                if(rid||cb) phoneRids.push({rid:rid, pl:e, cb:cb, g:0});
                // Connections that arrive close together share ONE load. If a newer load replaces one that is
                // still running (the older one never finishes), the newer one reports for both.
                clearTimeout(phoneT); phoneT=setTimeout(function(){ var g=++phoneGen; phoneRids.forEach(function(x){ if(!x.g) x.g=g; });
                    reload({quiet:true, goHome:true, noPublish:true, early:true, done:function(){ var mine=phoneRids.filter(function(x){ return x.g&&x.g<=g; });
                        phoneRids=phoneRids.filter(function(x){ return !(x.g&&x.g<=g); });
                        mine.forEach(function(x){ var rr=resultFor(x.pl); if(x.rid) results[x.rid]=rr; try{ if(x.cb) x.cb(rr); }catch(_e){} }); publish(); }}); },1200);
                return; }
            // One connection at a time: make it the active connection if it loads.
            setToast('Loading '+plName(e)+via+'…');
            reload({quiet:true, only:e, noPublish:true, done:function(res, ok){
                if(ok){ Store.cfg=cfgKeep({mode:e.mode, url:e.url, epg:e.epg, server:e.server, user:e.user, pass:e.pass, name:plName(e), managed:!!e.managed}); Store.save();
                    try{ restoreConfig(); }catch(_e){} setToast('Connected to '+plName(e)+'.'); try{ goTo('home'); }catch(_e){} renderPlaylists(); }
                else setToast('Could not load '+plName(e)+(p.via==='support'?'.':'. Check the details on your phone.'));
                var rr=resultFor(e); if(rid) results[rid]=rr; try{ if(cb) cb(rr); }catch(_e){} publish(); }}); }
        // What the TV tells the phone: which connections exist, which are active, and how each load went.
        function hostOf(pl){ var u=pl.mode==='m3u'?pl.url:pl.server; try{ return new URL(u).host; }catch(e){ return String(u||'').replace(/^https?:\/\//,'').split(/[\/?#]/)[0]; } }
        function isActive(pl){ var c=Store.cfg||{}; if(on()){ if(pl.off) return false; var r=null; report.forEach(function(x){ if(x.key===keyOf(pl)) r=x; }); return !!(r&&r.ok); }
            return !!c.mode&&c.mode!=='multi'&&keyOf(pl)===keyOf(c); }
        function deviceState(forPhone){ var saved=Store.savedPlaylists||[];
            var conns=saved.map(function(pl){ var r=null; report.forEach(function(x){ if(x.key===keyOf(pl)) r=x; }); var act=isActive(pl);
                var hide=forPhone&&pl.managed;   // the customer's phone never sees support's details
                var o={ id:pl.id, name:plName(pl), mode:pl.mode, host:hide?'':hostOf(pl), user:hide?'':(pl.user||''), on:on()?!pl.off:(!pl.off&&act), active:act, managed:!!pl.managed, use:pl.use||null };
                if(on()&&r){ o.ok=r.ok; o.err=r.ok?'':String(r.err||'').slice(0,80); o.live=r.live; o.movies=r.movies; o.series=r.series; }
                if(pl.crashErr){ o.ok=false; o.err=pl.crashErr; }
                else if(act){ o.ok=true; o.live=S.live.length; o.movies=S.movies.length; o.series=S.series.length; }
                return o; });
            var keep={}, ks=Object.keys(results).sort(function(a,b){ return results[b].at-results[a].at; }).slice(0,12); ks.forEach(function(k){ keep[k]=results[k]; }); results=keep;
            return { mode:on()?'combined':'single', live:S.live.length, movies:S.movies.length, series:S.series.length, connections:conns, results:results, at:Date.now() }; }
        var pubT=null;
        function publish(){ clearTimeout(pubT); pubT=setTimeout(function(){ try{ var d=Store.device||{}; if(!d.deviceId||!d.deviceSecret||typeof Supa==='undefined') return;
            Supa.rpc('byo_device_report',{ p_device_id:d.deviceId, p_secret:d.deviceSecret, p_state:deviceState(true) },function(){}); }catch(e){} },250); }
        // "Active connection" card at the top of Settings > Connection.
        function renderActive(){ try{
            var pg=document.querySelector('.set-page[data-page="connection"]'); if(!pg) return; var box=$('conn-active');
            if(!box){ box=document.createElement('div'); box.id='conn-active'; box.className='conn-active'; var h=pg.querySelector('.sec-sub')||pg.querySelector('h3'); h.parentNode.insertBefore(box,h.nextSibling); }
            var c=Store.cfg||{}, html='';
            var all=Store.savedPlaylists||[];
            // The connection in use must be in the saved list so it can be switched off and back on.
            if(c.mode&&c.mode!=='multi'&&!all.some(function(p){ return keyOf(p)===keyOf(c); })){
                try{ saveEntry({ mode:c.mode, url:c.url, epg:c.epg, server:c.server, user:c.user, pass:c.pass, name:(c.name&&c.name!=='Synced from phone')?c.name:undefined, managed:!!c.managed }); }catch(_e){}
                all=Store.savedPlaylists||[]; }
            if(on()||all.length>=1){
                // Every saved connection with an on/off switch. Off = hidden from Live, Movies and Series, not deleted.
                var onN=all.filter(function(p){ return on()?!p.off:isActive(p); }).length;
                html='<div class="ca-k"><span class="ca-dot ok"></span>Your connections <span class="ca-cnt">'+onN+' of '+all.length+' on</span></div><div class="ca-list">'+all.map(function(pl,i){ var r=null; report.forEach(function(x){ if(x.key===keyOf(pl)) r=x; });
                    var shown=on()?!pl.off:isActive(pl);
                    var cls=!shown?'':(r?(r.ok?'ok':'bad'):'');
                    var st=!shown?'Off · hidden':(r?(r.ok?([r.live?n(r.live)+' live':'',r.movies?n(r.movies)+' movies':'',r.series?n(r.series)+' series':''].filter(Boolean).join(' · ')||'Connected'):'Could not load'):(loading?'Loading…':(on()?'':(isActive(pl)?([S.live.length?n(S.live.length)+' live':'',S.movies.length?n(S.movies.length)+' movies':'',S.series.length?n(S.series.length)+' series':''].filter(Boolean).join(' · ')||'In use'):'In use'))));
                    return '<div class="ca-row'+(shown?'':' ca-off')+'"><span class="ca-dot '+cls+'"></span><span class="ca-n">'+esc(plName(pl))+'</span><span class="ca-s">'+esc(st)+'</span>'+
                        '<button class="mc-btn mc-onoff ca-sw'+(shown?' on':'')+'" data-i="'+i+'" data-focusable="true" tabindex="0" aria-label="'+(shown?'Switch off ':'Switch on ')+esc(plName(pl))+'"><i></i></button></div>'; }).join('')+'</div>'+
                    '<div class="ca-hint">Switch a connection off to hide its channels, movies and series. Nothing is deleted. Switch it on again any time.</div>';
                box.innerHTML=html;
                [].forEach.call(box.querySelectorAll('.ca-sw'),function(b){ b.addEventListener('click',function(e){ e.stopPropagation(); var pl=all[+b.getAttribute('data-i')]; if(!pl) return;
                    var shown=on()?!pl.off:isActive(pl); setOnPl(pl,!shown); setTimeout(renderActive,50); }); });
                return; }
            if(c.mode&&c.mode!=='multi'&&c.managed){ html='<div class="ca-k"><span class="ca-dot ok"></span>Active: '+esc(c.name&&c.name!=='Synced from phone'?c.name:plName(c))+' <span class="mg-tag">'+icon('i-lock')+'Set up by BYO support</span></div>'+window.__managedSub(c)+
                '<div class="ca-s1">Live '+n(S.live.length)+' · Movies '+n(S.movies.length)+' · Series '+n(S.series.length)+'</div><div class="mg-note">The details are hidden. To use your own playlist, fill in the form below.</div>'; }
            else if(c.mode&&c.mode!=='multi'){ html='<div class="ca-k"><span class="ca-dot ok"></span>Active: '+esc(c.name&&c.name!=='Synced from phone'?c.name:plName(c))+'</div><div class="ca-s1">'+esc(hostOf(c))+' · Live '+n(S.live.length)+' · Movies '+n(S.movies.length)+' · Series '+n(S.series.length)+'</div>'; }
            else html='<div class="ca-k"><span class="ca-dot"></span>No connection yet. You are seeing demo content.</div>';
            box.innerHTML=html; }catch(e){} }
        // Connect a MAG portal from Settings > Connection (one connection, or added to the combined library).
        function connectPortal(){
            var portal=window.__cleanUrl($('k-portal').value), mac=Stalker.normMac($('k-mac').value);
            if(!/^https?:\/\//i.test(portal)){ setStatus('Enter the portal link from your provider, e.g. http://portal.example.com/c/','err'); return; }
            if(!mac){ setStatus('Enter the MAC address from your provider, e.g. 00:1A:79:12:34:56.','err'); return; }
            $('k-portal').value=portal; $('k-mac').value=mac;
            connectEntry(saveEntry({ mode:'stalker', server:portal, user:mac, pass:'' }), 'Signing in to the portal…'); }
        function connectEntry(e, msg){
            if(on()){ reload({ goHome:true }); return; }
            setStatus(msg||'Connecting…','info'); var mt=showConnectModal();
            reload({ quiet:true, only:e, noPublish:true, done:function(res, ok){ if(mt!==_connectToken) return; hideConnectModal();
                if(ok){ Store.cfg=cfgKeep({ mode:e.mode, server:e.server, user:e.user, pass:e.pass, name:plName(e) }); Store.save(); setStatus('Connected to '+plName(e)+'. Live '+n(S.live.length)+' · Movies '+n(S.movies.length)+' · Series '+n(S.series.length)+'.','ok'); renderPlaylists(); goTo('home'); }
                else setStatus((res&&res[0]&&res[0].err)||'Could not connect.','err');
                publish(); } }); }
        // Plex sign-in on the TV: show a code + QR, wait for approval, then load the libraries.
        var plexPoll=null;
        function plexSignIn(){ var box=$('plex-box'); if(!box) return; if(plexPoll){ plexPoll.cancel(); plexPoll=null; }
            box.innerHTML='<div class="px-wait">Getting a code from Plex…</div>'; try{ box.scrollIntoView({block:'center',behavior:'smooth'}); }catch(_e){}
            Plex.startPin(function(e, pin){ if(e){ box.innerHTML='<div class="px-err">'+esc(Plex.errText(e))+'</div>'; return; }
                var qr=''; try{ qr=QRCode.toSVG(QRCode.make(pin.authUrl), 6, 2); }catch(_e){}
                box.innerHTML='<div class="px-grid"><div class="px-qr">'+qr+'</div><div class="px-txt"><div class="px-k">Scan with your phone, or go to</div><div class="px-url">plex.tv/link</div><div class="px-k">and enter this code</div><div class="px-code">'+esc(pin.code)+'</div><div class="px-wait"><span class="px-spin"></span>Waiting for you to approve…</div></div></div>';
                plexPoll=Plex.pollPin(pin, function(e2, acc){ plexPoll=null;
                    if(e2){ box.innerHTML='<div class="px-err">'+esc(Plex.errText(e2))+'</div>'; return; }
                    box.innerHTML='<div class="px-ok">Signed in as '+esc(acc.user)+'. Loading your libraries…</div>';
                    connectEntry(saveEntry({ mode:'plex', server:'plex://account', user:acc.user, pass:acc.token }), 'Loading your Plex libraries…'); }); }); }
        // After a single connection is added from the Connection page while combining: rebuild everything.
        function afterConnect(){ renderActive(); publish(); if(!on()) return false; setTimeout(function(){ reload({goHome:true}); },50); return true; }
        // On app launch: bring the user's library back (combined, or the single active connection).
        function boot(){
            crashCheck();
            var list=bootList();
            // The saved copy is used whenever at least one connection is a playlist or provider account. With an Emby,
            // Jellyfin or Plex connection in the mix the copy still opens at once (it used to be skipped, so the whole
            // library was downloaded again on every start); those connections are then signed in quietly behind it.
            if(!list.length||!list.some(snapOk)){ libLog('no saved copy for this kind of source; downloading'); return bootLoad(); }
            var mixed=!list.every(snapOk);
            // Wait for the saved copy. A big library (tens of MB of JSON) can take well over the old
            // 4s limit to read + parse on a TV, and that limit meant the whole library was downloaded
            // again on EVERY launch. 25s now only guards against IndexedDB never answering at all.
            var started=false, t0=Date.now(); S._libFromSnapWait=true;
            var giveUp=setTimeout(function(){ if(!started){ started=true; S._libFromSnapWait=false; libLog('saved copy did not answer in 25s; downloading'); bootLoad(); } }, 25000);
            Snap.get(function(h){ if(started||!h||h.v!==1||!h.json||h.sig!==libSig(list)) return;
                try{ var hd=JSON.parse(h.json); if(!hd||!Array.isArray(hd.movies)) return; hd.live=[]; hd.series=hd.series||[];
                    revive(hd, list, h.pre, null, h.keys); if(started) return;
                    S.live=[]; S.movies=hd.movies; S.series=hd.series; S._libHead=true; S._libLoading=false;
                    libLog('quick start: Home opened from a small copy in '+(Date.now()-t0)+'ms');
                    try{ if($('view-home').classList.contains('active-view')) renderHome(); }catch(_e){}
                }catch(_e){} },'head');
            Snap.get(function(v){ if(started) return; var tRead=Date.now()-t0;
                if(!v){ started=true; clearTimeout(giveUp); S._libFromSnapWait=false; libLog('no saved copy yet ('+tRead+'ms); downloading'); return bootLoad(); }
                if((v.v!==1&&v.v!==2)||!v.json){ started=true; clearTimeout(giveUp); S._libFromSnapWait=false; libLog('saved copy is from an older format; downloading'); return bootLoad(); }
                if(v.sig!==libSig(list)){ started=true; clearTimeout(giveUp); S._libFromSnapWait=false; libLog('saved copy is for a different connection; downloading'); return bootLoad(); }
                try{ var t1=Date.now(); var d=JSON.parse(v.json); if(!d||!Array.isArray(d.live)) throw 0;
                    var fx=revive(d, list, v.pre, v.part, v.keys); if(started) return; started=true; clearTimeout(giveUp); S._libFromSnapWait=false;
                    S.live=d.live; S.movies=d.movies||[]; S.series=d.series||[]; S.replay=[]; S.emby=null; S.xtream=fx;
                    S._libLoading=false; S._libFailed=false; S._libFromSaved=true;
                    S._libHead=false;
                    var ageMin=Math.round((Date.now()-(v.at||0))/60000); S._snapAt=v.at||0; var fresh=Date.now()-(v.at||0)<snapMaxAge();
                    libLog('opened saved copy: read '+tRead+'ms, parse '+(Date.now()-t1)+'ms, '+(v.json.length/1048576).toFixed(1)+' MB, '+ageMin+' min old');
                    try{ renderAll(); }catch(_e){} try{ window.__byoLibTick&&window.__byoLibTick(); }catch(_e){}
                    if(!mixed&&Date.now()-(v.at||0)<snapMaxAge()) return;           // recent enough: no download at all
                    libLog(mixed&&Date.now()-(v.at||0)<snapMaxAge()?'library kept on screen; signing in to the other connections in the background':'saved copy is due for a refresh (setting: '+(st().libRefresh||'week')+'); refreshing quietly in the background');
                    setTimeout(function(){ reload({ quiet:true, silent:true, refresh:true, keepSnap:(mixed&&fresh), keepFilters:true, noRetry:false, only:on()?null:list[0], noPublish:true }); }, 8000);
                }catch(e){ if(!started){ started=true; clearTimeout(giveUp); } S._libFromSnapWait=false; libLog('saved copy could not be read ('+(e&&e.message||'bad data')+'); downloading'); bootLoad(); } }); }
        function bootLoad(){ try{ var tb=Date.now(); libLog('downloading library from provider');
            if(on()){ if(included().length) reload({quiet:true, early:true, onEarly:function(){ S._libLoading=false; try{ window.__byoLibTick&&window.__byoLibTick(); }catch(_e){} try{ if($('view-home').classList.contains('active-view')) renderHome(); }catch(_e){} }, done:function(r,ok){ S._libLoading=false; if(!ok){ S._libFailed=true; try{ renderHome(); }catch(_e){} } try{ window.__byoLibTick&&window.__byoLibTick(); }catch(_e){} }}); else S._libLoading=false; return; }
            var c=Store.cfg||{}; if(!c.mode||c.mode==='multi'){ S._libLoading=false; return; }
            if((c.mode==='m3u'&&!c.url)||(c.mode!=='m3u'&&!c.server)){ S._libLoading=false; return; }
            reload({quiet:true, only:{mode:c.mode,url:c.url,epg:c.epg,server:c.server,user:c.user,pass:c.pass,name:c.name},
                done:function(res, ok){ S._libLoading=false; libLog(ok?('downloaded in '+Math.round((Date.now()-tb)/1000)+'s'):'download failed'); if(!ok){ S._libFailed=true; try{ renderHome(); }catch(_e){} } try{ window.__byoLibTick&&window.__byoLibTick(); }catch(_e){} }});
        }catch(e){ S._libLoading=false; } }
        // Switch one saved connection on or off (from the phone page). Combined library: rebuild without it /
        // with it. One-at-a-time: switching off the one in use moves to the next one that is on.
        function setOn(id, want){ var saved=Store.savedPlaylists||[], pl=null; saved.forEach(function(x){ if(x.id===id) pl=x; }); return pl?setOnPl(pl, want):false; }
        function setOnPl(pl, want){ var saved=Store.savedPlaylists||[];
            var c0=Store.cfg||{}, shown=on()?!pl.off:!!(c0.mode&&c0.mode!=='multi'&&keyOf(c0)===keyOf(pl));
            if(!!want===shown){ publish(); return true; }   // already as asked
            pl.off=!want; Store.save(); setToast((want?'Switched on: ':'Switched off: ')+plName(pl)+'.');
            if(on()){ if(included().length) reload({quiet:true}); else { Store.cfg={}; Store.save(); try{ clearLibrary(); }catch(e){} renderPlaylists(); publish(); } return true; }
            var c=Store.cfg||{}, hasActive=!!(c.mode&&c.mode!=='multi'), wasActive=hasActive&&keyOf(c)===keyOf(pl);
            if(want){
                if(!hasActive){ useSaved(pl); return true; }                       // nothing shown yet: use this one
                if(wasActive){ try{ renderPlaylists(); }catch(e){} publish(); return true; }
                // Another connection is showing: show both together (combined library) rather than replacing it.
                var cur=null; saved.forEach(function(x){ if(keyOf(x)===keyOf(c)) cur=x; });
                saved.forEach(function(x){ x.off=!(x===pl||x===cur); });
                st().combineSources=true; Store.save();
                setToast('Showing '+(cur?plName(cur)+' and ':'')+plName(pl)+' together.');
                reload({quiet:true}); try{ renderPlaylists(); }catch(e){} return true; }
            // Switching off the one being shown: hide its content (nothing else is switched on in this mode).
            if(wasActive){ Store.cfg={}; Store.save(); try{ clearLibrary(); }catch(e){} try{ renderAll(); }catch(e){} }
            try{ renderPlaylists(); }catch(e){} publish(); return true; }
        return { retry:retry, setUse:setUse, rebuildForUse:rebuildForUse, useSaved:useSaved, setOn:setOn, setOnPl:setOnPl, on:on, plexSignIn:plexSignIn, connectEntry:connectEntry, saveEntry:saveEntry, connectPortal:connectPortal, publish:publish, renderActive:renderActive, addFromPhone:addFromPhone, deviceState:deviceState, keyOf:keyOf, reload:reload, reg:reg, ensureSeries:ensureSeries, altUrls:altUrls, render:render, afterConnect:afterConnect, boot:boot, _merge:{vod:mergeVod,live:mergeLive,norm:normTitle} };
    })();
