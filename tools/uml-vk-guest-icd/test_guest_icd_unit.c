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
#include "src/uml_vk_shm_pixels.h"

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
    unsetenv("ORCHESTELLA_VK_BATCH_RPC");
    unsetenv("ORCHESTELLA_VK_WAYLAND_TRACE");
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
    bool            enable_batch_rpc;
    bool            depth_clip;
    bool            enable_host_composite;
    bool            auto_retire_on_present;
    bool            fail_next_composite_present;
    bool            fail_next_composite_consumed_sems;
    uint32_t        not_ready_remaining;
    bool            not_ready_consumed_sems;
    bool            fail_next_reset_fences;
    bool            fail_next_fence_wait;
    atomic_bool     fence_wait_timeout;
    atomic_bool     fence_wait_device_lost;
    atomic_bool     hang_all_rpcs;
    atomic_bool     hang_destroy_device;
    atomic_uint     seen_destroy_device;
    atomic_uint     seen_destroy_fence;
    atomic_uint     seen_free_cmd_bufs;
    atomic_uint     seen_destroy_cmd_pool;
    atomic_uint     seen_destroy_buf;
    atomic_uint     seen_destroy_img;
    uint32_t        seen_destroy_order[16];
    uint32_t        seen_destroy_order_len;
    bool            corrupt_hostfs_read;
    bool            kill_on_next_submit;
    atomic_bool     timeline_wait_started;
    uint64_t        timeline_value;
    bool            reject_signal_submit;
    uint32_t        last_submit_wait_count;
    uint32_t        last_comp_present_wait_count;
    uint32_t        next_comp_slot;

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
    uint32_t        seen_mem_write;
    uint64_t        uploaded_bytes;
    uint32_t        total_rpc_packets;
    uint32_t        seen_batch_rpcs;
    uint32_t        seen_batched_inner_ops;
    uint32_t        seen_compositor_surface_ctrl;
    uint32_t        seen_compositor_surface_destroy;
    uint32_t        seen_queue_present_composite;
    int32_t         last_presented_slot;
    uint32_t        pending_retired_slot_mask;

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
        *resp_flags = req_flags & (
            (m->enable_batch_rpc ? VKREM_FLAG_BATCH_RPC : 0u) |
            (m->enable_host_composite ? (VKREM_FLAG_HOST_COMPOSITE | VKREM_FLAG_ASYNC_PRESENT) : 0u));
        return VK_SUCCESS;
    }
    case OP_DESTROY_INSTANCE:
    case OP_DESTROY_DEVICE:
    case OP_FREE_MEMORY:
        return VK_SUCCESS;
    case OP_DESTROY_BUFFER:
        atomic_fetch_add(&m->seen_destroy_buf, 1u);
        if (m->seen_destroy_order_len < 16u) m->seen_destroy_order[m->seen_destroy_order_len++] = opcode;
        return VK_SUCCESS;
    case OP_DESTROY_IMAGE:
        atomic_fetch_add(&m->seen_destroy_img, 1u);
        if (m->seen_destroy_order_len < 16u) m->seen_destroy_order[m->seen_destroy_order_len++] = opcode;
        return VK_SUCCESS;
    case OP_DESTROY_COMMAND_POOL:
        atomic_fetch_add(&m->seen_destroy_cmd_pool, 1u);
        if (m->seen_destroy_order_len < 16u) m->seen_destroy_order[m->seen_destroy_order_len++] = opcode;
        return VK_SUCCESS;
    case OP_FREE_COMMAND_BUFFERS:
        atomic_fetch_add(&m->seen_free_cmd_bufs, 1u);
        if (m->seen_destroy_order_len < 16u) m->seen_destroy_order[m->seen_destroy_order_len++] = opcode;
        return VK_SUCCESS;
    case OP_RESET_COMMAND_BUFFER:
        return VK_SUCCESS;
    case OP_DESTROY_FENCE:
        atomic_fetch_add(&m->seen_destroy_fence, 1u);
        if (m->seen_destroy_order_len < 16u) m->seen_destroy_order[m->seen_destroy_order_len++] = opcode;
        return VK_SUCCESS;
    case OP_DESTROY_SEMAPHORE:
    case OP_DEVICE_WAIT_IDLE:
    case OP_QUEUE_WAIT_IDLE:
        return VK_SUCCESS;
    case OP_WAIT_FOR_FENCES:
        if (atomic_load(&m->fence_wait_device_lost)) {
            return VK_ERROR_DEVICE_LOST;
        }
        if (atomic_load(&m->fence_wait_timeout)) {
            return VK_TIMEOUT;
        }
        if (m->fail_next_fence_wait) {
            m->fail_next_fence_wait = false;
            return VK_ERROR_DEVICE_LOST;
        }
        return VK_SUCCESS;
    case OP_RESET_FENCES:
        if (m->fail_next_reset_fences) {
            m->fail_next_reset_fences = false;
            *resp_flags = VKREM_RESP_FLAG_SEMAPHORES_CONSUMED;
            rb_u32(resp, 999u);
            return VK_NOT_READY;
        }
        return VK_SUCCESS;

    case OP_WAIT_SEMAPHORES: {
        (void)rr_u64(&r);
        (void)rr_u32(&r);
        assert(rr_u32(&r) == 1);
        uint64_t timeout = rr_u64(&r);
        (void)rr_u64(&r);
        uint64_t value = rr_u64(&r);
        assert(!r.err);
        if (m->timeline_value >= value) return VK_SUCCESS;
        if (timeout) {
            atomic_store(&m->timeline_wait_started, true);
            assert(timeout <= 500000000u);
            usleep((useconds_t)(timeout / 1000));
        }
        return VK_TIMEOUT;
    }
    case OP_SIGNAL_SEMAPHORE:
        (void)rr_u64(&r);
        (void)rr_u64(&r);
        m->timeline_value = rr_u64(&r);
        return VK_SUCCESS;
    case OP_GET_SEMAPHORE_COUNTER_VALUE:
        rb_u64(resp, m->timeline_value);
        return VK_SUCCESS;

    case OP_ENUMERATE_PHYSICAL_DEVICES:
        rb_u32(resp, 1u);
        rb_u64(resp, m->next_handle++);
        *resp_flags = req_flags & (
            (m->enable_batch_rpc ? VKREM_FLAG_BATCH_RPC : 0u) |
            (m->enable_host_composite ? (VKREM_FLAG_HOST_COMPOSITE | VKREM_FLAG_ASYNC_PRESENT) : 0u));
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
        assert(((req_flags & VKREM_FLAG_PIPELINE_DEPTH_CLIP) != 0) == m->depth_clip);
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
            if (types[i] == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_CONTROL_FEATURES_EXT ||
                types[i] == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_ENABLE_FEATURES_EXT) {
                assert(m->depth_clip);
                built++;
            }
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
            } else if (types[i] == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_CONTROL_FEATURES_EXT) {
                VkPhysicalDeviceDepthClipControlFeaturesEXT v = { .sType = types[i], .depthClipControl = VK_TRUE };
                rb_u32(resp, v.sType); rb_u32(resp, sizeof(v)); rb_write(resp, &v, sizeof(v));
            } else if (types[i] == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_ENABLE_FEATURES_EXT) {
                VkPhysicalDeviceDepthClipEnableFeaturesEXT v = { .sType = types[i], .depthClipEnable = VK_TRUE };
                rb_u32(resp, v.sType); rb_u32(resp, sizeof(v)); rb_write(resp, &v, sizeof(v));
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
        assert(((req_flags & VKREM_FLAG_PIPELINE_DEPTH_CLIP) != 0) == m->depth_clip);
        VkExtensionProperties ep;
        memset(&ep, 0, sizeof(ep));
        /* An older peer can report host-only dynamic state. Mesa 25.0.7
         * calls both commands unconditionally during context creation. */
        const char *names[] = {
            VK_EXT_COLOR_WRITE_ENABLE_EXTENSION_NAME,
            VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME,
            VK_EXT_DEPTH_CLIP_CONTROL_EXTENSION_NAME,
            VK_EXT_DEPTH_CLIP_ENABLE_EXTENSION_NAME,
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
        assert(((req_flags & VKREM_FLAG_PIPELINE_DEPTH_CLIP) != 0) == m->depth_clip);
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
        *resp_flags = req_flags & (
            (m->enable_batch_rpc ? VKREM_FLAG_BATCH_RPC : 0u) |
            (m->enable_host_composite ? (VKREM_FLAG_HOST_COMPOSITE | VKREM_FLAG_ASYNC_PRESENT) : 0u));
        if (req_flags & VKREM_FLAG_TRACE_DEVICE) {
            *resp_flags |= VKREM_FLAG_TRACE_DEVICE;
            rb_u32(resp, 73u);
        }
        return VK_SUCCESS;
    }
    case OP_GET_DEVICE_QUEUE:
    case OP_GET_DEVICE_QUEUE2:
        if (opcode == OP_GET_DEVICE_QUEUE2) m->seen_get_dev_queue2++;
        rb_u64(resp, m->next_handle++);
        *resp_flags = req_flags & (
            (m->enable_batch_rpc ? VKREM_FLAG_BATCH_RPC : 0u) |
            (m->enable_host_composite ? (VKREM_FLAG_HOST_COMPOSITE | VKREM_FLAG_ASYNC_PRESENT) : 0u));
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
        *resp_flags = req_flags & (
            (m->enable_batch_rpc ? VKREM_FLAG_BATCH_RPC : 0u) |
            (m->enable_host_composite ? (VKREM_FLAG_HOST_COMPOSITE | VKREM_FLAG_ASYNC_PRESENT) : 0u));
        return VK_SUCCESS;
    }
    case OP_MEM_WRITE: {
        m->seen_mem_write++;
        (void)rr_u64(&r); (void)rr_u64(&r);
        uint64_t off = rr_u64(&r), sz = rr_u64(&r);
        if (off + sz > m->mem_store_size) return VK_ERROR_MEMORY_MAP_FAILED;
        m->uploaded_bytes += sz;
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
        *resp_flags = req_flags & (
            (m->enable_batch_rpc ? VKREM_FLAG_BATCH_RPC : 0u) |
            (m->enable_host_composite ? (VKREM_FLAG_HOST_COMPOSITE | VKREM_FLAG_ASYNC_PRESENT) : 0u));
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
        *resp_flags = req_flags & (
            (m->enable_batch_rpc ? VKREM_FLAG_BATCH_RPC : 0u) |
            (m->enable_host_composite ? (VKREM_FLAG_HOST_COMPOSITE | VKREM_FLAG_ASYNC_PRESENT) : 0u));
        return VK_SUCCESS;
    case OP_UPDATE_DESC_SET_WITH_TEMPLATE: {
        (void)rr_u64(&r); (void)rr_u64(&r); (void)rr_u64(&r);
        uint32_t size = rr_u32(&r);
        assert(size == sizeof(VkDescriptorBufferInfo));
        VkDescriptorBufferInfo item;
        rr_read(&r, &item, sizeof(item));
        assert(!r.err && item.offset == 0u && item.range == 4096u);
        m->seen_update_tpl++;
        return VK_SUCCESS;
    }
    case OP_DESTROY_DESC_UPDATE_TEMPLATE:
        m->seen_destroy_tpl++;
        return VK_SUCCESS;

    case OP_CREATE_GRAPHICS_PIPELINES: {
        (void)rr_u64(&r);
        (void)rr_u64(&r);
        assert(rr_u32(&r) == 1u);
        assert(req_flags & VKREM_FLAG_PIPELINE_RENDERING);
        assert(((req_flags & VKREM_FLAG_PIPELINE_DEPTH_CLIP) != 0) == m->depth_clip);
        if (m->depth_clip) {
            assert(rr_u32(&r) == (VKREM_CLIP_RASTER | VKREM_CLIP_VIEWPORT));
            assert(rr_u32(&r) == 0u);
            assert(rr_u32(&r) == VK_FALSE);
            assert(rr_u32(&r) == VK_TRUE);
        }
        assert(rr_u32(&r) == 1u);
        assert(rr_u32(&r) == 3u); /* view mask */
        assert(rr_u32(&r) == 2u);
        assert(rr_u32(&r) == VK_FORMAT_R8G8B8A8_UNORM);
        assert(rr_u32(&r) == VK_FORMAT_UNDEFINED);
        assert(rr_u32(&r) == VK_FORMAT_D24_UNORM_S8_UINT);
        assert(rr_u32(&r) == VK_FORMAT_D24_UNORM_S8_UINT);
        assert(!r.err);
        rb_u64(resp, m->next_handle++);
        *resp_flags = req_flags & (
            (m->enable_batch_rpc ? VKREM_FLAG_BATCH_RPC : 0u) |
            (m->enable_host_composite ? (VKREM_FLAG_HOST_COMPOSITE | VKREM_FLAG_ASYNC_PRESENT) : 0u));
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
        if (m->reject_signal_submit) return VK_ERROR_OUT_OF_DEVICE_MEMORY;
        m->seen_queue_submit++;
        (void)rr_u64(&r); (void)rr_u64(&r);
        uint32_t scnt = rr_u32(&r);
        uint64_t fence_id = rr_u64(&r);
        if (scnt == 1u) {
            uint32_t wc = rr_u32(&r), cc = rr_u32(&r), sc = rr_u32(&r);
            m->last_submit_wait_count = wc;
            if (wc == 0u && cc == 0u && (sc > 0u || fence_id != 0u)) {
                m->seen_empty_signal_submit++;
            }
        } else if (scnt == 0u && fence_id != 0u) {
            m->last_submit_wait_count = 0u;
            m->seen_empty_signal_submit++;
        }
        if (m->kill_on_next_submit) {
            (void)cfd;
            *drop_conn = true;
            return VK_ERROR_DEVICE_LOST;
        }
        return VK_SUCCESS;
    }
    case OP_QUEUE_SUBMIT2:
        return m->reject_signal_submit ? VK_ERROR_OUT_OF_DEVICE_MEMORY : VK_SUCCESS;
    case OP_COMPOSITOR_SURFACE_CTRL: {
        m->seen_compositor_surface_ctrl++;
        (void)rr_u64(&r); /* dev_id */
        (void)rr_u64(&r); /* surface_id */
        uint32_t ctrl_op = rr_u32(&r);
        if (ctrl_op == VKREM_COMP_CTRL_DESTROY) {
            m->seen_compositor_surface_destroy++;
        }
        return VK_SUCCESS;
    }
    case OP_QUEUE_PRESENT_COMPOSITE: {
        m->seen_queue_present_composite++;
        (void)rr_u64(&r); /* dev_id */
        (void)rr_u64(&r); /* queue_id */
        (void)rr_u64(&r); /* surface_id */
        (void)rr_u64(&r); /* img_id */
        (void)rr_u32(&r); /* frame_flags */
        uint32_t wcnt = rr_u32(&r);
        m->last_comp_present_wait_count = wcnt;
        for (uint32_t w = 0u; w < wcnt; ++w) (void)rr_u64(&r);
        if (m->not_ready_remaining > 0u) {
            m->not_ready_remaining--;
            if (m->not_ready_consumed_sems) {
                m->not_ready_consumed_sems = false;
                *resp_flags |= VKREM_RESP_FLAG_SEMAPHORES_CONSUMED;
            }
            return VK_NOT_READY;
        }
        if (m->fail_next_composite_present) {
            m->fail_next_composite_present = false;
            if (m->fail_next_composite_consumed_sems) {
                m->fail_next_composite_consumed_sems = false;
                *resp_flags |= VKREM_RESP_FLAG_SEMAPHORES_CONSUMED;
            }
            return VK_ERROR_FEATURE_NOT_PRESENT;
        }
        uint32_t slot = m->next_comp_slot % VKREM_COMP_SLOTS_PER_SURFACE;
        m->next_comp_slot = (slot + 1u) % VKREM_COMP_SLOTS_PER_SURFACE;
        if (m->auto_retire_on_present) {
            if (m->last_presented_slot >= 0 && (uint32_t)m->last_presented_slot != slot) {
                m->pending_retired_slot_mask |= (1u << (uint32_t)m->last_presented_slot);
            }
            m->last_presented_slot = (int32_t)slot;
        }
        m->pending_retired_slot_mask &= ~(1u << slot);
        rb_u32(resp, slot);
        return VK_SUCCESS;
    }
    case OP_BATCH_RPC: {
        m->seen_batch_rpcs++;
        uint32_t count = rr_u32(&r);
        if (r.err || count == 0u || count > VKREM_MAX_BATCH_OPS) {
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        int32_t first_failed = -1;
        uint32_t exec_cnt = 0u;
        RemBuf *entry_resps = (RemBuf *)calloc(count, sizeof(RemBuf));
        int32_t *entry_vr = (int32_t *)calloc(count, sizeof(int32_t));
        uint32_t *entry_rflags = (uint32_t *)calloc(count, sizeof(uint32_t));
        assert(entry_resps && entry_vr && entry_rflags);
        VkResult batch_vr = VK_SUCCESS;
        for (uint32_t i = 0u; i < count; ++i) {
            uint32_t sub_op = rr_u32(&r);
            uint32_t sub_flags = rr_u32(&r);
            uint32_t sub_len = rr_u32(&r);
            const uint8_t *sub_data = rr_view(&r, sub_len);
            if (r.err || (!sub_data && sub_len > 0u)) {
                first_failed = (int32_t)i;
                batch_vr = VK_ERROR_UNKNOWN;
                break;
            }
            if (sub_op == OP_BATCH_RPC) {
                first_failed = (int32_t)i;
                batch_vr = VK_ERROR_FEATURE_NOT_PRESENT;
                rb_init(&entry_resps[i], 16u);
                entry_vr[i] = (int32_t)batch_vr;
                exec_cnt++;
                break;
            }
            rb_init(&entry_resps[i], 256u);
            m->seen_batched_inner_ops++;
            VkResult svr = mock_handle_rpc(m, cfd, sub_op, sub_flags, sub_data, sub_len,
                                           &entry_resps[i], &entry_rflags[i], drop_conn);
            entry_vr[i] = (int32_t)svr;
            exec_cnt++;
            if (svr != VK_SUCCESS && first_failed == -1) {
                first_failed = (int32_t)i;
                batch_vr = svr;
                break;
            }
            if (*drop_conn) {
                break;
            }
        }
        if (!*drop_conn) {
            rb_i32(resp, first_failed);
            rb_u32(resp, exec_cnt);
            for (uint32_t i = 0u; i < exec_cnt; ++i) {
                rb_i32(resp, entry_vr[i]);
                rb_u32(resp, entry_rflags[i]);
                rb_u32(resp, (uint32_t)entry_resps[i].len);
                if (entry_resps[i].len > 0u) {
                    rb_write(resp, entry_resps[i].data, entry_resps[i].len);
                }
            }
        }
        for (uint32_t i = 0u; i < count; ++i) rb_free(&entry_resps[i]);
        free(entry_resps);
        free(entry_vr);
        free(entry_rflags);
        return batch_vr;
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
            .flags = (m->enable_hostfs ? VKREM_FLAG_HOSTFS : 0u) |
                     (m->enable_batch_rpc ? VKREM_FLAG_BATCH_RPC : 0u) |
                     (m->enable_host_composite ? (VKREM_FLAG_HOST_COMPOSITE | VKREM_FLAG_ASYNC_PRESENT) : 0u) |
                     (m->depth_clip ? VKREM_FLAG_PIPELINE_DEPTH_CLIP : 0u) | VKREM_FLAG_PIPELINE_RENDERING,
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
            m->total_rpc_packets++;
            if (hdr.payload_len > req_cap) {
                uint8_t *nb = (uint8_t *)realloc(req_buf, hdr.payload_len ? hdr.payload_len : 1u);
                assert(nb != NULL);
                req_buf = nb;
                req_cap = hdr.payload_len;
            }
            if (hdr.payload_len > 0u && !sock_recv_all(cfd, req_buf, hdr.payload_len)) break;
            if (hdr.opcode == OP_DESTROY_DEVICE) {
                atomic_fetch_add(&m->seen_destroy_device, 1u);
            }
            if (atomic_load(&m->hang_all_rpcs) ||
                (hdr.opcode == OP_DESTROY_DEVICE && atomic_load(&m->hang_destroy_device))) {
                while (!atomic_load(&m->stop) &&
                       (atomic_load(&m->hang_all_rpcs) ||
                        (hdr.opcode == OP_DESTROY_DEVICE && atomic_load(&m->hang_destroy_device)))) {
                    struct pollfd pfd = { .fd = cfd, .events = POLLIN, .revents = 0 };
                    int pr = poll(&pfd, 1u, 10);
                    if (pr > 0 && (pfd.revents & (POLLHUP | POLLERR))) break;
                    if (pr > 0 && (pfd.revents & POLLIN)) {
                        char peek = 0;
                        if (recv(cfd, &peek, 1u, MSG_PEEK | MSG_DONTWAIT) == 0) break;
                    }
                }
                close(cfd);
                cfd = -1;
                break;
            }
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
            uint32_t retired_mask = m->pending_retired_slot_mask;
            m->pending_retired_slot_mask = 0u;
            VkRemRespHdr rhdr = {
                .vk_result = (int32_t)vr,
                .flags = rflags,
                .payload_len = (uint32_t)resp.len,
                .reserved = retired_mask,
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

static void mock_host_start(MockHostState *m, bool enable_hostfs, const char *hostfs_dir, bool depth_clip) {
    memset(m, 0, sizeof(*m));
    m->depth_clip = depth_clip;
    m->next_handle = 100u;
    m->last_presented_slot = -1;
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

static void test_protocol_v2_opcodes_and_wsi_filtering(bool depth_clip) {
    MockHostState mock;
    mock_host_start(&mock, false, NULL, depth_clip);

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
    VkPhysicalDeviceDepthClipControlFeaturesEXT clip = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_CONTROL_FEATURES_EXT,
        .pNext = &dr, .depthClipControl = !depth_clip,
    };
    VkPhysicalDeviceDepthClipEnableFeaturesEXT enable = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_ENABLE_FEATURES_EXT,
        .pNext = &clip, .depthClipEnable = !depth_clip,
    };
    VkPhysicalDeviceFeatures2 f2 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = &enable };
    fn_f2(pd, &f2);
    assert(mock.seen_get_phys_feat2 == 1u);
    assert(dr.dynamicRendering == VK_TRUE);
    assert(clip.depthClipControl == depth_clip && clip.pNext == &dr);
    assert(enable.depthClipEnable == depth_clip && enable.pNext == &clip);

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
    assert(dec == (depth_clip ? 4u : 2u));
    VkExtensionProperties dexts[4];
    uint32_t one = 1u;
    assert(fn_dev_exts(pd, NULL, &one, dexts) == VK_INCOMPLETE);
    assert(one == 1u && strcmp(dexts[0].extensionName, VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME) == 0);
    assert(fn_dev_exts(pd, NULL, &dec, dexts) == VK_SUCCESS);
    bool has_swapchain = false, has_dyn_rend = false, has_clip_enable = false, has_clip_control = false;
    for (uint32_t i = 0; i < dec; ++i) {
        if (strcmp(dexts[i].extensionName, VK_EXT_DEPTH_CLIP_CONTROL_EXTENSION_NAME) == 0) has_clip_control = true;
        if (strcmp(dexts[i].extensionName, VK_EXT_DEPTH_CLIP_ENABLE_EXTENSION_NAME) == 0) has_clip_enable = true;
        if (strcmp(dexts[i].extensionName, VK_KHR_SWAPCHAIN_EXTENSION_NAME) == 0) has_swapchain = true;
        if (strcmp(dexts[i].extensionName, VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME) == 0) has_dyn_rend = true;
    }
    assert(has_swapchain && has_dyn_rend && has_clip_enable == depth_clip && has_clip_control == depth_clip);

    /* CreateDevice MUST strip VK_KHR_swapchain before sending to host */
    PFN_vkCreateDevice fn_create_dev =
        (PFN_vkCreateDevice)vk_icdGetInstanceProcAddr(inst, "vkCreateDevice");
    float prio = 1.0f;
    VkDeviceQueueCreateInfo dqci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = 0u, .queueCount = 1u, .pQueuePriorities = &prio,
    };
    const char *dev_exts[] = { VK_KHR_SWAPCHAIN_EXTENSION_NAME, VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME,
                               VK_EXT_DEPTH_CLIP_CONTROL_EXTENSION_NAME, VK_EXT_DEPTH_CLIP_ENABLE_EXTENSION_NAME };
    VkDeviceCreateInfo dci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1u, .pQueueCreateInfos = &dqci,
        .enabledExtensionCount = depth_clip ? 4u : 2u, .ppEnabledExtensionNames = dev_exts,
    };
    VkDevice dev = VK_NULL_HANDLE;
    const char *unsupported = VK_EXT_COLOR_WRITE_ENABLE_EXTENSION_NAME;
    VkDeviceCreateInfo bad_dci = dci;
    bad_dci.enabledExtensionCount = 1u;
    bad_dci.ppEnabledExtensionNames = &unsupported;
    assert(fn_create_dev(pd, &bad_dci, NULL, &dev) == VK_ERROR_EXTENSION_NOT_PRESENT);
    assert(dev == VK_NULL_HANDLE);
    const char *unforwarded[] = {
        VK_EXT_DEPTH_CLIP_CONTROL_EXTENSION_NAME,
        VK_EXT_DEPTH_CLIP_ENABLE_EXTENSION_NAME,
        "VK_EXT_inline_uniform_block",
        "VK_EXT_blend_operation_advanced",
        "VK_EXT_sample_locations",
    };
    for (size_t i = depth_clip ? 2 : 0; i < sizeof(unforwarded) / sizeof(unforwarded[0]); ++i) {
        bad_dci.ppEnabledExtensionNames = &unforwarded[i];
        assert(fn_create_dev(pd, &bad_dci, NULL, &dev) == VK_ERROR_EXTENSION_NOT_PRESENT);
        assert(dev == VK_NULL_HANDLE);
    }
    clip.pNext = NULL;
    dci.pNext = &enable;
    if (!depth_clip) {
        clip.depthClipControl = VK_TRUE;
        assert(fn_create_dev(pd, &dci, NULL, &dev) == VK_ERROR_FEATURE_NOT_PRESENT);
        clip.depthClipControl = VK_FALSE;
        enable.depthClipEnable = VK_TRUE;
        assert(fn_create_dev(pd, &dci, NULL, &dev) == VK_ERROR_FEATURE_NOT_PRESENT);
        enable.depthClipEnable = VK_FALSE;
        assert(dev == VK_NULL_HANDLE);
    }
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
    VkPipelineViewportDepthClipControlCreateInfoEXT vp_clip = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_DEPTH_CLIP_CONTROL_CREATE_INFO_EXT, .negativeOneToOne = VK_TRUE,
    };
    VkPipelineRasterizationDepthClipStateCreateInfoEXT rs_clip = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_DEPTH_CLIP_STATE_CREATE_INFO_EXT, .depthClipEnable = VK_FALSE,
    };
    VkPipelineViewportStateCreateInfo vp = { .sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO,
                                             .pNext = &vp_clip };
    VkPipelineRasterizationStateCreateInfo rs = { .sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO,
                                                  .pNext = &rs_clip };
    gp.pRasterizationState = &rs;
    gp.pViewportState = &vp;
    rs_clip.pNext = &rs_clip;
    assert(fn_gp(dev, VK_NULL_HANDLE, 1u, &gp, NULL, &pipe) == VK_ERROR_INITIALIZATION_FAILED);
    rs_clip.pNext = NULL;
    vp_clip.negativeOneToOne = 2;
    assert(fn_gp(dev, VK_NULL_HANDLE, 1u, &gp, NULL, &pipe) == VK_ERROR_INITIALIZATION_FAILED);
    vp_clip.negativeOneToOne = VK_TRUE;
    if (!depth_clip) {
        assert(fn_gp(dev, VK_NULL_HANDLE, 1u, &gp, NULL, &pipe) == VK_ERROR_FEATURE_NOT_PRESENT);
        gp.pRasterizationState = NULL;
        gp.pViewportState = NULL;
    }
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
    /* Mesa passes a pointer to its context. Only the addressed descriptor
     * belongs on the wire. The final element is not followed by a stride. */
    struct { uint8_t prefix[128]; VkDescriptorBufferInfo item; } sparse = {.item = dbi};
    te.offset = sizeof(sparse.prefix);
    te.stride = 512;
    assert(fn_ctpl(dev, &tci, NULL, &tpl) == VK_SUCCESS);
    fn_utpl(dev, (VkDescriptorSet)123u, tpl, &sparse);
    fn_dtpl(dev, tpl, NULL);
    assert(mock.seen_update_tpl == 2u);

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
    /* A broken Wayland target cannot silently turn into a successful
     * headless swapchain. Winit would never see its frame callback. */
    VkIcdSurfaceWayland missing = {.base = {VK_ICD_WSI_PLATFORM_WAYLAND}};
    scci.surface = (VkSurfaceKHR)(uintptr_t)&missing;
    assert(fn_csc(dev, &scci, NULL, &sc) == VK_ERROR_SURFACE_LOST_KHR && !sc);
    scci.surface = VK_NULL_HANDLE;
    assert(fn_csc(dev, &scci, NULL, &sc) == VK_SUCCESS && sc != VK_NULL_HANDLE);
    uint32_t sc_img_cnt = 0u;
    assert(fn_gsci(dev, sc, &sc_img_cnt, NULL) == VK_SUCCESS && sc_img_cnt == 2u);
    VkImage sc_imgs[2];
    assert(fn_gsci(dev, sc, &sc_img_cnt, sc_imgs) == VK_SUCCESS && sc_imgs[0] != VK_NULL_HANDLE);

    VkSemaphore sem = VK_NULL_HANDLE;
    VkSemaphoreCreateInfo semci = { .sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO };
    assert(fn_csem(dev, &semci, NULL, &sem) == VK_SUCCESS);

    uint32_t img_idx = 99u;
    mock.reject_signal_submit = true;
    assert(fn_ani(dev, sc, 0, sem, VK_NULL_HANDLE, &img_idx) == VK_ERROR_OUT_OF_DEVICE_MEMORY);
    assert(img_idx == 99u && mock.seen_empty_signal_submit == 0);
    mock.reject_signal_submit = false;
    assert(fn_ani(dev, sc, UINT64_MAX, sem, VK_NULL_HANDLE, &img_idx) == VK_SUCCESS);
    assert(img_idx == 0u);
    assert(mock.seen_empty_signal_submit == 1u);

    VkPresentInfoKHR pi = {
        .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
        .waitSemaphoreCount = 1u, .pWaitSemaphores = &sem,
        .swapchainCount = 1u, .pSwapchains = &sc, .pImageIndices = &img_idx,
    };
    /* If the host could not enqueue the copy, the image and wait semaphore
     * are still owned by the caller for a retry. */
    mock.reject_signal_submit = true;
    assert(fn_qp(q, &pi) == VK_ERROR_OUT_OF_DEVICE_MEMORY);
    mock.reject_signal_submit = false;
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
    printf("PASS test_protocol_v2_opcodes_and_wsi_filtering depth_clip=%u\n", (unsigned)depth_clip);
}

