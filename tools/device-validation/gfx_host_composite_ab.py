#!/usr/bin/env python3
"""Physical-device paired A/B sign-off runner & evaluator for Host-Side Vulkan Compositing.

Compares ``BASELINE_SHM_READBACK`` (``wl_shm`` + guest GPU->CPU readback) against
``CANDIDATE_HOST_COMPOSITE`` (``VKREM_FLAG_HOST_COMPOSITE | VKREM_FLAG_BATCH_RPC``)
on a single authorized 4 KB ARM64 Android device using ``io.github.nyzeep.orchestella.qa.w04``.

Pre-registered sign-off thresholds (SPEC §2.5):
  - Paired alternating runs: ``n >= 10`` (after thermal stabilization, fixed brightness,
    ``Performance`` battery policy).
  - FPS median: Candidate >= ``1.5 * Baseline`` (or ``>= 55.0`` FPS on 60 Hz panel)
    with zero regression vs Baseline.
  - Input-to-display latency P95: Candidate P95 <= ``0.70 * Baseline P95`` and ``<= 33.0`` ms.
  - Host + Guest CPU % median: Candidate < Baseline (expected >= 25% reduction).
  - 30-min soak (required for full sign-off): 0 ANRs, 0 EGL/VK errors, RSS/PSS growth < 15 MiB,
    open FD growth ``delta_fd <= 4``.
"""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import json
import math
from pathlib import Path
import re
import secrets
import statistics
import subprocess
import sys
from typing import Any

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import qa_package_guard as qa_guard  # noqa: E402

W04_QA_PACKAGE = "io.github.nyzeep.orchestella.qa.w04"
W04_HOST_COMPOSITE_PROBE_CLASS = "io.github.nyzeep.orchestella.W04GpuBlenderAcceptanceProbe"
PROBE_RESULT_BUNDLE_KEY = "w04_09_result"
PROBE_RESULT_FALLBACK_PATH = "files/w04-09-probe-result.json"
AB_SCHEMA = "orchestella-gfx-host-composite-ab-v1"
PROBE_SCHEMA = "orchestella-w04-09-gpu-blender-probe-v1"
PROBE_PHASE = "host_composite_ab"

MODE_BASELINE = "BASELINE_SHM_READBACK"
MODE_CANDIDATE = "CANDIDATE_HOST_COMPOSITE"
VALID_MODES = (MODE_BASELINE, MODE_CANDIDATE)

VALID_WORKLOADS = (
    "vkcube",
    "two_window_vulkan_terminal",
    "desktop_compositor_drag",
)

MIN_SIGN_OFF_ROUNDS = 10
DEFAULT_WARMUP_SECONDS = 120
DEFAULT_SOAK_MINUTES = 30

FPS_SPEEDUP_THRESHOLD = 1.5
FPS_PANEL_FLOOR = 55.0
LATENCY_P95_RATIO_MAX = 0.70
LATENCY_P95_CEILING_MS = 33.0
CPU_EXPECTED_REDUCTION_PCT = 25.0
SOAK_MAX_RSS_GROWTH_MB = 15.0
SOAK_MAX_FD_DELTA = 4

RESIDUAL_TOKENS = (
    "libuml_vk_host",
    "libuml_kernel",
    "libuml_stub",
    "libuml_net",
    "libuml_passt",
    "labwc",
    "wayvnc",
    "orchestella-shm-capture",
)

