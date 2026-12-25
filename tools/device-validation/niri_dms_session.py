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
"""
import argparse
from concurrent.futures import Future
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess as sp
import sys
import tempfile
import threading
import time

APP = "orchestella-nested"
ICD = "/etc/orchestella/vulkan/orchestella_icd.json"
BRIDGE = "Orchestella Virtual Vulkan GPU (Host NDK)"
QUEUE_RECEIPT = re.compile(r"\[uml-vk\] queue seq=[0-9]{1,10} wait=[0-9]{1,20} signal=[0-9]{1,20} "
                           r"same=[01] commands=[0-9]{1,10} result=-?[0-9]{1,11}")
RECEIPT = re.compile(r"\[uml-vk\] (?:device=(?:integrated|discrete|cpu|other)|"
                     r"presenter=(?:window|reading|swapping|readback|flat|mixed|failed)|"
                     r"swapchain=(?:wayland|overlay|headless)|waiting=(?:fence|semaphore)|"
                     r"submit=(?:legacy|sync2) timeline=[01] result=-?[0-9]{1,11}|"
                     r"timeline target=[0-9]{1,20} current=[0-9]{1,20} count=[0-9]{1,10}|"
                     r"last_ok seq=[0-9]{1,10} kind=(?:legacy|sync2|wsi_rb|wsi_acq) sig=[0-9]{1,20} cmds=[0-9]{1,10}|"
                     r"first_fail op=[a-z0-9_]{1,23} stage=[a-z0-9_]{1,23} seq=[0-9]{1,10} vr=-?[0-9]{1,11}|"
                     r"qdetail seq=[0-9]{1,10} kind=(?:legacy|sync2|wsi_rb|wsi_acq) tl=[01] wait=[0-9]{1,20} "
                     r"sig=[0-9]{1,20} same=[01] cmds=[0-9]{1,10} vr=-?[0-9]{1,11}|"
                     r"sync seq=[0-9]{1,10} ok=[0-9]{1,10} fail_vr=-?[0-9]{1,11} op=[a-z0-9_]{1,23}|"
                     r"wsi img=[0-9]{1,3} w=[0-9]{1,5} h=[0-9]{1,5} acq=[01] wl_busy=[01] gpu_busy=[01] "
                     r"direct=[0-9]{1,10} readback=[0-9]{1,10} vr=-?[0-9]{1,11}|"
                     r"perf frames=[0-9]{1,10} direct=[0-9]{1,10} readback=[0-9]{1,10} copies=[0-9]{1,10} "
                     r"rpcs=[0-9]{1,20} bytes=[0-9]{1,20} p50=[0-9]{1,10} p95=[0-9]{1,10} max=[0-9]{1,10} "
                     r"flat=[0-9]{1,10} same=[0-9]{1,10} resizes=[0-9]{1,10}|"
                     r"descriptors=failed|wayland=(?:flat|mixed|failed))")
CONFIG = """xwayland-satellite { off; }
hotkey-overlay { skip-at-startup; }
layout {
    gaps 8
    default-column-width { proportion 0.5; }
    focus-ring { width 2; active-color "#b4a4fc"; }
}
animations { off; }
binds {
    Mod+Return { spawn "foot"; }
    Mod+Left { focus-column-left; }
    Mod+Right { focus-column-right; }
    Mod+F { maximize-column; }
    Mod+Shift+F { fullscreen-window; }
    Mod+Shift+E { quit; }
}
"""


def ready(windows, layers):
    """Count only our own nested terminal and the shell's actual named surfaces."""
    return (any(w.get("app_id") == APP for w in windows)
            and any(layer.get("namespace") == "dms:bar" for layer in layers))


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


def wait_for_desktop(proc, reader, fault, request, delayed, deadline):
    """Monitor late device errors even after the nested shell has rendered."""
    while proc.poll() is None:
        check_fault(fault)
        deadline = check_stall(request, delayed, deadline)
        try:
            proc.wait(timeout=1)
        except sp.TimeoutExpired:
            continue
    # A final receipt can arrive concurrently with a clean process exit.
    reader.join(timeout=1)
    check_fault(fault)
    return proc.returncode


