/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Orchestella Production Guest Linux ARM64 Vulkan ICD (libvulkan_orchestella.so).
 * Standard Khronos Vulkan Loader ICD v5, Protocol v2 over passt TCP + optional hostfs
 * bulk transfer, with Guest-Side Wayland WSI (lazy dlopen libwayland-client.so.0). */
#define _GNU_SOURCE
#define VK_NO_PROTOTYPES
#define VK_USE_PLATFORM_WAYLAND_KHR

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stddef.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>
#include <vulkan/vk_icd.h>
#include <vulkan/vulkan.h>

#include "generated/vk_remoting_ext_allowlist_gen.h"
#include "generated/vk_remoting_pnext_gen.h"
#include "src/vk_remoting_proto.h"
#include "uml_vk_config.h"

#define ICD_EXPORT __attribute__((visibility("default")))

static bool        g_icd_debug = false;
static atomic_uint g_icd_hostfs_seq = 0u;

static uint32_t icd_next_hostfs_seq(void) {
    uint32_t cur = atomic_fetch_add(&g_icd_hostfs_seq, 1u);
    uint32_t pid_prefix = ((uint32_t)getpid() & 0xFFFFu) << 16;
    return pid_prefix | ((cur + 1u) & 0xFFFFu);
}

typedef struct IcdInstance IcdInstance;
typedef struct IcdPhysDev  IcdPhysDev;
typedef struct IcdDevice   IcdDevice;
typedef struct IcdQueue    IcdQueue;
typedef struct IcdCmdBuf   IcdCmdBuf;
typedef struct IcdRetiredWsi IcdRetiredWsi;

typedef struct SyncedSpan {
    uint64_t begin, end;
    struct SyncedSpan *next;
} SyncedSpan;

typedef struct IcdMem {
    uint64_t       remote_id;
    uint64_t       size;
    uint32_t       mem_type;
    bool           is_host_visible;
    bool           is_host_coherent;
    bool           mapped;
    uint64_t       mapped_offset;
    uint64_t       mapped_size;
    bool           gpu_dirty;
    bool           can_gpu_write;
    SyncedSpan    *synced;
    uint8_t       *shadow;
    uint8_t       *last_synced;
    struct IcdMem *next;
} IcdMem;

typedef struct IcdBufMeta {
    uint64_t           remote_id;
    VkBufferUsageFlags usage;
    struct IcdBufMeta *next;
} IcdBufMeta;

typedef struct IcdDescTemplate {
    uint64_t                         handle_id;
    uint64_t                         remote_id;
    size_t                           data_size;
    VkDescriptorUpdateTemplateType   templateType;
    VkPipelineBindPoint              pipelineBindPoint;
    VkPipelineLayout                 pipelineLayout;
    uint32_t                         set;
    uint32_t                         entryCount;
    VkDescriptorUpdateTemplateEntry *entries;
    struct IcdDescTemplate          *next;
} IcdDescTemplate;

struct IcdInstance {
    VK_LOADER_DATA  loader_data;
    uint64_t        remote_id;
    int             fd;
    bool            lost;
    bool            host_supports_hostfs;
    bool            host_supports_pipeline_rendering;
    bool            host_supports_depth_clip;
    bool            host_supports_host_composite;
    bool            host_supports_batch_rpc;
    bool            host_supports_async_present;
    bool            enable_host_composite;
    atomic_bool     hostfs_read_ok;
    uint32_t        negotiated_version;
    uint32_t        rpc_timeout_ms;
    uint32_t        teardown_rpc_timeout_ms;
    char            hostfs_dir[512];
    pthread_mutex_t lock;
    pthread_mutex_t phys_lock;
    IcdPhysDev     *phys_devs;
    uint32_t        phys_dev_count;
};

struct IcdPhysDev {
    VK_LOADER_DATA                   loader_data;
    uint64_t                         remote_id;
    IcdInstance                     *inst;
    VkPhysicalDeviceMemoryProperties mem_props;
    bool                             has_mem_props;
};

typedef struct IcdSemMeta {
    uint64_t           handle_id;
    bool               is_timeline;
    uint64_t           last_signal_val;
    uint64_t           last_wait_val;
    struct IcdSemMeta *next;
} IcdSemMeta;

typedef struct {
    uint64_t wait_value, signal_value;
    VkSemaphore wait_sem, signal_sem;
    uint32_t commands, seq;
    uint8_t  op_kind; /* 1=legacy, 2=sync2, 3=wsi_rb, 4=wsi_acq */
    bool     timeline;
    VkResult result;
} SubmitTrace;

#define SUBMIT_HISTORY 32u

struct IcdDevice {
    VK_LOADER_DATA   loader_data;
    uint64_t         remote_id;
    uint32_t         trace_generation;
    IcdInstance     *inst;
    IcdPhysDev      *phys;
    uint32_t         primary_qf;
    bool             host_composite_enabled;
    bool             batch_rpc_enabled;
    bool             async_present_enabled;
    bool             trace_wayland;
    bool             trace_regions;
    bool             perf_trace;
    bool             scene_trace;
    atomic_bool      descriptor_failed;
    atomic_uint      traced_submits;
    atomic_ullong    submit_epoch;
    atomic_ullong    perf_rpc_count;
    atomic_ullong    perf_batch_ops;
    atomic_ullong    perf_mem_write_bytes;
    atomic_ullong    perf_mem_read_bytes;
    atomic_ullong    perf_mem_write_calls;
    atomic_ullong    perf_mem_read_calls;
    atomic_uint      perf_resize_rebuilds;
    uint64_t         wsi_destroy_wait_ns;
    uint64_t         wsi_teardown_budget_ns;
    uint64_t         wsi_present_wait_ns;
    bool             in_teardown;
    uint32_t         retired_wsi_count;
    IcdRetiredWsi   *retired_wsi;
    pthread_mutex_t  diag_lock;
    uint32_t         last_ok_seq;
    uint8_t          last_ok_kind;
    uint64_t         last_ok_signal_val;
    uint32_t         last_ok_cmds;
    uint32_t         first_fail_seq;
    VkResult         first_fail_vr;
    char             first_fail_op[24];
    char             first_fail_stage[24];
    SubmitTrace      recent[SUBMIT_HISTORY]; /* diagnostic only, under batch_lock */
    pthread_mutex_t  batch_lock;
    RemBuf           batch_buf;
    uint32_t         batch_count;
    uint64_t         pending_acq_sem;
    uint64_t         pending_acq_queue_id;
    pthread_mutex_t  mem_lock;
    VkSemaphore      observed_semaphore;
    uint64_t         observed_value;
    uint64_t         observed_epoch;
    IcdMem          *mems;
    IcdBufMeta      *bufs;
    IcdSemMeta      *sems;
    IcdDescTemplate *templates;
    uint64_t         next_local_tpl_id;
    IcdQueue        *queues;
    IcdCmdBuf       *cmd_bufs;
};

static const char *submit_kind_name(uint8_t kind) {
    switch (kind) {
    case 2u: return "sync2";
    case 3u: return "wsi_rb";
    case 4u: return "wsi_acq";
    default: return "legacy";
    }
}

static void icd_record_first_fail(IcdDevice *dev, const char *op, const char *stage,
                                  uint32_t seq, VkResult vr) {
    if (!dev || vr == VK_SUCCESS) return;
    bool emit = false;
    pthread_mutex_lock(&dev->diag_lock);
    if (dev->first_fail_vr == VK_SUCCESS) {
        dev->first_fail_vr = vr;
        dev->first_fail_seq = seq;
        snprintf(dev->first_fail_op, sizeof(dev->first_fail_op), "%s", op ? op : "unknown");
        snprintf(dev->first_fail_stage, sizeof(dev->first_fail_stage), "%s", stage ? stage : "unknown");
        emit = dev->trace_wayland;
    }
    pthread_mutex_unlock(&dev->diag_lock);
    if (emit) {
        fprintf(stderr, "[uml-vk] first_fail op=%s stage=%s seq=%u vr=%d\n",
                op ? op : "unknown", stage ? stage : "unknown", seq, (int)vr);
    }
}

static void icd_record_last_ok(IcdDevice *dev, uint8_t kind, uint32_t seq,
                               uint64_t signal_val, uint32_t cmds) {
    if (!dev) return;
    pthread_mutex_lock(&dev->diag_lock);
    dev->last_ok_seq = seq;
    dev->last_ok_kind = kind;
    dev->last_ok_signal_val = signal_val;
    dev->last_ok_cmds = cmds;
    pthread_mutex_unlock(&dev->diag_lock);
}

static bool dev_is_timeline_sem_locked(IcdDevice *dev, VkSemaphore sem) {
    uint64_t id = (uint64_t)sem;
    for (IcdSemMeta *sm = dev->sems; sm; sm = sm->next) {
        if (sm->handle_id == id) return sm->is_timeline;
    }
    return false;
}

static bool is_supported_device_ext(const IcdInstance *inst, const char *name) {
    if (!name) return false;
    /* Old hosts drop both pipeline chains. Zink must keep doing its own
     * clip-space conversion unless the peer can preserve them. */
    if (!inst->host_supports_depth_clip &&
        (!strcmp(name, VK_EXT_DEPTH_CLIP_ENABLE_EXTENSION_NAME) ||
         !strcmp(name, VK_EXT_DEPTH_CLIP_CONTROL_EXTENSION_NAME))) return false;
    return vkrem_is_device_ext_allowed(name) &&
           strcmp(name, "VK_EXT_inline_uniform_block") != 0 &&
           strcmp(name, "VK_EXT_blend_operation_advanced") != 0 &&
           strcmp(name, "VK_EXT_sample_locations") != 0;
}

struct IcdQueue {
    VK_LOADER_DATA   loader_data;
    uint64_t         remote_id;
    IcdDevice       *dev;
    uint32_t         flags;
    uint32_t         qf;
    uint32_t         qi;
    struct IcdQueue *next;
};

struct IcdCmdBuf {
    VK_LOADER_DATA                 loader_data;
    uint64_t                       remote_id;
    IcdDevice                     *dev;
    VkCommandPool                  pool;
    RemBuf                         stream;
    VkCommandBufferUsageFlags      begin_flags;
    bool                           has_inh;
    VkCommandBufferInheritanceInfo inh;
    bool                           recording;
    struct IcdCmdBuf              *next;
};

/* -------------------------------------------------------------------------
 * Connection & Protocol v2 RPC transport
 * ------------------------------------------------------------------------- */
static bool icd_connect(IcdInstance *inst) {
    UmlVkGuestConfig cfg;
    if (!uml_vk_resolve_config(&cfg)) return false;
    if (cfg.debug) g_icd_debug = true;
    if (cfg.hostfs_dir[0] != '\0') {
        snprintf(inst->hostfs_dir, sizeof(inst->hostfs_dir), "%s", cfg.hostfs_dir);
    }

    /* Niri spawns clients after opening EGL. Never pass them its live RPC connection. */
    int fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return false;
    int one = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    int bsz = 1 << 20;
    setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &bsz, sizeof(bsz));
    setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &bsz, sizeof(bsz));

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons((uint16_t)cfg.port);
    if (inet_pton(AF_INET, cfg.host, &addr.sin_addr) != 1) {
        close(fd);
        return false;
    }
    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        close(fd);
        return false;
    }

    VkRemAuthReq areq;
    memset(&areq, 0, sizeof(areq));
    areq.magic = VKREM_MAGIC;
    areq.version = VKREM_PROTO_VERSION;
    memcpy(areq.token, cfg.token, VKREM_TOKEN_HEX_LEN);
    uint64_t auth_deadline = proto_monotonic_ms() + 5000u;
    if (!sock_send_until(fd, &areq, sizeof(areq), auth_deadline)) {
        close(fd);
        return false;
    }

    VkRemAuthResp aresp;
    memset(&aresp, 0, sizeof(aresp));
    if (!sock_recv_until(fd, &aresp, sizeof(aresp), auth_deadline) ||
        aresp.magic != VKREM_MAGIC || aresp.status != VKREM_AUTH_OK) {
        close(fd);
        return false;
    }
    inst->fd = fd;
    inst->rpc_timeout_ms = 15000u;
    inst->teardown_rpc_timeout_ms = 2000u;
    {
        const char *rt = getenv("ORCHESTELLA_VK_RPC_TIMEOUT_MS");
        if (rt && rt[0] != '\0') {
            unsigned long v = strtoul(rt, NULL, 10);
            if (v >= 100ul && v <= 60000ul) inst->rpc_timeout_ms = (uint32_t)v;
        }
    }
    inst->host_supports_hostfs = (aresp.flags & VKREM_FLAG_HOSTFS) != 0u;
    inst->host_supports_pipeline_rendering = (aresp.flags & VKREM_FLAG_PIPELINE_RENDERING) != 0u;
    inst->host_supports_depth_clip = aresp.reserved == 2u &&
        (aresp.flags & VKREM_FLAG_PIPELINE_DEPTH_CLIP) != 0u;
    inst->host_supports_host_composite = (aresp.flags & VKREM_FLAG_HOST_COMPOSITE) != 0u;
    inst->host_supports_batch_rpc = (aresp.flags & VKREM_FLAG_BATCH_RPC) != 0u;
    inst->host_supports_async_present = (aresp.flags & VKREM_FLAG_ASYNC_PRESENT) != 0u;
    const char *hc_env = getenv("ORCHESTELLA_VK_HOST_COMPOSITE");
    inst->enable_host_composite = !(hc_env && strcmp(hc_env, "0") == 0);
    bool hfs_read_ok = false;
    if (inst->host_supports_hostfs && inst->hostfs_dir[0] != '\0') {
        struct stat hst;
        if (stat(inst->hostfs_dir, &hst) == 0 && S_ISDIR(hst.st_mode)) {
            /* UML hostfs reflects Android host UID/mode verbatim. Because host
             * libuml_vk_host.so writes xfer_r_*.bin with 0600 owned by the host
             * app UID, a non-root guest process (e.g. uid=1000) gets EACCES.
             * Only enable hostfs OP_MEM_READ when running as uid 0 or matching
             * the directory owner UID; otherwise read over inline TCP directly. */
            hfs_read_ok = (geteuid() == 0 || hst.st_uid == geteuid());
        }
    }
    atomic_store(&inst->hostfs_read_ok, hfs_read_ok);
    inst->negotiated_version = aresp.reserved ? aresp.reserved : VKREM_PROTO_VERSION;
    if (g_icd_debug) {
        fprintf(stderr, "[orchestella-vk-icd] connected hostfs=%d hostfs_read_ok=%d dir='%s'\n",
                (int)inst->host_supports_hostfs, (int)hfs_read_ok, inst->hostfs_dir);
    }
    return true;
}

static VkResult icd_rpc_receive_timeout(IcdInstance *inst, uint32_t opcode, uint32_t flags,
                                        const RemBuf *req, RemBuf *resp, uint32_t *out_flags,
                                        void *read_dst, size_t read_size, uint32_t *out_reserved,
                                        uint32_t timeout_ms) {
    if (!inst) return VK_ERROR_DEVICE_LOST;
    if (req && req->oom) return VK_ERROR_OUT_OF_HOST_MEMORY;
    pthread_mutex_lock(&inst->lock);
    if (inst->lost || inst->fd < 0) {
        pthread_mutex_unlock(&inst->lock);
        return VK_ERROR_DEVICE_LOST;
    }
    VkRemReqHdr hdr = {
        .opcode = opcode,
        .flags = flags,
        .payload_len = req ? (uint32_t)req->len : 0u,
        .reserved = 0u,
    };
    /* The Vulkan wait quantum only limits the peer's GPU wait. Give this
     * entire transaction one transport deadline, including partial replies. */
    if (!timeout_ms) timeout_ms = inst->rpc_timeout_ms ? inst->rpc_timeout_ms : 15000u;
    uint64_t deadline = proto_monotonic_ms() + timeout_ms;
    bool ok = sock_send_until(inst->fd, &hdr, sizeof(hdr), deadline);
    if (ok && req && req->len > 0u) ok = sock_send_until(inst->fd, req->data, req->len, deadline);

    VkRemRespHdr rhdr;
    memset(&rhdr, 0, sizeof(rhdr));
    if (ok) ok = sock_recv_until(inst->fd, &rhdr, sizeof(rhdr), deadline);
    if (ok && rhdr.payload_len > VKREM_MAX_PAYLOAD_BYTES) ok = false;
    if (ok && read_dst) {
        /* Never grow or free the caller's mapping on length mismatch. */
        if (rhdr.vk_result == VK_SUCCESS) {
            ok = (rhdr.payload_len == read_size) &&
                 (read_size == 0u || sock_recv_until(inst->fd, read_dst, read_size, deadline));
        } else {
            ok = (rhdr.payload_len == 0u);
        }
    } else if (ok && rhdr.payload_len > 0u) {
        if (!resp) {
            ok = false;
        } else {
            rb_reset(resp);
            if (!rb_reserve(resp, rhdr.payload_len)) {
                ok = false;
            } else {
                ok = sock_recv_until(inst->fd, resp->data, rhdr.payload_len, deadline);
                if (ok) resp->len = rhdr.payload_len;
            }
        }
    } else if (ok && resp) {
        rb_reset(resp);
    }

    if (!ok) {
        inst->lost = true;
        if (inst->fd >= 0) {
            close(inst->fd);
            inst->fd = -1;
        }
        pthread_mutex_unlock(&inst->lock);
        return VK_ERROR_DEVICE_LOST;
    }
    if (out_flags) *out_flags = rhdr.flags;
    if (out_reserved) *out_reserved = rhdr.reserved;
    pthread_mutex_unlock(&inst->lock);
    return (VkResult)rhdr.vk_result;
}

static VkResult icd_rpc_receive(IcdInstance *inst, uint32_t opcode, uint32_t flags,
                                const RemBuf *req, RemBuf *resp, uint32_t *out_flags,
                                void *read_dst, size_t read_size, uint32_t *out_reserved) {
    return icd_rpc_receive_timeout(inst, opcode, flags, req, resp, out_flags,
                                   read_dst, read_size, out_reserved, 0u);
}

static VkResult icd_rpc(IcdInstance *inst, uint32_t opcode, uint32_t flags,
                        const RemBuf *req, RemBuf *resp, uint32_t *out_flags) {
    return icd_rpc_receive(inst, opcode, flags, req, resp, out_flags, NULL, 0u, NULL);
}

static VkResult dev_batch_flush_locked(IcdDevice *dev, uint32_t tail_op, uint32_t tail_flags,
                                       const RemBuf *tail_req, RemBuf *tail_resp,
                                       uint32_t *tail_out_flags, uint32_t *out_reserved);

