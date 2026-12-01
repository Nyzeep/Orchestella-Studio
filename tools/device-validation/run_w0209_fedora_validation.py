#!/usr/bin/env python3
"""Run one Fedora 45 lifecycle in the isolated W02·09 Android app.

Preconditions are enforced before any upload: a physical 4 KB ARM64 device, the
already-installed ``qa.w0209`` candidate, a local seed whose SHA-256 and size
match the pinned Fedora 45 rootfs lock, and an LF-terminated guest script.
Staging pushes into a shell-owned directory, verifies both hops, then atomically
publishes into the app-private inputs. The lifecycle itself is driven through
UiAutomator by the instrumentation probe (wizard create → provision + boot →
PTY/Bridge auth → guest script → stop → seed-cache eviction → same-disk restart
→ SAF export/import → restore → stop); a StaleObjectException abort is retried
with the probe's own three-attempt back-off and a BACK refresh between attempts.
The verdict is graded from instrumentation plus guest evidence and the
sanitised trace is always retained, never dropped.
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


ROOT = Path(__file__).resolve().parents[2]
LOCK_NAME = "fedora-45-uml-arm64-rootfs.lock.json"
LOCK_PATH = ROOT / "tools/distro" / LOCK_NAME
GUEST_SCRIPT = Path(__file__).with_name("w0209_fedora_guest.sh")
ACTION = "w0209_fedora_lifecycle"
DISTRO_ID = "fedora"
DISTRO_VERSION = "45"
QA_PURPOSE = "w0209"
QA_APPLICATION_ID = "io.github.nyzeep.orchestella.qa.w0209"
QA_PACKAGE_PREFIX = "io.github.nyzeep.orchestella.qa."
UPLOAD_TMP = "/data/local/tmp/w0209-stage"
DEFAULT_DEVICE_ALIAS = "device-4k"
# UiAutomator needs a lit panel; the device default (120 s) sleeps mid-run.
PANEL_TIMEOUT_MS = "2147483647"
PANEL_WAKE_ATTEMPTS = 3

REQUIRED_MARKERS = (
    "ORC_W0209_BASELINE_OK",
    "ORC_W0209_DNF5_OK",
    "ORC_W0209_SELINUX_OK",
    "ORC_W0209_STATE_OK",
)
ACTION_NAMES = ("baseline", "dnf5", "selinux", "state", "state")
# Fields that must survive the seedless restart and the SAF round trip unchanged.
STATE_FIELDS = (
    "MACHINE_ID_SHA256", "RPMDB_SHA256", "TREE_NEVRA", "TREE_QF_SHA256",
    "DNF_CACHE_BYTES", "TREE_VERIFY_CLEAN",
)
# The probe's UiAutomator back-off window, reproduced host-side.
STALE_SETTLE_SECONDS = (3, 6, 10)
STALE_ATTEMPTS = 3

_REASON_RE = re.compile(r"[^A-Za-z0-9]+")
_SHA256_RE = re.compile(r"[0-9a-f]{64}")
_FINGERPRINT_RE = re.compile(r"[0-9A-Fa-f]{40}")
_OCTET_RE = r"(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)"
_IPV4_RE = re.compile(rf"(?<![0-9A-Za-z_-])(?<!\d\.){_OCTET_RE}(?:\.{_OCTET_RE}){{3}}(?![0-9A-Za-z_-])(?!\.\d)")
_VERSION_CONTEXT_RE = re.compile(r"(?:(?:version|ver|release)(?:\s+|[=:])|\d:)$", re.IGNORECASE)
_IP_CONTEXT_RE = re.compile(r"(?:(?:ip|addr|address|host|net|mask|gateway|route|subnet|src|dst|from|to)(?:\s*[:=]|\s+)|//)$", re.IGNORECASE)
_MAC_RE = re.compile(r"\b(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}\b")
_SERIAL_RE = re.compile(r"\b(?:serial|serialno|serial_no|device)\b\s*[:=]\s*[A-Za-z0-9._:-]+", re.IGNORECASE)
_ALIAS_RE = re.compile(r"[A-Za-z0-9._-]{1,48}")
_REPO_ID_RE = re.compile(r"[a-z0-9][a-z0-9._-]{0,63}")
_DNF5_NEVRA_RE = re.compile(r"dnf5-[0-9]+:[^ ]+\.aarch64")
_SYSTEMD_NEVRA_RE = re.compile(r"systemd-[0-9]+:[^ ]+\.aarch64")
# The transaction leaf is chosen at run time (Fedora already ships `tree`), so the
# grader pins the NEVRA *shape*, not one package name.
_TREE_NEVRA_RE = re.compile(r"[a-z0-9][a-z0-9._+-]*-[0-9]+:[^ ]+\.aarch64")
_VERSION_RE = re.compile(r"[0-9]+(?:\.[0-9A-Za-z.]+)*")
_BLOCKER_TOKENS = ("enforcing", "permissive", "disabled", "absent")


class W0209Failure(ValueError):
    """A precondition or evidence failure with a stable ``FAIL_<code>`` grade."""

    def __init__(self, code: str, detail: str) -> None:
        super().__init__(detail)
        self.code = code


def reason_token(raw: str) -> str:
    """Fold arbitrary text into an uppercase A-Z0-9_ token for the verdict suffix."""
    folded = _REASON_RE.sub("_", str(raw)).strip("_").upper()
    return folded or "UNKNOWN"


def _redact_ipv4(match: re.Match[str]) -> str:
    token = match.group(0)
    prefix = match.string[max(0, match.start() - 24):match.start()]
    suffix = match.string[match.end():match.end() + 8]
    if _VERSION_CONTEXT_RE.search(prefix):
        return token
    a, b, _c, d = (int(part) for part in token.split("."))
    if d == 0:
        is_cidr_or_port = bool(re.match(r"^(?:/\d|:\d)", suffix))
        is_ip_context = bool(_IP_CONTEXT_RE.search(prefix))
        is_reserved_or_net = (
            a in (0, 10, 127, 192, 255)
            or (a == 172 and 16 <= b <= 31)
            or (a == 169 and b == 254)
            or (a == 100 and 64 <= b <= 127)
        )
        if not (is_cidr_or_port or is_ip_context or is_reserved_or_net):
            return token
    return "<redacted-ip>"


def sanitize_trace(text: str | None, *, serial: str | None = None, max_len: int = 4000) -> str:
    """Drop device identifiers, addresses and local paths while keeping the raw shape."""
    cleaned = previous.sanitize_text(text, max_len=max_len) or ""
    if serial:
        cleaned = cleaned.replace(serial, "<redacted-serial>")
    cleaned = _SERIAL_RE.sub("serial=<redacted>", cleaned)
    cleaned = _MAC_RE.sub("<redacted-mac>", cleaned)
    cleaned = _IPV4_RE.sub(_redact_ipv4, cleaned)
    return cleaned


def _sanitize_value(value: Any, *, serial: str | None = None, max_len: int = 4000) -> Any:
    if isinstance(value, str):
        return sanitize_trace(value, serial=serial, max_len=max_len)
    if isinstance(value, list):
        return [_sanitize_value(item, serial=serial, max_len=max_len) for item in value]
    if isinstance(value, dict):
        return {k: _sanitize_value(v, serial=serial, max_len=max_len) for k, v in value.items()}
    return value


def load_lock() -> dict:
    """Load the independently pinned Fedora 45 artifact and its DNF5 policy.

    The lock is the only offline source of truth for the seed digest and for the
    repository/signer set the guest is graded against, so a missing or partial
    lock is refused before anything is uploaded.
    """
    path = Path(LOCK_PATH)
    if not path.is_file():
        raise W0209Failure("LOCK_MISSING", f"The pinned Fedora lock {LOCK_NAME} is not committed")
    try:
        lock = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise W0209Failure("LOCK_INVALID", f"The Fedora lock is unreadable: {exc}") from exc

    artifact = lock.get("artifact") if isinstance(lock, dict) else None
    policy = lock.get("package_manager") if isinstance(lock, dict) else None
    inspection = lock.get("rootfs_inspection") if isinstance(lock, dict) else None
    repositories = (policy or {}).get("enabled_repository_ids")
    keys = (inspection or {}).get("gpg_keys")
    if (
        not isinstance(lock, dict)
        or lock.get("schema_version") not in (1, 2)
        or lock.get("distro_id") != DISTRO_ID
        or lock.get("version") != DISTRO_VERSION
        or lock.get("architecture") != "aarch64"
        or not isinstance(artifact, dict)
        or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*\.tar\.gz", str(artifact.get("file_name")))
        or not _SHA256_RE.fullmatch(str(artifact.get("sha256")))
        or type(artifact.get("size_bytes")) is not int
        or artifact.get("size_bytes", 0) <= 0
        or (policy or {}).get("command") not in ("dnf", "dnf5")
        or not isinstance(repositories, list)
        or not repositories
        or any(not isinstance(repo, str) or not _REPO_ID_RE.fullmatch(repo) for repo in repositories)
        or len(set(repositories)) != len(repositories)
        or not isinstance(keys, list)
        or not keys
    ):
        raise W0209Failure("LOCK_INVALID", "The Fedora lock lacks a pinned ARM64 artifact, DNF5 repos or GPG keys")
    for key in keys:
        if (
            not isinstance(key, dict)
            or not isinstance(key.get("name"), str)
            or not key["name"]
            or not _SHA256_RE.fullmatch(str(key.get("sha256")))
            or key.get("parse_status") != "parsed"
            or not isinstance(key.get("primary_fingerprints"), list)
            or not key["primary_fingerprints"]
            or any(not re.fullmatch(r"[0-9A-Fa-f]{40}", str(fingerprint)) for fingerprint in key["primary_fingerprints"])
        ):
            raise W0209Failure("LOCK_INVALID", "The Fedora lock carries an unparsed vendor signing key")
    return lock


def lock_repositories(lock: dict) -> list[str]:
    return sorted(lock["package_manager"]["enabled_repository_ids"])


def lock_signer_fingerprints(lock: dict) -> set[str]:
    """Full 40-hex lowercase fingerprints of the active release signing key(s)."""
    distro_id = str(lock.get("distro_id") or DISTRO_ID)
    version = str(lock.get("version") or DISTRO_VERSION)
    active_prefix = f"RPM-GPG-KEY-{distro_id}-{version}-"
    keys = lock["rootfs_inspection"]["gpg_keys"]

    fingerprints: set[str] = {
        fingerprint.lower()
        for key in keys
        if Path(str(key.get("name") or "")).name.startswith(active_prefix)
        for fingerprint in key["primary_fingerprints"]
    }
    release_signing = (lock.get("source") or {}).get("release_signing")
    if isinstance(release_signing, dict):
        primary_fp = release_signing.get("primary_fingerprint")
        if isinstance(primary_fp, str) and _FINGERPRINT_RE.fullmatch(primary_fp):
            fingerprints.add(primary_fp.lower())

    if not fingerprints and len(keys) == 1:
        fingerprints = {fingerprint.lower() for fingerprint in keys[0]["primary_fingerprints"]}
    return fingerprints


def lock_signer_ids(lock: dict) -> set[str]:
    """Short (8-hex) key ids of the active pinned release fingerprints, as ``rpm`` reports them."""
    return {fingerprint[-8:] for fingerprint in lock_signer_fingerprints(lock)}


def require_pinned_seed(seed: Path, artifact: dict) -> None:
    if not seed.is_file() or seed.is_symlink():
        raise W0209Failure("SEED_MISSING", "Provide an ordinary local copy of the pinned seed")
    if seed.stat().st_size != artifact["size_bytes"]:
        raise W0209Failure("SEED_SIZE", "Pinned seed size mismatch")
    if qa.sha256_file(seed) != artifact["sha256"]:
        raise W0209Failure("SEED_SHA256", "Pinned seed SHA-256 mismatch")


def require_local_apks(app_apk: Path, test_apk: Path) -> dict[str, dict[str, Any]]:
    """Hash both APKs locally; the same bytes can never be app and instrumentation."""
    digests: dict[str, dict[str, Any]] = {}
    for label, path in (("app_apk", Path(app_apk)), ("test_apk", Path(test_apk))):
        if not path.is_file() or path.is_symlink() or path.stat().st_size == 0:
            raise W0209Failure("APK_MISSING", f"The {label} must be a non-empty ordinary file")
        digests[label] = {"sha256": qa.sha256_file(path), "size_bytes": path.stat().st_size}
    if digests["app_apk"]["sha256"] == digests["test_apk"]["sha256"]:
        raise W0209Failure("APK_IDENTICAL", "The app and instrumentation APK share one digest")
    return digests


def require_physical_4k_arm64(profile: dict) -> None:
    if profile.get("host_page_size") != 4096:
        raise W0209Failure("HOST_PAGE_SIZE", "W02·09 requires a 4096-byte host page size")
    if profile.get("abi") != "arm64-v8a" or profile.get("is_emulator") is not False:
        raise W0209Failure("DEVICE_PROFILE", "W02·09 requires a physical ARM64 device")


def require_qa_package(installed: list[str], expected: str = QA_APPLICATION_ID) -> None:
    """The W02·09 applicationId must be installed.

    Historical QA packages from earlier waves stay installed on the shared device, so they are
    tolerated: the run only ever drives ``expected`` through ``run-as`` and ``am instrument``.
    """
    if expected not in installed:
        raise W0209Failure("QA_PACKAGE", f"QA package {expected!r} is not installed on the device")


def _panel_state(adb) -> tuple[str, str]:
    """Read wakefulness and the panel state, tolerating Android 15's dump changes.

    Android 15 no longer prints ``mScreenOn`` in ``dumpsys power``; the display block carries
    ``mScreenState`` instead. A missing panel field is reported as ``unknown`` rather than
    treated as "off", which would make an awake device look asleep.
    """
    output = adb.run("shell", "dumpsys", "power", check=False).stdout or ""
    wakefulness = re.search(r"mWakefulness=(\w+)", output)
    screen = re.search(r"mScreenOn=(true|false)", output) or re.search(r"mScreenState=(ON|OFF)", output)
    if screen is not None:
        screen = "true" if screen.group(1) in {"true", "ON"} else "false"
    return (wakefulness.group(1) if wakefulness else "unknown",
            screen if screen is not None else "unknown")


def _panel_awake(wakefulness: str, screen: str) -> bool:
    return wakefulness == "Awake" and screen != "false"


def _read_setting_int(adb, namespace: str, key: str) -> str | None:
    proc = adb.run("shell", "settings", "get", namespace, key, check=False)
    if getattr(proc, "returncode", 1) != 0:
        return None
    raw = (getattr(proc, "stdout", "") or "").strip()
    return raw if re.fullmatch(r"\d+", raw) else None


def snapshot_panel_settings(adb) -> dict[str, str | None]:
    """Capture the device power settings mutated by ``ensure_panel_awake``."""
    return {
        "screen_off_timeout": _read_setting_int(adb, "system", "screen_off_timeout"),
        "stay_on_while_plugged_in": _read_setting_int(adb, "global", "stay_on_while_plugged_in"),
    }


def restore_panel_settings(adb, snapshot: dict[str, str | None]) -> None:
    """Restore device power settings captured prior to ``ensure_panel_awake``."""
    prev_timeout = snapshot.get("screen_off_timeout")
    prev_stay = snapshot.get("stay_on_while_plugged_in")
    if prev_timeout is not None:
        adb.run("shell", "settings", "put", "system", "screen_off_timeout", prev_timeout, check=False)
    if prev_stay == "0":
        adb.run("shell", "svc", "power", "stayon", "false", check=False)
    if prev_stay is not None:
        adb.run("shell", "settings", "put", "global", "stay_on_while_plugged_in", prev_stay, check=False)
    adb.run("shell", "dumpsys", "deviceidle", "enable", check=False)


def ensure_panel_awake(
    adb,
    *,
    previous_settings: dict[str, str | None] | None = None,
) -> dict[str, Any]:
    """Wake the device before any UiAutomator step and keep it awake for the run.

    ``first_boot``/wizard stages drive the real UI, and a dozing panel makes UiAutomator wait
    for windows that never appear: the 2026-12-01 runs stalled for 16 minutes and then failed
    preflight on a panel that had slept after two minutes. Previous display settings are
    snapshotted before modification and restored in ``run()``'s ``finally`` block.
    """
    prior = snapshot_panel_settings(adb) if previous_settings is None else dict(previous_settings)
    for command in (
        ("shell", "settings", "put", "system", "screen_off_timeout", PANEL_TIMEOUT_MS),
        ("shell", "settings", "put", "global", "stay_on_while_plugged_in", "7"),
        # Vendor firmware ignores the timeout setting and still enters deep idle mid-run.
        ("shell", "dumpsys", "deviceidle", "disable"),
        ("shell", "svc", "power", "stayon", "true"),
    ):
        adb.run(*command, check=False)
    wakefulness, screen = _panel_state(adb)
    for _ in range(PANEL_WAKE_ATTEMPTS):
        if _panel_awake(wakefulness, screen):
            break
        for command in (
            ("shell", "input", "keyevent", "KEYCODE_WAKEUP"),
            ("shell", "wm", "dismiss-keyguard"),
            ("shell", "input", "keyevent", "KEYCODE_MENU"),
        ):
            adb.run(*command, check=False)
        time.sleep(2.0)
        wakefulness, screen = _panel_state(adb)
    if not _panel_awake(wakefulness, screen):
        raise W0209Failure("DEVICE_ASLEEP",
                           f"the device panel is not awake (wakefulness={wakefulness}, screen_on={screen})")
    return {
        "wakefulness": wakefulness,
        "screen_on": screen,
        "screen_off_timeout_ms": PANEL_TIMEOUT_MS,
        "stay_on_while_plugged_in": "7",
        "deep_idle": "disabled",
        "previous_screen_off_timeout_ms": prior.get("screen_off_timeout"),
        "previous_stay_on_while_plugged_in": prior.get("stay_on_while_plugged_in"),
    }


def sibling_qa_packages(installed: list[str], expected: str = QA_APPLICATION_ID) -> list[str]:
    """Other QA packages on the device; recorded as evidence, never a refusal."""
    return sorted(
        package
        for package in installed
        if package.startswith(QA_PACKAGE_PREFIX) and package != expected and not package.endswith(".test")
    )


def check_guest_script(script: Path) -> None:
    """A CRLF guest script fails at `set -eu` on the device, so refuse it before pushing."""
    if not script.is_file() or script.is_symlink():
        raise W0209Failure("GUEST_SCRIPT_MISSING", "W02·09 guest script is missing")
    data = script.read_bytes()
    if b"\r" in data or not data.endswith(b"\n"):
        raise W0209Failure("GUEST_SCRIPT_LF", "W02·09 guest script must use LF line endings")
    if not data.startswith(b"#!/bin/sh\n"):
        raise W0209Failure("GUEST_SCRIPT_SHEBANG", "W02·09 guest script must start with a POSIX shebang")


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
        raise W0209Failure("LIFECYCLE_IDENTITY", "Lifecycle identity mismatch: " + ", ".join(mismatches))


def require_lifecycle_markers(lifecycle: dict, *, skip_saf: bool = False) -> None:
    """Require each action's marker in order, including the pre-stop and post-restart state runs."""
    required = REQUIRED_MARKERS if skip_saf else (*REQUIRED_MARKERS, "ORC_W0209_STATE_OK")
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
        raise W0209Failure("GUEST_MARKER", "Lifecycle evidence lacks the action-specific guest markers")


