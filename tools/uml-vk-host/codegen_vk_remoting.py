#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Deterministic Vulkan Remoting header generator driven by Khronos vk.xml."""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import hashlib
import json
from pathlib import Path
import sys
import xml.etree.ElementTree as ET


THIS_DIR = Path(__file__).resolve().parent
DEFAULT_LOCK_PATH = THIS_DIR / "uml-vk-host.lock.json"
DEFAULT_OUT_DIR = THIS_DIR / "generated"

# Hard deny-list prefixes: NEVER allowed across the proxy boundary.
FORBIDDEN_EXT_PREFIXES: tuple[str, ...] = (
    "VK_ANDROID_",
    "VK_KHR_external_memory_",
    "VK_EXT_external_memory_",
    "VK_KHR_external_semaphore_",
    "VK_KHR_external_fence_",
    "VK_KHR_swapchain",
    "VK_KHR_surface",
    "VK_KHR_display",
    "VK_KHR_win32_",
    "VK_KHR_xlib_",
    "VK_KHR_xcb_",
    "VK_KHR_wayland_",
    "VK_KHR_android_",
    "VK_MVK_",
    "VK_NV_",
    "VK_NVX_",
    "VK_AMD_",
    "VK_INTEL_",
    "VK_QCOM_",
    "VK_ARM_",
    "VK_HUAWEI_",
    "VK_IMG_",
    "VK_FUCHSIA_",
    "VK_GGP_",
    "VK_QNX_",
    "VK_NN_",
    "VK_SEC_",
    "VK_MESA_",
    "VK_VALVE_",
    "VK_LUNARG_",
    "VK_GOOGLE_",
)

FORBIDDEN_EXT_EXACT: frozenset[str] = frozenset({
    "VK_KHR_external_memory",
    "VK_KHR_external_semaphore",
    "VK_KHR_external_fence",
})

# Curated safe headless instance extensions supported by the remoting host.
CURATED_INSTANCE_EXTENSIONS: frozenset[str] = frozenset({
    "VK_KHR_device_group_creation",
    "VK_KHR_get_physical_device_properties2",
})

