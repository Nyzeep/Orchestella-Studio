#!/usr/bin/env python3
"""Host orchestrator for W01.05 4 KB full-chain regression & launch performance validation."""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path
from typing import Any

sys.path.insert(0, os.path.dirname(__file__))
import evidence_provenance as prov  # noqa: E402
import qa_package_guard as qa_guard  # noqa: E402
import run_w305_perf_bench as bench  # noqa: E402

DEFAULT_QA_PURPOSE = "w0105"
INSTRUMENTATION_CLASS = "io.github.nyzeep.orchestella.W0105FullValidationProbe"
QA_PACKAGE = "io.github.nyzeep.orchestella.qa.w0105"
INSTRUMENTATION = f"{QA_PACKAGE}.test/{INSTRUMENTATION_CLASS}"

DEBIAN_ROOTFS_TAR = "debian-13-rootfs.tar.xz"
DEBIAN_ROOTFS_SHA256 = "e4d504e13e43a384227639b74391ef164a67d916aa8f8a9871ecd73dc577db91"
UBUNTU_UML_ROOTFS_TAR = "ubuntu-24.04.5-uml-arm64-rootfs.tar.gz"
UBUNTU_UML_ROOTFS_SHA256 = "73fc53a8659b8afddd6d7d095798ea69ec61b157def404fd518fbba4ff5fa6b7"
UBUNTU_UML_ROOTFS_SIZE_BYTES = 50108016

PAGE_SIZE_ALIASES = dict(bench.PAGE_SIZE_ALIASES)
DEFAULT_MAX_TEMP_C = 42.0
DEFAULT_DEBIAN_SAMPLES = 30
DEFAULT_ALPINE_PAIRS = 30
DEFAULT_RECONNECT_SAMPLES = 30
DEFAULT_QEMU_REF_SAMPLES = 3

RESIDUAL_PROCESS_TOKENS: tuple[str, ...] = bench.RESIDUAL_PROCESS_TOKENS + (
    "libuml_kernel_full.so",
    "libuml_stub_full.so",
)

REQUIRED_FUNCTIONAL_CHECKS: tuple[str, ...] = (
    "preflight",
    "normal_entry_check",
    "debian_full_chain",
    "fault_and_compat",
)

# W02·04: real-click App control-plane mode. Each action boots cleanly from
# STOPPED and shuts down cleanly via the App UI to STOPPED, so
# residual_allowance stays 0 throughout and debian_full_chain is enforced in
# the W02·04 required check gate.
W0204_CONTROL_PLANE_MODE = "w0204_control_plane"
W0204_REQUIRED_FUNCTIONAL_CHECKS: tuple[str, ...] = (
    "preflight",
    "w0204_wizard_create",
    "w0204_feature_online",
    "w0204_offline_leg",
    "w0204_recovery_cycle",
    "debian_full_chain",
)

W0205_UBUNTU_LTS_MODE = "w0205_ubuntu_lts"
W0205_REQUIRED_FUNCTIONAL_CHECKS: tuple[str, ...] = (
    "preflight",
    "w0205_ubuntu_wizard_create",
    "w0205_ubuntu_reboot_and_saf",
    "w0205_ubuntu_fault_states",
)

W0206_ALPINE_MODE = "w0206_alpine"
W0206_REQUIRED_FUNCTIONAL_CHECKS: tuple[str, ...] = (
    "preflight",
    "w0206_alpine_fast_e2e",
    "w0206_alpine_full_e2e",
    "w0206_alpine_fault_and_compat",
)
ALPINE_FAST_TARGET_COLD_MS = 10_000
ALPINE_FAST_TARGET_WARM_MS = 3_000
ALPINE_ROOTFS_TAR = "alpine-minirootfs-3.22.2-aarch64.tar.gz"
ALPINE_ROOTFS_SHA256 = "6bf491907b705caa5fc65773fbbc1d0954530b6c455d4446f670a4c1fdcea489"

DEBIAN_CLOCK_WINDOWS: tuple[tuple[str, str], ...] = (
    ("bridge_ready", "t0_to_bridge_ready_ms"),
    ("systemd_ready", "t0_to_systemd_ready_ms"),
    ("shell_ready", "t0_to_shell_ready_ms"),
    ("first_cmd_echo", "t0_to_first_cmd_echo_ms"),
    ("docker_daemon_ready", "t0_to_docker_daemon_ready_ms"),
    ("container_http_ready", "t0_to_container_http_ready_ms"),
    ("reattach", "reattach_ms"),
    ("roundtrip", "roundtrip_ms"),
)

DEBIAN_BUCKETS: tuple[str, ...] = (
    "first_provision",
    "cold_provisioned",
    "warm_restart",
    "warm_reconnect",
)

ALPINE_PAIRED_BUCKETS: tuple[str, ...] = (
    "cold_provisioned",
    "warm_restart",
    "warm_reconnect",
)

# Re-export reused helpers for clean module seam.
utc_now_iso = bench.utc_now_iso
sanitize_text = bench.sanitize_text
validate_device_alias = bench.validate_device_alias
validate_host_page_size = bench.validate_host_page_size
load_ledger = prov.load_jsonl_strict
next_run_id = prov.next_run_id
append_ledger_records = prov.append_jsonl_atomic
nearest_rank_percentile = bench.nearest_rank_percentile
compute_p95_speedup_ratio = bench.compute_p95_speedup_ratio
clean_uninstall_orchestella_packages = qa_guard.clean_uninstall_qa_target
read_battery_temperature_c = bench.read_battery_temperature_c
wait_for_thermal_cooldown = bench.wait_for_thermal_cooldown
verify_apk_16kb = bench.verify_apk_16kb
parse_dumpsys_package_meta = bench.parse_dumpsys_package_meta
sha256_file = prov.sha256_file


def find_residual_uml_processes(ps_output: str) -> list[dict[str, Any]]:
    matches: list[dict[str, Any]] = []
    for raw in ps_output.splitlines():
        line = raw.strip()
        if not line:
            continue
        for token in RESIDUAL_PROCESS_TOKENS:
            if token in line:
                parts = line.split()
                pid = None
                for part in parts:
                    if part.isdigit():
                        pid = int(part)
                        break
                matches.append(
                    {
                        "pid": pid,
                        "token": token,
                        "summary": sanitize_text(" ".join(parts[:4]), max_len=120),
                    }
                )
                break
    return matches


def paired_profile_order(pair_index: int) -> tuple[str, str]:
    if pair_index < 1:
        raise ValueError(f"pair_index must be >= 1, got {pair_index}")
    return ("fast", "full") if pair_index % 2 == 1 else ("full", "fast")


def prepare_with_single_retry(run_once_fn: Any) -> bool:
    """Runs a preparation step up to two attempts; returns True on PASS."""
    for attempt in range(2):
        res = run_once_fn(attempt)
        if res.get("status") == "PASS":
            return True
    return False


def build_cold_warm_block_schedule(total_count: int, block_size: int = 5) -> list[tuple[str, list[int]]]:
    if total_count < 1 or block_size < 1:
        raise ValueError("total_count and block_size must be >= 1")
    schedule: list[tuple[str, list[int]]] = []
    block_idx = 0
    for start in range(1, total_count + 1, block_size):
        block_idx += 1
        end = min(total_count, start + block_size - 1)
        indices = list(range(start, end + 1))
        if block_idx % 2 == 1:
            schedule.append(("cold_provisioned", indices))
            schedule.append(("warm_restart_batch", indices))
        else:
            schedule.append(("warm_restart_batch", indices))
            schedule.append(("cold_provisioned", indices))
    return schedule


def _summarize_numeric_values(values: list[int | float]) -> dict[str, Any]:
    if not values:
        return {
            "count": 0,
            "min_ms": None,
            "p50_ms": None,
            "p95_ms": None,
            "max_ms": None,
            "mean_ms": None,
        }
    ordered = sorted(values)
    n = len(ordered)
    return {
        "count": n,
        "min_ms": ordered[0],
        "p50_ms": nearest_rank_percentile(ordered, 0.50),
        "p95_ms": nearest_rank_percentile(ordered, 0.95),
        "max_ms": ordered[-1],
        "mean_ms": round(sum(ordered) / n, 2),
    }


def _collect_window_stats(rows: list[dict[str, Any]]) -> dict[str, dict[str, Any]]:
    windows: dict[str, dict[str, Any]] = {}
    for win_name, field_key in DEBIAN_CLOCK_WINDOWS:
        vals: list[int | float] = []
        for row in rows:
            v = row.get(field_key)
            if isinstance(v, (int, float)) and not isinstance(v, bool) and v >= 0:
                vals.append(v)
        windows[win_name] = _summarize_numeric_values(vals)
    return windows


class WorkloadMismatchError(ValueError):
    """Raised when per-row workload signatures conflict within or across comparison sides."""

    def __init__(self, detail: str, *, conflicts: list[dict[str, Any]] | None = None) -> None:
        super().__init__(detail)
        self.conflicts = list(conflicts or [])


class StrictValidationError(ValueError):
    """Raised when a PASS sample row fails strict W02.03 field validation."""

    def __init__(
        self,
        detail: str,
        *,
        sample_id: str | None = None,
        field: str | None = None,
        reason: str = "invalid_row",
    ) -> None:
        super().__init__(detail)
        self.sample_id = sample_id
        self.field = field
        self.reason = reason


def _is_strict_number(value: Any) -> bool:
    """Non-bool finite int/float check used by all strict numeric rules."""
    return isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(value)


STRICT_WINDOW_FIELDS: tuple[str, ...] = tuple(field for _, field in DEBIAN_CLOCK_WINDOWS)

# PASS rows in these buckets must not omit the listed clock windows entirely.
STRICT_BUCKET_REQUIRED_WINDOWS: dict[str, tuple[str, ...]] = {
    "first_provision": ("t0_to_shell_ready_ms", "t0_to_first_cmd_echo_ms"),
    "cold_provisioned": ("t0_to_shell_ready_ms", "t0_to_first_cmd_echo_ms"),
    "warm_restart": ("t0_to_shell_ready_ms",),
    "warm_reconnect": ("t0_to_shell_ready_ms",),
}

# Bucket-required window enforcement only applies to the primary perf suites;
# auxiliary reference suites keep type/range validation without omission checks.
STRICT_WINDOW_ENFORCED_SUITES: frozenset[str] = frozenset({"debian_full", "alpine_paired_fast_vs_full"})

# Optional W02.03 probe passthrough fields (see _build_perf_row_from_sample).
STRICT_NEW_NUMERIC_FIELDS: tuple[str, ...] = (
    "requested_vcpus",
    "resolved_vcpus",
    "guest_online_cpu_count",
    "mem_total_mb",
    "mem_available_mb",
)
STRICT_NEW_STRING_FIELDS: tuple[str, ...] = (
    "cpu_limit_source",
    "interception_mode",
    "clock_source",
    "net_state_observed",
)
STRICT_NEW_LIST_FIELDS: tuple[str, ...] = (
    "guest_online_cpu_list",
    "guest_affinity_cpu_list",
    "cpu_possible_list",
)


def validate_sample_row_strict(
    row: dict[str, Any],
    *,
    suite: str | None = None,
    bucket: str | None = None,
) -> None:
    """Strictly validate a PASS sample row; raise StrictValidationError on any violation.

    Non-PASS rows and non-sample record types are accepted untouched. Legacy rows
    that predate the optional W02.03 probe fields remain readable (absent keys are
    never an error; keys present with invalid payloads are rejected).
    """
    if row.get("record_type") not in ("perf_sample", "paired_sample"):
        return
    if row.get("status") != "PASS":
        return
    sid = str(row.get("sample_id") or "<unnamed>")

    def _reject(field: str, reason: str, detail: str) -> None:
        raise StrictValidationError(f"sample {sid}: {detail}", sample_id=sid, field=field, reason=reason)

    profile = row.get("profile")
    if not isinstance(profile, str) or not profile.strip():
        _reject("profile", "invalid_profile", f"profile must be a non-empty string, got {profile!r}")

    for fld, minimum in (("vcpu", 1), ("ram_mb", 256)):
        val = row.get(fld)
        if not isinstance(val, int) or isinstance(val, bool) or val < minimum:
            _reject(fld, "invalid_workload_field", f"{fld} must be int >= {minimum}, got {val!r}")

    for fld in STRICT_WINDOW_FIELDS:
        val = row.get(fld)
        if val is None:
            continue
        if not _is_strict_number(val) or val < 0:
            _reject(fld, "invalid_window_value", f"{fld} must be null or a finite number >= 0, got {val!r}")

    if bucket is not None and (suite is None or suite in STRICT_WINDOW_ENFORCED_SUITES):
        for fld in STRICT_BUCKET_REQUIRED_WINDOWS.get(bucket, ()):
            if row.get(fld) is None:
                _reject(fld, "missing_required_window", f"required window {fld} missing for bucket {bucket!r}")

    stop = row.get("stop_result")
    if stop != "CONFIRMED":
        _reject("stop_result", "stop_unconfirmed", f"stop_result must be 'CONFIRMED' on PASS rows, got {stop!r}")

    for fld in ("temp_c_before", "temp_c_after"):
        val = row.get(fld)
        if val is None:
            continue
        if not _is_strict_number(val) or val < 0:
            _reject(fld, "invalid_temperature", f"{fld} must be null or a finite number >= 0, got {val!r}")

    for fld in STRICT_NEW_NUMERIC_FIELDS:
        val = row.get(fld)
        if fld not in row or val is None:
            continue
        if not _is_strict_number(val) or val < 0:
            _reject(fld, "invalid_numeric_field", f"{fld} must be null or a finite number >= 0, got {val!r}")

    for fld in STRICT_NEW_STRING_FIELDS:
        val = row.get(fld)
        if fld not in row or val is None:
            continue
        if not isinstance(val, str):
            _reject(fld, "invalid_string_field", f"{fld} must be null or a string, got {val!r}")

    for fld in STRICT_NEW_LIST_FIELDS:
        val = row.get(fld)
        if fld not in row or val is None:
            continue
        if not isinstance(val, list) or any(not isinstance(item, int) or isinstance(item, bool) for item in val):
            _reject(fld, "invalid_list_field", f"{fld} must be null or a list of ints, got {val!r}")

    # W02·03 (axis-2 G2): when the row carries measured CPU evidence, it must agree with
    # the requested value; any divergence makes the comparison invalid instead of letting
    # a mis-pinned launch (e.g. an SMP guest that brought up every host CPU) pass as the
    # declared workload. Absent fields stay readable for legacy rows.
    vcpu = row.get("vcpu")
    resolved = row.get("resolved_vcpus")
    if resolved is not None and resolved != vcpu:
        _reject(
            "resolved_vcpus",
            "measured_cpu_mismatch",
            f"resolved_vcpus {resolved!r} does not match the requested vcpu {vcpu!r}",
        )
    online = row.get("guest_online_cpu_count")
    if online is not None and online != vcpu:
        _reject(
            "guest_online_cpu_count",
            "measured_cpu_mismatch",
            f"guest_online_cpu_count {online!r} does not match the requested vcpu {vcpu!r}",
        )


WORKLOAD_SIGNATURE_FIELDS: tuple[str, ...] = ("distro", "distro_version", "network_mode", "ram_mb", "vcpu")