def screenshot_names(lifecycle: dict) -> list[str]:
    """Basenames only: a screenshot path is host layout, not evidence identity."""
    shots = lifecycle.get("screenshots")
    if not isinstance(shots, list):
        raise W0209Failure("SCREENSHOTS", "Lifecycle evidence carries no screenshot list")
    names = sorted({Path(str(shot)).name for shot in shots if isinstance(shot, str) and shot.strip()})
    if not names:
        raise W0209Failure("SCREENSHOTS", "Lifecycle evidence carries no screenshots of the UiAutomator drive")
    return names


def _is_sha256(value: Any) -> bool:
    return isinstance(value, str) and _SHA256_RE.fullmatch(value) is not None


def _positive_count(value: Any) -> int:
    if type(value) is int and value > 0:
        return value
    if isinstance(value, str) and re.fullmatch(r"[1-9][0-9]{0,15}", value):
        return int(value)
    return 0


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
    required = {
        "OS_ID": lock["distro_id"],
        "VERSION_ID": lock["version"],
        "PID1_COMM": "systemd",
        "PID1_EXE": "/usr/lib/systemd/systemd",
        "INIT_TARGET": "/usr/lib/systemd/systemd",
        "NATIVE_INIT": "1",
        "SYSTEM_STATE": "running",
        "MULTI_USER_ACTIVE": "active",
        "AGENT_ACTIVE": "active",
        "AGENT_ENABLED": "enabled",
        "ROOT_SHELL_LOCKED": "1",
        "ROOT_FSTYPE": "ext4",
        "ROOT_UID0_COUNT": "1",
        "UID_GID_ANOMALY_COUNT": "0",
    }
    if any(baseline.get(field) != expected for field, expected in required.items()):
        raise W0209Failure("BOOT_EVIDENCE", "Missing native systemd, agent or account baseline evidence")
    vcpus = _positive_count(lifecycle.get("resolved_vcpus"))
    guest_ram = _positive_count(baseline.get("GUEST_MEMTOTAL_KIB"))
    configured_ram = _positive_count(lifecycle.get("configured_ram_mib"))
    if (
        lifecycle.get("bridge_ready") is not True
        or lifecycle.get("pty_guest_verified") is not True
        or vcpus < 2
        or _positive_count(baseline.get("GUEST_NPROC")) != vcpus
        or not 0 < guest_ram <= configured_ram * 1024
        or _positive_count(baseline.get("DISK_AVAIL_MB")) == 0
        or _positive_count(baseline.get("RPM_COUNT")) == 0
        or _positive_count(lifecycle.get("rootfs_logical_bytes")) == 0
        or _positive_count(lifecycle.get("rootfs_allocated_bytes")) == 0
        or not _is_sha256(baseline.get("MACHINE_ID_SHA256"))
        or not _is_sha256(baseline.get("RPMDB_SHA256"))
        or not _is_power_of_two_page(baseline.get("GUEST_PAGE_SIZE"))
        or not _SYSTEMD_NEVRA_RE.fullmatch(str(baseline.get("SYSTEMD_NEVRA")))
    ):
        raise W0209Failure("BOOT_EVIDENCE", "Missing Bridge, PTY, systemd NEVRA, machine-id or guest budget evidence")


