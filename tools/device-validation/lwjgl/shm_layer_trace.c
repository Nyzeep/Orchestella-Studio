/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Opt-in EGL/Wayland-SHM layer tracer for WindowProbe diagnostics.
 *
 * Never loaded by default; place in a private directory under LD_LIBRARY_PATH
 * (symlinked as libEGL.so.1 / libwayland-egl.so.1 / libwayland-egl.so) or pass
 * via LD_PRELOAD when running an isolated test session.
 *
 * Modes (OE_TRACE_MODE):
 *   observe (default): pass through real Wayland EGL surface and log frame
 *     generation, backbuffer digest, swapInterval, and swap entry/exit timing.
 *   present: bind EGL to a private roleless surface with explicit
 *     eglSwapInterval(d, 0) to avoid blocking forever on wl_callback.done
 *     (the w1 deadlock pattern), read back RGBA pixels, and commit an
 *     immutable memfd wl_buffer while logging wl_shm_precommit, wl_shm_commit,
 *     wl_callback_done, and wl_buffer_release. */
#define _GNU_SOURCE
#define EGL_NO_X11
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <dlfcn.h>
#include <errno.h>
#include <limits.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

#if defined(__aarch64__)
#define SYSTEM_LIB "/usr/lib/aarch64-linux-gnu/"
#elif defined(__x86_64__)
#define SYSTEM_LIB "/usr/lib/x86_64-linux-gnu/"
#else
#error Unsupported architecture for shm_layer_trace.
#endif

typedef __eglMustCastToProperFunctionPointerType Proc;
static void *g_egl, *g_wegl, *g_wl;
static Proc (*g_get_proc)(const char *);
static void *(*g_marshal)(void *, uint32_t, const void *, uint32_t, uint32_t, ...);
static void *(*g_new_queue)(void *), *(*g_wrap)(void *);
static void (*g_destroy_queue)(void *), (*g_destroy_wrap)(void *), (*g_destroy_proxy)(void *);
static void (*g_set_queue)(void *, void *);
static int (*g_roundtrip)(void *, void *), (*g_flush)(void *);
static int (*g_dispatch_pending)(void *, void *);
static uint32_t (*g_proxy_id)(void *);
static void *(*g_proxy_display)(void *);
static int (*g_listen)(void *, void (**)(void), void *);
static const void *g_cb_if, *g_reg_if, *g_comp_if, *g_surf_if, *g_shm_if, *g_pool_if, *g_buf_if;
static pthread_once_t g_wl_once = PTHREAD_ONCE_INIT;
static pthread_once_t g_egl_once = PTHREAD_ONCE_INIT;
static bool g_wl_loaded, g_egl_loaded;

static int64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static bool present_mode(void) {
    const char *m = getenv("OE_TRACE_MODE");
    return m && strcmp(m, "present") == 0;
}

static void load_wl(void) {
    g_wl = dlopen("libwayland-client.so.0", RTLD_NOW | RTLD_LOCAL);
    if (!g_wl) return;
#define LOAD(dst, sym) if (!(dst = dlsym(g_wl, #sym))) return
    LOAD(g_marshal, wl_proxy_marshal_flags);
    LOAD(g_new_queue, wl_display_create_queue);
    LOAD(g_destroy_queue, wl_event_queue_destroy);
    LOAD(g_wrap, wl_proxy_create_wrapper);
    LOAD(g_destroy_wrap, wl_proxy_wrapper_destroy);
    LOAD(g_destroy_proxy, wl_proxy_destroy);
    LOAD(g_set_queue, wl_proxy_set_queue);
    LOAD(g_roundtrip, wl_display_roundtrip_queue);
    LOAD(g_flush, wl_display_flush);
    LOAD(g_dispatch_pending, wl_display_dispatch_queue_pending);
    LOAD(g_proxy_id, wl_proxy_get_id);
    LOAD(g_proxy_display, wl_proxy_get_display);
    LOAD(g_listen, wl_proxy_add_listener);
    LOAD(g_cb_if, wl_callback_interface);
    LOAD(g_reg_if, wl_registry_interface);
    LOAD(g_comp_if, wl_compositor_interface);
    LOAD(g_surf_if, wl_surface_interface);
    LOAD(g_shm_if, wl_shm_interface);
    LOAD(g_pool_if, wl_shm_pool_interface);
    LOAD(g_buf_if, wl_buffer_interface);
#undef LOAD
    g_wl_loaded = true;
}

