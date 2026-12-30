/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Standalone C11 test. The probe's system loader and stdout are simulated in this translation unit. */
#define _GNU_SOURCE
#include <assert.h>
#include <dlfcn.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

static void *mock_open(const char *name, int flags);
static void *mock_symbol(void *lib, const char *name);
static int mock_close(void *lib);
static ssize_t capture(int fd, const void *bytes, size_t size);

#define dlopen mock_open
#define dlsym mock_symbol
#define dlclose mock_close
#define write capture
#include "src/uml_vk_probe.c"
#undef write
#undef dlclose
#undef dlsym
#undef dlopen

enum { ENABLE = 1, CONTROL = 2, POINT_SIZE = 4 };
enum Query { CORE, KHR, LEGACY, NONE, MODERN };
static struct {
    enum Query query;
    unsigned advertised, values, visited;
    VkResult enumeration;
    unsigned core_calls, v12_nodes, v13_nodes;
} mock;
static char output[16385];

static ssize_t capture(int fd, const void *bytes, size_t size) {
    assert(fd == STDOUT_FILENO && size < sizeof(output));
    memcpy(output, bytes, size);
    output[size] = '\0';
    return (ssize_t)size;
}

static VKAPI_ATTR VkResult VKAPI_CALL create_instance(
        const VkInstanceCreateInfo *ci, const VkAllocationCallbacks *alloc, VkInstance *inst) {
    (void)alloc;
    assert(ci->enabledExtensionCount == 0);
    *inst = (VkInstance)(uintptr_t)1;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL version(uint32_t *api) {
    *api = mock.query == MODERN ? VK_MAKE_API_VERSION(0, 1, 4, 354) : VK_API_VERSION_1_1;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL physical_devices(
        VkInstance inst, uint32_t *count, VkPhysicalDevice *items) {
    assert(inst != VK_NULL_HANDLE);
    *count = 1;
    if (items) *items = (VkPhysicalDevice)(uintptr_t)2;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL properties(VkPhysicalDevice pd, VkPhysicalDeviceProperties *props) {
    assert(pd != VK_NULL_HANDLE);
    version(&props->apiVersion);
    props->deviceType = VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU;
    strcpy(props->deviceName, "private-test-field");
}

static VKAPI_ATTR VkResult VKAPI_CALL extensions(
        VkPhysicalDevice pd, const char *layer, uint32_t *count, VkExtensionProperties *items) {
    assert(pd != VK_NULL_HANDLE && !layer);
    uint32_t n = 1;
    const char *names[3] = {"private-test-field"};
    if (mock.advertised & ENABLE) names[n++] = VK_EXT_DEPTH_CLIP_ENABLE_EXTENSION_NAME;
    if (mock.advertised & CONTROL) names[n++] = VK_EXT_DEPTH_CLIP_CONTROL_EXTENSION_NAME;
    if (items) {
        assert(*count >= n);
        for (uint32_t i = 0; i < n; ++i) strcpy(items[i].extensionName, names[i]);
    }
    *count = n;
    return items ? mock.enumeration : VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL features(VkPhysicalDevice pd, VkPhysicalDeviceFeatures *f) {
    assert(pd != VK_NULL_HANDLE);
    ++mock.core_calls;
    f->tessellationShader = f->geometryShader = f->depthClamp = VK_TRUE;
    f->shaderTessellationAndGeometryPointSize = (mock.values & POINT_SIZE) != 0;
}

static VKAPI_ATTR void VKAPI_CALL features2(VkPhysicalDevice pd, VkPhysicalDeviceFeatures2 *f) {
    features(pd, &f->features);
    for (VkBaseOutStructure *p = f->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES) {
            ++mock.v12_nodes;
        } else if (p->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES) {
            ++mock.v13_nodes;
            ((VkPhysicalDeviceVulkan13Features *)p)->dynamicRendering = VK_TRUE;
        } else if (p->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_ENABLE_FEATURES_EXT) {
            assert((mock.advertised & ENABLE) && !(mock.visited & ENABLE));
            mock.visited |= ENABLE;
            ((VkPhysicalDeviceDepthClipEnableFeaturesEXT *)p)->depthClipEnable = (mock.values & ENABLE) != 0;
        } else if (p->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_CONTROL_FEATURES_EXT) {
            assert((mock.advertised & CONTROL) && !(mock.visited & CONTROL));
            mock.visited |= CONTROL;
            ((VkPhysicalDeviceDepthClipControlFeaturesEXT *)p)->depthClipControl = (mock.values & CONTROL) != 0;
        } else {
            assert(0 && "unadvertised feature queried");
        }
    }
}

static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL resolve(VkInstance inst, const char *name) {
    (void)inst;
    if (!strcmp(name, "vkEnumerateInstanceVersion")) return (PFN_vkVoidFunction)version;
    if (!strcmp(name, "vkCreateInstance")) return (PFN_vkVoidFunction)create_instance;
    if (!strcmp(name, "vkEnumeratePhysicalDevices")) return (PFN_vkVoidFunction)physical_devices;
    if (!strcmp(name, "vkGetPhysicalDeviceProperties")) return (PFN_vkVoidFunction)properties;
    if (!strcmp(name, "vkEnumerateDeviceExtensionProperties")) return (PFN_vkVoidFunction)extensions;
    if (!strcmp(name, "vkGetPhysicalDeviceFeatures") && mock.query != NONE) return (PFN_vkVoidFunction)features;
    if ((!strcmp(name, "vkGetPhysicalDeviceFeatures2") && (mock.query == CORE || mock.query == MODERN)) ||
        (!strcmp(name, "vkGetPhysicalDeviceFeatures2KHR") && mock.query == KHR))
        return (PFN_vkVoidFunction)features2;
    return NULL;
}

static void *mock_open(const char *name, int flags) {
    assert(!strcmp(name, "libvulkan.so") && flags == (RTLD_NOW | RTLD_LOCAL));
    return &mock;
}

static void *mock_symbol(void *lib, const char *name) {
    assert(lib == &mock && !strcmp(name, "vkGetInstanceProcAddr"));
    return (void *)resolve;
}

static int mock_close(void *lib) {
    assert(lib == &mock);
    return 0;
}

static void check_bit(const char *key, const char *ext, unsigned mask, const char *missing) {
    bool core = mask == POINT_SIZE;
    bool listed = !core && (mock.advertised & mask) && mock.enumeration >= VK_SUCCESS;
    bool absent = !core && !listed && mock.enumeration == VK_SUCCESS;
    bool read = core ? mock.query != NONE : listed && mock.query != LEGACY && mock.query != NONE;
    bool present = read && (mock.values & mask);
    char field[96];
    snprintf(field, sizeof(field), "\"%s\": %s,", key, present ? "true" : (absent || read) ? "false" : "null");
    assert(strstr(output, field));
    assert((strstr(missing, key) != NULL) == (read && !present));
    if (ext) assert((strstr(missing, ext) != NULL) == absent);
}

static void exercise(unsigned advertised, unsigned values, enum Query query, VkResult result) {
    memset(&mock, 0, sizeof(mock));
    mock.query = query;
    mock.advertised = advertised;
    mock.values = values;
    mock.enumeration = result;
    output[0] = '\0';
    assert(uml_vk_run_probe(NULL, 4096) == 0);
    assert(mock.core_calls == (query != NONE));
    assert(mock.visited == ((query != LEGACY && query != NONE && result >= VK_SUCCESS) ? advertised : 0));
    assert(mock.v12_nodes == (query == MODERN) && mock.v13_nodes == (query == MODERN));
    assert(!strstr(output, "private-test-field"));
    assert(strstr(output, "\"available\": false")); /* No graphics queue. */
    const char *missing = strstr(output, "\"missingCapabilities\": [");
    assert(missing);
    check_bit("depthClipEnable", VK_EXT_DEPTH_CLIP_ENABLE_EXTENSION_NAME, ENABLE, missing);
    check_bit("depthClipControl", VK_EXT_DEPTH_CLIP_CONTROL_EXTENSION_NAME, CONTROL, missing);
    check_bit("shaderTessellationAndGeometryPointSize", NULL, POINT_SIZE, missing);
}

int main(void) {
    for (unsigned ext = 0; ext < 4; ++ext)
        for (unsigned bits = 0; bits < 8; ++bits)
            exercise(ext, bits, CORE, VK_SUCCESS);
    exercise(ENABLE | CONTROL, CONTROL, KHR, VK_SUCCESS);
    exercise(ENABLE | CONTROL, POINT_SIZE, LEGACY, VK_SUCCESS);
    exercise(ENABLE | CONTROL, 0, NONE, VK_SUCCESS);
    exercise(ENABLE, ENABLE, CORE, VK_INCOMPLETE);
    exercise(CONTROL, CONTROL, CORE, VK_ERROR_INITIALIZATION_FAILED);
    exercise(ENABLE | CONTROL, ENABLE | CONTROL | POINT_SIZE, MODERN, VK_SUCCESS);
    assert(strstr(output, "\"deviceApiVersion\": \"1.4.354\""));
    assert(!strstr(strstr(output, "\"missingCapabilities\""), "VK_KHR_dynamic_rendering"));

    UmlVkProbeCaps caps = {.has_vulkan_loader = true, .has_physical_device = true,
                           .has_graphics_queue = true, .map_memory_smoke_ok = true,
                           .device_api_version = VK_API_VERSION_1_2, .has_graphics_compute_same_family = true,
                           .has_provoking_vertex = true, .has_multi_viewport = true,
                           .has_timeline_semaphore = true, .has_buffer_device_address = true};
    UmlVkProbeClassification cls;
    caps.depth_clip_control = caps.depth_clip_enable =
        caps.shader_tessellation_and_geometry_point_size = UML_VK_FEATURE_UNSUPPORTED;
    uml_vk_probe_classify(&caps, &cls);
    assert(cls.available && !strcmp(cls.tier, "vulkan-native-1.2"));
    caps.has_multi_viewport = false;
    caps.depth_clip_control = caps.depth_clip_enable =
        caps.shader_tessellation_and_geometry_point_size = UML_VK_FEATURE_SUPPORTED;
    uml_vk_probe_classify(&caps, &cls);
    assert(cls.available && !strcmp(cls.tier, "basic-3d"));
    puts("PASS 38 synthetic probe calls and 2 tier checks");
    return 0;
}
