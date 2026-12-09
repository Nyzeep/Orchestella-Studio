#!/usr/bin/env python3
"""Host-side real-device runner for W04.10 UML SHM vs ZRLE 4-scenario paired AB/BA benchmark.

Drives ``W04ShmAbBenchmarkProbe`` inside the isolated QA package
``io.github.nyzeep.orchestella.qa.w04`` on a single authorized 4 KB ARM64 Android
device, collects sanitized JSONL/JSON evidence, PNG screenshots, optional 10 s demo
screenrecord MP4, and filtered logcat strictly outside the git repository, computes
paired SHM-vs-ZRLE aggregate tables, checks for zero residual UML/GPU/compositor/
Blender/SHM-capture processes, and unconditionally restores ``svc power stayon false``.
"""

from __future__ import annotations

import argparse
import base64
from contextlib import suppress
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import statistics
import subprocess
import sys
import threading
import time
from typing import Any

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import qa_package_guard as qa_guard  # noqa: E402

W04_QA_PACKAGE = "io.github.nyzeep.orchestella.qa.w04"
W04_10_PROBE_CLASS = "io.github.nyzeep.orchestella.W04ShmAbBenchmarkProbe"
W04_10_RESULT_KEY = "w04_10_result"
W04_10_FALLBACK_PATH = "files/w04-10-probe-result.json"
W04_10_JSONL_PATH = "files/w04-10-ab-results.jsonl"
W04_10_DEMO_FLAG_PATH = "files/w04-10-demo-ready.flag"
DEVICE_DEMO_MP4_PATH = "/data/local/tmp/w04-10-shm-demo.mp4"
HOST_DEMO_MP4_NAME = "w04-10-shm-demo.mp4"

VALID_SCENARIOS = ("static", "terminal", "drag", "blender_3d")
KNOWN_PNG_ARTIFACTS = (
    "w04-10-shm-desktop.png",
    "w04-10-shm-blender.png",
    "w04-10-zrle-blender.png",
)
RESIDUAL_TOKENS = (
    "libuml_vk_host",
    "libuml_kernel",
    "libuml_stub",
    "libuml_net",
    "libuml_passt",
    "labwc",
    "wayvnc",
    "blender",
    "orchestella-shm-capture",
)
LOGCAT_BENCH_TAGS = (
    "OrchestellaShmBench",
    "OrchestellaRfbBench",
    "OrchestellaRenderBench",
    "OrchestellaGles",
    "W04ShmAbBenchProbe",
    "OrchestellaUmlLauncher",
)

ALLOWED_HEX64_KEYS = frozenset({
    "sha256",
    "apk_sha256",
    "app_apk_sha256",
    "test_apk_sha256",
    "installed_app_sha256",
    "installed_test_sha256",
    "runner_sha256",
    "expected_sha256",
    "actual_sha256",
})

SENSITIVE_KEY_NAMES = frozenset({
    "serial",
    "adb_serial",
    "device_serial",
    "model",
    "device_model",
    "build_model",
    "product_model",
    "bridge_token",
    "auth_token",
    "gpu_token",
    "token",
    "secret",
    "password",
    "ip_address",
    "mac_address",
})

AGGREGATE_NUMERIC_METRICS = (
    "rx_frames",
    "rx_fps",
    "presented_frames",
    "presented_fps",
    "dropped_frames",
    "first_frame_ms",
    "switch_to_first_frame_ms",
    "frame_interval_p50_ms",
    "frame_interval_p95_ms",
    "overdue_60hz_pct",
    "max_overdue_streak",
    "present_ms",
    "input_to_display_p50_ms",
    "input_to_display_p95_ms",
    "app_cpu_pct",
    "uml_cpu_pct",
    "gpu_cpu_pct",
    "app_pss_mb",
    "uml_rss_mb",
    "total_pss_mb",
    "thermal_start_c",
    "thermal_end_c",
    "thermal_peak_c",
)

SHM_EXTRA_METRICS = (
    "shm_dirty_frames",
    "shm_full_frames",
    "shm_invalid_frames",
    "shm_torn_retries",
)

_SHA256_HEX_RE = re.compile(r"^[0-9a-fA-F]{64}$")
_HEX_64_RE = re.compile(r"\b[0-9a-fA-F]{64}\b")
_MODEL_KV_RE = re.compile(r"\b(?:model|device|product):[^\s,;]+", re.IGNORECASE)
_MAC_RE = re.compile(r"\b(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}\b")
_IPV4_RE = re.compile(
    r"\b(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?[0-9])"
    r"(?:\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?[0-9])){3}\b"
)
_TOKEN_KV_RE = re.compile(r"(?i)\b(token|secret|password)\s*([=:])\s*([^\s\"',;]+)")
_SAFE_PNG_NAME_RE = re.compile(r"^w04-10-[A-Za-z0-9._-]{1,64}\.png$")
_SERIAL_RE = re.compile(r"^[A-Za-z0-9._:-]{1,128}$")
_INSTANCE_ID_RE = re.compile(r"^[A-Za-z0-9._-]{1,64}$")
_ALIAS_RE = re.compile(r"^[a-z0-9][a-z0-9._-]{0,31}$")
PNG_MAGIC = b"\x89PNG\r\n\x1a\n"


class Rejected(Exception):
    """Fail-closed validation or precondition error."""


def validate_w04_qa_package(package: str | None) -> qa_guard.QaTargetSpec:
    if not isinstance(package, str) or not package.strip():
        raise Rejected("PACKAGE_REJECTED")
    try:
        target = qa_guard.resolve_qa_target(
            package=package.strip(),
            default_purpose="w04",
            instrumentation_class=W04_10_PROBE_CLASS,
        )
    except qa_guard.QaGuardError as error:
        raise Rejected(error.code) from None
    if target.app_package != W04_QA_PACKAGE:
        raise Rejected("PACKAGE_NOT_W04_QA")
    return target


