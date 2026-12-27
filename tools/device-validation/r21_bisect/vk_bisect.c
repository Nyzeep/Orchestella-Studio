/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Standalone R21 blue-block bisection runner for Vulkan 1.1+.
 *
 * Loads the EXACT same SPIR-V bytes from --spv-dir on BOTH:
 *   - Android host native Adreno Vulkan (libvulkan.so)
 *   - Linux ARM64 guest forwarded Vulkan (libvulkan_orchestella.so -> uml_vk_host)
 *   - Linux x86_64 Lavapipe (offline self-test)
 *
 * Renders each case into a no-blend VK_FORMAT_R32G32B32A32_SFLOAT attachment
 * (cleared to sentinel 1,0,1,1), copies to a host-visible buffer, validates
 * exact pixels and classifies ArrayStride 4 vs std140 stride-16 behavior. */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <math.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <vulkan/vulkan.h>

#if defined(__ANDROID__)
#define DEFAULT_VK_LOADER "libvulkan.so"
#else
#define DEFAULT_VK_LOADER "libvulkan.so.1"
#endif

#define FB_W 64u
#define FB_H 64u
#define UBO_FLOATS 40u
#define UBO_BYTES (UBO_FLOATS * sizeof(float))

static const float kNiriDraw0FsUbo[UBO_FLOATS] = {
    1.0f, 1.0f,
    0.0f, 0.0f, 0.0f, 80.0f / 255.0f,
    346.0f / 27.0f,
    1370.0f, 0.0f, 0.0f, 0.0f, 53.0f, 0.0f, -39.0f, 692.0f, 1.0f,
    1292.0f, 706.0f,
    0.0f, 0.0f, 0.0f, 0.0f,
    1370.0f, 0.0f, 0.0f, 0.0f, 53.0f, 0.0f, -46.0f, 692.0f, 1.0f,
    1278.0f, 692.0f,
    0.0f, 0.0f, 0.0f, 0.0f,
    0.0f, 0.0f, 0.0f
};

typedef enum {
    BIND_NONE = 0,
    BIND_SET = 1,
    BIND_PUSH = 2
} BindMode;

typedef enum {
    EXP_CONST = 0,
    EXP_INTERP,
    EXP_CANARY_0_3,
    EXP_CANARY_2_5,
    EXP_CANARY_DYN,
    EXP_NIRI_COLOR,
    EXP_MATH_CONST,
    EXP_MATH_NIRI,
    EXP_MATH_NIRI_EXACT
} ExpectMode;

typedef struct {
    const char *name;
    const char *fs_file;
    BindMode bind;
    ExpectMode expect;
    bool req_scalar;
    bool use_niri_ubo;
    bool optional;
} CaseSpec;

static const CaseSpec kCases[] = {
    {"s0_const",                        "s0_const_fs.spv",                        BIND_NONE, EXP_CONST,      false, false, false},
    {"s1_interp",                       "s1_interp_fs.spv",                       BIND_NONE, EXP_INTERP,     false, false, false},
    {"s2a_ubo_std140_vec4",             "s2a_ubo_std140_vec4_fs.spv",             BIND_SET,  EXP_CANARY_0_3, false, false, false},
    {"s2b_ubo_scalar_u32_static",       "s2b_ubo_scalar_u32_static_fs.spv",       BIND_SET,  EXP_CANARY_2_5, true,  false, false},
    {"s2c_ubo_scalar_u32_bitcast_idx",  "s2c_ubo_scalar_u32_bitcast_idx_fs.spv",  BIND_SET,  EXP_CANARY_2_5, true,  false, false},
    {"s2d_ubo_scalar_u32_dynamic",      "s2d_ubo_scalar_u32_dynamic_fs.spv",      BIND_SET,  EXP_CANARY_DYN, true,  false, false},
    {"s2e_ubo_scalar_u32_nostructarr",  "s2e_ubo_scalar_u32_nostructarr_fs.spv",  BIND_SET,  EXP_CANARY_2_5, true,  false, false},
    {"s2f_ubo_scalar_f32_static",       "s2f_ubo_scalar_f32_static_fs.spv",       BIND_SET,  EXP_CANARY_2_5, true,  false, false},
    {"s2g_ubo_std140_uvec4_packed",     "s2g_ubo_std140_uvec4_packed_fs.spv",     BIND_SET,  EXP_CANARY_2_5, false, false, false},
    {"s2h_ubo_scalar_u32_niri_const",   "s2h_ubo_scalar_u32_niri_const_fs.spv",   BIND_SET,  EXP_NIRI_COLOR, true,  true,  false},
    {"s2i_ubo_scalar_u32_pushdesc",     "s2i_ubo_scalar_u32_pushdesc_fs.spv",     BIND_PUSH, EXP_CANARY_2_5, true,  false, false},
    {"s3a_math_const",                  "s3a_math_const_fs.spv",                  BIND_NONE, EXP_MATH_CONST, false, false, false},
    {"s3b_math_std140_uvec4",           "s3b_math_std140_uvec4_fs.spv",           BIND_SET,  EXP_MATH_NIRI,  false, true,  false},
    {"s3c_niri_exact_fs",               "niri_exact_fs.spv",                      BIND_SET,  EXP_MATH_NIRI_EXACT, true, true, true},
};

static uint64_t fnv1a64(const void *data, size_t n) {
    const uint8_t *p = (const uint8_t *)data;
    uint64_t h = ((uint64_t)0xcbf29ce4u << 32) | 0x84222325u;
    for (size_t i = 0; i < n; ++i) {
        h = (h ^ p[i]) * UINT64_C(0x100000001b3);
    }
    return h;
}

static uint8_t *read_file(const char *dir, const char *name, size_t *out_len) {
    size_t cap = strlen(dir) + strlen(name) + 2;
    char *path = malloc(cap);
    if (!path) return NULL;
    snprintf(path, cap, "%s/%s", dir, name);
    FILE *f = fopen(path, "rb");
    free(path);
    if (!f) return NULL;
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (sz <= 0 || sz > 4 * 1024 * 1024 || (sz % 4) != 0) {
        fclose(f);
        return NULL;
    }
    uint8_t *buf = malloc((size_t)sz);
    if (!buf || fread(buf, 1, (size_t)sz, f) != (size_t)sz) {
        free(buf);
        fclose(f);
        return NULL;
    }
    fclose(f);
    *out_len = (size_t)sz;
    return buf;
}

