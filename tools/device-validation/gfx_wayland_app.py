#!/usr/bin/python3 -IB
# SPDX-License-Identifier: GPL-3.0-or-later
"""从 UML 的 foot 启动一个 Wayland 应用，默认运行 Vulkan 立方体。"""
import argparse
import concurrent.futures
import contextlib
import errno
import json
import os
from pathlib import Path
import re
import select
import shutil
import signal
import socket
import stat
import subprocess
import sys
import tempfile
import zipfile
from typing import NamedTuple

import gfx_wayland_window as window


class Output(NamedTuple):
    pixels: tuple
    scale: int

    @property
    def logical(self):
        return tuple(n // self.scale for n in self.pixels)

    def destination(self, surface):
        # labwc configures client geometry in surface units. Only accept an
        # exact full-output match with the independently committed client size.
        return self.pixels if surface in (self.logical, self.pixels) else None


def output_size(description):
    """One normal output with an integral desktop scale and an exact mode."""
    blocks = re.findall(r"(?m)^\S[^\n]*(?:\n[ \t]+[^\n]*)*", description)
    if len(blocks) != 1:
        return None
    lines = [s.strip() for s in blocks[0].splitlines()[1:]]
    scales = [s for s in lines if s.startswith("Scale:")]
    scale = re.fullmatch(r"Scale: ([12])(?:\.0+)?", scales[0]) if len(scales) == 1 else None
    if "Enabled: yes" not in lines or "Transform: normal" not in lines or not scale:
        return None
    modes = [re.match(r"^(\d+)x(\d+) px\b", s) for s in lines if re.search(r"\bcurrent\b", s)]
    if len(modes) == 1 and modes[0]:
        pair = tuple(map(int, modes[0].groups()))
        factor = int(scale[1])
        if all(0 < n <= 4096 and n % factor == 0 for n in pair):
            return Output(pair, factor)
    return None


def current_output():
    try:
        result = subprocess.run(["wlr-randr"], env=dict(os.environ, LC_ALL="C"), timeout=2,
                                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, check=True)
        return output_size(result.stdout.decode("ascii", errors="replace"))
    except (OSError, subprocess.SubprocessError):
        return None


def prepare_environment(env):
    for name in ("DISPLAY", "WAYLAND_SOCKET", "ORCHESTELLA_QA_WINDOW_FD",
                 "ORCHESTELLA_VK_TOKEN", "MESA_GL_VERSION_OVERRIDE", "MESA_GLES_VERSION_OVERRIDE"):
        env.pop(name, None)
    env.update(XDG_SESSION_TYPE="wayland", GDK_BACKEND="wayland", QT_QPA_PLATFORM="wayland",
               SDL_VIDEODRIVER="wayland", SDL_VIDEO_DRIVER="wayland", ORCHESTELLA_VK_HOST_COMPOSITE="0")


def enabled(env):
    if (any(env.get(key) == "1" for key in ("ORCHESTELLA_GPU_DISABLED", "DROIDLAYER_GPU_DISABLED",
                                             "VIRGL_FORCE_LLVMPIPE"))
            or env.get("ORCHESTELLA_GPU_HARDWARE_ACCELERATED") == "0"):
        return False
    try:
        if set(Path("/proc/cmdline").read_bytes().split()) & {
                b"nomodeset", b"orchestella.gpu=0", b"droidlayer.gpu=0"}:
            return False
    except OSError:
        return False
    path = env.get("ORCHESTELLA_VK_TOKEN_FILE") or "/run/orchestella/gpu.token"
    return os.path.isfile(path) and os.access(path, os.R_OK)


def cube(size):
    if shutil.which("vkcube-wayland"):
        cmd = ["vkcube-wayland"]
    elif shutil.which("vkcube"):
        cmd = ["vkcube", "--wsi", "wayland"]
    else:
        sys.exit("未安装 vkcube。请指定本机已有的 Wayland 应用。")
    if size:
        cmd.extend(["--width", str(size[0]), "--height", str(size[1])])
    return cmd


class UserControl:
    """Monitor a bounded output check and a same-user stop request."""

    def __init__(self, stack, path):
        self.worker = stack.enter_context(concurrent.futures.ThreadPoolExecutor(max_workers=1))
        self.probe = None
        self.retry = 0
        self.socket = window.listen(stack, path)
        self.socket.settimeout(.2)

    def fileno(self):
        return self.socket.fileno()

    def verify_output(self, sid, extent, now):
        # wlr-randr does its own round trips. Do not block the client's Wayland
        # socket or the stop command. Discard replies for replaced swapchains.
        if self.probe is not None:
            previous_id, result = self.probe
            if not result.done():
                return False
            self.probe = None
            if previous_id == sid:
                mode = result.result()
                destination = mode.destination(extent) if mode else None
                if destination:
                    return destination
                self.retry = now + 1
        if now >= self.retry:
            self.probe = sid, self.worker.submit(current_output)
        return False

    def requested(self):
        try:
            with self.socket.accept()[0] as peer:
                window.check_peer(peer)
                peer.settimeout(.2)
                if peer.recv(16) == b"STOP\n":
                    peer.sendall(b"OK\n")
                    return True
        except (ValueError, OSError):
            pass
        return False

    def wait(self, child):
        while child.poll() is None:
            if select.select([self], [], [], .2)[0] and self.requested():
                return 0
        return child.returncode


def stop_app(path):
    with socket.socket(socket.AF_UNIX) as client:
        client.settimeout(3)
        client.connect(path)
        window.check_peer(client)
        client.sendall(b"STOP\n")
        if client.recv(16) != b"OK\n":
            raise ValueError("stop")
    print("已请求关闭此用户启动的全屏应用。")


def desktop(command, control):
    print("使用 Wayland 桌面合成。", flush=True)
    child = subprocess.Popen(command)
    try:
        return control.wait(child)
    finally:
        window.stop(child)


def unpack_driver(archive, directory):
    driver = Path(directory, "icd.so")
    manifest = Path(directory, "icd.json")
    with zipfile.ZipFile(archive) as bundle:
        if not 0 < bundle.getinfo("icd.so").file_size <= 262144:
            raise ValueError("size")
        driver.write_bytes(bundle.read("icd.so"))
    manifest.write_text(json.dumps({"file_format_version": "1.0.0", "ICD": {
        "library_path": str(driver), "api_version": "1.3.0"}}), encoding="utf-8")
    return str(manifest)


def main():
    parser = argparse.ArgumentParser(description=__doc__, prog="wl-vk", allow_abbrev=False)
    flags = parser.add_mutually_exclusive_group()
    flags.add_argument("--stop", action="store_true", help="停止当前用户用 wl-vk 启动的应用")
    flags.add_argument("--shm", action="store_true", help="只用桌面合成，保留系统 Vulkan 驱动")
    flags.add_argument("--check", action="store_true", help="查看全屏接入条件")
    parser.add_argument("command", nargs=argparse.REMAINDER, help="可选的原生 Wayland 程序及参数")
    args = parser.parse_args()
    if args.command[:1] == ["--"]:
        args.command.pop(0)
    if args.command and (args.stop or args.check):
        parser.error("请单独使用 --stop 或 --check")
    if os.geteuid() == 0:
        parser.error("请使用普通桌面用户。")
    os.umask(0o077)
    directory = window.private_directory()
    path = os.path.join(directory, "wl-vk-stop.sock")
    if args.stop:
        stop_app(path)
        return 0
    prepare_environment(os.environ)
    display = os.environ.get("WAYLAND_DISPLAY", "wayland-0")
    if not re.fullmatch(r"wayland-[0-9]{1,4}", display):
        raise ValueError("display")
    info = os.lstat(os.path.join(os.environ["XDG_RUNTIME_DIR"], display))
    if not stat.S_ISSOCK(info.st_mode) or info.st_uid != os.geteuid():
        raise ValueError("display")
    mode = current_output()
    size = mode.logical if mode else None
    eligible = mode is not None and enabled(os.environ)
    if args.check:
        print("可以申请全屏接入。" if eligible else "当前使用桌面合成。")
        return 0 if eligible else 1
    if not args.command:
        args.command = cube(size)
        print("立方体按 Esc 退出，空格暂停，左右方向键调速。", flush=True)
    if not shutil.which(args.command[0]):
        sys.exit("未找到可执行的应用。请在桌面终端确认程序名。")
    with contextlib.ExitStack() as stack:
        control = UserControl(stack, path)
        if args.shm or not eligible:
            return desktop(args.command, control)
        temp = stack.enter_context(tempfile.TemporaryDirectory(prefix="wl-vk-", dir=directory))
        manifest = unpack_driver(sys.argv[0], temp)
        os.environ.update(VK_DRIVER_FILES=manifest, VK_ICD_FILENAMES=manifest)
        args.width, args.height = size
        args.exercise = None
        print("在 Android 桌面工具栏选择「全屏 Vulkan」接入。可在另一桌面终端用 wl-vk --stop 退出。", flush=True)
        result = window.run(args, user_control=control)
        if result:
            print("应用退出时报告错误。可加 --shm 使用桌面合成重试。", file=sys.stderr)
        return result


if __name__ == "__main__":
    for sig in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP):
        signal.signal(sig, lambda number, frame: sys.exit(128 + number))
    try:
        sys.exit(main())
    except OSError as error:
        if error.errno == errno.EADDRINUSE:
            print("已有全屏会话或套接字被占用。", file=sys.stderr)
        else:
            print("请确认正在 UML 桌面终端运行，应用和会话可用。", file=sys.stderr)
        sys.exit(1)
    except (ValueError, subprocess.SubprocessError, zipfile.BadZipFile):
        print("无法启动。请检查 Wayland 桌面、应用和启动器。", file=sys.stderr)
        sys.exit(1)