def emit_failure_diagnostics(folder, diag_tail=None):
    """Print bounded, redacted failure cues before TemporaryDirectory cleans up."""
    for entry in (diag_tail or ())[-12:]:
        print(f"NiriDiag: {entry}", file=sys.stderr, flush=True)
    client_log = folder / "client.log"
    try:
        if not client_log.is_file():
            return
        with client_log.open("rb") as stream:
            size = stream.seek(0, os.SEEK_END)
            stream.seek(size - 16384 if size > 16384 else 0)
            tail = stream.read(16384).decode(errors="replace")
    except OSError:
        return
    lines = []
    for raw in tail.splitlines():
        line = raw.strip()
        if not line or "ORCHESTELLA_VK_TOKEN" in line or "token=" in line:
            continue
        lines.append(line[:256])
    for entry in lines[-20:]:
        print(f"ClientLog: {entry}", file=sys.stderr, flush=True)


def monitor(stream, evidence, delayed=None, fault=None, diag_tail=None):
    """Drain stderr throughout the session. Only keep bounded startup cues in memory."""
    queued = 0
    with stream:
        for raw in iter(lambda: stream.readline(8192), b""):
            line = raw.decode(errors="replace").strip()
            # The bounded startup buffer may already be full. Keep the first
            # terminal failure separately and keep draining the stream.
            if fault is not None and not fault.done():
                if (((RECEIPT.fullmatch(line) or QUEUE_RECEIPT.fullmatch(line))
                        and (line.endswith(" result=-4") or line.endswith(" vr=-4")))):
                    fault.set_result("Vulkan device lost (VK_ERROR_DEVICE_LOST)")
                elif line in {"[uml-vk] wayland=failed", "[uml-vk] presenter=failed"}:
                    fault.set_result("Vulkan frame presentation failed")
                elif line == "[uml-vk] descriptors=failed":
                    fault.set_result("Vulkan descriptor update failed")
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
                     "[uml-vk] sync ", "[uml-vk] wsi ", "[uml-vk] perf ")):
                print(f"Niri {line}", flush=True)
                if len(evidence) < 48 and line not in evidence:
                    evidence.append(line)
                continue
            if delayed is not None and RECEIPT.fullmatch(line) and line.startswith("[uml-vk] timeline "):
                if line.endswith(" count=1"):
                    target, current = (int(field.split("=")[1]) for field in line.split()[2:4])
                    if current < target <= queued:
                        delayed.set()
                queued = 0
            if diag_tail is not None and len(diag_tail) < 12:
                if (any(marker in line for marker in ("MESA: warning:", "MESA: error:", "ERROR", "WARN"))
                        and "hostfs=" not in line and "dir=" not in line and "token=" not in line):
                    clipped = line[:256]
                    if clipped not in diag_tail:
                        diag_tail.append(clipped)
            if len(evidence) >= 48:
                continue
            if RECEIPT.fullmatch(line) and line not in evidence:
                evidence.append(line)
                print(f"Niri {line}", flush=True)
                continue
            if any(marker in line for marker in ("Winit backend:", "GL Version:", "GL Renderer:",
                                                 "QueuePresent failed", "CreateSwapchain", "eglInitialize",
                                                 "EGL_BAD_", "eglCreate", "failed to choose pdev",
                                                 "failed to create dri2 screen")):
                if line[:512] not in evidence:
                    evidence.append(line[:512])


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


def wait_for_clients(alive, request=None):
    # A first Zink shader compile or swap can temporarily stall the IPC loop.
    # Retry individual queries while both children are live, within one budget.
    deadline = time.monotonic() + 55
    while alive() and time.monotonic() < deadline:
        if request is not None:
            acknowledge(request)
        try:
            if ready(query("windows"), query("layers")):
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
            proc.wait()


def stop_session(proc, grace=3):
    """The private group can outlive its dbus-run-session leader."""
    try:
        os.killpg(proc.pid, signal.SIGTERM)
        deadline = time.monotonic() + grace
        while time.monotonic() < deadline:
            proc.poll()  # reap the leader even if a child is still blocked
            os.killpg(proc.pid, 0)
            time.sleep(0.05)
        os.killpg(proc.pid, signal.SIGKILL)
    except ProcessLookupError:
        pass
    stop(proc)