static double cpu_erf_approx(double x) {
    double a = fabs(x);
    double b = 1.0 + (0.278393 + (0.230389 + 0.078108 * a * a) * a) * a;
    double b2 = b * b;
    double s = x > 0.0 ? 1.0 : (x < 0.0 ? -1.0 : 0.0);
    return s - s / (b2 * b2);
}

static void cpu_shadow_pixel(double uvx, double uvy, float out[4]) {
    double px = 1370.0 * uvx - 39.0;
    double py = 53.0 * uvy + 692.0;
    double half_gx = 646.0, half_gy = 353.0;
    double lx = px - half_gx, ly = py - half_gy;
    double sigma = 12.814814567565918;
    double low = ly - half_gy;
    double start = fmin(fmax(-3.0 * sigma, low), py);
    double end = fmin(fmax(3.0 * sigma, low), py);
    double step = (end - start) * 0.25;
    double dx = (1.0 / sqrt(2.0)) / sigma;
    double norm = sqrt(2.0 * 3.14159265358979) * sigma;
    double sum = 0.0;
    for (int i = 0; i < 4; ++i) {
        double y = start + ((double)i + 0.5) * step;
        double r = fmax(0.0, half_gx);
        double fx = 0.5 * (0.5 * (1.0 + cpu_erf_approx((lx + r) * dx))
                         - 0.5 * (1.0 + cpu_erf_approx((lx - r) * dx)));
        double fy = exp(-(y * y) / (2.0 * sigma * sigma)) / norm;
        sum += fx * fy;
    }
    double alpha = (80.0 / 255.0) * step * sum;
    double mask = (px >= 0.0 && py >= 0.0 && px <= 1278.0 && py <= 692.0) ? 0.0 : 1.0;
    out[0] = 0.0f;
    out[1] = 0.0f;
    out[2] = 0.0f;
    out[3] = (float)(alpha * mask);
}

static uint32_t find_mem_type(const VkPhysicalDeviceMemoryProperties *mp, uint32_t bits, VkMemoryPropertyFlags req) {
    for (uint32_t i = 0; i < mp->memoryTypeCount; ++i) {
        if ((bits & (1u << i)) && (mp->memoryTypes[i].propertyFlags & req) == req) {
            return i;
        }
    }
    return UINT32_MAX;
}

static bool has_ext(const VkExtensionProperties *exts, uint32_t n, const char *name) {
    for (uint32_t i = 0; i < n; ++i) {
        if (strcmp(exts[i].extensionName, name) == 0) return true;
    }
    return false;
}

static void json_escape(FILE *out, const char *s) {
    fputc('"', out);
    for (; s && *s; ++s) {
        if (*s == '"' || *s == '\\') {
            fputc('\\', out);
            fputc(*s, out);
        } else if ((unsigned char)*s < 0x20) {
            fprintf(out, "\\u%04x", (unsigned char)*s);
        } else {
            fputc(*s, out);
        }
    }
    fputc('"', out);
}

static bool close_eq(float a, float b, float eps) {
    return isfinite(a) && fabsf(a - b) <= eps;
}

