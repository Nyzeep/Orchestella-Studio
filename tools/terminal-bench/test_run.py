#!/usr/bin/env python3
"""Offline tests for the terminal frame benchmark gate.

No device, no adb: every case feeds a generated logcat sample or calls the pure
helpers directly. Run with:

    python3 -B -m unittest discover -s tools/terminal-bench -p 'test_*.py'
"""

from __future__ import annotations

import contextlib
import copy
import hashlib
import io
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import run as bench

DEVICE = "Test Model"
ALIAS = "bench-a"
API = 34
FIXTURES_DIR = bench.SCRIPT_DIR / "fixtures"
SYNTHETIC_BASELINE = FIXTURES_DIR / "baseline.ci.json"
GOLDEN_LOG = FIXTURES_DIR / "golden.log"
REPLAY_BUCKET = "ci-replay/34"


def sample_results() -> dict:
    """Synthetic fixtures used only to exercise the parser and the thresholds."""
    return {
        "flood_seq": {
            "fixture": "flood_seq",
            "device": DEVICE,
            "alias": ALIAS,
            "api": API,
            "frames": 500,
            "janky": 10,
            "p50": 9.1,
            "p95": 14.8,
            "p99": 21.3,
            "max": 38.0,
            "fps": 58.2,
            "javaKb": 123,
            "nativeKb": 456,
            "cols": 42,
            "rows": 30,
            "refreshHz": 60.0,
            "durationMs": 10500,
            "drawP95": 5.2,
            "layoutP95": 1.8,
            "dropped": 0,
        },
        "flood_color": {
            "fixture": "flood_color",
            "device": DEVICE,
            "alias": ALIAS,
            "api": API,
            "frames": 400,
            "janky": 4,
            "p50": 8.0,
            "p95": 12.0,
            "p99": 18.0,
            "max": 30.0,
            "fps": 59.0,
            "javaKb": 100,
            "nativeKb": 400,
            "cols": 42,
            "rows": 30,
            "refreshHz": 60.0,
            "durationMs": 8000,
            "drawP95": 4.0,
            "layoutP95": 1.5,
            "dropped": 0,
        },
        "scroll_2000": {
            "fixture": "scroll_2000",
            "device": DEVICE,
            "alias": ALIAS,
            "api": API,
            "frames": 300,
            "janky": 3,
            "p50": 10.0,
            "p95": 16.0,
            "p99": 22.0,
            "max": 40.0,
            "fps": 57.0,
            "javaKb": 90,
            "nativeKb": 380,
            "cols": 42,
            "rows": 30,
            "refreshHz": 60.0,
            "durationMs": 7000,
            "drawP95": 5.0,
            "layoutP95": 2.0,
            "dropped": 0,
        },
        "type_100": {
            "fixture": "type_100",
            "device": DEVICE,
            "alias": ALIAS,
            "api": API,
            "frames": 200,
            "janky": 2,
            "p50": 7.0,
            "p95": 11.0,
            "p99": 15.0,
            "max": 25.0,
            "fps": 60.0,
            "javaKb": 80,
            "nativeKb": 360,
            "cols": 42,
            "rows": 30,
            "refreshHz": 60.0,
            "durationMs": 5000,
            "drawP95": 3.0,
            "layoutP95": 1.0,
            "dropped": 0,
        },
        "resize_font": {
            "fixture": "resize_font",
            "device": DEVICE,
            "alias": ALIAS,
            "api": API,
            "frames": 150,
            "janky": 1,
            "p50": 8.0,
            "p95": 13.0,
            "p99": 17.0,
            "max": 28.0,
            "fps": 59.5,
            "javaKb": 70,
            "nativeKb": 340,
            "cols": 42,
            "rows": 30,
            "refreshHz": 60.0,
            "durationMs": 4000,
            "drawP95": 4.0,
            "layoutP95": 1.5,
            "dropped": 0,
        },
    }


def logcat_text(results: dict, *, done: bool = True, errors: list[dict] | None = None) -> str:
    lines = ["--------- beginning of main"]
    for result in results.values():
        lines.append("I/OE_BENCH ( 4242): " + json.dumps(result))
    for entry in errors or []:
        lines.append("E/OE_BENCH_ERROR ( 4242): " + json.dumps(entry))
    if done:
        lines.append(
            'I/OE_BENCH_DONE ( 4242): {"fixtures":"[flood_seq, flood_color, scroll_2000, '
            'type_100, resize_font]","ok":true}'
        )
    return "\n".join(lines) + "\n"


def baseline_document(results: dict | None = None) -> dict:
    fixtures = {}
    for name, result in (results or sample_results()).items():
        fixtures[name] = {
            key: result[key]
            for key in bench.CAPTURE_FIELDS
            if key in result
        }
    return {
        "schema": bench.SCHEMA,
        "status": "captured",
        "capturedAt": "2026-01-01T00:00:00Z",
        "thresholds": dict(bench.DEFAULT_THRESHOLDS),
        "buckets": {f"{ALIAS}/{API}": {"alias": ALIAS, "api": API, "capturedAt": "2026-01-01T00:00:00Z", "fixtures": fixtures}},
    }


def call_main(argv: list[str]) -> tuple[int, str, str]:
    stdout, stderr = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
        code = bench.main(argv)
    return code, stdout.getvalue(), stderr.getvalue()


class ParseTests(unittest.TestCase):
    def test_brief_sample_parses_five_fixtures_with_types(self) -> None:
        parsed = bench.parse_logcat(logcat_text(sample_results()))

        self.assertTrue(parsed["done"])
        self.assertEqual(parsed["errors"], [])
        self.assertEqual(set(parsed["results"]), set(bench.FIXTURES))
        seq = parsed["results"]["flood_seq"]
        self.assertEqual(seq["device"], DEVICE)
        self.assertIsInstance(seq["api"], int)
        self.assertIsInstance(seq["frames"], int)
        self.assertIsInstance(seq["p95"], float)
        self.assertIsInstance(seq["fps"], float)
        self.assertEqual(seq["janky"], 10)

    def test_crlf_is_tolerated(self) -> None:
        text = logcat_text(sample_results()).replace("\n", "\r\n")
        parsed = bench.parse_logcat(text)

        self.assertTrue(parsed["done"])
        self.assertEqual(len(parsed["results"]), 5)
        self.assertEqual(parsed["results"]["flood_seq"]["p95"], 14.8)

    def test_done_marker_is_not_a_fixture_result(self) -> None:
        done_only = 'I/OE_BENCH_DONE ( 4242): {"fixtures":"[...]","ok":true}\n'
        parsed = bench.parse_logcat(done_only)

        self.assertTrue(parsed["done"])
        self.assertEqual(parsed["results"], {})
        self.assertFalse(bench.is_result_tag("OE_BENCH_DONE"))
        self.assertTrue(bench.is_result_tag("OE_BENCH"))
        self.assertFalse(bench.is_result_tag("OE_BENCH_ERROR"))

    def test_error_marker_is_collected(self) -> None:
        parsed = bench.parse_logcat(
            logcat_text(sample_results(), done=False, errors=[{"fixture": "type_100", "error": "boom"}])
        )

        self.assertFalse(parsed["done"])
        self.assertEqual(parsed["errors"], [{"fixture": "type_100", "error": "boom"}])

    def test_unrelated_lines_are_ignored(self) -> None:
        parsed = bench.parse_logcat("garbage\nD/OE_BENCH_OTHER ( 1): {\"fixture\":\"x\"}\n")

        self.assertEqual(parsed["results"], {})
        self.assertFalse(parsed["done"])


class BaselineTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tempdir = tempfile.TemporaryDirectory()
        self.addCleanup(self.tempdir.cleanup)
        self.root = Path(self.tempdir.name)
        self.baseline_path = self.root / "baseline.json"
        self.logcat_path = self.root / "capture.log"

    def write_baseline(self, document: dict) -> None:
        self.baseline_path.write_text(json.dumps(document, indent=2) + "\n", encoding="utf-8")

    def write_logcat(self, text: str) -> None:
        self.logcat_path.write_text(text, encoding="utf-8")

    def run_gate(self, results: dict, *, extra: list[str] | None = None) -> tuple[int, str, str]:
        self.write_logcat(logcat_text(results))
        return call_main(
            ["--logcat", str(self.logcat_path), "--baseline", str(self.baseline_path)] + (extra or [])
        )

    def test_within_thresholds_exits_zero(self) -> None:
        self.write_baseline(baseline_document())

        code, out, _ = self.run_gate(sample_results())

        self.assertEqual(code, bench.EXIT_OK)
        self.assertIn("RESULT=PASS", out)
        self.assertEqual(
            len([line for line in out.splitlines() if line.startswith(("PASS ", "FAIL "))]), 5
        )

    def test_p95_plus_twenty_percent_fails(self) -> None:
        self.write_baseline(baseline_document())
        measured = sample_results()
        measured["flood_seq"]["p95"] = 17.8  # 14.8 * 1.15 = 17.02

        code, out, _ = self.run_gate(measured)

        self.assertEqual(code, bench.EXIT_REGRESSION)
        self.assertIn("FAIL flood_seq", out)
        self.assertIn("p95", out)

    def test_janky_plus_six_points_fails(self) -> None:
        self.write_baseline(baseline_document())
        measured = sample_results()
        measured["flood_seq"]["janky"] = 40  # 8% vs 2%

        code, out, _ = self.run_gate(measured)

        self.assertEqual(code, bench.EXIT_REGRESSION)
        self.assertIn("FAIL flood_seq", out)
        self.assertIn("janky", out)

    def test_fps_drop_of_four_fails(self) -> None:
        self.write_baseline(baseline_document())
        measured = sample_results()
        measured["flood_seq"]["fps"] = 54.2  # 58.2 - 3.0 = 55.2

        code, out, _ = self.run_gate(measured)

        self.assertEqual(code, bench.EXIT_REGRESSION)
        self.assertIn("FAIL flood_seq", out)
        self.assertIn("fps", out)

    def test_missing_bucket_reports_and_exits_zero(self) -> None:
        document = baseline_document()
        document["buckets"] = {}
        document["status"] = "pending-device"
        self.write_baseline(document)

        code, out, _ = self.run_gate(sample_results())

        self.assertEqual(code, bench.EXIT_OK)
        self.assertIn(f"NO_BASELINE bucket={ALIAS}/{API}", out)

    def test_missing_fixture_in_baseline_is_report_only(self) -> None:
        document = baseline_document()
        fixtures = document["buckets"][f"{ALIAS}/{API}"]["fixtures"]
        del fixtures["flood_color"]
        self.write_baseline(document)

        code, out, _ = self.run_gate(sample_results())

        self.assertEqual(code, bench.EXIT_OK)
        self.assertIn("SKIP flood_color", out)
        self.assertIn("no baseline fixture", out)

    def test_null_metric_in_baseline_is_report_only(self) -> None:
        document = baseline_document()
        document["buckets"][f"{ALIAS}/{API}"]["fixtures"]["flood_seq"]["p95"] = None
        self.write_baseline(document)
        measured = sample_results()
        measured["flood_seq"]["p95"] = 99.0

        code, out, _ = self.run_gate(measured)

        self.assertEqual(code, bench.EXIT_OK)
        # p95 cannot be judged, but janky and fps still are.
        self.assertNotIn("FAIL", out)
        self.assertIn("PASS flood_seq", out)

    def test_missing_fixture_in_capture_is_incomplete(self) -> None:
        self.write_baseline(baseline_document())
        partial = {"flood_seq": sample_results()["flood_seq"]}
        self.write_logcat(logcat_text(partial))

        code, _, err = call_main(
            ["--logcat", str(self.logcat_path), "--baseline", str(self.baseline_path)]
        )

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=BENCH_INCOMPLETE", err)

    def test_bucket_is_selected_by_alias_not_model(self) -> None:
        document = baseline_document()
        document["buckets"][f"{DEVICE}/{API}"] = document["buckets"].pop(f"{ALIAS}/{API}")
        self.write_baseline(document)

        code, out, _ = self.run_gate(sample_results())

        self.assertEqual(code, bench.EXIT_OK)
        self.assertIn(f"NO_BASELINE bucket={ALIAS}/{API}", out)
        self.assertNotIn(f"BUCKET {DEVICE}/{API}", out)

    def test_dry_run_rejects_missing_or_mixed_identity_in_any_fixture(self) -> None:
        self.write_baseline(baseline_document())
        for changed, token in (
            ({"alias": ""}, "ALIAS_REQUIRED"),
            ({"alias": "model with spaces"}, "ALIAS_INVALID"),
            ({"alias": "192.0.2.5"}, "ALIAS_INVALID"),
            ({"alias": "other-alias"}, "ALIAS_MISMATCH"),
            ({"api": API + 1}, "API_MISMATCH"),
        ):
            with self.subTest(changed=changed):
                measured = sample_results()
                measured["resize_font"].update(changed)
                code, out, err = self.run_gate(measured, extra=["--dry-run"])
                self.assertEqual(code, bench.EXIT_ENV, out)
                self.assertIn(f"ERROR={token}", err)
                self.assertNotIn(DEVICE, out + err)
                self.assertNotIn("model with spaces", out + err)
                self.assertNotIn("192.0.2.5", out + err)

    def test_update_baseline_rejects_api_mismatch(self) -> None:
        self.write_baseline(baseline_document())
        self.write_logcat(logcat_text(sample_results()))

        code, _, err = call_main(
            [
                "--update-baseline",
                "--model",
                ALIAS,
                "--api",
                str(API + 1),
                "--baseline",
                str(self.baseline_path),
                "--logcat",
                str(self.logcat_path),
            ]
        )

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=API_MISMATCH", err)

    def test_update_baseline_rejects_alias_mismatch(self) -> None:
        self.write_baseline(baseline_document())
        self.write_logcat(logcat_text(sample_results()))

        code, _, err = call_main(
            [
                "--update-baseline",
                "--model",
                "some-other-alias",
                "--api",
                str(API),
                "--baseline",
                str(self.baseline_path),
                "--logcat",
                str(self.logcat_path),
            ]
        )

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=ALIAS_MISMATCH", err)

    def test_json_out_inside_repository_is_refused(self) -> None:
        self.write_baseline(baseline_document())

        code, _, err = call_main(
            [
                "--logcat",
                str(self.logcat_path),
                "--baseline",
                str(self.baseline_path),
                "--json-out",
                str(bench.REPO_ROOT / "artifacts" / "terminal-bench.json"),
            ]
        )

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=ARTIFACT_ROOT_REJECTED", err)

    def test_legacy_logcat_export_removes_model_and_extra_payload(self) -> None:
        document = baseline_document()
        marker = "UNTRUSTED-EXTRA-PAYLOAD"
        document["buckets"][f"{ALIAS}/{API}"]["capturedAt"] = {"private": marker}
        self.write_baseline(document)
        measured = sample_results()
        measured["flood_seq"]["javaKb"] = marker
        measured["flood_seq"]["unknown"] = {"nested": marker}
        output = self.root / "export.json"

        code, _, err = self.run_gate(measured, extra=["--dry-run", "--json-out", str(output)])

        self.assertEqual(code, bench.EXIT_OK, err)
        raw = output.read_text(encoding="utf-8")
        self.assertNotIn(marker, raw)
        self.assertNotIn(DEVICE, raw)
        self.assertEqual(json.loads(raw)["results"]["flood_seq"]["p95"], 14.8)

    def test_thresholds_are_read_from_the_baseline_file(self) -> None:
        document = baseline_document()
        document["thresholds"]["p95MaxRegressionRatio"] = 0.5
        self.write_baseline(document)
        measured = sample_results()
        measured["flood_seq"]["p95"] = 17.8

        code, _, _ = self.run_gate(measured)

        self.assertEqual(code, bench.EXIT_OK)

    def test_benched_error_exits_two(self) -> None:
        self.write_baseline(baseline_document())
        self.write_logcat(logcat_text(sample_results(), errors=[{"fixture": "type_100", "error": "boom"}]))

        code, out, err = call_main(
            ["--logcat", str(self.logcat_path), "--baseline", str(self.baseline_path)]
        )

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("BENCH_ERROR", out)
        self.assertIn("ERROR=BENCH_ERROR", err)

    def test_empty_capture_exits_two(self) -> None:
        self.write_baseline(baseline_document())
        self.write_logcat("nothing here\n")

        code, _, err = call_main(
            ["--logcat", str(self.logcat_path), "--baseline", str(self.baseline_path)]
        )

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=BENCH_NO_RESULTS", err)

    def test_update_baseline_writes_new_bucket_and_keeps_old(self) -> None:
        document = baseline_document()
        old_bucket = {
            "device": "Old Model",
            "api": 33,
            "capturedAt": "2025-12-01T00:00:00Z",
            "fixtures": {"flood_seq": {"frames": 10, "janky": 1, "p95": 20.0, "fps": 50.0}},
        }
        document["buckets"] = {"Old Model/33": copy.deepcopy(old_bucket)}
        document["status"] = "pending-device"
        document["capturedAt"] = None
        self.write_baseline(document)
        self.write_logcat(logcat_text(sample_results()))

        code, out, err = call_main(
            [
                "--update-baseline",
                "--model",
                ALIAS,
                "--api",
                str(API),
                "--baseline",
                str(self.baseline_path),
                "--logcat",
                str(self.logcat_path),
            ]
        )

        self.assertEqual(code, bench.EXIT_OK, err)
        updated = json.loads(self.baseline_path.read_text(encoding="utf-8"))
        self.assertIn(f"{ALIAS}/{API}", updated["buckets"])
        self.assertEqual(updated["buckets"]["Old Model/33"], old_bucket)
        self.assertEqual(updated["status"], "captured")
        self.assertTrue(updated["capturedAt"].endswith("Z"))
        self.assertEqual(set(updated["buckets"][f"{ALIAS}/{API}"]["fixtures"]), set(bench.FIXTURES))
        self.assertEqual(updated["buckets"][f"{ALIAS}/{API}"]["fixtures"]["flood_seq"]["p95"], 14.8)
        self.assertIn("BASELINE_UPDATE", out)
        self.assertIn("flood_seq.p95:", out)
        self.assertIn("->", out)

    def test_legacy_logcat_cannot_update_a_baseline_inside_a_git_repository(self) -> None:
        project = self.root / "other-checkout"
        (project / ".git").mkdir(parents=True)
        self.baseline_path = project / "baseline.json"
        self.write_baseline(bench.default_baseline())
        before = self.baseline_path.read_bytes()

        code, out, err = self.run_gate(sample_results(), extra=[
            "--update-baseline", "--alias", ALIAS, "--api", str(API),
        ])

        self.assertEqual(code, bench.EXIT_ENV, out)
        self.assertIn("ERROR=BASELINE_REPLAY_READONLY", err)
        self.assertEqual(self.baseline_path.read_bytes(), before)

    def test_legacy_external_import_does_not_satisfy_release_gate(self) -> None:
        document = baseline_document()
        trusted = document["buckets"][f"{ALIAS}/{API}"]
        document["buckets"] = {f"trusted-bench/{API}": dict(trusted, alias="trusted-bench")}
        self.write_baseline(document)
        code, _, err = self.run_gate(sample_results(), extra=[
            "--update-baseline", "--alias", ALIAS, "--api", str(API),
        ])
        self.assertEqual(code, bench.EXIT_OK, err)

        code, out, err = self.run_gate(sample_results(), extra=["--dry-run", "--require-baseline"])
        self.assertEqual(code, bench.EXIT_ENV, out)
        self.assertIn("ERROR=BASELINE_PENDING", err)

    def test_update_baseline_requires_model_and_api(self) -> None:
        self.write_baseline(baseline_document())
        self.write_logcat(logcat_text(sample_results()))

        code, _, err = call_main(
            ["--update-baseline", "--baseline", str(self.baseline_path), "--logcat", str(self.logcat_path)]
        )
        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=MODEL_REQUIRED", err)

        code, _, err = call_main(
            [
                "--update-baseline",
                "--model",
                ALIAS,
                "--baseline",
                str(self.baseline_path),
                "--logcat",
                str(self.logcat_path),
            ]
        )
        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=API_REQUIRED", err)

    def test_bucket_key_sanitizes_slashes(self) -> None:
        self.assertEqual(bench.bucket_key("Model/7", 34), "Model_7/34")
        self.assertEqual(bench.bucket_key(" Model 7 ", 34), "Model 7/34")


