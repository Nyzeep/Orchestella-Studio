/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Included by uml_vk_guest_icd.c — Guest-Side Wayland WSI (VK_KHR_surface,
 * VK_KHR_wayland_surface, VK_KHR_get_surface_capabilities2, VK_KHR_swapchain).
 *
 * Lazily dlopen("libwayland-client.so.0", RTLD_NOW | RTLD_LOCAL) ONLY when
 * vkCreateWaylandSurfaceKHR is called (zero DT_NEEDED on libwayland-client.so.0).
 * Presents rendered Host VkImages via staging readback (hostfs fast-path) ->
 * Guest memfd wl_shm wl_buffer -> wl_surface_attach + damage + commit. */

#include <dlfcn.h>
#include <poll.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <time.h>
#ifdef ORCHESTELLA_QA_WINDOW
#include "uml_vk_qa_window.h"
#endif

#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001u
#endif

/* Opaque Wayland C ABI forward declarations (zero wayland-client.h dependency) */
struct wl_proxy;
struct wl_event_queue;
struct wl_interface;
struct wl_registry;
struct wl_shm;
struct wl_shm_pool;
struct wl_buffer;

/* Wayland wire opcodes verified against libwayland-client.so.0 */
#define WL_DISPLAY_GET_REGISTRY_OP       1u /* (n) */
#define WL_REGISTRY_BIND_OP              0u /* (usun) */
#define WL_SHM_CREATE_POOL_OP            0u /* (nhi) */
#define WL_SHM_POOL_CREATE_BUFFER_OP     0u /* (niiiiu) */
#define WL_SHM_POOL_DESTROY_OP           1u /* () */
#define WL_BUFFER_DESTROY_OP             0u /* () */
#define WL_SURFACE_ATTACH_OP             1u /* (?oii) */
#define WL_SURFACE_DAMAGE_OP             2u /* (iiii) */
#define WL_SURFACE_COMMIT_OP             6u /* () */
#define WL_SURFACE_DAMAGE_BUFFER_OP      9u /* (4iiii) - version >= 4 */

#define WL_SHM_FORMAT_ARGB8888           0u
#define WL_SHM_FORMAT_XRGB8888           1u

typedef struct wl_event_queue *(*PFN_wl_display_create_queue)(struct wl_display *);
typedef void (*PFN_wl_event_queue_destroy)(struct wl_event_queue *);
typedef void *(*PFN_wl_proxy_create_wrapper)(void *);
typedef void (*PFN_wl_proxy_wrapper_destroy)(void *);
typedef void (*PFN_wl_proxy_set_queue)(struct wl_proxy *, struct wl_event_queue *);
typedef struct wl_proxy *(*PFN_wl_proxy_marshal_constructor)(
    struct wl_proxy *, uint32_t, const struct wl_interface *, ...);
typedef struct wl_proxy *(*PFN_wl_proxy_marshal_constructor_versioned)(
    struct wl_proxy *, uint32_t, const struct wl_interface *, uint32_t, ...);
typedef void (*PFN_wl_proxy_marshal)(struct wl_proxy *, uint32_t, ...);
typedef void (*PFN_wl_proxy_destroy)(struct wl_proxy *);
typedef int (*PFN_wl_proxy_add_listener)(struct wl_proxy *, void (**)(void), void *);
typedef uint32_t (*PFN_wl_proxy_get_version)(struct wl_proxy *);
typedef int (*PFN_wl_display_roundtrip_queue)(struct wl_display *, struct wl_event_queue *);
typedef int (*PFN_wl_display_dispatch_queue_pending)(struct wl_display *, struct wl_event_queue *);
typedef int (*PFN_wl_display_flush)(struct wl_display *);

typedef struct WlClientApi {
    bool                                       loaded;
    bool                                       failed;
    void                                      *lib;
    PFN_wl_display_create_queue                display_create_queue;
    PFN_wl_event_queue_destroy                 event_queue_destroy;
    PFN_wl_proxy_create_wrapper                proxy_create_wrapper;
    PFN_wl_proxy_wrapper_destroy               proxy_wrapper_destroy;
    PFN_wl_proxy_set_queue                     proxy_set_queue;
    PFN_wl_proxy_marshal_constructor           proxy_marshal_constructor;
    PFN_wl_proxy_marshal_constructor_versioned proxy_marshal_constructor_versioned;
    PFN_wl_proxy_marshal                       proxy_marshal;
    PFN_wl_proxy_destroy                       proxy_destroy;
    PFN_wl_proxy_add_listener                  proxy_add_listener;
    PFN_wl_proxy_get_version                   proxy_get_version;
    PFN_wl_display_roundtrip_queue             display_roundtrip_queue;
    PFN_wl_display_dispatch_queue_pending      display_dispatch_queue_pending;
    PFN_wl_display_flush                       display_flush;
    int (*display_get_fd)(struct wl_display *);
    int (*prepare_read_queue)(struct wl_display *, struct wl_event_queue *);
    int (*read_events)(struct wl_display *);
    void (*cancel_read)(struct wl_display *);
    uint32_t (*proxy_id)(struct wl_proxy *);
    const struct wl_interface                 *registry_interface;
    const struct wl_interface                 *shm_interface;
    const struct wl_interface                 *shm_pool_interface;
    const struct wl_interface                 *buffer_interface;
} WlClientApi;

static pthread_mutex_t g_wl_lock = PTHREAD_MUTEX_INITIALIZER;
static WlClientApi     g_wl;

static bool wl_api_ensure_loaded(void) {
    pthread_mutex_lock(&g_wl_lock);
    if (g_wl.loaded) {
        pthread_mutex_unlock(&g_wl_lock);
        return true;
    }
    if (g_wl.failed) {
        pthread_mutex_unlock(&g_wl_lock);
        return false;
    }
    void *lib = dlopen("libwayland-client.so.0", RTLD_NOW | RTLD_LOCAL);
    if (!lib) {
        g_wl.failed = true;
        pthread_mutex_unlock(&g_wl_lock);
        return false;
    }
#define WL_SYM(field, name) do { \
    *(void **)(&g_wl.field) = dlsym(lib, #name); \
    if (!g_wl.field) { dlclose(lib); memset(&g_wl, 0, sizeof(g_wl)); g_wl.failed = true; pthread_mutex_unlock(&g_wl_lock); return false; } \
} while (0)
    WL_SYM(display_create_queue, wl_display_create_queue);
    WL_SYM(event_queue_destroy, wl_event_queue_destroy);
    WL_SYM(proxy_create_wrapper, wl_proxy_create_wrapper);
    WL_SYM(proxy_wrapper_destroy, wl_proxy_wrapper_destroy);
    WL_SYM(proxy_set_queue, wl_proxy_set_queue);
    WL_SYM(proxy_marshal_constructor, wl_proxy_marshal_constructor);
    WL_SYM(proxy_marshal_constructor_versioned, wl_proxy_marshal_constructor_versioned);
    WL_SYM(proxy_marshal, wl_proxy_marshal);
    WL_SYM(proxy_destroy, wl_proxy_destroy);
    WL_SYM(proxy_add_listener, wl_proxy_add_listener);
    WL_SYM(proxy_get_version, wl_proxy_get_version);
    WL_SYM(display_roundtrip_queue, wl_display_roundtrip_queue);
    WL_SYM(display_dispatch_queue_pending, wl_display_dispatch_queue_pending);
    WL_SYM(display_flush, wl_display_flush);
    WL_SYM(display_get_fd, wl_display_get_fd);
    WL_SYM(prepare_read_queue, wl_display_prepare_read_queue);
    WL_SYM(read_events, wl_display_read_events);
    WL_SYM(cancel_read, wl_display_cancel_read);
    WL_SYM(proxy_id, wl_proxy_get_id);
    WL_SYM(registry_interface, wl_registry_interface);
    WL_SYM(shm_interface, wl_shm_interface);
    WL_SYM(shm_pool_interface, wl_shm_pool_interface);
    WL_SYM(buffer_interface, wl_buffer_interface);
#undef WL_SYM
    g_wl.lib = lib;
    g_wl.loaded = true;
    pthread_mutex_unlock(&g_wl_lock);
    return true;
}

#define ICD_WL_SURFACE_MAGIC               0x4F574C53u /* "OWLS" */
#define ICD_SWAPCHAIN_MAX_IMGS             8u
#define ICD_COMP_NOT_READY_MAX_RETRIES     5u
#define ICD_COMP_SUSTAINED_NOT_READY_LIMIT 3u

typedef struct WsiWlState {
    struct wl_display     *display;
    struct wl_surface     *surface;
    struct wl_event_queue *wl_queue;
    struct wl_display     *wl_display_wrapper;
    struct wl_registry    *wl_registry;
    struct wl_shm         *wl_shm;
    bool                   has_argb8888;
    bool                   has_xrgb8888;
} WsiWlState;

typedef struct IcdWaylandSurface {
    VkIcdSurfaceWayland    base; /* Must be first for Khronos Loader VkIcdSurfaceBase ABI */
    uint32_t               magic;
    IcdInstance           *inst;
} IcdWaylandSurface;

typedef struct WlShmListener {
    void (*format)(void *data, struct wl_shm *wl_shm, uint32_t format);
} WlShmListener;

typedef struct WlRegistryListener {
    void (*global)(void *data, struct wl_registry *wl_registry,
                   uint32_t name, const char *interface, uint32_t version);
    void (*global_remove)(void *data, struct wl_registry *wl_registry, uint32_t name);
} WlRegistryListener;

typedef struct WlBufferListener {
    void (*release)(void *data, struct wl_buffer *wl_buffer);
} WlBufferListener;

static void wsi_shm_format_cb(void *data, struct wl_shm *wl_shm, uint32_t format) {
    (void)wl_shm;
    WsiWlState *s = (WsiWlState *)data;
    if (format == WL_SHM_FORMAT_ARGB8888) s->has_argb8888 = true;
    if (format == WL_SHM_FORMAT_XRGB8888) s->has_xrgb8888 = true;
}

static const WlShmListener g_wsi_shm_listener = {
    .format = wsi_shm_format_cb,
};

static void wsi_registry_global_cb(void *data, struct wl_registry *reg,
                                   uint32_t name, const char *interface, uint32_t version) {
    WsiWlState *s = (WsiWlState *)data;
    if (!s->wl_shm && interface && strcmp(interface, "wl_shm") == 0) {
        uint32_t bind_ver = version >= 1u ? 1u : version;
        struct wl_proxy *p = g_wl.proxy_marshal_constructor_versioned(
            (struct wl_proxy *)reg, WL_REGISTRY_BIND_OP,
            g_wl.shm_interface, bind_ver,
            name, "wl_shm", bind_ver, NULL);
        if (p && g_wl.proxy_add_listener(p, (void (**)(void))&g_wsi_shm_listener, s) == 0) {
            s->wl_shm = (struct wl_shm *)p;
        } else if (p) {
            g_wl.proxy_destroy(p);
        }
    }
}

static void wsi_registry_global_remove_cb(void *data, struct wl_registry *reg, uint32_t name) {
    (void)data;
    (void)reg;
    (void)name;
}

static const WlRegistryListener g_wsi_registry_listener = {
    .global = wsi_registry_global_cb,
    .global_remove = wsi_registry_global_remove_cb,
};

static void wsi_wl_state_destroy(WsiWlState *ws);

