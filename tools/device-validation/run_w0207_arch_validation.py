#!/usr/bin/env python3
"""Arch Linux ARM upgrade, cold boot and SAF validation on isolated W0207/W0211.

The stock W04 instrumentation APK lacks W0105. --prepare-w04-console only
prepares manual commands for a fresh guest, without connecting to a device.
"""

from __future__ import annotations

import argparse
import base64
import gzip
import hashlib
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import evidence_provenance as provenance
import qa_package_guard as qa
import run_w0105_full_validation as previous


ROOT = Path(__file__).resolve().parents[2]
SNAPSHOT_LOCK = ROOT / "tools/distro/arch-2026-10-uml-arm64-rootfs.lock.json"
PROBE_SCRIPT = Path(__file__).with_name("w0207_arch_guest.sh")
ACTION = "w0207_arch_lifecycle_v2"
QA_PURPOSE = "w0207"
REPOS = ("core", "extra", "alarm", "aur")
HEX = re.compile(r"[0-9a-f]{64}")
PACKAGE_FILE = re.compile(r"[A-Za-z0-9][A-Za-z0-9@._+:-]*\.pkg\.tar\.(?:xz|gz|zst)(?:\.sig)?")
POLICY = "PackageRequired,PackageTrustedOnly,DatabaseOptional,DatabaseTrustedOnly"
VETTED_HTTPS_MIRRORS = (
    "https://mirrors.ustc.edu.cn/archlinuxarm/aarch64",
    "https://mirrors.tuna.tsinghua.edu.cn/archlinuxarm/aarch64",
    "https://mirrors.bfsu.edu.cn/archlinuxarm/aarch64",
    "https://ca.us.mirror.archlinuxarm.org/aarch64",
    "https://fl.us.mirror.archlinuxarm.org/aarch64",
    "https://de3.mirror.archlinuxarm.org/aarch64",
)
MODE_VERDICTS = {
    "https": "PASS_4K_ARCH_ONLINE",
    "packages": "PASS_4K_ARCH_HYBRID_CACHE",
    "offline": "PASS_4K_ARCH_OFFLINE_CACHE",
}


def resolve_adb_path(explicit: str | None) -> str:
    """Resolve explicit or SDK adb path, refusing Windows' legacy system adb stub."""
    if explicit:
        candidate = explicit
    elif os.environ.get("ADB"):
        candidate = os.environ["ADB"]
    elif os.name == "nt":
        candidates = [
            Path(root) / "platform-tools" / "adb.exe"
            for root in (os.environ.get("ANDROID_SDK_ROOT"), os.environ.get("ANDROID_HOME"))
            if root
        ]
        found = next((str(p) for p in candidates if p.is_file()), None)
        candidate = found or shutil.which("adb") or "adb"
    else:
        candidate = shutil.which("adb") or "adb"
    if os.name == "nt":
        resolved = candidate if Path(candidate).is_absolute() else (shutil.which(candidate) or candidate)
        if resolved.replace("/", "\\").lower().endswith("\\windows\\adb.exe"):
            raise ValueError(
                "Legacy Windows adb.exe detected; pass --adb <SDK>/platform-tools/adb.exe or set ADB"
            )
    return candidate


def expected_verdict_for_mode(mode: str) -> str:
    if mode not in MODE_VERDICTS:
        raise ValueError(f"Unknown Arch package cache mode: {mode}")
    return MODE_VERDICTS[mode]


def probe_online_mirrors(timeout: int = 12) -> list[dict]:
    """Metadata-only HTTPS HEAD check against vetted Arch Linux ARM mirrors."""
    results = []
    for base in VETTED_HTTPS_MIRRORS:
        repo_results = {}
        ok = True
        for repo in REPOS:
            url = f"{base}/{repo}/{repo}.db"
            req = urllib.request.Request(url, method="HEAD", headers={"User-Agent": "Orchestella-Arch-Probe/1.0"})
            try:
                with urllib.request.urlopen(req, timeout=timeout) as resp:
                    repo_results[repo] = {
                        "status": resp.status,
                        "content_length": resp.headers.get("Content-Length"),
                        "last_modified": resp.headers.get("Last-Modified"),
                    }
                    if resp.status != 200:
                        ok = False
            except (urllib.error.URLError, TimeoutError, OSError) as exc:
                repo_results[repo] = {"error": type(exc).__name__}
                ok = False
        results.append({"mirror": base, "ok": ok, "repos": repo_results})
    return results


