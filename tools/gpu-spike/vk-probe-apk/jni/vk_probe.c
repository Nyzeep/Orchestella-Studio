// Orchestella W04-06 Day 1 Host NDK libvulkan.so Capability Census & Offscreen Render Smoke Test
// Strictly anonymized: NEVER logs or emits deviceName, vendorID, deviceID, driverName, driverInfo,
// driverID, pipelineCacheUUID, serials, OEM brand/model, or host paths.
#define VK_NO_PROTOTYPES
#define VK_USE_PLATFORM_ANDROID_KHR

#include <android/api-level.h>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <vulkan/vulkan.h>

#include "shaders_spv.h"

#define LOG_TAG "OrchestellaVkProbe"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// ---------------------------------------------------------------------------
// Minimal dynamic JSON buffer
// ---------------------------------------------------------------------------
typedef struct {
    char *data;
    size_t len;
    size_t cap;
} JsonBuf;

static void jb_init(JsonBuf *jb) {
    jb->cap = 65536;
    jb->len = 0;
    jb->data = (char *)malloc(jb->cap);
    if (jb->data) jb->data[0] = '\0';
}

static void jb_free(JsonBuf *jb) {
    free(jb->data);
    jb->data = NULL;
    jb->len = jb->cap = 0;
}

static void jb_reserve(JsonBuf *jb, size_t extra) {
    if (!jb->data) return;
    if (jb->len + extra + 1 <= jb->cap) return;
    size_t new_cap = jb->cap * 2;
    while (new_cap < jb->len + extra + 1) new_cap *= 2;
    char *p = (char *)realloc(jb->data, new_cap);
    if (!p) return;
    jb->data = p;
    jb->cap = new_cap;
}

static void jb_appendf(JsonBuf *jb, const char *fmt, ...) {
    if (!jb->data) return;
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(NULL, 0, fmt, ap);
    va_end(ap);
    if (n <= 0) return;
    jb_reserve(jb, (size_t)n);
    va_start(ap, fmt);
    vsnprintf(jb->data + jb->len, jb->cap - jb->len, fmt, ap);
    va_end(ap);
    jb->len += (size_t)n;
}

static void jb_str(JsonBuf *jb, const char *s) {
    jb_appendf(jb, "\"");
    if (s) {
        for (const unsigned char *p = (const unsigned char *)s; *p; ++p) {
            if (*p == '"') jb_appendf(jb, "\\\"");
            else if (*p == '\\') jb_appendf(jb, "\\\\");
            else if (*p == '\n') jb_appendf(jb, "\\n");
            else if (*p == '\r') jb_appendf(jb, "\\r");
            else if (*p == '\t') jb_appendf(jb, "\\t");
            else if (*p < 0x20) jb_appendf(jb, "\\u%04x", *p);
            else jb_appendf(jb, "%c", (char)*p);
        }
    }
    jb_appendf(jb, "\"");
}

static void jb_kv_bool(JsonBuf *jb, const char *k, VkBool32 v, bool comma) {
    jb_appendf(jb, "\"%s\":%s%s", k, v ? "true" : "false", comma ? "," : "");
}

static void jb_kv_u32(JsonBuf *jb, const char *k, uint32_t v, bool comma) {
    jb_appendf(jb, "\"%s\":%u%s", k, v, comma ? "," : "");
}

static void jb_kv_i32(JsonBuf *jb, const char *k, int32_t v, bool comma) {
    jb_appendf(jb, "\"%s\":%d%s", k, v, comma ? "," : "");
}

static void jb_kv_u64(JsonBuf *jb, const char *k, uint64_t v, bool comma) {
    jb_appendf(jb, "\"%s\":%llu%s", k, (unsigned long long)v, comma ? "," : "");
}

static void jb_kv_f64(JsonBuf *jb, const char *k, double v, bool comma) {
    jb_appendf(jb, "\"%s\":%.6g%s", k, v, comma ? "," : "");
}

// ---------------------------------------------------------------------------
// Minimal SHA-256 for pixel buffer verification
// ---------------------------------------------------------------------------
static const uint32_t SHA256_K[64] = {
    0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u, 0x3956c25bu, 0x59f111f1u, 0x923f82a4u, 0xab1c5ed5u,
    0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u, 0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u,
    0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu, 0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
    0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u, 0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u,
    0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u, 0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u,
    0xa2bfe8a1u, 0xa81a664bu, 0xc24b8b70u, 0xc76c51a3u, 0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
    0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u, 0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu, 0x682e6ff3u,
    0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u, 0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u
};

static inline uint32_t rotr32(uint32_t x, uint32_t n) { return (x >> n) | (x << (32 - n)); }

static void sha256_block(uint32_t h[8], const uint8_t blk[64]) {
    uint32_t w[64];
    for (int i = 0; i < 16; ++i) {
        w[i] = ((uint32_t)blk[i * 4] << 24) | ((uint32_t)blk[i * 4 + 1] << 16) |
               ((uint32_t)blk[i * 4 + 2] << 8) | (uint32_t)blk[i * 4 + 3];
    }
    for (int i = 16; i < 64; ++i) {
        uint32_t s0 = rotr32(w[i - 15], 7) ^ rotr32(w[i - 15], 18) ^ (w[i - 15] >> 3);
        uint32_t s1 = rotr32(w[i - 2], 17) ^ rotr32(w[i - 2], 19) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }
    uint32_t a = h[0], b = h[1], c = h[2], d = h[3], e = h[4], f = h[5], g = h[6], hh = h[7];
    for (int i = 0; i < 64; ++i) {
        uint32_t S1 = rotr32(e, 6) ^ rotr32(e, 11) ^ rotr32(e, 25);
        uint32_t ch = (e & f) ^ ((~e) & g);
        uint32_t t1 = hh + S1 + ch + SHA256_K[i] + w[i];
        uint32_t S0 = rotr32(a, 2) ^ rotr32(a, 13) ^ rotr32(a, 22);
        uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
        uint32_t t2 = S0 + maj;
        hh = g; g = f; f = e; e = d + t1;
        d = c; c = b; b = a; a = t1 + t2;
    }
    h[0] += a; h[1] += b; h[2] += c; h[3] += d;
    h[4] += e; h[5] += f; h[6] += g; h[7] += hh;
}

