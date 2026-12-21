#!/bin/sh
# Builds the root helpers for arm64 Android with the NDK's clang. The MediaTek helper is also built for 32-bit ARM:
# Helio phones (MT6761 and the like) expose only armeabi-v7a, while current Dimensity phones use arm64.
#   ./build.sh [out dir]        (default: ./out)
# The NDK is taken from $ANDROID_NDK_HOME, else the newest one under $ANDROID_HOME/ndk (or ~/Library/Android/sdk/ndk).
# arm64 helpers are built for API 28 (Android 9), which covers every phone the app runs on.
set -eu
here="$(cd "$(dirname "$0")" && pwd)"
out="${1:-$here/out}"
ndk="${ANDROID_NDK_HOME:-}"
if [ -z "$ndk" ]; then
  sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
  ndk="$(ls -d "$sdk"/ndk/* 2>/dev/null | sort | tail -1)"
fi
[ -n "$ndk" ] && [ -d "$ndk" ] || { echo "No Android NDK found: set ANDROID_NDK_HOME" >&2; exit 1; }
bin="$(ls -d "$ndk"/toolchains/llvm/prebuilt/*/bin | head -1)"
mkdir -p "$out"

# The QMI helper (Qualcomm modems): a plain Android executable.
"$bin/aarch64-linux-android28-clang" -O2 -s -Wall -Wextra -o "$out/efira-qmid" "$here/efira-qmid.c"

# The DIAG helper: a dynamic Android executable (it loads the vendor's libdiag.so at run time). One source file with
# its diag_*.h parts; diag_layouts.h is written by layouts/gen_layouts.py and committed.
"$bin/aarch64-linux-android28-clang" -O2 -s -D_GNU_SOURCE -Wall -Wextra -o "$out/efira-diagd" "$here/efira-diagd.c" -ldl -lm

# The Shannon helper (Samsung Exynos modems): a plain Android executable.
"$bin/aarch64-linux-android28-clang" -O2 -s -Wall -o "$out/efira-sdmd" "$here/efira-sdmd.c"

# The MediaTek helper: a plain Android executable (openpty is in bionic from API 23; libdl for the vendor's filter
# library, opened at run time).
"$bin/aarch64-linux-android28-clang" -O2 -s -Wall -o "$out/efira-mtkd" "$here/efira-mtkd.c" -ldl
"$bin/armv7a-linux-androideabi26-clang" -O2 -s -Wall -o "$out/efira-mtkd-arm" "$here/efira-mtkd.c" -ldl

# The UNISOC / Spreadtrum helper (64-bit and 32-bit ARM).
"$bin/aarch64-linux-android28-clang" -O2 -s -Wall -Wextra -Werror -pthread -o "$out/efira-unisocd" "$here/efira-unisocd.c"
"$bin/armv7a-linux-androideabi26-clang" -O2 -s -Wall -Wextra -Werror -pthread -o "$out/efira-unisocd-arm" "$here/efira-unisocd.c"

# The engineering menu helper (Shannon): Java, run with app_process as root. Compiled against the SDK's android.jar
# and signatures of the HIDL classes apps cannot see (eng/stubs, never packaged), then dexed with d8.
sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
jar="$(ls -d "$sdk"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -1)"
d8="$(ls -d "$sdk"/build-tools/*/d8 2>/dev/null | sort -V | tail -1)"
javac="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
[ -n "$jar" ] && [ -n "$d8" ] || { echo "No android.jar or d8 under $sdk" >&2; exit 1; }
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
"$javac" -nowarn -d "$work/stubs" -cp "$jar" "$here"/eng/stubs/android/os/*.java
"$javac" -nowarn --release 17 -d "$work/classes" -cp "$work/stubs:$jar" $(find "$here/eng/src" -name '*.java')
"$d8" --min-api 26 --output "$work" $(find "$work/classes" -name '*.class')
cp "$work/classes.dex" "$out/efira-engd.dex"

ls -l "$out/efira-qmid" "$out/efira-diagd" "$out/efira-sdmd" "$out/efira-mtkd" "$out/efira-mtkd-arm" "$out/efira-unisocd" "$out/efira-unisocd-arm" "$out/efira-engd.dex" >&2
