# SPDX-License-Identifier: GPL-3.0-or-later
import unittest

import r21_oracle as oracle


class ShadowTest(unittest.TestCase):
    @staticmethod
    def reference():
        rgb = bytearray([38]) * (oracle.WIDTH * oracle.HEIGHT * 3)
        for y in range(520, 546):
            base = (y * oracle.WIDTH + 297) * 3
            rgb[base:base+685*3] = bytes([min(38, 28 + (y-520)//2)]) * (685*3)
        return rgb

    def test_moved_gray_blocks_do_not_pass_by_histogram(self):
        ref = self.reference()
        a = bytearray(ref)
        for y in range(520, 524):
            lo = (y * oracle.WIDTH + 320) * 3
            hi = lo + 12 * oracle.WIDTH * 3
            a[lo:lo+48], a[hi:hi+48] = a[hi:hi+48], a[lo:lo+48]
        score = oracle.score_overview(a, ref)
        self.assertFalse(score["passed"])
        self.assertEqual(score["frame"]["distinct_shadow_levels"], 11)
        self.assertEqual(score["frame"]["flat_shadow_ratio"], score["reference"]["flat_shadow_ratio"])
        self.assertEqual(score["frame"]["chroma_pixels"], 0)
        self.assertEqual(score["difference"]["full_gray_tiles_16x4"], 2)
        self.assertEqual(score["difference"]["gray_changed"], 128)
        self.assertEqual(score["difference"]["peak"], 6)

    def test_every_pixel_counts(self):
        ref = self.reference()
        self.assertEqual(oracle.compare_rgb(ref, ref)["changed"], 0)
        blue = bytearray(ref)
        blue[-1] = 255
        diff = oracle.compare_rgb(blue, ref)
        self.assertEqual(diff["changed"], 1)
        self.assertEqual(diff["first_difference"], (1277, 691))
        self.assertEqual(diff["gray_changed"], 0)
        with self.assertRaises(ValueError):
            oracle.compare_rgb(blue[:-1], ref)

    def test_two_identical_wrong_shadows_are_not_a_reference(self):
        wrong = self.reference()
        wrong[0:3] = bytes([31, 31, 31])
        self.assertEqual(oracle.compare_rgb(wrong, wrong)["changed"], 0)
        result = oracle.score_overview(wrong, wrong)
        self.assertFalse(result["passed"])
        self.assertIn("reference_digest_mismatch", result["failures"])

    def test_equal_png_reencoded_reference_is_comparison_only(self):
        from pathlib import Path
        import tempfile
        try:
            from PIL import Image
        except ImportError:
            self.skipTest("Pillow unavailable")
        with tempfile.TemporaryDirectory() as tmp:
            a, b = (Path(tmp) / name for name in ("a.png", "b.png"))
            frame = Image.new("RGB", (1280, 720))
            frame.paste(Image.frombytes("RGB", (1278, 692), bytes(self.reference())), (1, 27))
            frame.save(a)
            frame.save(b, compress_level=1)
            result = oracle.score_files(a, b)
            self.assertFalse(result["passed"])
            self.assertIn("reference_digest_mismatch", result["failures"])
            generic = oracle.score_files(a, b, compare_only=True)
            self.assertEqual(generic["difference"]["changed"], 0)
            self.assertNotIn("passed", generic)

    def test_flat_reference_is_not_evidence(self):
        blank = bytes([38]) * (oracle.WIDTH * oracle.HEIGHT * 3)
        score = oracle.score_overview(blank, blank)
        self.assertFalse(score["passed"])
        self.assertIn("invalid_shadow_reference", score["failures"])


if __name__ == "__main__":
    unittest.main()
