/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Guest ARM64 Wayland SHM dirty-rect capturer & virtual input daemon for Orchestella.
 *
 * Uses lazy dlopen("libwayland-client.so.0", RTLD_NOW | RTLD_LOCAL) so the binary
 * has ZERO hard DT_NEEDED dependency on libwayland-client.so.0.
 * Captures outputs via zwlr_screencopy_manager_v1 (v3, fallback v2/v1),
 * writes coherent RGBA8888 frames into the 3-slot USHM v1 ring via pwrite(),
 * and injects pointer/keyboard/UTF-8 input via zwlr_virtual_pointer_v1 and
 * zwp_virtual_keyboard_v1. */

#define _GNU_SOURCE

#include "uml_shm_capture_core.h"
#include "uml_shm_proto.h"

#include <ctype.h>
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001u
#endif

/* -------------------------------------------------------------------------
 * Wayland C ABI declarations (zero build-time dependency on wayland-client.h)
 * ------------------------------------------------------------------------- */
struct wl_display;
struct wl_proxy;
struct wl_registry;
struct wl_shm;
struct wl_shm_pool;
struct wl_buffer;
struct wl_output;
struct wl_seat;
struct zwlr_screencopy_manager_v1;
struct zwlr_screencopy_frame_v1;
struct zwlr_virtual_pointer_manager_v1;
struct zwlr_virtual_pointer_v1;
struct zwp_virtual_keyboard_manager_v1;
struct zwp_virtual_keyboard_v1;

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

typedef int32_t wl_fixed_t;
static inline wl_fixed_t wl_fixed_from_int(int32_t i) {
    return i * 256;
}

/* Core Wayland opcodes */
#define WL_DISPLAY_GET_REGISTRY_OP       1u
#define WL_REGISTRY_BIND_OP              0u
#define WL_SHM_CREATE_POOL_OP            0u
#define WL_SHM_POOL_CREATE_BUFFER_OP     0u
#define WL_SHM_POOL_DESTROY_OP           1u
#define WL_BUFFER_DESTROY_OP             0u

/* zwlr_screencopy_manager_v1 opcodes */
#define ZWLR_SCREENCOPY_MGR_CAPTURE_OUTPUT_OP 0u
#define ZWLR_SCREENCOPY_MGR_DESTROY_OP        2u

/* zwlr_screencopy_frame_v1 opcodes */
#define ZWLR_SCREENCOPY_FRAME_COPY_OP             0u
#define ZWLR_SCREENCOPY_FRAME_DESTROY_OP          1u
#define ZWLR_SCREENCOPY_FRAME_COPY_WITH_DAMAGE_OP 2u
#define ZWLR_SCREENCOPY_FLAG_Y_INVERT             1u

/* zwlr_virtual_pointer_manager_v1 opcodes */
#define ZWLR_VPTR_MGR_CREATE_OP             0u
#define ZWLR_VPTR_MGR_DESTROY_OP            1u
#define ZWLR_VPTR_MGR_CREATE_WITH_OUTPUT_OP 2u

/* zwlr_virtual_pointer_v1 opcodes */
#define ZWLR_VPTR_MOTION_OP          0u
#define ZWLR_VPTR_MOTION_ABS_OP      1u
#define ZWLR_VPTR_BUTTON_OP          2u
#define ZWLR_VPTR_AXIS_OP            3u
#define ZWLR_VPTR_FRAME_OP           4u
#define ZWLR_VPTR_AXIS_SOURCE_OP     5u
#define ZWLR_VPTR_AXIS_STOP_OP       6u
#define ZWLR_VPTR_AXIS_DISCRETE_OP   7u
#define ZWLR_VPTR_DESTROY_OP         8u

#define WL_POINTER_BUTTON_STATE_RELEASED 0u
#define WL_POINTER_BUTTON_STATE_PRESSED  1u
#define WL_POINTER_AXIS_VERTICAL_SCROLL   0u
#define WL_POINTER_AXIS_HORIZONTAL_SCROLL 1u
#define WL_POINTER_AXIS_SOURCE_WHEEL      0u

/* Linux input-event-codes.h mouse buttons */
#define LINUX_BTN_LEFT   0x110u /* 272 */
#define LINUX_BTN_RIGHT  0x111u /* 273 */
#define LINUX_BTN_MIDDLE 0x112u /* 274 */

/* zwp_virtual_keyboard_manager_v1 / zwp_virtual_keyboard_v1 opcodes */
#define ZWP_VKBD_MGR_CREATE_OP   0u
#define ZWP_VKBD_KEYMAP_OP       0u
#define ZWP_VKBD_KEY_OP          1u
#define ZWP_VKBD_MODIFIERS_OP    2u
#define ZWP_VKBD_DESTROY_OP      3u
#define WL_KEYBOARD_KEYMAP_XKB_V1 1u

typedef struct wl_display *(*PFN_wl_display_connect)(const char *);
typedef void (*PFN_wl_display_disconnect)(struct wl_display *);
typedef int (*PFN_wl_display_get_fd)(struct wl_display *);
typedef int (*PFN_wl_display_get_error)(struct wl_display *);
typedef int (*PFN_wl_display_roundtrip)(struct wl_display *);
typedef int (*PFN_wl_display_dispatch_pending)(struct wl_display *);
typedef int (*PFN_wl_display_prepare_read)(struct wl_display *);
typedef int (*PFN_wl_display_read_events)(struct wl_display *);
typedef void (*PFN_wl_display_cancel_read)(struct wl_display *);
typedef int (*PFN_wl_display_flush)(struct wl_display *);
typedef struct wl_proxy *(*PFN_wl_proxy_marshal_constructor)(
    struct wl_proxy *, uint32_t, const struct wl_interface *, ...);
typedef struct wl_proxy *(*PFN_wl_proxy_marshal_constructor_versioned)(
    struct wl_proxy *, uint32_t, const struct wl_interface *, uint32_t, ...);
typedef void (*PFN_wl_proxy_marshal)(struct wl_proxy *, uint32_t, ...);
typedef void (*PFN_wl_proxy_destroy)(struct wl_proxy *);
typedef int (*PFN_wl_proxy_add_listener)(struct wl_proxy *, void (**)(void), void *);
typedef uint32_t (*PFN_wl_proxy_get_version)(struct wl_proxy *);

typedef struct WlApi {
    void *lib;
    PFN_wl_display_connect                     display_connect;
    PFN_wl_display_disconnect                  display_disconnect;
    PFN_wl_display_get_fd                      display_get_fd;
    PFN_wl_display_get_error                   display_get_error;
    PFN_wl_display_roundtrip                   display_roundtrip;
    PFN_wl_display_dispatch_pending            display_dispatch_pending;
    PFN_wl_display_prepare_read                display_prepare_read;
    PFN_wl_display_read_events                 display_read_events;
    PFN_wl_display_cancel_read                 display_cancel_read;
    PFN_wl_display_flush                       display_flush;
    PFN_wl_proxy_marshal_constructor           proxy_marshal_constructor;
    PFN_wl_proxy_marshal_constructor_versioned proxy_marshal_constructor_versioned;
    PFN_wl_proxy_marshal                       proxy_marshal;
    PFN_wl_proxy_destroy                       proxy_destroy;
    PFN_wl_proxy_add_listener                  proxy_add_listener;
    PFN_wl_proxy_get_version                   proxy_get_version;
    const struct wl_interface                 *registry_interface;
    const struct wl_interface                 *shm_interface;
    const struct wl_interface                 *shm_pool_interface;
    const struct wl_interface                 *buffer_interface;
    const struct wl_interface                 *output_interface;
    const struct wl_interface                 *seat_interface;
} WlApi;

static WlApi g_wl;

/* Dynamic-type arrays populated once g_wl resolves core wl_interface symbols */
static const struct wl_interface *g_types_null_7[7] = { NULL, NULL, NULL, NULL, NULL, NULL, NULL };
static const struct wl_interface *g_types_capture_output[3];
static const struct wl_interface *g_types_capture_output_region[7];
static const struct wl_interface *g_types_copy_buffer[1];
static const struct wl_interface *g_types_create_vptr[2];
static const struct wl_interface *g_types_create_vptr_output[3];
static const struct wl_interface *g_types_create_vkbd[2];

static const struct wl_interface g_zwlr_screencopy_frame_v1_interface;
static const struct wl_interface g_zwlr_virtual_pointer_v1_interface;
static const struct wl_interface g_zwp_virtual_keyboard_v1_interface;

static const struct wl_message g_zwlr_screencopy_manager_v1_requests[] = {
    { "capture_output",        "nio",     g_types_capture_output },
    { "capture_output_region", "nioiiii", g_types_capture_output_region },
    { "destroy",               "",        g_types_null_7 },
};

static const struct wl_interface g_zwlr_screencopy_manager_v1_interface = {
    "zwlr_screencopy_manager_v1", 3,
    3, g_zwlr_screencopy_manager_v1_requests,
    0, NULL,
};

static const struct wl_message g_zwlr_screencopy_frame_v1_requests[] = {
    { "copy",             "o",  g_types_copy_buffer },
    { "destroy",          "",   g_types_null_7 },
    { "copy_with_damage", "2o", g_types_copy_buffer },
};

static const struct wl_message g_zwlr_screencopy_frame_v1_events[] = {
    { "buffer",       "uuuu",  g_types_null_7 },
    { "flags",        "u",     g_types_null_7 },
    { "ready",        "uuu",   g_types_null_7 },
    { "failed",       "",      g_types_null_7 },
    { "damage",       "2uuuu", g_types_null_7 },
    { "linux_dmabuf", "3uuu",  g_types_null_7 },
    { "buffer_done",  "3",     g_types_null_7 },
};

static const struct wl_interface g_zwlr_screencopy_frame_v1_interface = {
    "zwlr_screencopy_frame_v1", 3,
    3, g_zwlr_screencopy_frame_v1_requests,
    7, g_zwlr_screencopy_frame_v1_events,
};

static const struct wl_message g_zwlr_virtual_pointer_manager_v1_requests[] = {
    { "create_virtual_pointer",             "?on",     g_types_create_vptr },
    { "destroy",                            "",        g_types_null_7 },
    { "create_virtual_pointer_with_output", "2?o?on",  g_types_create_vptr_output },
};

static const struct wl_interface g_zwlr_virtual_pointer_manager_v1_interface = {
    "zwlr_virtual_pointer_manager_v1", 2,
    3, g_zwlr_virtual_pointer_manager_v1_requests,
    0, NULL,
};

