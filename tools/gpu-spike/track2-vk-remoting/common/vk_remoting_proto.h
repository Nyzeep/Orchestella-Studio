#pragma once
// Orchestella W04-06 Track 2 Prototype — Framed Binary Vulkan Remoting RPC Protocol
// Shared between Host daemon (Android NDK arm64) and Guest ICD (Linux glibc arm64).
#include <errno.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#define VKREM_MAGIC          0x4F52564Bu  // "ORVK"
#define VKREM_PROTO_VERSION  1u
#define VKREM_TOKEN_HEX_LEN  64u

#define VKREM_FLAG_HOSTFS    (1u << 0)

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
    uint32_t reserved;
} VkRemRespHdr;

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

    OP_CREATE_DEVICE = 30,
    OP_DESTROY_DEVICE,
    OP_GET_DEVICE_QUEUE,
    OP_DEVICE_WAIT_IDLE,
    OP_QUEUE_WAIT_IDLE,

    OP_ALLOCATE_MEMORY = 40,
    OP_FREE_MEMORY,
    OP_MEM_READ,
    OP_MEM_WRITE,
    OP_GET_DEVICE_MEMORY_COMMITMENT,

    OP_CREATE_BUFFER = 50,
    OP_DESTROY_BUFFER,
    OP_GET_BUFFER_MEM_REQ,
    OP_BIND_BUFFER_MEM,
    OP_GET_BUFFER_DEVICE_ADDRESS,
    OP_CREATE_BUFFER_VIEW,
    OP_DESTROY_BUFFER_VIEW,

    OP_CREATE_IMAGE = 60,
    OP_DESTROY_IMAGE,
    OP_GET_IMAGE_MEM_REQ,
    OP_BIND_IMAGE_MEM,
    OP_GET_IMAGE_SUBRESOURCE_LAYOUT,
    OP_CREATE_IMAGE_VIEW,
    OP_DESTROY_IMAGE_VIEW,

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
    OP_SUBMIT_COMMAND_STREAM, // Record entire command buffer on host (Begin + stream + End)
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
};

// Sub-opcodes inside OP_SUBMIT_COMMAND_STREAM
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

    CMD_SET_VIEWPORT = 20,
    CMD_SET_SCISSOR,
    CMD_SET_LINE_WIDTH,
    CMD_SET_DEPTH_BIAS,
    CMD_SET_BLEND_CONSTANTS,
    CMD_SET_DEPTH_BOUNDS,
    CMD_SET_STENCIL_COMPARE_MASK,
    CMD_SET_STENCIL_WRITE_MASK,
    CMD_SET_STENCIL_REFERENCE,

    // VK_EXT_extended_dynamic_state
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

    CMD_PIPELINE_BARRIER = 80,
    CMD_PIPELINE_BARRIER2,
    CMD_SET_EVENT,
    CMD_RESET_EVENT,
    CMD_WAIT_EVENTS,

    CMD_BEGIN_QUERY = 90,
    CMD_END_QUERY,
    CMD_RESET_QUERY_POOL,
    CMD_WRITE_TIMESTAMP,
    CMD_COPY_QUERY_POOL_RESULTS,
    CMD_EXECUTE_COMMANDS,

    // VK_EXT_transform_feedback
    CMD_BIND_XFB_BUFFERS = 100,
    CMD_BEGIN_XFB,
    CMD_END_XFB,
    CMD_BEGIN_QUERY_INDEXED,
    CMD_END_QUERY_INDEXED,
    CMD_DRAW_INDIRECT_BYTE_COUNT,
};

// ---------------------------------------------------------------------------
// Dynamic byte buffer writer / reader (bounds-checked, zero-UB memcpy)
// ---------------------------------------------------------------------------
typedef struct {
    uint8_t *data;
    size_t   len;
    size_t   cap;
    bool     oom;
} RemBuf;

