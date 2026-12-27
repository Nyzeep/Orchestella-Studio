# SPDX-License-Identifier: GPL-3.0-or-later
import gzip
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import run_uml_trial as runner
import run_uml_offline as offline


class NixOSSystemTest(unittest.TestCase):
    spec = runner.preparation.profiles()["nixos"]
    nonce = "f" * 32
    base = "zvfha8f575qhvhrbiq7gdaqxc55cpv5x"
    second = "a" * 32

    def receipt(self, number):
        running = self.second if number == 2 else self.base
        selected = self.second if number == 1 else self.base
        return ("OE_TRIAL_GUEST id=nixos version=26.11 init=systemd arch=aarch64 uid=1101 euid=1101 "
                "online=0 affinity=0 page_bytes=16384 total_kib=1450000 available_kib=590120\n"
                f"OE_NIXOS_SYSTEM nonce={self.nonce} backend=uml pass={number} "
                f"boot={number:032x} running={running} selected={selected} "
                f"uid=1101 daemon=active service={int(number == 2)} persisted=1\n"
                "[   76.470000] reboot: Power down\n")

    def test_requires_guest_shutdown_after_receipt_before_host_exit(self):
        full = self.receipt(1)
        receipt, power = full.rstrip("\n").rsplit("\n", 1)
        receipt += "\n"
        power += "\n"
        outer = "OE_UML_EXIT status=0\n[   79.000000] reboot: Power down\n"
        self.assertTrue(runner.check_output(full + outer, self.spec, self.nonce, 1, False))
        for incomplete in (receipt, power + receipt, receipt + outer, receipt + "Power down\n"):
            self.assertFalse(runner.check_output(incomplete, self.spec, self.nonce, 1, False))

    def test_ordinary_two_boot_or_profile_only_receipt_is_insufficient(self):
        generic = ("OE_TRIAL_RESULT id=nixos init=systemd mode=native pass=1 "
                   "tools=1 disk=1 nonce=" + self.nonce)
        self.assertFalse(runner.check_output(generic, self.spec, self.nonce, 1, False))
        probe = self.receipt(1)
        for bad in ("uid=1101", "euid=1101", "backend=uml", "daemon=active", "persisted=1",
                    "page_bytes=16384", "id=nixos", "arch=aarch64", "init=systemd",
                    "service=0", self.nonce, "pass=1", "online=0", "affinity=0"):
            self.assertFalse(runner.check_output(probe.replace(bad, "x"), self.spec,
                                                 self.nonce, 1, False))
        for actual in ("online=0-3 affinity=2", "online=0 affinity=1", "online=0, affinity=-"):
            bad = probe.replace("online=0 affinity=0", actual)
            self.assertFalse(runner.check_output(bad, self.spec, self.nonce, 1, False))
        for bad in (probe + "\n" + probe, probe + "\nKernel panic", probe.replace(self.second, self.base)):
            self.assertFalse(runner.check_output(bad, self.spec, self.nonce, 1, False))

    def test_three_distinct_boot_ids_duration_and_generation_chain(self):
        phone = runner.Phone("no-device-transport", "w0211")
        rows = []
        with patch.object(phone, "idle"), patch.object(phone, "private") as call:
            for n in (1, 2, 3):
                call.return_value = self.receipt(n)
                rows.append(phone.boot("/qa/", self.spec, self.nonce, n, False))
                self.assertIn("uminit=/oe-nixos-init", call.call_args.args[0])
        self.assertTrue(runner.complete(self.spec, rows, False))
        self.assertFalse(runner.complete(self.spec, rows[:2], False))
        for field, bad in (("boot", rows[0]["system"]["boot"]), ("running", "c" * 32),
                           ("selected", "c" * 32)):
            with patch.dict(rows[1]["system"], {field: bad}):
                self.assertFalse(runner.complete(self.spec, rows, False))
        self.assertTrue(runner.complete(self.spec, [{"passed": True}] * 2, True))

    def test_early_init_leaves_nixos_etc_under_vendor_control(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            runner.preparation.prepare_service(root, self.spec)
            self.assertFalse((root / "etc/systemd/system").exists())
            self.assertTrue((root / "oe-nixos-init").is_file())
            self.assertTrue((root / "oe-nixos/system.nix").is_file())
            with self.assertRaises(FileExistsError):
                runner.preparation.prepare_service(root, self.spec)

    def test_rejects_old_profile_or_wrong_signer_and_missing_signatures(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            disk = root / "root.ext4.gz"
            disk.write_bytes(b"fixture")
            record = dict(profile="nixos", input=self.spec["sha256"], size=42,
                          image="a" * 64, gzip=runner.digest(disk),
                          probe=runner.digest(runner.SOURCE / "uml_trial_init.c"))
            for extra in ({}, {"signer": self.spec["trust"], "nixos": {}},
                          {"signer": "wrong", "nixos": runner.preparation.nixos_inputs()}):
                (root / "trial.json").write_text(json.dumps(dict(record, **extra)))
                with self.assertRaisesRegex(ValueError, "Rebuild"):
                    runner.validate(root)
            with self.assertRaisesRegex(ValueError, "requires"):
                runner.preparation.verify_nixos(disk, self.spec, None, None, None)

    def test_disk_restore_is_bounded_and_never_overwrites_a_file(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            packed, target = root / "disk.gz", root / "copy"
            data = b"fixture" + bytes(1024 * 1024 * 2)
            packed.write_bytes(gzip.compress(data))
            digest = hashlib.sha256(data).hexdigest()
            offline.restore_disk(packed, target, len(data), digest)
            self.assertEqual(target.read_bytes(), data)
            with self.assertRaises(FileExistsError):
                offline.restore_disk(packed, target, len(data), digest)
            for label, size, expected in (("short", len(data) + 1, digest),
                                          ("long", len(data) - 1, digest),
                                          ("wrong", len(data), "0" * 64)):
                with self.assertRaises(ValueError):
                    offline.restore_disk(packed, root / label, size, expected)
