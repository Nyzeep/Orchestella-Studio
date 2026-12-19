#!/usr/bin/env python3
"""Zero-device unit tests for tools/device-validation/gfx_host_composite_ab.py."""

from __future__ import annotations

import json
from pathlib import Path
import sys
import tempfile
import unittest

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import gfx_host_composite_ab as ab  # noqa: E402


class FakeAdb:
    def __init__(self, responses: dict[tuple[str, ...], tuple[int, str, str]]) -> None:
        self.serial = "TESTSERIAL42"
        self.responses = responses
        self.calls: list[list[str]] = []

    def run(self, argv: list[str], *, timeout: int = 120) -> tuple[int, str, str]:
        self.calls.append(list(argv))
        key = tuple(argv)
        if key in self.responses:
            return self.responses[key]
        if argv[:3] == ["shell", "settings", "get"]:
            return (0, "3\n", "")
        if len(argv) >= 3 and argv[:3] == ["shell", "am", "instrument"]:
            rc, text, err = self.responses.get(("__INSTRUMENT__",), (0, "", ""))
            return rc, text.replace("CURRENT_RUN", argv[argv.index("run_token") + 1]), err
        return (0, "", "")


def _make_paired_runs(
    workload: str,
    rounds: int,
    *,
    base_fps: float = 24.0,
    cand_fps: float = 58.0,
    base_p95: float = 48.0,
    cand_p95: float = 22.0,
    base_cpu: float = 60.0,
    cand_cpu: float = 34.0,
    cand_tier: str = "HOST_COMPOSITE_ACTIVE",
) -> list[dict[str, object]]:
    runs: list[dict[str, object]] = []
    for r in range(1, rounds + 1):
        drag = workload == "desktop_compositor_drag"
        measurements = {
            "latency_source": "input_to_present" if drag else "frame_interval",
            "latency_sample_count": 20 if drag else 119,
            "drag_events_sent": 24 if drag else 0,
            "presented_frames": 120,
            "desktop_frames": 120,
            "ahb_errors": 0,
        }
        runs.append({
            **measurements,
            "composite_frames": 0,
            "workload": workload,
            "round": r,
            "mode": ab.MODE_BASELINE,
            "actual_tier": "FALLBACK_SHM",
            "fps_median": base_fps + (r % 2) * 0.5,
            "input_to_display_p50_ms": base_p95 * 0.65,
            "input_to_display_p95_ms": base_p95,
            "total_cpu_pct": base_cpu,
        })
        runs.append({
            **measurements,
            "composite_frames": 120,
            "workload": workload,
            "round": r,
            "mode": ab.MODE_CANDIDATE,
            "actual_tier": cand_tier,
            "fps_median": cand_fps + (r % 2) * 0.5,
            "input_to_display_p50_ms": cand_p95 * 0.6,
            "input_to_display_p95_ms": cand_p95,
            "total_cpu_pct": cand_cpu,
        })
        if r % 2 == 0:
            runs[-2], runs[-1] = runs[-1], runs[-2]
    return runs


