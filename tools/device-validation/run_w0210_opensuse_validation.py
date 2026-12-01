#!/usr/bin/env python3
"""Run one openSUSE Leap 16.1 lifecycle in the isolated W02·10 Android app.

Preconditions are enforced before any upload: a physical 4 KB ARM64 device, the
isolated ``qa.w0210`` candidate (installed incrementally via ``adb install -r``
through ``qa_package_guard``, never uninstalling unless ``--clean-install`` is
explicitly passed), a local seed whose SHA-256 and size match the pinned
openSUSE Leap 16.1 rootfs lock, and an LF-terminated POSIX guest script.
Staging reuses already-published bytes when the on-device SHA-256 matches
(0.0 s push) and otherwise pushes into a shell-owned staging directory,
verifies both hops, and atomically publishes into app-private inputs. The
verdict grades provenance, native systemd + HWCAP/ELF + ext4/fstab baseline,
native zypper signed transaction + cache clean, honest SELinux observation
(full pass only when enforcing + confined allow/deny succeed), seedless
restart, and SAF restore identity. Device display/power settings are always
restored in ``finally`` and traces are sanitized without corrupting versions.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import subprocess
import sys
import time
import uuid
from pathlib import Path
from typing import Any

import evidence_provenance as provenance
import qa_package_guard as qa
import run_w0105_full_validation as previous
import run_w0209_fedora_validation as w0209


ROOT = Path(__file__).resolve().parents[2]
LOCK_NAME = "opensuse-leap-16.1-uml-arm64-rootfs.lock.json"
LOCK_PATH = ROOT / "tools/distro" / LOCK_NAME
GUEST_SCRIPT = Path(__file__).with_name("w0210_opensuse_guest.sh")
ACTION = "w0210_opensuse_lifecycle"
DISTRO_ID = "opensuse"
GUEST_OS_ID = "opensuse-leap"
DISTRO_VERSION = "16.1"
PACKAGE_MANAGER_ID = "rpm-zypper"
QA_PURPOSE = "w0210"
QA_APPLICATION_ID = "io.github.nyzeep.orchestella.qa.w0210"
UPLOAD_TMP = "/data/local/tmp/w0210-stage"
DEFAULT_DEVICE_ALIAS = "device-4k"

PANEL_TIMEOUT_MS = w0209.PANEL_TIMEOUT_MS
PANEL_WAKE_ATTEMPTS = w0209.PANEL_WAKE_ATTEMPTS
STALE_SETTLE_SECONDS = w0209.STALE_SETTLE_SECONDS
STALE_ATTEMPTS = w0209.STALE_ATTEMPTS

REQUIRED_MARKERS = (
    "ORC_W0210_BASELINE_OK",
    "ORC_W0210_ZYPPER_OK",
    "ORC_W0210_SELINUX_OK",
    "ORC_W0210_STATE_OK",
)
ACTION_NAMES = ("baseline", "zypper", "selinux", "state", "state")
STATE_FIELDS = (
    "MACHINE_ID_SHA256",
    "RPMDB_SHA256",
    "PKG_NAME",
    "PKG_NEVRA",
    "PKG_QF_SHA256",
    "PKG_HEADER_SHA256",
    "PKG_EXEC_OK",
    "PKG_VERIFY_CLEAN",
    "USER_DATA_SHA256",
    "FSTAB_VALID_FOR_EXT4",
)

_SHA256_RE = re.compile(r"[0-9a-f]{64}")
_FINGERPRINT_RE = re.compile(r"[0-9A-Fa-f]{40}")
_HEX_RE = re.compile(r"(?:0x)?[0-9a-fA-F]+")
_REPO_ID_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,95}")
_ARTIFACT_NAME_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]*\.tar\.(?:gz|xz)")
_ZYPPER_NEVRA_RE = re.compile(r"zypper-[0-9]+:[^ ]+\.aarch64")
_SYSTEMD_NEVRA_RE = re.compile(r"systemd-[0-9]+:[^ ]+\.aarch64")
_PKG_NEVRA_RE = re.compile(r"[a-z0-9][a-z0-9._+-]*-[0-9]+:[^ ]+\.(?:aarch64|noarch)")
_VERSION_RE = re.compile(r"[0-9]+(?:\.[0-9A-Za-z.]+)*")
_NONNEG_INT_RE = re.compile(r"[0-9]{1,15}")
_VALID_SYSTEM_STATES = ("running", "degraded")

# Shared stateless helpers reused directly from W02·09 to avoid copy-paste drift.
reason_token = w0209.reason_token
sanitize_trace = w0209.sanitize_trace
_sanitize_value = w0209._sanitize_value
snapshot_panel_settings = w0209.snapshot_panel_settings
restore_panel_settings = w0209.restore_panel_settings
list_qa_packages = w0209.list_qa_packages
stale_object_abort = w0209.stale_object_abort


class W0210Failure(ValueError):
    """A precondition or evidence failure with a stable ``FAIL_<code>`` grade."""

    def __init__(self, code: str, detail: str) -> None:
        super().__init__(detail)
        self.code = code


def sibling_qa_packages(installed: list[str], expected: str = QA_APPLICATION_ID) -> list[str]:
    """Other QA packages on the device; recorded as evidence, never a refusal."""
    return w0209.sibling_qa_packages(installed, expected=expected)


def ensure_panel_awake(
    adb: Any,
    *,
    previous_settings: dict[str, str | None] | None = None,
) -> dict[str, Any]:
    """Wake the device before any UiAutomator step and translate failures to W0210Failure."""
    try:
        return w0209.ensure_panel_awake(adb, previous_settings=previous_settings)
    except w0209.W0209Failure as exc:
        raise W0210Failure(exc.code, str(exc)) from exc


def resolve_device(
    adb_path: str,
    requested: str | None,
    *,
    device_alias: str | None = None,
) -> tuple[str, str]:
    """Accept a real ADB serial or documented alias without leaking raw serials."""
    try:
        return w0209.resolve_device(adb_path, requested, device_alias=device_alias)
    except w0209.W0209Failure as exc:
        raise W0210Failure(exc.code, str(exc)) from exc


def load_lock() -> dict:
    """Load the independently pinned openSUSE Leap 16.1 artifact and zypper policy."""
    path = Path(LOCK_PATH)
    if not path.is_file():
        raise W0210Failure("LOCK_MISSING", f"The pinned openSUSE lock {LOCK_NAME} is not committed")
    try:
        lock = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise W0210Failure("LOCK_INVALID", f"The openSUSE lock is unreadable: {exc}") from exc

    artifact = lock.get("artifact") if isinstance(lock, dict) else None
    policy = lock.get("package_manager") if isinstance(lock, dict) else None
    inspection = lock.get("rootfs_inspection") if isinstance(lock, dict) else None
    repositories = (policy or {}).get("enabled_repository_ids")
    keys = (inspection or {}).get("gpg_keys")
    pm_id = (policy or {}).get("id")
    if (
        not isinstance(lock, dict)
        or lock.get("schema_version") not in (1, 2)
        or lock.get("distro_id") != DISTRO_ID
        or lock.get("version") != DISTRO_VERSION
        or lock.get("architecture") != "aarch64"
        or not isinstance(artifact, dict)
        or not _ARTIFACT_NAME_RE.fullmatch(str(artifact.get("file_name")))
        or not _SHA256_RE.fullmatch(str(artifact.get("sha256")))
        or type(artifact.get("size_bytes")) is not int
        or artifact.get("size_bytes", 0) <= 0
        or (pm_id is not None and pm_id != PACKAGE_MANAGER_ID)
        or (policy or {}).get("command") != "zypper"
        or not isinstance(repositories, list)
        or not repositories
        or any(not isinstance(repo, str) or not _REPO_ID_RE.fullmatch(repo) for repo in repositories)
        or len(set(repositories)) != len(repositories)
        or not isinstance(keys, list)
        or not keys
    ):
        raise W0210Failure("LOCK_INVALID", "The openSUSE lock lacks a pinned ARM64 artifact, zypper repos or GPG keys")
    for key in keys:
        if (
            not isinstance(key, dict)
            or not isinstance(key.get("name"), str)
            or not key["name"]
            or not _SHA256_RE.fullmatch(str(key.get("sha256")))
            or key.get("parse_status") != "parsed"
            or not isinstance(key.get("primary_fingerprints"), list)
            or not key["primary_fingerprints"]
            or any(not _FINGERPRINT_RE.fullmatch(str(fp)) for fp in key["primary_fingerprints"])
        ):
            raise W0210Failure("LOCK_INVALID", "The openSUSE lock carries an unparsed vendor signing key")
    return lock


def lock_repositories(lock: dict) -> list[str]:
    return sorted(lock["package_manager"]["enabled_repository_ids"])


def lock_signer_fingerprints(lock: dict) -> set[str]:
    """Full 40-hex lowercase fingerprints of the pinned Leap 16.1 signing keys."""
    keys = lock["rootfs_inspection"]["gpg_keys"]
    fingerprints: set[str] = {
        str(fingerprint).lower()
        for key in keys
        for fingerprint in key["primary_fingerprints"]
    }
    release_signing = (lock.get("source") or {}).get("release_signing")
    if isinstance(release_signing, dict):
        primary_fp = release_signing.get("primary_fingerprint")
        if isinstance(primary_fp, str) and _FINGERPRINT_RE.fullmatch(primary_fp):
            fingerprints.add(primary_fp.lower())
    return fingerprints


def lock_signer_ids(lock: dict) -> set[str]:
    """Short (8-hex) key IDs of the pinned Leap 16.1 release signing keys."""
    return {fingerprint[-8:] for fingerprint in lock_signer_fingerprints(lock)}


def require_pinned_seed(seed: Path, artifact: dict) -> None:
    if not seed.is_file() or seed.is_symlink():
        raise W0210Failure("SEED_MISSING", "Provide an ordinary local copy of the pinned seed")
    if seed.stat().st_size != artifact["size_bytes"]:
        raise W0210Failure("SEED_SIZE", "Pinned seed size mismatch")
    if qa.sha256_file(seed) != artifact["sha256"]:
        raise W0210Failure("SEED_SHA256", "Pinned seed SHA-256 mismatch")


def require_local_apks(app_apk: Path, test_apk: Path) -> dict[str, dict[str, Any]]:
    """Hash both APKs locally; the same bytes can never be app and instrumentation."""
    digests: dict[str, dict[str, Any]] = {}
    for label, path in (("app_apk", Path(app_apk)), ("test_apk", Path(test_apk))):
        if not path.is_file() or path.is_symlink() or path.stat().st_size == 0:
            raise W0210Failure("APK_MISSING", f"The {label} must be a non-empty ordinary file")
        digests[label] = {"sha256": qa.sha256_file(path), "size_bytes": path.stat().st_size}
    if digests["app_apk"]["sha256"] == digests["test_apk"]["sha256"]:
        raise W0210Failure("APK_IDENTICAL", "The app and instrumentation APK share one digest")
    return digests


def require_physical_4k_arm64(profile: dict) -> None:
    if profile.get("host_page_size") != 4096:
        raise W0210Failure("HOST_PAGE_SIZE", "W02·10 requires a 4096-byte host page size")
    if profile.get("abi") != "arm64-v8a" or profile.get("is_emulator") is not False:
        raise W0210Failure("DEVICE_PROFILE", "W02·10 requires a physical ARM64 device")


def require_qa_package(installed: list[str], expected: str = QA_APPLICATION_ID) -> None:
    if expected not in installed:
        raise W0210Failure("QA_PACKAGE", f"QA package {expected!r} is not installed on the device")


def check_guest_script(script: Path) -> None:
    """A CRLF guest script fails at ``set -eu`` on the device; refuse before pushing."""
    if not script.is_file() or script.is_symlink():
        raise W0210Failure("GUEST_SCRIPT_MISSING", "W02·10 guest script is missing")
    data = script.read_bytes()
    if b"\r" in data or not data.endswith(b"\n"):
        raise W0210Failure("GUEST_SCRIPT_LF", "W02·10 guest script must use LF line endings")
    if not data.startswith(b"#!/bin/sh\n"):
        raise W0210Failure("GUEST_SCRIPT_SHEBANG", "W02·10 guest script must start with a POSIX shebang")


def classify_zypper_failure(text: str | None) -> str:
    """Classify a zypper/rpmkeys error log into one of W02·10's diagnostic buckets."""
    raw = str(text or "")
    if re.search(
        r"timed out|timeout|could not resolve host|connection refused|network is unreachable|download \(curl\) error",
        raw, re.IGNORECASE,
    ):
        return "NETWORK_TIMEOUT"
    if re.search(
        r"status code: 404|404 not found|valid metadata not found|repository .* is invalid|expired",
        raw, re.IGNORECASE,
    ):
        return "REPO_EXPIRED_OR_404"
    if re.search(
        r"wrong arch|wrong architecture|x86_64|no provider of .*aarch64|architecture .* not compatible",
        raw, re.IGNORECASE,
    ):
        return "WRONG_ARCH_OR_REPO"
    if re.search(
        r"badsig|bad signature|package .* is broken|signature verification failed for .*\.rpm",
        raw, re.IGNORECASE,
    ):
        return "PKG_SIGNATURE_FAILED"
    if re.search(
        r"public key|nokey|unknown key|key verification|key is not trusted|signature verification failed",
        raw, re.IGNORECASE,
    ):
        return "GPG_KEY_VERIFY_FAILED"
    if re.search(
        r"permission denied|root privileges are required|read-only file system",
        raw, re.IGNORECASE,
    ):
        return "PERMISSION_DENIED"
    if re.search(
        r"digest verification failed|checksum|repomd\.xml|primary\.xml|media\.1|metadata",
        raw, re.IGNORECASE,
    ):
        return "METADATA_CHECKSUM_FAILED"
    return "UNKNOWN"