static void test_hostfs_bulk_transfer_and_device_lost(void) {
    char hfs_dir[] = "/tmp/uml-vk-hfs-test.XXXXXX";
    assert(mkdtemp(hfs_dir) != NULL);

    MockHostState mock;
    mock_host_start(&mock, true, hfs_dir, false);
    mock.enable_batch_rpc = true;

    char port_s[16];
    snprintf(port_s, sizeof(port_s), "%d", mock.port);
    clear_vk_env();
    setenv("ORCHESTELLA_VK_HOST", "127.0.0.1", 1);
    setenv("ORCHESTELLA_VK_PORT", port_s, 1);
    setenv("ORCHESTELLA_VK_TOKEN", TEST_TOKEN, 1);
    setenv("ORCHESTELLA_VK_HOSTFS_DIR", hfs_dir, 1);
    setenv("ORCHESTELLA_VK_BATCH_RPC", "0", 1);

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
    assert(mock.seen_batch_rpcs == 0u);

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

typedef struct {
    MockHostState *mock;
    VkDevice device;
    VkSemaphore semaphore;
    PFN_vkSignalSemaphore signal;
} TimelineWorker;

static void *signal_during_wait(void *arg) {
    TimelineWorker *worker = arg;
    while (!atomic_load(&worker->mock->timeline_wait_started)) usleep(100);
    VkSemaphoreSignalInfo si = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_SIGNAL_INFO,
                                 .semaphore = worker->semaphore, .value = 1};
    assert(worker->signal(worker->device, &si) == VK_SUCCESS);
    return NULL;
}