/* Load the real system libEGL.so.1 ONLY from egl* entrypoints (never from
 * wl_egl_window_create). Opening SYSTEM_LIB/libEGL.so.1 earlier registers
 * SONAME "libEGL.so.1" in glibc's link map before GLFW calls dlopen("libEGL.so.1"),
 * causing GLFW to bypass our eglSwapBuffers and eglSwapInterval(0) hooks and
 * deadlock frame 2 on wl_callback.done (the S2-R01 w1 120s timeout root cause). */
static void load_egl(void) {
    g_egl = dlopen(SYSTEM_LIB "libEGL.so.1", RTLD_NOW | RTLD_LOCAL);
    if (!g_egl) return;
    g_get_proc = dlsym(g_egl, "eglGetProcAddress");
    if (!g_get_proc) return;
    g_egl_loaded = true;
}

static bool init_wl(void) {
    pthread_once(&g_wl_once, load_wl);
    return g_wl_loaded;
}

static bool init(void) {
    if (!init_wl()) return false;
    pthread_once(&g_egl_once, load_egl);
    return g_egl_loaded;
}

typedef struct PendingEvent PendingEvent;
struct PendingEvent {
    unsigned gen;
    uint32_t surface_id;
    uint32_t buffer_id;
    int64_t commit_ms;
    void *proxy;
    bool is_callback;
    PendingEvent *prev;
    PendingEvent *next;
};

typedef struct {
    void *display, *queue, *shm, *compositor, *target, *hidden, *window;
    EGLSurface surface;
    PendingEvent *pending;
    int swap_interval;
    unsigned gen;
    bool using_hidden;
} TraceState;

static _Thread_local TraceState g_state;

static void emit_json(const char *msg) {
    fprintf(stderr, "OE_FRAME_LAYER %s\n", msg);
    fflush(stderr);
}

static uint64_t fnv1a64(const void *buf, size_t n) {
    const uint8_t *p = (const uint8_t *)buf;
    uint64_t h = ((uint64_t)0xcbf29ce4u << 32) | 0x84222325u;
    for (size_t i = 0; i < n; ++i) h = (h ^ p[i]) * UINT64_C(0x100000001b3);
    return h;
}

static void on_global(void *data, void *reg, uint32_t name, const char *iface, uint32_t ver) {
    (void)data;
    if (!ver) return;
    if (!g_state.compositor && !strcmp(iface, "wl_compositor"))
        g_state.compositor = g_marshal(reg, 0, g_comp_if, 1, 0, name, iface, 1u, NULL);
    if (!g_state.shm && !strcmp(iface, "wl_shm"))
        g_state.shm = g_marshal(reg, 0, g_shm_if, 1, 0, name, iface, 1u, NULL);
}

static void on_remove(void *data, void *reg, uint32_t name) {
    (void)data; (void)reg; (void)name;
}

static void track_pending(PendingEvent *ev, void *proxy, bool is_callback) {
    ev->proxy = proxy;
    ev->is_callback = is_callback;
    ev->prev = NULL;
    ev->next = g_state.pending;
    if (g_state.pending) g_state.pending->prev = ev;
    g_state.pending = ev;
}

static void untrack_and_free_pending(PendingEvent *ev) {
    if (!ev) return;
    if (ev->prev) ev->prev->next = ev->next;
    else if (g_state.pending == ev) g_state.pending = ev->next;
    if (ev->next) ev->next->prev = ev->prev;
    ev->prev = NULL;
    ev->next = NULL;
    ev->proxy = NULL;
    free(ev);
}

