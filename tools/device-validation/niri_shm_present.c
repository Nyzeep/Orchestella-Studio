/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Opt-in, one-window Smithay/Winit presenter. Some Mesa Wayland swrast
 * loaders attach an all-zero wl_shm buffer when Gallium is Zink. Keep the
 * real EGL window, context, swap and synchronization on a private, roleless
 * surface. Send GLES readback to the original Winit surface. No X11, Android
 * overlay, private wl_egl_window fields or changes to the system libraries. */
#define _GNU_SOURCE
#define EGL_NO_X11
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <dlfcn.h>
#include <errno.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

#if defined(__aarch64__)
#define SYSTEM_LIB "/usr/lib/aarch64-linux-gnu/"
#elif defined(__x86_64__)
#define SYSTEM_LIB "/usr/lib/x86_64-linux-gnu/"
#else
#error This test adapter requires a Debian arm64 or amd64 runtime.
#endif

typedef __eglMustCastToProperFunctionPointerType Proc;
static void *egl, *wegl, *wl;
static Proc (*get_proc)(const char *);
static void *(*marshal)(void *, uint32_t, const void *, uint32_t, uint32_t, ...);
static void *(*new_queue)(void *), *(*wrap)(void *);
static void (*destroy_queue)(void *), (*destroy_wrap)(void *), (*destroy_proxy)(void *);
static void (*set_queue)(void *, void *);
static int (*roundtrip)(void *, void *), (*flush)(void *);
static int (*dispatch_pending)(void *, void *);
static uint32_t (*proxy_id)(void *);
static const void *callback_if;
static int (*listen)(void *, void (**)(void), void *);
static const void *registry_if, *compositor_if, *surface_if, *shm_if, *pool_if, *buffer_if;
static pthread_once_t once = PTHREAD_ONCE_INIT;
static bool loaded;

static void load_api(void) {
    egl = dlopen(SYSTEM_LIB "libEGL.so.1", RTLD_NOW | RTLD_LOCAL);
    wl = dlopen("libwayland-client.so.0", RTLD_NOW | RTLD_LOCAL);
    if (!egl || !wl) return;
    get_proc = dlsym(egl, "eglGetProcAddress");
    if (!get_proc) return;
#define LOAD(field, name) if (!(field = dlsym(wl, #name))) return
    LOAD(marshal, wl_proxy_marshal_flags);
    LOAD(new_queue, wl_display_create_queue);
    LOAD(destroy_queue, wl_event_queue_destroy);
    LOAD(wrap, wl_proxy_create_wrapper);
    LOAD(destroy_wrap, wl_proxy_wrapper_destroy);
    LOAD(destroy_proxy, wl_proxy_destroy);
    LOAD(set_queue, wl_proxy_set_queue);
    LOAD(roundtrip, wl_display_roundtrip_queue);
    LOAD(flush, wl_display_flush);
    LOAD(dispatch_pending, wl_display_dispatch_queue_pending);
    LOAD(proxy_id, wl_proxy_get_id);
    LOAD(callback_if, wl_callback_interface);
    LOAD(listen, wl_proxy_add_listener);
    LOAD(registry_if, wl_registry_interface);
    LOAD(compositor_if, wl_compositor_interface);
    LOAD(surface_if, wl_surface_interface);
    LOAD(shm_if, wl_shm_interface);
    LOAD(pool_if, wl_shm_pool_interface);
    LOAD(buffer_if, wl_buffer_interface);
#undef LOAD
    loaded = true;
}

static bool init(void) {
    pthread_once(&once, load_api);
    return loaded;
}

/* Winit creates, resizes and presents its single window on the event thread. */
static _Thread_local struct {
    void *display, *queue, *shm, *compositor, *target, *hidden, *window;
    EGLSurface surface;
    bool reported, mixed;
    void *frame;
    unsigned seq, frame_seq;
} win;

static void global(void *unused, void *registry, uint32_t name, const char *type, uint32_t version) {
    (void)unused;
    if (!version) return;
    if (!win.compositor && !strcmp(type, "wl_compositor"))
        win.compositor = marshal(registry, 0, compositor_if, 1, 0, name, type, 1u, NULL);
    if (!win.shm && !strcmp(type, "wl_shm"))
        win.shm = marshal(registry, 0, shm_if, 1, 0, name, type, 1u, NULL);
}