static void test_concurrent_timeline_signal(MockHostState *mock, VkDevice dev, VkQueue queue, PFN_vkGetDeviceProcAddr get) {
    PFN_vkCreateSemaphore create = (PFN_vkCreateSemaphore)get(dev, "vkCreateSemaphore");
    PFN_vkDestroySemaphore destroy = (PFN_vkDestroySemaphore)get(dev, "vkDestroySemaphore");
    PFN_vkWaitSemaphores wait = (PFN_vkWaitSemaphores)get(dev, "vkWaitSemaphores");
    TimelineWorker worker = {.mock = mock, .device = dev,
                             .signal = (PFN_vkSignalSemaphore)get(dev, "vkSignalSemaphore")};
    VkSemaphoreTypeCreateInfo type = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_TYPE_CREATE_INFO,
                                      .semaphoreType = VK_SEMAPHORE_TYPE_TIMELINE};
    VkSemaphoreCreateInfo ci = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO, .pNext = &type};
    assert(create(dev, &ci, NULL, &worker.semaphore) == VK_SUCCESS);
    uint64_t value = 1;
    VkSemaphoreWaitInfo wi = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_WAIT_INFO, .semaphoreCount = 1,
                              .pSemaphores = &worker.semaphore, .pValues = &value};
    assert(wait(dev, &wi, 0) == VK_TIMEOUT);
    assert(!atomic_load(&mock->timeline_wait_started));
    pthread_t thread;
    assert(pthread_create(&thread, NULL, signal_during_wait, &worker) == 0);
    assert(wait(dev, &wi, 500000000u) == VK_SUCCESS);
    assert(pthread_join(thread, NULL) == 0);
    assert(wait(dev, &wi, UINT64_MAX) == VK_SUCCESS);
    /* A rejected signal must be reported to the submitting thread, never
     * discarded in an unrelated later batch before its consumer waits. */
    value = 2;
    mock->reject_signal_submit = true;
    VkTimelineSemaphoreSubmitInfo timeline = {.sType = VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO,
        .signalSemaphoreValueCount = 1, .pSignalSemaphoreValues = &value};
    VkSubmitInfo submit_info = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .pNext = &timeline,
        .signalSemaphoreCount = 1, .pSignalSemaphores = &worker.semaphore};
    PFN_vkQueueSubmit submit = (PFN_vkQueueSubmit)get(dev, "vkQueueSubmit");
    assert(submit(queue, 1, &submit_info, VK_NULL_HANDLE) == VK_ERROR_OUT_OF_DEVICE_MEMORY);
    VkSemaphoreSubmitInfo signal = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_SUBMIT_INFO,
        .semaphore = worker.semaphore, .value = value, .stageMask = VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT};
    VkSubmitInfo2 submit_info2 = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO_2,
        .signalSemaphoreInfoCount = 1, .pSignalSemaphoreInfos = &signal};
    PFN_vkQueueSubmit2 submit2 = (PFN_vkQueueSubmit2)get(dev, "vkQueueSubmit2");
    assert(submit2(queue, 1, &submit_info2, VK_NULL_HANDLE) == VK_ERROR_OUT_OF_DEVICE_MEMORY);
    mock->reject_signal_submit = false;
    assert(wait(dev, &wi, 0) == VK_TIMEOUT);
    destroy(dev, worker.semaphore, NULL);
    puts("PASS test_concurrent_timeline_signal");
}

