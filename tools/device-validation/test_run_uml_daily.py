"""Offline coverage for the guest-only daily project. Never contacts a device."""
import json
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import Mock, patch

import uml_daily as daily
import uml_daily_host as host


class MeasurementTest(unittest.TestCase):
    def test_event_and_gap_use_http_completion_before_memory_sampling(self):
        clock = Mock()
        clock.monotonic.return_value = 100
        received = threading.Event()
        report = {"guest": {"memAvailableKiB": 100}}

        def request(*_):
            clock.monotonic.return_value = 100.125
            return 0

        def slow_memory_read():
            clock.monotonic.return_value = 100.175
            return {"memAvailableKiB": 99}

        with patch.object(daily, "time", clock), patch.object(daily, "request", request), \
                patch.object(daily, "memory", slow_memory_read), \
                patch("builtins.print", side_effect=lambda *a, **kw: received.set()) as emit:
            with daily.monitor(1, "fixture", report, events=True):
                self.assertTrue(received.wait(5))
        self.assertEqual(report["health"]["maxGapMs"], 125)
        self.assertEqual(json.loads(emit.call_args.args[0])["elapsedMs"], 125)

    def test_thermal_status_requires_a_real_sample_and_is_not_battery_temperature(self):
        shell = Mock(return_value="154.72 600.00\n4096\n  Thermal Status: 2\n"
                                  "  temperature: 365\nMemAvailable: 10000 kB\n")
        sample = host.android_sample(shell)
        self.assertEqual(sample, dict(uptimeMs=154720, hostPageBytes=4096,
                                      thermalStatus=2, batteryDeciC=365, memAvailableKiB=10000))
        for invalid in ("", "Thermal Status: 2\n", shell.return_value.replace("Status: 2", "Status: 8"),
                        shell.return_value.replace("Thermal Status: 2", "unknown")):
            with self.subTest(value=invalid), self.assertRaises(ValueError):
                host.android_sample(Mock(return_value=invalid))

    def test_observer_rejects_decreasing_uptime_and_page_changes(self):
        start = dict(uptimeMs=150, hostPageBytes=4096, thermalStatus=0, batteryDeciC=321,
                     memAvailableKiB=6000)
        end = dict(start, uptimeMs=6000, thermalStatus=2, memAvailableKiB=3000)
        self.assertEqual(host.host_summary([start, end])["maxSampleGapMs"], 5850)
        self.assertEqual(host.host_summary([start, end])["peakThermalStatus"], 2)
        self.assertEqual(host.host_summary([start, end])["minAvailableKiB"], 3000)
        for rows in ([], [start], [end, start], [start, dict(end, hostPageBytes=16384)]):
            with self.assertRaises(ValueError):
                host.host_summary(rows)

    def test_online_list_includes_actual_ids_and_rejects_bad_ranges(self):
        self.assertEqual(daily.cpu_ids("0-1,4,6-7"), [0, 1, 4, 6, 7])
        for value in ("", "2-1", "1,1", "-1", "2,3-", "0-9999999999"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                daily.cpu_ids(value)

    def test_requested_cpus_must_match_cmdline_online_sysconf_and_affinity(self):
        good = dict(standalone=True, ncpus=2, online=[0, 1], onlineVcpus=2, sysconfVcpus=2, affinity=[0, 1])
        daily.check_cpus(good, 2)
        # Full UML can consume ncpus before exposing /proc/cmdline to userspace.
        daily.check_cpus(dict(good, ncpus=None), 2)
        with self.assertRaises(daily.Failure):
            daily.check_cpus(dict(good, ncpus=None, standalone=False), 2)
        for key, bad in (("ncpus", 4), ("onlineVcpus", 4),
                         ("sysconfVcpus", 1), ("affinity", [1]), ("affinity", [0, 3])):
            with self.subTest(key=key), self.assertRaises(daily.Failure):
                daily.check_cpus({**good, key: bad}, 2)

    def test_max_gap_includes_start_failures_and_tail(self):
        samples = daily.Samples(10)
        for at, ok in [(11, False), (13, True), (14, False), (17, True), (20, False)]:
            samples.add(at, ok)
        result = samples.report(23)
        self.assertEqual(result["maxGapMs"], 6000)
        self.assertEqual(result["errorRate"], 0.6)
        self.assertEqual(result["attempts"], 5)
        self.assertEqual(result["successes"], 2)
        self.assertEqual(samples.report(20)["maxGapMs"], 4000)

    def test_missing_samples_are_not_a_success(self):
        samples = daily.Samples(0)
        self.assertIsNone(samples.report(8)["errorRate"])
        samples.add(2, False)
        self.assertEqual(samples.report(8)["errorRate"], 1.0)
        self.assertEqual(samples.report(8)["maxGapMs"], 8000)


LINUX = sys.platform == "linux"
TOOLS = all(shutil.which(t) for t in ("cc", "git", "cmake", "ninja"))


@unittest.skipUnless(LINUX, "Linux guest interfaces required")
class ProjectTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name) / "fresh workspace"

    def cli(self, *args, ok=True):
        cmd = [sys.executable, "-B", str(Path(daily.__file__)), *map(str, args)]
        p = subprocess.run(cmd, capture_output=True, text=True, timeout=240)
        self.assertEqual(p.returncode, 0 if ok else 1, (p.stdout, p.stderr))
        receipt = json.loads(p.stdout)
        self.assertEqual(receipt["status"], "passed" if ok else "failed")
        return receipt

    def test_guest_probe_does_not_infer_cpu_count_from_build_jobs(self):
        here = self.cli("probe")
        self.assertEqual(here["uid"], os.getuid())
        self.assertEqual(here["euid"], os.geteuid())
        self.assertEqual(here["affinity"], sorted(os.sched_getaffinity(0)))
        self.assertEqual(here["onlineVcpus"], len(here["online"]))
        self.assertGreater(here["memTotalKiB"], 0)
        self.assertIn("pid1", here)
        self.assertNotIn("boot_id", json.dumps(here))

    def test_does_not_adopt_an_existing_directory_or_partial_run(self):
        self.root.mkdir()
        marker = self.root / "keep"
        marker.write_bytes(b"sentinel")
        self.cli("run", self.root, ok=False)
        self.cli("resume", self.root, "--seal", "0" * 64, ok=False)
        self.assertEqual(list(self.root.iterdir()), [marker])
        self.assertEqual(marker.read_bytes(), b"sentinel")

    def test_observer_stop_refuses_to_start_new_work(self):
        stop = self.root.parent / "stop"
        stop.touch()
        result = self.cli("run", self.root, "--stop-file", stop, ok=False)
        self.assertEqual(result["failure"], "stop_requested")
        self.assertFalse(self.root.exists())

    @unittest.skipUnless(TOOLS, "build tools required")
    def test_edit_in_same_filesystem_tick_still_rebuilds(self):
        daily.setup(self.root, {})
        write = Path.write_text

        def same_tick(path, data):
            n = write(path, data)
            obj = self.root / "build/CMakeFiles/orders.dir/price.c.o"
            stamp = obj.stat().st_mtime_ns
            os.utime(path, ns=(stamp, stamp))
            return n

        result = {}
        with patch.object(Path, "write_text", same_tick):
            daily.build_round(self.root, 4, result)
        self.assertEqual(result["incrementalObjects"], ["price.c.o"])

    @unittest.skipUnless(TOOLS, "build tools required")
    def test_build_failure_still_accounts_for_the_unobserved_tail(self):
        def fail_build(root, jobs, result):
            result["incrementalObjects"] = ["price.c.o", "order.c.o"]
            time.sleep(0.02)
            raise daily.Failure("incremental_rebuild")

        with patch.object(daily, "build_round", side_effect=fail_build), \
                patch.object(sys, "argv", ["daily", "run", str(self.root)]), \
                patch("builtins.print") as output:
            self.assertEqual(daily.main(), 1)
        report = json.loads(output.call_args.args[0])
        self.assertEqual(report["writes"]["attempts"], 0)
        self.assertTrue(report["listenerClosed"])
        self.assertEqual(report["failedBuild"], dict(round=1, incrementalObjects=["price.c.o", "order.c.o"]))
        self.assertIsNone(report["writes"]["errorRate"])
        self.assertGreaterEqual(report["writes"]["maxGapMs"], 20)
        self.assertFalse((self.root / "receipt.json").exists())

    @unittest.skipUnless(TOOLS, "build tools required")
    def test_failed_final_cpu_check_cannot_leave_a_valid_receipt(self):
        guest = daily.probe()
        pair = dict(guest, online=[0, 1], onlineVcpus=2, sysconfVcpus=2, affinity=[0, 1], ncpus=2)
        with patch.object(daily, "probe", side_effect=[pair, dict(pair, ncpus=4)]), \
                patch.object(sys, "argv", ["daily", "run", str(self.root), "--rounds", "1",
                                          "--expect-vcpus", "2"]), patch("builtins.print") as output:
            self.assertEqual(daily.main(), 1)
        report = json.loads(output.call_args.args[0])
        self.assertEqual(report["failure"], "cpu_mismatch")
        self.assertNotIn("seal", report)
        self.assertFalse((self.root / "receipt.json").exists())

    @unittest.skipUnless(TOOLS, "Git, CMake, Ninja and a C compiler required")
    def test_real_project_restart_replay_and_corruption(self):
        # Pass the point where Ninja 1.11 used to compact the log mid-build.
        report = self.cli("run", self.root, "--jobs", 2, "--rounds", 16)
        self.assertEqual(report["rounds"], 16)
        self.assertEqual(report["health"]["errorRate"], 0)
        self.assertEqual(report["writes"]["successes"], report["rounds"])
        self.assertEqual(report["writes"]["errorRate"], 0)
        self.assertGreater(report["health"]["attempts"], 0)
        self.assertTrue(report["listenerClosed"])
        self.assertTrue(report["serviceRestarted"])
        self.assertEqual(report["incrementalObjects"], ["price.c.o"])
        self.assertEqual(report["rows"], 16)
        self.assertNotEqual(report["fullSha256"], report["incrementalSha256"])
        resume = ["resume", self.root, "--seal", report["seal"]]
        self.assertFalse(self.cli(*resume)["bootChanged"])
        self.cli(*resume, "--require-reboot", ok=False)
        self.cli(*resume[:-1], "0" * 64, ok=False)
        for rel in ("project/price.c", "project/.git/HEAD", "venv/pyvenv.cfg",
                    "venv/bin/python", "build/orders"):
            with self.subTest(rel=rel):
                path = self.root / rel
                saved = path.with_name("saved")
                path.rename(saved)
                try:
                    self.cli(*resume, ok=False)
                finally:
                    saved.rename(path)
        with patch.object(daily, "probe", return_value=dict(report["guest"], euid=12345)), \
                patch.object(sys, "argv", ["daily", *map(str, resume)]), \
                patch("builtins.print") as output:
            self.assertEqual(daily.main(), 1)
        self.assertEqual(json.loads(output.call_args.args[0])["failure"], "guest_changed")
        manifest = json.loads((self.root / "receipt.json").read_text())
        foreign = dict(manifest, run="0" * 32)
        with self.assertRaises(daily.Failure):
            daily.verify_data(self.root, foreign)
        snapshot = self.root / "snapshot.db"
        saved = self.root / "independent.db"
        snapshot.rename(saved)
        snapshot.hardlink_to(self.root / "orders.db")
        with self.assertRaises(daily.Failure):
            daily.verify_data(self.root, manifest)
        snapshot.unlink()
        saved.rename(snapshot)
        with sqlite3.connect(self.root / "orders.db") as db:
            db.execute("DELETE FROM builds WHERE seq = 1")
        self.cli(*resume, ok=False)
        shutil.copyfile(self.root / "snapshot.db", self.root / "orders.db")
        self.assertEqual(self.cli(*resume)["rows"], 16)
        (self.root / "snapshot.db").write_bytes(b"damaged")
        self.cli(*resume, ok=False)


if __name__ == "__main__":
    unittest.main()