def _verify_dnf5_identity(dnf5: dict, lock: dict) -> None:
    """The guest must prove that `dnf` resolves to dnf5 and that signing is on."""
    repositories = lock_repositories(lock)
    resolved = str(dnf5.get("DNF5_RESOLVED") or "")
    if not resolved.startswith("/") or not resolved.endswith("/dnf5"):
        raise W0209Failure("DNF5_IDENTITY", "The guest `dnf` does not resolve to a /dnf5 binary")
    if (
        not _VERSION_RE.fullmatch(str(dnf5.get("DNF5_VERSION") or ""))
        or not _DNF5_NEVRA_RE.fullmatch(str(dnf5.get("DNF5_RPM_NEVRA") or ""))
    ):
        raise W0209Failure("DNF5_IDENTITY", "The guest dnf5 version or RPM NEVRA is missing")
    enabled = str(dnf5.get("ENABLED_REPO_IDS") or "").split(",")
    if sorted(enabled) != repositories or _positive_count(dnf5.get("REPO_COUNT")) != len(repositories):
        raise W0209Failure("DNF5_IDENTITY", "Enabled repository set differs from the pinned Fedora repos")

    for repo in repositories:
        key = repo.upper().replace("-", "_")
        if dnf5.get(f"REPO_{key}_GPGCHECK") != "1":
            raise W0209Failure("DNF_SIGNING", f"Repository {repo!r} does not enforce gpgcheck=1")
        if dnf5.get(f"REPO_{key}_SOURCE") not in ("metalink", "baseurl"):
            raise W0209Failure("DNF_SIGNING", f"Repository {repo!r} exposes no baseurl or metalink")
        if not str(dnf5.get(f"REPO_{key}_URL") or "").strip():
            raise W0209Failure("DNF_SIGNING", f"Repository {repo!r} carries an empty source URL")
    if dnf5.get("DNF_CONFIG_MANAGER") not in ("present", "absent"):
        raise W0209Failure("DNF_SIGNING", "Missing dnf config-manager observation")
    # gpgcheck=1 lines must cover every enabled repo, or the files contradict the resolved config.
    if _positive_count(dnf5.get("GPGCHECK_LINES")) < len(repositories):
        raise W0209Failure("DNF_SIGNING", "The repo files do not declare gpgcheck=1 for every enabled repo")
    if _positive_count(dnf5.get("REPO_FILE_COUNT")) < 1:
        raise W0209Failure("DNF_SIGNING", "The guest exposes no yum.repos.d files")


