# SPDX-License-Identifier: GPL-3.0-or-later
"""Unit tests for device_audit.py (no ADB device required)."""
import hashlib
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import device_audit as audit


class DeviceAuditTest(unittest.TestCase):
    def test_import_does_not_require_adb_env(self):
        with patch.dict(os.environ, {}, clear=True):
            self.assertTrue(callable(audit.check_safety))

    def test_parse_thermal_status_handles_broken_pipe_and_rejects_bad_values(self):
        self.assertEqual(audit.parse_thermal_status("Thermal Status: 0\n"), 0)
        noisy = (
            "dumpsys: write error: Broken pipe\n"
            "Thermal Status: 0\n"
            "grep: write error: Broken pipe\n"
        )
        self.assertEqual(audit.parse_thermal_status(noisy), 0)
        for bad in (
            "",
            "Broken pipe",
            "Thermal Status: pipe",
            "Thermal Status: 0\nThermal Status: 2\n",
        ):
            with self.subTest(bad=bad), self.assertRaises(RuntimeError):
                audit.parse_thermal_status(bad)

    def test_parse_battery_mem_and_data_handle_noise_and_reject_abnormal_output(self):
        self.assertEqual(audit.parse_battery_temp("  level: 85\n  temperature: 295\n"), 295)
        self.assertEqual(audit.parse_battery_temp("temperature: 310\nBroken pipe\n"), 310)
        self.assertEqual(audit.parse_mem_available_kib("MemTotal: 12000000 kB\nMemAvailable: 5000000 kB\n"), 5000000)
        df_out = (
            "Filesystem     1K-blocks    Used Available Use% Mounted on\n"
            "/dev/block/dm-5 100000000 20000000 80000000 20% /data\n"
        )
        self.assertEqual(audit.parse_data_free_kib(df_out), 80000000)
        self.assertEqual(audit.parse_data_free_kib(df_out + "Broken pipe\n"), 80000000)

        for fn, bad in (
            (audit.parse_battery_temp, "Broken pipe\n"),
            (audit.parse_battery_temp, "temperature: pipe\n"),
            (audit.parse_mem_available_kib, "MemAvailable: oops kB\n"),
            (audit.parse_mem_available_kib, ""),
            (audit.parse_data_free_kib, "Filesystem 1K-blocks Used Available\nBroken pipe\n"),
            (audit.parse_data_free_kib, "/dev/block/dm-5 10 2 pipe 20% /data\n"),
        ):
            with self.subTest(fn=fn.__name__, bad=bad), self.assertRaises(RuntimeError):
                fn(bad)

    def test_check_safety_avoids_early_pipe_close_and_enforces_thresholds(self):
        seen_commands = []

        def make_sh(temp=280, mem=4_000_000, thermal="Thermal Status: 0", data_free=10_000_000):
            def fake_sh(cmd):
                seen_commands.append(cmd)
                if "battery" in cmd:
                    return f"  temperature: {temp}\n"
                if "meminfo" in cmd:
                    return f"MemAvailable: {mem} kB\n"
                if "thermalservice" in cmd:
                    return f"{thermal}\nBroken pipe\n"
                if "df -k /data" in cmd:
                    return f"FS 1K Used Avail Use% Mount\n/dev/x 100 10 {data_free} 10% /data\n"
                raise AssertionError(f"unexpected cmd: {cmd}")
            return fake_sh

        result = audit.check_safety(make_sh())
        self.assertEqual(result["thermal_status"], 0)
        self.assertEqual(result["battery_temp_tenth_c"], 280)
        self.assertTrue(all("grep -m1" not in cmd for cmd in seen_commands))

        for kwargs in (
            {"thermal": "Thermal Status: 1"},
            {"thermal": "Broken pipe"},
            {"temp": 400},
            {"mem": 2300 * 1024},
            {"data_free": 7 * 1024 * 1024 - 1},
        ):
            with self.subTest(kwargs=kwargs), self.assertRaises(RuntimeError):
                audit.check_safety(make_sh(**kwargs))

    def test_snapshot_redacts_serial_and_rejects_drift(self):
        with tempfile.TemporaryDirectory() as d:
            apk = Path(d) / "app.apk"
            apk.write_bytes(b"apk-bytes")
            apk_sha = hashlib.sha256(b"apk-bytes").hexdigest()
            fake_dev_token = "SYNTH" + "9988" + "ZZ"
            pkg = "io.github.nyzeep.orchestella.qa.w04"

            def fake_adb(*args):
                if args == ("devices",):
                    return (
                        "* daemon not running; starting now at tcp:5037\n"
                        "* daemon started successfully\n"
                        "List of devices attached\n"
                        f"{fake_dev_token}\tdevice\n"
                    )
                return ""

            def make_sh(pkgs=f"package:{pkg}", active_uml="", services="", dev_sha=apk_sha):
                def fake_sh(cmd):
                    if "pm list packages" in cmd:
                        return pkgs
                    if "pm list instrumentation" in cmd:
                        return ""
                    if "pidof" in cmd:
                        return active_uml
                    if "activity services" in cmd:
                        return services
                    if "ro.build.version.sdk" in cmd:
                        return "35"
                    if "ro.product.cpu.abi" in cmd:
                        return "arm64-v8a"
                    if "PAGE_SIZE" in cmd:
                        return "4096"
                    if "ro.kernel.qemu" in cmd:
                        return "0"
                    if "am get-current-user" in cmd:
                        return "0"
                    if cmd.startswith("pm path "):
                        return "package:/data/app/~~abc/pkg/base.apk"
                    if cmd.startswith("sha256sum "):
                        return f"{dev_sha}  /data/app/~~abc/pkg/base.apk"
                    if "battery" in cmd:
                        return "  temperature: 250\n"
                    if "meminfo" in cmd:
                        return "MemAvailable: 5000000 kB\n"
                    if "thermalservice" in cmd:
                        return "Thermal Status: 0\n"
                    if "df -k /data" in cmd:
                        return "FS 1K Used Avail Use% Mount\n/dev/x 100 10 9000000 10% /data\n"
                    if "wm user-rotation" in cmd:
                        return "free\n0\n1\n1.0\n60000"
                    if "mCurrentFocus" in cmd:
                        return "mCurrentFocus=launcher"
                    if "dumpsys power" in cmd:
                        return "  mWakefulness=Dozing\nBroken pipe\n"
                    raise AssertionError(f"unexpected sh cmd: {cmd}")
                return fake_sh

            def make_run_as(state="STOPPED", leftover=""):
                def fake_run_as(cmd, timeout=60):
                    if "find files shared_prefs" in cmd:
                        return f"{'a' * 64}  files/instances/i1.properties\n"
                    if cmd.startswith("cat "):
                        return f"state={state}\n"
                    if "cache/trial-" in cmd:
                        return leftover
                    raise AssertionError(f"unexpected run_as cmd: {cmd}")
                return fake_run_as

            snap = audit.snapshot(fake_adb, make_sh(), make_run_as(),
                                  package=pkg, apk_path=apk, expected_instances=1)
            encoded = json.dumps(snap)
            self.assertNotIn(fake_dev_token, encoded)
            self.assertEqual(snap["serial_sha256_12"],
                             hashlib.sha256(fake_dev_token.encode("utf8")).hexdigest()[:12])
            self.assertEqual(audit.compare_snapshots(snap, dict(snap)), [])
            self.assertIn("files_sha256_digest",
                          audit.compare_snapshots(snap, dict(snap, files_sha256_digest="0" * 64)))

            for kwargs in (
                {"pkgs": f"package:{pkg}\npackage:io.github.nyzeep.orchestella.extra"},
                {"active_uml": "1234"},
                {"services": "ServiceRecord{abc}"},
                {"dev_sha": "0" * 64},
            ):
                with self.subTest(kwargs=kwargs), self.assertRaises(RuntimeError):
                    audit.snapshot(fake_adb, make_sh(**kwargs), make_run_as(),
                                   package=pkg, apk_path=apk, expected_instances=1)
            with self.assertRaises(RuntimeError):
                audit.snapshot(fake_adb, make_sh(), make_run_as(state="RUNNING"),
                               package=pkg, apk_path=apk, expected_instances=1)
            with self.assertRaises(RuntimeError):
                audit.snapshot(fake_adb, make_sh(), make_run_as(leftover="cache/trial-deadbeef"),
                               package=pkg, apk_path=apk, expected_instances=1)
            with self.assertRaises(RuntimeError):
                audit.snapshot(fake_adb, make_sh(), make_run_as(),
                               package=pkg, apk_path=apk, expected_instances=2)

    def test_run_trial_always_releases_on_boot_error(self):
        class FakePhone:
            def __init__(self, adb, purpose, out_dir):
                self.leaf = "cache/trial-fixture"
                self.owned = False
                self.released = False

            def preflight(self, apk):
                return "/qa/lib/arm64/"

            def stage(self, trial_dir, record):
                self.owned = True

            def boot(self, base, spec, nonce, number, userspace):
                raise RuntimeError("boom")

            def release(self):
                self.released = True
                self.owned = False

        created = []

        def factory(*args):
            phone = FakePhone(*args)
            created.append(phone)
            return phone

        with tempfile.TemporaryDirectory() as d:
            out_dir = Path(d) / "out"
            out_dir.mkdir()
            with patch.object(audit.qa, "validate",
                              return_value=({"os": "nixos", "init": "systemd"}, {"image": "a" * 64})), \
                    patch.object(audit.qa, "passes", return_value=(1, 2, 3)):
                with self.assertRaisesRegex(RuntimeError, "boom"):
                    audit.run_trial("nixos", adb="fake", purpose="w04",
                                    apk_path=Path(d) / "a.apk", trial_dir=Path(d) / "trial",
                                    out_dir=out_dir, phone_factory=factory)
        self.assertEqual(len(created), 1)
        self.assertTrue(created[0].released)
        self.assertFalse(created[0].owned)


if __name__ == "__main__":
    unittest.main()
