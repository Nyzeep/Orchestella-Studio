#!/usr/bin/env bash
# W04-06 Track 1 Experimental Kernel Build Gate
# Tests CONFIG_VIRTIO_UML=y + CONFIG_DRM_VIRTIO_GPU=y on pinned linux-um-arm64
# (um-arm64-v0.3.0) with NDK r29 into /tmp/w04-06-track1-kernel (never pollutes research/uml-full/).
set -euo pipefail

LC_ALL=C
TZ=UTC
ZERO_AR_DATE=1
export LC_ALL TZ ZERO_AR_DATE

HERE=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
REPO=$(cd -- "$HERE/../../.." && pwd)
WORKSPACE=$(cd -- "$REPO/.." && pwd)

DEFCONFIG_FULL="$REPO/research/uml-full/defconfig-full"
FRAG_BARE="$HERE/defconfig-track1-bare.fragment"
FRAG_FULL="$HERE/defconfig-track1-full.fragment"

SRC=${SRC:-/root/linux-um-arm64-um-arm64-v0.3.0}
NDK=${NDK:-/root/android-ndk-r29/toolchains/llvm/prebuilt/linux-x86_64}
OUT=${OUT:-/tmp/w04-06-track1-kernel}
FAST_INITRAMFS_GZ=${FAST_INITRAMFS_GZ:-/root/fast-initramfs.cpio.gz}
EVIDENCE_DIR=${EVIDENCE_DIR:-"$WORKSPACE/evidence/w04-06"}

NDK_API=${NDK_API:-30}
JOBS=${JOBS:-$(nproc)}
SOURCE_DATE_EPOCH=${SOURCE_DATE_EPOCH:-0}
BUILD_STAMP=${BUILD_STAMP:-"Thu Jan 1 00:00:00 UTC 1970"}
BASELINE_BYTES=14393208
STUB16K_LDFLAGS="-Wl,--no-rosegment -static -Wl,-z,max-page-size=16384"
export SOURCE_DATE_EPOCH

mkdir -p "$OUT" "$EVIDENCE_DIR"
LOG_FILE="$EVIDENCE_DIR/track1-kernel-gate.log"
SUMMARY_JSON="$EVIDENCE_DIR/track1-kernel-summary.json"
: > "$LOG_FILE"

log() {
  printf '%s\n' "$*" | tee -a "$LOG_FILE"
}

make_args() {
  local out_dir=$1
  local prefix_flags="-ffile-prefix-map=$SRC=. -ffile-prefix-map=$out_dir=."
  MAKE_ARGS=(
    ARCH=um
    SUBARCH=arm64
    "O=$out_dir"
    HOSTCC=gcc
    HOSTCXX=g++
    "KBUILD_BUILD_TIMESTAMP=$BUILD_STAMP"
    "KBUILD_BUILD_USER=orchestella"
    "KBUILD_BUILD_HOST=uml-track1-spike"
    "KBUILD_BUILD_VERSION=1"
    "KCFLAGS=$prefix_flags"
    "KAFLAGS=$prefix_flags"
    "CC=$NDK/bin/clang --target=aarch64-linux-android$NDK_API"
    "LD=$NDK/bin/ld.lld"
    "AR=$NDK/bin/llvm-ar"
    "NM=$NDK/bin/llvm-nm"
    "OBJCOPY=$NDK/bin/llvm-objcopy"
    "OBJDUMP=$NDK/bin/llvm-objdump"
    "READELF=$NDK/bin/llvm-readelf"
    "STRIP=$NDK/bin/llvm-strip"
    LLVM_IAS=1
    "CLANG_TARGET_FLAGS=aarch64-linux-android$NDK_API"
  )
}

