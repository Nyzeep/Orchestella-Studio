// Orchestella W04-06 Track 2 Prototype — Host Vulkan Remoting Daemon (libvk_remote_host.so)
// Independent PIE native executable packaged in lib/arm64-v8a/libvk_remote_host.so.
// Dynamically dlopen("libvulkan.so") ONLY — zero DT_NEEDED libvulkan.so.
// Strictly anonymized: NEVER exposes or logs raw deviceName, vendorID, deviceID,
// driverName, driverInfo, pipelineCacheUUID, deviceUUID, or host paths.
#define _GNU_SOURCE
#define VK_NO_PROTOTYPES

#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>
#include <vulkan/vulkan.h>

#include "../common/vk_remoting_pnext.h"
#include "../common/vk_remoting_proto.h"

static char     g_auth_token[VKREM_TOKEN_HEX_LEN];
static uint64_t g_quota_bytes = 256ULL * 1024ULL * 1024ULL;
static char     g_hostfs_dir[512] = {0};
static atomic_uint g_hostfs_seq = 1;
static pthread_mutex_t g_quota_lock = PTHREAD_MUTEX_INITIALIZER;
static uint64_t g_allocated_bytes = 0;

static void *g_vk_lib = NULL;
static PFN_vkGetInstanceProcAddr g_vkGetInstanceProcAddr = NULL;
static PFN_vkEnumerateInstanceVersion g_vkEnumerateInstanceVersion = NULL;
static PFN_vkCreateInstance g_vkCreateInstance = NULL;

typedef struct {
    PFN_vkDestroyInstance vkDestroyInstance;
    PFN_vkEnumeratePhysicalDevices vkEnumeratePhysicalDevices;
    PFN_vkGetPhysicalDeviceProperties vkGetPhysicalDeviceProperties;
    PFN_vkGetPhysicalDeviceProperties2 vkGetPhysicalDeviceProperties2;
    PFN_vkGetPhysicalDeviceFeatures vkGetPhysicalDeviceFeatures;
    PFN_vkGetPhysicalDeviceFeatures2 vkGetPhysicalDeviceFeatures2;
    PFN_vkGetPhysicalDeviceQueueFamilyProperties vkGetPhysicalDeviceQueueFamilyProperties;
    PFN_vkGetPhysicalDeviceMemoryProperties vkGetPhysicalDeviceMemoryProperties;
    PFN_vkEnumerateDeviceExtensionProperties vkEnumerateDeviceExtensionProperties;
    PFN_vkGetPhysicalDeviceFormatProperties vkGetPhysicalDeviceFormatProperties;
    PFN_vkGetPhysicalDeviceImageFormatProperties vkGetPhysicalDeviceImageFormatProperties;
    PFN_vkGetPhysicalDeviceSparseImageFormatProperties vkGetPhysicalDeviceSparseImageFormatProperties;
    PFN_vkGetPhysicalDeviceMultisamplePropertiesEXT vkGetPhysicalDeviceMultisamplePropertiesEXT;
    PFN_vkCreateDevice vkCreateDevice;
    PFN_vkGetDeviceProcAddr vkGetDeviceProcAddr;
} HostInstFns;

typedef struct {
    PFN_vkDestroyDevice vkDestroyDevice;
    PFN_vkGetDeviceQueue vkGetDeviceQueue;
    PFN_vkDeviceWaitIdle vkDeviceWaitIdle;
    PFN_vkQueueWaitIdle vkQueueWaitIdle;
    PFN_vkAllocateMemory vkAllocateMemory;
    PFN_vkFreeMemory vkFreeMemory;
    PFN_vkMapMemory vkMapMemory;
    PFN_vkUnmapMemory vkUnmapMemory;
    PFN_vkFlushMappedMemoryRanges vkFlushMappedMemoryRanges;
    PFN_vkInvalidateMappedMemoryRanges vkInvalidateMappedMemoryRanges;
    PFN_vkGetDeviceMemoryCommitment vkGetDeviceMemoryCommitment;
    PFN_vkCreateBuffer vkCreateBuffer;
    PFN_vkDestroyBuffer vkDestroyBuffer;
    PFN_vkGetBufferMemoryRequirements vkGetBufferMemoryRequirements;
    PFN_vkBindBufferMemory vkBindBufferMemory;
    PFN_vkGetBufferDeviceAddressKHR vkGetBufferDeviceAddressKHR;
    PFN_vkCreateBufferView vkCreateBufferView;
    PFN_vkDestroyBufferView vkDestroyBufferView;
    PFN_vkCreateImage vkCreateImage;
    PFN_vkDestroyImage vkDestroyImage;
    PFN_vkGetImageMemoryRequirements vkGetImageMemoryRequirements;
    PFN_vkBindImageMemory vkBindImageMemory;
    PFN_vkGetImageSubresourceLayout vkGetImageSubresourceLayout;
    PFN_vkCreateImageView vkCreateImageView;
    PFN_vkDestroyImageView vkDestroyImageView;
    PFN_vkCreateSampler vkCreateSampler;
    PFN_vkDestroySampler vkDestroySampler;
    PFN_vkCreateShaderModule vkCreateShaderModule;
    PFN_vkDestroyShaderModule vkDestroyShaderModule;
    PFN_vkCreateDescriptorSetLayout vkCreateDescriptorSetLayout;
    PFN_vkDestroyDescriptorSetLayout vkDestroyDescriptorSetLayout;
    PFN_vkGetDescriptorSetLayoutSupport vkGetDescriptorSetLayoutSupport;
    PFN_vkCreatePipelineLayout vkCreatePipelineLayout;
    PFN_vkDestroyPipelineLayout vkDestroyPipelineLayout;
    PFN_vkCreateDescriptorPool vkCreateDescriptorPool;
    PFN_vkDestroyDescriptorPool vkDestroyDescriptorPool;
    PFN_vkResetDescriptorPool vkResetDescriptorPool;
    PFN_vkAllocateDescriptorSets vkAllocateDescriptorSets;
    PFN_vkFreeDescriptorSets vkFreeDescriptorSets;
    PFN_vkUpdateDescriptorSets vkUpdateDescriptorSets;
    PFN_vkCreateRenderPass vkCreateRenderPass;
    PFN_vkCreateRenderPass2KHR vkCreateRenderPass2KHR;
    PFN_vkDestroyRenderPass vkDestroyRenderPass;
    PFN_vkGetRenderAreaGranularity vkGetRenderAreaGranularity;
    PFN_vkCreateFramebuffer vkCreateFramebuffer;
    PFN_vkDestroyFramebuffer vkDestroyFramebuffer;
    PFN_vkCreatePipelineCache vkCreatePipelineCache;
    PFN_vkDestroyPipelineCache vkDestroyPipelineCache;
    PFN_vkGetPipelineCacheData vkGetPipelineCacheData;
    PFN_vkMergePipelineCaches vkMergePipelineCaches;
    PFN_vkCreateGraphicsPipelines vkCreateGraphicsPipelines;
    PFN_vkCreateComputePipelines vkCreateComputePipelines;
    PFN_vkDestroyPipeline vkDestroyPipeline;
    PFN_vkCreateCommandPool vkCreateCommandPool;
    PFN_vkDestroyCommandPool vkDestroyCommandPool;
    PFN_vkResetCommandPool vkResetCommandPool;
    PFN_vkAllocateCommandBuffers vkAllocateCommandBuffers;
    PFN_vkFreeCommandBuffers vkFreeCommandBuffers;
    PFN_vkBeginCommandBuffer vkBeginCommandBuffer;
    PFN_vkEndCommandBuffer vkEndCommandBuffer;
    PFN_vkResetCommandBuffer vkResetCommandBuffer;
    PFN_vkCreateFence vkCreateFence;
    PFN_vkDestroyFence vkDestroyFence;
    PFN_vkWaitForFences vkWaitForFences;
    PFN_vkResetFences vkResetFences;
    PFN_vkGetFenceStatus vkGetFenceStatus;
    PFN_vkCreateSemaphore vkCreateSemaphore;
    PFN_vkDestroySemaphore vkDestroySemaphore;
    PFN_vkGetSemaphoreCounterValueKHR vkGetSemaphoreCounterValueKHR;
    PFN_vkWaitSemaphoresKHR vkWaitSemaphoresKHR;
    PFN_vkSignalSemaphoreKHR vkSignalSemaphoreKHR;
    PFN_vkCreateEvent vkCreateEvent;
    PFN_vkDestroyEvent vkDestroyEvent;
    PFN_vkGetEventStatus vkGetEventStatus;
    PFN_vkSetEvent vkSetEvent;
    PFN_vkResetEvent vkResetEvent;
    PFN_vkCreateQueryPool vkCreateQueryPool;
    PFN_vkDestroyQueryPool vkDestroyQueryPool;
    PFN_vkGetQueryPoolResults vkGetQueryPoolResults;
    PFN_vkResetQueryPoolEXT vkResetQueryPoolEXT;
    PFN_vkQueueSubmit vkQueueSubmit;
    PFN_vkQueueSubmit2KHR vkQueueSubmit2KHR;
    // Command buffer recording fns
    PFN_vkCmdBeginRenderPass vkCmdBeginRenderPass;
    PFN_vkCmdNextSubpass vkCmdNextSubpass;
    PFN_vkCmdEndRenderPass vkCmdEndRenderPass;
    PFN_vkCmdBindPipeline vkCmdBindPipeline;
    PFN_vkCmdBindVertexBuffers vkCmdBindVertexBuffers;
    PFN_vkCmdBindVertexBuffers2EXT vkCmdBindVertexBuffers2EXT;
    PFN_vkCmdBindIndexBuffer vkCmdBindIndexBuffer;
    PFN_vkCmdBindDescriptorSets vkCmdBindDescriptorSets;
    PFN_vkCmdPushConstants vkCmdPushConstants;
    PFN_vkCmdPushDescriptorSetKHR vkCmdPushDescriptorSetKHR;
    PFN_vkCmdSetViewport vkCmdSetViewport;
    PFN_vkCmdSetScissor vkCmdSetScissor;
    PFN_vkCmdSetLineWidth vkCmdSetLineWidth;
    PFN_vkCmdSetDepthBias vkCmdSetDepthBias;
    PFN_vkCmdSetBlendConstants vkCmdSetBlendConstants;
    PFN_vkCmdSetDepthBounds vkCmdSetDepthBounds;
    PFN_vkCmdSetStencilCompareMask vkCmdSetStencilCompareMask;
    PFN_vkCmdSetStencilWriteMask vkCmdSetStencilWriteMask;
    PFN_vkCmdSetStencilReference vkCmdSetStencilReference;
    PFN_vkCmdSetCullModeEXT vkCmdSetCullModeEXT;
    PFN_vkCmdSetFrontFaceEXT vkCmdSetFrontFaceEXT;
    PFN_vkCmdSetPrimitiveTopologyEXT vkCmdSetPrimitiveTopologyEXT;
    PFN_vkCmdSetViewportWithCountEXT vkCmdSetViewportWithCountEXT;
    PFN_vkCmdSetScissorWithCountEXT vkCmdSetScissorWithCountEXT;
    PFN_vkCmdSetDepthTestEnableEXT vkCmdSetDepthTestEnableEXT;
    PFN_vkCmdSetDepthWriteEnableEXT vkCmdSetDepthWriteEnableEXT;
    PFN_vkCmdSetDepthCompareOpEXT vkCmdSetDepthCompareOpEXT;
    PFN_vkCmdSetDepthBoundsTestEnableEXT vkCmdSetDepthBoundsTestEnableEXT;
    PFN_vkCmdSetStencilTestEnableEXT vkCmdSetStencilTestEnableEXT;
    PFN_vkCmdSetStencilOpEXT vkCmdSetStencilOpEXT;
    PFN_vkCmdSetLineStippleEXT vkCmdSetLineStippleEXT;
    PFN_vkCmdSetSampleLocationsEXT vkCmdSetSampleLocationsEXT;
    PFN_vkCmdDraw vkCmdDraw;
    PFN_vkCmdDrawIndexed vkCmdDrawIndexed;
    PFN_vkCmdDrawIndirect vkCmdDrawIndirect;
    PFN_vkCmdDrawIndexedIndirect vkCmdDrawIndexedIndirect;
    PFN_vkCmdDrawIndirectCountKHR vkCmdDrawIndirectCountKHR;
    PFN_vkCmdDrawIndexedIndirectCountKHR vkCmdDrawIndexedIndirectCountKHR;
    PFN_vkCmdDispatch vkCmdDispatch;
    PFN_vkCmdDispatchBase vkCmdDispatchBase;
    PFN_vkCmdDispatchIndirect vkCmdDispatchIndirect;
    PFN_vkCmdCopyBuffer vkCmdCopyBuffer;
    PFN_vkCmdCopyImage vkCmdCopyImage;
    PFN_vkCmdBlitImage vkCmdBlitImage;
    PFN_vkCmdCopyBufferToImage vkCmdCopyBufferToImage;
    PFN_vkCmdCopyImageToBuffer vkCmdCopyImageToBuffer;
    PFN_vkCmdResolveImage vkCmdResolveImage;
    PFN_vkCmdClearColorImage vkCmdClearColorImage;
    PFN_vkCmdClearDepthStencilImage vkCmdClearDepthStencilImage;
    PFN_vkCmdClearAttachments vkCmdClearAttachments;
    PFN_vkCmdFillBuffer vkCmdFillBuffer;
    PFN_vkCmdUpdateBuffer vkCmdUpdateBuffer;
    PFN_vkCmdPipelineBarrier vkCmdPipelineBarrier;
    PFN_vkCmdPipelineBarrier2KHR vkCmdPipelineBarrier2KHR;
    PFN_vkCmdSetEvent vkCmdSetEvent;
    PFN_vkCmdResetEvent vkCmdResetEvent;
    PFN_vkCmdBeginQuery vkCmdBeginQuery;
    PFN_vkCmdEndQuery vkCmdEndQuery;
    PFN_vkCmdResetQueryPool vkCmdResetQueryPool;
    PFN_vkCmdWriteTimestamp vkCmdWriteTimestamp;
    PFN_vkCmdCopyQueryPoolResults vkCmdCopyQueryPoolResults;
    PFN_vkCmdExecuteCommands vkCmdExecuteCommands;
    PFN_vkCmdBindTransformFeedbackBuffersEXT vkCmdBindTransformFeedbackBuffersEXT;
    PFN_vkCmdBeginTransformFeedbackEXT vkCmdBeginTransformFeedbackEXT;
    PFN_vkCmdEndTransformFeedbackEXT vkCmdEndTransformFeedbackEXT;
    PFN_vkCmdBeginQueryIndexedEXT vkCmdBeginQueryIndexedEXT;
    PFN_vkCmdEndQueryIndexedEXT vkCmdEndQueryIndexedEXT;
    PFN_vkCmdDrawIndirectByteCountEXT vkCmdDrawIndirectByteCountEXT;
} HostDevFns;

typedef struct HostDevice {
    uint64_t id;
    VkDevice dev;
    VkPhysicalDevice phys;
    VkPhysicalDeviceMemoryProperties mem_props;
    HostDevFns fn;
    struct HostDevice *next;
} HostDevice;

typedef struct HostMem {
    uint64_t id;
    HostDevice *hd;
    VkDeviceMemory mem;
    uint64_t size;
    uint32_t mem_type;
    bool is_coherent;
    void *mapped;
    struct HostMem *next;
} HostMem;

typedef struct {
    uint64_t *vals;
    size_t cap;
    size_t next_id;
} HandleTable;

typedef struct {
    int fd;
    VkInstance inst;
    HostInstFns ifn;
    HandleTable ht;
    HostDevice *devs;
    HostMem *mems;
    uint64_t session_allocated_bytes;
} HostSession;

static uint64_t ht_add(HostSession *s, uint64_t val) {
    if (s->ht.next_id >= s->ht.cap) {
        size_t nc = s->ht.cap ? s->ht.cap * 2 : 1024;
        uint64_t *nv = (uint64_t *)realloc(s->ht.vals, nc * sizeof(uint64_t));
        if (!nv) return 0;
        memset(nv + s->ht.cap, 0, (nc - s->ht.cap) * sizeof(uint64_t));
        s->ht.vals = nv;
        s->ht.cap = nc;
    }
    uint64_t id = (uint64_t)s->ht.next_id++;
    s->ht.vals[id] = val;
    return id;
}

static uint64_t ht_get(const HostSession *s, uint64_t id) {
    if (id == 0 || id >= s->ht.next_id) return 0;
    return s->ht.vals[id];
}

static void ht_del(HostSession *s, uint64_t id) {
    if (id > 0 && id < s->ht.next_id) s->ht.vals[id] = 0;
}

static HostDevice *find_dev(HostSession *s, uint64_t dev_id) {
    for (HostDevice *d = s->devs; d; d = d->next) {
        if (d->id == dev_id) return d;
    }
    return NULL;
}

