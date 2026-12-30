/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Isolated host Vulkan self-probe (--probe) with strict anonymization and W04-06 §4.2 tiering.
 * Dynamically dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL) ONLY.
 * NEVER outputs raw deviceName, vendorID, deviceID, driverName, driverInfo, UUIDs, or serials. */
#define _GNU_SOURCE
#define VK_NO_PROTOTYPES

#include "uml_vk_probe.h"

#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
#include <vulkan/vulkan.h>

#include "../generated/vk_remoting_ext_allowlist_gen.h"
#include "../generated/vk_remoting_proto_limits_gen.h"

static void add_missing(UmlVkProbeClassification *out, const char *cap) {
    if (out->missing_count < sizeof(out->missing) / sizeof(out->missing[0])) {
        out->missing[out->missing_count++] = cap;
    }
}

static UmlVkProbeFeature feature_support(VkBool32 bit) {
    return bit == VK_TRUE ? UML_VK_FEATURE_SUPPORTED : UML_VK_FEATURE_UNSUPPORTED;
}

/* No query result is different from an absent extension or a false feature bit. */
static const char *feature_json(UmlVkProbeFeature state) {
    if (state == UML_VK_FEATURE_UNQUERIED) return "null";
    return state == UML_VK_FEATURE_SUPPORTED ? "true" : "false";
}

static void report_depth(UmlVkProbeClassification *out, UmlVkProbeFeature state,
                         const char *extension, const char *feature) {
    if (state == UML_VK_FEATURE_NO_EXTENSION) add_missing(out, extension);
    if (state == UML_VK_FEATURE_UNSUPPORTED) add_missing(out, feature);
}

void uml_vk_probe_classify(const UmlVkProbeCaps *caps, UmlVkProbeClassification *out) {
    memset(out, 0, sizeof(*out));
    if (!caps || !caps->has_vulkan_loader) {
        out->available = false;
        out->tier = "unavailable";
        out->reason = "dlopen_failed";
        add_missing(out, "vulkan_loader");
        return;
    }
    if (!caps->has_physical_device) {
        out->available = false;
        out->tier = "unavailable";
        out->reason = "no_physical_device";
        add_missing(out, "physical_device");
        return;
    }
    if (caps->is_cpu_only) {
        out->available = false;
        out->tier = "llvmpipe";
        out->reason = "cpu_only_device";
        add_missing(out, "hardware_gpu");
        return;
    }

    uint32_t major = VK_API_VERSION_MAJOR(caps->device_api_version);
    uint32_t minor = VK_API_VERSION_MINOR(caps->device_api_version);
    bool ver_1_2 = (major > 1u) || (major == 1u && minor >= 2u);
    bool ver_1_3 = (major > 1u) || (major == 1u && minor >= 3u);

    if (!caps->has_graphics_queue) add_missing(out, "graphics_queue");
    if (!caps->has_compute_queue) add_missing(out, "compute_queue");
    if (!caps->has_graphics_compute_same_family) add_missing(out, "graphics_compute_same_family");
    if (!caps->map_memory_smoke_ok) add_missing(out, "host_visible_map_smoke");
    if (!ver_1_2) add_missing(out, "vulkan_1_2");
    if (!caps->has_multi_viewport) add_missing(out, "multiViewport");
    if (caps->max_viewports < 16u) add_missing(out, "maxViewports>=16");
    if (!caps->has_tessellation_shader) add_missing(out, "tessellationShader");
    if (!caps->has_timeline_semaphore) add_missing(out, "timelineSemaphore");
    if (!caps->has_buffer_device_address) add_missing(out, "bufferDeviceAddress");
    if (!caps->has_dynamic_rendering) add_missing(out, "VK_KHR_dynamic_rendering");
    if (!caps->has_provoking_vertex) add_missing(out, "VK_EXT_provoking_vertex");
    if (!caps->has_robustness2) add_missing(out, "VK_EXT_robustness2");
    if (!caps->has_transform_feedback) add_missing(out, "VK_EXT_transform_feedback");
    if (!caps->has_custom_border_color) add_missing(out, "VK_EXT_custom_border_color");
    if (!caps->has_synchronization2) add_missing(out, "VK_KHR_synchronization2");
    if (!caps->has_extended_dynamic_state) add_missing(out, "VK_EXT_extended_dynamic_state");
    if (!caps->has_independent_blend) add_missing(out, "independentBlend");
    if (!caps->has_fragment_stores_and_atomics) add_missing(out, "fragmentStoresAndAtomics");
    report_depth(out, caps->depth_clip_enable, VK_EXT_DEPTH_CLIP_ENABLE_EXTENSION_NAME, "depthClipEnable");
    report_depth(out, caps->depth_clip_control, VK_EXT_DEPTH_CLIP_CONTROL_EXTENSION_NAME, "depthClipControl");
    if (caps->shader_tessellation_and_geometry_point_size == UML_VK_FEATURE_UNSUPPORTED)
        add_missing(out, "shaderTessellationAndGeometryPointSize");

    if (!caps->has_graphics_queue || !caps->map_memory_smoke_ok) {
        out->available = false;
        out->tier = "unavailable";
        out->reason = caps->has_graphics_queue ? "smoke_failed" : "no_graphics_queue";
        return;
    }

    /* Tier 1A: Blender 4.5 native Vulkan 1.2 profile */
    if (ver_1_2 && caps->has_graphics_compute_same_family &&
        caps->has_provoking_vertex && caps->has_multi_viewport &&
        caps->has_timeline_semaphore && caps->has_buffer_device_address) {
        out->available = true;
        out->tier = "vulkan-native-1.2";
        out->reason = "ok";
        return;
    }

    /* Tier 1B: Zink OpenGL 4.3 profile (strictly requires dynamic rendering + full Zink features) */
    bool zink_ver_ok = ver_1_3 || (ver_1_2 && caps->has_dynamic_rendering);
    if (zink_ver_ok && caps->has_dynamic_rendering &&
        caps->has_multi_viewport && caps->max_viewports >= 16u &&
        caps->has_tessellation_shader && caps->has_robustness2 &&
        caps->has_transform_feedback && caps->has_custom_border_color &&
        caps->has_independent_blend && caps->has_fragment_stores_and_atomics &&
        caps->has_graphics_compute_same_family) {
        out->available = true;
        out->tier = "vulkan-zink-gl43";
        out->reason = "ok";
        return;
    }

    /* Tier 2: Basic 3D hardware Vulkan (e.g. Vulkan 1.1.128 without multiViewport/dynamicRendering) */
    out->available = true;
    out->tier = "basic-3d";
    out->reason = "ok";
}

