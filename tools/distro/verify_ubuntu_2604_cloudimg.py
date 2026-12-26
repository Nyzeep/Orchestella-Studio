#!/usr/bin/env python3
"""Offline identity, APT policy, and coexistence verifier for Ubuntu 26.04.1 LTS (resolute) cloudimg.

Never downloads network blobs, never executes guest binaries, and never mounts archives.
"""

from __future__ import annotations

import hashlib
import re
import struct
import tarfile
from pathlib import Path
from typing import Any

UBUNTU_2404_CODENAME = "noble"
UBUNTU_2204_CODENAME = "jammy"
UBUNTU_2604_CODENAME = "resolute"
EXPECTED_SIGNING_KEYRING = "/usr/share/keyrings/ubuntu-archive-keyring.gpg"
SEPARATE_R12_TRIAL_DIGESTS = frozenset(
    {
        "23f5a0462eaf2b9c30b63c8a118bd68e613d637f2347d35057f70693a4d8f935",
        "5cd9eda8ee00df3f08ac72522ee994b7d4157f9e18d4b17887231326c7ffa032",
    }
)
INSECURE_APT_RE = re.compile(
    r"(?i)(trusted\s*[:=]\s*yes|allow-insecure|allowinsecurerepositories|"
    r"allowdowngradetoinsecurerepositories|check-valid-until\s*=\s*false)"
)
NOBLE_SUITE_RE = re.compile(r"(?i)\bnoble(?:-[a-z]+)?\b")
JAMMY_SUITE_RE = re.compile(r"(?i)\bjammy(?:-[a-z]+)?\b")
RESOLUTE_SUITE_RE = re.compile(r"(?i)\bresolute(?:-[a-z]+)?\b")


def parse_ubuntu_codename(version: str | None) -> str:
    """Resolve explicit Ubuntu version/codename without silently falling back to noble."""
    if version is None:
        return UBUNTU_2404_CODENAME
    v = version.strip().lower()
    if not v or v == "latest":
        return UBUNTU_2404_CODENAME
    if v == UBUNTU_2404_CODENAME or re.fullmatch(r"24\.04(?:\.[0-9]+)?", v):
        return UBUNTU_2404_CODENAME
    if v == UBUNTU_2204_CODENAME or re.fullmatch(r"22\.04(?:\.[0-9]+)?", v):
        return UBUNTU_2204_CODENAME
    if v == UBUNTU_2604_CODENAME or re.fullmatch(r"26\.04(?:\.[0-9]+)?", v):
        return UBUNTU_2604_CODENAME
    raise ValueError(f"Unsupported Ubuntu version/codename: {version!r}")


def _sha256_file(path: Path) -> str:
    with path.open("rb") as fh:
        return hashlib.file_digest(fh, "sha256").hexdigest()


def _normalize_tar_path(name: str) -> str:
    n = name.lstrip("./")
    while "//" in n:
        n = n.replace("//", "/")
    return n.rstrip("/")


def _is_arm64_elf(data: bytes) -> bool:
    return (
        len(data) >= 20
        and data[:4] == b"\x7fELF"
        and data[4] == 2
        and data[5] == 1
        and struct.unpack("<H", data[18:20])[0] == 183
    )


def _parse_os_release(text: str) -> dict[str, str]:
    out: dict[str, str] = {}
    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        out[k.strip()] = v.strip().strip('"')
    return out


def verify_cloudimg_file(path: Path, spec: dict[str, Any]) -> dict[str, Any]:
    """Fail-closed verification of a local Ubuntu 26.04.1 cloudimg tarball against spec."""
    if path.name.endswith(".part"):
        raise ValueError(f"Refusing incomplete .part download file: {path.name}")
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"Missing or non-regular cloudimg file: {path}")
    fmt = spec.get("archive_format", "tar.xz")
    if fmt == "tar.xz" and not path.name.endswith(".tar.xz"):
        raise ValueError(f"Expected .tar.xz archive for Ubuntu 26.04.1, got: {path.name}")
    expected_size = int(spec["size_bytes"])
    actual_size = path.stat().st_size
    if actual_size != expected_size:
        raise ValueError(f"Size mismatch: expected={expected_size} actual={actual_size}")
    expected_sha = str(spec["sha256"]).lower()
    if expected_sha in SEPARATE_R12_TRIAL_DIGESTS:
        raise ValueError("Refusing R12 ext4 trial artifact digest as cloudimg digest")
    actual_sha = _sha256_file(path)
    if actual_sha != expected_sha:
        raise ValueError(f"SHA-256 mismatch: expected={expected_sha} actual={actual_sha}")
    return {
        "file_name": path.name,
        "size_bytes": actual_size,
        "sha256": actual_sha,
        "archive_format": fmt,
        "codename": spec.get("codename", UBUNTU_2604_CODENAME),
    }


