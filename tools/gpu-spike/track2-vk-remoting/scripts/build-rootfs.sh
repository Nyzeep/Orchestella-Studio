#!/usr/bin/env bash
# Orchestella W04-06 Track 2 — Prepare Debian 13 arm64 rootfs + Vulkan/Mesa Zink .debs
# Step 1 (--prepare-sysroot): unpacks debian-13-rootfs.tar.xz + installs Vulkan/Mesa .debs into rootfs-dir
# Step 2 (--pack-ext4): copies compiled ICD & guest probes + /um-spike-init.sh and creates track2-rootfs.ext4
set -euo pipefail

HERE=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
TRACK2=$(cd -- "$HERE/.." && pwd)
WORK_ROOT=$(cd -- "$TRACK2/../../../.." && pwd)
OUT_DIR=${OUT_DIR:-/var/tmp/w04-06-track2}
ROOTFS_DIR="$OUT_DIR/rootfs-dir"
DEB_CACHE="$OUT_DIR/debs"
BASE_TAR="$WORK_ROOT/artifacts/distro-rootfs/debian-13-rootfs.tar.xz"

MODE="${1:---all}"

prepare_sysroot() {
  mkdir -p "$OUT_DIR" "$DEB_CACHE"
  if [ ! -f "$OUT_DIR/.base_extracted" ]; then
    echo "=== Extracting debian-13-rootfs.tar.xz ==="
    rm -rf "$ROOTFS_DIR"
    mkdir -p "$ROOTFS_DIR"
    tar -xJf "$BASE_TAR" -C "$ROOTFS_DIR"
    touch "$OUT_DIR/.base_extracted"
  fi

  if [ ! -f "$OUT_DIR/.debs_installed" ]; then
    echo "=== Fetching Debian 13 trixie arm64 Vulkan + Mesa Zink packages ==="
    mkdir -p "$OUT_DIR/apt-check"
    if [ ! -s "$OUT_DIR/apt-check/Packages" ]; then
      curl -fsSL https://deb.debian.org/debian/dists/trixie/main/binary-arm64/Packages.xz | xz -dc > "$OUT_DIR/apt-check/Packages"
    fi

    python3 - "$OUT_DIR/apt-check/Packages" "$ROOTFS_DIR/var/lib/dpkg/status" "$DEB_CACHE" "$ROOTFS_DIR" <<'PY'
import os, re, subprocess, sys, urllib.request

pkg_index_path, dpkg_status_path, deb_cache, rootfs_dir = sys.argv[1:5]

# Parse installed packages in base rootfs
installed = set()
if os.path.exists(dpkg_status_path):
    cur_pkg = None
    cur_ok = False
    for line in open(dpkg_status_path, encoding="utf-8", errors="replace"):
        line = line.rstrip("\n")
        if not line:
            if cur_pkg and cur_ok:
                installed.add(cur_pkg)
            cur_pkg = None
            cur_ok = False
        elif line.startswith("Package: "):
            cur_pkg = line.split(": ", 1)[1].strip()
        elif line.startswith("Status: "):
            cur_ok = "installed" in line

# Parse Debian trixie arm64 Packages index
pkgs = {}
provides = {}
cur = {}
for line in open(pkg_index_path, encoding="utf-8", errors="replace"):
    line = line.rstrip("\n")
    if not line:
        if "Package" in cur:
            name = cur["Package"]
            pkgs[name] = cur
            for pv in cur.get("Provides", "").split(","):
                pv = pv.strip().split(" ")[0]
                if pv and pv not in provides:
                    provides[pv] = name
        cur = {}
    elif ": " in line and not line.startswith(" "):
        k, v = line.split(": ", 1)
        cur[k] = v

roots = [
    "libvulkan1",
    "vulkan-tools",
    "libegl1",
    "libegl-mesa0",
    "libgl1-mesa-dri",
    "mesa-libgallium",
    "libgbm1",
    "libgles2",
    "libgl1",
    "libopengl0",
    "iproute2",
]

wanted = []
seen = set(installed)
queue = list(roots)

def resolve_dep(token):
    alts = [a.strip() for a in token.split("|")]
    for a in alts:
        name = re.split(r"[\s(:]", a)[0]
        if name in installed or name in seen:
            return None
    for a in alts:
        name = re.split(r"[\s(:]", a)[0]
        if name in pkgs:
            return name
        if name in provides and provides[name] in pkgs:
            return provides[name]
    return None

while queue:
    name = queue.pop(0)
    if name in seen:
        continue
    if name not in pkgs:
        if name in provides:
            name = provides[name]
        else:
            continue
    if name in seen:
        continue
    seen.add(name)
    wanted.append(name)
    dep_str = pkgs[name].get("Depends", "") + "," + pkgs[name].get("Pre-Depends", "")
    for item in dep_str.split(","):
        item = item.strip()
        if not item:
            continue
        dep = resolve_dep(item)
        if dep and dep not in seen:
            queue.append(dep)

print(f"Resolved {len(wanted)} Debian 13 arm64 packages to install:")
base_url = "https://deb.debian.org/debian/"
for name in wanted:
    fn = pkgs[name]["Filename"]
    local = os.path.join(deb_cache, os.path.basename(fn))
    if not os.path.exists(local):
        print(f"  downloading {name} ({pkgs[name].get('Size','?')} B)")
        urllib.request.urlretrieve(base_url + fn, local)
    print(f"  extracting {name}")
    subprocess.run(["dpkg-deb", "-x", local, rootfs_dir], check=True)
PY
    touch "$OUT_DIR/.debs_installed"
  fi
}

