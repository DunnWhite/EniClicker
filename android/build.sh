#!/usr/bin/env bash
# EniClicker build script (aapt2 + javac + d8 + apksigner, no Gradle)
set -e
cd "$(dirname "$0")"

SDK="/d/editing/Android"
BT="$SDK/build-tools/35.0.0"
PLATFORM="$SDK/platforms/android-35/android.jar"
JAVAC="$JAVA_HOME/bin/javac"
JAR="$JAVA_HOME/bin/jar"
KEYTOOL="$JAVA_HOME/bin/keytool"

BUILD="$(pwd)/build"
rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex"

echo "=== 1/7 compile resources ==="
"$BT/aapt2.exe" compile --dir res -o "$BUILD/res.zip"

echo "=== 2/7 link resources ==="
"$BT/aapt2.exe" link \
    -o "$BUILD/app-unsigned.apk" \
    -I "$PLATFORM" \
    --manifest AndroidManifest.xml \
    -R "$BUILD/res.zip" \
    --auto-add-overlay \
    --java "$BUILD/gen" \
    --min-sdk-version 29 \
    --target-sdk-version 34

echo "=== 3/7 compile java ==="
find src build/gen -name '*.java' > "$BUILD/sources.txt"
"$JAVAC" -source 8 -target 8 -encoding UTF-8 -Xlint:-options \
    -classpath "$PLATFORM" \
    -d "$BUILD/classes" \
    @"$BUILD/sources.txt"

echo "=== 4/7 dex ==="
(cd "$BUILD/classes" && "$JAR" cf "$BUILD/classes.jar" .)
"$BT/d8.bat" --min-api 29 --lib "$PLATFORM" \
    --output "$BUILD/dex" \
    "$BUILD/classes.jar"

echo "=== 5/7 add dex to apk ==="
python - "$BUILD/app-unsigned.apk" "$BUILD/dex/classes.dex" <<'PY'
import sys, zipfile
apk, dex = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk, 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(dex, 'classes.dex')
PY

echo "=== 6/7 align ==="
"$BT/zipalign.exe" -p -f 4 "$BUILD/app-unsigned.apk" "$BUILD/app-aligned.apk"

echo "=== 7/7 sign ==="
if [ ! -f keystore.jks ]; then
    "$KEYTOOL" -genkeypair -keystore keystore.jks -alias eniclicker \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -storepass eniclicker123 -keypass eniclicker123 \
        -dname "CN=EniClicker,O=Eni,C=CN" >/dev/null 2>&1
fi

"$BT/apksigner.bat" sign \
    --ks keystore.jks --ks-key-alias eniclicker \
    --ks-pass pass:eniclicker123 --key-pass pass:eniclicker123 \
    --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
    --out "$BUILD/EniClicker.apk" \
    "$BUILD/app-aligned.apk"

"$BT/apksigner.bat" verify --print-certs "$BUILD/EniClicker.apk" | head -4
cp "$BUILD/EniClicker.apk" ../EniClicker_v1.0.apk
echo "APK: $BUILD/EniClicker.apk"
ls -lh "$BUILD/EniClicker.apk"