def clients(folder):
    # The parent creates a unique directory inside this user's runtime directory.
    if not os.environ.get("NIRI_SOCKET") or os.environ["WAYLAND_DISPLAY"] == os.environ["OE_PARENT"]:
        return 2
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
    term = sp.Popen(["foot", "--app-id=" + APP, "--title=Debian · Orchestella",
                     "--override=main.font=monospace:size=13"])
    try:
        shell = sp.Popen(["dms", "run"], env=dms_environment(os.environ))
        try:
            if not wait_for_clients(lambda: term.poll() is None and shell.poll() is None, request):
                (folder / "clients-failed").touch(exist_ok=False)
                return 2
            (folder / "ready").touch(exist_ok=False)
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


def configured(env, prefix, native, qt_gl=False):
    env = dict(env)
    for key in ("DISPLAY", "XAUTHORITY", "WAYLAND_SOCKET", "NIRI_SOCKET", "WAYLAND_DEBUG",
                "MESA_GL_VERSION_OVERRIDE", "MESA_GLES_VERSION_OVERRIDE", "MESA_LOADER_DRIVER_OVERRIDE",
                "VK_ICD_FILENAMES", "VK_DRIVER_FILES", "VK_ADD_DRIVER_FILES", "MESA_VK_DEVICE_SELECT",
                "ZINK_DESCRIPTORS", "ORCHESTELLA_QA_WINDOW_FD", "ORCHESTELLA_VK_TOKEN",
                "ORCHESTELLA_VK_WAYLAND_TRACE"):
        env.pop(key, None)
    # Winit needs a buffer committed to the parent wl_surface to get its frame
    # callback. An independent Android overlay cannot present that surface.
    env.update(OE_PARENT=env["WAYLAND_DISPLAY"], QT_QPA_PLATFORM="wayland", WINIT_UNIX_BACKEND="wayland",
               XDG_SESSION_TYPE="wayland", QT_QUICK_BACKEND="software",
               ORCHESTELLA_VK_HOST_COMPOSITE="0")
    if qt_gl:
        env.pop("QT_QUICK_BACKEND", None)
        env["QSG_RHI_BACKEND"] = "opengl"
    if native:
        # Select Mesa's Zink window-system integration as well as the Gallium
        # driver. The latter alone can leave EGL on the swrast Wayland loader.
        env.update(GALLIUM_DRIVER="zink", MESA_LOADER_DRIVER_OVERRIDE="zink",
                   VK_DRIVER_FILES=ICD, VK_ICD_FILENAMES=ICD,
                   ORCHESTELLA_VK_WAYLAND_TRACE="1",
                   RUST_LOG="niri=info,smithay::backend::winit=debug,smithay::backend::renderer::gles=info")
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
    parser.add_argument("--check", action="store_true", help="check setup and requested driver without rendering")
    args = parser.parse_args()
    if (args.icd or args.readback) and not args.driver:
        parser.error("--icd and --readback require --driver")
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


def run_session(parser, args, runtime):
    env = configured(os.environ, args.prefix, args.driver, args.qt_gl)
    for name in ("niri", "dms", "foot", "dbus-run-session"):
        if not shutil.which(name, path=env["PATH"]):
            parser.error(f"Missing {name}. Install trusted packages before starting.")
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
            print("Configuration accepted. Rendering has not been tested.")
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
        proc = sp.Popen(["dbus-run-session", "--", *compositor, "-c", str(cfg), "--",
                         "/bin/sh", "-c", 'exec env OE_NIRI_CLIENT=1 "$@" >"$OE_SESSION/client.log" 2>&1',
                         "nested", sys.executable, "-I", str(Path(__file__).resolve())],
                        stderr=sp.PIPE if args.driver else None, env=env, start_new_session=True)
        try:
            if args.driver:
                reader = threading.Thread(target=monitor, args=(proc.stderr, evidence, delayed, fault, diag_tail), daemon=True)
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
                    print("niri: foot and dms:bar detected on nested Wayland.", flush=True)
                    print(status, flush=True)
                    if not args.driver:
                        return proc.wait()
                    return wait_for_desktop(proc, reader, fault, request, delayed, deadline)
                time.sleep(0.5)
            stage = failure_stage("\n".join(evidence)) if args.driver else "nested terminal and DMS panel"
            raise ValueError(f"Timed out waiting for {stage}")
        except ValueError as exc:
            if args.driver and reader is not None:
                reader.join(timeout=1)
            emit_failure_diagnostics(folder, diag_tail)
            if waiting:
                raise DriverStartupError(str(exc)) from exc
            hint = " Retry with --qt-gl alone for software rendering." if args.driver else ""
            print(f"{exc}.{hint}", file=sys.stderr)
            return 2
        finally:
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
