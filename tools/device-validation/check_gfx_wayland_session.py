#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise a private headless labwc, never the user's compositor or GPU."""
import argparse
import contextlib
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile
import time

from gfx_wayland_window import stop


def wait_for(path, process):
    until = time.monotonic() + 10
    while not path.exists():
        if process.poll() is not None or time.monotonic() > until:
            raise RuntimeError("child failed or timed out")
        time.sleep(.025)


def exercise(runtime, env, command, recover):
    directory = runtime / "orchestella"
    path = directory / "orchestella-layers.sock"
    ack = directory / ("w04-window-" + secrets.token_hex(16) + ".ack")
    launcher = Path(__file__).resolve().with_name("gfx_wayland_window.py")
    args = [sys.executable, "-IB", str(launcher)]
    if recover:
        args.extend(["--exercise", ack.name, "--recover"])
    args.extend(["1280", "720", *command])
    with contextlib.ExitStack() as stack:
        child = subprocess.Popen(args, cwd=runtime, env=env, stdout=subprocess.PIPE, text=True)
        stack.callback(child.stdout.close)
        stack.callback(stop, child)
        wait_for(path, child)
        relay = stack.enter_context(socket.socket(socket.AF_UNIX))
        relay.settimeout(18)
        relay.connect(str(path))
        stream = stack.enter_context(relay.makefile("r"))
        scenes = []
        mapped = finished = False
        for line in child.stdout:
            print(line.strip(), flush=True)
            mapped |= line.startswith("GFX_MAPPED 1280 720")
            finished |= line.startswith("GFX_WINDOW_OK ")
            if line.startswith("GFX_SHM_LIVE"):
                ack.touch(mode=0o600, exist_ok=False)
            if line.startswith("GFX_RESUMED"):
                wait_for(runtime / "rpc-recovered", child)
                ack.unlink()
        assert child.wait(timeout=4) == 0 and mapped and (finished or not recover)
        for line in stream:
            frame = json.loads(line)
            assert frame["generation"] == len(scenes) + 1
            scenes.append([item["surface_id"] for item in frame["layers"]])
        assert not path.exists()
        if recover:
            assert list(map(len, scenes)) == [0, 1, 0, 1, 0] and scenes[1] != scenes[3]
        else:
            assert not any(scenes)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("client", type=Path, help="test_qa_wayland executable")
    parser.add_argument("--lavapipe", type=Path, help="also run unmodified vkcube-wayland on this CPU ICD")
    args = parser.parse_args()
    if os.geteuid() == 0:
        parser.error("run as an ordinary user")
    with tempfile.TemporaryDirectory() as temp, contextlib.ExitStack() as stack:
        runtime = Path(temp)
        (runtime / "orchestella").mkdir(mode=0o700)
        env = dict(HOME=temp, XDG_RUNTIME_DIR=temp, XDG_CONFIG_HOME=temp, XDG_CACHE_HOME=temp,
                   WLR_BACKENDS="headless", WLR_HEADLESS_OUTPUTS="1", WLR_RENDERER="pixman",
                   WLR_LIBINPUT_NO_DEVICES="1", WLR_XWAYLAND="/dev/null", LC_ALL="C.UTF-8",
                   PATH=os.environ["PATH"], LD_LIBRARY_PATH=os.getenv("LD_LIBRARY_PATH", ""))
        desktop = subprocess.Popen(["labwc", "-C", temp], env=env, cwd=temp)
        stack.callback(stop, desktop)
        wait_for(runtime / "wayland-0", desktop)
        env["WAYLAND_DISPLAY"] = "wayland-0"
        if args.lavapipe:
            cpu = dict(env, VK_DRIVER_FILES=str(args.lavapipe.resolve()))
            exercise(runtime, cpu, ["vkcube-wayland", "--width", "1280", "--height", "720", "--c", "24"], False)
        exercise(runtime, env, [str(args.client.resolve())], True)
        print("WAYLAND_SESSION_OK")


if __name__ == "__main__":
    main()