# Curated proxy-supported device extensions for Vulkan 1.0-1.3 / Zink / Blender 4.5.
# Only advertise extensions with a complete guest recording and host replay
# path. In particular Zink calls ColorWriteEnable and PatchControlPoints at
# context creation, before any draw. Host support alone is insufficient.
CURATED_DEVICE_EXTENSIONS: frozenset[str] = frozenset({
    "VK_KHR_16bit_storage",
    "VK_KHR_8bit_storage",
    "VK_KHR_bind_memory2",
    "VK_KHR_buffer_device_address",
    "VK_KHR_copy_commands2",
    "VK_KHR_create_renderpass2",
    "VK_KHR_dedicated_allocation",
    "VK_KHR_depth_stencil_resolve",
    "VK_KHR_descriptor_update_template",
    "VK_KHR_draw_indirect_count",
    "VK_KHR_driver_properties",
    "VK_KHR_dynamic_rendering",
    "VK_KHR_format_feature_flags2",
    "VK_KHR_get_memory_requirements2",
    "VK_KHR_image_format_list",
    "VK_KHR_imageless_framebuffer",
    "VK_KHR_maintenance1",
    "VK_KHR_maintenance2",
    "VK_KHR_maintenance3",
    "VK_KHR_maintenance4",
    "VK_KHR_multiview",
    "VK_KHR_push_descriptor",
    "VK_KHR_relaxed_block_layout",
    "VK_KHR_sampler_mirror_clamp_to_edge",
    "VK_KHR_sampler_ycbcr_conversion",
    "VK_KHR_separate_depth_stencil_layouts",
    "VK_KHR_shader_draw_parameters",
    "VK_KHR_shader_float16_int8",
    "VK_KHR_shader_float_controls",
    "VK_KHR_shader_integer_dot_product",
    "VK_KHR_shader_non_semantic_info",
    "VK_KHR_shader_subgroup_extended_types",
    "VK_KHR_shader_terminate_invocation",
    "VK_KHR_spirv_1_4",
    "VK_KHR_storage_buffer_storage_class",
    "VK_KHR_synchronization2",
    "VK_KHR_timeline_semaphore",
    "VK_KHR_uniform_buffer_standard_layout",
    "VK_KHR_variable_pointers",
    "VK_KHR_vulkan_memory_model",
    "VK_KHR_zero_initialize_workgroup_memory",
    "VK_EXT_4444_formats",
    "VK_EXT_blend_operation_advanced",
    "VK_EXT_border_color_swizzle",
    "VK_EXT_custom_border_color",
    "VK_EXT_depth_clip_control",
    "VK_EXT_depth_clip_enable",
    "VK_EXT_descriptor_indexing",
    "VK_EXT_extended_dynamic_state",
    "VK_EXT_host_query_reset",
    "VK_EXT_image_2d_view_of_3d",
    "VK_EXT_image_robustness",
    "VK_EXT_index_type_uint8",
    "VK_EXT_inline_uniform_block",
    "VK_EXT_line_rasterization",
    "VK_EXT_memory_budget",
    "VK_EXT_non_seamless_cube_map",
    "VK_EXT_pipeline_creation_cache_control",
    "VK_EXT_pipeline_creation_feedback",
    "VK_EXT_primitive_topology_list_restart",
    "VK_EXT_primitives_generated_query",
    "VK_EXT_private_data",
    "VK_EXT_provoking_vertex",
    "VK_EXT_robustness2",
    "VK_EXT_sample_locations",
    "VK_EXT_sampler_filter_minmax",
    "VK_EXT_scalar_block_layout",
    "VK_EXT_separate_stencil_usage",
    "VK_EXT_shader_atomic_float",
    "VK_EXT_shader_demote_to_helper_invocation",
    "VK_EXT_shader_stencil_export",
    "VK_EXT_shader_subgroup_ballot",
    "VK_EXT_shader_subgroup_vote",
    "VK_EXT_shader_viewport_index_layer",
    "VK_EXT_subgroup_size_control",
    "VK_EXT_texel_buffer_alignment",
    "VK_EXT_transform_feedback",
    "VK_EXT_vertex_attribute_divisor",
})