static void test_mapped_readback(MockHostState *mock, VkDevice dev, VkQueue queue,
                                 VkDeviceMemory mem, uint8_t *pixels, PFN_vkGetDeviceProcAddr get) {
    PFN_vkCreateBuffer create = (PFN_vkCreateBuffer)get(dev, "vkCreateBuffer");
    PFN_vkBindBufferMemory bind = (PFN_vkBindBufferMemory)get(dev, "vkBindBufferMemory");
    PFN_vkDestroyBuffer destroy = (PFN_vkDestroyBuffer)get(dev, "vkDestroyBuffer");
    PFN_vkGetSemaphoreCounterValue counter = (PFN_vkGetSemaphoreCounterValue)get(dev, "vkGetSemaphoreCounterValue");
    PFN_vkWaitSemaphores wait = (PFN_vkWaitSemaphores)get(dev, "vkWaitSemaphores");
    PFN_vkQueueSubmit submit = (PFN_vkQueueSubmit)get(dev, "vkQueueSubmit");
    PFN_vkCreateSemaphore make_sem = (PFN_vkCreateSemaphore)get(dev, "vkCreateSemaphore");
    PFN_vkDestroySemaphore free_sem = (PFN_vkDestroySemaphore)get(dev, "vkDestroySemaphore");
    VkSemaphoreTypeCreateInfo type = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_TYPE_CREATE_INFO,
                                      .semaphoreType = VK_SEMAPHORE_TYPE_TIMELINE};
    VkSemaphoreCreateInfo ci = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO, .pNext = &type};
    VkSemaphore sem;
    assert(make_sem(dev, &ci, NULL, &sem) == VK_SUCCESS);
    VkBufferCreateInfo buffer_info = {.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .size = 8192, .usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT};
    VkBuffer buf;
    assert(create(dev, &buffer_info, NULL, &buf) == VK_SUCCESS);
    assert(bind(dev, buf, mem, 0) == VK_SUCCESS);
    uint64_t value = 3, observed = 0;
    VkTimelineSemaphoreSubmitInfo timeline = {.sType = VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO,
        .signalSemaphoreValueCount = 1, .pSignalSemaphoreValues = &value};
    VkSubmitInfo info = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .pNext = &timeline,
        .signalSemaphoreCount = 1, .pSignalSemaphores = &sem};
    assert(submit(queue, 1, &info, VK_NULL_HANDLE) == VK_SUCCESS);
    /* Two completed batches can share one persistently mapped allocation.
     * A query of the earlier completion must not consume the later update. */
    value = 4;
    assert(submit(queue, 1, &info, VK_NULL_HANDLE) == VK_SUCCESS);
    pixels[6] = 0x53;
    mock->mem_store[3] = 0x82;
    mock->timeline_value = 3;
    assert(counter(dev, sem, &observed) == VK_SUCCESS && observed == 3);
    assert(pixels[3] == 0x82 && pixels[6] == 0x53);
    uint32_t reads = mock->seen_inline_read;
    assert(counter(dev, sem, &observed) == VK_SUCCESS && mock->seen_inline_read == reads);
    mock->mem_store[4] = 0xa5;
    mock->timeline_value = 4;
    VkSemaphoreWaitInfo wi = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_WAIT_INFO, .semaphoreCount = 1,
                              .pSemaphores = &sem, .pValues = &value};
    assert(wait(dev, &wi, 0) == VK_SUCCESS);
    assert(pixels[4] == 0xa5 && pixels[6] == 0x53);
    /* The next GPU result is not in the shadow yet. Uploading a nearby
     * uniform in the same page must leave that result untouched. */
    mock->mem_store[11] = 0x91;
    pixels[16] = 0x87;
    uint64_t before_upload = mock->uploaded_bytes;
    value = 5;
    assert(submit(queue, 1, &info, VK_NULL_HANDLE) == VK_SUCCESS);
    assert(mock->mem_store[3] == 0x82 && mock->mem_store[4] == 0xa5 && mock->mem_store[6] == 0x53);
    assert(mock->mem_store[11] == 0x91 && mock->mem_store[16] == 0x87);
    assert(mock->uploaded_bytes - before_upload == 2u); /* bytes 6 and 16 only */
    /* Diagnostic reads must never turn an unfinished signal into success.
     * The mock accepts submit 5 while its completed counter stays at 4. */
    int logs[2], saved = dup(STDERR_FILENO);
    assert(saved >= 0 && pipe(logs) == 0);
    assert(dup2(logs[1], STDERR_FILENO) >= 0);
    close(logs[1]);
    VkResult pending = wait(dev, &wi, 1200000000ull);
    fflush(stderr);
    assert(dup2(saved, STDERR_FILENO) >= 0);
    close(saved);
    char receipt[2048] = {0};
    assert(read(logs[0], receipt, sizeof(receipt) - 1) > 0);
    close(logs[0]);
    assert(pending == VK_TIMEOUT);
    assert(strstr(receipt, "signal=5 same=1 commands=0 result=0"));
    assert(strstr(receipt, "timeline target=5 current=4 sem="));
    assert(strstr(receipt, "@g73 count=1"));
    assert(strstr(receipt, "@g73 vr=0"));
    mock->timeline_value = value;
    assert(wait(dev, &wi, 0) == VK_SUCCESS);

    /* A WSI copy owns a private staging buffer and fence. It must not
     * publish the next Mesa upload or read a different GPU job's mapping. */
    PFN_vkCreateSwapchainKHR create_sc = (PFN_vkCreateSwapchainKHR)get(dev, "vkCreateSwapchainKHR");
    PFN_vkDestroySwapchainKHR destroy_sc = (PFN_vkDestroySwapchainKHR)get(dev, "vkDestroySwapchainKHR");
    PFN_vkAcquireNextImageKHR acquire = (PFN_vkAcquireNextImageKHR)get(dev, "vkAcquireNextImageKHR");
    PFN_vkQueuePresentKHR present = (PFN_vkQueuePresentKHR)get(dev, "vkQueuePresentKHR");
    VkSwapchainCreateInfoKHR sci = {.sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR,
        .minImageCount = 2, .imageFormat = VK_FORMAT_B8G8R8A8_UNORM, .imageExtent = {16, 16},
        .imageArrayLayers = 1, .imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT};
    VkSwapchainKHR chain;
    assert(create_sc(dev, &sci, NULL, &chain) == VK_SUCCESS);
    VkSemaphore acquired;
    ci.pNext = NULL;
    assert(make_sem(dev, &ci, NULL, &acquired) == VK_SUCCESS);
    uint32_t index, writes = mock->seen_mem_write;
    reads = mock->seen_inline_read;
    pixels[18] = 0x65;
    mock->mem_store[19] = 0xab;
    VkResult result = VK_NOT_READY;
    VkPresentInfoKHR pi = {.sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
        .waitSemaphoreCount = 1, .pWaitSemaphores = &acquired,
        .swapchainCount = 1, .pSwapchains = &chain, .pImageIndices = &index, .pResults = &result};
    assert(acquire(dev, chain, UINT64_MAX, acquired, VK_NULL_HANDLE, &index) == VK_SUCCESS);
    mock->reject_signal_submit = true;
    mock->fail_next_fence_wait = true;
    assert(present(queue, &pi) == VK_ERROR_OUT_OF_DEVICE_MEMORY && result == VK_ERROR_OUT_OF_DEVICE_MEMORY);
    assert(mock->fail_next_fence_wait && mock->seen_inline_read == reads);
    mock->reject_signal_submit = false;
    mock->fail_next_fence_wait = false;
    assert(present(queue, &pi) == VK_SUCCESS && result == VK_SUCCESS);
    assert(mock->seen_mem_write == writes && mock->seen_inline_read == reads + 1);
    assert(pixels[19] != 0xab && mock->mem_store[18] != 0x65);
    assert(mock->last_submit_wait_count == 1);
    /* Public submit and timeline wait still exchange both changes. */
    value++;
    assert(submit(queue, 1, &info, VK_NULL_HANDLE) == VK_SUCCESS);
    mock->timeline_value = value;
    assert(wait(dev, &wi, 0) == VK_SUCCESS);
    assert(pixels[19] == 0xab && mock->mem_store[18] == 0x65);

    assert(acquire(dev, chain, UINT64_MAX, acquired, VK_NULL_HANDLE, &index) == VK_SUCCESS);
    mock->fail_next_fence_wait = true;
    reads = mock->seen_inline_read;
    assert(present(queue, &pi) == VK_ERROR_DEVICE_LOST && result == VK_ERROR_DEVICE_LOST);
    assert(!mock->fail_next_fence_wait && mock->seen_inline_read == reads);
    destroy_sc(dev, chain, NULL);
    free_sem(dev, acquired, NULL);
    free_sem(dev, sem, NULL);
    destroy(dev, buf, NULL);
    puts("PASS test_mapped_readback");
}