def validate_scenarios(raw: str | None) -> list[str]:
    if not isinstance(raw, str) or not raw.strip():
        raise Rejected("SCENARIOS_EMPTY")
    seen: list[str] = []
    for token in raw.split(","):
        cleaned = token.strip().lower()
        if not cleaned:
            continue
        if cleaned not in VALID_SCENARIOS:
            raise Rejected(f"INVALID_SCENARIO:{cleaned}")
        if cleaned not in seen:
            seen.append(cleaned)
    if not seen:
        raise Rejected("SCENARIOS_EMPTY")
    return seen


def validate_bounded_int(value: int, min_val: int, max_val: int, error_code: str) -> int:
    if isinstance(value, bool) or not isinstance(value, int):
        raise Rejected(error_code)
    if value < min_val or value > max_val:
        raise Rejected(error_code)
    return value


def validate_device_alias(raw: str | None) -> str:
    val = (raw or "device-4k").strip()
    if not _ALIAS_RE.fullmatch(val):
        raise Rejected("INVALID_DEVICE_ALIAS")
    return val


def validate_evidence_dir(raw_dir: str | Path | None) -> Path:
    if raw_dir is None or not str(raw_dir).strip():
        raise Rejected("EVIDENCE_DIR_REQUIRED")
    raw_path = Path(raw_dir)
    if raw_path.is_symlink():
        raise Rejected("EVIDENCE_DIR_SYMLINK")
    resolved = raw_path.resolve()
    repo_root = Path(__file__).resolve().parents[2].resolve()
    try:
        resolved.relative_to(repo_root)
    except ValueError:
        pass
    else:
        raise Rejected("EVIDENCE_DIR_INSIDE_REPO")
    return resolved


def validate_page_size(raw_output: str | None) -> int:
    text = (raw_output or "").strip()
    first = text.splitlines()[0].strip() if text else ""
    if not first.isdigit():
        raise Rejected("HOST_PAGE_SIZE_INVALID")
    page_size = int(first)
    if page_size != 4096:
        raise Rejected("HOST_PAGE_SIZE_NOT_4K")
    return page_size


def find_residual_processes(ps_output: str | None) -> list[dict[str, Any]]:
    found: list[dict[str, Any]] = []
    for raw in (ps_output or "").splitlines():
        line = raw.strip()
        if not line:
            continue
        for token in RESIDUAL_TOKENS:
            if token in line:
                parts = line.split()
                pid = None
                for part in parts:
                    if part.isdigit():
                        pid = int(part)
                        break
                found.append({
                    "pid": pid,
                    "token": token,
                    "summary": " ".join(parts[:4])[:120],
                })
                break
    return found


def sanitize_text(text: str, *, forbidden_literals: tuple[str, ...] = ()) -> str:
    if not isinstance(text, str):
        return text
    cleaned = text
    for literal in forbidden_literals:
        if isinstance(literal, str) and len(literal) >= 4:
            cleaned = cleaned.replace(literal, "[REDACTED]")
    cleaned = _MODEL_KV_RE.sub("[REDACTED_DEVICE_PROP]", cleaned)
    cleaned = _HEX_64_RE.sub("[REDACTED_TOKEN64]", cleaned)
    cleaned = _MAC_RE.sub("[REDACTED_MAC]", cleaned)
    cleaned = _TOKEN_KV_RE.sub(r"\1\2[REDACTED]", cleaned)

    def _mask_ip(match: re.Match[str]) -> str:
        ip = match.group(0)
        return ip if ip in ("127.0.0.1", "10.0.2.2") else "[REDACTED_IP]"

    cleaned = _IPV4_RE.sub(_mask_ip, cleaned)
    return cleaned


def sanitize_value(
    value: Any,
    *,
    key: str | None = None,
    forbidden_literals: tuple[str, ...] = (),
) -> Any:
    if isinstance(value, dict):
        sanitized: dict[str, Any] = {}
        for k, v in value.items():
            k_str = str(k)
            if k_str.lower() in SENSITIVE_KEY_NAMES:
                continue
            sanitized[k_str] = sanitize_value(v, key=k_str, forbidden_literals=forbidden_literals)
        return sanitized
    if isinstance(value, list):
        return [sanitize_value(item, key=key, forbidden_literals=forbidden_literals) for item in value]
    if isinstance(value, str):
        key_lower = (key or "").lower()
        if key_lower in ALLOWED_HEX64_KEYS:
            cleaned = value
            for literal in forbidden_literals:
                if isinstance(literal, str) and len(literal) >= 4:
                    cleaned = cleaned.replace(literal, "[REDACTED]")
            return cleaned
        return sanitize_text(value, forbidden_literals=forbidden_literals)
    return value


def find_adb(explicit_adb: str | None = None) -> str:
    if explicit_adb:
        path = Path(explicit_adb)
        if not path.is_file():
            raise Rejected("ADB_NOT_FOUND")
        return str(path.resolve())
    found = shutil.which("adb")
    if found:
        return str(Path(found).resolve())
    for env_key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        sdk_root = os.environ.get(env_key)
        if not sdk_root:
            continue
        for name in ("adb.exe", "adb"):
            candidate = Path(sdk_root) / "platform-tools" / name
            if candidate.is_file():
                return str(candidate.resolve())
    raise Rejected("ADB_NOT_FOUND")


def run_subprocess(argv: list[str], *, timeout: int = 60, max_bytes: int = 32 * 1024 * 1024) -> tuple[int, str, str]:
    env = os.environ.copy()
    env["MSYS_NO_PATHCONV"] = "1"
    try:
        proc = subprocess.run(
            argv,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=float(timeout),
            shell=False,
            env=env,
        )
    except subprocess.TimeoutExpired:
        raise Rejected("ADB_TIMEOUT") from None
    except OSError:
        raise Rejected("ADB_UNAVAILABLE") from None
    if len(proc.stdout) > max_bytes:
        raise Rejected("ADB_OUTPUT_TOO_LARGE")
    return (
        proc.returncode,
        proc.stdout.decode("utf-8", errors="replace"),
        proc.stderr.decode("utf-8", errors="replace"),
    )