static void destroy_pending_proxy(void *proxy, bool is_callback) {
    if (!proxy) return;
    if (is_callback) {
        g_destroy_proxy(proxy);
    } else {
        /* WL_BUFFER_DESTROY opcode=0, WL_MARSHAL_FLAG_DESTROY=1 */
        g_marshal(proxy, 0, NULL, 1, 1);
    }
}

static void on_frame_done(void *data, void *cb, uint32_t cb_time) {
    PendingEvent *ev = (PendingEvent *)data;
    if (ev) {
        char buf[256];
        snprintf(buf, sizeof(buf),
                 "{\"gen\":%u,\"layer\":\"wl_callback_done\",\"surface\":%u,"
                 "\"callbackTimeMs\":%u,\"elapsedMs\":%lld}",
                 ev->gen, ev->surface_id, cb_time, (long long)(now_ms() - ev->commit_ms));
        emit_json(buf);
        untrack_and_free_pending(ev);
    }
    g_destroy_proxy(cb);
}

static void on_buffer_release(void *data, void *wl_buf) {
    PendingEvent *ev = (PendingEvent *)data;
    if (ev) {
        char buf[256];
        snprintf(buf, sizeof(buf),
                 "{\"gen\":%u,\"layer\":\"wl_buffer_release\",\"surface\":%u,"
                 "\"buffer\":%u,\"elapsedMs\":%lld}",
                 ev->gen, ev->surface_id, ev->buffer_id, (long long)(now_ms() - ev->commit_ms));
        emit_json(buf);
        untrack_and_free_pending(ev);
    }
    g_destroy_proxy(wl_buf);
}

static void release_state(void) {
    if (g_state.display && g_state.queue && g_dispatch_pending) {
        (void)g_dispatch_pending(g_state.display, g_state.queue);
        /* The compositor may retain the last buffer until unmap. Ask for a
         * real release while the target is alive. Proxy cleanup is not proof. */
        if (g_state.using_hidden && g_state.target && g_state.pending) {
            g_marshal(g_state.target, 1, NULL, 1, 0, NULL, 0, 0);
            g_marshal(g_state.target, 6, NULL, 1, 0);
            (void)g_roundtrip(g_state.display, g_state.queue);
        }
    }
    while (g_state.pending) {
        PendingEvent *ev = g_state.pending;
        void *proxy = ev->proxy;
        bool is_cb = ev->is_callback;
        untrack_and_free_pending(ev);
        destroy_pending_proxy(proxy, is_cb);
    }
    if (g_state.hidden) g_marshal(g_state.hidden, 0, NULL, 1, 1);
    if (g_state.shm) g_destroy_proxy(g_state.shm);
    if (g_state.compositor) g_destroy_proxy(g_state.compositor);
    if (g_state.queue) g_destroy_queue(g_state.queue);
    memset(&g_state, 0, sizeof(g_state));
    g_state.swap_interval = 1;
}

static bool setup_hidden(void) {
    g_state.queue = g_new_queue(g_state.display);
    if (!g_state.queue) return false;
    void *wrap = g_wrap(g_state.display);
    if (!wrap) return false;
    g_set_queue(wrap, g_state.queue);
    void *reg = g_marshal(wrap, 1, g_reg_if, 1, 0, NULL);
    g_destroy_wrap(wrap);
    if (!reg) return false;
    static void (*listeners[])(void) = {(void (*)(void))on_global, (void (*)(void))on_remove};
    bool ok = g_listen(reg, listeners, NULL) == 0 &&
              g_roundtrip(g_state.display, g_state.queue) >= 0 &&
              g_state.shm && g_state.compositor;
    g_destroy_proxy(reg);
    if (!ok) return false;
    g_state.hidden = g_marshal(g_state.compositor, 0, g_surf_if, 1, 0, NULL);
    return g_state.hidden != NULL;
}