static const struct wl_message g_zwlr_virtual_pointer_v1_requests[] = {
    { "motion",          "uff",   g_types_null_7 },
    { "motion_absolute", "uuuuu", g_types_null_7 },
    { "button",          "uuu",   g_types_null_7 },
    { "axis",            "uuf",   g_types_null_7 },
    { "frame",           "",      g_types_null_7 },
    { "axis_source",     "u",     g_types_null_7 },
    { "axis_stop",       "uu",    g_types_null_7 },
    { "axis_discrete",   "uufi",  g_types_null_7 },
    { "destroy",         "",      g_types_null_7 },
};

static const struct wl_interface g_zwlr_virtual_pointer_v1_interface = {
    "zwlr_virtual_pointer_v1", 2,
    9, g_zwlr_virtual_pointer_v1_requests,
    0, NULL,
};

static const struct wl_message g_zwp_virtual_keyboard_manager_v1_requests[] = {
    { "create_virtual_keyboard", "on", g_types_create_vkbd },
};

static const struct wl_interface g_zwp_virtual_keyboard_manager_v1_interface = {
    "zwp_virtual_keyboard_manager_v1", 1,
    1, g_zwp_virtual_keyboard_manager_v1_requests,
    0, NULL,
};

static const struct wl_message g_zwp_virtual_keyboard_v1_requests[] = {
    { "keymap",    "uhu",  g_types_null_7 },
    { "key",       "uuu",  g_types_null_7 },
    { "modifiers", "uuuu", g_types_null_7 },
    { "destroy",   "",     g_types_null_7 },
};

static const struct wl_interface g_zwp_virtual_keyboard_v1_interface = {
    "zwp_virtual_keyboard_v1", 1,
    4, g_zwp_virtual_keyboard_v1_requests,
    0, NULL,
};

static bool wl_api_load(void) {
    memset(&g_wl, 0, sizeof(g_wl));
    void *lib = dlopen("libwayland-client.so.0", RTLD_NOW | RTLD_LOCAL);
    if (!lib) {
        return false;
    }
#define LOAD_SYM(field, sym) do { \
    *(void **)(&g_wl.field) = dlsym(lib, #sym); \
    if (!g_wl.field) { dlclose(lib); memset(&g_wl, 0, sizeof(g_wl)); return false; } \
} while (0)
    LOAD_SYM(display_connect, wl_display_connect);
    LOAD_SYM(display_disconnect, wl_display_disconnect);
    LOAD_SYM(display_get_fd, wl_display_get_fd);
    LOAD_SYM(display_get_error, wl_display_get_error);
    LOAD_SYM(display_roundtrip, wl_display_roundtrip);
    LOAD_SYM(display_dispatch_pending, wl_display_dispatch_pending);
    LOAD_SYM(display_prepare_read, wl_display_prepare_read);
    LOAD_SYM(display_read_events, wl_display_read_events);
    LOAD_SYM(display_cancel_read, wl_display_cancel_read);
    LOAD_SYM(display_flush, wl_display_flush);
    LOAD_SYM(proxy_marshal_constructor, wl_proxy_marshal_constructor);
    LOAD_SYM(proxy_marshal_constructor_versioned, wl_proxy_marshal_constructor_versioned);
    LOAD_SYM(proxy_marshal, wl_proxy_marshal);
    LOAD_SYM(proxy_destroy, wl_proxy_destroy);
    LOAD_SYM(proxy_add_listener, wl_proxy_add_listener);
    LOAD_SYM(proxy_get_version, wl_proxy_get_version);
    LOAD_SYM(registry_interface, wl_registry_interface);
    LOAD_SYM(shm_interface, wl_shm_interface);
    LOAD_SYM(shm_pool_interface, wl_shm_pool_interface);
    LOAD_SYM(buffer_interface, wl_buffer_interface);
    LOAD_SYM(output_interface, wl_output_interface);
    LOAD_SYM(seat_interface, wl_seat_interface);
#undef LOAD_SYM

    g_wl.lib = lib;

    /* Populate runtime protocol interface type references */
    g_types_capture_output[0] = &g_zwlr_screencopy_frame_v1_interface;
    g_types_capture_output[1] = NULL;
    g_types_capture_output[2] = g_wl.output_interface;

    g_types_capture_output_region[0] = &g_zwlr_screencopy_frame_v1_interface;
    g_types_capture_output_region[1] = NULL;
    g_types_capture_output_region[2] = g_wl.output_interface;
    g_types_capture_output_region[3] = NULL;
    g_types_capture_output_region[4] = NULL;
    g_types_capture_output_region[5] = NULL;
    g_types_capture_output_region[6] = NULL;

    g_types_copy_buffer[0] = g_wl.buffer_interface;

    g_types_create_vptr[0] = g_wl.seat_interface;
    g_types_create_vptr[1] = &g_zwlr_virtual_pointer_v1_interface;

    g_types_create_vptr_output[0] = g_wl.seat_interface;
    g_types_create_vptr_output[1] = g_wl.output_interface;
    g_types_create_vptr_output[2] = &g_zwlr_virtual_pointer_v1_interface;

    g_types_create_vkbd[0] = g_wl.seat_interface;
    g_types_create_vkbd[1] = &g_zwp_virtual_keyboard_v1_interface;

    return true;
}

/* -------------------------------------------------------------------------
 * Utilities: monotonic clocks, memfd, non-blocking ctrl I/O, JSON discovery
 * ------------------------------------------------------------------------- */
static volatile sig_atomic_t g_stop = 0;

static void handle_signal(int sig) {
    (void)sig;
    g_stop = 1;
}

static uint64_t monotonic_ns(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) {
        return 0u;
    }
    return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

static uint32_t monotonic_ms32(void) {
    return (uint32_t)(monotonic_ns() / 1000000ull);
}

static int create_memfd_sized(const char *name, size_t size) {
    int fd = -1;
#ifdef SYS_memfd_create
    fd = (int)syscall(SYS_memfd_create, name, (unsigned int)MFD_CLOEXEC);
#endif
    if (fd < 0) {
        char tmpl[] = "/tmp/orchestella-shm-XXXXXX";
        fd = mkstemp(tmpl);
        if (fd >= 0) {
            unlink(tmpl);
            int flags = fcntl(fd, F_GETFD);
            if (flags >= 0) (void)fcntl(fd, F_SETFD, flags | FD_CLOEXEC);
        }
    }
    if (fd < 0) {
        return -1;
    }
    if (size > 0u && ftruncate(fd, (off_t)size) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static bool write_all_blocking(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t done = 0u;
    while (done < len) {
        ssize_t n = write(fd, p + done, len - done);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                struct pollfd pfd = { .fd = fd, .events = POLLOUT, .revents = 0 };
                if (poll(&pfd, 1, 2000) <= 0) return false;
                continue;
            }
            return false;
        }
        if (n == 0) return false;
        done += (size_t)n;
    }
    return true;
}

static bool is_valid_wayland_display_name(const char *s) {
    if (!s || strncmp(s, "wayland-", 8) != 0) return false;
    size_t n = strlen(s + 8);
    if (n < 1u || n > 4u) return false;
    for (size_t i = 0u; i < n; ++i) {
        if (!isdigit((unsigned char)s[8 + i])) return false;
    }
    return true;
}