static void removed(void *data, void *registry, uint32_t name) {
    (void)data; (void)registry; (void)name;
}

static void release_window(void) {
    if (win.frame) destroy_proxy(win.frame);
    if (win.hidden) marshal(win.hidden, 0, NULL, 1, 1); /* wl_surface.destroy */
    if (win.shm) destroy_proxy(win.shm);
    if (win.compositor) destroy_proxy(win.compositor);
    if (win.queue) destroy_queue(win.queue);
    void *display = win.display;
    memset(&win, 0, sizeof(win));
    win.display = display;
}

static bool create_hidden_surface(void) {
    win.queue = new_queue(win.display);
    if (!win.queue) return false;
    void *wrapper = wrap(win.display);
    if (!wrapper) return false;
    set_queue(wrapper, win.queue);
    void *registry = marshal(wrapper, 1, registry_if, 1, 0, NULL);
    destroy_wrap(wrapper);
    if (!registry) return false;
    static void (*listeners[])(void) = {(void (*)(void))global, (void (*)(void))removed};
    bool ok = listen(registry, listeners, NULL) == 0 &&
              roundtrip(win.display, win.queue) >= 0 && win.shm && win.compositor;
    destroy_proxy(registry);
    if (!ok) return false;
    win.hidden = marshal(win.compositor, 0, surface_if, 1, 0, NULL);
    return win.hidden != NULL;
}

void *wl_egl_window_create(void *target, int width, int height) {
    if (!init() || !target || !win.display || win.window) return NULL;
    /* Winit may open wayland-egl *after* initializing EGL. Opening the
     * system SONAME earlier would make its dlopen skip our private alias. */
    if (!wegl) wegl = dlopen(SYSTEM_LIB "libwayland-egl.so.1", RTLD_NOW | RTLD_LOCAL);
    if (!wegl) return NULL;
    void *(*create)(void *, int, int) = dlsym(wegl, "wl_egl_window_create");
    if (!create || !create_hidden_surface() || !(win.window = create(win.hidden, width, height))) {
        release_window();
        return NULL;
    }
    win.target = target;
    fprintf(stderr, "[uml-vk] presenter=window\n");
    return win.window;
}

void wl_egl_window_destroy(void *window) {
    if (window != win.window || !window) return;
    void (*destroy)(void *) = dlsym(wegl, "wl_egl_window_destroy");
    if (destroy) destroy(window);
    release_window();
}

void wl_egl_window_resize(void *window, int w, int h, int x, int y) {
    if (window != win.window || !window) return;
    void (*resize)(void *, int, int, int, int) = dlsym(wegl, "wl_egl_window_resize");
    if (resize) resize(window, w, h, x, y);
}

void wl_egl_window_get_attached_size(void *window, int *w, int *h) {
    if (window != win.window || !window) return;
    void (*size)(void *, int *, int *) = dlsym(wegl, "wl_egl_window_get_attached_size");
    if (size) size(window, w, h);
}

EGLDisplay eglGetPlatformDisplay(EGLenum platform, void *native, const EGLAttrib *attrs) {
    if (!init()) return EGL_NO_DISPLAY;
    PFNEGLGETPLATFORMDISPLAYPROC call = dlsym(egl, "eglGetPlatformDisplay");
    if (platform == EGL_PLATFORM_WAYLAND_KHR && !win.window) win.display = native;
    return call ? call(platform, native, attrs) : EGL_NO_DISPLAY;
}

static EGLDisplay platform_ext(EGLenum platform, void *native, const EGLint *attrs) {
    PFNEGLGETPLATFORMDISPLAYEXTPROC call = (PFNEGLGETPLATFORMDISPLAYEXTPROC)get_proc("eglGetPlatformDisplayEXT");
    if (platform == EGL_PLATFORM_WAYLAND_KHR && !win.window) win.display = native;
    return call ? call(platform, native, attrs) : EGL_NO_DISPLAY;
}

static EGLSurface window_ext(EGLDisplay d, EGLConfig config, void *window, const EGLint *attrs) {
    PFNEGLCREATEPLATFORMWINDOWSURFACEEXTPROC call =
        (PFNEGLCREATEPLATFORMWINDOWSURFACEEXTPROC)get_proc("eglCreatePlatformWindowSurfaceEXT");
    if (!call || window != win.window || !window) return EGL_NO_SURFACE;
    win.surface = call(d, config, window, attrs);
    return win.surface;
}

