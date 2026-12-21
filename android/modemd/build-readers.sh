#!/bin/sh
# Builds the raw log readers for the phone app's own raw log import (no root): the helpers' code behind a main of its
# own each — efira-qdss (Qualcomm DIAG), efira-sdmread (Shannon DM frames), efira-muxread (MediaTek logger frames) —, as
# the desktop viewers and the website run them, with the NDK for arm64-v8a and armeabi-v7a.
#
#   android/modemd/build-readers.sh <out>      # <out>/<abi>/libefira-qdss.so, libefira-sdmread.so, libefira-muxread.so
#
# Named as libraries: Android runs an app's programs only from its native library folder, where the package manager
# puts lib*.so (the app has them extracted at install, useLegacyPackaging). The converter (efira.raw.Open) finds them
# there by that name. The mains are in read/; where they are not, read.paths says where they live.
set -eu
here="$(cd "$(dirname "$0")" && pwd)"
out="${1:?usage: build-readers.sh <out>}"
ndk="${ANDROID_NDK_HOME:-}"
if [ -z "$ndk" ]; then
  sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
  ndk="$(ls -d "$sdk"/ndk/* 2>/dev/null | sort | tail -1)"
fi
[ -n "$ndk" ] && [ -d "$ndk" ] || { echo "No Android NDK found: set ANDROID_NDK_HOME" >&2; exit 1; }
bin="$(ls -d "$ndk"/toolchains/llvm/prebuilt/*/bin | head -1)"

source_of() {
  if [ -f "$here/read/$1" ]; then echo "$here/read/$1"; return; fi
  line="$(grep "^$1 " "$here/read.paths" 2>/dev/null | head -1)"
  [ -n "$line" ] || { echo "no $1 in $here/read" >&2; exit 1; }
  echo "$here/${line#* }"
}
qdss="$(source_of efira-qdss.c)"
sdm="$(source_of efira-sdmread.c)"
mux="$(source_of efira-muxread.c)"

for abi in arm64-v8a armeabi-v7a; do
  case "$abi" in
    arm64-v8a) cc="$bin/aarch64-linux-android28-clang" ;;
    armeabi-v7a) cc="$bin/armv7a-linux-androideabi28-clang" ;;
  esac
  mkdir -p "$out/$abi"
  "$cc" -O2 -s -w -D_GNU_SOURCE -I "$here" -o "$out/$abi/libefira-qdss.so" "$qdss" -ldl -lm
  "$cc" -O2 -s -w -D_GNU_SOURCE -o "$out/$abi/libefira-sdmread.so" "$sdm" -lm
  "$cc" -O2 -s -w -D_GNU_SOURCE -o "$out/$abi/libefira-muxread.so" "$mux" -ldl -lm
done
ls -l "$out"/*/lib*.so >&2
