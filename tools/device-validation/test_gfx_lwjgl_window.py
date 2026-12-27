# SPDX-License-Identifier: GPL-3.0-or-later
"""Guest-only LWJGL checks. These fixtures do not create device evidence."""
import hashlib
import json
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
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
        self.assertEqual(probe.failure(recovered, 0, "zink", True, True), "focus-recovery")
        recovered["cursorRestored"] = "true"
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


def complete_trace():
    trace = []
    for gen in (1, 2):
        meta = dict(gen=gen, surface=27)
        layout = dict(width=960, height=540, stride=3840, offset=0, bytes=2073600)
        trace.extend([
            dict(layer="backbuffer", gen=gen, format="RGBA8", **layout, allBlack=False, mismatches=0),
            dict(layer="wl_shm_precommit", **meta, **layout, format=0, allBlack=False, mismatches=0, ok=True),
            dict(layer="swap_wait", **meta, phase="enter"),
            dict(layer="swap_wait", **meta, phase="exit", ok=True),
            dict(layer="wl_shm_commit", **meta, **layout, format=0, buffer=gen+30, flushOk=True),
            dict(layer="wl_callback_done", **meta),
            dict(layer="wl_buffer_release", **meta, buffer=gen+30),
        ])
    phases = ("render_start", "render_done", "gl_finish", "swap_start", "swap_done", "poll_done")
    return trace + [dict(gen=g, phase=p, layer="window_lifecycle") for g in (1, 2) for p in phases]


