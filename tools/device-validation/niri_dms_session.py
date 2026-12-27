#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Run with python3 -I in a normal user's Wayland terminal. Installs nothing.

Requires a compatible niri, DMS, foot, dbus-run-session and an existing Wayland
desktop. Optional --prefix points to a trusted private usr tree on Debian arm64.
Use --fit to request fullscreen via wlrctl when there was no prior niri window.
Use --driver for Niri on the managed UML Vulkan bridge. The optional vulkaninfo
tool also checks the physical device before launch. Keep niri_gles_probe.py
beside this script. --driver checks 32 texture frames before starting Niri.
Use --driver --probe to stop after checking pixels.
Use --driver --fallback-software to try llvmpipe once if GPU startup fails.
This waits up to 20 seconds for the first window frame before starting clients.
There is no retry after clients are released, or during --check or --probe.
Add --qt-gl to try Zink in DMS too. Use --qt-gl alone for CPU rendering.
For black Mesa wl_shm windows, --driver --readback ./libniri_shm.so uses
full-frame GLES readback for the single Winit window. It adds a CPU copy.
Hardware mode closes the private nested group if a submitted GPU wait stays
blocked and the compositor cannot answer a health check within 12 seconds.
Device loss or a failed presentation closes the test even after the first frame.
Close the nested window or press Ctrl+C in the parent terminal to finish.
For a timed, dedicated QA session, --qa-foot-eof requests a normal logout
from the single focused, idle Bash terminal before stopping the compositor.
"""
import argparse
from concurrent.futures import Future
import json
import os
from pathlib import Path
import re
import shutil
import signal
import socket
import struct
import subprocess as sp
import sys
import tempfile
import threading
import time

APP = "orchestella-nested"
ICD = "/etc/orchestella/vulkan/orchestella_icd.json"
BRIDGE = "Orchestella Virtual Vulkan GPU (Host NDK)"
PRESENTER_COMMIT = re.compile(r"\[uml-vk\] presenter_commit surface=([1-9][0-9]{0,9}) seq=([1-9][0-9]?) "
                              r"width=[1-9][0-9]{0,3} height=[1-9][0-9]{0,3} hash=([a-f0-9]{16})")
PRESENTER_DONE = re.compile(r"\[uml-vk\] presenter_done surface=([1-9][0-9]{0,9}) seq=([1-9][0-9]?)")
PRESENTER_READS = re.compile(
    r"\[uml-vk\] presenter_reads seq=(?:[1-9]|[1-5][0-9]|6[0-4]) "
    r"(?:unsupported=[0-9a-f]{1,8},[0-9a-f]{1,8}|"
    r"blue=[0-9]{1,8}(?:,[0-9]{1,8}){2} diff=[0-9]{1,8} repeat_diff=[0-9]{1,8}"
    r" first_blue=(?:-1,-1|[0-9]{1,4},[0-9]{1,4}) first_diff=(?:-1,-1|[0-9]{1,4},[0-9]{1,4}))")
PRESENTER_DIAG = re.compile(
    r"\[uml-vk\] presenter_diag seq=[1-9][0-9]? w=[1-9][0-9]{0,3} h=[1-9][0-9]{0,3} hash=[0-9a-f]{16}"
    + "".join(rf" c_{color}=[0-9]{{1,8}}" for color in
              ("2626ff", "132613", "a626a6", "dc5cdc", "dcefdc", "bf40bf", "36267e", "f5e53e"))
    + r" chroma=[0-9]{1,8} first_xy=-?[0-9]{1,4},-?[0-9]{1,4}")
RENDER_SUBMIT = re.compile(r"\[uml-vk\] render_submit seq=[1-9][0-9]{0,2} sem=[1-9][0-9]{0,19} "
                           r"sig=[1-9][0-9]{0,19} cmds=[0-9]{1,10} (?:dev=\d{1,20}@g\d{1,10} )?vr=-?[0-9]{1,11}")
QUEUE_RECEIPT = re.compile(r"\[uml-vk\] queue seq=[0-9]{1,10} wait=[0-9]{1,20} signal=[0-9]{1,20} "
                           r"same=[01] commands=[0-9]{1,10} result=-?[0-9]{1,11}")
RECEIPT = re.compile(r"\[uml-vk\] (?:device=(?:integrated|discrete|cpu|other)|"
                     r"presenter=(?:window|reading|swapping|readback|flat|mixed|failed)|"
                     r"swapchain=(?:wayland|overlay|headless)|waiting=(?:fence|semaphore)|"
                     r"submit=(?:legacy|sync2) timeline=[01] result=-?[0-9]{1,11}|"
                     r"timeline target=[0-9]{1,20} current=[0-9]{1,20} "
                     r"(?:sem=\d{1,20} dev=\d{1,20}@g\d{1,10} )?count=[0-9]{1,10}|"
                     r"last_ok seq=[0-9]{1,10} kind=(?:legacy|sync2|wsi_rb|wsi_acq) sig=[0-9]{1,20} cmds=[0-9]{1,10}|"
                     r"first_fail op=[a-z0-9_]{1,23} stage=[a-z0-9_]{1,23} seq=[0-9]{1,10} vr=-?[0-9]{1,11}|"
                     r"qdetail seq=[0-9]{1,10} kind=(?:legacy|sync2|wsi_rb|wsi_acq) tl=[01] wait=[0-9]{1,20} "
                     r"sig=[0-9]{1,20} same=[01] cmds=[0-9]{1,10} (?:dev=\d{1,20}@g\d{1,10} )?vr=-?[0-9]{1,11}|"
                     r"sync seq=[0-9]{1,10} ok=[0-9]{1,10} fail_vr=-?[0-9]{1,11} op=[a-z0-9_]{1,23}|"
                     r"wsi img=[0-9]{1,3} w=[0-9]{1,5} h=[0-9]{1,5} acq=[01] wl_busy=[01] gpu_busy=[01] "
                     r"direct=[0-9]{1,10} readback=[0-9]{1,10} vr=-?[0-9]{1,11}|"
                     r"perf frames=[0-9]{1,10} direct=[0-9]{1,10} readback=[0-9]{1,10} copies=[0-9]{1,10} "
                     r"rpcs=[0-9]{1,20} bytes=[0-9]{1,20} p50=[0-9]{1,10} p95=[0-9]{1,10} max=[0-9]{1,10} "
                     r"flat=[0-9]{1,10} same=[0-9]{1,10} resizes=[0-9]{1,10}|"
                     r"perf2 win_frames=[0-9]{1,10} win_rpcs=[0-9]{1,20} win_bytes=[0-9]{1,20} "
                     r"cum_rpcs=[0-9]{1,20} cum_bytes=[0-9]{1,20} direct_sampled=[01] "
                     r"direct=[0-9]{1,10} readback=[0-9]{1,10} copies=[0-9]{1,10} "
                     r"qp_n=[0-9]{1,10} qp_p50=[0-9]{1,10} qp_p95=[0-9]{1,10} qp_max=[0-9]{1,10} "
                     r"disp_n=[0-9]{1,10} disp_p50=[0-9]{1,10} disp_p95=[0-9]{1,10} disp_max=[0-9]{1,10} "
                     r"flat=[0-9]{1,10} same=[0-9]{1,10} resizes=[0-9]{1,10}|"
                     r"wsi_stats submitted=[0-9]{1,10} wl_released=[0-9]{1,10} readback=[0-9]{1,10} "
                     r"slow_presents=[0-9]{1,10} max_submit_us=[0-9]{1,10} max_fence_us=[0-9]{1,10} "
                     r"max_read_us=[0-9]{1,10} max_wl_us=[0-9]{1,10}|"
                     r"wsi_slow (?:frame|img)=[0-9]{1,10} total_us=[0-9]{1,10} submit_us=[0-9]{1,10} "
                     r"fence_us=[0-9]{1,10} read_us=[0-9]{1,10} wl_us=[0-9]{1,10}|"
                     r"descriptors=failed|wayland=(?:flat|mixed|failed))")
MODES = ("full", "niri-only", "foot-only", "dms-only", "dms-diag")
ZINK_DESC_MODES = ("auto", "lazy", "db")
RUN_ID_RE = re.compile(r"^[A-Za-z0-9._-]{1,48}$")
IPV4_RE = re.compile(r"\b(?:\d{1,3}\.){3}\d{1,3}\b")
HOME_PATH_RE = re.compile(r"/home/[^/\s'\"]+")
SECRET_MARKERS = ("ORCHESTELLA_VK_TOKEN", "token=", "hostfs=", "dir=")
CONFIG = """xwayland-satellite { off; }
hotkey-overlay { skip-at-startup; }
layout {
    gaps 8
    default-column-width { proportion 0.5; }
    focus-ring { width 2; active-color "#b4a4fc"; }
}
animations { off; }
window-rule {
    match app-id="^orchestella-nested$"
    open-focused true
}
window-rule {
    match app-id="^dev[.]duxlabs[.]shell$" title="^(Welcome|What's New)$"
    open-focused false
}
binds {
    Mod+Return { spawn "foot"; }
    Mod+Left { focus-column-left; }
    Mod+Right { focus-column-right; }
    Mod+F { maximize-column; }
    Mod+Shift+F { fullscreen-window; }
    Mod+Shift+E { quit; }
}
"""


def _dms_onboarding(windows):
    # An unfocused floating dialog can still cover the terminal. Match the
    # same two DMS prompts as the private profile. Never dismiss other apps.
    return any(isinstance(w, dict) and w.get("app_id") == "dev.duxlabs.shell"
               and w.get("title") in ("Welcome", "What's New") for w in windows)


def ready(windows, layers, mode="full"):
    """Count only our own nested terminal and/or the shell's actual named surfaces."""
    has_term = any(w.get("app_id") == APP for w in windows)
    has_bar = any(layer.get("namespace") == "dms:bar" for layer in layers)
    if mode == "niri-only":
        return True
    if mode == "foot-only":
        return has_term
    if mode in ("dms-only", "dms-diag"):
        return has_bar
    return has_term and has_bar and not _dms_onboarding(windows)


