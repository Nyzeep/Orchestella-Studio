#!/usr/bin/env bash
set -euo pipefail

UPSTREAM_DIR_URL="https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release"
BASE_TAR_NAME="ubuntu-base-24.04.5-base-arm64.tar.gz"
BASE_EXPECTED_SHA256="a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2"
BASE_EXPECTED_BYTES="29936675"
CANONICAL_SIGNING_FPR="843938DF228D22F7B3742BC0D94AA3F0EFE21092"
CANONICAL_KEYRING_DEFAULT="/etc/apt/trusted.gpg.d/ubuntu-keyring-2012-cdimage.gpg"
ARCHIVE_KEYRING_PATH="/usr/share/keyrings/ubuntu-archive-keyring.gpg"
OFFICIAL_PORTS_URI="http://ports.ubuntu.com/ubuntu-ports/"
DETERMINISTIC_MTIME="UTC 2026-09-08 00:24:24"

INPUT_DIR=""
OUTPUT_TAR=""
LOCK_OUT=""
APT_MIRROR="$OFFICIAL_PORTS_URI"
KEYRING_PATH="$CANONICAL_KEYRING_DEFAULT"
INSPECT_ONLY_TAR=""

usage() {
    cat <<'EOF'
Usage: build_ubuntu_2404_uml_rootfs.sh [options]
  --input-dir <dir>      Directory holding or caching Canonical base tarball, SHA256SUMS, SHA256SUMS.gpg
  --output <path>        Output path for derived ubuntu-24.04.5-uml-arm64-rootfs.tar.gz
  --lock-out <path>      Output path for sanitized lock JSON
  --apt-mirror <uri>     Optional Ubuntu ports mirror URI used only during build (reset to official URI inside image)
  --keyring <path>       GPG keyring containing Ubuntu CD Image signing key (default: /etc/apt/trusted.gpg.d/ubuntu-keyring-2012-cdimage.gpg)
  --inspect-only <tar>   Inspect an input tar(.gz/.xz) for ARM64 ELF, usrmerge, dpkg status, and /sbin/init without building
EOF
}

while [ "$#" -gt 0 ]; do
    case "$1" in
        --input-dir) INPUT_DIR="$2"; shift 2 ;;
        --output) OUTPUT_TAR="$2"; shift 2 ;;
        --lock-out) LOCK_OUT="$2"; shift 2 ;;
        --apt-mirror) APT_MIRROR="$2"; shift 2 ;;
        --keyring) KEYRING_PATH="$2"; shift 2 ;;
        --inspect-only) INSPECT_ONLY_TAR="$2"; shift 2 ;;
        -h|--help) usage; exit 0 ;;
        *) echo "Unknown option: $1" >&2; usage; exit 2 ;;
    esac
done