# Curated POD pNext structs (validated against vk.xml for strict zero-nested-pointer POD).
CURATED_FEATURE_STRUCTS: frozenset[str] = frozenset({
    "VkPhysicalDevice16BitStorageFeatures",
    "VkPhysicalDevice4444FormatsFeaturesEXT",
    "VkPhysicalDevice8BitStorageFeatures",
    "VkPhysicalDeviceBorderColorSwizzleFeaturesEXT",
    "VkPhysicalDeviceBufferDeviceAddressFeatures",
    "VkPhysicalDeviceCustomBorderColorFeaturesEXT",
    "VkPhysicalDeviceDepthClipControlFeaturesEXT",
    "VkPhysicalDeviceDepthClipEnableFeaturesEXT",
    "VkPhysicalDeviceDescriptorIndexingFeatures",
    "VkPhysicalDeviceDynamicRenderingFeatures",
    "VkPhysicalDeviceExtendedDynamicStateFeaturesEXT",
    "VkPhysicalDeviceHostQueryResetFeatures",
    "VkPhysicalDeviceImage2DViewOf3DFeaturesEXT",
    "VkPhysicalDeviceImageRobustnessFeatures",
    "VkPhysicalDeviceImagelessFramebufferFeatures",
    "VkPhysicalDeviceIndexTypeUint8FeaturesEXT",
    "VkPhysicalDeviceInlineUniformBlockFeatures",
    "VkPhysicalDeviceLineRasterizationFeaturesEXT",
    "VkPhysicalDeviceMaintenance4Features",
    "VkPhysicalDeviceMultiviewFeatures",
    "VkPhysicalDeviceNonSeamlessCubeMapFeaturesEXT",
    "VkPhysicalDevicePipelineCreationCacheControlFeatures",
    "VkPhysicalDevicePrimitiveTopologyListRestartFeaturesEXT",
    "VkPhysicalDevicePrimitivesGeneratedQueryFeaturesEXT",
    "VkPhysicalDevicePrivateDataFeatures",
    "VkPhysicalDeviceProtectedMemoryFeatures",
    "VkPhysicalDeviceProvokingVertexFeaturesEXT",
    "VkPhysicalDeviceRobustness2FeaturesEXT",
    "VkPhysicalDeviceSamplerYcbcrConversionFeatures",
    "VkPhysicalDeviceScalarBlockLayoutFeatures",
    "VkPhysicalDeviceSeparateDepthStencilLayoutsFeatures",
    "VkPhysicalDeviceShaderAtomicFloatFeaturesEXT",
    "VkPhysicalDeviceShaderDemoteToHelperInvocationFeatures",
    "VkPhysicalDeviceShaderDrawParametersFeatures",
    "VkPhysicalDeviceShaderFloat16Int8Features",
    "VkPhysicalDeviceShaderIntegerDotProductFeatures",
    "VkPhysicalDeviceShaderSubgroupExtendedTypesFeatures",
    "VkPhysicalDeviceShaderTerminateInvocationFeatures",
    "VkPhysicalDeviceSubgroupSizeControlFeatures",
    "VkPhysicalDeviceSynchronization2Features",
    "VkPhysicalDeviceTimelineSemaphoreFeatures",
    "VkPhysicalDeviceTransformFeedbackFeaturesEXT",
    "VkPhysicalDeviceUniformBufferStandardLayoutFeatures",
    "VkPhysicalDeviceVariablePointersFeatures",
    "VkPhysicalDeviceVertexAttributeDivisorFeaturesEXT",
    "VkPhysicalDeviceVulkan11Features",
    "VkPhysicalDeviceVulkan12Features",
    "VkPhysicalDeviceVulkan13Features",
    "VkPhysicalDeviceVulkanMemoryModelFeatures",
    "VkPhysicalDeviceZeroInitializeWorkgroupMemoryFeatures",
})

CURATED_PROPERTY_STRUCTS: frozenset[str] = frozenset({
    "VkPhysicalDeviceBlendOperationAdvancedPropertiesEXT",
    "VkPhysicalDeviceCustomBorderColorPropertiesEXT",
    "VkPhysicalDeviceDepthStencilResolveProperties",
    "VkPhysicalDeviceDescriptorIndexingProperties",
    "VkPhysicalDeviceDriverProperties",
    "VkPhysicalDeviceFloatControlsProperties",
    "VkPhysicalDeviceIDProperties",
    "VkPhysicalDeviceInlineUniformBlockProperties",
    "VkPhysicalDeviceLineRasterizationPropertiesEXT",
    "VkPhysicalDeviceMaintenance3Properties",
    "VkPhysicalDeviceMaintenance4Properties",
    "VkPhysicalDeviceMultiviewProperties",
    "VkPhysicalDevicePointClippingProperties",
    "VkPhysicalDeviceProtectedMemoryProperties",
    "VkPhysicalDeviceProvokingVertexPropertiesEXT",
    "VkPhysicalDevicePushDescriptorPropertiesKHR",
    "VkPhysicalDeviceRobustness2PropertiesEXT",
    "VkPhysicalDeviceSampleLocationsPropertiesEXT",
    "VkPhysicalDeviceSamplerFilterMinmaxProperties",
    "VkPhysicalDeviceShaderIntegerDotProductProperties",
    "VkPhysicalDeviceSubgroupProperties",
    "VkPhysicalDeviceSubgroupSizeControlProperties",
    "VkPhysicalDeviceTexelBufferAlignmentProperties",
    "VkPhysicalDeviceTimelineSemaphoreProperties",
    "VkPhysicalDeviceTransformFeedbackPropertiesEXT",
    "VkPhysicalDeviceVertexAttributeDivisorPropertiesEXT",
    "VkPhysicalDeviceVulkan11Properties",
    "VkPhysicalDeviceVulkan12Properties",
    "VkPhysicalDeviceVulkan13Properties",
})

