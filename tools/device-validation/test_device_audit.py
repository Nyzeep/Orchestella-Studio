# SPDX-License-Identifier: GPL-3.0-or-later
"""Unit tests for device_audit.py (no ADB device required)."""
import hashlib
import io
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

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

            def fake_adb(adb, *args):
                if args == ("devices", "-l"):
                    return (
                        "* daemon not running; starting now at tcp:5037\n"
                        "* daemon started successfully\n"
                        "List of devices attached\n"
                        f"{fake_dev_token}\tdevice usb:1-1 transport_id:42\n"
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
                    if "find files shared_prefs no_backup" in cmd:
                        return f"{'a' * 64}  files/instances/i1.properties\n"
                    if cmd.startswith("cat "):
                        return f"state={state}\n"
                    if "cache/trial-" in cmd:
                        return leftover
                    raise AssertionError(f"unexpected run_as cmd: {cmd}")
                return fake_run_as

            def take(sh, private, count=1):
                with patch.object(audit, "adb_cmd", side_effect=fake_adb):
                    phone = audit.LoggedPhone("no-device-transport", "w04")
                    self.assertEqual(phone.target, ("-t", "42"))
                    phone.shell = sh
                    phone.private = private
                    phone.call = Mock(return_value="")
                    return audit.snapshot(phone, apk_path=apk, expected_instances=count)

            snap = take(make_sh(), make_run_as())
            encoded = json.dumps(snap)
            self.assertNotIn(fake_dev_token, encoded)
            self.assertNotIn(hashlib.sha256(fake_dev_token.encode()).hexdigest()[:12], encoded)
            self.assertNotIn("serial", encoded)
            self.assertEqual(snap["device_alias"], audit.DEVICE_ALIAS)
            self.assertEqual(audit.compare_snapshots(snap, dict(snap)), [])
            self.assertIn("device_alias", audit.compare_snapshots(snap, dict(snap, device_alias="other")))
            self.assertIn("files_sha256_digest",
                          audit.compare_snapshots(snap, dict(snap, files_sha256_digest="0" * 64)))
            out = Path(d) / "out"
            argv = ["audit", "before", "--out-dir", str(out), "--apk", str(apk)]
            with patch.object(audit.sys, "argv", argv), patch.object(audit, "LoggedPhone"), \
                    patch.object(audit, "snapshot", return_value=snap), \
                    patch("sys.stdout", new_callable=io.StringIO) as printed:
                audit.main()
                for text in (printed.getvalue(), (out / "before.json").read_text(encoding="utf8")):
                    self.assertNotIn(fake_dev_token, text)
                    self.assertNotIn(hashlib.sha256(fake_dev_token.encode()).hexdigest()[:12], text)
                with self.assertRaisesRegex(RuntimeError, "already exists"):
                    audit.main()

            # A changed preference belongs to the user. Preserve both receipts,
            # block the handoff and never attempt to restore settings from before.
            changed = dict(snap, settings="free\n0\n1\n1.25\n60000")
            argv[1] = "after"
            with patch.object(audit.sys, "argv", argv), patch.object(audit, "LoggedPhone") as phone, \
                    patch.object(audit, "snapshot", return_value=changed), \
                    patch("sys.stdout", new_callable=io.StringIO) as printed:
                with self.assertRaisesRegex(RuntimeError, "settings"):
                    audit.main()
                self.assertNotIn("AFTER_MATCHES_BEFORE=True", printed.getvalue())
                self.assertEqual(phone.return_value.method_calls, [])
                self.assertEqual(json.loads((out / "before.json").read_text(encoding="utf8")), snap)
                self.assertEqual(json.loads((out / "after.json").read_text(encoding="utf8")), changed)
            for incomplete in ("", None, "  ", "free\n0\n1\n1.0", "free\n0\n1\n\n60000"):
                invalid = dict(snap, settings=incomplete)
                self.assertIn("settings", audit.compare_snapshots(invalid, invalid))
            del invalid["settings"]
            self.assertIn("settings", audit.compare_snapshots(invalid, invalid))

            for kwargs in (
                {"pkgs": f"package:{pkg}\npackage:io.github.nyzeep.orchestella.extra"},
                {"active_uml": "1234"},
                {"services": "ServiceRecord{abc}"},
                {"dev_sha": "0" * 64},
            ):
                with self.subTest(kwargs=kwargs), self.assertRaises(RuntimeError):
                    take(make_sh(**kwargs), make_run_as())
            with self.assertRaises(RuntimeError):
                take(make_sh(), make_run_as(state="RUNNING"))
            with self.assertRaises(RuntimeError):
                take(make_sh(), make_run_as(leftover="cache/trial-deadbeef"))
            with self.assertRaises(RuntimeError):
                take(make_sh(), make_run_as(), 2)

    def test_transport_change_is_rejected_without_disclosing_identifiers(self):
        first = "fixtureA device transport_id:4"
        for second in ("fixtureB device transport_id:4", "fixtureA device transport_id:5",
                       "fixtureA unauthorized", first + "\n" + first, "", "fixtureA device"):
            with self.subTest(second=second), patch.object(audit, "adb_cmd", side_effect=[first, second]):
                phone = audit.LoggedPhone("no-device-transport", "w04")
                with self.assertRaises(RuntimeError) as err:
                    phone.check_identity()
                self.assertNotIn("fixture", str(err.exception))

    def test_rejects_repository_and_redirected_output_before_device_or_creation(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            checkout = root / "tree"
            checkout.mkdir()
            (checkout / ".git").write_text("gitdir: ../metadata")
            for folder in (checkout, audit.REPO, audit.HERE, checkout / ".git"):
                out = folder / "missing" / "child"
                with self.subTest(folder=folder), patch.object(audit, "adb_cmd") as call, \
                        patch.object(audit.sys, "argv", ["audit", "before", "--out-dir", str(out),
                                                         "--apk", "unused"]), self.assertRaises(RuntimeError):
                    audit.main()
                call.assert_not_called()
                self.assertFalse(out.parent.exists())
            outside = root / "external"
            outside.mkdir()
            sentinel = outside / "before.json"
            sentinel.write_bytes(b"unchanged")
            with self.assertRaises(FileExistsError):
                audit.write_new(sentinel, {})
            self.assertEqual(sentinel.read_bytes(), b"unchanged")
            link = root / "link"
            try:
                link.symlink_to(checkout, target_is_directory=True)
            except OSError:
                self.skipTest("Cannot create a directory link")
            with self.assertRaises(RuntimeError):
                audit.external_directory(link / "child")
            self.assertFalse((checkout / "child").exists())
            link.unlink()
            link.symlink_to(outside, target_is_directory=True)
            with self.assertRaises(RuntimeError):
                audit.write_new(link / "result.json", {})
            self.assertFalse((outside / "result.json").exists())

    def trial(self, profile):
        spec = audit.qa.preparation.profiles()[profile]
        record = dict(profile=profile, input=spec["sha256"], size=2304 * 1024**2,
                      image="a" * 64, gzip="b" * 64, probe="c" * 64)
        if profile == "void":
            spec = dict(spec, recovery=True)
            record.update(size=768 * 1024**2, void_recovery=audit.qa.preparation.recovery_inputs())
        else:
            record.update(signer=spec["trust"], nixos=audit.qa.preparation.nixos_inputs())
        return spec, record

    def test_audit_action_profile_version_and_recovery_must_agree_before_staging(self):
        with tempfile.TemporaryDirectory() as d:
            for profile, other in (("void", "nixos"), ("nixos", "void")):
                spec, record = self.trial(profile)
                audit.qa.verify_audit_profile(profile, spec, record)
                for action, active, data in (
                    (other, spec, record), (profile, dict(spec, os=other), record),
                    (profile, spec, dict(record, profile=other)), (profile, dict(spec, init="other"), record),
                    (profile, spec, dict(record, input="a" * 64)), (profile, spec, dict(record, size=42)),
                    (profile, dict(spec, recovery=profile != "void"), record),
                    (profile, dict(spec, url="wrong-release"), record),
                    (profile, spec, dict(record, void_recovery={})),
                    (profile, spec, {k: v for k, v in record.items() if k not in ("void_recovery", "signer")}),
                ):
                    factory = Mock()
                    with self.subTest(profile=profile, action=action), \
                            patch.object(audit.qa, "validate", return_value=(active, data)), \
                            self.assertRaises(ValueError):
                        audit.run_trial(action, adb="no-device-transport", purpose="w04", apk_path="unused",
                                        trial_dir=d, out_dir=Path(d) / "out", phone_factory=factory)
                    factory.assert_not_called()
                    self.assertFalse((Path(d) / "out").exists())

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
            with patch.object(audit.qa, "validate", return_value=self.trial("nixos")), \
                    patch.object(audit, "check_cold_host"), \
                    patch.object(audit.qa, "passes", return_value=(1, 2, 3)):
                with self.assertRaisesRegex(RuntimeError, "boom"):
                    audit.run_trial("nixos", adb="fake", purpose="w04",
                                    apk_path=Path(d) / "a.apk", trial_dir=Path(d) / "trial",
                                    out_dir=out_dir, phone_factory=factory)
        self.assertEqual(len(created), 1)
        self.assertTrue(created[0].released)
        self.assertFalse(created[0].owned)

    def test_nixos_third_boot_only_from_separate_verified_restore(self):
        spec, record = self.trial("nixos")
        for failure in ("", "space", "missing", "collision", "stage"):
            with self.subTest(failure=failure), tempfile.TemporaryDirectory() as d, \
                    patch.object(audit.qa, "validate", return_value=(spec, record)), \
                    patch.object(audit, "check_cold_host"), \
                    patch.object(audit.qa, "complete", return_value=True), patch("sys.stdout", new=io.StringIO()):
                root = Path(d)
                first, second = Mock(), Mock()
                for n, phone in enumerate((first, second)):
                    phone.leaf = "cache/trial-" + str(0 if failure == "collision" else n)
                    phone.target = ("-t", "3")
                    phone.owned = False
                    phone.preflight.return_value = "/qa/lib/"
                    phone.boot.return_value = {"passed": True}
                backup = dict(image="d" * 64, gzip="e" * 64, size=record["size"])
                first.cold_backup.return_value = (root / "cold", backup)
                if failure in ("space", "missing"):
                    first.cold_backup.side_effect = OSError(28, "insufficient") if failure == "space" else ValueError()
                if failure == "stage":
                    second.stage.side_effect = ValueError("digest mismatch")
                factory = Mock(side_effect=[first, second])
                args = dict(adb="no-device-transport", purpose="w04", apk_path="unused",
                            trial_dir=root, out_dir=root, phone_factory=factory)
                if failure:
                    with self.assertRaises((RuntimeError, ValueError, OSError)):
                        audit.run_trial("nixos", **args)
                    second.boot.assert_not_called()
                else:
                    self.assertTrue(audit.run_trial("nixos", **args))
                    second.stage.assert_called_once_with(root / "cold", backup)
                    self.assertEqual(second.boot.call_args.args[3], 3)
                    self.assertEqual(first.boot.call_args.args[2], second.boot.call_args.args[2])
                first.cold_backup.assert_called_once_with(record["size"])
                self.assertEqual([item.args[3] for item in first.boot.call_args_list], [1, 2])
                first.release.assert_called_once()
                if factory.call_count == 2:
                    second.release.assert_called_once()

    def test_cold_backup_rejects_low_space_before_copy(self):
        with tempfile.TemporaryDirectory() as d, patch.object(audit, "online_transport", return_value=("fixture", "4")):
            phone = audit.LoggedPhone("no-device-transport", "w04", d)
            phone.owned = True
            phone.boot_seq = 2
            with patch.object(phone, "idle"), patch.object(audit, "check_safety"), \
                    patch.object(audit.shutil, "which", return_value="fixture"), \
                    patch.object(audit.qa.nixos, "require_disk_headroom", side_effect=OSError(28, "insufficient")), \
                    patch.object(audit.sp, "run") as run, self.assertRaises(OSError):
                phone.cold_backup(2304 * 1024**2)
            run.assert_not_called()
            self.assertEqual(list(Path(d).iterdir()), [])

    def test_missing_host_tool_or_space_prevents_any_phone_access(self):
        with tempfile.TemporaryDirectory() as d, patch.object(audit.qa, "validate", return_value=self.trial("nixos")):
            factory = Mock()
            for attempt, tool in enumerate((None, "fixture"), 1):
                with patch.object(audit.shutil, "which", return_value=tool), \
                        patch.object(audit.qa.nixos, "require_disk_headroom", side_effect=OSError(28, "no space")), \
                        self.assertRaises(RuntimeError if tool is None else OSError):
                    audit.run_trial("nixos", adb="no-device-transport", purpose="w04", apk_path="unused",
                                    trial_dir=d, out_dir=d, attempt=attempt, phone_factory=factory)
                factory.assert_not_called()


if __name__ == "__main__":
    unittest.main()
