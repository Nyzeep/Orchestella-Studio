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


def build_details(measured):
    before = {f"{name}.c.o": str(i) * 64 for i, name in enumerate(("main", "price", "order", "report"))}
    after = dict(before, **{"price.c.o": "f" * 64})
    measured.update(rollbackVerified=True, backupRestored=True, restoredRows=measured["rows"],
                    runId="e" * 32, seal="d" * 64,
                    versions=dict.fromkeys(("cc", "cmake", "ninja", "git", "python", "sqlite"), "fixture"))
    if "roundSummaries" not in measured:
        measured["roundSummaries"] = [
            dict(round=i, fullMs=full, incrementalMs=inc, wallMinusMonoDriftMs=0, tickWaitLoops=0,
                 editDeltaNs=5, minPositiveMtimeDiffNs=1, portStatus="listening")
            for i, (full, inc) in enumerate(measured["timings"], 1)
        ]
    for r in measured["roundSummaries"]:
        r.update(objectsBefore=before, objectsAfter=after, builtEntries=["price.c.o", "orders"],
                 ninjaExplain="price.c.o is dirty",
                 incrementalObjects=["price.c.o"], fullSha256="a" * 64, incrementalSha256="b" * 64)
    for field, interval in (("health", 1500), ("writes", 4500)):
        block = measured[field]
        end = block["attempts"] * interval
        elapsed = max(end, 4500 * measured["rounds"])
        block.update(maxGapMs=max(interval, elapsed - end), elapsedMs=elapsed,
                     requests=[[interval * i, i, True] for i in range(1, block["attempts"] + 1)])
    return measured


