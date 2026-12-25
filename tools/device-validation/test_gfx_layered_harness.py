#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Unit tests for gfx_layered_harness.py (L1-L7 classification and perf parsing)."""
import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import gfx_layered_harness as harness


class GfxLayeredHarnessTest(unittest.TestCase):
    def test_l1_physical_gpu_300_frames_passes(self):
        log = "\n".join([
            "[uml-vk] device=integrated",
            "probe renderer=bridge",
            "probe clear=ok",
            "probe texture=1",
            "probe texture=300",
            "probe exit=ok",
        ])
        report = harness.parse_layer_log("L1", log, require_hw=True, min_frames=300)
        self.assertEqual(report.status, "pass")
        self.assertEqual(report.device_kind, "integrated")
        self.assertEqual(report.frames_verified, 300)

    def test_l1_rejects_cpu_device_when_hardware_required(self):
        log = "\n".join([
            "[uml-vk] device=cpu",
            "probe renderer=other",
            "probe clear=ok",
            "probe texture=300",
            "probe exit=ok",
        ])
        report = harness.parse_layer_log("L1", log, require_hw=True, min_frames=300)
        self.assertEqual(report.status, "fail")

    def test_l3_records_last_ok_first_fail_and_separates_niri_from_dms(self):
        niri_log = "\n".join([
            "[uml-vk] device=integrated",
            "[uml-vk] swapchain=wayland",
            'smithay::backend::winit Winit backend: Wayland',
            'smithay::backend::renderer::gles GL Version: "OpenGL ES 3.2"',
            'smithay::backend::renderer::gles GL Renderer: "zink (Orchestella Virtual Vulkan GPU (Host NDK))"',
            "[uml-vk] last_ok seq=12 kind=legacy sig=12 cmds=2",
            "[uml-vk] first_fail op=queue_present stage=wayland seq=13 vr=-4",
            "[uml-vk-host] last_ok seq=12 sig=12 cmds=2 reason=wait_sem vr=-4 spirv_pack=3",
            "[uml-vk-host] first_fail op=queue_submit stage=submit seq=13 detail=13 vr=-4",
            "[uml-vk-host] cmd_replay_fail cmd_op=42 off=64 len=128 vr=-1",
            "[uml-vk] timeline target=13 current=12 count=1",
        ])
        dms_log = "OpenGL VENDOR: Mesa RENDERER: llvmpipe (LLVM 19) VERSION: 4.5"
        report = harness.parse_layer_log("L3", niri_log, dms_text=dms_log, require_hw=True)
        self.assertEqual(report.status, "fail")
        self.assertEqual(report.niri_backend, "gpu_hw")
        self.assertEqual(report.niri_present_mode, "wayland_shm")
        self.assertEqual(report.dms_backend, "cpu_sw")
        self.assertIn("seq=12", report.last_ok)
        self.assertIn("vr=-4", report.first_fail)
        self.assertIn("spirv_pack=3", report.host_last_ok)
        self.assertIn("detail=13", report.host_first_fail)
        self.assertIn("cmd_op=42", report.host_cmd_fail)

    def test_perf_metrics_and_host_metrics_parsing(self):
        log = "\n".join([
            "[uml-vk] device=integrated",
            "[uml-vk] presenter=readback",
            'smithay::backend::winit Winit backend: Wayland',
            'smithay::backend::renderer::gles GL Version: "OpenGL ES 3.2"',
            'smithay::backend::renderer::gles GL Renderer: "zink (Orchestella Virtual Vulkan GPU (Host NDK))"',
            "[uml-vk] presenter=mixed",
            "[uml-vk] perf frames=300 direct=0 readback=300 copies=300 rpcs=900 bytes=3000000 p50=1500 p95=3200 max=6400 flat=2 same=15 resizes=3",
        ])
        host = {
            "cpu_time_ms": 4200,
            "android_pss_kb": 185000,
            "guest_ram_kb": 512000,
            "buffer_bytes": 16777216,
            "leftover_xfer_files": 0,
            "exit_cleanup_ok": True,
        }
        report = harness.parse_layer_log("L3", log, host_metrics=host, require_hw=True)
        self.assertEqual(report.status, "pass")
        self.assertEqual(report.niri_present_mode, "copy_readback")
        self.assertEqual(report.perf.frames, 300)
        self.assertEqual(report.perf.copies_per_frame, 1.0)
        self.assertEqual(report.perf.rpcs_per_frame, 3.0)
        self.assertEqual(report.perf.idle_redraw_ratio, 0.05)
        self.assertEqual(report.perf.resize_rebuilds, 3)
        self.assertEqual(report.perf.android_pss_kb, 185000)
        self.assertTrue(report.perf.exit_cleanup_ok)
        md = harness.render_markdown([report])
        self.assertIn("copy_readback", md)
        self.assertIn("185000", md)

    def test_l7_distinguishes_dms_software_from_hardware(self):
        sw_log = "OpenGL VENDOR: Mesa RENDERER: llvmpipe VERSION: 4.5"
        self.assertEqual(harness.parse_layer_log("L7", "", dms_text=sw_log, require_hw=True).status, "fail")
        sw_report = harness.parse_layer_log("L7", "", dms_text=sw_log, require_hw=False)
        self.assertEqual(sw_report.status, "pass")
        self.assertEqual(sw_report.dms_backend, "cpu_sw")

    def test_cli_plan_and_parse_log_write_outputs(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            log_file = root / "l1.log"
            out_json = root / "out.json"
            out_md = root / "out.md"
            log_file.write_text(
                "[uml-vk] device=discrete\nprobe renderer=bridge\nprobe clear=ok\n"
                "probe texture=320\nprobe exit=ok\n",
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
        self.assertEqual(len(harness.build_device_plan(300)), 7)


if __name__ == "__main__":
    unittest.main()
