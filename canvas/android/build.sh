#!/usr/bin/env bash
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_MIN_SDK:-/opt/android-min-sdk}"
ANDROID_JAR="$SDK/android.jar"
AAPT2="$SDK/bt/aapt2"
D8="$SDK/bt/d8"
BUILD="$APP_DIR/build"
KEYSTORE="$APP_DIR/gbos-canvas.jks"
OUT_APK="$APP_DIR/gbos-canvas.apk"

rm -rf "$BUILD"
mkdir -p "$BUILD/res_compiled" "$BUILD/gen" "$BUILD/classes" "$BUILD/dex"

echo "[1/6] Compiling resources with aapt2..."
"$AAPT2" compile --dir "$APP_DIR/res" -o "$BUILD/res_compiled/resources.zip"

echo "[2/6] Linking resources & generating R.java..."
"$AAPT2" link \
  -I "$ANDROID_JAR" \
  --manifest "$APP_DIR/AndroidManifest.xml" \
  --java "$BUILD/gen" \
  -o "$BUILD/unsigned.apk" \
  "$BUILD/res_compiled/resources.zip"

echo "[3/6] Compiling Java sources..."
find "$APP_DIR/src" "$BUILD/gen" -name "*.java" > "$BUILD/sources.list"
javac -source 11 -target 11 -encoding UTF-8 \
  -classpath "$ANDROID_JAR" \
  -d "$BUILD/classes" \
  @"$BUILD/sources.list"

echo "[4/6] Converting bytecode to DEX with d8..."
find "$BUILD/classes" -name "*.class" > "$BUILD/classes.list"
"$D8" --min-api 29 --lib "$ANDROID_JAR" --output "$BUILD/dex" $(cat "$BUILD/classes.list")

echo "[5/6] Packaging classes.dex & aligning APK..."
python3 - "$BUILD/unsigned.apk" "$BUILD/with_dex.apk" "$BUILD/dex/classes.dex" << 'PY'
import sys, zipfile
src, dst, dex = sys.argv[1:4]
with zipfile.ZipFile(src, "r") as zin, zipfile.ZipFile(dst, "w") as zout:
    for item in zin.infolist():
        data = zin.read(item.filename)
        ctype = zipfile.ZIP_STORED if item.filename == "resources.arsc" else item.compress_type
        zi = zipfile.ZipInfo(item.filename)
        zi.compress_type = ctype
        zout.writestr(zi, data)
    zout.write(dex, "classes.dex", compress_type=zipfile.ZIP_DEFLATED)
PY
zipalign -f -p 4 "$BUILD/with_dex.apk" "$BUILD/aligned.apk"

echo "[6/6] Signing APK..."
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -v \
    -keystore "$KEYSTORE" \
    -alias gboscanvas \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass gboscanvas123 -keypass gboscanvas123 \
    -dname "CN=Agent Canvas, OU=GBOS, O=GBOS, L=Local, ST=Local, C=CN" >/dev/null 2>&1
fi
apksigner sign \
  --ks "$KEYSTORE" \
  --ks-key-alias gboscanvas \
  --ks-pass pass:gboscanvas123 \
  --key-pass pass:gboscanvas123 \
  --out "$OUT_APK" \
  "$BUILD/aligned.apk"

apksigner verify --verbose "$OUT_APK" | head -n 5
ls -lh "$OUT_APK"
