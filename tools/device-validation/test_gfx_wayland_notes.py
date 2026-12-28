# SPDX-License-Identifier: GPL-3.0-or-later
import hashlib
import hmac
from pathlib import Path
import sys
import tempfile
import unittest
import zlib

from wayland_window import verify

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