def physical_gpu(summary):
    """The host anonymizes deviceName even for CPU Vulkan. Require one real GPU."""
    names = re.findall(r"^[ \t]*deviceName[ \t]*=(.*)$", summary, re.M)
    kinds = re.findall(r"^[ \t]*deviceType[ \t]*=(.*)$", summary, re.M)
    if len(names) == len(kinds) == 1 and names[0].strip() == BRIDGE:
        kind = re.fullmatch(r"(?:VK_)?PHYSICAL_DEVICE_TYPE_(INTEGRATED|DISCRETE)_GPU", kinds[0].strip())
        if kind:
            return kind[1].lower()
    return None


def renderer_kind(names):
    if any(re.search(r"llvmpipe|lavapipe|softpipe|swrast|swiftshader|software|\bcpu\b|\blvp\b", name, re.I)
           for name in names):
        return "software"
    if names and all(name.lower().startswith("zink ") and BRIDGE in name for name in names):
        return "zink"
    return "unverified"


def niri_renderer(trace):
    """Match Smithay's own glGetString output, never a client or a host HUD."""
    plain = re.sub(r"\x1b\[[0-9;]*m", "", trace)
    if (not re.search(r"smithay::backend::winit.*Winit backend: Wayland", plain)
            or not re.search(r'smithay::backend::renderer::gles.*GL Version: "OpenGL ES 3\.', plain)):
        return "unverified"
    return renderer_kind(re.findall(r'smithay::backend::renderer::gles.*GL Renderer: "([^"\n]+)"', plain))


def qt_renderer(trace):
    if "[uml-vk] device=cpu" in trace or "[uml-vk] device=other" in trace:
        return "unverified"
    return renderer_kind(re.findall(r"OpenGL VENDOR: .*? RENDERER: (.*?) VERSION: ", trace))


def check_fault(fault):
    if fault.done():
        raise ValueError(fault.result())


def _read_duration_done_detail(marker):
    """Read atomic duration-done marker strictly; never treat missing/corrupt files as 0."""
    try:
        raw = marker.read_bytes()
    except OSError:
        return (2, "duration_marker_unreadable")
    if not re.fullmatch(rb"(?:0|-?[1-9][0-9]{0,2})\n?", raw) or not -64 <= int(raw) <= 255:
        return (2, "duration_marker_invalid")
    rc = int(raw)
    if rc == 0:
        return (0, "duration_completed")
    return (rc, f"duration_client_exit_{rc}")


def _read_duration_done(marker):
    rc, _reason = _read_duration_done_detail(marker)
    return rc


def _write_duration_done(folder, rc):
    target = folder / "duration-done"
    tmp = folder / "duration-done.tmp"
    try:
        val = int(rc) if rc is not None else 2
        tmp.write_bytes(f"{val}\n".encode("ascii"))
        tmp.replace(target)
    except OSError:
        pass


def _group_gone(pid):
    if not hasattr(os, "killpg") or not isinstance(pid, int) or isinstance(pid, bool) or pid <= 0:
        return True
    try:
        os.killpg(pid, 0)
        return False
    except ProcessLookupError:
        return True
    except OSError:
        return False


def _exit_detail(proc_rc, group_gone, marker=None, *, requested_stop=None, backstop=False, forced=False):
    """Keep the client's actual receipt independent of the stop and cleanup outcome."""
    client_rc = None
    reason = "normal_exit"
    if marker is not None:
        if marker.exists():
            client_rc, reason = _read_duration_done_detail(marker)
        else:
            reason = "compositor_exited_before_duration" if requested_stop is None else "duration_marker_missing"
    rc = client_rc or 0
    if backstop:
        rc, reason = 124, "duration_backstop_timeout"
    elif proc_rc is None or not group_gone:
        rc, reason = rc or 2, "process_group_leftover"
    elif forced:
        rc, reason = rc or 2, "forced_group_kill"
    elif proc_rc != 0 and not (requested_stop and proc_rc in (-15, 143)):
        rc, reason = rc or proc_rc, f"compositor_exit_{proc_rc}"
    elif marker is not None and client_rc is None:
        rc = 2
    return {"rc": rc, "client_rc": client_rc, "proc_rc": proc_rc, "reason": reason,
            "group_gone": group_gone, "cleanup_ok": rc == 0}


def finish_bounded_session_detail(proc, folder, reader=None, fault=None, grace=3, *, backstop=False):
    """Only a stop initiated here can explain a signal exit."""
    running = proc.poll() is None
    forced = stop_session(proc, grace=grace)
    if reader is not None:
        reader.join(timeout=1)
    if fault is not None:
        check_fault(fault)
    return _exit_detail(proc.poll(), _group_gone(proc.pid), folder / "duration-done",
                        requested_stop=running, backstop=backstop,
                        forced=forced is True)


def finish_bounded_session(proc, folder, reader=None, fault=None, grace=3):
    """Terminate nested compositor cleanly after --duration expires."""
    detail = finish_bounded_session_detail(proc, folder, reader=reader, fault=fault, grace=grace)
    return (detail["rc"], detail["cleanup_ok"])


def _stop_session_if_real(proc, grace=3):
    pid = getattr(proc, "pid", None)
    if isinstance(pid, int) and not isinstance(pid, bool) and pid > 0:
        return stop_session(proc, grace=grace)


def wait_for_software_desktop_detail(proc, folder, duration_s=0, grace=3, *, quit_env=None, quit_log=None):
    """Wait for software desktop exit, or terminate cleanly once --duration completes."""
    marker = folder / "duration-done" if duration_s > 0 else None
    quit_confirmed = False
    if marker is None:
        proc.wait()
    else:
        deadline = time.monotonic() + duration_s + 10
        while proc.poll() is None:
            if marker.exists():
                if quit_env is not None and _read_duration_done(marker) == 0:
                    # The nested helper belongs to the compositor group. Requesting
                    # quit from it can kill it before it publishes the exit receipt.
                    if quit_log is not None:
                        quit_log.clear()
                    response = _request_desktop_quit(proc, folder, quit_env)
                    requested = response is not False
                    print(f"[session-client] mode={quit_env.get('OE_NIRI_MODE', 'full')} "
                          f"niri_quit_requested={int(requested)}", flush=True)
                    if requested:
                        try:
                            proc.wait(timeout=grace)
                        except sp.TimeoutExpired:
                            requested = False
                    # Niri 26.04 may close the socket before sending Handled.
                    # EOF by itself is never a receipt: require Niri's own quit
                    # message and a clean exit without supervisor intervention.
                    if requested and response is None:
                        requested = proc.poll() == 0 and quit_log is not None and quit_log.wait(0.5)
                        print(f"[session-ipc] request=quit log_confirmed={int(requested)}", flush=True)
                    if requested and proc.poll() is not None:
                        quit_confirmed = True
                        break
                    detail = finish_bounded_session_detail(proc, folder, grace=grace)
                    if detail["rc"] == 0:
                        detail.update(rc=2, reason="quit_unconfirmed", cleanup_ok=False)
                    return detail
                return finish_bounded_session_detail(proc, folder, grace=grace)
            if time.monotonic() >= deadline:
                return finish_bounded_session_detail(proc, folder, grace=grace, backstop=True)
            time.sleep(0.2)
    forced = _stop_session_if_real(proc, grace=grace)
    detail = _exit_detail(proc.returncode, _group_gone(proc.pid), marker, forced=forced is True)
    if quit_env is not None and not quit_confirmed and detail["rc"] == 0:
        detail.update(rc=2, reason="compositor_exited_before_quit", cleanup_ok=False)
    return detail


def wait_for_software_desktop(proc, folder, duration_s=0, grace=3):
    """Wait for software desktop exit, or terminate cleanly once --duration completes."""
    detail = wait_for_software_desktop_detail(proc, folder, duration_s=duration_s, grace=grace)
    return (detail["rc"], detail["cleanup_ok"])


def wait_for_desktop_detail(proc, reader, fault, request, delayed, deadline,
                            folder=None, duration_s=0, grace=3):
    """Monitor late device errors and return full exit details without overwriting failures."""
    marker = (folder / "duration-done") if (folder is not None and duration_s > 0) else None
    end_deadline = (time.monotonic() + duration_s + 10) if marker is not None else None
    while proc.poll() is None:
        check_fault(fault)
        deadline = check_stall(request, delayed, deadline)
        if marker is not None:
            if marker.exists():
                return finish_bounded_session_detail(
                    proc, folder, reader=reader, fault=fault, grace=grace, backstop=False,
                )
            if time.monotonic() >= end_deadline:
                return finish_bounded_session_detail(
                    proc, folder, reader=reader, fault=fault, grace=grace, backstop=True,
                )
        try:
            proc.wait(timeout=0.2 if marker is not None else 1)
        except sp.TimeoutExpired:
            continue
    # A final receipt can arrive concurrently with a clean process exit.
    reader.join(timeout=1)
    check_fault(fault)
    forced = _stop_session_if_real(proc, grace=grace)
    return _exit_detail(proc.returncode, _group_gone(proc.pid), marker, forced=forced is True)


def wait_for_desktop(proc, reader, fault, request, delayed, deadline,
                     folder=None, duration_s=0, grace=3):
    """Monitor late device errors even after the nested shell has rendered."""
    detail = wait_for_desktop_detail(
        proc, reader, fault, request, delayed, deadline,
        folder=folder, duration_s=duration_s, grace=grace,
    )
    return detail["rc"]


