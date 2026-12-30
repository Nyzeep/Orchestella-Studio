/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Framed Binary Vulkan Remoting RPC Protocol (v2, backward-aware for v1). */
#ifndef UML_VK_REMOTING_PROTO_H
#define UML_VK_REMOTING_PROTO_H

#include <errno.h>
#include <poll.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#include "../generated/vk_remoting_proto_limits_gen.h"

#define VKREM_FLAG_HOSTFS    (1u << 0)
/* Negotiated in VkRemAuthResp and scoped to OP_CREATE_GRAPHICS_PIPELINES. */
#define VKREM_FLAG_PIPELINE_RENDERING (1u << 1)
/* Reserved for W04 single-window QA probe compatibility. */
#define VKREM_FLAG_QA_PRESENT (1u << 2)
/* Multi-surface triple-buffered AHB host compositor (zero guest readback). */
#define VKREM_FLAG_HOST_COMPOSITE (1u << 3)
/* Batched RPC envelope (OP_BATCH_RPC) for async mutation coalescing. */
#define VKREM_FLAG_BATCH_RPC (1u << 4)
/* Async present with piggybacked retired_slot_mask in VkRemRespHdr.reserved. */
#define VKREM_FLAG_ASYNC_PRESENT (1u << 5)
/* CREATE_DEVICE only. When echoed, a u32 host-lifetime diagnostic
 * generation follows the device handle. Never used to address an object. */
#define VKREM_FLAG_TRACE_DEVICE (1u << 6)
/* Optional v2 capability. Echo in extension/feature queries, device creation
 * and OP_CREATE_GRAPHICS_PIPELINES. Only the latter has a per-pipeline
 * prefix. The mask distinguishes a missing state from an explicit false. */
#define VKREM_FLAG_PIPELINE_DEPTH_CLIP (1u << 7)
#define VKREM_CLIP_RASTER (1u << 0) /* u32 flags, u32 depthClipEnable */
#define VKREM_CLIP_VIEWPORT (1u << 1) /* u32 negativeOneToOne */

#define VKREM_AUTH_OK        0u
#define VKREM_AUTH_FAILED    1u

typedef struct {
    uint32_t magic;
    uint32_t version;
    char     token[VKREM_TOKEN_HEX_LEN];
} VkRemAuthReq;

typedef struct {
    uint32_t magic;
    uint32_t status;
    uint32_t flags;
    uint32_t reserved;
} VkRemAuthResp;

typedef struct {
    uint32_t opcode;
    uint32_t flags;
    uint32_t payload_len;
    uint32_t reserved;
} VkRemReqHdr;

typedef struct {
    int32_t  vk_result;
    uint32_t flags;
    uint32_t payload_len;
    uint32_t reserved; /* Piggybacked retired_slot_mask for swapchain slot reuse */
} VkRemRespHdr;

/* Response flags for OP_QUEUE_PRESENT_COMPOSITE */
#define VKREM_RESP_FLAG_SEMAPHORES_CONSUMED (1u << 1)

/* Composite socket IPC frame header (Host Vulkan Daemon -> Android HostCompositor) */
#define VKREM_COMP_FRAME_FLAG_BGRA        (1u << 0)
#define VKREM_COMP_FRAME_FLAG_OPAQUE      (1u << 1)
#define VKREM_COMP_FRAME_FLAG_PREMULT     (1u << 2)
#define VKREM_COMP_FRAME_FLAG_DESTROY     (1u << 3)

typedef struct {
    uint32_t magic;           /* VKREM_COMP_MAGIC (0x4F434D50u) */
    uint32_t version;         /* VKREM_COMP_PROTO_VERSION (1u) */
    uint64_t surface_id;
    uint32_t slot_idx;        /* 0 .. VKREM_COMP_SLOTS_PER_SURFACE - 1 */
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    uint32_t format;          /* VkFormat or AHardwareBuffer format */
    uint32_t flags;           /* VKREM_COMP_FRAME_FLAG_* */
    uint64_t generation;
    int32_t  crop[4];         /* x, y, w, h */
    int32_t  dst[4];          /* x, y, w, h */
    int32_t  z_order;
    uint32_t transform;
    uint32_t alpha_milli;     /* 0..1000 */
    uint8_t  sync_fd_present; /* 1 if SCM_RIGHTS acquire_sync_fd follows */
    uint8_t  ahb_sent;        /* 1 if AHardwareBuffer_sendHandleToUnixSocket follows */
    uint8_t  reserved[2];
} VkCompFrameMsg;

