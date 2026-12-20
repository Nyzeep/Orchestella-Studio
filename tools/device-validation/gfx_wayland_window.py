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
import re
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
        self.committed = set()
        self.surface = self.xdg = self.top = None
        self.pending = self.current = self.serial = None
        self.geometry = self.next_geometry = None
        self.buffer = self.attached = None
        self.fresh_buffer = False
        self.acked = self.revoked = False
        self.unfocused = False
        self.frames = 0
        self.commits = 0

    def visible(self, extent=None):
        extent = extent or self.extent
        return (len(self.outputs) == 1 and not self.revoked and self.current == extent
                and self.buffer == extent and self.geometry in (None, extent) and self.top is not None)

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
            self.committed.discard(old)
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
                # An unchanged configure can leave the prior committed geometry
                # in force. Any incompatible state hides it before the next ack.
                if self.current != self.pending:
                    self.current = None
                    self.fresh_buffer = False
                self.acked = False
                self.serial = None
            elif op == 1:  # close
                self.revoked = True
        elif obj == self.xdg and op == 0:
            self.serial = word(data)
            self.acked = False
        elif obj == self.surface and ((op == 2 and word(data) != 1) or (op == 3 and word(data))):
            self.revoke()  # preferred_buffer_scale / preferred_buffer_transform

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
        elif obj in self.buffers and op == 0:  # swapped out during configure
            self.committed.discard(obj)
            self.buffers.pop(obj)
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
            if op == 3:  # xdg_surface.set_window_geometry is double buffered
                x, y, w, h = struct.unpack("=iiii", data)
                if x or y or not 0 < w <= 4096 or not 0 < h <= 4096:
                    self.revoke()
                self.next_geometry = (w, h)
            if op in (0, 2):
                self.revoked = True
        elif obj == self.top and op in (0, 12, 13):
            self.revoked = True
        elif obj == self.surface:
            if op == 1:
                self.attached = word(data)
                if word(data, 4) or word(data, 8):
                    self.revoked = True
            elif op == 6:
                self.commits += 1
                if self.next_geometry is not None:
                    self.geometry, self.next_geometry = self.next_geometry, None
                if self.acked:
                    self.current = self.pending
                if self.attached is not None:
                    self.buffer = self.buffers.get(self.attached)
                    self.fresh_buffer = self.current is not None and self.buffer == self.current
                    if self.buffer:
                        self.committed.add(self.attached)
                        self.frames += 1
                    else:
                        self.revoked = True
                    self.attached = None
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


def receive_offer(control, pid, display_inode):
    # A socketpair's SO_PEERCRED identifies its creator. Authenticate the
    # actual sender after exec using SCM_CREDENTIALS on each new swapchain.
    packet, anc, flags, _ = control.recvmsg(32, socket.CMSG_SPACE(12), socket.MSG_CMSG_CLOEXEC)
    credential = None
    for level, kind, values in anc:
        if (level, kind) == (socket.SOL_SOCKET, socket.SCM_CREDENTIALS):
            credential = struct.unpack("=iII", values)
        elif (level, kind) == (socket.SOL_SOCKET, socket.SCM_RIGHTS):
            for fd, in struct.iter_unpack("=i", values):
                os.close(fd)
    if (flags & (socket.MSG_CTRUNC | socket.MSG_TRUNC) or len(anc) != 1
            or not credential or credential[:2] != (pid, os.geteuid())):
        raise ValueError("credentials")
    sid, inode, wl_id, w, h, first_buffer = struct.unpack("=QQIIII", packet)
    if (sid >> 32 != pid or not sid & 0xffffffff or not wl_id or not first_buffer or inode != display_inode
            or not 0 < w <= 4096 or not 0 < h <= 4096):
        raise ValueError("offer")
    return sid, wl_id, (w, h), first_buffer


