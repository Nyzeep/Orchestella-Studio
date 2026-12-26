/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Isolated QA Wayland client.
 * - Single-window mode (--single): real xdg-shell (xdg_wm_base / xdg_surface /
 *   xdg_toplevel) window with configure/ack_configure/resize/close, wl_surface
 *   output-enter and frame-callback visibility tracking, real post-GPU readback
 *   (vkCmdCopyImageToBuffer + VkFence), independent denominators, and separated
 *   QueuePresent vs frame-callback display latency reporting.
 * - Legacy dual-window mode (<width> <height>): two wl_surfaces sharing one
 *   Vulkan queue with layer metadata socket for host-compositor testing. */
#define _GNU_SOURCE
#define VK_NO_PROTOTYPES
#define VK_USE_PLATFORM_WAYLAND_KHR
#include <vulkan/vulkan.h>
#include <dlfcn.h>
#include <errno.h>
#include <inttypes.h>
#include <poll.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#ifndef GFX_SCENE_TEST
static void fail(const char *step, int result) {
    fprintf(stderr, "GFX_FAIL_%s_%d\n", step, result);
    exit(EXIT_FAILURE);
}

#define CHECK(expr, label) do { if (!(expr)) fail(label, 0); } while (0)
#define VK(call) do { VkResult r_ = (call); if (r_ != VK_SUCCESS) fail(#call, r_); } while (0)
#endif

/* -------------------------------------------------------------------------
 * Minimal Wayland client & xdg-shell v1 C ABI (zero wayland-client.h dep)
 * ------------------------------------------------------------------------- */
struct wl_proxy;
struct wl_interface;

struct wl_message {
    const char *name;
    const char *signature;
    const struct wl_interface **types;
};

struct wl_interface {
    const char *name;
    int version;
    int method_count;
    const struct wl_message *methods;
    int event_count;
    const struct wl_message *events;
};

struct wl_array {
    size_t size;
    size_t alloc;
    void *data;
};

/* Standard wl_display / wl_registry / wl_compositor / wl_surface opcodes */
#define WL_DISPLAY_GET_REGISTRY_OP 1u
#define WL_REGISTRY_BIND_OP        0u
#define WL_COMPOSITOR_CREATE_SURF  0u
#define WL_SURFACE_DESTROY_OP      0u
#define WL_SURFACE_FRAME_OP        3u
#define WL_SURFACE_COMMIT_OP       6u

/* Standard xdg-shell v1 opcodes */
#define XDG_WM_BASE_DESTROY_OP          0u
#define XDG_WM_BASE_GET_XDG_SURFACE_OP  2u
#define XDG_WM_BASE_PONG_OP             3u

#define XDG_SURFACE_DESTROY_OP          0u
#define XDG_SURFACE_GET_TOPLEVEL_OP     1u
#define XDG_SURFACE_SET_GEOMETRY_OP     3u
#define XDG_SURFACE_ACK_CONFIGURE_OP    4u

#define XDG_TOPLEVEL_DESTROY_OP         0u
#define XDG_TOPLEVEL_SET_TITLE_OP       2u
#define XDG_TOPLEVEL_SET_APP_ID_OP      3u

static const struct wl_interface g_xdg_surface_interface;
static const struct wl_interface g_xdg_toplevel_interface;

static const struct wl_interface *g_null_types[4] = {NULL, NULL, NULL, NULL};
static const struct wl_interface *g_xdg_get_surface_types[2] = {&g_xdg_surface_interface, NULL};
static const struct wl_interface *g_xdg_get_toplevel_types[1] = {&g_xdg_toplevel_interface};
static const struct wl_interface *g_xdg_set_parent_types[1] = {&g_xdg_toplevel_interface};

static const struct wl_message g_xdg_wm_base_requests[] = {
    {"destroy", "", g_null_types},
    {"create_positioner", "n", g_null_types},
    {"get_xdg_surface", "no", g_xdg_get_surface_types},
    {"pong", "u", g_null_types},
};
static const struct wl_message g_xdg_wm_base_events[] = {
    {"ping", "u", g_null_types},
};
static const struct wl_interface g_xdg_wm_base_interface = {
    "xdg_wm_base", 1, 4, g_xdg_wm_base_requests, 1, g_xdg_wm_base_events,
};

static const struct wl_message g_xdg_surface_requests[] = {
    {"destroy", "", g_null_types},
    {"get_toplevel", "n", g_xdg_get_toplevel_types},
    {"get_popup", "n?oo", g_null_types},
    {"set_window_geometry", "iiii", g_null_types},
    {"ack_configure", "u", g_null_types},
};
static const struct wl_message g_xdg_surface_events[] = {
    {"configure", "u", g_null_types},
};
static const struct wl_interface g_xdg_surface_interface = {
    "xdg_surface", 1, 5, g_xdg_surface_requests, 1, g_xdg_surface_events,
};

static const struct wl_message g_xdg_toplevel_requests[] = {
    {"destroy", "", g_null_types},
    {"set_parent", "?o", g_xdg_set_parent_types},
    {"set_title", "s", g_null_types},
    {"set_app_id", "s", g_null_types},
    {"show_window_menu", "ouii", g_null_types},
    {"move", "ou", g_null_types},
    {"resize", "ouu", g_null_types},
    {"set_max_size", "ii", g_null_types},
    {"set_min_size", "ii", g_null_types},
    {"set_maximized", "", g_null_types},
    {"unset_maximized", "", g_null_types},
    {"set_fullscreen", "?o", g_null_types},
    {"unset_fullscreen", "", g_null_types},
    {"set_minimized", "", g_null_types},
};
static const struct wl_message g_xdg_toplevel_events[] = {
    {"configure", "iia", g_null_types},
    {"close", "", g_null_types},
};
static const struct wl_interface g_xdg_toplevel_interface = {
    "xdg_toplevel", 1, 14, g_xdg_toplevel_requests, 2, g_xdg_toplevel_events,
};

typedef struct SceneWlApi {
    void *lib;
    struct wl_display *(*connect)(const char *);
    struct wl_display *(*connect_to_fd)(int);
    void (*disconnect)(struct wl_display *);
    int (*get_fd)(struct wl_display *);
    int (*flush)(struct wl_display *);
    int (*roundtrip)(struct wl_display *);
    int (*dispatch_pending)(struct wl_display *);
    int (*prepare_read)(struct wl_display *);
    int (*read_events)(struct wl_display *);
    void (*cancel_read)(struct wl_display *);
    struct wl_proxy *(*construct)(struct wl_proxy *, uint32_t, const struct wl_interface *, ...);
    struct wl_proxy *(*bind_ver)(struct wl_proxy *, uint32_t, const struct wl_interface *,
                                 uint32_t, ...);
    void (*marshal)(struct wl_proxy *, uint32_t, ...);
    void (*destroy)(struct wl_proxy *);
    int (*add_listener)(struct wl_proxy *, void (**)(void), void *);
    uint32_t (*get_id)(struct wl_proxy *);
    const struct wl_interface *registry_if;
    const struct wl_interface *compositor_if;
    const struct wl_interface *surface_if;
    const struct wl_interface *callback_if;
    const struct wl_interface *output_if;
} SceneWlApi;

static bool scene_wl_load(SceneWlApi *api) {
    memset(api, 0, sizeof(*api));
    api->lib = dlopen("libwayland-client.so.0", RTLD_NOW | RTLD_LOCAL);
    if (!api->lib) return false;
#define WSYM(field, sym) do { \
    *(void **)(&api->field) = dlsym(api->lib, #sym); \
    if (!api->field) { dlclose(api->lib); memset(api, 0, sizeof(*api)); return false; } \
} while (0)
    WSYM(connect, wl_display_connect);
    WSYM(connect_to_fd, wl_display_connect_to_fd);
    WSYM(disconnect, wl_display_disconnect);
    WSYM(get_fd, wl_display_get_fd);
    WSYM(flush, wl_display_flush);
    WSYM(roundtrip, wl_display_roundtrip);
    WSYM(dispatch_pending, wl_display_dispatch_pending);
    WSYM(prepare_read, wl_display_prepare_read);
    WSYM(read_events, wl_display_read_events);
    WSYM(cancel_read, wl_display_cancel_read);
    WSYM(construct, wl_proxy_marshal_constructor);
    WSYM(bind_ver, wl_proxy_marshal_constructor_versioned);
    WSYM(marshal, wl_proxy_marshal);
    WSYM(destroy, wl_proxy_destroy);
    WSYM(add_listener, wl_proxy_add_listener);
    WSYM(get_id, wl_proxy_get_id);
    WSYM(registry_if, wl_registry_interface);
    WSYM(compositor_if, wl_compositor_interface);
    WSYM(surface_if, wl_surface_interface);
    WSYM(callback_if, wl_callback_interface);
    WSYM(output_if, wl_output_interface);
#undef WSYM
    g_xdg_get_surface_types[1] = api->surface_if;
    return true;
}