static void test_partial_remap(MockHostState *mock, VkDevice dev, VkFence fence, PFN_vkGetDeviceProcAddr get) {
    PFN_vkAllocateMemory alloc = (PFN_vkAllocateMemory)get(dev, "vkAllocateMemory");
    PFN_vkMapMemory map = (PFN_vkMapMemory)get(dev, "vkMapMemory");
    PFN_vkUnmapMemory unmap = (PFN_vkUnmapMemory)get(dev, "vkUnmapMemory");
    PFN_vkFreeMemory release = (PFN_vkFreeMemory)get(dev, "vkFreeMemory");
    PFN_vkWaitForFences wait = (PFN_vkWaitForFences)get(dev, "vkWaitForFences");
    VkMemoryAllocateInfo info = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
                                 .allocationSize = 8192, .memoryTypeIndex = 1};
    VkDeviceMemory mem;
    assert(alloc(dev, &info, NULL, &mem) == VK_SUCCESS);
    uint8_t expected[8192];
    memset(expected, 0xa5, sizeof(expected));
    memcpy(mock->mem_store, expected, sizeof(expected));
    const struct { uint32_t off, size, fill, sent; } cases[] = {
        {128, 256, 0, 256}, {128, 256, 0, 0}, {4096, 1024, 0, 1024},
        {128, 256, 0, 0},                    /* disjoint remap back */
        {384, 256, 0, 256}, {64, 576, 0, 64}, /* adjacent, then extend left */
        {64, 5056, 0, 3456},                 /* bridge only the remaining gap */
        {64, 5056, 0, 0}, {256, 64, 9, 64}, {256, 64, 0, 64}, {64, 5056, 0, 0},
    };
    uint64_t initial = mock->uploaded_bytes;
    for (size_t i = 0; i < sizeof(cases) / sizeof(cases[0]); ++i) {
        uint32_t off = cases[i].off, size = cases[i].size;
        uint64_t before = mock->uploaded_bytes;
        void *ptr = NULL;
        assert(map(dev, mem, off, size, 0, &ptr) == VK_SUCCESS);
        memset(ptr, cases[i].fill, size);
        memset(expected + off, cases[i].fill, size);
        unmap(dev, mem);
        assert(wait(dev, 1, &fence, VK_TRUE, UINT64_MAX) == VK_SUCCESS);
        assert(!memcmp(mock->mem_store, expected, sizeof(expected)));
        assert(mock->uploaded_bytes - before == cases[i].sent);
    }
    printf("PASS test_partial_remap uploaded=%llu initial=5056 changes=128\n",
           (unsigned long long)(mock->uploaded_bytes - initial));
    release(dev, mem, NULL);
}

