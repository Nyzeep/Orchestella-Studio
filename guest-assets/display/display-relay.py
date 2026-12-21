#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Original authenticated private display relay (Python >= 3.9, Linux).

Public CLI: --user orchestella --transport virtio|vsock|uml-loopback. No path overrides,
wildcard TCP listeners, shell commands, wtype, control protocol, framebuffer synthesis or GPU claims.

The root supervisor reads the fixed 0600 token and authenticates the dedicated host stream.
It launches a NEW Python interpreter as the normal user with empty supplementary groups.
Only display FDs cross exec; token/request memory, root environment and control FDs do not.
That worker checks/connects the fixed private wayvnc Unix socket before sending READY.
In uml-loopback mode, it also supports authenticated ORCHESTELLA/DISPLAY-SHM handoff to the
root-verified orchestella-shm-capture binary with only the hostfs shm_fd and ctrl_fd inherited.
A service manager should restart the virtio supervisor with a delay after a completed or
failed RFB session; malformed/auth-rejected preambles recover on the same display FD.
"""
import argparse
from dataclasses import dataclass
import hmac
import json
import math
import os
import pwd
import re
import select
import socket
import stat
import struct
import subprocess
import sys
import threading
import time

TOKEN_FILE = "/etc/droidlayer/bridge.token"
UML_TOKEN_FILE = "/run/orchestella/bridge.token"
DISPLAY_DEVICE = "/dev/virtio-ports/orchestella.display"
VSOCK_PORT = 9103
UML_LOOPBACK_HOST = "127.0.0.1"
UML_LOOPBACK_PORT = 65354
MAX_LINE = 128
MAX_DRAIN = 4096
MAX_AUTH_ATTEMPTS = 64
UML_LOOPBACK_MAX_AUTH_ATTEMPTS = 4
UML_LOOPBACK_AUTH_TIMEOUT = 5.0
MAX_BUFFER = 65536
CHUNK = 16384
AUTH_TIMEOUT = 10.0
WRITE_TIMEOUT = 10.0
READY = b"ORCHESTELLA/DISPLAY READY 1\n"
PREAMBLE = b"ORCHESTELLA/DISPLAY 1 "
SHM_PREAMBLE = b"ORCHESTELLA/DISPLAY-SHM 1 "
LAYERS_PREAMBLE = b"ORCHESTELLA/LAYERS 1 "
LAYERS_READY = b"ORCHESTELLA/LAYERS READY 1\n"
LAYERS_END = b"ORCHESTELLA/LAYERS END 1\n"
LAYERS_FRAME_PREFIX = b"ORCHESTELLA/LAYERS FRAME "
LAYERS_SOCKET_NAME = "orchestella-layers.sock"
BLEND_PREAMBLE = b"ORCHESTELLA/BLEND 1 "
BLEND_READY = b"ORCHESTELLA/BLEND READY 1\n"
MAX_SCENE_LAYERS = 32
MAX_LAYER_EDGE = 4096
MAX_LAYER_COORD = 32768
MAX_LAYERS_LINE = 16384
SHM_CAPTURE_BIN = "/usr/local/lib/orchestella/orchestella-shm-capture"
SHM_MIN_SIZE = 4096
MAX_KEYMAP_CODEPOINTS = 120


def _is_valid_xkb_codepoint(cp):
    return (
        isinstance(cp, int)
        and not isinstance(cp, bool)
        and 0x20 <= cp <= 0x10FFFF
        and not (0x7F <= cp <= 0x9F)
        and not (0xD800 <= cp <= 0xDFFF)
    )


def build_xkb_keymap(codepoints):
    """Build a NUL-terminated XKB keymap for up to 120 deduplicated Unicode scalar values."""
    unique = []
    seen = set()
    for cp in codepoints:
        if not _is_valid_xkb_codepoint(cp) or cp in seen:
            continue
        seen.add(cp)
        unique.append(cp)
        if len(unique) >= MAX_KEYMAP_CODEPOINTS:
            break
    if not unique:
        return b""
    maximum = 8 + len(unique)
    keycodes = "\n".join(f"    <K{idx}> = {8 + idx};" for idx in range(1, len(unique) + 1))
    symbols = "\n".join(f"    key <K{idx}> {{ [ U{cp:04X} ] }};" for idx, cp in enumerate(unique, 1))
    text = (
        "xkb_keymap {\n"
        'xkb_keycodes "(unnamed)" {\n'
        "    minimum = 8;\n"
        f"    maximum = {maximum};\n"
        f"{keycodes}\n"
        "};\n"
        'xkb_types "(unnamed)" { include "complete" };\n'
        'xkb_compatibility "(unnamed)" { include "complete" };\n'
        'xkb_symbols "(unnamed)" {\n'
        f"{symbols}\n"
        "};\n"
        "};\n"
    )
    return text.encode("utf-8") + b"\x00"


_RFB_VERSION = 0
_RFB_SECURITY = 1
_RFB_CLIENT_INIT = 2
_RFB_ACTIVE = 3
_RFB_PASSTHROUGH = 4
_RFB_SUPPORTED_VERSIONS = (b"RFB 003.008\n", b"RFB 003.007\n")
_RFB_MAX_ENCODINGS = 1024
_RFB_MAX_CUT_TEXT = 4 * 1024 * 1024


class RfbUnicodeKeyFilter:
    """RFC 6143 C2S framing filter that intercepts non-Latin-1 Unicode KeyEvents."""

    def __init__(self, inject_cb, on_forward=None):
        self._inject_cb = inject_cb
        self._on_forward = on_forward
        self._state = _RFB_VERSION
        self._buf = bytearray()
        self._skip_passthrough = 0
        self._pending_cps = []
        self._pending_raw = bytearray()
        self._pending_forward = bytearray()
        self._suppressed = {}
        self._batch_unmatched = {}
        self._out = bytearray()

    def _emit_forward(self, data):
        if not data:
            return
        chunk = bytes(data)
        if self._on_forward is not None:
            self._on_forward(chunk)
        self._out.extend(chunk)

    def _flush_pending_forward(self):
        if self._pending_forward:
            self._emit_forward(self._pending_forward)
            self._pending_forward.clear()

    def _flush_unicode_batch(self):
        if not self._pending_cps:
            return
        self._flush_pending_forward()
        batch = list(self._pending_cps)
        raw = bytes(self._pending_raw)
        unmatched = dict(self._batch_unmatched)
        self._pending_cps.clear()
        self._pending_raw.clear()
        self._batch_unmatched.clear()
        ok = False
        try:
            ok = bool(self._inject_cb(batch))
        except Rejected:
            raise
        except Exception:
            ok = False
        if not ok:
            for keysym, count in unmatched.items():
                remaining = self._suppressed.get(keysym, 0) - count
                if remaining > 0:
                    self._suppressed[keysym] = remaining
                else:
                    self._suppressed.pop(keysym, None)
            self._pending_forward.extend(raw)

    def _enter_passthrough(self, extra=b""):
        self._flush_unicode_batch()
        self._state = _RFB_PASSTHROUGH
        if self._buf:
            self._pending_forward.extend(self._buf)
            self._buf.clear()
        if extra:
            self._pending_forward.extend(extra)

    def feed(self, data):
        self._out.clear()
        if not data:
            return b""
        if self._state == _RFB_PASSTHROUGH:
            self._emit_forward(data)
            return bytes(self._out)

        view = memoryview(data)
        offset = 0
        total = len(view)

        while offset < total:
            if self._state == _RFB_PASSTHROUGH:
                self._pending_forward.extend(view[offset:])
                offset = total
                break

            if self._state == _RFB_VERSION:
                need = 12 - len(self._buf)
                take = min(need, total - offset)
                self._buf.extend(view[offset:offset + take])
                offset += take
                if not any(version.startswith(self._buf) for version in _RFB_SUPPORTED_VERSIONS):
                    self._enter_passthrough(view[offset:])
                    offset = total
                    break
                if len(self._buf) < 12:
                    break
                self._pending_forward.extend(self._buf)
                self._buf.clear()
                self._state = _RFB_SECURITY
                continue

            if self._state == _RFB_SECURITY:
                sec_type = view[offset]
                self._pending_forward.append(sec_type)
                offset += 1
                if sec_type == 1:
                    self._state = _RFB_CLIENT_INIT
                else:
                    self._enter_passthrough(view[offset:])
                    offset = total
                    break
                continue

            if self._state == _RFB_CLIENT_INIT:
                self._pending_forward.append(view[offset])
                offset += 1
                self._state = _RFB_ACTIVE
                continue

            # _RFB_ACTIVE
            if self._skip_passthrough > 0:
                take = min(self._skip_passthrough, total - offset)
                self._pending_forward.extend(view[offset:offset + take])
                offset += take
                self._skip_passthrough -= take
                continue

            self._buf.extend(view[offset:])
            offset = total
            self._drain_active_buffer()

        self._flush_pending_forward()
        self._flush_unicode_batch()
        self._flush_pending_forward()
        return bytes(self._out)

    def _drain_active_buffer(self):
        while self._buf:
            if self._skip_passthrough > 0:
                take = min(self._skip_passthrough, len(self._buf))
                self._pending_forward.extend(self._buf[:take])
                del self._buf[:take]
                self._skip_passthrough -= take
                continue

            msg_type = self._buf[0]
            if msg_type == 0:  # SetPixelFormat (20B)
                if len(self._buf) < 20:
                    return
                self._flush_unicode_batch()
                self._pending_forward.extend(self._buf[:20])
                del self._buf[:20]
            elif msg_type == 2:  # SetEncodings (4 + 4*n)
                if len(self._buf) < 4:
                    return
                _t, _pad, num_encodings = struct.unpack_from("!BBH", self._buf, 0)
                if num_encodings > _RFB_MAX_ENCODINGS:
                    self._enter_passthrough()
                    return
                self._flush_unicode_batch()
                self._pending_forward.extend(self._buf[:4])
                del self._buf[:4]
                self._skip_passthrough = 4 * num_encodings
            elif msg_type == 3:  # FramebufferUpdateRequest (10B)
                if len(self._buf) < 10:
                    return
                self._flush_unicode_batch()
                self._pending_forward.extend(self._buf[:10])
                del self._buf[:10]
            elif msg_type == 4:  # KeyEvent (8B)
                if len(self._buf) < 8:
                    return
                packet = bytes(self._buf[:8])
                del self._buf[:8]
                _t, down, _pad, keysym = struct.unpack("!BBHI", packet)
                cp = keysym & 0x001FFFFF
                is_unicode = (
                    0x01000100 <= keysym <= 0x0110FFFF
                    and 0x100 <= cp <= 0x10FFFF
                    and not (0xD800 <= cp <= 0xDFFF)
                )
                if is_unicode:
                    if down != 0:
                        self._flush_pending_forward()
                        self._pending_cps.append(cp)
                        self._pending_raw.extend(packet)
                        self._suppressed[keysym] = self._suppressed.get(keysym, 0) + 1
                        self._batch_unmatched[keysym] = self._batch_unmatched.get(keysym, 0) + 1
                    elif self._suppressed.get(keysym, 0) > 0:
                        remaining = self._suppressed[keysym] - 1
                        if remaining > 0:
                            self._suppressed[keysym] = remaining
                        else:
                            del self._suppressed[keysym]
                        batch_rem = self._batch_unmatched.get(keysym, 0)
                        if batch_rem > 1:
                            self._batch_unmatched[keysym] = batch_rem - 1
                        elif batch_rem == 1:
                            del self._batch_unmatched[keysym]
                        if self._pending_cps:
                            self._pending_raw.extend(packet)
                    else:
                        self._flush_unicode_batch()
                        self._pending_forward.extend(packet)
                else:
                    self._flush_unicode_batch()
                    self._pending_forward.extend(packet)
            elif msg_type == 5:  # PointerEvent (6B)
                if len(self._buf) < 6:
                    return
                self._flush_unicode_batch()
                self._pending_forward.extend(self._buf[:6])
                del self._buf[:6]
            elif msg_type == 6:  # ClientCutText (8B header + abs(signed_len))
                if len(self._buf) < 8:
                    return
                signed_len = struct.unpack_from("!B3xi", self._buf, 0)[1]
                body_len = abs(signed_len)
                if body_len > _RFB_MAX_CUT_TEXT:
                    self._enter_passthrough()
                    return
                self._flush_unicode_batch()
                self._pending_forward.extend(self._buf[:8])
                del self._buf[:8]
                self._skip_passthrough = body_len
            else:
                self._enter_passthrough()
                return


_WL_DISPLAY_ID = 1
_WL_REGISTRY_ID = 2
_WL_INIT_SYNC_ID = 3
_WL_SEAT_ID = 4
_WL_VK_MANAGER_ID = 5
_WL_VK_ID = 6
_WL_FIRST_DYNAMIC_ID = 7

_WL_DISPLAY_SYNC = 0
_WL_DISPLAY_GET_REGISTRY = 1
_WL_DISPLAY_EVENT_ERROR = 0
_WL_DISPLAY_EVENT_DELETE_ID = 1
_WL_REGISTRY_BIND = 0
_WL_REGISTRY_EVENT_GLOBAL = 0
_WL_CALLBACK_EVENT_DONE = 0
_WL_VK_MGR_CREATE = 0
_WL_VK_KEYMAP = 0
_WL_VK_KEY = 1
_WL_VK_MODIFIERS = 2
_WL_VK_DESTROY = 3
_WL_KEYMAP_FORMAT_XKB_V1 = 1
_WAYLAND_DISPLAY_RE = re.compile(r"^wayland-[0-9]{1,4}$")


def _wl_pack_string(text):
    raw = text.encode("utf-8") + b"\x00"
    pad = (-len(raw)) % 4
    return struct.pack("=I", len(raw)) + raw + (b"\x00" * pad)


def _wl_pack_message(obj_id, opcode, payload=b""):
    size = 8 + len(payload)
    return struct.pack("=II", obj_id, (size << 16) | opcode) + payload


def _read_wayland_display_name(runtime_fd, uid):
    orch_fd = None
    json_fd = None
    try:
        orch_fd = _checked_directory("orchestella", uid, 0o700, runtime_fd)
        json_fd = os.open("desktop-clients.json", os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC, dir_fd=orch_fd)
        info = os.fstat(json_fd)
        if not stat.S_ISREG(info.st_mode) or info.st_uid != uid or info.st_size > 4096:
            return "wayland-0"
        raw = os.read(json_fd, 4097)
        if len(raw) > 4096:
            return "wayland-0"
        parsed = json.loads(raw.decode("utf-8"))
        if isinstance(parsed, dict):
            for key in ("wayland_display", "display"):
                candidate = parsed.get(key)
                if isinstance(candidate, str) and _WAYLAND_DISPLAY_RE.fullmatch(candidate):
                    return candidate
        return "wayland-0"
    except (OSError, Rejected, ValueError, TypeError, UnicodeError):
        return "wayland-0"
    finally:
        if json_fd is not None:
            os.close(json_fd)
        if orch_fd is not None:
            os.close(orch_fd)


def _connect_private_wayland(timeout=1.0):
    uid = os.geteuid()
    gid = os.getegid()
    if uid < 1000 or gid == 0:
        raise Rejected("worker-identity")
    directories = []
    sock = None
    try:
        directories.append(_checked_directory("/run", 0))
        directories.append(_checked_directory("user", 0, dir_fd=directories[-1]))
        directories.append(_checked_directory(str(uid), uid, 0o700, directories[-1]))
        display_name = _read_wayland_display_name(directories[-1], uid)
        info = os.stat(display_name, dir_fd=directories[-1], follow_symlinks=False)
        if (not stat.S_ISSOCK(info.st_mode) or info.st_uid != uid
                or stat.S_IMODE(info.st_mode) & 0o002 or info.st_nlink != 1):
            raise Rejected("wayland-socket-permissions")
        sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        sock.settimeout(timeout)
        sock.connect("/proc/self/fd/" + str(directories[-1]) + "/" + display_name)
        _pid, peer_uid, _gid = struct.unpack("3i", sock.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))
        if peer_uid != uid:
            raise Rejected("wayland-socket-peer")
        return sock
    except BaseException:
        if sock is not None:
            sock.close()
        raise
    finally:
        for fd in reversed(directories):
            os.close(fd)


class WaylandVirtualKeyboard:
    """Pure-stdlib Wayland zwp_virtual_keyboard_v1 client for Unicode text injection."""

    def __init__(self, socket_factory=None, sync_timeout=1.0, post_flush_settle=0.025):
        self._socket_factory = socket_factory
        self._sync_timeout = sync_timeout
        self.post_flush_settle = post_flush_settle
        self._sock = None
        self._rx_buf = bytearray()
        self._globals = {}
        self._next_id = _WL_FIRST_DYNAMIC_ID
        self._free_ids = []
        self._keymap_map = {}

    def _alloc_id(self):
        if self._free_ids:
            return self._free_ids.pop()
        obj_id = self._next_id
        self._next_id += 1
        return obj_id

    def _read_until_callback(self, target_cb_id):
        deadline = time.monotonic() + self._sync_timeout
        done = False
        cmsg_space = socket.CMSG_SPACE(16 * struct.calcsize("=i"))
        while True:
            while len(self._rx_buf) >= 8:
                obj_id, size_op = struct.unpack_from("=II", self._rx_buf, 0)
                size = size_op >> 16
                opcode = size_op & 0xFFFF
                if size < 8 or size % 4 != 0:
                    raise OSError("wayland-invalid-message")
                if len(self._rx_buf) < size:
                    break
                payload = bytes(self._rx_buf[8:size])
                del self._rx_buf[:size]
                if obj_id == _WL_DISPLAY_ID:
                    if opcode == _WL_DISPLAY_EVENT_ERROR:
                        raise OSError("wayland-display-error")
                    if opcode == _WL_DISPLAY_EVENT_DELETE_ID and len(payload) >= 4:
                        deleted_id = struct.unpack_from("=I", payload, 0)[0]
                        if deleted_id >= _WL_FIRST_DYNAMIC_ID:
                            self._free_ids.append(deleted_id)
                elif obj_id == _WL_REGISTRY_ID and opcode == _WL_REGISTRY_EVENT_GLOBAL and len(payload) >= 8:
                    name, str_len = struct.unpack_from("=II", payload, 0)
                    padded = (str_len + 3) & ~3
                    if str_len >= 1 and 8 + padded + 4 <= len(payload):
                        iface = payload[8:8 + str_len - 1].decode("utf-8", errors="ignore")
                        version = struct.unpack_from("=I", payload, 8 + padded)[0]
                        self._globals.setdefault(iface, (name, version))
                elif obj_id == target_cb_id and opcode == _WL_CALLBACK_EVENT_DONE:
                    done = True
            if done:
                return
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError("wayland-sync-timeout")
            ready, _, _ = select.select([self._sock], [], [], remaining)
            if not ready:
                raise TimeoutError("wayland-sync-timeout")
            chunk, ancdata, _, _ = self._sock.recvmsg(4096, cmsg_space)
            for level, kind, raw_cmsg in ancdata:
                if level == socket.SOL_SOCKET and kind == socket.SCM_RIGHTS:
                    fd_size = struct.calcsize("=i")
                    count = len(raw_cmsg) // fd_size
                    for received_fd in struct.unpack(f"={count}i", raw_cmsg[:count * fd_size]):
                        try:
                            os.close(received_fd)
                        except OSError:
                            pass
            if not chunk:
                raise EOFError("wayland-eof")
            self._rx_buf.extend(chunk)

    def _ensure_connected(self):
        if self._sock is not None:
            return
        sock = self._socket_factory() if self._socket_factory is not None else _connect_private_wayland(self._sync_timeout)
        try:
            sock.settimeout(self._sync_timeout)
            self._sock = sock
            self._rx_buf.clear()
            self._globals.clear()
            self._next_id = _WL_FIRST_DYNAMIC_ID
            self._free_ids.clear()
            self._keymap_map.clear()

            init_wire = (
                _wl_pack_message(_WL_DISPLAY_ID, _WL_DISPLAY_GET_REGISTRY, struct.pack("=I", _WL_REGISTRY_ID))
                + _wl_pack_message(_WL_DISPLAY_ID, _WL_DISPLAY_SYNC, struct.pack("=I", _WL_INIT_SYNC_ID))
            )
            self._sock.sendall(init_wire)
            self._read_until_callback(_WL_INIT_SYNC_ID)

            if "wl_seat" not in self._globals or "zwp_virtual_keyboard_manager_v1" not in self._globals:
                raise OSError("wayland-virtual-keyboard-unavailable")

            seat_name, _seat_ver = self._globals["wl_seat"]
            vk_mgr_name, _vk_ver = self._globals["zwp_virtual_keyboard_manager_v1"]
            cb_id = self._alloc_id()
            bind_wire = (
                _wl_pack_message(
                    _WL_REGISTRY_ID, _WL_REGISTRY_BIND,
                    struct.pack("=I", seat_name) + _wl_pack_string("wl_seat") + struct.pack("=II", 1, _WL_SEAT_ID),
                )
                + _wl_pack_message(
                    _WL_REGISTRY_ID, _WL_REGISTRY_BIND,
                    struct.pack("=I", vk_mgr_name) + _wl_pack_string("zwp_virtual_keyboard_manager_v1")
                    + struct.pack("=II", 1, _WL_VK_MANAGER_ID),
                )
                + _wl_pack_message(_WL_VK_MANAGER_ID, _WL_VK_MGR_CREATE, struct.pack("=II", _WL_SEAT_ID, _WL_VK_ID))
                + _wl_pack_message(_WL_DISPLAY_ID, _WL_DISPLAY_SYNC, struct.pack("=I", cb_id))
            )
            self._sock.sendall(bind_wire)
            self._read_until_callback(cb_id)
        except BaseException:
            self.close()
            raise

    def _send_keymap(self, unique_cps):
        keymap_bytes = build_xkb_keymap(unique_cps)
        if not keymap_bytes:
            return
        fd = os.memfd_create("orchestella-xkb", os.MFD_CLOEXEC)
        try:
            view = memoryview(keymap_bytes)
            while view:
                written = os.write(fd, view)
                if written <= 0:
                    raise OSError("memfd-write-failed")
                view = view[written:]
            os.lseek(fd, 0, os.SEEK_SET)
            msg = _wl_pack_message(
                _WL_VK_ID, _WL_VK_KEYMAP,
                struct.pack("=II", _WL_KEYMAP_FORMAT_XKB_V1, len(keymap_bytes)),
            )
            sent = self._sock.sendmsg([msg], [(socket.SOL_SOCKET, socket.SCM_RIGHTS, struct.pack("=i", fd))])
            if sent != len(msg):
                raise OSError("wayland-keymap-short-send")
        finally:
            os.close(fd)
        self._sock.sendall(_wl_pack_message(_WL_VK_ID, _WL_VK_MODIFIERS, struct.pack("=IIII", 0, 0, 0, 0)))
        self._keymap_map = {cp: idx for idx, cp in enumerate(unique_cps, 1)}

    def _inject_sub_batch(self, sub_batch):
        self._ensure_connected()
        if any(cp not in self._keymap_map for cp in sub_batch):
            unique = list(dict.fromkeys(sub_batch))
            self._send_keymap(unique)
        ts = int(time.monotonic() * 1000) & 0xFFFFFFFF
        wire = bytearray()
        for cp in sub_batch:
            keycode = self._keymap_map[cp]
            wire.extend(_wl_pack_message(_WL_VK_ID, _WL_VK_KEY, struct.pack("=III", ts, keycode, 1)))
            wire.extend(_wl_pack_message(_WL_VK_ID, _WL_VK_KEY, struct.pack("=III", ts, keycode, 0)))
        cb_id = self._alloc_id()
        wire.extend(_wl_pack_message(_WL_DISPLAY_ID, _WL_DISPLAY_SYNC, struct.pack("=I", cb_id)))
        self._sock.sendall(wire)
        self._read_until_callback(cb_id)

    def inject_codepoints(self, codepoints):
        valid = [cp for cp in codepoints if _is_valid_xkb_codepoint(cp)]
        if not valid:
            return True
        sub_batches = []
        current = []
        current_unique = set()
        for cp in valid:
            if cp not in current_unique and len(current_unique) >= MAX_KEYMAP_CODEPOINTS:
                sub_batches.append(current)
                current = []
                current_unique = set()
            current.append(cp)
            current_unique.add(cp)
        if current:
            sub_batches.append(current)

        for sub_batch in sub_batches:
            injected = False
            for _attempt in range(2):
                try:
                    self._inject_sub_batch(sub_batch)
                    injected = True
                    break
                except (OSError, Rejected, TimeoutError, EOFError):
                    self.close()
            if not injected:
                return False
        return True

    def close(self):
        sock = self._sock
        self._sock = None
        self._rx_buf.clear()
        self._globals.clear()
        self._free_ids.clear()
        self._keymap_map.clear()
        if sock is not None:
            try:
                sock.sendall(_wl_pack_message(_WL_VK_ID, _WL_VK_DESTROY))
            except OSError:
                pass
            try:
                sock.close()
            except OSError:
                pass


class Rejected(Exception):
    """A static classification only. Never attach token, request, paths or OS exceptions."""


def write_all(fd, data, timeout=WRITE_TIMEOUT):
    view = memoryview(data)
    end = time.monotonic() + timeout
    while view:
        remaining = end - time.monotonic()
        if remaining <= 0 or not select.select([], [fd], [], remaining)[1]:
            raise Rejected("write-timeout")
        try:
            count = os.write(fd, view)
        except BlockingIOError:
            continue
        if count <= 0:
            raise Rejected("write-ended")
        view = view[count:]


def write_error(fd, code):
    if code not in ("auth", "protocol", "timeout", "unavailable", "shm-unavailable", "layers-unavailable", "limit"):
        raise ValueError("unknown static display error")
    write_all(fd, b"ORCHESTELLA/DISPLAY ERROR " + code.encode("ascii") + b"\n")


def read_auth_line(fd, timeout=AUTH_TIMEOUT):
    """Never prefetch RFB bytes. Drain overlong lines only up to a fixed byte/time limit."""
    result = bytearray()
    end = time.monotonic() + timeout
    oversized = False
    for _ in range(MAX_DRAIN):
        remaining = end - time.monotonic()
        if remaining <= 0 or not select.select([fd], [], [], remaining)[0]:
            raise Rejected("auth-timeout")
        try:
            byte = os.read(fd, 1)
        except BlockingIOError:
            continue
        if not byte:
            return None
        if len(result) < MAX_LINE:
            result.extend(byte)
        else:
            oversized = True
        if byte == b"\n":
            return b"" if oversized else bytes(result)
    raise Rejected("auth-framing")


def authorize_mode(read_fd, write_fd, token, timeout=AUTH_TIMEOUT, max_attempts=MAX_AUTH_ATTEMPTS,
                   allow_shm=False, allow_layers=False, allow_blend=False):
    if not re.fullmatch(b"[0-9a-f]{64}", token):
        raise Rejected("token-format")
    preambles = [(PREAMBLE, "rfb")]
    if allow_shm:
        preambles.append((SHM_PREAMBLE, "shm"))
    if allow_layers:
        preambles.append((LAYERS_PREAMBLE, "layers"))
    if allow_blend:
        preambles.append((BLEND_PREAMBLE, "blend"))
    preambles = tuple(preambles)
    for _ in range(max_attempts):
        try:
            line = read_auth_line(read_fd, timeout)
        except Rejected:
            write_error(write_fd, "timeout")
            return None
        if line is None:
            return None
        matched_mode = None
        candidate = None
        if line.endswith(b"\n"):
            for prefix, mode in preambles:
                if len(line) == len(prefix) + 65 and line.startswith(prefix):
                    matched_mode = mode
                    candidate = line[len(prefix):-1]
                    break
        if matched_mode is None:
            write_error(write_fd, "protocol")
            continue
        if not re.fullmatch(b"[0-9a-f]{64}", candidate):
            write_error(write_fd, "protocol")
            continue
        if not hmac.compare_digest(token, candidate):
            write_error(write_fd, "auth")
            continue
        return matched_mode
    write_error(write_fd, "limit")
    return None


def authorize(read_fd, write_fd, token, timeout=AUTH_TIMEOUT, max_attempts=MAX_AUTH_ATTEMPTS):
    return authorize_mode(read_fd, write_fd, token, timeout=timeout, max_attempts=max_attempts, allow_shm=False) == "rfb"


@dataclass(frozen=True)
class RelayStats:
    host_read_bytes: int
    backend_read_bytes: int
    backend_written_bytes: int
    host_written_bytes: int
    maximum_buffer_bytes: int


def relay_bytes(host_read_fd, host_write_fd, backend, stall_timeout=WRITE_TIMEOUT, unicode_injector=None):
    """One select loop, two <=64KiB buffers, partial writes, no retries after stream failure."""
    backend_fd = backend.fileno()
    for fd in set((host_read_fd, host_write_fd, backend_fd)):
        os.set_blocking(fd, False)
    buffers = [bytearray(), bytearray()]
    sources = [host_read_fd, backend_fd]
    destinations = [backend_fd, host_write_fd]
    reads = [0, 0]
    writes = [0, 0]
    progress = [time.monotonic(), time.monotonic()]
    maximum = 0
    ended = False
    last_backend_write = 0.0
    key_filter = None
    if unicode_injector is not None:
        inject_fn = (
            unicode_injector.inject_codepoints
            if hasattr(unicode_injector, "inject_codepoints")
            else unicode_injector
        )
        post_flush_settle = float(getattr(unicode_injector, "post_flush_settle", 0.0))

        def flush_backend_buffer():
            nonlocal last_backend_write
            while buffers[0]:
                now_inner = time.monotonic()
                remaining = stall_timeout - (now_inner - progress[0])
                if remaining <= 0 or not select.select([], [backend_fd], [], remaining)[1]:
                    raise Rejected("stream-stalled")
                try:
                    written = os.write(backend_fd, buffers[0])
                except BlockingIOError:
                    continue
                if written <= 0:
                    raise Rejected("stream-ended")
                del buffers[0][:written]
                writes[0] += written
                now_done = time.monotonic()
                progress[0] = now_done
                last_backend_write = now_done

        def on_forward(part):
            nonlocal maximum
            if not buffers[0]:
                progress[0] = time.monotonic()
            buffers[0].extend(part)
            maximum = max(maximum, len(buffers[0]))

        def ordered_inject(codepoints):
            flush_backend_buffer()
            if post_flush_settle > 0.0 and last_backend_write > 0.0:
                settle = post_flush_settle - (time.monotonic() - last_backend_write)
                if settle > 0.0:
                    time.sleep(settle)
            return bool(inject_fn(codepoints))

        key_filter = RfbUnicodeKeyFilter(ordered_inject, on_forward=on_forward)

    while True:
        if ended and not any(buffers):
            return RelayStats(reads[0], reads[1], writes[0], writes[1], maximum)
        now = time.monotonic()
        pending = [index for index in range(2) if buffers[index]]
        if any(now - progress[index] >= stall_timeout for index in pending):
            raise Rejected("stream-stalled")
        read_fds = [] if ended else [sources[index] for index in range(2) if len(buffers[index]) < MAX_BUFFER]
        write_fds = [destinations[index] for index in pending]
        wait = min((stall_timeout - (now - progress[index]) for index in pending), default=None)
        readable, writable, _ = select.select(read_fds, write_fds, [], wait)
        for index in range(2):
            if destinations[index] in writable and buffers[index]:
                try:
                    count = os.write(destinations[index], buffers[index])
                except BlockingIOError:
                    continue
                if count <= 0:
                    raise Rejected("stream-ended")
                del buffers[index][:count]
                writes[index] += count
                progress[index] = time.monotonic()
                if index == 0:
                    last_backend_write = progress[index]
            if not ended and sources[index] in readable:
                try:
                    data = os.read(sources[index], min(CHUNK, MAX_BUFFER - len(buffers[index])))
                except BlockingIOError:
                    continue
                if not data:
                    if index == 0 and host_read_fd == host_write_fd:
                        return RelayStats(reads[0], reads[1], writes[0], writes[1], maximum)
                    ended = True
                    continue
                reads[index] += len(data)
                if index == 0 and key_filter is not None:
                    key_filter.feed(data)
                else:
                    if not buffers[index]:
                        progress[index] = time.monotonic()
                    buffers[index].extend(data)
                    maximum = max(maximum, len(buffers[index]))


def serve_session(read_fd, write_fd, connect_backend, unicode_injector=None, ready=READY):
    """Authorized session seam. Return False only if connect failed before READY."""
    try:
        backend = connect_backend()
    except (OSError, Rejected):
        write_error(write_fd, "unavailable")
        return False
    try:
        write_all(write_fd, ready)
        relay_bytes(read_fd, write_fd, backend, unicode_injector=unicode_injector)
        return True
    finally:
        backend.close()


def _clamp_int_field(raw, key, low, high, default=0):
    val = raw.get(key, default)
    if isinstance(val, bool) or not isinstance(val, int):
        raise Rejected("layer-field")
    if val < low:
        return low
    if val > high:
        return high
    return val


def sanitize_layer_entry(raw):
    """Validate and bound-clamp one multi-surface scene layer metadata descriptor."""
    if not isinstance(raw, dict):
        raise Rejected("layer-entry")
    surface_id = raw.get("surface_id")
    if isinstance(surface_id, bool) or not isinstance(surface_id, int):
        raise Rejected("layer-surface-id")
    if surface_id <= 0 or surface_id > (1 << 63) - 1:
        raise Rejected("layer-surface-id")
    alpha = raw.get("alpha", 1.0)
    if isinstance(alpha, bool) or not isinstance(alpha, (int, float)):
        raise Rejected("layer-alpha")
    alpha_f = float(alpha)
    if not math.isfinite(alpha_f):
        raise Rejected("layer-alpha")
    if alpha_f < 0.0:
        alpha_f = 0.0
    elif alpha_f > 1.0:
        alpha_f = 1.0
    visible = raw.get("visible", True)
    if not isinstance(visible, bool):
        raise Rejected("layer-visible")
    return {
        "surface_id": surface_id,
        "z_order": _clamp_int_field(raw, "z_order", -32768, 32768, 0),
        "x": _clamp_int_field(raw, "x", -MAX_LAYER_COORD, MAX_LAYER_COORD, 0),
        "y": _clamp_int_field(raw, "y", -MAX_LAYER_COORD, MAX_LAYER_COORD, 0),
        "w": _clamp_int_field(raw, "w", 0, MAX_LAYER_EDGE, 0),
        "h": _clamp_int_field(raw, "h", 0, MAX_LAYER_EDGE, 0),
        "crop_x": _clamp_int_field(raw, "crop_x", 0, MAX_LAYER_EDGE, 0),
        "crop_y": _clamp_int_field(raw, "crop_y", 0, MAX_LAYER_EDGE, 0),
        "crop_w": _clamp_int_field(raw, "crop_w", 0, MAX_LAYER_EDGE, 0),
        "crop_h": _clamp_int_field(raw, "crop_h", 0, MAX_LAYER_EDGE, 0),
        "transform": _clamp_int_field(raw, "transform", 0, 7, 0),
        "alpha": alpha_f,
        "visible": visible,
    }


def sanitize_layers_payload(payload):
    """Validate scene layer list size, duplicate surface IDs, and deterministic Z-order."""
    if not isinstance(payload, dict):
        raise Rejected("layers-payload")
    gen = _clamp_int_field(payload, "generation", 0, (1 << 63) - 1, 0)
    raw_layers = payload.get("layers")
    if not isinstance(raw_layers, list):
        raise Rejected("layers-list")
    if len(raw_layers) > MAX_SCENE_LAYERS:
        raise Rejected("layers-count")
    seen_ids = set()
    sanitized = []
    for entry in raw_layers:
        clean = sanitize_layer_entry(entry)
        sid = clean["surface_id"]
        if sid in seen_ids:
            raise Rejected("layers-duplicate")
        seen_ids.add(sid)
        sanitized.append(clean)
    sanitized.sort(key=lambda item: (item["z_order"], item["surface_id"]))
    return {"generation": gen, "layers": sanitized}


def _reject_json_constant(_constant):
    raise Rejected("layers-json-constant")


def encode_layers_frame(payload):
    """Encode a sanitized multi-surface scene metadata frame line."""
    clean = sanitize_layers_payload(payload)
    encoded = json.dumps(clean, separators=(",", ":"), allow_nan=False).encode("utf-8")
    frame = LAYERS_FRAME_PREFIX + encoded + b"\n"
    if len(frame) > MAX_LAYERS_LINE:
        raise Rejected("layers-frame-size")
    return frame


def decode_layers_frame(line_bytes):
    """Decode and validate a wire-format ORCHESTELLA/LAYERS FRAME line."""
    if not isinstance(line_bytes, (bytes, bytearray)):
        raise Rejected("layers-frame-type")
    if len(line_bytes) > MAX_LAYERS_LINE or not line_bytes.endswith(b"\n"):
        raise Rejected("layers-frame-size")
    raw_line = bytes(line_bytes[:-1])
    if raw_line.startswith(LAYERS_FRAME_PREFIX):
        json_bytes = raw_line[len(LAYERS_FRAME_PREFIX):]
    else:
        raise Rejected("layers-frame-prefix")
    try:
        parsed = json.loads(json_bytes.decode("utf-8"), parse_constant=_reject_json_constant)
    except (UnicodeDecodeError, json.JSONDecodeError, ValueError):
        raise Rejected("layers-json") from None
    return sanitize_layers_payload(parsed)


def serve_layers_session(read_fd, write_fd, connect_layers_backend, stall_timeout=WRITE_TIMEOUT):
    """Authorized multi-surface scene metadata session. Returns False only on connect failure."""
    try:
        backend = connect_layers_backend()
    except (OSError, Rejected):
        write_error(write_fd, "layers-unavailable")
        return False
    try:
        write_all(write_fd, LAYERS_READY)
        backend_fd = backend.fileno()
        in_buf = bytearray()
        out_buf = bytearray()
        progress = time.monotonic()
        same_fd = read_fd == write_fd
        while True:
            now = time.monotonic()
            if out_buf and now - progress >= stall_timeout:
                raise Rejected("stream-stalled")
            read_fds = [backend_fd]
            if not same_fd:
                read_fds.append(read_fd)
            elif len(out_buf) == 0:
                read_fds.append(read_fd)
            write_fds = [write_fd] if out_buf else []
            wait = (stall_timeout - (now - progress)) if out_buf else None
            readable, writable, _ = select.select(read_fds, write_fds, [], wait)
            if write_fd in writable and out_buf:
                try:
                    written = os.write(write_fd, out_buf)
                except BlockingIOError:
                    written = 0
                if written < 0:
                    raise Rejected("stream-ended")
                if written > 0:
                    del out_buf[:written]
                    progress = time.monotonic()
            if read_fd in readable:
                try:
                    peer_data = os.read(read_fd, 4096)
                except BlockingIOError:
                    peer_data = None
                if peer_data == b"":
                    return True
            if backend_fd in readable:
                try:
                    chunk = os.read(backend_fd, CHUNK)
                except BlockingIOError:
                    chunk = None
                if chunk == b"":
                    # A TCP relay may keep the return path open after the Unix
                    # producer exits. End this scene explicitly, after its last
                    # complete frame. Older readers ignore non-FRAME lines.
                    if not out_buf:
                        progress = time.monotonic()
                    out_buf.extend(LAYERS_END)
                    while out_buf:
                        now_inner = time.monotonic()
                        remaining = stall_timeout - (now_inner - progress)
                        if remaining <= 0 or not select.select([], [write_fd], [], remaining)[1]:
                            raise Rejected("stream-stalled")
                        try:
                            written = os.write(write_fd, out_buf)
                        except BlockingIOError:
                            continue
                        if written <= 0:
                            raise Rejected("stream-ended")
                        del out_buf[:written]
                        progress = time.monotonic()
                    return True
                if chunk:
                    in_buf.extend(chunk)
                    if len(in_buf) > MAX_LAYERS_LINE * 4:
                        raise Rejected("layers-line-overflow")
                    while True:
                        nl = in_buf.find(b"\n")
                        if nl < 0:
                            break
                        line = bytes(in_buf[:nl + 1])
                        del in_buf[:nl + 1]
                        if not line.strip():
                            continue
                        if len(line) > MAX_LAYERS_LINE:
                            raise Rejected("layers-frame-size")
                        if line.startswith(LAYERS_FRAME_PREFIX):
                            payload = decode_layers_frame(line)
                        else:
                            try:
                                parsed = json.loads(line[:-1].decode("utf-8"), parse_constant=_reject_json_constant)
                            except (UnicodeDecodeError, json.JSONDecodeError, ValueError):
                                raise Rejected("layers-json") from None
                            payload = sanitize_layers_payload(parsed)
                        frame = encode_layers_frame(payload)
                        if not out_buf:
                            progress = time.monotonic()
                        out_buf.extend(frame)
    finally:
        backend.close()


def serve_host(read_fd, write_fd, token, start_session,
               auth_timeout=AUTH_TIMEOUT, max_attempts=MAX_AUTH_ATTEMPTS,
               start_shm_session=None, start_layers_session=None, start_blend_session=None):
    """Root preamble loop. Callbacks perform isolated privilege drop/exec or a local test peer."""
    allow_shm = start_shm_session is not None
    allow_layers = start_layers_session is not None
    while True:
        mode = authorize_mode(
            read_fd,
            write_fd,
            token,
            timeout=auth_timeout,
            max_attempts=max_attempts,
            allow_shm=allow_shm,
            allow_layers=allow_layers,
            allow_blend=start_blend_session is not None,
        )
        if mode is None:
            return False
        if mode == "shm":
            starter = start_shm_session
        elif mode == "layers":
            starter = start_layers_session
        elif mode == "blend":
            starter = start_blend_session
        else:
            starter = start_session
        if starter():
            return True


def _checked_directory(path, owner, mode=None, dir_fd=None):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC, dir_fd=dir_fd)
    try:
        info = os.fstat(fd)
        actual = stat.S_IMODE(info.st_mode)
        if info.st_uid != owner or (mode is not None and actual != mode) or (mode is None and actual & 0o022):
            raise Rejected("directory-permissions")
        return fd
    except BaseException:
        os.close(fd)
        raise


def _read_checked_token(root_dir, sub_dir):
    root_fd = _checked_directory(root_dir, 0)
    config = None
    token_fd = None
    try:
        config = _checked_directory(sub_dir, 0, dir_fd=root_fd)
        token_fd = os.open("bridge.token", os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC, dir_fd=config)
        info = os.fstat(token_fd)
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != 0 or info.st_nlink != 1
                or stat.S_IMODE(info.st_mode) != 0o600 or info.st_size not in (64, 65)):
            raise Rejected("token-permissions")
        token = os.read(token_fd, 66)
        if token.endswith(b"\n"):
            token = token[:-1]
        if not re.fullmatch(b"[0-9a-f]{64}", token):
            raise Rejected("token-format")
        return token
    finally:
        if token_fd is not None:
            os.close(token_fd)
        if config is not None:
            os.close(config)
        os.close(root_fd)


def read_token_file(transport="virtio"):
    """Only the verified existing guest-agent token path is read; never logged or passed to exec."""
    if transport == "uml-loopback":
        for root_dir, sub_dir in (("/run", "orchestella"), ("/etc", "orchestella")):
            try:
                return _read_checked_token(root_dir, sub_dir)
            except FileNotFoundError:
                continue
        return _read_checked_token("/etc", "droidlayer")
    return _read_checked_token("/etc", "droidlayer")


def normal_user(name):
    if not re.fullmatch(r"[a-z_][a-z0-9_-]{0,31}", name):
        raise Rejected("user")
    try:
        user = pwd.getpwnam(name)
    except KeyError:
        raise Rejected("user") from None
    if (user.pw_uid < 1000 or user.pw_gid == 0 or not user.pw_dir.startswith("/")
            or user.pw_shell in ("", "/bin/false", "/sbin/nologin", "/usr/sbin/nologin")):
        raise Rejected("user")
    return user


def private_socket_path(user):
    return "/run/user/" + str(user.pw_uid) + "/orchestella/wayvnc.sock"


def private_layers_socket_path(user):
    return "/run/user/" + str(user.pw_uid) + "/orchestella/" + LAYERS_SOCKET_NAME


def _connect_private_unix_socket(user, sock_name):
    """Pin checked runtime directories, verify socket ownership/mode and Linux peer credentials."""
    if os.geteuid() != user.pw_uid or os.getegid() != user.pw_gid or os.getgroups():
        raise Rejected("worker-identity")
    directories = []
    backend = None
    try:
        directories.append(_checked_directory("/run", 0))
        directories.append(_checked_directory("user", 0, dir_fd=directories[-1]))
        directories.append(_checked_directory(str(user.pw_uid), user.pw_uid, 0o700, directories[-1]))
        directories.append(_checked_directory("orchestella", user.pw_uid, 0o700, directories[-1]))
        info = os.stat(sock_name, dir_fd=directories[-1], follow_symlinks=False)
        if (not stat.S_ISSOCK(info.st_mode) or info.st_uid != user.pw_uid
                or stat.S_IMODE(info.st_mode) & 0o077 or info.st_nlink != 1):
            raise Rejected("socket-permissions")
        backend = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        backend.settimeout(5)
        backend.connect("/proc/self/fd/" + str(directories[-1]) + "/" + sock_name)
        _pid, uid, _gid = struct.unpack("3i", backend.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))
        if uid != user.pw_uid:
            raise Rejected("socket-peer")
        backend.setblocking(False)
        return backend
    except BaseException:
        if backend is not None:
            backend.close()
        raise
    finally:
        for fd in reversed(directories):
            os.close(fd)


def connect_private_backend(user):
    return _connect_private_unix_socket(user, "wayvnc.sock")


def connect_private_layers_backend(user):
    return _connect_private_unix_socket(user, LAYERS_SOCKET_NAME)


def connect_desktop_blend(user):
    # The control token stays in the supervisor. Only relay compositor pixels
    # to a verified labwc peer, never another app owned by the same user.
    backend = _connect_private_unix_socket(user, "desktop-blend.sock")
    try:
        pid, uid, _ = struct.unpack("3i", backend.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))
        if uid != user.pw_uid or pid < 1 or os.readlink("/proc/%d/exe" % pid) != "/usr/bin/labwc":
            raise Rejected("blend-peer")
        return backend
    except BaseException:
        backend.close()
        raise


def open_display_device():
    """Accept the fixed virtio alias (normally a udev symlink) only to a named vport character device."""
    dev = _checked_directory("/dev", 0)
    ports = None
    result = None
    try:
        ports = _checked_directory("virtio-ports", 0, dir_fd=dev)
        info = os.stat("orchestella.display", dir_fd=ports, follow_symlinks=False)
        if stat.S_ISLNK(info.st_mode):
            target = os.readlink("orchestella.display", dir_fd=ports)
            resolved = os.path.normpath(os.path.join("/dev/virtio-ports", target))
            if not re.fullmatch(r"/dev/vport[0-9]+p[0-9]+", resolved):
                raise Rejected("device-path")
            name = os.path.basename(resolved)
            # sysfs is kernel-owned; check that the fixed alias really names the dedicated display port.
            with open("/sys/class/virtio-ports/" + name + "/name", "rb") as identity:
                if identity.read(128) != b"orchestella.display\n":
                    raise Rejected("device-name")
            result = os.open(name, os.O_RDWR | os.O_NOFOLLOW | os.O_CLOEXEC | os.O_NONBLOCK | os.O_NOCTTY, dir_fd=dev)
        else:
            result = os.open("orchestella.display", os.O_RDWR | os.O_NOFOLLOW | os.O_CLOEXEC | os.O_NONBLOCK | os.O_NOCTTY, dir_fd=ports)
        info = os.fstat(result)
        if not stat.S_ISCHR(info.st_mode) or info.st_uid != 0 or stat.S_IMODE(info.st_mode) != 0o600:
            raise Rejected("device-permissions")
        major, minor = os.major(info.st_rdev), os.minor(info.st_rdev)
        with open("/sys/dev/char/" + str(major) + ":" + str(minor) + "/name", "rb") as identity:
            if identity.read(128) != b"orchestella.display\n":
                raise Rejected("device-name")
        opened = result
        result = None
        return opened
    finally:
        if result is not None:
            os.close(result)
        if ports is not None:
            os.close(ports)
        os.close(dev)


def create_vsock_listener():
    """A successful bind/listen is a local transport probe, not an AVF display capability result."""
    if not hasattr(socket, "AF_VSOCK"):
        raise Rejected("vsock-unavailable")
    listener = socket.socket(socket.AF_VSOCK, socket.SOCK_STREAM)
    try:
        listener.bind((socket.VMADDR_CID_ANY, VSOCK_PORT))
        listener.listen(1)
        return listener
    except BaseException:
        listener.close()
        raise


def create_uml_loopback_listener(port=UML_LOOPBACK_PORT):
    """Bind strictly to 127.0.0.1 for UML loopback transport; never bind a wildcard address."""
    listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        listener.bind((UML_LOOPBACK_HOST, port))
        listener.listen(4)
        return listener
    except BaseException:
        listener.close()
        raise


def _enable_tcp_keepalive(sock):
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
    except OSError:
        return
    for opt_name, value in (("TCP_KEEPIDLE", 10), ("TCP_KEEPINTVL", 3), ("TCP_KEEPCNT", 3)):
        opt = getattr(socket, opt_name, None)
        if opt is not None:
            try:
                sock.setsockopt(socket.IPPROTO_TCP, opt, value)
            except OSError:
                pass


def serve_uml_loopback(listener, supervisor, max_connections=None, max_concurrent=4):
    """Accept bounded concurrent loopback peers so SHM/RFB and LAYERS streams coexist cleanly."""
    handled = 0
    slots = threading.Semaphore(max(1, int(max_concurrent)))
    workers = []

    def _run_peer(host_sock):
        try:
            with host_sock:
                try:
                    host_sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                except OSError:
                    pass
                _enable_tcp_keepalive(host_sock)
                host_sock.setblocking(False)
                try:
                    supervisor(host_sock.fileno(), host_sock.fileno())
                except (OSError, Rejected):
                    pass
        finally:
            slots.release()

    try:
        while max_connections is None or handled < max_connections:
            host, address = listener.accept()
            handled += 1
            if not address or address[0] != UML_LOOPBACK_HOST:
                with host:
                    continue
            if not slots.acquire(blocking=False):
                with host:
                    continue
            t = threading.Thread(target=_run_peer, args=(host,), daemon=True)
            t.start()
            workers = [w for w in workers if w.is_alive()]
            workers.append(t)
    finally:
        if max_connections is not None:
            for t in workers:
                t.join(timeout=5.0)


def _launch_unprivileged_worker(flag, user, read_fd, write_fd):
    """Exec clears root token memory. No shell, user text, environment credentials or control FDs."""
    script = os.path.realpath(__file__)
    info = os.stat(script, follow_symlinks=False)
    if not stat.S_ISREG(info.st_mode) or info.st_uid != 0 or stat.S_IMODE(info.st_mode) & 0o022:
        raise Rejected("worker-source-permissions")
    child = subprocess.Popen(
        [sys.executable, "-I", "-B", script, flag, str(read_fd), str(write_fd), user.pw_name],
        pass_fds=tuple(set((read_fd, write_fd))), close_fds=True,
        stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        user=user.pw_uid, group=user.pw_gid, extra_groups=(), cwd="/", env={"LANG": "C.UTF-8"})
    try:
        return child.wait()
    finally:
        if child.poll() is None:
            child.terminate()
            try:
                child.wait(timeout=3)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait()


def launch_worker(user, read_fd, write_fd):
    return _launch_unprivileged_worker("--session", user, read_fd, write_fd)


def launch_layers_worker(user, read_fd, write_fd):
    return _launch_unprivileged_worker("--layers-session", user, read_fd, write_fd)


def _verify_shm_capture_binary(user):
    parent = os.path.dirname(SHM_CAPTURE_BIN) or "/"
    parent_info = os.stat(parent, follow_symlinks=False)
    if not stat.S_ISDIR(parent_info.st_mode) or parent_info.st_uid != 0 or (stat.S_IMODE(parent_info.st_mode) & 0o022):
        raise Rejected("shm-binary-parent-permissions")
    info = os.stat(SHM_CAPTURE_BIN, follow_symlinks=False)
    mode = stat.S_IMODE(info.st_mode)
    executable = bool(mode & stat.S_IXOTH) or (
        getattr(info, "st_gid", -1) == user.pw_gid and bool(mode & stat.S_IXGRP)
    )
    if not stat.S_ISREG(info.st_mode) or info.st_uid != 0 or (mode & 0o022) or not executable:
        raise Rejected("shm-binary-permissions")
    return SHM_CAPTURE_BIN


def open_display_shm():
    """Open the fixed UML hostfs display ring file as root without following symlinks."""
    run_fd = None
    orch_fd = None
    hostfs_fd = None
    shm_fd = None
    try:
        run_fd = _checked_directory("/run", 0)
        orch_fd = _checked_directory("orchestella", 0, dir_fd=run_fd)
        hostfs_fd = os.open(
            "display-hostfs",
            os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC,
            dir_fd=orch_fd,
        )
        hostfs_info = os.fstat(hostfs_fd)
        if not stat.S_ISDIR(hostfs_info.st_mode) or (stat.S_IMODE(hostfs_info.st_mode) & 0o022):
            raise Rejected("shm-directory-permissions")
        shm_fd = os.open(
            "display.shm",
            os.O_RDWR | os.O_NOFOLLOW | os.O_CLOEXEC,
            dir_fd=hostfs_fd,
        )
        info = os.fstat(shm_fd)
        if not stat.S_ISREG(info.st_mode) or (stat.S_IMODE(info.st_mode) & 0o077) or info.st_size < SHM_MIN_SIZE:
            raise Rejected("shm-file-invalid")
        opened = shm_fd
        shm_fd = None
        return opened
    finally:
        if shm_fd is not None:
            os.close(shm_fd)
        if hostfs_fd is not None:
            os.close(hostfs_fd)
        if orch_fd is not None:
            os.close(orch_fd)
        if run_fd is not None:
            os.close(run_fd)


def launch_shm_worker(user, read_fd, write_fd):
    """Verify capture binary, open display.shm as root, and exec unprivileged SHM worker."""
    if read_fd != write_fd:
        raise Rejected("shm-ctrl-fd")
    binary = _verify_shm_capture_binary(user)
    shm_fd = open_display_shm()
    runtime_dir = "/run/user/" + str(user.pw_uid)
    try:
        child = subprocess.Popen(
            [binary, "--shm-fd", str(shm_fd), "--ctrl-fd", str(read_fd), "--runtime-dir", runtime_dir],
            pass_fds=(shm_fd, read_fd),
            close_fds=True,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            user=user.pw_uid,
            group=user.pw_gid,
            extra_groups=(),
            cwd="/",
            env={
                "LANG": "C.UTF-8",
                "XDG_RUNTIME_DIR": runtime_dir,
                "HOME": user.pw_dir,
            },
        )
    finally:
        os.close(shm_fd)
    try:
        return child.wait()
    finally:
        if child.poll() is None:
            child.terminate()
            try:
                child.wait(timeout=3)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait()


class _Arguments(argparse.ArgumentParser):
    def error(self, _message):
        raise Rejected("arguments")


def wait_virtio_host_ready(fd, poll_interval=0.05):
    """Wait while virtio-serial reports POLLHUP (including POLLIN|POLLHUP) or idle without exiting."""
    if not hasattr(select, "poll"):
        return
    poller = select.poll()
    poller.register(fd, select.POLLIN)
    while True:
        events = poller.poll(int(poll_interval * 1000))
        if not events:
            continue
        _fd, mask = events[0]
        if mask & select.POLLNVAL:
            raise Rejected("device-invalid")
        if mask & (select.POLLHUP | select.POLLERR):
            time.sleep(poll_interval)
            continue
        return


def create_supervisor(transport, user, token):
    """Build the authenticated supervisor callback for a transport."""
    def supervisor(read_fd, write_fd):
        result = [0]
        def start():
            try:
                result[0] = launch_worker(user, read_fd, write_fd)
            except (OSError, Rejected):
                write_error(write_fd, "unavailable")
                return False
            return result[0] != 2
        start_shm = None
        if transport == "uml-loopback":
            def start_shm():
                try:
                    result[0] = launch_shm_worker(user, read_fd, write_fd)
                except (OSError, Rejected):
                    write_error(write_fd, "shm-unavailable")
                    return False
                return result[0] != 2
        def start_layers():
            try:
                result[0] = launch_layers_worker(user, read_fd, write_fd)
            except (OSError, Rejected):
                write_error(write_fd, "layers-unavailable")
                return False
            return result[0] != 2
        def start_blend():
            try:
                result[0] = _launch_unprivileged_worker("--blend-session", user, read_fd, write_fd)
            except (OSError, Rejected):
                write_error(write_fd, "blend-unavailable")
                return False
            return result[0] != 2
        auth_timeout = UML_LOOPBACK_AUTH_TIMEOUT if transport == "uml-loopback" else AUTH_TIMEOUT
        max_attempts = UML_LOOPBACK_MAX_AUTH_ATTEMPTS if transport == "uml-loopback" else MAX_AUTH_ATTEMPTS
        serve_host(
            read_fd,
            write_fd,
            token,
            start,
            auth_timeout=auth_timeout,
            max_attempts=max_attempts,
            start_shm_session=start_shm,
            start_layers_session=start_layers,
            start_blend_session=start_blend if transport == "uml-loopback" else None,
        )
        return result[0]
    return supervisor


def main(argv=None):
    parser = _Arguments(description="Private authenticated display relay; CPU-copy bytes, capture unverified.")
    parser.add_argument("--user", default="orchestella")
    parser.add_argument("--transport", choices=("virtio", "vsock", "uml-loopback"), default="virtio")
    parser.add_argument("--session", nargs=3, help=argparse.SUPPRESS)
    parser.add_argument("--layers-session", nargs=3, help=argparse.SUPPRESS)
    parser.add_argument("--blend-session", nargs=3, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    if args.blend_session is not None:
        read_fd, write_fd = int(args.blend_session[0]), int(args.blend_session[1])
        if read_fd < 3 or write_fd < 3:
            raise Rejected("worker-descriptors")
        user = normal_user(args.blend_session[2])
        return 0 if serve_session(
            read_fd, write_fd, lambda: connect_desktop_blend(user), ready=BLEND_READY,
        ) else 2
    if args.layers_session is not None:
        read_fd, write_fd = int(args.layers_session[0]), int(args.layers_session[1])
        if read_fd < 3 or write_fd < 3:
            raise Rejected("worker-descriptors")
        user = normal_user(args.layers_session[2])
        return 0 if serve_layers_session(
            read_fd, write_fd, lambda: connect_private_layers_backend(user),
        ) else 2
    if args.session is not None:
        read_fd, write_fd = int(args.session[0]), int(args.session[1])
        if read_fd < 3 or write_fd < 3:
            raise Rejected("worker-descriptors")
        user = normal_user(args.session[2])
        injector = WaylandVirtualKeyboard()
        try:
            return 0 if serve_session(
                read_fd, write_fd, lambda: connect_private_backend(user),
                unicode_injector=injector,
            ) else 2
        finally:
            injector.close()
    if os.geteuid() != 0:
        raise Rejected("supervisor-identity")
    user = normal_user(args.user)
    token = read_token_file(args.transport)
    supervisor = create_supervisor(args.transport, user, token)

    if args.transport == "virtio":
        fd = open_display_device()
        try:
            while True:
                wait_virtio_host_ready(fd)
                code = supervisor(fd, fd)
                if code == 2:
                    time.sleep(0.2)
        finally:
            os.close(fd)
    if args.transport == "uml-loopback":
        with create_uml_loopback_listener() as listener:
            serve_uml_loopback(listener, supervisor)
        return 0
    with create_vsock_listener() as listener:
        while True:
            host, address = listener.accept()
            with host:
                if address[0] != socket.VMADDR_CID_HOST:
                    continue
                host.setblocking(False)
                supervisor(host.fileno(), host.fileno())


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, Rejected, ValueError):
        print("display relay refused or transport failed; capability unverified", file=sys.stderr)
        sys.exit(1)
    except KeyboardInterrupt:
        sys.exit(0)
