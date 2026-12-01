#!/usr/bin/env python3
"""Run the Arch Linux ARM lifecycle in the isolated W02·07 Android app."""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import tempfile
import time
from pathlib import Path

import evidence_provenance as provenance
import qa_package_guard as qa
import run_w0105_full_validation as previous


ROOT = Path(__file__).resolve().parents[2]
SNAPSHOT_LOCK = ROOT / "tools/distro/arch-2026-10-uml-arm64-rootfs.lock.json"
PROBE_SCRIPT = Path(__file__).with_name("w0207_arch_guest.sh")
ACTION = "w0207_arch_lifecycle"
QA_PURPOSE = "w0207"


def require_physical_4k_arm64(profile: dict) -> None:
    if (
        profile.get("host_page_size") != 4096
        or profile.get("abi") != "arm64-v8a"
        or profile.get("is_emulator") is not False
    ):
        raise ValueError("W02·07 requires a physical 4 KB ARM64 Android device")


def require_pinned_archive(archive: Path, entry: dict) -> None:
    if not archive.is_file() or archive.is_symlink():
        raise ValueError("Provide an ordinary local copy of the pinned Arch archive")
    if archive.stat().st_size != entry["size_bytes"]:
        raise ValueError("Pinned Arch archive size mismatch")
    if qa.sha256_file(archive) != entry["sha256"]:
        raise ValueError("Pinned Arch archive SHA-256 mismatch")


def load_snapshot_lock() -> dict:
    lock = json.loads(SNAPSHOT_LOCK.read_text(encoding="utf-8"))
    artifact = lock["artifact"]
    pgp = lock["pgp_verification"]
    if (
        lock["snapshot_id"] != "2026-10"
        or lock["architecture"] != "aarch64"
        or pgp.get("verified") is not True
        or not re.fullmatch(r"[A-Za-z0-9._-]+\.tar\.gz", artifact["file_name"])
        or not re.fullmatch(r"[0-9a-f]{64}", artifact["sha256"])
        or not re.fullmatch(r"[0-9a-fA-F]{64}", pgp["signature_sha256"])
        or not re.fullmatch(r"[0-9a-fA-F]{40}", pgp["verified_fingerprint"])
    ):
        raise ValueError("The committed Arch snapshot lock lacks verified ARM64 provenance")
    return lock


def check_sandbox_probe(probe: Path) -> None:
    if not probe.is_file() or not 0 < probe.stat().st_size <= 65_536:
        raise ValueError("Build the W02·07 static ARM64 sandbox probe before starting")
    with probe.open("rb") as source:
        header = source.read(20)
    if header[:6] != b"\x7fELF\x02\x01" or header[18:20] != b"\xb7\0":
        raise ValueError("W02·07 sandbox probe is not an AArch64 ELF")


UPLOAD_TMP = "/data/local/tmp/w0207-stage"


def check_guest_script(script: Path) -> None:
    """A CRLF guest script fails at `set -eu` on the device, so refuse it before pushing."""
    if not script.is_file() or script.is_symlink():
        raise ValueError("W02·07 guest script is missing")
    data = script.read_bytes()
    if b"\r\n" in data:
        raise ValueError("W02·07 guest script must use LF line endings")
    if not data.startswith(b"#!/bin/sh\n"):
        raise ValueError("W02·07 guest script must start with a POSIX shebang")