static VkResult dev_append_pending_acq_sem_locked(IcdDevice *dev) {
    if (dev->pending_acq_sem == 0u) return VK_SUCCESS;
    atomic_fetch_add(&dev->submit_epoch, 1u);
    uint64_t sem_id = dev->pending_acq_sem;
    uint64_t qid = dev->pending_acq_queue_id;
    dev->pending_acq_sem = 0u;
    dev->pending_acq_queue_id = 0u;
    RemBuf sreq;
    rb_init(&sreq, 64u);
    rb_u64(&sreq, dev->remote_id);
    rb_u64(&sreq, qid);
    rb_u32(&sreq, 1u);
    rb_u64(&sreq, 0ULL); /* fence */
    rb_u32(&sreq, 0u);   /* waitCount */
    rb_u32(&sreq, 0u);   /* cmdCount */
    rb_u32(&sreq, 1u);   /* signalCount */
    rb_u32(&sreq, 0u);   /* has_tl */
    rb_u64(&sreq, sem_id);
    if (sreq.oom) {
        rb_free(&sreq);
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    if (dev->batch_count >= VKREM_MAX_BATCH_OPS ||
        4u + dev->batch_buf.len + 12u + sreq.len > (size_t)VKREM_MAX_BATCH_BYTES) {
        VkResult fvr = dev_batch_flush_locked(dev, 0u, 0u, NULL, NULL, NULL, NULL);
        if (fvr != VK_SUCCESS) {
            rb_free(&sreq);
            return fvr;
        }
    }
    rb_u32(&dev->batch_buf, OP_QUEUE_SUBMIT);
    rb_u32(&dev->batch_buf, 0u);
    rb_u32(&dev->batch_buf, (uint32_t)sreq.len);
    rb_write(&dev->batch_buf, sreq.data, sreq.len);
    dev->batch_count++;
    bool oom = dev->batch_buf.oom;
    rb_free(&sreq);
    return oom ? VK_ERROR_OUT_OF_HOST_MEMORY : VK_SUCCESS;
}

static VkResult dev_batch_flush_locked(IcdDevice *dev, uint32_t tail_op, uint32_t tail_flags,
                                       const RemBuf *tail_req, RemBuf *tail_resp,
                                       uint32_t *tail_out_flags, uint32_t *out_reserved) {
    if (tail_req && tail_req->oom) return VK_ERROR_OUT_OF_HOST_MEMORY;
    if (dev->pending_acq_sem != 0u) {
        VkResult pvr = dev_append_pending_acq_sem_locked(dev);
        if (pvr != VK_SUCCESS) return pvr;
    }
    uint32_t rpc_tms = dev->inst ? dev->inst->rpc_timeout_ms : 0u;
    if (dev->in_teardown && dev->inst) {
        rpc_tms = dev->inst->teardown_rpc_timeout_ms ? dev->inst->teardown_rpc_timeout_ms : 2000u;
    }
    if (!dev->batch_rpc_enabled || dev->batch_count == 0u) {
        if (tail_op == 0u) return VK_SUCCESS;
        atomic_fetch_add(&dev->perf_rpc_count, 1u);
        atomic_fetch_add(&dev->perf_batch_ops, 1u);
        return icd_rpc_receive_timeout(dev->inst, tail_op, tail_flags, tail_req,
                                       tail_resp, tail_out_flags, NULL, 0u, out_reserved, rpc_tms);
    }

    uint32_t tail_len = (tail_op && tail_req) ? (uint32_t)tail_req->len : 0u;
    uint32_t total = dev->batch_count + (tail_op ? 1u : 0u);
    size_t combined_bytes = 4u + dev->batch_buf.len + (tail_op ? (12u + (size_t)tail_len) : 0u);
    if (tail_op != 0u &&
        (total > VKREM_MAX_BATCH_OPS || combined_bytes > (size_t)VKREM_MAX_BATCH_BYTES)) {
        VkResult pre_vr = dev_batch_flush_locked(dev, 0u, 0u, NULL, NULL, NULL, NULL);
        if (pre_vr != VK_SUCCESS) return pre_vr;
        atomic_fetch_add(&dev->perf_rpc_count, 1u);
        atomic_fetch_add(&dev->perf_batch_ops, 1u);
        return icd_rpc_receive_timeout(dev->inst, tail_op, tail_flags, tail_req,
                                       tail_resp, tail_out_flags, NULL, 0u, out_reserved, rpc_tms);
    }
    RemBuf batch_req;
    rb_init(&batch_req, 16u + dev->batch_buf.len + tail_len + 16u);
    rb_u32(&batch_req, total);
    if (dev->batch_buf.len > 0u) {
        rb_write(&batch_req, dev->batch_buf.data, dev->batch_buf.len);
    }
    if (tail_op) {
        rb_u32(&batch_req, tail_op);
        rb_u32(&batch_req, tail_flags);
        rb_u32(&batch_req, tail_len);
        if (tail_len > 0u && tail_req->data) {
            rb_write(&batch_req, tail_req->data, tail_len);
        }
    }
    rb_reset(&dev->batch_buf);
    dev->batch_count = 0u;

    RemBuf batch_resp;
    rb_init(&batch_resp, 256u);
    atomic_fetch_add(&dev->perf_rpc_count, 1u);
    atomic_fetch_add(&dev->perf_batch_ops, total);
    VkResult outer_vr = icd_rpc_receive_timeout(dev->inst, OP_BATCH_RPC, 0u, &batch_req, &batch_resp,
                                                NULL, NULL, 0u, out_reserved, rpc_tms);
    rb_free(&batch_req);

    if (batch_resp.len >= 8u) {
        RemReader rr;
        rr_init(&rr, batch_resp.data, batch_resp.len);
        int32_t first_failed = rr_i32(&rr);
        uint32_t exec_cnt = rr_u32(&rr);
        VkResult first_err = outer_vr;
        for (uint32_t i = 0u; i < exec_cnt; ++i) {
            int32_t sub_vr = rr_i32(&rr);
            uint32_t sub_flags = rr_u32(&rr);
            uint32_t sub_len = rr_u32(&rr);
            const uint8_t *sub_data = rr_view(&rr, sub_len);
            if (rr.err) {
                first_err = VK_ERROR_DEVICE_LOST;
                break;
            }
            if ((int32_t)i == first_failed) {
                first_err = (VkResult)sub_vr;
            }
            if (tail_op != 0u && i == total - 1u &&
                (first_failed == -1 || first_failed == (int32_t)i)) {
                if (tail_out_flags) *tail_out_flags = sub_flags;
                if (tail_resp) {
                    rb_reset(tail_resp);
                    if (sub_len > 0u && sub_data) rb_write(tail_resp, sub_data, sub_len);
                }
            }
        }
        rb_free(&batch_resp);
        return (first_failed == -1) ? outer_vr : first_err;
    }
    rb_free(&batch_resp);
    return outer_vr;
}

static VkResult dev_batch_flush_and_call(IcdDevice *dev, uint32_t tail_op, uint32_t tail_flags,
                                         const RemBuf *tail_req, RemBuf *tail_resp,
                                         uint32_t *tail_out_flags, uint32_t *out_reserved) {
    if (!dev) return VK_ERROR_DEVICE_LOST;
    pthread_mutex_lock(&dev->batch_lock);
    VkResult vr = dev_batch_flush_locked(dev, tail_op, tail_flags, tail_req,
                                         tail_resp, tail_out_flags, out_reserved);
    pthread_mutex_unlock(&dev->batch_lock);
    return vr;
}

static VkResult icd_dev_rpc(IcdDevice *dev, uint32_t opcode, uint32_t flags,
                            const RemBuf *req, RemBuf *resp, uint32_t *out_flags) {
    return dev_batch_flush_and_call(dev, opcode, flags, req, resp, out_flags, NULL);
}

static VkResult dev_batch_enqueue(IcdDevice *dev, uint32_t opcode, uint32_t flags, const RemBuf *req) {
    if (!dev) return VK_ERROR_DEVICE_LOST;
    if (req && req->oom) return VK_ERROR_OUT_OF_HOST_MEMORY;
    size_t rlen = req ? req->len : 0u;
    if (!dev->batch_rpc_enabled || rlen > (size_t)(VKREM_BATCH_FLUSH_THRESHOLD / 2u)) {
        return dev_batch_flush_and_call(dev, opcode, flags, req, NULL, NULL, NULL);
    }
    pthread_mutex_lock(&dev->batch_lock);
    if (dev->pending_acq_sem != 0u) {
        VkResult pvr = dev_append_pending_acq_sem_locked(dev);
        if (pvr != VK_SUCCESS) {
            pthread_mutex_unlock(&dev->batch_lock);
            return pvr;
        }
    }
    if (dev->batch_count >= VKREM_MAX_BATCH_OPS - 1u ||
        dev->batch_buf.len + 12u + rlen > (size_t)VKREM_BATCH_FLUSH_THRESHOLD ||
        4u + dev->batch_buf.len + 12u + rlen > (size_t)VKREM_MAX_BATCH_BYTES) {
        VkResult fvr = dev_batch_flush_locked(dev, 0u, 0u, NULL, NULL, NULL, NULL);
        if (fvr != VK_SUCCESS) {
            pthread_mutex_unlock(&dev->batch_lock);
            return fvr;
        }
    }
    rb_u32(&dev->batch_buf, opcode);
    rb_u32(&dev->batch_buf, flags);
    rb_u32(&dev->batch_buf, (uint32_t)rlen);
    if (rlen > 0u && req->data) {
        rb_write(&dev->batch_buf, req->data, rlen);
    }
    dev->batch_count++;
    bool oom = dev->batch_buf.oom;
    pthread_mutex_unlock(&dev->batch_lock);
    return oom ? VK_ERROR_OUT_OF_HOST_MEMORY : VK_SUCCESS;
}

/* -------------------------------------------------------------------------
 * Memory sync helpers (shadow buffer / WSI dst <-> Host via TCP or hostfs)
 * ------------------------------------------------------------------------- */
static IcdMem *dev_find_mem_locked(IcdDevice *dev, uint64_t mem_id) {
    for (IcdMem *m = dev->mems; m; m = m->next) {
        if (m->remote_id == mem_id) return m;
    }
    return NULL;
}

static VkResult mem_read_inline_chunked(IcdDevice *dev, uint64_t mem_remote_id,
                                        uint64_t off, uint64_t sz, void *dst) {
    uint8_t *out = (uint8_t *)dst;
    uint64_t pos = 0u;
    const uint64_t max_chunk = (uint64_t)VKREM_MAX_PAYLOAD_BYTES;
    while (pos < sz) {
        uint64_t chunk = (sz - pos > max_chunk) ? max_chunk : (sz - pos);
        RemBuf req;
        rb_init(&req, 64u);
        rb_u64(&req, dev->remote_id);
        rb_u64(&req, mem_remote_id);
        rb_u64(&req, off + pos);
        rb_u64(&req, chunk);
        VkResult vr = icd_rpc_receive(dev->inst, OP_MEM_READ, 0u, &req, NULL, NULL,
                                      out + pos, (size_t)chunk, NULL);
        rb_free(&req);
        if (vr != VK_SUCCESS) return vr;
        pos += chunk;
    }
    return VK_SUCCESS;
}

static VkResult mem_read_into_dst(IcdDevice *dev, uint64_t mem_remote_id,
                                  uint64_t off, uint64_t sz, void *dst) {
    if (sz == 0u) return VK_SUCCESS;
    if (!dev || !dst) return VK_ERROR_MEMORY_MAP_FAILED;
    atomic_fetch_add(&dev->perf_mem_read_calls, 1u);
    atomic_fetch_add(&dev->perf_mem_read_bytes, sz);
    if (dev->batch_rpc_enabled) {
        VkResult fvr = dev_batch_flush_and_call(dev, 0u, 0u, NULL, NULL, NULL, NULL);
        if (fvr != VK_SUCCESS) return fvr;
    }
    bool use_hostfs = dev->inst->host_supports_hostfs &&
                      atomic_load(&dev->inst->hostfs_read_ok) &&
                      dev->inst->hostfs_dir[0] != '\0' && sz >= 16384u;
    if (!use_hostfs) {
        return mem_read_inline_chunked(dev, mem_remote_id, off, sz, dst);
    }
    RemBuf req;
    rb_init(&req, 64u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, mem_remote_id);
    rb_u64(&req, off);
    rb_u64(&req, sz);
    RemBuf resp;
    rb_init(&resp, 64u);
    uint32_t rflags = 0u;
    VkResult vr = icd_dev_rpc(dev, OP_MEM_READ, VKREM_FLAG_HOSTFS, &req, &resp, &rflags);
    bool need_tcp_fallback = false;
    if (vr == VK_SUCCESS) {
        if (rflags & VKREM_FLAG_HOSTFS) {
            RemReader rr;
            rr_init(&rr, resp.data, resp.len);
            uint32_t seq = rr_u32(&rr);
            uint64_t rsz = rr_u64(&rr);
            char fname[64];
            snprintf(fname, sizeof(fname), "xfer_r_%u.bin", seq);
            if (rr.err || rsz != sz ||
                !uml_vk_hostfs_read_strict(dev->inst->hostfs_dir, fname, dst, (size_t)sz)) {
                if (g_icd_debug) {
                    fprintf(stderr, "[orchestella-vk-icd] hostfs OP_MEM_READ failed (%s); falling back to inline TCP\n", fname);
                }
                atomic_store(&dev->inst->hostfs_read_ok, false);
                need_tcp_fallback = true;
            }
        } else {
            if (resp.len != sz) {
                vr = VK_ERROR_MEMORY_MAP_FAILED;
            } else {
                memcpy(dst, resp.data, (size_t)sz);
            }
        }
    }
    rb_free(&req);
    rb_free(&resp);
    if (need_tcp_fallback) {
        return mem_read_inline_chunked(dev, mem_remote_id, off, sz, dst);
    }
    return vr;
}

static VkResult mem_pull_range(IcdDevice *dev, IcdMem *m, uint64_t off, uint64_t sz) {
    if (sz == 0u) return VK_SUCCESS;
    if (!m->shadow) return VK_ERROR_MEMORY_MAP_FAILED;
    VkResult vr = mem_read_into_dst(dev, m->remote_id, off, sz, m->shadow + off);
    if (vr == VK_SUCCESS && m->last_synced) {
        memcpy(m->last_synced + off, m->shadow + off, (size_t)sz);
    }
    return vr;
}

static VkResult mem_push_range(IcdDevice *dev, IcdMem *m, uint64_t off, uint64_t sz) {
    if (sz == 0u) return VK_SUCCESS;
    if (!m->shadow) return VK_ERROR_MEMORY_MAP_FAILED;
    atomic_fetch_add(&dev->perf_mem_write_calls, 1u);
    atomic_fetch_add(&dev->perf_mem_write_bytes, sz);
    bool use_hostfs = dev->inst->host_supports_hostfs &&
                      dev->inst->hostfs_dir[0] != '\0' && sz >= 16384u;
    if (use_hostfs) {
        uint32_t seq = icd_next_hostfs_seq();
        char fname[64];
        snprintf(fname, sizeof(fname), "xfer_w_%u.bin", seq);
        if (uml_vk_hostfs_write_atomic(dev->inst->hostfs_dir, fname, m->shadow + off, (size_t)sz)) {
            RemBuf req;
            rb_init(&req, 64u);
            rb_u64(&req, dev->remote_id);
            rb_u64(&req, m->remote_id);
            rb_u64(&req, off);
            rb_u64(&req, sz);
            rb_u32(&req, seq);
            VkResult vr = dev_batch_enqueue(dev, OP_MEM_WRITE, VKREM_FLAG_HOSTFS, &req);
            if (vr == VK_SUCCESS && m->last_synced) {
                memcpy(m->last_synced + off, m->shadow + off, (size_t)sz);
            }
            rb_free(&req);
            return vr;
        }
    }
    const uint64_t max_chunk = (uint64_t)VKREM_MAX_PAYLOAD_BYTES - 64u;
    uint64_t pos = 0u;
    while (pos < sz) {
        uint64_t chunk = (sz - pos > max_chunk) ? max_chunk : (sz - pos);
        RemBuf req;
        rb_init(&req, (size_t)chunk + 64u);
        rb_u64(&req, dev->remote_id);
        rb_u64(&req, m->remote_id);
        rb_u64(&req, off + pos);
        rb_u64(&req, chunk);
        rb_write(&req, m->shadow + off + pos, (size_t)chunk);
        VkResult vr = dev_batch_enqueue(dev, OP_MEM_WRITE, 0u, &req);
        rb_free(&req);
        if (vr != VK_SUCCESS) return vr;
        if (m->last_synced) {
            memcpy(m->last_synced + off + pos, m->shadow + off + pos, (size_t)chunk);
        }
        pos += chunk;
    }
    return VK_SUCCESS;
}

static VkResult mem_push_changes(IcdDevice *dev, IcdMem *m, uint64_t base, uint64_t len) {
    const uint64_t CHUNK = 4096u;
    uint64_t pos = base;
    uint64_t end = base + len;
    while (pos < end) {
        uint64_t step = (end - pos < CHUNK) ? (end - pos) : CHUNK;
        if (memcmp(m->shadow + pos, m->last_synced + pos, (size_t)step) != 0) {
            uint64_t span_start = pos;
            pos += step;
            while (pos < end) {
                uint64_t s2 = (end - pos < CHUNK) ? (end - pos) : CHUNK;
                if (memcmp(m->shadow + pos, m->last_synced + pos, (size_t)s2) == 0) break;
                pos += s2;
            }
            if (!m->can_gpu_write || !m->gpu_dirty) {
                VkResult vr = mem_push_range(dev, m, span_start, pos - span_start);
                if (vr != VK_SUCCESS) return vr;
                continue;
            }
            /* On a persistent mapping, a pixel readback and a new uniform
             * can share the same page. Uploading an entire dirty page here
             * would replace device writes we have not observed yet. Keep
             * the page comparisons above, then send only CPU changes. */
            uint64_t cursor = span_start;
            while (cursor < pos) {
                while (cursor < pos && m->shadow[cursor] == m->last_synced[cursor]) ++cursor;
                const uint64_t start = cursor;
                while (cursor < pos && m->shadow[cursor] != m->last_synced[cursor]) ++cursor;
                if (cursor != start) {
                    VkResult vr = mem_push_range(dev, m, start, cursor - start);
                    if (vr != VK_SUCCESS) return vr;
                }
            }
        } else {
            pos += step;
        }
    }
    return VK_SUCCESS;
}

static void free_synced_spans(SyncedSpan *span) {
    while (span) {
        SyncedSpan *next = span->next;
        free(span);
        span = next;
    }
}

/* The local shadow starts at zero. Device memory need not, even for
 * transparent black. Seed only new gaps in the requested half-open range.
 * A remap or extension must not retransmit all previous pages. */
static VkResult mem_push_dirty_chunks(IcdDevice *dev, IcdMem *m, uint64_t base, uint64_t len) {
    if (!m->shadow || !m->last_synced || !len) return VK_SUCCESS;
    if (m->gpu_dirty) return mem_push_changes(dev, m, base, len);
    const uint64_t end = base + len;
    SyncedSpan **link = &m->synced;
    while (*link && (*link)->end < base) link = &(*link)->next;
    SyncedSpan *first = *link;
    if (!first || first->begin > end) {
        SyncedSpan *added = malloc(sizeof(*added));
        if (!added) return VK_ERROR_OUT_OF_HOST_MEMORY;
        VkResult vr = mem_push_range(dev, m, base, len);
        if (vr != VK_SUCCESS) {
            free(added);
            return vr;
        }
        *added = (SyncedSpan){base, end, first};
        *link = added;
        return VK_SUCCESS;
    }
    uint64_t pos = base;
    for (SyncedSpan *span = first; span && span->begin < end && pos < end; span = span->next) {
        if (pos < span->begin) {
            VkResult vr = mem_push_range(dev, m, pos, span->begin - pos);
            if (vr != VK_SUCCESS) return vr;
            pos = span->begin;
        }
        uint64_t right = span->end < end ? span->end : end;
        VkResult vr = mem_push_changes(dev, m, pos, right - pos);
        if (vr != VK_SUCCESS) return vr;
        pos = right;
    }
    if (pos < end) {
        VkResult vr = mem_push_range(dev, m, pos, end - pos);
        if (vr != VK_SUCCESS) return vr;
    }
    if (base < first->begin) first->begin = base;
    if (end > first->end) first->end = end;
    while (first->next && first->next->begin <= first->end) {
        SyncedSpan *next = first->next;
        if (next->end > first->end) first->end = next->end;
        first->next = next->next;
        free(next);
    }
    return VK_SUCCESS;
}

static VkResult dev_push_coherent_before_submit(IcdDevice *dev) {
    VkResult vr = VK_SUCCESS;
    pthread_mutex_lock(&dev->mem_lock);
    for (IcdMem *m = dev->mems; m; m = m->next) {
        if (m->mapped && m->is_host_coherent && m->shadow && m->last_synced) {
            vr = mem_push_dirty_chunks(dev, m, m->mapped_offset, m->mapped_size);
            if (vr != VK_SUCCESS) break;
        }
        /* Another thread can observe completion as soon as the RPC returns. */
        if (m->is_host_visible && m->can_gpu_write) m->gpu_dirty = true;
    }
    pthread_mutex_unlock(&dev->mem_lock);
    return vr;
}

/* Mesa can keep a single allocation mapped for both a readback and the next
 * upload. Merge remote writes against the last common copy, so reading a
 * completed frame cannot erase unrelated, not-yet-submitted CPU writes. */
static VkResult pull_coherent(IcdDevice *dev, IcdMem *m) {
    if (!m->mapped_size) return VK_SUCCESS;
    size_t capacity = m->mapped_size > 1048576u ? 1048576u : (size_t)m->mapped_size;
    uint8_t *remote = malloc(capacity);
    if (!remote) return VK_ERROR_OUT_OF_HOST_MEMORY;
    VkResult vr = VK_SUCCESS;
    for (uint64_t pos = 0; pos < m->mapped_size; pos += capacity) {
        uint64_t off = m->mapped_offset + pos;
        uint64_t left = m->mapped_size - pos;
        size_t size = left > capacity ? capacity : (size_t)left;
        vr = mem_read_into_dst(dev, m->remote_id, off, size, remote);
        if (vr != VK_SUCCESS) break;
        uint8_t *local = m->shadow + off, *base = m->last_synced + off;
        if (!memcmp(remote, base, size)) continue;
        if (!memcmp(local, base, size)) {
            memcpy(local, remote, size);
        } else {
            for (size_t i = 0u; i < size; ++i)
                if (remote[i] != base[i] && local[i] == base[i]) local[i] = remote[i];
        }
        memcpy(base, remote, size);
    }
    free(remote);
    return vr;
}

static VkResult refresh_coherent(IcdDevice *dev, VkSemaphore semaphore, uint64_t value, bool idle) {
    VkResult vr = VK_SUCCESS;
    uint64_t cur_epoch = atomic_load(&dev->submit_epoch);
    pthread_mutex_lock(&dev->mem_lock);
    if (semaphore && dev->observed_semaphore == semaphore &&
        dev->observed_value == value && dev->observed_epoch == cur_epoch) {
        pthread_mutex_unlock(&dev->mem_lock);
        return VK_SUCCESS;
    }
    for (IcdMem *m = dev->mems; m; m = m->next) {
        if (m->mapped && m->is_host_coherent && m->gpu_dirty && m->can_gpu_write) {
            vr = pull_coherent(dev, m);
            if (vr != VK_SUCCESS) break;
            /* One satisfied fence can predate another write to the same
             * allocation. Only a whole-device idle retires all such writes. */
            if (idle && m->mapped_size == m->size) {
                if (!m->synced) m->synced = calloc(1, sizeof(*m->synced));
                if (!m->synced) continue; /* Retain conservative GPU merge on OOM. */
                free_synced_spans(m->synced->next);
                *m->synced = (SyncedSpan){0, m->size, NULL};
                m->gpu_dirty = false;
            }
        }
    }
    if (vr == VK_SUCCESS && semaphore) {
        dev->observed_semaphore = semaphore;
        dev->observed_value = value;
        dev->observed_epoch = cur_epoch;
    }
    pthread_mutex_unlock(&dev->mem_lock);
    return vr;
}

#include "uml_vk_icd_cmd.inc"

/* -------------------------------------------------------------------------
 * Instance & PhysicalDevice functions
 * ------------------------------------------------------------------------- */
static VKAPI_ATTR VkResult VKAPI_CALL icd_EnumerateInstanceVersion(uint32_t *pApiVersion) {
    if (pApiVersion) *pApiVersion = VK_API_VERSION_1_3;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_EnumerateInstanceLayerProperties(
        uint32_t *pPropertyCount, VkLayerProperties *pProperties) {
    (void)pProperties;
    if (pPropertyCount) *pPropertyCount = 0u;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_EnumerateInstanceExtensionProperties(
        const char *pLayerName, uint32_t *pPropertyCount, VkExtensionProperties *pProperties) {
    if (pLayerName && pLayerName[0] != '\0') {
        if (pPropertyCount) *pPropertyCount = 0u;
        return VK_SUCCESS;
    }
    static const VkExtensionProperties exts[] = {
        { VK_KHR_SURFACE_EXTENSION_NAME, VK_KHR_SURFACE_SPEC_VERSION },
        { VK_KHR_WAYLAND_SURFACE_EXTENSION_NAME, VK_KHR_WAYLAND_SURFACE_SPEC_VERSION },
        { VK_KHR_GET_SURFACE_CAPABILITIES_2_EXTENSION_NAME, VK_KHR_GET_SURFACE_CAPABILITIES_2_SPEC_VERSION },
        { VK_KHR_GET_PHYSICAL_DEVICE_PROPERTIES_2_EXTENSION_NAME, 2u },
        { VK_KHR_DEVICE_GROUP_CREATION_EXTENSION_NAME, 1u },
        { VK_KHR_EXTERNAL_MEMORY_CAPABILITIES_EXTENSION_NAME, 1u },
        { VK_KHR_EXTERNAL_SEMAPHORE_CAPABILITIES_EXTENSION_NAME, 1u },
        { VK_KHR_EXTERNAL_FENCE_CAPABILITIES_EXTENSION_NAME, 1u },
    };
    const uint32_t n = (uint32_t)(sizeof(exts) / sizeof(exts[0]));
    if (!pPropertyCount) return VK_ERROR_UNKNOWN;
    if (!pProperties) {
        *pPropertyCount = n;
        return VK_SUCCESS;
    }
    uint32_t copy = (*pPropertyCount < n) ? *pPropertyCount : n;
    memcpy(pProperties, exts, (size_t)copy * sizeof(VkExtensionProperties));
    *pPropertyCount = copy;
    return (copy < n) ? VK_INCOMPLETE : VK_SUCCESS;
}

static bool is_guest_wsi_instance_ext(const char *name) {
    if (!name) return false;
    return strcmp(name, VK_KHR_SURFACE_EXTENSION_NAME) == 0 ||
           strcmp(name, VK_KHR_WAYLAND_SURFACE_EXTENSION_NAME) == 0 ||
           strcmp(name, VK_KHR_GET_SURFACE_CAPABILITIES_2_EXTENSION_NAME) == 0;
}

static bool is_guest_wsi_device_ext(const char *name) {
    if (!name) return false;
    return strcmp(name, VK_KHR_SWAPCHAIN_EXTENSION_NAME) == 0;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateInstance(
        const VkInstanceCreateInfo *pCreateInfo, const VkAllocationCallbacks *pAllocator,
        VkInstance *pInstance) {
    (void)pAllocator;
    if (!pInstance) return VK_ERROR_INITIALIZATION_FAILED;
    signal(SIGPIPE, SIG_IGN);
    IcdInstance *inst = (IcdInstance *)calloc(1u, sizeof(IcdInstance));
    if (!inst) return VK_ERROR_OUT_OF_HOST_MEMORY;
    set_loader_magic_value(inst);
    inst->fd = -1;
    pthread_mutex_init(&inst->lock, NULL);
    pthread_mutex_init(&inst->phys_lock, NULL);
    if (!icd_connect(inst)) {
        pthread_mutex_destroy(&inst->phys_lock);
        pthread_mutex_destroy(&inst->lock);
        free(inst);
        return VK_ERROR_INITIALIZATION_FAILED;
    }

    /* Filter out Guest-side WSI extensions; forward ONLY host-allowlisted instance extensions */
    const char *fwd_exts[VKREM_MAX_EXTENSIONS];
    uint32_t fwd_cnt = 0u;
    uint32_t ecnt = pCreateInfo ? pCreateInfo->enabledExtensionCount : 0u;
    for (uint32_t i = 0u; i < ecnt && fwd_cnt < VKREM_MAX_EXTENSIONS; ++i) {
        const char *en = pCreateInfo->ppEnabledExtensionNames[i];
        if (en && !is_guest_wsi_instance_ext(en) && vkrem_is_instance_ext_allowed(en)) {
            fwd_exts[fwd_cnt++] = en;
        }
    }

    RemBuf req;
    rb_init(&req, 256u);
    uint32_t api_ver = (pCreateInfo && pCreateInfo->pApplicationInfo)
                           ? pCreateInfo->pApplicationInfo->apiVersion : VK_API_VERSION_1_1;
    rb_u32(&req, api_ver);
    rb_u32(&req, fwd_cnt);
    for (uint32_t i = 0u; i < fwd_cnt; ++i) rb_str(&req, fwd_exts[i]);

    RemBuf resp;
    rb_init(&resp, 64u);
    VkResult vr = icd_rpc(inst, OP_CREATE_INSTANCE, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        inst->remote_id = rr_u64(&rr);
        if (rr.err) {
            vr = VK_ERROR_INITIALIZATION_FAILED;
        } else {
            *pInstance = (VkInstance)inst;
        }
    }
    if (vr != VK_SUCCESS) {
        if (inst->fd >= 0) close(inst->fd);
        pthread_mutex_destroy(&inst->phys_lock);
        pthread_mutex_destroy(&inst->lock);
        free(inst);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyInstance(
        VkInstance instance, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    IcdInstance *inst = (IcdInstance *)instance;
    if (!inst) return;
    if (!inst->lost && inst->fd >= 0) {
        RemBuf req;
        rb_init(&req, 32u);
        rb_u64(&req, inst->remote_id);
        RemBuf resp;
        rb_init(&resp, 32u);
        uint32_t tms = inst->teardown_rpc_timeout_ms ? inst->teardown_rpc_timeout_ms : 2000u;
        (void)icd_rpc_receive_timeout(inst, OP_DESTROY_INSTANCE, 0u, &req, &resp,
                                      NULL, NULL, 0u, NULL, tms);
        rb_free(&req);
        rb_free(&resp);
    }
    if (inst->fd >= 0) close(inst->fd);
    pthread_mutex_destroy(&inst->phys_lock);
    pthread_mutex_destroy(&inst->lock);
    free(inst->phys_devs);
    free(inst);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_EnumeratePhysicalDevices(
        VkInstance instance, uint32_t *pPhysicalDeviceCount, VkPhysicalDevice *pPhysicalDevices) {
    IcdInstance *inst = (IcdInstance *)instance;
    if (!inst || !pPhysicalDeviceCount) return VK_ERROR_INITIALIZATION_FAILED;
    pthread_mutex_lock(&inst->phys_lock);
    if (!inst->phys_devs) {
        RemBuf req;
        rb_init(&req, 32u);
        rb_u64(&req, inst->remote_id);
        RemBuf resp;
        rb_init(&resp, 128u);
        VkResult vr = icd_rpc(inst, OP_ENUMERATE_PHYSICAL_DEVICES, 0u, &req, &resp, NULL);
        if (vr == VK_SUCCESS) {
            RemReader rr;
            rr_init(&rr, resp.data, resp.len);
            uint32_t cnt = rr_u32(&rr);
            if (cnt > 16u) cnt = 16u;
            inst->phys_devs = (IcdPhysDev *)calloc(cnt ? cnt : 1u, sizeof(IcdPhysDev));
            if (!inst->phys_devs) {
                vr = VK_ERROR_OUT_OF_HOST_MEMORY;
            } else {
                inst->phys_dev_count = cnt;
                for (uint32_t i = 0u; i < cnt; ++i) {
                    set_loader_magic_value(&inst->phys_devs[i]);
                    inst->phys_devs[i].remote_id = rr_u64(&rr);
                    inst->phys_devs[i].inst = inst;
                }
            }
        }
        rb_free(&req);
        rb_free(&resp);
        if (vr != VK_SUCCESS) {
            pthread_mutex_unlock(&inst->phys_lock);
            return vr;
        }
    }
    uint32_t total = inst->phys_dev_count;
    if (!pPhysicalDevices) {
        *pPhysicalDeviceCount = total;
        pthread_mutex_unlock(&inst->phys_lock);
        return VK_SUCCESS;
    }
    uint32_t c = (*pPhysicalDeviceCount < total) ? *pPhysicalDeviceCount : total;
    for (uint32_t i = 0u; i < c; ++i) pPhysicalDevices[i] = (VkPhysicalDevice)&inst->phys_devs[i];
    *pPhysicalDeviceCount = c;
    pthread_mutex_unlock(&inst->phys_lock);
    return (c < total) ? VK_INCOMPLETE : VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_EnumeratePhysicalDeviceGroups(
        VkInstance instance, uint32_t *pPhysicalDeviceGroupCount,
        VkPhysicalDeviceGroupProperties *pPhysicalDeviceGroupProperties) {
    uint32_t cnt = 0u;
    VkResult vr = icd_EnumeratePhysicalDevices(instance, &cnt, NULL);
    if (vr != VK_SUCCESS) return vr;
    if (!pPhysicalDeviceGroupProperties) {
        *pPhysicalDeviceGroupCount = cnt;
        return VK_SUCCESS;
    }
    IcdInstance *inst = (IcdInstance *)instance;
    uint32_t c = (*pPhysicalDeviceGroupCount < cnt) ? *pPhysicalDeviceGroupCount : cnt;
    for (uint32_t i = 0u; i < c; ++i) {
        pPhysicalDeviceGroupProperties[i].physicalDeviceCount = 1u;
        pPhysicalDeviceGroupProperties[i].physicalDevices[0] = (VkPhysicalDevice)&inst->phys_devs[i];
        pPhysicalDeviceGroupProperties[i].subsetAllocation = VK_FALSE;
    }
    *pPhysicalDeviceGroupCount = c;
    return (c < cnt) ? VK_INCOMPLETE : VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceProperties(
        VkPhysicalDevice physicalDevice, VkPhysicalDeviceProperties *pProperties) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, pd->remote_id);
    RemBuf resp;
    rb_init(&resp, sizeof(*pProperties) + 64u);
    if (icd_rpc(pd->inst, OP_GET_PHYS_DEV_PROPERTIES, 0u, &req, &resp, NULL) == VK_SUCCESS &&
        resp.len >= sizeof(*pProperties)) {
        memcpy(pProperties, resp.data, sizeof(*pProperties));
    }
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceProperties2(
        VkPhysicalDevice physicalDevice, VkPhysicalDeviceProperties2 *pProperties) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    VkStructureType types[VKREM_MAX_PNEXT_NODES];
    VkBaseOutStructure *ptrs[VKREM_MAX_PNEXT_NODES];
    uint32_t cnt = 0u;
    for (VkBaseOutStructure *p = (VkBaseOutStructure *)pProperties->pNext;
         p && cnt < VKREM_MAX_PNEXT_NODES; p = p->pNext) {
        if (vkrem_property_struct_size(p->sType) > 0u) {
            types[cnt] = p->sType;
            ptrs[cnt] = p;
            cnt++;
        }
    }
    RemBuf req;
    rb_init(&req, 256u);
    rb_u64(&req, pd->remote_id);
    rb_u32(&req, cnt);
    for (uint32_t i = 0u; i < cnt; ++i) rb_u32(&req, (uint32_t)types[i]);
    RemBuf resp;
    rb_init(&resp, 4096u);
    if (icd_rpc(pd->inst, OP_GET_PHYS_DEV_PROPERTIES2, 0u, &req, &resp, NULL) == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        rr_read(&rr, &pProperties->properties, sizeof(pProperties->properties));
        uint32_t rcnt = rr_u32(&rr);
        for (uint32_t i = 0u; i < rcnt && !rr.err; ++i) {
            VkStructureType st = (VkStructureType)rr_u32(&rr);
            uint32_t sz = rr_u32(&rr);
            const uint8_t *raw = rr_view(&rr, sz);
            if (!raw) break;
            for (uint32_t j = 0u; j < cnt; ++j) {
                if (ptrs[j]->sType == st && vkrem_property_struct_size(st) == sz) {
                    VkBaseOutStructure *saved_next = ptrs[j]->pNext;
                    memcpy(ptrs[j], raw, sz);
                    ptrs[j]->sType = st;
                    ptrs[j]->pNext = saved_next;
                }
            }
        }
    }
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceFeatures(
        VkPhysicalDevice physicalDevice, VkPhysicalDeviceFeatures *pFeatures) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, pd->remote_id);
    RemBuf resp;
    rb_init(&resp, sizeof(*pFeatures) + 64u);
    if (icd_rpc(pd->inst, OP_GET_PHYS_DEV_FEATURES, 0u, &req, &resp, NULL) == VK_SUCCESS &&
        resp.len >= sizeof(*pFeatures)) {
        memcpy(pFeatures, resp.data, sizeof(*pFeatures));
    }
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceFeatures2(
        VkPhysicalDevice physicalDevice, VkPhysicalDeviceFeatures2 *pFeatures) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    VkStructureType types[VKREM_MAX_PNEXT_NODES];
    VkBaseOutStructure *ptrs[VKREM_MAX_PNEXT_NODES];
    uint32_t cnt = 0u;
    for (VkBaseOutStructure *p = (VkBaseOutStructure *)pFeatures->pNext;
         p && cnt < VKREM_MAX_PNEXT_NODES; p = p->pNext) {
        if (!pd->inst->host_supports_depth_clip &&
            p->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_ENABLE_FEATURES_EXT) {
            ((VkPhysicalDeviceDepthClipEnableFeaturesEXT *)p)->depthClipEnable = VK_FALSE;
            continue;
        }
        if (!pd->inst->host_supports_depth_clip &&
            p->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_CONTROL_FEATURES_EXT) {
            ((VkPhysicalDeviceDepthClipControlFeaturesEXT *)p)->depthClipControl = VK_FALSE;
            continue;
        }
        if (vkrem_feature_struct_size(p->sType) > 0u) {
            types[cnt] = p->sType;
            ptrs[cnt] = p;
            cnt++;
        }
    }
    RemBuf req;
    rb_init(&req, 256u);
    rb_u64(&req, pd->remote_id);
    rb_u32(&req, cnt);
    for (uint32_t i = 0u; i < cnt; ++i) rb_u32(&req, (uint32_t)types[i]);
    RemBuf resp;
    rb_init(&resp, 4096u);
    uint32_t flags = pd->inst->host_supports_depth_clip ? VKREM_FLAG_PIPELINE_DEPTH_CLIP : 0u;
    if (icd_rpc(pd->inst, OP_GET_PHYS_DEV_FEATURES2, flags, &req, &resp, NULL) == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        rr_read(&rr, &pFeatures->features, sizeof(pFeatures->features));
        uint32_t rcnt = rr_u32(&rr);
        for (uint32_t i = 0u; i < rcnt && !rr.err; ++i) {
            VkStructureType st = (VkStructureType)rr_u32(&rr);
            uint32_t sz = rr_u32(&rr);
            const uint8_t *raw = rr_view(&rr, sz);
            if (!raw) break;
            for (uint32_t j = 0u; j < cnt; ++j) {
                if (ptrs[j]->sType == st && vkrem_feature_struct_size(st) == sz) {
                    VkBaseOutStructure *saved_next = ptrs[j]->pNext;
                    memcpy(ptrs[j], raw, sz);
                    ptrs[j]->sType = st;
                    ptrs[j]->pNext = saved_next;
                }
            }
        }
    }
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceQueueFamilyProperties(
        VkPhysicalDevice physicalDevice, uint32_t *pQueueFamilyPropertyCount,
        VkQueueFamilyProperties *pQueueFamilyProperties) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, pd->remote_id);
    RemBuf resp;
    rb_init(&resp, 512u);
    if (icd_rpc(pd->inst, OP_GET_PHYS_DEV_QUEUE_FAMILY_PROPERTIES, 0u, &req, &resp, NULL) == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        uint32_t cnt = rr_u32(&rr);
        if (!pQueueFamilyProperties) {
            *pQueueFamilyPropertyCount = cnt;
        } else {
            uint32_t c = (*pQueueFamilyPropertyCount < cnt) ? *pQueueFamilyPropertyCount : cnt;
            rr_read(&rr, pQueueFamilyProperties, (size_t)c * sizeof(VkQueueFamilyProperties));
            *pQueueFamilyPropertyCount = c;
        }
    }
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceQueueFamilyProperties2(
        VkPhysicalDevice physicalDevice, uint32_t *pQueueFamilyPropertyCount,
        VkQueueFamilyProperties2 *pQueueFamilyProperties) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, pd->remote_id);
    RemBuf resp;
    rb_init(&resp, 512u);
    if (icd_rpc(pd->inst, OP_GET_PHYS_DEV_QUEUE_FAMILY_PROPERTIES2, 0u, &req, &resp, NULL) == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        uint32_t cnt = rr_u32(&rr);
        if (!pQueueFamilyProperties) {
            *pQueueFamilyPropertyCount = cnt;
        } else {
            uint32_t c = (*pQueueFamilyPropertyCount < cnt) ? *pQueueFamilyPropertyCount : cnt;
            for (uint32_t i = 0u; i < c; ++i) {
                rr_read(&rr, &pQueueFamilyProperties[i].queueFamilyProperties,
                        sizeof(VkQueueFamilyProperties));
            }
            *pQueueFamilyPropertyCount = c;
        }
    }
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceMemoryProperties(
        VkPhysicalDevice physicalDevice, VkPhysicalDeviceMemoryProperties *pMemoryProperties) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    if (!pd->has_mem_props) {
        RemBuf req;
        rb_init(&req, 32u);
        rb_u64(&req, pd->remote_id);
        RemBuf resp;
        rb_init(&resp, sizeof(*pMemoryProperties) + 64u);
        if (icd_rpc(pd->inst, OP_GET_PHYS_DEV_MEMORY_PROPERTIES, 0u, &req, &resp, NULL) == VK_SUCCESS &&
            resp.len >= sizeof(*pMemoryProperties)) {
            memcpy(&pd->mem_props, resp.data, sizeof(pd->mem_props));
            pd->has_mem_props = true;
        }
        rb_free(&req);
        rb_free(&resp);
    }
    *pMemoryProperties = pd->mem_props;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceMemoryProperties2(
        VkPhysicalDevice physicalDevice, VkPhysicalDeviceMemoryProperties2 *pMemoryProperties) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    VkStructureType types[VKREM_MAX_PNEXT_NODES];
    VkBaseOutStructure *ptrs[VKREM_MAX_PNEXT_NODES];
    uint32_t cnt = 0u;
    for (VkBaseOutStructure *p = (VkBaseOutStructure *)pMemoryProperties->pNext;
         p && cnt < VKREM_MAX_PNEXT_NODES; p = p->pNext) {
        if (vkrem_memory_prop_struct_size(p->sType) > 0u) {
            types[cnt] = p->sType;
            ptrs[cnt] = p;
            cnt++;
        }
    }
    RemBuf req;
    rb_init(&req, 128u);
    rb_u64(&req, pd->remote_id);
    rb_u32(&req, cnt);
    for (uint32_t i = 0u; i < cnt; ++i) rb_u32(&req, (uint32_t)types[i]);
    RemBuf resp;
    rb_init(&resp, 2048u);
    if (icd_rpc(pd->inst, OP_GET_PHYS_DEV_MEMORY_PROPERTIES2, 0u, &req, &resp, NULL) == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        rr_read(&rr, &pMemoryProperties->memoryProperties, sizeof(VkPhysicalDeviceMemoryProperties));
        if (!rr.err) {
            pd->mem_props = pMemoryProperties->memoryProperties;
            pd->has_mem_props = true;
        }
        uint32_t rcnt = rr_u32(&rr);
        for (uint32_t i = 0u; i < rcnt && !rr.err; ++i) {
            VkStructureType st = (VkStructureType)rr_u32(&rr);
            uint32_t sz = rr_u32(&rr);
            const uint8_t *raw = rr_view(&rr, sz);
            if (!raw) break;
            for (uint32_t j = 0u; j < cnt; ++j) {
                if (ptrs[j]->sType == st && vkrem_memory_prop_struct_size(st) == sz) {
                    VkBaseOutStructure *saved_next = ptrs[j]->pNext;
                    memcpy(ptrs[j], raw, sz);
                    ptrs[j]->sType = st;
                    ptrs[j]->pNext = saved_next;
                }
            }
        }
    }
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_EnumerateDeviceExtensionProperties(
        VkPhysicalDevice physicalDevice, const char *pLayerName,
        uint32_t *pPropertyCount, VkExtensionProperties *pProperties) {
    if (pLayerName && pLayerName[0] != '\0') {
        if (pPropertyCount) *pPropertyCount = 0u;
        return VK_SUCCESS;
    }
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, pd->remote_id);
    RemBuf resp;
    rb_init(&resp, 32768u);
    uint32_t flags = pd->inst->host_supports_depth_clip ? VKREM_FLAG_PIPELINE_DEPTH_CLIP : 0u;
    VkResult vr = icd_rpc(pd->inst, OP_ENUMERATE_DEVICE_EXTENSION_PROPERTIES, flags, &req, &resp, NULL);
    if (vr == VK_SUCCESS || vr == VK_INCOMPLETE) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        uint32_t host_cnt = rr_u32(&rr);
        if (host_cnt > 2048u) host_cnt = 2048u;
        VkExtensionProperties *all =
            (VkExtensionProperties *)calloc((size_t)host_cnt + 1u, sizeof(VkExtensionProperties));
        if (!all) {
            rb_free(&req);
            rb_free(&resp);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        if (host_cnt > 0u) {
            rr_read(&rr, all, (size_t)host_cnt * sizeof(VkExtensionProperties));
        }
        /* Older hosts can still return extensions with no ICD entrypoints.
         * Intersect before both the count-only and the data query. */
        if (rr.err) {
            free(all);
            rb_free(&req);
            rb_free(&resp);
            return VK_ERROR_INITIALIZATION_FAILED;
        }
        uint32_t total = 0u;
        for (uint32_t i = 0u; i < host_cnt; ++i) {
            const char *name = all[i].extensionName;
            if (memchr(name, '\0', sizeof(all[i].extensionName)) &&
                is_supported_device_ext(pd->inst, name)) {
                all[total++] = all[i];
            }
        }
        /* WSI runs locally. Never trust a remote swapchain entry. */
        all[total++] = (VkExtensionProperties){
            .extensionName = VK_KHR_SWAPCHAIN_EXTENSION_NAME,
            .specVersion = VK_KHR_SWAPCHAIN_SPEC_VERSION,
        };
        if (!pProperties) {
            *pPropertyCount = total;
            vr = VK_SUCCESS;
        } else {
            uint32_t c = (*pPropertyCount < total) ? *pPropertyCount : total;
            memcpy(pProperties, all, (size_t)c * sizeof(VkExtensionProperties));
            *pPropertyCount = c;
            vr = (c < total) ? VK_INCOMPLETE : VK_SUCCESS;
        }
        free(all);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceFormatProperties(
        VkPhysicalDevice physicalDevice, VkFormat format, VkFormatProperties *pFormatProperties) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, pd->remote_id);
    rb_u32(&req, (uint32_t)format);
    RemBuf resp;
    rb_init(&resp, 64u);
    memset(pFormatProperties, 0, sizeof(*pFormatProperties));
    if (icd_rpc(pd->inst, OP_GET_PHYS_DEV_FORMAT_PROPERTIES, 0u, &req, &resp, NULL) == VK_SUCCESS &&
        resp.len >= sizeof(*pFormatProperties)) {
        memcpy(pFormatProperties, resp.data, sizeof(*pFormatProperties));
    }
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceFormatProperties2(
        VkPhysicalDevice physicalDevice, VkFormat format, VkFormatProperties2 *pFormatProperties) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, pd->remote_id);
    rb_u32(&req, (uint32_t)format);
    RemBuf resp;
    rb_init(&resp, 128u);
    memset(&pFormatProperties->formatProperties, 0, sizeof(VkFormatProperties));
    if (icd_rpc(pd->inst, OP_GET_PHYS_DEV_FORMAT_PROPERTIES2, 0u, &req, &resp, NULL) == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        rr_read(&rr, &pFormatProperties->formatProperties, sizeof(VkFormatProperties));
        uint64_t lin2 = rr_u64(&rr);
        uint64_t opt2 = rr_u64(&rr);
        uint64_t buf2 = rr_u64(&rr);
        if (!rr.err) {
            for (VkBaseOutStructure *p = (VkBaseOutStructure *)pFormatProperties->pNext; p; p = p->pNext) {
                if (p->sType == VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_3) {
                    VkFormatProperties3 *fp3 = (VkFormatProperties3 *)p;
                    fp3->linearTilingFeatures = lin2;
                    fp3->optimalTilingFeatures = opt2;
                    fp3->bufferFeatures = buf2;
                }
            }
        }
    }
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPhysicalDeviceImageFormatProperties(
        VkPhysicalDevice physicalDevice, VkFormat format, VkImageType type, VkImageTiling tiling,
        VkImageUsageFlags usage, VkImageCreateFlags flags,
        VkImageFormatProperties *pImageFormatProperties) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    RemBuf req;
    rb_init(&req, 64u);
    rb_u64(&req, pd->remote_id);
    rb_u32(&req, (uint32_t)format);
    rb_u32(&req, (uint32_t)type);
    rb_u32(&req, (uint32_t)tiling);
    rb_u32(&req, usage);
    rb_u32(&req, flags);
    RemBuf resp;
    rb_init(&resp, 128u);
    VkResult vr = icd_rpc(pd->inst, OP_GET_PHYS_DEV_IMAGE_FORMAT_PROPERTIES, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS && resp.len >= sizeof(*pImageFormatProperties)) {
        memcpy(pImageFormatProperties, resp.data, sizeof(*pImageFormatProperties));
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPhysicalDeviceImageFormatProperties2(
        VkPhysicalDevice physicalDevice, const VkPhysicalDeviceImageFormatInfo2 *pImageFormatInfo,
        VkImageFormatProperties2 *pImageFormatProperties) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    RemBuf req;
    rb_init(&req, 64u);
    rb_u64(&req, pd->remote_id);
    rb_u32(&req, (uint32_t)pImageFormatInfo->format);
    rb_u32(&req, (uint32_t)pImageFormatInfo->type);
    rb_u32(&req, (uint32_t)pImageFormatInfo->tiling);
    rb_u32(&req, pImageFormatInfo->usage);
    rb_u32(&req, pImageFormatInfo->flags);
    RemBuf resp;
    rb_init(&resp, 128u);
    VkResult vr = icd_rpc(pd->inst, OP_GET_PHYS_DEV_IMAGE_FORMAT_PROPERTIES2, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS && resp.len >= sizeof(VkImageFormatProperties)) {
        memcpy(&pImageFormatProperties->imageFormatProperties, resp.data, sizeof(VkImageFormatProperties));
    }
    rb_free(&req);
    rb_free(&resp);
    for (VkBaseOutStructure *p = (VkBaseOutStructure *)pImageFormatProperties->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES) {
            VkExternalImageFormatProperties *e = (VkExternalImageFormatProperties *)p;
            memset(&e->externalMemoryProperties, 0, sizeof(e->externalMemoryProperties));
        }
    }
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceSparseImageFormatProperties(
        VkPhysicalDevice physicalDevice, VkFormat format, VkImageType type,
        VkSampleCountFlagBits samples, VkImageUsageFlags usage, VkImageTiling tiling,
        uint32_t *pPropertyCount, VkSparseImageFormatProperties *pProperties) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    RemBuf req;
    rb_init(&req, 64u);
    rb_u64(&req, pd->remote_id);
    rb_u32(&req, (uint32_t)format);
    rb_u32(&req, (uint32_t)type);
    rb_u32(&req, (uint32_t)samples);
    rb_u32(&req, usage);
    rb_u32(&req, (uint32_t)tiling);
    RemBuf resp;
    rb_init(&resp, 1024u);
    if (icd_rpc(pd->inst, OP_GET_PHYS_DEV_SPARSE_IMAGE_FORMAT_PROPERTIES, 0u, &req, &resp, NULL) == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        uint32_t cnt = rr_u32(&rr);
        if (!pProperties) {
            *pPropertyCount = cnt;
        } else {
            uint32_t c = (*pPropertyCount < cnt) ? *pPropertyCount : cnt;
            rr_read(&rr, pProperties, (size_t)c * sizeof(VkSparseImageFormatProperties));
            *pPropertyCount = c;
        }
    } else {
        *pPropertyCount = 0u;
    }
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceSparseImageFormatProperties2(
        VkPhysicalDevice physicalDevice, const VkPhysicalDeviceSparseImageFormatInfo2 *pFormatInfo,
        uint32_t *pPropertyCount, VkSparseImageFormatProperties2 *pProperties) {
    if (!pProperties) {
        icd_GetPhysicalDeviceSparseImageFormatProperties(
            physicalDevice, pFormatInfo->format, pFormatInfo->type, pFormatInfo->samples,
            pFormatInfo->usage, pFormatInfo->tiling, pPropertyCount, NULL);
        return;
    }
    uint32_t cnt = *pPropertyCount;
    if (cnt > 32u) cnt = 32u;
    VkSparseImageFormatProperties tmp[32];
    icd_GetPhysicalDeviceSparseImageFormatProperties(
        physicalDevice, pFormatInfo->format, pFormatInfo->type, pFormatInfo->samples,
        pFormatInfo->usage, pFormatInfo->tiling, &cnt, tmp);
    for (uint32_t i = 0u; i < cnt; ++i) pProperties[i].properties = tmp[i];
    *pPropertyCount = cnt;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceExternalBufferProperties(
        VkPhysicalDevice pd, const VkPhysicalDeviceExternalBufferInfo *pInfo,
        VkExternalBufferProperties *pProps) {
    (void)pd;
    (void)pInfo;
    memset(&pProps->externalMemoryProperties, 0, sizeof(pProps->externalMemoryProperties));
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceExternalFenceProperties(
        VkPhysicalDevice pd, const VkPhysicalDeviceExternalFenceInfo *pInfo,
        VkExternalFenceProperties *pProps) {
    (void)pd;
    (void)pInfo;
    pProps->exportFromImportedHandleTypes = 0u;
    pProps->compatibleHandleTypes = 0u;
    pProps->externalFenceFeatures = 0u;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceExternalSemaphoreProperties(
        VkPhysicalDevice pd, const VkPhysicalDeviceExternalSemaphoreInfo *pInfo,
        VkExternalSemaphoreProperties *pProps) {
    (void)pd;
    (void)pInfo;
    pProps->exportFromImportedHandleTypes = 0u;
    pProps->compatibleHandleTypes = 0u;
    pProps->externalSemaphoreFeatures = 0u;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceMultisamplePropertiesEXT(
        VkPhysicalDevice physicalDevice, VkSampleCountFlagBits samples,
        VkMultisamplePropertiesEXT *pMultisampleProperties) {
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    pMultisampleProperties->maxSampleLocationGridSize.width = 0u;
    pMultisampleProperties->maxSampleLocationGridSize.height = 0u;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, pd->remote_id);
    rb_u32(&req, (uint32_t)samples);
    RemBuf resp;
    rb_init(&resp, 32u);
    if (icd_rpc(pd->inst, OP_GET_PHYS_DEV_MULTISAMPLE_PROPERTIES, 0u, &req, &resp, NULL) == VK_SUCCESS &&
        resp.len >= sizeof(VkExtent2D)) {
        memcpy(&pMultisampleProperties->maxSampleLocationGridSize, resp.data, sizeof(VkExtent2D));
    }
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPhysicalDeviceToolProperties(
        VkPhysicalDevice pd, uint32_t *pToolCount, VkPhysicalDeviceToolProperties *pToolProperties) {
    (void)pd;
    (void)pToolProperties;
    if (pToolCount) *pToolCount = 0u;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPhysicalDeviceFragmentShadingRatesKHR(
        VkPhysicalDevice pd, uint32_t *pCount, VkPhysicalDeviceFragmentShadingRateKHR *pRates) {
    (void)pd;
    (void)pRates;
    if (pCount) *pCount = 0u;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL icd_TrimCommandPool(
        VkDevice d, VkCommandPool cp, VkCommandPoolTrimFlags f) {
    (void)d;
    (void)cp;
    (void)f;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetDeviceGroupPeerMemoryFeatures(
        VkDevice d, uint32_t heapIndex, uint32_t localIdx, uint32_t remoteIdx,
        VkPeerMemoryFeatureFlags *pFlags) {
    (void)d;
    (void)heapIndex;
    (void)localIdx;
    (void)remoteIdx;
    if (pFlags) *pFlags = 0u;
}

/* -------------------------------------------------------------------------
 * Device, Queue, Memory
 * ------------------------------------------------------------------------- */
static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateDevice(
        VkPhysicalDevice physicalDevice, const VkDeviceCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkDevice *pDevice) {
    (void)pAllocator;
    IcdPhysDev *pd = (IcdPhysDev *)physicalDevice;
    if (!pd || !pCreateInfo || !pDevice) return VK_ERROR_INITIALIZATION_FAILED;
    if (!pd->has_mem_props) {
        VkPhysicalDeviceMemoryProperties mp;
        icd_GetPhysicalDeviceMemoryProperties(physicalDevice, &mp);
    }

    /* Filter out VK_KHR_swapchain (and non-allowlisted device extensions) before forwarding to host */
    const char *fwd_exts[VKREM_MAX_EXTENSIONS];
    uint32_t fwd_cnt = 0u;
    for (uint32_t i = 0u; i < pCreateInfo->enabledExtensionCount && fwd_cnt < VKREM_MAX_EXTENSIONS; ++i) {
        const char *en = pCreateInfo->ppEnabledExtensionNames[i];
        if (!en) return VK_ERROR_EXTENSION_NOT_PRESENT;
        if (is_guest_wsi_device_ext(en)) continue;
        if (!is_supported_device_ext(pd->inst, en)) return VK_ERROR_EXTENSION_NOT_PRESENT;
        fwd_exts[fwd_cnt++] = en;
    }

    RemBuf req;
    rb_init(&req, 2048u);
    rb_u64(&req, pd->remote_id);
    rb_u32(&req, pCreateInfo->queueCreateInfoCount);
    uint32_t primary_qf = 0u;
    for (uint32_t i = 0u; i < pCreateInfo->queueCreateInfoCount; ++i) {
        const VkDeviceQueueCreateInfo *q = &pCreateInfo->pQueueCreateInfos[i];
        if (i == 0u) primary_qf = q->queueFamilyIndex;
        rb_u32(&req, q->flags);
        rb_u32(&req, q->queueFamilyIndex);
        rb_u32(&req, q->queueCount);
        if (q->queueCount > 0u) {
            rb_write(&req, q->pQueuePriorities, (size_t)q->queueCount * sizeof(float));
        }
    }
    rb_u32(&req, fwd_cnt);
    for (uint32_t i = 0u; i < fwd_cnt; ++i) rb_str(&req, fwd_exts[i]);
    rb_u32(&req, pCreateInfo->pEnabledFeatures ? 1u : 0u);
    if (pCreateInfo->pEnabledFeatures) {
        rb_write(&req, pCreateInfo->pEnabledFeatures, sizeof(VkPhysicalDeviceFeatures));
    }

    const VkBaseInStructure *nodes[VKREM_MAX_PNEXT_NODES];
    size_t sizes[VKREM_MAX_PNEXT_NODES];
    uint32_t pcnt = 0u;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)pCreateInfo->pNext;
         p && pcnt < VKREM_MAX_PNEXT_NODES; p = p->pNext) {
        if (!pd->inst->host_supports_depth_clip &&
            p->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_ENABLE_FEATURES_EXT) {
            if (((const VkPhysicalDeviceDepthClipEnableFeaturesEXT *)p)->depthClipEnable) {
                rb_free(&req);
                return VK_ERROR_FEATURE_NOT_PRESENT;
            }
            continue;
        }
        if (!pd->inst->host_supports_depth_clip &&
            p->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_CONTROL_FEATURES_EXT) {
            if (((const VkPhysicalDeviceDepthClipControlFeaturesEXT *)p)->depthClipControl) {
                rb_free(&req);
                return VK_ERROR_FEATURE_NOT_PRESENT;
            }
            continue;
        }
        size_t sz = (p->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2)
                        ? sizeof(VkPhysicalDeviceFeatures2)
                        : vkrem_feature_struct_size(p->sType);
        if (sz > 0u) {
            nodes[pcnt] = p;
            sizes[pcnt] = sz;
            pcnt++;
        }
    }
    rb_u32(&req, pcnt);
    for (uint32_t i = 0u; i < pcnt; ++i) {
        rb_u32(&req, (uint32_t)nodes[i]->sType);
        rb_u32(&req, (uint32_t)sizes[i]);
        rb_write(&req, nodes[i], sizes[i]);
    }

    RemBuf resp;
    rb_init(&resp, 64u);
    uint32_t want = 0u;
    if (pd->inst->host_supports_depth_clip) want |= VKREM_FLAG_PIPELINE_DEPTH_CLIP;
    if (pd->inst->host_supports_host_composite && pd->inst->enable_host_composite) {
        want |= VKREM_FLAG_HOST_COMPOSITE;
    }
    const char *batch = getenv("ORCHESTELLA_VK_BATCH_RPC");
    if (pd->inst->host_supports_batch_rpc && !(batch && !strcmp(batch, "0"))) {
        want |= VKREM_FLAG_BATCH_RPC;
    }
    if (pd->inst->host_supports_async_present) {
        want |= VKREM_FLAG_ASYNC_PRESENT;
    }
    const char *trace = getenv("ORCHESTELLA_VK_WAYLAND_TRACE");
    if (trace && !strcmp(trace, "1")) want |= VKREM_FLAG_TRACE_DEVICE;
    uint32_t accepted = 0u;
    VkResult vr = icd_rpc(pd->inst, OP_CREATE_DEVICE, want, &req, &resp, &accepted);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        uint64_t dev_id = rr_u64(&rr);
        uint32_t generation = (want & accepted & VKREM_FLAG_TRACE_DEVICE) ? rr_u32(&rr) : 0u;
        IcdDevice *dev = (IcdDevice *)calloc(1u, sizeof(IcdDevice));
        if (!dev || rr.err) {
            free(dev);
            if (!rr.err && dev_id != 0u) {
                RemBuf dreq, dresp;
                rb_init(&dreq, 32u);
                rb_u64(&dreq, dev_id);
                rb_init(&dresp, 32u);
                (void)icd_rpc(pd->inst, OP_DESTROY_DEVICE, 0u, &dreq, &dresp, NULL);
                rb_free(&dreq);
                rb_free(&dresp);
            }
            vr = VK_ERROR_OUT_OF_HOST_MEMORY;
        } else {
            set_loader_magic_value(dev);
            dev->remote_id = dev_id;
            dev->trace_generation = generation;
            dev->inst = pd->inst;
            dev->phys = pd;
            dev->primary_qf = primary_qf;
            dev->host_composite_enabled = ((want & accepted & VKREM_FLAG_HOST_COMPOSITE) != 0u);
            dev->batch_rpc_enabled = ((want & accepted & VKREM_FLAG_BATCH_RPC) != 0u);
            dev->async_present_enabled = ((want & accepted & VKREM_FLAG_ASYNC_PRESENT) != 0u);
            pthread_mutex_init(&dev->batch_lock, NULL);
            pthread_mutex_init(&dev->diag_lock, NULL);
            rb_init(&dev->batch_buf, 4096u);
            dev->next_local_tpl_id = 1u;
            pthread_mutex_init(&dev->mem_lock, NULL);
            const char *perf_env = getenv("ORCHESTELLA_VK_PERF_TRACE");
            dev->trace_wayland = trace && !strcmp(trace, "1");
            const char *regions = getenv("OE_PRESENT_TRACE_REGIONS");
            dev->trace_regions = dev->trace_wayland && regions && !strcmp(regions, "1");
            dev->perf_trace = perf_env && !strcmp(perf_env, "1");
            const char *scene = getenv("ORCHESTELLA_VK_SCENE_TRACE");
            dev->scene_trace = dev->trace_wayland && scene && !strcmp(scene, "1");
            atomic_init(&dev->traced_submits, 0u);
            atomic_init(&dev->submit_epoch, 1u);
            atomic_init(&dev->perf_rpc_count, 0u);
            atomic_init(&dev->perf_batch_ops, 0u);
            atomic_init(&dev->perf_mem_write_bytes, 0u);
            atomic_init(&dev->perf_mem_read_bytes, 0u);
            atomic_init(&dev->perf_mem_write_calls, 0u);
            atomic_init(&dev->perf_mem_read_calls, 0u);
            atomic_init(&dev->perf_resize_rebuilds, 0u);
            atomic_init(&dev->descriptor_failed, false);
            if (dev->trace_wayland) {
                VkPhysicalDeviceProperties props = {0};
                icd_GetPhysicalDeviceProperties(physicalDevice, &props);
                const char *kind = "other";
                if (props.deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU) kind = "integrated";
                if (props.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) kind = "discrete";
                if (props.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU) kind = "cpu";
                fprintf(stderr, "[uml-vk] device=%s\n", kind);
            }
            *pDevice = (VkDevice)dev;
        }
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static bool wsi_teardown_device_retired_wsi(IcdDevice *dev);

static VKAPI_ATTR void VKAPI_CALL icd_DestroyDevice(
        VkDevice device, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev) return;
    dev->in_teardown = true;
    bool had_busy_retired = wsi_teardown_device_retired_wsi(dev);
    if (dev->inst && !dev->inst->lost && dev->inst->fd >= 0) {
        uint32_t tms = dev->inst->teardown_rpc_timeout_ms
                           ? dev->inst->teardown_rpc_timeout_ms : 2000u;
        if (had_busy_retired) {
            /* Retired WSI work was still active when the bounded teardown cap expired.
             * Discard any queued client-side destroy mutations so we never send premature
             * vkDestroyFence/vkFreeCommandBuffers RPCs ahead of OP_DESTROY_DEVICE, and
             * bound OP_DESTROY_DEVICE itself so a wedged host cannot freeze UI teardown. */
            pthread_mutex_lock(&dev->batch_lock);
            rb_reset(&dev->batch_buf);
            dev->batch_count = 0u;
            dev->pending_acq_sem = 0u;
            dev->pending_acq_queue_id = 0u;
            pthread_mutex_unlock(&dev->batch_lock);
        } else {
            (void)dev_batch_flush_and_call(dev, 0u, 0u, NULL, NULL, NULL, NULL);
        }
        if (!dev->inst->lost && dev->inst->fd >= 0) {
            RemBuf req;
            rb_init(&req, 32u);
            rb_u64(&req, dev->remote_id);
            RemBuf resp;
            rb_init(&resp, 32u);
            VkResult dvr = icd_rpc_receive_timeout(
                dev->inst, OP_DESTROY_DEVICE, 0u, &req, &resp,
                NULL, NULL, 0u, NULL, tms);
            if (dvr != VK_SUCCESS) {
                icd_record_first_fail(dev, "destroy_device", "rpc_timeout", 0u, dvr);
            }
            rb_free(&req);
            rb_free(&resp);
        }
    }
    pthread_mutex_destroy(&dev->batch_lock);
    pthread_mutex_destroy(&dev->diag_lock);
    rb_free(&dev->batch_buf);
    while (dev->cmd_bufs) {
        IcdCmdBuf *cb = dev->cmd_bufs;
        dev->cmd_bufs = cb->next;
        rb_free(&cb->stream);
        free(cb);
    }
    while (dev->mems) {
        IcdMem *m = dev->mems;
        dev->mems = m->next;
        free(m->shadow);
        free(m->last_synced);
        free_synced_spans(m->synced);
        free(m);
    }
    while (dev->bufs) {
        IcdBufMeta *b = dev->bufs;
        dev->bufs = b->next;
        free(b);
    }
    while (dev->sems) {
        IcdSemMeta *sm = dev->sems;
        dev->sems = sm->next;
        free(sm);
    }
    while (dev->templates) {
        IcdDescTemplate *t = dev->templates;
        dev->templates = t->next;
        free(t->entries);
        free(t);
    }
    while (dev->queues) {
        IcdQueue *q = dev->queues;
        dev->queues = q->next;
        free(q);
    }
    pthread_mutex_destroy(&dev->mem_lock);
    free(dev);
}

static void icd_get_device_queue_common(VkDevice device, uint32_t opcode, uint32_t flags,
                                        uint32_t queueFamilyIndex, uint32_t queueIndex,
                                        VkQueue *pQueue) {
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev || !pQueue) return;
    pthread_mutex_lock(&dev->mem_lock);
    for (IcdQueue *q = dev->queues; q; q = q->next) {
        if (q->flags == flags && q->qf == queueFamilyIndex && q->qi == queueIndex) {
            *pQueue = (VkQueue)q;
            pthread_mutex_unlock(&dev->mem_lock);
            return;
        }
    }
    pthread_mutex_unlock(&dev->mem_lock);

    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    if (opcode == OP_GET_DEVICE_QUEUE2) rb_u32(&req, flags);
    rb_u32(&req, queueFamilyIndex);
    rb_u32(&req, queueIndex);
    RemBuf resp;
    rb_init(&resp, 32u);
    if (icd_dev_rpc(dev, opcode, 0u, &req, &resp, NULL) == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        uint64_t qid = rr_u64(&rr);
        IcdQueue *q = (IcdQueue *)calloc(1u, sizeof(IcdQueue));
        if (q && !rr.err) {
            set_loader_magic_value(q);
            q->remote_id = qid;
            q->dev = dev;
            q->flags = flags;
            q->qf = queueFamilyIndex;
            q->qi = queueIndex;
            pthread_mutex_lock(&dev->mem_lock);
            q->next = dev->queues;
            dev->queues = q;
            pthread_mutex_unlock(&dev->mem_lock);
            *pQueue = (VkQueue)q;
        } else {
            free(q);
            *pQueue = VK_NULL_HANDLE;
        }
    } else {
        *pQueue = VK_NULL_HANDLE;
    }
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetDeviceQueue(
        VkDevice device, uint32_t queueFamilyIndex, uint32_t queueIndex, VkQueue *pQueue) {
    icd_get_device_queue_common(device, OP_GET_DEVICE_QUEUE, 0u, queueFamilyIndex, queueIndex, pQueue);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetDeviceQueue2(
        VkDevice device, const VkDeviceQueueInfo2 *pQueueInfo, VkQueue *pQueue) {
    if (!pQueueInfo) return;
    icd_get_device_queue_common(device, OP_GET_DEVICE_QUEUE2, pQueueInfo->flags,
                                pQueueInfo->queueFamilyIndex, pQueueInfo->queueIndex, pQueue);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_DeviceWaitIdle(VkDevice device) {
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev) return VK_ERROR_DEVICE_LOST;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_DEVICE_WAIT_IDLE, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
    if (vr == VK_SUCCESS) vr = refresh_coherent(dev, VK_NULL_HANDLE, 0, true);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_QueueWaitIdle(VkQueue queue) {
    IcdQueue *q = (IcdQueue *)queue;
    if (!q || !q->dev) return VK_ERROR_DEVICE_LOST;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, q->dev->remote_id);
    rb_u64(&req, q->remote_id);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(q->dev, OP_QUEUE_WAIT_IDLE, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
    if (vr == VK_SUCCESS) vr = refresh_coherent(q->dev, VK_NULL_HANDLE, 0, false);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_AllocateMemory(
        VkDevice device, const VkMemoryAllocateInfo *pAllocateInfo,
        const VkAllocationCallbacks *pAllocator, VkDeviceMemory *pMemory) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev || !pAllocateInfo || !pMemory) return VK_ERROR_OUT_OF_HOST_MEMORY;
    const VkMemoryDedicatedAllocateInfo *ded = NULL;
    const VkMemoryAllocateFlagsInfo *afi = NULL;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)pAllocateInfo->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO)
            ded = (const VkMemoryDedicatedAllocateInfo *)p;
        if (p->sType == VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_FLAGS_INFO)
            afi = (const VkMemoryAllocateFlagsInfo *)p;
    }
    RemBuf req;
    rb_init(&req, 128u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, pAllocateInfo->allocationSize);
    rb_u32(&req, pAllocateInfo->memoryTypeIndex);
    rb_u32(&req, ded ? 1u : 0u);
    rb_u64(&req, ded ? (uint64_t)ded->image : 0ULL);
    rb_u64(&req, ded ? (uint64_t)ded->buffer : 0ULL);
    rb_u32(&req, afi ? 1u : 0u);
    rb_u32(&req, afi ? afi->flags : 0u);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_ALLOCATE_MEMORY, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        uint64_t id = rr_u64(&rr);
        IcdMem *m = (IcdMem *)calloc(1u, sizeof(IcdMem));
        if (!m || rr.err) {
            free(m);
            if (!rr.err && id != 0u) {
                RemBuf freq, fresp;
                rb_init(&freq, 32u);
                rb_u64(&freq, dev->remote_id);
                rb_u64(&freq, id);
                rb_init(&fresp, 32u);
                (void)icd_dev_rpc(dev, OP_FREE_MEMORY, 0u, &freq, &fresp, NULL);
                rb_free(&freq);
                rb_free(&fresp);
            }
            vr = VK_ERROR_OUT_OF_HOST_MEMORY;
        } else {
            m->remote_id = id;
            m->size = pAllocateInfo->allocationSize;
            m->mem_type = pAllocateInfo->memoryTypeIndex;
            if (m->mem_type < dev->phys->mem_props.memoryTypeCount) {
                VkMemoryPropertyFlags pf = dev->phys->mem_props.memoryTypes[m->mem_type].propertyFlags;
                m->is_host_visible = (pf & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) != 0u;
                m->is_host_coherent = (pf & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) != 0u;
            }
            pthread_mutex_lock(&dev->mem_lock);
            m->next = dev->mems;
            dev->mems = m;
            pthread_mutex_unlock(&dev->mem_lock);
            *pMemory = (VkDeviceMemory)id;
        }
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_FreeMemory(
        VkDevice device, VkDeviceMemory memory, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (memory == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev) return;
    uint64_t id = (uint64_t)memory;
    pthread_mutex_lock(&dev->mem_lock);
    IcdMem **pp = &dev->mems;
    while (*pp && (*pp)->remote_id != id) pp = &(*pp)->next;
    if (*pp) {
        IcdMem *m = *pp;
        *pp = m->next;
        free(m->shadow);
        free(m->last_synced);
        free_synced_spans(m->synced);
        free(m);
    }
    pthread_mutex_unlock(&dev->mem_lock);
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, id);
    (void)dev_batch_enqueue(dev, OP_FREE_MEMORY, 0u, &req);
    rb_free(&req);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_MapMemory(
        VkDevice device, VkDeviceMemory memory, VkDeviceSize offset, VkDeviceSize size,
        VkMemoryMapFlags flags, void **ppData) {
    (void)flags;
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev || !ppData) return VK_ERROR_MEMORY_MAP_FAILED;
    pthread_mutex_lock(&dev->mem_lock);
    IcdMem *m = dev_find_mem_locked(dev, (uint64_t)memory);
    if (!m || offset > m->size) {
        pthread_mutex_unlock(&dev->mem_lock);
        return VK_ERROR_MEMORY_MAP_FAILED;
    }
    uint64_t actual = (size == VK_WHOLE_SIZE) ? (m->size - offset) : size;
    if (actual > m->size - offset) actual = m->size - offset;
    if (!m->shadow) {
        size_t alloc_sz = (size_t)(m->size ? m->size : 64u);
        if (posix_memalign((void **)&m->shadow, 64u, alloc_sz) != 0 ||
            posix_memalign((void **)&m->last_synced, 64u, alloc_sz) != 0) {
            free(m->shadow);
            m->shadow = NULL;
            free(m->last_synced);
            m->last_synced = NULL;
            pthread_mutex_unlock(&dev->mem_lock);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        memset(m->shadow, 0, alloc_sz);
        memset(m->last_synced, 0, alloc_sz);
    }
    VkResult vr = VK_SUCCESS;
    if (m->gpu_dirty) {
        vr = mem_pull_range(dev, m, offset, actual);
    }
    if (vr == VK_SUCCESS) {
        m->mapped = true;
        m->mapped_offset = offset;
        m->mapped_size = actual;
        *ppData = m->shadow + offset;
    }
    pthread_mutex_unlock(&dev->mem_lock);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_UnmapMemory(VkDevice device, VkDeviceMemory memory) {
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev) return;
    pthread_mutex_lock(&dev->mem_lock);
    IcdMem *m = dev_find_mem_locked(dev, (uint64_t)memory);
    if (m && m->mapped) {
        VkResult vr = mem_push_dirty_chunks(dev, m, m->mapped_offset, m->mapped_size);
        if (vr != VK_SUCCESS) {
            icd_record_first_fail(dev, "unmap", "mem_write", 0u, vr);
        }
        m->mapped = false;
    }
    pthread_mutex_unlock(&dev->mem_lock);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_FlushMappedMemoryRanges(
        VkDevice device, uint32_t memoryRangeCount, const VkMappedMemoryRange *pMemoryRanges) {
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev) return VK_ERROR_DEVICE_LOST;
    if (memoryRangeCount == 0u || !pMemoryRanges) return VK_SUCCESS;
    VkResult vr = VK_SUCCESS;

    RemBuf req;
    rb_init(&req, 64u + (size_t)memoryRangeCount * 24u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, memoryRangeCount);

    pthread_mutex_lock(&dev->mem_lock);
    for (uint32_t i = 0u; i < memoryRangeCount; ++i) {
        rb_u64(&req, (uint64_t)pMemoryRanges[i].memory);
        rb_u64(&req, pMemoryRanges[i].offset);
        rb_u64(&req, pMemoryRanges[i].size);
        IcdMem *m = dev_find_mem_locked(dev, (uint64_t)pMemoryRanges[i].memory);
        if (!m || !m->shadow) continue;
        uint64_t off = pMemoryRanges[i].offset;
        if (off > m->size) continue;
        uint64_t sz = (pMemoryRanges[i].size == VK_WHOLE_SIZE) ? (m->size - off) : pMemoryRanges[i].size;
        if (sz > m->size - off) sz = m->size - off;
        vr = mem_push_dirty_chunks(dev, m, off, sz);
        if (vr != VK_SUCCESS) break;
    }
    pthread_mutex_unlock(&dev->mem_lock);

    if (vr == VK_SUCCESS) {
        vr = dev_batch_enqueue(dev, OP_FLUSH_MAPPED_MEMORY_RANGES, 0u, &req);
    }
    rb_free(&req);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_InvalidateMappedMemoryRanges(
        VkDevice device, uint32_t memoryRangeCount, const VkMappedMemoryRange *pMemoryRanges) {
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev) return VK_ERROR_DEVICE_LOST;
    if (memoryRangeCount == 0u || !pMemoryRanges) return VK_SUCCESS;

    RemBuf req;
    rb_init(&req, 64u + (size_t)memoryRangeCount * 24u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, memoryRangeCount);
    for (uint32_t i = 0u; i < memoryRangeCount; ++i) {
        rb_u64(&req, (uint64_t)pMemoryRanges[i].memory);
        rb_u64(&req, pMemoryRanges[i].offset);
        rb_u64(&req, pMemoryRanges[i].size);
    }
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_INVALIDATE_MAPPED_MEMORY_RANGES, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
    if (vr != VK_SUCCESS) return vr;

    pthread_mutex_lock(&dev->mem_lock);
    for (uint32_t i = 0u; i < memoryRangeCount; ++i) {
        IcdMem *m = dev_find_mem_locked(dev, (uint64_t)pMemoryRanges[i].memory);
        if (!m || !m->shadow) continue;
        uint64_t off = pMemoryRanges[i].offset;
        if (off > m->size) continue;
        uint64_t sz = (pMemoryRanges[i].size == VK_WHOLE_SIZE) ? (m->size - off) : pMemoryRanges[i].size;
        if (sz > m->size - off) sz = m->size - off;
        vr = mem_pull_range(dev, m, off, sz);
        if (vr != VK_SUCCESS) break;
    }
    pthread_mutex_unlock(&dev->mem_lock);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetDeviceMemoryCommitment(
        VkDevice device, VkDeviceMemory memory, VkDeviceSize *pCommittedMemoryInBytes) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)memory);
    RemBuf resp;
    rb_init(&resp, 32u);
    *pCommittedMemoryInBytes = 0u;
    if (icd_dev_rpc(dev, OP_GET_DEVICE_MEMORY_COMMITMENT, 0u, &req, &resp, NULL) == VK_SUCCESS &&
        resp.len >= 8u) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        *pCommittedMemoryInBytes = rr_u64(&rr);
    }
    rb_free(&req);
    rb_free(&resp);
}

/* -------------------------------------------------------------------------
 * Buffers, Images, Views, Samplers, Shaders (v1 + v2)
 * ------------------------------------------------------------------------- */
static void fill_mem_req2_pnext(VkMemoryRequirements2 *pMemoryRequirements,
                                uint32_t prefers_ded, uint32_t requires_ded) {
    for (VkBaseOutStructure *p = (VkBaseOutStructure *)pMemoryRequirements->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_MEMORY_DEDICATED_REQUIREMENTS) {
            VkMemoryDedicatedRequirements *dr = (VkMemoryDedicatedRequirements *)p;
            dr->prefersDedicatedAllocation = prefers_ded;
            dr->requiresDedicatedAllocation = requires_ded;
        }
    }
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateBuffer(
        VkDevice device, const VkBufferCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkBuffer *pBuffer) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 128u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, pCreateInfo->flags);
    rb_u64(&req, pCreateInfo->size);
    rb_u32(&req, pCreateInfo->usage);
    rb_u32(&req, (uint32_t)pCreateInfo->sharingMode);
    rb_u32(&req, pCreateInfo->queueFamilyIndexCount);
    if (pCreateInfo->queueFamilyIndexCount > 0u) {
        rb_write(&req, pCreateInfo->pQueueFamilyIndices,
                 (size_t)pCreateInfo->queueFamilyIndexCount * sizeof(uint32_t));
    }
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_CREATE_BUFFER, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        uint64_t id = rr_u64(&rr);
        *pBuffer = (VkBuffer)id;
        IcdBufMeta *bm = (IcdBufMeta *)calloc(1u, sizeof(IcdBufMeta));
        if (bm) {
            bm->remote_id = id;
            bm->usage = pCreateInfo->usage;
            pthread_mutex_lock(&dev->mem_lock);
            bm->next = dev->bufs;
            dev->bufs = bm;
            pthread_mutex_unlock(&dev->mem_lock);
        }
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyBuffer(
        VkDevice device, VkBuffer buffer, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (buffer == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    uint64_t id = (uint64_t)buffer;
    pthread_mutex_lock(&dev->mem_lock);
    IcdBufMeta **pp = &dev->bufs;
    while (*pp && (*pp)->remote_id != id) pp = &(*pp)->next;
    if (*pp) {
        IcdBufMeta *b = *pp;
        *pp = b->next;
        free(b);
    }
    pthread_mutex_unlock(&dev->mem_lock);
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, id);
    (void)dev_batch_enqueue(dev, OP_DESTROY_BUFFER, 0u, &req);
    rb_free(&req);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetBufferMemoryRequirements(
        VkDevice device, VkBuffer buffer, VkMemoryRequirements *pMemoryRequirements) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)buffer);
    RemBuf resp;
    rb_init(&resp, 64u);
    memset(pMemoryRequirements, 0, sizeof(*pMemoryRequirements));
    if (icd_dev_rpc(dev, OP_GET_BUFFER_MEM_REQ, 0u, &req, &resp, NULL) == VK_SUCCESS &&
        resp.len >= sizeof(*pMemoryRequirements)) {
        memcpy(pMemoryRequirements, resp.data, sizeof(*pMemoryRequirements));
    }
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetBufferMemoryRequirements2(
        VkDevice device, const VkBufferMemoryRequirementsInfo2 *pInfo,
        VkMemoryRequirements2 *pMemoryRequirements) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)pInfo->buffer);
    RemBuf resp;
    rb_init(&resp, 64u);
    memset(&pMemoryRequirements->memoryRequirements, 0, sizeof(VkMemoryRequirements));
    if (icd_dev_rpc(dev, OP_GET_BUFFER_MEMORY_REQUIREMENTS2, 0u, &req, &resp, NULL) == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        rr_read(&rr, &pMemoryRequirements->memoryRequirements, sizeof(VkMemoryRequirements));
        uint32_t pref = rr_u32(&rr);
        uint32_t reqd = rr_u32(&rr);
        if (!rr.err) fill_mem_req2_pnext(pMemoryRequirements, pref, reqd);
    }
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetDeviceBufferMemoryRequirements(
        VkDevice device, const VkDeviceBufferMemoryRequirements *pInfo,
        VkMemoryRequirements2 *pMemoryRequirements) {
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev || !pInfo || !pInfo->pCreateInfo || !pMemoryRequirements) return;
    const VkBufferCreateInfo *bci = pInfo->pCreateInfo;
    RemBuf req;
    rb_init(&req, 128u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, bci->flags);
    rb_u64(&req, bci->size);
    rb_u32(&req, bci->usage);
    rb_u32(&req, (uint32_t)bci->sharingMode);
    rb_u32(&req, bci->queueFamilyIndexCount);
    if (bci->queueFamilyIndexCount > 0u) {
        rb_write(&req, bci->pQueueFamilyIndices, (size_t)bci->queueFamilyIndexCount * sizeof(uint32_t));
    }
    RemBuf resp;
    rb_init(&resp, 64u);
    memset(&pMemoryRequirements->memoryRequirements, 0, sizeof(VkMemoryRequirements));
    if (icd_dev_rpc(dev, OP_GET_DEVICE_BUFFER_MEMORY_REQUIREMENTS, 0u, &req, &resp, NULL) == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        rr_read(&rr, &pMemoryRequirements->memoryRequirements, sizeof(VkMemoryRequirements));
        uint32_t pref = rr_u32(&rr);
        uint32_t reqd = rr_u32(&rr);
        if (!rr.err) fill_mem_req2_pnext(pMemoryRequirements, pref, reqd);
    }
    rb_free(&req);
    rb_free(&resp);
}

