# SPDX-License-Identifier: GPL-3.0-or-later
from pathlib import Path
import struct
import tempfile
import unittest

import r21_precision as precision


class PrecisionTest(unittest.TestCase):
    def test_regions_are_disjoint_and_exhaust_the_draws(self):
        strips = [i for r in precision.STRIPS for i in precision.indices(r)]
        cursor = set(precision.indices(precision.POINTER))
        self.assertEqual(len(strips), 48111)
        self.assertEqual(len(set(strips)), 48111)
        self.assertTrue(cursor.isdisjoint(strips))
        self.assertEqual(len(cursor), 576)

    def test_premultiplied_boundary_and_alpha(self):
        self.assertEqual(precision.display10(0, 0, 153), 38)
        self.assertEqual(precision.display10(0, 2/255, 153), 37)
        self.assertEqual(round(38*(255-2)/255), 38)
        self.assertEqual(precision.display10(1, 1, 256), 255)
        self.assertEqual(precision.display10(0, 84/255, 256), 42)
        self.assertEqual(round(64*(255-84)/255), 43)
        for args in ((.6, .5, 153), (0, float("nan"), 1), (0, 0, 1024)):
            with self.assertRaises(ValueError):
                precision.display10(*args)

    def test_reject_chroma_even_in_low_bits_or_wrong_alpha(self):
        self.assertEqual(precision.gray(bytes((12, 12, 12, 255)), 0), 12)
        value = (3 << 30) | (153 << 20) | (153 << 10) | 153
        self.assertEqual(precision.gray(struct.pack("<I", value), 0, True), 38)
        for word in (value ^ 1, value ^ (1 << 31)):
            with self.assertRaises(ValueError):
                precision.gray(struct.pack("<I", word), 0, True)
        with self.assertRaises(ValueError):
            precision.gray(bytes((12, 12, 12, 254)), 0)

    def test_differences_keep_sign_and_dont_ignore_missing_samples(self):
        d = precision.differences([0, 4, 5], [1, 3, 5])
        self.assertEqual(d, dict(points=2, peak=1, signed={-1: 1, 1: 1}))
        with self.assertRaises(ValueError):
            precision.differences([0], [0, 1])

    def test_same_source_and_truncated_render_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with self.assertRaisesRegex(ValueError, "independent"):
                precision.evaluate(root, root, root, root, root)
            (root / "static").write_bytes(bytes(4))
            with self.assertRaisesRegex(ValueError, "truncated trial"):
                precision.trial(root, [], [], [], [], b"")


if __name__ == "__main__":
    unittest.main()