def _extract_workload_signature(rows: list[dict[str, Any]]) -> dict[str, Any] | None:
    """Collect the per-row workload signature over ALL rows; require one unique value set.

    Returns ``None`` for an empty row list. ``None`` and missing signature fields are
    treated as the same "undeclared" value and surfaced via ``undeclared_fields`` so
    undeclared-vs-undeclared equivalence never passes silently without a trace.
    """
    by_sig: dict[tuple[Any, ...], list[str]] = {}
    for idx, row in enumerate(rows):
        sig = tuple(row.get(f) for f in WORKLOAD_SIGNATURE_FIELDS)
        sid = str(row.get("sample_id") or f"_row_{idx}")
        by_sig.setdefault(sig, []).append(sid)
    if not by_sig:
        return None
    if len(by_sig) > 1:
        ordered = sorted(by_sig.items(), key=lambda kv: kv[1][0])
        conflicts = [
            {"sample_ids": sids, **dict(zip(WORKLOAD_SIGNATURE_FIELDS, sig))}
            for sig, sids in ordered
        ]
        detail = "; ".join(
            f"sample {sids[0]} has " + ", ".join(f"{f}={v!r}" for f, v in zip(WORKLOAD_SIGNATURE_FIELDS, sig))
            for sig, sids in ordered
        )
        raise WorkloadMismatchError(
            f"Workload signature differs across rows ({len(by_sig)} distinct sets): {detail}",
            conflicts=conflicts,
        )
    sig = next(iter(by_sig))
    return {
        "values": sig,
        "undeclared_fields": [f for f, v in zip(WORKLOAD_SIGNATURE_FIELDS, sig) if v is None],
    }


def _format_workload_signature(sig: dict[str, Any] | None) -> str:
    if sig is None:
        return "<no-rows>"
    return "{" + ", ".join(f"{f}={v!r}" for f, v in zip(WORKLOAD_SIGNATURE_FIELDS, sig["values"])) + "}"


def compute_equivalent_comparison(
    *,
    baseline_rows: list[dict[str, Any]],
    candidate_rows: list[dict[str, Any]],
    metric_key: str = "t0_to_shell_ready_ms",
    suite: str | None = None,
    bucket: str | None = None,
) -> dict[str, Any]:
    # Strict per-row validation first (A): any invalid PASS row refuses the comparison.
    for row in baseline_rows:
        if row.get("status") == "PASS":
            validate_sample_row_strict(row, suite=suite, bucket=bucket)
    for row in candidate_rows:
        if row.get("status") == "PASS":
            validate_sample_row_strict(row, suite=suite, bucket=bucket)
    # profile is the declared variable under test: it must be consistent within each
    # side, but may differ across sides.
    for label, rows in (("baseline", baseline_rows), ("candidate", candidate_rows)):
        profiles = {row.get("profile") for row in rows if row.get("status") == "PASS"}
        if len(profiles) > 1:
            ref_profile = min(str(p) for p in profiles)
            offender = next(
                str(row.get("sample_id") or "<unnamed>")
                for row in rows
                if row.get("status") == "PASS" and str(row.get("profile")) != ref_profile
            )
            raise StrictValidationError(
                f"{label} comparison side mixes profiles {sorted(str(p) for p in profiles)} (e.g. sample {offender})",
                sample_id=offender,
                field="profile",
                reason="profile_mismatch",
            )
    base_sig = _extract_workload_signature(baseline_rows)
    cand_sig = _extract_workload_signature(candidate_rows)
    if base_sig is None or cand_sig is None or base_sig["values"] != cand_sig["values"]:
        raise WorkloadMismatchError(
            f"Non-equivalent workload comparison refused: baseline={_format_workload_signature(base_sig)} "
            f"vs candidate={_format_workload_signature(cand_sig)}"
        )
    base_vals: list[int | float] = []
    for row in baseline_rows:
        if row.get("status") != "PASS":
            continue
        val = row.get(metric_key)
        if not _is_strict_number(val) or val < 0:
            raise StrictValidationError(
                f"sample {row.get('sample_id')}: metric {metric_key} must be a finite number >= 0, got {val!r}",
                sample_id=str(row.get("sample_id") or "<unnamed>"),
                field=metric_key,
                reason="invalid_metric_value",
            )
        base_vals.append(val)
    cand_vals: list[int | float] = []
    for row in candidate_rows:
        if row.get("status") != "PASS":
            continue
        val = row.get(metric_key)
        if not _is_strict_number(val) or val < 0:
            raise StrictValidationError(
                f"sample {row.get('sample_id')}: metric {metric_key} must be a finite number >= 0, got {val!r}",
                sample_id=str(row.get("sample_id") or "<unnamed>"),
                field=metric_key,
                reason="invalid_metric_value",
            )
        cand_vals.append(val)
    if not base_vals or not cand_vals:
        raise StrictValidationError(
            f"P95 unavailable for metric {metric_key}: baseline_samples={len(base_vals)} "
            f"candidate_samples={len(cand_vals)}; refusing silent null",
            field=metric_key,
            reason="missing_p95_window",
        )
    base_p95 = nearest_rank_percentile(base_vals, 0.95)
    cand_p95 = nearest_rank_percentile(cand_vals, 0.95)
    speedup = compute_p95_speedup_ratio(cand_p95, base_p95)
    return {
        "equivalent_workload": True,
        "signature": {
            **dict(zip(WORKLOAD_SIGNATURE_FIELDS, base_sig["values"])),
            "undeclared_fields": base_sig["undeclared_fields"],
        },
        "baseline_p95_ms": base_p95,
        "candidate_p95_ms": cand_p95,
        "p95_speedup_ratio": round(speedup, 8) if speedup is not None else None,
    }


def _extract_retry_records(
    records: list[dict[str, Any]],
    *,
    record_types: tuple[str, ...],
    suite: str,
    bucket: str,
    host_page_size: int | None,
) -> list[dict[str, Any]]:
    """Extract FAIL/TIMEOUT attempts plus supersession links from the validated ledger.

    Mirrors the per-key history rows that ``validate_and_select_ledger`` groups into
    ``history_by_key`` (same row objects, same ledger order), keyed by ledger row
    index so the supersession chain is exact.
    """
    superseded_by: dict[int, str] = {}
    for idx, row in enumerate(records):
        sup_idx = row.get("supersedes_row_index")
        if isinstance(sup_idx, int) and not isinstance(sup_idx, bool) and 0 <= sup_idx < idx:
            superseded_by[sup_idx] = str(row.get("attempt_key") or row.get("run_id") or "")
    out: list[dict[str, Any]] = []
    for idx, row in enumerate(records):
        if row.get("record_type") not in record_types:
            continue
        if row.get("suite") != suite or row.get("bucket") != bucket:
            continue
        st = row.get("status")
        if st not in ("FAIL", "TIMEOUT"):
            continue
        if host_page_size is not None and row.get("host_page_size") != host_page_size:
            continue
        out.append(
            {
                "sample_id": row.get("sample_id"),
                "attempt_key": row.get("attempt_key"),
                "attempt_index": row.get("attempt_index"),
                "run_id": row.get("run_id"),
                "status": st,
                "failure_reason": sanitize_text(row.get("failure_reason") or row.get("error"), max_len=160),
                "supersedes_run_id": row.get("supersedes_run_id"),
                "supersedes_row_index": row.get("supersedes_row_index"),
                "superseded_by": superseded_by.get(idx),
            }
        )
    return out


def compute_debian_bucket_stats(
    records: list[dict[str, Any]],
    bucket: str,
    *,
    host_page_size: int | None = None,
    suite: str = "debian_full",
    require_provenance: bool = False,
    expected_provenance_digest: str | None = None,
    expected_iterations: int | None = None,
) -> dict[str, Any]:
    selection = prov.validate_and_select_ledger(
        records,
        require_provenance=require_provenance,
        expected_provenance_digest=expected_provenance_digest,
    )
    scoped = [
        r
        for r in records
        if r.get("record_type") == "perf_sample"
        and r.get("suite") == suite
        and r.get("bucket") == bucket
        and (host_page_size is None or r.get("host_page_size") == host_page_size)
    ]
    pass_count = 0
    fail_count = 0
    timeout_count = 0
    unexplained_timeout_count = 0
    failure_reasons: dict[str, int] = {}
    temps: list[float] = []
    residual_events = 0

    for row in scoped:
        st = row.get("status")
        if (row.get("residual_process_count") or 0) > 0:
            residual_events += 1
        for tk in ("temp_c_before", "temp_c_after"):
            tv = row.get(tk)
            if isinstance(tv, (int, float)) and not isinstance(tv, bool):
                temps.append(float(tv))

        if st == "PASS":
            pass_count += 1
        elif st == "TIMEOUT":
            timeout_count += 1
            if not bool(row.get("timeout_explained", False)):
                unexplained_timeout_count += 1
            reason = sanitize_text(row.get("failure_reason") or "timeout", max_len=120) or "timeout"
            failure_reasons[reason] = failure_reasons.get(reason, 0) + 1
        elif st == "FAIL":
            fail_count += 1
            reason = sanitize_text(row.get("failure_reason") or row.get("error") or "fail", max_len=120) or "fail"
            failure_reasons[reason] = failure_reasons.get(reason, 0) + 1

    valid_rows: list[dict[str, Any]] = []
    invalid_rows: list[dict[str, Any]] = []
    profile_ref: str | None = None
    for skey, row in selection["passed_by_key"].items():
        if skey[0] != "perf_sample" or skey[1] != suite or skey[2] != bucket:
            continue
        if host_page_size is not None and row.get("host_page_size") != host_page_size:
            continue
        try:
            validate_sample_row_strict(row, suite=suite, bucket=bucket)
        except StrictValidationError as exc:
            invalid_rows.append(
                {
                    "sample_id": row.get("sample_id"),
                    "reason": exc.reason,
                    "field": exc.field,
                    "detail": str(exc),
                }
            )
            continue
        prof = row.get("profile")
        if profile_ref is None:
            profile_ref = prof
        elif prof != profile_ref:
            invalid_rows.append(
                {
                    "sample_id": row.get("sample_id"),
                    "reason": "profile_mismatch",
                    "field": "profile",
                    "detail": f"profile {prof!r} differs from bucket reference {profile_ref!r}",
                }
            )
            continue
        valid_rows.append(row)

    valid_iterations = {r.get("iteration") for r in valid_rows if isinstance(r.get("iteration"), int)}
    observed_iterations = {r.get("iteration") for r in scoped if isinstance(r.get("iteration"), int)}
    expected_count = expected_iterations if expected_iterations is not None else max(observed_iterations, default=0)
    missing_sample_ids = [i for i in range(1, max(expected_count, 0) + 1) if i not in valid_iterations]
    retry_records = _extract_retry_records(
        records,
        record_types=("perf_sample",),
        suite=suite,
        bucket=bucket,
        host_page_size=host_page_size,
    )
    total_attempts = pass_count + fail_count + timeout_count
    failure_rate = ((fail_count + timeout_count) / total_attempts) if total_attempts > 0 else 0.0

    return {
        "suite": suite,
        "bucket": bucket,
        "host_page_size": host_page_size,
        "percentile_formula": bench.PERCENTILE_FORMULA,
        "valid_pass_count": len(valid_rows),
        "pass_count": pass_count,
        "historical_fail_count": fail_count,
        "historical_timeout_count": timeout_count,
        "unexplained_timeout_count": unexplained_timeout_count,
        "total_attempts": total_attempts,
        "failure_rate": round(failure_rate, 6),
        "failure_reasons": dict(sorted(failure_reasons.items())),
        "windows": _collect_window_stats(valid_rows),
        "residual_process_events": residual_events,
        "thermal": {
            "sample_count": len(temps),
            "min_c": min(temps) if temps else None,
            "max_c": max(temps) if temps else None,
        },
        "invalid_rows": invalid_rows,
        "missing_sample_ids": missing_sample_ids,
        "retry_records": retry_records,
    }


