#!/usr/bin/env python3
"""Run one signed-DNF lifecycle in the isolated W02·08 Android app.

Preconditions are checked before any upload: a physical 4 KB ARM64 device, the
already-installed ``qa.w0208`` candidate, a local seed whose SHA-256 matches the
pinned OCI-derived rootfs, and an LF-terminated guest script. Staging pushes to a
shell-owned directory, verifies both hops, then atomically publishes into the
app-private inputs. The verdict is graded from instrumentation + guest evidence
and never drops the (sanitised) trace.
"""

from __future__ import annotations

import argparse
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
LOCKS = {
    "almalinux": ROOT / "tools/distro/almalinux-9.9-uml-arm64-rootfs.lock.json",
    "rocky": ROOT / "tools/distro/rocky-9.9-uml-arm64-rootfs.lock.json",
}
GUEST_SCRIPT = Path(__file__).with_name("w0208_rpm_guest.sh")
ACTION = "w0208_rpm_lifecycle"
QA_PURPOSE = "w0208"
QA_APPLICATION_ID = "io.github.nyzeep.orchestella.qa.w0208"
QA_PACKAGE_PREFIX = "io.github.nyzeep.orchestella.qa."
UPLOAD_TMP = "/data/local/tmp/w0208-stage"
DEFAULT_DEVICE_ALIAS = "device-4k"
VENDOR_KEY_NAMES = {
    "almalinux": "etc/pki/rpm-gpg/RPM-GPG-KEY-AlmaLinux-9",
    "rocky": "etc/pki/rpm-gpg/RPM-GPG-KEY-Rocky-9",
}

REQUIRED_MARKERS = (
    "ORC_W0208_BASELINE_OK",
    "ORC_W0208_SELINUX_OK",
    "ORC_W0208_PACKAGES_OK",
    "ORC_W0208_STATE_OK",
)
ACTION_NAMES = ("baseline", "selinux", "packages", "state", "state")
STATE_FIELDS = (
    "TREE_NEVRA", "CRONIE_NEVRA", "CROND_ACTIVE", "CROND_ENABLED",
    "MACHINE_ID_SHA256", "PERSIST_SHA256", "RPMDB_SHA256",
)

_IPV4_RE = re.compile(r"\b(?:\d{1,3}\.){3}\d{1,3}\b")
_MAC_RE = re.compile(r"\b(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}\b")
_SERIAL_RE = re.compile(r"\b(?:serial|serialno|serial_no|device)\b\s*[:=]\s*[A-Za-z0-9._:-]+", re.IGNORECASE)
_REASON_RE = re.compile(r"[^A-Za-z0-9]+")
_SHA256_RE = re.compile(r"[0-9a-f]{64}")


class W0208Failure(ValueError):
    """A precondition or evidence failure with a stable ``FAIL_<code>`` grade."""

    def __init__(self, code: str, detail: str) -> None:
        super().__init__(detail)
        self.code = code


def reason_token(raw: str) -> str:
    """Fold arbitrary text into an uppercase A-Z0-9_ token for the verdict suffix."""
    folded = _REASON_RE.sub("_", str(raw)).strip("_").upper()
    return folded or "UNKNOWN"


def sanitize_trace(text: str | None, *, serial: str | None = None, max_len: int = 4000) -> str:
    """Drop device identifiers, addresses and local paths while keeping the raw shape."""
    cleaned = previous.sanitize_text(text, max_len=max_len) or ""
    if serial:
        cleaned = cleaned.replace(serial, "<redacted-serial>")
    cleaned = _SERIAL_RE.sub("serial=<redacted>", cleaned)
    cleaned = _MAC_RE.sub("<redacted-mac>", cleaned)
    cleaned = _IPV4_RE.sub("<redacted-ip>", cleaned)
    return cleaned