static HostMem *find_mem(HostSession *s, uint64_t mem_id) {
    for (HostMem *m = s->mems; m; m = m->next) {
        if (m->id == mem_id) return m;
    }
    return NULL;
}

// ---------------------------------------------------------------------------
// Strict anonymization helpers (NEVER leak hardware/vendor/driver IDs or names)
// ---------------------------------------------------------------------------
static const uint8_t ANON_UUID[VK_UUID_SIZE] = {
    0x4F,0x52,0x43,0x48,0x45,0x53,0x54,0x45,0x4C,0x4C,0x41,0x56,0x4B,0x30,0x30,0x32
};

static void sanitize_phys_props(VkPhysicalDeviceProperties *p) {
    p->driverVersion = VK_MAKE_VERSION(1, 0, 0);
    p->vendorID = 0x1AF4u;
    p->deviceID = 0x0001u;
    memset(p->deviceName, 0, sizeof(p->deviceName));
    snprintf(p->deviceName, sizeof(p->deviceName), "Orchestella Virtual Vulkan GPU (Host NDK)");
    memcpy(p->pipelineCacheUUID, ANON_UUID, VK_UUID_SIZE);
}

static void sanitize_prop_pnext_node(VkBaseOutStructure *node) {
    switch (node->sType) {
    case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES: {
        VkPhysicalDeviceDriverProperties *dp = (VkPhysicalDeviceDriverProperties *)node;
        dp->driverID = (VkDriverId)0;
        memset(dp->driverName, 0, sizeof(dp->driverName));
        snprintf(dp->driverName, sizeof(dp->driverName), "Orchestella Virtual Vulkan Host");
        memset(dp->driverInfo, 0, sizeof(dp->driverInfo));
        snprintf(dp->driverInfo, sizeof(dp->driverInfo), "Orchestella Track2 Remoting Proxy");
        break;
    }
    case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ID_PROPERTIES: {
        VkPhysicalDeviceIDProperties *ip = (VkPhysicalDeviceIDProperties *)node;
        memcpy(ip->deviceUUID, ANON_UUID, VK_UUID_SIZE);
        memcpy(ip->driverUUID, ANON_UUID, VK_UUID_SIZE);
        memset(ip->deviceLUID, 0, VK_LUID_SIZE);
        ip->deviceLUIDValid = VK_FALSE;
        break;
    }
    case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_PROPERTIES: {
        VkPhysicalDeviceVulkan11Properties *p11 = (VkPhysicalDeviceVulkan11Properties *)node;
        memcpy(p11->deviceUUID, ANON_UUID, VK_UUID_SIZE);
        memcpy(p11->driverUUID, ANON_UUID, VK_UUID_SIZE);
        memset(p11->deviceLUID, 0, VK_LUID_SIZE);
        p11->deviceLUIDValid = VK_FALSE;
        break;
    }
    case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_PROPERTIES: {
        VkPhysicalDeviceVulkan12Properties *p12 = (VkPhysicalDeviceVulkan12Properties *)node;
        p12->driverID = (VkDriverId)0;
        memset(p12->driverName, 0, sizeof(p12->driverName));
        snprintf(p12->driverName, sizeof(p12->driverName), "Orchestella Virtual Vulkan Host");
        memset(p12->driverInfo, 0, sizeof(p12->driverInfo));
        snprintf(p12->driverInfo, sizeof(p12->driverInfo), "Orchestella Track2 Remoting Proxy");
        break;
    }
    default:
        break;
    }
}

static bool load_host_vulkan(void) {
    g_vk_lib = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!g_vk_lib) {
        fprintf(stderr, "vk_remote_host: dlopen(libvulkan.so) failed: %s\n", dlerror());
        return false;
    }
    g_vkGetInstanceProcAddr = (PFN_vkGetInstanceProcAddr)dlsym(g_vk_lib, "vkGetInstanceProcAddr");
    if (!g_vkGetInstanceProcAddr) {
        fprintf(stderr, "vk_remote_host: dlsym(vkGetInstanceProcAddr) failed\n");
        return false;
    }
    g_vkEnumerateInstanceVersion =
        (PFN_vkEnumerateInstanceVersion)g_vkGetInstanceProcAddr(VK_NULL_HANDLE, "vkEnumerateInstanceVersion");
    g_vkCreateInstance =
        (PFN_vkCreateInstance)g_vkGetInstanceProcAddr(VK_NULL_HANDLE, "vkCreateInstance");
    return g_vkCreateInstance != NULL;
}

static void load_inst_fns(VkInstance inst, HostInstFns *f) {
    memset(f, 0, sizeof(*f));
#define LI(n) f->n = (PFN_##n)g_vkGetInstanceProcAddr(inst, #n)
    LI(vkDestroyInstance);
    LI(vkEnumeratePhysicalDevices);
    LI(vkGetPhysicalDeviceProperties);
    LI(vkGetPhysicalDeviceProperties2);
    if (!f->vkGetPhysicalDeviceProperties2)
        f->vkGetPhysicalDeviceProperties2 = (PFN_vkGetPhysicalDeviceProperties2)g_vkGetInstanceProcAddr(inst, "vkGetPhysicalDeviceProperties2KHR");
    LI(vkGetPhysicalDeviceFeatures);
    LI(vkGetPhysicalDeviceFeatures2);
    if (!f->vkGetPhysicalDeviceFeatures2)
        f->vkGetPhysicalDeviceFeatures2 = (PFN_vkGetPhysicalDeviceFeatures2)g_vkGetInstanceProcAddr(inst, "vkGetPhysicalDeviceFeatures2KHR");
    LI(vkGetPhysicalDeviceQueueFamilyProperties);
    LI(vkGetPhysicalDeviceMemoryProperties);
    LI(vkEnumerateDeviceExtensionProperties);
    LI(vkGetPhysicalDeviceFormatProperties);
    LI(vkGetPhysicalDeviceImageFormatProperties);
    LI(vkGetPhysicalDeviceSparseImageFormatProperties);
    LI(vkGetPhysicalDeviceMultisamplePropertiesEXT);
    LI(vkCreateDevice);
    LI(vkGetDeviceProcAddr);
#undef LI
}

