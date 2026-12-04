#!/usr/bin/env bash
# Compiles SPIR-V shaders and libvk_probe.so (arm64-v8a, 16 KB ELF aligned) with NDK r29.
set -euo pipefail

HERE=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
REPO=$(cd -- "$HERE/../../.." && pwd)
NDK_ROOT=${NDK_ROOT:-/root/android-ndk-r29}
NDK_BIN="$NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/bin"
GLSLC="$NDK_ROOT/shader-tools/linux-x86_64/glslc"
OUT_DIR=${OUT_DIR:-/tmp/w04-06-vk-probe}

mkdir -p "$OUT_DIR/gen" "$OUT_DIR/lib/arm64-v8a"

"$GLSLC" -fshader-stage=vert "$HERE/jni/shaders/tri.vert" -o "$OUT_DIR/gen/tri.vert.spv"
"$GLSLC" -fshader-stage=frag "$HERE/jni/shaders/tri.frag" -o "$OUT_DIR/gen/tri.frag.spv"

python3 - "$OUT_DIR/gen/tri.vert.spv" "$OUT_DIR/gen/tri.frag.spv" "$OUT_DIR/gen/shaders_spv.h" <<'PYEOF'
import struct, sys

def emit_arr(name, path):
    data = open(path, "rb").read()
    assert len(data) % 4 == 0, f"unaligned spirv {path}"
    words = struct.unpack(f"<{len(data)//4}I", data)
    lines = [f"static const uint32_t {name}[{len(words)}] = {{"]
    for i in range(0, len(words), 8):
        chunk = ", ".join(f"0x{w:08x}u" for w in words[i:i+8])
        lines.append(f"    {chunk},")
    lines.append("};")
    return "\n".join(lines)

hdr = "#pragma once\n#include <stdint.h>\n\n"
hdr += emit_arr("TRI_VERT_SPV", sys.argv[1]) + "\n\n"
hdr += emit_arr("TRI_FRAG_SPV", sys.argv[2]) + "\n"
open(sys.argv[3], "w", encoding="utf-8").write(hdr)
PYEOF

"$NDK_BIN/aarch64-linux-android30-clang" \
  -std=c11 -O2 -fPIC -shared -Wall -Wextra -Werror \
  -I"$OUT_DIR/gen" \
  "$HERE/jni/vk_probe.c" \
  -o "$OUT_DIR/lib/arm64-v8a/libvk_probe.so" \
  -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
  -Wl,-z,relro -Wl,-z,now \
  -ldl -llog -landroid

echo "=== llvm-readelf -l libvk_probe.so ==="
"$NDK_BIN/llvm-readelf" -l "$OUT_DIR/lib/arm64-v8a/libvk_probe.so"

echo "=== check-elf-16kb.sh ==="
READELF="$NDK_BIN/llvm-readelf" REQUIRE_RELRO=1 REQUIRE_BUNDLED_CLOSURE=0 \
  bash "$REPO/tools/ci/check-elf-16kb.sh" "$OUT_DIR/lib/arm64-v8a/libvk_probe.so"

# Ensure libvulkan.so is NOT statically linked in DT_NEEDED (must be dlopen'd dynamically)
if "$NDK_BIN/llvm-readelf" -d "$OUT_DIR/lib/arm64-v8a/libvk_probe.so" | grep -q 'libvulkan.so'; then
  echo "FAIL: libvk_probe.so unexpectedly has DT_NEEDED libvulkan.so" >&2
  exit 1
fi
echo "NATIVE_BUILD_OK $OUT_DIR/lib/arm64-v8a/libvk_probe.so"
