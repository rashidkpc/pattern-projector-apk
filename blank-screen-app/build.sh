#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
BT="$ANDROID_HOME/build-tools/35.0.0"
PLAT="$ANDROID_HOME/platforms/android-34/android.jar"
OUT="${1:-build/blank-screen.apk}"
mkdir -p "$(dirname "$OUT")"
OUT="$(cd "$(dirname "$OUT")" && pwd)/$(basename "$OUT")"

for tool in "$BT/aapt2" "$BT/d8" "$BT/zipalign" "$BT/apksigner"; do
  if [[ ! -x "$tool" ]]; then
    echo "Missing Android build tool: $tool" >&2
    exit 1
  fi
done
if [[ ! -f "$PLAT" ]]; then
  echo "Missing Android SDK platform: $PLAT" >&2
  exit 1
fi

rm -rf build/gen build/classes build/dex build/base.apk build/aligned.apk
mkdir -p build/gen build/classes build/dex
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/base.apk -I "$PLAT" --manifest AndroidManifest.xml \
  --java build/gen --min-sdk-version 23 --target-sdk-version 34 build/res.zip
javac -source 11 -target 11 -classpath "$PLAT" -d build/classes \
  $(find build/gen -name '*.java') $(find src -name '*.java')
"$BT/d8" --lib "$PLAT" --output build/dex $(find build/classes -name '*.class')
(cd build && zip -qj base.apk dex/classes.dex)
"$BT/zipalign" -f 4 build/base.apk build/aligned.apk

if [[ ! -f debug.keystore ]]; then
  command -v keytool >/dev/null || {
    echo "keytool is required to create a local debug keystore" >&2
    exit 1
  }
  keytool -genkeypair -keystore debug.keystore -storepass android \
    -alias androiddebugkey -keypass android \
    -dname "CN=Android Debug,O=Android,C=US" -keyalg RSA -keysize 2048 -validity 10000
fi
"$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android --key-pass pass:android \
  --out "$OUT" build/aligned.apk
"$BT/apksigner" verify "$OUT" >/dev/null
echo "SIGNED $OUT"
ls -lh "$OUT"
