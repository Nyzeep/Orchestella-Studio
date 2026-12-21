#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# ARM64 Linux cross-build for Orchestella Guest Vulkan ICD (libvulkan_orchestella.so).
set -euo pipefail

export LC_ALL=C
export TZ=UTC

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
WORKSPACE_ROOT="$(cd "$REPO_ROOT/.." && pwd)"
OUT_DIR="${1:-$WORKSPACE_ROOT/artifacts/staging/uml-vk-host}"

CC="${AARCH64_CC:-aarch64-linux-gnu-gcc}"
READELF="${READELF:-readelf}"
STRIP="${AARCH64_STRIP:-aarch64-linux-gnu-strip}"

for tool in "$CC" "$READELF"; do
    if ! command -v "$tool" >/dev/null 2>&1; then
        echo "FAIL missing build tool: $tool" >&2
        exit 2
    fi
done

VK_INC="${ORCHESTELLA_VK_INCLUDE:-$WORKSPACE_ROOT/参考项目/engineering/Vulkan-Headers/include}"
if [ ! -f "$VK_INC/vulkan/vulkan.h" ]; then
    NDK_ROOT="${ANDROID_NDK_ROOT:-${HOME}/android-ndk-r29}"
    VK_INC="$NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include"
fi
if [ ! -f "$VK_INC/vulkan/vulkan.h" ]; then
    echo "FAIL cannot locate vulkan/vulkan.h (checked $VK_INC)" >&2
    exit 2
fi

HOST_PROTO_ROOT="$REPO_ROOT/tools/uml-vk-host"
if [ ! -f "$HOST_PROTO_ROOT/src/vk_remoting_proto.h" ]; then
    echo "FAIL missing protocol v2 header under $HOST_PROTO_ROOT" >&2
    exit 2
fi

QA_FLAGS=()
DESKTOP_SOURCES=("$SCRIPT_DIR/src/uml_desktop_blend.c")
if [ "${2:-}" = --qa-window ]; then
    # The single-window test driver must stay out of the guest payload.
    case "$(realpath -m "$OUT_DIR")/" in
        "$REPO_ROOT/build/wayland2/"*) ;;
        *) echo "QA window build requires build/wayland2" >&2; exit 2 ;;
    esac
    QA_FLAGS+=(-DORCHESTELLA_QA_WINDOW -Os)
    DESKTOP_SOURCES=()
fi

mkdir -p "$OUT_DIR"
OUT_SO="$OUT_DIR/libvulkan_orchestella.so"

echo "[1/4] Cross-compiling libvulkan_orchestella.so (aarch64-linux-gnu)..."
"$CC" \
    -std=c11 -O2 "${QA_FLAGS[@]}" -fPIC -shared -fvisibility=hidden \
    -Wall -Wextra -Wno-unused-parameter \
    -fstack-protector-strong -D_FORTIFY_SOURCE=2 \
    -Wl,-z,relro -Wl,-z,now -Wl,-z,noexecstack \
    -I"$VK_INC" \
    -I"$HOST_PROTO_ROOT" \
    -I"$SCRIPT_DIR/src" \
    "$SCRIPT_DIR/src/uml_vk_guest_icd.c" \
    "$SCRIPT_DIR/src/uml_vk_config.c" \
    "${DESKTOP_SOURCES[@]}" \
    -lpthread -ldl \
    -o "$OUT_SO"

if command -v "$STRIP" >/dev/null 2>&1; then
    "$STRIP" --strip-unneeded "$OUT_SO"
fi
chmod 0755 "$OUT_SO"

echo "[2/4] Verifying ELF architecture (EM_AARCH64)..."
HDR_OUT="$("$READELF" -h "$OUT_SO")"
if ! printf '%s\n' "$HDR_OUT" | grep -q 'Machine:.*AArch64'; then
    echo "FAIL ELF machine is not EM_AARCH64:" >&2
    printf '%s\n' "$HDR_OUT" >&2
    exit 1
fi
echo "ELF_ARCH_OK machine=AArch64"

echo "[3/4] Auditing DT_NEEDED (zero libwayland-client.so.0)..."
DYN_OUT="$("$READELF" -d "$OUT_SO")"
mapfile -t NEEDED_LIBS < <(printf '%s\n' "$DYN_OUT" | sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p')
if [ "${#NEEDED_LIBS[@]}" -eq 0 ]; then
    echo "FAIL empty DT_NEEDED list" >&2
    exit 1
fi
for lib in "${NEEDED_LIBS[@]}"; do
    case "$lib" in
        *wayland*|*vulkan*)
            echo "FAIL forbidden DT_NEEDED dependency: $lib" >&2
            exit 1
            ;;
        libc.so.*|libpthread.so.*|libdl.so.*|ld-linux-aarch64.so.*)
            ;;
        *)
            echo "FAIL unexpected DT_NEEDED dependency: $lib" >&2
            exit 1
            ;;
    esac
done
echo "DT_NEEDED_AUDIT_OK libs=${NEEDED_LIBS[*]}"

echo "[4/4] Staging orchestella_icd.json and writing SHA256SUMS..."
cp "$SCRIPT_DIR/orchestella_icd.json" "$OUT_DIR/orchestella_icd.json"
chmod 0644 "$OUT_DIR/orchestella_icd.json"

(
    cd "$OUT_DIR"
    sha256sum libvulkan_orchestella.so orchestella_icd.json > SHA256SUMS
)

SO_SHA="$(sha256sum "$OUT_SO" | awk '{print $1}')"
SO_SIZE="$(stat -c '%s' "$OUT_SO")"
echo "DONE out=$OUT_SO sha256=$SO_SHA size_bytes=$SO_SIZE"