static void mark_buf_mem_gpu_writable_locked(IcdDevice *dev, VkBuffer buffer, VkDeviceMemory memory) {
    IcdMem *m = dev_find_mem_locked(dev, (uint64_t)memory);
    if (!m) return;
    for (IcdBufMeta *b = dev->bufs; b; b = b->next) {
        if (b->remote_id == (uint64_t)buffer) {
            if (b->usage & (VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_STORAGE_BUFFER_BIT |
                            VK_BUFFER_USAGE_TRANSFORM_FEEDBACK_BUFFER_BIT_EXT |
                            VK_BUFFER_USAGE_TRANSFORM_FEEDBACK_COUNTER_BUFFER_BIT_EXT)) {
                m->can_gpu_write = true;
            }
            break;
        }
    }
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_BindBufferMemory(
        VkDevice device, VkBuffer buffer, VkDeviceMemory memory, VkDeviceSize memoryOffset) {
    IcdDevice *dev = (IcdDevice *)device;
    pthread_mutex_lock(&dev->mem_lock);
    mark_buf_mem_gpu_writable_locked(dev, buffer, memory);
    pthread_mutex_unlock(&dev->mem_lock);
    RemBuf req;
    rb_init(&req, 64u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)buffer);
    rb_u64(&req, (uint64_t)memory);
    rb_u64(&req, memoryOffset);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_BIND_BUFFER_MEM, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_BindBufferMemory2(
        VkDevice device, uint32_t bindInfoCount, const VkBindBufferMemoryInfo *pBindInfos) {
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev) return VK_ERROR_DEVICE_LOST;
    if (bindInfoCount == 0u || !pBindInfos) return VK_SUCCESS;
    RemBuf req;
    rb_init(&req, 32u + (size_t)bindInfoCount * 24u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, bindInfoCount);
    pthread_mutex_lock(&dev->mem_lock);
    for (uint32_t i = 0u; i < bindInfoCount; ++i) {
        mark_buf_mem_gpu_writable_locked(dev, pBindInfos[i].buffer, pBindInfos[i].memory);
        rb_u64(&req, (uint64_t)pBindInfos[i].buffer);
        rb_u64(&req, (uint64_t)pBindInfos[i].memory);
        rb_u64(&req, pBindInfos[i].memoryOffset);
    }
    pthread_mutex_unlock(&dev->mem_lock);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_BIND_BUFFER_MEMORY2, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkDeviceAddress VKAPI_CALL icd_GetBufferDeviceAddress(
        VkDevice device, const VkBufferDeviceAddressInfo *pInfo) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)pInfo->buffer);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkDeviceAddress addr = 0u;
    if (icd_dev_rpc(dev, OP_GET_BUFFER_DEVICE_ADDRESS, 0u, &req, &resp, NULL) == VK_SUCCESS &&
        resp.len >= 8u) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        addr = rr_u64(&rr);
    }
    rb_free(&req);
    rb_free(&resp);
    return addr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateBufferView(
        VkDevice device, const VkBufferViewCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkBufferView *pView) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 64u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, pCreateInfo->flags);
    rb_u64(&req, (uint64_t)pCreateInfo->buffer);
    rb_u32(&req, (uint32_t)pCreateInfo->format);
    rb_u64(&req, pCreateInfo->offset);
    rb_u64(&req, pCreateInfo->range);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_CREATE_BUFFER_VIEW, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        *pView = (VkBufferView)rr_u64(&rr);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyBufferView(
        VkDevice device, VkBufferView bufferView, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (bufferView == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)bufferView);
    RemBuf resp;
    rb_init(&resp, 32u);
    (void)icd_dev_rpc(dev, OP_DESTROY_BUFFER_VIEW, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateImage(
        VkDevice device, const VkImageCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkImage *pImage) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 256u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, pCreateInfo->flags);
    rb_u32(&req, (uint32_t)pCreateInfo->imageType);
    rb_u32(&req, (uint32_t)pCreateInfo->format);
    rb_write(&req, &pCreateInfo->extent, sizeof(VkExtent3D));
    rb_u32(&req, pCreateInfo->mipLevels);
    rb_u32(&req, pCreateInfo->arrayLayers);
    rb_u32(&req, (uint32_t)pCreateInfo->samples);
    rb_u32(&req, (uint32_t)pCreateInfo->tiling);
    rb_u32(&req, pCreateInfo->usage);
    rb_u32(&req, (uint32_t)pCreateInfo->sharingMode);
    rb_u32(&req, pCreateInfo->queueFamilyIndexCount);
    if (pCreateInfo->queueFamilyIndexCount > 0u) {
        rb_write(&req, pCreateInfo->pQueueFamilyIndices,
                 (size_t)pCreateInfo->queueFamilyIndexCount * sizeof(uint32_t));
    }
    rb_u32(&req, (uint32_t)icd_sanitize_layout(pCreateInfo->initialLayout));
    const VkImageFormatListCreateInfo *fl = NULL;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)pCreateInfo->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_IMAGE_FORMAT_LIST_CREATE_INFO)
            fl = (const VkImageFormatListCreateInfo *)p;
    }
    if (fl && fl->viewFormatCount > 0u) {
        rb_u32(&req, fl->viewFormatCount);
        rb_write(&req, fl->pViewFormats, (size_t)fl->viewFormatCount * sizeof(VkFormat));
    } else {
        rb_u32(&req, 0u);
    }
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_CREATE_IMAGE, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        *pImage = (VkImage)rr_u64(&rr);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyImage(
        VkDevice device, VkImage image, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (image == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)image);
    (void)dev_batch_enqueue(dev, OP_DESTROY_IMAGE, 0u, &req);
    rb_free(&req);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetImageMemoryRequirements(
        VkDevice device, VkImage image, VkMemoryRequirements *pMemoryRequirements) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)image);
    RemBuf resp;
    rb_init(&resp, 64u);
    memset(pMemoryRequirements, 0, sizeof(*pMemoryRequirements));
    if (icd_dev_rpc(dev, OP_GET_IMAGE_MEM_REQ, 0u, &req, &resp, NULL) == VK_SUCCESS &&
        resp.len >= sizeof(*pMemoryRequirements)) {
        memcpy(pMemoryRequirements, resp.data, sizeof(*pMemoryRequirements));
    }
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetImageMemoryRequirements2(
        VkDevice device, const VkImageMemoryRequirementsInfo2 *pInfo,
        VkMemoryRequirements2 *pMemoryRequirements) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)pInfo->image);
    RemBuf resp;
    rb_init(&resp, 64u);
    memset(&pMemoryRequirements->memoryRequirements, 0, sizeof(VkMemoryRequirements));
    if (icd_dev_rpc(dev, OP_GET_IMAGE_MEMORY_REQUIREMENTS2, 0u, &req, &resp, NULL) == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        rr_read(&rr, &pMemoryRequirements->memoryRequirements, sizeof(VkMemoryRequirements));
        uint32_t pref = rr_u32(&rr);
        uint32_t reqd = rr_u32(&rr);
        if (!rr.err) fill_mem_req2_pnext(pMemoryRequirements, pref, reqd);
    }
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetDeviceImageMemoryRequirements(
        VkDevice device, const VkDeviceImageMemoryRequirements *pInfo,
        VkMemoryRequirements2 *pMemoryRequirements) {
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev || !pInfo || !pInfo->pCreateInfo || !pMemoryRequirements) return;
    const VkImageCreateInfo *ici = pInfo->pCreateInfo;
    RemBuf req;
    rb_init(&req, 160u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, ici->flags);
    rb_u32(&req, (uint32_t)ici->imageType);
    rb_u32(&req, (uint32_t)ici->format);
    rb_write(&req, &ici->extent, sizeof(VkExtent3D));
    rb_u32(&req, ici->mipLevels);
    rb_u32(&req, ici->arrayLayers);
    rb_u32(&req, (uint32_t)ici->samples);
    rb_u32(&req, (uint32_t)ici->tiling);
    rb_u32(&req, ici->usage);
    rb_u32(&req, (uint32_t)ici->sharingMode);
    rb_u32(&req, ici->queueFamilyIndexCount);
    if (ici->queueFamilyIndexCount > 0u) {
        rb_write(&req, ici->pQueueFamilyIndices, (size_t)ici->queueFamilyIndexCount * sizeof(uint32_t));
    }
    rb_u32(&req, (uint32_t)icd_sanitize_layout(ici->initialLayout));
    rb_u32(&req, (uint32_t)pInfo->planeAspect);
    RemBuf resp;
    rb_init(&resp, 64u);
    memset(&pMemoryRequirements->memoryRequirements, 0, sizeof(VkMemoryRequirements));
    if (icd_dev_rpc(dev, OP_GET_DEVICE_IMAGE_MEMORY_REQUIREMENTS, 0u, &req, &resp, NULL) == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        rr_read(&rr, &pMemoryRequirements->memoryRequirements, sizeof(VkMemoryRequirements));
        uint32_t pref = rr_u32(&rr);
        uint32_t reqd = rr_u32(&rr);
        if (!rr.err) fill_mem_req2_pnext(pMemoryRequirements, pref, reqd);
    }
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_BindImageMemory(
        VkDevice device, VkImage image, VkDeviceMemory memory, VkDeviceSize memoryOffset) {
    IcdDevice *dev = (IcdDevice *)device;
    pthread_mutex_lock(&dev->mem_lock);
    IcdMem *m = dev_find_mem_locked(dev, (uint64_t)memory);
    if (m) m->can_gpu_write = true;
    pthread_mutex_unlock(&dev->mem_lock);
    RemBuf req;
    rb_init(&req, 64u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)image);
    rb_u64(&req, (uint64_t)memory);
    rb_u64(&req, memoryOffset);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_BIND_IMAGE_MEM, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_BindImageMemory2(
        VkDevice device, uint32_t bindInfoCount, const VkBindImageMemoryInfo *pBindInfos) {
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev) return VK_ERROR_DEVICE_LOST;
    if (bindInfoCount == 0u || !pBindInfos) return VK_SUCCESS;
    RemBuf req;
    rb_init(&req, 32u + (size_t)bindInfoCount * 24u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, bindInfoCount);
    pthread_mutex_lock(&dev->mem_lock);
    for (uint32_t i = 0u; i < bindInfoCount; ++i) {
        IcdMem *m = dev_find_mem_locked(dev, (uint64_t)pBindInfos[i].memory);
        if (m) m->can_gpu_write = true;
        rb_u64(&req, (uint64_t)pBindInfos[i].image);
        rb_u64(&req, (uint64_t)pBindInfos[i].memory);
        rb_u64(&req, pBindInfos[i].memoryOffset);
    }
    pthread_mutex_unlock(&dev->mem_lock);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_BIND_IMAGE_MEMORY2, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetImageSubresourceLayout(
        VkDevice device, VkImage image, const VkImageSubresource *pSubresource,
        VkSubresourceLayout *pLayout) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 64u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)image);
    rb_write(&req, pSubresource, sizeof(*pSubresource));
    RemBuf resp;
    rb_init(&resp, 64u);
    memset(pLayout, 0, sizeof(*pLayout));
    if (icd_dev_rpc(dev, OP_GET_IMAGE_SUBRESOURCE_LAYOUT, 0u, &req, &resp, NULL) == VK_SUCCESS &&
        resp.len >= sizeof(*pLayout)) {
        memcpy(pLayout, resp.data, sizeof(*pLayout));
    }
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateImageView(
        VkDevice device, const VkImageViewCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkImageView *pView) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 128u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, pCreateInfo->flags);
    rb_u64(&req, (uint64_t)pCreateInfo->image);
    rb_u32(&req, (uint32_t)pCreateInfo->viewType);
    rb_u32(&req, (uint32_t)pCreateInfo->format);
    rb_write(&req, &pCreateInfo->components, sizeof(VkComponentMapping));
    rb_write(&req, &pCreateInfo->subresourceRange, sizeof(VkImageSubresourceRange));
    const VkImageViewUsageCreateInfo *uci = NULL;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)pCreateInfo->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_IMAGE_VIEW_USAGE_CREATE_INFO)
            uci = (const VkImageViewUsageCreateInfo *)p;
    }
    rb_u32(&req, uci ? 1u : 0u);
    if (uci) rb_u32(&req, uci->usage);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_CREATE_IMAGE_VIEW, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        *pView = (VkImageView)rr_u64(&rr);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyImageView(
        VkDevice device, VkImageView imageView, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (imageView == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)imageView);
    RemBuf resp;
    rb_init(&resp, 32u);
    (void)icd_dev_rpc(dev, OP_DESTROY_IMAGE_VIEW, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateSampler(
        VkDevice device, const VkSamplerCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkSampler *pSampler) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 256u);
    rb_u64(&req, dev->remote_id);
    rb_write(&req, pCreateInfo, sizeof(*pCreateInfo));
    const VkSamplerCustomBorderColorCreateInfoEXT *cbc = NULL;
    const VkSamplerReductionModeCreateInfo *red = NULL;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)pCreateInfo->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_SAMPLER_CUSTOM_BORDER_COLOR_CREATE_INFO_EXT)
            cbc = (const VkSamplerCustomBorderColorCreateInfoEXT *)p;
        if (p->sType == VK_STRUCTURE_TYPE_SAMPLER_REDUCTION_MODE_CREATE_INFO)
            red = (const VkSamplerReductionModeCreateInfo *)p;
    }
    rb_u32(&req, cbc ? 1u : 0u);
    if (cbc) rb_write(&req, cbc, sizeof(*cbc));
    rb_u32(&req, red ? 1u : 0u);
    if (red) rb_u32(&req, (uint32_t)red->reductionMode);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_CREATE_SAMPLER, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        *pSampler = (VkSampler)rr_u64(&rr);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroySampler(
        VkDevice device, VkSampler sampler, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (sampler == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)sampler);
    RemBuf resp;
    rb_init(&resp, 32u);
    (void)icd_dev_rpc(dev, OP_DESTROY_SAMPLER, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateShaderModule(
        VkDevice device, const VkShaderModuleCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkShaderModule *pShaderModule) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, pCreateInfo->codeSize + 64u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, pCreateInfo->flags);
    rb_u32(&req, (uint32_t)pCreateInfo->codeSize);
    rb_write(&req, pCreateInfo->pCode, pCreateInfo->codeSize);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_CREATE_SHADER_MODULE, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        *pShaderModule = (VkShaderModule)rr_u64(&rr);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyShaderModule(
        VkDevice device, VkShaderModule shaderModule, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (shaderModule == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)shaderModule);
    RemBuf resp;
    rb_init(&resp, 32u);
    (void)icd_dev_rpc(dev, OP_DESTROY_SHADER_MODULE, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
}