def compute_paired_variant_stats(
    records: list[dict[str, Any]],
    bucket: str,
    *,
    host_page_size: int | None = None,
    require_provenance: bool = False,
    expected_provenance_digest: str | None = None,
    expected_pairs: int | None = None,
) -> dict[str, Any]:
    selection = prov.validate_and_select_ledger(
        records,
        require_provenance=require_provenance,
        expected_provenance_digest=expected_provenance_digest,
    )
    scoped = [
        r
        for r in records
        if r.get("record_type") == "paired_sample"
        and r.get("suite") == "alpine_paired_fast_vs_full"
        and r.get("bucket") == bucket
        and (host_page_size is None or r.get("host_page_size") == host_page_size)
    ]
    by_variant_pair: dict[str, dict[int, dict[str, Any]]] = {"fast": {}, "full": {}}
    attempts_by_variant: dict[str, dict[str, int]] = {
        v: {"pass": 0, "fail": 0, "timeout": 0} for v in ("fast", "full")
    }
    unexp_by_variant: dict[str, int] = {"fast": 0, "full": 0}
    reasons_by_variant: dict[str, dict[str, int]] = {"fast": {}, "full": {}}
    temps_by_variant: dict[str, list[float]] = {"fast": [], "full": []}

    for row in scoped:
        var = row.get("variant")
        if var not in by_variant_pair:
            continue
        for tk in ("temp_c_before", "temp_c_after"):
            tv = row.get(tk)
            if isinstance(tv, (int, float)) and not isinstance(tv, bool):
                temps_by_variant[var].append(float(tv))
        st = row.get("status")
        if st == "PASS":
            attempts_by_variant[var]["pass"] += 1
        elif st == "TIMEOUT":
            attempts_by_variant[var]["timeout"] += 1
            if not bool(row.get("timeout_explained", False)):
                unexp_by_variant[var] += 1
            reason = sanitize_text(row.get("failure_reason") or "timeout", max_len=120) or "timeout"
            reasons_by_variant[var][reason] = reasons_by_variant[var].get(reason, 0) + 1
        elif st == "FAIL":
            attempts_by_variant[var]["fail"] += 1
            reason = sanitize_text(row.get("failure_reason") or row.get("error") or "fail", max_len=120) or "fail"
            reasons_by_variant[var][reason] = reasons_by_variant[var].get(reason, 0) + 1

    invalid_rows: list[dict[str, Any]] = []
    duplicate_acc: dict[tuple[str, int], list[str]] = {}
    poisoned_slots: set[tuple[str, int]] = set()
    profile_refs: dict[str, str | None] = {"fast": None, "full": None}
    for skey, row in selection["passed_by_key"].items():
        if (
            skey[0] != "paired_sample"
            or skey[1] != "alpine_paired_fast_vs_full"
            or skey[2] != bucket
            or (host_page_size is not None and row.get("host_page_size") != host_page_size)
        ):
            continue
        sid = row.get("sample_id")
        var = row.get("variant")
        p_idx = row.get("pair_index")
        try:
            validate_sample_row_strict(row, suite="alpine_paired_fast_vs_full", bucket=bucket)
        except StrictValidationError as exc:
            invalid_rows.append(
                {
                    "sample_id": sid,
                    "reason": exc.reason,
                    "field": exc.field,
                    "detail": str(exc),
                }
            )
            continue
        if var not in by_variant_pair:
            invalid_rows.append(
                {
                    "sample_id": sid,
                    "reason": "unknown_variant",
                    "field": "variant",
                    "detail": f"variant {var!r} outside paired comparison set",
                }
            )
            continue
        if not isinstance(p_idx, int) or isinstance(p_idx, bool) or p_idx < 1:
            invalid_rows.append(
                {
                    "sample_id": sid,
                    "reason": "invalid_pair_index",
                    "field": "pair_index",
                    "detail": f"pair_index must be int >= 1, got {p_idx!r}",
                }
            )
            continue
        prof = row.get("profile")
        if profile_refs[var] is None:
            profile_refs[var] = prof
        elif prof != profile_refs[var]:
            invalid_rows.append(
                {
                    "sample_id": sid,
                    "reason": "profile_mismatch",
                    "field": "profile",
                    "detail": f"profile {prof!r} differs from variant {var!r} reference {profile_refs[var]!r}",
                }
            )
            continue
        slot_key = (var, p_idx)
        if slot_key in poisoned_slots:
            duplicate_acc[slot_key].append(str(sid))
            invalid_rows.append(
                {
                    "sample_id": sid,
                    "reason": "duplicate_pair_key",
                    "field": "pair_index",
                    "detail": f"duplicate PASS row for (variant={var!r}, pair_index={p_idx}); excluded, not overwritten",
                }
            )
            continue
        if p_idx in by_variant_pair[var]:
            poisoned_slots.add(slot_key)
            duplicate_acc[slot_key] = [str(by_variant_pair[var][p_idx].get("sample_id")), str(sid)]
            dup_detail = f"duplicate PASS rows for (variant={var!r}, pair_index={p_idx}); all excluded from pairing"
            invalid_rows.append(
                {
                    "sample_id": by_variant_pair[var][p_idx].get("sample_id"),
                    "reason": "duplicate_pair_key",
                    "field": "pair_index",
                    "detail": dup_detail,
                }
            )
            invalid_rows.append(
                {
                    "sample_id": sid,
                    "reason": "duplicate_pair_key",
                    "field": "pair_index",
                    "detail": dup_detail,
                }
            )
            del by_variant_pair[var][p_idx]
            continue
        by_variant_pair[var][p_idx] = row

    fast_pair_set = set(by_variant_pair["fast"])
    full_pair_set = set(by_variant_pair["full"])
    common_pairs = sorted(fast_pair_set & full_pair_set)
    common_pair_set = set(common_pairs)
    gap_pairs = sorted((fast_pair_set | full_pair_set) - common_pair_set)
    pair_gaps = [
        {
            "pair_index": p,
            "missing_variants": [v for v in ("fast", "full") if p not in by_variant_pair[v]],
        }
        for p in gap_pairs
    ]
    observed_pairs = {
        r.get("pair_index")
        for r in scoped
        if isinstance(r.get("pair_index"), int)
        and not isinstance(r.get("pair_index"), bool)
        and r.get("pair_index") >= 1
    }
    expected_count = (
        expected_pairs
        if expected_pairs is not None
        else max(observed_pairs | set(gap_pairs), default=0)
    )
    missing_sample_ids = [p for p in range(1, max(expected_count, 0) + 1) if p not in common_pair_set]
    duplicate_pair_keys = [
        {
            "variant": var,
            "pair_index": p_idx,
            "sample_ids": sids,
            "detail": f"duplicate PASS rows for (variant={var!r}, pair_index={p_idx}); all excluded from pairing",
        }
        for (var, p_idx), sids in sorted(duplicate_acc.items())
    ]
    retry_records = _extract_retry_records(
        records,
        record_types=("paired_sample",),
        suite="alpine_paired_fast_vs_full",
        bucket=bucket,
        host_page_size=host_page_size,
    )
    fast_rows = [by_variant_pair["fast"][p] for p in common_pairs]
    full_rows = [by_variant_pair["full"][p] for p in common_pairs]
    comparison: dict[str, Any]
    if common_pairs:
        try:
            comparison = compute_equivalent_comparison(
                baseline_rows=fast_rows,
                candidate_rows=full_rows,
                metric_key="t0_to_shell_ready_ms",
                suite="alpine_paired_fast_vs_full",
                bucket=bucket,
            )
            comparison["comparison_kind"] = "equivalent_workload"
            comparison["non_equivalence_reason"] = None
            comparison["observed_p95_ratio_full_vs_fast"] = comparison.get("p95_speedup_ratio")
        except WorkloadMismatchError:
            # W02.06: fast-up-arm64 is UP-locked to 1 vCPU whereas full-smp-arm64
            # enforces MIN_SMP_VCPUS=2 (W02.03 um-arm64-v0.3.0 SMP ncpus=1 hang).
            # Allow profile-bound vCPU pairing ONLY when every non-vCPU workload
            # dimension (distro, distro_version, network_mode, ram_mb) is strictly
            # identical and each side is internally consistent + measured-CPU valid.
            base_sig = _extract_workload_signature(fast_rows)
            cand_sig = _extract_workload_signature(full_rows)
            if base_sig is None or cand_sig is None:
                raise
            non_vcpu_idx = [i for i, f in enumerate(WORKLOAD_SIGNATURE_FIELDS) if f != "vcpu"]
            vcpu_idx = WORKLOAD_SIGNATURE_FIELDS.index("vcpu")
            base_non_vcpu = tuple(base_sig["values"][i] for i in non_vcpu_idx)
            cand_non_vcpu = tuple(cand_sig["values"][i] for i in non_vcpu_idx)
            base_vcpu = base_sig["values"][vcpu_idx]
            cand_vcpu = cand_sig["values"][vcpu_idx]
            base_profiles = {r.get("profile") for r in fast_rows if r.get("status") == "PASS"}
            cand_profiles = {r.get("profile") for r in full_rows if r.get("status") == "PASS"}
            is_profile_bound_vcpu = (
                base_non_vcpu == cand_non_vcpu
                and base_profiles == {"fast-up-arm64"}
                and cand_profiles == {"full-smp-arm64"}
                and base_vcpu == 1
                and isinstance(cand_vcpu, int)
                and not isinstance(cand_vcpu, bool)
                and cand_vcpu >= 2
            )
            if not is_profile_bound_vcpu:
                raise
            fast_metric_vals = [
                r["t0_to_shell_ready_ms"]
                for r in fast_rows
                if _is_strict_number(r.get("t0_to_shell_ready_ms"))
            ]
            full_metric_vals = [
                r["t0_to_shell_ready_ms"]
                for r in full_rows
                if _is_strict_number(r.get("t0_to_shell_ready_ms"))
            ]
            fast_p95 = nearest_rank_percentile(fast_metric_vals, 0.95) if fast_metric_vals else None
            full_p95 = nearest_rank_percentile(full_metric_vals, 0.95) if full_metric_vals else None
            obs_ratio = (
                compute_p95_speedup_ratio(full_p95, fast_p95)
                if fast_p95 is not None and full_p95 is not None and fast_p95 > 0
                else None
            )
            comparison = {
                "equivalent_workload": False,
                "comparison_kind": "profile_bound_vcpu_paired",
                "baseline_vcpu": base_vcpu,
                "candidate_vcpu": cand_vcpu,
                "non_equivalence_reason": (
                    f"fast-up-arm64 is UP-locked to {base_vcpu} vCPU while full-smp-arm64 enforces "
                    f"MIN_SMP_VCPUS=2 (measured {cand_vcpu} vCPU; W02.03 um-arm64-v0.3.0 SMP ncpus=1 "
                    "userspace hang). Device, Android APK, Alpine 3.22.2 rootfs seed, RAM, network "
                    "mode, and AB/BA thermal schedule are strictly matched."
                ),
                "p95_speedup_ratio": None,
                "observed_p95_ratio_full_vs_fast": obs_ratio,
            }
    else:
        comparison = {
            "equivalent_workload": True,
            "comparison_kind": "empty",
            "non_equivalence_reason": None,
            "p95_speedup_ratio": None,
            "observed_p95_ratio_full_vs_fast": None,
        }

    def _variant_payload(var: str, valid_rows: list[dict[str, Any]]) -> dict[str, Any]:
        att = attempts_by_variant[var]
        total = att["pass"] + att["fail"] + att["timeout"]
        fail_rate = ((att["fail"] + att["timeout"]) / total) if total > 0 else 0.0
        temps = temps_by_variant[var]
        return {
            "attempts": att,
            "total_attempts": total,
            "failure_rate": round(fail_rate, 6),
            "unexplained_timeout_count": unexp_by_variant[var],
            "failure_reasons": dict(sorted(reasons_by_variant[var].items())),
            "thermal": {
                "sample_count": len(temps),
                "min_c": min(temps) if temps else None,
                "max_c": max(temps) if temps else None,
            },
            "windows": _collect_window_stats(valid_rows),
        }

    fast_payload = _variant_payload("fast", fast_rows)
    full_payload = _variant_payload("full", full_rows)
    fast_shell_win = (fast_payload.get("windows") or {}).get("shell_ready") or {}
    fast_target_ms = (
        ALPINE_FAST_TARGET_COLD_MS
        if bucket == "cold_provisioned"
        else (ALPINE_FAST_TARGET_WARM_MS if bucket == "warm_restart" else None)
    )
    fast_budget = None
    if fast_target_ms is not None:
        p50_val = fast_shell_win.get("p50_ms")
        p95_val = fast_shell_win.get("p95_ms")
        fast_budget = {
            "target_ms": fast_target_ms,
            "metric": "t0_to_shell_ready_ms",
            "fast_p50_ms": p50_val,
            "fast_p95_ms": p95_val,
            "p50_within_target": (p50_val is not None and p50_val <= fast_target_ms),
            "p95_within_target": (p95_val is not None and p95_val <= fast_target_ms),
        }

    return {
        "bucket": bucket,
        "host_page_size": host_page_size,
        "paired_valid_count": len(common_pairs),
        "equivalent_workload": comparison["equivalent_workload"],
        "comparison_kind": comparison.get("comparison_kind"),
        "non_equivalence_reason": comparison.get("non_equivalence_reason"),
        "baseline_vcpu": comparison.get("baseline_vcpu"),
        "candidate_vcpu": comparison.get("candidate_vcpu"),
        "rootfs_seed_provenance": {
            "file_name": ALPINE_ROOTFS_TAR,
            "sha256": ALPINE_ROOTFS_SHA256,
            "same_origin_for_both_profiles": True,
        },
        "p95_speedup_ratio_full_vs_fast": comparison.get("p95_speedup_ratio"),
        "observed_p95_ratio_full_vs_fast": comparison.get("observed_p95_ratio_full_vs_fast"),
        "fast_budget_assessment": fast_budget,
        "unexplained_timeout_count": unexp_by_variant["fast"] + unexp_by_variant["full"],
        "variants": {
            "fast": fast_payload,
            "full": full_payload,
        },
        "pair_gaps": pair_gaps,
        "duplicate_pair_keys": duplicate_pair_keys,
        "invalid_rows": invalid_rows,
        "missing_sample_ids": missing_sample_ids,
        "retry_records": retry_records,
    }


def _bucket_gap_summary(stats: dict[str, Any]) -> dict[str, Any]:
    """Structured missing/invalid gap summary for one bucket (INCOMPLETE verdicts)."""
    invalid = stats.get("invalid_rows") or []
    payload: dict[str, Any] = {
        "missing_count": len(stats.get("missing_sample_ids") or []),
        "invalid_count": len(invalid),
        "missing_sample_ids": list((stats.get("missing_sample_ids") or [])[:10]),
        "invalid_sample_ids": [str(r.get("sample_id")) for r in invalid[:10]],
        "retry_count": len(stats.get("retry_records") or []),
    }
    if "pair_gaps" in stats:
        payload["pair_gap_count"] = len(stats["pair_gaps"])
    if "duplicate_pair_keys" in stats:
        payload["duplicate_pair_key_count"] = len(stats["duplicate_pair_keys"])
    return payload


