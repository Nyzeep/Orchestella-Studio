/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Native ASan/UBSan unit test suite for Orchestella Guest Vulkan ICD (W04-09). */
#define _GNU_SOURCE
#define VK_NO_PROTOTYPES
#define VK_USE_PLATFORM_WAYLAND_KHR

#include <arpa/inet.h>
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>
#include <vulkan/vk_icd.h>
#include <vulkan/vulkan.h>

#include "generated/vk_remoting_pnext_gen.h"
#include "src/vk_remoting_proto.h"
#include "src/uml_vk_config.h"

/* Direct declarations of Khronos Loader ICD v5 exported entrypoints */
extern VKAPI_ATTR VkResult VKAPI_CALL vk_icdNegotiateLoaderICDInterfaceVersion(uint32_t *pSupportedVersion);
extern VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vk_icdGetInstanceProcAddr(VkInstance instance, const char *pName);
extern VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vk_icdGetPhysicalDeviceProcAddr(VkInstance instance, const char *pName);

static const char *TEST_TOKEN = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

static void write_text_file(const char *path, const char *content) {
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    assert(fd >= 0);
    size_t len = strlen(content);
    ssize_t w = write(fd, content, len);
    assert(w == (ssize_t)len);
    close(fd);
}

static void clear_vk_env(void) {
    unsetenv("ORCHESTELLA_VK_HOST");
    unsetenv("ORCHESTELLA_VK_PORT");
    unsetenv("ORCHESTELLA_VK_TOKEN");
    unsetenv("ORCHESTELLA_VK_TOKEN_FILE");
    unsetenv("ORCHESTELLA_VK_HOSTFS_DIR");
    unsetenv("ORCHESTELLA_VK_DEBUG");
}

/* -------------------------------------------------------------------------
 * Loopback Mock Protocol v2 Host Server
 * ------------------------------------------------------------------------- */
typedef struct MockHostState {
    int             listen_fd;
    int             port;
    pthread_t       tid;
    atomic_bool     stop;
    char            expected_token[VKREM_TOKEN_HEX_LEN + 1u];
    char            hostfs_dir[512];
    bool            enable_hostfs;
    bool            corrupt_hostfs_read;
    bool            kill_on_next_submit;

    /* Observed protocol telemetry */
    uint32_t        last_auth_version;
    uint32_t        auth_accepts;
    uint32_t        auth_rejects;

    bool            saw_wsi_inst_ext;
    bool            saw_allowed_inst_ext;
    bool            saw_wsi_dev_ext;
    bool            saw_allowed_dev_ext;

    uint32_t        seen_get_phys_props2;
    uint32_t        seen_get_phys_feat2;
    uint32_t        seen_get_phys_mem_props2;
    uint32_t        seen_get_phys_qf_props2;
    uint32_t        seen_get_phys_fmt_props2;
    uint32_t        seen_get_phys_img_fmt_props2;
    uint32_t        seen_get_dev_queue2;
    uint32_t        seen_get_buf_mem_req2;
    uint32_t        seen_get_img_mem_req2;
    uint32_t        seen_get_dev_buf_mem_req;
    uint32_t        seen_get_dev_img_mem_req;
    uint32_t        seen_bind_buf_mem2;
    uint32_t        seen_bind_img_mem2;
    uint32_t        seen_flush_ranges;
    uint32_t        seen_invalidate_ranges;
    uint32_t        seen_create_tpl;
    uint32_t        seen_update_tpl;
    uint32_t        seen_destroy_tpl;
    uint32_t        seen_queue_submit;
    uint32_t        seen_empty_signal_submit;
    uint32_t        seen_hostfs_write;
    uint32_t        seen_hostfs_read;
    uint32_t        seen_inline_read;

    /* Command stream observations */
    uint32_t        seen_cmd_begin_rendering;
    uint32_t        seen_cmd_end_rendering;
    uint32_t        seen_cmd_begin_rp2;
    uint32_t        seen_cmd_next_sp2;
    uint32_t        seen_cmd_end_rp2;
    uint32_t        seen_cmd_copy_buf2;
    uint32_t        seen_cmd_copy_img2;
    uint32_t        seen_cmd_blit_img2;
    uint32_t        seen_cmd_copy_b2i2;
    uint32_t        seen_cmd_copy_i2b2;
    uint32_t        seen_cmd_resolve_img2;
    uint32_t        seen_cmd_barrier2;
    uint32_t        seen_cmd_set_ev2;
    uint32_t        seen_cmd_reset_ev2;
    uint32_t        seen_cmd_wait_ev;
    uint32_t        seen_cmd_wait_ev2;
    uint32_t        seen_cmd_ts2;
    uint32_t        seen_cmd_copy_i2b_v1;
    bool            saw_raw_present_layout;

    /* Backing memory for OP_MEM_WRITE / OP_MEM_READ */
    uint8_t        *mem_store;
    size_t          mem_store_size;
    uint64_t        next_handle;
    uint32_t        hostfs_read_seq;
} MockHostState;

static void mock_parse_cmd_stream(MockHostState *m, const uint8_t *data, size_t len) {
    RemReader r;
    rr_init(&r, data, len);
    while (r.pos < r.len && !r.err) {
        uint32_t op = rr_u32(&r);
        switch (op) {
        case CMD_BEGIN_RENDERING: {
            m->seen_cmd_begin_rendering++;
            (void)rr_u32(&r); /* flags */
            VkRect2D area; rr_read(&r, &area, sizeof(area));
            (void)rr_u32(&r); (void)rr_u32(&r);
            uint32_t cc = rr_u32(&r), hd = rr_u32(&r), hs = rr_u32(&r);
            uint32_t tot = cc + (hd ? 1u : 0u) + (hs ? 1u : 0u);
            for (uint32_t i = 0; i < tot; ++i) {
                (void)rr_u64(&r);
                uint32_t lay = rr_u32(&r);
                if (lay == (uint32_t)VK_IMAGE_LAYOUT_PRESENT_SRC_KHR) m->saw_raw_present_layout = true;
                (void)rr_u32(&r); (void)rr_u64(&r); (void)rr_u32(&r);
                (void)rr_u32(&r); (void)rr_u32(&r);
                VkClearValue cv; rr_read(&r, &cv, sizeof(cv));
            }
            break;
        }
        case CMD_END_RENDERING:
            m->seen_cmd_end_rendering++;
            break;
        case CMD_BEGIN_RENDER_PASS2: {
            m->seen_cmd_begin_rp2++;
            (void)rr_u64(&r); (void)rr_u64(&r);
            VkRect2D area; rr_read(&r, &area, sizeof(area));
            uint32_t cvc = rr_u32(&r); (void)rr_u32(&r); uint32_t hi = rr_u32(&r);
            if (cvc) (void)rr_view(&r, cvc * sizeof(VkClearValue));
            if (hi) { uint32_t vc = rr_u32(&r); (void)rr_view(&r, vc * 8u); }
            break;
        }
        case CMD_NEXT_SUBPASS2:
            m->seen_cmd_next_sp2++;
            (void)rr_u32(&r);
            break;
        case CMD_END_RENDER_PASS2:
            m->seen_cmd_end_rp2++;
            break;
        case CMD_COPY_BUFFER2: {
            m->seen_cmd_copy_buf2++;
            (void)rr_u64(&r); (void)rr_u64(&r);
            uint32_t rc = rr_u32(&r);
            (void)rr_view(&r, rc * 24u);
            break;
        }
        case CMD_COPY_IMAGE2: {
            m->seen_cmd_copy_img2++;
            (void)rr_u64(&r); (void)rr_u32(&r); (void)rr_u64(&r); (void)rr_u32(&r);
            uint32_t rc = rr_u32(&r);
            (void)rr_view(&r, rc * sizeof(VkImageCopy));
            break;
        }
        case CMD_BLIT_IMAGE2: {
            m->seen_cmd_blit_img2++;
            (void)rr_u64(&r); (void)rr_u32(&r); (void)rr_u64(&r); (void)rr_u32(&r);
            uint32_t rc = rr_u32(&r); (void)rr_u32(&r);
            (void)rr_view(&r, rc * sizeof(VkImageBlit));
            break;
        }
        case CMD_COPY_BUFFER_TO_IMAGE2: {
            m->seen_cmd_copy_b2i2++;
            (void)rr_u64(&r); (void)rr_u64(&r); (void)rr_u32(&r);
            uint32_t rc = rr_u32(&r);
            (void)rr_view(&r, rc * sizeof(VkBufferImageCopy));
            break;
        }
        case CMD_COPY_IMAGE_TO_BUFFER2: {
            m->seen_cmd_copy_i2b2++;
            (void)rr_u64(&r); (void)rr_u32(&r); (void)rr_u64(&r);
            uint32_t rc = rr_u32(&r);
            (void)rr_view(&r, rc * sizeof(VkBufferImageCopy));
            break;
        }
        case CMD_COPY_IMAGE_TO_BUFFER: {
            m->seen_cmd_copy_i2b_v1++;
            (void)rr_u64(&r); (void)rr_u32(&r); (void)rr_u64(&r);
            uint32_t rc = rr_u32(&r);
            (void)rr_view(&r, rc * sizeof(VkBufferImageCopy));
            break;
        }
        case CMD_RESOLVE_IMAGE2: {
            m->seen_cmd_resolve_img2++;
            (void)rr_u64(&r); (void)rr_u32(&r); (void)rr_u64(&r); (void)rr_u32(&r);
            uint32_t rc = rr_u32(&r);
            (void)rr_view(&r, rc * sizeof(VkImageResolve));
            break;
        }
        case CMD_PIPELINE_BARRIER: {
            (void)rr_u32(&r); (void)rr_u32(&r); (void)rr_u32(&r);
            uint32_t mc = rr_u32(&r), bc = rr_u32(&r), ic = rr_u32(&r);
            (void)rr_view(&r, mc * 8u);
            (void)rr_view(&r, bc * 40u);
            for (uint32_t i = 0; i < ic; ++i) {
                (void)rr_u32(&r); (void)rr_u32(&r);
                uint32_t ol = rr_u32(&r), nl = rr_u32(&r);
                if (ol == (uint32_t)VK_IMAGE_LAYOUT_PRESENT_SRC_KHR ||
                    nl == (uint32_t)VK_IMAGE_LAYOUT_PRESENT_SRC_KHR) {
                    m->saw_raw_present_layout = true;
                }
                (void)rr_u32(&r); (void)rr_u32(&r); (void)rr_u64(&r);
                VkImageSubresourceRange sr; rr_read(&r, &sr, sizeof(sr));
            }
            break;
        }
        case CMD_PIPELINE_BARRIER2:
        case CMD_SET_EVENT2: {
            if (op == CMD_PIPELINE_BARRIER2) m->seen_cmd_barrier2++;
            else { m->seen_cmd_set_ev2++; (void)rr_u64(&r); }
            (void)rr_u32(&r);
            uint32_t mc = rr_u32(&r), bc = rr_u32(&r), ic = rr_u32(&r);
            (void)rr_view(&r, mc * 32u);
            (void)rr_view(&r, bc * 64u);
            for (uint32_t i = 0; i < ic; ++i) {
                (void)rr_u64(&r); (void)rr_u64(&r); (void)rr_u64(&r); (void)rr_u64(&r);
                uint32_t ol = rr_u32(&r), nl = rr_u32(&r);
                if (ol == (uint32_t)VK_IMAGE_LAYOUT_PRESENT_SRC_KHR ||
                    nl == (uint32_t)VK_IMAGE_LAYOUT_PRESENT_SRC_KHR) {
                    m->saw_raw_present_layout = true;
                }
                (void)rr_u32(&r); (void)rr_u32(&r); (void)rr_u64(&r);
                VkImageSubresourceRange sr; rr_read(&r, &sr, sizeof(sr));
            }
            break;
        }
        case CMD_RESET_EVENT2:
            m->seen_cmd_reset_ev2++;
            (void)rr_u64(&r); (void)rr_u64(&r);
            break;
        case CMD_WAIT_EVENTS: {
            m->seen_cmd_wait_ev++;
            uint32_t ec = rr_u32(&r);
            (void)rr_u32(&r); (void)rr_u32(&r);
            uint32_t mc = rr_u32(&r), bc = rr_u32(&r), ic = rr_u32(&r);
            (void)rr_view(&r, ec * 8u);
            (void)rr_view(&r, mc * 8u);
            (void)rr_view(&r, bc * 40u);
            for (uint32_t i = 0; i < ic; ++i) {
                (void)rr_u32(&r); (void)rr_u32(&r);
                uint32_t ol = rr_u32(&r), nl = rr_u32(&r);
                if (ol == (uint32_t)VK_IMAGE_LAYOUT_PRESENT_SRC_KHR ||
                    nl == (uint32_t)VK_IMAGE_LAYOUT_PRESENT_SRC_KHR) {
                    m->saw_raw_present_layout = true;
                }
                (void)rr_u32(&r); (void)rr_u32(&r); (void)rr_u64(&r);
                VkImageSubresourceRange sr; rr_read(&r, &sr, sizeof(sr));
            }
            break;
        }
        case CMD_WAIT_EVENTS2: {
            m->seen_cmd_wait_ev2++;
            uint32_t ec = rr_u32(&r);
            (void)rr_view(&r, ec * 8u);
            for (uint32_t e = 0; e < ec; ++e) {
                (void)rr_u32(&r);
                uint32_t mc = rr_u32(&r), bc = rr_u32(&r), ic = rr_u32(&r);
                (void)rr_view(&r, mc * 32u);
                (void)rr_view(&r, bc * 64u);
                for (uint32_t i = 0; i < ic; ++i) {
                    (void)rr_u64(&r); (void)rr_u64(&r); (void)rr_u64(&r); (void)rr_u64(&r);
                    (void)rr_u32(&r); (void)rr_u32(&r); (void)rr_u32(&r); (void)rr_u32(&r);
                    (void)rr_u64(&r);
                    VkImageSubresourceRange sr; rr_read(&r, &sr, sizeof(sr));
                }
            }
            break;
        }
        case CMD_WRITE_TIMESTAMP2:
            m->seen_cmd_ts2++;
            (void)rr_u64(&r); (void)rr_u64(&r); (void)rr_u32(&r);
            break;
        default:
            r.err = true;
            break;
        }
    }
    assert(!r.err);
}

