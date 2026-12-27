#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Private Wayland virtual-seat driver verifying focus-loss recapture (bd2be287).

Sequence executed inside an isolated headless labwc session:
  1. Confirm 'Orchestella GL probe' is the sole active toplevel.
  2. Press and release W (key 17) to enter pointer grab.
  3. Open a temporary 64x64 wl_shm xdg_toplevel ('OE focus stealer') to steal focus
     during active pointer capture, wait until probe is no longer active.
  4. Close the stealer toplevel and confirm probe regains active focus.
  5. Press and release W again for a fresh grab, emit relative motion, left/right
     clicks, vertical wheel scroll, and press/release Esc (key 1).
"""
import array
import ctypes as c
import os
from pathlib import Path
import socket
import stat
import struct
import subprocess
import time


def w(*words):
    return struct.pack("=" + str(len(words)) + "I", *words)


def pack_str(text):
    raw = text.encode() + b"\0"
    return w(len(raw)) + raw + b"\0" * (-len(raw) % 4)


def wait_toplevel_state(want_active, timeout_s=5.0):
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        res = subprocess.run(
            ["wlrctl", "toplevel", "find", "title:Orchestella GL probe", "state:active"],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        if (res.returncode == 0) == want_active:
            return
        time.sleep(0.1)
    raise RuntimeError(f"timeout waiting for probe active={want_active}")


class WaylandClient:
    def __init__(self, sock_path="wayland-0"):
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.settimeout(4)
        self.sock.connect(sock_path)
        self.interfaces = {}
        self.next_id = 2

    def alloc(self):
        oid = self.next_id
        self.next_id += 1
        return oid

    def send(self, obj, op, payload=b"", fd=None):
        data = w(obj, ((8 + len(payload)) << 16) | op) + payload
        fds = [] if fd is None else [(socket.SOL_SOCKET, socket.SCM_RIGHTS, array.array("i", [fd]))]
        if self.sock.sendmsg([data], fds) != len(data):
            raise RuntimeError("short wayland send")

    def read_exact(self, n):
        buf = b""
        while len(buf) < n:
            chunk = self.sock.recv(n - len(buf))
            if not chunk:
                raise RuntimeError("wayland EOF")
            buf += chunk
        return buf

    def sync(self):
        cb = self.alloc()
        self.send(1, 0, w(cb))
        configure_serial = None
        xdg_surf_id = getattr(self, "_xdg_surf_id", None)
        while True:
            obj, hdr = struct.unpack("=II", self.read_exact(8))
            op = hdr & 0xFFFF
            payload = self.read_exact((hdr >> 16) - 8)
            if obj == 1 and op == 0:
                raise RuntimeError(f"wl_display error: {payload[:120]!r}")
            if obj == 2 and op == 0:
                ident, size = struct.unpack("=II", payload[:8])
                self.interfaces[payload[8:7 + size].decode()] = ident
            if xdg_surf_id and obj == xdg_surf_id and op == 0:
                configure_serial, = struct.unpack("=I", payload[:4])
            if obj == cb:
                return configure_serial

    def bind(self, name, version=1):
        oid = self.alloc()
        self.send(2, 0, w(self.interfaces[name]) + pack_str(name) + w(version, oid))
        return oid

    def close(self):
        self.sock.close()


def open_focus_stealer():
    """Create a tiny mapped xdg_toplevel on a separate Wayland client to steal focus."""
    c_win = WaylandClient()
    c_win.send(1, 1, w(c_win.alloc()))  # wl_registry id=2
    c_win.sync()
    comp = c_win.bind("wl_compositor", 4)
    shm = c_win.bind("wl_shm", 1)
    wm = c_win.bind("xdg_wm_base", 1)

    surf = c_win.alloc()
    c_win.send(comp, 0, w(surf))  # create_surface
    xdg_surf = c_win.alloc()
    c_win._xdg_surf_id = xdg_surf
    c_win.send(wm, 2, w(xdg_surf, surf))  # get_xdg_surface
    toplevel = c_win.alloc()
    c_win.send(xdg_surf, 1, w(toplevel))  # get_toplevel
    c_win.send(toplevel, 2, pack_str("OE focus stealer"))  # set_title
    c_win.send(surf, 6)  # initial empty commit
    serial = c_win.sync()
    if serial is not None:
        c_win.send(xdg_surf, 4, w(serial))  # ack_configure

    size = 64 * 64 * 4
    fd = os.memfd_create("oe-focus-stealer")
    os.write(fd, b"\xff\x80\x40\xff" * (64 * 64))
    os.lseek(fd, 0, 0)
    pool = c_win.alloc()
    c_win.send(shm, 0, w(pool, size), fd)  # create_pool
    os.close(fd)
    buf = c_win.alloc()
    c_win.send(pool, 0, w(buf, 0, 64, 64, 64 * 4, 0))  # ARGB8888
    c_win.send(surf, 1, w(buf, 0, 0))  # attach
    c_win.send(surf, 2, w(0, 0, 64, 64))  # damage
    c_win.send(surf, 6)  # commit
    c_win.sync()
    return c_win, surf, toplevel, xdg_surf, buf, pool


def main():
    if os.getuid() != 1000 or Path.cwd() != Path("/run/user/1000"):
        raise RuntimeError("must run as UID 1000 inside XDG_RUNTIME_DIR")
    if os.environ.get("WAYLAND_DISPLAY") != "wayland-0":
        raise RuntimeError("expected private wayland-0 display")
    if Path("wayland-0").stat().st_uid != os.getuid() or stat.S_IMODE(Path.cwd().stat().st_mode) != 0o700:
        raise RuntimeError("private runtime directory ownership/mode mismatch")
    wait_toplevel_state(True)

    xkb = c.CDLL("libxkbcommon.so.0")
    xkb.xkb_context_new.argtypes = [c.c_int]
    xkb.xkb_context_new.restype = c.c_void_p
    xkb.xkb_keymap_new_from_names.argtypes = [c.c_void_p, c.c_void_p, c.c_int]
    xkb.xkb_keymap_new_from_names.restype = c.c_void_p
    xkb.xkb_keymap_get_as_string.argtypes = [c.c_void_p, c.c_int]
    xkb.xkb_keymap_get_as_string.restype = c.c_char_p
    ctx = xkb.xkb_context_new(0)
    km = xkb.xkb_keymap_new_from_names(ctx, None, 0)
    keymap = xkb.xkb_keymap_get_as_string(km, 1) + b"\0"

    seat_cli = WaylandClient()
    seat_cli.send(1, 1, w(seat_cli.alloc()))  # wl_registry id=2
    seat_cli.sync()
    seat = seat_cli.bind("wl_seat")
    kbd_mgr = seat_cli.bind("zwp_virtual_keyboard_manager_v1")
    ptr_mgr = seat_cli.bind("zwlr_virtual_pointer_manager_v1")
    kbd = seat_cli.alloc()
    ptr = seat_cli.alloc()
    seat_cli.send(kbd_mgr, 0, w(seat, kbd))
    seat_cli.send(ptr_mgr, 0, w(seat, ptr))

    fd = os.memfd_create("oe-focus-kbd")
    os.write(fd, keymap)
    os.lseek(fd, 0, 0)
    seat_cli.send(kbd, 0, w(1, len(keymap)), fd)
    os.close(fd)
    seat_cli.send(kbd, 2, w(0, 0, 0, 0))
    seat_cli.sync()

    def now():
        return int(time.monotonic() * 1000) & 0xFFFFFFFF

    def pointer(op, *words):
        seat_cli.send(ptr, op, w(now(), *words))
        seat_cli.send(ptr, 4)
        time.sleep(0.2)

    def key(code, pressed):
        seat_cli.send(kbd, 1, w(now(), code, pressed))
        time.sleep(0.25)

    # First grab (will be interrupted by focus loss).
    pointer(1, 1, 1, 2, 2)
    pointer(0, 256, 256)
    wait_toplevel_state(True)
    key(17, 1)
    key(17, 0)

    # Steal focus with temporary toplevel.
    stealer = open_focus_stealer()
    wait_toplevel_state(False)
    time.sleep(0.35)
    # Close stealer so probe regains focus.
    stealer[0].close()
    wait_toplevel_state(True)
    time.sleep(0.35)

    # Fresh capture + full sequence after focus regain.
    pointer(0, 256, 256)
    key(17, 1)
    key(17, 0)
    pointer(0, 4096, 1024)
    pointer(0, 1280, 2048)
    for btn in (272, 273):
        pointer(2, btn, 1)
        pointer(2, btn, 0)
    pointer(3, 0, 2560)
    seat_cli.sync()
    wait_toplevel_state(True)
    key(1, 1)
    key(1, 0)
    seat_cli.sync()
    seat_cli.close()
    print("Focus-loss recapture sequence dispatched")


if __name__ == "__main__":
    main()
