# SPDX-License-Identifier: GPL-3.0-or-later
"""Unit tests for verify_void_agent_lock.py."""
import json
from pathlib import Path
import shutil
import tempfile
import unittest
from unittest.mock import patch

import build_void_agent as agent_builder
import verify_void_agent_lock as lock_check


def _sample_checklist():
    pkgs = "\n".join(f"| `{name}` | `{ver}` |" for name, ver in agent_builder.PACKAGES.items())
    return (
        "# Void QA Agent Checklist\n"
        "| 源码路径 | `guest-assets/agent/guest-agent.c` |\n"
        f"| 源码 SHA-256 | `{agent_builder.SOURCE_SHA256}` |\n"
        f"| 目标文件 SHA-256 | `{lock_check.PINNED_OBJECT_SHA256}` |\n"
        f"| 可执行产物 | `{lock_check.PINNED_AGENT_NAME}` |\n"
        f"| 产物体积 | `{lock_check.PINNED_SIZE:,}` 字节 |\n"
        f"| 产物 SHA-256 | `{agent_builder.AGENT_SHA256}` |\n"
        f"{pkgs}\n"
        f"- `source_sha256`: `{agent_builder.SOURCE_SHA256}`\n"
        f"- `object_sha256`: `{lock_check.PINNED_OBJECT_SHA256}`\n"
        f"- `agent_sha256`: `{agent_builder.AGENT_SHA256}`\n"
        f"- `size`: `{lock_check.PINNED_SIZE}`\n"
    )


class VoidAgentLockTest(unittest.TestCase):
    def test_void_reconstruction_rejects_drift_in_both_input_and_output(self):
        self.assertNotEqual(agent_builder.CURRENT_SOURCE_SHA256, agent_builder.SOURCE_SHA256)
        with tempfile.TemporaryDirectory() as d:
            edited = Path(d) / "guest-agent.c"
            # Even a change entirely inside a discarded hunk must invalidate the input.
            edited.write_bytes(agent_builder.SOURCE.read_bytes().replace(
                b"Keep a single monotonic budget", b"Unverified change"))
            with self.assertRaisesRegex(ValueError, "delta input"):
                agent_builder.pinned_source(edited)
        with patch.object(agent_builder, "SOURCE_SHA256", "0" * 64), \
                self.assertRaisesRegex(ValueError, "Reconstructed"):
            agent_builder.pinned_source()

    def test_repo_void_agent_locks_match(self):
        result = lock_check.verify_void_agent_lock()
        self.assertEqual(result["scope"], "void-musl-qa-only")
        self.assertEqual(result["source_sha256"], agent_builder.SOURCE_SHA256)
        self.assertEqual(result["agent_sha256"], agent_builder.AGENT_SHA256)
        self.assertEqual(result["size"], lock_check.PINNED_SIZE)

    def test_detects_tampered_repo_files(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            copies = {}
            for key, src in lock_check.DEFAULT_FILES.items():
                dst = root / src.name
                shutil.copyfile(src, dst)
                copies[key] = dst

            tamperings = (
                ("source", lambda p: p.write_bytes(p.read_bytes() + b"\n")),
                ("catalog", lambda p: p.write_text(
                    p.read_text("utf8").replace(agent_builder.AGENT_SHA256, "0" * 64), "utf8")),
                ("catalog", lambda p: p.write_text(
                    p.read_text("utf8").replace("663_560L", "663_561L"), "utf8")),
                ("guest_script", lambda p: p.write_text(
                    p.read_text("utf8").replace(agent_builder.AGENT_SHA256, "1" * 64), "utf8")),
                ("prepare_script", lambda p: p.write_text(
                    p.read_text("utf8").replace("663560", "663559"), "utf8")),
                ("wizard_dart", lambda p: p.write_text(
                    p.read_text("utf8").replace(agent_builder.AGENT_SHA256[:12], "deadbeef0000"), "utf8")),
            )
            for idx, (key, mutate) in enumerate(tamperings):
                with self.subTest(idx=idx, key=key):
                    case_files = dict(copies)
                    bad = root / f"{idx}-{copies[key].name}"
                    shutil.copyfile(copies[key], bad)
                    mutate(bad)
                    case_files[key] = bad
                    with self.assertRaises(ValueError):
                        lock_check.verify_void_agent_lock(files=case_files)

    def test_checklist_and_build_json_cross_check(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            checklist = root / "checklist.md"
            checklist.write_text(_sample_checklist(), encoding="utf8")
            build_json = root / "build.json"
            good_receipt = {
                "source": "guest-assets/agent/guest-agent.c",
                "source_sha256": agent_builder.SOURCE_SHA256,
                "object_sha256": lock_check.PINNED_OBJECT_SHA256,
                "agent_sha256": agent_builder.AGENT_SHA256,
                "size": lock_check.PINNED_SIZE,
                "packages": agent_builder.PACKAGES,
                "scope": "void-musl-qa-only",
            }
            build_json.write_text(json.dumps(good_receipt), encoding="utf8")
            verified = lock_check.verify_void_agent_lock(checklist=checklist, build_json=build_json)
            self.assertTrue(verified["checklist_verified"])
            self.assertTrue(verified["build_json_verified"])

            for label, target, repl in (
                ("source", agent_builder.SOURCE_SHA256, "a" * 64),
                ("object", lock_check.PINNED_OBJECT_SHA256, "b" * 64),
                ("agent", agent_builder.AGENT_SHA256, "c" * 64),
                ("size", "663560", "663561"),
                ("pkg", "2.42-4ubuntu2.12", "2.42-4ubuntu2.99"),
            ):
                bad = root / f"bad-{label}.md"
                bad.write_text(_sample_checklist().replace(target, repl, 1), encoding="utf8")
                with self.subTest(checklist=label), self.assertRaises(ValueError):
                    lock_check.verify_void_agent_lock(checklist=bad)

            bad_json = root / "bad-build.json"
            bad_json.write_text(json.dumps(dict(good_receipt, object_sha256="f" * 64)), encoding="utf8")
            with self.assertRaises(ValueError):
                lock_check.verify_void_agent_lock(build_json=bad_json)
            bad_json.write_text(json.dumps(dict(good_receipt, delta_input_sha256="f" * 64)), encoding="utf8")
            with self.assertRaisesRegex(ValueError, "delta_input_sha256"):
                lock_check.verify_void_agent_lock(build_json=bad_json)

            link = root / "link.md"
            try:
                link.symlink_to(checklist)
            except OSError:
                self.skipTest("no permission to create a test symlink")
            with self.assertRaises(ValueError):
                lock_check.verify_void_agent_lock(checklist=link)


if __name__ == "__main__":
    unittest.main()
