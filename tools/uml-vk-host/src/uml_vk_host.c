/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Orchestella Production Host Vulkan Remoting Daemon (libuml_vk_host.so)
 * Independent 16 KB-aligned PIE executable packaged in lib/arm64-v8a/libuml_vk_host.so.
 * Production opens only libvulkan.so. A separate QA executable can bind
 * one build-pinned sibling ICD. Neither has a DT_NEEDED Vulkan dependency.
 * Strictly anonymized: NEVER exposes or logs raw deviceName, vendorID, deviceID,
 * driverName, driverInfo, pipelineCacheUUID, deviceUUID, or host personal paths. */
#define _GNU_SOURCE
#define VK_NO_PROTOTYPES
#ifdef __ANDROID__
#define VK_USE_PLATFORM_ANDROID_KHR
#endif

#include <arpa/inet.h>
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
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
#include <sys/time.h>
#include <time.h>
#include <unistd.h>
#include <vulkan/vulkan.h>

#include "../generated/vk_remoting_ext_allowlist_gen.h"
#include "../generated/vk_remoting_pnext_gen.h"
#include "uml_vk_handles.h"
#include "uml_vk_probe.h"
#include "uml_vk_quota.h"
#include "uml_vk_spirv.inc"
#include "vk_remoting_proto.h"

/* -------------------------------------------------------------------------
 * Global daemon configuration & state
 * ------------------------------------------------------------------------- */
static char              g_auth_token[VKREM_TOKEN_HEX_LEN];
static UmlVkQuota        g_quota;
static UmlVkQuotaConfig  g_quota_cfg = {
    .quota_bytes = VKREM_DEFAULT_QUOTA_BYTES,
    .max_single_alloc_bytes = VKREM_DEFAULT_MAX_SINGLE_ALLOC_BYTES,
    .max_alloc_count = VKREM_DEFAULT_MAX_ALLOC_COUNT,
    .max_handles = VKREM_DEFAULT_MAX_HANDLES,
};
static uint32_t          g_max_clients = VKREM_DEFAULT_MAX_CLIENTS;
static char              g_hostfs_dir[512] = {0};
static char              g_ready_file[512] = {0};
static atomic_uint       g_hostfs_seq = 1u;
static volatile sig_atomic_t g_shutdown_requested = 0;
/* A detached driver wait may outlive its client thread. Retire only this
 * dedicated helper process; never dlclose the driver under that wait. */
static atomic_bool g_quarantine_seen = false;

#define UML_VK_MAX_TRACKED_CLIENTS 64u
typedef struct {
    bool      active;
    bool      exited;
    int       fd;
    pthread_t tid;
} ClientSlot;

static pthread_mutex_t   g_clients_lock = PTHREAD_MUTEX_INITIALIZER;
static ClientSlot        g_clients[UML_VK_MAX_TRACKED_CLIENTS];
static uint32_t          g_active_sessions; /* guarded by g_clients_lock */

static void *g_vk_lib = NULL;
static PFN_vkGetInstanceProcAddr      g_vkGetInstanceProcAddr = NULL;
static PFN_vkEnumerateInstanceVersion g_vkEnumerateInstanceVersion = NULL;
static PFN_vkCreateInstance           g_vkCreateInstance = NULL;

/* -------------------------------------------------------------------------
 * Vulkan dispatch tables
 * ------------------------------------------------------------------------- */
typedef struct {
    PFN_vkDestroyInstance                            vkDestroyInstance;
    PFN_vkEnumeratePhysicalDevices                   vkEnumeratePhysicalDevices;
    PFN_vkGetPhysicalDeviceProperties                vkGetPhysicalDeviceProperties;
    PFN_vkGetPhysicalDeviceProperties2               vkGetPhysicalDeviceProperties2;
    PFN_vkGetPhysicalDeviceFeatures                  vkGetPhysicalDeviceFeatures;
    PFN_vkGetPhysicalDeviceFeatures2                 vkGetPhysicalDeviceFeatures2;
    PFN_vkGetPhysicalDeviceQueueFamilyProperties     vkGetPhysicalDeviceQueueFamilyProperties;
    PFN_vkGetPhysicalDeviceQueueFamilyProperties2    vkGetPhysicalDeviceQueueFamilyProperties2;
    PFN_vkGetPhysicalDeviceMemoryProperties          vkGetPhysicalDeviceMemoryProperties;
    PFN_vkGetPhysicalDeviceMemoryProperties2         vkGetPhysicalDeviceMemoryProperties2;
    PFN_vkEnumerateDeviceExtensionProperties         vkEnumerateDeviceExtensionProperties;
    PFN_vkGetPhysicalDeviceFormatProperties          vkGetPhysicalDeviceFormatProperties;
    PFN_vkGetPhysicalDeviceFormatProperties2         vkGetPhysicalDeviceFormatProperties2;
    PFN_vkGetPhysicalDeviceImageFormatProperties     vkGetPhysicalDeviceImageFormatProperties;
    PFN_vkGetPhysicalDeviceImageFormatProperties2    vkGetPhysicalDeviceImageFormatProperties2;
    PFN_vkGetPhysicalDeviceSparseImageFormatProperties vkGetPhysicalDeviceSparseImageFormatProperties;
    PFN_vkGetPhysicalDeviceMultisamplePropertiesEXT  vkGetPhysicalDeviceMultisamplePropertiesEXT;
    PFN_vkCreateDevice                               vkCreateDevice;
    PFN_vkGetDeviceProcAddr                          vkGetDeviceProcAddr;
} HostInstFns;

typedef struct {
    PFN_vkDestroyDevice                       vkDestroyDevice;
    PFN_vkGetDeviceQueue                      vkGetDeviceQueue;
    PFN_vkGetDeviceQueue2                     vkGetDeviceQueue2;
    PFN_vkDeviceWaitIdle                      vkDeviceWaitIdle;
    PFN_vkQueueWaitIdle                       vkQueueWaitIdle;
    PFN_vkAllocateMemory                      vkAllocateMemory;
    PFN_vkFreeMemory                          vkFreeMemory;
    PFN_vkMapMemory                           vkMapMemory;
    PFN_vkUnmapMemory                         vkUnmapMemory;
    PFN_vkFlushMappedMemoryRanges             vkFlushMappedMemoryRanges;
    PFN_vkInvalidateMappedMemoryRanges        vkInvalidateMappedMemoryRanges;
    PFN_vkGetDeviceMemoryCommitment           vkGetDeviceMemoryCommitment;
    PFN_vkCreateBuffer                        vkCreateBuffer;
    PFN_vkDestroyBuffer                       vkDestroyBuffer;
    PFN_vkGetBufferMemoryRequirements         vkGetBufferMemoryRequirements;
    PFN_vkGetBufferMemoryRequirements2        vkGetBufferMemoryRequirements2;
    PFN_vkGetDeviceBufferMemoryRequirements   vkGetDeviceBufferMemoryRequirements;
    PFN_vkBindBufferMemory                    vkBindBufferMemory;
    PFN_vkBindBufferMemory2                   vkBindBufferMemory2;
    PFN_vkGetBufferDeviceAddressKHR           vkGetBufferDeviceAddressKHR;
    PFN_vkCreateBufferView                    vkCreateBufferView;
    PFN_vkDestroyBufferView                   vkDestroyBufferView;
    PFN_vkCreateImage                         vkCreateImage;
    PFN_vkDestroyImage                        vkDestroyImage;
    PFN_vkGetImageMemoryRequirements          vkGetImageMemoryRequirements;
    PFN_vkGetImageMemoryRequirements2         vkGetImageMemoryRequirements2;
    PFN_vkGetDeviceImageMemoryRequirements    vkGetDeviceImageMemoryRequirements;
    PFN_vkBindImageMemory                     vkBindImageMemory;
    PFN_vkBindImageMemory2                    vkBindImageMemory2;
    PFN_vkGetImageSubresourceLayout           vkGetImageSubresourceLayout;
    PFN_vkCreateImageView                     vkCreateImageView;
    PFN_vkDestroyImageView                    vkDestroyImageView;
    PFN_vkCreateSampler                       vkCreateSampler;
    PFN_vkDestroySampler                      vkDestroySampler;
    PFN_vkCreateShaderModule                  vkCreateShaderModule;
    PFN_vkDestroyShaderModule                 vkDestroyShaderModule;
    PFN_vkCreateDescriptorSetLayout           vkCreateDescriptorSetLayout;
    PFN_vkDestroyDescriptorSetLayout          vkDestroyDescriptorSetLayout;
    PFN_vkGetDescriptorSetLayoutSupport       vkGetDescriptorSetLayoutSupport;
    PFN_vkCreatePipelineLayout                vkCreatePipelineLayout;
    PFN_vkDestroyPipelineLayout               vkDestroyPipelineLayout;
    PFN_vkCreateDescriptorPool                vkCreateDescriptorPool;
    PFN_vkDestroyDescriptorPool               vkDestroyDescriptorPool;
    PFN_vkResetDescriptorPool                 vkResetDescriptorPool;
    PFN_vkAllocateDescriptorSets              vkAllocateDescriptorSets;
    PFN_vkFreeDescriptorSets                  vkFreeDescriptorSets;
    PFN_vkUpdateDescriptorSets                vkUpdateDescriptorSets;
    PFN_vkCreateDescriptorUpdateTemplate      vkCreateDescriptorUpdateTemplate;
    PFN_vkDestroyDescriptorUpdateTemplate     vkDestroyDescriptorUpdateTemplate;
    PFN_vkUpdateDescriptorSetWithTemplate     vkUpdateDescriptorSetWithTemplate;
    PFN_vkCreateRenderPass                    vkCreateRenderPass;
    PFN_vkCreateRenderPass2KHR                vkCreateRenderPass2KHR;
    PFN_vkDestroyRenderPass                   vkDestroyRenderPass;
    PFN_vkGetRenderAreaGranularity            vkGetRenderAreaGranularity;
    PFN_vkCreateFramebuffer                   vkCreateFramebuffer;
    PFN_vkDestroyFramebuffer                  vkDestroyFramebuffer;
    PFN_vkCreatePipelineCache                 vkCreatePipelineCache;
    PFN_vkDestroyPipelineCache                vkDestroyPipelineCache;
    PFN_vkGetPipelineCacheData                vkGetPipelineCacheData;
    PFN_vkMergePipelineCaches                 vkMergePipelineCaches;
    PFN_vkCreateGraphicsPipelines             vkCreateGraphicsPipelines;
    PFN_vkCreateComputePipelines              vkCreateComputePipelines;
    PFN_vkDestroyPipeline                     vkDestroyPipeline;
    PFN_vkCreateCommandPool                   vkCreateCommandPool;
    PFN_vkDestroyCommandPool                  vkDestroyCommandPool;
    PFN_vkResetCommandPool                    vkResetCommandPool;
    PFN_vkAllocateCommandBuffers              vkAllocateCommandBuffers;
    PFN_vkFreeCommandBuffers                  vkFreeCommandBuffers;
    PFN_vkBeginCommandBuffer                  vkBeginCommandBuffer;
    PFN_vkEndCommandBuffer                    vkEndCommandBuffer;
    PFN_vkResetCommandBuffer                  vkResetCommandBuffer;
    PFN_vkCreateFence                         vkCreateFence;
    PFN_vkDestroyFence                        vkDestroyFence;
    PFN_vkWaitForFences                       vkWaitForFences;
    PFN_vkResetFences                         vkResetFences;
    PFN_vkGetFenceStatus                      vkGetFenceStatus;
    PFN_vkCreateSemaphore                     vkCreateSemaphore;
    PFN_vkDestroySemaphore                    vkDestroySemaphore;
    PFN_vkGetSemaphoreCounterValueKHR         vkGetSemaphoreCounterValueKHR;
    PFN_vkWaitSemaphoresKHR                   vkWaitSemaphoresKHR;
    PFN_vkSignalSemaphoreKHR                  vkSignalSemaphoreKHR;
    PFN_vkCreateEvent                         vkCreateEvent;
    PFN_vkDestroyEvent                        vkDestroyEvent;
    PFN_vkGetEventStatus                      vkGetEventStatus;
    PFN_vkSetEvent                            vkSetEvent;
    PFN_vkResetEvent                          vkResetEvent;
    PFN_vkCreateQueryPool                     vkCreateQueryPool;
    PFN_vkDestroyQueryPool                    vkDestroyQueryPool;
    PFN_vkGetQueryPoolResults                 vkGetQueryPoolResults;
    PFN_vkResetQueryPoolEXT                   vkResetQueryPoolEXT;
    PFN_vkQueueSubmit                         vkQueueSubmit;
    PFN_vkQueueSubmit2KHR                     vkQueueSubmit2KHR;
    PFN_vkGetFenceFdKHR                       vkGetFenceFdKHR;
    /* Command buffer recording fns */
    PFN_vkCmdBeginRenderPass                  vkCmdBeginRenderPass;
    PFN_vkCmdBeginRenderPass2KHR              vkCmdBeginRenderPass2KHR;
    PFN_vkCmdNextSubpass                      vkCmdNextSubpass;
    PFN_vkCmdNextSubpass2KHR                  vkCmdNextSubpass2KHR;
    PFN_vkCmdEndRenderPass                    vkCmdEndRenderPass;
    PFN_vkCmdEndRenderPass2KHR                vkCmdEndRenderPass2KHR;
    PFN_vkCmdBeginRenderingKHR                vkCmdBeginRenderingKHR;
    PFN_vkCmdEndRenderingKHR                  vkCmdEndRenderingKHR;
    PFN_vkCmdBindPipeline                     vkCmdBindPipeline;
    PFN_vkCmdBindVertexBuffers                vkCmdBindVertexBuffers;
    PFN_vkCmdBindVertexBuffers2EXT            vkCmdBindVertexBuffers2EXT;
    PFN_vkCmdBindIndexBuffer                  vkCmdBindIndexBuffer;
    PFN_vkCmdBindDescriptorSets               vkCmdBindDescriptorSets;
    PFN_vkCmdPushConstants                    vkCmdPushConstants;
    PFN_vkCmdPushDescriptorSetKHR             vkCmdPushDescriptorSetKHR;
    PFN_vkCmdSetViewport                      vkCmdSetViewport;
    PFN_vkCmdSetScissor                       vkCmdSetScissor;
    PFN_vkCmdSetLineWidth                     vkCmdSetLineWidth;
    PFN_vkCmdSetDepthBias                     vkCmdSetDepthBias;
    PFN_vkCmdSetBlendConstants                vkCmdSetBlendConstants;
    PFN_vkCmdSetDepthBounds                   vkCmdSetDepthBounds;
    PFN_vkCmdSetStencilCompareMask            vkCmdSetStencilCompareMask;
    PFN_vkCmdSetStencilWriteMask              vkCmdSetStencilWriteMask;
    PFN_vkCmdSetStencilReference              vkCmdSetStencilReference;
    PFN_vkCmdSetCullModeEXT                   vkCmdSetCullModeEXT;
    PFN_vkCmdSetFrontFaceEXT                  vkCmdSetFrontFaceEXT;
    PFN_vkCmdSetPrimitiveTopologyEXT          vkCmdSetPrimitiveTopologyEXT;
    PFN_vkCmdSetViewportWithCountEXT          vkCmdSetViewportWithCountEXT;
    PFN_vkCmdSetScissorWithCountEXT           vkCmdSetScissorWithCountEXT;
    PFN_vkCmdSetDepthTestEnableEXT            vkCmdSetDepthTestEnableEXT;
    PFN_vkCmdSetDepthWriteEnableEXT           vkCmdSetDepthWriteEnableEXT;
    PFN_vkCmdSetDepthCompareOpEXT             vkCmdSetDepthCompareOpEXT;
    PFN_vkCmdSetDepthBoundsTestEnableEXT      vkCmdSetDepthBoundsTestEnableEXT;
    PFN_vkCmdSetStencilTestEnableEXT          vkCmdSetStencilTestEnableEXT;
    PFN_vkCmdSetStencilOpEXT                  vkCmdSetStencilOpEXT;
    PFN_vkCmdSetLineStippleEXT                vkCmdSetLineStippleEXT;
    PFN_vkCmdSetSampleLocationsEXT            vkCmdSetSampleLocationsEXT;
    PFN_vkCmdDraw                             vkCmdDraw;
    PFN_vkCmdDrawIndexed                      vkCmdDrawIndexed;
    PFN_vkCmdDrawIndirect                     vkCmdDrawIndirect;
    PFN_vkCmdDrawIndexedIndirect              vkCmdDrawIndexedIndirect;
    PFN_vkCmdDrawIndirectCountKHR             vkCmdDrawIndirectCountKHR;
    PFN_vkCmdDrawIndexedIndirectCountKHR      vkCmdDrawIndexedIndirectCountKHR;
    PFN_vkCmdDispatch                         vkCmdDispatch;
    PFN_vkCmdDispatchBase                     vkCmdDispatchBase;
    PFN_vkCmdDispatchIndirect                 vkCmdDispatchIndirect;
    PFN_vkCmdCopyBuffer                       vkCmdCopyBuffer;
    PFN_vkCmdCopyBuffer2KHR                   vkCmdCopyBuffer2KHR;
    PFN_vkCmdCopyImage                        vkCmdCopyImage;
    PFN_vkCmdCopyImage2KHR                    vkCmdCopyImage2KHR;
    PFN_vkCmdBlitImage                        vkCmdBlitImage;
    PFN_vkCmdBlitImage2KHR                    vkCmdBlitImage2KHR;
    PFN_vkCmdCopyBufferToImage                vkCmdCopyBufferToImage;
    PFN_vkCmdCopyBufferToImage2KHR            vkCmdCopyBufferToImage2KHR;
    PFN_vkCmdCopyImageToBuffer                vkCmdCopyImageToBuffer;
    PFN_vkCmdCopyImageToBuffer2KHR            vkCmdCopyImageToBuffer2KHR;
    PFN_vkCmdResolveImage                     vkCmdResolveImage;
    PFN_vkCmdResolveImage2KHR                 vkCmdResolveImage2KHR;
    PFN_vkCmdClearColorImage                  vkCmdClearColorImage;
    PFN_vkCmdClearDepthStencilImage           vkCmdClearDepthStencilImage;
    PFN_vkCmdClearAttachments                 vkCmdClearAttachments;
    PFN_vkCmdFillBuffer                       vkCmdFillBuffer;
    PFN_vkCmdUpdateBuffer                     vkCmdUpdateBuffer;
    PFN_vkCmdPipelineBarrier                  vkCmdPipelineBarrier;
    PFN_vkCmdPipelineBarrier2KHR              vkCmdPipelineBarrier2KHR;
    PFN_vkCmdSetEvent                         vkCmdSetEvent;
    PFN_vkCmdSetEvent2KHR                     vkCmdSetEvent2KHR;
    PFN_vkCmdResetEvent                       vkCmdResetEvent;
    PFN_vkCmdResetEvent2KHR                   vkCmdResetEvent2KHR;
    PFN_vkCmdWaitEvents                       vkCmdWaitEvents;
    PFN_vkCmdWaitEvents2KHR                   vkCmdWaitEvents2KHR;
    PFN_vkCmdBeginQuery                       vkCmdBeginQuery;
    PFN_vkCmdEndQuery                         vkCmdEndQuery;
    PFN_vkCmdResetQueryPool                   vkCmdResetQueryPool;
    PFN_vkCmdWriteTimestamp                   vkCmdWriteTimestamp;
    PFN_vkCmdWriteTimestamp2KHR               vkCmdWriteTimestamp2KHR;
    PFN_vkCmdCopyQueryPoolResults             vkCmdCopyQueryPoolResults;
    PFN_vkCmdExecuteCommands                  vkCmdExecuteCommands;
    PFN_vkCmdBindTransformFeedbackBuffersEXT  vkCmdBindTransformFeedbackBuffersEXT;
    PFN_vkCmdBeginTransformFeedbackEXT        vkCmdBeginTransformFeedbackEXT;
    PFN_vkCmdEndTransformFeedbackEXT          vkCmdEndTransformFeedbackEXT;
    PFN_vkCmdBeginQueryIndexedEXT             vkCmdBeginQueryIndexedEXT;
    PFN_vkCmdEndQueryIndexedEXT               vkCmdEndQueryIndexedEXT;
    PFN_vkCmdDrawIndirectByteCountEXT         vkCmdDrawIndirectByteCountEXT;
} HostDevFns;

typedef struct HostQueue {
    pthread_mutex_t queue_lock;
    VkQueue         queue;
    uint32_t        family;
} HostQueue;

#define HOST_BAR_DETAIL_CAP 16u

typedef struct HostBarrierDetail {
    uint8_t  version;   /* 1=CMD_PIPELINE_BARRIER, 2=CMD_PIPELINE_BARRIER2 */
    uint8_t  kind;      /* 0=mem, 1=buf, 2=img */
    uint16_t res_gen;
    uint32_t res_id;
    uint64_t src_stage;
    uint64_t dst_stage;
    uint64_t src_acc;
    uint64_t dst_acc;
    uint32_t old_lay;
    uint32_t new_lay;
} HostBarrierDetail;

typedef struct HostCmdDetail {
    uint32_t rp_att_count;
    uint32_t rp_fmt;
    uint32_t rp_load_op;
    uint32_t rp_store_op;
    uint32_t rp_init_lay;
    uint32_t rp_final_lay;
    uint32_t fb_width;
    uint32_t fb_height;
    uint8_t  rp_kind; /* 1=rp, 2=rp2, 3=dyn_rend */
    uint64_t rp_id;
    uint64_t fb_id;
    uint32_t fb_att_count;
    uint64_t att_img_id[4];
    uint32_t att_img_gen[4];
    uint32_t bar_src_stage;
    uint32_t bar_dst_stage;
    uint32_t bar_src_acc;
    uint32_t bar_dst_acc;
    uint32_t bar_old_lay;
    uint32_t bar_new_lay;
    uint32_t has_bar;
    uint32_t bar_detail_count;
    HostBarrierDetail bars[HOST_BAR_DETAIL_CAP];
    uint32_t desc_bind_count;
    uint32_t desc_push_count;
    uint32_t desc_last_ver;
    uint64_t desc_ver_hash;
    uint32_t draw_detail_count;
    uint32_t draws_skipped;
    uint32_t draw_cnt[16];
    uint32_t draw_inst[16];
    uint64_t draw_vs_hash[16];
    uint64_t draw_fs_hash[16];
    uint64_t draw_pipe_id[16];
    uint32_t draw_pipe_gen[16];
    uint32_t draw_desc_ver[16];
    uint32_t draw_indexed_mask;
    uint32_t draw_blend_mask;
    uint32_t draw_depth_mask;
    uint32_t draw_over_mask; /* static premultiplied source-over, RGBA */
    uint64_t draw_bind_hash[16];
    uint64_t draw_set_zero[16];
    uint32_t color_restarts;
} HostCmdDetail;

typedef struct HostCmdStats {
    uint64_t      cb_id;
    uint32_t      recording;
    uint32_t      stream_len;
    uint32_t      ops;
    uint32_t      draws;
    uint32_t      dispatches;
    uint32_t      copies;
    uint32_t      blits;
    uint32_t      clears;
    uint32_t      barriers;
    uint32_t      events;
    uint32_t      queries;
    uint32_t      rps;
    uint32_t      dyn_rend;
    uint32_t      push_desc;
    uint32_t      exec_sec;
    uint32_t      last_op;
    HostCmdDetail detail;
} HostCmdStats;

typedef struct HostRpMeta {
    uint64_t id;
    uint32_t att_count;
    uint32_t fmt0;
    uint32_t load_op0;
    uint32_t store_op0;
    uint32_t init_lay0;
    uint32_t final_lay0;
    uint32_t clear_override_mask;
    bool restartable;
} HostRpMeta;

typedef struct HostImgMeta {
    uint64_t id;
    uint32_t gen;
    uint32_t fmt;
    uint32_t width;
    uint32_t height;
    uint32_t usage;
    uint8_t  tiling;
    uint8_t  linear_override;
} HostImgMeta;

typedef struct HostLifeEvent {
    uint64_t id;
    uint32_t gen;
    uint32_t submit_seq;
    uint32_t a;
    uint32_t b;
    uint32_t c;
    uint32_t d;
    char     kind[12];
} HostLifeEvent;

typedef struct HostViewMeta {
    uint64_t id;
    uint64_t img_id;
    uint32_t img_gen;
    uint32_t fmt;
} HostViewMeta;

typedef struct HostFbMeta {
    uint64_t id;
    uint32_t gen;
    uint32_t width;
    uint32_t height;
    uint32_t layers;
    uint32_t att_count;
    uint64_t att_img_id[4];
    uint32_t att_img_gen[4];
} HostFbMeta;

typedef struct HostDescMeta {
    uint64_t id;
    uint32_t gen;
    uint32_t update_ver;
    uint64_t content_hash;
} HostDescMeta;

typedef struct HostShaderMeta {
    uint64_t id;
    uint32_t code_size;
    uint64_t fnv_hash;
} HostShaderMeta;

typedef struct HostPipeMeta {
    uint64_t id;
    uint32_t gen;
    uint64_t vs_hash;
    uint64_t fs_hash;
    uint8_t  blend_enable;
    uint8_t  depth_test;
    bool     source_over;
} HostPipeMeta;

#define HOST_META_RING      64u
#define HOST_LIFE_RING      64u
#define HOST_BATCH_TRACE_CAP 4u
#define HOST_SHADER_RING   128u
#define HOST_SPV_DUMP_MAX   64u
#define HOST_SPV_DUMP_MAX_BYTES (512u * 1024u)

typedef struct HostBatchTrace {
    uint32_t wc;
    uint32_t cc;
    uint32_t sc;
    uint64_t wsem_id;
    uint64_t wval;
    uint64_t ssem_id;
    uint64_t sval;
    uint64_t cb0;
    uint64_t cb1;
} HostBatchTrace;

typedef struct HostSubmitMeta {
    uint64_t queue_id;
    uint32_t batch_count;
    uint32_t wait_sem_count;
    uint32_t sig_sem_count;
    uint32_t valued_signals;
    uint64_t valued_sem_id;
    uint64_t wait_sem_id;
    uint64_t sig_sem_id;
    uint32_t submit_tid_sig;
    uint64_t cb_ids[4];
    uint32_t cb_recordings[4];
    uint32_t cb_id_count;
    uint32_t batch_trace_count;
    HostBatchTrace batches[HOST_BATCH_TRACE_CAP];
} HostSubmitMeta;

/* A WSI submit may signal the binary present semaphore alongside Zink's
 * timeline. Match the value to its own slot. Never guess between nonzero
 * signals, and keep the strict single-signal rule for wait attribution. */
static void trace_signal_slot(HostSubmitMeta *meta, uint64_t id, uint64_t value) {
    if (value) {
        ++meta->valued_signals;
        meta->valued_sem_id = id;
    }
}

typedef struct HostSubmitTrace {
    uint64_t       wait_value;
    uint64_t       signal_value;
    uint32_t       seq;
    uint32_t       cmds;
    uint8_t        kind; /* 1=legacy, 2=sync2 */
    VkResult       result;
    HostSubmitMeta meta;
    HostCmdStats   cmd_stats;
} HostSubmitTrace;

#define HOST_SUBMIT_HISTORY 32u
#define HOST_CB_STATS_CAP   64u
#define HOST_WAIT_STALL_LOG_NS 1000000000ull
#define HOST_WAIT_STALL_REPEAT_NS 5000000000ull
#define HOST_WAIT_STALL_MAX_LOGS 3u
#define HOST_DESTROY_TIMEOUT_DEFAULT_MS 2000u

typedef struct HostDevice {
    uint64_t                         id;
    uint32_t                         trace_generation;
    VkDevice                         dev;
    VkPhysicalDevice                 phys;
    VkPhysicalDeviceMemoryProperties mem_props;
    uint64_t                         non_coherent_atom_size;
    VkDeviceSize                     uniform_alignment;
    uint32_t                         max_uniform_range;
    uint32_t                         uniform_receipts;
    bool                             pack_fragment_split_inputs;
    bool                             norm_bitcast_zero;
    bool                             push_desc_disabled;
    bool                             composite_enabled;
    bool                             has_external_fence_fd;
    uint32_t                         depth_clip_extensions;
    bool                             depth_clip_control;
    bool                             trace_sync;
    bool                             diag_serialize_submit;
    bool                             diag_force_full_barrier;
    bool                             diag_force_linear_images;
    bool                             diag_force_load_clear;
    bool                             diag_split_submit_batches;
    bool                             diag_barrier2_to_barrier1;
    uint64_t                         diag_skip_fs_hash;
    char                             diag_dump_spv_dir[256];
    uint32_t                         spv_dump_count;
    uint32_t                         diag_max_draws;
    uint32_t                         spirv_rewrites;
    uint32_t                         spirv_bitcast_rewrites;
    pthread_mutex_t                  diag_lock;
    uint32_t                         res_gen_seq;
    uint32_t                         submit_seq;
    uint32_t                         last_ok_seq;
    uint64_t                         last_ok_sig;
    uint32_t                         last_ok_cmds;
    uint32_t                         first_fail_seq;
    uint32_t                         first_fail_detail;
    VkResult                         first_fail_vr;
    char                             first_fail_op[24];
    char                             first_fail_stage[24];
    HostSubmitTrace                  recent_submits[HOST_SUBMIT_HISTORY];
    HostCmdStats                     cb_stats[HOST_CB_STATS_CAP];
    uint32_t                         cb_stats_cursor;
    HostImgMeta                      img_meta[HOST_SHADER_RING];
    uint32_t                         img_meta_cursor;
    HostViewMeta                     view_meta[HOST_SHADER_RING];
    uint32_t                         view_meta_cursor;
    HostDescMeta                     desc_meta[HOST_SHADER_RING];
    uint32_t                         desc_meta_cursor;
    HostRpMeta                       rp_meta[HOST_META_RING];
    uint32_t                         rp_meta_cursor;
    HostFbMeta                       fb_meta[HOST_META_RING];
    uint32_t                         fb_meta_cursor;
    HostShaderMeta                   sm_meta[HOST_SHADER_RING];
    uint32_t                         sm_meta_cursor;
    HostPipeMeta                     pipe_meta[HOST_SHADER_RING];
    uint32_t                         pipe_meta_cursor;
    HostLifeEvent                    life_ring[HOST_LIFE_RING];
    uint32_t                         life_cursor;
    uint64_t                         wait_stall_sem_raw;
    uint64_t                         wait_stall_target;
    uint64_t                         wait_stall_start_ns;
    uint64_t                         wait_stall_last_log_ns;
    uint32_t                         wait_stall_reports;
    uint64_t                         fence_stall_start_ns;
    uint64_t                         fence_stall_last_log_ns;
    uint32_t                         fence_stall_reports;
    HostDevFns                       fn;
    uint32_t                         in_flight_ops;
    bool                             destroying;
    bool                             quarantined;
    uint32_t                         destroy_drain_timeout_ms;
    uint32_t                         destroy_wait_idle_timeout_ms;
    pthread_cond_t                   drain_cond;
    struct HostDevice               *next;
} HostDevice;

static uint64_t host_fnv1a64(const void *data, size_t len) {
    const uint8_t *p = (const uint8_t *)data;
    uint64_t h = ((uint64_t)0xcbf29ce4u << 32) | 0x84222325u;
    for (size_t i = 0u; i < len; ++i) {
        h ^= (uint64_t)p[i];
        h *= 1099511628211ull;
    }
    return h;
}

static uint64_t host_fnv1a64_mix_u64(uint64_t h, uint64_t v) {
    if (h == 0u) h = ((uint64_t)0xcbf29ce4u << 32) | 0x84222325u;
    for (uint32_t i = 0u; i < 8u; ++i) {
        h ^= (v >> (i * 8u)) & 0xFFu;
        h *= 1099511628211ull;
    }
    return h;
}

static uint32_t host_current_tid_sig(const void *salt_ptr) {
    struct {
        pthread_t self;
        uintptr_t salt;
    } data;
    memset(&data, 0, sizeof(data));
    data.self = pthread_self();
    data.salt = (uintptr_t)salt_ptr;
    uint64_t h = host_fnv1a64(&data, sizeof(data));
    return (uint32_t)(h ^ (h >> 32));
}

static bool host_diag_disable_push_desc(void) {
    const char *env = getenv("ORCHESTELLA_VK_DISABLE_PUSH_DESC");
    return env && strcmp(env, "1") == 0;
}

static bool host_diag_serialize_submit_env(void) {
    const char *env = getenv("ORCHESTELLA_VK_DIAG_SERIALIZE_SUBMIT");
    return env && strcmp(env, "1") == 0;
}

static bool host_diag_force_full_barrier_env(void) {
    const char *env = getenv("ORCHESTELLA_VK_DIAG_FORCE_FULL_BARRIER");
    return env && strcmp(env, "1") == 0;
}

/* Explicit CLI opt-in on a standalone loopback host, never inherited by an app host. */
static bool g_isolated_diagnostics;
/* Handles are connection-local. Preflight, the GLES probe and Niri can
 * each create the same handle and semaphore numbers in a single run. */
static atomic_uint g_trace_generation;
static const char *host_isolated_env(const char *name) {
    return g_isolated_diagnostics ? getenv(name) : NULL;
}

static bool host_diag_force_linear_images_env(void) {
    const char *env = host_isolated_env("ORCHESTELLA_VK_DIAG_FORCE_LINEAR_IMAGES");
    return env && strcmp(env, "1") == 0;
}

typedef enum { COLOR_KEEP, COLOR_BACKGROUND, COLOR_EACH_OVER } HostColorMode;

static HostColorMode host_color_mode(void) {
    const char *env = host_isolated_env("ORCHESTELLA_VK_DIAG_COLOR_BOUNDARY");
    if (env && strcmp(env, "1") == 0) return COLOR_BACKGROUND;
    if (env && strcmp(env, "each") == 0) return COLOR_EACH_OVER;
    return COLOR_KEEP;
}

static bool host_diag_force_load_clear_env(void) {
    const char *env = host_isolated_env("ORCHESTELLA_VK_DIAG_FORCE_LOAD_CLEAR");
    return env && strcmp(env, "1") == 0;
}

static bool host_diag_split_submit_batches_env(void) {
    const char *env = host_isolated_env("ORCHESTELLA_VK_DIAG_SPLIT_SUBMIT_BATCHES");
    return env && strcmp(env, "1") == 0;
}

static bool host_diag_barrier2_to_barrier1_env(void) {
    const char *env = host_isolated_env("ORCHESTELLA_VK_DIAG_BARRIER2_TO_BARRIER1");
    return env && strcmp(env, "1") == 0;
}

static bool host_diag_disable_ext_match(const char *csv, const char *name) {
    if (!csv || !name || name[0] == '\0') return false;
    size_t nlen = strlen(name);
    const char *p = csv;
    size_t seen = 0u;
    while (*p != '\0' && seen < 256u) {
        while (*p == ' ' || *p == '\t' || *p == ',') { ++p; ++seen; }
        if (*p == '\0' || seen >= 256u) break;
        const char *start = p;
        while (*p != '\0' && *p != ',' && seen < 256u) { ++p; ++seen; }
        const char *end = p;
        while (end > start && (end[-1] == ' ' || end[-1] == '\t')) --end;
        if ((size_t)(end - start) == nlen && memcmp(start, name, nlen) == 0) {
            return true;
        }
    }
    return false;
}

static bool host_fmt_is_depth_stencil(VkFormat fmt) {
    switch (fmt) {
    case VK_FORMAT_D16_UNORM:
    case VK_FORMAT_X8_D24_UNORM_PACK32:
    case VK_FORMAT_D32_SFLOAT:
    case VK_FORMAT_S8_UINT:
    case VK_FORMAT_D16_UNORM_S8_UINT:
    case VK_FORMAT_D24_UNORM_S8_UINT:
    case VK_FORMAT_D32_SFLOAT_S8_UINT:
        return true;
    default:
        return false;
    }
}

static uint64_t host_parse_shader_hash(const char *env) {
    if (!env || strlen(env) != 16u) return 0u;
    uint64_t val = 0u;
    for (size_t i = 0u; i < 16u; ++i) {
        char c = env[i];
        uint64_t nib = 0u;
        if (c >= '0' && c <= '9') nib = (uint64_t)(c - '0');
        else if (c >= 'a' && c <= 'f') nib = (uint64_t)(10 + (c - 'a'));
        else if (c >= 'A' && c <= 'F') nib = (uint64_t)(10 + (c - 'A'));
        else return 0u;
        val = (val << 4) | nib;
    }
    return val;
}

static uint64_t host_diag_skip_fs_hash_env(void) {
    return host_parse_shader_hash(getenv("ORCHESTELLA_VK_DIAG_SKIP_FS"));
}

/* Zink can create either optimized or fast-compile pipelines. Compare
 * the opposite setting on one measured source-over shader, without
 * changing its SPIR-V, descriptor state, draw count or blend equation. */
static bool host_toggle_optimization(uint64_t fs, bool over, VkPipelineCreateFlags *flags) {
    if (!fs || !over || fs != host_parse_shader_hash(host_isolated_env("ORCHESTELLA_VK_DIAG_TOGGLE_OPT_FS")))
        return false;
    *flags ^= VK_PIPELINE_CREATE_DISABLE_OPTIMIZATION_BIT;
    return true;
}

static bool host_diag_dump_spv_dir_env(char out_dir[256]) {
    out_dir[0] = '\0';
    const char *env = getenv("ORCHESTELLA_VK_DIAG_DUMP_SPV_DIR");
    if (!env || env[0] != '/') return false;
    size_t len = strlen(env);
    if (len == 0u || len >= 220u) return false;
    if (strstr(env, "..") != NULL) return false;
    struct stat st;
    if (lstat(env, &st) != 0) return false;
    if (!S_ISDIR(st.st_mode) || st.st_uid != geteuid()) return false;
    memcpy(out_dir, env, len + 1u);
    return true;
}

static uint32_t host_destroy_timeout_ms_env(void) {
    const char *env = getenv("ORCHESTELLA_VK_DESTROY_TIMEOUT_MS");
    if (!env || env[0] == '\0') return HOST_DESTROY_TIMEOUT_DEFAULT_MS;
    unsigned long v = strtoul(env, NULL, 10);
    if (v < 50ul) v = 50ul;
    if (v > 15000ul) v = 15000ul;
    return (uint32_t)v;
}

static void host_init_monotonic_cond(pthread_cond_t *cond) {
    pthread_condattr_t attr;
    if (pthread_condattr_init(&attr) == 0) {
        (void)pthread_condattr_setclock(&attr, CLOCK_MONOTONIC);
        (void)pthread_cond_init(cond, &attr);
        pthread_condattr_destroy(&attr);
    } else {
        pthread_cond_init(cond, NULL);
    }
}

static struct timespec host_monotonic_deadline_ms(uint32_t delta_ms) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    ts.tv_sec += (time_t)(delta_ms / 1000u);
    ts.tv_nsec += (long)(delta_ms % 1000u) * 1000000L;
    if (ts.tv_nsec >= 1000000000L) {
        ts.tv_sec += 1;
        ts.tv_nsec -= 1000000000L;
    }
    return ts;
}

static uint32_t host_diag_max_draws_env(void) {
    const char *env = getenv("ORCHESTELLA_VK_DIAG_MAX_DRAWS");
    if (!env || env[0] == '\0') return 0u;
    unsigned long v = strtoul(env, NULL, 10);
    if (v == 0ul) return 0u;
    if (v > 64ul) v = 64ul;
    return (uint32_t)v;
}

static void host_dump_spv_module(HostDevice *hd, const uint32_t *code, size_t code_bytes,
                                 uint64_t fnv_hash, bool packed) {
    if (!hd || hd->diag_dump_spv_dir[0] == '\0' || !code ||
        code_bytes < 20u || code_bytes > HOST_SPV_DUMP_MAX_BYTES) {
        return;
    }
    struct stat st;
    if (lstat(hd->diag_dump_spv_dir, &st) != 0 || !S_ISDIR(st.st_mode) || st.st_uid != geteuid()) {
        return;
    }
    pthread_mutex_lock(&hd->diag_lock);
    bool under_cap = (hd->spv_dump_count < HOST_SPV_DUMP_MAX);
    pthread_mutex_unlock(&hd->diag_lock);
    if (!under_cap) return;

    char path[320];
    int n = snprintf(path, sizeof(path), "%s/spv_%016llx_%s.spv",
                     hd->diag_dump_spv_dir, (unsigned long long)fnv_hash,
                     packed ? "pack" : "orig");
    if (n <= 0 || (size_t)n >= sizeof(path)) return;
    int fd = open(path, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW, 0600);
    if (fd < 0) return; /* EEXIST or error: fail closed without overwriting */
    const uint8_t *p = (const uint8_t *)code;
    size_t rem = code_bytes;
    bool ok = true;
    while (rem > 0u) {
        ssize_t w = write(fd, p, rem);
        if (w < 0) {
            if (errno == EINTR) continue;
            ok = false;
            break;
        }
        p += (size_t)w;
        rem -= (size_t)w;
    }
    close(fd);
    if (!ok) {
        unlink(path);
        return;
    }
    pthread_mutex_lock(&hd->diag_lock);
    hd->spv_dump_count++;
    pthread_mutex_unlock(&hd->diag_lock);
    /* Log only anonymous shader hash and size; never log filesystem paths. */
    fprintf(stderr, "[uml-vk-host] spv_dump hash=%016llx bytes=%zu packed=%u\n",
            (unsigned long long)fnv_hash, code_bytes, packed ? 1u : 0u);
}

static void host_life_record(HostDevice *hd, const char *kind, uint64_t id, uint32_t gen,
                             uint32_t a, uint32_t b, uint32_t c, uint32_t d) {
    if (!hd || !hd->trace_sync || !kind) return;
    pthread_mutex_lock(&hd->diag_lock);
    HostLifeEvent *ev = &hd->life_ring[hd->life_cursor++ % HOST_LIFE_RING];
    ev->id = id;
    ev->gen = gen;
    ev->submit_seq = hd->submit_seq;
    ev->a = a; ev->b = b; ev->c = c; ev->d = d;
    snprintf(ev->kind, sizeof(ev->kind), "%s", kind);
    pthread_mutex_unlock(&hd->diag_lock);
}

static void host_meta_record_img_ex(HostDevice *hd, uint64_t id, uint32_t fmt,
                                    uint32_t w, uint32_t h, uint32_t usage,
                                    uint32_t tiling, bool linear_override) {
    if (!hd || !hd->trace_sync || id == 0u) return;
    pthread_mutex_lock(&hd->diag_lock);
    uint32_t gen = ++hd->res_gen_seq;
    HostImgMeta *m = &hd->img_meta[hd->img_meta_cursor++ % HOST_SHADER_RING];
    m->id = id; m->gen = gen; m->fmt = fmt; m->width = w; m->height = h; m->usage = usage;
    m->tiling = (uint8_t)tiling;
    m->linear_override = linear_override ? 1u : 0u;
    HostLifeEvent *ev = &hd->life_ring[hd->life_cursor++ % HOST_LIFE_RING];
    ev->id = id; ev->gen = gen; ev->submit_seq = hd->submit_seq;
    ev->a = fmt; ev->b = w; ev->c = h; ev->d = (tiling << 1) | (linear_override ? 1u : 0u);
    snprintf(ev->kind, sizeof(ev->kind), "img_create");
    pthread_mutex_unlock(&hd->diag_lock);
}

#ifdef UML_VK_HOST_TEST
static void host_meta_record_img(HostDevice *hd, uint64_t id, uint32_t fmt,
                                 uint32_t w, uint32_t h, uint32_t usage) {
    host_meta_record_img_ex(hd, id, fmt, w, h, usage, 0u, false);
}
#endif

static bool host_meta_lookup_img(HostDevice *hd, uint64_t id, HostImgMeta *out) {
    if (!hd || id == 0u) return false;
    bool found = false;
    pthread_mutex_lock(&hd->diag_lock);
    for (uint32_t i = 0u; i < HOST_SHADER_RING; ++i) {
        if (hd->img_meta[i].id == id) { *out = hd->img_meta[i]; found = true; break; }
    }
    pthread_mutex_unlock(&hd->diag_lock);
    return found;
}

static void host_meta_record_view(HostDevice *hd, uint64_t id, uint64_t img_id, uint32_t fmt) {
    if (!hd || !hd->trace_sync || id == 0u) return;
    HostImgMeta im;
    uint32_t img_gen = host_meta_lookup_img(hd, img_id, &im) ? im.gen : 0u;
    pthread_mutex_lock(&hd->diag_lock);
    HostViewMeta *m = &hd->view_meta[hd->view_meta_cursor++ % HOST_SHADER_RING];
    m->id = id; m->img_id = img_id; m->img_gen = img_gen; m->fmt = fmt;
    pthread_mutex_unlock(&hd->diag_lock);
    host_life_record(hd, "view_create", id, (uint32_t)(id >> 32), (uint32_t)img_id,
                     img_gen, fmt, (uint32_t)(img_id >> 32));
}

static bool host_meta_lookup_view(HostDevice *hd, uint64_t id, HostViewMeta *out) {
    if (!hd || id == 0u) return false;
    bool found = false;
    pthread_mutex_lock(&hd->diag_lock);
    for (uint32_t i = 0u; i < HOST_SHADER_RING; ++i) {
        if (hd->view_meta[i].id == id) { *out = hd->view_meta[i]; found = true; break; }
    }
    pthread_mutex_unlock(&hd->diag_lock);
    return found;
}

static void host_meta_record_desc_alloc(HostDevice *hd, uint64_t id) {
    if (!hd || !hd->trace_sync || id == 0u) return;
    pthread_mutex_lock(&hd->diag_lock);
    uint32_t gen = ++hd->res_gen_seq;
    HostDescMeta *m = &hd->desc_meta[hd->desc_meta_cursor++ % HOST_SHADER_RING];
    m->id = id; m->gen = gen; m->update_ver = 0u; m->content_hash = 0u;
    pthread_mutex_unlock(&hd->diag_lock);
    host_life_record(hd, "ds_alloc", id, gen, 0u, 0u, 0u, 0u);
}

static void host_meta_record_desc_update(HostDevice *hd, uint64_t id, uint64_t content_hash) {
    if (!hd || !hd->trace_sync || id == 0u) return;
    pthread_mutex_lock(&hd->diag_lock);
    for (uint32_t i = 0u; i < HOST_SHADER_RING; ++i) {
        if (hd->desc_meta[i].id == id) {
            hd->desc_meta[i].update_ver++;
            hd->desc_meta[i].content_hash = host_fnv1a64_mix_u64(hd->desc_meta[i].content_hash, content_hash);
            uint32_t gen = hd->desc_meta[i].gen, version = hd->desc_meta[i].update_ver;
            pthread_mutex_unlock(&hd->diag_lock);
            host_life_record(hd, "ds_update", id, gen, version, 0u, 0u, 0u);
            return;
        }
    }
    uint32_t gen = ++hd->res_gen_seq;
    HostDescMeta *m = &hd->desc_meta[hd->desc_meta_cursor++ % HOST_SHADER_RING];
    m->id = id; m->gen = gen; m->update_ver = 1u; m->content_hash = content_hash;
    pthread_mutex_unlock(&hd->diag_lock);
}

static bool host_meta_lookup_desc(HostDevice *hd, uint64_t id, HostDescMeta *out) {
    if (!hd || id == 0u) return false;
    bool found = false;
    pthread_mutex_lock(&hd->diag_lock);
    for (uint32_t i = 0u; i < HOST_SHADER_RING; ++i) {
        if (hd->desc_meta[i].id == id) { *out = hd->desc_meta[i]; found = true; break; }
    }
    pthread_mutex_unlock(&hd->diag_lock);
    return found;
}

static void host_meta_record_rp_ex(HostDevice *hd, uint64_t id, uint32_t att_count,
                                   uint32_t fmt0, uint32_t load0, uint32_t store0,
                                   uint32_t init0, uint32_t final0, uint32_t clear_override_mask,
                                   bool simple_color) {
    if (!hd || (!hd->trace_sync && clear_override_mask == 0u) || id == 0u) return;
    pthread_mutex_lock(&hd->diag_lock);
    HostRpMeta *m = &hd->rp_meta[hd->rp_meta_cursor++ % HOST_META_RING];
    m->id = id; m->att_count = att_count; m->fmt0 = fmt0;
    m->load_op0 = load0; m->store_op0 = store0;
    m->init_lay0 = init0; m->final_lay0 = final0;
    m->clear_override_mask = clear_override_mask;
    m->restartable = simple_color && att_count == 1u && !clear_override_mask &&
        load0 == VK_ATTACHMENT_LOAD_OP_LOAD && store0 == VK_ATTACHMENT_STORE_OP_STORE &&
        init0 == final0 && init0 == VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
    if (hd->trace_sync) {
        HostLifeEvent *ev = &hd->life_ring[hd->life_cursor++ % HOST_LIFE_RING];
        ev->id = id; ev->gen = 0u; ev->submit_seq = hd->submit_seq;
        ev->a = att_count; ev->b = fmt0; ev->c = load0; ev->d = clear_override_mask;
        snprintf(ev->kind, sizeof(ev->kind), "rp_create");
    }
    pthread_mutex_unlock(&hd->diag_lock);
}

#ifdef UML_VK_HOST_TEST
static void host_meta_record_rp(HostDevice *hd, uint64_t id, uint32_t att_count,
                                uint32_t fmt0, uint32_t load0, uint32_t store0,
                                uint32_t init0, uint32_t final0) {
    host_meta_record_rp_ex(hd, id, att_count, fmt0, load0, store0, init0, final0, 0u, true);
}
#endif

static void host_meta_record_fb(HostDevice *hd, uint64_t id, uint32_t w, uint32_t h, uint32_t layers,
                                uint32_t att_count, const uint64_t *att_view_ids) {
    if (!hd || !hd->trace_sync || id == 0u) return;
    uint64_t img_ids[4] = {0u, 0u, 0u, 0u};
    uint32_t img_gens[4] = {0u, 0u, 0u, 0u};
    uint32_t cap = att_count > 4u ? 4u : att_count;
    for (uint32_t i = 0u; i < cap && att_view_ids; ++i) {
        HostViewMeta vm;
        if (host_meta_lookup_view(hd, att_view_ids[i], &vm)) {
            img_ids[i] = vm.img_id;
            img_gens[i] = vm.img_gen;
        }
    }
    pthread_mutex_lock(&hd->diag_lock);
    uint32_t gen = ++hd->res_gen_seq;
    HostFbMeta *m = &hd->fb_meta[hd->fb_meta_cursor++ % HOST_META_RING];
    m->id = id; m->gen = gen; m->width = w; m->height = h; m->layers = layers;
    m->att_count = cap;
    for (uint32_t i = 0u; i < 4u; ++i) {
        m->att_img_id[i] = img_ids[i];
        m->att_img_gen[i] = img_gens[i];
    }
    HostLifeEvent *ev = &hd->life_ring[hd->life_cursor++ % HOST_LIFE_RING];
    ev->id = id; ev->gen = gen; ev->submit_seq = hd->submit_seq;
    ev->a = w; ev->b = h; ev->c = layers; ev->d = att_count;
    snprintf(ev->kind, sizeof(ev->kind), "fb_create");
    pthread_mutex_unlock(&hd->diag_lock);
}

static void host_meta_record_sm(HostDevice *hd, uint64_t id, uint32_t code_size, uint64_t fnv_hash) {
    if (!hd || (!hd->trace_sync && hd->diag_skip_fs_hash == 0u) || id == 0u) return;
    pthread_mutex_lock(&hd->diag_lock);
    HostShaderMeta *m = &hd->sm_meta[hd->sm_meta_cursor++ % HOST_SHADER_RING];
    m->id = id; m->code_size = code_size; m->fnv_hash = fnv_hash;
    pthread_mutex_unlock(&hd->diag_lock);
}

static uint64_t host_meta_lookup_sm_hash(HostDevice *hd, uint64_t id) {
    if (!hd || id == 0u) return 0u;
    uint64_t h = 0u;
    pthread_mutex_lock(&hd->diag_lock);
    for (uint32_t i = 0u; i < HOST_SHADER_RING; ++i) {
        if (hd->sm_meta[i].id == id) { h = hd->sm_meta[i].fnv_hash; break; }
    }
    pthread_mutex_unlock(&hd->diag_lock);
    return h;
}

static bool host_source_over(const VkPipelineColorBlendStateCreateInfo *state) {
    if (!state || state->logicOpEnable || state->attachmentCount != 1u || !state->pAttachments)
        return false;
    const VkPipelineColorBlendAttachmentState *a = state->pAttachments;
    return a->blendEnable && a->colorWriteMask == (VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT |
            VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT) &&
        a->colorBlendOp == VK_BLEND_OP_ADD && a->alphaBlendOp == VK_BLEND_OP_ADD &&
        a->srcColorBlendFactor == VK_BLEND_FACTOR_ONE && a->srcAlphaBlendFactor == VK_BLEND_FACTOR_ONE &&
        a->dstColorBlendFactor == VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA &&
        a->dstAlphaBlendFactor == VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
}

static void host_meta_record_pipe(HostDevice *hd, uint64_t id, uint64_t vs_hash, uint64_t fs_hash,
                                  bool blend_enable, bool depth_test, bool source_over) {
    if (!hd || (!hd->trace_sync && hd->diag_skip_fs_hash == 0u) || id == 0u) return;
    pthread_mutex_lock(&hd->diag_lock);
    uint32_t gen = ++hd->res_gen_seq;
    HostPipeMeta *m = &hd->pipe_meta[hd->pipe_meta_cursor++ % HOST_SHADER_RING];
    m->id = id; m->gen = gen; m->vs_hash = vs_hash; m->fs_hash = fs_hash;
    m->blend_enable = blend_enable ? 1u : 0u;
    m->depth_test = depth_test ? 1u : 0u;
    m->source_over = source_over;
    pthread_mutex_unlock(&hd->diag_lock);
}

static bool host_meta_lookup_rp(HostDevice *hd, uint64_t id, HostRpMeta *out) {
    if (!hd || id == 0u) return false;
    bool found = false;
    pthread_mutex_lock(&hd->diag_lock);
    for (uint32_t i = 0u; i < HOST_META_RING; ++i) {
        if (hd->rp_meta[i].id == id) { *out = hd->rp_meta[i]; found = true; break; }
    }
    pthread_mutex_unlock(&hd->diag_lock);
    return found;
}

static bool host_meta_lookup_fb(HostDevice *hd, uint64_t id, HostFbMeta *out) {
    if (!hd || id == 0u) return false;
    bool found = false;
    pthread_mutex_lock(&hd->diag_lock);
    for (uint32_t i = 0u; i < HOST_META_RING; ++i) {
        if (hd->fb_meta[i].id == id) { *out = hd->fb_meta[i]; found = true; break; }
    }
    pthread_mutex_unlock(&hd->diag_lock);
    return found;
}

static bool host_meta_lookup_pipe(HostDevice *hd, uint64_t id, HostPipeMeta *out) {
    if (!hd || id == 0u) return false;
    bool found = false;
    pthread_mutex_lock(&hd->diag_lock);
    for (uint32_t i = 0u; i < HOST_SHADER_RING; ++i) {
        if (hd->pipe_meta[i].id == id) { *out = hd->pipe_meta[i]; found = true; break; }
    }
    pthread_mutex_unlock(&hd->diag_lock);
    return found;
}

/* Compact FIPS 180-4 SHA-256 of /proc/self/exe (bytes only; path is never logged). */
static inline uint32_t sha256_rotr(uint32_t x, uint32_t n) {
    return (x >> n) | (x << (32u - n));
}

static void sha256_compress(uint32_t s[8], const uint8_t block[64]) {
    static const uint32_t k[64] = {
        0x428a2f98u,0x71374491u,0xb5c0fbcfu,0xe9b5dba5u,0x3956c25bu,0x59f111f1u,0x923f82a4u,0xab1c5ed5u,
        0xd807aa98u,0x12835b01u,0x243185beu,0x550c7dc3u,0x72be5d74u,0x80deb1feu,0x9bdc06a7u,0xc19bf174u,
        0xe49b69c1u,0xefbe4786u,0x0fc19dc6u,0x240ca1ccu,0x2de92c6fu,0x4a7484aau,0x5cb0a9dcu,0x76f988dau,
        0x983e5152u,0xa831c66du,0xb00327c8u,0xbf597fc7u,0xc6e00bf3u,0xd5a79147u,0x06ca6351u,0x14292967u,
        0x27b70a85u,0x2e1b2138u,0x4d2c6dfcu,0x53380d13u,0x650a7354u,0x766a0abbu,0x81c2c92eu,0x92722c85u,
        0xa2bfe8a1u,0xa81a664bu,0xc24b8b70u,0xc76c51a3u,0xd192e819u,0xd6990624u,0xf40e3585u,0x106aa070u,
        0x19a4c116u,0x1e376c08u,0x2748774cu,0x34b0bcb5u,0x391c0cb3u,0x4ed8aa4au,0x5b9cca4fu,0x682e6ff3u,
        0x748f82eeu,0x78a5636fu,0x84c87814u,0x8cc70208u,0x90befffau,0xa4506cebu,0xbef9a3f7u,0xc67178f2u
    };
    uint32_t w[64];
    for (uint32_t i = 0u; i < 16u; ++i) {
        w[i] = ((uint32_t)block[i * 4u] << 24) | ((uint32_t)block[i * 4u + 1u] << 16) |
               ((uint32_t)block[i * 4u + 2u] << 8) | (uint32_t)block[i * 4u + 3u];
    }
    for (uint32_t i = 16u; i < 64u; ++i) {
        uint32_t s0 = sha256_rotr(w[i - 15u], 7u) ^ sha256_rotr(w[i - 15u], 18u) ^ (w[i - 15u] >> 3);
        uint32_t s1 = sha256_rotr(w[i - 2u], 17u) ^ sha256_rotr(w[i - 2u], 19u) ^ (w[i - 2u] >> 10);
        w[i] = w[i - 16u] + s0 + w[i - 7u] + s1;
    }
    uint32_t a = s[0], b = s[1], c = s[2], d = s[3], e = s[4], f = s[5], g = s[6], h = s[7];
    for (uint32_t i = 0u; i < 64u; ++i) {
        uint32_t S1 = sha256_rotr(e, 6u) ^ sha256_rotr(e, 11u) ^ sha256_rotr(e, 25u);
        uint32_t ch = (e & f) ^ ((~e) & g);
        uint32_t t1 = h + S1 + ch + k[i] + w[i];
        uint32_t S0 = sha256_rotr(a, 2u) ^ sha256_rotr(a, 13u) ^ sha256_rotr(a, 22u);
        uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
        uint32_t t2 = S0 + maj;
        h = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2;
    }
    s[0] += a; s[1] += b; s[2] += c; s[3] += d;
    s[4] += e; s[5] += f; s[6] += g; s[7] += h;
}

typedef struct Sha256Ctx {
    uint32_t st[8];
    uint8_t  block[64];
    size_t   bpos;
    uint64_t total;
} Sha256Ctx;

static void sha256_init(Sha256Ctx *ctx) {
    static const uint32_t init[8] = {
        0x6a09e667u,0xbb67ae85u,0x3c6ef372u,0xa54ff53au,
        0x510e527fu,0x9b05688cu,0x1f83d9abu,0x5be0cd19u
    };
    memcpy(ctx->st, init, sizeof(init));
    ctx->bpos = 0u;
    ctx->total = 0u;
}

static void sha256_update(Sha256Ctx *ctx, const uint8_t *data, size_t len) {
    ctx->total += (uint64_t)len;
    size_t off = 0u;
    while (off < len) {
        size_t take = 64u - ctx->bpos;
        if (take > len - off) take = len - off;
        memcpy(ctx->block + ctx->bpos, data + off, take);
        ctx->bpos += take;
        off += take;
        if (ctx->bpos == 64u) {
            sha256_compress(ctx->st, ctx->block);
            ctx->bpos = 0u;
        }
    }
}

static void sha256_final_hex(Sha256Ctx *ctx, char out_hex[65]) {
    ctx->block[ctx->bpos++] = 0x80u;
    if (ctx->bpos > 56u) {
        memset(ctx->block + ctx->bpos, 0, 64u - ctx->bpos);
        sha256_compress(ctx->st, ctx->block);
        ctx->bpos = 0u;
    }
    memset(ctx->block + ctx->bpos, 0, 56u - ctx->bpos);
    uint64_t bits = ctx->total * 8ull;
    for (uint32_t i = 0u; i < 8u; ++i) {
        ctx->block[56u + i] = (uint8_t)((bits >> (56u - i * 8u)) & 0xFFu);
    }
    sha256_compress(ctx->st, ctx->block);
    static const char hex[] = "0123456789" "abcdef";
    for (uint32_t i = 0u; i < 8u; ++i) {
        out_hex[i * 8u + 0u] = hex[(ctx->st[i] >> 28) & 0xFu];
        out_hex[i * 8u + 1u] = hex[(ctx->st[i] >> 24) & 0xFu];
        out_hex[i * 8u + 2u] = hex[(ctx->st[i] >> 20) & 0xFu];
        out_hex[i * 8u + 3u] = hex[(ctx->st[i] >> 16) & 0xFu];
        out_hex[i * 8u + 4u] = hex[(ctx->st[i] >> 12) & 0xFu];
        out_hex[i * 8u + 5u] = hex[(ctx->st[i] >> 8) & 0xFu];
        out_hex[i * 8u + 6u] = hex[(ctx->st[i] >> 4) & 0xFu];
        out_hex[i * 8u + 7u] = hex[ctx->st[i] & 0xFu];
    }
    out_hex[64] = '\0';
}

#ifdef UML_VK_HOST_TEST
static void host_sha256_bytes_hex(const uint8_t *data, size_t len, char out_hex[65]) {
    Sha256Ctx ctx;
    sha256_init(&ctx);
    if (len > 0u && data) sha256_update(&ctx, data, len);
    sha256_final_hex(&ctx, out_hex);
}
#endif

static bool host_sha256_file_hex(const char *path, char out_hex[65], uint64_t *out_size) {
    memcpy(out_hex, "unknown", 8u);
    if (out_size) *out_size = 0u;
    int fd = open(path, O_RDONLY);
    if (fd < 0) return false;
    Sha256Ctx ctx;
    sha256_init(&ctx);
    uint8_t buf[4096];
    for (;;) {
        ssize_t n = read(fd, buf, sizeof(buf));
        if (n < 0) {
            if (errno == EINTR) continue;
            close(fd);
            return false;
        }
        if (n == 0) break;
        sha256_update(&ctx, buf, (size_t)n);
    }
    close(fd);
    sha256_final_hex(&ctx, out_hex);
    if (out_size) *out_size = ctx.total;
    return true;
}

static bool host_sha256_self_exe(char out_hex[65], uint64_t *out_size) {
    return host_sha256_file_hex("/proc/self/exe", out_hex, out_size);
}

static uint64_t host_monotonic_ns(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0u;
    return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

static void host_cmd_stats_store(HostDevice *hd, const HostCmdStats *st) {
    if (!hd || !st || st->cb_id == 0u) return;
    pthread_mutex_lock(&hd->diag_lock);
    HostCmdStats *slot = NULL;
    for (uint32_t i = 0u; i < HOST_CB_STATS_CAP; ++i) {
        if (hd->cb_stats[i].cb_id == st->cb_id) {
            slot = &hd->cb_stats[i];
            break;
        }
    }
    if (!slot) slot = &hd->cb_stats[hd->cb_stats_cursor++ % HOST_CB_STATS_CAP];
    *slot = *st;
    slot->recording = ++hd->res_gen_seq;
    pthread_mutex_unlock(&hd->diag_lock);
}

/* Snapshot before dropping the session lock. The same handle may be re-recorded
 * immediately after completion, before a later timeline timeout dumps the ring. */
static void host_capture_recordings(HostDevice *hd, HostSubmitMeta *meta,
                                    const uint64_t *ids, uint32_t count) {
    meta->cb_id_count = count < 4u ? count : 4u;
    pthread_mutex_lock(&hd->diag_lock);
    for (uint32_t k = 0; k < meta->cb_id_count; k++) {
        meta->cb_ids[k] = ids[k];
        meta->cb_recordings[k] = 0u;
        if (!hd->trace_sync) continue;
        for (uint32_t i = 0; i < HOST_CB_STATS_CAP; i++) {
            if (hd->cb_stats[i].cb_id != ids[k]) continue;
            meta->cb_recordings[k] = hd->cb_stats[i].recording;
            break;
        }
    }
    pthread_mutex_unlock(&hd->diag_lock);
}

static void host_cmd_stats_reset(HostDevice *hd, uint64_t cb_id) {
    if (!hd || cb_id == 0u) return;
    pthread_mutex_lock(&hd->diag_lock);
    for (uint32_t i = 0u; i < HOST_CB_STATS_CAP; ++i) {
        if (hd->cb_stats[i].cb_id == cb_id) {
            memset(&hd->cb_stats[i], 0, sizeof(hd->cb_stats[i]));
            break;
        }
    }
    pthread_mutex_unlock(&hd->diag_lock);
}

static void host_cmd_detail_append_bar(HostCmdDetail *dt, const HostBarrierDetail *bd) {
    if (!dt || !bd) return;
    if (dt->bar_detail_count < HOST_BAR_DETAIL_CAP) {
        dt->bars[dt->bar_detail_count++] = *bd;
    }
    if (!dt->has_bar) {
        dt->has_bar = 1u;
        dt->bar_src_stage = (uint32_t)bd->src_stage;
        dt->bar_dst_stage = (uint32_t)bd->dst_stage;
        dt->bar_src_acc = (uint32_t)bd->src_acc;
        dt->bar_dst_acc = (uint32_t)bd->dst_acc;
        dt->bar_old_lay = bd->old_lay;
        dt->bar_new_lay = bd->new_lay;
    }
}

static void host_cmd_stats_aggregate(HostDevice *hd, const uint64_t *cb_ids,
                                     uint32_t count, HostCmdStats *out) {
    memset(out, 0, sizeof(*out));
    if (!hd || !cb_ids || count == 0u) return;
    pthread_mutex_lock(&hd->diag_lock);
    for (uint32_t k = 0u; k < count; ++k) {
        uint64_t id = cb_ids[k];
        if (id == 0u) continue;
        for (uint32_t i = 0u; i < HOST_CB_STATS_CAP; ++i) {
            const HostCmdStats *src = &hd->cb_stats[i];
            if (src->cb_id != id) continue;
            if (out->cb_id == 0u) out->cb_id = id;
            out->stream_len += src->stream_len;
            out->ops += src->ops;
            out->draws += src->draws;
            out->dispatches += src->dispatches;
            out->copies += src->copies;
            out->blits += src->blits;
            out->clears += src->clears;
            out->barriers += src->barriers;
            out->events += src->events;
            out->queries += src->queries;
            out->rps += src->rps;
            out->dyn_rend += src->dyn_rend;
            out->push_desc += src->push_desc;
            out->exec_sec += src->exec_sec;
            out->last_op = src->last_op;
            /* Merge HostCmdDetail field-by-field so later CBs with a render pass
             * NEVER overwrite barriers or draws recorded in earlier CBs. */
            const HostCmdDetail *sd = &src->detail;
            HostCmdDetail *od = &out->detail;
            if (od->rp_att_count == 0u && sd->rp_att_count > 0u) {
                od->rp_att_count = sd->rp_att_count;
                od->rp_fmt = sd->rp_fmt;
                od->rp_load_op = sd->rp_load_op;
                od->rp_store_op = sd->rp_store_op;
                od->rp_init_lay = sd->rp_init_lay;
                od->rp_final_lay = sd->rp_final_lay;
                od->fb_width = sd->fb_width;
                od->fb_height = sd->fb_height;
                od->rp_kind = sd->rp_kind;
                od->rp_id = sd->rp_id;
                od->fb_id = sd->fb_id;
                od->fb_att_count = sd->fb_att_count;
                memcpy(od->att_img_id, sd->att_img_id, sizeof(od->att_img_id));
                memcpy(od->att_img_gen, sd->att_img_gen, sizeof(od->att_img_gen));
            }
            for (uint32_t b = 0u; b < sd->bar_detail_count && b < HOST_BAR_DETAIL_CAP; ++b) {
                host_cmd_detail_append_bar(od, &sd->bars[b]);
            }
            if (sd->bar_detail_count == 0u && sd->has_bar && !od->has_bar) {
                HostBarrierDetail legacy_bar = {
                    .version = 1u, .kind = 0u,
                    .src_stage = sd->bar_src_stage, .dst_stage = sd->bar_dst_stage,
                    .src_acc = sd->bar_src_acc, .dst_acc = sd->bar_dst_acc,
                    .old_lay = sd->bar_old_lay, .new_lay = sd->bar_new_lay,
                };
                host_cmd_detail_append_bar(od, &legacy_bar);
            }
            od->desc_bind_count += sd->desc_bind_count;
            od->desc_push_count += sd->desc_push_count;
            if (sd->desc_last_ver != 0u) od->desc_last_ver = sd->desc_last_ver;
            if (sd->desc_ver_hash != 0u) {
                od->desc_ver_hash = host_fnv1a64_mix_u64(od->desc_ver_hash, sd->desc_ver_hash);
            }
            od->draws_skipped += sd->draws_skipped;
            od->color_restarts += sd->color_restarts;
            for (uint32_t d = 0u; d < sd->draw_detail_count && d < 16u && od->draw_detail_count < 16u; ++d) {
                uint32_t dst_i = od->draw_detail_count++;
                od->draw_cnt[dst_i] = sd->draw_cnt[d];
                od->draw_inst[dst_i] = sd->draw_inst[d];
                od->draw_vs_hash[dst_i] = sd->draw_vs_hash[d];
                od->draw_fs_hash[dst_i] = sd->draw_fs_hash[d];
                od->draw_pipe_id[dst_i] = sd->draw_pipe_id[d];
                od->draw_pipe_gen[dst_i] = sd->draw_pipe_gen[d];
                od->draw_desc_ver[dst_i] = sd->draw_desc_ver[d];
                od->draw_bind_hash[dst_i] = sd->draw_bind_hash[d];
                od->draw_set_zero[dst_i] = sd->draw_set_zero[d];
                if (sd->draw_indexed_mask & (1u << d)) od->draw_indexed_mask |= (1u << dst_i);
                if (sd->draw_blend_mask & (1u << d)) od->draw_blend_mask |= (1u << dst_i);
                if (sd->draw_over_mask & (1u << d)) od->draw_over_mask |= (1u << dst_i);
                if (sd->draw_depth_mask & (1u << d)) od->draw_depth_mask |= (1u << dst_i);
            }
            break;
        }
    }
    pthread_mutex_unlock(&hd->diag_lock);
}

static void host_wait_stall_reset_sem(HostDevice *hd, uint64_t sem_raw, uint64_t target) {
    if (!hd) return;
    pthread_mutex_lock(&hd->diag_lock);
    if (hd->wait_stall_sem_raw == sem_raw && hd->wait_stall_target == target) {
        hd->wait_stall_sem_raw = 0u;
        hd->wait_stall_target = 0u;
        hd->wait_stall_start_ns = 0u;
        hd->wait_stall_last_log_ns = 0u;
        hd->wait_stall_reports = 0u;
    }
    pthread_mutex_unlock(&hd->diag_lock);
}

/* Guest ICD slices waits into 8ms quantums so queued submits can interleave.
 * Emit timeout diagnostics for either a single >=100ms timeout or a repeated
 * 8ms-sliced wait that stalls on the same semaphore target for >=1s. */
static bool host_wait_stall_should_log_sem(HostDevice *hd, uint64_t sem_raw, uint64_t target,
                                           uint64_t timeout, uint64_t *waited_ms_out) {
    if (waited_ms_out) *waited_ms_out = 0u;
    if (!hd) return false;
    if (timeout >= 100000000ull) {
        if (waited_ms_out) *waited_ms_out = timeout / 1000000ull;
        return true;
    }
    uint64_t now = host_monotonic_ns();
    if (now == 0u) return false;
    bool emit = false;
    uint64_t elapsed = 0u;
    pthread_mutex_lock(&hd->diag_lock);
    if (hd->wait_stall_sem_raw != sem_raw || hd->wait_stall_target != target ||
        hd->wait_stall_start_ns == 0u) {
        hd->wait_stall_sem_raw = sem_raw;
        hd->wait_stall_target = target;
        hd->wait_stall_start_ns = now;
        hd->wait_stall_last_log_ns = 0u;
        hd->wait_stall_reports = 0u;
    } else if (now >= hd->wait_stall_start_ns && hd->wait_stall_reports < HOST_WAIT_STALL_MAX_LOGS) {
        elapsed = now - hd->wait_stall_start_ns;
        if (elapsed >= HOST_WAIT_STALL_LOG_NS &&
            (hd->wait_stall_last_log_ns == 0u ||
             (now >= hd->wait_stall_last_log_ns &&
              now - hd->wait_stall_last_log_ns >= HOST_WAIT_STALL_REPEAT_NS))) {
            hd->wait_stall_last_log_ns = now;
            hd->wait_stall_reports++;
            emit = true;
        }
    }
    pthread_mutex_unlock(&hd->diag_lock);
    if (emit && waited_ms_out) *waited_ms_out = elapsed / 1000000ull;
    return emit;
}

static void host_wait_stall_reset_fence(HostDevice *hd) {
    if (!hd) return;
    pthread_mutex_lock(&hd->diag_lock);
    hd->fence_stall_start_ns = 0u;
    hd->fence_stall_last_log_ns = 0u;
    hd->fence_stall_reports = 0u;
    pthread_mutex_unlock(&hd->diag_lock);
}

static bool host_wait_stall_should_log_fence(HostDevice *hd, uint64_t timeout,
                                             uint64_t *waited_ms_out) {
    if (waited_ms_out) *waited_ms_out = 0u;
    if (!hd) return false;
    if (timeout >= 100000000ull) {
        if (waited_ms_out) *waited_ms_out = timeout / 1000000ull;
        return true;
    }
    uint64_t now = host_monotonic_ns();
    if (now == 0u) return false;
    bool emit = false;
    uint64_t elapsed = 0u;
    pthread_mutex_lock(&hd->diag_lock);
    if (hd->fence_stall_start_ns == 0u) {
        hd->fence_stall_start_ns = now;
        hd->fence_stall_last_log_ns = 0u;
        hd->fence_stall_reports = 0u;
    } else if (now >= hd->fence_stall_start_ns && hd->fence_stall_reports < HOST_WAIT_STALL_MAX_LOGS) {
        elapsed = now - hd->fence_stall_start_ns;
        if (elapsed >= HOST_WAIT_STALL_LOG_NS &&
            (hd->fence_stall_last_log_ns == 0u ||
             (now >= hd->fence_stall_last_log_ns &&
              now - hd->fence_stall_last_log_ns >= HOST_WAIT_STALL_REPEAT_NS))) {
            hd->fence_stall_last_log_ns = now;
            hd->fence_stall_reports++;
            emit = true;
        }
    }
    pthread_mutex_unlock(&hd->diag_lock);
    if (emit && waited_ms_out) *waited_ms_out = elapsed / 1000000ull;
    return emit;
}

/* The isolated legacy Zink profile emits SPIR-V 1.3 without the KHR
 * memory-model declaration and does not enable the corresponding features.
 * In the same isolated profile one driver also produces 16x4 shadow blocks
 * with extended dynamic state. Let Zink bake state into its pipelines there.
 * Other profiles, clients and application hosts retain the original features. */
static bool host_legacy_zink_excludes(const HostInstFns *ifn, VkPhysicalDevice pd, const char *name) {
    if (!name) return false;
    bool dynamic = strcmp(name, VK_EXT_EXTENDED_DYNAMIC_STATE_EXTENSION_NAME) == 0;
    if (!dynamic && strcmp(name, VK_KHR_VULKAN_MEMORY_MODEL_EXTENSION_NAME) != 0) return false;
    const char *profile = host_isolated_env("ORCHESTELLA_VK_LEGACY_ZINK");
    if (!profile || strcmp(profile, "1") != 0 || !ifn->vkGetPhysicalDeviceProperties) return false;
    VkPhysicalDeviceProperties props = {0};
    ifn->vkGetPhysicalDeviceProperties(pd, &props);
    if (dynamic) {
        const char *allow = host_isolated_env("ORCHESTELLA_VK_LEGACY_ALLOW_DYNAMIC_STATE");
        return !(allow && strcmp(allow, "1") == 0) &&
               props.vendorID == 0x5143u && props.driverVersion == 0x80267062u &&
               props.apiVersion == VK_MAKE_API_VERSION(0, 1, 1, 128) &&
               strcmp(props.deviceName, "Adreno (TM) 730") == 0;
    }
    return props.apiVersion >= VK_API_VERSION_1_1 && props.apiVersion < VK_API_VERSION_1_2;
}

static uint32_t host_depth_clip_extension(const char *name) {
    if (name && !strcmp(name, VK_EXT_DEPTH_CLIP_ENABLE_EXTENSION_NAME)) return VKREM_CLIP_RASTER;
    if (name && !strcmp(name, VK_EXT_DEPTH_CLIP_CONTROL_EXTENSION_NAME)) return VKREM_CLIP_VIEWPORT;
    return 0u;
}

static bool is_supported_host_device_ext(const char *name) {
    if (!name) return false;
    if (host_diag_disable_push_desc() && strcmp(name, "VK_KHR_push_descriptor") == 0) {
        return false;
    }
    if (host_diag_disable_ext_match(host_isolated_env("ORCHESTELLA_VK_DIAG_DISABLE_EXT"), name)) {
        return false;
    }
    return vkrem_is_device_ext_allowed(name) &&
           strcmp(name, "VK_EXT_inline_uniform_block") != 0 &&
           strcmp(name, "VK_EXT_blend_operation_advanced") != 0 &&
           strcmp(name, "VK_EXT_sample_locations") != 0;
}

static void host_record_first_fail(HostDevice *hd, const char *op, const char *stage,
                                   uint32_t detail, VkResult vr) {
    if (!hd || vr == VK_SUCCESS) return;
    bool emit = false;
    uint32_t seq = 0u;
    pthread_mutex_lock(&hd->diag_lock);
    seq = hd->submit_seq;
    if (hd->first_fail_vr == VK_SUCCESS) {
        hd->first_fail_vr = vr;
        hd->first_fail_seq = seq;
        hd->first_fail_detail = detail;
        snprintf(hd->first_fail_op, sizeof(hd->first_fail_op), "%s", op ? op : "unknown");
        snprintf(hd->first_fail_stage, sizeof(hd->first_fail_stage), "%s", stage ? stage : "unknown");
        emit = true;
    }
    pthread_mutex_unlock(&hd->diag_lock);
    if (emit) {
        fprintf(stderr, "[uml-vk-host] first_fail op=%s stage=%s seq=%u detail=%u vr=%d\n",
                op ? op : "unknown", stage ? stage : "unknown", seq, detail, (int)vr);
    }
}

static uint32_t host_record_submit_ex(HostDevice *hd, uint8_t kind, uint64_t wait_val,
                                      uint64_t sig_val, uint32_t cmds, VkResult vr,
                                      const HostCmdStats *cmd_stats,
                                      const HostSubmitMeta *submit_meta) {
    if (!hd) return 0u;
    uint32_t seq = 0u;
    pthread_mutex_lock(&hd->diag_lock);
    seq = ++hd->submit_seq;
    HostSubmitTrace *st = &hd->recent_submits[(seq - 1u) % HOST_SUBMIT_HISTORY];
    st->seq = seq;
    st->kind = kind;
    st->wait_value = wait_val;
    st->signal_value = sig_val;
    st->cmds = cmds;
    st->result = vr;
    if (submit_meta) {
        st->meta = *submit_meta;
    } else {
        memset(&st->meta, 0, sizeof(st->meta));
    }
    if (cmd_stats) {
        st->cmd_stats = *cmd_stats;
    } else {
        memset(&st->cmd_stats, 0, sizeof(st->cmd_stats));
    }
    if (vr == VK_SUCCESS) {
        hd->last_ok_seq = seq;
        hd->last_ok_sig = sig_val;
        hd->last_ok_cmds = cmds;
    }
    pthread_mutex_unlock(&hd->diag_lock);
    /* A visual fault can occur without a wait timeout. Use the caller's
     * immutable snapshots, never a ring slot after dropping the lock. */
    if (g_isolated_diagnostics && hd->trace_sync && seq <= 128u && sig_val && cmd_stats &&
            submit_meta && submit_meta->valued_signals == 1u) {
        const HostCmdDetail *dt = &cmd_stats->detail;
        fprintf(stderr, "[uml-vk-host] render_submit seq=%u sem=%llu sig=%llu cmds=%u vr=%d "
                "cb0=%llu@r%u cb1=%llu@r%u passes=%u first_att=%llu@g%u fb=%ux%u "
                "load=%u store=%u draw=%u blend_mask=%x desc_v=%u skipped=%u rp_fmt=%u signals=%u dev=%llu@g%u\n",
                seq, (unsigned long long)submit_meta->valued_sem_id, (unsigned long long)sig_val, cmds, (int)vr,
                (unsigned long long)submit_meta->cb_ids[0], submit_meta->cb_recordings[0],
                (unsigned long long)submit_meta->cb_ids[1], submit_meta->cb_recordings[1],
                cmd_stats->rps + cmd_stats->dyn_rend + dt->color_restarts, (unsigned long long)dt->att_img_id[0],
                dt->att_img_gen[0], dt->fb_width, dt->fb_height, dt->rp_load_op, dt->rp_store_op,
                cmd_stats->draws, dt->draw_blend_mask, dt->desc_last_ver, dt->draws_skipped,
                dt->rp_fmt, submit_meta->sig_sem_count,
                (unsigned long long)hd->id, hd->trace_generation);
        if (cmd_stats->draws >= 3u && dt->rp_att_count == 1u) {
            fprintf(stderr, "[uml-vk-host] color_pass dev=%llu@g%u seq=%u att=%llu@g%u kind=%u "
                    "layout=%u,%u restarts=%u over=%x indexed=%x depth=%x pushes=%u sets=%u\n",
                    (unsigned long long)hd->id, hd->trace_generation, seq,
                    (unsigned long long)dt->att_img_id[0], dt->att_img_gen[0], dt->rp_kind,
                    dt->rp_init_lay, dt->rp_final_lay, dt->color_restarts, dt->draw_over_mask,
                    dt->draw_indexed_mask, dt->draw_depth_mask, dt->desc_push_count, dt->desc_bind_count);
            for (uint32_t i = 0; i < dt->draw_detail_count && i < 16u; ++i)
                fprintf(stderr, "[uml-vk-host] color_draw dev=%llu@g%u seq=%u i=%u count=%u,%u "
                        "vs=%016llx fs=%016llx pipe=%llu@g%u desc_v=%u bind=%016llx set0=%llu\n",
                        (unsigned long long)hd->id, hd->trace_generation, seq, i,
                        dt->draw_cnt[i], dt->draw_inst[i], (unsigned long long)dt->draw_vs_hash[i],
                        (unsigned long long)dt->draw_fs_hash[i], (unsigned long long)dt->draw_pipe_id[i],
                        dt->draw_pipe_gen[i], dt->draw_desc_ver[i], (unsigned long long)dt->draw_bind_hash[i],
                        (unsigned long long)dt->draw_set_zero[i]);
        }
    }
    return seq;
}

#ifdef UML_VK_HOST_TEST
static uint32_t host_record_submit(HostDevice *hd, uint8_t kind, uint64_t wait_val,
                                   uint64_t sig_val, uint32_t cmds, VkResult vr,
                                   const HostCmdStats *cmd_stats) {
    return host_record_submit_ex(hd, kind, wait_val, sig_val, cmds, vr, cmd_stats, NULL);
}
#endif

static bool host_matches_wait(const HostSubmitTrace *st, uint64_t sem_id) {
    /* A maximum across several signals has no unambiguous semaphore. */
    return sem_id && st->result == VK_SUCCESS && st->signal_value &&
           st->meta.sig_sem_count == 1u && st->meta.sig_sem_id == sem_id;
}

static void host_dump_recent_submits_sig(HostDevice *hd, const char *reason, VkResult vr,
                                         uint64_t target_sig, uint64_t current_sig, uint64_t sem_id) {
    if (!hd) return;
    HostSubmitTrace ring[HOST_SUBMIT_HISTORY];
    HostLifeEvent life[HOST_LIFE_RING];
    uint32_t total = 0u, last_ok = 0u, last_ok_cmds = 0u, life_total = 0u;
    uint64_t last_ok_sig = 0u;
    uint32_t spirv_rw = 0u;
    pthread_mutex_lock(&hd->diag_lock);
    total = hd->submit_seq;
    last_ok = hd->last_ok_seq;
    last_ok_sig = hd->last_ok_sig;
    last_ok_cmds = hd->last_ok_cmds;
    spirv_rw = hd->spirv_rewrites;
    life_total = hd->life_cursor;
    memcpy(ring, hd->recent_submits, sizeof(ring));
    memcpy(life, hd->life_ring, sizeof(life));
    pthread_mutex_unlock(&hd->diag_lock);
    fprintf(stderr, "[uml-vk-host] last_ok seq=%u sig=%llu cmds=%u reason=%s vr=%d spirv_pack=%u\n",
            last_ok, (unsigned long long)last_ok_sig, last_ok_cmds,
            reason ? reason : "error", (int)vr, spirv_rw);
    uint32_t start = total > 8u ? total - 8u : 0u;
    uint32_t last_done_seq = 0u, first_pend_seq = 0u;
    if (target_sig > 0u && sem_id && current_sig < target_sig) {
        for (uint32_t i = start; i < total; ++i) {
            const HostSubmitTrace *st = &ring[i % HOST_SUBMIT_HISTORY];
            if (st->seq != i + 1u || !host_matches_wait(st, sem_id)) continue;
            if (st->signal_value <= current_sig) last_done_seq = st->seq;
            else if (first_pend_seq == 0u) first_pend_seq = st->seq;
        }
        fprintf(stderr,
                "[uml-vk-host] timeline_pair target=%llu current=%llu last_completed_seq=%u first_incomplete_seq=%u sem=%llu dev=%llu@g%u\n",
                (unsigned long long)target_sig, (unsigned long long)current_sig,
                last_done_seq, first_pend_seq, (unsigned long long)sem_id,
                (unsigned long long)hd->id, hd->trace_generation);
    }
    for (uint32_t i = start; i < total; ++i) {
        const HostSubmitTrace *st = &ring[i % HOST_SUBMIT_HISTORY];
        if (st->seq != i + 1u) continue;
        fprintf(stderr,
                "[uml-vk-host] submit seq=%u kind=%s wait=%llu sig=%llu cmds=%u vr=%d "
                "q=%llu batches=%u wsem=%llu:%u ssem=%llu:%u tid=%08x dev=%llu@g%u\n",
                st->seq, st->kind == 2u ? "sync2" : "legacy",
                (unsigned long long)st->wait_value, (unsigned long long)st->signal_value,
                st->cmds, (int)st->result,
                (unsigned long long)st->meta.queue_id, st->meta.batch_count,
                (unsigned long long)st->meta.wait_sem_id, st->meta.wait_sem_count,
                (unsigned long long)st->meta.sig_sem_id, st->meta.sig_sem_count,
                st->meta.submit_tid_sig,
                (unsigned long long)hd->id, hd->trace_generation);
        for (uint32_t b = 0u; b < st->meta.batch_trace_count && b < HOST_BATCH_TRACE_CAP; ++b) {
            const HostBatchTrace *bt = &st->meta.batches[b];
            fprintf(stderr,
                    "[uml-vk-host] submit_batch seq=%u idx=%u wc=%u cc=%u sc=%u "
                    "wsem=%llu:%llu ssem=%llu:%llu cb0=%llu cb1=%llu dev=%llu@g%u\n",
                    st->seq, b, bt->wc, bt->cc, bt->sc,
                    (unsigned long long)bt->wsem_id, (unsigned long long)bt->wval,
                    (unsigned long long)bt->ssem_id, (unsigned long long)bt->sval,
                    (unsigned long long)bt->cb0, (unsigned long long)bt->cb1,
                    (unsigned long long)hd->id, hd->trace_generation);
        }
        const HostCmdStats *cs = &st->cmd_stats;
        if (cs->ops > 0u) {
            fprintf(stderr,
                    "[uml-vk-host] submit_cmds seq=%u len=%u ops=%u draw=%u disp=%u copy=%u blit=%u "
                    "clr=%u bar=%u ev=%u qry=%u rp=%u dr=%u pd=%u sec=%u last_op=%u dev=%llu@g%u\n",
                    st->seq, cs->stream_len, cs->ops, cs->draws, cs->dispatches, cs->copies,
                    cs->blits, cs->clears, cs->barriers, cs->events, cs->queries, cs->rps,
                    cs->dyn_rend, cs->push_desc, cs->exec_sec, cs->last_op,
                    (unsigned long long)hd->id, hd->trace_generation);
            const HostCmdDetail *dt = &cs->detail;
            bool emit_detail = hd->trace_sync && (
                st->seq == last_done_seq || st->seq == first_pend_seq ||
                (target_sig == 0u && i + 1u == total) ||
                (last_done_seq > 0u && st->seq + 2u >= last_done_seq && st->seq <= first_pend_seq + 1u));
            if (emit_detail) {
                for (uint32_t k = 0; k < st->meta.cb_id_count && k < 4u; ++k) {
                    fprintf(stderr, "[uml-vk-host] submit_cb seq=%u idx=%u id=%llu recording=%u dev=%llu@g%u\n",
                            st->seq, k, (unsigned long long)st->meta.cb_ids[k], st->meta.cb_recordings[k],
                            (unsigned long long)hd->id, hd->trace_generation);
                }
                fprintf(stderr,
                        "[uml-vk-host] submit_sig seq=%u rp_att=%u rp_fmt=%u load=%u store=%u lay=%u->%u "
                        "fb=%ux%u bar=%u bar_stage=0x%x->0x%x bar_acc=0x%x->0x%x bar_lay=%u->%u skipped=%u "
                        "rp_kind=%u rp_id=%llu fb_id=%llu att0=%llu@g%u desc_b=%u desc_p=%u desc_v=%u desc_h=%016llx dev=%llu@g%u\n",
                        st->seq, dt->rp_att_count, dt->rp_fmt, dt->rp_load_op, dt->rp_store_op,
                        dt->rp_init_lay, dt->rp_final_lay, dt->fb_width, dt->fb_height,
                        dt->bar_detail_count ? dt->bar_detail_count : dt->has_bar,
                        dt->bar_src_stage, dt->bar_dst_stage,
                        dt->bar_src_acc, dt->bar_dst_acc, dt->bar_old_lay, dt->bar_new_lay,
                        dt->draws_skipped,
                        (unsigned)dt->rp_kind,
                        (unsigned long long)dt->rp_id, (unsigned long long)dt->fb_id,
                        (unsigned long long)dt->att_img_id[0], dt->att_img_gen[0],
                        dt->desc_bind_count, dt->desc_push_count, dt->desc_last_ver,
                        (unsigned long long)dt->desc_ver_hash,
                        (unsigned long long)hd->id, hd->trace_generation);
                for (uint32_t b = 0u; b < dt->bar_detail_count && b < HOST_BAR_DETAIL_CAP; ++b) {
                    const HostBarrierDetail *bd = &dt->bars[b];
                    fprintf(stderr,
                            "[uml-vk-host] submit_bar seq=%u idx=%u v=%u kind=%u res=%u@g%u "
                            "stage=0x%llx->0x%llx acc=0x%llx->0x%llx lay=%u->%u dev=%llu@g%u\n",
                            st->seq, b, (unsigned)bd->version, (unsigned)bd->kind,
                            bd->res_id, (unsigned)bd->res_gen,
                            (unsigned long long)bd->src_stage, (unsigned long long)bd->dst_stage,
                            (unsigned long long)bd->src_acc, (unsigned long long)bd->dst_acc,
                            bd->old_lay, bd->new_lay,
                            (unsigned long long)hd->id, hd->trace_generation);
                }
                for (uint32_t d = 0u; d < dt->draw_detail_count && d < 16u; ++d) {
                    fprintf(stderr,
                            "[uml-vk-host] submit_draw seq=%u idx=%u kind=%s cnt=%u inst=%u blend=%u depth=%u "
                            "pipe=%llu@g%u dv=%u vs=%016llx fs=%016llx dev=%llu@g%u\n",
                            st->seq, d, (dt->draw_indexed_mask & (1u << d)) ? "draw_idx" : "draw",
                            dt->draw_cnt[d], dt->draw_inst[d],
                            (dt->draw_blend_mask & (1u << d)) ? 1u : 0u,
                            (dt->draw_depth_mask & (1u << d)) ? 1u : 0u,
                            (unsigned long long)dt->draw_pipe_id[d], dt->draw_pipe_gen[d],
                            dt->draw_desc_ver[d],
                            (unsigned long long)dt->draw_vs_hash[d],
                            (unsigned long long)dt->draw_fs_hash[d],
                            (unsigned long long)hd->id, hd->trace_generation);
                }
            }
        }
    }
    if (hd->trace_sync && life_total > 0u) {
        uint32_t lstart = life_total > HOST_LIFE_RING ? life_total - HOST_LIFE_RING : 0u;
        for (uint32_t li = lstart; li < life_total; ++li) {
            const HostLifeEvent *ev = &life[li % HOST_LIFE_RING];
            if (ev->kind[0] == '\0') continue;
            fprintf(stderr,
                    "[uml-vk-host] life kind=%s id=%llu@g%u seq=%u a=%u b=%u c=%u d=%u\n",
                    ev->kind, (unsigned long long)ev->id, ev->gen, ev->submit_seq,
                    ev->a, ev->b, ev->c, ev->d);
        }
    }
}

static void host_dump_recent_submits(HostDevice *hd, const char *reason, VkResult vr) {
    host_dump_recent_submits_sig(hd, reason, vr, 0u, 0u, 0u);
}

typedef struct HostMem {
    uint64_t        id;
    HostDevice     *hd;
    VkDeviceMemory  mem;
    uint64_t        size;
    uint32_t        mem_type;
    uint64_t        dedicated_image;
    bool            is_coherent;
    void           *mapped;
} HostMem;

typedef struct HostUpdateTemplate {
    uint32_t                               entry_count;
    VkDescriptorUpdateTemplateEntry       *entries;
    size_t                                 data_size;
} HostUpdateTemplate;

typedef struct HostSession {
    pthread_mutex_t  lock;
    bool             supports_depth_clip;
    VkInstance       inst;
    HostInstFns      ifn;
    UmlVkHandleTable ht;
    HostDevice      *devs;
    HostDevice      *quarantined_devs;
} HostSession;

/* -------------------------------------------------------------------------
 * Growable temporary allocation tracker (eliminates fixed-cap leaks)
 * ------------------------------------------------------------------------- */
typedef struct {
    void  **ptrs;
    size_t  len;
    size_t  cap;
} TempArena;

static bool ta_track(TempArena *a, void *p) {
    if (!p) return false;
    if (a->len >= a->cap) {
        size_t nc = a->cap ? (a->cap * 2u) : 64u;
        void **np = (void **)realloc(a->ptrs, nc * sizeof(void *));
        if (!np) {
            free(p);
            return false;
        }
        a->ptrs = np;
        a->cap = nc;
    }
    a->ptrs[a->len++] = p;
    return true;
}

static void ta_free_all(TempArena *a) {
    for (size_t i = 0u; i < a->len; ++i) {
        free(a->ptrs[i]);
    }
    free(a->ptrs);
    a->ptrs = NULL;
    a->len = 0u;
    a->cap = 0u;
}

/* -------------------------------------------------------------------------
 * Session typed handle wrappers (with handle quota accounting)
 * ------------------------------------------------------------------------- */
static uint64_t session_ht_insert_pooled(HostSession *s, UmlVkHandleType type,
                                         uint64_t parent_dev_id, uint64_t parent_pool_id,
                                         uint64_t native_handle, void *aux_ptr) {
    if (uml_vk_quota_try_acquire_handle(&g_quota) != UML_VK_QUOTA_OK) {
        return 0u;
    }
    uint64_t id = uml_vk_ht_insert_pooled(&s->ht, type, parent_dev_id, parent_pool_id,
                                          native_handle, aux_ptr);
    if (id == 0u) {
        uml_vk_quota_release_handle(&g_quota);
    }
    return id;
}

static uint64_t session_ht_insert(HostSession *s, UmlVkHandleType type,
                                  uint64_t parent_dev_id, uint64_t native_handle,
                                  void *aux_ptr) {
    return session_ht_insert_pooled(s, type, parent_dev_id, 0u, native_handle, aux_ptr);
}

static bool session_ht_remove(HostSession *s, uint64_t id, UmlVkHandleType type,
                              uint64_t *native_out, void **aux_out) {
    if (!uml_vk_ht_remove(&s->ht, id, type, native_out, aux_out)) return false;
    uml_vk_quota_release_handle(&g_quota);
    return true;
}

static bool session_ht_remove_owned(HostSession *s, uint64_t id, UmlVkHandleType type,
                                    uint64_t parent_dev_id,
                                    uint64_t *native_out, void **aux_out) {
    if (!uml_vk_ht_remove_owned(&s->ht, id, type, parent_dev_id, native_out, aux_out)) return false;
    uml_vk_quota_release_handle(&g_quota);
    return true;
}

static void session_ht_evict_by_pool(HostSession *s, uint64_t parent_dev_id, uint64_t parent_pool_id) {
    uint32_t evicted = uml_vk_ht_evict_by_pool(&s->ht, parent_dev_id, parent_pool_id, NULL, NULL);
    for (uint32_t i = 0u; i < evicted; ++i) {
        uml_vk_quota_release_handle(&g_quota);
    }
}

static HostDevice *lookup_dev(const HostSession *s, uint64_t dev_id) {
    void *aux = NULL;
    if (!uml_vk_ht_lookup(&s->ht, dev_id, UML_VK_HT_DEVICE, NULL, &aux)) return NULL;
    HostDevice *hd = (HostDevice *)aux;
    if (!hd || hd->destroying) return NULL;
    return hd;
}

static HostMem *lookup_mem(const HostSession *s, uint64_t dev_id, uint64_t mem_id) {
    void *aux = NULL;
    if (!uml_vk_ht_lookup_owned(&s->ht, mem_id, UML_VK_HT_DEVICE_MEMORY, dev_id, NULL, &aux)) return NULL;
    return (HostMem *)aux;
}

/* Protocol IDs contain the slot generation. Report successful binds only,
 * with no mapped bytes, native handles or addresses. */
static void host_trace_color_bind(HostSession *s, HostDevice *hd, uint64_t img_id,
                                  uint64_t mem_id, uint64_t offset) {
    if (!g_isolated_diagnostics || !hd->trace_sync) return;
    HostImgMeta im;
    if (!host_meta_lookup_img(hd, img_id, &im) || im.gen > HOST_SHADER_RING ||
        !(im.usage & VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT)) return;
    HostMem *m = lookup_mem(s, hd->id, mem_id);
    if (!m) return;
    fprintf(stderr, "[uml-vk-host] color_bind dev=%llu@g%u att=%llu@g%u size=%ux%u "
            "fmt=%u tiling=%u usage=%x mem=%llu type=%u bytes=%llu offset=%llu dedicated=%u\n",
            (unsigned long long)hd->id, hd->trace_generation, (unsigned long long)img_id,
            im.gen, im.width, im.height, im.fmt, im.tiling, im.usage,
            (unsigned long long)mem_id, m->mem_type, (unsigned long long)m->size,
            (unsigned long long)offset, m->dedicated_image == img_id ? 1u : 0u);
}

static HostQueue *lookup_queue(const HostSession *s, uint64_t dev_id, uint64_t q_id) {
    void *aux = NULL;
    if (!uml_vk_ht_lookup_owned(&s->ht, q_id, UML_VK_HT_QUEUE, dev_id, NULL, &aux)) return NULL;
    return (HostQueue *)aux;
}

static bool lookup_typed_raw(const HostSession *s, uint64_t dev_id, uint64_t id,
                             UmlVkHandleType type, uint64_t *out) {
    if (id == 0u) { *out = 0u; return true; }
    return uml_vk_ht_lookup_owned(&s->ht, id, type, dev_id, out, NULL);
}

/* -------------------------------------------------------------------------
 * Strict anonymization helpers (NEVER leak hardware/vendor/driver IDs or names)
 * ------------------------------------------------------------------------- */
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
        snprintf(dp->driverInfo, sizeof(dp->driverInfo), "Orchestella Remoting Proxy v2");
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
        if (g_quota_cfg.max_single_alloc_bytes > 0u &&
            p11->maxMemoryAllocationSize > g_quota_cfg.max_single_alloc_bytes) {
            p11->maxMemoryAllocationSize = g_quota_cfg.max_single_alloc_bytes;
        }
        break;
    }
    case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MAINTENANCE_3_PROPERTIES: {
        VkPhysicalDeviceMaintenance3Properties *m3 = (VkPhysicalDeviceMaintenance3Properties *)node;
        if (g_quota_cfg.max_single_alloc_bytes > 0u &&
            m3->maxMemoryAllocationSize > g_quota_cfg.max_single_alloc_bytes) {
            m3->maxMemoryAllocationSize = g_quota_cfg.max_single_alloc_bytes;
        }
        break;
    }
    case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_PROPERTIES: {
        VkPhysicalDeviceVulkan12Properties *p12 = (VkPhysicalDeviceVulkan12Properties *)node;
        p12->driverID = (VkDriverId)0;
        memset(p12->driverName, 0, sizeof(p12->driverName));
        snprintf(p12->driverName, sizeof(p12->driverName), "Orchestella Virtual Vulkan Host");
        memset(p12->driverInfo, 0, sizeof(p12->driverInfo));
        snprintf(p12->driverInfo, sizeof(p12->driverInfo), "Orchestella Remoting Proxy v2");
        break;
    }
    default:
        break;
    }
}

static void clamp_memory_properties(VkPhysicalDeviceMemoryProperties *mp) {
    for (uint32_t i = 0u; i < mp->memoryHeapCount && i < VK_MAX_MEMORY_HEAPS; ++i) {
        mp->memoryHeaps[i].size = uml_vk_quota_clamp_heap_size(&g_quota, mp->memoryHeaps[i].size);
    }
}

static void clamp_memory_budget_node(VkBaseOutStructure *node, uint32_t heap_count) {
    if (node->sType != VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_BUDGET_PROPERTIES_EXT) return;
    VkPhysicalDeviceMemoryBudgetPropertiesEXT *mb = (VkPhysicalDeviceMemoryBudgetPropertiesEXT *)node;
    uint64_t allocated = uml_vk_quota_allocated_bytes(&g_quota);
    uint64_t remaining = uml_vk_quota_remaining_bytes(&g_quota);
    uint64_t budget_cap = allocated + remaining;
    for (uint32_t i = 0u; i < heap_count && i < VK_MAX_MEMORY_HEAPS; ++i) {
        if (mb->heapBudget[i] > budget_cap) mb->heapBudget[i] = budget_cap;
        if (mb->heapUsage[i] > allocated) mb->heapUsage[i] = allocated;
    }
}

/* -------------------------------------------------------------------------
 * Non-coherent mapped memory range alignment helper (overflow-safe)
 * ------------------------------------------------------------------------- */
static void align_non_coherent_range(uint64_t off, uint64_t sz, uint64_t mem_size,
                                     uint64_t atom, uint64_t *out_off, uint64_t *out_sz) {
    if (atom == 0u) atom = 1u;
    if (off >= mem_size) {
        *out_off = 0u;
        *out_sz = VK_WHOLE_SIZE;
        return;
    }
    uint64_t aligned_off = (off / atom) * atom;
    if (sz == VK_WHOLE_SIZE || sz > mem_size - off) {
        *out_off = aligned_off;
        *out_sz = VK_WHOLE_SIZE;
        return;
    }
    uint64_t end = off + sz;
    uint64_t rem = end % atom;
    uint64_t aligned_end = (rem == 0u) ? end : ((end > UINT64_MAX - (atom - rem)) ? mem_size : (end + (atom - rem)));
    if (aligned_end >= mem_size) {
        *out_off = aligned_off;
        *out_sz = VK_WHOLE_SIZE;
    } else {
        *out_off = aligned_off;
        *out_sz = aligned_end - aligned_off;
    }
}

/* -------------------------------------------------------------------------
 * Host Vulkan dynamic loader (dlopen ONLY)
 * ------------------------------------------------------------------------- */
#if defined(ORCHESTELLA_QA_TURNIP_SHA256) || defined(UML_VK_HOST_TEST)
#include "uml_vk_turnip_qa.inc"
#endif

static bool load_host_vulkan(void) {
#ifdef ORCHESTELLA_QA_TURNIP_SHA256
    if (!g_isolated_diagnostics || !qa_load_turnip()) {
        fprintf(stderr, "uml_vk_host: isolated ICD unavailable\n");
        return false;
    }
#else
    g_vk_lib = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!g_vk_lib) {
        fprintf(stderr, "uml_vk_host: dlopen(libvulkan.so) failed\n");
        return false;
    }
    g_vkGetInstanceProcAddr =
        (PFN_vkGetInstanceProcAddr)dlsym(g_vk_lib, "vkGetInstanceProcAddr");
    if (!g_vkGetInstanceProcAddr) {
        fprintf(stderr, "uml_vk_host: dlsym(vkGetInstanceProcAddr) failed\n");
        return false;
    }
#endif
    g_vkEnumerateInstanceVersion =
        (PFN_vkEnumerateInstanceVersion)g_vkGetInstanceProcAddr(VK_NULL_HANDLE, "vkEnumerateInstanceVersion");
    g_vkCreateInstance =
        (PFN_vkCreateInstance)g_vkGetInstanceProcAddr(VK_NULL_HANDLE, "vkCreateInstance");
    return g_vkCreateInstance != NULL;
}

static void load_inst_fns(VkInstance inst, HostInstFns *f) {
    memset(f, 0, sizeof(*f));
#define LI(n) f->n = (PFN_##n)g_vkGetInstanceProcAddr(inst, #n)
#define LI2(field, a, b) do { \
    f->field = (PFN_##field)g_vkGetInstanceProcAddr(inst, #a); \
    if (!f->field) f->field = (PFN_##field)g_vkGetInstanceProcAddr(inst, #b); \
} while (0)
    LI(vkDestroyInstance);
    LI(vkEnumeratePhysicalDevices);
    LI(vkGetPhysicalDeviceProperties);
    LI2(vkGetPhysicalDeviceProperties2, vkGetPhysicalDeviceProperties2, vkGetPhysicalDeviceProperties2KHR);
    LI(vkGetPhysicalDeviceFeatures);
    LI2(vkGetPhysicalDeviceFeatures2, vkGetPhysicalDeviceFeatures2, vkGetPhysicalDeviceFeatures2KHR);
    LI(vkGetPhysicalDeviceQueueFamilyProperties);
    LI2(vkGetPhysicalDeviceQueueFamilyProperties2, vkGetPhysicalDeviceQueueFamilyProperties2, vkGetPhysicalDeviceQueueFamilyProperties2KHR);
    LI(vkGetPhysicalDeviceMemoryProperties);
    LI2(vkGetPhysicalDeviceMemoryProperties2, vkGetPhysicalDeviceMemoryProperties2, vkGetPhysicalDeviceMemoryProperties2KHR);
    LI(vkEnumerateDeviceExtensionProperties);
    LI(vkGetPhysicalDeviceFormatProperties);
    LI2(vkGetPhysicalDeviceFormatProperties2, vkGetPhysicalDeviceFormatProperties2, vkGetPhysicalDeviceFormatProperties2KHR);
    LI(vkGetPhysicalDeviceImageFormatProperties);
    LI2(vkGetPhysicalDeviceImageFormatProperties2, vkGetPhysicalDeviceImageFormatProperties2, vkGetPhysicalDeviceImageFormatProperties2KHR);
    LI(vkGetPhysicalDeviceSparseImageFormatProperties);
    LI(vkGetPhysicalDeviceMultisamplePropertiesEXT);
    LI(vkCreateDevice);
    LI(vkGetDeviceProcAddr);
#undef LI
#undef LI2
}

static void load_dev_fns(HostInstFns *ifn, VkDevice dev, HostDevFns *f) {
    memset(f, 0, sizeof(*f));
    if (!ifn || !ifn->vkGetDeviceProcAddr) return;
#define LD(n) f->n = (PFN_##n)ifn->vkGetDeviceProcAddr(dev, #n)
#define LD2(field, a, b) do { \
    f->field = (PFN_##field)ifn->vkGetDeviceProcAddr(dev, #a); \
    if (!f->field) f->field = (PFN_##field)ifn->vkGetDeviceProcAddr(dev, #b); \
} while (0)
    LD(vkDestroyDevice); LD(vkGetDeviceQueue); LD(vkGetDeviceQueue2);
    LD(vkDeviceWaitIdle); LD(vkQueueWaitIdle);
    LD(vkAllocateMemory); LD(vkFreeMemory); LD(vkMapMemory); LD(vkUnmapMemory);
    LD(vkFlushMappedMemoryRanges); LD(vkInvalidateMappedMemoryRanges); LD(vkGetDeviceMemoryCommitment);
    LD(vkCreateBuffer); LD(vkDestroyBuffer); LD(vkGetBufferMemoryRequirements);
    LD2(vkGetBufferMemoryRequirements2, vkGetBufferMemoryRequirements2, vkGetBufferMemoryRequirements2KHR);
    LD2(vkGetDeviceBufferMemoryRequirements, vkGetDeviceBufferMemoryRequirements, vkGetDeviceBufferMemoryRequirementsKHR);
    LD(vkBindBufferMemory);
    LD2(vkBindBufferMemory2, vkBindBufferMemory2, vkBindBufferMemory2KHR);
    LD2(vkGetBufferDeviceAddressKHR, vkGetBufferDeviceAddress, vkGetBufferDeviceAddressKHR);
    LD(vkCreateBufferView); LD(vkDestroyBufferView);
    LD(vkCreateImage); LD(vkDestroyImage); LD(vkGetImageMemoryRequirements);
    LD2(vkGetImageMemoryRequirements2, vkGetImageMemoryRequirements2, vkGetImageMemoryRequirements2KHR);
    LD2(vkGetDeviceImageMemoryRequirements, vkGetDeviceImageMemoryRequirements, vkGetDeviceImageMemoryRequirementsKHR);
    LD(vkBindImageMemory);
    LD2(vkBindImageMemory2, vkBindImageMemory2, vkBindImageMemory2KHR);
    LD(vkGetImageSubresourceLayout); LD(vkCreateImageView); LD(vkDestroyImageView);
    LD(vkCreateSampler); LD(vkDestroySampler);
    LD(vkCreateShaderModule); LD(vkDestroyShaderModule);
    LD(vkCreateDescriptorSetLayout); LD(vkDestroyDescriptorSetLayout); LD(vkGetDescriptorSetLayoutSupport);
    LD(vkCreatePipelineLayout); LD(vkDestroyPipelineLayout);
    LD(vkCreateDescriptorPool); LD(vkDestroyDescriptorPool); LD(vkResetDescriptorPool);
    LD(vkAllocateDescriptorSets); LD(vkFreeDescriptorSets); LD(vkUpdateDescriptorSets);
    LD2(vkCreateDescriptorUpdateTemplate, vkCreateDescriptorUpdateTemplate, vkCreateDescriptorUpdateTemplateKHR);
    LD2(vkDestroyDescriptorUpdateTemplate, vkDestroyDescriptorUpdateTemplate, vkDestroyDescriptorUpdateTemplateKHR);
    LD2(vkUpdateDescriptorSetWithTemplate, vkUpdateDescriptorSetWithTemplate, vkUpdateDescriptorSetWithTemplateKHR);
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
    LD(vkGetFenceFdKHR);
    /* Command buffer recording */
    LD(vkCmdBeginRenderPass);
    LD2(vkCmdBeginRenderPass2KHR, vkCmdBeginRenderPass2, vkCmdBeginRenderPass2KHR);
    LD(vkCmdNextSubpass);
    LD2(vkCmdNextSubpass2KHR, vkCmdNextSubpass2, vkCmdNextSubpass2KHR);
    LD(vkCmdEndRenderPass);
    LD2(vkCmdEndRenderPass2KHR, vkCmdEndRenderPass2, vkCmdEndRenderPass2KHR);
    LD2(vkCmdBeginRenderingKHR, vkCmdBeginRendering, vkCmdBeginRenderingKHR);
    LD2(vkCmdEndRenderingKHR, vkCmdEndRendering, vkCmdEndRenderingKHR);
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
    LD(vkCmdCopyBuffer);
    LD2(vkCmdCopyBuffer2KHR, vkCmdCopyBuffer2, vkCmdCopyBuffer2KHR);
    LD(vkCmdCopyImage);
    LD2(vkCmdCopyImage2KHR, vkCmdCopyImage2, vkCmdCopyImage2KHR);
    LD(vkCmdBlitImage);
    LD2(vkCmdBlitImage2KHR, vkCmdBlitImage2, vkCmdBlitImage2KHR);
    LD(vkCmdCopyBufferToImage);
    LD2(vkCmdCopyBufferToImage2KHR, vkCmdCopyBufferToImage2, vkCmdCopyBufferToImage2KHR);
    LD(vkCmdCopyImageToBuffer);
    LD2(vkCmdCopyImageToBuffer2KHR, vkCmdCopyImageToBuffer2, vkCmdCopyImageToBuffer2KHR);
    LD(vkCmdResolveImage);
    LD2(vkCmdResolveImage2KHR, vkCmdResolveImage2, vkCmdResolveImage2KHR);
    LD(vkCmdClearColorImage); LD(vkCmdClearDepthStencilImage); LD(vkCmdClearAttachments);
    LD(vkCmdFillBuffer); LD(vkCmdUpdateBuffer);
    LD(vkCmdPipelineBarrier);
    LD2(vkCmdPipelineBarrier2KHR, vkCmdPipelineBarrier2, vkCmdPipelineBarrier2KHR);
    LD(vkCmdSetEvent);
    LD2(vkCmdSetEvent2KHR, vkCmdSetEvent2, vkCmdSetEvent2KHR);
    LD(vkCmdResetEvent);
    LD2(vkCmdResetEvent2KHR, vkCmdResetEvent2, vkCmdResetEvent2KHR);
    LD(vkCmdWaitEvents);
    LD2(vkCmdWaitEvents2KHR, vkCmdWaitEvents2, vkCmdWaitEvents2KHR);
    LD(vkCmdBeginQuery); LD(vkCmdEndQuery); LD(vkCmdResetQueryPool);
    LD(vkCmdWriteTimestamp);
    LD2(vkCmdWriteTimestamp2KHR, vkCmdWriteTimestamp2, vkCmdWriteTimestamp2KHR);
    LD(vkCmdCopyQueryPoolResults); LD(vkCmdExecuteCommands);
    LD(vkCmdBindTransformFeedbackBuffersEXT); LD(vkCmdBeginTransformFeedbackEXT);
    LD(vkCmdEndTransformFeedbackEXT); LD(vkCmdBeginQueryIndexedEXT);
    LD(vkCmdEndQueryIndexedEXT); LD(vkCmdDrawIndirectByteCountEXT);
#undef LD
#undef LD2
}

/* Only non-dynamic uniform descriptors have a complete offset at write
 * time. VK_WHOLE_SIZE is relative to the buffer, not the memory allocation. */
static VkDeviceSize host_uniform_window(VkDeviceSize size, VkDeviceSize offset,
        VkDeviceSize range, VkDeviceSize alignment, uint32_t limit) {
    if (!alignment || offset % alignment || offset >= size) return 0;
    VkDeviceSize left = size - offset;
    if (range == VK_WHOLE_SIZE) range = left;
    return range <= left && range <= limit ? range : 0;
}

/* Compare push vs pooled descriptors without reading any application data.
 * The session lock protects the typed handle and the per-device log cap. */
static bool host_check_uniform(HostSession *s, HostDevice *hd, VkDescriptorType type,
        uint64_t set, uint32_t binding, uint64_t buf, VkDeviceSize off, VkDeviceSize range) {
    if (!g_isolated_diagnostics || !hd->trace_sync || type != VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER ||
        !buf) return true;
    void *size_tag = NULL;
    if (!uml_vk_ht_lookup_owned(&s->ht, buf, UML_VK_HT_BUFFER, hd->id, NULL, &size_tag)) return false;
    VkDeviceSize size = (uintptr_t)size_tag;
    VkDeviceSize bytes = host_uniform_window(size, off, range, hd->uniform_alignment, hd->max_uniform_range);
    if (hd->uniform_receipts < 256u) {
        hd->uniform_receipts++;
        fprintf(stderr, "[uml-vk-host] uniform_write dev=%llu@g%u set=%llu binding=%u buf=%llu "
                "size=%llu offset=%llu bytes=%llu alignment=%llu limit=%u\n",
                (unsigned long long)hd->id, hd->trace_generation, (unsigned long long)set, binding,
                (unsigned long long)buf, (unsigned long long)size, (unsigned long long)off,
                (unsigned long long)bytes, (unsigned long long)hd->uniform_alignment, hd->max_uniform_range);
    }
    return bytes != 0;
}

#include "uml_vk_host_cmd.inc"

/* -------------------------------------------------------------------------
 * Hardened hostfs bulk transfer helpers (O_NOFOLLOW | O_EXCL + atomic rename)
 * ------------------------------------------------------------------------- */
static bool hostfs_valid_filename(const char *name) {
    if (!name || strncmp(name, "xfer_", 5) != 0) return false;
    size_t len = strlen(name);
    if (len < 6u || len > 64u) return false;
    for (size_t i = 0u; i < len; ++i) {
        char c = name[i];
        bool ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
                  (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-';
        if (!ok) return false;
        if (c == '.' && i + 1u < len && name[i + 1u] == '.') return false;
    }
    return true;
}

static bool hostfs_write_file_atomic(const char *dir, const char *filename,
                                     const void *data, size_t len) {
    if (!dir || dir[0] == '\0' || !hostfs_valid_filename(filename)) return false;
    char tmp_path[640];
    char final_path[640];
    int n1 = snprintf(tmp_path, sizeof(tmp_path), "%s/%s.tmp", dir, filename);
    int n2 = snprintf(final_path, sizeof(final_path), "%s/%s", dir, filename);
    if (n1 <= 0 || (size_t)n1 >= sizeof(tmp_path) || n2 <= 0 || (size_t)n2 >= sizeof(final_path)) {
        return false;
    }
    unlink(tmp_path);
    int fd = open(tmp_path, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW, 0600);
    if (fd < 0) return false;
    const uint8_t *p = (const uint8_t *)data;
    size_t off = 0u;
    while (off < len) {
        ssize_t w = write(fd, p + off, len - off);
        if (w < 0) {
            if (errno == EINTR) continue;
            close(fd);
            unlink(tmp_path);
            return false;
        }
        off += (size_t)w;
    }
    if (close(fd) != 0) {
        unlink(tmp_path);
        return false;
    }
    if (rename(tmp_path, final_path) != 0) {
        unlink(tmp_path);
        return false;
    }
    return true;
}

static bool hostfs_read_file_strict(const char *dir, const char *filename,
                                    void *dst, size_t len) {
    if (!dir || dir[0] == '\0' || !hostfs_valid_filename(filename)) return false;
    char path[640];
    int n = snprintf(path, sizeof(path), "%s/%s", dir, filename);
    if (n <= 0 || (size_t)n >= sizeof(path)) return false;

    int fd = open(path, O_RDONLY | O_NOFOLLOW);
    if (fd < 0) return false;
    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
        close(fd);
        return false;
    }
    uint8_t *p = (uint8_t *)dst;
    size_t off = 0u;
    while (off < len) {
        ssize_t rd = read(fd, p + off, len - off);
        if (rd < 0) {
            if (errno == EINTR) continue;
            close(fd);
            return false;
        }
        if (rd == 0) {
            close(fd);
            return false;
        }
        off += (size_t)rd;
    }
    close(fd);
    unlink(path);
    return true;
}

static void hostfs_cleanup_xfer_files(const char *dir) {
    if (!dir || dir[0] == '\0') return;
    DIR *d = opendir(dir);
    if (!d) return;
    struct dirent *ent;
    while ((ent = readdir(d)) != NULL) {
        if (strncmp(ent->d_name, "xfer_", 5) != 0) continue;
        if (!hostfs_valid_filename(ent->d_name)) continue;
        char full[640];
        int n = snprintf(full, sizeof(full), "%s/%s", dir, ent->d_name);
        if (n > 0 && (size_t)n < sizeof(full)) {
            unlink(full);
        }
    }
    closedir(d);
}

/* -------------------------------------------------------------------------
 * Per-device child handle destruction (called with s->lock held)
 * ------------------------------------------------------------------------- */
typedef struct {
    HostSession    *s;
    HostDevice     *hd;
    UmlVkHandleType target_type;
} DeviceChildDestroyCtx;

static void destroy_child_pass_cb(uint64_t id, UmlVkHandleType type,
                                  uint64_t native_handle, void *aux_ptr,
                                  void *user_ctx) {
    DeviceChildDestroyCtx *ctx = (DeviceChildDestroyCtx *)user_ctx;
    if (type != ctx->target_type) return;
    HostDevice *hd = ctx->hd;
    HostDevFns *fn = &hd->fn;

    switch (type) {
    case UML_VK_HT_FRAMEBUFFER:
        if (fn->vkDestroyFramebuffer && native_handle) fn->vkDestroyFramebuffer(hd->dev, (VkFramebuffer)native_handle, NULL);
        break;
    case UML_VK_HT_PIPELINE:
        if (fn->vkDestroyPipeline && native_handle) fn->vkDestroyPipeline(hd->dev, (VkPipeline)native_handle, NULL);
        break;
    case UML_VK_HT_PIPELINE_LAYOUT:
        if (fn->vkDestroyPipelineLayout && native_handle) fn->vkDestroyPipelineLayout(hd->dev, (VkPipelineLayout)native_handle, NULL);
        break;
    case UML_VK_HT_DESCRIPTOR_UPDATE_TEMPLATE:
        if (fn->vkDestroyDescriptorUpdateTemplate && native_handle) {
            fn->vkDestroyDescriptorUpdateTemplate(hd->dev, (VkDescriptorUpdateTemplate)native_handle, NULL);
        }
        if (aux_ptr) {
            HostUpdateTemplate *ut = (HostUpdateTemplate *)aux_ptr;
            free(ut->entries);
            free(ut);
        }
        break;
    case UML_VK_HT_DESCRIPTOR_SET:
        /* Implicitly freed when parent descriptor pool is destroyed */
        break;
    case UML_VK_HT_DESCRIPTOR_POOL:
        if (fn->vkDestroyDescriptorPool && native_handle) fn->vkDestroyDescriptorPool(hd->dev, (VkDescriptorPool)native_handle, NULL);
        break;
    case UML_VK_HT_DESCRIPTOR_SET_LAYOUT:
        if (fn->vkDestroyDescriptorSetLayout && native_handle) fn->vkDestroyDescriptorSetLayout(hd->dev, (VkDescriptorSetLayout)native_handle, NULL);
        break;
    case UML_VK_HT_RENDER_PASS:
        if (fn->vkDestroyRenderPass && native_handle) fn->vkDestroyRenderPass(hd->dev, (VkRenderPass)native_handle, NULL);
        break;
    case UML_VK_HT_IMAGE_VIEW:
        if (fn->vkDestroyImageView && native_handle) fn->vkDestroyImageView(hd->dev, (VkImageView)native_handle, NULL);
        break;
    case UML_VK_HT_BUFFER_VIEW:
        if (fn->vkDestroyBufferView && native_handle) fn->vkDestroyBufferView(hd->dev, (VkBufferView)native_handle, NULL);
        break;
    case UML_VK_HT_IMAGE:
        free(aux_ptr);
        if (fn->vkDestroyImage && native_handle) fn->vkDestroyImage(hd->dev, (VkImage)native_handle, NULL);
        break;
    case UML_VK_HT_BUFFER:
        if (fn->vkDestroyBuffer && native_handle) fn->vkDestroyBuffer(hd->dev, (VkBuffer)native_handle, NULL);
        break;
    case UML_VK_HT_SAMPLER:
        if (fn->vkDestroySampler && native_handle) fn->vkDestroySampler(hd->dev, (VkSampler)native_handle, NULL);
        break;
    case UML_VK_HT_SHADER_MODULE:
        if (fn->vkDestroyShaderModule && native_handle) fn->vkDestroyShaderModule(hd->dev, (VkShaderModule)native_handle, NULL);
        break;
    case UML_VK_HT_PIPELINE_CACHE:
        if (fn->vkDestroyPipelineCache && native_handle) fn->vkDestroyPipelineCache(hd->dev, (VkPipelineCache)native_handle, NULL);
        break;
    case UML_VK_HT_COMMAND_BUFFER:
        /* Implicitly freed when parent command pool is destroyed */
        break;
    case UML_VK_HT_COMMAND_POOL:
        if (fn->vkDestroyCommandPool && native_handle) fn->vkDestroyCommandPool(hd->dev, (VkCommandPool)native_handle, NULL);
        break;
    case UML_VK_HT_FENCE:
        if (fn->vkDestroyFence && native_handle) fn->vkDestroyFence(hd->dev, (VkFence)native_handle, NULL);
        break;
    case UML_VK_HT_SEMAPHORE:
        if (fn->vkDestroySemaphore && native_handle) fn->vkDestroySemaphore(hd->dev, (VkSemaphore)native_handle, NULL);
        break;
    case UML_VK_HT_EVENT:
        if (fn->vkDestroyEvent && native_handle) fn->vkDestroyEvent(hd->dev, (VkEvent)native_handle, NULL);
        break;
    case UML_VK_HT_QUERY_POOL:
        if (fn->vkDestroyQueryPool && native_handle) fn->vkDestroyQueryPool(hd->dev, (VkQueryPool)native_handle, NULL);
        break;
    case UML_VK_HT_QUEUE:
        if (aux_ptr) {
            HostQueue *hq = (HostQueue *)aux_ptr;
            pthread_mutex_destroy(&hq->queue_lock);
            free(hq);
        }
        break;
    case UML_VK_HT_DEVICE_MEMORY:
        if (aux_ptr) {
            HostMem *hm = (HostMem *)aux_ptr;
            if (hm->mapped && fn->vkUnmapMemory) fn->vkUnmapMemory(hd->dev, hm->mem);
            if (fn->vkFreeMemory) fn->vkFreeMemory(hd->dev, hm->mem, NULL);
            uml_vk_quota_free(&g_quota, hm->size);
            free(hm);
        }
        break;
    default:
        break;
    }
    session_ht_remove(ctx->s, id, type, NULL, NULL);
}

#include "uml_vk_host_composite.inc"

typedef struct HostWaitIdleCtx {
    pthread_mutex_t      lock;
    pthread_cond_t       cond;
    VkDevice             dev;
    PFN_vkDeviceWaitIdle fn;
    VkResult             result;
    bool                 done;
    bool                 caller_abandoned;
} HostWaitIdleCtx;

static void *host_wait_idle_thread(void *arg) {
    HostWaitIdleCtx *ctx = (HostWaitIdleCtx *)arg;
    VkResult vr = ctx->fn(ctx->dev);
    pthread_mutex_lock(&ctx->lock);
    ctx->result = vr;
    ctx->done = true;
    bool abandon = ctx->caller_abandoned;
    pthread_cond_signal(&ctx->cond);
    pthread_mutex_unlock(&ctx->lock);
    if (abandon) {
        pthread_cond_destroy(&ctx->cond);
        pthread_mutex_destroy(&ctx->lock);
        free(ctx);
    }
    return NULL;
}

static bool host_device_wait_idle_bounded(VkDevice dev, PFN_vkDeviceWaitIdle fn,
                                          uint32_t timeout_ms, VkResult *out_vr) {
    if (out_vr) *out_vr = VK_SUCCESS;
    if (!fn) return true;
    HostWaitIdleCtx *ctx = (HostWaitIdleCtx *)calloc(1u, sizeof(*ctx));
    if (!ctx) {
        if (out_vr) *out_vr = VK_ERROR_OUT_OF_HOST_MEMORY;
        return false;
    }
    pthread_mutex_init(&ctx->lock, NULL);
    host_init_monotonic_cond(&ctx->cond);
    ctx->dev = dev;
    ctx->fn = fn;
    ctx->result = VK_ERROR_DEVICE_LOST;

    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    pthread_t tid;
    int rc = pthread_create(&tid, &attr, host_wait_idle_thread, ctx);
    pthread_attr_destroy(&attr);
    if (rc != 0) {
        pthread_cond_destroy(&ctx->cond);
        pthread_mutex_destroy(&ctx->lock);
        free(ctx);
        if (out_vr) *out_vr = VK_ERROR_DEVICE_LOST;
        return false;
    }

    struct timespec dl = host_monotonic_deadline_ms(timeout_ms ? timeout_ms : HOST_DESTROY_TIMEOUT_DEFAULT_MS);
    bool completed = false;
    VkResult vr = VK_ERROR_DEVICE_LOST;
    pthread_mutex_lock(&ctx->lock);
    while (!ctx->done) {
        int wrc = pthread_cond_timedwait(&ctx->cond, &ctx->lock, &dl);
        if (wrc == ETIMEDOUT) break;
    }
    completed = ctx->done;
    if (completed) {
        vr = ctx->result;
        pthread_mutex_unlock(&ctx->lock);
        pthread_cond_destroy(&ctx->cond);
        pthread_mutex_destroy(&ctx->lock);
        free(ctx);
    } else {
        ctx->caller_abandoned = true;
        pthread_mutex_unlock(&ctx->lock);
    }
    if (out_vr) *out_vr = vr;
    return completed;
}

static void host_quarantine_device_locked(HostSession *s, HostDevice *hd, const char *reason,
                                          uint32_t timeout_ms) {
    hd->quarantined = true;
    atomic_store(&g_quarantine_seen, true);
    fprintf(stderr,
            "[uml-vk-host] destroy_device_quarantine dev=%llu reason=%s timeout_ms=%u in_flight=%u\n",
            (unsigned long long)hd->id, reason ? reason : "timeout", timeout_ms, hd->in_flight_ops);
    session_ht_remove(s, hd->id, UML_VK_HT_DEVICE, NULL, NULL);
    HostDevice **pp = &s->devs;
    while (*pp) {
        if (*pp == hd) {
            *pp = hd->next;
            break;
        }
        pp = &(*pp)->next;
    }
    hd->next = s->quarantined_devs;
    s->quarantined_devs = hd;
}

static VkResult destroy_host_device_locked(HostSession *s, HostDevice *hd) {
    if (!hd) return VK_SUCCESS;
    hd->destroying = true;
    uint32_t drain_ms = hd->destroy_drain_timeout_ms
                            ? hd->destroy_drain_timeout_ms
                            : host_destroy_timeout_ms_env();
    uint32_t wait_idle_ms = hd->destroy_wait_idle_timeout_ms
                                ? hd->destroy_wait_idle_timeout_ms
                                : host_destroy_timeout_ms_env();
    if (hd->in_flight_ops > 0u) {
        struct timespec dl = host_monotonic_deadline_ms(drain_ms);
        while (hd->in_flight_ops > 0u) {
            int wrc = pthread_cond_timedwait(&hd->drain_cond, &s->lock, &dl);
            if (wrc == ETIMEDOUT) break;
        }
        if (hd->quarantined) return VK_ERROR_DEVICE_LOST;
        if (hd->in_flight_ops > 0u) {
            /* In-flight GPU/driver op did not drain within budget: quarantine hd
             * without destroying any child handles or VkDevice underneath live work. */
            host_quarantine_device_locked(s, hd, "in_flight_drain_timeout", drain_ms);
            return VK_ERROR_DEVICE_LOST;
        }
    }

    VkResult wait_vr = VK_SUCCESS;
    if (hd->fn.vkDeviceWaitIdle) {
        VkDevice native_dev = hd->dev;
        PFN_vkDeviceWaitIdle wait_fn = hd->fn.vkDeviceWaitIdle;
        pthread_mutex_unlock(&s->lock);
        bool wait_done = host_device_wait_idle_bounded(native_dev, wait_fn, wait_idle_ms, &wait_vr);
        pthread_mutex_lock(&s->lock);
        if (!wait_done) {
            /* Vendor vkDeviceWaitIdle wedged past timeout: quarantine without destroying
             * GPU-referenced child objects or VkDevice. */
            host_quarantine_device_locked(s, hd, "wait_idle_timeout", wait_idle_ms);
            return VK_ERROR_DEVICE_LOST;
        }
        if (wait_vr != VK_SUCCESS && wait_vr != VK_ERROR_DEVICE_LOST) {
            host_quarantine_device_locked(s, hd, "wait_idle_error", wait_idle_ms);
            return VK_ERROR_DEVICE_LOST;
        }
    }

    comp_destroy_device_surfaces(&g_comp_table, hd);

    static const UmlVkHandleType DESTROY_ORDER[] = {
        UML_VK_HT_FRAMEBUFFER,
        UML_VK_HT_PIPELINE,
        UML_VK_HT_PIPELINE_LAYOUT,
        UML_VK_HT_DESCRIPTOR_UPDATE_TEMPLATE,
        UML_VK_HT_DESCRIPTOR_SET,
        UML_VK_HT_DESCRIPTOR_POOL,
        UML_VK_HT_DESCRIPTOR_SET_LAYOUT,
        UML_VK_HT_RENDER_PASS,
        UML_VK_HT_IMAGE_VIEW,
        UML_VK_HT_BUFFER_VIEW,
        UML_VK_HT_IMAGE,
        UML_VK_HT_BUFFER,
        UML_VK_HT_SAMPLER,
        UML_VK_HT_SHADER_MODULE,
        UML_VK_HT_PIPELINE_CACHE,
        UML_VK_HT_COMMAND_BUFFER,
        UML_VK_HT_COMMAND_POOL,
        UML_VK_HT_FENCE,
        UML_VK_HT_SEMAPHORE,
        UML_VK_HT_EVENT,
        UML_VK_HT_QUERY_POOL,
        UML_VK_HT_QUEUE,
        UML_VK_HT_DEVICE_MEMORY,
    };

    for (size_t i = 0u; i < sizeof(DESTROY_ORDER) / sizeof(DESTROY_ORDER[0]); ++i) {
        DeviceChildDestroyCtx ctx = { .s = s, .hd = hd, .target_type = DESTROY_ORDER[i] };
        uml_vk_ht_for_each_child(&s->ht, hd->id, destroy_child_pass_cb, &ctx);
    }

    if (hd->fn.vkDestroyDevice) {
        hd->fn.vkDestroyDevice(hd->dev, NULL);
    }
    session_ht_remove(s, hd->id, UML_VK_HT_DEVICE, NULL, NULL);

    HostDevice **pp = &s->devs;
    while (*pp) {
        if (*pp == hd) {
            *pp = hd->next;
            break;
        }
        pp = &(*pp)->next;
    }
    pthread_cond_destroy(&hd->drain_cond);
    pthread_mutex_destroy(&hd->diag_lock);
    free(hd);
    return (wait_vr == VK_SUCCESS || wait_vr == VK_ERROR_DEVICE_LOST) ? wait_vr : VK_SUCCESS;
}

static void destroy_session_locked(HostSession *s) {
    while (s->devs) {
        (void)destroy_host_device_locked(s, s->devs);
    }
    if (s->quarantined_devs) {
        uint32_t qcnt = 0u;
        for (HostDevice *q = s->quarantined_devs; q; q = q->next) qcnt++;
        fprintf(stderr, "[uml-vk-host] session_quarantined_devs count=%u\n", qcnt);
    } else if (s->inst != VK_NULL_HANDLE && s->ifn.vkDestroyInstance) {
        s->ifn.vkDestroyInstance(s->inst, NULL);
        s->inst = VK_NULL_HANDLE;
    }
    memset(&s->ifn, 0, sizeof(s->ifn));
    uint32_t leftover = uml_vk_ht_count(&s->ht);
    for (uint32_t i = 0u; i < leftover; ++i) {
        uml_vk_quota_release_handle(&g_quota);
    }
    uml_vk_ht_destroy(&s->ht);
}

/* The pre-allocation query and the actual create must describe the same image. */
static bool host_apply_linear_override(HostSession *s, HostDevice *hd, VkImageCreateInfo *ici) {
    if (hd->diag_force_linear_images &&
        ici->imageType == VK_IMAGE_TYPE_2D &&
        ici->tiling == VK_IMAGE_TILING_OPTIMAL &&
        ici->samples == VK_SAMPLE_COUNT_1_BIT &&
        !host_fmt_is_depth_stencil(ici->format) &&
        (ici->usage & (VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT |
                      VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT)) != 0u &&
        (ici->usage & VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT) == 0u &&
        s->ifn.vkGetPhysicalDeviceImageFormatProperties) {
        VkImageFormatProperties ifp;
        memset(&ifp, 0, sizeof(ifp));
        if (s->ifn.vkGetPhysicalDeviceImageFormatProperties(
                hd->phys, ici->format, ici->imageType, VK_IMAGE_TILING_LINEAR,
                ici->usage, ici->flags, &ifp) == VK_SUCCESS &&
            ici->extent.width <= ifp.maxExtent.width &&
            ici->extent.height <= ifp.maxExtent.height &&
            ici->extent.depth <= ifp.maxExtent.depth &&
            ici->mipLevels <= ifp.maxMipLevels &&
            ici->arrayLayers <= ifp.maxArrayLayers &&
            (ifp.sampleCounts & ici->samples) != 0u) {
            ici->tiling = VK_IMAGE_TILING_LINEAR;
            return true;
        }
    }
    return false;
}

/* -------------------------------------------------------------------------
 * RPC handler (called with s->lock HELD; temporarily releases s->lock
 * around blocking waits and queue submissions!)
 * ------------------------------------------------------------------------- */
static VkResult handle_rpc_ex(HostSession *s, uint32_t opcode, uint32_t req_flags,
                              const uint8_t *req_data, size_t req_len,
                              RemBuf *resp, uint32_t *resp_flags, uint32_t *retired_mask_out) {
    RemReader r;
    rr_init(&r, req_data, req_len);
    *resp_flags = 0u;
    if (retired_mask_out) *retired_mask_out = 0u;
    if (s->quarantined_devs) return VK_ERROR_DEVICE_LOST;
    const bool clip_wire = s->supports_depth_clip && (req_flags & VKREM_FLAG_PIPELINE_DEPTH_CLIP);

    switch (opcode) {
    case OP_BATCH_RPC: {
        if (req_len > VKREM_MAX_BATCH_BYTES) return VK_ERROR_OUT_OF_HOST_MEMORY;
        uint32_t count = rr_u32(&r);
        if (r.err || count > VKREM_MAX_BATCH_OPS) return VK_ERROR_OUT_OF_HOST_MEMORY;
        size_t resp_base = resp->len;
        int32_t first_failed_index = -1;
        uint32_t executed_count = 0u;
        VkResult first_failed_vr = VK_SUCCESS;
        uint32_t total_retired = 0u;
        rb_i32(resp, first_failed_index);
        rb_u32(resp, executed_count);
        if (resp->oom) return VK_ERROR_OUT_OF_HOST_MEMORY;

        RemBuf sub_resp;
        rb_init(&sub_resp, 256u);
        if (sub_resp.oom) return VK_ERROR_OUT_OF_HOST_MEMORY;

        for (uint32_t i = 0u; i < count; ++i) {
            uint32_t sub_op = rr_u32(&r);
            uint32_t sub_flags = rr_u32(&r);
            uint32_t sub_len = rr_u32(&r);
            const uint8_t *sub_data = rr_view(&r, sub_len);
            if (r.err || (!sub_data && sub_len > 0u)) {
                first_failed_index = (int32_t)i;
                first_failed_vr = VK_ERROR_UNKNOWN;
                break;
            }
            if (sub_op == OP_BATCH_RPC) {
                first_failed_index = (int32_t)i;
                first_failed_vr = VK_ERROR_FEATURE_NOT_PRESENT;
                rb_i32(resp, (int32_t)first_failed_vr);
                rb_u32(resp, 0u);
                rb_u32(resp, 0u);
                executed_count++;
                break;
            }
            rb_reset(&sub_resp);
            uint32_t sub_rflags = 0u;
            uint32_t sub_retired = 0u;
            VkResult sub_vr = handle_rpc_ex(s, sub_op, sub_flags, sub_data, sub_len,
                                            &sub_resp, &sub_rflags, &sub_retired);
            total_retired |= sub_retired;
            if (sub_resp.oom || resp->len + 12u + sub_resp.len > VKREM_MAX_PAYLOAD_BYTES) {
                first_failed_index = (int32_t)i;
                first_failed_vr = VK_ERROR_OUT_OF_HOST_MEMORY;
                break;
            }
            rb_i32(resp, (int32_t)sub_vr);
            rb_u32(resp, sub_rflags);
            rb_u32(resp, (uint32_t)sub_resp.len);
            if (sub_resp.len > 0u) rb_write(resp, sub_resp.data, sub_resp.len);
            executed_count++;
            if (sub_vr != VK_SUCCESS) {
                first_failed_index = (int32_t)i;
                first_failed_vr = sub_vr;
                break;
            }
        }
        rb_free(&sub_resp);
        if (resp->oom) return VK_ERROR_OUT_OF_HOST_MEMORY;
        memcpy(resp->data + resp_base, &first_failed_index, sizeof(first_failed_index));
        memcpy(resp->data + resp_base + sizeof(first_failed_index), &executed_count, sizeof(executed_count));
        if (retired_mask_out) *retired_mask_out = total_retired;
        return (first_failed_index == -1) ? VK_SUCCESS : first_failed_vr;
    }
    case OP_COMPOSITOR_SURFACE_CTRL:
        return comp_handle_surface_ctrl(s, &r, resp);
    case OP_QUEUE_PRESENT_COMPOSITE:
        return comp_handle_queue_present(s, &r, resp, resp_flags, retired_mask_out);
    case OP_ENUMERATE_INSTANCE_VERSION: {
        uint32_t ver = VK_API_VERSION_1_0;
        if (g_vkEnumerateInstanceVersion) (void)g_vkEnumerateInstanceVersion(&ver);
        rb_u32(resp, ver);
        return VK_SUCCESS;
    }
    case OP_CREATE_INSTANCE: {
        if (s->inst != VK_NULL_HANDLE) {
            return VK_ERROR_INITIALIZATION_FAILED;
        }
        uint32_t api_ver = rr_u32(&r);
        uint32_t ext_cnt = rr_u32(&r);
        if (r.err || ext_cnt > VKREM_MAX_EXTENSIONS) return VK_ERROR_OUT_OF_HOST_MEMORY;
        const char **exts = NULL;
        char **ext_strs = NULL;
        uint32_t kept = 0u;
        if (ext_cnt > 0u) {
            exts = (const char **)calloc(ext_cnt, sizeof(char *));
            ext_strs = (char **)calloc(ext_cnt, sizeof(char *));
            if (!exts || !ext_strs) {
                free(exts);
                free(ext_strs);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            for (uint32_t i = 0u; i < ext_cnt; ++i) {
                ext_strs[i] = rr_str_dup(&r);
                if (ext_strs[i] && vkrem_is_instance_ext_allowed(ext_strs[i])) {
                    exts[kept++] = ext_strs[i];
                }
            }
        }
        VkResult vr = VK_ERROR_UNKNOWN;
        if (!r.err && g_vkCreateInstance) {
            VkApplicationInfo app = {
                .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
                .pApplicationName = "OrchestellaVulkanHost",
                .applicationVersion = VK_MAKE_VERSION(2, 0, 0),
                .pEngineName = "OrchestellaRemoting",
                .engineVersion = VK_MAKE_VERSION(2, 0, 0),
                .apiVersion = api_ver ? api_ver : VK_API_VERSION_1_1,
            };
            VkInstanceCreateInfo ici = {
                .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
                .pApplicationInfo = &app,
                .enabledExtensionCount = kept,
                .ppEnabledExtensionNames = kept ? exts : NULL,
            };
            VkInstance inst = VK_NULL_HANDLE;
            vr = g_vkCreateInstance(&ici, NULL, &inst);
            if (vr == VK_SUCCESS) {
                uint64_t id = session_ht_insert(s, UML_VK_HT_INSTANCE, 0u, (uint64_t)(uintptr_t)inst, NULL);
                if (id == 0u) {
                    PFN_vkDestroyInstance fn_di =
                        (PFN_vkDestroyInstance)g_vkGetInstanceProcAddr(inst, "vkDestroyInstance");
                    if (fn_di) fn_di(inst, NULL);
                    vr = VK_ERROR_OUT_OF_HOST_MEMORY;
                } else {
                    s->inst = inst;
                    load_inst_fns(inst, &s->ifn);
                    rb_u64(resp, id);
                }
            }
        }
        if (ext_strs) {
            for (uint32_t i = 0u; i < ext_cnt; ++i) free(ext_strs[i]);
            free(ext_strs);
        }
        free(exts);
        return vr;
    }
    case OP_DESTROY_INSTANCE: {
        uint64_t id = rr_u64(&r);
        uint64_t raw = 0u;
        if (session_ht_remove(s, id, UML_VK_HT_INSTANCE, &raw, NULL)) {
            while (s->devs) {
                destroy_host_device_locked(s, s->devs);
            }
            if (s->quarantined_devs) return VK_ERROR_DEVICE_LOST;
            /* Evict physical device handles parented by this instance */
            session_ht_evict_by_pool(s, id, id);
            VkInstance inst = (VkInstance)(uintptr_t)raw;
            if (inst && s->ifn.vkDestroyInstance) {
                s->ifn.vkDestroyInstance(inst, NULL);
                if (s->inst == inst) {
                    s->inst = VK_NULL_HANDLE;
                    memset(&s->ifn, 0, sizeof(s->ifn));
                }
            }
        }
        return VK_SUCCESS;
    }
    case OP_ENUMERATE_PHYSICAL_DEVICES: {
        uint64_t inst_id = rr_u64(&r);
        uint64_t inst_raw = 0u;
        if (!uml_vk_ht_lookup(&s->ht, inst_id, UML_VK_HT_INSTANCE, &inst_raw, NULL) ||
            !s->ifn.vkEnumeratePhysicalDevices) {
            return VK_ERROR_INITIALIZATION_FAILED;
        }
        VkInstance inst = (VkInstance)(uintptr_t)inst_raw;
        uint32_t cnt = 0u;
        VkResult vr = s->ifn.vkEnumeratePhysicalDevices(inst, &cnt, NULL);
        if (vr != VK_SUCCESS) return vr;
        if (cnt > 16u) cnt = 16u;
        VkPhysicalDevice pds[16];
        memset(pds, 0, sizeof(pds));
        vr = s->ifn.vkEnumeratePhysicalDevices(inst, &cnt, pds);
        if (vr != VK_SUCCESS && vr != VK_INCOMPLETE) return vr;
        size_t resp_mark = resp->len;
        uint64_t ids[16];
        uint32_t inserted = 0u;
        rb_u32(resp, cnt);
        for (uint32_t i = 0u; i < cnt; ++i) {
            uint64_t pd_id = session_ht_insert_pooled(s, UML_VK_HT_PHYSICAL_DEVICE, inst_id, inst_id,
                                                      (uint64_t)(uintptr_t)pds[i], NULL);
            if (pd_id == 0u) {
                for (uint32_t k = 0u; k < inserted; ++k) {
                    session_ht_remove(s, ids[k], UML_VK_HT_PHYSICAL_DEVICE, NULL, NULL);
                }
                resp->len = resp_mark;
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            ids[inserted++] = pd_id;
            rb_u64(resp, pd_id);
        }
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_PROPERTIES: {
        uint64_t pd_raw = 0u;
        if (!uml_vk_ht_lookup(&s->ht, rr_u64(&r), UML_VK_HT_PHYSICAL_DEVICE, &pd_raw, NULL) ||
            !s->ifn.vkGetPhysicalDeviceProperties) {
            return VK_ERROR_INITIALIZATION_FAILED;
        }
        VkPhysicalDeviceProperties props;
        memset(&props, 0, sizeof(props));
        s->ifn.vkGetPhysicalDeviceProperties((VkPhysicalDevice)(uintptr_t)pd_raw, &props);
        sanitize_phys_props(&props);
        rb_write(resp, &props, sizeof(props));
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_PROPERTIES2: {
        uint64_t pd_raw = 0u;
        if (!uml_vk_ht_lookup(&s->ht, rr_u64(&r), UML_VK_HT_PHYSICAL_DEVICE, &pd_raw, NULL) ||
            !s->ifn.vkGetPhysicalDeviceProperties) {
            return VK_ERROR_INITIALIZATION_FAILED;
        }
        VkPhysicalDevice pd = (VkPhysicalDevice)(uintptr_t)pd_raw;
        uint32_t pnext_cnt = rr_u32(&r);
        if (r.err || pnext_cnt > VKREM_MAX_PNEXT_NODES) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkPhysicalDeviceProperties2 p2 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2 };
        void *nodes[VKREM_MAX_PNEXT_NODES];
        size_t sizes[VKREM_MAX_PNEXT_NODES];
        VkStructureType types[VKREM_MAX_PNEXT_NODES];
        uint32_t built = 0u;
        VkBaseOutStructure *tail = (VkBaseOutStructure *)&p2;
        for (uint32_t i = 0u; i < pnext_cnt; ++i) {
            VkStructureType st = (VkStructureType)rr_u32(&r);
            size_t sz = vkrem_property_struct_size(st);
            if (sz > 0u) {
                void *mem = calloc(1u, sz);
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
        for (uint32_t i = 0u; i < built; ++i) {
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
        uint64_t pd_raw = 0u;
        if (!uml_vk_ht_lookup(&s->ht, rr_u64(&r), UML_VK_HT_PHYSICAL_DEVICE, &pd_raw, NULL) ||
            !s->ifn.vkGetPhysicalDeviceFeatures) {
            return VK_ERROR_INITIALIZATION_FAILED;
        }
        VkPhysicalDeviceFeatures f;
        memset(&f, 0, sizeof(f));
        s->ifn.vkGetPhysicalDeviceFeatures((VkPhysicalDevice)(uintptr_t)pd_raw, &f);
        rb_write(resp, &f, sizeof(f));
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_FEATURES2: {
        uint64_t pd_raw = 0u;
        if (!uml_vk_ht_lookup(&s->ht, rr_u64(&r), UML_VK_HT_PHYSICAL_DEVICE, &pd_raw, NULL) ||
            !s->ifn.vkGetPhysicalDeviceFeatures) {
            return VK_ERROR_INITIALIZATION_FAILED;
        }
        VkPhysicalDevice pd = (VkPhysicalDevice)(uintptr_t)pd_raw;
        uint32_t pnext_cnt = rr_u32(&r);
        if (r.err || pnext_cnt > VKREM_MAX_PNEXT_NODES) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkPhysicalDeviceFeatures2 f2 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2 };
        void *nodes[VKREM_MAX_PNEXT_NODES];
        size_t sizes[VKREM_MAX_PNEXT_NODES];
        VkStructureType types[VKREM_MAX_PNEXT_NODES];
        uint32_t built = 0u;
        VkBaseOutStructure *tail = (VkBaseOutStructure *)&f2;
        for (uint32_t i = 0u; i < pnext_cnt; ++i) {
            VkStructureType st = (VkStructureType)rr_u32(&r);
            size_t sz = vkrem_feature_struct_size(st);
            if (sz > 0u) {
                void *mem = calloc(1u, sz);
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
        for (uint32_t i = 0u; i < built; ++i) {
            if (!clip_wire && types[i] == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_ENABLE_FEATURES_EXT)
                ((VkPhysicalDeviceDepthClipEnableFeaturesEXT *)nodes[i])->depthClipEnable = VK_FALSE;
            if (!clip_wire && types[i] == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_CONTROL_FEATURES_EXT)
                ((VkPhysicalDeviceDepthClipControlFeaturesEXT *)nodes[i])->depthClipControl = VK_FALSE;
            if (types[i] == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTENDED_DYNAMIC_STATE_FEATURES_EXT &&
                host_legacy_zink_excludes(&s->ifn, pd, VK_EXT_EXTENDED_DYNAMIC_STATE_EXTENSION_NAME)) {
                ((VkPhysicalDeviceExtendedDynamicStateFeaturesEXT *)nodes[i])->extendedDynamicState = VK_FALSE;
            }
            ((VkBaseOutStructure *)nodes[i])->pNext = NULL;
            rb_u32(resp, (uint32_t)types[i]);
            rb_u32(resp, (uint32_t)sizes[i]);
            rb_write(resp, nodes[i], sizes[i]);
            free(nodes[i]);
        }
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_QUEUE_FAMILY_PROPERTIES:
    case OP_GET_PHYS_DEV_QUEUE_FAMILY_PROPERTIES2: {
        uint64_t pd_raw = 0u;
        if (!uml_vk_ht_lookup(&s->ht, rr_u64(&r), UML_VK_HT_PHYSICAL_DEVICE, &pd_raw, NULL) ||
            !s->ifn.vkGetPhysicalDeviceQueueFamilyProperties) {
            return VK_ERROR_INITIALIZATION_FAILED;
        }
        VkPhysicalDevice pd = (VkPhysicalDevice)(uintptr_t)pd_raw;
        uint32_t cnt = 0u;
        if (opcode == OP_GET_PHYS_DEV_QUEUE_FAMILY_PROPERTIES2 && s->ifn.vkGetPhysicalDeviceQueueFamilyProperties2) {
            s->ifn.vkGetPhysicalDeviceQueueFamilyProperties2(pd, &cnt, NULL);
            if (cnt > VKREM_MAX_QUEUE_FAMILIES) cnt = VKREM_MAX_QUEUE_FAMILIES;
            VkQueueFamilyProperties2 qps2[VKREM_MAX_QUEUE_FAMILIES];
            memset(qps2, 0, sizeof(qps2));
            for (uint32_t i = 0u; i < cnt; ++i) qps2[i].sType = VK_STRUCTURE_TYPE_QUEUE_FAMILY_PROPERTIES_2;
            if (cnt > 0u) s->ifn.vkGetPhysicalDeviceQueueFamilyProperties2(pd, &cnt, qps2);
            rb_u32(resp, cnt);
            for (uint32_t i = 0u; i < cnt; ++i) {
                rb_write(resp, &qps2[i].queueFamilyProperties, sizeof(VkQueueFamilyProperties));
            }
            return VK_SUCCESS;
        }
        s->ifn.vkGetPhysicalDeviceQueueFamilyProperties(pd, &cnt, NULL);
        if (cnt > VKREM_MAX_QUEUE_FAMILIES) cnt = VKREM_MAX_QUEUE_FAMILIES;
        VkQueueFamilyProperties qps[VKREM_MAX_QUEUE_FAMILIES];
        if (cnt > 0u) s->ifn.vkGetPhysicalDeviceQueueFamilyProperties(pd, &cnt, qps);
        rb_u32(resp, cnt);
        if (cnt > 0u) rb_write(resp, qps, (size_t)cnt * sizeof(VkQueueFamilyProperties));
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_MEMORY_PROPERTIES: {
        uint64_t pd_raw = 0u;
        if (!uml_vk_ht_lookup(&s->ht, rr_u64(&r), UML_VK_HT_PHYSICAL_DEVICE, &pd_raw, NULL) ||
            !s->ifn.vkGetPhysicalDeviceMemoryProperties) {
            return VK_ERROR_INITIALIZATION_FAILED;
        }
        VkPhysicalDeviceMemoryProperties mp;
        memset(&mp, 0, sizeof(mp));
        s->ifn.vkGetPhysicalDeviceMemoryProperties((VkPhysicalDevice)(uintptr_t)pd_raw, &mp);
        clamp_memory_properties(&mp);
        rb_write(resp, &mp, sizeof(mp));
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_MEMORY_PROPERTIES2: {
        uint64_t pd_raw = 0u;
        if (!uml_vk_ht_lookup(&s->ht, rr_u64(&r), UML_VK_HT_PHYSICAL_DEVICE, &pd_raw, NULL) ||
            !s->ifn.vkGetPhysicalDeviceMemoryProperties) {
            return VK_ERROR_INITIALIZATION_FAILED;
        }
        VkPhysicalDevice pd = (VkPhysicalDevice)(uintptr_t)pd_raw;
        uint32_t pnext_cnt = rr_u32(&r);
        if (r.err || pnext_cnt > VKREM_MAX_PNEXT_NODES) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkPhysicalDeviceMemoryProperties2 mp2 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_PROPERTIES_2 };
        void *nodes[VKREM_MAX_PNEXT_NODES];
        size_t sizes[VKREM_MAX_PNEXT_NODES];
        VkStructureType types[VKREM_MAX_PNEXT_NODES];
        uint32_t built = 0u;
        VkBaseOutStructure *tail = (VkBaseOutStructure *)&mp2;
        for (uint32_t i = 0u; i < pnext_cnt; ++i) {
            VkStructureType st = (VkStructureType)rr_u32(&r);
            size_t sz = vkrem_memory_prop_struct_size(st);
            if (sz > 0u) {
                void *mem = calloc(1u, sz);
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
        if (s->ifn.vkGetPhysicalDeviceMemoryProperties2) {
            s->ifn.vkGetPhysicalDeviceMemoryProperties2(pd, &mp2);
        } else {
            s->ifn.vkGetPhysicalDeviceMemoryProperties(pd, &mp2.memoryProperties);
        }
        clamp_memory_properties(&mp2.memoryProperties);
        rb_write(resp, &mp2.memoryProperties, sizeof(mp2.memoryProperties));
        rb_u32(resp, built);
        for (uint32_t i = 0u; i < built; ++i) {
            clamp_memory_budget_node((VkBaseOutStructure *)nodes[i], mp2.memoryProperties.memoryHeapCount);
            ((VkBaseOutStructure *)nodes[i])->pNext = NULL;
            rb_u32(resp, (uint32_t)types[i]);
            rb_u32(resp, (uint32_t)sizes[i]);
            rb_write(resp, nodes[i], sizes[i]);
            free(nodes[i]);
        }
        return VK_SUCCESS;
    }
    case OP_ENUMERATE_DEVICE_EXTENSION_PROPERTIES: {
        uint64_t pd_raw = 0u;
        if (!uml_vk_ht_lookup(&s->ht, rr_u64(&r), UML_VK_HT_PHYSICAL_DEVICE, &pd_raw, NULL) ||
            !s->ifn.vkEnumerateDeviceExtensionProperties) {
            return VK_ERROR_INITIALIZATION_FAILED;
        }
        VkPhysicalDevice pd = (VkPhysicalDevice)(uintptr_t)pd_raw;
        uint32_t cnt = 0u;
        VkResult vr = s->ifn.vkEnumerateDeviceExtensionProperties(pd, NULL, &cnt, NULL);
        if (vr != VK_SUCCESS) return vr;
        if (cnt > 2048u) cnt = 2048u;
        VkExtensionProperties *exts = cnt ? (VkExtensionProperties *)calloc(cnt, sizeof(*exts)) : NULL;
        VkExtensionProperties *filtered = cnt ? (VkExtensionProperties *)calloc(cnt, sizeof(*filtered)) : NULL;
        if (cnt && (!exts || !filtered)) {
            free(exts);
            free(filtered);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        vr = s->ifn.vkEnumerateDeviceExtensionProperties(pd, NULL, &cnt, exts);
        if (vr == VK_SUCCESS || vr == VK_INCOMPLETE) {
            uint32_t kept = 0u;
            for (uint32_t i = 0u; i < cnt; ++i) {
                if (is_supported_host_device_ext(exts[i].extensionName) &&
                    (clip_wire || !host_depth_clip_extension(exts[i].extensionName)) &&
                    !host_legacy_zink_excludes(&s->ifn, pd, exts[i].extensionName)) {
                    filtered[kept++] = exts[i];
                }
            }
            rb_u32(resp, kept);
            if (kept > 0u) rb_write(resp, filtered, (size_t)kept * sizeof(VkExtensionProperties));
        }
        free(exts);
        free(filtered);
        return vr;
    }
    case OP_GET_PHYS_DEV_FORMAT_PROPERTIES:
    case OP_GET_PHYS_DEV_FORMAT_PROPERTIES2: {
        uint64_t pd_raw = 0u;
        if (!uml_vk_ht_lookup(&s->ht, rr_u64(&r), UML_VK_HT_PHYSICAL_DEVICE, &pd_raw, NULL) ||
            !s->ifn.vkGetPhysicalDeviceFormatProperties) {
            return VK_ERROR_INITIALIZATION_FAILED;
        }
        VkPhysicalDevice pd = (VkPhysicalDevice)(uintptr_t)pd_raw;
        VkFormat fmt = (VkFormat)rr_u32(&r);
        if (r.err) return VK_ERROR_UNKNOWN;
        if (opcode == OP_GET_PHYS_DEV_FORMAT_PROPERTIES2 && s->ifn.vkGetPhysicalDeviceFormatProperties2) {
            VkFormatProperties3 fp3 = { .sType = VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_3 };
            VkFormatProperties2 fp2 = {
                .sType = VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_2,
                .pNext = &fp3,
            };
            s->ifn.vkGetPhysicalDeviceFormatProperties2(pd, fmt, &fp2);
            rb_write(resp, &fp2.formatProperties, sizeof(VkFormatProperties));
            rb_u64(resp, fp3.linearTilingFeatures);
            rb_u64(resp, fp3.optimalTilingFeatures);
            rb_u64(resp, fp3.bufferFeatures);
            return VK_SUCCESS;
        }
        VkFormatProperties fp;
        memset(&fp, 0, sizeof(fp));
        s->ifn.vkGetPhysicalDeviceFormatProperties(pd, fmt, &fp);
        rb_write(resp, &fp, sizeof(fp));
        if (opcode == OP_GET_PHYS_DEV_FORMAT_PROPERTIES2) {
            rb_u64(resp, (uint64_t)fp.linearTilingFeatures);
            rb_u64(resp, (uint64_t)fp.optimalTilingFeatures);
            rb_u64(resp, (uint64_t)fp.bufferFeatures);
        }
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_IMAGE_FORMAT_PROPERTIES:
    case OP_GET_PHYS_DEV_IMAGE_FORMAT_PROPERTIES2: {
        uint64_t pd_raw = 0u;
        if (!uml_vk_ht_lookup(&s->ht, rr_u64(&r), UML_VK_HT_PHYSICAL_DEVICE, &pd_raw, NULL) ||
            !s->ifn.vkGetPhysicalDeviceImageFormatProperties) {
            return VK_ERROR_INITIALIZATION_FAILED;
        }
        VkPhysicalDevice pd = (VkPhysicalDevice)(uintptr_t)pd_raw;
        VkFormat fmt = (VkFormat)rr_u32(&r);
        VkImageType type = (VkImageType)rr_u32(&r);
        VkImageTiling til = (VkImageTiling)rr_u32(&r);
        VkImageUsageFlags usage = rr_u32(&r);
        VkImageCreateFlags flags = rr_u32(&r);
        if (r.err) return VK_ERROR_UNKNOWN;
        if (opcode == OP_GET_PHYS_DEV_IMAGE_FORMAT_PROPERTIES2 && s->ifn.vkGetPhysicalDeviceImageFormatProperties2) {
            VkPhysicalDeviceImageFormatInfo2 info = {
                .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2,
                .format = fmt, .type = type, .tiling = til, .usage = usage, .flags = flags,
            };
            VkImageFormatProperties2 ifp2 = { .sType = VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2 };
            VkResult vr = s->ifn.vkGetPhysicalDeviceImageFormatProperties2(pd, &info, &ifp2);
            if (vr == VK_SUCCESS) rb_write(resp, &ifp2.imageFormatProperties, sizeof(VkImageFormatProperties));
            return vr;
        }
        VkImageFormatProperties ifp;
        memset(&ifp, 0, sizeof(ifp));
        VkResult vr = s->ifn.vkGetPhysicalDeviceImageFormatProperties(pd, fmt, type, til, usage, flags, &ifp);
        if (vr == VK_SUCCESS) rb_write(resp, &ifp, sizeof(ifp));
        return vr;
    }
    case OP_GET_PHYS_DEV_SPARSE_IMAGE_FORMAT_PROPERTIES: {
        uint64_t pd_raw = 0u;
        if (!uml_vk_ht_lookup(&s->ht, rr_u64(&r), UML_VK_HT_PHYSICAL_DEVICE, &pd_raw, NULL)) {
            return VK_ERROR_INITIALIZATION_FAILED;
        }
        VkPhysicalDevice pd = (VkPhysicalDevice)(uintptr_t)pd_raw;
        VkFormat fmt = (VkFormat)rr_u32(&r);
        VkImageType type = (VkImageType)rr_u32(&r);
        VkSampleCountFlagBits samples = (VkSampleCountFlagBits)rr_u32(&r);
        VkImageUsageFlags usage = rr_u32(&r);
        VkImageTiling til = (VkImageTiling)rr_u32(&r);
        uint32_t cnt = 0u;
        if (!r.err && s->ifn.vkGetPhysicalDeviceSparseImageFormatProperties) {
            s->ifn.vkGetPhysicalDeviceSparseImageFormatProperties(pd, fmt, type, samples, usage, til, &cnt, NULL);
        }
        if (cnt > 32u) cnt = 32u;
        VkSparseImageFormatProperties props[32];
        if (cnt > 0u && s->ifn.vkGetPhysicalDeviceSparseImageFormatProperties) {
            s->ifn.vkGetPhysicalDeviceSparseImageFormatProperties(pd, fmt, type, samples, usage, til, &cnt, props);
        }
        rb_u32(resp, cnt);
        if (cnt > 0u) rb_write(resp, props, (size_t)cnt * sizeof(VkSparseImageFormatProperties));
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_MULTISAMPLE_PROPERTIES: {
        uint64_t pd_raw = 0u;
        if (!uml_vk_ht_lookup(&s->ht, rr_u64(&r), UML_VK_HT_PHYSICAL_DEVICE, &pd_raw, NULL)) {
            return VK_ERROR_INITIALIZATION_FAILED;
        }
        VkSampleCountFlagBits samples = (VkSampleCountFlagBits)rr_u32(&r);
        VkMultisamplePropertiesEXT mp = { .sType = VK_STRUCTURE_TYPE_MULTISAMPLE_PROPERTIES_EXT };
        if (!r.err && s->ifn.vkGetPhysicalDeviceMultisamplePropertiesEXT) {
            s->ifn.vkGetPhysicalDeviceMultisamplePropertiesEXT((VkPhysicalDevice)(uintptr_t)pd_raw, samples, &mp);
        }
        rb_write(resp, &mp.maxSampleLocationGridSize, sizeof(VkExtent2D));
        return VK_SUCCESS;
    }
    case OP_CREATE_DEVICE: {
        uint64_t pd_raw = 0u;
        if (!uml_vk_ht_lookup(&s->ht, rr_u64(&r), UML_VK_HT_PHYSICAL_DEVICE, &pd_raw, NULL) ||
            !s->ifn.vkCreateDevice) {
            return VK_ERROR_INITIALIZATION_FAILED;
        }
        VkPhysicalDevice pd = (VkPhysicalDevice)(uintptr_t)pd_raw;
        uint32_t qcnt = rr_u32(&r);
        if (r.err || qcnt > VKREM_MAX_QUEUES) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkDeviceQueueCreateInfo qcis[VKREM_MAX_QUEUES];
        float prios[VKREM_MAX_QUEUES][VKREM_MAX_QUEUES];
        memset(qcis, 0, sizeof(qcis));
        for (uint32_t i = 0u; i < qcnt; ++i) {
            qcis[i].sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
            qcis[i].flags = rr_u32(&r);
            qcis[i].queueFamilyIndex = rr_u32(&r);
            qcis[i].queueCount = rr_u32(&r);
            if (r.err || qcis[i].queueCount > VKREM_MAX_QUEUES) return VK_ERROR_OUT_OF_HOST_MEMORY;
            if (qcis[i].queueCount > 0u) {
                rr_read(&r, prios[i], (size_t)qcis[i].queueCount * sizeof(float));
                qcis[i].pQueuePriorities = prios[i];
            }
        }
        uint32_t ecnt = rr_u32(&r);
        if (r.err || ecnt > VKREM_MAX_EXTENSIONS) return VK_ERROR_OUT_OF_HOST_MEMORY;
        char *ext_strs[VKREM_MAX_EXTENSIONS];
        const char *exts[VKREM_MAX_EXTENSIONS];
        memset(ext_strs, 0, sizeof(ext_strs));
        uint32_t kept = 0u;
        uint32_t clip_exts = 0u;
        bool clip_control = false;
        for (uint32_t i = 0u; i < ecnt; ++i) {
            ext_strs[i] = rr_str_dup(&r);
            /* A stale request must fail, never silently drop an extension
             * from the guest's explicit device creation contract. */
            uint32_t clip = host_depth_clip_extension(ext_strs[i]);
            if ((clip && (!clip_wire || !is_supported_host_device_ext(ext_strs[i]))) ||
                host_legacy_zink_excludes(&s->ifn, pd, ext_strs[i])) {
                for (uint32_t j = 0; j <= i; ++j) free(ext_strs[j]);
                return VK_ERROR_EXTENSION_NOT_PRESENT;
            }
            if (ext_strs[i] && is_supported_host_device_ext(ext_strs[i])) {
                exts[kept++] = ext_strs[i];
                clip_exts |= clip;
            }
        }
        uint32_t has_feat = rr_u32(&r);
        VkPhysicalDeviceFeatures feat;
        memset(&feat, 0, sizeof(feat));
        if (has_feat) rr_read(&r, &feat, sizeof(feat));
        uint32_t pnext_cnt = rr_u32(&r);
        if (r.err || pnext_cnt > VKREM_MAX_PNEXT_NODES) {
            for (uint32_t i = 0u; i < ecnt; ++i) free(ext_strs[i]);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        VkDeviceCreateInfo dci = {
            .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
            .queueCreateInfoCount = qcnt,
            .pQueueCreateInfos = qcnt ? qcis : NULL,
            .enabledExtensionCount = kept,
            .ppEnabledExtensionNames = kept ? exts : NULL,
            .pEnabledFeatures = has_feat ? &feat : NULL,
        };
        void *pnodes[VKREM_MAX_PNEXT_NODES];
        uint32_t built = 0u;
        VkBaseOutStructure *tail = (VkBaseOutStructure *)&dci;
        for (uint32_t i = 0u; i < pnext_cnt; ++i) {
            VkStructureType st = (VkStructureType)rr_u32(&r);
            uint32_t sz = rr_u32(&r);
            const uint8_t *raw = rr_view(&r, sz);
            size_t expect = (st == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2)
                                ? sizeof(VkPhysicalDeviceFeatures2)
                                : vkrem_feature_struct_size(st);
            if (raw && expect > 0u && sz == expect) {
                void *mem = malloc(sz);
                if (!mem) {
                    r.err = true;
                    break;
                }
                memcpy(mem, raw, sz);
                ((VkBaseOutStructure *)mem)->sType = st;
                ((VkBaseOutStructure *)mem)->pNext = NULL;
                if ((st == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTENDED_DYNAMIC_STATE_FEATURES_EXT &&
                     ((VkPhysicalDeviceExtendedDynamicStateFeaturesEXT *)mem)->extendedDynamicState &&
                     host_legacy_zink_excludes(&s->ifn, pd, VK_EXT_EXTENDED_DYNAMIC_STATE_EXTENSION_NAME)) ||
                    (st == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_ENABLE_FEATURES_EXT &&
                     ((VkPhysicalDeviceDepthClipEnableFeaturesEXT *)mem)->depthClipEnable &&
                     !(clip_exts & VKREM_CLIP_RASTER)) ||
                    (st == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_CONTROL_FEATURES_EXT &&
                     ((VkPhysicalDeviceDepthClipControlFeaturesEXT *)mem)->depthClipControl &&
                     !(clip_exts & VKREM_CLIP_VIEWPORT))) {
                    free(mem);
                    for (uint32_t j = 0; j < built; ++j) free(pnodes[j]);
                    for (uint32_t j = 0; j < ecnt; ++j) free(ext_strs[j]);
                    return VK_ERROR_FEATURE_NOT_PRESENT;
                }
                if (st == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_CONTROL_FEATURES_EXT)
                    clip_control = ((VkPhysicalDeviceDepthClipControlFeaturesEXT *)mem)->depthClipControl == VK_TRUE;
                tail->pNext = (VkBaseOutStructure *)mem;
                tail = (VkBaseOutStructure *)mem;
                pnodes[built++] = mem;
            }
        }
        bool comp_requested = (req_flags & VKREM_FLAG_HOST_COMPOSITE) != 0u;
        bool comp_ahb_ok = false, comp_fence_fd_ok = false;
        uint32_t base_kept = kept;
        if (!r.err && comp_requested) {
            pthread_mutex_lock(&g_comp_table.lock);
            bool comp_ready = g_comp_table.connected;
            pthread_mutex_unlock(&g_comp_table.lock);
            if (comp_ready && comp_probe_device_extensions(s, pd, &comp_ahb_ok, &comp_fence_fd_ok) && comp_ahb_ok) {
                uint32_t need = comp_fence_fd_ok ? 3u : 2u;
                if (kept <= VKREM_MAX_EXTENSIONS - need) {
#ifdef __ANDROID__
                    exts[kept++] = VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME;
                    exts[kept++] = VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME;
                    if (comp_fence_fd_ok) {
                        exts[kept++] = VK_KHR_EXTERNAL_FENCE_FD_EXTENSION_NAME;
                    }
                    dci.enabledExtensionCount = kept;
                    dci.ppEnabledExtensionNames = exts;
#endif
                } else {
                    comp_ahb_ok = false;
                }
            } else {
                comp_ahb_ok = false;
            }
        }
        VkDevice dev = VK_NULL_HANDLE;
        VkResult vr = r.err ? VK_ERROR_OUT_OF_HOST_MEMORY : s->ifn.vkCreateDevice(pd, &dci, NULL, &dev);
        if (comp_ahb_ok && vr != VK_SUCCESS) {
            comp_ahb_ok = false;
            comp_fence_fd_ok = false;
            dci.enabledExtensionCount = base_kept;
            dci.ppEnabledExtensionNames = base_kept ? exts : NULL;
            vr = s->ifn.vkCreateDevice(pd, &dci, NULL, &dev);
        }
        for (uint32_t i = 0u; i < built; ++i) free(pnodes[i]);
        for (uint32_t i = 0u; i < ecnt; ++i) free(ext_strs[i]);
        if (vr == VK_SUCCESS) {
            HostDevice *hd = (HostDevice *)calloc(1u, sizeof(HostDevice));
            if (!hd) {
                PFN_vkDestroyDevice fn_dd = (PFN_vkDestroyDevice)s->ifn.vkGetDeviceProcAddr(dev, "vkDestroyDevice");
                if (fn_dd) fn_dd(dev, NULL);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            hd->dev = dev;
            hd->phys = pd;
            hd->non_coherent_atom_size = 1u;
            hd->composite_enabled = comp_ahb_ok;
            hd->has_external_fence_fd = comp_fence_fd_ok;
            hd->depth_clip_extensions = clip_exts;
            hd->depth_clip_control = clip_control;
            const char *ts_env = getenv("ORCHESTELLA_VK_TRACE_SYNC");
            hd->trace_sync = (ts_env && strcmp(ts_env, "1") == 0);
            hd->push_desc_disabled = host_diag_disable_push_desc();
            hd->diag_max_draws = host_diag_max_draws_env();
            hd->diag_serialize_submit = host_diag_serialize_submit_env();
            hd->diag_force_full_barrier = host_diag_force_full_barrier_env();
            hd->diag_force_linear_images = host_diag_force_linear_images_env();
            hd->diag_force_load_clear = host_diag_force_load_clear_env();
            hd->diag_split_submit_batches = host_diag_split_submit_batches_env();
            hd->diag_barrier2_to_barrier1 = host_diag_barrier2_to_barrier1_env();
            hd->diag_skip_fs_hash = host_diag_skip_fs_hash_env();
            (void)host_diag_dump_spv_dir_env(hd->diag_dump_spv_dir);
            hd->destroy_drain_timeout_ms = host_destroy_timeout_ms_env();
            hd->destroy_wait_idle_timeout_ms = hd->destroy_drain_timeout_ms;
            pthread_mutex_init(&hd->diag_lock, NULL);
            host_init_monotonic_cond(&hd->drain_cond);
            if (s->ifn.vkGetPhysicalDeviceProperties) {
                VkPhysicalDeviceProperties props;
                memset(&props, 0, sizeof(props));
                s->ifn.vkGetPhysicalDeviceProperties(pd, &props);
                hd->uniform_alignment = props.limits.minUniformBufferOffsetAlignment;
                hd->max_uniform_range = props.limits.maxUniformBufferRange;
                if (props.limits.nonCoherentAtomSize > 0u) {
                    hd->non_coherent_atom_size = props.limits.nonCoherentAtomSize;
                }
                /* Adreno Vulkan compiler rejects split-component Fragment inputs
                 * when the preceding stage emits a packed vector at that Location.
                 * ORCHESTELLA_VK_DISABLE_SPIRV_PACK=1 is a diagnostic A/B switch. */
                const char *dsp_env = getenv("ORCHESTELLA_VK_DISABLE_SPIRV_PACK");
                bool disable_spirv_pack = (dsp_env && strcmp(dsp_env, "1") == 0);
                hd->pack_fragment_split_inputs = (!disable_spirv_pack && props.vendorID == 0x5143u);
                hd->norm_bitcast_zero = uml_vk_spirv_bitcast_zero_enabled(props.vendorID);
            }
            if (hd->trace_sync || hd->diag_serialize_submit || hd->diag_force_full_barrier ||
                hd->diag_force_linear_images || hd->diag_force_load_clear ||
                hd->diag_split_submit_batches || hd->diag_barrier2_to_barrier1 ||
                hd->diag_skip_fs_hash != 0u || hd->diag_dump_spv_dir[0] != '\0' ||
                hd->diag_max_draws > 0u || hd->push_desc_disabled ||
                (host_isolated_env("ORCHESTELLA_VK_DIAG_DISABLE_EXT") && host_isolated_env("ORCHESTELLA_VK_DIAG_DISABLE_EXT")[0] != '\0')) {
                const char *dext = host_isolated_env("ORCHESTELLA_VK_DIAG_DISABLE_EXT");
                fprintf(stderr,
                        "[uml-vk-host] dev_trace trace_sync=%u spirv_pack_enabled=%u "
                        "spirv_bitcast_zero_enabled=%u "
                        "push_desc_enabled=%u diag_max_draws=%u serialize_submit=%u "
                        "full_barrier=%u force_linear=%u force_load_clear=%u split_batches=%u "
                        "barrier2_to_1=%u disable_ext=%u skip_fs_hash=%016llx dump_spv=%u destroy_timeout_ms=%u\n",
                        hd->trace_sync ? 1u : 0u,
                        hd->pack_fragment_split_inputs ? 1u : 0u,
                        hd->norm_bitcast_zero ? 1u : 0u,
                        hd->push_desc_disabled ? 0u : 1u,
                        hd->diag_max_draws,
                        hd->diag_serialize_submit ? 1u : 0u,
                        hd->diag_force_full_barrier ? 1u : 0u,
                        hd->diag_force_linear_images ? 1u : 0u,
                        hd->diag_force_load_clear ? 1u : 0u,
                        hd->diag_split_submit_batches ? 1u : 0u,
                        hd->diag_barrier2_to_barrier1 ? 1u : 0u,
                        (dext && dext[0] != '\0') ? 1u : 0u,
                        (unsigned long long)hd->diag_skip_fs_hash,
                        hd->diag_dump_spv_dir[0] != '\0' ? 1u : 0u,
                        hd->destroy_drain_timeout_ms);
            }
            if (s->ifn.vkGetPhysicalDeviceMemoryProperties) {
                s->ifn.vkGetPhysicalDeviceMemoryProperties(pd, &hd->mem_props);
            }
            load_dev_fns(&s->ifn, dev, &hd->fn);
            hd->id = session_ht_insert(s, UML_VK_HT_DEVICE, 0u, (uint64_t)(uintptr_t)dev, hd);
            if (hd->id == 0u) {
                if (hd->fn.vkDestroyDevice) hd->fn.vkDestroyDevice(dev, NULL);
                pthread_cond_destroy(&hd->drain_cond);
                pthread_mutex_destroy(&hd->diag_lock);
                free(hd);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            hd->next = s->devs;
            s->devs = hd;
            if (hd->composite_enabled) {
                *resp_flags |= VKREM_FLAG_HOST_COMPOSITE;
            }
            *resp_flags |= (req_flags & (VKREM_FLAG_BATCH_RPC | VKREM_FLAG_ASYNC_PRESENT));
            rb_u64(resp, hd->id);
            if (g_isolated_diagnostics && hd->trace_sync && (req_flags & VKREM_FLAG_TRACE_DEVICE)) {
                hd->trace_generation = atomic_fetch_add(&g_trace_generation, 1u) + 1u;
                *resp_flags |= VKREM_FLAG_TRACE_DEVICE;
                rb_u32(resp, hd->trace_generation);
            }
        }
        return vr;
    }
    case OP_DESTROY_DEVICE: {
        uint64_t dev_id = rr_u64(&r);
        HostDevice *hd = lookup_dev(s, dev_id);
        if (hd) {
            return destroy_host_device_locked(s, hd);
        }
        return VK_SUCCESS;
    }
    case OP_GET_DEVICE_QUEUE: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint32_t qf = rr_u32(&r), qi = rr_u32(&r);
        if (r.err || !hd || !hd->fn.vkGetDeviceQueue) return VK_ERROR_DEVICE_LOST;
        VkQueue q = VK_NULL_HANDLE;
        hd->fn.vkGetDeviceQueue(hd->dev, qf, qi, &q);
        HostQueue *hq = (HostQueue *)calloc(1u, sizeof(HostQueue));
        if (!hq) return VK_ERROR_OUT_OF_HOST_MEMORY;
        pthread_mutex_init(&hq->queue_lock, NULL);
        hq->queue = q;
        hq->family = qf;
        uint64_t qid = session_ht_insert(s, UML_VK_HT_QUEUE, hd->id, (uint64_t)(uintptr_t)q, hq);
        if (qid == 0u) {
            pthread_mutex_destroy(&hq->queue_lock);
            free(hq);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        rb_u64(resp, qid);
        return VK_SUCCESS;
    }
    case OP_GET_DEVICE_QUEUE2: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint32_t flags = rr_u32(&r), qf = rr_u32(&r), qi = rr_u32(&r);
        if (r.err || !hd) return VK_ERROR_DEVICE_LOST;
        VkQueue q = VK_NULL_HANDLE;
        if (hd->fn.vkGetDeviceQueue2) {
            VkDeviceQueueInfo2 dqi = {
                .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_INFO_2,
                .flags = flags, .queueFamilyIndex = qf, .queueIndex = qi,
            };
            hd->fn.vkGetDeviceQueue2(hd->dev, &dqi, &q);
        } else if (hd->fn.vkGetDeviceQueue) {
            hd->fn.vkGetDeviceQueue(hd->dev, qf, qi, &q);
        } else {
            return VK_ERROR_DEVICE_LOST;
        }
        HostQueue *hq = (HostQueue *)calloc(1u, sizeof(HostQueue));
        if (!hq) return VK_ERROR_OUT_OF_HOST_MEMORY;
        pthread_mutex_init(&hq->queue_lock, NULL);
        hq->queue = q;
        hq->family = qf;
        uint64_t qid = session_ht_insert(s, UML_VK_HT_QUEUE, hd->id, (uint64_t)(uintptr_t)q, hq);
        if (qid == 0u) {
            pthread_mutex_destroy(&hq->queue_lock);
            free(hq);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        rb_u64(resp, qid);
        return VK_SUCCESS;
    }
    case OP_DEVICE_WAIT_IDLE: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        if (!hd || !hd->fn.vkDeviceWaitIdle) return VK_ERROR_DEVICE_LOST;
        VkDevice dev = hd->dev;
        PFN_vkDeviceWaitIdle fn = hd->fn.vkDeviceWaitIdle;
        hd->in_flight_ops++;
        pthread_mutex_unlock(&s->lock);
        VkResult vr = fn(dev);
        pthread_mutex_lock(&s->lock);
        hd->in_flight_ops--;
        if (hd->in_flight_ops == 0u && hd->destroying) pthread_cond_broadcast(&hd->drain_cond);
        return vr;
    }
    case OP_QUEUE_WAIT_IDLE: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t q_id = rr_u64(&r);
        HostQueue *hq = hd ? lookup_queue(s, hd->id, q_id) : NULL;
        if (!hd || !hq || !hq->queue || !hd->fn.vkQueueWaitIdle) return VK_ERROR_DEVICE_LOST;
        VkQueue q = hq->queue;
        PFN_vkQueueWaitIdle fn = hd->fn.vkQueueWaitIdle;
        hd->in_flight_ops++;
        pthread_mutex_unlock(&s->lock);
        pthread_mutex_lock(&hq->queue_lock);
        VkResult vr = fn(q);
        pthread_mutex_unlock(&hq->queue_lock);
        pthread_mutex_lock(&s->lock);
        hd->in_flight_ops--;
        if (hd->in_flight_ops == 0u && hd->destroying) pthread_cond_broadcast(&hd->drain_cond);
        return vr;
    }
    case OP_ALLOCATE_MEMORY: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t alloc_size = rr_u64(&r);
        uint32_t mem_type = rr_u32(&r);
        uint32_t has_ded = rr_u32(&r);
        uint64_t ded_img_id = rr_u64(&r), ded_buf_id = rr_u64(&r);
        uint32_t has_flags = rr_u32(&r);
        uint32_t alloc_flags = rr_u32(&r);
        if (r.err || !hd || !hd->fn.vkAllocateMemory) return VK_ERROR_DEVICE_LOST;

        uint64_t ded_img_raw = 0u, ded_buf_raw = 0u;
        if (has_ded) {
            if (!lookup_typed_raw(s, hd->id, ded_img_id, UML_VK_HT_IMAGE, &ded_img_raw) ||
                !lookup_typed_raw(s, hd->id, ded_buf_id, UML_VK_HT_BUFFER, &ded_buf_raw)) {
                return VK_ERROR_UNKNOWN;
            }
        }

        UmlVkQuotaStatus qs = uml_vk_quota_try_alloc(&g_quota, alloc_size);
        if (qs != UML_VK_QUOTA_OK) {
            return VK_ERROR_OUT_OF_DEVICE_MEMORY;
        }

        VkMemoryDedicatedAllocateInfo ded = {
            .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO,
            .image = (VkImage)ded_img_raw,
            .buffer = (VkBuffer)ded_buf_raw,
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
            uml_vk_quota_free(&g_quota, alloc_size);
            return vr;
        }
        HostMem *hm = (HostMem *)calloc(1u, sizeof(HostMem));
        if (!hm) {
            if (hd->fn.vkFreeMemory) hd->fn.vkFreeMemory(hd->dev, mem, NULL);
            uml_vk_quota_free(&g_quota, alloc_size);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        hm->hd = hd;
        hm->mem = mem;
        hm->size = alloc_size;
        hm->mem_type = mem_type;
        hm->dedicated_image = has_ded ? ded_img_id : 0;
        if (mem_type < hd->mem_props.memoryTypeCount) {
            hm->is_coherent = (hd->mem_props.memoryTypes[mem_type].propertyFlags &
                               VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) != 0u;
        }
        hm->id = session_ht_insert(s, UML_VK_HT_DEVICE_MEMORY, hd->id, (uint64_t)mem, hm);
        if (hm->id == 0u) {
            if (hd->fn.vkFreeMemory) hd->fn.vkFreeMemory(hd->dev, mem, NULL);
            uml_vk_quota_free(&g_quota, alloc_size);
            free(hm);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        rb_u64(resp, hm->id);
        return VK_SUCCESS;
    }
    case OP_FREE_MEMORY: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t mem_id = rr_u64(&r);
        if (!hd) return VK_ERROR_DEVICE_LOST;
        void *aux = NULL;
        if (session_ht_remove_owned(s, mem_id, UML_VK_HT_DEVICE_MEMORY, hd->id, NULL, &aux) && aux) {
            HostMem *hm = (HostMem *)aux;
            if (hm->mapped && hd->fn.vkUnmapMemory) hd->fn.vkUnmapMemory(hd->dev, hm->mem);
            if (hd->fn.vkFreeMemory) hd->fn.vkFreeMemory(hd->dev, hm->mem, NULL);
            host_life_record(hd, "mem_free", mem_id, 0u,
                             (uint32_t)(hm->size >> 10), (uint32_t)hm->mem_type, 0u, 0u);
            uml_vk_quota_free(&g_quota, hm->size);
            free(hm);
        }
        return VK_SUCCESS;
    }
    case OP_MEM_READ: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t mem_id = rr_u64(&r);
        HostMem *hm = hd ? lookup_mem(s, hd->id, mem_id) : NULL;
        uint64_t off = rr_u64(&r), sz = rr_u64(&r);
        if (r.err || !hd || !hm || hm->hd != hd || off > hm->size || sz > hm->size - off) {
            return VK_ERROR_MEMORY_MAP_FAILED;
        }
        if (!hm->mapped) {
            if (!hd->fn.vkMapMemory) return VK_ERROR_MEMORY_MAP_FAILED;
            VkResult vr = hd->fn.vkMapMemory(hd->dev, hm->mem, 0u, hm->size, 0u, &hm->mapped);
            if (vr != VK_SUCCESS) return vr;
        }
        if (!hm->is_coherent && hd->fn.vkInvalidateMappedMemoryRanges && sz > 0u) {
            uint64_t aoff = 0u, asz = VK_WHOLE_SIZE;
            align_non_coherent_range(off, sz, hm->size, hd->non_coherent_atom_size, &aoff, &asz);
            VkMappedMemoryRange rng = {
                .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,
                .memory = hm->mem, .offset = aoff, .size = asz,
            };
            (void)hd->fn.vkInvalidateMappedMemoryRanges(hd->dev, 1u, &rng);
        }
        const uint8_t *src = (const uint8_t *)hm->mapped + off;
        if ((req_flags & VKREM_FLAG_HOSTFS) && g_hostfs_dir[0] != '\0') {
            if (sz > (uint64_t)g_quota_cfg.max_single_alloc_bytes) return VK_ERROR_OUT_OF_HOST_MEMORY;
            uint32_t seq = atomic_fetch_add(&g_hostfs_seq, 1u);
            char fname[64];
            snprintf(fname, sizeof(fname), "xfer_r_%u.bin", seq);
            if (!hostfs_write_file_atomic(g_hostfs_dir, fname, src, (size_t)sz)) {
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            *resp_flags = VKREM_FLAG_HOSTFS;
            rb_u32(resp, seq);
            rb_u64(resp, sz);
            return VK_SUCCESS;
        }
        if (sz > (uint64_t)VKREM_MAX_PAYLOAD_BYTES) return VK_ERROR_OUT_OF_HOST_MEMORY;
        rb_write(resp, src, (size_t)sz);
        return resp->oom ? VK_ERROR_OUT_OF_HOST_MEMORY : VK_SUCCESS;
    }
    case OP_MEM_WRITE: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t mem_id = rr_u64(&r);
        HostMem *hm = hd ? lookup_mem(s, hd->id, mem_id) : NULL;
        uint64_t off = rr_u64(&r), sz = rr_u64(&r);
        if (r.err || !hd || !hm || hm->hd != hd || off > hm->size || sz > hm->size - off) {
            return VK_ERROR_MEMORY_MAP_FAILED;
        }
        if (!hm->mapped) {
            if (!hd->fn.vkMapMemory) return VK_ERROR_MEMORY_MAP_FAILED;
            VkResult vr = hd->fn.vkMapMemory(hd->dev, hm->mem, 0u, hm->size, 0u, &hm->mapped);
            if (vr != VK_SUCCESS) return vr;
        }
        uint8_t *dst = (uint8_t *)hm->mapped + off;
        if ((req_flags & VKREM_FLAG_HOSTFS) && g_hostfs_dir[0] != '\0') {
            uint32_t seq = rr_u32(&r);
            if (r.err) return VK_ERROR_OUT_OF_HOST_MEMORY;
            char fname[64];
            snprintf(fname, sizeof(fname), "xfer_w_%u.bin", seq);
            if (!hostfs_read_file_strict(g_hostfs_dir, fname, dst, (size_t)sz)) {
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
        } else {
            if (sz > (uint64_t)VKREM_MAX_PAYLOAD_BYTES) return VK_ERROR_OUT_OF_HOST_MEMORY;
            const uint8_t *src = rr_view(&r, (size_t)sz);
            if (r.err || (!src && sz > 0u)) return VK_ERROR_OUT_OF_HOST_MEMORY;
            if (sz > 0u) memcpy(dst, src, (size_t)sz);
        }
        if (!hm->is_coherent && hd->fn.vkFlushMappedMemoryRanges && sz > 0u) {
            uint64_t aoff = 0u, asz = VK_WHOLE_SIZE;
            align_non_coherent_range(off, sz, hm->size, hd->non_coherent_atom_size, &aoff, &asz);
            VkMappedMemoryRange rng = {
                .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,
                .memory = hm->mem, .offset = aoff, .size = asz,
            };
            (void)hd->fn.vkFlushMappedMemoryRanges(hd->dev, 1u, &rng);
        }
        return VK_SUCCESS;
    }
    case OP_FLUSH_MAPPED_MEMORY_RANGES:
    case OP_INVALIDATE_MAPPED_MEMORY_RANGES: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint32_t cnt = rr_u32(&r);
        if (r.err || !hd || cnt > VKREM_MAX_FLUSH_RANGES) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkMappedMemoryRange rngs[VKREM_MAX_FLUSH_RANGES];
        uint32_t valid = 0u;
        for (uint32_t i = 0u; i < cnt; ++i) {
            HostMem *hm = lookup_mem(s, hd->id, rr_u64(&r));
            uint64_t off = rr_u64(&r), sz = rr_u64(&r);
            if (r.err || !hm || hm->hd != hd) return VK_ERROR_MEMORY_MAP_FAILED;
            if (hm->mapped && !hm->is_coherent) {
                uint64_t aoff = 0u, asz = VK_WHOLE_SIZE;
                align_non_coherent_range(off, sz, hm->size, hd->non_coherent_atom_size, &aoff, &asz);
                memset(&rngs[valid], 0, sizeof(VkMappedMemoryRange));
                rngs[valid].sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE;
                rngs[valid].memory = hm->mem;
                rngs[valid].offset = aoff;
                rngs[valid].size = asz;
                valid++;
            }
        }
        if (valid == 0u) return VK_SUCCESS;
        if (opcode == OP_FLUSH_MAPPED_MEMORY_RANGES) {
            return hd->fn.vkFlushMappedMemoryRanges
                       ? hd->fn.vkFlushMappedMemoryRanges(hd->dev, valid, rngs)
                       : VK_SUCCESS;
        }
        return hd->fn.vkInvalidateMappedMemoryRanges
                   ? hd->fn.vkInvalidateMappedMemoryRanges(hd->dev, valid, rngs)
                   : VK_SUCCESS;
    }
    case OP_GET_DEVICE_MEMORY_COMMITMENT: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t mem_id = rr_u64(&r);
        HostMem *hm = hd ? lookup_mem(s, hd->id, mem_id) : NULL;
        VkDeviceSize comm = 0u;
        if (hd && hm && hd->fn.vkGetDeviceMemoryCommitment) {
            hd->fn.vkGetDeviceMemoryCommitment(hd->dev, hm->mem, &comm);
        }
        rb_u64(resp, comm);
        return VK_SUCCESS;
    }
    case OP_CREATE_BUFFER: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        if (!hd || !hd->fn.vkCreateBuffer) return VK_ERROR_DEVICE_LOST;
        VkBufferCreateInfo bci = { .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO };
        bci.flags = rr_u32(&r);
        bci.size = rr_u64(&r);
        bci.usage = rr_u32(&r);
        bci.sharingMode = (VkSharingMode)rr_u32(&r);
        bci.queueFamilyIndexCount = rr_u32(&r);
        uint32_t qfs[VKREM_MAX_QUEUES];
        if (r.err || bci.queueFamilyIndexCount > VKREM_MAX_QUEUES) return VK_ERROR_OUT_OF_HOST_MEMORY;
        if (bci.queueFamilyIndexCount > 0u) {
            rr_read(&r, qfs, (size_t)bci.queueFamilyIndexCount * sizeof(uint32_t));
            bci.pQueueFamilyIndices = qfs;
        }
        if (r.err) return VK_ERROR_UNKNOWN;
        VkBuffer buf = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateBuffer(hd->dev, &bci, NULL, &buf);
        if (vr == VK_SUCCESS) {
            /* Opaque size tag on isolated hosts only. Never dereference it. */
            void *size_tag = g_isolated_diagnostics && hd->trace_sync && bci.size <= UINTPTR_MAX
                ? (void *)(uintptr_t)bci.size : NULL;
            uint64_t id = session_ht_insert(s, UML_VK_HT_BUFFER, hd->id, (uint64_t)buf, size_tag);
            if (id == 0u) {
                if (hd->fn.vkDestroyBuffer) hd->fn.vkDestroyBuffer(hd->dev, buf, NULL);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            rb_u64(resp, id);
        }
        return vr;
    }
    case OP_DESTROY_BUFFER: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        uint64_t raw = 0u;
        if (hd && session_ht_remove_owned(s, id, UML_VK_HT_BUFFER, hd->id, &raw, NULL) && raw && hd->fn.vkDestroyBuffer) {
            hd->fn.vkDestroyBuffer(hd->dev, (VkBuffer)raw, NULL);
        }
        return VK_SUCCESS;
    }
    case OP_GET_BUFFER_MEM_REQ:
    case OP_GET_BUFFER_MEMORY_REQUIREMENTS2: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t buf_raw = 0u;
        if (!hd || !uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_BUFFER, hd->id, &buf_raw, NULL)) {
            return VK_ERROR_DEVICE_LOST;
        }
        if (opcode == OP_GET_BUFFER_MEMORY_REQUIREMENTS2 && hd->fn.vkGetBufferMemoryRequirements2) {
            VkBufferMemoryRequirementsInfo2 info = {
                .sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_REQUIREMENTS_INFO_2,
                .buffer = (VkBuffer)buf_raw,
            };
            VkMemoryDedicatedRequirements ded = { .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_REQUIREMENTS };
            VkMemoryRequirements2 mr2 = {
                .sType = VK_STRUCTURE_TYPE_MEMORY_REQUIREMENTS_2,
                .pNext = &ded,
            };
            hd->fn.vkGetBufferMemoryRequirements2(hd->dev, &info, &mr2);
            rb_write(resp, &mr2.memoryRequirements, sizeof(VkMemoryRequirements));
            rb_u32(resp, ded.prefersDedicatedAllocation);
            rb_u32(resp, ded.requiresDedicatedAllocation);
            return VK_SUCCESS;
        }
        if (!hd->fn.vkGetBufferMemoryRequirements) return VK_ERROR_DEVICE_LOST;
        VkMemoryRequirements mr;
        memset(&mr, 0, sizeof(mr));
        hd->fn.vkGetBufferMemoryRequirements(hd->dev, (VkBuffer)buf_raw, &mr);
        rb_write(resp, &mr, sizeof(mr));
        if (opcode == OP_GET_BUFFER_MEMORY_REQUIREMENTS2) {
            rb_u32(resp, VK_FALSE);
            rb_u32(resp, VK_FALSE);
        }
        return VK_SUCCESS;
    }
    case OP_GET_DEVICE_BUFFER_MEMORY_REQUIREMENTS: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        if (!hd) return VK_ERROR_DEVICE_LOST;
        VkBufferCreateInfo bci = { .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO };
        bci.flags = rr_u32(&r);
        bci.size = rr_u64(&r);
        bci.usage = rr_u32(&r);
        bci.sharingMode = (VkSharingMode)rr_u32(&r);
        bci.queueFamilyIndexCount = rr_u32(&r);
        uint32_t qfs[VKREM_MAX_QUEUES];
        if (r.err || bci.queueFamilyIndexCount > VKREM_MAX_QUEUES) return VK_ERROR_OUT_OF_HOST_MEMORY;
        if (bci.queueFamilyIndexCount > 0u) {
            rr_read(&r, qfs, (size_t)bci.queueFamilyIndexCount * sizeof(uint32_t));
            bci.pQueueFamilyIndices = qfs;
        }
        if (r.err) return VK_ERROR_UNKNOWN;
        VkMemoryDedicatedRequirements ded = { .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_REQUIREMENTS };
        VkMemoryRequirements2 mr2 = {
            .sType = VK_STRUCTURE_TYPE_MEMORY_REQUIREMENTS_2,
            .pNext = &ded,
        };
        if (hd->fn.vkGetDeviceBufferMemoryRequirements) {
            VkDeviceBufferMemoryRequirements info = {
                .sType = VK_STRUCTURE_TYPE_DEVICE_BUFFER_MEMORY_REQUIREMENTS,
                .pCreateInfo = &bci,
            };
            hd->fn.vkGetDeviceBufferMemoryRequirements(hd->dev, &info, &mr2);
        } else if (hd->fn.vkCreateBuffer && hd->fn.vkGetBufferMemoryRequirements && hd->fn.vkDestroyBuffer) {
            VkBuffer tmp = VK_NULL_HANDLE;
            VkResult vr = hd->fn.vkCreateBuffer(hd->dev, &bci, NULL, &tmp);
            if (vr != VK_SUCCESS) return vr;
            hd->fn.vkGetBufferMemoryRequirements(hd->dev, tmp, &mr2.memoryRequirements);
            hd->fn.vkDestroyBuffer(hd->dev, tmp, NULL);
        } else {
            return VK_ERROR_EXTENSION_NOT_PRESENT;
        }
        rb_write(resp, &mr2.memoryRequirements, sizeof(VkMemoryRequirements));
        rb_u32(resp, ded.prefersDedicatedAllocation);
        rb_u32(resp, ded.requiresDedicatedAllocation);
        return VK_SUCCESS;
    }
    case OP_BIND_BUFFER_MEM: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t buf_raw = 0u, mem_raw = 0u;
        if (!hd || !hd->fn.vkBindBufferMemory ||
            !uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_BUFFER, hd->id, &buf_raw, NULL) ||
            !uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_DEVICE_MEMORY, hd->id, &mem_raw, NULL)) {
            return VK_ERROR_DEVICE_LOST;
        }
        uint64_t off = rr_u64(&r);
        if (r.err) return VK_ERROR_UNKNOWN;
        return hd->fn.vkBindBufferMemory(hd->dev, (VkBuffer)buf_raw, (VkDeviceMemory)mem_raw, off);
    }
    case OP_BIND_BUFFER_MEMORY2: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint32_t cnt = rr_u32(&r);
        if (r.err || !hd || cnt > VKREM_MAX_BIND_INFOS) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkBindBufferMemoryInfo infos[VKREM_MAX_BIND_INFOS];
        memset(infos, 0, sizeof(infos));
        for (uint32_t i = 0u; i < cnt; ++i) {
            uint64_t buf_raw = 0u, mem_raw = 0u;
            if (!uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_BUFFER, hd->id, &buf_raw, NULL) ||
                !uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_DEVICE_MEMORY, hd->id, &mem_raw, NULL)) {
                return VK_ERROR_UNKNOWN;
            }
            infos[i].sType = VK_STRUCTURE_TYPE_BIND_BUFFER_MEMORY_INFO;
            infos[i].buffer = (VkBuffer)buf_raw;
            infos[i].memory = (VkDeviceMemory)mem_raw;
            infos[i].memoryOffset = rr_u64(&r);
        }
        if (r.err) return VK_ERROR_UNKNOWN;
        if (cnt == 0u) return VK_SUCCESS;
        if (hd->fn.vkBindBufferMemory2) {
            return hd->fn.vkBindBufferMemory2(hd->dev, cnt, infos);
        }
        if (!hd->fn.vkBindBufferMemory) return VK_ERROR_EXTENSION_NOT_PRESENT;
        for (uint32_t i = 0u; i < cnt; ++i) {
            VkResult vr = hd->fn.vkBindBufferMemory(hd->dev, infos[i].buffer, infos[i].memory, infos[i].memoryOffset);
            if (vr != VK_SUCCESS) return vr;
        }
        return VK_SUCCESS;
    }
    case OP_GET_BUFFER_DEVICE_ADDRESS: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t buf_raw = 0u;
        if (!hd || !uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_BUFFER, hd->id, &buf_raw, NULL)) {
            return VK_ERROR_DEVICE_LOST;
        }
        VkDeviceAddress addr = 0u;
        if (hd->fn.vkGetBufferDeviceAddressKHR) {
            VkBufferDeviceAddressInfo ai = {
                .sType = VK_STRUCTURE_TYPE_BUFFER_DEVICE_ADDRESS_INFO,
                .buffer = (VkBuffer)buf_raw,
            };
            addr = hd->fn.vkGetBufferDeviceAddressKHR(hd->dev, &ai);
        }
        rb_u64(resp, addr);
        return VK_SUCCESS;
    }
    case OP_CREATE_BUFFER_VIEW: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        if (!hd || !hd->fn.vkCreateBufferView) return VK_ERROR_DEVICE_LOST;
        VkBufferViewCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_BUFFER_VIEW_CREATE_INFO };
        ci.flags = rr_u32(&r);
        uint64_t buf_raw = 0u;
        if (!uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_BUFFER, hd->id, &buf_raw, NULL)) return VK_ERROR_UNKNOWN;
        ci.buffer = (VkBuffer)buf_raw;
        ci.format = (VkFormat)rr_u32(&r);
        ci.offset = rr_u64(&r);
        ci.range = rr_u64(&r);
        if (r.err) return VK_ERROR_UNKNOWN;
        VkBufferView bv = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateBufferView(hd->dev, &ci, NULL, &bv);
        if (vr == VK_SUCCESS) {
            uint64_t id = session_ht_insert(s, UML_VK_HT_BUFFER_VIEW, hd->id, (uint64_t)bv, NULL);
            if (id == 0u) {
                if (hd->fn.vkDestroyBufferView) hd->fn.vkDestroyBufferView(hd->dev, bv, NULL);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            rb_u64(resp, id);
        }
        return vr;
    }
    case OP_DESTROY_BUFFER_VIEW: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        uint64_t raw = 0u;
        if (hd && session_ht_remove_owned(s, id, UML_VK_HT_BUFFER_VIEW, hd->id, &raw, NULL) && raw && hd->fn.vkDestroyBufferView) {
            hd->fn.vkDestroyBufferView(hd->dev, (VkBufferView)raw, NULL);
        }
        return VK_SUCCESS;
    }
    case OP_CREATE_IMAGE: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        if (!hd || !hd->fn.vkCreateImage) return VK_ERROR_DEVICE_LOST;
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
        uint32_t qfs[VKREM_MAX_QUEUES];
        if (r.err || ici.queueFamilyIndexCount > VKREM_MAX_QUEUES) return VK_ERROR_OUT_OF_HOST_MEMORY;
        if (ici.queueFamilyIndexCount > 0u) {
            rr_read(&r, qfs, (size_t)ici.queueFamilyIndexCount * sizeof(uint32_t));
            ici.pQueueFamilyIndices = qfs;
        }
        ici.initialLayout = (VkImageLayout)rr_u32(&r);
        uint32_t fmt_list_cnt = rr_u32(&r);
        if (r.err || fmt_list_cnt > 32u) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkFormat fmts[32];
        VkImageFormatListCreateInfo flci = { .sType = VK_STRUCTURE_TYPE_IMAGE_FORMAT_LIST_CREATE_INFO };
        if (fmt_list_cnt > 0u) {
            rr_read(&r, fmts, (size_t)fmt_list_cnt * sizeof(VkFormat));
            flci.viewFormatCount = fmt_list_cnt;
            flci.pViewFormats = fmts;
            ici.pNext = &flci;
        }
        if (r.err) return VK_ERROR_UNKNOWN;
        bool linear_override = host_apply_linear_override(s, hd, &ici);
        VkImage img = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateImage(hd->dev, &ici, NULL, &img);
        if (vr == VK_SUCCESS) {
            CompImageMeta *cmeta = hd->composite_enabled ? comp_create_image_meta(&ici) : NULL;
            uint64_t id = session_ht_insert(s, UML_VK_HT_IMAGE, hd->id, (uint64_t)img, cmeta);
            if (id == 0u) {
                free(cmeta);
                if (hd->fn.vkDestroyImage) hd->fn.vkDestroyImage(hd->dev, img, NULL);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            host_meta_record_img_ex(hd, id, (uint32_t)ici.format,
                                    ici.extent.width, ici.extent.height, (uint32_t)ici.usage,
                                    (uint32_t)ici.tiling, linear_override);
            rb_u64(resp, id);
        }
        return vr;
    }
    case OP_DESTROY_IMAGE: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        uint64_t raw = 0u;
        void *cmeta = NULL;
        if (hd && session_ht_remove_owned(s, id, UML_VK_HT_IMAGE, hd->id, &raw, &cmeta) && raw && hd->fn.vkDestroyImage) {
            free(cmeta);
            hd->fn.vkDestroyImage(hd->dev, (VkImage)raw, NULL);
            host_life_record(hd, "img_dest", id, 0u, 0u, 0u, 0u, 0u);
        }
        return VK_SUCCESS;
    }
    case OP_GET_IMAGE_MEM_REQ:
    case OP_GET_IMAGE_MEMORY_REQUIREMENTS2: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t img_raw = 0u;
        if (!hd || !uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_IMAGE, hd->id, &img_raw, NULL)) {
            return VK_ERROR_DEVICE_LOST;
        }
        if (opcode == OP_GET_IMAGE_MEMORY_REQUIREMENTS2 && hd->fn.vkGetImageMemoryRequirements2) {
            VkImageMemoryRequirementsInfo2 info = {
                .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_REQUIREMENTS_INFO_2,
                .image = (VkImage)img_raw,
            };
            VkMemoryDedicatedRequirements ded = { .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_REQUIREMENTS };
            VkMemoryRequirements2 mr2 = {
                .sType = VK_STRUCTURE_TYPE_MEMORY_REQUIREMENTS_2,
                .pNext = &ded,
            };
            hd->fn.vkGetImageMemoryRequirements2(hd->dev, &info, &mr2);
            rb_write(resp, &mr2.memoryRequirements, sizeof(VkMemoryRequirements));
            rb_u32(resp, ded.prefersDedicatedAllocation);
            rb_u32(resp, ded.requiresDedicatedAllocation);
            return VK_SUCCESS;
        }
        if (!hd->fn.vkGetImageMemoryRequirements) return VK_ERROR_DEVICE_LOST;
        VkMemoryRequirements mr;
        memset(&mr, 0, sizeof(mr));
        hd->fn.vkGetImageMemoryRequirements(hd->dev, (VkImage)img_raw, &mr);
        rb_write(resp, &mr, sizeof(mr));
        if (opcode == OP_GET_IMAGE_MEMORY_REQUIREMENTS2) {
            rb_u32(resp, VK_FALSE);
            rb_u32(resp, VK_FALSE);
        }
        return VK_SUCCESS;
    }
    case OP_GET_DEVICE_IMAGE_MEMORY_REQUIREMENTS: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        if (!hd) return VK_ERROR_DEVICE_LOST;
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
        uint32_t qfs[VKREM_MAX_QUEUES];
        if (r.err || ici.queueFamilyIndexCount > VKREM_MAX_QUEUES) return VK_ERROR_OUT_OF_HOST_MEMORY;
        if (ici.queueFamilyIndexCount > 0u) {
            rr_read(&r, qfs, (size_t)ici.queueFamilyIndexCount * sizeof(uint32_t));
            ici.pQueueFamilyIndices = qfs;
        }
        ici.initialLayout = (VkImageLayout)rr_u32(&r);
        VkImageAspectFlagBits plane_aspect = (VkImageAspectFlagBits)rr_u32(&r);
        if (r.err) return VK_ERROR_UNKNOWN;
        (void)host_apply_linear_override(s, hd, &ici);
        VkMemoryDedicatedRequirements ded = { .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_REQUIREMENTS };
        VkMemoryRequirements2 mr2 = {
            .sType = VK_STRUCTURE_TYPE_MEMORY_REQUIREMENTS_2,
            .pNext = &ded,
        };
        if (hd->fn.vkGetDeviceImageMemoryRequirements) {
            VkDeviceImageMemoryRequirements info = {
                .sType = VK_STRUCTURE_TYPE_DEVICE_IMAGE_MEMORY_REQUIREMENTS,
                .pCreateInfo = &ici,
                .planeAspect = plane_aspect,
            };
            hd->fn.vkGetDeviceImageMemoryRequirements(hd->dev, &info, &mr2);
        } else if (hd->fn.vkCreateImage && hd->fn.vkGetImageMemoryRequirements && hd->fn.vkDestroyImage) {
            VkImage tmp = VK_NULL_HANDLE;
            VkResult vr = hd->fn.vkCreateImage(hd->dev, &ici, NULL, &tmp);
            if (vr != VK_SUCCESS) return vr;
            hd->fn.vkGetImageMemoryRequirements(hd->dev, tmp, &mr2.memoryRequirements);
            hd->fn.vkDestroyImage(hd->dev, tmp, NULL);
        } else {
            return VK_ERROR_EXTENSION_NOT_PRESENT;
        }
        rb_write(resp, &mr2.memoryRequirements, sizeof(VkMemoryRequirements));
        rb_u32(resp, ded.prefersDedicatedAllocation);
        rb_u32(resp, ded.requiresDedicatedAllocation);
        return VK_SUCCESS;
    }
    case OP_BIND_IMAGE_MEM: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t img_raw = 0u, mem_raw = 0u;
        uint64_t img_id = rr_u64(&r), mem_id = rr_u64(&r);
        void *cmeta = NULL;
        if (!hd || !hd->fn.vkBindImageMemory ||
            !uml_vk_ht_lookup_owned(&s->ht, img_id, UML_VK_HT_IMAGE, hd->id, &img_raw, &cmeta) ||
            !uml_vk_ht_lookup_owned(&s->ht, mem_id, UML_VK_HT_DEVICE_MEMORY, hd->id, &mem_raw, NULL)) {
            return VK_ERROR_DEVICE_LOST;
        }
        uint64_t off = rr_u64(&r);
        if (r.err) return VK_ERROR_UNKNOWN;
        VkResult vr = hd->fn.vkBindImageMemory(hd->dev, (VkImage)img_raw, (VkDeviceMemory)mem_raw, off);
        if (vr == VK_SUCCESS && cmeta) ((CompImageMeta *)cmeta)->bound = true;
        if (vr == VK_SUCCESS) host_trace_color_bind(s, hd, img_id, mem_id, off);
        return vr;
    }
    case OP_BIND_IMAGE_MEMORY2: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint32_t cnt = rr_u32(&r);
        if (r.err || !hd || cnt > VKREM_MAX_BIND_INFOS) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkBindImageMemoryInfo infos[VKREM_MAX_BIND_INFOS];
        RemReader bindings = r;
        void *cmetas[VKREM_MAX_BIND_INFOS];
        memset(infos, 0, sizeof(infos));
        memset(cmetas, 0, sizeof(cmetas));
        for (uint32_t i = 0u; i < cnt; ++i) {
            uint64_t img_raw = 0u, mem_raw = 0u;
            if (!uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_IMAGE, hd->id, &img_raw, &cmetas[i]) ||
                !uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_DEVICE_MEMORY, hd->id, &mem_raw, NULL)) {
                return VK_ERROR_UNKNOWN;
            }
            infos[i].sType = VK_STRUCTURE_TYPE_BIND_IMAGE_MEMORY_INFO;
            infos[i].image = (VkImage)img_raw;
            infos[i].memory = (VkDeviceMemory)mem_raw;
            infos[i].memoryOffset = rr_u64(&r);
        }
        if (r.err) return VK_ERROR_UNKNOWN;
        if (cnt == 0u) return VK_SUCCESS;
        VkResult vr = VK_SUCCESS;
        if (hd->fn.vkBindImageMemory2) {
            vr = hd->fn.vkBindImageMemory2(hd->dev, cnt, infos);
        } else if (hd->fn.vkBindImageMemory) {
            for (uint32_t i = 0u; i < cnt; ++i) {
                vr = hd->fn.vkBindImageMemory(hd->dev, infos[i].image, infos[i].memory, infos[i].memoryOffset);
                if (vr != VK_SUCCESS) break;
            }
        } else {
            return VK_ERROR_EXTENSION_NOT_PRESENT;
        }
        if (vr == VK_SUCCESS) {
            for (uint32_t i = 0u; i < cnt; ++i) {
                if (cmetas[i]) ((CompImageMeta *)cmetas[i])->bound = true;
                if (g_isolated_diagnostics && hd->trace_sync) {
                    uint64_t img_id = rr_u64(&bindings), mem_id = rr_u64(&bindings);
                    host_trace_color_bind(s, hd, img_id, mem_id, rr_u64(&bindings));
                }
            }
        }
        return vr;
    }
    case OP_GET_IMAGE_SUBRESOURCE_LAYOUT: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t img_raw = 0u;
        if (!hd || !hd->fn.vkGetImageSubresourceLayout ||
            !uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_IMAGE, hd->id, &img_raw, NULL)) {
            return VK_ERROR_DEVICE_LOST;
        }
        VkImageSubresource sub;
        rr_read(&r, &sub, sizeof(sub));
        if (r.err) return VK_ERROR_UNKNOWN;
        VkSubresourceLayout lay;
        memset(&lay, 0, sizeof(lay));
        hd->fn.vkGetImageSubresourceLayout(hd->dev, (VkImage)img_raw, &sub, &lay);
        rb_write(resp, &lay, sizeof(lay));
        return VK_SUCCESS;
    }
    case OP_CREATE_IMAGE_VIEW: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        if (!hd || !hd->fn.vkCreateImageView) return VK_ERROR_DEVICE_LOST;
        VkImageViewCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO };
        ci.flags = rr_u32(&r);
        uint64_t img_id = rr_u64(&r);
        uint64_t img_raw = 0u;
        if (!uml_vk_ht_lookup_owned(&s->ht, img_id, UML_VK_HT_IMAGE, hd->id, &img_raw, NULL)) return VK_ERROR_UNKNOWN;
        ci.image = (VkImage)img_raw;
        ci.viewType = (VkImageViewType)rr_u32(&r);
        ci.format = (VkFormat)rr_u32(&r);
        rr_read(&r, &ci.components, sizeof(VkComponentMapping));
        rr_read(&r, &ci.subresourceRange, sizeof(VkImageSubresourceRange));
        uint32_t has_usage = rr_u32(&r);
        VkImageViewUsageCreateInfo uci = { .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_USAGE_CREATE_INFO };
        if (has_usage) { uci.usage = rr_u32(&r); ci.pNext = &uci; }
        if (r.err) return VK_ERROR_UNKNOWN;
        VkImageView iv = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateImageView(hd->dev, &ci, NULL, &iv);
        if (vr == VK_SUCCESS) {
            uint64_t id = session_ht_insert(s, UML_VK_HT_IMAGE_VIEW, hd->id, (uint64_t)iv, NULL);
            if (id == 0u) {
                if (hd->fn.vkDestroyImageView) hd->fn.vkDestroyImageView(hd->dev, iv, NULL);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            host_meta_record_view(hd, id, img_id, (uint32_t)ci.format);
            rb_u64(resp, id);
        }
        return vr;
    }
    case OP_DESTROY_IMAGE_VIEW: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        uint64_t raw = 0u;
        if (hd && session_ht_remove_owned(s, id, UML_VK_HT_IMAGE_VIEW, hd->id, &raw, NULL) && raw && hd->fn.vkDestroyImageView) {
            host_life_record(hd, "view_free", id, (uint32_t)(id >> 32), 0u, 0u, 0u, 0u);
            hd->fn.vkDestroyImageView(hd->dev, (VkImageView)raw, NULL);
        }
        return VK_SUCCESS;
    }
    case OP_CREATE_SAMPLER: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        if (!hd || !hd->fn.vkCreateSampler) return VK_ERROR_DEVICE_LOST;
        VkSamplerCreateInfo ci;
        memset(&ci, 0, sizeof(ci));
        rr_read(&r, &ci, sizeof(ci));
        ci.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
        ci.pNext = NULL;
        uint32_t has_cbc = rr_u32(&r);
        VkSamplerCustomBorderColorCreateInfoEXT cbc;
        memset(&cbc, 0, sizeof(cbc));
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
        if (r.err) return VK_ERROR_UNKNOWN;
        VkSampler samp = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateSampler(hd->dev, &ci, NULL, &samp);
        if (vr == VK_SUCCESS) {
            uint64_t id = session_ht_insert(s, UML_VK_HT_SAMPLER, hd->id, (uint64_t)samp, NULL);
            if (id == 0u) {
                if (hd->fn.vkDestroySampler) hd->fn.vkDestroySampler(hd->dev, samp, NULL);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            rb_u64(resp, id);
        }
        return vr;
    }
    case OP_DESTROY_SAMPLER: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        uint64_t raw = 0u;
        if (hd && session_ht_remove_owned(s, id, UML_VK_HT_SAMPLER, hd->id, &raw, NULL) && raw && hd->fn.vkDestroySampler) {
            hd->fn.vkDestroySampler(hd->dev, (VkSampler)raw, NULL);
        }
        return VK_SUCCESS;
    }
    case OP_CREATE_SHADER_MODULE: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        if (!hd || !hd->fn.vkCreateShaderModule) return VK_ERROR_DEVICE_LOST;
        uint32_t flags = rr_u32(&r);
        uint32_t code_size = rr_u32(&r);
        if (r.err || code_size == 0u || (code_size % 4u) != 0u || code_size > VKREM_MAX_SHADER_CODE_BYTES) {
            return VK_ERROR_INVALID_SHADER_NV;
        }
        const uint8_t *code = rr_view(&r, code_size);
        if (!code) return VK_ERROR_INVALID_SHADER_NV;
        uint32_t *aligned = (uint32_t *)malloc(code_size);
        if (!aligned) return VK_ERROR_OUT_OF_HOST_MEMORY;
        memcpy(aligned, code, code_size);
        uint32_t *rewritten = NULL;
        size_t rewritten_words = 0u;
        const uint32_t *final_code = aligned;
        size_t final_code_size = code_size;
        if (hd->pack_fragment_split_inputs &&
            uml_vk_spirv_pack_split_varyings(
                aligned, code_size / 4u, VKREM_MAX_SHADER_CODE_BYTES / 4u,
                &rewritten, &rewritten_words)) {
            final_code = rewritten;
            final_code_size = rewritten_words * 4u;
            pthread_mutex_lock(&hd->diag_lock);
            uint32_t rw = ++hd->spirv_rewrites;
            pthread_mutex_unlock(&hd->diag_lock);
            if (hd->trace_sync) {
                fprintf(stderr, "[uml-vk-host] spirv_pack count=%u in=%u out=%zu\n",
                        rw, code_size, final_code_size);
            }
        }
        if (hd->norm_bitcast_zero) {
            uint32_t *bz_out = NULL;
            size_t bz_words = 0u;
            size_t bz_hits = 0u;
            if (uml_vk_spirv_normalize_bitcast_pos_zero(
                    final_code, final_code_size / 4u, VKREM_MAX_SHADER_CODE_BYTES / 4u,
                    &bz_out, &bz_words, &bz_hits)) {
                free(rewritten);
                rewritten = bz_out;
                final_code = rewritten;
                final_code_size = bz_words * 4u;
                pthread_mutex_lock(&hd->diag_lock);
                uint32_t rw_bz = ++hd->spirv_bitcast_rewrites;
                pthread_mutex_unlock(&hd->diag_lock);
                if (hd->trace_sync) {
                    fprintf(stderr, "[uml-vk-host] spirv_bitcast_zero count=%u hits=%zu in=%u out=%zu\n",
                            rw_bz, bz_hits, code_size, final_code_size);
                }
            }
        }
        uint64_t orig_hash = host_fnv1a64(aligned, code_size);
        uint64_t final_hash = (final_code == aligned) ? orig_hash : host_fnv1a64(final_code, final_code_size);
        if (hd->diag_dump_spv_dir[0] != '\0') {
            host_dump_spv_module(hd, aligned, code_size, orig_hash, false);
            if (rewritten) {
                host_dump_spv_module(hd, rewritten, final_code_size, final_hash, true);
            }
        }
        VkShaderModuleCreateInfo ci = {
            .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
            .flags = flags, .codeSize = final_code_size, .pCode = final_code,
        };
        VkShaderModule sm = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateShaderModule(hd->dev, &ci, NULL, &sm);
        free(rewritten);
        free(aligned);
        if (vr == VK_SUCCESS) {
            uint64_t id = session_ht_insert(s, UML_VK_HT_SHADER_MODULE, hd->id, (uint64_t)sm, NULL);
            if (id == 0u) {
                if (hd->fn.vkDestroyShaderModule) hd->fn.vkDestroyShaderModule(hd->dev, sm, NULL);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            host_meta_record_sm(hd, id, (uint32_t)final_code_size, final_hash);
            rb_u64(resp, id);
        }
        return vr;
    }
    case OP_DESTROY_SHADER_MODULE: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        uint64_t raw = 0u;
        if (hd && session_ht_remove_owned(s, id, UML_VK_HT_SHADER_MODULE, hd->id, &raw, NULL) && raw && hd->fn.vkDestroyShaderModule) {
            hd->fn.vkDestroyShaderModule(hd->dev, (VkShaderModule)raw, NULL);
        }
        return VK_SUCCESS;
    }
    case OP_CREATE_DESC_SET_LAYOUT: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint32_t flags = rr_u32(&r), bcnt = rr_u32(&r);
        if (r.err || !hd || !hd->fn.vkCreateDescriptorSetLayout || bcnt > VKREM_MAX_DESC_BINDINGS) {
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        VkDescriptorSetLayoutBinding *binds = bcnt ? (VkDescriptorSetLayoutBinding *)calloc(bcnt, sizeof(*binds)) : NULL;
        if (bcnt && !binds) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkSampler *samps = NULL;
        uint32_t total_samps = 0u;
        for (uint32_t i = 0u; i < bcnt; ++i) {
            binds[i].binding = rr_u32(&r);
            binds[i].descriptorType = (VkDescriptorType)rr_u32(&r);
            binds[i].descriptorCount = rr_u32(&r);
            binds[i].stageFlags = rr_u32(&r);
            uint32_t has_imm = rr_u32(&r);
            if (r.err) { free(samps); free(binds); return VK_ERROR_UNKNOWN; }
            if (has_imm) {
                uint32_t sc = binds[i].descriptorCount;
                if (sc > VKREM_MAX_DESC_INFOS - total_samps) {
                    free(samps);
                    free(binds);
                    return VK_ERROR_OUT_OF_HOST_MEMORY;
                }
                if (sc > 0u) {
                    VkSampler *ns = (VkSampler *)realloc(samps, (size_t)(total_samps + sc) * sizeof(VkSampler));
                    if (!ns) {
                        free(samps);
                        free(binds);
                        return VK_ERROR_OUT_OF_HOST_MEMORY;
                    }
                    samps = ns;
                    for (uint32_t j = 0u; j < sc; ++j) {
                        uint64_t sraw = 0u;
                        if (!lookup_typed_raw(s, hd->id, rr_u64(&r), UML_VK_HT_SAMPLER, &sraw)) {
                            free(samps);
                            free(binds);
                            return VK_ERROR_UNKNOWN;
                        }
                        samps[total_samps + j] = (VkSampler)sraw;
                    }
                    binds[i].pImmutableSamplers = (const VkSampler *)(uintptr_t)(total_samps + 1u);
                    total_samps += sc;
                }
            }
        }
        for (uint32_t i = 0u; i < bcnt; ++i) {
            if (binds[i].pImmutableSamplers) {
                size_t off = (size_t)(uintptr_t)binds[i].pImmutableSamplers - 1u;
                binds[i].pImmutableSamplers = &samps[off];
            }
        }
        uint32_t has_bflags = rr_u32(&r);
        VkDescriptorBindingFlags bflags[VKREM_MAX_DESC_BINDINGS];
        VkDescriptorSetLayoutBindingFlagsCreateInfo bfci = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_BINDING_FLAGS_CREATE_INFO,
        };
        if (has_bflags) {
            uint32_t fc = rr_u32(&r);
            if (r.err || fc > VKREM_MAX_DESC_BINDINGS) {
                free(samps);
                free(binds);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            if (fc > 0u) {
                rr_read(&r, bflags, (size_t)fc * sizeof(VkDescriptorBindingFlags));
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
        VkResult vr = r.err ? VK_ERROR_UNKNOWN : hd->fn.vkCreateDescriptorSetLayout(hd->dev, &ci, NULL, &dsl);
        free(samps);
        free(binds);
        if (vr == VK_SUCCESS) {
            uint64_t id = session_ht_insert(s, UML_VK_HT_DESCRIPTOR_SET_LAYOUT, hd->id, (uint64_t)dsl, NULL);
            if (id == 0u) {
                if (hd->fn.vkDestroyDescriptorSetLayout) hd->fn.vkDestroyDescriptorSetLayout(hd->dev, dsl, NULL);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            rb_u64(resp, id);
        }
        return vr;
    }
    case OP_DESTROY_DESC_SET_LAYOUT: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        uint64_t raw = 0u;
        if (hd && session_ht_remove_owned(s, id, UML_VK_HT_DESCRIPTOR_SET_LAYOUT, hd->id, &raw, NULL) &&
            raw && hd->fn.vkDestroyDescriptorSetLayout) {
            hd->fn.vkDestroyDescriptorSetLayout(hd->dev, (VkDescriptorSetLayout)raw, NULL);
        }
        return VK_SUCCESS;
    }
    case OP_GET_DESC_SET_LAYOUT_SUPPORT: {
        rb_u32(resp, VK_TRUE);
        return VK_SUCCESS;
    }
    case OP_CREATE_PIPELINE_LAYOUT: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint32_t flags = rr_u32(&r), scnt = rr_u32(&r), pcnt = rr_u32(&r);
        if (r.err || !hd || !hd->fn.vkCreatePipelineLayout || scnt > 32u || pcnt > 32u) {
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        VkDescriptorSetLayout dsls[32];
        VkPushConstantRange pcrs[32];
        for (uint32_t i = 0u; i < scnt; ++i) {
            uint64_t raw = 0u;
            if (!lookup_typed_raw(s, hd->id, rr_u64(&r), UML_VK_HT_DESCRIPTOR_SET_LAYOUT, &raw)) return VK_ERROR_UNKNOWN;
            dsls[i] = (VkDescriptorSetLayout)raw;
        }
        if (pcnt > 0u) rr_read(&r, pcrs, (size_t)pcnt * sizeof(VkPushConstantRange));
        if (r.err) return VK_ERROR_UNKNOWN;
        VkPipelineLayoutCreateInfo ci = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,
            .flags = flags, .setLayoutCount = scnt, .pSetLayouts = scnt ? dsls : NULL,
            .pushConstantRangeCount = pcnt, .pPushConstantRanges = pcnt ? pcrs : NULL,
        };
        VkPipelineLayout pl = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreatePipelineLayout(hd->dev, &ci, NULL, &pl);
        if (vr == VK_SUCCESS) {
            uint64_t id = session_ht_insert(s, UML_VK_HT_PIPELINE_LAYOUT, hd->id, (uint64_t)pl, NULL);
            if (id == 0u) {
                if (hd->fn.vkDestroyPipelineLayout) hd->fn.vkDestroyPipelineLayout(hd->dev, pl, NULL);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            rb_u64(resp, id);
        }
        return vr;
    }
    case OP_DESTROY_PIPELINE_LAYOUT: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        uint64_t raw = 0u;
        if (hd && session_ht_remove_owned(s, id, UML_VK_HT_PIPELINE_LAYOUT, hd->id, &raw, NULL) &&
            raw && hd->fn.vkDestroyPipelineLayout) {
            hd->fn.vkDestroyPipelineLayout(hd->dev, (VkPipelineLayout)raw, NULL);
        }
        return VK_SUCCESS;
    }
    case OP_CREATE_DESC_POOL: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint32_t flags = rr_u32(&r), max_sets = rr_u32(&r), pcnt = rr_u32(&r);
        if (r.err || !hd || !hd->fn.vkCreateDescriptorPool || pcnt > 64u) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkDescriptorPoolSize ps[64];
        if (pcnt > 0u) rr_read(&r, ps, (size_t)pcnt * sizeof(VkDescriptorPoolSize));
        if (r.err) return VK_ERROR_UNKNOWN;
        VkDescriptorPoolCreateInfo ci = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
            .flags = flags, .maxSets = max_sets, .poolSizeCount = pcnt, .pPoolSizes = pcnt ? ps : NULL,
        };
        VkDescriptorPool dp = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateDescriptorPool(hd->dev, &ci, NULL, &dp);
        if (vr == VK_SUCCESS) {
            uint64_t id = session_ht_insert(s, UML_VK_HT_DESCRIPTOR_POOL, hd->id, (uint64_t)dp, NULL);
            if (id == 0u) {
                if (hd->fn.vkDestroyDescriptorPool) hd->fn.vkDestroyDescriptorPool(hd->dev, dp, NULL);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            rb_u64(resp, id);
        }
        return vr;
    }
    case OP_DESTROY_DESC_POOL: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        uint64_t raw = 0u;
        if (hd && session_ht_remove_owned(s, id, UML_VK_HT_DESCRIPTOR_POOL, hd->id, &raw, NULL)) {
            session_ht_evict_by_pool(s, hd->id, id);
            if (raw && hd->fn.vkDestroyDescriptorPool) {
                hd->fn.vkDestroyDescriptorPool(hd->dev, (VkDescriptorPool)raw, NULL);
            }
        }
        return VK_SUCCESS;
    }
    case OP_RESET_DESC_POOL: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t dp_id = rr_u64(&r);
        uint64_t dp_raw = 0u;
        if (!hd || !hd->fn.vkResetDescriptorPool ||
            !uml_vk_ht_lookup_owned(&s->ht, dp_id, UML_VK_HT_DESCRIPTOR_POOL, hd->id, &dp_raw, NULL)) {
            return VK_ERROR_DEVICE_LOST;
        }
        uint32_t flags = rr_u32(&r);
        if (r.err) return VK_ERROR_UNKNOWN;
        VkResult vr = hd->fn.vkResetDescriptorPool(hd->dev, (VkDescriptorPool)dp_raw, flags);
        if (vr == VK_SUCCESS) {
            session_ht_evict_by_pool(s, hd->id, dp_id);
        }
        return vr;
    }
    case OP_ALLOC_DESC_SETS: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t dp_id = rr_u64(&r);
        uint64_t dp_raw = 0u;
        if (!hd || !hd->fn.vkAllocateDescriptorSets ||
            !uml_vk_ht_lookup_owned(&s->ht, dp_id, UML_VK_HT_DESCRIPTOR_POOL, hd->id, &dp_raw, NULL)) {
            return VK_ERROR_DEVICE_LOST;
        }
        uint32_t cnt = rr_u32(&r);
        if (r.err || cnt > VKREM_MAX_DESC_SETS) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkDescriptorSetLayout dsls[VKREM_MAX_DESC_SETS];
        for (uint32_t i = 0u; i < cnt; ++i) {
            uint64_t raw = 0u;
            if (!uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_DESCRIPTOR_SET_LAYOUT, hd->id, &raw, NULL)) {
                return VK_ERROR_UNKNOWN;
            }
            dsls[i] = (VkDescriptorSetLayout)raw;
        }
        uint32_t has_var = rr_u32(&r);
        uint32_t vcounts[VKREM_MAX_DESC_SETS];
        VkDescriptorSetVariableDescriptorCountAllocateInfo vai = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_VARIABLE_DESCRIPTOR_COUNT_ALLOCATE_INFO,
        };
        if (has_var) {
            uint32_t vc = rr_u32(&r);
            if (r.err || vc > VKREM_MAX_DESC_SETS) return VK_ERROR_OUT_OF_HOST_MEMORY;
            if (vc > 0u) {
                rr_read(&r, vcounts, (size_t)vc * sizeof(uint32_t));
                vai.descriptorSetCount = vc;
                vai.pDescriptorCounts = vcounts;
            }
        }
        if (r.err) return VK_ERROR_UNKNOWN;
        VkDescriptorSetAllocateInfo ai = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
            .pNext = has_var ? &vai : NULL,
            .descriptorPool = (VkDescriptorPool)dp_raw,
            .descriptorSetCount = cnt,
            .pSetLayouts = cnt ? dsls : NULL,
        };
        VkDescriptorSet sets[VKREM_MAX_DESC_SETS];
        VkResult vr = hd->fn.vkAllocateDescriptorSets(hd->dev, &ai, sets);
        if (vr == VK_SUCCESS) {
            size_t resp_mark = resp->len;
            uint64_t ids[VKREM_MAX_DESC_SETS];
            uint32_t inserted = 0u;
            for (uint32_t i = 0u; i < cnt; ++i) {
                uint64_t id = session_ht_insert_pooled(s, UML_VK_HT_DESCRIPTOR_SET, hd->id, dp_id,
                                                       (uint64_t)sets[i], NULL);
                if (id == 0u) {
                    for (uint32_t k = 0u; k < inserted; ++k) {
                        session_ht_remove_owned(s, ids[k], UML_VK_HT_DESCRIPTOR_SET, hd->id, NULL, NULL);
                    }
                    if (hd->fn.vkFreeDescriptorSets && cnt > 0u) {
                        (void)hd->fn.vkFreeDescriptorSets(hd->dev, (VkDescriptorPool)dp_raw, cnt, sets);
                    }
                    resp->len = resp_mark;
                    return VK_ERROR_OUT_OF_HOST_MEMORY;
                }
                ids[inserted++] = id;
                host_meta_record_desc_alloc(hd, id);
                rb_u64(resp, id);
            }
        }
        return vr;
    }
    case OP_FREE_DESC_SETS: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t dp_raw = 0u;
        if (!hd || !hd->fn.vkFreeDescriptorSets ||
            !uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_DESCRIPTOR_POOL, hd->id, &dp_raw, NULL)) {
            return VK_ERROR_DEVICE_LOST;
        }
        uint32_t cnt = rr_u32(&r);
        if (r.err || cnt > VKREM_MAX_DESC_SETS) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkDescriptorSet sets[VKREM_MAX_DESC_SETS];
        uint32_t valid = 0u;
        for (uint32_t i = 0u; i < cnt; ++i) {
            uint64_t ds_id = rr_u64(&r);
            uint64_t raw = 0u;
            if (session_ht_remove_owned(s, ds_id, UML_VK_HT_DESCRIPTOR_SET, hd->id, &raw, NULL) && raw) {
                sets[valid++] = (VkDescriptorSet)raw;
                HostDescMeta dm;
                uint32_t gen = host_meta_lookup_desc(hd, ds_id, &dm) ? dm.gen : 0u;
                host_life_record(hd, "ds_free", ds_id, gen, 0u, 0u, 0u, 0u);
            }
        }
        if (valid == 0u) return VK_SUCCESS;
        return hd->fn.vkFreeDescriptorSets(hd->dev, (VkDescriptorPool)dp_raw, valid, sets);
    }
    case OP_UPDATE_DESC_SETS: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint32_t wcnt = rr_u32(&r), ccnt = rr_u32(&r);
        if (r.err || !hd || !hd->fn.vkUpdateDescriptorSets ||
            wcnt > VKREM_MAX_DESC_WRITES || ccnt > VKREM_MAX_DESC_WRITES) {
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        VkWriteDescriptorSet *writes = wcnt ? (VkWriteDescriptorSet *)calloc(wcnt, sizeof(*writes)) : NULL;
        VkCopyDescriptorSet *copies = ccnt ? (VkCopyDescriptorSet *)calloc(ccnt, sizeof(*copies)) : NULL;
        VkDescriptorImageInfo *imgs = (VkDescriptorImageInfo *)calloc(VKREM_MAX_DESC_INFOS, sizeof(*imgs));
        VkDescriptorBufferInfo *bufs = (VkDescriptorBufferInfo *)calloc(VKREM_MAX_DESC_INFOS, sizeof(*bufs));
        VkBufferView *texs = (VkBufferView *)calloc(VKREM_MAX_DESC_INFOS, sizeof(*texs));
        uint64_t *write_ds_ids = wcnt ? (uint64_t *)calloc(wcnt, sizeof(uint64_t)) : NULL;
        uint64_t *write_ds_hashes = wcnt ? (uint64_t *)calloc(wcnt, sizeof(uint64_t)) : NULL;
        uint64_t *copy_dst_ids = ccnt ? (uint64_t *)calloc(ccnt, sizeof(uint64_t)) : NULL;
        uint64_t *copy_hashes = ccnt ? (uint64_t *)calloc(ccnt, sizeof(uint64_t)) : NULL;
        if ((wcnt && (!writes || !write_ds_ids || !write_ds_hashes)) ||
            (ccnt && (!copies || !copy_dst_ids || !copy_hashes)) ||
            !imgs || !bufs || !texs) {
            free(writes); free(copies); free(imgs); free(bufs); free(texs);
            free(write_ds_ids); free(write_ds_hashes); free(copy_dst_ids); free(copy_hashes);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        uint32_t iu = 0u, bu = 0u, tu = 0u;
        bool bad = false;
        VkResult desc_err = VK_ERROR_UNKNOWN;
        for (uint32_t i = 0u; i < wcnt && !bad; ++i) {
            writes[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
            uint64_t ds_id = rr_u64(&r);
            uint64_t ds_raw = 0u;
            if (!uml_vk_ht_lookup_owned(&s->ht, ds_id, UML_VK_HT_DESCRIPTOR_SET, hd->id, &ds_raw, NULL)) { bad = true; break; }
            write_ds_ids[i] = ds_id;
            writes[i].dstSet = (VkDescriptorSet)ds_raw;
            writes[i].dstBinding = rr_u32(&r);
            writes[i].dstArrayElement = rr_u32(&r);
            writes[i].descriptorCount = rr_u32(&r);
            writes[i].descriptorType = (VkDescriptorType)rr_u32(&r);
            uint64_t wh = host_fnv1a64_mix_u64(0u, writes[i].dstBinding);
            wh = host_fnv1a64_mix_u64(wh, ((uint64_t)writes[i].descriptorType << 32) | writes[i].descriptorCount);
            if (writes[i].descriptorType == VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK) {
                bad = true;
                desc_err = VK_ERROR_FEATURE_NOT_PRESENT;
                break;
            }
            uint32_t kind = rr_u32(&r);
            uint32_t dc = writes[i].descriptorCount;
            if (kind == 1u && dc <= VKREM_MAX_DESC_INFOS - iu) {
                writes[i].pImageInfo = &imgs[iu];
                for (uint32_t j = 0u; j < dc; ++j) {
                    uint64_t sid = rr_u64(&r), ivid = rr_u64(&r);
                    uint64_t sraw = 0u, ivraw = 0u;
                    if (!lookup_typed_raw(s, hd->id, sid, UML_VK_HT_SAMPLER, &sraw) ||
                        !lookup_typed_raw(s, hd->id, ivid, UML_VK_HT_IMAGE_VIEW, &ivraw)) { bad = true; break; }
                    imgs[iu].sampler = (VkSampler)sraw;
                    imgs[iu].imageView = (VkImageView)ivraw;
                    imgs[iu].imageLayout = (VkImageLayout)rr_u32(&r);
                    wh = host_fnv1a64_mix_u64(wh, sid ^ (ivid << 1) ^ (uint64_t)imgs[iu].imageLayout);
                    iu++;
                }
            } else if (kind == 2u && dc <= VKREM_MAX_DESC_INFOS - bu) {
                writes[i].pBufferInfo = &bufs[bu];
                for (uint32_t j = 0u; j < dc; ++j) {
                    uint64_t bid = rr_u64(&r);
                    uint64_t braw = 0u;
                    if (!lookup_typed_raw(s, hd->id, bid, UML_VK_HT_BUFFER, &braw)) { bad = true; break; }
                    bufs[bu].buffer = (VkBuffer)braw;
                    bufs[bu].offset = rr_u64(&r);
                    bufs[bu].range = rr_u64(&r);
                    if (!host_check_uniform(s, hd, writes[i].descriptorType, ds_id, writes[i].dstBinding,
                                            bid, bufs[bu].offset, bufs[bu].range)) { bad = true; break; }
                    wh = host_fnv1a64_mix_u64(wh, bid ^ bufs[bu].offset ^ bufs[bu].range);
                    bu++;
                }
            } else if (kind == 3u && dc <= VKREM_MAX_DESC_INFOS - tu) {
                writes[i].pTexelBufferView = &texs[tu];
                for (uint32_t j = 0u; j < dc; ++j) {
                    uint64_t bvid = rr_u64(&r);
                    uint64_t bvraw = 0u;
                    if (!lookup_typed_raw(s, hd->id, bvid, UML_VK_HT_BUFFER_VIEW, &bvraw)) { bad = true; break; }
                    texs[tu++] = (VkBufferView)bvraw;
                    wh = host_fnv1a64_mix_u64(wh, bvid);
                }
            } else {
                bad = true;
            }
            write_ds_hashes[i] = wh;
        }
        for (uint32_t i = 0u; i < ccnt && !bad; ++i) {
            copies[i].sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET;
            uint64_t sid = rr_u64(&r);
            uint64_t sraw = 0u, draw = 0u;
            if (!uml_vk_ht_lookup_owned(&s->ht, sid, UML_VK_HT_DESCRIPTOR_SET, hd->id, &sraw, NULL)) { bad = true; break; }
            copies[i].srcSet = (VkDescriptorSet)sraw;
            copies[i].srcBinding = rr_u32(&r);
            copies[i].srcArrayElement = rr_u32(&r);
            uint64_t did = rr_u64(&r);
            if (!uml_vk_ht_lookup_owned(&s->ht, did, UML_VK_HT_DESCRIPTOR_SET, hd->id, &draw, NULL)) { bad = true; break; }
            copies[i].dstSet = (VkDescriptorSet)draw;
            copies[i].dstBinding = rr_u32(&r);
            copies[i].dstArrayElement = rr_u32(&r);
            copies[i].descriptorCount = rr_u32(&r);
            copy_dst_ids[i] = did;
            copy_hashes[i] = host_fnv1a64_mix_u64(sid, ((uint64_t)copies[i].dstBinding << 32) | copies[i].descriptorCount);
        }
        if (!bad && !r.err) {
            hd->fn.vkUpdateDescriptorSets(hd->dev, wcnt, writes, ccnt, copies);
            for (uint32_t i = 0u; i < wcnt; ++i) host_meta_record_desc_update(hd, write_ds_ids[i], write_ds_hashes[i]);
            for (uint32_t i = 0u; i < ccnt; ++i) host_meta_record_desc_update(hd, copy_dst_ids[i], copy_hashes[i]);
        }
        free(writes); free(copies); free(imgs); free(bufs); free(texs);
        free(write_ds_ids); free(write_ds_hashes); free(copy_dst_ids); free(copy_hashes);
        if (bad || r.err) {
            host_record_first_fail(hd, "update_desc", "parse", 0u, bad ? desc_err : VK_ERROR_UNKNOWN);
            return bad ? desc_err : VK_ERROR_UNKNOWN;
        }
        return VK_SUCCESS;
    }
    case OP_CREATE_DESC_UPDATE_TEMPLATE: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        if (!hd || !hd->fn.vkCreateDescriptorUpdateTemplate) return VK_ERROR_EXTENSION_NOT_PRESENT;
        VkDescriptorUpdateTemplateCreateInfo ci = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_UPDATE_TEMPLATE_CREATE_INFO,
        };
        ci.flags = rr_u32(&r);
        ci.templateType = (VkDescriptorUpdateTemplateType)rr_u32(&r);
        uint64_t dsl_raw = 0u, pl_raw = 0u;
        if (!lookup_typed_raw(s, hd->id, rr_u64(&r), UML_VK_HT_DESCRIPTOR_SET_LAYOUT, &dsl_raw) ||
            !lookup_typed_raw(s, hd->id, rr_u64(&r), UML_VK_HT_PIPELINE_LAYOUT, &pl_raw)) {
            return VK_ERROR_UNKNOWN;
        }
        ci.descriptorSetLayout = (VkDescriptorSetLayout)dsl_raw;
        ci.pipelineBindPoint = (VkPipelineBindPoint)rr_u32(&r);
        ci.pipelineLayout = (VkPipelineLayout)pl_raw;
        ci.set = rr_u32(&r);
        uint32_t ecnt = rr_u32(&r);
        if (r.err || ecnt == 0u || ecnt > VKREM_MAX_DESC_BINDINGS) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkDescriptorUpdateTemplateEntry *entries =
            (VkDescriptorUpdateTemplateEntry *)calloc(ecnt, sizeof(*entries));
        if (!entries) return VK_ERROR_OUT_OF_HOST_MEMORY;
        size_t max_end = 0u;
        for (uint32_t i = 0u; i < ecnt; ++i) {
            entries[i].dstBinding = rr_u32(&r);
            entries[i].dstArrayElement = rr_u32(&r);
            entries[i].descriptorCount = rr_u32(&r);
            entries[i].descriptorType = (VkDescriptorType)rr_u32(&r);
            entries[i].offset = (size_t)rr_u64(&r);
            entries[i].stride = (size_t)rr_u64(&r);
            if (entries[i].descriptorType == VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK) {
                uint32_t bad_type = (uint32_t)entries[i].descriptorType;
                free(entries);
                host_record_first_fail(hd, "create_desc_tpl", "type", bad_type, VK_ERROR_FEATURE_NOT_PRESENT);
                return VK_ERROR_FEATURE_NOT_PRESENT;
            }
            if (entries[i].descriptorCount > VKREM_MAX_DESC_INFOS || entries[i].offset > VKREM_MAX_PAYLOAD_BYTES ||
                entries[i].stride > 4096u ||
                (entries[i].descriptorCount > 1u && entries[i].stride == 0u)) {
                free(entries);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            size_t item_sz = sizeof(VkDescriptorImageInfo) > sizeof(VkDescriptorBufferInfo)
                                 ? sizeof(VkDescriptorImageInfo)
                                 : sizeof(VkDescriptorBufferInfo);
            size_t end = entries[i].offset + (size_t)entries[i].descriptorCount *
                                                 (entries[i].stride ? entries[i].stride : item_sz);
            if (end > max_end) max_end = end;
        }
        if (r.err || max_end > VKREM_MAX_PAYLOAD_BYTES) {
            free(entries);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        ci.descriptorUpdateEntryCount = ecnt;
        ci.pDescriptorUpdateEntries = entries;
        VkDescriptorUpdateTemplate tpl = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateDescriptorUpdateTemplate(hd->dev, &ci, NULL, &tpl);
        if (vr != VK_SUCCESS) {
            free(entries);
            return vr;
        }
        HostUpdateTemplate *ut = (HostUpdateTemplate *)calloc(1u, sizeof(HostUpdateTemplate));
        if (!ut) {
            if (hd->fn.vkDestroyDescriptorUpdateTemplate) {
                hd->fn.vkDestroyDescriptorUpdateTemplate(hd->dev, tpl, NULL);
            }
            free(entries);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        ut->entry_count = ecnt;
        ut->entries = entries;
        ut->data_size = max_end;
        uint64_t id = session_ht_insert(s, UML_VK_HT_DESCRIPTOR_UPDATE_TEMPLATE, hd->id, (uint64_t)tpl, ut);
        if (id == 0u) {
            if (hd->fn.vkDestroyDescriptorUpdateTemplate) {
                hd->fn.vkDestroyDescriptorUpdateTemplate(hd->dev, tpl, NULL);
            }
            free(entries);
            free(ut);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        rb_u64(resp, id);
        return VK_SUCCESS;
    }
    case OP_DESTROY_DESC_UPDATE_TEMPLATE: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        uint64_t raw = 0u;
        void *aux = NULL;
        if (hd && session_ht_remove_owned(s, id, UML_VK_HT_DESCRIPTOR_UPDATE_TEMPLATE, hd->id, &raw, &aux)) {
            if (raw && hd->fn.vkDestroyDescriptorUpdateTemplate) {
                hd->fn.vkDestroyDescriptorUpdateTemplate(hd->dev, (VkDescriptorUpdateTemplate)raw, NULL);
            }
            if (aux) {
                HostUpdateTemplate *ut = (HostUpdateTemplate *)aux;
                free(ut->entries);
                free(ut);
            }
        }
        return VK_SUCCESS;
    }
    case OP_UPDATE_DESC_SET_WITH_TEMPLATE: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t ds_id = rr_u64(&r);
        uint64_t ds_raw = 0u, tpl_raw = 0u;
        void *tpl_aux = NULL;
        if (!hd || !hd->fn.vkUpdateDescriptorSetWithTemplate ||
            !uml_vk_ht_lookup_owned(&s->ht, ds_id, UML_VK_HT_DESCRIPTOR_SET, hd->id, &ds_raw, NULL) ||
            !uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_DESCRIPTOR_UPDATE_TEMPLATE, hd->id, &tpl_raw, &tpl_aux) ||
            !tpl_aux) {
            return VK_ERROR_DEVICE_LOST;
        }
        HostUpdateTemplate *ut = (HostUpdateTemplate *)tpl_aux;
        uint32_t data_sz = rr_u32(&r);
        if (r.err || data_sz > VKREM_MAX_PAYLOAD_BYTES || data_sz < ut->data_size) {
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        const uint8_t *wire_data = rr_view(&r, data_sz);
        if (!wire_data && data_sz > 0u) return VK_ERROR_UNKNOWN;
        uint8_t *local = (uint8_t *)malloc(data_sz ? data_sz : 1u);
        if (!local) return VK_ERROR_OUT_OF_HOST_MEMORY;
        if (data_sz > 0u) memcpy(local, wire_data, data_sz);

        /* Translate guest handle IDs inside template slots using aligned memcpy (zero unaligned UB) */
        bool bad = false;
        for (uint32_t i = 0u; i < ut->entry_count && !bad; ++i) {
            const VkDescriptorUpdateTemplateEntry *e = &ut->entries[i];
            if (e->descriptorCount > 1u && e->stride == 0u) {
                bad = true;
                break;
            }
            for (uint32_t j = 0u; j < e->descriptorCount && !bad; ++j) {
                size_t off = e->offset + (size_t)j * e->stride;
                switch (e->descriptorType) {
                case VK_DESCRIPTOR_TYPE_SAMPLER:
                case VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER:
                case VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE:
                case VK_DESCRIPTOR_TYPE_STORAGE_IMAGE:
                case VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT: {
                    if (off > data_sz || sizeof(VkDescriptorImageInfo) > data_sz - off) { bad = true; break; }
                    VkDescriptorImageInfo ii;
                    memcpy(&ii, local + off, sizeof(ii));
                    uint64_t sraw = 0u, ivraw = 0u;
                    if (!lookup_typed_raw(s, hd->id, (uint64_t)ii.sampler, UML_VK_HT_SAMPLER, &sraw) ||
                        !lookup_typed_raw(s, hd->id, (uint64_t)ii.imageView, UML_VK_HT_IMAGE_VIEW, &ivraw)) {
                        bad = true; break;
                    }
                    ii.sampler = (VkSampler)sraw;
                    ii.imageView = (VkImageView)ivraw;
                    memcpy(local + off, &ii, sizeof(ii));
                    break;
                }
                case VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER:
                case VK_DESCRIPTOR_TYPE_STORAGE_BUFFER:
                case VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC:
                case VK_DESCRIPTOR_TYPE_STORAGE_BUFFER_DYNAMIC: {
                    if (off > data_sz || sizeof(VkDescriptorBufferInfo) > data_sz - off) { bad = true; break; }
                    VkDescriptorBufferInfo bi;
                    memcpy(&bi, local + off, sizeof(bi));
                    uint64_t braw = 0u;
                    if (!lookup_typed_raw(s, hd->id, (uint64_t)bi.buffer, UML_VK_HT_BUFFER, &braw)) {
                        bad = true; break;
                    }
                    if (!host_check_uniform(s, hd, e->descriptorType, ds_id, e->dstBinding,
                                            (uint64_t)bi.buffer, bi.offset, bi.range)) { bad = true; break; }
                    bi.buffer = (VkBuffer)braw;
                    memcpy(local + off, &bi, sizeof(bi));
                    break;
                }
                case VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER:
                case VK_DESCRIPTOR_TYPE_STORAGE_TEXEL_BUFFER: {
                    if (off > data_sz || sizeof(VkBufferView) > data_sz - off) { bad = true; break; }
                    VkBufferView bv = VK_NULL_HANDLE;
                    memcpy(&bv, local + off, sizeof(bv));
                    uint64_t bvraw = 0u;
                    if (!lookup_typed_raw(s, hd->id, (uint64_t)bv, UML_VK_HT_BUFFER_VIEW, &bvraw)) {
                        bad = true; break;
                    }
                    bv = (VkBufferView)bvraw;
                    memcpy(local + off, &bv, sizeof(bv));
                    break;
                }
                default:
                    bad = true;
                    break;
                }
            }
        }
        if (!bad) {
            hd->fn.vkUpdateDescriptorSetWithTemplate(
                hd->dev, (VkDescriptorSet)ds_raw, (VkDescriptorUpdateTemplate)tpl_raw, local);
            host_meta_record_desc_update(hd, ds_id, data_sz ? host_fnv1a64(wire_data, data_sz) : 0u);
        }
        free(local);
        return bad ? VK_ERROR_UNKNOWN : VK_SUCCESS;
    }
    case OP_CREATE_RENDER_PASS: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint32_t flags = rr_u32(&r), acnt = rr_u32(&r), scnt = rr_u32(&r), dcnt = rr_u32(&r);
        if (r.err || !hd || !hd->fn.vkCreateRenderPass ||
            acnt > VKREM_MAX_ATTACHMENTS || scnt > VKREM_MAX_SUBPASSES || dcnt > VKREM_MAX_SUBPASS_DEPS) {
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        VkAttachmentDescription atts[VKREM_MAX_ATTACHMENTS];
        VkSubpassDescription subs[VKREM_MAX_SUBPASSES];
        VkSubpassDependency deps[VKREM_MAX_SUBPASS_DEPS];
        VkAttachmentReference refs[VKREM_MAX_ATTACHMENT_REFS];
        uint32_t pres[VKREM_MAX_PRESERVE_REFS];
        uint32_t ref_u = 0u, pre_u = 0u;
        memset(subs, 0, sizeof(subs));
        if (acnt > 0u) rr_read(&r, atts, (size_t)acnt * sizeof(VkAttachmentDescription));
        for (uint32_t i = 0u; i < scnt; ++i) {
            subs[i].flags = rr_u32(&r);
            subs[i].pipelineBindPoint = (VkPipelineBindPoint)rr_u32(&r);
            uint32_t ic = rr_u32(&r), cc = rr_u32(&r), has_res = rr_u32(&r), has_ds = rr_u32(&r), pc = rr_u32(&r);
            if (r.err) return VK_ERROR_UNKNOWN;
            if (ic > VKREM_MAX_ATTACHMENT_REFS - ref_u) return VK_ERROR_OUT_OF_HOST_MEMORY;
            if (ic > 0u) {
                subs[i].inputAttachmentCount = ic;
                subs[i].pInputAttachments = &refs[ref_u];
                rr_read(&r, &refs[ref_u], (size_t)ic * sizeof(VkAttachmentReference));
                ref_u += ic;
            }
            if (cc > VKREM_MAX_ATTACHMENT_REFS - ref_u) return VK_ERROR_OUT_OF_HOST_MEMORY;
            if (cc > 0u) {
                subs[i].colorAttachmentCount = cc;
                subs[i].pColorAttachments = &refs[ref_u];
                rr_read(&r, &refs[ref_u], (size_t)cc * sizeof(VkAttachmentReference));
                ref_u += cc;
            }
            if (has_res && cc > 0u) {
                if (cc > VKREM_MAX_ATTACHMENT_REFS - ref_u) return VK_ERROR_OUT_OF_HOST_MEMORY;
                subs[i].pResolveAttachments = &refs[ref_u];
                rr_read(&r, &refs[ref_u], (size_t)cc * sizeof(VkAttachmentReference));
                ref_u += cc;
            }
            if (has_ds) {
                if (1u > VKREM_MAX_ATTACHMENT_REFS - ref_u) return VK_ERROR_OUT_OF_HOST_MEMORY;
                subs[i].pDepthStencilAttachment = &refs[ref_u];
                rr_read(&r, &refs[ref_u], sizeof(VkAttachmentReference));
                ref_u += 1u;
            }
            if (pc > VKREM_MAX_PRESERVE_REFS - pre_u) return VK_ERROR_OUT_OF_HOST_MEMORY;
            if (pc > 0u) {
                subs[i].preserveAttachmentCount = pc;
                subs[i].pPreserveAttachments = &pres[pre_u];
                rr_read(&r, &pres[pre_u], (size_t)pc * sizeof(uint32_t));
                pre_u += pc;
            }
        }
        if (dcnt > 0u) rr_read(&r, deps, (size_t)dcnt * sizeof(VkSubpassDependency));
        if (r.err) return VK_ERROR_UNKNOWN;
        uint32_t clear_override_mask = 0u;
        if (hd->diag_force_load_clear) {
            for (uint32_t i = 0u; i < acnt && i < 32u; ++i) {
                if (atts[i].loadOp == VK_ATTACHMENT_LOAD_OP_DONT_CARE &&
                    !host_fmt_is_depth_stencil(atts[i].format)) {
                    atts[i].loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
                    clear_override_mask |= (1u << i);
                }
            }
        }
        VkRenderPassCreateInfo ci = {
            .sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO,
            .flags = flags, .attachmentCount = acnt, .pAttachments = acnt ? atts : NULL,
            .subpassCount = scnt, .pSubpasses = scnt ? subs : NULL,
            .dependencyCount = dcnt, .pDependencies = dcnt ? deps : NULL,
        };
        VkRenderPass rp = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateRenderPass(hd->dev, &ci, NULL, &rp);
        if (vr == VK_SUCCESS) {
            uint64_t id = session_ht_insert(s, UML_VK_HT_RENDER_PASS, hd->id, (uint64_t)rp,
                                            (void *)(uintptr_t)clear_override_mask);
            if (id == 0u) {
                if (hd->fn.vkDestroyRenderPass) hd->fn.vkDestroyRenderPass(hd->dev, rp, NULL);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            host_meta_record_rp_ex(hd, id, acnt,
                                   acnt ? (uint32_t)atts[0].format : 0u,
                                   acnt ? (uint32_t)atts[0].loadOp : 0u,
                                   acnt ? (uint32_t)atts[0].storeOp : 0u,
                                   acnt ? (uint32_t)atts[0].initialLayout : 0u,
                                   acnt ? (uint32_t)atts[0].finalLayout : 0u,
                                   clear_override_mask, !flags && acnt == 1 && scnt == 1 &&
                                   !atts[0].flags && atts[0].samples == VK_SAMPLE_COUNT_1_BIT &&
                                   !subs[0].flags && !subs[0].inputAttachmentCount &&
                                   !subs[0].pDepthStencilAttachment && !subs[0].pResolveAttachments &&
                                   subs[0].colorAttachmentCount == 1 && !subs[0].pColorAttachments[0].attachment &&
                                   subs[0].pColorAttachments[0].layout == atts[0].initialLayout);
            rb_u64(resp, id);
        }
        return vr;
    }
    case OP_CREATE_RENDER_PASS2: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint32_t flags = rr_u32(&r), acnt = rr_u32(&r), scnt = rr_u32(&r), dcnt = rr_u32(&r), ccnt = rr_u32(&r);
        if (r.err || !hd || !hd->fn.vkCreateRenderPass2KHR ||
            acnt > VKREM_MAX_ATTACHMENTS || scnt > VKREM_MAX_SUBPASSES ||
            dcnt > VKREM_MAX_SUBPASS_DEPS || ccnt > VKREM_MAX_ATTACHMENTS) {
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        VkAttachmentDescription2 atts[VKREM_MAX_ATTACHMENTS];
        VkSubpassDescription2 subs[VKREM_MAX_SUBPASSES];
        VkSubpassDependency2 deps[VKREM_MAX_SUBPASS_DEPS];
        VkAttachmentReference2 refs[VKREM_MAX_ATTACHMENT_REFS];
        uint32_t pres[VKREM_MAX_PRESERVE_REFS], corrs[VKREM_MAX_ATTACHMENTS];
        uint32_t ref_u = 0u, pre_u = 0u;
        memset(atts, 0, sizeof(atts));
        memset(subs, 0, sizeof(subs));
        memset(deps, 0, sizeof(deps));
        memset(refs, 0, sizeof(refs));
        for (uint32_t i = 0u; i < acnt; ++i) {
            rr_read(&r, &atts[i], sizeof(VkAttachmentDescription2));
            atts[i].sType = VK_STRUCTURE_TYPE_ATTACHMENT_DESCRIPTION_2;
            atts[i].pNext = NULL;
        }
        for (uint32_t i = 0u; i < scnt; ++i) {
            subs[i].sType = VK_STRUCTURE_TYPE_SUBPASS_DESCRIPTION_2;
            subs[i].flags = rr_u32(&r);
            subs[i].pipelineBindPoint = (VkPipelineBindPoint)rr_u32(&r);
            subs[i].viewMask = rr_u32(&r);
            uint32_t ic = rr_u32(&r), cc = rr_u32(&r), has_res = rr_u32(&r), has_ds = rr_u32(&r), pc = rr_u32(&r);
            if (r.err) return VK_ERROR_UNKNOWN;
            if (ic > VKREM_MAX_ATTACHMENT_REFS - ref_u) return VK_ERROR_OUT_OF_HOST_MEMORY;
            if (ic > 0u) {
                subs[i].inputAttachmentCount = ic;
                subs[i].pInputAttachments = &refs[ref_u];
                rr_read(&r, &refs[ref_u], (size_t)ic * sizeof(VkAttachmentReference2));
                for (uint32_t j = 0u; j < ic; ++j) {
                    refs[ref_u + j].sType = VK_STRUCTURE_TYPE_ATTACHMENT_REFERENCE_2;
                    refs[ref_u + j].pNext = NULL;
                }
                ref_u += ic;
            }
            if (cc > VKREM_MAX_ATTACHMENT_REFS - ref_u) return VK_ERROR_OUT_OF_HOST_MEMORY;
            if (cc > 0u) {
                subs[i].colorAttachmentCount = cc;
                subs[i].pColorAttachments = &refs[ref_u];
                rr_read(&r, &refs[ref_u], (size_t)cc * sizeof(VkAttachmentReference2));
                for (uint32_t j = 0u; j < cc; ++j) {
                    refs[ref_u + j].sType = VK_STRUCTURE_TYPE_ATTACHMENT_REFERENCE_2;
                    refs[ref_u + j].pNext = NULL;
                }
                ref_u += cc;
            }
            if (has_res && cc > 0u) {
                if (cc > VKREM_MAX_ATTACHMENT_REFS - ref_u) return VK_ERROR_OUT_OF_HOST_MEMORY;
                subs[i].pResolveAttachments = &refs[ref_u];
                rr_read(&r, &refs[ref_u], (size_t)cc * sizeof(VkAttachmentReference2));
                for (uint32_t j = 0u; j < cc; ++j) {
                    refs[ref_u + j].sType = VK_STRUCTURE_TYPE_ATTACHMENT_REFERENCE_2;
                    refs[ref_u + j].pNext = NULL;
                }
                ref_u += cc;
            }
            if (has_ds) {
                if (1u > VKREM_MAX_ATTACHMENT_REFS - ref_u) return VK_ERROR_OUT_OF_HOST_MEMORY;
                subs[i].pDepthStencilAttachment = &refs[ref_u];
                rr_read(&r, &refs[ref_u], sizeof(VkAttachmentReference2));
                refs[ref_u].sType = VK_STRUCTURE_TYPE_ATTACHMENT_REFERENCE_2;
                refs[ref_u].pNext = NULL;
                ref_u += 1u;
            }
            if (pc > VKREM_MAX_PRESERVE_REFS - pre_u) return VK_ERROR_OUT_OF_HOST_MEMORY;
            if (pc > 0u) {
                subs[i].preserveAttachmentCount = pc;
                subs[i].pPreserveAttachments = &pres[pre_u];
                rr_read(&r, &pres[pre_u], (size_t)pc * sizeof(uint32_t));
                pre_u += pc;
            }
        }
        for (uint32_t i = 0u; i < dcnt; ++i) {
            rr_read(&r, &deps[i], sizeof(VkSubpassDependency2));
            deps[i].sType = VK_STRUCTURE_TYPE_SUBPASS_DEPENDENCY_2;
            deps[i].pNext = NULL;
        }
        if (ccnt > 0u) rr_read(&r, corrs, (size_t)ccnt * sizeof(uint32_t));
        if (r.err) return VK_ERROR_UNKNOWN;
        uint32_t clear_override_mask = 0u;
        if (hd->diag_force_load_clear) {
            for (uint32_t i = 0u; i < acnt && i < 32u; ++i) {
                if (atts[i].loadOp == VK_ATTACHMENT_LOAD_OP_DONT_CARE &&
                    !host_fmt_is_depth_stencil(atts[i].format)) {
                    atts[i].loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
                    clear_override_mask |= (1u << i);
                }
            }
        }
        VkRenderPassCreateInfo2 ci = {
            .sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO_2,
            .flags = flags, .attachmentCount = acnt, .pAttachments = acnt ? atts : NULL,
            .subpassCount = scnt, .pSubpasses = scnt ? subs : NULL,
            .dependencyCount = dcnt, .pDependencies = dcnt ? deps : NULL,
            .correlatedViewMaskCount = ccnt, .pCorrelatedViewMasks = ccnt ? corrs : NULL,
        };
        VkRenderPass rp = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateRenderPass2KHR(hd->dev, &ci, NULL, &rp);
        if (vr == VK_SUCCESS) {
            uint64_t id = session_ht_insert(s, UML_VK_HT_RENDER_PASS, hd->id, (uint64_t)rp,
                                            (void *)(uintptr_t)clear_override_mask);
            if (id == 0u) {
                if (hd->fn.vkDestroyRenderPass) hd->fn.vkDestroyRenderPass(hd->dev, rp, NULL);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            host_meta_record_rp_ex(hd, id, acnt,
                                   acnt ? (uint32_t)atts[0].format : 0u,
                                   acnt ? (uint32_t)atts[0].loadOp : 0u,
                                   acnt ? (uint32_t)atts[0].storeOp : 0u,
                                   acnt ? (uint32_t)atts[0].initialLayout : 0u,
                                   acnt ? (uint32_t)atts[0].finalLayout : 0u,
                                   clear_override_mask, !flags && acnt == 1 && scnt == 1 &&
                                   !atts[0].flags && atts[0].samples == VK_SAMPLE_COUNT_1_BIT &&
                                   !subs[0].flags && !subs[0].viewMask && !subs[0].inputAttachmentCount &&
                                   !subs[0].pDepthStencilAttachment && !subs[0].pResolveAttachments &&
                                   subs[0].colorAttachmentCount == 1 && !subs[0].pColorAttachments[0].attachment &&
                                   subs[0].pColorAttachments[0].layout == atts[0].initialLayout);
            rb_u64(resp, id);
        }
        return vr;
    }
    case OP_DESTROY_RENDER_PASS: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        uint64_t raw = 0u;
        if (hd && session_ht_remove_owned(s, id, UML_VK_HT_RENDER_PASS, hd->id, &raw, NULL) &&
            raw && hd->fn.vkDestroyRenderPass) {
            hd->fn.vkDestroyRenderPass(hd->dev, (VkRenderPass)raw, NULL);
        }
        return VK_SUCCESS;
    }
    case OP_GET_RENDER_AREA_GRANULARITY: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t rp_raw = 0u;
        VkExtent2D ext = {1u, 1u};
        if (hd && hd->fn.vkGetRenderAreaGranularity &&
            uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_RENDER_PASS, hd->id, &rp_raw, NULL)) {
            hd->fn.vkGetRenderAreaGranularity(hd->dev, (VkRenderPass)rp_raw, &ext);
        }
        rb_write(resp, &ext, sizeof(ext));
        return VK_SUCCESS;
    }
    case OP_CREATE_FRAMEBUFFER: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        if (!hd || !hd->fn.vkCreateFramebuffer) return VK_ERROR_DEVICE_LOST;
        uint32_t flags = rr_u32(&r);
        uint64_t rp_raw = 0u;
        if (!uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_RENDER_PASS, hd->id, &rp_raw, NULL)) return VK_ERROR_UNKNOWN;
        uint32_t acnt = rr_u32(&r);
        uint32_t w = rr_u32(&r), h = rr_u32(&r), layers = rr_u32(&r);
        if (r.err || acnt > VKREM_MAX_ATTACHMENTS) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkImageView views[VKREM_MAX_ATTACHMENTS];
        uint64_t view_ids[VKREM_MAX_ATTACHMENTS];
        memset(view_ids, 0, sizeof(view_ids));
        for (uint32_t i = 0u; i < acnt; ++i) {
            uint64_t iv_id = rr_u64(&r);
            uint64_t iv_raw = 0u;
            if (!lookup_typed_raw(s, hd->id, iv_id, UML_VK_HT_IMAGE_VIEW, &iv_raw)) return VK_ERROR_UNKNOWN;
            views[i] = (VkImageView)iv_raw;
            view_ids[i] = iv_id;
        }
        uint32_t imageless_cnt = rr_u32(&r);
        if (r.err || imageless_cnt > VKREM_MAX_ATTACHMENTS) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkFramebufferAttachmentImageInfo infos[VKREM_MAX_ATTACHMENTS];
        VkFormat fmts[VKREM_MAX_ATTACHMENTS][16];
        VkFramebufferAttachmentsCreateInfo faci = {
            .sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_ATTACHMENTS_CREATE_INFO,
        };
        if (imageless_cnt > 0u) {
            for (uint32_t i = 0u; i < imageless_cnt; ++i) {
                memset(&infos[i], 0, sizeof(infos[i]));
                infos[i].sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_ATTACHMENT_IMAGE_INFO;
                infos[i].flags = rr_u32(&r);
                infos[i].usage = rr_u32(&r);
                infos[i].width = rr_u32(&r);
                infos[i].height = rr_u32(&r);
                infos[i].layerCount = rr_u32(&r);
                infos[i].viewFormatCount = rr_u32(&r);
                if (r.err || infos[i].viewFormatCount > 16u) return VK_ERROR_OUT_OF_HOST_MEMORY;
                if (infos[i].viewFormatCount > 0u) {
                    rr_read(&r, fmts[i], (size_t)infos[i].viewFormatCount * sizeof(VkFormat));
                    infos[i].pViewFormats = fmts[i];
                }
            }
            faci.attachmentImageInfoCount = imageless_cnt;
            faci.pAttachmentImageInfos = infos;
        }
        if (r.err) return VK_ERROR_UNKNOWN;
        VkFramebufferCreateInfo ci = {
            .sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO,
            .pNext = imageless_cnt ? &faci : NULL,
            .flags = flags, .renderPass = (VkRenderPass)rp_raw,
            .attachmentCount = acnt, .pAttachments = (acnt && !imageless_cnt) ? views : NULL,
            .width = w, .height = h, .layers = layers,
        };
        VkFramebuffer fb = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateFramebuffer(hd->dev, &ci, NULL, &fb);
        if (vr == VK_SUCCESS) {
            uint64_t id = session_ht_insert(s, UML_VK_HT_FRAMEBUFFER, hd->id, (uint64_t)fb, NULL);
            if (id == 0u) {
                if (hd->fn.vkDestroyFramebuffer) hd->fn.vkDestroyFramebuffer(hd->dev, fb, NULL);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            host_meta_record_fb(hd, id, w, h, layers, imageless_cnt ? 0u : acnt, view_ids);
            rb_u64(resp, id);
        }
        return vr;
    }
    case OP_DESTROY_FRAMEBUFFER: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        uint64_t raw = 0u;
        if (hd && session_ht_remove_owned(s, id, UML_VK_HT_FRAMEBUFFER, hd->id, &raw, NULL) &&
            raw && hd->fn.vkDestroyFramebuffer) {
            hd->fn.vkDestroyFramebuffer(hd->dev, (VkFramebuffer)raw, NULL);
        }
        return VK_SUCCESS;
    }
    case OP_CREATE_PIPELINE_CACHE: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        if (!hd || !hd->fn.vkCreatePipelineCache) return VK_ERROR_DEVICE_LOST;
        uint32_t flags = rr_u32(&r), sz = rr_u32(&r);
        if (r.err || sz > VKREM_MAX_PIPELINE_CACHE_BYTES) return VK_ERROR_OUT_OF_HOST_MEMORY;
        const uint8_t *init = sz ? rr_view(&r, sz) : NULL;
        if (r.err) return VK_ERROR_UNKNOWN;
        VkPipelineCacheCreateInfo ci = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO,
            .flags = flags, .initialDataSize = sz, .pInitialData = init,
        };
        VkPipelineCache pc = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreatePipelineCache(hd->dev, &ci, NULL, &pc);
        if (vr == VK_SUCCESS) {
            uint64_t id = session_ht_insert(s, UML_VK_HT_PIPELINE_CACHE, hd->id, (uint64_t)pc, NULL);
            if (id == 0u) {
                if (hd->fn.vkDestroyPipelineCache) hd->fn.vkDestroyPipelineCache(hd->dev, pc, NULL);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            rb_u64(resp, id);
        }
        return vr;
    }
    case OP_DESTROY_PIPELINE_CACHE: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        uint64_t raw = 0u;
        if (hd && session_ht_remove_owned(s, id, UML_VK_HT_PIPELINE_CACHE, hd->id, &raw, NULL) &&
            raw && hd->fn.vkDestroyPipelineCache) {
            hd->fn.vkDestroyPipelineCache(hd->dev, (VkPipelineCache)raw, NULL);
        }
        return VK_SUCCESS;
    }
    case OP_GET_PIPELINE_CACHE_DATA: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t pc_raw = 0u;
        if (!hd || !hd->fn.vkGetPipelineCacheData ||
            !uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_PIPELINE_CACHE, hd->id, &pc_raw, NULL)) {
            return VK_ERROR_DEVICE_LOST;
        }
        size_t sz = 0u;
        VkResult vr = hd->fn.vkGetPipelineCacheData(hd->dev, (VkPipelineCache)pc_raw, &sz, NULL);
        if (vr != VK_SUCCESS) return vr;
        if (sz > VKREM_MAX_PIPELINE_CACHE_BYTES) return VK_ERROR_OUT_OF_HOST_MEMORY;
        uint8_t *buf = sz ? (uint8_t *)malloc(sz) : NULL;
        if (sz && !buf) return VK_ERROR_OUT_OF_HOST_MEMORY;
        vr = hd->fn.vkGetPipelineCacheData(hd->dev, (VkPipelineCache)pc_raw, &sz, buf);
        if (vr == VK_SUCCESS) {
            rb_u32(resp, (uint32_t)sz);
            if (sz > 0u) rb_write(resp, buf, sz);
        }
        free(buf);
        return vr;
    }
    case OP_MERGE_PIPELINE_CACHES: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t dst_raw = 0u;
        if (!hd || !hd->fn.vkMergePipelineCaches ||
            !uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_PIPELINE_CACHE, hd->id, &dst_raw, NULL)) {
            return VK_ERROR_DEVICE_LOST;
        }
        uint32_t cnt = rr_u32(&r);
        if (r.err || cnt > 64u) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkPipelineCache srcs[64];
        for (uint32_t i = 0u; i < cnt; ++i) {
            uint64_t raw = 0u;
            if (!uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_PIPELINE_CACHE, hd->id, &raw, NULL)) return VK_ERROR_UNKNOWN;
            srcs[i] = (VkPipelineCache)raw;
        }
        if (r.err) return VK_ERROR_UNKNOWN;
        return hd->fn.vkMergePipelineCaches(hd->dev, (VkPipelineCache)dst_raw, cnt, cnt ? srcs : NULL);
    }
    case OP_CREATE_GRAPHICS_PIPELINES: {
        if (!clip_wire && (req_flags & VKREM_FLAG_PIPELINE_DEPTH_CLIP)) return VK_ERROR_FEATURE_NOT_PRESENT;
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t cache_raw = 0u;
        if (!hd || !hd->fn.vkCreateGraphicsPipelines ||
            !lookup_typed_raw(s, hd->id, rr_u64(&r), UML_VK_HT_PIPELINE_CACHE, &cache_raw)) {
            return VK_ERROR_DEVICE_LOST;
        }
        uint32_t cnt = rr_u32(&r);
        if (r.err || cnt == 0u || cnt > VKREM_MAX_PIPELINE_BATCH) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkGraphicsPipelineCreateInfo gpcis[VKREM_MAX_PIPELINE_BATCH];
        VkPipelineRenderingCreateInfo rendering[VKREM_MAX_PIPELINE_BATCH] = {0};
        VkPipelineRasterizationDepthClipStateCreateInfoEXT clip_rs[VKREM_MAX_PIPELINE_BATCH] = {0};
        VkPipelineViewportDepthClipControlCreateInfoEXT clip_vp[VKREM_MAX_PIPELINE_BATCH] = {0};
        VkFormat colors[VKREM_MAX_PIPELINE_BATCH][VKREM_MAX_ATTACHMENTS];
        uint64_t pipe_vs_hash[VKREM_MAX_PIPELINE_BATCH] = {0};
        uint64_t pipe_fs_hash[VKREM_MAX_PIPELINE_BATCH] = {0};
        bool pipe_blend[VKREM_MAX_PIPELINE_BATCH] = {false};
        bool pipe_over[VKREM_MAX_PIPELINE_BATCH] = {false};
        bool toggled[VKREM_MAX_PIPELINE_BATCH] = {false};
        VkPipelineCreateFlags old_flags[VKREM_MAX_PIPELINE_BATCH] = {0};
        bool pipe_depth[VKREM_MAX_PIPELINE_BATCH] = {false};
        memset(gpcis, 0, sizeof(gpcis));
        TempArena ta = {0};
        bool ok = true;

        for (uint32_t i = 0u; i < cnt && ok; ++i) {
            VkGraphicsPipelineCreateInfo *g = &gpcis[i];
            g->sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO;
            uint32_t mask = clip_wire ? rr_u32(&r) : 0u;
            if (r.err || (mask & ~hd->depth_clip_extensions)) { ok = false; break; }
            if (mask & VKREM_CLIP_RASTER) {
                clip_rs[i].sType = VKREM_DEPTH_CLIP_ENABLE_STYPE;
                clip_rs[i].flags = rr_u32(&r);
                clip_rs[i].depthClipEnable = rr_u32(&r);
                if (r.err || clip_rs[i].flags || clip_rs[i].depthClipEnable > VK_TRUE) { ok = false; break; }
            }
            if (mask & VKREM_CLIP_VIEWPORT) {
                clip_vp[i].sType = VKREM_DEPTH_CLIP_CONTROL_STYPE;
                clip_vp[i].negativeOneToOne = rr_u32(&r);
                if (r.err || clip_vp[i].negativeOneToOne > VK_TRUE ||
                    (clip_vp[i].negativeOneToOne && !hd->depth_clip_control)) { ok = false; break; }
            }
            if ((req_flags & VKREM_FLAG_PIPELINE_RENDERING) && rr_u32(&r)) {
                /* Rebuild from values only. No guest pointers reach the driver. */
                VkPipelineRenderingCreateInfo *ri = &rendering[i];
                ri->sType = VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO;
                ri->viewMask = rr_u32(&r);
                ri->colorAttachmentCount = rr_u32(&r);
                if (r.err || ri->colorAttachmentCount > VKREM_MAX_ATTACHMENTS) {
                    ok = false;
                    break;
                }
                for (uint32_t j = 0; j < ri->colorAttachmentCount; ++j)
                    colors[i][j] = (VkFormat)rr_u32(&r);
                ri->pColorAttachmentFormats = ri->colorAttachmentCount ? colors[i] : NULL;
                ri->depthAttachmentFormat = (VkFormat)rr_u32(&r);
                ri->stencilAttachmentFormat = (VkFormat)rr_u32(&r);
                g->pNext = ri;
            }
            g->flags = rr_u32(&r);
            uint32_t sc = rr_u32(&r);
            if (r.err || sc > VKREM_MAX_PIPELINE_STAGES) { ok = false; break; }
            VkPipelineShaderStageCreateInfo *stages =
                (VkPipelineShaderStageCreateInfo *)calloc(sc ? sc : 1u, sizeof(*stages));
            if (!ta_track(&ta, stages)) { ok = false; break; }
            for (uint32_t j = 0u; j < sc && ok; ++j) {
                stages[j].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
                stages[j].flags = rr_u32(&r);
                stages[j].stage = (VkShaderStageFlagBits)rr_u32(&r);
                uint64_t sm_id = rr_u64(&r);
                uint64_t sm_raw = 0u;
                if (!lookup_typed_raw(s, hd->id, sm_id, UML_VK_HT_SHADER_MODULE, &sm_raw)) { ok = false; break; }
                stages[j].module = (VkShaderModule)sm_raw;
                if (hd->trace_sync || hd->diag_skip_fs_hash != 0u) {
                    uint64_t sh = host_meta_lookup_sm_hash(hd, sm_id);
                    if (stages[j].stage == VK_SHADER_STAGE_VERTEX_BIT) pipe_vs_hash[i] = sh;
                    else if (stages[j].stage == VK_SHADER_STAGE_FRAGMENT_BIT) pipe_fs_hash[i] = sh;
                }
                char *nm = rr_str_dup(&r);
                if (nm && !ta_track(&ta, nm)) { ok = false; break; }
                stages[j].pName = nm ? nm : "main";
                if (rr_u32(&r)) {
                    VkSpecializationInfo *si = (VkSpecializationInfo *)calloc(1u, sizeof(*si));
                    if (!ta_track(&ta, si)) { ok = false; break; }
                    si->mapEntryCount = rr_u32(&r);
                    si->dataSize = rr_u32(&r);
                    if (r.err || si->mapEntryCount > VKREM_MAX_SPEC_ENTRIES ||
                        si->dataSize > VKREM_MAX_SPEC_DATA_BYTES) { ok = false; break; }
                    if (si->mapEntryCount > 0u) {
                        VkSpecializationMapEntry *me =
                            (VkSpecializationMapEntry *)malloc((size_t)si->mapEntryCount * sizeof(*me));
                        if (!ta_track(&ta, me)) { ok = false; break; }
                        rr_read(&r, me, (size_t)si->mapEntryCount * sizeof(*me));
                        si->pMapEntries = me;
                    }
                    void *sd = malloc(si->dataSize ? si->dataSize : 1u);
                    if (!ta_track(&ta, sd)) { ok = false; break; }
                    if (si->dataSize > 0u) rr_read(&r, sd, si->dataSize);
                    si->pData = sd;
                    stages[j].pSpecializationInfo = si;
                }
            }
            if (!ok) break;
            g->stageCount = sc;
            g->pStages = sc ? stages : NULL;

            if (rr_u32(&r)) { /* VertexInput */
                VkPipelineVertexInputStateCreateInfo *vi =
                    (VkPipelineVertexInputStateCreateInfo *)calloc(1u, sizeof(*vi));
                if (!ta_track(&ta, vi)) { ok = false; break; }
                vi->sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO;
                vi->flags = rr_u32(&r);
                vi->vertexBindingDescriptionCount = rr_u32(&r);
                vi->vertexAttributeDescriptionCount = rr_u32(&r);
                if (r.err || vi->vertexBindingDescriptionCount > VKREM_MAX_VERTEX_BINDINGS ||
                    vi->vertexAttributeDescriptionCount > VKREM_MAX_VERTEX_ATTRS) { ok = false; break; }
                if (vi->vertexBindingDescriptionCount > 0u) {
                    VkVertexInputBindingDescription *bd =
                        (VkVertexInputBindingDescription *)malloc((size_t)vi->vertexBindingDescriptionCount * sizeof(*bd));
                    if (!ta_track(&ta, bd)) { ok = false; break; }
                    rr_read(&r, bd, (size_t)vi->vertexBindingDescriptionCount * sizeof(*bd));
                    vi->pVertexBindingDescriptions = bd;
                }
                if (vi->vertexAttributeDescriptionCount > 0u) {
                    VkVertexInputAttributeDescription *ad =
                        (VkVertexInputAttributeDescription *)malloc((size_t)vi->vertexAttributeDescriptionCount * sizeof(*ad));
                    if (!ta_track(&ta, ad)) { ok = false; break; }
                    rr_read(&r, ad, (size_t)vi->vertexAttributeDescriptionCount * sizeof(*ad));
                    vi->pVertexAttributeDescriptions = ad;
                }
                if (rr_u32(&r)) {
                    VkPipelineVertexInputDivisorStateCreateInfoEXT *dv =
                        (VkPipelineVertexInputDivisorStateCreateInfoEXT *)calloc(1u, sizeof(*dv));
                    if (!ta_track(&ta, dv)) { ok = false; break; }
                    dv->sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_DIVISOR_STATE_CREATE_INFO_EXT;
                    dv->vertexBindingDivisorCount = rr_u32(&r);
                    if (r.err || dv->vertexBindingDivisorCount > VKREM_MAX_VERTEX_BINDINGS) { ok = false; break; }
                    if (dv->vertexBindingDivisorCount > 0u) {
                        VkVertexInputBindingDivisorDescriptionEXT *dd =
                            (VkVertexInputBindingDivisorDescriptionEXT *)malloc((size_t)dv->vertexBindingDivisorCount * sizeof(*dd));
                        if (!ta_track(&ta, dd)) { ok = false; break; }
                        rr_read(&r, dd, (size_t)dv->vertexBindingDivisorCount * sizeof(*dd));
                        dv->pVertexBindingDivisors = dd;
                    }
                    vi->pNext = dv;
                }
                g->pVertexInputState = vi;
            }
            if (rr_u32(&r)) { /* InputAssembly */
                VkPipelineInputAssemblyStateCreateInfo *ia =
                    (VkPipelineInputAssemblyStateCreateInfo *)calloc(1u, sizeof(*ia));
                if (!ta_track(&ta, ia)) { ok = false; break; }
                rr_read(&r, ia, sizeof(*ia));
                ia->sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO;
                ia->pNext = NULL;
                g->pInputAssemblyState = ia;
            }
            if (rr_u32(&r)) { /* Tessellation */
                VkPipelineTessellationStateCreateInfo *ts =
                    (VkPipelineTessellationStateCreateInfo *)calloc(1u, sizeof(*ts));
                if (!ta_track(&ta, ts)) { ok = false; break; }
                rr_read(&r, ts, sizeof(*ts));
                ts->sType = VK_STRUCTURE_TYPE_PIPELINE_TESSELLATION_STATE_CREATE_INFO;
                ts->pNext = NULL;
                g->pTessellationState = ts;
            }
            if (rr_u32(&r)) { /* Viewport */
                VkPipelineViewportStateCreateInfo *vp =
                    (VkPipelineViewportStateCreateInfo *)calloc(1u, sizeof(*vp));
                if (!ta_track(&ta, vp)) { ok = false; break; }
                vp->sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO;
                vp->flags = rr_u32(&r);
                vp->viewportCount = rr_u32(&r);
                uint32_t has_vps = rr_u32(&r);
                if (r.err || vp->viewportCount > VKREM_MAX_VIEWPORTS) { ok = false; break; }
                if (has_vps && vp->viewportCount > 0u) {
                    VkViewport *v = (VkViewport *)malloc((size_t)vp->viewportCount * sizeof(*v));
                    if (!ta_track(&ta, v)) { ok = false; break; }
                    rr_read(&r, v, (size_t)vp->viewportCount * sizeof(*v));
                    vp->pViewports = v;
                }
                vp->scissorCount = rr_u32(&r);
                uint32_t has_scs = rr_u32(&r);
                if (r.err || vp->scissorCount > VKREM_MAX_VIEWPORTS) { ok = false; break; }
                if (has_scs && vp->scissorCount > 0u) {
                    VkRect2D *sc2 = (VkRect2D *)malloc((size_t)vp->scissorCount * sizeof(*sc2));
                    if (!ta_track(&ta, sc2)) { ok = false; break; }
                    rr_read(&r, sc2, (size_t)vp->scissorCount * sizeof(*sc2));
                    vp->pScissors = sc2;
                }
                if (mask & VKREM_CLIP_VIEWPORT) vp->pNext = &clip_vp[i];
                g->pViewportState = vp;
            } else if (mask & VKREM_CLIP_VIEWPORT) {
                ok = false;
                break;
            }
            if (rr_u32(&r)) { /* Rasterization */
                VkPipelineRasterizationStateCreateInfo *rs =
                    (VkPipelineRasterizationStateCreateInfo *)calloc(1u, sizeof(*rs));
                if (!ta_track(&ta, rs)) { ok = false; break; }
                rr_read(&r, rs, sizeof(*rs));
                rs->sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO;
                rs->pNext = NULL;
                VkBaseOutStructure *rtail = (VkBaseOutStructure *)rs;
                if (rr_u32(&r)) {
                    VkPipelineRasterizationProvokingVertexStateCreateInfoEXT *pv =
                        (VkPipelineRasterizationProvokingVertexStateCreateInfoEXT *)calloc(1u, sizeof(*pv));
                    if (!ta_track(&ta, pv)) { ok = false; break; }
                    pv->sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_PROVOKING_VERTEX_STATE_CREATE_INFO_EXT;
                    pv->provokingVertexMode = (VkProvokingVertexModeEXT)rr_u32(&r);
                    rtail->pNext = (VkBaseOutStructure *)pv;
                    rtail = (VkBaseOutStructure *)pv;
                }
                if (rr_u32(&r)) {
                    VkPipelineRasterizationLineStateCreateInfoEXT *lr =
                        (VkPipelineRasterizationLineStateCreateInfoEXT *)calloc(1u, sizeof(*lr));
                    if (!ta_track(&ta, lr)) { ok = false; break; }
                    rr_read(&r, lr, sizeof(*lr));
                    lr->sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_LINE_STATE_CREATE_INFO_EXT;
                    lr->pNext = NULL;
                    rtail->pNext = (VkBaseOutStructure *)lr;
                    rtail = (VkBaseOutStructure *)lr;
                }
                if (mask & VKREM_CLIP_RASTER) rtail->pNext = (VkBaseOutStructure *)&clip_rs[i];
                g->pRasterizationState = rs;
            } else if (mask & VKREM_CLIP_RASTER) {
                ok = false;
                break;
            }
            if (rr_u32(&r)) { /* Multisample */
                VkPipelineMultisampleStateCreateInfo *ms =
                    (VkPipelineMultisampleStateCreateInfo *)calloc(1u, sizeof(*ms));
                if (!ta_track(&ta, ms)) { ok = false; break; }
                rr_read(&r, ms, sizeof(*ms));
                ms->sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO;
                ms->pNext = NULL;
                ms->pSampleMask = NULL;
                if (rr_u32(&r)) {
                    VkSampleMask *sm = (VkSampleMask *)malloc(2u * sizeof(VkSampleMask));
                    if (!ta_track(&ta, sm)) { ok = false; break; }
                    rr_read(&r, sm, 2u * sizeof(VkSampleMask));
                    ms->pSampleMask = sm;
                }
                g->pMultisampleState = ms;
            }
            if (rr_u32(&r)) { /* DepthStencil */
                VkPipelineDepthStencilStateCreateInfo *ds =
                    (VkPipelineDepthStencilStateCreateInfo *)calloc(1u, sizeof(*ds));
                if (!ta_track(&ta, ds)) { ok = false; break; }
                rr_read(&r, ds, sizeof(*ds));
                ds->sType = VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO;
                ds->pNext = NULL;
                g->pDepthStencilState = ds;
                pipe_depth[i] = (ds->depthTestEnable == VK_TRUE);
            }
            if (rr_u32(&r)) { /* ColorBlend */
                VkPipelineColorBlendStateCreateInfo *cb =
                    (VkPipelineColorBlendStateCreateInfo *)calloc(1u, sizeof(*cb));
                if (!ta_track(&ta, cb)) { ok = false; break; }
                rr_read(&r, cb, sizeof(*cb));
                cb->sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO;
                cb->pNext = NULL;
                cb->pAttachments = NULL;
                if (cb->attachmentCount > VKREM_MAX_ATTACHMENTS) { ok = false; break; }
                if (cb->attachmentCount > 0u) {
                    VkPipelineColorBlendAttachmentState *ca =
                        (VkPipelineColorBlendAttachmentState *)malloc((size_t)cb->attachmentCount * sizeof(*ca));
                    if (!ta_track(&ta, ca)) { ok = false; break; }
                    rr_read(&r, ca, (size_t)cb->attachmentCount * sizeof(*ca));
                    cb->pAttachments = ca;
                }
                g->pColorBlendState = cb;
                pipe_over[i] = host_source_over(cb);
                pipe_blend[i] = (cb->attachmentCount > 0u && cb->pAttachments &&
                                 cb->pAttachments[0].blendEnable == VK_TRUE);
            }
            if (rr_u32(&r)) { /* DynamicState */
                VkPipelineDynamicStateCreateInfo *dy =
                    (VkPipelineDynamicStateCreateInfo *)calloc(1u, sizeof(*dy));
                if (!ta_track(&ta, dy)) { ok = false; break; }
                dy->sType = VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO;
                dy->flags = rr_u32(&r);
                dy->dynamicStateCount = rr_u32(&r);
                if (r.err || dy->dynamicStateCount > VKREM_MAX_DYNAMIC_STATES) { ok = false; break; }
                if (dy->dynamicStateCount > 0u) {
                    VkDynamicState *ds2 = (VkDynamicState *)malloc((size_t)dy->dynamicStateCount * sizeof(*ds2));
                    if (!ta_track(&ta, ds2)) { ok = false; break; }
                    rr_read(&r, ds2, (size_t)dy->dynamicStateCount * sizeof(*ds2));
                    dy->pDynamicStates = ds2;
                }
                g->pDynamicState = dy;
            }
            uint64_t pl_raw = 0u, rp_raw = 0u, bp_raw = 0u;
            if (!lookup_typed_raw(s, hd->id, rr_u64(&r), UML_VK_HT_PIPELINE_LAYOUT, &pl_raw) ||
                !lookup_typed_raw(s, hd->id, rr_u64(&r), UML_VK_HT_RENDER_PASS, &rp_raw)) { ok = false; break; }
            g->layout = (VkPipelineLayout)pl_raw;
            g->renderPass = (VkRenderPass)rp_raw;
            g->subpass = rr_u32(&r);
            if (!lookup_typed_raw(s, hd->id, rr_u64(&r), UML_VK_HT_PIPELINE, &bp_raw)) { ok = false; break; }
            g->basePipelineHandle = (VkPipeline)bp_raw;
            g->basePipelineIndex = rr_i32(&r);
            old_flags[i] = g->flags;
            if (hd->trace_sync && !hd->diag_max_draws && !hd->diag_skip_fs_hash)
                toggled[i] = host_toggle_optimization(pipe_fs_hash[i], pipe_over[i], &g->flags);
        }
        VkPipeline pipes[VKREM_MAX_PIPELINE_BATCH];
        memset(pipes, 0, sizeof(pipes));
        VkResult vr = (ok && !r.err && r.pos == r.len)
                          ? hd->fn.vkCreateGraphicsPipelines(hd->dev, (VkPipelineCache)cache_raw, cnt, gpcis, NULL, pipes)
                          : VK_ERROR_OUT_OF_HOST_MEMORY;
        ta_free_all(&ta);
        if (vr == VK_SUCCESS) {
            size_t resp_mark = resp->len;
            uint64_t ids[VKREM_MAX_PIPELINE_BATCH];
            uint32_t inserted = 0u;
            for (uint32_t i = 0u; i < cnt; ++i) {
                uint64_t id = session_ht_insert(s, UML_VK_HT_PIPELINE, hd->id, (uint64_t)pipes[i], NULL);
                if (id == 0u) {
                    for (uint32_t k = 0u; k < inserted; ++k) {
                        session_ht_remove_owned(s, ids[k], UML_VK_HT_PIPELINE, hd->id, NULL, NULL);
                    }
                    if (hd->fn.vkDestroyPipeline) {
                        for (uint32_t k = 0u; k < cnt; ++k) {
                            if (pipes[k] != VK_NULL_HANDLE) hd->fn.vkDestroyPipeline(hd->dev, pipes[k], NULL);
                        }
                    }
                    resp->len = resp_mark;
                    return VK_ERROR_OUT_OF_HOST_MEMORY;
                }
                ids[inserted++] = id;
                host_meta_record_pipe(hd, id, pipe_vs_hash[i], pipe_fs_hash[i], pipe_blend[i], pipe_depth[i], pipe_over[i]);
                if (toggled[i] && hd->pipe_meta_cursor <= HOST_SHADER_RING)
                    fprintf(stderr, "[uml-vk-host] color_compile dev=%llu@g%u pipeline=%llu "
                            "fs=%016llx old_flags=%x new_flags=%x\n",
                            (unsigned long long)hd->id, hd->trace_generation, (unsigned long long)id,
                            (unsigned long long)pipe_fs_hash[i], old_flags[i],
                            old_flags[i] ^ VK_PIPELINE_CREATE_DISABLE_OPTIMIZATION_BIT);
                rb_u64(resp, id);
            }
        }
        if (vr != VK_SUCCESS && (int32_t)vr < 0) {
            host_record_first_fail(hd, "gfx_pipeline", "create", cnt, vr);
            host_dump_recent_submits(hd, "gfx_pipeline", vr);
        }
        return vr;
    }
    case OP_CREATE_COMPUTE_PIPELINES: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t cache_raw = 0u;
        if (!hd || !hd->fn.vkCreateComputePipelines ||
            !lookup_typed_raw(s, hd->id, rr_u64(&r), UML_VK_HT_PIPELINE_CACHE, &cache_raw)) {
            return VK_ERROR_DEVICE_LOST;
        }
        uint32_t cnt = rr_u32(&r);
        if (r.err || cnt == 0u || cnt > VKREM_MAX_PIPELINE_BATCH) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkComputePipelineCreateInfo cpcis[VKREM_MAX_PIPELINE_BATCH];
        memset(cpcis, 0, sizeof(cpcis));
        TempArena ta = {0};
        bool ok = true;
        for (uint32_t i = 0u; i < cnt && ok; ++i) {
            cpcis[i].sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
            cpcis[i].flags = rr_u32(&r);
            cpcis[i].stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
            cpcis[i].stage.flags = rr_u32(&r);
            cpcis[i].stage.stage = (VkShaderStageFlagBits)rr_u32(&r);
            uint64_t sm_raw = 0u;
            if (!lookup_typed_raw(s, hd->id, rr_u64(&r), UML_VK_HT_SHADER_MODULE, &sm_raw)) { ok = false; break; }
            cpcis[i].stage.module = (VkShaderModule)sm_raw;
            char *nm = rr_str_dup(&r);
            if (nm && !ta_track(&ta, nm)) { ok = false; break; }
            cpcis[i].stage.pName = nm ? nm : "main";
            if (rr_u32(&r)) {
                VkSpecializationInfo *si = (VkSpecializationInfo *)calloc(1u, sizeof(*si));
                if (!ta_track(&ta, si)) { ok = false; break; }
                si->mapEntryCount = rr_u32(&r);
                si->dataSize = rr_u32(&r);
                if (r.err || si->mapEntryCount > VKREM_MAX_SPEC_ENTRIES ||
                    si->dataSize > VKREM_MAX_SPEC_DATA_BYTES) { ok = false; break; }
                if (si->mapEntryCount > 0u) {
                    VkSpecializationMapEntry *me =
                        (VkSpecializationMapEntry *)malloc((size_t)si->mapEntryCount * sizeof(*me));
                    if (!ta_track(&ta, me)) { ok = false; break; }
                    rr_read(&r, me, (size_t)si->mapEntryCount * sizeof(*me));
                    si->pMapEntries = me;
                }
                void *sd = malloc(si->dataSize ? si->dataSize : 1u);
                if (!ta_track(&ta, sd)) { ok = false; break; }
                if (si->dataSize > 0u) rr_read(&r, sd, si->dataSize);
                si->pData = sd;
                cpcis[i].stage.pSpecializationInfo = si;
            }
            uint64_t pl_raw = 0u, bp_raw = 0u;
            if (!lookup_typed_raw(s, hd->id, rr_u64(&r), UML_VK_HT_PIPELINE_LAYOUT, &pl_raw) ||
                !lookup_typed_raw(s, hd->id, rr_u64(&r), UML_VK_HT_PIPELINE, &bp_raw)) { ok = false; break; }
            cpcis[i].layout = (VkPipelineLayout)pl_raw;
            cpcis[i].basePipelineHandle = (VkPipeline)bp_raw;
            cpcis[i].basePipelineIndex = rr_i32(&r);
        }
        VkPipeline pipes[VKREM_MAX_PIPELINE_BATCH];
        memset(pipes, 0, sizeof(pipes));
        VkResult vr = (ok && !r.err)
                          ? hd->fn.vkCreateComputePipelines(hd->dev, (VkPipelineCache)cache_raw, cnt, cpcis, NULL, pipes)
                          : VK_ERROR_OUT_OF_HOST_MEMORY;
        ta_free_all(&ta);
        if (vr == VK_SUCCESS) {
            size_t resp_mark = resp->len;
            uint64_t ids[VKREM_MAX_PIPELINE_BATCH];
            uint32_t inserted = 0u;
            for (uint32_t i = 0u; i < cnt; ++i) {
                uint64_t id = session_ht_insert(s, UML_VK_HT_PIPELINE, hd->id, (uint64_t)pipes[i], NULL);
                if (id == 0u) {
                    for (uint32_t k = 0u; k < inserted; ++k) {
                        session_ht_remove_owned(s, ids[k], UML_VK_HT_PIPELINE, hd->id, NULL, NULL);
                    }
                    if (hd->fn.vkDestroyPipeline) {
                        for (uint32_t k = 0u; k < cnt; ++k) {
                            if (pipes[k] != VK_NULL_HANDLE) hd->fn.vkDestroyPipeline(hd->dev, pipes[k], NULL);
                        }
                    }
                    resp->len = resp_mark;
                    return VK_ERROR_OUT_OF_HOST_MEMORY;
                }
                ids[inserted++] = id;
                host_life_record(hd, "compute", id, (uint32_t)(id >> 32), cnt, 0u, 0u, 0u);
                rb_u64(resp, id);
            }
        }
        return vr;
    }
    case OP_DESTROY_PIPELINE: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        uint64_t raw = 0u;
        if (hd && session_ht_remove_owned(s, id, UML_VK_HT_PIPELINE, hd->id, &raw, NULL) &&
            raw && hd->fn.vkDestroyPipeline) {
            hd->fn.vkDestroyPipeline(hd->dev, (VkPipeline)raw, NULL);
        }
        return VK_SUCCESS;
    }
    case OP_CREATE_COMMAND_POOL: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        if (!hd || !hd->fn.vkCreateCommandPool) return VK_ERROR_DEVICE_LOST;
        VkCommandPoolCreateInfo ci = {
            .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
            .flags = rr_u32(&r), .queueFamilyIndex = rr_u32(&r),
        };
        if (r.err) return VK_ERROR_UNKNOWN;
        VkCommandPool cp = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateCommandPool(hd->dev, &ci, NULL, &cp);
        if (vr == VK_SUCCESS) {
            uint64_t id = session_ht_insert(s, UML_VK_HT_COMMAND_POOL, hd->id, (uint64_t)cp, NULL);
            if (id == 0u) {
                if (hd->fn.vkDestroyCommandPool) hd->fn.vkDestroyCommandPool(hd->dev, cp, NULL);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            rb_u64(resp, id);
        }
        return vr;
    }
    case OP_DESTROY_COMMAND_POOL: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        uint64_t raw = 0u;
        if (hd && session_ht_remove_owned(s, id, UML_VK_HT_COMMAND_POOL, hd->id, &raw, NULL)) {
            session_ht_evict_by_pool(s, hd->id, id);
            if (raw && hd->fn.vkDestroyCommandPool) {
                hd->fn.vkDestroyCommandPool(hd->dev, (VkCommandPool)raw, NULL);
            }
        }
        return VK_SUCCESS;
    }
    case OP_RESET_COMMAND_POOL: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t cp_id = rr_u64(&r);
        uint64_t cp_raw = 0u;
        if (!hd || !hd->fn.vkResetCommandPool ||
            !uml_vk_ht_lookup_owned(&s->ht, cp_id, UML_VK_HT_COMMAND_POOL, hd->id, &cp_raw, NULL)) {
            return VK_ERROR_DEVICE_LOST;
        }
        uint32_t flags = rr_u32(&r);
        if (r.err) return VK_ERROR_UNKNOWN;
        /* Per Vulkan §6.2, vkResetCommandPool resets allocated command buffers to initial state
         * without freeing their handles; child handles remain valid until FreeCommandBuffers or
         * DestroyCommandPool (which calls session_ht_evict_by_pool). */
        return hd->fn.vkResetCommandPool(hd->dev, (VkCommandPool)cp_raw, flags);
    }
    case OP_ALLOC_COMMAND_BUFFERS: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t cp_id = rr_u64(&r);
        uint64_t cp_raw = 0u;
        if (!hd || !hd->fn.vkAllocateCommandBuffers ||
            !uml_vk_ht_lookup_owned(&s->ht, cp_id, UML_VK_HT_COMMAND_POOL, hd->id, &cp_raw, NULL)) {
            return VK_ERROR_DEVICE_LOST;
        }
        uint32_t level = rr_u32(&r), cnt = rr_u32(&r);
        if (r.err || cnt > VKREM_MAX_CMD_BUFFERS) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkCommandBufferAllocateInfo ai = {
            .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
            .commandPool = (VkCommandPool)cp_raw,
            .level = (VkCommandBufferLevel)level,
            .commandBufferCount = cnt,
        };
        VkCommandBuffer cbs[VKREM_MAX_CMD_BUFFERS];
        VkResult vr = hd->fn.vkAllocateCommandBuffers(hd->dev, &ai, cbs);
        if (vr == VK_SUCCESS) {
            size_t resp_mark = resp->len;
            uint64_t ids[VKREM_MAX_CMD_BUFFERS];
            uint32_t inserted = 0u;
            for (uint32_t i = 0u; i < cnt; ++i) {
                uint64_t id = session_ht_insert_pooled(s, UML_VK_HT_COMMAND_BUFFER, hd->id, cp_id,
                                                       (uint64_t)(uintptr_t)cbs[i], NULL);
                if (id == 0u) {
                    for (uint32_t k = 0u; k < inserted; ++k) {
                        session_ht_remove_owned(s, ids[k], UML_VK_HT_COMMAND_BUFFER, hd->id, NULL, NULL);
                    }
                    if (hd->fn.vkFreeCommandBuffers && cnt > 0u) {
                        hd->fn.vkFreeCommandBuffers(hd->dev, (VkCommandPool)cp_raw, cnt, cbs);
                    }
                    resp->len = resp_mark;
                    return VK_ERROR_OUT_OF_HOST_MEMORY;
                }
                ids[inserted++] = id;
                host_life_record(hd, "cb_alloc", id, (uint32_t)(id >> 32), cnt, 0u, 0u, 0u);
                rb_u64(resp, id);
            }
        }
        return vr;
    }
    case OP_FREE_COMMAND_BUFFERS: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t cp_raw = 0u;
        if (!hd || !hd->fn.vkFreeCommandBuffers ||
            !uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_COMMAND_POOL, hd->id, &cp_raw, NULL)) {
            return VK_ERROR_DEVICE_LOST;
        }
        uint32_t cnt = rr_u32(&r);
        if (r.err || cnt > VKREM_MAX_CMD_BUFFERS) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkCommandBuffer cbs[VKREM_MAX_CMD_BUFFERS];
        uint32_t valid = 0u;
        for (uint32_t i = 0u; i < cnt; ++i) {
            uint64_t raw = 0u;
            uint64_t cb_id = rr_u64(&r);
            if (session_ht_remove_owned(s, cb_id, UML_VK_HT_COMMAND_BUFFER, hd->id, &raw, NULL) && raw) {
                host_cmd_stats_reset(hd, cb_id);
                host_life_record(hd, "cb_free", cb_id, (uint32_t)(cb_id >> 32), 0u, 0u, 0u, 0u);
                cbs[valid++] = (VkCommandBuffer)(uintptr_t)raw;
            }
        }
        if (valid > 0u) hd->fn.vkFreeCommandBuffers(hd->dev, (VkCommandPool)cp_raw, valid, cbs);
        return VK_SUCCESS;
    }
    case OP_RESET_COMMAND_BUFFER: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t cb_id = rr_u64(&r);
        uint64_t cb_raw = 0u;
        if (!hd || !hd->fn.vkResetCommandBuffer ||
            !uml_vk_ht_lookup_owned(&s->ht, cb_id, UML_VK_HT_COMMAND_BUFFER, hd->id, &cb_raw, NULL)) {
            return VK_ERROR_DEVICE_LOST;
        }
        uint32_t flags = rr_u32(&r);
        if (r.err) return VK_ERROR_UNKNOWN;
        VkResult vr = hd->fn.vkResetCommandBuffer((VkCommandBuffer)(uintptr_t)cb_raw, flags);
        if (vr == VK_SUCCESS) {
            host_cmd_stats_reset(hd, cb_id);
            host_life_record(hd, "cb_reset", cb_id, (uint32_t)(cb_id >> 32), flags, 0u, 0u, 0u);
        }
        return vr;
    }
    case OP_SUBMIT_COMMAND_STREAM: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t cb_id = rr_u64(&r);
        uint64_t cb_raw = 0u;
        if (!hd || !hd->fn.vkBeginCommandBuffer || !hd->fn.vkEndCommandBuffer ||
            !uml_vk_ht_lookup_owned(&s->ht, cb_id, UML_VK_HT_COMMAND_BUFFER, hd->id, &cb_raw, NULL)) {
            return VK_ERROR_DEVICE_LOST;
        }
        VkCommandBuffer cb = (VkCommandBuffer)(uintptr_t)cb_raw;
        uint32_t begin_flags = rr_u32(&r);
        uint32_t has_inh = rr_u32(&r);
        VkCommandBufferInheritanceInfo inh = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_INHERITANCE_INFO };
        if (has_inh) {
            uint64_t rp_raw = 0u, fb_raw = 0u;
            if (!lookup_typed_raw(s, hd->id, rr_u64(&r), UML_VK_HT_RENDER_PASS, &rp_raw)) return VK_ERROR_UNKNOWN;
            inh.renderPass = (VkRenderPass)rp_raw;
            inh.subpass = rr_u32(&r);
            if (!lookup_typed_raw(s, hd->id, rr_u64(&r), UML_VK_HT_FRAMEBUFFER, &fb_raw)) return VK_ERROR_UNKNOWN;
            inh.framebuffer = (VkFramebuffer)fb_raw;
            inh.occlusionQueryEnable = rr_u32(&r);
            inh.queryFlags = rr_u32(&r);
            inh.pipelineStatistics = rr_u32(&r);
        }
        uint32_t stream_len = rr_u32(&r);
        const uint8_t *stream = rr_view(&r, stream_len);
        if (r.err || (!stream && stream_len > 0u)) return VK_ERROR_UNKNOWN;
        VkCommandBufferBeginInfo bi = {
            .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
            .flags = begin_flags,
            .pInheritanceInfo = has_inh ? &inh : NULL,
        };
        VkResult vr = hd->fn.vkBeginCommandBuffer(cb, &bi);
        if (vr != VK_SUCCESS) {
            host_record_first_fail(hd, "cmd_stream", "begin", 0u, vr);
            return vr;
        }
        uint32_t fail_op = 0u;
        size_t fail_off = 0u;
        HostCmdStats cmd_stats;
        memset(&cmd_stats, 0, sizeof(cmd_stats));
        cmd_stats.cb_id = cb_id;
        cmd_stats.stream_len = stream_len;
        host_cmd_stats_reset(hd, cb_id);
        vr = host_replay_cmd_stream(s, hd, cb, stream, stream_len, &fail_op, &fail_off, &cmd_stats);
        if (cmd_stats.detail.draws_skipped > 0u) {
            fprintf(stderr, "[uml-vk-host] draw_cap_applied cb=%llu cap=%u total_draws=%u skipped=%u\n",
                    (unsigned long long)cb_id, hd->diag_max_draws,
                    cmd_stats.draws, cmd_stats.detail.draws_skipped);
        }
        if (vr != VK_SUCCESS) {
            host_record_first_fail(hd, "cmd_stream", "replay", fail_op, vr);
            fprintf(stderr, "[uml-vk-host] cmd_replay_fail cmd_op=%u off=%zu len=%u vr=%d\n",
                    fail_op, fail_off, stream_len, (int)vr);
            (void)hd->fn.vkEndCommandBuffer(cb);
            return vr;
        }
        vr = hd->fn.vkEndCommandBuffer(cb);
        if (vr != VK_SUCCESS) {
            host_record_first_fail(hd, "cmd_stream", "end", 0u, vr);
        } else {
            host_cmd_stats_store(hd, &cmd_stats);
        }
        return vr;
    }
    case OP_CREATE_FENCE: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        if (!hd || !hd->fn.vkCreateFence) return VK_ERROR_DEVICE_LOST;
        VkFenceCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO, .flags = rr_u32(&r) };
        if (r.err) return VK_ERROR_UNKNOWN;
        VkFence f = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateFence(hd->dev, &ci, NULL, &f);
        if (vr == VK_SUCCESS) {
            uint64_t id = session_ht_insert(s, UML_VK_HT_FENCE, hd->id, (uint64_t)f, NULL);
            if (id == 0u) {
                if (hd->fn.vkDestroyFence) hd->fn.vkDestroyFence(hd->dev, f, NULL);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            rb_u64(resp, id);
        }
        return vr;
    }
    case OP_DESTROY_FENCE: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        uint64_t raw = 0u;
        if (hd && session_ht_remove_owned(s, id, UML_VK_HT_FENCE, hd->id, &raw, NULL) &&
            raw && hd->fn.vkDestroyFence) {
            hd->fn.vkDestroyFence(hd->dev, (VkFence)raw, NULL);
        }
        return VK_SUCCESS;
    }
    case OP_WAIT_FOR_FENCES: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint32_t cnt = rr_u32(&r), wait_all = rr_u32(&r);
        uint64_t timeout = rr_u64(&r);
        if (r.err || !hd || !hd->fn.vkWaitForFences || cnt > VKREM_MAX_FENCES) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkFence fs[VKREM_MAX_FENCES];
        for (uint32_t i = 0u; i < cnt; ++i) {
            uint64_t raw = 0u;
            if (!uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_FENCE, hd->id, &raw, NULL)) return VK_ERROR_UNKNOWN;
            fs[i] = (VkFence)raw;
        }
        if (r.err) return VK_ERROR_UNKNOWN;
        VkDevice dev = hd->dev;
        PFN_vkWaitForFences fn = hd->fn.vkWaitForFences;
        hd->in_flight_ops++;
        pthread_mutex_unlock(&s->lock);
        VkResult vr = fn(dev, cnt, cnt ? fs : NULL, wait_all, timeout);
        pthread_mutex_lock(&s->lock);
        hd->in_flight_ops--;
        if (hd->in_flight_ops == 0u && hd->destroying) pthread_cond_broadcast(&hd->drain_cond);
        if (vr != VK_SUCCESS && vr != VK_TIMEOUT) {
            host_record_first_fail(hd, "wait_fences", "wait", cnt, vr);
            host_dump_recent_submits(hd, "wait_fences", vr);
        } else if (cnt > 0u && !hd->destroying) {
            if (vr == VK_SUCCESS) {
                host_wait_stall_reset_fence(hd);
            } else if (vr == VK_TIMEOUT && hd->trace_sync) {
                uint64_t waited_ms = 0u;
                if (host_wait_stall_should_log_fence(hd, timeout, &waited_ms)) {
                    fprintf(stderr, "[uml-vk-host] fence_timeout count=%u waited_ms=%llu\n",
                            cnt, (unsigned long long)waited_ms);
                    host_dump_recent_submits(hd, "fence_timeout", VK_TIMEOUT);
                }
            }
        }
        return vr;
    }
    case OP_RESET_FENCES: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint32_t cnt = rr_u32(&r);
        if (r.err || !hd || !hd->fn.vkResetFences || cnt > VKREM_MAX_FENCES) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkFence fs[VKREM_MAX_FENCES];
        for (uint32_t i = 0u; i < cnt; ++i) {
            uint64_t raw = 0u;
            if (!uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_FENCE, hd->id, &raw, NULL)) return VK_ERROR_UNKNOWN;
            fs[i] = (VkFence)raw;
        }
        if (r.err) return VK_ERROR_UNKNOWN;
        return hd->fn.vkResetFences(hd->dev, cnt, cnt ? fs : NULL);
    }
    case OP_GET_FENCE_STATUS: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t f_raw = 0u;
        if (!hd || !hd->fn.vkGetFenceStatus ||
            !uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_FENCE, hd->id, &f_raw, NULL)) {
            return VK_ERROR_DEVICE_LOST;
        }
        return hd->fn.vkGetFenceStatus(hd->dev, (VkFence)f_raw);
    }
    case OP_CREATE_SEMAPHORE: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        if (!hd || !hd->fn.vkCreateSemaphore) return VK_ERROR_DEVICE_LOST;
        uint32_t flags = rr_u32(&r), is_tl = rr_u32(&r);
        uint64_t init_val = rr_u64(&r);
        if (r.err) return VK_ERROR_UNKNOWN;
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
        if (vr == VK_SUCCESS) {
            uint64_t id = session_ht_insert(s, UML_VK_HT_SEMAPHORE, hd->id, (uint64_t)sem, NULL);
            if (id == 0u) {
                if (hd->fn.vkDestroySemaphore) hd->fn.vkDestroySemaphore(hd->dev, sem, NULL);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            rb_u64(resp, id);
        }
        return vr;
    }
    case OP_DESTROY_SEMAPHORE: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        uint64_t raw = 0u;
        if (hd && session_ht_remove_owned(s, id, UML_VK_HT_SEMAPHORE, hd->id, &raw, NULL) &&
            raw && hd->fn.vkDestroySemaphore) {
            hd->fn.vkDestroySemaphore(hd->dev, (VkSemaphore)raw, NULL);
        }
        return VK_SUCCESS;
    }
    case OP_GET_SEMAPHORE_COUNTER_VALUE: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t sem_raw = 0u;
        if (!hd || !uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_SEMAPHORE, hd->id, &sem_raw, NULL)) {
            return VK_ERROR_DEVICE_LOST;
        }
        if (!hd->fn.vkGetSemaphoreCounterValueKHR) return VK_ERROR_EXTENSION_NOT_PRESENT;
        uint64_t val = 0u;
        VkResult vr = hd->fn.vkGetSemaphoreCounterValueKHR(hd->dev, (VkSemaphore)sem_raw, &val);
        if (vr == VK_SUCCESS) rb_u64(resp, val);
        return vr;
    }
    case OP_WAIT_SEMAPHORES: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint32_t flags = rr_u32(&r), cnt = rr_u32(&r);
        uint64_t timeout = rr_u64(&r);
        if (r.err || !hd || !hd->fn.vkWaitSemaphoresKHR || cnt > VKREM_MAX_SEMAPHORES) {
            return (!hd || !hd->fn.vkWaitSemaphoresKHR) ? VK_ERROR_EXTENSION_NOT_PRESENT : VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        VkSemaphore sems[VKREM_MAX_SEMAPHORES];
        uint64_t vals[VKREM_MAX_SEMAPHORES];
        uint64_t waited_id = 0;
        for (uint32_t i = 0u; i < cnt; ++i) {
            uint64_t raw = 0u;
            uint64_t sid = rr_u64(&r);
            if (!uml_vk_ht_lookup_owned(&s->ht, sid, UML_VK_HT_SEMAPHORE, hd->id, &raw, NULL)) return VK_ERROR_UNKNOWN;
            if (i == 0u) waited_id = sid;
            sems[i] = (VkSemaphore)raw;
            vals[i] = rr_u64(&r);
        }
        if (r.err) return VK_ERROR_UNKNOWN;
        VkSemaphoreWaitInfo wi = {
            .sType = VK_STRUCTURE_TYPE_SEMAPHORE_WAIT_INFO,
            .flags = flags, .semaphoreCount = cnt,
            .pSemaphores = cnt ? sems : NULL, .pValues = cnt ? vals : NULL,
        };
        VkDevice dev = hd->dev;
        PFN_vkWaitSemaphoresKHR fn = hd->fn.vkWaitSemaphoresKHR;
        hd->in_flight_ops++;
        pthread_mutex_unlock(&s->lock);
        VkResult vr = fn(dev, &wi, timeout);
        pthread_mutex_lock(&s->lock);
        hd->in_flight_ops--;
        if (hd->in_flight_ops == 0u && hd->destroying) pthread_cond_broadcast(&hd->drain_cond);
        if (vr != VK_SUCCESS && vr != VK_TIMEOUT) {
            host_record_first_fail(hd, "wait_sem", "wait", cnt, vr);
            host_dump_recent_submits(hd, "wait_sem", vr);
        } else if (cnt > 0u && !hd->destroying) {
            if (vr == VK_SUCCESS) {
                host_wait_stall_reset_sem(hd, waited_id, vals[0]);
            } else if (vr == VK_TIMEOUT && hd->trace_sync) {
                uint64_t waited_ms = 0u;
                if (waited_id && host_wait_stall_should_log_sem(hd, waited_id,
                                                   vals[0], timeout, &waited_ms)) {
                    uint64_t cur = 0u;
                    VkResult cvr = hd->fn.vkGetSemaphoreCounterValueKHR
                                       ? hd->fn.vkGetSemaphoreCounterValueKHR(hd->dev, sems[0], &cur)
                                       : VK_ERROR_EXTENSION_NOT_PRESENT;
                    if (cvr == VK_SUCCESS) {
                        fprintf(stderr,
                                "[uml-vk-host] timeline_timeout target=%llu current=%llu count=%u waited_ms=%llu sem=%llu dev=%llu@g%u\n",
                                (unsigned long long)vals[0], (unsigned long long)cur,
                                cnt, (unsigned long long)waited_ms, (unsigned long long)waited_id,
                                (unsigned long long)hd->id, hd->trace_generation);
                    } else {
                        fprintf(stderr,
                                "[uml-vk-host] timeline_timeout target=%llu current=err:%d count=%u waited_ms=%llu dev=%llu@g%u\n",
                                (unsigned long long)vals[0], (int)cvr, cnt,
                                (unsigned long long)waited_ms,
                                (unsigned long long)hd->id, hd->trace_generation);
                    }
                    host_dump_recent_submits_sig(hd, "timeline_timeout", VK_TIMEOUT,
                                                 vals[0], cur, cvr == VK_SUCCESS && cnt == 1u ? waited_id : 0u);
                }
            }
        }
        return vr;
    }
    case OP_SIGNAL_SEMAPHORE: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t sem_raw = 0u;
        if (!hd || !uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_SEMAPHORE, hd->id, &sem_raw, NULL)) {
            return VK_ERROR_DEVICE_LOST;
        }
        uint64_t val = rr_u64(&r);
        if (r.err) return VK_ERROR_UNKNOWN;
        if (!hd->fn.vkSignalSemaphoreKHR) return VK_ERROR_EXTENSION_NOT_PRESENT;
        VkSemaphoreSignalInfo si = {
            .sType = VK_STRUCTURE_TYPE_SEMAPHORE_SIGNAL_INFO,
            .semaphore = (VkSemaphore)sem_raw, .value = val,
        };
        return hd->fn.vkSignalSemaphoreKHR(hd->dev, &si);
    }
    case OP_CREATE_EVENT: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        if (!hd || !hd->fn.vkCreateEvent) return VK_ERROR_DEVICE_LOST;
        VkEventCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_EVENT_CREATE_INFO, .flags = rr_u32(&r) };
        if (r.err) return VK_ERROR_UNKNOWN;
        VkEvent ev = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateEvent(hd->dev, &ci, NULL, &ev);
        if (vr == VK_SUCCESS) {
            uint64_t id = session_ht_insert(s, UML_VK_HT_EVENT, hd->id, (uint64_t)ev, NULL);
            if (id == 0u) {
                if (hd->fn.vkDestroyEvent) hd->fn.vkDestroyEvent(hd->dev, ev, NULL);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            rb_u64(resp, id);
        }
        return vr;
    }
    case OP_DESTROY_EVENT: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        uint64_t raw = 0u;
        if (hd && session_ht_remove_owned(s, id, UML_VK_HT_EVENT, hd->id, &raw, NULL) &&
            raw && hd->fn.vkDestroyEvent) {
            hd->fn.vkDestroyEvent(hd->dev, (VkEvent)raw, NULL);
        }
        return VK_SUCCESS;
    }
    case OP_GET_EVENT_STATUS: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t raw = 0u;
        if (!hd || !hd->fn.vkGetEventStatus ||
            !uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_EVENT, hd->id, &raw, NULL)) return VK_ERROR_DEVICE_LOST;
        return hd->fn.vkGetEventStatus(hd->dev, (VkEvent)raw);
    }
    case OP_SET_EVENT: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t raw = 0u;
        if (!hd || !hd->fn.vkSetEvent ||
            !uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_EVENT, hd->id, &raw, NULL)) return VK_ERROR_DEVICE_LOST;
        return hd->fn.vkSetEvent(hd->dev, (VkEvent)raw);
    }
    case OP_RESET_EVENT: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t raw = 0u;
        if (!hd || !hd->fn.vkResetEvent ||
            !uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_EVENT, hd->id, &raw, NULL)) return VK_ERROR_DEVICE_LOST;
        return hd->fn.vkResetEvent(hd->dev, (VkEvent)raw);
    }
    case OP_CREATE_QUERY_POOL: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        if (!hd || !hd->fn.vkCreateQueryPool) return VK_ERROR_DEVICE_LOST;
        VkQueryPoolCreateInfo ci = {
            .sType = VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO,
            .flags = rr_u32(&r), .queryType = (VkQueryType)rr_u32(&r),
            .queryCount = rr_u32(&r), .pipelineStatistics = rr_u32(&r),
        };
        if (r.err) return VK_ERROR_UNKNOWN;
        VkQueryPool qp = VK_NULL_HANDLE;
        VkResult vr = hd->fn.vkCreateQueryPool(hd->dev, &ci, NULL, &qp);
        if (vr == VK_SUCCESS) {
            uint64_t id = session_ht_insert(s, UML_VK_HT_QUERY_POOL, hd->id, (uint64_t)qp, NULL);
            if (id == 0u) {
                if (hd->fn.vkDestroyQueryPool) hd->fn.vkDestroyQueryPool(hd->dev, qp, NULL);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            rb_u64(resp, id);
        }
        return vr;
    }
    case OP_DESTROY_QUERY_POOL: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t id = rr_u64(&r);
        uint64_t raw = 0u;
        if (hd && session_ht_remove_owned(s, id, UML_VK_HT_QUERY_POOL, hd->id, &raw, NULL) &&
            raw && hd->fn.vkDestroyQueryPool) {
            hd->fn.vkDestroyQueryPool(hd->dev, (VkQueryPool)raw, NULL);
        }
        return VK_SUCCESS;
    }
    case OP_GET_QUERY_POOL_RESULTS: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t qp_raw = 0u;
        if (!hd || !hd->fn.vkGetQueryPoolResults ||
            !uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_QUERY_POOL, hd->id, &qp_raw, NULL)) {
            return VK_ERROR_DEVICE_LOST;
        }
        uint32_t fq = rr_u32(&r), qc = rr_u32(&r);
        uint64_t dsz = rr_u64(&r), stride = rr_u64(&r);
        uint32_t flags = rr_u32(&r);
        if (r.err || dsz > VKREM_MAX_QUERY_DATA_BYTES) return VK_ERROR_OUT_OF_HOST_MEMORY;
        uint8_t *buf = (uint8_t *)calloc(1u, dsz ? (size_t)dsz : 1u);
        if (!buf) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkResult vr = hd->fn.vkGetQueryPoolResults(hd->dev, (VkQueryPool)qp_raw, fq, qc,
                                                  (size_t)dsz, buf, stride, flags);
        if ((vr == VK_SUCCESS || vr == VK_NOT_READY) && dsz > 0u) rb_write(resp, buf, (size_t)dsz);
        free(buf);
        return vr;
    }
    case OP_RESET_QUERY_POOL: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t qp_raw = 0u;
        if (!hd || !uml_vk_ht_lookup_owned(&s->ht, rr_u64(&r), UML_VK_HT_QUERY_POOL, hd->id, &qp_raw, NULL)) {
            return VK_ERROR_DEVICE_LOST;
        }
        uint32_t fq = rr_u32(&r), qc = rr_u32(&r);
        if (!r.err && hd->fn.vkResetQueryPoolEXT) {
            hd->fn.vkResetQueryPoolEXT(hd->dev, (VkQueryPool)qp_raw, fq, qc);
        }
        return VK_SUCCESS;
    }
    case OP_QUEUE_SUBMIT: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t q_id = rr_u64(&r);
        HostQueue *hq = hd ? lookup_queue(s, hd->id, q_id) : NULL;
        uint32_t scnt = rr_u32(&r);
        uint64_t fence_raw = 0u;
        if (!hd || !hq || !hq->queue || !hd->fn.vkQueueSubmit ||
            !lookup_typed_raw(s, hd->id, rr_u64(&r), UML_VK_HT_FENCE, &fence_raw)) {
            return VK_ERROR_DEVICE_LOST;
        }
        if (r.err || scnt > VKREM_MAX_SUBMITS) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkSubmitInfo sis[VKREM_MAX_SUBMITS];
        VkTimelineSemaphoreSubmitInfo tsis[VKREM_MAX_SUBMITS];
        VkSemaphore wsems[VKREM_MAX_SUBMIT_ITEMS], ssems[VKREM_MAX_SUBMIT_ITEMS];
        VkPipelineStageFlags wstages[VKREM_MAX_SUBMIT_ITEMS];
        VkCommandBuffer cbs[VKREM_MAX_SUBMIT_ITEMS];
        uint64_t cb_ids[VKREM_MAX_SUBMIT_ITEMS];
        uint64_t wsem_ids[VKREM_MAX_SUBMIT_ITEMS], ssem_ids[VKREM_MAX_SUBMIT_ITEMS];
        uint64_t wvals[VKREM_MAX_SUBMIT_ITEMS], svals[VKREM_MAX_SUBMIT_ITEMS];
        uint32_t wu = 0u, su = 0u, cu = 0u, wvu = 0u, svu = 0u;
        memset(sis, 0, sizeof(sis));
        memset(tsis, 0, sizeof(tsis));
        for (uint32_t i = 0u; i < scnt; ++i) {
            sis[i].sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
            uint32_t wc = rr_u32(&r), cc = rr_u32(&r), sc = rr_u32(&r), has_tl = rr_u32(&r);
            if (r.err || wc > VKREM_MAX_SUBMIT_ITEMS - wu ||
                cc > VKREM_MAX_SUBMIT_ITEMS - cu || sc > VKREM_MAX_SUBMIT_ITEMS - su) {
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            if (wc > 0u) {
                sis[i].waitSemaphoreCount = wc;
                sis[i].pWaitSemaphores = &wsems[wu];
                sis[i].pWaitDstStageMask = &wstages[wu];
                for (uint32_t j = 0u; j < wc; ++j) {
                    uint64_t sid = rr_u64(&r);
                    uint64_t raw = 0u;
                    if (!uml_vk_ht_lookup_owned(&s->ht, sid, UML_VK_HT_SEMAPHORE, hd->id, &raw, NULL)) return VK_ERROR_UNKNOWN;
                    wsem_ids[wu] = sid;
                    wsems[wu] = (VkSemaphore)raw;
                    wstages[wu] = rr_u32(&r);
                    wu++;
                }
            }
            if (cc > 0u) {
                sis[i].commandBufferCount = cc;
                sis[i].pCommandBuffers = &cbs[cu];
                for (uint32_t j = 0u; j < cc; ++j) {
                    uint64_t cb_id = rr_u64(&r);
                    uint64_t raw = 0u;
                    if (!uml_vk_ht_lookup_owned(&s->ht, cb_id, UML_VK_HT_COMMAND_BUFFER, hd->id, &raw, NULL)) return VK_ERROR_UNKNOWN;
                    cb_ids[cu] = cb_id;
                    cbs[cu++] = (VkCommandBuffer)(uintptr_t)raw;
                }
            }
            if (sc > 0u) {
                sis[i].signalSemaphoreCount = sc;
                sis[i].pSignalSemaphores = &ssems[su];
                for (uint32_t j = 0u; j < sc; ++j) {
                    uint64_t sid = rr_u64(&r);
                    uint64_t raw = 0u;
                    if (!uml_vk_ht_lookup_owned(&s->ht, sid, UML_VK_HT_SEMAPHORE, hd->id, &raw, NULL)) return VK_ERROR_UNKNOWN;
                    ssem_ids[su] = sid;
                    ssems[su++] = (VkSemaphore)raw;
                }
            }
            if (has_tl) {
                uint32_t wvc = rr_u32(&r), svc = rr_u32(&r);
                if (r.err || wvc > VKREM_MAX_SUBMIT_ITEMS - wvu || svc > VKREM_MAX_SUBMIT_ITEMS - svu) {
                    return VK_ERROR_OUT_OF_HOST_MEMORY;
                }
                tsis[i].sType = VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO;
                tsis[i].waitSemaphoreValueCount = wvc;
                tsis[i].pWaitSemaphoreValues = wvc ? &wvals[wvu] : NULL;
                for (uint32_t j = 0u; j < wvc; ++j) wvals[wvu++] = rr_u64(&r);
                tsis[i].signalSemaphoreValueCount = svc;
                tsis[i].pSignalSemaphoreValues = svc ? &svals[svu] : NULL;
                for (uint32_t j = 0u; j < svc; ++j) svals[svu++] = rr_u64(&r);
                sis[i].pNext = &tsis[i];
            }
        }
        if (r.err) return VK_ERROR_UNKNOWN;
        VkQueue q = hq->queue;
        PFN_vkQueueSubmit fn = hd->fn.vkQueueSubmit;
        PFN_vkQueueWaitIdle wait_idle_fn = hd->diag_serialize_submit ? hd->fn.vkQueueWaitIdle : NULL;
        HostSubmitMeta smeta = {0};
        host_capture_recordings(hd, &smeta, cb_ids, cu);
        HostCmdStats agg_stats;
        host_cmd_stats_aggregate(hd, cb_ids, cu, &agg_stats);
        bool split_batches = hd->diag_split_submit_batches && scnt > 1u;
        HostBatchTrace batch_traces[HOST_BATCH_TRACE_CAP];
        uint32_t bt_count = 0u;
        {
            uint32_t wo = 0u, co = 0u, so = 0u, wvo = 0u, svo = 0u;
            for (uint32_t i = 0u; i < scnt; ++i) {
                if (sis[i].pNext && tsis[i].signalSemaphoreValueCount == sis[i].signalSemaphoreCount) {
                    for (uint32_t j = 0u; j < sis[i].signalSemaphoreCount; ++j)
                        trace_signal_slot(&smeta, ssem_ids[so + j], svals[svo + j]);
                }
                if (i < HOST_BATCH_TRACE_CAP) {
                    HostBatchTrace *bt = &batch_traces[bt_count++];
                    memset(bt, 0, sizeof(*bt));
                    bt->wc = sis[i].waitSemaphoreCount;
                    bt->cc = sis[i].commandBufferCount;
                    bt->sc = sis[i].signalSemaphoreCount;
                    if (bt->wc > 0u) bt->wsem_id = wsem_ids[wo];
                    if (bt->sc > 0u) bt->ssem_id = ssem_ids[so];
                    if (sis[i].pNext) {
                        if (tsis[i].waitSemaphoreValueCount > 0u) bt->wval = wvals[wvo];
                        if (tsis[i].signalSemaphoreValueCount > 0u) bt->sval = svals[svo];
                    }
                    if (bt->cc > 0u) bt->cb0 = cb_ids[co];
                    if (bt->cc > 1u) bt->cb1 = cb_ids[co + 1u];
                }
                wo += sis[i].waitSemaphoreCount;
                co += sis[i].commandBufferCount;
                so += sis[i].signalSemaphoreCount;
                if (sis[i].pNext) {
                    wvo += tsis[i].waitSemaphoreValueCount;
                    svo += tsis[i].signalSemaphoreValueCount;
                }
            }
        }
        hd->in_flight_ops++;
        pthread_mutex_unlock(&s->lock);
        pthread_mutex_lock(&hq->queue_lock);
        VkResult vr = VK_SUCCESS;
        bool partial_submit = false;
        if (split_batches) {
            for (uint32_t i = 0u; i < scnt; ++i) {
                VkFence bf = (i + 1u == scnt) ? (VkFence)fence_raw : VK_NULL_HANDLE;
                vr = fn(q, 1u, &sis[i], bf);
                if (vr != VK_SUCCESS) {
                    partial_submit = i != 0u;
                    break;
                }
            }
        } else {
            vr = fn(q, scnt, scnt ? sis : NULL, (VkFence)fence_raw);
        }
        if (vr == VK_SUCCESS && wait_idle_fn) {
            vr = wait_idle_fn(q);
        }
        pthread_mutex_unlock(&hq->queue_lock);
        pthread_mutex_lock(&s->lock);
        hd->in_flight_ops--;
        if (hd->in_flight_ops == 0u && hd->destroying) pthread_cond_broadcast(&hd->drain_cond);
        {
            uint64_t max_w = 0u, max_s = 0u;
            for (uint32_t i = 0u; i < wvu; ++i) if (wvals[i] > max_w) max_w = wvals[i];
            for (uint32_t i = 0u; i < svu; ++i) if (svals[i] > max_s) max_s = svals[i];
            smeta.queue_id = q_id;
            smeta.batch_count = scnt;
            smeta.wait_sem_count = wu;
            smeta.sig_sem_count = su;
            smeta.wait_sem_id = wu ? wsem_ids[0] : 0u;
            smeta.sig_sem_id = su ? ssem_ids[0] : 0u;
            smeta.submit_tid_sig = host_current_tid_sig(s);
            smeta.batch_trace_count = bt_count;
            if (bt_count > 0u) memcpy(smeta.batches, batch_traces, bt_count * sizeof(HostBatchTrace));
            uint32_t seq = host_record_submit_ex(hd, 1u, max_w, max_s, cu, vr, &agg_stats, &smeta);
            if (vr != VK_SUCCESS) {
                host_record_first_fail(hd, "queue_submit", "submit", seq, vr);
                host_dump_recent_submits(hd, "queue_submit", vr);
                if (partial_submit) {
                    /* The prefix has no final fence. Never free its resources on error. */
                    if (!hd->quarantined)
                        host_quarantine_device_locked(s, hd, "partial_queue_submit", 0u);
                    return VK_ERROR_DEVICE_LOST;
                }
            }
        }
        return vr;
    }
    case OP_QUEUE_SUBMIT2: {
        HostDevice *hd = lookup_dev(s, rr_u64(&r));
        uint64_t q_id = rr_u64(&r);
        HostQueue *hq = hd ? lookup_queue(s, hd->id, q_id) : NULL;
        uint32_t scnt = rr_u32(&r);
        uint64_t fence_raw = 0u;
        if (!hd || !hq || !hq->queue || !hd->fn.vkQueueSubmit2KHR ||
            !lookup_typed_raw(s, hd->id, rr_u64(&r), UML_VK_HT_FENCE, &fence_raw)) {
            return (!hd || !hd->fn.vkQueueSubmit2KHR) ? VK_ERROR_EXTENSION_NOT_PRESENT : VK_ERROR_DEVICE_LOST;
        }
        if (r.err || scnt > VKREM_MAX_SUBMITS) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkSubmitInfo2 sis[VKREM_MAX_SUBMITS];
        VkSemaphoreSubmitInfo wsems[VKREM_MAX_SUBMIT_ITEMS], ssems[VKREM_MAX_SUBMIT_ITEMS];
        VkCommandBufferSubmitInfo cbs[VKREM_MAX_SUBMIT_ITEMS];
        uint64_t cb_ids[VKREM_MAX_SUBMIT_ITEMS];
        uint64_t wsem_ids[VKREM_MAX_SUBMIT_ITEMS], ssem_ids[VKREM_MAX_SUBMIT_ITEMS];
        uint32_t wu = 0u, su = 0u, cu = 0u;
        memset(sis, 0, sizeof(sis));
        for (uint32_t i = 0u; i < scnt; ++i) {
            sis[i].sType = VK_STRUCTURE_TYPE_SUBMIT_INFO_2;
            sis[i].flags = rr_u32(&r);
            uint32_t wc = rr_u32(&r), cc = rr_u32(&r), sc = rr_u32(&r);
            if (r.err || wc > VKREM_MAX_SUBMIT_ITEMS - wu ||
                cc > VKREM_MAX_SUBMIT_ITEMS - cu || sc > VKREM_MAX_SUBMIT_ITEMS - su) {
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            if (wc > 0u) {
                sis[i].waitSemaphoreInfoCount = wc;
                sis[i].pWaitSemaphoreInfos = &wsems[wu];
                for (uint32_t j = 0u; j < wc; ++j) {
                    uint64_t sid = rr_u64(&r);
                    uint64_t raw = 0u;
                    if (!uml_vk_ht_lookup_owned(&s->ht, sid, UML_VK_HT_SEMAPHORE, hd->id, &raw, NULL)) return VK_ERROR_UNKNOWN;
                    memset(&wsems[wu], 0, sizeof(VkSemaphoreSubmitInfo));
                    wsems[wu].sType = VK_STRUCTURE_TYPE_SEMAPHORE_SUBMIT_INFO;
                    wsems[wu].semaphore = (VkSemaphore)raw;
                    wsems[wu].value = rr_u64(&r);
                    wsems[wu].stageMask = rr_u64(&r);
                    wsems[wu].deviceIndex = rr_u32(&r);
                    wsem_ids[wu] = sid;
                    wu++;
                }
            }
            if (cc > 0u) {
                sis[i].commandBufferInfoCount = cc;
                sis[i].pCommandBufferInfos = &cbs[cu];
                for (uint32_t j = 0u; j < cc; ++j) {
                    uint64_t cb_id = rr_u64(&r);
                    uint64_t raw = 0u;
                    if (!uml_vk_ht_lookup_owned(&s->ht, cb_id, UML_VK_HT_COMMAND_BUFFER, hd->id, &raw, NULL)) return VK_ERROR_UNKNOWN;
                    memset(&cbs[cu], 0, sizeof(VkCommandBufferSubmitInfo));
                    cbs[cu].sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_SUBMIT_INFO;
                    cbs[cu].commandBuffer = (VkCommandBuffer)(uintptr_t)raw;
                    cbs[cu].deviceMask = rr_u32(&r);
                    cb_ids[cu] = cb_id;
                    cu++;
                }
            }
            if (sc > 0u) {
                sis[i].signalSemaphoreInfoCount = sc;
                sis[i].pSignalSemaphoreInfos = &ssems[su];
                for (uint32_t j = 0u; j < sc; ++j) {
                    uint64_t sid = rr_u64(&r);
                    uint64_t raw = 0u;
                    if (!uml_vk_ht_lookup_owned(&s->ht, sid, UML_VK_HT_SEMAPHORE, hd->id, &raw, NULL)) return VK_ERROR_UNKNOWN;
                    memset(&ssems[su], 0, sizeof(VkSemaphoreSubmitInfo));
                    ssems[su].sType = VK_STRUCTURE_TYPE_SEMAPHORE_SUBMIT_INFO;
                    ssems[su].semaphore = (VkSemaphore)raw;
                    ssems[su].value = rr_u64(&r);
                    ssems[su].stageMask = rr_u64(&r);
                    ssems[su].deviceIndex = rr_u32(&r);
                    ssem_ids[su] = sid;
                    su++;
                }
            }
        }
        if (r.err) return VK_ERROR_UNKNOWN;
        VkQueue q = hq->queue;
        PFN_vkQueueSubmit2KHR fn = hd->fn.vkQueueSubmit2KHR;
        PFN_vkQueueWaitIdle wait_idle_fn = hd->diag_serialize_submit ? hd->fn.vkQueueWaitIdle : NULL;
        HostSubmitMeta smeta = {0};
        host_capture_recordings(hd, &smeta, cb_ids, cu);
        HostCmdStats agg_stats;
        host_cmd_stats_aggregate(hd, cb_ids, cu, &agg_stats);
        bool split_batches = hd->diag_split_submit_batches && scnt > 1u;
        HostBatchTrace batch_traces[HOST_BATCH_TRACE_CAP];
        uint32_t bt_count = 0u;
        {
            uint32_t wo = 0u, co = 0u, so = 0u;
            for (uint32_t i = 0u; i < scnt; ++i) {
                for (uint32_t j = 0u; j < sis[i].signalSemaphoreInfoCount; ++j)
                    trace_signal_slot(&smeta, ssem_ids[so + j], ssems[so + j].value);
                if (i < HOST_BATCH_TRACE_CAP) {
                    HostBatchTrace *bt = &batch_traces[bt_count++];
                    memset(bt, 0, sizeof(*bt));
                    bt->wc = sis[i].waitSemaphoreInfoCount;
                    bt->cc = sis[i].commandBufferInfoCount;
                    bt->sc = sis[i].signalSemaphoreInfoCount;
                    if (bt->wc > 0u) { bt->wsem_id = wsem_ids[wo]; bt->wval = wsems[wo].value; }
                    if (bt->sc > 0u) { bt->ssem_id = ssem_ids[so]; bt->sval = ssems[so].value; }
                    if (bt->cc > 0u) bt->cb0 = cb_ids[co];
                    if (bt->cc > 1u) bt->cb1 = cb_ids[co + 1u];
                }
                wo += sis[i].waitSemaphoreInfoCount;
                co += sis[i].commandBufferInfoCount;
                so += sis[i].signalSemaphoreInfoCount;
            }
        }
        hd->in_flight_ops++;
        pthread_mutex_unlock(&s->lock);
        pthread_mutex_lock(&hq->queue_lock);
        VkResult vr = VK_SUCCESS;
        bool partial_submit = false;
        if (split_batches) {
            for (uint32_t i = 0u; i < scnt; ++i) {
                VkFence bf = (i + 1u == scnt) ? (VkFence)fence_raw : VK_NULL_HANDLE;
                vr = fn(q, 1u, &sis[i], bf);
                if (vr != VK_SUCCESS) {
                    partial_submit = i != 0u;
                    break;
                }
            }
        } else {
            vr = fn(q, scnt, scnt ? sis : NULL, (VkFence)fence_raw);
        }
        if (vr == VK_SUCCESS && wait_idle_fn) {
            vr = wait_idle_fn(q);
        }
        pthread_mutex_unlock(&hq->queue_lock);
        pthread_mutex_lock(&s->lock);
        hd->in_flight_ops--;
        if (hd->in_flight_ops == 0u && hd->destroying) pthread_cond_broadcast(&hd->drain_cond);
        {
            uint64_t max_w = 0u, max_s = 0u;
            for (uint32_t i = 0u; i < wu; ++i) if (wsems[i].value > max_w) max_w = wsems[i].value;
            for (uint32_t i = 0u; i < su; ++i) if (ssems[i].value > max_s) max_s = ssems[i].value;
            smeta.queue_id = q_id;
            smeta.batch_count = scnt;
            smeta.wait_sem_count = wu;
            smeta.sig_sem_count = su;
            smeta.wait_sem_id = wu ? wsem_ids[0] : 0u;
            smeta.sig_sem_id = su ? ssem_ids[0] : 0u;
            smeta.submit_tid_sig = host_current_tid_sig(s);
            smeta.batch_trace_count = bt_count;
            if (bt_count > 0u) memcpy(smeta.batches, batch_traces, bt_count * sizeof(HostBatchTrace));
            uint32_t seq = host_record_submit_ex(hd, 2u, max_w, max_s, cu, vr, &agg_stats, &smeta);
            if (vr != VK_SUCCESS) {
                host_record_first_fail(hd, "queue_submit2", "submit", seq, vr);
                host_dump_recent_submits(hd, "queue_submit2", vr);
                if (partial_submit) {
                    /* The prefix has no final fence. Never free its resources on error. */
                    if (!hd->quarantined)
                        host_quarantine_device_locked(s, hd, "partial_queue_submit2", 0u);
                    return VK_ERROR_DEVICE_LOST;
                }
            }
        }
        return vr;
    }
    default:
        return VK_ERROR_FEATURE_NOT_PRESENT;
    }
}

#ifdef UML_VK_HOST_TEST
static VkResult handle_rpc(HostSession *s, uint32_t opcode, uint32_t req_flags,
                           const uint8_t *req_data, size_t req_len, RemBuf *resp, uint32_t *resp_flags) {
    return handle_rpc_ex(s, opcode, req_flags, req_data, req_len, resp, resp_flags, NULL);
}
#endif

/* -------------------------------------------------------------------------
 * Client connection thread (fail-closed auth + SO_RCVTIMEO + joinable shutdown)
 * ------------------------------------------------------------------------- */
static void mark_client_slot_exited(uint32_t slot_idx) {
    pthread_mutex_lock(&g_clients_lock);
    if (slot_idx < UML_VK_MAX_TRACKED_CLIENTS) {
        g_clients[slot_idx].fd = -1;
        g_clients[slot_idx].exited = true;
    }
    pthread_mutex_unlock(&g_clients_lock);
}

static uint32_t reap_exited_clients(void) {
    pthread_t to_join[UML_VK_MAX_TRACKED_CLIENTS];
    uint32_t join_cnt = 0u;
    uint32_t still_running = 0u;

    pthread_mutex_lock(&g_clients_lock);
    for (uint32_t i = 0u; i < UML_VK_MAX_TRACKED_CLIENTS; ++i) {
        if (!g_clients[i].active) continue;
        if (g_clients[i].exited) {
            to_join[join_cnt++] = g_clients[i].tid;
            g_clients[i].active = false;
            g_clients[i].exited = false;
            g_clients[i].fd = -1;
        } else {
            still_running++;
        }
    }
    pthread_mutex_unlock(&g_clients_lock);

    for (uint32_t i = 0u; i < join_cnt; ++i) {
        (void)pthread_join(to_join[i], NULL);
    }
    return still_running;
}

static bool host_accepting(void) {
    return !g_shutdown_requested && !atomic_load(&g_quarantine_seen);
}

static uint32_t drain_owned_clients(void) {
    /* Wake all worker threads blocked on recv() by shutting down active client sockets */
    pthread_mutex_lock(&g_clients_lock);
    for (uint32_t i = 0u; i < UML_VK_MAX_TRACKED_CLIENTS; ++i) {
        if (g_clients[i].active && !g_clients[i].exited && g_clients[i].fd >= 0) {
            (void)shutdown(g_clients[i].fd, SHUT_RDWR);
        }
    }
    pthread_mutex_unlock(&g_clients_lock);

    /* Join all worker threads cleanly within bounded 2s grace window */
    uint32_t remaining = reap_exited_clients();
    for (int i = 0; i < 40 && remaining > 0u; ++i) {
        usleep(50000);
        remaining = reap_exited_clients();
    }
    return remaining;
}

static void *client_thread(void *arg) {
    uint32_t slot_idx = (uint32_t)(uintptr_t)arg;
    pthread_mutex_lock(&g_clients_lock);
    int cfd = (slot_idx < UML_VK_MAX_TRACKED_CLIENTS) ? g_clients[slot_idx].fd : -1;
    pthread_mutex_unlock(&g_clients_lock);
    if (cfd < 0) {
        mark_client_slot_exited(slot_idx);
        return NULL;
    }

    int one = 1;
    setsockopt(cfd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    int buf_sz = 1 << 20;
    setsockopt(cfd, SOL_SOCKET, SO_RCVBUF, &buf_sz, sizeof(buf_sz));
    setsockopt(cfd, SOL_SOCKET, SO_SNDBUF, &buf_sz, sizeof(buf_sz));

    /* Enforce strict auth handshake timeout */
    struct timeval auth_tv = { .tv_sec = (time_t)VKREM_AUTH_TIMEOUT_SEC, .tv_usec = 0 };
    setsockopt(cfd, SOL_SOCKET, SO_RCVTIMEO, &auth_tv, sizeof(auth_tv));

    VkRemAuthReq areq;
    if (!sock_recv_all(cfd, &areq, sizeof(areq))) {
        mark_client_slot_exited(slot_idx);
        close(cfd);
        return NULL;
    }

    VkRemAuthResp aresp = {
        .magic = VKREM_MAGIC,
        .status = VKREM_AUTH_FAILED,
        .flags = g_hostfs_dir[0] ? VKREM_FLAG_HOSTFS : 0u,
        .reserved = VKREM_PROTO_VERSION,
    };
    bool version_ok = (areq.version >= VKREM_PROTO_VERSION_MIN && areq.version <= VKREM_PROTO_VERSION_MAX);
    if (areq.magic != VKREM_MAGIC || !version_ok ||
        !ct_eq(areq.token, g_auth_token, VKREM_TOKEN_HEX_LEN)) {
        fprintf(stderr, "uml_vk_host: AUTH_REJECTED\n");
        (void)sock_send_all(cfd, &aresp, sizeof(aresp));
        mark_client_slot_exited(slot_idx);
        close(cfd);
        return NULL;
    }
    aresp.status = VKREM_AUTH_OK;
    if (areq.version >= 2u) {
        aresp.flags |= VKREM_FLAG_PIPELINE_RENDERING | VKREM_FLAG_BATCH_RPC | VKREM_FLAG_PIPELINE_DEPTH_CLIP;
        pthread_mutex_lock(&g_comp_table.lock);
        if (g_comp_table.connected) {
            aresp.flags |= VKREM_FLAG_HOST_COMPOSITE | VKREM_FLAG_ASYNC_PRESENT;
        }
        pthread_mutex_unlock(&g_comp_table.lock);
    }
    if (!sock_send_all(cfd, &aresp, sizeof(aresp))) {
        mark_client_slot_exited(slot_idx);
        close(cfd);
        return NULL;
    }

    /* Clear receive timeout after auth completes */
    struct timeval zero_tv = { .tv_sec = 0, .tv_usec = 0 };
    setsockopt(cfd, SOL_SOCKET, SO_RCVTIMEO, &zero_tv, sizeof(zero_tv));

    /* Each guest VkInstance owns one authenticated stream. A compositor and
     * its Qt clients must not share dispatch tables or numeric handles.
     * Allocation and handle quotas stay global across all connections. */
    HostSession session = {0};
    session.supports_depth_clip = (aresp.flags & VKREM_FLAG_PIPELINE_DEPTH_CLIP) != 0;
    if (!uml_vk_ht_init(&session.ht, g_quota_cfg.max_handles) ||
        pthread_mutex_init(&session.lock, NULL) != 0) {
        uml_vk_ht_destroy(&session.ht);
        mark_client_slot_exited(slot_idx);
        close(cfd);
        return NULL;
    }
    pthread_mutex_lock(&g_clients_lock);
    g_active_sessions++;
    pthread_mutex_unlock(&g_clients_lock);

    RemBuf resp;
    rb_init(&resp, 65536u);
    uint8_t *req_buf = NULL;
    size_t req_cap = 0u;

    while (!g_shutdown_requested) {
        VkRemReqHdr hdr;
        if (!sock_recv_all(cfd, &hdr, sizeof(hdr))) break;
        if (hdr.payload_len > VKREM_MAX_PAYLOAD_BYTES) break;
        if (hdr.payload_len > req_cap) {
            uint8_t *nb = (uint8_t *)realloc(req_buf, hdr.payload_len);
            if (!nb) break;
            req_buf = nb;
            req_cap = hdr.payload_len;
        }
        if (hdr.payload_len > 0u && !sock_recv_all(cfd, req_buf, hdr.payload_len)) break;

        rb_reset(&resp);
        uint32_t rflags = 0u;
        uint32_t retired_mask = 0u;
        pthread_mutex_lock(&session.lock);
        VkResult vr = handle_rpc_ex(&session, hdr.opcode, hdr.flags, req_buf, hdr.payload_len,
                                    &resp, &rflags, &retired_mask);
        pthread_mutex_unlock(&session.lock);

        if (resp.oom) {
            rb_reset(&resp);
            vr = VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        VkRemRespHdr rhdr = {
            .vk_result = (int32_t)vr,
            .flags = rflags,
            .payload_len = (uint32_t)resp.len,
            .reserved = retired_mask,
        };
        if (!sock_send_all(cfd, &rhdr, sizeof(rhdr))) break;
        if (resp.len > 0u && !sock_send_all(cfd, resp.data, resp.len)) break;
        if (session.quarantined_devs) break;
    }

    free(req_buf);
    rb_free(&resp);
    pthread_mutex_lock(&session.lock);
    destroy_session_locked(&session);
    pthread_mutex_unlock(&session.lock);
    pthread_mutex_destroy(&session.lock);
    pthread_mutex_lock(&g_clients_lock);
    if (--g_active_sessions == 0u) hostfs_cleanup_xfer_files(g_hostfs_dir);
    pthread_mutex_unlock(&g_clients_lock);
    mark_client_slot_exited(slot_idx);
    close(cfd);
    return NULL;
}

static bool load_token_file(const char *path) {
    int fd = open(path, O_RDONLY | O_NOFOLLOW);
    if (fd < 0) return false;
    char tmp[128];
    ssize_t n = read(fd, tmp, sizeof(tmp) - 1u);
    close(fd);
    if (n < (ssize_t)VKREM_TOKEN_HEX_LEN) return false;
    memcpy(g_auth_token, tmp, VKREM_TOKEN_HEX_LEN);
    return true;
}

static void on_shutdown_signal(int sig) {
    (void)sig;
    g_shutdown_requested = 1;
}

static bool write_ready_file_atomic(const char *path, int port) {
    if (!path || path[0] == '\0') return true;
    char tmp[640];
    int n = snprintf(tmp, sizeof(tmp), "%s.tmp.%ld", path, (long)getpid());
    if (n <= 0 || (size_t)n >= sizeof(tmp)) return false;
    unlink(tmp);
    int fd = open(tmp, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW, 0600);
    if (fd < 0) return false;
    char line[64];
    int len = snprintf(line, sizeof(line), "READY %d %ld\n", port, (long)getpid());
    bool ok = (len > 0 && write(fd, line, (size_t)len) == (ssize_t)len);
    close(fd);
    if (!ok || rename(tmp, path) != 0) {
        unlink(tmp);
        return false;
    }
    return true;
}

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = on_shutdown_signal;
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);

    int port = 0;
    const char *token_file = NULL;
    const char *composite_sock = NULL;
    bool run_probe = false;
    const char *probe_out = NULL;
    bool single_alloc_set = false;

    for (int i = 1; i < argc; ++i) {
        if (strcmp(argv[i], "--isolated-diagnostics") == 0) {
            g_isolated_diagnostics = true;
        } else if (strcmp(argv[i], "--port") == 0 && i + 1 < argc) {
            port = atoi(argv[++i]);
        } else if (strcmp(argv[i], "--token-file") == 0 && i + 1 < argc) {
            token_file = argv[++i];
        } else if (strcmp(argv[i], "--composite-sock") == 0 && i + 1 < argc) {
            composite_sock = argv[++i];
        } else if (strcmp(argv[i], "--quota-bytes") == 0 && i + 1 < argc) {
            g_quota_cfg.quota_bytes = strtoull(argv[++i], NULL, 10);
        } else if (strcmp(argv[i], "--max-single-alloc-bytes") == 0 && i + 1 < argc) {
            g_quota_cfg.max_single_alloc_bytes = strtoull(argv[++i], NULL, 10);
            single_alloc_set = true;
        } else if (strcmp(argv[i], "--max-alloc-count") == 0 && i + 1 < argc) {
            g_quota_cfg.max_alloc_count = (uint32_t)strtoul(argv[++i], NULL, 10);
        } else if (strcmp(argv[i], "--max-handles") == 0 && i + 1 < argc) {
            g_quota_cfg.max_handles = (uint32_t)strtoul(argv[++i], NULL, 10);
        } else if (strcmp(argv[i], "--max-clients") == 0 && i + 1 < argc) {
            g_max_clients = (uint32_t)strtoul(argv[++i], NULL, 10);
        } else if (strcmp(argv[i], "--hostfs-dir") == 0 && i + 1 < argc) {
            snprintf(g_hostfs_dir, sizeof(g_hostfs_dir), "%s", argv[++i]);
        } else if (strcmp(argv[i], "--ready-file") == 0 && i + 1 < argc) {
            snprintf(g_ready_file, sizeof(g_ready_file), "%s", argv[++i]);
        } else if (strcmp(argv[i], "--probe") == 0) {
            run_probe = true;
        } else if (strcmp(argv[i], "--probe-out") == 0 && i + 1 < argc) {
            probe_out = argv[++i];
        }
    }

#ifdef ORCHESTELLA_QA_TURNIP_SHA256
    if (!g_isolated_diagnostics) return 2;
#endif
    if (g_isolated_diagnostics && (run_probe || composite_sock || g_hostfs_dir[0])) {
        fprintf(stderr, "isolated diagnostics require a standalone readback host\n");
        return 2;
    }
    if (run_probe) {
        return uml_vk_run_probe(probe_out, g_quota_cfg.quota_bytes);
    }

    if (!single_alloc_set || g_quota_cfg.max_single_alloc_bytes > g_quota_cfg.quota_bytes) {
        g_quota_cfg.max_single_alloc_bytes = g_quota_cfg.quota_bytes;
    }
    if (g_quota_cfg.max_handles == 0u) g_quota_cfg.max_handles = VKREM_DEFAULT_MAX_HANDLES;
    if (g_max_clients == 0u) g_max_clients = VKREM_DEFAULT_MAX_CLIENTS;
    if (g_max_clients > UML_VK_MAX_TRACKED_CLIENTS) g_max_clients = UML_VK_MAX_TRACKED_CLIENTS;
    for (uint32_t i = 0u; i < UML_VK_MAX_TRACKED_CLIENTS; ++i) {
        g_clients[i].active = false;
        g_clients[i].exited = false;
        g_clients[i].fd = -1;
    }

    if (port <= 0 || port > 65535 || !token_file || !load_token_file(token_file)) {
        fprintf(stderr, "uml_vk_host: invalid --port or --token-file\n");
        return 2;
    }
    if (composite_sock && (composite_sock[0] == '\0' || strlen(composite_sock) > 107u)) {
        fprintf(stderr, "uml_vk_host: invalid --composite-sock length\n");
        return 2;
    }
    if (!uml_vk_quota_init(&g_quota, &g_quota_cfg)) {
        fprintf(stderr, "uml_vk_host: quota init failed\n");
        return 3;
    }
    if (!load_host_vulkan()) {
        uml_vk_quota_destroy(&g_quota);
        return 3;
    }
    if (composite_sock) {
        if (!comp_connect_socket(composite_sock)) {
            fprintf(stderr, "uml_vk_host: composite socket connect failed; continuing in fallback mode\n");
        }
    }

    int lfd = socket(AF_INET, SOCK_STREAM, 0);
    if (lfd < 0) return 4;
    int one = 1;
    setsockopt(lfd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = htons((uint16_t)port);
    if (bind(lfd, (struct sockaddr *)&addr, sizeof(addr)) != 0 || listen(lfd, (int)g_max_clients) != 0) {
        fprintf(stderr, "uml_vk_host: bind/listen port %d failed errno=%d\n", port, errno);
        close(lfd);
        return 5;
    }

    if (g_ready_file[0] != '\0') {
        (void)write_ready_file_atomic(g_ready_file, port);
    }
    fprintf(stderr, "uml_vk_host: listening 127.0.0.1:%d quota=%llu max_clients=%u hostfs=%s pid=%ld\n",
            port, (unsigned long long)g_quota_cfg.quota_bytes, g_max_clients,
            g_hostfs_dir[0] ? "on" : "off", (long)getpid());
    {
        char self_sha[65];
        uint64_t self_sz = 0u;
        char spv_dir[256];
        bool spv_dump_on = host_diag_dump_spv_dir_env(spv_dir);
        uint64_t skip_fs = host_diag_skip_fs_hash_env();
        (void)host_sha256_self_exe(self_sha, &self_sz);
        const char *dext = host_isolated_env("ORCHESTELLA_VK_DIAG_DISABLE_EXT");
        fprintf(stderr,
                "[uml-vk-host] binary sha256=%s size=%llu transport=tcp hostfs=%s composite=%s push_desc=%s "
                "serialize_submit=%u full_barrier=%u force_linear=%u force_load_clear=%u split_batches=%u "
                "barrier2_to_1=%u disable_ext=%u skip_fs_hash=%016llx dump_spv=%u max_draws=%u\n",
                self_sha, (unsigned long long)self_sz,
                g_hostfs_dir[0] ? "on" : "off",
                g_comp_table.connected ? "on" : "off",
                host_diag_disable_push_desc() ? "disabled" : "enabled",
                host_diag_serialize_submit_env() ? 1u : 0u,
                host_diag_force_full_barrier_env() ? 1u : 0u,
                host_diag_force_linear_images_env() ? 1u : 0u,
                host_diag_force_load_clear_env() ? 1u : 0u,
                host_diag_split_submit_batches_env() ? 1u : 0u,
                host_diag_barrier2_to_barrier1_env() ? 1u : 0u,
                (dext && dext[0] != '\0') ? 1u : 0u,
                (unsigned long long)skip_fs,
                spv_dump_on ? 1u : 0u,
                host_diag_max_draws_env());
    }

    while (host_accepting()) {
        (void)reap_exited_clients();
        struct pollfd pfd = { .fd = lfd, .events = POLLIN, .revents = 0 };
        int pr = poll(&pfd, 1u, 250);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pr == 0 || (pfd.revents & POLLIN) == 0) continue;

        int cfd = accept(lfd, NULL, NULL);
        if (cfd < 0) {
            if (errno == EINTR) continue;
            break;
        }

        uint32_t active_cnt = reap_exited_clients();
        if (!host_accepting() || active_cnt >= g_max_clients) {
            close(cfd);
            continue;
        }

        uint32_t slot = UML_VK_MAX_TRACKED_CLIENTS;
        pthread_mutex_lock(&g_clients_lock);
        for (uint32_t i = 0u; i < g_max_clients && i < UML_VK_MAX_TRACKED_CLIENTS; ++i) {
            if (!g_clients[i].active) {
                slot = i;
                g_clients[i].active = true;
                g_clients[i].exited = false;
                g_clients[i].fd = cfd;
                break;
            }
        }
        pthread_mutex_unlock(&g_clients_lock);

        if (slot >= UML_VK_MAX_TRACKED_CLIENTS) {
            close(cfd);
            continue;
        }
        if (pthread_create(&g_clients[slot].tid, NULL, client_thread, (void *)(uintptr_t)slot) != 0) {
            pthread_mutex_lock(&g_clients_lock);
            g_clients[slot].active = false;
            g_clients[slot].exited = false;
            g_clients[slot].fd = -1;
            pthread_mutex_unlock(&g_clients_lock);
            close(cfd);
        }
    }

    close(lfd);
    if (g_ready_file[0] != '\0') unlink(g_ready_file);

    uint32_t remaining = drain_owned_clients();
    hostfs_cleanup_xfer_files(g_hostfs_dir);

    /* If a worker thread is irreversibly stuck inside a vendor Vulkan blocking wait,
     * NEVER destroy shared mutexes/tables or dlclose(libvulkan.so) underneath it! */
    if (remaining > 0u || atomic_load(&g_quarantine_seen)) {
        fprintf(stderr, "[uml-vk-host] isolated_exit remaining=%u quarantine=%u\n",
                remaining, (unsigned)atomic_load(&g_quarantine_seen));
        _exit(2);
    }

    pthread_mutex_lock(&g_comp_table.lock);
    comp_disconnect_locked(&g_comp_table);
    if (g_comp_table.libandroid) {
        dlclose(g_comp_table.libandroid);
        g_comp_table.libandroid = NULL;
    }
    pthread_mutex_unlock(&g_comp_table.lock);
    uml_vk_quota_destroy(&g_quota);
    if (g_vk_lib) dlclose(g_vk_lib);
    return 0;
}