static VkResult mock_handle_rpc(MockHostState *m, int cfd, uint32_t opcode, uint32_t req_flags,
                                const uint8_t *req_data, size_t req_len,
                                RemBuf *resp, uint32_t *resp_flags, bool *drop_conn) {
    RemReader r;
    rr_init(&r, req_data, req_len);
    *resp_flags = 0u;
    *drop_conn = false;

    switch (opcode) {
    case OP_CREATE_INSTANCE: {
        (void)rr_u32(&r); /* api_ver */
        uint32_t ecnt = rr_u32(&r);
        for (uint32_t i = 0; i < ecnt; ++i) {
            char *s = rr_str_dup(&r);
            if (s) {
                if (strcmp(s, VK_KHR_SURFACE_EXTENSION_NAME) == 0 ||
                    strcmp(s, VK_KHR_WAYLAND_SURFACE_EXTENSION_NAME) == 0 ||
                    strcmp(s, VK_KHR_GET_SURFACE_CAPABILITIES_2_EXTENSION_NAME) == 0) {
                    m->saw_wsi_inst_ext = true;
                }
                if (strcmp(s, VK_KHR_GET_PHYSICAL_DEVICE_PROPERTIES_2_EXTENSION_NAME) == 0) {
                    m->saw_allowed_inst_ext = true;
                }
                free(s);
            }
        }
        rb_u64(resp, m->next_handle++);
        return VK_SUCCESS;
    }
    case OP_DESTROY_INSTANCE:
    case OP_DESTROY_DEVICE:
    case OP_FREE_MEMORY:
    case OP_DESTROY_BUFFER:
    case OP_DESTROY_IMAGE:
    case OP_DESTROY_COMMAND_POOL:
    case OP_FREE_COMMAND_BUFFERS:
    case OP_RESET_COMMAND_BUFFER:
    case OP_DESTROY_FENCE:
    case OP_RESET_FENCES:
    case OP_WAIT_FOR_FENCES:
    case OP_DESTROY_SEMAPHORE:
    case OP_DEVICE_WAIT_IDLE:
    case OP_QUEUE_WAIT_IDLE:
        return VK_SUCCESS;

    case OP_ENUMERATE_PHYSICAL_DEVICES:
        rb_u32(resp, 1u);
        rb_u64(resp, m->next_handle++);
        return VK_SUCCESS;

    case OP_GET_PHYS_DEV_PROPERTIES2: {
        m->seen_get_phys_props2++;
        (void)rr_u64(&r);
        uint32_t pcnt = rr_u32(&r);
        VkPhysicalDeviceProperties props;
        memset(&props, 0, sizeof(props));
        props.apiVersion = VK_API_VERSION_1_3;
        props.vendorID = 0x1AF4u;
        snprintf(props.deviceName, sizeof(props.deviceName), "Orchestella Mock GPU");
        rb_write(resp, &props, sizeof(props));
        uint32_t built = 0u;
        VkStructureType types[16];
        for (uint32_t i = 0; i < pcnt && i < 16u; ++i) {
            types[i] = (VkStructureType)rr_u32(&r);
            if (types[i] == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES) built++;
        }
        rb_u32(resp, built);
        for (uint32_t i = 0; i < pcnt && i < 16u; ++i) {
            if (types[i] == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES) {
                VkPhysicalDeviceDriverProperties dp;
                memset(&dp, 0, sizeof(dp));
                dp.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES;
                snprintf(dp.driverName, sizeof(dp.driverName), "OrchestellaMock");
                rb_u32(resp, (uint32_t)dp.sType);
                rb_u32(resp, (uint32_t)sizeof(dp));
                rb_write(resp, &dp, sizeof(dp));
            }
        }
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_FEATURES2: {
        m->seen_get_phys_feat2++;
        (void)rr_u64(&r);
        uint32_t pcnt = rr_u32(&r);
        VkPhysicalDeviceFeatures f;
        memset(&f, 0, sizeof(f));
        f.samplerAnisotropy = VK_TRUE;
        rb_write(resp, &f, sizeof(f));
        uint32_t built = 0u;
        VkStructureType types[16];
        for (uint32_t i = 0; i < pcnt && i < 16u; ++i) {
            types[i] = (VkStructureType)rr_u32(&r);
            if (types[i] == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DYNAMIC_RENDERING_FEATURES) built++;
        }
        rb_u32(resp, built);
        for (uint32_t i = 0; i < pcnt && i < 16u; ++i) {
            if (types[i] == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DYNAMIC_RENDERING_FEATURES) {
                VkPhysicalDeviceDynamicRenderingFeatures dr;
                memset(&dr, 0, sizeof(dr));
                dr.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DYNAMIC_RENDERING_FEATURES;
                dr.dynamicRendering = VK_TRUE;
                rb_u32(resp, (uint32_t)dr.sType);
                rb_u32(resp, (uint32_t)sizeof(dr));
                rb_write(resp, &dr, sizeof(dr));
            }
        }
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_MEMORY_PROPERTIES: {
        VkPhysicalDeviceMemoryProperties mp;
        memset(&mp, 0, sizeof(mp));
        mp.memoryTypeCount = 2u;
        mp.memoryTypes[0].propertyFlags = VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
        mp.memoryTypes[0].heapIndex = 0u;
        mp.memoryTypes[1].propertyFlags = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
        mp.memoryTypes[1].heapIndex = 0u;
        mp.memoryHeapCount = 1u;
        mp.memoryHeaps[0].size = 256ULL * 1024ULL * 1024ULL;
        mp.memoryHeaps[0].flags = VK_MEMORY_HEAP_DEVICE_LOCAL_BIT;
        rb_write(resp, &mp, sizeof(mp));
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_MEMORY_PROPERTIES2: {
        m->seen_get_phys_mem_props2++;
        (void)rr_u64(&r);
        uint32_t pcnt = rr_u32(&r);
        VkPhysicalDeviceMemoryProperties mp;
        memset(&mp, 0, sizeof(mp));
        mp.memoryTypeCount = 2u;
        mp.memoryTypes[0].propertyFlags = VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
        mp.memoryTypes[1].propertyFlags = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
        mp.memoryHeapCount = 1u;
        mp.memoryHeaps[0].size = 256ULL * 1024ULL * 1024ULL;
        rb_write(resp, &mp, sizeof(mp));
        uint32_t built = 0u;
        VkStructureType types[8];
        for (uint32_t i = 0; i < pcnt && i < 8u; ++i) {
            types[i] = (VkStructureType)rr_u32(&r);
            if (types[i] == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_BUDGET_PROPERTIES_EXT) built++;
        }
        rb_u32(resp, built);
        for (uint32_t i = 0; i < pcnt && i < 8u; ++i) {
            if (types[i] == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_BUDGET_PROPERTIES_EXT) {
                VkPhysicalDeviceMemoryBudgetPropertiesEXT mb;
                memset(&mb, 0, sizeof(mb));
                mb.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_BUDGET_PROPERTIES_EXT;
                mb.heapBudget[0] = 128ULL * 1024ULL * 1024ULL;
                mb.heapUsage[0] = 4ULL * 1024ULL * 1024ULL;
                rb_u32(resp, (uint32_t)mb.sType);
                rb_u32(resp, (uint32_t)sizeof(mb));
                rb_write(resp, &mb, sizeof(mb));
            }
        }
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_QUEUE_FAMILY_PROPERTIES:
    case OP_GET_PHYS_DEV_QUEUE_FAMILY_PROPERTIES2: {
        if (opcode == OP_GET_PHYS_DEV_QUEUE_FAMILY_PROPERTIES2) m->seen_get_phys_qf_props2++;
        VkQueueFamilyProperties qfp;
        memset(&qfp, 0, sizeof(qfp));
        qfp.queueFlags = VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT | VK_QUEUE_TRANSFER_BIT;
        qfp.queueCount = 1u;
        rb_u32(resp, 1u);
        rb_write(resp, &qfp, sizeof(qfp));
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_FORMAT_PROPERTIES2: {
        m->seen_get_phys_fmt_props2++;
        VkFormatProperties fp = {
            .linearTilingFeatures = VK_FORMAT_FEATURE_TRANSFER_SRC_BIT,
            .optimalTilingFeatures = VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT,
            .bufferFeatures = VK_FORMAT_FEATURE_VERTEX_BUFFER_BIT,
        };
        rb_write(resp, &fp, sizeof(fp));
        rb_u64(resp, (uint64_t)fp.linearTilingFeatures | VK_FORMAT_FEATURE_2_STORAGE_READ_WITHOUT_FORMAT_BIT);
        rb_u64(resp, (uint64_t)fp.optimalTilingFeatures);
        rb_u64(resp, (uint64_t)fp.bufferFeatures);
        return VK_SUCCESS;
    }
    case OP_GET_PHYS_DEV_IMAGE_FORMAT_PROPERTIES2: {
        m->seen_get_phys_img_fmt_props2++;
        VkImageFormatProperties ifp;
        memset(&ifp, 0, sizeof(ifp));
        ifp.maxExtent.width = 4096u;
        ifp.maxExtent.height = 4096u;
        ifp.maxExtent.depth = 1u;
        ifp.maxMipLevels = 12u;
        ifp.maxArrayLayers = 64u;
        ifp.sampleCounts = VK_SAMPLE_COUNT_1_BIT;
        ifp.maxResourceSize = 64ULL * 1024ULL * 1024ULL;
        rb_write(resp, &ifp, sizeof(ifp));
        return VK_SUCCESS;
    }
    case OP_ENUMERATE_DEVICE_EXTENSION_PROPERTIES: {
        VkExtensionProperties ep;
        memset(&ep, 0, sizeof(ep));
        /* An older peer can report host-only dynamic state. Mesa 25.0.7
         * calls both commands unconditionally during context creation. */
        const char *names[] = {
            VK_EXT_COLOR_WRITE_ENABLE_EXTENSION_NAME,
            VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME,
            VK_EXT_EXTENDED_DYNAMIC_STATE_2_EXTENSION_NAME,
            VK_EXT_EXTENDED_DYNAMIC_STATE_3_EXTENSION_NAME,
            VK_EXT_VERTEX_INPUT_DYNAMIC_STATE_EXTENSION_NAME,
            VK_EXT_CONDITIONAL_RENDERING_EXTENSION_NAME,
        };
        ep.specVersion = 1u;
        rb_u32(resp, sizeof(names) / sizeof(names[0]));
        for (size_t i = 0; i < sizeof(names) / sizeof(names[0]); ++i) {
            snprintf(ep.extensionName, sizeof(ep.extensionName), "%s", names[i]);
            rb_write(resp, &ep, sizeof(ep));
        }
        return VK_SUCCESS;
    }
    case OP_CREATE_DEVICE: {
        (void)rr_u64(&r);
        uint32_t qcnt = rr_u32(&r);
        for (uint32_t i = 0; i < qcnt; ++i) {
            (void)rr_u32(&r); (void)rr_u32(&r);
            uint32_t qc = rr_u32(&r);
            (void)rr_view(&r, qc * sizeof(float));
        }
        uint32_t ecnt = rr_u32(&r);
        for (uint32_t i = 0; i < ecnt; ++i) {
            char *s = rr_str_dup(&r);
            if (s) {
                if (strcmp(s, VK_KHR_SWAPCHAIN_EXTENSION_NAME) == 0) m->saw_wsi_dev_ext = true;
                if (strcmp(s, VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME) == 0) m->saw_allowed_dev_ext = true;
                free(s);
            }
        }
        rb_u64(resp, m->next_handle++);
        return VK_SUCCESS;
    }
    case OP_GET_DEVICE_QUEUE:
    case OP_GET_DEVICE_QUEUE2:
        if (opcode == OP_GET_DEVICE_QUEUE2) m->seen_get_dev_queue2++;
        rb_u64(resp, m->next_handle++);
        return VK_SUCCESS;

    case OP_ALLOCATE_MEMORY: {
        (void)rr_u64(&r);
        uint64_t sz = rr_u64(&r);
        if (sz > m->mem_store_size) {
            free(m->mem_store);
            m->mem_store = (uint8_t *)calloc(1u, (size_t)sz);
            m->mem_store_size = (size_t)sz;
        }
        rb_u64(resp, m->next_handle++);
        return VK_SUCCESS;
    }
    case OP_MEM_WRITE: {
        (void)rr_u64(&r); (void)rr_u64(&r);
        uint64_t off = rr_u64(&r), sz = rr_u64(&r);
        if (off + sz > m->mem_store_size) return VK_ERROR_MEMORY_MAP_FAILED;
        if ((req_flags & VKREM_FLAG_HOSTFS) && m->hostfs_dir[0] != '\0') {
            uint32_t seq = rr_u32(&r);
            char fname[64];
            snprintf(fname, sizeof(fname), "xfer_w_%u.bin", seq);
            if (!uml_vk_hostfs_read_strict(m->hostfs_dir, fname, m->mem_store + off, (size_t)sz)) {
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            m->seen_hostfs_write++;
        } else {
            const uint8_t *src = rr_view(&r, (size_t)sz);
            if (src && sz > 0u) memcpy(m->mem_store + off, src, (size_t)sz);
        }
        return VK_SUCCESS;
    }
    case OP_MEM_READ: {
        (void)rr_u64(&r); (void)rr_u64(&r);
        uint64_t off = rr_u64(&r), sz = rr_u64(&r);
        if (off + sz > m->mem_store_size) return VK_ERROR_MEMORY_MAP_FAILED;
        if ((req_flags & VKREM_FLAG_HOSTFS) && m->hostfs_dir[0] != '\0') {
            uint32_t seq = ++m->hostfs_read_seq;
            char fname[64];
            snprintf(fname, sizeof(fname), "xfer_r_%u.bin", seq);
            if (!m->corrupt_hostfs_read) {
                if (!uml_vk_hostfs_write_atomic(m->hostfs_dir, fname, m->mem_store + off, (size_t)sz)) {
                    return VK_ERROR_OUT_OF_HOST_MEMORY;
                }
            }
            *resp_flags = VKREM_FLAG_HOSTFS;
            rb_u32(resp, seq);
            rb_u64(resp, sz);
            m->seen_hostfs_read++;
        } else {
            m->seen_inline_read++;
            rb_write(resp, m->mem_store + off, (size_t)sz);
        }
        return VK_SUCCESS;
    }
    case OP_FLUSH_MAPPED_MEMORY_RANGES:
        m->seen_flush_ranges++;
        return VK_SUCCESS;
    case OP_INVALIDATE_MAPPED_MEMORY_RANGES:
        m->seen_invalidate_ranges++;
        return VK_SUCCESS;

    case OP_CREATE_BUFFER:
    case OP_CREATE_IMAGE:
    case OP_CREATE_COMMAND_POOL:
    case OP_CREATE_FENCE:
    case OP_CREATE_SEMAPHORE:
        rb_u64(resp, m->next_handle++);
        return VK_SUCCESS;

    case OP_GET_BUFFER_MEM_REQ:
    case OP_GET_IMAGE_MEM_REQ: {
        VkMemoryRequirements mr = { .size = 4096u, .alignment = 256u, .memoryTypeBits = 0x3u };
        rb_write(resp, &mr, sizeof(mr));
        return VK_SUCCESS;
    }
    case OP_GET_BUFFER_MEMORY_REQUIREMENTS2:
    case OP_GET_IMAGE_MEMORY_REQUIREMENTS2:
    case OP_GET_DEVICE_BUFFER_MEMORY_REQUIREMENTS:
    case OP_GET_DEVICE_IMAGE_MEMORY_REQUIREMENTS: {
        if (opcode == OP_GET_BUFFER_MEMORY_REQUIREMENTS2) m->seen_get_buf_mem_req2++;
        if (opcode == OP_GET_IMAGE_MEMORY_REQUIREMENTS2) m->seen_get_img_mem_req2++;
        if (opcode == OP_GET_DEVICE_BUFFER_MEMORY_REQUIREMENTS) m->seen_get_dev_buf_mem_req++;
        if (opcode == OP_GET_DEVICE_IMAGE_MEMORY_REQUIREMENTS) m->seen_get_dev_img_mem_req++;
        VkMemoryRequirements mr = { .size = 8192u, .alignment = 512u, .memoryTypeBits = 0x3u };
        rb_write(resp, &mr, sizeof(mr));
        rb_u32(resp, VK_TRUE);
        rb_u32(resp, VK_FALSE);
        return VK_SUCCESS;
    }
    case OP_BIND_BUFFER_MEM:
    case OP_BIND_IMAGE_MEM:
        return VK_SUCCESS;
    case OP_BIND_BUFFER_MEMORY2:
        m->seen_bind_buf_mem2++;
        return VK_SUCCESS;
    case OP_BIND_IMAGE_MEMORY2:
        m->seen_bind_img_mem2++;
        return VK_SUCCESS;

    case OP_CREATE_DESC_UPDATE_TEMPLATE:
        m->seen_create_tpl++;
        rb_u64(resp, m->next_handle++);
        return VK_SUCCESS;
    case OP_UPDATE_DESC_SET_WITH_TEMPLATE:
        m->seen_update_tpl++;
        return VK_SUCCESS;
    case OP_DESTROY_DESC_UPDATE_TEMPLATE:
        m->seen_destroy_tpl++;
        return VK_SUCCESS;

    case OP_CREATE_GRAPHICS_PIPELINES: {
        (void)rr_u64(&r);
        (void)rr_u64(&r);
        assert(rr_u32(&r) == 1u);
        assert(req_flags & VKREM_FLAG_PIPELINE_RENDERING);
        assert(rr_u32(&r) == 1u);
        assert(rr_u32(&r) == 3u); /* view mask */
        assert(rr_u32(&r) == 2u);
        assert(rr_u32(&r) == VK_FORMAT_R8G8B8A8_UNORM);
        assert(rr_u32(&r) == VK_FORMAT_UNDEFINED);
        assert(rr_u32(&r) == VK_FORMAT_D24_UNORM_S8_UINT);
        assert(rr_u32(&r) == VK_FORMAT_D24_UNORM_S8_UINT);
        assert(!r.err);
        rb_u64(resp, m->next_handle++);
        return VK_SUCCESS;
    }
    case OP_ALLOC_COMMAND_BUFFERS: {
        (void)rr_u64(&r); (void)rr_u64(&r); (void)rr_u32(&r);
        uint32_t cnt = rr_u32(&r);
        for (uint32_t i = 0; i < cnt; ++i) rb_u64(resp, m->next_handle++);
        return VK_SUCCESS;
    }
    case OP_SUBMIT_COMMAND_STREAM: {
        (void)rr_u64(&r); (void)rr_u64(&r); (void)rr_u32(&r);
        uint32_t has_inh = rr_u32(&r);
        if (has_inh) {
            (void)rr_u64(&r); (void)rr_u32(&r); (void)rr_u64(&r);
            (void)rr_u32(&r); (void)rr_u32(&r); (void)rr_u32(&r);
        }
        uint32_t slen = rr_u32(&r);
        const uint8_t *sdata = rr_view(&r, slen);
        if (sdata && slen > 0u) mock_parse_cmd_stream(m, sdata, slen);
        return VK_SUCCESS;
    }
    case OP_QUEUE_SUBMIT: {
        m->seen_queue_submit++;
        (void)rr_u64(&r); (void)rr_u64(&r);
        uint32_t scnt = rr_u32(&r);
        uint64_t fence_id = rr_u64(&r);
        if (scnt == 1u) {
            uint32_t wc = rr_u32(&r), cc = rr_u32(&r), sc = rr_u32(&r);
            if (wc == 0u && cc == 0u && (sc > 0u || fence_id != 0u)) {
                m->seen_empty_signal_submit++;
            }
        } else if (scnt == 0u && fence_id != 0u) {
            m->seen_empty_signal_submit++;
        }
        if (m->kill_on_next_submit) {
            (void)cfd;
            *drop_conn = true;
            return VK_ERROR_DEVICE_LOST;
        }
        return VK_SUCCESS;
    }
    default:
        return VK_SUCCESS;
    }
}

static void *mock_host_thread(void *arg) {
    MockHostState *m = (MockHostState *)arg;
    while (!atomic_load(&m->stop)) {
        int cfd = accept(m->listen_fd, NULL, NULL);
        if (cfd < 0) break;

        VkRemAuthReq areq;
        if (!sock_recv_all(cfd, &areq, sizeof(areq))) {
            close(cfd);
            continue;
        }
        m->last_auth_version = areq.version;
        VkRemAuthResp aresp = {
            .magic = VKREM_MAGIC,
            .status = VKREM_AUTH_FAILED,
            .flags = (m->enable_hostfs ? VKREM_FLAG_HOSTFS : 0u) | VKREM_FLAG_PIPELINE_RENDERING,
            .reserved = VKREM_PROTO_VERSION,
        };
        if (areq.magic == VKREM_MAGIC &&
            areq.version == VKREM_PROTO_VERSION &&
            ct_eq(areq.token, m->expected_token, VKREM_TOKEN_HEX_LEN)) {
            aresp.status = VKREM_AUTH_OK;
            m->auth_accepts++;
        } else {
            m->auth_rejects++;
            (void)sock_send_all(cfd, &aresp, sizeof(aresp));
            close(cfd);
            continue;
        }
        if (!sock_send_all(cfd, &aresp, sizeof(aresp))) {
            close(cfd);
            continue;
        }

        RemBuf resp;
        rb_init(&resp, 4096u);
        uint8_t *req_buf = NULL;
        size_t req_cap = 0u;

        while (!atomic_load(&m->stop)) {
            VkRemReqHdr hdr;
            if (!sock_recv_all(cfd, &hdr, sizeof(hdr))) break;
            if (hdr.payload_len > req_cap) {
                uint8_t *nb = (uint8_t *)realloc(req_buf, hdr.payload_len ? hdr.payload_len : 1u);
                assert(nb != NULL);
                req_buf = nb;
                req_cap = hdr.payload_len;
            }
            if (hdr.payload_len > 0u && !sock_recv_all(cfd, req_buf, hdr.payload_len)) break;
            rb_reset(&resp);
            uint32_t rflags = 0u;
            bool drop_conn = false;
            VkResult vr = mock_handle_rpc(m, cfd, hdr.opcode, hdr.flags, req_buf, hdr.payload_len,
                                          &resp, &rflags, &drop_conn);
            if (drop_conn) {
                close(cfd);
                cfd = -1;
                break;
            }
            VkRemRespHdr rhdr = {
                .vk_result = (int32_t)vr,
                .flags = rflags,
                .payload_len = (uint32_t)resp.len,
                .reserved = 0u,
            };
            if (!sock_send_all(cfd, &rhdr, sizeof(rhdr))) break;
            if (resp.len > 0u && !sock_send_all(cfd, resp.data, resp.len)) break;
        }
        free(req_buf);
        rb_free(&resp);
        if (cfd >= 0) close(cfd);
    }
    return NULL;
}

static void mock_host_start(MockHostState *m, bool enable_hostfs, const char *hostfs_dir) {
    memset(m, 0, sizeof(*m));
    m->next_handle = 100u;
    m->enable_hostfs = enable_hostfs;
    snprintf(m->expected_token, sizeof(m->expected_token), "%s", TEST_TOKEN);
    if (hostfs_dir) snprintf(m->hostfs_dir, sizeof(m->hostfs_dir), "%s", hostfs_dir);

    int lfd = socket(AF_INET, SOCK_STREAM, 0);
    assert(lfd >= 0);
    int one = 1;
    setsockopt(lfd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = 0;
    assert(bind(lfd, (struct sockaddr *)&addr, sizeof(addr)) == 0);
    assert(listen(lfd, 8) == 0);
    socklen_t alen = sizeof(addr);
    assert(getsockname(lfd, (struct sockaddr *)&addr, &alen) == 0);
    m->listen_fd = lfd;
    m->port = ntohs(addr.sin_port);
    atomic_store(&m->stop, false);
    assert(pthread_create(&m->tid, NULL, mock_host_thread, m) == 0);
}

static void mock_host_stop(MockHostState *m) {
    atomic_store(&m->stop, true);
    shutdown(m->listen_fd, SHUT_RDWR);
    close(m->listen_fd);
    pthread_join(m->tid, NULL);
    free(m->mem_store);
    m->mem_store = NULL;
}

/* -------------------------------------------------------------------------
 * Tests
 * ------------------------------------------------------------------------- */
static void test_config_auto_discovery(void) {
    char tmpdir[] = "/tmp/uml-vk-cfg-test.XXXXXX";
    assert(mkdtemp(tmpdir) != NULL);

    const char *tok64_env = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";
    char port_path[512], token_path[512], alt_tok_path[512], hostfs_path[512];
    snprintf(port_path, sizeof(port_path), "%s/gpu.port", tmpdir);
    snprintf(token_path, sizeof(token_path), "%s/gpu.token", tmpdir);
    snprintf(alt_tok_path, sizeof(alt_tok_path), "%s/alt.token", tmpdir);
    snprintf(hostfs_path, sizeof(hostfs_path), "%s/gpu-hostfs", tmpdir);

    clear_vk_env();
    UmlVkGuestConfig cfg;
    assert(!uml_vk_resolve_config_with_defaults(tmpdir, &cfg));
    assert(strcmp(cfg.host, "10.0.2.2") == 0);
    assert(cfg.port == (int)GUEST_GPU_RELAY_PORT);
    assert(!cfg.has_token);
    assert(cfg.hostfs_dir[0] == '\0');

    write_text_file(port_path, "41234\n");
    write_text_file(token_path, TEST_TOKEN);
    write_text_file(alt_tok_path, tok64_env);
    assert(mkdir(hostfs_path, 0700) == 0);

    clear_vk_env();
    assert(uml_vk_resolve_config_with_defaults(tmpdir, &cfg));
    assert(cfg.port == 41234);
    assert(strcmp(cfg.token, TEST_TOKEN) == 0);
    assert(strcmp(cfg.hostfs_dir, hostfs_path) == 0);

    /* ORCHESTELLA_VK_TOKEN_FILE overrides gpu.token */
    setenv("ORCHESTELLA_VK_TOKEN_FILE", alt_tok_path, 1);
    assert(uml_vk_resolve_config_with_defaults(tmpdir, &cfg));
    assert(strcmp(cfg.token, tok64_env) == 0);

    /* Env vars take highest precedence */
    setenv("ORCHESTELLA_VK_HOST", "127.0.0.1", 1);
    setenv("ORCHESTELLA_VK_PORT", "55555", 1);
    setenv("ORCHESTELLA_VK_TOKEN", TEST_TOKEN, 1);
    setenv("ORCHESTELLA_VK_HOSTFS_DIR", "/tmp", 1);
    assert(uml_vk_resolve_config_with_defaults(tmpdir, &cfg));
    assert(strcmp(cfg.host, "127.0.0.1") == 0);
    assert(cfg.port == 55555);
    assert(strcmp(cfg.token, TEST_TOKEN) == 0);
    assert(strcmp(cfg.hostfs_dir, "/tmp") == 0);

    /* Hostfs atomic write/read/unlink + traversal rejection */
    uint8_t src[256], dst[256];
    for (size_t i = 0; i < sizeof(src); ++i) src[i] = (uint8_t)(i ^ 0x5Au);
    assert(uml_vk_hostfs_write_atomic(hostfs_path, "xfer_w_42.bin", src, sizeof(src)));
    memset(dst, 0, sizeof(dst));
    assert(uml_vk_hostfs_read_strict(hostfs_path, "xfer_w_42.bin", dst, sizeof(dst)));
    assert(memcmp(src, dst, sizeof(src)) == 0);
    assert(!uml_vk_hostfs_read_strict(hostfs_path, "xfer_w_42.bin", dst, sizeof(dst)));
    assert(!uml_vk_hostfs_write_atomic(hostfs_path, "../escape.bin", src, sizeof(src)));

    unlink(port_path);
    unlink(token_path);
    unlink(alt_tok_path);
    rmdir(hostfs_path);
    rmdir(tmpdir);
    clear_vk_env();
    printf("PASS test_config_auto_discovery\n");
}

static void test_icd_loader_negotiation_and_extensions(void) {
    uint32_t ver = 7u;
    assert(vk_icdNegotiateLoaderICDInterfaceVersion(&ver) == VK_SUCCESS);
    assert(ver == 5u);
    ver = 3u;
    assert(vk_icdNegotiateLoaderICDInterfaceVersion(&ver) == VK_SUCCESS);
    assert(ver == 3u);

    PFN_vkEnumerateInstanceExtensionProperties fn_enum_ext =
        (PFN_vkEnumerateInstanceExtensionProperties)vk_icdGetInstanceProcAddr(
            VK_NULL_HANDLE, "vkEnumerateInstanceExtensionProperties");
    assert(fn_enum_ext != NULL);

    uint32_t cnt = 0u;
    assert(fn_enum_ext(NULL, &cnt, NULL) == VK_SUCCESS);
    assert(cnt >= 4u);
    VkExtensionProperties exts[32];
    assert(cnt <= 32u);
    assert(fn_enum_ext(NULL, &cnt, exts) == VK_SUCCESS);

    bool has_surface = false, has_wayland = false, has_caps2 = false, has_props2 = false;
    for (uint32_t i = 0; i < cnt; ++i) {
        if (strcmp(exts[i].extensionName, VK_KHR_SURFACE_EXTENSION_NAME) == 0) has_surface = true;
        if (strcmp(exts[i].extensionName, VK_KHR_WAYLAND_SURFACE_EXTENSION_NAME) == 0) has_wayland = true;
        if (strcmp(exts[i].extensionName, VK_KHR_GET_SURFACE_CAPABILITIES_2_EXTENSION_NAME) == 0) has_caps2 = true;
        if (strcmp(exts[i].extensionName, VK_KHR_GET_PHYSICAL_DEVICE_PROPERTIES_2_EXTENSION_NAME) == 0) has_props2 = true;
    }
    assert(has_surface && has_wayland && has_caps2 && has_props2);
    printf("PASS test_icd_loader_negotiation_and_extensions\n");
}

static void test_protocol_v2_opcodes_and_wsi_filtering(void) {
    MockHostState mock;
    mock_host_start(&mock, false, NULL);

    char port_s[16];
    snprintf(port_s, sizeof(port_s), "%d", mock.port);
    clear_vk_env();
    setenv("ORCHESTELLA_VK_HOST", "127.0.0.1", 1);
    setenv("ORCHESTELLA_VK_PORT", port_s, 1);

    PFN_vkCreateInstance fn_create_inst =
        (PFN_vkCreateInstance)vk_icdGetInstanceProcAddr(VK_NULL_HANDLE, "vkCreateInstance");
    assert(fn_create_inst != NULL);

    /* 1. Auth rejection check */
    setenv("ORCHESTELLA_VK_TOKEN", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", 1);
    VkInstance bad_inst = VK_NULL_HANDLE;
    VkInstanceCreateInfo ici_bad = { .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO };
    assert(fn_create_inst(&ici_bad, NULL, &bad_inst) == VK_ERROR_INITIALIZATION_FAILED);
    assert(mock.auth_rejects == 1u);

    /* 2. Valid v2 handshake + WSI instance extension filtering */
    setenv("ORCHESTELLA_VK_TOKEN", TEST_TOKEN, 1);
    const char *inst_exts[] = {
        VK_KHR_SURFACE_EXTENSION_NAME,
        VK_KHR_WAYLAND_SURFACE_EXTENSION_NAME,
        VK_KHR_GET_SURFACE_CAPABILITIES_2_EXTENSION_NAME,
        VK_KHR_GET_PHYSICAL_DEVICE_PROPERTIES_2_EXTENSION_NAME,
    };
    VkApplicationInfo app = { .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO, .apiVersion = VK_API_VERSION_1_3 };
    VkInstanceCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
        .pApplicationInfo = &app,
        .enabledExtensionCount = 4u,
        .ppEnabledExtensionNames = inst_exts,
    };
    VkInstance inst = VK_NULL_HANDLE;
    assert(fn_create_inst(&ici, NULL, &inst) == VK_SUCCESS);
    assert(inst != VK_NULL_HANDLE);
    assert(valid_loader_magic_value(inst));
    assert(mock.last_auth_version == VKREM_PROTO_VERSION);
    assert(!mock.saw_wsi_inst_ext);
    assert(mock.saw_allowed_inst_ext);

    /* Enumerate physical devices & check loader magic */
    PFN_vkEnumeratePhysicalDevices fn_enum_pd =
        (PFN_vkEnumeratePhysicalDevices)vk_icdGetInstanceProcAddr(inst, "vkEnumeratePhysicalDevices");
    uint32_t pd_cnt = 1u;
    VkPhysicalDevice pd = VK_NULL_HANDLE;
    assert(fn_enum_pd(inst, &pd_cnt, &pd) == VK_SUCCESS);
    assert(pd_cnt == 1u && pd != VK_NULL_HANDLE);
    assert(valid_loader_magic_value(pd));

    /* v2 physical device queries */
    PFN_vkGetPhysicalDeviceProperties2 fn_p2 =
        (PFN_vkGetPhysicalDeviceProperties2)vk_icdGetInstanceProcAddr(inst, "vkGetPhysicalDeviceProperties2");
    VkPhysicalDeviceDriverProperties dp = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES };
    VkPhysicalDeviceProperties2 p2 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, .pNext = &dp };
    fn_p2(pd, &p2);
    assert(mock.seen_get_phys_props2 == 1u);
    assert(strcmp(dp.driverName, "OrchestellaMock") == 0);

    PFN_vkGetPhysicalDeviceFeatures2 fn_f2 =
        (PFN_vkGetPhysicalDeviceFeatures2)vk_icdGetInstanceProcAddr(inst, "vkGetPhysicalDeviceFeatures2");
    VkPhysicalDeviceDynamicRenderingFeatures dr = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DYNAMIC_RENDERING_FEATURES };
    VkPhysicalDeviceFeatures2 f2 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = &dr };
    fn_f2(pd, &f2);
    assert(mock.seen_get_phys_feat2 == 1u);
    assert(dr.dynamicRendering == VK_TRUE);

    PFN_vkGetPhysicalDeviceMemoryProperties2 fn_mp2 =
        (PFN_vkGetPhysicalDeviceMemoryProperties2)vk_icdGetInstanceProcAddr(inst, "vkGetPhysicalDeviceMemoryProperties2");
    VkPhysicalDeviceMemoryBudgetPropertiesEXT mb = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_BUDGET_PROPERTIES_EXT };
    VkPhysicalDeviceMemoryProperties2 mp2 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_PROPERTIES_2, .pNext = &mb };
    fn_mp2(pd, &mp2);
    assert(mock.seen_get_phys_mem_props2 == 1u);
    assert(mb.heapBudget[0] == 128ULL * 1024ULL * 1024ULL);

    PFN_vkGetPhysicalDeviceQueueFamilyProperties2 fn_qf2 =
        (PFN_vkGetPhysicalDeviceQueueFamilyProperties2)vk_icdGetInstanceProcAddr(inst, "vkGetPhysicalDeviceQueueFamilyProperties2");
    uint32_t qfc = 1u;
    VkQueueFamilyProperties2 qfp2 = { .sType = VK_STRUCTURE_TYPE_QUEUE_FAMILY_PROPERTIES_2 };
    fn_qf2(pd, &qfc, &qfp2);
    assert(mock.seen_get_phys_qf_props2 == 1u && qfc == 1u);

    PFN_vkGetPhysicalDeviceFormatProperties2 fn_fmt2 =
        (PFN_vkGetPhysicalDeviceFormatProperties2)vk_icdGetInstanceProcAddr(inst, "vkGetPhysicalDeviceFormatProperties2");
    VkFormatProperties3 fp3 = { .sType = VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_3 };
    VkFormatProperties2 fp2 = { .sType = VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_2, .pNext = &fp3 };
    fn_fmt2(pd, VK_FORMAT_B8G8R8A8_UNORM, &fp2);
    assert(mock.seen_get_phys_fmt_props2 == 1u);
    assert((fp3.linearTilingFeatures & VK_FORMAT_FEATURE_2_STORAGE_READ_WITHOUT_FORMAT_BIT) != 0u);

    PFN_vkGetPhysicalDeviceImageFormatProperties2 fn_ifp2 =
        (PFN_vkGetPhysicalDeviceImageFormatProperties2)vk_icdGetInstanceProcAddr(inst, "vkGetPhysicalDeviceImageFormatProperties2");
    VkPhysicalDeviceImageFormatInfo2 ifi2 = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2,
        .format = VK_FORMAT_B8G8R8A8_UNORM, .type = VK_IMAGE_TYPE_2D,
        .tiling = VK_IMAGE_TILING_OPTIMAL, .usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
    };
    VkImageFormatProperties2 ifp2 = { .sType = VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2 };
    assert(fn_ifp2(pd, &ifi2, &ifp2) == VK_SUCCESS);
    assert(mock.seen_get_phys_img_fmt_props2 == 1u && ifp2.imageFormatProperties.maxExtent.width == 4096u);

    /* Device extension enumeration MUST advertise VK_KHR_swapchain */
    PFN_vkEnumerateDeviceExtensionProperties fn_dev_exts =
        (PFN_vkEnumerateDeviceExtensionProperties)vk_icdGetInstanceProcAddr(inst, "vkEnumerateDeviceExtensionProperties");
    uint32_t dec = 0u;
    assert(fn_dev_exts(pd, NULL, &dec, NULL) == VK_SUCCESS);
    assert(dec == 2u);
    VkExtensionProperties dexts[4];
    uint32_t one = 1u;
    assert(fn_dev_exts(pd, NULL, &one, dexts) == VK_INCOMPLETE);
    assert(one == 1u && strcmp(dexts[0].extensionName, VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME) == 0);
    assert(fn_dev_exts(pd, NULL, &dec, dexts) == VK_SUCCESS);
    bool has_swapchain = false, has_dyn_rend = false;
    for (uint32_t i = 0; i < dec; ++i) {
        if (strcmp(dexts[i].extensionName, VK_KHR_SWAPCHAIN_EXTENSION_NAME) == 0) has_swapchain = true;
        if (strcmp(dexts[i].extensionName, VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME) == 0) has_dyn_rend = true;
    }
    assert(has_swapchain && has_dyn_rend);

    /* CreateDevice MUST strip VK_KHR_swapchain before sending to host */
    PFN_vkCreateDevice fn_create_dev =
        (PFN_vkCreateDevice)vk_icdGetInstanceProcAddr(inst, "vkCreateDevice");
    float prio = 1.0f;
    VkDeviceQueueCreateInfo dqci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = 0u, .queueCount = 1u, .pQueuePriorities = &prio,
    };
    const char *dev_exts[] = { VK_KHR_SWAPCHAIN_EXTENSION_NAME, VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME };
    VkDeviceCreateInfo dci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1u, .pQueueCreateInfos = &dqci,
        .enabledExtensionCount = 2u, .ppEnabledExtensionNames = dev_exts,
    };
    VkDevice dev = VK_NULL_HANDLE;
    const char *unsupported = VK_EXT_COLOR_WRITE_ENABLE_EXTENSION_NAME;
    VkDeviceCreateInfo bad_dci = dci;
    bad_dci.enabledExtensionCount = 1u;
    bad_dci.ppEnabledExtensionNames = &unsupported;
    assert(fn_create_dev(pd, &bad_dci, NULL, &dev) == VK_ERROR_EXTENSION_NOT_PRESENT);
    assert(dev == VK_NULL_HANDLE);
    assert(fn_create_dev(pd, &dci, NULL, &dev) == VK_SUCCESS);
    assert(valid_loader_magic_value(dev));
    assert(!mock.saw_wsi_dev_ext);
    assert(mock.saw_allowed_dev_ext);

    PFN_vkGetDeviceProcAddr fn_gdpa =
        (PFN_vkGetDeviceProcAddr)vk_icdGetInstanceProcAddr(inst, "vkGetDeviceProcAddr");
    assert(fn_gdpa != NULL);

    /* Zink dynamic rendering with a gap in the color attachment array. */
    PFN_vkCreateGraphicsPipelines fn_gp = (PFN_vkCreateGraphicsPipelines)fn_gdpa(dev, "vkCreateGraphicsPipelines");
    VkFormat colors[] = { VK_FORMAT_R8G8B8A8_UNORM, VK_FORMAT_UNDEFINED };
    VkPipelineRenderingCreateInfo rendering = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO,
        .viewMask = 3u, .colorAttachmentCount = 2u, .pColorAttachmentFormats = colors,
        .depthAttachmentFormat = VK_FORMAT_D24_UNORM_S8_UINT,
        .stencilAttachmentFormat = VK_FORMAT_D24_UNORM_S8_UINT,
    };
    VkGraphicsPipelineCreateInfo gp = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO, .pNext = &rendering,
    };
    VkPipeline pipe = VK_NULL_HANDLE;
    assert(fn_gp(dev, VK_NULL_HANDLE, 1u, &gp, NULL, &pipe) == VK_SUCCESS);
    assert(pipe != VK_NULL_HANDLE);
    rendering.colorAttachmentCount = VKREM_MAX_ATTACHMENTS + 1u;
    assert(fn_gp(dev, VK_NULL_HANDLE, 1u, &gp, NULL, &pipe) == VK_ERROR_INITIALIZATION_FAILED);

    /* OP_GET_DEVICE_QUEUE2 + loader magic */
    PFN_vkGetDeviceQueue2 fn_gdq2 = (PFN_vkGetDeviceQueue2)fn_gdpa(dev, "vkGetDeviceQueue2");
    VkDeviceQueueInfo2 dqi2 = { .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_INFO_2, .queueFamilyIndex = 0u, .queueIndex = 0u };
    VkQueue q = VK_NULL_HANDLE;
    fn_gdq2(dev, &dqi2, &q);
    assert(q != VK_NULL_HANDLE && valid_loader_magic_value(q));
    assert(mock.seen_get_dev_queue2 == 1u);

    /* v2 buffer/image mem req2, device mem req, bind2, flush/invalidate */
    PFN_vkCreateBuffer fn_cb = (PFN_vkCreateBuffer)fn_gdpa(dev, "vkCreateBuffer");
    PFN_vkCreateImage fn_ci = (PFN_vkCreateImage)fn_gdpa(dev, "vkCreateImage");
    PFN_vkAllocateMemory fn_am = (PFN_vkAllocateMemory)fn_gdpa(dev, "vkAllocateMemory");
    PFN_vkMapMemory fn_mm = (PFN_vkMapMemory)fn_gdpa(dev, "vkMapMemory");
    PFN_vkUnmapMemory fn_um = (PFN_vkUnmapMemory)fn_gdpa(dev, "vkUnmapMemory");
    PFN_vkFlushMappedMemoryRanges fn_fl = (PFN_vkFlushMappedMemoryRanges)fn_gdpa(dev, "vkFlushMappedMemoryRanges");
    PFN_vkInvalidateMappedMemoryRanges fn_inv = (PFN_vkInvalidateMappedMemoryRanges)fn_gdpa(dev, "vkInvalidateMappedMemoryRanges");
    PFN_vkGetBufferMemoryRequirements2 fn_bmr2 = (PFN_vkGetBufferMemoryRequirements2)fn_gdpa(dev, "vkGetBufferMemoryRequirements2");
    PFN_vkGetImageMemoryRequirements2 fn_imr2 = (PFN_vkGetImageMemoryRequirements2)fn_gdpa(dev, "vkGetImageMemoryRequirements2");
    PFN_vkGetDeviceBufferMemoryRequirements fn_dbmr = (PFN_vkGetDeviceBufferMemoryRequirements)fn_gdpa(dev, "vkGetDeviceBufferMemoryRequirements");
    PFN_vkGetDeviceImageMemoryRequirements fn_dimr = (PFN_vkGetDeviceImageMemoryRequirements)fn_gdpa(dev, "vkGetDeviceImageMemoryRequirements");
    PFN_vkBindBufferMemory2 fn_bbm2 = (PFN_vkBindBufferMemory2)fn_gdpa(dev, "vkBindBufferMemory2");
    PFN_vkBindImageMemory2 fn_bim2 = (PFN_vkBindImageMemory2)fn_gdpa(dev, "vkBindImageMemory2");

    VkBufferCreateInfo bci = { .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO, .size = 4096u, .usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT };
    VkBuffer buf = VK_NULL_HANDLE;
    assert(fn_cb(dev, &bci, NULL, &buf) == VK_SUCCESS);

    VkImageCreateInfo ici_img = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType = VK_IMAGE_TYPE_2D,
        .format = VK_FORMAT_B8G8R8A8_UNORM, .extent = { 64u, 64u, 1u },
        .mipLevels = 1u, .arrayLayers = 1u, .samples = VK_SAMPLE_COUNT_1_BIT,
        .tiling = VK_IMAGE_TILING_OPTIMAL, .usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
    };
    VkImage img = VK_NULL_HANDLE;
    assert(fn_ci(dev, &ici_img, NULL, &img) == VK_SUCCESS);

    VkMemoryDedicatedRequirements ded = { .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_REQUIREMENTS };
    VkMemoryRequirements2 mr2 = { .sType = VK_STRUCTURE_TYPE_MEMORY_REQUIREMENTS_2, .pNext = &ded };
    VkBufferMemoryRequirementsInfo2 bmri2 = { .sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_REQUIREMENTS_INFO_2, .buffer = buf };
    fn_bmr2(dev, &bmri2, &mr2);
    assert(mock.seen_get_buf_mem_req2 == 1u && ded.prefersDedicatedAllocation == VK_TRUE);

    VkImageMemoryRequirementsInfo2 imri2 = { .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_REQUIREMENTS_INFO_2, .image = img };
    fn_imr2(dev, &imri2, &mr2);
    assert(mock.seen_get_img_mem_req2 == 1u);

    VkDeviceBufferMemoryRequirements dbmr_in = { .sType = VK_STRUCTURE_TYPE_DEVICE_BUFFER_MEMORY_REQUIREMENTS, .pCreateInfo = &bci };
    fn_dbmr(dev, &dbmr_in, &mr2);
    assert(mock.seen_get_dev_buf_mem_req == 1u && mr2.memoryRequirements.size == 8192u);

    VkDeviceImageMemoryRequirements dimr_in = { .sType = VK_STRUCTURE_TYPE_DEVICE_IMAGE_MEMORY_REQUIREMENTS, .pCreateInfo = &ici_img };
    fn_dimr(dev, &dimr_in, &mr2);
    assert(mock.seen_get_dev_img_mem_req == 1u);

    VkMemoryAllocateInfo mai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = 4096u, .memoryTypeIndex = 1u };
    VkDeviceMemory mem = VK_NULL_HANDLE;
    assert(fn_am(dev, &mai, NULL, &mem) == VK_SUCCESS);

    VkBindBufferMemoryInfo bbmi = { .sType = VK_STRUCTURE_TYPE_BIND_BUFFER_MEMORY_INFO, .buffer = buf, .memory = mem, .memoryOffset = 0u };
    assert(fn_bbm2(dev, 1u, &bbmi) == VK_SUCCESS && mock.seen_bind_buf_mem2 == 1u);
    VkBindImageMemoryInfo bimi = { .sType = VK_STRUCTURE_TYPE_BIND_IMAGE_MEMORY_INFO, .image = img, .memory = mem, .memoryOffset = 0u };
    assert(fn_bim2(dev, 1u, &bimi) == VK_SUCCESS && mock.seen_bind_img_mem2 == 1u);

    void *mapped = NULL;
    assert(fn_mm(dev, mem, 0u, 4096u, 0u, &mapped) == VK_SUCCESS);
    memset(mapped, 0xAB, 4096u);
    VkMappedMemoryRange mmr = { .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, .memory = mem, .offset = 0u, .size = 4096u };
    assert(fn_fl(dev, 1u, &mmr) == VK_SUCCESS && mock.seen_flush_ranges == 1u);
    assert(fn_inv(dev, 1u, &mmr) == VK_SUCCESS && mock.seen_invalidate_ranges == 1u);
    fn_um(dev, mem);

    /* Descriptor update template v2 */
    PFN_vkCreateDescriptorUpdateTemplate fn_ctpl = (PFN_vkCreateDescriptorUpdateTemplate)fn_gdpa(dev, "vkCreateDescriptorUpdateTemplate");
    PFN_vkUpdateDescriptorSetWithTemplate fn_utpl = (PFN_vkUpdateDescriptorSetWithTemplate)fn_gdpa(dev, "vkUpdateDescriptorSetWithTemplate");
    PFN_vkDestroyDescriptorUpdateTemplate fn_dtpl = (PFN_vkDestroyDescriptorUpdateTemplate)fn_gdpa(dev, "vkDestroyDescriptorUpdateTemplate");
    VkDescriptorUpdateTemplateEntry te = {
        .dstBinding = 0u, .dstArrayElement = 0u, .descriptorCount = 1u,
        .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, .offset = 0u, .stride = sizeof(VkDescriptorBufferInfo),
    };
    VkDescriptorUpdateTemplateCreateInfo tci = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_UPDATE_TEMPLATE_CREATE_INFO,
        .descriptorUpdateEntryCount = 1u, .pDescriptorUpdateEntries = &te,
        .templateType = VK_DESCRIPTOR_UPDATE_TEMPLATE_TYPE_DESCRIPTOR_SET,
    };
    VkDescriptorUpdateTemplate tpl = VK_NULL_HANDLE;
    assert(fn_ctpl(dev, &tci, NULL, &tpl) == VK_SUCCESS && mock.seen_create_tpl == 1u);
    VkDescriptorBufferInfo dbi = { .buffer = buf, .offset = 0u, .range = 4096u };
    fn_utpl(dev, (VkDescriptorSet)123u, tpl, &dbi);
    assert(mock.seen_update_tpl == 1u);
    fn_dtpl(dev, tpl, NULL);
    assert(mock.seen_destroy_tpl == 1u);

    /* v2 command stream opcodes + PRESENT_SRC_KHR sanitization */
    PFN_vkCreateCommandPool fn_ccp = (PFN_vkCreateCommandPool)fn_gdpa(dev, "vkCreateCommandPool");
    PFN_vkAllocateCommandBuffers fn_acb = (PFN_vkAllocateCommandBuffers)fn_gdpa(dev, "vkAllocateCommandBuffers");
    PFN_vkBeginCommandBuffer fn_bcb = (PFN_vkBeginCommandBuffer)fn_gdpa(dev, "vkBeginCommandBuffer");
    PFN_vkEndCommandBuffer fn_ecb = (PFN_vkEndCommandBuffer)fn_gdpa(dev, "vkEndCommandBuffer");
    PFN_vkCmdBeginRendering fn_br = (PFN_vkCmdBeginRendering)fn_gdpa(dev, "vkCmdBeginRendering");
    PFN_vkCmdEndRendering fn_er = (PFN_vkCmdEndRendering)fn_gdpa(dev, "vkCmdEndRendering");
    PFN_vkCmdBeginRenderPass2 fn_brp2 = (PFN_vkCmdBeginRenderPass2)fn_gdpa(dev, "vkCmdBeginRenderPass2");
    PFN_vkCmdNextSubpass2 fn_nsp2 = (PFN_vkCmdNextSubpass2)fn_gdpa(dev, "vkCmdNextSubpass2");
    PFN_vkCmdEndRenderPass2 fn_erp2 = (PFN_vkCmdEndRenderPass2)fn_gdpa(dev, "vkCmdEndRenderPass2");
    PFN_vkCmdCopyBuffer2 fn_cb2 = (PFN_vkCmdCopyBuffer2)fn_gdpa(dev, "vkCmdCopyBuffer2");
    PFN_vkCmdCopyImage2 fn_ci2 = (PFN_vkCmdCopyImage2)fn_gdpa(dev, "vkCmdCopyImage2");
    PFN_vkCmdBlitImage2 fn_bi2 = (PFN_vkCmdBlitImage2)fn_gdpa(dev, "vkCmdBlitImage2");
    PFN_vkCmdCopyBufferToImage2 fn_b2i2 = (PFN_vkCmdCopyBufferToImage2)fn_gdpa(dev, "vkCmdCopyBufferToImage2");
    PFN_vkCmdCopyImageToBuffer2 fn_i2b2 = (PFN_vkCmdCopyImageToBuffer2)fn_gdpa(dev, "vkCmdCopyImageToBuffer2");
    PFN_vkCmdResolveImage2 fn_ri2 = (PFN_vkCmdResolveImage2)fn_gdpa(dev, "vkCmdResolveImage2");
    PFN_vkCmdPipelineBarrier2 fn_pb2 = (PFN_vkCmdPipelineBarrier2)fn_gdpa(dev, "vkCmdPipelineBarrier2");
    PFN_vkCmdSetEvent2 fn_se2 = (PFN_vkCmdSetEvent2)fn_gdpa(dev, "vkCmdSetEvent2");
    PFN_vkCmdResetEvent2 fn_re2 = (PFN_vkCmdResetEvent2)fn_gdpa(dev, "vkCmdResetEvent2");
    PFN_vkCmdWaitEvents fn_we = (PFN_vkCmdWaitEvents)fn_gdpa(dev, "vkCmdWaitEvents");
    PFN_vkCmdWaitEvents2 fn_we2 = (PFN_vkCmdWaitEvents2)fn_gdpa(dev, "vkCmdWaitEvents2");
    PFN_vkCmdWriteTimestamp2 fn_ts2 = (PFN_vkCmdWriteTimestamp2)fn_gdpa(dev, "vkCmdWriteTimestamp2");

    VkCommandPool cp = VK_NULL_HANDLE;
    VkCommandPoolCreateInfo cpci = { .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO };
    assert(fn_ccp(dev, &cpci, NULL, &cp) == VK_SUCCESS);
    VkCommandBuffer cmd = VK_NULL_HANDLE;
    VkCommandBufferAllocateInfo cbai = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = cp, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = 1u,
    };
    assert(fn_acb(dev, &cbai, &cmd) == VK_SUCCESS && valid_loader_magic_value(cmd));

    VkCommandBufferBeginInfo cbbi = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
    assert(fn_bcb(cmd, &cbbi) == VK_SUCCESS);

    VkRenderingAttachmentInfo ratt = {
        .sType = VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO,
        .imageLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
    };
    VkRenderingInfo rinfo = {
        .sType = VK_STRUCTURE_TYPE_RENDERING_INFO,
        .layerCount = 1u, .colorAttachmentCount = 1u, .pColorAttachments = &ratt,
    };
    fn_br(cmd, &rinfo);
    fn_er(cmd);

    VkRenderPassBeginInfo rpbi = { .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO };
    VkSubpassBeginInfo sbi = { .sType = VK_STRUCTURE_TYPE_SUBPASS_BEGIN_INFO };
    VkSubpassEndInfo sei = { .sType = VK_STRUCTURE_TYPE_SUBPASS_END_INFO };
    fn_brp2(cmd, &rpbi, &sbi);
    fn_nsp2(cmd, &sbi, &sei);
    fn_erp2(cmd, &sei);

    VkBufferCopy2 bcr2 = { .sType = VK_STRUCTURE_TYPE_BUFFER_COPY_2, .size = 64u };
    VkCopyBufferInfo2 cbi2 = { .sType = VK_STRUCTURE_TYPE_COPY_BUFFER_INFO_2, .srcBuffer = buf, .dstBuffer = buf, .regionCount = 1u, .pRegions = &bcr2 };
    fn_cb2(cmd, &cbi2);
    VkImageCopy2 icr2 = { .sType = VK_STRUCTURE_TYPE_IMAGE_COPY_2 };
    VkCopyImageInfo2 cii2 = { .sType = VK_STRUCTURE_TYPE_COPY_IMAGE_INFO_2, .srcImage = img, .dstImage = img, .regionCount = 1u, .pRegions = &icr2 };
    fn_ci2(cmd, &cii2);
    VkImageBlit2 ibr2 = { .sType = VK_STRUCTURE_TYPE_IMAGE_BLIT_2 };
    VkBlitImageInfo2 bii2 = { .sType = VK_STRUCTURE_TYPE_BLIT_IMAGE_INFO_2, .srcImage = img, .dstImage = img, .regionCount = 1u, .pRegions = &ibr2 };
    fn_bi2(cmd, &bii2);
    VkBufferImageCopy2 bicr2 = { .sType = VK_STRUCTURE_TYPE_BUFFER_IMAGE_COPY_2 };
    VkCopyBufferToImageInfo2 cb2i2 = { .sType = VK_STRUCTURE_TYPE_COPY_BUFFER_TO_IMAGE_INFO_2, .srcBuffer = buf, .dstImage = img, .regionCount = 1u, .pRegions = &bicr2 };
    fn_b2i2(cmd, &cb2i2);
    VkCopyImageToBufferInfo2 ci2b2 = { .sType = VK_STRUCTURE_TYPE_COPY_IMAGE_TO_BUFFER_INFO_2, .srcImage = img, .dstBuffer = buf, .regionCount = 1u, .pRegions = &bicr2 };
    fn_i2b2(cmd, &ci2b2);
    VkImageResolve2 irr2 = { .sType = VK_STRUCTURE_TYPE_IMAGE_RESOLVE_2 };
    VkResolveImageInfo2 rii2 = { .sType = VK_STRUCTURE_TYPE_RESOLVE_IMAGE_INFO_2, .srcImage = img, .dstImage = img, .regionCount = 1u, .pRegions = &irr2 };
    fn_ri2(cmd, &rii2);

    VkImageMemoryBarrier2 imb2 = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2,
        .oldLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
        .newLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
        .image = img,
    };
    VkDependencyInfo depi = { .sType = VK_STRUCTURE_TYPE_DEPENDENCY_INFO, .imageMemoryBarrierCount = 1u, .pImageMemoryBarriers = &imb2 };
    fn_pb2(cmd, &depi);
    VkEvent ev = (VkEvent)555u;
    fn_se2(cmd, ev, &depi);
    fn_re2(cmd, ev, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT);
    fn_we(cmd, 1u, &ev, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0u, NULL, 0u, NULL, 0u, NULL);
    fn_we2(cmd, 1u, &ev, &depi);
    fn_ts2(cmd, VK_PIPELINE_STAGE_2_BOTTOM_OF_PIPE_BIT, (VkQueryPool)777u, 0u);

    assert(fn_ecb(cmd) == VK_SUCCESS);
    assert(mock.seen_cmd_begin_rendering == 1u && mock.seen_cmd_end_rendering == 1u);
    assert(mock.seen_cmd_begin_rp2 == 1u && mock.seen_cmd_next_sp2 == 1u && mock.seen_cmd_end_rp2 == 1u);
    assert(mock.seen_cmd_copy_buf2 == 1u && mock.seen_cmd_copy_img2 == 1u && mock.seen_cmd_blit_img2 == 1u);
    assert(mock.seen_cmd_copy_b2i2 == 1u && mock.seen_cmd_copy_i2b2 == 1u && mock.seen_cmd_resolve_img2 == 1u);
    assert(mock.seen_cmd_barrier2 == 1u && mock.seen_cmd_set_ev2 == 1u && mock.seen_cmd_reset_ev2 == 1u);
    assert(mock.seen_cmd_wait_ev == 1u && mock.seen_cmd_wait_ev2 == 1u && mock.seen_cmd_ts2 == 1u);
    assert(!mock.saw_raw_present_layout);

    /* Surface & WSI queries (v1 + 2KHR) */
    PFN_vkGetPhysicalDeviceWaylandPresentationSupportKHR fn_wl_sup =
        (PFN_vkGetPhysicalDeviceWaylandPresentationSupportKHR)vk_icdGetInstanceProcAddr(inst, "vkGetPhysicalDeviceWaylandPresentationSupportKHR");
    PFN_vkGetPhysicalDeviceSurfaceSupportKHR fn_surf_sup =
        (PFN_vkGetPhysicalDeviceSurfaceSupportKHR)vk_icdGetInstanceProcAddr(inst, "vkGetPhysicalDeviceSurfaceSupportKHR");
    PFN_vkGetPhysicalDeviceSurfaceCapabilitiesKHR fn_surf_caps =
        (PFN_vkGetPhysicalDeviceSurfaceCapabilitiesKHR)vk_icdGetInstanceProcAddr(inst, "vkGetPhysicalDeviceSurfaceCapabilitiesKHR");
    PFN_vkGetPhysicalDeviceSurfaceCapabilities2KHR fn_surf_caps2 =
        (PFN_vkGetPhysicalDeviceSurfaceCapabilities2KHR)vk_icdGetInstanceProcAddr(inst, "vkGetPhysicalDeviceSurfaceCapabilities2KHR");
    PFN_vkGetPhysicalDeviceSurfaceFormatsKHR fn_surf_fmts =
        (PFN_vkGetPhysicalDeviceSurfaceFormatsKHR)vk_icdGetInstanceProcAddr(inst, "vkGetPhysicalDeviceSurfaceFormatsKHR");
    PFN_vkGetPhysicalDeviceSurfaceFormats2KHR fn_surf_fmts2 =
        (PFN_vkGetPhysicalDeviceSurfaceFormats2KHR)vk_icdGetInstanceProcAddr(inst, "vkGetPhysicalDeviceSurfaceFormats2KHR");
    PFN_vkGetPhysicalDeviceSurfacePresentModesKHR fn_surf_pm =
        (PFN_vkGetPhysicalDeviceSurfacePresentModesKHR)vk_icdGetInstanceProcAddr(inst, "vkGetPhysicalDeviceSurfacePresentModesKHR");

    assert(fn_wl_sup(pd, 0u, (struct wl_display *)(uintptr_t)0x1234u) == VK_TRUE);
    VkBool32 sup = VK_FALSE;
    assert(fn_surf_sup(pd, 0u, VK_NULL_HANDLE, &sup) == VK_SUCCESS && sup == VK_TRUE);
    VkSurfaceCapabilitiesKHR caps;
    assert(fn_surf_caps(pd, VK_NULL_HANDLE, &caps) == VK_SUCCESS);
    assert(caps.currentExtent.width == 0xFFFFFFFFu && caps.currentExtent.height == 0xFFFFFFFFu);
    assert(caps.minImageCount == 2u);
    VkPhysicalDeviceSurfaceInfo2KHR si2 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SURFACE_INFO_2_KHR };
    VkSurfaceCapabilities2KHR caps2 = { .sType = VK_STRUCTURE_TYPE_SURFACE_CAPABILITIES_2_KHR };
    assert(fn_surf_caps2(pd, &si2, &caps2) == VK_SUCCESS);
    assert(caps2.surfaceCapabilities.minImageCount == 2u);

    uint32_t fmt_cnt = 0u;
    assert(fn_surf_fmts(pd, VK_NULL_HANDLE, &fmt_cnt, NULL) == VK_SUCCESS && fmt_cnt >= 4u);
    VkSurfaceFormatKHR fmts[8];
    assert(fn_surf_fmts(pd, VK_NULL_HANDLE, &fmt_cnt, fmts) == VK_SUCCESS);
    assert(fmts[0].format == VK_FORMAT_B8G8R8A8_UNORM);
    assert(fmts[1].format == VK_FORMAT_B8G8R8A8_SRGB);

    uint32_t fmt2_cnt = fmt_cnt;
    VkSurfaceFormat2KHR fmts2[8];
    memset(fmts2, 0, sizeof(fmts2));
    for (uint32_t i = 0; i < fmt2_cnt; ++i) fmts2[i].sType = VK_STRUCTURE_TYPE_SURFACE_FORMAT_2_KHR;
    assert(fn_surf_fmts2(pd, &si2, &fmt2_cnt, fmts2) == VK_SUCCESS);
    assert(fmts2[0].surfaceFormat.format == VK_FORMAT_B8G8R8A8_UNORM);

    uint32_t pm_cnt = 0u;
    assert(fn_surf_pm(pd, VK_NULL_HANDLE, &pm_cnt, NULL) == VK_SUCCESS && pm_cnt >= 1u);

    /* Swapchain headless acquire/present test (NULL wl_shm exercises host copy + semaphore signaling) */
    PFN_vkCreateSwapchainKHR fn_csc = (PFN_vkCreateSwapchainKHR)fn_gdpa(dev, "vkCreateSwapchainKHR");
    PFN_vkDestroySwapchainKHR fn_dsc = (PFN_vkDestroySwapchainKHR)fn_gdpa(dev, "vkDestroySwapchainKHR");
    PFN_vkGetSwapchainImagesKHR fn_gsci = (PFN_vkGetSwapchainImagesKHR)fn_gdpa(dev, "vkGetSwapchainImagesKHR");
    PFN_vkAcquireNextImageKHR fn_ani = (PFN_vkAcquireNextImageKHR)fn_gdpa(dev, "vkAcquireNextImageKHR");
    PFN_vkAcquireNextImage2KHR fn_ani2 = (PFN_vkAcquireNextImage2KHR)fn_gdpa(dev, "vkAcquireNextImage2KHR");
    PFN_vkQueuePresentKHR fn_qp = (PFN_vkQueuePresentKHR)fn_gdpa(dev, "vkQueuePresentKHR");
    PFN_vkCreateSemaphore fn_csem = (PFN_vkCreateSemaphore)fn_gdpa(dev, "vkCreateSemaphore");

    VkSwapchainCreateInfoKHR scci = {
        .sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR,
        .minImageCount = 2u,
        .imageFormat = VK_FORMAT_R8G8B8A8_UNORM,
        .imageExtent = { 16u, 16u },
        .imageArrayLayers = 1u,
        .imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
    };
    VkSwapchainKHR sc = VK_NULL_HANDLE;
    assert(fn_csc(dev, &scci, NULL, &sc) == VK_SUCCESS && sc != VK_NULL_HANDLE);
    uint32_t sc_img_cnt = 0u;
    assert(fn_gsci(dev, sc, &sc_img_cnt, NULL) == VK_SUCCESS && sc_img_cnt == 2u);
    VkImage sc_imgs[2];
    assert(fn_gsci(dev, sc, &sc_img_cnt, sc_imgs) == VK_SUCCESS && sc_imgs[0] != VK_NULL_HANDLE);

    VkSemaphore sem = VK_NULL_HANDLE;
    VkSemaphoreCreateInfo semci = { .sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO };
    assert(fn_csem(dev, &semci, NULL, &sem) == VK_SUCCESS);

    uint32_t img_idx = 99u;
    assert(fn_ani(dev, sc, UINT64_MAX, sem, VK_NULL_HANDLE, &img_idx) == VK_SUCCESS);
    assert(img_idx == 0u);
    assert(mock.seen_empty_signal_submit == 1u);

    VkPresentInfoKHR pi = {
        .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
        .waitSemaphoreCount = 1u, .pWaitSemaphores = &sem,
        .swapchainCount = 1u, .pSwapchains = &sc, .pImageIndices = &img_idx,
    };
    assert(fn_qp(q, &pi) == VK_SUCCESS);
    assert(mock.seen_cmd_copy_i2b_v1 >= 1u);

    VkAcquireNextImageInfoKHR anii2 = {
        .sType = VK_STRUCTURE_TYPE_ACQUIRE_NEXT_IMAGE_INFO_KHR,
        .swapchain = sc, .timeout = UINT64_MAX, .semaphore = sem,
    };
    assert(fn_ani2(dev, &anii2, &img_idx) == VK_SUCCESS && img_idx == 1u);
    assert(mock.seen_empty_signal_submit == 2u);

    fn_dsc(dev, sc, NULL);

    PFN_vkDestroyDevice fn_dd = (PFN_vkDestroyDevice)fn_gdpa(dev, "vkDestroyDevice");
    PFN_vkDestroyInstance fn_di = (PFN_vkDestroyInstance)vk_icdGetInstanceProcAddr(inst, "vkDestroyInstance");
    fn_dd(dev, NULL);
    fn_di(inst, NULL);
    mock_host_stop(&mock);
    clear_vk_env();
    printf("PASS test_protocol_v2_opcodes_and_wsi_filtering\n");
}

