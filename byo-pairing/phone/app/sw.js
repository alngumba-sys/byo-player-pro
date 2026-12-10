// BYO Player service worker, written by make_web.py. Do not edit by hand.
var CACHE='byo-shell-3.37.126';
var SHELL=['./','index.html','hls.min.js','pwainstall.js','manifest.webmanifest','apple-touch-icon.png','icon-192.png','icon-512.png'];
self.addEventListener('install',function(e){
  e.waitUntil(caches.open(CACHE).then(function(c){ return c.addAll(SHELL); }).then(function(){ return self.skipWaiting(); }));
});
self.addEventListener('activate',function(e){
  e.waitUntil(caches.keys().then(function(keys){
    return Promise.all(keys.map(function(k){ return (k.indexOf('byo-shell-')===0&&k!==CACHE)?caches.delete(k):null; }));
  }).then(function(){ return self.clients.claim(); }));
});
// Is this one of the shell files, in this folder, on this site? Anything else is left alone.
function shellKey(req){
  if(req.method!=='GET') return null;
  var u; try{ u=new URL(req.url); }catch(_e){ return null; }
  if(u.origin!==self.location.origin) return null;
  var scope=self.registration.scope, path=u.origin+u.pathname;
  if(path.indexOf(scope)!==0) return null;
  var rest=path.slice(scope.length);
  if(rest===''||req.mode==='navigate') return 'index.html';
  return SHELL.indexOf(rest)>=0?rest:null;
}
self.addEventListener('fetch',function(e){
  var key=shellKey(e.request); if(!key) return;
  // Network first, so an online phone always gets the newest app. The saved copy is the fallback.
  e.respondWith(fetch(e.request).then(function(res){
    if(res&&res.ok){ var copy=res.clone(); caches.open(CACHE).then(function(c){ c.put(key,copy); }); }
    return res;
  }).catch(function(){
    return caches.open(CACHE).then(function(c){ return c.match(key); }).then(function(hit){ return hit||Response.error(); });
  }));
});