def resolve_device(
    adb_path: str,
    requested_serial: str | None = None,
    *,
    runner=run_subprocess,
) -> tuple[str, dict[str, Any]]:
    rc, stdout, _ = runner([adb_path, "devices", "-l"], timeout=30)
    if rc != 0:
        raise Rejected("ADB_QUERY_FAILED")
    lines = stdout.splitlines()
    if not lines or lines[0].strip() != "List of devices attached":
        raise Rejected("DISCOVERY_FORMAT_REJECTED")
    authorized: list[str] = []
    other_states: dict[str, str] = {}
    hints_by_serial: dict[str, list[str]] = {}
    for line in lines[1:]:
        parts = line.split()
        if len(parts) < 2:
            continue
        serial, state = parts[0], parts[1]
        if state == "device":
            authorized.append(serial)
            hints: list[str] = []
            for token in parts[2:]:
                for prefix in ("model:", "product:", "device:"):
                    if token.startswith(prefix):
                        val = token[len(prefix):].strip()
                        if len(val) >= 4:
                            hints.append(val)
                            spaced = val.replace("_", " ")
                            if spaced != val:
                                hints.append(spaced)
            hints_by_serial[serial] = sorted(set(hints))
        else:
            other_states[serial] = state
    if requested_serial:
        req = requested_serial.strip()
        if not _SERIAL_RE.fullmatch(req):
            raise Rejected("SERIAL_REJECTED")
        if req in authorized:
            return req, {"ready_devices": len(authorized), "redaction_hints": hints_by_serial.get(req, [])}
        if req in other_states:
            raise Rejected("DEVICE_NOT_READY")
        raise Rejected("DEVICE_NOT_FOUND")
    if not authorized:
        raise Rejected("NO_DEVICE")
    if len(authorized) > 1:
        raise Rejected("DEVICE_COUNT_NOT_ONE")
    chosen = authorized[0]
    return chosen, {"ready_devices": len(authorized), "redaction_hints": hints_by_serial.get(chosen, [])}


class AdbClient:
    """Thin mockable ADB wrapper."""

    def __init__(self, adb_path: str, serial: str, *, runner=run_subprocess) -> None:
        self.adb = adb_path
        self.serial = serial
        self.runner = runner

    def run(self, argv: list[str], *, timeout: int = 60) -> tuple[int, str, str]:
        return self.runner([self.adb, "-s", self.serial, *argv], timeout=timeout)


def _parse_sha256_stdout(stdout: str | None) -> str | None:
    for raw in (stdout or "").splitlines():
        parts = raw.strip().split()
        if parts and _SHA256_HEX_RE.fullmatch(parts[0]):
            return parts[0].lower()
    return None


def _parse_pm_path_first(stdout: str | None) -> str | None:
    paths: list[str] = []
    for raw in (stdout or "").splitlines():
        line = raw.strip()
        if line.startswith("package:"):
            path = line[len("package:"):].strip()
            if path:
                paths.append(path)
    if not paths:
        return None
    return next((p for p in paths if p.endswith("/base.apk")), paths[0])


def install_and_verify_apks(
    adb: Any,
    target: qa_guard.QaTargetSpec,
    *,
    app_apk: str | None = None,
    test_apk: str | None = None,
    skip_install: bool = False,
) -> dict[str, Any]:
    manifest: dict[str, Any] = {
        "package": target.app_package,
        "test_package": target.test_package,
        "skip_install": bool(skip_install),
        "app_apk_sha256": None,
        "test_apk_sha256": None,
        "installed_app_sha256": None,
        "installed_test_sha256": None,
        "verified": False,
    }
    specs = (
        ("app", target.app_package, app_apk),
        ("test", target.test_package, test_apk),
    )
    local_hashes: dict[str, str] = {}
    for role, _pkg, apk_raw in specs:
        if apk_raw is None:
            continue
        apk_path = Path(apk_raw)
        if not apk_path.is_file():
            raise Rejected(f"{role.upper()}_APK_MISSING")
        digest = qa_guard.sha256_file(apk_path)
        local_hashes[role] = digest
        manifest[f"{role}_apk_sha256"] = digest
        if not skip_install:
            rc, out, _ = adb.run(["install", "-r", "-t", str(apk_path)], timeout=300)
            if rc != 0 or "Success" not in (out or ""):
                raise Rejected(f"{role.upper()}_APK_INSTALL_FAILED")

    for role, pkg, apk_raw in specs:
        rc_p, out_p, _ = adb.run(["shell", "pm", "path", pkg], timeout=30)
        base_path = _parse_pm_path_first(out_p) if rc_p == 0 else None
        if base_path is None:
            raise Rejected(f"{role.upper()}_NOT_INSTALLED")
        rc_s, out_s, _ = adb.run(["shell", "sha256sum", base_path], timeout=90)
        installed_sha = _parse_sha256_stdout(out_s) if rc_s == 0 else None
        manifest[f"installed_{role}_sha256"] = installed_sha
        if role in local_hashes and installed_sha != local_hashes[role]:
            raise Rejected(f"{role.upper()}_APK_SHA256_MISMATCH")
        if apk_raw is None and installed_sha is not None:
            manifest[f"{role}_apk_sha256"] = installed_sha

    manifest["verified"] = True
    return manifest


def build_instrument_argv(
    target: qa_guard.QaTargetSpec,
    *,
    run_token: str,
    rounds: int,
    bench_seconds: int,
    cooldown_seconds: int,
    target_width: int,
    target_height: int,
    scenarios: list[str],
    instance_id: str | None = None,
    skip_stop: bool = False,
    demo_dwell_seconds: int = 0,
) -> list[str]:
    argv = [
        "shell", "am", "instrument", "-w", "-r",
        "-e", "run_token", run_token,
        "-e", "rounds", str(int(rounds)),
        "-e", "bench_seconds", str(int(bench_seconds)),
        "-e", "cooldown_seconds", str(int(cooldown_seconds)),
        "-e", "target_width", str(int(target_width)),
        "-e", "target_height", str(int(target_height)),
        "-e", "scenarios", ",".join(scenarios),
    ]
    if demo_dwell_seconds > 0:
        argv.extend(["-e", "demo_dwell_seconds", str(int(demo_dwell_seconds))])
    if instance_id:
        if not _INSTANCE_ID_RE.fullmatch(instance_id):
            raise Rejected("INVALID_INSTANCE_ID")
        argv.extend(["-e", "instance_id", instance_id])
    if skip_stop:
        argv.extend(["-e", "skip_stop", "true"])
    argv.append(target.instrumentation_component)
    return argv