CURATED_MEMORY_PROP_STRUCTS: frozenset[str] = frozenset({
    "VkPhysicalDeviceMemoryBudgetPropertiesEXT",
})


@dataclass(frozen=True)
class VkStructEntry:
    name: str
    stype: str
    extends: tuple[str, ...]
    is_pod: bool


@dataclass(frozen=True)
class ParsedVkRegistry:
    structs: dict[str, VkStructEntry]
    instance_extensions: tuple[str, ...]
    device_extensions: tuple[str, ...]


def is_extension_forbidden(name: str) -> bool:
    if name in FORBIDDEN_EXT_EXACT:
        return True
    return any(name.startswith(prefix) for prefix in FORBIDDEN_EXT_PREFIXES)


def compute_sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            chunk = f.read(65536)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def verify_vk_xml_sha256(vk_xml: Path, lock_path: Path) -> tuple[bool, str]:
    if not vk_xml.is_file():
        return False, f"vk.xml not found: {vk_xml}"
    if not lock_path.is_file():
        return False, f"lock file not found: {lock_path}"
    lock = json.loads(lock_path.read_text(encoding="utf-8"))
    expected = lock.get("upstream_vulkan_headers", {}).get("vk_xml_sha256", "")
    if not expected:
        return False, "lock file missing upstream_vulkan_headers.vk_xml_sha256"
    actual = compute_sha256(vk_xml)
    if actual != expected:
        return False, f"vk.xml SHA-256 mismatch: expected {expected}, got {actual}"
    return True, actual


def _member_is_pointer(member: ET.Element) -> bool:
    name_el = member.find("name")
    mname = name_el.text.strip() if (name_el is not None and name_el.text) else ""
    if mname == "pNext":
        return False
    raw_text = "".join(member.itertext())
    return "*" in raw_text


def parse_vk_xml(vk_xml: Path) -> ParsedVkRegistry:
    tree = ET.parse(vk_xml)
    root = tree.getroot()

    stype_aliases_by_target: dict[str, set[str]] = {}
    for enum_el in root.iter("enum"):
        ename = enum_el.get("name", "")
        ealias = enum_el.get("alias", "")
        if ename.startswith("VK_STRUCTURE_TYPE_") and ealias:
            stype_aliases_by_target.setdefault(ealias, set()).add(ename)

    structs: dict[str, VkStructEntry] = {}
    alias_pairs: list[tuple[str, str]] = []
    for type_el in root.findall("./types/type"):
        if type_el.get("category") != "struct":
            continue
        name = type_el.get("name", "")
        if not name:
            continue
        alias_target = type_el.get("alias")
        if alias_target:
            alias_pairs.append((name, alias_target))
            continue
        members = type_el.findall("member")
        stype = ""
        is_pod = True
        for m in members:
            mname_el = m.find("name")
            mname = mname_el.text.strip() if (mname_el is not None and mname_el.text) else ""
            if mname == "sType" and m.get("values"):
                stype = m.get("values", "").split(",")[0].strip()
            if _member_is_pointer(m):
                is_pod = False
        if stype:
            extends_raw = type_el.get("structextends", "")
            extends = tuple(x.strip() for x in extends_raw.split(",") if x.strip())
            structs[name] = VkStructEntry(name=name, stype=stype, extends=extends, is_pod=is_pod)

    # Resolve promoted struct aliases (e.g. Vulkan 1.4 core aliases of KHR/EXT structs)
    for alias_name, target_name in alias_pairs:
        target = structs.get(target_name)
        if target is None or alias_name in structs:
            continue
        chosen_stype = target.stype
        candidates = stype_aliases_by_target.get(target.stype, set())
        for suffix in ("_EXT", "_KHR"):
            if alias_name.endswith(suffix[1:]) and (target.stype + suffix) in candidates:
                chosen_stype = target.stype + suffix
                break
        structs[alias_name] = VkStructEntry(
            name=alias_name,
            stype=chosen_stype,
            extends=target.extends,
            is_pod=target.is_pod,
        )

    inst_exts: list[str] = []
    dev_exts: list[str] = []
    for ext_el in root.findall("./extensions/extension"):
        name = ext_el.get("name", "")
        supported = ext_el.get("supported", "")
        ext_type = ext_el.get("type", "")
        if not name or "vulkan" not in supported.split(","):
            continue
        if is_extension_forbidden(name):
            continue
        if ext_type == "instance" and name in CURATED_INSTANCE_EXTENSIONS:
            inst_exts.append(name)
        elif ext_type == "device" and name in CURATED_DEVICE_EXTENSIONS:
            dev_exts.append(name)

    return ParsedVkRegistry(
        structs=structs,
        instance_extensions=tuple(sorted(set(inst_exts))),
        device_extensions=tuple(sorted(set(dev_exts))),
    )