EGLSurface eglCreateWindowSurface(EGLDisplay d, EGLConfig c, EGLNativeWindowType window, const EGLint *a) {
    if (!init() || !window || (void *)window != win.window) return EGL_NO_SURFACE;
    PFNEGLCREATEWINDOWSURFACEPROC call = dlsym(egl, "eglCreateWindowSurface");
    win.surface = call ? call(d, c, window, a) : EGL_NO_SURFACE;
    return win.surface;
}

static bool env_flag_on(const char *name) {
    const char *v = getenv(name);
    return v && v[0] == '1' && v[1] == '\0';
}

/* The private Winit adapter publishes WL_SHM_FORMAT_ARGB8888. A compositor
 * advertising ARGB2101010 makes Smithay prefer RGB10_A2, where alpha 0.5
 * is already 2/3 before GL_UNSIGNED_BYTE readback. Offer matching configs
 * at negotiation time, so Smithay retries its own 8-bit request. Do not
 * replace a requested config or reinterpret pixels after rendering. */
EGLBoolean eglChooseConfig(EGLDisplay d, const EGLint *attrs, EGLConfig *out,
                           EGLint capacity, EGLint *count) {
    if (!init()) return EGL_FALSE;
    PFNEGLCHOOSECONFIGPROC choose = dlsym(egl, "eglChooseConfig");
    PFNEGLGETCONFIGATTRIBPROC query = dlsym(egl, "eglGetConfigAttrib");
    if (!choose || !query) return EGL_FALSE;
    if (!win.display || !count || capacity < 0 || env_flag_on("OE_PRESENT_NATIVE_CONFIG"))
        return choose(d, attrs, out, capacity, count);
    EGLint available = 0;
    if (!choose(d, attrs, NULL, 0, &available)) return EGL_FALSE;
    *count = 0;
    if (!available) return EGL_TRUE;
    if (available < 0 || available > 4096) return EGL_FALSE;
    EGLConfig *configs = calloc((size_t)available, sizeof(*configs));
    if (!configs) return EGL_FALSE;
    EGLint n = 0;
    EGLBoolean ok = choose(d, attrs, configs, available, &n);
    const EGLint bits[] = {EGL_RED_SIZE, EGL_GREEN_SIZE, EGL_BLUE_SIZE, EGL_ALPHA_SIZE};
    for (int i = 0; ok && i < n && (!out || *count < capacity); ++i) {
        bool compatible = true;
        for (unsigned k = 0; k < 4; ++k) {
            EGLint size = 0;
            ok = query(d, configs[i], bits[k], &size);
            if (!ok || size != 8) {
                compatible = false;
                break;
            }
        }
        if (compatible) {
            if (out) out[*count] = configs[i];
            ++*count;
        }
    }
    free(configs);
    return ok;
}

/* Compare before the CPU flip/swizzle. Only the original RGBA buffer is presented.
 * The repeat distinguishes order-dependent changes from a stable format difference. */
static bool compare_reads(const uint8_t *rgba, int w, int h, PFNGLREADPIXELSPROC read_fn,
                          PFNGLGETINTEGERVPROC query, PFNGLGETERRORPROC error) {
    const GLenum bgra = 0x80e1; /* GL_BGRA_EXT */
    GLint format = 0, type = 0;
    query(GL_IMPLEMENTATION_COLOR_READ_FORMAT, &format);
    query(GL_IMPLEMENTATION_COLOR_READ_TYPE, &type);
    if (format != (GLint)bgra || type != GL_UNSIGNED_BYTE) {
        fprintf(stderr, "[uml-vk] presenter_reads seq=%u unsupported=%x,%x\n",
                win.seq + 1u, (unsigned)format, (unsigned)type);
        return false;
    }
    uint8_t *other = malloc((size_t)w * h * 4);
    if (!other) return false;
    unsigned blue[3] = {0}, diff[2] = {0};
    int bx = -1, by = -1, dx = -1, dy = -1;
    for (int pass = 0; pass < 2; ++pass) {
        read_fn(0, 0, w, h, pass ? GL_RGBA : bgra, GL_UNSIGNED_BYTE, other);
        if (error() != GL_NO_ERROR) { free(other); return false; }
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                size_t i = ((size_t)(h - 1 - y) * w + x) * 4;
                const uint8_t *a = rgba + i, *b = other + i;
                unsigned r = b[pass ? 0 : 2], g = b[1], z = b[pass ? 2 : 0];
                if (!pass && a[0] == 38 && a[1] == 38 && a[2] == 255) {
                    ++blue[0];
                    if (bx < 0) { bx = x; by = y; }
                }
                if (r == 38 && g == 38 && z == 255) ++blue[pass + 1];
                if (a[0] != r || a[1] != g || a[2] != z || a[3] != b[3]) {
                    ++diff[pass];
                    if (!pass && dx < 0) { dx = x; dy = y; }
                }
            }
        }
    }
    free(other);
    fprintf(stderr, "[uml-vk] presenter_reads seq=%u blue=%u,%u,%u diff=%u repeat_diff=%u "
            "first_blue=%d,%d first_diff=%d,%d\n", win.seq + 1u, blue[0], blue[1], blue[2],
            diff[0], diff[1], bx, by, dx, dy);
    return true;
}