def _try_parse_json_dict(raw_text: str | None) -> dict[str, Any] | None:
    if not isinstance(raw_text, str) or not raw_text.strip():
        return None
    try:
        parsed = json.loads(raw_text.strip())
    except json.JSONDecodeError:
        return None
    return parsed if isinstance(parsed, dict) else None


def parse_probe_result(
    stdout: str | None,
    *,
    fallback_json_text: str | None = None,
) -> tuple[dict[str, Any] | None, str]:
    marker = W04_10_RESULT_KEY + "="
    for line in (stdout or "").splitlines():
        if marker in line:
            _, _, candidate = line.partition(marker)
            parsed = _try_parse_json_dict(candidate)
            if parsed is not None:
                return parsed, "instrumentation_stdout"
    if fallback_json_text is not None:
        parsed = _try_parse_json_dict(fallback_json_text)
        if parsed is not None:
            return parsed, "fallback_file"
    return None, "missing_or_invalid"


def parse_jsonl_records(raw_jsonl: str | None) -> list[dict[str, Any]]:
    records: list[dict[str, Any]] = []
    for raw_line in (raw_jsonl or "").splitlines():
        line = raw_line.strip()
        if not line:
            continue
        parsed = _try_parse_json_dict(line)
        if parsed is not None:
            records.append(parsed)
    return records


def pull_probe_pngs(adb: Any, package: str, evidence_dir: Path) -> list[str]:
    names: list[str] = list(KNOWN_PNG_ARTIFACTS)
    rc_ls, out_ls, _ = adb.run(["shell", "run-as", package, "ls", "files"], timeout=30)
    if rc_ls == 0 and out_ls:
        for raw in out_ls.splitlines():
            cand = Path(raw.strip()).name
            if _SAFE_PNG_NAME_RE.fullmatch(cand) and cand not in names:
                names.append(cand)

    pulled: list[str] = []
    for name in names:
        rc_b64, b64_out, _ = adb.run(
            ["shell", "run-as", package, "base64", f"files/{name}"],
            timeout=60,
        )
        if rc_b64 != 0 or not (b64_out or "").strip():
            continue
        try:
            raw_bytes = base64.b64decode("".join(b64_out.split()), validate=False)
        except Exception:
            continue
        if not raw_bytes.startswith(PNG_MAGIC):
            continue
        dest = evidence_dir / name
        dest.write_bytes(raw_bytes)
        pulled.append(name)
    return pulled


def query_ps(adb: Any) -> str:
    rc, out, _ = adb.run(["shell", "ps", "-ef"], timeout=30)
    if rc != 0:
        rc2, out2, _ = adb.run(["shell", "ps", "-A"], timeout=30)
        if rc2 != 0:
            raise Rejected("PS_QUERY_FAILED")
        return out2
    return out


def poll_residual_after(
    adb: Any,
    *,
    initial_wait: float = 2.0,
    max_wait: float = 10.0,
    poll_interval: float = 1.0,
    sleep_fn=time.sleep,
    clock_fn=time.monotonic,
) -> list[dict[str, Any]]:
    if initial_wait > 0:
        sleep_fn(float(initial_wait))
    deadline = clock_fn() + float(max_wait)
    residuals = find_residual_processes(query_ps(adb))
    while residuals and clock_fn() < deadline:
        sleep_fn(float(poll_interval))
        residuals = find_residual_processes(query_ps(adb))
    return residuals


def parse_logcat(raw_logcat: str, package: str) -> dict[str, Any]:
    pkg_re = re.compile(rf"{re.escape(package)}(?:\.test)?(?=$|[\s(/:,])")
    anr_lines: list[str] = []
    fatal_exc_lines: list[str] = []
    fatal_sig_lines: list[str] = []
    summary_lines: list[str] = []

    for line in (raw_logcat or "").splitlines():
        if any(tag in line for tag in LOGCAT_BENCH_TAGS):
            summary_lines.append(line)
        if "ANR in" in line and (pkg_re.search(line) or "orchestella" in line.lower()):
            anr_lines.append(line)
            summary_lines.append(line)
        if "FATAL EXCEPTION" in line and (pkg_re.search(line) or "orchestella" in line.lower()):
            fatal_exc_lines.append(line)
            summary_lines.append(line)
        if "Fatal signal" in line and any(
            tok in line for tok in ("orchestella", "libuml_", "labwc", "wayvnc", "blender", "shm-capture")
        ):
            fatal_sig_lines.append(line)
            summary_lines.append(line)

    return {
        "anr_count": len(anr_lines),
        "fatal_exception_count": len(fatal_exc_lines),
        "fatal_signal_count": len(fatal_sig_lines),
        "summary_lines": summary_lines[-600:],
    }


def _stat_block(values: list[float]) -> dict[str, Any]:
    if not values:
        return {"count": 0, "mean": None, "median": None, "min": None, "max": None}
    return {
        "count": len(values),
        "mean": round(statistics.fmean(values), 2),
        "median": round(statistics.median(values), 2),
        "min": round(min(values), 2),
        "max": round(max(values), 2),
    }


def _extract_numeric(records: list[dict[str, Any]], key: str) -> list[float]:
    out: list[float] = []
    for rec in records:
        val = rec.get(key)
        if isinstance(val, (int, float)) and not isinstance(val, bool):
            out.append(float(val))
    return out