class RendererReplayTests(unittest.TestCase):
    def test_canvas_does_not_gate_against_historical_textview(self) -> None:
        with tempfile.TemporaryDirectory() as temp:
            baseline_path = Path(temp) / "baseline.json"
            baseline_path.write_text(json.dumps(baseline_document()), encoding="utf-8")
            logcat = Path(temp) / "canvas.log"
            result = dict(sample_results()["flood_seq"], renderer="canvas", p95=50.0)
            logcat.write_text(logcat_text({"flood_seq": result}), encoding="utf-8")

            code, out, err = call_main([
                "--dry-run", "--renderer", "canvas", "--fixture", "flood_seq",
                "--baseline", str(baseline_path), "--logcat", str(logcat),
            ])

        self.assertEqual(code, bench.EXIT_OK, err)
        self.assertIn(f"NO_BASELINE bucket={ALIAS}/{API}/canvas", out)

    def test_single_logcat_refuses_mixed_renderer_labels(self) -> None:
        with tempfile.TemporaryDirectory() as temp:
            baseline_path = Path(temp) / "baseline.json"
            baseline_path.write_text(json.dumps(baseline_document()), encoding="utf-8")
            logcat = Path(temp) / "mixed.log"
            results = sample_results()
            results["type_100"]["renderer"] = "canvas"
            results["resize_font"]["renderer"] = "textview"
            logcat.write_text(logcat_text(results), encoding="utf-8")
            code, out, err = call_main([
                "--dry-run", "--baseline", str(baseline_path), "--logcat", str(logcat),
            ])

        self.assertEqual(code, bench.EXIT_ENV, out)
        self.assertIn("ERROR=RENDERER_MISMATCH", err)


