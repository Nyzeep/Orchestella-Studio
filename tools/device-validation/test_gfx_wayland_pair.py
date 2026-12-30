# SPDX-License-Identifier: GPL-3.0-or-later
import hashlib
import hmac
from pathlib import Path
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

from wayland_window import compare, offline, verify

here = Path(__file__).resolve().parent
sys.path.insert(0, str(here/"wayland_window"))
try:
    from editor import Document, Session, request, response, events, handshake
    from surface import FULL, regions
finally:
    sys.path.pop(0)


class Peer:
    def __init__(self, stream):
        self.stream = stream
        self.replies = []

    def recv(self, n):
        part = self.stream[:min(n, 3)]
        self.stream = self.stream[len(part):]
        return part

    def sendall(self, b):
        self.replies.append(b)


def command(seq, text, secret=b"k"*32):
    data = text.encode()
    payload = struct.pack("!II", seq, len(data)) + data
    return payload + hmac.digest(secret, b"Q"+payload, "sha256")


class WindowPairTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which("java") and shutil.which("javac"), "desktop JDK")
    def test_window_visibility_reconnect_input_ownership_and_scroll(self):
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(["javac", "--release", "8", "-d", tmp, offline.SOURCE/"WindowLink.java",
                            offline.SOURCE/"WindowSession.java", offline.SOURCE/"WindowSessionTest.java"],
                           cwd=tmp, check=True, timeout=45)
            subprocess.run(["java", "-cp", tmp, offline.TEST.replace("LinkTest", "SessionTest")],
                           cwd=tmp, check=True, timeout=10)

    @unittest.skipUnless(shutil.which("java") and shutil.which("javac"), "desktop JDK")
    def test_optional_host_probes_are_isolated_and_cached_only_on_matching_success(self):
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(["javac", "--release", "8", "-d", tmp, offline.SOURCE/"WindowProbe.java",
                            offline.SOURCE/"WindowProbeTest.java"], cwd=tmp, check=True, timeout=45)
            check = ["java", "-cp", tmp, offline.TEST.replace("LinkTest", "ProbeTest")]
            subprocess.run(check, cwd=tmp, check=True, timeout=10)
            if sys.platform.startswith("linux"):
                fake = Path(tmp)/"liboe_window_probe.so"
                fake.write_text('#!/bin/sh\ncase "$1" in\n'
                                'vk) exit 1;;\nkgsl) echo wrong;;\nahb) echo ahb_host_rgba8_exact;;\nesac\n')
                fake.chmod(0o700)
                subprocess.run(check + ["child"], cwd=tmp, check=True, timeout=10)

    @unittest.skipUnless(shutil.which("java") and shutil.which("javac"), "desktop JDK")
    def test_java_receiver_rejects_bad_first_frame_and_skipped_generation(self):
        # A local authenticated fixture. No physical device or compositor is involved.
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)
            subprocess.run(["javac", "--release", "8", "-encoding", "UTF-8", "-d", tmp,
                            offline.SOURCE/"WindowLink.java", offline.SOURCE/"WindowLinkTest.java"],
                           check=True, cwd=tmp, timeout=45)
            tile = bytes(80*32*3)
            full = b"".join(bytes([i])+tile for i in FULL)
            for case, reason in (("damage", "invalid reply tag"), ("partial", "invalid tile count"),
                                 ("repeat", "invalid tile order"), ("truncate", "EOFException"),
                                 ("sequence", "wrong request"), ("skip", "wrong generation"),
                                 ("overflow", "invalid tiles")):
                with self.subTest(case=case), (path/"out").open("wb") as stdout, (path/"err").open("wb") as stderr:
                    host = subprocess.Popen(["java", "-cp", tmp, offline.TEST, "direct"],
                                            cwd=tmp, stdout=stdout, stderr=stderr)
                    try:
                        offline.wait_ready(host, path/"out")
                        port, key = (path/"endpoint").read_bytes().split(b"\n", 1)
                        with socket.create_connection(("127.0.0.1", int(port)), timeout=6) as peer:
                            _, secret = handshake(peer, key, derive=True)
                            self.assertEqual(request(peer, secret, 1), "focus direct")
                            if case == "skip":
                                response(peer, secret, 1, 1, 0, 140, full)
                                self.assertEqual(request(peer, secret, 2), "type Linux")
                                peer.sendall(struct.pack("!5I", 2, 3, 0, 1, 7681))
                            elif case == "sequence":
                                peer.sendall(struct.pack("!5I", 2, 1, 0, 140, len(full)))
                            elif case == "overflow":
                                peer.sendall(struct.pack("!5I", 1, 1, 0, 0x7fffffff, 1))
                            elif case == "truncate":
                                peer.sendall(struct.pack("!5I", 1, 1, 0, 140, len(full)) + b"X")
                            elif case == "partial":
                                response(peer, secret, 1, 1, 0, 1, b"\0"+tile)
                            elif case == "repeat":
                                response(peer, secret, 1, 1, 0, 140, full[:-7681]+b"\0"+tile)
                            else:
                                payload = struct.pack("!5I", 1, 1, 0, 140, len(full))+full
                                tag = hmac.digest(secret, b"R"+payload, "sha256")
                                peer.sendall(payload[:-1]+b"X"+tag)
                        self.assertNotEqual(host.wait(timeout=8), 0)
                        self.assertIn(reason, (path/"err").read_bytes().decode(errors="replace"))
                        self.assertFalse((path/"endpoint").exists())
                        self.assertFalse(list(path.glob("frame-*")))
                    finally:
                        offline.reap(host)

    def test_bound_control_and_corruption(self):
        msg = command(2, "type 中文")
        self.assertEqual(request(Peer(msg), b"k"*32, 2), "type 中文")
        for seq, data in [(1, msg), (2, msg[:-1]), (2, command(2, "type 中文", b"z"*32)),
                          (2, command(2, "")), (2, command(2, "a"*1025))]:
            with self.assertRaises((EOFError, ValueError)):
                request(Peer(data), b"k"*32, seq)
        for i in range(len(msg)):
            bad = msg[:i] + bytes([msg[i] ^ 1]) + msg[i+1:]
            with self.assertRaises((EOFError, ValueError)):
                request(Peer(bad), b"k"*32, 2)

    def test_signed_generation_and_quit(self):
        peer = Peer(b"")
        for gen in (1, 0):
            response(peer, b"k"*32, 1, gen)
            data = peer.replies[-1]
            self.assertEqual(len(data), 52)
            self.assertEqual(data[20:], hmac.digest(b"k"*32, b"R"+data[:20], "sha256"))
        self.assertNotEqual(peer.replies[0][20:], peer.replies[1][20:])

    def test_direct_never_grabs_or_deflates(self):
        surface, canvas = Mock(), Mock()
        canvas.draw.return_value = [20]
        canvas.tiles.return_value = b"pixels"
        peer = Peer(command(1, "focus direct") + command(2, "type 字") + command(3, "quit"))
        with tempfile.TemporaryDirectory() as temp, patch("editor.handshake", return_value=("a"*16, b"k"*32)), \
                patch("editor.select.select", return_value=([peer], [], [])), \
                patch("editor.zlib.compress", side_effect=AssertionError), \
                patch("editor.os.listdir", return_value=["socket"]):
            session = Session(Document(Path(temp)/"note"), surface, canvas)
            try:
                session.run(peer, b"x"*32)
                self.assertEqual([e["event"] for e in events].count("source"), 2)
                self.assertNotIn("readback", [e["event"] for e in events])
            finally:
                events.clear()
            surface.capture.assert_not_called()
            self.assertEqual(canvas.tiles.call_args_list[0].args[0], FULL)
            self.assertEqual(canvas.tiles.call_args_list[1].args[0], [20])
            self.assertEqual(session.doc.text, "字")

    def test_native_note_controls(self):
        with tempfile.TemporaryDirectory() as temp:
            doc = Document(Path(temp)/"note")
            for op in ("type n中文", "save", "copy", "paste", "point 82 84"):
                doc.edit(op)
            self.assertEqual((doc.text, doc.cursor), ("n中文中文", 0))
            doc.edit("point 142 84")
            self.assertEqual(doc.cursor, 3)
            doc.edit("home")
            doc.edit("delete")
            doc.edit("end")
            doc.edit("type \nx")
            doc.edit("up")
            self.assertEqual(doc.cursor, 0)
            doc.edit("down")
            self.assertEqual(doc.cursor, 5)
            doc.edit("open")
            doc.edit("focus")
            doc.edit("paste")
            self.assertEqual(doc.text, "n中文")
            for bad in ("point -1 0", "point 800 30", "point 4 448", "point x 2", "point 0 0 0"):
                with self.assertRaises(ValueError):
                    doc.edit(bad)

    def test_disjoint_regions_and_row_boundary(self):
        self.assertEqual(list(regions(FULL)), [(0, 0, 800, 448)])
        self.assertEqual(list(regions([8, 9, 10, 139])),
                         [(640, 0, 160, 32), (0, 32, 80, 32), (720, 416, 80, 32)])

    def test_full_line_then_hard_break_does_not_create_a_phantom_row(self):
        for zoom, width in ((False, 57), (True, 38)):
            for prefix in ("x"*width, "中"+"b"*(width-2)):
                doc = Document(Path("does-not-exist-qa"))
                doc.zoom = zoom
                doc.edit("type " + prefix + "\nb")
                self.assertEqual(doc.layout()[3], [prefix, "b"])
                doc.edit("up")
                doc.edit("end")
                self.assertEqual(doc.cursor, len(prefix))
                doc.edit("down")
                self.assertEqual(doc.cursor, len(doc.text))

    def test_source_cannot_substitute_for_readback(self):
        from test_gfx_wayland_notes import sample
        data = sample()
        data[0]["mode"] = "direct"
        with self.assertRaises(ValueError):
            verify.frames(data)
        with self.assertRaises(ValueError):
            verify.frames(data, paired=True)
        data[4] = dict(event="source", ns=5, tiles=list(FULL), fds=7, gen=1)
        data[5].update(size=140*7681, rows=140)
        self.assertEqual(verify.frames(data, paired=True)[0]["mode"], "direct")
        for bad in ([0], [0, 1, 1], [-1], [True], list(range(1, 141)), list(reversed(FULL))):
            data[4]["tiles"] = bad
            with self.assertRaises(ValueError):
                verify.frames(data, paired=True)

    def test_android_synthetic_sequence(self):
        burst = ["type "+chr(97+i%26) for i in range(48)] + ["open"]
        plan = ["focus", "type n", "save", "type b", "open", "zoom"] + burst*2 + ["focus"] + burst*2
        plan += ["type 中文", "save", "type b", "open", "copy", "paste", "point 82 84", "end",
                 "type "+"".join("\n"+str(i) for i in range(1, 13)), "wheel-up", "wheel-down",
                 "open", "focus", "focus", "refresh", "zoom", "refresh", "zoom", "refresh", "open"]
        trace, seq = [], 0
        with tempfile.TemporaryDirectory() as temp:
            doc = Document(Path(temp)/"note")
            for gen, action in enumerate(plan, 1):
                doc.edit(action)
                seq = 1 if action == "focus" else seq + 1
                data = dict(gen=gen, seq=seq, op=action.split()[0], zoom=doc.zoom,
                            document=hashlib.sha256(doc.text.encode()).hexdigest(),
                            cursor=doc.cursor, chars=len(doc.text))
                first = {"wheel-up": 3, "wheel-down": 6}.get(action, 6 if gen == 212 else 0)
                trace.append({"input": data, "sent": {"first": first}, "mode": "audit" if gen < 105 else "direct"})
            self.assertEqual([len(x) for x in compare.android_plan(trace)], [48]*4)
            for n, field, value in ((107, "document", "0"*64), (204, "chars", 1), (210, "cursor", 1)):
                old = trace[n-1]["input"][field]
                trace[n-1]["input"][field] = value
                with self.assertRaises(ValueError):
                    compare.android_plan(trace)
                trace[n-1]["input"][field] = old
            trace[212]["sent"]["first"] = 6
            with self.assertRaises(ValueError):
                compare.android_plan(trace)