def compute_paired_summary(
    runs: list[dict[str, Any]],
    scenarios: list[str],
    expected_rounds: int,
    *,
    target_size: tuple[int, int] = (1280, 720),
) -> dict[str, Any]:
    by_scenario: dict[str, Any] = {}
    integrity_errors: list[str] = []

    for scenario in scenarios:
        sc_runs = [r for r in runs if r.get("scenario") == scenario]
        shm_runs = [r for r in sc_runs if r.get("requested_mode") == "shm"]
        zrle_runs = [r for r in sc_runs if r.get("requested_mode") == "zrle"]

        # Integrity checks: SHM runs must genuinely use SHM (never silent fallback).
        shm_mismatches = [r for r in shm_runs if r.get("actual_transport") != "SHM"]
        zrle_mismatches = [r for r in zrle_runs if r.get("actual_transport") != "ZRLE"]
        if shm_mismatches:
            integrity_errors.append(f"{scenario}:SHM_TRANSPORT_MISMATCH")
        if zrle_mismatches:
            integrity_errors.append(f"{scenario}:ZRLE_TRANSPORT_MISMATCH")
        if len(sc_runs) != expected_rounds * 2:
            integrity_errors.append(
                f"{scenario}:INCOMPLETE_PAIRS(shm={len(shm_runs)},zrle={len(zrle_runs)},expected={expected_rounds})"
            )
        paired_rounds_completed = 0
        for round_number in range(1, expected_rounds + 1):
            pair = [run for run in sc_runs if run.get("round") == round_number]
            pair_order = "AB" if round_number % 2 else "BA"
            modes = ("shm", "zrle") if pair_order == "AB" else ("zrle", "shm")
            if len(pair) != 2 or any(
                run.get("requested_mode") != mode or run.get("pair_order") != pair_order
                or run.get("position_in_pair") != position
                or (run.get("frame_width"), run.get("frame_height")) != target_size
                for position, (run, mode) in enumerate(zip(pair, modes))
            ):
                integrity_errors.append(f"{scenario}:INVALID_PAIR(round={round_number})")
                continue
            paired_rounds_completed += 1

        shm_agg: dict[str, Any] = {
            "runs": len(shm_runs),
            "metrics": {m: _stat_block(_extract_numeric(shm_runs, m)) for m in AGGREGATE_NUMERIC_METRICS},
            "shm_counters": {m: _stat_block(_extract_numeric(shm_runs, m)) for m in SHM_EXTRA_METRICS},
            "shm_totals": {
                m: int(sum(_extract_numeric(shm_runs, m))) for m in SHM_EXTRA_METRICS
            },
        }
        zrle_agg: dict[str, Any] = {
            "runs": len(zrle_runs),
            "metrics": {m: _stat_block(_extract_numeric(zrle_runs, m)) for m in AGGREGATE_NUMERIC_METRICS},
        }

        comparison: dict[str, Any] = {}
        for metric in (
            "rx_fps",
            "presented_fps",
            "frame_interval_p50_ms",
            "frame_interval_p95_ms",
            "overdue_60hz_pct",
            "present_ms",
            "input_to_display_p50_ms",
            "input_to_display_p95_ms",
            "app_cpu_pct",
            "uml_cpu_pct",
            "total_pss_mb",
        ):
            shm_mean = shm_agg["metrics"][metric]["mean"]
            zrle_mean = zrle_agg["metrics"][metric]["mean"]
            delta = None
            ratio = None
            if shm_mean is not None and zrle_mean is not None:
                delta = round(shm_mean - zrle_mean, 2)
                if zrle_mean != 0:
                    ratio = round(shm_mean / zrle_mean, 3)
            comparison[metric] = {
                "shm_mean": shm_mean,
                "zrle_mean": zrle_mean,
                "shm_minus_zrle": delta,
                "shm_to_zrle_ratio": ratio,
            }

        by_scenario[scenario] = {
            "paired_rounds_completed": paired_rounds_completed,
            "shm": shm_agg,
            "zrle": zrle_agg,
            "comparison": comparison,
        }

    return {
        "scenarios": by_scenario,
        "total_runs_observed": len(runs),
        "expected_runs": len(scenarios) * expected_rounds * 2,
        "integrity_ok": len(integrity_errors) == 0,
        "integrity_errors": integrity_errors,
    }


def evaluate_benchmark(
    probe_payload: dict[str, Any] | None,
    runs: list[dict[str, Any]],
    paired_summary: dict[str, Any],
    logcat_info: dict[str, Any],
    residual_after: list[dict[str, Any]],
    *,
    expected_run_token: str | None = None,
    skip_stop: bool = False,
) -> dict[str, Any]:
    reasons: list[str] = []
    if not isinstance(probe_payload, dict):
        reasons.append("PROBE_RESULT_MISSING")
    else:
        if expected_run_token is not None and probe_payload.get("run_token") != expected_run_token:
            reasons.append("RUN_TOKEN_MISMATCH")
        if probe_payload.get("status") != "ok":
            reasons.append(f"PROBE_STATUS_{probe_payload.get('status', 'unknown')}")
        teardown = probe_payload.get("teardown") if isinstance(probe_payload.get("teardown"), dict) else {}
        if not skip_stop:
            if teardown.get("stopped") is not True:
                reasons.append("STOP_NOT_CONFIRMED")
            errno = teardown.get("shared_unmap_errno")
            if type(errno) is not int or errno != 0:
                reasons.append(f"SHARED_UNMAP_ERRNO_{errno}")
            if teardown.get("shm_dir_cleaned") is not True:
                reasons.append("SHM_DIR_NOT_CLEANED")

    if not paired_summary.get("integrity_ok", False):
        reasons.extend(paired_summary.get("integrity_errors") or ["PAIRED_INTEGRITY_FAILED"])

    if not skip_stop and residual_after:
        reasons.append("RESIDUAL_PROCESSES_AFTER_RUN")
    if int(logcat_info.get("anr_count", 0)) > 0:
        reasons.append("ANR_DETECTED")
    if int(logcat_info.get("fatal_exception_count", 0)) > 0:
        reasons.append("FATAL_EXCEPTION_DETECTED")
    if int(logcat_info.get("fatal_signal_count", 0)) > 0:
        reasons.append("FATAL_SIGNAL_DETECTED")

    return {
        "passed": len(reasons) == 0,
        "failure_reason": None if not reasons else ",".join(reasons),
        "residual_process_count": len(residual_after),
        "anr_count": int(logcat_info.get("anr_count", 0)),
        "fatal_exception_count": int(logcat_info.get("fatal_exception_count", 0)),
        "fatal_signal_count": int(logcat_info.get("fatal_signal_count", 0)),
    }