def verify_cold_backup_rollback(
    before_digest: str,
    restored_digest: str,
    user_marker_before: str,
    user_marker_after: str,
    *,
    backup_kind: str = "full_cold_backup",
    backup_digest: str | None = None,
    dirty_digest: str | None = None,
) -> dict:
    """Confirm a host-side full cold backup rollback restored exact volume bytes and user files."""
    if backup_kind != "full_cold_backup":
        raise ValueError(f"Only full_cold_backup can certify volume rollback, got {backup_kind}")
    if not HEX.fullmatch(before_digest) or not HEX.fullmatch(restored_digest):
        raise ValueError("Invalid SHA-256 digest for cold backup rollback check")
    if backup_digest is not None:
        if not HEX.fullmatch(backup_digest):
            raise ValueError("Invalid backup SHA-256 digest for cold backup rollback check")
        if backup_digest != before_digest:
            raise ValueError("Cold backup volume digest does not match pre-upgrade volume")
    if dirty_digest is not None:
        if not HEX.fullmatch(dirty_digest):
            raise ValueError("Invalid dirty SHA-256 digest for cold backup rollback check")
        if dirty_digest == restored_digest:
            raise ValueError("Dirty volume digest unexpectedly matches restored cold backup")
    if before_digest != restored_digest:
        raise ValueError("Restored cold backup volume digest mismatch")
    if not HEX.fullmatch(user_marker_before) or user_marker_before != user_marker_after:
        raise ValueError("User file marker changed after cold backup rollback")
    return {
        "rollback_verified": True,
        "backup_kind": "full_cold_backup",
        "volume_sha256": restored_digest,
        "user_marker_sha256": user_marker_after,
    }


def verify_restored_boot_evidence(
    evidence: dict,
    *,
    expected_alias: str,
    expected_pkg_sha256: str,
    prior_boot_id_sha256: str | None = None,
    expected_operation_id: str | None = None,
) -> dict:
    """Validate first-boot post-cold-restore read/write & binding evidence."""
    if not isinstance(evidence, dict):
        raise ValueError("Missing restored-boot evidence dictionary")
    alias = evidence.get("RESTORE_INSTANCE_ALIAS")
    if alias != expected_alias:
        raise ValueError(f"Restored boot alias mismatch: expected {expected_alias}, got {alias}")
    boot_id = evidence.get("RESTORE_BOOT_ID_SHA256")
    if not isinstance(boot_id, str) or not HEX.fullmatch(boot_id):
        raise ValueError("Invalid RESTORE_BOOT_ID_SHA256")
    if prior_boot_id_sha256 is not None and boot_id == prior_boot_id_sha256:
        raise ValueError("Restored boot must produce a distinct BOOT_ID_SHA256")
    op_id = evidence.get("RESTORE_OPERATION_ID")
    if expected_operation_id is not None and op_id != expected_operation_id:
        raise ValueError("Restored boot OPERATION_ID mismatch")
    if evidence.get("RESTORE_DB_LOCK_PRESENT") != "0":
        raise ValueError("db.lck must be absent after cold backup restore")
    if evidence.get("RESTORE_PACMAN_DK") != "OK":
        raise ValueError("pacman -Dk must be OK on restored boot")
    if evidence.get("RESTORE_SVC_MULTI_USER") != "ACTIVE" or evidence.get("RESTORE_SVC_AGENT") != "ACTIVE":
        raise ValueError("Required systemd services must be ACTIVE on restored boot")
    pkg_sha = evidence.get("RESTORE_PKG_SET_SHA256")
    if pkg_sha != expected_pkg_sha256:
        raise ValueError("Restored boot package manifest SHA-256 mismatch")
    if evidence.get("RESTORE_USER_RW_CHECK") != "PASS":
        raise ValueError("Ordinary user RW check did not pass on restored boot")
    if evidence.get("RESTORE_VERIFY_EXIT") != "0":
        raise ValueError("Restored boot verification exit code must be 0")
    rw_sha = evidence.get("RESTORE_USER_RW_SHA256")
    if not isinstance(rw_sha, str) or not HEX.fullmatch(rw_sha):
        raise ValueError("Missing RESTORE_USER_RW_SHA256")
    return {
        "restored_boot_verified": True,
        "instance_alias": alias,
        "boot_id_sha256": boot_id,
        "operation_id": op_id,
        "pkg_set_sha256": pkg_sha,
        "user_rw_sha256": rw_sha,
    }


def _non_neg_int(receipt: dict, key: str, default: int = 0) -> int:
    raw = receipt.get(key)
    if raw is None:
        return default
    if isinstance(raw, bool):
        raise ValueError(f"Invalid integer for {key}: {raw!r}")
    value = int(raw)
    if value < 0:
        raise ValueError(f"Negative count for {key}: {value}")
    return value