/* -------------------------------------------------------------------------
 * Descriptors, Templates (v2 host-accelerated + push fallback), RenderPass,
 * Framebuffer, Pipelines
 * ------------------------------------------------------------------------- */
static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateDescriptorSetLayout(
        VkDevice device, const VkDescriptorSetLayoutCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkDescriptorSetLayout *pSetLayout) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 512u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, pCreateInfo->flags);
    rb_u32(&req, pCreateInfo->bindingCount);
    for (uint32_t i = 0u; i < pCreateInfo->bindingCount; ++i) {
        const VkDescriptorSetLayoutBinding *b = &pCreateInfo->pBindings[i];
        rb_u32(&req, b->binding);
        rb_u32(&req, (uint32_t)b->descriptorType);
        rb_u32(&req, b->descriptorCount);
        rb_u32(&req, b->stageFlags);
        bool imm = (b->pImmutableSamplers != NULL && b->descriptorCount > 0u);
        rb_u32(&req, imm ? 1u : 0u);
        if (imm) {
            for (uint32_t j = 0u; j < b->descriptorCount; ++j) {
                rb_u64(&req, (uint64_t)b->pImmutableSamplers[j]);
            }
        }
    }
    const VkDescriptorSetLayoutBindingFlagsCreateInfo *bf = NULL;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)pCreateInfo->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_BINDING_FLAGS_CREATE_INFO)
            bf = (const VkDescriptorSetLayoutBindingFlagsCreateInfo *)p;
    }
    rb_u32(&req, (bf && bf->bindingCount > 0u) ? 1u : 0u);
    if (bf && bf->bindingCount > 0u) {
        rb_u32(&req, bf->bindingCount);
        rb_write(&req, bf->pBindingFlags, (size_t)bf->bindingCount * sizeof(VkDescriptorBindingFlags));
    }
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_CREATE_DESC_SET_LAYOUT, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        *pSetLayout = (VkDescriptorSetLayout)rr_u64(&rr);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyDescriptorSetLayout(
        VkDevice device, VkDescriptorSetLayout descriptorSetLayout,
        const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (descriptorSetLayout == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)descriptorSetLayout);
    RemBuf resp;
    rb_init(&resp, 32u);
    (void)icd_dev_rpc(dev, OP_DESTROY_DESC_SET_LAYOUT, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetDescriptorSetLayoutSupport(
        VkDevice device, const VkDescriptorSetLayoutCreateInfo *pCreateInfo,
        VkDescriptorSetLayoutSupport *pSupport) {
    (void)device;
    (void)pCreateInfo;
    if (pSupport) pSupport->supported = VK_TRUE;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreatePipelineLayout(
        VkDevice device, const VkPipelineLayoutCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkPipelineLayout *pPipelineLayout) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 256u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, pCreateInfo->flags);
    rb_u32(&req, pCreateInfo->setLayoutCount);
    rb_u32(&req, pCreateInfo->pushConstantRangeCount);
    for (uint32_t i = 0u; i < pCreateInfo->setLayoutCount; ++i) {
        rb_u64(&req, (uint64_t)pCreateInfo->pSetLayouts[i]);
    }
    if (pCreateInfo->pushConstantRangeCount > 0u) {
        rb_write(&req, pCreateInfo->pPushConstantRanges,
                 (size_t)pCreateInfo->pushConstantRangeCount * sizeof(VkPushConstantRange));
    }
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_CREATE_PIPELINE_LAYOUT, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        *pPipelineLayout = (VkPipelineLayout)rr_u64(&rr);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyPipelineLayout(
        VkDevice device, VkPipelineLayout pipelineLayout, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (pipelineLayout == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)pipelineLayout);
    RemBuf resp;
    rb_init(&resp, 32u);
    (void)icd_dev_rpc(dev, OP_DESTROY_PIPELINE_LAYOUT, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateDescriptorPool(
        VkDevice device, const VkDescriptorPoolCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkDescriptorPool *pDescriptorPool) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 256u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, pCreateInfo->flags);
    rb_u32(&req, pCreateInfo->maxSets);
    rb_u32(&req, pCreateInfo->poolSizeCount);
    if (pCreateInfo->poolSizeCount > 0u) {
        rb_write(&req, pCreateInfo->pPoolSizes,
                 (size_t)pCreateInfo->poolSizeCount * sizeof(VkDescriptorPoolSize));
    }
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_CREATE_DESC_POOL, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        *pDescriptorPool = (VkDescriptorPool)rr_u64(&rr);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyDescriptorPool(
        VkDevice device, VkDescriptorPool descriptorPool, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (descriptorPool == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)descriptorPool);
    RemBuf resp;
    rb_init(&resp, 32u);
    (void)icd_dev_rpc(dev, OP_DESTROY_DESC_POOL, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_ResetDescriptorPool(
        VkDevice device, VkDescriptorPool descriptorPool, VkDescriptorPoolResetFlags flags) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)descriptorPool);
    rb_u32(&req, flags);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_RESET_DESC_POOL, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_AllocateDescriptorSets(
        VkDevice device, const VkDescriptorSetAllocateInfo *pAllocateInfo,
        VkDescriptorSet *pDescriptorSets) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 256u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)pAllocateInfo->descriptorPool);
    rb_u32(&req, pAllocateInfo->descriptorSetCount);
    for (uint32_t i = 0u; i < pAllocateInfo->descriptorSetCount; ++i) {
        rb_u64(&req, (uint64_t)pAllocateInfo->pSetLayouts[i]);
    }
    const VkDescriptorSetVariableDescriptorCountAllocateInfo *va = NULL;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)pAllocateInfo->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_DESCRIPTOR_SET_VARIABLE_DESCRIPTOR_COUNT_ALLOCATE_INFO)
            va = (const VkDescriptorSetVariableDescriptorCountAllocateInfo *)p;
    }
    rb_u32(&req, (va && va->descriptorSetCount > 0u) ? 1u : 0u);
    if (va && va->descriptorSetCount > 0u) {
        rb_u32(&req, va->descriptorSetCount);
        rb_write(&req, va->pDescriptorCounts, (size_t)va->descriptorSetCount * sizeof(uint32_t));
    }
    RemBuf resp;
    rb_init(&resp, 256u);
    VkResult vr = icd_dev_rpc(dev, OP_ALLOC_DESC_SETS, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        for (uint32_t i = 0u; i < pAllocateInfo->descriptorSetCount; ++i) {
            pDescriptorSets[i] = (VkDescriptorSet)rr_u64(&rr);
        }
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_FreeDescriptorSets(
        VkDevice device, VkDescriptorPool descriptorPool,
        uint32_t descriptorSetCount, const VkDescriptorSet *pDescriptorSets) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 256u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)descriptorPool);
    rb_u32(&req, descriptorSetCount);
    for (uint32_t i = 0u; i < descriptorSetCount; ++i) rb_u64(&req, (uint64_t)pDescriptorSets[i]);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_FREE_DESC_SETS, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_UpdateDescriptorSets(
        VkDevice device, uint32_t descriptorWriteCount, const VkWriteDescriptorSet *pDescriptorWrites,
        uint32_t descriptorCopyCount, const VkCopyDescriptorSet *pDescriptorCopies) {
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev || (descriptorWriteCount > 0u && !pDescriptorWrites) ||
        (descriptorCopyCount > 0u && !pDescriptorCopies)) {
        if (dev) {
            atomic_store(&dev->descriptor_failed, true);
            icd_record_first_fail(dev, "update_desc", "args", 0u, VK_ERROR_INITIALIZATION_FAILED);
        }
        return;
    }
    RemBuf req;
    rb_init(&req, 1024u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, descriptorWriteCount);
    rb_u32(&req, descriptorCopyCount);
    for (uint32_t i = 0u; i < descriptorWriteCount; ++i) {
        if (!serialize_desc_write(&req, &pDescriptorWrites[i], true)) {
            atomic_store(&dev->descriptor_failed, true);
            icd_record_first_fail(dev, "update_desc", "serialize", 0u, VK_ERROR_FEATURE_NOT_PRESENT);
            rb_free(&req);
            return;
        }
    }
    for (uint32_t i = 0u; i < descriptorCopyCount; ++i) {
        rb_u64(&req, (uint64_t)pDescriptorCopies[i].srcSet);
        rb_u32(&req, pDescriptorCopies[i].srcBinding);
        rb_u32(&req, pDescriptorCopies[i].srcArrayElement);
        rb_u64(&req, (uint64_t)pDescriptorCopies[i].dstSet);
        rb_u32(&req, pDescriptorCopies[i].dstBinding);
        rb_u32(&req, pDescriptorCopies[i].dstArrayElement);
        rb_u32(&req, pDescriptorCopies[i].descriptorCount);
    }
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_UPDATE_DESC_SETS, 0u, &req, &resp, NULL);
    if (vr != VK_SUCCESS) {
        atomic_store(&dev->descriptor_failed, true);
        icd_record_first_fail(dev, "update_desc", "rpc", 0u, vr);
    }
    rb_free(&req);
    rb_free(&resp);
}