static void sha256_hex(const uint8_t *data, size_t len, char out_hex[65]) {
    uint32_t h[8] = {
        0x6a09e667u, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au,
        0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u
    };
    size_t i = 0;
    while (len - i >= 64) {
        sha256_block(h, data + i);
        i += 64;
    }
    uint8_t tail[128];
    memset(tail, 0, sizeof(tail));
    size_t rem = len - i;
    memcpy(tail, data + i, rem);
    tail[rem] = 0x80;
    size_t pad_len = (rem < 56) ? 64 : 128;
    uint64_t bit_len = (uint64_t)len * 8ULL;
    for (int j = 0; j < 8; ++j) {
        tail[pad_len - 1 - j] = (uint8_t)((bit_len >> (j * 8)) & 0xffu);
    }
    sha256_block(h, tail);
    if (pad_len == 128) sha256_block(h, tail + 64);
    for (int k = 0; k < 8; ++k) {
        snprintf(out_hex + k * 8, 9, "%08x", h[k]);
    }
    out_hex[64] = '\0';
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------
static uint64_t now_us(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000ULL + (uint64_t)ts.tv_nsec / 1000ULL;
}

static int cmp_ext_props(const void *a, const void *b) {
    const VkExtensionProperties *ea = (const VkExtensionProperties *)a;
    const VkExtensionProperties *eb = (const VkExtensionProperties *)b;
    return strcmp(ea->extensionName, eb->extensionName);
}

static bool has_ext(const VkExtensionProperties *exts, uint32_t count, const char *name) {
    for (uint32_t i = 0; i < count; ++i) {
        if (strcmp(exts[i].extensionName, name) == 0) return true;
    }
    return false;
}

static const char *device_type_str(VkPhysicalDeviceType t) {
    switch (t) {
        case VK_PHYSICAL_DEVICE_TYPE_OTHER: return "OTHER";
        case VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU: return "INTEGRATED_GPU";
        case VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU: return "DISCRETE_GPU";
        case VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU: return "VIRTUAL_GPU";
        case VK_PHYSICAL_DEVICE_TYPE_CPU: return "CPU";
        default: return "UNKNOWN";
    }
}

static void read_selinux_domain(char *out, size_t cap) {
    snprintf(out, cap, "unknown");
    FILE *f = fopen("/proc/self/attr/current", "rb");
    if (!f) return;
    size_t n = fread(out, 1, cap - 1, f);
    fclose(f);
    out[n] = '\0';
    while (n > 0 && (out[n - 1] == '\0' || out[n - 1] == '\n' || out[n - 1] == '\r')) {
        out[--n] = '\0';
    }
}

static uint32_t find_mem_type(const VkPhysicalDeviceMemoryProperties *mp,
                              uint32_t type_bits,
                              VkMemoryPropertyFlags required) {
    for (uint32_t i = 0; i < mp->memoryTypeCount; ++i) {
        if ((type_bits & (1u << i)) &&
            ((mp->memoryTypes[i].propertyFlags & required) == required)) {
            return i;
        }
    }
    return UINT32_MAX;
}

// ---------------------------------------------------------------------------
// Vulkan function table (all dynamically loaded via dlopen("libvulkan.so"))
// ---------------------------------------------------------------------------
typedef struct {
    PFN_vkGetInstanceProcAddr vkGetInstanceProcAddr;
    PFN_vkEnumerateInstanceVersion vkEnumerateInstanceVersion;
    PFN_vkEnumerateInstanceExtensionProperties vkEnumerateInstanceExtensionProperties;
    PFN_vkCreateInstance vkCreateInstance;
    PFN_vkDestroyInstance vkDestroyInstance;
    PFN_vkEnumeratePhysicalDevices vkEnumeratePhysicalDevices;
    PFN_vkGetPhysicalDeviceProperties vkGetPhysicalDeviceProperties;
    PFN_vkGetPhysicalDeviceProperties2 vkGetPhysicalDeviceProperties2;
    PFN_vkGetPhysicalDeviceFeatures vkGetPhysicalDeviceFeatures;
    PFN_vkGetPhysicalDeviceFeatures2 vkGetPhysicalDeviceFeatures2;
    PFN_vkGetPhysicalDeviceQueueFamilyProperties vkGetPhysicalDeviceQueueFamilyProperties;
    PFN_vkGetPhysicalDeviceMemoryProperties vkGetPhysicalDeviceMemoryProperties;
    PFN_vkEnumerateDeviceExtensionProperties vkEnumerateDeviceExtensionProperties;
    PFN_vkCreateDevice vkCreateDevice;
    PFN_vkGetDeviceProcAddr vkGetDeviceProcAddr;
} VkInstFns;

typedef struct {
    PFN_vkDestroyDevice vkDestroyDevice;
    PFN_vkGetDeviceQueue vkGetDeviceQueue;
    PFN_vkCreateImage vkCreateImage;
    PFN_vkDestroyImage vkDestroyImage;
    PFN_vkGetImageMemoryRequirements vkGetImageMemoryRequirements;
    PFN_vkBindImageMemory vkBindImageMemory;
    PFN_vkCreateImageView vkCreateImageView;
    PFN_vkDestroyImageView vkDestroyImageView;
    PFN_vkCreateBuffer vkCreateBuffer;
    PFN_vkDestroyBuffer vkDestroyBuffer;
    PFN_vkGetBufferMemoryRequirements vkGetBufferMemoryRequirements;
    PFN_vkBindBufferMemory vkBindBufferMemory;
    PFN_vkAllocateMemory vkAllocateMemory;
    PFN_vkFreeMemory vkFreeMemory;
    PFN_vkMapMemory vkMapMemory;
    PFN_vkUnmapMemory vkUnmapMemory;
    PFN_vkCreateRenderPass vkCreateRenderPass;
    PFN_vkDestroyRenderPass vkDestroyRenderPass;
    PFN_vkCreateFramebuffer vkCreateFramebuffer;
    PFN_vkDestroyFramebuffer vkDestroyFramebuffer;
    PFN_vkCreateShaderModule vkCreateShaderModule;
    PFN_vkDestroyShaderModule vkDestroyShaderModule;
    PFN_vkCreatePipelineLayout vkCreatePipelineLayout;
    PFN_vkDestroyPipelineLayout vkDestroyPipelineLayout;
    PFN_vkCreateGraphicsPipelines vkCreateGraphicsPipelines;
    PFN_vkDestroyPipeline vkDestroyPipeline;
    PFN_vkCreateCommandPool vkCreateCommandPool;
    PFN_vkDestroyCommandPool vkDestroyCommandPool;
    PFN_vkAllocateCommandBuffers vkAllocateCommandBuffers;
    PFN_vkBeginCommandBuffer vkBeginCommandBuffer;
    PFN_vkEndCommandBuffer vkEndCommandBuffer;
    PFN_vkCmdBeginRenderPass vkCmdBeginRenderPass;
    PFN_vkCmdEndRenderPass vkCmdEndRenderPass;
    PFN_vkCmdBindPipeline vkCmdBindPipeline;
    PFN_vkCmdDraw vkCmdDraw;
    PFN_vkCmdCopyImageToBuffer vkCmdCopyImageToBuffer;
    PFN_vkCmdPipelineBarrier vkCmdPipelineBarrier;
    PFN_vkCreateFence vkCreateFence;
    PFN_vkDestroyFence vkDestroyFence;
    PFN_vkWaitForFences vkWaitForFences;
    PFN_vkQueueSubmit vkQueueSubmit;
    PFN_vkQueueWaitIdle vkQueueWaitIdle;
    // External memory extensions (optional)
    PFN_vkGetMemoryFdKHR vkGetMemoryFdKHR;
    PFN_vkGetAndroidHardwareBufferPropertiesANDROID vkGetAndroidHardwareBufferPropertiesANDROID;
    PFN_vkGetMemoryAndroidHardwareBufferANDROID vkGetMemoryAndroidHardwareBufferANDROID;
} VkDevFns;

#define LOAD_INST(inst, fn) fns->fn = (PFN_##fn)fns->vkGetInstanceProcAddr(inst, #fn)
#define LOAD_DEV(dev, fn) df->fn = (PFN_##fn)fns->vkGetDeviceProcAddr(dev, #fn)

// ---------------------------------------------------------------------------
// Feature/Limit JSON emitters
// ---------------------------------------------------------------------------
static void emit_limits(JsonBuf *jb, const VkPhysicalDeviceLimits *l) {
    jb_appendf(jb, "{");
    jb_kv_u32(jb, "maxImageDimension2D", l->maxImageDimension2D, true);
    jb_kv_u32(jb, "maxImageDimension3D", l->maxImageDimension3D, true);
    jb_kv_u32(jb, "maxImageDimensionCube", l->maxImageDimensionCube, true);
    jb_kv_u32(jb, "maxImageArrayLayers", l->maxImageArrayLayers, true);
    jb_kv_u32(jb, "maxUniformBufferRange", l->maxUniformBufferRange, true);
    jb_kv_u32(jb, "maxStorageBufferRange", l->maxStorageBufferRange, true);
    jb_kv_u32(jb, "maxPushConstantsSize", l->maxPushConstantsSize, true);
    jb_kv_u32(jb, "maxMemoryAllocationCount", l->maxMemoryAllocationCount, true);
    jb_kv_u32(jb, "maxSamplerAllocationCount", l->maxSamplerAllocationCount, true);
    jb_kv_u32(jb, "maxBoundDescriptorSets", l->maxBoundDescriptorSets, true);
    jb_kv_u32(jb, "maxPerStageDescriptorSamplers", l->maxPerStageDescriptorSamplers, true);
    jb_kv_u32(jb, "maxPerStageDescriptorUniformBuffers", l->maxPerStageDescriptorUniformBuffers, true);
    jb_kv_u32(jb, "maxPerStageDescriptorStorageBuffers", l->maxPerStageDescriptorStorageBuffers, true);
    jb_kv_u32(jb, "maxPerStageDescriptorSampledImages", l->maxPerStageDescriptorSampledImages, true);
    jb_kv_u32(jb, "maxPerStageDescriptorStorageImages", l->maxPerStageDescriptorStorageImages, true);
    jb_kv_u32(jb, "maxVertexInputAttributes", l->maxVertexInputAttributes, true);
    jb_kv_u32(jb, "maxVertexInputBindings", l->maxVertexInputBindings, true);
    jb_kv_u32(jb, "maxColorAttachments", l->maxColorAttachments, true);
    jb_kv_u32(jb, "maxComputeSharedMemorySize", l->maxComputeSharedMemorySize, true);
    jb_appendf(jb, "\"maxComputeWorkGroupCount\":[%u,%u,%u],",
               l->maxComputeWorkGroupCount[0], l->maxComputeWorkGroupCount[1], l->maxComputeWorkGroupCount[2]);
    jb_kv_u32(jb, "maxComputeWorkGroupInvocations", l->maxComputeWorkGroupInvocations, true);
    jb_appendf(jb, "\"maxComputeWorkGroupSize\":[%u,%u,%u],",
               l->maxComputeWorkGroupSize[0], l->maxComputeWorkGroupSize[1], l->maxComputeWorkGroupSize[2]);
    jb_kv_u32(jb, "maxViewports", l->maxViewports, true);
    jb_kv_u64(jb, "minMemoryMapAlignment", (uint64_t)l->minMemoryMapAlignment, true);
    jb_kv_u64(jb, "minUniformBufferOffsetAlignment", (uint64_t)l->minUniformBufferOffsetAlignment, true);
    jb_kv_u64(jb, "minStorageBufferOffsetAlignment", (uint64_t)l->minStorageBufferOffsetAlignment, true);
    jb_kv_u64(jb, "nonCoherentAtomSize", (uint64_t)l->nonCoherentAtomSize, true);
    jb_kv_f64(jb, "maxSamplerAnisotropy", (double)l->maxSamplerAnisotropy, true);
    jb_kv_u32(jb, "framebufferColorSampleCounts", l->framebufferColorSampleCounts, true);
    jb_kv_u32(jb, "framebufferDepthSampleCounts", l->framebufferDepthSampleCounts, true);
    jb_kv_bool(jb, "timestampComputeAndGraphics", l->timestampComputeAndGraphics, true);
    jb_kv_f64(jb, "timestampPeriod", (double)l->timestampPeriod, false);
    jb_appendf(jb, "}");
}

static void emit_features10(JsonBuf *jb, const VkPhysicalDeviceFeatures *f) {
    jb_appendf(jb, "{");
    jb_kv_bool(jb, "robustBufferAccess", f->robustBufferAccess, true);
    jb_kv_bool(jb, "fullDrawIndexUint32", f->fullDrawIndexUint32, true);
    jb_kv_bool(jb, "imageCubeArray", f->imageCubeArray, true);
    jb_kv_bool(jb, "independentBlend", f->independentBlend, true);
    jb_kv_bool(jb, "geometryShader", f->geometryShader, true);
    jb_kv_bool(jb, "tessellationShader", f->tessellationShader, true);
    jb_kv_bool(jb, "sampleRateShading", f->sampleRateShading, true);
    jb_kv_bool(jb, "dualSrcBlend", f->dualSrcBlend, true);
    jb_kv_bool(jb, "logicOp", f->logicOp, true);
    jb_kv_bool(jb, "multiDrawIndirect", f->multiDrawIndirect, true);
    jb_kv_bool(jb, "drawIndirectFirstInstance", f->drawIndirectFirstInstance, true);
    jb_kv_bool(jb, "depthClamp", f->depthClamp, true);
    jb_kv_bool(jb, "depthBiasClamp", f->depthBiasClamp, true);
    jb_kv_bool(jb, "fillModeNonSolid", f->fillModeNonSolid, true);
    jb_kv_bool(jb, "depthBounds", f->depthBounds, true);
    jb_kv_bool(jb, "wideLines", f->wideLines, true);
    jb_kv_bool(jb, "largePoints", f->largePoints, true);
    jb_kv_bool(jb, "alphaToOne", f->alphaToOne, true);
    jb_kv_bool(jb, "multiViewport", f->multiViewport, true);
    jb_kv_bool(jb, "samplerAnisotropy", f->samplerAnisotropy, true);
    jb_kv_bool(jb, "textureCompressionETC2", f->textureCompressionETC2, true);
    jb_kv_bool(jb, "textureCompressionASTC_LDR", f->textureCompressionASTC_LDR, true);
    jb_kv_bool(jb, "textureCompressionBC", f->textureCompressionBC, true);
    jb_kv_bool(jb, "occlusionQueryPrecise", f->occlusionQueryPrecise, true);
    jb_kv_bool(jb, "pipelineStatisticsQuery", f->pipelineStatisticsQuery, true);
    jb_kv_bool(jb, "vertexPipelineStoresAndAtomics", f->vertexPipelineStoresAndAtomics, true);
    jb_kv_bool(jb, "fragmentStoresAndAtomics", f->fragmentStoresAndAtomics, true);
    jb_kv_bool(jb, "shaderTessellationAndGeometryPointSize", f->shaderTessellationAndGeometryPointSize, true);
    jb_kv_bool(jb, "shaderImageGatherExtended", f->shaderImageGatherExtended, true);
    jb_kv_bool(jb, "shaderStorageImageExtendedFormats", f->shaderStorageImageExtendedFormats, true);
    jb_kv_bool(jb, "shaderStorageImageMultisample", f->shaderStorageImageMultisample, true);
    jb_kv_bool(jb, "shaderStorageImageReadWithoutFormat", f->shaderStorageImageReadWithoutFormat, true);
    jb_kv_bool(jb, "shaderStorageImageWriteWithoutFormat", f->shaderStorageImageWriteWithoutFormat, true);
    jb_kv_bool(jb, "shaderUniformBufferArrayDynamicIndexing", f->shaderUniformBufferArrayDynamicIndexing, true);
    jb_kv_bool(jb, "shaderSampledImageArrayDynamicIndexing", f->shaderSampledImageArrayDynamicIndexing, true);
    jb_kv_bool(jb, "shaderStorageBufferArrayDynamicIndexing", f->shaderStorageBufferArrayDynamicIndexing, true);
    jb_kv_bool(jb, "shaderStorageImageArrayDynamicIndexing", f->shaderStorageImageArrayDynamicIndexing, true);
    jb_kv_bool(jb, "shaderClipDistance", f->shaderClipDistance, true);
    jb_kv_bool(jb, "shaderCullDistance", f->shaderCullDistance, true);
    jb_kv_bool(jb, "shaderFloat64", f->shaderFloat64, true);
    jb_kv_bool(jb, "shaderInt64", f->shaderInt64, true);
    jb_kv_bool(jb, "shaderInt16", f->shaderInt16, true);
    jb_kv_bool(jb, "shaderResourceResidency", f->shaderResourceResidency, true);
    jb_kv_bool(jb, "shaderResourceMinLod", f->shaderResourceMinLod, true);
    jb_kv_bool(jb, "sparseBinding", f->sparseBinding, true);
    jb_kv_bool(jb, "sparseResidencyBuffer", f->sparseResidencyBuffer, true);
    jb_kv_bool(jb, "sparseResidencyImage2D", f->sparseResidencyImage2D, true);
    jb_kv_bool(jb, "sparseResidencyImage3D", f->sparseResidencyImage3D, true);
    jb_kv_bool(jb, "sparseResidency2Samples", f->sparseResidency2Samples, true);
    jb_kv_bool(jb, "sparseResidency4Samples", f->sparseResidency4Samples, true);
    jb_kv_bool(jb, "sparseResidency8Samples", f->sparseResidency8Samples, true);
    jb_kv_bool(jb, "sparseResidency16Samples", f->sparseResidency16Samples, true);
    jb_kv_bool(jb, "sparseResidencyAliased", f->sparseResidencyAliased, true);
    jb_kv_bool(jb, "variableMultisampleRate", f->variableMultisampleRate, true);
    jb_kv_bool(jb, "inheritedQueries", f->inheritedQueries, false);
    jb_appendf(jb, "}");
}

static void emit_features11(JsonBuf *jb, const VkPhysicalDeviceVulkan11Features *f) {
    jb_appendf(jb, "{");
    jb_kv_bool(jb, "storageBuffer16BitAccess", f->storageBuffer16BitAccess, true);
    jb_kv_bool(jb, "uniformAndStorageBuffer16BitAccess", f->uniformAndStorageBuffer16BitAccess, true);
    jb_kv_bool(jb, "storagePushConstant16", f->storagePushConstant16, true);
    jb_kv_bool(jb, "storageInputOutput16", f->storageInputOutput16, true);
    jb_kv_bool(jb, "multiview", f->multiview, true);
    jb_kv_bool(jb, "multiviewGeometryShader", f->multiviewGeometryShader, true);
    jb_kv_bool(jb, "multiviewTessellationShader", f->multiviewTessellationShader, true);
    jb_kv_bool(jb, "variablePointersStorageBuffer", f->variablePointersStorageBuffer, true);
    jb_kv_bool(jb, "variablePointers", f->variablePointers, true);
    jb_kv_bool(jb, "protectedMemory", f->protectedMemory, true);
    jb_kv_bool(jb, "samplerYcbcrConversion", f->samplerYcbcrConversion, true);
    jb_kv_bool(jb, "shaderDrawParameters", f->shaderDrawParameters, false);
    jb_appendf(jb, "}");
}

static void emit_features12(JsonBuf *jb, const VkPhysicalDeviceVulkan12Features *f) {
    jb_appendf(jb, "{");
    jb_kv_bool(jb, "samplerMirrorClampToEdge", f->samplerMirrorClampToEdge, true);
    jb_kv_bool(jb, "drawIndirectCount", f->drawIndirectCount, true);
    jb_kv_bool(jb, "storageBuffer8BitAccess", f->storageBuffer8BitAccess, true);
    jb_kv_bool(jb, "uniformAndStorageBuffer8BitAccess", f->uniformAndStorageBuffer8BitAccess, true);
    jb_kv_bool(jb, "storagePushConstant8", f->storagePushConstant8, true);
    jb_kv_bool(jb, "shaderBufferInt64Atomics", f->shaderBufferInt64Atomics, true);
    jb_kv_bool(jb, "shaderSharedInt64Atomics", f->shaderSharedInt64Atomics, true);
    jb_kv_bool(jb, "shaderFloat16", f->shaderFloat16, true);
    jb_kv_bool(jb, "shaderInt8", f->shaderInt8, true);
    jb_kv_bool(jb, "descriptorIndexing", f->descriptorIndexing, true);
    jb_kv_bool(jb, "shaderInputAttachmentArrayDynamicIndexing", f->shaderInputAttachmentArrayDynamicIndexing, true);
    jb_kv_bool(jb, "shaderUniformTexelBufferArrayDynamicIndexing", f->shaderUniformTexelBufferArrayDynamicIndexing, true);
    jb_kv_bool(jb, "shaderStorageTexelBufferArrayDynamicIndexing", f->shaderStorageTexelBufferArrayDynamicIndexing, true);
    jb_kv_bool(jb, "shaderUniformBufferArrayNonUniformIndexing", f->shaderUniformBufferArrayNonUniformIndexing, true);
    jb_kv_bool(jb, "shaderSampledImageArrayNonUniformIndexing", f->shaderSampledImageArrayNonUniformIndexing, true);
    jb_kv_bool(jb, "shaderStorageBufferArrayNonUniformIndexing", f->shaderStorageBufferArrayNonUniformIndexing, true);
    jb_kv_bool(jb, "shaderStorageImageArrayNonUniformIndexing", f->shaderStorageImageArrayNonUniformIndexing, true);
    jb_kv_bool(jb, "shaderInputAttachmentArrayNonUniformIndexing", f->shaderInputAttachmentArrayNonUniformIndexing, true);
    jb_kv_bool(jb, "shaderUniformTexelBufferArrayNonUniformIndexing", f->shaderUniformTexelBufferArrayNonUniformIndexing, true);
    jb_kv_bool(jb, "shaderStorageTexelBufferArrayNonUniformIndexing", f->shaderStorageTexelBufferArrayNonUniformIndexing, true);
    jb_kv_bool(jb, "descriptorBindingUniformBufferUpdateAfterBind", f->descriptorBindingUniformBufferUpdateAfterBind, true);
    jb_kv_bool(jb, "descriptorBindingSampledImageUpdateAfterBind", f->descriptorBindingSampledImageUpdateAfterBind, true);
    jb_kv_bool(jb, "descriptorBindingStorageImageUpdateAfterBind", f->descriptorBindingStorageImageUpdateAfterBind, true);
    jb_kv_bool(jb, "descriptorBindingStorageBufferUpdateAfterBind", f->descriptorBindingStorageBufferUpdateAfterBind, true);
    jb_kv_bool(jb, "descriptorBindingUniformTexelBufferUpdateAfterBind", f->descriptorBindingUniformTexelBufferUpdateAfterBind, true);
    jb_kv_bool(jb, "descriptorBindingStorageTexelBufferUpdateAfterBind", f->descriptorBindingStorageTexelBufferUpdateAfterBind, true);
    jb_kv_bool(jb, "descriptorBindingUpdateUnusedWhilePending", f->descriptorBindingUpdateUnusedWhilePending, true);
    jb_kv_bool(jb, "descriptorBindingPartiallyBound", f->descriptorBindingPartiallyBound, true);
    jb_kv_bool(jb, "descriptorBindingVariableDescriptorCount", f->descriptorBindingVariableDescriptorCount, true);
    jb_kv_bool(jb, "runtimeDescriptorArray", f->runtimeDescriptorArray, true);
    jb_kv_bool(jb, "samplerFilterMinmax", f->samplerFilterMinmax, true);
    jb_kv_bool(jb, "scalarBlockLayout", f->scalarBlockLayout, true);
    jb_kv_bool(jb, "imagelessFramebuffer", f->imagelessFramebuffer, true);
    jb_kv_bool(jb, "uniformBufferStandardLayout", f->uniformBufferStandardLayout, true);
    jb_kv_bool(jb, "shaderSubgroupExtendedTypes", f->shaderSubgroupExtendedTypes, true);
    jb_kv_bool(jb, "separateDepthStencilLayouts", f->separateDepthStencilLayouts, true);
    jb_kv_bool(jb, "hostQueryReset", f->hostQueryReset, true);
    jb_kv_bool(jb, "timelineSemaphore", f->timelineSemaphore, true);
    jb_kv_bool(jb, "bufferDeviceAddress", f->bufferDeviceAddress, true);
    jb_kv_bool(jb, "bufferDeviceAddressCaptureReplay", f->bufferDeviceAddressCaptureReplay, true);
    jb_kv_bool(jb, "bufferDeviceAddressMultiDevice", f->bufferDeviceAddressMultiDevice, true);
    jb_kv_bool(jb, "vulkanMemoryModel", f->vulkanMemoryModel, true);
    jb_kv_bool(jb, "vulkanMemoryModelDeviceScope", f->vulkanMemoryModelDeviceScope, true);
    jb_kv_bool(jb, "vulkanMemoryModelAvailabilityVisibilityChains", f->vulkanMemoryModelAvailabilityVisibilityChains, true);
    jb_kv_bool(jb, "shaderOutputViewportIndex", f->shaderOutputViewportIndex, true);
    jb_kv_bool(jb, "shaderOutputLayer", f->shaderOutputLayer, true);
    jb_kv_bool(jb, "subgroupBroadcastDynamicId", f->subgroupBroadcastDynamicId, false);
    jb_appendf(jb, "}");
}

static void emit_features13(JsonBuf *jb, const VkPhysicalDeviceVulkan13Features *f) {
    jb_appendf(jb, "{");
    jb_kv_bool(jb, "robustImageAccess", f->robustImageAccess, true);
    jb_kv_bool(jb, "inlineUniformBlock", f->inlineUniformBlock, true);
    jb_kv_bool(jb, "descriptorBindingInlineUniformBlockUpdateAfterBind", f->descriptorBindingInlineUniformBlockUpdateAfterBind, true);
    jb_kv_bool(jb, "pipelineCreationCacheControl", f->pipelineCreationCacheControl, true);
    jb_kv_bool(jb, "privateData", f->privateData, true);
    jb_kv_bool(jb, "shaderDemoteToHelperInvocation", f->shaderDemoteToHelperInvocation, true);
    jb_kv_bool(jb, "shaderTerminateInvocation", f->shaderTerminateInvocation, true);
    jb_kv_bool(jb, "subgroupSizeControl", f->subgroupSizeControl, true);
    jb_kv_bool(jb, "computeFullSubgroups", f->computeFullSubgroups, true);
    jb_kv_bool(jb, "synchronization2", f->synchronization2, true);
    jb_kv_bool(jb, "textureCompressionASTC_HDR", f->textureCompressionASTC_HDR, true);
    jb_kv_bool(jb, "shaderZeroInitializeWorkgroupMemory", f->shaderZeroInitializeWorkgroupMemory, true);
    jb_kv_bool(jb, "dynamicRendering", f->dynamicRendering, true);
    jb_kv_bool(jb, "shaderIntegerDotProduct", f->shaderIntegerDotProduct, true);
    jb_kv_bool(jb, "maintenance4", f->maintenance4, false);
    jb_appendf(jb, "}");
}

static void emit_queue_flags(JsonBuf *jb, VkQueueFlags flags) {
    jb_appendf(jb, "[");
    bool first = true;
    struct { VkQueueFlags bit; const char *name; } map[] = {
        {VK_QUEUE_GRAPHICS_BIT, "GRAPHICS"},
        {VK_QUEUE_COMPUTE_BIT, "COMPUTE"},
        {VK_QUEUE_TRANSFER_BIT, "TRANSFER"},
        {VK_QUEUE_SPARSE_BINDING_BIT, "SPARSE_BINDING"},
        {VK_QUEUE_PROTECTED_BIT, "PROTECTED"},
    };
    for (size_t i = 0; i < sizeof(map) / sizeof(map[0]); ++i) {
        if (flags & map[i].bit) {
            jb_appendf(jb, "%s\"%s\"", first ? "" : ",", map[i].name);
            first = false;
        }
    }
    jb_appendf(jb, "]");
}

static void emit_mem_prop_flags(JsonBuf *jb, VkMemoryPropertyFlags flags) {
    jb_appendf(jb, "[");
    bool first = true;
    struct { VkMemoryPropertyFlags bit; const char *name; } map[] = {
        {VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, "DEVICE_LOCAL"},
        {VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT, "HOST_VISIBLE"},
        {VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, "HOST_COHERENT"},
        {VK_MEMORY_PROPERTY_HOST_CACHED_BIT, "HOST_CACHED"},
        {VK_MEMORY_PROPERTY_LAZILY_ALLOCATED_BIT, "LAZILY_ALLOCATED"},
        {VK_MEMORY_PROPERTY_PROTECTED_BIT, "PROTECTED"},
    };
    for (size_t i = 0; i < sizeof(map) / sizeof(map[0]); ++i) {
        if (flags & map[i].bit) {
            jb_appendf(jb, "%s\"%s\"", first ? "" : ",", map[i].name);
            first = false;
        }
    }
    jb_appendf(jb, "]");
}

static void emit_heap_flags(JsonBuf *jb, VkMemoryHeapFlags flags) {
    jb_appendf(jb, "[");
    bool first = true;
    if (flags & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) {
        jb_appendf(jb, "\"DEVICE_LOCAL\"");
        first = false;
    }
    if (flags & VK_MEMORY_HEAP_MULTI_INSTANCE_BIT) {
        jb_appendf(jb, "%s\"MULTI_INSTANCE\"", first ? "" : ",");
    }
    jb_appendf(jb, "]");
}

// ---------------------------------------------------------------------------
// Offscreen 64x64 hardware triangle render & readback test
// ---------------------------------------------------------------------------
static void run_offscreen_render_test(JsonBuf *jb,
                                      VkDevice dev,
                                      const VkDevFns *df,
                                      uint32_t gfx_qfamily,
                                      const VkPhysicalDeviceMemoryProperties *mem_props) {
    const uint32_t W = 64, H = 64;
    const VkDeviceSize buf_size = (VkDeviceSize)W * H * 4;
    VkResult vr = VK_SUCCESS;
    VkQueue queue = VK_NULL_HANDLE;
    VkImage img = VK_NULL_HANDLE;
    VkDeviceMemory img_mem = VK_NULL_HANDLE;
    VkImageView img_view = VK_NULL_HANDLE;
    VkBuffer stage_buf = VK_NULL_HANDLE;
    VkDeviceMemory stage_mem = VK_NULL_HANDLE;
    VkRenderPass rp = VK_NULL_HANDLE;
    VkFramebuffer fb = VK_NULL_HANDLE;
    VkShaderModule vs = VK_NULL_HANDLE, fs = VK_NULL_HANDLE;
    VkPipelineLayout pipe_layout = VK_NULL_HANDLE;
    VkPipeline pipe = VK_NULL_HANDLE;
    VkCommandPool pool = VK_NULL_HANDLE;
    VkCommandBuffer cmd = VK_NULL_HANDLE;
    VkFence fence = VK_NULL_HANDLE;
    uint8_t *pixels = NULL;
    const char *fail_stage = "none";
    uint64_t render_readback_us = 0;

    df->vkGetDeviceQueue(dev, gfx_qfamily, 0, &queue);

    // 1. Offscreen 64x64 R8G8B8A8_UNORM image
    VkImageCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
        .imageType = VK_IMAGE_TYPE_2D,
        .format = VK_FORMAT_R8G8B8A8_UNORM,
        .extent = {W, H, 1},
        .mipLevels = 1,
        .arrayLayers = 1,
        .samples = VK_SAMPLE_COUNT_1_BIT,
        .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
        .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
    };
    if ((vr = df->vkCreateImage(dev, &ici, NULL, &img)) != VK_SUCCESS) { fail_stage = "vkCreateImage"; goto done; }

    VkMemoryRequirements img_req;
    df->vkGetImageMemoryRequirements(dev, img, &img_req);
    uint32_t img_mt = find_mem_type(mem_props, img_req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (img_mt == UINT32_MAX) img_mt = find_mem_type(mem_props, img_req.memoryTypeBits, 0);
    VkMemoryAllocateInfo mai = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .allocationSize = img_req.size,
        .memoryTypeIndex = img_mt,
    };
    if ((vr = df->vkAllocateMemory(dev, &mai, NULL, &img_mem)) != VK_SUCCESS) { fail_stage = "vkAllocateMemory(img)"; goto done; }
    if ((vr = df->vkBindImageMemory(dev, img, img_mem, 0)) != VK_SUCCESS) { fail_stage = "vkBindImageMemory"; goto done; }

    VkImageViewCreateInfo ivci = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,
        .image = img,
        .viewType = VK_IMAGE_VIEW_TYPE_2D,
        .format = VK_FORMAT_R8G8B8A8_UNORM,
        .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1},
    };
    if ((vr = df->vkCreateImageView(dev, &ivci, NULL, &img_view)) != VK_SUCCESS) { fail_stage = "vkCreateImageView"; goto done; }

    // 2. Host-visible staging buffer
    VkBufferCreateInfo bci = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .size = buf_size,
        .usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
    };
    if ((vr = df->vkCreateBuffer(dev, &bci, NULL, &stage_buf)) != VK_SUCCESS) { fail_stage = "vkCreateBuffer"; goto done; }
    VkMemoryRequirements buf_req;
    df->vkGetBufferMemoryRequirements(dev, stage_buf, &buf_req);
    uint32_t stage_mt = find_mem_type(mem_props, buf_req.memoryTypeBits,
                                      VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    if (stage_mt == UINT32_MAX) stage_mt = find_mem_type(mem_props, buf_req.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT);
    VkMemoryAllocateInfo smai = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .allocationSize = buf_req.size,
        .memoryTypeIndex = stage_mt,
    };
    if ((vr = df->vkAllocateMemory(dev, &smai, NULL, &stage_mem)) != VK_SUCCESS) { fail_stage = "vkAllocateMemory(stage)"; goto done; }
    if ((vr = df->vkBindBufferMemory(dev, stage_buf, stage_mem, 0)) != VK_SUCCESS) { fail_stage = "vkBindBufferMemory"; goto done; }

    // 3. Render pass (clear to red, finalLayout = TRANSFER_SRC_OPTIMAL)
    VkAttachmentDescription att = {
        .format = VK_FORMAT_R8G8B8A8_UNORM,
        .samples = VK_SAMPLE_COUNT_1_BIT,
        .loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR,
        .storeOp = VK_ATTACHMENT_STORE_OP_STORE,
        .stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE,
        .stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE,
        .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        .finalLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
    };
    VkAttachmentReference att_ref = {0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL};
    VkSubpassDescription subpass = {
        .pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS,
        .colorAttachmentCount = 1,
        .pColorAttachments = &att_ref,
    };
    VkSubpassDependency dep = {
        .srcSubpass = 0,
        .dstSubpass = VK_SUBPASS_EXTERNAL,
        .srcStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
        .dstStageMask = VK_PIPELINE_STAGE_TRANSFER_BIT,
        .srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
        .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT,
    };
    VkRenderPassCreateInfo rpci = {
        .sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO,
        .attachmentCount = 1,
        .pAttachments = &att,
        .subpassCount = 1,
        .pSubpasses = &subpass,
        .dependencyCount = 1,
        .pDependencies = &dep,
    };
    if ((vr = df->vkCreateRenderPass(dev, &rpci, NULL, &rp)) != VK_SUCCESS) { fail_stage = "vkCreateRenderPass"; goto done; }

    VkFramebufferCreateInfo fbci = {
        .sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO,
        .renderPass = rp,
        .attachmentCount = 1,
        .pAttachments = &img_view,
        .width = W,
        .height = H,
        .layers = 1,
    };
    if ((vr = df->vkCreateFramebuffer(dev, &fbci, NULL, &fb)) != VK_SUCCESS) { fail_stage = "vkCreateFramebuffer"; goto done; }

    // 4. Shaders & Graphics pipeline
    VkShaderModuleCreateInfo vsci = {
        .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize = sizeof(TRI_VERT_SPV),
        .pCode = TRI_VERT_SPV,
    };
    if ((vr = df->vkCreateShaderModule(dev, &vsci, NULL, &vs)) != VK_SUCCESS) { fail_stage = "vkCreateShaderModule(vert)"; goto done; }
    VkShaderModuleCreateInfo fsci = {
        .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize = sizeof(TRI_FRAG_SPV),
        .pCode = TRI_FRAG_SPV,
    };
    if ((vr = df->vkCreateShaderModule(dev, &fsci, NULL, &fs)) != VK_SUCCESS) { fail_stage = "vkCreateShaderModule(frag)"; goto done; }

    VkPipelineLayoutCreateInfo plci = {.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
    if ((vr = df->vkCreatePipelineLayout(dev, &plci, NULL, &pipe_layout)) != VK_SUCCESS) { fail_stage = "vkCreatePipelineLayout"; goto done; }

    VkPipelineShaderStageCreateInfo stages[2] = {
        {.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .stage = VK_SHADER_STAGE_VERTEX_BIT, .module = vs, .pName = "main"},
        {.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .stage = VK_SHADER_STAGE_FRAGMENT_BIT, .module = fs, .pName = "main"},
    };
    VkPipelineVertexInputStateCreateInfo vi = {.sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO};
    VkPipelineInputAssemblyStateCreateInfo ia = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO,
        .topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST,
    };
    VkViewport vp = {0.0f, 0.0f, (float)W, (float)H, 0.0f, 1.0f};
    VkRect2D sc = {{0, 0}, {W, H}};
    VkPipelineViewportStateCreateInfo vps = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO,
        .viewportCount = 1, .pViewports = &vp,
        .scissorCount = 1, .pScissors = &sc,
    };
    VkPipelineRasterizationStateCreateInfo rs = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO,
        .polygonMode = VK_POLYGON_MODE_FILL,
        .cullMode = VK_CULL_MODE_NONE,
        .frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE,
        .lineWidth = 1.0f,
    };
    VkPipelineMultisampleStateCreateInfo ms = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO,
        .rasterizationSamples = VK_SAMPLE_COUNT_1_BIT,
    };
    VkPipelineColorBlendAttachmentState cba = {
        .colorWriteMask = VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT | VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT,
    };
    VkPipelineColorBlendStateCreateInfo cb = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO,
        .attachmentCount = 1,
        .pAttachments = &cba,
    };
    VkGraphicsPipelineCreateInfo gpci = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .stageCount = 2,
        .pStages = stages,
        .pVertexInputState = &vi,
        .pInputAssemblyState = &ia,
        .pViewportState = &vps,
        .pRasterizationState = &rs,
        .pMultisampleState = &ms,
        .pColorBlendState = &cb,
        .layout = pipe_layout,
        .renderPass = rp,
        .subpass = 0,
    };
    if ((vr = df->vkCreateGraphicsPipelines(dev, VK_NULL_HANDLE, 1, &gpci, NULL, &pipe)) != VK_SUCCESS) {
        fail_stage = "vkCreateGraphicsPipelines";
        goto done;
    }

    // 5. Command pool/buffer + record draw + copy
    VkCommandPoolCreateInfo cpci = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .queueFamilyIndex = gfx_qfamily,
    };
    if ((vr = df->vkCreateCommandPool(dev, &cpci, NULL, &pool)) != VK_SUCCESS) { fail_stage = "vkCreateCommandPool"; goto done; }
    VkCommandBufferAllocateInfo cbai = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = pool,
        .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
        .commandBufferCount = 1,
    };
    if ((vr = df->vkAllocateCommandBuffers(dev, &cbai, &cmd)) != VK_SUCCESS) { fail_stage = "vkAllocateCommandBuffers"; goto done; }

    VkCommandBufferBeginInfo cbbi = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
        .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
    };
    if ((vr = df->vkBeginCommandBuffer(cmd, &cbbi)) != VK_SUCCESS) { fail_stage = "vkBeginCommandBuffer"; goto done; }

    VkClearValue clear_val = {.color = {.float32 = {1.0f, 0.0f, 0.0f, 1.0f}}};
    VkRenderPassBeginInfo rpbi = {
        .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
        .renderPass = rp,
        .framebuffer = fb,
        .renderArea = {{0, 0}, {W, H}},
        .clearValueCount = 1,
        .pClearValues = &clear_val,
    };
    df->vkCmdBeginRenderPass(cmd, &rpbi, VK_SUBPASS_CONTENTS_INLINE);
    df->vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe);
    df->vkCmdDraw(cmd, 3, 1, 0, 0);
    df->vkCmdEndRenderPass(cmd);

    VkBufferImageCopy region = {
        .bufferOffset = 0,
        .bufferRowLength = 0,
        .bufferImageHeight = 0,
        .imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
        .imageOffset = {0, 0, 0},
        .imageExtent = {W, H, 1},
    };
    df->vkCmdCopyImageToBuffer(cmd, img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, stage_buf, 1, &region);

    VkBufferMemoryBarrier bmb = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
        .dstAccessMask = VK_ACCESS_HOST_READ_BIT,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .buffer = stage_buf,
        .offset = 0,
        .size = buf_size,
    };
    df->vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                             0, 0, NULL, 1, &bmb, 0, NULL);

    if ((vr = df->vkEndCommandBuffer(cmd)) != VK_SUCCESS) { fail_stage = "vkEndCommandBuffer"; goto done; }

    VkFenceCreateInfo fci = {.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    if ((vr = df->vkCreateFence(dev, &fci, NULL, &fence)) != VK_SUCCESS) { fail_stage = "vkCreateFence"; goto done; }

    uint64_t t0 = now_us();
    VkSubmitInfo si = {
        .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
        .commandBufferCount = 1,
        .pCommandBuffers = &cmd,
    };
    if ((vr = df->vkQueueSubmit(queue, 1, &si, fence)) != VK_SUCCESS) { fail_stage = "vkQueueSubmit"; goto done; }
    if ((vr = df->vkWaitForFences(dev, 1, &fence, VK_TRUE, 5000000000ULL)) != VK_SUCCESS) { fail_stage = "vkWaitForFences"; goto done; }

    void *mapped = NULL;
    if ((vr = df->vkMapMemory(dev, stage_mem, 0, buf_size, 0, &mapped)) != VK_SUCCESS) { fail_stage = "vkMapMemory"; goto done; }
    pixels = (uint8_t *)malloc((size_t)buf_size);
    if (pixels) memcpy(pixels, mapped, (size_t)buf_size);
    df->vkUnmapMemory(dev, stage_mem);
    render_readback_us = now_us() - t0;

done:
    jb_appendf(jb, "{");
    bool ok = (vr == VK_SUCCESS && pixels != NULL);
    jb_kv_bool(jb, "ok", ok, true);
    jb_kv_i32(jb, "vkResult", (int32_t)vr, true);
    jb_appendf(jb, "\"failedStage\":"); jb_str(jb, fail_stage); jb_appendf(jb, ",");
    jb_kv_u32(jb, "width", W, true);
    jb_kv_u32(jb, "height", H, true);
    jb_kv_u64(jb, "renderAndReadbackUs", render_readback_us, true);
    if (ok) {
        uint32_t non_zero = 0, green_px = 0, red_px = 0;
        uint32_t distinct_colors[64];
        uint32_t distinct_cnt = 0;
        for (uint32_t i = 0; i < W * H; ++i) {
            const uint8_t *p = pixels + i * 4;
            uint32_t c = ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | p[3];
            if (c != 0) non_zero++;
            if (p[0] == 0 && p[1] == 255 && p[2] == 0 && p[3] == 255) green_px++;
            if (p[0] == 255 && p[1] == 0 && p[2] == 0 && p[3] == 255) red_px++;
            bool seen = false;
            for (uint32_t k = 0; k < distinct_cnt; ++k) {
                if (distinct_colors[k] == c) { seen = true; break; }
            }
            if (!seen && distinct_cnt < 64) distinct_colors[distinct_cnt++] = c;
        }
        const uint8_t *center = pixels + ((H / 2) * W + (W / 2)) * 4;
        const uint8_t *corner = pixels + 0;
        char hex[65];
        sha256_hex(pixels, (size_t)buf_size, hex);
        jb_appendf(jb, "\"centerPixelRgba\":[%u,%u,%u,%u],", center[0], center[1], center[2], center[3]);
        jb_appendf(jb, "\"cornerPixelRgba\":[%u,%u,%u,%u],", corner[0], corner[1], corner[2], corner[3]);
        jb_kv_u32(jb, "nonZeroPixelCount", non_zero, true);
        jb_kv_u32(jb, "greenPixelCount", green_px, true);
        jb_kv_u32(jb, "redPixelCount", red_px, true);
        jb_kv_u32(jb, "distinctColorCount", distinct_cnt, true);
        jb_appendf(jb, "\"sha256\":"); jb_str(jb, hex);
    } else {
        jb_appendf(jb, "\"centerPixelRgba\":null,\"cornerPixelRgba\":null,\"sha256\":null");
    }
    jb_appendf(jb, "}");

    free(pixels);
    if (fence) df->vkDestroyFence(dev, fence, NULL);
    if (pool) df->vkDestroyCommandPool(dev, pool, NULL);
    if (pipe) df->vkDestroyPipeline(dev, pipe, NULL);
    if (pipe_layout) df->vkDestroyPipelineLayout(dev, pipe_layout, NULL);
    if (fs) df->vkDestroyShaderModule(dev, fs, NULL);
    if (vs) df->vkDestroyShaderModule(dev, vs, NULL);
    if (fb) df->vkDestroyFramebuffer(dev, fb, NULL);
    if (rp) df->vkDestroyRenderPass(dev, rp, NULL);
    if (stage_buf) df->vkDestroyBuffer(dev, stage_buf, NULL);
    if (stage_mem) df->vkFreeMemory(dev, stage_mem, NULL);
    if (img_view) df->vkDestroyImageView(dev, img_view, NULL);
    if (img) df->vkDestroyImage(dev, img, NULL);
    if (img_mem) df->vkFreeMemory(dev, img_mem, NULL);
}

