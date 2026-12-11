#!/usr/bin/env bash
# Idempotent Android SDK bootstrap for Cursor Cloud Agents.
set -euo pipefail

ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
CMDTOOLS_ZIP_URL="${CMDTOOLS_ZIP_URL:-https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip}"
SDK_PACKAGES=(
  "platforms;android-34"
  "build-tools;34.0.0"
  "platform-tools"
)

mkdir -p "$ANDROID_HOME/cmdline-tools"
export ANDROID_HOME
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"

if [[ ! -x "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" ]]; then
  tmp="$(mktemp -d)"
  curl -fsSL -o "$tmp/cmdtools.zip" "$CMDTOOLS_ZIP_URL"
  unzip -q "$tmp/cmdtools.zip" -d "$tmp"
  rm -rf "$ANDROID_HOME/cmdline-tools/latest"
  mv "$tmp/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
  rm -rf "$tmp"
fi

yes | sdkmanager --sdk_root="$ANDROID_HOME" --licenses >/dev/null
sdkmanager --sdk_root="$ANDROID_HOME" "${SDK_PACKAGES[@]}"

# Machine-local Gradle SDK pointer (gitignored).
repo_root="$(cd "$(dirname "$0")/.." && pwd)"
echo "sdk.dir=$ANDROID_HOME" > "$repo_root/byo-android-tv/local.properties"

# Shell convenience for interactive agent sessions.
if [[ -f "$HOME/.bashrc" ]] && ! grep -q 'ANDROID_HOME=.*android-sdk' "$HOME/.bashrc"; then
  cat >> "$HOME/.bashrc" <<EOF
export ANDROID_HOME="\$HOME/android-sdk"
export PATH="\$PATH:\$ANDROID_HOME/cmdline-tools/latest/bin:\$ANDROID_HOME/platform-tools:\$ANDROID_HOME/build-tools/34.0.0"
EOF
fi

echo "Android SDK ready at $ANDROID_HOME"