static void check_case_pixels(const CaseSpec *spec, const float *pixels, FILE *out) {
    uint32_t total = FB_W * FB_H;
    uint32_t finite_cnt = 0, mismatches = 0, stride16_hits = 0, blue_zero_alpha = 0;
    float first_bad[4] = {0}, center[4] = {0}, right[4] = {0};
    bool has_bad = false;
    int bad_x = -1, bad_y = -1;

    memcpy(center, pixels + ((FB_H / 2) * FB_W + (FB_W / 4)) * 4, sizeof(center));
    memcpy(right, pixels + ((FB_H / 2) * FB_W + (3 * FB_W / 4)) * 4, sizeof(right));

    for (uint32_t y = 0; y < FB_H; ++y) {
        for (uint32_t x = 0; x < FB_W; ++x) {
            const float *p = pixels + (y * FB_W + x) * 4;
            bool fin = isfinite(p[0]) && isfinite(p[1]) && isfinite(p[2]) && isfinite(p[3]);
            if (fin) finite_cnt++;
            if (fin && p[0] == 0.0f && p[1] == 0.0f && p[2] >= 1.0f && p[3] == 0.0f) {
                blue_zero_alpha++;
            }
            double uvx = ((double)x + 0.5) / (double)FB_W;
            double uvy = ((double)y + 0.5) / (double)FB_H;
            float expv[4] = {0};
            float eps = 1e-4f;
            switch (spec->expect) {
            case EXP_CONST:
                expv[0] = 0.125f; expv[1] = 0.25f; expv[2] = 0.5f; expv[3] = 0.75f;
                break;
            case EXP_INTERP:
                expv[0] = (float)uvx; expv[1] = (float)uvy; expv[2] = (float)(1.0 - uvx); expv[3] = 1.0f;
                eps = 1e-3f;
                break;
            case EXP_CANARY_0_3:
                expv[0] = 1.0f; expv[1] = 2.0f; expv[2] = 3.0f; expv[3] = 4.0f;
                break;
            case EXP_CANARY_2_5:
                expv[0] = 3.0f; expv[1] = 4.0f; expv[2] = 5.0f; expv[3] = 6.0f;
                if (close_eq(p[0], 9.0f, 1e-3f) && close_eq(p[1], 13.0f, 1e-3f) &&
                    close_eq(p[2], 17.0f, 1e-3f) && close_eq(p[3], 21.0f, 1e-3f)) {
                    stride16_hits++;
                }
                break;
            case EXP_CANARY_DYN:
                if (uvx >= 0.5) {
                    expv[0] = 7.0f; expv[1] = 8.0f; expv[2] = 9.0f; expv[3] = 10.0f;
                    if (close_eq(p[0], 25.0f, 1e-3f) && close_eq(p[1], 29.0f, 1e-3f) &&
                        close_eq(p[2], 33.0f, 1e-3f) && close_eq(p[3], 37.0f, 1e-3f)) {
                        stride16_hits++;
                    }
                } else {
                    expv[0] = 3.0f; expv[1] = 4.0f; expv[2] = 5.0f; expv[3] = 6.0f;
                    if (close_eq(p[0], 9.0f, 1e-3f) && close_eq(p[1], 13.0f, 1e-3f) &&
                        close_eq(p[2], 17.0f, 1e-3f) && close_eq(p[3], 21.0f, 1e-3f)) {
                        stride16_hits++;
                    }
                }
                break;
            case EXP_NIRI_COLOR:
                expv[0] = 0.0f; expv[1] = 0.0f; expv[2] = 0.0f; expv[3] = 80.0f / 255.0f;
                if (close_eq(p[0], 0.0f, 1e-3f) && close_eq(p[1], 0.0f, 1e-3f) &&
                    close_eq(p[2], 1292.0f, 1e-2f) && close_eq(p[3], 0.0f, 1e-3f)) {
                    stride16_hits++;
                }
                break;
            case EXP_MATH_CONST:
            case EXP_MATH_NIRI:
                cpu_shadow_pixel(uvx, uvy, expv);
                eps = 2e-4f;
                break;
            case EXP_MATH_NIRI_EXACT:
                /* Exact niri_exact_fs.spv uses Phi(b) - Phi(a) without the extra 0.5 factor
                 * present in the synthetic s3a/s3b helper (2x alpha, zero RGB). */
                cpu_shadow_pixel(uvx, uvy, expv);
                expv[3] *= 2.0f;
                eps = 2e-4f;
                break;
            }
            bool ok = close_eq(p[0], expv[0], eps) && close_eq(p[1], expv[1], eps) &&
                      close_eq(p[2], expv[2], eps) && close_eq(p[3], expv[3], eps);
            if (!ok) {
                mismatches++;
                if (!has_bad) {
                    has_bad = true;
                    bad_x = (int)x;
                    bad_y = (int)y;
                    memcpy(first_bad, p, sizeof(first_bad));
                }
            }
        }
    }
    const char *verdict = (mismatches == 0 && finite_cnt == total) ? "pass"
                        : (stride16_hits == total ? "fail_stride16" : "fail");
    fprintf(out,
            ",\"status\":\"%s\",\"pixels\":%u,\"finite\":%u,\"mismatches\":%u,"
            "\"stride16Hits\":%u,\"blueZeroAlpha\":%u,"
            "\"sampleLeft\":[%.6g,%.6g,%.6g,%.6g],\"sampleRight\":[%.6g,%.6g,%.6g,%.6g],"
            "\"firstBadXY\":[%d,%d],\"firstBad\":[%.6g,%.6g,%.6g,%.6g]}",
            verdict, total, finite_cnt, mismatches, stride16_hits, blue_zero_alpha,
            center[0], center[1], center[2], center[3],
            right[0], right[1], right[2], right[3],
            bad_x, bad_y, first_bad[0], first_bad[1], first_bad[2], first_bad[3]);
}

int main(int argc, char **argv) {
    const char *spv_dir = NULL;
    const char *out_path = NULL;
    bool require_scalar = false;
    bool allow_cpu = false;
    for (int i = 1; i < argc; ++i) {
        if (!strcmp(argv[i], "--spv-dir") && i + 1 < argc) spv_dir = argv[++i];
        else if (!strcmp(argv[i], "--out") && i + 1 < argc) out_path = argv[++i];
        else if (!strcmp(argv[i], "--require-scalar")) require_scalar = true;
        else if (!strcmp(argv[i], "--allow-cpu")) allow_cpu = true;
        else {
            fprintf(stderr, "usage: %s --spv-dir DIR [--out FILE] [--require-scalar] [--allow-cpu]\n", argv[0]);
            return 2;
        }
    }
    if (!spv_dir) {
        fprintf(stderr, "missing --spv-dir\n");
        return 2;
    }
    FILE *out = out_path ? fopen(out_path, "wb") : stdout;
    if (!out) {
        fprintf(stderr, "cannot open output file\n");
        return 2;
    }

    void *lib = dlopen(DEFAULT_VK_LOADER, RTLD_NOW | RTLD_LOCAL);
    if (!lib) {
        fprintf(stderr, "dlopen(%s) failed: %s\n", DEFAULT_VK_LOADER, dlerror());
        return 3;
    }
    PFN_vkGetInstanceProcAddr gipa = (PFN_vkGetInstanceProcAddr)dlsym(lib, "vkGetInstanceProcAddr");
    if (!gipa) return 3;
    PFN_vkCreateInstance pCreateInstance = (PFN_vkCreateInstance)gipa(VK_NULL_HANDLE, "vkCreateInstance");
    if (!pCreateInstance) return 3;

    VkApplicationInfo app = {
        .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
        .pApplicationName = "orchestella-r21-bisect",
        .apiVersion = VK_API_VERSION_1_1,
    };
    VkInstanceCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
        .pApplicationInfo = &app,
    };
    VkInstance inst = VK_NULL_HANDLE;
    if (pCreateInstance(&ici, NULL, &inst) != VK_SUCCESS) {
        fprintf(stderr, "vkCreateInstance failed\n");
        return 4;
    }
#define LOAD_I(n) PFN_##n p_##n = (PFN_##n)gipa(inst, #n)
    LOAD_I(vkDestroyInstance);
    LOAD_I(vkEnumeratePhysicalDevices);
    LOAD_I(vkGetPhysicalDeviceProperties);
    LOAD_I(vkGetPhysicalDeviceQueueFamilyProperties);
    LOAD_I(vkGetPhysicalDeviceMemoryProperties);
    LOAD_I(vkEnumerateDeviceExtensionProperties);
    LOAD_I(vkGetPhysicalDeviceFeatures2);
    LOAD_I(vkCreateDevice);
    LOAD_I(vkGetDeviceProcAddr);