// ---------------------------------------------------------------------------
// External memory smoke tests (OPAQUE_FD + Android HardwareBuffer)
// ---------------------------------------------------------------------------
static void run_external_memory_tests(JsonBuf *jb,
                                      VkDevice dev,
                                      const VkDevFns *df,
                                      const VkPhysicalDeviceMemoryProperties *mem_props,
                                      bool has_ext_fd,
                                      bool has_ahb) {
    jb_appendf(jb, "{");

    // 1. VK_KHR_external_memory_fd (OPAQUE_FD export + re-import)
    jb_appendf(jb, "\"opaqueFd\":{");
    jb_kv_bool(jb, "extensionAdvertised", has_ext_fd, true);
    if (has_ext_fd && df->vkGetMemoryFdKHR) {
        VkExternalMemoryBufferCreateInfo embci = {
            .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_BUFFER_CREATE_INFO,
            .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT,
        };
        VkBufferCreateInfo bci = {
            .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
            .pNext = &embci,
            .size = 65536,
            .usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
            .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
        };
        VkBuffer buf = VK_NULL_HANDLE;
        VkDeviceMemory exp_mem = VK_NULL_HANDLE, imp_mem = VK_NULL_HANDLE;
        VkResult r_buf = df->vkCreateBuffer(dev, &bci, NULL, &buf);
        VkResult r_alloc = VK_ERROR_UNKNOWN, r_export = VK_ERROR_UNKNOWN, r_import = VK_ERROR_UNKNOWN;
        int exported_fd = -1;
        bool fd_valid = false;
        if (r_buf == VK_SUCCESS) {
            VkMemoryRequirements req;
            df->vkGetBufferMemoryRequirements(dev, buf, &req);
            uint32_t mt = find_mem_type(mem_props, req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
            if (mt == UINT32_MAX) mt = find_mem_type(mem_props, req.memoryTypeBits, 0);
            VkExportMemoryAllocateInfo emai = {
                .sType = VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO,
                .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT,
            };
            VkMemoryAllocateInfo mai = {
                .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
                .pNext = &emai,
                .allocationSize = req.size,
                .memoryTypeIndex = mt,
            };
            r_alloc = df->vkAllocateMemory(dev, &mai, NULL, &exp_mem);
            if (r_alloc == VK_SUCCESS) {
                VkMemoryGetFdInfoKHR gfi = {
                    .sType = VK_STRUCTURE_TYPE_MEMORY_GET_FD_INFO_KHR,
                    .memory = exp_mem,
                    .handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT,
                };
                r_export = df->vkGetMemoryFdKHR(dev, &gfi, &exported_fd);
                fd_valid = (r_export == VK_SUCCESS && exported_fd >= 0);
                if (fd_valid) {
                    VkImportMemoryFdInfoKHR imfi = {
                        .sType = VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR,
                        .handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT,
                        .fd = exported_fd,
                    };
                    VkMemoryAllocateInfo imai = {
                        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
                        .pNext = &imfi,
                        .allocationSize = req.size,
                        .memoryTypeIndex = mt,
                    };
                    r_import = df->vkAllocateMemory(dev, &imai, NULL, &imp_mem);
                    if (r_import == VK_SUCCESS) {
                        exported_fd = -1; // ownership transferred to Vulkan
                    }
                }
            }
        }
        if (exported_fd >= 0) close(exported_fd);
        if (imp_mem) df->vkFreeMemory(dev, imp_mem, NULL);
        if (exp_mem) df->vkFreeMemory(dev, exp_mem, NULL);
        if (buf) df->vkDestroyBuffer(dev, buf, NULL);

        jb_kv_i32(jb, "createBufferResult", (int32_t)r_buf, true);
        jb_kv_i32(jb, "allocateExportResult", (int32_t)r_alloc, true);
        jb_kv_i32(jb, "getMemoryFdResult", (int32_t)r_export, true);
        jb_kv_bool(jb, "exportedFdValid", fd_valid, true);
        jb_kv_i32(jb, "importFdAllocateResult", (int32_t)r_import, false);
    } else {
        jb_kv_bool(jb, "tested", false, false);
    }
    jb_appendf(jb, "},");

    // 2. VK_ANDROID_external_memory_android_hardware_buffer (AHB import + export)
    jb_appendf(jb, "\"androidHardwareBuffer\":{");
    jb_kv_bool(jb, "extensionAdvertised", has_ahb, true);
    if (has_ahb && df->vkGetAndroidHardwareBufferPropertiesANDROID && df->vkGetMemoryAndroidHardwareBufferANDROID) {
        // 2a. Import externally allocated AHardwareBuffer into VkImage
        AHardwareBuffer_Desc desc = {
            .width = 64,
            .height = 64,
            .layers = 1,
            .format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM,
            .usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER,
        };
        AHardwareBuffer *ahb_in = NULL;
        int ahb_alloc_rc = AHardwareBuffer_allocate(&desc, &ahb_in);
        VkResult r_props = VK_ERROR_UNKNOWN, r_img = VK_ERROR_UNKNOWN, r_imp = VK_ERROR_UNKNOWN, r_bind = VK_ERROR_UNKNOWN;
        uint64_t props_alloc_size = 0;
        uint32_t props_mt_bits = 0;
        if (ahb_alloc_rc == 0 && ahb_in) {
            VkAndroidHardwareBufferPropertiesANDROID ahb_props = {
                .sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID,
            };
            r_props = df->vkGetAndroidHardwareBufferPropertiesANDROID(dev, ahb_in, &ahb_props);
            props_alloc_size = (uint64_t)ahb_props.allocationSize;
            props_mt_bits = ahb_props.memoryTypeBits;

            VkExternalMemoryImageCreateInfo emici = {
                .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO,
                .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID,
            };
            VkImageCreateInfo ici = {
                .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
                .pNext = &emici,
                .imageType = VK_IMAGE_TYPE_2D,
                .format = VK_FORMAT_R8G8B8A8_UNORM,
                .extent = {64, 64, 1},
                .mipLevels = 1,
                .arrayLayers = 1,
                .samples = VK_SAMPLE_COUNT_1_BIT,
                .tiling = VK_IMAGE_TILING_OPTIMAL,
                .usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
                .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
                .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
            };
            VkImage imp_img = VK_NULL_HANDLE;
            VkDeviceMemory imp_mem = VK_NULL_HANDLE;
            r_img = df->vkCreateImage(dev, &ici, NULL, &imp_img);
            if (r_props == VK_SUCCESS && r_img == VK_SUCCESS) {
                uint32_t mt = find_mem_type(mem_props, props_mt_bits, 0);
                VkImportAndroidHardwareBufferInfoANDROID imp_info = {
                    .sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID,
                    .buffer = ahb_in,
                };
                VkMemoryDedicatedAllocateInfo ded = {
                    .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO,
                    .pNext = &imp_info,
                    .image = imp_img,
                };
                VkMemoryAllocateInfo mai = {
                    .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
                    .pNext = &ded,
                    .allocationSize = ahb_props.allocationSize,
                    .memoryTypeIndex = mt,
                };
                r_imp = df->vkAllocateMemory(dev, &mai, NULL, &imp_mem);
                if (r_imp == VK_SUCCESS) {
                    r_bind = df->vkBindImageMemory(dev, imp_img, imp_mem, 0);
                }
            }
            if (imp_img) df->vkDestroyImage(dev, imp_img, NULL);
            if (imp_mem) df->vkFreeMemory(dev, imp_mem, NULL);
            AHardwareBuffer_release(ahb_in);
        }

        // 2b. Export AHardwareBuffer from Vulkan VkImage
        VkResult r_exp_img = VK_ERROR_UNKNOWN, r_exp_alloc = VK_ERROR_UNKNOWN, r_exp_get = VK_ERROR_UNKNOWN;
        bool exported_ahb_valid = false;
        {
            VkExternalMemoryImageCreateInfo emici = {
                .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO,
                .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID,
            };
            VkImageCreateInfo ici = {
                .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
                .pNext = &emici,
                .imageType = VK_IMAGE_TYPE_2D,
                .format = VK_FORMAT_R8G8B8A8_UNORM,
                .extent = {64, 64, 1},
                .mipLevels = 1,
                .arrayLayers = 1,
                .samples = VK_SAMPLE_COUNT_1_BIT,
                .tiling = VK_IMAGE_TILING_OPTIMAL,
                .usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
                .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
                .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
            };
            VkImage exp_img = VK_NULL_HANDLE;
            VkDeviceMemory exp_mem = VK_NULL_HANDLE;
            r_exp_img = df->vkCreateImage(dev, &ici, NULL, &exp_img);
            if (r_exp_img == VK_SUCCESS) {
                VkMemoryRequirements req;
                df->vkGetImageMemoryRequirements(dev, exp_img, &req);
                uint32_t mt = find_mem_type(mem_props, req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
                if (mt == UINT32_MAX) mt = find_mem_type(mem_props, req.memoryTypeBits, 0);
                VkExportMemoryAllocateInfo emai = {
                    .sType = VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO,
                    .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID,
                };
                VkMemoryDedicatedAllocateInfo ded = {
                    .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO,
                    .pNext = &emai,
                    .image = exp_img,
                };
                VkMemoryAllocateInfo mai = {
                    .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
                    .pNext = &ded,
                    .allocationSize = 0, // spec allows 0 for dedicated AHB export allocation
                    .memoryTypeIndex = mt,
                };
                r_exp_alloc = df->vkAllocateMemory(dev, &mai, NULL, &exp_mem);
                if (r_exp_alloc == VK_SUCCESS) {
                    AHardwareBuffer *ahb_out = NULL;
                    VkMemoryGetAndroidHardwareBufferInfoANDROID ginfo = {
                        .sType = VK_STRUCTURE_TYPE_MEMORY_GET_ANDROID_HARDWARE_BUFFER_INFO_ANDROID,
                        .memory = exp_mem,
                    };
                    r_exp_get = df->vkGetMemoryAndroidHardwareBufferANDROID(dev, &ginfo, &ahb_out);
                    if (r_exp_get == VK_SUCCESS && ahb_out) {
                        exported_ahb_valid = true;
                        AHardwareBuffer_release(ahb_out);
                    }
                }
            }
            if (exp_img) df->vkDestroyImage(dev, exp_img, NULL);
            if (exp_mem) df->vkFreeMemory(dev, exp_mem, NULL);
        }

        jb_kv_i32(jb, "ahbAllocateRc", ahb_alloc_rc, true);
        jb_kv_i32(jb, "getAhbPropertiesResult", (int32_t)r_props, true);
        jb_kv_u64(jb, "ahbAllocationSize", props_alloc_size, true);
        jb_kv_u32(jb, "ahbMemoryTypeBits", props_mt_bits, true);
        jb_kv_i32(jb, "importImageCreateResult", (int32_t)r_img, true);
        jb_kv_i32(jb, "importAllocateResult", (int32_t)r_imp, true);
        jb_kv_i32(jb, "importBindResult", (int32_t)r_bind, true);
        jb_kv_i32(jb, "exportImageCreateResult", (int32_t)r_exp_img, true);
        jb_kv_i32(jb, "exportAllocateResult", (int32_t)r_exp_alloc, true);
        jb_kv_i32(jb, "exportGetAhbResult", (int32_t)r_exp_get, true);
        jb_kv_bool(jb, "exportedAhbValid", exported_ahb_valid, false);
    } else {
        jb_kv_bool(jb, "tested", false, false);
    }
    jb_appendf(jb, "}");
    jb_appendf(jb, "}");
}

// ---------------------------------------------------------------------------
// Main JNI entry point
// ---------------------------------------------------------------------------
JNIEXPORT jstring JNICALL
Java_io_github_nyzeep_orchestella_spike_vkprobe_ProbeActivity_runProbe(
    JNIEnv *env, jclass clazz, jstring jOutPath) {
    (void)clazz;
    const char *out_path = (*env)->GetStringUTFChars(env, jOutPath, NULL);

    JsonBuf jb;
    jb_init(&jb);
    char summary[512];
    snprintf(summary, sizeof(summary), "error: incomplete");

    char selinux[128];
    read_selinux_domain(selinux, sizeof(selinux));
    long page_size = sysconf(_SC_PAGESIZE);
    int api_level = android_get_device_api_level();

    void *vk_lib = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!vk_lib) {
        jb_appendf(&jb, "{\"error\":\"dlopen libvulkan.so failed\",\"deviceAlias\":\"device-4k\"}");
        snprintf(summary, sizeof(summary), "FAIL dlopen libvulkan.so");
        goto write_out;
    }

    VkInstFns fns_storage;
    memset(&fns_storage, 0, sizeof(fns_storage));
    VkInstFns *fns = &fns_storage;
    fns->vkGetInstanceProcAddr = (PFN_vkGetInstanceProcAddr)dlsym(vk_lib, "vkGetInstanceProcAddr");
    if (!fns->vkGetInstanceProcAddr) {
        jb_appendf(&jb, "{\"error\":\"dlsym vkGetInstanceProcAddr failed\",\"deviceAlias\":\"device-4k\"}");
        snprintf(summary, sizeof(summary), "FAIL dlsym vkGetInstanceProcAddr");
        goto write_out;
    }

    LOAD_INST(NULL, vkEnumerateInstanceVersion);
    LOAD_INST(NULL, vkEnumerateInstanceExtensionProperties);
    LOAD_INST(NULL, vkCreateInstance);

    uint32_t inst_ver = VK_API_VERSION_1_0;
    if (fns->vkEnumerateInstanceVersion) {
        fns->vkEnumerateInstanceVersion(&inst_ver);
    }

    uint32_t inst_ext_cnt = 0;
    VkExtensionProperties *inst_exts = NULL;
    if (fns->vkEnumerateInstanceExtensionProperties(NULL, &inst_ext_cnt, NULL) == VK_SUCCESS && inst_ext_cnt > 0) {
        inst_exts = (VkExtensionProperties *)calloc(inst_ext_cnt, sizeof(VkExtensionProperties));
        fns->vkEnumerateInstanceExtensionProperties(NULL, &inst_ext_cnt, inst_exts);
        qsort(inst_exts, inst_ext_cnt, sizeof(VkExtensionProperties), cmp_ext_props);
    }

    // Request highest supported instance API version up to 1.3 (header version)
    uint32_t req_api = inst_ver;
    if (req_api > VK_API_VERSION_1_3) req_api = VK_API_VERSION_1_3;

    VkApplicationInfo app_info = {
        .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
        .pApplicationName = "orchestella-vk-probe",
        .applicationVersion = 1,
        .pEngineName = "spike",
        .engineVersion = 1,
        .apiVersion = req_api,
    };
    VkInstanceCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
        .pApplicationInfo = &app_info,
    };
    VkInstance inst = VK_NULL_HANDLE;
    VkResult vr = fns->vkCreateInstance(&ici, NULL, &inst);
    if (vr != VK_SUCCESS) {
        jb_appendf(&jb, "{\"error\":\"vkCreateInstance failed\",\"vkResult\":%d,\"deviceAlias\":\"device-4k\"}", (int)vr);
        snprintf(summary, sizeof(summary), "FAIL vkCreateInstance=%d", (int)vr);
        free(inst_exts);
        goto write_out;
    }

    LOAD_INST(inst, vkDestroyInstance);
    LOAD_INST(inst, vkEnumeratePhysicalDevices);
    LOAD_INST(inst, vkGetPhysicalDeviceProperties);
    LOAD_INST(inst, vkGetPhysicalDeviceProperties2);
    LOAD_INST(inst, vkGetPhysicalDeviceFeatures);
    LOAD_INST(inst, vkGetPhysicalDeviceFeatures2);
    LOAD_INST(inst, vkGetPhysicalDeviceQueueFamilyProperties);
    LOAD_INST(inst, vkGetPhysicalDeviceMemoryProperties);
    LOAD_INST(inst, vkEnumerateDeviceExtensionProperties);
    LOAD_INST(inst, vkCreateDevice);
    LOAD_INST(inst, vkGetDeviceProcAddr);

    uint32_t pd_cnt = 0;
    fns->vkEnumeratePhysicalDevices(inst, &pd_cnt, NULL);
    VkPhysicalDevice *pds = pd_cnt ? (VkPhysicalDevice *)calloc(pd_cnt, sizeof(VkPhysicalDevice)) : NULL;
    if (pd_cnt) fns->vkEnumeratePhysicalDevices(inst, &pd_cnt, pds);

    jb_appendf(&jb, "{");
    jb_appendf(&jb, "\"ticket\":\"W04-06\",");
    jb_appendf(&jb, "\"deviceAlias\":\"device-4k\",");
    jb_appendf(&jb, "\"loaderLibrary\":\"libvulkan.so\",");
    jb_kv_i32(&jb, "androidApiLevel", api_level, true);
    jb_kv_u64(&jb, "pageSizeBytes", (uint64_t)page_size, true);
    jb_appendf(&jb, "\"selinuxContext\":"); jb_str(&jb, selinux); jb_appendf(&jb, ",");
    jb_appendf(&jb, "\"instanceApiVersion\":\"%u.%u.%u\",",
               VK_API_VERSION_MAJOR(inst_ver), VK_API_VERSION_MINOR(inst_ver), VK_API_VERSION_PATCH(inst_ver));
    jb_kv_u32(&jb, "instanceExtensionCount", inst_ext_cnt, true);
    jb_appendf(&jb, "\"instanceExtensions\":[");
    for (uint32_t i = 0; i < inst_ext_cnt; ++i) {
        jb_appendf(&jb, "%s{\"name\":", i ? "," : "");
        jb_str(&jb, inst_exts[i].extensionName);
        jb_appendf(&jb, ",\"specVersion\":%u}", inst_exts[i].specVersion);
    }
    jb_appendf(&jb, "],");
    jb_kv_u32(&jb, "physicalDeviceCount", pd_cnt, true);

    if (pd_cnt == 0) {
        jb_appendf(&jb, "\"primaryDevice\":null}");
        snprintf(summary, sizeof(summary), "NO_PHYSICAL_DEVICES");
        free(pds);
        free(inst_exts);
        fns->vkDestroyInstance(inst, NULL);
        goto write_out;
    }

    VkPhysicalDevice pd = pds[0];
    VkPhysicalDeviceProperties props;
    memset(&props, 0, sizeof(props));
    fns->vkGetPhysicalDeviceProperties(pd, &props);

    VkPhysicalDeviceFeatures feat10;
    memset(&feat10, 0, sizeof(feat10));
    fns->vkGetPhysicalDeviceFeatures(pd, &feat10);

    uint32_t dev_ext_cnt = 0;
    VkExtensionProperties *dev_exts = NULL;
    if (fns->vkEnumerateDeviceExtensionProperties(pd, NULL, &dev_ext_cnt, NULL) == VK_SUCCESS && dev_ext_cnt > 0) {
        dev_exts = (VkExtensionProperties *)calloc(dev_ext_cnt, sizeof(VkExtensionProperties));
        fns->vkEnumerateDeviceExtensionProperties(pd, NULL, &dev_ext_cnt, dev_exts);
        qsort(dev_exts, dev_ext_cnt, sizeof(VkExtensionProperties), cmp_ext_props);
    }

    uint32_t dev_api = props.apiVersion;
    uint32_t dev_maj = VK_API_VERSION_MAJOR(dev_api);
    uint32_t dev_min = VK_API_VERSION_MINOR(dev_api);
    uint32_t dev_pat = VK_API_VERSION_PATCH(dev_api);

    jb_appendf(&jb, "\"primaryDevice\":{");
    jb_appendf(&jb, "\"apiVersion\":\"%u.%u.%u\",", dev_maj, dev_min, dev_pat);
    jb_kv_u32(&jb, "apiVersionMajor", dev_maj, true);
    jb_kv_u32(&jb, "apiVersionMinor", dev_min, true);
    jb_kv_u32(&jb, "apiVersionPatch", dev_pat, true);
    jb_appendf(&jb, "\"deviceType\":\"%s\",", device_type_str(props.deviceType));

    // Conformance version ONLY from VK_KHR_driver_properties (NEVER driverID/driverName/driverInfo!)
    bool has_drv_props = (dev_api >= VK_API_VERSION_1_2) || has_ext(dev_exts, dev_ext_cnt, "VK_KHR_driver_properties");
    if (has_drv_props && fns->vkGetPhysicalDeviceProperties2) {
        VkPhysicalDeviceDriverProperties dp = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES};
        VkPhysicalDeviceProperties2 p2 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, .pNext = &dp};
        fns->vkGetPhysicalDeviceProperties2(pd, &p2);
        jb_appendf(&jb, "\"conformanceVersion\":\"%u.%u.%u.%u\",",
                   dp.conformanceVersion.major, dp.conformanceVersion.minor,
                   dp.conformanceVersion.subminor, dp.conformanceVersion.patch);
    } else {
        jb_appendf(&jb, "\"conformanceVersion\":null,");
    }

    jb_appendf(&jb, "\"limits\":");
    emit_limits(&jb, &props.limits);
    jb_appendf(&jb, ",");

    jb_appendf(&jb, "\"features10\":");
    emit_features10(&jb, &feat10);
    jb_appendf(&jb, ",");

    // Vulkan 1.1 / 1.2 / 1.3 core feature structs (requires API >= 1.2 for 11/12, >= 1.3 for 13)
    if (fns->vkGetPhysicalDeviceFeatures2 && dev_api >= VK_API_VERSION_1_2) {
        VkPhysicalDeviceVulkan11Features f11 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES};
        VkPhysicalDeviceVulkan12Features f12 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES, .pNext = &f11};
        VkPhysicalDeviceVulkan13Features f13 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES, .pNext = &f12};
        VkPhysicalDeviceFeatures2 f2 = {
            .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2,
            .pNext = (dev_api >= VK_API_VERSION_1_3) ? (void *)&f13 : (void *)&f12,
        };
        fns->vkGetPhysicalDeviceFeatures2(pd, &f2);
        jb_appendf(&jb, "\"features11\":"); emit_features11(&jb, &f11); jb_appendf(&jb, ",");
        jb_appendf(&jb, "\"features12\":"); emit_features12(&jb, &f12); jb_appendf(&jb, ",");
        if (dev_api >= VK_API_VERSION_1_3) {
            jb_appendf(&jb, "\"features13\":"); emit_features13(&jb, &f13); jb_appendf(&jb, ",");
        } else {
            jb_appendf(&jb, "\"features13\":null,");
        }
    } else {
        jb_appendf(&jb, "\"features11\":null,\"features12\":null,\"features13\":null,");
    }

    // Extension-specific feature & property queries (queried individually to avoid pNext conflicts)
    jb_appendf(&jb, "\"extensionFeaturesAndProperties\":{");
    {
        bool adv;
        // VK_KHR_timeline_semaphore
        adv = has_ext(dev_exts, dev_ext_cnt, "VK_KHR_timeline_semaphore");
        jb_appendf(&jb, "\"VK_KHR_timeline_semaphore\":{");
        jb_kv_bool(&jb, "advertised", adv, adv && fns->vkGetPhysicalDeviceFeatures2 != NULL);
        if (adv && fns->vkGetPhysicalDeviceFeatures2) {
            VkPhysicalDeviceTimelineSemaphoreFeatures s = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_TIMELINE_SEMAPHORE_FEATURES};
            VkPhysicalDeviceFeatures2 f2 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = &s};
            fns->vkGetPhysicalDeviceFeatures2(pd, &f2);
            jb_kv_bool(&jb, "timelineSemaphore", s.timelineSemaphore, false);
        }
        jb_appendf(&jb, "},");

        // VK_KHR_dynamic_rendering
        adv = has_ext(dev_exts, dev_ext_cnt, "VK_KHR_dynamic_rendering");
        jb_appendf(&jb, "\"VK_KHR_dynamic_rendering\":{");
        jb_kv_bool(&jb, "advertised", adv, adv && fns->vkGetPhysicalDeviceFeatures2 != NULL);
        if (adv && fns->vkGetPhysicalDeviceFeatures2) {
            VkPhysicalDeviceDynamicRenderingFeatures s = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DYNAMIC_RENDERING_FEATURES};
            VkPhysicalDeviceFeatures2 f2 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = &s};
            fns->vkGetPhysicalDeviceFeatures2(pd, &f2);
            jb_kv_bool(&jb, "dynamicRendering", s.dynamicRendering, false);
        }
        jb_appendf(&jb, "},");

        // VK_EXT_transform_feedback
        adv = has_ext(dev_exts, dev_ext_cnt, "VK_EXT_transform_feedback");
        jb_appendf(&jb, "\"VK_EXT_transform_feedback\":{");
        jb_kv_bool(&jb, "advertised", adv, adv && fns->vkGetPhysicalDeviceFeatures2 != NULL);
        if (adv && fns->vkGetPhysicalDeviceFeatures2) {
            VkPhysicalDeviceTransformFeedbackFeaturesEXT s = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_TRANSFORM_FEEDBACK_FEATURES_EXT};
            VkPhysicalDeviceFeatures2 f2 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = &s};
            fns->vkGetPhysicalDeviceFeatures2(pd, &f2);
            jb_kv_bool(&jb, "transformFeedback", s.transformFeedback, true);
            jb_kv_bool(&jb, "geometryStreams", s.geometryStreams, false);
        }
        jb_appendf(&jb, "},");

        // VK_EXT_robustness2
        adv = has_ext(dev_exts, dev_ext_cnt, "VK_EXT_robustness2");
        jb_appendf(&jb, "\"VK_EXT_robustness2\":{");
        jb_kv_bool(&jb, "advertised", adv, adv && fns->vkGetPhysicalDeviceFeatures2 != NULL);
        if (adv && fns->vkGetPhysicalDeviceFeatures2) {
            VkPhysicalDeviceRobustness2FeaturesEXT s = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ROBUSTNESS_2_FEATURES_EXT};
            VkPhysicalDeviceFeatures2 f2 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = &s};
            fns->vkGetPhysicalDeviceFeatures2(pd, &f2);
            jb_kv_bool(&jb, "robustBufferAccess2", s.robustBufferAccess2, true);
            jb_kv_bool(&jb, "robustImageAccess2", s.robustImageAccess2, true);
            jb_kv_bool(&jb, "nullDescriptor", s.nullDescriptor, false);
        }
        jb_appendf(&jb, "},");

        // VK_EXT_line_rasterization
        adv = has_ext(dev_exts, dev_ext_cnt, "VK_EXT_line_rasterization");
        jb_appendf(&jb, "\"VK_EXT_line_rasterization\":{");
        jb_kv_bool(&jb, "advertised", adv, adv && fns->vkGetPhysicalDeviceFeatures2 != NULL);
        if (adv && fns->vkGetPhysicalDeviceFeatures2) {
            VkPhysicalDeviceLineRasterizationFeaturesEXT s = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_LINE_RASTERIZATION_FEATURES_EXT};
            VkPhysicalDeviceFeatures2 f2 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = &s};
            fns->vkGetPhysicalDeviceFeatures2(pd, &f2);
            jb_kv_bool(&jb, "rectangularLines", s.rectangularLines, true);
            jb_kv_bool(&jb, "bresenhamLines", s.bresenhamLines, true);
            jb_kv_bool(&jb, "smoothLines", s.smoothLines, true);
            jb_kv_bool(&jb, "stippledRectangularLines", s.stippledRectangularLines, true);
            jb_kv_bool(&jb, "stippledBresenhamLines", s.stippledBresenhamLines, true);
            jb_kv_bool(&jb, "stippledSmoothLines", s.stippledSmoothLines, false);
        }
        jb_appendf(&jb, "},");

        // VK_EXT_provoking_vertex
        adv = has_ext(dev_exts, dev_ext_cnt, "VK_EXT_provoking_vertex");
        jb_appendf(&jb, "\"VK_EXT_provoking_vertex\":{");
        jb_kv_bool(&jb, "advertised", adv, adv && fns->vkGetPhysicalDeviceFeatures2 != NULL);
        if (adv && fns->vkGetPhysicalDeviceFeatures2) {
            VkPhysicalDeviceProvokingVertexFeaturesEXT s = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROVOKING_VERTEX_FEATURES_EXT};
            VkPhysicalDeviceFeatures2 f2 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = &s};
            fns->vkGetPhysicalDeviceFeatures2(pd, &f2);
            jb_kv_bool(&jb, "provokingVertexLast", s.provokingVertexLast, true);
            jb_kv_bool(&jb, "transformFeedbackPreservesProvokingVertex", s.transformFeedbackPreservesProvokingVertex, false);
        }
        jb_appendf(&jb, "},");

        // VK_EXT_vertex_attribute_divisor
        adv = has_ext(dev_exts, dev_ext_cnt, "VK_EXT_vertex_attribute_divisor");
        jb_appendf(&jb, "\"VK_EXT_vertex_attribute_divisor\":{");
        jb_kv_bool(&jb, "advertised", adv, adv && fns->vkGetPhysicalDeviceFeatures2 != NULL);
        if (adv && fns->vkGetPhysicalDeviceFeatures2) {
            VkPhysicalDeviceVertexAttributeDivisorFeaturesEXT s = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VERTEX_ATTRIBUTE_DIVISOR_FEATURES_EXT};
            VkPhysicalDeviceFeatures2 f2 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = &s};
            fns->vkGetPhysicalDeviceFeatures2(pd, &f2);
            jb_kv_bool(&jb, "vertexAttributeInstanceRateDivisor", s.vertexAttributeInstanceRateDivisor, true);
            jb_kv_bool(&jb, "vertexAttributeInstanceRateZeroDivisor", s.vertexAttributeInstanceRateZeroDivisor, false);
        }
        jb_appendf(&jb, "},");

        // VK_EXT_custom_border_color
        adv = has_ext(dev_exts, dev_ext_cnt, "VK_EXT_custom_border_color");
        jb_appendf(&jb, "\"VK_EXT_custom_border_color\":{");
        jb_kv_bool(&jb, "advertised", adv, adv && fns->vkGetPhysicalDeviceFeatures2 != NULL);
        if (adv && fns->vkGetPhysicalDeviceFeatures2) {
            VkPhysicalDeviceCustomBorderColorFeaturesEXT s = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_CUSTOM_BORDER_COLOR_FEATURES_EXT};
            VkPhysicalDeviceFeatures2 f2 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = &s};
            fns->vkGetPhysicalDeviceFeatures2(pd, &f2);
            jb_kv_bool(&jb, "customBorderColors", s.customBorderColors, true);
            jb_kv_bool(&jb, "customBorderColorWithoutFormat", s.customBorderColorWithoutFormat, false);
        }
        jb_appendf(&jb, "},");

        // VK_EXT_extended_dynamic_state
        adv = has_ext(dev_exts, dev_ext_cnt, "VK_EXT_extended_dynamic_state");
        jb_appendf(&jb, "\"VK_EXT_extended_dynamic_state\":{");
        jb_kv_bool(&jb, "advertised", adv, adv && fns->vkGetPhysicalDeviceFeatures2 != NULL);
        if (adv && fns->vkGetPhysicalDeviceFeatures2) {
            VkPhysicalDeviceExtendedDynamicStateFeaturesEXT s = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTENDED_DYNAMIC_STATE_FEATURES_EXT};
            VkPhysicalDeviceFeatures2 f2 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = &s};
            fns->vkGetPhysicalDeviceFeatures2(pd, &f2);
            jb_kv_bool(&jb, "extendedDynamicState", s.extendedDynamicState, false);
        }
        jb_appendf(&jb, "},");

        // VK_EXT_extended_dynamic_state2
        adv = has_ext(dev_exts, dev_ext_cnt, "VK_EXT_extended_dynamic_state2");
        jb_appendf(&jb, "\"VK_EXT_extended_dynamic_state2\":{");
        jb_kv_bool(&jb, "advertised", adv, adv && fns->vkGetPhysicalDeviceFeatures2 != NULL);
        if (adv && fns->vkGetPhysicalDeviceFeatures2) {
            VkPhysicalDeviceExtendedDynamicState2FeaturesEXT s = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTENDED_DYNAMIC_STATE_2_FEATURES_EXT};
            VkPhysicalDeviceFeatures2 f2 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = &s};
            fns->vkGetPhysicalDeviceFeatures2(pd, &f2);
            jb_kv_bool(&jb, "extendedDynamicState2", s.extendedDynamicState2, true);
            jb_kv_bool(&jb, "extendedDynamicState2LogicOp", s.extendedDynamicState2LogicOp, true);
            jb_kv_bool(&jb, "extendedDynamicState2PatchControlPoints", s.extendedDynamicState2PatchControlPoints, false);
        }
        jb_appendf(&jb, "},");

        // VK_EXT_extended_dynamic_state3
        adv = has_ext(dev_exts, dev_ext_cnt, "VK_EXT_extended_dynamic_state3");
        jb_appendf(&jb, "\"VK_EXT_extended_dynamic_state3\":{");
        jb_kv_bool(&jb, "advertised", adv, adv && fns->vkGetPhysicalDeviceFeatures2 != NULL);
        if (adv && fns->vkGetPhysicalDeviceFeatures2) {
            VkPhysicalDeviceExtendedDynamicState3FeaturesEXT s = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTENDED_DYNAMIC_STATE_3_FEATURES_EXT};
            VkPhysicalDeviceFeatures2 f2 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = &s};
            fns->vkGetPhysicalDeviceFeatures2(pd, &f2);
            jb_kv_bool(&jb, "extendedDynamicState3TessellationDomainOrigin", s.extendedDynamicState3TessellationDomainOrigin, true);
            jb_kv_bool(&jb, "extendedDynamicState3DepthClampEnable", s.extendedDynamicState3DepthClampEnable, true);
            jb_kv_bool(&jb, "extendedDynamicState3PolygonMode", s.extendedDynamicState3PolygonMode, true);
            jb_kv_bool(&jb, "extendedDynamicState3RasterizationSamples", s.extendedDynamicState3RasterizationSamples, true);
            jb_kv_bool(&jb, "extendedDynamicState3SampleMask", s.extendedDynamicState3SampleMask, true);
            jb_kv_bool(&jb, "extendedDynamicState3AlphaToCoverageEnable", s.extendedDynamicState3AlphaToCoverageEnable, true);
            jb_kv_bool(&jb, "extendedDynamicState3AlphaToOneEnable", s.extendedDynamicState3AlphaToOneEnable, true);
            jb_kv_bool(&jb, "extendedDynamicState3LogicOpEnable", s.extendedDynamicState3LogicOpEnable, true);
            jb_kv_bool(&jb, "extendedDynamicState3ColorBlendEnable", s.extendedDynamicState3ColorBlendEnable, true);
            jb_kv_bool(&jb, "extendedDynamicState3ColorBlendEquation", s.extendedDynamicState3ColorBlendEquation, true);
            jb_kv_bool(&jb, "extendedDynamicState3ColorWriteMask", s.extendedDynamicState3ColorWriteMask, true);
            jb_kv_bool(&jb, "extendedDynamicState3RasterizationStream", s.extendedDynamicState3RasterizationStream, true);
            jb_kv_bool(&jb, "extendedDynamicState3ConservativeRasterizationMode", s.extendedDynamicState3ConservativeRasterizationMode, true);
            jb_kv_bool(&jb, "extendedDynamicState3ExtraPrimitiveOverestimationSize", s.extendedDynamicState3ExtraPrimitiveOverestimationSize, true);
            jb_kv_bool(&jb, "extendedDynamicState3DepthClipEnable", s.extendedDynamicState3DepthClipEnable, true);
            jb_kv_bool(&jb, "extendedDynamicState3SampleLocationsEnable", s.extendedDynamicState3SampleLocationsEnable, true);
            jb_kv_bool(&jb, "extendedDynamicState3ColorBlendAdvanced", s.extendedDynamicState3ColorBlendAdvanced, true);
            jb_kv_bool(&jb, "extendedDynamicState3ProvokingVertexMode", s.extendedDynamicState3ProvokingVertexMode, true);
            jb_kv_bool(&jb, "extendedDynamicState3LineRasterizationMode", s.extendedDynamicState3LineRasterizationMode, true);
            jb_kv_bool(&jb, "extendedDynamicState3LineStippleEnable", s.extendedDynamicState3LineStippleEnable, true);
            jb_kv_bool(&jb, "extendedDynamicState3DepthClipNegativeOneToOne", s.extendedDynamicState3DepthClipNegativeOneToOne, false);
        }
        jb_appendf(&jb, "},");

        // VK_EXT_external_memory_host
        adv = has_ext(dev_exts, dev_ext_cnt, "VK_EXT_external_memory_host");
        jb_appendf(&jb, "\"VK_EXT_external_memory_host\":{");
        jb_kv_bool(&jb, "advertised", adv, adv && fns->vkGetPhysicalDeviceProperties2 != NULL);
        if (adv && fns->vkGetPhysicalDeviceProperties2) {
            VkPhysicalDeviceExternalMemoryHostPropertiesEXT s = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_MEMORY_HOST_PROPERTIES_EXT};
            VkPhysicalDeviceProperties2 p2 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, .pNext = &s};
            fns->vkGetPhysicalDeviceProperties2(pd, &p2);
            jb_kv_u64(&jb, "minImportedHostPointerAlignment", (uint64_t)s.minImportedHostPointerAlignment, false);
        }
        jb_appendf(&jb, "}");
    }
    jb_appendf(&jb, "},");

    // Device extensions (sorted)
    jb_kv_u32(&jb, "deviceExtensionCount", dev_ext_cnt, true);
    jb_appendf(&jb, "\"deviceExtensions\":[");
    for (uint32_t i = 0; i < dev_ext_cnt; ++i) {
        jb_appendf(&jb, "%s{\"name\":", i ? "," : "");
        jb_str(&jb, dev_exts[i].extensionName);
        jb_appendf(&jb, ",\"specVersion\":%u}", dev_exts[i].specVersion);
    }
    jb_appendf(&jb, "],");

    // Queue families
    uint32_t qf_cnt = 0;
    fns->vkGetPhysicalDeviceQueueFamilyProperties(pd, &qf_cnt, NULL);
    VkQueueFamilyProperties *qfs = qf_cnt ? (VkQueueFamilyProperties *)calloc(qf_cnt, sizeof(VkQueueFamilyProperties)) : NULL;
    if (qf_cnt) fns->vkGetPhysicalDeviceQueueFamilyProperties(pd, &qf_cnt, qfs);
    uint32_t gfx_qfamily = UINT32_MAX;
    jb_appendf(&jb, "\"queueFamilies\":[");
    for (uint32_t i = 0; i < qf_cnt; ++i) {
        if (gfx_qfamily == UINT32_MAX && (qfs[i].queueFlags & VK_QUEUE_GRAPHICS_BIT)) {
            gfx_qfamily = i;
        }
        jb_appendf(&jb, "%s{\"index\":%u,\"queueCount\":%u,\"queueFlags\":%u,\"queueFlagNames\":",
                   i ? "," : "", i, qfs[i].queueCount, qfs[i].queueFlags);
        emit_queue_flags(&jb, qfs[i].queueFlags);
        jb_appendf(&jb, ",\"timestampValidBits\":%u}", qfs[i].timestampValidBits);
    }
    jb_appendf(&jb, "],");

    // Memory heaps & types
    VkPhysicalDeviceMemoryProperties mem_props;
    memset(&mem_props, 0, sizeof(mem_props));
    fns->vkGetPhysicalDeviceMemoryProperties(pd, &mem_props);
    jb_appendf(&jb, "\"memoryHeaps\":[");
    for (uint32_t i = 0; i < mem_props.memoryHeapCount; ++i) {
        double mib = (double)mem_props.memoryHeaps[i].size / (1024.0 * 1024.0);
        jb_appendf(&jb, "%s{\"index\":%u,\"sizeBytes\":%llu,\"sizeMiB\":%.2f,\"flags\":%u,\"flagNames\":",
                   i ? "," : "", i, (unsigned long long)mem_props.memoryHeaps[i].size, mib, mem_props.memoryHeaps[i].flags);
        emit_heap_flags(&jb, mem_props.memoryHeaps[i].flags);
        jb_appendf(&jb, "}");
    }
    jb_appendf(&jb, "],");

    jb_appendf(&jb, "\"memoryTypes\":[");
    for (uint32_t i = 0; i < mem_props.memoryTypeCount; ++i) {
        jb_appendf(&jb, "%s{\"index\":%u,\"heapIndex\":%u,\"propertyFlags\":%u,\"propertyFlagNames\":",
                   i ? "," : "", i, mem_props.memoryTypes[i].heapIndex, mem_props.memoryTypes[i].propertyFlags);
        emit_mem_prop_flags(&jb, mem_props.memoryTypes[i].propertyFlags);
        jb_appendf(&jb, "}");
    }
    jb_appendf(&jb, "]}"); // end primaryDevice

    // Create VkDevice for offscreen render + external memory smoke tests
    bool has_ext_fd = has_ext(dev_exts, dev_ext_cnt, "VK_KHR_external_memory_fd");
    bool has_ahb = has_ext(dev_exts, dev_ext_cnt, "VK_ANDROID_external_memory_android_hardware_buffer");
    const char *enable_exts[8];
    uint32_t enable_cnt = 0;
    if (has_ext_fd) enable_exts[enable_cnt++] = "VK_KHR_external_memory_fd";
    if (has_ahb) {
        enable_exts[enable_cnt++] = "VK_ANDROID_external_memory_android_hardware_buffer";
        if (has_ext(dev_exts, dev_ext_cnt, "VK_EXT_queue_family_foreign")) {
            enable_exts[enable_cnt++] = "VK_EXT_queue_family_foreign";
        }
    }

    VkDevice dev = VK_NULL_HANDLE;
    VkResult dev_vr = VK_ERROR_INITIALIZATION_FAILED;
    if (gfx_qfamily != UINT32_MAX) {
        float prio = 1.0f;
        VkDeviceQueueCreateInfo dqci = {
            .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
            .queueFamilyIndex = gfx_qfamily,
            .queueCount = 1,
            .pQueuePriorities = &prio,
        };
        VkDeviceCreateInfo dci = {
            .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
            .queueCreateInfoCount = 1,
            .pQueueCreateInfos = &dqci,
            .enabledExtensionCount = enable_cnt,
            .ppEnabledExtensionNames = enable_exts,
        };
        dev_vr = fns->vkCreateDevice(pd, &dci, NULL, &dev);
        // Fallback without optional extensions if enabling them caused device creation failure
        if (dev_vr != VK_SUCCESS && enable_cnt > 0) {
            dci.enabledExtensionCount = 0;
            dci.ppEnabledExtensionNames = NULL;
            dev_vr = fns->vkCreateDevice(pd, &dci, NULL, &dev);
        }
    }

    if (dev_vr == VK_SUCCESS && dev != VK_NULL_HANDLE) {
        VkDevFns df_storage;
        memset(&df_storage, 0, sizeof(df_storage));
        VkDevFns *df = &df_storage;
        LOAD_DEV(dev, vkDestroyDevice);
        LOAD_DEV(dev, vkGetDeviceQueue);
        LOAD_DEV(dev, vkCreateImage);
        LOAD_DEV(dev, vkDestroyImage);
        LOAD_DEV(dev, vkGetImageMemoryRequirements);
        LOAD_DEV(dev, vkBindImageMemory);
        LOAD_DEV(dev, vkCreateImageView);
        LOAD_DEV(dev, vkDestroyImageView);
        LOAD_DEV(dev, vkCreateBuffer);
        LOAD_DEV(dev, vkDestroyBuffer);
        LOAD_DEV(dev, vkGetBufferMemoryRequirements);
        LOAD_DEV(dev, vkBindBufferMemory);
        LOAD_DEV(dev, vkAllocateMemory);
        LOAD_DEV(dev, vkFreeMemory);
        LOAD_DEV(dev, vkMapMemory);
        LOAD_DEV(dev, vkUnmapMemory);
        LOAD_DEV(dev, vkCreateRenderPass);
        LOAD_DEV(dev, vkDestroyRenderPass);
        LOAD_DEV(dev, vkCreateFramebuffer);
        LOAD_DEV(dev, vkDestroyFramebuffer);
        LOAD_DEV(dev, vkCreateShaderModule);
        LOAD_DEV(dev, vkDestroyShaderModule);
        LOAD_DEV(dev, vkCreatePipelineLayout);
        LOAD_DEV(dev, vkDestroyPipelineLayout);
        LOAD_DEV(dev, vkCreateGraphicsPipelines);
        LOAD_DEV(dev, vkDestroyPipeline);
        LOAD_DEV(dev, vkCreateCommandPool);
        LOAD_DEV(dev, vkDestroyCommandPool);
        LOAD_DEV(dev, vkAllocateCommandBuffers);
        LOAD_DEV(dev, vkBeginCommandBuffer);
        LOAD_DEV(dev, vkEndCommandBuffer);
        LOAD_DEV(dev, vkCmdBeginRenderPass);
        LOAD_DEV(dev, vkCmdEndRenderPass);
        LOAD_DEV(dev, vkCmdBindPipeline);
        LOAD_DEV(dev, vkCmdDraw);
        LOAD_DEV(dev, vkCmdCopyImageToBuffer);
        LOAD_DEV(dev, vkCmdPipelineBarrier);
        LOAD_DEV(dev, vkCreateFence);
        LOAD_DEV(dev, vkDestroyFence);
        LOAD_DEV(dev, vkWaitForFences);
        LOAD_DEV(dev, vkQueueSubmit);
        LOAD_DEV(dev, vkQueueWaitIdle);
        LOAD_DEV(dev, vkGetMemoryFdKHR);
        LOAD_DEV(dev, vkGetAndroidHardwareBufferPropertiesANDROID);
        LOAD_DEV(dev, vkGetMemoryAndroidHardwareBufferANDROID);

        jb_appendf(&jb, ",\"offscreenRenderTest\":");
        run_offscreen_render_test(&jb, dev, df, gfx_qfamily, &mem_props);

        jb_appendf(&jb, ",\"externalMemorySmokeTest\":");
        run_external_memory_tests(&jb, dev, df, &mem_props, has_ext_fd, has_ahb);

        df->vkDestroyDevice(dev, NULL);
    } else {
        jb_appendf(&jb, ",\"offscreenRenderTest\":{\"ok\":false,\"vkResult\":%d,\"failedStage\":\"vkCreateDevice\"}", (int)dev_vr);
        jb_appendf(&jb, ",\"externalMemorySmokeTest\":{\"skipped\":true}");
    }

    jb_appendf(&jb, "}\n");

    snprintf(summary, sizeof(summary),
             "OK api=%u.%u.%u type=%s instExt=%u devExt=%u devCreate=%d",
             dev_maj, dev_min, dev_pat, device_type_str(props.deviceType),
             inst_ext_cnt, dev_ext_cnt, (int)dev_vr);

    free(qfs);
    free(dev_exts);
    free(pds);
    free(inst_exts);
    fns->vkDestroyInstance(inst, NULL);

write_out:
    if (vk_lib) dlclose(vk_lib);
    if (out_path && jb.data) {
        FILE *f = fopen(out_path, "wb");
        if (f) {
            fwrite(jb.data, 1, jb.len, f);
            fclose(f);
            LOGI("Wrote census JSON (%zu bytes)", jb.len);
        } else {
            LOGE("Failed to open output JSON file");
            snprintf(summary, sizeof(summary), "FAIL write output");
        }
    }
    jb_free(&jb);
    (*env)->ReleaseStringUTFChars(env, jOutPath, out_path);
    return (*env)->NewStringUTF(env, summary);
}