static size_t descriptor_size(VkDescriptorType type) {
    switch (desc_write_kind(type)) {
    case 0: return 0u;
    case 1: return sizeof(VkDescriptorImageInfo);
    case 3: return sizeof(VkBufferView);
    default: return sizeof(VkDescriptorBufferInfo);
    }
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateDescriptorUpdateTemplate(
        VkDevice device, const VkDescriptorUpdateTemplateCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator,
        VkDescriptorUpdateTemplate *pDescriptorUpdateTemplate) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev || !pCreateInfo || !pDescriptorUpdateTemplate) return VK_ERROR_OUT_OF_HOST_MEMORY;

    uint32_t ecnt = pCreateInfo->descriptorUpdateEntryCount;
    if (ecnt > VKREM_MAX_DESC_BINDINGS) return VK_ERROR_OUT_OF_HOST_MEMORY;
    for (uint32_t i = 0; i < ecnt; ++i) {
        const VkDescriptorUpdateTemplateEntry *e = &pCreateInfo->pDescriptorUpdateEntries[i];
        if (e->descriptorType == VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK)
            return VK_ERROR_FEATURE_NOT_PRESENT;
        size_t item = descriptor_size(e->descriptorType);
        if (!e->descriptorCount || e->descriptorCount > VKREM_MAX_DESC_INFOS ||
            e->offset > SIZE_MAX - item || (e->descriptorCount > 1u &&
            e->stride > (SIZE_MAX - item - e->offset) / (e->descriptorCount - 1u)))
            return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    IcdDescTemplate *t = (IcdDescTemplate *)calloc(1u, sizeof(*t));
    if (!t) return VK_ERROR_OUT_OF_HOST_MEMORY;
    t->templateType = pCreateInfo->templateType;
    t->pipelineBindPoint = pCreateInfo->pipelineBindPoint;
    t->pipelineLayout = pCreateInfo->pipelineLayout;
    t->set = pCreateInfo->set;
    t->entryCount = ecnt;
    if (ecnt > 0u) {
        t->entries = (VkDescriptorUpdateTemplateEntry *)malloc((size_t)ecnt * sizeof(*t->entries));
        if (!t->entries) {
            free(t);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        memcpy(t->entries, pCreateInfo->pDescriptorUpdateEntries, (size_t)ecnt * sizeof(*t->entries));
    }

    /* Keep the caller's offsets locally. Pack independent wire slots so
     * gaps, trailing strides and overlapping entries never reach the host.
     * The host translates handles in place, once per wire slot. */
    if (ecnt > 0u) {
        RemBuf req;
        rb_init(&req, 128u + (size_t)ecnt * 32u);
        rb_u64(&req, dev->remote_id);
        rb_u32(&req, pCreateInfo->flags);
        rb_u32(&req, (uint32_t)pCreateInfo->templateType);
        rb_u64(&req, (uint64_t)pCreateInfo->descriptorSetLayout);
        rb_u64(&req, (uint64_t)pCreateInfo->pipelineLayout);
        rb_u32(&req, (uint32_t)pCreateInfo->pipelineBindPoint);
        rb_u32(&req, pCreateInfo->set);
        rb_u32(&req, ecnt);
        for (uint32_t i = 0u; i < ecnt; ++i) {
            const VkDescriptorUpdateTemplateEntry *e = &t->entries[i];
            rb_u32(&req, e->dstBinding);
            rb_u32(&req, e->dstArrayElement);
            rb_u32(&req, e->descriptorCount);
            rb_u32(&req, (uint32_t)e->descriptorType);
            size_t item = descriptor_size(e->descriptorType);
            rb_u64(&req, t->data_size);
            rb_u64(&req, item);
            t->data_size += item * e->descriptorCount;
        }
        RemBuf resp;
        rb_init(&resp, 32u);
        VkResult vr = icd_dev_rpc(dev, OP_CREATE_DESC_UPDATE_TEMPLATE, 0u, &req, &resp, NULL);
        if (vr == VK_SUCCESS) {
            RemReader rr;
            rr_init(&rr, resp.data, resp.len);
            t->remote_id = rr_u64(&rr);
        } else if (vr != VK_ERROR_EXTENSION_NOT_PRESENT && vr != VK_ERROR_FEATURE_NOT_PRESENT) {
            rb_free(&req);
            rb_free(&resp);
            free(t->entries);
            free(t);
            return vr;
        }
        rb_free(&req);
        rb_free(&resp);
    }

    pthread_mutex_lock(&dev->mem_lock);
    t->handle_id = t->remote_id ? t->remote_id : ((1ULL << 63) | dev->next_local_tpl_id++);
    t->next = dev->templates;
    dev->templates = t;
    pthread_mutex_unlock(&dev->mem_lock);
    *pDescriptorUpdateTemplate = (VkDescriptorUpdateTemplate)t->handle_id;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyDescriptorUpdateTemplate(
        VkDevice device, VkDescriptorUpdateTemplate descriptorUpdateTemplate,
        const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (descriptorUpdateTemplate == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    uint64_t id = (uint64_t)descriptorUpdateTemplate;
    uint64_t remote_id = 0u;
    pthread_mutex_lock(&dev->mem_lock);
    IcdDescTemplate **pp = &dev->templates;
    while (*pp && (*pp)->handle_id != id) pp = &(*pp)->next;
    if (*pp) {
        IcdDescTemplate *t = *pp;
        *pp = t->next;
        remote_id = t->remote_id;
        free(t->entries);
        free(t);
    }
    pthread_mutex_unlock(&dev->mem_lock);
    if (remote_id != 0u) {
        RemBuf req;
        rb_init(&req, 32u);
        rb_u64(&req, dev->remote_id);
        rb_u64(&req, remote_id);
        RemBuf resp;
        rb_init(&resp, 32u);
        (void)icd_dev_rpc(dev, OP_DESTROY_DESC_UPDATE_TEMPLATE, 0u, &req, &resp, NULL);
        rb_free(&req);
        rb_free(&resp);
    }
}

static uint32_t unpack_template_writes(const IcdDescTemplate *t, VkDescriptorSet dstSet, const void *pData,
                                       VkWriteDescriptorSet *writes, VkDescriptorImageInfo *imgs,
                                       VkDescriptorBufferInfo *bufs, VkBufferView *texs) {
    uint32_t iu = 0u, bu = 0u, tu = 0u;
    uint32_t out_writes = 0u;
    const uint8_t *base = (const uint8_t *)pData;
    for (uint32_t i = 0u; i < t->entryCount; ++i) {
        const VkDescriptorUpdateTemplateEntry *e = &t->entries[i];
        uint32_t kind = desc_write_kind(e->descriptorType);
        uint32_t cnt = e->descriptorCount;
        if (kind == 1u) {
            if (cnt > VKREM_MAX_DESC_INFOS - iu) cnt = VKREM_MAX_DESC_INFOS - iu;
            if (cnt == 0u) continue;
            size_t step = e->stride;
            VkWriteDescriptorSet *w = &writes[out_writes++];
            memset(w, 0, sizeof(*w));
            w->sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
            w->dstSet = dstSet;
            w->dstBinding = e->dstBinding;
            w->dstArrayElement = e->dstArrayElement;
            w->descriptorCount = cnt;
            w->descriptorType = e->descriptorType;
            w->pImageInfo = &imgs[iu];
            for (uint32_t j = 0u; j < cnt; ++j) {
                imgs[iu++] = descriptor_image(e->descriptorType, base + e->offset + (size_t)j * step);
            }
        } else if (kind == 2u) {
            if (cnt > VKREM_MAX_DESC_INFOS - bu) cnt = VKREM_MAX_DESC_INFOS - bu;
            if (cnt == 0u) continue;
            size_t step = e->stride;
            VkWriteDescriptorSet *w = &writes[out_writes++];
            memset(w, 0, sizeof(*w));
            w->sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
            w->dstSet = dstSet;
            w->dstBinding = e->dstBinding;
            w->dstArrayElement = e->dstArrayElement;
            w->descriptorCount = cnt;
            w->descriptorType = e->descriptorType;
            w->pBufferInfo = &bufs[bu];
            for (uint32_t j = 0u; j < cnt; ++j) {
                memcpy(&bufs[bu++], base + e->offset + (size_t)j * step, sizeof(VkDescriptorBufferInfo));
            }
        } else {
            if (cnt > VKREM_MAX_DESC_INFOS - tu) cnt = VKREM_MAX_DESC_INFOS - tu;
            if (cnt == 0u) continue;
            size_t step = e->stride;
            VkWriteDescriptorSet *w = &writes[out_writes++];
            memset(w, 0, sizeof(*w));
            w->sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
            w->dstSet = dstSet;
            w->dstBinding = e->dstBinding;
            w->dstArrayElement = e->dstArrayElement;
            w->descriptorCount = cnt;
            w->descriptorType = e->descriptorType;
            w->pTexelBufferView = &texs[tu];
            for (uint32_t j = 0u; j < cnt; ++j) {
                memcpy(&texs[tu++], base + e->offset + (size_t)j * step, sizeof(VkBufferView));
            }
        }
    }
    return out_writes;
}

static VKAPI_ATTR void VKAPI_CALL icd_UpdateDescriptorSetWithTemplate(
        VkDevice device, VkDescriptorSet descriptorSet,
        VkDescriptorUpdateTemplate descriptorUpdateTemplate, const void *pData) {
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev || !pData) return;

    uint64_t remote_id = 0u;
    size_t data_size = 0u;
    uint32_t out_writes = 0u;
    VkWriteDescriptorSet *writes = NULL;
    VkDescriptorImageInfo *imgs = NULL;
    VkDescriptorBufferInfo *bufs = NULL;
    VkBufferView *texs = NULL;
    RemBuf req;
    memset(&req, 0, sizeof(req));
    bool have_req = false;

    pthread_mutex_lock(&dev->mem_lock);
    IcdDescTemplate *t = NULL;
    for (IcdDescTemplate *it = dev->templates; it; it = it->next) {
        if (it->handle_id == (uint64_t)descriptorUpdateTemplate) {
            t = it;
            break;
        }
    }
    if (t && t->entryCount > 0u) {
        remote_id = t->remote_id;
        data_size = t->data_size;
        if (remote_id != 0u && data_size > 0u) {
            /* Serialize under mem_lock so a concurrent DestroyDescriptorUpdateTemplate
             * cannot free t->entries while we read it. */
            rb_init(&req, 64u + data_size);
            rb_u64(&req, dev->remote_id);
            rb_u64(&req, (uint64_t)descriptorSet);
            rb_u64(&req, remote_id);
            rb_u32(&req, (uint32_t)data_size);
            bool bad_type = false;
            for (uint32_t i = 0; i < t->entryCount && !bad_type; ++i) {
                const VkDescriptorUpdateTemplateEntry *e = &t->entries[i];
                uint32_t kind = desc_write_kind(e->descriptorType);
                if (kind == 0u) {
                    bad_type = true;
                    break;
                }
                for (uint32_t j = 0; j < e->descriptorCount; ++j) {
                    const uint8_t *src = (const uint8_t *)pData + e->offset + j * e->stride;
                    if (kind == 1u) {
                        VkDescriptorImageInfo image = descriptor_image(e->descriptorType, src);
                        rb_write(&req, &image, sizeof(image));
                    } else {
                        rb_write(&req, src, descriptor_size(e->descriptorType));
                    }
                }
            }
            if (bad_type || req.oom) {
                rb_free(&req);
                atomic_store(&dev->descriptor_failed, true);
                icd_record_first_fail(dev, "desc_tpl", "serialize", 0u,
                                      bad_type ? VK_ERROR_FEATURE_NOT_PRESENT : VK_ERROR_OUT_OF_HOST_MEMORY);
                pthread_mutex_unlock(&dev->mem_lock);
                return;
            }
            have_req = true;
        } else {
            writes = (VkWriteDescriptorSet *)calloc(t->entryCount, sizeof(*writes));
            imgs = (VkDescriptorImageInfo *)calloc(VKREM_MAX_DESC_INFOS, sizeof(*imgs));
            bufs = (VkDescriptorBufferInfo *)calloc(VKREM_MAX_DESC_INFOS, sizeof(*bufs));
            texs = (VkBufferView *)calloc(VKREM_MAX_DESC_INFOS, sizeof(*texs));
            if (writes && imgs && bufs && texs) {
                out_writes = unpack_template_writes(t, descriptorSet, pData, writes, imgs, bufs, texs);
            }
        }
    }
    pthread_mutex_unlock(&dev->mem_lock);

    if (have_req) {
        RemBuf resp;
        rb_init(&resp, 32u);
        VkResult vr = icd_dev_rpc(dev, OP_UPDATE_DESC_SET_WITH_TEMPLATE, 0u, &req, &resp, NULL);
        if (vr != VK_SUCCESS) {
            atomic_store(&dev->descriptor_failed, true);
            icd_record_first_fail(dev, "desc_tpl", "rpc", 0u, vr);
        }
        rb_free(&req);
        rb_free(&resp);
        return;
    }

    if (out_writes > 0u && writes) {
        icd_UpdateDescriptorSets(device, out_writes, writes, 0u, NULL);
    }
    free(writes);
    free(imgs);
    free(bufs);
    free(texs);
}

static VKAPI_ATTR void VKAPI_CALL icd_CmdPushDescriptorSetWithTemplateKHR(
        VkCommandBuffer commandBuffer, VkDescriptorUpdateTemplate descriptorUpdateTemplate,
        VkPipelineLayout layout, uint32_t set, const void *pData) {
    IcdCmdBuf *cb = (IcdCmdBuf *)commandBuffer;
    if (!cb || !cb->dev || !pData) return;
    IcdDevice *dev = cb->dev;

    VkPipelineBindPoint bind_point = VK_PIPELINE_BIND_POINT_GRAPHICS;
    uint32_t out_writes = 0u;
    VkWriteDescriptorSet *writes = NULL;
    VkDescriptorImageInfo *imgs = NULL;
    VkDescriptorBufferInfo *bufs = NULL;
    VkBufferView *texs = NULL;

    pthread_mutex_lock(&dev->mem_lock);
    IcdDescTemplate *t = NULL;
    for (IcdDescTemplate *it = dev->templates; it; it = it->next) {
        if (it->handle_id == (uint64_t)descriptorUpdateTemplate) {
            t = it;
            break;
        }
    }
    if (t && t->entryCount > 0u) {
        bind_point = t->pipelineBindPoint;
        writes = (VkWriteDescriptorSet *)calloc(t->entryCount, sizeof(*writes));
        imgs = (VkDescriptorImageInfo *)calloc(VKREM_MAX_DESC_INFOS, sizeof(*imgs));
        bufs = (VkDescriptorBufferInfo *)calloc(VKREM_MAX_DESC_INFOS, sizeof(*bufs));
        texs = (VkBufferView *)calloc(VKREM_MAX_DESC_INFOS, sizeof(*texs));
        if (writes && imgs && bufs && texs) {
            out_writes = unpack_template_writes(t, VK_NULL_HANDLE, pData, writes, imgs, bufs, texs);
        }
    }
    pthread_mutex_unlock(&dev->mem_lock);

    if (out_writes > 0u && writes) {
        icd_CmdPushDescriptorSetKHR(commandBuffer, bind_point, layout, set, out_writes, writes);
    }
    free(writes);
    free(imgs);
    free(bufs);
    free(texs);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateRenderPass(
        VkDevice device, const VkRenderPassCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkRenderPass *pRenderPass) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 1024u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, pCreateInfo->flags);
    rb_u32(&req, pCreateInfo->attachmentCount);
    rb_u32(&req, pCreateInfo->subpassCount);
    rb_u32(&req, pCreateInfo->dependencyCount);
    for (uint32_t i = 0u; i < pCreateInfo->attachmentCount; ++i) {
        VkAttachmentDescription ad = pCreateInfo->pAttachments[i];
        ad.initialLayout = icd_sanitize_layout(ad.initialLayout);
        ad.finalLayout = icd_sanitize_layout(ad.finalLayout);
        rb_write(&req, &ad, sizeof(ad));
    }
    for (uint32_t i = 0u; i < pCreateInfo->subpassCount; ++i) {
        const VkSubpassDescription *sd = &pCreateInfo->pSubpasses[i];
        rb_u32(&req, sd->flags);
        rb_u32(&req, (uint32_t)sd->pipelineBindPoint);
        rb_u32(&req, sd->inputAttachmentCount);
        rb_u32(&req, sd->colorAttachmentCount);
        rb_u32(&req, sd->pResolveAttachments ? 1u : 0u);
        rb_u32(&req, sd->pDepthStencilAttachment ? 1u : 0u);
        rb_u32(&req, sd->preserveAttachmentCount);
        for (uint32_t j = 0u; j < sd->inputAttachmentCount; ++j) {
            VkAttachmentReference ar = sd->pInputAttachments[j];
            ar.layout = icd_sanitize_layout(ar.layout);
            rb_write(&req, &ar, sizeof(ar));
        }
        for (uint32_t j = 0u; j < sd->colorAttachmentCount; ++j) {
            VkAttachmentReference ar = sd->pColorAttachments[j];
            ar.layout = icd_sanitize_layout(ar.layout);
            rb_write(&req, &ar, sizeof(ar));
        }
        if (sd->pResolveAttachments && sd->colorAttachmentCount > 0u) {
            for (uint32_t j = 0u; j < sd->colorAttachmentCount; ++j) {
                VkAttachmentReference ar = sd->pResolveAttachments[j];
                ar.layout = icd_sanitize_layout(ar.layout);
                rb_write(&req, &ar, sizeof(ar));
            }
        }
        if (sd->pDepthStencilAttachment) {
            VkAttachmentReference ar = *sd->pDepthStencilAttachment;
            ar.layout = icd_sanitize_layout(ar.layout);
            rb_write(&req, &ar, sizeof(ar));
        }
        if (sd->preserveAttachmentCount > 0u) {
            rb_write(&req, sd->pPreserveAttachments,
                     (size_t)sd->preserveAttachmentCount * sizeof(uint32_t));
        }
    }
    if (pCreateInfo->dependencyCount > 0u) {
        rb_write(&req, pCreateInfo->pDependencies,
                 (size_t)pCreateInfo->dependencyCount * sizeof(VkSubpassDependency));
    }
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_CREATE_RENDER_PASS, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        *pRenderPass = (VkRenderPass)rr_u64(&rr);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateRenderPass2(
        VkDevice device, const VkRenderPassCreateInfo2 *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkRenderPass *pRenderPass) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 1024u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, pCreateInfo->flags);
    rb_u32(&req, pCreateInfo->attachmentCount);
    rb_u32(&req, pCreateInfo->subpassCount);
    rb_u32(&req, pCreateInfo->dependencyCount);
    rb_u32(&req, pCreateInfo->correlatedViewMaskCount);
    for (uint32_t i = 0u; i < pCreateInfo->attachmentCount; ++i) {
        VkAttachmentDescription2 ad = pCreateInfo->pAttachments[i];
        ad.initialLayout = icd_sanitize_layout(ad.initialLayout);
        ad.finalLayout = icd_sanitize_layout(ad.finalLayout);
        rb_write(&req, &ad, sizeof(ad));
    }
    for (uint32_t i = 0u; i < pCreateInfo->subpassCount; ++i) {
        const VkSubpassDescription2 *sd = &pCreateInfo->pSubpasses[i];
        rb_u32(&req, sd->flags);
        rb_u32(&req, (uint32_t)sd->pipelineBindPoint);
        rb_u32(&req, sd->viewMask);
        rb_u32(&req, sd->inputAttachmentCount);
        rb_u32(&req, sd->colorAttachmentCount);
        rb_u32(&req, sd->pResolveAttachments ? 1u : 0u);
        rb_u32(&req, sd->pDepthStencilAttachment ? 1u : 0u);
        rb_u32(&req, sd->preserveAttachmentCount);
        for (uint32_t j = 0u; j < sd->inputAttachmentCount; ++j) {
            VkAttachmentReference2 ar = sd->pInputAttachments[j];
            ar.layout = icd_sanitize_layout(ar.layout);
            rb_write(&req, &ar, sizeof(ar));
        }
        for (uint32_t j = 0u; j < sd->colorAttachmentCount; ++j) {
            VkAttachmentReference2 ar = sd->pColorAttachments[j];
            ar.layout = icd_sanitize_layout(ar.layout);
            rb_write(&req, &ar, sizeof(ar));
        }
        if (sd->pResolveAttachments && sd->colorAttachmentCount > 0u) {
            for (uint32_t j = 0u; j < sd->colorAttachmentCount; ++j) {
                VkAttachmentReference2 ar = sd->pResolveAttachments[j];
                ar.layout = icd_sanitize_layout(ar.layout);
                rb_write(&req, &ar, sizeof(ar));
            }
        }
        if (sd->pDepthStencilAttachment) {
            VkAttachmentReference2 ar = *sd->pDepthStencilAttachment;
            ar.layout = icd_sanitize_layout(ar.layout);
            rb_write(&req, &ar, sizeof(ar));
        }
        if (sd->preserveAttachmentCount > 0u) {
            rb_write(&req, sd->pPreserveAttachments,
                     (size_t)sd->preserveAttachmentCount * sizeof(uint32_t));
        }
    }
    if (pCreateInfo->dependencyCount > 0u) {
        rb_write(&req, pCreateInfo->pDependencies,
                 (size_t)pCreateInfo->dependencyCount * sizeof(VkSubpassDependency2));
    }
    if (pCreateInfo->correlatedViewMaskCount > 0u) {
        rb_write(&req, pCreateInfo->pCorrelatedViewMasks,
                 (size_t)pCreateInfo->correlatedViewMaskCount * sizeof(uint32_t));
    }
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_CREATE_RENDER_PASS2, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        *pRenderPass = (VkRenderPass)rr_u64(&rr);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyRenderPass(
        VkDevice device, VkRenderPass renderPass, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (renderPass == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)renderPass);
    RemBuf resp;
    rb_init(&resp, 32u);
    (void)icd_dev_rpc(dev, OP_DESTROY_RENDER_PASS, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR void VKAPI_CALL icd_GetRenderAreaGranularity(
        VkDevice device, VkRenderPass renderPass, VkExtent2D *pGranularity) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)renderPass);
    RemBuf resp;
    rb_init(&resp, 32u);
    pGranularity->width = 1u;
    pGranularity->height = 1u;
    if (icd_dev_rpc(dev, OP_GET_RENDER_AREA_GRANULARITY, 0u, &req, &resp, NULL) == VK_SUCCESS &&
        resp.len >= sizeof(*pGranularity)) {
        memcpy(pGranularity, resp.data, sizeof(*pGranularity));
    }
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateFramebuffer(
        VkDevice device, const VkFramebufferCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkFramebuffer *pFramebuffer) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    const VkFramebufferAttachmentsCreateInfo *faci = NULL;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)pCreateInfo->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_FRAMEBUFFER_ATTACHMENTS_CREATE_INFO)
            faci = (const VkFramebufferAttachmentsCreateInfo *)p;
    }
    RemBuf req;
    rb_init(&req, 256u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, pCreateInfo->flags);
    rb_u64(&req, (uint64_t)pCreateInfo->renderPass);
    rb_u32(&req, pCreateInfo->attachmentCount);
    rb_u32(&req, pCreateInfo->width);
    rb_u32(&req, pCreateInfo->height);
    rb_u32(&req, pCreateInfo->layers);
    for (uint32_t i = 0u; i < pCreateInfo->attachmentCount; ++i) {
        rb_u64(&req, pCreateInfo->pAttachments ? (uint64_t)pCreateInfo->pAttachments[i] : 0ULL);
    }
    rb_u32(&req, faci ? faci->attachmentImageInfoCount : 0u);
    if (faci) {
        for (uint32_t i = 0u; i < faci->attachmentImageInfoCount; ++i) {
            const VkFramebufferAttachmentImageInfo *ai = &faci->pAttachmentImageInfos[i];
            rb_u32(&req, ai->flags);
            rb_u32(&req, ai->usage);
            rb_u32(&req, ai->width);
            rb_u32(&req, ai->height);
            rb_u32(&req, ai->layerCount);
            rb_u32(&req, ai->viewFormatCount);
            if (ai->viewFormatCount > 0u) {
                rb_write(&req, ai->pViewFormats, (size_t)ai->viewFormatCount * sizeof(VkFormat));
            }
        }
    }
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_CREATE_FRAMEBUFFER, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        *pFramebuffer = (VkFramebuffer)rr_u64(&rr);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyFramebuffer(
        VkDevice device, VkFramebuffer framebuffer, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (framebuffer == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)framebuffer);
    RemBuf resp;
    rb_init(&resp, 32u);
    (void)icd_dev_rpc(dev, OP_DESTROY_FRAMEBUFFER, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreatePipelineCache(
        VkDevice device, const VkPipelineCacheCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkPipelineCache *pPipelineCache) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, pCreateInfo->initialDataSize + 64u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, pCreateInfo->flags);
    rb_u32(&req, (uint32_t)pCreateInfo->initialDataSize);
    if (pCreateInfo->initialDataSize > 0u) {
        rb_write(&req, pCreateInfo->pInitialData, pCreateInfo->initialDataSize);
    }
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_CREATE_PIPELINE_CACHE, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        *pPipelineCache = (VkPipelineCache)rr_u64(&rr);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyPipelineCache(
        VkDevice device, VkPipelineCache pipelineCache, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (pipelineCache == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)pipelineCache);
    RemBuf resp;
    rb_init(&resp, 32u);
    (void)icd_dev_rpc(dev, OP_DESTROY_PIPELINE_CACHE, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPipelineCacheData(
        VkDevice device, VkPipelineCache pipelineCache, size_t *pDataSize, void *pData) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)pipelineCache);
    RemBuf resp;
    rb_init(&resp, 4096u);
    VkResult vr = icd_dev_rpc(dev, OP_GET_PIPELINE_CACHE_DATA, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        uint32_t sz = rr_u32(&rr);
        if (!pData) {
            *pDataSize = sz;
        } else {
            size_t c = (*pDataSize < sz) ? *pDataSize : sz;
            rr_read(&rr, pData, c);
            *pDataSize = c;
            if (c < sz) vr = VK_INCOMPLETE;
        }
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_MergePipelineCaches(
        VkDevice device, VkPipelineCache dstCache,
        uint32_t srcCacheCount, const VkPipelineCache *pSrcCaches) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 128u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)dstCache);
    rb_u32(&req, srcCacheCount);
    for (uint32_t i = 0u; i < srcCacheCount; ++i) rb_u64(&req, (uint64_t)pSrcCaches[i]);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_MERGE_PIPELINE_CACHES, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