def load_lock(distro: str) -> dict:
    """Load the independently pinned artifact for the requested distro."""
    lock = json.loads(LOCKS[distro].read_text(encoding="utf-8"))
    artifact = lock.get("artifact") if isinstance(lock, dict) else None
    if (
        not isinstance(artifact, dict)
        or lock.get("schema_version") != 1
        or lock.get("distro_id") != distro
        or lock.get("version") != "9.9"
        or lock.get("architecture") != "aarch64"
        or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*\.tar\.gz", str(artifact.get("file_name")))
        or not re.fullmatch(r"[0-9a-f]{64}", str(artifact.get("sha256")))
        or type(artifact.get("size_bytes")) is not int
        or artifact.get("size_bytes", 0) <= 0
    ):
        raise W0208Failure("LOCK_INVALID", f"The {distro} lock lacks a pinned ARM64 artifact")
    return lock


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
        raise W0208Failure("LIFECYCLE_IDENTITY", "Lifecycle identity mismatch: " + ", ".join(mismatches))


def require_physical_4k_arm64(profile: dict) -> None:
    if profile.get("host_page_size") != 4096:
        raise W0208Failure("HOST_PAGE_SIZE", "W02·08 requires a 4096-byte host page size")
    if profile.get("abi") != "arm64-v8a" or profile.get("is_emulator") is not False:
        raise W0208Failure("DEVICE_PROFILE", "W02·08 requires a physical ARM64 device")


def require_pinned_seed(seed: Path, artifact: dict) -> None:
    if not seed.is_file() or seed.is_symlink():
        raise W0208Failure("SEED_MISSING", "Provide an ordinary local copy of the pinned seed")
    if seed.stat().st_size != artifact["size_bytes"]:
        raise W0208Failure("SEED_SIZE", "Pinned seed size mismatch")
    if qa.sha256_file(seed) != artifact["sha256"]:
        raise W0208Failure("SEED_SHA256", "Pinned seed SHA-256 mismatch")


def require_qa_package(installed: list[str], expected: str = QA_APPLICATION_ID) -> None:
    """The W02·08 applicationId must be installed.

    Historical QA packages from earlier waves stay installed on the shared device, so they are
    tolerated: the run only ever drives ``expected`` through ``run-as`` and ``am instrument``.
    """
    if expected not in installed:
        raise W0208Failure("QA_PACKAGE", f"QA package {expected!r} is not installed on the device")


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
        raise W0208Failure("GUEST_SCRIPT_MISSING", "W02·08 guest script is missing")
    data = script.read_bytes()
    if b"\r" in data or not data.endswith(b"\n"):
        raise W0208Failure("GUEST_SCRIPT_LF", "W02·08 guest script must use LF line endings")
    if not data.startswith(b"#!/bin/sh\n"):
        raise W0208Failure("GUEST_SCRIPT_SHEBANG", "W02·08 guest script must start with a POSIX shebang")


def require_lifecycle_markers(lifecycle: dict, *, skip_saf: bool = False) -> None:
    """Require each action's marker in order, including separate reboot and restore markers."""
    required = REQUIRED_MARKERS if skip_saf else (*REQUIRED_MARKERS, "ORC_W0208_STATE_OK")
    expected = [(name, marker, True) for name, marker in zip(ACTION_NAMES, required)]
    stages = lifecycle.get("stages")
    if not isinstance(stages, list) or len(stages) != len(expected) or any(
        not isinstance(stage, dict)
        or (stage.get("name"), stage.get("marker")) != (name, marker)
        or stage.get("ok") is not ok
        for stage, (name, marker, ok) in zip(stages, expected)
    ):
        raise W0208Failure("GUEST_MARKER", "Lifecycle evidence lacks the action-specific guest markers")


def _is_sha256(value: Any) -> bool:
    return isinstance(value, str) and _SHA256_RE.fullmatch(value) is not None


def _positive_count(value: Any) -> int:
    if type(value) is int and value > 0:
        return value
    if isinstance(value, str) and re.fullmatch(r"[1-9][0-9]{0,15}", value):
        return int(value)
    return 0