/* Minimal, strict JSON string value extractor for desktop-clients.json */
static bool json_extract_string_field(const char *json, const char *key,
                                      char *out, size_t out_cap) {
    char needle[64];
    int nlen = snprintf(needle, sizeof(needle), "\"%s\"", key);
    if (nlen <= 0 || (size_t)nlen >= sizeof(needle)) return false;

    const char *p = strstr(json, needle);
    if (!p) return false;
    p += nlen;
    while (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n') ++p;
    if (*p != ':') return false;
    ++p;
    while (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n') ++p;
    if (*p != '"') return false;
    ++p;

    size_t idx = 0u;
    while (*p && *p != '"') {
        if (*p == '\\') return false; /* no escapes expected in display/generation */
        if (idx + 1u >= out_cap) return false;
        out[idx++] = *p++;
    }
    if (*p != '"') return false;
    out[idx] = '\0';
    return true;
}

static void read_desktop_clients_json(const char *runtime_dir,
                                      char *out_display, size_t display_cap,
                                      char *out_gen, size_t gen_cap) {
    out_display[0] = '\0';
    out_gen[0] = '\0';

    char path[PATH_MAX];
    int plen = snprintf(path, sizeof(path), "%s/orchestella/desktop-clients.json", runtime_dir);
    if (plen <= 0 || (size_t)plen >= sizeof(path)) return;

    int fd = open(path, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return;

    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) || st.st_size <= 0 || st.st_size > 4096) {
        close(fd);
        return;
    }

    char buf[4097];
    ssize_t rd = read(fd, buf, 4096);
    close(fd);
    if (rd <= 0) return;
    buf[rd] = '\0';

    char cand[64];
    if (json_extract_string_field(buf, "wayland_display", cand, sizeof(cand)) ||
        json_extract_string_field(buf, "display", cand, sizeof(cand))) {
        if (is_valid_wayland_display_name(cand) && strlen(cand) < display_cap) {
            strcpy(out_display, cand);
        }
    }

    char gen[64];
    if (json_extract_string_field(buf, "generation", gen, sizeof(gen))) {
        if (uml_shm_is_valid_generation(gen, strlen(gen)) && gen_cap > UML_SHM_GENERATION_LEN) {
            memcpy(out_gen, gen, UML_SHM_GENERATION_LEN);
            out_gen[UML_SHM_GENERATION_LEN] = '\0';
        }
    }
}

static void discover_wayland_display(const char *runtime_dir,
                                     char *out_display, size_t display_cap) {
    if (out_display[0] != '\0') return;

    const char *env_disp = getenv("WAYLAND_DISPLAY");
    if (env_disp && is_valid_wayland_display_name(env_disp) && strlen(env_disp) < display_cap) {
        strcpy(out_display, env_disp);
        return;
    }

    /* Check wayland-0 first */
    char sock_path[PATH_MAX];
    struct stat st;
    int plen = snprintf(sock_path, sizeof(sock_path), "%s/wayland-0", runtime_dir);
    if (plen > 0 && (size_t)plen < sizeof(sock_path) &&
        lstat(sock_path, &st) == 0 && S_ISSOCK(st.st_mode)) {
        snprintf(out_display, display_cap, "wayland-0");
        return;
    }

    DIR *dir = opendir(runtime_dir);
    if (!dir) {
        snprintf(out_display, display_cap, "wayland-0");
        return;
    }
    struct dirent *de;
    while ((de = readdir(dir)) != NULL) {
        if (!is_valid_wayland_display_name(de->d_name)) continue;
        plen = snprintf(sock_path, sizeof(sock_path), "%s/%s", runtime_dir, de->d_name);
        if (plen > 0 && (size_t)plen < sizeof(sock_path) &&
            lstat(sock_path, &st) == 0 && S_ISSOCK(st.st_mode)) {
            size_t dlen = strlen(de->d_name);
            if (dlen < display_cap) {
                memcpy(out_display, de->d_name, dlen + 1u);
            }
            closedir(dir);
            return;
        }
    }
    closedir(dir);
    snprintf(out_display, display_cap, "wayland-0");
}

/* -------------------------------------------------------------------------
 * Minimal US QWERTY XKB keymap + X11 keysym -> evdev keycode mapping + UTF-8
 * ------------------------------------------------------------------------- */
static const char kUsXkbKeymap[] =
    "xkb_keymap {\n"
    "xkb_keycodes \"evdev\" {\n"
    "    minimum = 8;\n"
    "    maximum = 255;\n"
    "    <ESC>  = 9;\n"
    "    <AE01> = 10; <AE02> = 11; <AE03> = 12; <AE04> = 13; <AE05> = 14;\n"
    "    <AE06> = 15; <AE07> = 16; <AE08> = 17; <AE09> = 18; <AE10> = 19;\n"
    "    <AE11> = 20; <AE12> = 21; <BKSP> = 22; <TAB>  = 23;\n"
    "    <AD01> = 24; <AD02> = 25; <AD03> = 26; <AD04> = 27; <AD05> = 28;\n"
    "    <AD06> = 29; <AD07> = 30; <AD08> = 31; <AD09> = 32; <AD10> = 33;\n"
    "    <AD11> = 34; <AD12> = 35; <RTRN> = 36; <LCTL> = 37;\n"
    "    <AC01> = 38; <AC02> = 39; <AC03> = 40; <AC04> = 41; <AC05> = 42;\n"
    "    <AC06> = 43; <AC07> = 44; <AC08> = 45; <AC09> = 46; <AC10> = 47;\n"
    "    <AC11> = 48; <TLDE> = 49; <LFSH> = 50; <BKSL> = 51;\n"
    "    <AB01> = 52; <AB02> = 53; <AB03> = 54; <AB04> = 55; <AB05> = 56;\n"
    "    <AB06> = 57; <AB07> = 58; <AB08> = 59; <AB09> = 60; <AB10> = 61;\n"
    "    <RTSH> = 62; <LALT> = 64; <SPCE> = 65; <CAPS> = 66;\n"
    "    <FK01> = 67; <FK02> = 68; <FK03> = 69; <FK04> = 70; <FK05> = 71;\n"
    "    <FK06> = 72; <FK07> = 73; <FK08> = 74; <FK09> = 75; <FK10> = 76;\n"
    "    <FK11> = 95; <FK12> = 96; <KPEN> = 104; <RCTL> = 105; <RALT> = 108;\n"
    "    <HOME> = 110; <UP>   = 111; <PGUP> = 112; <LEFT> = 113; <RGHT> = 114;\n"
    "    <END>  = 115; <DOWN> = 116; <PGDN> = 117; <INS>  = 118; <DELE> = 119;\n"
    "    <LWIN> = 133; <RWIN> = 134;\n"
    "};\n"
    "xkb_types \"complete\" { include \"complete\" };\n"
    "xkb_compatibility \"complete\" { include \"complete\" };\n"
    "xkb_symbols \"pc+us\" {\n"
    "    key <ESC>  { [ Escape ] };\n"
    "    key <AE01> { [ 1, exclam ] };       key <AE02> { [ 2, at ] };\n"
    "    key <AE03> { [ 3, numbersign ] };   key <AE04> { [ 4, dollar ] };\n"
    "    key <AE05> { [ 5, percent ] };      key <AE06> { [ 6, asciicircum ] };\n"
    "    key <AE07> { [ 7, ampersand ] };    key <AE08> { [ 8, asterisk ] };\n"
    "    key <AE09> { [ 9, parenleft ] };    key <AE10> { [ 0, parenright ] };\n"
    "    key <AE11> { [ minus, underscore ] }; key <AE12> { [ equal, plus ] };\n"
    "    key <BKSP> { [ BackSpace ] };       key <TAB>  { [ Tab, ISO_Left_Tab ] };\n"
    "    key <AD01> { [ q, Q ] }; key <AD02> { [ w, W ] }; key <AD03> { [ e, E ] };\n"
    "    key <AD04> { [ r, R ] }; key <AD05> { [ t, T ] }; key <AD06> { [ y, Y ] };\n"
    "    key <AD07> { [ u, U ] }; key <AD08> { [ i, I ] }; key <AD09> { [ o, O ] };\n"
    "    key <AD10> { [ p, P ] }; key <AD11> { [ bracketleft, braceleft ] };\n"
    "    key <AD12> { [ bracketright, braceright ] }; key <RTRN> { [ Return ] };\n"
    "    key <LCTL> { [ Control_L ] };\n"
    "    key <AC01> { [ a, A ] }; key <AC02> { [ s, S ] }; key <AC03> { [ d, D ] };\n"
    "    key <AC04> { [ f, F ] }; key <AC05> { [ g, G ] }; key <AC06> { [ h, H ] };\n"
    "    key <AC07> { [ j, J ] }; key <AC08> { [ k, K ] }; key <AC09> { [ l, L ] };\n"
    "    key <AC10> { [ semicolon, colon ] }; key <AC11> { [ apostrophe, quotedbl ] };\n"
    "    key <TLDE> { [ grave, asciitilde ] }; key <LFSH> { [ Shift_L ] };\n"
    "    key <BKSL> { [ backslash, bar ] };\n"
    "    key <AB01> { [ z, Z ] }; key <AB02> { [ x, X ] }; key <AB03> { [ c, C ] };\n"
    "    key <AB04> { [ v, V ] }; key <AB05> { [ b, B ] }; key <AB06> { [ n, N ] };\n"
    "    key <AB07> { [ m, M ] }; key <AB08> { [ comma, less ] };\n"
    "    key <AB09> { [ period, greater ] }; key <AB10> { [ slash, question ] };\n"
    "    key <RTSH> { [ Shift_R ] }; key <LALT> { [ Alt_L ] };\n"
    "    key <SPCE> { [ space ] };   key <CAPS> { [ Caps_Lock ] };\n"
    "    key <FK01> { [ F1 ] };  key <FK02> { [ F2 ] };  key <FK03> { [ F3 ] };\n"
    "    key <FK04> { [ F4 ] };  key <FK05> { [ F5 ] };  key <FK06> { [ F6 ] };\n"
    "    key <FK07> { [ F7 ] };  key <FK08> { [ F8 ] };  key <FK09> { [ F9 ] };\n"
    "    key <FK10> { [ F10 ] }; key <FK11> { [ F11 ] }; key <FK12> { [ F12 ] };\n"
    "    key <KPEN> { [ KP_Enter ] }; key <RCTL> { [ Control_R ] }; key <RALT> { [ Alt_R ] };\n"
    "    key <HOME> { [ Home ] };   key <UP>   { [ Up ] };    key <PGUP> { [ Prior ] };\n"
    "    key <LEFT> { [ Left ] };   key <RGHT> { [ Right ] }; key <END>  { [ End ] };\n"
    "    key <DOWN> { [ Down ] };   key <PGDN> { [ Next ] };  key <INS>  { [ Insert ] };\n"
    "    key <DELE> { [ Delete ] }; key <LWIN> { [ Super_L ] }; key <RWIN> { [ Super_R ] };\n"
    "    modifier_map Shift   { <LFSH>, <RTSH> };\n"
    "    modifier_map Lock    { <CAPS> };\n"
    "    modifier_map Control { <LCTL>, <RCTL> };\n"
    "    modifier_map Mod1    { <LALT>, <RALT> };\n"
    "    modifier_map Mod4    { <LWIN>, <RWIN> };\n"
    "};\n"
    "};\n";

static uint32_t modifier_bit_for_evdev(uint32_t evdev) {
    switch (evdev) {
        case 42u: case 54u: return 1u;  /* Shift */
        case 29u: case 97u: return 4u;  /* Control */
        case 56u: case 100u: return 8u; /* Mod1 / Alt */
        case 125u: case 126u: return 64u; /* Mod4 / Super */
        default: return 0u;
    }
}

/* Maps common X11 keysym to Linux evdev keycode + whether Shift is needed. */
static bool keysym_to_evdev(uint32_t sym, uint32_t *out_evdev, bool *out_shift) {
    *out_shift = false;
    /* ASCII letters */
    static const uint8_t kLetterEvdev[26] = {
        30, 48, 46, 32, 18, 33, 34, 35, 23, 36, 37, 38, 50,
        49, 24, 25, 16, 19, 31, 20, 22, 47, 17, 45, 21, 44
    };
    if (sym >= 'a' && sym <= 'z') {
        *out_evdev = kLetterEvdev[sym - 'a'];
        return true;
    }
    if (sym >= 'A' && sym <= 'Z') {
        *out_evdev = kLetterEvdev[sym - 'A'];
        *out_shift = true;
        return true;
    }
    if (sym >= '1' && sym <= '9') {
        *out_evdev = 2u + (sym - '1');
        return true;
    }
    if (sym == '0') {
        *out_evdev = 11u;
        return true;
    }

    switch (sym) {
        case ' ':  *out_evdev = 57u; return true;
        case '-':  *out_evdev = 12u; return true;
        case '_':  *out_evdev = 12u; *out_shift = true; return true;
        case '=':  *out_evdev = 13u; return true;
        case '+':  *out_evdev = 13u; *out_shift = true; return true;
        case '[':  *out_evdev = 26u; return true;
        case '{':  *out_evdev = 26u; *out_shift = true; return true;
        case ']':  *out_evdev = 27u; return true;
        case '}':  *out_evdev = 27u; *out_shift = true; return true;
        case ';':  *out_evdev = 39u; return true;
        case ':':  *out_evdev = 39u; *out_shift = true; return true;
        case '\'': *out_evdev = 40u; return true;
        case '"':  *out_evdev = 40u; *out_shift = true; return true;
        case '`':  *out_evdev = 41u; return true;
        case '~':  *out_evdev = 41u; *out_shift = true; return true;
        case '\\': *out_evdev = 43u; return true;
        case '|':  *out_evdev = 43u; *out_shift = true; return true;
        case ',':  *out_evdev = 51u; return true;
        case '<':  *out_evdev = 51u; *out_shift = true; return true;
        case '.':  *out_evdev = 52u; return true;
        case '>':  *out_evdev = 52u; *out_shift = true; return true;
        case '/':  *out_evdev = 53u; return true;
        case '?':  *out_evdev = 53u; *out_shift = true; return true;
        case '!':  *out_evdev = 2u;  *out_shift = true; return true;
        case '@':  *out_evdev = 3u;  *out_shift = true; return true;
        case '#':  *out_evdev = 4u;  *out_shift = true; return true;
        case '$':  *out_evdev = 5u;  *out_shift = true; return true;
        case '%':  *out_evdev = 6u;  *out_shift = true; return true;
        case '^':  *out_evdev = 7u;  *out_shift = true; return true;
        case '&':  *out_evdev = 8u;  *out_shift = true; return true;
        case '*':  *out_evdev = 9u;  *out_shift = true; return true;
        case '(':  *out_evdev = 10u; *out_shift = true; return true;
        case ')':  *out_evdev = 11u; *out_shift = true; return true;
        /* Special X11 keysyms */
        case 0xFF08u: *out_evdev = 14u;  return true; /* BackSpace */
        case 0xFF09u: *out_evdev = 15u;  return true; /* Tab */
        case 0xFE20u: *out_evdev = 15u;  *out_shift = true; return true; /* ISO_Left_Tab */
        case 0xFF0Du: *out_evdev = 28u;  return true; /* Return */
        case 0xFF8Du: *out_evdev = 96u;  return true; /* KP_Enter */
        case 0xFF1Bu: *out_evdev = 1u;   return true; /* Escape */
        case 0xFFFFu: *out_evdev = 111u; return true; /* Delete */
        case 0xFF50u: *out_evdev = 102u; return true; /* Home */
        case 0xFF51u: *out_evdev = 105u; return true; /* Left */
        case 0xFF52u: *out_evdev = 103u; return true; /* Up */
        case 0xFF53u: *out_evdev = 106u; return true; /* Right */
        case 0xFF54u: *out_evdev = 108u; return true; /* Down */
        case 0xFF55u: *out_evdev = 104u; return true; /* Page_Up */
        case 0xFF56u: *out_evdev = 109u; return true; /* Page_Down */
        case 0xFF57u: *out_evdev = 107u; return true; /* End */
        case 0xFF63u: *out_evdev = 110u; return true; /* Insert */
        case 0xFFBEu: *out_evdev = 59u;  return true; /* F1 */
        case 0xFFBFu: *out_evdev = 60u;  return true; /* F2 */
        case 0xFFC0u: *out_evdev = 61u;  return true; /* F3 */
        case 0xFFC1u: *out_evdev = 62u;  return true; /* F4 */
        case 0xFFC2u: *out_evdev = 63u;  return true; /* F5 */
        case 0xFFC3u: *out_evdev = 64u;  return true; /* F6 */
        case 0xFFC4u: *out_evdev = 65u;  return true; /* F7 */
        case 0xFFC5u: *out_evdev = 66u;  return true; /* F8 */
        case 0xFFC6u: *out_evdev = 67u;  return true; /* F9 */
        case 0xFFC7u: *out_evdev = 68u;  return true; /* F10 */
        case 0xFFC8u: *out_evdev = 87u;  return true; /* F11 */
        case 0xFFC9u: *out_evdev = 88u;  return true; /* F12 */
        case 0xFFE1u: *out_evdev = 42u;  return true; /* Shift_L */
        case 0xFFE2u: *out_evdev = 54u;  return true; /* Shift_R */
        case 0xFFE3u: *out_evdev = 29u;  return true; /* Control_L */
        case 0xFFE4u: *out_evdev = 97u;  return true; /* Control_R */
        case 0xFFE5u: *out_evdev = 58u;  return true; /* Caps_Lock */
        case 0xFFE9u: *out_evdev = 56u;  return true; /* Alt_L */
        case 0xFFEAu: *out_evdev = 100u; return true; /* Alt_R */
        case 0xFFEBu: *out_evdev = 125u; return true; /* Super_L */
        case 0xFFECu: *out_evdev = 126u; return true; /* Super_R */
        default: return false;
    }
}

static bool is_valid_xkb_cp(uint32_t cp) {
    return cp >= 0x20u && cp <= 0x10FFFFu
        && !(cp >= 0x7Fu && cp <= 0x9Fu)
        && !(cp >= 0xD800u && cp <= 0xDFFFu);
}

/* -------------------------------------------------------------------------
 * Application State
 * ------------------------------------------------------------------------- */
#define MAX_PENDING_DAMAGE 64u
#define CTRL_RX_BUF_CAP    8192u

typedef struct ShmBuffer {
    struct wl_buffer *wl_buffer;
    uint8_t          *pixels;
    size_t            size;
    uint32_t          format;
    uint32_t          width;
    uint32_t          height;
    uint32_t          stride;
} ShmBuffer;

typedef struct CaptureApp {
    int  shm_fd;
    int  ctrl_fd;
    bool fatal_error;
    bool ctrl_closed;

    struct wl_display                      *display;
    struct wl_registry                     *registry;
    struct wl_shm                          *shm;
    struct wl_output                       *output;
    struct wl_seat                         *seat;
    struct zwlr_screencopy_manager_v1      *screencopy_mgr;
    uint32_t                                screencopy_ver;
    struct zwlr_virtual_pointer_manager_v1 *vptr_mgr;
    uint32_t                                vptr_mgr_ver;
    struct zwlr_virtual_pointer_v1         *vptr;
    struct zwp_virtual_keyboard_manager_v1 *vkbd_mgr;
    struct zwp_virtual_keyboard_v1         *vkbd;

    /* Active screencopy frame */
    struct zwlr_screencopy_frame_v1 *active_frame;
    bool     active_frame_copy_sent;
    bool     active_frame_waiting_damage;
    bool     frame_has_shm_info;
    uint32_t frame_fmt;
    uint32_t frame_w;
    uint32_t frame_h;
    uint32_t frame_stride;
    uint32_t frame_flags;
    UmlRect  frame_damage[MAX_PENDING_DAMAGE];
    uint32_t frame_damage_count;

    bool     has_published_first;
    bool     pending_full_frame;
    uint64_t retry_after_ns;
    uint32_t consecutive_failures;

    ShmBuffer wl_buf;
    UmlShmRingWriter writer;

    /* Pointer & keyboard state */
    uint32_t prev_button_mask;
    bool     us_keymap_active;
    uint32_t mods_depressed;
    uint32_t mods_locked;

    /* Non-blocking Guest->Host 16B notify framing state */
    uint8_t notify_cur[UML_SHM_NOTIFY_WIRE_SIZE];
    size_t  notify_sent;
    bool    notify_in_flight;
    uint8_t notify_next[UML_SHM_NOTIFY_WIRE_SIZE];
    bool    notify_queued;

    /* Host->Guest control stream RX buffer */
    uint8_t ctrl_rx[CTRL_RX_BUF_CAP];
    size_t  ctrl_rx_len;
} CaptureApp;

static void start_capture(CaptureApp *app);

static void schedule_capture_retry(CaptureApp *app) {
    if (app->consecutive_failures < UINT32_MAX) {
        app->consecutive_failures++;
    }
    app->retry_after_ns = monotonic_ns()
        + uml_shm_capture_retry_backoff_ns(app->consecutive_failures);
}

/* -------------------------------------------------------------------------
 * Non-blocking 16-byte notification framing (never stalls, never splits framing)
 * ------------------------------------------------------------------------- */
static void flush_notify(CaptureApp *app) {
    while (app->notify_in_flight) {
        size_t rem = UML_SHM_NOTIFY_WIRE_SIZE - app->notify_sent;
        ssize_t n = send(app->ctrl_fd, app->notify_cur + app->notify_sent,
                         rem, MSG_DONTWAIT | MSG_NOSIGNAL);
        if (n < 0 && errno == ENOTSOCK) {
            n = write(app->ctrl_fd, app->notify_cur + app->notify_sent, rem);
        }
        if (n > 0) {
            app->notify_sent += (size_t)n;
            if (app->notify_sent >= UML_SHM_NOTIFY_WIRE_SIZE) {
                if (app->notify_queued) {
                    memcpy(app->notify_cur, app->notify_next, UML_SHM_NOTIFY_WIRE_SIZE);
                    app->notify_sent = 0u;
                    app->notify_queued = false;
                    continue;
                }
                app->notify_in_flight = false;
                app->notify_sent = 0u;
            }
            continue;
        }
        if (n < 0 && (errno == EINTR)) {
            continue;
        }
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            return;
        }
        /* Peer closed or broken pipe */
        app->ctrl_closed = true;
        app->notify_in_flight = false;
        app->notify_queued = false;
        return;
    }
}

