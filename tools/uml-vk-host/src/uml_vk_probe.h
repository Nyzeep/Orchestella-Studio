/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Isolated host Vulkan self-probe (--probe) with strict anonymization and W04-06 §4.2 tiering. */
#ifndef UML_VK_PROBE_H
#define UML_VK_PROBE_H

#include <stdbool.h>
#include <stdint.h>

/* Physical-device support only. These observations do not enable a feature,
 * negotiate a wire capability, or change the hardware tier. */
typedef enum {
    UML_VK_FEATURE_UNQUERIED = 0,
    UML_VK_FEATURE_NO_EXTENSION,
    UML_VK_FEATURE_UNSUPPORTED,
    UML_VK_FEATURE_SUPPORTED,
} UmlVkProbeFeature;

typedef struct {
    bool     has_vulkan_loader;
    bool     has_physical_device;
    bool     is_cpu_only;
    uint32_t instance_api_version;
    uint32_t device_api_version;
    bool     has_graphics_queue;
    bool     has_compute_queue;
    bool     has_graphics_compute_same_family;
    bool     has_multi_viewport;
    uint32_t max_viewports;
    bool     has_tessellation_shader;
    bool     has_timeline_semaphore;
    bool     has_buffer_device_address;
    bool     has_dynamic_rendering;
    bool     has_synchronization2;
    bool     has_provoking_vertex;
    bool     has_robustness2;
    bool     has_transform_feedback;
    bool     has_custom_border_color;
    bool     has_extended_dynamic_state;
    bool     has_geometry_shader;
    bool     has_independent_blend;
    bool     has_fragment_stores_and_atomics;
    bool     map_memory_smoke_ok;
    UmlVkProbeFeature depth_clip_enable;
    UmlVkProbeFeature depth_clip_control;
    UmlVkProbeFeature shader_tessellation_and_geometry_point_size;
} UmlVkProbeCaps;

typedef struct {
    bool        available;
    const char *tier;
    const char *reason;
    const char *missing[24];
    uint32_t    missing_count;
} UmlVkProbeClassification;

/* Pure tier classification helper (unit-testable without Vulkan driver). */
void uml_vk_probe_classify(const UmlVkProbeCaps *caps, UmlVkProbeClassification *out);

/* Executes live dlopen("libvulkan.so") self-probe and writes anonymized JSON.
 * Returns 0 on successful probe execution (even if GPU is unavailable/llvmpipe),
 * non-zero only on I/O write failure. */
int uml_vk_run_probe(const char *probe_out_path, uint64_t quota_bytes);

#endif /* UML_VK_PROBE_H */