def start_demo_recorder_thread(
    adb: Any,
    package: str,
    evidence_dir: Path,
    stop_event: threading.Event,
    status_out: dict[str, Any],
) -> threading.Thread:
    """Watches for the probe's pre-benchmark demo flag, records 10 s MP4, and pulls it cleanly."""
    def _worker() -> None:
        status_out["requested"] = True
        status_out["recorded"] = False
        try:
            while not stop_event.is_set():
                rc, out, _ = adb.run(
                    ["shell", "run-as", package, "cat", W04_10_DEMO_FLAG_PATH],
                    timeout=10,
                )
                if rc == 0 and "READY" in (out or ""):
                    break
                stop_event.wait(0.5)
            if stop_event.is_set():
                return
            adb.run(["shell", "rm", "-f", DEVICE_DEMO_MP4_PATH], timeout=10)
            rc_rec, _, _ = adb.run(
                ["shell", "screenrecord", "--time-limit", "10", DEVICE_DEMO_MP4_PATH],
                timeout=30,
            )
            dest = evidence_dir / HOST_DEMO_MP4_NAME
            rc_pull, _, _ = adb.run(["pull", DEVICE_DEMO_MP4_PATH, str(dest)], timeout=60)
            status_out["recorded"] = rc_rec == 0 and rc_pull == 0 and dest.is_file() and dest.stat().st_size > 0
            if status_out["recorded"]:
                status_out["file"] = HOST_DEMO_MP4_NAME
                status_out["size_bytes"] = dest.stat().st_size
        except Exception:
            status_out["recorded"] = False
        finally:
            with suppress(Exception):
                adb.run(["shell", "rm", "-f", DEVICE_DEMO_MP4_PATH], timeout=10)

    thread = threading.Thread(target=_worker, name="w04-10-demo-recorder", daemon=True)
    thread.start()
    return thread