#undef LOAD_I

    uint32_t pd_cnt = 0;
    p_vkEnumeratePhysicalDevices(inst, &pd_cnt, NULL);
    if (pd_cnt == 0 || pd_cnt > 16) {
        fprintf(stderr, "no physical devices\n");
        return 4;
    }
    VkPhysicalDevice pds[16];
    p_vkEnumeratePhysicalDevices(inst, &pd_cnt, pds);
    VkPhysicalDevice pd = VK_NULL_HANDLE;
    VkPhysicalDeviceProperties props;
    for (uint32_t i = 0; i < pd_cnt; ++i) {
        VkPhysicalDeviceProperties cand;
        p_vkGetPhysicalDeviceProperties(pds[i], &cand);
        if (cand.deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU ||
            cand.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU ||
            (allow_cpu && cand.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU)) {
            pd = pds[i];
            props = cand;
            if (cand.deviceType != VK_PHYSICAL_DEVICE_TYPE_CPU) break;
        }
    }
    if (pd == VK_NULL_HANDLE) {
        fprintf(stderr, "no matching physical device (use --allow-cpu for Lavapipe)\n");
        return 5;
    }

    uint32_t qf_cnt = 0;
    p_vkGetPhysicalDeviceQueueFamilyProperties(pd, &qf_cnt, NULL);
    VkQueueFamilyProperties qfs[16];
    if (qf_cnt > 16) qf_cnt = 16;
    p_vkGetPhysicalDeviceQueueFamilyProperties(pd, &qf_cnt, qfs);
    uint32_t qf = UINT32_MAX;
    for (uint32_t i = 0; i < qf_cnt; ++i) {
        if (qfs[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) { qf = i; break; }
    }
    if (qf == UINT32_MAX) return 5;

    uint32_t ext_cnt = 0;
    p_vkEnumerateDeviceExtensionProperties(pd, NULL, &ext_cnt, NULL);
    VkExtensionProperties *exts = ext_cnt ? calloc(ext_cnt, sizeof(*exts)) : NULL;
    if (ext_cnt) p_vkEnumerateDeviceExtensionProperties(pd, NULL, &ext_cnt, exts);
    bool have_scalar_ext = has_ext(exts, ext_cnt, VK_EXT_SCALAR_BLOCK_LAYOUT_EXTENSION_NAME);
    bool have_std_ext = has_ext(exts, ext_cnt, VK_KHR_UNIFORM_BUFFER_STANDARD_LAYOUT_EXTENSION_NAME);
    bool have_push_ext = has_ext(exts, ext_cnt, VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME);
    free(exts);

    VkPhysicalDeviceScalarBlockLayoutFeaturesEXT scalar_feat = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SCALAR_BLOCK_LAYOUT_FEATURES_EXT,
    };
    VkPhysicalDeviceUniformBufferStandardLayoutFeaturesKHR std_feat = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_UNIFORM_BUFFER_STANDARD_LAYOUT_FEATURES_KHR,
        .pNext = &scalar_feat,
    };
    VkPhysicalDeviceFeatures2 f2 = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2,
        .pNext = have_std_ext ? (void *)&std_feat : (have_scalar_ext ? (void *)&scalar_feat : NULL),
    };
    if (!have_scalar_ext) std_feat.pNext = NULL;
    if (p_vkGetPhysicalDeviceFeatures2) {
        p_vkGetPhysicalDeviceFeatures2(pd, &f2);
    }
    bool scalar_on = have_scalar_ext && scalar_feat.scalarBlockLayout == VK_TRUE;
    bool std_on = have_std_ext && std_feat.uniformBufferStandardLayout == VK_TRUE;
    if (require_scalar && !scalar_on) {
        fprintf(stderr, "device lacks VK_EXT_scalar_block_layout feature\n");
        return 6;
    }

    const char *en_exts[3];
    uint32_t en_cnt = 0;
    void *dci_pnext = NULL;
    VkPhysicalDeviceScalarBlockLayoutFeaturesEXT en_scalar = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SCALAR_BLOCK_LAYOUT_FEATURES_EXT,
        .scalarBlockLayout = VK_TRUE,
    };
    VkPhysicalDeviceUniformBufferStandardLayoutFeaturesKHR en_std = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_UNIFORM_BUFFER_STANDARD_LAYOUT_FEATURES_KHR,
        .uniformBufferStandardLayout = VK_TRUE,
    };
    if (scalar_on) {
        en_exts[en_cnt++] = VK_EXT_SCALAR_BLOCK_LAYOUT_EXTENSION_NAME;
        en_scalar.pNext = dci_pnext;
        dci_pnext = &en_scalar;
    }
    if (std_on) {
        en_exts[en_cnt++] = VK_KHR_UNIFORM_BUFFER_STANDARD_LAYOUT_EXTENSION_NAME;
        en_std.pNext = dci_pnext;
        dci_pnext = &en_std;
    }
    if (have_push_ext) {
        en_exts[en_cnt++] = VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME;
    }
    float prio = 1.0f;
    VkDeviceQueueCreateInfo qci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = qf,
        .queueCount = 1,
        .pQueuePriorities = &prio,
    };
    VkPhysicalDeviceFeatures en_feat = {0};
    en_feat.robustBufferAccess = f2.features.robustBufferAccess;
    VkDeviceCreateInfo dci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .pNext = dci_pnext,
        .queueCreateInfoCount = 1,
        .pQueueCreateInfos = &qci,
        .enabledExtensionCount = en_cnt,
        .ppEnabledExtensionNames = en_cnt ? en_exts : NULL,
        .pEnabledFeatures = &en_feat,
    };
    VkDevice dev = VK_NULL_HANDLE;
    VkResult vr = p_vkCreateDevice(pd, &dci, NULL, &dev);
    if (vr != VK_SUCCESS) {
        fprintf(stderr, "vkCreateDevice failed: %d\n", vr);
        return 6;
    }
