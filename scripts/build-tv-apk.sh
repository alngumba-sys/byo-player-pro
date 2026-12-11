#!/usr/bin/env bash
# Build and sign tv3247.apk for BYO Player Pro Android TV.
# Requires Cloud Agent secrets (see CLAUDE.md):
#   ANDROID_KEYSTORE_BASE64 or ANDROID_KEYSTORE_FILE
#   ANDROID_KEYSTORE_PASSWORD
#   ANDROID_KEY_ALIAS
#   ANDROID_KEY_PASSWORD
set -euo pipefail

repo_root="$(cd "$(dirname "$0")/.." && pwd)"
android_dir="$repo_root/byo-android-tv"
out_root="$repo_root/tv3247.apk"
out_phone="$repo_root/byo-pairing/phone/tv3247.apk"
version_json="$repo_root/byo-pairing/phone/version.json"
keystore_tmp=""

cleanup() {
  if [[ -n "${keystore_tmp}" && -f "${keystore_tmp}" ]]; then
    rm -f "${keystore_tmp}"
  fi
}
trap cleanup EXIT

export ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/build-tools/34.0.0:${PATH:-}"

if [[ ! -x "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" ]]; then
  echo "Android SDK missing. Run: bash scripts/install-android-sdk.sh" >&2
  exit 1
fi

echo "sdk.dir=$ANDROID_HOME" > "$android_dir/local.properties"

missing=()
[[ -z "${ANDROID_KEYSTORE_PASSWORD:-}" ]] && missing+=("ANDROID_KEYSTORE_PASSWORD")
[[ -z "${ANDROID_KEY_ALIAS:-}" ]] && missing+=("ANDROID_KEY_ALIAS")
[[ -z "${ANDROID_KEY_PASSWORD:-}" ]] && missing+=("ANDROID_KEY_PASSWORD")
if [[ -z "${ANDROID_KEYSTORE_FILE:-}" && -z "${ANDROID_KEYSTORE_BASE64:-}" ]]; then
  missing+=("ANDROID_KEYSTORE_BASE64 or ANDROID_KEYSTORE_FILE")
fi
if ((${#missing[@]})); then
  echo "Missing signing secrets: ${missing[*]}" >&2
  echo "Add them under Cloud Agent Secrets for this environment, then re-run." >&2
  exit 1
fi

if [[ -n "${ANDROID_KEYSTORE_BASE64:-}" ]]; then
  keystore_tmp="$(mktemp /tmp/byo-release-XXXXXX.jks)"
  printf '%s' "$ANDROID_KEYSTORE_BASE64" | base64 -d > "$keystore_tmp"
  export ANDROID_KEYSTORE_FILE="$keystore_tmp"
elif [[ ! -f "$ANDROID_KEYSTORE_FILE" ]]; then
  echo "ANDROID_KEYSTORE_FILE does not exist: $ANDROID_KEYSTORE_FILE" >&2
  exit 1
fi

cd "$android_dir"
./gradlew :app:assembleRelease --no-daemon

built="$(find "$android_dir/app/build/outputs/apk/release" -name '*.apk' ! -name '*-unsigned.apk' | head -1)"
if [[ -z "$built" ]]; then
  echo "Signed APK not produced. Check signing secrets and gradle output." >&2
  ls -la "$android_dir/app/build/outputs/apk/release" >&2 || true
  exit 1
fi

# Confirm it is signed (has META-INF cert) and package name matches.
aapt="$ANDROID_HOME/build-tools/34.0.0/aapt"
if [[ -x "$aapt" ]]; then
  pkg="$("$aapt" dump badging "$built" | awk -F"'" '/package: name=/{print $2; exit}')"
  ver_code="$("$aapt" dump badging "$built" | awk -F"'" '/versionCode=/{print $4; exit}')"
  ver_name="$("$aapt" dump badging "$built" | awk -F"'" '/versionName=/{print $6; exit}')"
  echo "Built $pkg versionCode=$ver_code versionName=$ver_name"
  if [[ "$pkg" != "com.wexlot.byoplayerpro" ]]; then
    echo "Unexpected package: $pkg" >&2
    exit 1
  fi
fi

cp -f "$built" "$out_root"
cp -f "$built" "$out_phone"
echo "Wrote $out_root"
echo "Wrote $out_phone"

# Keep version.json in lockstep with the signed APK (required for TV update checks).
if [[ -f "$version_json" && -n "${ver_code:-}" && -n "${ver_name:-}" ]]; then
  notes="${TV_APK_NOTES:-Promo banner L-frame text, sizes, and live Save.}"
  python3 - "$version_json" "$ver_code" "$ver_name" "$notes" <<'PY'
import json, sys
path, code, name, notes = sys.argv[1:5]
data = {
    "versionCode": int(code),
    "versionName": name,
    "apk": "https://byoplayer-pair.netlify.app/tv3247.apk",
    "notes": notes,
}
with open(path, "w", encoding="utf-8") as f:
    json.dump(data, f, indent=2)
    f.write("\n")
print(f"Updated {path} -> {code} / {name}")
PY
fi

echo "Done. Next: git add the APKs + version.json, commit, push (or say deploy / build)."