inspect_tar_archive() {
    local tar_path="$1"
    python3 - "$tar_path" <<'PY'
import json
import os
import struct
import sys
import tarfile

tar_path = sys.argv[1]
if not os.path.isfile(tar_path):
    raise SystemExit(f"missing-tar:{tar_path}")

def normalize(name: str) -> str:
    n = name.lstrip("./")
    while "//" in n:
        n = n.replace("//", "/")
    return n.rstrip("/")

entries = {}
elf_checks = {}
dpkg_status_present = False
os_release_text = ""

with tarfile.open(tar_path, "r:*") as tf:
    for m in tf.getmembers():
        n = normalize(m.name)
        if not n:
            continue
        entries[n] = m
        if n in ("usr/bin/tar", "usr/bin/dpkg", "sbin/init", "usr/sbin/init", "lib/systemd/systemd", "usr/lib/systemd/systemd") and m.isreg():
            data = tf.extractfile(m).read(64)
            is_arm64 = (
                len(data) >= 20
                and data[:4] == b"\x7fELF"
                and data[4] == 2  # ELFCLASS64
                and data[5] == 1  # ELFDATA2LSB
                and struct.unpack("<H", data[18:20])[0] == 183  # EM_AARCH64
            )
            elf_checks[n] = is_arm64
        elif n == "var/lib/dpkg/status" and m.isreg():
            raw = tf.extractfile(m).read().decode("utf-8", "replace")
            dpkg_status_present = ("Package:" in raw and "Status: install ok installed" in raw)
        elif n in ("etc/os-release", "usr/lib/os-release") and m.isreg():
            os_release_text = tf.extractfile(m).read().decode("utf-8", "replace")

def has_init():
    for candidate in ("sbin/init", "usr/sbin/init"):
        m = entries.get(candidate)
        if m is None:
            continue
        if m.isreg() and (m.mode & 0o111):
            return True
        if m.issym():
            target = m.linkname.lstrip("/")
            if target.startswith("../"):
                target = "usr/" + target[3:]
            target = normalize(target)
            tm = entries.get(target)
            if tm is not None and tm.isreg() and (tm.mode & 0o111):
                return True
    return False

usrmerge = all(
    (entries.get(d) is not None and entries[d].issym())
    for d in ("bin", "lib", "sbin")
)
tar_ok = elf_checks.get("usr/bin/tar", False)
dpkg_ok = elf_checks.get("usr/bin/dpkg", False)
init_present = has_init()

report = {
    "usrmerge": usrmerge,
    "tar_arm64_elf": tar_ok,
    "dpkg_arm64_elf": dpkg_ok,
    "dpkg_status_valid": dpkg_status_present,
    "init_present": init_present,
    "requires_derivation": not init_present,
    "os_release_ubuntu": ("ID=ubuntu" in os_release_text and "24.04" in os_release_text),
}
print(json.dumps(report, sort_keys=True))
if not (usrmerge and tar_ok and dpkg_ok and dpkg_status_present):
    raise SystemExit(3)
PY
}

if [ -n "$INSPECT_ONLY_TAR" ]; then
    inspect_tar_archive "$INSPECT_ONLY_TAR"
    exit 0
fi

if [ -z "$OUTPUT_TAR" ]; then
    echo "--output is required" >&2
    exit 2
fi

if [ "$(id -u)" -ne 0 ]; then
    echo "This build script must run as root (for mknod/chroot/numeric-owner tar preservation)." >&2
    exit 1
fi

for cmd in curl gpg tar gzip python3 chroot; do
    command -v "$cmd" >/dev/null 2>&1 || { echo "Missing required host tool: $cmd" >&2; exit 1; }
done

HOST_ARCH="$(uname -m)"
NEED_QEMU=0
if [ "$HOST_ARCH" != "aarch64" ] && [ "$HOST_ARCH" != "arm64" ]; then
    NEED_QEMU=1
    [ -x /usr/bin/qemu-aarch64-static ] || { echo "Missing /usr/bin/qemu-aarch64-static on $HOST_ARCH host" >&2; exit 1; }
fi

[ -f "$KEYRING_PATH" ] || { echo "Missing Canonical GPG keyring: $KEYRING_PATH" >&2; exit 1; }

WORK_DIR="$(mktemp -d /tmp/orchestella-ubuntu-build.XXXXXX)"
ROOTFS_DIR="$WORK_DIR/rootfs"
mkdir -p "$ROOTFS_DIR"
STAGE_DIR="${INPUT_DIR:-$WORK_DIR/canonical}"
mkdir -p "$STAGE_DIR"

cleanup() {
    set +e
    for m in dev/pts dev proc sys; do
        if mountpoint -q "$ROOTFS_DIR/$m" 2>/dev/null; then
            umount -lf "$ROOTFS_DIR/$m" 2>/dev/null || true
        fi
    done
    rm -rf "$WORK_DIR"
}
trap cleanup EXIT

fetch_if_missing() {
    local name="$1"
    local dest="$STAGE_DIR/$name"
    if [ ! -f "$dest" ]; then
        echo "[fetch] $UPSTREAM_DIR_URL/$name"
        curl -fsSL --retry 3 --retry-delay 2 -o "$dest.part" "$UPSTREAM_DIR_URL/$name"
        mv -f "$dest.part" "$dest"
    fi
}

fetch_if_missing "SHA256SUMS"
fetch_if_missing "SHA256SUMS.gpg"
fetch_if_missing "$BASE_TAR_NAME"

