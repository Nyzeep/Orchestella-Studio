#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Layered graphics validation harness (L1-L7) and objective perf report builder.

Never executes adb, never fakes GPU results, never merges Niri's graphics path
with DMS's Qt graphics path or software rendering with physical GPU, and never
lets later success cues overwrite an earlier failure or missing evidence pass.
"""
import argparse
from dataclasses import asdict, dataclass, field
import json
from pathlib import Path
import re
import signal
import subprocess as sp
import sys
import threading
import time

# Reuse the strict allowlists from niri_dms_session.py when present beside us.
try:
    import niri_dms_session as nds
except ImportError:  # pragma: no cover - fallback when run with -I from another cwd
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    import niri_dms_session as nds

LAYERS = ("L1", "L2", "L3", "L4", "L5", "L6", "L7")
LAYER_TITLES = {
    "L1": "Physical GPU ID + offscreen clear/texture correctness (300+ frames)",
    "L2": "Plain Wayland single window continuous frames (300+ frames)",
    "L3": "Niri solo real frame 1 + subsequent distinct frames + IPC",
    "L4": "Niri + 1 Wayland terminal (foot) + keyboard input/readback",
    "L5": "Dual terminals, dynamic tiling, resize, fullscreen, overview, IME, rotate (5-10 min)",
    "L6": "Niri + software DMS bar/components (dms:bar surface, both alive)",
    "L7": "DMS own Qt graphics path (independent from Niri, interactive + clean exit)",
}

ANSI_RE = re.compile(r"\x1b\[[0-9;]*m")
PREFIX_RE = re.compile(r"^(?:Niri|NiriDiag:|ClientLog:|Host:|DmsBt:)\s+")
SECTION_START_RE = re.compile(r"^===\s+([A-Za-z0-9._-]+)_START\s+===$")
SECTION_END_RE = re.compile(r"^===\s+([A-Za-z0-9._-]+)_END\s+===$")
RUN_RC_RE = re.compile(r"^(?:L[1-7]|[A-Za-z0-9._-]+)_RC=(-?\d+)$")
SESSION_META_RE = re.compile(
    r"^\[session-meta\]\s+run_id=(?P<run_id>[A-Za-z0-9._-]+)\s+"
    r"mode=(?P<mode>[a-z-]+)\s+driver=(?P<driver>[01])\s+"
    r"qt_gl=(?P<qt_gl>[01])\s+zink_descriptors=(?P<zink>[a-z]+)$"
)
SESSION_EXIT_RE = re.compile(
    r"^\[session-exit\]\s+mode=(?P<mode>[a-z-]+)\s+rc=(?P<rc>-?\d+)\s+"
    r"exit_cleanup_ok=(?P<cleanup>[01]|true|false)$"
)
SESSION_IPC_RE = re.compile(r"^\[session-ipc\]\s+outputs_ok=(?P<ok>[01])$")
SESSION_CLIENT_RE = re.compile(r"^\[session-client\]\s+(?P<body>.+)$")
SMITHAY_WINDOW_RE = re.compile(r"smithay::backend::winit.*Window created.*window\s*=\s*(\d+)")
GFX_SINGLE_OK_RE = re.compile(r"^GFX_SINGLE_OK\s+(\d+)$")
GFX_SINGLE_SUMMARY_RE = re.compile(
    r"^\[gfx-scene\]\s+mode=single\s+frames=(?P<frames>\d+)\s+distinct=(?P<distinct>\d+)"
    r"(?:\s+width=(?P<width>\d+)\s+height=(?P<height>\d+))?"
    r"(?:\s+pattern=(?P<pattern>[a-z0-9_]+))?"
    r"(?:\s+elapsed_ms=(?P<elapsed>\d+))?\s+exit=(?P<exit>[a-z0-9_]+)$"
)
GFX_SINGLE_FRAME_RE = re.compile(r"^\[gfx-scene\]\s+mode=single\s+frame=(\d+)\s+distinct=(\d+)$")
INPUT_RECEIPT_RE = re.compile(
    r"^(?:\[input-check\]|input:)\s+.*(?:keyboard|key|keys)=(?:ok|verified|1)\b",
    re.I,
)
OUTPUT_READBACK_RE = re.compile(
    r"^(?:\[input-check\]|input:)\s+.*(?:output|readback|echo)=(?:ok|verified|1)\b",
    re.I,
)
L5_EVENT_RE = re.compile(
    r"^\[l5-check\]\s+dual_terminals=(?P<dual>[01])\s+tiling=(?P<tiling>[01])\s+"
    r"resize=(?P<resize>[01])\s+fullscreen=(?P<fullscreen>[01])\s+"
    r"overview=(?P<overview>[01])\s+ime=(?P<ime>[01])\s+rotate=(?P<rotate>[01])\s+"
    r"return_term_count=(?P<ret>\d+)"
)
CRASH_RE = re.compile(
    r"(?:segmentation fault|signal:\s*(?:segmentation fault|aborted|bus error|sigsegv|sigabrt|sigbus)|"
    r"\bSIGSEGV\b|\bSIGABRT\b|\bSIGBUS\b|UI exited:\s*signal:|core dumped|"
    r"AddressSanitizer|UndefinedBehaviorSanitizer)",
    re.I,
)
PERF_RE = re.compile(
    r"^\[uml-vk\] perf frames=(?P<frames>\d+) direct=(?P<direct>\d+) "
    r"readback=(?P<readback>\d+) copies=(?P<copies>\d+) rpcs=(?P<rpcs>\d+) "
    r"bytes=(?P<bytes>\d+) p50=(?P<p50>\d+) p95=(?P<p95>\d+) max=(?P<max>\d+) "
    r"flat=(?P<flat>\d+) same=(?P<same>\d+) resizes=(?P<resizes>\d+)$"
)
PERF2_RE = re.compile(
    r"^\[uml-vk\] perf2 win_frames=(?P<win_frames>\d+) win_rpcs=(?P<win_rpcs>\d+) "
    r"win_bytes=(?P<win_bytes>\d+) cum_rpcs=(?P<cum_rpcs>\d+) cum_bytes=(?P<cum_bytes>\d+) "
    r"direct_sampled=(?P<direct_sampled>[01]) direct=(?P<direct>\d+) "
    r"readback=(?P<readback>\d+) copies=(?P<copies>\d+) "
    r"qp_n=(?P<qp_n>\d+) qp_p50=(?P<qp_p50>\d+) qp_p95=(?P<qp_p95>\d+) qp_max=(?P<qp_max>\d+) "
    r"disp_n=(?P<disp_n>\d+) disp_p50=(?P<disp_p50>\d+) disp_p95=(?P<disp_p95>\d+) disp_max=(?P<disp_max>\d+) "
    r"flat=(?P<flat>\d+) same=(?P<same>\d+) resizes=(?P<resizes>\d+)$"
)
HOST_FIRST_FAIL_RE = re.compile(
    r"^\[uml-vk-host\] first_fail op=(?P<op>[a-z0-9_]+) stage=(?P<stage>[a-z0-9_]+) "
    r"seq=(?P<seq>\d+) detail=(?P<detail>\d+) vr=(?P<vr>-?\d+)$"
)
HOST_LAST_OK_RE = re.compile(
    r"^\[uml-vk-host\] last_ok seq=(?P<seq>\d+) sig=(?P<sig>\d+) cmds=(?P<cmds>\d+) "
    r"reason=(?P<reason>[a-z0-9_]+) vr=(?P<vr>-?\d+) spirv_pack=(?P<spirv_pack>\d+)$"
)
HOST_CMD_FAIL_RE = re.compile(
    r"^\[uml-vk-host\] cmd_replay_fail cmd_op=(?P<cmd_op>\d+) off=(?P<off>\d+) "
    r"len=(?P<len>\d+) vr=(?P<vr>-?\d+)$"
)
HOST_TIMELINE_TIMEOUT_RE = re.compile(
    r"^\[uml-vk-host\] timeline_timeout target=(?P<target>\d+) current=(?P<current>\d+|err:-?\d+) "
    r"count=(?P<count>\d+)(?:\s+waited_ms=(?P<waited_ms>\d+))?$"
)
HOST_FENCE_TIMEOUT_RE = re.compile(
    r"^\[uml-vk-host\] fence_timeout count=(?P<count>\d+)(?:\s+waited_ms=(?P<waited_ms>\d+))?$"
)
HOST_BINARY_RE = re.compile(
    r"^\[uml-vk-host\] binary sha256=(?P<sha>[0-9a-f]{64}|unknown) "
    r"size=(?P<size>\d+) transport=(?P<transport>[a-z0-9_]+)"
)
HOST_DEV_TRACE_RE = re.compile(r"^\[uml-vk-host\] dev_trace (?P<body>.+)$")
HOST_SUBMIT_CMDS_RE = re.compile(r"^\[uml-vk-host\] submit_cmds (?P<body>.+)$")
HOST_DRAW_CAP_RE = re.compile(r"^\[uml-vk-host\] draw_cap_applied (?P<body>.+)$")
PROBE_DONE_RE = re.compile(r"^probe texture=(?P<count>\d+)$")
PROBE_ELAPSED_RE = re.compile(r"^probe elapsed_ms=(?P<ms>\d+)$")
SUBMIT_OK_RE = re.compile(r"^\[uml-vk\] submit=(?:legacy|sync2) timeline=[01] result=(?P<vr>-?\d+)$")
TIMELINE_RE = re.compile(
    r"^\[uml-vk\] timeline target=(?P<target>\d+) current=(?P<current>\d+) count=(?P<count>\d+)$"
)
APP_WINDOW_RE = re.compile(r"(?:app_id[=:]\s*[\"']?orchestella-nested[\"']?|niri:\s+foot\s+(?:and\s+dms:bar\s+)?detected)")
DMS_BAR_RE = re.compile(r"(?:namespace[=:]\s*[\"']?dms:bar[\"']?|\bdms:bar\b)")
DMS_DIAG_RE = re.compile(
    r"^\[dms-diag\]\s+exit_rc=(?P<rc>-?\d+|None)\s+signal=(?P<sig>[A-Z0-9a-z]+)\s+"
    r"crashed=(?P<crashed>[01])"
)
L1_ACTIVE_PROGRESS_TIMEOUT_S = 45.0
L1_STALL_TIMEOUT_S = 30.0
L1_TOTAL_TIMEOUT_S = 360.0


@dataclass
class StageBreakdown:
    process_start: str = "unverified"  # ok | fail | unverified
    queue_accept: str = "unverified"
    gpu_complete: str = "unverified"
    present_submit: str = "unverified"
    actual_pixels: str = "unverified"
    input_response: str = "unverified"
    exit_cleanup: str = "unverified"


@dataclass
class PerfMetrics:
    metric_window: str = "unmeasured"  # swapchain_delta | legacy_cumulative_unwindowed | unmeasured
    frames: int = 0
    direct_composite_sampled: bool = False
    direct_frames: int | None = None  # None = untested (never fake 0 when unsampled)
    readback_frames: int = 0
    copies_per_frame: float | None = None
    window_rpc_delta: int | None = None
    window_bytes_delta: int | None = None
    rpcs_per_frame: float | None = None
    bytes_per_frame: float | None = None
    cumulative_rpcs: int | None = None
    cumulative_bytes: int | None = None
    queue_present_samples: int = 0
    queue_present_p50_us: int | None = None
    queue_present_p95_us: int | None = None
    queue_present_max_us: int | None = None
    submit_to_display_samples: int = 0
    submit_to_display_p50_us: int | None = None
    submit_to_display_p95_us: int | None = None
    submit_to_display_max_us: int | None = None
    flat_frames: int | None = None
    unchanged_frames: int | None = None
    idle_redraw_ratio: float | None = None
    resize_rebuilds: int = 0
    cpu_time_ms: int | None = None
    android_pss_kb: int | None = None
    guest_ram_kb: int | None = None
    buffer_bytes: int | None = None
    exit_cleanup_ok: bool | None = None
    leftover_xfer_files: int | None = None


@dataclass
class LayerReport:
    layer: str
    title: str
    status: str  # pass | fail | unverified | skipped
    niri_backend: str  # gpu_hw | cpu_sw | unverified
    niri_present_mode: str  # direct_present | copy_readback | wayland_shm | headless | unverified
    dms_backend: str  # gpu_hw | cpu_sw | unverified
    device_kind: str  # integrated | discrete | cpu | other | unknown
    run_id: str = ""
    window_id: str = ""
    exit_code: int | None = None
    exit_reason: str = ""
    frames_verified: int = 0
    distinct_frames: int = 0
    submit_count: int = 0
    last_ok: str = ""
    first_fail: str = ""
    host_last_ok: str = ""
    host_first_fail: str = ""
    host_cmd_fail: str = ""
    host_binary_sha256: str = ""
    host_dev_trace: str = ""
    timeline_stalls: list[str] = field(default_factory=list)
    crash_cues: list[str] = field(default_factory=list)
    failure_reasons: list[str] = field(default_factory=list)
    stages: StageBreakdown = field(default_factory=StageBreakdown)
    perf: PerfMetrics = field(default_factory=PerfMetrics)
    notes: list[str] = field(default_factory=list)


def strip_ansi(text: str) -> str:
    return ANSI_RE.sub("", text)


def normalize_line(raw: str) -> tuple[str, str]:
    """Strip ANSI codes and return (source_tag, normalized_line)."""
    clean = strip_ansi(raw).strip()
    if not clean:
        return ("", "")
    match = PREFIX_RE.match(clean)
    if match:
        tag = match.group(0).strip().rstrip(":").lower()
        return (tag, clean[match.end():].strip())
    return ("raw", clean)


def _strip_all_prefixes(text: str) -> str:
    out = []
    for raw in text.splitlines():
        _, norm = normalize_line(raw)
        if norm:
            out.append(norm)
    return "\n".join(out)


def classify_niri_backend(trace: str) -> str:
    kind = nds.niri_renderer(_strip_all_prefixes(trace))
    if kind == "zink":
        return "gpu_hw"
    if kind == "software":
        return "cpu_sw"
    return "unverified"


def classify_dms_backend(trace: str) -> str:
    kind = nds.qt_renderer(_strip_all_prefixes(trace))
    if kind == "zink":
        return "gpu_hw"
    if kind == "software":
        return "cpu_sw"
    return "unverified"


def classify_present_mode(trace: str) -> str:
    plain = _strip_all_prefixes(trace)
    if "[uml-vk] swapchain=overlay" in plain:
        return "direct_present"
    if "[uml-vk] presenter=readback" in plain:
        return "copy_readback"
    if "[uml-vk] swapchain=wayland" in plain:
        return "wayland_shm"
    if "[uml-vk] swapchain=headless" in plain:
        return "headless"
    return "unverified"


def parse_perf_line(line: str, *, overlay_active: bool = False) -> PerfMetrics | None:
    stripped = line.strip()
    if (m2 := PERF2_RE.fullmatch(stripped)) is not None:
        d = {k: int(v) for k, v in m2.groupdict().items()}
        wf = d["win_frames"]
        denom = float(wf) if wf > 0 else 0.0
        direct_sampled = d["direct_sampled"] == 1
        qp_n = d["qp_n"]
        disp_n = d["disp_n"]
        return PerfMetrics(
            metric_window="swapchain_delta",
            frames=wf,
            direct_composite_sampled=direct_sampled,
            direct_frames=d["direct"] if direct_sampled else None,
            readback_frames=d["readback"],
            copies_per_frame=round(d["copies"] / denom, 3) if wf > 0 else None,
            window_rpc_delta=d["win_rpcs"],
            window_bytes_delta=d["win_bytes"],
            rpcs_per_frame=round(d["win_rpcs"] / denom, 3) if wf > 0 else None,
            bytes_per_frame=round(d["win_bytes"] / denom, 1) if wf > 0 else None,
            cumulative_rpcs=d["cum_rpcs"],
            cumulative_bytes=d["cum_bytes"],
            queue_present_samples=qp_n,
            queue_present_p50_us=d["qp_p50"] if qp_n > 0 else None,
            queue_present_p95_us=d["qp_p95"] if qp_n > 0 else None,
            queue_present_max_us=d["qp_max"] if qp_n > 0 else None,
            submit_to_display_samples=disp_n,
            submit_to_display_p50_us=d["disp_p50"] if disp_n > 0 else None,
            submit_to_display_p95_us=d["disp_p95"] if disp_n > 0 else None,
            submit_to_display_max_us=d["disp_max"] if disp_n > 0 else None,
            flat_frames=d["flat"],
            unchanged_frames=d["same"],
            idle_redraw_ratio=round(d["same"] / denom, 4) if wf > 0 else None,
            resize_rebuilds=d["resizes"],
        )
    match = PERF_RE.fullmatch(stripped)
    if not match:
        return None
    d = {k: int(v) for k, v in match.groupdict().items()}
    frames = d["frames"]
    denom = float(frames) if frames > 0 else 0.0
    # Legacy R13 perf line reports device-cumulative rpcs/bytes without window start
    # snapshots and mixes QueuePresent internal timing with readback; never divide
    # cumulative counters by a local swapchain's frame count.
    direct_sampled = overlay_active or d["direct"] > 0
    return PerfMetrics(
        metric_window="legacy_cumulative_unwindowed",
        frames=frames,
        direct_composite_sampled=direct_sampled,
        direct_frames=d["direct"] if direct_sampled else None,
        readback_frames=d["readback"],
        copies_per_frame=round(d["copies"] / denom, 3) if frames > 0 else None,
        window_rpc_delta=None,
        window_bytes_delta=None,
        rpcs_per_frame=None,
        bytes_per_frame=None,
        cumulative_rpcs=d["rpcs"],
        cumulative_bytes=d["bytes"],
        queue_present_samples=0,
        queue_present_p50_us=d["p50"],
        queue_present_p95_us=d["p95"],
        queue_present_max_us=d["max"],
        submit_to_display_samples=0,
        submit_to_display_p50_us=None,
        submit_to_display_p95_us=None,
        submit_to_display_max_us=None,
        flat_frames=d["flat"],
        unchanged_frames=d["same"],
        idle_redraw_ratio=round(d["same"] / denom, 4) if frames > 0 else None,
        resize_rebuilds=d["resizes"],
    )


def parse_host_metrics(host_json: dict | None, perf: PerfMetrics) -> None:
    if not isinstance(host_json, dict):
        return
    for src, dst in (
        ("cpu_time_ms", "cpu_time_ms"),
        ("android_pss_kb", "android_pss_kb"),
        ("guest_ram_kb", "guest_ram_kb"),
        ("buffer_bytes", "buffer_bytes"),
        ("leftover_xfer_files", "leftover_xfer_files"),
    ):
        val = host_json.get(src)
        if isinstance(val, int) and not isinstance(val, bool) and val >= 0:
            setattr(perf, dst, val)
    if isinstance(host_json.get("exit_cleanup_ok"), bool):
        perf.exit_cleanup_ok = host_json["exit_cleanup_ok"]


def _extract_run_slice(text: str, run_id: str) -> tuple[str, bool]:
    """If run_id is given and === <run_id>_START === exists, slice to that run."""
    if not run_id:
        return (text, False)
    start_marker = f"=== {run_id}_START ==="
    end_marker = f"=== {run_id}_END ==="
    lines = text.splitlines()
    collecting = False
    captured = []
    for raw in lines:
        s = raw.strip()
        if s == start_marker:
            collecting = True
            captured = []
            continue
        if s == end_marker and collecting:
            return ("\n".join(captured), True)
        if collecting:
            captured.append(raw)
    return (text, False)


def _add_fail(report: LayerReport, reason: str) -> None:
    if reason not in report.failure_reasons:
        report.failure_reasons.append(reason)


def parse_layer_log(
    layer: str,
    text: str,
    dms_text: str = "",
    host_text: str = "",
    host_metrics: dict | None = None,
    require_hw: bool = True,
    min_frames: int = 300,
    exit_code: int | None = None,
    run_id: str = "",
    prereq_passed: bool | None = None,
    interactive_evidence: dict | None = None,
) -> LayerReport:
    if layer not in LAYERS:
        raise ValueError(f"Unknown layer: {layer}")

    scoped_text, sliced_by_marker = _extract_run_slice(text, run_id)
    report = LayerReport(
        layer=layer,
        title=LAYER_TITLES[layer],
        status="unverified",
        niri_backend=classify_niri_backend(scoped_text),
        niri_present_mode=classify_present_mode(scoped_text),
        dms_backend=classify_dms_backend(dms_text if dms_text else scoped_text),
        device_kind="unknown",
        run_id=run_id,
        exit_code=exit_code,
    )

    if prereq_passed is False:
        report.status = "skipped"
        report.notes.append("Prerequisite layer did not pass; layer skipped.")
        return report

    # Parse combined main + host streams (keep DMS log separate for renderer/crash binding).
    combined_stream = scoped_text + ("\n" + host_text if host_text else "")
    max_probe = 0
    probe_clear_ok = False
    probe_bridge_ok = False
    probe_exit_ok = False
    probe_elapsed_ms: int | None = None
    seen_run_ids: set[str] = set()
    seen_windows: set[str] = set()
    seen_sections: set[str] = set()
    overlay_active = report.niri_present_mode == "direct_present"
    wayland_mixed = False
    wayland_flat = False
    presenter_mixed = False
    presenter_flat = False
    presenter_readback = False
    has_single_summary = False
    single_exit_ok = False
    single_frames = 0
    single_distinct = 0
    has_app_window = False
    has_dms_bar = False
    has_ipc_ok = False
    has_keyboard_ok = False
    has_output_readback_ok = False
    has_session_exit_ok = False
    has_session_exit_fail = False
    sigterm_exit = False
    l5_ok = False
    has_mixed_host_lines = False
    host_timeline_stall = False
    guest_timeline_stall = False
    dms_alive_ok = False
    dms_exit_fail = False
    niri_started = False
    has_present_commit = False
    niri_client_log_seen = False

    if isinstance(interactive_evidence, dict):
        if interactive_evidence.get("keyboard_ok") is True:
            has_keyboard_ok = True
        if interactive_evidence.get("output_readback_ok") is True:
            has_output_readback_ok = True
        if interactive_evidence.get("window_present") is True:
            has_app_window = True
        if interactive_evidence.get("dms_bar_present") is True:
            has_dms_bar = True
        if interactive_evidence.get("ipc_ok") is True:
            has_ipc_ok = True
        if isinstance(interactive_evidence.get("frames_verified"), int):
            report.frames_verified = max(report.frames_verified, interactive_evidence["frames_verified"])
        if isinstance(interactive_evidence.get("distinct_frames"), int):
            report.distinct_frames = max(report.distinct_frames, interactive_evidence["distinct_frames"])
        if interactive_evidence.get("l5_checklist_ok") is True:
            l5_ok = True
        if interactive_evidence.get("dms_alive") is True:
            dms_alive_ok = True

    def _scan_crash(source_tag: str, line: str, *, force_dms: bool = False) -> None:
        if CRASH_RE.search(line):
            cue = f"{source_tag}: {line[:180]}"
            if cue not in report.crash_cues:
                report.crash_cues.append(cue)
            if force_dms or source_tag == "clientlog":
                _add_fail(report, "dms_crash")
            else:
                _add_fail(report, "process_crash")

    for raw in combined_stream.splitlines():
        source_tag, line = normalize_line(raw)
        if not line:
            continue
        if source_tag == "clientlog":
            niri_client_log_seen = True
            _scan_crash(source_tag, line, force_dms=True)
            if DMS_BAR_RE.search(line):
                has_dms_bar = True
            continue
        _scan_crash(source_tag, line, force_dms=False)

        if (sm := SECTION_START_RE.fullmatch(line)) is not None:
            sec = sm.group(1)
            if not sliced_by_marker and sec.endswith(("_v1", "_v2")):
                seen_sections.add(sec)
            continue
        if SECTION_END_RE.fullmatch(line):
            continue
        if (mr := SESSION_META_RE.fullmatch(line)) is not None:
            seen_run_ids.add(mr.group("run_id"))
            if not report.run_id:
                report.run_id = mr.group("run_id")
            continue
        if (rcm := RUN_RC_RE.fullmatch(line)) is not None:
            rc_val = int(rcm.group(1))
            if report.exit_code is None:
                report.exit_code = rc_val
            continue
        if (sem := SESSION_EXIT_RE.fullmatch(line)) is not None:
            rc_val = int(sem.group("rc"))
            report.exit_code = rc_val
            cleanup_ok = sem.group("cleanup") in ("1", "true")
            if cleanup_ok and rc_val == 0:
                has_session_exit_ok = True
            else:
                has_session_exit_fail = True
                if rc_val != 0:
                    _add_fail(report, f"exit_code_{rc_val}")
                if not cleanup_ok:
                    _add_fail(report, "exit_cleanup_failed")
            continue
        if (ipcm := SESSION_IPC_RE.fullmatch(line)) is not None:
            if ipcm.group("ok") == "1":
                has_ipc_ok = True
            else:
                _add_fail(report, "ipc_failed")
            continue
        if (clim := SESSION_CLIENT_RE.fullmatch(line)) is not None:
            body = clim.group("body")
            if "dms_alive=1" in body:
                dms_alive_ok = True
            if "dms_alive=0" in body:
                dms_exit_fail = True
                _add_fail(report, "dms_exited")
            if "foot_alive=1" in body:
                has_app_window = True
            if "outputs_ok=1" in body or "ready=1" in body:
                has_ipc_ok = True
            continue
        if (wm := SMITHAY_WINDOW_RE.search(line)) is not None:
            seen_windows.add(wm.group(1))
            if not report.window_id:
                report.window_id = wm.group(1)
            niri_started = True
            continue
        if "niri" in line.lower() and "starting version" in line.lower():
            niri_started = True
        if "quitting due to receiving signal SIGTERM" in line:
            sigterm_exit = True
            if not report.exit_reason:
                report.exit_reason = "SIGTERM"
        if "Nested clients exited or Niri IPC did not respond" in line:
            _add_fail(report, "clients_or_ipc_failed")
        if "Vulkan wait and unresponsive Niri IPC" in line:
            _add_fail(report, "vulkan_wait_ipc_hang")
        if "Session terminated, killing shell" in line:
            if not report.exit_reason:
                report.exit_reason = "session_terminated"
        if "IPC listening on:" in line:
            has_ipc_ok = True
        if "probe renderer=bridge" in line:
            probe_bridge_ok = True
            report.stages.process_start = "ok"
        elif "probe clear=ok" in line:
            probe_clear_ok = True
            report.stages.gpu_complete = "ok"
        elif "probe exit=ok" in line:
            probe_exit_ok = True
        elif "probe failed=" in line:
            _add_fail(report, line)
        elif (pe := PROBE_ELAPSED_RE.fullmatch(line)) is not None:
            probe_elapsed_ms = int(pe.group("ms"))
        elif (pr := PROBE_DONE_RE.fullmatch(line)) is not None:
            max_probe = max(max_probe, int(pr.group("count")))
            report.stages.gpu_complete = "ok"
        elif (gsf := GFX_SINGLE_FRAME_RE.fullmatch(line)) is not None:
            single_frames = max(single_frames, int(gsf.group(1)))
            single_distinct = max(single_distinct, int(gsf.group(2)))
            has_present_commit = True
            report.stages.process_start = "ok"
            report.stages.present_submit = "ok"
        elif (gss := GFX_SINGLE_SUMMARY_RE.fullmatch(line)) is not None:
            has_single_summary = True
            single_frames = max(single_frames, int(gss.group("frames")))
            single_distinct = max(single_distinct, int(gss.group("distinct")))
            single_exit_ok = gss.group("exit") == "ok"
            if not single_exit_ok:
                _add_fail(report, "gfx_single_exit_fail")
        elif (gso := GFX_SINGLE_OK_RE.fullmatch(line)) is not None:
            single_frames = max(single_frames, int(gso.group(1)))
            single_exit_ok = True
        elif (subm := SUBMIT_OK_RE.fullmatch(line)) is not None:
            vr = int(subm.group("vr"))
            if vr == 0:
                report.submit_count += 1
                report.stages.queue_accept = "ok"
            else:
                report.stages.queue_accept = "fail"
                _add_fail(report, f"submit_failed_vr_{vr}")
        elif line.startswith("[uml-vk] device="):
            report.device_kind = line.split("=", 1)[1]
            report.stages.process_start = "ok"
        elif line == "[uml-vk] swapchain=overlay":
            overlay_active = True
            report.niri_present_mode = "direct_present"
        elif line == "[uml-vk] wayland=mixed":
            wayland_mixed = True
            has_present_commit = True
        elif line == "[uml-vk] wayland=flat":
            wayland_flat = True
            has_present_commit = True
        elif line == "[uml-vk] wayland=failed":
            _add_fail(report, "wayland_failed")
        elif line == "[uml-vk] presenter=readback":
            presenter_readback = True
        elif line == "[uml-vk] presenter=mixed":
            presenter_mixed = True
            has_present_commit = True
        elif line == "[uml-vk] presenter=flat":
            presenter_flat = True
            has_present_commit = True
        elif line == "[uml-vk] presenter=failed":
            _add_fail(report, "presenter_failed")
        elif line == "[uml-vk] descriptors=failed":
            _add_fail(report, "descriptors_failed")
        elif line.startswith("[uml-vk] last_ok ") and nds.RECEIPT.fullmatch(line):
            report.last_ok = line
        elif line.startswith("[uml-vk] first_fail ") and nds.RECEIPT.fullmatch(line):
            if not report.first_fail:
                report.first_fail = line
            _add_fail(report, "guest_first_fail")
        elif (tm := TIMELINE_RE.fullmatch(line)) is not None:
            report.timeline_stalls.append(line)
            target_v = int(tm.group("target"))
            cur_v = int(tm.group("current"))
            if cur_v < target_v:
                guest_timeline_stall = True
                _add_fail(report, f"timeline_stall_{cur_v}_of_{target_v}")
        elif (pm := parse_perf_line(line, overlay_active=overlay_active)) is not None:
            report.perf = pm
            report.frames_verified = max(report.frames_verified, pm.frames)
            if pm.frames > 0:
                has_present_commit = True
        elif (hb := HOST_BINARY_RE.fullmatch(line)) is not None:
            report.host_binary_sha256 = hb.group("sha")
        elif (hdt := HOST_DEV_TRACE_RE.fullmatch(line)) is not None:
            report.host_dev_trace = hdt.group("body")
        elif HOST_FIRST_FAIL_RE.fullmatch(line):
            if not report.host_first_fail:
                report.host_first_fail = line
            _add_fail(report, "host_first_fail")
        elif HOST_LAST_OK_RE.fullmatch(line):
            report.host_last_ok = line
        elif HOST_CMD_FAIL_RE.fullmatch(line):
            if not report.host_cmd_fail:
                report.host_cmd_fail = line
            _add_fail(report, "host_cmd_replay_fail")
        elif (htt := HOST_TIMELINE_TIMEOUT_RE.fullmatch(line)) is not None:
            has_mixed_host_lines = True
            host_timeline_stall = True
            report.timeline_stalls.append(line)
            _add_fail(report, f"host_timeline_timeout_{htt.group('current')}_of_{htt.group('target')}")
        elif HOST_FENCE_TIMEOUT_RE.fullmatch(line):
            has_mixed_host_lines = True
            host_timeline_stall = True
            report.timeline_stalls.append(line)
            _add_fail(report, "host_fence_timeout")
        elif HOST_SUBMIT_CMDS_RE.fullmatch(line) or HOST_DRAW_CAP_RE.fullmatch(line):
            has_mixed_host_lines = True
        elif (ddm := DMS_DIAG_RE.fullmatch(line)) is not None:
            if ddm.group("crashed") == "1":
                _add_fail(report, "dms_crash")
            if ddm.group("rc") not in ("0", "None"):
                dms_exit_fail = True
                _add_fail(report, f"dms_exit_{ddm.group('rc')}")

        if INPUT_RECEIPT_RE.search(line):
            has_keyboard_ok = True
        if OUTPUT_READBACK_RE.search(line):
            has_output_readback_ok = True
        if (l5m := L5_EVENT_RE.match(line)) is not None:
            l5_ok = (
                l5m.group("dual") == "1"
                and l5m.group("tiling") == "1"
                and l5m.group("resize") == "1"
                and l5m.group("fullscreen") == "1"
                and l5m.group("overview") == "1"
                and l5m.group("ime") == "1"
                and l5m.group("rotate") == "1"
                and int(l5m.group("ret")) >= 3
            )
        if APP_WINDOW_RE.search(line):
            has_app_window = True
        if DMS_BAR_RE.search(line):
            has_dms_bar = True

    # Scan separate DMS client log independently (crash + bar + renderer).
    if dms_text:
        for raw in dms_text.splitlines():
            source_tag, line = normalize_line(raw)
            if not line:
                continue
            _scan_crash(source_tag or "clientlog", line, force_dms=True)
            if DMS_BAR_RE.search(line):
                has_dms_bar = True
            if INPUT_RECEIPT_RE.search(line):
                has_keyboard_ok = True
            if OUTPUT_READBACK_RE.search(line):
                has_output_readback_ok = True
            if (ddm := DMS_DIAG_RE.fullmatch(line)) is not None:
                if ddm.group("crashed") == "1":
                    _add_fail(report, "dms_crash")
                if ddm.group("rc") not in ("0", "None"):
                    dms_exit_fail = True
                    _add_fail(report, f"dms_exit_{ddm.group('rc')}")
            if (sem := SESSION_EXIT_RE.fullmatch(line)) is not None:
                if sem.group("rc") != "0" or sem.group("cleanup") not in ("1", "true"):
                    dms_exit_fail = True
                    _add_fail(report, f"dms_exit_{sem.group('rc')}")

    # Bind run & window identity: stale or cross-run mixing MUST fail closed.
    if len(seen_run_ids) > 1:
        _add_fail(report, "stale_log_mixed_run_ids")
    if len(seen_windows) > 1 and layer in ("L2", "L3", "L4"):
        _add_fail(report, "stale_log_mixed_windows")
    if len(seen_sections) > 1:
        _add_fail(report, "stale_log_mixed_sections")
    if run_id and seen_run_ids and run_id not in seen_run_ids:
        _add_fail(report, "run_id_mismatch")

    if max_probe > 0:
        report.frames_verified = max(report.frames_verified, max_probe)
    if single_frames > 0:
        report.frames_verified = max(report.frames_verified, single_frames)
    if single_distinct > 0:
        report.distinct_frames = max(report.distinct_frames, single_distinct)
    if report.perf.frames > 1 and report.perf.unchanged_frames is not None:
        estimated_distinct = max(0, report.perf.frames - report.perf.unchanged_frames)
        if report.perf.flat_frames is not None and report.perf.flat_frames >= report.perf.frames:
            estimated_distinct = min(estimated_distinct, 1)
        report.distinct_frames = max(report.distinct_frames, estimated_distinct)

    parse_host_metrics(host_metrics, report.perf)
    if report.perf.exit_cleanup_ok is False:
        _add_fail(report, "exit_cleanup_failed")
    if report.perf.leftover_xfer_files is not None and report.perf.leftover_xfer_files > 0:
        _add_fail(report, f"leftover_xfer_{report.perf.leftover_xfer_files}")
    if report.exit_code is not None and report.exit_code != 0:
        _add_fail(report, f"exit_code_{report.exit_code}")

    if probe_elapsed_ms is not None:
        report.notes.append(f"Offscreen elapsed_ms={probe_elapsed_ms} (not screen FPS).")
    if has_mixed_host_lines and not host_text:
        report.notes.append("Inline host diagnostics detected alongside guest output.")
    if niri_client_log_seen and not dms_text:
        report.notes.append("DMS ClientLog extracted from combined session output.")

    # Populate independent 7-stage lifecycle breakdown.
    if niri_started or report.device_kind != "unknown" or probe_bridge_ok or single_frames > 0:
        report.stages.process_start = "ok"
    if report.submit_count > 0 or report.last_ok or single_frames > 0:
        if report.stages.queue_accept == "unverified":
            report.stages.queue_accept = "ok"
    if host_timeline_stall or guest_timeline_stall:
        report.stages.gpu_complete = "fail"
    elif (probe_clear_ok and max_probe >= 1) or (single_exit_ok and single_frames >= 1) or (
        report.perf.frames >= 1 and not report.timeline_stalls
    ):
        report.stages.gpu_complete = "ok"

    if has_present_commit or single_frames > 0:
        report.stages.present_submit = "ok"
    if "wayland_failed" in report.failure_reasons or "presenter_failed" in report.failure_reasons:
        report.stages.present_submit = "fail"

    if layer == "L1":
        if probe_clear_ok and max_probe >= min_frames:
            report.stages.actual_pixels = "ok"
        elif any(r.startswith("probe failed=") for r in report.failure_reasons):
            report.stages.actual_pixels = "fail"
        report.stages.present_submit = "unverified"
    elif layer == "L2":
        if has_single_summary and single_frames >= min_frames and single_distinct >= 2:
            report.stages.actual_pixels = "ok"
        elif report.perf.frames >= min_frames and report.distinct_frames >= 2 and (
            report.perf.flat_frames is None or report.perf.flat_frames < report.perf.frames
        ):
            report.stages.actual_pixels = "ok"
    else:
        if report.frames_verified >= 2 and report.distinct_frames >= 2 and (wayland_mixed or presenter_mixed or report.perf.frames >= 2):
            report.stages.actual_pixels = "ok"
        elif wayland_flat and not wayland_mixed and report.frames_verified >= 2:
            report.stages.actual_pixels = "fail"

    if has_keyboard_ok and has_output_readback_ok:
        report.stages.input_response = "ok"
    elif "clients_or_ipc_failed" in report.failure_reasons or "vulkan_wait_ipc_hang" in report.failure_reasons:
        report.stages.input_response = "fail"

    cleanup_bad = (
        has_session_exit_fail
        or report.perf.exit_cleanup_ok is False
        or (report.perf.leftover_xfer_files is not None and report.perf.leftover_xfer_files > 0)
        or (report.exit_code is not None and report.exit_code != 0)
        or dms_exit_fail
        or bool(report.crash_cues)
    )
    if cleanup_bad:
        report.stages.exit_cleanup = "fail"
    elif (
        (layer == "L1" and probe_exit_ok and (report.exit_code in (None, 0)) and report.perf.exit_cleanup_ok is not False)
        or (layer == "L2" and single_exit_ok and (report.exit_code in (None, 0)) and report.perf.exit_cleanup_ok is not False)
        or (has_session_exit_ok and (report.perf.exit_cleanup_ok is not False))
        or (report.perf.exit_cleanup_ok is True and report.exit_code == 0 and not sigterm_exit)
    ):
        report.stages.exit_cleanup = "ok"

    # Hard fail-closed checks: NO later success marker can override ANY failure.
    if require_hw and report.device_kind in {"cpu", "other"}:
        _add_fail(report, "non_physical_gpu_device")
    if require_hw and layer in ("L3", "L4", "L5", "L6") and report.niri_backend == "cpu_sw":
        _add_fail(report, "niri_software_fallback")
    if require_hw and layer == "L7" and report.dms_backend == "cpu_sw":
        _add_fail(report, "dms_software_fallback")
    if report.failure_reasons:
        report.status = "fail"
        report.notes.append("Fail-closed: " + ", ".join(report.failure_reasons))
        return report

    # Strict per-layer pass gates; missing evidence ALWAYS returns unverified.
    if layer == "L1":
        hw_ok = (not require_hw) or (
            probe_bridge_ok and report.device_kind in {"integrated", "discrete"}
        )
        if probe_clear_ok and max_probe >= min_frames and probe_exit_ok and hw_ok and report.stages.exit_cleanup == "ok":
            report.status = "pass"
        elif max_probe == 0 and not probe_clear_ok and not probe_exit_ok:
            report.status = "unverified"
        else:
            report.status = "unverified" if report.exit_code in (None, 0) else "fail"
    elif layer == "L2":
        hw_ok = (not require_hw) or (report.device_kind in {"integrated", "discrete"})
        mode_ok = report.niri_present_mode in {"wayland_shm", "direct_present"}
        frames_ok = (
            report.frames_verified >= min_frames
            and report.distinct_frames >= 2
            and report.stages.actual_pixels == "ok"
        )
        if hw_ok and mode_ok and frames_ok and report.stages.exit_cleanup == "ok":
            report.status = "pass"
        else:
            report.status = "unverified"
            report.notes.append(
                "L2 requires >=%d frames, >=2 distinct frames, wayland_shm/direct_present, and clean exit." % min_frames
            )
    elif layer == "L3":
        backend_ok = (report.niri_backend == "gpu_hw") if require_hw else (
            report.niri_backend in {"gpu_hw", "cpu_sw"}
        )
        # Note: presenter=readback or presenter=mixed alone WITHOUT >=2 verified distinct frames
        # MUST NOT pass L3.
        frames_ok = (
            report.frames_verified >= 2
            and report.distinct_frames >= 2
            and report.stages.actual_pixels == "ok"
        )
        if (
            backend_ok
            and report.niri_present_mode != "headless"
            and frames_ok
            and has_ipc_ok
            and report.stages.exit_cleanup == "ok"
        ):
            report.status = "pass"
        else:
            report.status = "unverified"
            if presenter_readback and not frames_ok:
                report.notes.append("presenter=readback without verified frame/distinct-pixel count is insufficient.")
            if sigterm_exit and not frames_ok:
                report.notes.append("Session ended on SIGTERM before verifying real first and subsequent frames.")
            if not has_ipc_ok:
                report.notes.append("Missing Niri IPC response evidence.")
    elif layer == "L4":
        backend_ok = (report.niri_backend == "gpu_hw") if require_hw else (
            report.niri_backend in {"gpu_hw", "cpu_sw"}
        )
        frames_ok = (
            report.frames_verified >= 2
            and report.distinct_frames >= 2
            and report.stages.actual_pixels == "ok"
        )
        if (
            backend_ok
            and report.niri_present_mode != "headless"
            and frames_ok
            and has_app_window
            and report.stages.input_response == "ok"
            and report.stages.exit_cleanup == "ok"
        ):
            report.status = "pass"
        else:
            report.status = "unverified"
            if not has_app_window:
                report.notes.append("Missing nested foot terminal window evidence.")
            if report.stages.input_response != "ok":
                report.notes.append("Missing keyboard input + output readback receipt.")
    elif layer == "L5":
        backend_ok = (report.niri_backend == "gpu_hw") if require_hw else (
            report.niri_backend in {"gpu_hw", "cpu_sw"}
        )
        frames_ok = (
            report.frames_verified >= 2
            and report.distinct_frames >= 2
            and report.stages.actual_pixels == "ok"
        )
        if (
            backend_ok
            and report.niri_present_mode != "headless"
            and frames_ok
            and l5_ok
            and report.stages.input_response == "ok"
            and report.stages.exit_cleanup == "ok"
        ):
            report.status = "pass"
        else:
            report.status = "unverified"
            if not l5_ok:
                report.notes.append("Missing bounded 5-10 min L5 checklist (dual terminals, tiling, resize, fullscreen, overview, IME, rotate, 3x return).")
    elif layer == "L6":
        backend_ok = (report.niri_backend == "gpu_hw") if require_hw else (
            report.niri_backend in {"gpu_hw", "cpu_sw"}
        )
        if (
            backend_ok
            and has_dms_bar
            and dms_alive_ok
            and report.stages.input_response == "ok"
            and report.stages.exit_cleanup == "ok"
            and not dms_exit_fail
        ):
            report.status = "pass"
        else:
            report.status = "unverified"
            if not has_dms_bar:
                report.notes.append("Missing dms:bar namespace evidence.")
            if not dms_alive_ok:
                report.notes.append("Missing confirmation that DMS stayed alive.")
            if report.stages.input_response != "ok":
                report.notes.append("Missing DMS input response evidence.")
    elif layer == "L7":
        # Never infer DMS Qt renderer from Niri's Smithay renderer.
        backend_ok = (report.dms_backend == "gpu_hw") if require_hw else (
            report.dms_backend in {"gpu_hw", "cpu_sw"}
        )
        frames_ok = report.frames_verified >= 1
        if (
            backend_ok
            and frames_ok
            and report.stages.input_response == "ok"
            and report.stages.exit_cleanup == "ok"
            and not report.crash_cues
        ):
            report.status = "pass"
        else:
            report.status = "unverified"
            if not backend_ok:
                report.notes.append("Missing independent DMS Qt renderer evidence.")
            if not frames_ok:
                report.notes.append("Missing DMS interactive frame count evidence.")
            if report.stages.input_response != "ok":
                report.notes.append("Missing DMS input response receipt.")
    return report


def build_device_plan(frames: int = 300) -> list[dict]:
    return [
        {
            "layer": "L1",
            "title": LAYER_TITLES["L1"],
            "command": (
                f"ORCHESTELLA_VK_WAYLAND_TRACE=1 ORCHESTELLA_VK_PERF_TRACE=1 "
                f"python3 -I tools/device-validation/gfx_layered_harness.py --run-l1 --frames {frames} "
                f"--active-timeout 45 --stall-timeout 30 --total-timeout 360"
            ),
            "pass_criteria": f"device=integrated|discrete, probe renderer=bridge, clear=ok, texture={frames}, exit=ok (offscreen only, not screen FPS)",
        },
        {
            "layer": "L2",
            "title": LAYER_TITLES["L2"],
            "command": (
                f"ORCHESTELLA_VK_WAYLAND_TRACE=1 ORCHESTELLA_VK_PERF_TRACE=1 "
                f"timeout 240 ./build/gfx-scene/gfx-wayland-scene --single --frames {frames} --width 256 --height 192"
            ),
            "build_command": "bash tools/device-validation/build_gfx_wayland_scene.sh",
            "pass_criteria": f"{frames}+ continuous single-window Wayland frames, distinct>=2, swapchain=wayland|overlay, zero first_fail, clean exit",
        },
        {
            "layer": "L3",
            "title": LAYER_TITLES["L3"],
            "command": (
                "ORCHESTELLA_VK_WAYLAND_TRACE=1 ORCHESTELLA_VK_PERF_TRACE=1 "
                "python3 -I tools/device-validation/niri_dms_session.py --driver --mode niri-only "
                "--duration 15 --run-id l3_solo"
            ),
            "pass_criteria": "Smithay Wayland GLES 3 Zink renderer, real frame 1 + subsequent distinct frame, IPC outputs_ok=1, zero timeline stalls, clean exit",
        },
        {
            "layer": "L4",
            "title": LAYER_TITLES["L4"],
            "command": (
                "ORCHESTELLA_VK_WAYLAND_TRACE=1 ORCHESTELLA_VK_PERF_TRACE=1 "
                "python3 -I tools/device-validation/niri_dms_session.py --driver --mode foot-only "
                "--duration 30 --run-id l4_foot"
            ),
            "pass_criteria": "Niri + 1 foot terminal visible (no DMS required), keyboard input + output readback + frame change verified, clean exit",
        },
        {
            "layer": "L5",
            "title": LAYER_TITLES["L5"],
            "command": (
                "Bounded 5-10 min interactive session (--interactive-guide) after L4 passes; NEVER overnight. "
                "Run: ORCHESTELLA_VK_WAYLAND_TRACE=1 ORCHESTELLA_VK_PERF_TRACE=1 "
                "python3 -I tools/device-validation/niri_dms_session.py --driver --mode foot-only --duration 600 --run-id l5_interactive"
            ),
            "pass_criteria": "L4 prereq passed; dual foot terminals, tiling, resize, fullscreen, overview, IME, rotate, 3x return to terminal, clean teardown",
        },
        {
            "layer": "L6",
            "title": LAYER_TITLES["L6"],
            "command": (
                "ORCHESTELLA_VK_WAYLAND_TRACE=1 ORCHESTELLA_VK_PERF_TRACE=1 "
                "python3 -I tools/device-validation/niri_dms_session.py --driver --mode dms-only "
                "--duration 30 --run-id l6_dms_sw"
            ),
            "pass_criteria": "Niri + software DMS (dms:bar namespace), both processes alive, input verified, zero SIGSEGV/crash, clean exit",
        },
        {
            "layer": "L7",
            "title": LAYER_TITLES["L7"],
            "command": (
                "ORCHESTELLA_VK_WAYLAND_TRACE=1 ORCHESTELLA_VK_PERF_TRACE=1 "
                "python3 -I tools/device-validation/niri_dms_session.py --driver --mode dms-only --qt-gl "
                "--duration 30 --run-id l7_dms_qt"
            ),
            "pass_criteria": "DMS own Qt renderer classified independently (never inferred from Niri), interactive frame + input + clean exit, zero SIGSEGV",
        },
    ]


INTERACTIVE_STEPS = [
    ("0-2 min", "L3/L4", "Start Niri solo (--mode niri-only), confirm real frame 1 + subsequent distinct frame + IPC; then start --mode foot-only, type/readback commands in 1 foot terminal."),
    ("2-5 min", "L5", "Open 2nd foot terminal (Mod+Return), verify dynamic tiling split, resize column width, toggle maximize (Mod+F) & fullscreen (Mod+Shift+F), open/close overview."),
    ("5-7 min", "B3 UX", "Open landscape soft keyboard (Android IME), verify '返回终端' is 1-tap reachable, return to terminal 3 times across rotate portrait<->landscape, dismiss IME."),
    ("7-9 min", "L6/L7", "Check dms:bar visibility/panel/input separately for software DMS (--mode dms-only) vs Qt GL (--mode dms-only --qt-gl). Record Niri and DMS backends separately."),
    ("9-10 min", "Cleanup", "Exit desktop cleanly (Mod+Shift+E), return to terminal, verify rotation restored, zero orphaned niri/dms/foot/uml_vk_host processes and zero leftover xfer_*.bin files."),
]


def _fmt_opt(val: int | float | bool | None) -> str:
    return "untested" if val is None else str(val)


def render_markdown(reports: list[LayerReport]) -> str:
    rows = [
        "# Orchestella R14 L1-L7 图形分层验证报告",
        "",
        "| 层级 | 状态 | Niri 后端 | Niri 呈现 | DMS 后端 | 设备类型 | 帧/异帧 | 退出码 | 失败原因 |",
        "|---|---|---|---|---|---|---:|---:|---|",
    ]
    for r in reports:
        rows.append(
            f"| {r.layer} | {r.status} | {r.niri_backend} | {r.niri_present_mode} | "
            f"{r.dms_backend} | {r.device_kind} | {r.frames_verified}/{r.distinct_frames} | "
            f"{r.exit_code if r.exit_code is not None else '-'} | "
            f"`{', '.join(r.failure_reasons) or '-'}` |"
        )
    rows.extend([
        "",
        "## 分阶段证据",
        "",
        "| 层级 | 进程启动 | 队列接收 | GPU 完成 | 提交显示 | 实际画面 | 输入响应 | 退出清理 |",
        "|---|---|---|---|---|---|---|---|",
    ])
    for r in reports:
        s = r.stages
        rows.append(
            f"| {r.layer} | {s.process_start} | {s.queue_accept} | {s.gpu_complete} | "
            f"{s.present_submit} | {s.actual_pixels} | {s.input_response} | {s.exit_cleanup} |"
        )
    rows.extend([
        "",
        "## 客观性能指标（同窗计数，未采样标记 untested）",
        "",
        "| 层级 | 统计窗 | direct | readback | copies/f | win_rpcs/f | win_bytes/f | qp_n | qp_p50/p95/max(us) | disp_n | disp_p50/p95/max(us) | resizes | PSS(KB) | 清理OK |",
        "|---|---|---:|---:|---:|---:|---:|---:|---|---:|---|---|---:|---|",
    ])
    for r in reports:
        p = r.perf
        qp_str = (
            f"{_fmt_opt(p.queue_present_p50_us)}/{_fmt_opt(p.queue_present_p95_us)}/{_fmt_opt(p.queue_present_max_us)}"
        )
        disp_str = (
            f"{_fmt_opt(p.submit_to_display_p50_us)}/{_fmt_opt(p.submit_to_display_p95_us)}/{_fmt_opt(p.submit_to_display_max_us)}"
        )
        direct_str = _fmt_opt(p.direct_frames) if p.direct_composite_sampled else "untested"
        rows.append(
            f"| {r.layer} | {p.metric_window} | {direct_str} | {p.readback_frames} | "
            f"{_fmt_opt(p.copies_per_frame)} | {_fmt_opt(p.rpcs_per_frame)} | {_fmt_opt(p.bytes_per_frame)} | "
            f"{p.queue_present_samples} | {qp_str} | {p.submit_to_display_samples} | {disp_str} | "
            f"{p.resize_rebuilds} | {_fmt_opt(p.android_pss_kb)} | {_fmt_opt(p.exit_cleanup_ok)} |"
        )
    return "\n".join(rows) + "\n"


def run_command_with_timeouts(
    cmd: list[str],
    *,
    active_progress_timeout_s: float = L1_ACTIVE_PROGRESS_TIMEOUT_S,
    stall_timeout_s: float = L1_STALL_TIMEOUT_S,
    total_timeout_s: float = L1_TOTAL_TIMEOUT_S,
    progress_re: re.Pattern = PROBE_DONE_RE,
    env: dict | None = None,
) -> tuple[int, str, str]:
    """Run cmd with distinct active-progress, stall/no-progress, and total timeouts.

    Returns (exit_code, combined_output, timeout_kind) where timeout_kind is
    'none' | 'stall' | 'active_progress' | 'total'.
    """
    proc = sp.Popen(
        cmd, stdout=sp.PIPE, stderr=sp.PIPE, text=True, errors="replace",
        env=env, start_new_session=(sys.platform != "win32"),
    )
    lines: list[str] = []
    lock = threading.Lock()
    state = {"last_output": time.monotonic(), "last_progress": time.monotonic(), "progress_count": 0}

    def _drain(stream) -> None:
        if stream is None:
            return
        for raw in iter(stream.readline, ""):
            now = time.monotonic()
            with lock:
                lines.append(raw)
                state["last_output"] = now
                if progress_re.search(raw.strip()):
                    state["last_progress"] = now
                    state["progress_count"] += 1

    t_out = threading.Thread(target=_drain, args=(proc.stdout,), daemon=True)
    t_err = threading.Thread(target=_drain, args=(proc.stderr,), daemon=True)
    t_out.start()
    t_err.start()

    start = time.monotonic()
    timeout_kind = "none"
    try:
        while proc.poll() is None:
            now = time.monotonic()
            with lock:
                idle_out = now - state["last_output"]
                idle_prog = now - state["last_progress"]
            if now - start >= total_timeout_s:
                timeout_kind = "total"
                break
            if idle_out >= stall_timeout_s:
                timeout_kind = "stall"
                break
            if idle_prog >= active_progress_timeout_s:
                timeout_kind = "active_progress"
                break
            time.sleep(0.05)
        if timeout_kind != "none":
            try:
                if hasattr(nds, "stop_session") and sys.platform != "win32":
                    nds.stop_session(proc, grace=1)
                else:
                    proc.terminate()
                    try:
                        proc.wait(timeout=2)
                    except sp.TimeoutExpired:
                        proc.kill()
                        proc.wait(timeout=2)
            except OSError:
                pass
        else:
            proc.wait(timeout=5)
    finally:
        t_out.join(timeout=2)
        t_err.join(timeout=2)
        if proc.stdout is not None:
            proc.stdout.close()
        if proc.stderr is not None:
            proc.stderr.close()
    rc = proc.returncode if proc.returncode is not None else -signal.SIGKILL
    if timeout_kind != "none" and rc == 0:
        rc = 124
    return (rc, "".join(lines), timeout_kind)


def run_l1(
    frames: int,
    require_hw: bool,
    active_timeout_s: float = L1_ACTIVE_PROGRESS_TIMEOUT_S,
    stall_timeout_s: float = L1_STALL_TIMEOUT_S,
    total_timeout_s: float = L1_TOTAL_TIMEOUT_S,
) -> int:
    probe = Path(__file__).resolve().with_name("niri_gles_probe.py")
    cmd = [sys.executable, "-I", str(probe), f"--frames={frames}"]
    if require_hw:
        cmd.append("--driver")
    rc, combined, timeout_kind = run_command_with_timeouts(
        cmd,
        active_progress_timeout_s=active_timeout_s,
        stall_timeout_s=stall_timeout_s,
        total_timeout_s=total_timeout_s,
        progress_re=PROBE_DONE_RE,
    )
    report = parse_layer_log(
        "L1", combined, require_hw=require_hw, min_frames=frames, exit_code=rc,
    )
    if timeout_kind != "none":
        report.status = "fail"
        _add_fail(report, f"timeout_{timeout_kind}")
        report.exit_reason = f"timeout:{timeout_kind}"
    print(json.dumps(asdict(report), indent=2, ensure_ascii=False))
    return 0 if rc == 0 and timeout_kind == "none" and report.status == "pass" else 2


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--plan", action="store_true", help="Print L1-L7 device-slot test plan JSON")
    parser.add_argument("--interactive-guide", action="store_true", help="Print bounded 5-10 min interactive verification guide")
    parser.add_argument("--parse-log", type=Path, help="Parse a captured layer log file")
    parser.add_argument("--dms-log", type=Path, help="Optional separate DMS client.log for L6/L7")
    parser.add_argument("--host-log", type=Path, help="Optional separate host stderr log")
    parser.add_argument("--host-metrics", type=Path, help="Optional JSON file with CPU/PSS/RAM/cleanup metrics")
    parser.add_argument("--layer", choices=LAYERS, default="L3", help="Layer identifier for --parse-log")
    parser.add_argument("--run-id", default="", help="Run ID to slice and validate against")
    parser.add_argument("--exit-code", type=int, default=None, help="Explicit process exit code")
    parser.add_argument("--prereq-failed", action="store_true", help="Mark prerequisite layer unsatisfied (returns skipped)")
    parser.add_argument("--allow-software", action="store_true", help="Evaluate software fallback run (never labeled gpu_hw)")
    parser.add_argument("--frames", type=int, default=300, help="Minimum frame threshold for L1/L2")
    parser.add_argument("--active-timeout", type=float, default=L1_ACTIVE_PROGRESS_TIMEOUT_S, help="L1 active-progress timeout (s)")
    parser.add_argument("--stall-timeout", type=float, default=L1_STALL_TIMEOUT_S, help="L1 no-output stall timeout (s)")
    parser.add_argument("--total-timeout", type=float, default=L1_TOTAL_TIMEOUT_S, help="L1 hard total timeout (s)")
    parser.add_argument("--run-l1", action="store_true", help="Run niri_gles_probe.py locally")
    parser.add_argument("--json-out", type=Path, help="Write structured JSON report")
    parser.add_argument("--md-out", type=Path, help="Write Markdown summary table")
    args = parser.parse_args(argv)

    if args.plan:
        print(json.dumps(build_device_plan(args.frames), indent=2, ensure_ascii=False))
        return 0
    if args.interactive_guide:
        for slot, layer, text in INTERACTIVE_STEPS:
            print(f"[{slot}] ({layer}) {text}")
        return 0
    if args.run_l1:
        return run_l1(
            max(1, min(args.frames, 2000)),
            require_hw=not args.allow_software,
            active_timeout_s=max(1.0, args.active_timeout),
            stall_timeout_s=max(1.0, args.stall_timeout),
            total_timeout_s=max(1.0, args.total_timeout),
        )
    if args.parse_log:
        text = args.parse_log.read_text(encoding="utf-8", errors="replace")
        dms_text = args.dms_log.read_text(encoding="utf-8", errors="replace") if args.dms_log else ""
        host_text = args.host_log.read_text(encoding="utf-8", errors="replace") if args.host_log else ""
        metrics = json.loads(args.host_metrics.read_text(encoding="utf-8")) if args.host_metrics else None
        report = parse_layer_log(
            args.layer,
            text,
            dms_text=dms_text,
            host_text=host_text,
            host_metrics=metrics,
            require_hw=not args.allow_software,
            min_frames=args.frames,
            exit_code=args.exit_code,
            run_id=args.run_id,
            prereq_passed=False if args.prereq_failed else None,
        )
        if args.json_out:
            args.json_out.write_text(json.dumps(asdict(report), indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        if args.md_out:
            args.md_out.write_text(render_markdown([report]), encoding="utf-8")
        print(json.dumps(asdict(report), indent=2, ensure_ascii=False))
        return 0 if report.status == "pass" else 1
    parser.error("Choose one of --plan, --interactive-guide, --parse-log, or --run-l1")


if __name__ == "__main__":
    sys.exit(main())
