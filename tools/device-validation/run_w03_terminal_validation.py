#!/usr/bin/env python3
"""Run the isolated Wave 03 terminal experience probe and record its evidence."""

from __future__ import annotations

import argparse
from collections.abc import Callable
from contextlib import suppress
from datetime import datetime, timezone
import json
import math
import os
from pathlib import Path, PurePosixPath
import re
import secrets
import shlex
import shutil
import subprocess
import sys
import tempfile
from typing import Any, BinaryIO
import zipfile

import evidence_provenance as evidence
import qa_package_guard as qa
from avf_evidence_io import parse_json
from run_uml_matrix import validate_host_page_size
from run_w0105_full_validation import (
    ALPINE_ROOTFS_SHA256,
    ALPINE_ROOTFS_TAR,
    DEBIAN_ROOTFS_SHA256,
    DEBIAN_ROOTFS_TAR,
    UBUNTU_UML_ROOTFS_SHA256,
    UBUNTU_UML_ROOTFS_TAR,
    find_residual_uml_processes,
)


ROOT = Path(__file__).resolve().parents[2]
TARGET = qa.resolve_qa_target(
    purpose="w03",
    default_purpose="w03",
    instrumentation_class="io.github.nyzeep.orchestella.W03TerminalExperienceProbe",
)
MANIFEST_FILE = "candidate-manifest.json"
LEDGER_FILE = "ledger.jsonl"
PROBE_SCHEMA = "orchestella-w03-terminal-probe-v1"
EVIDENCE_SCHEMA = "orchestella-w03-terminal-validation-v1"
SUITES = ("v1", "pty-e2e")
PROBE_SCHEMA_V2 = "orchestella-w03-terminal-probe-v2"
EVIDENCE_SCHEMA_V2 = "orchestella-w03-terminal-validation-v2"
RESULT_PREFIX = "INSTRUMENTATION_RESULT: w03_terminal_result="
RESULT_MARKERS = (
    "INSTRUMENTATION_RESULT:", "INSTRUMENTATION_CODE:", "INSTRUMENTATION_FAILED:",
    "INSTRUMENTATION_ABORTED:", "onError:",
)
PHASES = (
    "typing", "color_flood", "scroll_2000", "landscape", "portrait",
    "font_resize", "session_switch", "reattach",
)
PHASES_V2 = (
    "typing", "color_flood", "pkg_output", "flood_ctrl_c", "sync_osc133",
    "scroll_2000", "landscape", "portrait", "font_resize", "session_switch", "reattach",
)
TYPING_ATTEMPTS = 100
MIN_COMPLETE_PERCENT = 90
MAX_REFRESH_DRIFT_HZ = 0.5
LATENCY_STAGES = ("submit_to_write", "write_to_echo", "echo_to_present", "submit_to_present")
QUEUE_FIELDS = ("submitted", "completed", "dropped", "max_depth", "saturated", "pump_chunks", "pump_chars")
SNAPSHOT_FIELDS = ("refresh_hz", "battery_temp_c", "battery_percent", "battery_plugged", "thermal_status", "pss_kb")
SNAPSHOT_FIELDS_V2 = (*SNAPSHOT_FIELDS, "uml_rss_kb", "uml_hwm_kb", "uml_proc_count")
LIFECYCLE_CHECK_FIELDS = (
    "pkg_mode", "pkg_ok", "ctrl_c_interrupted_early", "ctrl_c_latency_ms",
    "osc133_command_blocks", "decset_2026_frames",
    "stty_landscape_match", "stty_portrait_match",
    "font_sizes_verified", "font_stty_all_match",
    "drawer_new_ok", "drawer_rename_ok", "drawer_switch_ok", "drawer_close_ok",
    "reattach_bg_dwell_ms", "reattach_same_holder", "reattach_history_preserved",
)
LIFECYCLE_BOOL_FIELDS = (
    "pkg_ok", "ctrl_c_interrupted_early",
    "stty_landscape_match", "stty_portrait_match", "font_stty_all_match",
    "drawer_new_ok", "drawer_rename_ok", "drawer_switch_ok", "drawer_close_ok",
    "reattach_same_holder", "reattach_history_preserved",
)
EXPECTED_PKG_MODES = {
    "alpine": "alpine-offline-apk",
    "debian": "debian-offline-apt",
    "ubuntu": "ubuntu-online-apt",
}
MIN_REATTACH_BG_DWELL_MS = 30_000
MIN_OSC133_FULL_BLOCKS = 6
EXPECTED_FONT_SIZES = [12, 18, 14]
HOST_CHECK_FIELDS = (
    "residual_before_count", "residual_after_count",
    "residual_after_processes", "anr_detected", "logcat_file",
)
FIXTURE_TARGETS = {
    "alpine": ("files/w0206-apk-fixtures", "fixture-lock.json"),
    "debian": ("files/w0104-fixtures", "w0104-lock.json"),
}
SHA256_RE = re.compile(r"[0-9a-f]{64}")
SAFE_REL_PART_RE = re.compile(r"[A-Za-z0-9._@+~-]+")
LOGCAT_TS_RE = re.compile(r"\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}")
PERCENTILES = ("p50_ms", "p95_ms", "p99_ms")
SUMMARY_FIELDS = ("count", *PERCENTILES)
ROOTFS_PINS = {
    "alpine": (ALPINE_ROOTFS_TAR, ALPINE_ROOTFS_SHA256),
    "ubuntu": (UBUNTU_UML_ROOTFS_TAR, UBUNTU_UML_ROOTFS_SHA256),
    "debian": (DEBIAN_ROOTFS_TAR, DEBIAN_ROOTFS_SHA256),
}
ROOTFS_CACHE = "files/distro-inputs"
GUEST_PROFILES = {"alpine": "fast", "ubuntu": "full", "debian": "full"}
MAX_LONG = (1 << 63) - 1

CommandRunner = Callable[..., subprocess.CompletedProcess[str]]


class ValidationError(ValueError):
    """Fixed error codes and safe context for the host CLI."""


def run_command(
    cmd: list[str], *, check: bool = True, timeout: int = 120, stdin: BinaryIO | None = None,
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        cmd, check=check, timeout=timeout, stdin=stdin, capture_output=True, encoding="utf-8", errors="replace",
    )