ALLOWED_HEX64_KEYS = frozenset({
    "sha256",
    "apk_sha256",
    "app_apk_sha256",
    "test_apk_sha256",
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

_HEX_64_RE = re.compile(r"\b[0-9a-fA-F]{64}\b")
_MODEL_KV_RE = re.compile(r"\b(?:model|device|product):[^\s,;]+", re.IGNORECASE)
_MAC_RE = re.compile(r"\b(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}\b")
_IPV4_RE = re.compile(
    r"\b(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?[0-9])"
    r"(?:\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?[0-9])){3}\b"
)
_TOKEN_KV_RE = re.compile(r"(?i)\b(token|secret|password)\s*([=:])\s*([^\s\"',;]+)")
_ALIAS_RE = re.compile(r"^[a-z0-9][a-z0-9._-]{0,31}$")


class Rejected(Exception):
    """Fail-closed validation or precondition error."""


def validate_w04_qa_package(package: str | None) -> qa_guard.QaTargetSpec:
    if not isinstance(package, str) or not package.strip():
        raise Rejected("PACKAGE_REJECTED")
    try:
        target = qa_guard.resolve_qa_target(
            package=package.strip(),
            default_purpose="w04",
            instrumentation_class=W04_HOST_COMPOSITE_PROBE_CLASS,
        )
    except qa_guard.QaGuardError as error:
        raise Rejected(error.code) from None
    if target.app_package != W04_QA_PACKAGE:
        raise Rejected("PACKAGE_NOT_W04_QA")
    return target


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


def validate_workloads(raw: str | None) -> list[str]:
    if not isinstance(raw, str) or not raw.strip():
        raise Rejected("WORKLOADS_EMPTY")
    seen: list[str] = []
    for token in raw.split(","):
        cleaned = token.strip().lower()
        if not cleaned:
            continue
        if cleaned not in VALID_WORKLOADS:
            raise Rejected(f"INVALID_WORKLOAD:{cleaned}")
        if cleaned not in seen:
            seen.append(cleaned)
    if not seen:
        raise Rejected("WORKLOADS_EMPTY")
    return seen


def validate_device_alias(raw: str | None) -> str:
    val = (raw or "device-4k").strip()
    if not _ALIAS_RE.fullmatch(val):
        raise Rejected("INVALID_DEVICE_ALIAS")
    return val


def sanitize_text(text: str, forbidden_literals: tuple[str, ...] = ()) -> str:
    out = text
    for literal in forbidden_literals:
        if literal:
            out = out.replace(literal, "<REDACTED>")
    out = _TOKEN_KV_RE.sub(lambda m: f"{m.group(1)}{m.group(2)}<REDACTED>", out)
    out = _MODEL_KV_RE.sub("device:<REDACTED>", out)
    out = _MAC_RE.sub("<MAC>", out)

    def _redact_ip(match: re.Match[str]) -> str:
        ip = match.group(0)
        return ip if ip == "127.0.0.1" else "<IP>"

    out = _IPV4_RE.sub(_redact_ip, out)
    out = _HEX_64_RE.sub("<HEX64>", out)
    return out


def sanitize_value(
    value: Any,
    *,
    key_name: str | None = None,
    forbidden_literals: tuple[str, ...] = (),
) -> Any:
    if isinstance(value, dict):
        cleaned: dict[str, Any] = {}
        for k, v in value.items():
            k_str = str(k)
            if k_str.lower() in SENSITIVE_KEY_NAMES:
                continue
            cleaned[k_str] = sanitize_value(
                v, key_name=k_str, forbidden_literals=forbidden_literals
            )
        return cleaned
    if isinstance(value, list):
        return [sanitize_value(item, key_name=key_name, forbidden_literals=forbidden_literals) for item in value]
    if isinstance(value, str):
        if key_name and key_name.lower() in ALLOWED_HEX64_KEYS and re.fullmatch(r"[0-9a-fA-F]{64}", value):
            return value.lower()
        return sanitize_text(value, forbidden_literals=forbidden_literals)
    return value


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
                found.append({"pid": pid, "token": token, "summary": " ".join(parts[:4])[:120]})
                break
    return found


def compute_iqr(values: list[float]) -> float:
    if not values:
        return 0.0
    if len(values) == 1:
        return 0.0
    ordered = sorted(values)
    mid = len(ordered) // 2
    lower = ordered[:mid]
    upper = ordered[mid:] if len(ordered) % 2 == 0 else ordered[mid + 1 :]
    if not lower or not upper:
        return 0.0
    return float(statistics.median(upper) - statistics.median(lower))


def build_paired_schedule(rounds: int, *, alternating: bool = True) -> list[tuple[int, str, str]]:
    """Return ``(round_index, pair_order, mode)`` tuples for ``n`` paired rounds."""
    if rounds < 1:
        raise Rejected("INVALID_ROUNDS")
    schedule: list[tuple[int, str, str]] = []
    for idx in range(1, rounds + 1):
        if alternating and idx % 2 == 0:
            order = "BA"
            pair = (MODE_CANDIDATE, MODE_BASELINE)
        else:
            order = "AB"
            pair = (MODE_BASELINE, MODE_CANDIDATE)
        schedule.append((idx, order, pair[0]))
        schedule.append((idx, order, pair[1]))
    return schedule


def _finite(value: Any) -> bool:
    return type(value) in (int, float) and -1e308 < value < 1e308


def _valid_measurements(run: dict[str, Any], workload: str, mode: str) -> bool:
    for field in ("fps_median", "input_to_display_p50_ms", "input_to_display_p95_ms", "total_cpu_pct"):
        if not _finite(run.get(field)) or run[field] <= 0:
            return False
    if run["input_to_display_p95_ms"] < run["input_to_display_p50_ms"]:
        return False
    for field in ("latency_sample_count", "presented_frames", "composite_frames", "desktop_frames",
                  "ahb_errors", "drag_events_sent"):
        if type(run.get(field)) is not int or run[field] < 0:
            return False
    if run["ahb_errors"] or run["presented_frames"] < 2 or not run["latency_sample_count"]:
        return False
    if mode == MODE_BASELINE:
        if run["composite_frames"] or run["presented_frames"] != run["desktop_frames"]:
            return False
    elif run["presented_frames"] != run["composite_frames"]:
        return False
    if workload == "desktop_compositor_drag":
        return (run.get("latency_source") == "input_to_present"
                and run["drag_events_sent"] >= run["latency_sample_count"])
    return run.get("latency_source") == "frame_interval"


def evaluate_paired_runs(
    runs: list[dict[str, Any]],
    workloads: list[str],
    *,
    expected_rounds: int = MIN_SIGN_OFF_ROUNDS,
    require_min_rounds: bool = True,
    soak_report: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Validate paired integrity and evaluate SPEC §2.5 sign-off pass thresholds."""
    integrity_errors: list[str] = []
    if not workloads or len(set(workloads)) != len(workloads) or not set(workloads) <= set(VALID_WORKLOADS):
        raise Rejected("INVALID_WORKLOAD_SET")
    if type(expected_rounds) is not int or not 1 <= expected_rounds <= 50:
        raise Rejected("INVALID_ROUNDS")
    if require_min_rounds and expected_rounds < MIN_SIGN_OFF_ROUNDS:
        integrity_errors.append(f"ROUNDS_BELOW_SIGN_OFF_MIN:{expected_rounds}<{MIN_SIGN_OFF_ROUNDS}")

    grouped: dict[tuple[str, int], dict[str, dict[str, Any]]] = {}
    schedule = [(w, r, mode) for w in workloads for r, _, mode in build_paired_schedule(expected_rounds)]
    for index, run in enumerate(runs):
        if not isinstance(run, dict):
            integrity_errors.append(f"MALFORMED_RUN_ENTRY:{index}")
            continue
        workload = str(run.get("workload", "")).strip().lower()
        mode = str(run.get("mode", "")).strip()
        round_no = run.get("round")
        if (workload not in workloads or mode not in VALID_MODES or type(round_no) is not int
                or not 1 <= round_no <= expected_rounds):
            integrity_errors.append(f"MALFORMED_RUN_ENTRY:{index}")
            continue
        if index >= len(schedule) or schedule[index] != (workload, round_no, mode):
            integrity_errors.append(f"PAIR_ORDER_MISMATCH:{index}")
        if not _valid_measurements(run, workload, mode):
            integrity_errors.append(f"{workload}:INVALID_MEASUREMENTS:{round_no}:{mode}")
            continue
        if mode == MODE_CANDIDATE:
            actual_tier = str(run.get("actual_tier", ""))
            if actual_tier != "HOST_COMPOSITE_ACTIVE":
                integrity_errors.append(f"{workload}:CANDIDATE_SILENT_DOWNGRADE:{actual_tier}")
        elif mode == MODE_BASELINE:
            actual_tier = str(run.get("actual_tier", ""))
            if actual_tier == "HOST_COMPOSITE_ACTIVE":
                integrity_errors.append(f"{workload}:BASELINE_CONTAMINATED_BY_HOST_COMPOSITE")
            elif actual_tier != "FALLBACK_SHM":
                integrity_errors.append(f"{workload}:BASELINE_NOT_SHM")

        key = (workload, round_no)
        bucket = grouped.setdefault(key, {})
        if mode in bucket:
            integrity_errors.append(f"{workload}:DUPLICATE_ROUND:{round_no}:{mode}")
            continue
        bucket[mode] = run

    workload_summaries: dict[str, Any] = {}
    all_thresholds_passed = True

    for workload in workloads:
        base_fps: list[float] = []
        cand_fps: list[float] = []
        base_p50: list[float] = []
        cand_p50: list[float] = []
        base_p95: list[float] = []
        cand_p95: list[float] = []
        base_cpu: list[float] = []
        cand_cpu: list[float] = []

        completed_pairs = 0
        for r in range(1, expected_rounds + 1):
            pair = grouped.get((workload, r), {})
            if MODE_BASELINE not in pair or MODE_CANDIDATE not in pair:
                integrity_errors.append(f"{workload}:MISSING_PAIR_ROUND:{r}")
                continue
            completed_pairs += 1
            b = pair[MODE_BASELINE]
            c = pair[MODE_CANDIDATE]
            base_fps.append(float(b["fps_median"]))
            cand_fps.append(float(c["fps_median"]))
            base_p50.append(float(b["input_to_display_p50_ms"]))
            cand_p50.append(float(c["input_to_display_p50_ms"]))
            base_p95.append(float(b["input_to_display_p95_ms"]))
            cand_p95.append(float(c["input_to_display_p95_ms"]))
            base_cpu.append(float(b["total_cpu_pct"]))
            cand_cpu.append(float(c["total_cpu_pct"]))

        if completed_pairs == 0:
            all_thresholds_passed = False
            workload_summaries[workload] = {
                "paired_rounds_completed": 0,
                "passed": False,
                "failure_reasons": ["NO_COMPLETED_PAIRS"],
            }
            continue

        b_fps_med = statistics.median(base_fps)
        c_fps_med = statistics.median(cand_fps)
        b_fps_iqr = compute_iqr(base_fps)
        c_fps_iqr = compute_iqr(cand_fps)

        b_p50_med = statistics.median(base_p50)
        c_p50_med = statistics.median(cand_p50)
        b_p95_med = statistics.median(base_p95)
        c_p95_med = statistics.median(cand_p95)

        b_cpu_med = statistics.median(base_cpu)
        c_cpu_med = statistics.median(cand_cpu)

        fps_ratio = (c_fps_med / b_fps_med) if b_fps_med > 0 else 0.0
        p95_ratio = (c_p95_med / b_p95_med) if b_p95_med > 0 else math.inf
        cpu_reduction_pct = ((b_cpu_med - c_cpu_med) / b_cpu_med * 100.0) if b_cpu_med > 0 else 0.0

        fps_ok = (c_fps_med >= b_fps_med) and (
            fps_ratio >= FPS_SPEEDUP_THRESHOLD or c_fps_med >= FPS_PANEL_FLOOR
        )
        latency_ok = (c_p95_med <= LATENCY_P95_CEILING_MS) and (
            p95_ratio <= LATENCY_P95_RATIO_MAX
        )
        cpu_ok = c_cpu_med < b_cpu_med

        failures: list[str] = []
        if not fps_ok:
            failures.append(
                f"FPS_THRESHOLD_FAILED(cand={c_fps_med:.2f},base={b_fps_med:.2f},ratio={fps_ratio:.2f})"
            )
        if not latency_ok:
            failures.append(
                f"LATENCY_P95_THRESHOLD_FAILED(cand={c_p95_med:.2f}ms,base={b_p95_med:.2f}ms,ratio={p95_ratio:.2f})"
            )
        if not cpu_ok:
            failures.append(
                f"CPU_THRESHOLD_FAILED(cand={c_cpu_med:.2f}%,base={b_cpu_med:.2f}%)"
            )

        passed = fps_ok and latency_ok and cpu_ok
        if not passed:
            all_thresholds_passed = False

        workload_summaries[workload] = {
            "paired_rounds_completed": completed_pairs,
            "baseline_fps_median": round(b_fps_med, 3),
            "baseline_fps_iqr": round(b_fps_iqr, 3),
            "candidate_fps_median": round(c_fps_med, 3),
            "candidate_fps_iqr": round(c_fps_iqr, 3),
            "fps_speedup_ratio": round(fps_ratio, 3),
            "latency_source": "input_to_present" if workload == "desktop_compositor_drag" else "frame_interval",
            "baseline_latency_p50_ms": round(b_p50_med, 3),
            "candidate_latency_p50_ms": round(c_p50_med, 3),
            "baseline_latency_p95_ms": round(b_p95_med, 3),
            "candidate_latency_p95_ms": round(c_p95_med, 3),
            "latency_p95_ratio": round(p95_ratio, 3) if math.isfinite(p95_ratio) else None,
            "baseline_cpu_pct_median": round(b_cpu_med, 3),
            "candidate_cpu_pct_median": round(c_cpu_med, 3),
            "cpu_reduction_pct": round(cpu_reduction_pct, 2),
            "cpu_meets_expected_25pct_target": cpu_reduction_pct >= CPU_EXPECTED_REDUCTION_PCT,
            "passed": passed,
            "failure_reasons": failures,
        }

    soak_eval: dict[str, Any] = {"present": False, "passed": False, "failure_reasons": ["SOAK_MISSING"]}
    if soak_report is not None:
        if (not isinstance(soak_report, dict)
                or any(type(soak_report.get(k)) is not int for k in ("anr_count", "egl_vk_error_count", "fd_delta"))
                or any(not _finite(soak_report.get(k)) for k in ("duration_minutes", "rss_growth_mb", "pss_growth_mb"))):
            raise Rejected("INVALID_SOAK_MEASUREMENTS")
        ahb_errors_raw = soak_report.get("ahb_errors", 0)
        if type(ahb_errors_raw) is not int or ahb_errors_raw < 0:
            raise Rejected("INVALID_SOAK_MEASUREMENTS")
        app_fd_delta = soak_report.get("app_fd_delta")
        gpu_fd_delta = soak_report.get("gpu_fd_delta")
        if ((app_fd_delta is not None and type(app_fd_delta) is not int)
                or (gpu_fd_delta is not None and type(gpu_fd_delta) is not int)):
            raise Rejected("INVALID_SOAK_MEASUREMENTS")
        soak_failures: list[str] = []
        anr_count = int(soak_report.get("anr_count", 0))
        egl_vk_errors = int(soak_report.get("egl_vk_error_count", 0))
        rss_growth = float(soak_report.get("rss_growth_mb", 0.0))
        pss_growth = float(soak_report["pss_growth_mb"])
        fd_delta = int(soak_report.get("fd_delta", 0))
        duration_min = float(soak_report.get("duration_minutes", 0.0))
        actual_tier = soak_report.get("actual_tier")
        gpu_stop_result = soak_report.get("gpu_stop_result")
        if duration_min < DEFAULT_SOAK_MINUTES:
            soak_failures.append(f"SOAK_DURATION_SHORT({duration_min}<{DEFAULT_SOAK_MINUTES})")
        if anr_count != 0:
            soak_failures.append(f"SOAK_ANR_NONZERO({anr_count})")
        if egl_vk_errors != 0:
            soak_failures.append(f"SOAK_EGL_VK_ERRORS_NONZERO({egl_vk_errors})")
        if ahb_errors_raw != 0:
            soak_failures.append(f"SOAK_AHB_ERRORS_NONZERO({ahb_errors_raw})")
        if actual_tier is not None and actual_tier != "HOST_COMPOSITE_ACTIVE":
            soak_failures.append(f"SOAK_TIER_DOWNGRADED({actual_tier})")
        if gpu_stop_result is not None and gpu_stop_result != "CONFIRMED":
            soak_failures.append(f"SOAK_GPU_STOP_UNCONFIRMED({gpu_stop_result})")
        if rss_growth >= SOAK_MAX_RSS_GROWTH_MB:
            soak_failures.append(f"SOAK_RSS_GROWTH_HIGH({rss_growth:.2f}>={SOAK_MAX_RSS_GROWTH_MB})")
        if pss_growth >= SOAK_MAX_RSS_GROWTH_MB:
            soak_failures.append(f"SOAK_PSS_GROWTH_HIGH({pss_growth:.2f}>={SOAK_MAX_RSS_GROWTH_MB})")
        if fd_delta > SOAK_MAX_FD_DELTA:
            soak_failures.append(f"SOAK_FD_LEAK({fd_delta}>{SOAK_MAX_FD_DELTA})")
        if app_fd_delta is not None and app_fd_delta > SOAK_MAX_FD_DELTA:
            soak_failures.append(f"SOAK_APP_FD_LEAK({app_fd_delta}>{SOAK_MAX_FD_DELTA})")
        if gpu_fd_delta is not None and gpu_fd_delta > SOAK_MAX_FD_DELTA:
            soak_failures.append(f"SOAK_GPU_FD_LEAK({gpu_fd_delta}>{SOAK_MAX_FD_DELTA})")
        soak_passed = len(soak_failures) == 0
        soak_eval = {
            "present": True,
            "duration_minutes": duration_min,
            "anr_count": anr_count,
            "egl_vk_error_count": egl_vk_errors,
            "ahb_errors": ahb_errors_raw,
            "rss_growth_mb": rss_growth,
            "pss_growth_mb": pss_growth,
            "fd_delta": fd_delta,
            "passed": soak_passed,
            "failure_reasons": soak_failures,
        }
        if actual_tier is not None:
            soak_eval["actual_tier"] = str(actual_tier)
        if gpu_stop_result is not None:
            soak_eval["gpu_stop_result"] = str(gpu_stop_result)
        if app_fd_delta is not None:
            soak_eval["app_fd_delta"] = app_fd_delta
        if gpu_fd_delta is not None:
            soak_eval["gpu_fd_delta"] = gpu_fd_delta

    integrity_ok = len(integrity_errors) == 0
    return {
        "schema": AB_SCHEMA,
        "expected_rounds": expected_rounds,
        "integrity_ok": integrity_ok,
        "integrity_errors": integrity_errors,
        "workloads": workload_summaries,
        "soak": soak_eval,
        "paired_passed": integrity_ok and all_thresholds_passed,
        "sign_off_passed": (integrity_ok and all_thresholds_passed and soak_eval["passed"]
                            and expected_rounds >= MIN_SIGN_OFF_ROUNDS and set(workloads) == set(VALID_WORKLOADS)),
    }


class AdbClient:
    """Thin adb subprocess wrapper scoped to one device serial."""

    def __init__(self, serial: str) -> None:
        self.serial = serial

    def run(self, argv: list[str], *, timeout: int = 120) -> tuple[int, str, str]:
        proc = subprocess.run(
            ["adb", "-s", self.serial, *argv],
            shell=False,
            text=True,
            capture_output=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout,
            check=False,
        )
        return proc.returncode, proc.stdout, proc.stderr


def _residuals(adb: Any) -> list[dict[str, Any]]:
    rc, output, _ = adb.run(["shell", "ps", "-A", "-o", "USER,PID,ARGS"], timeout=20)
    if rc != 0 or not output.strip():
        raise Rejected("PROCESS_LIST_UNAVAILABLE")
    return find_residual_processes(output)


def load_soak_report(raw_path: str | Path) -> dict[str, Any]:
    path = Path(raw_path)
    if path.is_symlink():
        raise Rejected("SOAK_REPORT_SYMLINK")
    if not path.is_file():
        raise Rejected("SOAK_REPORT_NOT_FOUND")
    try:
        parsed = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError, OverflowError) as error:
        raise Rejected("INVALID_SOAK_REPORT_JSON") from error
    if not isinstance(parsed, dict):
        raise Rejected("INVALID_SOAK_MEASUREMENTS")
    candidate = parsed.get("soak") if isinstance(parsed.get("soak"), dict) else parsed
    required_int = ("anr_count", "egl_vk_error_count", "fd_delta")
    required_num = ("duration_minutes", "rss_growth_mb", "pss_growth_mb")
    if (any(type(candidate.get(k)) is not int for k in required_int)
            or any(not _finite(candidate.get(k)) for k in required_num)):
        raise Rejected("INVALID_SOAK_MEASUREMENTS")
    return sanitize_value(candidate)


def run_paired_ab_campaign(
    adb: Any,
    *,
    package: str,
    evidence_dir: Path,
    workloads: list[str],
    rounds: int,
    warmup_seconds: int,
    device_alias: str,
    require_min_rounds: bool = True,
    soak_report: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Execute paired A/B runner against an isolated QA target, always restoring stayon."""
    target = validate_w04_qa_package(package)
    out_dir = validate_evidence_dir(evidence_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    alias = validate_device_alias(device_alias)
    run_token = secrets.token_hex(16)

    if (type(rounds) is not int or not 1 <= rounds <= 50
            or (require_min_rounds and rounds < MIN_SIGN_OFF_ROUNDS)):
        raise Rejected("INVALID_ROUNDS")
    if type(warmup_seconds) is not int or not 0 <= warmup_seconds <= 300:
        raise Rejected("INVALID_WARMUP")
    if validate_workloads(",".join(workloads)) != workloads:
        raise Rejected("INVALID_WORKLOAD_SET")
    if _residuals(adb):
        raise Rejected("RESIDUAL_PROCESSES_BEFORE_RUN")
    setting = "stay_on_while_plugged_in"
    rc, original, _ = adb.run(["shell", "settings", "get", "global", setting], timeout=15)
    original = original.strip()
    if rc or not re.fullmatch(r"null|[0-9]+", original):
        raise Rejected("STAYON_STATE_UNAVAILABLE")
    try:
        rc, _, _ = adb.run(["shell", "svc", "power", "stayon", "usb"], timeout=15)
        if rc:
            raise Rejected("STAYON_SETUP_FAILED")

        schedule = build_paired_schedule(rounds, alternating=True)
        collected_runs: list[dict[str, Any]] = []
        active_soak_report: dict[str, Any] | None = soak_report

        rc, out, err = adb.run(
            [
                "shell",
                "am",
                "instrument",
                "-w",
                "-r",
                "-e",
                "phase",
                PROBE_PHASE,
                "-e",
                "run_token",
                run_token,
                "-e",
                "workloads",
                ",".join(workloads),
                "-e",
                "rounds",
                str(rounds),
                "-e",
                "warmup_seconds",
                str(warmup_seconds),
                target.instrumentation_component,
            ],
            timeout=max(600, rounds * len(workloads) * 180),
        )
        if rc != 0:
            raise Rejected(f"INSTRUMENTATION_FAILED:{rc}")

        raw_json = _extract_bundle_json(out, PROBE_RESULT_BUNDLE_KEY)
        if raw_json is None:
            rc_cat, cat_out, _ = adb.run(
                ["shell", "run-as", target.app_package, "cat", PROBE_RESULT_FALLBACK_PATH],
                timeout=30,
            )
            if rc_cat == 0 and cat_out.strip():
                raw_json = json.loads(cat_out)

        if not isinstance(raw_json, dict):
            raise Rejected("MISSING_PROBE_JSON_PAYLOAD")
        if (raw_json.get("schema") != PROBE_SCHEMA or raw_json.get("phase") != PROBE_PHASE
                or raw_json.get("run_token") != run_token or raw_json.get("status") != "ok"
                or raw_json.get("skip_stop") is not False):
            raise Rejected("STALE_OR_FAILED_PROBE")
        phases = raw_json.get("phases")
        receipt = phases.get(PROBE_PHASE) if isinstance(phases, dict) else None
        collected_runs = raw_json.get("runs")
        if (not isinstance(collected_runs, list) or not isinstance(receipt, dict)
                or receipt.get("rounds") != rounds or receipt.get("workloads") != workloads
                or receipt.get("warmup_seconds") != warmup_seconds
                or receipt.get("runs_count") != len(collected_runs)):
            raise Rejected("PROBE_CAMPAIGN_MISMATCH")
        if active_soak_report is None:
            active_soak_report = raw_json.get("soak")
        residuals = _residuals(adb)

        summary = evaluate_paired_runs(
            collected_runs,
            workloads,
            expected_rounds=rounds,
            require_min_rounds=require_min_rounds,
            soak_report=active_soak_report,
        )
        if residuals:
            summary["integrity_errors"].append("RESIDUAL_PROCESSES_AFTER_RUN")
            summary["integrity_ok"] = summary["paired_passed"] = summary["sign_off_passed"] = False
        if warmup_seconds < DEFAULT_WARMUP_SECONDS:
            summary["sign_off_passed"] = False
        report = {
            "schema": AB_SCHEMA,
            "generated_at_utc": datetime.now(timezone.utc).isoformat(),
            "device_alias": alias,
            "qa_package": target.app_package,
            "warmup_seconds": warmup_seconds,
            "schedule": [
                {"round": r, "order": order, "mode": mode}
                for (r, order, mode) in schedule
            ],
            "residual_processes": residuals,
            "residuals_clean": len(residuals) == 0,
            "summary": summary,
            "runs": collected_runs,
        }
        sanitized = sanitize_value(report, forbidden_literals=(getattr(adb, "serial", ""), run_token))
        (out_dir / "gfx-host-composite-ab-report.json").write_text(
            json.dumps(sanitized, indent=2, ensure_ascii=False, allow_nan=False) + "\n",
            encoding="utf-8",
        )
        return sanitized
    except (ValueError, OverflowError) as error:
        raise Rejected("INVALID_PROBE_JSON") from error
    finally:
        restore = (["delete", "global", setting] if original == "null"
                   else ["put", "global", setting, original])
        rc, _, _ = adb.run(["shell", "settings", *restore], timeout=15)
        if rc:
            raise Rejected("STAYON_RESTORE_FAILED")


def _extract_bundle_json(instrument_stdout: str, key: str) -> dict[str, Any] | None:
    prefix = f"INSTRUMENTATION_RESULT: {key}="
    for line in instrument_stdout.splitlines():
        if line.startswith(prefix):
            raw = line[len(prefix) :].strip()
            return json.loads(raw)
    return None


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="Target ADB device serial")
    parser.add_argument("--package", default=W04_QA_PACKAGE, help="Isolated QA package")
    parser.add_argument("--evidence-dir", required=True, help="Host output dir strictly outside repo")
    parser.add_argument("--workloads", default=",".join(VALID_WORKLOADS))
    parser.add_argument("--rounds", type=int, default=MIN_SIGN_OFF_ROUNDS)
    parser.add_argument("--warmup-seconds", type=int, default=DEFAULT_WARMUP_SECONDS)
    parser.add_argument("--device-alias", default="device-4k")
    parser.add_argument("--soak-report", default=None,
                        help="Optional path to external sanitized soak summary JSON for full sign-off evaluation.")
    parser.add_argument("--paired-only", action="store_true",
                        help="Return success for paired metrics alone. Does not certify the 30-minute soak.")
    args = parser.parse_args(argv)

    try:
        workloads = validate_workloads(args.workloads)
        external_soak = load_soak_report(args.soak_report) if args.soak_report else None
        adb = AdbClient(args.serial)
        report = run_paired_ab_campaign(
            adb,
            package=args.package,
            evidence_dir=Path(args.evidence_dir),
            workloads=workloads,
            rounds=args.rounds,
            warmup_seconds=args.warmup_seconds,
            device_alias=args.device_alias,
            soak_report=external_soak,
        )
    except Rejected as error:
        print(f"REJECTED: {error}", file=sys.stderr)
        return 2
    except (OSError, subprocess.TimeoutExpired):
        print("REJECTED: ADB_OR_EVIDENCE_IO_FAILED", file=sys.stderr)
        return 2

    gate = "paired_passed" if args.paired_only else "sign_off_passed"
    passed = bool(report["summary"][gate] and report["residuals_clean"])
    print(json.dumps(report["summary"], indent=2))
    return 0 if passed else 1


if __name__ == "__main__":
    raise SystemExit(main())