def sanitize_log_line(raw_line):
    line = raw_line.strip()
    if not line or any(marker in line for marker in SECRET_MARKERS):
        return None
    line = HOME_PATH_RE.sub("/home/<user>", line)
    line = IPV4_RE.sub("<ip>", line)
    return line[:512]


def read_client_log_tail(folder, max_bytes=32768, max_lines=40):
    client_log = folder / "client.log"
    try:
        if not client_log.is_file():
            return []
        with client_log.open("rb") as stream:
            size = stream.seek(0, os.SEEK_END)
            stream.seek(size - max_bytes if size > max_bytes else 0)
            tail = stream.read(max_bytes).decode(errors="replace")
    except OSError:
        return []
    lines = []
    for raw in tail.splitlines():
        cleaned = sanitize_log_line(raw)
        if cleaned is not None:
            lines.append(cleaned)
    return lines[-max_lines:]


def emit_failure_diagnostics(folder, diag_tail=None, max_client_lines=20):
    """Print bounded, redacted failure cues before TemporaryDirectory cleans up."""
    for entry in (diag_tail or ())[-12:]:
        cleaned = sanitize_log_line(entry)
        if cleaned is not None:
            print(f"NiriDiag: {cleaned}", file=sys.stderr, flush=True)
    for entry in read_client_log_tail(folder, max_lines=max_client_lines):
        print(f"ClientLog: {entry}", file=sys.stderr, flush=True)


def emit_dms_diag_report(folder, exit_rc):
    """Capture sanitized DMS exit status, signal, and optional gdb backtrace."""
    sig_num = 0
    if exit_rc is not None:
        if exit_rc < 0:
            sig_num = -exit_rc
        elif exit_rc > 128 and exit_rc <= 192:
            sig_num = exit_rc - 128
    sig_name = ""
    if sig_num:
        try:
            sig_name = signal.Signals(sig_num).name
        except ValueError:
            sig_name = f"SIG{sig_num}"
    tail = read_client_log_tail(folder, max_bytes=65536, max_lines=60)
    crash_sigs = tuple(
        getattr(signal, name) for name in ("SIGSEGV", "SIGABRT", "SIGBUS", "SIGILL")
        if hasattr(signal, name)
    )
    crashed = bool(
        sig_num in crash_sigs
        or any("segmentation fault" in ln.lower() or "ui exited: signal:" in ln.lower() for ln in tail)
    )
    bt_lines = []
    cores = sorted(folder.glob("core*"))
    gdb = shutil.which("gdb")
    if cores and gdb:
        dms_bin = shutil.which("dms")
        if dms_bin:
            try:
                bt = sp.run(
                    [gdb, "-batch", "-ex", "bt 20", dms_bin, str(cores[0])],
                    capture_output=True, text=True, errors="replace", timeout=15,
                )
                for raw in (bt.stdout or "").splitlines():
                    cleaned = sanitize_log_line(raw)
                    if cleaned is not None:
                        bt_lines.append(cleaned)
            except (OSError, sp.SubprocessError):
                pass
    print(f"[dms-diag] exit_rc={exit_rc} signal={sig_name or 'none'} "
          f"crashed={1 if crashed else 0} core_present={1 if cores else 0} "
          f"backtrace_available={1 if bt_lines else 0}", flush=True)
    for line in bt_lines[:24]:
        print(f"DmsBt: {line}", flush=True)
    for line in tail[-30:]:
        print(f"ClientLog: {line}", flush=True)
    return crashed


def monitor(stream, evidence, delayed=None, fault=None, diag_tail=None, quit_log=None):
    """Drain stderr throughout the session. Only keep bounded startup cues in memory."""
    queued = 0
    with stream:
        for raw in iter(lambda: stream.readline(8192), b""):
            line = raw.decode(errors="replace").strip()
            if quit_log is not None and line.endswith("quitting as requested") and re.fullmatch(
                    r"(?:[0-9T:.Z+-]+ +)?INFO +niri::input: quitting as requested",
                    re.sub(r"\x1b\[[0-9;]*m", "", line)):
                quit_log.set()
                continue
            if (PRESENTER_COMMIT.fullmatch(line) or PRESENTER_DONE.fullmatch(line) or PRESENTER_DIAG.fullmatch(line)
                    or PRESENTER_READS.fullmatch(line)
                    or line == "[uml-vk] presenter_quad diagonal=flipped"
                    or line in ("[uml-vk] presenter_shadow samples=4 variant=base",
                                "[uml-vk] presenter_shadow samples=4 variant=debug")
                    or re.fullmatch(r"\[uml-vk\] presenter_config rgba=\d{1,2}(?:,\d{1,2}){3}", line)):
                print(f"Niri {line}", flush=True)
                continue
            # The bounded startup buffer may already be full. Keep the first
            # terminal failure separately and keep draining the stream.
            if fault is not None and not fault.done():
                if (((RECEIPT.fullmatch(line) or QUEUE_RECEIPT.fullmatch(line) or RENDER_SUBMIT.fullmatch(line))
                        and (line.endswith(" result=-4") or line.endswith(" vr=-4")))):
                    fault.set_result("Vulkan device lost (VK_ERROR_DEVICE_LOST)")
                elif line in {"[uml-vk] wayland=failed", "[uml-vk] presenter=failed"}:
                    fault.set_result("Vulkan frame presentation failed")
                elif line == "[uml-vk] descriptors=failed":
                    fault.set_result("Vulkan descriptor update failed")
            if RENDER_SUBMIT.fullmatch(line):
                print(f"Niri {line}", flush=True)
                continue
            # Receipts are emitted together for the same device wait. A slow
            # frame alone is never a reason to close the session.
            if line == "[uml-vk] waiting=semaphore":
                queued = 0
            if QUEUE_RECEIPT.fullmatch(line):
                if " same=1 " in line and line.endswith(" result=0"):
                    queued = max(queued, int(line.split(" signal=")[1].split()[0]))
                print(f"Niri {line}", flush=True)
                continue
            if RECEIPT.fullmatch(line) and line.startswith(
                    ("[uml-vk] last_ok ", "[uml-vk] first_fail ", "[uml-vk] qdetail ",
                     "[uml-vk] sync ", "[uml-vk] wsi ", "[uml-vk] wsi_stats ", "[uml-vk] wsi_slow ",
                     "[uml-vk] perf ", "[uml-vk] perf2 ")):
                print(f"Niri {line}", flush=True)
                if len(evidence) < 48 and line not in evidence:
                    evidence.append(line)
                continue
            if RECEIPT.fullmatch(line) and line.startswith("[uml-vk] timeline "):
                if line.endswith(" count=1"):
                    target, current = (int(field.split("=")[1]) for field in line.split()[2:4])
                    if delayed is not None and current < target <= queued:
                        delayed.set()
                queued = 0
                print(f"Niri {line}", flush=True)
                if len(evidence) < 48 and line not in evidence:
                    evidence.append(line)
                continue
            if diag_tail is not None and len(diag_tail) < 12:
                if (any(marker in line for marker in ("MESA: warning:", "MESA: error:", "ERROR", "WARN"))
                        and "hostfs=" not in line and "dir=" not in line and "token=" not in line):
                    clipped = line[:256]
                    if clipped not in diag_tail:
                        diag_tail.append(clipped)
            if any(marker in line for marker in ("Winit backend:", "GL Version:", "GL Renderer:",
                                                 "Window created", "IPC listening on:",
                                                 "QueuePresent failed", "CreateSwapchain", "eglInitialize",
                                                 "EGL_BAD_", "eglCreate", "failed to choose pdev",
                                                 "failed to create dri2 screen")):
                cleaned = sanitize_log_line(line)
                if cleaned is not None:
                    clipped = cleaned[:512]
                    if clipped not in evidence and len(evidence) < 64:
                        evidence.append(clipped)
                        if any(m in cleaned for m in ("Winit backend:", "GL Version:", "GL Renderer:",
                                                      "Window created", "IPC listening on:")):
                            print(f"Niri {cleaned}", flush=True)
                continue
            if len(evidence) >= 48:
                continue
            if RECEIPT.fullmatch(line) and line not in evidence:
                evidence.append(line)
                print(f"Niri {line}", flush=True)
                continue


def check_pixels(env, probe):
    """Require real, completed Zink texture reads before creating a nested shell."""
    if not probe.is_file():
        raise ValueError("Missing niri_gles_probe.py next to the launcher")
    try:
        result = sp.run([sys.executable, "-I", str(probe), "--driver"], env=env,
                        capture_output=True, text=True, errors="replace", timeout=40)
    except (OSError, sp.TimeoutExpired) as exc:
        raise ValueError("The offscreen GLES test did not finish") from exc
    receipts = set(result.stderr.splitlines())
    output = set(result.stdout.splitlines())
    if result.returncode or not {"probe renderer=bridge", "probe clear=ok",
                                  "probe texture=32", "probe exit=ok"} <= output:
        stage = next((line for line in output if re.fullmatch(
            r"probe failed=(?:clear|texture frame=\d{1,2})(?: GL| mismatched_bytes=\d{1,7})?", line)), "")
        raise ValueError("Offscreen GLES pixel test failed" + (f" ({stage})" if stage else ""))
    if not receipts.intersection({"[uml-vk] device=integrated", "[uml-vk] device=discrete"}) or (
            receipts.intersection({"[uml-vk] device=cpu", "[uml-vk] device=other",
                                   "[uml-vk] descriptors=failed"})):
        raise ValueError("The pixel test did not verify the requested physical GPU")
    print("Offscreen GLES: clear and 32 texture frames verified.", flush=True)