def require_lifecycle_identity(
    lifecycle: dict, lock: dict, run_token: str, *, guest_script_sha256: str, skip_saf: bool,
) -> None:
    artifact = lock["artifact"]
    expected = {
        "run_token": run_token,
        "distro_id": lock["distro_id"],
        "distro_version": lock["version"],
        "seed_sha256": artifact["sha256"],
        "seed_size_bytes": artifact["size_bytes"],
        "guest_script_sha256": guest_script_sha256,
        "host_page_size": 4096,
        "skip_saf": skip_saf,
    }
    mismatches = [
        field for field, value in expected.items()
        if type(lifecycle.get(field)) is not type(value) or lifecycle.get(field) != value
    ]
    if mismatches:
        raise W0210Failure("LIFECYCLE_IDENTITY", "Lifecycle identity mismatch: " + ", ".join(mismatches))


def require_lifecycle_markers(lifecycle: dict, *, skip_saf: bool = False) -> None:
    """Require each action's marker in order, including pre-stop and post-restart state runs."""
    required = REQUIRED_MARKERS if skip_saf else (*REQUIRED_MARKERS, "ORC_W0210_STATE_OK")
    expected = list(zip(ACTION_NAMES, required))
    stages = lifecycle.get("stages")
    if (
        not isinstance(stages, list)
        or len(stages) != len(expected)
        or any(
            not isinstance(stage, dict)
            or (stage.get("name"), stage.get("marker")) != (name, marker)
            or stage.get("ok") is not True
            for stage, (name, marker) in zip(stages, expected)
        )
    ):
        raise W0210Failure("GUEST_MARKER", "Lifecycle evidence lacks the action-specific guest markers")


