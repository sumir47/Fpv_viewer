#!/bin/bash
# build_ndk.sh - Build the full HackRF + kepyur C++20 native Android APK (no Gradle needed)
# Designed for GitHub Codespaces, GitHub Actions, or Linux/WSL with Android SDK + NDK.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/android-sdk}}"
BUILD_TOOLS_VER="${BUILD_TOOLS_VER:-34.0.0}"
PLATFORM_VER="${PLATFORM_VER:-34}"
NDK_VER="${NDK_VER:-26.1.10909125}"
ABIS="${ABIS:-arm64-v8a armeabi-v7a}"

BT="$SDK/build-tools/$BUILD_TOOLS_VER"
ANDROID_JAR="$SDK/platforms/android-$PLATFORM_VER/android.jar"
NDK="${ANDROID_NDK_HOME:-$SDK/ndk/$NDK_VER}"
TOOLCHAIN="$NDK/build/cmake/android.toolchain.cmake"
OUT_APK="${OUT_APK:-$REPO_ROOT/fpv-hackrf-kepyur-v2.0.apk}"

echo "=== FPV HackRF + kepyur APK Builder ==="
echo "SDK: $SDK"
echo "NDK: $NDK"
echo "ABIs: $ABIS"

for f in "$BT/aapt2" "$BT/d8" "$BT/zipalign" "$BT/apksigner" "$ANDROID_JAR" "$TOOLCHAIN"; do
  if [ ! -e "$f" ]; then
    echo "ERROR: missing required file: $f" >&2
    exit 1
  fi
done

echo "[1/7] Fetching kepyur DSP decoder (pinned commit from abdukir/mi9-wifi-fpv)..."
bash "$SCRIPT_DIR/native/fetch-kepyur.sh"

BUILD_DIR="$SCRIPT_DIR/build_ndk"
rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$BUILD_DIR/jniLibs"

echo "[2/7] Cross-compiling libkepyur_fpv.so with Android NDK..."
for ABI in $ABIS; do
  echo "  -> Building $ABI..."
  CMAKE_DIR="$BUILD_DIR/cmake_$ABI"
  cmake -S "$SCRIPT_DIR/native" -B "$CMAKE_DIR" \
    -DCMAKE_TOOLCHAIN_FILE="$TOOLCHAIN" \
    -DANDROID_ABI="$ABI" \
    -DANDROID_PLATFORM=android-24 \
    -DANDROID_STL=c++_static \
    -DCMAKE_BUILD_TYPE=Release
  cmake --build "$CMAKE_DIR" -j"$(nproc)"
  mkdir -p "$BUILD_DIR/jniLibs/$ABI"
  cp "$CMAKE_DIR/libkepyur_fpv.so" "$BUILD_DIR/jniLibs/$ABI/libkepyur_fpv.so"
done

echo "[3/7] Compiling Android resources with aapt2..."
"$BT/aapt2" compile --dir "$SCRIPT_DIR/res" -o "$BUILD_DIR/res.zip"
"$BT/aapt2" link \
  -o "$BUILD_DIR/unsigned.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$SCRIPT_DIR/AndroidManifest.xml" \
  --java "$BUILD_DIR/gen" \
  --auto-add-overlay \
  "$BUILD_DIR/res.zip"

echo "[4/7] Compiling Java sources..."
mapfile -t JAVA_SRCS < <(find "$SCRIPT_DIR/src" "$BUILD_DIR/gen" -name '*.java' | sort)
javac -encoding UTF-8 -source 11 -target 11 -classpath "$ANDROID_JAR" -d "$BUILD_DIR/classes" "${JAVA_SRCS[@]}"

echo "[5/7] Converting bytecode to classes.dex with d8..."
mapfile -t CLASS_FILES < <(find "$BUILD_DIR/classes" -name '*.class' | sort)
"$BT/d8" --min-api 24 --lib "$ANDROID_JAR" --output "$BUILD_DIR/dex" "${CLASS_FILES[@]}"

echo "[6/7] Packaging classes.dex + native libs & zipaligning..."
python3 - "$BUILD_DIR/unsigned.apk" "$BUILD_DIR/dex/classes.dex" "$BUILD_DIR/jniLibs" <<'PY'
import os, sys, zipfile
apk_path, dex_path, jni_dir = sys.argv[1], sys.argv[2], sys.argv[3]
with zipfile.ZipFile(apk_path, "a", compression=zipfile.ZIP_DEFLATED) as z:
    z.write(dex_path, "classes.dex")
    for root, _, files in os.walk(jni_dir):
        for name in sorted(files):
            full = os.path.join(root, name)
            rel = os.path.relpath(full, jni_dir).replace("\\", "/")
            # Store .so uncompressed for fast direct mmap on Android
            z.write(full, f"lib/{rel}", compress_type=zipfile.ZIP_STORED)
PY

"$BT/zipalign" -f -p 4 "$BUILD_DIR/unsigned.apk" "$BUILD_DIR/aligned.apk"

echo "[7/7] Signing & verifying APK..."
KEYSTORE="${KEYSTORE:-$SCRIPT_DIR/debug.keystore}"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -keystore "$KEYSTORE" \
    -storepass android -keypass android -alias androiddebugkey \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=FPVViewer,C=US" >/dev/null 2>&1
fi

"$BT/apksigner" sign \
  --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android --ks-key-alias androiddebugkey \
  --out "$OUT_APK" \
  "$BUILD_DIR/aligned.apk"

"$BT/apksigner" verify --verbose "$OUT_APK"
ls -lh "$OUT_APK"
echo "DONE! Built APK: $OUT_APK"
