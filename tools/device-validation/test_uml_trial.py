# SPDX-License-Identifier: GPL-3.0-or-later
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import run_uml_trial as runner

prepare = runner.preparation


class TrialTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = Path(tmp.name)
        self.nonce = "f" * 32
        self.ubuntu = prepare.profiles()["ubuntu26"]

    def test_separate_pinned_full_profile_matrix(self):
        profiles = prepare.profiles()
        existing = {"fedora", "almalinux", "opensuse", "rocky"}
        self.assertEqual(set(profiles), existing | {"ubuntu26", "nixos", "gentoo", "void", "chimera"})
        for key, row in profiles.items():
            with self.subTest(key=key):
                self.assertRegex(row["sha256"], "^[0-9a-f]{64}$")
                self.assertGreater(row["size"], 0)
                self.assertIn(row["init"], {"systemd", "runit", "dinit"})
                if key in existing:
                    lock = json.loads((runner.SOURCE / row["lock"]).read_text(encoding="utf8"))
                    self.assertEqual(row["sha256"], lock["artifact"]["sha256"])
                    self.assertEqual(row["size"], lock["artifact"]["size_bytes"])
                    self.assertEqual(row["os"], "opensuse-leap" if key == "opensuse" else key)
                else:
                    self.assertTrue(row["url"].startswith("https://"))
                    self.assertTrue(row["verification"] and row["trust"])
        for unsupported in ("", "w04.debug", "public", "w04;echo"):
            with self.assertRaises(ValueError):
                runner.Phone("adb", unsupported)

    def test_input_length_and_bytes_checked_before_preparation(self):
        f = self.path / "root"
        f.write_bytes(b"abc")
        meta = dict(size=3, sha256=hashlib.sha256(b"abc").hexdigest())
        prepare.check_source(f, meta)
        for data in (b"cba", b"", b"abc\x00"):
            f.write_bytes(data)
            with self.assertRaises(ValueError):
                prepare.check_source(f, meta)

    def test_host_paths_are_never_followed_for_guest_installation(self):
        for invalid in ("../test", "/etc/init"):
            with self.assertRaises(ValueError):
                prepare.inside(self.path, invalid)
        try:
            (self.path / "etc").symlink_to(self.path.parent, target_is_directory=True)
        except OSError:
            self.skipTest("no permission to create a test symlink")
        with self.assertRaises(ValueError):
            prepare.prepare_service(self.path, self.ubuntu)

    def test_each_service_is_installed_only_once(self):
        for name, row in prepare.profiles().items():
            root = self.path / name
            root.mkdir()
            try:
                prepare.prepare_service(root, row)
            except OSError as exc:
                if getattr(exc, "winerror", None) != 1314 or row["init"] != "dinit":
                    raise
                self.assertTrue((root / "etc/dinit.d/oe-trial").is_file())
            with self.assertRaises(FileExistsError):
                prepare.prepare_service(root, row)

    def test_local_preparation_receipt_is_bound_to_source_and_probe(self):
        disk = self.path / "root.ext4.gz"
        disk.write_bytes(b"x")
        receipt = dict(profile="ubuntu26", input=self.ubuntu["sha256"], image="a" * 64, size=42,
                       gzip=runner.digest(disk), probe=runner.digest(runner.SOURCE / "uml_trial_init.c"))
        path = self.path / "trial.json"
        path.write_text(json.dumps(receipt), encoding="utf8")
        self.assertEqual(self.ubuntu, runner.validate(self.path)[0])
        for key, bad in (("profile", "unknown"), ("input", ""), ("image", ""), ("size", -1),
                         ("size", True), ("gzip", "f" * 64), ("probe", "old")):
            with self.subTest(key=key), self.assertRaises(ValueError):
                path.write_text(json.dumps({**receipt, key: bad}), encoding="utf8")
                runner.validate(self.path)

    def test_standalone_console_routes_native_receipt_without_interactive_input(self):
        phone = runner.Phone("adb", "w04")
        marker = "OE_TRIAL_RESULT id=ubuntu init=systemd mode=native pass=1 tools=1 disk=1 nonce=" + self.nonce
        with patch.object(phone, "idle") as idle, patch.object(phone, "private", return_value=marker) as call:
            self.assertTrue(phone.boot("/qa/", self.ubuntu, self.nonce, 1, False)["passed"])
        self.assertEqual(idle.call_count, 2)
        command = call.call_args.args[0]
        for option in ("console=tty0", "con0=fd:0,fd:1", "ncpus=1", "systemd.unit=oe-trial.service"):
            self.assertIn(option, command.split())
        self.assertTrue(command.endswith("< /dev/null"))

    def test_native_receipt_requires_exact_mode_and_second_disk_read(self):
        marker = "OE_TRIAL_RESULT id=ubuntu init=systemd mode=native pass=2 tools=1 disk=1 nonce=" + self.nonce
        def verified(text):
            return runner.check_output(text, self.ubuntu, self.nonce, 2, False)
        self.assertTrue(verified("boot\r\n" + marker + "\r\n"))
        for key in ("ubuntu", "systemd", "mode=native", "pass=2", "tools=1", "disk=1", self.nonce):
            self.assertFalse(verified(marker.replace(key, "invalid")))
        self.assertFalse(verified(marker + "\n" + marker))
        self.assertFalse(verified(marker + "\nKernel panic"))
        self.assertFalse(verified(marker + "\nUM_INIT_ERROR"))
        standalone = marker.replace("=systemd", "=oe-trial").replace("=native", "=userspace")
        self.assertFalse(verified(standalone))
        self.assertTrue(runner.check_output(standalone, self.ubuntu, self.nonce, 2, True))


if __name__ == "__main__":
    unittest.main()