/* Composite socket retire ACK (Android HostCompositor -> Host Vulkan Daemon) */
typedef struct {
    uint32_t magic;           /* VKREM_COMP_RETIRE_MAGIC (0x4F434D52u) */
    uint32_t version;         /* VKREM_COMP_PROTO_VERSION (1u) */
    uint64_t surface_id;
    uint32_t slot_idx;
    uint32_t has_retire_fd;   /* 1 if SCM_RIGHTS release_sync_fd follows */
    uint64_t generation;
} VkCompRetireMsg;

#if defined(__STDC_VERSION__) && __STDC_VERSION__ >= 201112L
_Static_assert(sizeof(VkCompFrameMsg) == 96u, "VkCompFrameMsg ABI size");
_Static_assert(sizeof(VkCompRetireMsg) == 32u, "VkCompRetireMsg ABI size");
#endif

enum VkRemOpcode {
    OP_ENUMERATE_INSTANCE_VERSION = 1,
    OP_CREATE_INSTANCE,
    OP_DESTROY_INSTANCE,
    OP_ENUMERATE_PHYSICAL_DEVICES,
    OP_GET_PHYS_DEV_PROPERTIES,
    OP_GET_PHYS_DEV_PROPERTIES2,
    OP_GET_PHYS_DEV_FEATURES,
    OP_GET_PHYS_DEV_FEATURES2,
    OP_GET_PHYS_DEV_QUEUE_FAMILY_PROPERTIES,
    OP_GET_PHYS_DEV_MEMORY_PROPERTIES,
    OP_ENUMERATE_DEVICE_EXTENSION_PROPERTIES,
    OP_GET_PHYS_DEV_FORMAT_PROPERTIES,
    OP_GET_PHYS_DEV_IMAGE_FORMAT_PROPERTIES,
    OP_GET_PHYS_DEV_SPARSE_IMAGE_FORMAT_PROPERTIES,
    OP_GET_PHYS_DEV_MULTISAMPLE_PROPERTIES,
    OP_GET_PHYS_DEV_MEMORY_PROPERTIES2,
    OP_GET_PHYS_DEV_QUEUE_FAMILY_PROPERTIES2,
    OP_GET_PHYS_DEV_FORMAT_PROPERTIES2,
    OP_GET_PHYS_DEV_IMAGE_FORMAT_PROPERTIES2,

    OP_CREATE_DEVICE = 30,
    OP_DESTROY_DEVICE,
    OP_GET_DEVICE_QUEUE,
    OP_DEVICE_WAIT_IDLE,
    OP_QUEUE_WAIT_IDLE,
    OP_GET_DEVICE_QUEUE2,

    OP_ALLOCATE_MEMORY = 40,
    OP_FREE_MEMORY,
    OP_MEM_READ,
    OP_MEM_WRITE,
    OP_GET_DEVICE_MEMORY_COMMITMENT,
    OP_FLUSH_MAPPED_MEMORY_RANGES,
    OP_INVALIDATE_MAPPED_MEMORY_RANGES,

    OP_CREATE_BUFFER = 50,
    OP_DESTROY_BUFFER,
    OP_GET_BUFFER_MEM_REQ,
    OP_BIND_BUFFER_MEM,
    OP_GET_BUFFER_DEVICE_ADDRESS,
    OP_CREATE_BUFFER_VIEW,
    OP_DESTROY_BUFFER_VIEW,
    OP_GET_BUFFER_MEMORY_REQUIREMENTS2,
    OP_BIND_BUFFER_MEMORY2,
    OP_GET_DEVICE_BUFFER_MEMORY_REQUIREMENTS,

    OP_CREATE_IMAGE = 60,
    OP_DESTROY_IMAGE,
    OP_GET_IMAGE_MEM_REQ,
    OP_BIND_IMAGE_MEM,
    OP_GET_IMAGE_SUBRESOURCE_LAYOUT,
    OP_CREATE_IMAGE_VIEW,
    OP_DESTROY_IMAGE_VIEW,
    OP_GET_IMAGE_MEMORY_REQUIREMENTS2,
    OP_BIND_IMAGE_MEMORY2,
    OP_GET_DEVICE_IMAGE_MEMORY_REQUIREMENTS,