def _verify_guest_boot(lifecycle: dict, baseline: dict, lock: dict) -> None:
    required = {
        "OS_ID": lock["distro_id"],
        "VERSION_ID": lock["version"],
        "PID1_COMM": "systemd",
        "PID1_EXE": "/usr/lib/systemd/systemd",
        "INIT_TARGET": "/usr/lib/systemd/systemd",
        "NATIVE_INIT": "1",
        "MULTI_USER_ACTIVE": "active",
        "AGENT_ACTIVE": "active",
        "ROOT_SHELL_LOCKED": "1",
        "ROOT_FSTYPE": "ext4",
        # The pinned full-smp-arm64 kernel uses 16 KiB guest pages.
        "GUEST_PAGE_SIZE": "16384",
    }
    if any(baseline.get(field) != expected for field, expected in required.items()):
        raise W0208Failure("BOOT_EVIDENCE", "Missing native systemd or runtime baseline evidence")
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
        or _positive_count(lifecycle.get("rootfs_logical_bytes")) == 0
        or not re.fullmatch(r"systemd-[0-9]+:[^ ]+\.aarch64", str(baseline.get("SYSTEMD_NEVRA")))
    ):
        raise W0208Failure("BOOT_EVIDENCE", "Missing Bridge, PTY, systemd NEVRA or guest budget evidence")


def _verify_rpm_transaction(lifecycle: dict, baseline: dict, packages: dict, lock: dict) -> None:
    repositories = lock["package_manager"]["enabled_repository_ids"]
    key = next((
        item for item in lock["rootfs_inspection"]["gpg_keys"]
        if item["name"] == VENDOR_KEY_NAMES[lock["distro_id"]] and item["parse_status"] == "parsed"
    ), None)
    if key is None:
        raise W0208Failure("LOCK_INVALID", "Pinned RPM vendor key identity is missing")
    controls = {
        "ENABLED_REPO_IDS": ",".join(sorted(repositories)),
        "DNF_BASEARCH": lock["architecture"],
        "DNF_RELEASEVER": lock["version"].split(".")[0],
        "DNF_CONF_GPGCHECK": "1",
        "DNF_CONF_REPO_GPGCHECK": "0",
        "RPM_VENDOR_KEY_SHA256": key["sha256"],
    }
    for repo in repositories:
        controls[f"{repo.upper()}_GPGCHECK"] = "1"
        controls[f"{repo.upper()}_REPO_GPGCHECK"] = "0"
    if any(baseline.get(field) != expected for field, expected in controls.items()):
        raise W0208Failure("DNF_POLICY", "Effective vendor key or enabled DNF signing policy mismatch")

    allowed_signers = {fingerprint[-8:].lower() for fingerprint in key["primary_fingerprints"]}
    if (
        lifecycle.get("package_stage") != "VERIFIED"
        or any(packages.get(field) != "1" for field in
               ("PKG_CHECKSIG_OK", "TREE_RUNS_OK", "RPM_VERIFY_CLEAN", "RPM_TRANSACTION_VERIFIED"))
        or _positive_count(packages.get("SIGNED_TRANSACTION_COUNT")) <= 2
        or packages.get("CROND_ACTIVE") != "active"
        or packages.get("CROND_ENABLED") != "enabled"
        or packages.get("DNF_CACHE_ENTRIES") != "0"
        or not _is_sha256(baseline.get("RPMDB_SHA256"))
        or baseline.get("RPMDB_SHA256") == packages.get("RPMDB_SHA256")
    ):
        raise W0208Failure("RPM_TRANSACTION", "Missing signed DNF installation, dependency or service evidence")
    for package in ("TREE", "CRONIE"):
        nevra = str(packages.get(f"{package}_NEVRA"))
        if (
            packages.get(f"{package}_REPO") not in repositories
            or packages.get(f"{package}_SIGNER_KEY_ID") not in allowed_signers
            or not re.fullmatch(rf"{package.lower()}-[0-9]+:[^ ]+\.aarch64", nevra)
        ):
            raise W0208Failure("RPM_TRANSACTION", f"{package.lower()} repository, signer or NEVRA mismatch")