/* Optional prefix per create info, independent of dynamic rendering. A
 * missing node differs from explicitly disabling clipping or depth remap. */
static VkResult icd_pack_depth_clip(RemBuf *req, const VkGraphicsPipelineCreateInfo *g,
                                    bool supported) {
    const VkPipelineRasterizationDepthClipStateCreateInfoEXT *raster = NULL;
    const VkPipelineViewportDepthClipControlCreateInfoEXT *viewport = NULL;
    uint32_t count = 0;
    for (const VkBaseInStructure *p = g->pRasterizationState ? g->pRasterizationState->pNext : NULL;
         p; p = p->pNext) {
        if (++count > VKREM_MAX_PNEXT_NODES || p->sType == VKREM_DEPTH_CLIP_CONTROL_STYPE)
            return VK_ERROR_INITIALIZATION_FAILED;
        if (p->sType != VKREM_DEPTH_CLIP_ENABLE_STYPE) continue;
        if (raster) return VK_ERROR_INITIALIZATION_FAILED;
        raster = (const VkPipelineRasterizationDepthClipStateCreateInfoEXT *)p;
        if (raster->flags || raster->depthClipEnable > VK_TRUE) return VK_ERROR_INITIALIZATION_FAILED;
    }
    count = 0;
    for (const VkBaseInStructure *p = g->pViewportState ? g->pViewportState->pNext : NULL;
         p; p = p->pNext) {
        if (++count > VKREM_MAX_PNEXT_NODES || p->sType == VKREM_DEPTH_CLIP_ENABLE_STYPE)
            return VK_ERROR_INITIALIZATION_FAILED;
        if (p->sType != VKREM_DEPTH_CLIP_CONTROL_STYPE) continue;
        if (viewport) return VK_ERROR_INITIALIZATION_FAILED;
        viewport = (const VkPipelineViewportDepthClipControlCreateInfoEXT *)p;
        if (viewport->negativeOneToOne > VK_TRUE) return VK_ERROR_INITIALIZATION_FAILED;
    }
    if (!supported) return (raster || viewport) ? VK_ERROR_FEATURE_NOT_PRESENT : VK_SUCCESS;
    rb_u32(req, (raster ? VKREM_CLIP_RASTER : 0u) | (viewport ? VKREM_CLIP_VIEWPORT : 0u));
    if (raster) {
        rb_u32(req, raster->flags);
        rb_u32(req, raster->depthClipEnable);
    }
    if (viewport) rb_u32(req, viewport->negativeOneToOne);
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateGraphicsPipelines(
        VkDevice device, VkPipelineCache pipelineCache, uint32_t createInfoCount,
        const VkGraphicsPipelineCreateInfo *pCreateInfos, const VkAllocationCallbacks *pAllocator,
        VkPipeline *pPipelines) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 4096u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)pipelineCache);
    rb_u32(&req, createInfoCount);
    const uint32_t flags = (dev->inst->host_supports_pipeline_rendering ? VKREM_FLAG_PIPELINE_RENDERING : 0u) |
                           (dev->inst->host_supports_depth_clip ? VKREM_FLAG_PIPELINE_DEPTH_CLIP : 0u);
    for (uint32_t i = 0u; i < createInfoCount; ++i) {
        const VkGraphicsPipelineCreateInfo *g = &pCreateInfos[i];
        VkResult clip = icd_pack_depth_clip(&req, g, dev->inst->host_supports_depth_clip);
        if (clip != VK_SUCCESS) {
            rb_free(&req);
            return clip;
        }
        /* Dynamic rendering has no render pass from which the driver can
         * recover formats. Preserve each slot, including VK_FORMAT_UNDEFINED. */
        const VkPipelineRenderingCreateInfo *rendering = NULL;
        if (g->renderPass == VK_NULL_HANDLE) {
            for (const VkBaseInStructure *p = g->pNext; p; p = p->pNext) {
                if (p->sType == VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO) {
                    rendering = (const VkPipelineRenderingCreateInfo *)p;
                    break;
                }
            }
        }
        if (flags & VKREM_FLAG_PIPELINE_RENDERING) rb_u32(&req, rendering ? 1u : 0u);
        if (rendering) {
            if (!(flags & VKREM_FLAG_PIPELINE_RENDERING)) {
                rb_free(&req);
                return VK_ERROR_FEATURE_NOT_PRESENT;
            }
            uint32_t n = rendering->colorAttachmentCount;
            if (n > VKREM_MAX_ATTACHMENTS || (n && !rendering->pColorAttachmentFormats)) {
                rb_free(&req);
                return VK_ERROR_INITIALIZATION_FAILED;
            }
            rb_u32(&req, rendering->viewMask);
            rb_u32(&req, n);
            for (uint32_t j = 0; j < n; ++j)
                rb_u32(&req, rendering->pColorAttachmentFormats[j]);
            rb_u32(&req, rendering->depthAttachmentFormat);
            rb_u32(&req, rendering->stencilAttachmentFormat);
        }
        rb_u32(&req, g->flags);
        rb_u32(&req, g->stageCount);
        for (uint32_t j = 0u; j < g->stageCount; ++j) {
            const VkPipelineShaderStageCreateInfo *st = &g->pStages[j];
            rb_u32(&req, st->flags);
            rb_u32(&req, (uint32_t)st->stage);
            rb_u64(&req, (uint64_t)st->module);
            rb_str(&req, st->pName);
            rb_u32(&req, st->pSpecializationInfo ? 1u : 0u);
            if (st->pSpecializationInfo) {
                rb_u32(&req, st->pSpecializationInfo->mapEntryCount);
                rb_u32(&req, (uint32_t)st->pSpecializationInfo->dataSize);
                if (st->pSpecializationInfo->mapEntryCount > 0u) {
                    rb_write(&req, st->pSpecializationInfo->pMapEntries,
                             (size_t)st->pSpecializationInfo->mapEntryCount * sizeof(VkSpecializationMapEntry));
                }
                if (st->pSpecializationInfo->dataSize > 0u) {
                    rb_write(&req, st->pSpecializationInfo->pData, st->pSpecializationInfo->dataSize);
                }
            }
        }
        rb_u32(&req, g->pVertexInputState ? 1u : 0u);
        if (g->pVertexInputState) {
            const VkPipelineVertexInputStateCreateInfo *vi = g->pVertexInputState;
            rb_u32(&req, vi->flags);
            rb_u32(&req, vi->vertexBindingDescriptionCount);
            rb_u32(&req, vi->vertexAttributeDescriptionCount);
            if (vi->vertexBindingDescriptionCount > 0u) {
                rb_write(&req, vi->pVertexBindingDescriptions,
                         (size_t)vi->vertexBindingDescriptionCount * sizeof(VkVertexInputBindingDescription));
            }
            if (vi->vertexAttributeDescriptionCount > 0u) {
                rb_write(&req, vi->pVertexAttributeDescriptions,
                         (size_t)vi->vertexAttributeDescriptionCount * sizeof(VkVertexInputAttributeDescription));
            }
            const VkPipelineVertexInputDivisorStateCreateInfoEXT *dv = NULL;
            for (const VkBaseInStructure *p = (const VkBaseInStructure *)vi->pNext; p; p = p->pNext) {
                if (p->sType == VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_DIVISOR_STATE_CREATE_INFO_EXT)
                    dv = (const VkPipelineVertexInputDivisorStateCreateInfoEXT *)p;
            }
            rb_u32(&req, (dv && dv->vertexBindingDivisorCount > 0u) ? 1u : 0u);
            if (dv && dv->vertexBindingDivisorCount > 0u) {
                rb_u32(&req, dv->vertexBindingDivisorCount);
                rb_write(&req, dv->pVertexBindingDivisors,
                         (size_t)dv->vertexBindingDivisorCount * sizeof(VkVertexInputBindingDivisorDescriptionEXT));
            }
        }
        rb_u32(&req, g->pInputAssemblyState ? 1u : 0u);
        if (g->pInputAssemblyState) rb_write(&req, g->pInputAssemblyState, sizeof(*g->pInputAssemblyState));
        rb_u32(&req, g->pTessellationState ? 1u : 0u);
        if (g->pTessellationState) rb_write(&req, g->pTessellationState, sizeof(*g->pTessellationState));
        rb_u32(&req, g->pViewportState ? 1u : 0u);
        if (g->pViewportState) {
            const VkPipelineViewportStateCreateInfo *vp = g->pViewportState;
            rb_u32(&req, vp->flags);
            rb_u32(&req, vp->viewportCount);
            rb_u32(&req, vp->pViewports ? 1u : 0u);
            if (vp->pViewports && vp->viewportCount > 0u) {
                rb_write(&req, vp->pViewports, (size_t)vp->viewportCount * sizeof(VkViewport));
            }
            rb_u32(&req, vp->scissorCount);
            rb_u32(&req, vp->pScissors ? 1u : 0u);
            if (vp->pScissors && vp->scissorCount > 0u) {
                rb_write(&req, vp->pScissors, (size_t)vp->scissorCount * sizeof(VkRect2D));
            }
        }
        rb_u32(&req, g->pRasterizationState ? 1u : 0u);
        if (g->pRasterizationState) {
            VkPipelineRasterizationStateCreateInfo base = *g->pRasterizationState;
            base.pNext = NULL;
            rb_write(&req, &base, sizeof(base));
            const VkPipelineRasterizationProvokingVertexStateCreateInfoEXT *pv = NULL;
            const VkPipelineRasterizationLineStateCreateInfoEXT *lr = NULL;
            for (const VkBaseInStructure *p = (const VkBaseInStructure *)g->pRasterizationState->pNext; p; p = p->pNext) {
                if (p->sType == VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_PROVOKING_VERTEX_STATE_CREATE_INFO_EXT)
                    pv = (const VkPipelineRasterizationProvokingVertexStateCreateInfoEXT *)p;
                if (p->sType == VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_LINE_STATE_CREATE_INFO_EXT)
                    lr = (const VkPipelineRasterizationLineStateCreateInfoEXT *)p;
            }
            rb_u32(&req, pv ? 1u : 0u);
            if (pv) rb_u32(&req, (uint32_t)pv->provokingVertexMode);
            rb_u32(&req, lr ? 1u : 0u);
            if (lr) {
                VkPipelineRasterizationLineStateCreateInfoEXT line = *lr;
                line.pNext = NULL;
                rb_write(&req, &line, sizeof(line));
            }
        }
        rb_u32(&req, g->pMultisampleState ? 1u : 0u);
        if (g->pMultisampleState) {
            rb_write(&req, g->pMultisampleState, sizeof(*g->pMultisampleState));
            rb_u32(&req, g->pMultisampleState->pSampleMask ? 1u : 0u);
            if (g->pMultisampleState->pSampleMask) {
                /* The v2 wire field is always two words, but Vulkan callers
                 * supply only one for sample counts up to 32. */
                rb_u32(&req, g->pMultisampleState->pSampleMask[0]);
                rb_u32(&req, g->pMultisampleState->rasterizationSamples == VK_SAMPLE_COUNT_64_BIT
                                 ? g->pMultisampleState->pSampleMask[1] : 0u);
            }
        }
        rb_u32(&req, g->pDepthStencilState ? 1u : 0u);
        if (g->pDepthStencilState) rb_write(&req, g->pDepthStencilState, sizeof(*g->pDepthStencilState));
        rb_u32(&req, g->pColorBlendState ? 1u : 0u);
        if (g->pColorBlendState) {
            rb_write(&req, g->pColorBlendState, sizeof(*g->pColorBlendState));
            if (g->pColorBlendState->attachmentCount > 0u) {
                rb_write(&req, g->pColorBlendState->pAttachments,
                         (size_t)g->pColorBlendState->attachmentCount * sizeof(VkPipelineColorBlendAttachmentState));
            }
        }
        rb_u32(&req, g->pDynamicState ? 1u : 0u);
        if (g->pDynamicState) {
            rb_u32(&req, g->pDynamicState->flags);
            rb_u32(&req, g->pDynamicState->dynamicStateCount);
            if (g->pDynamicState->dynamicStateCount > 0u) {
                rb_write(&req, g->pDynamicState->pDynamicStates,
                         (size_t)g->pDynamicState->dynamicStateCount * sizeof(VkDynamicState));
            }
        }
        rb_u64(&req, (uint64_t)g->layout);
        rb_u64(&req, (uint64_t)g->renderPass);
        rb_u32(&req, g->subpass);
        rb_u64(&req, (uint64_t)g->basePipelineHandle);
        rb_i32(&req, g->basePipelineIndex);
    }
    RemBuf resp;
    rb_init(&resp, 128u);
    VkResult vr = icd_dev_rpc(dev, OP_CREATE_GRAPHICS_PIPELINES, flags, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        for (uint32_t i = 0u; i < createInfoCount; ++i) pPipelines[i] = (VkPipeline)rr_u64(&rr);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateComputePipelines(
        VkDevice device, VkPipelineCache pipelineCache, uint32_t createInfoCount,
        const VkComputePipelineCreateInfo *pCreateInfos, const VkAllocationCallbacks *pAllocator,
        VkPipeline *pPipelines) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 512u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)pipelineCache);
    rb_u32(&req, createInfoCount);
    for (uint32_t i = 0u; i < createInfoCount; ++i) {
        const VkComputePipelineCreateInfo *c = &pCreateInfos[i];
        rb_u32(&req, c->flags);
        rb_u32(&req, c->stage.flags);
        rb_u32(&req, (uint32_t)c->stage.stage);
        rb_u64(&req, (uint64_t)c->stage.module);
        rb_str(&req, c->stage.pName);
        rb_u32(&req, c->stage.pSpecializationInfo ? 1u : 0u);
        if (c->stage.pSpecializationInfo) {
            rb_u32(&req, c->stage.pSpecializationInfo->mapEntryCount);
            rb_u32(&req, (uint32_t)c->stage.pSpecializationInfo->dataSize);
            if (c->stage.pSpecializationInfo->mapEntryCount > 0u) {
                rb_write(&req, c->stage.pSpecializationInfo->pMapEntries,
                         (size_t)c->stage.pSpecializationInfo->mapEntryCount * sizeof(VkSpecializationMapEntry));
            }
            if (c->stage.pSpecializationInfo->dataSize > 0u) {
                rb_write(&req, c->stage.pSpecializationInfo->pData, c->stage.pSpecializationInfo->dataSize);
            }
        }
        rb_u64(&req, (uint64_t)c->layout);
        rb_u64(&req, (uint64_t)c->basePipelineHandle);
        rb_i32(&req, c->basePipelineIndex);
    }
    RemBuf resp;
    rb_init(&resp, 128u);
    VkResult vr = icd_dev_rpc(dev, OP_CREATE_COMPUTE_PIPELINES, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        for (uint32_t i = 0u; i < createInfoCount; ++i) pPipelines[i] = (VkPipeline)rr_u64(&rr);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyPipeline(
        VkDevice device, VkPipeline pipeline, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (pipeline == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)pipeline);
    RemBuf resp;
    rb_init(&resp, 32u);
    (void)icd_dev_rpc(dev, OP_DESTROY_PIPELINE, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
}

/* -------------------------------------------------------------------------
 * Command Pools, Buffers, Fences, Semaphores, Events, Queries, Submit
 * ------------------------------------------------------------------------- */
static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateCommandPool(
        VkDevice device, const VkCommandPoolCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkCommandPool *pCommandPool) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, pCreateInfo->flags);
    rb_u32(&req, pCreateInfo->queueFamilyIndex);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_CREATE_COMMAND_POOL, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        *pCommandPool = (VkCommandPool)rr_u64(&rr);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyCommandPool(
        VkDevice device, VkCommandPool commandPool, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (commandPool == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    pthread_mutex_lock(&dev->mem_lock);
    IcdCmdBuf **pp = &dev->cmd_bufs;
    while (*pp) {
        if ((*pp)->pool == commandPool) {
            IcdCmdBuf *cb = *pp;
            *pp = cb->next;
            rb_free(&cb->stream);
            free(cb);
        } else {
            pp = &(*pp)->next;
        }
    }
    pthread_mutex_unlock(&dev->mem_lock);

    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)commandPool);
    RemBuf resp;
    rb_init(&resp, 32u);
    (void)icd_dev_rpc(dev, OP_DESTROY_COMMAND_POOL, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_ResetCommandPool(
        VkDevice device, VkCommandPool commandPool, VkCommandPoolResetFlags flags) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)commandPool);
    rb_u32(&req, flags);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_RESET_COMMAND_POOL, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_AllocateCommandBuffers(
        VkDevice device, const VkCommandBufferAllocateInfo *pAllocateInfo,
        VkCommandBuffer *pCommandBuffers) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 64u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)pAllocateInfo->commandPool);
    rb_u32(&req, (uint32_t)pAllocateInfo->level);
    rb_u32(&req, pAllocateInfo->commandBufferCount);
    RemBuf resp;
    rb_init(&resp, 256u);
    VkResult vr = icd_dev_rpc(dev, OP_ALLOC_COMMAND_BUFFERS, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        pthread_mutex_lock(&dev->mem_lock);
        for (uint32_t i = 0u; i < pAllocateInfo->commandBufferCount; ++i) {
            IcdCmdBuf *cb = (IcdCmdBuf *)calloc(1u, sizeof(IcdCmdBuf));
            if (!cb) {
                vr = VK_ERROR_OUT_OF_HOST_MEMORY;
                break;
            }
            set_loader_magic_value(cb);
            cb->remote_id = rr_u64(&rr);
            cb->dev = dev;
            cb->pool = pAllocateInfo->commandPool;
            rb_init(&cb->stream, 4096u);
            cb->next = dev->cmd_bufs;
            dev->cmd_bufs = cb;
            pCommandBuffers[i] = (VkCommandBuffer)cb;
        }
        pthread_mutex_unlock(&dev->mem_lock);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_FreeCommandBuffers(
        VkDevice device, VkCommandPool commandPool,
        uint32_t commandBufferCount, const VkCommandBuffer *pCommandBuffers) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 256u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)commandPool);
    rb_u32(&req, commandBufferCount);
    pthread_mutex_lock(&dev->mem_lock);
    for (uint32_t i = 0u; i < commandBufferCount; ++i) {
        IcdCmdBuf *cb = (IcdCmdBuf *)pCommandBuffers[i];
        rb_u64(&req, cb ? cb->remote_id : 0ULL);
        if (cb) {
            IcdCmdBuf **pp = &dev->cmd_bufs;
            while (*pp && *pp != cb) pp = &(*pp)->next;
            if (*pp == cb) *pp = cb->next;
            rb_free(&cb->stream);
            free(cb);
        }
    }
    pthread_mutex_unlock(&dev->mem_lock);
    RemBuf resp;
    rb_init(&resp, 32u);
    (void)icd_dev_rpc(dev, OP_FREE_COMMAND_BUFFERS, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateFence(
        VkDevice device, const VkFenceCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkFence *pFence) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, pCreateInfo->flags);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_CREATE_FENCE, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        *pFence = (VkFence)rr_u64(&rr);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyFence(
        VkDevice device, VkFence fence, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (fence == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)fence);
    (void)dev_batch_enqueue(dev, OP_DESTROY_FENCE, 0u, &req);
    rb_free(&req);
}