def inspect_cloudimg(tar_path: Path, *, expected_codename: str = UBUNTU_2604_CODENAME) -> dict[str, Any]:
    """Inspect a tar(.xz/.gz) rootfs archive for Ubuntu 26.04.1 UML readiness invariants."""
    if not tar_path.is_file() or tar_path.is_symlink():
        raise ValueError(f"Missing or non-regular archive: {tar_path}")

    entries: dict[str, tarfile.TarInfo] = {}
    elf_checks: dict[str, bool] = {}
    os_release_text = ""
    ubuntu_sources_text = ""
    dpkg_status_valid = False
    machine_id_bytes: bytes | None = None
    passwd_text = ""
    ssh_host_keys: list[str] = []
    has_ca_bundle = False
    has_keyring = False

    with tarfile.open(tar_path, "r:*") as tf:
        for m in tf:
            n = _normalize_tar_path(m.name)
            if not n:
                continue
            entries[n] = m
            if n.startswith("etc/ssh/ssh_host_"):
                ssh_host_keys.append(n)
            elif n == "etc/ssl/certs/ca-certificates.crt" and m.isreg() and m.size > 0:
                has_ca_bundle = True
            elif n == "usr/share/keyrings/ubuntu-archive-keyring.gpg" and m.isreg() and m.size > 0:
                has_keyring = True
            elif n in ("usr/bin/tar", "usr/bin/dpkg", "usr/lib/systemd/systemd", "lib/systemd/systemd") and m.isreg():
                fh = tf.extractfile(m)
                elf_checks[n] = bool(fh and _is_arm64_elf(fh.read(64)))
            elif n in ("etc/os-release", "usr/lib/os-release") and m.isreg() and not os_release_text:
                fh = tf.extractfile(m)
                if fh:
                    os_release_text = fh.read().decode("utf-8", "replace")
            elif n == "etc/apt/sources.list.d/ubuntu.sources" and m.isreg():
                fh = tf.extractfile(m)
                if fh:
                    ubuntu_sources_text = fh.read().decode("utf-8", "replace")
            elif n == "var/lib/dpkg/status" and m.isreg():
                fh = tf.extractfile(m)
                raw = fh.read().decode("utf-8", "replace") if fh else ""
                dpkg_status_valid = ("Package: systemd-sysv" in raw and "Status: install ok installed" in raw)
            elif n == "etc/machine-id" and m.isreg():
                fh = tf.extractfile(m)
                machine_id_bytes = fh.read() if fh else b""
            elif n == "etc/passwd" and m.isreg():
                fh = tf.extractfile(m)
                if fh:
                    passwd_text = fh.read().decode("utf-8", "replace")

    def _has_init() -> bool:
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
                tm = entries.get(_normalize_tar_path(target))
                if tm is not None and tm.isreg() and (tm.mode & 0o111):
                    return True
        return False

    os_rel = _parse_os_release(os_release_text)
    codename = (os_rel.get("UBUNTU_CODENAME") or os_rel.get("VERSION_CODENAME") or "").lower()
    usrmerge = all((entries.get(d) is not None and entries[d].issym()) for d in ("bin", "lib", "sbin"))
    init_present = _has_init()
    non_comment_sources = "\n".join(
        line for line in ubuntu_sources_text.splitlines() if line.strip() and not line.strip().startswith("#")
    )
    deb822_signed_by = f"Signed-By: {EXPECTED_SIGNING_KEYRING}" in non_comment_sources
    default_ubuntu_user = any(line.startswith("ubuntu:") for line in passwd_text.splitlines())

    errors: list[str] = []
    if not usrmerge:
        errors.append("missing_usrmerge")
    if not elf_checks.get("usr/bin/tar", False):
        errors.append("tar_not_arm64_elf")
    if not elf_checks.get("usr/bin/dpkg", False):
        errors.append("dpkg_not_arm64_elf")
    if not dpkg_status_valid:
        errors.append("dpkg_status_invalid")
    if not init_present:
        errors.append("init_missing")
    if os_rel.get("ID", "").lower() != "ubuntu":
        errors.append("not_ubuntu")
    if codename != expected_codename:
        errors.append("codename_mismatch")
    if INSECURE_APT_RE.search(non_comment_sources):
        errors.append("insecure_apt_directive")
    if not deb822_signed_by:
        errors.append("missing_signed_by")
    if expected_codename == UBUNTU_2604_CODENAME:
        if NOBLE_SUITE_RE.search(non_comment_sources) or JAMMY_SUITE_RE.search(non_comment_sources):
            errors.append("noble_suite_detected")
        if not RESOLUTE_SUITE_RE.search(non_comment_sources):
            errors.append("missing_resolute_suite")
    if ssh_host_keys:
        errors.append("baked_ssh_host_key")
    if machine_id_bytes:
        errors.append("non_empty_machine_id")
    if default_ubuntu_user:
        errors.append("default_ubuntu_user_present")
    if not has_ca_bundle:
        errors.append("missing_ca_bundle")
    if not has_keyring:
        errors.append("missing_ubuntu_keyring")

    return {
        "ok": not errors,
        "errors": errors,
        "codename": codename,
        "version_id": os_rel.get("VERSION_ID", ""),
        "pretty_name": os_rel.get("PRETTY_NAME", ""),
        "usrmerge": usrmerge,
        "init_present": init_present,
        "requires_derivation": not init_present,
        "deb822_signed_by": deb822_signed_by,
        "has_ca_bundle": has_ca_bundle,
        "has_keyring": has_keyring,
        "baked_ssh_host_keys": ssh_host_keys,
    }


