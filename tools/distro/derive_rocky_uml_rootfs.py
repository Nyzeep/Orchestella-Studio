#!/usr/bin/env python3
"""Derive the Rocky 9.9 UML systemd seed offline from the frozen OCI base and RPMs.

Run as root in a disposable Linux build environment with GNU tar, gzip, GnuPG
and ARM64 binfmt support when cross-building. The RPM cache must contain the
files listed in the lock's derivation, obtainable from its BaseOS repository.
Invoke the script under unshare --mount --pid --net --fork.
The lock pins the published bytes and the complete installed NEVRA list.
RPM records transaction time in its database, so rebuilds verify package and
repository identity without claiming that the new archive has the same bytes.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import stat
import subprocess
import sys
import tarfile
import tempfile
from pathlib import Path

import oci_rootfs as oci
import verify_rpm_rootfs_pin as verifier

NEVRA_QUERY = "%{NAME}-%{EPOCHNUM}:%{VERSION}-%{RELEASE}.%{ARCH}\\n"
RELEASE_KEY = "/etc/pki/rpm-gpg/RPM-GPG-KEY-Rocky-9"


def _guest(root: Path, *command: str) -> str:
    result = subprocess.run(
        ["chroot", str(root), "/usr/bin/env", "-i", "PATH=/usr/sbin:/usr/bin", "LANG=C", "LC_ALL=C",
         "TZ=UTC", "SYSTEMD_OFFLINE=1", *command],
        stdout=subprocess.PIPE, text=True, check=True,
    )
    return result.stdout


def _check_input(path: Path, expected: dict) -> None:
    if path.stat().st_size != expected["size_bytes"] or oci.sha256_file(path) != expected["sha256"]:
        raise oci.OciError("DERIVATION_INPUT_MISMATCH", path.name)


def require_rpm_signature(checksig_output: str, key_id: str) -> None:
    signatures = re.findall(r"(?im)^\s*Header V4 RSA/SHA256 Signature, key ID ([0-9a-f]{8}): OK\s*$",
                            checksig_output)
    if ([value.lower() for value in signatures] != [key_id]
            or "Header SHA256 digest: OK" not in checksig_output
            or "Payload SHA256 digest: OK" not in checksig_output):
        raise oci.OciError("ROCKY_RPM_SIGNATURE_MISSING_OR_UNTRUSTED", key_id)


def _install_rpms(root: Path, rpm_cache: Path, recipe: dict) -> None:
    trusted = oci.key_fingerprints((root / RELEASE_KEY.lstrip("/")).read_bytes(), RELEASE_KEY)
    if trusted["primary_fingerprints"] != [recipe["rpm_signing_fingerprint"]]:
        raise oci.OciError("ROCKY_BASE_RELEASE_KEY_MISMATCH", RELEASE_KEY)

    trusted_db = "/var/tmp/orchestella-rpm-key-db"
    _guest(root, "/usr/bin/rpmkeys", "--dbpath", trusted_db, "--import", RELEASE_KEY)
    staging = "/var/tmp/orchestella-rpms"
    (root / staging.lstrip("/")).mkdir()
    rpm_files = []
    for package in recipe["resolved_packages"]:
        file_name = package["file_name"]
        target = f"{staging}/{file_name}"
        staged = root / target.lstrip("/")
        shutil.copyfile(rpm_cache / file_name, staged)
        _check_input(staged, package)
        checksig = _guest(root, "/usr/bin/rpmkeys", "--dbpath", trusted_db, "--checksig", "--verbose", target)
        require_rpm_signature(checksig, recipe["rpm_signing_key_id"])
        if _guest(root, "/usr/bin/rpm", "-qp", "--qf", NEVRA_QUERY, target).strip() != package["nevra"]:
            raise oci.OciError("ROCKY_RPM_NEVRA_MISMATCH", file_name)
        rpm_files.append(target)

    print(_guest(root, "/usr/bin/dnf", "--noplugins", "--releasever=9", "--disablerepo=*",
                 "--setopt=install_weak_deps=False", "--setopt=localpkg_gpgcheck=1", "-y", "install", *rpm_files))
    shutil.rmtree(root / staging.lstrip("/"))
    shutil.rmtree(root / trusted_db.lstrip("/"))


def _prepare_archive(root: Path) -> None:
    if not (root / "usr/sbin/init").is_symlink() or not os.access(root / "usr/lib/systemd/systemd", os.X_OK):
        raise oci.OciError("INIT_MISSING", "/sbin/init")
    machine_id = root / "etc/machine-id"
    machine_id.unlink(missing_ok=True)
    machine_id.write_bytes(b"")
    machine_id.chmod(0o444)
    wal = root / "var/lib/rpm/rpmdb.sqlite-wal"
    if wal.exists() and wal.stat().st_size:
        raise oci.OciError("RPMDB_UNCHECKPOINTED", wal.name)
    path_patterns = (
        "etc/resolv.conf", "var/lib/systemd/random-seed", "var/lib/dbus/machine-id",
        "var/lib/dnf/history.sqlite*", "var/log/dnf*.log", "var/log/hawkey.log",
        "var/lib/rpm/rpmdb.sqlite-wal", "var/lib/rpm/rpmdb.sqlite-shm", "var/lib/rpm/.rpm.lock",
        "var/cache/ldconfig/aux-cache",
    )
    for pattern in path_patterns:
        for path in root.glob(pattern):
            path.unlink()
    dnf_cache = root / "var/cache/dnf"
    shutil.rmtree(dnf_cache, ignore_errors=False)
    dnf_cache.mkdir(mode=0o755)


def _pack(root: Path, output: Path, mtime_limit: str) -> None:
    command = [
        "tar", "--format=pax", "--numeric-owner", "--acls", "--xattrs", "--xattrs-include=*",
        "--sort=name", "--pax-option=exthdr.name=%d/PaxHeaders/%f,delete=atime,delete=ctime",
        f"--mtime={mtime_limit}", "--clamp-mtime", "-C", str(root), "-cf", "-", ".",
    ]
    with output.open("wb") as destination, subprocess.Popen(command, stdout=subprocess.PIPE) as archive:
        with archive.stdout as stream:
            subprocess.run(["gzip", "-n", "-9"], stdin=stream, stdout=destination, check=True)
        if archive.wait():
            raise oci.OciError("ROCKY_TAR_BUILD_FAILED")


def _derive(base: Path, rpm_cache: Path, output: Path, lock: dict) -> dict:
    recipe = verifier.rocky_derivation(lock)
    _check_input(base, recipe["base_artifact"])
    work = Path(tempfile.mkdtemp(prefix="orchestella-rocky-"))
    root = work / "rootfs"
    root.mkdir(mode=0o755)
    mounted = []
    try:
        subprocess.run(
            ["tar", "--numeric-owner", "--acls", "--xattrs", "--xattrs-include=*", "-xzpf", str(base), "-C", str(root)],
            check=True,
        )
        for point, kind, options in (("proc", "proc", "ro"), ("sys", "sysfs", "ro"), ("dev", "tmpfs", "mode=0755")):
            target = root / point
            target.mkdir(exist_ok=True)
            subprocess.run(["mount", "-t", kind, "-o", options, kind, str(target)], check=True)
            mounted.append(target)
        for device, minor in (("null", 3), ("zero", 5), ("full", 7), ("random", 8), ("urandom", 9)):
            path = root / "dev" / device
            os.mknod(path, stat.S_IFCHR | 0o666, os.makedev(1, minor))
            path.chmod(0o666)
        (root / "dev/fd").symlink_to("/proc/self/fd")
        _install_rpms(root, rpm_cache, recipe)
        while mounted:
            subprocess.run(["umount", str(mounted[-1])], check=True)
            mounted.pop()
        _prepare_archive(root)
        output.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=output.parent, prefix=".rocky-rootfs-") as directory:
            temporary = Path(directory) / output.name
            _pack(root, temporary, recipe["tar_mtime_limit"])
            inspection = oci.inspect_rootfs(temporary)
            frozen = lock["rootfs_inspection"]
            for field in ("os_release", "init_mode", "repositories", "rpm_database", "selinux", "selinux_label_count"):
                observed = inspection[field]
                declared = frozen[field]
                if isinstance(observed, dict) and isinstance(declared, dict):
                    # The frozen lock is schema 1; facts added later (rpm_database
                    # "database_path") are not part of what it promised.
                    observed = {key: value for key, value in observed.items() if key in declared}
                if observed != declared:
                    raise oci.OciError("ROCKY_DERIVATION_INSPECTION_MISMATCH", field)
            facts = oci.artifact_facts(temporary, inspection)
            os.link(temporary, output)
            return facts
    finally:
        while mounted:
            subprocess.run(["umount", str(mounted[-1])], check=True)
            mounted.pop()
        shutil.rmtree(work)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-rootfs", type=Path, required=True, help="Converted Rocky 9.9 OCI Base rootfs")
    parser.add_argument("--rpm-cache", type=Path, required=True, help="Directory holding the locked BaseOS RPMs")
    parser.add_argument("--output", type=Path, required=True, help="New tar.gz path for the rebuild")
    parser.add_argument("--lock", type=Path, default=Path(__file__).with_name("rocky-9.9-uml-arm64-rootfs.lock.json"))
    args = parser.parse_args()
    if sys.platform != "linux" or os.geteuid() != 0:
        parser.exit(1, "Rocky rootfs derivation needs a privileged Linux builder.\n")
    if os.readlink("/proc/self/ns/net") == os.readlink("/proc/1/ns/net"):
        parser.exit(1, "Use unshare --mount --pid --net --fork to isolate the offline derivation.\n")
    if args.output.exists():
        parser.exit(1, f"Output already exists: {args.output.name}\n")
    try:
        lock = json.loads(args.lock.read_text(encoding="utf-8"))
        print(json.dumps(_derive(args.base_rootfs, args.rpm_cache, args.output, lock), indent=2))
    except (oci.OciError, OSError, ValueError, tarfile.TarError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"Rocky rootfs derivation failed: {error}\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
