#!/usr/bin/env bash
set -e
cd "$(dirname "$0")"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
BT="$ANDROID_HOME/build-tools/35.0.0"
PLAT="$ANDROID_HOME/platforms/android-34/android.jar"
OUT="${1:-pattern-projector.apk}"
rm -rf build/gen build/classes build/dex build/base.apk build/aligned.apk
mkdir -p build/gen build/classes build/dex build/lib/armeabi-v7a
cp native/armeabi-v7a/libvcapture.so build/lib/armeabi-v7a/
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/base.apk -I "$PLAT" --manifest AndroidManifest.xml \
  --java build/gen -A assets --min-sdk-version 23 --target-sdk-version 34 build/res.zip
javac -source 11 -target 11 -classpath "$PLAT" -d build/classes \
  $(find build/gen -name '*.java') $(find src -name '*.java')
"$BT/d8" --lib "$PLAT" --output build/dex $(find build/classes -name '*.class')
cd build
zip -qj base.apk dex/classes.dex
zip -q base.apk lib/armeabi-v7a/libvcapture.so
"$BT/zipalign" -f 4 base.apk aligned.apk
if [[ ! -f ../debug.keystore ]]; then
  command -v keytool >/dev/null || { echo "keytool is required to create a local debug keystore" >&2; exit 1; }
  keytool -genkeypair -keystore ../debug.keystore -storepass android \
    -alias androiddebugkey -keypass android \
    -dname "CN=Android Debug,O=Android,C=US" -keyalg RSA -keysize 2048 -validity 10000
fi
"$BT/apksigner" sign --ks ../debug.keystore --ks-pass pass:android --key-pass pass:android \
  --out "$OUT" aligned.apk
"$BT/apksigner" verify "$OUT" >/dev/null && echo "SIGNED $OUT"
ls -lh "$OUT"
