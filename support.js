    /* ============================================================================
       REMOTE HELP. The customer opens Settings > Connection > Get remote help, the TV
       shows a 4-digit code, and BYO support types that code into the admin console.
       While help is on, the TV checks in every few seconds, applies what support sends
       (connections, settings, a message, trial days, sections on/off, refresh, sign out)
       and reports back "done" or the error. Nothing happens without the code, the TV
       always shows that help is on, and the customer can end it at any time.
       Sections switched off by support stay off until switched back on (read at start-up).
       ============================================================================ */
    var Support=(function(){
        var LS='byo_support', FLAGS_LS='byo_flags';
        var sess=null, pollT=null, busy=false, log=[], lastStatus='', agent='';
        function load(){ try{ sess=JSON.parse(localStorage.getItem(LS)||'null'); }catch(e){ sess=null; } }
        function save(){ try{ if(sess) localStorage.setItem(LS, JSON.stringify(sess)); else localStorage.removeItem(LS); }catch(e){} }
        function devKey(){ try{ return Billing.deviceId(); }catch(e){ return (Store.device&&Store.device.deviceId)||''; } }
        function plat(){ var d=window.__byoDevice||{}; return d.platform==='android'?(d.tv?'Android TV':'Android'):(window.tizen?'Samsung Tizen':'Web'); }

        // What support sees about this TV. Never includes passwords or playlist URLs.
        function snapshot(){ var d=window.__byoDevice||{}, lib={}; try{ lib=Multi.deviceState(); }catch(e){ lib={}; }
            var b={}; try{ var ax=Billing.access(); b={ state:billState(ax), days_left:Billing.daysLeft(), access:ax?ax.state:'', until:(ax&&ax.until)||'' }; }catch(e){}
            var p=Store.parental||{};
            return { version:d.version||'', hw:(function(){ try{ return Billing.hwId(); }catch(e){ return ''; } })(), platform:plat(), model:d.model||'', country:(Store.settings&&Store.settings.region)||'', lang:(Store.settings&&Store.settings.lang)||'en',
                profiles:(Store.profiles||[]).length, parental:{ enabled:!!p.enabled, has_pin:!!p.pin, lock_settings:!!p.lockSettings },
                flags:flags(), billing:b, library:lib, diag:diag(true), at:Date.now() }; }
        // What happened on this TV (crashes, last steps, memory), so support can see it without a photo of the screen.
        function diag(full){ var o={};
            try{ if(window.ByoAndroid&&ByoAndroid.diagInfo) o=JSON.parse(ByoAndroid.diagInfo())||{}; }catch(e){ o={}; }
            try{ if(window.ByoAndroid&&ByoAndroid.m3uLimitMb) o.limitMb=+ByoAndroid.m3uLimitMb()||0; }catch(e){}
            try{ if(full) o.lib=(S._libLog||[]).slice(-6); }catch(e){}
            if(!full){ delete o.crumbs; o.crashes=String(o.crashes||'').split(',').slice(0,3).join(','); o.last=String(o.last||'').slice(0,160); }
            return o; }

        // ---------- sections on/off ----------
        var FLAG_SEL={ live:'.nav [data-view="live"]', sports:'.nav [data-view="sports"]', movies:'.nav [data-view="movies"]', series:'.nav [data-view="series"]', guide:'#nav-guide-dd', assistant:'.nav-ask-btn' };
        function flags(){ try{ return JSON.parse(localStorage.getItem(FLAGS_LS)||'{}')||{}; }catch(e){ return {}; } }
        function applyFlags(f){ f=f||{}; try{ localStorage.setItem(FLAGS_LS, JSON.stringify(f)); }catch(e){}
            try{ if(window.Promo&&Promo.fromFlags) Promo.fromFlags(f); }catch(_p){}
            Object.keys(FLAG_SEL).forEach(function(k){ var off=(f[k]===false); document.querySelectorAll(FLAG_SEL[k]).forEach(function(el){ el.classList.toggle('flag-off', off); }); }); }
        function flagAllows(view){ var f=flags(); var k=(view==='guide'||view==='replay'||view==='epg')?'guide':(view==='ask'?'assistant':view); return f[k]!==false; }
        // What every TV reports when it checks in: nothing personal, no playlist links, servers or logins.
        function billState(ax){ if(Billing.isBlocked()) return 'blocked'; if(ax&&ax.state==='ended') return 'expired';
            if(Billing.grantedUntil()) return 'enabled'; if(Billing.subActive()) return 'active'; return Billing.inTrial()?'trial':'expired'; }
        function fleetState(){ var d=window.__byoDevice||{}, b={}, lib={};
            try{ var ax=Billing.access(); b={ state:billState(ax), days_left:Billing.daysLeft(), access:ax?ax.state:'' }; try{ if(Billing.inTrial()) b.ends=new Date(Billing.trialEndsAt()).toISOString(); }catch(_e){} }catch(e){}
            try{ lib={ live:(S.live||[]).length, movies:(S.movies||[]).length, series:(S.series||[]).length, connections:(Store.savedPlaylists||[]).length||((Store.cfg&&Store.cfg.mode)?1:0) }; }catch(e){}
            return { version:d.version||'', hw:(function(){ try{ return Billing.hwId(); }catch(e){ return ''; } })(), platform:plat(), model:d.model||'', country:(Store.settings&&Store.settings.region)||'', lang:(Store.settings&&Store.settings.lang)||'en',
                profiles:(Store.profiles||[]).length, billing:b, library:lib, diag:diag(false) }; }
        // A salesperson tapped Activate: the connection assigned to this device is collected and added by itself.
        var provBusy=false, provNext=0;
        // A salesperson's Activate must not leave the first-run setup screen ("Activate your device") on top of the app.
        function leaveSetup(){ try{ if(typeof _leaveActivation==='function') _leaveActivation(); }catch(e){}
            try{ Store.settings.firstRun=false; Store.save(); }catch(e){}
            try{ if(typeof closeWelcome==='function') closeWelcome(); }catch(e){}
            try{ if(typeof goTo==='function') goTo('home'); }catch(e){} }
        function pickupProvision(){ if(provBusy||Date.now()<provNext) return; var k=devKey(); if(!k||typeof Supa==='undefined') return; provBusy=true;
            // The connection is released to the first app that asks, tied to a random value only this install knows, so
            // someone who merely knows the device key cannot collect the same login afterwards.
            var nonce=''; try{ nonce=localStorage.getItem('byo_prov_nonce')||''; if(!nonce){ var a=new Uint8Array(16); (window.crypto||window.msCrypto).getRandomValues(a); for(var i=0;i<a.length;i++) nonce+=('0'+a[i].toString(16)).slice(-2); localStorage.setItem('byo_prov_nonce',nonce); } }catch(e){ nonce=''; }
            var got=function(err,res){
                // A backend that has not been updated yet does not know the extra value: ask the old way once.
                if(err&&nonce){ nonce=''; Supa.rpc('byo_provision_fetch',{ p_device_key:k },got); return; }
                if(err||!res||!res.conn){ provBusy=false; return; }
                var p=res.conn, fin=false;
                function report(ok,why){ if(fin) return; fin=true; provBusy=false; if(!ok) provNext=Date.now()+120000;
                    Supa.rpc('byo_provision_ack',{ p_device_key:k, p_ok:!!ok, p_err:String(why||'').slice(0,180) },function(){ if(ok) setTimeout(checkin,1500); }); }
                var guard=setTimeout(function(){ report(false,'timeout'); },600000);
                try{ Multi.addFromPhone({ mode:p.mode, name:p.name||'BYO Player', url:p.url||'', epg:p.epg||'', server:p.server||'', user:p.user||'', pass:p.pass||'', via:'support' },function(r){ clearTimeout(guard);
                        if(r&&r.ok){ report(true); try{ leaveSetup(); }catch(e){} try{ message('BYO Player is ready','Your account has been activated and your channels, movies and series are loading.\nHappy watching!',true,'Start watching'); }catch(e){} try{ unlockedNow(); }catch(e){} }
                        else report(false,(r&&r.err)||'could not load'); }); }
                catch(e){ clearTimeout(guard); report(false,String(e&&e.message||e)); } };
            Supa.rpc('byo_provision_fetch', nonce?{ p_device_key:k, p_nonce:nonce }:{ p_device_key:k }, got); }
        function onFlags(res){ if(!res||typeof res!=='object'||res.error) return; applyFlags(res); if(typeof res.referred!=='undefined'){ try{ localStorage.setItem('byo_ref_on','1'); if(res.referred) localStorage.setItem('byo_ref_done','1'); }catch(_r){}  if(res.ref_required&&!res.referred){ try{ Billing.requireReferral(); }catch(_a){} } }   /* existing and updated installs are never asked */
            if(res.provision) pickupProvision();
            // access set by support (enable / end / block) is kept on the server and applied at every check-in
            try{ var cur=Billing.access(); var want=(res.access&&res.access.state)?res.access:null; if(JSON.stringify(cur||null)!==JSON.stringify(want)){ var wasLocked=Billing.locked(); Billing.setAccess(want);
                if(!wasLocked&&Billing.locked()){ try{ if($('view-player').classList.contains('active-view')) exitPlayer(); }catch(e){} try{ Billing.openWall(Billing.isBlocked()?'blocked':'expired'); }catch(e){} }
                if(wasLocked&&!Billing.locked()&&want&&want.state==='active') activated(want);
                else if(wasLocked&&!Billing.locked()) message(want&&want.state==='active'?'BYO Player is enabled':'Access restored', want&&want.state==='active'?('BYO support has enabled BYO Player on this TV until '+new Date(want.until).toLocaleDateString(undefined,{ day:'numeric', month:'long', year:'numeric' })+'.\nHappy watching!'):'BYO support has restored BYO Player on this TV.\nHappy watching!', true, 'Continue watching');
                try{ if($('view-home').classList.contains('active-view')) renderHome(); }catch(e){}
                setTimeout(checkin, 1500); } }catch(e){} }   // report the new state straight back so the console is current
        function checkin(){ var k=devKey(); if(!k||typeof Supa==='undefined') return;
            Supa.rpc('byo_device_checkin',{ p_device_key:k, p_state:fleetState() },function(err,res){
                if(err){ Supa.rpc('byo_device_flags',{ p_device_key:k },function(e2,r2){ if(!e2) onFlags(r2); }); return; }   // older backend
                onFlags(res); }); }
        var checkT=null;
        // Quick access check (enable / disable from the console shows within ~20 s)
        function quick(){ var k=devKey(); if(!k||typeof Supa==='undefined') return;
            // asked for by this page's timer and, on Android, by the player as well: once per 15 seconds is enough
            var now=Date.now(); if(quick._t&&now-quick._t<15000) return; quick._t=now;
            // A hidden page stops asking, except while the Android full-screen player is in front of it: that is exactly
            // when a Save or "Show on that TV" from the support console has to get through.
            if(document.hidden){ var nat=false; try{ nat=!!(window.ByoAndroid&&ByoAndroid.playerOpen&&ByoAndroid.playerOpen()); }catch(_n){} if(!nat) return; }
            Supa.rpc('byo_device_flags',{ p_device_key:k },function(err,res){ if(!err) onFlags(res); }); }
        var quickT=null; try{ window.__byoQuick=quick; }catch(_q){}   // the Android player also asks for this check itself, in case the hidden page's own timer is being slowed down
        function bootFlags(){ applyFlags(flags()); checkin(); if(!checkT) checkT=setInterval(checkin, 15*60000); if(!quickT) quickT=setInterval(quick, 20000);
            document.addEventListener('visibilitychange',function(){ if(!document.hidden) checkin(); }); }

        // ---------- overlay ----------
        function ov(){ var o=$('support-ov'); if(o) return o;
            o=document.createElement('div'); o.id='support-ov'; o.className='support-ov hidden';
            o.innerHTML='<div class="sup-card sup-sink" data-focusable="true" tabindex="0"><div class="sup-head"><span class="sup-ic">'+icon('i-bell')+'</span><div><div class="sup-title">Remote help</div><div class="sup-sub" id="sup-sub"></div></div></div>'+
                '<div class="sup-live hidden" id="sup-live"></div><div class="sup-code" id="sup-code"></div><div class="sup-timer" id="sup-timer"></div><div class="sup-status" id="sup-status"></div><div class="sup-log" id="sup-log"></div>'+
                '</div>';
            ($('stage')||document.body).appendChild(o);
            return o; }
        // Where the remote was before a help screen opened. Focus goes back there a moment AFTER the
        // screen closes, so the OK press that closed it can't also press whatever is underneath
        // (that is what opened the Subscribe screen on Home).
        var backTo=null, msgBackTo=null;
        function usable(el){ return !!(el&&el.isConnected&&el.offsetParent!==null&&!(el.closest&&(el.closest('#support-ov')||el.closest('#support-msg')))); }
        function restore(el, fallback){ setTimeout(function(){ try{ if(usable(el)) Nav.setFocus(el); else if(fallback&&usable(fallback)) Nav.setFocus(fallback); else Nav.focusFirst(); }catch(e){} }, 300); }
        function syncWall(){ var on=isOpen()||msgOpen(); document.body.classList.toggle('sup-on', on);
            if(!on){ try{ if(!Billing.locked()&&Billing.isWallOpen()) Billing.closeWall(); }catch(e){} try{ if(Billing.locked()&&!Billing.isWallOpen()) setTimeout(function(){ if(!isOpen()&&!msgOpen()&&Billing.locked()) Billing.openWall('expired'); },350); }catch(e){} } }
        function show(){ if(!isOpen()) backTo=Nav.current; document.body.classList.add('sup-on'); ov().classList.remove('hidden'); paint(); setTimeout(function(){ try{ var c=document.querySelector('#support-ov .sup-card'); if(c&&!msgOpen()) Nav.setFocus(c); }catch(e){} },30); }   // no buttons: support ends the session; Back hides this screen
        function hide(){ var o=$('support-ov'); if(o) o.classList.add('hidden'); try{ renderCard(); }catch(e){} if(!msgOpen()) restore(backTo, $('btn-support')); syncWall(); }
        function isOpen(){ var o=$('support-ov'); return !!(o&&!o.classList.contains('hidden')); }
        function paint(){ if(!$('support-ov')) return;
            var st=sess?sess.status:'none', code=sess?sess.code:'';
            $('sup-code').innerHTML=code?code.split('').map(function(c){ return '<span>'+esc(c)+'</span>'; }).join(''):'';
            var live=(st==='connected'); $('sup-code').classList.toggle('hidden', live); $('support-ov').classList.toggle('is-live', live);
            $('sup-live').classList.toggle('hidden', !live);
            if(live) $('sup-live').innerHTML='<div class="sl-top"><span class="sl-dot"></span><span class="sl-t">Support is connected</span></div>'+
                '<div class="sl-s">'+esc(agent||'BYO support')+' is setting up your TV now. This usually takes <b>less than 10 minutes</b>.</div>'+
                '<div class="sl-s sl-after">When support is done, you will be able to watch Live TV, movies and series.</div>'+(code?'<div class="sl-c">Code '+esc(code)+'</div>':'');
            var tid=String(devKey()||'').slice(-6).toUpperCase();
            $('sup-sub').textContent= st==='connected' ? 'Changes support makes show up below.' :
                                      st==='waiting' ? 'Read this code to BYO support. It works for 15 minutes.'+(tid?' TV ID '+tid+'.':'') :
                                      st==='opening' ? 'Getting a code…' : 'Help has ended.';
            $('sup-status').textContent= st==='waiting' ? 'Waiting for support to connect…' : st==='connected' ? '' : (sess&&sess.err)||''; tickTimer();
            $('sup-log').innerHTML=log.slice(-6).reverse().map(function(l){ return '<div class="sup-li '+(l.ok===false?'err':(l.ok?'ok':''))+'"><b>'+esc(l.t)+'</b>'+(l.d?'<span>'+esc(l.d)+'</span>':'')+'</div>'; }).join(''); }
        // Time left, from the same end time the support console shows ("Ends in"). It moves when support adds time.
        function fmtLeft(ms){ var t=Math.max(0,Math.floor(ms/1000)), m=Math.floor(t/60), sec=t%60; return m+':'+(sec<10?'0':'')+sec; }
        function tickTimer(){ var el=$('sup-timer'); if(!el) return;
            var st=sess?sess.status:'', exp=sess&&sess.exp;
            if(!exp||(st!=='waiting'&&st!=='connected')){ el.textContent=''; el.classList.add('hidden'); return; }
            el.classList.remove('hidden');
            el.innerHTML=(st==='connected'?'Time remaining ':'Code expires in ')+'<b>'+fmtLeft(exp-Date.now())+'</b>'; }
        setInterval(function(){ try{ if(isOpen()) tickTimer(); }catch(e){} }, 1000);
        function note(t, d, ok){ log.push({t:t, d:d||'', ok:ok}); if(log.length>30) log=log.slice(-30); paint(); }

        // Card at the top of Settings > Connection.
        function renderCard(){ try{
            var pg=document.querySelector('.set-page[data-page="connection"]'); if(!pg) return;
            var box=$('support-card'); if(!box){ box=document.createElement('div'); box.id='support-card'; box.className='conn-phone support-card'; var anchor=pg.querySelector('.conn-phone'); if(anchor) anchor.parentNode.insertBefore(box, anchor.nextSibling); else pg.appendChild(box); }
            var on=active();
            box.innerHTML='<div class="conn-phone-left"><div class="conn-phone-ic">'+icon('i-bell')+'</div><div><div class="conn-phone-title">'+(on?'Remote help is on':'Need help? Get remote help')+'</div>'+
                '<div class="conn-phone-sub">'+(on?(sess.status==='connected'?'Support is connected'+(agent?' ('+esc(agent)+')':'')+'.':'Code '+esc(sess.code)+', waiting for support.'):'Get a 4-digit code and read it to BYO support. They can set up your connection and settings for you.')+'</div></div></div>'+
                '<button class="s-btn primary" id="btn-support" data-focusable="true" tabindex="0">'+icon('i-bell')+'<span>'+(on?'Open':'Get remote help')+'</span></button>';
            $('btn-support').addEventListener('click', function(){ if(active()) show(); else open(); });
        }catch(e){} }

        // ---------- session ----------
        function active(){ return !!(sess&&(sess.status==='waiting'||sess.status==='connected'||sess.status==='opening')); }
        function open(){ if(typeof Supa==='undefined'||!Supa.configured||!Supa.configured()){ setToast('Remote help needs an internet connection.'); return; }
            var k=devKey(); if(!k){ setToast('Remote help is not available on this TV yet.'); return; }
            sess={ status:'opening' }; log=[]; agent=''; addsThisSession=0; show();
            Supa.rpc('byo_support_open',{ p_device_key:k, p_state:snapshot() },function(err,res){
                if(err||!res||res.error){ sess={ status:'ended', err:(res&&res.error)?('Could not start help: '+res.error):'Could not reach BYO support. Check the internet connection and try again.' }; save(); paint(); renderCard(); return; }
                sess={ id:res.session_id, token:res.token, code:res.code, status:'waiting', exp:Date.parse(res.expires_at)||Date.now()+15*60000 }; save(); paint(); renderCard(); startPoll(); }); }
        // Same as open(), but without the overlay: used by the welcome activation screen, which shows
        // the code itself. cb(err, { code, exp }) once the code is ready.
        function openQuiet(cb){ if(typeof Supa==='undefined'||!Supa.configured||!Supa.configured()) return cb('No internet connection');
            var k=devKey(); if(!k) return cb('This device has no ID yet');
            stopPoll(); sess={ status:'opening' }; log=[]; agent=''; addsThisSession=0;
            Supa.rpc('byo_support_open',{ p_device_key:k, p_state:snapshot() },function(err,res){
                if(err||!res||res.error){ sess=null; save(); renderCard(); return cb((res&&res.error)||err||'No reply from BYO support'); }
                sess={ id:res.session_id, token:res.token, code:res.code, status:'waiting', exp:Date.parse(res.expires_at)||Date.now()+15*60000 }; save(); renderCard(); startPoll();
                cb(null,{ code:res.code, exp:sess.exp }); }); }
        function end(byUser){ if(sess&&sess.id&&sess.token){ try{ Supa.rpc('byo_support_end',{ p_session_id:sess.id, p_token:sess.token },function(){}); }catch(e){} }
            stopPoll(); if(byUser) setToast('Remote help ended.'); sess=null; save(); var o=$('support-ov'); if(o) o.classList.add('hidden'); renderCard(); try{ var b=$('btn-support'); if(b&&byUser) Nav.setFocus(b); }catch(e){} }
        function startPoll(){ stopPoll(); pollT=setInterval(poll, 4000); setTimeout(poll, 600); }
        function stopPoll(){ if(pollT){ clearInterval(pollT); pollT=null; } }
        var busyAt=0;
        function poll(){ if(!sess||!sess.id) return; if(busy&&Date.now()-busyAt<20000) return; busy=true; busyAt=Date.now();   // never let one lost reply stop the check-ins
            Supa.rpc('byo_support_poll',{ p_session_id:sess.id, p_token:sess.token, p_state:snapshot() },function(err,res){ busy=false;
                if(err||!res) return;                                   // network blip: try again next tick
                if(res.error){ note('Help stopped', res.error, false); sess.status='ended'; finish(); return; }
                if(res.claimed_by) agent=res.claimed_by; if(res.expires_at){ var ex=Date.parse(res.expires_at); if(ex&&ex!==sess.exp){ sess.exp=ex; save(); } }
                if(res.status!==sess.status){ var was=sess.status; sess.status=res.status; save();
                    if(res.status==='connected'&&was!=='connected'){
                        try{ if(typeof window.__onSupportConnected==='function'){ var f=window.__onSupportConnected; window.__onSupportConnected=null; f(agent); } }catch(e){} }
                    if(res.status==='ended'||res.status==='expired'){
                        if(res.status==='expired') setToast(res.status==='expired'&&was==='waiting'?'The help code expired.':'Remote help has ended.');
                        else if(res.ended_by==='timeout') { note('Help time is up',''); message('Remote help has ended','The time for this help session ran out. If you still need help, open Get remote help again for a new code.', true); }
                        else { note('Support has finished',''); message('All done!', (agent?agent+' from ':'')+'BYO support has finished setting up your TV.\nYou can now watch Live TV, movies and series. Happy watching!', true); }
                        finish(); return; }
                    paint(); renderCard(); }
                (res.commands||[]).forEach(run); }); }
        function finish(){ stopPoll(); sess=null; save(); paint(); renderCard(); var o=$('support-ov'); if(o&&!o.classList.contains('hidden')){ o.classList.add('hidden'); if(!msgOpen()) restore(backTo, $('btn-support')); } syncWall(); }
        function ack(cmd, ok, msg){ note(label(cmd), msg, ok); if(!ok) setToast(label(cmd)+': '+msg);
            if(!sess||!sess.id) return; Supa.rpc('byo_support_ack',{ p_session_id:sess.id, p_token:sess.token, p_command_id:cmd.id, p_ok:!!ok, p_result:String(msg||'').slice(0,380) },function(){}); }
        function label(cmd){ var p=cmd.payload||{}; switch(cmd.kind){
            case 'connection.add': return 'Connection added: '+(p.name||p.mode||'');
            case 'connection.remove': return 'Connection removed';
            case 'settings': return 'Settings changed';
            case 'message': return 'Message from support';
            case 'refresh': return p.id?('Loaded again: '+(p.name||'connection')):'Library refreshed';
            case 'signout': return 'Signed out';
            case 'billing.refresh': case 'trial.add': case 'access.set': return 'Trial / subscription updated';
            case 'flags': return 'Sections updated';
            default: return cmd.kind; } }

        function unlockedNow(){ try{ if(Billing.isWallOpen()&&!Billing.locked()) Billing.closeWall(); }catch(e){}
            try{ if($('view-home').classList.contains('active-view')) renderHome(); }catch(e){} }
        // Adding connections from remote help.
        // Combined library (the usual case): connections that arrive together are handed over at once and
        // share ONE load of the library (Multi groups them), instead of reloading everything per connection.
        // Single-connection mode: one at a time, since a second load would cancel the first. A second
        // connection in the same help session joins the library instead of replacing the first one.
        var addQ=[], adding=false, addsThisSession=0;
        var waitFix={};   // connection key -> the support command it came from, while a background retry may still fix it
        window.__byoConnRecovered=function(pl, rr){ try{ var k=Multi.keyOf(pl), cmd=waitFix[k]; if(!cmd) return; delete waitFix[k];
            ack(cmd, true, 'Loaded after retrying'+(rr&&rr.live!=null?': '+(rr.live||0)+' channels, '+(rr.movies||0)+' movies, '+(rr.series||0)+' series':'')); }catch(e){} };
        function pumpAdds(){ while(!adding&&addQ.length){
            var it=addQ.shift(), cmd=it.cmd, p=it.p;
            var combine=(typeof p.combine==='boolean')?p.combine:!!(Store.settings&&Store.settings.combineSources);
            if(addsThisSession>0&&(Store.savedPlaylists||[]).length) combine=true;
            if(addQ.length) combine=combine||addQ.some(function(x){ return x.p.combine!==false; });
            Store.settings.combineSources=combine; Store.save();
            addsThisSession++;
            startAdd(cmd, p, !combine); } }
        function startAdd(cmd, p, serial){ var settled=false; if(serial) adding=true;
            note('Adding '+(p.name||p.mode)+'…','',null);
            var done=function(r){ if(settled) return; settled=true; clearTimeout(guard);
                if(r&&r.ok) ack(cmd,true,'Loaded'+(r.live!=null?': '+(r.live||0)+' channels, '+(r.movies||0)+' movies, '+(r.series||0)+' series':''));
                else { var why=(r&&r.err)||'Could not load this connection';
                    // Timeouts and network trouble are retried by the phone in the background; say so, and
                    // turn this item into "done" if a retry works (see __byoConnRecovered).
                    if(!/wrong username|refused access|not an m3u|not found|not valid|could not find/i.test(why)){
                        try{ waitFix[Multi.keyOf({ mode:p.mode, url:p.url||'', server:p.server||'', user:p.user||'' })]=cmd; }catch(_e){}
                        why=why.replace(/[.\s]+$/,'')+'. Retrying automatically in 1, 3 and 10 minutes.'; }
                    ack(cmd,false,why); }
                if(serial){ adding=false; setTimeout(pumpAdds,300); } };
            var guard=setTimeout(function(){ done({ ok:false, err:'Still loading after 10 minutes (very large library or slow server)' }); },600000);
            try{ Multi.addFromPhone({ mode:p.mode, name:p.name||'', url:p.url||'', epg:p.epg||'', server:p.server||'', user:p.user||'', pass:p.pass||'', via:'support' }, done); }
            catch(e){ done({ ok:false, err:'Error: '+String(e&&e.message||e).slice(0,120) }); } }
        // ---------- applying commands ----------
        function run(cmd){ var p=cmd.payload||{};
            try{ switch(cmd.kind){
                case 'connection.add': {
                    if(!p.mode||!/^(xtream|m3u|emby|jellyfin)$/.test(p.mode)) return ack(cmd,false,'Unknown connection type');
                    if(p.mode==='m3u'&&!p.url) return ack(cmd,false,'Playlist URL missing');
                    if(p.mode!=='m3u'&&!p.server) return ack(cmd,false,'Server URL missing');
                    note('Queued '+(p.name||p.mode)+'…','',null);
                    addQ.push({ cmd:cmd, p:p }); pumpAdds();
                    return; }
                case 'connection.remove': {
                    var saved=Store.savedPlaylists||[], hit=null; saved.forEach(function(x){ if(x.id===p.id) hit=x; });
                    if(!hit) return ack(cmd,false,'That connection is no longer on this TV');
                    var wasActive=false; try{ wasActive=Store.cfg&&Store.cfg.mode&&Store.cfg.mode!=='multi'&&Multi.keyOf(Store.cfg)===Multi.keyOf(hit); }catch(e){}
                    Store.savedPlaylists=saved.filter(function(x){ return x!==hit; }); Store.save();
                    if(Store.settings&&Store.settings.combineSources&&Store.savedPlaylists.length){ Multi.reload({ quiet:true }); }
                    else if(wasActive||!Store.savedPlaylists.length){ Store.cfg={}; if(Store.settings) Store.settings.combineSources=false; Store.save(); clearLibrary(); }
                    try{ renderPlaylists(); }catch(e){}
                    return ack(cmd,true,'Removed '+(hit.name||hit.mode)); }
                case 'settings': {
                    var done=[];
                    if(p.lang){ try{ if(window.L18N) L18N.set(p.lang); else { Store.settings.lang=p.lang; Store.save(); } done.push('language '+p.lang); }catch(e){} }
                    if(p.parental){ var pc=Store.parental||(Store.parental={enabled:false,pin:'',lockSettings:false,genres:{}}), q=p.parental;
                        if(q.pin!=null){ var pin=String(q.pin).replace(/\D/g,''); if(pin&&pin.length!==4) return ack(cmd,false,'PIN must be 4 digits'); pc.pin=pin; done.push(pin?'new parental PIN':'parental PIN cleared'); if(!pin) pc.enabled=false; }
                        if(typeof q.enabled==='boolean'){ if(q.enabled&&!pc.pin) return ack(cmd,false,'Set a PIN before turning parental controls on'); pc.enabled=q.enabled; done.push('parental controls '+(q.enabled?'on':'off')); }
                        if(typeof q.lockSettings==='boolean'){ pc.lockSettings=q.lockSettings; done.push('settings lock '+(q.lockSettings?'on':'off')); }
                        Store.save(); try{ renderParental(); }catch(e){} try{ renderAll(); }catch(e){} }
                    if(p.sections&&typeof p.sections==='object'){   // sections per connection: { id: { live, movies, series } }
                        var ch=0, names=[]; Object.keys(p.sections).forEach(function(id){ if(Multi.setUse(id, p.sections[id]||{})){ ch++;
                            var pl=(Store.savedPlaylists||[]).filter(function(x){ return x.id===id; })[0], u=p.sections[id]||{};
                            var on=['live','movies','series'].filter(function(k){ return u[k]!==false; }).map(function(k){ return {live:'Live TV',movies:'Movies',series:'Series'}[k]; });
                            names.push((pl&&(pl.name||pl.mode)||'connection')+': '+(on.length?on.join(', '):'nothing')); } });
                        if(ch){ try{ Multi.rebuildForUse(); }catch(e){} done.push(names.join('; ')); } }
                    if(!done.length) return ack(cmd,false,'Nothing to change');
                    setToast('Support changed: '+done.join(', ')+'.');
                    return ack(cmd,true,done.join(', ')); }
                case 'message': { message(p.title||'Message from BYO support', p.text||''); return ack(cmd,true,'Shown on the TV'); }
                case 'refresh': {
                    if(p.id){   // Retry / Refresh one connection
                        note('Loading '+(p.name||'connection')+' again…','',null);
                        Multi.retry(p.id, function(r){ var ok=!!(r&&r.ok);
                            if(ok){ try{ var pl0=(Store.savedPlaylists||[]).filter(function(x){ return x.id===p.id; })[0]; if(pl0) window.__byoConnRecovered(pl0, r); }catch(_e){} }   // the original "Add connection" error becomes done too
                            ack(cmd, ok, ok?('Loaded'+(r.live!=null?': '+(r.live||0)+' channels, '+(r.movies||0)+' movies, '+(r.series||0)+' series':'')):((r&&r.err)||'Could not load this connection')); });
                        return; }
                    setToast('Support is refreshing your library…'); try{ Billing.sync(function(){}); }catch(e){}
                    var cur=null; try{ var c=Store.cfg||{}; (Store.savedPlaylists||[]).forEach(function(x){ if(c.mode&&c.mode!=='multi'&&Multi.keyOf(x)===Multi.keyOf(c)) cur=x; }); }catch(e){}
                    var fin=function(res, ok){ ack(cmd, !!ok, ok?('Reloaded: '+S.live.length+' channels, '+S.movies.length+' movies, '+S.series.length+' series'):'Nothing could be loaded'); };
                    if(Store.settings&&Store.settings.combineSources&&(Store.savedPlaylists||[]).length) Multi.reload({ quiet:true, done:fin });
                    else if(cur) Multi.reload({ quiet:true, only:cur, done:fin });
                    else ack(cmd,false,'No connection to refresh on this TV');
                    return; }
                case 'signout': {
                    Store.savedPlaylists=[]; if(Store.settings) Store.settings.combineSources=false; Store.save();
                    Store.cfg={}; Store.save(); clearLibrary();
                    try{ renderPlaylists(); }catch(e){}
                    setToast('Support signed this TV out of its connections.');
                    return ack(cmd,true,'All connections removed from this TV'); }
                case 'billing.refresh': { Billing.sync(function(err){ if(err) return ack(cmd,false,'Could not refresh: '+err);
                        var t=Billing.subActive()?'Subscription active':(Billing.inTrial()?'Trial: '+Billing.daysLeft()+' days left':'Trial ended'); setToast(t+'.'); ack(cmd,true,t); }); return; }
                case 'access.set': { var A=(p.access&&p.access.state)?p.access:null; var wasLocked=Billing.locked(); Billing.setAccess(A); unlockedNow();
                    if(!Billing.locked()&&(wasLocked||(A&&A.state==='active'))){
                        if(A&&A.state==='active') activated(A);
                        else message('Access restored', 'BYO support has restored BYO Player on this TV.\nHappy watching!', true, 'Continue watching'); }
                    var txt=!A?'Back to normal':(A.state==='active'?('Enabled until '+new Date(A.until).toLocaleDateString()):(A.state==='ended'?'Access ended':'Blocked'));
                    setToast(!A?'BYO support restored normal access.':(A.state==='active'?'BYO support enabled BYO Player on this TV.':(A.state==='ended'?'BYO support ended access on this TV.':'BYO support paused BYO Player on this TV.')));
                    try{ if($('view-home').classList.contains('active-view')) renderHome(); }catch(e){}
                    return ack(cmd,true,txt); }
                case 'trial.add': { var nd=parseInt(p.days,10)||0; if(!nd) return ack(cmd,false,'No days given');
                    // adding days also lifts an "access ended" (support clears it on the server too)
                    try{ var ax0=Billing.access(); if(nd>0&&ax0&&ax0.state==='ended') Billing.setAccess(null); }catch(e){}
                    Billing.addBonusDays(nd); unlockedNow();
                    var t2=Billing.subActive()?'Subscription active':(Billing.inTrial()?'Trial: '+Billing.daysLeft()+' days left':'Trial ended');
                    if(nd>0&&!Billing.locked()){ var dl=Billing.daysLeft();
                        message(nd+' free day'+(nd===1?'':'s')+' added', 'BYO support added '+nd+' day'+(nd===1?'':'s')+' to BYO Player on this TV. You now have '+dl+' day'+(dl===1?'':'s')+' left.\nHappy watching!', true, 'Continue watching'); }
                    else setToast((nd>0?'Support added '+nd+' free day'+(nd===1?'':'s'):'Support removed '+(-nd)+' day'+(nd===-1?'':'s'))+'. '+t2+'.');
                    return ack(cmd,true,t2); }
                case 'flags': { applyFlags((p&&p.flags)||{}); var offs=Object.keys(p.flags||{}).filter(function(k){ return p.flags[k]===false; });
                    return ack(cmd,true,offs.length?('Hidden: '+offs.join(', ')):'All sections on'); }
                default: return ack(cmd,false,'This TV does not support "'+cmd.kind+'" yet. Update the app.');
            } }catch(e){ ack(cmd,false,'Error: '+String(e&&e.message||e).slice(0,120)); } }

        // A message from support, shown on top until dismissed.
        // Blurred placeholder lines for a connection BYO support added: shows that details exist, never the details.
        window.__managedSub=function(pl){ var rows=pl.mode==='m3u'?[['Playlist','http://playlist.example.com/get.php?u=000000'],['Guide','http://guide.example.com/xmltv.xml']]
                :[['Server','http://server.example.com:8080'],['Username','username00'],['Password','password00']];
            return '<div class="mg-rows">'+rows.map(function(r){ return '<span class="mg-r"><i>'+r[0]+'</i><b aria-hidden="true">'+r[1]+'</b></span>'; }).join('')+'</div>'; };
        function message(title, text, done, okLabel){ if(!msgOpen()) msgBackTo=isOpen()?null:Nav.current; var m=$('support-msg'); if(!m){ m=document.createElement('div'); m.id='support-msg'; m.className='support-ov'; ($('stage')||document.body).appendChild(m); }
            m.innerHTML='<div class="sup-card sup-msg"><div class="sup-head"><span class="sup-ic'+(done?' done':'')+'">'+icon(done?'i-check':'i-bell')+'</span><div><div class="sup-title">'+esc(title)+'</div><div class="sup-sub">From BYO support</div></div></div>'+
                '<div class="sup-text">'+esc(text).replace(/\n/g,'<br>')+'</div><div class="sup-acts"><button class="s-btn primary" id="sup-msg-ok" data-focusable="true" tabindex="0">'+esc(okLabel||(done?'Start watching':'OK'))+'</button></div></div>';
            m._done=!!done; m.classList.remove('hidden'); document.body.classList.add('sup-on'); $('sup-msg-ok').addEventListener('click', closeMessage); setTimeout(function(){ Nav.setFocus($('sup-msg-ok')); },30); }
        // "Continue watching" / "Start watching" goes back to what they were watching: the remote help
        // screen closes too (help stays on in the background until support or the customer ends it).
        // "1 Month activated": the length is the headline, then until when, how, and the reference.
        function durLabel(a){ var plan=String(a.plan||'').toLowerCase(), M={ daily:'1 Day', weekly:'1 Week', monthly:'1 Month', quarterly:'3 Months', yearly:'1 Year', annual:'1 Year' };
            if(M[plan]) return M[plan];
            var d=Math.round((new Date(a.until)-new Date(a.at||Date.now()))/86400000); if(!(d>0)) d=1;
            if(d===1) return '1 Day'; if(d===7) return '1 Week'; if(d===14) return '2 Weeks'; if(d>=28&&d<=31) return '1 Month'; if(d>=89&&d<=92) return '3 Months'; if(d>=180&&d<=184) return '6 Months'; if(d>=364&&d<=366) return '1 Year'; return d+' Days'; }
        function activated(a){ if(!a||!a.until) return; if(!msgOpen()) msgBackTo=isOpen()?null:Nav.current;
            var m=$('support-msg'); if(!m){ m=document.createElement('div'); m.id='support-msg'; m.className='support-ov'; ($('stage')||document.body).appendChild(m); }
            var u=new Date(a.until), paid=!!a.paid;
            var when=u.toLocaleDateString(undefined,{ weekday:'short', day:'numeric', month:'short', year:'numeric' })+', '+u.toLocaleTimeString(undefined,{ hour:'numeric', minute:'2-digit' });
            var rows=['<div class="ac-row"><span>Active until</span><b>'+esc(when)+'</b></div>',
                '<div class="ac-row"><span>'+(paid?'Paid with':'From')+'</span><b>'+esc(paid?(a.by||'M-Pesa'):'BYO support')+'</b></div>'];
            if(paid&&a.ref) rows.push('<div class="ac-row"><span>Reference</span><b class="ac-ref">'+esc(a.ref)+'</b></div>');
            m.innerHTML='<div class="sup-card sup-msg sup-act"><div class="ac-ok">'+icon('i-check')+'</div>'+
                '<div class="ac-k">'+(paid?'Payment received':'BYO Player is on')+'</div>'+
                '<div class="ac-h">'+esc(durLabel(a))+' activated</div>'+
                '<div class="ac-rows">'+rows.join('')+'</div>'+
                '<div class="sup-acts"><button class="s-btn primary" id="sup-msg-ok" data-focusable="true" tabindex="0">Start watching</button></div></div>';
            m._done=true; m.classList.remove('hidden'); document.body.classList.add('sup-on'); $('sup-msg-ok').addEventListener('click', closeMessage); setTimeout(function(){ Nav.setFocus($('sup-msg-ok')); },30); }
        function closeMessage(){ var m=$('support-msg'), done=!!(m&&m._done); if(m) m.classList.add('hidden');
            if(done&&isOpen()){ var o=$('support-ov'); if(o) o.classList.add('hidden'); try{ renderCard(); }catch(e){} restore(backTo, $('btn-support')); syncWall(); return; }
            if(isOpen()) { restore(document.querySelector('#support-ov .sup-card')); } else restore(msgBackTo||backTo, $('btn-support')); syncWall(); }
        function msgOpen(){ var m=$('support-msg'); return !!(m&&!m.classList.contains('hidden')); }
        function scope(){ if(msgOpen()) return $('support-msg'); if(isOpen()) return $('support-ov'); return null; }
        function back(){ if(msgOpen()){ closeMessage(); return true; } if(isOpen()){ hide(); return true; } return false; }

        function boot(){ load(); bootFlags(); renderCard();
            if(sess&&sess.id&&(sess.status==='waiting'||sess.status==='connected')){ if(sess.status==='waiting'&&sess.exp&&sess.exp<Date.now()){ sess=null; save(); renderCard(); } else startPoll(); }
            else if(sess){ sess=null; save(); } }
        return { boot:boot, checkin:checkin, activated:activated, tvId:function(){ return String(devKey()||'').slice(-6).toUpperCase(); }, open:open, openQuiet:openQuiet, end:end, show:show, paint:paint, back:back, scope:scope, renderCard:renderCard, flagAllows:flagAllows, applyFlags:applyFlags, active:active, _run:run };
    })();
    // The remote's navigation (Nav) lives outside the app's scope; it needs Support to keep focus inside the
    // remote help screen and support's messages.
    try{ window.Support=Support; }catch(_e){}
    setTimeout(function(){ try{ Support.boot(); }catch(_e){} }, 2500);