static bool read_pixels(uint8_t *data, int w, int h) {
#define GL(name) __typeof__(&name) name = (void *)get_proc(#name)
    GL(glGetIntegerv); GL(glBindFramebuffer); GL(glPixelStorei); GL(glBindBuffer);
    GL(glReadPixels); GL(glGetError); GL(glFinish);
#undef GL
    if (!glGetIntegerv || !glBindFramebuffer || !glPixelStorei || !glBindBuffer ||
        !glReadPixels || !glGetError) return false;
    /* Isolated L3 diagnostic only (default OFF): flush queued Zink draws before readback. */
    if (env_flag_on("OE_PRESENT_GL_FINISH") && glFinish) glFinish();
    GLint previous[6];
    const GLenum params[] = {GL_PACK_ALIGNMENT, GL_PACK_ROW_LENGTH, GL_PACK_SKIP_PIXELS, GL_PACK_SKIP_ROWS};
    glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &previous[0]);
    glGetIntegerv(GL_PIXEL_PACK_BUFFER_BINDING, &previous[1]);
    glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);
    glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
    if (win.seq == 0 && env_flag_on("OE_PRESENT_TRACE_REGIONS")) {
        GLint bits[4] = {0};
        glGetIntegerv(GL_RED_BITS, &bits[0]);
        glGetIntegerv(GL_GREEN_BITS, &bits[1]);
        glGetIntegerv(GL_BLUE_BITS, &bits[2]);
        glGetIntegerv(GL_ALPHA_BITS, &bits[3]);
        fprintf(stderr, "[uml-vk] presenter_config rgba=%d,%d,%d,%d\n",
                bits[0], bits[1], bits[2], bits[3]);
    }
    for (unsigned i = 0; i < 4; ++i) {
        glGetIntegerv(params[i], &previous[i + 2]);
        glPixelStorei(params[i], i ? 0 : 4);
    }
    glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, data);
    bool valid = win.seq >= 64u || !env_flag_on("OE_PRESENT_COMPARE_READS") ||
                 (glGetError() == GL_NO_ERROR &&
                  compare_reads(data, w, h, glReadPixels, glGetIntegerv, glGetError));
    for (unsigned i = 0; i < 4; ++i) glPixelStorei(params[i], previous[i + 2]);
    glBindBuffer(GL_PIXEL_PACK_BUFFER, previous[1]);
    glBindFramebuffer(GL_READ_FRAMEBUFFER, previous[0]);
    if (glGetError() != GL_NO_ERROR || !valid) return false;
    /* Bottom-up RGBA to top-down ARGB8888 in a single pass. */
    uint32_t *pixels = (uint32_t *)data;
    for (int y = 0; y < (h + 1) / 2; y++) {
        uint32_t *top = pixels + y * w, *bottom = pixels + (h - 1 - y) * w;
        for (int x = 0; x < w; x++) {
            uint32_t a = top[x], b = bottom[x];
            top[x] = (b & 0xff00ff00u) | ((b & 255u) << 16) | ((b >> 16) & 255u);
            bottom[x] = (a & 0xff00ff00u) | ((a & 255u) << 16) | ((a >> 16) & 255u);
        }
    }
    return true;
}

