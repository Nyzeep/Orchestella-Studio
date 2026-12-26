"""Run the native wl_shm client without Android or a desktop session on Linux."""

from array import array
from concurrent.futures import ThreadPoolExecutor
import ctypes as c
import os
from pathlib import Path
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest


SOURCE = Path(__file__).resolve().parents[2] / "app/src/debug/cpp/wayland/wlshm.cpp"
WLCLIENT_SOURCE = Path(__file__).resolve().parents[2] / "app/src/debug/cpp/wayland/wlclient.c"
WIDTH, HEIGHT = 480, 300


@unittest.skipUnless(sys.platform == "linux" and shutil.which("g++"), "needs a Linux C++17 compiler")
class WaylandTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        directory = tempfile.TemporaryDirectory()
        cls.addClassCleanup(directory.cleanup)
        library = Path(directory.name) / "sample.so"
        subprocess.run(["g++", "-std=c++17", "-pthread", "-O2", "-fPIC", "-shared",
                        "-Wall", "-Wextra", "-Werror", SOURCE, "-o", library], check=True)
        cls.native = c.CDLL(str(library))
        cls.native.render_sample.argtypes = [c.c_int, c.c_int, c.POINTER(c.c_uint32)]
        cls.native.render_sample.restype = c.c_bool
        cls.native.run_sample_client.argtypes = [c.c_int]
        cls.native.run_sample_client.restype = c.c_bool
        cls.native.validate_loader_path.argtypes = [c.c_char_p]
        cls.native.validate_loader_path.restype = c.c_bool
        cls.native.host_alloc_generation.argtypes = []
        cls.native.host_alloc_generation.restype = c.c_uint64
        cls.native.host_active_generation.argtypes = []
        cls.native.host_active_generation.restype = c.c_uint64
        cls.native.host_start_exec.argtypes = [c.c_char_p, c.POINTER(c.c_char_p), c.POINTER(c.c_int)]
        cls.native.host_start_exec.restype = c.c_uint64
        cls.native.host_start_exec_gen.argtypes = [c.c_char_p, c.POINTER(c.c_char_p), c.c_uint64, c.POINTER(c.c_int)]
        cls.native.host_start_exec_gen.restype = c.c_uint64
        cls.native.host_start_exec_gen_gate.argtypes = [
            c.c_char_p, c.POINTER(c.c_char_p), c.c_uint64, c.c_int, c.c_int, c.POINTER(c.c_int),
        ]
        cls.native.host_start_exec_gen_gate.restype = c.c_uint64
        cls.native.host_invalidate_generation.argtypes = [c.c_uint64, c.POINTER(c.c_int), c.POINTER(c.c_int)]
        cls.native.host_invalidate_generation.restype = c.c_int
        cls.native.host_step.argtypes = [c.c_uint64, c.POINTER(c.c_uint32), c.c_int]
        cls.native.host_step.restype = c.c_int
        cls.native.host_pointer.argtypes = [c.c_uint64, c.c_int, c.c_int, c.c_int, c.c_int, c.c_int]
        cls.native.host_pointer.restype = c.c_bool
        cls.native.host_key.argtypes = [c.c_uint64, c.c_int, c.c_int]
        cls.native.host_key.restype = c.c_bool
        cls.native.host_close.argtypes = [c.c_uint64, c.POINTER(c.c_int), c.POINTER(c.c_int)]
        cls.native.host_close.restype = c.c_int
        cls.native.host_has_active_session.argtypes = []
        cls.native.host_has_active_session.restype = c.c_bool
        if shutil.which("gcc"):
            wlclient_bin = Path(directory.name) / "wlclient"
            subprocess.run(["gcc", "-std=c11", "-O2", "-Wall", "-Wextra", "-Werror",
                            WLCLIENT_SOURCE, "-o", wlclient_bin], check=True)
            cls.wlclient_bin = wlclient_bin
            # Build small fault-injection clients for non-zero exit, SIGTERM-ignore
            # forced-kill timeout, and post-first-frame protocol error tests.
            helper_src = Path(directory.name) / "fault_helper.c"
            helper_src.write_text(r"""
#define _GNU_SOURCE
#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <unistd.h>

static int send_w(int fd, uint32_t obj, uint32_t op, const uint32_t *args, uint32_t n, int pass_fd) {
    uint32_t msg[64] = {0};
    msg[0] = obj;
    uint32_t bytes = 8u + n * 4u;
    msg[1] = (op & 0xffffu) | (bytes << 16);
    if (n && args) memcpy(&msg[2], args, n * 4u);
    struct iovec iov = {msg, bytes};
    char cbuf[CMSG_SPACE(sizeof(int))];
    memset(cbuf, 0, sizeof cbuf);
    struct msghdr mh;
    memset(&mh, 0, sizeof mh);
    mh.msg_iov = &iov;
    mh.msg_iovlen = 1;
    if (pass_fd >= 0) {
        mh.msg_control = cbuf;
        mh.msg_controllen = sizeof cbuf;
        struct cmsghdr *c = CMSG_FIRSTHDR(&mh);
        c->cmsg_level = SOL_SOCKET;
        c->cmsg_type = SCM_RIGHTS;
        c->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(c), &pass_fd, sizeof(int));
    }
    return sendmsg(fd, &mh, MSG_NOSIGNAL) == (ssize_t)bytes;
}

static int recv_one(int fd, uint32_t *hdr) {
    uint32_t body[64];
    ssize_t n = recv(fd, hdr, 8, MSG_WAITALL);
    if (n != 8) return 0;
    uint32_t bytes = hdr[1] >> 16;
    if (bytes > 8 && recv(fd, body, bytes - 8, MSG_WAITALL) != (ssize_t)(bytes - 8)) return 0;
    return 1;
}

static int bind_g(int fd, uint32_t num, const char *name, uint32_t id) {
    uint32_t slen = (uint32_t)strlen(name) + 1u;
    uint32_t words = (slen + 3u) / 4u;
    uint32_t args[16] = {0};
    args[0] = num; args[1] = slen;
    memcpy(&args[2], name, slen);
    args[2 + words] = 1u; args[3 + words] = id;
    return send_w(fd, 2, 0, args, 4u + words, -1);
}

int main(int argc, char **argv) {
    const char *mode = argc > 1 ? argv[1] : "exit7";
    if (!strcmp(mode, "ignore_term")) signal(SIGTERM, SIG_IGN);
    int fd = 3;
    uint32_t a1[2], hdr[2];
    a1[0] = 2; send_w(fd, 1, 1, a1, 1, -1);
    a1[0] = 3; send_w(fd, 1, 0, a1, 1, -1);
    while (recv_one(fd, hdr)) if (hdr[0] == 3 && (hdr[1] & 0xffffu) == 0) break;
    bind_g(fd, 21, "wl_compositor", 4);
    bind_g(fd, 29, "wl_shm", 5);
    bind_g(fd, 46, "xdg_wm_base", 6);
    a1[0] = 7; send_w(fd, 4, 0, a1, 1, -1);
    a1[0] = 8; a1[1] = 7; send_w(fd, 6, 2, a1, 2, -1);
    a1[0] = 9; send_w(fd, 8, 1, a1, 1, -1);
    send_w(fd, 7, 6, NULL, 0, -1);
    while (recv_one(fd, hdr)) if (hdr[0] == 8 && (hdr[1] & 0xffffu) == 0) break;
    a1[0] = 1; send_w(fd, 8, 4, a1, 1, -1);
    uint32_t pool_bytes = 2u * 480u * 300u * 4u;
    int mfd = (int)syscall(__NR_memfd_create, "fault-wl", MFD_CLOEXEC | MFD_ALLOW_SEALING);
    if (mfd < 0 || ftruncate(mfd, pool_bytes) != 0) return 91;
    fcntl(mfd, F_ADD_SEALS, F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_SEAL);
    a1[0] = 10; a1[1] = pool_bytes;
    send_w(fd, 5, 0, a1, 2, mfd);
    uint32_t bargs[6] = {11, 0, 480, 300, 480 * 4, 0};
    send_w(fd, 10, 0, bargs, 6, -1);
    uint32_t att[3] = {11, 0, 0}, dmg[4] = {0, 0, 480, 300}, cb[1] = {17};
    send_w(fd, 7, 1, att, 3, -1);
    send_w(fd, 7, 2, dmg, 4, -1);
    send_w(fd, 7, 3, cb, 1, -1);
    send_w(fd, 7, 6, NULL, 0, -1);
    while (recv_one(fd, hdr)) if (hdr[0] == 17 && (hdr[1] & 0xffffu) == 0) break;

    if (!strcmp(mode, "exit7")) {
        close(mfd); close(fd);
        return 7;
    }
    if (!strcmp(mode, "proto_err")) {
        // Send an unexpected SCM_RIGHTS FD on a non-create_pool message -> host step returns -2.
        a1[0] = 18;
        send_w(fd, 1, 0, a1, 1, mfd);
        sleep(2);
        return 0;
    }
    if (!strcmp(mode, "ignore_term")) {
        for (;;) pause();
    }
    return 0;
}
""", encoding="utf-8")
            cls.fault_bin = Path(directory.name) / "fault_helper"
            subprocess.run(["gcc", "-std=c11", "-O2", "-Wall", "-Wextra", "-Werror",
                            helper_src, "-o", cls.fault_bin], check=True)
        else:
            cls.wlclient_bin = None
            cls.fault_bin = None

    def _start_wlclient(self):
        self.assertIsNotNone(self.wlclient_bin, "needs gcc to build wlclient")
        argv = (c.c_char_p * 2)(str(self.wlclient_bin).encode(), None)
        pid = c.c_int(-1)
        token = self.native.host_start_exec(str(self.wlclient_bin).encode(), argv, c.byref(pid))
        self.assertGreater(token, 0)
        self.assertGreater(pid.value, 0)
        return token, pid.value

    def _wait_frame(self, token, pixels, deadline_s=2.0):
        end = time.monotonic() + deadline_s
        while time.monotonic() < end:
            rc = self.native.host_step(token, pixels, 50)
            if rc == 1:
                return bytes(pixels)
            self.assertEqual(rc, 0, f"unexpected step rc={rc}")
        self.fail("timed out waiting for wlclient frame")

    def _assert_pid_gone(self, pid, timeout_s=0.5):
        end = time.monotonic() + timeout_s
        while time.monotonic() < end:
            if not Path(f"/proc/{pid}").exists():
                return
            stat_path = Path(f"/proc/{pid}/stat")
            if stat_path.exists() and " Z " in stat_path.read_text(encoding="utf-8", errors="ignore"):
                time.sleep(0.01)
                continue
            time.sleep(0.01)
        self.fail(f"child pid {pid} still present in /proc after reap")

    def test_host_session_15_cycles_reap_fd_stability_and_input_deltas(self):
        if self.wlclient_bin is None:
            self.skipTest("needs gcc")
        FLAG_HAD, FLAG_REAPED, FLAG_ZEROED, FLAG_DRAINED = 1, 2, 4, 8
        pixels = (c.c_uint32 * (WIDTH * HEIGHT))()
        # Warm up one cycle so lazy allocations settle before measuring FD baseline.
        tok, pid = self._start_wlclient()
        self._wait_frame(tok, pixels)
        self.native.host_close(tok, None, None)
        self._assert_pid_gone(pid)
        baseline_fds = len(os.listdir("/proc/self/fd"))
        for cycle in range(15):
            token, child_pid = self._start_wlclient()
            try:
                f1 = self._wait_frame(token, pixels)
                # Cross-frame pointer drag + press/release updates rendered frame.
                self.assertTrue(self.native.host_pointer(token, 1, 90 + cycle, 120, 0x110, 1))
                f2 = self._wait_frame(token, pixels)
                self.assertNotEqual(f1, f2, f"cycle {cycle}: pointer down did not redraw")
                self.assertTrue(self.native.host_pointer(token, 0, 180, 160, 0, 0))
                f3 = self._wait_frame(token, pixels)
                self.assertNotEqual(f2, f3, f"cycle {cycle}: drag move did not redraw")
                self.assertTrue(self.native.host_pointer(token, 1, 180, 160, 0x110, 0))
                self._wait_frame(token, pixels)
                # Keyboard Tab, Space, ArrowRight repeat, R.
                self.assertTrue(self.native.host_key(token, 15, 1))
                self.assertTrue(self.native.host_key(token, 15, 0))
                f_tab = self._wait_frame(token, pixels)
                self.assertTrue(self.native.host_key(token, 57, 1))
                self.assertTrue(self.native.host_key(token, 57, 0))
                f_spc = self._wait_frame(token, pixels)
                self.assertNotEqual(f_tab, f_spc)
                self.assertTrue(self.native.host_key(token, 106, 1))
                self.assertTrue(self.native.host_key(token, 106, 0))
                f_arr = self._wait_frame(token, pixels)
                self.assertNotEqual(f_spc, f_arr)
                self.assertTrue(self.native.host_key(token, 19, 1))
                self.assertTrue(self.native.host_key(token, 19, 0))
                f_rst = self._wait_frame(token, pixels)
                self.assertNotEqual(f_arr, f_rst)
            finally:
                exit_code = c.c_int(-99)
                frame_count = c.c_int(-1)
                flags = self.native.host_close(token, c.byref(exit_code), c.byref(frame_count))
            self.assertEqual(flags, FLAG_HAD | FLAG_REAPED | FLAG_ZEROED | FLAG_DRAINED)
            self.assertGreaterEqual(frame_count.value, 8)
            self.assertFalse(self.native.host_has_active_session())
            self._assert_pid_gone(child_pid)
        self.assertEqual(len(os.listdir("/proc/self/fd")), baseline_fds)

    def test_host_session_double_close_stale_token_and_fast_exit(self):
        if self.wlclient_bin is None:
            self.skipTest("needs gcc")
        FLAG_HAD, FLAG_REAPED, FLAG_ZEROED, FLAG_DRAINED = 1, 2, 4, 8
        # Fast exit immediately after start, before any frame arrives.
        t1, p1 = self._start_wlclient()
        flags = self.native.host_close(t1, None, None)
        self.assertEqual(flags, FLAG_HAD | FLAG_REAPED | FLAG_ZEROED | FLAG_DRAINED)
        self._assert_pid_gone(p1)
        # Double close is idempotent.
        flags2 = self.native.host_close(t1, None, None)
        self.assertEqual(flags2, FLAG_ZEROED)
        # Start a new session and verify stale token t1 cannot close t2.
        t2, p2 = self._start_wlclient()
        try:
            stale_flags = self.native.host_close(t1, None, None)
            self.assertEqual(stale_flags, 0)
            self.assertTrue(self.native.host_has_active_session())
            pixels = (c.c_uint32 * (WIDTH * HEIGHT))()
            self._wait_frame(t2, pixels)
            # Clean quit via Esc yields exit code 0 and full reap.
            self.assertTrue(self.native.host_key(t2, 1, 1))
            end = time.monotonic() + 2.0
            rc = 0
            while time.monotonic() < end:
                rc = self.native.host_step(t2, pixels, 50)
                if rc == -1:
                    break
            self.assertEqual(rc, -1)
        finally:
            exit_code = c.c_int(-99)
            frame_count = c.c_int(-1)
            flags = self.native.host_close(t2, c.byref(exit_code), c.byref(frame_count))
        self.assertEqual(flags & (FLAG_HAD | FLAG_REAPED | FLAG_ZEROED | FLAG_DRAINED),
                         FLAG_HAD | FLAG_REAPED | FLAG_ZEROED | FLAG_DRAINED)
        self.assertEqual(exit_code.value, 0)
        self.assertGreaterEqual(frame_count.value, 1)
        self._assert_pid_gone(p2)

    def test_reverse_order_generation_publish_never_evicts_newer_session(self):
        if self.wlclient_bin is None:
            self.skipTest("needs gcc")
        FLAG_HAD, FLAG_REAPED, FLAG_ZEROED, FLAG_DRAINED = 1, 2, 4, 8
        pixels = (c.c_uint32 * (WIDTH * HEIGHT))()
        # Warm up baseline FD count.
        wt, wp = self._start_wlclient()
        self._wait_frame(wt, pixels)
        self.native.host_close(wt, None, None)
        self._assert_pid_gone(wp)
        baseline_fds = len(os.listdir("/proc/self/fd"))

        gen_a = self.native.host_alloc_generation()
        gen_b = self.native.host_alloc_generation()
        self.assertGreater(gen_b, gen_a)

        ready_r, ready_w = os.pipe()
        gate_r, gate_w = os.pipe()
        pid_a = c.c_int(-1)
        argv = (c.c_char_p * 2)(str(self.wlclient_bin).encode(), None)
        try:
            with ThreadPoolExecutor(max_workers=1) as pool:
                fut_a = pool.submit(
                    self.native.host_start_exec_gen_gate,
                    str(self.wlclient_bin).encode(),
                    argv,
                    gen_a,
                    ready_w,
                    gate_r,
                    c.byref(pid_a),
                )
                # Wait until A has genuinely forked its child process and paused right before publishSession().
                self.assertEqual(os.read(ready_r, 1), b"\x01")
                self.assertGreater(pid_a.value, 0)

                # Now launch newer B and verify B renders frames and accepts input.
                pid_b = c.c_int(-1)
                tok_b = self.native.host_start_exec_gen(
                    str(self.wlclient_bin).encode(), argv, gen_b, c.byref(pid_b)
                )
                self.assertGreater(tok_b, 0)
                self.assertGreater(pid_b.value, 0)
                self.assertEqual(self.native.host_active_generation(), gen_b)
                f1 = self._wait_frame(tok_b, pixels)
                self.assertTrue(self.native.host_pointer(tok_b, 1, 140, 110, 0x110, 1))
                f2 = self._wait_frame(tok_b, pixels)
                self.assertNotEqual(f1, f2)

                # Release stale A into publishSession() AFTER B is already live.
                os.close(gate_w)
                gate_w = -1
                tok_a = fut_a.result(timeout=3.0)
                self.assertEqual(tok_a, 0, "stale generation A must be rejected by publishSession")
                self._assert_pid_gone(pid_a.value)

                # B must remain active, uninterrupted, and continue rendering on input.
                self.assertTrue(self.native.host_has_active_session())
                self.assertEqual(self.native.host_active_generation(), gen_b)
                self.assertTrue(self.native.host_key(tok_b, 15, 1))
                self.assertTrue(self.native.host_key(tok_b, 15, 0))
                f3 = self._wait_frame(tok_b, pixels)
                self.assertNotEqual(f2, f3)

                exit_code = c.c_int(-99)
                frame_count = c.c_int(-1)
                flags = self.native.host_close(tok_b, c.byref(exit_code), c.byref(frame_count))
                self.assertEqual(flags & (FLAG_HAD | FLAG_REAPED | FLAG_ZEROED | FLAG_DRAINED),
                                 FLAG_HAD | FLAG_REAPED | FLAG_ZEROED | FLAG_DRAINED)
                self.assertEqual(exit_code.value, 0)
                self.assertGreaterEqual(frame_count.value, 3)
                self.assertFalse(self.native.host_has_active_session())
                self.assertEqual(self.native.host_active_generation(), 0)
                self._assert_pid_gone(pid_b.value)
        finally:
            for fd in (ready_r, ready_w, gate_r, gate_w):
                if fd >= 0:
                    os.close(fd)
        self.assertEqual(len(os.listdir("/proc/self/fd")), baseline_fds)

    def test_invalidate_generation_rejects_in_flight_start_and_preserves_newer_generation(self):
        if self.wlclient_bin is None:
            self.skipTest("needs gcc")
        pixels = (c.c_uint32 * (WIDTH * HEIGHT))()
        baseline_fds = len(os.listdir("/proc/self/fd"))
        gen_a = self.native.host_alloc_generation()
        ready_r, ready_w = os.pipe()
        gate_r, gate_w = os.pipe()
        pid_a = c.c_int(-1)
        argv = (c.c_char_p * 2)(str(self.wlclient_bin).encode(), None)
        try:
            with ThreadPoolExecutor(max_workers=1) as pool:
                fut_a = pool.submit(
                    self.native.host_start_exec_gen_gate,
                    str(self.wlclient_bin).encode(),
                    argv,
                    gen_a,
                    ready_w,
                    gate_r,
                    c.byref(pid_a),
                )
                self.assertEqual(os.read(ready_r, 1), b"\x01")
                self.assertGreater(pid_a.value, 0)
                # User exits while A is still starting: invalidate gen_a before publishSession.
                inv_flags = self.native.host_invalidate_generation(gen_a, None, None)
                self.assertEqual(inv_flags, 4)  # session zeroed, no published session yet
                os.close(gate_w)
                gate_w = -1
                self.assertEqual(fut_a.result(timeout=3.0), 0)
                self._assert_pid_gone(pid_a.value)
                self.assertFalse(self.native.host_has_active_session())

            # Newer gen_b starts cleanly and stale invalidate(gen_a) must NOT close gen_b.
            gen_b = self.native.host_alloc_generation()
            pid_b = c.c_int(-1)
            tok_b = self.native.host_start_exec_gen(str(self.wlclient_bin).encode(), argv, gen_b, c.byref(pid_b))
            self.assertGreater(tok_b, 0)
            try:
                f1 = self._wait_frame(tok_b, pixels)
                stale_inv = self.native.host_invalidate_generation(gen_a, None, None)
                self.assertEqual(stale_inv, 0)
                self.assertTrue(self.native.host_has_active_session())
                self.assertEqual(self.native.host_active_generation(), gen_b)
                self.assertTrue(self.native.host_key(tok_b, 57, 1))
                self.assertTrue(self.native.host_key(tok_b, 57, 0))
                f2 = self._wait_frame(tok_b, pixels)
                self.assertNotEqual(f1, f2)
            finally:
                self.native.host_close(tok_b, None, None)
            self._assert_pid_gone(pid_b.value)
        finally:
            for fd in (ready_r, ready_w, gate_r, gate_w):
                if fd >= 0:
                    os.close(fd)
        self.assertEqual(len(os.listdir("/proc/self/fd")), baseline_fds)

    def test_cancelling_an_unpublished_retry_cannot_claim_an_older_clients_receipt(self):
        pixels = (c.c_uint32 * (WIDTH * HEIGHT))()
        token, pid = self._start_wlclient()
        try:
            first = self._wait_frame(token, pixels)
            owner = self.native.host_active_generation()
            retry = self.native.host_alloc_generation()
            self.assertEqual(self.native.host_invalidate_generation(retry, None, None), 0)
            self.assertEqual(self.native.host_active_generation(), owner)
            self.assertTrue(self.native.host_key(token, 57, 1))
            self.assertTrue(self.native.host_key(token, 57, 0))
            self.assertNotEqual(first, self._wait_frame(token, pixels))
        finally:
            code = c.c_int(-99)
            flags = self.native.host_close(token, c.byref(code), None)
        self.assertEqual(flags, 1 | 2 | 4 | 8)
        self.assertEqual(code.value, 0)
        self._assert_pid_gone(pid)

    def test_non_zero_exit_forced_kill_and_post_first_frame_protocol_error(self):
        if self.fault_bin is None:
            self.skipTest("needs gcc")
        FLAG_HAD, FLAG_REAPED, FLAG_ZEROED, FLAG_DRAINED = 1, 2, 4, 8
        FLAG_FORCED_KILL, FLAG_EXITED_BEFORE_REAP = 16, 32
        pixels = (c.c_uint32 * (WIDTH * HEIGHT))()

        # 1. Child renders first frame then exits non-zero (7) on its own.
        pid1 = c.c_int(-1)
        argv1 = (c.c_char_p * 3)(str(self.fault_bin).encode(), b"exit7", None)
        t1 = self.native.host_start_exec(str(self.fault_bin).encode(), argv1, c.byref(pid1))
        self.assertGreater(t1, 0)
        self._wait_frame(t1, pixels)
        end = time.monotonic() + 2.0
        rc = 0
        while time.monotonic() < end:
            rc = self.native.host_step(t1, pixels, 50)
            if rc == -1:
                break
        self.assertEqual(rc, -1)
        # Observe exit without consuming the host's wait status.
        self.assertEqual(os.waitid(os.P_PID, pid1.value, os.WEXITED | os.WNOWAIT).si_status, 7)
        code1, frames1 = c.c_int(-99), c.c_int(-1)
        f1 = self.native.host_close(t1, c.byref(code1), c.byref(frames1))
        self.assertEqual(f1 & (FLAG_HAD | FLAG_REAPED | FLAG_ZEROED | FLAG_DRAINED),
                         FLAG_HAD | FLAG_REAPED | FLAG_ZEROED | FLAG_DRAINED)
        self.assertTrue(f1 & FLAG_EXITED_BEFORE_REAP)
        self.assertFalse(f1 & FLAG_FORCED_KILL)
        self.assertEqual(code1.value, 7)
        self.assertEqual(frames1.value, 1)
        self._assert_pid_gone(pid1.value)

        # 2. Child ignores SIGTERM after first frame -> reap escalates to SIGKILL with FLAG_FORCED_KILL.
        pid2 = c.c_int(-1)
        argv2 = (c.c_char_p * 3)(str(self.fault_bin).encode(), b"ignore_term", None)
        t2 = self.native.host_start_exec(str(self.fault_bin).encode(), argv2, c.byref(pid2))
        self.assertGreater(t2, 0)
        self._wait_frame(t2, pixels)
        code2, frames2 = c.c_int(-99), c.c_int(-1)
        f2 = self.native.host_close(t2, c.byref(code2), c.byref(frames2))
        self.assertEqual(f2 & (FLAG_HAD | FLAG_REAPED | FLAG_ZEROED | FLAG_DRAINED | FLAG_FORCED_KILL),
                         FLAG_HAD | FLAG_REAPED | FLAG_ZEROED | FLAG_DRAINED | FLAG_FORCED_KILL)
        self.assertEqual(code2.value, 137)
        self.assertEqual(frames2.value, 1)
        self._assert_pid_gone(pid2.value)

        # 3. Child renders first frame then violates wire protocol (unexpected FD) -> step returns -2.
        pid3 = c.c_int(-1)
        argv3 = (c.c_char_p * 3)(str(self.fault_bin).encode(), b"proto_err", None)
        t3 = self.native.host_start_exec(str(self.fault_bin).encode(), argv3, c.byref(pid3))
        self.assertGreater(t3, 0)
        self._wait_frame(t3, pixels)
        end = time.monotonic() + 2.0
        rc3 = 0
        while time.monotonic() < end:
            rc3 = self.native.host_step(t3, pixels, 50)
            if rc3 < 0:
                break
        self.assertEqual(rc3, -2)
        code3, frames3 = c.c_int(-99), c.c_int(-1)
        f3 = self.native.host_close(t3, c.byref(code3), c.byref(frames3))
        self.assertEqual(f3 & (FLAG_HAD | FLAG_REAPED | FLAG_ZEROED | FLAG_DRAINED),
                         FLAG_HAD | FLAG_REAPED | FLAG_ZEROED | FLAG_DRAINED)
        self.assertEqual(frames3.value, 1)
        self._assert_pid_gone(pid3.value)
        self.assertTrue(f3 & 64, "protocol error must survive a concurrent Back or mode switch")

    def test_host_input_and_close_do_not_block_on_step_poll(self):
        if self.wlclient_bin is None:
            self.skipTest("needs gcc")
        FLAG_HAD, FLAG_REAPED, FLAG_ZEROED, FLAG_DRAINED = 1, 2, 4, 8
        token, pid = self._start_wlclient()
        pixels = (c.c_uint32 * (WIDTH * HEIGHT))()
        self._wait_frame(token, pixels)
        with ThreadPoolExecutor(max_workers=1) as pool:
            # Wait until the worker thread starts calling host_step(1500), then
            # prove pointer/key complete immediately without waiting on stepLock.
            entered = threading.Event()

            def call_step(timeout_ms):
                entered.set()
                return self.native.host_step(token, pixels, timeout_ms)

            fut = pool.submit(call_step, 1500)
            self.assertTrue(entered.wait(1.0))
            time.sleep(0.05)
            t0 = time.monotonic()
            self.assertTrue(self.native.host_pointer(token, 1, 120, 110, 0x110, 1))
            self.assertTrue(self.native.host_key(token, 15, 1))
            input_ms = (time.monotonic() - t0) * 1000
            self.assertLess(input_ms, 100.0, f"input blocked on step poll: {input_ms:.1f}ms")
            # host_step() may return 0 after consuming a partial message burst
            # before Commit arrives; poll explicitly with a bounded deadline.
            rc = fut.result(timeout=2.0)
            self.assertIn(rc, (0, 1))
            if rc == 0:
                self._wait_frame(token, pixels, deadline_s=2.0)
            # Wait for any follow-up frame triggered by the queued key event to
            # finish so wlclient is idle before testing close() wakeup.
            idle_polls = 0
            drain_end = time.monotonic() + 1.0
            while idle_polls < 2 and time.monotonic() < drain_end:
                rc = self.native.host_step(token, pixels, 60)
                if rc == 0:
                    idle_polls += 1
                else:
                    self.assertEqual(rc, 1)
                    idle_polls = 0
            # Now prove close() wakes an idle step(1500) promptly via self-pipe.
            entered.clear()
            fut2 = pool.submit(call_step, 1500)
            self.assertTrue(entered.wait(1.0))
            time.sleep(0.05)
            t1 = time.monotonic()
            flags = self.native.host_close(token, None, None)
            close_ms = (time.monotonic() - t1) * 1000
            self.assertEqual(flags, FLAG_HAD | FLAG_REAPED | FLAG_ZEROED | FLAG_DRAINED)
            self.assertEqual(fut2.result(timeout=0.5), -1)
            self.assertLess(close_ms, 300.0, f"close waited on step poll: {close_ms:.1f}ms")
        self._assert_pid_gone(pid)

    def test_loader_path_rejects_writable_symlink_and_wrong_name(self):
        with tempfile.TemporaryDirectory() as work:
            d = Path(work)
            loader = d / "liborchestella_musl.so"
            loader.write_bytes(b"\x7fELF")
            os.chmod(loader, 0o755)
            # Self-owned writable file must be rejected.
            self.assertFalse(self.native.validate_loader_path(str(loader).encode()))
            # Group/world writable bits must always be rejected.
            for mode in (0o575, 0o557, 0o777):
                os.chmod(loader, mode)
                self.assertFalse(self.native.validate_loader_path(str(loader).encode()), oct(mode))
            # Read+exec-only regular file succeeds (unless running as root).
            os.chmod(loader, 0o555)
            if os.geteuid() != 0:
                self.assertTrue(self.native.validate_loader_path(str(loader).encode()))
            # Symlink and wrong leaf name fail closed.
            link = d / "link_dir"
            link.mkdir()
            sym = link / "liborchestella_musl.so"
            sym.symlink_to(loader)
            self.assertFalse(self.native.validate_loader_path(str(sym).encode()))
            other = d / "libevil.so"
            other.write_bytes(b"\x7fELF")
            os.chmod(other, 0o555)
            self.assertFalse(self.native.validate_loader_path(str(other).encode()))

    def test_pointer_drives_the_second_commit_across_independent_sessions(self):
        pixels = (c.c_uint32 * (WIDTH * HEIGHT))()
        before = len(os.listdir("/proc/self/fd"))
        for x, y in [(322, 82), (0, 0), (479, 299), (90, 175)] * 2:
            self.assertTrue(self.native.render_sample(x, y, pixels))
            self.assertEqual(pixels[y * WIDTH + x], 0xfffff6d5)
            self.assertNotEqual(pixels[y * WIDTH + (x + 120) % WIDTH], 0xfffff6d5)
            self.assertTrue(all(p >> 24 == 255 for p in pixels))
        self.assertEqual(len(os.listdir("/proc/self/fd")), before)

    def test_out_of_bounds_input_and_missing_destination_fail_closed(self):
        pixels = (c.c_uint32 * (WIDTH * HEIGHT))()
        for x, y in [(-1, 0), (0, -1), (WIDTH, 0), (0, HEIGHT), (2**31 - 1, 0)]:
            self.assertFalse(self.native.render_sample(x, y, pixels))
        self.assertFalse(self.native.render_sample(1, 1, None))
        self.assertFalse(any(pixels))

    def test_client_rejects_broken_framing_and_closes_unexpected_descriptors(self):
        before = len(os.listdir("/proc/self/fd"))
        for size, fds in [(4, 0), (9, 0), (260, 0), (8, 1), (8, 3)]:
            local, remote = socket.socketpair()
            with local, remote:
                rights = [(socket.SOL_SOCKET, socket.SCM_RIGHTS, array("i", [remote.fileno()] * fds))]
                remote.sendmsg([struct.pack("=II", 2, size << 16)], rights if fds else [])
                remote.shutdown(socket.SHUT_WR)
                self.assertFalse(self.native.run_sample_client(local.fileno()))
        self.assertEqual(len(os.listdir("/proc/self/fd")), before)

    def test_same_client_against_independent_wlroots_pixman_compositor(self):
        """Ubuntu 24.04, libwlroots12t64. No desktop, device or display socket."""
        try:
            wl = c.CDLL("libwayland-server.so.0")
            wlr = c.CDLL("libwlroots.so.12")  # wlroots 0.17 ABI
            pixman = c.CDLL("libpixman-1.so.0")
        except OSError:
            self.skipTest("optional reference compositor needs wlroots 0.17 with Pixman")

        ptr, num = c.c_void_p, c.c_int

        def bind(function, result, *args):
            function.restype = result
            function.argtypes = args
            return function

        renderer = bind(wlr.wlr_pixman_renderer_create, ptr)()
        self.assertTrue(renderer)
        self.addCleanup(bind(wlr.wlr_renderer_destroy, None, ptr), renderer)
        display = bind(wl.wl_display_create, ptr)()
        self.assertTrue(display)
        self.addCleanup(bind(wl.wl_display_destroy, None, ptr), display)
        self.addCleanup(bind(wl.wl_display_destroy_clients, None, ptr), display)
        self.assertTrue(bind(wlr.wlr_renderer_init_wl_display, c.c_bool, ptr, ptr)(renderer, display))
        self.assertTrue(bind(wlr.wlr_compositor_create, ptr, ptr, num, ptr)(display, 4, renderer))
        self.assertTrue(bind(wlr.wlr_xdg_shell_create, ptr, ptr, num)(display, 1))
        seat = bind(wlr.wlr_seat_create, ptr, ptr, c.c_char_p)(display, b"test")
        self.assertTrue(seat)
        bind(wlr.wlr_seat_set_capabilities, None, ptr, num)(seat, 1)
        enter = bind(wlr.wlr_seat_pointer_notify_enter, None, ptr, ptr, c.c_double, c.c_double)
        motion = bind(wlr.wlr_seat_pointer_notify_motion, None, ptr, num, c.c_double, c.c_double)
        button = bind(wlr.wlr_seat_pointer_notify_button, num, ptr, num, num, num)
        loop = bind(wl.wl_display_get_event_loop, ptr, ptr)(display)
        clients = bind(wl.wl_display_get_client_list, ptr, ptr)(display)
        get_object = bind(wl.wl_client_get_object, ptr, ptr, num)
        get_class = bind(wl.wl_resource_get_class, c.c_char_p, ptr)
        frame_done = bind(wlr.wlr_surface_send_frame_done, None, ptr, ptr)
        frames = []
        last_texture = None
        local, remote = socket.socketpair()
        with local, remote, ThreadPoolExecutor(max_workers=1) as worker:
            client = bind(wl.wl_client_create, ptr, ptr, num)(display, remote.fileno())
            self.assertTrue(client)
            remote.detach()  # wl_client owns this endpoint now
            future = worker.submit(self.native.run_sample_client, local.fileno())
            try:
                deadline = time.monotonic() + 5
                while not future.done() and time.monotonic() < deadline:
                    self.assertGreaterEqual(bind(wl.wl_event_loop_dispatch, num, ptr, num)(loop, 20), 0)
                    self.assertFalse(bind(wl.wl_list_empty, num, ptr)(clients))
                    resources = {get_class(obj): obj for i in range(1, 64)
                                 if (obj := get_object(client, i))}
                    if b"wl_surface" in resources and b"wl_callback" in resources:
                        self.assertIn(b"xdg_toplevel", resources)
                        surface = bind(wlr.wlr_surface_from_resource, ptr, ptr)(resources[b"wl_surface"])
                        texture = bind(wlr.wlr_surface_get_texture, ptr, ptr)(surface)
                        # frame and commit can arrive in separate dispatches.
                        if texture and texture != last_texture:
                            last_texture = texture
                            image = bind(wlr.wlr_pixman_texture_get_image, ptr, ptr)(texture)
                            self.assertTrue(image)
                            self.assertEqual(bind(pixman.pixman_image_get_width, num, ptr)(image), WIDTH)
                            self.assertEqual(bind(pixman.pixman_image_get_height, num, ptr)(image), HEIGHT)
                            stride = bind(pixman.pixman_image_get_stride, num, ptr)(image)
                            data = bind(pixman.pixman_image_get_data, ptr, ptr)(image)
                            frames.append(c.c_uint32.from_address(data + stride * 61 + 4 * 117).value)
                            if len(frames) == 1:
                                self.assertIn(b"wl_pointer", resources)
                                enter(seat, surface, 322, 82)
                                self.assertTrue(button(seat, 1001, 0x110, 1))
                                motion(seat, 1002, 207.25, 190.5)
                                motion(seat, 1003, 117.75, 61.25)
                                self.assertTrue(button(seat, 1004, 0x110, 0))
                            frame_done(surface, (c.c_long * 2)(1, len(frames) * 10000000))
                    bind(wl.wl_display_flush_clients, None, ptr)(display)
                self.assertTrue(future.result(timeout=0.2))
            finally:
                local.shutdown(socket.SHUT_RDWR)
        self.assertEqual(len(frames), 2)
        self.assertNotEqual(frames[0], frames[1])
        self.assertEqual(frames[1], 0xfffff6d5)

    def test_real_wlclient_process_against_independent_wlroots_pixman_compositor(self):
        """Compile wlclient.c and run it as a separate process against wlroots 0.17 Pixman."""
        if not shutil.which("gcc"):
            self.skipTest("needs a Linux C compiler")
        try:
            wl = c.CDLL("libwayland-server.so.0")
            wlr = c.CDLL("libwlroots.so.12")
            pixman = c.CDLL("libpixman-1.so.0")
        except OSError:
            self.skipTest("optional reference compositor needs wlroots 0.17 with Pixman")

        with tempfile.TemporaryDirectory() as work:
            exe = Path(work) / "wlclient"
            subprocess.run(["gcc", "-std=c11", "-O2", "-Wall", "-Wextra", "-Werror",
                            WLCLIENT_SOURCE, "-o", exe], check=True)
            ptr, num = c.c_void_p, c.c_int

            def bind(function, result, *args):
                function.restype = result
                function.argtypes = args
                return function

            renderer = bind(wlr.wlr_pixman_renderer_create, ptr)()
            self.assertTrue(renderer)
            self.addCleanup(bind(wlr.wlr_renderer_destroy, None, ptr), renderer)
            display = bind(wl.wl_display_create, ptr)()
            self.assertTrue(display)
            self.addCleanup(bind(wl.wl_display_destroy, None, ptr), display)
            self.addCleanup(bind(wl.wl_display_destroy_clients, None, ptr), display)
            self.assertTrue(bind(wlr.wlr_renderer_init_wl_display, c.c_bool, ptr, ptr)(renderer, display))
            self.assertTrue(bind(wlr.wlr_compositor_create, ptr, ptr, num, ptr)(display, 4, renderer))
            self.assertTrue(bind(wlr.wlr_xdg_shell_create, ptr, ptr, num)(display, 1))
            seat = bind(wlr.wlr_seat_create, ptr, ptr, c.c_char_p)(display, b"seat0")
            self.assertTrue(seat)
            bind(wlr.wlr_seat_set_capabilities, None, ptr, num)(seat, 3)  # pointer + keyboard
            enter = bind(wlr.wlr_seat_pointer_notify_enter, None, ptr, ptr, c.c_double, c.c_double)
            motion = bind(wlr.wlr_seat_pointer_notify_motion, None, ptr, num, c.c_double, c.c_double)
            button = bind(wlr.wlr_seat_pointer_notify_button, num, ptr, num, num, num)
            kbd_enter = bind(wlr.wlr_seat_keyboard_notify_enter, None, ptr, ptr, ptr, num, ptr)
            kbd_key = bind(wlr.wlr_seat_keyboard_notify_key, None, ptr, num, num, num)
            loop = bind(wl.wl_display_get_event_loop, ptr, ptr)(display)
            get_object = bind(wl.wl_client_get_object, ptr, ptr, num)
            get_class = bind(wl.wl_resource_get_class, c.c_char_p, ptr)
            frame_done = bind(wlr.wlr_surface_send_frame_done, None, ptr, ptr)

            local, remote = socket.socketpair()
            os.set_inheritable(local.fileno(), True)
            with local, remote:
                client = bind(wl.wl_client_create, ptr, ptr, num)(display, remote.fileno())
                self.assertTrue(client)
                remote.detach()

                err_r, err_w = os.pipe()
                pid = os.fork()
                if pid == 0:
                    try:
                        if local.fileno() != 3:
                            os.dup2(local.fileno(), 3)
                        os.set_inheritable(3, True)
                        os.dup2(err_w, 2)
                        devnull = os.open("/dev/null", os.O_RDWR)
                        os.dup2(devnull, 0)
                        os.dup2(devnull, 1)
                        os.closerange(4, 1024)
                        os.execve(str(exe), [
                            str(exe), "--bg", "#101624", "--surface", "#1B2438", "--fg", "#E8EEF7",
                            "--accent", "#3DD6C6", "--muted", "#8FA2BC", "--max-frames", "3",
                        ], {})
                    except BaseException:
                        os._exit(99)
                os.close(err_w)
                frames = []
                last_texture = None
                sent_ptr = False
                sent_key = False
                status = None
                try:
                    deadline = time.monotonic() + 5
                    while time.monotonic() < deadline:
                        done_pid, st = os.waitpid(pid, os.WNOHANG)
                        if done_pid == pid:
                            status = os.waitstatus_to_exitcode(st)
                            break
                        bind(wl.wl_event_loop_dispatch, num, ptr, num)(loop, 20)
                        resources = {get_class(obj): obj for i in range(1, 64)
                                     if (obj := get_object(client, i))}
                        if b"wl_surface" in resources:
                            surface = bind(wlr.wlr_surface_from_resource, ptr, ptr)(resources[b"wl_surface"])
                            texture = bind(wlr.wlr_surface_get_texture, ptr, ptr)(surface)
                            if texture and texture != last_texture:
                                last_texture = texture
                                image = bind(wlr.wlr_pixman_texture_get_image, ptr, ptr)(texture)
                                self.assertTrue(image)
                                self.assertEqual(bind(pixman.pixman_image_get_width, num, ptr)(image), WIDTH)
                                self.assertEqual(bind(pixman.pixman_image_get_height, num, ptr)(image), HEIGHT)
                                stride = bind(pixman.pixman_image_get_stride, num, ptr)(image)
                                data = bind(pixman.pixman_image_get_data, ptr, ptr)(image)
                                buf = bytes((c.c_char * (stride * HEIGHT)).from_address(data))
                                frames.append(buf)
                                if len(frames) == 1 and not sent_ptr:
                                    self.assertIn(b"wl_pointer", resources)
                                    self.assertIn(b"wl_keyboard", resources)
                                    enter(seat, surface, 240, 148)
                                    motion(seat, 1001, 100.0, 110.0)
                                    button(seat, 1002, 0x110, 1)
                                    button(seat, 1003, 0x110, 0)
                                    sent_ptr = True
                                elif len(frames) == 2 and not sent_key:
                                    kbd_enter(seat, surface, None, 0, None)
                                    kbd_key(seat, 1004, 15, 1)  # Tab switches telemetry card
                                    kbd_key(seat, 1005, 15, 0)
                                    sent_key = True
                                frame_done(surface, (c.c_long * 2)(1, len(frames) * 16000000))
                        bind(wl.wl_display_flush_clients, None, ptr)(display)
                    if status is None:
                        os.kill(pid, 9)
                        _, st = os.waitpid(pid, 0)
                        status = os.waitstatus_to_exitcode(st)
                    stderr_bytes = os.read(err_r, 4096)
                    self.assertEqual(status, 0, stderr_bytes)
                finally:
                    os.close(err_r)
                self.assertEqual(len(frames), 3)
                self.assertNotEqual(frames[0], frames[1])
                self.assertNotEqual(frames[1], frames[2])


if __name__ == "__main__":
    unittest.main()