class Adb:
    def __init__(self, adb_path: str, serial: str, run_cmd: CommandRunner) -> None:
        self.prefix = [adb_path, "-s", serial]
        self.run_cmd = run_cmd

    def run(self, *args: str, **options: Any) -> subprocess.CompletedProcess[str]:
        if args[0] == "shell":
            # adb joins these arguments into a remote command, including pm path output.
            args = ("shell", *(shlex.quote(arg) for arg in args[1:]))
        return self.run_cmd([*self.prefix, *args], **options)

    def stream_into_app(self, path: Path, destination: str) -> None:
        copy = f"umask 077 && cat > {shlex.quote(destination)}"
        cmd = f"run-as {TARGET.app_package} sh -c {shlex.quote(copy)}"
        with path.open("rb") as source:
            proc = self.run_cmd([*self.prefix, "shell", "-T", cmd], stdin=source, check=False, timeout=1800)
        if "chvt: can't find tty" in (proc.stdout or "") or "chvt: can't find tty" in (proc.stderr or ""):
            # Some OEM/Android 15 adbd builds fail `adb shell -T` when stdin is a regular file;
            # fall back to a unique /data/local/tmp transfer, copy under umask 077, and unlink immediately.
            remote_tmp = f"/data/local/tmp/w03-stage-{secrets.token_hex(12)}"
            try:
                self.run_cmd([*self.prefix, "push", str(path), remote_tmp], timeout=1800)
                copy_tmp = f"umask 077 && cat {shlex.quote(remote_tmp)} > {shlex.quote(destination)}"
                self.run("shell", "run-as", TARGET.app_package, "sh", "-c", copy_tmp, timeout=1800)
            finally:
                with suppress(OSError, subprocess.SubprocessError):
                    self.run("shell", "rm", "-f", remote_tmp, check=False, timeout=60)
        elif proc.returncode != 0:
            proc.check_returncode()


def _instrument_args(args: argparse.Namespace, token: str) -> list[str]:
    cmd = [
        "shell", "am", "instrument", "-w", "-r",
        "-e", "renderer", args.renderer, "-e", "distro", args.distro,
        "-e", "profile", args.profile, "-e", "run_token", token,
    ]
    if args.suite != "v1":
        cmd.extend(["-e", "suite", args.suite])
    if args.instance_id is not None:
        cmd.extend(["-e", "instance_id", args.instance_id])
    cmd.append(TARGET.instrumentation_component)
    return cmd


def _has_git_markers(directory: Path) -> bool:
    marker = directory / ".git"
    return marker.exists() or marker.is_symlink() or (
        (directory / "HEAD").is_file()
        and (directory / "objects").is_dir()
        and ((directory / "refs").is_dir() or (directory / "packed-refs").is_file())
    )


def _external_evidence_dir(path: Path) -> Path:
    absolute = Path(os.path.normpath(str(path.expanduser().absolute())))
    root = absolute.resolve()
    if any(
        location.is_relative_to(ROOT) or any(_has_git_markers(part) for part in (location, *location.parents))
        for location in {absolute, root}
    ):
        raise ValidationError("EVIDENCE_INSIDE_REPOSITORY: choose an external --evidence-dir")
    for name in (MANIFEST_FILE, LEDGER_FILE, ".evidence.lock"):
        entry = root / name
        if entry.is_symlink() or (entry.exists() and (not entry.is_file() or entry.stat().st_nlink != 1)):
            raise ValidationError(f"EVIDENCE_PATH_INVALID: {name}")
    return root


def _candidate(args: argparse.Namespace, run_cmd: CommandRunner) -> tuple[dict[str, Any], dict[str, Any]]:
    paths = {"app_apk": args.app_apk, "test_apk": args.test_apk}
    for path in paths.values():
        if not path.is_file():
            raise ValidationError("APK_MISSING: supply existing app and test APKs")
    before = {role: qa.sha256_file(path) for role, path in paths.items()}
    proof = qa.verify_qa_apk_pair(
        args.app_apk, args.test_apk, TARGET,
        apkanalyzer_path=args.apkanalyzer, aapt2_path=args.aapt2,
        apksigner_path=args.apksigner, run_cmd=run_cmd,
    )
    if any(proof[role]["sha256"] != sha256 for role, sha256 in before.items()):
        raise ValidationError("CANDIDATE_CHANGED: app or test APK bytes changed after preflight")
    commit = args.studio_commit or run_cmd(["git", "-C", str(ROOT), "rev-parse", "HEAD"], timeout=15).stdout.strip()
    if not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise ValidationError("STUDIO_COMMIT_INVALID: supply the full Studio commit SHA via --studio-commit")
    version = proof["app_apk"]["version_name"]
    app_sha256 = proof["app_apk"]["sha256"]
    embedded_commit = re.search(r"-qa\.w03\.([0-9a-f]{7,40})(?:\.dirty)?$", version)
    if not embedded_commit or not commit.startswith(embedded_commit[1]):
        raise ValidationError("STUDIO_COMMIT_MISMATCH: app versionName and Studio commit disagree")
    test_version = proof["test_apk"].get("version_name")
    if test_version != f"{version}-apk.{app_sha256}":
        raise ValidationError("TEST_APK_VERSION_MISMATCH")
    return proof, {
        "studio_commit": commit,
        "app_apk_sha256": app_sha256,
        "test_apk_sha256": proof["test_apk"]["sha256"],
        "app_version_name": version,
        "test_version_name": test_version,
        "signing_cert_sha256s": proof["signing_cert_sha256s"],
        "runner_sha256": qa.sha256_file(Path(__file__)),
        **proof["qa_target"],
    }


def _install_candidate(adb: Adb, args: argparse.Namespace, root: Path, proof: dict[str, Any]) -> None:
    # Install verified snapshots so a parallel Gradle build cannot replace an APK during adb install.
    with tempfile.TemporaryDirectory(prefix=".w03-install-", dir=root) as temp:
        app = Path(temp) / "app.apk"
        test = Path(temp) / "test.apk"
        for source, staged, role in ((args.app_apk, app, "app_apk"), (args.test_apk, test, "test_apk")):
            shutil.copyfile(source, staged)
            if qa.sha256_file(staged) != proof[role]["sha256"]:
                raise ValidationError("CANDIDATE_CHANGED: app or test APK bytes changed after preflight")
        qa.install_qa_candidate(
            adb, app_apk=app, test_apk=test, target=TARGET, apk_proof=proof,
            device_alias=args.device_alias,
        )