static void frame_done(void *unused, void *cb, uint32_t time_ms) {
    (void)unused; (void)time_ms;
    if (cb == win.frame) {
        fprintf(stderr, "[uml-vk] presenter_done surface=%u seq=%u\n", proxy_id(win.target), win.frame_seq);
        win.frame = NULL;
    }
    destroy_proxy(cb);
}

/* Request a callback on the actual Winit target. Never wait for it in the
 * render loop, and never count a hidden EGL callback as output evidence. */
static bool request_frame(void) {
    if (win.frame) return true;
    void *wrapper = wrap(win.target);
    if (!wrapper) return false;
    set_queue(wrapper, win.queue);
    win.frame = marshal(wrapper, 3, callback_if, 1, 0, NULL);
    destroy_wrap(wrapper);
    static void (*listener[])(void) = {(void (*)(void))frame_done};
    win.frame_seq = win.seq;
    return win.frame && listen(win.frame, listener, NULL) == 0;
}

static EGLBoolean draw_window(EGLDisplay d, EGLSurface surface, const EGLint *damage, EGLint count,
                              const char *swap_name) {
    if (!init() || !win.window || surface != win.surface || !surface) return EGL_FALSE;
    PFNEGLGETCURRENTSURFACEPROC current = dlsym(egl, "eglGetCurrentSurface");
    PFNEGLQUERYSURFACEPROC query = dlsym(egl, "eglQuerySurface");
    PFNEGLSWAPINTERVALPROC interval = dlsym(egl, "eglSwapInterval");
    int w, h;
    if (!current || !query || !interval || current(EGL_READ) != surface || current(EGL_DRAW) != surface ||
        !query(d, surface, EGL_WIDTH, &w) || !query(d, surface, EGL_HEIGHT, &h) ||
        w <= 0 || h <= 0 || w > 4096 || h > 4096 || !interval(d, 0)) return EGL_FALSE;
    int bytes = w * h * 4;
    int fd = memfd_create("nested-frame", MFD_CLOEXEC);
    if (fd < 0) return EGL_FALSE;
    void *data = ftruncate(fd, bytes) == 0 ? mmap(NULL, bytes, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0)
                                           : MAP_FAILED;
    if (!win.reported) fprintf(stderr, "[uml-vk] presenter=reading\n");
    bool ok = data != MAP_FAILED && read_pixels(data, w, h);
    bool mixed = false;
    uint64_t hash = ((uint64_t)0xcbf29ce4u << 32) | 0x84222325u;
    if (ok && (!win.mixed || win.seq < 64u)) {
        const uint32_t *pixels = data;
        /* Fixed grid so a resize of a uniform frame isn't a pixel change. */
        for (int k = 0; k < 1024; ++k) {
            int i = ((k / 32) * h / 32) * w + (k % 32) * w / 32;
            hash = (hash ^ (pixels[i] & 0xffffffu)) * 1099511628211ull;
            if ((pixels[i] ^ pixels[0]) & 0xffffffu) mixed = true;
        }
    }
    if (ok && env_flag_on("OE_PRESENT_TRACE_REGIONS") && win.seq < 64u) {
        const uint32_t *pixels = data;
        unsigned c_2626ff = 0, c_132613 = 0, c_a626a6 = 0, c_dc5cdc = 0;
        unsigned c_dcefdc = 0, c_bf40bf = 0, c_36267e = 0, c_f5e53e = 0, chroma = 0;
        int first_x = -1, first_y = -1;
        for (int y = 0; y < h; ++y) {
            const uint32_t *row = pixels + (size_t)y * (size_t)w;
            for (int x = 0; x < w; ++x) {
                uint32_t rgb = row[x] & 0xffffffu;
                unsigned r = (rgb >> 16) & 255u, g = (rgb >> 8) & 255u, b = rgb & 255u;
                if (r != g || g != b) {
                    ++chroma;
                    if (first_x < 0) { first_x = x; first_y = y; }
                }
                switch (rgb) {
                case 0x2626ffu: ++c_2626ff; break;
                case 0x132613u: ++c_132613; break;
                case 0xa626a6u: ++c_a626a6; break;
                case 0xdc5cdcu: ++c_dc5cdc; break;
                case 0xdcefdcu: ++c_dcefdc; break;
                case 0xbf40bfu: ++c_bf40bf; break;
                case 0x36267eu: ++c_36267e; break;
                case 0xf5e53eu: ++c_f5e53e; break;
                default: break;
                }
            }
        }
        fprintf(stderr,
                "[uml-vk] presenter_diag seq=%u w=%d h=%d hash=%016llx "
                "c_2626ff=%u c_132613=%u c_a626a6=%u c_dc5cdc=%u c_dcefdc=%u "
                "c_bf40bf=%u c_36267e=%u c_f5e53e=%u chroma=%u first_xy=%d,%d\n",
                win.seq + 1u, w, h, (unsigned long long)hash,
                c_2626ff, c_132613, c_a626a6, c_dc5cdc, c_dcefdc,
                c_bf40bf, c_36267e, c_f5e53e, chroma, first_x, first_y);
    }
    if (data != MAP_FAILED) munmap(data, bytes);
    if (ok && !win.reported) fprintf(stderr, "[uml-vk] presenter=swapping\n");
    if (ok && swap_name) {
        PFNEGLSWAPBUFFERSWITHDAMAGEKHRPROC swap = (PFNEGLSWAPBUFFERSWITHDAMAGEKHRPROC)get_proc(swap_name);
        ok = swap && swap(d, surface, damage, count);
    } else if (ok) {
        PFNEGLSWAPBUFFERSPROC swap = dlsym(egl, "eglSwapBuffers");
        ok = swap && swap(d, surface);
    }
    void *pool = ok ? marshal(win.shm, 0, pool_if, 1, 0, NULL, fd, bytes) : NULL;
    close(fd);
    if (!pool) return EGL_FALSE;
    void *buf = marshal(pool, 0, buffer_if, 1, 0, NULL, 0, w, h, w * 4, 0u);
    marshal(pool, 1, NULL, 1, 1);
    if (!buf) return EGL_FALSE;
    ++win.seq;
    if (dispatch_pending(win.display, win.queue) < 0 || (win.seq <= 64u && !request_frame())) {
        marshal(buf, 0, NULL, 1, 1);
        return EGL_FALSE;
    }
    marshal(win.target, 1, NULL, 1, 0, buf, 0, 0);
    marshal(win.target, 2, NULL, 1, 0, 0, 0, INT32_MAX, INT32_MAX);
    marshal(win.target, 6, NULL, 1, 0);
    /* Never overwrite a busy image. Each commit owns a new immutable memfd. */
    marshal(buf, 0, NULL, 1, 1);
    if (flush(win.display) < 0 && errno != EAGAIN) return EGL_FALSE;
    if (!win.reported) fprintf(stderr, "[uml-vk] presenter=readback\n");
    if (win.seq <= 64u) {
        fprintf(stderr, "[uml-vk] presenter_commit surface=%u seq=%u width=%d height=%d hash=%016llx\n",
                proxy_id(win.target), win.seq, w, h, (unsigned long long)hash);
    }
    if (!win.reported || (mixed && !win.mixed))
        fprintf(stderr, "[uml-vk] presenter=%s\n", mixed ? "mixed" : "flat");
    win.mixed |= mixed;
    win.reported = true;
    return EGL_TRUE;
}