static void test_batch_rpc_coalescing_and_dirty_page_skip(void) {
    MockHostState mock;
    mock_host_start(&mock, false, NULL, false);
    mock.enable_batch_rpc = true;

    char port_s[16];
    snprintf(port_s, sizeof(port_s), "%d", mock.port);
    clear_vk_env();
    setenv("ORCHESTELLA_VK_WAYLAND_TRACE", "1", 1);
    setenv("ORCHESTELLA_VK_HOST", "127.0.0.1", 1);
    setenv("ORCHESTELLA_VK_PORT", port_s, 1);
    setenv("ORCHESTELLA_VK_TOKEN", TEST_TOKEN, 1);

    PFN_vkCreateInstance fn_ci = (PFN_vkCreateInstance)vk_icdGetInstanceProcAddr(VK_NULL_HANDLE, "vkCreateInstance");
    VkInstanceCreateInfo ici = { .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO };
    VkInstance inst = VK_NULL_HANDLE;
    assert(fn_ci(&ici, NULL, &inst) == VK_SUCCESS);

    PFN_vkEnumeratePhysicalDevices fn_epd = (PFN_vkEnumeratePhysicalDevices)vk_icdGetInstanceProcAddr(inst, "vkEnumeratePhysicalDevices");
    uint32_t cnt = 1u;
    VkPhysicalDevice pd = VK_NULL_HANDLE;
    assert(fn_epd(inst, &cnt, &pd) == VK_SUCCESS);

    PFN_vkCreateDevice fn_cd = (PFN_vkCreateDevice)vk_icdGetInstanceProcAddr(inst, "vkCreateDevice");
    float prio = 1.0f;
    VkDeviceQueueCreateInfo dqci = { .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, .queueCount = 1u, .pQueuePriorities = &prio };
    VkDeviceCreateInfo dci = { .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO, .queueCreateInfoCount = 1u, .pQueueCreateInfos = &dqci };
    VkDevice dev = VK_NULL_HANDLE;
    assert(fn_cd(pd, &dci, NULL, &dev) == VK_SUCCESS);

    PFN_vkGetDeviceProcAddr fn_gdpa = (PFN_vkGetDeviceProcAddr)vk_icdGetInstanceProcAddr(inst, "vkGetDeviceProcAddr");
    PFN_vkGetDeviceQueue fn_gdq = (PFN_vkGetDeviceQueue)fn_gdpa(dev, "vkGetDeviceQueue");
    PFN_vkCreateCommandPool fn_ccp = (PFN_vkCreateCommandPool)fn_gdpa(dev, "vkCreateCommandPool");
    PFN_vkAllocateCommandBuffers fn_acb = (PFN_vkAllocateCommandBuffers)fn_gdpa(dev, "vkAllocateCommandBuffers");
    PFN_vkBeginCommandBuffer fn_bcb = (PFN_vkBeginCommandBuffer)fn_gdpa(dev, "vkBeginCommandBuffer");
    PFN_vkEndCommandBuffer fn_ecb = (PFN_vkEndCommandBuffer)fn_gdpa(dev, "vkEndCommandBuffer");
    PFN_vkResetCommandBuffer fn_rcb = (PFN_vkResetCommandBuffer)fn_gdpa(dev, "vkResetCommandBuffer");
    PFN_vkCmdBeginRendering fn_br = (PFN_vkCmdBeginRendering)fn_gdpa(dev, "vkCmdBeginRendering");
    PFN_vkCmdEndRendering fn_er = (PFN_vkCmdEndRendering)fn_gdpa(dev, "vkCmdEndRendering");
    PFN_vkAllocateMemory fn_am = (PFN_vkAllocateMemory)fn_gdpa(dev, "vkAllocateMemory");
    PFN_vkMapMemory fn_mm = (PFN_vkMapMemory)fn_gdpa(dev, "vkMapMemory");
    PFN_vkUnmapMemory fn_um = (PFN_vkUnmapMemory)fn_gdpa(dev, "vkUnmapMemory");
    PFN_vkFlushMappedMemoryRanges fn_fl = (PFN_vkFlushMappedMemoryRanges)fn_gdpa(dev, "vkFlushMappedMemoryRanges");
    PFN_vkCreateFence fn_cf = (PFN_vkCreateFence)fn_gdpa(dev, "vkCreateFence");
    PFN_vkResetFences fn_rf = (PFN_vkResetFences)fn_gdpa(dev, "vkResetFences");
    PFN_vkQueueSubmit fn_qs = (PFN_vkQueueSubmit)fn_gdpa(dev, "vkQueueSubmit");
    PFN_vkWaitForFences fn_wf = (PFN_vkWaitForFences)fn_gdpa(dev, "vkWaitForFences");
    PFN_vkCreateBuffer fn_cb = (PFN_vkCreateBuffer)fn_gdpa(dev, "vkCreateBuffer");
    PFN_vkDestroyBuffer fn_db = (PFN_vkDestroyBuffer)fn_gdpa(dev, "vkDestroyBuffer");
    PFN_vkDestroyFence fn_df = (PFN_vkDestroyFence)fn_gdpa(dev, "vkDestroyFence");
    PFN_vkFreeMemory fn_fm = (PFN_vkFreeMemory)fn_gdpa(dev, "vkFreeMemory");
    PFN_vkDestroyDevice fn_dd = (PFN_vkDestroyDevice)fn_gdpa(dev, "vkDestroyDevice");
    PFN_vkDestroyInstance fn_di = (PFN_vkDestroyInstance)vk_icdGetInstanceProcAddr(inst, "vkDestroyInstance");

    VkQueue q = VK_NULL_HANDLE;
    fn_gdq(dev, 0u, 0u, &q);
    VkCommandPool cp = VK_NULL_HANDLE;
    VkCommandPoolCreateInfo cpci = { .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT };
    assert(fn_ccp(dev, &cpci, NULL, &cp) == VK_SUCCESS);
    VkCommandBuffer cmd = VK_NULL_HANDLE;
    VkCommandBufferAllocateInfo cbai = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, .commandPool = cp, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = 1u };
    assert(fn_acb(dev, &cbai, &cmd) == VK_SUCCESS);
    VkMemoryAllocateInfo mai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = 8192u, .memoryTypeIndex = 1u };
    VkDeviceMemory mem = VK_NULL_HANDLE;
    assert(fn_am(dev, &mai, NULL, &mem) == VK_SUCCESS);
    VkFence fence = VK_NULL_HANDLE;
    VkFenceCreateInfo fci = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
    assert(fn_cf(dev, &fci, NULL, &fence) == VK_SUCCESS);
    VkBufferCreateInfo bci = { .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO, .size = 1024u, .usage = VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT };
    VkBuffer buf = VK_NULL_HANDLE;
    assert(fn_cb(dev, &bci, NULL, &buf) == VK_SUCCESS);

    test_partial_remap(&mock, dev, fence, fn_gdpa);
    uint32_t writes_before = mock.seen_mem_write;
    void *ptr = NULL;
    assert(fn_mm(dev, mem, 0u, 8192u, 0u, &ptr) == VK_SUCCESS);
    /* A recycled allocation can contain arbitrary bytes. The first page
     * contains valid zero values, including a transparent black shadow. */
    memset(mock.mem_store, 0xff, 4096u);
    memset(ptr, 0x3Cu, 8192u);
    memset(ptr, 0, 4096u);
    VkMappedMemoryRange mmr = { .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, .memory = mem, .offset = 0u, .size = 8192u };

    uint32_t rpc_before = mock.total_rpc_packets;

    /* 1. Queued operations: Flush #1, Flush #2 (identical -> dirty-page skipped!), ResetCmdBuf, EndCmdBuf, ResetFences, QueueSubmit */
    assert(fn_fl(dev, 1u, &mmr) == VK_SUCCESS);
    assert(fn_fl(dev, 1u, &mmr) == VK_SUCCESS); /* identical contents -> OP_MEM_WRITE skipped */
    assert(fn_rcb(cmd, 0u) == VK_SUCCESS);
    VkCommandBufferBeginInfo cbbi = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
    assert(fn_bcb(cmd, &cbbi) == VK_SUCCESS);
    VkRenderingAttachmentInfo ratt = { .sType = VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO, .imageLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL };
    VkRenderingInfo rinfo = { .sType = VK_STRUCTURE_TYPE_RENDERING_INFO, .layerCount = 1u, .colorAttachmentCount = 1u, .pColorAttachments = &ratt };
    fn_br(cmd, &rinfo);
    fn_er(cmd);
    assert(fn_ecb(cmd) == VK_SUCCESS);
    assert(fn_rf(dev, 1u, &fence) == VK_SUCCESS);
    VkSubmitInfo si = { .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1u, .pCommandBuffers = &cmd };
    assert(fn_qs(q, 1u, &si, fence) == VK_SUCCESS);
    assert(fn_wf(dev, 1u, &fence, VK_TRUE, UINT64_MAX) == VK_SUCCESS);

    uint32_t rpc_after_frame = mock.total_rpc_packets - rpc_before;
    assert(memcmp(mock.mem_store, ptr, 8192u) == 0);
    assert(mock.seen_mem_write - writes_before == 1u);
    assert(mock.seen_batch_rpcs >= 1u);
    assert(mock.seen_batched_inner_ops >= 4u);
    /* ResetCmdBuf + EndCmdBuf + MemWrite + FlushRanges*2 + ResetFences + QueueSubmit + WaitForFences = 8 ops -> coalesced into 1 RPC packet */
    assert(rpc_after_frame == 1u);

    /* Mutate second page only -> second Flush emits exactly 1 more OP_MEM_WRITE */
    ((uint8_t *)ptr)[4096] ^= 0xFFu;
    assert(fn_fl(dev, 1u, &mmr) == VK_SUCCESS);
    assert(fn_wf(dev, 1u, &fence, VK_TRUE, UINT64_MAX) == VK_SUCCESS);
    assert(mock.seen_mem_write - writes_before == 2u);

    test_concurrent_timeline_signal(&mock, dev, q, fn_gdpa);
    test_mapped_readback(&mock, dev, q, mem, ptr, fn_gdpa);

    /* Destroy/Free queued and flushed on DeviceWaitIdle / DestroyDevice */
    fn_um(dev, mem);
    fn_db(dev, buf, NULL);
    fn_df(dev, fence, NULL);
    fn_fm(dev, mem, NULL);
    fn_dd(dev, NULL);
    fn_di(inst, NULL);
    mock_host_stop(&mock);
    clear_vk_env();
    printf("PASS test_batch_rpc_coalescing_and_dirty_page_skip (rpc_frame=%u, batched_ops=%u)\n",
           rpc_after_frame, mock.seen_batched_inner_ops);
}

static void test_host_composite_zero_readback_and_wl_shm_fallback(void) {
    MockHostState mock;
    mock_host_start(&mock, false, NULL, false);
    mock.enable_batch_rpc = true;
    mock.enable_host_composite = true;
    mock.auto_retire_on_present = true;

    char port_s[16];
    snprintf(port_s, sizeof(port_s), "%d", mock.port);
    clear_vk_env();
    setenv("ORCHESTELLA_VK_HOST", "127.0.0.1", 1);
    setenv("ORCHESTELLA_VK_PORT", port_s, 1);
    setenv("ORCHESTELLA_VK_TOKEN", TEST_TOKEN, 1);

    PFN_vkCreateInstance fn_ci = (PFN_vkCreateInstance)vk_icdGetInstanceProcAddr(VK_NULL_HANDLE, "vkCreateInstance");
    VkInstanceCreateInfo ici = { .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO };
    VkInstance inst = VK_NULL_HANDLE;
    assert(fn_ci(&ici, NULL, &inst) == VK_SUCCESS);

    PFN_vkEnumeratePhysicalDevices fn_epd = (PFN_vkEnumeratePhysicalDevices)vk_icdGetInstanceProcAddr(inst, "vkEnumeratePhysicalDevices");
    uint32_t cnt = 1u;
    VkPhysicalDevice pd = VK_NULL_HANDLE;
    assert(fn_epd(inst, &cnt, &pd) == VK_SUCCESS);

    PFN_vkCreateDevice fn_cd = (PFN_vkCreateDevice)vk_icdGetInstanceProcAddr(inst, "vkCreateDevice");
    float prio = 1.0f;
    VkDeviceQueueCreateInfo dqci = { .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, .queueCount = 1u, .pQueuePriorities = &prio };
    VkDeviceCreateInfo dci = { .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO, .queueCreateInfoCount = 1u, .pQueueCreateInfos = &dqci };
    VkDevice dev = VK_NULL_HANDLE;
    assert(fn_cd(pd, &dci, NULL, &dev) == VK_SUCCESS);

    PFN_vkGetDeviceProcAddr fn_gdpa = (PFN_vkGetDeviceProcAddr)vk_icdGetInstanceProcAddr(inst, "vkGetDeviceProcAddr");
    PFN_vkGetDeviceQueue fn_gdq = (PFN_vkGetDeviceQueue)fn_gdpa(dev, "vkGetDeviceQueue");
    PFN_vkCreateSwapchainKHR fn_csc = (PFN_vkCreateSwapchainKHR)fn_gdpa(dev, "vkCreateSwapchainKHR");
    PFN_vkDestroySwapchainKHR fn_dsc = (PFN_vkDestroySwapchainKHR)fn_gdpa(dev, "vkDestroySwapchainKHR");
    PFN_vkAcquireNextImageKHR fn_ani = (PFN_vkAcquireNextImageKHR)fn_gdpa(dev, "vkAcquireNextImageKHR");
    PFN_vkQueuePresentKHR fn_qp = (PFN_vkQueuePresentKHR)fn_gdpa(dev, "vkQueuePresentKHR");
    PFN_vkCreateSemaphore fn_csem = (PFN_vkCreateSemaphore)fn_gdpa(dev, "vkCreateSemaphore");
    PFN_vkDestroySemaphore fn_dsem = (PFN_vkDestroySemaphore)fn_gdpa(dev, "vkDestroySemaphore");
    PFN_vkQueueSubmit fn_qs = (PFN_vkQueueSubmit)fn_gdpa(dev, "vkQueueSubmit");
    PFN_vkDeviceWaitIdle fn_dwi = (PFN_vkDeviceWaitIdle)fn_gdpa(dev, "vkDeviceWaitIdle");
    PFN_vkDestroyDevice fn_dd = (PFN_vkDestroyDevice)fn_gdpa(dev, "vkDestroyDevice");
    PFN_vkDestroyInstance fn_di = (PFN_vkDestroyInstance)vk_icdGetInstanceProcAddr(inst, "vkDestroyInstance");

    VkQueue q = VK_NULL_HANDLE;
    fn_gdq(dev, 0u, 0u, &q);
    VkSemaphore sem = VK_NULL_HANDLE;
    VkSemaphoreCreateInfo semci = { .sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO };
    assert(fn_csem(dev, &semci, NULL, &sem) == VK_SUCCESS);

    VkSwapchainCreateInfoKHR scci = {
        .sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR,
        .minImageCount = 3u,
        .imageFormat = VK_FORMAT_B8G8R8A8_UNORM,
        .imageExtent = { 64u, 64u },
        .imageArrayLayers = 1u,
        .imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
    };
    VkSwapchainKHR sc = VK_NULL_HANDLE;
    assert(fn_csc(dev, &scci, NULL, &sc) == VK_SUCCESS);
    assert(mock.seen_compositor_surface_ctrl >= 1u);

    /* Present 4 frames cleanly -> zero readback, zero-RPC AcquireNextImageKHR, retire piggybacked */
    uint32_t rpc_loop_start = mock.total_rpc_packets;
    for (uint32_t frame = 0u; frame < 4u; ++frame) {
        uint32_t idx = UINT32_MAX;
        uint32_t rpc_pre = mock.total_rpc_packets;
        assert(fn_ani(dev, sc, UINT64_MAX, sem, VK_NULL_HANDLE, &idx) == VK_SUCCESS);
        assert(idx < 3u);
        assert(mock.total_rpc_packets == rpc_pre); /* Zero-RPC AcquireNextImageKHR! */

        VkPipelineStageFlags wait_stage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
        VkSubmitInfo si = {
            .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
            .waitSemaphoreCount = 1u, .pWaitSemaphores = &sem, .pWaitDstStageMask = &wait_stage,
        };
        assert(fn_qs(q, 1u, &si, VK_NULL_HANDLE) == VK_SUCCESS);

        VkPresentInfoKHR pi = {
            .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
            .swapchainCount = 1u, .pSwapchains = &sc, .pImageIndices = &idx,
        };
        assert(fn_qp(q, &pi) == VK_SUCCESS);
    }
    assert(mock.seen_queue_present_composite == 4u);
    assert(mock.seen_cmd_copy_i2b_v1 == 0u);
    /* 4 frames x 1 batched RPC (coalesced sem signal + QueueSubmit + QueuePresentComposite) == 4 RPCs total */
    assert(mock.total_rpc_packets - rpc_loop_start == 4u);

    /* Verify unbusy/round-robin zero-RPC acquisition across all 3 slots without blocking */
    uint32_t held[3] = { 99u, 99u, 99u };
    uint32_t rpc_pre_held = mock.total_rpc_packets;
    assert(fn_ani(dev, sc, 0u, VK_NULL_HANDLE, VK_NULL_HANDLE, &held[0]) == VK_SUCCESS && held[0] < 3u);
    assert(fn_ani(dev, sc, 0u, VK_NULL_HANDLE, VK_NULL_HANDLE, &held[1]) == VK_SUCCESS && held[1] < 3u);
    assert(fn_ani(dev, sc, 0u, VK_NULL_HANDLE, VK_NULL_HANDLE, &held[2]) == VK_SUCCESS && held[2] < 3u);
    assert(held[0] != held[1] && held[1] != held[2]);
    assert(mock.total_rpc_packets == rpc_pre_held);

    /* Present held[0] with host failing composite present AFTER consuming wait semaphores:
     * fallback readback must NOT re-wait on already-consumed binary semaphores! */
    mock.fail_next_composite_present = true;
    mock.fail_next_composite_consumed_sems = true;
    mock.last_submit_wait_count = 99u;
    VkPresentInfoKHR pi_fb = {
        .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
        .waitSemaphoreCount = 1u, .pWaitSemaphores = &sem,
        .swapchainCount = 1u, .pSwapchains = &sc, .pImageIndices = &held[0],
    };
    assert(fn_qp(q, &pi_fb) == VK_SUCCESS);
    assert(mock.seen_cmd_copy_i2b_v1 >= 1u);
    assert(mock.last_submit_wait_count == 0u);

    /* Regression: 63 queued ops + pending_acq_sem + tail op must NOT overflow VKREM_MAX_BATCH_OPS (64)
     * or VKREM_MAX_BATCH_BYTES; and FIFO order between pending_acq_sem and queued destroys is preserved. */
    {
        PFN_vkCreateFence fn_cf = (PFN_vkCreateFence)fn_gdpa(dev, "vkCreateFence");
        PFN_vkDestroyFence fn_df = (PFN_vkDestroyFence)fn_gdpa(dev, "vkDestroyFence");
        PFN_vkResetFences fn_rf = (PFN_vkResetFences)fn_gdpa(dev, "vkResetFences");
        VkFenceCreateInfo fci = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
        VkFence f = VK_NULL_HANDLE;
        assert(fn_cf(dev, &fci, NULL, &f) == VK_SUCCESS);
        uint32_t idx_ovf = UINT32_MAX;
        assert(fn_ani(dev, sc, UINT64_MAX, sem, VK_NULL_HANDLE, &idx_ovf) == VK_SUCCESS);
        /* Enqueue 63 ResetFences ops (each batched) -> must split cleanly without hitting >64 ops */
        for (uint32_t k = 0u; k < VKREM_MAX_BATCH_OPS; ++k) {
            assert(fn_rf(dev, 1u, &f) == VK_SUCCESS);
        }
        assert(fn_dwi(dev) == VK_SUCCESS);
        fn_df(dev, f, NULL);
    }

    assert(fn_dwi(dev) == VK_SUCCESS);
    fn_dsc(dev, sc, NULL);
    assert(mock.seen_compositor_surface_ctrl >= 2u);
    fn_dsem(dev, sem, NULL);
    fn_dd(dev, NULL);
    fn_di(inst, NULL);
    mock_host_stop(&mock);
    clear_vk_env();
    printf("PASS test_host_composite_zero_readback_and_wl_shm_fallback\n");
}