static int frame_mismatches(unsigned gen, int w, int h, const uint32_t *argb) {
    if (w != 960 || h != 540 || (gen != 1u && gen != 2u)) return -1;
    uint32_t fg = (gen == 1u) ? 0x0000ff00u : 0x00ff0000u;
    uint32_t bg = 0x000000ffu;
    int errors = 0;
    for (int y = 0; y < h; ++y) {
        int row = 59 - y / 9;
        int margin = (row >= 6 && row < 54) ? (6 + (row - 5) / 2) * 16 : (w / 2);
        const uint32_t *line = argb + (size_t)y * (size_t)w;
        for (int x = 0; x < w; ++x) {
            uint32_t exp_rgb = (x >= margin && x < w - margin) ? fg : bg;
            if ((line[x] & 0x00ffffffu) != exp_rgb) ++errors;
        }
    }
    return errors;
}

static bool read_argb_buffer(unsigned gen, int w, int h, uint8_t *dst,
                             uint64_t *hash_out, int *nonzero_out, int *mismatches_out) {
#define GLFN(n) __typeof__(&n) n = (void *)g_get_proc(#n)
    GLFN(glGetIntegerv); GLFN(glBindFramebuffer); GLFN(glPixelStorei);
    GLFN(glBindBuffer); GLFN(glReadPixels); GLFN(glGetError);
#undef GLFN
    if (!glGetIntegerv || !glBindFramebuffer || !glPixelStorei ||
        !glBindBuffer || !glReadPixels || !glGetError) return false;
    GLint prev_fb = 0, prev_pbo = 0, prev_align = 4;
    glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &prev_fb);
    glGetIntegerv(GL_PIXEL_PACK_BUFFER_BINDING, &prev_pbo);
    glGetIntegerv(GL_PACK_ALIGNMENT, &prev_align);
    glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);
    glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
    glPixelStorei(GL_PACK_ALIGNMENT, 4);
    glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, dst);
    GLenum err = glGetError();
    glPixelStorei(GL_PACK_ALIGNMENT, prev_align);
    glBindBuffer(GL_PIXEL_PACK_BUFFER, prev_pbo);
    glBindFramebuffer(GL_READ_FRAMEBUFFER, prev_fb);
    if (err != GL_NO_ERROR) return false;
    uint32_t *px = (uint32_t *)dst;
    int nonzero = 0;
    for (int i = 0; i < w * h; ++i) {
        if ((px[i] & 0x00ffffffu) != 0u) ++nonzero;
    }
    /* Flip vertically and swizzle RGBA -> ARGB8888 (WL_SHM_FORMAT_ARGB8888 = 0). */
    for (int y = 0; y < (h + 1) / 2; ++y) {
        uint32_t *top = px + (size_t)y * w;
        uint32_t *bot = px + (size_t)(h - 1 - y) * w;
        for (int x = 0; x < w; ++x) {
            uint32_t a = top[x], b = bot[x];
            top[x] = (b & 0xff00ff00u) | ((b & 255u) << 16) | ((b >> 16) & 255u);
            bot[x] = (a & 0xff00ff00u) | ((a & 255u) << 16) | ((a >> 16) & 255u);
        }
    }
    *hash_out = fnv1a64(dst, (size_t)w * h * 4u);
    *nonzero_out = nonzero;
    *mismatches_out = frame_mismatches(gen, w, h, px);
    return true;
}