def classify_transfer_breakdown(receipt: dict) -> dict:
    """Return full package/payload/sig-only/replaced/unknown breakdown with explicit overlaps."""
    if not isinstance(receipt, dict):
        raise ValueError("Missing resume receipt dictionary")
    planned = _non_neg_int(receipt, "PLANNED_PACKAGE_COUNT", -1 if "PLANNED_PACKAGE_COUNT" not in receipt else 0)
    reused = _non_neg_int(receipt, "DOWNLOAD_REUSED_CACHED_PACKAGES", 0)
    reused_bytes = _non_neg_int(receipt, "DOWNLOAD_REUSED_BYTES", 0)
    added = _non_neg_int(receipt, "DOWNLOAD_ADDED_PACKAGES", 0)
    added_bytes = _non_neg_int(receipt, "DOWNLOAD_ADDED_BYTES", 0)
    replaced = _non_neg_int(receipt, "DOWNLOAD_REPLACED_PACKAGES", 0)
    sig_only = _non_neg_int(receipt, "DOWNLOAD_SIGNATURE_ONLY", 0)
    unconfirmed = _non_neg_int(receipt, "DOWNLOAD_UNCONFIRMED_PACKAGES", 0)
    unrelated = _non_neg_int(receipt, "UNRELATED_CACHE_PACKAGES", 0)
    if replaced > added:
        raise ValueError(f"Replaced packages ({replaced}) exceed added packages ({added})")
    if "DOWNLOAD_ADDED_NEW_PACKAGES" in receipt:
        added_new = _non_neg_int(receipt, "DOWNLOAD_ADDED_NEW_PACKAGES", 0)
        if added_new + replaced != added:
            raise ValueError(
                f"Added breakdown mismatch: added_new({added_new}) + replaced({replaced}) != added({added})"
            )
    else:
        added_new = added - replaced
    total_accounted = reused + added + sig_only + unconfirmed
    balanced = planned > 0 and total_accounted == planned
    # Single-file HTTP byte-range resume is never certified by whole-package receipts.
    return {
        "planned_packages": planned,
        "reused_packages": reused,
        "reused_bytes": reused_bytes,
        "added_packages": added,
        "added_new_packages": added_new,
        "added_bytes": added_bytes,
        "replaced_packages": replaced,
        "signature_only_packages": sig_only,
        "unconfirmed_packages": unconfirmed,
        "unrelated_cache_packages": unrelated,
        "total_accounted_packages": total_accounted,
        "accounting_balanced": balanced,
        "whole_package_reuse_verified": reused >= 1 and reused_bytes > 0,
        "byte_range_resume_verified": False,
        "overlaps": {
            "replaced_subset_of_added": True,
            "added_includes_replaced": replaced > 0,
            "disjoint_buckets": ["reused_packages", "added_packages", "signature_only_packages", "unconfirmed_packages"],
        },
    }


def verify_positive_cache_reuse(receipt: dict) -> dict:
    """Validate that a real download resume reused >=1 verified package and added >0."""
    breakdown = classify_transfer_breakdown(receipt)
    reused = breakdown["reused_packages"]
    reused_bytes = breakdown["reused_bytes"]
    added = breakdown["added_packages"]
    added_bytes = breakdown["added_bytes"]
    planned = breakdown["planned_packages"]
    unconfirmed = breakdown["unconfirmed_packages"]
    sig_only = breakdown["signature_only_packages"]
    verified = int(receipt.get("VERIFIED_PACKAGES", -1))
    if reused < 1 or reused_bytes <= 0:
        raise ValueError(f"Expected positive verified cache reuse, got reused={reused} bytes={reused_bytes}")
    if added < 1 or added_bytes <= 0:
        raise ValueError(f"Expected positive newly downloaded packages, got added={added} bytes={added_bytes}")
    if unconfirmed > 0:
        raise ValueError(f"Unconfirmed transfers must not be accepted as verified reuse: unconfirmed={unconfirmed}")
    if planned <= 0 or reused + added + sig_only != planned:
        raise ValueError(
            f"Reuse accounting mismatch: reused({reused}) + added({added}) + sig_only({sig_only}) != planned({planned})"
        )
    if verified < planned:
        raise ValueError(f"Verified packages ({verified}) < planned ({planned})")
    return {
        "positive_reuse_verified": True,
        "reused_packages": reused,
        "reused_bytes": reused_bytes,
        "added_packages": added,
        "added_new_packages": breakdown["added_new_packages"],
        "added_bytes": added_bytes,
        "replaced_packages": breakdown["replaced_packages"],
        "signature_only_packages": sig_only,
        "unconfirmed_packages": 0,
        "planned_packages": planned,
        "byte_range_resume_verified": False,
        "overlaps": breakdown["overlaps"],
    }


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
    if not probe.is_file() or probe.is_symlink() or not 0 < probe.stat().st_size <= 65_536:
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
    if b"\r" in data or not data.endswith(b"\n"):
        raise ValueError("W02·07 guest script must use LF line endings")
    if not data.startswith(b"#!/bin/sh\n"):
        raise ValueError("W02·07 guest script must start with a POSIX shebang")


