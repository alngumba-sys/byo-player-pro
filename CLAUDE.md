# BYO Player Pro: working rules

## When I say "deploy"
Run these steps in order, in this folder:
1. git pull
2. git status, and check no secret files are included (see below)
3. git add -A
4. git commit -m "<short plain description of what changed>"
5. git push
Then tell me what was pushed. Pushing to main redeploys the web version automatically.

## When I say "build" for the TV
Build and sign the APK, then run the deploy steps above straight away, without waiting for me to say "deploy". Always, for TV builds.

## Never commit
- Any keystore file (*.keystore, *.jks)
- Provider logins, passwords or API keys
This repo is PUBLIC. If git status shows any such file, stop and tell me instead of pushing.

## Other rules
- Never use em dashes in anything written for me.
- The Android app file is always named tv3247.apk. New signed APKs are built in my cloud Claude session, not on this Mac.

## Promo L-frame: one drawing
- The L-frame is drawn by `promo-stage.js` everywhere: the support console preview, the web, phone and Samsung app, and the Android TV player (a see-through WebView over the video that loads `assets/promo-stage.html`). Never restyle it in one place only, and never hand-edit a copy.
- Edit `promo-stage.js`, then run `python3 sync_promo_stage.py` (`--check` confirms every copy is in step). The copies sit between `/*PROMO-STAGE:BEGIN` and `/*PROMO-STAGE:END*/`. The typefaces it carries are in `promo-fonts/`.
- Word positions (`text_pos`): with the `v:2` mark each number is a share of the panel the piece lives in. Without the mark it is a share of the piece's own size, which is how designs were saved before 3.37.150.
- `build.py` still must not be run (it strips the provider logos). Patch the four HTML copies directly, as before.
