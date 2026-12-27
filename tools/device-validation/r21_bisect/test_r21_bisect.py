# SPDX-License-Identifier: GPL-3.0-or-later
"""Offline tests for the R21 bisection shader bundle and Lavapipe execution."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import bisect_shaders  # noqa: E402


class BisectBundleTest(unittest.TestCase):
    def test_cpu_shadow_reference_finite_and_masked(self):
        # Inside window (u=0.5, v=0.5) -> px=646, py=718.5 (outside 692!)
        r, g, b, a = bisect_shaders.cpu_eval_shadow(0.5, 0.5)
        self.assertEqual((r, g, b), (0.0, 0.0, 0.0))
        self.assertGreater(a, 0.0)
        self.assertLessEqual(a, 80.0 / 255.0)
        # Inside window box: px=500, py=692 -> u=(539/1370), v=0.0
        r2, g2, b2, a2 = bisect_shaders.cpu_eval_shadow(539.0 / 1370.0, 0.0)
        self.assertEqual((r2, g2, b2, a2), (0.0, 0.0, 0.0, 0.0))

    def test_niri_draw0_stride16_matches_observation(self):
        u = bisect_shaders.NIRI_DRAW0_FS_UBO
        # Scalar indices 2,3,4,5 (shadow_color) vs stride-16 slots 8,12,16,20.
        self.assertEqual([u[2], u[3], u[4]], [0.0, 0.0, 0.0])
        self.assertAlmostEqual(u[5], 80.0 / 255.0, places=6)
        self.assertEqual([u[8], u[12], u[16], u[20]], [0.0, 0.0, 1292.0, 0.0])

    @unittest.skipUnless(
        shutil.which("glslc") or (Path.home() / "android-ndk-r29/shader-tools/linux-x86_64/glslc").is_file(),
        "shader tools unavailable",
    )
    def test_build_and_validate_spirv_and_lavapipe(self):
        with tempfile.TemporaryDirectory(prefix="r21-bisect-") as tmp:
            spv_dir = Path(tmp) / "spv"
            manifest = bisect_shaders.build_bundle(spv_dir)
            self.assertEqual(manifest["schema"], "orchestella.r21_bisect.v1")
            self.assertGreaterEqual(len(manifest["cases"]), 13)
            for item in manifest["cases"]:
                data = (spv_dir / item["fs"]).read_bytes()
                self.assertEqual(hashlib.sha256(data).hexdigest(), item["fsSha256"])
                self.assertEqual(bisect_shaders.fnv1a64(data), item["fsFnv1a64"])

            # Optional offline execution on Lavapipe if built and present.
            if Path("/usr/share/vulkan/icd.d/lvp_icd.json").is_file():
                bin_dir = Path(tmp) / "bin"
                subprocess.run(["sh", str(HERE / "build.sh"), str(bin_dir), "linux-x86_64"], check=True)
                out_jsonl = Path(tmp) / "lavapipe.jsonl"
                env = os.environ.copy()
                env["VK_DRIVER_FILES"] = "/usr/share/vulkan/icd.d/lvp_icd.json"
                res = subprocess.run(
                    [str(bin_dir / "vk_bisect_x86_64"), "--spv-dir", str(spv_dir), "--out", str(out_jsonl), "--allow-cpu"],
                    env=env,
                    capture_output=True,
                    text=True,
                )
                rows = [json.loads(line) for line in out_jsonl.read_text().splitlines() if line.strip()]
                self.assertEqual(res.returncode, 0, msg=rows)
                case_rows = [r for r in rows if r["type"] == "case"]
                self.assertEqual(len(case_rows), 13)
                for r in case_rows:
                    self.assertIn(r["status"], ("pass", "unsupported_no_push_desc"), msg=r)


if __name__ == "__main__":
    unittest.main()
