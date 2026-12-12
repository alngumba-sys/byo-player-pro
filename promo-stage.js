/*PROMO-STAGE:BEGIN
 * One drawing of the promo L-frame. The app (phone, web, Samsung), the Android TV player and the
 * support console preview all call this same code, so they cannot drift apart. It is laid out
 * once at 1920 by 1080 with its own typefaces, then scaled as a whole to the screen it is on.
 * Edit promo-stage.js only, then run:  python3 sync_promo_stage.py
 * Written for old TV browsers on purpose: no arrow functions, no CSS variables, no flex gap, no grid.
 * The page it lands in must not be able to restyle it (the app's own stylesheet caps every width, for
 * one), so it is drawn inside a shadow root where the browser has one, and guards itself where not.
 */
(function(g){
'use strict';
var W=1920, H=1080, SW=499, BH=238, BW=W-SW, VH=H-BH;
var DEF={h:40,l:22,b:19,u:22,n:17,p:52,e:22,f:22,q:19};
var SANS="'BYO Stage Sans',Inter,system-ui,-apple-system,'Segoe UI',Roboto,'Helvetica Neue',Arial,sans-serif";
var DISP="'BYO Stage Display',"+SANS;
var FONT_CSS="/*@@FONTS@@*/";

function esc(s){ return String(s==null?'':s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;').replace(/'/g,'&#39;'); }
// the same, but a line break typed in the console breaks the line here too
function escL(s){ return esc(s).replace(/\r\n|\r|\n/g,'<br>'); }
function hex(v){ v=String(v==null?'':v); return /^#[0-9a-f]{6}$/i.test(v)?v:''; }
function lum(a){ return (0.2126*parseInt(a.substr(1,2),16)+0.7152*parseInt(a.substr(3,2),16)+0.0722*parseInt(a.substr(5,2),16))/255; }
function ink(a){ return lum(a)>0.55?'#1d1300':'#f5f5f3'; }
function num(v,lo,hi,d){ v=parseInt(v,10); return isNaN(v)?d:Math.max(lo,Math.min(hi,v)); }
function r2(n){ return Math.round(n*100)/100; }
function pick(v,list,d){ return list.indexOf(v)>=0?v:d; }
function link(v){ v=String(v==null?'':v).replace(/^\s+|\s+$/g,''); return v.length>=8?v:''; }
function isArr(a){ return Object.prototype.toString.call(a)==='[object Array]'; }

/* The QR travels as "size:rowbits|rowbits|...". The app works it out and hands it to the TV player;
   where the encoder is on the page (app, console) it is worked out here from the link. */
function qrOf(c){
    if(c.qr_m&&String(c.qr_m).indexOf(':')>0) return String(c.qr_m);
    try{ if(c.qr_url&&g.QRCode&&g.QRCode.make){ var q=g.QRCode.make(String(c.qr_url)), out=[], r, x, line;
        for(r=0;r<q.size;r++){ line=''; for(x=0;x<q.size;x++) line+=q.modules[r][x]?'1':'0'; out.push(line); }
        return q.size+':'+out.join('|'); } }catch(_e){}
    return ''; }
function qrSvg(m){
    var i=m.indexOf(':'); if(i<1) return '';
    var n=parseInt(m.substr(0,i),10), rows=m.substr(i+1).split('|'); if(!(n>=8)||rows.length<n) return '';
    var q=3, t=n+q*2, d='', r, x, run;
    for(r=0;r<n;r++){ for(x=0;x<n;x++){ if(rows[r].charAt(x)==='1'){ run=1; while(x+run<n&&rows[r].charAt(x+run)==='1') run++;
        d+='M'+(x+q)+' '+(r+q)+'h'+run+'v1h-'+run+'z'; x+=run-1; } } }
    return '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 '+t+' '+t+'" shape-rendering="crispEdges"><rect width="'+t+'" height="'+t+'" fill="#ffffff"/><path d="'+d+'" fill="#000000"/></svg>'; }

/* Tidy whatever was saved into one known shape. Blank colours mean "work it out from the style". */
function norm(c){ c=c||{}; var o={}, i;
    o.accent=hex(c.accent)||'#ffb020';
    o.style=pick(c.style,['amber','dark','light','outline'],'amber');
    o.k=(c.size==='s'?0.84:(c.size==='l'?1.18:1));
    o.secondary=hex(c.secondary); o.backdrop=hex(c.backdrop)||'#0a0c0e';
    var light=(o.style==='light'), amber=(o.style==='amber'), tc=hex(c.text_colour), th=c.text_theme;
    o.side=hex(c.side_colour)||(light?'#f5f5f3':(amber?o.accent:'#101215'));
    o.bot=o.secondary||(light?'#e7e7e4':(amber?'#1d1300':'#17191d'));
    // Each arm of the L is filled with its colour, or left unpainted so only its picture shows.
    o.sideFill=(c.side_fill==='picture')?'picture':'colour';
    o.botFill=(c.bottom_fill==='picture')?'picture':'colour';
    // what the words actually sit on, which is what an automatic text colour has to read
    o.sideUnder=(o.sideFill==='picture')?o.backdrop:o.side;
    o.botUnder=(o.botFill==='picture')?o.backdrop:o.bot;
    function tx(bg){ return tc||(th==='light'?'#f5f5f3':(th==='dark'?'#17191d':ink(bg))); }
    o.sideTx=tx(o.sideUnder); o.botTx=tx(o.botUnder);
    o.dot=(amber&&!o.secondary)?ink(o.accent):o.accent;
    o.headline=String(c.headline||''); o.line=String(c.line||''); o.label=String(c.label||'');
    o.phone=String(c.phone||''); o.email=String(c.email||''); o.foot=String(c.footer_note||'');
    o.logo=link(c.logo_url); o.simg=link(c.side_image); o.bimg=link(c.bottom_image);
    // the picture an arm is filled with, cropped or fitted to the arm; the cut-out above is separate
    o.sfill=link(c.side_fill_image); o.bfill=link(c.bottom_fill_image);
    o.fit=(c.image_fit==='contain')?'contain':'cover';
    o.focal={top:'50% 0%',bottom:'50% 100%',left:'0% 50%',right:'100% 50%'}[c.art_pos]||'50% 50%';
    o.hi=[]; if(isArr(c.highlights)){ for(i=0;i<c.highlights.length&&o.hi.length<4;i++){ var t=String(c.highlights[i]==null?'':c.highlights[i]).replace(/^\s+|\s+$/g,''); if(t) o.hi.push(t); } }
    o.layout=pick(c.content_layout,['two_col','headline'],'bullets');
    o.badge=String(c.badge_text||'').slice(0,24); o.bstyle=pick(c.badge_style,['pill','ribbon','bordered'],'none');
    o.only=(c.image_mode==='only');
    o.br={light:0.82,medium:0.62,heavy:0.45}[c.art_scrim]||1;
    o.z1=num(c.art_zoom,40,600,100); o.ax1=num(c.art_x,-150,150,0); o.ay1=num(c.art_y,-150,150,0);
    o.z2=num(c.art_zoom2,40,600,100); o.ax2=num(c.art_x2,-150,150,0); o.ay2=num(c.art_y2,-150,150,0);
    o.tx1=num(c.text_x,-150,150,0); o.ty1=num(c.text_y,-150,150,0);
    o.tx2=num(c.text_x2,-150,150,0); o.ty2=num(c.text_y2,-150,150,0);
    /* "v:2,0;h:12,-4;l:0,8" says where each piece of writing sits. With the v:2 mark the numbers are a share
       of the panel the piece lives in, which is what the console saves from now on. Without it they are a
       share of the piece's own size: that is how the console drew them up to 3.37.146, and designs saved
       there must keep looking the way they were arranged. */
    o.tp={}; var a=String(c.text_pos||'').split(';'), m;
    for(i=0;i<a.length;i++){ m=/^([a-z]+):(-?\d+),(-?\d+)$/i.exec(a[i].replace(/\s/g,'')); if(m) o.tp[m[1]]=[+m[2],+m[3]]; }
    o.tpv=(o.tp.v&&o.tp.v[0]===2)?2:1;
    // "h:44;p:60" sets a line's size in TV points
    o.ts={}; a=String(c.text_sizes||'').split(';');
    for(i=0;i<a.length;i++){ m=/^([a-z]+):(\d+)$/i.exec(a[i].replace(/\s/g,'')); if(m&&+m[2]>=8&&+m[2]<=120) o.ts[m[1]]=+m[2]; }
    // "h:#ffffff;p:#ffb020" gives a line a colour of its own; without one it follows the words tone
    o.tcol={}; a=String(c.text_colours||'').split(';');
    for(i=0;i<a.length;i++){ m=/^([a-z]+):(#[0-9a-f]{6})$/i.exec(a[i].replace(/\s/g,'')); if(m) o.tcol[m[1]]=m[2].toLowerCase(); }
    var qon=(c.qr_enabled===true||c.qr_enabled===1||c.qr_enabled==='1'||c.qr_enabled==='true');
    o.qr=qon?qrOf(c):''; o.qlabel=String(c.qr_label||'Scan to download');
    return o; }

/* Every size below is in TV pixels on the 1920 by 1080 stage. k is Small / Medium / Large. */
function css(k){
    function P(n){ return r2(n*k)+'px'; }
    var s='.pstage';
    return [
    s+'{all:initial;display:block;box-sizing:border-box;position:absolute;left:0;top:0;width:'+W+'px;height:'+H+'px;min-width:'+W+'px;min-height:'+H+'px;max-width:none !important;max-height:none !important;margin:0;padding:0;border:0;overflow:hidden;-webkit-transform-origin:0 0;transform-origin:0 0;'+
        'font-family:'+SANS+';font-size:22px;font-weight:500;font-style:normal;font-variant:normal;line-height:1.25;letter-spacing:0;word-spacing:0;text-align:left;text-indent:0;text-transform:none;text-shadow:none;white-space:normal;direction:ltr;color:#f5f5f3;'+
        '-webkit-text-size-adjust:100%;text-size-adjust:100%;-webkit-font-smoothing:antialiased;text-rendering:optimizeLegibility;visibility:inherit;cursor:default;pointer-events:none;background:transparent}',
    s+' div,'+s+' span,'+s+' img{box-sizing:border-box;margin:0;padding:0;border:0;vertical-align:baseline;max-width:none !important;max-height:none !important;min-width:0;min-height:0;float:none}',
    s+' .ps-video{position:absolute;left:'+SW+'px;top:0;width:'+BW+'px;height:'+VH+'px;background:#000;color:#55606c;font-size:30px;display:-webkit-flex;display:flex;-webkit-align-items:center;align-items:center;-webkit-justify-content:center;justify-content:center}',
    s+' .ps-side{position:absolute;left:0;top:0;width:'+SW+'px;height:'+H+'px}',
    s+' .ps-bot{position:absolute;left:'+SW+'px;top:'+VH+'px;width:'+BW+'px;height:'+BH+'px}',
    s+' .ps-tx{position:absolute;z-index:6;display:-webkit-flex;display:flex}',
    s+' .ps-tx1{left:0;top:0;width:'+SW+'px;height:'+H+'px;-webkit-flex-direction:column;flex-direction:column;-webkit-align-items:stretch;align-items:stretch;padding:'+P(96)+' '+P(40)+' '+P(40)+'}',
    s+' .ps-tx1>*{-webkit-flex:0 0 auto;flex:0 0 auto;margin-top:'+P(12)+'}',
    s+' .ps-tx1>*:first-child{margin-top:0}',
    s+' .ps-tx2{left:'+SW+'px;top:'+VH+'px;width:'+BW+'px;height:'+BH+'px;-webkit-flex-direction:row;flex-direction:row;-webkit-align-items:center;align-items:center;-webkit-justify-content:space-between;justify-content:space-between;padding:0 '+P(48)+'}',
    s+' .ps-tx2>*{-webkit-flex:0 1 auto;flex:0 1 auto;min-width:0}',
    s+' .ps-tx2>*+*{margin-left:'+P(36)+'}',
    s+' .ps-logo{display:block;-webkit-align-self:flex-start;align-self:flex-start;width:auto;height:auto;max-width:'+P(180)+' !important;max-height:'+P(64)+' !important;object-fit:contain}',
    s+' .ps-bw{display:-webkit-flex;display:flex}',
    s+' .ps-badge{display:inline-block;font-family:'+DISP+';font-weight:700;letter-spacing:.16em;text-transform:uppercase;line-height:1.2;white-space:nowrap;padding:'+P(7)+' '+P(17)+';margin-bottom:'+P(14)+'}',
    s+' .ps-b-pill{border-radius:999px}',
    s+' .ps-b-ribbon{border-radius:0 7px 7px 0;margin-left:'+P(-40)+';padding-left:'+P(40)+'}',
    s+' .ps-b-bordered{border-radius:6px}',
    s+' .ps-h{font-family:'+DISP+';font-weight:700;line-height:1.1;letter-spacing:-.02em;display:-webkit-box;-webkit-line-clamp:4;-webkit-box-orient:vertical;overflow:hidden;word-wrap:break-word;overflow-wrap:break-word}',
    s+' .ps-l{font-weight:500;line-height:1.35;display:-webkit-box;-webkit-line-clamp:4;-webkit-box-orient:vertical;overflow:hidden;word-wrap:break-word;overflow-wrap:break-word}',
    s+' .ps-tx1>.ps-hi{display:-webkit-flex;display:flex;-webkit-flex-direction:column;flex-direction:column;margin-top:'+P(16)+'}',
    s+' .ps-hr{display:-webkit-flex;display:flex;-webkit-align-items:center;align-items:center;font-weight:600;line-height:1.25}',
    s+' .ps-hr+.ps-hr{margin-top:'+P(12)+'}',
    s+' .ps-dot{display:block;-webkit-flex:0 0 '+P(10)+';flex:0 0 '+P(10)+';width:'+P(10)+';height:'+P(10)+';border-radius:50%;margin-right:'+P(12)+'}',
    s+' .ps-ht{display:block;-webkit-flex:1 1 auto;flex:1 1 auto;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}',
    s+' .ps-tx1>.ps-two{-webkit-flex-direction:row;flex-direction:row;-webkit-flex-wrap:wrap;flex-wrap:wrap}',
    s+' .ps-two .ps-hr{width:'+r2((SW-80*k-16*k)/2)+'px;margin:0 '+P(16)+' '+P(10)+' 0}',
    s+' .ps-two .ps-hr:nth-child(2n){margin-right:0}',
    s+' .ps-tx1>.ps-qr{margin-top:auto;padding-top:'+P(12)+';display:-webkit-flex;display:flex;-webkit-flex-direction:column;flex-direction:column;-webkit-align-items:flex-start;align-items:flex-start}',
    s+' .ps-qrbox{display:block;background:#fff;border-radius:'+P(14)+';padding:'+P(12)+';line-height:0}',
    s+' .ps-qrbox svg{display:block;width:'+P(168)+';height:'+P(168)+'}',
    s+' .ps-ql{display:block;font-weight:700;line-height:1.25;margin-top:'+P(10)+'}',
    s+' .ps-lab{display:block;font-weight:700;letter-spacing:.16em;text-transform:uppercase;line-height:1.25;white-space:nowrap}',
    s+' .ps-num{display:block;font-family:'+DISP+';font-weight:700;letter-spacing:-.02em;line-height:1.05;white-space:nowrap}',
    s+' .ps-rt{text-align:right;font-weight:600;line-height:1.4;overflow:hidden;word-wrap:break-word;overflow-wrap:break-word}',
    /* the picture an arm is filled with: clipped to the arm, under everything else in it */
    s+' .ps-fill{position:absolute;z-index:2;overflow:hidden;background-repeat:no-repeat}',
    s+' .ps-filla{left:0;top:0;width:'+SW+'px;height:'+H+'px}',
    s+' .ps-fillb{left:'+SW+'px;top:'+VH+'px;width:'+BW+'px;height:'+BH+'px}',
    /* the cut-out sits above the arm's fill and may run past the arm's edge, with the words and QR above it */
    s+' .ps-artwrap{position:absolute;z-index:5}',
    s+' .ps-arta{left:0;top:0;width:'+SW+'px;height:'+H+'px}',
    s+' .ps-artb{left:'+SW+'px;top:'+VH+'px;width:'+BW+'px;height:'+BH+'px}',
    s+' .ps-art{position:absolute;display:block;width:auto;height:auto;max-width:100% !important;max-height:100% !important;-webkit-transform-origin:center center;transform-origin:center center;-webkit-user-select:none;user-select:none;-webkit-user-drag:none}',
    /* only the support console turns these on: drag a picture, or drag one piece of writing */
    '.pstage.ps-edit-pictures .ps-art{pointer-events:auto;cursor:grab}',
    '.pstage.ps-edit-pictures .ps-art:active{cursor:grabbing}',
    '.pstage.ps-edit-words [data-p]{pointer-events:auto;cursor:grab}',
    '.pstage.ps-edit-words [data-p]:hover{outline:8px dashed rgba(34,230,255,.85);outline-offset:8px}'
    ].join('\n'); }

// how far left a piece may be nudged before it would leave the screen: its panel's side padding, less a hair
function edge(o,pan){ return r2(Math.max(0,(pan===2?48:40)*o.k-8)); }
function build(o,opts){
    var k=o.k, A=o.accent, i;
    function pt(key){ var v=o.ts[key]; return Math.max(8,Math.round((v!=null?v:DEF[key])*k)); }
    // nothing is written unless that line was given a colour, so the words tone still decides the rest
    function cs(key){ return o.tcol[key]?('color:'+o.tcol[key]+';'):''; }
    function mv(x,y,w,h){ if(!x&&!y) return ''; var t='translate('+r2(x*w/100)+'px,'+r2(y*h/100)+'px)'; return '-webkit-transform:'+t+';transform:'+t+';'; }
    // An old-style nudge is a share of the piece itself. It may not push the piece off the left edge of the screen
    // (browsers too old to work that limit out simply skip it).
    function own(x,y,pan){ if(!x&&!y) return ''; var t='translate('+x+'%,'+y+'%)', st='-webkit-transform:'+t+';transform:'+t+';';
        if(x<0) st+='transform:translate(max(-'+edge(o,pan)+'px,'+x+'%),'+y+'%);';
        return st; }
    // where one piece of writing sits
    function at(key,pan,extra){ var v=o.tp[key], st=(extra||'');
        if(v) st+=(o.tpv===2)?mv(v[0],v[1],pan===2?BW:SW,pan===2?BH:H):own(v[0],v[1],pan);
        return ' data-p="'+key+'"'+(st?' style="'+st+'"':''); }
    function pic(u,z,ax,ay,kk,cls){ if(!u) return '';
        var t='translate(-50%,-50%) scale('+(z/100)+')';
        return '<div class="ps-artwrap '+cls+'"><img class="ps-art" data-k="'+kk+'" alt="" draggable="false" src="'+esc(u)+'" onerror="this.style.display=\'none\'" style="left:calc(50% + '+ax+'%);top:calc(50% + '+ay+'%);-webkit-transform:'+t+';transform:'+t+
            (o.br<1?';-webkit-filter:brightness('+o.br+');filter:brightness('+o.br+')':'')+'"></div>'; }
    var side='';
    if(!(o.only&&o.simg)){
        if(o.logo) side+='<img class="ps-logo" alt=""'+at('g',1)+' src="'+esc(o.logo)+'" onerror="this.style.display=\'none\'">';
        if(o.badge&&o.bstyle!=='none'){
            // on a panel already in the accent colour the badge would vanish, so it flips to the ink colour
            var same=(o.sideUnder.toLowerCase()===A.toLowerCase()), M=same?ink(A):A;
            var bs=(o.bstyle==='bordered')?('color:'+M+';border:2px solid '+M+';background:transparent'):('background:'+M+';color:'+(same?A:ink(A)));
            side+='<div class="ps-bw"'+at('b',1)+'><span class="ps-badge ps-b-'+o.bstyle+'" style="'+bs+';font-size:'+pt('b')+'px;'+cs('b')+'">'+esc(o.badge)+'</span></div>'; }
        side+='<div class="ps-h"'+at('h',1,'font-size:'+pt('h')+'px;'+cs('h'))+'>'+escL(o.headline)+'</div>';
        if(o.line) side+='<div class="ps-l"'+at('l',1,'font-size:'+pt('l')+'px;'+cs('l'))+'>'+escL(o.line)+'</div>';
        if(o.layout!=='headline'&&o.hi.length){
            side+='<div class="ps-hi'+(o.layout==='two_col'?' ps-two':'')+'"'+at('u',1)+'>';
            for(i=0;i<o.hi.length;i++) side+='<div class="ps-hr" style="font-size:'+pt('u')+'px;'+cs('u')+'"><span class="ps-dot" style="background:'+o.dot+'"></span><span class="ps-ht">'+esc(o.hi[i])+'</span></div>';
            side+='</div>'; }
    }
    if(o.qr){ var sv=qrSvg(o.qr); if(sv) side+='<div class="ps-qr"'+at('q',1)+'><div class="ps-qrbox">'+sv+'</div>'+(o.qlabel?'<span class="ps-ql" style="font-size:'+pt('q')+'px;'+cs('q')+'">'+esc(o.qlabel)+'</span>':'')+'</div>'; }
    var bot='';
    if(!(o.only&&o.bimg)){
        bot+='<div class="ps-ph"'+at('p',2)+'>'+(o.label?'<span class="ps-lab" style="color:'+(o.tcol.n||A)+';font-size:'+pt('n')+'px">'+esc(o.label)+'</span>':'')+
            '<span class="ps-num" style="color:'+(o.tcol.p||A)+';font-size:'+pt('p')+'px">'+escL(o.phone)+'</span></div>';
        bot+='<div class="ps-rt"'+at('e',2,'font-size:'+pt('e')+'px;'+cs('e'))+'>'+escL(o.email)+(o.foot?'<br><span class="ps-fn" style="font-size:'+pt('f')+'px;'+cs('f')+'">'+escL(o.foot)+'</span>':'')+'</div>';
    }
    // what fills an arm when it is set to a picture rather than a colour
    function fill(u,cls){ if(!u) return '';
        return '<div class="ps-fill '+cls+'" style="background-image:url('+esc(u).replace(/[()]/g,'')+');background-size:'+o.fit+';background-position:'+o.focal+
            (o.br<1?';-webkit-filter:brightness('+o.br+');filter:brightness('+o.br+')':'')+'"></div>'; }
    // panel colour or fill picture, then the cut-out, then the words and QR on top of both
    return ((opts&&opts.preview)?'<div class="ps-video">picture</div>':'')+
        (o.sideFill==='colour'?'<div class="ps-side" style="background:'+o.side+'"></div>':fill(o.sfill,'ps-filla'))+
        (o.botFill==='colour'?'<div class="ps-bot" style="background:'+o.bot+'"></div>':fill(o.bfill,'ps-fillb'))+
        pic(o.simg,o.z1,o.ax1,o.ay1,'1','ps-arta')+
        pic(o.bimg,o.z2,o.ax2,o.ay2,'2','ps-artb')+
        '<div class="ps-tx ps-tx1" style="color:'+o.sideTx+';'+mv(o.tx1,o.ty1,SW,H)+'">'+side+'</div>'+
        '<div class="ps-tx ps-tx2" style="color:'+o.botTx+';'+mv(o.tx2,o.ty2,BW,BH)+'">'+bot+'</div>'; }

/* The typefaces ride inside this file, so every device draws the same letters and breaks lines in the same place. */
function warm(doc){ doc=doc||g.document; try{ if(!doc||doc.getElementById('ps-fonts')) return;
        var s=doc.createElement('style'); s.id='ps-fonts'; s.appendChild(doc.createTextNode(FONT_CSS)); (doc.head||doc.documentElement).appendChild(s);
        if(doc.fonts&&doc.fonts.load){ var f=["700 20px 'BYO Stage Display'","500 20px 'BYO Stage Sans'","600 20px 'BYO Stage Sans'","700 20px 'BYO Stage Sans'"], i;
            for(i=0;i<f.length;i++){ try{ doc.fonts.load(f[i]); }catch(_f){} } }
    }catch(_e){} }

/* Where the stage and the video window land inside a box of w by h: the stage keeps its shape and is centred. */
function box(w,h){ var s=Math.min(w/W,h/H); if(!(s>0)) s=0.0001;
    var x=Math.round((w-W*s)/2), y=Math.round((h-H*s)/2);
    var l=Math.floor(x+SW*s), t=y, r=Math.ceil(x+W*s), b=Math.ceil(y+VH*s);
    return { s:s, x:x, y:y, w:W*s, h:H*s, video:{ x:l, y:t, w:Math.max(1,r-l), h:Math.max(1,b-t) } }; }
function fit(host,w,h){ var st=host&&host.__pstage; w=w||(host?host.clientWidth:0); h=h||(host?host.clientHeight:0);
    var b=box(w,h); if(st){ var t='translate('+b.x+'px,'+b.y+'px) scale('+b.s+')'; st.style.webkitTransform=t; st.style.transform=t; }
    return b; }
/* Draw the stage into host. opts.preview adds the grey "picture" box; opts.w / opts.h give the box size when the
   host has none yet; opts.edit ('pictures' or 'words') lets the support console drag things. */
function mount(host,cfg,opts){ opts=opts||{}; var doc=host.ownerDocument||g.document; warm(doc);
    var o=norm(cfg), wrap=host.__pswrap, st=host.__pstage, sty=host.__psstyle, root;
    if(!wrap||wrap.parentNode!==host||!st||!sty){
        wrap=doc.createElement('div'); wrap.className='pstage-wrap'; wrap.setAttribute('aria-hidden','true');
        wrap.style.cssText='display:block;position:absolute;left:0;top:0;width:100%;height:100%;margin:0;padding:0;border:0;overflow:hidden;pointer-events:none;background:transparent';
        host.appendChild(wrap); root=wrap;
        try{ if(!opts.noShadow&&wrap.attachShadow) root=wrap.attachShadow({mode:'open'}); }catch(_e){ root=wrap; }
        sty=doc.createElement('style'); st=doc.createElement('div'); root.appendChild(sty); root.appendChild(st);
        host.__pswrap=wrap; host.__pstage=st; host.__psstyle=sty; }
    while(sty.firstChild) sty.removeChild(sty.firstChild); sty.appendChild(doc.createTextNode(css(o.k)));
    st.className='pstage'+(opts.edit?(' ps-edit-'+opts.edit):'');
    st.innerHTML=build(o,opts);
    host.__pscfg=o;
    var b=fit(host,opts.w,opts.h); b.cfg=o; b.el=st; return b; }
/* Run cb once the stage's own typefaces are in, so anything measured is measured in the right letters. */
function ready(doc,cb){ doc=doc||g.document; warm(doc); var done=false;
    function go(){ if(done) return; done=true; try{ cb(); }catch(_e){} }
    try{ if(doc.fonts&&doc.fonts.load&&typeof Promise!=='undefined'){
            Promise.all([doc.fonts.load("700 20px 'BYO Stage Display'"),doc.fonts.load("500 20px 'BYO Stage Sans'"),doc.fonts.load("600 20px 'BYO Stage Sans'"),doc.fonts.load("700 20px 'BYO Stage Sans'")]).then(go,go);
            setTimeout(go,2500); return; } }catch(_e){}
    setTimeout(go,400); }
/* The same places written the new way (a share of the panel), read off the stage as it is drawn in host right now.
   Returns the text to save, or null when there is no stage to read. Pieces not on screen are left out. */
function toPanel(host){ var st=host&&host.__pstage, o=host&&host.__pscfg; if(!st||!o) return null;
    var out=['v:2,0'], els=st.querySelectorAll('[data-p]'), i, el, k, v, bot, x, y;
    for(i=0;i<els.length;i++){ el=els[i]; k=el.getAttribute('data-p'); v=o.tp[k]; if(!v||k==='v') continue;
        bot=!!(el.parentNode&&/(^|\s)ps-tx2(\s|$)/.test(el.parentNode.className||''));
        if(o.tpv===2){ x=v[0]; y=v[1]; }
        else { x=v[0]*el.offsetWidth/100; if(x<0) x=Math.max(-edge(o,bot?2:1),x); x=x/(bot?BW:SW)*100; y=(v[1]*el.offsetHeight/100)/(bot?BH:H)*100; }
        x=Math.max(-150,Math.min(150,Math.round(x))); y=Math.max(-150,Math.min(150,Math.round(y)));
        if(x||y) out.push(k+':'+x+','+y); }
    return out.join(';'); }

g.PromoStage={ W:W, H:H, SIDE_W:SW, BOTTOM_H:BH, BOTTOM_W:BW, VIDEO_H:VH, DEF:DEF, norm:norm, mount:mount, fit:fit, box:box, warm:warm, ready:ready, toPanel:toPanel };
})(typeof window!=='undefined'?window:this);
/*PROMO-STAGE:END*/