static uint64_t wait_now_ns(void) {
    struct timespec now;
    if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) return 0;
    return (uint64_t)now.tv_sec * 1000000000ull + (uint64_t)now.tv_nsec;
}

static void trace_timeline_wait(IcdDevice *dev, const VkSemaphoreWaitInfo *info) {
    SubmitTrace history[SUBMIT_HISTORY];
    uint32_t last_ok_seq = 0u, last_ok_cmds = 0u, first_fail_seq = 0u;
    uint8_t last_ok_kind = 0u;
    uint64_t last_ok_sig = 0u;
    VkResult first_fail_vr = VK_SUCCESS;
    char first_fail_op[24] = {0};
    pthread_mutex_lock(&dev->diag_lock);
    last_ok_seq = dev->last_ok_seq;
    last_ok_kind = dev->last_ok_kind;
    last_ok_sig = dev->last_ok_signal_val;
    last_ok_cmds = dev->last_ok_cmds;
    first_fail_seq = dev->first_fail_seq;
    first_fail_vr = dev->first_fail_vr;
    memcpy(first_fail_op, dev->first_fail_op, sizeof(first_fail_op));
    pthread_mutex_unlock(&dev->diag_lock);
    fprintf(stderr, "[uml-vk] last_ok seq=%u kind=%s sig=%llu cmds=%u\n",
            last_ok_seq, submit_kind_name(last_ok_kind),
            (unsigned long long)last_ok_sig, last_ok_cmds);
    fprintf(stderr, "[uml-vk] sync seq=%u ok=%u fail_vr=%d op=%s\n",
            first_fail_seq, last_ok_seq, (int)first_fail_vr,
            first_fail_op[0] ? first_fail_op : "none");
    if (!info || !info->semaphoreCount || !info->pSemaphores || !info->pValues) return;
    pthread_mutex_lock(&dev->batch_lock);
    uint32_t count = atomic_load(&dev->traced_submits);
    memcpy(history, dev->recent, sizeof(history));
    pthread_mutex_unlock(&dev->batch_lock);
    uint32_t start = count > 8u ? count - 8u : 0;
    for (uint32_t n = start; n < count; ++n) {
        const SubmitTrace *s = &history[n % SUBMIT_HISTORY];
        if (s->seq != n + 1u) continue;
        fprintf(stderr, "[uml-vk] queue seq=%u wait=%llu signal=%llu same=%u commands=%u result=%d\n",
                s->seq, (unsigned long long)s->wait_value, (unsigned long long)s->signal_value,
                (unsigned)(s->signal_sem == info->pSemaphores[0]), s->commands, (int)s->result);
        fprintf(stderr, "[uml-vk] qdetail seq=%u kind=%s tl=%u wait=%llu sig=%llu same=%u cmds=%u dev=%llu@g%u vr=%d\n",
                s->seq, submit_kind_name(s->op_kind), (unsigned)s->timeline,
                (unsigned long long)s->wait_value, (unsigned long long)s->signal_value,
                (unsigned)(s->signal_sem == info->pSemaphores[0]), s->commands,
                (unsigned long long)dev->remote_id, dev->trace_generation, (int)s->result);
    }
    /* Observe the counter for diagnosis only. It never satisfies the wait. */
    RemBuf req, resp;
    rb_init(&req, 16u);
    rb_init(&resp, 8u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)info->pSemaphores[0]);
    VkResult vr = icd_dev_rpc(dev, OP_GET_SEMAPHORE_COUNTER_VALUE, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS && resp.len == 8u) {
        RemReader reader;
        rr_init(&reader, resp.data, resp.len);
        fprintf(stderr, "[uml-vk] timeline target=%llu current=%llu sem=%llu dev=%llu@g%u count=%u\n",
                (unsigned long long)info->pValues[0], (unsigned long long)rr_u64(&reader),
                (unsigned long long)info->pSemaphores[0], (unsigned long long)dev->remote_id, dev->trace_generation,
                info->semaphoreCount);
    }
    rb_free(&req);
    rb_free(&resp);
}

/* The device batch lock and the instance socket serialize each round trip.
 * A Zink worker can signal the very semaphore another thread is waiting on.
 * Release both locks between bounded waits so the signal/submit can reach
 * the host. Preserve polls and the original deadline across all retries. */
static VkResult wait_rpc(IcdDevice *dev, uint32_t opcode, RemBuf *req,
                         size_t timeout_pos, uint64_t timeout, const VkSemaphoreWaitInfo *info) {
    const uint64_t quantum = 8000000ull;
    if (req->oom || req->len < timeout_pos + sizeof(timeout)) return VK_ERROR_OUT_OF_HOST_MEMORY;
    uint64_t remaining = timeout;
    uint64_t start = wait_now_ns();
    bool reported = false;
    for (;;) {
        uint64_t slice = remaining < quantum ? remaining : quantum;
        memcpy(req->data + timeout_pos, &slice, sizeof(slice));
        VkResult vr = icd_dev_rpc(dev, opcode, 0u, req, NULL, NULL);
        if (vr != VK_TIMEOUT || remaining <= quantum) return vr;
        if (dev->trace_wayland && !reported && wait_now_ns() - start >= 1000000000ull) {
            fprintf(stderr, "[uml-vk] waiting=%s\n", opcode == OP_WAIT_FOR_FENCES ? "fence" : "semaphore");
            trace_timeline_wait(dev, info);
            reported = true;
        }
        /* Give a runnable submitter a chance even with an unfair mutex. */
        struct timespec pause = {.tv_nsec = 100000};
        nanosleep(&pause, NULL);
        if (timeout != UINT64_MAX) {
            uint64_t now = wait_now_ns();
            if (!now || now - start >= timeout) return VK_TIMEOUT;
            remaining = timeout - (now - start);
        }
    }
}