static uint64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

static int64_t now_ms(void) {
    return (int64_t)(now_ns() / 1000000ull);
}

static uint64_t scene_fnv1a64(const void *data, size_t len) {
    const uint8_t *p = (const uint8_t *)data;
    uint64_t h = ((uint64_t)0xcbf29ce4u << 32) | 0x84222325u;
    for (size_t i = 0u; i < len; ++i) {
        h ^= (uint64_t)p[i];
        h *= 1099511628211ull;
    }
    return h;
}

static int cmp_u64(const void *a, const void *b) {
    uint64_t x = *(const uint64_t *)a;
    uint64_t y = *(const uint64_t *)b;
    return (x > y) - (x < y);
}

static void compute_percentiles_us(uint64_t *vals, int n,
                                   uint64_t *p50, uint64_t *p95, uint64_t *max_v) {
    if (!vals || n <= 0) {
        if (p50) *p50 = 0u;
        if (p95) *p95 = 0u;
        if (max_v) *max_v = 0u;
        return;
    }
    qsort(vals, (size_t)n, sizeof(uint64_t), cmp_u64);
    int i50 = ((n - 1) * 50) / 100;
    int i95 = ((n - 1) * 95) / 100;
    if (p50) *p50 = vals[i50];
    if (p95) *p95 = vals[i95];
    if (max_v) *max_v = vals[n - 1];
}

static void sanitize_token(const char *in, char *out, size_t out_sz, const char *fallback) {
    if (!in || in[0] == '\0') {
        snprintf(out, out_sz, "%s", fallback);
        return;
    }
    size_t j = 0u;
    for (size_t i = 0u; in[i] != '\0' && j + 1u < out_sz && j < 48u; ++i) {
        char c = in[i];
        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
            (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-') {
            out[j++] = c;
        }
    }
    if (j == 0u) {
        snprintf(out, out_sz, "%s", fallback);
    } else {
        out[j] = '\0';
    }
}

/* -------------------------------------------------------------------------
 * Real xdg-shell single-window state machine
 * ------------------------------------------------------------------------- */
typedef struct XdgWindowState {
    SceneWlApi       api;
    struct wl_display *display;
    struct wl_proxy *registry;
    struct wl_proxy *compositor;
    struct wl_proxy *xdg_wm_base;
    struct wl_proxy *wl_outputs[8];
    int              wl_output_count;
    struct wl_proxy *wl_surface;
    struct wl_proxy *xdg_surface;
    struct wl_proxy *xdg_toplevel;
    struct wl_proxy *frame_cb;

    uint32_t window_id;
    int      width;
    int      height;
    int      pending_width;
    int      pending_height;
    bool     configured;
    bool     mapped;
    bool     resize_pending;
    bool     close_requested;
    int      acked_count;
    int      ping_count;
    int      output_enter_count;
    int      output_leave_count;
    bool     output_entered;

    bool     frame_cb_pending;
    int      frame_cb_seq;
    uint64_t frame_cb_submit_ns;
    int      frame_callbacks;
    uint64_t *disp_cb_us;
    int      disp_cb_cap;
    int      disp_cb_n;
} XdgWindowState;

static void xdg_registry_global(void *data, struct wl_proxy *registry,
                                uint32_t id, const char *name, uint32_t ver) {
    XdgWindowState *w = (XdgWindowState *)data;
    if (!w->compositor && strcmp(name, "wl_compositor") == 0 && ver >= 1u) {
        w->compositor = w->api.bind_ver(registry, WL_REGISTRY_BIND_OP,
                                        w->api.compositor_if, 1u, id, name, 1u, NULL);
    } else if (!w->xdg_wm_base && strcmp(name, "xdg_wm_base") == 0 && ver >= 1u) {
        w->xdg_wm_base = w->api.bind_ver(registry, WL_REGISTRY_BIND_OP,
                                         &g_xdg_wm_base_interface, 1u, id, name, 1u, NULL);
    } else if (strcmp(name, "wl_output") == 0 && ver >= 1u && w->wl_output_count < 8) {
        /* Bind advertised wl_outputs so compositors deliver wl_surface.enter(output) events. */
        struct wl_proxy *out = w->api.bind_ver(registry, WL_REGISTRY_BIND_OP,
                                               w->api.output_if, 1u, id, name, 1u, NULL);
        if (out) w->wl_outputs[w->wl_output_count++] = out;
    }
}

static void xdg_registry_remove(void *data, struct wl_proxy *registry, uint32_t id) {
    (void)data; (void)registry; (void)id;
}

static void xdg_wm_base_ping(void *data, struct wl_proxy *wm_base, uint32_t serial) {
    XdgWindowState *w = (XdgWindowState *)data;
    w->ping_count++;
    w->api.marshal(wm_base, XDG_WM_BASE_PONG_OP, serial);
    (void)w->api.flush(w->display);
}

static void xdg_surface_configure(void *data, struct wl_proxy *xdg_surface, uint32_t serial) {
    XdgWindowState *w = (XdgWindowState *)data;
    w->api.marshal(xdg_surface, XDG_SURFACE_ACK_CONFIGURE_OP, serial);
    w->acked_count++;
    int next_w = w->width;
    int next_h = w->height;
    if (w->pending_width >= 128 && w->pending_width <= 4096) next_w = w->pending_width;
    if (w->pending_height >= 72 && w->pending_height <= 4096) next_h = w->pending_height;
    if (w->mapped && (next_w != w->width || next_h != w->height)) {
        w->resize_pending = true;
    }
    w->width = next_w;
    w->height = next_h;
    w->api.marshal(xdg_surface, XDG_SURFACE_SET_GEOMETRY_OP, 0, 0, w->width, w->height);
    w->configured = true;
}

static void xdg_toplevel_configure(void *data, struct wl_proxy *toplevel,
                                   int32_t width, int32_t height, struct wl_array *states) {
    (void)toplevel; (void)states;
    XdgWindowState *w = (XdgWindowState *)data;
    w->pending_width = width;
    w->pending_height = height;
}

static void xdg_toplevel_close(void *data, struct wl_proxy *toplevel) {
    (void)toplevel;
    XdgWindowState *w = (XdgWindowState *)data;
    w->close_requested = true;
}

static void wl_surface_enter(void *data, struct wl_proxy *surface, struct wl_proxy *output) {
    (void)surface; (void)output;
    XdgWindowState *w = (XdgWindowState *)data;
    w->output_enter_count++;
    w->output_entered = true;
}

static void wl_surface_leave(void *data, struct wl_proxy *surface, struct wl_proxy *output) {
    (void)surface; (void)output;
    XdgWindowState *w = (XdgWindowState *)data;
    w->output_leave_count++;
    if (w->output_leave_count >= w->output_enter_count) {
        w->output_entered = false;
    }
}

static void wl_frame_callback_done(void *data, struct wl_proxy *cb, uint32_t cb_time) {
    (void)cb_time;
    XdgWindowState *w = (XdgWindowState *)data;
    uint64_t done_ns = now_ns();
    if (w->frame_cb_pending && done_ns >= w->frame_cb_submit_ns) {
        uint64_t delta_us = (done_ns - w->frame_cb_submit_ns) / 1000ull;
        printf("[gfx-scene] callback seq=%d window_id=%u elapsed_us=%" PRIu64 "\n",
               w->frame_cb_seq, w->window_id, delta_us);
        if (w->disp_cb_us && w->disp_cb_n < w->disp_cb_cap) {
            w->disp_cb_us[w->disp_cb_n++] = delta_us;
        }
    }
    w->frame_callbacks++;
    w->frame_cb_seq = 0;
    w->frame_cb_pending = false;
    if (w->frame_cb == cb) {
        w->frame_cb = NULL;
    }
    w->api.destroy(cb);
}