def failure_stage(trace):
    if "[uml-vk] descriptors=failed" in trace:
        return "descriptor update"
    if "[uml-vk] presenter=failed" in trace:
        return "GLES window readback"
    if "QueuePresent failed" in trace or "[uml-vk] wayland=failed" in trace:
        return "Vulkan present"
    if "[uml-vk] waiting=" in trace and "[uml-vk] wayland=mixed" not in trace:
        return "Vulkan synchronization"
    if "failed to choose pdev" in trace:
        return "Zink device selection"
    if any(key in trace for key in ("eglInitialize", "EGL_BAD_", "eglCreate", "failed to create dri2 screen")):
        return "EGL initialization"
    if "GL Renderer:" in trace:
        return "nested window or clients"
    return "Niri startup"


def driver_status(trace, folder, qt_gl, require_device=False, *, first_frame=False):
    if "[uml-vk] descriptors=failed" in trace:
        raise ValueError("The host rejected a descriptor update")
    renderer = niri_renderer(trace)
    if "[uml-vk] presenter=failed" in trace:
        raise ValueError("GLES window readback failed")
    if "[uml-vk] device=cpu" in trace or "[uml-vk] device=other" in trace:
        raise ValueError("Niri did not select a physical GPU")
    if ("QueuePresent failed" in trace or "[uml-vk] wayland=failed" in trace
            or "[uml-vk] swapchain=overlay" in trace or "[uml-vk] swapchain=headless" in trace):
        raise ValueError("Vulkan present failed")
    if renderer == "software":
        raise ValueError("Niri selected software rendering")
    clients_ready = (folder / "ready").exists()
    if not (clients_ready or first_frame):
        return None
    if require_device and not re.search(r"^\[uml-vk\] device=(integrated|discrete)$", trace, re.M):
        raise ValueError("No physical device receipt from Niri's UML Vulkan driver")
    if renderer != "zink":
        raise ValueError("Missing Smithay Wayland GLES 3 Zink evidence")
    if not clients_ready:
        return None
    dms = "software requested"
    if qt_gl:
        try:
            with (folder / "client.log").open("rb") as stream:
                dms = qt_renderer(stream.read(256 * 1024).decode(errors="replace"))
        except OSError:
            dms = "unverified"
    content = "unverified"
    source = "presenter" if "[uml-vk] presenter=readback" in trace else "wayland"
    if f"[uml-vk] {source}=mixed" in trace:
        content = "mixed"
    elif f"[uml-vk] {source}=flat" in trace:
        content = "flat"
    return (f"Niri=Zink (Wayland, GLES 3), Wayland buffer={content}, DMS={dms}. "
            "Check visible content and input separately.")


def check_driver(env, cmdline):
    disabled = ("ORCHESTELLA_GPU_DISABLED", "DROIDLAYER_GPU_DISABLED", "VIRGL_FORCE_LLVMPIPE",
                "LIBGL_ALWAYS_SOFTWARE")
    if (any(env.get(key, "").lower() in ("1", "true", "yes", "on") for key in disabled)
            or env.get("ORCHESTELLA_GPU_HARDWARE_ACCELERATED") == "0"
            or set(cmdline.split()) & {b"nomodeset", b"orchestella.gpu=0", b"droidlayer.gpu=0"}):
        raise ValueError("GPU disabled for this session")
    probe = dict(env, LC_ALL="C")
    probe.pop("WAYLAND_DISPLAY", None)
    try:
        summary = sp.check_output(["vulkaninfo", "--summary"], env=probe, timeout=12,
                                  stderr=sp.DEVNULL, text=True, errors="replace")
    except FileNotFoundError:
        # Minimal guests can omit vulkan-tools. In that case only the live
        # device reported by our ICD in Niri itself can pass driver_status.
        return None
    except (OSError, sp.SubprocessError) as exc:
        raise ValueError("Cannot query the UML Vulkan bridge with vulkaninfo") from exc
    gpu = physical_gpu(summary)
    if not gpu:
        raise ValueError("Expected one integrated or discrete GPU on the UML Vulkan bridge")
    return gpu


def query(kind):
    return json.loads(sp.check_output(["niri", "msg", "--json", kind], timeout=4))


def check_stall(request, delayed, deadline):
    """Require the nested client to prove that its own IPC still responds."""
    if deadline is not None:
        if not request.exists():
            deadline = None
        elif time.monotonic() >= deadline:
            raise ValueError("Vulkan wait and unresponsive Niri IPC; closing this test session")
    if delayed.is_set():
        delayed.clear()
        if deadline is None:
            request.touch(mode=0o600)
            deadline = time.monotonic() + 12
    return deadline


def acknowledge(request):
    # Never query the parent compositor. Only the clients process inherits
    # the nested NIRI_SOCKET. Do not claim that an IPC reply signals the GPU.
    if not request.exists():
        return
    try:
        if isinstance(query("outputs"), dict):
            request.unlink(missing_ok=True)
    except (sp.TimeoutExpired, sp.CalledProcessError, ValueError, OSError):
        pass


def wait_for_clients(alive, request=None, mode="full", foot_pid=None):
    # A first Zink shader compile or swap can temporarily stall the IPC loop.
    # Retry individual queries while active children are live, within one budget.
    deadline = time.monotonic() + 55
    while alive() and time.monotonic() < deadline:
        if request is not None:
            acknowledge(request)
        try:
            if mode == "niri-only":
                outputs = query("outputs")
                if isinstance(outputs, dict) and outputs:
                    print(f"[session-ipc] request=outputs outputs_ok=1 count={len(outputs)}", flush=True)
                    return True
            elif mode == "foot-only":
                windows = query("windows")
                if ready(windows, [], mode=mode) and (
                        foot_pid is None or find_close_window_target(windows, foot_pid)[0] is not None):
                    outputs = query("outputs")
                    if isinstance(outputs, dict):
                        print(f"[session-ipc] request=outputs outputs_ok=1 count={len(outputs)}", flush=True)
                    print(f"[session-ipc] request=windows app_id={APP} ok=1 count={len(windows)}", flush=True)
                    _log_window_focus(windows)
                    return True
            elif mode in ("dms-only", "dms-diag"):
                layers = query("layers")
                if ready([], layers, mode=mode):
                    outputs = query("outputs")
                    if isinstance(outputs, dict):
                        print(f"[session-ipc] request=outputs outputs_ok=1 count={len(outputs)}", flush=True)
                    print(f"[session-ipc] request=layers namespace=dms:bar ok=1 count={len(layers)}", flush=True)
                    return True
            else:
                windows = query("windows")
                layers = query("layers")
                if ready(windows, layers, mode=mode) and (
                        foot_pid is None or find_close_window_target(windows, foot_pid)[0] is not None):
                    print(f"[session-ipc] request=windows app_id={APP} ok=1 count={len(windows)}", flush=True)
                    print(f"[session-ipc] request=layers namespace=dms:bar ok=1 count={len(layers)}", flush=True)
                    _log_window_focus(windows)
                    return True
        except (sp.TimeoutExpired, sp.CalledProcessError):
            pass
        time.sleep(0.5)
    return False


def stop(proc):
    if proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(5)
        except sp.TimeoutExpired:
            proc.kill()
            proc.wait(timeout=1)


def stop_session(proc, grace=3):
    """The private group can outlive its dbus-run-session leader."""
    forced = False
    try:
        os.killpg(proc.pid, signal.SIGTERM)
        deadline = time.monotonic() + grace
        while time.monotonic() < deadline:
            proc.poll()  # reap the leader even if a child is still blocked
            os.killpg(proc.pid, 0)
            time.sleep(0.05)
        os.killpg(proc.pid, signal.SIGKILL)
        forced = True
    except ProcessLookupError:
        pass
    try:
        proc.wait(timeout=1)
    except sp.TimeoutExpired:
        forced = True
    return forced


def _wait_bounded_or_exit(proc_or_check, duration_s, request=None):
    """Hold a ready nested session up to duration_s (0 = wait until exit)."""
    deadline = (time.monotonic() + duration_s) if duration_s > 0 else None
    while True:
        rc = proc_or_check()
        if rc is not None:
            return 2 if deadline is not None and rc == 0 else rc
        if request is not None:
            acknowledge(request)
        if deadline is not None and time.monotonic() >= deadline:
            return 0
        time.sleep(0.5)


def _is_idle_bash(stat, parent):
    # /proc/PID/stat fields 1..8. An active foreground job has its own tpgid.
    fields = stat.split()
    return (len(fields) >= 8 and fields[1:4] == ["(bash)", "S", str(parent)]
            and fields[0] == fields[4] == fields[7] and fields[6] != "0")


def _foreground_bash(parent):
    for path in Path("/proc").glob("[0-9]*"):
        try:
            if path.stat().st_uid == os.getuid() and _is_idle_bash((path / "stat").read_text(), parent):
                return (path / "exe").resolve(strict=True) == Path("/bin/bash").resolve(strict=True)
        except (OSError, UnicodeError):
            continue
    return False


def _nested_socket():
    display = os.environ.get("WAYLAND_DISPLAY", "")
    parent = os.environ.get("OE_PARENT", "")
    sock = Path(os.environ.get("NIRI_SOCKET", ""))
    if (not parent or display == parent or not re.fullmatch(r"wayland-\d+", display)
            or not re.fullmatch(rf"niri\.{re.escape(display)}\.[1-9]\d*\.sock", sock.name)):
        return None
    return sock


def _request_foot_eof(child):
    """A failed or misdirected logout must never count as a successful close."""
    if not _nested_socket():
        return False
    try:
        windows = query("windows")
        target, _ = find_close_window_target(windows, child.pid)
        if target is None or len(windows) != 1 or not _foreground_bash(child.pid):
            return False
        # wtype cannot address an ID. Recheck focus after the /proc scan.
        windows = query("windows")
        if (find_close_window_target(windows, child.pid)[0] != target
                or len(windows) != 1 or child.poll() is not None):
            return False
        sp.run(["wtype", "-M", "ctrl", "-k", "d", "-m", "ctrl"], check=True,
               timeout=2, stdout=sp.DEVNULL, stderr=sp.DEVNULL)
        child.wait(timeout=2)
        return True
    except (sp.SubprocessError, ValueError, OSError):
        return False