def screenshot_names(lifecycle: dict) -> list[str]:
    """Basenames only: a screenshot path is host layout, not evidence identity."""
    shots = lifecycle.get("screenshots")
    if not isinstance(shots, list):
        raise W0210Failure("SCREENSHOTS", "Lifecycle evidence carries no screenshot list")
    names = sorted({Path(str(shot)).name for shot in shots if isinstance(shot, str) and shot.strip()})
    if not names:
        raise W0210Failure("SCREENSHOTS", "Lifecycle evidence carries no screenshots of the UiAutomator drive")
    return names


def _is_sha256(value: Any) -> bool:
    return isinstance(value, str) and _SHA256_RE.fullmatch(value) is not None


def _positive_count(value: Any) -> int:
    if type(value) is int and value > 0:
        return value
    if isinstance(value, str) and re.fullmatch(r"[1-9][0-9]{0,15}", value):
        return int(value)
    return 0


def _nonneg_int(value: Any) -> int | None:
    if type(value) is int and value >= 0:
        return value
    if isinstance(value, str) and _NONNEG_INT_RE.fullmatch(value):
        return int(value)
    return None


def _is_power_of_two_page(value: Any) -> bool:
    if not isinstance(value, str) or not value.isdigit():
        return False
    size = int(value)
    return size >= 4096 and size & (size - 1) == 0


def _boot_digest_matches(state: dict) -> bool:
    boot_id = state.get("BOOT_ID")
    digest = state.get("BOOT_ID_SHA256")
    return (
        isinstance(boot_id, str)
        and bool(boot_id.strip())
        and _is_sha256(digest)
        and hashlib.sha256(boot_id.encode("utf-8")).hexdigest() == digest
    )


