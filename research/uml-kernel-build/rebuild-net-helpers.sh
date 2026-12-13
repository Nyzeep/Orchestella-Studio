#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Build the standalone network helpers from the UML corresponding-source inputs.
set -euo pipefail

: "${UML_SOURCE:?path to the extracted linux-um-arm64 source}"
: "${PASST_SOURCE:?path to the extracted passt-android v0.2.0 source}"
: "${NDK:?path to the Linux Android NDK r29 LLVM prebuilt directory}"
: "${OUT:?output directory}"

HERE=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
mkdir -p "$OUT"
OUT=$(cd "$OUT" && pwd)
PASST_SOURCE=$(cd "$PASST_SOURCE" && pwd)
WORK=$(mktemp -d "$OUT/net-helper-build.XXXXXX")
CC="$NDK/bin/clang"
TARGET=aarch64-linux-android30
LDFLAGS=(-static -Wl,-z,max-page-size=16384)

upstream_umnet="$UML_SOURCE/tools/um-arm64/harness/umnet.c"
printf '%s  %s\n' f89f160dd5d5d6c63aa37f1ea1083b310cf241f257d5d691b317126e06ee6bb2 "$upstream_umnet" | sha256sum -c -
sed 's|argv\[n++\] = "-t"; argv\[n++\] = "none";|argv[n++] = "-t"; argv[n++] = "127.0.0.1/3632";|' \
    "$upstream_umnet" > "$WORK/umnet.c"
printf '%s  %s\n' 4bc6dec94837f94ac3c130ab61ccc524eba4dbfa2513753e51d629ca9e07ffaa "$WORK/umnet.c" | sha256sum -c -
"$CC" "--target=$TARGET" -O2 -Wall -Wextra "${LDFLAGS[@]}" -o "$WORK/umnet_bionic" "$WORK/umnet.c"

cp -a "$PASST_SOURCE/src" "$WORK/passt-source"
make -C "$WORK/passt-source" CC="$CC --target=$TARGET" ARCH=aarch64 TARGET=aarch64-linux-android \
    VERSION=v0.2.0-bionic EXTRA_SYSCALLS= CFLAGS="${LDFLAGS[*]}" \
    CPPFLAGS="-UPAGE_SIZE -DPAGE_SIZE=16384" passt
cp "$WORK/passt-source/passt" "$WORK/passt_bionic"

READELF="$NDK/bin/llvm-readelf" bash "$HERE/check-16kb-kernel.sh" "$WORK/umnet_bionic" "$WORK/passt_bionic"
for executable in umnet_bionic passt_bionic; do
    headers=$("$NDK/bin/llvm-readelf" -W -l -d "$WORK/$executable")
    if grep -Eq '\b(INTERP|NEEDED)\b' <<< "$headers"; then
        printf 'Expected a standalone static ELF: %s\n' "$executable" >&2
        exit 1
    fi
done
install -m 0755 "$WORK/umnet_bionic" "$WORK/passt_bionic" "$OUT/"
(cd "$OUT" && sha256sum umnet_bionic passt_bionic)