echo "[verify] Verifying Canonical GPG signature on SHA256SUMS.gpg..."
GNUPGHOME="$WORK_DIR/gnupg"
mkdir -p "$GNUPGHOME"
chmod 700 "$GNUPGHOME"
GPG_STATUS="$(GNUPGHOME="$GNUPGHOME" gpg --no-default-keyring --keyring "$KEYRING_PATH" --status-fd 1 --verify "$STAGE_DIR/SHA256SUMS.gpg" "$STAGE_DIR/SHA256SUMS" 2>&1)"
echo "$GPG_STATUS" | grep -q "VALIDSIG.*$CANONICAL_SIGNING_FPR" || {
    echo "GPG signature verification failed for SHA256SUMS.gpg" >&2
    echo "$GPG_STATUS" >&2
    exit 1
}

ACTUAL_BASE_BYTES="$(stat -c '%s' "$STAGE_DIR/$BASE_TAR_NAME")"
if [ "$ACTUAL_BASE_BYTES" != "$BASE_EXPECTED_BYTES" ]; then
    echo "Base tarball byte count mismatch: expected=$BASE_EXPECTED_BYTES actual=$ACTUAL_BASE_BYTES" >&2
    exit 1
fi

ACTUAL_BASE_SHA256="$(sha256sum "$STAGE_DIR/$BASE_TAR_NAME" | awk '{print $1}')"
if [ "$ACTUAL_BASE_SHA256" != "$BASE_EXPECTED_SHA256" ]; then
    echo "Base tarball SHA-256 mismatch: expected=$BASE_EXPECTED_SHA256 actual=$ACTUAL_BASE_SHA256" >&2
    exit 1
fi

SHA_LINE_CHECK="$(grep -E "^${BASE_EXPECTED_SHA256}[[:space:]]+\*?${BASE_TAR_NAME}$" "$STAGE_DIR/SHA256SUMS" || true)"
if [ -z "$SHA_LINE_CHECK" ]; then
    echo "SHA256SUMS does not list expected digest for $BASE_TAR_NAME" >&2
    exit 1
fi
echo "[verify] Canonical base verified: bytes=$ACTUAL_BASE_BYTES sha256=$ACTUAL_BASE_SHA256 fpr=$CANONICAL_SIGNING_FPR"

echo "[inspect] Inspecting Canonical base tarball structure..."
BASE_INSPECT_JSON="$(inspect_tar_archive "$STAGE_DIR/$BASE_TAR_NAME")"
echo "[inspect] $BASE_INSPECT_JSON"

BASE_PKG_LIST="$WORK_DIR/base-packages.json"
python3 - "$STAGE_DIR/$BASE_TAR_NAME" "$BASE_PKG_LIST" <<'PY'
import json
import sys
import tarfile

with tarfile.open(sys.argv[1], "r:*") as tf:
    member = next((m for m in tf.getmembers() if m.name.lstrip("./") == "var/lib/dpkg/status"), None)
    if member is None:
        raise SystemExit("missing var/lib/dpkg/status")
    text = tf.extractfile(member).read().decode("utf-8", "replace")

pkgs = []
for stanza in text.strip().split("\n\n"):
    fields = {}
    for line in stanza.splitlines():
        if ":" in line and not line[0].isspace():
            k, v = line.split(":", 1)
            fields[k.strip()] = v.strip()
    if "Package" in fields and "install ok installed" in fields.get("Status", ""):
        pkgs.append({
            "package": fields["Package"],
            "version": fields.get("Version", ""),
            "architecture": fields.get("Architecture", ""),
        })
pkgs.sort(key=lambda x: x["package"])
with open(sys.argv[2], "w", encoding="utf-8") as fh:
    json.dump(pkgs, fh, indent=2)
print(f"base_package_count={len(pkgs)}")
PY

echo "[extract] Extracting Canonical base into $ROOTFS_DIR..."
tar --numeric-owner --acls --xattrs --xattrs-include='*' -xzpf "$STAGE_DIR/$BASE_TAR_NAME" -C "$ROOTFS_DIR"

if [ "$NEED_QEMU" -eq 1 ]; then
    cp /usr/bin/qemu-aarch64-static "$ROOTFS_DIR/usr/bin/qemu-aarch64-static"
    chmod 0755 "$ROOTFS_DIR/usr/bin/qemu-aarch64-static"