run_kconfig_probe() {
  local label=$1
  local frag=$2
  local cfg_dir="$OUT/kconfig-$label"
  rm -rf "$cfg_dir"
  mkdir -p "$cfg_dir"
  cp "$DEFCONFIG_FULL" "$cfg_dir/base.config"
  cp "$frag" "$cfg_dir/frag.config"
  cp "$DEFCONFIG_FULL" "$cfg_dir/.config"
  log "=== KCONFIG PROBE: $label ==="
  (
    cd "$cfg_dir"
    KCONFIG_CONFIG="$cfg_dir/.config" \
      "$SRC/scripts/kconfig/merge_config.sh" -m -Q "$cfg_dir/base.config" "$cfg_dir/frag.config"
  ) >> "$LOG_FILE" 2>&1
  make_args "$cfg_dir"
  make -C "$SRC" "${MAKE_ARGS[@]}" olddefconfig >> "$LOG_FILE" 2>&1
  for sym in CONFIG_UML_DMA_EMULATION CONFIG_UML_IOMEM_EMULATION CONFIG_HAS_DMA CONFIG_NO_DMA CONFIG_HAS_IOMEM CONFIG_NO_IOMEM CONFIG_VIRTIO CONFIG_VIRTIO_MENU CONFIG_VIRTIO_UML CONFIG_DRM CONFIG_DRM_VIRTIO_GPU CONFIG_DRM_VIRTIO_GPU_KMS CONFIG_DMA_SHARED_BUFFER CONFIG_VIRTIO_DMA_SHARED_BUFFER; do
    val=$(grep -E "^(${sym}=|# ${sym} is not set)" "$cfg_dir/.config" || echo "${sym}=ABSENT")
    log "  [$label] $val"
  done
}

log "W04-06 Track 1 Experimental Kernel Build Gate"
log "SRC=$SRC"
log "NDK_CLANG=$($NDK/bin/clang --version | head -1)"
log "JOBS=$JOBS"
log "OUT=$OUT"

# Step 1: Test bare fragment (exact 5 symbols without UML_DMA_EMULATION)
run_kconfig_probe "bare" "$FRAG_BARE"

# Step 2: Test full fragment (adding UML_DMA_EMULATION + UML_IOMEM_EMULATION)
run_kconfig_probe "with_dma" "$FRAG_FULL"

# Choose which config actually retains CONFIG_DRM_VIRTIO_GPU=y (fallback to with_dma)
ACTIVE_LABEL="with_dma"
if grep -q '^CONFIG_DRM_VIRTIO_GPU=y$' "$OUT/kconfig-bare/.config"; then
  ACTIVE_LABEL="bare"
fi
log "Selected build config variant: $ACTIVE_LABEL"

# Step 3: Build linux-track1 (with same initramfs as research/uml-full/build-full.sh so size is apples-to-apples vs 14,393,208 B)
BUILD_DIR="$OUT/build"
ART_DIR="$OUT/artifacts"
rm -rf "$BUILD_DIR" "$ART_DIR"
mkdir -p "$BUILD_DIR" "$ART_DIR"

# Stage minimal identical initramfs using busybox from FAST_INITRAMFS_GZ
INITRAMFS_REL_NAME="orchestella-initramfs-full.cpio.gz"
STAGE_BASE="$BUILD_DIR/initramfs-stage"
STAGE_DIR="$STAGE_BASE.dir"
mkdir -p "$STAGE_DIR/bin"
tmp_ext=$(mktemp -d)
gzip -dc "$FAST_INITRAMFS_GZ" | (cd "$tmp_ext" && cpio -id bin/busybox 2>/dev/null)
cp "$tmp_ext/bin/busybox" "$STAGE_DIR/bin/busybox"
rm -rf "$tmp_ext"
chmod 0755 "$STAGE_DIR/bin/busybox"
install -m 0755 "$REPO/research/uml-full/initramfs/init" "$STAGE_DIR/init"
install -m 0755 "$REPO/research/uml-full/initramfs/um-command.sh" "$STAGE_DIR/um-command.sh"

