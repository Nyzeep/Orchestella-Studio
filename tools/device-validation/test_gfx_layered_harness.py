#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Unit & regression tests for gfx_layered_harness.py (L1-L7, counterexamples, timeouts, perf)."""
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
import gfx_layered_harness as harness

SMITHAY_ZINK_LOG = "\n".join([
    "[uml-vk] device=integrated",
    "smithay::backend::winit: Window created window=1001",
    "smithay::backend::winit: Winit backend: Wayland",
    'smithay::backend::renderer::gles: GL Version: "OpenGL ES 3.2 Mesa 25.0.7"',
    'smithay::backend::renderer::gles: GL Renderer: "zink Vulkan 1.1(Orchestella Virtual Vulkan GPU (Host NDK) (Driver Unknown))"',
])
QT_ZINK_LOG = (
    "qt.rhi.general: OpenGL VENDOR: Mesa RENDERER: zink Vulkan 1.1("
    "Orchestella Virtual Vulkan GPU (Host NDK) (Driver Unknown)) VERSION: OpenGL ES 3.2 Mesa"
)
QT_SW_LOG = "OpenGL VENDOR: Mesa RENDERER: llvmpipe (LLVM 19) VERSION: 4.5"


class GfxLayeredHarnessTest(unittest.TestCase):
    def test_timeline_boundary_uses_one_semaphore_and_independent_observations(self):
        from gfx_timeline import compare_wait
        guest = "[session-meta] run_id=g\n[uml-vk] timeline current=42 target=45 count=1\n"
        host = ("[host-meta] run_id=g\n"
                "[uml-vk-host] timeline_pair target=45 current=42 last_completed_seq=42 first_incomplete_seq=43 sem=91\n"
                "[uml-vk-host] timeline_timeout current=42 target=45 count=1 waited_ms=1019 sem=91\n"
                "[uml-vk-host] timeline_timeout current=42 target=45 count=1 waited_ms=6023 sem=91\n")
        for seq in (42, 43):
            fields = f"seq={seq} sig={seq} wait=0 kind=legacy cmds=1 vr=0"
            guest += f"Niri [uml-vk] qdetail {fields} tl=1 same=1\n"
            host += (f"[uml-vk-host] submit {fields} q=4 ssem=91:1 batches=1\n"
                     f"[uml-vk-host] submit_batch seq={seq} idx=0 sc=1 cc=1 cb0=7 ssem=91:{seq}\n"
                     f"[uml-vk-host] submit_cb seq={seq} idx=0 id=7 recording={seq}\n"
                     f"[uml-vk-host] submit_sig seq={seq} att0=5@g{seq} desc_v=2 desc_h=abc "
                     "rp_fmt=37 fb=630x674 load=2 store=0 lay=2->2 rp_id=8 fb_id=9 skipped=0\n"
                     f"[uml-vk-host] submit_bar seq={seq} idx=0 kind=2 res=5@g{seq}\n")
        report = compare_wait(guest, host, "g")
        self.assertEqual(report["status"], "stalled")
        def tagged(trace, device):
            return "".join(line if "-meta]" in line else line.rstrip() + " dev=" + device + "\n"
                           for line in trace.splitlines(True))
        guest2 = tagged(guest.replace("count=1", "count=1 sem=91"), "3@g2")
        host2 = tagged(host, "3@g2")
        earlier = tagged(host[host.index("[uml-vk-host] submit "):].replace("q=4", "q=9"), "3@g1")
        matched = compare_wait(guest2, earlier + host2, "g")
        self.assertEqual(matched["status"], "stalled")
        self.assertEqual(matched["device"], "3@g2")
        for invalid in (host2.replace("3@g2", "3@g1"), host2.replace("3@g2", "3@g0"),
                        host2.replace(" dev=3@g2", "", 1), host2.replace("recording=43", "recording=0")):
            self.assertEqual(compare_wait(guest2, invalid, "g")["status"], "unverified")
        self.assertEqual(compare_wait(guest, host2, "g")["status"], "unverified")
        self.assertTrue(report["first_pending"]["attachment_barrier_match"])
        self.assertIn("cb", report["changes"])
        self.assertEqual(compare_wait(guest.replace("same=1", "same=0"), host, "g")["status"], "unverified")
        shifted = compare_wait(guest.replace("seq=42", "seq=10").replace("seq=43", "seq=12"),
                               host.replace("seq=42", "seq=10").replace("seq=43", "seq=12"), "g")
        self.assertEqual(shifted["first_pending"]["seq"], 12)
        self.assertFalse(shifted["consecutive"])
        for old, new in (("6023", "1019"), ("ssem=91:1", "ssem=92:1"), ("91:43", "91:44"),
                         ("cb0=7", "cb0=8"), ("count=1", "count=2"), ("6023 sem=91", "6023 sem=93"),
                         ("run_id=g", "run_id=old run_id=g"), ("skipped=0", "skipped=1"),
                         ("run_id=g", "run_id=b"), ("recording=43", "recording=abc"),
                         ("sig=43", "sig=44"), ("vr=0", "vr=-4")):
            result = compare_wait(guest, host.replace(old, new), "g")
            self.assertTrue(result["stop"])
            self.assertEqual(result["status"], "unverified", old)

    # --- Mandatory R14 B0 counterexamples ---
    def test_render_join_is_scoped_to_run_device_and_recording(self):
        from gfx_timeline import compare_frames
        guest = ("[session-meta] run_id=g\n"
                 "Niri [uml-vk] render_submit seq=10 sem=91 sig=10 cmds=2 dev=3@g2 vr=0\n"
                 "Niri [uml-vk] presenter_diag seq=3 w=1278 h=692 hash=90788664338c31bf chroma=13308\n")
        row = ("[uml-vk-host] render_submit seq=10 sem=91 sig=10 cmds=2 vr=0 cb0=8@r49 cb1=7@r48 "
               "first_att=17@g26 fb=1278x692 draw=7 skipped=0 dev=3@g2\n")
        host = "[host-meta] run_id=g\n" + row.replace("3@g2", "3@g1").replace("draw=7", "draw=1") + row
        result = compare_frames(guest, host, "g")
        self.assertEqual((result["matched"], result["conflicts"]), (1, 0))
        self.assertEqual(result["frames"][0]["preceding_submits"][0]["draw"], "7")
        self.assertFalse(result["frames"][0]["commit_match"])
        commit = "Niri [uml-vk] presenter_commit surface=19 seq=3 width=1278 height=692 hash=90788664338c31bf\n"
        frame = compare_frames(guest + commit, host, "g")["frames"][0]
        self.assertTrue(frame["commit_match"])
        self.assertEqual(frame["devices"], ["3@g2"])
        self.assertFalse(compare_frames(guest + commit.replace("692", "693"), host, "g")["frames"][0]["commit_match"])
        with self.assertRaises(ValueError):
            compare_frames(guest + commit + commit, host, "g")
        self.assertTrue(result["stop"])
        for bad in (host + row, host.replace("3@g2", "3@g4"), host.replace("@r48", "@r0"),
                    host.replace("@g26", "@g0"), host.replace("skipped=0", "skipped=1")):
            self.assertEqual(compare_frames(guest, bad, "g")["conflicts"], 1)
        with self.assertRaises(ValueError):
            compare_frames(guest, host, "wrong")

    def test_counterexample_l3_l4_l5_stall_and_bad_cleanup_must_not_pass(self):
        bad_log = "\n".join([
            SMITHAY_ZINK_LOG,
            "[uml-vk] presenter=readback",
            "[uml-vk] presenter=mixed",
            "[uml-vk] timeline target=17 current=16 count=1",
        ])
        host = {"exit_cleanup_ok": False}
        for layer in ("L3", "L4", "L5"):
            with self.subTest(layer=layer):
                report = harness.parse_layer_log(layer, bad_log, host_metrics=host, require_hw=True)
                self.assertEqual(report.status, "fail")
                self.assertIn("timeline_stall_16_of_17", report.failure_reasons)
                self.assertIn("exit_cleanup_failed", report.failure_reasons)
                self.assertEqual(report.stages.gpu_complete, "fail")
                self.assertEqual(report.stages.exit_cleanup, "fail")
                self.assertNotEqual(report.stages.actual_pixels, "ok")
                self.assertNotEqual(report.stages.input_response, "ok")

    def test_counterexample_l3_l4_l5_readback_mixed_without_frames_or_input_is_unverified(self):
        no_evidence = "\n".join([
            SMITHAY_ZINK_LOG,
            "[uml-vk] presenter=readback",
            "[uml-vk] presenter=mixed",
        ])
        for layer in ("L3", "L4", "L5"):
            with self.subTest(layer=layer):
                report = harness.parse_layer_log(layer, no_evidence, require_hw=True)
                self.assertEqual(report.status, "unverified")

    def test_counterexample_l7_qt_zink_with_segfault_must_not_pass(self):
        dms_log = "\n".join([
            QT_ZINK_LOG,
            "ClientLog: ERROR go: UI exited: signal: segmentation fault",
        ])
        report = harness.parse_layer_log(
            "L7",
            "[uml-vk] device=integrated\n[session-exit] mode=dms-only rc=0 exit_cleanup_ok=1",
            dms_text=dms_log,
            require_hw=True,
            interactive_evidence={"frames_verified": 5, "keyboard_ok": True, "output_readback_ok": True},
        )
        self.assertEqual(report.status, "fail")
        self.assertEqual(report.dms_backend, "gpu_hw")
        self.assertIn("dms_crash", report.failure_reasons)
        self.assertEqual(report.stages.exit_cleanup, "fail")
        self.assertTrue(report.crash_cues)

    def test_later_success_markers_cannot_overwrite_earlier_failure(self):
        log = "\n".join([
            SMITHAY_ZINK_LOG,
            "[uml-vk] first_fail op=queue_present stage=wayland seq=13 vr=-4",
            "[uml-vk] wayland=mixed",
            "[uml-vk] perf2 win_frames=300 win_rpcs=600 win_bytes=4096 cum_rpcs=600 cum_bytes=4096 "
            "direct_sampled=0 direct=0 readback=300 copies=300 qp_n=128 qp_p50=1200 qp_p95=2400 qp_max=3200 "
            "disp_n=0 disp_p50=0 disp_p95=0 disp_max=0 flat=0 same=0 resizes=0",
            "IPC listening on: /run/user/1000/niri.wayland-1.10.sock",
            "[session-exit] mode=niri-only rc=0 exit_cleanup_ok=1",
        ])
        report = harness.parse_layer_log("L3", log, require_hw=True, exit_code=0)
        self.assertEqual(report.status, "fail")
        self.assertIn("guest_first_fail", report.failure_reasons)

    def test_single_frame_only_cannot_pass_l2_l3_l4(self):
        l2_one = "\n".join([
            "[uml-vk] device=integrated",
            "[uml-vk] swapchain=wayland",
            "[gfx-scene] mode=single frames=1 distinct=1 exit=ok",
            "GFX_SINGLE_OK 1",
        ])
        self.assertNotEqual(harness.parse_layer_log("L2", l2_one, require_hw=True, min_frames=300).status, "pass")
        self.assertNotEqual(harness.parse_layer_log("L2", l2_one, require_hw=True, min_frames=1).status, "pass")
        l3_one = "\n".join([
            SMITHAY_ZINK_LOG,
            "[uml-vk] swapchain=wayland",
            "[uml-vk] wayland=mixed",
            "[uml-vk] perf2 win_frames=1 win_rpcs=2 win_bytes=100 cum_rpcs=2 cum_bytes=100 "
            "direct_sampled=0 direct=0 readback=1 copies=1 qp_n=1 qp_p50=100 qp_p95=100 qp_max=100 "
            "disp_n=0 disp_p50=0 disp_p95=0 disp_max=0 flat=0 same=0 resizes=0",
            "IPC listening on: /run/user/1000/niri.wayland-1.10.sock",
            "[session-exit] mode=niri-only rc=0 exit_cleanup_ok=1",
        ])
        self.assertEqual(harness.parse_layer_log("L3", l3_one, require_hw=True).status, "unverified")
        self.assertEqual(harness.parse_layer_log("L4", l3_one, require_hw=True).status, "unverified")

    def test_missing_window_and_missing_keyboard_receipt_cannot_pass_l4_l6(self):
        base_frames = "\n".join([
            SMITHAY_ZINK_LOG,
            "[uml-vk] swapchain=wayland",
            "[uml-vk] wayland=mixed",
            "[uml-vk] perf2 win_frames=10 win_rpcs=20 win_bytes=2000 cum_rpcs=20 cum_bytes=2000 "
            "direct_sampled=0 direct=0 readback=10 copies=10 qp_n=10 qp_p50=900 qp_p95=1200 qp_max=1500 "
            "disp_n=0 disp_p50=0 disp_p95=0 disp_max=0 flat=0 same=0 resizes=0",
            "IPC listening on: /run/user/1000/niri.wayland-1.10.sock",
            "[session-exit] mode=foot-only rc=0 exit_cleanup_ok=1",
        ])
        # Missing foot window
        self.assertEqual(
            harness.parse_layer_log(
                "L4", base_frames, require_hw=True,
                interactive_evidence={"keyboard_ok": True, "output_readback_ok": True},
            ).status,
            "unverified",
        )
        # Window present, missing keyboard receipt
        self.assertEqual(
            harness.parse_layer_log(
                "L4", base_frames + "\napp_id=\"orchestella-nested\"", require_hw=True,
            ).status,
            "unverified",
        )
        # L6 missing dms:bar
        self.assertEqual(
            harness.parse_layer_log(
                "L6", base_frames, require_hw=True,
                interactive_evidence={"dms_alive": True, "keyboard_ok": True, "output_readback_ok": True},
            ).status,
            "unverified",
        )

    def test_differing_log_prefixes_and_ansi_are_parsed_uniformly(self):
        prefixed = "\n".join([
            "Niri [uml-vk] device=integrated",
            "Niri [uml-vk] swapchain=wayland",
            "Niri \x1b[32mINFO\x1b[0m smithay::backend::winit: Window created window=42",
            "Niri \x1b[34mDEBUG\x1b[0m smithay::backend::winit: Winit backend: Wayland",
            'Niri \x1b[32mINFO\x1b[0m smithay::backend::renderer::gles: GL Version: "OpenGL ES 3.2 Mesa"',
            'Niri \x1b[32mINFO\x1b[0m smithay::backend::renderer::gles: GL Renderer: "zink Vulkan 1.1(Orchestella Virtual Vulkan GPU (Host NDK) (Driver Unknown))"',
            "Niri [uml-vk] last_ok seq=17 kind=legacy sig=17 cmds=1",
            "Host: [uml-vk-host] timeline_timeout target=17 current=16 count=1 waited_ms=1003",
            "ClientLog: ERROR go: UI exited: signal: segmentation fault",
        ])
        report = harness.parse_layer_log("L3", prefixed, require_hw=True)
        self.assertEqual(report.status, "fail")
        self.assertEqual(report.niri_backend, "gpu_hw")
        self.assertEqual(report.window_id, "42")
        self.assertIn("host_timeline_timeout_16_of_17", report.failure_reasons)
        self.assertIn("dms_crash", report.failure_reasons)

    def test_early_process_exit_and_stale_log_mixing_fail(self):
        early = SMITHAY_ZINK_LOG + "\n[session-exit] mode=niri-only rc=2 exit_cleanup_ok=0"
        rep_early = harness.parse_layer_log("L3", early, require_hw=True)
        self.assertEqual(rep_early.status, "fail")
        self.assertIn("exit_code_2", rep_early.failure_reasons)

        mixed_runs = "\n".join([
            "[session-meta] run_id=r1 mode=niri-only driver=1 qt_gl=0 zink_descriptors=unset",
            SMITHAY_ZINK_LOG,
            "[session-meta] run_id=r2 mode=niri-only driver=1 qt_gl=0 zink_descriptors=unset",
        ])
        rep_mixed = harness.parse_layer_log("L3", mixed_runs, require_hw=True)
        self.assertEqual(rep_mixed.status, "fail")
        self.assertIn("stale_log_mixed_run_ids", rep_mixed.failure_reasons)

        mixed_windows = SMITHAY_ZINK_LOG + "\nsmithay::backend::winit: Window created window=2002"
        rep_win = harness.parse_layer_log("L3", mixed_windows, require_hw=True)
        self.assertEqual(rep_win.status, "fail")
        self.assertIn("stale_log_mixed_windows", rep_win.failure_reasons)

    def test_prereq_unsatisfied_returns_skipped(self):
        report = harness.parse_layer_log("L5", "", prereq_passed=False)
        self.assertEqual(report.status, "skipped")

    # --- Positive control cases (L1..L7 + software fallback) ---
    def test_l1_positive_and_cpu_rejection(self):
        log = "\n".join([
            "[uml-vk] device=integrated",
            "probe renderer=bridge",
            "probe clear=ok",
            "probe texture=1",
            "probe texture=300",
            "probe elapsed_ms=222000",
            "probe exit=ok",
            "L1_RC=0",
        ])
        ok = harness.parse_layer_log("L1", log, require_hw=True, min_frames=300)
        self.assertEqual(ok.status, "pass")
        self.assertEqual(ok.frames_verified, 300)
        self.assertEqual(ok.stages.actual_pixels, "ok")
        self.assertEqual(ok.stages.present_submit, "unverified")
        self.assertEqual(ok.stages.exit_cleanup, "ok")

        cpu = log.replace("integrated", "cpu").replace("bridge", "other")
        for mixed in ("[uml-vk] device=cpu\n" + log, log + "\n[uml-vk] device=cpu"):
            self.assertEqual(harness.parse_layer_log("L1", mixed).status, "fail")
        self.assertEqual(harness.parse_layer_log("L1", cpu, require_hw=True, min_frames=300).status, "fail")
        self.assertEqual(harness.parse_layer_log("L1", cpu, require_hw=False, min_frames=300).status, "pass")

    def test_l2_l3_l4_l5_l6_l7_positive_controls(self):
        l2 = "\n".join([
            "[uml-vk] device=integrated",
            "[uml-vk] swapchain=wayland",
            "[gfx-scene] window role=xdg_toplevel app_id=orchestella-gfx-l2 window_id=31 run_id=l2_pos width=256 height=192 configures=1 acked=1 resizes=0 mapped=1 output_entered=1 visible=1 close_requested=0",
            "[gfx-scene] denoms rendered=300 queue_accepted=300 gpu_completed=300 readback_verified=300 readback_distinct=300 readback_mismatch=0 present_submitted=300 frame_callbacks=60 display_samples=null",
            "[gfx-scene] latency qp_n=128 qp_p50_us=12000 qp_p95_us=25000 qp_max_us=40000 acq_p95_us=2000 gpu_p95_us=4000 disp_cb_n=60 disp_cb_p50_us=16600 disp_cb_p95_us=33000 disp_cb_max_us=45000",
            "[uml-vk] wsi_stats submitted=300 wl_released=299 readback=300 slow_presents=0 max_submit_us=500 max_fence_us=8000 max_read_us=3000 max_wl_us=200",
            "[gfx-scene] mode=single frames=300 distinct=300 width=256 height=192 pattern=moving_bars elapsed_ms=5000 exit=ok",
            "GFX_SINGLE_OK 300",
            "[display-sample] run_id=l2_pos window_id=31 samples=3 distinct=3 screenshot_ok=1",
        ])
        l2_rep = harness.parse_layer_log("L2", l2, require_hw=True, min_frames=300, exit_code=0, run_id="l2_pos")
        self.assertEqual(l2_rep.status, "pass")
        self.assertEqual(l2_rep.window_id, "31")
        self.assertEqual(l2_rep.window_role, "xdg_toplevel")
        self.assertTrue(l2_rep.window_mapped)
        self.assertTrue(l2_rep.window_visible)
        self.assertEqual(l2_rep.perf.readback_verified_frames, 300)
        self.assertEqual(l2_rep.perf.released_buffers, 299)
        self.assertEqual(l2_rep.perf.display_pixel_samples, 3)
        self.assertEqual(l2_rep.perf.callback_latency_samples, 60)
        self.assertEqual(l2_rep.perf.submit_to_display_samples, 0)
        self.assertIsNone(l2_rep.perf.submit_to_display_p95_us)
        self.assertEqual(l2_rep.perf.scene_queue_present_p95_us, 25000)
        for old, new in (("acked=1", "acked=0"), ("window_id=31 samples=", "samples="),
                         ("screenshot_ok=1", ""), ("distinct=3 screenshot_ok", "distinct=4 screenshot_ok"),
                         ("gpu_completed=300", "gpu_completed=0"), ("queue_accepted=300", "queue_accepted=1"),
                         ("readback_mismatch=0", ""), ("readback_distinct=300", "readback_distinct=310"),
                         ("close_requested=0", "close_requested=1")):
            with self.subTest(old=old):
                self.assertNotEqual(harness.parse_layer_log("L2", l2.replace(old, new)).status, "pass")
        headless = l2.split("[display-sample]")[0]
        for claimed in ("r1", "r2"):
            unnamed = headless.replace("run_id=l2_pos", "run_id=unset")
            self.assertNotEqual(harness.parse_layer_log("L2", unnamed, run_id=claimed, interactive_evidence={
                "run_id": claimed, "window_id": "31", "screenshots": [
                    {"run_id": claimed, "window_id": "31", "verified": True, "pixel_sha256": ch * 64}
                    for ch in "ab"]}).status, "pass")
        self.assertEqual(harness.parse_layer_log("L2", "[gfx-scene] mode=single start run_id=other "
                                                "role=xdg_toplevel window_id=31\n" + l2).status, "fail")
        for supplied in ({"run_id": "l2_pos"}, {"run_id": "l2_pos", "window_id": "31"}):
            rep = harness.parse_layer_log("L2", headless, interactive_evidence={
                **supplied, "display_pixel_samples": 3, "display_distinct_samples": 3})
            self.assertEqual(rep.status, "unverified")
            self.assertIsNone(rep.perf.display_pixel_samples)
            self.assertIsNone(rep.window_visible)
        samples = [{"run_id": "l2_pos", "window_id": "31", "verified": True,
                    "pixel_sha256": ch * 64} for ch in "aab"]
        for count in (2, 3):
            rep = harness.parse_layer_log("L2", headless, interactive_evidence={
                "run_id": "l2_pos", "window_id": "31", "screenshots": samples[:count]})
            self.assertEqual(rep.status, "pass" if count == 3 else "unverified")
            self.assertEqual(rep.perf.display_pixel_samples, count)
            self.assertEqual(rep.perf.display_distinct_samples, count - 1)

        l3_solo = "\n".join([
            "[session-meta] run_id=pos_l3 mode=niri-only driver=1 qt_gl=0 zink_descriptors=unset",
            SMITHAY_ZINK_LOG,
            "[uml-vk] swapchain=wayland",
            "[uml-vk] wayland=mixed",
            "[uml-vk] perf2 win_frames=20 win_rpcs=60 win_bytes=20000 cum_rpcs=100 cum_bytes=50000 "
            "direct_sampled=0 direct=0 readback=20 copies=20 qp_n=20 qp_p50=1100 qp_p95=2000 qp_max=2800 "
            "disp_n=0 disp_p50=0 disp_p95=0 disp_max=0 flat=0 same=2 resizes=1",
            "IPC listening on: /run/user/1000/niri.wayland-1.10.sock",
            "[session-ipc] request=outputs outputs_ok=1 count=1",
            "[display-sample] run_id=pos_l3 window_id=1001 samples=2 distinct=2 screenshot_ok=1",
            "[session-exit] mode=niri-only rc=0 run_id=pos_l3 reason=duration_completed group_gone=1 exit_cleanup_ok=1",
        ])
        l3_rep = harness.parse_layer_log("L3", l3_solo, require_hw=True, run_id="pos_l3", exit_code=0)
        self.assertEqual(l3_rep.status, "unverified")
        self.assertEqual(l3_rep.signals["visual_matches_expectation"], "unverified")
        rgb = bytes([64] * 64 * 64 * 3)
        overview = bytearray([38] * len(rgb))
        for y in range(16, 64):
            for x in range(16, 48):
                offset = 3 * (64 * y + x)
                overview[offset:offset + 3] = bytes([64 if y < 48 else min(38, y - 20)]) * 3
        ids = dict(run_id="pos_l3", window_id="1001")
        ie = dict(ids, screenshots=[dict(ids, verified=True, file=phase + ".png",
                                        pixel_sha256=letter * 64)
                                    for phase, letter in zip(("initial", "overview", "returned"), "aba")])
        def score(pixels):
            with tempfile.TemporaryDirectory() as folder:
                archive = Path(folder) / "samples.zip"
                with zipfile.ZipFile(archive, "w"):
                    pass
                with patch.object(harness, "_read_outer_frame", side_effect=[
                        (64, 64, frame) for frame in (rgb, pixels, rgb)]):
                    return harness.parse_layer_log("L3", l3_solo, interactive_evidence=ie,
                                                   sample_archive=archive)
        self.assertEqual(score(overview).status, "pass")
        overview[-3:] = bytes((38, 38, 255))
        bad = score(overview)
        self.assertEqual(bad.status, "fail")
        self.assertIn("r15_chroma_block", bad.failure_reasons)
        self.assertEqual(bad.signals["visual_matches_expectation"], "fail")
        self.assertIn("stale_content", score(rgb).failure_reasons)
        self.assertTrue(l3_rep.ipc_listening)
        self.assertTrue(l3_rep.ipc_response_ok)
        self.assertEqual(l3_rep.session_mode, "niri-only")
        # Hidden EGL swap counters never stand in for real Winit target commits.
        copied = l3_solo + "\n[uml-vk] presenter=readback\n[uml-vk] presenter=mixed"
        self.assertNotEqual(harness.parse_layer_log("L3", copied).status, "pass")
        copied += ("\n[uml-vk] presenter_commit surface=32 seq=1 width=64 height=64 hash=0000000000000001"
                   "\n[uml-vk] presenter_done surface=32 seq=1"
                   "\n[uml-vk] presenter_commit surface=32 seq=2 width=64 height=64 hash=0000000000000002")
        mapped = harness.parse_layer_log("L3", copied)
        self.assertEqual((mapped.status, mapped.window_mapped, mapped.frames_verified), ("unverified", True, 2))
        diag = ("\n[uml-vk] presenter_diag seq=2 w=64 h=64 hash=0000000000000002 "
                "c_2626ff=3 c_132613=0 c_a626a6=0 c_dc5cdc=0 c_dcefdc=0 c_bf40bf=0 "
                "c_36267e=0 c_f5e53e=0 chroma=3 first_xy=3,48")
        result = harness.parse_layer_log("L3", copied + diag)
        self.assertEqual(result.status, "fail")
        self.assertIn("r15_chroma_block", result.failure_reasons)
        self.assertIn("presenter_diag_mismatch",
                      harness.parse_layer_log("L3", copied + diag.replace("w=64", "w=32")).failure_reasons)
        for broken in (copied.replace("presenter_done", "absent"), copied.replace("surface=32 seq=2", "surface=44 seq=2"),
                       copied.replace("hash=0000000000000002", "hash=0000000000000001")):
            self.assertNotEqual(harness.parse_layer_log("L3", broken).status, "pass")
        self.assertEqual(harness.parse_layer_log("L3", l3_solo + "\n[uml-vk-host] isolated_exit remaining=0 quarantine=1").status, "fail")
        outer = harness.parse_layer_log("L3", l3_solo, exit_code=124)
        self.assertEqual((outer.exit_reason, outer.session_exit_reason), ("outer_timeout", "duration_completed"))
        self.assertEqual(harness.parse_layer_log("L3", l3_solo, exit_code=124, prereq_passed=False).status, "fail")
        for extra in ("[session-client] mode=full exit_rc=0",
                      "[session-ipc] request=outputs phase=end outputs_ok=1 count=0",
                      "[uml-vk-host] destroy_device_quarantine dev=3 reason=wait_idle_timeout timeout_ms=10 in_flight=0",
                      "[uml-vk] queue seq=1 wait=0 signal=1 same=0 commands=2 result=-4",
                      "[uml-vk] wsi img=1 w=8 h=8 acq=1 wl_busy=1 gpu_busy=1 direct=0 readback=1 vr=-4"):
            with self.subTest(extra=extra):
                self.assertEqual(harness.parse_layer_log("L3", l3_solo + "\n" + extra).status, "fail")
        self.assertEqual(harness.parse_layer_log("L3", l3_solo, host_text="unbound").status, "unverified")
        self.assertEqual(harness.parse_layer_log("L3", l3_solo,
                         host_text="[host-meta] run_id=pos_l3 window_id=1001").status, "unverified")
        self.assertNotEqual(harness.parse_layer_log("L3", l3_solo.replace("session-meta", "missing")).status, "pass")
        for old, new in (("group_gone=1", "group_gone=1 client_rc=2"),
                         ("group_gone=1", "group_gone=1 proc_rc=-11"),
                         ("count=1", "count=0"), ("request=outputs", "request=unrelated"),
                         ("screenshot_ok=1", ""), ("reason=duration_completed", "reason=compositor_exited_before_duration")):
            with self.subTest(old=old, new=new):
                self.assertNotEqual(harness.parse_layer_log("L3", l3_solo.replace(old, new)).status, "pass")
        self.assertEqual(harness.parse_layer_log("L3", l3_solo + "\n[session-client] mode=full exit_rc=4").status, "fail")
        self.assertEqual(harness.parse_layer_log("L3", l3_solo + "\n[session-meta] run_id=pos_l3 mode=full driver=1 qt_gl=0 zink_descriptors=unset").status, "fail")

        common_hw = "\n".join([
            "[session-meta] run_id=pos mode=foot-only driver=1 qt_gl=0 zink_descriptors=unset",
            SMITHAY_ZINK_LOG,
            "[uml-vk] swapchain=wayland",
            "[uml-vk] wayland=mixed",
            "[uml-vk] perf2 win_frames=20 win_rpcs=60 win_bytes=20000 cum_rpcs=100 cum_bytes=50000 "
            "direct_sampled=0 direct=0 readback=20 copies=20 qp_n=20 qp_p50=1100 qp_p95=2000 qp_max=2800 "
            "disp_n=0 disp_p50=0 disp_p95=0 disp_max=0 flat=0 same=2 resizes=1",
            "[session-ipc] request=outputs outputs_ok=1 count=1",
            "[display-sample] run_id=pos window_id=1001 samples=2 distinct=2 screenshot_ok=1",
            "[session-exit] mode=foot-only rc=0 run_id=pos exit_cleanup_ok=1",
        ])
        l4_log = (common_hw + '\n[session-ipc] request=windows app_id=orchestella-nested ok=1 count=1'
                  '\n[session-client] mode=foot-only foot_alive=1\n[input-check] keyboard=ok output=ok')
        self.assertEqual(harness.parse_layer_log("L4", l4_log, require_hw=True, run_id="pos").status, "unverified")
        for old, new in (("ok=1 count=1\n[session-client]", "ok=1 count=0\n[session-client]"),
                         ("foot_alive=1", "foot_alive=0"), ("foot_alive=1", "foot_rc=-11 requested_stop=1"),
                         ("mode=foot-only foot_alive=1", "mode=full exit_rc=0"),
                         ("foot_alive=1", "foot_rc=0 requested_stop=0")):
            with self.subTest(new=new):
                self.assertEqual(harness.parse_layer_log("L4", l4_log.replace(old, new)).status, "fail")
        self.assertNotEqual(harness.parse_layer_log("L4", l4_log.replace("request=windows", "request=other")).status, "pass")
        l5_log = l4_log + "\n[l5-check] dual_terminals=1 tiling=1 resize=1 fullscreen=1 overview=1 ime=1 rotate=1 return_term_count=3 duration_s=300"
        self.assertNotEqual(harness.parse_layer_log("L5", l5_log.replace("duration_s=300", "duration_s=3")).status, "pass")
        self.assertEqual(
            harness.parse_layer_log("L5", l5_log, require_hw=True, run_id="pos", prereq_passed=True).status,
            "pass",
        )
        l6_log = "\n".join([
            "[session-meta] run_id=pos mode=dms-only driver=1 qt_gl=0 zink_descriptors=unset",
            SMITHAY_ZINK_LOG,
            "[uml-vk] swapchain=wayland",
            "[uml-vk] wayland=mixed",
            "[uml-vk] perf2 win_frames=20 win_rpcs=60 win_bytes=20000 cum_rpcs=100 cum_bytes=50000 "
            "direct_sampled=0 direct=0 readback=20 copies=20 qp_n=20 qp_p50=1100 qp_p95=2000 qp_max=2800 "
            "disp_n=0 disp_p50=0 disp_p95=0 disp_max=0 flat=0 same=2 resizes=1",
            'namespace="dms:bar"',
            "[session-client] mode=dms-only dms_alive=1",
            "[input-check] keyboard=ok output=ok",
            "[session-exit] mode=dms-only rc=0 run_id=pos exit_cleanup_ok=1",
        ])
        dms_sw_bound = f"[dms-meta] run_id=pos window_id=1001\n{QT_SW_LOG}"
        dms_checks = {"window_id": "1001", "dms_frames_verified": 2, "dms_input_ok": True,
                      "dms_alive": True, "dms_bar_present": True, "dms_exit_code": 0}
        self.assertEqual(harness.parse_layer_log("L6", l6_log, dms_text=dms_sw_bound, require_hw=True, run_id="pos").status, "unverified")
        self.assertEqual(harness.parse_layer_log("L6", l6_log, dms_text=dms_sw_bound, require_hw=True, run_id="pos",
                                                interactive_evidence={**dms_checks, "run_id": "pos"}).status, "pass")
        l7_hw = harness.parse_layer_log(
            "L7",
            "[session-meta] run_id=pos_l7 mode=dms-only driver=1 qt_gl=1 zink_descriptors=unset\n"
            + SMITHAY_ZINK_LOG + "\n[session-exit] mode=dms-only rc=0 run_id=pos_l7 exit_cleanup_ok=1",
            dms_text=f"[dms-meta] run_id=pos_l7 window_id=1001\n{QT_ZINK_LOG}\n[input-check] keyboard=ok output=ok",
            require_hw=True,
            run_id="pos_l7",
            interactive_evidence={**dms_checks, "run_id": "pos_l7", "frames_verified": 4},
        )
        self.assertEqual(l7_hw.status, "pass")
        self.assertEqual(l7_hw.dms_backend, "gpu_hw")
        # Software L7 fails when hardware required, passes when software explicitly allowed.
        self.assertEqual(
            harness.parse_layer_log(
                "L7",
                "[session-meta] run_id=sw_l7 mode=dms-only driver=0 qt_gl=0 zink_descriptors=unset\n"
                "smithay::backend::winit: Window created window=1001\n"
                "[session-exit] mode=dms-only rc=0 run_id=sw_l7 exit_cleanup_ok=1",
                dms_text=f"[dms-meta] run_id=sw_l7 window_id=1001\n{QT_SW_LOG}\n[input-check] keyboard=ok output=ok",
                require_hw=True,
                run_id="sw_l7",
                interactive_evidence={**dms_checks, "run_id": "sw_l7", "frames_verified": 2},
            ).status,
            "fail",
        )
        self.assertEqual(
            harness.parse_layer_log(
                "L7",
                "[session-meta] run_id=sw_l7 mode=dms-only driver=0 qt_gl=0 zink_descriptors=unset\n"
                "smithay::backend::winit: Window created window=1001\n"
                "[session-exit] mode=dms-only rc=0 run_id=sw_l7 exit_cleanup_ok=1",
                dms_text=f"[dms-meta] run_id=sw_l7 window_id=1001\n{QT_SW_LOG}\n[input-check] keyboard=ok output=ok",
                require_hw=False,
                run_id="sw_l7",
                interactive_evidence={**dms_checks, "run_id": "sw_l7", "frames_verified": 2},
            ).status,
            "pass",
        )

    # --- Mandatory R15 B0 four counterexamples + L1 unified replay ---
    def test_r15_counterexample_a_outer_exit_code_conflict_never_overwritten_by_session_zero(self):
        l3_positive = "\n".join([
            "[session-meta] run_id=pos_a mode=niri-only driver=1 qt_gl=0 zink_descriptors=unset",
            SMITHAY_ZINK_LOG,
            "[uml-vk] swapchain=wayland",
            "[uml-vk] wayland=mixed",
            "[uml-vk] perf2 win_frames=20 win_rpcs=60 win_bytes=20000 cum_rpcs=100 cum_bytes=50000 "
            "direct_sampled=0 direct=0 readback=20 copies=20 qp_n=20 qp_p50=1100 qp_p95=2000 qp_max=2800 "
            "disp_n=0 disp_p50=0 disp_p95=0 disp_max=0 flat=0 same=2 resizes=0",
            "[session-ipc] request=outputs outputs_ok=1 count=1",
            "[session-exit] mode=niri-only rc=0 run_id=pos_a exit_cleanup_ok=1",
        ])
        for outer_rc in (1, 124, 130):
            with self.subTest(outer_rc=outer_rc):
                rep = harness.parse_layer_log("L3", l3_positive, require_hw=True, run_id="pos_a", exit_code=outer_rc)
                self.assertEqual(rep.status, "fail")
                self.assertEqual(rep.exit_code, outer_rc)
                self.assertEqual(rep.outer_exit_code, outer_rc)
                self.assertEqual(rep.session_exit_code, 0)
                self.assertEqual(rep.exit_code_sources["outer"], outer_rc)
                self.assertEqual(rep.exit_code_sources["session_exit"], 0)
                self.assertIn(f"exit_code_conflict_outer_{outer_rc}_session_0", rep.failure_reasons)
                self.assertIn(f"exit_code_{outer_rc}", rep.failure_reasons)
                self.assertEqual(rep.stages.exit_cleanup, "fail")
                if outer_rc == 124:
                    self.assertIn("outer_timeout_124", rep.failure_reasons)
                    self.assertEqual(rep.exit_reason, "outer_timeout")

    def test_r15_counterexample_b_l2_without_output_samples_must_be_unverified(self):
        gen_only = "\n".join([
            "[uml-vk] device=integrated",
            "[uml-vk] swapchain=wayland",
            "[gfx-scene] mode=single start width=256 height=192 target_frames=300",
            "[gfx-scene] mode=single frame=1 distinct=1",
            "[gfx-scene] mode=single frame=300 distinct=300",
            "[gfx-scene] mode=single frames=300 distinct=300 width=256 height=192 pattern=moving_bars elapsed_ms=5000 exit=ok",
            "GFX_SINGLE_OK 300",
        ])
        rep = harness.parse_layer_log("L2", gen_only, require_hw=True, min_frames=300, exit_code=0)
        self.assertEqual(rep.status, "unverified")
        self.assertEqual(rep.stages.process_start, "ok")
        self.assertEqual(rep.stages.exit_cleanup, "ok")
        self.assertEqual(rep.stages.actual_pixels, "unverified")
        self.assertEqual(rep.perf.readback_frames, 0)
        self.assertIsNone(rep.perf.display_pixel_samples)

        # Even R14's 300-readback log with empty window_id and disp_n=0 must NOT pass L2.
        r14_readback_only = "\n".join([
            "[uml-vk] device=integrated",
            "[uml-vk] swapchain=wayland",
            "[uml-vk] wayland=mixed",
            "[uml-vk] perf2 win_frames=300 win_rpcs=1534 win_bytes=117964800 cum_rpcs=1535 cum_bytes=117964800 "
            "direct_sampled=0 direct=0 readback=300 copies=300 qp_n=128 qp_p50=13993 qp_p95=1015514 qp_max=1025150 "
            "disp_n=0 disp_p50=0 disp_p95=0 disp_max=0 flat=0 same=0 resizes=0",
            "[gfx-scene] mode=single frames=300 distinct=300 width=256 height=192 pattern=moving_bars elapsed_ms=70365 exit=ok",
            "GFX_SINGLE_OK 300",
        ])
        rep_r14 = harness.parse_layer_log("L2", r14_readback_only, require_hw=True, min_frames=300, exit_code=0)
        self.assertEqual(rep_r14.status, "unverified")
        self.assertEqual(rep_r14.stages.gpu_complete, "ok")
        self.assertEqual(rep_r14.stages.actual_pixels, "unverified")
        self.assertEqual(rep_r14.perf.readback_frames, 300)
        self.assertIsNone(rep_r14.perf.display_pixel_samples)

    def test_r15_counterexample_c_l6_l7_reject_cross_run_and_unbound_artifacts(self):
        l6_main = "\n".join([
            "[session-meta] run_id=pos mode=dms-only driver=1 qt_gl=0 zink_descriptors=unset",
            SMITHAY_ZINK_LOG,
            "[uml-vk] swapchain=wayland",
            "[uml-vk] wayland=mixed",
            "[session-client] mode=dms-only dms_alive=1",
            "[input-check] keyboard=ok output=ok",
            "[session-exit] mode=dms-only rc=0 run_id=pos exit_cleanup_ok=1",
        ])
        # 1. Cross-run DMS text (run_id=different) MUST fail closed.
        dms_other_run = '[session-meta] run_id=different mode=dms-only driver=0 qt_gl=0 zink_descriptors=unset\nnamespace="dms:bar"\n' + QT_SW_LOG
        rep_cross = harness.parse_layer_log("L6", l6_main, dms_text=dms_other_run, require_hw=True, run_id="pos")
        self.assertEqual(rep_cross.status, "fail")
        self.assertIn("dms_run_id_mismatch", rep_cross.failure_reasons)

        # 2. Unbound DMS text without run_id MUST NOT satisfy L6 bar evidence.
        rep_unbound = harness.parse_layer_log("L6", l6_main, dms_text='namespace="dms:bar"\n' + QT_SW_LOG, require_hw=True, run_id="pos")
        self.assertEqual(rep_unbound.status, "unverified")

        # 3. Cross-run host log MUST fail closed.
        rep_host = harness.parse_layer_log(
            "L6",
            l6_main + '\nnamespace="dms:bar"',
            dms_text=f"[dms-meta] run_id=pos window_id=1001\n{QT_SW_LOG}",
            host_text="[host-meta] run_id=other_host\n",
            require_hw=True,
            run_id="pos",
        )
        self.assertEqual(rep_host.status, "fail")
        self.assertIn("host_run_id_mismatch", rep_host.failure_reasons)

        # 4. Cross-run / wrong-window screenshot and interactive JSON MUST fail closed.
        rep_shot = harness.parse_layer_log(
            "L6",
            l6_main + '\nnamespace="dms:bar"',
            dms_text=f"[dms-meta] run_id=pos window_id=1001\n{QT_SW_LOG}",
            require_hw=True,
            run_id="pos",
            interactive_evidence={
                "run_id": "pos",
                "window_id": "1001",
                "screenshots": [{"run_id": "wrong_run", "window_id": "1001", "verified": True}],
            },
        )
        self.assertEqual(rep_shot.status, "fail")
        self.assertIn("screenshot_run_id_mismatch", rep_shot.failure_reasons)

        rep_win = harness.parse_layer_log(
            "L7",
            "[session-meta] run_id=l7_r1 mode=dms-only driver=1 qt_gl=1 zink_descriptors=unset\n"
            + SMITHAY_ZINK_LOG
            + "\n[session-exit] mode=dms-only rc=0 run_id=l7_r1 exit_cleanup_ok=1",
            dms_text=f"[dms-meta] run_id=l7_r1 window_id=9999\n{QT_ZINK_LOG}\n[input-check] keyboard=ok output=ok",
            require_hw=True,
            run_id="l7_r1",
            interactive_evidence={"run_id": "l7_r1", "frames_verified": 3},
        )
        self.assertEqual(rep_win.status, "fail")
        self.assertIn("dms_window_id_mismatch", rep_win.failure_reasons)

    def test_r15_counterexample_d_l3_ipc_listening_only_or_wrong_mode_or_no_window_must_not_pass(self):
        base_lines = [
            SMITHAY_ZINK_LOG,
            "[uml-vk] swapchain=wayland",
            "[uml-vk] wayland=mixed",
            "[uml-vk] perf2 win_frames=20 win_rpcs=60 win_bytes=20000 cum_rpcs=100 cum_bytes=50000 "
            "direct_sampled=0 direct=0 readback=20 copies=20 qp_n=20 qp_p50=1100 qp_p95=2000 qp_max=2800 "
            "disp_n=0 disp_p50=0 disp_p95=0 disp_max=0 flat=0 same=2 resizes=0",
            "IPC listening on: /run/user/1000/niri.wayland-1.10.sock",
        ]
        # 1. IPC listening ONLY (no real IPC request/response) -> unverified!
        listen_only = "\n".join([
            "[session-meta] run_id=d1 mode=niri-only driver=1 qt_gl=0 zink_descriptors=unset",
            *base_lines,
            "[session-exit] mode=niri-only rc=0 run_id=d1 exit_cleanup_ok=1",
        ])
        rep_listen = harness.parse_layer_log("L3", listen_only, require_hw=True, run_id="d1", exit_code=0)
        self.assertEqual(rep_listen.status, "unverified")
        self.assertTrue(rep_listen.ipc_listening)
        self.assertFalse(rep_listen.ipc_response_ok)

        # 2. mode=full instead of solo mode=niri-only -> unverified!
        wrong_mode = "\n".join([
            "[session-meta] run_id=d2 mode=full driver=1 qt_gl=0 zink_descriptors=unset",
            *base_lines,
            "[session-ipc] request=outputs outputs_ok=1 count=1",
            "[session-exit] mode=full rc=0 run_id=d2 exit_cleanup_ok=1",
        ])
        rep_mode = harness.parse_layer_log("L3", wrong_mode, require_hw=True, run_id="d2", exit_code=0)
        self.assertEqual(rep_mode.status, "unverified")
        self.assertEqual(rep_mode.session_mode, "full")

        # 3. Missing window_id -> unverified!
        no_win = "\n".join([
            "[session-meta] run_id=d3 mode=niri-only driver=1 qt_gl=0 zink_descriptors=unset",
            *[ln for ln in base_lines if "Window created" not in ln],
            "[session-ipc] request=outputs outputs_ok=1 count=1",
            "[session-exit] mode=niri-only rc=0 run_id=d3 exit_cleanup_ok=1",
        ])
        rep_nowin = harness.parse_layer_log("L3", no_win, require_hw=True, run_id="d3", exit_code=0)
        self.assertEqual(rep_nowin.status, "unverified")
        self.assertEqual(rep_nowin.window_id, "")

    def test_l1_unified_live_json_and_archive_replay_with_host_binary_fields(self):
        fake_sha = "a" * 64
        host_log = (
            f"[uml-vk-host] binary sha256={fake_sha} size=203416 transport=tcp "
            "hostfs=off composite=off push_desc=enabled serialize_submit=0 full_barrier=0\n"
            "[uml-vk-host] dev_trace trace_sync=1 spirv_pack_enabled=1 push_desc_enabled=1 diag_max_draws=0\n"
        )
        # 1. Legacy R14 archived L1 guest log containing embedded JSON report.
        embedded = {
            "layer": "L1",
            "status": "pass",
            "device_kind": "integrated",
            "run_id": "",
            "exit_code": 0,
            "frames_verified": 300,
            "submit_count": 4,
            "failure_reasons": [],
            "crash_cues": [],
            "timeline_stalls": [],
            "stages": {
                "process_start": "ok",
                "queue_accept": "ok",
                "gpu_complete": "ok",
                "present_submit": "unverified",
                "actual_pixels": "ok",
                "input_response": "unverified",
                "exit_cleanup": "ok",
            },
            "notes": ["Offscreen elapsed_ms=271552 (not screen FPS)."],
        }
        archived = (
            "=== l1_hw_START ===\n"
            + json.dumps(embedded, indent=2)
            + "\nl1_hw_RC=0\n=== l1_hw_END ===\n"
        )
        rep = harness.parse_layer_log("L1", archived, host_text=host_log, require_hw=True, min_frames=300, run_id="l1_hw")
        self.assertEqual(rep.status, "pass")
        self.assertEqual(rep.frames_verified, 300)
        self.assertEqual(rep.elapsed_ms, 271552)
        self.assertEqual(rep.device_kind, "integrated")
        self.assertEqual(rep.host_binary_sha256, fake_sha)
        self.assertIn("serialize_submit=0", rep.host_binary_meta)

        # 2. Tampered embedded JSON with insufficient frames or outer conflict MUST NOT pass.
        bad_emb = dict(embedded, frames_verified=10)
        rep_short = harness.parse_layer_log(
            "L1", json.dumps(bad_emb), require_hw=True, min_frames=300, exit_code=0,
        )
        self.assertNotEqual(rep_short.status, "pass")
        rep_conflict = harness.parse_layer_log(
            "L1", archived, host_text=host_log, require_hw=True, min_frames=300, run_id="l1_hw", exit_code=124,
        )
        self.assertEqual(rep_conflict.status, "fail")
        self.assertIn("outer_timeout_124", rep_conflict.failure_reasons)

        # 3. Round-trip new structured L1 output preserving raw_probe_lines & unique run_id.
        raw_l1 = (
            "[uml-vk] device=integrated\nprobe renderer=bridge\nprobe clear=ok\n"
            "probe texture=300\nprobe elapsed_ms=12345\nprobe exit=ok\n"
        )
        live = harness.parse_layer_log("L1", raw_l1, require_hw=True, min_frames=300, exit_code=0, run_id="l1_rt_1")
        self.assertEqual(live.status, "pass")
        self.assertTrue(live.raw_probe_lines)
        replayed = harness.parse_layer_log(
            "L1", json.dumps(harness.asdict(live), indent=2),
            host_text=host_log, require_hw=True, min_frames=300, run_id="l1_rt_1",
        )
        self.assertEqual(replayed.status, "pass")
        self.assertEqual(replayed.run_id, "l1_rt_1")
        self.assertEqual(replayed.device_kind, "integrated")
        self.assertEqual(replayed.frames_verified, 300)
        self.assertEqual(replayed.elapsed_ms, 12345)
        self.assertEqual(replayed.host_binary_sha256, fake_sha)

    # --- Perf windowing ---
    def test_section_selection_rejects_stale_incomplete_and_repeated_matches(self):
        raw = ("[uml-vk] device=integrated\nprobe renderer=bridge\nprobe clear=ok\n"
               "probe texture=300\nprobe exit=ok\n")
        right = "=== r1_START ===\n" + raw + "=== r1_END ===\n"
        stale = right.replace("r1_", "stale_")
        bad = right.replace("probe exit=ok", "probe failed=bad")
        for text in (stale, stale + "=== r1_START ===\n", right + bad, bad + right, right + right,
                     right.replace("r1_END", "other_END"), right + "=== r1_START ===\n"):
            with self.subTest(text=text):
                self.assertEqual(harness.parse_layer_log("L1", text, run_id="r1").status, "fail")
        for text in (raw, right, stale + right, bad.replace("r1_", "other_") + right):
            self.assertEqual(harness.parse_layer_log("L1", text, run_id="r1").status, "pass")
        self.assertEqual(harness.parse_layer_log("L1", right + right).status, "fail")
        self.assertEqual(harness.parse_layer_log("L1", right.replace("=== r1_END", "r1_RC=124\nr1_RC=0\n=== r1_END"),
                                                 run_id="r1").exit_code, 124)

    def test_long_probe_retains_final_texture_and_replays_failures(self):
        raw = "[uml-vk] device=integrated\nprobe renderer=bridge\nprobe clear=ok\n"
        raw += "".join(f"probe texture={i}\n" for i in range(1, 1001))
        live = harness.parse_layer_log("L1", raw + "probe exit=ok", run_id="long", min_frames=1000)
        self.assertLessEqual(len(live.raw_probe_lines), 44)
        self.assertIn("probe texture=1000", live.raw_probe_lines)
        saved = harness.asdict(live)
        replay = harness.parse_layer_log("L1", json.dumps(saved), min_frames=1000)
        self.assertEqual((replay.status, replay.frames_verified), ("pass", 1000))
        saved["exit_code_sources"] = {"outer": 124, "session_exit": 0}
        self.assertEqual(harness.parse_layer_log("L1", json.dumps(saved)).status, "fail")

    def test_replay_retains_l1_submit_receipts_and_scans_wrapper_failures(self):
        text = ("[uml-vk] device=integrated\nprobe renderer=bridge\nprobe clear=ok\n"
                "[uml-vk] submit=legacy timeline=0 result=0\nprobe texture=300\nprobe exit=ok")
        live = harness.parse_layer_log("L1", text, run_id="replay", exit_code=0)
        report = harness.asdict(live)
        for legacy in (False, True):
            if legacy:
                report["raw_probe_lines"] = [line for line in report["raw_probe_lines"] if "submit=" not in line]
            archived = json.dumps(report, indent=2)
            replay = harness.parse_layer_log("L1", archived)
            self.assertEqual(replay.status, "pass")
            self.assertEqual(replay.submit_count, 1)
            self.assertEqual(replay.stages, live.stages)
            for bad in ("\n[uml-vk] submit=legacy timeline=0 result=-4", "\n[uml-vk] wayland=failed",
                        "\n[uml-vk-host] fence_timeout count=1", "\n" + archived):
                self.assertEqual(harness.parse_layer_log("L1", archived + bad).status, "fail")

    def test_perf_legacy_cumulative_not_divided_and_direct_unsampled_is_none(self):
        legacy = (
            "[uml-vk] perf frames=10 direct=0 readback=10 copies=10 rpcs=9000 bytes=3000000 "
            "p50=1500 p95=3200 max=6400 flat=0 same=1 resizes=3"
        )
        pm = harness.parse_perf_line(legacy, overlay_active=False)
        self.assertIsNotNone(pm)
        self.assertEqual(pm.metric_window, "legacy_cumulative_unwindowed")
        self.assertIsNone(pm.rpcs_per_frame)
        self.assertIsNone(pm.bytes_per_frame)
        self.assertEqual(pm.cumulative_rpcs, 9000)
        self.assertFalse(pm.direct_composite_sampled)
        self.assertIsNone(pm.direct_frames)
        self.assertEqual(pm.submit_to_display_samples, 0)
        self.assertIsNone(pm.submit_to_display_p50_us)

    def test_perf2_uses_same_window_delta_and_separates_latencies(self):
        line = (
            "[uml-vk] perf2 win_frames=10 win_rpcs=50 win_bytes=40960 cum_rpcs=9000 cum_bytes=3000000 "
            "direct_sampled=0 direct=0 readback=10 copies=10 qp_n=10 qp_p50=1200 qp_p95=2000 qp_max=2500 "
            "disp_n=0 disp_p50=0 disp_p95=0 disp_max=0 flat=0 same=0 resizes=2"
        )
        pm = harness.parse_perf_line(line)
        self.assertIsNotNone(pm)
        self.assertEqual(pm.metric_window, "swapchain_delta")
        self.assertEqual(pm.rpcs_per_frame, 5.0)
        self.assertEqual(pm.bytes_per_frame, 4096.0)
        self.assertEqual(pm.cumulative_rpcs, 9000)
        self.assertFalse(pm.direct_composite_sampled)
        self.assertIsNone(pm.direct_frames)
        self.assertEqual(pm.queue_present_samples, 10)
        self.assertEqual(pm.queue_present_p50_us, 1200)
        self.assertEqual(pm.submit_to_display_samples, 0)
        self.assertIsNone(pm.submit_to_display_p50_us)

        md = harness.render_markdown([harness.LayerReport(
            layer="L2", title="t", status="unverified", niri_backend="unverified",
            niri_present_mode="wayland_shm", dms_backend="unverified", device_kind="integrated", perf=pm,
        )])
        self.assertIn("untested", md)
        self.assertIn("swapchain_delta", md)

    # --- Timeout separation ---
    def test_timeouts_allow_active_progress_past_stall_limit_and_stop_on_hang(self):
        active_cmd = [
            sys.executable, "-c",
            "import time\n"
            "for i in range(1, 5):\n"
            "  print(f'probe texture={i}', flush=True)\n"
            "  time.sleep(0.18)\n"
            "print('probe exit=ok', flush=True)\n",
        ]
        rc, out, kind = harness.run_command_with_timeouts(
            active_cmd, active_progress_timeout_s=0.4, stall_timeout_s=0.35, total_timeout_s=3.0,
        )
        self.assertEqual(rc, 0)
        self.assertEqual(kind, "none")
        self.assertIn("probe texture=4", out)

        hang_cmd = [sys.executable, "-c", "import time; time.sleep(5)"]
        rc_h, _, kind_h = harness.run_command_with_timeouts(
            hang_cmd, active_progress_timeout_s=1.0, stall_timeout_s=0.25, total_timeout_s=3.0,
        )
        self.assertNotEqual(rc_h, 0)
        self.assertEqual(kind_h, "stall")

        total_cmd = [
            sys.executable, "-c",
            "import time\n"
            "for i in range(1, 20):\n"
            "  print(f'probe texture={i}', flush=True)\n"
            "  time.sleep(0.1)\n",
        ]
        rc_t, _, kind_t = harness.run_command_with_timeouts(
            total_cmd, active_progress_timeout_s=1.0, stall_timeout_s=1.0, total_timeout_s=0.4,
        )
        self.assertNotEqual(rc_t, 0)
        self.assertEqual(kind_t, "total")

    def test_plan_matches_real_paths_and_modes(self):
        plan = {item["layer"]: item for item in harness.build_device_plan(300)}
        self.assertEqual(len(plan), 7)
        self.assertIn("./build/gfx-scene/gfx-wayland-scene --single --frames 300", plan["L2"]["command"])
        self.assertIn("--run-id ", plan["L2"]["command"])
        self.assertNotEqual(plan["L2"]["command"], harness.build_device_plan(300)[1]["command"])
        self.assertIn("--mode niri-only", plan["L3"]["command"])
        self.assertNotIn("--check", plan["L3"]["command"])
        self.assertIn("--mode foot-only", plan["L4"]["command"])
        self.assertIn("--mode dms-only", plan["L6"]["command"])
        self.assertIn("--mode dms-only --qt-gl", plan["L7"]["command"])

    def test_r13_sanitized_log_replays_match_fail_closed_rules(self):
        """Sanitized R13 replay fixtures (d1d-l1-full, d1d-l3-niri-raw, d1d-l46-hw,
        d1d-l7-hw-clean, d1d-sw-niri-clean, stale mixed sections) must match strict gates."""
        # 1. R13 d1d-l1-full: bridge probe with 300+ textures -> pass
        l1 = harness.parse_layer_log(
            "L1",
            "[uml-vk] device=integrated\n"
            "probe renderer=bridge\nprobe clear=ok\nprobe texture=300\n"
            "probe elapsed_ms=145000\nprobe exit=ok\nL1_RC=0\n",
            min_frames=300,
        )
        self.assertEqual(l1.status, "pass")
        self.assertEqual(l1.device_kind, "integrated")
        self.assertEqual(l1.niri_backend, "unverified")
        self.assertEqual(l1.elapsed_ms, 145000)

        # 2. R13 d1d-l3-niri-raw: GPU timeline wait hang with IPC listening only -> fail
        l3_hang = harness.parse_layer_log(
            "L3",
            "2026-12-24 INFO niri: starting version 25.05\n"
            "2026-12-24 INFO smithay::backend::winit: Winit backend: EGL\n"
            "2026-12-24 INFO smithay::backend::winit: GL Renderer: zink Vulkan 1.1\n"
            "2026-12-24 INFO smithay::backend::winit: Window created window=1\n"
            "2026-12-24 INFO niri::ipc::server: IPC listening on: /tmp/niri.sock\n"
            "[uml-vk] device=integrated\n"
            "[uml-vk] presenter=reading\n"
            "[uml-vk] timeline target=17 current=16 count=1\n"
            "Vulkan wait and unresponsive Niri IPC\n"
            "[session-exit] rc=124 reason=duration_backstop_timeout\n",
            exit_code=124,
        )
        self.assertEqual(l3_hang.status, "fail")
        self.assertTrue(l3_hang.ipc_listening)
        self.assertFalse(l3_hang.ipc_response_ok)
        self.assertIn("vulkan_wait_ipc_hang", l3_hang.failure_reasons)

        # 3. R13 d1d-l46-hw: Niri + foot/dms where host stalls -> fail, never pass
        l6_hang = harness.parse_layer_log(
            "L6",
            "[session-meta] run_id=r13_l6 mode=dms-only driver=1 qt_gl=0 zink_descriptors=auto\n"
            "2026-12-24 INFO smithay::backend::winit: GL Renderer: zink Vulkan 1.1\n"
            "2026-12-24 INFO smithay::backend::winit: Window created window=1\n"
            "[uml-vk] device=integrated\n"
            "[session-exit] rc=124 reason=duration_backstop_timeout\n",
            host_text="[uml-vk-host] timeline_timeout target=17 current=16 count=1 waited_ms=1100\n",
            dms_text="[dms-meta] run_id=r13_l6\nnamespace=dms:bar\n",
            exit_code=124,
        )
        self.assertEqual(l6_hang.status, "fail")
        self.assertIn("host_timeline_timeout_16_of_17", l6_hang.failure_reasons)

        # 4. R13 d1d-l7-hw-clean: DMS Qt crash must fail L7 even with outer rc=0
        l7_crash = harness.parse_layer_log(
            "L7",
            "[session-meta] run_id=r13_l7 mode=dms-only driver=1 qt_gl=1 zink_descriptors=auto\n"
            "[session-exit] rc=0 reason=duration_completed\n",
            dms_text="[dms-meta] run_id=r13_l7\n[dms-diag] exit_rc=-11 signal=SIGSEGV crashed=1\n",
            exit_code=0,
        )
        self.assertEqual(l7_crash.status, "fail")
        self.assertIn("dms_crash", l7_crash.failure_reasons)

        # 5. R13 d1d-sw-niri-clean: software Niri cannot pass GPU L3 even if IPC & frames work
        l3_sw = harness.parse_layer_log(
            "L3",
            "[session-meta] run_id=r13_sw mode=niri-only driver=0 qt_gl=0 zink_descriptors=auto\n"
            "2026-12-24 INFO smithay::backend::winit: Winit backend: Wayland\n"
            '2026-12-24 INFO smithay::backend::renderer::gles: GL Version: "OpenGL ES 3.2 Mesa 25.0.7"\n'
            '2026-12-24 INFO smithay::backend::renderer::gles: GL Renderer: "llvmpipe (LLVM 19)"\n'
            "2026-12-24 INFO smithay::backend::winit: Window created window=1\n"
            "[session-ipc] run_id=r13_sw request=outputs outputs_ok=1 count=1\n"
            "[session-exit] rc=0 reason=duration_completed group_gone=1\n",
            exit_code=0,
        )
        self.assertNotEqual(l3_sw.status, "pass")
        self.assertEqual(l3_sw.niri_backend, "cpu_sw")

        # 6. Stale log with mixed sections must be rejected
        mixed = harness.parse_layer_log(
            "L3",
            "=== RUN1_START ===\n=== RUN2_START ===\n[session-exit] rc=0\n",
            exit_code=0,
        )
        self.assertEqual(mixed.status, "fail")
        self.assertIn("stale_log_mixed_sections", mixed.failure_reasons)

    def test_cli_parse_log_writes_json_and_md(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            log_file = root / "l1.log"
            out_json = root / "out.json"
            out_md = root / "out.md"
            log_file.write_text(
                "[uml-vk] device=discrete\nprobe renderer=bridge\nprobe clear=ok\n"
                "probe texture=320\nprobe exit=ok\nL1_RC=0\n",
                encoding="utf-8",
            )
            rc = harness.main([
                "--parse-log", str(log_file), "--layer", "L1", "--frames", "300",
                "--json-out", str(out_json), "--md-out", str(out_md),
            ])
            self.assertEqual(rc, 0)
            payload = json.loads(out_json.read_text(encoding="utf-8"))
            self.assertEqual(payload["status"], "pass")
            self.assertIn("L1", out_md.read_text(encoding="utf-8"))

    def test_visual_oracle_counts_gray_and_shadow_union_once_across_rows(self):
        # Row widths in the union are 4, 6, 5, 2. The last two rows have gaps.
        gray = [(2, 1, 6, 3), (0, 0, 4, 2), (0, 0, 4, 2)]
        shadows = [(1, 1, 4, 2), (0, 2, 1, 4), (5, 3, 6, 4)]
        for pixels in ([(30, 31, 30)] * 24, bytes((30, 31, 30)) * 24):
            result = harness.evaluate_visual_oracle(6, 4, pixels, gray_regions=gray, shadow_regions=shadows)
            self.assertEqual(result.chroma_pixels, 17)
            self.assertEqual(result.first_anomaly_xy, (0, 0))
            self.assertIn("unexpected_chroma", result.failures)
            self.assertIn("flat_shadow_missing_gradient", result.failures)

    def test_visual_oracle_overlapping_shadow_histogram_preserves_failure(self):
        # Duplicating the rare level must not reduce a flat shadow below the 90% cutoff.
        pixels = [(32, 32, 32)] * 9 + [(33, 33, 33), (38, 38, 255)]
        result = harness.evaluate_visual_oracle(
            11, 1, pixels, gray_regions=[(0, 0, 11, 1)],
            shadow_regions=[(8, 0, 11, 1), (0, 0, 10, 1), (9, 0, 11, 1), (9, 0, 11, 1)])
        self.assertEqual(result.distinct_shadow_levels, 2)
        self.assertEqual(result.flat_shadow_ratio, 0.9)
        self.assertEqual(result.chroma_pixels, 1)
        self.assertEqual(result.r15_color_hits, {"2626ff": 1})
        self.assertIn("flat_shadow_missing_gradient", result.failures)
        self.assertIn("unexpected_chroma", result.failures)

    def test_visual_oracle_rejects_bad_regions_even_when_covered(self):
        for bad in ((-1, 0, 2, 1), (0, 0, 3, 1), (0, 0, 2, 2), (1, 0, 1, 1),
                    (2, 0, 1, 1), (0, 1, 1, 0), (0, 0, 1), (0, 0, 1.5, 1), (False, 0, 1, 1)):
            for key in ("gray_regions", "shadow_regions"):
                with self.subTest(region=bad, key=key):
                    result = harness.evaluate_visual_oracle(
                        2, 1, [(32, 32, 32), (33, 33, 33)], **{key: [(0, 0, 2, 1), bad]})
                    self.assertFalse(result.passed)
                    self.assertIn("invalid_gray_region", result.failures)

    def test_visual_oracle_detects_r15_anomalies_and_accepts_smooth_shadow(self):
        # Smooth gray shadow gradient (passes fixed pre-run thresholds)
        w, h = 32, 8
        good_rgb = [(28 + (x % 10), 28 + (x % 10), 28 + (x % 10)) for _ in range(h) for x in range(w)]
        ok_res = harness.evaluate_visual_oracle(
            w, h, good_rgb, shadow_regions=[(0, 0, w, h)],
            reference_shadow_levels=8, prev_hash="aaa", current_hash="bbb",
            require_pixel_change=True, expected_window_id="w1", observed_window_id="w1",
            run_id="r16-ok-1", seen_run_ids=set(), log_truncated=False, cleanup_ok=True,
        )
        self.assertTrue(ok_res.passed, ok_res.failures)
        self.assertEqual(ok_res.chroma_pixels, 0)
        self.assertGreaterEqual(ok_res.distinct_shadow_levels, 4)

        # R15 L3 flat gray shadow + signature chroma colors (#2626ff, #132613, #a626a6, #dc5cdc, #dcefdc, #bf40bf)
        l3_rgb = [(0x26, 0x26, 0x26)] * (w * h)
        for i, rgb in enumerate([
            (0x26, 0x26, 0xFF), (0x13, 0x26, 0x13), (0xA6, 0x26, 0xA6),
            (0xDC, 0x5C, 0xDC), (0xDC, 0xEF, 0xDC), (0xBF, 0x40, 0xBF),
        ]):
            l3_rgb[i] = rgb
        l3_res = harness.evaluate_visual_oracle(w, h, l3_rgb, shadow_regions=[(0, 0, w, h)])
        self.assertFalse(l3_res.passed)
        self.assertIn("r15_chroma_block", l3_res.failures)
        self.assertIn("unexpected_chroma", l3_res.failures)
        self.assertIn("flat_shadow_missing_gradient", l3_res.failures)
        self.assertEqual(l3_res.r15_color_hits["2626ff"], 1)
        self.assertEqual(l3_res.r15_color_hits["dc5cdc"], 1)

        # R15 L4 16-px periodic border corruption (#36267e / #f5e53e)
        l4_rgb = [(0xB4, 0xA4, 0xFC)] * (64 * 4)
        for y in range(2, 4):
            for x in range(64):
                l4_rgb[y * 64 + x] = (0x36, 0x26, 0x7E) if (x % 16 == 0) else (0xF5, 0xE5, 0x3E)
        l4_res = harness.evaluate_visual_oracle(64, 4, l4_rgb)
        self.assertFalse(l4_res.passed)
        self.assertIn("r15_chroma_block", l4_res.failures)
        self.assertIn("periodic_16px_stripe", l4_res.failures)
        self.assertEqual(l4_res.periodic_16px_hits, 8)

        # Black window + stale + wrong window + duplicate run ID + truncated + cleanup failure
        blk_res = harness.evaluate_visual_oracle(
            8, 8, [(0, 0, 0)] * 64,
            prev_hash="same", current_hash="same", require_pixel_change=True,
            expected_window_id="w1", observed_window_id="w2",
            run_id="dup", seen_run_ids={"dup"}, log_truncated=True, cleanup_ok=False,
        )
        for expected in (
            "black_window", "stale_content", "wrong_window",
            "duplicate_run_id", "truncated_log", "cleanup_failure",
        ):
            self.assertIn(expected, blk_res.failures)

    def test_r15_l1_exit_codes_l2_timings_and_b15sw1_exit_230_honesty(self):
        # L1 preserves outer/client/compositor/host raw exit codes and 6 explicit signals
        l1_fail = harness.parse_layer_log(
            "L1",
            "[uml-vk] device=integrated\nprobe renderer=bridge\nprobe clear=ok\n"
            "probe texture=300\nprobe exit=ok\n"
            "[session-exit] rc=0 client_rc=7 proc_rc=143 group_gone=1 exit_cleanup_ok=1 reason=duration_completed\n"
            "L1_RC=0\n",
            host_text="[uml-vk-host] exit_rc=2\n",
            min_frames=300,
            exit_code=5,
        )
        self.assertEqual(l1_fail.status, "fail")
        self.assertEqual(l1_fail.outer_exit_code, 5)
        self.assertEqual(l1_fail.client_exit_code, 7)
        self.assertEqual(l1_fail.compositor_exit_code, 143)
        self.assertEqual(l1_fail.host_exit_code, 2)
        self.assertEqual(l1_fail.signals["exit_reaped"], "fail")

        # L2 keeps submit / release / callback / outer / android timings distinct
        l2 = harness.parse_layer_log(
            "L2",
            "[uml-vk] device=integrated\n"
            "[gfx-scene] latency qp_n=300 qp_p50_us=1100 qp_p95_us=2200 qp_max_us=4000 "
            "submit_p95_us=2100 rel_p95_us=3300 disp_cb_n=300 disp_cb_p50_us=4100 "
            "disp_cb_p95_us=5500 disp_cb_max_us=8000 outer_p95_us=7700 android_p95_us=9900\n",
            min_frames=300,
        )
        self.assertEqual(l2.perf.submit_latency_p95_us, 2100)
        self.assertEqual(l2.perf.release_latency_p95_us, 3300)
        self.assertEqual(l2.perf.callback_latency_p95_us, 5500)
        self.assertEqual(l2.perf.outer_output_latency_p95_us, 7700)
        self.assertEqual(l2.perf.android_screen_latency_p95_us, 9900)
        missing = harness.parse_layer_log("L2", "[gfx-scene] latency qp_n=1 qp_p95_us=5500")
        self.assertIsNone(missing.perf.submit_latency_p95_us)
        self.assertIsNone(missing.perf.release_latency_p95_us)
        self.assertIsNone(harness.parse_layer_log(
            "L1", "[uml-vk-host] isolated_exit remaining=0 quarantine=1").host_exit_code)

        # b15sw1 counterexample: foot exit 230 must ALWAYS fail honestly (never masked as success)
        sw230 = harness.parse_layer_log(
            "L4",
            "[session-meta] run_id=b15sw1 mode=foot-only driver=0 qt_gl=0 zink_descriptors=auto\n"
            "[session-client] mode=foot-only foot_rc=230 requested_stop=1\n"
            "[session-exit] rc=0 group_gone=1 exit_cleanup_ok=1 reason=duration_completed\n",
            require_hw=False,
        )
        self.assertEqual(sw230.status, "fail")
        self.assertIn("foot_exit_230", sw230.failure_reasons)
        self.assertEqual(sw230.signals["exit_reaped"], "fail")


if __name__ == "__main__":
    unittest.main()
