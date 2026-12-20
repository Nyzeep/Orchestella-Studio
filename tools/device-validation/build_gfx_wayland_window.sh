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
# The optional single-file desktop command carries its own matched driver.
# Only W04 may opt in. Never replace the default guest ICD.
python3 -IB - "$out" <<'PY'
from pathlib import Path
import sys
import zipfile

out = Path(sys.argv[1])
app = out / "wl-vk"
src = Path("tools/device-validation")
app.write_bytes(b"#!/usr/bin/python3 -IB\n")
with zipfile.ZipFile(app, "a") as bundle:
    for name, path in (("__main__.py", src / "gfx_wayland_app.py"),
                       ("gfx_wayland_window.py", src / "gfx_wayland_window.py"),
                       ("icd.so", out / "qa/libvulkan_orchestella.so")):
        bundle.writestr(zipfile.ZipInfo(name), path.read_bytes(), compress_type=zipfile.ZIP_DEFLATED)
app.chmod(0o700)
PY
for artifact in "$out/gfx-window-icd.gz" "$out/gfx-window-launcher.gz" "$out/wl-vk"; do
    test "$(stat -c %s "$artifact")" -le 131072 || {
        echo "Compressed window artifact exceeds the W04 staging limit" >&2
        exit 2
    }
done
(cd "$out" && sha256sum wl-vk > wl-vk.sha256)
sha256sum "$out/gfx-window-icd.gz" "$out/gfx-window-launcher.gz" "$out/wl-vk"
