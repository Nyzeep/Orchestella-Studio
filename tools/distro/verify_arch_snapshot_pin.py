#!/usr/bin/env python3
"""Verify the frozen Arch Linux ARM Generic AArch64 archive and its detached signature."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import subprocess
import tarfile
import tempfile
from collections import Counter
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import BinaryIO


@dataclass(frozen=True)
class SnapshotPin:
    file_name: str
    size_bytes: int
    sha256: str
    signature_sha256: str
    keyring_sha256: str
    signer_fingerprint: str
    upstream_signed_on: str


SNAPSHOT_ID = "2026-10"
ARCH_PIN = SnapshotPin(
    file_name="ArchLinuxARM-aarch64-latest.tar.gz",
    size_bytes=829_367_415,
    sha256="42a4eeaa038994ffd31fa173256ef2f0ef511358eeb41b9ea1f8626391b9b319",
    signature_sha256="0157d8cd6261c85205931c766b754d6d56112b28800666fb64add1de192ebe11",
    keyring_sha256="50a08f82ce3cd524a552da4bfa37f3e04b2c9da468e2fce5783474b58a34c518",
    signer_fingerprint="68B3537F39A313B3E574D06777193F152BDBE6A6",
    upstream_signed_on="2026-08-05",
)
DOWNLOADS = "https://archlinuxarm.org/about/downloads"
PACKAGE_SIGNING = "https://archlinuxarm.org/about/package-signing"
ROOTFS_MIRROR = "https://ca.us.mirror.archlinuxarm.org/os/"
KEYRING_SOURCE = (
    "https://raw.githubusercontent.com/archlinuxarm/archlinuxarm-keyring/"
    "91e6b11698f8df66042d56aaa56fbe9c9263847d/archlinuxarm.gpg"
)
FROZEN_ARTIFACT = "https://github.com/Nyzeep/Orchestella-Studio/releases/download/distro-catalog-v1/"
SNAPSHOT_VERIFIED_ON = "2026-11-30"
MAX_SIDECAR_BYTES = 128 * 1024


def _read_pinned_sidecar(path: Path, expected_sha256: str, label: str) -> bytes:
    with path.open("rb") as stream:
        data = stream.read(MAX_SIDECAR_BYTES + 1)
    if len(data) > MAX_SIDECAR_BYTES or hashlib.sha256(data).hexdigest() != expected_sha256:
        raise ValueError(f"{label} does not match the frozen SHA-256")
    return data


def _utc_date(timestamp: str) -> str | None:
    return datetime.fromtimestamp(int(timestamp), timezone.utc).date().isoformat() if timestamp else None


def _verify_signature(archive: BinaryIO, signature: bytes, keyring: bytes, pin: SnapshotPin) -> dict:
    gpg = shutil.which("gpg")
    if not gpg:
        raise RuntimeError("GnuPG (gpg) is required")
    with tempfile.TemporaryDirectory(prefix="orchestella-arch-pgp-") as directory:
        home = Path(directory)
        keyring_path = home / "release-keyring.gpg"
        keyring_path.write_bytes(keyring)
        signature_path = home / "archive.sig"
        signature_path.write_bytes(signature)
        command = [
            gpg, "--no-options", "--homedir", ".", "--batch", "--no-tty",
            "--no-auto-key-retrieve", "--no-auto-key-import", "--disable-dirmngr",
        ]
        imported = subprocess.run(command + ["--import", keyring_path.name], cwd=home, capture_output=True)
        if imported.returncode:
            raise ValueError("Unable to import the frozen Arch Linux ARM keyring")

        checked = subprocess.run(
            command + ["--status-fd", "1", "--verify", signature_path.name, "-"],
            cwd=home, stdin=archive, capture_output=True, encoding="utf-8", errors="replace",
        )
        status_rows = [
            line.removeprefix("[GNUPG:] ").split()
            for line in checked.stdout.splitlines()
            if line.startswith("[GNUPG:] ")
        ]
        states = {row[0] for row in status_rows}
        rejected_states = {"BADSIG", "ERRSIG", "EXPSIG", "EXPKEYSIG", "REVKEYSIG", "KEYREVOKED",
                           "KEYEXPIRED", "SIGEXPIRED", "NO_PUBKEY", "NODATA"}
        valid = [row for row in status_rows if row[:1] == ["VALIDSIG"]]
        if checked.returncode or "GOODSIG" not in states or len(valid) != 1 or states & rejected_states:
            raise ValueError(f"Detached PGP signature verification failed ({', '.join(sorted(states))})")
        # VALIDSIG supplies the actual signing key followed by its associated primary key.
        result = valid[0]
        if len(result) != 11 or result[10] != pin.signer_fingerprint:
            raise ValueError("Detached PGP signature does not use the pinned primary fingerprint")
        signed_on = _utc_date(result[3])
        if signed_on != pin.upstream_signed_on or result[2] != signed_on:
            raise ValueError("Detached PGP signature does not match the frozen signing date")

        listed = subprocess.run(
            command + ["--with-colons", "--fixed-list-mode", "--list-keys", pin.signer_fingerprint],
            cwd=home, capture_output=True, encoding="utf-8", errors="replace",
        )
        records = [line.split(":") for line in listed.stdout.splitlines()]
        lifetimes = {
            following[9]: _utc_date(current[6])
            for current, following in zip(records, records[1:])
            if current[0] in ("pub", "sub") and following[0] == "fpr"
        }
        if listed.returncode or not {pin.signer_fingerprint, result[1]} <= lifetimes.keys():
            raise ValueError("Unable to read the frozen primary and signing key lifetimes")

    return {
        "verified": True,
        "verified_fingerprint": pin.signer_fingerprint,
        "signing_fingerprint": result[1],
        "signature_created_on": signed_on,
        "signature_sha256": pin.signature_sha256,
        "signature_expires_at_utc": _utc_date(result[4]) if result[4] != "0" else None,
        "signer_key_expires_at_utc": lifetimes[result[1]],
        "primary_key_expires_at_utc": lifetimes[pin.signer_fingerprint],
        "keyring_sha256": pin.keyring_sha256,
        "signing_identity_source_url": DOWNLOADS,
        "keyring_source_url": KEYRING_SOURCE,
        "signature_discovery_url": f"{ROOTFS_MIRROR}{pin.file_name}.sig",
    }


def _read_member(archive: tarfile.TarFile, member: tarfile.TarInfo, prefix: int | None = None) -> bytes:
    if not member.isfile() or (prefix is None and member.size > 1024 * 1024):
        raise ValueError(f"Unexpected archive metadata entry: {member.name}")
    with archive.extractfile(member) as data:
        return data.read() if prefix is None else data.read(prefix)


def _pacman_policy(data: str) -> tuple[dict[str, str], list[str]]:
    options: dict[str, str] = {}
    repos = []
    section = ""
    for line in data.splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        if line.startswith("[") and line.endswith("]"):
            section = line[1:-1]
            if section != "options":
                repos.append(section)
            continue
        key, _, value = line.partition("=")
        key = key.strip()
        if key.startswith("DisableSandbox") or key == "XferCommand":
            raise ValueError("Arch snapshot disables or bypasses the default pacman download sandbox")
        if section == "options":
            options[key] = value.strip()
        elif key == "SigLevel":
            raise ValueError("Arch snapshot overrides the global repository signature policy")

    expected = {
        "Architecture": "aarch64",
        "DownloadUser": "alpm",
        "SigLevel": "Required DatabaseOptional",
        "LocalFileSigLevel": "Optional",
    }
    if any(options.get(key) != value for key, value in expected.items()) or "core" not in repos:
        raise ValueError("Arch snapshot does not preserve the default AArch64 pacman signing and download policy")
    return options, repos


def _inspect_rootfs(stream: BinaryIO) -> dict:
    package_versions: dict[str, str] = {}
    recorded_validation: Counter[str] = Counter()
    texts: dict[str, str] = {}
    entries: dict[str, tarfile.TarInfo] = {}
    file_types: Counter[bytes] = Counter()
    pax_attributes: set[str] = set()
    file_bytes = aligned_file_bytes = 0
    text_files = {"etc/pacman.conf", "etc/pacman.d/mirrorlist", "etc/passwd", "usr/lib/os-release"}
    required_entries = {
        "etc/machine-id", "usr/bin/init", "usr/bin/pacman", "usr/lib/systemd/systemd",
        "usr/share/pacman/keyrings/archlinuxarm.gpg",
    }
    with tarfile.open(fileobj=stream, mode="r|gz", bufsize=1024 * 1024) as archive:
        for member in archive:
            name = member.name.removeprefix("./")
            file_types[member.type] += 1
            pax_attributes.update(member.pax_headers)
            if member.isfile():
                file_bytes += member.size
                aligned_file_bytes += ((member.size + 4095) // 4096) * 4096
            if name in text_files:
                texts[name] = _read_member(archive, member).decode("utf-8")
            if name in required_entries:
                entries[name] = member
            if name in {"usr/bin/pacman", "usr/lib/systemd/systemd"}:
                header = _read_member(archive, member, 20)
                if header[:6] != b"\x7fELF\x02\x01" or header[18:20] != b"\xb7\x00":
                    raise ValueError(f"Arch snapshot executable is not AArch64: {name}")
            if name.startswith("var/lib/pacman/local/") and name.endswith("/desc"):
                description = _read_member(archive, member).decode("utf-8")
                fields = dict(field.split("\n", 1) for field in description.strip().split("\n\n") if "\n" in field)
                package_versions[fields["%NAME%"]] = fields["%VERSION%"]
                recorded_validation[fields.get("%VALIDATION%", "unspecified")] += 1

    if text_files - texts.keys() or required_entries - entries.keys():
        raise ValueError("Arch snapshot is missing required Generic AArch64 archive entries")
    if "ID=archarm" not in texts["usr/lib/os-release"].splitlines():
        raise ValueError("Archive is not Arch Linux ARM")
    if not entries["etc/machine-id"].isfile() or entries["etc/machine-id"].size != 0:
        raise ValueError("Arch snapshot must start with an empty machine ID")
    if not entries["usr/bin/init"].issym() or entries["usr/bin/init"].linkname != "../lib/systemd/systemd":
        raise ValueError("Arch snapshot does not use its native systemd init")
    official_keyring = entries["usr/share/pacman/keyrings/archlinuxarm.gpg"]
    if not official_keyring.isfile() or official_keyring.size == 0:
        raise ValueError("Arch snapshot lacks the embedded Arch Linux ARM package keyring")
    alpm = [line.split(":") for line in texts["etc/passwd"].splitlines() if line.startswith("alpm:")]
    if len(alpm) != 1 or len(alpm[0]) != 7 or int(alpm[0][2]) <= 0 or int(alpm[0][3]) <= 0:
        raise ValueError("Arch snapshot lacks the unprivileged alpm download account")
    policy, repos = _pacman_policy(texts["etc/pacman.conf"])
    package_manifest = "".join(f"{name}={version}\n" for name, version in sorted(package_versions.items()))
    required_packages = {"pacman", "systemd", "archlinuxarm-keyring"}
    if required_packages - package_versions.keys():
        raise ValueError("Arch snapshot lacks required installed package records")

    return {
        "entry_count": sum(file_types.values()),
        "file_payload_bytes": file_bytes,
        "file_payload_aligned_4k_bytes": aligned_file_bytes,
        "hardlink_count": file_types[tarfile.LNKTYPE],
        "symlink_count": file_types[tarfile.SYMTYPE],
        "has_extended_attributes": any(".xattr." in item for item in pax_attributes),
        "has_acls": any(".acl." in item for item in pax_attributes),
        "package_versions": {name: package_versions[name] for name in sorted(required_packages)},
        "installed_package_count": len(package_versions),
        "installed_package_manifest_sha256": hashlib.sha256(package_manifest.encode("utf-8")).hexdigest(),
        "installed_package_validation_records": dict(sorted(recorded_validation.items())),
        "download_user": policy["DownloadUser"],
        "alpm_uid": int(alpm[0][2]),
        "alpm_gid": int(alpm[0][3]),
        "signature_policy": policy["SigLevel"],
        "local_file_signature_policy": policy["LocalFileSigLevel"],
        "enabled_repositories": repos,
        "archive_mirror_servers": [
            line.partition("=")[2].strip()
            for line in texts["etc/pacman.d/mirrorlist"].splitlines()
            if line.lstrip().startswith("Server =")
        ],
    }


def verify_snapshot(tarball: Path, signature: Path, keyring: Path, *, pin: SnapshotPin = ARCH_PIN) -> dict:
    signature_data = _read_pinned_sidecar(signature, pin.signature_sha256, "Detached signature")
    keyring_data = _read_pinned_sidecar(keyring, pin.keyring_sha256, "Release keyring")
    with tarball.open("rb") as archive:
        before = os.fstat(archive.fileno())
        if before.st_size != pin.size_bytes:
            raise ValueError("Arch snapshot size does not match the frozen archive")
        if hashlib.file_digest(archive, "sha256").hexdigest() != pin.sha256:
            raise ValueError("Arch snapshot does not match the frozen SHA-256")
        archive.seek(0)
        verified = _verify_signature(archive, signature_data, keyring_data, pin)
        archive.seek(0)
        inspected = _inspect_rootfs(archive)
        after = os.fstat(archive.fileno())
        if (before.st_size, before.st_mtime_ns) != (after.st_size, after.st_mtime_ns):
            raise ValueError("Arch snapshot changed while it was being verified")

    return {
        "schema_version": 1,
        "distro_id": "arch",
        "snapshot_id": SNAPSHOT_ID,
        "architecture": "aarch64",
        "first_verified_on": SNAPSHOT_VERIFIED_ON,
        "artifact": {
            "file_name": pin.file_name,
            "size_bytes": pin.size_bytes,
            "sha256": pin.sha256,
            "frozen_url": f"{FROZEN_ARTIFACT}{pin.file_name}",
            "upstream_discovery_url": f"{ROOTFS_MIRROR}{pin.file_name}",
        },
        "pgp_verification": verified,
        "rootfs_inspection": inspected,
        "repositories": {
            "source": "https://ca.us.mirror.archlinuxarm.org/$arch/$repo",
            "kind": "rolling",
            "package_signing_policy_url": PACKAGE_SIGNING,
            "database_signatures_required": False,
        },
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tarball", type=Path, required=True, help="Frozen Generic AArch64 archive")
    parser.add_argument("--signature", type=Path, required=True, help="Matching upstream detached signature")
    parser.add_argument("--keyring", type=Path, required=True, help="Frozen official Arch Linux ARM public keyring")
    output = parser.add_mutually_exclusive_group()
    output.add_argument("--write-lock", type=Path, help="Write the deterministic verification record")
    output.add_argument("--check-lock", type=Path, help="Compare with a previously frozen verification record")
    args = parser.parse_args()
    try:
        record = verify_snapshot(args.tarball, args.signature, args.keyring)
        rendered = json.dumps(record, indent=2) + "\n"
        if args.check_lock and json.loads(args.check_lock.read_text(encoding="utf-8")) != record:
            raise ValueError("Arch snapshot verification record differs from the frozen lock")
        if args.write_lock:
            if args.write_lock.resolve() in {path.resolve() for path in (args.tarball, args.signature, args.keyring)}:
                raise ValueError("Output lock cannot replace one of the verification inputs")
            with tempfile.NamedTemporaryFile(dir=args.write_lock.parent, delete=False) as output_file:
                temporary = Path(output_file.name)
                output_file.write(rendered.encode("utf-8"))
            try:
                temporary.replace(args.write_lock)
            finally:
                temporary.unlink(missing_ok=True)
        print(rendered, end="")
    except (OSError, ValueError, RuntimeError, tarfile.TarError) as error:
        parser.exit(1, f"Arch snapshot verification failed: {error}\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