def _verify_dnf_transaction(lifecycle: dict, baseline: dict, dnf5: dict, lock: dict) -> None:
    repositories = lock_repositories(lock)
    fingerprints = lock_signer_fingerprints(lock)
    signers = lock_signer_ids(lock)
    tree_signer_id = str(dnf5.get("TREE_SIGNER_KEY_ID") or "").strip().lower()
    tree_fingerprint = str(dnf5.get("TREE_SIGNER_FINGERPRINT") or "").strip().lower()
    if (
        lifecycle.get("package_stage") != "VERIFIED"
        or any(dnf5.get(field) != "1" for field in
               ("RPMKEYS_OK", "RPM_TRANSACTION_VERIFIED", "TREE_RUNS_OK", "RPM_VERIFY_CLEAN"))
        or _positive_count(dnf5.get("DOWNLOAD_RPM_COUNT")) < 1
        or tree_signer_id not in signers
        or not _FINGERPRINT_RE.fullmatch(tree_fingerprint)
        or tree_fingerprint not in fingerprints
        or not tree_fingerprint.endswith(tree_signer_id)
        or dnf5.get("DNF_CACHE_ENTRIES") != "0"
        or not _is_sha256(baseline.get("RPMDB_SHA256"))
        or baseline.get("RPMDB_SHA256") == dnf5.get("RPMDB_SHA256")
    ):
        raise W0209Failure("DNF_TRANSACTION", "Missing signed installation, checksig or rpm verification evidence")
    signer_ids = [
        key_id.strip().lower()
        for key_id in str(dnf5.get("RPM_SIGNER_KEY_IDS") or "").split(",")
        if key_id.strip()
    ]
    if not signer_ids or tree_signer_id not in signer_ids or any(key_id not in signers for key_id in signer_ids):
        raise W0209Failure("DNF_TRANSACTION", "The transaction used a missing or unpinned signer key")
    if (
        dnf5.get("TREE_REPO") not in repositories
        or not _TREE_NEVRA_RE.fullmatch(str(dnf5.get("TREE_NEVRA") or ""))
    ):
        raise W0209Failure("DNF_TRANSACTION", "The installed leaf package came from an unexpected repo or NEVRA")