static bool xdg_window_pump_events(XdgWindowState *w, int timeout_ms) {
    if (!w || !w->display) return false;
    if (w->api.dispatch_pending(w->display) < 0) return false;
    if (w->api.flush(w->display) < 0 && errno != EAGAIN) return false;
    while (w->api.prepare_read(w->display) != 0) {
        if (w->api.dispatch_pending(w->display) < 0) return false;
    }
    struct pollfd pfd = { .fd = w->api.get_fd(w->display), .events = POLLIN, .revents = 0 };
    int pr = poll(&pfd, 1, timeout_ms);
    if (pr > 0 && (pfd.revents & POLLIN)) {
        if (w->api.read_events(w->display) < 0) return false;
        if (w->api.dispatch_pending(w->display) < 0) return false;
    } else {
        w->api.cancel_read(w->display);
        if (pr < 0 && errno != EINTR) return false;
        if (pr > 0 && (pfd.revents & (POLLERR | POLLHUP))) return false;
    }
    return true;
}

static void xdg_window_request_frame_callback(XdgWindowState *w, int seq) {
    if (!w || !w->wl_surface || w->frame_cb_pending) return;
    static void (*cb_listener[])(void) = {(void (*)(void))wl_frame_callback_done};
    struct wl_proxy *cb = w->api.construct(w->wl_surface, WL_SURFACE_FRAME_OP, w->api.callback_if, NULL);
    if (!cb) return;
    if (w->api.add_listener(cb, cb_listener, w) != 0) {
        w->api.destroy(cb);
        return;
    }
    w->frame_cb = cb;
    w->frame_cb_seq = seq;
    w->frame_cb_pending = true;
    w->frame_cb_submit_ns = now_ns();
}

static int xdg_window_init_on_display(XdgWindowState *w, struct wl_display *display,
                                      int init_w, int init_h,
                                      const char *app_id, const char *title,
                                      int configure_timeout_ms) {
    w->display = display;
    w->width = init_w;
    w->height = init_h;
    w->registry = w->api.construct((struct wl_proxy *)display, WL_DISPLAY_GET_REGISTRY_OP,
                                   w->api.registry_if, NULL);
    if (!w->registry) return -1;
    static void (*reg_listener[])(void) = {
        (void (*)(void))xdg_registry_global,
        (void (*)(void))xdg_registry_remove,
    };
    if (w->api.add_listener(w->registry, reg_listener, w) != 0) return -2;
    if (w->api.roundtrip(display) < 0) return -3;
    if (!w->compositor) return -4;
    if (!w->xdg_wm_base) return -5; /* strict xdg-shell required */

    static void (*wm_listener[])(void) = {(void (*)(void))xdg_wm_base_ping};
    if (w->api.add_listener(w->xdg_wm_base, wm_listener, w) != 0) return -6;

    w->wl_surface = w->api.construct(w->compositor, WL_COMPOSITOR_CREATE_SURF,
                                     w->api.surface_if, NULL);
    if (!w->wl_surface) return -7;
    w->window_id = w->api.get_id(w->wl_surface);
    static void (*surf_listener[])(void) = {
        (void (*)(void))wl_surface_enter,
        (void (*)(void))wl_surface_leave,
    };
    if (w->api.add_listener(w->wl_surface, surf_listener, w) != 0) return -8;

    w->xdg_surface = w->api.construct(w->xdg_wm_base, XDG_WM_BASE_GET_XDG_SURFACE_OP,
                                      &g_xdg_surface_interface, NULL, w->wl_surface);
    if (!w->xdg_surface) return -9;
    static void (*xs_listener[])(void) = {(void (*)(void))xdg_surface_configure};
    if (w->api.add_listener(w->xdg_surface, xs_listener, w) != 0) return -10;

    w->xdg_toplevel = w->api.construct(w->xdg_surface, XDG_SURFACE_GET_TOPLEVEL_OP,
                                       &g_xdg_toplevel_interface, NULL);
    if (!w->xdg_toplevel) return -11;
    static void (*tl_listener[])(void) = {
        (void (*)(void))xdg_toplevel_configure,
        (void (*)(void))xdg_toplevel_close,
    };
    if (w->api.add_listener(w->xdg_toplevel, tl_listener, w) != 0) return -12;

    w->api.marshal(w->xdg_toplevel, XDG_TOPLEVEL_SET_APP_ID_OP, app_id);
    w->api.marshal(w->xdg_toplevel, XDG_TOPLEVEL_SET_TITLE_OP, title);
    /* Initial empty commit triggers compositor's initial xdg_surface.configure. */
    w->api.marshal(w->wl_surface, WL_SURFACE_COMMIT_OP);
    if (w->api.flush(display) < 0 && errno != EAGAIN) return -13;

    int64_t deadline = now_ms() + configure_timeout_ms;
    while (!w->configured && !w->close_requested && now_ms() < deadline) {
        int rem = (int)(deadline - now_ms());
        if (rem > 50) rem = 50;
        if (rem < 1) rem = 1;
        if (!xdg_window_pump_events(w, rem)) return -14;
    }
    if (!w->configured) return -15;
    (void)w->api.flush(display);
    return 0;
}

static void xdg_window_destroy(XdgWindowState *w) {
    if (!w) return;
    if (w->frame_cb) {
        w->api.destroy(w->frame_cb);
        w->frame_cb = NULL;
    }
    if (w->xdg_toplevel) {
        w->api.marshal(w->xdg_toplevel, XDG_TOPLEVEL_DESTROY_OP);
        w->api.destroy(w->xdg_toplevel);
        w->xdg_toplevel = NULL;
    }
    if (w->xdg_surface) {
        w->api.marshal(w->xdg_surface, XDG_SURFACE_DESTROY_OP);
        w->api.destroy(w->xdg_surface);
        w->xdg_surface = NULL;
    }
    if (w->wl_surface) {
        w->api.marshal(w->wl_surface, WL_SURFACE_DESTROY_OP);
        w->api.destroy(w->wl_surface);
        w->wl_surface = NULL;
    }
    if (w->xdg_wm_base) {
        w->api.marshal(w->xdg_wm_base, XDG_WM_BASE_DESTROY_OP);
        w->api.destroy(w->xdg_wm_base);
        w->xdg_wm_base = NULL;
    }
    for (int i = 0; i < w->wl_output_count; ++i) {
        if (w->wl_outputs[i]) {
            w->api.destroy(w->wl_outputs[i]);
            w->wl_outputs[i] = NULL;
        }
    }
    w->wl_output_count = 0;
    if (w->compositor) {
        w->api.destroy(w->compositor);
        w->compositor = NULL;
    }
    if (w->registry) {
        w->api.destroy(w->registry);
        w->registry = NULL;
    }
    if (w->display) {
        (void)w->api.flush(w->display);
        w->api.disconnect(w->display);
        w->display = NULL;
    }
    if (w->api.lib) {
        dlclose(w->api.lib);
        w->api.lib = NULL;
    }
    free(w->disp_cb_us);
    w->disp_cb_us = NULL;
}

static void fill_moving_bars_bgra(uint8_t *px, int width, int height, int frame_seq) {
    uint8_t r0 = (uint8_t)((frame_seq * 37) & 0xFF);
    uint8_t g0 = (uint8_t)((frame_seq * 73) & 0xFF);
    uint8_t b0 = (uint8_t)((frame_seq * 131) & 0xFF);
    uint8_t r1 = (uint8_t)(255u - r0);
    uint8_t g1 = (uint8_t)((g0 + 96u) & 0xFF);
    uint8_t b1 = (uint8_t)(255u - b0);
    int stripe = (frame_seq * 8) % width;
    for (int y = 0; y < height; ++y) {
        uint8_t *row = px + (size_t)y * (size_t)width * 4u;
        for (int x = 0; x < width; ++x) {
            int alt = ((x + stripe) / 32 + y / 32) & 1;
            row[x * 4 + 0] = alt ? b1 : b0;
            row[x * 4 + 1] = alt ? g1 : g0;
            row[x * 4 + 2] = alt ? r1 : r0;
            row[x * 4 + 3] = 0xFFu;
        }
    }
    /* Embed deterministic 32-bit frame tag in top-left pixel so every frame is unique. */
    px[0] = (uint8_t)(frame_seq & 0xFF);
    px[1] = (uint8_t)((frame_seq >> 8) & 0xFF);
    px[2] = (uint8_t)(((frame_seq * 17) ^ 0x5A) & 0xFF);
    px[3] = 0xFFu;
}

#ifndef GFX_SCENE_TEST
/* -------------------------------------------------------------------------
 * Legacy dual-surface helper (used by host-composite layer test mode)
 * ------------------------------------------------------------------------- */