pack_ext4() {
  echo "=== Staging Track 2 ICD, guest binaries, and /um-spike-init.sh ==="
  mkdir -p "$ROOTFS_DIR/usr/lib/orchestella-spike" \
           "$ROOTFS_DIR/usr/share/vulkan/icd.d" \
           "$ROOTFS_DIR/usr/local/bin" \
           "$ROOTFS_DIR/mnt/hostfs"

  cp "$OUT_DIR/guest/libvulkan_orchestella_spike.so" "$ROOTFS_DIR/usr/lib/orchestella-spike/libvulkan_orchestella_spike.so"
  cp "$TRACK2/icd/orchestella_spike_icd.json" "$ROOTFS_DIR/usr/share/vulkan/icd.d/orchestella_spike_icd.json"
  cp "$OUT_DIR/guest/guest_vk_smoke" "$ROOTFS_DIR/usr/local/bin/guest_vk_smoke"
  cp "$OUT_DIR/guest/zink_probe" "$ROOTFS_DIR/usr/local/bin/zink_probe"
  chmod 0755 "$ROOTFS_DIR/usr/lib/orchestella-spike/libvulkan_orchestella_spike.so" \
             "$ROOTFS_DIR/usr/local/bin/guest_vk_smoke" \
             "$ROOTFS_DIR/usr/local/bin/zink_probe"

  # Write /um-spike-init.sh (PID 1 inside stock unmodified UML guest!)
  cat > "$ROOTFS_DIR/um-spike-init.sh" <<'EOF'
#!/bin/sh
set -u
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
export HOME=/root
export TMPDIR=/tmp
mkdir -p /tmp /mnt/hostfs
chmod 1777 /tmp

echo "=== TRACK2_UML_GUEST_START ==="
uname -a

cmdline_param() {
    key="$1"
    for w in $(cat /proc/cmdline 2>/dev/null); do
        case "$w" in
            "$key"=*) printf '%s' "${w#*=}"; return 0 ;;
        esac
    done
    return 1
}

VKPORT=$(cmdline_param um.vkport || echo 0)
HOSTFS=$(cmdline_param um.hostfs || echo "")
echo "GUEST_PARAMS vkport=$VKPORT"

# 1. Mount hostfs share (Linux 7.2 fsconfig needs hostfs=<path> or LIBMOUNT_FORCE_MOUNT2=always)
if [ -n "$HOSTFS" ]; then
    mount -t hostfs -o "hostfs=$HOSTFS" none /mnt/hostfs 2>/dev/null \
      || LIBMOUNT_FORCE_MOUNT2=always mount -t hostfs -o "$HOSTFS" none /mnt/hostfs \
      || echo "HOSTFS_MOUNT_FAILED"
fi

# Allow fast hostfs-staged binary/script overrides without rebuilding ext4
if [ -f /mnt/hostfs/override-init.sh ]; then
    exec /bin/sh /mnt/hostfs/override-init.sh
fi
if [ -f /mnt/hostfs/libvulkan_orchestella_spike.so ]; then
    cp /mnt/hostfs/libvulkan_orchestella_spike.so /usr/lib/orchestella-spike/libvulkan_orchestella_spike.so
    chmod 0755 /usr/lib/orchestella-spike/libvulkan_orchestella_spike.so
fi
if [ -f /mnt/hostfs/guest_vk_smoke ]; then
    cp /mnt/hostfs/guest_vk_smoke /usr/local/bin/guest_vk_smoke
    chmod 0755 /usr/local/bin/guest_vk_smoke
