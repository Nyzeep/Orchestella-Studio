#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Unit and determinism tests for codegen_vk_remoting.py."""

from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import re
import tempfile
import unittest
import xml.etree.ElementTree as ET

import codegen_vk_remoting as gen


THIS_DIR = Path(__file__).resolve().parent
LOCK_PATH = THIS_DIR / "uml-vk-host.lock.json"
GEN_DIR = THIS_DIR / "generated"


def find_real_vk_xml() -> Path | None:
    env_path = os.environ.get("ORCHESTELLA_VK_XML")
    if env_path:
        p = Path(env_path)
        if p.is_file():
            return p
    # Workspace layout: <workspace>/Orchestella_dev/tools/uml-vk-host/
    workspace_root = THIS_DIR.parents[2]
    candidate = workspace_root / "参考项目" / "engineering" / "Vulkan-Headers" / "registry" / "vk.xml"
    if candidate.is_file():
        return candidate
    return None


MINIMAL_VK_XML = """<?xml version="1.0" encoding="UTF-8"?>
<registry>
  <types>
    <type category="struct" name="VkPhysicalDeviceVulkan12Features" structextends="VkPhysicalDeviceFeatures2,VkDeviceCreateInfo">
      <member values="VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES"><type>VkStructureType</type> <name>sType</name></member>
      <member optional="true"><type>void</type>* <name>pNext</name></member>
      <member><type>VkBool32</type> <name>timelineSemaphore</name></member>
    </type>
    <type category="struct" name="VkPhysicalDeviceDriverProperties" structextends="VkPhysicalDeviceProperties2">
      <member values="VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES"><type>VkStructureType</type> <name>sType</name></member>
      <member optional="true"><type>void</type>* <name>pNext</name></member>
      <member><type>VkDriverId</type> <name>driverID</name></member>
    </type>
    <type category="struct" name="VkPhysicalDeviceMemoryBudgetPropertiesEXT" structextends="VkPhysicalDeviceMemoryProperties2">
      <member values="VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_BUDGET_PROPERTIES_EXT"><type>VkStructureType</type> <name>sType</name></member>
      <member optional="true"><type>void</type>* <name>pNext</name></member>
      <member><type>VkDeviceSize</type> <name>heapBudget</name>[<enum>VK_MAX_MEMORY_HEAPS</enum>]</member>
    </type>
    <type category="struct" name="VkPipelineRasterizationProvokingVertexStateCreateInfoEXT" structextends="VkPipelineRasterizationStateCreateInfo">
      <member values="VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_PROVOKING_VERTEX_STATE_CREATE_INFO_EXT"><type>VkStructureType</type> <name>sType</name></member>
      <member optional="true">const <type>void</type>* <name>pNext</name></member>
      <member><type>VkProvokingVertexModeEXT</type> <name>provokingVertexMode</name></member>
    </type>
    <type category="struct" name="VkNonPodSampleStruct" structextends="VkPhysicalDeviceProperties2">
      <member values="VK_STRUCTURE_TYPE_NON_POD_SAMPLE_STRUCT"><type>VkStructureType</type> <name>sType</name></member>
      <member optional="true"><type>void</type>* <name>pNext</name></member>
      <member>const <type>char</type>* <name>unsafePointer</name></member>
    </type>
  </types>
  <extensions>
    <extension name="VK_KHR_get_physical_device_properties2" type="instance" supported="vulkan"/>
    <extension name="VK_KHR_timeline_semaphore" type="device" supported="vulkan"/>
    <extension name="VK_KHR_buffer_device_address" type="device" supported="vulkan"/>
    <extension name="VK_EXT_provoking_vertex" type="device" supported="vulkan"/>
    <extension name="VK_KHR_dynamic_rendering" type="device" supported="vulkan"/>
    <extension name="VK_EXT_robustness2" type="device" supported="vulkan"/>
    <extension name="VK_EXT_transform_feedback" type="device" supported="vulkan"/>
    <extension name="VK_KHR_synchronization2" type="device" supported="vulkan"/>
    <extension name="VK_EXT_extended_dynamic_state" type="device" supported="vulkan"/>
    <extension name="VK_ANDROID_external_memory_android_hardware_buffer" type="device" supported="vulkan"/>
    <extension name="VK_KHR_external_memory_fd" type="device" supported="vulkan"/>
    <extension name="VK_EXT_external_memory_host" type="device" supported="vulkan"/>
    <extension name="VK_EXT_external_memory_dma_buf" type="device" supported="vulkan"/>
    <extension name="VK_QCOM_render_pass_transform" type="device" supported="vulkan"/>
  </extensions>
</registry>
"""