class CompositorTest(unittest.TestCase):
    def test_both_swaps_flushes_callbacks_and_releases_are_required(self):
        frame = dict(gen=2, allBlack=False, mismatches=0)
        trace = complete_trace()
        self.assertIsNone(probe.validate_layers(trace))
        for index, event in enumerate(trace):
            with self.subTest(missing=event):
                partial = trace[:index] + trace[index+1:]
                diag = check_output.diagnose_layers(partial, compositor=frame)
                self.assertEqual(diag["status"], "incomplete")
                self.assertIsNotNone(probe.validate_layers(partial))
                duplicate = trace[:index] + [event] + trace[index:]
                self.assertEqual(check_output.diagnose_layers(duplicate, frame)["status"], "failed")
        for index, field, value in ((0, "gen", True), (1, "ok", False), (2, "surface", 1),
                                    (3, "ok", 1), (4, "flushOk", False), (11, "flushOk", 1),
                                    (6, "buffer", 32), (8, "width", 1), (12, "surface", 28)):
            with self.subTest(index=index, field=field):
                bad = trace.copy()
                bad[index] = dict(bad[index], **{field: value})
                self.assertEqual(check_output.diagnose_layers(bad, frame)["status"], "failed")
                self.assertIsNotNone(probe.validate_layers(bad))
        trace[2], trace[3] = trace[3], trace[2]
        self.assertEqual(check_output.diagnose_layers(trace, frame)["status"], "failed")

    def test_native_swap_wait_does_not_get_masked_by_java_done(self):
        trace = complete_trace()
        del trace[10]
        trace.append(dict(layer="window_lifecycle", gen=2, phase="swap_done"))
        self.assertEqual(probe.infer_hang_point(trace), "gen2_swap")
        self.assertEqual(probe.infer_hang_point(complete_trace()), "unknown")
        self.assertEqual(probe.infer_hang_point([dict(gen=1, layer="swap_wait", phase="enter"),
                                                 dict(gen=2, layer="swap_wait", phase="exit")]), "gen1_swap")

    def test_buffer_cannot_be_reused_until_release(self):
        trace = complete_trace()
        for event in trace:
            if "buffer" in event:
                event["buffer"] = 37
        self.assertIsNone(check_output.check_transport(trace))
        release = trace.pop(6)
        trace.insert(11, release)  # gen 2 commit precedes gen 1 release
        result = check_output.check_transport(trace)
        self.assertEqual(result["status"], "failed")
        self.assertEqual(result["breakPoint"], "buffer_in_use")
        self.assertEqual(result["gen"], 2)
        trace.remove(release)
        self.assertEqual(check_output.check_transport(trace)["breakPoint"], "buffer_in_use")

    def test_observed_failure_wins_over_missing_generation(self):
        for index, field, value, point in (
            (4, "flushOk", False, "wl_shm_commit"), (1, "ok", False, "wl_shm_precommit"),
            (3, "ok", False, "swap_wait"), (0, "mismatches", 3, "backbuffer"),
            (1, "allBlack", True, "wl_shm_precommit"), (6, "buffer", 99, "wl_buffer_release"),
        ):
            with self.subTest(field=field):
                trace = complete_trace()[:7]
                trace[index][field] = value
                problem = check_output.check_transport(trace)
                self.assertEqual((problem["status"], problem["breakPoint"]), ("failed", point))
        self.assertEqual(check_output.check_transport(complete_trace()[:7])["status"], "incomplete")

    def test_java_completion_cannot_replace_native_exit(self):
        trace = [event for event in complete_trace() if event["layer"] != "window_lifecycle"]
        java = [event for event in complete_trace() if event["layer"] == "window_lifecycle"]
        self.assertEqual(check_output.check_transport(trace)["status"], "incomplete")
        self.assertIsNone(check_output.check_transport(java + trace))
        self.assertEqual(check_output.check_transport(java[:-1] + trace)["status"], "incomplete")
        del trace[10]
        self.assertEqual(check_output.check_transport(java + trace)["gen"], 2)

    def test_stderr_is_collected_on_normal_exit_and_timeout(self):
        native = 'OE_FRAME_LAYER {"gen":2,"layer":"swap_wait","phase":"enter"}\n'
        for timeout in (False, True):
            def child(cmd, **kwargs):
                probe.os.write(kwargs["stderr"], native.encode())
                stdout = 'OE_WINDOW_LAYER {"gen":1,"phase":"render_start"}\n'
                if timeout:
                    raise subprocess.TimeoutExpired(cmd, 120, output=stdout.encode())
                return subprocess.CompletedProcess(cmd, 0, stdout)

            args = type("Args", (), dict(java="java", jars=Path("."), classes=Path("."),
                        driver="zink", input=True, require_focus_recovery=False,
                        trace_layers=True, layer_log=None))()
            report = {}
            info = dict(arch="aarch64", euid=1000, guestPageBytes=4096)
            with patch.object(probe, "guest", return_value=info), \
                    patch.dict(probe.os.environ, {"WAYLAND_DISPLAY": "wayland-0"}, clear=True), \
                    patch.object(probe, "libraries", return_value=[]), \
                    patch.object(probe.subprocess, "run", side_effect=child):
                probe.run(args, report)
            self.assertEqual([r["layer"] for r in report["layers"]], ["window_lifecycle", "swap_wait"])
            self.assertEqual(report["transport"]["status"], "incomplete")
            if timeout:
                self.assertEqual(report["hangPoint"], "gen2_swap")

    def test_android_output_is_generation_and_pixel_exact(self):
        try:
            from PIL import Image
        except ImportError:
            self.skipTest("Pillow unavailable")
        source = check_output.expected_frame(1)
        image = Image.frombytes("RGB", (960, 540), source)
        frame = check_output.android_frame(image, (0, 0), source, 1)
        self.assertEqual(frame["mismatches"], 0)
        self.assertEqual(frame["fnv1a64"], frame["referenceFnv1a64"])
        comparison = check_output.diagnose_layers(complete_trace(), frame, frame)
        self.assertEqual(comparison["status"], "incomplete")
        self.assertNotEqual(comparison.get("android"), "pass")
        result = check_output.diagnose_layers(complete_trace(), frame, dict(frame, gen=2))
        self.assertEqual(result["breakPoint"], "android_output")
        image.putpixel((959, 539), (0, 0, 254))
        self.assertEqual(check_output.android_frame(image, (0, 0), source, 1)["mismatches"], 1)
        with self.assertRaises(ValueError):
            check_output.android_frame(image, (0, 0), source, 2)

    def test_screen_receipts_and_input_belong_to_one_session(self):
        try:
            from PIL import Image
        except ImportError:
            self.skipTest("Pillow unavailable")
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            layers = root / "layers.jsonl"
            trace = complete_trace()
            layers.write_text("".join(json.dumps(r) + "\n" for r in trace))
            for gen, key in enumerate(("first", "actual"), 1):
                source = check_output.expected_frame(gen)
                crop = Image.frombytes("RGB", (960, 540), source)
                im = Image.new("RGB", (1280, 720))
                im.paste(crop, (160, 90))
                capture, screen = root / (key + ".png"), root / ("screen-" + key + ".png")
                im.save(capture)
                crop.save(screen)
                (root / ("fresh-" + key + ".png")).write_bytes(capture.read_bytes())
                display = check_output.android_frame(crop, (0, 0), source, gen)
                display["origin"] = [60, 930]
                receipt = dict(gen=gen, sha256=hashlib.sha256(capture.read_bytes()).hexdigest(),
                               display=dict(display, rawSrgbMismatches=0), readyPhoneUptimeS=str(gen),
                               receiverNs=gen*10**9+100, commitNs=gen*10**9+200, afterScreencapS=gen+0.5)
                (root / f"stream-{gen}.json").write_text(json.dumps(receipt))
            window = dict(stage="done", input="complete", firstCorrectFrame="0",
                          verifiedFrames="2", verifiedPixels="1036800", cleanup="complete",
                          **{k: "true" for k in ("left", "right", "relative", "scroll", "wPressed", "wReleased", "escape")})
            data = dict(layers=trace, window=window, requireInput=True, traceLayers=True, returncode=0)
            report = root / "result.json"
            report.write_text(json.dumps(data))
            (root / "inputs.txt").write_text("Wayland isolated seat events dispatched\n")
            logs = root / "receiver.log"
            lines = ["receiver_ready", "committed gen=1", "committed gen=2"]
            logs.write_text("".join("I/OEFrameQA(123): " + line + "\n" for line in lines))

            def evidence(image=screen):
                return check_output.verify_android_session(capture, image, layers, 2)

            self.assertEqual(evidence()["status"], "corroborated")
            self.assertEqual(evidence(capture)["status"], "failed")
            previous = root / "previous"
            previous.mkdir()
            other = previous / screen.name
            other.write_bytes(screen.read_bytes())
            self.assertEqual(evidence(other)["status"], "failed")
            window["left"] = "false"
            report.write_text(json.dumps(data))
            self.assertEqual(evidence()["status"], "failed")
            window["left"] = "true"
            data["layers"] = trace[:-1]
            report.write_text(json.dumps(data))
            self.assertEqual(evidence()["status"], "failed")
            data["layers"] = trace
            report.write_text(json.dumps(data))
            logs.unlink()
            self.assertEqual(evidence()["status"], "incomplete")
            logs.write_text("W/OEFrameQA(123): receiver_incomplete\n")
            self.assertEqual(evidence()["status"], "failed")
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
        self.assertEqual(diag["breakPoint"], "wl_shm_precommit")
        self.assertEqual(diag["status"], "failed")
        self.assertEqual(diag["observedFailure"], "compositor")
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
            "swap_wait",
        )
        # All guest layers pass -> Android explicitly unmeasured.
        ok_diag = check_output.diagnose_layers(
            complete_trace(),
            compositor=dict(gen=2, allBlack=False, mismatches=0),
        )
        self.assertEqual(ok_diag["breakPoint"], "none_headless_only")
        self.assertEqual(ok_diag["android"], "unmeasured")
        # Missing or boolean mismatches field MUST fail closed (never pass as 0).
        trace = complete_trace()
        del trace[1]["mismatches"]
        self.assertEqual(check_output.check_transport(trace)["breakPoint"], "wl_shm_precommit")
        self.assertEqual(check_output.check_transport(trace)["status"], "incomplete")
        for value in (False, 17):
            trace[1]["mismatches"] = value
            self.assertEqual(check_output.check_transport(trace)["breakPoint"], "wl_shm_precommit")
            self.assertEqual(check_output.check_transport(trace)["status"], "failed")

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
        self.assertIsNotNone(probe.validate_layers(bb))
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

    def test_check_output_cli_with_layers_contract(self):
        try:
            from PIL import Image
        except ImportError:
            self.skipTest("Pillow unavailable")
        script = Path(__file__).resolve().parent / "lwjgl" / "check_output.py"
        frame = check_output.expected_frame(2)
        with tempfile.TemporaryDirectory(prefix="oe-check-cli-") as tmp:
            tdir = Path(tmp)
            png = tdir / "ok.png"
            Image.frombytes("RGB", (check_output.WIDTH, check_output.HEIGHT), frame).save(png)
            base_layers = complete_trace()
            layers_ok = tdir / "layers_ok.jsonl"
            layers_ok.write_text("".join(json.dumps(r) + "\n" for r in base_layers), encoding="utf-8")
            res_ok = subprocess.run(
                [sys.executable, "-B", str(script), str(png), "--layers", str(layers_ok)],
                capture_output=True, text=True, check=False,
            )
            self.assertEqual(res_ok.returncode, 0, msg=res_ok.stderr)
            out_ok = json.loads(res_ok.stdout)
            self.assertEqual(out_ok["mismatches"], 0)
            self.assertEqual(out_ok["diagnosis"]["breakPoint"], "none_headless_only")
            self.assertEqual(out_ok["diagnosis"]["android"], "unmeasured")

            # Negative 1: precommit mismatch (missing/nonzero) caught even when PNG is valid.
            bad_pre = list(base_layers)
            bad_pre[1] = dict(bad_pre[1], mismatches=12)
            layers_bad = tdir / "layers_bad.jsonl"
            layers_bad.write_text("".join(json.dumps(r) + "\n" for r in bad_pre), encoding="utf-8")
            res_bad = subprocess.run(
                [sys.executable, "-B", str(script), str(png), "--layers", str(layers_bad)],
                capture_output=True, text=True, check=False,
            )
            self.assertEqual(res_bad.returncode, 1, msg=res_bad.stderr)
            self.assertEqual(json.loads(res_bad.stdout)["diagnosis"]["breakPoint"], "wl_shm_precommit")

            missing = [r for r in base_layers if r["layer"] != "wl_shm_precommit"]
            layers_bad.write_text("".join(json.dumps(r) + "\n" for r in missing), encoding="utf-8")
            no_shm = subprocess.run(
                [sys.executable, "-B", str(script), str(png), "--layers", str(layers_bad)],
                capture_output=True, text=True, check=False,
            )
            self.assertEqual(no_shm.returncode, 1)
            self.assertEqual(json.loads(no_shm.stdout)["diagnosis"]["status"], "incomplete")

            # Negative 2: all-black compositor PNG returns exit code 1 and attributes compositor.
            black_png = tdir / "black.png"
            Image.new("RGB", (check_output.WIDTH, check_output.HEIGHT), (0, 0, 0)).save(black_png)
            res_blk = subprocess.run(
                [sys.executable, "-B", str(script), str(black_png), "--layers", str(layers_ok)],
                capture_output=True, text=True, check=False,
            )
            self.assertEqual(res_blk.returncode, 1)
            out_blk = json.loads(res_blk.stdout)
            self.assertTrue(out_blk["allBlack"])
            self.assertEqual(out_blk["diagnosis"]["breakPoint"], "compositor")

            # Negative 3: shifted/misaligned PNG (1px shift) returns exit code 1.
            shifted = Image.new("RGB", (check_output.WIDTH, check_output.HEIGHT), (0, 0, 255))
            shifted.paste(Image.frombytes("RGB", (check_output.WIDTH, check_output.HEIGHT), frame), (1, 0))
            shift_png = tdir / "shift.png"
            shifted.save(shift_png)
            res_shf = subprocess.run(
                [sys.executable, "-B", str(script), str(shift_png), "--layers", str(layers_ok)],
                capture_output=True, text=True, check=False,
            )
            self.assertEqual(res_shf.returncode, 1)
            self.assertGreater(json.loads(res_shf.stdout)["mismatches"], 0)


if __name__ == "__main__":
    unittest.main()