def run_benchmark(
    args: argparse.Namespace,
    *,
    adb_factory=None,
    run_token_factory=None,
    sleep_fn=time.sleep,
    clock_fn=time.monotonic,
) -> int:
    started = clock_fn()
    device_alias = validate_device_alias(getattr(args, "device_alias", "device-4k"))
    rounds = validate_bounded_int(int(getattr(args, "rounds", 3)), 1, 10, "ROUNDS_OUT_OF_RANGE")
    bench_seconds = validate_bounded_int(int(getattr(args, "bench_seconds", 20)), 5, 120, "BENCH_SECONDS_OUT_OF_RANGE")
    cooldown_seconds = validate_bounded_int(
        int(getattr(args, "cooldown_seconds", 4)), 0, 30, "COOLDOWN_SECONDS_OUT_OF_RANGE"
    )
    target_width = validate_bounded_int(int(getattr(args, "target_width", 1280)), 320, 3840, "TARGET_WIDTH_OUT_OF_RANGE")
    target_height = validate_bounded_int(int(getattr(args, "target_height", 720)), 240, 2160, "TARGET_HEIGHT_OUT_OF_RANGE")
    scenarios = validate_scenarios(getattr(args, "scenarios", ",".join(VALID_SCENARIOS)))
    record_demo = bool(getattr(args, "record_demo", False))
    evidence_dir = validate_evidence_dir(getattr(args, "evidence_dir", None))
    evidence_dir.mkdir(parents=True, exist_ok=True)

    forbidden_literals: list[str] = []
    if getattr(args, "serial", None):
        forbidden_literals.append(str(args.serial))

    preconditions: dict[str, Any] = {
        "qa_package_valid": False,
        "device_ready": False,
        "host_page_size": None,
        "stayon_usb_applied": False,
        "stayon_restored": False,
        "apks_verified": False,
        "residual_before_count": None,
        "logcat_cleared": False,
    }
    demo_status: dict[str, Any] = {"requested": record_demo, "recorded": False}
    summary: dict[str, Any] = {
        "schema_version": 1,
        "kind": "w04_10_shm_ab_benchmark",
        "device_alias": device_alias,
        "package": getattr(args, "package", W04_QA_PACKAGE),
        "rounds": rounds,
        "bench_seconds": bench_seconds,
        "cooldown_seconds": cooldown_seconds,
        "target_width": target_width,
        "target_height": target_height,
        "scenarios": scenarios,
        "skip_stop": bool(getattr(args, "skip_stop", False)),
        "serials_recorded": False,
        "models_recorded": False,
        "tokens_recorded": False,
        "preconditions": preconditions,
        "demo_video": demo_status,
        "pulled_pngs": [],
        "paired_summary": {},
        "evaluation": {},
        "residual_process_count": None,
        "residual_processes": [],
        "blocked_reason": None,
        "failure_reason": None,
        "probe_result_source": None,
        "passed": False,
        "timestamp_utc": datetime.now(timezone.utc).isoformat(),
    }
    manifest: dict[str, Any] = {
        "device_alias": device_alias,
        "package": getattr(args, "package", W04_QA_PACKAGE),
        "runner_sha256": qa_guard.sha256_file(Path(__file__)),
        "timestamp_utc": summary["timestamp_utc"],
    }
    probe_payload: dict[str, Any] | None = None
    jsonl_records: list[dict[str, Any]] = []
    logcat_summary_lines: list[str] = []

    def finish(exit_code: int) -> int:
        summary["passed"] = exit_code == 0
        summary["seconds"] = round(max(0.0, clock_fn() - started), 3)
        forbidden = tuple(forbidden_literals)
        sanitized_summary = sanitize_value(summary, forbidden_literals=forbidden)
        sanitized_manifest = sanitize_value(manifest, forbidden_literals=forbidden)

        summary_file = evidence_dir / "w04-10-summary.json"
        summary_file.write_text(
            json.dumps(sanitized_summary, ensure_ascii=True, indent=2, sort_keys=True) + "\n",
            encoding="utf-8",
        )
        manifest_file = evidence_dir / "candidate-manifest.json"
        manifest_file.write_text(
            json.dumps(sanitized_manifest, ensure_ascii=True, indent=2, sort_keys=True) + "\n",
            encoding="utf-8",
        )
        if isinstance(probe_payload, dict):
            sanitized_probe = sanitize_value(probe_payload, forbidden_literals=forbidden)
            (evidence_dir / "w04-10-probe-result.json").write_text(
                json.dumps(sanitized_probe, ensure_ascii=True, indent=2, sort_keys=True) + "\n",
                encoding="utf-8",
            )
        if jsonl_records:
            sanitized_lines = [
                json.dumps(sanitize_value(rec, forbidden_literals=forbidden), ensure_ascii=True, sort_keys=True)
                for rec in jsonl_records
            ]
            (evidence_dir / "w04-10-ab-results.jsonl").write_text(
                "\n".join(sanitized_lines) + "\n",
                encoding="utf-8",
            )
        sanitized_logcat = [sanitize_text(line, forbidden_literals=forbidden) for line in logcat_summary_lines]
        (evidence_dir / "logcat-summary.txt").write_text(
            "\n".join(sanitized_logcat) + ("\n" if sanitized_logcat else ""),
            encoding="utf-8",
        )
        print(json.dumps({
            "exit": exit_code,
            "passed": sanitized_summary["passed"],
            "blocked_reason": sanitized_summary.get("blocked_reason"),
            "failure_reason": sanitized_summary.get("failure_reason"),
            "total_runs_observed": sanitized_summary.get("paired_summary", {}).get("total_runs_observed", 0),
            "residual_process_count": sanitized_summary.get("residual_process_count"),
            "pulled_pngs": sanitized_summary.get("pulled_pngs", []),
            "demo_video": sanitized_summary.get("demo_video", {}),
            "summary": str(summary_file),
        }, sort_keys=True))
        return exit_code

    # 1. Validate isolated QA package
    try:
        target = validate_w04_qa_package(getattr(args, "package", W04_QA_PACKAGE))
        preconditions["qa_package_valid"] = True
        summary["package"] = target.app_package
        manifest["package"] = target.app_package
        manifest["test_package"] = target.test_package
    except Rejected as error:
        summary["blocked_reason"] = str(error)
        return finish(2)

    # 2. Resolve single authorized ADB device
    try:
        if adb_factory is not None:
            adb, counts = adb_factory(args)
        else:
            adb_bin = find_adb(getattr(args, "adb", None))
            resolved_serial, counts = resolve_device(adb_bin, getattr(args, "serial", None))
            adb = AdbClient(adb_bin, resolved_serial)
        if getattr(adb, "serial", None):
            forbidden_literals.append(str(adb.serial))
        if isinstance(counts, dict):
            for hint in counts.get("redaction_hints") or ():
                if isinstance(hint, str) and len(hint) >= 4:
                    forbidden_literals.append(hint)
        preconditions["device_ready"] = True
    except Rejected as error:
        summary["blocked_reason"] = str(error)
        return finish(2)

    # 3. Verify host page size == 4096
    try:
        rc_pg, out_pg, _ = adb.run(["shell", "getconf", "PAGESIZE"], timeout=15)
        if rc_pg != 0:
            raise Rejected("HOST_PAGE_SIZE_QUERY_FAILED")
        page_size = validate_page_size(out_pg)
        preconditions["host_page_size"] = page_size
        manifest["host_page_size"] = page_size
    except Rejected as error:
        summary["blocked_reason"] = str(error)
        return finish(2)

    # 4. Apply stayon usb and ALWAYS restore stayon false in finally
    exit_code = 2
    try:
        rc_stay, _, _ = adb.run(["shell", "svc", "power", "stayon", "usb"], timeout=15)
        preconditions["stayon_usb_applied"] = rc_stay == 0

        # 5. Install (unless --skip-install) and verify APK SHA-256
        try:
            apk_manifest = install_and_verify_apks(
                adb,
                target,
                app_apk=getattr(args, "app_apk", None),
                test_apk=getattr(args, "test_apk", None),
                skip_install=bool(getattr(args, "skip_install", False)),
            )
            preconditions["apks_verified"] = True
            manifest.update(apk_manifest)
            summary["app_apk_sha256"] = apk_manifest.get("app_apk_sha256")
            summary["test_apk_sha256"] = apk_manifest.get("test_apk_sha256")
        except Rejected as error:
            summary["blocked_reason"] = str(error)
            exit_code = 2
        else:
            # 6. Pre-run residual check & logcat clear
            try:
                residuals_before = find_residual_processes(query_ps(adb))
                preconditions["residual_before_count"] = len(residuals_before)
                if residuals_before and not getattr(args, "allow_preexisting_residuals", False):
                    summary["blocked_reason"] = "RESIDUAL_PROCESSES_BEFORE_RUN"
                    exit_code = 2
                else:
                    rc_lc, _, _ = adb.run(["logcat", "-c"], timeout=15)
                    preconditions["logcat_cleared"] = rc_lc == 0
                    adb.run(
                        ["shell", "pm", "grant", target.app_package, "android.permission.POST_NOTIFICATIONS"],
                        timeout=15,
                    )

                    # 7. Run W04ShmAbBenchmarkProbe instrumentation (with optional pre-bench demo capture)
                    run_token = run_token_factory() if run_token_factory is not None else secrets.token_hex(16)
                    demo_dwell = 12 if record_demo else 0
                    inst_argv = build_instrument_argv(
                        target,
                        run_token=run_token,
                        rounds=rounds,
                        bench_seconds=bench_seconds,
                        cooldown_seconds=cooldown_seconds,
                        target_width=target_width,
                        target_height=target_height,
                        scenarios=scenarios,
                        instance_id=getattr(args, "instance_id", None),
                        skip_stop=bool(getattr(args, "skip_stop", False)),
                        demo_dwell_seconds=demo_dwell,
                    )

                    stop_demo_event = threading.Event()
                    demo_thread: threading.Thread | None = None
                    if record_demo:
                        demo_thread = start_demo_recorder_thread(
                            adb, target.app_package, evidence_dir, stop_demo_event, demo_status
                        )

                    inst_timeout = max(600, int(getattr(args, "deadline", 3600)))
                    try:
                        rc_inst, out_inst, _ = adb.run(inst_argv, timeout=inst_timeout)
                    finally:
                        stop_demo_event.set()
                        if demo_thread is not None:
                            demo_thread.join(timeout=15.0)

                    probe_payload, source = parse_probe_result(out_inst)
                    if probe_payload is None:
                        rc_fb, out_fb, _ = adb.run(
                            ["shell", "run-as", target.app_package, "cat", W04_10_FALLBACK_PATH],
                            timeout=30,
                        )
                        if rc_fb == 0:
                            probe_payload, source = parse_probe_result(out_inst, fallback_json_text=out_fb)
                    summary["probe_result_source"] = source
                    summary["instrumentation_exit_code"] = rc_inst

                    # 8. Pull streamed JSONL records (preserves partial progress too)
                    rc_jsonl, out_jsonl, _ = adb.run(
                        ["shell", "run-as", target.app_package, "cat", W04_10_JSONL_PATH],
                        timeout=30,
                    )
                    if rc_jsonl == 0 and out_jsonl:
                        jsonl_records = parse_jsonl_records(out_jsonl)
                    elif isinstance(probe_payload, dict) and isinstance(probe_payload.get("runs"), list):
                        jsonl_records = [r for r in probe_payload["runs"] if isinstance(r, dict)]

                    # 9. Pull captured PNG screenshots from app files/
                    summary["pulled_pngs"] = pull_probe_pngs(adb, target.app_package, evidence_dir)

                    # 10. Capture filtered logcat summary
                    rc_dump, raw_logcat, _ = adb.run(["logcat", "-d"], timeout=60)
                    logcat_info = parse_logcat(raw_logcat if rc_dump == 0 else "", target.app_package)
                    logcat_summary_lines = list(logcat_info.pop("summary_lines", ()))
                    summary["logcat_summary"] = logcat_info

                    # 11. Poll post-run residual processes
                    residuals_after = poll_residual_after(
                        adb,
                        initial_wait=2.0,
                        max_wait=10.0,
                        poll_interval=1.0,
                        sleep_fn=sleep_fn,
                        clock_fn=clock_fn,
                    )
                    summary["residual_process_count"] = len(residuals_after)
                    summary["residual_processes"] = residuals_after

                    # 12. Compute paired SHM vs ZRLE aggregate table & evaluate pass/fail
                    paired_summary = compute_paired_summary(
                        jsonl_records, scenarios, rounds, target_size=(target_width, target_height),
                    )
                    summary["paired_summary"] = paired_summary
                    evaluation = evaluate_benchmark(
                        probe_payload,
                        jsonl_records,
                        paired_summary,
                        logcat_info,
                        residuals_after,
                        expected_run_token=run_token,
                        skip_stop=bool(getattr(args, "skip_stop", False)),
                    )
                    summary["evaluation"] = evaluation
                    summary["failure_reason"] = evaluation["failure_reason"]
                    exit_code = 0 if evaluation["passed"] else 1
            except Rejected as error:
                summary["blocked_reason"] = str(error)
                exit_code = 2
    finally:
        if record_demo:
            with suppress(Exception):
                adb.run(["shell", "rm", "-f", DEVICE_DEMO_MP4_PATH], timeout=10)
        with suppress(Exception):
            rc_off, _, _ = adb.run(["shell", "svc", "power", "stayon", "false"], timeout=15)
            preconditions["stayon_restored"] = rc_off == 0

    return finish(exit_code)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="run_w0410_shm_ab_benchmark", description=__doc__)
    parser.add_argument("--evidence-dir", required=True, help="Output directory strictly outside the git repository")
    parser.add_argument("--device-alias", default="device-4k", help="Sanitized device alias (never serial/model)")
    parser.add_argument("--adb", default=None, help="Explicit adb executable path")
    parser.add_argument("--serial", "--adb-serial", dest="serial", default=None, help="Explicit ADB serial if >1 device")
    parser.add_argument("--package", default=W04_QA_PACKAGE, help="Target isolated QA package (must be qa.w04)")
    parser.add_argument("--app-apk", default=None, help="Path to qa.w04 app APK for install & SHA-256 verification")
    parser.add_argument("--test-apk", default=None, help="Path to qa.w04 androidTest APK")
    parser.add_argument("--skip-install", action="store_true", help="Skip adb install and verify installed APKs read-only")
    parser.add_argument("--instance-id", default=None, help="Optional existing Debian 13 desktop instance ID")
    parser.add_argument("--rounds", type=int, default=3, help="Number of paired AB/BA rounds per scenario (1..10)")
    parser.add_argument("--bench-seconds", type=int, default=20, help="Measurement window in seconds per run (5..120)")
    parser.add_argument("--cooldown-seconds", type=int, default=4, help="Thermal cooldown seconds between runs (0..30)")
    parser.add_argument("--target-width", type=int, default=1280, help="Fixed desktop viewport width (320..3840)")
    parser.add_argument("--target-height", type=int, default=720, help="Fixed desktop viewport height (240..2160)")
    parser.add_argument(
        "--scenarios",
        default=",".join(VALID_SCENARIOS),
        help="Comma-separated scenario list (subset of static,terminal,drag,blender_3d)",
    )
    parser.add_argument(
        "--record-demo",
        action="store_true",
        help="Capture a 10 s adb shell screenrecord MP4 during pre-benchmark SHM showcase",
    )
    parser.add_argument("--skip-stop", action="store_true", help="Leave instance running after benchmark")
    parser.add_argument(
        "--allow-preexisting-residuals",
        action="store_true",
        help="Do not block on pre-existing UML/GPU/compositor/SHM processes",
    )
    parser.add_argument("--deadline", type=int, default=3600, help="Instrumentation timeout in seconds")
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        return run_benchmark(args)
    except Rejected as error:
        print(json.dumps({"exit": 2, "error": str(error)}, sort_keys=True))
        return 2


if __name__ == "__main__":
    sys.exit(main())