static void enqueue_notify(CaptureApp *app, uint32_t slot_index, uint32_t flags, uint64_t frame_seq) {
    uint8_t pkt[UML_SHM_NOTIFY_WIRE_SIZE];
    uml_shm_encode_notify(pkt, (uint8_t)slot_index, (uint16_t)(flags & 0xFFFFu), frame_seq);

    if (!app->notify_in_flight) {
        memcpy(app->notify_cur, pkt, sizeof(pkt));
        app->notify_sent = 0u;
        app->notify_in_flight = true;
    } else {
        /* Overwrite queued slot with latest frame_seq so we never back up or stall */
        memcpy(app->notify_next, pkt, sizeof(pkt));
        app->notify_queued = true;
    }
    flush_notify(app);
}

/* -------------------------------------------------------------------------
 * wl_shm buffer management
 * ------------------------------------------------------------------------- */
static void shm_buffer_destroy(ShmBuffer *sb) {
    if (sb->wl_buffer && g_wl.proxy_marshal) {
        g_wl.proxy_marshal((struct wl_proxy *)sb->wl_buffer, WL_BUFFER_DESTROY_OP);
        g_wl.proxy_destroy((struct wl_proxy *)sb->wl_buffer);
    }
    if (sb->pixels && sb->pixels != MAP_FAILED) {
        munmap(sb->pixels, sb->size);
    }
    memset(sb, 0, sizeof(*sb));
}

