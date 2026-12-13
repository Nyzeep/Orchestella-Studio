"""Regression tests for read-only guest attribution checks (no runtime inputs)."""

import json
from pathlib import Path
import unittest

import check_guest_agent_runtime as gate


PATH = "opt/droidlayer/guest-agent"


def member(name, data=b"", mode=0o100755, links=1):
    encoded = name.encode() + b"\0"
    fields = [1, mode, 0, 0, links, 0, len(data), 0, 0, 0, 0, len(encoded), 0]
    header = b"070701" + b"".join(f"{value:08x}".encode() for value in fields)
    result = header + encoded
    return result + b"\0" * (-len(result) % 4) + data + b"\0" * (-len(data) % 4)


AGENT = member(PATH, b"exact")
END = member("TRAILER!!!")


class GuestAgentTests(unittest.TestCase):
    def test_valid_entry_with_other_files_and_padding(self):
        raw = member("init", b"other") + AGENT + END + bytes(32)
        self.assertEqual(gate.agent_from_newc(raw, PATH, 1), b"exact")

    def test_malformed_entries_rejected(self):
        for raw in (AGENT, AGENT + END + b"!", AGENT + AGENT + END, END,
                    member(PATH, links=2) + END, member(PATH, mode=0o120755) + END,
                    member(PATH, mode=0o100644) + END, AGENT[:-4],
                    member(PATH + "\0hidden") + END, b"x" + AGENT + END):
            with self.subTest(size=len(raw)), self.assertRaises(ValueError):
                gate.agent_from_newc(raw, PATH, 0)

    def test_stale_or_ambiguous_fields_rejected(self):
        for text in ("", "Agent bytes: 1", "Agent bytes: 2\nAgent bytes: 2"):
            with self.subTest(text=text), self.assertRaises(ValueError):
                gate.check_text(text, {"Agent bytes": 2}, ": ")

    def test_pristine_repository_assets(self):
        root = Path(__file__).resolve().parents[2] / "app/src/main/assets"
        pin = json.loads(gate.LOCK.read_text(encoding="utf-8"))
        for prefix, key in (("", "notice_files"), ("licenses", "license_files")):
            for name, expected in pin[key].items():
                self.assertEqual(gate.digest((root / prefix / name).read_bytes()), expected, name)

    def test_wrong_source_archive_rejected_before_open(self):
        pin = {"source_bundle_sha256": "0" * 64, "source_sha256": "",
               "relink_object_sha256": "", "replay_receipt_sha256": ""}
        with self.assertRaisesRegex(ValueError, "wrong source bundle"):
            gate.check_sources(gate.LOCK, pin)