gcc -O2 -o "$BUILD_DIR/gen_init_cpio" "$SRC/usr/gen_init_cpio.c"
cat > "$STAGE_BASE.list" <<LISTEOF
dir / 0755 0 0
dir /bin 0755 0 0
dir /sbin 0755 0 0
dir /proc 0755 0 0
dir /sys 0755 0 0
dir /sys/fs 0755 0 0
dir /sys/fs/cgroup 0755 0 0
dir /dev 0755 0 0
dir /dev/pts 0755 0 0
dir /run 0755 0 0
dir /newroot 0755 0 0
dir /tmp 1777 0 0
file /init $STAGE_DIR/init 0755 0 0
file /um-command.sh $STAGE_DIR/um-command.sh 0755 0 0
file /bin/busybox $STAGE_DIR/bin/busybox 0755 0 0
nod /dev/console 0600 0 0 c 5 1
nod /dev/null 0666 0 0 c 1 3
LISTEOF
for app in sh ash mount umount mkdir rmdir mknod chmod chown chgrp cp ln rm mv \
  cat grep egrep cut head tail sed awk tr od printf echo true false \
  sleep sync poweroff switch_root chroot setsid timeout dd stat readlink \
  find env id ls test "[" gunzip gzip unxz xzcat tar cpio; do
  printf 'slink /bin/%s /bin/busybox 0755 0 0\n' "$app" >> "$STAGE_BASE.list"
done
"$BUILD_DIR/gen_init_cpio" -t "$SOURCE_DATE_EPOCH" "$STAGE_BASE.list" > "$STAGE_BASE.cpio"
gzip -n -9 -c "$STAGE_BASE.cpio" > "$BUILD_DIR/$INITRAMFS_REL_NAME"

cp "$OUT/kconfig-$ACTIVE_LABEL/.config" "$BUILD_DIR/.config"
"$SRC/scripts/config" --file "$BUILD_DIR/.config" --set-str INITRAMFS_SOURCE "$INITRAMFS_REL_NAME"
"$SRC/scripts/config" --file "$BUILD_DIR/.config" -e INITRAMFS_COMPRESSION_GZIP

make_args "$BUILD_DIR"
make -C "$SRC" "${MAKE_ARGS[@]}" olddefconfig >> "$LOG_FILE" 2>&1

log "=== COMPILING linux-track1 (jobs=$JOBS) ==="
t0=$(date +%s)
COMPILE_OK=0
if make -C "$SRC" "${MAKE_ARGS[@]}" -j"$JOBS" >> "$LOG_FILE" 2>&1; then
  log "=== RELINKING 16 KB stub_exe ==="
  rm -f "$BUILD_DIR/arch/um/kernel/skas/stub_exe" "$BUILD_DIR/arch/um/kernel/skas/stub_exe.dbg"
  if make -C "$SRC" "${MAKE_ARGS[@]}" -j"$JOBS" STUB_EXE_LDFLAGS="$STUB16K_LDFLAGS" >> "$LOG_FILE" 2>&1; then
    COMPILE_OK=1
  fi
fi
t1=$(date +%s)
BUILD_SEC=$((t1 - t0))
log "COMPILE_OK=$COMPILE_OK elapsed_s=$BUILD_SEC"

CHECK_KERNEL_16KB="SKIPPED"
CHECK_ELF_16KB="SKIPPED"
TRACK1_BYTES=0
DELTA_BYTES=0
TRACK1_SHA256=""
STUB_BYTES=0

if [ "$COMPILE_OK" = "1" ]; then
  cp "$BUILD_DIR/linux" "$ART_DIR/linux-track1"
  cp "$BUILD_DIR/arch/um/kernel/skas/stub_exe" "$ART_DIR/stub_exe"
  cp "$BUILD_DIR/.config" "$ART_DIR/kernel-track1.config"
  "$NDK/bin/llvm-strip" --strip-debug "$ART_DIR/linux-track1"
  chmod 755 "$ART_DIR/linux-track1" "$ART_DIR/stub_exe"

  TRACK1_BYTES=$(stat -c %s "$ART_DIR/linux-track1")
  STUB_BYTES=$(stat -c %s "$ART_DIR/stub_exe")
  DELTA_BYTES=$((TRACK1_BYTES - BASELINE_BYTES))
  TRACK1_SHA256=$(sha256sum "$ART_DIR/linux-track1" | awk '{print $1}')

  log "linux-track1 size=$TRACK1_BYTES baseline=$BASELINE_BYTES delta=$DELTA_BYTES sha256=$TRACK1_SHA256"

  log "=== 16 KB CHECK: check-16kb-kernel.sh ==="
  if READELF="$NDK/bin/llvm-readelf" bash "$REPO/research/uml-kernel-build/check-16kb-kernel.sh" \
    "$ART_DIR/linux-track1" "$ART_DIR/stub_exe" >> "$LOG_FILE" 2>&1; then
    CHECK_KERNEL_16KB="PASS"
  else
    CHECK_KERNEL_16KB="FAIL"
  fi

  log "=== 16 KB CHECK: check-elf-16kb.sh ==="
  if READELF="$NDK/bin/llvm-readelf" REQUIRE_BUNDLED_CLOSURE=0 bash "$REPO/tools/ci/check-elf-16kb.sh" \
    "$ART_DIR/linux-track1" "$ART_DIR/stub_exe" >> "$LOG_FILE" 2>&1; then
    CHECK_ELF_16KB="PASS"
  else
    CHECK_ELF_16KB="FAIL"
  fi
  log "CHECK_KERNEL_16KB=$CHECK_KERNEL_16KB CHECK_ELF_16KB=$CHECK_ELF_16KB"