fi

cat > "$ROOTFS_DIR/usr/sbin/policy-rc.d" <<'EOF'
#!/bin/sh
exit 101
EOF
chmod 0755 "$ROOTFS_DIR/usr/sbin/policy-rc.d"

# Ensure DNS inside chroot during build only.
cp -L /etc/resolv.conf "$ROOTFS_DIR/etc/resolv.conf"

write_ubuntu_sources() {
    local uri="$1"
    rm -f "$ROOTFS_DIR/etc/apt/sources.list"
    mkdir -p "$ROOTFS_DIR/etc/apt/sources.list.d"
    cat > "$ROOTFS_DIR/etc/apt/sources.list.d/ubuntu.sources" <<EOF
Types: deb
URIs: $uri
Suites: noble noble-updates noble-security
Components: main restricted universe multiverse
Architectures: arm64
Signed-By: $ARCHIVE_KEYRING_PATH
EOF
    chmod 0644 "$ROOTFS_DIR/etc/apt/sources.list.d/ubuntu.sources"
}

write_ubuntu_sources "$APT_MIRROR"

mkdir -p "$ROOTFS_DIR/tmp" "$ROOTFS_DIR/var/tmp"
chmod 1777 "$ROOTFS_DIR/tmp" "$ROOTFS_DIR/var/tmp"

mount -t proc proc "$ROOTFS_DIR/proc"
mount -t sysfs sysfs "$ROOTFS_DIR/sys"
mkdir -p "$ROOTFS_DIR/dev"
mount -t tmpfs -o mode=0755 tmpfs "$ROOTFS_DIR/dev"
mknod -m 0666 "$ROOTFS_DIR/dev/null" c 1 3
mknod -m 0666 "$ROOTFS_DIR/dev/zero" c 1 5
mknod -m 0666 "$ROOTFS_DIR/dev/full" c 1 7
mknod -m 0666 "$ROOTFS_DIR/dev/random" c 1 8
mknod -m 0666 "$ROOTFS_DIR/dev/urandom" c 1 9
mknod -m 0666 "$ROOTFS_DIR/dev/tty" c 5 0
ln -sf /proc/self/fd "$ROOTFS_DIR/dev/fd"
ln -sf /proc/self/fd/0 "$ROOTFS_DIR/dev/stdin"
ln -sf /proc/self/fd/1 "$ROOTFS_DIR/dev/stdout"
ln -sf /proc/self/fd/2 "$ROOTFS_DIR/dev/stderr"
mkdir -p "$ROOTFS_DIR/dev/pts"
mount -t devpts -o newinstance,ptmxmode=0666 devpts "$ROOTFS_DIR/dev/pts"
ln -sf pts/ptmx "$ROOTFS_DIR/dev/ptmx"

echo "[apt] Installing systemd-sysv and core runtime packages via signed APT..."
DERIVED_PACKAGES=(
    systemd
    systemd-sysv
    dbus
    udev
    ca-certificates
    sudo
    iproute2
    iputils-ping
    kmod
    procps
    locales
    tzdata
    passwd
    login
)

chroot "$ROOTFS_DIR" /usr/bin/env -i \
    PATH=/usr/sbin:/usr/bin:/sbin:/bin \
    DEBIAN_FRONTEND=noninteractive \
    LANG=C.UTF-8 \
    /bin/sh -euxc "
        apt-get update \
            -o Acquire::AllowInsecureRepositories=false \
            -o Acquire::AllowDowngradeToInsecureRepositories=false \
            -o APT::Update::Error-Mode=any
        apt-get install -y --no-install-recommends \
            -o APT::Get::AllowUnauthenticated=false \
            -o Acquire::AllowInsecureRepositories=false \
            -o Acquire::AllowDowngradeToInsecureRepositories=false \
            ${DERIVED_PACKAGES[*]}
        locale-gen en_US.UTF-8
        dpkg --audit
    "

# Always write canonical official Ubuntu ports URI inside the published rootfs.
write_ubuntu_sources "$OFFICIAL_PORTS_URI"