static EGLBoolean present(EGLDisplay d, EGLSurface s, const EGLint *damage, EGLint count, const char *name) {
    EGLBoolean result = draw_window(d, s, damage, count, name);
    if (!result) fprintf(stderr, "[uml-vk] presenter=failed\n");
    return result;
}

EGLBoolean eglSwapBuffers(EGLDisplay d, EGLSurface s) { return present(d, s, NULL, 0, NULL); }
static EGLBoolean damage_ext(EGLDisplay d, EGLSurface s, const EGLint *r, EGLint n) {
    return present(d, s, r, n, "eglSwapBuffersWithDamageEXT");
}
static EGLBoolean damage_khr(EGLDisplay d, EGLSurface s, const EGLint *r, EGLint n) {
    return present(d, s, r, n, "eglSwapBuffersWithDamageKHR");
}

/* Timed niri-only control. Smithay uploads one static unit strip and
 * instances damage rectangles. Rotate its vertex order by 90 degrees so the
 * shared edge changes from TL-BR to BL-TR. Same corners, winding, primitive
 * count and instance attributes. No shader, scissor or attachment edits. */
static void GL_APIENTRY quad_buffer_data(GLenum target, GLsizeiptr size, const void *data, GLenum usage) {
    static const GLfloat unit[] = {1, 0, 0, 0, 1, 1, 0, 1};
    static const GLfloat rotated[] = {0, 0, 0, 1, 1, 0, 1, 1};
    PFNGLBUFFERDATAPROC upload = (PFNGLBUFFERDATAPROC)get_proc("glBufferData");
    if (target == GL_ARRAY_BUFFER && usage == GL_STATIC_DRAW && size == (GLsizeiptr)sizeof(unit)
            && data && !memcmp(data, unit, sizeof(unit))) {
        data = rotated;
        fprintf(stderr, "[uml-vk] presenter_quad diagonal=flipped\n");
    }
    upload(target, size, data, usage);
}