class PairedReplayTests(unittest.TestCase):
    def setUp(self) -> None:
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.baseline = self.root / "baseline.json"
        self.baseline.write_text(json.dumps(bench.default_baseline()), encoding="utf-8")
        self.replay = self.root / "ab-evidence.json"
        self.report = self.root / "report.json"

    def evidence(self) -> dict:
        digest = "a" * 64
        state = {
            "apkSha256": digest, "api": API, "batteryTempC": 33.0,
            "powerSources": ["usb"], "thermalStatus": 0,
        }
        runs = []
        for index, (renderer, p50, p95, janky, streak, pss) in enumerate((
            ("textview", 20, 40, 0.40, 8, 100),
            ("canvas", 10, 20, 0.10, 2, 90),
            ("canvas", 30, 90, 0.05, 1, None),
            ("textview", 90, 120, 0.10, 3, 180),
        ), 1):
            token = f"{index:032x}"
            result = dict(
                sample_results()["flood_seq"], device=ALIAS, renderer=renderer,
                p50=p50, p95=p95, jankyRatio=janky, maxConsecutiveJanky=streak,
                frameBudgetMs=1000 / 60.0, pssKb=pss, runToken=token, apkSha256=digest,
            )
            done = json.dumps({"runToken": token, "ok": True, "apkSha256": digest})
            runs.append({
                "renderer": renderer, "runToken": token,
                "before": copy.deepcopy(state), "after": copy.deepcopy(state),
                "logcat": logcat_text({"flood_seq": result}, done=False)
                + f"I/OE_BENCH_DONE ( 4242): {done}\n",
            })
        return {
            "schema": "terminal-bench-ab-v1", "package": "io.github.nyzeep.orchestella.qa.w03",
            "alias": ALIAS, "api": API, "apkSha256": digest, "fixture": "flood_seq", "runs": runs,
        }

    def run_replay(self, evidence: dict, *extra: str) -> tuple[int, str, str]:
        self.replay.write_text(json.dumps(evidence), encoding="utf-8")
        return call_main([
            "--dry-run", "--renderer", "both", "--replay", str(self.replay),
            "--baseline", str(self.baseline), "--json-out", str(self.report),
            "--adb", str(self.root / "missing-adb"), *extra,
        ])

    def test_dry_run_replays_ab_ba_and_reports_median_of_within_pair_changes(self) -> None:
        code, out, err = self.run_replay(self.evidence())

        self.assertEqual(code, bench.EXIT_OK, err)
        self.assertIn("AB_COMPARE flood_seq", out)
        row = json.loads(self.report.read_text(encoding="utf-8"))["comparison"]["flood_seq"]
        self.assertAlmostEqual(row["p50ImprovementRatio"], 2.5)
        self.assertAlmostEqual(row["p95ReductionPercent"], 37.5)
        self.assertAlmostEqual(row["jankyReductionPoints"], 17.5)
        self.assertEqual(row["maxConsecutiveJanky"], {"textview": 5.5, "canvas": 1.5, "reduction": 4})
        self.assertEqual(row["pssDeltaKb"], -10)
        self.assertEqual(row["pssPairs"], 1)

    def test_paired_export_rebuilds_allowed_fields_and_current_token_records(self) -> None:
        marker = "UNTRUSTED-EXTRA-PAYLOAD"
        evidence = self.evidence()
        evidence["unknown"] = {"secret": marker}
        evidence["capturedAt"] = marker
        evidence["comparison"] = {"flood_seq": {"p50ImprovementRatio": 99, "secret": marker}}
        run = evidence["runs"][0]
        run["unknown"] = marker
        run["before"]["unknown"] = marker
        run["after"]["observedAt"] = marker
        lines = [f"D/unrelated ( 50): {marker}"]
        for line in run["logcat"].splitlines():
            if line.startswith(("I/OE_BENCH (", "I/OE_BENCH_DONE (")):
                prefix, payload = line.split(": ", 1)
                payload = json.loads(payload)
                payload.update(private={"other": marker}, device=marker, javaKb=marker)
                lines.append(f"{prefix}: {json.dumps(payload)}")
        run["logcat"] = "\n".join(lines)
        directory = self.root / "clean-export"

        code, out, err = self.run_replay(evidence, "--out-dir", str(directory))

        self.assertEqual(code, bench.EXIT_OK, err)
        self.assertNotIn(marker, out + err)
        for output in (self.report, directory / "ab-evidence.json"):
            raw = output.read_text(encoding="utf-8")
            self.assertNotIn(marker, raw)
            cleaned = json.loads(raw)
            self.assertEqual(cleaned["comparison"]["flood_seq"]["p50ImprovementRatio"], 2.5)
            abridged = cleaned["runs"][0]["logcat"].splitlines()
            self.assertEqual(len(abridged), 2)
            self.assertTrue(all(run["runToken"] in line for line in abridged))
        replay_code, _, replay_error = call_main([
            "--dry-run", "--replay", str(self.report), "--baseline", str(self.baseline),
        ])
        self.assertEqual(replay_code, bench.EXIT_OK, replay_error)

    def test_replay_rejects_an_ipv4_alias_in_evidence_or_result(self) -> None:
        address = "192.0.2.5"
        for in_envelope in (True, False):
            with self.subTest(in_envelope=in_envelope):
                evidence = self.evidence()
                if in_envelope:
                    evidence["alias"] = address
                else:
                    run = evidence["runs"][-1]
                    run["logcat"] = run["logcat"].replace(f'"alias": "{ALIAS}"', f'"alias": "{address}"')

                code, out, err = self.run_replay(evidence)

                self.assertEqual(code, bench.EXIT_ENV)
                self.assertIn("ERROR=ALIAS_INVALID", err)
                self.assertNotIn(address, out + err)
                self.assertFalse(self.report.exists())

    def test_replay_refuses_mixed_candidate_or_device_conditions(self) -> None:
        cases = (
            ("apkSha256", "b" * 64, "APK_MISMATCH"),
            ("apkSha256", None, "APK_MISMATCH"),
            ("api", API + 1, "API_MISMATCH"),
            ("batteryTempC", 35.1, "THERMAL_MISMATCH"),
            ("thermalStatus", 1, "THERMAL_MISMATCH"),
            ("powerSources", [], "POWER_MISMATCH"),
        )
        for field, value, token in cases:
            with self.subTest(field=field, value=value):
                evidence = self.evidence()
                evidence["runs"][-1]["after"][field] = value
                code, out, err = self.run_replay(evidence)
                self.assertEqual(code, bench.EXIT_ENV, out)
                self.assertIn(f"ERROR={token}", err)
                self.assertFalse(self.report.exists())

    def test_replay_refuses_spliced_candidate_logs_even_if_the_run_token_matches(self) -> None:
        other_candidate = "c" * 64
        for tags in ({"OE_BENCH"}, {"OE_BENCH_DONE"}, {"OE_BENCH", "OE_BENCH_DONE"}):
            with self.subTest(tags=tags):
                evidence = self.evidence()
                canvas = evidence["runs"][1]
                # Replace the run's output with another APK's records, already relabeled with the expected token.
                spliced = canvas["logcat"].replace(evidence["apkSha256"], other_candidate)
                canvas["logcat"] = "\n".join(
                    replacement if any(original.startswith(f"I/{tag} (") for tag in tags) else original
                    for original, replacement in zip(canvas["logcat"].splitlines(), spliced.splitlines())
                )

                code, out, err = self.run_replay(evidence)

                self.assertEqual(code, bench.EXIT_ENV, out)
                self.assertIn("ERROR=APK_MISMATCH", err)
                self.assertFalse(self.report.exists())

    def test_paired_replay_requires_the_activity_digest_in_every_result_and_done(self) -> None:
        evidence = self.evidence()
        digest_text = f', "apkSha256": "{evidence["apkSha256"]}"'
        for tag in ("I/OE_BENCH (", "I/OE_BENCH_DONE ("):
            with self.subTest(tag=tag):
                damaged = copy.deepcopy(evidence)
                run = damaged["runs"][0]
                run["logcat"] = "\n".join(
                    line.replace(digest_text, "") if line.startswith(tag) else line
                    for line in run["logcat"].splitlines()
                )
                code, out, err = self.run_replay(damaged)
                self.assertEqual(code, bench.EXIT_ENV, out)
                self.assertIn("ERROR=APK_MISMATCH", err)
                self.assertFalse(self.report.exists())

    def test_replay_refuses_a_different_refresh_tier_even_with_a_valid_frame_budget(self) -> None:
        evidence = self.evidence()
        evidence["runs"][1]["logcat"] = evidence["runs"][1]["logcat"].replace(
            '"refreshHz": 60.0', '"refreshHz": 120.0'
        ).replace('"frameBudgetMs": 16.666666666666668', '"frameBudgetMs": 8.333333333333334')

        code, out, err = self.run_replay(evidence)

        self.assertEqual(code, bench.EXIT_ENV, out)
        self.assertIn("ERROR=REFRESH_MISMATCH", err)
        self.assertFalse(self.report.exists())

    def test_replay_refuses_an_ab_ab_sequence_or_a_mislabeled_activity(self) -> None:
        evidence = self.evidence()
        evidence["runs"][2:] = reversed(evidence["runs"][2:])
        code, out, err = self.run_replay(evidence)
        self.assertEqual(code, bench.EXIT_ENV, out)
        self.assertIn("ERROR=AB_ORDER_MISMATCH", err)

        evidence = self.evidence()
        canvas = evidence["runs"][1]
        canvas["logcat"] = canvas["logcat"].replace('"renderer": "canvas"', '"renderer": "textview"')
        code, out, err = self.run_replay(evidence)
        self.assertEqual(code, bench.EXIT_ENV, out)
        self.assertIn("ERROR=RENDERER_MISMATCH", err)
        self.assertFalse(self.report.exists())

    def test_replay_refuses_completion_from_a_different_process(self) -> None:
        evidence = self.evidence()
        canvas = evidence["runs"][1]
        canvas["logcat"] = canvas["logcat"].replace("DONE ( 4242)", "DONE ( 4243)")

        code, out, err = self.run_replay(evidence)

        self.assertEqual(code, bench.EXIT_ENV, out)
        self.assertIn("ERROR=BENCH_MIXED_RUNS", err)
        self.assertFalse(self.report.exists())

    def test_required_baseline_judges_both_renderers_in_their_own_buckets(self) -> None:
        baseline = baseline_document()
        tv = baseline["buckets"][f"{ALIAS}/{API}"]["fixtures"]["flood_seq"]
        tv.update(p95=100, refreshHz=60)
        self.baseline.write_text(json.dumps(baseline), encoding="utf-8")

        code, out, err = self.run_replay(self.evidence(), "--require-baseline")

        self.assertEqual(code, bench.EXIT_ENV, out)
        self.assertIn("ERROR=BASELINE_PENDING", err)
        self.assertIn(f"{ALIAS}/{API}/canvas", err)

        canvas = dict(tv, p95=40)
        baseline["buckets"][f"{ALIAS}/{API}/canvas"] = {
            "alias": ALIAS, "api": API, "renderer": "canvas", "fixtures": {"flood_seq": canvas},
        }
        self.baseline.write_text(json.dumps(baseline), encoding="utf-8")
        code, out, err = self.run_replay(self.evidence(), "--require-baseline")
        self.assertEqual(code, bench.EXIT_REGRESSION, err)
        self.assertIn("RESULT=REGRESSION failures=1", out)

    def test_saved_paired_evidence_cannot_write_a_baseline(self) -> None:
        self.replay.write_text(json.dumps(self.evidence()), encoding="utf-8")
        original = self.baseline.read_bytes()
        code, out, err = call_main([
            "--replay", str(self.replay), "--baseline", str(self.baseline),
            "--update-baseline", "--alias", ALIAS, "--api", str(API),
        ])

        self.assertEqual(code, bench.EXIT_ENV, out)
        self.assertIn("ERROR=BASELINE_REPLAY_READONLY", err)
        self.assertEqual(self.baseline.read_bytes(), original)

    def test_artifacts_cannot_enter_specs_git_checkouts_worktrees_or_bare_repos(self) -> None:
        studio = self.root / "Orchestella_dev"
        studio.mkdir()
        specs = self.root / "Orchestella_spec"
        specs.mkdir()
        checkout = self.root / "checkout"
        (checkout / ".git").mkdir(parents=True)
        worktree = self.root / "worktree"
        worktree.mkdir()
        (worktree / ".git").write_text("gitdir: ../checkout/.git/worktrees/linked\n", encoding="utf-8")
        bare = self.root / "remote.git"
        (bare / "objects").mkdir(parents=True)
        (bare / "refs").mkdir()
        (bare / "HEAD").write_text("ref: refs/heads/main\n", encoding="utf-8")

        with patch.object(bench, "REPO_ROOT", studio):
            for repo in (specs, checkout, worktree, bare):
                with self.subTest(repo=repo.name):
                    code, out, err = self.run_replay(self.evidence(), "--json-out", str(repo / "proof.json"))
                    self.assertEqual(code, bench.EXIT_ENV, out)
                    self.assertIn("ERROR=ARTIFACT_ROOT_REJECTED", err)
                    self.assertFalse((repo / "proof.json").exists())

    def test_artifact_paths_resolve_aliases_into_git_and_specs(self) -> None:
        studio = self.root / "Orchestella_dev"
        studio.mkdir()
        specs = self.root / "Orchestella_spec"
        specs.mkdir()
        checkout = self.root / "checkout"
        (checkout / ".git").mkdir(parents=True)
        for repo in (checkout, specs):
            alias = self.root / (repo.name + "-alias")
            try:
                if os.name == "nt":
                    import _winapi

                    _winapi.CreateJunction(str(repo), str(alias))
                else:
                    alias.symlink_to(repo, target_is_directory=True)
            except OSError as error:
                self.skipTest(f"directory symlink unavailable: {error}")
            with self.subTest(repo=repo.name), patch.object(bench, "REPO_ROOT", studio):
                code, out, err = self.run_replay(self.evidence(), "--out-dir", str(alias / "new-evidence"))
                self.assertEqual(code, bench.EXIT_ENV, out)
                self.assertIn("ERROR=ARTIFACT_ROOT_REJECTED", err)
                self.assertFalse((repo / "new-evidence").exists())