def evaluate_w0105_gate(
    records: list[dict[str, Any]],
    *,
    apk_verification: dict[str, Any] | None = None,
    payload_gate_ok: bool | None = None,
    compat_blocked_page_sizes: set[int] | None = None,
    min_debian_cold_warm: int = DEFAULT_DEBIAN_SAMPLES,
    min_alpine_pairs: int = DEFAULT_ALPINE_PAIRS,
    missing_reasons_by_page_size: dict[int, str] | None = None,
    require_provenance: bool = False,
    expected_provenance_digest: str | None = None,
    required_checks: tuple[str, ...] | None = None,
) -> dict[str, Any]:
    required = required_checks if required_checks is not None else REQUIRED_FUNCTIONAL_CHECKS
    selection = prov.validate_and_select_ledger(
        records,
        require_provenance=require_provenance,
        expected_provenance_digest=expected_provenance_digest,
    )
    compat_set = compat_blocked_page_sizes or set()
    missing_overrides = missing_reasons_by_page_size or {}

    receipt_items: list[dict[str, Any]] = []
    counts = {"PASS": 0, "FAIL": 0, "MISSING": 0, "SKIPPED": 0}
    by_page_size: dict[str, dict[str, Any]] = {}
    page_verdicts: dict[int, str] = {}
    total_historical_func_fails = 0

    for ps in (4096, 16384):
        ps_rows = [r for r in records if r.get("host_page_size") == ps]
        device_rows = [r for r in ps_rows if r.get("status") != "MISSING"]
        compat_blocked = ps in compat_set

        if not device_rows and not compat_blocked:
            reason = missing_overrides.get(
                ps,
                "no-physical-16k-device-connected" if ps == 16384 else "no-physical-4k-device-connected",
            )
            page_verdicts[ps] = "MISSING"
            by_page_size[str(ps)] = {
                "host_page_size": ps,
                "device_alias": PAGE_SIZE_ALIASES[ps],
                "verdict": "MISSING",
                "reason": reason,
                "functional_checks": {},
                "debian_buckets": {},
                "alpine_paired": {},
                "qemu_ref": {},
            }
            counts["MISSING"] += 1
            receipt_items.append(
                {
                    "scope": f"host_{ps}",
                    "name": f"physical_{ps}_matrix",
                    "status": "MISSING",
                    "reason": sanitize_text(reason, max_len=120),
                }
            )
            continue

        latest_func: dict[str, dict[str, Any]] = {}
        func_attempts: dict[str, dict[str, int]] = {}
        for skey, hist in selection["history_by_key"].items():
            if skey[0] != "functional_check":
                continue
            ps_hist = [r for r in hist if r.get("host_page_size") == ps]
            if not ps_hist:
                continue
            latest_row = ps_hist[-1]
            name = str(latest_row.get("check_name") or latest_row.get("sample_id") or "unknown")
            latest_func[name] = latest_row
            bucket_cnt = func_attempts.setdefault(name, {"attempts": 0, "pass": 0, "fail": 0, "skipped": 0})
            for row in ps_hist:
                bucket_cnt["attempts"] += int(row.get("attempts") or 1)
                st = str(row.get("status") or "FAIL").upper()
                if st == "PASS":
                    bucket_cnt["pass"] += 1
                elif st == "SKIPPED":
                    bucket_cnt["skipped"] += 1
                else:
                    bucket_cnt["fail"] += 1
                    total_historical_func_fails += 1

        func_summary: dict[str, Any] = {}
        func_failed = False
        func_incomplete = False
        for req_name in required:
            row = latest_func.get(req_name)
            if row is None:
                func_incomplete = True
                func_summary[req_name] = {"status": "MISSING", "attempts": 0}
                counts["MISSING"] += 1
                receipt_items.append({"scope": f"host_{ps}", "name": req_name, "status": "MISSING"})
            else:
                st = str(row.get("status") or "FAIL").upper()
                fail_att = func_attempts[req_name]["fail"]
                reran_after_fail = st == "PASS" and fail_att > 0
                func_summary[req_name] = {
                    "status": st,
                    "attempts": func_attempts[req_name]["attempts"],
                    "fail_attempts": fail_att,
                    "reran_after_fail": reran_after_fail,
                    "detail": sanitize_text(row.get("failure_reason") or row.get("detail"), max_len=140),
                }
                if st == "PASS":
                    counts["PASS"] += 1
                elif st == "SKIPPED":
                    counts["SKIPPED"] += 1
                    func_incomplete = True
                else:
                    counts["FAIL"] += 1
                    func_failed = True
                receipt_items.append(
                    {
                        "scope": f"host_{ps}",
                        "name": req_name,
                        "status": st,
                        "fail_attempts": fail_att,
                        "reran_after_fail": reran_after_fail,
                        "detail": sanitize_text(row.get("failure_reason") or row.get("detail"), max_len=140),
                    }
                )

        # Optional functional / reference checks (e.g. debian_bench_prepare, qemu_debian_ref)
        for name, row in sorted(latest_func.items()):
            if name in required:
                continue
            st = str(row.get("status") or "FAIL").upper()
            fail_att = func_attempts[name]["fail"]
            reran_after_fail = st == "PASS" and fail_att > 0
            func_summary[name] = {
                "status": st,
                "attempts": func_attempts[name]["attempts"],
                "fail_attempts": fail_att,
                "reran_after_fail": reran_after_fail,
                "detail": sanitize_text(row.get("failure_reason") or row.get("detail"), max_len=140),
            }
            counts[st if st in counts else "FAIL"] += 1
            if st != "PASS" and st != "SKIPPED":
                func_failed = True
            receipt_items.append(
                {
                    "scope": f"host_{ps}",
                    "name": name,
                    "status": st,
                    "fail_attempts": fail_att,
                    "reran_after_fail": reran_after_fail,
                    "detail": sanitize_text(row.get("failure_reason") or row.get("detail"), max_len=140),
                }
            )

        min_fp_req = 2 if min_debian_cold_warm >= 2 else 0
        debian_expected_iterations = {
            "first_provision": min_fp_req,
            "cold_provisioned": min_debian_cold_warm,
            "warm_restart": min_debian_cold_warm,
            "warm_reconnect": min_debian_cold_warm,
        }
        debian_stats = {
            b: compute_debian_bucket_stats(
                records,
                b,
                host_page_size=ps,
                suite="debian_full",
                require_provenance=require_provenance,
                expected_provenance_digest=expected_provenance_digest,
                expected_iterations=debian_expected_iterations[b],
            )
            for b in DEBIAN_BUCKETS
        }
        alpine_stats = {
            b: compute_paired_variant_stats(
                records,
                b,
                host_page_size=ps,
                require_provenance=require_provenance,
                expected_provenance_digest=expected_provenance_digest,
                expected_pairs=min_alpine_pairs,
            )
            for b in ALPINE_PAIRED_BUCKETS
        }
        qemu_ref_stats = {
            b: compute_debian_bucket_stats(
                records,
                b,
                host_page_size=ps,
                suite="qemu_debian_ref",
                require_provenance=require_provenance,
                expected_provenance_digest=expected_provenance_digest,
            )
            for b in ("first_provision", "cold_provisioned", "warm_restart")
        }

        latest_ps_by_sid: dict[str, dict[str, Any]] = {
            str(r.get("sample_id") or f"_row_{idx}"): r
            for idx, r in enumerate(selection["latest_by_key"].values())
            if r.get("host_page_size") == ps
        }
        historical_residual_events = sum(1 for r in ps_rows if (r.get("residual_process_count") or 0) > 0)
        unresolved_residual_events = 0
        for idx, r in enumerate(ps_rows):
            if (r.get("residual_process_count") or 0) <= 0:
                continue
            if r.get("status") == "PASS":
                unresolved_residual_events += 1
                continue
            sid = str(r.get("sample_id") or f"_row_{idx}")
            latest_r = latest_ps_by_sid.get(sid)
            if latest_r is None or latest_r.get("status") != "PASS" or (latest_r.get("residual_process_count") or 0) > 0:
                unresolved_residual_events += 1

        unexplained_timeouts = sum(
            debian_stats[b]["unexplained_timeout_count"] for b in DEBIAN_BUCKETS
        ) + sum(
            alpine_stats[b]["unexplained_timeout_count"] for b in ALPINE_PAIRED_BUCKETS
        )
        strict_invalid_total = sum(len(debian_stats[b]["invalid_rows"]) for b in DEBIAN_BUCKETS) + sum(
            len(alpine_stats[b]["invalid_rows"]) for b in ALPINE_PAIRED_BUCKETS
        )
        fp_ok = debian_stats["first_provision"]["valid_pass_count"] >= min_fp_req
        cold_ok = debian_stats["cold_provisioned"]["valid_pass_count"] >= min_debian_cold_warm
        warm_ok = debian_stats["warm_restart"]["valid_pass_count"] >= min_debian_cold_warm
        rec_ok = debian_stats["warm_reconnect"]["valid_pass_count"] >= min_debian_cold_warm
        alpine_cold_ok = alpine_stats["cold_provisioned"]["paired_valid_count"] >= min_alpine_pairs
        alpine_warm_ok = alpine_stats["warm_restart"]["paired_valid_count"] >= min_alpine_pairs
        alpine_rec_ok = alpine_stats["warm_reconnect"]["paired_valid_count"] >= min_alpine_pairs

        apk_failed = apk_verification is not None and not bool(apk_verification.get("passed"))
        payload_failed = payload_gate_ok is False

        if compat_blocked or func_failed or unresolved_residual_events > 0 or unexplained_timeouts > 0 or apk_failed or payload_failed:
            ps_verdict = "FAIL"
        elif func_incomplete or strict_invalid_total > 0 or not (fp_ok and cold_ok and warm_ok and rec_ok and alpine_cold_ok and alpine_warm_ok and alpine_rec_ok):
            ps_verdict = "INCOMPLETE"
        else:
            ps_verdict = "PASS"

        page_verdicts[ps] = ps_verdict
        page_payload: dict[str, Any] = {
            "host_page_size": ps,
            "device_alias": PAGE_SIZE_ALIASES[ps],
            "verdict": ps_verdict,
            "compat_16kb_blocked": compat_blocked,
            "residual_process_events": unresolved_residual_events,
            "unresolved_residual_process_events": unresolved_residual_events,
            "historical_residual_process_events": historical_residual_events,
            "functional_checks": func_summary,
            "debian_buckets": debian_stats,
            "alpine_paired": alpine_stats,
            "qemu_ref": qemu_ref_stats,
        }
        if ps_verdict == "INCOMPLETE":
            page_payload["gaps"] = {
                "debian_buckets": {b: _bucket_gap_summary(debian_stats[b]) for b in DEBIAN_BUCKETS},
                "alpine_paired": {b: _bucket_gap_summary(alpine_stats[b]) for b in ALPINE_PAIRED_BUCKETS},
            }
        by_page_size[str(ps)] = page_payload

    v4 = page_verdicts[4096]
    v16 = page_verdicts[16384]
    if "FAIL" in (v4, v16):
        overall = "FAIL"
    elif v4 == "PASS" and v16 == "PASS":
        overall = "PASS"
    elif v4 == "PASS" and v16 == "MISSING":
        overall = "PASS_4K_ONLY_PENDING_16K"
    else:
        overall = "INCOMPLETE"

    return {
        "schema_version": 2 if selection["provenance_digest"] else 1,
        "generated_at_utc": utc_now_iso(),
        "provenance_digest": selection["provenance_digest"],
        "overall_verdict": overall,
        "signoff_allowed": overall == "PASS",
        "apk_verification": apk_verification,
        "payload_gate_ok": payload_gate_ok,
        "by_page_size": by_page_size,
        "wave_receipt": {
            "counts": counts,
            "historical_fail_attempts": total_historical_func_fails,
            "items": receipt_items,
        },
    }


def _run_cmd(cmd: list[str], *, check: bool = True, timeout: int = 120) -> subprocess.CompletedProcess[str]:
    return subprocess.run(cmd, shell=False, text=True, capture_output=True, encoding="utf-8", errors="replace", check=check, timeout=timeout)


def _resolve_device_serial(requested: str | None, *, adb_path: str = "adb") -> str:
    return qa_guard.resolve_unique_device(adb_path, requested, run_cmd=_run_cmd)


class _AdbClient:
    def __init__(self, serial: str, *, adb_path: str = "adb") -> None:
        self.serial = serial
        self.adb_path = adb_path

    def run(self, *args: str, check: bool = True, timeout: int = 120) -> subprocess.CompletedProcess[str]:
        return _run_cmd([self.adb_path, "-s", self.serial, *args], check=check, timeout=timeout)


def _find_tool(explicit: str | None, env_var: str, candidates: list[str]) -> str | None:
    return qa_guard.find_sdk_tool(explicit, env_var, candidates)


def _parse_w0105_instrumentation(text: str) -> dict[str, Any]:
    code: int | None = None
    stages: list[str] = []
    samples: list[dict[str, Any]] = []
    result: dict[str, str] = {}
    failed_lines: list[str] = []
    short_msgs: list[str] = []
    for raw in text.splitlines():
        line = raw.strip()
        if line.startswith("INSTRUMENTATION_STATUS:"):
            kv = line.split(":", 1)[1].strip()
            if "=" in kv:
                k, v = kv.split("=", 1)
                k = k.strip()
                v = v.strip()
                if k == "w0105_stage":
                    stages.append(v)
                elif k == "w0105_sample_json":
                    try:
                        obj = json.loads(v)
                        if isinstance(obj, dict):
                            samples.append(obj)
                    except json.JSONDecodeError:
                        pass
        elif line.startswith("INSTRUMENTATION_RESULT:"):
            kv = line.split(":", 1)[1].strip()
            if "=" in kv:
                k, v = kv.split("=", 1)
                k_clean = k.strip()
                v_clean = v.strip()
                result[k_clean] = v_clean
                if k_clean == "shortMsg":
                    short_msgs.append(v_clean)
        elif line.startswith("INSTRUMENTATION_CODE:"):
            try:
                code = int(line.split(":", 1)[1].strip())
            except ValueError:
                code = None
        elif line.startswith("INSTRUMENTATION_FAILED:"):
            failed_lines.append(sanitize_text(line.split(":", 1)[1].strip(), max_len=160) or "failed")
    return {
        "code": code,
        "stages": stages,
        "samples": samples,
        "result": result,
        "failed_lines": failed_lines,
        "short_msg": short_msgs[-1] if short_msgs else None,
    }


def _instrument_failure_detail(proc: subprocess.CompletedProcess[str], parsed: dict[str, Any]) -> str:
    err = parsed["result"].get("w0105_error") or parsed.get("short_msg")
    if not err and parsed.get("failed_lines"):
        err = parsed["failed_lines"][-1]
    if not err:
        err = f"instrument_rc={proc.returncode}_code={parsed.get('code')}"
    return sanitize_text(err, max_len=160) or "instrument_failed"


def _verify_fixtures(debian_tar: Path, fixtures_dir: Path) -> dict[str, Any]:
    if not debian_tar.is_file():
        raise SystemExit(f"Missing Debian tar: {debian_tar}")
    if sha256_file(debian_tar) != DEBIAN_ROOTFS_SHA256:
        raise SystemExit("Debian rootfs SHA-256 mismatch")
    lock_file = fixtures_dir / "w0104-lock.json"
    base_img = fixtures_dir / "base-image-arm64.tar"
    keyring = fixtures_dir / "apt-repo/qa-w0104-archive.gpg"
    inrelease = fixtures_dir / "apt-repo/dists/trixie/InRelease"
    for req in (lock_file, base_img, keyring, inrelease):
        if not req.is_file():
            raise SystemExit(f"Missing fixture file: {req}")
    lock = json.loads(lock_file.read_text(encoding="utf-8"))
    if sha256_file(base_img) != lock["base_image"]["tar_sha256"]:
        raise SystemExit("Base image tar SHA-256 mismatch")
    for pkg in lock["packages"]:
        deb = fixtures_dir / "apt-repo" / pkg["filename"]
        if not deb.is_file() or sha256_file(deb) != pkg["sha256"]:
            raise SystemExit(f"Corrupt or missing .deb: {pkg['filename']}")
    return lock


def _collect_device_facts(adb: _AdbClient, alias: str) -> dict[str, Any]:
    ps_raw = adb.run("shell", "getconf", "PAGESIZE", timeout=20).stdout
    page_size = validate_host_page_size(ps_raw)
    rel = adb.run("shell", "getprop", "ro.build.version.release", timeout=20).stdout.strip()
    sdk = adb.run("shell", "getprop", "ro.build.version.sdk", timeout=20).stdout.strip()
    abi = adb.run("shell", "getprop", "ro.product.cpu.abi", timeout=20).stdout.strip()
    kernel = adb.run("shell", "uname", "-r", timeout=20).stdout.strip()
    nproc = adb.run("shell", "nproc", timeout=20).stdout.strip()
    meminfo = adb.run("shell", "cat", "/proc/meminfo", timeout=20).stdout.splitlines()[:3]
    qemu_prop = adb.run("shell", "getprop", "ro.kernel.qemu", timeout=20).stdout.strip()
    boot_qemu_prop = adb.run("shell", "getprop", "ro.boot.qemu", timeout=20, check=False).stdout.strip()
    is_emulator = qemu_prop == "1" or boot_qemu_prop == "1"
    props: dict[str, str] = {}
    for key in bench._COMPAT_PROP_KEYS:
        props[key] = adb.run("shell", "getprop", key, timeout=15, check=False).stdout.strip()
    return {
        "device_alias": alias,
        "host_page_size": page_size,
        "android_release": rel,
        "android_sdk": int(sdk) if sdk.isdigit() else sdk,
        "abi": abi,
        "host_kernel_release": kernel,
        "host_cpus": int(nproc) if nproc.isdigit() else nproc,
        "mem_total_kb": meminfo[0] if meminfo else "",
        "is_emulator": is_emulator,
        "compat_props": props,
        "battery_temp_c": read_battery_temperature_c(adb),
    }


def _verify_ubuntu_tar(ubuntu_tar: Path) -> None:
    if not ubuntu_tar.is_file():
        raise SystemExit(f"Missing Ubuntu UML tar: {ubuntu_tar}")
    if ubuntu_tar.stat().st_size != UBUNTU_UML_ROOTFS_SIZE_BYTES:
        raise SystemExit(
            f"Ubuntu UML rootfs size mismatch: expected={UBUNTU_UML_ROOTFS_SIZE_BYTES} "
            f"actual={ubuntu_tar.stat().st_size}"
        )
    if sha256_file(ubuntu_tar) != UBUNTU_UML_ROOTFS_SHA256:
        raise SystemExit("Ubuntu UML rootfs SHA-256 mismatch")


def _verify_alpine_apk_fixtures(fixtures_dir: Path) -> dict[str, Any]:
    lock_file = fixtures_dir / "fixture-lock.json"
    if not lock_file.is_file():
        raise SystemExit(f"Missing Alpine apk fixture lock: {lock_file}")
    lock = json.loads(lock_file.read_text(encoding="utf-8"))
    files = lock.get("files")
    if not isinstance(files, dict) or not files:
        raise SystemExit(f"Invalid Alpine apk fixture lock: {lock_file}")
    for rel, meta in files.items():
        fp = fixtures_dir / rel
        if not fp.is_file():
            raise SystemExit(f"Missing Alpine apk fixture file: {rel}")
        if fp.stat().st_size != meta.get("size_bytes") or sha256_file(fp) != meta.get("sha256"):
            raise SystemExit(f"Corrupt Alpine apk fixture file: {rel}")
    return lock


def _stage_inputs_on_device(
    adb: _AdbClient,
    debian_tar: Path,
    fixtures_dir: Path,
    *,
    qa_package: str = QA_PACKAGE,
    ubuntu_tar: Path | None = None,
    alpine_apk_fixtures_dir: Path | None = None,
) -> None:
    remote_tmp = "/data/local/tmp/w0105-stage"
    adb.run("shell", f"rm -rf {remote_tmp} && mkdir -p {remote_tmp}", timeout=60)
    try:
        adb.run("push", str(debian_tar), f"{remote_tmp}/{DEBIAN_ROOTFS_TAR}", timeout=300)
        adb.run("push", str(fixtures_dir), f"{remote_tmp}/w0104-fixtures", timeout=300)
        ubuntu_copy_cmd = ""
        if ubuntu_tar is not None:
            adb.run("push", str(ubuntu_tar), f"{remote_tmp}/{UBUNTU_UML_ROOTFS_TAR}", timeout=300)
            ubuntu_copy_cmd = (
                f" && cp {remote_tmp}/{UBUNTU_UML_ROOTFS_TAR} files/distro-inputs/{UBUNTU_UML_ROOTFS_TAR}"
                f" && chmod 0644 files/distro-inputs/{UBUNTU_UML_ROOTFS_TAR}"
            )
        alpine_apk_copy_cmd = ""
        if alpine_apk_fixtures_dir is not None:
            adb.run("push", str(alpine_apk_fixtures_dir), f"{remote_tmp}/w0206-apk-fixtures", timeout=180)
            alpine_apk_copy_cmd = (
                f" && rm -rf files/w0206-apk-fixtures"
                f" && cp -r {remote_tmp}/w0206-apk-fixtures files/w0206-apk-fixtures"
                f" && chmod -R a+rX files/w0206-apk-fixtures"
            )
        adb.run(
            "shell",
            f"run-as {qa_package} sh -c '"
            f"mkdir -p files/distro-inputs && rm -rf files/w0104-fixtures && "
            f"cp {remote_tmp}/{DEBIAN_ROOTFS_TAR} files/distro-inputs/{DEBIAN_ROOTFS_TAR} && "
            f"cp -r {remote_tmp}/w0104-fixtures files/w0104-fixtures && "
            f"chmod -R a+rX files/w0104-fixtures && "
            f"chmod 0644 files/distro-inputs/{DEBIAN_ROOTFS_TAR}"
            f"{ubuntu_copy_cmd}"
            f"{alpine_apk_copy_cmd}"
            f"'",
            timeout=180,
        )
    finally:
        adb.run("shell", f"rm -rf {remote_tmp}", check=False, timeout=60)