def _verify_guest_boot(lifecycle: dict, baseline: dict, lock: dict) -> None:
    # 1. HWCAP & Core ELF/glibc verification (W02·10 requirement #2).
    if (
        not _HEX_RE.fullmatch(str(baseline.get("ELF_HWCAP") or ""))
        or not _HEX_RE.fullmatch(str(baseline.get("ELF_HWCAP2") or ""))
        or not str(baseline.get("ELF_PLATFORM") or "").strip()
        or baseline.get("CORE_ELF_OK") != "1"
        or not _VERSION_RE.fullmatch(str(baseline.get("GLIBC_VERSION") or ""))
        or not _VERSION_RE.fullmatch(str(baseline.get("RPM_VERSION") or ""))
        or not _VERSION_RE.fullmatch(str(baseline.get("ZYPPER_VERSION") or ""))
    ):
        raise W0210Failure("HWCAP_ELF_EVIDENCE", "Missing or failing HWCAP, glibc, rpm or zypper core ELF evidence")

    # 2. FSTAB & ext4 mount assumption verification (W02·10 requirement #2).
    if baseline.get("ROOT_FSTYPE") != "ext4" or baseline.get("FSTAB_VALID_FOR_EXT4") != "1":
        raise W0210Failure("FSTAB_MOUNT_EVIDENCE", "Root mount is not rw ext4 or /etc/fstab holds incompatible entries")

    # 3. Native systemd, OS identity, Bridge/PTY, account hygiene, and guest budget.
    os_ver = baseline.get("OS_VERSION_ID") or baseline.get("VERSION_ID")
    required = {
        "OS_ID": GUEST_OS_ID,
        "PID1_COMM": "systemd",
        "PID1_EXE": "/usr/lib/systemd/systemd",
        "INIT_TARGET": "/usr/lib/systemd/systemd",
        "NATIVE_INIT": "1",
        "MULTI_USER_ACTIVE": "active",
        "AGENT_ACTIVE": "active",
        "ROOT_SHELL_LOCKED": "1",
        "UID_GID_ANOMALY_COUNT": "0",
    }
    if (
        os_ver != lock["version"]
        or baseline.get("SYSTEM_STATE") not in _VALID_SYSTEM_STATES
        or any(baseline.get(field) != expected for field, expected in required.items())
    ):
        raise W0210Failure("BOOT_EVIDENCE", "Missing native systemd, OS identity, agent or account baseline evidence")

    vcpus = _positive_count(lifecycle.get("resolved_vcpus"))
    nproc = _positive_count(baseline.get("NPROC") or baseline.get("GUEST_NPROC"))
    guest_ram = _positive_count(baseline.get("MEM_TOTAL_KIB") or baseline.get("GUEST_MEMTOTAL_KIB"))
    configured_ram = _positive_count(lifecycle.get("configured_ram_mib"))
    if (
        lifecycle.get("bridge_ready") is not True
        or lifecycle.get("pty_guest_verified") is not True
        or vcpus < 2
        or nproc != vcpus
        or not 0 < guest_ram <= configured_ram * 1024
        or _positive_count(baseline.get("MEM_AVAILABLE_KIB")) == 0
        or _positive_count(baseline.get("DISK_AVAIL_MB")) == 0
        or _positive_count(baseline.get("RPM_COUNT")) == 0
        or _positive_count(lifecycle.get("rootfs_logical_bytes")) == 0
        or _positive_count(lifecycle.get("rootfs_allocated_bytes")) == 0
        or not str(baseline.get("KERNEL_RELEASE") or "").strip()
        or not _is_sha256(baseline.get("MACHINE_ID_SHA256"))
        or not _is_sha256(baseline.get("RPMDB_SHA256"))
        or not _is_sha256(baseline.get("BOOT_ID_SHA256"))
        or not _is_power_of_two_page(baseline.get("GUEST_PAGE_SIZE"))
        or not _SYSTEMD_NEVRA_RE.fullmatch(str(baseline.get("SYSTEMD_NEVRA") or ""))
    ):
        raise W0210Failure("BOOT_EVIDENCE", "Missing Bridge, PTY, kernel, systemd NEVRA, machine-id or guest budget evidence")


def _verify_zypper_identity(zypper: dict, lock: dict) -> None:
    """Guest must run native zypper with default GPG verification enabled on pinned Leap 16.1 repos."""
    repositories = lock_repositories(lock)
    resolved = str(zypper.get("ZYPPER_RESOLVED") or "")
    if not resolved.startswith("/") or not resolved.endswith("/zypper"):
        raise W0210Failure("ZYPPER_IDENTITY", "The guest `zypper` does not resolve to a /zypper binary")
    if (
        not _VERSION_RE.fullmatch(str(zypper.get("ZYPPER_VERSION") or ""))
        or not _ZYPPER_NEVRA_RE.fullmatch(str(zypper.get("ZYPPER_RPM_NEVRA") or ""))
    ):
        raise W0210Failure("ZYPPER_IDENTITY", "The guest zypper version or RPM NEVRA is missing")

    enabled = [r.strip() for r in str(zypper.get("ENABLED_REPOS") or "").split(",") if r.strip()]
    if sorted(enabled) != repositories or _positive_count(zypper.get("REPO_COUNT")) != len(repositories):
        raise W0210Failure("ZYPPER_IDENTITY", "Enabled repository set differs from the pinned openSUSE Leap 16.1 repos")

    if (
        zypper.get("ZYPP_GPGCHECK_EFFECTIVE") != "1"
        or zypper.get("ALL_ENABLED_GPGCHECK") != "1"
        or zypper.get("REPO_URL_CHECK") != "ok"
    ):
        raise W0210Failure("ZYPPER_SIGNING", "zypper GPG verification is disabled or repo URLs failed validation")


def _verify_zypper_transaction(lifecycle: dict, baseline: dict, zypper: dict, lock: dict) -> None:
    repositories = lock_repositories(lock)
    fingerprints = lock_signer_fingerprints(lock)
    signers = lock_signer_ids(lock)

    pkg_name = str(zypper.get("PKG_NAME") or "").strip()
    pkg_nevra = str(zypper.get("PKG_NEVRA") or "").strip()
    signer_id = str(zypper.get("PKG_SIGNER_KEY_ID") or "").strip().lower()
    signer_fp = str(zypper.get("PKG_SIGNER_FINGERPRINT") or "").strip().lower()
    rpmdb_after = zypper.get("RPMDB_SHA256_AFTER") or zypper.get("RPMDB_SHA256")

    if (
        lifecycle.get("package_stage") != "VERIFIED"
        or any(zypper.get(field) != "1" for field in ("RPMKEYS_OK", "PKG_EXEC_OK", "PKG_VERIFY_CLEAN"))
        or _positive_count(zypper.get("DOWNLOAD_RPM_COUNT")) < 1
        or not pkg_name
        or not _PKG_NEVRA_RE.fullmatch(pkg_nevra)
        or not pkg_nevra.startswith(f"{pkg_name}-")
        or zypper.get("PKG_REPO") not in repositories
        or signer_id not in signers
        or not _FINGERPRINT_RE.fullmatch(signer_fp)
        or signer_fp not in fingerprints
        or not signer_fp.endswith(signer_id)
        or zypper.get("ZYPPER_CACHE_RPM_COUNT") != "0"
        or not _is_sha256(zypper.get("PKG_QF_SHA256"))
        or not _is_sha256(zypper.get("PKG_HEADER_SHA256"))
        or not _is_sha256(zypper.get("USER_DATA_SHA256"))
        or not _is_sha256(baseline.get("RPMDB_SHA256"))
        or not _is_sha256(rpmdb_after)
        or baseline.get("RPMDB_SHA256") == rpmdb_after
    ):
        raise W0210Failure("ZYPPER_TRANSACTION", "Missing signed zypper transaction, checksig, clean or rpm verification evidence")

    signer_ids = [
        key_id.strip().lower()
        for key_id in str(zypper.get("RPM_SIGNER_KEY_IDS") or "").split(",")
        if key_id.strip()
    ]
    if not signer_ids or signer_id not in signer_ids or any(key_id not in signers for key_id in signer_ids):
        raise W0210Failure("ZYPPER_TRANSACTION", "The zypper transaction used a missing or unpinned signer key")