def _verify_state_block(state: Any, code: str, label: str) -> dict:
    if not isinstance(state, dict):
        raise W0209Failure(code, f"{label} carries no state block")
    for field in ("MACHINE_ID_SHA256", "RPMDB_SHA256", "TREE_QF_SHA256", "TREE_HEADER_SHA256"):
        if not _is_sha256(state.get(field)):
            raise W0209Failure(code, f"{label} lacks the {field} digest")
    if not _TREE_NEVRA_RE.fullmatch(str(state.get("TREE_NEVRA") or "")):
        raise W0209Failure(code, f"{label} lacks the installed package NEVRA")
    if not _boot_digest_matches(state):
        raise W0209Failure(code, f"{label} BOOT_ID does not hash to its recorded digest")
    if state.get("TREE_VERIFY_CLEAN") != "1" or state.get("AGENT_ACTIVE") != "active":
        raise W0209Failure(code, f"{label} shows a dirty rpm database or an inactive guest agent")
    if state.get("SYSTEM_STATE") != "running":
        raise W0209Failure(code, f"{label} systemd state is not running")
    if not re.fullmatch(r"[0-9]{1,15}", str(state.get("DNF_CACHE_BYTES") or "")):
        raise W0209Failure(code, f"{label} lacks the dnf cache byte count")
    if _positive_count(state.get("DISK_AVAIL_MB")) == 0 or not str(state.get("UPTIME_SECONDS") or "").strip():
        raise W0209Failure(code, f"{label} lacks free space or uptime evidence")
    return state