echo "[hygiene] Removing default UID 1000 ubuntu user, masking unneeded units, cleaning caches..."
chroot "$ROOTFS_DIR" /usr/bin/env -i PATH=/usr/sbin:/usr/bin:/sbin:/bin /bin/sh -euxc "
    if id -u ubuntu >/dev/null 2>&1; then
        userdel -r ubuntu || userdel ubuntu || true
    fi
    if getent group ubuntu >/dev/null 2>&1; then
        groupdel ubuntu || true
    fi
    ln -sf /dev/null /etc/systemd/system/systemd-journald-audit.socket
    ln -sf /dev/null /etc/systemd/system/systemd-networkd-wait-online.service
    apt-get clean
    dpkg-query -W -f='\${Package}\t\${Version}\t\${Architecture}\n' > /tmp/derived-packages.tsv
"

FINAL_PKGS_JSON="$WORK_DIR/derived-packages.json"
python3 - "$ROOTFS_DIR/tmp/derived-packages.tsv" "$FINAL_PKGS_JSON" <<'PY'
import json
import sys

pkgs = []
with open(sys.argv[1], "r", encoding="utf-8") as fh:
    for line in fh:
        line = line.rstrip("\n")
        if not line:
            continue
        pkg, ver, arch = line.split("\t", 2)
        pkgs.append({"package": pkg, "version": ver, "architecture": arch})
pkgs.sort(key=lambda x: x["package"])
with open(sys.argv[2], "w", encoding="utf-8") as fh:
    json.dump(pkgs, fh, indent=2)
print(f"derived_package_count={len(pkgs)}")
PY

umount -lf "$ROOTFS_DIR/dev/pts"
umount -lf "$ROOTFS_DIR/dev"
umount -lf "$ROOTFS_DIR/proc"
umount -lf "$ROOTFS_DIR/sys"

rm -f "$ROOTFS_DIR/usr/sbin/policy-rc.d"
rm -f "$ROOTFS_DIR/usr/bin/qemu-aarch64-static"
rm -f "$ROOTFS_DIR/etc/resolv.conf"
: > "$ROOTFS_DIR/etc/machine-id"
chmod 0444 "$ROOTFS_DIR/etc/machine-id"
rm -f "$ROOTFS_DIR/var/lib/dbus/machine-id"
rm -f "$ROOTFS_DIR/etc/ssh/ssh_host_"*
rm -rf "$ROOTFS_DIR/var/lib/apt/lists/"*
rm -rf "$ROOTFS_DIR/var/cache/apt/archives/"*.deb "$ROOTFS_DIR/var/cache/apt/archives/partial"
rm -rf "$ROOTFS_DIR/tmp/"* "$ROOTFS_DIR/var/tmp/"*
rm -f "$ROOTFS_DIR/var/log/"*.log "$ROOTFS_DIR/var/log/apt/"* 2>/dev/null || true

# Verify derived rootfs invariants before packing.
[ -L "$ROOTFS_DIR/bin" ] && [ -L "$ROOTFS_DIR/lib" ] && [ -L "$ROOTFS_DIR/sbin" ] || { echo "usrmerge check failed" >&2; exit 1; }
[ -L "$ROOTFS_DIR/sbin/init" ] || [ -x "$ROOTFS_DIR/sbin/init" ] || { echo "missing /sbin/init" >&2; exit 1; }
[ -f "$ROOTFS_DIR/usr/lib/systemd/systemd" ] || [ -f "$ROOTFS_DIR/lib/systemd/systemd" ] || { echo "missing systemd binary" >&2; exit 1; }
[ -f "$ROOTFS_DIR/usr/lib/systemd/system/dbus.service" ] || [ -f "$ROOTFS_DIR/lib/systemd/system/dbus.service" ] || { echo "missing dbus.service" >&2; exit 1; }
[ -s "$ROOTFS_DIR/etc/ssl/certs/ca-certificates.crt" ] || { echo "missing ca-certificates.crt" >&2; exit 1; }
[ -s "$ROOTFS_DIR/usr/share/keyrings/ubuntu-archive-keyring.gpg" ] || { echo "missing ubuntu-archive-keyring.gpg" >&2; exit 1; }
if grep -RqsE 'deb\.debian\.org|security\.debian\.org|trusted=yes|AllowInsecure' "$ROOTFS_DIR/etc/apt"; then
    echo "Forbidden Debian or insecure APT directive detected in rootfs" >&2
    exit 1