static void load_dev_fns(HostInstFns *ifn, VkDevice dev, HostDevFns *f) {
    memset(f, 0, sizeof(*f));
#define LD(n) f->n = (PFN_##n)ifn->vkGetDeviceProcAddr(dev, #n)
#define LD2(field, a, b) do { \
    f->field = (PFN_##field)ifn->vkGetDeviceProcAddr(dev, #a); \
    if (!f->field) f->field = (PFN_##field)ifn->vkGetDeviceProcAddr(dev, #b); \
} while (0)
    LD(vkDestroyDevice); LD(vkGetDeviceQueue); LD(vkDeviceWaitIdle); LD(vkQueueWaitIdle);
    LD(vkAllocateMemory); LD(vkFreeMemory); LD(vkMapMemory); LD(vkUnmapMemory);
    LD(vkFlushMappedMemoryRanges); LD(vkInvalidateMappedMemoryRanges); LD(vkGetDeviceMemoryCommitment);
    LD(vkCreateBuffer); LD(vkDestroyBuffer); LD(vkGetBufferMemoryRequirements); LD(vkBindBufferMemory);
    LD2(vkGetBufferDeviceAddressKHR, vkGetBufferDeviceAddress, vkGetBufferDeviceAddressKHR);
    LD(vkCreateBufferView); LD(vkDestroyBufferView);
    LD(vkCreateImage); LD(vkDestroyImage); LD(vkGetImageMemoryRequirements); LD(vkBindImageMemory);
    LD(vkGetImageSubresourceLayout); LD(vkCreateImageView); LD(vkDestroyImageView);
    LD(vkCreateSampler); LD(vkDestroySampler);
    LD(vkCreateShaderModule); LD(vkDestroyShaderModule);
    LD(vkCreateDescriptorSetLayout); LD(vkDestroyDescriptorSetLayout); LD(vkGetDescriptorSetLayoutSupport);
    LD(vkCreatePipelineLayout); LD(vkDestroyPipelineLayout);
    LD(vkCreateDescriptorPool); LD(vkDestroyDescriptorPool); LD(vkResetDescriptorPool);
    LD(vkAllocateDescriptorSets); LD(vkFreeDescriptorSets); LD(vkUpdateDescriptorSets);
    LD(vkCreateRenderPass);
    LD2(vkCreateRenderPass2KHR, vkCreateRenderPass2, vkCreateRenderPass2KHR);
    LD(vkDestroyRenderPass); LD(vkGetRenderAreaGranularity);
    LD(vkCreateFramebuffer); LD(vkDestroyFramebuffer);
    LD(vkCreatePipelineCache); LD(vkDestroyPipelineCache); LD(vkGetPipelineCacheData); LD(vkMergePipelineCaches);
    LD(vkCreateGraphicsPipelines); LD(vkCreateComputePipelines); LD(vkDestroyPipeline);
    LD(vkCreateCommandPool); LD(vkDestroyCommandPool); LD(vkResetCommandPool);
    LD(vkAllocateCommandBuffers); LD(vkFreeCommandBuffers);
    LD(vkBeginCommandBuffer); LD(vkEndCommandBuffer); LD(vkResetCommandBuffer);
    LD(vkCreateFence); LD(vkDestroyFence); LD(vkWaitForFences); LD(vkResetFences); LD(vkGetFenceStatus);
    LD(vkCreateSemaphore); LD(vkDestroySemaphore);
    LD2(vkGetSemaphoreCounterValueKHR, vkGetSemaphoreCounterValue, vkGetSemaphoreCounterValueKHR);
    LD2(vkWaitSemaphoresKHR, vkWaitSemaphores, vkWaitSemaphoresKHR);
    LD2(vkSignalSemaphoreKHR, vkSignalSemaphore, vkSignalSemaphoreKHR);
    LD(vkCreateEvent); LD(vkDestroyEvent); LD(vkGetEventStatus); LD(vkSetEvent); LD(vkResetEvent);
    LD(vkCreateQueryPool); LD(vkDestroyQueryPool); LD(vkGetQueryPoolResults);
    LD2(vkResetQueryPoolEXT, vkResetQueryPool, vkResetQueryPoolEXT);
    LD(vkQueueSubmit);
    LD2(vkQueueSubmit2KHR, vkQueueSubmit2, vkQueueSubmit2KHR);
    LD(vkCmdBeginRenderPass); LD(vkCmdNextSubpass); LD(vkCmdEndRenderPass);
    LD(vkCmdBindPipeline); LD(vkCmdBindVertexBuffers);
    LD2(vkCmdBindVertexBuffers2EXT, vkCmdBindVertexBuffers2, vkCmdBindVertexBuffers2EXT);
    LD(vkCmdBindIndexBuffer); LD(vkCmdBindDescriptorSets); LD(vkCmdPushConstants);
    LD(vkCmdPushDescriptorSetKHR);
    LD(vkCmdSetViewport); LD(vkCmdSetScissor); LD(vkCmdSetLineWidth); LD(vkCmdSetDepthBias);
    LD(vkCmdSetBlendConstants); LD(vkCmdSetDepthBounds);
    LD(vkCmdSetStencilCompareMask); LD(vkCmdSetStencilWriteMask); LD(vkCmdSetStencilReference);
    LD2(vkCmdSetCullModeEXT, vkCmdSetCullMode, vkCmdSetCullModeEXT);
    LD2(vkCmdSetFrontFaceEXT, vkCmdSetFrontFace, vkCmdSetFrontFaceEXT);
    LD2(vkCmdSetPrimitiveTopologyEXT, vkCmdSetPrimitiveTopology, vkCmdSetPrimitiveTopologyEXT);
    LD2(vkCmdSetViewportWithCountEXT, vkCmdSetViewportWithCount, vkCmdSetViewportWithCountEXT);
    LD2(vkCmdSetScissorWithCountEXT, vkCmdSetScissorWithCount, vkCmdSetScissorWithCountEXT);
    LD2(vkCmdSetDepthTestEnableEXT, vkCmdSetDepthTestEnable, vkCmdSetDepthTestEnableEXT);
    LD2(vkCmdSetDepthWriteEnableEXT, vkCmdSetDepthWriteEnable, vkCmdSetDepthWriteEnableEXT);
    LD2(vkCmdSetDepthCompareOpEXT, vkCmdSetDepthCompareOp, vkCmdSetDepthCompareOpEXT);
    LD2(vkCmdSetDepthBoundsTestEnableEXT, vkCmdSetDepthBoundsTestEnable, vkCmdSetDepthBoundsTestEnableEXT);
    LD2(vkCmdSetStencilTestEnableEXT, vkCmdSetStencilTestEnable, vkCmdSetStencilTestEnableEXT);
    LD2(vkCmdSetStencilOpEXT, vkCmdSetStencilOp, vkCmdSetStencilOpEXT);
    LD(vkCmdSetLineStippleEXT);
    LD(vkCmdSetSampleLocationsEXT);
    LD(vkCmdDraw); LD(vkCmdDrawIndexed); LD(vkCmdDrawIndirect); LD(vkCmdDrawIndexedIndirect);
    LD2(vkCmdDrawIndirectCountKHR, vkCmdDrawIndirectCount, vkCmdDrawIndirectCountKHR);
    LD2(vkCmdDrawIndexedIndirectCountKHR, vkCmdDrawIndexedIndirectCount, vkCmdDrawIndexedIndirectCountKHR);
    LD(vkCmdDispatch); LD(vkCmdDispatchBase); LD(vkCmdDispatchIndirect);
    LD(vkCmdCopyBuffer); LD(vkCmdCopyImage); LD(vkCmdBlitImage);
    LD(vkCmdCopyBufferToImage); LD(vkCmdCopyImageToBuffer); LD(vkCmdResolveImage);
    LD(vkCmdClearColorImage); LD(vkCmdClearDepthStencilImage); LD(vkCmdClearAttachments);
    LD(vkCmdFillBuffer); LD(vkCmdUpdateBuffer);
    LD(vkCmdPipelineBarrier);
    LD2(vkCmdPipelineBarrier2KHR, vkCmdPipelineBarrier2, vkCmdPipelineBarrier2KHR);
    LD(vkCmdSetEvent); LD(vkCmdResetEvent);
    LD(vkCmdBeginQuery); LD(vkCmdEndQuery); LD(vkCmdResetQueryPool);
    LD(vkCmdWriteTimestamp); LD(vkCmdCopyQueryPoolResults); LD(vkCmdExecuteCommands);
    LD(vkCmdBindTransformFeedbackBuffersEXT); LD(vkCmdBeginTransformFeedbackEXT);
    LD(vkCmdEndTransformFeedbackEXT); LD(vkCmdBeginQueryIndexedEXT);
    LD(vkCmdEndQueryIndexedEXT); LD(vkCmdDrawIndirectByteCountEXT);
#undef LD
#undef LD2
}

#include "vk_remote_host_cmd.inc"

// Helper: write all bytes to a hostfs file atomically (write temp then rename, or direct create)
static bool hostfs_write_file(const char *path, const void *data, size_t len) {
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    if (fd < 0) return false;
    const uint8_t *p = (const uint8_t *)data;
    size_t off = 0;
    while (off < len) {
        ssize_t w = write(fd, p + off, len - off);
        if (w < 0) {
            if (errno == EINTR) continue;
            close(fd);
            return false;
        }
        off += (size_t)w;
    }
    close(fd);
    return true;
}

static bool hostfs_read_file(const char *path, void *dst, size_t len) {
    int fd = open(path, O_RDONLY);
    if (fd < 0) return false;
    uint8_t *p = (uint8_t *)dst;
    size_t off = 0;
    while (off < len) {
        ssize_t n = read(fd, p + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            close(fd);
            return false;
        }
        if (n == 0) { close(fd); return false; }
        off += (size_t)n;
    }
    close(fd);
    unlink(path);
    return true;
}

static bool ct_eq(const char *a, const char *b, size_t n) {
    uint8_t diff = 0;
    for (size_t i = 0; i < n; ++i) diff |= (uint8_t)(a[i] ^ b[i]);
    return diff == 0;
}

static VkResult handle_rpc(HostSession *s, uint32_t opcode, uint32_t req_flags,
                           const uint8_t *req_data, size_t req_len, RemBuf *resp, uint32_t *resp_flags) {
    RemReader r;
    rr_init(&r, req_data, req_len);
    *resp_flags = 0;

    switch (opcode) {
    case OP_ENUMERATE_INSTANCE_VERSION: {
        uint32_t ver = VK_API_VERSION_1_0;
        if (g_vkEnumerateInstanceVersion) g_vkEnumerateInstanceVersion(&ver);
        // Clamp instance version to 1.1 if needed? No, advertise real host instance version (1.3.0)
        // and physicalDevice apiVersion (1.1.128) cleanly!
        rb_u32(resp, ver);
        return VK_SUCCESS;
    }
    case OP_CREATE_INSTANCE: {
        uint32_t api_ver = rr_u32(&r);
        uint32_t ext_cnt = rr_u32(&r);
        const char **exts = NULL;
        char **ext_strs = NULL;
        uint32_t kept = 0;
        if (ext_cnt > 0 && ext_cnt <= 64) {
            exts = (const char **)calloc(ext_cnt, sizeof(char *));
            ext_strs = (char **)calloc(ext_cnt, sizeof(char *));
            for (uint32_t i = 0; i < ext_cnt; ++i) {
                ext_strs[i] = rr_str_dup(&r);
                if (!ext_strs[i]) continue;
                // Only forward safe headless/capability instance extensions supported on Android
                if (strcmp(ext_strs[i], VK_KHR_GET_PHYSICAL_DEVICE_PROPERTIES_2_EXTENSION_NAME) == 0 ||
                    strcmp(ext_strs[i], VK_KHR_EXTERNAL_MEMORY_CAPABILITIES_EXTENSION_NAME) == 0 ||
                    strcmp(ext_strs[i], VK_KHR_EXTERNAL_SEMAPHORE_CAPABILITIES_EXTENSION_NAME) == 0 ||
                    strcmp(ext_strs[i], VK_KHR_EXTERNAL_FENCE_CAPABILITIES_EXTENSION_NAME) == 0 ||
                    strcmp(ext_strs[i], VK_KHR_DEVICE_GROUP_CREATION_EXTENSION_NAME) == 0) {
                    exts[kept++] = ext_strs[i];
                }
            }
        }
        VkApplicationInfo app = {
            .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
            .pApplicationName = "OrchestellaTrack2Remote",
            .applicationVersion = VK_MAKE_VERSION(1, 0, 0),
            .pEngineName = "OrchestellaTrack2",
            .engineVersion = VK_MAKE_VERSION(1, 0, 0),
            .apiVersion = api_ver ? api_ver : VK_API_VERSION_1_1,
        };
        VkInstanceCreateInfo ici = {
            .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
            .pApplicationInfo = &app,
            .enabledExtensionCount = kept,
            .ppEnabledExtensionNames = kept ? exts : NULL,
        };
        VkInstance inst = VK_NULL_HANDLE;
        VkResult vr = g_vkCreateInstance(&ici, NULL, &inst);
        if (vr == VK_SUCCESS) {
            s->inst = inst;
            load_inst_fns(inst, &s->ifn);
            uint64_t id = ht_add(s, (uint64_t)(uintptr_t)inst);
            rb_u64(resp, id);
        }
        if (ext_strs) {
            for (uint32_t i = 0; i < ext_cnt; ++i) free(ext_strs[i]);
            free(ext_strs);
        }
        free(exts);
        return vr;
    }
    case OP_DESTROY_INSTANCE: {
        uint64_t id = rr_u64(&r);
        VkInstance inst = (VkInstance)(uintptr_t)ht_get(s, id);
        if (inst && s->ifn.vkDestroyInstance) {
            s->ifn.vkDestroyInstance(inst, NULL);
            if (s->inst == inst) s->inst = VK_NULL_HANDLE;
        }
        ht_del(s, id);
        return VK_SUCCESS;
    }
    case OP_ENUMERATE_PHYSICAL_DEVICES: {
        uint64_t inst_id = rr_u64(&r);
        VkInstance inst = (VkInstance)(uintptr_t)ht_get(s, inst_id);
        if (!inst) return VK_ERROR_INITIALIZATION_FAILED;
        uint32_t cnt = 0;
        VkResult vr = s->ifn.vkEnumeratePhysicalDevices(inst, &cnt, NULL);
        if (vr != VK_SUCCESS) return vr;
        if (cnt > 16) cnt = 16;
        VkPhysicalDevice pds[16];
        vr = s->ifn.vkEnumeratePhysicalDevices(inst, &cnt, pds);
        if (vr != VK_SUCCESS && vr != VK_INCOMPLETE) return vr;
        rb_u32(resp, cnt);
        for (uint32_t i = 0; i < cnt; ++i) {
            rb_u64(resp, ht_add(s, (uint64_t)(uintptr_t)pds[i]));
        }
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_PROPERTIES: {
        VkPhysicalDevice pd = (VkPhysicalDevice)(uintptr_t)ht_get(s, rr_u64(&r));
        if (!pd) return VK_ERROR_INITIALIZATION_FAILED;
        VkPhysicalDeviceProperties props;
        memset(&props, 0, sizeof(props));
        s->ifn.vkGetPhysicalDeviceProperties(pd, &props);
        sanitize_phys_props(&props);
        rb_write(resp, &props, sizeof(props));
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_PROPERTIES2: {
        VkPhysicalDevice pd = (VkPhysicalDevice)(uintptr_t)ht_get(s, rr_u64(&r));
        if (!pd) return VK_ERROR_INITIALIZATION_FAILED;
        uint32_t pnext_cnt = rr_u32(&r);
        if (pnext_cnt > 64) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkPhysicalDeviceProperties2 p2 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2 };
        void *nodes[64] = {0};
        size_t sizes[64] = {0};
        VkStructureType types[64] = {0};
        uint32_t built = 0;
        VkBaseOutStructure *tail = (VkBaseOutStructure *)&p2;
        for (uint32_t i = 0; i < pnext_cnt; ++i) {
            VkStructureType st = (VkStructureType)rr_u32(&r);
            size_t sz = vkrem_property_struct_size(st);
            if (sz > 0) {
                void *mem = calloc(1, sz);
                if (!mem) break;
                ((VkBaseOutStructure *)mem)->sType = st;
                tail->pNext = (VkBaseOutStructure *)mem;
                tail = (VkBaseOutStructure *)mem;
                nodes[built] = mem;
                sizes[built] = sz;
                types[built] = st;
                built++;
            }
        }
        if (s->ifn.vkGetPhysicalDeviceProperties2) {
            s->ifn.vkGetPhysicalDeviceProperties2(pd, &p2);
        } else {
            s->ifn.vkGetPhysicalDeviceProperties(pd, &p2.properties);
        }
        sanitize_phys_props(&p2.properties);
        rb_write(resp, &p2.properties, sizeof(p2.properties));
        rb_u32(resp, built);
        for (uint32_t i = 0; i < built; ++i) {
            sanitize_prop_pnext_node((VkBaseOutStructure *)nodes[i]);
            ((VkBaseOutStructure *)nodes[i])->pNext = NULL;
            rb_u32(resp, (uint32_t)types[i]);
            rb_u32(resp, (uint32_t)sizes[i]);
            rb_write(resp, nodes[i], sizes[i]);
            free(nodes[i]);
        }
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_FEATURES: {
        VkPhysicalDevice pd = (VkPhysicalDevice)(uintptr_t)ht_get(s, rr_u64(&r));
        if (!pd) return VK_ERROR_INITIALIZATION_FAILED;
        VkPhysicalDeviceFeatures f;
        memset(&f, 0, sizeof(f));
        s->ifn.vkGetPhysicalDeviceFeatures(pd, &f);
        rb_write(resp, &f, sizeof(f));
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_FEATURES2: {
        VkPhysicalDevice pd = (VkPhysicalDevice)(uintptr_t)ht_get(s, rr_u64(&r));
        if (!pd) return VK_ERROR_INITIALIZATION_FAILED;
        uint32_t pnext_cnt = rr_u32(&r);
        if (pnext_cnt > 64) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkPhysicalDeviceFeatures2 f2 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2 };
        void *nodes[64] = {0};
        size_t sizes[64] = {0};
        VkStructureType types[64] = {0};
        uint32_t built = 0;
        VkBaseOutStructure *tail = (VkBaseOutStructure *)&f2;
        for (uint32_t i = 0; i < pnext_cnt; ++i) {
            VkStructureType st = (VkStructureType)rr_u32(&r);
            size_t sz = vkrem_feature_struct_size(st);
            if (sz > 0) {
                void *mem = calloc(1, sz);
                if (!mem) break;
                ((VkBaseOutStructure *)mem)->sType = st;
                tail->pNext = (VkBaseOutStructure *)mem;
                tail = (VkBaseOutStructure *)mem;
                nodes[built] = mem;
                sizes[built] = sz;
                types[built] = st;
                built++;
            }
        }
        if (s->ifn.vkGetPhysicalDeviceFeatures2) {
            s->ifn.vkGetPhysicalDeviceFeatures2(pd, &f2);
        } else {
            s->ifn.vkGetPhysicalDeviceFeatures(pd, &f2.features);
        }
        rb_write(resp, &f2.features, sizeof(f2.features));
        rb_u32(resp, built);
        for (uint32_t i = 0; i < built; ++i) {
            ((VkBaseOutStructure *)nodes[i])->pNext = NULL;
            rb_u32(resp, (uint32_t)types[i]);
            rb_u32(resp, (uint32_t)sizes[i]);
            rb_write(resp, nodes[i], sizes[i]);
            free(nodes[i]);
        }
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_QUEUE_FAMILY_PROPERTIES: {
        VkPhysicalDevice pd = (VkPhysicalDevice)(uintptr_t)ht_get(s, rr_u64(&r));
        if (!pd) return VK_ERROR_INITIALIZATION_FAILED;
        uint32_t cnt = 0;
        s->ifn.vkGetPhysicalDeviceQueueFamilyProperties(pd, &cnt, NULL);
        if (cnt > 32) cnt = 32;
        VkQueueFamilyProperties qps[32];
        s->ifn.vkGetPhysicalDeviceQueueFamilyProperties(pd, &cnt, qps);
        rb_u32(resp, cnt);
        rb_write(resp, qps, cnt * sizeof(VkQueueFamilyProperties));
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_MEMORY_PROPERTIES: {
        VkPhysicalDevice pd = (VkPhysicalDevice)(uintptr_t)ht_get(s, rr_u64(&r));
        if (!pd) return VK_ERROR_INITIALIZATION_FAILED;
        VkPhysicalDeviceMemoryProperties mp;
        memset(&mp, 0, sizeof(mp));
        s->ifn.vkGetPhysicalDeviceMemoryProperties(pd, &mp);
        rb_write(resp, &mp, sizeof(mp));
        return VK_SUCCESS;
    }
    case OP_ENUMERATE_DEVICE_EXTENSION_PROPERTIES: {
        VkPhysicalDevice pd = (VkPhysicalDevice)(uintptr_t)ht_get(s, rr_u64(&r));
        if (!pd) return VK_ERROR_INITIALIZATION_FAILED;
        uint32_t cnt = 0;
        VkResult vr = s->ifn.vkEnumerateDeviceExtensionProperties(pd, NULL, &cnt, NULL);
        if (vr != VK_SUCCESS) return vr;
        VkExtensionProperties *exts = cnt ? (VkExtensionProperties *)calloc(cnt, sizeof(*exts)) : NULL;
        vr = s->ifn.vkEnumerateDeviceExtensionProperties(pd, NULL, &cnt, exts);
        if (vr == VK_SUCCESS || vr == VK_INCOMPLETE) {
            rb_u32(resp, cnt);
            rb_write(resp, exts, cnt * sizeof(VkExtensionProperties));
        }
        free(exts);
        return vr;
    }
    case OP_GET_PHYS_DEV_FORMAT_PROPERTIES: {
        VkPhysicalDevice pd = (VkPhysicalDevice)(uintptr_t)ht_get(s, rr_u64(&r));
        VkFormat fmt = (VkFormat)rr_u32(&r);
        VkFormatProperties fp;
        memset(&fp, 0, sizeof(fp));
        s->ifn.vkGetPhysicalDeviceFormatProperties(pd, fmt, &fp);
        rb_write(resp, &fp, sizeof(fp));
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_IMAGE_FORMAT_PROPERTIES: {
        VkPhysicalDevice pd = (VkPhysicalDevice)(uintptr_t)ht_get(s, rr_u64(&r));
        VkFormat fmt = (VkFormat)rr_u32(&r);
        VkImageType type = (VkImageType)rr_u32(&r);
        VkImageTiling til = (VkImageTiling)rr_u32(&r);
        VkImageUsageFlags usage = rr_u32(&r);
        VkImageCreateFlags flags = rr_u32(&r);
        VkImageFormatProperties ifp;
        memset(&ifp, 0, sizeof(ifp));
        VkResult vr = s->ifn.vkGetPhysicalDeviceImageFormatProperties(pd, fmt, type, til, usage, flags, &ifp);
        if (vr == VK_SUCCESS) rb_write(resp, &ifp, sizeof(ifp));
        return vr;
    }
    case OP_GET_PHYS_DEV_SPARSE_IMAGE_FORMAT_PROPERTIES: {
        VkPhysicalDevice pd = (VkPhysicalDevice)(uintptr_t)ht_get(s, rr_u64(&r));
        VkFormat fmt = (VkFormat)rr_u32(&r);
        VkImageType type = (VkImageType)rr_u32(&r);
        VkSampleCountFlagBits samples = (VkSampleCountFlagBits)rr_u32(&r);
        VkImageUsageFlags usage = rr_u32(&r);
        VkImageTiling til = (VkImageTiling)rr_u32(&r);
        uint32_t cnt = 0;
        if (s->ifn.vkGetPhysicalDeviceSparseImageFormatProperties) {
            s->ifn.vkGetPhysicalDeviceSparseImageFormatProperties(pd, fmt, type, samples, usage, til, &cnt, NULL);
        }
        if (cnt > 32) cnt = 32;
        VkSparseImageFormatProperties props[32];
        if (cnt > 0) {
            s->ifn.vkGetPhysicalDeviceSparseImageFormatProperties(pd, fmt, type, samples, usage, til, &cnt, props);
        }
        rb_u32(resp, cnt);
        rb_write(resp, props, cnt * sizeof(VkSparseImageFormatProperties));
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_MULTISAMPLE_PROPERTIES: {
        VkPhysicalDevice pd = (VkPhysicalDevice)(uintptr_t)ht_get(s, rr_u64(&r));
        VkSampleCountFlagBits samples = (VkSampleCountFlagBits)rr_u32(&r);
        VkMultisamplePropertiesEXT mp = { .sType = VK_STRUCTURE_TYPE_MULTISAMPLE_PROPERTIES_EXT };
        if (s->ifn.vkGetPhysicalDeviceMultisamplePropertiesEXT) {
            s->ifn.vkGetPhysicalDeviceMultisamplePropertiesEXT(pd, samples, &mp);
        }
        rb_write(resp, &mp.maxSampleLocationGridSize, sizeof(VkExtent2D));
        return VK_SUCCESS;
    }
    case OP_CREATE_DEVICE: {
        VkPhysicalDevice pd = (VkPhysicalDevice)(uintptr_t)ht_get(s, rr_u64(&r));
        if (!pd) return VK_ERROR_INITIALIZATION_FAILED;
        uint32_t qcnt = rr_u32(&r);
        if (qcnt > 16) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkDeviceQueueCreateInfo qcis[16];
        float prios[16][16];
        memset(qcis, 0, sizeof(qcis));
        for (uint32_t i = 0; i < qcnt; ++i) {
            qcis[i].sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
            qcis[i].flags = rr_u32(&r);
            qcis[i].queueFamilyIndex = rr_u32(&r);
            qcis[i].queueCount = rr_u32(&r);
            if (qcis[i].queueCount > 16) return VK_ERROR_OUT_OF_HOST_MEMORY;
            rr_read(&r, prios[i], qcis[i].queueCount * sizeof(float));
            qcis[i].pQueuePriorities = prios[i];
        }
        uint32_t ecnt = rr_u32(&r);
        if (ecnt > 128) return VK_ERROR_OUT_OF_HOST_MEMORY;
        char *ext_strs[128] = {0};
        const char *exts[128] = {0};
        uint32_t kept = 0;
        for (uint32_t i = 0; i < ecnt; ++i) {
            ext_strs[i] = rr_str_dup(&r);
            if (ext_strs[i]) exts[kept++] = ext_strs[i];
        }
        uint32_t has_feat = rr_u32(&r);
        VkPhysicalDeviceFeatures feat;
        if (has_feat) rr_read(&r, &feat, sizeof(feat));
        uint32_t pnext_cnt = rr_u32(&r);
        if (pnext_cnt > 64) {
            for (uint32_t i = 0; i < ecnt; ++i) free(ext_strs[i]);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        VkDeviceCreateInfo dci = {
            .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
            .queueCreateInfoCount = qcnt,
            .pQueueCreateInfos = qcis,
            .enabledExtensionCount = kept,
            .ppEnabledExtensionNames = kept ? exts : NULL,
            .pEnabledFeatures = has_feat ? &feat : NULL,
        };
        void *pnodes[64] = {0};
        uint32_t built = 0;
        VkBaseOutStructure *tail = (VkBaseOutStructure *)&dci;
        for (uint32_t i = 0; i < pnext_cnt; ++i) {
            VkStructureType st = (VkStructureType)rr_u32(&r);
            uint32_t sz = rr_u32(&r);
            const uint8_t *raw = rr_view(&r, sz);
            size_t expect = (st == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2)
                                ? sizeof(VkPhysicalDeviceFeatures2)
                                : vkrem_feature_struct_size(st);
            if (raw && expect > 0 && sz == expect) {
                void *mem = malloc(sz);
                memcpy(mem, raw, sz);
                ((VkBaseOutStructure *)mem)->sType = st;
                ((VkBaseOutStructure *)mem)->pNext = NULL;
                tail->pNext = (VkBaseOutStructure *)mem;
                tail = (VkBaseOutStructure *)mem;
                pnodes[built++] = mem;
            }
        }
        VkDevice dev = VK_NULL_HANDLE;
        VkResult vr = s->ifn.vkCreateDevice(pd, &dci, NULL, &dev);
        for (uint32_t i = 0; i < built; ++i) free(pnodes[i]);
        for (uint32_t i = 0; i < ecnt; ++i) free(ext_strs[i]);
        if (vr == VK_SUCCESS) {
            HostDevice *hd = (HostDevice *)calloc(1, sizeof(HostDevice));
            hd->dev = dev;
            hd->phys = pd;
            s->ifn.vkGetPhysicalDeviceMemoryProperties(pd, &hd->mem_props);
            load_dev_fns(&s->ifn, dev, &hd->fn);
            hd->id = ht_add(s, (uint64_t)(uintptr_t)dev);
            hd->next = s->devs;
            s->devs = hd;
            rb_u64(resp, hd->id);
        }
        return vr;
    }
    case OP_DESTROY_DEVICE: {
        uint64_t dev_id = rr_u64(&r);
        HostDevice **pp = &s->devs;
        while (*pp && (*pp)->id != dev_id) pp = &(*pp)->next;
        if (*pp) {
            HostDevice *hd = *pp;
            // Free any leaked memories belonging to this device & refund quota
            HostMem **mp = &s->mems;
            while (*mp) {
                if ((*mp)->hd == hd) {
                    HostMem *m = *mp;
                    *mp = m->next;
                    if (m->mapped) hd->fn.vkUnmapMemory(hd->dev, m->mem);
                    hd->fn.vkFreeMemory(hd->dev, m->mem, NULL);
                    pthread_mutex_lock(&g_quota_lock);
                    if (g_allocated_bytes >= m->size) g_allocated_bytes -= m->size;
                    pthread_mutex_unlock(&g_quota_lock);
                    if (s->session_allocated_bytes >= m->size) s->session_allocated_bytes -= m->size;
                    ht_del(s, m->id);
                    free(m);
                } else {
                    mp = &(*mp)->next;
                }
            }
            hd->fn.vkDeviceWaitIdle(hd->dev);
            hd->fn.vkDestroyDevice(hd->dev, NULL);
            ht_del(s, dev_id);
            *pp = hd->next;
            free(hd);
        }
        return VK_SUCCESS;
    }
    case OP_GET_DEVICE_QUEUE: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint32_t qf = rr_u32(&r), qi = rr_u32(&r);
        if (!hd) return VK_ERROR_DEVICE_LOST;
        VkQueue q = VK_NULL_HANDLE;
        hd->fn.vkGetDeviceQueue(hd->dev, qf, qi, &q);
        rb_u64(resp, ht_add(s, (uint64_t)(uintptr_t)q));
        return VK_SUCCESS;
    }
    case OP_DEVICE_WAIT_IDLE: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        if (!hd) return VK_ERROR_DEVICE_LOST;
        return hd->fn.vkDeviceWaitIdle(hd->dev);
    }
    case OP_QUEUE_WAIT_IDLE: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkQueue q = (VkQueue)(uintptr_t)ht_get(s, rr_u64(&r));
        if (!hd || !q) return VK_ERROR_DEVICE_LOST;
        return hd->fn.vkQueueWaitIdle(q);
    }
    case OP_ALLOCATE_MEMORY: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint64_t alloc_size = rr_u64(&r);
        uint32_t mem_type = rr_u32(&r);
        uint32_t has_ded = rr_u32(&r);
        uint64_t ded_img = rr_u64(&r), ded_buf = rr_u64(&r);
        uint32_t has_flags = rr_u32(&r);
        uint32_t alloc_flags = rr_u32(&r);
        if (!hd) return VK_ERROR_DEVICE_LOST;

        // Enforce strict host VRAM quota (never OOM-kill host app!)
        pthread_mutex_lock(&g_quota_lock);
        bool over_quota = (alloc_size > g_quota_bytes) || (g_allocated_bytes + alloc_size > g_quota_bytes);
        if (!over_quota) g_allocated_bytes += alloc_size;
        pthread_mutex_unlock(&g_quota_lock);
        if (over_quota) {
            fprintf(stderr, "vk_remote_host: quota rejected alloc=%llu quota=%llu\n",
                    (unsigned long long)alloc_size, (unsigned long long)g_quota_bytes);
            return VK_ERROR_OUT_OF_DEVICE_MEMORY;
        }

        VkMemoryDedicatedAllocateInfo ded = {
            .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO,
            .image = ded_img ? (VkImage)ht_get(s, ded_img) : VK_NULL_HANDLE,
            .buffer = ded_buf ? (VkBuffer)ht_get(s, ded_buf) : VK_NULL_HANDLE,
        };
        VkMemoryAllocateFlagsInfo afi = {
            .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_FLAGS_INFO,
            .flags = alloc_flags,
        };
        VkMemoryAllocateInfo mai = {
            .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
            .allocationSize = alloc_size,
            .memoryTypeIndex = mem_type,
        };
        VkBaseOutStructure *tail = (VkBaseOutStructure *)&mai;
        if (has_ded) { tail->pNext = (VkBaseOutStructure *)&ded; tail = (VkBaseOutStructure *)&ded; }
        if (has_flags) { tail->pNext = (VkBaseOutStructure *)&afi; tail = (VkBaseOutStructure *)&afi; }

        VkDeviceMemory mem = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkAllocateMemory(hd->dev, &mai, NULL, &mem);
        if (vr != VK_SUCCESS) {
            pthread_mutex_lock(&g_quota_lock);
            if (g_allocated_bytes >= alloc_size) g_allocated_bytes -= alloc_size;
            pthread_mutex_unlock(&g_quota_lock);
            return vr;
        }
        HostMem *hm = (HostMem *)calloc(1, sizeof(HostMem));
        hm->hd = hd;
        hm->mem = mem;
        hm->size = alloc_size;
        hm->mem_type = mem_type;
        if (mem_type < hd->mem_props.memoryTypeCount) {
            hm->is_coherent = (hd->mem_props.memoryTypes[mem_type].propertyFlags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) != 0;
        }
        hm->id = ht_add(s, (uint64_t)mem);
        hm->next = s->mems;
        s->mems = hm;
        s->session_allocated_bytes += alloc_size;
        rb_u64(resp, hm->id);
        return VK_SUCCESS;
    }
    case OP_FREE_MEMORY: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint64_t mem_id = rr_u64(&r);
        if (!hd) return VK_ERROR_DEVICE_LOST;
        HostMem **pp = &s->mems;
        while (*pp && (*pp)->id != mem_id) pp = &(*pp)->next;
        if (*pp) {
            HostMem *hm = *pp;
            *pp = hm->next;
            if (hm->mapped) hd->fn.vkUnmapMemory(hd->dev, hm->mem);
            hd->fn.vkFreeMemory(hd->dev, hm->mem, NULL);
            pthread_mutex_lock(&g_quota_lock);
            if (g_allocated_bytes >= hm->size) g_allocated_bytes -= hm->size;
            pthread_mutex_unlock(&g_quota_lock);
            if (s->session_allocated_bytes >= hm->size) s->session_allocated_bytes -= hm->size;
            ht_del(s, mem_id);
            free(hm);
        }
        return VK_SUCCESS;
    }
    case OP_MEM_READ: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        HostMem *hm = find_mem(s, rr_u64(&r));
        uint64_t off = rr_u64(&r), sz = rr_u64(&r);
        if (!hd || !hm || off + sz > hm->size) return VK_ERROR_MEMORY_MAP_FAILED;
        if (!hm->mapped) {
            VkResult vr = hd->fn.vkMapMemory(hd->dev, hm->mem, 0, hm->size, 0, &hm->mapped);
            if (vr != VK_SUCCESS) return vr;
        }
        if (!hm->is_coherent) {
            VkMappedMemoryRange rng = {
                .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,
                .memory = hm->mem, .offset = 0, .size = VK_WHOLE_SIZE,
            };
            hd->fn.vkInvalidateMappedMemoryRanges(hd->dev, 1, &rng);
        }
        const uint8_t *src = (const uint8_t *)hm->mapped + off;
        if ((req_flags & VKREM_FLAG_HOSTFS) && g_hostfs_dir[0] != '\0') {
            uint32_t seq = atomic_fetch_add(&g_hostfs_seq, 1);
            char path[600];
            snprintf(path, sizeof(path), "%s/xfer_r_%u.bin", g_hostfs_dir, seq);
            if (!hostfs_write_file(path, src, (size_t)sz)) return VK_ERROR_OUT_OF_HOST_MEMORY;
            *resp_flags = VKREM_FLAG_HOSTFS;
            rb_u32(resp, seq);
            rb_u64(resp, sz);
            return VK_SUCCESS;
        }
        rb_write(resp, src, (size_t)sz);
        return VK_SUCCESS;
    }
    case OP_MEM_WRITE: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        HostMem *hm = find_mem(s, rr_u64(&r));
        uint64_t off = rr_u64(&r), sz = rr_u64(&r);
        if (!hd || !hm || off + sz > hm->size) return VK_ERROR_MEMORY_MAP_FAILED;
        if (!hm->mapped) {
            VkResult vr = hd->fn.vkMapMemory(hd->dev, hm->mem, 0, hm->size, 0, &hm->mapped);
            if (vr != VK_SUCCESS) return vr;
        }
        uint8_t *dst = (uint8_t *)hm->mapped + off;
        if ((req_flags & VKREM_FLAG_HOSTFS) && g_hostfs_dir[0] != '\0') {
            uint32_t seq = rr_u32(&r);
            char path[600];
            snprintf(path, sizeof(path), "%s/xfer_w_%u.bin", g_hostfs_dir, seq);
            if (!hostfs_read_file(path, dst, (size_t)sz)) return VK_ERROR_OUT_OF_HOST_MEMORY;
        } else {
            const uint8_t *src = rr_view(&r, (size_t)sz);
            if (!src) return VK_ERROR_OUT_OF_HOST_MEMORY;
            memcpy(dst, src, (size_t)sz);
        }
        if (!hm->is_coherent) {
            VkMappedMemoryRange rng = {
                .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,
                .memory = hm->mem, .offset = 0, .size = VK_WHOLE_SIZE,
            };
            hd->fn.vkFlushMappedMemoryRanges(hd->dev, 1, &rng);
        }
        return VK_SUCCESS;
    }
    case OP_GET_DEVICE_MEMORY_COMMITMENT: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        HostMem *hm = find_mem(s, rr_u64(&r));
        VkDeviceSize comm = 0;
        if (hd && hm) hd->fn.vkGetDeviceMemoryCommitment(hd->dev, hm->mem, &comm);
        rb_u64(resp, comm);
        return VK_SUCCESS;
    }
    case OP_CREATE_BUFFER: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkBufferCreateInfo bci = { .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO };
        bci.flags = rr_u32(&r);
        bci.size = rr_u64(&r);
        bci.usage = rr_u32(&r);
        bci.sharingMode = (VkSharingMode)rr_u32(&r);
        bci.queueFamilyIndexCount = rr_u32(&r);
        uint32_t qfs[16];
        if (bci.queueFamilyIndexCount > 16) return VK_ERROR_OUT_OF_HOST_MEMORY;
        if (bci.queueFamilyIndexCount) {
            rr_read(&r, qfs, bci.queueFamilyIndexCount * sizeof(uint32_t));
            bci.pQueueFamilyIndices = qfs;
        }
        VkBuffer buf = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateBuffer(hd->dev, &bci, NULL, &buf);
        if (vr == VK_SUCCESS) rb_u64(resp, ht_add(s, (uint64_t)buf));
        return vr;
    }
    case OP_DESTROY_BUFFER: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        VkBuffer b = (VkBuffer)ht_get(s, id);
        if (hd && b) hd->fn.vkDestroyBuffer(hd->dev, b, NULL);
        ht_del(s, id);
        return VK_SUCCESS;
    }
    case OP_GET_BUFFER_MEM_REQ: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkBuffer b = (VkBuffer)ht_get(s, rr_u64(&r));
        VkMemoryRequirements mr;
        memset(&mr, 0, sizeof(mr));
        hd->fn.vkGetBufferMemoryRequirements(hd->dev, b, &mr);
        rb_write(resp, &mr, sizeof(mr));
        return VK_SUCCESS;
    }
    case OP_BIND_BUFFER_MEM: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkBuffer b = (VkBuffer)ht_get(s, rr_u64(&r));
        VkDeviceMemory m = (VkDeviceMemory)ht_get(s, rr_u64(&r));
        uint64_t off = rr_u64(&r);
        return hd->fn.vkBindBufferMemory(hd->dev, b, m, off);
    }
    case OP_GET_BUFFER_DEVICE_ADDRESS: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkBuffer b = (VkBuffer)ht_get(s, rr_u64(&r));
        VkDeviceAddress addr = 0;
        if (hd && hd->fn.vkGetBufferDeviceAddressKHR) {
            VkBufferDeviceAddressInfo ai = {
                .sType = VK_STRUCTURE_TYPE_BUFFER_DEVICE_ADDRESS_INFO,
                .buffer = b,
            };
            addr = hd->fn.vkGetBufferDeviceAddressKHR(hd->dev, &ai);
        }
        rb_u64(resp, addr);
        return VK_SUCCESS;
    }
    case OP_CREATE_BUFFER_VIEW: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkBufferViewCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_BUFFER_VIEW_CREATE_INFO };
        ci.flags = rr_u32(&r);
        ci.buffer = (VkBuffer)ht_get(s, rr_u64(&r));
        ci.format = (VkFormat)rr_u32(&r);
        ci.offset = rr_u64(&r);
        ci.range = rr_u64(&r);
        VkBufferView bv = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateBufferView(hd->dev, &ci, NULL, &bv);
        if (vr == VK_SUCCESS) rb_u64(resp, ht_add(s, (uint64_t)bv));
        return vr;
    }
    case OP_DESTROY_BUFFER_VIEW: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        VkBufferView bv = (VkBufferView)ht_get(s, id);
        if (hd && bv) hd->fn.vkDestroyBufferView(hd->dev, bv, NULL);
        ht_del(s, id);
        return VK_SUCCESS;
    }
    case OP_CREATE_IMAGE: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkImageCreateInfo ici = { .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO };
        ici.flags = rr_u32(&r);
        ici.imageType = (VkImageType)rr_u32(&r);
        ici.format = (VkFormat)rr_u32(&r);
        rr_read(&r, &ici.extent, sizeof(VkExtent3D));
        ici.mipLevels = rr_u32(&r);
        ici.arrayLayers = rr_u32(&r);
        ici.samples = (VkSampleCountFlagBits)rr_u32(&r);
        ici.tiling = (VkImageTiling)rr_u32(&r);
        ici.usage = rr_u32(&r);
        ici.sharingMode = (VkSharingMode)rr_u32(&r);
        ici.queueFamilyIndexCount = rr_u32(&r);
        uint32_t qfs[16];
        if (ici.queueFamilyIndexCount > 16) return VK_ERROR_OUT_OF_HOST_MEMORY;
        if (ici.queueFamilyIndexCount) {
            rr_read(&r, qfs, ici.queueFamilyIndexCount * sizeof(uint32_t));
            ici.pQueueFamilyIndices = qfs;
        }
        ici.initialLayout = (VkImageLayout)rr_u32(&r);
        uint32_t fmt_list_cnt = rr_u32(&r);
        VkFormat fmts[32];
        VkImageFormatListCreateInfo flci = { .sType = VK_STRUCTURE_TYPE_IMAGE_FORMAT_LIST_CREATE_INFO };
        if (fmt_list_cnt > 0 && fmt_list_cnt <= 32) {
            rr_read(&r, fmts, fmt_list_cnt * sizeof(VkFormat));
            flci.viewFormatCount = fmt_list_cnt;
            flci.pViewFormats = fmts;
            ici.pNext = &flci;
        }
        VkImage img = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateImage(hd->dev, &ici, NULL, &img);
        if (vr == VK_SUCCESS) rb_u64(resp, ht_add(s, (uint64_t)img));
        return vr;
    }
    case OP_DESTROY_IMAGE: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        VkImage img = (VkImage)ht_get(s, id);
        if (hd && img) hd->fn.vkDestroyImage(hd->dev, img, NULL);
        ht_del(s, id);
        return VK_SUCCESS;
    }
    case OP_GET_IMAGE_MEM_REQ: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkImage img = (VkImage)ht_get(s, rr_u64(&r));
        VkMemoryRequirements mr;
        memset(&mr, 0, sizeof(mr));
        hd->fn.vkGetImageMemoryRequirements(hd->dev, img, &mr);
        rb_write(resp, &mr, sizeof(mr));
        return VK_SUCCESS;
    }
    case OP_BIND_IMAGE_MEM: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkImage img = (VkImage)ht_get(s, rr_u64(&r));
        VkDeviceMemory m = (VkDeviceMemory)ht_get(s, rr_u64(&r));
        uint64_t off = rr_u64(&r);
        return hd->fn.vkBindImageMemory(hd->dev, img, m, off);
    }
    case OP_GET_IMAGE_SUBRESOURCE_LAYOUT: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkImage img = (VkImage)ht_get(s, rr_u64(&r));
        VkImageSubresource sub;
        rr_read(&r, &sub, sizeof(sub));
        VkSubresourceLayout lay;
        memset(&lay, 0, sizeof(lay));
        hd->fn.vkGetImageSubresourceLayout(hd->dev, img, &sub, &lay);
        rb_write(resp, &lay, sizeof(lay));
        return VK_SUCCESS;
    }
    case OP_CREATE_IMAGE_VIEW: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkImageViewCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO };
        ci.flags = rr_u32(&r);
        ci.image = (VkImage)ht_get(s, rr_u64(&r));
        ci.viewType = (VkImageViewType)rr_u32(&r);
        ci.format = (VkFormat)rr_u32(&r);
        rr_read(&r, &ci.components, sizeof(VkComponentMapping));
        rr_read(&r, &ci.subresourceRange, sizeof(VkImageSubresourceRange));
        uint32_t has_usage = rr_u32(&r);
        VkImageViewUsageCreateInfo uci = { .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_USAGE_CREATE_INFO };
        if (has_usage) { uci.usage = rr_u32(&r); ci.pNext = &uci; }
        VkImageView iv = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateImageView(hd->dev, &ci, NULL, &iv);
        if (vr == VK_SUCCESS) rb_u64(resp, ht_add(s, (uint64_t)iv));
        return vr;
    }
    case OP_DESTROY_IMAGE_VIEW: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        VkImageView iv = (VkImageView)ht_get(s, id);
        if (hd && iv) hd->fn.vkDestroyImageView(hd->dev, iv, NULL);
        ht_del(s, id);
        return VK_SUCCESS;
    }
    case OP_CREATE_SAMPLER: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkSamplerCreateInfo ci;
        rr_read(&r, &ci, sizeof(ci));
        ci.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
        ci.pNext = NULL;
        uint32_t has_cbc = rr_u32(&r);
        VkSamplerCustomBorderColorCreateInfoEXT cbc;
        if (has_cbc) {
            rr_read(&r, &cbc, sizeof(cbc));
            cbc.sType = VK_STRUCTURE_TYPE_SAMPLER_CUSTOM_BORDER_COLOR_CREATE_INFO_EXT;
            cbc.pNext = NULL;
            ci.pNext = &cbc;
        }
        uint32_t has_red = rr_u32(&r);
        VkSamplerReductionModeCreateInfo red = { .sType = VK_STRUCTURE_TYPE_SAMPLER_REDUCTION_MODE_CREATE_INFO };
        if (has_red) {
            red.reductionMode = (VkSamplerReductionMode)rr_u32(&r);
            red.pNext = ci.pNext;
            ci.pNext = &red;
        }
        VkSampler samp = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateSampler(hd->dev, &ci, NULL, &samp);
        if (vr == VK_SUCCESS) rb_u64(resp, ht_add(s, (uint64_t)samp));
        return vr;
    }
    case OP_DESTROY_SAMPLER: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        VkSampler samp = (VkSampler)ht_get(s, id);
        if (hd && samp) hd->fn.vkDestroySampler(hd->dev, samp, NULL);
        ht_del(s, id);
        return VK_SUCCESS;
    }
    case OP_CREATE_SHADER_MODULE: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint32_t flags = rr_u32(&r);
        uint32_t code_size = rr_u32(&r);
        const uint8_t *code = rr_view(&r, code_size);
        if (!code || (code_size % 4) != 0) return VK_ERROR_INVALID_SHADER_NV;
        uint32_t *aligned = (uint32_t *)malloc(code_size);
        memcpy(aligned, code, code_size);
        VkShaderModuleCreateInfo ci = {
            .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
            .flags = flags, .codeSize = code_size, .pCode = aligned,
        };
        VkShaderModule sm = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateShaderModule(hd->dev, &ci, NULL, &sm);
        free(aligned);
        if (vr == VK_SUCCESS) rb_u64(resp, ht_add(s, (uint64_t)sm));
        return vr;
    }
    case OP_DESTROY_SHADER_MODULE: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        VkShaderModule sm = (VkShaderModule)ht_get(s, id);
        if (hd && sm) hd->fn.vkDestroyShaderModule(hd->dev, sm, NULL);
        ht_del(s, id);
        return VK_SUCCESS;
    }
    case OP_CREATE_DESC_SET_LAYOUT: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint32_t flags = rr_u32(&r), bcnt = rr_u32(&r);
        if (bcnt > 256) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkDescriptorSetLayoutBinding *binds = bcnt ? (VkDescriptorSetLayoutBinding *)calloc(bcnt, sizeof(*binds)) : NULL;
        VkSampler *samps = NULL;
        uint32_t total_samps = 0;
        for (uint32_t i = 0; i < bcnt; ++i) {
            binds[i].binding = rr_u32(&r);
            binds[i].descriptorType = (VkDescriptorType)rr_u32(&r);
            binds[i].descriptorCount = rr_u32(&r);
            binds[i].stageFlags = rr_u32(&r);
            uint32_t has_imm = rr_u32(&r);
            if (has_imm) {
                uint32_t sc = binds[i].descriptorCount;
                samps = (VkSampler *)realloc(samps, (total_samps + sc) * sizeof(VkSampler));
                for (uint32_t j = 0; j < sc; ++j) samps[total_samps + j] = (VkSampler)ht_get(s, rr_u64(&r));
                binds[i].pImmutableSamplers = (const VkSampler *)(uintptr_t)(total_samps + 1); // store offset+1
                total_samps += sc;
            }
        }
        for (uint32_t i = 0; i < bcnt; ++i) {
            if (binds[i].pImmutableSamplers) {
                size_t off = (size_t)(uintptr_t)binds[i].pImmutableSamplers - 1;
                binds[i].pImmutableSamplers = &samps[off];
            }
        }
        uint32_t has_bflags = rr_u32(&r);
        VkDescriptorBindingFlags bflags[256];
        VkDescriptorSetLayoutBindingFlagsCreateInfo bfci = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_BINDING_FLAGS_CREATE_INFO,
        };
        if (has_bflags) {
            uint32_t fc = rr_u32(&r);
            if (fc <= 256) {
                rr_read(&r, bflags, fc * sizeof(VkDescriptorBindingFlags));
                bfci.bindingCount = fc;
                bfci.pBindingFlags = bflags;
            }
        }
        VkDescriptorSetLayoutCreateInfo ci = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
            .pNext = has_bflags ? &bfci : NULL,
            .flags = flags, .bindingCount = bcnt, .pBindings = binds,
        };
        VkDescriptorSetLayout dsl = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateDescriptorSetLayout(hd->dev, &ci, NULL, &dsl);
        free(samps); free(binds);
        if (vr == VK_SUCCESS) rb_u64(resp, ht_add(s, (uint64_t)dsl));
        return vr;
    }
    case OP_DESTROY_DESC_SET_LAYOUT: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        VkDescriptorSetLayout dsl = (VkDescriptorSetLayout)ht_get(s, id);
        if (hd && dsl) hd->fn.vkDestroyDescriptorSetLayout(hd->dev, dsl, NULL);
        ht_del(s, id);
        return VK_SUCCESS;
    }
    case OP_GET_DESC_SET_LAYOUT_SUPPORT: {
        // Return supported=VK_TRUE for valid bindings
        rb_u32(resp, VK_TRUE);
        return VK_SUCCESS;
    }
    case OP_CREATE_PIPELINE_LAYOUT: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint32_t flags = rr_u32(&r), scnt = rr_u32(&r), pcnt = rr_u32(&r);
        if (scnt > 32 || pcnt > 32) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkDescriptorSetLayout dsls[32];
        VkPushConstantRange pcrs[32];
        for (uint32_t i = 0; i < scnt; ++i) dsls[i] = (VkDescriptorSetLayout)ht_get(s, rr_u64(&r));
        if (pcnt) rr_read(&r, pcrs, pcnt * sizeof(VkPushConstantRange));
        VkPipelineLayoutCreateInfo ci = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,
            .flags = flags, .setLayoutCount = scnt, .pSetLayouts = scnt ? dsls : NULL,
            .pushConstantRangeCount = pcnt, .pPushConstantRanges = pcnt ? pcrs : NULL,
        };
        VkPipelineLayout pl = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreatePipelineLayout(hd->dev, &ci, NULL, &pl);
        if (vr == VK_SUCCESS) rb_u64(resp, ht_add(s, (uint64_t)pl));
        return vr;
    }
    case OP_DESTROY_PIPELINE_LAYOUT: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        VkPipelineLayout pl = (VkPipelineLayout)ht_get(s, id);
        if (hd && pl) hd->fn.vkDestroyPipelineLayout(hd->dev, pl, NULL);
        ht_del(s, id);
        return VK_SUCCESS;
    }
    case OP_CREATE_DESC_POOL: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint32_t flags = rr_u32(&r), max_sets = rr_u32(&r), pcnt = rr_u32(&r);
        if (pcnt > 64) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkDescriptorPoolSize ps[64];
        if (pcnt) rr_read(&r, ps, pcnt * sizeof(VkDescriptorPoolSize));
        VkDescriptorPoolCreateInfo ci = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
            .flags = flags, .maxSets = max_sets, .poolSizeCount = pcnt, .pPoolSizes = pcnt ? ps : NULL,
        };
        VkDescriptorPool dp = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateDescriptorPool(hd->dev, &ci, NULL, &dp);
        if (vr == VK_SUCCESS) rb_u64(resp, ht_add(s, (uint64_t)dp));
        return vr;
    }
    case OP_DESTROY_DESC_POOL: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        VkDescriptorPool dp = (VkDescriptorPool)ht_get(s, id);
        if (hd && dp) hd->fn.vkDestroyDescriptorPool(hd->dev, dp, NULL);
        ht_del(s, id);
        return VK_SUCCESS;
    }
    case OP_RESET_DESC_POOL: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkDescriptorPool dp = (VkDescriptorPool)ht_get(s, rr_u64(&r));
        uint32_t flags = rr_u32(&r);
        return hd->fn.vkResetDescriptorPool(hd->dev, dp, flags);
    }
    case OP_ALLOC_DESC_SETS: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkDescriptorPool dp = (VkDescriptorPool)ht_get(s, rr_u64(&r));
        uint32_t cnt = rr_u32(&r);
        if (cnt > 256) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkDescriptorSetLayout dsls[256];
        for (uint32_t i = 0; i < cnt; ++i) dsls[i] = (VkDescriptorSetLayout)ht_get(s, rr_u64(&r));
        uint32_t has_var = rr_u32(&r);
        uint32_t vcounts[256];
        VkDescriptorSetVariableDescriptorCountAllocateInfo vai = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_VARIABLE_DESCRIPTOR_COUNT_ALLOCATE_INFO,
        };
        if (has_var) {
            uint32_t vc = rr_u32(&r);
            if (vc <= 256) {
                rr_read(&r, vcounts, vc * sizeof(uint32_t));
                vai.descriptorSetCount = vc;
                vai.pDescriptorCounts = vcounts;
            }
        }
        VkDescriptorSetAllocateInfo ai = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
            .pNext = has_var ? &vai : NULL,
            .descriptorPool = dp, .descriptorSetCount = cnt, .pSetLayouts = dsls,
        };
        VkDescriptorSet sets[256];
        VkResult vr = hd->fn.vkAllocateDescriptorSets(hd->dev, &ai, sets);
        if (vr == VK_SUCCESS) {
            for (uint32_t i = 0; i < cnt; ++i) rb_u64(resp, ht_add(s, (uint64_t)sets[i]));
        }
        return vr;
    }
    case OP_FREE_DESC_SETS: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkDescriptorPool dp = (VkDescriptorPool)ht_get(s, rr_u64(&r));
        uint32_t cnt = rr_u32(&r);
        if (cnt > 256) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkDescriptorSet sets[256];
        for (uint32_t i = 0; i < cnt; ++i) {
            uint64_t id = rr_u64(&r);
            sets[i] = (VkDescriptorSet)ht_get(s, id);
            ht_del(s, id);
        }
        return hd->fn.vkFreeDescriptorSets(hd->dev, dp, cnt, sets);
    }
    case OP_UPDATE_DESC_SETS: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint32_t wcnt = rr_u32(&r), ccnt = rr_u32(&r);
        if (wcnt > 256 || ccnt > 256) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkWriteDescriptorSet *writes = wcnt ? (VkWriteDescriptorSet *)calloc(wcnt, sizeof(*writes)) : NULL;
        VkCopyDescriptorSet *copies = ccnt ? (VkCopyDescriptorSet *)calloc(ccnt, sizeof(*copies)) : NULL;
        VkDescriptorImageInfo *imgs = (VkDescriptorImageInfo *)calloc(1024, sizeof(*imgs));
        VkDescriptorBufferInfo *bufs = (VkDescriptorBufferInfo *)calloc(1024, sizeof(*bufs));
        VkBufferView *texs = (VkBufferView *)calloc(1024, sizeof(*texs));
        uint32_t iu = 0, bu = 0, tu = 0;
        for (uint32_t i = 0; i < wcnt; ++i) {
            writes[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
            writes[i].dstSet = (VkDescriptorSet)ht_get(s, rr_u64(&r));
            writes[i].dstBinding = rr_u32(&r);
            writes[i].dstArrayElement = rr_u32(&r);
            writes[i].descriptorCount = rr_u32(&r);
            writes[i].descriptorType = (VkDescriptorType)rr_u32(&r);
            uint32_t kind = rr_u32(&r);
            uint32_t dc = writes[i].descriptorCount;
            if (kind == 1 && iu + dc <= 1024) {
                writes[i].pImageInfo = &imgs[iu];
                for (uint32_t j = 0; j < dc; ++j) {
                    imgs[iu].sampler = (VkSampler)ht_get(s, rr_u64(&r));
                    imgs[iu].imageView = (VkImageView)ht_get(s, rr_u64(&r));
                    imgs[iu].imageLayout = (VkImageLayout)rr_u32(&r);
                    iu++;
                }
            } else if (kind == 2 && bu + dc <= 1024) {
                writes[i].pBufferInfo = &bufs[bu];
                for (uint32_t j = 0; j < dc; ++j) {
                    bufs[bu].buffer = (VkBuffer)ht_get(s, rr_u64(&r));
                    bufs[bu].offset = rr_u64(&r);
                    bufs[bu].range = rr_u64(&r);
                    bu++;
                }
            } else if (kind == 3 && tu + dc <= 1024) {
                writes[i].pTexelBufferView = &texs[tu];
                for (uint32_t j = 0; j < dc; ++j) texs[tu++] = (VkBufferView)ht_get(s, rr_u64(&r));
            }
        }
        for (uint32_t i = 0; i < ccnt; ++i) {
            copies[i].sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET;
            copies[i].srcSet = (VkDescriptorSet)ht_get(s, rr_u64(&r));
            copies[i].srcBinding = rr_u32(&r);
            copies[i].srcArrayElement = rr_u32(&r);
            copies[i].dstSet = (VkDescriptorSet)ht_get(s, rr_u64(&r));
            copies[i].dstBinding = rr_u32(&r);
            copies[i].dstArrayElement = rr_u32(&r);
            copies[i].descriptorCount = rr_u32(&r);
        }
        if (!r.err) hd->fn.vkUpdateDescriptorSets(hd->dev, wcnt, writes, ccnt, copies);
        free(writes); free(copies); free(imgs); free(bufs); free(texs);
        return VK_SUCCESS;
    }
    case OP_CREATE_RENDER_PASS: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint32_t flags = rr_u32(&r), acnt = rr_u32(&r), scnt = rr_u32(&r), dcnt = rr_u32(&r);
        if (acnt > 32 || scnt > 32 || dcnt > 64) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkAttachmentDescription atts[32];
        VkSubpassDescription subs[32];
        VkSubpassDependency deps[64];
        VkAttachmentReference refs[256];
        uint32_t pres[256];
        uint32_t ref_u = 0, pre_u = 0;
        memset(subs, 0, sizeof(subs));
        if (acnt) rr_read(&r, atts, acnt * sizeof(VkAttachmentDescription));
        for (uint32_t i = 0; i < scnt; ++i) {
            subs[i].flags = rr_u32(&r);
            subs[i].pipelineBindPoint = (VkPipelineBindPoint)rr_u32(&r);
            uint32_t ic = rr_u32(&r), cc = rr_u32(&r), has_res = rr_u32(&r), has_ds = rr_u32(&r), pc = rr_u32(&r);
            if (ic) { subs[i].inputAttachmentCount = ic; subs[i].pInputAttachments = &refs[ref_u]; rr_read(&r, &refs[ref_u], ic * sizeof(VkAttachmentReference)); ref_u += ic; }
            if (cc) { subs[i].colorAttachmentCount = cc; subs[i].pColorAttachments = &refs[ref_u]; rr_read(&r, &refs[ref_u], cc * sizeof(VkAttachmentReference)); ref_u += cc; }
            if (has_res && cc) { subs[i].pResolveAttachments = &refs[ref_u]; rr_read(&r, &refs[ref_u], cc * sizeof(VkAttachmentReference)); ref_u += cc; }
            if (has_ds) { subs[i].pDepthStencilAttachment = &refs[ref_u]; rr_read(&r, &refs[ref_u], sizeof(VkAttachmentReference)); ref_u += 1; }
            if (pc) { subs[i].preserveAttachmentCount = pc; subs[i].pPreserveAttachments = &pres[pre_u]; rr_read(&r, &pres[pre_u], pc * sizeof(uint32_t)); pre_u += pc; }
        }
        if (dcnt) rr_read(&r, deps, dcnt * sizeof(VkSubpassDependency));
        VkRenderPassCreateInfo ci = {
            .sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO,
            .flags = flags, .attachmentCount = acnt, .pAttachments = acnt ? atts : NULL,
            .subpassCount = scnt, .pSubpasses = scnt ? subs : NULL,
            .dependencyCount = dcnt, .pDependencies = dcnt ? deps : NULL,
        };
        VkRenderPass rp = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateRenderPass(hd->dev, &ci, NULL, &rp);
        if (vr == VK_SUCCESS) rb_u64(resp, ht_add(s, (uint64_t)rp));
        return vr;
    }
    case OP_CREATE_RENDER_PASS2: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint32_t flags = rr_u32(&r), acnt = rr_u32(&r), scnt = rr_u32(&r), dcnt = rr_u32(&r), ccnt = rr_u32(&r);
        if (acnt > 32 || scnt > 32 || dcnt > 64 || ccnt > 32) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkAttachmentDescription2 atts[32];
        VkSubpassDescription2 subs[32];
        VkSubpassDependency2 deps[64];
        VkAttachmentReference2 refs[256];
        uint32_t pres[256], corrs[32];
        uint32_t ref_u = 0, pre_u = 0;
        memset(atts, 0, sizeof(atts)); memset(subs, 0, sizeof(subs)); memset(deps, 0, sizeof(deps)); memset(refs, 0, sizeof(refs));
        for (uint32_t i = 0; i < acnt; ++i) {
            rr_read(&r, &atts[i], sizeof(VkAttachmentDescription2));
            atts[i].sType = VK_STRUCTURE_TYPE_ATTACHMENT_DESCRIPTION_2;
            atts[i].pNext = NULL;
        }
        for (uint32_t i = 0; i < scnt; ++i) {
            subs[i].sType = VK_STRUCTURE_TYPE_SUBPASS_DESCRIPTION_2;
            subs[i].flags = rr_u32(&r);
            subs[i].pipelineBindPoint = (VkPipelineBindPoint)rr_u32(&r);
            subs[i].viewMask = rr_u32(&r);
            uint32_t ic = rr_u32(&r), cc = rr_u32(&r), has_res = rr_u32(&r), has_ds = rr_u32(&r), pc = rr_u32(&r);
            if (ic) { subs[i].inputAttachmentCount = ic; subs[i].pInputAttachments = &refs[ref_u]; rr_read(&r, &refs[ref_u], ic * sizeof(VkAttachmentReference2)); for (uint32_t j = 0; j < ic; ++j) { refs[ref_u+j].sType = VK_STRUCTURE_TYPE_ATTACHMENT_REFERENCE_2; refs[ref_u+j].pNext = NULL; } ref_u += ic; }
            if (cc) { subs[i].colorAttachmentCount = cc; subs[i].pColorAttachments = &refs[ref_u]; rr_read(&r, &refs[ref_u], cc * sizeof(VkAttachmentReference2)); for (uint32_t j = 0; j < cc; ++j) { refs[ref_u+j].sType = VK_STRUCTURE_TYPE_ATTACHMENT_REFERENCE_2; refs[ref_u+j].pNext = NULL; } ref_u += cc; }
            if (has_res && cc) { subs[i].pResolveAttachments = &refs[ref_u]; rr_read(&r, &refs[ref_u], cc * sizeof(VkAttachmentReference2)); for (uint32_t j = 0; j < cc; ++j) { refs[ref_u+j].sType = VK_STRUCTURE_TYPE_ATTACHMENT_REFERENCE_2; refs[ref_u+j].pNext = NULL; } ref_u += cc; }
            if (has_ds) { subs[i].pDepthStencilAttachment = &refs[ref_u]; rr_read(&r, &refs[ref_u], sizeof(VkAttachmentReference2)); refs[ref_u].sType = VK_STRUCTURE_TYPE_ATTACHMENT_REFERENCE_2; refs[ref_u].pNext = NULL; ref_u += 1; }
            if (pc) { subs[i].preserveAttachmentCount = pc; subs[i].pPreserveAttachments = &pres[pre_u]; rr_read(&r, &pres[pre_u], pc * sizeof(uint32_t)); pre_u += pc; }
        }
        for (uint32_t i = 0; i < dcnt; ++i) {
            rr_read(&r, &deps[i], sizeof(VkSubpassDependency2));
            deps[i].sType = VK_STRUCTURE_TYPE_SUBPASS_DEPENDENCY_2;
            deps[i].pNext = NULL;
        }
        if (ccnt) rr_read(&r, corrs, ccnt * sizeof(uint32_t));
        VkRenderPassCreateInfo2 ci = {
            .sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO_2,
            .flags = flags, .attachmentCount = acnt, .pAttachments = acnt ? atts : NULL,
            .subpassCount = scnt, .pSubpasses = scnt ? subs : NULL,
            .dependencyCount = dcnt, .pDependencies = dcnt ? deps : NULL,
            .correlatedViewMaskCount = ccnt, .pCorrelatedViewMasks = ccnt ? corrs : NULL,
        };
        VkRenderPass rp = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateRenderPass2KHR ? hd->fn.vkCreateRenderPass2KHR(hd->dev, &ci, NULL, &rp) : VK_ERROR_EXTENSION_NOT_PRESENT;
        if (vr == VK_SUCCESS) rb_u64(resp, ht_add(s, (uint64_t)rp));
        return vr;
    }
    case OP_DESTROY_RENDER_PASS: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        VkRenderPass rp = (VkRenderPass)ht_get(s, id);
        if (hd && rp) hd->fn.vkDestroyRenderPass(hd->dev, rp, NULL);
        ht_del(s, id);
        return VK_SUCCESS;
    }
    case OP_GET_RENDER_AREA_GRANULARITY: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkRenderPass rp = (VkRenderPass)ht_get(s, rr_u64(&r));
        VkExtent2D ext = {1, 1};
        if (hd && rp) hd->fn.vkGetRenderAreaGranularity(hd->dev, rp, &ext);
        rb_write(resp, &ext, sizeof(ext));
        return VK_SUCCESS;
    }
    case OP_CREATE_FRAMEBUFFER: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint32_t flags = rr_u32(&r);
        VkRenderPass rp = (VkRenderPass)ht_get(s, rr_u64(&r));
        uint32_t acnt = rr_u32(&r);
        uint32_t w = rr_u32(&r), h = rr_u32(&r), layers = rr_u32(&r);
        if (acnt > 32) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkImageView views[32];
        for (uint32_t i = 0; i < acnt; ++i) views[i] = (VkImageView)ht_get(s, rr_u64(&r));
        uint32_t imageless_cnt = rr_u32(&r);
        VkFramebufferAttachmentImageInfo infos[32];
        VkFormat fmts[32][16];
        VkFramebufferAttachmentsCreateInfo faci = {
            .sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_ATTACHMENTS_CREATE_INFO,
        };
        if (imageless_cnt > 0 && imageless_cnt <= 32) {
            for (uint32_t i = 0; i < imageless_cnt; ++i) {
                memset(&infos[i], 0, sizeof(infos[i]));
                infos[i].sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_ATTACHMENT_IMAGE_INFO;
                infos[i].flags = rr_u32(&r);
                infos[i].usage = rr_u32(&r);
                infos[i].width = rr_u32(&r);
                infos[i].height = rr_u32(&r);
                infos[i].layerCount = rr_u32(&r);
                infos[i].viewFormatCount = rr_u32(&r);
                if (infos[i].viewFormatCount > 16) return VK_ERROR_OUT_OF_HOST_MEMORY;
                rr_read(&r, fmts[i], infos[i].viewFormatCount * sizeof(VkFormat));
                infos[i].pViewFormats = fmts[i];
            }
            faci.attachmentImageInfoCount = imageless_cnt;
            faci.pAttachmentImageInfos = infos;
        }
        VkFramebufferCreateInfo ci = {
            .sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO,
            .pNext = imageless_cnt ? &faci : NULL,
            .flags = flags, .renderPass = rp,
            .attachmentCount = acnt, .pAttachments = (acnt && !imageless_cnt) ? views : NULL,
            .width = w, .height = h, .layers = layers,
        };
        VkFramebuffer fb = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateFramebuffer(hd->dev, &ci, NULL, &fb);
        if (vr == VK_SUCCESS) rb_u64(resp, ht_add(s, (uint64_t)fb));
        return vr;
    }
    case OP_DESTROY_FRAMEBUFFER: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        VkFramebuffer fb = (VkFramebuffer)ht_get(s, id);
        if (hd && fb) hd->fn.vkDestroyFramebuffer(hd->dev, fb, NULL);
        ht_del(s, id);
        return VK_SUCCESS;
    }
    case OP_CREATE_PIPELINE_CACHE: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint32_t flags = rr_u32(&r), sz = rr_u32(&r);
        const uint8_t *init = sz ? rr_view(&r, sz) : NULL;
        VkPipelineCacheCreateInfo ci = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO,
            .flags = flags, .initialDataSize = sz, .pInitialData = init,
        };
        VkPipelineCache pc = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreatePipelineCache(hd->dev, &ci, NULL, &pc);
        if (vr == VK_SUCCESS) rb_u64(resp, ht_add(s, (uint64_t)pc));
        return vr;
    }
    case OP_DESTROY_PIPELINE_CACHE: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        VkPipelineCache pc = (VkPipelineCache)ht_get(s, id);
        if (hd && pc) hd->fn.vkDestroyPipelineCache(hd->dev, pc, NULL);
        ht_del(s, id);
        return VK_SUCCESS;
    }
    case OP_GET_PIPELINE_CACHE_DATA: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkPipelineCache pc = (VkPipelineCache)ht_get(s, rr_u64(&r));
        size_t sz = 0;
        VkResult vr = hd->fn.vkGetPipelineCacheData(hd->dev, pc, &sz, NULL);
        if (vr != VK_SUCCESS) return vr;
        uint8_t *buf = sz ? (uint8_t *)malloc(sz) : NULL;
        vr = hd->fn.vkGetPipelineCacheData(hd->dev, pc, &sz, buf);
        if (vr == VK_SUCCESS) {
            rb_u32(resp, (uint32_t)sz);
            if (sz) rb_write(resp, buf, sz);
        }
        free(buf);
        return vr;
    }
    case OP_MERGE_PIPELINE_CACHES: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkPipelineCache dst = (VkPipelineCache)ht_get(s, rr_u64(&r));
        uint32_t cnt = rr_u32(&r);
        if (cnt > 64) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkPipelineCache srcs[64];
        for (uint32_t i = 0; i < cnt; ++i) srcs[i] = (VkPipelineCache)ht_get(s, rr_u64(&r));
        return hd->fn.vkMergePipelineCaches(hd->dev, dst, cnt, srcs);
    }
    case OP_CREATE_GRAPHICS_PIPELINES: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkPipelineCache cache = (VkPipelineCache)ht_get(s, rr_u64(&r));
        uint32_t cnt = rr_u32(&r);
        if (cnt == 0 || cnt > 16) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkGraphicsPipelineCreateInfo gpcis[16];
        memset(gpcis, 0, sizeof(gpcis));
        // Temporary storage arrays freed after call
        void *to_free[512];
        size_t free_cnt = 0;