static bool wsi_wl_state_init(WsiWlState *ws, struct wl_display *display, struct wl_surface *surface) {
    memset(ws, 0, sizeof(*ws));
    if (!display || !surface) return false;
    if (!wl_api_ensure_loaded()) return false;
    ws->display = display;
    ws->surface = surface;
    ws->wl_queue = g_wl.display_create_queue(display);
    if (!ws->wl_queue) return false;
    ws->wl_display_wrapper = (struct wl_display *)g_wl.proxy_create_wrapper(display);
    if (!ws->wl_display_wrapper) {
        g_wl.event_queue_destroy(ws->wl_queue);
        ws->wl_queue = NULL;
        return false;
    }
    g_wl.proxy_set_queue((struct wl_proxy *)ws->wl_display_wrapper, ws->wl_queue);
    struct wl_proxy *reg = g_wl.proxy_marshal_constructor(
        (struct wl_proxy *)ws->wl_display_wrapper, WL_DISPLAY_GET_REGISTRY_OP,
        g_wl.registry_interface, NULL);
    if (!reg) {
        g_wl.proxy_wrapper_destroy(ws->wl_display_wrapper);
        g_wl.event_queue_destroy(ws->wl_queue);
        memset(ws, 0, sizeof(*ws));
        return false;
    }
    ws->wl_registry = (struct wl_registry *)reg;
    /* Two roundtrips on our private queue: 1) bind wl_shm, 2) receive wl_shm::format events */
    if (g_wl.proxy_add_listener(reg, (void (**)(void))&g_wsi_registry_listener, ws) == 0 &&
        g_wl.display_roundtrip_queue(display, ws->wl_queue) >= 0 && ws->wl_shm &&
        g_wl.display_roundtrip_queue(display, ws->wl_queue) >= 0) {
        return true;
    }
    wsi_wl_state_destroy(ws);
    return false;
}

static void wsi_wl_state_destroy(WsiWlState *ws) {
    if (!ws || !g_wl.loaded) return;
    if (ws->wl_shm) {
        g_wl.proxy_destroy((struct wl_proxy *)ws->wl_shm);
        ws->wl_shm = NULL;
    }
    if (ws->wl_registry) {
        g_wl.proxy_destroy((struct wl_proxy *)ws->wl_registry);
        ws->wl_registry = NULL;
    }
    if (ws->wl_display_wrapper) {
        g_wl.proxy_wrapper_destroy(ws->wl_display_wrapper);
        ws->wl_display_wrapper = NULL;
    }
    if (ws->wl_queue) {
        g_wl.event_queue_destroy(ws->wl_queue);
        ws->wl_queue = NULL;
    }
}

static atomic_uint g_wsi_surface_seq = 1u;

static uint64_t wsi_next_surface_id(void) {
    uint32_t seq = atomic_fetch_add(&g_wsi_surface_seq, 1u);
    return (((uint64_t)(uint32_t)getpid()) << 32) | (uint64_t)(seq ? seq : 1u);
}

typedef struct IcdSwapchainImage {
    VkImage           image;
    VkDeviceMemory    image_mem;
    VkBuffer          staging_buf;
    VkDeviceMemory    staging_mem;
    uint64_t          staging_size;
    struct wl_buffer *wl_buffer;
    uint8_t          *shm_pixels;
    size_t            shm_size;
    bool              shm_is_mmap;
    bool              acquired;
    bool              wl_busy;
    bool              gpu_busy;
    uint32_t          wl_release_count;
    uint32_t          trace_seq;
    uint64_t          trace_commit_ns;
} IcdSwapchainImage;

typedef struct IcdRetiredWsi {
    IcdSwapchainImage     images[ICD_SWAPCHAIN_MAX_IMGS];
    uint32_t              image_count;
    WsiWlState            wl;
    bool                  wl_active;
    VkCommandPool         cmd_pool;
    VkCommandBuffer       readback_cb;
    VkFence               readback_fence;
    uint32_t              readback_img_idx;
    bool                  readback_in_flight;
    struct IcdRetiredWsi *next;
} IcdRetiredWsi;

#define WSI_PERF_SAMPLES 128u
#define WSI_DEFAULT_DESTROY_WAIT_NS 2000000000ull
#define WSI_DEVICE_TEARDOWN_BUDGET_NS 1000000000ull

typedef struct IcdSwapchain {
    IcdDevice          *dev;
    WsiWlState          wl;
    bool                wl_active;
    bool                force_opaque_alpha;
    bool                comp_present;
#ifdef ORCHESTELLA_QA_WINDOW
    QaWindow            window;
#endif
    uint64_t            surface_id;
    uint32_t            comp_busy_mask;
    uint32_t            comp_slot_busy_mask;
    uint32_t            comp_slot_to_img[VKREM_COMP_SLOTS_PER_SURFACE];
    uint8_t             comp_img_inflight[ICD_SWAPCHAIN_MAX_IMGS];
    uint32_t            comp_consecutive_not_ready;
    uint32_t            comp_frame_flags;
    uint32_t            comp_direct_frames;
    uint32_t            comp_readback_frames;
    uint32_t            perf_win_direct_frames;
    uint32_t            perf_win_readback_frames;
    uint64_t            perf_win_start_rpcs;
    uint64_t            perf_win_start_bytes;
    uint32_t            perf_flat_frames;
    uint32_t            perf_same_frames;
    uint64_t            perf_last_hash;
    bool                perf_has_hash;
    uint32_t            perf_lat_us[WSI_PERF_SAMPLES];
    uint32_t            perf_lat_count;
    uint32_t            perf_lat_idx;
    uint32_t            perf_win_wl_releases_base;
    uint32_t            perf_win_slow_presents;
    uint32_t            perf_win_max_submit_us;
    uint32_t            perf_win_max_fence_us;
    uint32_t            perf_win_max_read_us;
    uint32_t            perf_win_max_wl_us;
    bool                readback_in_flight;
    uint32_t            readback_img_idx;
    bool                reported_mixed;
    bool                readback_inited;
    uint32_t            width;
    uint32_t            height;
    VkFormat            format;
    bool                needs_rb_swap;
    uint32_t            wl_shm_format;
    uint32_t            image_count;
    uint32_t            next_acquire_idx;
    IcdSwapchainImage   images[ICD_SWAPCHAIN_MAX_IMGS];
    VkCommandPool       cmd_pool;
    uint32_t            cmd_pool_qf;
    VkCommandBuffer     readback_cb;
    VkFence             readback_fence;
    pthread_mutex_t     lock;
} IcdSwapchain;

static uint64_t wsi_destroy_wait_timeout(const IcdDevice *dev) {
    return (dev && dev->wsi_destroy_wait_ns > 0u)
               ? dev->wsi_destroy_wait_ns : WSI_DEFAULT_DESTROY_WAIT_NS;
}

static uint64_t wsi_teardown_budget_ns(const IcdDevice *dev) {
    return (dev && dev->wsi_teardown_budget_ns > 0u)
               ? dev->wsi_teardown_budget_ns : WSI_DEVICE_TEARDOWN_BUDGET_NS;
}

static uint64_t wsi_present_wait_timeout(const IcdDevice *dev) {
    return (dev && dev->wsi_present_wait_ns > 0u)
               ? dev->wsi_present_wait_ns : 10000000000ull;
}

static uint32_t wsi_total_wl_releases(const IcdSwapchain *sc) {
    if (!sc) return 0u;
    uint32_t sum = 0u;
    for (uint32_t i = 0u; i < sc->image_count && i < ICD_SWAPCHAIN_MAX_IMGS; ++i) {
        sum += sc->images[i].wl_release_count;
    }
    return sum;
}

static void wsi_perf_reset_window(IcdSwapchain *sc) {
    if (!sc || !sc->dev) return;
    sc->perf_win_direct_frames = 0u;
    sc->perf_win_readback_frames = 0u;
    sc->perf_flat_frames = 0u;
    sc->perf_same_frames = 0u;
    sc->perf_lat_count = 0u;
    sc->perf_lat_idx = 0u;
    sc->perf_win_wl_releases_base = wsi_total_wl_releases(sc);
    sc->perf_win_slow_presents = 0u;
    sc->perf_win_max_submit_us = 0u;
    sc->perf_win_max_fence_us = 0u;
    sc->perf_win_max_read_us = 0u;
    sc->perf_win_max_wl_us = 0u;
    sc->perf_win_start_rpcs = atomic_load(&sc->dev->perf_rpc_count);
    sc->perf_win_start_bytes = atomic_load(&sc->dev->perf_mem_write_bytes) +
                               atomic_load(&sc->dev->perf_mem_read_bytes);
}

static int wsi_cmp_u32(const void *a, const void *b) {
    uint32_t va = *(const uint32_t *)a, vb = *(const uint32_t *)b;
    return (va > vb) - (va < vb);
}

static void wsi_emit_perf(IcdSwapchain *sc) {
    if (!sc || !sc->dev) return;
    uint32_t win_frames = sc->perf_win_direct_frames + sc->perf_win_readback_frames;
    if (win_frames == 0u) return;
    if (!sc->dev->trace_wayland && !sc->dev->perf_trace) {
        wsi_perf_reset_window(sc);
        return;
    }
    uint32_t sorted[WSI_PERF_SAMPLES];
    uint32_t n = sc->perf_lat_count;
    uint32_t p50 = 0u, p95 = 0u, max_v = 0u;
    if (n > 0u) {
        memcpy(sorted, sc->perf_lat_us, (size_t)n * sizeof(uint32_t));
        qsort(sorted, n, sizeof(uint32_t), wsi_cmp_u32);
        p50 = sorted[n / 2u];
        p95 = sorted[((n - 1u) * 95u) / 100u];
        max_v = sorted[n - 1u];
    }
    uint64_t cum_rpcs = atomic_load(&sc->dev->perf_rpc_count);
    uint64_t cum_bytes = atomic_load(&sc->dev->perf_mem_write_bytes) +
                         atomic_load(&sc->dev->perf_mem_read_bytes);
    uint64_t win_rpcs = (cum_rpcs >= sc->perf_win_start_rpcs)
                            ? (cum_rpcs - sc->perf_win_start_rpcs) : 0ull;
    uint64_t win_bytes = (cum_bytes >= sc->perf_win_start_bytes)
                             ? (cum_bytes - sc->perf_win_start_bytes) : 0ull;
    uint32_t direct_sampled = (sc->comp_present || sc->comp_direct_frames > 0u) ? 1u : 0u;
    uint32_t resizes = atomic_load(&sc->dev->perf_resize_rebuilds);
    /* perf2 strictly separates same-window RPC/byte deltas from device cumulative
     * counters, marks unsampled direct-composite explicitly, and reports internal
     * QueuePresent latency (qp_*) separately from unsampled display scanout (disp_n=0). */
    fprintf(stderr,
            "[uml-vk] perf2 win_frames=%u win_rpcs=%llu win_bytes=%llu cum_rpcs=%llu cum_bytes=%llu "
            "direct_sampled=%u direct=%u readback=%u copies=%u "
            "qp_n=%u qp_p50=%u qp_p95=%u qp_max=%u disp_n=0 disp_p50=0 disp_p95=0 disp_max=0 "
            "flat=%u same=%u resizes=%u\n",
            win_frames, (unsigned long long)win_rpcs, (unsigned long long)win_bytes,
            (unsigned long long)cum_rpcs, (unsigned long long)cum_bytes,
            direct_sampled, sc->perf_win_direct_frames, sc->perf_win_readback_frames,
            sc->perf_win_readback_frames, n, p50, p95, max_v,
            sc->perf_flat_frames, sc->perf_same_frames, resizes);
    {
        uint32_t cur_rel = wsi_total_wl_releases(sc);
        uint32_t win_rel = (cur_rel >= sc->perf_win_wl_releases_base)
                               ? (cur_rel - sc->perf_win_wl_releases_base) : 0u;
        fprintf(stderr,
                "[uml-vk] wsi_stats submitted=%u wl_released=%u readback=%u slow_presents=%u "
                "max_submit_us=%u max_fence_us=%u max_read_us=%u max_wl_us=%u\n",
                win_frames, win_rel, sc->perf_win_readback_frames, sc->perf_win_slow_presents,
                sc->perf_win_max_submit_us, sc->perf_win_max_fence_us,
                sc->perf_win_max_read_us, sc->perf_win_max_wl_us);
    }
    wsi_perf_reset_window(sc);
}