    OP_CREATE_SAMPLER = 70,
    OP_DESTROY_SAMPLER,
    OP_CREATE_SHADER_MODULE,
    OP_DESTROY_SHADER_MODULE,

    OP_CREATE_DESC_SET_LAYOUT = 80,
    OP_DESTROY_DESC_SET_LAYOUT,
    OP_GET_DESC_SET_LAYOUT_SUPPORT,
    OP_CREATE_PIPELINE_LAYOUT,
    OP_DESTROY_PIPELINE_LAYOUT,
    OP_CREATE_DESC_POOL,
    OP_DESTROY_DESC_POOL,
    OP_RESET_DESC_POOL,
    OP_ALLOC_DESC_SETS,
    OP_FREE_DESC_SETS,
    OP_UPDATE_DESC_SETS,
    OP_CREATE_DESC_UPDATE_TEMPLATE,
    OP_DESTROY_DESC_UPDATE_TEMPLATE,
    OP_UPDATE_DESC_SET_WITH_TEMPLATE,

    OP_CREATE_RENDER_PASS = 100,
    OP_CREATE_RENDER_PASS2,
    OP_DESTROY_RENDER_PASS,
    OP_GET_RENDER_AREA_GRANULARITY,
    OP_CREATE_FRAMEBUFFER,
    OP_DESTROY_FRAMEBUFFER,

    OP_CREATE_PIPELINE_CACHE = 110,
    OP_DESTROY_PIPELINE_CACHE,
    OP_GET_PIPELINE_CACHE_DATA,
    OP_MERGE_PIPELINE_CACHES,
    OP_CREATE_GRAPHICS_PIPELINES,
    OP_CREATE_COMPUTE_PIPELINES,
    OP_DESTROY_PIPELINE,

    OP_CREATE_COMMAND_POOL = 120,
    OP_DESTROY_COMMAND_POOL,
    OP_RESET_COMMAND_POOL,
    OP_ALLOC_COMMAND_BUFFERS,
    OP_FREE_COMMAND_BUFFERS,
    OP_SUBMIT_COMMAND_STREAM,
    OP_RESET_COMMAND_BUFFER,

    OP_CREATE_FENCE = 130,
    OP_DESTROY_FENCE,
    OP_WAIT_FOR_FENCES,
    OP_RESET_FENCES,
    OP_GET_FENCE_STATUS,

    OP_CREATE_SEMAPHORE = 140,
    OP_DESTROY_SEMAPHORE,
    OP_GET_SEMAPHORE_COUNTER_VALUE,
    OP_WAIT_SEMAPHORES,
    OP_SIGNAL_SEMAPHORE,

    OP_CREATE_EVENT = 150,
    OP_DESTROY_EVENT,
    OP_GET_EVENT_STATUS,
    OP_SET_EVENT,
    OP_RESET_EVENT,

    OP_CREATE_QUERY_POOL = 160,
    OP_DESTROY_QUERY_POOL,
    OP_GET_QUERY_POOL_RESULTS,
    OP_RESET_QUERY_POOL,

    OP_QUEUE_SUBMIT = 170,
    OP_QUEUE_SUBMIT2,
    OP_QUEUE_BIND_SPARSE,

    /* Reserved for W04 QA present probe compatibility */
    OP_QA_PRESENT = 180,

    /* Batched RPC & zero-readback multi-surface host compositor opcodes */
    OP_BATCH_RPC = 190,
    OP_COMPOSITOR_SURFACE_CTRL = 191,
    OP_QUEUE_PRESENT_COMPOSITE = 192,
};

/* Surface control sub-actions for OP_COMPOSITOR_SURFACE_CTRL */
enum VkCompSurfaceCtrlOp {
    VKREM_COMP_CTRL_CREATE = 1,
    VKREM_COMP_CTRL_UPDATE = 2,
    VKREM_COMP_CTRL_DESTROY = 3,
};

/* Sub-opcodes inside OP_SUBMIT_COMMAND_STREAM */
enum VkRemCmdOp {
    CMD_BEGIN_RENDER_PASS = 1,
    CMD_NEXT_SUBPASS,
    CMD_END_RENDER_PASS,
    CMD_BIND_PIPELINE,
    CMD_BIND_VERTEX_BUFFERS,
    CMD_BIND_VERTEX_BUFFERS2,
    CMD_BIND_INDEX_BUFFER,
    CMD_BIND_DESC_SETS,
    CMD_PUSH_CONSTANTS,
    CMD_PUSH_DESC_SET,
    CMD_BEGIN_RENDERING,
    CMD_END_RENDERING,
    CMD_BEGIN_RENDER_PASS2,
    CMD_NEXT_SUBPASS2,
    CMD_END_RENDER_PASS2,