def _log_window_focus(windows):
    matches = [w for w in (windows if isinstance(windows, list) else [])
               if isinstance(w, dict) and w.get("app_id") == APP]
    focused = any(w.get("is_focused") is True for w in matches)
    unique_pid = matches[0].get("pid", 0) if len(matches) == 1 and isinstance(matches[0].get("pid"), int) else 0
    print(f"[session-ipc] request=focus app_id={APP} count={len(matches)} "
          f"focused={int(focused)} unique_pid={unique_pid}", flush=True)


def find_close_window_target(windows, expected_pid, require_focus=True):
    """Return (window_id, 'ok') only for a single unambiguously matched target window."""
    if not isinstance(windows, list) or type(expected_pid) is not int or expected_pid <= 0:
        return (None, "invalid_target_query")
    matches = [w for w in windows
               if isinstance(w, dict) and w.get("app_id") == APP
               and type(w.get("pid")) is int and w["pid"] == expected_pid]
    if not matches:
        return (None, "target_missing")
    if len(matches) != 1:
        return (None, "target_ambiguous")
    win = matches[0]
    win_id = win.get("id")
    if not isinstance(win_id, int) or isinstance(win_id, bool) or win_id < 0:
        return (None, "target_id_invalid")
    if require_focus and win.get("is_focused") is not True:
        return (None, "target_unfocused")
    return (win_id, "ok")


def _request_close_foot_window(child, require_focus=True):
    """Close only an unambiguously confirmed foot window via Niri IPC."""
    if not _nested_socket():
        return (False, "invalid_nested_socket")
    try:
        windows = query("windows")
        win_id, reason = find_close_window_target(windows, child.pid, require_focus=require_focus)
        if win_id is None:
            return (False, reason)
        if child.poll() is not None:
            return (False, "already_exited")
        if not _foreground_bash(child.pid):
            return (False, "shell_not_idle")
        if (find_close_window_target(query("windows"), child.pid, require_focus)[0] != win_id
                or child.poll() is not None):
            return (False, "target_changed")
        sp.run(["niri", "msg", "action", "close-window", "--id", str(win_id)],
               check=True, timeout=2, stdout=sp.DEVNULL, stderr=sp.DEVNULL)
        child.wait(timeout=2)
        return (True, "ok")
    except (sp.SubprocessError, ValueError, OSError):
        return (False, "ipc_close_failed")


def _quit_peer(sock, pid, group):
    # Verify the connected endpoint itself, not just the pid in its filename.
    # Keep the same socket for the request and its niri-ipc Reply.
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as peer:
        peer.settimeout(3)
        peer.connect(str(sock))
        identity = peer.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, struct.calcsize("3i"))
        owner, uid, _ = struct.unpack("3i", identity)
        if owner != pid or uid != os.getuid() or os.getpgid(owner) != group:
            return False
        peer.sendall(b'{"Action":{"Quit":{"skip_confirmation":true}}}\n')
        with peer.makefile("rb") as reader:
            reply = reader.readline(1025)
        if not reply:
            return None
        return len(reply) <= 1024 and reply.endswith(b"\n") and json.loads(reply) == {"Ok": "Handled"}


def _request_desktop_quit(proc, folder, env):
    """Only the outer supervisor may quit the private Niri it started."""
    try:
        name = (folder / "quit-target").read_text(encoding="ascii")
        match = re.fullmatch(r"niri\.(wayland-\d+)\.([1-9]\d{0,9})\.sock", name)
        sock = folder.parent / name
        if (not match or not env.get("OE_PARENT") or match[1] == env["OE_PARENT"]
                or not sock.is_socket() or sock.is_symlink() or proc.poll() is not None):
            print("[session-ipc] request=quit result=invalid_target", flush=True)
            return False
        pid = int(match[2])
        if os.getpgid(pid) != proc.pid:
            print("[session-ipc] request=quit result=foreign_group", flush=True)
            return False
        confirmed = _quit_peer(sock, pid, proc.pid)
        reply = "eof" if confirmed is None else "handled" if confirmed else "rejected"
        print(f"[session-ipc] request=quit result={reply}", flush=True)
        return confirmed
    except (ValueError, OSError, KeyError, OverflowError) as exc:
        print(f"[session-ipc] request=quit error={type(exc).__name__}", flush=True)
        return False


def _finish_clients(folder, mode, rc, **children):
    # Reap the real children BEFORE publishing the atomic duration marker.
    # A successfully terminated helper cannot hide an earlier application exit.
    # Never mask foot exit 230 or SIGKILL (-9/137) as success.
    close_ipc = os.environ.get("OE_CLOSE_FOOT_VIA_IPC") == "1"
    quit_ipc = os.environ.get("OE_NIRI_QUIT_ON_EXIT") == "1"
    # A prompt can arrive well after the first bar. Check again before any
    # timed full-session logout, without recording titles or sending input.
    blocked = False
    if mode == "full" and rc == 0 and "foot" in children and "dms" in children:
        try:
            windows = query("windows")
            blocked = not isinstance(windows, list) or _dms_onboarding(windows)
            status = "invalid" if not isinstance(windows, list) else "present" if blocked else "absent"
        except (sp.SubprocessError, ValueError, OSError):
            blocked, status = True, "unavailable"
        print(f"[session-ipc] request=windows phase=end onboarding={status}", flush=True)
    for name, child in children.items():
        live = child.poll() is None
        logout = name == "foot" and os.environ.get("OE_QA_FOOT_EOF") == "1"
        closed = False
        close_reason = ""
        if logout and live and rc == 0 and not blocked:
            closed = _request_foot_eof(child)
        elif name == "foot" and close_ipc and live and rc == 0 and not blocked:
            closed, close_reason = _request_close_foot_window(child, require_focus=True)
        stop(child)
        raw = child.returncode
        print(f"[session-client] mode={mode} {name}_rc={raw} requested_stop={int(live)}", flush=True)
        if logout:
            print(f"[session-client] mode={mode} foot_eof_completed={int(closed)}", flush=True)
            if not closed or raw != 0:
                rc = rc or (raw if raw not in (0, -15, 143) else 2)
        elif name == "foot" and close_ipc:
            print(f"[session-client] mode={mode} foot_close_confirmed={int(closed)} "
                  f"foot_close_reason={close_reason or 'skipped'}", flush=True)
            if not closed or raw != 0:
                rc = rc or (raw if raw not in (0, -15, 143) else 2)
        elif not live or raw not in (0, -15, 143):
            # Explicitly preserve exit 230 (Debian foot on SIGTERM) and SIGKILL as failure.
            rc = rc or raw or 2
    if blocked and rc == 0:
        rc = 2
    if quit_ipc and rc == 0:
        sock = _nested_socket()
        if not sock or sock.parent != folder.parent:
            rc = 2
        else:
            try:
                (folder / "quit-target").write_text(sock.name, encoding="ascii")
            except OSError:
                rc = 2
    print(f"[session-client] mode={mode} exit_rc={rc}", flush=True)
    _write_duration_done(folder, rc)
    return rc


