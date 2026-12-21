#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ANDROID_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
NDK="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/28.2.13676358}"
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
CC="$TOOLCHAIN/aarch64-linux-android26-clang"

if [ ! -x "$CC" ]; then
  echo "ERROR: NDK clang not found at $CC" >&2
  exit 1
fi

OUT_DIR="$ANDROID_DIR/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$OUT_DIR"

"$CC" \
  -shared -fPIC -O2 -Wall -Wextra \
  -I"$SCRIPT_DIR/include" \
  "$SCRIPT_DIR/tortube_jxl.c" \
  -o "$OUT_DIR/libtortube_jxl.so" \
  -ljnigraphics -llog -ldl

"$TOOLCHAIN/llvm-strip" --strip-unneeded "$OUT_DIR/libtortube_jxl.so"
ls -lh "$OUT_DIR/libtortube_jxl.so"
