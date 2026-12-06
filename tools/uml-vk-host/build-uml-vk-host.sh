#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Deterministic ARM64 Android NDK r29 cross-build for Orchestella Host Vulkan Daemon (libuml_vk_host.so).
set -euo pipefail

export LC_ALL=C
export TZ=UTC
export SOURCE_DATE_EPOCH=0

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
WORKSPACE_ROOT="$(cd "$REPO_ROOT/.." && pwd)"
OUT_DIR="${1:-$REPO_ROOT/build/uml-vk-host-staging}"

NDK_ROOT="${ANDROID_NDK_ROOT:-${HOME}/android-ndk-r29}"
TOOLCHAIN_BIN="$NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/bin"
CC="$TOOLCHAIN_BIN/aarch64-linux-android30-clang"
LLVM_STRIP="$TOOLCHAIN_BIN/llvm-strip"
LLVM_READELF="$TOOLCHAIN_BIN/llvm-readelf"

for tool in "$CC" "$LLVM_STRIP" "$LLVM_READELF"; do
    if [ ! -x "$tool" ]; then
        echo "FAIL missing NDK tool: $tool" >&2
        exit 2
    fi
done

# 1. Verify checked-in generated headers via codegen_vk_remoting.py --check
VK_XML="${ORCHESTELLA_VK_XML:-$WORKSPACE_ROOT/参考项目/engineering/Vulkan-Headers/registry/vk.xml}"
if [ -f "$VK_XML" ]; then
    echo "[1/5] Verifying generated headers against vk.xml (SHA-256 + byte-identity)..."
    python3 -B "$SCRIPT_DIR/codegen_vk_remoting.py" \
        --vk-xml "$VK_XML" \
        --lock "$SCRIPT_DIR/uml-vk-host.lock.json" \
        --out-dir "$SCRIPT_DIR/generated" \
        --verify-sha256 \
        --check
else
    echo "[1/5] Upstream vk.xml not present at $VK_XML; verifying checked-in generated headers exist..."
    for h in vk_remoting_pnext_gen.h vk_remoting_ext_allowlist_gen.h vk_remoting_proto_limits_gen.h; do
        if [ ! -f "$SCRIPT_DIR/generated/$h" ]; then
            echo "FAIL missing generated header: $SCRIPT_DIR/generated/$h" >&2
            exit 2
        fi
    done
fi

build_once() {
    local workdir="$1"
    local out_bin="$2"
    mkdir -p "$workdir/src" "$workdir/generated"
    cp "$SCRIPT_DIR/src/"*.c "$SCRIPT_DIR/src/"*.h "$SCRIPT_DIR/src/"*.inc "$workdir/src/"
    cp "$SCRIPT_DIR/generated/"*.h "$workdir/generated/"

    "$CC" \
        -std=c11 -O2 -fPIE -pie \
        -Wall -Wextra -Werror=format-security \
        -fstack-protector-strong -D_FORTIFY_SOURCE=2 \
        -ffile-prefix-map="$workdir=/src" \
        -ffile-prefix-map="$NDK_ROOT=/ndk" \
        -fno-ident \
        -Wl,--build-id=none \
        -Wl,-z,relro -Wl,-z,now -Wl,-z,noexecstack \
        -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
        -I"$workdir" \
        "$workdir/src/uml_vk_host.c" \
        "$workdir/src/uml_vk_quota.c" \
        "$workdir/src/uml_vk_handles.c" \
        "$workdir/src/uml_vk_probe.c" \
        -ldl \
        -o "$out_bin"

    "$LLVM_STRIP" --strip-unneeded "$out_bin"
}

# 2. Double-clean deterministic build in two temp dirs with different path lengths
TMP_ROOT="$(mktemp -d /tmp/uml-vk-repro.XXXXXX)"
trap 'rm -rf "$TMP_ROOT"' EXIT

DIR_A="$TMP_ROOT/a"
DIR_B="$TMP_ROOT/second_longer_reproducibility_check_directory"
BIN_A="$TMP_ROOT/out_a/libuml_vk_host.so"
BIN_B="$TMP_ROOT/out_b/libuml_vk_host.so"
mkdir -p "$TMP_ROOT/out_a" "$TMP_ROOT/out_b"

echo "[2/5] Building pass A ($DIR_A)..."
build_once "$DIR_A" "$BIN_A"

echo "[2/5] Building pass B ($DIR_B)..."
build_once "$DIR_B" "$BIN_B"

SHA_A="$(sha256sum "$BIN_A" | awk '{print $1}')"
SHA_B="$(sha256sum "$BIN_B" | awk '{print $1}')"
SIZE_BYTES="$(stat -c '%s' "$BIN_A")"

if [ "$SHA_A" != "$SHA_B" ]; then
    echo "FAIL reproducibility mismatch: passA=$SHA_A passB=$SHA_B" >&2
    exit 1
fi
echo "REPRODUCIBLE_BUILD_OK sha256=$SHA_A size_bytes=$SIZE_BYTES"

# 3. Stage artifact
mkdir -p "$OUT_DIR"
cp "$BIN_A" "$OUT_DIR/libuml_vk_host.so"
chmod 0755 "$OUT_DIR/libuml_vk_host.so"
printf '%s  libuml_vk_host.so\n' "$SHA_A" > "$OUT_DIR/uml-gpu-backend-v1.sha256"

# 4. 16 KB ELF + GNU_RELRO + BIND_NOW verification
echo "[3/5] Running 16 KB ELF & GNU_RELRO gate..."
READELF="$LLVM_READELF" REQUIRE_RELRO=1 REQUIRE_BUNDLED_CLOSURE=0 \
    bash "$REPO_ROOT/tools/ci/check-elf-16kb.sh" "$OUT_DIR/libuml_vk_host.so"

echo "[4/5] Verifying BIND_NOW..."
DYN_OUT="$("$LLVM_READELF" -d "$OUT_DIR/libuml_vk_host.so")"
if ! printf '%s\n' "$DYN_OUT" | grep -Eq 'BIND_NOW|FLAGS_1.*NOW'; then
    echo "FAIL BIND_NOW not present in dynamic section" >&2
    exit 1
fi
echo "BIND_NOW_OK"

# 5. Strict DT_NEEDED audit (zero libvulkan.so; only libdl.so / libc.so)
echo "[5/5] Auditing DT_NEEDED..."
mapfile -t NEEDED_LIBS < <(printf '%s\n' "$DYN_OUT" | sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p')
if [ "${#NEEDED_LIBS[@]}" -eq 0 ]; then
    echo "FAIL empty DT_NEEDED list" >&2
    exit 1
fi
for lib in "${NEEDED_LIBS[@]}"; do
    if [ "$lib" = "libvulkan.so" ]; then
        echo "FAIL forbidden DT_NEEDED dependency: $lib" >&2
        exit 1
    fi
    case "$lib" in
        libc.so|libdl.so)
            ;;
        *)
            echo "FAIL unexpected DT_NEEDED dependency: $lib (only libc.so and libdl.so allowed)" >&2
            exit 1
            ;;
    esac
done
echo "DT_NEEDED_AUDIT_OK libs=${NEEDED_LIBS[*]}"
echo "DONE out=$OUT_DIR/libuml_vk_host.so sha256=$SHA_A size_bytes=$SIZE_BYTES"