def clients(folder):
    # The parent creates a unique directory inside this user's runtime directory.
    if not os.environ.get("NIRI_SOCKET") or os.environ["WAYLAND_DISPLAY"] == os.environ["OE_PARENT"]:
        return 2
    mode = os.environ.get("OE_NIRI_MODE", "full")
    if mode not in MODES:
        return 2
    run_id = os.environ.get("OE_RUN_ID", "")
    if run_id and RUN_ID_RE.fullmatch(run_id):
        print(f"[session-meta] run_id={run_id} mode={mode} driver={1 if os.environ.get('GALLIUM_DRIVER') == 'zink' else 0} "
              f"qt_gl={1 if os.environ.get('QSG_RHI_BACKEND') == 'opengl' else 0} "
              f"zink_descriptors={os.environ.get('ZINK_DESCRIPTORS', 'unset')}", flush=True)
    try:
        duration_s = max(0, min(int(os.environ.get("OE_NIRI_DURATION", "0")), 600))
    except ValueError:
        duration_s = 0
    os.environ.pop("OE_NIRI_CLIENT", None)
    os.environ.pop("ORCHESTELLA_VK_DEBUG", None)
    os.environ.pop("ORCHESTELLA_VK_WAYLAND_TRACE", None)
    os.environ["XDG_CURRENT_DESKTOP"] = "niri"
    request = folder / "check-ipc" if os.environ.get("GALLIUM_DRIVER") == "zink" else None
    # Only the parent grants permission. A failed attempt must never open a
    # terminal, even if the helper outlives the compositor during cleanup.
    deadline = time.monotonic() + 75
    while not (folder / "start-clients").exists():
        if not folder.is_dir() or time.monotonic() >= deadline:
            return 2
        if request is not None:
            acknowledge(request)
        time.sleep(0.1)
    if mode == "niri-only":
        if not wait_for_clients(lambda: True, request, mode="niri-only"):
            (folder / "clients-failed").touch(exist_ok=False)
            return 2
        (folder / "ready").touch(exist_ok=False)
        hold = duration_s if duration_s > 0 else 10
        print(f"[session-client] mode=niri-only ready=1 hold_s={hold}", flush=True)
        rc = _wait_bounded_or_exit(lambda: None, hold, request)
        try:
            outputs = query("outputs")
            if not isinstance(outputs, dict) or not outputs:
                raise ValueError("No nested output")
            print(f"[session-ipc] request=outputs phase=end outputs_ok=1 count={len(outputs)}", flush=True)
        except (sp.TimeoutExpired, sp.CalledProcessError, ValueError, OSError):
            print("[session-ipc] request=outputs phase=end outputs_ok=0", flush=True)
            if rc == 0:
                rc = 2
        _write_duration_done(folder, rc)
        return rc
    if mode == "foot-only":
        term = sp.Popen(["foot", "--app-id=" + APP, "--title=Debian · Orchestella",
                         "--override=main.font=monospace:size=13"])
        try:
            if not wait_for_clients(lambda: term.poll() is None, request, mode="foot-only", foot_pid=term.pid):
                (folder / "clients-failed").touch(exist_ok=False)
                return 2
            (folder / "ready").touch(exist_ok=False)
            print(f"[session-client] mode=foot-only foot_alive=1", flush=True)
            if duration_s > 0:
                rc = _wait_bounded_or_exit(term.poll, duration_s, request)
                return _finish_clients(folder, mode, rc, foot=term)
            return term.wait()
        finally:
            stop(term)
    if mode in ("dms-only", "dms-diag"):
        dms_env = dms_environment(os.environ)
        preexec = None
        if mode == "dms-diag":
            try:
                import resource

                def _enable_core():
                    os.chdir(folder)
                    limit = 64 * 1024 * 1024
                    resource.setrlimit(resource.RLIMIT_CORE, (limit, limit))

                preexec = _enable_core
            except (ImportError, OSError):
                preexec = None
        shell = sp.Popen(["dms", "run"], env=dms_env, preexec_fn=preexec)
        try:
            if not wait_for_clients(lambda: shell.poll() is None, request, mode=mode):
                rc = shell.poll()
                print(f"[session-client] mode={mode} dms_alive={0 if rc is not None else 1} dms_rc={rc}", flush=True)
                (folder / "clients-failed").touch(exist_ok=False)
                return rc if (rc is not None and rc != 0) else 2
            (folder / "ready").touch(exist_ok=False)
            print(f"[session-client] mode={mode} dms_alive=1", flush=True)
            if duration_s > 0:
                rc = _wait_bounded_or_exit(shell.poll, duration_s, request)
                return _finish_clients(folder, mode, rc, dms=shell)
            if request is None:
                rc = shell.wait()
                print(f"[session-client] mode={mode} exit_rc={rc}", flush=True)
                return rc
            while shell.poll() is None:
                acknowledge(request)
                try:
                    rc = shell.wait(timeout=1)
                    print(f"[session-client] mode={mode} exit_rc={rc}", flush=True)
                    return rc
                except sp.TimeoutExpired:
                    continue
            print(f"[session-client] mode={mode} exit_rc={shell.returncode}", flush=True)
            return shell.returncode
        finally:
            stop(shell)
    term = sp.Popen(["foot", "--app-id=" + APP, "--title=Debian · Orchestella",
                     "--override=main.font=monospace:size=13"])
    try:
        shell = sp.Popen(["dms", "run"], env=dms_environment(os.environ))
        try:
            if not wait_for_clients(lambda: term.poll() is None and shell.poll() is None,
                                    request, mode="full", foot_pid=term.pid):
                (folder / "clients-failed").touch(exist_ok=False)
                return 2
            (folder / "ready").touch(exist_ok=False)
            print("[session-client] mode=full foot_alive=1 dms_alive=1", flush=True)
            if duration_s > 0:
                rc = _wait_bounded_or_exit(
                    lambda: term.poll() if term.poll() is not None else shell.poll(),
                    duration_s, request,
                )
                return _finish_clients(folder, mode, rc, foot=term, dms=shell)
            if request is None:
                return shell.wait()
            while shell.poll() is None:
                acknowledge(request)
                try:
                    return shell.wait(timeout=1)
                except sp.TimeoutExpired:
                    continue
            return shell.returncode
        finally:
            stop(shell)
    finally:
        stop(term)


def dms_environment(env):
    env = dict(env)
    if env.get("QT_QUICK_BACKEND") == "software":
        # Keep incidental GL initialization by Qt plugins off the Niri device.
        for key in ("VK_ICD_FILENAMES", "VK_DRIVER_FILES", "QSG_RHI_BACKEND", "MESA_LOADER_DRIVER_OVERRIDE"):
            env.pop(key, None)
        env.update(LIBGL_ALWAYS_SOFTWARE="1", GALLIUM_DRIVER="llvmpipe", LP_NUM_THREADS="2")
    else:
        env.update(QSG_INFO="1", QT_LOGGING_RULES="qt.rhi.general=true")
        if env.get("GALLIUM_DRIVER") == "zink":
            env["ORCHESTELLA_VK_WAYLAND_TRACE"] = "1"
    return env


def configured(env, prefix, native, qt_gl=False, zink_descriptors=None):
    env = dict(env)
    for key in ("DISPLAY", "XAUTHORITY", "WAYLAND_SOCKET", "NIRI_SOCKET", "WAYLAND_DEBUG",
                "PS1", "PROMPT_COMMAND", "BASH_ENV", "ENV", "PROMPT_DIRTRIM",
                "OE_CLOSE_FOOT_VIA_IPC", "OE_NIRI_QUIT_ON_EXIT", "OE_QA_FOOT_EOF",
                "OE_PRESENT_GL_FINISH", "OE_PRESENT_TRACE_REGIONS", "OE_PRESENT_NATIVE_CONFIG",
                "OE_PRESENT_COMPARE_READS", "OE_PRESENT_FLIP_DIAGONAL", "OE_PRESENT_SHADOW_UNROLL",
                "MESA_GL_VERSION_OVERRIDE", "MESA_GLES_VERSION_OVERRIDE", "MESA_LOADER_DRIVER_OVERRIDE",
                "VK_ICD_FILENAMES", "VK_DRIVER_FILES", "VK_ADD_DRIVER_FILES", "MESA_VK_DEVICE_SELECT",
                "ZINK_DESCRIPTORS", "ORCHESTELLA_QA_WINDOW_FD", "ORCHESTELLA_VK_TOKEN",
                "ORCHESTELLA_VK_WAYLAND_TRACE", "ORCHESTELLA_VK_PERF_TRACE"):
        env.pop(key, None)
    # Winit needs a buffer committed to the parent wl_surface to get its frame
    # callback. An independent Android overlay cannot present that surface.
    env.update(OE_PARENT=env["WAYLAND_DISPLAY"], QT_QPA_PLATFORM="wayland", WINIT_UNIX_BACKEND="wayland",
               XDG_SESSION_TYPE="wayland", QT_QUICK_BACKEND="software",
               ORCHESTELLA_VK_HOST_COMPOSITE="0")
    if qt_gl:
        env.pop("QT_QUICK_BACKEND", None)
        env["QSG_RHI_BACKEND"] = "opengl"
    env["RUST_LOG"] = "niri=info,smithay::backend::winit=debug,smithay::backend::renderer::gles=info"
    if native:
        # Select Mesa's Zink window-system integration as well as the Gallium
        # driver. The latter alone can leave EGL on the swrast Wayland loader.
        env.update(GALLIUM_DRIVER="zink", MESA_LOADER_DRIVER_OVERRIDE="zink",
                   VK_DRIVER_FILES=ICD, VK_ICD_FILENAMES=ICD,
                   ORCHESTELLA_VK_WAYLAND_TRACE="1",
                   ORCHESTELLA_VK_PERF_TRACE="1")
        if zink_descriptors:
            if zink_descriptors not in ZINK_DESC_MODES:
                raise ValueError(f"Unsupported ZINK_DESCRIPTORS mode: {zink_descriptors}")
            env["ZINK_DESCRIPTORS"] = zink_descriptors
    else:
        env.update(LIBGL_ALWAYS_SOFTWARE="1", GALLIUM_DRIVER="llvmpipe", LP_NUM_THREADS="2")
    if prefix:
        prefix = prefix.resolve(strict=True)
        if ":" in str(prefix)[len(prefix.drive):] or not prefix.is_dir():
            raise ValueError("Invalid prefix")
        lib = prefix / "lib/aarch64-linux-gnu"
        share = prefix / "share"
        qml = f"{share}/dux-qt-runtime/qml:{lib}/qt6/qml"
        env.update(PATH=str(prefix / "bin") + ":/usr/bin:/bin",
                   LD_LIBRARY_PATH=f"{lib}:{lib}/libproxy", QT_PLUGIN_PATH=f"{lib}/qt6/plugins",
                   QML2_IMPORT_PATH=qml, QML_IMPORT_PATH=qml, XDG_DATA_DIRS=f"{share}:/usr/share")
        if (share / "pipewire/client.conf").is_file():
            env.update(PIPEWIRE_CONFIG_DIR=str(share / "pipewire"),
                       PIPEWIRE_MODULE_DIR=str(lib / "pipewire-0.3"))
    return env


def prepare_profile(folder, env, icd=None):
    # DMS independently runs "niri validate" without -c. Point that check and
    # the compositor at the same private config, never the user's own profile.
    config = folder / "config"
    cfg = config / "niri" / "config.kdl"
    cfg.parent.mkdir(parents=True, mode=0o700)
    with cfg.open("x", encoding="utf-8") as output:
        output.write(CONFIG)
    # Each scratch profile would otherwise trigger both DMS 2.2 onboarding
    # windows. Do not write the user's config or close unrelated DMS windows.
    dms = config / "dms"
    dms.mkdir(mode=0o700)
    for marker in (".firstlaunch", ".changelog-2.2"):
        (dms / marker).touch(mode=0o600, exist_ok=False)
    env.update(OE_SESSION=str(folder), XDG_CONFIG_HOME=str(config),
               XDG_CACHE_HOME=str(folder / "cache"), XDG_STATE_HOME=str(folder / "state"))
    env.pop("NIRI_CONFIG", None)
    if icd is not None:
        # A local test build must not overwrite the installed guest driver.
        library = icd.resolve(strict=True)
        if not library.is_file() or library.name != "libvulkan_orchestella.so":
            raise ValueError("Expected a trusted local libvulkan_orchestella.so")
        manifest = folder / "orchestella_icd.json"
        with manifest.open("x", encoding="utf-8") as stream:
            json.dump({"file_format_version": "1.0.0",
                       "ICD": {"library_path": str(library), "api_version": "1.3.0"}}, stream)
        env.update(VK_DRIVER_FILES=str(manifest), VK_ICD_FILENAMES=str(manifest))
    return cfg


