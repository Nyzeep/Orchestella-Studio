#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Build only the transient W04 guest pair, never the installed Vulkan payload.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$root"
out=build/wayland2/r3
mkdir -p "$out"
export TMPDIR="$root/$out"
bash tools/uml-vk-guest-icd/build-uml-vk-guest-icd.sh "$out/qa" --qa-window
test "$(stat -c %s "$out/qa/libvulkan_orchestella.so")" -le 262144 || {
    echo "Guest test driver exceeds the W04 staging limit" >&2
    exit 2
}
gzip -cn "$out/qa/libvulkan_orchestella.so" > "$out/gfx-window-icd.gz"
gzip -cn tools/device-validation/gfx_wayland_window.py > "$out/gfx-window-launcher.gz"
for artifact in "$out/gfx-window-icd.gz" "$out/gfx-window-launcher.gz"; do
    test "$(stat -c %s "$artifact")" -le 131072 || {
        echo "Compressed window artifact exceeds the W04 staging limit" >&2
        exit 2
    }
done
sha256sum "$out/gfx-window-icd.gz" "$out/gfx-window-launcher.gz"