class FakeBenchAdb:
    serial = "synthetic-device"
    package = "io.github.nyzeep.orchestella.qa.w03"
    base_apk = "/data/app/~~fixture==/qa-fixture==/base.apk"

    def __init__(self, apk: Path) -> None:
        self.digest = hashlib.sha256(apk.read_bytes()).hexdigest()
        self.swap_candidate = False
        self.unplug_after_launch = False
        self.mixed_activity_digest = False
        self.staged_apk_bytes = None
        self.commands = []
        self.launches = []
        self.logcat = "I/OE_BENCH_DONE ( 4241): " + json.dumps({"runToken": "0" * 32, "ok": True}) + "\n"

    def __call__(self, cmd: list[str], **kwargs) -> subprocess.CompletedProcess:
        if cmd[1:3] != ["-s", self.serial]:
            raise AssertionError(f"ADB command did not pin the synthetic device: {cmd}")
        args = tuple(cmd[3:])
        self.commands.append(args)
        output = ""
        if args == ("get-state",):
            output = "device"
        elif args[:1] == ("install",):
            self.staged_apk_bytes = Path(args[-1]).read_bytes()
            output = "Success"
        elif args == ("shell", "pm", "path", self.package):
            output = f"package:{self.base_apk}"
        elif args == ("shell", "sha256sum", self.base_apk):
            digest = "b" * 64 if self.swap_candidate and self.launches else self.digest
            output = f"{digest}  {self.base_apk}"
        elif args == ("shell", "getprop", "ro.build.version.sdk"):
            output = str(API)
        elif args == ("shell", "dumpsys", "battery"):
            usb = "false" if self.unplug_after_launch and self.launches else "true"
            output = f"AC powered: false\nUSB powered: {usb}\nWireless powered: false\n  temperature: 332\n"
        elif args == ("shell", "dumpsys", "thermalservice"):
            output = "IsStatusOverride: false\nThermal Status: 0\nHAL Ready: true"
        elif args == ("shell", "am", "force-stop", self.package):
            pass
        elif args[:3] == ("shell", "am", "start"):
            renderer = args[args.index("renderer") + 1] if "renderer" in args else "textview"
            token = args[args.index("runToken") + 1]
            if args[args.index("-n") + 1] != f"{self.package}/{bench.ACTIVITY_CLASS}":
                raise AssertionError("unexpected applicationId or Activity class")
            self.launches.append(renderer)
            result = dict(
                sample_results()["flood_seq"], device=ALIAS, alias=args[args.index("alias") + 1],
                renderer=renderer, jankyRatio=0.08, frameBudgetMs=1000 / 60.0,
                maxConsecutiveJanky=4, pssKb=100, runToken=token, apkSha256=self.digest,
            )
            self.logcat += logcat_text({"flood_seq": result}, done=False)
            self.logcat += "I/OE_BENCH_DONE ( 4242): " + json.dumps({
                "runToken": token, "ok": True, "apkSha256": "c" * 64 if self.mixed_activity_digest else self.digest,
            }) + "\n"
        elif args[:2] == ("logcat", "-d"):
            output = self.logcat
        else:
            raise AssertionError(f"unexpected ADB arguments: {args}")
        return subprocess.CompletedProcess(cmd, 0, output, "")