def _run_instrument(
    adb: _AdbClient,
    action: str,
    *,
    extras: dict[str, str] | None = None,
    timeout: int = 1800,
    log_path: Path | None = None,
    instrumentation_component: str = INSTRUMENTATION,
) -> tuple[subprocess.CompletedProcess[str], dict[str, Any]]:
    cmd = ["am", "instrument", "-w", "-e", "action", action]
    if extras:
        for k, v in extras.items():
            cmd.extend(["-e", str(k), str(v)])
    cmd.append(instrumentation_component)
    proc = adb.run("shell", *cmd, check=False, timeout=timeout)
    raw = proc.stdout + ("\n" + proc.stderr if proc.stderr else "")
    if log_path is not None:
        log_path.parent.mkdir(parents=True, exist_ok=True)
        with open(log_path, "a", encoding="utf-8", newline="\n") as fh:
            fh.write(f"\n=== ACTION={action} EXTRAS={extras or {}} RC={proc.returncode} ===\n")
            fh.write(raw + "\n")
    return proc, _parse_w0105_instrumentation(raw)


def _check_residual_processes(
    adb: _AdbClient,
    *,
    cleanup: bool = True,
    qa_package: str = QA_PACKAGE,
) -> list[dict[str, Any]]:
    ps_out = adb.run("shell", "ps", "-A", "-o", "PID,NAME,ARGS", check=False, timeout=20).stdout
    found = find_residual_uml_processes(ps_out)
    if found and cleanup:
        adb.run("shell", "am", "force-stop", qa_package, check=False, timeout=20)
    return found


def _verify_apksigner(apksigner_path: str | None, apk_path: Path) -> dict[str, Any] | None:
    if not apksigner_path:
        return None
    sig_proc = _run_cmd([apksigner_path, "verify", "--verbose", "--print-certs", str(apk_path)], check=False)
    return {
        "passed": sig_proc.returncode == 0,
        "lines": [
            line.strip()
            for line in sig_proc.stdout.splitlines()
            if "SHA-256 digest" in line or "Verified using" in line
        ],
    }


def _build_functional_row(
    *,
    run_id: str,
    check_name: str,
    host_page_size: int,
    device_alias: str,
    status: str,
    detail: str | None,
    residual_count: int,
    extras: dict[str, Any] | None = None,
) -> dict[str, Any]:
    row: dict[str, Any] = {
        "record_type": "functional_check",
        "run_id": run_id,
        "sample_id": f"p{host_page_size}-func-{check_name}",
        "check_name": check_name,
        "host_page_size": host_page_size,
        "device_alias": device_alias,
        "status": status,
        "attempts": 1,
        "failure_reason": sanitize_text(detail, max_len=160) if status != "PASS" else None,
        "detail": sanitize_text(detail, max_len=160),
        "residual_process_count": residual_count,
        "timestamp_utc": utc_now_iso(),
    }
    if extras:
        row["metrics"] = extras
    return row


def _build_perf_row_from_sample(
    *,
    sample: dict[str, Any],
    run_id: str,
    record_type: str,
    suite: str,
    bucket: str,
    sample_id: str,
    host_page_size: int,
    device_alias: str,
    temp_before: float | None,
    temp_after: float | None,
    host_duration_ms: int,
    residual_count: int,
) -> dict[str, Any]:
    st = str(sample.get("status") or sample.get("result") or "FAIL").upper()
    if st not in ("PASS", "FAIL", "TIMEOUT"):
        st = "FAIL"
    return {
        "record_type": record_type,
        "run_id": run_id,
        "sample_id": sample_id,
        "timestamp_utc": utc_now_iso(),
        "host_page_size": host_page_size,
        "device_alias": device_alias,
        "suite": suite,
        "bucket": bucket,
        "pair_index": sample.get("pair_index"),
        "iteration": sample.get("iteration"),
        "variant": sample.get("variant"),
        "engine": sample.get("engine"),
        "profile": sample.get("profile"),
        "distro": sample.get("distro"),
        "distro_version": sample.get("distro_version"),
        "vcpu": sample.get("vcpu"),
        "ram_mb": sample.get("ram_mb"),
        "network_mode": sample.get("network_mode"),
        "status": st,
        "failure_reason": sanitize_text(sample.get("error") or sample.get("detail"), max_len=160) if st != "PASS" else None,
        "timeout_explained": bool(sample.get("timeout_explained", False)),
        "t0_to_bridge_ready_ms": sample.get("t0_to_bridge_ready_ms"),
        "t0_to_systemd_ready_ms": sample.get("t0_to_systemd_ready_ms"),
        "t0_to_shell_ready_ms": sample.get("t0_to_shell_ready_ms"),
        "t0_to_first_cmd_echo_ms": sample.get("t0_to_first_cmd_echo_ms"),
        "t0_to_docker_daemon_ready_ms": sample.get("t0_to_docker_daemon_ready_ms"),
        "t0_to_container_http_ready_ms": sample.get("t0_to_container_http_ready_ms"),
        "reattach_ms": sample.get("reattach_ms"),
        "roundtrip_ms": sample.get("roundtrip_ms"),
        "credentials_only_reason": sample.get("credentials_only_reason"),
        "stop_result": sample.get("stop_result"),
        # W02.03 optional probe passthrough (None when the probe/ledger path predates them).
        "requested_vcpus": sample.get("requested_vcpus"),
        "resolved_vcpus": sample.get("resolved_vcpus"),
        "guest_online_cpu_count": sample.get("guest_online_cpu_count"),
        "guest_online_cpu_list": sample.get("guest_online_cpu_list"),
        "guest_affinity_cpu_list": sample.get("guest_affinity_cpu_list"),
        "cpu_limit_source": sample.get("cpu_limit_source"),
        "cpu_possible_list": sample.get("cpu_possible_list"),
        "interception_mode": sample.get("interception_mode"),
        "clock_source": sample.get("clock_source"),
        "mem_total_mb": sample.get("mem_total_mb"),
        "mem_available_mb": sample.get("mem_available_mb"),
        "net_state_observed": sample.get("net_state_observed"),
        "residual_process_count": residual_count,
        "temp_c_before": temp_before,
        "temp_c_after": temp_after,
        "host_duration_ms": host_duration_ms,
        "detail": sanitize_text(sample.get("detail"), max_len=160),
    }


def _passed_debian_iters(
    records: list[dict[str, Any]],
    suite: str,
    bucket: str,
    host_page_size: int,
    *,
    require_provenance: bool = False,
) -> set[int]:
    selection = prov.validate_and_select_ledger(records, require_provenance=require_provenance)
    done: set[int] = set()
    for skey, r in selection["passed_by_key"].items():
        if (
            skey[0] == "perf_sample"
            and skey[1] == suite
            and skey[2] == bucket
            and r.get("host_page_size") == host_page_size
            and isinstance(r.get("iteration"), int)
        ):
            done.add(r["iteration"])
    return done


def _passed_paired_indices(
    records: list[dict[str, Any]],
    bucket: str,
    host_page_size: int,
    *,
    require_provenance: bool = False,
) -> set[int]:
    selection = prov.validate_and_select_ledger(records, require_provenance=require_provenance)
    by_var: dict[str, set[int]] = {"fast": set(), "full": set()}
    for skey, r in selection["passed_by_key"].items():
        if (
            skey[0] == "paired_sample"
            and skey[1] == "alpine_paired_fast_vs_full"
            and skey[2] == bucket
            and r.get("host_page_size") == host_page_size
            and r.get("variant") in by_var
            and isinstance(r.get("pair_index"), int)
        ):
            by_var[r["variant"]].add(r["pair_index"])
    return by_var["fast"] & by_var["full"]


def _default_payload_gate_runner(repo_root: Path, app_apk: Path) -> tuple[bool, dict[str, Any], dict[str, Any]]:
    payload_tool = repo_root / "tools/release/check_uml_payload.py"
    pin_source = repo_root / "app/src/main/java/io/github/nyzeep/orchestella/UmlKernelAssets.java"
    import tempfile
    with tempfile.TemporaryDirectory() as tmp:
        qa_path = Path(tmp) / "gate-uml-qa-full-profile.json"
        fullpkg_path = Path(tmp) / "gate-uml-fullpkg.json"
        qa_proc = _run_cmd(
            [sys.executable, str(payload_tool), "--apk", str(app_apk), "--qa-full-profile", "--pin-source", str(pin_source), "--json", str(qa_path)],
            check=False,
        )
        fullpkg_proc = _run_cmd(
            [sys.executable, str(payload_tool), "--apk", str(app_apk), "--fullpkg", "--require-full-profile", "--pin-source", str(pin_source), "--json", str(fullpkg_path)],
            check=False,
        )
        qa_gate = json.loads(qa_path.read_text(encoding="utf-8")) if qa_path.is_file() else {"status": "error"}
        fullpkg_gate = json.loads(fullpkg_path.read_text(encoding="utf-8")) if fullpkg_path.is_file() else {"status": "error"}
    for gate_obj in (qa_gate, fullpkg_gate):
        if isinstance(gate_obj, dict) and "apk" in gate_obj:
            gate_obj["apk"] = app_apk.name
    payload_ok = qa_proc.returncode == 0 and fullpkg_proc.returncode == 0
    return payload_ok, qa_gate, fullpkg_gate


def _verify_candidate_host_gates(
    app_apk: Path,
    test_apk: Path,
    debian_tar: Path,
    fixtures_dir: Path,
    fixtures_lock: dict[str, Any],
    repo_root: Path,
    target: qa_guard.QaTargetSpec,
    readelf_path: str | None,
    zipalign_path: str | None,
    apkanalyzer_path: str | None,
    aapt2_path: str | None,
    apksigner_path: str | None,
    *,
    apk_inspector: Any = None,
    payload_gate_runner: Any = None,
    apk_16kb_verifier: Any = None,
    ubuntu_tar: Path | None = None,
    alpine_apk_fixtures_dir: Path | None = None,
    alpine_apk_fixtures_lock: dict[str, Any] | None = None,
) -> dict[str, Any]:
    app_info = apk_inspector(app_apk) if apk_inspector is not None else None
    test_info = apk_inspector(test_apk) if apk_inspector is not None else None
    apk_proof = qa_guard.verify_qa_apk_pair(
        app_apk,
        test_apk,
        target,
        app_info=app_info,
        test_info=test_info,
        apkanalyzer_path=apkanalyzer_path,
        aapt2_path=aapt2_path,
        apksigner_path=apksigner_path,
        run_cmd=_run_cmd,
    )

    verifier = apk_16kb_verifier or verify_apk_16kb
    apk_16kb = verifier(
        app_apk,
        readelf_path=readelf_path,
        zipalign_path=zipalign_path,
        require_external_tools=bool(readelf_path and zipalign_path),
    )

    gate_runner = payload_gate_runner or _default_payload_gate_runner
    payload_ok, qa_gate, fullpkg_gate = gate_runner(repo_root, app_apk)
    for gate_obj in (qa_gate, fullpkg_gate):
        if isinstance(gate_obj, dict) and "apk" in gate_obj:
            gate_obj["apk"] = app_apk.name

    builtin_payloads = prov.extract_apk_builtin_payload_digests(app_apk)
    inputs_provenance = prov.build_inputs_provenance(
        debian_tar,
        fixtures_dir,
        fixtures_lock,
        ubuntu_tar=ubuntu_tar,
        alpine_apk_fixtures_dir=alpine_apk_fixtures_dir,
        alpine_apk_fixtures_lock=alpine_apk_fixtures_lock,
    )

    git_sha = _run_cmd(["git", "-C", str(repo_root), "rev-parse", "HEAD"], check=False).stdout.strip() or "unknown"
    git_dirty = bool(_run_cmd(["git", "-C", str(repo_root), "status", "--porcelain", "--untracked-files=no"], check=False).stdout.strip())

    return {
        "studio_commit": git_sha,
        "studio_dirty": git_dirty,
        "target": target,
        "apk_proof": apk_proof,
        "apk_16kb": apk_16kb,
        "payload_gates": {
            "passed": payload_ok,
            "qa_full_profile": qa_gate,
            "fullpkg": fullpkg_gate,
        },
        "builtin_payloads": builtin_payloads,
        "inputs_provenance": inputs_provenance,
    }


def _write_gate_summary(
    evidence_dir: Path,
    ledger_path: Path,
    *,
    apk_verification: dict[str, Any] | None,
    payload_gate_ok: bool | None,
    compat_blocked: set[int],
    min_debian_cold_warm: int,
    min_alpine_pairs: int,
    run_id: str,
    mode: str,
    device_facts: dict[str, Any],
    require_provenance: bool = True,
) -> dict[str, Any]:
    # Anchor aggregation to the candidate-manifest provenance digest for both fresh
    # and resumed runs; a missing/unreadable manifest degrades to "missing" without
    # crashing (the anchor then falls back to the first v2 ledger row).
    expected_digest: str | None = None
    manifest_anchor = "missing"
    try:
        manifest_obj = json.loads((evidence_dir / "candidate-manifest.json").read_text(encoding="utf-8"))
    except (OSError, ValueError):
        manifest_obj = None
    if isinstance(manifest_obj, dict):
        manifest_digest = manifest_obj.get("provenance_digest")
        if isinstance(manifest_digest, str) and manifest_digest:
            expected_digest = manifest_digest
            manifest_anchor = "anchored"
    required_checks = REQUIRED_FUNCTIONAL_CHECKS
    if mode == W0204_CONTROL_PLANE_MODE:
        # The control-plane mode carries no perf buckets; its acceptance is the
        # real-click action chain itself.
        required_checks = W0204_REQUIRED_FUNCTIONAL_CHECKS
        min_debian_cold_warm = 0
        min_alpine_pairs = 0
    elif mode == W0205_UBUNTU_LTS_MODE:
        required_checks = W0205_REQUIRED_FUNCTIONAL_CHECKS
        min_debian_cold_warm = 0
        min_alpine_pairs = 0
    elif mode == W0206_ALPINE_MODE:
        required_checks = W0206_REQUIRED_FUNCTIONAL_CHECKS
        min_debian_cold_warm = 0
    summary = evaluate_w0105_gate(
        load_ledger(ledger_path),
        apk_verification=apk_verification,
        payload_gate_ok=payload_gate_ok,
        compat_blocked_page_sizes=compat_blocked,
        min_debian_cold_warm=min_debian_cold_warm,
        min_alpine_pairs=min_alpine_pairs,
        require_provenance=require_provenance,
        expected_provenance_digest=expected_digest,
        required_checks=required_checks,
    )
    summary["manifest_anchor"] = manifest_anchor
    summary["run_id"] = run_id
    summary["mode"] = mode
    summary["device_facts"] = device_facts
    prov.atomic_write_json(evidence_dir / "summary.json", summary)
    return summary


