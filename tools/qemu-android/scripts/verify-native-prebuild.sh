#!/usr/bin/env bash
set -euo pipefail

repo="${CI_REPO:?CI_REPO must identify the checked-out repository}"
[[ -d "$repo" && ! -L "$repo" ]] || { printf 'NATIVE_PREBUILD_REJECTED invalid repository root\n' >&2; exit 66; }
tool="$repo/tools/qemu-android"

mode="prebuild-only"
record_path=""
gpl_path=""
products_path=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --require-shipped-record)
      mode="shipped-record"
      shift
      ;;
    --record)
      [[ $# -ge 2 ]] || { printf 'NATIVE_PREBUILD_REJECTED missing --record argument\n' >&2; exit 65; }
      mode="explicit-record"
      record_path="$2"
      shift 2
      ;;
    --gpl)
      [[ $# -ge 2 ]] || { printf 'NATIVE_PREBUILD_REJECTED missing --gpl argument\n' >&2; exit 65; }
      mode="explicit-record"
      gpl_path="$2"
      shift 2
      ;;
    --products-sha256)
      [[ $# -ge 2 ]] || { printf 'NATIVE_PREBUILD_REJECTED missing --products-sha256 argument\n' >&2; exit 65; }
      products_path="$2"
      shift 2
      ;;
    *)
      printf 'NATIVE_PREBUILD_REJECTED unknown argument: %s\n' "$1" >&2
      exit 65
      ;;
  esac
done

bash "$tool/scripts/verify-qemu-jni-lock.sh" "$tool/qemu-jni.lock"
case "$mode" in
  prebuild-only)
    python3 "$tool/scripts/verify-build-record.py" --repo "$repo" --prebuild-only
    printf 'NATIVE_PREBUILD_READY full_lock=verified prebuild_inputs=verified\n'
    ;;
  shipped-record)
    python3 "$tool/scripts/verify-build-record.py" --repo "$repo"
    printf 'NATIVE_PREBUILD_READY full_lock=verified build_record=verified\n'
    ;;
  explicit-record)
    extra=()
    [[ -n "$products_path" ]] && extra=(--products-sha256 "$products_path")
    python3 "$tool/scripts/verify-build-record.py" --repo "$repo" --record "$record_path" --gpl "$gpl_path" "${extra[@]}"
    printf 'NATIVE_POSTBUILD_RECEIPT_READY full_lock=verified build_record=verified\n'
    ;;
esac