static VkResult wait_fences_rpc(
        IcdDevice *dev, uint32_t fenceCount, const VkFence *pFences,
        VkBool32 waitAll, uint64_t timeout) {
    RemBuf req;
    rb_init(&req, 128u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, fenceCount);
    rb_u32(&req, waitAll);
    size_t timeout_pos = req.len;
    rb_u64(&req, timeout);
    for (uint32_t i = 0u; i < fenceCount; ++i) rb_u64(&req, (uint64_t)pFences[i]);
    VkResult vr = wait_rpc(dev, OP_WAIT_FOR_FENCES, &req, timeout_pos, timeout, NULL);
    rb_free(&req);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_WaitForFences(
        VkDevice device, uint32_t fenceCount, const VkFence *pFences,
        VkBool32 waitAll, uint64_t timeout) {
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev) return VK_ERROR_DEVICE_LOST;
    VkResult vr = wait_fences_rpc(dev, fenceCount, pFences, waitAll, timeout);
    if (vr == VK_SUCCESS) vr = refresh_coherent(dev, VK_NULL_HANDLE, 0, false);
    else if (vr != VK_TIMEOUT) icd_record_first_fail(dev, "wait_fences", "wait", 0u, vr);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_ResetFences(
        VkDevice device, uint32_t fenceCount, const VkFence *pFences) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 128u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, fenceCount);
    for (uint32_t i = 0u; i < fenceCount; ++i) rb_u64(&req, (uint64_t)pFences[i]);
    VkResult vr = dev_batch_enqueue(dev, OP_RESET_FENCES, 0u, &req);
    rb_free(&req);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetFenceStatus(VkDevice device, VkFence fence) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)fence);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_GET_FENCE_STATUS, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
    if (vr == VK_SUCCESS) vr = refresh_coherent(dev, VK_NULL_HANDLE, 0, false);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateSemaphore(
        VkDevice device, const VkSemaphoreCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkSemaphore *pSemaphore) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    const VkSemaphoreTypeCreateInfo *st = NULL;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)pCreateInfo->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_SEMAPHORE_TYPE_CREATE_INFO)
            st = (const VkSemaphoreTypeCreateInfo *)p;
    }
    bool is_tl = (st && st->semaphoreType == VK_SEMAPHORE_TYPE_TIMELINE);
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, pCreateInfo->flags);
    rb_u32(&req, is_tl ? 1u : 0u);
    rb_u64(&req, is_tl ? st->initialValue : 0ULL);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_CREATE_SEMAPHORE, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        uint64_t sem_id = rr_u64(&rr);
        *pSemaphore = (VkSemaphore)sem_id;
        IcdSemMeta *sm = (IcdSemMeta *)calloc(1u, sizeof(*sm));
        if (sm) {
            sm->handle_id = sem_id;
            sm->is_timeline = is_tl;
            pthread_mutex_lock(&dev->mem_lock);
            sm->next = dev->sems;
            dev->sems = sm;
            pthread_mutex_unlock(&dev->mem_lock);
        }
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroySemaphore(
        VkDevice device, VkSemaphore semaphore, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (semaphore == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    uint64_t id = (uint64_t)semaphore;
    pthread_mutex_lock(&dev->mem_lock);
    IcdSemMeta **pp = &dev->sems;
    while (*pp && (*pp)->handle_id != id) pp = &(*pp)->next;
    if (*pp) {
        IcdSemMeta *sm = *pp;
        *pp = sm->next;
        free(sm);
    }
    pthread_mutex_unlock(&dev->mem_lock);
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, id);
    (void)dev_batch_enqueue(dev, OP_DESTROY_SEMAPHORE, 0u, &req);
    rb_free(&req);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetSemaphoreCounterValue(
        VkDevice device, VkSemaphore semaphore, uint64_t *pValue) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)semaphore);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_GET_SEMAPHORE_COUNTER_VALUE, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS && resp.len != 8u) vr = VK_ERROR_DEVICE_LOST;
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        *pValue = rr_u64(&rr);
        if (*pValue) vr = refresh_coherent(dev, semaphore, *pValue, false);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_WaitSemaphores(
        VkDevice device, const VkSemaphoreWaitInfo *pWaitInfo, uint64_t timeout) {
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev || !pWaitInfo) return VK_ERROR_INITIALIZATION_FAILED;
    if (pWaitInfo->semaphoreCount > 0u && (!pWaitInfo->pSemaphores || !pWaitInfo->pValues)) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    RemBuf req;
    rb_init(&req, 256u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, pWaitInfo->flags);
    rb_u32(&req, pWaitInfo->semaphoreCount);
    size_t timeout_pos = req.len;
    rb_u64(&req, timeout);
    for (uint32_t i = 0u; i < pWaitInfo->semaphoreCount; ++i) {
        rb_u64(&req, (uint64_t)pWaitInfo->pSemaphores[i]);
        rb_u64(&req, pWaitInfo->pValues[i]);
    }
    VkResult vr = wait_rpc(dev, OP_WAIT_SEMAPHORES, &req, timeout_pos, timeout, pWaitInfo);
    rb_free(&req);
    if (vr == VK_SUCCESS) vr = refresh_coherent(dev, VK_NULL_HANDLE, 0, false);
    else if (vr != VK_TIMEOUT) {
        icd_record_first_fail(dev, "wait_sem", "wait", 0u, vr);
        if (dev->trace_wayland) trace_timeline_wait(dev, pWaitInfo);
    }
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_SignalSemaphore(
        VkDevice device, const VkSemaphoreSignalInfo *pSignalInfo) {
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev || !pSignalInfo) return VK_ERROR_INITIALIZATION_FAILED;
    atomic_fetch_add(&dev->submit_epoch, 1u);
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)pSignalInfo->semaphore);
    rb_u64(&req, pSignalInfo->value);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_SIGNAL_SEMAPHORE, 0u, &req, &resp, NULL);
    if (vr != VK_SUCCESS) {
        icd_record_first_fail(dev, "signal_sem", "rpc", 0u, vr);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateEvent(
        VkDevice device, const VkEventCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkEvent *pEvent) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, pCreateInfo->flags);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_CREATE_EVENT, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        *pEvent = (VkEvent)rr_u64(&rr);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyEvent(
        VkDevice device, VkEvent event, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (event == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)event);
    RemBuf resp;
    rb_init(&resp, 32u);
    (void)icd_dev_rpc(dev, OP_DESTROY_EVENT, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetEventStatus(VkDevice device, VkEvent event) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)event);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_GET_EVENT_STATUS, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_SetEvent(VkDevice device, VkEvent event) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)event);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_SET_EVENT, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_ResetEvent(VkDevice device, VkEvent event) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)event);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_RESET_EVENT, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateQueryPool(
        VkDevice device, const VkQueryPoolCreateInfo *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkQueryPool *pQueryPool) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u32(&req, pCreateInfo->flags);
    rb_u32(&req, (uint32_t)pCreateInfo->queryType);
    rb_u32(&req, pCreateInfo->queryCount);
    rb_u32(&req, pCreateInfo->pipelineStatistics);
    RemBuf resp;
    rb_init(&resp, 32u);
    VkResult vr = icd_dev_rpc(dev, OP_CREATE_QUERY_POOL, 0u, &req, &resp, NULL);
    if (vr == VK_SUCCESS) {
        RemReader rr;
        rr_init(&rr, resp.data, resp.len);
        *pQueryPool = (VkQueryPool)rr_u64(&rr);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyQueryPool(
        VkDevice device, VkQueryPool queryPool, const VkAllocationCallbacks *pAllocator) {
    (void)pAllocator;
    if (queryPool == VK_NULL_HANDLE) return;
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)queryPool);
    RemBuf resp;
    rb_init(&resp, 32u);
    (void)icd_dev_rpc(dev, OP_DESTROY_QUERY_POOL, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetQueryPoolResults(
        VkDevice device, VkQueryPool queryPool, uint32_t firstQuery, uint32_t queryCount,
        size_t dataSize, void *pData, VkDeviceSize stride, VkQueryResultFlags flags) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 64u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)queryPool);
    rb_u32(&req, firstQuery);
    rb_u32(&req, queryCount);
    rb_u64(&req, dataSize);
    rb_u64(&req, stride);
    rb_u32(&req, flags);
    RemBuf resp;
    rb_init(&resp, dataSize + 32u);
    VkResult vr = icd_dev_rpc(dev, OP_GET_QUERY_POOL_RESULTS, 0u, &req, &resp, NULL);
    if ((vr == VK_SUCCESS || vr == VK_NOT_READY) && pData && resp.len >= dataSize) {
        memcpy(pData, resp.data, dataSize);
    }
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_ResetQueryPool(
        VkDevice device, VkQueryPool queryPool, uint32_t firstQuery, uint32_t queryCount) {
    IcdDevice *dev = (IcdDevice *)device;
    RemBuf req;
    rb_init(&req, 32u);
    rb_u64(&req, dev->remote_id);
    rb_u64(&req, (uint64_t)queryPool);
    rb_u32(&req, firstQuery);
    rb_u32(&req, queryCount);
    RemBuf resp;
    rb_init(&resp, 32u);
    (void)icd_dev_rpc(dev, OP_RESET_QUERY_POOL, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
}

static VkResult submit_commands(IcdDevice *dev, uint32_t op, RemBuf *req,
                                bool timeline, bool require_ack, SubmitTrace trace) {
    /* Descriptor writes are void Vulkan calls. Never submit a draw using
     * stale bindings after the host rejected an update. */
    if (atomic_load(&dev->descriptor_failed)) {
        icd_record_first_fail(dev, "submit", "desc_failed", 0u, VK_ERROR_DEVICE_LOST);
        if (dev->trace_wayland) fprintf(stderr, "[uml-vk] descriptors=failed\n");
        return VK_ERROR_DEVICE_LOST;
    }
    atomic_fetch_add(&dev->submit_epoch, 1u);
    if (trace.op_kind == 0u) {
        trace.op_kind = (op == OP_QUEUE_SUBMIT) ? 1u : 2u;
    }
    trace.timeline = timeline;
    /* A timeline signal or wait can synchronize with an independent consumer.
     * Keep preceding commands batched but require host acknowledgement for
     * the submit. Do not report success for a failed command or lost signal. */
    VkResult vr = (timeline || require_ack) ? icd_dev_rpc(dev, op, 0u, req, NULL, NULL)
                                            : dev_batch_enqueue(dev, op, 0u, req);
    pthread_mutex_lock(&dev->batch_lock);
    uint32_t n = atomic_fetch_add(&dev->traced_submits, 1u);
    trace.seq = n + 1u;
    trace.result = vr;
    dev->recent[n % SUBMIT_HISTORY] = trace;
    pthread_mutex_unlock(&dev->batch_lock);
    if (dev->trace_regions && timeline && trace.seq <= 128u && trace.signal_value) {
        fprintf(stderr, "[uml-vk] render_submit seq=%u sem=%llu sig=%llu cmds=%u dev=%llu@g%u vr=%d\n",
                trace.seq, (unsigned long long)trace.signal_sem, (unsigned long long)trace.signal_value,
                trace.commands, (unsigned long long)dev->remote_id, dev->trace_generation, (int)vr);
    }
    if (vr == VK_SUCCESS) {
        icd_record_last_ok(dev, trace.op_kind, trace.seq, trace.signal_value, trace.commands);
    } else {
        icd_record_first_fail(dev, submit_kind_name(trace.op_kind), "submit", trace.seq, vr);
    }
    if (dev->trace_wayland && (vr != VK_SUCCESS || n < 4u)) {
        fprintf(stderr, "[uml-vk] submit=%s timeline=%u result=%d\n",
                op == OP_QUEUE_SUBMIT ? "legacy" : "sync2", (unsigned)timeline, (int)vr);
    }
    return vr;
}

/* Only public submissions publish application mappings. WSI's empty
 * acquire signal and private image copy do not access those allocations. */
static VkResult queue_submit_rpc_kind(
        IcdQueue *q, uint32_t submitCount, const VkSubmitInfo *pSubmits, VkFence fence,
        bool require_ack, uint8_t op_kind) {
    if (!q || !q->dev || q->dev->inst->lost) return VK_ERROR_DEVICE_LOST;
    if (submitCount > 0u && !pSubmits) return VK_ERROR_INITIALIZATION_FAILED;
    RemBuf req;
    rb_init(&req, 512u);
    rb_u64(&req, q->dev->remote_id);
    rb_u64(&req, q->remote_id);
    rb_u32(&req, submitCount);
    rb_u64(&req, (uint64_t)fence);
    bool timeline = false;
    SubmitTrace trace = {0};
    trace.op_kind = op_kind;
    for (uint32_t i = 0u; i < submitCount; ++i) {
        const VkSubmitInfo *si = &pSubmits[i];
        if ((si->waitSemaphoreCount && !si->pWaitSemaphores) ||
            (si->commandBufferCount && !si->pCommandBuffers) ||
            (si->signalSemaphoreCount && !si->pSignalSemaphores)) {
            rb_free(&req);
            return VK_ERROR_INITIALIZATION_FAILED;
        }
        trace.commands += si->commandBufferCount;
        const VkTimelineSemaphoreSubmitInfo *tsi = NULL;
        for (const VkBaseInStructure *p = (const VkBaseInStructure *)si->pNext; p; p = p->pNext) {
            if (p->sType == VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO)
                tsi = (const VkTimelineSemaphoreSubmitInfo *)p;
        }
        if (tsi && ((tsi->waitSemaphoreValueCount && !tsi->pWaitSemaphoreValues) ||
                    (tsi->signalSemaphoreValueCount && !tsi->pSignalSemaphoreValues))) {
            rb_free(&req);
            return VK_ERROR_INITIALIZATION_FAILED;
        }
        rb_u32(&req, si->waitSemaphoreCount);
        rb_u32(&req, si->commandBufferCount);
        rb_u32(&req, si->signalSemaphoreCount);
        rb_u32(&req, tsi ? 1u : 0u);
        pthread_mutex_lock(&q->dev->mem_lock);
        for (uint32_t j = 0u; j < si->waitSemaphoreCount; ++j) {
            if (dev_is_timeline_sem_locked(q->dev, si->pWaitSemaphores[j])) timeline = true;
            rb_u64(&req, (uint64_t)si->pWaitSemaphores[j]);
            rb_u32(&req, si->pWaitDstStageMask ? si->pWaitDstStageMask[j] : 0u);
        }
        for (uint32_t j = 0u; j < si->signalSemaphoreCount; ++j) {
            if (dev_is_timeline_sem_locked(q->dev, si->pSignalSemaphores[j])) timeline = true;
        }
        pthread_mutex_unlock(&q->dev->mem_lock);
        for (uint32_t j = 0u; j < si->commandBufferCount; ++j) {
            if (!si->pCommandBuffers[j]) {
                rb_free(&req);
                return VK_ERROR_INITIALIZATION_FAILED;
            }
            rb_u64(&req, ((IcdCmdBuf *)si->pCommandBuffers[j])->remote_id);
        }
        for (uint32_t j = 0u; j < si->signalSemaphoreCount; ++j) {
            rb_u64(&req, (uint64_t)si->pSignalSemaphores[j]);
        }
        if (tsi) {
            if (tsi->waitSemaphoreValueCount || tsi->signalSemaphoreValueCount) timeline = true;
            for (uint32_t j = 0u; j < tsi->waitSemaphoreValueCount; ++j) {
                if (tsi->pWaitSemaphoreValues[j] > trace.wait_value) {
                    trace.wait_value = tsi->pWaitSemaphoreValues[j];
                    if (j < si->waitSemaphoreCount) trace.wait_sem = si->pWaitSemaphores[j];
                }
            }
            for (uint32_t j = 0u; j < tsi->signalSemaphoreValueCount && j < si->signalSemaphoreCount; ++j) {
                if (tsi->pSignalSemaphoreValues[j] > trace.signal_value) {
                    trace.signal_value = tsi->pSignalSemaphoreValues[j];
                    trace.signal_sem = si->pSignalSemaphores[j];
                }
            }
            rb_u32(&req, tsi->waitSemaphoreValueCount);
            rb_u32(&req, tsi->signalSemaphoreValueCount);
            for (uint32_t j = 0u; j < tsi->waitSemaphoreValueCount; ++j) rb_u64(&req, tsi->pWaitSemaphoreValues[j]);
            for (uint32_t j = 0u; j < tsi->signalSemaphoreValueCount; ++j) rb_u64(&req, tsi->pSignalSemaphoreValues[j]);
        }
    }
    VkResult vr = submit_commands(q->dev, OP_QUEUE_SUBMIT, &req, timeline, require_ack, trace);
    rb_free(&req);
    return vr;
}

static VkResult queue_submit_rpc(
        IcdQueue *q, uint32_t submitCount, const VkSubmitInfo *pSubmits, VkFence fence, bool require_ack) {
    return queue_submit_rpc_kind(q, submitCount, pSubmits, fence, require_ack, 1u);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_QueueSubmit(
        VkQueue queue, uint32_t submitCount, const VkSubmitInfo *pSubmits, VkFence fence) {
    IcdQueue *q = (IcdQueue *)queue;
    if (!q || !q->dev || q->dev->inst->lost) return VK_ERROR_DEVICE_LOST;
    VkResult vr = dev_push_coherent_before_submit(q->dev);
    if (vr != VK_SUCCESS) return vr;
    return queue_submit_rpc(q, submitCount, pSubmits, fence, false);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_QueueSubmit2(
        VkQueue queue, uint32_t submitCount, const VkSubmitInfo2 *pSubmits, VkFence fence) {
    IcdQueue *q = (IcdQueue *)queue;
    if (!q || !q->dev || q->dev->inst->lost) return VK_ERROR_DEVICE_LOST;
    if (submitCount > 0u && !pSubmits) return VK_ERROR_INITIALIZATION_FAILED;
    VkResult pvr = dev_push_coherent_before_submit(q->dev);
    if (pvr != VK_SUCCESS) return pvr;
    RemBuf req;
    rb_init(&req, 512u);
    rb_u64(&req, q->dev->remote_id);
    rb_u64(&req, q->remote_id);
    rb_u32(&req, submitCount);
    rb_u64(&req, (uint64_t)fence);
    bool timeline = false;
    SubmitTrace trace = {0};
    trace.op_kind = 2u;
    for (uint32_t i = 0u; i < submitCount; ++i) {
        const VkSubmitInfo2 *si = &pSubmits[i];
        if ((si->waitSemaphoreInfoCount && !si->pWaitSemaphoreInfos) ||
            (si->commandBufferInfoCount && !si->pCommandBufferInfos) ||
            (si->signalSemaphoreInfoCount && !si->pSignalSemaphoreInfos)) {
            rb_free(&req);
            return VK_ERROR_INITIALIZATION_FAILED;
        }
        trace.commands += si->commandBufferInfoCount;
        rb_u32(&req, si->flags);
        rb_u32(&req, si->waitSemaphoreInfoCount);
        rb_u32(&req, si->commandBufferInfoCount);
        rb_u32(&req, si->signalSemaphoreInfoCount);
        pthread_mutex_lock(&q->dev->mem_lock);
        for (uint32_t j = 0u; j < si->waitSemaphoreInfoCount; ++j) {
            if (dev_is_timeline_sem_locked(q->dev, si->pWaitSemaphoreInfos[j].semaphore)) timeline = true;
            if (si->pWaitSemaphoreInfos[j].value) timeline = true;
            if (si->pWaitSemaphoreInfos[j].value > trace.wait_value) {
                trace.wait_value = si->pWaitSemaphoreInfos[j].value;
                trace.wait_sem = si->pWaitSemaphoreInfos[j].semaphore;
            }
            rb_u64(&req, (uint64_t)si->pWaitSemaphoreInfos[j].semaphore);
            rb_u64(&req, si->pWaitSemaphoreInfos[j].value);
            rb_u64(&req, si->pWaitSemaphoreInfos[j].stageMask);
            rb_u32(&req, si->pWaitSemaphoreInfos[j].deviceIndex);
        }
        for (uint32_t j = 0u; j < si->signalSemaphoreInfoCount; ++j) {
            if (dev_is_timeline_sem_locked(q->dev, si->pSignalSemaphoreInfos[j].semaphore)) timeline = true;
        }
        pthread_mutex_unlock(&q->dev->mem_lock);
        for (uint32_t j = 0u; j < si->commandBufferInfoCount; ++j) {
            if (!si->pCommandBufferInfos[j].commandBuffer) {
                rb_free(&req);
                return VK_ERROR_INITIALIZATION_FAILED;
            }
            rb_u64(&req, ((IcdCmdBuf *)si->pCommandBufferInfos[j].commandBuffer)->remote_id);
            rb_u32(&req, si->pCommandBufferInfos[j].deviceMask);
        }
        for (uint32_t j = 0u; j < si->signalSemaphoreInfoCount; ++j) {
            if (si->pSignalSemaphoreInfos[j].value) timeline = true;
            if (si->pSignalSemaphoreInfos[j].value > trace.signal_value) {
                trace.signal_value = si->pSignalSemaphoreInfos[j].value;
                trace.signal_sem = si->pSignalSemaphoreInfos[j].semaphore;
            }
            rb_u64(&req, (uint64_t)si->pSignalSemaphoreInfos[j].semaphore);
            rb_u64(&req, si->pSignalSemaphoreInfos[j].value);
            rb_u64(&req, si->pSignalSemaphoreInfos[j].stageMask);
            rb_u32(&req, si->pSignalSemaphoreInfos[j].deviceIndex);
        }
    }
    VkResult vr = submit_commands(q->dev, OP_QUEUE_SUBMIT2, &req, timeline, false, trace);
    rb_free(&req);
    return vr;
}

/* Local private data slot stubs (VK_EXT_private_data / Vulkan 1.3) */
static VKAPI_ATTR VkResult VKAPI_CALL icd_CreatePrivateDataSlot(
        VkDevice d, const VkPrivateDataSlotCreateInfo *ci,
        const VkAllocationCallbacks *a, VkPrivateDataSlot *slot) {
    (void)d; (void)ci; (void)a;
    if (slot) *slot = (VkPrivateDataSlot)1u;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyPrivateDataSlot(
        VkDevice d, VkPrivateDataSlot s, const VkAllocationCallbacks *a) {
    (void)d; (void)s; (void)a;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_SetPrivateData(
        VkDevice d, VkObjectType t, uint64_t h, VkPrivateDataSlot s, uint64_t v) {
    (void)d; (void)t; (void)h; (void)s; (void)v;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPrivateData(
        VkDevice d, VkObjectType t, uint64_t h, VkPrivateDataSlot s, uint64_t *v) {
    (void)d; (void)t; (void)h; (void)s;
    if (v) *v = 0u;
}

#include "uml_vk_wsi_wayland.inc"

/* -------------------------------------------------------------------------
 * Dispatch tables & Khronos Loader ICD v5 exports
 * ------------------------------------------------------------------------- */
static PFN_vkVoidFunction lookup_device_fn(const char *pName) {
#define FN(n, impl) if (strcmp(pName, #n) == 0) return (PFN_vkVoidFunction)impl
    FN(vkDestroyDevice, icd_DestroyDevice);
    FN(vkGetDeviceQueue, icd_GetDeviceQueue);
    FN(vkGetDeviceQueue2, icd_GetDeviceQueue2);
    FN(vkDeviceWaitIdle, icd_DeviceWaitIdle);
    FN(vkQueueWaitIdle, icd_QueueWaitIdle);
    FN(vkAllocateMemory, icd_AllocateMemory);
    FN(vkFreeMemory, icd_FreeMemory);
    FN(vkMapMemory, icd_MapMemory);
    FN(vkUnmapMemory, icd_UnmapMemory);
    FN(vkFlushMappedMemoryRanges, icd_FlushMappedMemoryRanges);
    FN(vkInvalidateMappedMemoryRanges, icd_InvalidateMappedMemoryRanges);
    FN(vkGetDeviceMemoryCommitment, icd_GetDeviceMemoryCommitment);
    FN(vkCreateBuffer, icd_CreateBuffer);
    FN(vkDestroyBuffer, icd_DestroyBuffer);
    FN(vkGetBufferMemoryRequirements, icd_GetBufferMemoryRequirements);
    FN(vkGetBufferMemoryRequirements2, icd_GetBufferMemoryRequirements2);
    FN(vkGetBufferMemoryRequirements2KHR, icd_GetBufferMemoryRequirements2);
    FN(vkGetDeviceBufferMemoryRequirements, icd_GetDeviceBufferMemoryRequirements);
    FN(vkGetDeviceBufferMemoryRequirementsKHR, icd_GetDeviceBufferMemoryRequirements);
    FN(vkBindBufferMemory, icd_BindBufferMemory);
    FN(vkBindBufferMemory2, icd_BindBufferMemory2);
    FN(vkBindBufferMemory2KHR, icd_BindBufferMemory2);
    FN(vkGetBufferDeviceAddress, icd_GetBufferDeviceAddress);
    FN(vkGetBufferDeviceAddressKHR, icd_GetBufferDeviceAddress);
    FN(vkCreateBufferView, icd_CreateBufferView);
    FN(vkDestroyBufferView, icd_DestroyBufferView);
    FN(vkCreateImage, icd_CreateImage);
    FN(vkDestroyImage, icd_DestroyImage);
    FN(vkGetImageMemoryRequirements, icd_GetImageMemoryRequirements);
    FN(vkGetImageMemoryRequirements2, icd_GetImageMemoryRequirements2);
    FN(vkGetImageMemoryRequirements2KHR, icd_GetImageMemoryRequirements2);
    FN(vkGetDeviceImageMemoryRequirements, icd_GetDeviceImageMemoryRequirements);
    FN(vkGetDeviceImageMemoryRequirementsKHR, icd_GetDeviceImageMemoryRequirements);
    FN(vkBindImageMemory, icd_BindImageMemory);
    FN(vkBindImageMemory2, icd_BindImageMemory2);
    FN(vkBindImageMemory2KHR, icd_BindImageMemory2);
    FN(vkGetImageSubresourceLayout, icd_GetImageSubresourceLayout);
    FN(vkCreateImageView, icd_CreateImageView);
    FN(vkDestroyImageView, icd_DestroyImageView);
    FN(vkCreateSampler, icd_CreateSampler);
    FN(vkDestroySampler, icd_DestroySampler);
    FN(vkCreateShaderModule, icd_CreateShaderModule);
    FN(vkDestroyShaderModule, icd_DestroyShaderModule);
    FN(vkCreateDescriptorSetLayout, icd_CreateDescriptorSetLayout);
    FN(vkDestroyDescriptorSetLayout, icd_DestroyDescriptorSetLayout);
    FN(vkGetDescriptorSetLayoutSupport, icd_GetDescriptorSetLayoutSupport);
    FN(vkGetDescriptorSetLayoutSupportKHR, icd_GetDescriptorSetLayoutSupport);
    FN(vkCreatePipelineLayout, icd_CreatePipelineLayout);
    FN(vkDestroyPipelineLayout, icd_DestroyPipelineLayout);
    FN(vkCreateDescriptorPool, icd_CreateDescriptorPool);
    FN(vkDestroyDescriptorPool, icd_DestroyDescriptorPool);
    FN(vkResetDescriptorPool, icd_ResetDescriptorPool);
    FN(vkAllocateDescriptorSets, icd_AllocateDescriptorSets);
    FN(vkFreeDescriptorSets, icd_FreeDescriptorSets);
    FN(vkUpdateDescriptorSets, icd_UpdateDescriptorSets);
    FN(vkCreateDescriptorUpdateTemplate, icd_CreateDescriptorUpdateTemplate);
    FN(vkCreateDescriptorUpdateTemplateKHR, icd_CreateDescriptorUpdateTemplate);
    FN(vkDestroyDescriptorUpdateTemplate, icd_DestroyDescriptorUpdateTemplate);
    FN(vkDestroyDescriptorUpdateTemplateKHR, icd_DestroyDescriptorUpdateTemplate);
    FN(vkUpdateDescriptorSetWithTemplate, icd_UpdateDescriptorSetWithTemplate);
    FN(vkUpdateDescriptorSetWithTemplateKHR, icd_UpdateDescriptorSetWithTemplate);
    FN(vkCmdPushDescriptorSetKHR, icd_CmdPushDescriptorSetKHR);
    FN(vkCmdPushDescriptorSetWithTemplateKHR, icd_CmdPushDescriptorSetWithTemplateKHR);
    FN(vkCreateRenderPass, icd_CreateRenderPass);
    FN(vkCreateRenderPass2, icd_CreateRenderPass2);
    FN(vkCreateRenderPass2KHR, icd_CreateRenderPass2);
    FN(vkDestroyRenderPass, icd_DestroyRenderPass);
    FN(vkGetRenderAreaGranularity, icd_GetRenderAreaGranularity);
    FN(vkCreateFramebuffer, icd_CreateFramebuffer);
    FN(vkDestroyFramebuffer, icd_DestroyFramebuffer);
    FN(vkCreatePipelineCache, icd_CreatePipelineCache);
    FN(vkDestroyPipelineCache, icd_DestroyPipelineCache);
    FN(vkGetPipelineCacheData, icd_GetPipelineCacheData);
    FN(vkMergePipelineCaches, icd_MergePipelineCaches);
    FN(vkCreateGraphicsPipelines, icd_CreateGraphicsPipelines);
    FN(vkCreateComputePipelines, icd_CreateComputePipelines);
    FN(vkDestroyPipeline, icd_DestroyPipeline);
    FN(vkCreateCommandPool, icd_CreateCommandPool);
    FN(vkDestroyCommandPool, icd_DestroyCommandPool);
    FN(vkResetCommandPool, icd_ResetCommandPool);
    FN(vkTrimCommandPool, icd_TrimCommandPool);
    FN(vkTrimCommandPoolKHR, icd_TrimCommandPool);
    FN(vkGetDeviceGroupPeerMemoryFeatures, icd_GetDeviceGroupPeerMemoryFeatures);
    FN(vkGetDeviceGroupPeerMemoryFeaturesKHR, icd_GetDeviceGroupPeerMemoryFeatures);
    FN(vkAllocateCommandBuffers, icd_AllocateCommandBuffers);
    FN(vkFreeCommandBuffers, icd_FreeCommandBuffers);
    FN(vkBeginCommandBuffer, icd_BeginCommandBuffer);
    FN(vkEndCommandBuffer, icd_EndCommandBuffer);
    FN(vkResetCommandBuffer, icd_ResetCommandBuffer);
    FN(vkCreateFence, icd_CreateFence);
    FN(vkDestroyFence, icd_DestroyFence);
    FN(vkWaitForFences, icd_WaitForFences);
    FN(vkResetFences, icd_ResetFences);
    FN(vkGetFenceStatus, icd_GetFenceStatus);
    FN(vkCreateSemaphore, icd_CreateSemaphore);
    FN(vkDestroySemaphore, icd_DestroySemaphore);
    FN(vkGetSemaphoreCounterValue, icd_GetSemaphoreCounterValue);
    FN(vkGetSemaphoreCounterValueKHR, icd_GetSemaphoreCounterValue);
    FN(vkWaitSemaphores, icd_WaitSemaphores);
    FN(vkWaitSemaphoresKHR, icd_WaitSemaphores);
    FN(vkSignalSemaphore, icd_SignalSemaphore);
    FN(vkSignalSemaphoreKHR, icd_SignalSemaphore);
    FN(vkCreateEvent, icd_CreateEvent);
    FN(vkDestroyEvent, icd_DestroyEvent);
    FN(vkGetEventStatus, icd_GetEventStatus);
    FN(vkSetEvent, icd_SetEvent);
    FN(vkResetEvent, icd_ResetEvent);
    FN(vkCreateQueryPool, icd_CreateQueryPool);
    FN(vkDestroyQueryPool, icd_DestroyQueryPool);
    FN(vkGetQueryPoolResults, icd_GetQueryPoolResults);
    FN(vkResetQueryPool, icd_ResetQueryPool);
    FN(vkResetQueryPoolEXT, icd_ResetQueryPool);
    FN(vkQueueSubmit, icd_QueueSubmit);
    FN(vkQueueSubmit2, icd_QueueSubmit2);
    FN(vkQueueSubmit2KHR, icd_QueueSubmit2);
    FN(vkCreatePrivateDataSlot, icd_CreatePrivateDataSlot);
    FN(vkCreatePrivateDataSlotEXT, icd_CreatePrivateDataSlot);
    FN(vkDestroyPrivateDataSlot, icd_DestroyPrivateDataSlot);
    FN(vkDestroyPrivateDataSlotEXT, icd_DestroyPrivateDataSlot);
    FN(vkSetPrivateData, icd_SetPrivateData);
    FN(vkSetPrivateDataEXT, icd_SetPrivateData);
    FN(vkGetPrivateData, icd_GetPrivateData);
    FN(vkGetPrivateDataEXT, icd_GetPrivateData);
    /* Guest-side WSI swapchain entrypoints */
    FN(vkCreateSwapchainKHR, icd_CreateSwapchainKHR);
    FN(vkDestroySwapchainKHR, icd_DestroySwapchainKHR);
    FN(vkGetSwapchainImagesKHR, icd_GetSwapchainImagesKHR);
    FN(vkAcquireNextImageKHR, icd_AcquireNextImageKHR);
    FN(vkAcquireNextImage2KHR, icd_AcquireNextImage2KHR);
    FN(vkQueuePresentKHR, icd_QueuePresentKHR);
    FN(vkGetDeviceGroupPresentCapabilitiesKHR, icd_GetDeviceGroupPresentCapabilitiesKHR);
    FN(vkGetDeviceGroupSurfacePresentModesKHR, icd_GetDeviceGroupSurfacePresentModesKHR);
    /* Command buffer recording (v1 + v2) */
    FN(vkCmdBeginRenderPass, icd_CmdBeginRenderPass);
    FN(vkCmdBeginRenderPass2, icd_CmdBeginRenderPass2);
    FN(vkCmdBeginRenderPass2KHR, icd_CmdBeginRenderPass2);
    FN(vkCmdNextSubpass, icd_CmdNextSubpass);
    FN(vkCmdNextSubpass2, icd_CmdNextSubpass2);
    FN(vkCmdNextSubpass2KHR, icd_CmdNextSubpass2);
    FN(vkCmdEndRenderPass, icd_CmdEndRenderPass);
    FN(vkCmdEndRenderPass2, icd_CmdEndRenderPass2);
    FN(vkCmdEndRenderPass2KHR, icd_CmdEndRenderPass2);
    FN(vkCmdBeginRendering, icd_CmdBeginRendering);
    FN(vkCmdBeginRenderingKHR, icd_CmdBeginRendering);
    FN(vkCmdEndRendering, icd_CmdEndRendering);
    FN(vkCmdEndRenderingKHR, icd_CmdEndRendering);
    FN(vkCmdBindPipeline, icd_CmdBindPipeline);
    FN(vkCmdBindVertexBuffers, icd_CmdBindVertexBuffers);
    FN(vkCmdBindVertexBuffers2, icd_CmdBindVertexBuffers2);
    FN(vkCmdBindVertexBuffers2EXT, icd_CmdBindVertexBuffers2);
    FN(vkCmdBindIndexBuffer, icd_CmdBindIndexBuffer);
    FN(vkCmdBindDescriptorSets, icd_CmdBindDescriptorSets);
    FN(vkCmdPushConstants, icd_CmdPushConstants);
    FN(vkCmdSetViewport, icd_CmdSetViewport);
    FN(vkCmdSetScissor, icd_CmdSetScissor);
    FN(vkCmdSetLineWidth, icd_CmdSetLineWidth);
    FN(vkCmdSetDepthBias, icd_CmdSetDepthBias);
    FN(vkCmdSetBlendConstants, icd_CmdSetBlendConstants);
    FN(vkCmdSetDepthBounds, icd_CmdSetDepthBounds);
    FN(vkCmdSetStencilCompareMask, icd_CmdSetStencilCompareMask);
    FN(vkCmdSetStencilWriteMask, icd_CmdSetStencilWriteMask);
    FN(vkCmdSetStencilReference, icd_CmdSetStencilReference);
    FN(vkCmdSetCullMode, icd_CmdSetCullMode);
    FN(vkCmdSetCullModeEXT, icd_CmdSetCullMode);
    FN(vkCmdSetFrontFace, icd_CmdSetFrontFace);
    FN(vkCmdSetFrontFaceEXT, icd_CmdSetFrontFace);
    FN(vkCmdSetPrimitiveTopology, icd_CmdSetPrimitiveTopology);
    FN(vkCmdSetPrimitiveTopologyEXT, icd_CmdSetPrimitiveTopology);
    FN(vkCmdSetViewportWithCount, icd_CmdSetViewportWithCount);
    FN(vkCmdSetViewportWithCountEXT, icd_CmdSetViewportWithCount);
    FN(vkCmdSetScissorWithCount, icd_CmdSetScissorWithCount);
    FN(vkCmdSetScissorWithCountEXT, icd_CmdSetScissorWithCount);
    FN(vkCmdSetDepthTestEnable, icd_CmdSetDepthTestEnable);
    FN(vkCmdSetDepthTestEnableEXT, icd_CmdSetDepthTestEnable);
    FN(vkCmdSetDepthWriteEnable, icd_CmdSetDepthWriteEnable);
    FN(vkCmdSetDepthWriteEnableEXT, icd_CmdSetDepthWriteEnable);
    FN(vkCmdSetDepthCompareOp, icd_CmdSetDepthCompareOp);
    FN(vkCmdSetDepthCompareOpEXT, icd_CmdSetDepthCompareOp);
    FN(vkCmdSetDepthBoundsTestEnable, icd_CmdSetDepthBoundsTestEnable);
    FN(vkCmdSetDepthBoundsTestEnableEXT, icd_CmdSetDepthBoundsTestEnable);
    FN(vkCmdSetStencilTestEnable, icd_CmdSetStencilTestEnable);
    FN(vkCmdSetStencilTestEnableEXT, icd_CmdSetStencilTestEnable);
    FN(vkCmdSetStencilOp, icd_CmdSetStencilOp);
    FN(vkCmdSetStencilOpEXT, icd_CmdSetStencilOp);
    FN(vkCmdSetLineStippleEXT, icd_CmdSetLineStipple);
    FN(vkCmdSetSampleLocationsEXT, icd_CmdSetSampleLocationsEXT);
    FN(vkCmdSetDeviceMask, icd_CmdSetDeviceMask);
    FN(vkCmdSetDeviceMaskKHR, icd_CmdSetDeviceMask);
    FN(vkCmdSetFragmentShadingRateKHR, icd_CmdSetFragmentShadingRateKHR);
    FN(vkCmdDraw, icd_CmdDraw);
    FN(vkCmdDrawIndexed, icd_CmdDrawIndexed);
    FN(vkCmdDrawIndirect, icd_CmdDrawIndirect);
    FN(vkCmdDrawIndexedIndirect, icd_CmdDrawIndexedIndirect);
    FN(vkCmdDrawIndirectCount, icd_CmdDrawIndirectCount);
    FN(vkCmdDrawIndirectCountKHR, icd_CmdDrawIndirectCount);
    FN(vkCmdDrawIndexedIndirectCount, icd_CmdDrawIndexedIndirectCount);
    FN(vkCmdDrawIndexedIndirectCountKHR, icd_CmdDrawIndexedIndirectCount);
    FN(vkCmdDispatch, icd_CmdDispatch);
    FN(vkCmdDispatchBase, icd_CmdDispatchBase);
    FN(vkCmdDispatchBaseKHR, icd_CmdDispatchBase);
    FN(vkCmdDispatchIndirect, icd_CmdDispatchIndirect);
    FN(vkCmdCopyBuffer, icd_CmdCopyBuffer);
    FN(vkCmdCopyBuffer2, icd_CmdCopyBuffer2);
    FN(vkCmdCopyBuffer2KHR, icd_CmdCopyBuffer2);
    FN(vkCmdCopyImage, icd_CmdCopyImage);
    FN(vkCmdCopyImage2, icd_CmdCopyImage2);
    FN(vkCmdCopyImage2KHR, icd_CmdCopyImage2);
    FN(vkCmdBlitImage, icd_CmdBlitImage);
    FN(vkCmdBlitImage2, icd_CmdBlitImage2);
    FN(vkCmdBlitImage2KHR, icd_CmdBlitImage2);
    FN(vkCmdCopyBufferToImage, icd_CmdCopyBufferToImage);
    FN(vkCmdCopyBufferToImage2, icd_CmdCopyBufferToImage2);
    FN(vkCmdCopyBufferToImage2KHR, icd_CmdCopyBufferToImage2);
    FN(vkCmdCopyImageToBuffer, icd_CmdCopyImageToBuffer);
    FN(vkCmdCopyImageToBuffer2, icd_CmdCopyImageToBuffer2);
    FN(vkCmdCopyImageToBuffer2KHR, icd_CmdCopyImageToBuffer2);
    FN(vkCmdResolveImage, icd_CmdResolveImage);
    FN(vkCmdResolveImage2, icd_CmdResolveImage2);
    FN(vkCmdResolveImage2KHR, icd_CmdResolveImage2);
    FN(vkCmdClearColorImage, icd_CmdClearColorImage);
    FN(vkCmdClearDepthStencilImage, icd_CmdClearDepthStencilImage);
    FN(vkCmdClearAttachments, icd_CmdClearAttachments);
    FN(vkCmdFillBuffer, icd_CmdFillBuffer);
    FN(vkCmdUpdateBuffer, icd_CmdUpdateBuffer);
    FN(vkCmdPipelineBarrier, icd_CmdPipelineBarrier);
    FN(vkCmdPipelineBarrier2, icd_CmdPipelineBarrier2);
    FN(vkCmdPipelineBarrier2KHR, icd_CmdPipelineBarrier2);
    FN(vkCmdSetEvent, icd_CmdSetEvent);
    FN(vkCmdSetEvent2, icd_CmdSetEvent2);
    FN(vkCmdSetEvent2KHR, icd_CmdSetEvent2);
    FN(vkCmdResetEvent, icd_CmdResetEvent);
    FN(vkCmdResetEvent2, icd_CmdResetEvent2);
    FN(vkCmdResetEvent2KHR, icd_CmdResetEvent2);
    FN(vkCmdWaitEvents, icd_CmdWaitEvents);
    FN(vkCmdWaitEvents2, icd_CmdWaitEvents2);
    FN(vkCmdWaitEvents2KHR, icd_CmdWaitEvents2);
    FN(vkCmdBeginQuery, icd_CmdBeginQuery);
    FN(vkCmdEndQuery, icd_CmdEndQuery);
    FN(vkCmdResetQueryPool, icd_CmdResetQueryPool);
    FN(vkCmdWriteTimestamp, icd_CmdWriteTimestamp);
    FN(vkCmdWriteTimestamp2, icd_CmdWriteTimestamp2);
    FN(vkCmdWriteTimestamp2KHR, icd_CmdWriteTimestamp2);
    FN(vkCmdCopyQueryPoolResults, icd_CmdCopyQueryPoolResults);
    FN(vkCmdExecuteCommands, icd_CmdExecuteCommands);
    FN(vkCmdBindTransformFeedbackBuffersEXT, icd_CmdBindTransformFeedbackBuffersEXT);
    FN(vkCmdBeginTransformFeedbackEXT, icd_CmdBeginTransformFeedbackEXT);
    FN(vkCmdEndTransformFeedbackEXT, icd_CmdEndTransformFeedbackEXT);
    FN(vkCmdBeginQueryIndexedEXT, icd_CmdBeginQueryIndexedEXT);
    FN(vkCmdEndQueryIndexedEXT, icd_CmdEndQueryIndexedEXT);
    FN(vkCmdDrawIndirectByteCountEXT, icd_CmdDrawIndirectByteCountEXT);
#undef FN
    return NULL;
}

static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL icd_GetDeviceProcAddr(
        VkDevice device, const char *pName) {
    (void)device;
    if (!pName) return NULL;
    if (strcmp(pName, "vkGetDeviceProcAddr") == 0) return (PFN_vkVoidFunction)icd_GetDeviceProcAddr;
    PFN_vkVoidFunction fn = lookup_device_fn(pName);
    if (!fn && g_icd_debug) fprintf(stderr, "[orchestella-vk-icd] unimplemented device proc: %s\n", pName);
    return fn;
}

ICD_EXPORT VKAPI_ATTR VkResult VKAPI_CALL vk_icdNegotiateLoaderICDInterfaceVersion(
        uint32_t *pSupportedVersion) {
    if (!pSupportedVersion) return VK_ERROR_INCOMPATIBLE_DRIVER;
    if (*pSupportedVersion > 5u) *pSupportedVersion = 5u;
    return VK_SUCCESS;
}

ICD_EXPORT VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vk_icdGetPhysicalDeviceProcAddr(
        VkInstance instance, const char *pName) {
    (void)instance;
    if (!pName) return NULL;
#define FN(n, impl) if (strcmp(pName, #n) == 0) return (PFN_vkVoidFunction)impl
    FN(vkGetPhysicalDeviceProperties, icd_GetPhysicalDeviceProperties);
    FN(vkGetPhysicalDeviceProperties2, icd_GetPhysicalDeviceProperties2);
    FN(vkGetPhysicalDeviceProperties2KHR, icd_GetPhysicalDeviceProperties2);
    FN(vkGetPhysicalDeviceFeatures, icd_GetPhysicalDeviceFeatures);
    FN(vkGetPhysicalDeviceFeatures2, icd_GetPhysicalDeviceFeatures2);
    FN(vkGetPhysicalDeviceFeatures2KHR, icd_GetPhysicalDeviceFeatures2);
    FN(vkGetPhysicalDeviceQueueFamilyProperties, icd_GetPhysicalDeviceQueueFamilyProperties);
    FN(vkGetPhysicalDeviceQueueFamilyProperties2, icd_GetPhysicalDeviceQueueFamilyProperties2);
    FN(vkGetPhysicalDeviceQueueFamilyProperties2KHR, icd_GetPhysicalDeviceQueueFamilyProperties2);
    FN(vkGetPhysicalDeviceMemoryProperties, icd_GetPhysicalDeviceMemoryProperties);
    FN(vkGetPhysicalDeviceMemoryProperties2, icd_GetPhysicalDeviceMemoryProperties2);
    FN(vkGetPhysicalDeviceMemoryProperties2KHR, icd_GetPhysicalDeviceMemoryProperties2);
    FN(vkEnumerateDeviceExtensionProperties, icd_EnumerateDeviceExtensionProperties);
    FN(vkGetPhysicalDeviceFormatProperties, icd_GetPhysicalDeviceFormatProperties);
    FN(vkGetPhysicalDeviceFormatProperties2, icd_GetPhysicalDeviceFormatProperties2);
    FN(vkGetPhysicalDeviceFormatProperties2KHR, icd_GetPhysicalDeviceFormatProperties2);
    FN(vkGetPhysicalDeviceImageFormatProperties, icd_GetPhysicalDeviceImageFormatProperties);
    FN(vkGetPhysicalDeviceImageFormatProperties2, icd_GetPhysicalDeviceImageFormatProperties2);
    FN(vkGetPhysicalDeviceImageFormatProperties2KHR, icd_GetPhysicalDeviceImageFormatProperties2);
    FN(vkGetPhysicalDeviceSparseImageFormatProperties, icd_GetPhysicalDeviceSparseImageFormatProperties);
    FN(vkGetPhysicalDeviceSparseImageFormatProperties2, icd_GetPhysicalDeviceSparseImageFormatProperties2);
    FN(vkGetPhysicalDeviceSparseImageFormatProperties2KHR, icd_GetPhysicalDeviceSparseImageFormatProperties2);
    FN(vkGetPhysicalDeviceExternalBufferProperties, icd_GetPhysicalDeviceExternalBufferProperties);
    FN(vkGetPhysicalDeviceExternalBufferPropertiesKHR, icd_GetPhysicalDeviceExternalBufferProperties);
    FN(vkGetPhysicalDeviceExternalFenceProperties, icd_GetPhysicalDeviceExternalFenceProperties);
    FN(vkGetPhysicalDeviceExternalFencePropertiesKHR, icd_GetPhysicalDeviceExternalFenceProperties);
    FN(vkGetPhysicalDeviceExternalSemaphoreProperties, icd_GetPhysicalDeviceExternalSemaphoreProperties);
    FN(vkGetPhysicalDeviceExternalSemaphorePropertiesKHR, icd_GetPhysicalDeviceExternalSemaphoreProperties);
    FN(vkGetPhysicalDeviceMultisamplePropertiesEXT, icd_GetPhysicalDeviceMultisamplePropertiesEXT);
    FN(vkGetPhysicalDeviceToolProperties, icd_GetPhysicalDeviceToolProperties);
    FN(vkGetPhysicalDeviceToolPropertiesEXT, icd_GetPhysicalDeviceToolProperties);
    FN(vkGetPhysicalDeviceFragmentShadingRatesKHR, icd_GetPhysicalDeviceFragmentShadingRatesKHR);
    /* Wayland WSI physical device entrypoints */
    FN(vkGetPhysicalDeviceWaylandPresentationSupportKHR, icd_GetPhysicalDeviceWaylandPresentationSupportKHR);
    FN(vkGetPhysicalDeviceSurfaceSupportKHR, icd_GetPhysicalDeviceSurfaceSupportKHR);
    FN(vkGetPhysicalDeviceSurfaceCapabilitiesKHR, icd_GetPhysicalDeviceSurfaceCapabilitiesKHR);
    FN(vkGetPhysicalDeviceSurfaceCapabilities2KHR, icd_GetPhysicalDeviceSurfaceCapabilities2KHR);
    FN(vkGetPhysicalDeviceSurfaceFormatsKHR, icd_GetPhysicalDeviceSurfaceFormatsKHR);
    FN(vkGetPhysicalDeviceSurfaceFormats2KHR, icd_GetPhysicalDeviceSurfaceFormats2KHR);
    FN(vkGetPhysicalDeviceSurfacePresentModesKHR, icd_GetPhysicalDeviceSurfacePresentModesKHR);
    FN(vkCreateDevice, icd_CreateDevice);
#undef FN
    if (g_icd_debug) fprintf(stderr, "[orchestella-vk-icd] unimplemented physdev proc: %s\n", pName);
    return NULL;
}

ICD_EXPORT VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vk_icdGetInstanceProcAddr(
        VkInstance instance, const char *pName) {
    if (!pName) return NULL;
#define FN(n, impl) if (strcmp(pName, #n) == 0) return (PFN_vkVoidFunction)impl
    FN(vkGetInstanceProcAddr, vk_icdGetInstanceProcAddr);
    FN(vk_icdGetInstanceProcAddr, vk_icdGetInstanceProcAddr);
    FN(vk_icdNegotiateLoaderICDInterfaceVersion, vk_icdNegotiateLoaderICDInterfaceVersion);
    FN(vk_icdGetPhysicalDeviceProcAddr, vk_icdGetPhysicalDeviceProcAddr);
    FN(vkEnumerateInstanceVersion, icd_EnumerateInstanceVersion);
    FN(vkEnumerateInstanceLayerProperties, icd_EnumerateInstanceLayerProperties);
    FN(vkEnumerateInstanceExtensionProperties, icd_EnumerateInstanceExtensionProperties);
    FN(vkCreateInstance, icd_CreateInstance);
    if (!instance) return NULL;
    FN(vkDestroyInstance, icd_DestroyInstance);
    FN(vkEnumeratePhysicalDevices, icd_EnumeratePhysicalDevices);
    FN(vkEnumeratePhysicalDeviceGroups, icd_EnumeratePhysicalDeviceGroups);
    FN(vkEnumeratePhysicalDeviceGroupsKHR, icd_EnumeratePhysicalDeviceGroups);
    FN(vkCreateWaylandSurfaceKHR, icd_CreateWaylandSurfaceKHR);
    FN(vkDestroySurfaceKHR, icd_DestroySurfaceKHR);
    FN(vkGetDeviceProcAddr, icd_GetDeviceProcAddr);
#undef FN
    PFN_vkVoidFunction pd_fn = vk_icdGetPhysicalDeviceProcAddr(instance, pName);
    if (pd_fn) return pd_fn;
    PFN_vkVoidFunction dev_fn = lookup_device_fn(pName);
    if (dev_fn) return dev_fn;
    if (g_icd_debug) fprintf(stderr, "[orchestella-vk-icd] unimplemented instance proc: %s\n", pName);
    return NULL;
}