def _build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description=(
            "Host orchestrator for isolated QA validation (Wave 01.05 / Wave 02+). "
            "Default installation is incremental (no uninstall); --clean-install limits cleanup "
            "strictly to the verified QA app package and its .test instrumentation package."
        )
    )
    parser.add_argument("--adb", default=None, help="Path to adb executable")
    parser.add_argument("--serial", default=None, help="Explicit ADB device serial")
    parser.add_argument("--device-alias", default="device-4k", help="Stable sanitized device alias (e.g. device-4k)")
    parser.add_argument("--qa-purpose", default=None, help="Gradle QA buildPurpose ([a-z0-9]{1,32}, default: w0105)")
    parser.add_argument("--package", default=None, help="Explicit isolated QA package (io.github.nyzeep.orchestella.qa.<purpose>)")
    parser.add_argument("--app-apk", type=Path, default=None, help="Path to QA app APK")
    parser.add_argument("--test-apk", type=Path, default=None, help="Path to QA androidTest APK")
    parser.add_argument("--debian-tar", type=Path, default=None, help="Path to debian-13-rootfs.tar.xz")
    parser.add_argument("--ubuntu-tar", type=Path, default=None, help="Path to ubuntu-24.04.5-uml-arm64-rootfs.tar.gz")
    parser.add_argument("--fixtures-dir", type=Path, default=None, help="Path to w0104-fixtures directory")
    parser.add_argument("--alpine-apk-fixtures-dir", type=Path, default=None, help="Path to w0206-apk-fixtures directory")
    parser.add_argument("--evidence-dir", type=Path, required=True, help="External evidence directory")
    parser.add_argument(
        "--mode",
        default="all",
        choices=(
            "smoke",
            "full_chain",
            "fault_and_compat",
            "debian_bench",
            "alpine_paired",
            "qemu_ref",
            W0204_CONTROL_PLANE_MODE,
            W0205_UBUNTU_LTS_MODE,
            W0206_ALPINE_MODE,
            "all",
        ),
    )
    parser.add_argument("--resume", action="store_true", help="Resume an existing v2 evidence dir after strict provenance diff")
    parser.add_argument("--skip-install", action="store_true", help="Skip install/staging and verify on-device APKs, instrumentation, and inputs")
    parser.add_argument(
        "--clean-install",
        action="store_true",
        help="Uninstall ONLY the verified target QA app and .test packages before installing",
    )
    parser.add_argument("--dry-run", action="store_true", help="Run host preflight and read-only device/resume inspection with zero ADB writes")
    parser.add_argument("--audit-only", action="store_true", help="Read-only audit of --evidence-dir without ADB or APKs")
    parser.add_argument("--max-temp-c", type=float, default=DEFAULT_MAX_TEMP_C)
    parser.add_argument("--debian-cold-samples", type=int, default=DEFAULT_DEBIAN_SAMPLES)
    parser.add_argument("--debian-warm-samples", type=int, default=DEFAULT_DEBIAN_SAMPLES)
    parser.add_argument("--debian-reconnect-samples", type=int, default=DEFAULT_RECONNECT_SAMPLES)
    parser.add_argument("--alpine-pairs", type=int, default=DEFAULT_ALPINE_PAIRS)
    parser.add_argument("--qemu-ref-samples", type=int, default=DEFAULT_QEMU_REF_SAMPLES)
    parser.add_argument("--readelf", default=None)
    parser.add_argument("--zipalign", default=None)
    parser.add_argument("--apksigner", default=None)
    parser.add_argument("--apkanalyzer", default=None)
    parser.add_argument("--aapt2", default=None)
    return parser


def _emit_error(code: str, detail: str, *, diffs: list[dict[str, Any]] | None = None) -> int:
    payload: dict[str, Any] = {"error_code": code, "detail": detail}
    if diffs:
        payload["diffs"] = diffs
    print(json.dumps(payload, ensure_ascii=True), file=sys.stderr)
    return 2