def _verify_restarts(lifecycle: dict, lock: dict, installed: dict, *, skip_saf: bool) -> None:
    for field in ("MACHINE_ID_SHA256", "PERSIST_SHA256", "RPMDB_SHA256", "BOOT_ID_SHA256"):
        if not _is_sha256(installed.get(field)):
            raise W0208Failure("REBOOT_STATE", f"Missing installation-state digest: {field}")
    boot_ids = {installed["BOOT_ID_SHA256"]}
    for state_name, fail_code in (("seedless_reboot", "REBOOT_STATE"), ("saf_restored_state", "SAF_STATE")):
        if skip_saf and state_name == "saf_restored_state":
            break
        state = lifecycle.get(state_name)
        if not isinstance(state, dict) or any(state.get(field) != installed[field] for field in STATE_FIELDS):
            raise W0208Failure(fail_code, f"{state_name} changed the installed guest state")
        boot_id = state.get("BOOT_ID_SHA256")
        if not _is_sha256(boot_id) or boot_id in boot_ids:
            raise W0208Failure(fail_code, f"{state_name} lacks a distinct boot")
        boot_ids.add(boot_id)
    if (
        lifecycle.get("seed_cache_reclaimed") is not True
        or lifecycle.get("install_stop") != "CONFIRMED"
        or lifecycle.get("reboot_stop") != "CONFIRMED"
    ):
        raise W0208Failure("REBOOT_STATE", "Missing confirmed stop or seed-cache eviction")

    if skip_saf and lifecycle.get("saf") == "SKIPPED":
        return
    restore = lifecycle.get("restore_identity") or {}
    if (
        skip_saf
        or not isinstance(restore, dict)
        or lifecycle.get("saf") != "RESTORED"
        or lifecycle.get("saf_stop") != "CONFIRMED"
        or lifecycle.get("saf_transport") != "ANDROID_CONTENT_RESOLVER_DOWNLOADS"
        or not _is_sha256(lifecycle.get("saf_root_volume_sha256"))
        or lifecycle.get("saf_restored_logical_bytes") != lifecycle.get("rootfs_logical_bytes")
        or restore.get("distro") != f"{lock['distro_id']}:{lock['version']}"
        or restore.get("kernel_profile") != "full-smp-arm64"
        or restore.get("volume_format") != "RAW_SPARSE"
    ):
        raise W0208Failure("SAF_EVIDENCE", "Missing SAF backup, restore or independent volume identity")


def _selinux_blocker(selinux: Any) -> str:
    """The probe observes runtime state. It has no confined allow/deny scenario."""
    expected = ("GETENFORCE", "SELINUXFS_PRESENT", "POLICY_PKG", "LSM_LIST",
                "SELINUX_CONFIG_MODE", "SELINUX_CONFIG_TYPE", "INIT_SELINUX_LABEL")
    if (
        not isinstance(selinux, dict)
        or any(not selinux.get(field) for field in expected)
        or selinux["GETENFORCE"] not in ("Enforcing", "Permissive", "Disabled", "absent")
        or selinux["SELINUXFS_PRESENT"] not in ("0", "1")
    ):
        raise W0208Failure("SELINUX_EVIDENCE", "Missing or ambiguous SELinux runtime observations")
    if selinux["POLICY_PKG"] == "absent":
        return "SELINUX_POLICY_ABSENT"
    if selinux["GETENFORCE"] != "Enforcing" or selinux["SELINUXFS_PRESENT"] != "1":
        return "SELINUX_NOT_ENFORCING"
    if selinux["INIT_SELINUX_LABEL"] == "absent":
        return "SELINUX_LABEL_ABSENT"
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
    """Grade the lifecycle and distinguish incomplete SELinux or SAF evidence."""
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
        baseline = lifecycle.get("baseline")
        packages = lifecycle.get("packages")
        if not isinstance(baseline, dict) or not isinstance(packages, dict):
            raise W0208Failure("LIFECYCLE", "Guest baseline or package receipt missing")
        _verify_guest_boot(lifecycle, baseline, lock)
        _verify_rpm_transaction(lifecycle, baseline, packages, lock)
        _verify_restarts(lifecycle, lock, packages, skip_saf=skip_saf)
        blocker = _selinux_blocker(lifecycle.get("selinux"))
    except W0208Failure as exc:
        return "FAIL_" + exc.code
    suffix = "_SAF_SKIPPED" if skip_saf else ""
    return "PASS_4K_RPM_DEGRADED_" + blocker + suffix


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
    temp = destination + ".w0208-" + uuid.uuid4().hex
    adb = previous._AdbClient(serial, adb_path=adb_path)
    started = time.monotonic()
    present = adb.run("shell", "run-as", package, "sha256sum", destination, timeout=300, check=False)
    if present.returncode == 0 and present.stdout.split()[:1] == [expected]:
        # A previous attempt already published these exact bytes; keep the run resumable.
        return 0.0
    staging_dir = adb.run("shell", "mktemp", "-d", UPLOAD_TMP + ".XXXXXX", timeout=60).stdout.strip()
    if not re.fullmatch(re.escape(UPLOAD_TMP) + r"\.[A-Za-z0-9]{6}", staging_dir):
        raise W0208Failure("STAGING_PATH", "ADB did not create the expected isolated staging directory")
    staged = f"{staging_dir}/payload"
    try:
        adb.run("shell", "chmod", "0755", staging_dir, timeout=60)
        adb.run("push", str(source), staged, timeout=1800)
        adb.run("shell", "chmod", "0644", staged, timeout=60)
        pushed = adb.run("shell", "sha256sum", staged, timeout=300).stdout.split()
        if not pushed or pushed[0] != expected:
            raise W0208Failure("STAGING_DIGEST", f"Device staging SHA-256 mismatch for {source.name}")
        adb.run("shell", "run-as", package, "mkdir", "-p", directory, timeout=60)
        adb.run("shell", "run-as", package, "cp", staged, temp, timeout=900)
        adb.run("shell", "run-as", package, "chmod", "0644", temp, timeout=60)
        actual = adb.run("shell", "run-as", package, "sha256sum", temp, timeout=300).stdout.split()
        if not actual or actual[0] != expected:
            raise W0208Failure("STAGING_DIGEST", f"App-private SHA-256 mismatch for {source.name}")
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


