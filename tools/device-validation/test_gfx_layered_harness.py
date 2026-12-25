#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Unit & regression tests for gfx_layered_harness.py (L1-L7, counterexamples, timeouts, perf)."""
import json
from pathlib import Path
import sys
import tempfile
import unittest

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
    # --- Mandatory R14 B0 counterexamples ---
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
        self.assertEqual(harness.parse_layer_log("L1", cpu, require_hw=True, min_frames=300).status, "fail")
        self.assertEqual(harness.parse_layer_log("L1", cpu, require_hw=False, min_frames=300).status, "pass")

    def test_l2_l3_l4_l5_l6_l7_positive_controls(self):
        l2 = "\n".join([
            "[uml-vk] device=integrated",
            "[uml-vk] swapchain=wayland",
            "[gfx-scene] mode=single start width=256 height=192 target_frames=300",
            "[gfx-scene] mode=single frame=1 distinct=1",
            "[gfx-scene] mode=single frame=300 distinct=300",
            "[gfx-scene] mode=single frames=300 distinct=300 width=256 height=192 pattern=moving_bars elapsed_ms=5000 exit=ok",
            "GFX_SINGLE_OK 300",
        ])
        self.assertEqual(harness.parse_layer_log("L2", l2, require_hw=True, min_frames=300, exit_code=0).status, "pass")

        common_hw = "\n".join([
            "[session-meta] run_id=pos mode=full driver=1 qt_gl=0 zink_descriptors=unset",
            SMITHAY_ZINK_LOG,
            "[uml-vk] swapchain=wayland",
            "[uml-vk] wayland=mixed",
            "[uml-vk] perf2 win_frames=20 win_rpcs=60 win_bytes=20000 cum_rpcs=100 cum_bytes=50000 "
            "direct_sampled=0 direct=0 readback=20 copies=20 qp_n=20 qp_p50=1100 qp_p95=2000 qp_max=2800 "
            "disp_n=0 disp_p50=0 disp_p95=0 disp_max=0 flat=0 same=2 resizes=1",
            "IPC listening on: /run/user/1000/niri.wayland-1.10.sock",
            "[session-exit] mode=full rc=0 exit_cleanup_ok=1",
        ])
        self.assertEqual(harness.parse_layer_log("L3", common_hw, require_hw=True, run_id="pos").status, "pass")
        l4_log = common_hw + '\napp_id="orchestella-nested"\n[input-check] keyboard=ok output=ok'
        self.assertEqual(harness.parse_layer_log("L4", l4_log, require_hw=True, run_id="pos").status, "pass")
        l5_log = l4_log + "\n[l5-check] dual_terminals=1 tiling=1 resize=1 fullscreen=1 overview=1 ime=1 rotate=1 return_term_count=3"
        self.assertEqual(
            harness.parse_layer_log("L5", l5_log, require_hw=True, run_id="pos", prereq_passed=True).status,
            "pass",
        )
        l6_log = common_hw + '\nnamespace="dms:bar"\n[session-client] mode=dms-only dms_alive=1\n[input-check] keyboard=ok output=ok'
        self.assertEqual(harness.parse_layer_log("L6", l6_log, dms_text=QT_SW_LOG, require_hw=True, run_id="pos").status, "pass")
        l7_hw = harness.parse_layer_log(
            "L7",
            "[uml-vk] device=integrated\n[session-exit] mode=dms-only rc=0 exit_cleanup_ok=1",
            dms_text=QT_ZINK_LOG + "\n[input-check] keyboard=ok output=ok",
            require_hw=True,
            interactive_evidence={"frames_verified": 4},
        )
        self.assertEqual(l7_hw.status, "pass")
        self.assertEqual(l7_hw.dms_backend, "gpu_hw")
        # Software L7 fails when hardware required, passes when software explicitly allowed.
        self.assertEqual(
            harness.parse_layer_log(
                "L7", "[session-exit] mode=dms-only rc=0 exit_cleanup_ok=1",
                dms_text=QT_SW_LOG + "\n[input-check] keyboard=ok output=ok",
                require_hw=True, interactive_evidence={"frames_verified": 2},
            ).status,
            "fail",
        )
        self.assertEqual(
            harness.parse_layer_log(
                "L7", "[session-exit] mode=dms-only rc=0 exit_cleanup_ok=1",
                dms_text=QT_SW_LOG + "\n[input-check] keyboard=ok output=ok",
                require_hw=False, interactive_evidence={"frames_verified": 2},
            ).status,
            "pass",
        )

    # --- Perf windowing ---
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
        self.assertIn("--mode niri-only", plan["L3"]["command"])
        self.assertNotIn("--check", plan["L3"]["command"])
        self.assertIn("--mode foot-only", plan["L4"]["command"])
        self.assertIn("--mode dms-only", plan["L6"]["command"])
        self.assertIn("--mode dms-only --qt-gl", plan["L7"]["command"])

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


if __name__ == "__main__":
    unittest.main()