void *wl_egl_window_create(void *target, int width, int height) {
    if (!init_wl() || !target) return NULL;
    if (!g_wegl) g_wegl = dlopen(SYSTEM_LIB "libwayland-egl.so.1", RTLD_NOW | RTLD_LOCAL);
    if (!g_wegl) return NULL;
    void *(*create)(void *, int, int) = dlsym(g_wegl, "wl_egl_window_create");
    if (!create) return NULL;
    release_state();
    g_state.display = g_proxy_display(target);
    g_state.target = target;
    if (present_mode()) {
        if (!g_state.display || !setup_hidden()) {
            release_state();
            return NULL;
        }
        g_state.window = create(g_state.hidden, width, height);
        g_state.using_hidden = (g_state.window != NULL);
    } else {
        g_state.window = create(target, width, height);
        g_state.using_hidden = false;
    }
    if (!g_state.window) {
        release_state();
        return NULL;
    }
    char msg[256];
    snprintf(msg, sizeof(msg),
             "{\"layer\":\"egl_window_create\",\"mode\":\"%s\",\"targetSurface\":%u,"
             "\"usingHidden\":%s,\"width\":%d,\"height\":%d}",
             present_mode() ? "present" : "observe",
             g_proxy_id(target), g_state.using_hidden ? "true" : "false", width, height);
    emit_json(msg);
    return g_state.window;
}

void wl_egl_window_destroy(void *window) {
    if (!g_wegl || !window) return;
    void (*destroy)(void *) = dlsym(g_wegl, "wl_egl_window_destroy");
    if (destroy) destroy(window);
    if (window == g_state.window) release_state();
}

void wl_egl_window_resize(void *window, int w, int h, int x, int y) {
    if (!g_wegl || !window) return;
    void (*resize)(void *, int, int, int, int) = dlsym(g_wegl, "wl_egl_window_resize");
    if (resize) resize(window, w, h, x, y);
}

void wl_egl_window_get_attached_size(void *window, int *w, int *h) {
    if (!g_wegl || !window) return;
    void (*size)(void *, int *, int *) = dlsym(g_wegl, "wl_egl_window_get_attached_size");
    if (size) size(window, w, h);
}

EGLBoolean eglSwapInterval(EGLDisplay d, EGLint interval) {
    if (!init()) return EGL_FALSE;
    PFNEGLSWAPINTERVALPROC real = dlsym(g_egl, "eglSwapInterval");
    EGLBoolean ok = real ? real(d, interval) : EGL_FALSE;
    if (ok) g_state.swap_interval = interval;
    return ok;
}

EGLSurface eglCreateWindowSurface(EGLDisplay d, EGLConfig c, EGLNativeWindowType w, const EGLint *a) {
    if (!init()) return EGL_NO_SURFACE;
    PFNEGLCREATEWINDOWSURFACEPROC real = dlsym(g_egl, "eglCreateWindowSurface");
    EGLSurface s = real ? real(d, c, w, a) : EGL_NO_SURFACE;
    if ((void *)w == g_state.window) g_state.surface = s;
    return s;
}

static EGLSurface create_plat_ext(EGLDisplay d, EGLConfig c, void *w, const EGLint *a) {
    PFNEGLCREATEPLATFORMWINDOWSURFACEEXTPROC real =
        (PFNEGLCREATEPLATFORMWINDOWSURFACEEXTPROC)g_get_proc("eglCreatePlatformWindowSurfaceEXT");
    EGLSurface s = real ? real(d, c, w, a) : EGL_NO_SURFACE;
    if (w == g_state.window) g_state.surface = s;
    return s;
}

EGLSurface eglCreatePlatformWindowSurface(EGLDisplay d, EGLConfig c, void *w, const EGLAttrib *a) {
    if (!init()) return EGL_NO_SURFACE;
    PFNEGLCREATEPLATFORMWINDOWSURFACEPROC real = dlsym(g_egl, "eglCreatePlatformWindowSurface");
    EGLSurface s = real ? real(d, c, w, a) : EGL_NO_SURFACE;
    if (w == g_state.window) g_state.surface = s;
    return s;
}