static bool shm_buffer_ensure(CaptureApp *app, uint32_t fmt, uint32_t w, uint32_t h, uint32_t stride) {
    if (app->wl_buf.wl_buffer &&
        app->wl_buf.format == fmt &&
        app->wl_buf.width == w &&
        app->wl_buf.height == h &&
        app->wl_buf.stride == stride) {
        return true;
    }
    shm_buffer_destroy(&app->wl_buf);

    if (w == 0u || h == 0u || w > UML_SHM_MAX_EDGE || h > UML_SHM_MAX_EDGE ||
        stride < w * 4u || (uint64_t)stride * (uint64_t)h > (uint64_t)UML_SHM_SLOT_STRIDE_BYTES) {
        return false;
    }

    size_t sz = (size_t)stride * (size_t)h;
    int fd = create_memfd_sized("orchestella-sc", sz);
    if (fd < 0) return false;

    void *map = mmap(NULL, sz, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (map == MAP_FAILED) {
        close(fd);
        return false;
    }

    struct wl_proxy *pool = g_wl.proxy_marshal_constructor(
        (struct wl_proxy *)app->shm, WL_SHM_CREATE_POOL_OP,
        g_wl.shm_pool_interface, NULL, (int32_t)fd, (int32_t)sz);
    close(fd);
    if (!pool) {
        munmap(map, sz);
        return false;
    }

    struct wl_proxy *buf = g_wl.proxy_marshal_constructor(
        pool, WL_SHM_POOL_CREATE_BUFFER_OP,
        g_wl.buffer_interface, NULL,
        (int32_t)0, (int32_t)w, (int32_t)h, (int32_t)stride, fmt);
    g_wl.proxy_marshal(pool, WL_SHM_POOL_DESTROY_OP);
    g_wl.proxy_destroy(pool);
    if (!buf) {
        munmap(map, sz);
        return false;
    }

    app->wl_buf.wl_buffer = (struct wl_buffer *)buf;
    app->wl_buf.pixels = (uint8_t *)map;
    app->wl_buf.size = sz;
    app->wl_buf.format = fmt;
    app->wl_buf.width = w;
    app->wl_buf.height = h;
    app->wl_buf.stride = stride;
    app->pending_full_frame = true;
    return true;
}

/* -------------------------------------------------------------------------
 * zwlr_screencopy_frame_v1 listener
 * ------------------------------------------------------------------------- */
static bool is_supported_shm_fmt(uint32_t fmt) {
    return fmt == UML_WL_SHM_FORMAT_XRGB8888
        || fmt == UML_WL_SHM_FORMAT_ARGB8888
        || fmt == UML_WL_SHM_FORMAT_XBGR8888
        || fmt == UML_WL_SHM_FORMAT_ABGR8888;
}

static void destroy_active_frame(CaptureApp *app) {
    if (app->active_frame) {
        g_wl.proxy_marshal((struct wl_proxy *)app->active_frame, ZWLR_SCREENCOPY_FRAME_DESTROY_OP);
        g_wl.proxy_destroy((struct wl_proxy *)app->active_frame);
        app->active_frame = NULL;
    }
    app->active_frame_copy_sent = false;
    app->active_frame_waiting_damage = false;
    app->frame_has_shm_info = false;
    app->frame_flags = 0u;
    app->frame_damage_count = 0u;
}

static void submit_frame_copy(CaptureApp *app) {
    if (!app->active_frame || app->active_frame_copy_sent) return;
    if (!app->frame_has_shm_info) {
        destroy_active_frame(app);
        schedule_capture_retry(app);
        return;
    }
    if (!shm_buffer_ensure(app, app->frame_fmt, app->frame_w, app->frame_h, app->frame_stride)) {
        destroy_active_frame(app);
        schedule_capture_retry(app);
        return;
    }

    bool do_full = !app->has_published_first || app->pending_full_frame || app->screencopy_ver < 2u;
    if (do_full) {
        g_wl.proxy_marshal((struct wl_proxy *)app->active_frame,
                           ZWLR_SCREENCOPY_FRAME_COPY_OP,
                           app->wl_buf.wl_buffer);
        app->active_frame_waiting_damage = false;
    } else {
        g_wl.proxy_marshal((struct wl_proxy *)app->active_frame,
                           ZWLR_SCREENCOPY_FRAME_COPY_WITH_DAMAGE_OP,
                           app->wl_buf.wl_buffer);
        app->active_frame_waiting_damage = true;
    }
    app->active_frame_copy_sent = true;
}

static void sc_frame_buffer_cb(void *data, struct zwlr_screencopy_frame_v1 *frame,
                               uint32_t format, uint32_t width, uint32_t height, uint32_t stride) {
    CaptureApp *app = (CaptureApp *)data;
    if (frame != app->active_frame) return;
    if (!app->frame_has_shm_info && is_supported_shm_fmt(format)) {
        app->frame_fmt = format;
        app->frame_w = width;
        app->frame_h = height;
        app->frame_stride = stride;
        app->frame_has_shm_info = true;
    }
    if (app->screencopy_ver < 3u) {
        submit_frame_copy(app);
    }
}

static void sc_frame_flags_cb(void *data, struct zwlr_screencopy_frame_v1 *frame, uint32_t flags) {
    CaptureApp *app = (CaptureApp *)data;
    if (frame != app->active_frame) return;
    app->frame_flags = flags;
}

static void sc_frame_damage_cb(void *data, struct zwlr_screencopy_frame_v1 *frame,
                               uint32_t x, uint32_t y, uint32_t width, uint32_t height) {
    CaptureApp *app = (CaptureApp *)data;
    if (frame != app->active_frame) return;
    UmlRect r = { x, y, width, height };
    if (app->frame_damage_count < MAX_PENDING_DAMAGE) {
        app->frame_damage[app->frame_damage_count++] = r;
    } else {
        app->frame_damage[MAX_PENDING_DAMAGE - 1u] =
            uml_shm_rect_union(app->frame_damage[MAX_PENDING_DAMAGE - 1u], r);
    }
}

static void sc_frame_linux_dmabuf_cb(void *data, struct zwlr_screencopy_frame_v1 *frame,
                                     uint32_t format, uint32_t width, uint32_t height) {
    (void)data; (void)frame; (void)format; (void)width; (void)height;
}

static void sc_frame_buffer_done_cb(void *data, struct zwlr_screencopy_frame_v1 *frame) {
    CaptureApp *app = (CaptureApp *)data;
    if (frame != app->active_frame) return;
    submit_frame_copy(app);
}

static void sc_frame_ready_cb(void *data, struct zwlr_screencopy_frame_v1 *frame,
                              uint32_t tv_sec_hi, uint32_t tv_sec_lo, uint32_t tv_nsec) {
    (void)tv_sec_hi; (void)tv_sec_lo; (void)tv_nsec;
    CaptureApp *app = (CaptureApp *)data;
    if (frame != app->active_frame) return;

    const bool y_invert = (app->frame_flags & ZWLR_SCREENCOPY_FLAG_Y_INVERT) != 0u;
    const bool force_full = !app->has_published_first || app->pending_full_frame || !app->active_frame_waiting_damage;
    const UmlRect *rects = app->frame_damage_count > 0u ? app->frame_damage : NULL;
    const uint32_t rect_count = app->frame_damage_count;
    const uint64_t now_ns = monotonic_ns();

    UmlShmPublishResult pub;
    bool ok = uml_shm_writer_publish_frame(
        &app->writer,
        app->wl_buf.pixels,
        app->wl_buf.width,
        app->wl_buf.height,
        app->wl_buf.stride,
        app->wl_buf.format,
        y_invert,
        force_full,
        rects,
        rect_count,
        now_ns,
        &pub);

    destroy_active_frame(app);

    if (ok) {
        app->has_published_first = true;
        app->pending_full_frame = false;
        app->consecutive_failures = 0u;
        enqueue_notify(app, pub.slot_index, pub.flags, pub.frame_seq);
    }

    if (!g_stop && !app->ctrl_closed && !app->fatal_error) {
        start_capture(app);
    }
}

static void sc_frame_failed_cb(void *data, struct zwlr_screencopy_frame_v1 *frame) {
    CaptureApp *app = (CaptureApp *)data;
    if (frame != app->active_frame) return;
    app->pending_full_frame = true;
    destroy_active_frame(app);
    schedule_capture_retry(app);
}

typedef struct ScreencopyFrameListener {
    void (*buffer)(void *, struct zwlr_screencopy_frame_v1 *, uint32_t, uint32_t, uint32_t, uint32_t);
    void (*flags)(void *, struct zwlr_screencopy_frame_v1 *, uint32_t);
    void (*ready)(void *, struct zwlr_screencopy_frame_v1 *, uint32_t, uint32_t, uint32_t);
    void (*failed)(void *, struct zwlr_screencopy_frame_v1 *);
    void (*damage)(void *, struct zwlr_screencopy_frame_v1 *, uint32_t, uint32_t, uint32_t, uint32_t);
    void (*linux_dmabuf)(void *, struct zwlr_screencopy_frame_v1 *, uint32_t, uint32_t, uint32_t);
    void (*buffer_done)(void *, struct zwlr_screencopy_frame_v1 *);
} ScreencopyFrameListener;

static const ScreencopyFrameListener g_sc_frame_listener = {
    .buffer = sc_frame_buffer_cb,
    .flags = sc_frame_flags_cb,
    .ready = sc_frame_ready_cb,
    .failed = sc_frame_failed_cb,
    .damage = sc_frame_damage_cb,
    .linux_dmabuf = sc_frame_linux_dmabuf_cb,
    .buffer_done = sc_frame_buffer_done_cb,
};

static void start_capture(CaptureApp *app) {
    if (app->active_frame || !app->screencopy_mgr || !app->output) return;
    app->retry_after_ns = 0u;
    app->frame_has_shm_info = false;
    app->frame_flags = 0u;
    app->frame_damage_count = 0u;
    app->active_frame_copy_sent = false;
    app->active_frame_waiting_damage = false;

    struct wl_proxy *fp = g_wl.proxy_marshal_constructor(
        (struct wl_proxy *)app->screencopy_mgr,
        ZWLR_SCREENCOPY_MGR_CAPTURE_OUTPUT_OP,
        &g_zwlr_screencopy_frame_v1_interface,
        NULL,
        (int32_t)1, /* overlay_cursor = 1 */
        app->output);
    if (!fp) {
        schedule_capture_retry(app);
        return;
    }
    app->active_frame = (struct zwlr_screencopy_frame_v1 *)fp;
    (void)g_wl.proxy_add_listener(fp, (void (**)(void))&g_sc_frame_listener, app);
}

/* -------------------------------------------------------------------------
 * Registry listener
 * ------------------------------------------------------------------------- */
typedef struct WlRegistryListener {
    void (*global)(void *, struct wl_registry *, uint32_t, const char *, uint32_t);
    void (*global_remove)(void *, struct wl_registry *, uint32_t);
} WlRegistryListener;

static void registry_global_cb(void *data, struct wl_registry *reg,
                               uint32_t name, const char *iface, uint32_t version) {
    CaptureApp *app = (CaptureApp *)data;
    if (!iface) return;

    if (!app->shm && strcmp(iface, "wl_shm") == 0) {
        uint32_t v = version >= 1u ? 1u : version;
        app->shm = (struct wl_shm *)g_wl.proxy_marshal_constructor_versioned(
            (struct wl_proxy *)reg, WL_REGISTRY_BIND_OP,
            g_wl.shm_interface, v, name, "wl_shm", v, NULL);
    } else if (!app->output && strcmp(iface, "wl_output") == 0) {
        uint32_t v = version >= 2u ? 2u : 1u;
        app->output = (struct wl_output *)g_wl.proxy_marshal_constructor_versioned(
            (struct wl_proxy *)reg, WL_REGISTRY_BIND_OP,
            g_wl.output_interface, v, name, "wl_output", v, NULL);
    } else if (!app->seat && strcmp(iface, "wl_seat") == 0) {
        uint32_t v = 1u;
        app->seat = (struct wl_seat *)g_wl.proxy_marshal_constructor_versioned(
            (struct wl_proxy *)reg, WL_REGISTRY_BIND_OP,
            g_wl.seat_interface, v, name, "wl_seat", v, NULL);
    } else if (!app->screencopy_mgr && strcmp(iface, "zwlr_screencopy_manager_v1") == 0) {
        uint32_t v = version >= 3u ? 3u : (version >= 2u ? 2u : 1u);
        app->screencopy_mgr = (struct zwlr_screencopy_manager_v1 *)g_wl.proxy_marshal_constructor_versioned(
            (struct wl_proxy *)reg, WL_REGISTRY_BIND_OP,
            &g_zwlr_screencopy_manager_v1_interface, v, name, "zwlr_screencopy_manager_v1", v, NULL);
        app->screencopy_ver = v;
    } else if (!app->vptr_mgr && strcmp(iface, "zwlr_virtual_pointer_manager_v1") == 0) {
        uint32_t v = version >= 2u ? 2u : 1u;
        app->vptr_mgr = (struct zwlr_virtual_pointer_manager_v1 *)g_wl.proxy_marshal_constructor_versioned(
            (struct wl_proxy *)reg, WL_REGISTRY_BIND_OP,
            &g_zwlr_virtual_pointer_manager_v1_interface, v, name, "zwlr_virtual_pointer_manager_v1", v, NULL);
        app->vptr_mgr_ver = v;
    } else if (!app->vkbd_mgr && strcmp(iface, "zwp_virtual_keyboard_manager_v1") == 0) {
        uint32_t v = 1u;
        app->vkbd_mgr = (struct zwp_virtual_keyboard_manager_v1 *)g_wl.proxy_marshal_constructor_versioned(
            (struct wl_proxy *)reg, WL_REGISTRY_BIND_OP,
            &g_zwp_virtual_keyboard_manager_v1_interface, v, name, "zwp_virtual_keyboard_manager_v1", v, NULL);
    }
}

static void registry_global_remove_cb(void *data, struct wl_registry *reg, uint32_t name) {
    (void)data; (void)reg; (void)name;
}

static const WlRegistryListener g_registry_listener = {
    .global = registry_global_cb,
    .global_remove = registry_global_remove_cb,
};

/* -------------------------------------------------------------------------
 * Virtual input injection
 * ------------------------------------------------------------------------- */
static bool send_xkb_keymap_str(CaptureApp *app, const char *keymap_str, size_t len_with_nul) {
    if (!app->vkbd || !keymap_str || len_with_nul == 0u) return false;
    int fd = create_memfd_sized("orchestella-xkb", len_with_nul);
    if (fd < 0) return false;
    if (!write_all_blocking(fd, keymap_str, len_with_nul)) {
        close(fd);
        return false;
    }
    lseek(fd, 0, SEEK_SET);
    g_wl.proxy_marshal((struct wl_proxy *)app->vkbd, ZWP_VKBD_KEYMAP_OP,
                       (uint32_t)WL_KEYBOARD_KEYMAP_XKB_V1, (int32_t)fd, (uint32_t)len_with_nul);
    close(fd);
    g_wl.proxy_marshal((struct wl_proxy *)app->vkbd, ZWP_VKBD_MODIFIERS_OP,
                       app->mods_depressed, 0u, app->mods_locked, 0u);
    return true;
}

static bool ensure_us_keymap(CaptureApp *app) {
    if (app->us_keymap_active) return true;
    if (!send_xkb_keymap_str(app, kUsXkbKeymap, sizeof(kUsXkbKeymap))) {
        return false;
    }
    app->us_keymap_active = true;
    return true;
}

static void inject_unicode_codepoints(CaptureApp *app, const uint32_t *cps, size_t count) {
    if (!app->vkbd || !cps || count == 0u) return;

    size_t pos = 0u;
    while (pos < count) {
        uint32_t unique[120];
        uint8_t keycode_idx[120];
        size_t unique_count = 0u;
        size_t batch_end = pos;

        while (batch_end < count && batch_end - pos < 120u) {
            uint32_t cp = cps[batch_end];
            int found = -1;
            for (size_t u = 0u; u < unique_count; ++u) {
                if (unique[u] == cp) {
                    found = (int)u;
                    break;
                }
            }
            if (found < 0) {
                if (unique_count >= 120u) break;
                found = (int)unique_count;
                unique[unique_count++] = cp;
            }
            keycode_idx[batch_end - pos] = (uint8_t)(found + 1);
            batch_end++;
        }

        if (unique_count == 0u) {
            pos = batch_end;
            continue;
        }

        char km[8192];
        size_t off = 0u;
        int n = snprintf(km + off, sizeof(km) - off,
                         "xkb_keymap {\n"
                         "xkb_keycodes \"(unnamed)\" {\n"
                         "    minimum = 8;\n"
                         "    maximum = %zu;\n",
                         8u + unique_count);
        if (n <= 0 || (size_t)n >= sizeof(km) - off) break;
        off += (size_t)n;

        for (size_t u = 0u; u < unique_count; ++u) {
            n = snprintf(km + off, sizeof(km) - off, "    <K%zu> = %zu;\n", u + 1u, 9u + u);
            if (n <= 0 || (size_t)n >= sizeof(km) - off) { off = 0u; break; }
            off += (size_t)n;
        }
        if (off == 0u) break;

        n = snprintf(km + off, sizeof(km) - off,
                     "};\n"
                     "xkb_types \"(unnamed)\" { include \"complete\" };\n"
                     "xkb_compatibility \"(unnamed)\" { include \"complete\" };\n"
                     "xkb_symbols \"(unnamed)\" {\n");
        if (n <= 0 || (size_t)n >= sizeof(km) - off) break;
        off += (size_t)n;

        for (size_t u = 0u; u < unique_count; ++u) {
            n = snprintf(km + off, sizeof(km) - off, "    key <K%zu> { [ U%04X ] };\n",
                         u + 1u, unique[u]);
            if (n <= 0 || (size_t)n >= sizeof(km) - off) { off = 0u; break; }
            off += (size_t)n;
        }
        if (off == 0u) break;

        n = snprintf(km + off, sizeof(km) - off, "};\n};\n");
        if (n <= 0 || (size_t)n >= sizeof(km) - off) break;
        off += (size_t)n;

        app->us_keymap_active = false;
        uint32_t saved_dep = app->mods_depressed;
        uint32_t saved_lock = app->mods_locked;
        app->mods_depressed = 0u;
        app->mods_locked = 0u;
        bool sent = send_xkb_keymap_str(app, km, off + 1u);
        app->mods_depressed = saved_dep;
        app->mods_locked = saved_lock;
        if (!sent) break;

        uint32_t ts = monotonic_ms32();
        for (size_t i = 0u; i < batch_end - pos; ++i) {
            uint32_t kc = keycode_idx[i];
            g_wl.proxy_marshal((struct wl_proxy *)app->vkbd, ZWP_VKBD_KEY_OP, ts, kc, 1u);
            g_wl.proxy_marshal((struct wl_proxy *)app->vkbd, ZWP_VKBD_KEY_OP, ts, kc, 0u);
        }
        (void)g_wl.display_flush(app->display);
        pos = batch_end;
    }
}

static void sync_pointer_buttons(CaptureApp *app, uint32_t new_mask, uint32_t ts) {
    static const struct { uint32_t bit; uint32_t linux_btn; } kButtons[3] = {
        { 1u, LINUX_BTN_LEFT },   /* PointerEvent.BUTTON_PRIMARY */
        { 2u, LINUX_BTN_RIGHT },  /* PointerEvent.BUTTON_SECONDARY */
        { 4u, LINUX_BTN_MIDDLE }, /* PointerEvent.BUTTON_TERTIARY */
    };
    uint32_t diff = app->prev_button_mask ^ new_mask;
    for (int i = 0; i < 3; ++i) {
        if (diff & kButtons[i].bit) {
            uint32_t state = (new_mask & kButtons[i].bit)
                                 ? WL_POINTER_BUTTON_STATE_PRESSED
                                 : WL_POINTER_BUTTON_STATE_RELEASED;
            g_wl.proxy_marshal((struct wl_proxy *)app->vptr, ZWLR_VPTR_BUTTON_OP,
                               ts, kButtons[i].linux_btn, state);
        }
    }
    app->prev_button_mask = new_mask;
}

static void handle_ctrl_message(CaptureApp *app, const UmlCtrlMessage *msg) {
    uint32_t ts = monotonic_ms32();

    switch (msg->type) {
        case UML_CTRL_INPUT_POINTER_ABS:
            if (app->vptr) {
                uint32_t w = msg->u.pointer_abs.width;
                uint32_t h = msg->u.pointer_abs.height;
                if (w > 0u && h > 0u) {
                    uint32_t x = msg->u.pointer_abs.x;
                    uint32_t y = msg->u.pointer_abs.y;
                    if (x > w) x = w;
                    if (y > h) y = h;
                    g_wl.proxy_marshal((struct wl_proxy *)app->vptr, ZWLR_VPTR_MOTION_ABS_OP,
                                       ts, x, y, w, h);
                }
                sync_pointer_buttons(app, msg->u.pointer_abs.button_mask, ts);
                g_wl.proxy_marshal((struct wl_proxy *)app->vptr, ZWLR_VPTR_FRAME_OP);
            }
            break;

        case UML_CTRL_INPUT_POINTER_REL:
            if (app->vptr) {
                int32_t dx = msg->u.pointer_rel.dx;
                int32_t dy = msg->u.pointer_rel.dy;
                if (dx > 8000000) dx = 8000000;
                if (dx < -8000000) dx = -8000000;
                if (dy > 8000000) dy = 8000000;
                if (dy < -8000000) dy = -8000000;
                if (dx != 0 || dy != 0) {
                    g_wl.proxy_marshal((struct wl_proxy *)app->vptr, ZWLR_VPTR_MOTION_OP,
                                       ts, wl_fixed_from_int(dx), wl_fixed_from_int(dy));
                }
                sync_pointer_buttons(app, msg->u.pointer_rel.button_mask, ts);
                g_wl.proxy_marshal((struct wl_proxy *)app->vptr, ZWLR_VPTR_FRAME_OP);
            }
            break;

        case UML_CTRL_INPUT_SCROLL:
            if (app->vptr) {
                int32_t dx = msg->u.scroll.dx;
                int32_t dy = msg->u.scroll.dy;
                if (dx != 0 || dy != 0) {
                    g_wl.proxy_marshal((struct wl_proxy *)app->vptr, ZWLR_VPTR_AXIS_SOURCE_OP,
                                       (uint32_t)WL_POINTER_AXIS_SOURCE_WHEEL);
                    if (dy != 0) {
                        int32_t clamped = dy > 1000 ? 1000 : (dy < -1000 ? -1000 : dy);
                        g_wl.proxy_marshal((struct wl_proxy *)app->vptr, ZWLR_VPTR_AXIS_DISCRETE_OP,
                                           ts, (uint32_t)WL_POINTER_AXIS_VERTICAL_SCROLL,
                                           wl_fixed_from_int(clamped * 15), clamped);
                    }
                    if (dx != 0) {
                        int32_t clamped = dx > 1000 ? 1000 : (dx < -1000 ? -1000 : dx);
                        g_wl.proxy_marshal((struct wl_proxy *)app->vptr, ZWLR_VPTR_AXIS_DISCRETE_OP,
                                           ts, (uint32_t)WL_POINTER_AXIS_HORIZONTAL_SCROLL,
                                           wl_fixed_from_int(clamped * 15), clamped);
                    }
                    g_wl.proxy_marshal((struct wl_proxy *)app->vptr, ZWLR_VPTR_FRAME_OP);
                }
            }
            break;

        case UML_CTRL_INPUT_KEY:
            if (app->vkbd) {
                uint32_t evdev = 0u;
                bool need_shift = false;
                uint32_t state = msg->u.key.down ? 1u : 0u;
                if (msg->u.key.is_linux_keycode) {
                    if (msg->u.key.keycode_or_keysym == 0u || msg->u.key.keycode_or_keysym > 247u) {
                        break;
                    }
                    evdev = msg->u.key.keycode_or_keysym;
                } else {
                    uint32_t sym = msg->u.key.keycode_or_keysym;
                    if (!keysym_to_evdev(sym, &evdev, &need_shift)) {
                        /* Fallback for X11 Unicode keysym (0x01000100..0x0110FFFF) */
                        if (state == 1u && sym >= 0x01000100u && sym <= 0x0110FFFFu) {
                            uint32_t cp = sym & 0x001FFFFFu;
                            if (is_valid_xkb_cp(cp)) {
                                inject_unicode_codepoints(app, &cp, 1u);
                            }
                        }
                        break;
                    }
                }
                if (!ensure_us_keymap(app)) break;

                bool synth_shift = need_shift && ((app->mods_depressed & 1u) == 0u);
                if (synth_shift && state == 1u) {
                    g_wl.proxy_marshal((struct wl_proxy *)app->vkbd, ZWP_VKBD_KEY_OP, ts, 42u, 1u);
                    g_wl.proxy_marshal((struct wl_proxy *)app->vkbd, ZWP_VKBD_MODIFIERS_OP,
                                       app->mods_depressed | 1u, 0u, app->mods_locked, 0u);
                }

                g_wl.proxy_marshal((struct wl_proxy *)app->vkbd, ZWP_VKBD_KEY_OP, ts, evdev, state);

                if (evdev == 58u && state == 1u) { /* CapsLock toggle */
                    app->mods_locked ^= 2u;
                    g_wl.proxy_marshal((struct wl_proxy *)app->vkbd, ZWP_VKBD_MODIFIERS_OP,
                                       app->mods_depressed, 0u, app->mods_locked, 0u);
                } else {
                    uint32_t mbit = modifier_bit_for_evdev(evdev);
                    if (mbit != 0u) {
                        if (state) app->mods_depressed |= mbit;
                        else       app->mods_depressed &= ~mbit;
                        g_wl.proxy_marshal((struct wl_proxy *)app->vkbd, ZWP_VKBD_MODIFIERS_OP,
                                           app->mods_depressed, 0u, app->mods_locked, 0u);
                    }
                }

                if (synth_shift && state == 1u) {
                    g_wl.proxy_marshal((struct wl_proxy *)app->vkbd, ZWP_VKBD_KEY_OP, ts, 42u, 0u);
                    g_wl.proxy_marshal((struct wl_proxy *)app->vkbd, ZWP_VKBD_MODIFIERS_OP,
                                       app->mods_depressed, 0u, app->mods_locked, 0u);
                }
            }
            break;

        case UML_CTRL_INPUT_TEXT_UTF8:
            if (app->vkbd && msg->u.text.utf8 && msg->u.text.len > 0u) {
                uint32_t cps[UML_CTRL_MAX_TEXT_LEN];
                size_t cp_count = 0u;
                const uint8_t *s = msg->u.text.utf8;
                size_t i = 0u, n = msg->u.text.len;
                while (i < n && cp_count < UML_CTRL_MAX_TEXT_LEN) {
                    uint32_t cp = 0u;
                    uint8_t b0 = s[i];
                    if (b0 < 0x80u) {
                        cp = b0;
                        i += 1u;
                    } else if ((b0 & 0xE0u) == 0xC0u && i + 1u < n &&
                               (s[i + 1u] & 0xC0u) == 0x80u) {
                        cp = ((uint32_t)(b0 & 0x1Fu) << 6) | (uint32_t)(s[i + 1u] & 0x3Fu);
                        if (cp < 0x80u) cp = 0u;
                        i += 2u;
                    } else if ((b0 & 0xF0u) == 0xE0u && i + 2u < n &&
                               (s[i + 1u] & 0xC0u) == 0x80u &&
                               (s[i + 2u] & 0xC0u) == 0x80u) {
                        cp = ((uint32_t)(b0 & 0x0Fu) << 12)
                           | ((uint32_t)(s[i + 1u] & 0x3Fu) << 6)
                           | (uint32_t)(s[i + 2u] & 0x3Fu);
                        if (cp < 0x800u) cp = 0u;
                        i += 3u;
                    } else if ((b0 & 0xF8u) == 0xF0u && i + 3u < n &&
                               (s[i + 1u] & 0xC0u) == 0x80u &&
                               (s[i + 2u] & 0xC0u) == 0x80u &&
                               (s[i + 3u] & 0xC0u) == 0x80u) {
                        cp = ((uint32_t)(b0 & 0x07u) << 18)
                           | ((uint32_t)(s[i + 1u] & 0x3Fu) << 12)
                           | ((uint32_t)(s[i + 2u] & 0x3Fu) << 6)
                           | (uint32_t)(s[i + 3u] & 0x3Fu);
                        if (cp < 0x10000u || cp > 0x10FFFFu) cp = 0u;
                        i += 4u;
                    } else {
                        i += 1u;
                        continue;
                    }
                    if (is_valid_xkb_cp(cp)) {
                        cps[cp_count++] = cp;
                    }
                }
                if (cp_count > 0u) {
                    inject_unicode_codepoints(app, cps, cp_count);
                }
            }
            break;

        case UML_CTRL_SET_GENERATION:
            if (uml_shm_writer_set_generation(&app->writer, msg->u.set_generation.generation)
                    && app->writer.generation_pending) {
                // Capture the new output mode. A queued copy may still target the old mode.
                app->pending_full_frame = true;
                destroy_active_frame(app);
                start_capture(app);
            }
            break;

        case UML_CTRL_REQUEST_FULL_FRAME:
            app->pending_full_frame = true;
            if (app->active_frame && app->active_frame_waiting_damage) {
                /* Cancel parked copy_with_damage() so static desktops emit immediately */
                destroy_active_frame(app);
                start_capture(app);
            } else if (!app->active_frame) {
                start_capture(app);
            }
            break;

        default:
            break;
    }
}

static void drain_ctrl_rx(CaptureApp *app) {
    while (app->ctrl_rx_len < CTRL_RX_BUF_CAP) {
        ssize_t n = read(app->ctrl_fd, app->ctrl_rx + app->ctrl_rx_len,
                         CTRL_RX_BUF_CAP - app->ctrl_rx_len);
        if (n > 0) {
            app->ctrl_rx_len += (size_t)n;
        } else if (n == 0) {
            app->ctrl_closed = true;
            break;
        } else {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) break;
            app->ctrl_closed = true;
            break;
        }
    }

    size_t offset = 0u;
    while (offset < app->ctrl_rx_len) {
        UmlCtrlMessage msg;
        size_t consumed = 0u;
        UmlCtrlParseStatus st = uml_shm_ctrl_parse(
            app->ctrl_rx + offset, app->ctrl_rx_len - offset, &msg, &consumed);
        if (st == UML_CTRL_OK) {
            handle_ctrl_message(app, &msg);
            offset += consumed;
        } else if (st == UML_CTRL_NEED_MORE) {
            break;
        } else {
            /* Protocol framing violation -> close cleanly */
            app->ctrl_closed = true;
            return;
        }
    }
    if (offset > 0u) {
        size_t rem = app->ctrl_rx_len - offset;
        if (rem > 0u) {
            memmove(app->ctrl_rx, app->ctrl_rx + offset, rem);
        }
        app->ctrl_rx_len = rem;
    }
}