class MeasurementTest(unittest.TestCase):
    def test_command_timeout_cannot_inherit_previous_success(self):
        trace = dict(exitCode=0, stderrTail="previous")
        timeout = subprocess.TimeoutExpired("git", 1, output=b"partial")
        with patch.object(daily.subprocess, "run", side_effect=timeout), self.assertRaises(subprocess.TimeoutExpired):
            daily.execute(Path.cwd(), "git", "status", trace=trace)
        self.assertNotIn("exitCode", trace)
        self.assertEqual(trace["cmd"], ["git", "status"])
        self.assertEqual(trace["stdoutTail"], "partial")
        self.assertEqual(trace["stderrTail"], "")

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
        self.assertEqual(json.loads(emit.call_args.args[0])["requestMs"], 125)
        self.assertEqual(report["health"]["requests"], [[125, 125, True]])

    def test_failed_health_preserves_first_request_and_tail(self):
        report = {"guest": {"memAvailableKiB": 100}}
        seen = threading.Event()
        with patch.object(daily, "request", side_effect=TimeoutError), \
                patch.object(daily, "memory", return_value={"memAvailableKiB": 50}), \
                patch.object(daily, "event", side_effect=lambda **kw: seen.set()):
            with self.assertRaisesRegex(daily.Failure, "health_checks"):
                with daily.monitor(1, "fixture", report, events=True):
                    self.assertTrue(seen.wait(5))
        self.assertEqual(report["failedHealth"]["reason"], "TimeoutError")
        self.assertFalse(report["health"]["requests"][0][2])
        self.assertEqual(report["health"]["elapsedMs"], report["health"]["maxGapMs"])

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
        end = dict(start, uptimeMs=1150, thermalStatus=2, memAvailableKiB=3000)
        self.assertEqual(host.host_summary([start, end])["maxSampleGapMs"], 1000)
        self.assertEqual(host.host_summary([start, end])["peakThermalStatus"], 2)
        self.assertEqual(host.host_summary([start, end])["minAvailableKiB"], 3000)
        for rows in ([], [start], [end, start], [start, dict(end, hostPageBytes=16384)],
                     [start, dict(end, uptimeMs=1151)], [start, dict(end, uptimeMs=float("nan"))],
                     [start, dict(end, thermalStatus=7)], [start, dict(end, memAvailableKiB=-1)]):
            with self.assertRaises(ValueError):
                host.host_summary(rows)
        for limit in (None, 1001, 0, float("nan")):
            with self.subTest(limit=limit), self.assertRaises(ValueError):
                host.host_summary([start, end], max_sample_gap_ms=limit)

    def test_live_overrun_preserves_offending_sample_then_stops(self):
        samples = []
        stop = Mock()
        stop.wait.side_effect = [False, True]
        raw = ["1.00", "2.01"]
        shell = Mock(side_effect=[f"{t} 1.00\n4096\nThermal Status: 0\n"
                                  "temperature: 311\nMemAvailable: 50000 kB" for t in raw])
        with self.assertRaisesRegex(ValueError, "1010ms"):
            host.poll_host_samples(shell, stop, on_sample=samples.append)
        self.assertEqual([s["uptimeMs"] for s in samples], [1000, 2010])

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
            samples.add(at, ok, at - 0.125)
        result = samples.report(23)
        self.assertEqual(result["maxGapMs"], 6000)
        self.assertEqual(result["requests"][-1], [10000, 125, False])
        self.assertEqual(result["errorRate"], 0.6)
        self.assertEqual(result["attempts"], 5)
        self.assertEqual(result["successes"], 2)
        self.assertEqual(samples.report(20)["maxGapMs"], 4000)

    def test_missing_samples_are_not_a_success(self):
        samples = daily.Samples(0)
        self.assertIsNone(samples.report(8)["errorRate"])
        samples.add(2, False, 1)
        self.assertEqual(samples.report(8)["errorRate"], 1.0)
        self.assertEqual(samples.report(8)["maxGapMs"], 8000)

    def test_percentile_matches_median_and_validates_bounds(self):
        self.assertEqual(host.percentile([10, 20, 30, 40], 50), 25.0)
        self.assertEqual(host.percentile([10, 20, 30, 40], 95), 38.5)
        self.assertEqual(host.percentile([42], 95), 42.0)
        for bad_values, bad_p in (([], 50), ([1], -1), ([1], 101)):
            with self.assertRaises(ValueError):
                host.percentile(bad_values, bad_p)

    def test_interleaved_schedule_rejects_monotonic_bias(self):
        self.assertEqual(host.validate_schedule([2, 4, 4, 2]), (2, 4, 4, 2))
        self.assertEqual(host.validate_schedule([4, 2, 2, 4]), (4, 2, 2, 4))
        self.assertEqual(host.validate_schedule([2, 4, 4, 2, 2, 4]), (2, 4, 4, 2, 2, 4))
        for bad in ([2, 4], [2, 2, 4, 4], [4, 4, 2, 2], [2, 4, 2, 4], [2, 2, 2, 2],
                    [2, 4, 2, 4, 2, 4]):
            with self.subTest(order=bad), self.assertRaises(ValueError):
                host.validate_schedule(bad)

    def test_interleaved_summary_computes_p50_p95_thermal_drift_and_honest_recommendation(self):
        def make_pair(jobs, timings, avail, host_samples):
            guest = dict(distro="debian", version="13", arch="aarch64", uid=65534, euid=65534,
                         pid1="sh", guestPageBytes=16384, online=list(range(jobs)),
                         onlineVcpus=jobs, sysconfVcpus=jobs, affinity=list(range(jobs)),
                         ncpus=None, standalone=True)
            measured = dict(
                command="run", status="passed", storageIntegrity="passed", listenerClosed=True,
                serviceRestarted=True, incrementalObjects=["price.c.o"],
                fullSha256="a" * 64, incrementalSha256="b" * 64,
                timings=timings, rounds=len(timings), rows=len(timings), jobs=jobs,
                sourceCommit="c" * 40, runId="r" + str(jobs), seal="s" * 64, requestedVcpus=jobs,
                guest=guest, endGuest=guest, minAvailableKiB=avail,
                health=dict(attempts=10, successes=10, errorRate=0, maxGapMs=1050.5, elapsedMs=10000),
                writes=dict(attempts=len(timings), successes=len(timings), errorRate=0, maxGapMs=2500.0),
            )
            resumed = dict(
                command="resume", status="passed", storageIntegrity="passed", listenerClosed=True,
                bootChanged=True, backupRestored=True, restoredRows=len(timings),
                seal="d" * 64, runId="e" * 32, rows=len(timings),
                sourceCommit="c" * 40, requestedVcpus=jobs, guest=guest, endGuest=guest,
            )
            return build_details(measured), resumed, host_samples

        t_base = [
            dict(uptimeMs=1000, hostPageBytes=4096, thermalStatus=0, batteryDeciC=300, memAvailableKiB=6000000),
            dict(uptimeMs=11000, hostPageBytes=4096, thermalStatus=0, batteryDeciC=310, memAvailableKiB=5900000),
        ]
        t_warm = [
            dict(uptimeMs=20000, hostPageBytes=4096, thermalStatus=0, batteryDeciC=320, memAvailableKiB=5800000),
            dict(uptimeMs=30000, hostPageBytes=4096, thermalStatus=1, batteryDeciC=335, memAvailableKiB=5700000),
        ]
        entries = [
            ("s1_2", 2, [[2000, 1400], [2200, 1450], [2400, 1500]], 1400000, t_base),
            ("s2_4", 4, [[1400, 1480], [1500, 1520], [1600, 1560]], 1380000, t_base),
            ("s3_4", 4, [[1450, 1500], [1550, 1540], [1650, 1600]], 1360000, t_warm),
            ("s4_2", 2, [[2100, 1420], [2300, 1460], [2500, 1520]], 1390000, t_warm),
        ]
        slots = []
        for index, (label, jobs, timings, avail, hs) in enumerate(entries):
            measured, resumed, _ = make_pair(jobs, timings, avail, hs)
            for receipt in (measured, resumed):
                receipt.update(runId=f"{index:032x}", seal=f"{index:064x}")
            start = index * 20000 + 1000
            samples = [dict(hs[0], uptimeMs=t) for t in range(start, start + 15000, 1000)]
            samples.append(dict(hs[1], uptimeMs=start + 15000))
            slots.append(dict(label=label, jobs=jobs, hostNcpusArg=jobs, measured=measured,
                              resumed=resumed, hostSamples=samples,
                              resumeSamples=[dict(hs[1], uptimeMs=start + n) for n in (16000, 16500)]))
        out = host.summarize_interleaved(slots)
        self.assertEqual(out["schedule"], [2, 4, 4, 2])
        self.assertEqual(out["guestPageBytes"], 16384)
        self.assertEqual(out["hostPageBytes"], 4096)
        self.assertEqual(out["groups"]["2"]["fullP50Ms"], 2250.0)
        self.assertEqual(out["groups"]["4"]["fullP50Ms"], 1525.0)
        self.assertEqual(out["groups"]["4"]["peakThermalStatus"], 1)
        self.assertEqual(out["groups"]["4"]["healthRequestP50Ms"], 5.5)
        self.assertEqual(out["groups"]["4"]["writeRequestP95Ms"], 3)
        self.assertEqual(out["groups"]["4"]["maxHealthGapMs"], 1500)
        self.assertEqual(out["groups"]["2"]["slotDrift"]["fullP50Ms"], 100.0)
        self.assertEqual(out["groups"]["2"]["slotDrift"]["peakBatteryDeciC"], 25)
        self.assertLess(out["comparison4vs2"]["fullP50DeltaPct"], 0)
        self.assertEqual(out["defaultVcpuRecommendation"]["action"], "keep_current_default")
        self.assertFalse(out["defaultVcpuRecommendation"]["sufficientForGlobalDefaultChange"])
        # Verify CLI summarize entry point.
        with tempfile.TemporaryDirectory() as td:
            inp = Path(td) / "manifest.json"
            out_path = Path(td) / "summary.json"
            manifest = {"slots": slots}
            inp.write_text(json.dumps(manifest), encoding="utf-8")
            self.assertEqual(host.main(["summarize", "--input", str(inp), "--output", str(out_path)]), 0)
            parsed = json.loads(out_path.read_text(encoding="utf-8"))
            self.assertEqual(parsed["schedule"], [2, 4, 4, 2])
            for target in (inp, out_path):
                with self.assertRaisesRegex(ValueError, "new output"):
                    host.main(["summarize", "--input", str(inp), "--output", str(target)])
            repo = Path(td) / "worktree"
            repo.mkdir()
            (repo / ".git").touch()
            with self.assertRaisesRegex(ValueError, "outside Git"):
                host.main(["summarize", "--input", str(inp), "--output", str(repo / "result")])
            with self.assertRaisesRegex(ValueError, "overlapping"):
                host.summarize_interleaved([slots[0], slots[2], slots[1], slots[3]])
            for change in (dict(summary=parsed["slots"][0], resumed=None),
                           dict(requireReboot=False, resumed=None), dict(allowAffinitySubset=True),
                           dict(hostSamples=None), dict(hostNcpusArg=None), dict(hostSamples=t_base),
                           dict(resumeSamples=t_warm), dict(resumeSamples=slots[0]["hostSamples"]),
                           dict(measured=dict(slots[0]["measured"], versions={})),
                           dict(measured=dict(slots[0]["measured"], rollbackVerified=False)),
                           dict(resumed=dict(slots[0]["resumed"], backupRestored=False)),
                           dict(hostSamples=slots[0]["hostSamples"][:2]), dict(resumed=None),
                           dict(measured=dict(slots[0]["measured"], status="failed"))):
                with self.subTest(keys=list(change)), self.assertRaises(ValueError):
                    bad = {"slots": [dict(slots[0], **change), *slots[1:]]}
                    inp.write_text(json.dumps(bad), encoding="utf-8")
                    host.main(["summarize", "--input", str(inp), "--output", str(Path(td) / "invalid")])
            with self.assertRaises(ValueError):
                host.summarize_interleaved([dict(s, summary={}) for s in slots])
            with self.assertRaises(ValueError):
                host.summarize_interleaved([slots[0], slots[1], slots[1], slots[3]])
        # Reject mismatched host/guest ncpus or missing reboot.
        bad_m, bad_r, bad_hs = make_pair(2, [[2000, 1400]], 1400000, slots[0]["hostSamples"])
        with self.assertRaisesRegex(ValueError, "resume"):
            host.summarize_run(bad_m)
        with self.assertRaises(ValueError):
            host.summarize_run(bad_m, bad_r, bad_hs, host_ncpus_arg=4)
        with self.assertRaises(ValueError):
            host.summarize_run(bad_m, dict(bad_r, bootChanged=False), bad_hs, host_ncpus_arg=2)
        with self.assertRaises(ValueError):
            host.summarize_run(bad_m, bad_r, bad_hs, host_ncpus_arg=2, allow_affinity_subset=True)
        # Offline affinity-pinned host (online=20, affinity=[0,1]) works only when explicit.
        sub_g = dict(bad_m["guest"], online=list(range(20)), onlineVcpus=20, sysconfVcpus=20, affinity=[0, 1])
        sub_m = dict(bad_m, guest=sub_g, endGuest=sub_g)
        with self.assertRaises(ValueError):
            host.summarize_run(sub_m, require_reboot=False)
        self.assertEqual(host.summarize_run(sub_m, require_reboot=False, allow_affinity_subset=True)["affinity"], [0, 1])

    def test_host_sampling_interval_is_subsecond_and_deadline_paced(self):
        self.assertLessEqual(host.DEFAULT_HOST_SAMPLE_INTERVAL_S, 1.0)
        self.assertEqual(host.MAX_HOST_SAMPLE_INTERVAL_S, 1.0)
        self.assertEqual(host.validate_sample_interval(0.5), 0.5)
        self.assertEqual(host.validate_sample_interval(1.0), 1.0)
        for bad in (0, -0.5, 1.01, 4.0, float("nan"), True):
            with self.subTest(interval=bad), self.assertRaises(ValueError):
                host.validate_sample_interval(bad)
        # Simulate adb shell latency of 150 ms per sample at 0.5 s cadence.
        now = [10.0]
        seen = []
        stop = Mock()
        waits = []

        def fake_clock():
            return now[0]

        def fake_shell(_):
            t_ms = int(round(now[0] * 1000))
            now[0] += 0.15
            return (f"{t_ms / 1000:.2f} 600.00\n4096\n  Thermal Status: 0\n"
                    f"  temperature: 320\nMemAvailable: 5000000 kB\n")

        def fake_wait(delay):
            waits.append(round(delay, 3))
            now[0] += delay
            return len(seen) >= 4

        stop.wait.side_effect = fake_wait
        samples = host.poll_host_samples(fake_shell, stop, interval_s=0.5,
                                         on_sample=seen.append, clock=fake_clock)
        self.assertEqual(len(samples), 4)
        self.assertEqual(len(seen), 4)
        self.assertEqual(waits, [0.35, 0.35, 0.35, 0.35])
        summary = host.host_summary(samples, max_sample_gap_ms=1000)
        self.assertEqual(summary["maxSampleGapMs"], 500)
        with self.assertRaises(ValueError):
            host.poll_host_samples(fake_shell, stop, interval_s=4.0, clock=fake_clock)
        with self.assertRaises(ValueError):
            host.host_summary(samples, max_sample_gap_ms=400)

    def test_summarize_run_aggregates_round_telemetry_when_present(self):
        guest = dict(distro="debian", version="13", arch="aarch64", uid=65534, euid=65534,
                     pid1="sh", guestPageBytes=16384, online=[0, 1], onlineVcpus=2,
                     sysconfVcpus=2, affinity=[0, 1], ncpus=None, standalone=True)
        measured = dict(
            command="run", status="passed", storageIntegrity="passed", listenerClosed=True,
            serviceRestarted=True, incrementalObjects=["price.c.o"],
            fullSha256="a" * 64, incrementalSha256="b" * 64,
            timings=[[2000, 1400], [2100, 1420]], rounds=2, rows=2, jobs=2,
            sourceCommit="c" * 40, runId="r2", seal="s" * 64, requestedVcpus=2,
            guest=guest, endGuest=guest, minAvailableKiB=1400000,
            health=dict(attempts=4, successes=4, errorRate=0, maxGapMs=1000.0, elapsedMs=4000),
            writes=dict(attempts=2, successes=2, errorRate=0, maxGapMs=2100.0),
            roundSummaries=[
                dict(round=1, fullMs=2000, incrementalMs=1400, wallMinusMonoDriftMs=-0.5,
                     tickWaitLoops=0, editDeltaNs=5000000, minPositiveMtimeDiffNs=1000000,
                     portStatus="listening"),
                dict(round=2, fullMs=2100, incrementalMs=1420, wallMinusMonoDriftMs=1.25,
                     tickWaitLoops=2, editDeltaNs=8000000, minPositiveMtimeDiffNs=400000,
                     portStatus="listening"),
            ],
        )
        build_details(measured)
        summary = host.summarize_run(measured, require_reboot=False)
        self.assertEqual(summary["healthRequestP95Ms"], 3.85)
        self.assertEqual(summary["writeRequestP50Ms"], 1.5)
        self.assertEqual(summary["writesMaxGapMs"], 4500)
        for changes in (dict(elapsedMs=10000), dict(requests=[[3000, 1, True], [7500, 2, True]])):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                host.summarize_run(dict(measured, writes=dict(measured["writes"], **changes)),
                                   require_reboot=False)
        self.assertEqual(summary["roundTelemetry"], {
            "count": 2,
            "maxAbsWallMinusMonoDriftMs": 1.25,
            "maxTickWaitLoops": 2,
            "minEditDeltaNs": 5000000,
            "minPositiveMtimeDiffNs": 400000,
            "nonListeningRounds": 0,
        })
        bad = dict(measured, roundSummaries=measured["roundSummaries"][:1])
        with self.assertRaises(ValueError):
            host.summarize_run(bad, require_reboot=False)
        first, last = measured["roundSummaries"]
        for diff in (dict(objectsAfter=first["objectsBefore"]), dict(objectsBefore={}),
                     dict(portStatus="unknown"), dict(builtEntries=[]), dict(incrementalMs=1),
                     dict(wallMinusMonoDriftMs=float("nan"))):
            with self.subTest(diff=diff), self.assertRaises(ValueError):
                host.summarize_run(dict(measured, roundSummaries=[dict(first, **diff), last]),
                                   require_reboot=False)
        for diff in (dict(requests=[]), dict(maxGapMs=1), dict(elapsedMs=float("nan")),
                     dict(requests=[[1000, 1, False], *measured["health"]["requests"][1:]])):
            with self.subTest(diff=diff), self.assertRaises(ValueError):
                host.summarize_run(dict(measured, health=dict(measured["health"], **diff)),
                                   require_reboot=False)

    def test_min_positive_mtime_diff_includes_source_entries(self):
        same_obj = {"exists": True, "mtimeNs": 10_000_000}
        source_shifted = {"exists": True, "mtimeNs": 10_500_000}
        self.assertIsNone(daily.min_positive_mtime_diff_ns([same_obj, dict(same_obj)]))
        self.assertEqual(daily.min_positive_mtime_diff_ns([same_obj, dict(same_obj), source_shifted]), 500_000)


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
    def test_backward_clock_jump_is_rejected_with_first_failure_snapshot(self):
        daily.setup(self.root, {})
        src = self.root / "project"
        # Simulate a wall-clock backward jump after setup(): untouched inputs
        # appear newer than the objects just compiled by the full build.
        for path in src.glob("*.[ch]"):
            st = path.stat()
            os.utime(path, ns=(st.st_atime_ns, st.st_mtime_ns + 11_000_000_000))
        result = {}
        with self.assertRaises(daily.Failure) as ctx:
            daily.build_round(self.root, 2, result)
        self.assertEqual(str(ctx.exception), "clock_skew")
        diag = result["diagnostic"]
        self.assertEqual(diag["stage"], "full")
        self.assertEqual(diag["exitCode"], 0)
        self.assertTrue(diag["time"]["clockSkewDetected"])
        self.assertTrue(diag["time"]["sourceNewerThanObjAfterFull"])
        self.assertIn("price.c", diag["sourcesBefore"])
        self.assertIn("price.c.o", diag["objectsBefore"])
        self.assertTrue(diag["ninjaLog"]["exists"])
        self.assertIn("ninjaDeps", diag)
        self.assertIn("explain", json.dumps(diag["ninjaExplain"]))
        self.assertIsNotNone(diag["meminfo"])
        self.assertIsNotNone(diag["fdCount"])

    @unittest.skipUnless(TOOLS, "build tools required")
    def test_backward_clock_jump_between_full_and_edit_reports_clock_skew_immediately(self):
        for jump_ns in (-11_000_000_000, -50_000_000):
            with self.subTest(jump_ns=jump_ns):
                sub_root = self.root.parent / f"skew_{abs(jump_ns)}"
                daily.setup(sub_root, {})
                orig_write = Path.write_text
                orig_time_ns = time.time_ns
                offset = [0]

                def fake_time_ns():
                    return orig_time_ns() + offset[0]

                def jump_during_edit(path, data):
                    n = orig_write(path, data)
                    if path.name == "price.c":
                        offset[0] = jump_ns
                        obj = sub_root / "build/CMakeFiles/orders.dir/price.c.o"
                        stamp = obj.stat().st_mtime_ns
                        os.utime(path, ns=(stamp, stamp))
                    return n

                result = {}
                with patch.object(daily.time, "time_ns", side_effect=fake_time_ns), \
                        patch.object(daily.time, "sleep") as sleep, \
                        patch.object(Path, "write_text", jump_during_edit):
                    with self.assertRaises(daily.Failure) as ctx:
                        daily.build_round(sub_root, 2, result)
                self.assertEqual(str(ctx.exception), "clock_skew")
                sleep.assert_not_called()
                diag = result["diagnostic"]
                self.assertEqual(diag["stage"], "edit")
                self.assertTrue(diag["time"]["clockSkewDetected"])
                self.assertTrue(diag["time"]["wallBackwardDetected"])
                self.assertEqual(diag["time"]["tickWaitLoops"], 0)
                self.assertLess(diag["time"]["wallMinusMonoDriftMs"], 0)

    @unittest.skipUnless(TOOLS, "build tools required")
    def test_source_timestamp_stalled_still_fires_without_clock_skew(self):
        daily.setup(self.root, {})
        orig_write = Path.write_text
        orig_utime = os.utime
        base_wall = time.time_ns()
        mono = [100.0]

        def freeze_mtime(path, data):
            n = orig_write(path, data)
            if path.name == "price.c":
                obj = self.root / "build/CMakeFiles/orders.dir/price.c.o"
                stamp = obj.stat().st_mtime_ns
                orig_utime(path, ns=(stamp, stamp))
            return n

        def fake_utime(path, *args, **kwargs):
            if Path(path).name == "price.c":
                mono[0] += 1.5
                return
            return orig_utime(path, *args, **kwargs)

        result = {}
        with patch.object(Path, "write_text", freeze_mtime), \
                patch.object(daily.os, "utime", side_effect=fake_utime), \
                patch.object(daily.time, "sleep"), \
                patch.object(daily.time, "monotonic", side_effect=lambda: mono[0]), \
                patch.object(daily.time, "monotonic_ns", side_effect=lambda: int(mono[0] * 1_000_000_000)), \
                patch.object(daily.time, "time_ns", side_effect=lambda: base_wall + int((mono[0] - 100.0) * 1_000_000_000)):
            with self.assertRaises(daily.Failure) as ctx:
                daily.build_round(self.root, 2, result)
        self.assertEqual(str(ctx.exception), "source_timestamp_stalled")
        self.assertFalse(result["diagnostic"]["time"]["clockSkewDetected"])
        self.assertFalse(result["diagnostic"]["time"]["wallBackwardDetected"])
        self.assertGreater(result["diagnostic"]["time"]["tickWaitLoops"], 0)

    @unittest.skipUnless(TOOLS, "build tools required")
    def test_healthy_round_records_telemetry_fields_and_port_status(self):
        report = self.cli("run", self.root, "--jobs", 2, "--rounds", 2)
        self.assertEqual(len(report["roundSummaries"]), 2)
        for index, entry in enumerate(report["roundSummaries"], start=1):
            self.assertEqual(entry["round"], index)
            self.assertIn("wallMinusMonoDriftMs", entry)
            self.assertIsInstance(entry["tickWaitLoops"], int)
            self.assertGreaterEqual(entry["tickWaitLoops"], 0)
            self.assertIsNotNone(entry["editDeltaNs"])
            self.assertGreater(entry["editDeltaNs"], 0)
            self.assertIsNotNone(entry["minPositiveMtimeDiffNs"])
            self.assertGreater(entry["minPositiveMtimeDiffNs"], 0)
            self.assertEqual(entry["portStatus"], "listening")
            self.assertEqual(set(entry["objectsBefore"]), {"main.c.o", "order.c.o", "price.c.o", "report.c.o"})
            self.assertEqual([k for k, v in entry["objectsBefore"].items()
                              if entry["objectsAfter"][k] != v], ["price.c.o"])
            self.assertEqual(entry["builtEntries"], ["price.c.o", "orders"])
            self.assertIn("price.c", entry["ninjaExplain"])
        for key in ("wallMinusMonoDriftMs", "tickWaitLoops", "editDeltaNs", "minPositiveMtimeDiffNs"):
            self.assertIn(key, report)
        self.assertEqual(report["portStatus"], "listening")

    @unittest.skipUnless(TOOLS, "build tools required")
    def test_extra_incremental_object_captures_ninja_explain_and_hashes(self):
        daily.setup(self.root, {})
        orig_exec = daily.execute

        def touch_order_before_incremental(cwd, *args, stdin=None, trace=None):
            if args[:3] == ("ninja", "-d", "explain"):
                order_c = self.root / "project/order.c"
                order_o = self.root / "build/CMakeFiles/orders.dir/order.c.o"
                st = order_c.stat()
                target = max(st.st_mtime_ns, order_o.stat().st_mtime_ns) + 2_000_000_000
                os.utime(order_c, ns=(st.st_atime_ns, target))
            return orig_exec(cwd, *args, stdin=stdin, trace=trace)

        result = {}
        with patch.object(daily, "execute", side_effect=touch_order_before_incremental):
            with self.assertRaises(daily.Failure) as ctx:
                daily.build_round(self.root, 2, result)
        self.assertEqual(str(ctx.exception), "incremental_rebuild")
        self.assertIn("order.c.o", result["incrementalObjects"])
        diag = result["diagnostic"]
        self.assertEqual(diag["stage"], "verify")
        self.assertEqual(diag["exitCode"], 0)
        self.assertIn("order.c.o", diag["ninjaExplain"])
        self.assertIn("price.c.o", diag["objectsAfter"])
        self.assertIn("sha256", diag["objectsBefore"]["price.c.o"])
        self.assertIn("mtimeNs", diag["objectsAfter"]["order.c.o"])
        self.assertIn("ninjaLog", diag)
        self.assertIn("meminfo", diag)
        self.assertIn("fdCount", diag)
        self.assertTrue(diag["buildLog"]["incremental"]["cmd"][:3] == ["ninja", "-d", "explain"])

    @unittest.skipUnless(TOOLS, "build tools required")
    def test_ninja_log_replacement_during_incremental_is_detected(self):
        daily.setup(self.root, {})
        orig_exec = daily.execute

        def replace_log(cwd, *args, stdin=None, trace=None):
            out = orig_exec(cwd, *args, stdin=stdin, trace=trace)
            if args[:3] == ("ninja", "-d", "explain"):
                log = self.root / "build/.ninja_log"
                tmp = self.root / "build/.ninja_log.tmp"
                tmp.write_bytes(log.read_bytes())
                tmp.replace(log)
            return out

        result = {}
        with patch.object(daily, "execute", side_effect=replace_log):
            with self.assertRaises(daily.Failure) as ctx:
                daily.build_round(self.root, 2, result)
        self.assertEqual(str(ctx.exception), "ninja_log_replaced")
        self.assertTrue(result["diagnostic"]["ninjaLog"]["inodeChanged"])

    @unittest.skipUnless(TOOLS, "build tools required")
    def test_build_failure_still_accounts_for_the_unobserved_tail(self):
        def fail_build(root, jobs, result, port=None):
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
    def test_stop_after_incremental_keeps_pending_build_out_of_committed_rounds(self):
        marker = self.root.parent / "stop"

        def stop_before_write(root, jobs, result, port=None):
            result["objectsAfter"] = {"price.c.o": "f" * 64}
            marker.touch()

        with patch.object(daily, "build_round", side_effect=stop_before_write), \
                patch.object(sys, "argv", ["daily", "run", str(self.root), "--stop-file", str(marker)]), \
                patch("builtins.print") as output:
            self.assertEqual(daily.main(), 1)
        report = json.loads(output.call_args.args[0])
        self.assertEqual(report["failure"], "stop_requested")
        self.assertEqual(report["uncommittedBuild"], dict(round=1, objectsAfter={"price.c.o": "f" * 64}))
        self.assertEqual(report["rounds"], 0)
        self.assertEqual(report["writes"]["attempts"], 0)
        self.assertTrue(report["listenerClosed"])
        self.assertNotIn("seal", report)

    @unittest.skipUnless(TOOLS, "build tools required")
    def test_failed_write_retains_build_and_unpublished_state(self):
        original = daily.request

        def fail_post(port, run_id, record=None, **kwargs):
            if record and record["seq"] == 1:
                raise TimeoutError
            return original(port, run_id, record, **kwargs)

        with patch.object(daily, "request", side_effect=fail_post), \
                patch.object(sys, "argv", ["daily", "run", str(self.root)]), \
                patch("builtins.print") as output:
            self.assertEqual(daily.main(), 1)
        report = json.loads(output.call_args.args[0])
        self.assertEqual(report["failedWrite"]["round"], 1)
        self.assertEqual(report["failedWrite"]["reason"], "TimeoutError")
        self.assertIn("price.c.o", report["failedWrite"]["build"]["objectsAfter"])
        self.assertEqual(report["writes"]["successes"], 0)
        self.assertFalse(report["writes"]["requests"][0][2])
        self.assertTrue(report["listenerClosed"])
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
        self.assertTrue(report["rollbackVerified"])
        self.assertTrue(report["backupRestored"])
        self.assertEqual(report["restoredRows"], 16)
        self.assertEqual(len(report["writes"]["requests"]), 16)
        self.assertEqual(report["incrementalObjects"], ["price.c.o"])
        self.assertEqual(report["rows"], 16)
        self.assertNotEqual(report["fullSha256"], report["incrementalSha256"])
        resume = ["resume", self.root, "--seal", report["seal"]]
        self.assertFalse(self.cli(*resume)["bootChanged"])
        self.cli(*resume, "--require-reboot", ok=False)
        self.cli(*resume[:-1], "0" * 64, ok=False)
        for rel in ("project/price.c", "project/.git/HEAD", "venv/pyvenv.cfg",
                    "venv/bin/python", "build/orders", "build/CMakeFiles/orders.dir/price.c.o",
                    "restored.db"):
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
        with sqlite3.connect(self.root / "restored.db") as db:
            db.execute("UPDATE builds SET full = 'bad' WHERE seq = 7")
        self.assertEqual(self.cli(*resume, ok=False)["failure"], "row_mismatch")
        shutil.copyfile(self.root / "snapshot.db", self.root / "restored.db")
        (self.root / "snapshot.db").write_bytes(b"damaged")
        self.cli(*resume, ok=False)


if __name__ == "__main__":
    unittest.main()
