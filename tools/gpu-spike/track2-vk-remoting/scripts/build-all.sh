#!/usr/bin/env bash
# Orchestella W04-06 Track 2 — Build Host Daemon, JNI Runner, Guest ICD, Guest Smoke & Zink Probe
set -euo pipefail

HERE=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
TRACK2=$(cd -- "$HERE/.." && pwd)
REPO=$(cd -- "$TRACK2/../../.." && pwd)
NDK_ROOT=${NDK_ROOT:-/root/android-ndk-r29}
NDK_BIN="$NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/bin"
NDK_SYSROOT_INC="$NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include"
GLSLC="$NDK_ROOT/shader-tools/linux-x86_64/glslc"
OUT_DIR=${OUT_DIR:-/var/tmp/w04-06-track2}

mkdir -p "$OUT_DIR/gen" "$OUT_DIR/vkinc" "$OUT_DIR/android/arm64-v8a" "$OUT_DIR/guest"

# Expose ONLY vulkan/ and vk_video/ headers for Linux arm64 glibc cross-compiler (no bionic headers!)
ln -sfn "$NDK_SYSROOT_INC/vulkan" "$OUT_DIR/vkinc/vulkan"
ln -sfn "$NDK_SYSROOT_INC/vk_video" "$OUT_DIR/vkinc/vk_video"

# 1. Compile Day 1 SPIR-V shaders -> shaders_spv.h
SHADERS="$REPO/tools/gpu-spike/vk-probe-apk/jni/shaders"
"$GLSLC" -fshader-stage=vert "$SHADERS/tri.vert" -o "$OUT_DIR/gen/tri.vert.spv"
"$GLSLC" -fshader-stage=frag "$SHADERS/tri.frag" -o "$OUT_DIR/gen/tri.frag.spv"

python3 - "$OUT_DIR/gen/tri.vert.spv" "$OUT_DIR/gen/tri.frag.spv" "$OUT_DIR/gen/shaders_spv.h" <<'PY'
import struct, sys
def emit_arr(name, path):
    data = open(path, "rb").read()
    words = struct.unpack(f"<{len(data)//4}I", data)
    lines = [f"static const uint32_t {name}[{len(words)}] = {{"]
    for i in range(0, len(words), 8):
        lines.append("    " + ", ".join(f"0x{w:08x}u" for w in words[i:i+8]) + ",")
    lines.append("};")
    return "\n".join(lines)
hdr = "#pragma once\n#include <stdint.h>\n\n" + emit_arr("TRI_VERT_SPV", sys.argv[1]) + "\n\n" + emit_arr("TRI_FRAG_SPV", sys.argv[2]) + "\n"
open(sys.argv[3], "w", encoding="utf-8").write(hdr)
PY

# 2. Build Host-side Independent Child-Process Vulkan Remoting Daemon (libvk_remote_host.so, PIE executable, 16KB aligned)
echo "=== Building libvk_remote_host.so (Android NDK r29 PIE executable) ==="
"$NDK_BIN/aarch64-linux-android30-clang" \
  -std=c11 -O2 -fPIE -pie -Wall -Wextra -Wno-unused-parameter \
  "$TRACK2/host/vk_remote_host.c" \
  -o "$OUT_DIR/android/arm64-v8a/libvk_remote_host.so" \
  -Wl,-z,relro -Wl,-z,now -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
  -ldl
"$NDK_BIN/llvm-strip" --strip-unneeded "$OUT_DIR/android/arm64-v8a/libvk_remote_host.so"

# Verify zero DT_NEEDED libvulkan.so (MUST dlopen dynamically!)
if "$NDK_BIN/llvm-readelf" -d "$OUT_DIR/android/arm64-v8a/libvk_remote_host.so" | grep -q 'libvulkan.so'; then
  echo "FAIL: libvk_remote_host.so unexpectedly links libvulkan.so in DT_NEEDED!" >&2
  exit 1
fi

# 3. Build JNI spike runner (libspike_uml_runner.so, 16KB aligned)
echo "=== Building libspike_uml_runner.so (Android NDK r29 JNI) ==="
"$NDK_BIN/aarch64-linux-android30-clang" \
  -std=c11 -O2 -fPIC -shared -Wall -Wextra -Wno-unused-parameter \
  "$TRACK2/apk/jni/spike_uml_runner.c" \
  -o "$OUT_DIR/android/arm64-v8a/libspike_uml_runner.so" \
  -Wl,-z,relro -Wl,-z,now -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384