def _verify_installed(adb: Adb, proof: dict[str, Any], alias: str) -> None:
    installed = qa.verify_installed_qa_candidate(
        adb, target=TARGET, apk_proof=proof, device_alias=alias, expected_staged_files={},
    )
    for role in ("app", "test"):
        if len(installed[f"installed_{role}"]["apk_paths"]) != 1:
            raise ValidationError(f"INSTALLED_APK_SPLIT_UNVERIFIED: {role}")
    registration = adb.run("shell", "pm", "list", "instrumentation", TARGET.app_package, timeout=30)
    expected = f"instrumentation:{TARGET.instrumentation_component} (target={TARGET.app_package})"
    if expected not in registration.stdout.splitlines():
        raise ValidationError("INSTALLED_INSTRUMENTATION_MISMATCH: expected exact w03 registration")


def _validate_seed(distro: str, path: Path) -> dict[str, str]:
    filename, sha256 = ROOTFS_PINS[distro]
    if path.name != filename or not path.is_file() or qa.sha256_file(path) != sha256:
        raise ValidationError(f"ROOTFS_SEED_MISMATCH: {distro}")
    return {"filename": filename, "sha256": sha256}


def _app_file_matches(adb: Adb, name: str, sha256: str) -> bool:
    proc = adb.run("shell", "run-as", TARGET.app_package, "sha256sum", name, check=False, timeout=300)
    return proc.returncode == 0 and proc.stdout.split() == [sha256, name]


def _stage_seed(adb: Adb, path: Path, seed: dict[str, str], distro: str, token: str) -> None:
    dest = f"{ROOTFS_CACHE}/{seed['filename']}"
    sha256 = seed["sha256"]
    if _app_file_matches(adb, dest, sha256):
        return
    temp = f"{dest}.w03-{token}"
    app = ("shell", "run-as", TARGET.app_package)
    adb.run(*app, "mkdir", "-p", ROOTFS_CACHE, timeout=60)
    try:
        # Stream the file descriptor into app-private storage without a shared device staging area.
        # The remote command contains only a fixed package, a catalog filename, and a generated token.
        adb.stream_into_app(path, temp)
        if not _app_file_matches(adb, temp, sha256):
            raise ValidationError(f"ROOTFS_STAGE_DIGEST_MISMATCH: {distro}")
        adb.run(*app, "mv", "-fT", temp, dest, timeout=60)
        if not _app_file_matches(adb, dest, sha256):
            raise ValidationError(f"ROOTFS_CACHE_DIGEST_MISMATCH: {distro}")
    finally:
        with suppress(OSError, subprocess.SubprocessError):
            adb.run(*app, "rm", "-f", temp, check=False, timeout=60)


def _safe_rel_path(rel: Any, distro: str) -> str:
    if not isinstance(rel, str) or not rel or rel.startswith("/") or rel.endswith("/") or "\\" in rel:
        raise ValidationError(f"FIXTURES_PATH_INVALID: {distro}")
    parts = rel.split("/")
    if any(not part or part in {".", ".."} or not SAFE_REL_PART_RE.fullmatch(part) for part in parts):
        raise ValidationError(f"FIXTURES_PATH_INVALID: {distro}")
    return "/".join(parts)


def _verify_fixture_file(
    fixtures_dir: Path,
    base_resolved: Path,
    rel: Any,
    expected_sha256: Any,
    distro: str,
    *,
    expected_size: Any = None,
) -> tuple[str, Path, str]:
    norm_rel = _safe_rel_path(rel, distro)
    if not isinstance(expected_sha256, str) or not SHA256_RE.fullmatch(expected_sha256):
        raise ValidationError(f"FIXTURES_LOCK_INVALID: {distro}")
    if expected_size is not None and (type(expected_size) is not int or expected_size < 0):
        raise ValidationError(f"FIXTURES_LOCK_INVALID: {distro}")
    file_path = fixtures_dir / Path(*norm_rel.split("/"))
    if not file_path.is_file() or not file_path.resolve().is_relative_to(base_resolved):
        raise ValidationError(f"FIXTURES_FILE_MISSING: {norm_rel}")
    if expected_size is not None and file_path.stat().st_size != expected_size:
        raise ValidationError(f"FIXTURES_FILE_MISMATCH: {norm_rel}")
    if qa.sha256_file(file_path) != expected_sha256:
        raise ValidationError(f"FIXTURES_FILE_MISMATCH: {norm_rel}")
    return norm_rel, file_path, expected_sha256


def _parse_inrelease_sha256(text: str) -> list[tuple[str, int, str]]:
    entries: list[tuple[str, int, str]] = []
    in_sha256 = False
    for line in text.splitlines():
        if not in_sha256:
            if line.strip() == "SHA256:":
                in_sha256 = True
            continue
        if not line or not line[0].isspace():
            break
        match = re.fullmatch(r"\s+([0-9a-f]{64})\s+(\d+)\s+(\S+)\s*", line)
        if not match:
            raise ValidationError("FIXTURES_LOCK_INVALID: debian InRelease SHA256 entry invalid")
        entries.append((match[1], int(match[2]), match[3]))
    if not entries:
        raise ValidationError("FIXTURES_LOCK_INVALID: debian InRelease missing SHA256 index")
    return entries


def _validate_alpine_fixtures(
    fixtures_dir: Path, base_resolved: Path, lock: dict[str, Any],
) -> dict[str, tuple[Path, str]]:
    files = lock.get("files")
    if isinstance(files, dict) and files:
        items: list[tuple[Any, Any, Any]] = []
        for rel, meta in files.items():
            if isinstance(meta, dict):
                size = meta.get("size_bytes") if "size_bytes" in meta else meta.get("size")
                items.append((rel, meta.get("sha256"), size))
            elif isinstance(meta, str):
                items.append((rel, meta, None))
            else:
                raise ValidationError("FIXTURES_LOCK_INVALID: alpine")
    elif isinstance(files, list) and files:
        items = []
        for entry in files:
            if not isinstance(entry, dict):
                raise ValidationError("FIXTURES_LOCK_INVALID: alpine")
            rel = entry.get("path") if "path" in entry else entry.get("filename")
            size = entry.get("size_bytes") if "size_bytes" in entry else entry.get("size")
            items.append((rel, entry.get("sha256"), size))
    else:
        raise ValidationError("FIXTURES_LOCK_INVALID: alpine")

    staged: dict[str, tuple[Path, str]] = {}
    for rel, sha256, size in items:
        norm_rel, fp, digest = _verify_fixture_file(
            fixtures_dir, base_resolved, rel, sha256, "alpine", expected_size=size,
        )
        staged[norm_rel] = (fp, digest)
    return staged


