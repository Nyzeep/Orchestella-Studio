#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Guest-only Debian ARM64 test adapter. Never stage it as the system EGL library.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."
headers="${ANDROID_NDK_ROOT:-$HOME/android-ndk-r29}/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include"
if [[ "${1:-}" == --test ]]; then
    compiler="${CC:-cc}"
    out=build/r9/readback/libniri_shm.so
else
    compiler="${AARCH64_CC:-aarch64-linux-gnu-gcc}"
    out=build/r9/queue/libniri_shm.so
fi
mkdir -p "$(dirname "$out")"
"$compiler" -std=c11 -O2 -pipe -Wall -Wextra -Werror \
    -fPIC -shared -s -fstack-protector-strong -D_FORTIFY_SOURCE=2 \
    -Wl,-z,now,-z,relro,-z,noexecstack,-z,max-page-size=16384,-Bsymbolic-functions \
    -idirafter "$headers" tools/device-validation/niri_shm_present.c -ldl -lpthread -o "$out"
if [[ "${1:-}" == --test ]]; then
    export NIRI_SHM_TEST_LIBRARY="$PWD/$out"
    exec python3 -B tools/device-validation/test_niri_shm_present.py
fi
readelf -h "$out" | grep -E "Machine:.*AArch64"
sha256sum "$out" tools/device-validation/niri_dms_session.py