def fit_target(env, tool):
    if not tool:
        return []
    try:
        listing = sp.check_output([tool, "toplevel", "list"], env=env, timeout=4, text=True)
        return [s for s in listing.splitlines() if s.startswith("niri:")]
    except (OSError, sp.SubprocessError):
        return None


def compositor_command(folder, env, readback):
    if not readback:
        return ["niri"]
    loaders = {"aarch64": "/lib/ld-linux-aarch64.so.1", "x86_64": "/lib64/ld-linux-x86-64.so.2"}
    loader = loaders.get(os.uname().machine)
    binary = shutil.which("niri", path=env["PATH"])
    library = readback.resolve(strict=True)
    if not loader or not Path(loader).is_file() or not binary:
        raise ValueError("Readback requires Debian glibc and an installed niri")
    if library.name != "libniri_shm.so" or not library.is_file() or ":" in str(folder):
        raise ValueError("Expected a trusted local libniri_shm.so and a private runtime directory")
    # glibc's --library-path applies to this executable only. DMS, foot, and
    # processes launched with 'niri msg' inherit the normal system libraries.
    private = folder / "present"
    private.mkdir(mode=0o700)
    for name in ("libEGL.so.1", "libwayland-egl.so.1", "libwayland-egl.so"):
        (private / name).symlink_to(library)
    search = str(private)
    if env.get("LD_LIBRARY_PATH"):
        search += ":" + env["LD_LIBRARY_PATH"]
    return [loader, "--library-path", search, binary]


class DriverStartupError(Exception):
    """The hardware attempt failed before any desktop clients could start."""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--prefix", type=Path, help="trusted usr tree containing bin/niri and bin/dms")
    parser.add_argument("--fit", action="store_true", help="request a full-screen nested window")
    parser.add_argument("--qt-gl", action="store_true", help="try Qt Quick GL for DMS effects")
    parser.add_argument("--driver", action="store_true", help="try Niri on UML Zink with Wayland presentation")
    parser.add_argument("--fallback-software", action="store_true",
                        help="retry --driver once on the CPU before launching foot and DMS")
    parser.add_argument("--icd", type=Path, help="trusted local libvulkan_orchestella.so for --driver only")
    parser.add_argument("--readback", type=Path, help="trusted single-window libniri_shm.so for --driver only")
    parser.add_argument("--probe", action="store_true", help="verify hardware texture output without starting a desktop")
    parser.add_argument("--check", action="store_true", help="preflight setup/driver check only (never renders, NOT L3 pass)")
    parser.add_argument("--mode", choices=MODES, default="full",
                        help="session mode: full, niri-only (L3), foot-only (L4), dms-only (L6/L7), dms-diag")
    parser.add_argument("--duration", type=int, default=0,
                        help="bounded runtime in seconds after ready (1..600; 0=interactive)")
    parser.add_argument("--run-id", default="", help="optional run correlation ID [A-Za-z0-9._-]{1,48}")
    parser.add_argument("--qa-foot-eof", action="store_true",
                        help="timed software QA only: log out the owned focused Bash shell using Ctrl+D")
    parser.add_argument("--qa-close-foot", action="store_true",
                        help="timed software QA only: close the owned idle terminal by window ID")
    parser.add_argument("--qa-quit", action="store_true", help="request quit on the nested QA desktop")
    parser.add_argument("--trace-regions", action="store_true", help="trace isolated readback colors")
    parser.add_argument("--gl-finish", action="store_true", help="finish draws before isolated readback")
    parser.add_argument("--compare-reads", action="store_true",
                        help="trace RGBA/BGRA/RGBA on the same frame, presenting only the first read")
    parser.add_argument("--flip-diagonal", action="store_true",
                        help="change only the instanced strip diagonal in an isolated Niri overview")
    parser.add_argument("--shadow-unroll", action="store_true",
                        help="expand the four original Niri 26.04 shadow samples in their original order")
    parser.add_argument("--native-config", action="store_true",
                        help="compare the original EGL format selection in a timed readback run")
    parser.add_argument("--zink-descriptors", choices=ZINK_DESC_MODES, default=None,
                        help="explicit A/B override for ZINK_DESCRIPTORS with --driver only")
    args = parser.parse_args()
    if (args.icd or args.readback) and not args.driver:
        parser.error("--icd and --readback require --driver")
    if args.zink_descriptors and not args.driver:
        parser.error("--zink-descriptors requires --driver")
    if args.mode == "dms-diag" and (args.driver or args.qt_gl):
        parser.error("--mode dms-diag runs software DMS independently (omit --driver and --qt-gl)")
    if args.duration < 0 or args.duration > 600:
        parser.error("--duration must be between 0 and 600 seconds")
    if args.qa_foot_eof and args.qa_close_foot:
        parser.error("choose a single QA terminal exit method")
    if args.flip_diagonal or args.shadow_unroll:
        option = "--shadow-unroll" if args.shadow_unroll else "--flip-diagonal"
        if (args.mode != "niri-only" or not args.compare_reads or args.native_config or args.gl_finish
                or args.zink_descriptors or args.fallback_software or (args.flip_diagonal and args.shadow_unroll)):
            parser.error(f"{option} requires niri-only --compare-reads without other presenter overrides")
    if (args.trace_regions or args.gl_finish or args.native_config or args.compare_reads) and (
            not args.readback or not args.run_id or not args.duration or args.check or args.probe):
        parser.error("presenter diagnostics require a timed, named --driver --readback session")
    if (args.qa_foot_eof or args.qa_close_foot or args.qa_quit) and (
                             not args.run_id or not args.duration or args.driver or args.check
                             or args.mode not in ("full", "foot-only")):
        parser.error("QA exit requires a timed, named software foot-only or full session")
    if args.run_id and not RUN_ID_RE.fullmatch(args.run_id):
        parser.error("--run-id must match [A-Za-z0-9._-]{1,48}")
    if args.probe and (args.check or not args.driver):
        parser.error("--probe requires --driver and cannot be combined with --check")
    if args.fallback_software and (not args.driver or args.check or args.probe):
        parser.error("--fallback-software requires --driver without --check or --probe")
    if not sys.platform.startswith("linux"):
        parser.error("Run this utility in a Linux Wayland session.")
    if os.geteuid() == 0:
        parser.error("Start from a normal user terminal inside Wayland.")
    os.umask(0o077)
    runtime = Path(os.environ.get("XDG_RUNTIME_DIR", ""))
    parent = os.environ.get("WAYLAND_DISPLAY", "")
    if (not runtime.is_absolute() or runtime.stat().st_uid != os.getuid()
            or runtime.stat().st_mode & 0o077 or not parent or "/" in parent
            or not (runtime / parent).is_socket()):
        parser.error("A private runtime directory and live parent Wayland socket are required.")
    if os.environ.get("OE_NIRI_CLIENT") == "1":
        return clients(Path(os.environ["OE_SESSION"]))
    try:
        return run_session(parser, args, runtime)
    except DriverStartupError as exc:
        if not args.fallback_software:
            parser.error(f"{exc}. Retry with --qt-gl alone for software rendering.")
        print(f"Hardware startup failed ({exc}). Retrying once with llvmpipe.", file=sys.stderr, flush=True)
    # Rebuild from the original parent environment in a fresh private profile.
    args.driver = args.fallback_software = False
    args.icd = args.readback = None
    return run_session(parser, args, runtime)


def emit_session_client_evidence(folder, mode, *, max_lines=30):
    """Persist sanitized IPC/client/DMS evidence from TemporaryDirectory before cleanup."""
    entries = read_client_log_tail(folder, max_lines=max_lines)
    for entry in entries:
        if entry.startswith(("[session-ipc]", "[session-client]", "[session-meta]")):
            print(entry, flush=True)
        elif mode in ("dms-only", "dms-diag"):
            print(f"ClientLog: {entry}", flush=True)


def _format_session_exit(mode, detail, run_id=""):
    parts = [f"[session-exit] mode={mode}", f"rc={detail['rc']}"]
    if run_id:
        parts.append(f"run_id={run_id}")
    if detail.get("client_rc") is not None:
        parts.append(f"client_rc={detail['client_rc']}")
    if detail.get("proc_rc") is not None:
        parts.append(f"proc_rc={detail['proc_rc']}")
    parts.append(f"reason={detail.get('reason') or 'unknown'}")
    parts.append(f"group_gone={1 if detail.get('group_gone', False) else 0}")
    parts.append(f"exit_cleanup_ok={1 if detail.get('cleanup_ok', False) else 0}")
    return " ".join(parts)


def required_tools_for_mode(mode):
    if mode == "niri-only":
        return ("niri", "dbus-run-session")
    if mode == "foot-only":
        return ("niri", "foot", "dbus-run-session")
    if mode in ("dms-only", "dms-diag"):
        return ("niri", "dms", "dbus-run-session")
    return ("niri", "dms", "foot", "dbus-run-session")