static const char *device_type_to_anon_str(VkPhysicalDeviceType t) {
    switch (t) {
    case VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU: return "integrated_gpu";
    case VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU:   return "discrete_gpu";
    case VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU:    return "virtual_gpu";
    case VK_PHYSICAL_DEVICE_TYPE_CPU:            return "cpu";
    default:                                     return "other";
    }
}

static bool write_text_atomic(const char *path, const char *buf, size_t len) {
    if (!path || path[0] == '\0') {
        size_t off = 0u;
        while (off < len) {
            ssize_t w = write(STDOUT_FILENO, buf + off, len - off);
            if (w < 0) {
                if (errno == EINTR) continue;
                return false;
            }
            off += (size_t)w;
        }
        return true;
    }

    char tmp_path[1024];
    int n = snprintf(tmp_path, sizeof(tmp_path), "%s.tmp.%ld", path, (long)getpid());
    if (n <= 0 || (size_t)n >= sizeof(tmp_path)) return false;

    unlink(tmp_path);
    int fd = open(tmp_path, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW, 0600);
    if (fd < 0) return false;

    size_t off = 0u;
    while (off < len) {
        ssize_t w = write(fd, buf + off, len - off);
        if (w < 0) {
            if (errno == EINTR) continue;
            close(fd);
            unlink(tmp_path);
            return false;
        }
        off += (size_t)w;
    }
    if (fsync(fd) != 0) {
        /* Best-effort fsync on tmpfs/sdcard */
    }
    if (close(fd) != 0) {
        unlink(tmp_path);
        return false;
    }
    if (rename(tmp_path, path) != 0) {
        unlink(tmp_path);
        return false;
    }
    return true;
}