    CMD_SET_VIEWPORT = 20,
    CMD_SET_SCISSOR,
    CMD_SET_LINE_WIDTH,
    CMD_SET_DEPTH_BIAS,
    CMD_SET_BLEND_CONSTANTS,
    CMD_SET_DEPTH_BOUNDS,
    CMD_SET_STENCIL_COMPARE_MASK,
    CMD_SET_STENCIL_WRITE_MASK,
    CMD_SET_STENCIL_REFERENCE,

    /* VK_EXT_extended_dynamic_state */
    CMD_SET_CULL_MODE = 30,
    CMD_SET_FRONT_FACE,
    CMD_SET_PRIMITIVE_TOPOLOGY,
    CMD_SET_VIEWPORT_WITH_COUNT,
    CMD_SET_SCISSOR_WITH_COUNT,
    CMD_SET_DEPTH_TEST_ENABLE,
    CMD_SET_DEPTH_WRITE_ENABLE,
    CMD_SET_DEPTH_COMPARE_OP,
    CMD_SET_DEPTH_BOUNDS_TEST_ENABLE,
    CMD_SET_STENCIL_TEST_ENABLE,
    CMD_SET_STENCIL_OP,
    CMD_SET_LINE_STIPPLE,
    CMD_SET_SAMPLE_LOCATIONS,

    CMD_DRAW = 50,
    CMD_DRAW_INDEXED,
    CMD_DRAW_INDIRECT,
    CMD_DRAW_INDEXED_INDIRECT,
    CMD_DRAW_INDIRECT_COUNT,
    CMD_DRAW_INDEXED_INDIRECT_COUNT,
    CMD_DISPATCH,
    CMD_DISPATCH_BASE,
    CMD_DISPATCH_INDIRECT,

    CMD_COPY_BUFFER = 60,
    CMD_COPY_IMAGE,
    CMD_BLIT_IMAGE,
    CMD_COPY_BUFFER_TO_IMAGE,
    CMD_COPY_IMAGE_TO_BUFFER,
    CMD_RESOLVE_IMAGE,
    CMD_CLEAR_COLOR_IMAGE,
    CMD_CLEAR_DEPTH_STENCIL_IMAGE,
    CMD_CLEAR_ATTACHMENTS,
    CMD_FILL_BUFFER,
    CMD_UPDATE_BUFFER,
    CMD_COPY_BUFFER2,
    CMD_COPY_IMAGE2,
    CMD_BLIT_IMAGE2,
    CMD_COPY_BUFFER_TO_IMAGE2,
    CMD_COPY_IMAGE_TO_BUFFER2,
    CMD_RESOLVE_IMAGE2,

    CMD_PIPELINE_BARRIER = 80,
    CMD_PIPELINE_BARRIER2,
    CMD_SET_EVENT,
    CMD_RESET_EVENT,
    CMD_WAIT_EVENTS,
    CMD_WAIT_EVENTS2,
    CMD_SET_EVENT2,
    CMD_RESET_EVENT2,

    CMD_BEGIN_QUERY = 90,
    CMD_END_QUERY,
    CMD_RESET_QUERY_POOL,
    CMD_WRITE_TIMESTAMP,
    CMD_COPY_QUERY_POOL_RESULTS,
    CMD_EXECUTE_COMMANDS,
    CMD_WRITE_TIMESTAMP2,

    /* VK_EXT_transform_feedback */
    CMD_BIND_XFB_BUFFERS = 100,
    CMD_BEGIN_XFB,
    CMD_END_XFB,
    CMD_BEGIN_QUERY_INDEXED,
    CMD_END_QUERY_INDEXED,
    CMD_DRAW_INDIRECT_BYTE_COUNT,
};

/* -------------------------------------------------------------------------
 * Overflow-safe dynamic byte buffer writer & reader
 * ------------------------------------------------------------------------- */
typedef struct {
    uint8_t *data;
    size_t   len;
    size_t   cap;
    bool     oom;
} RemBuf;