def _validate_debian_fixtures(
    fixtures_dir: Path, base_resolved: Path, lock: dict[str, Any],
) -> dict[str, tuple[Path, str]]:
    repo = lock.get("offline_apt_repo")
    packages = lock.get("packages")
    base_image = lock.get("base_image")
    if (
        not isinstance(repo, dict)
        or not isinstance(packages, list) or not packages
        or not isinstance(base_image, dict)
    ):
        raise ValidationError("FIXTURES_LOCK_INVALID: debian")

    staged: dict[str, tuple[Path, str]] = {}
    repo_dir = _safe_rel_path(repo.get("path", "apt-repo"), "debian")

    keyring_rel, keyring_fp, keyring_sha = _verify_fixture_file(
        fixtures_dir, base_resolved,
        repo.get("public_keyring"), repo.get("public_keyring_sha256"), "debian",
    )
    staged[keyring_rel] = (keyring_fp, keyring_sha)

    inrelease_rel, inrelease_fp, inrelease_sha = _verify_fixture_file(
        fixtures_dir, base_resolved,
        repo.get("inrelease_path"), repo.get("inrelease_sha256"), "debian",
        expected_size=repo.get("inrelease_size"),
    )
    staged[inrelease_rel] = (inrelease_fp, inrelease_sha)

    inrelease_parent = PurePosixPath(inrelease_rel).parent
    index_count = 0
    for entry_sha, entry_size, entry_name in _parse_inrelease_sha256(inrelease_fp.read_text(encoding="utf-8")):
        child_rel = _safe_rel_path(entry_name, "debian")
        if child_rel in {"Release", "InRelease", "Release.gpg"}:
            # apt-ftparchive release . > Release can include a self-referencing Release entry.
            continue
        full_rel = str(inrelease_parent / child_rel)
        norm_rel, fp, digest = _verify_fixture_file(
            fixtures_dir, base_resolved, full_rel, entry_sha, "debian", expected_size=entry_size,
        )
        staged[norm_rel] = (fp, digest)
        index_count += 1
    if index_count == 0:
        raise ValidationError("FIXTURES_LOCK_INVALID: debian InRelease missing package index entries")

    for pkg in packages:
        if not isinstance(pkg, dict):
            raise ValidationError("FIXTURES_LOCK_INVALID: debian")
        pkg_rel = _safe_rel_path(pkg.get("filename"), "debian")
        norm_rel, fp, digest = _verify_fixture_file(
            fixtures_dir, base_resolved,
            f"{repo_dir}/{pkg_rel}", pkg.get("sha256"), "debian",
            expected_size=pkg.get("size"),
        )
        staged[norm_rel] = (fp, digest)

    tar_rel, tar_fp, tar_sha = _verify_fixture_file(
        fixtures_dir, base_resolved,
        base_image.get("tar_file", "base-image-arm64.tar"),
        base_image.get("tar_sha256"), "debian",
        expected_size=base_image.get("tar_size"),
    )
    staged[tar_rel] = (tar_fp, tar_sha)
    return staged


def _validate_fixtures(distro: str, fixtures_dir: Path) -> tuple[dict[str, Any], list[tuple[Path, str, str]]]:
    if distro not in FIXTURE_TARGETS:
        raise ValidationError(f"FIXTURES_UNSUPPORTED_FOR_DISTRO: {distro}")
    if not fixtures_dir.is_dir():
        raise ValidationError(f"FIXTURES_DIR_MISSING: {distro}")
    base_resolved = fixtures_dir.resolve()
    _, lock_name = FIXTURE_TARGETS[distro]
    lock_path = fixtures_dir / lock_name
    if not lock_path.is_file() or not lock_path.resolve().is_relative_to(base_resolved):
        raise ValidationError(f"FIXTURES_LOCK_MISSING: {distro}")
    try:
        lock = parse_json(lock_path.read_bytes())
    except ValueError:
        raise ValidationError(f"FIXTURES_LOCK_INVALID: {distro}") from None
    if not isinstance(lock, dict):
        raise ValidationError(f"FIXTURES_LOCK_INVALID: {distro}")
    lock_sha256 = qa.sha256_file(lock_path)

    if distro == "alpine":
        staged = _validate_alpine_fixtures(fixtures_dir, base_resolved, lock)
    else:
        staged = _validate_debian_fixtures(fixtures_dir, base_resolved, lock)
    staged[lock_name] = (lock_path, lock_sha256)

    entries = [(fp, rel, digest) for rel, (fp, digest) in sorted(staged.items())]
    meta = {
        "lock_file": lock_name,
        "lock_sha256": lock_sha256,
        "file_count": len(entries),
    }
    return meta, entries


def _stage_fixtures(adb: Adb, distro: str, entries: list[tuple[Path, str, str]], token: str) -> None:
    remote_root, _ = FIXTURE_TARGETS[distro]
    app = ("shell", "run-as", TARGET.app_package)
    created_dirs: set[str] = set()
    staged_any = False
    for local_path, rel_path, sha256 in entries:
        dest = f"{remote_root}/{rel_path}"
        if _app_file_matches(adb, dest, sha256):
            continue
        parent = dest.rsplit("/", 1)[0]
        if parent not in created_dirs:
            adb.run(*app, "mkdir", "-p", parent, timeout=60)
            created_dirs.add(parent)
        temp = f"{dest}.w03-{token}"
        try:
            adb.stream_into_app(local_path, temp)
            if not _app_file_matches(adb, temp, sha256):
                raise ValidationError(f"FIXTURES_STAGE_DIGEST_MISMATCH: {distro}")
            adb.run(*app, "mv", "-fT", temp, dest, timeout=60)
            if not _app_file_matches(adb, dest, sha256):
                raise ValidationError(f"FIXTURES_CACHE_DIGEST_MISMATCH: {distro}")
            staged_any = True
        finally:
            with suppress(OSError, subprocess.SubprocessError):
                adb.run(*app, "rm", "-f", temp, check=False, timeout=60)
    if staged_any:
        adb.run(*app, "chmod", "-R", "a+rX", remote_root, timeout=60)


def _detect_anr_or_fatal(logcat_text: str, package: str) -> bool:
    pkg_re = re.compile(rf"{re.escape(package)}(?:\.test)?(?=$|[\s(/:,])")
    anr_re = re.compile(rf"\bANR in\s+{pkg_re.pattern}")
    proc_re = re.compile(rf"Process:\s+{pkg_re.pattern}")
    fatal_window = 0
    for line in logcat_text.splitlines():
        if anr_re.search(line):
            return True
        if "FATAL EXCEPTION" in line:
            if pkg_re.search(line):
                return True
            fatal_window = 5
        elif fatal_window > 0:
            fatal_window -= 1
            if proc_re.search(line):
                return True
    return False