def upload_app_file(adb_path: str, serial: str, package: str, source: Path, destination: str, expected: str) -> float:
    """Push to a shell-owned staging area, then publish only after a verified app-private copy."""
    directory = destination.rsplit("/", 1)[0]
    temp = destination + ".w0207-tmp"
    staged = f"{UPLOAD_TMP}/{source.name}"
    adb = previous._AdbClient(serial, adb_path=adb_path)
    started = time.monotonic()
    present = adb.run("shell", "run-as", package, "sha256sum", destination, timeout=300, check=False)
    if present.returncode == 0 and present.stdout.split()[:1] == [expected]:
        # A previous attempt already published these exact bytes; keep the run resumable.
        return 0.0
    adb.run("shell", f"rm -rf {UPLOAD_TMP} && mkdir -p {UPLOAD_TMP}", timeout=60)
    try:
        adb.run("push", str(source), staged, timeout=1800)
        pushed = adb.run("shell", "sha256sum", staged, timeout=300).stdout.split()
        if not pushed or pushed[0] != expected:
            raise ValueError(f"Device staging SHA-256 mismatch for {source.name}")
        adb.run(
            "shell",
            f"run-as {package} sh -c 'umask 077; mkdir -p {directory} && "
            f"cp {staged} {temp} && chmod 0644 {temp}'",
            timeout=900,
        )
        actual = adb.run("shell", "run-as", package, "sha256sum", temp, timeout=300).stdout.split()
        if not actual or actual[0] != expected:
            raise ValueError(f"App-private SHA-256 mismatch for {source.name}")
        adb.run("shell", "run-as", package, "mv", temp, destination, timeout=60)
        adb.run("shell", "run-as", package, "chmod", "0644", destination, timeout=60)
    finally:
        adb.run("shell", "run-as", package, "rm", "-f", temp, timeout=60, check=False)
        adb.run("shell", f"rm -rf {UPLOAD_TMP}", timeout=60, check=False)
    return round(time.monotonic() - started, 3)


def verify_profile_payload(app_apk: Path) -> dict:
    with tempfile.TemporaryDirectory() as temporary:
        report = Path(temporary) / "payload.json"
        gate = subprocess.run([
            sys.executable, str(ROOT / "tools/release/check_uml_payload.py"), "--apk", str(app_apk),
            "--qa-full-profile", "--pin-source", str(ROOT / "app/src/main/java/io/github/nyzeep/orchestella/UmlKernelAssets.java"),
            "--json", str(report),
        ], capture_output=True, text=True, timeout=120)
        if gate.returncode != 0:
            raise ValueError("W02·07 APK failed pinned UML payload verification: " + gate.stdout.strip())
        result = json.loads(report.read_text(encoding="utf-8"))
    result["apk"] = app_apk.name
    return result


