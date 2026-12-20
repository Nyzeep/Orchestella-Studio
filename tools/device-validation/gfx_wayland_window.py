#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""W04 single-output launcher. Relay one client's Wayland connection to labwc.

Only the QA ICD understands the private lease socket. Placement is restricted
to an opaque, active, output-sized xdg_toplevel at scale 1. No client titles,
input, pixels or Wayland messages are logged.
"""
import argparse
import array
import contextlib
import json
import os
import select
import signal
import socket
import stat
import struct
import subprocess
import sys
import time


def word(data, offset=0):
    return struct.unpack_from("=I", data, offset)[0]


class Window:
    """Track configure -> ack -> commit on the actual xdg/wl object pair."""

    def __init__(self, width, height):
        self.extent = width, height
        self.registries = set()
        self.outputs = set()
        self.shells = set()
        self.shms = set()
        self.unsupported = set()
        self.pools = set()
        self.buffers = {}
        self.surface = self.xdg = self.top = None
        self.pending = self.current = self.serial = None
        self.buffer = self.attached = None
        self.acked = self.revoked = False
        self.unfocused = False
        self.frames = 0

    def visible(self):
        return (len(self.outputs) == 1 and not self.revoked and self.acked and self.current == self.extent
                and self.buffer == self.extent and self.top is not None)

    def revoke(self):
        self.revoked = True

    def event(self, obj, op, data):
        if self.revoked:
            return
        if obj == 1 and op == 1:  # wl_display.delete_id
            old = word(data)
            for objects in (self.registries, self.shells, self.shms, self.pools, self.unsupported):
                objects.discard(old)
            self.buffers.pop(old, None)
        elif obj in self.registries:
            if op == 0 and data[8:8 + word(data, 4)] == b"wl_output\0":
                self.outputs.add(word(data))
                if len(self.outputs) != 1:
                    self.revoke()
            elif op == 1 and word(data) in self.outputs:
                self.revoke()
        elif obj == self.top:
            if op == 0:  # xdg_toplevel.configure
                w, h, size = struct.unpack_from("=iiI", data)
                if size != len(data) - 12 or size % 4:
                    raise ValueError("configure")
                states = set(v for v, in struct.iter_unpack("=I", data[12:]))
                self.unfocused = 4 not in states
                # fullscreen, activated, neither resizing nor suspended.
                self.pending = (w, h) if {2, 4} <= states and not {3, 9} & states else None
                self.current = None  # await the matching serial, ack and commit
                self.acked = False
                self.serial = None
            elif op == 1:  # close
                self.revoked = True
        elif obj == self.xdg and op == 0:
            self.serial = word(data)
            self.acked = False

    def request(self, obj, op, data):
        if self.revoked:
            return b""
        if obj == 1 and op == 1:
            self.registries.add(word(data))
        elif obj in self.registries and op == 0:  # wl_registry.bind
            count = word(data, 4)
            name = data[8:8 + count]
            new_id = word(data, 12 + ((count + 3) & ~3))
            if name == b"xdg_wm_base\0":
                self.shells.add(new_id)
            elif name == b"wl_shm\0":
                self.shms.add(new_id)
            elif name in (b"wl_subcompositor\0", b"wp_viewporter\0"):
                self.unsupported.add(new_id)
        elif obj in self.unsupported and op == 1:
            self.revoke()  # get_subsurface or get_viewport
        elif obj in self.shms and op == 0:
            self.pools.add(word(data))
        elif obj in self.pools and op == 0:  # wl_shm_pool.create_buffer
            self.buffers[word(data)] = struct.unpack_from("=ii", data, 8)
        elif obj in self.shells and op == 2:  # get_xdg_surface
            if self.xdg is not None:
                self.revoked = True  # includes popups and a second window
            else:
                self.xdg, self.surface = struct.unpack("=II", data)
        elif obj == self.xdg:
            if op == 1 and self.top is None and not self.revoked:
                self.top = word(data)
                # xdg_toplevel.set_fullscreen(NULL). labwc can decline it.
                return struct.pack("=III", self.top, (12 << 16) | 11, 0)
            if op == 4:  # ack_configure
                self.acked = self.serial == word(data)
            if op in (0, 2) or (op == 3 and struct.unpack("=iiii", data) != (0, 0, *self.extent)):
                self.revoked = True
        elif obj == self.top and op in (0, 12, 13):
            self.revoked = True
        elif obj == self.surface:
            if op == 1:
                self.attached = self.buffers.get(word(data), ())
                if word(data, 4) or word(data, 8):
                    self.revoked = True
            elif op == 6:
                if self.acked:
                    self.current = self.pending
                if self.attached is not None:
                    self.buffer, self.attached = self.attached, None
                    if self.buffer:
                        self.frames += 1
                    else:
                        self.revoked = True
            elif (op in (0, 10) or (op == 7 and word(data)) or (op == 8 and word(data) != 1)):
                self.revoked = True
        return b""


class Pipe:
    """Keep both byte and SCM_RIGHTS order across fragmented Wayland messages."""

    def __init__(self, inspect, revoke):
        self.inspect = inspect
        self.revoke = revoke
        self.data = bytearray()
        self.fds = array.array("i")

    def close(self):
        for fd in self.fds:
            os.close(fd)
        del self.fds[:]

    def relay(self, src, dst):
        chunk, anc, flags, _ = src.recvmsg(65536, socket.CMSG_SPACE(64 * self.fds.itemsize),
                                           socket.MSG_CMSG_CLOEXEC)
        for level, typ, values in anc:
            if (level, typ) == (socket.SOL_SOCKET, socket.SCM_RIGHTS):
                self.fds.frombytes(values)
        if flags & socket.MSG_CTRUNC or len(self.fds) > 64:
            raise ValueError("descriptors")
        if not chunk:
            return False
        self.data.extend(chunk)
        out = bytearray()
        offset = 0
        while len(self.data) - offset >= 8:
            obj, tag = struct.unpack_from("=II", self.data, offset)
            size = tag >> 16
            if not obj or size < 8 or size % 4:
                raise ValueError("packet")
            if len(self.data) - offset < size:
                break
            frame = self.data[offset:offset + size]
            out += frame
            try:
                out += self.inspect(obj, tag & 65535, frame[8:]) or b""
            except (ValueError, struct.error):
                # A valid outer frame can still carry an unknown layout. Stop
                # inferring metadata and pass it unchanged to libwayland.
                self.revoke()
            offset += size
        del self.data[:offset]
        if out:
            ancillary = [(socket.SOL_SOCKET, socket.SCM_RIGHTS, self.fds)] if self.fds else []
            sent = dst.sendmsg([out], ancillary)
            self.close()
            if sent < len(out):
                dst.sendall(memoryview(out)[sent:])
        return True


def stop(child):
    if child.poll() is None:
        child.terminate()
        try:
            child.wait(timeout=2)
        except subprocess.TimeoutExpired:
            child.kill()
            child.wait()


def publish(layers, generation, sid, extent):
    w, h = extent
    items = [dict(surface_id=sid, z_order=1, x=0, y=0, w=w, h=h)] if sid else []
    layers.sendall(json.dumps(dict(generation=generation, layers=items)).encode("ascii") + b"\n")


def run(args):
    os.umask(0o077)
    runtime = os.environ["XDG_RUNTIME_DIR"]
    directory = os.path.join(runtime, "orchestella")
    info = os.stat(directory, follow_symlinks=False)
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.geteuid() or info.st_mode & 0o077:
        raise ValueError("directory")
    window = Window(args.width, args.height)
    with contextlib.ExitStack() as stack:
        own = stack.enter_context
        listener = own(socket.socket(socket.AF_UNIX))
        path = os.path.join(directory, "orchestella-layers.sock")
        listener.bind(path)
        stack.callback(os.unlink, path)
        os.chmod(path, 0o600)
        listener.listen(1)
        listener.settimeout(16)
        print("GFX_READY", flush=True)
        layers = own(listener.accept()[0])
        cred = layers.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12)
        if struct.unpack("=iII", cred)[1] != os.geteuid():
            raise ValueError("peer")
        layers.settimeout(1)
        publish(layers, 1, 0, window.extent)
        upstream = own(socket.socket(socket.AF_UNIX))
        upstream.settimeout(1)
        upstream.connect(os.path.join(runtime, os.getenv("WAYLAND_DISPLAY", "wayland-0")))
        client, app = map(own, socket.socketpair())
        client.settimeout(1)
        control, driver = map(own, socket.socketpair(type=socket.SOCK_SEQPACKET))
        control.settimeout(0.25)
        env = dict(os.environ, WAYLAND_SOCKET=str(app.fileno()),
                   ORCHESTELLA_QA_WINDOW_FD=str(driver.fileno()), ORCHESTELLA_VK_HOST_COMPOSITE="1")
        child = subprocess.Popen(args.command, env=env, pass_fds=(app.fileno(), driver.fileno()),
                                 stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                 stderr=subprocess.DEVNULL)
        stack.callback(stop, child)
        app.close()
        driver.close()
        requests, events = Pipe(window.request), Pipe(window.event)
        stack.callback(requests.close)
        stack.callback(events.close)
        offer = None
        direct = renew = covered = 0
        fallback = None
        reported_map = False
        watches = [client, upstream, control, layers]
        while child.poll() is None:
            ready = select.select(watches, [], [], 0.1)[0]
            if layers in ready:  # metadata transport went away
                control.close()
                watches.remove(layers)
                if control in watches:
                    watches.remove(control)
                offer = None
            if upstream in ready and not events.relay(upstream, client):
                break
            if client in ready:
                try:
                    if not requests.relay(client, upstream):
                        break
                except ConnectionResetError:
                    break  # the application may have closed with unread events
            if control in ready and control in watches:
                packet = control.recv(25)
                if not packet:
                    watches.remove(control)
                    offer = None
                else:
                    sid, wl_id, w, h, reserved = struct.unpack("=QIIII", packet)
                    if sid >> 32 != child.pid or reserved or not sid & 0xffffffff:
                        raise ValueError("offer")
                    if direct:
                        window.revoked = True
                    else:
                        offer = sid, wl_id, (w, h)
            now = time.monotonic()
            if not reported_map and window.visible():
                print("GFX_MAPPED", *window.extent, flush=True)
                reported_map = True
            eligible = (offer and window.visible() and offer[1] == window.surface
                        and offer[2] == window.extent and fallback is None)
            if eligible and now >= renew:
                if not direct:
                    publish(layers, 2, offer[0], window.extent)
                    direct = now
                    print("GFX_ACTIVE", *window.extent, window.frames, flush=True)
                control.sendall(struct.pack("=QQ", offer[0], time.monotonic_ns()))
                renew = now + 0.15
            if direct and not eligible and fallback is None:
                fallback = window.frames
                if layers in watches:
                    publish(layers, 3, 0, window.extent)
                if offer:
                    control.sendall(struct.pack("=QQ", offer[0], 0))
                print("GFX_REVOKED", flush=True)
            if args.exercise and direct and not covered and now >= direct + 3:
                if fallback is not None:
                    raise ValueError("early_revoke")
                terminal = subprocess.Popen(["foot", "--app-id=w04-wayland-cover", "sleep", "10"],
                                            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                stack.callback(stop, terminal)
                covered = now
            if args.exercise and covered and fallback is not None and window.frames >= fallback + 3:
                if terminal.poll() is not None or window.pending is not None:
                    raise ValueError("focus")
                print("GFX_WINDOW_OK", window.frames - fallback, flush=True)
                return 0
        if args.exercise:
            print("GFX_FAIL_client_exit", flush=True)
            return 1
        return child.wait(timeout=2)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--exercise", action="store_true")
    parser.add_argument("width", type=int)
    parser.add_argument("height", type=int)
    parser.add_argument("command", nargs=argparse.REMAINDER)
    options = parser.parse_args()
    if not options.command or not all(0 < v <= 4096 for v in (options.width, options.height)):
        parser.error("expected output dimensions and a Wayland command")
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(124))
    try:
        sys.exit(run(options))
    except (OSError, ValueError, struct.error, subprocess.SubprocessError) as error:
        print("GFX_FAIL_" + type(error).__name__, flush=True)
        sys.exit(1)