static inline void rb_init(RemBuf *b, size_t initial_cap) {
    size_t cap = initial_cap ? initial_cap : 4096u;
    if (cap > (size_t)VKREM_MAX_PAYLOAD_BYTES) {
        cap = (size_t)VKREM_MAX_PAYLOAD_BYTES;
    }
    b->cap = cap;
    b->len = 0u;
    b->oom = false;
    b->data = (uint8_t *)malloc(b->cap);
    if (!b->data) {
        b->cap = 0u;
        b->oom = true;
    }
}

static inline void rb_reset(RemBuf *b) {
    b->len = 0u;
    b->oom = (b->data == NULL);
}

static inline void rb_free(RemBuf *b) {
    free(b->data);
    b->data = NULL;
    b->len = 0u;
    b->cap = 0u;
    b->oom = false;
}

static inline bool rb_reserve(RemBuf *b, size_t extra) {
    if (b->oom) return false;
    if (extra > SIZE_MAX - b->len) {
        b->oom = true;
        return false;
    }
    size_t needed = b->len + extra;
    if (needed > (size_t)VKREM_MAX_PAYLOAD_BYTES) {
        b->oom = true;
        return false;
    }
    if (needed <= b->cap) return true;
    size_t nc = b->cap ? b->cap : 4096u;
    while (nc < needed) {
        if (nc >= (size_t)VKREM_MAX_PAYLOAD_BYTES / 2u) {
            nc = (size_t)VKREM_MAX_PAYLOAD_BYTES;
            break;
        }
        nc *= 2u;
    }
    if (nc < needed) nc = needed;
    uint8_t *p = (uint8_t *)realloc(b->data, nc);
    if (!p) {
        b->oom = true;
        return false;
    }
    b->data = p;
    b->cap = nc;
    return true;
}

static inline void rb_write(RemBuf *b, const void *src, size_t n) {
    if (n == 0u) return;
    if (!src) {
        b->oom = true;
        return;
    }
    if (!rb_reserve(b, n)) return;
    memcpy(b->data + b->len, src, n);
    b->len += n;
}

static inline void rb_u8(RemBuf *b, uint8_t v)   { rb_write(b, &v, 1u); }
static inline void rb_u32(RemBuf *b, uint32_t v) { rb_write(b, &v, 4u); }
static inline void rb_i32(RemBuf *b, int32_t v)  { rb_write(b, &v, 4u); }
static inline void rb_u64(RemBuf *b, uint64_t v) { rb_write(b, &v, 8u); }
static inline void rb_f32(RemBuf *b, float v)    { rb_write(b, &v, 4u); }

static inline void rb_str(RemBuf *b, const char *s) {
    if (!s) {
        rb_u32(b, 0xFFFFFFFFu);
        return;
    }
    size_t n = strlen(s);
    if (n > (size_t)VKREM_MAX_STRING_LEN) {
        b->oom = true;
        return;
    }
    rb_u32(b, (uint32_t)n);
    rb_write(b, s, n);
}

typedef struct {
    const uint8_t *data;
    size_t         len;
    size_t         pos;
    bool           err;
} RemReader;

static inline void rr_init(RemReader *r, const uint8_t *data, size_t len) {
    r->data = data;
    r->len = len;
    r->pos = 0u;
    r->err = (data == NULL && len > 0u);
}

static inline bool rr_read(RemReader *r, void *dst, size_t n) {
    if (r->err || n > r->len - r->pos) {
        r->err = true;
        return false;
    }
    if (n > 0u) {
        if (!dst) {
            r->err = true;
            return false;
        }
        memcpy(dst, r->data + r->pos, n);
    }
    r->pos += n;
    return true;
}

static inline const uint8_t *rr_view(RemReader *r, size_t n) {
    if (r->err || n > r->len - r->pos) {
        r->err = true;
        return NULL;
    }
    const uint8_t *p = r->data ? (r->data + r->pos) : NULL;
    r->pos += n;
    return p;
}

static inline uint8_t  rr_u8(RemReader *r)  { uint8_t v = 0u;  rr_read(r, &v, 1u); return v; }
static inline uint32_t rr_u32(RemReader *r) { uint32_t v = 0u; rr_read(r, &v, 4u); return v; }
static inline int32_t  rr_i32(RemReader *r) { int32_t v = 0;   rr_read(r, &v, 4u); return v; }
static inline uint64_t rr_u64(RemReader *r) { uint64_t v = 0u; rr_read(r, &v, 8u); return v; }
static inline float    rr_f32(RemReader *r) { float v = 0.0f;  rr_read(r, &v, 4u); return v; }