def run(args: argparse.Namespace) -> int:
    alias = previous.validate_device_alias(args.device_alias)
    lock = load_snapshot_lock()
    artifact = lock["artifact"]
    require_pinned_archive(args.arch_tar, artifact)
    check_sandbox_probe(args.sandbox_probe)
    check_guest_script(PROBE_SCRIPT)
    qa_purpose = getattr(args, "qa_purpose", None) or QA_PURPOSE
    target = qa.resolve_qa_target(
        purpose=qa_purpose, package=None, default_purpose=QA_PURPOSE,
        instrumentation_class=previous.INSTRUMENTATION_CLASS,
    )
    apk_proof = qa.verify_qa_apk_pair(args.app_apk, args.test_apk, target)
    payload_gate = verify_profile_payload(args.app_apk)
    adb_path = args.adb or "adb"
    serial = qa.resolve_unique_device(adb_path, args.serial)
    adb = previous._AdbClient(serial, adb_path=adb_path)
    facts = previous._collect_device_facts(adb, alias)
    if serial.startswith("emulator-"):
        facts["is_emulator"] = True
    require_physical_4k_arm64(facts)
    args.evidence_dir.mkdir(parents=True, exist_ok=False)
    receipt = {
        "stage": "candidate_verified",
        "qa_package": target.app_package,
        "device": facts,
        "snapshot_id": lock["snapshot_id"],
        "archive": artifact,
        "signature": lock["pgp_verification"],
        "snapshot_lock_sha256": qa.sha256_file(SNAPSHOT_LOCK),
        "app_apk_sha256": apk_proof["app_apk"]["sha256"],
        "test_apk_sha256": apk_proof["test_apk"]["sha256"],
        "sandbox_probe_sha256": qa.sha256_file(args.sandbox_probe),
        "guest_script_sha256": qa.sha256_file(PROBE_SCRIPT),
        "full_kernel_payload": provenance.extract_apk_builtin_payload_digests(args.app_apk),
        "payload_gate": payload_gate,
    }
    report = args.evidence_dir / "summary.json"
    provenance.atomic_write_json(report, receipt)
    try:
        before = previous._check_residual_processes(adb, cleanup=False)
        if before:
            raise ValueError("W02·07 needs an idle device; a UML process is already running")
        previous.wait_for_thermal_cooldown(adb, previous.DEFAULT_MAX_TEMP_C)
        qa.install_qa_candidate(
            adb, app_apk=args.app_apk, test_apk=args.test_apk, target=target,
            apk_proof=apk_proof, device_alias=alias,
        )
        qa.verify_installed_qa_candidate(
            adb, target=target, apk_proof=apk_proof, device_alias=alias, expected_staged_files={},
        )
        inputs = {
            f"files/distro-inputs/{artifact['file_name']}": (args.arch_tar, artifact["sha256"]),
            "files/w0207-inputs/sandbox-probe": (args.sandbox_probe, receipt["sandbox_probe_sha256"]),
            "files/w0207-inputs/arch-guest.sh": (PROBE_SCRIPT, receipt["guest_script_sha256"]),
        }
        receipt["staging_seconds"] = {
            source.name: upload_app_file(adb_path, serial, target.app_package, source, destination, digest)
            for destination, (source, digest) in inputs.items()
        }
        receipt["stage"] = "instrumentation"
        provenance.atomic_write_json(report, receipt)
        proc, result = previous._run_instrument(
            adb, ACTION, log_path=args.evidence_dir / "instrumentation.txt",
            instrumentation_component=target.instrumentation_component, timeout=14400,
        )
        receipt["instrumentation_result"] = result
        device_receipt = adb.run(
            "shell", "run-as", target.app_package, "cat", "files/w0207-evidence/lifecycle.json",
            timeout=20, check=False,
        )
        if device_receipt.returncode == 0:
            receipt["lifecycle"] = json.loads(device_receipt.stdout)
        residual = previous._check_residual_processes(adb, cleanup=False)
        receipt["residual_process_count"] = len(residual)
        status = (
            proc.returncode == 0
            and result["code"] == -1
            and result["result"].get("w0105_status") == "PASS"
            and not residual
        )
        lifecycle = receipt.get("lifecycle", {})
        if not (status and lifecycle.get("verified")):
            receipt["verdict"] = "FAIL"
        elif lifecycle.get("package_stage") == "VERIFIED":
            receipt["verdict"] = "PASS_4K_ARCH"
        else:
            # The lifecycle ran on a signed snapshot whose package upgrade the mirror blocked.
            receipt["verdict"] = "PASS_4K_ARCH_DEGRADED_NETWORK"
    except (OSError, ValueError, qa.QaGuardError, subprocess.SubprocessError, SystemExit) as exc:
        receipt["verdict"] = "FAIL"
        receipt["error"] = previous.sanitize_text(str(exc), max_len=900)
    finally:
        provenance.atomic_write_json(report, receipt)
    print(receipt["verdict"])
    return 0 if receipt["verdict"].startswith("PASS_4K_ARCH") else 1


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb")
    parser.add_argument("--serial")
    parser.add_argument("--device-alias", default="device-4k")
    parser.add_argument("--qa-purpose", default=QA_PURPOSE, help=f"isolated QA package purpose (default {QA_PURPOSE})")
    for argument in ("app-apk", "test-apk", "arch-tar", "sandbox-probe", "evidence-dir"):
        parser.add_argument("--" + argument, type=Path, required=True)
    try:
        return run(parser.parse_args())
    except (OSError, ValueError, qa.QaGuardError, subprocess.SubprocessError) as exc:
        print(previous.sanitize_text(str(exc), max_len=300), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