def _verify_state_block(state: Any, code: str, label: str) -> dict:
    if not isinstance(state, dict):
        raise W0210Failure(code, f"{label} carries no state block")
    for field in ("MACHINE_ID_SHA256", "RPMDB_SHA256", "PKG_QF_SHA256", "PKG_HEADER_SHA256", "USER_DATA_SHA256"):
        if not _is_sha256(state.get(field)):
            raise W0210Failure(code, f"{label} lacks the {field} digest")
    pkg_name = str(state.get("PKG_NAME") or "").strip()
    pkg_nevra = str(state.get("PKG_NEVRA") or "").strip()
    if not pkg_name or not _PKG_NEVRA_RE.fullmatch(pkg_nevra) or not pkg_nevra.startswith(f"{pkg_name}-"):
        raise W0210Failure(code, f"{label} lacks a valid installed package NEVRA")
    if not _boot_digest_matches(state):
        raise W0210Failure(code, f"{label} BOOT_ID does not hash to its recorded digest")
    if (
        state.get("PKG_EXEC_OK") != "1"
        or state.get("PKG_VERIFY_CLEAN") != "1"
        or state.get("FSTAB_VALID_FOR_EXT4") != "1"
        or state.get("AGENT_ACTIVE") != "active"
    ):
        raise W0210Failure(code, f"{label} shows failed package exec, dirty rpm db, invalid fstab or inactive agent")
    if state.get("SYSTEM_STATE") not in _VALID_SYSTEM_STATES:
        raise W0210Failure(code, f"{label} systemd state is not settled ({state.get('SYSTEM_STATE')!r})")
    if _positive_count(state.get("DISK_AVAIL_MB")) == 0 or _positive_count(state.get("MEM_AVAILABLE_KIB")) == 0:
        raise W0210Failure(code, f"{label} lacks free disk or available memory evidence")
    return state


def _verify_restarts(lifecycle: dict, installed: dict, *, skip_saf: bool) -> None:
    seedless = _verify_state_block(lifecycle.get("state_after_restart"), "REBOOT_STATE", "seedless restart")
    if any(seedless.get(field) != installed[field] for field in STATE_FIELDS):
        raise W0210Failure("REBOOT_STATE", "The seedless restart changed persistent guest or user state")
    if seedless["BOOT_ID_SHA256"] == installed["BOOT_ID_SHA256"]:
        raise W0210Failure("REBOOT_STATE", "The seedless restart reused the previous boot")
    if (
        lifecycle.get("seed_cache_reclaimed") is not True
        or lifecycle.get("reboot_stop") != "CONFIRMED"
        or (
            "staged_seed_status_after_eviction" in lifecycle
            and lifecycle.get("staged_seed_status_after_eviction") != "NOT_STAGED"
        )
        or (
            "reboot_credentials_outcome" in lifecycle
            and lifecycle.get("reboot_credentials_outcome") != "HIT"
        )
    ):
        raise W0210Failure("REBOOT_STATE", "Missing confirmed reboot stop, NOT_STAGED seed eviction or HIT outcome")

    if skip_saf and lifecycle.get("saf") == "SKIPPED":
        if lifecycle.get("install_stop") != "CONFIRMED":
            raise W0210Failure("REBOOT_STATE", "Missing confirmed stop before the seedless restart")
        return

    restored = _verify_state_block(lifecycle.get("saf_restored_state"), "SAF_STATE", "SAF restore")
    if any(restored.get(field) != installed[field] for field in STATE_FIELDS):
        raise W0210Failure("SAF_STATE", "The SAF round trip changed persistent guest or user state")
    if restored["BOOT_ID_SHA256"] in (installed["BOOT_ID_SHA256"], seedless["BOOT_ID_SHA256"]):
        raise W0210Failure("SAF_STATE", "The SAF restore did not boot a third distinct instance")

    restore = lifecycle.get("restore_identity") or {}
    if (
        lifecycle.get("install_stop") != "CONFIRMED"
        or lifecycle.get("saf") != "RESTORED"
        or lifecycle.get("saf_stop") != "CONFIRMED"
        or lifecycle.get("saf_transport") != "ANDROID_CONTENT_RESOLVER_DOWNLOADS"
        or (
            "saf_credentials_outcome" in lifecycle
            and lifecycle.get("saf_credentials_outcome") != "HIT"
        )
        or not _is_sha256(lifecycle.get("saf_root_volume_sha256"))
        or lifecycle.get("saf_restored_logical_bytes") != lifecycle.get("rootfs_logical_bytes")
        or not isinstance(restore, dict)
        or restore.get("distro") != f"{DISTRO_ID}:{DISTRO_VERSION}"
        or restore.get("kernel_profile") != "full-smp-arm64"
        or restore.get("volume_format") != "RAW_SPARSE"
    ):
        raise W0210Failure("SAF_EVIDENCE", "Missing SAF backup, restore or independent opensuse:16.1 volume identity")