def _select_pod_structs(registry: ParsedVkRegistry, curated: frozenset[str]) -> list[VkStructEntry]:
    selected: list[VkStructEntry] = []
    for name in sorted(curated):
        entry = registry.structs.get(name)
        if entry is None:
            continue
        if not entry.is_pod:
            raise ValueError(f"Curated pNext struct {name} is NOT pure POD in vk.xml")
        selected.append(entry)
    selected.sort(key=lambda e: e.stype)
    return selected


def render_pnext_header(registry: ParsedVkRegistry, lock: dict) -> str:
    tag = lock.get("upstream_vulkan_headers", {}).get("tag", "unknown")
    features = _select_pod_structs(registry, CURATED_FEATURE_STRUCTS)
    props = _select_pod_structs(registry, CURATED_PROPERTY_STRUCTS)
    mem_props = _select_pod_structs(registry, CURATED_MEMORY_PROP_STRUCTS)

    lines: list[str] = [
        "/* SPDX-License-Identifier: GPL-3.0-or-later */",
        "/* Auto-generated by codegen_vk_remoting.py from Khronos Vulkan-Headers " + tag + " vk.xml. */",
        "/* DO NOT EDIT MANUALLY. Regenerate via codegen_vk_remoting.py. */",
        "#ifndef UML_VK_REMOTING_PNEXT_GEN_H",
        "#define UML_VK_REMOTING_PNEXT_GEN_H",
        "",
        "#include <stddef.h>",
        "#include <stdint.h>",
        "#include <vulkan/vulkan.h>",
        "",
        "typedef struct {",
        "    VkStructureType sType;",
        "    size_t          size;",
        "} VkRemStructInfo;",
        "",
    ]

    def emit_table(sym: str, entries: list[VkStructEntry]) -> None:
        lines.append(f"static const VkRemStructInfo {sym}[] = {{")
        for e in entries:
            lines.append(f"    {{ {e.stype}, sizeof({e.name}) }},")
        if not entries:
            lines.append("    { VK_STRUCTURE_TYPE_APPLICATION_INFO, 0 },")
        lines.append("};")
        lines.append(f"#define {sym}_COUNT ({len(entries)}u)")
        lines.append("")

    emit_table("VKREM_FEATURE_STRUCTS", features)
    emit_table("VKREM_PROPERTY_STRUCTS", props)
    emit_table("VKREM_MEMORY_PROP_STRUCTS", mem_props)

    # These belong to different pipeline sub-chains. They are NOT raw feature
    # structs: the wire carries only the presence bits and scalar fields.
    for suffix, node, parent in (
        ("enable", "VkPipelineRasterizationDepthClipStateCreateInfoEXT", "VkPipelineRasterizationStateCreateInfo"),
        ("control", "VkPipelineViewportDepthClipControlCreateInfoEXT", "VkPipelineViewportStateCreateInfo"),
    ):
        if f"VK_EXT_depth_clip_{suffix}" not in registry.device_extensions:
            continue
        entry = registry.structs.get(node)
        if entry is None or not entry.is_pod or entry.extends != (parent,):
            raise ValueError(f"Unexpected pipeline depth clip chain for {node}")
        lines.append(f"#define VKREM_DEPTH_CLIP_{suffix.upper()}_STYPE {entry.stype}")
    lines.append("")

    lines.extend([
        "static inline size_t vkrem_find_struct_size(const VkRemStructInfo *tbl, size_t n, VkStructureType st) {",
        "    for (size_t i = 0; i < n; ++i) {",
        "        if (tbl[i].sType == st) return tbl[i].size;",
        "    }",
        "    return 0;",
        "}",
        "",
        "static inline size_t vkrem_feature_struct_size(VkStructureType st) {",
        "    return vkrem_find_struct_size(VKREM_FEATURE_STRUCTS, VKREM_FEATURE_STRUCTS_COUNT, st);",
        "}",
        "",
        "static inline size_t vkrem_property_struct_size(VkStructureType st) {",
        "    return vkrem_find_struct_size(VKREM_PROPERTY_STRUCTS, VKREM_PROPERTY_STRUCTS_COUNT, st);",
        "}",
        "",
        "static inline size_t vkrem_memory_prop_struct_size(VkStructureType st) {",
        "    return vkrem_find_struct_size(VKREM_MEMORY_PROP_STRUCTS, VKREM_MEMORY_PROP_STRUCTS_COUNT, st);",
        "}",
        "",
        "#endif /* UML_VK_REMOTING_PNEXT_GEN_H */",
        "",
    ])
    return "\n".join(lines)


