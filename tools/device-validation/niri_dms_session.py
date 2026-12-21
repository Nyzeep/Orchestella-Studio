#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Run with python3 -I in a normal user's Wayland terminal. Installs nothing.

Requires a compatible niri, DMS, foot, dbus-run-session and an existing Wayland
desktop. Optional --prefix points to a trusted private usr tree on Debian arm64.
Use --fit to request fullscreen via wlrctl when there was no prior niri window.
Use --driver for Niri on the managed UML Vulkan bridge (requires vulkaninfo).
Add --qt-gl to try Zink in DMS too. Use --qt-gl alone for CPU rendering.
Close the nested window or press Ctrl+C in the parent terminal to finish.
"""
import argparse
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
CONFIG = """xwayland-satellite { off; }
hotkey-overlay { skip-at-startup; }
layout {
    gaps 8
    default-column-width { proportion 0.56; }
    focus-ring { width 2; active-color "#b4a4fc"; }
}
animations { off; }
binds {
    Mod+Return { spawn "foot"; }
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
    return renderer_kind(re.findall(r"OpenGL VENDOR: .*? RENDERER: (.*?) VERSION: ", trace))


def monitor(stream, evidence):
    """Drain stderr throughout the session. Only keep bounded startup cues in memory."""
    with stream:
        for raw in iter(lambda: stream.readline(8192), b""):
            if len(evidence) >= 32:
                continue
            line = raw.decode(errors="replace").strip()
            if any(marker in line for marker in ("Winit backend:", "GL Version:", "GL Renderer:",
                                                 "QueuePresent failed", "CreateSwapchain", "eglInitialize",
                                                 "EGL_BAD_", "eglCreate", "failed to choose pdev",
                                                 "failed to create dri2 screen")):
                if line[:512] not in evidence:
                    evidence.append(line[:512])


def failure_stage(trace):
    if "QueuePresent failed" in trace:
        return "Vulkan present"
    if "failed to choose pdev" in trace:
        return "Zink device selection"
    if any(key in trace for key in ("eglInitialize", "EGL_BAD_", "eglCreate", "failed to create dri2 screen")):
        return "EGL initialization"
    if "GL Renderer:" in trace:
        return "nested window or clients"
    return "Niri startup"


def driver_status(trace, folder, qt_gl):
    renderer = niri_renderer(trace)
    if "QueuePresent failed" in trace:
        raise ValueError("Vulkan present failed")
    if renderer == "software":
        raise ValueError("Niri selected software rendering")
    if not (folder / "ready").exists():
        return None
    if renderer != "zink":
        raise ValueError("Missing Smithay Wayland GLES 3 Zink evidence")
    dms = "software requested"
    if qt_gl:
        try:
            with (folder / "client.log").open("rb") as stream:
                dms = qt_renderer(stream.read(256 * 1024).decode(errors="replace"))
        except OSError:
            dms = "unverified"
    return f"Niri=Zink (Wayland, GLES 3), DMS={dms}. Check visible content and input separately."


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
    except (OSError, sp.SubprocessError) as exc:
        raise ValueError("Cannot query the UML Vulkan bridge with vulkaninfo") from exc
    gpu = physical_gpu(summary)
    if not gpu:
        raise ValueError("Expected one integrated or discrete GPU on the UML Vulkan bridge")
    return gpu


def query(kind):
    return json.loads(sp.check_output(["niri", "msg", "--json", kind], timeout=4))


def wait_for_clients(alive):
    # A first Zink shader compile or swap can temporarily stall the IPC loop.
    # Retry individual queries while both children are live, within one budget.
    deadline = time.monotonic() + 55
    while alive() and time.monotonic() < deadline:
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
    os.environ["XDG_CURRENT_DESKTOP"] = "niri"
    term = sp.Popen(["foot", "--app-id=" + APP, "--title=Debian · Orchestella",
                     "--override=main.font=monospace:size=13"])
    try:
        shell = sp.Popen(["dms", "run"], env=dms_environment(os.environ))
        try:
            if not wait_for_clients(lambda: term.poll() is None and shell.poll() is None):
                (folder / "clients-failed").touch(exist_ok=False)
                return 2
            (folder / "ready").touch(exist_ok=False)
            return shell.wait()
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
    return env


def configured(env, prefix, native, qt_gl=False):
    env = dict(env)
    for key in ("DISPLAY", "XAUTHORITY", "WAYLAND_SOCKET", "NIRI_SOCKET", "WAYLAND_DEBUG",
                "MESA_GL_VERSION_OVERRIDE", "MESA_GLES_VERSION_OVERRIDE", "MESA_LOADER_DRIVER_OVERRIDE",
                "VK_ICD_FILENAMES", "VK_DRIVER_FILES", "VK_ADD_DRIVER_FILES", "MESA_VK_DEVICE_SELECT",
                "ZINK_DESCRIPTORS", "ORCHESTELLA_QA_WINDOW_FD", "ORCHESTELLA_VK_TOKEN"):
        env.pop(key, None)
    # Winit needs a buffer committed to the parent wl_surface to get its frame
    # callback. An independent Android overlay cannot present that surface.
    env.update(OE_PARENT=env["WAYLAND_DISPLAY"], QT_QPA_PLATFORM="wayland",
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
                   ORCHESTELLA_VK_DEBUG="1",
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


def prepare_profile(folder, env):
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
    return cfg


def fit_target(env, tool):
    if not tool:
        return []
    try:
        listing = sp.check_output([tool, "toplevel", "list"], env=env, timeout=4, text=True)
        return [s for s in listing.splitlines() if s.startswith("niri:")]
    except (OSError, sp.SubprocessError):
        return None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--prefix", type=Path, help="trusted usr tree containing bin/niri and bin/dms")
    parser.add_argument("--fit", action="store_true", help="request a full-screen nested window")
    parser.add_argument("--qt-gl", action="store_true", help="try Qt Quick GL for DMS effects")
    parser.add_argument("--driver", action="store_true", help="try Niri on UML Zink with Wayland presentation")
    parser.add_argument("--check", action="store_true", help="check setup and requested driver without rendering")
    args = parser.parse_args()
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
    env = configured(os.environ, args.prefix, args.driver, args.qt_gl)
    for name in ("niri", "dms", "foot", "dbus-run-session"):
        if not shutil.which(name, path=env["PATH"]):
            parser.error(f"Missing {name}. Install trusted packages before starting.")
    with tempfile.TemporaryDirectory(prefix="oe-niri-", dir=runtime) as temp:
        folder = Path(temp)
        cfg = prepare_profile(folder, env)
        sp.run(["niri", "validate", "-c", str(cfg)], check=True, env=env, timeout=15)
        if args.driver:
            try:
                gpu = check_driver(env, Path("/proc/cmdline").read_bytes())
            except (OSError, ValueError) as exc:
                parser.error(f"{exc}. Retry with --qt-gl alone for software rendering.")
            print(f"UML Vulkan device: {gpu}. Niri renderer still unverified.", flush=True)
        if args.check:
            print("Configuration accepted. Rendering has not been tested.")
            return 0
        fit = shutil.which("wlrctl", path=env["PATH"]) if args.fit else None
        if fit_target(env, fit) != []:
            fit = None
        print("Starting a nested Wayland desktop. Press Ctrl+C here to close.", flush=True)
        evidence = []
        proc = sp.Popen(["dbus-run-session", "--", "niri", "-c", str(cfg), "--",
                         "/bin/sh", "-c", 'exec env OE_NIRI_CLIENT=1 "$@" >"$OE_SESSION/client.log" 2>&1',
                         "nested", sys.executable, "-I", str(Path(__file__).resolve())],
                        stderr=sp.PIPE if args.driver else None, env=env, start_new_session=True)
        try:
            if args.driver:
                reader = threading.Thread(target=monitor, args=(proc.stderr, evidence), daemon=True)
                reader.start()
            for _ in range(150):
                if proc.poll() is not None:
                    if args.driver:
                        reader.join(timeout=1)
                        stage = failure_stage("\n".join(evidence))
                        raise ValueError(f"Niri exited during {stage}")
                    return 2
                if (folder / "clients-failed").exists():
                    raise ValueError("Nested clients exited or Niri IPC did not respond")
                if args.driver:
                    status = driver_status("\n".join(evidence), folder, args.qt_gl)
                else:
                    status = "Software mode requested." if (folder / "ready").exists() else None
                if status:
                    if fit and len(fit_target(env, fit) or []) == 1:
                        sp.run([fit, "toplevel", "fullscreen", "app_id:niri"], env=env, timeout=4)
                    print("niri: foot and dms:bar detected on nested Wayland.", flush=True)
                    print(status, flush=True)
                    return proc.wait()
                time.sleep(0.5)
            stage = failure_stage("\n".join(evidence)) if args.driver else "nested terminal and DMS panel"
            raise ValueError(f"Timed out waiting for {stage}")
        except ValueError as exc:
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