#define LOAD_D(n) PFN_##n d_##n = (PFN_##n)p_vkGetDeviceProcAddr(dev, #n)
    LOAD_D(vkDestroyDevice);
    LOAD_D(vkGetDeviceQueue);
    LOAD_D(vkDeviceWaitIdle);
    LOAD_D(vkCreateImage);
    LOAD_D(vkDestroyImage);
    LOAD_D(vkGetImageMemoryRequirements);
    LOAD_D(vkBindImageMemory);
    LOAD_D(vkCreateImageView);
    LOAD_D(vkDestroyImageView);
    LOAD_D(vkCreateBuffer);
    LOAD_D(vkDestroyBuffer);
    LOAD_D(vkGetBufferMemoryRequirements);
    LOAD_D(vkBindBufferMemory);
    LOAD_D(vkAllocateMemory);
    LOAD_D(vkFreeMemory);
    LOAD_D(vkMapMemory);
    LOAD_D(vkUnmapMemory);
    LOAD_D(vkFlushMappedMemoryRanges);
    LOAD_D(vkInvalidateMappedMemoryRanges);
    LOAD_D(vkCreateShaderModule);
    LOAD_D(vkDestroyShaderModule);
    LOAD_D(vkCreateRenderPass);
    LOAD_D(vkDestroyRenderPass);
    LOAD_D(vkCreateFramebuffer);
    LOAD_D(vkDestroyFramebuffer);
    LOAD_D(vkCreateDescriptorSetLayout);
    LOAD_D(vkDestroyDescriptorSetLayout);
    LOAD_D(vkCreateDescriptorPool);
    LOAD_D(vkDestroyDescriptorPool);
    LOAD_D(vkAllocateDescriptorSets);
    LOAD_D(vkUpdateDescriptorSets);
    LOAD_D(vkCreatePipelineLayout);
    LOAD_D(vkDestroyPipelineLayout);
    LOAD_D(vkCreateGraphicsPipelines);
    LOAD_D(vkDestroyPipeline);
    LOAD_D(vkCreateCommandPool);
    LOAD_D(vkDestroyCommandPool);
    LOAD_D(vkAllocateCommandBuffers);
    LOAD_D(vkResetCommandBuffer);
    LOAD_D(vkBeginCommandBuffer);
    LOAD_D(vkEndCommandBuffer);
    LOAD_D(vkCmdBeginRenderPass);
    LOAD_D(vkCmdEndRenderPass);
    LOAD_D(vkCmdBindPipeline);
    LOAD_D(vkCmdBindDescriptorSets);
    LOAD_D(vkCmdDraw);
    LOAD_D(vkCmdPipelineBarrier);
    LOAD_D(vkCmdCopyImageToBuffer);
    LOAD_D(vkQueueSubmit);
    LOAD_D(vkQueueWaitIdle);