def render_ext_allowlist_header(registry: ParsedVkRegistry, lock: dict) -> str:
    tag = lock.get("upstream_vulkan_headers", {}).get("tag", "unknown")
    lines: list[str] = [
        "/* SPDX-License-Identifier: GPL-3.0-or-later */",
        "/* Auto-generated by codegen_vk_remoting.py from Khronos Vulkan-Headers " + tag + " vk.xml. */",
        "/* DO NOT EDIT MANUALLY. Regenerate via codegen_vk_remoting.py. */",
        "#ifndef UML_VK_REMOTING_EXT_ALLOWLIST_GEN_H",
        "#define UML_VK_REMOTING_EXT_ALLOWLIST_GEN_H",
        "",
        "#include <stdbool.h>",
        "#include <stddef.h>",
        "#include <string.h>",
        "",
        "/* Strictly sorted instance extension allowlist (excludes WSI/Android/external-memory/vendor-private). */",
        "static const char *const VKREM_ALLOWED_INSTANCE_EXTS[] = {",
    ]
    for name in registry.instance_extensions:
        lines.append(f'    "{name}",')
    if not registry.instance_extensions:
        lines.append("    NULL,")
    lines.extend([
        "};",
        f"#define VKREM_ALLOWED_INSTANCE_EXTS_COUNT ({len(registry.instance_extensions)}u)",
        "",
        "/* Strictly sorted device extension allowlist (excludes Android/external-memory/vendor-private). */",
        "static const char *const VKREM_ALLOWED_DEVICE_EXTS[] = {",
    ])
    for name in registry.device_extensions:
        lines.append(f'    "{name}",')
    if not registry.device_extensions:
        lines.append("    NULL,")
    lines.extend([
        "};",
        f"#define VKREM_ALLOWED_DEVICE_EXTS_COUNT ({len(registry.device_extensions)}u)",
        "",
        "static inline bool vkrem_sorted_str_contains(const char *const *tbl, size_t n, const char *needle) {",
        "    if (!needle || n == 0) return false;",
        "    size_t lo = 0;",
        "    size_t hi = n;",
        "    while (lo < hi) {",
        "        size_t mid = lo + (hi - lo) / 2u;",
        "        int cmp = strcmp(tbl[mid], needle);",
        "        if (cmp == 0) return true;",
        "        if (cmp < 0) {",
        "            lo = mid + 1u;",
        "        } else {",
        "            hi = mid;",
        "        }",
        "    }",
        "    return false;",
        "}",
        "",
        "static inline bool vkrem_is_instance_ext_allowed(const char *name) {",
        "    return vkrem_sorted_str_contains(VKREM_ALLOWED_INSTANCE_EXTS, VKREM_ALLOWED_INSTANCE_EXTS_COUNT, name);",
        "}",
        "",
        "static inline bool vkrem_is_device_ext_allowed(const char *name) {",
        "    return vkrem_sorted_str_contains(VKREM_ALLOWED_DEVICE_EXTS, VKREM_ALLOWED_DEVICE_EXTS_COUNT, name);",
        "}",
        "",
        "#endif /* UML_VK_REMOTING_EXT_ALLOWLIST_GEN_H */",
        "",
    ])
    return "\n".join(lines)