static inline char *rr_str_dup(RemReader *r) {
    uint32_t n = rr_u32(r);
    if (r->err || n == 0xFFFFFFFFu) return NULL;
    if (n > (uint32_t)VKREM_MAX_STRING_LEN) {
        r->err = true;
        return NULL;
    }
    const uint8_t *p = rr_view(r, (size_t)n);
    if (!p && n > 0u) return NULL;
    char *s = (char *)malloc((size_t)n + 1u);
    if (!s) {
        r->err = true;
        return NULL;
    }
    if (n > 0u) memcpy(s, p, (size_t)n);
    s[n] = '\0';
    return s;
}

/* Constant-time byte comparison for auth tokens */
static inline bool ct_eq(const char *a, const char *b, size_t n) {
    if (!a || !b) return false;
    volatile uint8_t diff = 0u;
    for (size_t i = 0u; i < n; ++i) {
        diff |= (uint8_t)((uint8_t)a[i] ^ (uint8_t)b[i]);
    }
    return diff == 0u;
}

/* Reliable TCP send_all / recv_all (MSG_NOSIGNAL safe) */
static inline bool sock_send_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t sent = 0u;
    while (sent < len) {
        ssize_t n = send(fd, p + sent, len - sent, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        sent += (size_t)n;
    }
    return true;
}

static inline bool sock_recv_all(int fd, void *buf, size_t len) {
    uint8_t *p = (uint8_t *)buf;
    size_t got = 0u;
    while (got < len) {
        ssize_t n = recv(fd, p + got, len - got, 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        got += (size_t)n;
    }
    return true;
}

static inline uint64_t proto_monotonic_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0ull;
    return (uint64_t)ts.tv_sec * 1000ull + (uint64_t)(ts.tv_nsec / 1000000L);
}

/* Bounded-timeout TCP send/recv using poll() + MSG_DONTWAIT so an unresponsive
 * host peer can never wedge guest teardown or UI threads indefinitely. */
static inline bool sock_send_until(int fd, const void *buf, size_t len, uint64_t deadline) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t sent = 0u;
    while (sent < len) {
        if (proto_monotonic_ms() >= deadline) { errno = ETIMEDOUT; return false; }
        ssize_t n = send(fd, p + sent, len - sent, MSG_NOSIGNAL | MSG_DONTWAIT);
        if (n > 0) {
            sent += (size_t)n;
            continue;
        }
        if (n == 0) return false;
        if (errno == EINTR) continue;
        if (errno != EAGAIN && errno != EWOULDBLOCK) return false;
        uint64_t now = proto_monotonic_ms();
        if (now >= deadline) {
            errno = ETIMEDOUT;
            return false;
        }
        int rem = (int)((deadline - now) > 60000ull ? 60000ull : (deadline - now));
        struct pollfd pfd = { .fd = fd, .events = POLLOUT, .revents = 0 };
        int pr = poll(&pfd, 1u, rem);
        if (pr < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (pr == 0) {
            errno = ETIMEDOUT;
            return false;
        }
        if (pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) return false;
    }
    return true;
}

static inline bool sock_recv_until(int fd, void *buf, size_t len, uint64_t deadline) {
    uint8_t *p = (uint8_t *)buf;
    size_t got = 0u;
    while (got < len) {
        if (proto_monotonic_ms() >= deadline) { errno = ETIMEDOUT; return false; }
        ssize_t n = recv(fd, p + got, len - got, MSG_DONTWAIT);
        if (n > 0) {
            got += (size_t)n;
            continue;
        }
        if (n == 0) return false;
        if (errno == EINTR) continue;
        if (errno != EAGAIN && errno != EWOULDBLOCK) return false;
        uint64_t now = proto_monotonic_ms();
        if (now >= deadline) {
            errno = ETIMEDOUT;
            return false;
        }
        int rem = (int)((deadline - now) > 60000ull ? 60000ull : (deadline - now));
        struct pollfd pfd = { .fd = fd, .events = POLLIN, .revents = 0 };
        int pr = poll(&pfd, 1u, rem);
        if (pr < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (pr == 0) {
            errno = ETIMEDOUT;
            return false;
        }
        if (pfd.revents & (POLLERR | POLLNVAL)) return false;
        if ((pfd.revents & POLLHUP) && !(pfd.revents & POLLIN)) return false;
    }
    return true;
}

#endif /* UML_VK_REMOTING_PROTO_H */