static bool run_device_map_smoke(PFN_vkGetInstanceProcAddr gipa, VkInstance inst,
                                 VkPhysicalDevice pd, uint32_t qf_index,
                                 const VkPhysicalDeviceMemoryProperties *mp) {
    PFN_vkCreateDevice fnCreateDevice = (PFN_vkCreateDevice)gipa(inst, "vkCreateDevice");
    PFN_vkGetDeviceProcAddr fnGDPA = (PFN_vkGetDeviceProcAddr)gipa(inst, "vkGetDeviceProcAddr");
    if (!fnCreateDevice || !fnGDPA) return false;

    uint32_t mem_type_idx = UINT32_MAX;
    for (uint32_t i = 0u; i < mp->memoryTypeCount; ++i) {
        VkMemoryPropertyFlags flags = mp->memoryTypes[i].propertyFlags;
        if ((flags & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) != 0u) {
            mem_type_idx = i;
            if ((flags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) != 0u) break;
        }
    }
    if (mem_type_idx == UINT32_MAX) return false;

    float prio = 1.0f;
    VkDeviceQueueCreateInfo qci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = qf_index,
        .queueCount = 1u,
        .pQueuePriorities = &prio,
    };
    VkDeviceCreateInfo dci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1u,
        .pQueueCreateInfos = &qci,
    };
    VkDevice dev = VK_NULL_HANDLE;
    if (fnCreateDevice(pd, &dci, NULL, &dev) != VK_SUCCESS || dev == VK_NULL_HANDLE) {
        return false;
    }

    PFN_vkDestroyDevice fnDestroyDevice = (PFN_vkDestroyDevice)fnGDPA(dev, "vkDestroyDevice");
    PFN_vkGetDeviceQueue fnGetDeviceQueue = (PFN_vkGetDeviceQueue)fnGDPA(dev, "vkGetDeviceQueue");
    PFN_vkAllocateMemory fnAllocateMemory = (PFN_vkAllocateMemory)fnGDPA(dev, "vkAllocateMemory");
    PFN_vkFreeMemory fnFreeMemory = (PFN_vkFreeMemory)fnGDPA(dev, "vkFreeMemory");
    PFN_vkMapMemory fnMapMemory = (PFN_vkMapMemory)fnGDPA(dev, "vkMapMemory");
    PFN_vkUnmapMemory fnUnmapMemory = (PFN_vkUnmapMemory)fnGDPA(dev, "vkUnmapMemory");
    PFN_vkFlushMappedMemoryRanges fnFlush = (PFN_vkFlushMappedMemoryRanges)fnGDPA(dev, "vkFlushMappedMemoryRanges");

    bool ok = false;
    if (fnGetDeviceQueue && fnAllocateMemory && fnFreeMemory && fnMapMemory && fnUnmapMemory) {
        VkQueue q = VK_NULL_HANDLE;
        fnGetDeviceQueue(dev, qf_index, 0u, &q);

        VkMemoryAllocateInfo mai = {
            .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
            .allocationSize = 4096u,
            .memoryTypeIndex = mem_type_idx,
        };
        VkDeviceMemory mem = VK_NULL_HANDLE;
        if (q != VK_NULL_HANDLE && fnAllocateMemory(dev, &mai, NULL, &mem) == VK_SUCCESS && mem != VK_NULL_HANDLE) {
            void *mapped = NULL;
            if (fnMapMemory(dev, mem, 0u, 4096u, 0u, &mapped) == VK_SUCCESS && mapped != NULL) {
                uint32_t *u32p = (uint32_t *)mapped;
                u32p[0] = 0x4F52564Bu;
                u32p[1] = 0x5A5A5A5Au;
                if (fnFlush && (mp->memoryTypes[mem_type_idx].propertyFlags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) == 0u) {
                    VkMappedMemoryRange rng = {
                        .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,
                        .memory = mem,
                        .offset = 0u,
                        .size = VK_WHOLE_SIZE,
                    };
                    (void)fnFlush(dev, 1u, &rng);
                }
                if (u32p[0] == 0x4F52564Bu && u32p[1] == 0x5A5A5A5Au) {
                    ok = true;
                }
                fnUnmapMemory(dev, mem);
            }
            fnFreeMemory(dev, mem, NULL);
        }
    }

    if (fnDestroyDevice) fnDestroyDevice(dev, NULL);
    return ok;
}