static EGLBoolean trace_swap(EGLDisplay d, EGLSurface s, const EGLint *damage, EGLint count, const char *damage_fn) {
    if (!init()) return EGL_FALSE;
    PFNEGLQUERYSURFACEPROC query = dlsym(g_egl, "eglQuerySurface");
    PFNEGLSWAPINTERVALPROC interval_fn = dlsym(g_egl, "eglSwapInterval");
    PFNEGLSWAPBUFFERSPROC real_swap = dlsym(g_egl, "eglSwapBuffers");
    int w = 0, h = 0;
    if (!query || !real_swap || !query(d, s, EGL_WIDTH, &w) || !query(d, s, EGL_HEIGHT, &h) ||
        w <= 0 || h <= 0 || w > 4096 || h > 4096) {
        return EGL_FALSE;
    }
    unsigned gen = ++g_state.gen;
    int64_t t0 = now_ms();
    char msg[512];
    if (g_state.using_hidden && s == g_state.surface && g_state.shm && g_state.target) {
        /* Guard against the w1 deadlock: never wait for wl_callback.done on a roleless surface. */
        if (g_state.swap_interval != 0 && interval_fn && interval_fn(d, 0)) {
            g_state.swap_interval = 0;
        }
        int bytes = w * h * 4;
        int fd = memfd_create("oe-layer-trace", MFD_CLOEXEC);
        void *data = (fd >= 0 && ftruncate(fd, bytes) == 0)
            ? mmap(NULL, (size_t)bytes, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0) : MAP_FAILED;
        uint64_t hash = 0;
        int nonzero = 0;
        int mismatches = -1;
        bool ok = (data != MAP_FAILED) && read_argb_buffer(gen, w, h, data, &hash, &nonzero, &mismatches);
        if (data != MAP_FAILED) munmap(data, (size_t)bytes);
        snprintf(msg, sizeof(msg),
                 "{\"gen\":%u,\"layer\":\"wl_shm_precommit\",\"surface\":%u,\"format\":0,"
                 "\"width\":%d,\"height\":%d,\"stride\":%d,\"offset\":0,\"bytes\":%d,"
                 "\"fnv1a64\":\"%016llx\",\"nonzeroPixels\":%d,\"allBlack\":%s,"
                 "\"mismatches\":%d,\"ok\":%s}",
                 gen, g_proxy_id(g_state.target), w, h, w * 4, bytes,
                 (unsigned long long)hash, nonzero, nonzero == 0 ? "true" : "false",
                 ok ? mismatches : -1, ok ? "true" : "false");
        emit_json(msg);
        if (!ok) {
            if (fd >= 0) close(fd);
            return EGL_FALSE;
        }
        snprintf(msg, sizeof(msg),
                 "{\"gen\":%u,\"layer\":\"swap_wait\",\"surface\":%u,\"usingHidden\":true,"
                 "\"swapInterval\":%d,\"phase\":\"enter\"}",
                 gen, g_proxy_id(g_state.target), g_state.swap_interval);
        emit_json(msg);
        EGLBoolean sr = damage_fn
            ? ((PFNEGLSWAPBUFFERSWITHDAMAGEKHRPROC)g_get_proc(damage_fn))(d, s, damage, count)
            : real_swap(d, s);
        snprintf(msg, sizeof(msg),
                 "{\"gen\":%u,\"layer\":\"swap_wait\",\"surface\":%u,\"usingHidden\":true,"
                 "\"swapInterval\":%d,\"phase\":\"exit\",\"ok\":%s,\"elapsedMs\":%lld}",
                 gen, g_proxy_id(g_state.target), g_state.swap_interval,
                 sr ? "true" : "false", (long long)(now_ms() - t0));
        emit_json(msg);
        if (!sr) { close(fd); return EGL_FALSE; }
        void *pool = g_marshal(g_state.shm, 0, g_pool_if, 1, 0, NULL, fd, bytes);
        close(fd);
        if (!pool) return EGL_FALSE;
        void *buf = g_marshal(pool, 0, g_buf_if, 1, 0, NULL, 0, w, h, w * 4, 0u);
        g_marshal(pool, 1, NULL, 1, 1);
        if (!buf) return EGL_FALSE;
        if (g_dispatch_pending(g_state.display, g_state.queue) < 0) {
            g_marshal(buf, 0, NULL, 1, 1);
            return EGL_FALSE;
        }
        int64_t commit_ms = now_ms();
        uint32_t sid = g_proxy_id(g_state.target);
        uint32_t bid = g_proxy_id(buf);
        PendingEvent *rel_ev = calloc(1, sizeof(*rel_ev));
        if (!rel_ev) {
            destroy_pending_proxy(buf, false);
            return EGL_FALSE;
        } else {
            *rel_ev = (PendingEvent){gen, sid, bid, commit_ms, NULL, false, NULL, NULL};
            static void (*buf_listeners[])(void) = {(void (*)(void))on_buffer_release};
            if (g_listen(buf, buf_listeners, rel_ev) == 0) {
                track_pending(rel_ev, buf, false);
            } else {
                free(rel_ev);
                destroy_pending_proxy(buf, false);
                return EGL_FALSE;
            }
        }
        void *wrap = g_wrap(g_state.target);
        if (wrap) {
            g_set_queue(wrap, g_state.queue);
            void *cb = g_marshal(wrap, 3, g_cb_if, 1, 0, NULL);
            g_destroy_wrap(wrap);
            if (cb) {
                PendingEvent *cb_ev = calloc(1, sizeof(*cb_ev));
                if (cb_ev) {
                    *cb_ev = (PendingEvent){gen, sid, bid, commit_ms, NULL, true, NULL, NULL};
                    static void (*cb_listeners[])(void) = {(void (*)(void))on_frame_done};
                    if (g_listen(cb, cb_listeners, cb_ev) == 0) {
                        track_pending(cb_ev, cb, true);
                    } else {
                        free(cb_ev);
                        destroy_pending_proxy(cb, true);
                    }
                } else {
                    destroy_pending_proxy(cb, true);
                }
            }
        }
        g_marshal(g_state.target, 1, NULL, 1, 0, buf, 0, 0);
        g_marshal(g_state.target, 2, NULL, 1, 0, 0, 0, INT32_MAX, INT32_MAX);
        g_marshal(g_state.target, 6, NULL, 1, 0);
        int fr = g_flush(g_state.display);
        snprintf(msg, sizeof(msg),
                 "{\"gen\":%u,\"layer\":\"wl_shm_commit\",\"surface\":%u,\"buffer\":%u,"
                 "\"format\":0,\"width\":%d,\"height\":%d,\"stride\":%d,\"offset\":0,\"bytes\":%d,"
                 "\"timestampMs\":%lld,\"flushOk\":%s}",
                 gen, sid, bid, w, h, w * 4, bytes, (long long)commit_ms,
                 fr >= 0 ? "true" : "false");
        emit_json(msg);
        /* Optional capture window for an independent compositor observer.
         * Holding only the green generation cannot turn a missing frame into a pass. */
        if (fr >= 0 && gen == 1 && getenv("OE_TRACE_HOLD_FIRST") &&
            strcmp(getenv("OE_TRACE_HOLD_FIRST"), "1") == 0) {
            fprintf(stderr, "OE_WINDOW_FIRST_COMMITTED\n");
            fflush(stderr);
            sleep(3);
        }
        return fr >= 0 ? EGL_TRUE : EGL_FALSE;
    }

    /* Observe mode: leave real Mesa Wayland EGL surface untouched and measure swap wait. */
    snprintf(msg, sizeof(msg),
             "{\"gen\":%u,\"layer\":\"swap_wait\",\"surface\":%u,\"usingHidden\":false,"
             "\"surfaceMatched\":%s,\"swapInterval\":%d,\"phase\":\"enter\"}",
             gen, g_state.target ? g_proxy_id(g_state.target) : 0u,
             s == g_state.surface ? "true" : "false", g_state.swap_interval);
    emit_json(msg);
    EGLBoolean ok = damage_fn
        ? ((PFNEGLSWAPBUFFERSWITHDAMAGEKHRPROC)g_get_proc(damage_fn))(d, s, damage, count)
        : real_swap(d, s);
    snprintf(msg, sizeof(msg),
             "{\"gen\":%u,\"layer\":\"swap_wait\",\"surface\":%u,\"usingHidden\":false,"
             "\"swapInterval\":%d,\"phase\":\"exit\",\"ok\":%s,\"elapsedMs\":%lld}",
             gen, g_state.target ? g_proxy_id(g_state.target) : 0u,
             g_state.swap_interval, ok ? "true" : "false", (long long)(now_ms() - t0));
    emit_json(msg);
    return ok;
}