class Overlay:
    """Pause on configuration changes. An invalid role or channel is permanent."""

    def __init__(self, layers, control, display_inode, *, verify_output=None):
        self.layers = layers
        self.control = control
        self.display_inode = display_inode
        self.verify_output = verify_output
        self.output_pixels = None
        self.offer = None
        self.last_id = 0
        self.generation = 1  # initial empty scene
        self.last_grant_commit = None
        self.closed = False
        self.direct = self.renew = 0
        self.fallback = None
        self.reason = None

    def scene(self, window, sid):
        self.generation += 1
        if self.layers is not None:
            publish(self.layers, self.generation, sid, self.output_pixels or window.extent)

    def connect(self, listener, window):
        peer = listener.accept()[0]
        try:
            check_peer(peer)
            peer.settimeout(0.25)
            publish(peer, 1, 0, window.extent)
        except (OSError, ValueError):
            peer.close()
            return
        self.generation = 1
        self.layers = peer

    def disconnect(self, window):
        self.layers.close()
        self.layers = None
        if self.direct:
            window.fresh_buffer = False
            self.pause(window, "metadata_eof")

    def pause(self, window, reason):
        self.scene(window, 0)
        # One control queue is shared during oldSwapchain hand-off. Never
        # send a stop intended for the old driver to a replacement chain.
        if reason != "new_swapchain":
            self.control.sendall(struct.pack("=QQ", self.offer[0], 0))
        self.offer = None
        self.direct = self.renew = 0
        self.reason = reason
        self.fallback = window.frames
        if self.verify_output is None:
            print("GFX_REVOKED", flush=True)

    def revoke(self, window, reason="exit"):
        if self.closed:
            return
        self.closed = True
        self.reason = reason
        self.fallback = window.frames
        self.direct = 0
        self.control.close()
        with contextlib.suppress(OSError):
            self.scene(window, 0)
        if self.layers is not None:
            self.layers.close()  # per-buffer alpha is zero even on a dropped stream
        if self.verify_output is None:
            print("GFX_REVOKED", flush=True)

    def update(self, window, pid, ready, now, listener=None):
        if self.closed:
            return
        try:
            if listener is not None and self.layers in ready:
                self.disconnect(window)
            if self.layers in ready or window.revoked:
                self.revoke(window, "metadata_eof" if self.layers in ready else "unsupported_role")
                return
            if listener in ready and self.layers is None:
                self.connect(listener, window)
            if self.control in ready:
                offer = receive_offer(self.control, pid, self.display_inode)
                if offer[0] <= self.last_id:
                    raise ValueError("stale_offer")
                if self.direct:
                    self.pause(window, "new_swapchain")
                self.offer = offer
                self.last_id = offer[0]
            if (self.layers is None or not self.offer or not window.visible(self.offer[2])
                    or not window.fresh_buffer or self.offer[1] != window.surface
                    or self.offer[3] not in window.committed):
                if self.direct:
                    self.pause(window, "deactivated" if window.unfocused else "geometry_changed")
                return
            if not self.direct and self.verify_output is not None:
                # Only the interactive command can follow a resized output. The
                # instrumentation path remains pinned to Android's initial viewport.
                destination = self.verify_output(self.offer[0], self.offer[2], now)
                if not destination:
                    return
                # A 1x client buffer on a 2x desktop remains in logical units.
                # The Android scene is positioned in full output pixels.
                self.output_pixels = destination
                window.extent = self.offer[2]
            if window.extent != self.offer[2]:
                return
            # An idle app cannot drain the lease queue. Direct presents also
            # issue wl_surface.commit, even when there is no new SHM buffer.
            if not self.direct or (now >= self.renew and window.commits != self.last_grant_commit):
                if not self.direct:
                    self.scene(window, self.offer[0])
                    self.fallback = self.reason = None
                    self.direct = now
                    if self.verify_output is None:
                        print("GFX_ACTIVE", *window.current, window.frames, flush=True)
                self.control.sendall(struct.pack("=QQ", self.offer[0], time.monotonic_ns()))
                self.last_grant_commit = window.commits
                self.renew = now + 0.15
        except (OSError, ValueError, struct.error):
            # A failed side channel cannot interrupt ordinary SHM presentation.
            self.revoke(window, "control_failed")


class ExerciseCheckpoint:
    """Do not let process teardown masquerade as a successful live fallback."""

    def __init__(self, directory, filename):
        if not re.fullmatch(r"w04-window-[0-9a-f]{32}\.ack", filename):
            raise ValueError("ack_name")
        self.path = os.path.join(directory, filename)
        self.ready = self.acked = None

    def observe(self, frames, now):
        if self.ready is None:
            if frames >= 3:
                if os.path.lexists(self.path):
                    raise ValueError("early_ack")
                self.ready = now
                print("GFX_SHM_LIVE", frames, flush=True)
            return False
        if now - self.ready >= 15:
            raise ValueError("ack_timeout")
        if self.acked is not None:
            return frames > self.acked
        try:
            info = os.stat(self.path, follow_symlinks=False)
        except FileNotFoundError:
            return False
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.geteuid()
                or info.st_mode & 0o077 or info.st_size or info.st_nlink != 1):
            raise ValueError("bad_ack")
        self.acked = frames
        return False


