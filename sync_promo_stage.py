#!/usr/bin/env python3
"""Puts the one promo L-frame drawing (promo-stage.js) into every place that uses it.

The app, the Android TV player and the support console all draw the L-frame with the same code.
Edit promo-stage.js, then run this. It never touches anything outside its own marked blocks.

    python3 sync_promo_stage.py          write the copies
    python3 sync_promo_stage.py --check  only say whether every copy is in step (exit 1 if not)
"""
import base64, hashlib, os, sys

ROOT = os.path.dirname(os.path.abspath(__file__))
FONTS = [("BYO Stage Display", 700, "space-grotesk-latin-700-normal.woff2"),
         ("BYO Stage Sans", 500, "inter-latin-500-normal.woff2"),
         ("BYO Stage Sans", 600, "inter-latin-600-normal.woff2"),
         ("BYO Stage Sans", 700, "inter-latin-700-normal.woff2")]
APP = ["byo-player-pro.html", "byo-android-tv/app/src/main/assets/index.html",
       "byo-pairing/phone/app/index.html", "ByoPlayer/index.html"]
CONSOLE = "byo-pairing/phone/support/index.html"
TV_PAGE = "byo-android-tv/app/src/main/assets/promo-stage.html"
BEGIN, END = "/*PROMO-STAGE:BEGIN", "/*PROMO-STAGE:END*/"
QBEGIN, QEND = "/*QR-LIB:BEGIN (copied from the app by sync_promo_stage.py)*/", "/*QR-LIB:END*/"
APP_ANCHOR = "<script>\n/* ============ Samsung TV remote key registration"
CONSOLE_ANCHOR = "<script>\n(function(){\n  'use strict';\n  var DEF_URL="


def rd(p):
    with open(os.path.join(ROOT, p), encoding="utf-8") as f:
        return f.read()


def module():
    src = rd("promo-stage.js").strip()
    assert src.startswith(BEGIN) and src.endswith(END) and src.count("/*@@FONTS@@*/") == 1
    css = ""
    for fam, wt, fn in FONTS:
        with open(os.path.join(ROOT, "promo-fonts", fn), "rb") as f:
            b64 = base64.b64encode(f.read()).decode("ascii")
        css += ("@font-face{font-family:'%s';font-style:normal;font-weight:%d;font-display:block;"
                "src:url(data:font/woff2;base64,%s) format('woff2')}" % (fam, wt, b64))
    assert '"' not in css and "\\" not in css and "\n" not in css
    out = src.replace("/*@@FONTS@@*/", css)
    assert "</script" not in out.lower()
    return out


def qr_lib():
    s = rd("byo-player-pro.html")
    a = s.index("\nvar qrcode=function(){") + 1
    b = s.index("\n", a)
    line = s[a:b]
    assert line.endswith("};") and "QRCode={make:" in line and "</script" not in line.lower()
    return QBEGIN + "\n/* qrcode-generator (MIT, Kazuhiko Arase) */\n" + line + "\n" + QEND


def put(s, begin, end, block, anchor):
    """Replace the marked block, or put it in a script tag of its own before the anchor the first time."""
    if s.count(begin) == 0:
        assert s.count(anchor) == 1, "anchor not found once"
        return s.replace(anchor, "<script>\n" + block + "\n</script>\n" + anchor)
    assert s.count(begin) == 1 and s.count(end) == 1, "markers must appear exactly once"
    a = s.index(begin)
    b = s.index(end, a) + len(end)
    return s[:a] + block + s[b:]


def tv_page(mod):
    return ("<!doctype html>\n<html><head><meta charset=\"utf-8\">\n"
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,user-scalable=no\">\n"
            "<!-- The promo L-frame as the Android TV player shows it. Written by sync_promo_stage.py: do not edit. -->\n"
            "<style>html,body{margin:0;padding:0;width:100%;height:100%;overflow:hidden;background:transparent}"
            "#host{position:absolute;left:0;top:0;right:0;bottom:0;overflow:hidden;background:transparent}</style>\n"
            "</head><body><div id=\"host\"></div>\n<script>\n" + mod + "\n</script>\n<script>\n"
            "var PromoStageHost=(function(){ var cfg=null, host=document.getElementById('host');\n"
            "  function size(){ return [window.innerWidth||document.documentElement.clientWidth||0, window.innerHeight||document.documentElement.clientHeight||0]; }\n"
            "  function draw(){ if(!cfg) return 'none'; var z=size(); if(!(z[0]>0&&z[1]>0)) return 'wait'; PromoStage.mount(host,cfg,{ w:z[0], h:z[1] }); return 'ok'; }\n"
            "  window.addEventListener('resize',function(){ try{ draw(); }catch(_e){} });\n"
            "  PromoStage.warm(document);\n"
            "  return { set:function(c){ cfg=c; try{ var r=draw(); return r==='wait'?'ok-later':r; }catch(e){ return 'err:'+e; } },\n"
            "           redraw:function(){ try{ return draw(); }catch(e){ return 'err:'+e; } } };\n"
            "})();\n</script>\n</body></html>\n")


def main():
    check = "--check" in sys.argv
    mod, qr = module(), qr_lib()
    want = {}
    for p in APP:
        want[p] = put(rd(p), BEGIN, END, mod, APP_ANCHOR)
    c = rd(CONSOLE)
    c = put(c, QBEGIN, QEND, qr, CONSOLE_ANCHOR)
    c = put(c, BEGIN, END, mod, CONSOLE_ANCHOR)
    want[CONSOLE] = c
    want[TV_PAGE] = tv_page(mod)
    stale = []
    for p, text in want.items():
        full = os.path.join(ROOT, p)
        old = rd(p) if os.path.exists(full) else None
        if old != text:
            stale.append(p)
            if not check:
                with open(full, "w", encoding="utf-8", newline="") as f:
                    f.write(text)
    print("drawing %s  (%d bytes with typefaces)" % (hashlib.sha256(mod.encode()).hexdigest()[:12], len(mod)))
    for p in want:
        print(("  out of step  " if (check and p in stale) else ("  updated      " if p in stale else "  in step      ")) + p)
    if check and stale:
        sys.exit(1)


if __name__ == "__main__":
    main()
