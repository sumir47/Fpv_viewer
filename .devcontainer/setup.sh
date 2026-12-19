#!/bin/bash
set -euo pipefail

export DEBIAN_FRONTEND=noninteractive
sudo apt-get update -qq
sudo apt-get install -y -qq unzip curl git cmake ninja-build build-essential

SDK_ROOT="${ANDROID_SDK_ROOT:-/opt/android-sdk}"
sudo mkdir -p "$SDK_ROOT/cmdline-tools"
sudo chown -R "$(whoami):$(whoami)" "$SDK_ROOT"

if [ ! -x "$SDK_ROOT/cmdline-tools/latest/bin/sdkmanager" ]; then
  echo "Downloading Android command-line tools..."
  TMP_ZIP=/tmp/cmdline-tools.zip
  curl -fsSL "https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip" -o "$TMP_ZIP"
  rm -rf "$SDK_ROOT/cmdline-tools/tmp" "$SDK_ROOT/cmdline-tools/latest"
  unzip -q "$TMP_ZIP" -d "$SDK_ROOT/cmdline-tools/tmp"
  mv "$SDK_ROOT/cmdline-tools/tmp/cmdline-tools" "$SDK_ROOT/cmdline-tools/latest"
  rm -rf "$SDK_ROOT/cmdline-tools/tmp" "$TMP_ZIP"
fi

SDKMANAGER="$SDK_ROOT/cmdline-tools/latest/bin/sdkmanager"
yes | "$SDKMANAGER" --sdk_root="$SDK_ROOT" --licenses >/dev/null || true
"$SDKMANAGER" --sdk_root="$SDK_ROOT" \
  "platform-tools" \
  "platforms;android-34" \
  "build-tools;34.0.0" \
  "ndk;26.1.10909125" \
  "cmake;3.22.1"

bash android_app/native/fetch-kepyur.sh
chmod +x android_app/build_ndk.sh android_app/native/fetch-kepyur.sh

echo "Codespace ready! Run: bash android_app/build_ndk.sh"