def selinux_verdict(selinux: Any) -> str | None:
    """Return ``None`` for a full verified enforcing SELinux pass, or a degraded blocker token.

    Never fakes a pass: any missing, ambiguous, or contradictory observation raises
    ``W0210Failure("SELINUX_EVIDENCE", ...)``.
    """
    required = (
        "SELINUX_KERNEL_SUPPORT",
        "SELINUX_POLICY_PRESENT",
        "POLICY_PKG",
        "SELINUX_CONFIG_PRESENT",
        "SELINUX_CONFIG_MODE",
        "SELINUX_CONFIG_TYPE",
        "GETENFORCE",
        "LSM_LIST",
        "SELINUXFS_MOUNTED",
        "SELINUX_LABELED_SAMPLE",
        "SELINUX_LABELED_DENOM",
    )
    if not isinstance(selinux, dict) or any(selinux.get(field) is None for field in required):
        raise W0210Failure("SELINUX_EVIDENCE", "Missing SELinux runtime observations")

    policy_pkg = str(selinux.get("POLICY_PKG") or "").strip()
    policy_pkg_lower = policy_pkg.lower()
    labeled_sample = _nonneg_int(selinux.get("SELINUX_LABELED_SAMPLE"))
    labeled_denom = _nonneg_int(selinux.get("SELINUX_LABELED_DENOM"))
    if (
        any(selinux.get(field) not in ("0", "1") for field in (
            "SELINUX_KERNEL_SUPPORT", "SELINUX_POLICY_PRESENT", "SELINUX_CONFIG_PRESENT", "SELINUXFS_MOUNTED",
        ))
        or selinux["GETENFORCE"] not in ("Enforcing", "Permissive", "Disabled", "absent")
        or not policy_pkg
        or "notinstalled" in policy_pkg_lower
        or "not installed" in policy_pkg_lower
        or (selinux["SELINUX_POLICY_PRESENT"] == "1" and policy_pkg == "absent")
        or (selinux["SELINUX_POLICY_PRESENT"] == "0" and policy_pkg != "absent")
        or (
            selinux["SELINUX_CONFIG_PRESENT"] == "0"
            and (selinux["SELINUX_CONFIG_MODE"] != "absent" or selinux["SELINUX_CONFIG_TYPE"] != "absent")
        )
        or labeled_sample is None
        or labeled_denom is None
        or labeled_sample > labeled_denom
    ):
        raise W0210Failure("SELINUX_EVIDENCE", "Ambiguous or contradictory SELinux observations")

    if selinux["SELINUX_KERNEL_SUPPORT"] != "1":
        return "SELINUX_KERNEL_UNSUPPORTED"
    if selinux["SELINUX_POLICY_PRESENT"] != "1":
        return "SELINUX_POLICY_ABSENT"
    if labeled_sample == 0:
        return "SELINUX_LABELS_ABSENT"
    if selinux["GETENFORCE"] != "Enforcing" or selinux["SELINUXFS_MOUNTED"] != "1":
        return "SELINUX_NOT_ENFORCING"
    if (
        selinux.get("SELINUX_CONFINED_ALLOW_OK") == "1"
        and selinux.get("SELINUX_CONFINED_DENY_OK") == "1"
    ):
        return None
    return "SELINUX_ACCESS_UNPROVEN"


def grade_verdict(
    *,
    instrument_rc: int,
    result: dict,
    lifecycle: dict | None,
    residual_count: int,
    lock: dict,
    skip_saf: bool = False,
) -> str:
    """Grade the W02·10 lifecycle honestly across baseline, zypper, SELinux and restarts."""
    if instrument_rc != 0 or result.get("code") != -1:
        return "FAIL_INSTRUMENTATION"
    if (result.get("result") or {}).get("w0105_status") != "PASS":
        return "FAIL_INSTRUMENTATION"
    if residual_count:
        return "FAIL_RESIDUAL_PROCESS"
    if not isinstance(lifecycle, dict) or lifecycle.get("verified") is not (not skip_saf):
        return "FAIL_LIFECYCLE"
    try:
        require_lifecycle_markers(lifecycle, skip_saf=skip_saf)
        screenshot_names(lifecycle)
        baseline = lifecycle.get("baseline")
        zypper = lifecycle.get("zypper")
        if not isinstance(baseline, dict) or not isinstance(zypper, dict):
            raise W0210Failure("LIFECYCLE", "Guest baseline or zypper receipt missing")
        installed = _verify_state_block(lifecycle.get("state_before_stop"), "BOOT_EVIDENCE", "pre-stop state")
        _verify_guest_boot(lifecycle, baseline, lock)
        _verify_zypper_identity(zypper, lock)
        _verify_zypper_transaction(lifecycle, baseline, zypper, lock)
        _verify_restarts(lifecycle, installed, skip_saf=skip_saf)
        blocker = selinux_verdict(lifecycle.get("selinux"))
    except W0210Failure as exc:
        return "FAIL_" + exc.code
    suffix = "_SAF_SKIPPED" if skip_saf else ""
    if blocker is None:
        return "PASS_4K_OPENSUSE" + suffix
    return "PASS_4K_OPENSUSE_DEGRADED_" + blocker + suffix


def _stale_settle(seconds: int) -> None:
    time.sleep(seconds)


def drive_lifecycle(
    adb: Any,
    *,
    extras: dict[str, str],
    instrumentation_component: str,
    timeout: int = 14400,
    attempts: int = STALE_ATTEMPTS,
) -> tuple[Any, dict, int, list[str]]:
    """Drive the UiAutomator lifecycle, refreshing the hierarchy after a stale abort."""
    traces: list[str] = []
    proc: Any = None
    result: dict = {}
    for attempt in range(1, attempts + 1):
        proc, result = previous._run_instrument(
            adb,
            ACTION,
            extras=extras,
            instrumentation_component=instrumentation_component,
            timeout=timeout,
        )
        raw = proc.stdout + ("\n" + proc.stderr if proc.stderr else "")
        traces.append(f"=== attempt={attempt} rc={proc.returncode} ===\n{raw}")
        if attempt == attempts or not stale_object_abort(result, raw):
            return proc, result, attempt, traces
        adb.run("shell", "input", "keyevent", "KEYCODE_BACK", check=False, timeout=20)
        _stale_settle(STALE_SETTLE_SECONDS[attempt - 1])
    return proc, result, attempts, traces