def _verify_restarts(lifecycle: dict, installed: dict, *, skip_saf: bool) -> None:
    seedless = _verify_state_block(lifecycle.get("state_after_restart"), "REBOOT_STATE", "seedless restart")
    if any(seedless.get(field) != installed[field] for field in STATE_FIELDS):
        raise W0209Failure("REBOOT_STATE", "The seedless restart changed the installed guest state")
    if seedless["BOOT_ID_SHA256"] == installed["BOOT_ID_SHA256"]:
        raise W0209Failure("REBOOT_STATE", "The seedless restart reused the previous boot")
    if lifecycle.get("seed_cache_reclaimed") is not True or lifecycle.get("reboot_stop") != "CONFIRMED":
        raise W0209Failure("REBOOT_STATE", "Missing confirmed reboot stop or seed-cache eviction")

    if skip_saf and lifecycle.get("saf") == "SKIPPED":
        if lifecycle.get("install_stop") != "CONFIRMED":
            raise W0209Failure("REBOOT_STATE", "Missing confirmed stop before the seedless restart")
        return
    restored = _verify_state_block(lifecycle.get("saf_restored_state"), "SAF_STATE", "SAF restore")
    if any(restored.get(field) != installed[field] for field in STATE_FIELDS):
        raise W0209Failure("SAF_STATE", "The SAF round trip changed the installed guest state")
    if restored["BOOT_ID_SHA256"] in (installed["BOOT_ID_SHA256"], seedless["BOOT_ID_SHA256"]):
        raise W0209Failure("SAF_STATE", "The SAF restore did not boot a distinct image")
    restore = lifecycle.get("restore_identity") or {}
    if (
        lifecycle.get("install_stop") != "CONFIRMED"
        or lifecycle.get("saf") != "RESTORED"
        or lifecycle.get("saf_stop") != "CONFIRMED"
        or lifecycle.get("saf_transport") != "ANDROID_CONTENT_RESOLVER_DOWNLOADS"
        or not _is_sha256(lifecycle.get("saf_root_volume_sha256"))
        or lifecycle.get("saf_restored_logical_bytes") != lifecycle.get("rootfs_logical_bytes")
        or not isinstance(restore, dict)
        or restore.get("distro") != f"{DISTRO_ID}:{DISTRO_VERSION}"
        or restore.get("kernel_profile") != "full-smp-arm64"
        or restore.get("volume_format") != "RAW_SPARSE"
    ):
        raise W0209Failure("SAF_EVIDENCE", "Missing SAF backup, restore or independent volume identity")