static struct wl_proxy *(*g_legacy_construct)(struct wl_proxy *, uint32_t, const struct wl_interface *, ...);
static struct wl_proxy *(*g_legacy_bind)(struct wl_proxy *, uint32_t, const struct wl_interface *,
                                         uint32_t, ...);
static const struct wl_interface *g_legacy_comp_if;
static struct wl_proxy *g_legacy_comp;

static void legacy_global(void *data, struct wl_proxy *registry, uint32_t id, const char *name, uint32_t v) {
    (void)data;
    if (!g_legacy_comp && !strcmp(name, "wl_compositor") && v >= 1) {
        g_legacy_comp = g_legacy_bind(registry, 0, g_legacy_comp_if, 1u, id, name, 1u, NULL);
    }
}
static void legacy_removed(void *data, struct wl_proxy *registry, uint32_t id) {
    (void)data; (void)registry; (void)id;
}

static struct wl_display *create_surfaces(struct wl_surface *surfaces[2]) {
    void *lib = dlopen("libwayland-client.so.0", RTLD_NOW | RTLD_LOCAL);
    CHECK(lib, "wl_library");
    struct wl_display *(*connect_display)(const char *) = dlsym(lib, "wl_display_connect");
    int (*roundtrip)(struct wl_display *) = dlsym(lib, "wl_display_roundtrip");
    int (*listen_proxy)(struct wl_proxy *, void (**)(void), void *) = dlsym(lib, "wl_proxy_add_listener");
    g_legacy_construct = dlsym(lib, "wl_proxy_marshal_constructor");
    g_legacy_bind = dlsym(lib, "wl_proxy_marshal_constructor_versioned");
    g_legacy_comp_if = dlsym(lib, "wl_compositor_interface");
    const struct wl_interface *registry_if = dlsym(lib, "wl_registry_interface");
    const struct wl_interface *surface_if = dlsym(lib, "wl_surface_interface");
    CHECK(connect_display && roundtrip && listen_proxy && g_legacy_construct && g_legacy_bind &&
          g_legacy_comp_if && registry_if && surface_if, "wl_api");
    struct wl_display *display = connect_display(NULL);
    CHECK(display, "wl_connect");
    struct wl_proxy *registry = g_legacy_construct((struct wl_proxy *)display, 1, registry_if, NULL);
    static void (*listeners[])(void) = {(void (*)(void))legacy_global, (void (*)(void))legacy_removed};
    CHECK(registry && listen_proxy(registry, listeners, NULL) == 0 &&
          roundtrip(display) >= 0 && g_legacy_comp, "wl_registry");
    for (int i = 0; i < 2; ++i) {
        surfaces[i] = (struct wl_surface *)g_legacy_construct(g_legacy_comp, 0, surface_if, NULL);
        CHECK(surfaces[i], "wl_surface");
    }
    CHECK(roundtrip(display) >= 0, "wl_roundtrip");
    return display;
}

static const char *socket_name = "orchestella-layers.sock";
static void remove_socket(void) { unlink(socket_name); }

static int open_layers(void) {
    const char *runtime = getenv("XDG_RUNTIME_DIR");
    CHECK(runtime && chdir(runtime) == 0 && chdir("orchestella") == 0, "runtime");
    struct stat st;
    CHECK(stat(".", &st) == 0 && st.st_uid == geteuid() && !(st.st_mode & 077), "runtime_mode");
    umask(0077);
    struct sockaddr_un sa = {.sun_family = AF_UNIX};
    strcpy(sa.sun_path, socket_name);
    int server = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    CHECK(server >= 0 && bind(server, (struct sockaddr *)&sa, sizeof(sa)) == 0, "bind");
    atexit(remove_socket);
    CHECK(chmod(socket_name, 0600) == 0 && listen(server, 1) == 0, "listen");
    puts("GFX_READY");
    struct pollfd wait = {.fd = server, .events = POLLIN};
    CHECK(poll(&wait, 1, 15000) == 1 && (wait.revents & POLLIN), "layers_timeout");
    int peer = accept4(server, NULL, NULL, SOCK_CLOEXEC);
    close(server);
    struct ucred cred;
    socklen_t size = sizeof(cred);
    CHECK(peer >= 0 && getsockopt(peer, SOL_SOCKET, SO_PEERCRED, &cred, &size) == 0 &&
          cred.uid == geteuid(), "layers_peer");
    return peer;
}

static void publish(int fd, int step, int width, int height) {
    uint64_t prefix = (uint64_t)(uint32_t)getpid() << 32;
    if (step == 5) {
        CHECK(dprintf(fd, "{\"generation\":5,\"layers\":[]}\n") > 0, "empty");
        return;
    }
    CHECK(dprintf(fd,
        "{\"generation\":%d,\"layers\":["
        "{\"surface_id\":%" PRIu64 ",\"z_order\":%d,\"x\":%d,\"y\":%d,\"w\":%d,\"h\":%d},"
        "{\"surface_id\":%" PRIu64 ",\"z_order\":2,\"x\":%d,\"y\":%d,\"w\":%d,\"h\":%d,"
        "\"alpha\":%s}]}\n", step, prefix | 1, step == 3 ? 3 : 1,
        width / 8, height / 4, width / 2, height / 2, prefix | 2,
        step == 4 ? width / 8 : 3 * width / 8, height / 4, width / 2, height / 2,
        step == 2 ? "0.5" : "1") > 0, "publish");
}

static uint32_t find_mem_type(const VkPhysicalDeviceMemoryProperties *mp, uint32_t bits,
                              VkMemoryPropertyFlags req) {
    for (uint32_t i = 0u; i < mp->memoryTypeCount; ++i) {
        if ((bits & (1u << i)) && (mp->memoryTypes[i].propertyFlags & req) == req) {
            return i;
        }
    }
    fail("mem_type", (int)req);
    return 0u;
}

typedef struct SingleVkBuffers {
    VkSwapchainKHR chain;
    VkImage        images[8];
    uint32_t       image_count;
    VkBuffer       staging_buf;
    VkDeviceMemory staging_mem;
    uint8_t       *staging_mapped;
    VkBuffer       readback_buf;
    VkDeviceMemory readback_mem;
    uint8_t       *readback_mapped;
    VkDeviceSize   buf_sz;
    int            width;
    int            height;
} SingleVkBuffers;

typedef struct SingleVkFns {
    PFN_vkCreateSwapchainKHR           create_swapchain;
    PFN_vkDestroySwapchainKHR          destroy_swapchain;
    PFN_vkGetSwapchainImagesKHR        get_images;
    PFN_vkCreateBuffer                 create_buffer;
    PFN_vkDestroyBuffer                destroy_buffer;
    PFN_vkGetBufferMemoryRequirements  get_buf_req;
    PFN_vkAllocateMemory               alloc_mem;
    PFN_vkFreeMemory                   free_mem;
    PFN_vkBindBufferMemory             bind_buf;
    PFN_vkMapMemory                    map_mem;
    PFN_vkUnmapMemory                  unmap_mem;
    PFN_vkQueueWaitIdle                queue_wait_idle;
} SingleVkFns;

static void single_vk_destroy_buffers(VkDevice device, const SingleVkFns *f, SingleVkBuffers *b) {
    if (b->readback_mapped) {
        f->unmap_mem(device, b->readback_mem);
        b->readback_mapped = NULL;
    }
    if (b->staging_mapped) {
        f->unmap_mem(device, b->staging_mem);
        b->staging_mapped = NULL;
    }
    if (b->readback_buf != VK_NULL_HANDLE) {
        f->destroy_buffer(device, b->readback_buf, NULL);
        b->readback_buf = VK_NULL_HANDLE;
    }
    if (b->readback_mem != VK_NULL_HANDLE) {
        f->free_mem(device, b->readback_mem, NULL);
        b->readback_mem = VK_NULL_HANDLE;
    }
    if (b->staging_buf != VK_NULL_HANDLE) {
        f->destroy_buffer(device, b->staging_buf, NULL);
        b->staging_buf = VK_NULL_HANDLE;
    }
    if (b->staging_mem != VK_NULL_HANDLE) {
        f->free_mem(device, b->staging_mem, NULL);
        b->staging_mem = VK_NULL_HANDLE;
    }
    if (b->chain != VK_NULL_HANDLE) {
        f->destroy_swapchain(device, b->chain, NULL);
        b->chain = VK_NULL_HANDLE;
    }
    b->image_count = 0u;
}