def upload_app_file(
    adb_path: str,
    serial: str,
    package: str,
    source: Path,
    destination: str,
    expected: str,
) -> float:
    """Reuse matching on-device bytes (0.0 s push), else stage and publish atomically."""
    directory = destination.rsplit("/", 1)[0]
    temp = destination + ".w0210-" + uuid.uuid4().hex
    adb = previous._AdbClient(serial, adb_path=adb_path)
    started = time.monotonic()
    present = adb.run("shell", "run-as", package, "sha256sum", destination, timeout=300, check=False)
    if present.returncode == 0 and present.stdout.split()[:1] == [expected]:
        return 0.0
    staging_dir = adb.run("shell", "mktemp", "-d", UPLOAD_TMP + ".XXXXXX", timeout=60).stdout.strip()
    if not re.fullmatch(re.escape(UPLOAD_TMP) + r"\.[A-Za-z0-9]{6}", staging_dir):
        raise W0210Failure("STAGING_PATH", "ADB did not create the expected isolated staging directory")
    staged = f"{staging_dir}/payload"
    try:
        adb.run("shell", "chmod", "0755", staging_dir, timeout=60)
        adb.run("push", str(source), staged, timeout=1800)
        adb.run("shell", "chmod", "0644", staged, timeout=60)
        pushed = adb.run("shell", "sha256sum", staged, timeout=300).stdout.split()
        if not pushed or pushed[0] != expected:
            raise W0210Failure("STAGING_DIGEST", f"Device staging SHA-256 mismatch for {source.name}")
        adb.run("shell", "run-as", package, "mkdir", "-p", directory, timeout=60)
        adb.run("shell", "run-as", package, "cp", staged, temp, timeout=900)
        adb.run("shell", "run-as", package, "chmod", "0644", temp, timeout=60)
        actual = adb.run("shell", "run-as", package, "sha256sum", temp, timeout=300).stdout.split()
        if not actual or actual[0] != expected:
            raise W0210Failure("STAGING_DIGEST", f"App-private SHA-256 mismatch for {source.name}")
        adb.run("shell", "run-as", package, "mv", temp, destination, timeout=60)
    finally:
        adb.run("shell", "run-as", package, "rm", "-f", temp, timeout=60, check=False)
        adb.run("shell", "rm", "-f", staged, timeout=60, check=False)
        adb.run("shell", "rmdir", staging_dir, timeout=60, check=False)
    return round(time.monotonic() - started, 3)


def _read_lifecycle(adb: Any, package: str, run_token: str) -> dict | None:
    for suffix in ("", "-failure"):
        receipt = adb.run(
            "shell", "run-as", package, "cat", f"files/w0210-evidence/lifecycle-opensuse{suffix}.json",
            check=False, timeout=20,
        )
        if receipt.returncode != 0:
            continue
        try:
            payload = json.loads(receipt.stdout)
        except json.JSONDecodeError:
            continue
        if isinstance(payload, dict) and payload.get("run_token") == run_token:
            return payload
    return None


def _summary_result(result: dict, serial: str) -> dict:
    return {
        "code": result.get("code"),
        "status": (result.get("result") or {}).get("w0105_status"),
        "stage": (result.get("result") or {}).get("w0105_stage"),
        "error": sanitize_trace((result.get("result") or {}).get("w0105_error"), serial=serial),
        "stages": _sanitize_value(result.get("stages") or [], serial=serial),
    }