/* -------------------------------------------------------------------------
 * Cleanup & Main Entry
 * ------------------------------------------------------------------------- */
static void cleanup_app(CaptureApp *app) {
    destroy_active_frame(app);
    shm_buffer_destroy(&app->wl_buf);

    if (g_wl.proxy_destroy) {
        if (app->vkbd) {
            g_wl.proxy_marshal((struct wl_proxy *)app->vkbd, ZWP_VKBD_DESTROY_OP);
            g_wl.proxy_destroy((struct wl_proxy *)app->vkbd);
        }
        if (app->vkbd_mgr) {
            g_wl.proxy_destroy((struct wl_proxy *)app->vkbd_mgr);
        }
        if (app->vptr) {
            g_wl.proxy_marshal((struct wl_proxy *)app->vptr, ZWLR_VPTR_DESTROY_OP);
            g_wl.proxy_destroy((struct wl_proxy *)app->vptr);
        }
        if (app->vptr_mgr) {
            g_wl.proxy_marshal((struct wl_proxy *)app->vptr_mgr, ZWLR_VPTR_MGR_DESTROY_OP);
            g_wl.proxy_destroy((struct wl_proxy *)app->vptr_mgr);
        }
        if (app->screencopy_mgr) {
            g_wl.proxy_marshal((struct wl_proxy *)app->screencopy_mgr, ZWLR_SCREENCOPY_MGR_DESTROY_OP);
            g_wl.proxy_destroy((struct wl_proxy *)app->screencopy_mgr);
        }
        if (app->seat) g_wl.proxy_destroy((struct wl_proxy *)app->seat);
        if (app->output) g_wl.proxy_destroy((struct wl_proxy *)app->output);
        if (app->shm) g_wl.proxy_destroy((struct wl_proxy *)app->shm);
        if (app->registry) g_wl.proxy_destroy((struct wl_proxy *)app->registry);
        if (app->display) g_wl.display_disconnect(app->display);
    }

    uml_shm_writer_destroy(&app->writer);
    if (app->shm_fd >= 0) close(app->shm_fd);
    if (app->ctrl_fd >= 0) close(app->ctrl_fd);
    if (g_wl.lib) dlclose(g_wl.lib);
}