def package_cache(root: Path | None, pins: list[str] | None) -> tuple[dict, dict]:
    """Only stage named repo files. Arch ARM signs packages, not the repository databases."""
    if root is None:
        if pins:
            raise ValueError("--sync-db-sha256 requires --package-cache")
        return {}, {"mode": "https", "sha256": "none"}
    if root.is_symlink() or not root.is_dir() or root.resolve().is_relative_to(ROOT):
        raise ValueError("Use a dedicated external package cache directory")
    if pins and (len(pins) != len(REPOS) or any(not HEX.fullmatch(pin.lower()) for pin in pins)):
        raise ValueError("Expected four official SHA-256 pins for core, extra, alarm and aur")
    files = {}
    db_hashes = hashlib.sha256()
    for index, repo in enumerate(REPOS):
        directory = root / repo
        if directory.is_symlink() or (directory.exists() and not directory.is_dir()):
            raise ValueError(f"Invalid package directory for {repo}")
        if pins and not (directory / f"{repo}.db").is_file():
            raise ValueError(f"Missing pinned {repo}.db")
        if not directory.is_dir():
            continue
        for path in directory.iterdir():
            if path.is_symlink() or not path.is_file():
                raise ValueError(f"Non-regular cache entry in {repo}")
            database = path.name == f"{repo}.db"
            if database and not pins:
                continue  # Never use unpinned, unsigned local databases.
            # DrvFs exposes ':' in an epoch version as U+F03A to Windows.
            # Keep the original local Path but publish the literal ALPM filename.
            name = path.name.replace("\uf03a", ":")
            if f"{repo}/{name}" in files:
                raise ValueError("Two local files map to one pacman package")
            if not database and not PACKAGE_FILE.fullmatch(name):
                raise ValueError(f"Unexpected package cache filename in {repo}")
            if not path.stat().st_size:
                raise ValueError(f"Empty cache file in {repo}")
            digest = qa.sha256_file(path)
            if database:
                if digest != pins[index].lower():
                    raise ValueError(f"Official {repo}.db SHA-256 mismatch")
                db_hashes.update(f"{digest}  /var/lib/pacman/sync/{repo}.db\n".encode())
            files[f"{repo}/{name}"] = (path, digest)
    packages = [name for name in files if not name.endswith((".db", ".sig"))]
    if not packages or any(name[:-4] not in files for name in files if name.endswith(".sig")):
        raise ValueError("Expected package files and matching optional .sig files under repository names")
    if pins and not any(re.match(r"extra/tree-[0-9]", name) for name in packages):
        raise ValueError("Offline cache requires the tree probe package in extra")
    manifest = "".join(f"{files[name][1]}  {name}\n" for name in sorted(files))
    info = {"mode": "offline" if pins else "packages", "sha256": hashlib.sha256(manifest.encode()).hexdigest(),
            "package_count": len(packages)}
    if pins:
        info["sync_db_sha256"] = db_hashes.hexdigest()
    return files, info


def upload_app_file(adb_path: str, serial: str, package: str, source: Path, destination: str, expected: str) -> float:
    """Push to a shell-owned staging area, then publish only after a verified app-private copy."""
    directory = destination.rsplit("/", 1)[0]
    nonce = secrets.token_hex(12)
    temp = destination + ".w0207-" + nonce
    staging = f"{UPLOAD_TMP}-{nonce}"
    staged = f"{staging}/input"
    adb = previous._AdbClient(serial, adb_path=adb_path)
    started = time.monotonic()
    present = adb.run("shell", "run-as", package, "sha256sum", destination, timeout=300, check=False)
    if present.returncode == 0 and present.stdout.split()[:1] == [expected]:
        # A previous attempt already published these exact bytes; keep the run resumable.
        return 0.0
    if present.returncode == 0:
        raise ValueError("Refusing to replace a different existing QA input")
    adb.run("shell", "mkdir", staging, timeout=60)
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
        adb.run("shell", f"run-as {package} sh -c 'test ! -e {destination} && test ! -L {destination} && "
                         f"mv -n {temp} {destination} && test ! -e {temp}'", timeout=60)
    finally:
        adb.run("shell", "run-as", package, "rm", "-f", temp, timeout=60, check=False)
        adb.run("shell", "rm", "-f", staged, timeout=60, check=False)
        adb.run("shell", "rmdir", staging, timeout=60, check=False)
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