def check_coexistence(lock_2404: dict[str, Any], lock_2604: dict[str, Any]) -> None:
    """Assert Ubuntu 24.04 (noble) and Ubuntu 26.04.1 (resolute) locks cannot collide."""
    d24 = lock_2404["derived_rootfs"]
    b24 = lock_2404["upstream_canonical_base"]
    u26 = lock_2604["upstream_cloudimg"]

    if lock_2404.get("codename") != UBUNTU_2404_CODENAME:
        raise ValueError(f"Expected 24.04 lock codename=noble, got {lock_2404.get('codename')!r}")
    if lock_2604.get("codename") != UBUNTU_2604_CODENAME:
        raise ValueError(f"Expected 26.04.1 lock codename=resolute, got {lock_2604.get('codename')!r}")
    if (lock_2604.get("public_admission") != "FULL_PROFILE_4K_OPT_IN"
            or lock_2604.get("required_host_page_size_bytes") != 4096
            or lock_2604.get("kernel_profile") != "full-smp-arm64"
            or lock_2604.get("delivery_mode") != "pinned-https-or-local"
            or lock_2604.get("redistributable_release_asset") is not None):
        raise ValueError("Ubuntu 26.04.1 requires explicit full-profile 4 KiB admission")
    if (u26.get("trust_fingerprint") != "D2EB44626FDDC30B513D5BB71A5D6C4C7DB87C81"
            or u26.get("local_sha256sums_lists_exact_digest") is not True
            or u26.get("url") != "https://cloud-images.ubuntu.com/releases/resolute/release-20261212/" + u26["file_name"]):
        raise ValueError("Expected the signed, dated Canonical cloudimg index")

    names_24 = {d24["file_name"], b24["file_name"]}
    digests_24 = {d24["sha256"].lower(), b24["sha256"].lower()}
    sha26 = u26["sha256"].lower()

    if u26["file_name"] in names_24:
        raise ValueError(f"Filename collision between 24.04 and 26.04.1: {u26['file_name']}")
    if sha26 in digests_24:
        raise ValueError(f"Digest collision between 24.04 and 26.04.1: {sha26}")
    if sha26 in SEPARATE_R12_TRIAL_DIGESTS:
        raise ValueError(f"Ubuntu 26.04.1 cloudimg lock must not reuse R12 ext4 trial digest: {sha26}")

    suites_24 = set(lock_2404["derivation"]["suites"])
    suites_26 = set(lock_2604["apt_policy"]["suites"])
    overlap = suites_24 & suites_26
    if overlap:
        raise ValueError(f"APT suite collision between 24.04 and 26.04.1: {sorted(overlap)}")
