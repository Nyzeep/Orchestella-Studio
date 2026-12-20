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


def cpu_remoting(runtime, env, host, icd, lavapipe):
    """Route the real cube through both ends of the bridge without AHB support."""
    token = runtime / "test-auth"
    token.touch(mode=0o600, exist_ok=False)
    token.write_text(secrets.token_hex(32), encoding="ascii")
    ready = runtime / "test-ready"
    manifest = runtime / "guest.json"
    manifest.write_text(json.dumps({"file_format_version": "1.0.0", "ICD": {
        "library_path": str(icd.resolve()), "api_version": "1.3.0"}}), encoding="utf-8")
    with socket.socket(socket.AF_INET) as reservation:
        reservation.bind(("127.0.0.1", 0))
        port = str(reservation.getsockname()[1])
    cpu = dict(env, VK_DRIVER_FILES=str(lavapipe.resolve()))
    guest = dict(env, VK_DRIVER_FILES=str(manifest), ORCHESTELLA_VK_HOST="127.0.0.1",
                 ORCHESTELLA_VK_PORT=port, ORCHESTELLA_VK_TOKEN_FILE=str(token))
    daemon = subprocess.Popen([str(host.resolve()), "--port", port, "--token-file", str(token),
                               "--ready-file", str(ready)], env=cpu, cwd=runtime,
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        wait_for(ready, daemon)
        exercise(runtime, guest, ["vkcube-wayland", "--width", "1280", "--height", "720", "--c", "24"], False)
        assert daemon.poll() is None
    finally:
        stop(daemon)
        token.unlink()
    assert daemon.returncode == 0
    print("WAYLAND_CPU_REMOTING_OK")


def desktop_app(runtime, env, app, client):
    """Run the actual zipapp, substituting only the test client's Vulkan host."""
    directory = runtime / "orchestella"
    path = directory / "orchestella-layers.sock"
    done = runtime / "rpc-recovered"
    done.unlink()
    # The client brings its own in-process loopback fixture and never reads a real token.
    marker = runtime / "mock-ready"
    marker.touch(mode=0o600)
    env = dict(env, ORCHESTELLA_VK_TOKEN_FILE=str(marker))
    cli = [sys.executable, "-IB", str(app.resolve())]

    def invoke(*args, success=True):
        result = subprocess.run([*cli, *args], cwd=runtime, env=env, timeout=6, capture_output=True)
        assert (result.returncode == 0) == success

    def attach(stack):
        relay = stack.enter_context(socket.socket(socket.AF_UNIX))
        relay.settimeout(6)
        relay.connect(str(path))
        stream = stack.enter_context(relay.makefile("r"))
        assert json.loads(stream.readline())["layers"] == []
        return stream, json.loads(stream.readline())["layers"][0]["surface_id"]

    invoke("--check")
    with contextlib.ExitStack() as stack:
        child = subprocess.Popen([*cli, str(client.resolve())], cwd=runtime, env=env)
        stack.callback(stop, child)
        wait_for(path, child)
        invoke("--shm", "/bin/true", success=False)  # cannot replace the session
        with contextlib.ExitStack() as first:
            _, sid = attach(first)
            time.sleep(.4)
        time.sleep(.6)
        stream, restored = attach(stack)
        assert restored != sid
        wait_for(done, child)
        for mode, scale in (("960x540", "1"), ("1080x2400", "2"), ("1280x720", "1")):
            subprocess.run(["wlr-randr", "--output", "HEADLESS-1", "--custom-mode", mode, "--scale", scale],
                           env=env, check=True, timeout=4)
            assert json.loads(stream.readline())["layers"] == []
            scene = json.loads(stream.readline())["layers"]
            assert len(scene) == 1 and scene[0]["surface_id"] != restored
            assert f'{scene[0]["w"]}x{scene[0]["h"]}' == mode
            restored = scene[0]["surface_id"]
            wait_for(runtime / "rpc-resized", child)
            (runtime / "rpc-resized").unlink()
            print("WAYLAND_RESIZED", mode, scale, flush=True)
        (runtime / "watch-retire").touch(mode=0o600)
        invoke("--stop")
        assert child.wait(timeout=5) == 0
        assert (runtime / "rpc-retired").is_file()
        assert json.loads(stream.readline())["layers"] == []
        assert stream.readline() == ""
        assert not path.exists() and not (directory / "wl-vk-stop.sock").exists()
        assert not list(directory.glob("wl-vk-*"))
    invoke("--stop", success=False)
    invoke("--shm", "/bin/true")
    print("WAYLAND_APP_OK")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("client", type=Path, help="test_qa_wayland executable")
    parser.add_argument("--app", type=Path, help="also exercise the installable wl-vk zipapp")
    parser.add_argument("--host", type=Path, help="native Linux build of uml_vk_host")
    parser.add_argument("--icd", type=Path, help="native Linux build of the QA guest ICD")
    parser.add_argument("--lavapipe", type=Path, help="also run unmodified vkcube-wayland on this CPU ICD")
    args = parser.parse_args()
    if os.geteuid() == 0:
        parser.error("run as an ordinary user")
    if (args.host or args.icd) and not (args.host and args.icd and args.lavapipe):
        parser.error("the remoting test requires --host, --icd and --lavapipe")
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
        if args.host:
            cpu_remoting(runtime, env, args.host, args.icd, args.lavapipe)
        exercise(runtime, env, [str(args.client.resolve())], True)
        if args.app:
            desktop_app(runtime, env, args.app, args.client)
        print("WAYLAND_SESSION_OK")


if __name__ == "__main__":
    main()