static void test_host_composite_4img_slot_mapping_and_transient_not_ready(void) {
    MockHostState mock;
    mock_host_start(&mock, false, NULL, false);
    mock.enable_batch_rpc = true;
    mock.enable_host_composite = true;
    mock.auto_retire_on_present = false;

    char port_s[16];
    snprintf(port_s, sizeof(port_s), "%d", mock.port);
    clear_vk_env();
    setenv("ORCHESTELLA_VK_HOST", "127.0.0.1", 1);
    setenv("ORCHESTELLA_VK_PORT", port_s, 1);
    setenv("ORCHESTELLA_VK_TOKEN", TEST_TOKEN, 1);

    PFN_vkCreateInstance fn_ci = (PFN_vkCreateInstance)vk_icdGetInstanceProcAddr(VK_NULL_HANDLE, "vkCreateInstance");
    VkInstanceCreateInfo ici = { .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO };
    VkInstance inst = VK_NULL_HANDLE;
    assert(fn_ci(&ici, NULL, &inst) == VK_SUCCESS);

    PFN_vkEnumeratePhysicalDevices fn_epd = (PFN_vkEnumeratePhysicalDevices)vk_icdGetInstanceProcAddr(inst, "vkEnumeratePhysicalDevices");
    uint32_t cnt = 1u;
    VkPhysicalDevice pd = VK_NULL_HANDLE;
    assert(fn_epd(inst, &cnt, &pd) == VK_SUCCESS);

    PFN_vkCreateDevice fn_cd = (PFN_vkCreateDevice)vk_icdGetInstanceProcAddr(inst, "vkCreateDevice");
    float prio = 1.0f;
    VkDeviceQueueCreateInfo dqci = { .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, .queueCount = 1u, .pQueuePriorities = &prio };
    VkDeviceCreateInfo dci = { .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO, .queueCreateInfoCount = 1u, .pQueueCreateInfos = &dqci };
    VkDevice dev = VK_NULL_HANDLE;
    assert(fn_cd(pd, &dci, NULL, &dev) == VK_SUCCESS);

    PFN_vkGetDeviceProcAddr fn_gdpa = (PFN_vkGetDeviceProcAddr)vk_icdGetInstanceProcAddr(inst, "vkGetDeviceProcAddr");
    PFN_vkGetDeviceQueue fn_gdq = (PFN_vkGetDeviceQueue)fn_gdpa(dev, "vkGetDeviceQueue");
    PFN_vkCreateSwapchainKHR fn_csc = (PFN_vkCreateSwapchainKHR)fn_gdpa(dev, "vkCreateSwapchainKHR");
    PFN_vkDestroySwapchainKHR fn_dsc = (PFN_vkDestroySwapchainKHR)fn_gdpa(dev, "vkDestroySwapchainKHR");
    PFN_vkAcquireNextImageKHR fn_ani = (PFN_vkAcquireNextImageKHR)fn_gdpa(dev, "vkAcquireNextImageKHR");
    PFN_vkQueuePresentKHR fn_qp = (PFN_vkQueuePresentKHR)fn_gdpa(dev, "vkQueuePresentKHR");
    PFN_vkCreateSemaphore fn_csem = (PFN_vkCreateSemaphore)fn_gdpa(dev, "vkCreateSemaphore");
    PFN_vkDestroySemaphore fn_dsem = (PFN_vkDestroySemaphore)fn_gdpa(dev, "vkDestroySemaphore");
    PFN_vkDeviceWaitIdle fn_dwi = (PFN_vkDeviceWaitIdle)fn_gdpa(dev, "vkDeviceWaitIdle");
    PFN_vkDestroyDevice fn_dd = (PFN_vkDestroyDevice)fn_gdpa(dev, "vkDestroyDevice");
    PFN_vkDestroyInstance fn_di = (PFN_vkDestroyInstance)vk_icdGetInstanceProcAddr(inst, "vkDestroyInstance");

    VkQueue q = VK_NULL_HANDLE;
    fn_gdq(dev, 0u, 0u, &q);
    VkSemaphore sem = VK_NULL_HANDLE;
    VkSemaphoreCreateInfo semci = { .sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO };
    assert(fn_csem(dev, &semci, NULL, &sem) == VK_SUCCESS);

    /* 1. 4-image swapchain vs 3-slot host AHB ring: bit 3 must NOT stick and host slot retirement
     * must accurately clear whichever swapchain image index occupies that host slot. */
    VkSwapchainCreateInfoKHR scci = {
        .sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR,
        .minImageCount = 4u,
        .imageFormat = VK_FORMAT_B8G8R8A8_UNORM,
        .imageExtent = { 64u, 64u },
        .imageArrayLayers = 1u,
        .imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
    };
    VkSwapchainKHR sc = VK_NULL_HANDLE;
    assert(fn_csc(dev, &scci, NULL, &sc) == VK_SUCCESS);

    /* Present images 0, 1, 2 -> occupy host slots 0, 1, 2. */
    for (uint32_t f = 0u; f < 3u; ++f) {
        uint32_t idx = 99u;
        assert(fn_ani(dev, sc, UINT64_MAX, VK_NULL_HANDLE, VK_NULL_HANDLE, &idx) == VK_SUCCESS);
        assert(idx == f);
        VkPresentInfoKHR pi = {
            .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
            .swapchainCount = 1u, .pSwapchains = &sc, .pImageIndices = &idx,
        };
        assert(fn_qp(q, &pi) == VK_SUCCESS);
    }
    /* Acquire image 3 (only free image) and present -> host reuses slot 0 (retiring img 0 -> slot 0 now holds img 3). */
    uint32_t idx3 = 99u;
    assert(fn_ani(dev, sc, UINT64_MAX, VK_NULL_HANDLE, VK_NULL_HANDLE, &idx3) == VK_SUCCESS);
    assert(idx3 == 3u);
    VkPresentInfoKHR pi3 = {
        .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
        .swapchainCount = 1u, .pSwapchains = &sc, .pImageIndices = &idx3,
    };
    assert(fn_qp(q, &pi3) == VK_SUCCESS);

    /* Next acquire MUST pick img 0 (released when host reused slot 0), NOT stuck img 1/2/3! */
    uint32_t next_after_3 = 99u;
    assert(fn_ani(dev, sc, UINT64_MAX, VK_NULL_HANDLE, VK_NULL_HANDLE, &next_after_3) == VK_SUCCESS);
    assert(next_after_3 == 0u);

    /* Present img 0 (host reuses slot 1 -> releases img 1) AND piggyback retire ACK for slot 0 (which holds img 3!). */
    mock.pending_retired_slot_mask = (1u << 0);
    VkPresentInfoKHR pi0 = {
        .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
        .swapchainCount = 1u, .pSwapchains = &sc, .pImageIndices = &next_after_3,
    };
    assert(fn_qp(q, &pi0) == VK_SUCCESS);
    /* Now img 1 and img 3 are FREE while img 0 and img 2 are BUSY.
     * Starting from next_acquire_idx=1: first acquire -> img 1, next acquire -> img 3 (skipping busy img 2)! */
    uint32_t a1 = 99u, a2 = 99u;
    assert(fn_ani(dev, sc, UINT64_MAX, VK_NULL_HANDLE, VK_NULL_HANDLE, &a1) == VK_SUCCESS);
    assert(fn_ani(dev, sc, UINT64_MAX, VK_NULL_HANDLE, VK_NULL_HANDLE, &a2) == VK_SUCCESS);
    assert(a1 == 1u);
    assert(a2 == 3u);
    assert(mock.seen_cmd_copy_i2b_v1 == 0u);

    /* 2. Transient VK_NOT_READY (3 retries) recovers on host composite with ZERO readbacks,
     * and does NOT re-send already-consumed binary wait semaphores on retry. */
    mock.not_ready_remaining = 3u;
    mock.not_ready_consumed_sems = true;
    mock.last_comp_present_wait_count = 99u;
    uint32_t comp_before = mock.seen_queue_present_composite;
    VkPresentInfoKHR pi_retry = {
        .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
        .waitSemaphoreCount = 1u, .pWaitSemaphores = &sem,
        .swapchainCount = 1u, .pSwapchains = &sc, .pImageIndices = &a1,
    };
    assert(fn_qp(q, &pi_retry) == VK_SUCCESS);
    assert(mock.seen_queue_present_composite == comp_before + 4u); /* 3 VK_NOT_READY + 1 VK_SUCCESS */
    assert(mock.last_comp_present_wait_count == 0u); /* consumed on 1st response -> not re-sent */
    assert(mock.seen_cmd_copy_i2b_v1 == 0u);

    /* 3. Single-frame exhausted VK_NOT_READY falls back for that frame ONLY; next frame recovers host composite! */
    const uint32_t max_retries = 5u;
    const uint32_t sustained_limit = 3u;
    mock.not_ready_remaining = max_retries + 1u;
    VkPresentInfoKHR pi_once_fb = {
        .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
        .waitSemaphoreCount = 1u, .pWaitSemaphores = &sem,
        .swapchainCount = 1u, .pSwapchains = &sc, .pImageIndices = &a2,
    };
    assert(fn_qp(q, &pi_once_fb) == VK_SUCCESS);
    assert(mock.seen_cmd_copy_i2b_v1 == 1u); /* fell back for this frame */
    /* Next frame succeeds on host composite again (comp_present was NOT permanently killed!) */
    uint32_t comp_recover_before = mock.seen_queue_present_composite;
    uint32_t idx_rec = 99u;
    assert(fn_ani(dev, sc, UINT64_MAX, VK_NULL_HANDLE, VK_NULL_HANDLE, &idx_rec) == VK_SUCCESS);
    VkPresentInfoKHR pi_rec = {
        .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
        .swapchainCount = 1u, .pSwapchains = &sc, .pImageIndices = &idx_rec,
    };
    assert(fn_qp(q, &pi_rec) == VK_SUCCESS);
    assert(mock.seen_queue_present_composite == comp_recover_before + 1u);
    assert(mock.seen_cmd_copy_i2b_v1 == 1u);

    /* 4. Sustained unrecoverable VK_NOT_READY across 3 consecutive frames permanently downgrades
     * AND immediately emits VKREM_COMP_CTRL_DESTROY so Android tears down any stale AHB layer. */
    uint32_t destroys_before = mock.seen_compositor_surface_destroy;
    mock.not_ready_remaining = 100u;
    for (uint32_t k = 0u; k < sustained_limit; ++k) {
        uint32_t idx_s = 99u;
        assert(fn_ani(dev, sc, UINT64_MAX, VK_NULL_HANDLE, VK_NULL_HANDLE, &idx_s) == VK_SUCCESS);
        VkPresentInfoKHR pi_s = {
            .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
            .swapchainCount = 1u, .pSwapchains = &sc, .pImageIndices = &idx_s,
        };
        assert(fn_qp(q, &pi_s) == VK_SUCCESS);
    }
    assert(mock.seen_compositor_surface_destroy == destroys_before + 1u);
    uint32_t comp_after_downgrade = mock.seen_queue_present_composite;
    uint32_t idx_post = 99u;
    assert(fn_ani(dev, sc, UINT64_MAX, VK_NULL_HANDLE, VK_NULL_HANDLE, &idx_post) == VK_SUCCESS);
    VkPresentInfoKHR pi_post = {
        .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
        .swapchainCount = 1u, .pSwapchains = &sc, .pImageIndices = &idx_post,
    };
    assert(fn_qp(q, &pi_post) == VK_SUCCESS);
    assert(mock.seen_queue_present_composite == comp_after_downgrade); /* Permanently downgraded */

    /* 5. Regression: when an earlier queued op in OP_BATCH_RPC fails before OP_QUEUE_PRESENT_COMPOSITE
     * executes, dev_batch_flush_locked MUST NOT copy the earlier op's sub_flags into tail_out_flags
     * (which would falsely clear waitSemaphoreCount on the retry of OP_QUEUE_PRESENT_COMPOSITE!). */
    {
        PFN_vkCreateFence fn_cf = (PFN_vkCreateFence)fn_gdpa(dev, "vkCreateFence");
        PFN_vkDestroyFence fn_df = (PFN_vkDestroyFence)fn_gdpa(dev, "vkDestroyFence");
        PFN_vkResetFences fn_rf = (PFN_vkResetFences)fn_gdpa(dev, "vkResetFences");
        VkSwapchainKHR sc2 = VK_NULL_HANDLE;
        assert(fn_csc(dev, &scci, NULL, &sc2) == VK_SUCCESS);
        VkFenceCreateInfo fci = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
        VkFence f = VK_NULL_HANDLE;
        assert(fn_cf(dev, &fci, NULL, &f) == VK_SUCCESS);
        uint32_t idx_b = 99u;
        assert(fn_ani(dev, sc2, UINT64_MAX, VK_NULL_HANDLE, VK_NULL_HANDLE, &idx_b) == VK_SUCCESS);
        assert(fn_rf(dev, 1u, &f) == VK_SUCCESS); /* queued in batch_buf before tail present */
        mock.not_ready_remaining = 0u;
        mock.fail_next_reset_fences = true;
        mock.last_comp_present_wait_count = 99u;
        VkPresentInfoKHR pi_b = {
            .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
            .waitSemaphoreCount = 1u, .pWaitSemaphores = &sem,
            .swapchainCount = 1u, .pSwapchains = &sc2, .pImageIndices = &idx_b,
        };
        assert(fn_qp(q, &pi_b) == VK_SUCCESS);
        /* Retry must still pass waitSemaphoreCount=1 since OP_QUEUE_PRESENT_COMPOSITE never ran in attempt 0! */
        assert(mock.last_comp_present_wait_count == 1u);
        fn_dsc(dev, sc2, NULL);
        fn_df(dev, f, NULL);
    }

    assert(fn_dwi(dev) == VK_SUCCESS);
    fn_dsc(dev, sc, NULL);
    fn_dsem(dev, sem, NULL);
    fn_dd(dev, NULL);
    fn_di(inst, NULL);
    mock_host_stop(&mock);
    clear_vk_env();
    printf("PASS test_host_composite_4img_slot_mapping_and_transient_not_ready\n");
}