def selinux_blocker(selinux: Any) -> str:
    """The probe observes runtime state. It has no confined allow/deny scenario.

    The guest reports facts; this function only refuses to *fake* a pass. A complete,
    consistent, enforcing observation still grades as ACCESS_UNPROVEN because no
    denial was ever attempted.
    """
    required = (
        "SELINUX_CONFIG_PRESENT", "SELINUX_CONFIG_MODE", "SELINUX_CONFIG_TYPE", "SELINUX_MODE",
        "GETENFORCE", "LSM_LIST", "SELINUXFS_MOUNTED", "POLICY_PKG",
        "SELINUX_POLICY_PRESENT", "SELINUX_LABELS_PRESENT", "SELINUX_KERNEL_SUPPORT",
    )
    if not isinstance(selinux, dict) or any(selinux.get(field) is None for field in required):
        raise W0209Failure("SELINUX_EVIDENCE", "Missing SELinux runtime observations")
    policy_pkg = str(selinux.get("POLICY_PKG") or "").strip()
    policy_pkg_lower = policy_pkg.lower()
    if (
        selinux["SELINUX_MODE"] not in _BLOCKER_TOKENS
        or any(selinux.get(field) not in ("0", "1") for field in
               ("SELINUX_POLICY_PRESENT", "SELINUX_LABELS_PRESENT", "SELINUX_KERNEL_SUPPORT",
                "SELINUXFS_MOUNTED", "SELINUX_CONFIG_PRESENT"))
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
    ):
        raise W0209Failure("SELINUX_EVIDENCE", "Ambiguous or contradictory SELinux observations")
    if selinux["SELINUX_KERNEL_SUPPORT"] != "1":
        return "SELINUX_KERNEL_UNSUPPORTED"
    if selinux["SELINUX_POLICY_PRESENT"] != "1":
        return "SELINUX_POLICY_ABSENT"
    if selinux["SELINUX_LABELS_PRESENT"] != "1":
        return "SELINUX_LABELS_ABSENT"
    if selinux["SELINUX_MODE"] != "enforcing" or selinux["SELINUXFS_MOUNTED"] != "1":
        return "SELINUX_NOT_ENFORCING"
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
    """Grade the lifecycle and encode the SELinux observation instead of assuming it."""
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
        dnf5 = lifecycle.get("dnf5")
        if not isinstance(baseline, dict) or not isinstance(dnf5, dict):
            raise W0209Failure("LIFECYCLE", "Guest baseline or DNF5 receipt missing")
        installed = _verify_state_block(lifecycle.get("state_before_stop"), "BOOT_EVIDENCE", "pre-stop state")
        _verify_guest_boot(lifecycle, baseline, lock)
        _verify_dnf5_identity(dnf5, lock)
        _verify_dnf_transaction(lifecycle, baseline, dnf5, lock)
        _verify_restarts(lifecycle, installed, skip_saf=skip_saf)
        blocker = selinux_blocker(lifecycle.get("selinux"))
    except W0209Failure as exc:
        return "FAIL_" + exc.code
    suffix = "_SAF_SKIPPED" if skip_saf else ""
    return "PASS_4K_FEDORA_DEGRADED_" + blocker + suffix