"$NDK_BIN/llvm-strip" --strip-unneeded "$OUT_DIR/android/arm64-v8a/libspike_uml_runner.so"

# 4. Verify 16 KB ELF alignment & GNU_RELRO on both Android binaries
echo "=== Verifying 16KB ELF alignment & GNU_RELRO ==="
READELF="$NDK_BIN/llvm-readelf" REQUIRE_RELRO=1 REQUIRE_BUNDLED_CLOSURE=0 \
  bash "$REPO/tools/ci/check-elf-16kb.sh" \
  "$OUT_DIR/android/arm64-v8a/libvk_remote_host.so" \
  "$OUT_DIR/android/arm64-v8a/libspike_uml_runner.so"

# 5. Build Guest Linux ARM64 Vulkan ICD (libvulkan_orchestella_spike.so)
echo "=== Building libvulkan_orchestella_spike.so (Linux ARM64 glibc ICD v5) ==="
aarch64-linux-gnu-gcc \
  -std=c11 -O2 -fPIC -shared -fvisibility=hidden -Wall -Wextra -Wno-unused-parameter \
  -I"$OUT_DIR/vkinc" \
  "$TRACK2/icd/vk_remote_icd.c" \
  -o "$OUT_DIR/guest/libvulkan_orchestella_spike.so" \
  -lpthread
aarch64-linux-gnu-strip --strip-unneeded "$OUT_DIR/guest/libvulkan_orchestella_spike.so"

# 6. Prepare Debian 13 sysroot first so we can link guest_vk_smoke directly against real Khronos libvulkan.so.1!
bash "$HERE/build-rootfs.sh" --prepare-sysroot

# 7. Build Guest guest_vk_smoke (linked against standard Khronos libvulkan.so.1!)
echo "=== Building guest_vk_smoke (linked against real libvulkan.so.1) ==="
VULKAN_SO="$OUT_DIR/rootfs-dir/usr/lib/aarch64-linux-gnu/libvulkan.so.1"
aarch64-linux-gnu-gcc \
  -std=c11 -O2 -Wall -Wextra -Wno-unused-parameter \
  -I"$OUT_DIR/vkinc" -I"$OUT_DIR/gen" \
  "$TRACK2/guest/guest_vk_smoke.c" \
  "$VULKAN_SO" \
  -Wl,-rpath-link,"$OUT_DIR/rootfs-dir/usr/lib/aarch64-linux-gnu" \
  -o "$OUT_DIR/guest/guest_vk_smoke"
aarch64-linux-gnu-strip --strip-unneeded "$OUT_DIR/guest/guest_vk_smoke"

echo "=== DT_NEEDED of guest_vk_smoke ==="
"$NDK_BIN/llvm-readelf" -d "$OUT_DIR/guest/guest_vk_smoke" | grep NEEDED

# 8. Build Guest zink_probe
echo "=== Building zink_probe (EGL surfaceless + Mesa Zink probe) ==="
aarch64-linux-gnu-gcc \
  -std=c11 -O2 -Wall -Wextra -Wno-unused-parameter \
  "$TRACK2/guest/zink_probe.c" \
  -o "$OUT_DIR/guest/zink_probe" -ldl
aarch64-linux-gnu-strip --strip-unneeded "$OUT_DIR/guest/zink_probe"

# 9. Pack ext4 rootfs with compiled guest ICD + probes
bash "$HERE/build-rootfs.sh" --pack-ext4

# 10. Measure exact stripped raw bytes and deflated (zlib/APK) compressed bytes
echo "=== Binary Size Footprint ==="
python3 - "$OUT_DIR/android/arm64-v8a/libvk_remote_host.so" \
          "$OUT_DIR/android/arm64-v8a/libspike_uml_runner.so" \
          "$OUT_DIR/guest/libvulkan_orchestella_spike.so" \
          "$TRACK2/icd/orchestella_spike_icd.json" \
          "$OUT_DIR/guest/guest_vk_smoke" \
          "$OUT_DIR/guest/zink_probe" <<'PY'
import os, sys, zlib
for p in sys.argv[1:]:
    data = open(p, "rb").read()
    comp = zlib.compress(data, 9)
    # raw deflate size (matching ZIP DEFLATED = zlib minus 2B header and 4B adler32)
    defl = len(comp) - 6
    print(f"SIZE {os.path.basename(p)}: raw_bytes={len(data)} deflated_bytes={defl}")
PY

echo "TRACK2_NATIVE_AND_ROOTFS_BUILD_OK"