static void wsi_record_frame_perf(IcdSwapchain *sc, const IcdSwapchainImage *im,
                                  uint64_t start_ns, bool is_direct) {
    if (is_direct) sc->perf_win_direct_frames++;
    else sc->perf_win_readback_frames++;
    uint64_t end_ns = wait_now_ns();
    if (end_ns >= start_ns && start_ns > 0u) {
        uint64_t us = (end_ns - start_ns) / 1000ull;
        if (us > UINT32_MAX) us = UINT32_MAX;
        sc->perf_lat_us[sc->perf_lat_idx] = (uint32_t)us;
        sc->perf_lat_idx = (sc->perf_lat_idx + 1u) % WSI_PERF_SAMPLES;
        if (sc->perf_lat_count < WSI_PERF_SAMPLES) sc->perf_lat_count++;
    }
    if (im && im->shm_pixels && im->shm_size >= 4u) {
        size_t pixels = im->shm_size / 4u;
        size_t step = pixels / 256u + 1u;
        uint64_t h = ((uint64_t)0xcbf29ce4u << 32) | 0x84222325u; /* FNV-1a 64-bit basis */
        bool flat = true;
        for (size_t i = 0u; i < pixels; i += step) {
            const uint8_t *px = im->shm_pixels + i * 4u;
            if (i > 0u && memcmp(im->shm_pixels, px, 3u) != 0) flat = false;
            h ^= (uint64_t)px[0] | ((uint64_t)px[1] << 8) | ((uint64_t)px[2] << 16);
            h *= 1099511628211ull;
        }
        if (flat) sc->perf_flat_frames++;
        if (sc->perf_has_hash && h == sc->perf_last_hash) sc->perf_same_frames++;
        sc->perf_last_hash = h;
        sc->perf_has_hash = true;
    }
    uint32_t win_total = sc->perf_win_direct_frames + sc->perf_win_readback_frames;
    if (win_total >= 300u) wsi_emit_perf(sc);
}

static VkResult wsi_wait_readback_fence_bounded(IcdSwapchain *sc, uint64_t timeout_ns) {
    if (!sc || !sc->readback_in_flight || sc->readback_fence == VK_NULL_HANDLE) return VK_SUCCESS;
    IcdDevice *dev = sc->dev;
    if (!dev || !dev->inst || dev->inst->lost) {
        return VK_ERROR_DEVICE_LOST;
    }
    VkResult vr = wait_fences_rpc(dev, 1u, &sc->readback_fence, VK_TRUE, timeout_ns);
    if (vr == VK_SUCCESS) {
        sc->readback_in_flight = false;
        if (sc->readback_img_idx < sc->image_count) sc->images[sc->readback_img_idx].gpu_busy = false;
    } else if (vr == VK_ERROR_DEVICE_LOST) {
        dev->inst->lost = true;
        icd_record_first_fail(dev, "wsi_wait", "device_lost", 0u, vr);
    } else {
        icd_record_first_fail(dev, "wsi_wait", "fence", 0u, vr);
    }
    return vr;
}

/* Only sample an already-read-back window buffer. Never copy pixels out or
 * report their values. A successful flush does not imply display scanout. */
static void wsi_trace_commit(IcdSwapchain *sc, const IcdSwapchainImage *im) {
    if (sc->reported_mixed || !im->shm_pixels || im->shm_size < 4u) return;
    const size_t pixels = im->shm_size / 4u;
    const size_t step = pixels / 1024u + 1u;
    for (size_t i = 1u; i < pixels; i += step) {
        if (memcmp(im->shm_pixels, im->shm_pixels + i * 4u, 3u) != 0) {
            sc->reported_mixed = true;
            break;
        }
    }
    if (sc->reported_mixed || sc->comp_readback_frames == 1u)
        fprintf(stderr, "[uml-vk] wayland=%s\n", sc->reported_mixed ? "mixed" : "flat");
}

static void wsi_buffer_release_cb(void *data, struct wl_buffer *wl_buffer) {
    IcdSwapchainImage *im = (IcdSwapchainImage *)data;
    if (im && im->wl_busy && im->wl_buffer == wl_buffer) {
        if (im->trace_seq) {
            uint64_t now = wait_now_ns();
            fprintf(stderr, "[uml-vk] scene_release seq=%u buffer=%u elapsed_us=%llu\n",
                    im->trace_seq, g_wl.proxy_id((struct wl_proxy *)wl_buffer),
                    (unsigned long long)((now - im->trace_commit_ns) / 1000u));
            im->trace_seq = 0;
        }
        im->wl_busy = false;
        im->wl_release_count++;
    }
}

static const WlBufferListener g_wsi_buffer_listener = {
    .release = wsi_buffer_release_cb,
};

static int wsi_create_shm_fd(size_t size) {
    int fd = -1;
#ifdef SYS_memfd_create
    fd = (int)syscall(SYS_memfd_create, "orchestella-wsi", (unsigned int)MFD_CLOEXEC);
#endif
    if (fd < 0) {
        char tmpl[] = "/tmp/orchestella-wsi-XXXXXX";
        fd = mkstemp(tmpl);
        if (fd >= 0) {
            unlink(tmpl);
            int flags = fcntl(fd, F_GETFD);
            if (flags >= 0) (void)fcntl(fd, F_SETFD, flags | FD_CLOEXEC);
        }
    }
    if (fd < 0) return -1;
    if (ftruncate(fd, (off_t)size) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static uint32_t wsi_find_mem_type(const VkPhysicalDeviceMemoryProperties *mp,
                                  uint32_t type_bits, VkMemoryPropertyFlags required,
                                  VkMemoryPropertyFlags preferred) {
    uint32_t fallback = UINT32_MAX;
    for (uint32_t i = 0u; i < mp->memoryTypeCount; ++i) {
        if ((type_bits & (1u << i)) == 0u) continue;
        VkMemoryPropertyFlags pf = mp->memoryTypes[i].propertyFlags;
        if ((pf & required) != required) continue;
        if ((pf & preferred) == preferred) return i;
        if (fallback == UINT32_MAX) fallback = i;
    }
    if (fallback != UINT32_MAX) return fallback;
    for (uint32_t i = 0u; i < mp->memoryTypeCount; ++i) {
        if (type_bits & (1u << i)) return i;
    }
    return 0u;
}

#include "uml_vk_shm_pixels.h"

static void wsi_swap_rb_inplace(uint8_t *pixels, uint32_t width, uint32_t height, bool force_opaque) {
    size_t count = (size_t)width * (size_t)height;
    for (size_t i = 0u; i < count; ++i) {
        uint8_t *p = pixels + i * 4u;
        uint8_t r = p[0];
        p[0] = p[2];
        p[2] = r;
        if (force_opaque) p[3] = 0xFFu;
    }
}

static void wsi_force_opaque_inplace(uint8_t *pixels, uint32_t width, uint32_t height) {
    size_t count = (size_t)width * (size_t)height;
    for (size_t i = 0u; i < count; ++i) {
        pixels[i * 4u + 3u] = 0xFFu;
    }
}

static IcdQueue *wsi_get_device_queue(IcdDevice *dev) {
    if (!dev) return NULL;
    VkQueue q = VK_NULL_HANDLE;
    icd_GetDeviceQueue((VkDevice)dev, dev->primary_qf, 0u, &q);
    return (IcdQueue *)q;
}

static VkResult wsi_ensure_readback_cmd(IcdSwapchain *sc, uint32_t qf) {
    IcdDevice *dev = sc->dev;
    if (sc->readback_in_flight) {
        VkResult wvr = wsi_wait_readback_fence_bounded(sc, wsi_destroy_wait_timeout(dev));
        if (wvr != VK_SUCCESS) return wvr;
    }
    if (sc->cmd_pool != VK_NULL_HANDLE && sc->cmd_pool_qf == qf && sc->readback_cb != VK_NULL_HANDLE) {
        return VK_SUCCESS;
    }
    if (sc->readback_cb != VK_NULL_HANDLE && sc->cmd_pool != VK_NULL_HANDLE) {
        icd_FreeCommandBuffers((VkDevice)dev, sc->cmd_pool, 1u, &sc->readback_cb);
        sc->readback_cb = VK_NULL_HANDLE;
    }
    if (sc->cmd_pool != VK_NULL_HANDLE) {
        icd_DestroyCommandPool((VkDevice)dev, sc->cmd_pool, NULL);
        sc->cmd_pool = VK_NULL_HANDLE;
    }
    VkCommandPoolCreateInfo cpci = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,
        .queueFamilyIndex = qf,
    };
    VkResult vr = icd_CreateCommandPool((VkDevice)dev, &cpci, NULL, &sc->cmd_pool);
    if (vr != VK_SUCCESS) return vr;
    sc->cmd_pool_qf = qf;

    VkCommandBufferAllocateInfo cbai = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = sc->cmd_pool,
        .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
        .commandBufferCount = 1u,
    };
    vr = icd_AllocateCommandBuffers((VkDevice)dev, &cbai, &sc->readback_cb);
    if (vr != VK_SUCCESS) {
        icd_DestroyCommandPool((VkDevice)dev, sc->cmd_pool, NULL);
        sc->cmd_pool = VK_NULL_HANDLE;
        return vr;
    }
    return VK_SUCCESS;
}

/* -------------------------------------------------------------------------
 * VK_KHR_wayland_surface & VK_KHR_surface entrypoints
 * ------------------------------------------------------------------------- */