fi
if [ -f /mnt/hostfs/zink_probe ]; then
    cp /mnt/hostfs/zink_probe /usr/local/bin/zink_probe
    chmod 0755 /usr/local/bin/zink_probe
fi

# 2. Bring up lo + vec0 (passt 10.0.2.15/24 -> gw 10.0.2.2)
ip link set lo up 2>/dev/null || true
ip link set vec0 up 2>/dev/null || true
ip addr add 10.0.2.15/24 dev vec0 2>/dev/null || true
ip route add default via 10.0.2.2 dev vec0 2>/dev/null || true
ip -4 addr show dev vec0

export VK_ICD_FILENAMES=/usr/share/vulkan/icd.d/orchestella_spike_icd.json
export ORCHESTELLA_VK_HOST=10.0.2.2
export ORCHESTELLA_VK_PORT="$VKPORT"
export ORCHESTELLA_VK_TOKEN_FILE=/mnt/hostfs/vk_token.hex
export LD_LIBRARY_PATH=/usr/lib/aarch64-linux-gnu:/lib/aarch64-linux-gnu

# Ensure ld.so.cache is fresh for Mesa / libvulkan1
ldconfig 2>/dev/null || true

echo "=== TEST1_VULKANINFO_START ==="
vulkaninfo --summary > /mnt/hostfs/vulkaninfo-summary.txt 2>&1
VKI_RC=$?
echo "TEST1_VULKANINFO_RC=$VKI_RC"
cat /mnt/hostfs/vulkaninfo-summary.txt
echo "=== TEST1_VULKANINFO_EXTCOUNT ==="
vulkaninfo 2>/dev/null | grep -E "Device Extensions[[:space:]]*:" | head -n 3 || true

echo "=== TEST2_TRIANGLE_START ==="
unset ORCHESTELLA_VK_HOSTFS_DIR
guest_vk_smoke triangle
echo "TEST2_TRIANGLE_RC=$?"

echo "=== TEST3_ZINK_PROBE_START ==="
(
  export GALLIUM_DRIVER=zink
  export MESA_LOADER_DRIVER_OVERRIDE=zink
  export LIBGL_ALWAYS_SOFTWARE=0
  export MESA_DEBUG=1
  zink_probe
) > /mnt/hostfs/zink-probe.log 2>&1
ZINK_RC=$?
echo "TEST3_ZINK_RC=$ZINK_RC"
cat /mnt/hostfs/zink-probe.log

echo "=== TEST4A_BENCH_PASST_TCP_START ==="
unset ORCHESTELLA_VK_HOSTFS_DIR
guest_vk_smoke bench 30
echo "TEST4A_BENCH_PASST_RC=$?"

echo "=== TEST4B_BENCH_HOSTFS_START ==="
export ORCHESTELLA_VK_HOSTFS_DIR=/mnt/hostfs
guest_vk_smoke bench 30
echo "TEST4B_BENCH_HOSTFS_RC=$?"
unset ORCHESTELLA_VK_HOSTFS_DIR

echo "=== TEST5A_BADAUTH_START ==="
guest_vk_smoke badauth
echo "TEST5A_BADAUTH_RC=$?"

echo "=== TEST5B_QUOTA_START ==="
guest_vk_smoke quota 300
echo "TEST5B_QUOTA_RC=$?"

echo "=== TEST5C_WAITKILL_START ==="
guest_vk_smoke waitkill /mnt/hostfs/kill_me.ready
echo "TEST5C_WAITKILL_RC=$?"

echo "=== TRACK2_UML_GUEST_DONE ==="
sync
poweroff -f
sleep 2
EOF
  chmod 0755 "$ROOTFS_DIR/um-spike-init.sh"

  echo "=== Building track2-rootfs.ext4 ==="
  IMG="$OUT_DIR/track2-rootfs.ext4"
  rm -f "$IMG"
  # 768 MiB sparse ext4 populated via mke2fs -d (no loop mount required!)
  truncate -s 768M "$IMG"
  mke2fs -q -t ext4 -O ^metadata_csum -d "$ROOTFS_DIR" "$IMG"
  e2fsck -fy "$IMG" >/dev/null 2>&1 || true
  ls -lh "$IMG"
  echo "ROOTFS_BUILD_OK $IMG"
}

case "$MODE" in
  --prepare-sysroot) prepare_sysroot ;;
  --pack-ext4) pack_ext4 ;;
  --all) prepare_sysroot; pack_ext4 ;;
  *) echo "usage: $0 [--prepare-sysroot|--pack-ext4|--all]" >&2; exit 2 ;;
esac