static void single_vk_create_buffers(VkDevice device, VkQueue queue, VkSurfaceKHR surface,
                                     const VkPhysicalDeviceMemoryProperties *mp,
                                     const SingleVkFns *f, int width, int height,
                                     SingleVkBuffers *b) {
    if (b->chain != VK_NULL_HANDLE) {
        VK(f->queue_wait_idle(queue));
        single_vk_destroy_buffers(device, f, b);
    }
    VkSwapchainCreateInfoKHR sci = {
        .sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR,
        .surface = surface,
        .minImageCount = 3,
        .imageFormat = VK_FORMAT_B8G8R8A8_UNORM,
        .imageColorSpace = VK_COLOR_SPACE_SRGB_NONLINEAR_KHR,
        .imageExtent = {(uint32_t)width, (uint32_t)height},
        .imageArrayLayers = 1,
        .imageUsage = VK_IMAGE_USAGE_TRANSFER_DST_BIT |
                      VK_IMAGE_USAGE_TRANSFER_SRC_BIT |
                      VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
        .preTransform = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR,
        .compositeAlpha = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR,
        .presentMode = VK_PRESENT_MODE_FIFO_KHR,
        .clipped = VK_TRUE,
    };
    VK(f->create_swapchain(device, &sci, NULL, &b->chain));
    uint32_t count = 8u;
    VK(f->get_images(device, b->chain, &count, b->images));
    CHECK(count >= 2u, "swapchain_images");
    b->image_count = count;
    b->width = width;
    b->height = height;
    b->buf_sz = (VkDeviceSize)width * (VkDeviceSize)height * 4u;

    VkBufferCreateInfo sbci = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .size = b->buf_sz,
        .usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
    };
    VK(f->create_buffer(device, &sbci, NULL, &b->staging_buf));
    VkMemoryRequirements smr;
    f->get_buf_req(device, b->staging_buf, &smr);
    VkMemoryAllocateInfo smai = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .allocationSize = smr.size,
        .memoryTypeIndex = find_mem_type(mp, smr.memoryTypeBits,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT),
    };
    VK(f->alloc_mem(device, &smai, NULL, &b->staging_mem));
    VK(f->bind_buf(device, b->staging_buf, b->staging_mem, 0));
    void *smap = NULL;
    VK(f->map_mem(device, b->staging_mem, 0, b->buf_sz, 0, &smap));
    b->staging_mapped = (uint8_t *)smap;

    VkBufferCreateInfo rbci = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .size = b->buf_sz,
        .usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
    };
    VK(f->create_buffer(device, &rbci, NULL, &b->readback_buf));
    VkMemoryRequirements rmr;
    f->get_buf_req(device, b->readback_buf, &rmr);
    VkMemoryAllocateInfo rmai = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .allocationSize = rmr.size,
        .memoryTypeIndex = find_mem_type(mp, rmr.memoryTypeBits,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT),
    };
    VK(f->alloc_mem(device, &rmai, NULL, &b->readback_mem));
    VK(f->bind_buf(device, b->readback_buf, b->readback_mem, 0));
    void *rmap = NULL;
    VK(f->map_mem(device, b->readback_mem, 0, b->buf_sz, 0, &rmap));
    b->readback_mapped = (uint8_t *)rmap;
}