class FakeApkAnalyzer:
    def __init__(self, path: Path, package: str) -> None:
        self.path = path
        self.package = package
        self.debuggable = "true"
        self.inspected = []
        self.on_inspect = None

    def __call__(self, cmd: list[str]) -> subprocess.CompletedProcess:
        tool, topic, operation, apk = cmd
        if tool != str(self.path) or topic != "manifest":
            raise AssertionError(f"unexpected Android SDK tool command: {cmd}")
        self.inspected.append((Path(apk), Path(apk).read_bytes()))
        if self.on_inspect is not None:
            self.on_inspect(operation)
        output = {"application-id": self.package, "debuggable": self.debuggable}[operation]
        return subprocess.CompletedProcess(cmd, 0, output + "\n", "")


class PairedDeviceTests(unittest.TestCase):
    def setUp(self) -> None:
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.adb = self.root / "fake-adb"
        self.adb.touch()
        self.apk = self.root / "candidate.apk"
        self.apk.write_bytes(b"synthetic candidate")
        self.fake = FakeBenchAdb(self.apk)
        analyzer = self.root / "apkanalyzer"
        analyzer.touch()
        self.analyzer = FakeApkAnalyzer(analyzer, self.fake.package)
        self.baseline = self.root / "baseline.json"
        self.baseline.write_text(json.dumps(bench.default_baseline()), encoding="utf-8")
        self.out_dir = self.root / "ab-run"

    def run_device(
        self, *extra: str, renderer: str = "both", explicit_package: bool = True,
    ) -> tuple[int, str, str]:
        def run_command(cmd, **kwargs):
            if cmd[0] == str(self.analyzer.path):
                return self.analyzer(cmd)
            return self.fake(cmd, **kwargs)

        pair_options = ["--ab-pairs", "2", "--out-dir", str(self.out_dir)] if renderer == "both" else []
        package_option = ["--package", self.fake.package] if explicit_package else []
        with patch.object(bench.subprocess, "run", side_effect=run_command), patch.dict(
            bench.os.environ, {"APKANALYZER": str(self.analyzer.path)},
        ):
            return call_main([
                "--renderer", renderer, "--fixture", "flood_seq", "--alias", ALIAS,
                "--baseline", str(self.baseline), "--adb", str(self.adb), "--serial", self.fake.serial,
                "--apk", str(self.apk), *package_option, *pair_options, *extra,
            ])

    def test_wrong_candidate_application_id_causes_zero_adb_calls_for_any_renderer(self) -> None:
        self.analyzer.package = "io.github.nyzeep.orchestella"
        for renderer in ("both", "textview", "canvas"):
            with self.subTest(renderer=renderer):
                code, out, err = self.run_device(renderer=renderer)

                self.assertEqual(code, bench.EXIT_ENV, out)
                self.assertIn("ERROR=APK_PACKAGE_MISMATCH", err)
                self.assertEqual(self.fake.commands, [])
                self.assertFalse(self.out_dir.exists())

    def test_live_requires_an_explicit_isolated_package_and_a_debuggable_apk(self) -> None:
        for options, switches, token in (
            ([], {"explicit_package": False}, "LIVE_PACKAGE_REQUIRED"),
            (["--package", "io.github.nyzeep.orchestella"], {}, "LIVE_PACKAGE_REQUIRED"),
            (["--package", "io.github.nyzeep.orchestella.qa.w03.test"], {}, "LIVE_PACKAGE_REQUIRED"),
            ([], {}, "APK_NOT_DEBUGGABLE"),
            (["--no-install"], {}, "APK_NOT_DEBUGGABLE"),
        ):
            with self.subTest(options=options, switches=switches):
                self.analyzer.debuggable = "false"
                code, out, err = self.run_device(*options, **switches)
                self.assertEqual(code, bench.EXIT_ENV, out)
                self.assertIn(f"ERROR={token}", err)
                self.assertEqual(self.fake.commands, [])

    def test_single_renderer_installs_the_same_bytes_inspected_before_candidate_replacement(self) -> None:
        self.fake.package = self.analyzer.package = "io.github.nyzeep.orchestella.dev"
        original = self.apk.read_bytes()
        def replace_original(operation):
            if operation == "debuggable":
                self.apk.write_bytes(b"replacement candidate")

        self.analyzer.on_inspect = replace_original
        code, out, err = self.run_device(renderer="canvas")

        self.assertEqual(code, bench.EXIT_OK, err)
        self.assertEqual(self.fake.launches, ["canvas"])
        self.assertEqual(self.fake.staged_apk_bytes, original)
        self.assertIn(f"NO_BASELINE bucket={ALIAS}/{API}/canvas", out)

    def test_live_pair_rejects_wrong_activity_digest_with_correct_installed_snapshots(self) -> None:
        self.fake.mixed_activity_digest = True

        code, out, err = self.run_device("--no-install")

        self.assertEqual(code, bench.EXIT_ENV, out)
        self.assertIn("ERROR=APK_MISMATCH", err)
        self.assertEqual(self.fake.launches, ["textview"])
        self.assertFalse(self.out_dir.exists())

    def test_live_pair_installs_once_launches_ab_ba_and_writes_replayable_evidence(self) -> None:
        code, out, err = self.run_device()

        self.assertEqual(code, bench.EXIT_OK, err)
        self.assertEqual(self.fake.launches, ["textview", "canvas", "canvas", "textview"])
        installs = [args for args in self.fake.commands if args[0] == "install"]
        staged_apk, inspected_bytes = self.analyzer.inspected[0]
        self.assertNotEqual(staged_apk, self.apk)
        self.assertEqual(inspected_bytes, self.apk.read_bytes())
        self.assertEqual(installs, [("install", "-r", "-t", str(staged_apk))])
        self.assertFalse(staged_apk.exists())
        self.assertEqual(self.fake.commands.count(("shell", "sha256sum", self.fake.base_apk)), 8)
        self.assertNotIn(self.fake.serial, out + err)

        proof = self.out_dir / "ab-evidence.json"
        evidence = json.loads(proof.read_text(encoding="utf-8"))
        self.assertEqual(evidence["apkSha256"], self.fake.digest)
        self.assertNotIn(self.fake.serial, json.dumps(evidence))
        self.assertNotIn("0" * 32, json.dumps(evidence))
        with patch.object(bench.subprocess, "run", side_effect=AssertionError("replay invoked adb")):
            replay, replay_out, replay_err = call_main([
                "--dry-run", "--replay", str(proof), "--baseline", str(self.baseline),
            ])
        self.assertEqual(replay, bench.EXIT_OK, replay_err)
        self.assertIn("AB_COMPARE flood_seq pairs=2", replay_out)

    def test_live_pair_refuses_a_swapped_candidate_before_starting_the_second_run(self) -> None:
        self.fake.swap_candidate = True

        code, _, err = self.run_device("--no-install")

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=APK_MISMATCH", err)
        self.assertEqual(self.fake.launches, ["textview"])
        self.assertFalse(any(args[0] == "install" for args in self.fake.commands))
        self.assertFalse(self.out_dir.exists())

    def test_live_pair_rejects_using_the_adb_serial_as_alias_before_installing(self) -> None:
        code, out, err = self.run_device("--alias", self.fake.serial)

        self.assertEqual(code, bench.EXIT_ENV, out)
        self.assertIn("ERROR=ALIAS_INVALID", err)
        self.assertNotIn(self.fake.serial, out + err)
        self.assertEqual(self.fake.commands, [("get-state",)])

    def test_live_pair_rejects_the_ipv4_part_of_the_wireless_serial_before_adb(self) -> None:
        address = "192.0.2.5"
        self.fake.serial = f"{address}:5555"

        code, out, err = self.run_device("--alias", address)

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=ALIAS_INVALID", err)
        self.assertNotIn(address, out + err)
        self.assertEqual(self.fake.commands, [])
        self.assertFalse(self.out_dir.exists())

    def test_live_pair_stops_before_launching_the_other_renderer_when_power_changes(self) -> None:
        self.fake.unplug_after_launch = True

        code, _, err = self.run_device("--no-install")

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=POWER_MISMATCH", err)
        self.assertEqual(self.fake.launches, ["textview"])
        self.assertFalse(self.out_dir.exists())

    def test_live_pair_updates_both_renderer_buckets_and_preserves_historical_v1(self) -> None:
        legacy = baseline_document()
        self.baseline.write_text(json.dumps(legacy), encoding="utf-8")

        code, out, err = self.run_device("--no-install", "--update-baseline", "--api", str(API))

        self.assertEqual(code, bench.EXIT_OK, err)
        self.assertIn(f"BASELINE_UPDATE bucket={ALIAS}/{API}/canvas", out)
        document = json.loads(self.baseline.read_text(encoding="utf-8"))
        self.assertEqual(document["schema"], legacy["schema"])
        self.assertEqual(document["buckets"][f"{ALIAS}/{API}"], legacy["buckets"][f"{ALIAS}/{API}"])
        for renderer in ("textview", "canvas"):
            bucket = document["buckets"][f"{ALIAS}/{API}/{renderer}"]
            self.assertEqual(bucket["renderer"], renderer)
            fixture = bucket["fixtures"]["flood_seq"]
            self.assertEqual(fixture["apkSha256"], self.fake.digest)
            self.assertEqual(fixture["abPairs"], 2)
            self.assertEqual(fixture["frames"], 1000)
            self.assertEqual(fixture["p95"], 14.8)
            self.assertEqual(fixture["pssKb"], 100)

    def test_live_pair_leaves_both_buckets_untouched_if_one_refresh_tier_conflicts(self) -> None:
        legacy = baseline_document()
        legacy["buckets"][f"{ALIAS}/{API}/canvas"] = {
            "renderer": "canvas", "fixtures": {"resize_font": {"refreshHz": 120}},
        }
        self.baseline.write_text(json.dumps(legacy), encoding="utf-8")
        original = self.baseline.read_bytes()

        code, _, err = self.run_device("--no-install", "--update-baseline", "--api", str(API))

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=REFRESH_MISMATCH", err)
        self.assertEqual(self.baseline.read_bytes(), original)

    def test_live_partial_capture_does_not_promote_previous_offline_fixtures(self) -> None:
        document = baseline_document()
        key = f"{ALIAS}/{API}/canvas"
        document["buckets"][key] = {
            "renderer": "canvas", "source": "legacy-logcat",
            "fixtures": {"resize_font": {"p95": 10.0}},
        }
        self.baseline.write_text(json.dumps(document), encoding="utf-8")

        code, _, err = self.run_device(
            "--no-install", "--update-baseline", "--api", str(API), renderer="canvas",
        )

        self.assertEqual(code, bench.EXIT_OK, err)
        current = json.loads(self.baseline.read_text(encoding="utf-8"))["buckets"][key]
        self.assertNotIn("source", current)
        self.assertEqual(set(current["fixtures"]), {"flood_seq"})


class DryRunTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tempdir = tempfile.TemporaryDirectory()
        self.addCleanup(self.tempdir.cleanup)
        self.root = Path(self.tempdir.name)
        self.baseline_path = self.root / "baseline.json"

    def test_dry_run_all_needs_no_device_or_apk(self) -> None:
        self.baseline_path.write_text(json.dumps(bench.default_baseline()), encoding="utf-8")

        code, out, err = call_main(
            [
                "--dry-run",
                "--fixture",
                "all",
                "--baseline",
                str(self.baseline_path),
                "--adb",
                str(self.root / "no-such-adb"),
            ]
        )

        self.assertEqual(code, bench.EXIT_OK, err)
        self.assertIn("PLAN fixture=all", out)
        self.assertIn("mode=dry-run", out)
        self.assertIn("DRY_RUN no measurements", out)
        self.assertIn("ADB_UNAVAILABLE", out)

    def test_paired_dry_run_plans_alternation_and_points_to_paired_evidence(self) -> None:
        self.baseline_path.write_text(json.dumps(bench.default_baseline()), encoding="utf-8")
        with patch.object(bench.subprocess, "run", side_effect=AssertionError("dry run invoked adb")):
            code, out, err = call_main([
                "--dry-run", "--renderer", "both", "--ab-pairs", "3", "--baseline", str(self.baseline_path),
            ])

        self.assertEqual(code, bench.EXIT_OK, err)
        self.assertIn("AB_PLAN pairs=3 order=AB/BA", out)
        self.assertIn("--replay FILE", out)

    def test_dry_run_rejects_ipv4_literals_and_preserves_non_address_aliases(self) -> None:
        self.baseline_path.write_text(json.dumps(bench.default_baseline()), encoding="utf-8")
        for alias, status in (
            ("192.0.2.5", bench.EXIT_ENV),
            ("192.000.002.005", bench.EXIT_ENV),
            ("255.255.255.255", bench.EXIT_ENV),
            ("bench.35.a-2", bench.EXIT_OK),
            ("256.0.2.5", bench.EXIT_OK),
        ):
            with self.subTest(alias=alias):
                code, out, err = call_main([
                    "--dry-run", "--model", alias, "--baseline", str(self.baseline_path),
                ])

                self.assertEqual(code, status)
                if status == bench.EXIT_ENV:
                    self.assertIn("ERROR=ALIAS_INVALID", err)
                    self.assertNotIn(alias, out + err)

    def test_dry_run_with_logcat_still_judges(self) -> None:
        baseline = baseline_document()
        self.baseline_path.write_text(json.dumps(baseline), encoding="utf-8")
        measured = sample_results()
        measured["flood_seq"]["p95"] = 17.8
        logcat_path = self.root / "capture.log"
        logcat_path.write_text(logcat_text(measured), encoding="utf-8")

        code, out, _ = call_main(
            [
                "--dry-run",
                "--fixture",
                "all",
                "--baseline",
                str(self.baseline_path),
                "--logcat",
                str(logcat_path),
            ]
        )

        self.assertEqual(code, bench.EXIT_REGRESSION)
        self.assertIn("FAIL flood_seq", out)

    def test_missing_baseline_is_an_environment_error(self) -> None:
        code, _, err = call_main(
            ["--dry-run", "--baseline", str(self.root / "absent.json")]
        )

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=BASELINE_MISSING", err)


def synthetic_baseline_document() -> dict:
    """Load the committed CI replay baseline (synthetic, never a device capture)."""
    return json.loads(SYNTHETIC_BASELINE.read_text(encoding="utf-8"))