def run(args: argparse.Namespace) -> int:
    args.out.mkdir(parents=True, exist_ok=False)
    report = args.out / "summary.json"
    started = time.monotonic()
    serial: str | None = None
    adb: Any = None
    panel_snapshot: dict[str, str | None] | None = None
    run_token = uuid.uuid4().hex
    skip_install = bool(getattr(args, "skip_install", False))
    clean_install = bool(getattr(args, "clean_install", False))
    receipt: dict[str, Any] = {
        "stage": "preflight",
        "qa_package": QA_APPLICATION_ID,
        "distro_id": DISTRO_ID,
        "run_token": run_token,
        "skip_saf": bool(args.skip_saf),
        "install_mode": "skip_install" if skip_install else ("clean_qa_only" if clean_install else "incremental"),
        "verified": False,
        "residual_process_count": None,
        "screenshots": [],
        "digest_chain": {},
        "verdict": "FAIL_UNKNOWN",
    }
    try:
        if skip_install and clean_install:
            raise W0210Failure("INSTALL_FLAG_CONFLICT", "--skip-install and --clean-install are mutually exclusive")
        lock = load_lock()
        artifact = lock["artifact"]
        receipt["distro_version"] = lock["version"]
        receipt["snapshot_lock_sha256"] = qa.sha256_file(LOCK_PATH)
        receipt["seed"] = {key: artifact[key] for key in ("file_name", "size_bytes", "sha256")}
        require_pinned_seed(args.seed, artifact)
        apk_digests = require_local_apks(args.apk, args.test_apk)
        check_guest_script(args.guest_script)
        guest_script_sha256 = qa.sha256_file(args.guest_script)
        receipt["app_apk_sha256"] = apk_digests["app_apk"]["sha256"]
        receipt["test_apk_sha256"] = apk_digests["test_apk"]["sha256"]
        receipt["guest_script_sha256"] = guest_script_sha256
        receipt["digest_chain"] = {
            "app_apk_sha256": apk_digests["app_apk"]["sha256"],
            "test_apk_sha256": apk_digests["test_apk"]["sha256"],
            "seed_sha256": artifact["sha256"],
            "seed_size_bytes": artifact["size_bytes"],
            "guest_script_sha256": guest_script_sha256,
            "snapshot_lock_sha256": receipt["snapshot_lock_sha256"],
        }
        qa_purpose = getattr(args, "qa_purpose", None) or QA_PURPOSE
        target = qa.resolve_qa_target(
            purpose=qa_purpose,
            package=None,
            default_purpose=QA_PURPOSE,
            instrumentation_class=previous.INSTRUMENTATION_CLASS,
        )
        receipt["qa_package"] = target.app_package
        apk_proof = qa.verify_qa_apk_pair(args.apk, args.test_apk, target)
        receipt["full_kernel_payload"] = provenance.extract_apk_builtin_payload_digests(args.apk)

        adb_path = args.adb or "adb"
        serial, alias = resolve_device(
            adb_path,
            args.device,
            device_alias=getattr(args, "device_alias", None),
        )
        receipt["device_alias"] = alias
        adb = previous._AdbClient(serial, adb_path=adb_path)
        facts = previous._collect_device_facts(adb, previous.validate_device_alias(alias))
        if serial.startswith("emulator-"):
            facts["is_emulator"] = True
        receipt["device"] = facts
        require_physical_4k_arm64(facts)
        panel_snapshot = snapshot_panel_settings(adb)
        receipt["panel"] = ensure_panel_awake(adb, previous_settings=panel_snapshot)
        if previous._check_residual_processes(adb, cleanup=False):
            raise W0210Failure("DEVICE_BUSY", "W02·10 requires an idle device before staging")

        if not skip_install:
            receipt["stage"] = "install"
            receipt["install"] = qa.install_qa_candidate(
                adb,
                app_apk=args.apk,
                test_apk=args.test_apk,
                target=target,
                apk_proof=apk_proof,
                device_alias=alias,
                clean_install=clean_install,
            )

        installed = list_qa_packages(adb)
        require_qa_package(installed, expected=target.app_package)
        receipt["qa_sibling_packages"] = sibling_qa_packages(installed, expected=target.app_package)
        qa.verify_installed_qa_candidate(
            adb,
            target=target,
            apk_proof=apk_proof,
            device_alias=alias,
            expected_staged_files={},
        )

        receipt["stage"] = "staging"
        inputs = {
            f"files/distro-inputs/{artifact['file_name']}": (args.seed, artifact["sha256"]),
            "files/w0210-inputs/opensuse-guest.sh": (args.guest_script, guest_script_sha256),
        }
        receipt["staging_seconds"] = {
            destination: upload_app_file(
                adb_path, serial, target.app_package, source, destination, digest
            )
            for destination, (source, digest) in inputs.items()
        }
        qa.verify_installed_qa_candidate(
            adb,
            target=target,
            apk_proof=apk_proof,
            device_alias=alias,
            expected_staged_files={destination: digest for destination, (_, digest) in inputs.items()},
        )

        receipt["stage"] = "instrumentation"
        provenance.atomic_write_json(report, receipt)
        proc, result, attempts_used, traces = drive_lifecycle(
            adb,
            extras={
                "distro": DISTRO_ID,
                "w0210_run_token": run_token,
                "skip_saf": str(bool(args.skip_saf)).lower(),
            },
            instrumentation_component=target.instrumentation_component,
            timeout=14400,
        )
        receipt["stale_retry_attempts"] = attempts_used
        receipt["instrumentation_trace"] = sanitize_trace("\n".join(traces), serial=serial, max_len=20000)
        (args.out / "instrumentation.txt").write_text(
            f"=== ACTION={ACTION} DISTRO={DISTRO_ID} SKIP_SAF={args.skip_saf} "
            f"ATTEMPTS={attempts_used} RC={proc.returncode} ===\n"
            + receipt["instrumentation_trace"]
            + "\n",
            encoding="utf-8",
            newline="\n",
        )
        receipt["instrumentation_result"] = _summary_result(result, serial)
        failure_match = re.search(r"ORC_W0210_FAILURE=([A-Za-z0-9_:-]+)", receipt["instrumentation_trace"])
        if failure_match:
            receipt["guest_failure_code"] = failure_match.group(1)
            receipt["zypper_failure_class"] = classify_zypper_failure(receipt["instrumentation_trace"])

        lifecycle = _read_lifecycle(adb, target.app_package, run_token)
        receipt["lifecycle"] = {
            key: (
                sanitize_trace(value, serial=serial)
                if key.endswith("_trace")
                else _sanitize_value(value, serial=serial)
                if key == "failure"
                else value
            )
            for key, value in lifecycle.items()
        } if lifecycle is not None else None
        residual = previous._check_residual_processes(adb, cleanup=False)
        receipt["residual_process_count"] = len(residual)
        receipt["verified"] = bool(lifecycle.get("verified")) if isinstance(lifecycle, dict) else False
        if isinstance(lifecycle, dict):
            try:
                receipt["screenshots"] = screenshot_names(lifecycle)
            except W0210Failure:
                receipt["screenshots"] = []
        if lifecycle is not None and result.get("result", {}).get("w0105_status") == "PASS":
            require_lifecycle_identity(
                lifecycle, lock, run_token, guest_script_sha256=guest_script_sha256,
                skip_saf=bool(args.skip_saf),
            )
        receipt["verdict"] = grade_verdict(
            instrument_rc=proc.returncode,
            result=result,
            lifecycle=lifecycle,
            residual_count=len(residual),
            lock=lock,
            skip_saf=bool(args.skip_saf),
        )
        if receipt["verdict"].startswith("PASS"):
            receipt["stage"] = "complete"
    except W0210Failure as exc:
        receipt["verdict"] = "FAIL_" + reason_token(exc.code)
        receipt["error"] = sanitize_trace(str(exc), serial=serial)
    except (OSError, ValueError, qa.QaGuardError, subprocess.SubprocessError, SystemExit) as exc:
        code = getattr(exc, "code", None) or type(exc).__name__
        receipt["verdict"] = "FAIL_" + reason_token(str(code))
        receipt["error"] = sanitize_trace(str(exc), serial=serial)
    finally:
        if adb is not None and panel_snapshot is not None:
            try:
                restore_panel_settings(adb, panel_snapshot)
            except Exception:
                pass
        receipt["duration_seconds"] = round(time.monotonic() - started, 3)
        provenance.atomic_write_json(report, receipt)
    print(receipt["verdict"])
    return 0 if receipt["verdict"].startswith("PASS_4K_OPENSUSE") else 1


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--test-apk", type=Path, required=True)
    parser.add_argument("--seed", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True, help="new evidence directory (must not exist)")
    parser.add_argument(
        "--device", default=None,
        help=f"ADB serial, or the documented alias (default {DEFAULT_DEVICE_ALIAS})",
    )
    parser.add_argument(
        "--device-alias", default=None,
        help=f"non-sensitive device alias recorded in evidence (default {DEFAULT_DEVICE_ALIAS})",
    )
    parser.add_argument("--adb", default=None, help="adb executable (default: from PATH)")
    parser.add_argument("--qa-purpose", default=QA_PURPOSE, help=f"isolated QA package purpose (default {QA_PURPOSE})")
    parser.add_argument("--guest-script", type=Path, default=GUEST_SCRIPT)
    parser.add_argument("--skip-install", action="store_true", help="verify already-installed QA APKs read-only")
    parser.add_argument(
        "--clean-install", action="store_true",
        help="explicitly uninstall only qa.w0210 and qa.w0210.test before installing",
    )
    parser.add_argument("--skip-saf", action="store_true", help="skip export/import restore (degraded pass)")
    try:
        return run(parser.parse_args())
    except (OSError, ValueError, qa.QaGuardError, subprocess.SubprocessError) as exc:
        print(sanitize_trace(str(exc), max_len=300), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
