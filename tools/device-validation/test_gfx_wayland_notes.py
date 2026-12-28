# SPDX-License-Identifier: GPL-3.0-or-later
import hashlib
import hmac
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import Mock
import zlib

from wayland_window import offline, verify

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE / "wayland_window"))
try:
    from editor import Document, damage, handshake
finally:
    sys.path.pop(0)


def sample():
    session = "1" * 16
    return [
        dict(event="connected", ns=1, session=session),
        dict(event="input", ns=2, session=session, gen=1, seq=1, op="focus",
             chars=0, zoom=False, document=verify.sha(b"")),
        dict(event="commit", ns=3, gen=1, buffer=11, callback=13),
        dict(event="callback", ns=4, gen=1, callback=13),
        dict(event="readback", ns=5, gen=1, fds=7, reference=verify.sha(b"r"), rgb=verify.sha(b"r")),
        dict(event="sent", ns=6, gen=1, size=13, top=0, rows=448, wire=verify.sha(b"z")),
        dict(event="quit", ns=7, generations=1),
        dict(event="release", ns=8, gen=1, buffer=11),
        dict(event="unmapped", ns=9, outstanding=0),
    ]


class NotesTest(unittest.TestCase):
    def test_exit_markers_must_be_exact_unique_and_ordered(self):
        log = ("echo GUEST_STAGE_RC=$?\nWINDOW_GONE\nEDITOR_EXIT=0\nGUEST_PROCESSES_CLEAR\n"
               "# GUEST_STAGE_RC=0\n# # [   65.290000] reboot: Power down\n")
        ack = "I/NotesWindowQA( 1234): exit_ack\n"
        verify.check_exit(log, ack)
        for field in ("EDITOR_EXIT", "GUEST_STAGE_RC"):
            for invalid in ("01", "00", "0 extra", "1", ""):
                with self.subTest(field=field, invalid=invalid), self.assertRaises(ValueError):
                    verify.check_exit(log.replace(field + "=0", field + "=" + invalid), ack)
            for duplicate in ("0", "1"):
                with self.assertRaises(ValueError):
                    verify.check_exit(log + field + "=" + duplicate, ack)
        for bad in (log.replace("WINDOW_GONE", "NO_WINDOW_GONE"), log.replace("EDITOR_EXIT=0", ""),
                    log.replace("WINDOW_GONE\nEDITOR_EXIT=0", "EDITOR_EXIT=0\nWINDOW_GONE")):
            with self.assertRaises(ValueError):
                verify.check_exit(bad, ack)
        for bad in ("", ack+ack, ack+"receiver_failed", ack.strip()+"_late", "unrelated exit_ack"):
            with self.assertRaises(ValueError):
                verify.check_exit(log, bad)

    def test_burst_needs_the_expected_note_at_every_generation(self):
        states = [("focus", ""), ("type", "n"), ("save", "n"), ("type", "nb"), ("open", "n"), ("zoom", "n")]
        letters = "abcdefghijklmnopqrstuvwxyzabcdefghijklmnopqrstuv"
        states.extend(("type", "n" + letters[:n]) for n in range(1, 49))
        states.extend((op, "n") for op in ("open", "focus", "focus", "refresh", "zoom", "zoom", "open"))
        trace = []
        zoom = False
        for n, (op, text) in enumerate(states, 1):
            if op == "zoom":
                zoom = not zoom
            trace.append({"input": dict(op=op, gen=n, chars=len(text), document=verify.sha(text.encode()), zoom=zoom)})
        verify.check_documents(trace, b"n", True)
        for i in range(len(trace)):
            for key, value in (("chars", 99), ("document", verify.sha(b"unrelated"))):
                changed = trace.copy()
                changed[i] = {"input": dict(trace[i]["input"], **{key: value})}
                with self.subTest(index=i, key=key), self.assertRaisesRegex(ValueError, "wrong document"):
                    verify.check_documents(changed, b"n", True)
        stale = trace.copy()
        for i in range(6, 54):
            stale[i] = {"input": dict(trace[i]["input"], chars=1, document=verify.sha(b"n"))}
        with self.assertRaisesRegex(ValueError, "generation 7"):
            verify.check_documents(stale, b"n", True)

    def test_partial_readiness_line_times_out(self):
        host = Mock()
        host.poll.return_value = None
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp, "decoder.log")
            for data in (b"", b"rea", b"ready"):
                path.write_bytes(data)
                with self.assertRaises(TimeoutError):
                    offline.wait_ready(host, path, timeout=.01)
            path.write_bytes(b"ready\n")
            offline.wait_ready(host, path)
            host.poll.return_value = 1
            with self.assertRaises(RuntimeError):
                offline.wait_ready(host, path)

    def test_terminate_timeout_escalates_and_reaps_each_child(self):
        first, second = Mock(), Mock()
        first.poll.return_value = second.poll.return_value = None
        first.wait.side_effect = [subprocess.TimeoutExpired("decoder", 1), -9]
        offline.reap(first, second, timeout=1)
        first.kill.assert_called_once()
        self.assertEqual(first.wait.call_count, 2)
        second.terminate.assert_called_once()
        second.wait.assert_called_once_with(timeout=1)

    @unittest.skipUnless(os.name == "posix", "POSIX signal handling")
    def test_stalled_decoder_and_sibling_are_both_reaped(self):
        program = ("import signal,sys,time; signal.signal(signal.SIGTERM, signal.SIG_IGN); "
                   "sys.stdout.write('rea'); sys.stdout.flush(); time.sleep(15)")
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp, "reply")
            companion = None
            with path.open("xb") as output:
                decoder = subprocess.Popen([sys.executable, "-IB", "-c", program], stdout=output)
                try:
                    companion = subprocess.Popen([sys.executable, "-IB", "-c", "import time; time.sleep(15)"])
                    deadline = time.monotonic() + 5
                    while not path.stat().st_size and time.monotonic() < deadline:
                        time.sleep(.01)
                    self.assertEqual(path.read_bytes(), b"rea")
                    with self.assertRaises(TimeoutError):
                        offline.wait_ready(decoder, path, timeout=.1)
                finally:
                    offline.reap(decoder, companion, timeout=.5)
            self.assertEqual((decoder.returncode, companion.returncode), (-9, -15))

    def test_unreaped_child_fails_after_attempting_other_cleanup(self):
        first, second = Mock(), Mock()
        first.poll.return_value = second.poll.return_value = None
        first.wait.side_effect = subprocess.TimeoutExpired("decoder", 1)
        with self.assertRaisesRegex(RuntimeError, "cleanup incomplete"):
            offline.reap(first, second, timeout=1)
        first.kill.assert_called_once()
        second.terminate.assert_called_once()
        second.wait.assert_called_once_with(timeout=1)

    def test_utf8_atomic_save_and_reopen(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp, "notes")
            doc = Document(path)
            for cmd in ("type 测试\nabc", "left", "back", "type 字", "zoom", "save", "type !", "open"):
                doc.edit(cmd)
            self.assertEqual("测试\na字c", doc.text)
            self.assertTrue(doc.zoom)
            self.assertEqual(doc.text, Document(path).text)
            self.assertEqual([path], list(Path(tmp).iterdir()))

    def test_scope_and_control_characters(self):
        doc = Document(Path("does-not-exist-qa"))
        for cmd in ("type a\0b", "type \t", "type ", "open other", "save other"):
            with self.assertRaises(ValueError):
                doc.edit(cmd)
        doc.edit("type " + "a"*2048)
        doc.edit("type b")
        self.assertEqual("Note full", doc.status)
        self.assertEqual(2048, doc.cursor)

    def test_mutual_challenge_and_role(self):
        class Peer:
            def __init__(self, role):
                self.nonce = b"n"*32
                self.reply = self.nonce
                self.role = role

            def recv(self, n):
                chunk, self.reply = self.reply[:min(3, n)], self.reply[min(3, n):]
                return chunk

            def sendall(self, b):
                challenge = self.nonce + b[:32]
                self.valid = b[32:] == hmac.digest(b"k"*32, b"G"+challenge, "sha256")
                self.reply = hmac.digest(b"k"*32, self.role+challenge, "sha256")
                self.expected = hashlib.sha256(challenge).hexdigest()[:16]

        good = Peer(b"H")
        self.assertEqual(handshake(good, b"k"*32), good.expected)
        self.assertTrue(good.valid)
        with self.assertRaises(ValueError):
            handshake(Peer(b"G"), b"k"*32)

    def test_damage_merges_and_full_on_reconnect(self):
        blank = bytes(448*2400)
        changed = bytearray(blank)
        changed[2400] = changed[7199] = 3
        self.assertEqual((0, 448, changed), damage(None, changed))
        top, rows, patch = damage(blank, changed)
        self.assertEqual((1, 2), (top, rows))
        encoded = zlib.compress(patch)
        self.assertEqual(changed, verify.decode(blank, top, rows, encoded))
        with self.assertRaises(ValueError):
            damage(changed, changed)
        with self.assertRaises(ValueError):
            verify.decode(None, top, rows, encoded)

    def test_bad_length_or_trailing_deflate(self):
        blank = bytes(448*2400)
        data = zlib.compress(blank)
        for broken in (data[:-1], data+data, data+b"!", zlib.compress(blank + b"!")):
            with self.assertRaises(ValueError):
                verify.decode(None, 0, 448, broken)
        for top, rows in ((-1, 1), (1, 448), (0, 0), (0, 449), (448, 1)):
            with self.assertRaises(ValueError):
                verify.decode(blank, top, rows, data)

    def test_release_before_callback_is_legal(self):
        stream = sample()
        release = stream.pop(-2)
        release["ns"] = 3
        stream.insert(3, release)
        self.assertEqual(verify.frames(stream)[0]["release"]["buffer"], 11)

    def test_every_event_required(self):
        trace = sample()
        self.assertEqual(len(verify.frames(trace)), 1)
        for index in range(len(trace)):
            with self.subTest(index=index), self.assertRaises(ValueError):
                verify.frames(trace[:index]+trace[index+1:])

    def test_unreleased_reuse(self):
        trace = sample()
        next_input = dict(trace[1], ns=6, seq=2, gen=2, op="type")
        second = dict(trace[2], ns=7, gen=2, callback=14)
        with self.assertRaisesRegex(ValueError, "buffer in use"):
            verify.frames(trace[:6] + [next_input, second])

    def test_reject_unrelated_or_truncated_evidence(self):
        for index, key, value in (
                (1, "gen", True), (1, "seq", 2), (1, "session", "f"*16), (1, "op", "open"),
                (2, "buffer", 15), (3, "callback", 14), (4, "ns", 1), (4, "rgb", "other"),
                (5, "top", 1), (5, "rows", 400), (5, "size", 0), (6, "generations", 2),
                (7, "buffer", 12), (7, "gen", 2), (8, "outstanding", False)):
            trace = sample()
            trace[index][key] = value
            with self.subTest(index=index, key=key), self.assertRaises(ValueError):
                verify.frames(trace)
        for index in range(len(sample())):
            trace = sample()
            trace.insert(index, trace[index])
            with self.subTest(duplicate=index), self.assertRaises(ValueError):
                verify.frames(trace)


if __name__ == "__main__":
    unittest.main()