static void test_wsi_ten_bit_channels(void) {
    assert(wsi_packed_ten(VK_FORMAT_A2R10G10B10_UNORM_PACK32));
    assert(wsi_packed_ten(VK_FORMAT_A2B10G10R10_UNORM_PACK32));
    assert(!wsi_packed_ten(VK_FORMAT_B8G8R8A8_UNORM));
    uint32_t pixels[] = {0xfff00000u, 0xc00003ffu, 0x80100401u, 0x40000000u, 0};
    wsi_unpack_ten((uint8_t *)pixels, 5, VK_FORMAT_A2R10G10B10_UNORM_PACK32, false);
    assert(pixels[0] == 0xffff0000u && pixels[1] == 0xff0000ffu);
    assert(pixels[2] == 0xaa000000u && pixels[3] == 0x55000000u && pixels[4] == 0);
    uint32_t amber = 1023u | (512u << 10);
    wsi_unpack_ten((uint8_t *)&amber, 1, VK_FORMAT_A2B10G10R10_UNORM_PACK32, true);
    assert(amber == 0xffff8000u);
    for (uint32_t i = 0; i <= 255; ++i) {
        uint32_t channel = (i * 1023u + 127u) / 255u;
        uint32_t gray = channel | (channel << 10) | (channel << 20);
        wsi_unpack_ten((uint8_t *)&gray, 1, VK_FORMAT_A2R10G10B10_UNORM_PACK32, true);
        assert(gray == (0xff000000u | i * 0x10101u));
    }
    puts("PASS test_wsi_ten_bit_channels");
}

int main(void) {
    test_wsi_ten_bit_channels();
    test_config_auto_discovery();
    test_icd_loader_negotiation_and_extensions();
    test_protocol_v2_opcodes_and_wsi_filtering(false);
    test_protocol_v2_opcodes_and_wsi_filtering(true);
    test_hostfs_bulk_transfer_and_device_lost();
    test_batch_rpc_coalescing_and_dirty_page_skip();
    test_host_composite_zero_readback_and_wl_shm_fallback();
    test_host_composite_4img_slot_mapping_and_transient_not_ready();
    printf("ALL_GUEST_ICD_TESTS_PASSED\n");
    return 0;
}
