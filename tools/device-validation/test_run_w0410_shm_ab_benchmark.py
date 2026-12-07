#!/usr/bin/env python3
"""Unit tests for tools/device-validation/run_w0410_shm_ab_benchmark.py."""

from __future__ import annotations

import base64
import json
from pathlib import Path
import sys
import tempfile
import unittest

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import run_w0410_shm_ab_benchmark as runner  # noqa: E402


class FakeAdb:
    def __init__(self, responses: dict[tuple[str, ...], tuple[int, str, str]]) -> None:
        self.serial = "TESTSERIAL999"
        self.responses = responses
        self.calls: list[list[str]] = []

    def run(self, argv: list[str], *, timeout: int = 60) -> tuple[int, str, str]:
        self.calls.append(list(argv))
        key = tuple(argv)
        if key in self.responses:
            return self.responses[key]
        # Prefix match for am instrument
        if len(argv) >= 3 and argv[:3] == ["shell", "am", "instrument"]:
            return self.responses.get(("__INSTRUMENT__",), (0, "", ""))
        return (0, "", "")


class TestW0410ShmAbBenchmarkRunner(unittest.TestCase):
    def test_rejects_non_w04_package_and_repo_evidence_dir(self) -> None:
        with self.assertRaises(runner.Rejected):
            runner.validate_w04_qa_package("io.github.nyzeep.orchestella")
        target = runner.validate_w04_qa_package(runner.W04_QA_PACKAGE)
        self.assertEqual(target.app_package, runner.W04_QA_PACKAGE)

        inside_repo = Path(__file__).resolve().parent / "evidence_inside_repo"
        with self.assertRaises(runner.Rejected):
            runner.validate_evidence_dir(inside_repo)

    def test_residual_detection_includes_shm_capture(self) -> None:
        ps = "\n".join([
            "u0_a123 1234 1 0 00:00:00 /usr/local/lib/orchestella/orchestella-shm-capture",
            "u0_a123 1235 1 0 00:00:00 libuml_kernel",
            "u0_a123 1236 1 0 00:00:00 /bin/sh",
        ])
        found = runner.find_residual_processes(ps)
        tokens = {item["token"] for item in found}
        self.assertEqual(tokens, {"orchestella-shm-capture", "libuml_kernel"})

    def test_sanitization_strips_sensitive_data_and_preserves_sha256(self) -> None:
        secret_tok = "a" * 64
        sample = {
            "serial": "SER12345",
            "device_model": "Pixel_99",
            "app_apk_sha256": "b" * 64,
            "note": f"SER12345 model:Pixel_99 ip=192.168.1.42 loop=127.0.0.1 tok={secret_tok}",
        }
        cleaned = runner.sanitize_value(sample, forbidden_literals=("SER12345",))
        self.assertNotIn("serial", cleaned)
        self.assertNotIn("device_model", cleaned)
        self.assertEqual(cleaned["app_apk_sha256"], "b" * 64)
        self.assertNotIn("SER12345", cleaned["note"])
        self.assertNotIn("Pixel_99", cleaned["note"])
        self.assertNotIn("192.168.1.42", cleaned["note"])
        self.assertNotIn(secret_tok, cleaned["note"])
        self.assertIn("127.0.0.1", cleaned["note"])

    def test_paired_summary_rejects_silent_shm_fallback(self) -> None:
        runs = [
            {
                "scenario": "drag",
                "round": 1,
                "requested_mode": "shm",
                "actual_transport": "ZRLE",
                "rx_fps": 20.0,
            },
            {
                "scenario": "drag",
                "round": 1,
                "requested_mode": "zrle",
                "actual_transport": "ZRLE",
                "rx_fps": 20.0,
            },
        ]
        summary = runner.compute_paired_summary(runs, ["drag"], expected_rounds=1)
        self.assertFalse(summary["integrity_ok"])
        self.assertIn("drag:SHM_TRANSPORT_MISMATCH", summary["integrity_errors"])

    def test_paired_summary_rejects_repeated_round(self) -> None:
        pair = [
            dict(scenario="drag", round=1, requested_mode="shm", actual_transport="SHM"),
            dict(scenario="drag", round=1, requested_mode="zrle", actual_transport="ZRLE"),
        ]
        summary = runner.compute_paired_summary(pair * 3, ["drag"], expected_rounds=3)
        self.assertFalse(summary["integrity_ok"])
        self.assertEqual(0, summary["scenarios"]["drag"]["paired_rounds_completed"])

    def test_benchmark_requires_explicit_cleanup_receipts(self) -> None:
        result = runner.evaluate_benchmark(
            {"status": "ok", "teardown": {"stopped": True}}, [],
            {"integrity_ok": True}, {}, [],
        )
        self.assertIn("SHARED_UNMAP_ERRNO_None", result["failure_reason"])
        self.assertIn("SHM_DIR_NOT_CLEANED", result["failure_reason"])

    def test_end_to_end_mock_run_and_stayon_restore(self) -> None:
        run_token = "01234567" * 4
        runs = [
            {
                "scenario": "static",
                "round": 1,
                "pair_order": "AB",
                "position_in_pair": 0,
                "frame_width": 1280,
                "frame_height": 720,
                "requested_mode": "shm",
                "actual_transport": "SHM",
                "rx_frames": 40,
                "rx_fps": 2.0,
                "presented_frames": 40,
                "presented_fps": 2.0,
                "dropped_frames": 0,
                "first_frame_ms": 8.0,
                "switch_to_first_frame_ms": 42.0,
                "frame_interval_p50_ms": 16.0,
                "frame_interval_p95_ms": 17.0,
                "overdue_60hz_pct": 1.0,
                "max_overdue_streak": 1,
                "present_ms": 1.1,
                "input_to_display_p50_ms": 12.0,
                "input_to_display_p95_ms": 18.0,
                "app_cpu_pct": 5.0,
                "uml_cpu_pct": 10.0,
                "gpu_cpu_pct": 0.0,
                "app_pss_mb": 120.0,
                "uml_rss_mb": 200.0,
                "total_pss_mb": 320.0,
                "thermal_start_c": 35.0,
                "thermal_end_c": 35.5,
                "thermal_peak_c": 36.0,
                "shm_dirty_frames": 38,
                "shm_full_frames": 2,
                "shm_invalid_frames": 0,
                "shm_torn_retries": 0,
            },
            {
                "scenario": "static",
                "round": 1,
                "pair_order": "AB",
                "position_in_pair": 1,
                "frame_width": 1280,
                "frame_height": 720,
                "requested_mode": "zrle",
                "actual_transport": "ZRLE",
                "rx_frames": 20,
                "rx_fps": 1.0,
                "presented_frames": 20,
                "presented_fps": 1.0,
                "dropped_frames": 0,
                "first_frame_ms": 15.0,
                "switch_to_first_frame_ms": 80.0,
                "frame_interval_p50_ms": 20.0,
                "frame_interval_p95_ms": 30.0,
                "overdue_60hz_pct": 12.0,
                "max_overdue_streak": 3,
                "present_ms": 2.5,
                "input_to_display_p50_ms": 25.0,
                "input_to_display_p95_ms": 35.0,
                "app_cpu_pct": 12.0,
                "uml_cpu_pct": 20.0,
                "gpu_cpu_pct": 0.0,
                "app_pss_mb": 125.0,
                "uml_rss_mb": 210.0,
                "total_pss_mb": 335.0,
                "thermal_start_c": 35.5,
                "thermal_end_c": 36.0,
                "thermal_peak_c": 36.5,
            },
        ]
        probe_payload = {
            "schema": "orchestella-w04-10-shm-ab-benchmark-v1",
            "run_token": run_token,
            "status": "ok",
            "runs": runs,
            "teardown": {
                "stopped": True,
                "shared_unmap_errno": 0,
                "shm_dir_cleaned": True,
            },
        }
        fake_png = base64.b64encode(runner.PNG_MAGIC + b"\x00" * 16).decode("ascii")
        app_sha = "1" * 64
        test_sha = "2" * 64

        fake_adb = FakeAdb({
            ("shell", "getconf", "PAGESIZE"): (0, "4096\n", ""),
            ("shell", "svc", "power", "stayon", "usb"): (0, "", ""),
            ("shell", "svc", "power", "stayon", "false"): (0, "", ""),
            ("shell", "pm", "path", runner.W04_QA_PACKAGE): (0, "package:/data/app/base.apk\n", ""),
            ("shell", "sha256sum", "/data/app/base.apk"): (0, f"{app_sha}  /data/app/base.apk\n", ""),
            ("shell", "pm", "path", runner.W04_QA_PACKAGE + ".test"): (0, "package:/data/app/test.apk\n", ""),
            ("shell", "sha256sum", "/data/app/test.apk"): (0, f"{test_sha}  /data/app/test.apk\n", ""),
            ("shell", "ps", "-ef"): (0, "UID PID PPID CMD\n", ""),
            ("logcat", "-c"): (0, "", ""),
            ("__INSTRUMENT__",): (
                0,
                f"INSTRUMENTATION_RESULT: {runner.W04_10_RESULT_KEY}={json.dumps(probe_payload)}\n",
                "",
            ),
            ("shell", "run-as", runner.W04_QA_PACKAGE, "cat", runner.W04_10_JSONL_PATH): (
                0,
                "\n".join(json.dumps(r) for r in runs) + "\n",
                "",
            ),
            ("shell", "run-as", runner.W04_QA_PACKAGE, "ls", "files"): (0, "w04-10-shm-desktop.png\n", ""),
            ("shell", "run-as", runner.W04_QA_PACKAGE, "base64", "files/w04-10-shm-desktop.png"): (
                0,
                fake_png,
                "",
            ),
            ("logcat", "-d"): (0, "01-01 00:00:00.000 I OrchestellaShmBench: shm=true frames=60\n", ""),
        })

        with tempfile.TemporaryDirectory() as tmpdir:
            ev_dir = Path(tmpdir) / "w04-10-ev"
            args = runner.build_parser().parse_args([
                "--evidence-dir", str(ev_dir),
                "--rounds", "1",
                "--bench-seconds", "10",
                "--scenarios", "static",
                "--skip-install",
            ])
            rc = runner.run_benchmark(
                args,
                adb_factory=lambda _a: (fake_adb, {"redaction_hints": ["Pixel_99"]}),
                run_token_factory=lambda: run_token,
                sleep_fn=lambda _s: None,
            )
            self.assertEqual(rc, 0)
            self.assertIn(["shell", "svc", "power", "stayon", "false"], fake_adb.calls)
            self.assertTrue((ev_dir / "w04-10-summary.json").is_file())
            self.assertTrue((ev_dir / "w04-10-ab-results.jsonl").is_file())
            self.assertTrue((ev_dir / "w04-10-probe-result.json").is_file())
            self.assertTrue((ev_dir / "candidate-manifest.json").is_file())
            self.assertTrue((ev_dir / "logcat-summary.txt").is_file())
            self.assertTrue((ev_dir / "w04-10-shm-desktop.png").is_file())

            summary = json.loads((ev_dir / "w04-10-summary.json").read_text(encoding="utf-8"))
            self.assertTrue(summary["passed"])
            self.assertEqual(summary["paired_summary"]["scenarios"]["static"]["comparison"]["rx_fps"]["shm_to_zrle_ratio"], 2.0)


if __name__ == "__main__":
    unittest.main()