#define TRACK(p) do { if (p && free_cnt < 512) to_free[free_cnt++] = (void *)(p); } while (0)
        for (uint32_t i = 0; i < cnt; ++i) {
            VkGraphicsPipelineCreateInfo *g = &gpcis[i];
            g->sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO;
            g->flags = rr_u32(&r);
            uint32_t sc = rr_u32(&r);
            VkPipelineShaderStageCreateInfo *stages = (VkPipelineShaderStageCreateInfo *)calloc(sc ? sc : 1, sizeof(*stages));
            TRACK(stages);
            for (uint32_t j = 0; j < sc; ++j) {
                stages[j].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
                stages[j].flags = rr_u32(&r);
                stages[j].stage = (VkShaderStageFlagBits)rr_u32(&r);
                stages[j].module = (VkShaderModule)ht_get(s, rr_u64(&r));
                char *nm = rr_str_dup(&r); TRACK(nm);
                stages[j].pName = nm ? nm : "main";
                uint32_t has_spec = rr_u32(&r);
                if (has_spec) {
                    VkSpecializationInfo *si = (VkSpecializationInfo *)calloc(1, sizeof(*si)); TRACK(si);
                    si->mapEntryCount = rr_u32(&r);
                    si->dataSize = rr_u32(&r);
                    VkSpecializationMapEntry *me = (VkSpecializationMapEntry *)malloc(si->mapEntryCount * sizeof(*me)); TRACK(me);
                    rr_read(&r, me, si->mapEntryCount * sizeof(*me));
                    void *sd = malloc(si->dataSize ? si->dataSize : 1); TRACK(sd);
                    rr_read(&r, sd, si->dataSize);
                    si->pMapEntries = me; si->pData = sd;
                    stages[j].pSpecializationInfo = si;
                }
            }
            g->stageCount = sc; g->pStages = stages;

            if (rr_u32(&r)) { // VertexInput
                VkPipelineVertexInputStateCreateInfo *vi = (VkPipelineVertexInputStateCreateInfo *)calloc(1, sizeof(*vi)); TRACK(vi);
                vi->sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO;
                vi->flags = rr_u32(&r);
                vi->vertexBindingDescriptionCount = rr_u32(&r);
                vi->vertexAttributeDescriptionCount = rr_u32(&r);
                if (vi->vertexBindingDescriptionCount) {
                    VkVertexInputBindingDescription *bd = (VkVertexInputBindingDescription *)malloc(vi->vertexBindingDescriptionCount * sizeof(*bd)); TRACK(bd);
                    rr_read(&r, bd, vi->vertexBindingDescriptionCount * sizeof(*bd));
                    vi->pVertexBindingDescriptions = bd;
                }
                if (vi->vertexAttributeDescriptionCount) {
                    VkVertexInputAttributeDescription *ad = (VkVertexInputAttributeDescription *)malloc(vi->vertexAttributeDescriptionCount * sizeof(*ad)); TRACK(ad);
                    rr_read(&r, ad, vi->vertexAttributeDescriptionCount * sizeof(*ad));
                    vi->pVertexAttributeDescriptions = ad;
                }
                if (rr_u32(&r)) { // divisor ext
                    VkPipelineVertexInputDivisorStateCreateInfoEXT *dv = (VkPipelineVertexInputDivisorStateCreateInfoEXT *)calloc(1, sizeof(*dv)); TRACK(dv);
                    dv->sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_DIVISOR_STATE_CREATE_INFO_EXT;
                    dv->vertexBindingDivisorCount = rr_u32(&r);
                    VkVertexInputBindingDivisorDescriptionEXT *dd = (VkVertexInputBindingDivisorDescriptionEXT *)malloc(dv->vertexBindingDivisorCount * sizeof(*dd)); TRACK(dd);
                    rr_read(&r, dd, dv->vertexBindingDivisorCount * sizeof(*dd));
                    dv->pVertexBindingDivisors = dd;
                    vi->pNext = dv;
                }
                g->pVertexInputState = vi;
            }
            if (rr_u32(&r)) { // InputAssembly
                VkPipelineInputAssemblyStateCreateInfo *ia = (VkPipelineInputAssemblyStateCreateInfo *)calloc(1, sizeof(*ia)); TRACK(ia);
                rr_read(&r, ia, sizeof(*ia));
                ia->sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO; ia->pNext = NULL;
                g->pInputAssemblyState = ia;
            }
            if (rr_u32(&r)) { // Tessellation
                VkPipelineTessellationStateCreateInfo *ts = (VkPipelineTessellationStateCreateInfo *)calloc(1, sizeof(*ts)); TRACK(ts);
                rr_read(&r, ts, sizeof(*ts));
                ts->sType = VK_STRUCTURE_TYPE_PIPELINE_TESSELLATION_STATE_CREATE_INFO; ts->pNext = NULL;
                g->pTessellationState = ts;
            }
            if (rr_u32(&r)) { // Viewport
                VkPipelineViewportStateCreateInfo *vp = (VkPipelineViewportStateCreateInfo *)calloc(1, sizeof(*vp)); TRACK(vp);
                vp->sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO;
                vp->flags = rr_u32(&r);
                vp->viewportCount = rr_u32(&r);
                uint32_t has_vps = rr_u32(&r);
                if (has_vps && vp->viewportCount) {
                    VkViewport *v = (VkViewport *)malloc(vp->viewportCount * sizeof(*v)); TRACK(v);
                    rr_read(&r, v, vp->viewportCount * sizeof(*v));
                    vp->pViewports = v;
                }
                vp->scissorCount = rr_u32(&r);
                uint32_t has_scs = rr_u32(&r);
                if (has_scs && vp->scissorCount) {
                    VkRect2D *sc2 = (VkRect2D *)malloc(vp->scissorCount * sizeof(*sc2)); TRACK(sc2);
                    rr_read(&r, sc2, vp->scissorCount * sizeof(*sc2));
                    vp->pScissors = sc2;
                }
                g->pViewportState = vp;
            }
            if (rr_u32(&r)) { // Rasterization
                VkPipelineRasterizationStateCreateInfo *rs = (VkPipelineRasterizationStateCreateInfo *)calloc(1, sizeof(*rs)); TRACK(rs);
                rr_read(&r, rs, sizeof(*rs));
                rs->sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO; rs->pNext = NULL;
                VkBaseOutStructure *rtail = (VkBaseOutStructure *)rs;
                if (rr_u32(&r)) { // provoking vertex
                    VkPipelineRasterizationProvokingVertexStateCreateInfoEXT *pv = calloc(1, sizeof(*pv)); TRACK(pv);
                    pv->sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_PROVOKING_VERTEX_STATE_CREATE_INFO_EXT;
                    pv->provokingVertexMode = (VkProvokingVertexModeEXT)rr_u32(&r);
                    rtail->pNext = (VkBaseOutStructure *)pv; rtail = (VkBaseOutStructure *)pv;
                }
                if (rr_u32(&r)) { // line rasterization
                    VkPipelineRasterizationLineStateCreateInfoEXT *lr = calloc(1, sizeof(*lr)); TRACK(lr);
                    rr_read(&r, lr, sizeof(*lr));
                    lr->sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_LINE_STATE_CREATE_INFO_EXT; lr->pNext = NULL;
                    rtail->pNext = (VkBaseOutStructure *)lr; rtail = (VkBaseOutStructure *)lr;
                }
                g->pRasterizationState = rs;
            }
            if (rr_u32(&r)) { // Multisample
                VkPipelineMultisampleStateCreateInfo *ms = (VkPipelineMultisampleStateCreateInfo *)calloc(1, sizeof(*ms)); TRACK(ms);
                rr_read(&r, ms, sizeof(*ms));
                ms->sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO; ms->pNext = NULL; ms->pSampleMask = NULL;
                if (rr_u32(&r)) {
                    VkSampleMask *sm = (VkSampleMask *)malloc(2 * sizeof(VkSampleMask)); TRACK(sm);
                    rr_read(&r, sm, 2 * sizeof(VkSampleMask));
                    ms->pSampleMask = sm;
                }
                g->pMultisampleState = ms;
            }
            if (rr_u32(&r)) { // DepthStencil
                VkPipelineDepthStencilStateCreateInfo *ds = (VkPipelineDepthStencilStateCreateInfo *)calloc(1, sizeof(*ds)); TRACK(ds);
                rr_read(&r, ds, sizeof(*ds));
                ds->sType = VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO; ds->pNext = NULL;
                g->pDepthStencilState = ds;
            }
            if (rr_u32(&r)) { // ColorBlend
                VkPipelineColorBlendStateCreateInfo *cb = (VkPipelineColorBlendStateCreateInfo *)calloc(1, sizeof(*cb)); TRACK(cb);
                rr_read(&r, cb, sizeof(*cb));
                cb->sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO; cb->pNext = NULL; cb->pAttachments = NULL;
                if (cb->attachmentCount) {
                    VkPipelineColorBlendAttachmentState *ca = (VkPipelineColorBlendAttachmentState *)malloc(cb->attachmentCount * sizeof(*ca)); TRACK(ca);
                    rr_read(&r, ca, cb->attachmentCount * sizeof(*ca));
                    cb->pAttachments = ca;
                }
                g->pColorBlendState = cb;
            }
            if (rr_u32(&r)) { // DynamicState
                VkPipelineDynamicStateCreateInfo *dy = (VkPipelineDynamicStateCreateInfo *)calloc(1, sizeof(*dy)); TRACK(dy);
                dy->sType = VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO;
                dy->flags = rr_u32(&r);
                dy->dynamicStateCount = rr_u32(&r);
                if (dy->dynamicStateCount) {
                    VkDynamicState *ds2 = (VkDynamicState *)malloc(dy->dynamicStateCount * sizeof(*ds2)); TRACK(ds2);
                    rr_read(&r, ds2, dy->dynamicStateCount * sizeof(*ds2));
                    dy->pDynamicStates = ds2;
                }
                g->pDynamicState = dy;
            }
            g->layout = (VkPipelineLayout)ht_get(s, rr_u64(&r));
            g->renderPass = (VkRenderPass)ht_get(s, rr_u64(&r));
            g->subpass = rr_u32(&r);
            g->basePipelineHandle = (VkPipeline)ht_get(s, rr_u64(&r));
            g->basePipelineIndex = rr_i32(&r);
        }
        VkPipeline pipes[16];
        memset(pipes, 0, sizeof(pipes));
        VkResult vr = hd->fn.vkCreateGraphicsPipelines(hd->dev, cache, cnt, gpcis, NULL, pipes);
        for (size_t k = 0; k < free_cnt; ++k) free(to_free[k]);
