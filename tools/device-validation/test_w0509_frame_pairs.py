"""Synthetic-only W05.09 host tests. Run: python -B -m unittest test_w0509_frame_pairs"""
import copy
import hashlib
import io
import json
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
import tempfile
import unittest

import frame_stats
import w0509_frame_pairs as w


class FramePairsTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.pkg = "io.github.nyzeep.orchestella.qa.w04"
        self.window = self.pkg + "/MainActivity"
        self.manifest = dict(schema="w0509-frame-pairs-v1", session="boot-1",
                             package=self.pkg, apk_sha256="a"*64,
                             device_page_bytes=4096, hz=60, source="gfxinfo", tier="L1",
                             run_kind="synthetic", runs=[])

    def rows(self, i, scene, n):
        period = 16_666_667
        t = (1 + i) * 10**10
        return [(t + j * period, 9_000_000 + 100 * j, period) for j in range(n)]

    def sample(self, seq, scene, pair, side, n=10):
        raw = self.rows(seq, scene, n)
        hdr = list(frame_stats.REQUIRED) + ["FrameInterval"]
        if self.manifest["source"] == "gfxinfo":
            lines = ["Window: " + self.window, "---PROFILEDATA---", ",".join(hdr)]
            for t, dur, period in raw:
                vals = dict.fromkeys(hdr, 0)
                vals.update(IntendedVsync=t, FrameCompleted=t+dur, FrameInterval=period)
                lines.append(",".join(str(vals[key]) for key in hdr))
            lines.append("---PROFILEDATA---")
        else:
            lines = [",".join(w.PERF_FIELDS)]
            for t, dur, period in raw:
                lines.append(",".join(map(str, [self.pkg, self.window, t, dur, period, 0])))
        binary = "\n".join(lines).encode()
        name = f"capture-{seq}.txt"
        (self.root / name).write_bytes(binary)
        run = dict(scene=scene, pair=pair, side=side, layer=self.window,
                   fixture="synthetic", setup_sha256="b"*64, start_ns=raw[0][0],
                   end_ns=raw[-1][0]+1, file=name, sha256=hashlib.sha256(binary).hexdigest())
        self.manifest["runs"].append(run)
        return run

    def pairs(self, scene="S2", size=1):
        for i in range(size):
            for side in ("AB" if i % 2 == 0 else "BA"):
                self.sample(len(self.manifest["runs"]), scene, i+1, side,
                            64 if scene == "S1" else 10)

    def result(self):
        return w.analyze(self.manifest, self.root)

    def test_full_contract_not_physical_acceptance(self):
        for scene in w.SCENES:
            self.pairs(scene, 5)
        result = self.result()
        self.assertEqual(result["ticket_acceptance"], "NOT_EVALUATED")
        self.assertEqual(result["run_kind"], "synthetic")
        self.assertTrue(all(x["coverage"] == "FIVE_OR_MORE_PAIRS"
                            for x in result["scenes"].values()))
        self.assertEqual(result["scenes"]["S1"]["pairs"][0]["A"]["frames"], 54)
        self.assertNotIn("above_common_ui_lines", result["scenes"]["S6"]["pairs"][0])

    def test_partial_is_explicit_not_full(self):
        self.pairs(size=2)
        report = self.result()["scenes"]
        self.assertEqual(report["S1"]["coverage"], "MISSING")
        self.assertEqual(report["S2"]["coverage"], "INSUFFICIENT_PAIRS")
        self.assertEqual([p["order"] for p in report["S2"]["pairs"]], ["AB", "BA"])

    def test_nonzero_budget_crossing_and_boundary_exact(self):
        a = dict(p95_ns=10_000_000, frames=100, jank_frames=0)
        b = dict(p95_ns=11_000_000, frames=100, jank_frames=1)
        self.assertFalse(w.compare(a, b)["above_common_ui_lines"])
        b["p95_ns"] += 1
        self.assertTrue(w.compare(a, b)["above_common_ui_lines"])
        b["p95_ns"] = a["p95_ns"]
        b["jank_frames"] = 2
        self.assertTrue(w.compare(a, b)["above_common_ui_lines"])

    def test_flagged_and_outside_ignored_uncensored_end(self):
        rows = [(5, 20, 16_666_667, None, 0), (12, 50_000_012, 16_666_667, None, 0),
                (11, 40, 16_666_667, None, 1), (20, 40, 16_666_667, None, 0)]
        r = w.observe(rows, 10, 20, 60, "S3")
        self.assertEqual((r["frames"], r["p95_ns"], r["jank_frames"], r["flagged_excluded"]),
                         (1, 50_000_000, 1, 1))

    def test_zero_and_corrupt_or_unknown_refresh_rejected(self):
        for rows in ([], [(10, 10, 16_666_667, 0, 0)], [(10, 15, 0, 0, 0)],
                     [(10, 15, 8_333_333, 0, 0)], [(10, 2**63-1, 16_666_667, 0, 0)],
                     [(10, 15, 16_666_667, 0, 0)] * 2):
            with self.subTest(rows=rows), self.assertRaises(ValueError):
                w.observe(rows, 1, 30, 60, "S2")

    def test_invalid_scope_and_tampering(self):
        self.pairs()
        original = copy.deepcopy(self.manifest)
        for key, val in [("setup_sha256", "c"*64), ("fixture", "other"), ("pair", 2),
                         ("side", "A"), ("layer", self.pkg + "/Other"), ("sha256", "0"*64),
                         ("file", "../outside.txt"), ("file", "C" + ":/private"),
                         ("start_ns", 12), ("end_ns", 5), ("sha256", "bad")]:
            self.manifest = copy.deepcopy(original)
            self.manifest["runs"][1][key] = val
            with self.subTest(key=key, val=val), self.assertRaises(ValueError):
                self.result()

    def test_missing_or_wrong_dimensions(self):
        self.pairs()
        original = copy.deepcopy(self.manifest)
        for key, val in [("hz", 120), ("hz", 0), ("hz", None), ("device_page_bytes", 16384),
                         ("source", "guest_presented_fps"), ("tier", "Solid")]:
            self.manifest = copy.deepcopy(original)
            self.manifest[key] = val
            with self.subTest(key=key, val=val), self.assertRaises(ValueError):
                self.result()

    def test_changed_order_and_reused_capture(self):
        self.pairs(size=2)
        rows = self.manifest["runs"]
        rows[2]["side"], rows[3]["side"] = rows[3]["side"], rows[2]["side"]
        with self.assertRaisesRegex(ValueError, "alternate"):
            self.result()
        rows[2]["sha256"], rows[2]["file"] = rows[0]["sha256"], rows[0]["file"]
        with self.assertRaisesRegex(ValueError, "reused"):
            self.result()

    def test_short_startup_rejected(self):
        self.sample(0, "S1", 1, "A", 59)
        with self.assertRaisesRegex(ValueError, "60"):
            self.result()

    def test_window_identity_filters_and_malformed_records(self):
        a = self.sample(0, "S2", 1, "A")
        text = (self.root/a["file"]).read_text()
        self.assertEqual(len(w.gfx(text.replace(self.window, self.window+"Other") + "\n" +
                                   text, self.pkg, self.window)), 10)
        for bad in (text+"\n"+text, text.replace("FrameInterval", "Unknown"),
                    text.replace("---PROFILEDATA---", "", 1),
                    text.replace("\n0,", "\nabc,"), text.replace("Window: ", "Wrong: ")):
            with self.subTest(), self.assertRaises(ValueError):
                w.gfx(bad, self.pkg, self.window)

    def test_perfetto_scoped_classification_not_budget_proxy(self):
        self.manifest["source"] = "perfetto_app_ui"
        self.pairs()
        self.assertIn("FrameTimeline", self.result()["jank_definition"])
        data = ",".join(w.PERF_FIELDS) + "\n" + "\n".join(
            [f"{self.pkg},{self.window},1,30000000,16666667,0",
             "other,Guest,2,30000000,16666667,1"])
        out = w.observe(w.perf(data, self.pkg, self.window), 1, 30, 60, "S2")
        self.assertEqual((out["frames"], out["jank_frames"]), (1, 0))
        with self.assertRaises(ValueError):
            w.perf(data.replace(",0\n", ",unknown\n"), self.pkg, self.window)

    def test_s6_identity_is_exact_and_synthetic_only(self):
        self.pairs("S6")
        self.assertEqual(self.result()["scenes"]["S6"]["coverage"], "INSUFFICIENT_PAIRS")
        self.assertIn("not verified", self.result()["controls_provenance"])
        for pkg in ("io.github.nyzeep.orchestella", "io.github.nyzeep.orchestella.dev",
                    self.pkg+".test", self.pkg+".t", "other."+self.pkg,
                    "io.github.nyzeep.orchestella.qa.w507d"):
            self.manifest["package"] = pkg
            with self.subTest(pkg=pkg), self.assertRaisesRegex(ValueError, "isolated desktop"):
                self.result()
        self.manifest.update(package=self.pkg, run_kind="device-export")
        with self.assertRaisesRegex(ValueError, "no qualified"):
            self.result()

    def test_missing_gfxinfo_required_column_fails_cleanly_at_cli(self):
        self.pairs()
        run = self.manifest["runs"][0]
        path = self.root / run["file"]
        data = path.read_bytes().replace(b"FrameCompleted", b"UnrelatedMetric")
        path.write_bytes(data)
        run["sha256"] = hashlib.sha256(data).hexdigest()
        manifest = self.root / "fixture.json"
        manifest.write_text(json.dumps(self.manifest), encoding="utf-8")
        with redirect_stderr(io.StringIO()) as error:
            self.assertEqual(w.main([str(manifest)]), 2)
        self.assertIn("missing required columns", error.getvalue())
        self.assertNotIn("Traceback", error.getvalue())

    def test_cli_entry_point_reports_json_or_error(self):
        self.pairs()
        manifest = self.root / "fixture.json"
        manifest.write_text(json.dumps(self.manifest), encoding="utf-8")
        with redirect_stdout(io.StringIO()) as output:
            self.assertEqual(w.main([str(manifest)]), 0)
        self.assertEqual(json.loads(output.getvalue())["ticket_acceptance"], "NOT_EVALUATED")
        manifest.write_text("{}", encoding="utf-8")
        with redirect_stderr(io.StringIO()):
            self.assertNotEqual(w.main([str(manifest)]), 0)


if __name__ == "__main__":
    unittest.main()