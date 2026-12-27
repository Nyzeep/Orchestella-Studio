#!/usr/bin/env sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Phase 2 helper: run the exact same SPIR-V bundle directly on Android native
# Adreno Vulkan (libvulkan.so) and compare with guest forwarded JSONL output.
# Never invokes adb itself; run the host binary inside an isolated /data/local/tmp/<run_id> dir.
set -eu

if [ "$#" -lt 2 ]; then
    echo "usage: $0 <vk_bisect_binary> <spv_dir> [output_jsonl]" >&2
    exit 2
fi
BIN=$1
SPV=$2
OUT=${3:-bisect.jsonl}

test -x "$BIN"
test -f "$SPV/manifest.json"
"$BIN" --spv-dir "$SPV" --out "$OUT"
