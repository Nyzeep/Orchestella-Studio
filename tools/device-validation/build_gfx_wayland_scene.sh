#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."
headers="${ORCHESTELLA_VK_INCLUDE:-../参考项目/engineering/Vulkan-Headers/include}"
if [[ ! -f "$headers/vulkan/vulkan.h" ]]; then
    headers="../../参考项目/engineering/Vulkan-Headers/include"
fi
if [[ ! -f "$headers/vulkan/vulkan.h" ]]; then
    headers="${ANDROID_NDK_ROOT:-$HOME/android-ndk-r29}/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include"
fi
if [[ ! -f "$headers/vulkan/vulkan.h" ]]; then
    echo "FAIL cannot locate vulkan/vulkan.h (checked $headers)" >&2
    exit 2
fi
out=build/gfx-scene/gfx-wayland-scene
mkdir -p build/gfx-scene
"${AARCH64_CC:-aarch64-linux-gnu-gcc}" -std=c11 -O2 -Wall -Wextra -Werror \
    -fstack-protector-strong -D_FORTIFY_SOURCE=2 -fPIE -pie -s \
    -Wl,-z,relro,-z,now,-z,noexecstack,-z,max-page-size=16384 \
    -idirafter "$headers" tools/device-validation/gfx_wayland_scene.c -ldl -o "$out"
test -x "$out"
sha256sum "$out"
echo "BUILD_OK path=$out"