static bool parse_fd_arg(const char *arg, int *out_fd) {
    if (!arg || !*arg) return false;
    char *end = NULL;
    errno = 0;
    long v = strtol(arg, &end, 10);
    if (errno != 0 || !end || *end != '\0' || v < 0 || v > 1048576) return false;
    *out_fd = (int)v;
    return true;
}

int main(int argc, char **argv) {
    CaptureApp app;
    memset(&app, 0, sizeof(app));
    app.shm_fd = -1;
    app.ctrl_fd = -1;

    const char *runtime_dir_arg = NULL;
    for (int i = 1; i < argc; ++i) {
        if (strcmp(argv[i], "--shm-fd") == 0 && i + 1 < argc) {
            if (!parse_fd_arg(argv[++i], &app.shm_fd)) return 2;
        } else if (strcmp(argv[i], "--ctrl-fd") == 0 && i + 1 < argc) {
            if (!parse_fd_arg(argv[++i], &app.ctrl_fd)) return 2;
        } else if (strcmp(argv[i], "--runtime-dir") == 0 && i + 1 < argc) {
            runtime_dir_arg = argv[++i];
        } else {
            return 2;
        }
    }
    if (app.shm_fd < 0 || app.ctrl_fd < 0) {
        return 2;
    }

    signal(SIGPIPE, SIG_IGN);
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = handle_signal;
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);

    char runtime_dir[PATH_MAX];
    if (runtime_dir_arg && runtime_dir_arg[0] != '\0') {
        snprintf(runtime_dir, sizeof(runtime_dir), "%s", runtime_dir_arg);
    } else {
        const char *env_rt = getenv("XDG_RUNTIME_DIR");
        if (env_rt && env_rt[0] != '\0') {
            snprintf(runtime_dir, sizeof(runtime_dir), "%s", env_rt);
        } else {
            snprintf(runtime_dir, sizeof(runtime_dir), "/run/user/%u", (unsigned)geteuid());
        }
    }
    (void)setenv("XDG_RUNTIME_DIR", runtime_dir, 1);

    char wayland_display[64];
    char initial_gen[64];
    read_desktop_clients_json(runtime_dir, wayland_display, sizeof(wayland_display),
                              initial_gen, sizeof(initial_gen));
    discover_wayland_display(runtime_dir, wayland_display, sizeof(wayland_display));

    if (!wl_api_load()) {
        (void)write_all_blocking(app.ctrl_fd, UML_SHM_ERROR_INIT_BANNER,
                                 strlen(UML_SHM_ERROR_INIT_BANNER));
        cleanup_app(&app);
        return 1;
    }

    app.display = g_wl.display_connect(wayland_display);
    if (!app.display) {
        (void)write_all_blocking(app.ctrl_fd, UML_SHM_ERROR_INIT_BANNER,
                                 strlen(UML_SHM_ERROR_INIT_BANNER));
        cleanup_app(&app);
        return 1;
    }

    app.registry = (struct wl_registry *)g_wl.proxy_marshal_constructor(
        (struct wl_proxy *)app.display, WL_DISPLAY_GET_REGISTRY_OP,
        g_wl.registry_interface, NULL);
    if (!app.registry) {
        (void)write_all_blocking(app.ctrl_fd, UML_SHM_ERROR_INIT_BANNER,
                                 strlen(UML_SHM_ERROR_INIT_BANNER));
        cleanup_app(&app);
        return 1;
    }
    (void)g_wl.proxy_add_listener((struct wl_proxy *)app.registry,
                                  (void (**)(void))&g_registry_listener, &app);
    if (g_wl.display_roundtrip(app.display) < 0 ||
        !app.shm || !app.output || !app.screencopy_mgr) {
        (void)write_all_blocking(app.ctrl_fd, UML_SHM_ERROR_INIT_BANNER,
                                 strlen(UML_SHM_ERROR_INIT_BANNER));
        cleanup_app(&app);
        return 1;
    }

    if (app.vptr_mgr) {
        if (app.vptr_mgr_ver >= 2u && app.output) {
            app.vptr = (struct zwlr_virtual_pointer_v1 *)g_wl.proxy_marshal_constructor(
                (struct wl_proxy *)app.vptr_mgr, ZWLR_VPTR_MGR_CREATE_WITH_OUTPUT_OP,
                &g_zwlr_virtual_pointer_v1_interface, app.seat, app.output, NULL);
        } else {
            app.vptr = (struct zwlr_virtual_pointer_v1 *)g_wl.proxy_marshal_constructor(
                (struct wl_proxy *)app.vptr_mgr, ZWLR_VPTR_MGR_CREATE_OP,
                &g_zwlr_virtual_pointer_v1_interface, app.seat, NULL);
        }
    }
    if (app.vkbd_mgr && app.seat) {
        app.vkbd = (struct zwp_virtual_keyboard_v1 *)g_wl.proxy_marshal_constructor(
            (struct wl_proxy *)app.vkbd_mgr, ZWP_VKBD_MGR_CREATE_OP,
            &g_zwp_virtual_keyboard_v1_interface, app.seat, NULL);
        if (app.vkbd) {
            /* Upload the default US XKB keymap eagerly at startup so the first
             * keystroke never pays a cold libxkbcommon compilation latency spike. */
            (void)ensure_us_keymap(&app);
            (void)g_wl.display_flush(app.display);
        }
    }

    if (!uml_shm_writer_init(&app.writer, app.shm_fd, UML_SHM_DEFAULT_SLOTS)) {
        (void)write_all_blocking(app.ctrl_fd, UML_SHM_ERROR_INIT_BANNER,
                                 strlen(UML_SHM_ERROR_INIT_BANNER));
        cleanup_app(&app);
        return 1;
    }
    if (initial_gen[0] != '\0') {
        (void)uml_shm_writer_set_generation(&app.writer, initial_gen);
    }

    if (!write_all_blocking(app.ctrl_fd, UML_SHM_READY_BANNER, strlen(UML_SHM_READY_BANNER))) {
        cleanup_app(&app);
        return 1;
    }

    int ctrl_flags = fcntl(app.ctrl_fd, F_GETFL);
    if (ctrl_flags >= 0) {
        (void)fcntl(app.ctrl_fd, F_SETFL, ctrl_flags | O_NONBLOCK);
    }

    /* Kick off immediate first-frame capture */
    start_capture(&app);

    const int wl_fd = g_wl.display_get_fd(app.display);
    while (!g_stop && !app.ctrl_closed && !app.fatal_error) {
        while (g_wl.display_prepare_read(app.display) != 0) {
            if (g_wl.display_dispatch_pending(app.display) < 0) {
                app.fatal_error = true;
                break;
            }
        }
        if (g_stop || app.ctrl_closed || app.fatal_error) {
            g_wl.display_cancel_read(app.display);
            break;
        }

        bool wl_need_write = false;
        if (g_wl.display_flush(app.display) < 0) {
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                wl_need_write = true;
            } else {
                g_wl.display_cancel_read(app.display);
                app.fatal_error = true;
                break;
            }
        }

        int timeout_ms = 500;
        if (app.retry_after_ns > 0u) {
            uint64_t now = monotonic_ns();
            if (now >= app.retry_after_ns) {
                timeout_ms = 0;
            } else {
                uint64_t diff_ms = (app.retry_after_ns - now) / 1000000ull + 1ull;
                timeout_ms = diff_ms > 500u ? 500 : (int)diff_ms;
            }
        }

        struct pollfd pfds[2];
        pfds[0].fd = wl_fd;
        pfds[0].events = (short)(POLLIN | (wl_need_write ? POLLOUT : 0));
        pfds[0].revents = 0;
        pfds[1].fd = app.ctrl_fd;
        pfds[1].events = (short)(POLLIN | (app.notify_in_flight ? POLLOUT : 0));
        pfds[1].revents = 0;

        int prc = poll(pfds, 2, timeout_ms);
        if (prc < 0) {
            g_wl.display_cancel_read(app.display);
            if (errno == EINTR) continue;
            app.fatal_error = true;
            break;
        }

        if (pfds[0].revents & (POLLERR | POLLHUP | POLLNVAL)) {
            g_wl.display_cancel_read(app.display);
            app.fatal_error = true;
            break;
        }

        if (pfds[0].revents & POLLIN) {
            if (g_wl.display_read_events(app.display) < 0) {
                app.fatal_error = true;
                break;
            }
            if (g_wl.display_dispatch_pending(app.display) < 0) {
                app.fatal_error = true;
                break;
            }
        } else {
            g_wl.display_cancel_read(app.display);
        }

        if (pfds[1].revents & POLLOUT) {
            flush_notify(&app);
        }
        if (pfds[1].revents & POLLIN) {
            drain_ctrl_rx(&app);
        }
        if (pfds[1].revents & (POLLERR | POLLHUP | POLLNVAL)) {
            app.ctrl_closed = true;
        }

        if (!app.active_frame && app.retry_after_ns > 0u && monotonic_ns() >= app.retry_after_ns) {
            start_capture(&app);
        }
    }

    cleanup_app(&app);
    return app.fatal_error ? 1 : 0;
}