#undef LOAD_D
    PFN_vkCmdPushDescriptorSetKHR d_vkCmdPushDescriptorSetKHR =
        have_push_ext ? (PFN_vkCmdPushDescriptorSetKHR)p_vkGetDeviceProcAddr(dev, "vkCmdPushDescriptorSetKHR") : NULL;

    VkQueue queue = VK_NULL_HANDLE;
    d_vkGetDeviceQueue(dev, qf, 0, &queue);
    VkPhysicalDeviceMemoryProperties mp;
    p_vkGetPhysicalDeviceMemoryProperties(pd, &mp);

    fprintf(out, "{\"type\":\"device\",\"deviceName\":");
    json_escape(out, props.deviceName);
    fprintf(out, ",\"deviceType\":%u,\"vendorID\":%u,\"deviceID\":%u,"
                 "\"apiVersion\":\"%u.%u.%u\",\"driverVersion\":%u,"
                 "\"scalarExt\":%s,\"scalarEnabled\":%s,"
                 "\"stdLayoutExt\":%s,\"stdLayoutEnabled\":%s,"
                 "\"pushDescEnabled\":%s,\"robustBufferAccess\":%s,"
                 "\"minUniformBufferOffsetAlignment\":%llu}\n",
            props.deviceType, props.vendorID, props.deviceID,
            VK_VERSION_MAJOR(props.apiVersion), VK_VERSION_MINOR(props.apiVersion), VK_VERSION_PATCH(props.apiVersion),
            props.driverVersion,
            have_scalar_ext ? "true" : "false", scalar_on ? "true" : "false",
            have_std_ext ? "true" : "false", std_on ? "true" : "false",
            d_vkCmdPushDescriptorSetKHR ? "true" : "false",
            en_feat.robustBufferAccess ? "true" : "false",
            (unsigned long long)props.limits.minUniformBufferOffsetAlignment);

    size_t vs_len = 0;
    uint8_t *vs_bin = read_file(spv_dir, "quad_vs.spv", &vs_len);
    if (!vs_bin) {
        fprintf(stderr, "missing quad_vs.spv in %s\n", spv_dir);
        return 7;
    }
    VkShaderModuleCreateInfo vsci = {
        .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize = vs_len,
        .pCode = (const uint32_t *)vs_bin,
    };
    VkShaderModule vs_mod = VK_NULL_HANDLE;
    vr = d_vkCreateShaderModule(dev, &vsci, NULL, &vs_mod);
    uint64_t vs_hash = fnv1a64(vs_bin, vs_len);
    free(vs_bin);
    if (vr != VK_SUCCESS) return 7;

    /* Color attachment: RGBA32F, no blend, optimal tiling */
    VkImageCreateInfo imci = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
        .imageType = VK_IMAGE_TYPE_2D,
        .format = VK_FORMAT_R32G32B32A32_SFLOAT,
        .extent = {FB_W, FB_H, 1},
        .mipLevels = 1,
        .arrayLayers = 1,
        .samples = VK_SAMPLE_COUNT_1_BIT,
        .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
        .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
    };
    VkImage img = VK_NULL_HANDLE;
    if (d_vkCreateImage(dev, &imci, NULL, &img) != VK_SUCCESS) return 8;
    VkMemoryRequirements imreq;
    d_vkGetImageMemoryRequirements(dev, img, &imreq);
    uint32_t imt = find_mem_type(&mp, imreq.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (imt == UINT32_MAX) imt = find_mem_type(&mp, imreq.memoryTypeBits, 0);
    VkMemoryAllocateInfo imai = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .allocationSize = imreq.size,
        .memoryTypeIndex = imt,
    };
    VkDeviceMemory imem = VK_NULL_HANDLE;
    if (d_vkAllocateMemory(dev, &imai, NULL, &imem) != VK_SUCCESS) return 8;
    d_vkBindImageMemory(dev, img, imem, 0);

    VkImageViewCreateInfo ivci = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,
        .image = img,
        .viewType = VK_IMAGE_VIEW_TYPE_2D,
        .format = VK_FORMAT_R32G32B32A32_SFLOAT,
        .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1},
    };
    VkImageView view = VK_NULL_HANDLE;
    if (d_vkCreateImageView(dev, &ivci, NULL, &view) != VK_SUCCESS) return 8;

    /* Staging readback buffer and two host-visible UBO buffers (canary + niri) */
    VkDeviceSize read_bytes = (VkDeviceSize)FB_W * FB_H * 4u * sizeof(float);
    VkBuffer read_buf = VK_NULL_HANDLE, ubo_buf[2] = {VK_NULL_HANDLE, VK_NULL_HANDLE};
    VkDeviceMemory read_mem = VK_NULL_HANDLE, ubo_mem[2] = {VK_NULL_HANDLE, VK_NULL_HANDLE};
    bool ubo_coherent[2] = {false, false};
    VkBufferCreateInfo rbci = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .size = read_bytes,
        .usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT,
    };
    if (d_vkCreateBuffer(dev, &rbci, NULL, &read_buf) != VK_SUCCESS) return 8;
    VkMemoryRequirements rbreq;
    d_vkGetBufferMemoryRequirements(dev, read_buf, &rbreq);
    uint32_t rmt = find_mem_type(&mp, rbreq.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    bool read_coherent = (rmt != UINT32_MAX);
    if (!read_coherent) rmt = find_mem_type(&mp, rbreq.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT);
    VkMemoryAllocateInfo rmai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = rbreq.size, .memoryTypeIndex = rmt };
    if (d_vkAllocateMemory(dev, &rmai, NULL, &read_mem) != VK_SUCCESS) return 8;
    d_vkBindBufferMemory(dev, read_buf, read_mem, 0);

    for (int k = 0; k < 2; ++k) {
        VkBufferCreateInfo ubci = {
            .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
            .size = UBO_BYTES,
            .usage = VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT,
        };
        if (d_vkCreateBuffer(dev, &ubci, NULL, &ubo_buf[k]) != VK_SUCCESS) return 8;
        VkMemoryRequirements ubreq;
        d_vkGetBufferMemoryRequirements(dev, ubo_buf[k], &ubreq);
        uint32_t umt = find_mem_type(&mp, ubreq.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        ubo_coherent[k] = (umt != UINT32_MAX);
        if (!ubo_coherent[k]) umt = find_mem_type(&mp, ubreq.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT);
        VkMemoryAllocateInfo umai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = ubreq.size, .memoryTypeIndex = umt };
        if (d_vkAllocateMemory(dev, &umai, NULL, &ubo_mem[k]) != VK_SUCCESS) return 8;
        d_vkBindBufferMemory(dev, ubo_buf[k], ubo_mem[k], 0);
        void *ptr = NULL;
        if (d_vkMapMemory(dev, ubo_mem[k], 0, VK_WHOLE_SIZE, 0, &ptr) != VK_SUCCESS) return 8;
        float vals[UBO_FLOATS];
        if (k == 0) {
            for (uint32_t i = 0; i < UBO_FLOATS; ++i) vals[i] = (float)(i + 1u);
        } else {
            memcpy(vals, kNiriDraw0FsUbo, sizeof(vals));
        }
        memcpy(ptr, vals, sizeof(vals));
        if (!ubo_coherent[k] && d_vkFlushMappedMemoryRanges) {
            VkMappedMemoryRange mr = { .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, .memory = ubo_mem[k], .offset = 0, .size = VK_WHOLE_SIZE };
            d_vkFlushMappedMemoryRanges(dev, 1, &mr);
        }
        d_vkUnmapMemory(dev, ubo_mem[k]);
    }

    VkAttachmentDescription att = {
        .format = VK_FORMAT_R32G32B32A32_SFLOAT,
        .samples = VK_SAMPLE_COUNT_1_BIT,
        .loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR,
        .storeOp = VK_ATTACHMENT_STORE_OP_STORE,
        .stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE,
        .stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE,
        .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        .finalLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
    };
    VkAttachmentReference ref = {0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL};
    VkSubpassDescription sub = {
        .pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS,
        .colorAttachmentCount = 1,
        .pColorAttachments = &ref,
    };
    VkRenderPassCreateInfo rpci = {
        .sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO,
        .attachmentCount = 1,
        .pAttachments = &att,
        .subpassCount = 1,
        .pSubpasses = &sub,
    };
    VkRenderPass rp = VK_NULL_HANDLE;
    if (d_vkCreateRenderPass(dev, &rpci, NULL, &rp) != VK_SUCCESS) return 8;
    VkFramebufferCreateInfo fbci = {
        .sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO,
        .renderPass = rp,
        .attachmentCount = 1,
        .pAttachments = &view,
        .width = FB_W,
        .height = FB_H,
        .layers = 1,
    };
    VkFramebuffer fb = VK_NULL_HANDLE;
    if (d_vkCreateFramebuffer(dev, &fbci, NULL, &fb) != VK_SUCCESS) return 8;

    VkDescriptorSetLayoutBinding dslb = {
        .binding = 4,
        .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
        .descriptorCount = 1,
        .stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT,
    };
    VkDescriptorSetLayoutCreateInfo dslci_set = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
        .bindingCount = 1,
        .pBindings = &dslb,
    };
    VkDescriptorSetLayout dsl_set = VK_NULL_HANDLE;
    d_vkCreateDescriptorSetLayout(dev, &dslci_set, NULL, &dsl_set);

    VkDescriptorSetLayout dsl_push = VK_NULL_HANDLE;
    if (d_vkCmdPushDescriptorSetKHR) {
        VkDescriptorSetLayoutCreateInfo dslci_push = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
            .flags = VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR,
            .bindingCount = 1,
            .pBindings = &dslb,
        };
        d_vkCreateDescriptorSetLayout(dev, &dslci_push, NULL, &dsl_push);
    }

    VkDescriptorPoolSize dps = {VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 2};
    VkDescriptorPoolCreateInfo dpci = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
        .maxSets = 2,
        .poolSizeCount = 1,
        .pPoolSizes = &dps,
    };
    VkDescriptorPool pool = VK_NULL_HANDLE;
    d_vkCreateDescriptorPool(dev, &dpci, NULL, &pool);
    VkDescriptorSetLayout layouts[2] = {dsl_set, dsl_set};
    VkDescriptorSet dsets[2] = {VK_NULL_HANDLE, VK_NULL_HANDLE};
    VkDescriptorSetAllocateInfo dsai = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
        .descriptorPool = pool,
        .descriptorSetCount = 2,
        .pSetLayouts = layouts,
    };
    d_vkAllocateDescriptorSets(dev, &dsai, dsets);
    for (int k = 0; k < 2; ++k) {
        VkDescriptorBufferInfo bi = {ubo_buf[k], 0, UBO_BYTES};
        VkWriteDescriptorSet w = {
            .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,
            .dstSet = dsets[k],
            .dstBinding = 4,
            .descriptorCount = 1,
            .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
            .pBufferInfo = &bi,
        };
        d_vkUpdateDescriptorSets(dev, 1, &w, 0, NULL);
    }

    VkPipelineLayoutCreateInfo plci_none = { .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO };
    VkPipelineLayoutCreateInfo plci_set = { .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO, .setLayoutCount = 1, .pSetLayouts = &dsl_set };
    VkPipelineLayout pl_none = VK_NULL_HANDLE, pl_set = VK_NULL_HANDLE, pl_push = VK_NULL_HANDLE;
    d_vkCreatePipelineLayout(dev, &plci_none, NULL, &pl_none);
    d_vkCreatePipelineLayout(dev, &plci_set, NULL, &pl_set);
    if (dsl_push) {
        VkPipelineLayoutCreateInfo plci_push = { .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO, .setLayoutCount = 1, .pSetLayouts = &dsl_push };
        d_vkCreatePipelineLayout(dev, &plci_push, NULL, &pl_push);
    }

    VkCommandPoolCreateInfo cpci = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,
        .queueFamilyIndex = qf,
    };
    VkCommandPool cpool = VK_NULL_HANDLE;
    d_vkCreateCommandPool(dev, &cpci, NULL, &cpool);
    VkCommandBufferAllocateInfo cbai = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = cpool,
        .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
        .commandBufferCount = 1,
    };
    VkCommandBuffer cb = VK_NULL_HANDLE;
    d_vkAllocateCommandBuffers(dev, &cbai, &cb);

    int failures = 0;
    size_t ncases = sizeof(kCases) / sizeof(kCases[0]);
    for (size_t i = 0; i < ncases; ++i) {
        const CaseSpec *spec = &kCases[i];
        size_t fs_len = 0;
        uint8_t *fs_bin = NULL;
        if (spec->optional) {
            if (spec->req_scalar && !scalar_on) continue;
            fs_bin = read_file(spv_dir, spec->fs_file, &fs_len);
            if (!fs_bin) continue;
        }
        fprintf(out, "{\"type\":\"case\",\"name\":\"%s\",\"vsFnv1a64\":\"%016llx\"",
                spec->name, (unsigned long long)vs_hash);
        if (spec->req_scalar && !scalar_on) {
            fprintf(out, ",\"status\":\"unsupported_no_scalar\"}\n");
            continue;
        }
        if (spec->bind == BIND_PUSH && !d_vkCmdPushDescriptorSetKHR) {
            fprintf(out, ",\"status\":\"unsupported_no_push_desc\"}\n");
            continue;
        }
        if (!fs_bin) {
            fs_bin = read_file(spv_dir, spec->fs_file, &fs_len);
        }
        if (!fs_bin) {
            fprintf(out, ",\"status\":\"missing_spv\"}\n");
            failures++;
            continue;
        }
        uint64_t fs_hash = fnv1a64(fs_bin, fs_len);
        fprintf(out, ",\"fsFnv1a64\":\"%016llx\"", (unsigned long long)fs_hash);
        VkShaderModuleCreateInfo fsci = {
            .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
            .codeSize = fs_len,
            .pCode = (const uint32_t *)fs_bin,
        };
        VkShaderModule fs_mod = VK_NULL_HANDLE;
        vr = d_vkCreateShaderModule(dev, &fsci, NULL, &fs_mod);
        free(fs_bin);
        if (vr != VK_SUCCESS) {
            fprintf(out, ",\"status\":\"shader_create_failed\",\"vkResult\":%d}\n", vr);
            failures++;
            continue;
        }

        VkPipelineShaderStageCreateInfo stages[2] = {
            { .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .stage = VK_SHADER_STAGE_VERTEX_BIT, .module = vs_mod, .pName = "main" },
            { .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .stage = VK_SHADER_STAGE_FRAGMENT_BIT, .module = fs_mod, .pName = "main" },
        };
        VkPipelineVertexInputStateCreateInfo vi = { .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO };
        VkPipelineInputAssemblyStateCreateInfo ia = { .sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO, .topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST };
        VkViewport vp = {0.0f, 0.0f, (float)FB_W, (float)FB_H, 0.0f, 1.0f};
        VkRect2D sc = {{0, 0}, {FB_W, FB_H}};
        VkPipelineViewportStateCreateInfo vps = { .sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO, .viewportCount = 1, .pViewports = &vp, .scissorCount = 1, .pScissors = &sc };
        VkPipelineRasterizationStateCreateInfo rs = { .sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO, .polygonMode = VK_POLYGON_MODE_FILL, .cullMode = VK_CULL_MODE_NONE, .frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE, .lineWidth = 1.0f };
        VkPipelineMultisampleStateCreateInfo ms = { .sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO, .rasterizationSamples = VK_SAMPLE_COUNT_1_BIT };
        VkPipelineColorBlendAttachmentState cba = { .blendEnable = VK_FALSE, .colorWriteMask = VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT | VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT };
        VkPipelineColorBlendStateCreateInfo cbs = { .sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO, .attachmentCount = 1, .pAttachments = &cba };
        VkPipelineLayout pl = spec->bind == BIND_NONE ? pl_none : (spec->bind == BIND_PUSH ? pl_push : pl_set);
        VkGraphicsPipelineCreateInfo gpci = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .stageCount = 2,
            .pStages = stages,
            .pVertexInputState = &vi,
            .pInputAssemblyState = &ia,
            .pViewportState = &vps,
            .pRasterizationState = &rs,
            .pMultisampleState = &ms,
            .pColorBlendState = &cbs,
            .layout = pl,
            .renderPass = rp,
            .subpass = 0,
        };
        VkPipeline pipe = VK_NULL_HANDLE;
        vr = d_vkCreateGraphicsPipelines(dev, VK_NULL_HANDLE, 1, &gpci, NULL, &pipe);
        if (vr != VK_SUCCESS) {
            fprintf(out, ",\"status\":\"pipeline_failed\",\"vkResult\":%d}\n", vr);
            d_vkDestroyShaderModule(dev, fs_mod, NULL);
            failures++;
            continue;
        }

        d_vkResetCommandBuffer(cb, 0);
        VkCommandBufferBeginInfo bi = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO, .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT };
        d_vkBeginCommandBuffer(cb, &bi);
        VkClearValue clear = { .color = {{1.0f, 0.0f, 1.0f, 1.0f}} };
        VkRenderPassBeginInfo rbi = {
            .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
            .renderPass = rp,
            .framebuffer = fb,
            .renderArea = {{0, 0}, {FB_W, FB_H}},
            .clearValueCount = 1,
            .pClearValues = &clear,
        };
        d_vkCmdBeginRenderPass(cb, &rbi, VK_SUBPASS_CONTENTS_INLINE);
        d_vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe);
        int ubo_idx = spec->use_niri_ubo ? 1 : 0;
        if (spec->bind == BIND_SET) {
            d_vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, pl, 0, 1, &dsets[ubo_idx], 0, NULL);
        } else if (spec->bind == BIND_PUSH) {
            VkDescriptorBufferInfo dbi = {ubo_buf[ubo_idx], 0, UBO_BYTES};
            VkWriteDescriptorSet w = {
                .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,
                .dstBinding = 4,
                .descriptorCount = 1,
                .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
                .pBufferInfo = &dbi,
            };
            d_vkCmdPushDescriptorSetKHR(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, pl, 0, 1, &w);
        }
        d_vkCmdDraw(cb, 3, 1, 0, 0);
        d_vkCmdEndRenderPass(cb);

        VkBufferImageCopy reg = {
            .imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
            .imageExtent = {FB_W, FB_H, 1},
        };
        d_vkCmdCopyImageToBuffer(cb, img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, read_buf, 1, &reg);
        VkBufferMemoryBarrier bmb = {
            .sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER,
            .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
            .dstAccessMask = VK_ACCESS_HOST_READ_BIT,
            .buffer = read_buf,
            .offset = 0,
            .size = read_bytes,
        };
        d_vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, 0, NULL, 1, &bmb, 0, NULL);
        d_vkEndCommandBuffer(cb);

        VkSubmitInfo si = { .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &cb };
        vr = d_vkQueueSubmit(queue, 1, &si, VK_NULL_HANDLE);
        if (vr == VK_SUCCESS) vr = d_vkQueueWaitIdle(queue);
        if (vr != VK_SUCCESS) {
            fprintf(out, ",\"status\":\"submit_failed\",\"vkResult\":%d}\n", vr);
            failures++;
        } else {
            void *ptr = NULL;
            vr = d_vkMapMemory(dev, read_mem, 0, VK_WHOLE_SIZE, 0, &ptr);
            if (vr == VK_SUCCESS && ptr) {
                if (!read_coherent && d_vkInvalidateMappedMemoryRanges) {
                    VkMappedMemoryRange mr = { .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, .memory = read_mem, .offset = 0, .size = VK_WHOLE_SIZE };
                    d_vkInvalidateMappedMemoryRanges(dev, 1, &mr);
                }
                check_case_pixels(spec, (const float *)ptr, out);
                fputc('\n', out);
                d_vkUnmapMemory(dev, read_mem);
            } else {
                fprintf(out, ",\"status\":\"map_failed\",\"vkResult\":%d}\n", vr);
                failures++;
            }
        }
        d_vkDestroyPipeline(dev, pipe, NULL);
        d_vkDestroyShaderModule(dev, fs_mod, NULL);
    }

    d_vkDeviceWaitIdle(dev);
    d_vkDestroyCommandPool(dev, cpool, NULL);
    if (pl_push) d_vkDestroyPipelineLayout(dev, pl_push, NULL);
    d_vkDestroyPipelineLayout(dev, pl_set, NULL);
    d_vkDestroyPipelineLayout(dev, pl_none, NULL);
    d_vkDestroyDescriptorPool(dev, pool, NULL);
    if (dsl_push) d_vkDestroyDescriptorSetLayout(dev, dsl_push, NULL);
    d_vkDestroyDescriptorSetLayout(dev, dsl_set, NULL);
    d_vkDestroyFramebuffer(dev, fb, NULL);
    d_vkDestroyRenderPass(dev, rp, NULL);
    for (int k = 0; k < 2; ++k) {
        d_vkDestroyBuffer(dev, ubo_buf[k], NULL);
        d_vkFreeMemory(dev, ubo_mem[k], NULL);
    }
    d_vkDestroyBuffer(dev, read_buf, NULL);
    d_vkFreeMemory(dev, read_mem, NULL);
    d_vkDestroyImageView(dev, view, NULL);
    d_vkDestroyImage(dev, img, NULL);
    d_vkDestroyShaderModule(dev, vs_mod, NULL);
    d_vkDestroyDevice(dev, NULL);
    p_vkDestroyInstance(inst, NULL);
    if (out != stdout) fclose(out);
    dlclose(lib);
    return failures ? 1 : 0;
}
