#!/bin/sh
# Builds the root helper for arm64 Android with the NDK's clang, for API 28 (the app's lowest).
#   ./build.sh [out dir]        (default: ./out)
# The NDK is taken from $ANDROID_NDK_HOME, else the newest one under $ANDROID_HOME/ndk (or ~/Library/Android/sdk/ndk).
set -eu
here="$(cd "$(dirname "$0")" && pwd)"
out="${1:-$here/out}"
ndk="${ANDROID_NDK_HOME:-}"
if [ -z "$ndk" ]; then
  sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
  ndk="$(ls -d "$sdk"/ndk/* 2>/dev/null | sort -V | tail -1)"
fi
[ -n "$ndk" ] && [ -d "$ndk" ] || { echo "No Android NDK found: set ANDROID_NDK_HOME" >&2; exit 1; }
bin="$(ls -d "$ndk"/toolchains/llvm/prebuilt/*/bin | head -1)"
mkdir -p "$out"
"$bin/aarch64-linux-android28-clang" -O2 -s -D_GNU_SOURCE -Wall -Wextra -Werror -o "$out/rfcard-helper" "$here/rfcard-helper.c" -ldl