EGLBoolean eglSwapBuffers(EGLDisplay d, EGLSurface s) {
    return trace_swap(d, s, NULL, 0, NULL);
}

static EGLBoolean trace_damage_ext(EGLDisplay d, EGLSurface s, const EGLint *r, EGLint n) {
    return trace_swap(d, s, r, n, "eglSwapBuffersWithDamageEXT");
}

static EGLBoolean trace_damage_khr(EGLDisplay d, EGLSurface s, const EGLint *r, EGLint n) {
    return trace_swap(d, s, r, n, "eglSwapBuffersWithDamageKHR");
}

Proc eglGetProcAddress(const char *name) {
    if (!init() || !name) return NULL;
    if (!strcmp(name, "eglGetProcAddress")) return (Proc)eglGetProcAddress;
    if (!strcmp(name, "eglCreatePlatformWindowSurfaceEXT")) return (Proc)create_plat_ext;
    if (!strcmp(name, "eglCreatePlatformWindowSurface")) return (Proc)eglCreatePlatformWindowSurface;
    if (!strcmp(name, "eglSwapBuffers")) return (Proc)eglSwapBuffers;
    if (!strcmp(name, "eglSwapInterval")) return (Proc)eglSwapInterval;
    if (!strcmp(name, "eglSwapBuffersWithDamageEXT")) return (Proc)trace_damage_ext;
    if (!strcmp(name, "eglSwapBuffersWithDamageKHR")) return (Proc)trace_damage_khr;
    return g_get_proc(name);
}