int uml_vk_run_probe(const char *probe_out_path, uint64_t quota_bytes) {
    UmlVkProbeCaps caps;
    memset(&caps, 0, sizeof(caps));

    const char *device_type_str = "unknown";
    uint64_t clamped_heap_bytes = 0u;
    const char *allowed_exts[VKREM_ALLOWED_DEVICE_EXTS_COUNT + 1u];
    uint32_t allowed_ext_count = 0u;

    void *vk_lib = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (vk_lib) {
        PFN_vkGetInstanceProcAddr gipa =
            (PFN_vkGetInstanceProcAddr)dlsym(vk_lib, "vkGetInstanceProcAddr");
        if (gipa) {
            caps.has_vulkan_loader = true;
            PFN_vkEnumerateInstanceVersion fnEnumVer =
                (PFN_vkEnumerateInstanceVersion)gipa(VK_NULL_HANDLE, "vkEnumerateInstanceVersion");
            uint32_t inst_ver = VK_API_VERSION_1_0;
            if (fnEnumVer) (void)fnEnumVer(&inst_ver);
            caps.instance_api_version = inst_ver;

            PFN_vkCreateInstance fnCreateInst =
                (PFN_vkCreateInstance)gipa(VK_NULL_HANDLE, "vkCreateInstance");
            if (fnCreateInst) {
                VkApplicationInfo app = {
                    .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
                    .pApplicationName = "OrchestellaVkProbe",
                    .applicationVersion = VK_MAKE_VERSION(1, 0, 0),
                    .pEngineName = "OrchestellaHost",
                    .engineVersion = VK_MAKE_VERSION(1, 0, 0),
                    .apiVersion = (inst_ver >= VK_API_VERSION_1_1) ? inst_ver : VK_API_VERSION_1_0,
                };
                VkInstanceCreateInfo ici = {
                    .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
                    .pApplicationInfo = &app,
                };
                VkInstance inst = VK_NULL_HANDLE;
                if (fnCreateInst(&ici, NULL, &inst) == VK_SUCCESS && inst != VK_NULL_HANDLE) {
                    PFN_vkDestroyInstance fnDestroyInst =
                        (PFN_vkDestroyInstance)gipa(inst, "vkDestroyInstance");
                    PFN_vkEnumeratePhysicalDevices fnEnumPD =
                        (PFN_vkEnumeratePhysicalDevices)gipa(inst, "vkEnumeratePhysicalDevices");
                    PFN_vkGetPhysicalDeviceProperties fnGetProps =
                        (PFN_vkGetPhysicalDeviceProperties)gipa(inst, "vkGetPhysicalDeviceProperties");
                    PFN_vkGetPhysicalDeviceFeatures fnGetFeat =
                        (PFN_vkGetPhysicalDeviceFeatures)gipa(inst, "vkGetPhysicalDeviceFeatures");
                    PFN_vkGetPhysicalDeviceFeatures2 fnGetFeat2 =
                        (PFN_vkGetPhysicalDeviceFeatures2)gipa(inst, "vkGetPhysicalDeviceFeatures2");
                    if (!fnGetFeat2) {
                        fnGetFeat2 = (PFN_vkGetPhysicalDeviceFeatures2)gipa(inst, "vkGetPhysicalDeviceFeatures2KHR");
                    }
                    PFN_vkGetPhysicalDeviceQueueFamilyProperties fnGetQF =
                        (PFN_vkGetPhysicalDeviceQueueFamilyProperties)gipa(inst, "vkGetPhysicalDeviceQueueFamilyProperties");
                    PFN_vkGetPhysicalDeviceMemoryProperties fnGetMP =
                        (PFN_vkGetPhysicalDeviceMemoryProperties)gipa(inst, "vkGetPhysicalDeviceMemoryProperties");
                    PFN_vkEnumerateDeviceExtensionProperties fnEnumDevExt =
                        (PFN_vkEnumerateDeviceExtensionProperties)gipa(inst, "vkEnumerateDeviceExtensionProperties");

                    uint32_t pd_cnt = 0u;
                    if (fnEnumPD && fnGetProps && fnEnumPD(inst, &pd_cnt, NULL) == VK_SUCCESS && pd_cnt > 0u) {
                        if (pd_cnt > 16u) pd_cnt = 16u;
                        VkPhysicalDevice pds[16];
                        memset(pds, 0, sizeof(pds));
                        VkResult pd_res = fnEnumPD(inst, &pd_cnt, pds);
                        if ((pd_res == VK_SUCCESS || pd_res == VK_INCOMPLETE) && pd_cnt > 0u) {
                            VkPhysicalDevice chosen = VK_NULL_HANDLE;
                            VkPhysicalDeviceProperties chosen_props;
                            memset(&chosen_props, 0, sizeof(chosen_props));
                            for (uint32_t i = 0u; i < pd_cnt; ++i) {
                                if (pds[i] == VK_NULL_HANDLE) continue;
                                VkPhysicalDeviceProperties p;
                                memset(&p, 0, sizeof(p));
                                fnGetProps(pds[i], &p);
                                if (chosen == VK_NULL_HANDLE ||
                                    (chosen_props.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU &&
                                     p.deviceType != VK_PHYSICAL_DEVICE_TYPE_CPU)) {
                                    chosen = pds[i];
                                    chosen_props = p;
                                }
                            }
                            if (chosen != VK_NULL_HANDLE) {
                                caps.has_physical_device = true;
                                caps.is_cpu_only = (chosen_props.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU);
                                caps.device_api_version = chosen_props.apiVersion;
                                caps.max_viewports = chosen_props.limits.maxViewports;
                                device_type_str = device_type_to_anon_str(chosen_props.deviceType);

                                uint32_t qf_cnt = 0u;
                                uint32_t smoke_qf = UINT32_MAX;
                                if (fnGetQF) {
                                    fnGetQF(chosen, &qf_cnt, NULL);
                                    if (qf_cnt > 32u) qf_cnt = 32u;
                                    VkQueueFamilyProperties qfps[32];
                                    memset(qfps, 0, sizeof(qfps));
                                    if (qf_cnt > 0u) fnGetQF(chosen, &qf_cnt, qfps);
                                    for (uint32_t i = 0u; i < qf_cnt; ++i) {
                                        if (qfps[i].queueCount == 0u) continue;
                                        bool has_g = (qfps[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) != 0u;
                                        bool has_c = (qfps[i].queueFlags & VK_QUEUE_COMPUTE_BIT) != 0u;
                                        if (has_g) {
                                            caps.has_graphics_queue = true;
                                            if (smoke_qf == UINT32_MAX) smoke_qf = i;
                                        }
                                        if (has_c) {
                                            caps.has_compute_queue = true;
                                            if (smoke_qf == UINT32_MAX) smoke_qf = i;
                                        }
                                        if (has_g && has_c) {
                                            caps.has_graphics_compute_same_family = true;
                                            smoke_qf = i;
                                        }
                                    }
                                }

                                bool ext_timeline = false;
                                bool ext_bda = false;
                                bool ext_dyn_rendering = false;
                                bool ext_sync2 = false;
                                bool ext_provoking = false;
                                bool ext_robustness2 = false;
                                bool ext_xfb = false;
                                bool ext_cbc = false;
                                bool ext_eds = false;
                                bool ext_depth_enable = false;
                                bool ext_depth_control = false;
                                bool extensions_complete = false;

                                if (fnEnumDevExt) {
                                    uint32_t ext_cnt = 0u;
                                    VkResult count_res = fnEnumDevExt(chosen, NULL, &ext_cnt, NULL);
                                    extensions_complete = count_res == VK_SUCCESS && ext_cnt == 0u;
                                    if (count_res == VK_SUCCESS && ext_cnt > 0u) {
                                        if (ext_cnt > 1024u) ext_cnt = 1024u;
                                        VkExtensionProperties *exts =
                                            (VkExtensionProperties *)calloc(ext_cnt, sizeof(*exts));
                                        if (exts) {
                                            VkResult ext_res = fnEnumDevExt(chosen, NULL, &ext_cnt, exts);
                                            extensions_complete = ext_res == VK_SUCCESS;
                                            if ((ext_res == VK_SUCCESS || ext_res == VK_INCOMPLETE) && ext_cnt > 0u) {
                                                /* Read the driver inventory independently of guest forwarding policy. */
                                                for (uint32_t j = 0u; j < ext_cnt; ++j) {
                                                    const char *name = exts[j].extensionName;
                                                    if (!strcmp(name, VK_EXT_DEPTH_CLIP_ENABLE_EXTENSION_NAME))
                                                        ext_depth_enable = true;
                                                    if (!strcmp(name, VK_EXT_DEPTH_CLIP_CONTROL_EXTENSION_NAME))
                                                        ext_depth_control = true;
                                                }
                                                for (uint32_t i = 0u; i < VKREM_ALLOWED_DEVICE_EXTS_COUNT; ++i) {
                                                    const char *allowed = VKREM_ALLOWED_DEVICE_EXTS[i];
                                                    for (uint32_t j = 0u; j < ext_cnt; ++j) {
                                                        if (strcmp(exts[j].extensionName, allowed) == 0) {
                                                            allowed_exts[allowed_ext_count++] = allowed;
                                                            if (strcmp(allowed, "VK_KHR_timeline_semaphore") == 0)
                                                                ext_timeline = true;
                                                            else if (strcmp(allowed, "VK_KHR_buffer_device_address") == 0)
                                                                ext_bda = true;
                                                            else if (strcmp(allowed, "VK_KHR_dynamic_rendering") == 0)
                                                                ext_dyn_rendering = true;
                                                            else if (strcmp(allowed, "VK_KHR_synchronization2") == 0)
                                                                ext_sync2 = true;
                                                            else if (strcmp(allowed, "VK_EXT_provoking_vertex") == 0)
                                                                ext_provoking = true;
                                                            else if (strcmp(allowed, "VK_EXT_robustness2") == 0)
                                                                ext_robustness2 = true;
                                                            else if (strcmp(allowed, "VK_EXT_transform_feedback") == 0)
                                                                ext_xfb = true;
                                                            else if (strcmp(allowed, "VK_EXT_custom_border_color") == 0)
                                                                ext_cbc = true;
                                                            else if (strcmp(allowed, "VK_EXT_extended_dynamic_state") == 0)
                                                                ext_eds = true;
                                                            break;
                                                        }
                                                    }
                                                }
                                            }
                                            free(exts);
                                        }
                                    }
                                }

                                if (extensions_complete) {
                                    if (!ext_depth_enable) caps.depth_clip_enable = UML_VK_FEATURE_NO_EXTENSION;
                                    if (!ext_depth_control) caps.depth_clip_control = UML_VK_FEATURE_NO_EXTENSION;
                                }
                                /* Query actual feature bits via vkGetPhysicalDeviceFeatures2 (never rely on ext string alone!) */
                                if (fnGetFeat2 && chosen_props.apiVersion >= VK_API_VERSION_1_1) {
                                    VkPhysicalDeviceFeatures2 f2 = {
                                        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2,
                                    };
                                    VkPhysicalDeviceVulkan12Features f12 = {
                                        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES,
                                    };
                                    VkPhysicalDeviceVulkan13Features f13 = {
                                        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES,
                                    };
                                    VkPhysicalDeviceTimelineSemaphoreFeatures f_tl = {
                                        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_TIMELINE_SEMAPHORE_FEATURES,
                                    };
                                    VkPhysicalDeviceBufferDeviceAddressFeatures f_bda = {
                                        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_BUFFER_DEVICE_ADDRESS_FEATURES,
                                    };
                                    VkPhysicalDeviceDynamicRenderingFeatures f_dr = {
                                        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DYNAMIC_RENDERING_FEATURES,
                                    };
                                    VkPhysicalDeviceSynchronization2Features f_s2 = {
                                        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SYNCHRONIZATION_2_FEATURES,
                                    };
                                    VkPhysicalDeviceProvokingVertexFeaturesEXT f_pv = {
                                        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROVOKING_VERTEX_FEATURES_EXT,
                                    };
                                    VkPhysicalDeviceRobustness2FeaturesEXT f_r2 = {
                                        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ROBUSTNESS_2_FEATURES_EXT,
                                    };
                                    VkPhysicalDeviceTransformFeedbackFeaturesEXT f_xfb = {
                                        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_TRANSFORM_FEEDBACK_FEATURES_EXT,
                                    };
                                    VkPhysicalDeviceCustomBorderColorFeaturesEXT f_cbc = {
                                        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_CUSTOM_BORDER_COLOR_FEATURES_EXT,
                                    };
                                    VkPhysicalDeviceExtendedDynamicStateFeaturesEXT f_eds = {
                                        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTENDED_DYNAMIC_STATE_FEATURES_EXT,
                                    };
                                    VkPhysicalDeviceDepthClipEnableFeaturesEXT f_depth_enable = {
                                        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_ENABLE_FEATURES_EXT,
                                    };
                                    VkPhysicalDeviceDepthClipControlFeaturesEXT f_depth_control = {
                                        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_CONTROL_FEATURES_EXT,
                                    };

                                    VkBaseOutStructure *tail = (VkBaseOutStructure *)&f2;
#define CHAIN_NODE(n) do { tail->pNext = (VkBaseOutStructure *)&(n); tail = (VkBaseOutStructure *)&(n); } while (0)
                                    bool has_v12 = (chosen_props.apiVersion >= VK_API_VERSION_1_2);
                                    bool has_v13 = (chosen_props.apiVersion >= VK_API_VERSION_1_3);
                                    if (has_v12) {
                                        CHAIN_NODE(f12);
                                    } else {
                                        if (ext_timeline) CHAIN_NODE(f_tl);
                                        if (ext_bda) CHAIN_NODE(f_bda);
                                    }
                                    if (has_v13) {
                                        CHAIN_NODE(f13);
                                    } else {
                                        if (ext_dyn_rendering) CHAIN_NODE(f_dr);
                                        if (ext_sync2) CHAIN_NODE(f_s2);
                                    }
                                    if (ext_provoking) CHAIN_NODE(f_pv);
                                    if (ext_robustness2) CHAIN_NODE(f_r2);
                                    if (ext_xfb) CHAIN_NODE(f_xfb);
                                    if (ext_cbc) CHAIN_NODE(f_cbc);
                                    if (ext_eds) CHAIN_NODE(f_eds);
                                    if (ext_depth_enable) CHAIN_NODE(f_depth_enable);
                                    if (ext_depth_control) CHAIN_NODE(f_depth_control);
#undef CHAIN_NODE

                                    fnGetFeat2(chosen, &f2);
                                    if (ext_depth_enable)
                                        caps.depth_clip_enable = feature_support(f_depth_enable.depthClipEnable);
                                    if (ext_depth_control)
                                        caps.depth_clip_control = feature_support(f_depth_control.depthClipControl);
                                    caps.shader_tessellation_and_geometry_point_size =
                                        feature_support(f2.features.shaderTessellationAndGeometryPointSize);
                                    caps.has_geometry_shader = (f2.features.geometryShader == VK_TRUE);
                                    caps.has_tessellation_shader = (f2.features.tessellationShader == VK_TRUE);
                                    caps.has_multi_viewport = (f2.features.multiViewport == VK_TRUE);
                                    caps.has_independent_blend = (f2.features.independentBlend == VK_TRUE);
                                    caps.has_fragment_stores_and_atomics = (f2.features.fragmentStoresAndAtomics == VK_TRUE);

                                    if (has_v12) {
                                        caps.has_timeline_semaphore = (f12.timelineSemaphore == VK_TRUE);
                                        caps.has_buffer_device_address = (f12.bufferDeviceAddress == VK_TRUE);
                                    } else {
                                        caps.has_timeline_semaphore = (ext_timeline && f_tl.timelineSemaphore == VK_TRUE);
                                        caps.has_buffer_device_address = (ext_bda && f_bda.bufferDeviceAddress == VK_TRUE);
                                    }
                                    if (has_v13) {
                                        caps.has_dynamic_rendering = (f13.dynamicRendering == VK_TRUE);
                                        caps.has_synchronization2 = (f13.synchronization2 == VK_TRUE);
                                    } else {
                                        caps.has_dynamic_rendering = (ext_dyn_rendering && f_dr.dynamicRendering == VK_TRUE);
                                        caps.has_synchronization2 = (ext_sync2 && f_s2.synchronization2 == VK_TRUE);
                                    }
                                    caps.has_provoking_vertex = (ext_provoking && f_pv.provokingVertexLast == VK_TRUE);
                                    caps.has_robustness2 = (ext_robustness2 &&
                                        (f_r2.robustBufferAccess2 == VK_TRUE ||
                                         f_r2.robustImageAccess2 == VK_TRUE ||
                                         f_r2.nullDescriptor == VK_TRUE));
                                    caps.has_transform_feedback = (ext_xfb && f_xfb.transformFeedback == VK_TRUE);
                                    caps.has_custom_border_color = (ext_cbc && f_cbc.customBorderColors == VK_TRUE);
                                    caps.has_extended_dynamic_state = (ext_eds && f_eds.extendedDynamicState == VK_TRUE);
                                } else if (fnGetFeat) {
                                    VkPhysicalDeviceFeatures f;
                                    memset(&f, 0, sizeof(f));
                                    fnGetFeat(chosen, &f);
                                    caps.shader_tessellation_and_geometry_point_size =
                                        feature_support(f.shaderTessellationAndGeometryPointSize);
                                    caps.has_geometry_shader = (f.geometryShader == VK_TRUE);
                                    caps.has_tessellation_shader = (f.tessellationShader == VK_TRUE);
                                    caps.has_multi_viewport = (f.multiViewport == VK_TRUE);
                                    caps.has_independent_blend = (f.independentBlend == VK_TRUE);
                                    caps.has_fragment_stores_and_atomics = (f.fragmentStoresAndAtomics == VK_TRUE);
                                }

                                VkPhysicalDeviceMemoryProperties mp;
                                memset(&mp, 0, sizeof(mp));
                                if (fnGetMP) {
                                    fnGetMP(chosen, &mp);
                                    uint64_t max_heap = 0u;
                                    for (uint32_t i = 0u; i < mp.memoryHeapCount; ++i) {
                                        if (mp.memoryHeaps[i].size > max_heap) {
                                            max_heap = mp.memoryHeaps[i].size;
                                        }
                                    }
                                    clamped_heap_bytes = (quota_bytes > 0u && max_heap > quota_bytes)
                                                             ? quota_bytes
                                                             : max_heap;
                                }

                                if (!caps.is_cpu_only && smoke_qf != UINT32_MAX && mp.memoryTypeCount > 0u) {
                                    caps.map_memory_smoke_ok = run_device_map_smoke(gipa, inst, chosen, smoke_qf, &mp);
                                }
                            }
                        }
                    }
                    if (fnDestroyInst) fnDestroyInst(inst, NULL);
                }
            }
        }
        dlclose(vk_lib);
    }

    UmlVkProbeClassification cls;
    uml_vk_probe_classify(&caps, &cls);

    size_t jcap = 16384u;
    char *json = (char *)malloc(jcap);
    if (!json) return 1;

    char inst_ver_str[32];
    char dev_ver_str[32];
    snprintf(inst_ver_str, sizeof(inst_ver_str), "%u.%u.%u",
             VK_API_VERSION_MAJOR(caps.instance_api_version),
             VK_API_VERSION_MINOR(caps.instance_api_version),
             VK_API_VERSION_PATCH(caps.instance_api_version));
    snprintf(dev_ver_str, sizeof(dev_ver_str), "%u.%u.%u",
             VK_API_VERSION_MAJOR(caps.device_api_version),
             VK_API_VERSION_MINOR(caps.device_api_version),
             VK_API_VERSION_PATCH(caps.device_api_version));

    size_t pos = 0u;
#define JAPPEND(...) do { \
    if (pos + 1u < jcap) { \
        size_t _rem = jcap - pos; \
        int _w = snprintf(json + pos, _rem, __VA_ARGS__); \
        if (_w > 0) { \
            size_t _add = (size_t)_w; \
            pos = (_add >= _rem) ? (jcap - 1u) : (pos + _add); \
        } \
    } \
} while (0)

    JAPPEND("{\n");
    JAPPEND("  \"schemaVersion\": 1,\n");
    JAPPEND("  \"available\": %s,\n", cls.available ? "true" : "false");
    JAPPEND("  \"tier\": \"%s\",\n", cls.tier);
    JAPPEND("  \"reason\": \"%s\",\n", cls.reason);
    JAPPEND("  \"deviceType\": \"%s\",\n", device_type_str);
    JAPPEND("  \"instanceApiVersion\": \"%s\",\n", inst_ver_str);
    JAPPEND("  \"deviceApiVersion\": \"%s\",\n", dev_ver_str);
    JAPPEND("  \"quotaBytes\": %llu,\n", (unsigned long long)quota_bytes);
    JAPPEND("  \"clampedHeapBytes\": %llu,\n", (unsigned long long)clamped_heap_bytes);
    JAPPEND("  \"graphicsQueue\": %s,\n", caps.has_graphics_queue ? "true" : "false");
    JAPPEND("  \"computeQueue\": %s,\n", caps.has_compute_queue ? "true" : "false");
    JAPPEND("  \"graphicsComputeSameFamily\": %s,\n", caps.has_graphics_compute_same_family ? "true" : "false");
    JAPPEND("  \"multiViewport\": %s,\n", caps.has_multi_viewport ? "true" : "false");
    JAPPEND("  \"depthClipEnable\": %s,\n", feature_json(caps.depth_clip_enable));
    JAPPEND("  \"depthClipControl\": %s,\n", feature_json(caps.depth_clip_control));
    JAPPEND("  \"shaderTessellationAndGeometryPointSize\": %s,\n",
            feature_json(caps.shader_tessellation_and_geometry_point_size));
    JAPPEND("  \"maxViewports\": %u,\n", caps.max_viewports);
    JAPPEND("  \"mapMemorySmokeOk\": %s,\n", caps.map_memory_smoke_ok ? "true" : "false");
    JAPPEND("  \"allowedExtensionCount\": %u,\n", allowed_ext_count);
    JAPPEND("  \"allowedExtensions\": [");
    for (uint32_t i = 0u; i < allowed_ext_count; ++i) {
        JAPPEND("%s\"%s\"", (i > 0u) ? ", " : "", allowed_exts[i]);
    }
    JAPPEND("],\n");
    JAPPEND("  \"missingCapabilities\": [");
    for (uint32_t i = 0u; i < cls.missing_count; ++i) {
        JAPPEND("%s\"%s\"", (i > 0u) ? ", " : "", cls.missing[i]);
    }
    JAPPEND("]\n");
    JAPPEND("}\n");
#undef JAPPEND

    bool ok = write_text_atomic(probe_out_path, json, pos);
    free(json);
    return ok ? 0 : 1;
}
