#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Standalone device test. Never packaged into an APK.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."
ndk="${ANDROID_NDK_ROOT:-$HOME/android-ndk-r29}"
bin="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
out=build/gfx-scene
mkdir -p "$out"
"$bin/aarch64-linux-android26-clang++" -std=c++17 -O2 -Wall -Wextra -Werror \
    -fstack-protector-strong -D_FORTIFY_SOURCE=2 -DORCHESTELLA_GFX_SCENE_PROBE -static-libstdc++ \
    -Wl,-z,relro,-z,now,-z,noexecstack,-z,max-page-size=16384 \
    -Iapp/src/main/cpp/graphics -Itools/uml-vk-host \
    tools/device-validation/gfx_scene_probe.cpp \
    app/src/main/cpp/graphics/{native_gles_presenter,host_compositor}.cpp \
    -lmediandk -landroid -lEGL -lGLESv3 -llog -o "$out/gfx-scene-probe"
sha256sum "$out/gfx-scene-probe"
