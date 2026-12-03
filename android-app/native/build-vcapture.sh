#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [[ -z "$NDK" && -d "$ANDROID_HOME/ndk" ]]; then
  NDK="$(find "$ANDROID_HOME/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
fi
if [[ -z "$NDK" ]]; then
  echo "Set ANDROID_NDK_HOME or install an NDK under $ANDROID_HOME/ndk" >&2
  exit 1
fi

TOOLCHAIN="$(find "$NDK/toolchains/llvm/prebuilt" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | head -n 1)"
CC="$TOOLCHAIN/bin/armv7a-linux-androideabi23-clang"
if [[ ! -x "$CC" ]]; then
  echo "Could not find ARMv7 Android clang in $NDK" >&2
  exit 1
fi

OUT="${1:-../build/vcapture}"
mkdir -p "$(dirname "$OUT")"
"$CC" -O2 -Wall -Wextra vcapture.c -o "$OUT"
echo "Built $OUT"
