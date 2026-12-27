# SPDX-License-Identifier: GPL-3.0-or-later
"""Guest-only LWJGL checks. These fixtures do not create device evidence."""
import struct
import subprocess
import unittest
from unittest.mock import patch

import lwjgl_window as probe
from lwjgl import check_output
from lwjgl import stability_skeleton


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
        self.assertEqual(check_output.mismatches_frame(check_output.expected_frame(1), gen=1), 0)
        self.assertEqual(check_output.mismatches_frame(check_output.expected_frame(2), gen=2), 0)
        self.assertEqual(check_output.mismatches(frame[:-3] + red), 1)
        self.assertEqual(check_output.mismatches(bytes(len(frame))), 960 * 540)
        self.assertTrue(check_output.pixel_stats(bytes(len(frame)))["allBlack"])
        self.assertFalse(check_output.pixel_stats(frame)["allBlack"])
        self.assertGreater(check_output.mismatches(b"".join(reversed(rows))), 0)
        with self.assertRaises(ValueError):
            check_output.mismatches(frame[:-3])
        with self.assertRaises(ValueError):
            check_output.expected_frame(3)

    def test_shm_layout_negative_cases(self):
        ok = check_output.validate_shm_layout(0, 960, 540, 3840, 0, 960 * 540 * 4)
        self.assertEqual(ok["requiredBytes"], 2073600)
        # Wrong format, undersized stride, unaligned stride, negative/unaligned offset, truncated buffer.
        for bad in (
            (999, 960, 540, 3840, 0, 2073600),
            ("RGBA8", 960, 540, 3840, 0, 2073600),
            (0, 960, 540, 3836, 0, 2073600),
            (0, 960, 540, 3842, 0, 2073600 * 2),
            (0, 960, 540, 3840, -4, 2073600),
            (0, 960, 540, 3840, 2, 2073600 + 2),
            (0, 960, 540, 3840, 0, 2073599),
            (0, 0, 540, 3840, 0, 2073600),
        ):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                check_output.validate_shm_layout(*bad)

    def test_layer_diagnosis_and_timeout_attribution(self):
        bb = [
            dict(layer="backbuffer", gen=1, format="RGBA8", width=960, height=540,
                 stride=3840, offset=0, bytes=2073600, allBlack=False, mismatches=0),
            dict(layer="backbuffer", gen=2, format="RGBA8", width=960, height=540,
                 stride=3840, offset=0, bytes=2073600, allBlack=False, mismatches=0),
        ]
        # Duplicate or missing generation fails closed.
        self.assertEqual(check_output.diagnose_layers(bb[:1])["breakPoint"], "generation_invalid")
        self.assertEqual(
            check_output.diagnose_layers([bb[0], dict(bb[1], gen=1)])["breakPoint"],
            "generation_invalid",
        )
        # Backbuffer ok, compositor all black (v1/v2 symptom).
        diag = check_output.diagnose_layers(bb, compositor=dict(gen=2, allBlack=True, mismatches=518400))
        self.assertEqual(diag["breakPoint"], "compositor")
        # wl_shm precommit black frame caught before compositor.
        pre_black = [
            dict(layer="wl_shm_precommit", gen=1, format=0, width=960, height=540,
                 stride=3840, offset=0, bytes=2073600, allBlack=True, mismatches=518400),
            dict(layer="wl_shm_precommit", gen=2, format=0, width=960, height=540,
                 stride=3840, offset=0, bytes=2073600, allBlack=True, mismatches=518400),
        ]
        self.assertEqual(check_output.diagnose_layers(bb + pre_black)["breakPoint"], "wl_shm_precommit")
        # Bad stride rejected strictly.
        pre_bad_stride = [
            dict(pre_black[0], stride=3800, allBlack=False, mismatches=0),
            dict(pre_black[1], allBlack=False, mismatches=0),
        ]
        self.assertEqual(check_output.diagnose_layers(bb + pre_bad_stride)["breakPoint"], "shm_layout_invalid")
        # w1-style swap wait timeout.
        pre_ok = [
            dict(pre_black[0], allBlack=False, mismatches=0),
            dict(pre_black[1], allBlack=False, mismatches=0),
        ]
        commits = [dict(layer="wl_shm_commit", gen=1), dict(layer="wl_shm_commit", gen=2)]
        waits = [dict(layer="swap_wait", gen=2, timedOut=True, reason="wl_callback.done never arrived")]
        self.assertEqual(
            check_output.diagnose_layers(bb + pre_ok + commits + waits)["breakPoint"],
            "wl_buffer_release_or_callback",
        )
        # All guest layers pass -> Android explicitly unmeasured.
        ok_diag = check_output.diagnose_layers(
            bb + pre_ok + commits,
            compositor=dict(gen=2, allBlack=False, mismatches=0),
        )
        self.assertEqual(ok_diag["breakPoint"], "none_headless_only")
        self.assertEqual(ok_diag["android"], "unmeasured")

        # WindowProbe layer parsing and hang-point inference.
        log = (
            'OE_WINDOW_LAYER {"gen":1,"phase":"render_start","elapsedMs":0}\n'
            'OE_FRAME_LAYER {"gen":1,"layer":"backbuffer","format":"RGBA8","width":960,"height":540,'
            '"stride":3840,"offset":0,"bytes":2073600,"allBlack":false,"mismatches":0}\n'
            'OE_WINDOW_LAYER {"gen":1,"phase":"swap_done","elapsedMs":1}\n'
            'OE_WINDOW_LAYER {"gen":2,"phase":"render_done","elapsedMs":3}\n'
            'OE_WINDOW_LAYER {"gen":2,"phase":"swap_start","elapsedMs":0}\n'
        )
        parsed = probe.parse_layers(log)
        self.assertEqual(probe.infer_hang_point(parsed), "gen2_swap")
        self.assertEqual(probe.validate_layers(parsed), "layer-generations")
        self.assertEqual(probe.validate_layers(bb), None)
        self.assertEqual(probe.validate_layers([bb[0], dict(bb[1], stride=1024)]), "layer-stride")
        self.assertEqual(probe.validate_layers([bb[0], dict(bb[1], format="BGRA8")]), "layer-format")
        self.assertEqual(probe.validate_layers([bb[0], dict(bb[1], allBlack=True)]), "layer-backbuffer")

    def test_timeout_records_hang_point_and_partial_fields(self):
        exc = subprocess.TimeoutExpired(
            cmd=["java", "WindowProbe"],
            timeout=120,
            output=(
                'OE_WINDOW firstCorrectFrame=0\n'
                'OE_WINDOW_LAYER {"gen":2,"phase":"swap_start","elapsedMs":0}\n'
            ),
        )
        fake_args = type("Args", (), dict(
            java="java", jars=probe.Path("."), classes=probe.Path("."),
            driver="zink", input=True, require_focus_recovery=False,
            trace_layers=True, layer_log=None,
        ))()
        fake_guest = dict(arch="aarch64", euid=1000, guestPageBytes=16384)
        report = {}
        with patch.object(probe, "guest", return_value=fake_guest), \
             patch.dict(probe.os.environ, {"WAYLAND_DISPLAY": "wayland-0"}, clear=True), \
             patch.object(probe, "libraries", return_value=[]), \
             patch.object(probe.subprocess, "run", side_effect=exc):
            res = probe.run(fake_args, report)
        self.assertEqual(res, "timeout")
        self.assertTrue(report["timeoutKilled"])
        self.assertEqual(report["hangPoint"], "gen2_swap")
        self.assertEqual(report["window"]["firstCorrectFrame"], "0")

    def test_focus_recovery_cursor_not_restored_rejected(self):
        good = dict(platform="wayland", api="opengl", profile="core", version="3.2",
                    renderer="zink Vulkan", strict="true", verifiedFrames="2",
                    input="complete", cleanup="complete", stage="done",
                    lwjgl="3.3.3", java="21", arch="aarch64", mapped="true", egl="true",
                    framebuffer="960x540", firstCorrectFrame="0", verifiedPixels="1036800",
                    focusLoss="1", focusRegain="1", focusRecovery="complete", cursorRestored="false")
        self.assertEqual(probe.failure(good, 0, "zink", True, True), "focus-recovery")
        self.assertIsNone(probe.failure(dict(good, cursorRestored="true"), 0, "zink", True, True))

    def test_stability_skeleton_detects_render_thread_sigsegv(self):
        results = [stability_skeleton.PhaseResult(p, True, 10) for p in stability_skeleton.PHASES]
        self.assertTrue(stability_skeleton.evaluate_cycle(results)["ok"])
        bad = stability_skeleton.evaluate_cycle(
            results,
            combined_log="Fatal signal 11 (SIGSEGV), code 1, thread 1234 (RenderThread)",
        )
        self.assertFalse(bad["ok"])
        self.assertEqual(bad["reason"], "crash_detected")
        self.assertFalse(stability_skeleton.evaluate_cycle(results[:-1])["ok"])


if __name__ == "__main__":
    unittest.main()