def run_cli(
    argv: list[str] | None = None,
    *,
    adb_factory: Any = None,
    device_resolver: Any = None,
    apk_inspector: Any = None,
    payload_gate_runner: Any = None,
    apk_16kb_verifier: Any = None,
) -> int:
    parser = _build_arg_parser()
    args = parser.parse_args(argv)

    if args.audit_only:
        audit = prov.audit_evidence_dir_readonly(args.evidence_dir)
        print(json.dumps(audit, ensure_ascii=True))
        return 0 if audit["exists"] and not audit["errors"] else 1

    missing_required = [
        flag
        for flag, val in (
            ("--app-apk", args.app_apk),
            ("--test-apk", args.test_apk),
            ("--debian-tar", args.debian_tar),
            ("--fixtures-dir", args.fixtures_dir),
        )
        if val is None
    ]
    if missing_required:
        parser.error(f"the following arguments are required: {', '.join(missing_required)}")

    try:
        alias = validate_device_alias(args.device_alias)
        target = qa_guard.resolve_qa_target(
            purpose=args.qa_purpose,
            package=args.package,
            default_purpose=DEFAULT_QA_PURPOSE,
            instrumentation_class=INSTRUMENTATION_CLASS,
        )
    except (ValueError, qa_guard.QaGuardError) as exc:
        code = exc.code if isinstance(exc, qa_guard.QaGuardError) else "INVALID_ARGUMENT"
        detail = exc.detail if isinstance(exc, qa_guard.QaGuardError) else str(exc)
        return _emit_error(code, detail)

    for p in (args.app_apk, args.test_apk):
        if not p.is_file():
            return _emit_error("APK_MISSING", f"Missing APK: {p.name}")
    fixtures_lock = _verify_fixtures(args.debian_tar, args.fixtures_dir)
    if args.mode == W0205_UBUNTU_LTS_MODE:
        if args.ubuntu_tar is None:
            parser.error(f"--ubuntu-tar is required when --mode={W0205_UBUNTU_LTS_MODE}")
        _verify_ubuntu_tar(args.ubuntu_tar)
    elif args.ubuntu_tar is not None:
        _verify_ubuntu_tar(args.ubuntu_tar)
    alpine_apk_lock: dict[str, Any] | None = None
    if args.mode == W0206_ALPINE_MODE:
        if args.alpine_apk_fixtures_dir is None:
            parser.error(f"--alpine-apk-fixtures-dir is required when --mode={W0206_ALPINE_MODE}")
        alpine_apk_lock = _verify_alpine_apk_fixtures(args.alpine_apk_fixtures_dir)
    elif args.alpine_apk_fixtures_dir is not None:
        alpine_apk_lock = _verify_alpine_apk_fixtures(args.alpine_apk_fixtures_dir)
    repo_root = Path(__file__).resolve().parents[2]

    readelf_path = _find_tool(args.readelf, "READELF", ["llvm-readelf", "aarch64-linux-android-readelf", "readelf"])
    zipalign_path = _find_tool(args.zipalign, "ZIPALIGN", ["zipalign"])
    apksigner_path = _find_tool(args.apksigner, "APKSIGNER", ["apksigner"])
    apkanalyzer_path = _find_tool(args.apkanalyzer, "APKANALYZER", ["apkanalyzer"])
    aapt2_path = _find_tool(args.aapt2, "AAPT2", ["aapt2"])

    try:
        host_gates = _verify_candidate_host_gates(
            args.app_apk,
            args.test_apk,
            args.debian_tar,
            args.fixtures_dir,
            fixtures_lock,
            repo_root,
            target,
            readelf_path,
            zipalign_path,
            apkanalyzer_path,
            aapt2_path,
            apksigner_path,
            apk_inspector=apk_inspector,
            payload_gate_runner=payload_gate_runner,
            apk_16kb_verifier=apk_16kb_verifier,
            ubuntu_tar=args.ubuntu_tar,
            alpine_apk_fixtures_dir=args.alpine_apk_fixtures_dir,
            alpine_apk_fixtures_lock=alpine_apk_lock,
        )
    except qa_guard.QaGuardError as exc:
        return _emit_error(exc.code, exc.detail)

    apk_16kb = host_gates["apk_16kb"]
    payload_ok = host_gates["payload_gates"]["passed"]
    adb_bin = _find_tool(args.adb, "ADB", ["adb"]) or "adb"

    try:
        serial = (
            device_resolver(adb_bin, args.serial)
            if device_resolver is not None
            else _resolve_device_serial(args.serial, adb_path=adb_bin)
        )
    except qa_guard.QaGuardError as exc:
        return _emit_error(exc.code, exc.detail)

    adb = adb_factory(serial) if adb_factory is not None else _AdbClient(serial, adb_path=adb_bin)
    device_facts = _collect_device_facts(adb, alias)
    ps = device_facts["host_page_size"]
    if device_facts["is_emulator"]:
        return _emit_error("EMULATOR_REJECTED", "Physical device required; emulator rejected fail-closed")

    helper_paths = [
        Path(__file__).with_name("qa_package_guard.py"),
        Path(__file__).with_name("evidence_provenance.py"),
        Path(__file__).with_name("run_w305_perf_bench.py"),
    ]
    provenance_bundle = prov.build_provenance(
        studio_commit=host_gates["studio_commit"],
        studio_dirty=host_gates["studio_dirty"],
        runner_path=Path(__file__),
        helper_paths=helper_paths,
        apk_proof=host_gates["apk_proof"],
        builtin_payloads=host_gates["builtin_payloads"],
        inputs_provenance=host_gates["inputs_provenance"],
        device_facts=device_facts,
    )

    if args.dry_run:
        try:
            session = prov.prepare_evidence_session(
                args.evidence_dir,
                resume=args.resume,
                expected_provenance_bundle=provenance_bundle,
            )
            skip_check = (
                qa_guard.verify_installed_qa_candidate(
                    adb,
                    target=target,
                    apk_proof=host_gates["apk_proof"],
                    device_alias=alias,
                    expected_staged_files=host_gates["inputs_provenance"]["expected_staged_files"],
                )
                if args.skip_install
                else None
            )
        except (prov.EvidenceProvenanceError, qa_guard.QaGuardError) as exc:
            diffs = exc.diffs if isinstance(exc, prov.EvidenceProvenanceError) else None
            return _emit_error(exc.code, exc.detail, diffs=diffs)

        all_installed = qa_guard.list_installed_orchestella_packages_readonly(adb)
        exact_targets = {target.app_package, target.test_package}
        preserved_other = [p for p in all_installed if p not in exact_targets]
        print(
            json.dumps(
                {
                    "dry_run": True,
                    "adb_mutations": 0,
                    "device_alias": alias,
                    "host_page_size": ps,
                    "qa_target": provenance_bundle["provenance"]["qa_target"],
                    "install_mode": (
                        "skip_install"
                        if args.skip_install
                        else ("clean_qa_only" if args.clean_install else "incremental")
                    ),
                    "exact_cleanup_targets": [target.test_package, target.app_package] if args.clean_install and not args.skip_install else [],
                    "preserved_other_packages": preserved_other,
                    "skip_install_verification": skip_check,
                    "resume": session["is_resume"],
                    "next_run_id": session["next_run_id"],
                    "provenance_digest": provenance_bundle["provenance_digest"],
                    "candidate_digest": provenance_bundle["candidate_digest"],
                },
                ensure_ascii=True,
            )
        )
        return 0

    args.evidence_dir.mkdir(parents=True, exist_ok=True)
    try:
        with prov.EvidenceDirLock(args.evidence_dir):
            session = prov.prepare_evidence_session(
                args.evidence_dir,
                resume=args.resume,
                expected_provenance_bundle=provenance_bundle,
            )
            all_ledger_rows: list[dict[str, Any]] = list(session["existing_records"])
            passed_sids: set[str] = set(session["selection"]["passed_sample_ids"])
            run_id = session["next_run_id"]
            ledger_path = args.evidence_dir / "ledger.jsonl"
            raw_log = args.evidence_dir / f"instrument-{args.mode}.log.txt"

            if args.skip_install:
                install_report = qa_guard.verify_installed_qa_candidate(
                    adb,
                    target=target,
                    apk_proof=host_gates["apk_proof"],
                    device_alias=alias,
                    expected_staged_files=host_gates["inputs_provenance"]["expected_staged_files"],
                )
            else:
                install_report = qa_guard.install_qa_candidate(
                    adb,
                    app_apk=args.app_apk,
                    test_apk=args.test_apk,
                    target=target,
                    apk_proof=host_gates["apk_proof"],
                    device_alias=alias,
                    clean_install=args.clean_install,
                )
                _stage_inputs_on_device(
                    adb,
                    args.debian_tar,
                    args.fixtures_dir,
                    qa_package=target.app_package,
                    ubuntu_tar=args.ubuntu_tar,
                    alpine_apk_fixtures_dir=args.alpine_apk_fixtures_dir,
                )

            pkg_dumpsys = adb.run("shell", "dumpsys", "package", target.app_package, timeout=30, check=False).stdout
            pkg_meta = parse_dumpsys_package_meta(pkg_dumpsys, device_facts["compat_props"])
            compat_blocked = {ps} if pkg_meta["compat_16kb_indicators"] else set()
            device_facts["installed_pkg_meta"] = pkg_meta
            prov.atomic_write_json(args.evidence_dir / "device-facts.json", device_facts)

            if not session["is_resume"]:
                prov.atomic_write_json(
                    args.evidence_dir / "gate-uml-qa-full-profile.json",
                    host_gates["payload_gates"]["qa_full_profile"],
                )
                prov.atomic_write_json(
                    args.evidence_dir / "gate-uml-fullpkg.json",
                    host_gates["payload_gates"]["fullpkg"],
                )
                manifest_payload = {
                    "schema_version": prov.PROVENANCE_SCHEMA_VERSION,
                    "generated_at_utc": utc_now_iso(),
                    "studio_commit": host_gates["studio_commit"],
                    "qa_package": target.app_package,
                    "qa_purpose": target.purpose,
                    "instrumentation_component": target.instrumentation_component,
                    "candidate_digest": provenance_bundle["candidate_digest"],
                    "provenance_digest": provenance_bundle["provenance_digest"],
                    "provenance": provenance_bundle["provenance"],
                    "app_apk": {
                        **host_gates["apk_proof"]["app_apk"],
                        "verify_apk_16kb": apk_16kb,
                    },
                    "test_apk": host_gates["apk_proof"]["test_apk"],
                    "debian_rootfs": host_gates["inputs_provenance"]["debian_rootfs"],
                    "w0104_fixtures": host_gates["inputs_provenance"]["w0104_fixtures"],
                    "payload_gates": host_gates["payload_gates"],
                    "install_report": install_report,
                }
                prov.atomic_write_json(
                    args.evidence_dir / "candidate-manifest.json",
                    manifest_payload,
                    allow_overwrite=False,
                )

            prov.append_jsonl_atomic(
                args.evidence_dir / "run-actions.jsonl",
                [
                    {
                        "timestamp_utc": utc_now_iso(),
                        "run_id": run_id,
                        "action": "resume" if session["is_resume"] else "fresh",
                        "mode": args.mode,
                        "install_mode": (
                            "skip_install"
                            if args.skip_install
                            else ("clean_qa_only" if args.clean_install else "incremental")
                        ),
                        "device_alias": alias,
                        "host_page_size": ps,
                        "qa_package": target.app_package,
                        "qa_purpose": target.purpose,
                        "provenance_digest": provenance_bundle["provenance_digest"],
                        "manifest_preserved": bool(session["is_resume"]),
                        "install_report": install_report,
                    }
                ],
            )

            def _record_rows(rows: list[dict[str, Any]]) -> None:
                stamped: list[dict[str, Any]] = []
                for row in rows:
                    r = dict(row)
                    r.update(provenance_bundle["row_attribution"])
                    r.update(prov.build_attempt_metadata(all_ledger_rows, r["sample_id"], run_id))
                    all_ledger_rows.append(r)
                    if r.get("status") == "PASS":
                        passed_sids.add(r["sample_id"])
                    stamped.append(r)
                append_ledger_records(ledger_path, stamped)

            def exec_functional(
                check_name: str,
                action_name: str,
                timeout: int = 1800,
                residual_allowance: int = 0,
                cleanup_residuals: bool = True,
            ) -> dict[str, Any]:
                sid = f"p{ps}-func-{check_name}"
                if args.resume and sid in passed_sids:
                    for existing_row in reversed(all_ledger_rows):
                        if existing_row.get("sample_id") == sid and existing_row.get("status") == "PASS":
                            return existing_row
                wait_for_thermal_cooldown(adb, args.max_temp_c)
                t0 = time.monotonic()
                proc, parsed = _run_instrument(
                    adb,
                    action_name,
                    timeout=timeout,
                    log_path=raw_log,
                    instrumentation_component=target.instrumentation_component,
                )
                dur = int((time.monotonic() - t0) * 1000)
                res_procs = _check_residual_processes(
                    adb,
                    qa_package=target.app_package,
                    cleanup=cleanup_residuals,
                )
                passed = (
                    proc.returncode == 0
                    and parsed["result"].get("w0105_status") == "PASS"
                    and len(res_procs) <= residual_allowance
                )
                detail = parsed["result"].get("w0105_summary") if passed else _instrument_failure_detail(proc, parsed)
                if not detail:
                    detail = "ok" if passed else "instrument_failed"
                row = _build_functional_row(
                    run_id=run_id,
                    check_name=check_name,
                    host_page_size=ps,
                    device_alias=alias,
                    status="PASS" if passed else "FAIL",
                    detail=detail,
                    # Record only residuals beyond the action's allowance: a live
                    # UML guest is expected across W02·04 control-plane actions.
                    residual_count=max(0, len(res_procs) - residual_allowance),
                    extras={
                        "host_duration_ms": dur,
                        "raw_residual_process_count": len(res_procs),
                        "residual_allowance": residual_allowance,
                        "result_fields": {k: sanitize_text(v, max_len=240) for k, v in parsed["result"].items()},
                    },
                )
                _record_rows([row])
                return row

            def _record_device_mutation(action: str) -> None:
                prov.append_jsonl_atomic(
                    args.evidence_dir / "run-actions.jsonl",
                    [{
                        "kind": "device_mutation",
                        "action": action,
                        "at_utc": utc_now_iso(),
                        "run_id": run_id,
                        "mode": args.mode,
                    }],
                )

            def _read_global_setting(key: str) -> str:
                res = adb.run("shell", "settings", "get", "global", key, check=False, timeout=15)
                return (res.stdout or "").strip()

            def _wake_and_unlock() -> None:
                adb.run("shell", "input", "keyevent", "KEYCODE_WAKEUP", check=False, timeout=15)
                adb.run("shell", "wm", "dismiss-keyguard", check=False, timeout=15)

            def _wait_device_online(timeout_s: float = 30.0) -> None:
                deadline = time.monotonic() + timeout_s
                while time.monotonic() < deadline:
                    res = adb.run(
                        "shell", "ping", "-c", "1", "-W", "3", "223.5.5.5",
                        check=False, timeout=10,
                    )
                    if res.returncode == 0:
                        return
                    time.sleep(1.5)

            def _pull_qa_evidence(remote_subdir: str, local_subdir: str) -> None:
                dest_root = args.evidence_dir / local_subdir
                prefix = f"files/{remote_subdir}/"
                listing = adb.run(
                    "shell", "run-as", target.app_package,
                    "find", f"files/{remote_subdir}", "-type", "f",
                    check=False, timeout=20,
                )
                if listing.returncode != 0:
                    return
                for raw_line in (listing.stdout or "").splitlines():
                    rel = raw_line.strip()
                    if not rel.startswith(prefix):
                        continue
                    sub = rel[len(prefix):]
                    if ".." in Path(sub).parts:
                        continue
                    out_file = dest_root / sub
                    out_file.parent.mkdir(parents=True, exist_ok=True)
                    proc = subprocess.run(
                        [
                            adb.adb_path, "-s", adb.serial,
                            "exec-out", "run-as", target.app_package, "cat", rel,
                        ],
                        capture_output=True,
                        check=False,
                        timeout=30,
                    )
                    if proc.returncode == 0 and proc.stdout:
                        out_file.write_bytes(proc.stdout)

            if args.mode == "smoke":
                exec_functional("preflight", "preflight", timeout=180)
                exec_functional("normal_entry_check", "normal_entry_check", timeout=180)
            elif args.mode == W0204_CONTROL_PLANE_MODE:
                orig_wifi_on = _read_global_setting("wifi_on")
                orig_stay_on = _read_global_setting("stay_on_while_plugged_in")
                try:
                    adb.run(
                        "shell", "settings", "put", "global", "stay_on_while_plugged_in", "3",
                        check=False, timeout=15,
                    )
                    _wake_and_unlock()
                    if orig_wifi_on == "0":
                        _record_device_mutation("wifi_enable")
                        adb.run("shell", "svc", "wifi", "enable", check=True, timeout=30)
                        _wait_device_online(30.0)

                    exec_functional(
                        "preflight", "preflight", timeout=180,
                        residual_allowance=0, cleanup_residuals=True,
                    )
                    _wake_and_unlock()
                    exec_functional(
                        "w0204_wizard_create", "w0204_wizard_create", timeout=1800,
                        residual_allowance=0, cleanup_residuals=True,
                    )
                    _wake_and_unlock()
                    exec_functional(
                        "w0204_feature_online", "w0204_feature_online", timeout=1800,
                        residual_allowance=0, cleanup_residuals=True,
                    )
                    _record_device_mutation("wifi_disable")
                    adb.run("shell", "svc", "wifi", "disable", check=True, timeout=30)
                    time.sleep(5.0)
                    _wake_and_unlock()
                    exec_functional(
                        "w0204_offline_leg", "w0204_offline_leg", timeout=1500,
                        residual_allowance=0, cleanup_residuals=True,
                    )
                    _record_device_mutation("wifi_enable")
                    adb.run("shell", "svc", "wifi", "enable", check=True, timeout=30)
                    _wait_device_online(30.0)
                    _wake_and_unlock()
                    exec_functional(
                        "w0204_recovery_cycle", "w0204_recovery_cycle", timeout=1800,
                        residual_allowance=0, cleanup_residuals=True,
                    )
                    _stage_inputs_on_device(adb, args.debian_tar, args.fixtures_dir, qa_package=target.app_package)
                    _record_device_mutation("wifi_disable")
                    adb.run("shell", "svc", "wifi", "disable", check=True, timeout=30)
                    time.sleep(5.0)
                    exec_functional(
                        "debian_full_chain", "debian_full_chain", timeout=2400,
                        residual_allowance=0, cleanup_residuals=True,
                    )
                finally:
                    try:
                        _pull_qa_evidence("w0204-evidence", "device-w0204-evidence")
                    except Exception as pull_exc:
                        print(
                            f"WARN: failed to pull w0204-evidence: {pull_exc}",
                            file=sys.stderr,
                        )
                    if orig_wifi_on == "0":
                        _record_device_mutation("wifi_restore_disable")
                        adb.run("shell", "svc", "wifi", "disable", check=False, timeout=30)
                    else:
                        _record_device_mutation("wifi_restore_enable")
                        adb.run("shell", "svc", "wifi", "enable", check=False, timeout=30)
                        _wait_device_online(20.0)
                    if orig_stay_on.isdigit():
                        adb.run(
                            "shell", "settings", "put", "global", "stay_on_while_plugged_in", orig_stay_on,
                            check=False, timeout=15,
                        )
            elif args.mode == W0205_UBUNTU_LTS_MODE:
                orig_wifi_on = _read_global_setting("wifi_on")
                orig_stay_on = _read_global_setting("stay_on_while_plugged_in")
                try:
                    adb.run(
                        "shell", "settings", "put", "global", "stay_on_while_plugged_in", "3",
                        check=False, timeout=15,
                    )
                    _wake_and_unlock()
                    if orig_wifi_on == "0":
                        _record_device_mutation("wifi_enable")
                        adb.run("shell", "svc", "wifi", "enable", check=True, timeout=30)
                        _wait_device_online(30.0)

                    exec_functional(
                        "preflight", "preflight", timeout=180,
                        residual_allowance=0, cleanup_residuals=True,
                    )
                    _wake_and_unlock()
                    exec_functional(
                        "w0205_ubuntu_wizard_create", "w0205_ubuntu_wizard_create", timeout=1800,
                        residual_allowance=0, cleanup_residuals=True,
                    )
                    _wake_and_unlock()
                    exec_functional(
                        "w0205_ubuntu_reboot_and_saf", "w0205_ubuntu_reboot_and_saf", timeout=1800,
                        residual_allowance=0, cleanup_residuals=True,
                    )
                    _wake_and_unlock()
                    exec_functional(
                        "w0205_ubuntu_fault_states", "w0205_ubuntu_fault_states", timeout=1200,
                        residual_allowance=0, cleanup_residuals=True,
                    )
                finally:
                    try:
                        _pull_qa_evidence("w0205-evidence", "device-w0205-evidence")
                    except Exception as pull_exc:
                        print(
                            f"WARN: failed to pull w0205-evidence: {pull_exc}",
                            file=sys.stderr,
                        )
                    if orig_wifi_on == "0":
                        _record_device_mutation("wifi_restore_disable")
                        adb.run("shell", "svc", "wifi", "disable", check=False, timeout=30)
                    else:
                        _record_device_mutation("wifi_restore_enable")
                        adb.run("shell", "svc", "wifi", "enable", check=False, timeout=30)
                        _wait_device_online(20.0)
                    if orig_stay_on.isdigit():
                        adb.run(
                            "shell", "settings", "put", "global", "stay_on_while_plugged_in", orig_stay_on,
                            check=False, timeout=15,
                        )
            elif args.mode == W0206_ALPINE_MODE:
                orig_wifi_on = _read_global_setting("wifi_on")
                orig_stay_on = _read_global_setting("stay_on_while_plugged_in")
                try:
                    adb.run(
                        "shell", "settings", "put", "global", "stay_on_while_plugged_in", "3",
                        check=False, timeout=15,
                    )
                    _wake_and_unlock()
                    if orig_wifi_on == "0":
                        _record_device_mutation("wifi_enable")
                        adb.run("shell", "svc", "wifi", "enable", check=True, timeout=30)
                        _wait_device_online(30.0)

                    exec_functional(
                        "preflight", "preflight", timeout=180,
                        residual_allowance=0, cleanup_residuals=True,
                    )
                    exec_functional(
                        "w0206_alpine_fast_e2e", "w0206_alpine_fast_e2e", timeout=900,
                        residual_allowance=0, cleanup_residuals=True,
                    )
                    exec_functional(
                        "w0206_alpine_full_e2e", "w0206_alpine_full_e2e", timeout=900,
                        residual_allowance=0, cleanup_residuals=True,
                    )
                    exec_functional(
                        "w0206_alpine_fault_and_compat", "w0206_alpine_fault_and_compat", timeout=600,
                        residual_allowance=0, cleanup_residuals=True,
                    )
                finally:
                    try:
                        _pull_qa_evidence("w0206-evidence", "device-w0206-evidence")
                    except Exception as pull_exc:
                        print(
                            f"WARN: failed to pull w0206-evidence: {pull_exc}",
                            file=sys.stderr,
                        )
                    if orig_wifi_on == "0":
                        _record_device_mutation("wifi_restore_disable")
                        adb.run("shell", "svc", "wifi", "disable", check=False, timeout=30)
                    else:
                        _record_device_mutation("wifi_restore_enable")
                        adb.run("shell", "svc", "wifi", "enable", check=False, timeout=30)
                        _wait_device_online(20.0)
                    if orig_stay_on.isdigit():
                        adb.run(
                            "shell", "settings", "put", "global", "stay_on_while_plugged_in", orig_stay_on,
                            check=False, timeout=15,
                        )
            if args.mode not in (
                "smoke",
                W0204_CONTROL_PLANE_MODE,
                W0205_UBUNTU_LTS_MODE,
            ):
                if args.mode in ("full_chain", "all"):
                    exec_functional("preflight", "preflight", timeout=180)
                    exec_functional("normal_entry_check", "normal_entry_check", timeout=180)
                    exec_functional("debian_full_chain", "debian_full_chain", timeout=2400)
                if args.mode in ("fault_and_compat", "all"):
                    exec_functional("fault_and_compat", "fault_and_compat", timeout=1200)
                if args.mode in ("debian_bench", "all"):
                    def _run_deb_prep(_attempt: int) -> dict[str, Any]:
                        adb.run("shell", "am", "force-stop", target.app_package, check=False, timeout=20)
                        time.sleep(1.0)
                        return exec_functional("debian_bench_prepare", "debian_bench_prepare", timeout=1800)

                    if not prepare_with_single_retry(_run_deb_prep):
                        print(json.dumps({"error": "debian_bench_prepare_failed_fail_fast"}), file=sys.stderr)
                        _write_gate_summary(
                            args.evidence_dir, ledger_path,
                            apk_verification=apk_16kb, payload_gate_ok=payload_ok,
                            compat_blocked=compat_blocked, min_debian_cold_warm=args.debian_cold_samples,
                            min_alpine_pairs=args.alpine_pairs, run_id=run_id, mode=args.mode, device_facts=device_facts,
                        )
                        return 1
                    done_fp = _passed_debian_iters(all_ledger_rows, "debian_full", "first_provision", ps, require_provenance=True)
                    for fp_idx in (1, 2):
                        if args.resume and fp_idx in done_fp:
                            continue
                        tb, _ = wait_for_thermal_cooldown(adb, args.max_temp_c)
                        t0 = time.monotonic()
                        proc, parsed = _run_instrument(
                            adb, "debian_first_provision", extras={"iteration": str(fp_idx)}, timeout=900, log_path=raw_log,
                            instrumentation_component=target.instrumentation_component,
                        )
                        ta = read_battery_temperature_c(adb)
                        dur = int((time.monotonic() - t0) * 1000)
                        res_cnt = len(_check_residual_processes(adb, qa_package=target.app_package))
                        samp = parsed["samples"][0] if parsed["samples"] else {"status": "FAIL", "error": parsed["result"].get("w0105_error")}
                        _record_rows([
                            _build_perf_row_from_sample(
                                sample=samp,
                                run_id=run_id,
                                record_type="perf_sample",
                                suite="debian_full",
                                bucket="first_provision",
                                sample_id=f"p{ps}-debian-first_provision-{fp_idx:03d}",
                                host_page_size=ps,
                                device_alias=alias,
                                temp_before=tb,
                                temp_after=ta,
                                host_duration_ms=dur,
                                residual_count=res_cnt,
                            )
                        ])

                    done_cold = _passed_debian_iters(all_ledger_rows, "debian_full", "cold_provisioned", ps, require_provenance=True)
                    done_warm = _passed_debian_iters(all_ledger_rows, "debian_full", "warm_restart", ps, require_provenance=True)
                    sched_count = max(args.debian_cold_samples, args.debian_warm_samples)
                    for block_kind, indices in build_cold_warm_block_schedule(sched_count, block_size=5):
                        if block_kind == "cold_provisioned":
                            for idx in indices:
                                if idx > args.debian_cold_samples or (args.resume and idx in done_cold):
                                    continue
                                tb, _ = wait_for_thermal_cooldown(adb, args.max_temp_c)
                                adb.run("shell", "am", "force-stop", target.app_package, check=False, timeout=20)
                                t0 = time.monotonic()
                                proc, parsed = _run_instrument(
                                    adb, "debian_cold_boot", extras={"iteration": str(idx)}, timeout=300, log_path=raw_log,
                                    instrumentation_component=target.instrumentation_component,
                                )
                                ta = read_battery_temperature_c(adb)
                                dur = int((time.monotonic() - t0) * 1000)
                                res_cnt = len(_check_residual_processes(adb, qa_package=target.app_package))
                                samp = parsed["samples"][0] if parsed["samples"] else {"status": "FAIL", "error": _instrument_failure_detail(proc, parsed)}
                                _record_rows([
                                    _build_perf_row_from_sample(
                                        sample=samp,
                                        run_id=run_id,
                                        record_type="perf_sample",
                                        suite="debian_full",
                                        bucket="cold_provisioned",
                                        sample_id=f"p{ps}-debian-cold_provisioned-{idx:03d}",
                                        host_page_size=ps,
                                        device_alias=alias,
                                        temp_before=tb,
                                        temp_after=ta,
                                        host_duration_ms=dur,
                                        residual_count=res_cnt,
                                    )
                                ])
                        else:
                            pending_warm = [
                                idx for idx in indices
                                if idx <= args.debian_warm_samples and not (args.resume and idx in done_warm)
                            ]
                            if not pending_warm:
                                continue
                            for batch in bench.contiguous_pair_batches(pending_warm, 5):
                                tb, _ = wait_for_thermal_cooldown(adb, args.max_temp_c)
                                t0 = time.monotonic()
                                proc, parsed = _run_instrument(
                                    adb,
                                    "debian_warm_restart_batch",
                                    extras={
                                        "start_iter": str(batch[0]),
                                        "count": str(len(batch)),
                                        "warmup": "true",
                                    },
                                    timeout=1200,
                                    log_path=raw_log,
                                    instrumentation_component=target.instrumentation_component,
                                )
                                ta = read_battery_temperature_c(adb)
                                dur = int((time.monotonic() - t0) * 1000)
                                res_cnt = len(_check_residual_processes(adb, qa_package=target.app_package))
                                samples_by_iter = {
                                    int(s["iteration"]): s
                                    for s in parsed["samples"]
                                    if isinstance(s.get("iteration"), int)
                                }
                                rows_to_add = []
                                for idx in batch:
                                    samp = samples_by_iter.get(idx) or {
                                        "status": "FAIL",
                                        "iteration": idx,
                                        "error": _instrument_failure_detail(proc, parsed),
                                    }
                                    rows_to_add.append(
                                        _build_perf_row_from_sample(
                                            sample=samp,
                                            run_id=run_id,
                                            record_type="perf_sample",
                                            suite="debian_full",
                                            bucket="warm_restart",
                                            sample_id=f"p{ps}-debian-warm_restart-{idx:03d}",
                                            host_page_size=ps,
                                            device_alias=alias,
                                            temp_before=tb,
                                            temp_after=ta,
                                            host_duration_ms=dur,
                                            residual_count=res_cnt,
                                        )
                                    )
                                _record_rows(rows_to_add)

                    done_rec = _passed_debian_iters(all_ledger_rows, "debian_full", "warm_reconnect", ps, require_provenance=True)
                    if not (args.resume and len(done_rec) >= args.debian_reconnect_samples):
                        tb, _ = wait_for_thermal_cooldown(adb, args.max_temp_c)
                        t0 = time.monotonic()
                        proc, parsed = _run_instrument(
                            adb,
                            "debian_warm_reconnect",
                            extras={"count": str(args.debian_reconnect_samples)},
                            timeout=300,
                            log_path=raw_log,
                            instrumentation_component=target.instrumentation_component,
                        )
                        ta = read_battery_temperature_c(adb)
                        dur = int((time.monotonic() - t0) * 1000)
                        res_cnt = len(_check_residual_processes(adb, qa_package=target.app_package))
                        rows_to_add = [
                            _build_perf_row_from_sample(
                                sample=s,
                                run_id=run_id,
                                record_type="perf_sample",
                                suite="debian_full",
                                bucket="warm_reconnect",
                                sample_id=f"p{ps}-debian-warm_reconnect-{int(s.get('iteration') or (i + 1)):03d}",
                                host_page_size=ps,
                                device_alias=alias,
                                temp_before=tb,
                                temp_after=ta,
                                host_duration_ms=dur,
                                residual_count=res_cnt,
                            )
                            for i, s in enumerate(parsed["samples"])
                            if not (args.resume and int(s.get("iteration") or (i + 1)) in done_rec)
                        ]
                        if not parsed["samples"]:
                            first_missing = next(
                                (i for i in range(1, args.debian_reconnect_samples + 1) if i not in done_rec),
                                1,
                            )
                            if not (args.resume and first_missing in done_rec):
                                rows_to_add.append(
                                    _build_perf_row_from_sample(
                                        sample={"status": "FAIL", "iteration": first_missing, "error": parsed["result"].get("w0105_error") or "no_samples"},
                                        run_id=run_id,
                                        record_type="perf_sample",
                                        suite="debian_full",
                                        bucket="warm_reconnect",
                                        sample_id=f"p{ps}-debian-warm_reconnect-{first_missing:03d}",
                                        host_page_size=ps,
                                        device_alias=alias,
                                        temp_before=tb,
                                        temp_after=ta,
                                        host_duration_ms=dur,
                                        residual_count=res_cnt,
                                    )
                                )
                        _record_rows(rows_to_add)

                if args.mode in ("alpine_paired", "all") or (
                    args.mode == W0206_ALPINE_MODE and args.alpine_pairs > 0
                ):
                    def _run_alp_prep(_attempt: int) -> dict[str, Any]:
                        adb.run("shell", "am", "force-stop", target.app_package, check=False, timeout=20)
                        time.sleep(1.0)
                        return exec_functional("alpine_paired_prepare", "alpine_paired_prepare", timeout=600)

                    if not prepare_with_single_retry(_run_alp_prep):
                        print(json.dumps({"error": "alpine_paired_prepare_failed_fail_fast"}), file=sys.stderr)
                        _write_gate_summary(
                            args.evidence_dir, ledger_path,
                            apk_verification=apk_16kb, payload_gate_ok=payload_ok,
                            compat_blocked=compat_blocked, min_debian_cold_warm=args.debian_cold_samples,
                            min_alpine_pairs=args.alpine_pairs, run_id=run_id, mode=args.mode, device_facts=device_facts,
                        )
                        return 1
                    done_acold = _passed_paired_indices(all_ledger_rows, "cold_provisioned", ps, require_provenance=True)
                    done_awarm = _passed_paired_indices(all_ledger_rows, "warm_restart", ps, require_provenance=True)
                    for block_kind, indices in build_cold_warm_block_schedule(args.alpine_pairs, block_size=5):
                        if block_kind == "cold_provisioned":
                            for pair_idx in indices:
                                if args.resume and pair_idx in done_acold:
                                    continue
                                for var in paired_profile_order(pair_idx):
                                    sid = f"p{ps}-alpine-cold_provisioned-pair{pair_idx:03d}-{var}"
                                    if args.resume and sid in passed_sids:
                                        continue
                                    tb, _ = wait_for_thermal_cooldown(adb, args.max_temp_c)
                                    adb.run("shell", "am", "force-stop", target.app_package, check=False, timeout=20)
                                    t0 = time.monotonic()
                                    proc, parsed = _run_instrument(
                                        adb,
                                        "alpine_paired_cold",
                                        extras={"variant": var, "pair_index": str(pair_idx)},
                                        timeout=240,
                                        log_path=raw_log,
                                        instrumentation_component=target.instrumentation_component,
                                    )
                                    ta = read_battery_temperature_c(adb)
                                    dur = int((time.monotonic() - t0) * 1000)
                                    res_cnt = len(_check_residual_processes(adb, qa_package=target.app_package))
                                    samp = parsed["samples"][0] if parsed["samples"] else {
                                        "status": "FAIL",
                                        "variant": var,
                                        "pair_index": pair_idx,
                                        "iteration": pair_idx,
                                        "error": _instrument_failure_detail(proc, parsed),
                                    }
                                    _record_rows([
                                        _build_perf_row_from_sample(
                                            sample=samp,
                                            run_id=run_id,
                                            record_type="paired_sample",
                                            suite="alpine_paired_fast_vs_full",
                                            bucket="cold_provisioned",
                                            sample_id=sid,
                                            host_page_size=ps,
                                            device_alias=alias,
                                            temp_before=tb,
                                            temp_after=ta,
                                            host_duration_ms=dur,
                                            residual_count=res_cnt,
                                        )
                                    ])
                        else:
                            pending_warm = [idx for idx in indices if not (args.resume and idx in done_awarm)]
                            if not pending_warm:
                                continue
                            for batch in bench.contiguous_pair_batches(pending_warm, 5):
                                tb, _ = wait_for_thermal_cooldown(adb, args.max_temp_c)
                                t0 = time.monotonic()
                                proc, parsed = _run_instrument(
                                    adb,
                                    "alpine_paired_warm_batch",
                                    extras={
                                        "start_iter": str(batch[0]),
                                        "count": str(len(batch)),
                                        "warmup": "true",
                                    },
                                    timeout=600,
                                    log_path=raw_log,
                                    instrumentation_component=target.instrumentation_component,
                                )
                                ta = read_battery_temperature_c(adb)
                                dur = int((time.monotonic() - t0) * 1000)
                                res_cnt = len(_check_residual_processes(adb, qa_package=target.app_package))
                                samples_by_key = {
                                    (int(s.get("pair_index") or 0), str(s.get("variant") or "")): s
                                    for s in parsed["samples"]
                                }
                                rows_to_add = []
                                err_detail = _instrument_failure_detail(proc, parsed)
                                for p_idx in batch:
                                    for var in paired_profile_order(p_idx):
                                        sid = f"p{ps}-alpine-warm_restart-pair{p_idx:03d}-{var}"
                                        if args.resume and sid in passed_sids:
                                            continue
                                        samp = samples_by_key.get((p_idx, var)) or {
                                            "status": "FAIL",
                                            "variant": var,
                                            "pair_index": p_idx,
                                            "iteration": p_idx,
                                            "error": err_detail,
                                        }
                                        rows_to_add.append(
                                            _build_perf_row_from_sample(
                                                sample=samp,
                                                run_id=run_id,
                                                record_type="paired_sample",
                                                suite="alpine_paired_fast_vs_full",
                                                bucket="warm_restart",
                                                sample_id=sid,
                                                host_page_size=ps,
                                                device_alias=alias,
                                                temp_before=tb,
                                                temp_after=ta,
                                                host_duration_ms=dur,
                                                residual_count=res_cnt,
                                            )
                                        )
                                _record_rows(rows_to_add)

                    done_arec = _passed_paired_indices(all_ledger_rows, "warm_reconnect", ps, require_provenance=True)
                    if not (args.resume and len(done_arec) >= args.alpine_pairs):
                        tb, _ = wait_for_thermal_cooldown(adb, args.max_temp_c)
                        t0 = time.monotonic()
                        proc, parsed = _run_instrument(
                            adb,
                            "alpine_paired_reconnect",
                            extras={"count": str(args.alpine_pairs)},
                            timeout=360,
                            log_path=raw_log,
                            instrumentation_component=target.instrumentation_component,
                        )
                        ta = read_battery_temperature_c(adb)
                        dur = int((time.monotonic() - t0) * 1000)
                        res_cnt = len(_check_residual_processes(adb, qa_package=target.app_package))
                        samples_by_key = {
                            (int(s.get("pair_index") or 0), str(s.get("variant") or "")): s
                            for s in parsed["samples"]
                        }
                        rows_to_add = []
                        err_detail = _instrument_failure_detail(proc, parsed)
                        for p_idx in range(1, args.alpine_pairs + 1):
                            for var in paired_profile_order(p_idx):
                                sid = f"p{ps}-alpine-warm_reconnect-pair{p_idx:03d}-{var}"
                                if args.resume and sid in passed_sids:
                                    continue
                                samp = samples_by_key.get((p_idx, var)) or {
                                    "status": "FAIL",
                                    "variant": var,
                                    "pair_index": p_idx,
                                    "iteration": p_idx,
                                    "error": err_detail,
                                }
                                rows_to_add.append(
                                    _build_perf_row_from_sample(
                                        sample=samp,
                                        run_id=run_id,
                                        record_type="paired_sample",
                                        suite="alpine_paired_fast_vs_full",
                                        bucket="warm_reconnect",
                                        sample_id=sid,
                                        host_page_size=ps,
                                        device_alias=alias,
                                        temp_before=tb,
                                        temp_after=ta,
                                        host_duration_ms=dur,
                                        residual_count=res_cnt,
                                    )
                                )
                        _record_rows(rows_to_add)

                if args.mode in ("qemu_ref", "all"):
                    qemu_func_sid = f"p{ps}-func-qemu_debian_ref"
                    if not (args.resume and qemu_func_sid in passed_sids):
                        tb, _ = wait_for_thermal_cooldown(adb, args.max_temp_c)
                        t0 = time.monotonic()
                        proc, parsed = _run_instrument(
                            adb,
                            "qemu_debian_ref",
                            extras={"count": str(args.qemu_ref_samples)},
                            timeout=1200,
                            log_path=raw_log,
                            instrumentation_component=target.instrumentation_component,
                        )
                        ta = read_battery_temperature_c(adb)
                        dur = int((time.monotonic() - t0) * 1000)
                        res_cnt = len(_check_residual_processes(adb, qa_package=target.app_package))
                        q_rows = []
                        for idx, samp in enumerate(parsed["samples"]):
                            b_name = str(samp.get("bucket") or "cold_provisioned")
                            it = int(samp.get("iteration") or (idx + 1))
                            sid = f"p{ps}-qemu-debian-{b_name}-{it:03d}"
                            if args.resume and sid in passed_sids:
                                continue
                            q_rows.append(
                                _build_perf_row_from_sample(
                                    sample=samp,
                                    run_id=run_id,
                                    record_type="perf_sample",
                                    suite="qemu_debian_ref",
                                    bucket=b_name,
                                    sample_id=sid,
                                    host_page_size=ps,
                                    device_alias=alias,
                                    temp_before=tb,
                                    temp_after=ta,
                                    host_duration_ms=dur,
                                    residual_count=res_cnt,
                                )
                            )
                        _record_rows(q_rows)
                        ref_passed = proc.returncode == 0 and parsed["result"].get("w0105_status") == "PASS" and res_cnt == 0
                        _record_rows([
                            _build_functional_row(
                                run_id=run_id,
                                check_name="qemu_debian_ref",
                                host_page_size=ps,
                                device_alias=alias,
                                status="PASS" if ref_passed else "FAIL",
                                detail=(
                                    parsed["result"].get("w0105_summary") or "ok"
                                    if ref_passed
                                    else _instrument_failure_detail(proc, parsed)
                                ),
                                residual_count=res_cnt,
                            )
                        ])

            summary = _write_gate_summary(
                args.evidence_dir,
                ledger_path,
                apk_verification=apk_16kb,
                payload_gate_ok=payload_ok,
                compat_blocked=compat_blocked,
                min_debian_cold_warm=args.debian_cold_samples,
                min_alpine_pairs=args.alpine_pairs,
                run_id=run_id,
                mode=args.mode,
                device_facts=device_facts,
            )
    except (prov.EvidenceProvenanceError, qa_guard.QaGuardError) as exc:
        diffs = exc.diffs if isinstance(exc, prov.EvidenceProvenanceError) else None
        return _emit_error(exc.code, exc.detail, diffs=diffs)

    print(json.dumps({
        "run_id": run_id,
        "mode": args.mode,
        "device_alias": alias,
        "qa_package": target.app_package,
        "install_report": {
            "mode": install_report.get("mode"),
            "clean_uninstall": install_report.get("clean_uninstall"),
            "verified": install_report.get("verified"),
        },
        "overall_verdict": summary["overall_verdict"],
        "signoff_allowed": summary["signoff_allowed"],
        "provenance_digest": summary.get("provenance_digest"),
        "wave_receipt_counts": summary["wave_receipt"]["counts"],
    }, ensure_ascii=True))
    return 0 if summary["overall_verdict"] in ("PASS", "PASS_4K_ONLY_PENDING_16K") else 1


def main() -> int:
    return run_cli()


if __name__ == "__main__":
    sys.exit(main())