#undef TRACK
        if (vr == VK_SUCCESS) {
            for (uint32_t i = 0; i < cnt; ++i) rb_u64(resp, ht_add(s, (uint64_t)pipes[i]));
        }
        return vr;
    }
    case OP_CREATE_COMPUTE_PIPELINES: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkPipelineCache cache = (VkPipelineCache)ht_get(s, rr_u64(&r));
        uint32_t cnt = rr_u32(&r);
        if (cnt == 0 || cnt > 16) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkComputePipelineCreateInfo cpcis[16];
        memset(cpcis, 0, sizeof(cpcis));
        void *to_free[128]; size_t fc = 0;
        for (uint32_t i = 0; i < cnt; ++i) {
            cpcis[i].sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
            cpcis[i].flags = rr_u32(&r);
            cpcis[i].stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
            cpcis[i].stage.flags = rr_u32(&r);
            cpcis[i].stage.stage = (VkShaderStageFlagBits)rr_u32(&r);
            cpcis[i].stage.module = (VkShaderModule)ht_get(s, rr_u64(&r));
            char *nm = rr_str_dup(&r); if (nm && fc < 128) to_free[fc++] = nm;
            cpcis[i].stage.pName = nm ? nm : "main";
            if (rr_u32(&r)) {
                VkSpecializationInfo *si = calloc(1, sizeof(*si)); if (fc < 128) to_free[fc++] = si;
                si->mapEntryCount = rr_u32(&r); si->dataSize = rr_u32(&r);
                VkSpecializationMapEntry *me = malloc(si->mapEntryCount * sizeof(*me)); if (fc < 128) to_free[fc++] = me;
                rr_read(&r, me, si->mapEntryCount * sizeof(*me));
                void *sd = malloc(si->dataSize ? si->dataSize : 1); if (fc < 128) to_free[fc++] = sd;
                rr_read(&r, sd, si->dataSize);
                si->pMapEntries = me; si->pData = sd;
                cpcis[i].stage.pSpecializationInfo = si;
            }
            cpcis[i].layout = (VkPipelineLayout)ht_get(s, rr_u64(&r));
            cpcis[i].basePipelineHandle = (VkPipeline)ht_get(s, rr_u64(&r));
            cpcis[i].basePipelineIndex = rr_i32(&r);
        }
        VkPipeline pipes[16];
        memset(pipes, 0, sizeof(pipes));
        VkResult vr = hd->fn.vkCreateComputePipelines(hd->dev, cache, cnt, cpcis, NULL, pipes);
        for (size_t k = 0; k < fc; ++k) free(to_free[k]);
        if (vr == VK_SUCCESS) {
            for (uint32_t i = 0; i < cnt; ++i) rb_u64(resp, ht_add(s, (uint64_t)pipes[i]));
        }
        return vr;
    }
    case OP_DESTROY_PIPELINE: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        VkPipeline p = (VkPipeline)ht_get(s, id);
        if (hd && p) hd->fn.vkDestroyPipeline(hd->dev, p, NULL);
        ht_del(s, id);
        return VK_SUCCESS;
    }
    case OP_CREATE_COMMAND_POOL: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkCommandPoolCreateInfo ci = {
            .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
            .flags = rr_u32(&r), .queueFamilyIndex = rr_u32(&r),
        };
        VkCommandPool cp = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateCommandPool(hd->dev, &ci, NULL, &cp);
        if (vr == VK_SUCCESS) rb_u64(resp, ht_add(s, (uint64_t)cp));
        return vr;
    }
    case OP_DESTROY_COMMAND_POOL: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        VkCommandPool cp = (VkCommandPool)ht_get(s, id);
        if (hd && cp) hd->fn.vkDestroyCommandPool(hd->dev, cp, NULL);
        ht_del(s, id);
        return VK_SUCCESS;
    }
    case OP_RESET_COMMAND_POOL: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkCommandPool cp = (VkCommandPool)ht_get(s, rr_u64(&r));
        uint32_t flags = rr_u32(&r);
        return hd->fn.vkResetCommandPool(hd->dev, cp, flags);
    }
    case OP_ALLOC_COMMAND_BUFFERS: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkCommandPool cp = (VkCommandPool)ht_get(s, rr_u64(&r));
        uint32_t level = rr_u32(&r), cnt = rr_u32(&r);
        if (cnt > 256) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkCommandBufferAllocateInfo ai = {
            .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
            .commandPool = cp, .level = (VkCommandBufferLevel)level, .commandBufferCount = cnt,
        };
        VkCommandBuffer cbs[256];
        VkResult vr = hd->fn.vkAllocateCommandBuffers(hd->dev, &ai, cbs);
        if (vr == VK_SUCCESS) {
            for (uint32_t i = 0; i < cnt; ++i) rb_u64(resp, ht_add(s, (uint64_t)(uintptr_t)cbs[i]));
        }
        return vr;
    }
    case OP_FREE_COMMAND_BUFFERS: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkCommandPool cp = (VkCommandPool)ht_get(s, rr_u64(&r));
        uint32_t cnt = rr_u32(&r);
        if (cnt > 256) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkCommandBuffer cbs[256];
        for (uint32_t i = 0; i < cnt; ++i) {
            uint64_t id = rr_u64(&r);
            cbs[i] = (VkCommandBuffer)(uintptr_t)ht_get(s, id);
            ht_del(s, id);
        }
        hd->fn.vkFreeCommandBuffers(hd->dev, cp, cnt, cbs);
        return VK_SUCCESS;
    }
    case OP_RESET_COMMAND_BUFFER: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkCommandBuffer cb = (VkCommandBuffer)(uintptr_t)ht_get(s, rr_u64(&r));
        uint32_t flags = rr_u32(&r);
        return hd->fn.vkResetCommandBuffer(cb, flags);
    }
    case OP_SUBMIT_COMMAND_STREAM: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkCommandBuffer cb = (VkCommandBuffer)(uintptr_t)ht_get(s, rr_u64(&r));
        uint32_t begin_flags = rr_u32(&r);
        uint32_t has_inh = rr_u32(&r);
        VkCommandBufferInheritanceInfo inh = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_INHERITANCE_INFO };
        if (has_inh) {
            inh.renderPass = (VkRenderPass)ht_get(s, rr_u64(&r));
            inh.subpass = rr_u32(&r);
            inh.framebuffer = (VkFramebuffer)ht_get(s, rr_u64(&r));
            inh.occlusionQueryEnable = rr_u32(&r);
            inh.queryFlags = rr_u32(&r);
            inh.pipelineStatistics = rr_u32(&r);
        }
        uint32_t stream_len = rr_u32(&r);
        const uint8_t *stream = rr_view(&r, stream_len);
        if (!hd || !cb || (!stream && stream_len > 0)) return VK_ERROR_UNKNOWN;
        VkCommandBufferBeginInfo bi = {
            .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
            .flags = begin_flags,
            .pInheritanceInfo = has_inh ? &inh : NULL,
        };
        VkResult vr = hd->fn.vkBeginCommandBuffer(cb, &bi);
        if (vr != VK_SUCCESS) return vr;
        vr = host_replay_cmd_stream(s, hd, cb, stream, stream_len);
        if (vr != VK_SUCCESS) return vr;
        return hd->fn.vkEndCommandBuffer(cb);
    }
    case OP_CREATE_FENCE: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkFenceCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO, .flags = rr_u32(&r) };
        VkFence f = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateFence(hd->dev, &ci, NULL, &f);
        if (vr == VK_SUCCESS) rb_u64(resp, ht_add(s, (uint64_t)f));
        return vr;
    }
    case OP_DESTROY_FENCE: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        VkFence f = (VkFence)ht_get(s, id);
        if (hd && f) hd->fn.vkDestroyFence(hd->dev, f, NULL);
        ht_del(s, id);
        return VK_SUCCESS;
    }
    case OP_WAIT_FOR_FENCES: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint32_t cnt = rr_u32(&r), wait_all = rr_u32(&r);
        uint64_t timeout = rr_u64(&r);
        if (cnt > 64) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkFence fs[64];
        for (uint32_t i = 0; i < cnt; ++i) fs[i] = (VkFence)ht_get(s, rr_u64(&r));
        return hd->fn.vkWaitForFences(hd->dev, cnt, fs, wait_all, timeout);
    }
    case OP_RESET_FENCES: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint32_t cnt = rr_u32(&r);
        if (cnt > 64) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkFence fs[64];
        for (uint32_t i = 0; i < cnt; ++i) fs[i] = (VkFence)ht_get(s, rr_u64(&r));
        return hd->fn.vkResetFences(hd->dev, cnt, fs);
    }
    case OP_GET_FENCE_STATUS: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkFence f = (VkFence)ht_get(s, rr_u64(&r));
        return hd->fn.vkGetFenceStatus(hd->dev, f);
    }
    case OP_CREATE_SEMAPHORE: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint32_t flags = rr_u32(&r), is_tl = rr_u32(&r);
        uint64_t init_val = rr_u64(&r);
        VkSemaphoreTypeCreateInfo stci = {
            .sType = VK_STRUCTURE_TYPE_SEMAPHORE_TYPE_CREATE_INFO,
            .semaphoreType = VK_SEMAPHORE_TYPE_TIMELINE,
            .initialValue = init_val,
        };
        VkSemaphoreCreateInfo ci = {
            .sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO,
            .pNext = is_tl ? &stci : NULL,
            .flags = flags,
        };
        VkSemaphore sem = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateSemaphore(hd->dev, &ci, NULL, &sem);
        if (vr == VK_SUCCESS) rb_u64(resp, ht_add(s, (uint64_t)sem));
        return vr;
    }
    case OP_DESTROY_SEMAPHORE: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        VkSemaphore sem = (VkSemaphore)ht_get(s, id);
        if (hd && sem) hd->fn.vkDestroySemaphore(hd->dev, sem, NULL);
        ht_del(s, id);
        return VK_SUCCESS;
    }
    case OP_GET_SEMAPHORE_COUNTER_VALUE: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkSemaphore sem = (VkSemaphore)ht_get(s, rr_u64(&r));
        uint64_t val = 0;
        VkResult vr = hd->fn.vkGetSemaphoreCounterValueKHR
                          ? hd->fn.vkGetSemaphoreCounterValueKHR(hd->dev, sem, &val)
                          : VK_ERROR_EXTENSION_NOT_PRESENT;
        if (vr == VK_SUCCESS) rb_u64(resp, val);
        return vr;
    }
    case OP_WAIT_SEMAPHORES: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint32_t flags = rr_u32(&r), cnt = rr_u32(&r);
        uint64_t timeout = rr_u64(&r);
        if (cnt > 64) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkSemaphore sems[64]; uint64_t vals[64];
        for (uint32_t i = 0; i < cnt; ++i) { sems[i] = (VkSemaphore)ht_get(s, rr_u64(&r)); vals[i] = rr_u64(&r); }
        VkSemaphoreWaitInfo wi = {
            .sType = VK_STRUCTURE_TYPE_SEMAPHORE_WAIT_INFO,
            .flags = flags, .semaphoreCount = cnt, .pSemaphores = sems, .pValues = vals,
        };
        return hd->fn.vkWaitSemaphoresKHR ? hd->fn.vkWaitSemaphoresKHR(hd->dev, &wi, timeout) : VK_ERROR_EXTENSION_NOT_PRESENT;
    }
    case OP_SIGNAL_SEMAPHORE: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkSemaphore sem = (VkSemaphore)ht_get(s, rr_u64(&r));
        uint64_t val = rr_u64(&r);
        VkSemaphoreSignalInfo si = { .sType = VK_STRUCTURE_TYPE_SEMAPHORE_SIGNAL_INFO, .semaphore = sem, .value = val };
        return hd->fn.vkSignalSemaphoreKHR ? hd->fn.vkSignalSemaphoreKHR(hd->dev, &si) : VK_ERROR_EXTENSION_NOT_PRESENT;
    }
    case OP_CREATE_EVENT: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkEventCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_EVENT_CREATE_INFO, .flags = rr_u32(&r) };
        VkEvent ev = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateEvent(hd->dev, &ci, NULL, &ev);
        if (vr == VK_SUCCESS) rb_u64(resp, ht_add(s, (uint64_t)ev));
        return vr;
    }
    case OP_DESTROY_EVENT: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        VkEvent ev = (VkEvent)ht_get(s, id);
        if (hd && ev) hd->fn.vkDestroyEvent(hd->dev, ev, NULL);
        ht_del(s, id);
        return VK_SUCCESS;
    }
    case OP_GET_EVENT_STATUS: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        return hd->fn.vkGetEventStatus(hd->dev, (VkEvent)ht_get(s, rr_u64(&r)));
    }
    case OP_SET_EVENT: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        return hd->fn.vkSetEvent(hd->dev, (VkEvent)ht_get(s, rr_u64(&r)));
    }
    case OP_RESET_EVENT: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        return hd->fn.vkResetEvent(hd->dev, (VkEvent)ht_get(s, rr_u64(&r)));
    }
    case OP_CREATE_QUERY_POOL: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkQueryPoolCreateInfo ci = {
            .sType = VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO,
            .flags = rr_u32(&r), .queryType = (VkQueryType)rr_u32(&r),
            .queryCount = rr_u32(&r), .pipelineStatistics = rr_u32(&r),
        };
        VkQueryPool qp = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateQueryPool(hd->dev, &ci, NULL, &qp);
        if (vr == VK_SUCCESS) rb_u64(resp, ht_add(s, (uint64_t)qp));
        return vr;
    }
    case OP_DESTROY_QUERY_POOL: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        VkQueryPool qp = (VkQueryPool)ht_get(s, id);
        if (hd && qp) hd->fn.vkDestroyQueryPool(hd->dev, qp, NULL);
        ht_del(s, id);
        return VK_SUCCESS;
    }
    case OP_GET_QUERY_POOL_RESULTS: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkQueryPool qp = (VkQueryPool)ht_get(s, rr_u64(&r));
        uint32_t fq = rr_u32(&r), qc = rr_u32(&r);
        uint64_t dsz = rr_u64(&r), stride = rr_u64(&r);
        uint32_t flags = rr_u32(&r);
        if (dsz > 1024 * 1024) return VK_ERROR_OUT_OF_HOST_MEMORY;
        uint8_t *buf = (uint8_t *)calloc(1, dsz ? (size_t)dsz : 1);
        VkResult vr = hd->fn.vkGetQueryPoolResults(hd->dev, qp, fq, qc, (size_t)dsz, buf, stride, flags);
        if (vr == VK_SUCCESS || vr == VK_NOT_READY) rb_write(resp, buf, (size_t)dsz);
        free(buf);
        return vr;
    }
    case OP_RESET_QUERY_POOL: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkQueryPool qp = (VkQueryPool)ht_get(s, rr_u64(&r));
        uint32_t fq = rr_u32(&r), qc = rr_u32(&r);
        if (hd->fn.vkResetQueryPoolEXT) hd->fn.vkResetQueryPoolEXT(hd->dev, qp, fq, qc);
        return VK_SUCCESS;
    }
    case OP_QUEUE_SUBMIT: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkQueue q = (VkQueue)(uintptr_t)ht_get(s, rr_u64(&r));
        uint32_t scnt = rr_u32(&r);
        VkFence fence = (VkFence)ht_get(s, rr_u64(&r));
        if (scnt > 32) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkSubmitInfo sis[32];
        VkTimelineSemaphoreSubmitInfo tsis[32];
        VkSemaphore wsems[256], ssems[256];
        VkPipelineStageFlags wstages[256];
        VkCommandBuffer cbs[256];
        uint64_t wvals[256], svals[256];
        uint32_t wu = 0, su = 0, cu = 0, wvu = 0, svu = 0;
        memset(sis, 0, sizeof(sis));
        memset(tsis, 0, sizeof(tsis));
        for (uint32_t i = 0; i < scnt; ++i) {
            sis[i].sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
            uint32_t wc = rr_u32(&r), cc = rr_u32(&r), sc = rr_u32(&r), has_tl = rr_u32(&r);
            if (wc) {
                sis[i].waitSemaphoreCount = wc;
                sis[i].pWaitSemaphores = &wsems[wu];
                sis[i].pWaitDstStageMask = &wstages[wu];
                for (uint32_t j = 0; j < wc; ++j) {
                    wsems[wu] = (VkSemaphore)ht_get(s, rr_u64(&r));
                    wstages[wu] = rr_u32(&r);
                    wu++;
                }
            }
            if (cc) {
                sis[i].commandBufferCount = cc;
                sis[i].pCommandBuffers = &cbs[cu];
                for (uint32_t j = 0; j < cc; ++j) cbs[cu++] = (VkCommandBuffer)(uintptr_t)ht_get(s, rr_u64(&r));
            }
            if (sc) {
                sis[i].signalSemaphoreCount = sc;
                sis[i].pSignalSemaphores = &ssems[su];
                for (uint32_t j = 0; j < sc; ++j) ssems[su++] = (VkSemaphore)ht_get(s, rr_u64(&r));
            }
            if (has_tl) {
                uint32_t wvc = rr_u32(&r), svc = rr_u32(&r);
                tsis[i].sType = VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO;
                tsis[i].waitSemaphoreValueCount = wvc;
                tsis[i].pWaitSemaphoreValues = wvc ? &wvals[wvu] : NULL;
                for (uint32_t j = 0; j < wvc; ++j) wvals[wvu++] = rr_u64(&r);
                tsis[i].signalSemaphoreValueCount = svc;
                tsis[i].pSignalSemaphoreValues = svc ? &svals[svu] : NULL;
                for (uint32_t j = 0; j < svc; ++j) svals[svu++] = rr_u64(&r);
                sis[i].pNext = &tsis[i];
            }
        }
        return hd->fn.vkQueueSubmit(q, scnt, scnt ? sis : NULL, fence);
    }
    case OP_QUEUE_SUBMIT2: {
        HostDevice *hd = find_dev(s, rr_u64(&r));
        VkQueue q = (VkQueue)(uintptr_t)ht_get(s, rr_u64(&r));
        uint32_t scnt = rr_u32(&r);
        VkFence fence = (VkFence)ht_get(s, rr_u64(&r));
        if (!hd->fn.vkQueueSubmit2KHR || scnt > 32) return VK_ERROR_EXTENSION_NOT_PRESENT;
        VkSubmitInfo2 sis[32];
        VkSemaphoreSubmitInfo wsems[256], ssems[256];
        VkCommandBufferSubmitInfo cbs[256];
        uint32_t wu = 0, su = 0, cu = 0;
        memset(sis, 0, sizeof(sis));
        for (uint32_t i = 0; i < scnt; ++i) {
            sis[i].sType = VK_STRUCTURE_TYPE_SUBMIT_INFO_2;
            sis[i].flags = rr_u32(&r);
            uint32_t wc = rr_u32(&r), cc = rr_u32(&r), sc = rr_u32(&r);
            if (wc) {
                sis[i].waitSemaphoreInfoCount = wc;
                sis[i].pWaitSemaphoreInfos = &wsems[wu];
                for (uint32_t j = 0; j < wc; ++j) {
                    memset(&wsems[wu], 0, sizeof(VkSemaphoreSubmitInfo));
                    wsems[wu].sType = VK_STRUCTURE_TYPE_SEMAPHORE_SUBMIT_INFO;
                    wsems[wu].semaphore = (VkSemaphore)ht_get(s, rr_u64(&r));
                    wsems[wu].value = rr_u64(&r);
                    wsems[wu].stageMask = rr_u64(&r);
                    wsems[wu].deviceIndex = rr_u32(&r);
                    wu++;
                }
            }
            if (cc) {
                sis[i].commandBufferInfoCount = cc;
                sis[i].pCommandBufferInfos = &cbs[cu];
                for (uint32_t j = 0; j < cc; ++j) {
                    memset(&cbs[cu], 0, sizeof(VkCommandBufferSubmitInfo));
                    cbs[cu].sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_SUBMIT_INFO;
                    cbs[cu].commandBuffer = (VkCommandBuffer)(uintptr_t)ht_get(s, rr_u64(&r));
                    cbs[cu].deviceMask = rr_u32(&r);
                    cu++;
                }
            }
            if (sc) {
                sis[i].signalSemaphoreInfoCount = sc;
                sis[i].pSignalSemaphoreInfos = &ssems[su];
                for (uint32_t j = 0; j < sc; ++j) {
                    memset(&ssems[su], 0, sizeof(VkSemaphoreSubmitInfo));
                    ssems[su].sType = VK_STRUCTURE_TYPE_SEMAPHORE_SUBMIT_INFO;
                    ssems[su].semaphore = (VkSemaphore)ht_get(s, rr_u64(&r));
                    ssems[su].value = rr_u64(&r);
                    ssems[su].stageMask = rr_u64(&r);
                    ssems[su].deviceIndex = rr_u32(&r);
                    su++;
                }
            }
        }
        return hd->fn.vkQueueSubmit2KHR(q, scnt, scnt ? sis : NULL, fence);
    }
    default:
        return VK_ERROR_FEATURE_NOT_PRESENT;
    }
}