static int run_single_window(int target_frames, int width, int height,
                             const char *run_id_raw, const char *app_id_raw) {
    CHECK(target_frames >= 1 && target_frames <= 2000, "frames");
    CHECK(width >= 128 && height >= 72 && width <= 4096 && height <= 4096, "dimensions");
    char run_id[64], app_id[64], title[128];
    sanitize_token(run_id_raw, run_id, sizeof(run_id), "unset");
    CHECK(run_id_raw && !strcmp(run_id_raw, run_id) && strcmp(run_id, "unset") &&
          strcmp(run_id, "none"), "run_id");
    CHECK(setenv("ORCHESTELLA_VK_SCENE_TRACE", "1", 1) == 0, "scene_trace");
    sanitize_token(app_id_raw, app_id, sizeof(app_id), "orchestella-gfx-scene");
    snprintf(title, sizeof(title), "Orchestella L2 Scene (%s)", run_id);

    XdgWindowState win;
    memset(&win, 0, sizeof(win));
    CHECK(scene_wl_load(&win.api), "wl_library");
    struct wl_display *display = win.api.connect(NULL);
    CHECK(display, "wl_connect");
    win.disp_cb_cap = target_frames + 16;
    win.disp_cb_us = (uint64_t *)calloc((size_t)win.disp_cb_cap, sizeof(uint64_t));
    CHECK(win.disp_cb_us != NULL, "oom");

    int xrc = xdg_window_init_on_display(&win, display, width, height, app_id, title, 5000);
    if (xrc == -5) {
        xdg_window_destroy(&win);
        fail("xdg_wm_base_missing", xrc);
    }
    if (xrc != 0) {
        xdg_window_destroy(&win);
        fail("xdg_shell_init", xrc);
    }

    void *lib = dlopen("libvulkan.so.1", RTLD_NOW | RTLD_LOCAL);
    CHECK(lib, "vk_library");
#define LOAD(fn) PFN_##fn fn = dlsym(lib, #fn); CHECK(fn, #fn)
    LOAD(vkCreateInstance);
    LOAD(vkEnumeratePhysicalDevices);
    LOAD(vkGetPhysicalDeviceQueueFamilyProperties);
    LOAD(vkGetPhysicalDeviceMemoryProperties);
    LOAD(vkCreateWaylandSurfaceKHR);
    LOAD(vkCreateDevice);
    LOAD(vkGetDeviceQueue);
    LOAD(vkCreateSwapchainKHR);
    LOAD(vkGetSwapchainImagesKHR);
    LOAD(vkCreateBuffer);
    LOAD(vkGetBufferMemoryRequirements);
    LOAD(vkAllocateMemory);
    LOAD(vkBindBufferMemory);
    LOAD(vkMapMemory);
    LOAD(vkUnmapMemory);
    LOAD(vkDestroyBuffer);
    LOAD(vkFreeMemory);
    LOAD(vkCreateSemaphore);
    LOAD(vkCreateFence);
    LOAD(vkWaitForFences);
    LOAD(vkResetFences);
    LOAD(vkDestroyFence);
    LOAD(vkCreateCommandPool);
    LOAD(vkAllocateCommandBuffers);
    LOAD(vkAcquireNextImageKHR);
    LOAD(vkBeginCommandBuffer);
    LOAD(vkCmdPipelineBarrier);
    LOAD(vkCmdCopyBufferToImage);
    LOAD(vkCmdCopyImageToBuffer);
    LOAD(vkEndCommandBuffer);
    LOAD(vkQueueSubmit);
    LOAD(vkQueuePresentKHR);
    LOAD(vkQueueWaitIdle);
    LOAD(vkDestroyCommandPool);
    LOAD(vkDestroySemaphore);
    LOAD(vkDestroySwapchainKHR);
    LOAD(vkDestroySurfaceKHR);
    LOAD(vkDestroyDevice);
    LOAD(vkDestroyInstance);
#undef LOAD

    const char *ext[] = {VK_KHR_SURFACE_EXTENSION_NAME, VK_KHR_WAYLAND_SURFACE_EXTENSION_NAME};
    VkInstanceCreateInfo ci = {
        .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
        .enabledExtensionCount = 2,
        .ppEnabledExtensionNames = ext,
    };
    VkInstance instance = VK_NULL_HANDLE;
    VK(vkCreateInstance(&ci, NULL, &instance));
    uint32_t count = 1u;
    VkPhysicalDevice gpu = VK_NULL_HANDLE;
    VkResult vr = vkEnumeratePhysicalDevices(instance, &count, &gpu);
    CHECK((vr == VK_SUCCESS || vr == VK_INCOMPLETE) && count == 1u, "gpu");
    VkPhysicalDeviceMemoryProperties mp;
    vkGetPhysicalDeviceMemoryProperties(gpu, &mp);
    VkQueueFamilyProperties props[32];
    count = 32u;
    vkGetPhysicalDeviceQueueFamilyProperties(gpu, &count, props);
    uint32_t family = 0u;
    while (family < count && !(props[family].queueFlags & VK_QUEUE_GRAPHICS_BIT)) ++family;
    CHECK(family < count, "queue_family");

    float priority = 1.f;
    VkDeviceQueueCreateInfo qci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = family,
        .queueCount = 1,
        .pQueuePriorities = &priority,
    };
    const char *swapchain_ext = VK_KHR_SWAPCHAIN_EXTENSION_NAME;
    VkDeviceCreateInfo dci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1,
        .pQueueCreateInfos = &qci,
        .enabledExtensionCount = 1,
        .ppEnabledExtensionNames = &swapchain_ext,
    };
    VkDevice device = VK_NULL_HANDLE;
    VK(vkCreateDevice(gpu, &dci, NULL, &device));
    VkQueue queue = VK_NULL_HANDLE;
    vkGetDeviceQueue(device, family, 0, &queue);

    VkSurfaceKHR surface = VK_NULL_HANDLE;
    VkWaylandSurfaceCreateInfoKHR wci = {
        .sType = VK_STRUCTURE_TYPE_WAYLAND_SURFACE_CREATE_INFO_KHR,
        .display = win.display,
        .surface = (struct wl_surface *)win.wl_surface,
    };
    VK(vkCreateWaylandSurfaceKHR(instance, &wci, NULL, &surface));

    SingleVkFns fns = {
        .create_swapchain = vkCreateSwapchainKHR,
        .destroy_swapchain = vkDestroySwapchainKHR,
        .get_images = vkGetSwapchainImagesKHR,
        .create_buffer = vkCreateBuffer,
        .destroy_buffer = vkDestroyBuffer,
        .get_buf_req = vkGetBufferMemoryRequirements,
        .alloc_mem = vkAllocateMemory,
        .free_mem = vkFreeMemory,
        .bind_buf = vkBindBufferMemory,
        .map_mem = vkMapMemory,
        .unmap_mem = vkUnmapMemory,
        .queue_wait_idle = vkQueueWaitIdle,
    };
    SingleVkBuffers bufs;
    memset(&bufs, 0, sizeof(bufs));
    single_vk_create_buffers(device, queue, surface, &mp, &fns, win.width, win.height, &bufs);

    VkSemaphoreCreateInfo sem_ci = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    VkSemaphore acquired = VK_NULL_HANDLE, ready = VK_NULL_HANDLE;
    VK(vkCreateSemaphore(device, &sem_ci, NULL, &acquired));
    VK(vkCreateSemaphore(device, &sem_ci, NULL, &ready));
    VkFenceCreateInfo fence_ci = {.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    VkFence frame_fence = VK_NULL_HANDLE;
    VK(vkCreateFence(device, &fence_ci, NULL, &frame_fence));

    VkCommandPoolCreateInfo pool_info = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,
        .queueFamilyIndex = family,
    };
    VkCommandPool pool = VK_NULL_HANDLE;
    VK(vkCreateCommandPool(device, &pool_info, NULL, &pool));
    VkCommandBufferAllocateInfo alloc = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = pool,
        .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
        .commandBufferCount = 1,
    };
    VkCommandBuffer cmd = VK_NULL_HANDLE;
    VK(vkAllocateCommandBuffers(device, &alloc, &cmd));

    uint64_t *qp_samples = (uint64_t *)calloc((size_t)target_frames, sizeof(uint64_t));
    uint64_t *acq_samples = (uint64_t *)calloc((size_t)target_frames, sizeof(uint64_t));
    uint64_t *gpu_samples = (uint64_t *)calloc((size_t)target_frames, sizeof(uint64_t));
    uint64_t *submit_samples = calloc((size_t)target_frames, sizeof(uint64_t));
    CHECK(qp_samples && acq_samples && gpu_samples && submit_samples, "oom");
    int qp_n = 0, acq_n = 0, gpu_n = 0;

    printf("[gfx-scene] mode=single start run_id=%s role=xdg_toplevel window_id=%u width=%d height=%d "
           "target_frames=%d format=%u buffers=%u\n", run_id, win.window_id, win.width, win.height,
           target_frames, (unsigned)VK_FORMAT_B8G8R8A8_UNORM, bufs.image_count);

    int queue_accepted = 0;
    int gpu_completed = 0;
    int readback_verified = 0;
    int readback_distinct = 0;
    int readback_mismatch = 0;
    int present_submitted = 0;
    int resizes = 0;
    uint64_t prev_rb_hash = 0u;
    bool has_prev_rb = false;
    int64_t t0 = now_ms();
    VkPipelineStageFlags stage = VK_PIPELINE_STAGE_TRANSFER_BIT;

    for (int f = 1; f <= target_frames; ++f) {
        CHECK(xdg_window_pump_events(&win, 0), "wayland_dispatch");
        if (win.close_requested) break;
        if (win.resize_pending) {
            single_vk_create_buffers(device, queue, surface, &mp, &fns, win.width, win.height, &bufs);
            win.resize_pending = false;
            resizes++;
        }

        fill_moving_bars_bgra(bufs.staging_mapped, bufs.width, bufs.height, f);
        uint64_t input_hash = scene_fnv1a64(bufs.staging_mapped, (size_t)bufs.buf_sz);
        /* Poison readback buffer before GPU copy so stale data can NEVER match. */
        memset(bufs.readback_mapped, 0xA5, (size_t)bufs.buf_sz);

        uint32_t idx = 0u;
        uint64_t acq_t0 = now_ns();
        VkResult avr = vkAcquireNextImageKHR(device, bufs.chain, 5000000000ull,
                                             acquired, VK_NULL_HANDLE, &idx);
        if (avr == VK_ERROR_OUT_OF_DATE_KHR) {
            single_vk_create_buffers(device, queue, surface, &mp, &fns, win.width, win.height, &bufs);
            resizes++;
            acq_t0 = now_ns();
            avr = vkAcquireNextImageKHR(device, bufs.chain, 5000000000ull,
                                        acquired, VK_NULL_HANDLE, &idx);
        }
        CHECK(avr == VK_SUCCESS || avr == VK_SUBOPTIMAL_KHR, "vkAcquireNextImageKHR");
        uint64_t acq_us = (now_ns() - acq_t0) / 1000ull;
        if (acq_n < target_frames) acq_samples[acq_n++] = acq_us;

        VkCommandBufferBeginInfo begin = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
        VK(vkBeginCommandBuffer(cmd, &begin));
        VkImageMemoryBarrier bar = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
            .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
            .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
            .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            .image = bufs.images[idx],
            .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1},
        };
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                             VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1, &bar);

        VkBufferImageCopy region = {
            .imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
            .imageExtent = {(uint32_t)bufs.width, (uint32_t)bufs.height, 1u},
        };
        vkCmdCopyBufferToImage(cmd, bufs.staging_buf, bufs.images[idx],
                               VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);

        /* Transition rendered image to TRANSFER_SRC and copy ACTUAL GPU image back to readback_buf. */
        bar.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
        bar.dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
        bar.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
        bar.newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT,
                             VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1, &bar);
        vkCmdCopyImageToBuffer(cmd, bufs.images[idx], VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                               bufs.readback_buf, 1, &region);

        bar.srcAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
        bar.dstAccessMask = 0;
        bar.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
        bar.newLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT,
                             VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0, 0, NULL, 0, NULL, 1, &bar);
        VK(vkEndCommandBuffer(cmd));

        VK(vkResetFences(device, 1u, &frame_fence));
        uint64_t gpu_t0 = now_ns();
        VkSubmitInfo submit = {
            .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
            .waitSemaphoreCount = 1,
            .pWaitSemaphores = &acquired,
            .pWaitDstStageMask = &stage,
            .commandBufferCount = 1,
            .pCommandBuffers = &cmd,
            .signalSemaphoreCount = 1,
            .pSignalSemaphores = &ready,
        };
        uint64_t submit_start = now_ns();
        VK(vkQueueSubmit(queue, 1, &submit, frame_fence));
        submit_samples[queue_accepted] = (now_ns() - submit_start) / 1000ull;
        queue_accepted++;

        VK(vkWaitForFences(device, 1u, &frame_fence, VK_TRUE, 5000000000ull));
        uint64_t gpu_us = (now_ns() - gpu_t0) / 1000ull;
        if (gpu_n < target_frames) gpu_samples[gpu_n++] = gpu_us;
        gpu_completed++;

        /* Verify post-GPU readback pixels (never pre-render staging colors). */
        uint64_t rb_hash = scene_fnv1a64(bufs.readback_mapped, (size_t)bufs.buf_sz);
        bool rb_match = (rb_hash == input_hash &&
                         memcmp(bufs.readback_mapped, bufs.staging_mapped, (size_t)bufs.buf_sz) == 0);
        if (rb_match) {
            readback_verified++;
            if (!has_prev_rb || rb_hash != prev_rb_hash) {
                readback_distinct++;
                prev_rb_hash = rb_hash;
                has_prev_rb = true;
            }
        } else {
            readback_mismatch++;
        }

        /* Attach wl_surface.frame callback before QueuePresent triggers wl_surface.commit. */
        xdg_window_request_frame_callback(&win, f);

        uint64_t qp_t0 = now_ns();
        VkPresentInfoKHR present = {
            .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
            .waitSemaphoreCount = 1,
            .pWaitSemaphores = &ready,
            .swapchainCount = 1,
            .pSwapchains = &bufs.chain,
            .pImageIndices = &idx,
        };
        VkResult pvr = vkQueuePresentKHR(queue, &present);
        uint64_t qp_us = (now_ns() - qp_t0) / 1000ull;
        if (pvr == VK_ERROR_OUT_OF_DATE_KHR) {
            win.resize_pending = true;
        } else {
            CHECK(pvr == VK_SUCCESS || pvr == VK_SUBOPTIMAL_KHR, "vkQueuePresentKHR");
            if (pvr == VK_SUBOPTIMAL_KHR) win.resize_pending = true;
            present_submitted++;
            win.mapped = true;
            if (qp_n < target_frames) qp_samples[qp_n++] = qp_us;
        }

        int pump_ms = (win.frame_cb_pending && (f <= 5 || (f % 20) == 0 || f == target_frames)) ? 35 : 0;
        CHECK(xdg_window_pump_events(&win, pump_ms), "wayland_dispatch");

        printf("[gfx-scene] frame_trace seq=%d img=%u generation=%d input_hash=%016" PRIx64
               " readback_hash=%016" PRIx64 " match=%d accepted=1 completed=1 present_vr=%d "
               "acq_us=%" PRIu64 " gpu_us=%" PRIu64 " qp_us=%" PRIu64 "\n",
               f, idx, resizes, input_hash, rb_hash, rb_match ? 1 : 0, (int)pvr, acq_us, gpu_us, qp_us);
        if (f == 1 || f == 2 || f == 10 || (f % 50) == 0 || f == target_frames) {
            printf("[gfx-scene] mode=single frame=%d distinct=%d\n", f, readback_distinct);
        }
    }

    /* Drain any final compositor frame callbacks / output-enter events. */
    for (int i = 0; i < 4 && win.frame_cb_pending; ++i) {
        CHECK(xdg_window_pump_events(&win, 20), "wayland_drain");
    }
    int64_t elapsed = now_ms() - t0;

    uint64_t qp_p50 = 0u, qp_p95 = 0u, qp_max = 0u;
    uint64_t acq_p95 = 0u, gpu_p95 = 0u;
    uint64_t dc_p50 = 0u, dc_p95 = 0u, dc_max = 0u;
    compute_percentiles_us(qp_samples, qp_n, &qp_p50, &qp_p95, &qp_max);
    compute_percentiles_us(acq_samples, acq_n, NULL, &acq_p95, NULL);
    compute_percentiles_us(gpu_samples, gpu_n, NULL, &gpu_p95, NULL);
    uint64_t submit_p95 = 0;
    compute_percentiles_us(submit_samples, queue_accepted, NULL, &submit_p95, NULL);
    compute_percentiles_us(win.disp_cb_us, win.disp_cb_n, &dc_p50, &dc_p95, &dc_max);

    char dc_p50_s[32], dc_p95_s[32], dc_max_s[32];
    if (win.disp_cb_n > 0) {
        snprintf(dc_p50_s, sizeof(dc_p50_s), "%" PRIu64, dc_p50);
        snprintf(dc_p95_s, sizeof(dc_p95_s), "%" PRIu64, dc_p95);
        snprintf(dc_max_s, sizeof(dc_max_s), "%" PRIu64, dc_max);
    } else {
        snprintf(dc_p50_s, sizeof(dc_p50_s), "null");
        snprintf(dc_p95_s, sizeof(dc_p95_s), "null");
        snprintf(dc_max_s, sizeof(dc_max_s), "null");
    }

    VK(vkQueueWaitIdle(queue));
    single_vk_destroy_buffers(device, &fns, &bufs);
    vkDestroyCommandPool(device, pool, NULL);
    vkDestroyFence(device, frame_fence, NULL);
    vkDestroySemaphore(device, ready, NULL);
    vkDestroySemaphore(device, acquired, NULL);
    vkDestroySurfaceKHR(instance, surface, NULL);
    vkDestroyDevice(device, NULL);
    vkDestroyInstance(instance, NULL);
    dlclose(lib);

    const char *exit_state = (readback_mismatch > 0) ? "readback_mismatch"
                             : win.close_requested ? "closed"
                             : present_submitted != target_frames ? "incomplete" : "ok";
    printf("[gfx-scene] window run_id=%s role=xdg_toplevel window_id=%u app_id=%s "
           "width=%d height=%d acked=%d mapped=%d output_entered=%d visible=null resizes=%d closed=%d\n",
           run_id, win.window_id, app_id, win.width, win.height,
           win.acked_count > 0 ? 1 : 0, win.mapped ? 1 : 0,
           win.output_entered ? 1 : 0, resizes,
           win.close_requested ? 1 : 0);
    printf("[gfx-scene] denoms queue_accepted=%d gpu_completed=%d readback_verified=%d "
           "readback_distinct=%d readback_mismatch=%d present_submitted=%d "
           "frame_callbacks=%d display_samples=null\n",
           queue_accepted, gpu_completed, readback_verified,
           readback_distinct, readback_mismatch, present_submitted,
           win.frame_callbacks);
    printf("[gfx-scene] latency qp_n=%d qp_p50_us=%" PRIu64 " qp_p95_us=%" PRIu64
           " qp_max_us=%" PRIu64 " acq_p95_us=%" PRIu64 " gpu_p95_us=%" PRIu64
           " submit_p95_us=%" PRIu64 " disp_cb_n=%d disp_cb_p50_us=%s disp_cb_p95_us=%s disp_cb_max_us=%s\n",
           qp_n, qp_p50, qp_p95, qp_max, acq_p95, gpu_p95, submit_p95,
           win.disp_cb_n, dc_p50_s, dc_p95_s, dc_max_s);
    printf("[gfx-scene] mode=single frames=%d distinct=%d width=%d height=%d "
           "pattern=moving_bars elapsed_ms=%" PRId64 " exit=%s\n",
           readback_verified, readback_distinct, win.width, win.height, elapsed, exit_state);

    bool ok = (!strcmp(exit_state, "ok") && win.acked_count > 0 && win.mapped && readback_verified == target_frames);
    if (ok) {
        printf("GFX_SINGLE_OK %d\n", readback_verified);
    }

    free(qp_samples);
    free(submit_samples);
    free(acq_samples);
    free(gpu_samples);
    xdg_window_destroy(&win);
    return ok ? 0 : 1;
}

