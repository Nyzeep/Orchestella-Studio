#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Single-document Linux Wayland editor for the isolated QA guest."""
import ctypes as c
import hashlib
import hmac
import json
import os
from pathlib import Path
import secrets
import select
import socket
import struct
import sys
import tempfile
import time
import zlib

from surface import Surface, WIDTH, HEIGHT, read_exact, now


def sha(data):
    return hashlib.sha256(data).hexdigest()


def log(event, **fields):
    print(json.dumps(dict(event=event, ns=now(), **fields), separators=(",", ":")), flush=True)


class Document:
    """A fixed, private UTF-8 note. No path or executable comes from the peer."""

    def __init__(self, path):
        self.path = path
        self.saved = self.text = ""
        self.cursor = 0
        self.zoom = False
        self.status = "New note"
        if path.exists():
            self.edit("open")

    def edit(self, command):
        left = self.text[:self.cursor]
        right = self.text[self.cursor:]
        if command.startswith("type "):
            s = command[5:]
            if not s or any(not ch.isprintable() and ch != "\n" for ch in s):
                raise ValueError("invalid text")
            if len(self.text + s) > 2048:
                self.status = "Note full"
                return
            self.text = left + s + right
            self.cursor += len(s)
        elif command == "back":
            self.text = left[:-1] + right
            self.cursor = max(0, self.cursor - 1)
        elif command == "left":
            self.cursor = max(0, self.cursor - 1)
        elif command == "right":
            self.cursor = min(len(self.text), self.cursor + 1)
        elif command == "save":
            with tempfile.NamedTemporaryFile(dir=self.path.parent, delete=False) as f:
                f.write(self.text.encode())
                f.flush()
                os.fsync(f.fileno())
            os.replace(f.name, self.path)
            self.saved = self.text
            self.status = "Saved"
            return
        elif command == "open":
            if not self.path.exists():
                self.status = "Save a note first"
                return
            if self.path.is_symlink() or self.path.stat().st_size > 8192:
                raise ValueError("invalid note")
            self.saved = self.text = self.path.read_bytes().decode()
            self.cursor = len(self.text)
            self.status = "Reopened"
            return
        elif command == "zoom":
            self.zoom = not self.zoom
        elif command == "focus":
            self.status = "Resumed" if self.text else "New note"
            return
        elif command != "refresh":
            raise ValueError("unknown editor operation")
        self.status = "Editing" if self.saved != self.text else "Ready"


class Canvas:
    """Cairo RGB24 is xRGB on both little-endian test machines."""

    def __init__(self):
        lib = self.api = c.CDLL("libcairo.so.2")
        ptr, d, i, s = c.c_void_p, c.c_double, c.c_int, c.c_char_p
        for symbol, result, args in (
            ("image_surface_create_for_data", ptr, [ptr, i, i, i, i]),
            ("create", ptr, [ptr]), ("set_source_rgb", None, [ptr, d, d, d]),
            ("rectangle", None, [ptr, d, d, d, d]), ("fill", None, [ptr]),
            ("set_font_size", None, [ptr, d]), ("move_to", None, [ptr, d, d]),
            ("select_font_face", None, [ptr, s, i, i]), ("show_text", None, [ptr, s]),
            ("surface_flush", None, [ptr]), ("status", i, [ptr]),
            ("destroy", None, [ptr]), ("surface_destroy", None, [ptr]),
        ):
            f = getattr(lib, "cairo_" + symbol)
            f.restype, f.argtypes = result, args
        self.data = c.create_string_buffer(WIDTH * HEIGHT * 4)
        self.surface = lib.cairo_image_surface_create_for_data(self.data, 1, WIDTH, HEIGHT, WIDTH*4)
        self.ctx = lib.cairo_create(self.surface)
        lib.cairo_select_font_face(self.ctx, b"DejaVu Sans Mono", 0, 0)

    def color(self, value):
        self.api.cairo_set_source_rgb(self.ctx, *(v / 255 for v in bytes.fromhex(value)))

    def box(self, x, y, w, h, value):
        self.color(value)
        self.api.cairo_rectangle(self.ctx, x, y, w, h)
        self.api.cairo_fill(self.ctx)

    def label(self, x, y, size, value, text):
        self.color(value)
        self.api.cairo_set_font_size(self.ctx, size)
        self.api.cairo_move_to(self.ctx, x, y)
        self.api.cairo_show_text(self.ctx, text.encode())

    def draw(self, doc, gen):
        self.box(0, 0, WIDTH, HEIGHT, "181d26")
        self.box(0, 0, WIDTH, 60, "262e3d")
        self.box(0, 58, 230, 2, "7cdec6")
        self.label(26, 38, 22, "f3f5fa", "notes.txt" + (" *" if doc.saved != doc.text else ""))
        self.label(546, 37, 18, "b8c6d9", "Wayland / Linux")
        size, step, rows, cols = (30, 45, 7, 38) if doc.zoom else (20, 31, 10, 57)
        lines = [""]
        for i, ch in enumerate(doc.text + "\0"):
            if i == doc.cursor:
                row, col = len(lines) - 1, len(lines[-1])
            if ch == "\0":
                break
            if ch != "\n":
                lines[-1] += ch
            if ch == "\n" or len(lines[-1]) == cols:
                lines.append("")
        first = max(0, row - rows + 1)
        for n in range(first, min(len(lines), first + rows)):
            y = 78 + step * (n - first)
            if n == row:
                self.box(0, y, WIDTH, step, "202839")
                self.box(82 + col*round(size*.6), y+3, 2, step-6, "7cdec6")
            self.label(14, y+size, 16, "9aabc2", str(n+1).rjust(4))
            self.label(82, y+size, size, "e9eff6", lines[n])
        self.box(0, 401, WIDTH, 47, "262e3d")
        self.label(24, 431, 18, "7cdec6", doc.status)
        self.label(369, 431, 17, "c3d1e4", f"UTF-8    {150 if doc.zoom else 100}%    {len(doc.text):4}    #{gen:04}")
        self.api.cairo_surface_flush(self.surface)
        if self.api.cairo_status(self.ctx):
            raise RuntimeError("Cairo error")
        xrgb = self.data.raw
        rgb = bytearray(WIDTH * HEIGHT * 3)
        for i in range(3):
            rgb[i::3] = xrgb[2-i::4]
        return xrgb, bytes(rgb)

    def close(self):
        self.api.cairo_destroy(self.ctx)
        self.api.cairo_surface_destroy(self.surface)