def _parse_completed_result(output: str) -> dict[str, Any]:
    lines = [line for line in output.splitlines() if line.strip()]
    final_lines = [line for line in lines if line.lstrip().startswith(RESULT_MARKERS)]
    if (
        len(final_lines) != 2 or final_lines != lines[-2:]
        or not final_lines[0].startswith(RESULT_PREFIX) or final_lines[1] != "INSTRUMENTATION_CODE: -1"
    ):
        details = []
        for line in lines:
            match = re.match(r"^INSTRUMENTATION_RESULT:\s*(w03_(?:stage|error))=([A-Za-z0-9_.,:=+/ -]{1,128})$", line.strip())
            if match:
                details.append(f"{match.group(1)}={match.group(2)}")
        suffix = f" ({', '.join(details)})" if details else ""
        raise ValidationError(f"PROBE_FINISH_INVALID: expected w03_terminal_result and RESULT_OK{suffix}")
    try:
        result = parse_json(final_lines[0][len(RESULT_PREFIX):].encode("utf-8"))
    except ValueError:
        raise ValidationError("PROBE_JSON_INVALID: expected one JSON object") from None
    return result


def _fields(value: Any, required: tuple[str, ...], path: str) -> None:
    if not isinstance(value, dict) or value.keys() != set(required):
        raise ValidationError(f"PROBE_FIELDS_INVALID: {path}")


def _count(value: Any, path: str) -> int:
    if type(value) is not int or not 0 <= value <= MAX_LONG:
        raise ValidationError(f"PROBE_COUNT_INVALID: {path}")
    return value


def _number(value: Any) -> bool:
    return (type(value) is int and -MAX_LONG <= value <= MAX_LONG) or (type(value) is float and math.isfinite(value))


def _quantile_count(summary: dict[str, Any], path: str) -> int:
    count = _count(summary["count"], f"{path}.count")
    values = [summary[key] for key in PERCENTILES]
    if count == 0:
        valid = all(value is None for value in values)
    else:
        valid = all(_number(value) and value >= 0 for value in values) and values[0] <= values[1] <= values[2]
    if not valid:
        raise ValidationError(f"PROBE_PERCENTILES_INVALID: {path}")
    return count


def _validate_snapshot(snapshot: dict[str, Any], path: str, *, suite: str = "v1") -> float:
    _fields(snapshot, SNAPSHOT_FIELDS_V2 if suite == "pty-e2e" else SNAPSHOT_FIELDS, path)
    refresh = snapshot["refresh_hz"]
    temperature = snapshot["battery_temp_c"]
    percent = snapshot["battery_percent"]
    if not _number(refresh) or refresh <= 0:
        raise ValidationError(f"PROBE_SNAPSHOT_INVALID: {path}.refresh_hz")
    if temperature is not None and not _number(temperature):
        raise ValidationError(f"PROBE_SNAPSHOT_INVALID: {path}.battery_temp_c")
    if percent is not None and (not _number(percent) or not 0 <= percent <= 100):
        raise ValidationError(f"PROBE_SNAPSHOT_INVALID: {path}.battery_percent")
    for field in ("battery_plugged", "thermal_status", "pss_kb"):
        if snapshot[field] is not None:
            _count(snapshot[field], f"{path}.{field}")
    if suite == "pty-e2e":
        for field in ("uml_rss_kb", "uml_hwm_kb"):
            if snapshot[field] is not None:
                _count(snapshot[field], f"{path}.{field}")
        _count(snapshot["uml_proc_count"], f"{path}.uml_proc_count")
    return refresh


def _validate_frames(frames: dict[str, Any], refresh_hz: float, path: str) -> None:
    _fields(frames, (
        *SUMMARY_FIELDS, "janky", "janky_ratio", "max_consecutive_janky", "dropped_reports", "frame_budget_ms",
    ), path)
    count = _quantile_count(frames, path)
    janky = _count(frames["janky"], f"{path}.janky")
    consecutive = _count(frames["max_consecutive_janky"], f"{path}.max_consecutive_janky")
    _count(frames["dropped_reports"], f"{path}.dropped_reports")
    budget = frames["frame_budget_ms"]
    ratio = frames["janky_ratio"]
    if not _number(budget) or budget <= 0 or not math.isclose(budget, 1000.0 / refresh_hz, rel_tol=1e-3):
        raise ValidationError(f"PROBE_FRAME_BUDGET_INVALID: {path}")
    if (
        not 0 <= consecutive <= janky <= count or count == 0 or (janky > 0 and consecutive == 0)
        or not _number(ratio) or not 0 <= ratio <= 1 or not math.isclose(ratio, janky / count)
    ):
        raise ValidationError(f"PROBE_FRAME_COUNTS_INVALID: {path}")


def _validate_phase(phase: dict[str, Any], name: str, *, suite: str = "v1") -> None:
    _fields(phase, ("latency", "queue", "frames", "start", "end", "attempted", "incomplete", "write_echo_overlaps"), name)
    attempted = _count(phase["attempted"], f"{name}.attempted")
    complete = attempted - _count(phase["incomplete"], f"{name}.incomplete")
    overlaps = _count(phase["write_echo_overlaps"], f"{name}.write_echo_overlaps")
    if attempted == 0 or overlaps > complete:
        raise ValidationError(f"PROBE_STIMULUS_COUNTS_INVALID: {name}")
    if name == "typing" and attempted != TYPING_ATTEMPTS:
        raise ValidationError(f"PROBE_TYPING_ATTEMPTS_MISMATCH: {name}")
    if complete * 100 < attempted * MIN_COMPLETE_PERCENT:
        raise ValidationError(f"PROBE_COMPLETION_RATE_TOO_LOW: {name}")
    if overlaps == complete:
        raise ValidationError(f"PROBE_WRITE_TO_ECHO_EMPTY: {name}")
    latency = phase["latency"]
    _fields(latency, LATENCY_STAGES, f"{name}.latency")
    for stage in LATENCY_STAGES:
        path = f"{name}.latency.{stage}"
        _fields(latency[stage], SUMMARY_FIELDS, path)
        expected_count = complete - overlaps if stage == "write_to_echo" else complete
        if _quantile_count(latency[stage], path) != expected_count:
            raise ValidationError(f"PROBE_LATENCY_COUNT_MISMATCH: {path}")
    _fields(phase["queue"], QUEUE_FIELDS, f"{name}.queue")
    for field in QUEUE_FIELDS:
        _count(phase["queue"][field], f"{name}.queue.{field}")
    if suite == "pty-e2e" and phase["queue"]["dropped"] != 0:
        raise ValidationError(f"PROBE_WRITE_QUEUE_DROPPED: {name}")
    start_hz = _validate_snapshot(phase["start"], f"{name}.start", suite=suite)
    end_hz = _validate_snapshot(phase["end"], f"{name}.end", suite=suite)
    if abs(start_hz - end_hz) > MAX_REFRESH_DRIFT_HZ:
        raise ValidationError(f"PROBE_REFRESH_RATE_DRIFT: {name}")
    _validate_frames(phase["frames"], start_hz, f"{name}.frames")