def run_session(parser, args, runtime):
    mode = getattr(args, "mode", "full")
    duration_s = getattr(args, "duration", 0)
    run_id = getattr(args, "run_id", "")
    zink_desc = getattr(args, "zink_descriptors", None)
    env = configured(os.environ, args.prefix, args.driver, args.qt_gl, zink_descriptors=zink_desc)
    env["OE_NIRI_MODE"] = mode
    env["OE_NIRI_DURATION"] = str(duration_s)
    if getattr(args, "qa_close_foot", False):
        env["OE_CLOSE_FOOT_VIA_IPC"] = "1"
    if getattr(args, "qa_quit", False):
        env["OE_NIRI_QUIT_ON_EXIT"] = "1"
    if args.driver and args.readback:
        if getattr(args, "compare_reads", False):
            env["OE_PRESENT_COMPARE_READS"] = "1"
        if getattr(args, "flip_diagonal", False):
            env["OE_PRESENT_FLIP_DIAGONAL"] = "1"
        if getattr(args, "shadow_unroll", False):
            env["OE_PRESENT_SHADOW_UNROLL"] = "1"
        if getattr(args, "trace_regions", False) or getattr(args, "compare_reads", False):
            env["OE_PRESENT_TRACE_REGIONS"] = "1"
        if getattr(args, "gl_finish", False):
            env["OE_PRESENT_GL_FINISH"] = "1"
        if getattr(args, "native_config", False):
            env["OE_PRESENT_NATIVE_CONFIG"] = "1"
    if getattr(args, "qa_foot_eof", False):
        if not shutil.which("wtype", path=env["PATH"]):
            parser.error("Missing wtype for the optional terminal logout")
        env["OE_QA_FOOT_EOF"] = "1"
    if run_id:
        env["OE_RUN_ID"] = run_id
    else:
        env.pop("OE_RUN_ID", None)
    for name in required_tools_for_mode(mode):
        if not shutil.which(name, path=env["PATH"]):
            parser.error(f"Missing {name}. Install trusted packages before starting.")
    if run_id:
        print(f"[session-meta] run_id={run_id} mode={mode} driver={1 if args.driver else 0} "
              f"qt_gl={1 if args.qt_gl else 0} zink_descriptors={zink_desc or 'unset'}", flush=True)
    with tempfile.TemporaryDirectory(prefix="oe-niri-", dir=runtime) as temp:
        folder = Path(temp)
        try:
            cfg = prepare_profile(folder, env, args.icd)
            compositor = compositor_command(folder, env, args.readback)
        except (OSError, ValueError) as exc:
            parser.error(str(exc))
        sp.run(["niri", "validate", "-c", str(cfg)], check=True, env=env, timeout=15)
        if args.driver:
            try:
                gpu = check_driver(env, Path("/proc/cmdline").read_bytes())
            except (OSError, ValueError) as exc:
                raise DriverStartupError(str(exc)) from exc
            if gpu:
                print(f"UML Vulkan device: {gpu}. Niri renderer still unverified.", flush=True)
            else:
                print("vulkaninfo unavailable. Device verification requires a live Niri session.", flush=True)
        if args.check:
            print("Configuration accepted. Rendering has not been tested (preflight only, NOT L3 pass).")
            return 0
        if args.driver:
            try:
                check_pixels(env, Path(__file__).resolve().with_name("niri_gles_probe.py"))
            except ValueError as exc:
                raise DriverStartupError(str(exc)) from exc
            if args.probe:
                return 0
        fit = shutil.which("wlrctl", path=env["PATH"]) if args.fit else None
        if fit_target(env, fit) != []:
            fit = None
        print("Starting a nested Wayland desktop. Press Ctrl+C here to close.", flush=True)
        evidence = []
        diag_tail = []
        reader = None
        delayed = threading.Event()
        fault = Future()
        deadline = None
        request = folder / "check-ipc"
        permit = folder / "start-clients"
        waiting = args.fallback_software
        # An empty Niri window can be flat. With readback the roleless EGL
        # surface is not the user's Winit window.
        frames = ({"[uml-vk] presenter=readback"} if args.readback else
                  {"[uml-vk] wayland=flat", "[uml-vk] wayland=mixed"})
        if not waiting:
            permit.touch(exist_ok=False)
        if args.driver:
            print("GPU test: unresponsive nested sessions will close automatically.", flush=True)
        home = Path(env.get("HOME", ""))
        cwd = home if home.is_absolute() and home.is_dir() and os.access(home, os.R_OK | os.X_OK) else folder
        proc = sp.Popen(["dbus-run-session", "--", *compositor, "-c", str(cfg), "--",
                         "/bin/sh", "-c", 'exec env OE_NIRI_CLIENT=1 "$@" >"$OE_SESSION/client.log" 2>&1',
                         "nested", sys.executable, "-I", str(Path(__file__).resolve())],
                        stderr=sp.PIPE, env=env, cwd=cwd, start_new_session=True)
        try:
            quit_log = threading.Event()
            reader = threading.Thread(target=monitor, args=(proc.stderr, evidence, delayed, fault, diag_tail, quit_log),
                                      daemon=True)
            reader.start()
            for tick in range(150):
                if proc.poll() is not None:
                    if args.driver:
                        reader.join(timeout=1)
                        check_fault(fault)
                        stage = failure_stage("\n".join(evidence))
                        # dbus-run-session maps signal exits to 128 + signum.
                        if proc.returncode == 0 or any(proc.returncode in (-sig, 128 + sig)
                                                       for sig in (signal.SIGHUP, signal.SIGINT, signal.SIGTERM)):
                            waiting = False
                        raise ValueError(f"Niri exited during {stage}")
                    raise ValueError("Software desktop exited before the terminal and DMS panel were ready")
                if (folder / "clients-failed").exists():
                    raise ValueError("Nested clients exited or Niri IPC did not respond")
                if args.driver:
                    check_fault(fault)
                    deadline = check_stall(request, delayed, deadline)
                    first_frame = waiting and not frames.isdisjoint(evidence)
                    trace = "\n".join(evidence)
                    status = driver_status(trace, folder, args.qt_gl, require_device=gpu is None,
                                           first_frame=first_frame)
                    if first_frame:
                        check_fault(fault)
                        waiting = False  # Irrevocable, even before both clients report ready.
                        permit.touch(exist_ok=False)
                    elif waiting and tick >= 40:  # Leave 55 seconds for the client checks.
                        raise ValueError("Timed out waiting for the first Wayland frame")
                    if args.readback and "[uml-vk] presenter=readback" not in trace:
                        status = None
                else:
                    status = "Software mode requested." if (folder / "ready").exists() else None
                if status:
                    if fit and len(fit_target(env, fit) or []) == 1:
                        sp.run([fit, "toplevel", "fullscreen", "app_id:niri"], env=env, timeout=4)
                    if mode == "full":
                        print("niri: foot and dms:bar detected on nested Wayland.", flush=True)
                    elif mode == "niri-only":
                        print("niri: solo compositor IPC ready on nested Wayland.", flush=True)
                    elif mode == "foot-only":
                        print("niri: foot detected on nested Wayland.", flush=True)
                    else:
                        print("niri: dms:bar detected on nested Wayland.", flush=True)
                    print(status, flush=True)
                    effective_dur = duration_s if duration_s > 0 else (10 if mode == "niri-only" else 0)
                    if not args.driver:
                        detail = wait_for_software_desktop_detail(
                            proc, folder, duration_s=effective_dur,
                            quit_env=env if getattr(args, "qa_quit", False) else None, quit_log=quit_log)
                        reader.join(timeout=1)
                        check_fault(fault)
                        rc = detail["rc"]
                        if mode == "dms-diag":
                            crashed = emit_dms_diag_report(folder, rc)
                            if crashed:
                                detail["rc"] = 2
                                detail["cleanup_ok"] = False
                                detail["reason"] = "dms_crash"
                            print(_format_session_exit(mode, detail, run_id=run_id), flush=True)
                            return 2 if crashed else rc
                        emit_session_client_evidence(folder, mode, max_lines=30)
                        print(_format_session_exit(mode, detail, run_id=run_id), flush=True)
                        return rc
                    detail = wait_for_desktop_detail(
                        proc, reader, fault, request, delayed, deadline,
                        folder=folder, duration_s=effective_dur,
                    )
                    rc = detail["rc"]
                    emit_session_client_evidence(folder, mode, max_lines=30)
                    print(_format_session_exit(mode, detail, run_id=run_id), flush=True)
                    return rc
                time.sleep(0.5)
            stage = failure_stage("\n".join(evidence)) if args.driver else "nested terminal and DMS panel"
            raise ValueError(f"Timed out waiting for {stage}")
        except ValueError as exc:
            stop_session(proc)
            if reader is not None:
                reader.join(timeout=1)
            if mode == "dms-diag":
                emit_dms_diag_report(folder, proc.poll())
            else:
                emit_failure_diagnostics(folder, diag_tail)
            if waiting:
                raise DriverStartupError(str(exc)) from exc
            hint = " Retry with --qt-gl alone for software rendering." if args.driver else ""
            print(f"{exc}.{hint}", file=sys.stderr)
            err_detail = {
                "rc": 2,
                "client_rc": None,
                "proc_rc": proc.poll(),
                "reason": "session_error",
                "group_gone": _group_gone(proc.pid),
                "cleanup_ok": False,
            }
            print(_format_session_exit(mode, err_detail, run_id=run_id), flush=True)
            return 2
        finally:
            if proc.poll() is None or not _group_gone(proc.pid):
                stop_session(proc)


if __name__ == "__main__":
    def interrupt(*_args):
        raise KeyboardInterrupt

    if hasattr(signal, "SIGHUP"):
        signal.signal(signal.SIGHUP, interrupt)
    signal.signal(signal.SIGTERM, interrupt)
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(130)