class CodegenVkRemotingTests(unittest.TestCase):
    def test_depth_clip_cannot_be_generated_for_the_wrong_chain(self) -> None:
        node = "VkPipelineViewportDepthClipControlCreateInfoEXT"
        for parent, pod in (("VkPipelineRasterizationStateCreateInfo", True),
                            ("VkPipelineViewportStateCreateInfo", False)):
            entry = gen.VkStructEntry(node, "STYPE", (parent,), pod)
            registry = gen.ParsedVkRegistry({node: entry}, (), ("VK_EXT_depth_clip_control",))
            with self.assertRaisesRegex(ValueError, "pipeline depth clip"):
                gen.render_pnext_header(registry, {})

    def test_exposed_device_extensions_have_guest_command_dispatch(self) -> None:
        xml = find_real_vk_xml()
        if xml is None:
            self.skipTest("Upstream Vulkan-Headers vk.xml not available in this checkout")
        icd = (THIS_DIR.parent / "uml-vk-guest-icd/src/uml_vk_guest_icd.c").read_text(encoding="utf-8")
        dispatch = set(re.findall(r"\bFN\((vkCmd\w+),", icd))
        missing = {
            (ext.get("name"), cmd.get("name"))
            for ext in ET.parse(xml).findall("./extensions/extension")
            if ext.get("name") in gen.CURATED_DEVICE_EXTENSIONS
            for cmd in ext.findall("require/command")
            if cmd.get("name", "").startswith("vkCmd") and cmd.get("name") not in dispatch
        }
        self.assertFalse(missing, f"Device extension exposes unavailable recording commands: {sorted(missing)}")

    def test_sha256_verification_fails_closed_on_mismatch(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            td_path = Path(td)
            fake_xml = td_path / "vk.xml"
            fake_xml.write_text(MINIMAL_VK_XML, encoding="utf-8")
            out_dir = td_path / "out"

            rc = gen.main([
                "--vk-xml", str(fake_xml),
                "--lock", str(LOCK_PATH),
                "--out-dir", str(out_dir),
                "--verify-sha256",
            ])
            self.assertNotEqual(rc, 0, "SHA-256 mismatch must fail closed")

    def test_deterministic_byte_identical_across_runs(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            td_path = Path(td)
            fake_xml = td_path / "vk.xml"
            fake_xml.write_text(MINIMAL_VK_XML, encoding="utf-8")
            out1 = td_path / "out1"
            out2 = td_path / "out2"

            rc1 = gen.main(["--vk-xml", str(fake_xml), "--lock", str(LOCK_PATH), "--out-dir", str(out1)])
            rc2 = gen.main(["--vk-xml", str(fake_xml), "--lock", str(LOCK_PATH), "--out-dir", str(out2)])
            self.assertEqual(rc1, 0)
            self.assertEqual(rc2, 0)

            expected_files = (
                "vk_remoting_pnext_gen.h",
                "vk_remoting_ext_allowlist_gen.h",
                "vk_remoting_proto_limits_gen.h",
            )
            for name in expected_files:
                b1 = (out1 / name).read_bytes()
                b2 = (out2 / name).read_bytes()
                self.assertEqual(b1, b2, f"{name} must be byte-identical across repeated runs")
                self.assertIn(b"SPDX-License-Identifier: GPL-3.0-or-later", b1)

    def test_forbidden_extensions_excluded_and_required_extensions_present(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            td_path = Path(td)
            fake_xml = td_path / "vk.xml"
            fake_xml.write_text(MINIMAL_VK_XML, encoding="utf-8")
            out_dir = td_path / "out"

            rc = gen.main(["--vk-xml", str(fake_xml), "--lock", str(LOCK_PATH), "--out-dir", str(out_dir)])
            self.assertEqual(rc, 0)

            ext_hdr = (out_dir / "vk_remoting_ext_allowlist_gen.h").read_text(encoding="utf-8")
            forbidden = [
                "VK_ANDROID_external_memory_android_hardware_buffer",
                "VK_KHR_external_memory_fd",
                "VK_EXT_external_memory_host",
                "VK_EXT_external_memory_dma_buf",
                "VK_QCOM_render_pass_transform",
            ]
            for name in forbidden:
                self.assertNotIn(name, ext_hdr, f"Forbidden extension {name} leaked into allowlist")

            required = [
                "VK_KHR_get_physical_device_properties2",
                "VK_KHR_timeline_semaphore",
                "VK_KHR_buffer_device_address",
                "VK_EXT_provoking_vertex",
                "VK_KHR_dynamic_rendering",
                "VK_EXT_robustness2",
                "VK_EXT_transform_feedback",
                "VK_KHR_synchronization2",
                "VK_EXT_extended_dynamic_state",
            ]
            for name in required:
                self.assertIn(f'"{name}"', ext_hdr, f"Required extension {name} missing from allowlist")

            pnext_hdr = (out_dir / "vk_remoting_pnext_gen.h").read_text(encoding="utf-8")
            self.assertNotIn("VkNonPodSampleStruct", pnext_hdr)
            self.assertIn("VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES", pnext_hdr)
            self.assertIn("VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_BUDGET_PROPERTIES_EXT", pnext_hdr)

            limits_hdr = (out_dir / "vk_remoting_proto_limits_gen.h").read_text(encoding="utf-8")
            self.assertIn("0x4F52564Bu", limits_hdr)
            self.assertIn("GUEST_GPU_RELAY_PORT", limits_hdr)
            self.assertIn("65356", limits_hdr)
            self.assertIn("VKREM_MAX_BATCH_OPS", limits_hdr)
            self.assertIn("VKREM_MAX_BATCH_BYTES", limits_hdr)
            self.assertIn("VKREM_COMP_MAX_SURFACES", limits_hdr)

    def test_real_vk_xml_verify_sha256_and_check_checked_in_headers(self) -> None:
        real_xml = find_real_vk_xml()
        if real_xml is None:
            self.skipTest("Upstream Vulkan-Headers vk.xml not available in this checkout")

        lock = json.loads(LOCK_PATH.read_text(encoding="utf-8"))
        actual_sha = hashlib.sha256(real_xml.read_bytes()).hexdigest()
        self.assertEqual(actual_sha, lock["upstream_vulkan_headers"]["vk_xml_sha256"])

        rc = gen.main([
            "--vk-xml", str(real_xml),
            "--lock", str(LOCK_PATH),
            "--out-dir", str(GEN_DIR),
            "--verify-sha256",
            "--check",
        ])
        self.assertEqual(rc, 0, "Checked-in generated headers must match real vk.xml byte-for-byte")

        pnext = (GEN_DIR / "vk_remoting_pnext_gen.h").read_text(encoding="utf-8")
        self.assertIn("VKREM_DEPTH_CLIP_ENABLE_STYPE VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_DEPTH_CLIP_STATE_CREATE_INFO_EXT", pnext)
        self.assertIn("VKREM_DEPTH_CLIP_CONTROL_STYPE VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_DEPTH_CLIP_CONTROL_CREATE_INFO_EXT", pnext)

        ext_hdr = (GEN_DIR / "vk_remoting_ext_allowlist_gen.h").read_text(encoding="utf-8")
        for forbidden in (
            "VK_EXT_color_write_enable",
            "VK_EXT_conditional_rendering",
            "VK_EXT_extended_dynamic_state2",
            "VK_EXT_extended_dynamic_state3",
            "VK_EXT_vertex_input_dynamic_state",
            "VK_ANDROID_external_memory_android_hardware_buffer",
            "VK_KHR_external_memory_fd",
            "VK_EXT_external_memory_host",
            "VK_EXT_external_memory_dma_buf",
        ):
            self.assertNotIn(forbidden, ext_hdr)

        for required in (
            "VK_KHR_timeline_semaphore",
            "VK_KHR_buffer_device_address",
            "VK_EXT_provoking_vertex",
            "VK_KHR_dynamic_rendering",
            "VK_EXT_robustness2",
            "VK_EXT_transform_feedback",
            "VK_KHR_synchronization2",
            "VK_EXT_extended_dynamic_state",
            "VK_EXT_memory_budget",
        ):
            self.assertIn(f'"{required}"', ext_hdr)

    def test_check_mode_detects_drift(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            td_path = Path(td)
            fake_xml = td_path / "vk.xml"
            fake_xml.write_text(MINIMAL_VK_XML, encoding="utf-8")
            out_dir = td_path / "out"
            self.assertEqual(
                gen.main(["--vk-xml", str(fake_xml), "--lock", str(LOCK_PATH), "--out-dir", str(out_dir)]),
                0,
            )
            # Tamper with one generated file
            target = out_dir / "vk_remoting_proto_limits_gen.h"
            target.write_text(target.read_text(encoding="utf-8") + "\n// drift\n", encoding="utf-8")
            rc = gen.main([
                "--vk-xml", str(fake_xml),
                "--lock", str(LOCK_PATH),
                "--out-dir", str(out_dir),
                "--check",
            ])
            self.assertNotEqual(rc, 0, "--check must fail when generated headers drift")


if __name__ == "__main__":
    unittest.main()