#define FWD(ret, fn, args, call) \
    ret fn args { if (!init()) return (ret)0; __typeof__(&fn) f = dlsym(g_egl, #fn); return f ? f call : (ret)0; }
FWD(EGLBoolean, eglChooseConfig, (EGLDisplay d, const EGLint *a, EGLConfig *c, EGLint cap, EGLint *n), (d, a, c, cap, n))
FWD(EGLBoolean, eglGetConfigAttrib, (EGLDisplay d, EGLConfig c, EGLint a, EGLint *v), (d, c, a, v))
FWD(EGLBoolean, eglGetConfigs, (EGLDisplay d, EGLConfig *c, EGLint a, EGLint *v), (d, c, a, v))
FWD(EGLDisplay, eglGetDisplay, (EGLNativeDisplayType d), (d))
FWD(EGLDisplay, eglGetPlatformDisplay, (EGLenum p, void *n, const EGLAttrib *a), (p, n, a))
FWD(EGLint, eglGetError, (void), ())
FWD(EGLBoolean, eglInitialize, (EGLDisplay d, EGLint *a, EGLint *b), (d, a, b))
FWD(EGLBoolean, eglTerminate, (EGLDisplay d), (d))
FWD(EGLBoolean, eglBindAPI, (EGLenum api), (api))
FWD(EGLContext, eglCreateContext, (EGLDisplay d, EGLConfig c, EGLContext s, const EGLint *a), (d, c, s, a))
FWD(EGLBoolean, eglDestroySurface, (EGLDisplay d, EGLSurface s), (d, s))
FWD(EGLBoolean, eglDestroyContext, (EGLDisplay d, EGLContext ctx), (d, ctx))
FWD(EGLBoolean, eglMakeCurrent, (EGLDisplay d, EGLSurface a, EGLSurface b, EGLContext ctx), (d, a, b, ctx))
FWD(const char *, eglQueryString, (EGLDisplay d, EGLint n), (d, n))
