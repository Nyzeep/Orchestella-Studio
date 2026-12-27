# SPDX-License-Identifier: GPL-3.0-or-later
"""Guest-only LWJGL checks. These fixtures do not create device evidence."""
import struct
import unittest
from unittest.mock import patch

import lwjgl_window as probe
from lwjgl import check_output


def image(machine=183, alignment=65536, offset=0):
    data = bytearray(128)
    data[:6] = b"\x7fELF\x02\x01"
    struct.pack_into("<HH", data, 16, 3, machine)
    struct.pack_into("<Q", data, 32, 64)
    struct.pack_into("<HH", data, 54, 56, 1)
    struct.pack_into("<IIQQQQQQ", data, 64, 1, 5, offset, 65536, 0, 32, 32, alignment)
    return data


class NativeTest(unittest.TestCase):
    def test_native_loads(self):
        self.assertEqual(probe.check_elf(image(), 16384), 65536)
        self.assertEqual(probe.check_elf(image(alignment=4096), 4096), 4096)
        for data in (image(machine=62), image(alignment=4096), image(offset=4096),
                     image()[:100], image(alignment=32769), b"not ELF"):
            with self.subTest(length=len(data)), self.assertRaises(ValueError):
                probe.check_elf(data, 16384)

    def test_never_relabel_renderer(self):
        self.assertEqual(probe.renderer("zink Vulkan 1.1(Orchestella Virtual Vulkan GPU)"), "zink")
        for text in ("llvmpipe", "zink Vulkan 1.3 (llvmpipe)", "Lavapipe",
                     "zink (SwiftShader Device)", "softpipe"):
            self.assertEqual(probe.renderer(text), "software")
        self.assertEqual(probe.renderer("unknown"), "unknown")

    def test_clean_driver_selection(self):
        inherited = {"MESA_GL_VERSION_OVERRIDE": "4.6", "MESA_GLSL_VERSION_OVERRIDE": "460",
                     "DISPLAY": ":99", "VK_DRIVER_FILES": "qa.json", "WAYLAND_DISPLAY": "wayland-7",
                     "LIBGL_ALWAYS_SOFTWARE": "1", "D3D_ALWAYS_SOFTWARE": "1",
                     "ORCHESTELLA_VK_TOKEN_FILE": "private"}
        with patch.dict(probe.os.environ, inherited, clear=True):
            sw = probe.environment("software")
            vk = probe.environment("zink")
        for env in (sw, vk):
            self.assertNotIn("DISPLAY", env)
            self.assertNotIn("MESA_GL_VERSION_OVERRIDE", env)
            self.assertNotIn("MESA_GLSL_VERSION_OVERRIDE", env)
            self.assertEqual(env["WAYLAND_DISPLAY"], "wayland-7")
        self.assertEqual(sw["GALLIUM_DRIVER"], "llvmpipe")
        self.assertNotIn("VK_DRIVER_FILES", sw)
        self.assertNotIn("ORCHESTELLA_VK_TOKEN_FILE", sw)
        self.assertEqual(vk["GALLIUM_DRIVER"], "zink")
        self.assertEqual(vk["VK_DRIVER_FILES"], "qa.json")
        self.assertNotIn("LIBGL_ALWAYS_SOFTWARE", vk)
        self.assertNotIn("D3D_ALWAYS_SOFTWARE", vk)


class EvidenceTest(unittest.TestCase):
    def setUp(self):
        self.good = dict(platform="wayland", api="opengl", profile="core", version="3.2",
                         renderer="zink Vulkan", strict="true", verifiedFrames="2",
                         input="complete", cleanup="complete", stage="done",
                         lwjgl="3.3.3", java="21", arch="aarch64", mapped="true", egl="true",
                         framebuffer="960x540", firstCorrectFrame="0", verifiedPixels="1036800")

    def test_core_window(self):
        self.assertEqual(probe.failure(self.good, 0, "zink", True), None)
        self.assertEqual(probe.failure(self.good, 1, "zink", True), "exit")
        self.assertEqual(probe.failure(self.good, 0, "software", True), "renderer")
        self.good.update(input="unmeasured", renderer="llvmpipe", version="4.5")
        self.assertEqual(probe.failure(self.good, 0, "software", False), None)
        self.assertEqual(probe.failure(self.good, 0, "software", True), "input")

    def test_input_and_focus_recovery_are_independent(self):
        for fields in (self.good, dict(self.good, focusLoss="0", focusRegain="0", focusRecovery="unmeasured")):
            self.assertIsNone(probe.failure(fields, 0, "zink", True))
            self.assertEqual(probe.failure(fields, 0, "zink", True, True), "focus-recovery")
        recovered = dict(self.good, focusLoss="2", focusRegain="2", focusRecovery="complete")
        self.assertIsNone(probe.failure(recovered, 0, "zink", True, True))
        for change in (dict(focusLoss="0", focusRegain="0"), dict(focusRegain="1"),
                       dict(focusLoss="-1", focusRegain="-1"), dict(focusRecovery="incomplete")):
            self.assertEqual(probe.failure({**recovered, **change}, 0, "zink", True, True), "focus-recovery")
        self.assertEqual(probe.failure(dict(recovered, input="incomplete"), 0, "zink", True, True), "input")

    def test_fail_closed(self):
        for key, value in (("platform", "x11"), ("api", "gles"), ("profile", "compat"),
                           ("version", "3.1"), ("version", "OpenGL ES 3.2"),
                           ("strict", "false"), ("verifiedFrames", "1"), ("mapped", "false"),
                           ("stage", "readback"), ("cleanup", "failed"), ("java", "17"),
                           ("lwjgl", "3.4.1"), ("arch", "amd64"), ("egl", "false"),
                           ("framebuffer", "0x0"), ("firstCorrectFrame", "1"),
                           ("verifiedPixels", "1036799")):
            with self.subTest(key=key):
                self.assertIsNotNone(probe.failure(dict(self.good, **{key: value}), 0, "zink", False))
                sparse = self.good.copy()
                del sparse[key]
                self.assertIsNotNone(probe.failure(sparse, 0, "zink", False))

    def test_bad_or_partial_evidence(self):
        with self.assertRaises(ValueError):
            probe.parse("OE_WINDOW stage=draw\nOE_WINDOW stage=done")
        self.assertEqual(probe.parse("ignored\nOE_WINDOW renderer=driver x"), {"renderer": "driver x"})
        self.assertEqual(probe.failure({"stage": "create-window"}, 1, "zink", True), "create-window")


class CompositorTest(unittest.TestCase):
    def test_full_output(self):
        red, blue = b"\xff\0\0", b"\0\0\xff"
        rows = []
        for y in reversed(range(60)):
            inside = [6 <= y and 2 * abs(x + 0.5 - 30) < 54 - (y + 0.5) for x in range(60)]
            rows.append(b"".join((red if yes else blue) * 16 for yes in inside) * 9)
        frame = b"".join(rows)
        self.assertEqual(check_output.mismatches(frame), 0)
        self.assertEqual(check_output.mismatches(frame[:-3] + red), 1)
        self.assertEqual(check_output.mismatches(bytes(len(frame))), 960 * 540)
        self.assertGreater(check_output.mismatches(b"".join(reversed(rows))), 0)
        with self.assertRaises(ValueError):
            check_output.mismatches(frame[:-3])


if __name__ == "__main__":
    unittest.main()
