#!/usr/bin/env bash
set -euo pipefail

SDK_ROOT="${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}"
BUILD_TOOLS_VER="${BUILD_TOOLS_VER:-36.0.0}"
PLATFORM_VER="${PLATFORM_VER:-android-35}"
OUT_APK="${OUT_APK:-C4-QDL-Bridge-v1.0.0.apk}"

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BUILD="$ROOT/build"
BT="$SDK_ROOT/build-tools/$BUILD_TOOLS_VER"
ANDROID_JAR="$SDK_ROOT/platforms/$PLATFORM_VER/android.jar"

rm -rf "$BUILD/classes" "$BUILD/dex" "$BUILD/gen"
mkdir -p "$BUILD/classes" "$BUILD/dex" "$BUILD/gen"

"$BT/aapt2" compile --dir "$ROOT/res" -o "$BUILD/res.zip"
"$BT/aapt2" link -o "$BUILD/base.apk" -I "$ANDROID_JAR" \
  --manifest "$ROOT/AndroidManifest.xml" \
  --min-sdk-version 33 --target-sdk-version 35 \
  --java "$BUILD/gen" \
  "$BUILD/res.zip"

javac -encoding UTF-8 -source 11 -target 11 -cp "$ANDROID_JAR" -d "$BUILD/classes" \
  "$ROOT/src/com/suburbazine/fastbootfix/GptEditor.java" \
  "$ROOT/src/com/suburbazine/fastbootfix/QdlEngine.java" \
  "$ROOT/src/com/suburbazine/fastbootfix/MainActivity.java"

"$BT/d8" --min-api 33 --lib "$ANDROID_JAR" --output "$BUILD/dex" $(find "$BUILD/classes" -name '*.class')

python3 - "$BUILD" <<'PY'
import glob, os, sys, zipfile
build = sys.argv[1]
with zipfile.ZipFile(os.path.join(build, "base.apk"), "r") as zin, zipfile.ZipFile(os.path.join(build, "unaligned.apk"), "w") as zout:
    for item in zin.infolist():
        zout.writestr(item, zin.read(item.filename))
    for dex in glob.glob(os.path.join(build, "dex", "*.dex")):
        zout.write(dex, os.path.basename(dex), compress_type=zipfile.ZIP_DEFLATED)
PY

"$BT/zipalign" -f 4 "$BUILD/unaligned.apk" "$BUILD/aligned.apk"

KS="${KEYSTORE:-$BUILD/debug.keystore}"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -v -keystore "$KS" -storepass android -alias c4qdlbridge \
    -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=C4QDLBridge,O=Local,C=US"
fi

FINAL_APK="$BUILD/$OUT_APK"
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --out "$FINAL_APK" "$BUILD/aligned.apk"
"$BT/apksigner" verify --print-certs "$FINAL_APK"
echo "Built signed APK: $FINAL_APK"