def _read_lifecycle(adb: Any, package: str, distro: str, run_token: str) -> dict | None:
    for suffix in ("", "-failure"):
        receipt = adb.run(
            "shell", "run-as", package, "cat", f"files/w0208-evidence/lifecycle-{distro}{suffix}.json",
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
        "stages": result.get("stages") or [],
    }


def run(args: argparse.Namespace) -> int:
    args.out.mkdir(parents=True, exist_ok=False)
    report = args.out / "summary.json"
    started = time.monotonic()
    serial: str | None = None
    run_token = uuid.uuid4().hex
    receipt: dict[str, Any] = {
        "stage": "preflight",
        "qa_package": QA_APPLICATION_ID,
        "device_alias": args.device_alias,
        "distro_id": args.distro,
        "run_token": run_token,
        "skip_saf": bool(args.skip_saf),
        "verdict": "FAIL_UNKNOWN",
    }
    try:
        lock = load_lock(args.distro)
        artifact = lock["artifact"]
        receipt["distro_version"] = lock["version"]
        receipt["snapshot_lock_sha256"] = qa.sha256_file(LOCKS[args.distro])
        receipt["seed"] = dict(artifact)
        require_pinned_seed(args.seed, artifact)
        check_guest_script(args.guest_script)
        qa_purpose = getattr(args, "qa_purpose", None) or QA_PURPOSE
        target = qa.resolve_qa_target(
            purpose=qa_purpose,
            package=None,
            default_purpose=QA_PURPOSE,
            instrumentation_class=previous.INSTRUMENTATION_CLASS,
        )
        receipt["qa_package"] = target.app_package
        apk_proof = qa.verify_qa_apk_pair(args.apk, args.test_apk, target)
        receipt["app_apk_sha256"] = apk_proof["app_apk"]["sha256"]
        receipt["test_apk_sha256"] = apk_proof["test_apk"]["sha256"]
        receipt["guest_script_sha256"] = qa.sha256_file(args.guest_script)
        receipt["full_kernel_payload"] = provenance.extract_apk_builtin_payload_digests(args.apk)

        adb_path = args.adb or "adb"
        serial = qa.resolve_unique_device(adb_path, args.serial)
        adb = previous._AdbClient(serial, adb_path=adb_path)
        facts = previous._collect_device_facts(adb, previous.validate_device_alias(args.device_alias))
        if serial.startswith("emulator-"):
            facts["is_emulator"] = True
        receipt["device"] = facts
        require_physical_4k_arm64(facts)
        if previous._check_residual_processes(adb, cleanup=False):
            raise W0208Failure("DEVICE_BUSY", "W02·08 requires an idle device before staging")
        installed = list_qa_packages(adb)
        require_qa_package(installed, expected=target.app_package)
        receipt["qa_sibling_packages"] = sibling_qa_packages(installed, expected=target.app_package)
        qa.verify_installed_qa_candidate(
            adb,
            target=target,
            apk_proof=apk_proof,
            device_alias=args.device_alias,
            expected_staged_files={},
        )

        receipt["stage"] = "staging"
        inputs = {
            f"files/distro-inputs/{artifact['file_name']}": (args.seed, artifact["sha256"]),
            "files/w0208-inputs/rpm-guest.sh": (args.guest_script, receipt["guest_script_sha256"]),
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
            device_alias=args.device_alias,
            expected_staged_files={destination: digest for destination, (_, digest) in inputs.items()},
        )

        receipt["stage"] = "instrumentation"
        provenance.atomic_write_json(report, receipt)
        proc, result = previous._run_instrument(
            adb,
            ACTION,
            extras={
                "distro": args.distro,
                "w0208_run_token": run_token,
                "skip_saf": str(bool(args.skip_saf)).lower(),
            },
            instrumentation_component=target.instrumentation_component,
            timeout=14400,
        )
        raw = proc.stdout + ("\n" + proc.stderr if proc.stderr else "")
        receipt["instrumentation_trace"] = sanitize_trace(raw, serial=serial)
        (args.out / "instrumentation.txt").write_text(
            f"=== ACTION={ACTION} DISTRO={args.distro} SKIP_SAF={args.skip_saf} RC={proc.returncode} ===\n"
            + receipt["instrumentation_trace"]
            + "\n",
            encoding="utf-8",
            newline="\n",
        )
        receipt["instrumentation_result"] = _summary_result(result, serial)

        lifecycle = _read_lifecycle(adb, target.app_package, args.distro, run_token)
        receipt["lifecycle"] = {
            key: sanitize_trace(value, serial=serial) if key.endswith("_trace") else value
            for key, value in lifecycle.items()
        } if lifecycle is not None else None
        residual = previous._check_residual_processes(adb, cleanup=False)
        receipt["residual_process_count"] = len(residual)
        if lifecycle is not None and result.get("result", {}).get("w0105_status") == "PASS":
            require_lifecycle_identity(
                lifecycle, lock, run_token, guest_script_sha256=receipt["guest_script_sha256"],
                skip_saf=args.skip_saf,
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
    except W0208Failure as exc:
        receipt["verdict"] = "FAIL_" + reason_token(exc.code)
        receipt["error"] = sanitize_trace(str(exc), serial=serial)
    except (OSError, ValueError, qa.QaGuardError, subprocess.SubprocessError, SystemExit) as exc:
        code = getattr(exc, "code", None) or type(exc).__name__
        receipt["verdict"] = "FAIL_" + reason_token(str(code))
        receipt["error"] = sanitize_trace(str(exc), serial=serial)
    finally:
        receipt["duration_seconds"] = round(time.monotonic() - started, 3)
        provenance.atomic_write_json(report, receipt)
    print(receipt["verdict"])
    return 0 if receipt["verdict"].startswith("PASS_4K_RPM") else 1


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb")
    parser.add_argument("--serial")
    parser.add_argument("--distro", choices=LOCKS, default="almalinux")
    parser.add_argument("--device-alias", default=DEFAULT_DEVICE_ALIAS)
    parser.add_argument("--qa-purpose", default=QA_PURPOSE, help=f"isolated QA package purpose (default {QA_PURPOSE})")
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--test-apk", type=Path, required=True)
    parser.add_argument("--seed", type=Path, required=True)
    parser.add_argument("--guest-script", type=Path, default=GUEST_SCRIPT)
    parser.add_argument("--out", type=Path, required=True, help="new evidence directory (must not exist)")
    parser.add_argument("--skip-saf", action="store_true", help="skip export/import restore (degraded pass)")
    try:
        return run(parser.parse_args())
    except (OSError, ValueError, qa.QaGuardError, subprocess.SubprocessError) as exc:
        print(sanitize_trace(str(exc), max_len=300), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
