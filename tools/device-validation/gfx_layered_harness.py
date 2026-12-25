#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Layered graphics validation harness (L1-L7) and objective perf report builder.

Never executes adb, never fakes GPU results, and never merges Niri's graphics
path with DMS's Qt graphics path or software rendering with physical GPU.
"""
import argparse
from dataclasses import asdict, dataclass, field
import json
from pathlib import Path
import re
import subprocess as sp
import sys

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
    "L3": "Niri solo real frame 1 + subsequent frames",
    "L4": "Niri + 1 Wayland terminal (foot)",
    "L5": "Dual terminals, dynamic tiling, resize, fullscreen, overview (5-10 min interactive)",
    "L6": "Niri + DMS bar/components (dms:bar surface)",
    "L7": "DMS own Qt graphics path (independent from Niri)",
}

PERF_RE = re.compile(
    r"^\[uml-vk\] perf frames=(?P<frames>\d+) direct=(?P<direct>\d+) "
    r"readback=(?P<readback>\d+) copies=(?P<copies>\d+) rpcs=(?P<rpcs>\d+) "
    r"bytes=(?P<bytes>\d+) p50=(?P<p50>\d+) p95=(?P<p95>\d+) max=(?P<max>\d+) "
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
PROBE_DONE_RE = re.compile(r"^probe texture=(?P<count>\d+)$")


@dataclass
class PerfMetrics:
    frames: int = 0
    direct_frames: int = 0
    readback_frames: int = 0
    copies_per_frame: float = 0.0
    rpcs_per_frame: float = 0.0
    bytes_per_frame: float = 0.0
    total_rpcs: int = 0
    total_bytes: int = 0
    submit_to_present_p50_us: int = 0
    submit_to_present_p95_us: int = 0
    submit_to_present_max_us: int = 0
    flat_frames: int = 0
    unchanged_frames: int = 0
    idle_redraw_ratio: float = 0.0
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
    status: str  # pass | fail | unverified | pending_device
    niri_backend: str  # gpu_hw | cpu_sw | unverified
    niri_present_mode: str  # direct_present | copy_readback | wayland_shm | headless | unverified
    dms_backend: str  # gpu_hw | cpu_sw | unverified
    device_kind: str  # integrated | discrete | cpu | other | unknown
    frames_verified: int = 0
    last_ok: str = ""
    first_fail: str = ""
    host_last_ok: str = ""
    host_first_fail: str = ""
    host_cmd_fail: str = ""
    timeline_stalls: list[str] = field(default_factory=list)
    perf: PerfMetrics = field(default_factory=PerfMetrics)
    notes: list[str] = field(default_factory=list)


def classify_niri_backend(trace: str) -> str:
    kind = nds.niri_renderer(trace)
    if kind == "zink":
        return "gpu_hw"
    if kind == "software":
        return "cpu_sw"
    return "unverified"


def classify_dms_backend(trace: str) -> str:
    kind = nds.qt_renderer(trace)
    if kind == "zink":
        return "gpu_hw"
    if kind == "software":
        return "cpu_sw"
    return "unverified"


def classify_present_mode(trace: str) -> str:
    if "[uml-vk] swapchain=overlay" in trace:
        return "direct_present"
    if "[uml-vk] presenter=readback" in trace:
        return "copy_readback"
    if "[uml-vk] swapchain=wayland" in trace:
        return "wayland_shm"
    if "[uml-vk] swapchain=headless" in trace:
        return "headless"
    return "unverified"


def parse_perf_line(line: str) -> PerfMetrics | None:
    match = PERF_RE.fullmatch(line.strip())
    if not match:
        return None
    d = {k: int(v) for k, v in match.groupdict().items()}
    frames = d["frames"]
    denom = float(frames) if frames > 0 else 1.0
    return PerfMetrics(
        frames=frames,
        direct_frames=d["direct"],
        readback_frames=d["readback"],
        copies_per_frame=round(d["copies"] / denom, 3),
        rpcs_per_frame=round(d["rpcs"] / denom, 3),
        bytes_per_frame=round(d["bytes"] / denom, 1),
        total_rpcs=d["rpcs"],
        total_bytes=d["bytes"],
        submit_to_present_p50_us=d["p50"],
        submit_to_present_p95_us=d["p95"],
        submit_to_present_max_us=d["max"],
        flat_frames=d["flat"],
        unchanged_frames=d["same"],
        idle_redraw_ratio=round(d["same"] / denom, 4),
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


def parse_layer_log(layer: str, text: str, dms_text: str = "", host_metrics: dict | None = None,
                    require_hw: bool = True, min_frames: int = 300) -> LayerReport:
    if layer not in LAYERS:
        raise ValueError(f"Unknown layer: {layer}")
    lines = [ln.strip() for ln in text.splitlines() if ln.strip()]
    report = LayerReport(
        layer=layer,
        title=LAYER_TITLES[layer],
        status="unverified",
        niri_backend=classify_niri_backend(text),
        niri_present_mode=classify_present_mode(text),
        dms_backend=classify_dms_backend(dms_text if dms_text else text),
        device_kind="unknown",
    )

    max_probe = 0
    for line in lines:
        if line.startswith("[uml-vk] device="):
            report.device_kind = line.split("=", 1)[1]
        elif line.startswith("[uml-vk] last_ok ") and nds.RECEIPT.fullmatch(line):
            report.last_ok = line
        elif line.startswith("[uml-vk] first_fail ") and nds.RECEIPT.fullmatch(line):
            if not report.first_fail:
                report.first_fail = line
        elif line.startswith("[uml-vk] timeline ") and nds.RECEIPT.fullmatch(line):
            report.timeline_stalls.append(line)
        elif (pm := parse_perf_line(line)) is not None:
            report.perf = pm
            report.frames_verified = max(report.frames_verified, pm.frames)
        elif (hm := HOST_FIRST_FAIL_RE.fullmatch(line)) is not None:
            if not report.host_first_fail:
                report.host_first_fail = line
        elif HOST_LAST_OK_RE.fullmatch(line):
            report.host_last_ok = line
        elif HOST_CMD_FAIL_RE.fullmatch(line):
            if not report.host_cmd_fail:
                report.host_cmd_fail = line
        elif (pr := PROBE_DONE_RE.fullmatch(line)) is not None:
            max_probe = max(max_probe, int(pr.group("count")))

    if max_probe > 0:
        report.frames_verified = max(report.frames_verified, max_probe)
    parse_host_metrics(host_metrics, report.perf)

    has_fatal = bool(
        report.first_fail
        or report.host_first_fail
        or report.host_cmd_fail
        or "[uml-vk] descriptors=failed" in text
        or "[uml-vk] wayland=failed" in text
        or "[uml-vk] presenter=failed" in text
        or "probe failed=" in text
    )
    if require_hw and report.device_kind in {"cpu", "other"}:
        report.status = "fail"
        report.notes.append("Hardware check requested, but guest ICD did not report a physical GPU.")
        return report
    if has_fatal:
        report.status = "fail"
        report.notes.append("Recorded fatal Vulkan/WSI/host error; inspect last_ok and first_fail.")
        return report

    if layer == "L1":
        ok_probe = (
            "probe clear=ok" in text
            and "probe exit=ok" in text
            and max_probe >= min_frames
            and (not require_hw or ("probe renderer=bridge" in text and report.device_kind in {"integrated", "discrete"}))
        )
        report.status = "pass" if ok_probe else "fail"
    elif layer == "L2":
        ok_wsi = (
            report.niri_present_mode in {"wayland_shm", "direct_present"}
            and report.frames_verified >= min_frames
            and (not require_hw or report.device_kind in {"integrated", "discrete"})
        )
        report.status = "pass" if ok_wsi else "unverified"
    elif layer in {"L3", "L4", "L5"}:
        backend_ok = (report.niri_backend == "gpu_hw") if require_hw else (report.niri_backend in {"gpu_hw", "cpu_sw"})
        frame_ok = "[uml-vk] wayland=mixed" in text or "[uml-vk] presenter=mixed" in text or report.frames_verified > 0
        if backend_ok and frame_ok and report.niri_present_mode != "headless":
            report.status = "pass"
        elif report.timeline_stalls:
            report.status = "fail"
        else:
            report.status = "unverified"
    elif layer == "L6":
        if ("dms:bar" in text or "dms:bar" in dms_text) and report.niri_backend in {"gpu_hw", "cpu_sw"}:
            if require_hw and report.niri_backend != "gpu_hw":
                report.status = "fail"
                report.notes.append("Niri fell back to software rendering.")
            else:
                report.status = "pass"
        else:
            report.status = "unverified"
    elif layer == "L7":
        if require_hw:
            report.status = "pass" if report.dms_backend == "gpu_hw" else "fail"
        else:
            report.status = "pass" if report.dms_backend in {"gpu_hw", "cpu_sw"} else "unverified"
    return report


def build_device_plan(frames: int = 300) -> list[dict]:
    return [
        {
            "layer": "L1",
            "title": LAYER_TITLES["L1"],
            "command": (
                f"ORCHESTELLA_VK_WAYLAND_TRACE=1 ORCHESTELLA_VK_PERF_TRACE=1 "
                f"python3 -I tools/device-validation/niri_gles_probe.py --driver --frames {frames}"
            ),
            "pass_criteria": f"device=integrated|discrete, probe renderer=bridge, clear=ok, texture={frames}, exit=ok",
        },
        {
            "layer": "L2",
            "title": LAYER_TITLES["L2"],
            "command": (
                "ORCHESTELLA_VK_WAYLAND_TRACE=1 ORCHESTELLA_VK_PERF_TRACE=1 "
                "timeout 120 ./build/gfx_wayland_scene --frames 300"
            ),
            "pass_criteria": "300+ continuous Wayland frames, swapchain=wayland|overlay, zero first_fail, clean exit",
        },
        {
            "layer": "L3",
            "title": LAYER_TITLES["L3"],
            "command": (
                "ORCHESTELLA_VK_WAYLAND_TRACE=1 ORCHESTELLA_VK_PERF_TRACE=1 "
                "python3 -I tools/device-validation/niri_dms_session.py --driver --check"
            ),
            "pass_criteria": "Smithay Wayland GLES 3 Zink renderer, frame 1 + subsequent frames, zero timeline stalls",
        },
        {
            "layer": "L4",
            "title": LAYER_TITLES["L4"],
            "command": (
                "ORCHESTELLA_VK_WAYLAND_TRACE=1 ORCHESTELLA_VK_PERF_TRACE=1 "
                "python3 -I tools/device-validation/niri_dms_session.py --driver"
            ),
            "pass_criteria": "Niri + foot visible, keyboard input verified, no IPC hang",
        },
        {
            "layer": "L5",
            "title": LAYER_TITLES["L5"],
            "command": "Bounded 5-10 min interactive script (--interactive-guide); NEVER overnight",
            "pass_criteria": "Dual foot terminals, dynamic tiling, resize, fullscreen, overview, clean teardown",
        },
        {
            "layer": "L6",
            "title": LAYER_TITLES["L6"],
            "command": (
                "ORCHESTELLA_VK_WAYLAND_TRACE=1 ORCHESTELLA_VK_PERF_TRACE=1 "
                "python3 -I tools/device-validation/niri_dms_session.py --driver"
            ),
            "pass_criteria": "Niri + dms:bar namespace active; Niri backend recorded separately from DMS",
        },
        {
            "layer": "L7",
            "title": LAYER_TITLES["L7"],
            "command": (
                "ORCHESTELLA_VK_WAYLAND_TRACE=1 ORCHESTELLA_VK_PERF_TRACE=1 "
                "python3 -I tools/device-validation/niri_dms_session.py --driver --qt-gl"
            ),
            "pass_criteria": "DMS Qt renderer classified independently (gpu_hw vs cpu_sw vs unverified)",
        },
    ]


INTERACTIVE_STEPS = [
    ("0-2 min", "L3/L4", "Start Niri solo, confirm real frame 1 and subsequent frames, open 1 foot terminal, type/enter commands."),
    ("2-5 min", "L5", "Open 2nd foot terminal (Mod+Return), verify dynamic tiling split, resize width, toggle maximize (Mod+F) & fullscreen (Mod+Shift+F), open/close overview."),
    ("5-7 min", "B3 UX", "Open landscape soft keyboard (Android IME), verify '返回终端' is 1-tap reachable, switch to terminal and back, rotate portrait<->landscape, dismiss IME."),
    ("7-9 min", "L6/L7", "Check dms:bar visibility/clock/menus separately for software (--qt-gl) vs hardware (--driver --qt-gl). Record Niri and DMS backends separately."),
    ("9-10 min", "Cleanup", "Exit desktop cleanly (Mod+Shift+E), return to terminal, verify rotation restored, zero orphaned niri/dms/foot/uml_vk_host processes and zero leftover xfer_*.bin files."),
]


def render_markdown(reports: list[LayerReport]) -> str:
    rows = [
        "# Orchestella R13 L1-L7 图形分层验证报告",
        "",
        "| 层级 | 状态 | Niri 后端 | Niri 呈现 | DMS 后端 | 设备类型 | 帧数 | last_ok | first_fail |",
        "|---|---|---|---|---|---|---:|---|---|",
    ]
    for r in reports:
        rows.append(
            f"| {r.layer} | {r.status} | {r.niri_backend} | {r.niri_present_mode} | "
            f"{r.dms_backend} | {r.device_kind} | {r.frames_verified} | "
            f"`{r.last_ok or '-'}` | `{r.first_fail or r.host_first_fail or r.host_cmd_fail or '-'}` |"
        )
    rows.extend(["", "## 客观性能指标（无主观 FPS）", "",
                 "| 层级 | direct | readback | copies/f | rpcs/f | bytes/f | p50(us) | p95(us) | max(us) | idle_ratio | resizes | PSS(KB) | GuestRAM(KB) | 清理OK |",
                 "|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|"])
    for r in reports:
        p = r.perf
        rows.append(
            f"| {r.layer} | {p.direct_frames} | {p.readback_frames} | {p.copies_per_frame} | "
            f"{p.rpcs_per_frame} | {p.bytes_per_frame} | {p.submit_to_present_p50_us} | "
            f"{p.submit_to_present_p95_us} | {p.submit_to_present_max_us} | {p.idle_redraw_ratio} | "
            f"{p.resize_rebuilds} | {p.android_pss_kb if p.android_pss_kb is not None else '-'} | "
            f"{p.guest_ram_kb if p.guest_ram_kb is not None else '-'} | "
            f"{p.exit_cleanup_ok if p.exit_cleanup_ok is not None else '-'} |"
        )
    return "\n".join(rows) + "\n"


def run_l1(frames: int, require_hw: bool) -> int:
    probe = Path(__file__).resolve().with_name("niri_gles_probe.py")
    cmd = [sys.executable, "-I", str(probe), f"--frames={frames}"]
    if require_hw:
        cmd.append("--driver")
    proc = sp.run(cmd, capture_output=True, text=True, errors="replace", timeout=120)
    combined = (proc.stdout or "") + "\n" + (proc.stderr or "")
    report = parse_layer_log("L1", combined, require_hw=require_hw, min_frames=frames)
    print(json.dumps(asdict(report), indent=2, ensure_ascii=False))
    return 0 if proc.returncode == 0 and report.status == "pass" else 2


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--plan", action="store_true", help="Print L1-L7 device-slot test plan JSON")
    parser.add_argument("--interactive-guide", action="store_true", help="Print bounded 5-10 min interactive verification guide")
    parser.add_argument("--parse-log", type=Path, help="Parse a captured layer log file")
    parser.add_argument("--dms-log", type=Path, help="Optional separate DMS client.log for L6/L7")
    parser.add_argument("--host-metrics", type=Path, help="Optional JSON file with CPU/PSS/RAM/cleanup metrics")
    parser.add_argument("--layer", choices=LAYERS, default="L3", help="Layer identifier for --parse-log")
    parser.add_argument("--allow-software", action="store_true", help="Evaluate software fallback run (never labeled gpu_hw)")
    parser.add_argument("--frames", type=int, default=300, help="Minimum frame threshold for L1/L2")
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
        return run_l1(max(1, min(args.frames, 2000)), require_hw=not args.allow_software)
    if args.parse_log:
        text = args.parse_log.read_text(encoding="utf-8", errors="replace")
        dms_text = args.dms_log.read_text(encoding="utf-8", errors="replace") if args.dms_log else ""
        metrics = json.loads(args.host_metrics.read_text(encoding="utf-8")) if args.host_metrics else None
        report = parse_layer_log(
            args.layer, text, dms_text=dms_text, host_metrics=metrics,
            require_hw=not args.allow_software, min_frames=args.frames,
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