def expect(record: dict, **fields) -> None:
    if not isinstance(record, dict):
        raise ValueError("Missing lifecycle evidence block")
    for key, value in fields.items():
        if type(record.get(key)) is not type(value) or record[key] != value:
            raise ValueError(f"Missing or inconsistent Arch evidence: {key}")


def count(record: dict, key: str) -> int:
    value = record.get(key)
    if not isinstance(value, str) or not re.fullmatch(r"[1-9][0-9]{0,9}", value):
        raise ValueError(f"Invalid Arch count: {key}")
    return int(value)


def require_lifecycle(receipt: dict, lock: dict) -> None:
    """Recheck the device's conclusion against this run's inputs and all three boots."""
    token = receipt["run_token"]
    cache = receipt["package_cache"]
    lifecycle = receipt.get("lifecycle")
    expect(lifecycle, verified=True, run_token=token, qa_package=receipt["qa_package"], manual_create=receipt["manual_create"],
           snapshot_id=lock["snapshot_id"], host_page_size=4096, hostname="w0207-arch-" + token[:12],
           seed_sha256=lock["artifact"]["sha256"], seed_size_bytes=lock["artifact"]["size_bytes"],
           guest_script_sha256=receipt["guest_script_sha256"], sandbox_probe_sha256=receipt["sandbox_probe_sha256"],
           first_boot="FIRST_PROVISION", authenticated_bridge_pty="34 116", package_stage="VERIFIED",
           reboot_cred_outcome="HIT", restore_cred_outcome="HIT", seed_restored=True, saf_independent_root=True,
           saf_transport="ANDROID_CONTENT_RESOLVER_DOWNLOADS")
    if "package_stage_error" in lifecycle:
        raise ValueError("Inconsistent package failure evidence")
    for stage in ("upgrade_stop", "reboot_stop", "saf_stop"):
        expect(lifecycle, **{stage: "CONFIRMED", stage + "_forced": False, stage + "_exit_code": 0})
    size = lifecycle.get("rootfs_logical_bytes")
    volume_digest = lifecycle.get("saf_root_volume_sha256")
    if type(size) is not int or size <= 0 or not isinstance(volume_digest, str) or not HEX.fullmatch(volume_digest):
        raise ValueError("Missing SAF volume evidence")
    expect(lifecycle, saf_restored_logical_bytes=size)
    expect(lifecycle.get("restore_identity"), distro="arch:rolling", default_user="orchdev",
           kernel_profile="full-smp-arm64", volume_format="RAW_SPARSE", strategy="EXPLICIT_KNOWN(USER_MODE_KERNEL)")
    kernel = lifecycle.get("kernel")
    expect(kernel, RUN_TOKEN=token, W0207_RC="0", GUEST_PAGE_SIZE="16384", LANDLOCK_ALLOW="1", LANDLOCK_DENY_ERRNO="13",
           SECCOMP_MODE="2", SECCOMP_DENY_ERRNO="1")
    count(kernel, "LANDLOCK_ABI")

    upgraded = lifecycle.get("packages")
    expect(upgraded, CACHE_MODE=cache["mode"], CACHE_SHA256=cache["sha256"],
           PACMAN_DOWNLOAD_TEMP_OWNER="alpm", PACMAN_CACHE_OWNER="root",
           UPGRADE_FINAL_STAGE="FINALIZED", INSTALL_STARTED="0",
           INSTALL_EVER_STARTED="1", INSTALL_COMPLETED="1",
           BACKUP_READY="1", BACKUP_KIND="config_and_metadata",
           BEFORE_MANIFEST_SHA256=lock["rootfs_inspection"]["installed_package_manifest_sha256"],
           PACMAN_BEFORE=lock["rootfs_inspection"]["package_versions"]["pacman"])
    if cache["mode"] == "offline":
        expect(upgraded, SYNC_DB_SHA256=cache["sync_db_sha256"])
    elif cache["mode"] == "https" and cache["sha256"] != "none":
        raise ValueError("Online HTTPS mode must not bind a local package cache")
    if count(upgraded, "UPGRADE_COUNT") > count(upgraded, "SIGNED_PLAN_COUNT"):
        raise ValueError("Too few signed packages in the upgrade plan")
    if count(upgraded, "VERIFIED_PACKAGES") < count(upgraded, "SIGNED_PLAN_COUNT"):
        raise ValueError("Not all planned packages were pre-verified before install")
    for operation, limit in (("SYNC", 3), ("DOWNLOAD", 3), ("INSTALL_UPGRADE", 1), ("INSTALL", 1)):
        prefix = "PACMAN_" + operation
        attempts = count(upgraded, prefix + "_ATTEMPTS")
        if attempts > limit:
            raise ValueError(f"Unexpected retries for {operation}")
        expect(upgraded, **{f"{prefix}_RC_{attempts}": "0"})
        if operation in ("DOWNLOAD", "INSTALL"):
            count(upgraded, prefix + "_LANDLOCK_COUNT")
            count(upgraded, prefix + "_SECCOMP_COUNT")
            if count(upgraded, prefix + "_CACHE_FILES") != count(upgraded, prefix + "_CACHE_ROOT_OWNED"):
                raise ValueError(f"Unexpected cache ownership for {operation}")

    expected = dict(RUN_TOKEN=token, W0207_RC="0", DOWNLOAD_USER="alpm", SIGNATURE_POLICY=POLICY, SUDO_PRESENT="0",
                    PACKAGE_SIGNATURE_VERIFIED="1", PENDING_UPGRADES="0",
                    PERSIST_SHA256=hashlib.sha256(f"orchestella w0207 arch {token}\n".encode()).hexdigest())
    refresh_mode = upgraded.get("MIRRORLIST_REFRESH")
    if refresh_mode == "signed_comments":
        expected.update(SYSTEM_CONFIG_UNCHANGED="0", MIRRORLIST_REFRESH="signed_comments",
                        MIRRORLIST_SHA256="f6b8e8a22e6cb5008fe86455c3ae24b2965f210162819dfc663dcf42c5433344")
    elif refresh_mode == "signed_comments_online":
        if cache["mode"] != "https":
            raise ValueError("Online comment refresh mode is only valid for HTTPS upgrades")
        expected.update(SYSTEM_CONFIG_UNCHANGED="0", MIRRORLIST_REFRESH="signed_comments_online")
    else:
        expected.update(SYSTEM_CONFIG_UNCHANGED="1", MIRRORLIST_REFRESH="unchanged")
    if count(upgraded, "INSTANCE_UID") < 1000:
        raise ValueError("Unexpected guest UID")
    for key in ("INSTANCE_UID", "SYSTEMD_VERSION", "GUEST_KERNEL", "PACMAN_VERSION", "PACKAGE_VERSION",
                "SIGNED_PLAN_COUNT", "MACHINE_ID_SHA256", "PACKAGE_SET_SHA256", "PLAN_SHA256",
                "SYNC_DB_SHA256", "SYNC_CORE_DB_SHA256", "TREE_SHA256", "MIRRORLIST_SHA256"):
        value = upgraded.get(key)
        if (not isinstance(value, str) or not value.strip() or value == "absent"
                or (key.endswith("_SHA256") and not HEX.fullmatch(value))):
            raise ValueError(f"Missing Arch guest state: {key}")
        expected.setdefault(key, value)
    if upgraded["PACKAGE_SET_SHA256"] == upgraded["BEFORE_MANIFEST_SHA256"]:
        raise ValueError("Guest package set unchanged")
    boots = set()
    for stage in ("packages", "seedless_reboot", "saf_seedless_restore"):
        state = lifecycle.get(stage)
        expect(state, **expected)
        boot = state.get("BOOT_ID_SHA256")
        if not isinstance(boot, str) or not HEX.fullmatch(boot) or boot in boots:
            raise ValueError(f"Missing or repeated boot ID for {stage}")
        boots.add(boot)