class SyntheticReplayTests(unittest.TestCase):
    """The offline replay must judge instead of only printing a report."""

    def setUp(self) -> None:
        self.tempdir = tempfile.TemporaryDirectory()
        self.addCleanup(self.tempdir.cleanup)
        self.root = Path(self.tempdir.name)

    def replay(self, baseline_path: Path) -> tuple[int, str, str]:
        return call_main(
            [
                "--dry-run",
                "--fixture",
                "all",
                "--baseline",
                str(baseline_path),
                "--logcat",
                str(GOLDEN_LOG),
            ]
        )

    def test_golden_replay_against_synthetic_baseline_passes(self) -> None:
        code, out, err = self.replay(SYNTHETIC_BASELINE)

        self.assertEqual(code, bench.EXIT_OK, err)
        self.assertIn(f"BUCKET {REPLAY_BUCKET}", out)
        self.assertEqual(
            len([line for line in out.splitlines() if line.startswith("PASS ")]), 5
        )
        self.assertIn("RESULT=PASS judged=5", out)

    def test_p95_plus_twenty_percent_replay_exits_one(self) -> None:
        """The golden log degraded by 20% must be a regression, not a report."""
        marker = "I/OE_BENCH ( 4242): "
        lines = []
        for line in GOLDEN_LOG.read_text(encoding="utf-8").splitlines():
            if line.startswith(marker):
                payload = json.loads(line[len(marker):])
                payload["p95"] = round(payload["p95"] * 1.2, 3)
                line = marker + json.dumps(payload)
            lines.append(line)
        degraded = self.root / "golden.degraded.log"
        degraded.write_text("\n".join(lines) + "\n", encoding="utf-8")

        code, out, _ = call_main(
            [
                "--dry-run",
                "--fixture",
                "all",
                "--baseline",
                str(SYNTHETIC_BASELINE),
                "--logcat",
                str(degraded),
            ]
        )

        self.assertEqual(code, bench.EXIT_REGRESSION)
        self.assertIn("RESULT=REGRESSION failures=5", out)
        self.assertEqual(
            len([line for line in out.splitlines() if line.startswith("FAIL ")]), 5
        )

    def test_synthetic_fixture_is_marked_and_covers_every_fixture(self) -> None:
        synthetic = synthetic_baseline_document()

        self.assertTrue(synthetic["synthetic"])
        self.assertEqual(synthetic["status"], "synthetic")
        self.assertEqual(SYNTHETIC_BASELINE.name, "baseline.ci.json")
        self.assertEqual(
            set(synthetic["buckets"][REPLAY_BUCKET]["fixtures"]), set(bench.FIXTURES)
        )


class RequireBaselineTests(unittest.TestCase):
    """``--require-baseline`` is the release gate; the default stays report-only."""

    def setUp(self) -> None:
        self.tempdir = tempfile.TemporaryDirectory()
        self.addCleanup(self.tempdir.cleanup)
        self.root = Path(self.tempdir.name)
        self.baseline_path = self.root / "baseline.json"

    def write_baseline(self, document: dict) -> None:
        self.baseline_path.write_text(json.dumps(document), encoding="utf-8")

    def captured_document(self) -> dict:
        document = synthetic_baseline_document()
        document.pop("synthetic")
        document["status"] = "captured"
        return document

    def run_gate(self, *, extra: list[str] | None = None) -> tuple[int, str, str]:
        return call_main(
            [
                "--dry-run",
                "--fixture",
                "all",
                "--baseline",
                str(self.baseline_path),
                "--logcat",
                str(GOLDEN_LOG),
            ]
            + (extra or [])
        )

    def test_require_baseline_rejects_pending_device(self) -> None:
        self.write_baseline(bench.default_baseline())

        code, _, err = self.run_gate(extra=["--require-baseline"])

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=BASELINE_PENDING", err)
        self.assertIn("pending-device", err)

    def test_require_baseline_rejects_empty_buckets(self) -> None:
        document = baseline_document()
        document["buckets"] = {}
        self.write_baseline(document)

        code, _, err = self.run_gate(extra=["--require-baseline"])

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=BASELINE_PENDING", err)

    def test_require_baseline_rejects_synthetic_fixture(self) -> None:
        code, _, err = call_main(
            [
                "--dry-run",
                "--fixture",
                "all",
                "--baseline",
                str(SYNTHETIC_BASELINE),
                "--logcat",
                str(GOLDEN_LOG),
                "--require-baseline",
            ]
        )

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=BASELINE_PENDING", err)
        self.assertIn("synthetic", err)

    def test_require_baseline_rejects_missing_device_bucket(self) -> None:
        self.write_baseline(baseline_document())  # captured bucket is bench-a/34

        code, _, err = self.run_gate(extra=["--require-baseline"])

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=BASELINE_PENDING", err)
        self.assertIn(REPLAY_BUCKET, err)

    def test_require_baseline_rejects_bucket_without_fixtures(self) -> None:
        document = self.captured_document()
        document["buckets"][REPLAY_BUCKET]["fixtures"] = {}
        self.write_baseline(document)

        code, _, err = self.run_gate(extra=["--require-baseline"])

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=BASELINE_PENDING", err)

    def test_require_baseline_rejects_partial_bucket(self) -> None:
        document = self.captured_document()
        fixtures = document["buckets"][REPLAY_BUCKET]["fixtures"]
        for fixture in list(fixtures)[1:]:
            del fixtures[fixture]
        self.write_baseline(document)

        code, out, err = self.run_gate(extra=["--require-baseline"])

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=BASELINE_PENDING", err)
        self.assertIn("only 1/5 fixtures", err)
        self.assertIn("SKIP flood_color", out)

    def test_require_baseline_rejects_bucket_without_metrics(self) -> None:
        document = self.captured_document()
        document["buckets"][REPLAY_BUCKET]["fixtures"] = {"flood_seq": {}}
        self.write_baseline(document)

        code, out, err = self.run_gate(extra=["--require-baseline"])

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=BASELINE_PENDING", err)
        self.assertIn("only 0/5 fixtures", err)
        self.assertIn("SKIP flood_seq", out)

    def test_partial_bucket_without_flag_stays_report_only(self) -> None:
        document = self.captured_document()
        fixtures = document["buckets"][REPLAY_BUCKET]["fixtures"]
        for fixture in list(fixtures)[1:]:
            del fixtures[fixture]
        self.write_baseline(document)

        code, out, err = self.run_gate()

        self.assertEqual(code, bench.EXIT_OK, err)
        self.assertIn("RESULT=PASS judged=1", out)
        self.assertIn("SKIP flood_color", out)

    def test_require_baseline_rejects_synthetic_even_if_status_captured(self) -> None:
        document = synthetic_baseline_document()
        document["status"] = "captured"
        self.write_baseline(document)

        code, _, err = self.run_gate(extra=["--require-baseline"])

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=BASELINE_PENDING", err)
        self.assertIn("synthetic", err)

    def test_require_baseline_cannot_combine_with_update_baseline(self) -> None:
        self.write_baseline(self.captured_document())

        code, _, err = call_main(
            [
                "--require-baseline",
                "--update-baseline",
                "--model",
                "ci-replay",
                "--api",
                str(API),
                "--baseline",
                str(self.baseline_path),
                "--logcat",
                str(GOLDEN_LOG),
            ]
        )

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=BAD_ARGUMENT", err)

    def test_require_baseline_accepts_captured_bucket(self) -> None:
        self.write_baseline(self.captured_document())

        code, out, err = self.run_gate(extra=["--require-baseline"])

        self.assertEqual(code, bench.EXIT_OK, err)
        self.assertIn("RESULT=PASS judged=5", out)

    def test_require_baseline_works_without_device_or_logcat(self) -> None:
        self.write_baseline(bench.default_baseline())

        code, _, err = call_main(
            [
                "--dry-run",
                "--require-baseline",
                "--baseline",
                str(self.baseline_path),
            ]
        )

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=BASELINE_PENDING", err)

    def test_default_pending_baseline_stays_report_only(self) -> None:
        self.write_baseline(bench.default_baseline())

        code, out, err = self.run_gate()

        self.assertEqual(code, bench.EXIT_OK, err)
        self.assertIn(f"NO_BASELINE bucket={REPLAY_BUCKET}", out)
        self.assertIn("NOTE report only", out)

    def test_update_baseline_refuses_synthetic_fixture(self) -> None:
        copy_path = self.root / "baseline.ci.copy.json"
        copy_path.write_text(
            SYNTHETIC_BASELINE.read_text(encoding="utf-8"), encoding="utf-8"
        )

        code, _, err = call_main(
            [
                "--update-baseline",
                "--model",
                "ci-replay",
                "--api",
                str(API),
                "--baseline",
                str(copy_path),
                "--logcat",
                str(GOLDEN_LOG),
            ]
        )

        self.assertEqual(code, bench.EXIT_ENV)
        self.assertIn("ERROR=BASELINE_SYNTHETIC_READONLY", err)
        self.assertTrue(json.loads(copy_path.read_text(encoding="utf-8"))["synthetic"])


if __name__ == "__main__":
    unittest.main()