def _validate_lifecycle_checks(checks: Any, distro: str, profile: str) -> None:
    _fields(checks, LIFECYCLE_CHECK_FIELDS, "lifecycle_checks")
    if checks["pkg_mode"] != EXPECTED_PKG_MODES[distro]:
        raise ValidationError("PROBE_LIFECYCLE_INVALID: lifecycle_checks.pkg_mode")
    for field in LIFECYCLE_BOOL_FIELDS:
        if type(checks[field]) is not bool or checks[field] is not True:
            raise ValidationError(f"PROBE_LIFECYCLE_INVALID: lifecycle_checks.{field}")
    ctrl_c_latency = checks["ctrl_c_latency_ms"]
    if not _number(ctrl_c_latency) or ctrl_c_latency < 0:
        raise ValidationError("PROBE_LIFECYCLE_INVALID: lifecycle_checks.ctrl_c_latency_ms")
    osc_blocks = _count(checks["osc133_command_blocks"], "lifecycle_checks.osc133_command_blocks")
    if profile == "full" and osc_blocks < MIN_OSC133_FULL_BLOCKS:
        raise ValidationError("PROBE_LIFECYCLE_INVALID: lifecycle_checks.osc133_command_blocks")
    if _count(checks["decset_2026_frames"], "lifecycle_checks.decset_2026_frames") < 1:
        raise ValidationError("PROBE_LIFECYCLE_INVALID: lifecycle_checks.decset_2026_frames")
    sizes = checks["font_sizes_verified"]
    if (
        not isinstance(sizes, list)
        or len(sizes) != len(EXPECTED_FONT_SIZES)
        or any(type(v) is not int for v in sizes)
        or sizes != EXPECTED_FONT_SIZES
    ):
        raise ValidationError("PROBE_LIFECYCLE_INVALID: lifecycle_checks.font_sizes_verified")
    if _count(checks["reattach_bg_dwell_ms"], "lifecycle_checks.reattach_bg_dwell_ms") < MIN_REATTACH_BG_DWELL_MS:
        raise ValidationError("PROBE_LIFECYCLE_INVALID: lifecycle_checks.reattach_bg_dwell_ms")


def _validate_result(result: Any, binding: dict[str, Any], token: str) -> None:
    suite = binding.get("suite", "v1")
    if suite == "pty-e2e":
        _fields(
            result,
            ("schema", "suite", "run_token", "renderer", "distro", "profile", "phases", "lifecycle_checks"),
            "result",
        )
        expected = {
            "schema": PROBE_SCHEMA_V2,
            "suite": "pty-e2e",
            "run_token": token,
            **{field: binding[field] for field in ("renderer", "distro", "profile")},
        }
        for field, value in expected.items():
            if result[field] != value:
                raise ValidationError(f"PROBE_BINDING_MISMATCH: {field}")
        _fields(result["phases"], PHASES_V2, "phases")
        for name in PHASES_V2:
            _validate_phase(result["phases"][name], name, suite="pty-e2e")
        _validate_lifecycle_checks(result["lifecycle_checks"], binding["distro"], binding["profile"])
        return

    _fields(result, ("schema", "run_token", "renderer", "distro", "profile", "phases"), "result")
    expected = {"schema": PROBE_SCHEMA, "run_token": token, **{
        field: binding[field] for field in ("renderer", "distro", "profile")
    }}
    for field, value in expected.items():
        if result[field] != value:
            raise ValidationError(f"PROBE_BINDING_MISMATCH: {field}")
    _fields(result["phases"], PHASES, "phases")
    for name in PHASES:
        _validate_phase(result["phases"][name], name)


def _manifest(binding: dict[str, Any]) -> dict[str, Any]:
    schema = EVIDENCE_SCHEMA_V2 if binding.get("suite") == "pty-e2e" else EVIDENCE_SCHEMA
    return {"schema": schema, "binding": binding, "binding_sha256": evidence.compute_digest(binding)}


def _validate_host_checks(host_checks: Any, row_index: int) -> None:
    if (
        not isinstance(host_checks, dict)
        or host_checks.keys() != set(HOST_CHECK_FIELDS)
        or type(host_checks["residual_before_count"]) is not int
        or host_checks["residual_before_count"] != 0
        or type(host_checks["residual_after_count"]) is not int
        or host_checks["residual_after_count"] != 0
        or not isinstance(host_checks["residual_after_processes"], list)
        or host_checks["residual_after_processes"] != []
        or type(host_checks["anr_detected"]) is not bool
        or host_checks["anr_detected"] is not False
        or not isinstance(host_checks["logcat_file"], str)
        or not SAFE_REL_PART_RE.fullmatch(host_checks["logcat_file"])
    ):
        raise ValidationError(f"RESUME_LEDGER_HOST_CHECKS_INVALID: row {row_index}")


def _resume_tokens(ledger: Path, manifest: dict[str, Any]) -> set[str]:
    if ledger.exists() and ledger.stat().st_size:
        with ledger.open("rb") as source:
            source.seek(-1, 2)
            if source.read(1) != b"\n":
                raise ValidationError("RESUME_LEDGER_TRUNCATED: expected a complete JSONL record")
    tokens: set[str] = set()
    try:
        rows = evidence.load_jsonl_strict(ledger)
    except UnicodeError:
        raise ValidationError("RESUME_LEDGER_INVALID: expected UTF-8") from None
    is_v2 = manifest["schema"] == EVIDENCE_SCHEMA_V2
    expected_keys = {*manifest, "result", "result_sha256", "captured_at_utc"}
    if is_v2:
        expected_keys.add("host_checks")
    for index, row in enumerate(rows, 1):
        if row.keys() != expected_keys or any(
            row[field] != value for field, value in manifest.items()
        ):
            raise ValidationError(f"RESUME_LEDGER_BINDING_INVALID: row {index}")
        result = row["result"]
        token = result.get("run_token") if isinstance(result, dict) else None
        if not isinstance(token, str) or not re.fullmatch(r"[0-9a-f]{32}", token) or token in tokens:
            raise ValidationError(f"RESUME_LEDGER_TOKEN_INVALID: row {index}")
        _validate_result(result, manifest["binding"], token)
        if row["result_sha256"] != evidence.compute_digest(result):
            raise ValidationError(f"RESUME_LEDGER_DIGEST_INVALID: row {index}")
        if is_v2:
            _validate_host_checks(row["host_checks"], index)
        try:
            captured = datetime.fromisoformat(row["captured_at_utc"])
        except (ValueError, TypeError):
            raise ValidationError(f"RESUME_LEDGER_TIME_INVALID: row {index}") from None
        if captured.utcoffset() != timezone.utc.utcoffset(None):
            raise ValidationError(f"RESUME_LEDGER_TIME_INVALID: row {index}")
        tokens.add(token)
    return tokens


