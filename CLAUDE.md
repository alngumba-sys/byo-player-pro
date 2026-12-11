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
Build and sign the APK here in the Cursor Cloud Agent, then run the deploy steps above straight away, without waiting for me to say "deploy". Always, for TV builds.

How to build:
1. Ensure Android SDK is present: `bash scripts/install-android-sdk.sh`
2. Ensure Cloud Agent secrets are set (names below).
3. Run: `bash scripts/build-tv-apk.sh`
4. That writes `tv3247.apk` and `byo-pairing/phone/tv3247.apk`, and bumps `byo-pairing/phone/version.json` to match.
5. Then run the deploy steps (commit + push). Pushing to main redeploys Netlify so TVs can update.

Required Cloud Agent secrets (never commit these):
- `ANDROID_KEYSTORE_BASE64` — base64 of the release `.jks` / `.keystore` (same one used for prior TV APKs)
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

Optional: `ANDROID_KEYSTORE_FILE` absolute path instead of base64.
Encode on a machine that has the keystore: `base64 -w0 your-release.jks` (macOS: `base64 -i your-release.jks | tr -d '\n'`).

## Never commit
- Any keystore file (*.keystore, *.jks)
- Provider logins, passwords or API keys
This repo is PUBLIC. If git status shows any such file, stop and tell me instead of pushing.

## Other rules
- Never use em dashes in anything written for me.
- The Android app file is always named tv3247.apk. New signed APKs are built in this Cursor Cloud Agent environment.