def prepare_w04_console(output: Path, probe: Path, token: str) -> None:
    """Prepare bounded, digest-checked terminal inputs. No device access or automatic verdict."""
    host = "w0207-arch-" + token[:12]
    directory = "/var/tmp/orchestella-w0207"
    setup = [f'(set -eu; umask 077; test "$(uname -n)" = {host}; test "$(id -u)" = 0',
             f"mkdir {directory}", f"cd {directory}"]
    for name, source in (("arch-guest.sh", PROBE_SCRIPT), ("sandbox-probe", probe)):
        data = source.read_bytes()
        packed = base64.encodebytes(gzip.compress(data, mtime=0)).decode("ascii")
        setup.extend([f"base64 -d <<'W0207_DATA' | gzip -d > {name}", packed.rstrip(), "W0207_DATA",
                      f"echo '{hashlib.sha256(data).hexdigest()}  {name}' | sha256sum -c -", f"chmod 700 {name}"])
    command = f"sh {directory}/arch-guest.sh {token} https none"
    setup.extend([f"{command} kernel </dev/null", f"{command} packages </dev/null", ")"])
    command = (f'test "$(uname -n)" = {host} && echo \'{qa.sha256_file(PROBE_SCRIPT)}  {directory}/arch-guest.sh\' '
               f'| sha256sum --status -c - && {command}')
    output.mkdir(parents=True, exist_ok=False)
    for name, text in (("01-upgrade", "\n".join(setup)), ("02-reboot", command + " seedless_reboot"),
                       ("03-restore", command + " saf_seedless_restore")):
        (output / f"{name}.txt").write_text(text + "\n", encoding="ascii", newline="\n")
    print(f"Manual W04 only. Create a NEW full-smp-arm64 Arch guest with host {host}, user orchdev, "
          "official mirror and no extra upgrades. Paste 01, stop normally, boot, paste 02, stop normally, "
          "export via SAF, import as a new UML copy, boot that copy and paste 03. No automated verdict.")


