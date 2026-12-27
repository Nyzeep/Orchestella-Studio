#!/usr/bin/env sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Build helper for vk_bisect across linux-x86_64, linux-arm64, and android-arm64.
set -eu

DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
OUT=${1:-"$DIR/build"}
mkdir -p "$OUT"

VK_INC=${ORCHESTELLA_VK_INCLUDE:-}
if [ -z "$VK_INC" ] || [ ! -f "$VK_INC/vulkan/vulkan.h" ]; then
    NDK=${ANDROID_NDK_ROOT:-"$HOME/android-ndk-r29"}
    VK_INC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include"
fi
if [ ! -f "$VK_INC/vulkan/vulkan.h" ]; then
    echo "FAIL: cannot locate vulkan/vulkan.h" >&2
    exit 2
fi

FLAGS="-std=c11 -O2 -Wall -Wextra -Werror -fstack-protector-strong -fno-ident"
LDFLAGS="-ldl -lm -Wl,-z,now,-z,relro,-z,noexecstack"

case "${2:-all}" in
    linux-x86_64)
        cc $FLAGS -idirafter "$VK_INC" "$DIR/vk_bisect.c" $LDFLAGS -o "$OUT/vk_bisect_x86_64"
        ;;
    linux-arm64)
        aarch64-linux-gnu-gcc $FLAGS -idirafter "$VK_INC" "$DIR/vk_bisect.c" $LDFLAGS -o "$OUT/vk_bisect_arm64"
        ;;
    android-arm64)
        NDK=${ANDROID_NDK_ROOT:-"$HOME/android-ndk-r29"}
        CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android30-clang"
        "$CC" $FLAGS -fPIE -pie -Wl,-z,max-page-size=16384,-z,common-page-size=16384 \
            "$DIR/vk_bisect.c" -ldl -lm -o "$OUT/vk_bisect_android_arm64"
        ;;
    all)
        cc $FLAGS -idirafter "$VK_INC" "$DIR/vk_bisect.c" $LDFLAGS -o "$OUT/vk_bisect_x86_64"
        if command -v aarch64-linux-gnu-gcc >/dev/null 2>&1; then
            aarch64-linux-gnu-gcc $FLAGS -idirafter "$VK_INC" "$DIR/vk_bisect.c" $LDFLAGS -o "$OUT/vk_bisect_arm64"
        fi
        NDK=${ANDROID_NDK_ROOT:-"$HOME/android-ndk-r29"}
        CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android30-clang"
        if [ -x "$CC" ]; then
            "$CC" $FLAGS -fPIE -pie -Wl,-z,max-page-size=16384,-z,common-page-size=16384 \
                "$DIR/vk_bisect.c" -ldl -lm -o "$OUT/vk_bisect_android_arm64"
        fi
        ;;
    *)
        echo "usage: $0 OUT_DIR [linux-x86_64|linux-arm64|android-arm64|all]" >&2
        exit 2
        ;;
esac
