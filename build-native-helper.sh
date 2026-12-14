#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
ndk="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-${ANDROID_HOME:-}/ndk/27.3.13750724}}"
compiler="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang++"
if [[ ! -x "$compiler" ]] || ! grep -Eq '^Pkg.Revision *= *27\.3\.13750724$' "$ndk/source.properties"; then
    echo "Set ANDROID_NDK_HOME to the Linux x86_64 Android NDK r27d directory." >&2
    exit 1
fi
dest="${1:-app/build/generated/seeAssets}"
mkdir -p "$dest"
cp "$ndk/NOTICE" "$dest/NDK-NOTICE.txt"
for helper in see_als see_flicker; do
    "$compiler" -std=c++17 -O2 -Wall -Wextra -fPIE -pie -static-libstdc++ \
        -ffile-prefix-map="$PWD"=. -Wl,--build-id=sha1 -Wl,-s \
        "app/src/main/cpp/$helper.cpp" -o "$dest/$helper"
done