def stale_object_abort(result: dict, raw: str) -> bool:
    """True when the probe aborted because UiAutomator recycled a node mid-drive."""
    if result.get("code") == -1 and (result.get("result") or {}).get("w0105_status") == "PASS":
        return False
    haystack = (raw + " " + json.dumps(result, default=str)).lower()
    return "staleobjectexception" in haystack or "stale_object" in haystack or "stale object" in haystack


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
    """Drive the UiAutomator lifecycle, refreshing the hierarchy after a stale abort.

    Mirrors the probe's own three-attempt StaleObjectException back-off: press BACK
    to leave the recycled row, settle, then retry the whole action. Any other
    outcome — including an exhausted retry — is returned for grading as-is.
    """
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
    """Push to a shell-owned staging area, then publish only after a verified app-private copy."""
    directory = destination.rsplit("/", 1)[0]
    temp = destination + ".w0209-" + uuid.uuid4().hex
    adb = previous._AdbClient(serial, adb_path=adb_path)
    started = time.monotonic()
    present = adb.run("shell", "run-as", package, "sha256sum", destination, timeout=300, check=False)
    if present.returncode == 0 and present.stdout.split()[:1] == [expected]:
        # A previous attempt already published these exact bytes; keep the run resumable.
        return 0.0
    staging_dir = adb.run("shell", "mktemp", "-d", UPLOAD_TMP + ".XXXXXX", timeout=60).stdout.strip()
    if not re.fullmatch(re.escape(UPLOAD_TMP) + r"\.[A-Za-z0-9]{6}", staging_dir):
        raise W0209Failure("STAGING_PATH", "ADB did not create the expected isolated staging directory")
    staged = f"{staging_dir}/payload"
    try:
        adb.run("shell", "chmod", "0755", staging_dir, timeout=60)
        adb.run("push", str(source), staged, timeout=1800)
        adb.run("shell", "chmod", "0644", staged, timeout=60)
        pushed = adb.run("shell", "sha256sum", staged, timeout=300).stdout.split()
        if not pushed or pushed[0] != expected:
            raise W0209Failure("STAGING_DIGEST", f"Device staging SHA-256 mismatch for {source.name}")
        adb.run("shell", "run-as", package, "mkdir", "-p", directory, timeout=60)
        adb.run("shell", "run-as", package, "cp", staged, temp, timeout=900)
        adb.run("shell", "run-as", package, "chmod", "0644", temp, timeout=60)
        actual = adb.run("shell", "run-as", package, "sha256sum", temp, timeout=300).stdout.split()
        if not actual or actual[0] != expected:
            raise W0209Failure("STAGING_DIGEST", f"App-private SHA-256 mismatch for {source.name}")
        adb.run("shell", "run-as", package, "mv", temp, destination, timeout=60)
    finally:
        adb.run("shell", "run-as", package, "rm", "-f", temp, timeout=60, check=False)
        adb.run("shell", "rm", "-f", staged, timeout=60, check=False)
        adb.run("shell", "rmdir", staging_dir, timeout=60, check=False)
    return round(time.monotonic() - started, 3)


def list_qa_packages(adb: Any) -> list[str]:
    proc = adb.run("shell", "pm", "list", "packages", "io.github.nyzeep.orchestella", check=False, timeout=60)
    return sorted(
        {
            line.split(":", 1)[1].strip()
            for line in proc.stdout.splitlines()
            if line.startswith("package:") and ":" in line
        }
    )


def resolve_device(
    adb_path: str,
    requested: str | None,
    *,
    device_alias: str | None = None,
) -> tuple[str, str]:
    """Accept a real ADB serial or a stable alias, and never leak a raw serial into evidence.

    When ``--device`` matches a connected serial, ``alias`` stays on ``device_alias``
    (defaulting to ``DEFAULT_DEVICE_ALIAS``). An alias-shaped value that is not a
    connected serial falls back to the single attached device and supplies the alias
    only when ``--device-alias`` was not explicitly given; ``resolve_unique_device``
    still refuses when several devices answer.
    """
    explicit_alias: str | None = None
    if device_alias is not None:
        cleaned_alias = device_alias.strip()
        if not cleaned_alias or not _ALIAS_RE.fullmatch(cleaned_alias):
            raise W0209Failure("DEVICE_ALIAS", "The --device-alias value is invalid")
        explicit_alias = cleaned_alias

    alias = explicit_alias if explicit_alias is not None else DEFAULT_DEVICE_ALIAS
    if requested:
        cleaned = requested.strip()
        if not cleaned:
            raise W0209Failure("DEVICE_ALIAS", "The --device value is empty")
        try:
            return qa.resolve_unique_device(adb_path, cleaned), alias
        except qa.QaGuardError as exc:
            if exc.code != "DEVICE_UNAVAILABLE" or not _ALIAS_RE.fullmatch(cleaned):
                raise
            if explicit_alias is None:
                alias = cleaned
    return qa.resolve_unique_device(adb_path, None), alias


def _read_lifecycle(adb: Any, package: str, run_token: str) -> dict | None:
    for suffix in ("", "-failure"):
        receipt = adb.run(
            "shell", "run-as", package, "cat", f"files/w0209-evidence/lifecycle-fedora{suffix}.json",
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
    """Keep the parsed instrumentation receipt with its identifiers redacted."""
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
    receipt: dict[str, Any] = {
        "stage": "preflight",
        "qa_package": QA_APPLICATION_ID,
        "distro_id": DISTRO_ID,
        "run_token": run_token,
        "skip_saf": bool(args.skip_saf),
        "verified": False,
        "residual_process_count": None,
        "screenshots": [],
        "digest_chain": {},
        "verdict": "FAIL_UNKNOWN",
    }
    try:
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
            raise W0209Failure("DEVICE_BUSY", "W02·09 requires an idle device before staging")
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
            "files/w0209-inputs/fedora-guest.sh": (args.guest_script, guest_script_sha256),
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
                "w0209_run_token": run_token,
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
        failure_match = re.search(r"ORC_W0209_FAILURE=([A-Za-z0-9_:-]+)", receipt["instrumentation_trace"])
        if failure_match:
            receipt["guest_failure_code"] = failure_match.group(1)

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
            except W0209Failure:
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
    except W0209Failure as exc:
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
    return 0 if receipt["verdict"].startswith("PASS_4K_FEDORA") else 1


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
    parser.add_argument("--skip-saf", action="store_true", help="skip export/import restore (degraded pass)")
    try:
        return run(parser.parse_args())
    except (OSError, ValueError, qa.QaGuardError, subprocess.SubprocessError) as exc:
        print(sanitize_trace(str(exc), max_len=300), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