def residual_count(adb) -> int:
    listing = adb.run("shell", "ps", "-A", "-o", "PID,NAME,ARGS", timeout=20)
    if listing.returncode or len(listing.stdout.splitlines()) < 2 or not listing.stdout.lstrip().startswith("PID"):
        raise ValueError("Could not verify idle device")
    return len(previous.find_residual_uml_processes(listing.stdout))


def run(args: argparse.Namespace) -> int:
    alias = previous.validate_device_alias(args.device_alias)
    lock = load_snapshot_lock()
    artifact = lock["artifact"]
    require_pinned_archive(args.arch_tar, artifact)
    check_sandbox_probe(args.sandbox_probe)
    check_guest_script(PROBE_SCRIPT)
    if args.evidence_dir.resolve().is_relative_to(ROOT):
        raise ValueError("Use a new evidence directory outside the repository")
    token = secrets.token_hex(16)
    if getattr(args, "prepare_w04_console", False) is True:
        if (args.package_cache or args.sync_db_sha256 or args.skip_install or args.app_apk or args.test_apk
                or args.manual_create):
            raise ValueError("W04 manual preparation uses the official HTTPS mirror and takes no APKs")
        prepare_w04_console(args.evidence_dir, args.sandbox_probe, token)
        return 0
    qa_purpose = getattr(args, "qa_purpose", None) or QA_PURPOSE
    if qa_purpose not in ("w0207", "w0211") or not args.app_apk or not args.test_apk:
        raise ValueError("Automatic validation needs --app-apk and --test-apk for w0207 or w0211")
    target = qa.resolve_qa_target(
        purpose=qa_purpose, package=None, default_purpose=QA_PURPOSE,
        instrumentation_class=previous.INSTRUMENTATION_CLASS,
    )
    apk_proof = qa.verify_qa_apk_pair(args.app_apk, args.test_apk, target)
    payload_gate = verify_profile_payload(args.app_apk)
    cache_files, cache_info = package_cache(args.package_cache, args.sync_db_sha256)
    adb_path = resolve_adb_path(args.adb)
    serial = qa.resolve_unique_device(adb_path, args.serial)
    adb = previous._AdbClient(serial, adb_path=adb_path)
    facts = previous._collect_device_facts(adb, alias)
    if serial.startswith("emulator-"):
        facts["is_emulator"] = True
    require_physical_4k_arm64(facts)
    args.evidence_dir.mkdir(parents=True, exist_ok=False)
    receipt = {
        "stage": "candidate_verified",
        "run_token": token,
        "manual_create": args.manual_create,
        "package_cache": cache_info,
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
        if residual_count(adb):
            raise ValueError("W02·07 needs an idle device; a UML process is already running")
        previous.wait_for_thermal_cooldown(adb, previous.DEFAULT_MAX_TEMP_C)
        if not args.skip_install:
            qa.install_qa_candidate(
                adb, app_apk=args.app_apk, test_apk=args.test_apk, target=target,
                apk_proof=apk_proof, device_alias=alias,
            )
        qa.verify_installed_qa_candidate(
            adb, target=target, apk_proof=apk_proof, device_alias=alias, expected_staged_files={},
        )
        directory = f"files/w0207-inputs/{token}"
        inputs = {
            f"files/distro-inputs/{artifact['file_name']}": (args.arch_tar, artifact["sha256"]),
            f"{directory}/sandbox-probe": (args.sandbox_probe, receipt["sandbox_probe_sha256"]),
            f"{directory}/arch-guest.sh": (PROBE_SCRIPT, receipt["guest_script_sha256"]),
        }
        receipt["staging_seconds"] = {
            destination: upload_app_file(adb_path, serial, target.app_package, source, destination, digest)
            for destination, (source, digest) in inputs.items()
        }
        if cache_files:
            # A snapshot contains hundreds of tiny detached signatures. Each
            # upload owns a separate ADB client, nonce and verified destination.
            def stage(entry):
                name, (source, digest) = entry
                dest = f"{directory}/cache/{name}"
                return dest, upload_app_file(adb_path, serial, target.app_package, source, dest, digest)

            with ThreadPoolExecutor(max_workers=4) as pool:
                receipt["staging_seconds"].update(pool.map(stage, cache_files.items()))
            # Only the mounted subtree is accessible to the guest's alpm UID.
            adb.run("shell", f"run-as {target.app_package} sh -c 'cd {directory}/cache && "
                             "chmod 0444 */* && chmod 0555 . *'", timeout=60)
        if residual_count(adb):
            raise ValueError("Device became busy during staging")
        receipt["stage"] = "instrumentation"
        provenance.atomic_write_json(report, receipt)
        if args.manual_create:
            print(f"When the app opens, configure a NEW Arch Linux instance within 15 min. "
                  f"Select UML full SMP, official mirror, terminal only, user orchdev, hostname w0207-arch-{token[:12]}, "
                  "no sudo and no extra upgrades. Tap 创建实例 and leave 确认部署 to the probe.", flush=True)
        proc, result = previous._run_instrument(
            adb, ACTION, log_path=args.evidence_dir / "instrumentation.txt",
            extras={"w0207_run_token": token, "w0207_cache_mode": cache_info["mode"],
                    "w0207_cache_sha256": cache_info["sha256"], "w0207_manual_create": str(args.manual_create).lower()},
            instrumentation_component=target.instrumentation_component, timeout=21600,
        )
        receipt["instrumentation_result"] = result
        device_receipt = adb.run(
            "shell", "run-as", target.app_package, "cat", f"files/w0207-evidence/{token}.json",
            timeout=20, check=False,
        )
        if device_receipt.returncode == 0:
            receipt["lifecycle"] = json.loads(device_receipt.stdout)
        receipt["residual_process_count"] = residual_count(adb)
        if (proc.returncode or result["code"] != -1 or result.get("failed_lines") or result.get("short_msg")
                or result["result"].get("w0105_status") != "PASS" or result["result"].get("w0105_error")
                or result["result"].get("w0105_summary") != "w0207_arch_lifecycle_ok"):
            raise ValueError(previous._instrument_failure_detail(proc, result))
        if receipt["residual_process_count"]:
            raise ValueError("UML processes remain after validation")
        require_lifecycle(receipt, lock)
        verdict = expected_verdict_for_mode(cache_info["mode"])
        receipt["verdict"] = verdict
        receipt["online_verified"] = cache_info["mode"] == "https"
    except (OSError, ValueError, qa.QaGuardError, subprocess.SubprocessError, SystemExit) as exc:
        receipt["verdict"] = "FAIL"
        receipt["online_verified"] = False
        receipt["error"] = previous.sanitize_text(str(exc), max_len=900)
    finally:
        provenance.atomic_write_json(report, receipt)
    print(receipt["verdict"])
    return 0 if receipt["verdict"] in MODE_VERDICTS.values() else 1


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb")
    parser.add_argument("--serial")
    parser.add_argument("--device-alias", default="device-4k")
    parser.add_argument("--qa-purpose", default=QA_PURPOSE, choices=("w0207", "w0211"))
    parser.add_argument("--app-apk", type=Path)
    parser.add_argument("--test-apk", type=Path)
    parser.add_argument("--skip-install", action="store_true", help="require the exact verified APK pair already installed")
    parser.add_argument("--manual-create", action="store_true", help="configure a new instance by hand up to the deployment dialog")
    parser.add_argument("--prepare-w04-console", action="store_true", help="generate three manual W04 inputs only")
    parser.add_argument("--check-mirrors-only", action="store_true", help="metadata-only HTTPS HEAD check for Arch ARM mirrors")
    parser.add_argument("--package-cache", type=Path, help="external official package cache, organized as REPO/FILENAME")
    parser.add_argument("--sync-db-sha256", nargs=4, metavar=("CORE", "EXTRA", "ALARM", "AUR"),
                        help="offline only: independent official HTTPS SHA-256 values for REPO/REPO.db")
    for argument in ("arch-tar", "sandbox-probe", "evidence-dir"):
        parser.add_argument("--" + argument, type=Path, required=False)
    try:
        args = parser.parse_args()
        if args.check_mirrors_only:
            results = probe_online_mirrors()
            print(json.dumps(results, indent=2))
            return 0 if any(item["ok"] for item in results) else 1
        if not args.arch_tar or not args.sandbox_probe or not args.evidence_dir:
            raise ValueError("Missing required arguments: --arch-tar, --sandbox-probe, --evidence-dir")
        return run(args)
    except (OSError, ValueError, qa.QaGuardError, subprocess.SubprocessError) as exc:
        print(previous.sanitize_text(str(exc), max_len=300), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