def wayland_env(environ):
    env = dict(environ, XDG_SESSION_TYPE="wayland", GDK_BACKEND="wayland",
               QT_QPA_PLATFORM="wayland", SDL_VIDEODRIVER="wayland")
    for key in ("DISPLAY", "XAUTHORITY", "WAYLAND_SOCKET", "ORCHESTELLA_QA_WINDOW_FD"):
        env.pop(key, None)
    return env


def check_peer(peer):
    cred = peer.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12)
    if struct.unpack("=iII", cred)[1] != os.geteuid():
        raise ValueError("peer")


def private_directory():
    runtime = os.environ.get("XDG_RUNTIME_DIR", "")
    if not os.path.isabs(runtime):
        raise ValueError("directory")
    directory = os.path.join(runtime, "orchestella")
    for path in (runtime, directory):
        info = os.stat(path, follow_symlinks=False)
        if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.geteuid() or info.st_mode & 0o077:
            raise ValueError("directory")
    return directory


def listen(stack, path):
    listener = stack.enter_context(socket.socket(socket.AF_UNIX))
    listener.bind(path)
    identity = os.lstat(path)

    def cleanup():
        with contextlib.suppress(FileNotFoundError):
            if os.path.samestat(identity, os.lstat(path)):
                os.unlink(path)

    stack.callback(cleanup)
    os.chmod(path, 0o600)
    listener.listen(1)
    return listener