static void test_hostfs_bulk_transfer_and_device_lost(void) {
    char hfs_dir[] = "/tmp/uml-vk-hfs-test.XXXXXX";
    assert(mkdtemp(hfs_dir) != NULL);

    MockHostState mock;
    mock_host_start(&mock, true, hfs_dir);

    char port_s[16];
    snprintf(port_s, sizeof(port_s), "%d", mock.port);
    clear_vk_env();
    setenv("ORCHESTELLA_VK_HOST", "127.0.0.1", 1);
    setenv("ORCHESTELLA_VK_PORT", port_s, 1);
    setenv("ORCHESTELLA_VK_TOKEN", TEST_TOKEN, 1);
    setenv("ORCHESTELLA_VK_HOSTFS_DIR", hfs_dir, 1);

    PFN_vkCreateInstance fn_ci = (PFN_vkCreateInstance)vk_icdGetInstanceProcAddr(VK_NULL_HANDLE, "vkCreateInstance");
    VkInstanceCreateInfo ici = { .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO };
    VkInstance inst = VK_NULL_HANDLE;
    assert(fn_ci(&ici, NULL, &inst) == VK_SUCCESS);

    PFN_vkEnumeratePhysicalDevices fn_epd = (PFN_vkEnumeratePhysicalDevices)vk_icdGetInstanceProcAddr(inst, "vkEnumeratePhysicalDevices");
    uint32_t cnt = 1u; VkPhysicalDevice pd = VK_NULL_HANDLE;
    assert(fn_epd(inst, &cnt, &pd) == VK_SUCCESS);

    PFN_vkCreateDevice fn_cd = (PFN_vkCreateDevice)vk_icdGetInstanceProcAddr(inst, "vkCreateDevice");
    float prio = 1.0f;
    VkDeviceQueueCreateInfo dqci = { .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, .queueCount = 1u, .pQueuePriorities = &prio };
    VkDeviceCreateInfo dci = { .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO, .queueCreateInfoCount = 1u, .pQueueCreateInfos = &dqci };
    VkDevice dev = VK_NULL_HANDLE;
    assert(fn_cd(pd, &dci, NULL, &dev) == VK_SUCCESS);

    PFN_vkGetDeviceProcAddr fn_gdpa = (PFN_vkGetDeviceProcAddr)vk_icdGetInstanceProcAddr(inst, "vkGetDeviceProcAddr");
    PFN_vkGetDeviceQueue fn_gdq = (PFN_vkGetDeviceQueue)fn_gdpa(dev, "vkGetDeviceQueue");
    PFN_vkAllocateMemory fn_am = (PFN_vkAllocateMemory)fn_gdpa(dev, "vkAllocateMemory");
    PFN_vkMapMemory fn_mm = (PFN_vkMapMemory)fn_gdpa(dev, "vkMapMemory");
    PFN_vkUnmapMemory fn_um = (PFN_vkUnmapMemory)fn_gdpa(dev, "vkUnmapMemory");
    PFN_vkInvalidateMappedMemoryRanges fn_inv = (PFN_vkInvalidateMappedMemoryRanges)fn_gdpa(dev, "vkInvalidateMappedMemoryRanges");
    PFN_vkQueueSubmit fn_qs = (PFN_vkQueueSubmit)fn_gdpa(dev, "vkQueueSubmit");
    PFN_vkDeviceWaitIdle fn_dwi = (PFN_vkDeviceWaitIdle)fn_gdpa(dev, "vkDeviceWaitIdle");
    PFN_vkDestroyDevice fn_dd = (PFN_vkDestroyDevice)fn_gdpa(dev, "vkDestroyDevice");
    PFN_vkDestroyInstance fn_di = (PFN_vkDestroyInstance)vk_icdGetInstanceProcAddr(inst, "vkDestroyInstance");

    VkQueue q = VK_NULL_HANDLE;
    fn_gdq(dev, 0u, 0u, &q);

    /* 32 KB bulk transfer exercises hostfs write + hostfs read */
    const size_t BULK_SZ = 32768u;
    VkMemoryAllocateInfo mai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = BULK_SZ, .memoryTypeIndex = 1u };
    VkDeviceMemory mem = VK_NULL_HANDLE;
    assert(fn_am(dev, &mai, NULL, &mem) == VK_SUCCESS);

    uint8_t *ptr = NULL;
    assert(fn_mm(dev, mem, 0u, BULK_SZ, 0u, (void **)&ptr) == VK_SUCCESS);
    for (size_t i = 0; i < BULK_SZ; ++i) ptr[i] = (uint8_t)((i * 7u + 3u) & 0xFFu);
    fn_um(dev, mem);
    assert(mock.seen_hostfs_write == 1u);

    /* Mutate mock host backing store, then invalidate via hostfs read */
    for (size_t i = 0; i < BULK_SZ; ++i) mock.mem_store[i] = (uint8_t)((i ^ 0xA5u) & 0xFFu);
    assert(fn_mm(dev, mem, 0u, BULK_SZ, 0u, (void **)&ptr) == VK_SUCCESS);
    VkMappedMemoryRange rng = { .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, .memory = mem, .offset = 0u, .size = BULK_SZ };
    assert(fn_inv(dev, 1u, &rng) == VK_SUCCESS);
    assert(mock.seen_hostfs_read == 1u);
    for (size_t i = 0; i < BULK_SZ; ++i) assert(ptr[i] == (uint8_t)((i ^ 0xA5u) & 0xFFu));

    /* Simulate UML hostfs UID-mismatch EACCES on OP_MEM_READ -> automatic inline TCP fallback */
    mock.corrupt_hostfs_read = true;
    for (size_t i = 0; i < BULK_SZ; ++i) mock.mem_store[i] = (uint8_t)((i ^ 0x5Au) & 0xFFu);
    assert(fn_inv(dev, 1u, &rng) == VK_SUCCESS);
    assert(mock.seen_hostfs_read == 2u);
    assert(mock.seen_inline_read == 1u);
    for (size_t i = 0; i < BULK_SZ; ++i) assert(ptr[i] == (uint8_t)((i ^ 0x5Au) & 0xFFu));

    /* Subsequent OP_MEM_READ goes straight to inline TCP without retrying hostfs */
    for (size_t i = 0; i < BULK_SZ; ++i) mock.mem_store[i] = (uint8_t)((i + 0x33u) & 0xFFu);
    assert(fn_inv(dev, 1u, &rng) == VK_SUCCESS);
    assert(mock.seen_hostfs_read == 2u);
    assert(mock.seen_inline_read == 2u);
    for (size_t i = 0; i < BULK_SZ; ++i) assert(ptr[i] == (uint8_t)((i + 0x33u) & 0xFFu));
    fn_um(dev, mem);

    /* Simulate host SIGKILL / abrupt TCP close -> VK_ERROR_DEVICE_LOST without crash */
    mock.kill_on_next_submit = true;
    VkSubmitInfo si = { .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO };
    assert(fn_qs(q, 1u, &si, VK_NULL_HANDLE) == VK_ERROR_DEVICE_LOST);
    assert(fn_dwi(dev) == VK_ERROR_DEVICE_LOST);
    assert(fn_qs(q, 1u, &si, VK_NULL_HANDLE) == VK_ERROR_DEVICE_LOST);

    /* Clean teardown after device lost */
    fn_dd(dev, NULL);
    fn_di(inst, NULL);
    mock_host_stop(&mock);
    rmdir(hfs_dir);
    clear_vk_env();
    printf("PASS test_hostfs_bulk_transfer_and_device_lost\n");
}

int main(void) {
    test_config_auto_discovery();
    test_icd_loader_negotiation_and_extensions();
    test_protocol_v2_opcodes_and_wsi_filtering();
    test_hostfs_bulk_transfer_and_device_lost();
    printf("ALL_GUEST_ICD_TESTS_PASSED\n");
    return 0;
}
