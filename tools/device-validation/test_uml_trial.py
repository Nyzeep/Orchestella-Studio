# SPDX-License-Identifier: GPL-3.0-or-later
import gzip
import hashlib
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import run_uml_trial as runner

prepare = runner.preparation


class TrialTest(unittest.TestCase):
    def setUp(self):
        transport = patch.object(runner.Phone, "call", side_effect=AssertionError("unexpected transport"))
        transport.start()
        self.addCleanup(transport.stop)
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
                runner.Phone("no-device-transport", unsupported)

    def test_input_length_and_bytes_checked_before_preparation(self):
        f = self.path / "root"
        f.write_bytes(b"abc")
        meta = dict(size=3, sha256=hashlib.sha256(b"abc").hexdigest())
        prepare.check_source(f, meta)
        for data in (b"cba", b"", b"abc\x00"):
            f.write_bytes(data)
            with self.assertRaises(ValueError):
                prepare.check_source(f, meta)

    def test_void_uses_the_dated_release_and_recovery_is_explicit(self):
        spec = prepare.profiles()["void"]
        self.assertEqual("https://repo-default.voidlinux.org/live/20250202/"
                         "void-aarch64-musl-ROOTFS-20250202.tar.xz", spec["url"])
        self.assertEqual((1, 2), runner.passes(spec, False))
        with patch.object(prepare, "check_source"):
            for name, repo, agent in (("nixos", self.path, self.path),
                                      ("void", self.path, None), ("void", None, self.path)):
                with self.assertRaises(ValueError):
                    prepare.build(name, self.path, self.path / "result",
                                  void_repo=repo, void_agent=agent)
            self.assertFalse((self.path / "result").exists())

    def test_recovery_disk_is_bound_to_the_rebuilt_agent_and_source(self):
        import build_void_agent
        inputs = prepare.recovery_inputs()
        self.assertEqual(build_void_agent.AGENT_SHA256, inputs.get("agent"))
        self.assertEqual(runner.digest(build_void_agent.SOURCE), inputs.get("agent_source"))
        disk = self.path / "root.ext4.gz"
        disk.write_bytes(b"fixture")
        record = dict(profile="void", input=prepare.profiles()["void"]["sha256"], size=42,
                      image="a" * 64, gzip=runner.digest(disk),
                      probe=runner.digest(runner.SOURCE / "uml_trial_init.c"))
        for field in ("agent", "agent_source"):
            for change in (None, "0" * 64):
                stale = dict(inputs)
                if change is None:
                    del stale[field]
                else:
                    stale[field] = change
                (self.path / "trial.json").write_text(json.dumps(dict(record, void_recovery=stale)))
                with self.assertRaisesRegex(ValueError, "Rebuild"):
                    runner.validate(self.path)

    def test_void_fixture_only_publishes_the_bytes_that_were_verified(self):
        source, target = self.path / "source", self.path / "agent"
        source.write_bytes(b"fixture")
        expected = runner.digest(source)
        for digest, size in (("0" * 64, 7), (expected, 8)):
            with self.assertRaises(ValueError):
                prepare.copy_checked(source, target, digest, size)
            self.assertFalse(target.exists())
        prepare.copy_checked(source, target, expected, 7)
        source.write_bytes(b"changed")
        self.assertEqual(b"fixture", target.read_bytes())
        with self.assertRaises(FileExistsError):
            prepare.copy_checked(source, target, runner.digest(source), 7)

    def test_void_recovery_needs_three_boots_a_real_cut_and_agent_ack(self):
        spec = dict(prepare.profiles()["void"], recovery=True)
        rows = []
        for number, version in enumerate(("0.59.2_3", "0.60.7_1", "0.60.7_1"), 1):
            signed = "14196 http://127.0.0.1:19223 (RSA signed)\n"
            request = "OE_XBPS_GET libcrypto3-3.5.10_1.aarch64-musl.xbps "
            stage = (
                signed + "XBPS_SELF_UPDATE=approval_required\n"
                "ERROR: [trans] failed to download `libcrypto3-3.5.10_1' package from `http://127.0.0.1:19223': I/O error\n"
                "Transaction failed! see above for errors.\nXBPS_SELF_UPDATE=download_failed\nOE_XBPS_LISTEN\n"
                + request + "offset=0 end=32768\nOE_XBPS_CUT bytes=32768\nOE_XBPS_INTERRUPTED",
                signed + "libcrypto3-3.5.10_1: verifying RSA signature...\n"
                "libcrypto3-3.5.10_1: verifying RSA signature...\n"
                "musl-1.2.6_2: updated successfully.\nlibcrypto3-3.5.10_1: updated successfully.\n"
                "libssl3-3.5.10_1: updated successfully.\nlibxbps-0.60.7_1: updated successfully.\n"
                "xbps-0.60.7_1: updated successfully.\nXBPS_SELF_UPDATE=xbps-0.60.7_1\n"
                "tree-2.3.2_1: installed successfully.\nOE_XBPS_LISTEN\n"
                + request + "offset=32768 end=2514068\nOE_XBPS_RETRIED offset=32768",
                "",
            )[number - 1]
            output = (f"OE_VOID_BOOT pass={number} id=void arch=aarch64 pid1=runit online=0\n"
                      "OE_TRIAL_GUEST id=void version=rolling init=runit arch=aarch64 uid=1101 euid=1101 "
                      "online=0 affinity=0 page_bytes=16384 total_kib=1450000 available_kib=590120\n"
                      f"{stage}\nOE_VOID_RECOVERY nonce={self.nonce} pass={number} "
                      f"boot={number:032x} uid=1101 xbps=xbps-{version}\n"
                      "ORCHESTELLA/READY 1\nORCHESTELLA/OK power\n"
                      "- runit: enter stage: /etc/runit/3\n- runit: leave stage: /etc/runit/3\n"
                      "- runit: power off...\n"
                      "[   78.420000] reboot: Power down\n")
            self.assertTrue(runner.check_output(output, spec, self.nonce, number, False))
            for item in (*stage.splitlines(), *output.splitlines()[:2]):
                late = output.replace(item + "\n", "", 1) + item + "\n"
                with self.subTest(number=number, late=item):
                    self.assertFalse(runner.check_output(late, spec, self.nonce, number, False))
                    self.assertIsNone(runner.recovery_receipt(late, self.nonce, number))
            for extra in ("ERROR: Transaction failed!", "Transaction failed! see above for errors.",
                          "ORCHESTELLA/OK other", "OE_VOID_BOOT pid1=other", "OE_NIXOS_BOOT bad",
                          "OE_XBPS_RETRIED offset=0", "XBPS_SELF_UPDATE=bad"):
                for malformed in (extra + "\n" + output, output + "OE_UML_EXIT status=0\n" + extra):
                    with self.subTest(number=number, extra=extra):
                        self.assertFalse(runner.check_output(malformed, spec, self.nonce, number, False))
            if number == 2:
                updated = "xbps-0.60.7_1: updated successfully.\n"
                self.assertFalse(runner.check_output(updated + output.replace(updated, ""),
                                                     spec, self.nonce, number, False))
            if number == 3:
                self.assertEqual("package_transaction_interrupted",
                                 runner.classify_void_interruption("ERROR: Transaction failed!\n" + output))
            for key in ("uid=1101", "OK power", self.nonce, version, "reboot: Power down",
                        "version=rolling", "pid1=runit", "enter stage", "leave stage", *stage.splitlines()):
                self.assertFalse(runner.check_output(output.replace(key, "x"), spec, self.nonce, number, False))
            for affinity in ("online=0-1 affinity=0", "online=0 affinity=1", "online=0-3 affinity=2"):
                self.assertFalse(runner.check_output(
                    output.replace("online=0 affinity=0", affinity), spec, self.nonce, number, False))
            if stage:
                self.assertFalse(runner.check_output(output.replace(stage, ""), spec, self.nonce, number, False))
            if number == 2:
                self.assertFalse(runner.check_output(output.replace("offset=32768", "offset=0", 1),
                                                     spec, self.nonce, number, False))
                self.assertFalse(runner.check_output("ERROR: Transaction failed!\nxbps: unpacking ...\n" + output,
                                                     spec, self.nonce, number, False))
            rows.append(dict(passed=True, boot=number, returncode=0,
                             recovery=runner.recovery_receipt(output, self.nonce, number)))
        self.assertFalse(runner.complete(spec, rows[:2], False))
        self.assertTrue(runner.complete(spec, rows, False))
        with patch.dict(rows[1]["recovery"], resumed_at=0):
            self.assertFalse(runner.complete(spec, rows, False))
        with patch.dict(rows[1], returncode=1):
            self.assertFalse(runner.complete(spec, rows, False))
        rows[2]["recovery"] = rows[1]["recovery"]
        self.assertFalse(runner.complete(spec, rows, False))

    def test_void_distinguishes_download_cut_from_package_transaction_failure(self):
        approval = "XBPS_SELF_UPDATE=approval_required\n"
        self.assertEqual("approval_required", runner.classify_void_interruption(approval))
        download_cut = (
            "XBPS_SELF_UPDATE=approval_required\n"
            "ERROR: [trans] failed to download `libcrypto3-3.5.10_1': I/O error\n"
            "XBPS_SELF_UPDATE=download_failed\n"
            "OE_XBPS_CUT bytes=32768\n"
            "OE_XBPS_INTERRUPTED\n"
        )
        self.assertEqual("download_interrupted", runner.classify_void_interruption(download_cut))
        self.assertEqual("package_transaction_interrupted",
                         runner.classify_void_interruption(download_cut + "ERROR: Transaction failed!\n"))
        txn_failure = (
            "xbps-0.60.7_1: unpacking ...\n"
            "ERROR: [trans] failed to unpack `xbps-0.60.7_1': No space left on device\n"
            "Transaction failed! see above for errors.\n"
        )
        self.assertEqual("package_transaction_interrupted", runner.classify_void_interruption(txn_failure))
        # Even if a bogus cut marker appears after unpacking, pass 1 must fail closed.
        poisoned_pass1 = (
            "OE_TRIAL_GUEST id=void version=rolling init=runit arch=aarch64 uid=1101 euid=1101 "
            "online=0 affinity=0 page_bytes=16384 total_kib=1450000 available_kib=590120\n"
            "musl-1.2.6_2: unpacking ...\n"
            "OE_XBPS_INTERRUPTED\n"
            f"OE_VOID_RECOVERY nonce={self.nonce} pass=1 boot={'1' * 32} uid=1101 xbps=xbps-0.59.2_3\n"
            "ORCHESTELLA/READY 1\nORCHESTELLA/OK power\n"
            "[   78.420000] reboot: Power down\n"
        )
        self.assertEqual("package_transaction_interrupted", runner.classify_void_interruption(poisoned_pass1))
        self.assertIsNone(runner.recovery_receipt(poisoned_pass1, self.nonce, 1))
        retried = (
            "OE_XBPS_RETRIED offset=32768\n"
            "xbps-0.60.7_1: unpacking ...\n"
            "xbps-0.60.7_1: updated successfully.\n"
            f"OE_VOID_RECOVERY nonce={self.nonce} pass=2 boot={'2' * 32} uid=1101 xbps=xbps-0.60.7_1\n"
        )
        self.assertEqual("completed_after_retry", runner.classify_void_interruption(retried))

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
        phone = runner.Phone("no-device-transport", "w04")
        marker = "OE_TRIAL_RESULT id=ubuntu init=systemd mode=native pass=1 tools=1 disk=1 nonce=" + self.nonce
        with patch.object(phone, "idle") as idle, patch.object(phone, "private", return_value=marker) as call:
            self.assertTrue(phone.boot("/qa/", self.ubuntu, self.nonce, 1, False)["passed"])
        self.assertEqual(idle.call_count, 2)
        command = call.call_args.args[0]
        for option in ("console=tty0", "con0=fd:0,fd:1", "ncpus=1", "systemd.unit=oe-trial.service"):
            self.assertIn(option, command.split())
        self.assertTrue(command.endswith("< /dev/null"))

    def test_stage_collision_never_releases_an_unowned_directory(self):
        phone = runner.Phone("no-device-transport", "w04")
        with patch.object(phone, "private", side_effect=RuntimeError("exists")) as call:
            with self.assertRaises(RuntimeError):
                phone.stage(self.path, {})
            phone.release()
        self.assertEqual(1, call.call_count)
        self.assertNotIn("rm ", call.call_args.args[0])

    @unittest.skipUnless(os.name == "posix", "requires POSIX shell permissions")
    def test_archive_is_private_before_the_separate_transfer_process_starts(self):
        phone = runner.Phone("no-device-transport", "w04")
        (self.path / "cache").mkdir()
        packed = self.path / "root.ext4.gz"
        raw = b"isolated test data"
        packed.write_bytes(gzip.compress(raw))
        record = dict(size=len(raw), image=hashlib.sha256(raw).hexdigest(), gzip=runner.digest(packed))
        local_run = runner.sp.run

        def shell(script, timeout=30):
            return local_run(["sh", "-c", script], cwd=self.path, timeout=timeout, check=True,
                             capture_output=True, text=True).stdout.strip()

        def transfer(args, *, stdin, **kwargs):
            archive = self.path / phone.leaf / "disk.gz"
            self.assertIn("of=" + phone.leaf + "/disk.gz", args)
            self.assertTrue(archive.is_file())
            self.assertEqual(archive.stat().st_mode & 0o777, 0o600)
            archive.write_bytes(stdin.read())

        with patch.object(phone, "private", side_effect=shell), patch.object(runner.sp, "run", side_effect=transfer):
            phone.stage(self.path, record)
        for name in ("disk.gz", "disk"):
            self.assertEqual((self.path / phone.leaf / name).stat().st_mode & 0o777, 0o600)

        phone = runner.Phone("no-device-transport", "w04")

        def changed_mode(*args, **kwargs):
            transfer(*args, **kwargs)
            (self.path / phone.leaf / "disk.gz").chmod(0o644)

        with patch.object(phone, "private", side_effect=shell), patch.object(runner.sp, "run", side_effect=changed_mode):
            with self.assertRaisesRegex(RuntimeError, "archive permissions"):
                phone.stage(self.path, record)
        self.assertFalse((self.path / phone.leaf / "disk").exists())

    def test_android_and_offline_require_the_same_pinned_full_profile(self):
        for name in ("kernel", "stub"):
            with self.assertRaises(ValueError):
                runner.verify_full_payload(name, "0" * 64)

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

    def test_parse_timing_splits_boot_probe_sync_and_shutdown(self):
        chimera = prepare.profiles()["chimera"]
        line = ("OE_TRIAL_TIMING id=chimera init=dinit mode=native pass=1 "
                "start_ms=4200 tools_ms=4550 disk_ms=4610 sync_ms=4750")
        parsed = runner.parse_timing("boot\r\n" + line + "\r\n", chimera, 1, False, 76.891)
        self.assertEqual(parsed, {
            "start_ms": 4200,
            "tools_ms": 4550,
            "disk_ms": 4610,
            "sync_ms": 4750,
            "userspace_check_ms": 350,
            "persistence_ms": 60,
            "sync_wait_ms": 140,
            "estimated_shutdown_s": 72.141,
        })
        # Reject duplicate, mismatched mode/pass, negative or non-monotonic timestamps.
        self.assertIsNone(runner.parse_timing(line + "\n" + line, chimera, 1, False, 76.891))
        self.assertIsNone(runner.parse_timing(line, chimera, 2, False, 76.891))
        self.assertIsNone(runner.parse_timing(line, chimera, 1, True, 76.891))
        self.assertIsNone(runner.parse_timing(
            line.replace("start_ms=4200", "start_ms=-1"), chimera, 1, False, 76.891))
        self.assertIsNone(runner.parse_timing(
            line.replace("disk_ms=4610", "disk_ms=4500"), chimera, 1, False, 76.891))
        # Do not fabricate 0.0 when host elapsed time is shorter than guest monotonic sync_ms.
        self.assertIsNone(runner.parse_timing(line, chimera, 1, False, 2.0)["estimated_shutdown_s"])
        # Missing timing line stays backward-compatible (returns None).
        self.assertIsNone(runner.parse_timing("OE_TRIAL_RESULT ...", chimera, 1, False, 10.0))

    def test_extract_diagnostics_and_boot_carries_timing(self):
        chimera = prepare.profiles()["chimera"]
        output = (
            "stage-2-init: line 114: /dev/fd/63: No such file or directory\n"
            "sysctl: cannot stat /proc/sys/kernel/kexec_load_disabled: No such file\n"
            "sysctl: cannot stat /proc/sys/kernel/yama/ptrace_scope: No such file\n"
            "sysctl: cannot stat /proc/sys/kernel/perf_event_paranoid: No such file\n"
            "dinit: service chrony timed out\n"
            "OE_TRIAL_START id=chimera init=dinit pass=1\n"
            f"OE_TRIAL_RESULT id=chimera init=dinit mode=native pass=1 tools=1 disk=1 nonce={self.nonce}\n"
            "OE_TRIAL_TIMING id=chimera init=dinit mode=native pass=1 "
            "start_ms=100 tools_ms=200 disk_ms=250 sync_ms=300\n"
        )
        self.assertEqual(runner.extract_diagnostics(output), [
            "missing_dev_fd",
            "missing_kexec_sysctl",
            "missing_yama_sysctl",
            "missing_perf_sysctl",
            "service_timed_out",
            "stage2_init",
        ])
        phone = runner.Phone("no-device-transport", "w04")
        with patch.object(phone, "idle"), patch.object(phone, "private", return_value=output):
            obs = phone.boot("/qa/", chimera, self.nonce, 1, False)
        self.assertTrue(obs["passed"])
        self.assertEqual(obs["timing"]["userspace_check_ms"], 100)
        self.assertEqual(obs["timing"]["persistence_ms"], 50)
        self.assertEqual(obs["timing"]["sync_wait_ms"], 50)
        self.assertIn("missing_dev_fd", obs["diagnostics"])
        self.assertIn("service_timed_out", obs["diagnostics"])

    def test_nixos_commands_validates_store_init_closure_path(self):
        root = self.path / "nixos"
        (root / "sbin").mkdir(parents=True)
        store_init = "/nix/store/" + ("a" * 32) + "-nixos-system-nixos-lxc-26.11/init"
        try:
            (root / "sbin/init").symlink_to(store_init)
        except OSError:
            self.skipTest("no permission to create a test symlink")
        search, release = prepare.commands(root, "nixos")
        base = store_init.rsplit("/", 1)[0]
        self.assertEqual(search, base + "/sw/bin:/run/current-system/sw/bin:/bin")
        self.assertEqual(release, base + "/etc/os-release")
        (root / "sbin/init").unlink()
        (root / "sbin/init").symlink_to("/bin/sh")
        with self.assertRaises(ValueError):
            prepare.commands(root, "nixos")


if __name__ == "__main__":
    unittest.main()
