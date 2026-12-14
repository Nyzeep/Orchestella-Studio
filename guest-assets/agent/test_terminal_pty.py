"""A real Linux PTY test, not a pair of fake host stream mirrors."""
import os
from pathlib import Path
import re
import select
import shutil
import struct
import subprocess
import tempfile
import unittest


SOURCE = Path(__file__).with_name("terminal-pty.c")
DATA, RESIZE, CLOSE, CREATE, READY = range(1, 6)
A, B, C = (bytes([value]) * 16 for value in b"abc")


def frame(kind, key, payload=b""):
    return struct.pack(">2sBH16sI", b"PT", kind, 16, key, len(payload)) + payload


def size(cols, rows):
    return struct.pack(">II", cols, rows)


@unittest.skipUnless(os.name == "posix" and shutil.which("cc") and Path("/dev/ptmx").exists(),
                     "needs a Linux PTY and a C compiler")
class TerminalPtyTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        exe = Path(tmp.name) / "terminal-pty"
        subprocess.run(["cc", "-DPTY_TEST", "-Wall", "-Wextra", "-Werror", "-O2",
                        str(SOURCE), "-o", str(exe), "-lutil"], check=True)
        # A POSIX async launcher (`helper &`) starts with SIGINT/SIGQUIT
        # ignored. Make the regression reproducible even in a foreground test.
        self.server = subprocess.Popen(["/bin/sh", "-c", 'trap "" INT QUIT; exec "$0"', str(exe)],
                                       stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                       bufsize=0, cwd=tmp.name,
                                       env={"PATH": "/usr/bin:/bin", "HOME": tmp.name, "PS1": "PTY> "})
        self.addCleanup(self.shutdown)
        self.text = {A: bytearray(), B: bytearray(), C: bytearray()}
        self.assertEqual((READY, b"orchestella-pty1", b""), self.read())

    def shutdown(self):
        self.server.stdin.close()
        try:
            self.server.wait(timeout=4)
        finally:
            self.server.stdout.close()
            if self.server.poll() is None:
                self.server.kill()
                self.server.wait()

    def take(self, count):
        result = bytearray()
        while len(result) < count:
            self.assertTrue(select.select([self.server.stdout], [], [], 5)[0], "PTY stalled")
            chunk = self.server.stdout.read(count - len(result))
            self.assertTrue(chunk, "unexpected EOF")
            result.extend(chunk)
        return bytes(result)

    def read(self):
        magic, kind, n, key, length = struct.unpack(">2sBH16sI", self.take(25))
        self.assertEqual((b"PT", 16), (magic, n))
        self.assertLessEqual(length, 4096)
        body = self.take(length)
        if kind == DATA:
            self.text[key].extend(body)
        return kind, key, body

    def until(self, kind, key, value=None):
        for _ in range(100):
            tag, actual, _ = self.read()
            if tag == kind and key == actual and (value is None or value in self.text[actual]):
                return
        self.fail("expected terminal frame was not observed")

    def send(self, kind, key, payload=b""):
        self.server.stdin.write(frame(kind, key, payload))

    def start(self, key):
        self.send(CREATE, key, size(80, 25))
        self.until(CREATE, key)
        self.until(DATA, key, b"PTY> ")

    def test_distinct_ttys_history_resize_close_and_eof(self):
        self.start(A)
        self.start(B)
        self.send(DATA, A, b"export NAME=alpha; tty; echo $$; echo one-$NAME\r")
        self.send(DATA, B, b"export NAME=beta; tty; echo $$; echo two-$NAME\r")
        for key, expected in ((A, b"one-alpha"), (B, b"two-beta")):
            if expected not in self.text[key]:
                self.until(DATA, key, expected)
        def identity(key):
            return re.search(rb"(/dev/pts/\d+)\r\n(\d+)\r\n", self.text[key]).groups()
        self.assertNotEqual(identity(A)[0], identity(B)[0])
        self.assertNotEqual(identity(A)[1], identity(B)[1])
        self.assertNotIn(b"alpha", self.text[B])
        self.assertNotIn(b"beta", self.text[A])
        self.send(RESIZE, A, size(73, 37))
        self.send(DATA, A, b"stty size\r")
        self.until(DATA, A, b"37 73")
        self.send(CLOSE, B)
        self.until(CLOSE, B)
        self.start(C)
        self.send(DATA, B, b"echo never-reused\r")
        self.send(DATA, C, b"exit\r")
        self.until(CLOSE, C)
        self.send(DATA, A, b"echo still-$NAME\r")
        self.until(DATA, A, b"still-alpha")
        self.assertNotIn(b"never-reused", self.text[A] + self.text[C])

    def test_bad_frame_and_duplicate_id_end_only_the_private_transport(self):
        self.start(A)
        self.send(CREATE, A, size(80, 25))
        self.server.wait(timeout=4)

    def test_control_c_interrupts_only_its_foreground_process_group(self):
        self.start(A)
        self.start(B)
        self.send(DATA, B, b"read value; echo kept-$value\r")
        self.send(DATA, A, b"sh -c 'echo foreground-\"\"ready; exec sleep 9'\r")
        self.until(DATA, A, b"foreground-ready\r\n")
        self.text[A].clear()
        self.send(DATA, A, b"\x03")
        self.until(DATA, A, b"PTY> ")
        self.send(DATA, A, b"echo status-$?\r")
        self.until(DATA, A, b"status-130")
        self.send(DATA, B, b"beta\r")
        self.until(DATA, B, b"kept-beta")
        self.assertNotIn(b"^C", self.text[B])

    def test_oversized_payload_is_rejected_without_waiting_for_its_body(self):
        self.server.stdin.write(frame(DATA, A)[:-4] + struct.pack(">I", 4097))
        self.server.wait(timeout=4)


if __name__ == "__main__":
    unittest.main()