static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateWaylandSurfaceKHR(
        VkInstance instance, const VkWaylandSurfaceCreateInfoKHR *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkSurfaceKHR *pSurface) {
    (void)pAllocator;
    if (!instance || !pCreateInfo || !pSurface || !pCreateInfo->display || !pCreateInfo->surface) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    IcdWaylandSurface *s = (IcdWaylandSurface *)calloc(1u, sizeof(IcdWaylandSurface));
    if (!s) return VK_ERROR_OUT_OF_HOST_MEMORY;
    s->base.base.platform = VK_ICD_WSI_PLATFORM_WAYLAND;
    s->base.display = pCreateInfo->display;
    s->base.surface = pCreateInfo->surface;
    s->magic = ICD_WL_SURFACE_MAGIC;
    s->inst = (IcdInstance *)instance;
    *pSurface = (VkSurfaceKHR)(uintptr_t)s;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroySurfaceKHR(
        VkInstance instance, VkSurfaceKHR surface, const VkAllocationCallbacks *pAllocator) {
    (void)instance;
    (void)pAllocator;
    if (surface == VK_NULL_HANDLE) return;
    IcdWaylandSurface *s = (IcdWaylandSurface *)(uintptr_t)surface;
    if (s->magic != ICD_WL_SURFACE_MAGIC) return;
    s->magic = 0u;
    free(s);
}

static VKAPI_ATTR VkBool32 VKAPI_CALL icd_GetPhysicalDeviceWaylandPresentationSupportKHR(
        VkPhysicalDevice physicalDevice, uint32_t queueFamilyIndex, struct wl_display *display) {
    (void)physicalDevice;
    (void)queueFamilyIndex;
    return display != NULL ? VK_TRUE : VK_FALSE;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPhysicalDeviceSurfaceSupportKHR(
        VkPhysicalDevice physicalDevice, uint32_t queueFamilyIndex,
        VkSurfaceKHR surface, VkBool32 *pSupported) {
    (void)physicalDevice;
    (void)queueFamilyIndex;
    (void)surface;
    if (!pSupported) return VK_ERROR_UNKNOWN;
    *pSupported = VK_TRUE;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPhysicalDeviceSurfaceCapabilitiesKHR(
        VkPhysicalDevice physicalDevice, VkSurfaceKHR surface,
        VkSurfaceCapabilitiesKHR *pSurfaceCapabilities) {
    (void)physicalDevice;
    (void)surface;
    if (!pSurfaceCapabilities) return VK_ERROR_UNKNOWN;
    memset(pSurfaceCapabilities, 0, sizeof(*pSurfaceCapabilities));
    pSurfaceCapabilities->minImageCount = 2u;
    pSurfaceCapabilities->maxImageCount = ICD_SWAPCHAIN_MAX_IMGS;
    /* Wayland surfaces do not prescribe a fixed extent; UINT32_MAX instructs the app to choose. */
    pSurfaceCapabilities->currentExtent.width = 0xFFFFFFFFu;
    pSurfaceCapabilities->currentExtent.height = 0xFFFFFFFFu;
    pSurfaceCapabilities->minImageExtent.width = 1u;
    pSurfaceCapabilities->minImageExtent.height = 1u;
    pSurfaceCapabilities->maxImageExtent.width = 8192u;
    pSurfaceCapabilities->maxImageExtent.height = 8192u;
    pSurfaceCapabilities->maxImageArrayLayers = 1u;
    pSurfaceCapabilities->supportedTransforms = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR;
    pSurfaceCapabilities->currentTransform = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR;
    pSurfaceCapabilities->supportedCompositeAlpha =
        VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR |
        VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR |
        VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR;
    pSurfaceCapabilities->supportedUsageFlags =
        VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT |
        VK_IMAGE_USAGE_TRANSFER_SRC_BIT |
        VK_IMAGE_USAGE_TRANSFER_DST_BIT |
        VK_IMAGE_USAGE_SAMPLED_BIT |
        VK_IMAGE_USAGE_STORAGE_BIT;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPhysicalDeviceSurfaceCapabilities2KHR(
        VkPhysicalDevice physicalDevice, const VkPhysicalDeviceSurfaceInfo2KHR *pSurfaceInfo,
        VkSurfaceCapabilities2KHR *pSurfaceCapabilities) {
    if (!pSurfaceInfo || !pSurfaceCapabilities) return VK_ERROR_UNKNOWN;
    VkResult vr = icd_GetPhysicalDeviceSurfaceCapabilitiesKHR(
        physicalDevice, pSurfaceInfo->surface, &pSurfaceCapabilities->surfaceCapabilities);
    for (VkBaseOutStructure *p = (VkBaseOutStructure *)pSurfaceCapabilities->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_SHARED_PRESENT_SURFACE_CAPABILITIES_KHR) {
            VkSharedPresentSurfaceCapabilitiesKHR *sp = (VkSharedPresentSurfaceCapabilitiesKHR *)p;
            sp->sharedPresentSupportedUsageFlags = 0u;
        }
    }
    return vr;
}

static const VkSurfaceFormatKHR g_wsi_surface_formats[] = {
    { VK_FORMAT_B8G8R8A8_UNORM, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR },
    { VK_FORMAT_B8G8R8A8_SRGB,  VK_COLOR_SPACE_SRGB_NONLINEAR_KHR },
    { VK_FORMAT_R8G8B8A8_UNORM, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR },
    { VK_FORMAT_R8G8B8A8_SRGB,  VK_COLOR_SPACE_SRGB_NONLINEAR_KHR },
};
#define WSI_SURFACE_FORMATS_COUNT (4u)

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPhysicalDeviceSurfaceFormatsKHR(
        VkPhysicalDevice physicalDevice, VkSurfaceKHR surface,
        uint32_t *pSurfaceFormatCount, VkSurfaceFormatKHR *pSurfaceFormats) {
    (void)physicalDevice;
    (void)surface;
    if (!pSurfaceFormatCount) return VK_ERROR_UNKNOWN;
    if (!pSurfaceFormats) {
        *pSurfaceFormatCount = WSI_SURFACE_FORMATS_COUNT;
        return VK_SUCCESS;
    }
    uint32_t copy = (*pSurfaceFormatCount < WSI_SURFACE_FORMATS_COUNT)
                        ? *pSurfaceFormatCount : WSI_SURFACE_FORMATS_COUNT;
    memcpy(pSurfaceFormats, g_wsi_surface_formats, (size_t)copy * sizeof(VkSurfaceFormatKHR));
    *pSurfaceFormatCount = copy;
    return (copy < WSI_SURFACE_FORMATS_COUNT) ? VK_INCOMPLETE : VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPhysicalDeviceSurfaceFormats2KHR(
        VkPhysicalDevice physicalDevice, const VkPhysicalDeviceSurfaceInfo2KHR *pSurfaceInfo,
        uint32_t *pSurfaceFormatCount, VkSurfaceFormat2KHR *pSurfaceFormats) {
    (void)physicalDevice;
    (void)pSurfaceInfo;
    if (!pSurfaceFormatCount) return VK_ERROR_UNKNOWN;
    if (!pSurfaceFormats) {
        *pSurfaceFormatCount = WSI_SURFACE_FORMATS_COUNT;
        return VK_SUCCESS;
    }
    uint32_t copy = (*pSurfaceFormatCount < WSI_SURFACE_FORMATS_COUNT)
                        ? *pSurfaceFormatCount : WSI_SURFACE_FORMATS_COUNT;
    for (uint32_t i = 0u; i < copy; ++i) {
        pSurfaceFormats[i].surfaceFormat = g_wsi_surface_formats[i];
    }
    *pSurfaceFormatCount = copy;
    return (copy < WSI_SURFACE_FORMATS_COUNT) ? VK_INCOMPLETE : VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPhysicalDeviceSurfacePresentModesKHR(
        VkPhysicalDevice physicalDevice, VkSurfaceKHR surface,
        uint32_t *pPresentModeCount, VkPresentModeKHR *pPresentModes) {
    (void)physicalDevice;
    (void)surface;
    static const VkPresentModeKHR modes[] = {
        VK_PRESENT_MODE_FIFO_KHR,
        VK_PRESENT_MODE_IMMEDIATE_KHR,
    };
    const uint32_t n = 2u;
    if (!pPresentModeCount) return VK_ERROR_UNKNOWN;
    if (!pPresentModes) {
        *pPresentModeCount = n;
        return VK_SUCCESS;
    }
    uint32_t copy = (*pPresentModeCount < n) ? *pPresentModeCount : n;
    memcpy(pPresentModes, modes, (size_t)copy * sizeof(VkPresentModeKHR));
    *pPresentModeCount = copy;
    return (copy < n) ? VK_INCOMPLETE : VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetDeviceGroupPresentCapabilitiesKHR(
        VkDevice device, VkDeviceGroupPresentCapabilitiesKHR *pDeviceGroupPresentCapabilities) {
    (void)device;
    if (!pDeviceGroupPresentCapabilities) return VK_ERROR_UNKNOWN;
    memset(pDeviceGroupPresentCapabilities->presentMask, 0, sizeof(pDeviceGroupPresentCapabilities->presentMask));
    pDeviceGroupPresentCapabilities->presentMask[0] = 1u;
    pDeviceGroupPresentCapabilities->modes = VK_DEVICE_GROUP_PRESENT_MODE_LOCAL_BIT_KHR;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetDeviceGroupSurfacePresentModesKHR(
        VkDevice device, VkSurfaceKHR surface, VkDeviceGroupPresentModeFlagsKHR *pModes) {
    (void)device;
    (void)surface;
    if (pModes) *pModes = VK_DEVICE_GROUP_PRESENT_MODE_LOCAL_BIT_KHR;
    return VK_SUCCESS;
}

/* -------------------------------------------------------------------------
 * VK_KHR_swapchain entrypoints
 * ------------------------------------------------------------------------- */
static void wsi_free_resource_bundle(IcdDevice *dev,
                                     IcdSwapchainImage *images, uint32_t image_count,
                                     WsiWlState *wl, bool *wl_active,
                                     VkCommandPool *cmd_pool, VkCommandBuffer *readback_cb,
                                     VkFence *readback_fence, bool send_vk_destroy) {
    /* Destroy in strict Vulkan valid-usage order when device is healthy and idle:
     * fence -> command buffers -> command pool -> wl_buffer/shm -> staging -> image.
     * When send_vk_destroy is false (device lost or bounded teardown cap expired with
     * GPU work still pending), skip vkDestroyFence/vkFreeCommandBuffers RPCs and only
     * reclaim guest-side Wayland proxies and host heap/mmap storage. */
    if (send_vk_destroy && dev && (!dev->inst || !dev->inst->lost)) {
        if (*readback_fence != VK_NULL_HANDLE) {
            icd_DestroyFence((VkDevice)dev, *readback_fence, NULL);
        }
        if (*readback_cb != VK_NULL_HANDLE && *cmd_pool != VK_NULL_HANDLE) {
            icd_FreeCommandBuffers((VkDevice)dev, *cmd_pool, 1u, readback_cb);
        }
        if (*cmd_pool != VK_NULL_HANDLE) {
            icd_DestroyCommandPool((VkDevice)dev, *cmd_pool, NULL);
        }
    }
    *readback_fence = VK_NULL_HANDLE;
    *readback_cb = VK_NULL_HANDLE;
    *cmd_pool = VK_NULL_HANDLE;
    for (uint32_t i = 0u; i < image_count; ++i) {
        IcdSwapchainImage *im = &images[i];
        if (im->wl_buffer && g_wl.loaded) {
            g_wl.proxy_marshal((struct wl_proxy *)im->wl_buffer, WL_BUFFER_DESTROY_OP);
            g_wl.proxy_destroy((struct wl_proxy *)im->wl_buffer);
            im->wl_buffer = NULL;
        }
        if (im->shm_pixels) {
            if (im->shm_is_mmap) {
                munmap(im->shm_pixels, im->shm_size);
            } else {
                free(im->shm_pixels);
            }
            im->shm_pixels = NULL;
        }
        if (send_vk_destroy && dev && (!dev->inst || !dev->inst->lost)) {
            if (im->staging_buf != VK_NULL_HANDLE) icd_DestroyBuffer((VkDevice)dev, im->staging_buf, NULL);
            if (im->staging_mem != VK_NULL_HANDLE) icd_FreeMemory((VkDevice)dev, im->staging_mem, NULL);
            if (im->image != VK_NULL_HANDLE) icd_DestroyImage((VkDevice)dev, im->image, NULL);
            if (im->image_mem != VK_NULL_HANDLE) icd_FreeMemory((VkDevice)dev, im->image_mem, NULL);
        }
        im->staging_buf = VK_NULL_HANDLE;
        im->staging_mem = VK_NULL_HANDLE;
        im->image = VK_NULL_HANDLE;
        im->image_mem = VK_NULL_HANDLE;
        im->gpu_busy = false;
    }
    if (*wl_active) {
        wsi_wl_state_destroy(wl);
        *wl_active = false;
    }
}

static bool wsi_reap_retired_resources_ex(IcdDevice *dev, bool wait_bounded,
                                          bool force_local_teardown) {
    if (!dev) return false;
    pthread_mutex_lock(&dev->mem_lock);
    IcdRetiredWsi *list = dev->retired_wsi;
    dev->retired_wsi = NULL;
    dev->retired_wsi_count = 0u;
    pthread_mutex_unlock(&dev->mem_lock);
    if (!list) return false;

    IcdRetiredWsi *still_pending = NULL;
    uint32_t pending_count = 0u;
    bool had_unreaped_busy = false;
    uint64_t deadline = wait_bounded ? (wait_now_ns() + wsi_teardown_budget_ns(dev)) : 0u;

    while (list) {
        IcdRetiredWsi *node = list;
        list = node->next;
        node->next = NULL;

        bool dev_lost = (!dev->inst || dev->inst->lost);
        bool signaled = false;
        if (!dev_lost && node->readback_in_flight && node->readback_fence != VK_NULL_HANDLE) {
            uint64_t timeout = 0ull;
            if (wait_bounded) {
                uint64_t now = wait_now_ns();
                uint64_t rem = (now < deadline) ? (deadline - now) : 0ull;
                uint64_t per = wsi_destroy_wait_timeout(dev);
                timeout = rem < per ? rem : per;
            }
            VkResult vr = wait_fences_rpc(dev, 1u, &node->readback_fence, VK_TRUE, timeout);
            if (vr == VK_SUCCESS) {
                node->readback_in_flight = false;
                signaled = true;
            } else if (vr == VK_ERROR_DEVICE_LOST) {
                dev->inst->lost = true;
                dev_lost = true;
            }
        } else if (!node->readback_in_flight) {
            signaled = true;
        }

        if (signaled && !dev_lost) {
            wsi_free_resource_bundle(dev, node->images, node->image_count,
                                     &node->wl, &node->wl_active,
                                     &node->cmd_pool, &node->readback_cb,
                                     &node->readback_fence, true);
            free(node);
        } else if (dev_lost || force_local_teardown) {
            if (!signaled) had_unreaped_busy = true;
            wsi_free_resource_bundle(dev, node->images, node->image_count,
                                     &node->wl, &node->wl_active,
                                     &node->cmd_pool, &node->readback_cb,
                                     &node->readback_fence, false);
            free(node);
        } else {
            had_unreaped_busy = true;
            node->next = still_pending;
            still_pending = node;
            pending_count++;
        }
    }

    if (still_pending) {
        pthread_mutex_lock(&dev->mem_lock);
        IcdRetiredWsi *tail = still_pending;
        while (tail->next) tail = tail->next;
        tail->next = dev->retired_wsi;
        dev->retired_wsi = still_pending;
        dev->retired_wsi_count += pending_count;
        pthread_mutex_unlock(&dev->mem_lock);
    }
    return had_unreaped_busy;
}

static void wsi_reap_retired_resources(IcdDevice *dev, bool wait_bounded) {
    (void)wsi_reap_retired_resources_ex(dev, wait_bounded, false);
}

static bool wsi_teardown_device_retired_wsi(IcdDevice *dev) {
    if (!dev) return false;
    /* Wait briefly for any still-in-flight retired swapchains, then reclaim
     * guest-side memory locally without issuing illegal vkDestroyFence or
     * vkFreeCommandBuffers calls against pending work. Returns true if any
     * retired GPU work was still busy when teardown cap expired. */
    return wsi_reap_retired_resources_ex(dev, true, true);
}

static void wsi_destroy_swapchain_resources(IcdSwapchain *sc) {
    if (!sc) return;
    IcdDevice *dev = sc->dev;
    wsi_emit_perf(sc);
    bool dev_lost = (!dev || !dev->inst || dev->inst->lost);
    bool retain_busy = false;
    if (sc->readback_in_flight && !dev_lost) {
        VkResult wvr = wsi_wait_readback_fence_bounded(sc, wsi_destroy_wait_timeout(dev));
        if (wvr == VK_ERROR_DEVICE_LOST) {
            dev_lost = true;
        } else if (wvr != VK_SUCCESS) {
            retain_busy = true;
            icd_record_first_fail(dev, "wsi_destroy", "fence_busy_retained", 0u, wvr);
        }
    }
    if (retain_busy) {
        /* Never destroy fence, command buffer/pool, staging buffer, image, or
         * mapped shm pixels while GPU work referencing them is still in flight.
         * Defer cleanup to dev->retired_wsi and reap once signaled or torn down. */
        IcdRetiredWsi *node = (IcdRetiredWsi *)calloc(1u, sizeof(*node));
        if (node) {
            memcpy(node->images, sc->images, sizeof(node->images));
            node->image_count = sc->image_count;
            node->wl = sc->wl;
            node->wl_active = sc->wl_active;
            node->cmd_pool = sc->cmd_pool;
            node->readback_cb = sc->readback_cb;
            node->readback_fence = sc->readback_fence;
            node->readback_img_idx = sc->readback_img_idx;
            node->readback_in_flight = sc->readback_in_flight;
            pthread_mutex_lock(&dev->mem_lock);
            node->next = dev->retired_wsi;
            dev->retired_wsi = node;
            dev->retired_wsi_count++;
            pthread_mutex_unlock(&dev->mem_lock);
            memset(sc->images, 0, sizeof(sc->images));
            memset(&sc->wl, 0, sizeof(sc->wl));
            sc->image_count = 0u;
            sc->wl_active = false;
            sc->cmd_pool = VK_NULL_HANDLE;
            sc->readback_cb = VK_NULL_HANDLE;
            sc->readback_fence = VK_NULL_HANDLE;
            sc->readback_in_flight = false;
            return;
        }
        /* OOM while allocating tracking node: leak remote handles intentionally
         * rather than causing GPU UAF with premature vkDestroyFence/vkFreeCommandBuffers. */
        wsi_free_resource_bundle(dev, sc->images, sc->image_count,
                                 &sc->wl, &sc->wl_active,
                                 &sc->cmd_pool, &sc->readback_cb,
                                 &sc->readback_fence, false);
        return;
    }
    wsi_free_resource_bundle(dev, sc->images, sc->image_count,
                             &sc->wl, &sc->wl_active,
                             &sc->cmd_pool, &sc->readback_cb,
                             &sc->readback_fence, !dev_lost);
}

static VkResult wsi_init_readback_buffers(IcdSwapchain *sc) {
    if (!sc) return VK_ERROR_INITIALIZATION_FAILED;
    if (sc->readback_inited) return VK_SUCCESS;
    IcdDevice *dev = sc->dev;
    VkDevice device = (VkDevice)dev;
    uint64_t staging_sz = (uint64_t)sc->width * (uint64_t)sc->height * 4u;
    uint32_t stride = sc->width * 4u;

    if (sc->readback_fence == VK_NULL_HANDLE) {
        VkFenceCreateInfo fci = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
        VkResult vr = icd_CreateFence(device, &fci, NULL, &sc->readback_fence);
        if (vr != VK_SUCCESS) return vr;
    }

    for (uint32_t i = 0u; i < sc->image_count; ++i) {
        IcdSwapchainImage *im = &sc->images[i];
        im->staging_size = staging_sz;
        if (im->staging_buf == VK_NULL_HANDLE) {
            VkBufferCreateInfo bci = {
                .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
                .size = staging_sz,
                .usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
            };
            VkResult vr = icd_CreateBuffer(device, &bci, NULL, &im->staging_buf);
            if (vr != VK_SUCCESS) return vr;

            VkMemoryRequirements bmr;
            icd_GetBufferMemoryRequirements(device, im->staging_buf, &bmr);
            uint32_t buf_mt = wsi_find_mem_type(
                &dev->phys->mem_props, bmr.memoryTypeBits,
                VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT,
                VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
            VkMemoryAllocateInfo bmai = {
                .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
                .allocationSize = (bmr.size >= staging_sz) ? bmr.size : staging_sz,
                .memoryTypeIndex = buf_mt,
            };
            vr = icd_AllocateMemory(device, &bmai, NULL, &im->staging_mem);
            if (vr != VK_SUCCESS) return vr;
            vr = icd_BindBufferMemory(device, im->staging_buf, im->staging_mem, 0u);
            if (vr != VK_SUCCESS) return vr;
        }
        if (!im->shm_pixels) {
            im->shm_size = (size_t)staging_sz;
            if (sc->wl_active && sc->wl.wl_shm && g_wl.loaded) {
                int fd = wsi_create_shm_fd(im->shm_size);
                if (fd < 0) return VK_ERROR_OUT_OF_HOST_MEMORY;
                void *map = mmap(NULL, im->shm_size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
                if (map == MAP_FAILED) {
                    close(fd);
                    return VK_ERROR_OUT_OF_HOST_MEMORY;
                }
                im->shm_pixels = (uint8_t *)map;
                im->shm_is_mmap = true;

                struct wl_proxy *pool = g_wl.proxy_marshal_constructor(
                    (struct wl_proxy *)sc->wl.wl_shm, WL_SHM_CREATE_POOL_OP,
                    g_wl.shm_pool_interface, NULL, (int32_t)fd, (int32_t)im->shm_size);
                close(fd);
                if (!pool) return VK_ERROR_SURFACE_LOST_KHR;
                struct wl_proxy *wbuf = g_wl.proxy_marshal_constructor(
                    pool, WL_SHM_POOL_CREATE_BUFFER_OP,
                    g_wl.buffer_interface, NULL,
                    (int32_t)0, (int32_t)sc->width, (int32_t)sc->height, (int32_t)stride,
                    sc->wl_shm_format);
                g_wl.proxy_marshal(pool, WL_SHM_POOL_DESTROY_OP);
                g_wl.proxy_destroy(pool);
                if (!wbuf) return VK_ERROR_SURFACE_LOST_KHR;
                if (g_wl.proxy_add_listener(wbuf, (void (**)(void))&g_wsi_buffer_listener, im) < 0) {
                    g_wl.proxy_marshal(wbuf, WL_BUFFER_DESTROY_OP);
                    g_wl.proxy_destroy(wbuf);
                    return VK_ERROR_SURFACE_LOST_KHR;
                }
                im->wl_buffer = (struct wl_buffer *)wbuf;
            } else {
                im->shm_pixels = (uint8_t *)calloc(1u, im->shm_size);
                if (!im->shm_pixels) return VK_ERROR_OUT_OF_HOST_MEMORY;
                im->shm_is_mmap = false;
            }
        }
        if (sc->wl_active && !im->wl_buffer) return VK_ERROR_SURFACE_LOST_KHR;
    }
    sc->readback_inited = true;
    return VK_SUCCESS;
}

static VkResult wsi_comp_surface_ctrl(IcdSwapchain *sc, uint32_t ctrl_op) {
    RemBuf req;
    rb_init(&req, 96u);
    rb_u64(&req, sc->dev->remote_id);
    rb_u64(&req, sc->surface_id);
    rb_u32(&req, ctrl_op);
    rb_u32(&req, sc->width);
    rb_u32(&req, sc->height);
    rb_u32(&req, (uint32_t)sc->format);
    rb_i32(&req, 1); /* z_order */
    rb_i32(&req, 0); rb_i32(&req, 0); rb_i32(&req, (int32_t)sc->width); rb_i32(&req, (int32_t)sc->height);
    rb_i32(&req, 0); rb_i32(&req, 0); rb_i32(&req, 0); rb_i32(&req, 0); /* auto-fit dst */
    rb_u32(&req, 0u);    /* transform */
#ifdef ORCHESTELLA_QA_WINDOW
    /* Never draw a detached window at auto-fit coordinates. Only an active
     * LAYERS scene can override its invisible per-buffer default. */
    rb_u32(&req, 0u);
#else
    rb_u32(&req, 1000u); /* alpha_milli */
#endif
    RemBuf resp;
    rb_init(&resp, 16u);
    VkResult vr = icd_dev_rpc(sc->dev, OP_COMPOSITOR_SURFACE_CTRL, 0u, &req, &resp, NULL);
    rb_free(&req);
    rb_free(&resp);
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateSwapchainKHR(
        VkDevice device, const VkSwapchainCreateInfoKHR *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkSwapchainKHR *pSwapchain) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev || !pCreateInfo || !pSwapchain) return VK_ERROR_INITIALIZATION_FAILED;
    if (dev->inst->lost) return VK_ERROR_DEVICE_LOST;
    wsi_reap_retired_resources(dev, false);

    /* Only formats whose readback layout fits the 4-byte wl_shm stride
     * are safe here. Kopper may request a packed ten-bit EGL visual. */
    VkFormat fmt = pCreateInfo->imageFormat;
    if (!wsi_packed_ten(fmt) && fmt != VK_FORMAT_B8G8R8A8_UNORM &&
        fmt != VK_FORMAT_B8G8R8A8_SRGB && fmt != VK_FORMAT_R8G8B8A8_UNORM &&
        fmt != VK_FORMAT_R8G8B8A8_SRGB) return VK_ERROR_FORMAT_NOT_SUPPORTED;

    uint32_t width = pCreateInfo->imageExtent.width;
    uint32_t height = pCreateInfo->imageExtent.height;
    if (width == 0u || height == 0u || width > 8192u || height > 8192u) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }

    if (pCreateInfo->oldSwapchain != VK_NULL_HANDLE) {
        atomic_fetch_add(&dev->perf_resize_rebuilds, 1u);
    }
    uint32_t img_count = pCreateInfo->minImageCount;
    if (img_count < 2u) img_count = 2u;
    if (img_count > ICD_SWAPCHAIN_MAX_IMGS) img_count = ICD_SWAPCHAIN_MAX_IMGS;

    IcdSwapchain *sc = (IcdSwapchain *)calloc(1u, sizeof(IcdSwapchain));
    if (!sc) return VK_ERROR_OUT_OF_HOST_MEMORY;
    sc->dev = dev;
    wsi_perf_reset_window(sc);
    /* Khronos Loader ICD interface v3+ allocates VkIcdSurfaceWayland directly and never calls
     * icd_CreateWaylandSurfaceKHR. Read VkIcdSurfaceBase->platform and bind wl_shm on our own
     * private wl_event_queue directly from the Loader-owned VkIcdSurfaceWayland struct. */
    if (pCreateInfo->surface != VK_NULL_HANDLE) {
        const VkIcdSurfaceBase *base = (const VkIcdSurfaceBase *)(uintptr_t)pCreateInfo->surface;
        if (base->platform == VK_ICD_WSI_PLATFORM_WAYLAND) {
            const VkIcdSurfaceWayland *wls = (const VkIcdSurfaceWayland *)base;
            if (!wsi_wl_state_init(&sc->wl, wls->display, wls->surface)) {
                /* A headless copy can never satisfy Winit's wl_surface.frame. */
                if (dev->trace_wayland) fprintf(stderr, "[uml-vk] wayland=failed\n");
                free(sc);
                return VK_ERROR_SURFACE_LOST_KHR;
            }
            sc->wl_active = true;
        }
    }
    sc->width = width;
    sc->height = height;
    sc->format = pCreateInfo->imageFormat;
    sc->needs_rb_swap = (sc->format == VK_FORMAT_R8G8B8A8_UNORM ||
                         sc->format == VK_FORMAT_R8G8B8A8_SRGB);
    bool want_opaque = (pCreateInfo->compositeAlpha == VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR)
                       || (pCreateInfo->compositeAlpha == VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR);
    sc->force_opaque_alpha = want_opaque;
    if (want_opaque) {
        sc->wl_shm_format = (sc->wl_active && sc->wl.has_xrgb8888)
                                ? WL_SHM_FORMAT_XRGB8888 : WL_SHM_FORMAT_ARGB8888;
    } else {
        sc->wl_shm_format = (sc->wl_active && sc->wl.has_argb8888)
                                ? WL_SHM_FORMAT_ARGB8888 : WL_SHM_FORMAT_XRGB8888;
    }
    sc->image_count = img_count;
    sc->cmd_pool_qf = dev->primary_qf;
    for (uint32_t s = 0u; s < VKREM_COMP_SLOTS_PER_SURFACE; ++s) {
        sc->comp_slot_to_img[s] = UINT32_MAX;
    }
    pthread_mutex_init(&sc->lock, NULL);

    sc->comp_present = dev->host_composite_enabled && !wsi_packed_ten(sc->format) &&
                       (pCreateInfo->imageArrayLayers == 1u) &&
                       width <= VKREM_COMP_MAX_EDGE && height <= VKREM_COMP_MAX_EDGE;
#ifdef ORCHESTELLA_QA_WINDOW
    sc->window.fd = qa_window_fd();
    sc->comp_present = sc->comp_present && sc->wl_active && want_opaque && sc->window.fd >= 0;
#endif
    if (sc->comp_present) {
        sc->surface_id = wsi_next_surface_id();
        sc->comp_frame_flags = want_opaque ? VKREM_COMP_FRAME_FLAG_OPAQUE : VKREM_COMP_FRAME_FLAG_PREMULT;
    }

    uint64_t staging_sz = (uint64_t)width * (uint64_t)height * 4u;
    VkResult vr = VK_SUCCESS;

    for (uint32_t i = 0u; i < img_count; ++i) {
        IcdSwapchainImage *im = &sc->images[i];
        im->staging_size = staging_sz;

        /* 1. Host VkImage (+ TRANSFER_SRC_BIT for host composite or readback) */
        VkImageCreateInfo ici = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
            .imageType = VK_IMAGE_TYPE_2D,
            .format = pCreateInfo->imageFormat,
            .extent = { width, height, 1u },
            .mipLevels = 1u,
            .arrayLayers = pCreateInfo->imageArrayLayers ? pCreateInfo->imageArrayLayers : 1u,
            .samples = VK_SAMPLE_COUNT_1_BIT,
            .tiling = VK_IMAGE_TILING_OPTIMAL,
            .usage = pCreateInfo->imageUsage | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
            .sharingMode = pCreateInfo->imageSharingMode,
            .queueFamilyIndexCount = pCreateInfo->queueFamilyIndexCount,
            .pQueueFamilyIndices = pCreateInfo->pQueueFamilyIndices,
            .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        };
        vr = icd_CreateImage(device, &ici, NULL, &im->image);
        if (vr != VK_SUCCESS) goto fail;

        VkMemoryRequirements imr;
        icd_GetImageMemoryRequirements(device, im->image, &imr);
        uint32_t img_mt = wsi_find_mem_type(
            &dev->phys->mem_props, imr.memoryTypeBits, 0u, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        VkMemoryAllocateInfo imai = {
            .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
            .allocationSize = imr.size ? imr.size : staging_sz,
            .memoryTypeIndex = img_mt,
        };
        vr = icd_AllocateMemory(device, &imai, NULL, &im->image_mem);
        if (vr != VK_SUCCESS) goto fail;
        vr = icd_BindImageMemory(device, im->image, im->image_mem, 0u);
        if (vr != VK_SUCCESS) goto fail;
    }

    if (sc->comp_present) {
        if (wsi_comp_surface_ctrl(sc, VKREM_COMP_CTRL_CREATE) != VK_SUCCESS) {
            sc->comp_present = false;
            sc->surface_id = 0u;
        }
    }
    if (!sc->comp_present) {
        vr = wsi_init_readback_buffers(sc);
        if (vr != VK_SUCCESS) goto fail;
    }

    if (g_icd_debug) {
        fprintf(stderr, "[orchestella-vk-icd] CreateSwapchain %ux%u fmt=%u imgs=%u comp=%d wl_active=%d shm_fmt=%u\n",
                width, height, (unsigned)sc->format, img_count, (int)sc->comp_present,
                (int)sc->wl_active, sc->wl_shm_format);
    }
    if (dev->trace_wayland)
        fprintf(stderr, "[uml-vk] swapchain=%s\n",
                sc->comp_present ? "overlay" : sc->wl_active ? "wayland" : "headless");
    *pSwapchain = (VkSwapchainKHR)(uintptr_t)sc;
    return VK_SUCCESS;

fail:
    wsi_destroy_swapchain_resources(sc);
    pthread_mutex_destroy(&sc->lock);
    free(sc);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroySwapchainKHR(
        VkDevice device, VkSwapchainKHR swapchain, const VkAllocationCallbacks *pAllocator) {
    (void)device;
    (void)pAllocator;
    if (swapchain == VK_NULL_HANDLE) return;
    IcdSwapchain *sc = (IcdSwapchain *)(uintptr_t)swapchain;
    if (sc->surface_id != 0u && sc->dev && !sc->dev->inst->lost) {
        (void)wsi_comp_surface_ctrl(sc, VKREM_COMP_CTRL_DESTROY);
    }
    IcdDevice *dev = sc->dev;
    wsi_destroy_swapchain_resources(sc);
    wsi_reap_retired_resources(dev, false);
    pthread_mutex_destroy(&sc->lock);
    free(sc);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetSwapchainImagesKHR(
        VkDevice device, VkSwapchainKHR swapchain,
        uint32_t *pSwapchainImageCount, VkImage *pSwapchainImages) {
    (void)device;
    IcdSwapchain *sc = (IcdSwapchain *)(uintptr_t)swapchain;
    if (!sc || !pSwapchainImageCount) return VK_ERROR_UNKNOWN;
    if (!pSwapchainImages) {
        *pSwapchainImageCount = sc->image_count;
        return VK_SUCCESS;
    }
    uint32_t copy = (*pSwapchainImageCount < sc->image_count) ? *pSwapchainImageCount : sc->image_count;
    for (uint32_t i = 0u; i < copy; ++i) {
        pSwapchainImages[i] = sc->images[i].image;
    }
    *pSwapchainImageCount = copy;
    return (copy < sc->image_count) ? VK_INCOMPLETE : VK_SUCCESS;
}

static void wsi_comp_release_slot_locked(IcdSwapchain *sc, uint32_t slot_idx) {
    if (!sc || slot_idx >= VKREM_COMP_SLOTS_PER_SURFACE) return;
    sc->comp_slot_busy_mask &= ~(1u << slot_idx);
    uint32_t mapped_img = sc->comp_slot_to_img[slot_idx];
    sc->comp_slot_to_img[slot_idx] = UINT32_MAX;
    if (mapped_img < sc->image_count) {
        if (sc->comp_img_inflight[mapped_img] > 0u) {
            sc->comp_img_inflight[mapped_img]--;
        }
        if (sc->comp_img_inflight[mapped_img] == 0u) {
            sc->comp_busy_mask &= ~(1u << (mapped_img & 31u));
        }
    }
}

static void wsi_comp_apply_retired_mask_locked(IcdSwapchain *sc, uint32_t retired_mask) {
    if (!sc || retired_mask == 0u) return;
    for (uint32_t s = 0u; s < VKREM_COMP_SLOTS_PER_SURFACE; ++s) {
        if ((retired_mask & (1u << s)) != 0u) {
            wsi_comp_release_slot_locked(sc, s);
        }
    }
}

static void wsi_comp_bind_slot_locked(IcdSwapchain *sc, uint32_t slot_idx, uint32_t img_idx) {
    if (!sc || slot_idx >= VKREM_COMP_SLOTS_PER_SURFACE || img_idx >= sc->image_count) return;
    /* Host reused slot_idx -> any previous image occupying this AHB slot has been retired. */
    wsi_comp_release_slot_locked(sc, slot_idx);
    sc->comp_slot_to_img[slot_idx] = img_idx;
    sc->comp_slot_busy_mask |= (1u << slot_idx);
    sc->comp_img_inflight[img_idx]++;
    sc->comp_busy_mask |= (1u << (img_idx & 31u));
}

/* Read from the shared display without dispatching Winit's callbacks.
 * Every successful prepare must be paired with either read or cancel. */
static VkResult wsi_poll_display(WsiWlState *ws, uint64_t remaining) {
    struct pollfd pfd = {.fd = g_wl.display_get_fd(ws->display), .events = POLLIN};
    if (pfd.fd < 0) return VK_ERROR_SURFACE_LOST_KHR;
    if (g_wl.prepare_read_queue(ws->display, ws->wl_queue) < 0)
        return errno == EAGAIN ? VK_SUCCESS : VK_ERROR_SURFACE_LOST_KHR;
    if (g_wl.display_flush(ws->display) < 0) {
        if (errno != EAGAIN) {
            g_wl.cancel_read(ws->display);
            return VK_ERROR_SURFACE_LOST_KHR;
        }
        pfd.events |= POLLOUT;
    }
    struct timespec delay = {.tv_sec = (time_t)(remaining / 1000000000ull),
                             .tv_nsec = (long)(remaining % 1000000000ull)};
    int ready = ppoll(&pfd, 1, remaining == UINT64_MAX ? NULL : &delay, NULL);
    if (ready > 0 && (pfd.revents & POLLIN) && !(pfd.revents & (POLLERR | POLLHUP | POLLNVAL)))
        return g_wl.read_events(ws->display) < 0 ? VK_ERROR_SURFACE_LOST_KHR : VK_SUCCESS;
    int err = errno;
    g_wl.cancel_read(ws->display);
    if ((ready < 0 && err != EINTR) || (pfd.revents & (POLLERR | POLLHUP | POLLNVAL)))
        return VK_ERROR_SURFACE_LOST_KHR;
    return ready == 0 ? VK_TIMEOUT : VK_SUCCESS;
}

static VkResult wsi_choose_image_locked(IcdSwapchain *sc, uint64_t timeout, uint32_t *chosen) {
    uint64_t start = wait_now_ns();
    bool polled = false;
#ifdef ORCHESTELLA_QA_WINDOW
    /* Keep configure events moving even while presenting through AHB. */
    if (sc->wl_active && wsi_poll_display(&sc->wl, 0) < 0) return VK_ERROR_SURFACE_LOST_KHR;
#endif
    for (;;) {
        if (sc->wl_active && g_wl.display_dispatch_queue_pending(sc->wl.display, sc->wl.wl_queue) < 0)
            return VK_ERROR_SURFACE_LOST_KHR;
        *chosen = UINT32_MAX;
        bool awaiting_release = false;
        for (uint32_t k = 0u; k < sc->image_count; ++k) {
            uint32_t idx = (sc->next_acquire_idx + k) % sc->image_count;
            if (sc->images[idx].wl_busy) {
                awaiting_release = true;
                continue;
            }
            if (sc->images[idx].acquired || sc->images[idx].gpu_busy) continue;
            /* AHB retirements arrive on the next present. Prefer a retired
             * slot, but never repurpose an attached wl_shm buffer for it. */
            if (*chosen == UINT32_MAX) *chosen = idx;
            if (!sc->comp_present || !(sc->comp_busy_mask & (1u << idx))) {
                *chosen = idx;
                break;
            }
        }
        if (*chosen != UINT32_MAX) return VK_SUCCESS;
        if (timeout == 0 && polled) return VK_NOT_READY;
        if (!awaiting_release) {
            /* All images are still held by the application. No Wayland
             * event can release them under the swapchain lock. */
            if (timeout == UINT64_MAX) return VK_ERROR_UNKNOWN;
            return timeout ? VK_TIMEOUT : VK_NOT_READY;
        }
        uint64_t remaining = timeout;
        if (timeout && timeout != UINT64_MAX) {
            uint64_t elapsed = wait_now_ns() - start;
            if (elapsed >= timeout) return VK_TIMEOUT;
            remaining -= elapsed;
        }
        VkResult vr = wsi_poll_display(&sc->wl, remaining);
        if (vr == VK_TIMEOUT && !timeout) return VK_NOT_READY;
        if (vr != VK_SUCCESS) return vr;
        polled = true;
    }
}

static VkResult wsi_signal_acquire(IcdSwapchain *sc, VkSemaphore semaphore, VkFence fence) {
    IcdDevice *dev = sc->dev;
    bool use_coalesce = sc->comp_present && dev->batch_rpc_enabled &&
                        semaphore != VK_NULL_HANDLE && fence == VK_NULL_HANDLE;

    if (use_coalesce) {
        IcdQueue *q = wsi_get_device_queue(dev);
        if (!q) return VK_ERROR_DEVICE_LOST;
        pthread_mutex_lock(&dev->batch_lock);
        if (dev->pending_acq_sem != 0u) {
            VkResult pvr = dev_append_pending_acq_sem_locked(dev);
            if (pvr != VK_SUCCESS) {
                pthread_mutex_unlock(&dev->batch_lock);
                return pvr;
            }
        }
        dev->pending_acq_sem = (uint64_t)semaphore;
        dev->pending_acq_queue_id = q->remote_id;
        pthread_mutex_unlock(&dev->batch_lock);
        return VK_SUCCESS;
    }

    /* The Wayland client may immediately submit a wait from another thread.
     * Publish the index only after the host accepts the empty signal. */
    if (semaphore != VK_NULL_HANDLE || fence != VK_NULL_HANDLE) {
        IcdQueue *q = wsi_get_device_queue(dev);
        if (!q) return VK_ERROR_DEVICE_LOST;
        VkSubmitInfo si = {
            .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
            .signalSemaphoreCount = (semaphore != VK_NULL_HANDLE) ? 1u : 0u,
            .pSignalSemaphores = (semaphore != VK_NULL_HANDLE) ? &semaphore : NULL,
        };
        return queue_submit_rpc_kind(q, semaphore ? 1u : 0u, semaphore ? &si : NULL, fence, true, 4u);
    }
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_AcquireNextImageKHR(
        VkDevice device, VkSwapchainKHR swapchain, uint64_t timeout,
        VkSemaphore semaphore, VkFence fence, uint32_t *pImageIndex) {
    IcdDevice *dev = (IcdDevice *)device;
    IcdSwapchain *sc = (IcdSwapchain *)(uintptr_t)swapchain;
    if (!dev || !sc || sc->dev != dev || !pImageIndex) return VK_ERROR_UNKNOWN;
    if (dev->inst->lost) return VK_ERROR_DEVICE_LOST;

    pthread_mutex_lock(&sc->lock);
    uint32_t chosen;
    VkResult vr = wsi_choose_image_locked(sc, timeout, &chosen);
    if (vr == VK_SUCCESS) vr = wsi_signal_acquire(sc, semaphore, fence);
    if (vr == VK_SUCCESS) {
        sc->images[chosen].acquired = true;
        sc->next_acquire_idx = (chosen + 1u) % sc->image_count;
        *pImageIndex = chosen;
    }
    pthread_mutex_unlock(&sc->lock);
    if (vr == VK_ERROR_SURFACE_LOST_KHR && dev->trace_wayland)
        fprintf(stderr, "[uml-vk] wayland=failed\n");
    return vr;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_AcquireNextImage2KHR(
        VkDevice device, const VkAcquireNextImageInfoKHR *pAcquireInfo, uint32_t *pImageIndex) {
    if (!pAcquireInfo) return VK_ERROR_UNKNOWN;
    return icd_AcquireNextImageKHR(
        device, pAcquireInfo->swapchain, pAcquireInfo->timeout,
        pAcquireInfo->semaphore, pAcquireInfo->fence, pImageIndex);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_QueuePresentKHR(
        VkQueue queue, const VkPresentInfoKHR *pPresentInfo) {
    IcdQueue *q = (IcdQueue *)queue;
    if (!q || !q->dev || !pPresentInfo) return VK_ERROR_UNKNOWN;
    IcdDevice *dev = q->dev;
    if (dev->inst->lost) return VK_ERROR_DEVICE_LOST;
    if (pPresentInfo->swapchainCount == 0u) return VK_SUCCESS;
    wsi_reap_retired_resources(dev, false);
    if (pPresentInfo->waitSemaphoreCount > VKREM_MAX_SEMAPHORES ||
        (pPresentInfo->waitSemaphoreCount && !pPresentInfo->pWaitSemaphores) ||
        !pPresentInfo->pSwapchains || !pPresentInfo->pImageIndices) {
        return VK_ERROR_UNKNOWN;
    }

    VkResult overall = VK_SUCCESS;
    for (uint32_t i = 0u; i < pPresentInfo->swapchainCount; ++i) {
        IcdSwapchain *sc = (IcdSwapchain *)(uintptr_t)pPresentInfo->pSwapchains[i];
        uint32_t img_idx = pPresentInfo->pImageIndices[i];
        if (!sc || img_idx >= sc->image_count) {
            if (pPresentInfo->pResults) pPresentInfo->pResults[i] = VK_ERROR_OUT_OF_DATE_KHR;
            overall = VK_ERROR_OUT_OF_DATE_KHR;
            continue;
        }

        uint64_t present_start_ns = wait_now_ns();
        pthread_mutex_lock(&sc->lock);
        IcdSwapchainImage *im = &sc->images[img_idx];
        if (!im->acquired || im->wl_busy || im->gpu_busy) {
            pthread_mutex_unlock(&sc->lock);
            if (pPresentInfo->pResults) pPresentInfo->pResults[i] = VK_ERROR_OUT_OF_DATE_KHR;
            overall = VK_ERROR_OUT_OF_DATE_KHR;
            continue;
        }
        uint32_t wcnt = (i == 0u) ? pPresentInfo->waitSemaphoreCount : 0u;
        if (wcnt > VKREM_MAX_SEMAPHORES) wcnt = VKREM_MAX_SEMAPHORES;

        bool direct = sc->comp_present && sc->surface_id != 0u;
#ifdef ORCHESTELLA_QA_WINDOW
        /* Real SHM commits map the ordinary application's actual wl_surface.
         * Only promote after its active fullscreen configure was acknowledged.
         * Retire the host surface on pause. Never re-show cached pixels or
         * carry busy slots into a new grant, even for the same VkSwapchain. */
        if (direct && !qa_window_allowed(&sc->window, sc->surface_id)) {
            direct = false;
            if (sc->window.refresh || sc->window.failed) {
                VkResult retired = wsi_comp_surface_ctrl(sc, VKREM_COMP_CTRL_DESTROY);
                for (uint32_t slot = 0u; slot < VKREM_COMP_SLOTS_PER_SURFACE; ++slot)
                    wsi_comp_release_slot_locked(sc, slot);
                sc->comp_consecutive_not_ready = 0;
                sc->window.offered = false;
                sc->surface_id = wsi_next_surface_id();
                if (retired != VK_SUCCESS || sc->window.failed ||
                    wsi_comp_surface_ctrl(sc, VKREM_COMP_CTRL_CREATE) != VK_SUCCESS) {
                    sc->comp_present = false;
                    sc->surface_id = 0u;
                }
            }
        }
#endif
        if (direct) {
            VkResult cvr = VK_SUCCESS;
            uint32_t comp_rflags = 0u;
            uint32_t retired_mask = 0u;
            RemBuf cresp;
            rb_init(&cresp, 16u);
            for (uint32_t attempt = 0u; attempt <= ICD_COMP_NOT_READY_MAX_RETRIES; ++attempt) {
                RemBuf creq;
                rb_init(&creq, 64u + (size_t)wcnt * 8u);
                rb_u64(&creq, dev->remote_id);
                rb_u64(&creq, q->remote_id);
                rb_u64(&creq, sc->surface_id);
                rb_u64(&creq, (uint64_t)im->image);
                rb_u32(&creq, sc->comp_frame_flags);
                rb_u32(&creq, wcnt);
                for (uint32_t w = 0u; w < wcnt; ++w) {
                    rb_u64(&creq, (uint64_t)pPresentInfo->pWaitSemaphores[w]);
                }
                rb_reset(&cresp);
                comp_rflags = 0u;
                retired_mask = 0u;
                cvr = dev_batch_flush_and_call(dev, OP_QUEUE_PRESENT_COMPOSITE, 0u,
                                               &creq, &cresp, &comp_rflags, &retired_mask);
                rb_free(&creq);
                if ((comp_rflags & VKREM_RESP_FLAG_SEMAPHORES_CONSUMED) != 0u) {
                    /* Host already submitted vkQueueSubmit consuming binary wait semaphores;
                     * never re-wait on them during retry or readback fallback. */
                    im->acquired = false;
                    wcnt = 0u;
                }
                if (cvr == VK_SUCCESS) {
                    im->acquired = false;
                    uint32_t host_slot = img_idx % VKREM_COMP_SLOTS_PER_SURFACE;
                    if (cresp.len >= 4u) {
                        RemReader crr;
                        rr_init(&crr, cresp.data, cresp.len);
                        uint32_t decoded = rr_u32(&crr);
                        if (!crr.err && decoded < VKREM_COMP_SLOTS_PER_SURFACE) {
                            host_slot = decoded;
                        }
                    }
                    wsi_comp_bind_slot_locked(sc, host_slot, img_idx);
                    wsi_comp_apply_retired_mask_locked(sc, retired_mask);
                    sc->comp_consecutive_not_ready = 0u;
                    sc->comp_direct_frames++;
                    break;
                }
                wsi_comp_apply_retired_mask_locked(sc, retired_mask);
                if (cvr != VK_NOT_READY || attempt == ICD_COMP_NOT_READY_MAX_RETRIES) {
                    break;
                }
                /* Transient host AHB ring backpressure: bounded backoff before retry. */
                struct timespec backoff = {
                    .tv_sec = 0,
                    .tv_nsec = (long)((attempt + 1u) * 2000000L),
                };
                (void)nanosleep(&backoff, NULL);
            }
            rb_free(&cresp);
            if (cvr == VK_SUCCESS) {
#ifdef ORCHESTELLA_QA_WINDOW
                /* Deliver pending Wayland state and frame requests even while
                 * the pixel data travels exclusively through the host. */
                g_wl.proxy_marshal((struct wl_proxy *)sc->wl.surface, WL_SURFACE_COMMIT_OP);
                if (g_wl.display_flush(sc->wl.display) < 0 && errno != EAGAIN)
                    cvr = VK_ERROR_SURFACE_LOST_KHR;
#endif
                wsi_record_frame_perf(sc, NULL, present_start_ns, true);
                pthread_mutex_unlock(&sc->lock);
                if (pPresentInfo->pResults) pPresentInfo->pResults[i] = cvr;
                if (overall == VK_SUCCESS) overall = cvr;
                continue;
            }
            if (cvr == VK_ERROR_FEATURE_NOT_PRESENT) {
                sc->comp_present = false;
                if (sc->surface_id != 0u && !dev->inst->lost) {
                    (void)wsi_comp_surface_ctrl(sc, VKREM_COMP_CTRL_DESTROY);
                    sc->surface_id = 0u;
                }
                VkResult fvr = wsi_init_readback_buffers(sc);
                if (fvr != VK_SUCCESS) {
                    pthread_mutex_unlock(&sc->lock);
                    if (pPresentInfo->pResults) pPresentInfo->pResults[i] = fvr;
                    if (overall == VK_SUCCESS) overall = fvr;
                    continue;
                }
            } else if (cvr == VK_NOT_READY) {
                sc->comp_consecutive_not_ready++;
                if (sc->comp_consecutive_not_ready >= ICD_COMP_SUSTAINED_NOT_READY_LIMIT) {
                    /* Sustained unrecoverable backpressure across multiple frames: downgrade
                     * and tear down the host composite layer so it cannot freeze over wl_shm. */
                    sc->comp_present = false;
                    if (sc->surface_id != 0u && !dev->inst->lost) {
                        (void)wsi_comp_surface_ctrl(sc, VKREM_COMP_CTRL_DESTROY);
                        sc->surface_id = 0u;
                    }
                }
                VkResult fvr = wsi_init_readback_buffers(sc);
                if (fvr != VK_SUCCESS) {
                    pthread_mutex_unlock(&sc->lock);
                    if (pPresentInfo->pResults) pPresentInfo->pResults[i] = fvr;
                    if (overall == VK_SUCCESS) overall = fvr;
                    continue;
                }
            } else {
                pthread_mutex_unlock(&sc->lock);
                if (pPresentInfo->pResults) pPresentInfo->pResults[i] = cvr;
                if (overall == VK_SUCCESS) overall = cvr;
                continue;
            }
        }

        if (!sc->readback_inited) {
            VkResult fvr = wsi_init_readback_buffers(sc);
            if (fvr != VK_SUCCESS) {
                pthread_mutex_unlock(&sc->lock);
                if (pPresentInfo->pResults) pPresentInfo->pResults[i] = fvr;
                if (overall == VK_SUCCESS) overall = fvr;
                continue;
            }
        }
        sc->comp_readback_frames++;
        VkResult vr = wsi_ensure_readback_cmd(sc, q->qf);
        if (vr == VK_SUCCESS) {
            vr = icd_ResetCommandBuffer(sc->readback_cb, 0u);
        }
        if (vr == VK_SUCCESS) {
            VkCommandBufferBeginInfo bi = {
                .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
                .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
            };
            vr = icd_BeginCommandBuffer(sc->readback_cb, &bi);
        }
        if (vr == VK_SUCCESS) {
            /* Barrier 1: PRESENT_SRC_KHR (sanitized to TRANSFER_SRC_OPTIMAL) -> TRANSFER_SRC_OPTIMAL */
            VkImageMemoryBarrier imb = {
                .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
                .srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT,
                .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT,
                .oldLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                .newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                .image = im->image,
                .subresourceRange = {
                    .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT,
                    .baseMipLevel = 0u, .levelCount = 1u,
                    .baseArrayLayer = 0u, .layerCount = 1u,
                },
            };
            icd_CmdPipelineBarrier(sc->readback_cb,
                                   VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                                   VK_PIPELINE_STAGE_TRANSFER_BIT,
                                   0u, 0u, NULL, 0u, NULL, 1u, &imb);

            VkBufferImageCopy region = {
                .bufferOffset = 0u,
                .bufferRowLength = 0u,
                .bufferImageHeight = 0u,
                .imageSubresource = {
                    .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT,
                    .mipLevel = 0u, .baseArrayLayer = 0u, .layerCount = 1u,
                },
                .imageOffset = { 0, 0, 0 },
                .imageExtent = { sc->width, sc->height, 1u },
            };
            icd_CmdCopyImageToBuffer(sc->readback_cb, im->image,
                                     VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                                     im->staging_buf, 1u, &region);

            /* Barrier 2: ensure staging buffer transfer writes are visible to Host CPU read
             * and keep image in PRESENT_SRC_KHR (sanitized to TRANSFER_SRC_OPTIMAL) */
            VkBufferMemoryBarrier bmb = {
                .sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER,
                .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
                .dstAccessMask = VK_ACCESS_HOST_READ_BIT,
                .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                .buffer = im->staging_buf,
                .offset = 0u,
                .size = VK_WHOLE_SIZE,
            };
            icd_CmdPipelineBarrier(sc->readback_cb,
                                   VK_PIPELINE_STAGE_TRANSFER_BIT,
                                   VK_PIPELINE_STAGE_HOST_BIT,
                                   0u, 0u, NULL, 1u, &bmb, 0u, NULL);

            vr = icd_EndCommandBuffer(sc->readback_cb);
        }

        if (vr == VK_SUCCESS) {
            vr = icd_ResetFences((VkDevice)dev, 1u, &sc->readback_fence);
        }
        uint64_t t_submit_start = wait_now_ns();
        uint64_t t_submit_done = t_submit_start;
        uint64_t t_fence_done = t_submit_start;
        uint64_t t_read_done = t_submit_start;
        uint64_t t_wl_done = t_submit_start;
        if (vr == VK_SUCCESS) {
            VkPipelineStageFlags wstages[VKREM_MAX_SEMAPHORES];
            for (uint32_t w = 0u; w < wcnt; ++w) {
                wstages[w] = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
            }
            VkSubmitInfo si = {
                .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
                .waitSemaphoreCount = wcnt,
                .pWaitSemaphores = wcnt ? pPresentInfo->pWaitSemaphores : NULL,
                .pWaitDstStageMask = wcnt ? wstages : NULL,
                .commandBufferCount = 1u,
                .pCommandBuffers = &sc->readback_cb,
            };
            /* Acknowledge the copy under the batch lock. Otherwise another
             * thread could flush a failed submit and leave us waiting on
             * an unsignaled fence. A rejected enqueue keeps the acquisition. */
            vr = queue_submit_rpc_kind(q, 1u, &si, sc->readback_fence, true, 3u);
            t_submit_done = wait_now_ns();
        }
        if (vr == VK_SUCCESS) {
            sc->readback_in_flight = true;
            sc->readback_img_idx = img_idx;
            im->gpu_busy = true;
            im->acquired = false;
            /* Bounded wait (10s default, testable) so a real GPU hang returns cleanly
             * instead of deadlocking forever, keeping gpu_busy & readback_in_flight set. */
            vr = wsi_wait_readback_fence_bounded(sc, wsi_present_wait_timeout(dev));
            t_fence_done = wait_now_ns();
        }
        if (vr == VK_SUCCESS && im->shm_pixels) {
            vr = mem_read_into_dst(dev, (uint64_t)im->staging_mem, 0u, im->staging_size, im->shm_pixels);
        }
        if (vr == VK_SUCCESS && im->shm_pixels) {
            if (wsi_packed_ten(sc->format)) {
                wsi_unpack_ten(im->shm_pixels, (size_t)sc->width * sc->height,
                               sc->format, sc->force_opaque_alpha);
            } else if (sc->needs_rb_swap) {
                wsi_swap_rb_inplace(im->shm_pixels, sc->width, sc->height, sc->force_opaque_alpha);
            } else if (sc->force_opaque_alpha && sc->wl_shm_format == WL_SHM_FORMAT_ARGB8888) {
                wsi_force_opaque_inplace(im->shm_pixels, sc->width, sc->height);
            }
        }
        t_read_done = wait_now_ns();
        if (vr == VK_SUCCESS && im->wl_buffer && sc->wl_active && sc->wl.surface && g_wl.loaded) {
            im->wl_busy = true;
            struct wl_proxy *ws = (struct wl_proxy *)sc->wl.surface;
            g_wl.proxy_marshal(ws, WL_SURFACE_ATTACH_OP, im->wl_buffer, (int32_t)0, (int32_t)0);
            if (g_wl.proxy_get_version(ws) >= 4u) {
                g_wl.proxy_marshal(ws, WL_SURFACE_DAMAGE_BUFFER_OP,
                                   (int32_t)0, (int32_t)0, (int32_t)sc->width, (int32_t)sc->height);
            } else {
                g_wl.proxy_marshal(ws, WL_SURFACE_DAMAGE_OP,
                                   (int32_t)0, (int32_t)0, (int32_t)sc->width, (int32_t)sc->height);
            }
            g_wl.proxy_marshal(ws, WL_SURFACE_COMMIT_OP);
            if (dev->scene_trace && im->shm_size >= 4u && im->shm_pixels) {
                /* Recover the tag from the actual BGRA staging readback, not
                 * from a guessed present ordinal (which resets on resize). */
                const uint8_t *p = im->shm_pixels;
                uint32_t seq = (uint32_t)p[0] | ((uint32_t)p[1] << 8);
                if (seq && seq <= 2000u && p[2] == (uint8_t)((seq * 17u) ^ 0x5au)) {
                    im->trace_seq = seq;
                    im->trace_commit_ns = wait_now_ns();
                    fprintf(stderr, "[uml-vk] scene_commit seq=%u window_id=%u img=%u buffer=%u\n",
                            seq, g_wl.proxy_id(ws), img_idx, g_wl.proxy_id((struct wl_proxy *)im->wl_buffer));
                }
            }
            int flushed = g_wl.display_flush(sc->wl.display);
            if (flushed < 0 && errno != EAGAIN) vr = VK_ERROR_SURFACE_LOST_KHR;
            if (dev->trace_wayland && flushed >= 0) wsi_trace_commit(sc, im);
#ifdef ORCHESTELLA_QA_WINDOW
            if (vr == VK_SUCCESS && sc->comp_present && !sc->window.offered) {
                if (!qa_window_offer(&sc->window, sc->surface_id, g_wl.display_get_fd(sc->wl.display),
                                     g_wl.proxy_id(ws), sc->width, sc->height,
                                     g_wl.proxy_id((struct wl_proxy *)im->wl_buffer))) {
                    (void)wsi_comp_surface_ctrl(sc, VKREM_COMP_CTRL_DESTROY);
                    sc->surface_id = 0u;
                    sc->comp_present = false;
                }
            }
#endif
        }
        t_wl_done = wait_now_ns();
        if (vr == VK_SUCCESS) {
            uint32_t sub_us = (t_submit_done >= t_submit_start) ? (uint32_t)((t_submit_done - t_submit_start) / 1000ull) : 0u;
            uint32_t fnc_us = (t_fence_done >= t_submit_done) ? (uint32_t)((t_fence_done - t_submit_done) / 1000ull) : 0u;
            uint32_t rd_us  = (t_read_done >= t_fence_done) ? (uint32_t)((t_read_done - t_fence_done) / 1000ull) : 0u;
            uint32_t wl_us  = (t_wl_done >= t_read_done) ? (uint32_t)((t_wl_done - t_read_done) / 1000ull) : 0u;
            uint32_t tot_us = (t_wl_done >= present_start_ns) ? (uint32_t)((t_wl_done - present_start_ns) / 1000ull) : 0u;
            if (sub_us > sc->perf_win_max_submit_us) sc->perf_win_max_submit_us = sub_us;
            if (fnc_us > sc->perf_win_max_fence_us) sc->perf_win_max_fence_us = fnc_us;
            if (rd_us > sc->perf_win_max_read_us) sc->perf_win_max_read_us = rd_us;
            if (wl_us > sc->perf_win_max_wl_us) sc->perf_win_max_wl_us = wl_us;
            if (tot_us >= 100000u) {
                sc->perf_win_slow_presents++;
                if (dev->trace_wayland && sc->perf_win_slow_presents <= 16u) {
                    fprintf(stderr,
                            "[uml-vk] wsi_slow frame=%u total_us=%u submit_us=%u fence_us=%u read_us=%u wl_us=%u\n",
                            sc->comp_readback_frames, tot_us, sub_us, fnc_us, rd_us, wl_us);
                }
            }
            wsi_record_frame_perf(sc, im, present_start_ns, false);
        }
        if (vr != VK_SUCCESS && g_icd_debug) {
            fprintf(stderr, "[orchestella-vk-icd] QueuePresent failed vr=%d wl_active=%d img=%u\n",
                    (int)vr, (int)sc->wl_active, img_idx);
        }
        if (vr != VK_SUCCESS && dev->trace_wayland) {
            fprintf(stderr, "[uml-vk] wsi img=%u w=%u h=%u acq=%u wl_busy=%u gpu_busy=%u direct=%u readback=%u vr=%d\n",
                    img_idx, sc->width, sc->height, (unsigned)im->acquired, (unsigned)im->wl_busy,
                    (unsigned)im->gpu_busy, sc->comp_direct_frames, sc->comp_readback_frames, (int)vr);
            fprintf(stderr, "[uml-vk] wayland=failed\n");
        }
        if (vr != VK_SUCCESS) {
            icd_record_first_fail(dev, "queue_present", sc->wl_active ? "wayland" : "headless", img_idx, vr);
        }
        pthread_mutex_unlock(&sc->lock);

        if (pPresentInfo->pResults) pPresentInfo->pResults[i] = vr;
        if (vr != VK_SUCCESS && overall == VK_SUCCESS) overall = vr;
    }
    return overall;
}