def render_proto_limits_header(lock: dict) -> str:
    tag = lock.get("upstream_vulkan_headers", {}).get("tag", "unknown")
    lines: list[str] = [
        "/* SPDX-License-Identifier: GPL-3.0-or-later */",
        "/* Auto-generated by codegen_vk_remoting.py (Vulkan-Headers " + tag + "). */",
        "/* DO NOT EDIT MANUALLY. Regenerate via codegen_vk_remoting.py. */",
        "#ifndef UML_VK_REMOTING_PROTO_LIMITS_GEN_H",
        "#define UML_VK_REMOTING_PROTO_LIMITS_GEN_H",
        "",
        "#define VKREM_MAGIC                  0x4F52564Bu  /* \"ORVK\" */",
        "#define VKREM_PROTO_VERSION          2u",
        "#define VKREM_PROTO_VERSION_MIN      1u",
        "#define VKREM_PROTO_VERSION_MAX      2u",
        "#define VKREM_TOKEN_HEX_LEN          64u",
        "",
        "#define GUEST_GPU_RELAY_PORT         65356u",
        "",
        "/* Hard security bounds */",
        "#define VKREM_MAX_PAYLOAD_BYTES      (64u * 1024u * 1024u)",
        "#define VKREM_MAX_STRING_LEN         65536u",
        "#define VKREM_MAX_PNEXT_NODES        64u",
        "#define VKREM_MAX_EXTENSIONS         256u",
        "#define VKREM_MAX_QUEUES             16u",
        "#define VKREM_MAX_QUEUE_FAMILIES     32u",
        "#define VKREM_MAX_ATTACHMENTS        32u",
        "#define VKREM_MAX_SUBPASSES          32u",
        "#define VKREM_MAX_SUBPASS_DEPS       64u",
        "#define VKREM_MAX_ATTACHMENT_REFS    256u",
        "#define VKREM_MAX_PRESERVE_REFS      256u",
        "#define VKREM_MAX_PIPELINE_BATCH     16u",
        "#define VKREM_MAX_PIPELINE_STAGES    16u",
        "#define VKREM_MAX_VERTEX_BINDINGS    64u",
        "#define VKREM_MAX_VERTEX_ATTRS       64u",
        "#define VKREM_MAX_VIEWPORTS          32u",
        "#define VKREM_MAX_DYNAMIC_STATES     64u",
        "#define VKREM_MAX_DESC_BINDINGS      256u",
        "#define VKREM_MAX_DESC_SETS          256u",
        "#define VKREM_MAX_DESC_WRITES        256u",
        "#define VKREM_MAX_DESC_INFOS         1024u",
        "#define VKREM_MAX_SUBMITS            32u",
        "#define VKREM_MAX_SUBMIT_ITEMS       256u",
        "#define VKREM_MAX_BARRIERS           64u",
        "#define VKREM_MAX_COPY_REGIONS       256u",
        "#define VKREM_MAX_FLUSH_RANGES       256u",
        "#define VKREM_MAX_BIND_INFOS         256u",
        "#define VKREM_MAX_FENCES             64u",
        "#define VKREM_MAX_SEMAPHORES         64u",
        "#define VKREM_MAX_CMD_BUFFERS        256u",
        "#define VKREM_MAX_QUERY_DATA_BYTES   (1024u * 1024u)",
        "#define VKREM_MAX_SHADER_CODE_BYTES  (16u * 1024u * 1024u)",
        "#define VKREM_MAX_PIPELINE_CACHE_BYTES (32u * 1024u * 1024u)",
        "#define VKREM_MAX_SPEC_ENTRIES       256u",
        "#define VKREM_MAX_SPEC_DATA_BYTES    65536u",
        "#define VKREM_MAX_BATCH_OPS          64u",
        "#define VKREM_MAX_BATCH_BYTES        (16u * 1024u * 1024u)",
        "#define VKREM_BATCH_FLUSH_THRESHOLD  (256u * 1024u)",
        "#define VKREM_COMP_MAX_SURFACES      32u",
        "#define VKREM_COMP_SLOTS_PER_SURFACE 3u",
        "#define VKREM_COMP_MAX_EDGE          4096u",
        "#define VKREM_COMP_MAGIC             0x4F434D50u  /* \"OCMP\" */",
        "#define VKREM_COMP_RETIRE_MAGIC      0x4F434D52u  /* \"OCMR\" */",
        "#define VKREM_COMP_PROTO_VERSION     1u",
        "#define VKREM_DEFAULT_MAX_HANDLES    65536u",
        "#define VKREM_DEFAULT_MAX_CLIENTS    16u",
        "#define VKREM_DEFAULT_MAX_ALLOC_COUNT 16384u",
        "#define VKREM_DEFAULT_QUOTA_BYTES    (256ULL * 1024ULL * 1024ULL)",
        "#define VKREM_DEFAULT_MAX_SINGLE_ALLOC_BYTES (256ULL * 1024ULL * 1024ULL)",
        "#define VKREM_AUTH_TIMEOUT_SEC       10u",
        "",
        "#endif /* UML_VK_REMOTING_PROTO_LIMITS_GEN_H */",
        "",
    ]
    return "\n".join(lines)