static void cleanup_session(HostSession *s) {
    while (s->mems) {
        HostMem *hm = s->mems;
        s->mems = hm->next;
        if (hm->hd) {
            if (hm->mapped) hm->hd->fn.vkUnmapMemory(hm->hd->dev, hm->mem);
            hm->hd->fn.vkFreeMemory(hm->hd->dev, hm->mem, NULL);
        }
        pthread_mutex_lock(&g_quota_lock);
        if (g_allocated_bytes >= hm->size) g_allocated_bytes -= hm->size;
        pthread_mutex_unlock(&g_quota_lock);
        free(hm);
    }
    while (s->devs) {
        HostDevice *hd = s->devs;
        s->devs = hd->next;
        hd->fn.vkDeviceWaitIdle(hd->dev);
        hd->fn.vkDestroyDevice(hd->dev, NULL);
        free(hd);
    }
    if (s->inst && s->ifn.vkDestroyInstance) {
        s->ifn.vkDestroyInstance(s->inst, NULL);
        s->inst = VK_NULL_HANDLE;
    }
    free(s->ht.vals);
    close(s->fd);
    free(s);
}

static void *client_thread(void *arg) {
    int cfd = (int)(intptr_t)arg;
    int one = 1;
    setsockopt(cfd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    int buf_sz = 1 << 20;
    setsockopt(cfd, SOL_SOCKET, SO_RCVBUF, &buf_sz, sizeof(buf_sz));
    setsockopt(cfd, SOL_SOCKET, SO_SNDBUF, &buf_sz, sizeof(buf_sz));

    // 1. Fail-closed 64-byte hex auth handshake
    VkRemAuthReq areq;
    if (!sock_recv_all(cfd, &areq, sizeof(areq))) {
        close(cfd);
        return NULL;
    }
    VkRemAuthResp aresp = {
        .magic = VKREM_MAGIC,
        .status = VKREM_AUTH_FAILED,
        .flags = g_hostfs_dir[0] ? VKREM_FLAG_HOSTFS : 0u,
    };
    if (areq.magic != VKREM_MAGIC || areq.version != VKREM_PROTO_VERSION ||
        !ct_eq(areq.token, g_auth_token, VKREM_TOKEN_HEX_LEN)) {
        fprintf(stderr, "vk_remote_host: AUTH_REJECTED (fail-closed)\n");
        sock_send_all(cfd, &aresp, sizeof(aresp));
        close(cfd);
        return NULL;
    }
    aresp.status = VKREM_AUTH_OK;
    if (!sock_send_all(cfd, &aresp, sizeof(aresp))) {
        close(cfd);
        return NULL;
    }

    HostSession *s = (HostSession *)calloc(1, sizeof(HostSession));
    s->fd = cfd;
    s->ht.next_id = 1;

    RemBuf resp;
    rb_init(&resp, 65536);
    uint8_t *req_buf = NULL;
    size_t req_cap = 0;

    while (true) {
        VkRemReqHdr hdr;
        if (!sock_recv_all(cfd, &hdr, sizeof(hdr))) break;
        if (hdr.payload_len > (256u << 20)) break;
        if (hdr.payload_len > req_cap) {
            uint8_t *nb = (uint8_t *)realloc(req_buf, hdr.payload_len);
            if (!nb) break;
            req_buf = nb;
            req_cap = hdr.payload_len;
        }
        if (hdr.payload_len > 0 && !sock_recv_all(cfd, req_buf, hdr.payload_len)) break;

        rb_reset(&resp);
        uint32_t rflags = 0;
        VkResult vr = handle_rpc(s, hdr.opcode, hdr.flags, req_buf, hdr.payload_len, &resp, &rflags);

        VkRemRespHdr rhdr = {
            .vk_result = (int32_t)vr,
            .flags = rflags,
            .payload_len = (uint32_t)resp.len,
        };
        if (!sock_send_all(cfd, &rhdr, sizeof(rhdr))) break;
        if (resp.len > 0 && !sock_send_all(cfd, resp.data, resp.len)) break;
    }

    free(req_buf);
    rb_free(&resp);
    cleanup_session(s);
    return NULL;
}

static bool load_token_file(const char *path) {
    int fd = open(path, O_RDONLY);
    if (fd < 0) return false;
    char tmp[128];
    ssize_t n = read(fd, tmp, sizeof(tmp) - 1);
    close(fd);
    if (n < (ssize_t)VKREM_TOKEN_HEX_LEN) return false;
    memcpy(g_auth_token, tmp, VKREM_TOKEN_HEX_LEN);
    return true;
}

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);
    int port = 0;
    const char *token_file = NULL;
    const char *ready_file = NULL;

    for (int i = 1; i < argc; ++i) {
        if (strcmp(argv[i], "--port") == 0 && i + 1 < argc) {
            port = atoi(argv[++i]);
        } else if (strcmp(argv[i], "--token-file") == 0 && i + 1 < argc) {
            token_file = argv[++i];
        } else if (strcmp(argv[i], "--quota-bytes") == 0 && i + 1 < argc) {
            g_quota_bytes = strtoull(argv[++i], NULL, 10);
        } else if (strcmp(argv[i], "--hostfs-dir") == 0 && i + 1 < argc) {
            snprintf(g_hostfs_dir, sizeof(g_hostfs_dir), "%s", argv[++i]);
        } else if (strcmp(argv[i], "--ready-file") == 0 && i + 1 < argc) {
            ready_file = argv[++i];
        }
    }
    if (port <= 0 || !token_file || !load_token_file(token_file)) {
        fprintf(stderr, "vk_remote_host: invalid --port or --token-file\n");
        return 2;
    }
    if (!load_host_vulkan()) return 3;

    int lfd = socket(AF_INET, SOCK_STREAM, 0);
    if (lfd < 0) return 4;
    int one = 1;
    setsockopt(lfd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = htons((uint16_t)port);
    if (bind(lfd, (struct sockaddr *)&addr, sizeof(addr)) != 0 || listen(lfd, 16) != 0) {
        fprintf(stderr, "vk_remote_host: bind/listen port %d failed errno=%d\n", port, errno);
        close(lfd);
        return 5;
    }

    if (ready_file) {
        FILE *f = fopen(ready_file, "wb");
        if (f) {
            fprintf(f, "READY %d %d\n", port, (int)getpid());
            fclose(f);
        }
    }
    fprintf(stderr, "vk_remote_host: listening 127.0.0.1:%d quota=%llu hostfs=%s pid=%d\n",
            port, (unsigned long long)g_quota_bytes, g_hostfs_dir[0] ? "on" : "off", (int)getpid());

    while (true) {
        int cfd = accept(lfd, NULL, NULL);
        if (cfd < 0) {
            if (errno == EINTR) continue;
            break;
        }
        pthread_t th;
        pthread_attr_t attr;
        pthread_attr_init(&attr);
        pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
        if (pthread_create(&th, &attr, client_thread, (void *)(intptr_t)cfd) != 0) {
            close(cfd);
        }
        pthread_attr_destroy(&attr);
    }
    close(lfd);
    return 0;
}