def _prepare_evidence(
    root: Path, binding: dict[str, Any], resume: bool,
) -> tuple[dict[str, Any] | None, set[str]]:
    path = root / MANIFEST_FILE
    ledger = root / LEDGER_FILE
    if not resume:
        if path.exists() or ledger.exists():
            raise ValidationError("EVIDENCE_ALREADY_EXISTS: choose a new --evidence-dir or use --resume")
        return None, set()
    if not path.is_file():
        raise ValidationError(f"RESUME_MANIFEST_MISSING: expected {MANIFEST_FILE}")
    try:
        recorded = parse_json(path.read_bytes())
    except ValueError:
        raise ValidationError("RESUME_MANIFEST_INVALID: invalid candidate manifest JSON") from None
    recorded_binding = recorded.get("binding") if isinstance(recorded, dict) else None
    if not isinstance(recorded_binding, dict) or recorded_binding.keys() != {*binding, "host_page_size"}:
        raise ValidationError("RESUME_MANIFEST_INVALID: unexpected candidate binding")
    for field, value in binding.items():
        if recorded_binding[field] != value:
            raise ValidationError(f"RESUME_BINDING_MISMATCH: {field}")
    page_size = recorded_binding["host_page_size"]
    if type(page_size) is not int or page_size not in (4096, 16384):
        raise ValidationError("RESUME_MANIFEST_INVALID: invalid host page size")
    if recorded != _manifest({**binding, "host_page_size": page_size}):
        raise ValidationError("RESUME_MANIFEST_INVALID: candidate digest or schema mismatch")
    return recorded, _resume_tokens(ledger, recorded)


def _connect_adb(args: argparse.Namespace, run_cmd: CommandRunner) -> tuple[Adb, int]:
    serial = qa.resolve_unique_device(args.adb, args.serial, run_cmd=run_cmd)
    if args.device_alias.casefold() == serial.casefold():
        raise ValidationError("DEVICE_ALIAS_MATCHES_SERIAL: use a non-identifying device alias")
    adb = Adb(args.adb, serial, run_cmd)
    page_output = adb.run("shell", "getconf", "PAGESIZE", timeout=20).stdout
    try:
        return adb, validate_host_page_size(page_output)
    except ValueError:
        raise ValidationError("HOST_PAGE_SIZE_INVALID: expected Android host page size 4096 or 16384") from None


def _run_probe(
    args: argparse.Namespace,
    root: Path,
    proof: dict[str, Any],
    binding: dict[str, Any],
    run_cmd: CommandRunner,
    fixture_entries: list[tuple[Path, str, str]] | None = None,
) -> None:
    with evidence.EvidenceDirLock(root):
        _external_evidence_dir(root)
        recorded, tokens = _prepare_evidence(root, binding, args.resume)
        adb, page_size = _connect_adb(args, run_cmd)
        if recorded is not None and recorded["binding"]["host_page_size"] != page_size:
            raise ValidationError("RESUME_BINDING_MISMATCH: host_page_size")
        manifest = _manifest({**binding, "host_page_size": page_size})
        if recorded is None:
            evidence.atomic_write_json(root / MANIFEST_FILE, manifest, allow_overwrite=False)
        if not args.skip_install:
            _install_candidate(adb, args, root, proof)
        _verify_installed(adb, proof, args.device_alias)
        token = secrets.token_hex(16)
        if token in tokens:
            raise ValidationError("RUN_TOKEN_REUSED: could not generate a unique probe token")
        if args.seed is not None:
            _stage_seed(adb, args.seed, binding["seed"], args.distro, token)
        if fixture_entries:
            _stage_fixtures(adb, args.distro, fixture_entries, token)
        is_v2 = args.suite == "pty-e2e"
        start_ts = ""
        if is_v2:
            ps_before = adb.run("shell", "ps", "-A", "-o", "PID,NAME,ARGS", timeout=30)
            residual_before = find_residual_uml_processes(ps_before.stdout)
            if residual_before:
                raise ValidationError(
                    f"RESIDUAL_UML_PROCESSES_BEFORE_RUN: {len(residual_before)} active UML process(es)"
                )
            start_ts = adb.run("shell", "date", "+%m-%d %H:%M:%S.000", timeout=20).stdout.strip()
        proc = adb.run(*_instrument_args(args, token), timeout=args.timeout)
        host_checks: dict[str, Any] | None = None
        if is_v2:
            ps_after = adb.run("shell", "ps", "-A", "-o", "PID,NAME,ARGS", timeout=30)
            residual_after = find_residual_uml_processes(ps_after.stdout)
            if len(residual_after) != 0:
                raise ValidationError(
                    f"RESIDUAL_UML_PROCESSES_AFTER_RUN: {len(residual_after)} residual UML process(es)"
                )
            logcat_args = ["shell", "logcat", "-d", "-b", "crash", "-b", "system", "-b", "main"]
            if LOGCAT_TS_RE.fullmatch(start_ts):
                logcat_args.extend(["-t", start_ts])
            else:
                logcat_args.extend(["-t", "500"])
            logcat_proc = adb.run(*logcat_args, check=True, timeout=30)
            logcat_file = root / f"run-{token}-logcat.txt"
            if logcat_file.is_symlink():
                raise ValidationError(f"EVIDENCE_PATH_INVALID: {logcat_file.name}")
            logcat_file.write_text(logcat_proc.stdout, encoding="utf-8")
            anr_detected = _detect_anr_or_fatal(logcat_proc.stdout, TARGET.app_package)
            if anr_detected:
                raise ValidationError(f"ANR_DETECTED: {TARGET.app_package}")
            host_checks = {
                "residual_before_count": 0,
                "residual_after_count": 0,
                "residual_after_processes": [],
                "anr_detected": False,
                "logcat_file": logcat_file.name,
            }
        result = _parse_completed_result(proc.stdout)
        _validate_result(result, binding, token)
        _verify_installed(adb, proof, args.device_alias)
        _external_evidence_dir(root)
        record: dict[str, Any] = {
            **manifest,
            "captured_at_utc": datetime.now(timezone.utc).isoformat(),
            "result": result,
            "result_sha256": evidence.compute_digest(result),
        }
        if host_checks is not None:
            record["host_checks"] = host_checks
        evidence.append_jsonl_atomic(root / LEDGER_FILE, [record])
    print(f"W03 terminal probe recorded for {args.device_alias} ({page_size} bytes)")


