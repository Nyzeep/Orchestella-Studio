#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Layered graphics validation harness (L1-L7) and objective perf report builder.

Never executes adb, never fakes GPU results, never merges Niri's graphics path
with DMS's Qt graphics path or software rendering with physical GPU, and never
lets later success cues overwrite an earlier failure or missing evidence pass.
"""
import argparse
from dataclasses import asdict, dataclass, field
import hashlib
import io
import json
import os
from pathlib import Path
import re
import secrets
import signal
import subprocess as sp
import sys
import threading
import time
import zipfile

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
    r"qt_gl=(?P<qt_gl>[01])\s+zink_descriptors=(?P<zink>[a-z]+)(?:\s+.*)?$"
)
DMS_META_RE = re.compile(r"^\[dms-meta\]\s+(?P<body>.+)$")
HOST_META_RE = re.compile(r"^\[host-meta\]\s+(?P<body>.+)$")
SESSION_EXIT_RE = re.compile(r"^\[session-exit\]\s+(?P<body>.+)$")
SESSION_IPC_RE = re.compile(r"^\[session-ipc\]\s+(?P<body>.+)$")
SESSION_CLIENT_RE = re.compile(r"^\[session-client\]\s+(?P<body>.+)$")
SMITHAY_WINDOW_RE = re.compile(r"smithay::backend::winit.*Window created.*window\s*=\s*(\d+)")
GFX_SINGLE_OK_RE = re.compile(r"^GFX_SINGLE_OK\s+(\d+)$")
GFX_SINGLE_SUMMARY_RE = re.compile(
    r"^\[gfx-scene\]\s+mode=single\s+frames=(?P<frames>\d+)\s+distinct=(?P<distinct>\d+)"
    r"(?:\s+width=(?P<width>\d+)\s+height=(?P<height>\d+))?"
    r"(?:\s+pattern=(?P<pattern>[a-z0-9_]+))?"
    r"(?:\s+elapsed_ms=(?P<elapsed>\d+))?\s+exit=(?P<exit>[a-z0-9_]+)(?:\s+.*)?$"
)
GFX_SINGLE_FRAME_RE = re.compile(r"^\[gfx-scene\]\s+mode=single\s+frame=(\d+)\s+distinct=(\d+)$")
GFX_SCENE_WINDOW_RE = re.compile(r"^\[gfx-scene\]\s+window\s+(?P<body>.+)$")
GFX_SCENE_DENOMS_RE = re.compile(r"^\[gfx-scene\]\s+denoms\s+(?P<body>.+)$")
GFX_SCENE_LATENCY_RE = re.compile(r"^\[gfx-scene\]\s+latency\s+(?P<body>.+)$")
DISPLAY_SAMPLE_RE = re.compile(r"^\[display-sample\]\s+(?P<body>.+)$")
WSI_STATS_RE = re.compile(r"^\[uml-vk\]\s+wsi_stats\s+(?P<body>.+)$")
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
    r"return_term_count=(?P<ret>\d+) duration_s=(?P<duration>\d+)$"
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
    r"flat=(?P<flat>\d+) same=(?P<same>\d+) resizes=(?P<resizes>\d+)(?:\s+.*)?$"
)
HOST_FIRST_FAIL_RE = re.compile(
    r"^\[uml-vk-host\] first_fail op=(?P<op>[a-z0-9_]+) stage=(?P<stage>[a-z0-9_]+) "
    r"seq=(?P<seq>\d+) detail=(?P<detail>\d+) vr=(?P<vr>-?\d+)(?:\s+.*)?$"
)
HOST_LAST_OK_RE = re.compile(
    r"^\[uml-vk-host\] last_ok seq=(?P<seq>\d+) sig=(?P<sig>\d+) cmds=(?P<cmds>\d+) "
    r"reason=(?P<reason>[a-z0-9_]+) vr=(?P<vr>-?\d+) spirv_pack=(?P<spirv_pack>\d+)(?:\s+.*)?$"
)
HOST_CMD_FAIL_RE = re.compile(
    r"^\[uml-vk-host\] cmd_replay_fail cmd_op=(?P<cmd_op>\d+) off=(?P<off>\d+) "
    r"len=(?P<len>\d+) vr=(?P<vr>-?\d+)(?:\s+.*)?$"
)
HOST_TIMELINE_TIMEOUT_RE = re.compile(
    r"^\[uml-vk-host\] timeline_timeout target=(?P<target>\d+) current=(?P<current>\d+|err:-?\d+) "
    r"count=(?P<count>\d+)(?:\s+waited_ms=(?P<waited_ms>\d+))?(?:\s+.*)?$"
)
HOST_FENCE_TIMEOUT_RE = re.compile(
    r"^\[uml-vk-host\] fence_timeout count=(?P<count>\d+)(?:\s+waited_ms=(?P<waited_ms>\d+))?(?:\s+.*)?$"
)
HOST_BINARY_RE = re.compile(
    r"^\[uml-vk-host\] binary sha256=(?P<sha>[0-9a-f]{64}|unknown) "
    r"size=(?P<size>\d+) transport=(?P<transport>[a-z0-9_]+)(?P<extra>(?:\s+.*)?)$"
)
HOST_DEV_TRACE_RE = re.compile(r"^\[uml-vk-host\] dev_trace (?P<body>.+)$")
HOST_SUBMIT_CMDS_RE = re.compile(r"^\[uml-vk-host\] submit_cmds (?P<body>.+)$")
HOST_DRAW_CAP_RE = re.compile(r"^\[uml-vk-host\] draw_cap_applied (?P<body>.+)$")
HOST_DESTROY_ABANDONED_RE = re.compile(r"^\[uml-vk-host\] destroy_device_(?:abandoned|quarantine) (?P<body>.+)$")
PROBE_DONE_RE = re.compile(r"^probe texture=(?P<count>\d+)$")
PROBE_ELAPSED_RE = re.compile(r"^probe elapsed_ms=(?P<ms>\d+)$")
SUBMIT_OK_RE = re.compile(r"^\[uml-vk\] submit=(?:legacy|sync2) timeline=[01] result=(?P<vr>-?\d+)$")
TIMELINE_RE = re.compile(
    r"^\[uml-vk\] timeline target=(?P<target>\d+) current=(?P<current>\d+) "
    r"(?:sem=\d+ dev=\d+@g\d+ )?count=(?P<count>\d+)$"
)
DMS_BAR_RE = re.compile(r"(?:namespace[=:]\s*[\"']?dms:bar[\"']?|\bdms:bar\b)")
DMS_DIAG_RE = re.compile(
    r"^\[dms-diag\]\s+exit_rc=(?P<rc>-?\d+|None)\s+signal=(?P<sig>[A-Z0-9a-z]+)\s+"
    r"crashed=(?P<crashed>[01])"
)
L1_ACTIVE_PROGRESS_TIMEOUT_S = 45.0
L1_STALL_TIMEOUT_S = 30.0
L1_TOTAL_TIMEOUT_S = 360.0


R15_ANOMALY_COLORS: dict[str, tuple[int, int, int]] = {
    "2626ff": (0x26, 0x26, 0xFF),
    "132613": (0x13, 0x26, 0x13),
    "a626a6": (0xA6, 0x26, 0xA6),
    "dc5cdc": (0xDC, 0x5C, 0xDC),
    "dcefdc": (0xDC, 0xEF, 0xDC),
    "bf40bf": (0xBF, 0x40, 0xBF),
    "36267e": (0x36, 0x26, 0x7E),
    "f5e53e": (0xF5, 0xE5, 0x3E),
}

# Fixed pre-run visual oracle thresholds (never weaken to pass bad output).
ORACLE_THRESHOLDS: dict[str, float | int] = {
    "black_window_max_luma": 4,
    "max_gray_region_chroma_px": 0,
    "min_shadow_distinct_levels": 4,
    "max_flat_shadow_ratio": 0.90,
    "periodic_stride_px": 16,
    "min_periodic_anomaly_hits": 4,
}


@dataclass
class VisualOracleResult:
    passed: bool
    failures: list[str] = field(default_factory=list)
    chroma_pixels: int = 0
    r15_color_hits: dict[str, int] = field(default_factory=dict)
    first_anomaly_xy: tuple[int, int] | None = None
    distinct_shadow_levels: int = 0
    flat_shadow_ratio: float = 0.0
    periodic_16px_hits: int = 0
    mean_luma: float = 0.0
    max_luma: int = 0


def _region_spans(regions: list[tuple[int, int, int, int]]):
    """Yield disjoint half-open runs in raster order with O(rectangles) storage."""
    if not regions:
        return
    ordered = sorted(regions)
    for y in range(min(r[1] for r in ordered), max(r[3] for r in ordered)):
        right = 0
        for x0, y0, x1, y1 in ordered:
            if y0 <= y < y1 and x1 > right:
                yield y, max(x0, right), x1
                right = x1


def evaluate_visual_oracle(
    width: int,
    height: int,
    rgb_pixels: list[tuple[int, int, int]] | bytes | bytearray,
    *,
    gray_regions: list[tuple[int, int, int, int]] | None = None,
    shadow_regions: list[tuple[int, int, int, int]] | None = None,
    reference_shadow_levels: int | None = None,
    prev_hash: str = "",
    current_hash: str = "",
    require_pixel_change: bool = False,
    expected_window_id: str = "",
    observed_window_id: str = "",
    run_id: str = "",
    seen_run_ids: set[str] | None = None,
    log_truncated: bool = False,
    cleanup_ok: bool | None = None,
) -> VisualOracleResult:
    """Deterministic pattern + gray-shadow region oracle using fixed pre-run thresholds."""
    failures: list[str] = []
    if expected_window_id and observed_window_id != expected_window_id:
        failures.append("wrong_window")
    if run_id and seen_run_ids is not None and run_id in seen_run_ids:
        failures.append("duplicate_run_id")
    if log_truncated:
        failures.append("truncated_log")
    if cleanup_ok is False:
        failures.append("cleanup_failure")
    if require_pixel_change:
        if not prev_hash or not current_hash:
            failures.append("missing_frame_hash")
        elif prev_hash == current_hash:
            failures.append("stale_content")

    total = width * height
    if width <= 0 or height <= 0 or total <= 0:
        failures.append("invalid_frame_dimensions")
        return VisualOracleResult(passed=False, failures=failures)

    def _px(x: int, y: int) -> tuple[int, int, int]:
        idx = y * width + x
        if isinstance(rgb_pixels, (bytes, bytearray)):
            off = idx * 3
            return (rgb_pixels[off], rgb_pixels[off + 1], rgb_pixels[off + 2])
        return rgb_pixels[idx]

    need_len = total * 3 if isinstance(rgb_pixels, (bytes, bytearray)) else total
    if len(rgb_pixels) < need_len:
        failures.append("truncated_frame_buffer")
        return VisualOracleResult(passed=False, failures=failures)

    r15_lookup = {rgb: name for name, rgb in R15_ANOMALY_COLORS.items()}
    r15_hits: dict[str, int] = {}
    chroma_count = 0
    first_xy: tuple[int, int] | None = None
    luma_sum = 0
    max_luma = 0
    periodic_hits = 0

    for y in range(height):
        for x in range(width):
            r, g, b = _px(x, y)
            luma = max(r, g, b)
            luma_sum += luma
            if luma > max_luma:
                max_luma = luma
            rgb = (r, g, b)
            name = r15_lookup.get(rgb)
            if name is not None:
                r15_hits[name] = r15_hits.get(name, 0) + 1
                if first_xy is None:
                    first_xy = (x, y)
                if (x % int(ORACLE_THRESHOLDS["periodic_stride_px"])) == 0:
                    periodic_hits += 1

    mean_luma = luma_sum / float(total)
    if (
        mean_luma <= float(ORACLE_THRESHOLDS["black_window_max_luma"])
        and max_luma <= int(ORACLE_THRESHOLDS["black_window_max_luma"])
    ):
        failures.append("black_window")

    if r15_hits:
        failures.append("r15_chroma_block")
    if periodic_hits >= int(ORACLE_THRESHOLDS["min_periodic_anomaly_hits"]):
        failures.append("periodic_16px_stripe")

    def validated(regions):
        valid = []
        for rect in regions or []:
            if (not isinstance(rect, (tuple, list)) or len(rect) != 4
                    or not all(type(v) is int for v in rect)
                    or not (0 <= rect[0] < rect[2] <= width and 0 <= rect[1] < rect[3] <= height)):
                failures.append("invalid_gray_region")
                continue
            valid.append(tuple(rect))
        return valid

    # A shadow may also be part of the full gray frame. Each pixel votes once
    # in the combined chroma count and once in the shadow-only histogram.
    shadows = validated(shadow_regions)
    for y, left, right in _region_spans(validated(gray_regions) + shadows):
        for x in range(left, right):
            r, g, b = _px(x, y)
            if r != g or g != b:
                chroma_count += 1
                if first_xy is None:
                    first_xy = (x, y)
    if chroma_count > int(ORACLE_THRESHOLDS["max_gray_region_chroma_px"]):
        failures.append("unexpected_chroma")

    distinct_shadow = 0
    flat_ratio = 0.0
    if shadow_regions:
        counts: dict[int, int] = {}
        scount = 0
        for y, left, right in _region_spans(shadows):
            for x in range(left, right):
                r, g, b = _px(x, y)
                # Chroma corruption cannot masquerade as a smooth gray gradient.
                if r == g == b:
                    counts[r] = counts.get(r, 0) + 1
                    scount += 1
        if scount == 0:
            failures.append("flat_shadow_missing_gradient")
        else:
            distinct_shadow = len(counts)
            flat_ratio = max(counts.values()) / float(scount)
            min_levels = int(ORACLE_THRESHOLDS["min_shadow_distinct_levels"])
            if reference_shadow_levels is not None:
                min_levels = max(min_levels, reference_shadow_levels)
            if (
                distinct_shadow < min_levels
                and flat_ratio >= float(ORACLE_THRESHOLDS["max_flat_shadow_ratio"])
            ):
                failures.append("flat_shadow_missing_gradient")

    return VisualOracleResult(
        passed=not failures,
        failures=failures,
        chroma_pixels=chroma_count,
        r15_color_hits=r15_hits,
        first_anomaly_xy=first_xy,
        distinct_shadow_levels=distinct_shadow,
        flat_shadow_ratio=round(flat_ratio, 4),
        periodic_16px_hits=periodic_hits,
        mean_luma=round(mean_luma, 3),
        max_luma=max_luma,
    )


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
    submitted_frames: int | None = None
    released_buffers: int | None = None
    readback_verified_frames: int | None = None
    readback_distinct_frames: int | None = None
    frame_callbacks: int | None = None
    queue_accepted: int | None = None
    gpu_completed: int | None = None
    callback_latency_samples: int | None = None
    callback_latency_p50_us: int | None = None
    callback_latency_p95_us: int | None = None
    callback_latency_max_us: int | None = None
    scene_queue_present_samples: int | None = None
    scene_queue_present_p50_us: int | None = None
    scene_queue_present_p95_us: int | None = None
    scene_queue_present_max_us: int | None = None
    scene_acquire_p95_us: int | None = None
    scene_gpu_p95_us: int | None = None
    display_pixel_samples: int | None = None
    display_distinct_samples: int | None = None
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
    submit_latency_p95_us: int | None = None
    release_latency_p95_us: int | None = None
    outer_output_latency_p95_us: int | None = None
    android_screen_latency_p95_us: int | None = None
    slow_presents: int | None = None
    max_present_submit_us: int | None = None
    max_present_fence_us: int | None = None
    max_present_read_us: int | None = None
    max_present_wl_us: int | None = None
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
    session_mode: str = ""
    window_id: str = ""
    window_role: str = ""
    window_mapped: bool | None = None
    window_output_entered: bool | None = None
    presenter_surface: str = ""
    presenter_diagnostics: list[dict] = field(default_factory=list)
    visual_samples: list[dict] = field(default_factory=list)
    window_visible: bool | None = None
    dms_frames_verified: int | None = None
    dms_input_ok: bool | None = None
    dms_exit_code: int | None = None
    ipc_listening: bool = False
    ipc_response_ok: bool = False
    exit_code: int | None = None
    outer_exit_code: int | None = None
    compositor_exit_code: int | None = None
    client_exit_code: int | None = None
    host_exit_code: int | None = None
    child_exit_codes: dict[str, int] = field(default_factory=dict)
    session_exit_reason: str = ""
    session_exit_code: int | None = None
    log_rc_exit_code: int | None = None
    exit_code_sources: dict[str, int] = field(default_factory=dict)
    exit_reason: str = ""
    elapsed_ms: int | None = None
    frames_verified: int = 0
    distinct_frames: int = 0
    submit_count: int = 0
    last_ok: str = ""
    first_fail: str = ""
    host_last_ok: str = ""
    host_first_fail: str = ""
    host_cmd_fail: str = ""
    host_binary_sha256: str = ""
    host_binary_meta: str = ""
    host_dev_trace: str = ""
    raw_probe_lines: list[str] = field(default_factory=list)
    timeline_stalls: list[str] = field(default_factory=list)
    crash_cues: list[str] = field(default_factory=list)
    failure_reasons: list[str] = field(default_factory=list)
    stages: StageBreakdown = field(default_factory=StageBreakdown)
    signals: dict[str, str] = field(default_factory=lambda: {
        "process_running": "unverified",
        "window_mapped": "unverified",
        "pixels_changed": "unverified",
        "visual_matches_expectation": "unverified",
        "input_echoed": "unverified",
        "exit_reaped": "unverified",
    })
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


def _extract_run_slice(text: str, run_id: str) -> tuple[str, str, str]:
    """Accept a bare stream or one uniquely delimited run, never a stale fallback."""
    lines = text.splitlines()
    active = None
    sections = []
    for i, line in enumerate(lines):
        if start := SECTION_START_RE.fullmatch(line.strip()):
            if active is not None:
                return "", "", "stale_log_mixed_sections"
            active = (start[1], i + 1)
        elif end := SECTION_END_RE.fullmatch(line.strip()):
            if active is None or active[0] != end[1]:
                return "", "", "section_end_mismatch"
            if not run_id or active[0] == run_id:
                sections.append((*active, i))
            active = None
    if active is not None:
        return "", "", "section_incomplete"
    if not sections and not any(SECTION_START_RE.fullmatch(line.strip()) for line in lines):
        return text, "", ""
    if len(sections) != 1:
        return "", "", "section_not_found" if not sections else "stale_log_mixed_sections"
    name, begin, end = sections[0]
    return "\n".join(lines[begin:end]), name, ""


def _parse_kv_fields(body: str) -> dict[str, str]:
    fields: dict[str, str] = {}
    for tok in body.split():
        if "=" in tok:
            k, v = tok.split("=", 1)
            if k:
                fields[k] = v
    return fields


def _parse_opt_int(raw: str | None) -> int | None:
    if raw is None or raw in ("", "null", "none", "None", "na", "untested"):
        return None
    try:
        return int(raw)
    except ValueError:
        return None


def _extract_embedded_l1_json(text: str) -> tuple[dict | None, str]:
    """Remove only the decoded object. Bracket-prefixed wrapper lines include errors."""
    decoder = json.JSONDecoder()
    pos = 0
    while True:
        idx = text.find("{", pos)
        if idx < 0:
            return None, text
        try:
            obj, end = decoder.raw_decode(text, idx)
        except json.JSONDecodeError:
            pos = idx + 1
            continue
        if isinstance(obj, dict) and obj.get("layer") == "L1":
            return obj, text[:idx] + "\n" + text[end:]
        pos = max(idx + 1, end)


RUN_ID_INLINE_RE = re.compile(r"\brun_id=([A-Za-z0-9._-]+)")
WINDOW_ID_INLINE_RE = re.compile(r"\bwindow_id=([A-Za-z0-9._-]+)")


def _extract_channel_identity(text: str) -> tuple[set[str], set[str]]:
    """Return (run_ids, window_ids) declared inside an auxiliary log channel."""
    run_ids: set[str] = set()
    window_ids: set[str] = set()
    for raw in text.splitlines():
        _, line = normalize_line(raw)
        if not line:
            continue
        if (mr := SESSION_META_RE.fullmatch(line)) is not None:
            run_ids.add(mr.group("run_id"))
        elif (dm := DMS_META_RE.fullmatch(line)) is not None:
            kv = _parse_kv_fields(dm.group("body"))
            if kv.get("run_id"):
                run_ids.add(kv["run_id"])
            if kv.get("window_id"):
                window_ids.add(kv["window_id"])
        elif (hm := HOST_META_RE.fullmatch(line)) is not None:
            kv = _parse_kv_fields(hm.group("body"))
            if kv.get("run_id"):
                run_ids.add(kv["run_id"])
            if kv.get("window_id"):
                window_ids.add(kv["window_id"])
        elif (sm := SECTION_START_RE.fullmatch(line)) is not None:
            run_ids.add(sm.group(1))
        elif (sem := SESSION_EXIT_RE.fullmatch(line)) is not None:
            kv = _parse_kv_fields(sem.group("body"))
            if kv.get("run_id"):
                run_ids.add(kv["run_id"])
        elif (ds := DISPLAY_SAMPLE_RE.fullmatch(line)) is not None:
            kv = _parse_kv_fields(ds.group("body"))
            if kv.get("run_id"):
                run_ids.add(kv["run_id"])
            if kv.get("window_id"):
                window_ids.add(kv["window_id"])
        for m in RUN_ID_INLINE_RE.finditer(line):
            if m.group(1) not in ("none", "unset"):
                run_ids.add(m.group(1))
        for m in WINDOW_ID_INLINE_RE.finditer(line):
            if m.group(1) not in ("none", "unset"):
                window_ids.add(m.group(1))
        if (wm := SMITHAY_WINDOW_RE.search(line)) is not None:
            window_ids.add(wm.group(1))
    return (run_ids, window_ids)


def _classify_exit_code_reason(rc: int) -> str:
    if rc == 124:
        return "outer_timeout"
    if rc == 130:
        return "outer_sigint"
    if rc == 137:
        return "outer_sigkill"
    if rc == 143:
        return "outer_sigterm"
    if rc < 0:
        return f"signal_{-rc}"
    if rc > 128:
        return f"signal_{rc - 128}"
    return f"nonzero_exit_{rc}"


def _add_fail(report: LayerReport, reason: str) -> None:
    if reason not in report.failure_reasons:
        report.failure_reasons.append(reason)


def _verified_samples(report: LayerReport, screenshots: object) -> None:
    """Count distinct crops, not self-reported totals or unrelated screen changes."""
    if not isinstance(screenshots, list):
        return
    hashes = []
    for index, shot in enumerate(screenshots):
        if not isinstance(shot, dict):
            _add_fail(report, f"screenshot_{index}_invalid")
            continue
        for field in ("run_id", "window_id"):
            if not shot.get(field):
                _add_fail(report, f"screenshot_{index}_missing_{field}")
            elif shot[field] != getattr(report, field):
                _add_fail(report, f"screenshot_{field}_mismatch")
        digest = shot.get("pixel_sha256")
        if (shot.get("verified") is True and shot.get("run_id") == report.run_id
                and shot.get("window_id") == report.window_id and isinstance(digest, str)
                and re.fullmatch(r"[0-9a-f]{64}", digest)):
            hashes.append(digest)
    if hashes:
        report.perf.display_pixel_samples = len(hashes)
        report.perf.display_distinct_samples = len(set(hashes))


def _grid_digest(rgb, width, height):
    # Match niri_shm_present.c at the full Winit target, including the outer edges.
    value = 0xcbf29ce4_84222325  # FNV-1a 64-bit offset basis
    for y in range(32):
        for x in range(32):
            i = 3 * ((y * height // 32) * width + x * width // 32)
            value = ((value ^ int.from_bytes(rgb[i:i + 3], "big")) * 1099511628211) & ((1 << 64) - 1)
    return f"{value:016x}"


def _read_outer_frame(archive, shot):
    from PIL import Image
    name = shot["file"]
    info = archive.getinfo(name)
    label = archive.getinfo(name[:-4] + ".windows")
    if info.file_size > 32 * 1024 * 1024 or label.file_size > 1024:
        raise ValueError("oversized_sample")
    if archive.read(label).strip() != b"niri: niri":
        raise ValueError("wrong_window")
    blob = archive.read(info)
    if hashlib.sha256(blob).hexdigest() != shot.get("png_sha256"):
        raise ValueError("png_digest_mismatch")
    with Image.open(io.BytesIO(blob), formats=["PNG"]) as im:
        w, h = im.width - 2, im.height - 28
        if not (64 <= w <= 4096 and 64 <= h <= 4096):
            raise ValueError("invalid_frame_dimensions")
        crop = shot["crop"]
        if not (isinstance(crop, list) and len(crop) == 4 and all(type(v) is int for v in crop)
                and 0 <= crop[0] < crop[2] <= im.width and 0 <= crop[1] < crop[3] <= im.height):
            raise ValueError("invalid_sample_crop")
        image = im.convert("RGB")
        if hashlib.sha256(image.crop(crop).tobytes()).hexdigest() != shot.get("pixel_sha256"):
            raise ValueError("crop_digest_mismatch")
        # labwc's one-pixel frame and 27-pixel title bar are outside the client.
        # The legacy manifest crop omits damaged edges, so never score that crop.
        return w, h, image.crop((1, 27, w + 1, h + 27)).tobytes()


def _verify_outer_frames(report, shots, archive_path, commits):
    phases = ("initial.png", "overview.png", "returned.png") if report.layer == "L3" else (
        "initial.png", "math.png")
    if not isinstance(shots, list) or not all(isinstance(s, dict) for s in shots):
        return "unverified"
    if tuple(s.get("file") for s in shots) != phases:
        return "unverified"
    previous, last_seq = "", 0
    failed = False
    try:
        with zipfile.ZipFile(archive_path) as archive:
            if len(set(archive.namelist())) != len(archive.namelist()):
                raise ValueError("duplicate_sample")
            for shot in shots:
                if (shot.get("verified") is not True or shot.get("run_id") != report.run_id
                        or shot.get("window_id") != report.window_id):
                    raise ValueError("unbound_sample")
                w, h, rgb = _read_outer_frame(archive, shot)
                digest = hashlib.sha256(rgb).hexdigest()
                grid = _grid_digest(rgb, w, h)
                seq = next((int(i) for i, entry in commits.items()
                            if int(i) > last_seq and entry == (w, h, grid)), None)
                overview = shot["file"] == "overview.png"
                edge = (h * 3 + 2) // 4
                result = evaluate_visual_oracle(
                    w, h, rgb, gray_regions=[(0, 0, w, h)] if report.layer == "L3" else None,
                    shadow_regions=[(w * 3 // 8, edge, w * 5 // 8, edge + min(24, h // 4))]
                    if overview else None, prev_hash=previous, current_hash=digest,
                    require_pixel_change=bool(previous))
                if report.layer == "L3":
                    # Fixed solo profile. Allow two levels of quantization at interior probes.
                    for x, expected in ((w // 8, 38 if overview else 64), (w // 2, 64),
                                        (7 * w // 8, 38 if overview else 64)):
                        off = 3 * ((h // 2) * w + x)
                        if abs(rgb[off] - expected) > 2:
                            result.failures.append("wrong_solo_pattern")
                            break
                if commits and seq is None:
                    result.failures.append("presenter_sample_mismatch")
                for reason in result.failures:
                    _add_fail(report, reason)
                result.passed = not result.failures
                failed |= not result.passed
                report.visual_samples.append(dict(file=shot["file"], width=w, height=h,
                    seq=seq, grid=grid, sha256=digest, **asdict(result)))
                previous, last_seq = digest, seq or last_seq
    except ImportError:
        report.notes.append("Install Pillow on the offline analyzer to verify PNG samples.")
        return "unverified"
    except (KeyError, OSError, TypeError, ValueError, RuntimeError, zipfile.BadZipFile) as exc:
        reason = str(exc) if isinstance(exc, ValueError) else ""
        _add_fail(report, reason if reason in {"wrong_window", "png_digest_mismatch",
                  "crop_digest_mismatch", "duplicate_sample", "unbound_sample"} else "invalid_sample_archive")
        return "fail"
    return "fail" if failed else "ok"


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
    sample_archive: Path | None = None,
) -> LayerReport:
    if layer not in LAYERS:
        raise ValueError(f"Unknown layer: {layer}")

    scoped_text, section_id, section_error = _extract_run_slice(text, run_id)
    run_id = run_id or section_id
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
        outer_exit_code=exit_code,
    )
    if exit_code is not None:
        report.exit_code_sources["outer"] = exit_code

    if section_error:
        _add_fail(report, section_error)

    max_probe = 0
    probe_clear_ok = False
    probe_bridge_ok = False
    probe_exit_ok = False
    probe_elapsed_ms: int | None = None
    seen_run_ids: set[str] = set()
    seen_windows: set[str] = set()
    session_metadata = set()
    auxiliary_bound = True
    last_texture = None
    seen_session_modes: set[str] = set()
    overlay_active = report.niri_present_mode == "direct_present"
    wayland_mixed = False
    wayland_flat = False
    presenter_mixed = False
    presenter_flat = False
    presenter_readback = False
    target_commits = {}
    target_geometry = {}
    scene_buffers = {}
    release_times = {}
    visual = "unverified"
    target_callbacks = set()
    has_single_summary = False
    single_exit_ok = False
    single_frames = 0
    single_distinct = 0
    scene_window_acked = False
    scene_identity = False
    scene_denoms_ok = None
    scene_readback_verified: int | None = None
    scene_readback_distinct: int | None = None
    scene_readback_mismatch = 0
    scene_present_submitted: int | None = None
    scene_frame_callbacks: int | None = None
    has_app_window = False
    has_dms_bar = False
    has_ipc_response = False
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
    seen_log_rcs: list[int] = []
    seen_session_rcs: list[int] = []
    display_sample_entries: list[tuple[str, str, int, int]] = []  # (run_id, window_id, samples, distinct)

    def _scan_crash(source_tag: str, line: str, *, force_dms: bool = False) -> None:
        if CRASH_RE.search(line):
            cue = f"{source_tag}: {line[:180]}"
            if cue not in report.crash_cues:
                report.crash_cues.append(cue)
            if force_dms or source_tag == "clientlog":
                _add_fail(report, "dms_crash")
            else:
                _add_fail(report, "process_crash")

    def _scan_main_lines(lines_iter, *, is_host_stream: bool = False) -> None:
        nonlocal max_probe, probe_clear_ok, probe_bridge_ok, probe_exit_ok, probe_elapsed_ms, last_texture
        nonlocal overlay_active, wayland_mixed, wayland_flat, presenter_mixed, presenter_flat
        nonlocal presenter_readback, has_single_summary, single_exit_ok, single_frames, single_distinct
        nonlocal scene_window_acked, scene_identity, scene_denoms_ok, scene_readback_verified, scene_readback_distinct
        nonlocal scene_readback_mismatch, scene_present_submitted, scene_frame_callbacks
        nonlocal has_app_window, has_dms_bar, has_ipc_response, has_keyboard_ok, has_output_readback_ok
        nonlocal has_session_exit_ok, has_session_exit_fail, sigterm_exit, l5_ok
        nonlocal has_mixed_host_lines, host_timeline_stall, guest_timeline_stall
        nonlocal dms_alive_ok, dms_exit_fail, niri_started, has_present_commit, niri_client_log_seen

        for raw in lines_iter:
            source_tag, line = normalize_line(raw)
            if not line:
                continue
            if source_tag == "clientlog" and not is_host_stream:
                niri_client_log_seen = True
                _scan_crash(source_tag, line, force_dms=True)
                if (mr := SESSION_META_RE.fullmatch(line)) is not None:
                    seen_run_ids.add(mr.group("run_id"))
                    if not report.run_id:
                        report.run_id = mr.group("run_id")
                    seen_session_modes.add(mr.group("mode"))
                if DMS_BAR_RE.search(line):
                    has_dms_bar = True
                if (clim := SESSION_CLIENT_RE.fullmatch(line)) is not None:
                    body = clim.group("body")
                    if "dms_alive=1" in body:
                        dms_alive_ok = True
                    if "dms_alive=0" in body:
                        dms_exit_fail = True
                        _add_fail(report, "dms_exited")
                if not SESSION_CLIENT_RE.fullmatch(line):
                    continue
            _scan_crash(source_tag if not is_host_stream else "host", line, force_dms=False)

            if line.startswith(("[uml-vk]", "[uml-vk-host]")) and re.search(r"\b(?:result|vr|fail_vr)=-4\b", line):
                _add_fail(report, "device_lost")
            if line.startswith(("[uml-vk-host] isolated_exit ", "[uml-vk-host] session_quarantined_devs ")):
                _add_fail(report, "host_isolated_exit")
                has_session_exit_fail = True
            if line.startswith("[uml-vk-host] exit_rc=") or (is_host_stream and line.startswith("host_rc=")):
                hrc = _parse_opt_int(line.partition("=")[2].partition(" ")[0])
                if hrc is None or report.host_exit_code not in (None, hrc):
                    _add_fail(report, "invalid_host_exit")
                    has_session_exit_fail = True
                else:
                    report.host_exit_code = hrc
                    report.exit_code_sources["host"] = hrc
                    if hrc != 0:
                        _add_fail(report, f"host_exit_{hrc}")
            if line.startswith("GFX_FAIL_"):
                _add_fail(report, "scene_failure")
            if (mr := SESSION_META_RE.fullmatch(line)) is not None:
                if not is_host_stream:
                    session_metadata.add((mr["run_id"], mr["mode"], mr["driver"], mr["qt_gl"], mr["zink"]))
                    seen_run_ids.add(mr.group("run_id"))
                    if not report.run_id:
                        report.run_id = mr.group("run_id")
                    seen_session_modes.add(mr.group("mode"))
                    if not report.session_mode:
                        report.session_mode = mr.group("mode")
                continue
            if (rcm := RUN_RC_RE.fullmatch(line)) is not None and not is_host_stream:
                rc_val = int(rcm.group(1))
                seen_log_rcs.append(rc_val)
                report.log_rc_exit_code = report.log_rc_exit_code or rc_val
                report.exit_code_sources["log_rc"] = report.log_rc_exit_code
                continue
            if (sem := SESSION_EXIT_RE.fullmatch(line)) is not None and not is_host_stream:
                kv = _parse_kv_fields(sem.group("body"))
                rc_val = _parse_opt_int(kv.get("rc"))
                if rc_val is None:
                    _add_fail(report, "session_exit_malformed")
                    has_session_exit_fail = True
                    continue
                if kv.get("run_id"):
                    seen_run_ids.add(kv["run_id"])
                    if not report.run_id:
                        report.run_id = kv["run_id"]
                if kv.get("mode"):
                    seen_session_modes.add(kv["mode"])
                    if not report.session_mode:
                        report.session_mode = kv["mode"]
                seen_session_rcs.append(rc_val)
                report.session_exit_code = report.session_exit_code or rc_val
                report.exit_code_sources["session_exit"] = report.session_exit_code
                cleanup_ok = kv.get("exit_cleanup_ok") in ("1", "true")
                group_gone = kv.get("group_gone")
                reason = kv.get("reason", "")
                report.session_exit_reason = reason
                report.client_exit_code = _parse_opt_int(kv.get("client_rc"))
                report.compositor_exit_code = _parse_opt_int(kv.get("proc_rc"))
                if "client_rc" in kv and report.client_exit_code != 0:
                    _add_fail(report, f"client_exit_{report.client_exit_code}")
                    cleanup_ok = False
                if "proc_rc" in kv and report.compositor_exit_code != 0 and not (
                    report.compositor_exit_code in (-15, 143) and reason == "duration_completed"
                    and group_gone == "1" and report.client_exit_code == 0
                ):
                    _add_fail(report, f"compositor_exit_{report.compositor_exit_code}")
                    cleanup_ok = False
                if reason and not report.exit_reason:
                    report.exit_reason = reason
                if group_gone == "0":
                    cleanup_ok = False
                    _add_fail(report, "process_group_leftover")
                if reason in (
                    "duration_backstop_timeout",
                    "duration_marker_missing",
                    "duration_marker_invalid",
                    "duration_marker_unreadable",
                    "compositor_exited_before_duration",
                    "forced_group_kill",
                    "process_group_leftover",
                    "session_error",
                    "dms_crash",
                ):
                    _add_fail(report, f"session_exit_{reason}")
                    cleanup_ok = False
                if cleanup_ok and rc_val == 0:
                    has_session_exit_ok = True
                else:
                    has_session_exit_fail = True
                    if rc_val != 0:
                        _add_fail(report, f"exit_code_{rc_val}")
                    if not cleanup_ok:
                        _add_fail(report, "exit_cleanup_failed")
                continue
            if (ipcm := SESSION_IPC_RE.fullmatch(line)) is not None and not is_host_stream:
                kv = _parse_kv_fields(ipcm.group("body"))
                out_ok = kv.get("outputs_ok")
                req_ok = kv.get("ok")
                count = _parse_opt_int(kv.get("count"))
                if out_ok == "0" or req_ok == "0" or (count is not None and count <= 0):
                    _add_fail(report, "ipc_failed")
                elif not count:
                    continue
                elif kv.get("request") == "outputs" and out_ok == "1":
                    has_ipc_response = True
                elif kv.get("request") == "windows" and kv.get("app_id") == nds.APP and req_ok == "1":
                    has_app_window = True
                elif kv.get("request") == "layers" and kv.get("namespace") == "dms:bar" and req_ok == "1":
                    has_dms_bar = True
                continue
            if (clim := SESSION_CLIENT_RE.fullmatch(line)) is not None and not is_host_stream:
                kv = _parse_kv_fields(clim.group("body"))
                if kv.get("mode"):
                    seen_session_modes.add(kv["mode"])
                if kv.get("dms_alive") == "1":
                    dms_alive_ok = True
                if kv.get("dms_alive") == "0":
                    dms_exit_fail = True
                    _add_fail(report, "dms_exited")
                if kv.get("foot_alive") == "0":
                    _add_fail(report, "foot_exited")
                for action in ("foot_close_confirmed", "foot_eof_completed", "niri_quit_requested"):
                    if action in kv and kv[action] != "1":
                        has_session_exit_fail = True
                        _add_fail(report, action + "_failed")
                for child in ("foot", "dms"):
                    if child + "_rc" in kv:
                        raw = _parse_opt_int(kv[child + "_rc"])
                        if raw is not None:
                            report.child_exit_codes[child] = raw
                        if raw == 230 and child == "foot":
                            has_session_exit_fail = True
                            _add_fail(report, "foot_exit_230")
                        if raw not in (0, -15, 143) or kv.get("requested_stop") != "1":
                            has_session_exit_fail = True
                            _add_fail(report, child + "_unexpected_exit")
                if "exit_rc" in kv and _parse_opt_int(kv.get("exit_rc")) != 0:
                    _add_fail(report, "session_client_exit_failed")
                    has_session_exit_fail = True
                continue
            if (wm := SMITHAY_WINDOW_RE.search(line)) is not None and not is_host_stream:
                seen_windows.add(wm.group(1))
                if not report.window_id:
                    report.window_id = wm.group(1)
                niri_started = True
                continue
            if not is_host_stream and "niri" in line.lower() and "starting version" in line.lower():
                niri_started = True
            if not is_host_stream and "quitting due to receiving signal SIGTERM" in line:
                sigterm_exit = True
                if not report.exit_reason:
                    report.exit_reason = "SIGTERM"
            if not is_host_stream and "Nested clients exited or Niri IPC did not respond" in line:
                _add_fail(report, "clients_or_ipc_failed")
            if not is_host_stream and "Vulkan wait and unresponsive Niri IPC" in line:
                _add_fail(report, "vulkan_wait_ipc_hang")
            if not is_host_stream and "Session terminated, killing shell" in line:
                if not report.exit_reason:
                    report.exit_reason = "session_terminated"
            if not is_host_stream and "IPC listening on:" in line:
                # Socket bind/listen only; NEVER satisfies real IPC request/response.
                report.ipc_listening = True
            if not is_host_stream and "probe renderer=bridge" in line:
                probe_bridge_ok = True
                report.stages.process_start = "ok"
                report.raw_probe_lines.append(line)
            elif not is_host_stream and "probe clear=ok" in line:
                probe_clear_ok = True
                report.stages.gpu_complete = "ok"
                report.raw_probe_lines.append(line)
            elif not is_host_stream and "probe exit=ok" in line:
                probe_exit_ok = True
                report.raw_probe_lines.append(line)
            elif not is_host_stream and "probe failed=" in line:
                _add_fail(report, line)
                report.raw_probe_lines.append(line)
            elif not is_host_stream and (pe := PROBE_ELAPSED_RE.fullmatch(line)) is not None:
                probe_elapsed_ms = int(pe.group("ms"))
                report.elapsed_ms = probe_elapsed_ms
                report.raw_probe_lines.append(line)
            elif not is_host_stream and (pr := PROBE_DONE_RE.fullmatch(line)) is not None:
                max_probe = max(max_probe, int(pr.group("count")))
                report.stages.gpu_complete = "ok"
                if last_texture is None or len(report.raw_probe_lines) < 40:
                    last_texture = len(report.raw_probe_lines)
                    report.raw_probe_lines.append(line)
                else:
                    report.raw_probe_lines[last_texture] = line
            elif not is_host_stream and line.startswith("[gfx-scene] mode=single start "):
                kv = _parse_kv_fields(line)
                if kv.get("run_id") and kv["run_id"] not in ("none", "unset"):
                    seen_run_ids.add(kv["run_id"])
                if kv.get("window_id"):
                    seen_windows.add(kv["window_id"])
            elif not is_host_stream and (gsw := GFX_SCENE_WINDOW_RE.fullmatch(line)) is not None:
                kv = _parse_kv_fields(gsw.group("body"))
                if kv.get("closed") == "1" or kv.get("close_requested") == "1":
                    _add_fail(report, "scene_closed")
                scene_identity = (kv.get("run_id", "") not in ("", "unset", "none")
                                  and bool(nds.RUN_ID_RE.fullmatch(kv["run_id"]))
                                  and (_parse_opt_int(kv.get("window_id")) or 0) > 0)
                if kv.get("role"):
                    report.window_role = kv["role"]
                if kv.get("window_id"):
                    seen_windows.add(kv["window_id"])
                    if not report.window_id:
                        report.window_id = kv["window_id"]
                if kv.get("run_id") and kv["run_id"] not in ("none", "unset"):
                    seen_run_ids.add(kv["run_id"])
                    if not report.run_id:
                        report.run_id = kv["run_id"]
                if kv.get("acked") == "1":
                    scene_window_acked = True
                if kv.get("mapped") in ("0", "1"):
                    report.window_mapped = kv["mapped"] == "1"
                if kv.get("output_entered") in ("0", "1"):
                    report.window_output_entered = kv["output_entered"] == "1"
                resizes = _parse_opt_int(kv.get("resizes"))
                if resizes is not None:
                    report.perf.resize_rebuilds = max(report.perf.resize_rebuilds, resizes)
                report.stages.process_start = "ok"
            elif not is_host_stream and (gsd := GFX_SCENE_DENOMS_RE.fullmatch(line)) is not None:
                kv = _parse_kv_fields(gsd.group("body"))
                rv = _parse_opt_int(kv.get("readback_verified"))
                rd = _parse_opt_int(kv.get("readback_distinct"))
                rm = _parse_opt_int(kv.get("readback_mismatch"))
                ps = _parse_opt_int(kv.get("present_submitted"))
                fc = _parse_opt_int(kv.get("frame_callbacks"))
                qa = _parse_opt_int(kv.get("queue_accepted"))
                gc = _parse_opt_int(kv.get("gpu_completed"))
                if scene_denoms_ok is not None:
                    _add_fail(report, "multiple_scene_summaries")
                scene_denoms_ok = None not in (qa, gc, rv, rd, rm, ps, fc)
                if scene_denoms_ok:
                    if not (0 <= rd <= rv and 0 <= rm and rv + rm <= gc <= qa and 0 <= fc <= ps <= gc):
                        _add_fail(report, "scene_count_conflict")
                else:
                    report.notes.append("Incomplete scene denominators.")
                report.perf.queue_accepted = qa
                report.perf.gpu_completed = gc
                if rv is not None:
                    scene_readback_verified = max(scene_readback_verified or 0, rv)
                    report.perf.readback_verified_frames = scene_readback_verified
                if rd is not None:
                    scene_readback_distinct = max(scene_readback_distinct or 0, rd)
                    report.perf.readback_distinct_frames = scene_readback_distinct
                if rm is not None and rm > 0:
                    scene_readback_mismatch += rm
                    _add_fail(report, f"l2_readback_mismatch_{rm}")
                if ps is not None:
                    scene_present_submitted = max(scene_present_submitted or 0, ps)
                    report.perf.submitted_frames = scene_present_submitted
                    if ps > 0:
                        has_present_commit = True
                if fc is not None:
                    scene_frame_callbacks = max(scene_frame_callbacks or 0, fc)
                    report.perf.frame_callbacks = scene_frame_callbacks
                if qa is not None and qa > 0:
                    report.stages.queue_accept = "ok"
                if gc is not None and gc > 0:
                    report.stages.gpu_complete = "ok"
            elif not is_host_stream and (gsl := GFX_SCENE_LATENCY_RE.fullmatch(line)) is not None:
                kv = _parse_kv_fields(gsl.group("body"))
                qp_n = _parse_opt_int(kv.get("qp_n"))
                report.perf.scene_acquire_p95_us = _parse_opt_int(kv.get("acq_p95_us"))
                report.perf.scene_gpu_p95_us = _parse_opt_int(kv.get("gpu_p95_us"))
                if kv.get("submit_p95_us") is not None:
                    report.perf.submit_latency_p95_us = _parse_opt_int(kv.get("submit_p95_us"))
                if kv.get("rel_p95_us") is not None:
                    report.perf.release_latency_p95_us = _parse_opt_int(kv.get("rel_p95_us"))
                if kv.get("outer_p95_us") is not None:
                    report.perf.outer_output_latency_p95_us = _parse_opt_int(kv.get("outer_p95_us"))
                if kv.get("android_p95_us") is not None:
                    report.perf.android_screen_latency_p95_us = _parse_opt_int(kv.get("android_p95_us"))
                if qp_n is not None and qp_n > 0:
                    report.perf.scene_queue_present_samples = qp_n
                    report.perf.scene_queue_present_p50_us = _parse_opt_int(kv.get("qp_p50_us"))
                    report.perf.scene_queue_present_p95_us = _parse_opt_int(kv.get("qp_p95_us"))
                    report.perf.scene_queue_present_max_us = _parse_opt_int(kv.get("qp_max_us"))
                if qp_n is not None and qp_n > 0 and report.perf.queue_present_samples == 0:
                    report.perf.queue_present_samples = qp_n
                    report.perf.queue_present_p50_us = _parse_opt_int(kv.get("qp_p50_us"))
                    report.perf.queue_present_p95_us = _parse_opt_int(kv.get("qp_p95_us"))
                    report.perf.queue_present_max_us = _parse_opt_int(kv.get("qp_max_us"))
                dc_n = _parse_opt_int(kv.get("disp_cb_n"))
                if dc_n is not None and dc_n > 0:
                    report.perf.callback_latency_samples = dc_n
                    report.perf.callback_latency_p50_us = _parse_opt_int(kv.get("disp_cb_p50_us"))
                    report.perf.callback_latency_p95_us = _parse_opt_int(kv.get("disp_cb_p95_us"))
                    report.perf.callback_latency_max_us = _parse_opt_int(kv.get("disp_cb_max_us"))
            elif not is_host_stream and (ds_m := DISPLAY_SAMPLE_RE.fullmatch(line)) is not None:
                kv = _parse_kv_fields(ds_m.group("body"))
                ds_rid = kv.get("run_id", "")
                ds_wid = kv.get("window_id", "")
                ds_cnt = _parse_opt_int(kv.get("samples")) or 0
                ds_dist = _parse_opt_int(kv.get("distinct")) or 0
                if kv.get("screenshot_ok") == "0":
                    _add_fail(report, "display_screenshot_failed")
                elif kv.get("screenshot_ok") == "1":
                    display_sample_entries.append((ds_rid, ds_wid, ds_cnt, ds_dist))
            elif not is_host_stream and (ws_m := WSI_STATS_RE.fullmatch(line)) is not None:
                kv = _parse_kv_fields(ws_m.group("body"))
                sub_n = _parse_opt_int(kv.get("submitted"))
                rel_n = _parse_opt_int(kv.get("wl_released"))
                rb_n = _parse_opt_int(kv.get("readback"))
                if sub_n is not None:
                    report.perf.submitted_frames = sub_n
                if rel_n is not None:
                    report.perf.released_buffers = rel_n
                if rb_n is not None:
                    report.perf.readback_frames = max(report.perf.readback_frames, rb_n)
                report.perf.slow_presents = _parse_opt_int(kv.get("slow_presents"))
                report.perf.max_present_submit_us = _parse_opt_int(kv.get("max_submit_us"))
                report.perf.max_present_fence_us = _parse_opt_int(kv.get("max_fence_us"))
                report.perf.max_present_read_us = _parse_opt_int(kv.get("max_read_us"))
                report.perf.max_present_wl_us = _parse_opt_int(kv.get("max_wl_us"))
            elif not is_host_stream and (gsf := GFX_SINGLE_FRAME_RE.fullmatch(line)) is not None:
                single_frames = max(single_frames, int(gsf.group(1)))
                single_distinct = max(single_distinct, int(gsf.group(2)))
                report.stages.process_start = "ok"
            elif not is_host_stream and (gss := GFX_SINGLE_SUMMARY_RE.fullmatch(line)) is not None:
                has_single_summary = True
                single_frames = max(single_frames, int(gss.group("frames")))
                single_distinct = max(single_distinct, int(gss.group("distinct")))
                if gss.group("elapsed"):
                    report.elapsed_ms = int(gss.group("elapsed"))
                single_exit_ok = gss.group("exit") == "ok"
                if not single_exit_ok:
                    _add_fail(report, "gfx_single_exit_fail")
            elif not is_host_stream and (gso := GFX_SINGLE_OK_RE.fullmatch(line)) is not None:
                single_frames = max(single_frames, int(gso.group(1)))
                single_exit_ok = True
            elif not is_host_stream and (subm := SUBMIT_OK_RE.fullmatch(line)) is not None:
                vr = int(subm.group("vr"))
                if layer == "L1" and report.submit_count < 8:
                    report.raw_probe_lines.append(line)
                if vr == 0:
                    report.submit_count += 1
                    report.stages.queue_accept = "ok"
                else:
                    report.stages.queue_accept = "fail"
                    _add_fail(report, f"submit_failed_vr_{vr}")
            elif not is_host_stream and line.startswith("[uml-vk] device="):
                device_kind = line.split("=", 1)[1]
                if report.device_kind not in ("unknown", device_kind):
                    _add_fail(report, "device_kind_conflict")
                report.device_kind = device_kind
                report.stages.process_start = "ok"
                if layer == "L1":
                    report.raw_probe_lines.append(line)
            elif not is_host_stream and line == "[uml-vk] swapchain=overlay":
                overlay_active = True
                report.niri_present_mode = "direct_present"
            elif not is_host_stream and line == "[uml-vk] wayland=mixed":
                wayland_mixed = True
                has_present_commit = True
            elif not is_host_stream and line == "[uml-vk] wayland=flat":
                wayland_flat = True
                has_present_commit = True
            elif not is_host_stream and line == "[uml-vk] wayland=failed":
                _add_fail(report, "wayland_failed")
            elif not is_host_stream and layer == "L2" and line.startswith("[uml-vk] scene_commit "):
                kv = _parse_kv_fields(line)
                seq = kv.get("seq")
                if not seq or seq in scene_buffers or not kv.get("buffer"):
                    _add_fail(report, "invalid_scene_commit")
                else:
                    scene_buffers[seq] = (kv.get("window_id"), kv["buffer"])
            elif not is_host_stream and layer == "L2" and line.startswith("[uml-vk] scene_release "):
                kv = _parse_kv_fields(line)
                seq = kv.get("seq")
                elapsed = _parse_opt_int(kv.get("elapsed_us"))
                if (seq in release_times or seq not in scene_buffers or elapsed is None or elapsed < 0
                        or scene_buffers[seq][1] != kv.get("buffer")):
                    _add_fail(report, "invalid_scene_release")
                else:
                    release_times[seq] = elapsed
            elif not is_host_stream and line == "[uml-vk] presenter=readback":
                presenter_readback = True
            elif not is_host_stream and line.startswith("[uml-vk] presenter_diag "):
                if not nds.PRESENTER_DIAG.fullmatch(line):
                    _add_fail(report, "invalid_presenter_diag")
                    continue
                kv = _parse_kv_fields(line)
                if any(d["seq"] == kv["seq"] for d in report.presenter_diagnostics):
                    _add_fail(report, "duplicate_presenter_diag")
                    continue
                report.presenter_diagnostics.append(kv)
            elif not is_host_stream and (pc := nds.PRESENTER_COMMIT.fullmatch(line)):
                surface, seq, digest = pc.groups()
                if report.presenter_surface and surface != report.presenter_surface:
                    _add_fail(report, "presenter_surface_changed")
                if seq in target_commits:
                    _add_fail(report, "presenter_duplicate_sequence")
                report.presenter_surface = surface
                target_commits[seq] = digest
                kv = _parse_kv_fields(line)
                target_geometry[seq] = (int(kv["width"]), int(kv["height"]), digest)
            elif not is_host_stream and (done := nds.PRESENTER_DONE.fullmatch(line)):
                if done[1] != report.presenter_surface or done[2] not in target_commits:
                    _add_fail(report, "presenter_callback_mismatch")
                else:
                    target_callbacks.add(done[2])
            elif not is_host_stream and line == "[uml-vk] presenter=mixed":
                presenter_mixed = True
                has_present_commit = True
            elif not is_host_stream and line == "[uml-vk] presenter=flat":
                presenter_flat = True
                has_present_commit = True
            elif not is_host_stream and line == "[uml-vk] presenter=failed":
                _add_fail(report, "presenter_failed")
            elif not is_host_stream and line == "[uml-vk] descriptors=failed":
                _add_fail(report, "descriptors_failed")
            elif not is_host_stream and line.startswith("[uml-vk] last_ok ") and nds.RECEIPT.fullmatch(line):
                report.last_ok = line
            elif not is_host_stream and line.startswith("[uml-vk] first_fail ") and nds.RECEIPT.fullmatch(line):
                if not report.first_fail:
                    report.first_fail = line
                _add_fail(report, "guest_first_fail")
            elif not is_host_stream and (tm := TIMELINE_RE.fullmatch(line)) is not None:
                report.timeline_stalls.append(line)
                target_v = int(tm.group("target"))
                cur_v = int(tm.group("current"))
                if cur_v < target_v:
                    guest_timeline_stall = True
                    _add_fail(report, f"timeline_stall_{cur_v}_of_{target_v}")
            elif not is_host_stream and (pm := parse_perf_line(line, overlay_active=overlay_active)) is not None:
                # Preserve any previously parsed WSI/scene denominators while applying perf2.
                prev_perf = report.perf
                pm.submitted_frames = prev_perf.submitted_frames if prev_perf.submitted_frames is not None else pm.frames
                pm.released_buffers = prev_perf.released_buffers
                pm.readback_verified_frames = prev_perf.readback_verified_frames
                pm.readback_distinct_frames = prev_perf.readback_distinct_frames
                pm.frame_callbacks = prev_perf.frame_callbacks
                pm.display_pixel_samples = prev_perf.display_pixel_samples
                pm.display_distinct_samples = prev_perf.display_distinct_samples
                pm.slow_presents = prev_perf.slow_presents
                pm.max_present_submit_us = prev_perf.max_present_submit_us
                pm.max_present_fence_us = prev_perf.max_present_fence_us
                pm.max_present_read_us = prev_perf.max_present_read_us
                pm.max_present_wl_us = prev_perf.max_present_wl_us
                report.perf = pm
                report.frames_verified = max(report.frames_verified, pm.frames)
                if pm.frames > 0:
                    has_present_commit = True
            elif (hb := HOST_BINARY_RE.fullmatch(line)) is not None:
                report.host_binary_sha256 = hb.group("sha")
                report.host_binary_meta = (hb.group("extra") or "").strip()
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
            elif HOST_DESTROY_ABANDONED_RE.fullmatch(line):
                _add_fail(report, "host_destroy_device_abandoned")
            elif (htt := HOST_TIMELINE_TIMEOUT_RE.fullmatch(line)) is not None:
                if not is_host_stream:
                    has_mixed_host_lines = True
                host_timeline_stall = True
                report.timeline_stalls.append(line)
                _add_fail(report, f"host_timeline_timeout_{htt.group('current')}_of_{htt.group('target')}")
            elif HOST_FENCE_TIMEOUT_RE.fullmatch(line):
                if not is_host_stream:
                    has_mixed_host_lines = True
                host_timeline_stall = True
                report.timeline_stalls.append(line)
                _add_fail(report, "host_fence_timeout")
            elif HOST_SUBMIT_CMDS_RE.fullmatch(line) or HOST_DRAW_CAP_RE.fullmatch(line):
                if not is_host_stream:
                    has_mixed_host_lines = True
            elif not is_host_stream and (ddm := DMS_DIAG_RE.fullmatch(line)) is not None:
                if ddm.group("crashed") == "1":
                    _add_fail(report, "dms_crash")
                if ddm.group("rc") not in ("0", "None"):
                    dms_exit_fail = True
                    _add_fail(report, f"dms_exit_{ddm.group('rc')}")

            if not is_host_stream:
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
                        and 300 <= int(l5m.group("duration")) <= 600
                    )
                if DMS_BAR_RE.search(line):
                    has_dms_bar = True

    # Unified L1 replay: if an archived L1 log contains an embedded live JSON report
    # (as emitted by --run-l1, whether legacy R14 format or new format with raw_probe_lines),
    # parse the embedded JSON first so quoted strings inside raw_probe_lines cannot fool
    # line-level substring checks and cause premature skip of structured replay.
    emb_l1, wrapper = _extract_embedded_l1_json(scoped_text) if layer == "L1" else (None, scoped_text)
    if emb_l1 is not None:
        if _extract_embedded_l1_json(wrapper)[0] is not None:
            _add_fail(report, "multiple_l1_reports")
        if emb_l1.get("status") == "fail":
            _add_fail(report, "embedded_l1_failure")
        emb_rid = str(emb_l1.get("run_id") or "")
        if emb_rid:
            seen_run_ids.add(emb_rid)
            if not report.run_id:
                report.run_id = emb_rid
        emb_rc = emb_l1.get("exit_code")
        if isinstance(emb_rc, int) and not isinstance(emb_rc, bool):
            report.exit_code_sources["embedded_json"] = emb_rc
        elif emb_rc is not None:
            _add_fail(report, "embedded_exit_malformed")
        if isinstance(emb_l1.get("exit_code_sources"), dict):
            for key, value in emb_l1["exit_code_sources"].items():
                if type(value) is int and value:
                    report.exit_code_sources["embedded_" + key] = value
        for field_name in ("client_exit_code", "compositor_exit_code", "host_exit_code", "outer_exit_code"):
            raw = emb_l1.get(field_name)
            if type(raw) is int:
                if getattr(report, field_name) is None:
                    setattr(report, field_name, raw)
                if raw:
                    report.exit_code_sources["embedded_" + field_name] = raw
            elif raw is not None:
                _add_fail(report, "embedded_exit_malformed")
        for fr in emb_l1.get("failure_reasons") or []:
            if isinstance(fr, str) and fr:
                _add_fail(report, fr)
        for cc in emb_l1.get("crash_cues") or []:
            if isinstance(cc, str) and cc and cc not in report.crash_cues:
                report.crash_cues.append(cc)
                _add_fail(report, "process_crash")
        for ts in emb_l1.get("timeline_stalls") or []:
            if isinstance(ts, str) and ts and ts not in report.timeline_stalls:
                report.timeline_stalls.append(ts)
                guest_timeline_stall = True
                _add_fail(report, "embedded_timeline_stall")
        # Also scan any non-JSON wrapper lines (e.g. L1_RC=0 / === RUN_START ===).
        _scan_main_lines(wrapper.splitlines(), is_host_stream=False)
        raw_lines = emb_l1.get("raw_probe_lines")
        emb_submits = emb_l1.get("submit_count")
        if type(emb_submits) is int and emb_submits > 0:
            report.stages.queue_accept = "ok"
        if isinstance(raw_lines, list) and raw_lines:
            _scan_main_lines([str(x) for x in raw_lines], is_host_stream=False)
            if emb_l1.get("device_kind") not in (None, "unknown", report.device_kind):
                _add_fail(report, "device_kind_conflict")
            # Old archives retained probe lines but omitted individual submits.
            if type(emb_submits) is int:
                report.submit_count = max(report.submit_count, emb_submits)
        else:
            # Re-validate legacy R14 embedded L1 JSON strictly from structured evidence fields.
            emb_dev = str(emb_l1.get("device_kind") or "unknown")
            if report.device_kind == "unknown" and emb_dev in ("integrated", "discrete", "cpu", "other"):
                report.device_kind = emb_dev
            emb_frames = emb_l1.get("frames_verified")
            emb_stages = emb_l1.get("stages") if isinstance(emb_l1.get("stages"), dict) else {}
            if isinstance(emb_submits, int) and not isinstance(emb_submits, bool) and emb_submits > 0:
                report.submit_count = max(report.submit_count, emb_submits)
                report.stages.queue_accept = "ok"
            if (
                isinstance(emb_frames, int)
                and not isinstance(emb_frames, bool)
                and emb_frames > 0
                and emb_stages.get("process_start") == "ok"
                and emb_stages.get("gpu_complete") == "ok"
                and emb_stages.get("actual_pixels") == "ok"
            ):
                probe_bridge_ok = emb_dev in ("integrated", "discrete")
                probe_clear_ok = True
                max_probe = max(max_probe, emb_frames)
                report.stages.process_start = "ok"
                report.stages.gpu_complete = "ok"
                if emb_stages.get("exit_cleanup") == "ok" and emb_rc in (None, 0):
                    probe_exit_ok = True
        if report.elapsed_ms is None:
            if isinstance(emb_l1.get("elapsed_ms"), int) and not isinstance(emb_l1.get("elapsed_ms"), bool):
                probe_elapsed_ms = emb_l1["elapsed_ms"]
                report.elapsed_ms = probe_elapsed_ms
            else:
                for note in emb_l1.get("notes") or []:
                    if isinstance(note, str):
                        em = re.search(r"elapsed_ms=(\d+)", note)
                        if em:
                            probe_elapsed_ms = int(em.group(1))
                            report.elapsed_ms = probe_elapsed_ms
                            break
        if host_text:
            _scan_main_lines(host_text.splitlines(), is_host_stream=True)
    else:
        _scan_main_lines(scoped_text.splitlines(), is_host_stream=False)
        if host_text:
            _scan_main_lines(host_text.splitlines(), is_host_stream=True)

    # Resolve expected run_id & window_id BEFORE validating auxiliary channels (DMS, host, interactive, screenshots).
    expected_run_id = run_id or report.run_id
    if not expected_run_id and len(seen_run_ids) == 1:
        expected_run_id = next(iter(seen_run_ids))
        report.run_id = expected_run_id
    expected_window_id = report.window_id
    if release_times:
        if any(wid != expected_window_id for wid, _ in scene_buffers.values()):
            _add_fail(report, "scene_release_window_mismatch")
        report.perf.release_latency_p95_us = sorted(release_times.values())[(95 * len(release_times) - 1) // 100]

    # Validate host_text identity if host_text carries explicit run_id/window_id metadata.
    if host_text:
        host_rids, host_wids = _extract_channel_identity(host_text)
        if layer != "L1" and (not host_rids or not host_wids):
            auxiliary_bound = False
        if len(host_rids) > 1:
            _add_fail(report, "stale_log_mixed_run_ids")
        if expected_run_id and host_rids and any(r != expected_run_id for r in host_rids):
            _add_fail(report, "host_run_id_mismatch")
        if expected_window_id and host_wids and any(w != expected_window_id for w in host_wids):
            _add_fail(report, "host_window_id_mismatch")

    # Validate separate DMS log identity & scan crashes/bar/renderer.
    dms_bound_ok = True
    if dms_text:
        dms_rids, dms_wids = _extract_channel_identity(dms_text)
        if len(dms_rids) > 1:
            _add_fail(report, "stale_log_mixed_run_ids")
            dms_bound_ok = False
        if expected_run_id:
            if dms_rids:
                if any(r != expected_run_id for r in dms_rids):
                    _add_fail(report, "dms_run_id_mismatch")
                    dms_bound_ok = False
            elif layer in ("L6", "L7"):
                # Unbound separate DMS text cannot prove pass when run_id binding is active.
                dms_bound_ok = False
                report.notes.append("Separate dms_text missing run_id binding.")
        elif dms_rids and seen_run_ids and dms_rids != seen_run_ids:
            _add_fail(report, "dms_run_id_mismatch")
            dms_bound_ok = False
        if expected_window_id and dms_wids and any(w != expected_window_id for w in dms_wids):
            _add_fail(report, "dms_window_id_mismatch")
            dms_bound_ok = False
        if expected_window_id and layer in ("L6", "L7") and not dms_wids:
            dms_bound_ok = False
            report.notes.append("Separate DMS log missing window identity.")

        if not dms_bound_ok:
            # Never trust renderer identity from an unbound or mismatched DMS log.
            report.dms_backend = classify_dms_backend(scoped_text)

        for raw in dms_text.splitlines():
            source_tag, line = normalize_line(raw)
            if not line:
                continue
            # Always fail closed on crashes/errors even if DMS log lacked run_id.
            _scan_crash(source_tag or "clientlog", line, force_dms=True)
            if (ddm := DMS_DIAG_RE.fullmatch(line)) is not None:
                if ddm.group("crashed") == "1":
                    _add_fail(report, "dms_crash")
                if ddm.group("rc") not in ("0", "None"):
                    dms_exit_fail = True
                    _add_fail(report, f"dms_exit_{ddm.group('rc')}")
            if (sem := SESSION_EXIT_RE.fullmatch(line)) is not None:
                kv = _parse_kv_fields(sem.group("body"))
                if kv.get("rc") != "0" or kv.get("exit_cleanup_ok") not in ("1", "true"):
                    dms_exit_fail = True
                    _add_fail(report, f"dms_exit_{kv.get('rc', 'unknown')}")
            if dms_bound_ok:
                if DMS_BAR_RE.search(line):
                    has_dms_bar = True
                if INPUT_RECEIPT_RE.search(line):
                    has_keyboard_ok = True
                if OUTPUT_READBACK_RE.search(line):
                    has_output_readback_ok = True

    # Validate host_metrics run_id / window_id binding.
    if isinstance(host_metrics, dict):
        hm_rid = host_metrics.get("run_id")
        hm_wid = host_metrics.get("window_id")
        if layer != "L1" and (not hm_rid or not hm_wid):
            auxiliary_bound = False
        if isinstance(hm_rid, str) and hm_rid and expected_run_id and hm_rid != expected_run_id:
            _add_fail(report, "host_metrics_run_id_mismatch")
        if isinstance(hm_wid, str) and hm_wid and expected_window_id and hm_wid != expected_window_id:
            _add_fail(report, "host_metrics_window_id_mismatch")

    # An aggregate count or an unrelated input receipt is not a window sample.
    if isinstance(interactive_evidence, dict):
        ie = interactive_evidence
        bound = bool(expected_run_id and expected_window_id)
        for field in ("run_id", "window_id"):
            if not ie.get(field) or not getattr(report, field):
                bound = False
            elif ie[field] != getattr(report, field):
                _add_fail(report, f"interactive_{field}_mismatch")
                bound = False
        if bound:
            _verified_samples(report, ie.get("screenshots"))
            if sample_archive is not None and layer in ("L3", "L4"):
                visual = _verify_outer_frames(report, ie.get("screenshots"), sample_archive, target_geometry)
            has_keyboard_ok |= ie.get("keyboard_ok") is True
            has_output_readback_ok |= ie.get("output_readback_ok") is True
            has_app_window |= ie.get("window_present") is True
            has_dms_bar |= ie.get("dms_bar_present") is True
            dms_alive_ok |= ie.get("dms_alive") is True
            if type(ie.get("dms_frames_verified")) is int:
                report.dms_frames_verified = ie["dms_frames_verified"]
            if type(ie.get("dms_input_ok")) is bool:
                report.dms_input_ok = ie["dms_input_ok"]
            if type(ie.get("dms_exit_code")) is int:
                report.dms_exit_code = ie["dms_exit_code"]
                if report.dms_exit_code != 0:
                    dms_exit_fail = True
                    _add_fail(report, f"dms_exit_{report.dms_exit_code}")
        else:
            auxiliary_bound = False
            report.notes.append("Interactive evidence missing a matching run and window.")

    for ds_rid, ds_wid, ds_cnt, ds_dist in display_sample_entries:
        if not ds_rid or not expected_run_id:
            _add_fail(report, "display_sample_missing_run_id")
        elif ds_rid != expected_run_id:
            _add_fail(report, "display_sample_run_id_mismatch")
        elif not ds_wid or not expected_window_id:
            _add_fail(report, "display_sample_missing_window_id")
        elif ds_wid != expected_window_id:
            _add_fail(report, "display_sample_window_id_mismatch")
        elif not 0 <= ds_dist <= ds_cnt:
            _add_fail(report, "display_sample_invalid_count")
        elif ds_cnt > 0:
            report.perf.display_pixel_samples = max(report.perf.display_pixel_samples or 0, ds_cnt)
            report.perf.display_distinct_samples = max(report.perf.display_distinct_samples or 0, ds_dist)
    if report.perf.display_pixel_samples:
        report.window_visible = True
    display_changes = (report.perf.display_distinct_samples or 0) >= 2

    # Bind run & window identity: stale or cross-run mixing MUST fail closed.
    if layer == "L2" and not scene_identity:
        report.notes.append("The scene itself must identify this run and xdg_toplevel window.")
        report.window_visible = None
        report.perf.display_pixel_samples = report.perf.display_distinct_samples = None
    if len(seen_run_ids) > 1:
        _add_fail(report, "stale_log_mixed_run_ids")
    if len(seen_windows) > 1:
        _add_fail(report, "stale_log_mixed_windows")
    if len(seen_session_modes) > 1:
        _add_fail(report, "stale_log_mixed_modes")
    if len(session_metadata) > 1:
        _add_fail(report, "session_configuration_conflict")
    if run_id and seen_run_ids and run_id not in seen_run_ids:
        _add_fail(report, "run_id_mismatch")

    # Reconcile multi-source exit codes without EVER allowing internal 0 to overwrite outer non-zero.
    if len(set(seen_log_rcs)) > 1:
        _add_fail(report, "exit_code_conflict_multiple_log_rc")
    if len(set(seen_session_rcs)) > 1:
        _add_fail(report, "exit_code_conflict_multiple_session_exit")
    distinct_rcs = set(report.exit_code_sources.values())
    if len(distinct_rcs) > 1:
        if report.outer_exit_code is not None and report.session_exit_code is not None and report.outer_exit_code != report.session_exit_code:
            _add_fail(report, f"exit_code_conflict_outer_{report.outer_exit_code}_session_{report.session_exit_code}")
        else:
            _add_fail(report, "exit_code_conflict")
        if not report.exit_reason and report.outer_exit_code not in (None, 0):
            report.exit_reason = _classify_exit_code_reason(report.outer_exit_code)
    # Effective exit_code: any non-zero source wins (outer > session_exit > log_rc > embedded_json).
    effective_rc: int | None = None
    for src_name in ("outer", "session_exit", "log_rc", *report.exit_code_sources):
        if src_name in report.exit_code_sources:
            val = report.exit_code_sources[src_name]
            if val != 0:
                effective_rc = val
                break
            if effective_rc is None:
                effective_rc = 0
    report.exit_code = effective_rc
    if report.outer_exit_code:
        report.exit_reason = _classify_exit_code_reason(report.outer_exit_code)
    for src_name, val in report.exit_code_sources.items():
        if val == 124:
            _add_fail(report, "outer_timeout_124" if src_name == "outer" else "timeout_exit_124")
            if not report.exit_reason:
                report.exit_reason = "outer_timeout"
        if val != 0:
            _add_fail(report, f"exit_code_{val}")
            if not report.exit_reason:
                report.exit_reason = _classify_exit_code_reason(val)

    report.ipc_response_ok = has_ipc_response

    if max_probe > 0:
        report.frames_verified = max(report.frames_verified, max_probe)
    if layer == "L2":
        # NEVER count pre-render generator distinct count as verified output pixels!
        if scene_readback_verified is not None:
            report.frames_verified = max(report.frames_verified, scene_readback_verified)
        if scene_readback_distinct is not None:
            report.distinct_frames = max(report.distinct_frames, scene_readback_distinct)
        if report.perf.readback_frames > 0:
            report.frames_verified = max(report.frames_verified, report.perf.readback_frames)
    else:
        if single_frames > 0:
            report.frames_verified = max(report.frames_verified, single_frames)
        if single_distinct > 0:
            report.distinct_frames = max(report.distinct_frames, single_distinct)
        if report.perf.frames > 1 and report.perf.unchanged_frames is not None:
            estimated_distinct = max(0, report.perf.frames - report.perf.unchanged_frames)
            if report.perf.flat_frames is not None and report.perf.flat_frames >= report.perf.frames:
                estimated_distinct = min(estimated_distinct, 1)
            report.distinct_frames = max(report.distinct_frames, estimated_distinct)

    if presenter_readback and layer in ("L3", "L4", "L5"):
        # The EGL swapchain is roleless. Count only the original Winit surface.
        report.frames_verified = len(target_commits)
        report.distinct_frames = len(set(target_commits.values()))
        report.window_mapped = True if target_callbacks else None
        report.perf.frame_callbacks = len(target_callbacks) or None
        report.perf.submitted_frames = len(target_commits) or None
        has_present_commit = bool(target_commits)
        if not target_callbacks:
            report.notes.append("Missing frame callback from the Winit target.")
    parse_host_metrics(host_metrics, report.perf)
    if report.perf.exit_cleanup_ok is False:
        _add_fail(report, "exit_cleanup_failed")
    if report.perf.leftover_xfer_files is not None and report.perf.leftover_xfer_files > 0:
        _add_fail(report, f"leftover_xfer_{report.perf.leftover_xfer_files}")

    if probe_elapsed_ms is not None:
        report.notes.append(f"Offscreen elapsed_ms={probe_elapsed_ms} (not screen FPS).")
    if has_mixed_host_lines and not host_text:
        report.notes.append("Inline host diagnostics detected alongside guest output.")
    if niri_client_log_seen and not dms_text:
        report.notes.append("DMS ClientLog extracted from combined session output.")

    # Populate independent 7-stage lifecycle breakdown.
    if niri_started or report.device_kind != "unknown" or probe_bridge_ok or single_frames > 0 or has_single_summary:
        report.stages.process_start = "ok"
    if report.submit_count > 0 or report.last_ok or (scene_readback_verified or 0) > 0:
        if report.stages.queue_accept == "unverified":
            report.stages.queue_accept = "ok"
    if host_timeline_stall or guest_timeline_stall or "device_lost" in report.failure_reasons:
        report.stages.gpu_complete = "fail"
    elif (
        (probe_clear_ok and max_probe >= 1)
        or bool(target_commits)
        or ((scene_readback_verified or 0) >= 1 and scene_readback_mismatch == 0)
        or (report.perf.readback_frames >= 1 and not report.timeline_stalls)
        or (report.perf.frames >= 1 and not report.timeline_stalls)
    ):
        report.stages.gpu_complete = "ok"

    if has_present_commit or (scene_present_submitted or 0) > 0:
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
        l2_readback_ok = (
            scene_denoms_ok is True
            and (report.perf.readback_verified_frames or 0) >= min_frames
            and (report.perf.readback_distinct_frames or 0) >= 2
            and (report.perf.queue_accepted or 0) >= min_frames
            and (report.perf.gpu_completed or 0) >= min_frames
            and (scene_present_submitted or 0) >= min_frames
            and scene_readback_mismatch == 0
            and (report.perf.flat_frames is None or report.perf.frames == 0 or report.perf.flat_frames < report.perf.frames)
        )
        l2_display_ok = (
            (report.perf.display_pixel_samples or 0) >= 2
            and (report.perf.display_distinct_samples or 0) >= 2
        )
        l2_window_ok = (
            bool(report.window_id)
            and scene_window_acked
            and report.window_role == "xdg_toplevel"
            and report.window_mapped is True
            and report.window_visible is True
        )
        if scene_readback_mismatch > 0:
            report.stages.actual_pixels = "fail"
        elif l2_readback_ok and l2_display_ok and l2_window_ok:
            report.stages.actual_pixels = "ok"
        else:
            report.stages.actual_pixels = "unverified"
    else:
        target_ok = bool(target_callbacks) if presenter_readback else (wayland_mixed or report.perf.frames >= 2)
        if display_changes and target_ok and report.frames_verified >= 2 and report.distinct_frames >= 2:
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
        or any(r.startswith("exit_code_conflict") for r in report.failure_reasons)
        or dms_exit_fail
        or bool(report.crash_cues)
    )
    if cleanup_bad:
        report.stages.exit_cleanup = "fail"
    elif (
        (layer == "L1" and probe_exit_ok and (report.exit_code in (None, 0)) and report.perf.exit_cleanup_ok is not False)
        or (layer == "L2" and single_exit_ok and (report.exit_code in (None, 0)) and report.perf.exit_cleanup_ok is not False)
        or (has_session_exit_ok and (report.perf.exit_cleanup_ok is not False))
    ):
        report.stages.exit_cleanup = "ok"
    # Populate explicit 6-signal breakdown so downstream consumers never conflate them.
    report.signals["process_running"] = report.stages.process_start
    if report.window_mapped is True:
        report.signals["window_mapped"] = "ok"
    elif report.window_mapped is False:
        report.signals["window_mapped"] = "fail"
    elif report.window_id:
        report.signals["window_mapped"] = "unverified"
    if report.distinct_frames >= 2 or (report.perf.readback_distinct_frames or 0) >= 2:
        report.signals["pixels_changed"] = "ok"
    elif wayland_flat and not wayland_mixed and report.frames_verified >= 2:
        report.signals["pixels_changed"] = "fail"
    for diag in report.presenter_diagnostics:
        if target_geometry.get(diag["seq"]) != (int(diag["w"]), int(diag["h"]), diag["hash"]):
            _add_fail(report, "presenter_diag_mismatch")
        if layer in ("L3", "L4") and any(int(diag["c_" + name]) for name in R15_ANOMALY_COLORS):
            _add_fail(report, "r15_chroma_block")
        if layer == "L3" and int(diag["chroma"]):
            _add_fail(report, "unexpected_chroma")
    if any(reason in report.failure_reasons for reason in (
            "r15_chroma_block", "unexpected_chroma", "invalid_presenter_diag",
            "duplicate_presenter_diag", "presenter_diag_mismatch")):
        visual = "fail"
    elif layer in ("L1", "L2"):
        visual = report.stages.actual_pixels
    report.signals["visual_matches_expectation"] = visual
    report.signals["input_echoed"] = report.stages.input_response
    report.signals["exit_reaped"] = report.stages.exit_cleanup

    # Hard fail-closed checks: NO later success marker can override ANY failure.
    if require_hw and report.device_kind in {"cpu", "other"}:
        _add_fail(report, "non_physical_gpu_device")
    if require_hw and layer in ("L3", "L4", "L5", "L6") and report.niri_backend == "cpu_sw":
        _add_fail(report, "niri_software_fallback")
    if require_hw and layer == "L7" and report.dms_backend == "cpu_sw":
        _add_fail(report, "dms_software_fallback")
    if layer in ("L3", "L4", "L5") and not display_changes:
        report.notes.append("Missing distinct display samples bound to this compositor window.")
    dms_verified = (
        dms_bound_ok and report.session_mode in ("dms-only", "full")
        and has_dms_bar and dms_alive_ok and report.dms_input_ok is True
        and (report.dms_frames_verified or 0) >= 2 and report.dms_exit_code == 0
        and not dms_exit_fail
    )
    if layer in ("L6", "L7") and not dms_verified:
        report.notes.append("Missing independent DMS bar, lifetime, frames, input or exit evidence.")
    if report.failure_reasons:
        report.status = "fail"
        report.notes.append("Fail-closed: " + ", ".join(report.failure_reasons))
        return report
    if prereq_passed is False:
        report.status = "skipped"
        report.notes.append("Prerequisite layer did not pass; layer skipped.")
        return report
    if not auxiliary_bound or (layer not in ("L1", "L2") and not session_metadata):
        report.notes.append("Missing session metadata or unbound auxiliary evidence.")
        return report
    if layer in ("L3", "L4") and visual != "ok":
        report.notes.append("Missing independent full-window visual evidence (--samples-zip).")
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
        window_ok = (
            bool(report.window_id)
            and scene_window_acked
            and report.window_role == "xdg_toplevel"
            and report.window_mapped is True
            and report.window_visible is True
        )
        readback_ok = (
            (report.perf.readback_verified_frames or 0) >= min_frames
            and (report.perf.readback_distinct_frames or 0) >= 2
        )
        display_ok = (
            (report.perf.display_pixel_samples or 0) >= 2
            and (report.perf.display_distinct_samples or 0) >= 2
        )
        if hw_ok and mode_ok and window_ok and readback_ok and display_ok and report.stages.actual_pixels == "ok" and report.stages.exit_cleanup == "ok":
            report.status = "pass"
        else:
            report.status = "unverified"
            missing = []
            if not window_ok:
                missing.append("xdg_toplevel mapped/visible window_id")
            if not readback_ok:
                missing.append(f">={min_frames} GPU readback frames (>=2 distinct)")
            if min(report.perf.queue_accepted or 0, report.perf.gpu_completed or 0, scene_present_submitted or 0) < min_frames:
                missing.append(f">={min_frames} accepted, completed and presented frames")
            if not display_ok:
                missing.append(">=2 independent display output pixel samples")
            if not mode_ok:
                missing.append("wayland_shm/direct_present mode")
            if report.stages.exit_cleanup != "ok":
                missing.append("clean exit")
            report.notes.append("L2 unverified; missing: " + ", ".join(missing) + ".")
    elif layer == "L3":
        backend_ok = (report.niri_backend == "gpu_hw") if require_hw else (
            report.niri_backend in {"gpu_hw", "cpu_sw"}
        )
        solo_mode_ok = report.session_mode == "niri-only"
        window_ok = bool(report.window_id)
        # Note: presenter=readback, presenter=mixed, or IPC listening alone MUST NOT pass L3.
        frames_ok = (
            report.frames_verified >= 2
            and report.distinct_frames >= 2
            and report.stages.actual_pixels == "ok"
        )
        if (
            backend_ok
            and solo_mode_ok
            and window_ok
            and report.niri_present_mode in ("wayland_shm", "direct_present", "copy_readback")
            and frames_ok
            and has_ipc_response
            and report.stages.exit_cleanup == "ok"
        ):
            report.status = "pass"
        else:
            report.status = "unverified"
            if not solo_mode_ok:
                report.notes.append(f"L3 requires solo mode=niri-only (observed mode={report.session_mode or 'missing'}).")
            if not window_ok:
                report.notes.append("Missing Smithay window_id evidence.")
            if presenter_readback and not frames_ok:
                report.notes.append("presenter=readback without verified frame/distinct-pixel count is insufficient.")
            if sigterm_exit and not frames_ok:
                report.notes.append("Session ended on SIGTERM before verifying real first and subsequent frames.")
            if not has_ipc_response:
                if report.ipc_listening:
                    report.notes.append("IPC socket listening observed, but real IPC request/response is missing.")
                else:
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
            and report.session_mode == "foot-only"
            and report.niri_present_mode in ("wayland_shm", "direct_present", "copy_readback")
            and frames_ok
            and has_ipc_response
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
            and report.session_mode == "foot-only"
            and report.niri_present_mode in ("wayland_shm", "direct_present", "copy_readback")
            and frames_ok
            and has_ipc_response
            and has_app_window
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
            and dms_verified
            and report.dms_backend == "cpu_sw"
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
        frames_ok = (report.dms_frames_verified or 0) >= 2
        if (
            backend_ok
            and dms_verified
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
    suffix = secrets.token_hex(8)
    return [
        {
            "layer": "L1",
            "title": LAYER_TITLES["L1"],
            "command": (
                f"ORCHESTELLA_VK_WAYLAND_TRACE=1 ORCHESTELLA_VK_PERF_TRACE=1 "
                f"python3 -I tools/device-validation/gfx_layered_harness.py --run-l1 --frames {frames} "
                f"--active-timeout 45 --stall-timeout 30 --total-timeout 360 --run-id l1_{suffix}"
            ),
            "pass_criteria": f"device=integrated|discrete, probe renderer=bridge, clear=ok, texture={frames}, exit=ok (offscreen only, not screen FPS)",
        },
        {
            "layer": "L2",
            "title": LAYER_TITLES["L2"],
            "command": (
                f"ORCHESTELLA_VK_WAYLAND_TRACE=1 ORCHESTELLA_VK_PERF_TRACE=1 "
                f"timeout 240 ./build/gfx-scene/gfx-wayland-scene --single --frames {frames} --width 256 --height 192 "
                f"--run-id l2_{suffix}"
            ),
            "build_command": "bash tools/device-validation/build_gfx_wayland_scene.sh",
            "pass_criteria": f"{frames}+ GPU readbacks, mapped xdg_toplevel and distinct independent window samples, clean exit",
        },
        {
            "layer": "L3",
            "title": LAYER_TITLES["L3"],
            "command": (
                "ORCHESTELLA_VK_WAYLAND_TRACE=1 ORCHESTELLA_VK_PERF_TRACE=1 "
                "python3 -I tools/device-validation/niri_dms_session.py --driver --mode niri-only "
                f"--duration 15 --run-id l3_solo_{suffix}"
            ),
            "pass_criteria": "Smithay Wayland GLES 3 Zink renderer, real frame 1 + subsequent distinct frame, IPC outputs_ok=1, zero timeline stalls, clean exit",
        },
        {
            "layer": "L4",
            "title": LAYER_TITLES["L4"],
            "command": (
                "ORCHESTELLA_VK_WAYLAND_TRACE=1 ORCHESTELLA_VK_PERF_TRACE=1 "
                "python3 -I tools/device-validation/niri_dms_session.py --driver --mode foot-only "
                f"--duration 30 --run-id l4_foot_{suffix}"
            ),
            "pass_criteria": "Niri + 1 foot terminal visible (no DMS required), keyboard input + output readback + frame change verified, clean exit",
        },
        {
            "layer": "L5",
            "title": LAYER_TITLES["L5"],
            "command": (
                "Bounded 5-10 min interactive session (--interactive-guide) after L4 passes; NEVER overnight. "
                "Run: ORCHESTELLA_VK_WAYLAND_TRACE=1 ORCHESTELLA_VK_PERF_TRACE=1 "
                f"python3 -I tools/device-validation/niri_dms_session.py --driver --mode foot-only --duration 600 --run-id l5_interactive_{suffix}"
            ),
            "pass_criteria": "L4 prereq passed; dual foot terminals, tiling, resize, fullscreen, overview, IME, rotate, 3x return to terminal, clean teardown",
        },
        {
            "layer": "L6",
            "title": LAYER_TITLES["L6"],
            "command": (
                "ORCHESTELLA_VK_WAYLAND_TRACE=1 ORCHESTELLA_VK_PERF_TRACE=1 "
                "python3 -I tools/device-validation/niri_dms_session.py --driver --mode dms-only "
                f"--duration 30 --run-id l6_dms_sw_{suffix}"
            ),
            "pass_criteria": "Niri + software DMS (dms:bar namespace), both processes alive, input verified, zero SIGSEGV/crash, clean exit",
        },
        {
            "layer": "L7",
            "title": LAYER_TITLES["L7"],
            "command": (
                "ORCHESTELLA_VK_WAYLAND_TRACE=1 ORCHESTELLA_VK_PERF_TRACE=1 "
                "python3 -I tools/device-validation/niri_dms_session.py --driver --mode dms-only --qt-gl "
                f"--duration 30 --run-id l7_dms_qt_{suffix}"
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
        "# Orchestella R15 L1-L7 图形分层验证报告",
        "",
        "| 层级 | 状态 | 模式 | Niri 后端 | Niri 呈现 | DMS 后端 | 设备类型 | 帧/异帧 | 退出码 | 失败原因 |",
        "|---|---|---|---|---|---|---|---:|---:|---|",
    ]
    for r in reports:
        rows.append(
            f"| {r.layer} | {r.status} | {r.session_mode or '-'} | {r.niri_backend} | {r.niri_present_mode} | "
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
    run_id: str = "",
) -> int:
    effective_run_id = run_id or f"l1-{secrets.token_hex(12)}"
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
        run_id=effective_run_id,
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
    parser.add_argument("--interactive-evidence", type=Path, help="Optional JSON file with bound interactive/display/screenshot evidence")
    parser.add_argument("--samples-zip", type=Path, help="L3/L4 original outer PNGs and matching .windows receipts")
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
            run_id=args.run_id,
        )
    if args.parse_log:
        text = args.parse_log.read_text(encoding="utf-8", errors="replace")
        dms_text = args.dms_log.read_text(encoding="utf-8", errors="replace") if args.dms_log else ""
        host_text = args.host_log.read_text(encoding="utf-8", errors="replace") if args.host_log else ""
        metrics = json.loads(args.host_metrics.read_text(encoding="utf-8")) if args.host_metrics else None
        ie = json.loads(args.interactive_evidence.read_text(encoding="utf-8")) if args.interactive_evidence else None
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
            interactive_evidence=ie,
            sample_archive=args.samples_zip,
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