def run(args, *, user_control=None):
    os.umask(0o077)
    base_env = wayland_env(os.environ)
    directory = private_directory()
    runtime = os.environ["XDG_RUNTIME_DIR"]
    window = Window(args.width, args.height)
    checkpoint = ExerciseCheckpoint(directory, args.exercise) if args.exercise else None
    with contextlib.ExitStack() as stack:
        own = stack.enter_context
        path = os.path.join(directory, "orchestella-layers.sock")
        listener = listen(stack, path)
        layers = None
        if user_control is None:
            listener.settimeout(16 if args.exercise else 2)
            print("GFX_READY", flush=True)
            try:
                layers = own(listener.accept()[0])
                listener.close()
                check_peer(layers)
                layers.settimeout(1)
                publish(layers, 1, 0, window.extent)
            except (OSError, ValueError):
                if args.exercise:
                    raise
                stack.close()
                return subprocess.call(args.command, env=dict(base_env, ORCHESTELLA_VK_HOST_COMPOSITE="0"))
        else:
            # Never hold an interactive app at accept(). It can map through
            # SHM immediately, including before Android joins the scene.
            listener.setblocking(False)
        upstream = own(socket.socket(socket.AF_UNIX))
        upstream.settimeout(1)
        upstream.connect(os.path.join(runtime, os.getenv("WAYLAND_DISPLAY", "wayland-0")))
        client, app = map(own, socket.socketpair())
        display_inode = os.fstat(app.fileno()).st_ino
        client.settimeout(1)
        control, driver = map(own, socket.socketpair(type=socket.SOCK_SEQPACKET))
        control.setsockopt(socket.SOL_SOCKET, socket.SO_PASSCRED, 1)
        control.settimeout(0.25)
        env = dict(base_env, WAYLAND_SOCKET=str(app.fileno()),
                   ORCHESTELLA_QA_WINDOW_FD=str(driver.fileno()), ORCHESTELLA_VK_HOST_COMPOSITE="1")
        child = subprocess.Popen(args.command, env=env, pass_fds=(app.fileno(), driver.fileno()),
                                 stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                 stderr=subprocess.DEVNULL)
        stack.callback(stop, child)
        app.close()
        driver.close()
        requests, events = Pipe(window.request, window.revoke), Pipe(window.event, window.revoke)
        stack.callback(requests.close)
        stack.callback(events.close)
        overlay = Overlay(layers, control, display_inode,
                          verify_output=user_control.verify_output if user_control is not None else None)
        stack.callback(overlay.revoke, window)
        covered = 0
        recovering = resumed = None
        reported_map = False
        stop_deadline = None
        retire_after = 0
        while child.poll() is None:
            watches = [client, upstream]
            if user_control is not None and stop_deadline is None:
                watches.append(user_control)
            if not overlay.closed:
                watches.extend((control, overlay.layers if overlay.layers is not None else listener))
            ready = select.select(watches, [], [], 0.1)[0]
            if user_control in ready and user_control.requested():
                if not overlay.direct:
                    return 0
                # The ICD observes EOF on its next present, destroys the
                # host surface and resumes SHM. Keep Wayland dispatch alive
                # through that transition before terminating our own child.
                # A paused application must still be stoppable.
                retire_after = window.frames + 2
                stop_deadline = time.monotonic() + 1.5
                overlay.revoke(window, "stop")
                listener.close()
            if upstream in ready and not events.relay(upstream, client):
                break
            if client in ready:
                try:
                    if not requests.relay(client, upstream):
                        break
                except ConnectionResetError:
                    break  # the application may have closed with unread events
            now = time.monotonic()
            if stop_deadline is not None:
                if window.frames >= retire_after or now >= stop_deadline:
                    return 0
                continue
            if user_control is None and not reported_map and window.visible():
                print("GFX_MAPPED", *window.extent, flush=True)
                reported_map = True
            overlay.update(window, child.pid, ready, now, listener if user_control is not None else None)
            if user_control is not None and overlay.closed:
                listener.close()
            if recovering is not None:
                if overlay.closed or (resumed is not None and not overlay.direct):
                    raise ValueError("recovery_lost")
                if now - recovering >= 32:
                    raise ValueError("recovery_timeout")
                if overlay.direct:
                    if resumed is None:
                        resumed = window.frames
                        print("GFX_RESUMED", resumed, flush=True)
                    elif not os.path.lexists(checkpoint.path):
                        # Android removed its ack after observing new AHB frames.
                        # Unwind the stack before announcing successful exit.
                        stack.close()
                        print("GFX_WINDOW_OK", frames, flush=True)
                        return 0
                continue
            if checkpoint and overlay.fallback is not None and not covered:
                raise ValueError("early_" + overlay.reason)
            if args.exercise and overlay.direct and not covered and now >= overlay.direct + 3:
                terminal = subprocess.Popen(["foot", "--app-id=w04-wayland-cover",
                                             "--window-size-pixels=320x180", "sleep", "28"],
                                            env=base_env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                stack.callback(stop, terminal)
                covered = now
            if checkpoint and covered and overlay.fallback is not None:
                if terminal.poll() is not None:
                    raise ValueError("terminal_exit")
                if child.poll() is not None:
                    raise ValueError("client_exit")
                if not window.unfocused or overlay.reason != "deactivated":
                    raise ValueError("focus_" + overlay.reason)
                frames = window.frames - overlay.fallback
                if checkpoint.observe(frames, now):
                    if args.recover:
                        recovering = now
                        stop(terminal)
                        print("GFX_UNCOVERED", frames, flush=True)
                        continue
                    stack.close()
                    print("GFX_WINDOW_OK", frames, flush=True)
                    return 0
        if args.exercise:
            print("GFX_FAIL_client_exit", flush=True)
            return 1
        if user_control is not None:
            if stop_deadline is not None:
                return 0
            # Some applications probe a display and then reopen WAYLAND_DISPLAY.
            # Never signal a live app just because it released the inherited fd.
            overlay.revoke(window)
            listener.close()
            upstream.close()
            client.close()
            return user_control.wait(child)
        return child.wait(timeout=2)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--exercise", metavar="ACK_NAME", help="W04 instrumentation checkpoint")
    parser.add_argument("--recover", action="store_true", help="also wait for a live AHB recovery ack")
    parser.add_argument("width", type=int)
    parser.add_argument("height", type=int)
    parser.add_argument("command", nargs=argparse.REMAINDER)
    options = parser.parse_args()
    if options.recover and not options.exercise:
        parser.error("--recover requires --exercise")
    if not options.command or not all(0 < v <= 4096 for v in (options.width, options.height)):
        parser.error("expected output dimensions and a Wayland command")
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(124))
    try:
        sys.exit(run(options))
    except (OSError, ValueError, struct.error, subprocess.SubprocessError) as error:
        # Only allow fixed failure labels. Never serialize paths or protocol data.
        label = str(error) if isinstance(error, ValueError) else ""
        if not re.fullmatch(r"directory|peer|descriptors|packet|ack_name|early_ack|ack_timeout|bad_ack|"
                            r"recovery_lost|recovery_timeout|"
                            r"terminal_exit|client_exit|(?:early|focus)_(?:metadata_eof|unsupported_role|"
                            r"new_swapchain|deactivated|geometry_changed|control_failed)", label):
            label = type(error).__name__
        print("GFX_FAIL_" + label, flush=True)
        sys.exit(1)