int main(int argc, char **argv) {
    setvbuf(stdout, NULL, _IONBF, 0);
    signal(SIGPIPE, SIG_IGN);
    if (argc >= 2 && strcmp(argv[1], "--single") == 0) {
        int frames = 300, width = 256, height = 192;
        const char *run_id = getenv("OE_RUN_ID");
        const char *app_id = "orchestella-gfx-scene";
        for (int i = 2; i < argc; ++i) {
            if (strcmp(argv[i], "--frames") == 0 && i + 1 < argc) {
                frames = atoi(argv[++i]);
            } else if (strncmp(argv[i], "--frames=", 9) == 0) {
                frames = atoi(argv[i] + 9);
            } else if (strcmp(argv[i], "--width") == 0 && i + 1 < argc) {
                width = atoi(argv[++i]);
            } else if (strncmp(argv[i], "--width=", 8) == 0) {
                width = atoi(argv[i] + 8);
            } else if (strcmp(argv[i], "--height") == 0 && i + 1 < argc) {
                height = atoi(argv[++i]);
            } else if (strncmp(argv[i], "--height=", 9) == 0) {
                height = atoi(argv[i] + 9);
            } else if (strcmp(argv[i], "--run-id") == 0 && i + 1 < argc) {
                run_id = argv[++i];
            } else if (strncmp(argv[i], "--run-id=", 9) == 0) {
                run_id = argv[i] + 9;
            } else if (strcmp(argv[i], "--app-id") == 0 && i + 1 < argc) {
                app_id = argv[++i];
            } else if (strncmp(argv[i], "--app-id=", 9) == 0) {
                app_id = argv[i] + 9;
            } else {
                fail("single_args", i);
            }
        }
        return run_single_window(frames, width, height, run_id, app_id);
    }
    CHECK(argc == 3, "args");
    int width = atoi(argv[1]), height = atoi(argv[2]);
    CHECK(width >= 128 && height >= 72 && width <= 8192 && height <= 8192, "dimensions");
    struct wl_surface *wl[2];
    struct wl_display *display = create_surfaces(wl);
    void *lib = dlopen("libvulkan.so.1", RTLD_NOW | RTLD_LOCAL);
    CHECK(lib, "vk_library");
#define LOAD(fn) PFN_##fn fn = dlsym(lib, #fn); CHECK(fn, #fn)
    LOAD(vkCreateInstance);
    LOAD(vkEnumeratePhysicalDevices);
    LOAD(vkGetPhysicalDeviceQueueFamilyProperties);
    LOAD(vkCreateWaylandSurfaceKHR);
    LOAD(vkCreateDevice);
    LOAD(vkGetDeviceQueue);
    LOAD(vkCreateSwapchainKHR);
    LOAD(vkGetSwapchainImagesKHR);
    LOAD(vkCreateSemaphore);
    LOAD(vkCreateCommandPool);
    LOAD(vkAllocateCommandBuffers);
    LOAD(vkAcquireNextImageKHR);
    LOAD(vkBeginCommandBuffer);
    LOAD(vkCmdPipelineBarrier);
    LOAD(vkCmdClearColorImage);
    LOAD(vkEndCommandBuffer);
    LOAD(vkQueueSubmit);
    LOAD(vkQueuePresentKHR);
    LOAD(vkQueueWaitIdle);
    LOAD(vkDestroyCommandPool);
    LOAD(vkDestroySemaphore);
    LOAD(vkDestroySwapchainKHR);
    LOAD(vkDestroySurfaceKHR);
    LOAD(vkDestroyDevice);
    LOAD(vkDestroyInstance);
#undef LOAD
    const char *ext[] = {VK_KHR_SURFACE_EXTENSION_NAME, VK_KHR_WAYLAND_SURFACE_EXTENSION_NAME};
    VkInstanceCreateInfo ci = {.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
        .enabledExtensionCount = 2, .ppEnabledExtensionNames = ext};
    VkInstance instance;
    VK(vkCreateInstance(&ci, NULL, &instance));
    uint32_t count = 1;
    VkPhysicalDevice gpu;
    VkResult vr = vkEnumeratePhysicalDevices(instance, &count, &gpu);
    CHECK((vr == VK_SUCCESS || vr == VK_INCOMPLETE) && count == 1, "gpu");
    VkQueueFamilyProperties props[32];
    count = 32;
    vkGetPhysicalDeviceQueueFamilyProperties(gpu, &count, props);
    uint32_t family = 0;
    while (family < count && !(props[family].queueFlags & VK_QUEUE_GRAPHICS_BIT)) ++family;
    CHECK(family < count, "queue_family");
    float priority = 1.f;
    VkDeviceQueueCreateInfo qci = {.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = family, .queueCount = 1, .pQueuePriorities = &priority};
    const char *swapchain = VK_KHR_SWAPCHAIN_EXTENSION_NAME;
    VkDeviceCreateInfo dci = {.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1, .pQueueCreateInfos = &qci,
        .enabledExtensionCount = 1, .ppEnabledExtensionNames = &swapchain};
    VkDevice device;
    VK(vkCreateDevice(gpu, &dci, NULL, &device));
    VkQueue queue;
    vkGetDeviceQueue(device, family, 0, &queue);
    VkSurfaceKHR surfaces[2];
    VkSwapchainKHR chains[2];
    VkImage images[2][8];
    VkSemaphore acquired[2], ready;
    VkSemaphoreCreateInfo sem = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    VK(vkCreateSemaphore(device, &sem, NULL, &ready));
    for (int i = 0; i < 2; ++i) {
        VkWaylandSurfaceCreateInfoKHR wci = {.sType = VK_STRUCTURE_TYPE_WAYLAND_SURFACE_CREATE_INFO_KHR,
            .display = display, .surface = wl[i]};
        VK(vkCreateWaylandSurfaceKHR(instance, &wci, NULL, &surfaces[i]));
        VkSwapchainCreateInfoKHR sci = {.sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR,
            .surface = surfaces[i], .minImageCount = 3, .imageFormat = VK_FORMAT_B8G8R8A8_UNORM,
            .imageColorSpace = VK_COLOR_SPACE_SRGB_NONLINEAR_KHR, .imageExtent = {256, 192},
            .imageArrayLayers = 1, .imageUsage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
            .preTransform = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR, .compositeAlpha = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR,
            .presentMode = VK_PRESENT_MODE_FIFO_KHR, .clipped = VK_TRUE};
        VK(vkCreateSwapchainKHR(device, &sci, NULL, &chains[i]));
        count = 8;
        VK(vkGetSwapchainImagesKHR(device, chains[i], &count, images[i]));
        VK(vkCreateSemaphore(device, &sem, NULL, &acquired[i]));
    }
    VkCommandPoolCreateInfo pool_info = {.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT, .queueFamilyIndex = family};
    VkCommandPool pool;
    VK(vkCreateCommandPool(device, &pool_info, NULL, &pool));
    VkCommandBufferAllocateInfo alloc = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = pool, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = 1};
    VkCommandBuffer cmd;
    VK(vkAllocateCommandBuffers(device, &alloc, &cmd));
    VkClearColorValue colors[2] = {{{1, 0, 0, 1}}, {{0, 0, 1, 1}}};
    VkPipelineStageFlags stages[2] = {VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT};
    int peer = open_layers();
    unsigned frames = 0;
    for (int step = 1; step <= 4; ++step) {
        publish(peer, step, width, height);
        int64_t end = now_ms() + 1800;
        do {
            uint32_t indices[2];
            VkCommandBufferBeginInfo begin = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
            VK(vkBeginCommandBuffer(cmd, &begin));
            for (int i = 0; i < 2; ++i) {
                VK(vkAcquireNextImageKHR(device, chains[i], UINT64_MAX, acquired[i], VK_NULL_HANDLE, &indices[i]));
                VkImageMemoryBarrier bar = {.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
                    .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                    .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT, .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
                    .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, .image = images[i][indices[i]],
                    .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}};
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                                     0, 0, NULL, 0, NULL, 1, &bar);
                vkCmdClearColorImage(cmd, bar.image, bar.newLayout, &colors[i], 1, &bar.subresourceRange);
                bar.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
                bar.dstAccessMask = 0;
                bar.oldLayout = bar.newLayout;
                bar.newLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                                     0, 0, NULL, 0, NULL, 1, &bar);
            }
            VK(vkEndCommandBuffer(cmd));
            VkSubmitInfo submit = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
                .waitSemaphoreCount = 2, .pWaitSemaphores = acquired, .pWaitDstStageMask = stages,
                .commandBufferCount = 1, .pCommandBuffers = &cmd,
                .signalSemaphoreCount = 1, .pSignalSemaphores = &ready};
            VK(vkQueueSubmit(queue, 1, &submit, VK_NULL_HANDLE));
            VkPresentInfoKHR present = {.sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
                .waitSemaphoreCount = 1, .pWaitSemaphores = &ready,
                .swapchainCount = 2, .pSwapchains = chains, .pImageIndices = indices};
            VK(vkQueuePresentKHR(queue, &present));
            VK(vkQueueWaitIdle(queue));
            ++frames;
            usleep(25000);
        } while (now_ms() < end);
    }
    publish(peer, 5, width, height);
    usleep(1000000);
    close(peer);
    vkDestroyCommandPool(device, pool, NULL);
    vkDestroySemaphore(device, ready, NULL);
    for (int i = 0; i < 2; ++i) {
        vkDestroySemaphore(device, acquired[i], NULL);
        vkDestroySwapchainKHR(device, chains[i], NULL);
        vkDestroySurfaceKHR(instance, surfaces[i], NULL);
    }
    vkDestroyDevice(device, NULL);
    vkDestroyInstance(instance, NULL);
    printf("GFX_WAYLAND_OK %u\n", frames);
    return 0;
}
#endif /* GFX_SCENE_TEST */