fi

# Emit sanitized JSON summary
python3 - "$OUT" "$SUMMARY_JSON" "$ACTIVE_LABEL" "$COMPILE_OK" "$BUILD_SEC" \
  "$BASELINE_BYTES" "$TRACK1_BYTES" "$DELTA_BYTES" "$STUB_BYTES" "$TRACK1_SHA256" \
  "$CHECK_KERNEL_16KB" "$CHECK_ELF_16KB" <<'PYEOF'
import json, os, re, sys

(out_dir, summary_path, active_label, compile_ok, build_sec,
 baseline_bytes, track1_bytes, delta_bytes, stub_bytes, track1_sha256,
 chk_k16, chk_e16) = sys.argv[1:]

syms = [
    "CONFIG_UML_DMA_EMULATION",
    "CONFIG_UML_IOMEM_EMULATION",
    "CONFIG_HAS_DMA",
    "CONFIG_NO_DMA",
    "CONFIG_HAS_IOMEM",
    "CONFIG_NO_IOMEM",
    "CONFIG_VIRTIO",
    "CONFIG_VIRTIO_MENU",
    "CONFIG_VIRTIO_UML",
    "CONFIG_DRM",
    "CONFIG_DRM_VIRTIO_GPU",
    "CONFIG_DRM_VIRTIO_GPU_KMS",
    "CONFIG_DMA_SHARED_BUFFER",
    "CONFIG_VIRTIO_DMA_SHARED_BUFFER",
]

def read_syms(cfg_path):
    res = {}
    if not os.path.exists(cfg_path):
        return res
    text = open(cfg_path, "r", encoding="utf-8", errors="replace").read()
    for s in syms:
        m = re.search(rf"^{s}=(.*)$", text, re.M)
        if m:
            res[s] = m.group(1)
        elif re.search(rf"^# {s} is not set$", text, re.M):
            res[s] = "n"
        else:
            res[s] = "absent"
    return res

summary = {
    "ticket": "W04-06",
    "gate": "track1-kernel-virtio-uml-drm-virtio-gpu",
    "kernelTag": "um-arm64-v0.3.0",
    "kernelCommit": "169b17ff3f66d507cb137b770ceb1fd9f4547a32",
    "kconfigProbe": {
        "bareFragment": read_syms(os.path.join(out_dir, "kconfig-bare", ".config")),
        "withUmlDmaEmulationFragment": read_syms(os.path.join(out_dir, "kconfig-with_dma", ".config")),
    },
    "selectedBuildVariant": active_label,
    "compileSucceeded": compile_ok == "1",
    "buildElapsedSeconds": int(build_sec),
    "binaryMetrics": {
        "baselineBytes": int(baseline_bytes),
        "track1Bytes": int(track1_bytes),
        "deltaBytes": int(delta_bytes),
        "deltaPercent": round((int(delta_bytes) / int(baseline_bytes)) * 100.0, 2) if int(track1_bytes) > 0 else None,
        "stubExeBytes": int(stub_bytes),
        "track1Sha256": track1_sha256,
    },
    "alignment16kbGate": {
        "check16kbKernelSh": chk_k16,
        "checkElf16kbSh": chk_e16,
    },
}

with open(summary_path, "w", encoding="utf-8") as f:
    json.dump(summary, f, indent=2)
    f.write("\n")
print("Wrote", summary_path)
PYEOF