/* Niri 26.04 uses a fixed four-sample integral. Its induction variable
 * never appears in the body. Emit that same body four times in order to
 * isolate Zink's loop lowering, without approximating the shadow. The two
 * fingerprints identify the actual base and DEBUG_FLAGS source uploads,
 * not an arbitrary program with a similar loop. */
static void GL_APIENTRY shadow_shader_source(GLuint shader, GLsizei count,
        const GLchar *const *strings, const GLint *lengths) {
    PFNGLSHADERSOURCEPROC upload = (PFNGLSHADERSOURCEPROC)get_proc("glShaderSource");
    if (count == 1 && strings && strings[0] && lengths &&
            (lengths[0] == 4969 || lengths[0] == 4989)) {
        const char *s = strings[0];
        const size_t n = (size_t)lengths[0];
        uint64_t hash = UINT64_C(14695981039346656037);
        for (size_t i = 0; i < n; ++i)
            hash = (hash ^ (uint8_t)s[i]) * UINT64_C(1099511628211);
        bool debug = n == 4989;
        const uint64_t expected = debug ? UINT64_C(0x4e46845f589cdc18)  /* FNV-1a debug source hash */
                                        : UINT64_C(0x717b5908851f5605); /* FNV-1a base source hash */
        static const char header[] = "for (int i = 0; i < 4; i++) ";
        if (hash == expected) {
            const char *loop = memmem(s, n, header, sizeof(header) - 1);
            const char *body = loop ? loop + sizeof(header) - 1 : NULL;
            const char *end = body && body < s + n && *body == '{'
                ? memchr(body, '}', (size_t)(s + n - body)) : NULL;
            if (end) {
                ++end;
                GLint bytes = (GLint)(end - body);
                const GLchar *chunks[] = {s, body, body, body, body, end};
                const GLint sizes[] = {(GLint)(loop - s), bytes, bytes, bytes, bytes, (GLint)(s + n - end)};
                upload(shader, 6, chunks, sizes);
                fprintf(stderr, "[uml-vk] presenter_shadow samples=4 variant=%s\n", debug ? "debug" : "base");
                return;
            }
        }
    }
    upload(shader, count, strings, lengths);
}

Proc eglGetProcAddress(const char *name) {
    if (!init() || !name) return NULL;
    if (!strcmp(name, "eglGetProcAddress")) return (Proc)eglGetProcAddress;
    if (!strcmp(name, "eglChooseConfig")) return (Proc)eglChooseConfig;
    Proc real = get_proc(name);
    if (!real) return NULL;
    if (!strcmp(name, "glShaderSource") && env_flag_on("OE_PRESENT_COMPARE_READS") &&
            env_flag_on("OE_PRESENT_SHADOW_UNROLL") && !env_flag_on("OE_PRESENT_FLIP_DIAGONAL"))
        return (Proc)shadow_shader_source;
    if (!strcmp(name, "glBufferData") && env_flag_on("OE_PRESENT_COMPARE_READS") &&
            env_flag_on("OE_PRESENT_FLIP_DIAGONAL")) return (Proc)quad_buffer_data;
    if (!strcmp(name, "eglGetPlatformDisplay")) return (Proc)eglGetPlatformDisplay;
    if (!strcmp(name, "eglGetPlatformDisplayEXT")) return (Proc)platform_ext;
    if (!strcmp(name, "eglCreatePlatformWindowSurfaceEXT")) return (Proc)window_ext;
    if (!strcmp(name, "eglSwapBuffers")) return (Proc)eglSwapBuffers;
    if (!strcmp(name, "eglSwapBuffersWithDamageEXT")) return (Proc)damage_ext;
    if (!strcmp(name, "eglSwapBuffersWithDamageKHR")) return (Proc)damage_khr;
    return real;
}