def damage(previous, current):
    """Merge dirty scanlines into one rectangle. A new connection always starts full."""
    stride = WIDTH * 3
    if len(current) != stride * HEIGHT:
        raise ValueError("incomplete framebuffer")
    if previous is None:
        return 0, HEIGHT, current
    changed = [i for i in range(HEIGHT)
               if previous[i*stride:(i+1)*stride] != current[i*stride:(i+1)*stride]]
    if not changed:
        raise ValueError("stale generation")
    top, end = changed[0], changed[-1] + 1
    return top, end-top, current[top*stride:end*stride]


def handshake(sock, key):
    challenge = read_exact(sock, 32) + secrets.token_bytes(32)
    sock.sendall(challenge[32:] + hmac.digest(key, b"G" + challenge, "sha256"))
    if not hmac.compare_digest(read_exact(sock, 32), hmac.digest(key, b"H" + challenge, "sha256")):
        raise ValueError("wrong QA peer")
    return sha(challenge)[:16]


class Session:
    def __init__(self, doc, surface, canvas):
        self.doc, self.surface, self.canvas = doc, surface, canvas
        self.gen = 0

    def run(self, sock, key):
        session = handshake(sock, key)
        log("connected", session=session)
        previous = None
        req = 0
        while True:
            ready, _, _ = select.select([sock, self.surface.wl], [], [], 120)
            if not ready:
                raise TimeoutError("editor inactive")
            if self.surface.wl in ready:
                self.surface.event()
            if sock not in ready:
                continue
            seq, length = struct.unpack("!II", read_exact(sock, 8))
            if seq != req + 1 or not 1 <= length <= 1024:
                raise ValueError("invalid command")
            cmd = read_exact(sock, length).decode()
            if not req and cmd != "focus":
                raise ValueError("reconnect requires focus")
            req = seq
            if cmd == "quit":
                sock.sendall(struct.pack("!II", req, 0))
                return
            self.gen += 1
            if self.gen > 1024:
                raise ValueError("QA session limit")
            op = cmd.partition(" ")[0]
            self.doc.edit(cmd)
            gen = self.gen
            log("input", gen=gen, session=session, seq=seq, op=op, chars=len(self.doc.text),
                document=sha(self.doc.text.encode()), zoom=self.doc.zoom)
            xrgb, expected = self.canvas.draw(self.doc, gen)
            rgb = self.surface.present(gen, xrgb)
            if gen == 1:
                # A frame callback can precede the compositor's first transaction.
                for _ in range(12):
                    if rgb == expected:
                        break
                    log("before_map", gen=gen, rgb=sha(rgb))
                    time.sleep(.025)
                    rgb = self.surface.capture()
            log("readback", gen=gen, reference=sha(expected), rgb=sha(rgb),
                fds=len(os.listdir("/proc/self/fd")))
            if rgb != expected:
                raise ValueError("compositor differs from Cairo")
            top, rows, pixels = damage(previous, rgb)
            encoded = zlib.compress(pixels, 1)
            header = struct.pack("!5I", req, gen, top, rows, len(encoded)) + hashlib.sha256(rgb).digest()
            sock.sendall(header + encoded)
            log("sent", gen=gen, top=top, rows=rows, size=len(encoded), wire=sha(encoded))
            previous = rgb


def main():
    os.umask(0o077)
    host = {"local": "127.0.0.1", "uml": "10.0.2.2"}[sys.argv[1]]
    port, token = Path("endpoint").read_bytes().split(b"\n", 1)
    if len(token) != 32 or not 1024 <= int(port) <= 65535:
        raise ValueError("invalid endpoint")
    doc = Document(Path.home() / "oe-qa-notes.txt")
    canvas = Canvas()
    surface = Surface(log)
    session = Session(doc, surface, canvas)
    deadline = now() + 120_000_000_000
    try:
        for _ in range(120):
            if now() > deadline:
                break
            try:
                with socket.create_connection((host, int(port)), timeout=6) as sock:
                    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                    session.run(sock, token)
                    log("quit", generations=session.gen)
                    return
            except (ConnectionError, EOFError, TimeoutError) as e:
                log("disconnected", reason=type(e).__name__, after=session.gen)
                if isinstance(e, EOFError) or isinstance(e, ConnectionResetError):
                    deadline = now() + 90_000_000_000
                # Stay responsive to Wayland pings during a brief display loss.
                if select.select([surface.wl], [], [], .25)[0]:
                    surface.event()
        raise TimeoutError("QA receiver unavailable")
    finally:
        surface.close()
        canvas.close()


if __name__ == "__main__":
    main()