static inline void rb_init(RemBuf *b, size_t initial_cap) {
    b->cap = initial_cap ? initial_cap : 4096;
    b->len = 0;
    b->oom = false;
    b->data = (uint8_t *)malloc(b->cap);
    if (!b->data) { b->cap = 0; b->oom = true; }
}

static inline void rb_reset(RemBuf *b) {
    b->len = 0;
    b->oom = (b->data == NULL);
}

static inline void rb_free(RemBuf *b) {
    free(b->data);
    b->data = NULL;
    b->len = b->cap = 0;
    b->oom = false;
}

static inline bool rb_reserve(RemBuf *b, size_t extra) {
    if (b->oom) return false;
    if (b->len + extra <= b->cap) return true;
    size_t nc = b->cap ? b->cap * 2 : 4096;
    while (nc < b->len + extra) {
        if (nc > (size_t)1 << 30) { b->oom = true; return false; }
        nc *= 2;
    }
    uint8_t *p = (uint8_t *)realloc(b->data, nc);
    if (!p) { b->oom = true; return false; }
    b->data = p;
    b->cap = nc;
    return true;
}

static inline void rb_write(RemBuf *b, const void *src, size_t n) {
    if (n == 0) return;
    if (!rb_reserve(b, n)) return;
    memcpy(b->data + b->len, src, n);
    b->len += n;
}

static inline void rb_u8(RemBuf *b, uint8_t v)   { rb_write(b, &v, 1); }
static inline void rb_u32(RemBuf *b, uint32_t v) { rb_write(b, &v, 4); }
static inline void rb_i32(RemBuf *b, int32_t v)  { rb_write(b, &v, 4); }
static inline void rb_u64(RemBuf *b, uint64_t v) { rb_write(b, &v, 8); }
static inline void rb_f32(RemBuf *b, float v)    { rb_write(b, &v, 4); }
static inline void rb_str(RemBuf *b, const char *s) {
    if (!s) { rb_u32(b, 0xFFFFFFFFu); return; }
    uint32_t n = (uint32_t)strlen(s);
    rb_u32(b, n);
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
    r->pos = 0;
    r->err = false;
}

static inline bool rr_read(RemReader *r, void *dst, size_t n) {
    if (r->err || r->pos + n > r->len) { r->err = true; return false; }
    if (n > 0) memcpy(dst, r->data + r->pos, n);
    r->pos += n;
    return true;
}

static inline const uint8_t *rr_view(RemReader *r, size_t n) {
    if (r->err || r->pos + n > r->len) { r->err = true; return NULL; }
    const uint8_t *p = r->data + r->pos;
    r->pos += n;
    return p;
}

static inline uint8_t  rr_u8(RemReader *r)  { uint8_t v = 0;  rr_read(r, &v, 1); return v; }
static inline uint32_t rr_u32(RemReader *r) { uint32_t v = 0; rr_read(r, &v, 4); return v; }
static inline int32_t  rr_i32(RemReader *r) { int32_t v = 0;  rr_read(r, &v, 4); return v; }
static inline uint64_t rr_u64(RemReader *r) { uint64_t v = 0; rr_read(r, &v, 8); return v; }
static inline float    rr_f32(RemReader *r) { float v = 0.0f; rr_read(r, &v, 4); return v; }

static inline char *rr_str_dup(RemReader *r) {
    uint32_t n = rr_u32(r);
    if (r->err || n == 0xFFFFFFFFu) return NULL;
    if (n > 65536u) { r->err = true; return NULL; }
    const uint8_t *p = rr_view(r, n);
    if (!p) return NULL;
    char *s = (char *)malloc(n + 1);
    if (!s) { r->err = true; return NULL; }
    memcpy(s, p, n);
    s[n] = '\0';
    return s;
}

// ---------------------------------------------------------------------------
// Reliable TCP send_all / recv_all (MSG_NOSIGNAL safe)
// ---------------------------------------------------------------------------
static inline bool sock_send_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t sent = 0;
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
    size_t got = 0;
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