class TestGfxHostCompositeAb(unittest.TestCase):
    def test_rejects_non_w04_packages_and_repo_evidence_dir(self) -> None:
        with self.assertRaises(ab.Rejected):
            ab.validate_w04_qa_package("io.github.nyzeep.orchestella")
        with self.assertRaises(ab.Rejected):
            ab.validate_w04_qa_package("io.github.nyzeep.orchestella.dev")
        with self.assertRaises(ab.Rejected):
            ab.validate_w04_qa_package("io.github.nyzeep.orchestella.qa.graphics")
        spec = ab.validate_w04_qa_package(ab.W04_QA_PACKAGE)
        self.assertEqual(spec.app_package, ab.W04_QA_PACKAGE)

        inside_repo = Path(__file__).resolve().parent / "tmp_evidence"
        with self.assertRaises(ab.Rejected):
            ab.validate_evidence_dir(inside_repo)

    def test_schedule_alternates_ab_ba(self) -> None:
        schedule = ab.build_paired_schedule(4, alternating=True)
        self.assertEqual(len(schedule), 8)
        self.assertEqual(schedule[0], (1, "AB", ab.MODE_BASELINE))
        self.assertEqual(schedule[1], (1, "AB", ab.MODE_CANDIDATE))
        self.assertEqual(schedule[2], (2, "BA", ab.MODE_CANDIDATE))
        self.assertEqual(schedule[3], (2, "BA", ab.MODE_BASELINE))

    def test_evaluate_passes_all_signoff_thresholds_and_soak(self) -> None:
        runs = []
        for w in ab.VALID_WORKLOADS:
            runs.extend(_make_paired_runs(w, 10))
        soak = {
            "duration_minutes": 30,
            "anr_count": 0,
            "egl_vk_error_count": 0,
            "rss_growth_mb": 6.4,
            "pss_growth_mb": 5.1,
            "fd_delta": 2,
        }
        summary = ab.evaluate_paired_runs(
            runs,
            list(ab.VALID_WORKLOADS),
            expected_rounds=10,
            soak_report=soak,
        )
        self.assertTrue(summary["integrity_ok"])
        self.assertTrue(summary["sign_off_passed"])
        self.assertTrue(summary["soak"]["passed"])
        vk = summary["workloads"]["vkcube"]
        self.assertGreaterEqual(vk["fps_speedup_ratio"], 1.5)
        self.assertLessEqual(vk["latency_p95_ratio"], 0.70)
        self.assertTrue(vk["cpu_meets_expected_25pct_target"])

    def test_evaluate_rejects_silent_downgrade_or_failed_thresholds_or_soak_leak(self) -> None:
        bad_runs = _make_paired_runs("vkcube", 10, cand_tier="FALLBACK_SHM")
        downgraded = ab.evaluate_paired_runs(bad_runs, ["vkcube"], expected_rounds=10)
        self.assertFalse(downgraded["integrity_ok"])
        self.assertFalse(downgraded["sign_off_passed"])
        self.assertIn("vkcube:CANDIDATE_SILENT_DOWNGRADE:FALLBACK_SHM", downgraded["integrity_errors"])

        slow_runs = _make_paired_runs("vkcube", 10, base_fps=30.0, cand_fps=32.0, base_p95=40.0, cand_p95=36.0)
        slow_summary = ab.evaluate_paired_runs(slow_runs, ["vkcube"], expected_rounds=10)
        self.assertTrue(slow_summary["integrity_ok"])
        self.assertFalse(slow_summary["sign_off_passed"])

        leaky_runs = _make_paired_runs("vkcube", 10)
        leaky_soak = {
            "duration_minutes": 30,
            "anr_count": 0,
            "egl_vk_error_count": 1,
            "rss_growth_mb": 18.2,
            "pss_growth_mb": 16.0,
            "fd_delta": 9,
        }
        leaky_summary = ab.evaluate_paired_runs(
            leaky_runs, ["vkcube"], expected_rounds=10, soak_report=leaky_soak
        )
        self.assertFalse(leaky_summary["soak"]["passed"])
        self.assertFalse(leaky_summary["sign_off_passed"])

        bad_meta_soak = {
            "duration_minutes": 30,
            "anr_count": 0,
            "egl_vk_error_count": 0,
            "ahb_errors": 2,
            "actual_tier": "FALLBACK_SHM",
            "gpu_stop_result": "TIMEOUT",
            "rss_growth_mb": 1.0,
            "pss_growth_mb": 1.0,
            "fd_delta": 0,
            "app_fd_delta": -6,
            "gpu_fd_delta": 6,
        }
        bad_meta = ab.evaluate_paired_runs(
            leaky_runs, ["vkcube"], expected_rounds=10, soak_report=bad_meta_soak
        )
        self.assertFalse(bad_meta["soak"]["passed"])
        for reason in (
            "SOAK_AHB_ERRORS_NONZERO(2)",
            "SOAK_TIER_DOWNGRADED(FALLBACK_SHM)",
            "SOAK_GPU_STOP_UNCONFIRMED(TIMEOUT)",
            "SOAK_GPU_FD_LEAK(6>4)",
        ):
            self.assertIn(reason, bad_meta["soak"]["failure_reasons"])

    def test_sanitization_and_end_to_end_mock_campaign_restores_stayon(self) -> None:
        runs = _make_paired_runs("vkcube", 10)
        payload = {
            "schema": ab.PROBE_SCHEMA,
            "status": "ok",
            "run_token": "CURRENT_RUN",
            "phase": ab.PROBE_PHASE,
            "skip_stop": False,
            "phases": {ab.PROBE_PHASE: {"workloads": ["vkcube"], "rounds": 10,
                                         "warmup_seconds": 120, "runs_count": 20}},
            "runs": runs,
            "soak": {
                "duration_minutes": 30,
                "anr_count": 0,
                "egl_vk_error_count": 0,
                "rss_growth_mb": 4.0,
                "pss_growth_mb": 3.0,
                "fd_delta": 1,
            },
            "serial": "TESTSERIAL42",
            "note": "TESTSERIAL42 ip=192.168.1.100 loop=127.0.0.1 token=secret123",
            "app_apk_sha256": "a" * 64,
        }
        fake_adb = FakeAdb({
            ("__INSTRUMENT__",): (0, f"INSTRUMENTATION_RESULT: {ab.PROBE_RESULT_BUNDLE_KEY}={json.dumps(payload)}\n", ""),
            ("shell", "ps", "-A", "-o", "USER,PID,ARGS"): (0, "u0_a1 100 /system/bin/sh\n", ""),
        })

        with tempfile.TemporaryDirectory() as tmp:
            evidence_dir = Path(tmp) / "ab-evidence"
            report = ab.run_paired_ab_campaign(
                fake_adb,
                package=ab.W04_QA_PACKAGE,
                evidence_dir=evidence_dir,
                workloads=["vkcube"],
                rounds=10,
                warmup_seconds=120,
                device_alias="pixel-4k",
            )
            self.assertTrue(report["residuals_clean"])
            self.assertTrue(report["summary"]["paired_passed"])
            self.assertFalse(report["summary"]["sign_off_passed"])  # one workload only
            out_file = evidence_dir / "gfx-host-composite-ab-report.json"
            self.assertTrue(out_file.is_file())
            text = out_file.read_text(encoding="utf-8")
            self.assertNotIn("TESTSERIAL42", text)
            self.assertIn(["shell", "svc", "power", "stayon", "usb"], fake_adb.calls)
            self.assertIn(["shell", "settings", "put", "global", "stay_on_while_plugged_in", "3"], fake_adb.calls)

    def test_rejects_stale_fallback_and_restores_stayon_even_on_failure(self) -> None:
        stale = {"schema": ab.PROBE_SCHEMA, "phase": ab.PROBE_PHASE, "status": "ok",
                 "run_token": "prior-run", "skip_stop": False, "runs": _make_paired_runs("vkcube", 10)}
        adb = FakeAdb({
            ("shell", "ps", "-A", "-o", "USER,PID,ARGS"): (0, "USER PID ARGS\n", ""),
            ("shell", "run-as", ab.W04_QA_PACKAGE, "cat", ab.PROBE_RESULT_FALLBACK_PATH):
                (0, json.dumps(stale), ""),
        })
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaisesRegex(ab.Rejected, "STALE_OR_FAILED_PROBE"):
                ab.run_paired_ab_campaign(adb, package=ab.W04_QA_PACKAGE, evidence_dir=Path(tmp),
                                          workloads=["vkcube"], rounds=10, warmup_seconds=120,
                                          device_alias="qa")
            self.assertEqual([], list(Path(tmp).iterdir()))
            self.assertEqual(["shell", "settings", "put", "global", "stay_on_while_plugged_in", "3"],
                             adb.calls[-1])

    def test_signoff_needs_soak_and_valid_ordered_source_specific_samples(self) -> None:
        workloads = list(ab.VALID_WORKLOADS)
        runs = [run for workload in workloads for run in _make_paired_runs(workload, 10)]
        metrics = ab.evaluate_paired_runs(runs, workloads)
        self.assertTrue(metrics["paired_passed"])
        self.assertFalse(metrics["sign_off_passed"])
        self.assertFalse(metrics["soak"]["passed"])
        with self.assertRaisesRegex(ab.Rejected, "INVALID_SOAK_MEASUREMENTS"):
            ab.evaluate_paired_runs(runs, workloads, soak_report={"duration_minutes": 30})
        for change in ({"total_cpu_pct": 0}, {"fps_median": float("nan")}, {"ahb_errors": 1},
                       {"composite_frames": 0}, {"latency_source": "frame_interval"},
                       {"round": True}, {"latency_sample_count": 40}):
            invalid = [*runs[:-2], {**runs[-2], **change}, runs[-1]]  # round 10 is BA
            self.assertFalse(ab.evaluate_paired_runs(invalid, workloads)["integrity_ok"], change)
        runs[2], runs[3] = runs[3], runs[2]
        self.assertFalse(ab.evaluate_paired_runs(runs, workloads)["integrity_ok"])

    def test_probe_phase_and_env_contract_matches_ab_runner(self) -> None:
        probe_path = (
            Path(__file__).resolve().parents[2]
            / "app/src/w04Qa/java/io/github/nyzeep/orchestella/W04GpuBlenderAcceptanceProbe.java"
        )
        probe_source = probe_path.read_text(encoding="utf-8")
        self.assertIn('"host_composite_ab"', probe_source)
        self.assertIn('arguments.getString("workloads"', probe_source)
        self.assertIn('arguments.getString("rounds"', probe_source)
        self.assertIn('arguments.getString("warmup_seconds"', probe_source)
        self.assertIn('payload.put("runs"', probe_source)
        self.assertIn("ORCHESTELLA_VK_HOST_COMPOSITE=", probe_source)
        self.assertNotIn("ORCHESTELLA_VK_QA_PRESENT", probe_source)
        # Anti-fabrication & real-workload contract (Round 2 BUG-G3):
        self.assertNotIn("p50Ms * 1.25", probe_source)
        self.assertIn("W04ProcSampler.percentile(", probe_source)
        self.assertIn("two_window_vulkan_terminal", probe_source)
        self.assertIn("foot --app-id=w04-ab-term", probe_source)
        self.assertIn("weston-terminal --shell=/tmp/w04-ab-term.sh", probe_source)
        self.assertNotIn("weston-terminal --shell=/bin/sh -c", probe_source)
        self.assertNotIn("exec -a w04-ab-term", probe_source)
        self.assertIn("ab_two_window_terminal_not_running", probe_source)
        self.assertIn("ab_no_frame_interval_samples_", probe_source)
        self.assertIn("desktop_compositor_drag", probe_source)
        self.assertIn("PointerEvent.motion(", probe_source)
        self.assertIn("display.sendInputEvent(", probe_source)
        self.assertIn("setPresentationTimestampListener(", probe_source)
        self.assertIn("setCompositePresentedListener(", probe_source)
        self.assertIn('"host_composite_soak"', probe_source)
        self.assertIn('arguments.getString("soak_minutes"', probe_source)
        self.assertIn('arguments.getString("soak_warmup_seconds"', probe_source)
        for token in (
            "app_rss_kb", "app_pss_kb", "gpu_rss_kb", "gpu_pss_kb",
            "app_fd_count", "gpu_fd_count", "ahb_errors",
            "presented_frames", "composite_frames", "actual_tier", "gpu_stop_result",
        ):
            self.assertIn(token, probe_source)

    def test_load_soak_report_sanitizes_and_feeds_full_signoff(self) -> None:
        runs = [run for workload in ab.VALID_WORKLOADS for run in _make_paired_runs(workload, 10)]
        with tempfile.TemporaryDirectory() as tmp:
            soak_path = Path(tmp) / "soak.json"
            soak_path.write_text(
                json.dumps({
                    "serial": "SENSITIVE_SERIAL",
                    "token": "secret123",
                    "duration_minutes": 30,
                    "anr_count": 0,
                    "egl_vk_error_count": 0,
                    "rss_growth_mb": 4.2,
                    "pss_growth_mb": 3.5,
                    "fd_delta": 1,
                }),
                encoding="utf-8",
            )
            loaded = ab.load_soak_report(soak_path)
            self.assertNotIn("serial", loaded)
            self.assertNotIn("token", loaded)
            summary = ab.evaluate_paired_runs(
                runs, list(ab.VALID_WORKLOADS), expected_rounds=10, soak_report=loaded
            )
            self.assertTrue(summary["sign_off_passed"])

            # Without soak_report, default remains fail-closed SOAK_MISSING.
            missing = ab.evaluate_paired_runs(runs, list(ab.VALID_WORKLOADS), expected_rounds=10)
            self.assertFalse(missing["sign_off_passed"])
            self.assertEqual(["SOAK_MISSING"], missing["soak"]["failure_reasons"])

            bad_path = Path(tmp) / "bad.json"
            bad_path.write_text(json.dumps({"duration_minutes": 30}), encoding="utf-8")
            with self.assertRaisesRegex(ab.Rejected, "INVALID_SOAK_MEASUREMENTS"):
                ab.load_soak_report(bad_path)
            with self.assertRaisesRegex(ab.Rejected, "SOAK_REPORT_NOT_FOUND"):
                ab.load_soak_report(Path(tmp) / "absent.json")

            # run_paired_ab_campaign prefers explicit soak_report over absent payload soak.
            payload = {
                "schema": ab.PROBE_SCHEMA,
                "status": "ok",
                "run_token": "CURRENT_RUN",
                "phase": ab.PROBE_PHASE,
                "skip_stop": False,
                "phases": {ab.PROBE_PHASE: {"workloads": list(ab.VALID_WORKLOADS), "rounds": 10,
                                             "warmup_seconds": 120, "runs_count": len(runs)}},
                "runs": runs,
            }
            fake_adb = FakeAdb({
                ("__INSTRUMENT__",): (0, f"INSTRUMENTATION_RESULT: {ab.PROBE_RESULT_BUNDLE_KEY}={json.dumps(payload)}\n", ""),
                ("shell", "ps", "-A", "-o", "USER,PID,ARGS"): (0, "u0_a1 100 /system/bin/sh\n", ""),
            })
            report = ab.run_paired_ab_campaign(
                fake_adb,
                package=ab.W04_QA_PACKAGE,
                evidence_dir=Path(tmp) / "ev",
                workloads=list(ab.VALID_WORKLOADS),
                rounds=10,
                warmup_seconds=120,
                device_alias="device-4k",
                soak_report=loaded,
            )
            self.assertTrue(report["summary"]["sign_off_passed"])
            self.assertTrue(report["summary"]["soak"]["passed"])


if __name__ == "__main__":
    unittest.main()