def generate_all_headers(vk_xml: Path, lock_path: Path) -> dict[str, bytes]:
    lock = json.loads(lock_path.read_text(encoding="utf-8"))
    registry = parse_vk_xml(vk_xml)
    return {
        "vk_remoting_pnext_gen.h": render_pnext_header(registry, lock).encode("utf-8"),
        "vk_remoting_ext_allowlist_gen.h": render_ext_allowlist_header(registry, lock).encode("utf-8"),
        "vk_remoting_proto_limits_gen.h": render_proto_limits_header(lock).encode("utf-8"),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Deterministic Vulkan Remoting C header generator from Khronos vk.xml."
    )
    parser.add_argument("--vk-xml", type=Path, required=True, help="Path to Khronos registry/vk.xml")
    parser.add_argument("--lock", type=Path, default=DEFAULT_LOCK_PATH, help="Path to uml-vk-host.lock.json")
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR, help="Output directory for generated headers")
    parser.add_argument(
        "--verify-sha256",
        action="store_true",
        help="Verify vk.xml SHA-256 against lockfile (fail-closed on mismatch)",
    )
    parser.add_argument(
        "--check",
        action="store_true",
        help="Verify checked-in headers in --out-dir are byte-identical to generated output",
    )
    args = parser.parse_args(argv)

    if args.verify_sha256:
        ok, detail = verify_vk_xml_sha256(args.vk_xml, args.lock)
        if not ok:
            print(f"ERROR: {detail}", file=sys.stderr)
            return 2

    if not args.vk_xml.is_file():
        print(f"ERROR: vk.xml not found: {args.vk_xml}", file=sys.stderr)
        return 2
    if not args.lock.is_file():
        print(f"ERROR: lock file not found: {args.lock}", file=sys.stderr)
        return 2

    outputs = generate_all_headers(args.vk_xml, args.lock)

    if args.check:
        mismatches: list[str] = []
        for filename, expected_bytes in sorted(outputs.items()):
            target = args.out_dir / filename
            if not target.is_file():
                mismatches.append(f"missing {filename}")
                continue
            actual_bytes = target.read_bytes()
            if actual_bytes != expected_bytes:
                mismatches.append(f"drift in {filename}")
        if mismatches:
            print("ERROR: generated header check failed: " + ", ".join(mismatches), file=sys.stderr)
            return 1
        return 0

    args.out_dir.mkdir(parents=True, exist_ok=True)
    for filename, content in sorted(outputs.items()):
        (args.out_dir / filename).write_bytes(content)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