fi
if [ -x "$ROOTFS_DIR/usr/bin/curl" ]; then
    echo "Unexpected preinstalled curl detected (reserved for device online APT check)" >&2
    exit 1
fi

mkdir -p "$(dirname "$OUTPUT_TAR")"
TMP_OUT="${OUTPUT_TAR}.part"
echo "[pack] Packing deterministic rootfs tarball -> $OUTPUT_TAR..."
tar \
    --numeric-owner \
    --acls \
    --xattrs \
    --xattrs-include='*' \
    --sort=name \
    --mtime="$DETERMINISTIC_MTIME" \
    -C "$ROOTFS_DIR" \
    -cf - . | gzip -n -9 > "$TMP_OUT"
mv -f "$TMP_OUT" "$OUTPUT_TAR"

OUT_BYTES="$(stat -c '%s' "$OUTPUT_TAR")"
OUT_SHA256="$(sha256sum "$OUTPUT_TAR" | awk '{print $1}')"
echo "[done] Derived rootfs: bytes=$OUT_BYTES sha256=$OUT_SHA256"

if [ -n "$LOCK_OUT" ]; then
    mkdir -p "$(dirname "$LOCK_OUT")"
    python3 - "$LOCK_OUT" "$BASE_TAR_NAME" "$BASE_EXPECTED_BYTES" "$BASE_EXPECTED_SHA256" "$CANONICAL_SIGNING_FPR" "$OFFICIAL_PORTS_URI" "$(basename "$OUTPUT_TAR")" "$OUT_BYTES" "$OUT_SHA256" "$BASE_INSPECT_JSON" "$BASE_PKG_LIST" "$FINAL_PKGS_JSON" "${DERIVED_PACKAGES[@]}" <<'PY'
import json
import sys

(
    lock_path,
    base_name,
    base_bytes,
    base_sha256,
    signing_fpr,
    ports_uri,
    out_name,
    out_bytes,
    out_sha256,
    base_inspect_raw,
    base_pkgs_path,
    final_pkgs_path,
) = sys.argv[1:13]
requested_packages = sys.argv[13:]

with open(base_pkgs_path, "r", encoding="utf-8") as fh:
    base_pkgs = json.load(fh)
with open(final_pkgs_path, "r", encoding="utf-8") as fh:
    final_pkgs = json.load(fh)

lock = {
    "schema_version": 1,
    "distro_id": "ubuntu",
    "version": "24.04",
    "codename": "noble",
    "architecture": "aarch64",
    "upstream_canonical_base": {
        "file_name": base_name,
        "url": "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz",
        "sha256": base_sha256,
        "size_bytes": int(base_bytes),
        "gpg_signing_key_fpr": signing_fpr,
        "inspection": json.loads(base_inspect_raw),
        "package_count": len(base_pkgs),
        "packages": base_pkgs,
    },
    "derivation": {
        "method": "signed-apt-arm64-chroot",
        "apt_uri": ports_uri,
        "suites": ["noble", "noble-updates", "noble-security"],
        "components": ["main", "restricted", "universe", "multiverse"],
        "signed_by": "/usr/share/keyrings/ubuntu-archive-keyring.gpg",
        "requested_packages": requested_packages,
        "masked_units": [
            "systemd-journald-audit.socket",
            "systemd-networkd-wait-online.service",
        ],
        "removed_default_users": ["ubuntu"],
        "archive_format": "tar.gz",
        "deterministic_mtime": "UTC 2026-09-08 00:24:24",
    },
    "derived_rootfs": {
        "file_name": out_name,
        "sha256": out_sha256,
        "size_bytes": int(out_bytes),
        "package_count": len(final_pkgs),
        "packages": final_pkgs,
    },
}
with open(lock_path, "w", encoding="utf-8", newline="\n") as fh:
    json.dump(lock, fh, indent=2)
    fh.write("\n")
PY
    echo "[lock] Wrote lock manifest -> $LOCK_OUT"
fi
