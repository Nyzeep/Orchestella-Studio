# SPDX-License-Identifier: GPL-3.0-or-later
import struct
from pathlib import Path
import tempfile
import unittest

import r21_scene as scene


class FullSceneTest(unittest.TestCase):
    def test_overlay_uses_only_the_unmodified_destination_and_premultiplied_input(self):
        image = bytes([9, 38, 17, 201, 44])
        icon = bytes([0, 0, 0, 0, 64, 64, 64, 128, 255, 255, 255, 255])
        self.assertEqual(scene.overlay(image, icon, [1, 2, 3]), bytes([9, 38, 72, 255, 44]))
        for positions in ([1, 2], [1, 2, 3, 4]):
            with self.assertRaises(ValueError):
                scene.overlay(image, icon, positions)
        with self.assertRaises(ValueError):
            scene.overlay(image, bytes([128, 128, 128, 127]), [0])

    def test_cursor_sampling_and_independent_projection_do_not_modify_input(self):
        raw = bytes([0, 0, 0, 0, 127, 127, 127, 255, 255, 255, 255, 255])
        half = list(scene.cursor_model(raw, 153, "<e"))
        single = list(scene.cursor_model(raw, 153, "<f"))
        self.assertEqual([p[2] for p in half], [38, 127, 255])
        self.assertEqual(half[0], (struct.pack("<f", 153 / 1023), 38, 38))
        self.assertNotEqual(half[1][0], single[1][0])
        self.assertEqual(half[2][1], 255)
        with self.assertRaisesRegex(ValueError, "unexpected cursor"):
            scene.cursor_diagnostics(raw, b"", b"", b"")
        for bad in (bytes([1, 1, 1, 0]), bytes([0, 1, 1, 255])):
            with self.assertRaisesRegex(ValueError, "premultiplied"):
                list(scene.cursor_model(bad, 256, "<f"))

    def test_a_link_cannot_be_an_independent_capture(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            other = base/"other"
            other.mkdir()
            original = base/"a-overview.png"
            original.touch()
            with self.assertRaisesRegex(ValueError, "separate"):
                scene.evaluate(base, base, base)
            (other/"b-overview.png").hardlink_to(original)
            with self.assertRaisesRegex(ValueError, "separate"):
                scene.evaluate(base, other, base)

    def test_full_gray_including_maximum(self):
        self.assertEqual(scene.convert(b"\x40\x40\x40\xff", 8, 1), b"\x40")
        for depth, fmt in ((16, "e"), (32, "f")):
            raw = b"".join(struct.pack("<4"+fmt, x, x, x, 1) for x in (0, .25, 1))
            self.assertEqual(scene.convert(raw, depth, 3), b"\0\x40\xff")

    def test_incomplete_or_non_opaque_trials_are_rejected(self):
        for depth, bad in ((8, b"\0\0\0\0"), (8, b"\x01\0\0\xff"), (8, b"\0\0\0"),
                           (10, bytes(5)), (16, struct.pack("<4e", 0, 0, 0, .5)),
                           (32, struct.pack("<4f", 0, 0, float("nan"), 1))):
            with self.assertRaises(ValueError):
                scene.convert(bad, depth, 1)

    def test_counts_include_pixels_outside_diagnostic_regions(self):
        data = bytearray(1278*692)
        for x, y in ((96, 72), (637, 399), (297, 519), (1277, 691)):
            data[y*1278+x] = 1
        self.assertEqual(scene.counts(data, bytes(len(data))),
                         dict(outerCursor=1, innerCursor=1, shadow=1, other=1))
