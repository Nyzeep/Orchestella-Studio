#!/usr/bin/env python3
"""Run the isolated Wave 03 terminal experience probe and record its evidence."""

from __future__ import annotations

import argparse
from collections.abc import Callable
from contextlib import suppress
from datetime import datetime, timezone
import json
import math
from pathlib import Path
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
RESULT_PREFIX = "INSTRUMENTATION_RESULT: w03_terminal_result="
RESULT_MARKERS = (
    "INSTRUMENTATION_RESULT:", "INSTRUMENTATION_CODE:", "INSTRUMENTATION_FAILED:",
    "INSTRUMENTATION_ABORTED:", "onError:",
)
PHASES = (
    "typing", "color_flood", "scroll_2000", "landscape", "portrait",
    "font_resize", "session_switch", "reattach",
)
TYPING_ATTEMPTS = 100
MIN_COMPLETE_PERCENT = 90
MAX_REFRESH_DRIFT_HZ = 0.5
LATENCY_STAGES = ("submit_to_write", "write_to_echo", "echo_to_present", "submit_to_present")
QUEUE_FIELDS = ("submitted", "completed", "dropped", "max_depth", "saturated", "pump_chunks", "pump_chars")
SNAPSHOT_FIELDS = ("refresh_hz", "battery_temp_c", "battery_percent", "battery_plugged", "thermal_status", "pss_kb")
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
            self.run_cmd([*self.prefix, "shell", "-T", cmd], stdin=source, timeout=1800)


def _instrument_args(args: argparse.Namespace, token: str) -> list[str]:
    return [
        "shell", "am", "instrument", "-w", "-r",
        "-e", "renderer", args.renderer, "-e", "distro", args.distro,
        "-e", "profile", args.profile, "-e", "run_token", token,
        TARGET.instrumentation_component,
    ]


def _has_git_markers(directory: Path) -> bool:
    marker = directory / ".git"
    return marker.exists() or marker.is_symlink() or (
        (directory / "HEAD").is_file()
        and (directory / "objects").is_dir()
        and ((directory / "refs").is_dir() or (directory / "packed-refs").is_file())
    )


def _external_evidence_dir(path: Path) -> Path:
    absolute = path.expanduser().absolute()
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


def _parse_completed_result(output: str) -> dict[str, Any]:
    lines = [line for line in output.splitlines() if line.strip()]
    final_lines = [line for line in lines if line.lstrip().startswith(RESULT_MARKERS)]
    if (
        len(final_lines) != 2 or final_lines != lines[-2:]
        or not final_lines[0].startswith(RESULT_PREFIX) or final_lines[1] != "INSTRUMENTATION_CODE: -1"
    ):
        raise ValidationError("PROBE_FINISH_INVALID: expected w03_terminal_result and RESULT_OK")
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


def _validate_snapshot(snapshot: dict[str, Any], path: str) -> float:
    _fields(snapshot, SNAPSHOT_FIELDS, path)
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


def _validate_phase(phase: dict[str, Any], name: str) -> None:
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
    start_hz = _validate_snapshot(phase["start"], f"{name}.start")
    end_hz = _validate_snapshot(phase["end"], f"{name}.end")
    if abs(start_hz - end_hz) > MAX_REFRESH_DRIFT_HZ:
        raise ValidationError(f"PROBE_REFRESH_RATE_DRIFT: {name}")
    _validate_frames(phase["frames"], start_hz, f"{name}.frames")


def _validate_result(result: Any, binding: dict[str, Any], token: str) -> None:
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
    return {"schema": EVIDENCE_SCHEMA, "binding": binding, "binding_sha256": evidence.compute_digest(binding)}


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
    for index, row in enumerate(rows, 1):
        if row.keys() != {*manifest, "result", "result_sha256", "captured_at_utc"} or any(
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
        proc = adb.run(*_instrument_args(args, token), timeout=args.timeout)
        result = _parse_completed_result(proc.stdout)
        _validate_result(result, binding, token)
        _verify_installed(adb, proof, args.device_alias)
        _external_evidence_dir(root)
        evidence.append_jsonl_atomic(root / LEDGER_FILE, [{
            **manifest,
            "captured_at_utc": datetime.now(timezone.utc).isoformat(),
            "result": result,
            "result_sha256": evidence.compute_digest(result),
        }])
    print(f"W03 terminal probe recorded for {args.device_alias} ({page_size} bytes)")


def _parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--device-alias", required=True, help="Stable, non-identifying device alias")
    parser.add_argument("--renderer", required=True, choices=("textview", "canvas"))
    parser.add_argument("--distro", required=True, choices=("alpine", "ubuntu", "debian"))
    parser.add_argument("--profile", required=True, choices=("fast", "full"))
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
        if args.profile != GUEST_PROFILES[args.distro]:
            raise ValidationError(f"GUEST_PROFILE_UNSUPPORTED: expected {args.distro}/{GUEST_PROFILES[args.distro]}")
        root = _external_evidence_dir(args.evidence_dir) if args.evidence_dir else None
        proof, candidate = _candidate(args, run_cmd) if args.app_apk else ({}, {})
        seed = _validate_seed(args.distro, args.seed) if args.seed is not None else None
        binding = {
            **candidate, "device_alias": args.device_alias, "renderer": args.renderer,
            "distro": args.distro, "profile": args.profile, "seed": seed,
        }
        if args.dry_run:
            if root is not None:
                _prepare_evidence(root, binding, args.resume)
            print(json.dumps({
                "mode": "dry_run",
                "device_alias": args.device_alias,
                "instrumentation_args": _instrument_args(args, "<32-lowercase-hex>"),
                "candidate": candidate or None,
                "seed": seed,
            }))
        else:
            assert root is not None
            _run_probe(args, root, proof, binding, run_cmd)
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
