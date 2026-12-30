# SPDX-License-Identifier: GPL-3.0-or-later
"""One private wlroots output. Only the central 800x448 editor is relayed."""
import array
import mmap
import os
from pathlib import Path
import socket
import struct
import subprocess
import time

WIDTH, HEIGHT = 800, 448
TW, TH = 80, 32
COLS, TILES = WIDTH // TW, (WIDTH // TW) * (HEIGHT // TH)
FULL = tuple(range(TILES))
LEFT, TOP = 240, 136
OUTPUT = (1280, 720)
STRIDE = OUTPUT[0] * 4
SIZE = STRIDE * OUTPUT[1]
now = time.monotonic_ns


def words(*args):
    return struct.pack(f"={len(args)}I", *args)


def string(s):
    b = s.encode() + b"\0"
    return words(len(b)) + b + bytes(-len(b) % 4)


def read_exact(peer, length):
    data = bytearray()
    while len(data) < length:
        part = peer.recv(length - len(data))
        if not part:
            raise EOFError("connection closed")
        data += part
    return bytes(data)


class Surface:
    """xdg-shell v1, wl_shm XRGB8888. Frame callbacks never free buffers."""

    def __init__(self, log):
        root = Path(os.environ["XDG_RUNTIME_DIR"])
        name = os.environ["WAYLAND_DISPLAY"]
        if name not in ("wayland-0", "wayland-1"):
            raise ValueError("unexpected display")
        path = root / name
        if (not root.is_absolute() or root.is_symlink() or root.stat().st_mode & 0o077
                or root.stat().st_uid != os.getuid() or os.getuid() == 0
                or path.is_symlink()
                or not path.is_socket() or path.stat().st_uid != os.getuid()):
            raise ValueError("expected private test compositor")
        self.log = log
        self.globals = {}
        self.busy = {}
        # Each buffer may skip generations while the compositor owns it.
        self.pending = {11: set(FULL), 12: set(FULL)}
        self.active = self.fullscreen = self.configured = self.mapped = False
        self.callback = self.synced = 0
        self.serial = 2
        self.wl = socket.socket(socket.AF_UNIX)
        self.wl.settimeout(4)
        self.wl.connect(str(path))
        self.send(1, 1, words(2))  # wl_display.get_registry
        self.sync()
        for name, obj in (("wl_compositor", 4), ("xdg_wm_base", 5), ("wl_shm", 6)):
            self.send(2, 0, words(self.globals[name]) + string(name) + words(1, obj))
        self.send(4, 0, words(7))       # create_surface
        self.send(5, 2, words(8, 7))    # get_xdg_surface
        self.send(8, 1, words(9))       # get_toplevel
        self.send(9, 2, string("Orchestella Notes"))
        self.send(9, 3, string("orchestella-notes-qa"))
        self.send(9, 11, words(0))      # set_fullscreen
        fd = os.memfd_create("notes-qa")
        try:
            os.ftruncate(fd, SIZE * 2)
            self.shm = mmap.mmap(fd, SIZE * 2)
            self.send(6, 0, words(10, SIZE * 2), fd)
        finally:
            os.close(fd)
        for obj in (11, 12):
            self.send(10, 0, words(obj, (obj - 11) * SIZE, *OUTPUT, STRIDE, 1))
        self.send(10, 1)
        self.serial = 12
        self.send(7, 6)  # initial empty commit
        self.wait(lambda: self.configured)

    def send(self, obj, opcode, body=b"", fd=None):
        message = words(obj, ((8 + len(body)) << 16) | opcode) + body
        if fd is None:
            self.wl.sendall(message)
        else:
            n = self.wl.sendmsg([message], [(socket.SOL_SOCKET, socket.SCM_RIGHTS, array.array("i", [fd]))])
            self.wl.sendall(message[n:])

    def event(self):
        obj, tag = struct.unpack("=II", read_exact(self.wl, 8))
        size, op = tag >> 16, tag & 65535
        if size < 8 or size % 4:
            raise ValueError("invalid Wayland message")
        b = read_exact(self.wl, size - 8)
        if obj == 1 and op == 0:
            raise ValueError("Wayland protocol error")
        if obj == 2 and op == 0:
            name, n = struct.unpack_from("=II", b)
            self.globals[b[8:7+n].decode()] = name
        elif obj == 5 and op == 0:
            self.send(5, 3, b)  # pong
        elif obj == 9 and op == 0:
            w, h, length = struct.unpack_from("=iiI", b)
            states = {s for s, in struct.iter_unpack("=I", b[12:])}
            self.fullscreen = (w, h) == OUTPUT and length == len(b) - 12 and 2 in states
            self.active = 4 in states
        elif obj == 9 and op == 1:
            raise RuntimeError("compositor closed editor")
        elif obj == 8 and op == 0:
            if self.mapped and not self.fullscreen:
                raise ValueError("expected a single fullscreen 1280x720 output")
            self.send(8, 4, b)
            self.configured = True
        elif obj in (11, 12) and op == 0:
            self.log("release", gen=self.busy.pop(obj), buffer=obj)
        elif obj == self.callback and op == 0:
            self.log("callback", gen=self.generation, callback=obj)
            self.callback = 0
        elif obj == self.serial and op == 0:
            self.synced = obj

    def wait(self, done):
        deadline = now() + 5_000_000_000
        while not done():
            if now() > deadline:
                raise TimeoutError("Wayland callback/release")
            self.event()

    def sync(self):
        self.serial += 1
        self.send(1, 0, words(self.serial))
        self.wait(lambda: self.synced == self.serial)

    def present(self, gen, xrgb, changed=FULL):
        if (len(xrgb) != WIDTH * HEIGHT * 4 or self.callback or not changed
                or not 0 <= min(changed) <= max(changed) < TILES):
            raise ValueError("invalid editor frame")
        self.wait(lambda: len(self.busy) < 2)
        buf = 11 if 11 not in self.busy else 12
        base = (buf - 11) * SIZE + TOP * STRIDE + LEFT * 4
        for pending in self.pending.values():
            pending.update(changed)
        dirty = self.pending[buf]
        copied = len(dirty)
        for x, y, width, height in regions(sorted(dirty)):
            for row in range(y, y + height):
                start = base + row * STRIDE + x * 4
                src = (row * WIDTH + x) * 4
                self.shm[start:start+width*4] = xrgb[src:src+width*4]
        dirty.clear()
        self.busy[buf] = self.generation = gen
        self.serial += 1
        self.callback = self.serial
        self.send(7, 1, words(buf, 0, 0))
        if not self.mapped:
            self.send(7, 2, words(0, 0, *OUTPUT))
        else:
            for x, y, width, height in regions(changed):
                self.send(7, 2, words(LEFT+x, TOP+y, width, height))
        self.send(7, 3, words(self.callback))
        self.send(7, 6)
        self.log("commit", gen=gen, buffer=buf, callback=self.callback,
                 damaged=len(changed), copied=copied)
        self.wait(lambda: not self.callback and self.active and self.fullscreen)
        if not self.mapped:
            # Apply any activation/fullscreen ack received after the initial map.
            self.send(7, 6)
            self.sync()
        self.mapped = True

    @staticmethod
    def capture():
        # Capture the actual output, independently of the software drawing buffer.
        capture = subprocess.check_output(
            ["grim", "-t", "ppm", "-g", f"{LEFT},{TOP} {WIDTH}x{HEIGHT}", "-"], timeout=6)
        header = f"P6\n{WIDTH} {HEIGHT}\n255\n".encode()
        if not capture.startswith(header) or len(capture) != len(header) + WIDTH * HEIGHT * 3:
            raise ValueError("unexpected compositor readback")
        return capture[len(header):]

    def close(self):
        try:
            self.send(7, 1, words(0, 0, 0))
            self.send(7, 6)
            self.wait(lambda: not self.busy)
            for obj in (11, 12, 9, 8, 7, 5):
                self.send(obj, 0)
            self.sync()
            self.log("unmapped", outstanding=len(self.busy))
        finally:
            self.shm.close()
            self.wl.close()


def regions(tiles):
    """Merge horizontal neighbors without unioning disjoint rows."""
    if len(tiles) == TILES:
        yield 0, 0, WIDTH, HEIGHT
        return
    first = last = tiles[0]
    for tile in tiles[1:]:
        if tile != last + 1 or tile // COLS != first // COLS:
            yield first % COLS * TW, first // COLS * TH, (last-first+1) * TW, TH
            first = tile
        last = tile
    yield first % COLS * TW, first // COLS * TH, (last-first+1) * TW, TH