def _parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--device-alias", required=True, help="Stable, non-identifying device alias")
    parser.add_argument("--renderer", required=True, choices=("textview", "canvas"))
    parser.add_argument("--distro", required=True, choices=("alpine", "ubuntu", "debian"))
    parser.add_argument("--profile", required=True, choices=("fast", "full"))
    parser.add_argument("--suite", choices=SUITES, default="v1", help="Validation suite (v1 default, or pty-e2e)")
    parser.add_argument("--fixtures-dir", type=Path, help="Optional offline package fixtures directory (alpine/debian)")
    parser.add_argument("--instance-id", help="Optional target instance identifier ([A-Za-z0-9._-]{1,64})")
    parser.add_argument("--evidence-dir", type=Path, help="Evidence directory outside Git repositories")
    parser.add_argument("--app-apk", type=Path, help="Candidate w03 app APK")
    parser.add_argument("--test-apk", type=Path, help="Candidate w03 instrumentation APK")
    parser.add_argument("--studio-commit", help="Full candidate commit SHA (default: current Studio HEAD)")
    parser.add_argument("--seed", type=Path, help="Optional pinned rootfs archive for the selected distro")
    parser.add_argument("--adb", default="adb", help="Path to adb")
    parser.add_argument("--serial", help="Select an ADB device if more than one is authorized")
    parser.add_argument("--apkanalyzer", help="Path to apkanalyzer")
    parser.add_argument("--aapt2", help="Path to aapt2 (manifest inspection fallback)")
    parser.add_argument("--apksigner", help="Path to apksigner")
    parser.add_argument("--resume", action="store_true", help="Append another run with identical candidate and device binding")
    parser.add_argument("--skip-install", action="store_true", help="Verify the exact candidate already installed")
    parser.add_argument("--timeout", type=int, default=1800, help="Instrumentation timeout in seconds")
    parser.add_argument("--dry-run", action="store_true", help="Print the plan and verify supplied APKs offline")
    return parser


def main(argv: list[str] | None = None, *, run_cmd: CommandRunner = run_command) -> int:
    parser = _parser()
    args = parser.parse_args(argv)
    if not re.fullmatch(r"[A-Za-z0-9._-]{1,48}", args.device_alias):
        parser.error("--device-alias must contain 1–48 ASCII letters, digits, dots, underscores or hyphens")
    if args.timeout < 1:
        parser.error("--timeout must be positive")
    if bool(args.app_apk) != bool(args.test_apk) or (not args.dry_run and not args.app_apk):
        parser.error("supply both --app-apk and --test-apk")
    if not args.dry_run and not args.evidence_dir:
        parser.error("--evidence-dir is required for a probe run")
    if args.resume and (not args.evidence_dir or not args.app_apk):
        parser.error("--resume requires --evidence-dir, --app-apk and --test-apk")
    try:
        if re.fullmatch(r"[0-9]{1,3}(?:\.[0-9]{1,3}){3}", args.device_alias):
            raise ValidationError("DEVICE_ALIAS_IPV4_FORBIDDEN: use a non-identifying device alias")
        if args.instance_id is not None and not re.fullmatch(r"[A-Za-z0-9._-]{1,64}", args.instance_id):
            raise ValidationError("INSTANCE_ID_INVALID: expected 1-64 characters matching [A-Za-z0-9._-]")
        if args.profile != GUEST_PROFILES[args.distro]:
            raise ValidationError(f"GUEST_PROFILE_UNSUPPORTED: expected {args.distro}/{GUEST_PROFILES[args.distro]}")
        root = _external_evidence_dir(args.evidence_dir) if args.evidence_dir else None
        proof, candidate = _candidate(args, run_cmd) if args.app_apk else ({}, {})
        seed = _validate_seed(args.distro, args.seed) if args.seed is not None else None
        fixtures_meta: dict[str, Any] | None = None
        fixture_entries: list[tuple[Path, str, str]] = []
        if args.fixtures_dir is not None:
            fixtures_meta, fixture_entries = _validate_fixtures(args.distro, args.fixtures_dir)
        binding: dict[str, Any] = {
            **candidate, "device_alias": args.device_alias, "renderer": args.renderer,
            "distro": args.distro, "profile": args.profile, "seed": seed,
        }
        if args.suite != "v1":
            binding["suite"] = args.suite
            binding["fixtures"] = fixtures_meta
            binding["instance_id"] = args.instance_id
        else:
            if fixtures_meta is not None:
                binding["fixtures"] = fixtures_meta
            if args.instance_id is not None:
                binding["instance_id"] = args.instance_id
        if args.dry_run:
            if root is not None:
                _prepare_evidence(root, binding, args.resume)
            plan: dict[str, Any] = {
                "mode": "dry_run",
                "device_alias": args.device_alias,
                "instrumentation_args": _instrument_args(args, "<32-lowercase-hex>"),
                "candidate": candidate or None,
                "seed": seed,
            }
            if args.suite != "v1":
                plan["suite"] = args.suite
            if args.suite != "v1" or fixtures_meta is not None:
                plan["fixtures"] = fixtures_meta
            if args.suite != "v1" or args.instance_id is not None:
                plan["instance_id"] = args.instance_id
            print(json.dumps(plan))
        else:
            assert root is not None
            _run_probe(args, root, proof, binding, run_cmd, fixture_entries=fixture_entries)
    except ValidationError as exc:
        print(str(exc), file=sys.stderr)
        return 1
    except (qa.QaGuardError, evidence.EvidenceProvenanceError) as exc:
        print(exc.code, file=sys.stderr)
        return 1
    except subprocess.TimeoutExpired:
        print("COMMAND_TIMEOUT", file=sys.stderr)
        return 1
    except subprocess.CalledProcessError as exc:
        print(f"COMMAND_FAILED: exit {exc.returncode}", file=sys.stderr)
        return 1
    except (OSError, zipfile.BadZipFile):
        print("FILE_OR_EXECUTABLE_ERROR", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
