#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Host unit test + ARM64 Linux cross-build for Orchestella Guest Wayland SHM capturer.
set -euo pipefail

export LC_ALL=C
export TZ=UTC

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
ASSET_DIR="${1:-$REPO_ROOT/app/src/main/assets/uml-display-guest}"

HOST_CC="${HOST_CC:-gcc}"
CC="${AARCH64_CC:-aarch64-linux-gnu-gcc}"
READELF="${READELF:-readelf}"
STRIP="${AARCH64_STRIP:-aarch64-linux-gnu-strip}"

for tool in "$HOST_CC" "$CC" "$READELF"; do
    if ! command -v "$tool" >/dev/null 2>&1; then
        echo "FAIL missing build tool: $tool" >&2
        exit 2
    fi
done

BUILD_TMP="$(mktemp -d)"
trap 'rm -rf "$BUILD_TMP"' EXIT

echo "[1/5] Compiling & running host C unit tests..."
"$HOST_CC" \
    -std=c11 -O2 -Wall -Wextra -Werror \
    -I"$SCRIPT_DIR/src" \
    "$SCRIPT_DIR/tests/test_uml_shm_capture.c" \
    "$SCRIPT_DIR/src/uml_shm_capture_core.c" \
    -o "$BUILD_TMP/test_uml_shm_capture"
"$BUILD_TMP/test_uml_shm_capture"

echo "[2/5] Cross-compiling orchestella-shm-capture (aarch64-linux-gnu)..."
mkdir -p "$ASSET_DIR"
OUT_BIN="$ASSET_DIR/orchestella-shm-capture"
"$CC" \
    -std=c11 -O3 -Wall -Wextra -Werror \
    -fstack-protector-strong -D_FORTIFY_SOURCE=2 \
    -Wl,-z,relro -Wl,-z,now -Wl,-z,noexecstack \
    -I"$SCRIPT_DIR/src" \
    "$SCRIPT_DIR/src/uml_shm_capture_main.c" \
    "$SCRIPT_DIR/src/uml_shm_capture_core.c" \
    -ldl \
    -o "$OUT_BIN"

if command -v "$STRIP" >/dev/null 2>&1; then
    "$STRIP" --strip-all "$OUT_BIN"
fi
chmod 0755 "$OUT_BIN"

echo "[3/5] Verifying ELF architecture (EM_AARCH64)..."
HDR_OUT="$("$READELF" -h "$OUT_BIN")"
if ! printf '%s\n' "$HDR_OUT" | grep -q 'Machine:.*AArch64'; then
    echo "FAIL ELF machine is not EM_AARCH64:" >&2
    printf '%s\n' "$HDR_OUT" >&2
    exit 1
fi
echo "ELF_ARCH_OK machine=AArch64"

echo "[4/5] Auditing DT_NEEDED (zero libwayland-client.so.0)..."
DYN_OUT="$("$READELF" -d "$OUT_BIN")"
mapfile -t NEEDED_LIBS < <(printf '%s\n' "$DYN_OUT" | sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p')
if [ "${#NEEDED_LIBS[@]}" -eq 0 ]; then
    echo "FAIL empty DT_NEEDED list" >&2
    exit 1
fi
for lib in "${NEEDED_LIBS[@]}"; do
    case "$lib" in
        *wayland*|*xkb*)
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

echo "[5/5] Writing SHA256 digest..."
BIN_SHA="$(sha256sum "$OUT_BIN" | awk '{print $1}')"
printf '%s  orchestella-shm-capture\n' "$BIN_SHA" > "$ASSET_DIR/orchestella-shm-capture.sha256"
chmod 0644 "$ASSET_DIR/orchestella-shm-capture.sha256"

BIN_SIZE="$(stat -c '%s' "$OUT_BIN")"
echo "DONE out=$OUT_BIN sha256=$BIN_SHA size_bytes=$BIN_SIZE"
