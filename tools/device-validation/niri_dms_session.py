#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Run with python3 -I in a normal user's Wayland terminal. Installs nothing.

Requires a compatible niri, DMS, foot, dbus-run-session and an existing Wayland
desktop. Optional --prefix points to a trusted private usr tree on Debian arm64.
Use --fit to request fullscreen via wlrctl when there was no prior niri window.
Close the nested window or press Ctrl+C in the parent terminal to finish.
"""
import argparse
import json
import os
from pathlib import Path
import shutil
import signal
import subprocess as sp
import sys
import tempfile
import time

APP = "orchestella-nested"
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


def query(kind):
    return json.loads(sp.check_output(["niri", "msg", "--json", kind], timeout=4))


def stop(proc):
    if proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(5)
        except sp.TimeoutExpired:
            proc.kill()
            proc.wait()


def clients(folder):
    # The parent creates a unique directory inside this user's runtime directory.
    if not os.environ.get("NIRI_SOCKET") or os.environ["WAYLAND_DISPLAY"] == os.environ["OE_PARENT"]:
        return 2
    os.environ.pop("OE_NIRI_CLIENT", None)
    os.environ["XDG_CURRENT_DESKTOP"] = "niri"
    term = sp.Popen(["foot", "--app-id=" + APP, "--title=Debian · Orchestella",
                     "--override=main.font=monospace:size=13"])
    try:
        shell = sp.Popen(["dms", "run"])
        try:
            for _ in range(90):
                if term.poll() is not None or shell.poll() is not None:
                    return 2
                if ready(query("windows"), query("layers")):
                    (folder / "ready").touch(exist_ok=False)
                    return shell.wait()
                time.sleep(0.5)
            return 2
        finally:
            stop(shell)
    finally:
        stop(term)


def configured(env, prefix, native, qt_gl=False):
    env = dict(env)
    for key in ("DISPLAY", "XAUTHORITY", "WAYLAND_SOCKET", "NIRI_SOCKET", "WAYLAND_DEBUG"):
        env.pop(key, None)
    env.update(OE_PARENT=env["WAYLAND_DISPLAY"], QT_QPA_PLATFORM="wayland",
               XDG_SESSION_TYPE="wayland", QT_QUICK_BACKEND="software")
    if qt_gl:
        env.pop("QT_QUICK_BACKEND", None)
        env["QSG_RHI_BACKEND"] = "opengl"
    if not native:
        # A foot launched by labwc may inherit a physical-device-only Zink
        # selection. Keep that setting in the parent, not in this software child.
        for key in ("MESA_LOADER_DRIVER_OVERRIDE", "VK_ICD_FILENAMES", "VK_DRIVER_FILES",
                    "MESA_VK_DEVICE_SELECT", "ZINK_DESCRIPTORS"):
            env.pop(key, None)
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
    parser.add_argument("--driver", action="store_true", help="use current EGL settings for niri")
    parser.add_argument("--check", action="store_true", help="validate binaries, socket and config only")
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
        if args.check:
            print("Configuration accepted. Rendering has not been tested.")
            return 0
        fit = shutil.which("wlrctl", path=env["PATH"]) if args.fit else None
        if fit_target(env, fit) != []:
            fit = None
        print("Starting a nested Wayland desktop. Press Ctrl+C here to close.", flush=True)
        proc = sp.Popen(["dbus-run-session", "--", "niri", "-c", str(cfg), "--",
                         "/bin/sh", "-c", 'exec env OE_NIRI_CLIENT=1 "$@" >"$OE_SESSION/client.log" 2>&1',
                         "nested", sys.executable, "-I", str(Path(__file__).resolve())], env=env, start_new_session=True)
        try:
            for _ in range(150):
                if proc.poll() is not None:
                    return 2
                if (folder / "ready").exists():
                    if fit and len(fit_target(env, fit) or []) == 1:
                        sp.run([fit, "toplevel", "fullscreen", "app_id:niri"], env=env, timeout=4)
                    print("niri: foot and dms:bar detected on nested Wayland.", flush=True)
                    return proc.wait()
                time.sleep(0.5)
            print("Timed out waiting for the nested terminal and DMS panel.", file=sys.stderr)
            return 2
        finally:
            if proc.poll() is None:
                try:
                    os.killpg(proc.pid, signal.SIGTERM)
                except ProcessLookupError:
                    pass
                stop(proc)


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
