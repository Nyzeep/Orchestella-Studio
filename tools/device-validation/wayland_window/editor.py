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
import unicodedata
import zlib

from surface import Surface, WIDTH, HEIGHT, TW, TH, COLS, FULL, read_exact, now


def sha(data):
    return hashlib.sha256(data).hexdigest()


# Bounded by the session limit. The guest writes telemetry once, after unmap.
events = []


def log(event, **fields):
    events.append(dict(event=event, ns=now(), **fields))


def cells(text):
    return sum(2 if unicodedata.east_asian_width(ch) in ("W", "F") else 1 for ch in text)


class Document:
    """A fixed, private UTF-8 note. No path or executable comes from the peer."""

    def __init__(self, path):
        self.path = path
        self.saved = self.text = ""
        self.cursor = 0
        self.zoom = False
        self.first = 0
        self.clip = ""
        self.status = "New note"
        if path.exists():
            self.edit("open")

    def layout(self):
        size, step, rows, cols = (30, 45, 7, 38) if self.zoom else (20, 31, 10, 57)
        lines, starts, column = [""], [0], 0
        for i, ch in enumerate(self.text):
            n = cells(ch)
            if ch != "\n" and column + n > cols:
                lines.append("")
                starts.append(i)
                column = 0
            if ch != "\n":
                lines[-1] += ch
                column += n
            # An explicit newline immediately after a full row is one break.
            if ch == "\n" or (column == cols and self.text[i+1:i+2] != "\n"):
                lines.append("")
                starts.append(i + 1)
                column = 0
        row = max(i for i, offset in enumerate(starts) if offset <= self.cursor)
        col = cells(self.text[starts[row]:self.cursor])
        return size, step, rows, lines, starts, row, col

    def navigate(self, command):
        size, step, rows, lines, starts, row, col = self.layout()
        if command in ("wheel-up", "wheel-down"):
            self.first = max(0, min(len(lines)-rows, self.first + (3 if command == "wheel-down" else -3)))
            return
        if command.startswith("point "):
            x, y = map(int, command[6:].split())
            if not (0 <= x < WIDTH and 0 <= y < HEIGHT):
                raise ValueError("outside note")
            if not 78 <= y < 78 + rows*step:
                return
            row = min(len(lines)-1, self.first + (y-78)//step)
            col = max(0, round((x-82) / (size*.6)))
        elif command in ("home", "end"):
            col = 0 if command == "home" else 999
        else:
            row = max(0, min(len(lines)-1, row + (1 if command == "down" else -1)))
        self.cursor = starts[row]
        for ch in lines[row]:
            col -= cells(ch)
            if col < 0:
                break
            self.cursor += 1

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
        elif command == "delete":
            self.text = left + right[1:]
        elif command in ("up", "down", "home", "end", "wheel-up", "wheel-down") or command.startswith("point "):
            self.navigate(command)
            if command.startswith("wheel-"):
                return
        elif command == "copy":
            # Only this fixed synthetic selection can enter the private QA buffer.
            self.clip = "中文" if left.endswith("中文") else ""
            self.status = "Sample copied" if self.clip else "No sample"
            return
        elif command == "paste":
            if self.clip:
                self.edit("type " + self.clip)
            return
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
            content = self.path.read_bytes().decode()
            if len(content) > 2048 or any(not ch.isprintable() and ch != "\n" for ch in content):
                raise ValueError("invalid note text")
            self.saved = self.text = content
            self.cursor = len(self.text)
            self.status = "Reopened"
            return
        elif command == "zoom":
            self.zoom = not self.zoom
        elif command == "focus":
            self.clip = ""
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
        self.rows = {}
        self.previous = {}
        self.header = self.step = None
        self.pixels = memoryview(self.data).cast("B")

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

    def text_line(self, y, size, text):
        if text.isascii():
            self.label(82, y, size, "e9eff6", text)
            return
        x = 82
        for ch in text:
            if not ch.isascii():
                self.api.cairo_select_font_face(self.ctx, b"Droid Sans Fallback", 0, 0)
            self.label(x, y, size, "e9eff6", ch)
            x += cells(ch)*round(size*.6)
            if not ch.isascii():
                self.api.cairo_select_font_face(self.ctx, b"DejaVu Sans Mono", 0, 0)

    def draw(self, doc, gen, follow=True):
        # Retain the Cairo surface. Repaint only changed lines, the dirty marker
        # and the footer. Clip candidate tiles by comparing their actual bytes.
        bands = set()
        dirty = doc.saved != doc.text
        if self.header != dirty:
            self.header = dirty
            self.box(0, 0, WIDTH, 60, "262e3d")
            self.box(0, 58, 230, 2, "7cdec6")
            self.label(26, 38, 22, "f3f5fa", "notes.txt" + (" *" if dirty else ""))
            self.label(546, 37, 18, "b8c6d9", "Wayland / Linux")
            bands.update(range(2))
        size, step, rows, lines, _, row, col = doc.layout()
        if follow:
            doc.first = min(row, max(doc.first, row-rows+1))
        doc.first = max(0, min(doc.first, len(lines)-rows))
        if self.step != step:
            self.step = step
            self.rows.clear()
            self.box(0, 60, WIDTH, 341, "181d26")
            bands.update(range(1, 13))
        for slot in range(rows):
            n, y = doc.first + slot, 78 + slot*step
            line = (n, lines[n], col if n == row else -1) if n < len(lines) else None
            if self.rows.get(slot) == line:
                continue
            self.rows[slot] = line
            bands.update(range(y//TH, (y+step-1)//TH+1))
            self.box(0, y, WIDTH, step, "202839" if n == row else "181d26")
            if line is None:
                continue
            if n == row:
                self.box(82 + col*round(size*.6), y+3, 2, step-6, "7cdec6")
            self.label(14, y+size, 16, "9aabc2", str(n+1).rjust(4))
            self.text_line(y+size, size, lines[n])
        self.box(0, 401, WIDTH, 47, "262e3d")
        self.label(24, 431, 18, "7cdec6", doc.status)
        self.label(369, 431, 17, "c3d1e4", f"UTF-8    {150 if doc.zoom else 100}%    {len(doc.text):4}    #{gen:04}")
        bands.update(range(12, 14))
        self.api.cairo_surface_flush(self.surface)
        if self.api.cairo_status(self.ctx):
            raise RuntimeError("Cairo error")
        changed = []
        for band in sorted(bands):
            pos = band * TH * WIDTH * 4
            current = bytes(self.pixels[pos:pos+TH*WIDTH*4])
            old = self.previous.get(band)
            self.previous[band] = current
            if old == current:
                continue
            for x in range(COLS):
                begin = x * TW * 4
                if old is None or any(current[i:i+TW*4] != old[i:i+TW*4]
                                      for i in range(begin, len(current), WIDTH*4)):
                    changed.append(band * COLS + x)
        if not changed:
            raise ValueError("unchanged generation")
        return changed

    def tiles(self, changed):
        pieces = []
        for index in changed:
            band, x = divmod(index, COLS)
            src = self.previous[band]
            start = x * TW * 4
            tile = b"".join(src[i:i+TW*4] for i in range(start, len(src), WIDTH*4))
            pieces.extend((bytes([index]), rgb24(tile)))
        return b"".join(pieces)

    def close(self):
        self.api.cairo_destroy(self.ctx)
        self.api.cairo_surface_destroy(self.surface)


def rgb24(xrgb):
    rgb = bytearray(len(xrgb)//4*3)
    for i in range(3):
        rgb[i::3] = xrgb[2-i::4]
    return bytes(rgb)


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


def handshake(sock, key, *, derive=False):
    challenge = read_exact(sock, 32) + secrets.token_bytes(32)
    sock.sendall(challenge[32:] + hmac.digest(key, b"G" + challenge, "sha256"))
    if not hmac.compare_digest(read_exact(sock, 32), hmac.digest(key, b"H" + challenge, "sha256")):
        raise ValueError("wrong QA peer")
    identity = sha(challenge)[:16]
    return (identity, hmac.digest(key, b"notes-v2" + challenge, "sha256")) if derive else identity


def request(sock, secret, expected):
    header = read_exact(sock, 8)
    seq, size = struct.unpack("!II", header)
    if seq != expected or not 1 <= size <= 1024:
        raise ValueError("invalid command")
    text = read_exact(sock, size)
    tag = read_exact(sock, 32)
    if not hmac.compare_digest(hmac.digest(secret, b"Q"+header+text, "sha256"), tag):
        raise ValueError("invalid command tag")
    return text.decode()


def response(sock, secret, seq, gen, top=0, rows=0, payload=b"", digest=b""):
    header = struct.pack("!5I", seq, gen, top, rows, len(payload))
    prefix = header + digest + payload
    tag = hmac.digest(secret, b"R"+prefix, "sha256")
    ready = now()
    sock.sendall(prefix + tag)
    return ready, tag.hex()


class Session:
    def __init__(self, doc, surface, canvas):
        self.doc, self.surface, self.canvas = doc, surface, canvas
        self.gen = 0

    def run(self, sock, key):
        session, secret = handshake(sock, key, derive=True)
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
            cmd = request(sock, secret, req+1)
            start = now()
            if not req:
                if cmd not in ("focus", "focus direct"):
                    raise ValueError("reconnect requires focus")
                direct = cmd == "focus direct"
                cmd = "focus"
                log("connected", session=session, mode="direct" if direct else "audit")
            elif cmd.startswith("focus"):
                raise ValueError("mode change requires new connection")
            req += 1
            if cmd == "quit":
                response(sock, secret, req, 0)
                return
            self.gen += 1
            if self.gen > 1024:
                raise ValueError("QA session limit")
            op = cmd.partition(" ")[0]
            self.doc.edit(cmd)
            gen = self.gen
            log("input", gen=gen, session=session, seq=req, op=op, chars=len(self.doc.text),
                document=sha(self.doc.text.encode()), zoom=self.doc.zoom, start=start,
                cursor=self.doc.cursor)
            changed = self.canvas.draw(self.doc, gen, op not in ("wheel-up", "wheel-down", "refresh"))
            rendered = now()
            self.surface.present(gen, self.canvas.pixels, FULL if req == 1 else changed)
            if direct:
                # The retained application pixels are the source of this SHM
                # submission. No access to compositor-owned buffers or output.
                tiles = FULL if req == 1 else changed
                payload = self.canvas.tiles(tiles)
                top, rows, digest = 0, len(tiles), b""
                log("source", gen=gen, tiles=list(tiles), fds=len(os.listdir("/proc/self/fd")))
            else:
                capture_start = now()
                rgb = self.surface.capture()
                captured = now()
                expected = rgb24(self.canvas.data.raw)
                if gen == 1:
                    for _ in range(12):
                        if rgb == expected:
                            break
                        log("before_map", gen=gen, rgb=sha(rgb))
                        time.sleep(.025)
                        rgb = self.surface.capture()
                        captured = now()
                log("readback", gen=gen, reference=sha(expected), rgb=sha(rgb),
                    captureStart=capture_start, captured=captured, fds=len(os.listdir("/proc/self/fd")))
                if rgb != expected:
                    raise ValueError("compositor differs from Cairo")
                top, rows, pixels = damage(previous, rgb)
                payload = zlib.compress(pixels, 1)
                digest = hashlib.sha256(rgb).digest()
                previous = rgb
            ready, tag = response(sock, secret, req, gen, top, rows, payload, digest)
            log("sent", gen=gen, top=top, rows=rows, size=len(payload), rendered=rendered,
                ready=ready, first=self.doc.first, wire=tag if direct else sha(payload))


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
                if surface.callback or surface.wl.fileno() < 0:
                    raise
                log("disconnected", reason=type(e).__name__, after=session.gen)
                if isinstance(e, (EOFError, ConnectionResetError, BrokenPipeError, TimeoutError)):
                    deadline = now() + 90_000_000_000
                # Stay responsive to Wayland pings during a brief display loss.
                if select.select([surface.wl], [], [], .25)[0]:
                    surface.event()
        raise TimeoutError("QA receiver unavailable")
    finally:
        try:
            surface.close()
        finally:
            canvas.close()
            for event in events:
                print(json.dumps(event, separators=(",", ":")))


if __name__ == "__main__":
    main()
