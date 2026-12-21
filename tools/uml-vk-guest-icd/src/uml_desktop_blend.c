/* SPDX-License-Identifier: GPL-3.0-or-later
 * Optional labwc-only Pixman OVER backend. The normal Vulkan loader never
 * enables it. Do not call Vulkan here: the guest's remote VkInstance belongs
 * to applications. The authenticated display stream drives host Vulkan compute.
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <poll.h>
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

/* Public libpixman-1 ABI. No private wlroots structures or new DSO dependency. */
enum { SRC = 1, OVER = 3, ARGB = 0x20028888, XRGB = 0x20020888, MAX_PIXELS = 262144 };
typedef struct { int16_t left, top, right, bottom; } Box;
typedef struct { Box bounds; void *data; } Region;
typedef void (*Composite)(int, void *, void *, void *, int, int, int, int, int, int, int, int);
static Composite compose;
static void *(*bits)(uint32_t, int, int, uint32_t *, int);
static int (*unref)(void *);
static uint32_t (*format)(void *);
static void (*init_region)(Region *);
static void (*finish_region)(Region *);
static int (*compute_region)(Region *, void *, void *, void *,
        int16_t, int16_t, int16_t, int16_t, int16_t, int16_t, uint16_t, uint16_t);
static int server = -1, peer = -1;
static pid_t owner;
static uint32_t serial;
static struct sockaddr_un endpoint;
static uint32_t *storage;

static int64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static bool transfer(bool sending, void *p, size_t n, int64_t until) {
    uint8_t *cursor = p;
    while (n) {
        int left = (int)(until - now_ms());
        if (left <= 0) return false;
        ssize_t done = sending ? send(peer, cursor, n, MSG_NOSIGNAL | MSG_DONTWAIT)
                               : recv(peer, cursor, n, MSG_DONTWAIT);
        if (done < 0 && errno == EINTR) continue;
        if (done < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            struct pollfd wait = { peer, sending ? POLLOUT : POLLIN, 0 };
            if (poll(&wait, 1, left) <= 0) return false;
            continue;
        }
        if (done <= 0) return false;
        n -= (size_t)done;
        cursor += done;
    }
    return true;
}

static void disconnect_peer(void) {
    if (peer >= 0) close(peer);
    peer = -1;
}

static bool connected(void) {
    if (peer >= 0) {
        char b;
        if (recv(peer, &b, 1, MSG_PEEK | MSG_DONTWAIT) < 0 &&
                (errno == EAGAIN || errno == EWOULDBLOCK)) return true;
        disconnect_peer();
    }
    peer = accept4(server, NULL, NULL, SOCK_CLOEXEC | SOCK_NONBLOCK);
    if (peer < 0) return false;
    struct ucred cred;
    socklen_t len = sizeof(cred);
    if (getsockopt(peer, SOL_SOCKET, SO_PEERCRED, &cred, &len) ||
            len != sizeof(cred) || cred.uid != geteuid()) {
        disconnect_peer();
        return false;
    }
    return true;
}

__attribute__((constructor)) static void start_desktop(void) {
    const char *enabled = getenv("ORCHESTELLA_DESKTOP_BLEND");
    if (!enabled || strcmp(enabled, "1")) return;
    unsetenv("LD_PRELOAD");
    unsetenv("ORCHESTELLA_DESKTOP_BLEND");
    char exe[64];
    ssize_t len = readlink("/proc/self/exe", exe, sizeof(exe));
    if (len != sizeof("/usr/bin/labwc") - 1 || memcmp(exe, "/usr/bin/labwc", len) ||
            geteuid() < 1000 || geteuid() == 65534 || getuid() != geteuid()) return;
    bits = dlsym(RTLD_NEXT, "pixman_image_create_bits");
    unref = dlsym(RTLD_NEXT, "pixman_image_unref");
    format = dlsym(RTLD_NEXT, "pixman_image_get_format");
    init_region = dlsym(RTLD_NEXT, "pixman_region_init");
    finish_region = dlsym(RTLD_NEXT, "pixman_region_fini");
    compute_region = dlsym(RTLD_NEXT, "pixman_compute_composite_region");
    if (!bits || !unref || !format || !init_region || !finish_region || !compute_region) return;
    struct stat info;
    endpoint.sun_family = AF_UNIX;
    snprintf(endpoint.sun_path, sizeof(endpoint.sun_path), "/run/user/%u/orchestella", geteuid());
    if (lstat(endpoint.sun_path, &info) || !S_ISDIR(info.st_mode) ||
            info.st_uid != geteuid() || (info.st_mode & 0777) != 0700) return;
    snprintf(endpoint.sun_path, sizeof(endpoint.sun_path),
             "/run/user/%u/orchestella/desktop-blend.sock", geteuid());
    if (lstat(endpoint.sun_path, &info) == 0) {
        if (!S_ISSOCK(info.st_mode) || info.st_uid != geteuid() || unlink(endpoint.sun_path)) return;
    }
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) return;
    mode_t previous = umask(0077);
    int result = bind(fd, (struct sockaddr *)&endpoint, sizeof(endpoint));
    umask(previous);
    if (result || listen(fd, 1)) {
        close(fd);
        return;
    }
    owner = getpid();
    server = fd;
}

__attribute__((destructor)) static void stop_desktop(void) {
    if (server < 0 || getpid() != owner) return;
    disconnect_peer();
    close(server);
    unlink(endpoint.sun_path);
    free(storage);
}

/* One exact sample prevents counting a CPU passthrough, a stale shader output,
 * or a channel/order error. Pixel storage is premultiplied, native BGRA bytes. */
static uint32_t expected_over(uint32_t src, uint32_t dst) {
    uint32_t out = 0;
    for (unsigned shift = 0; shift < 32; shift += 8) {
        unsigned c = ((src >> shift) & 255) +
                (((dst >> shift) & 255) * (255 - (src >> 24)) + 127) / 255;
        out |= (c > 255 ? 255 : c) << shift;
    }
    return out;
}

static bool blend(void *src, void *dst, int sx, int sy, int dx, int dy, int w, int h) {
    if (w <= 0 || h <= 0 || w > 4096 || h > 4096 || sx < 0 || sy < 0 ||
            sx > 8192 || sy > 8192 || dx < -8192 || dy < -8192 || dx > 8192 || dy > 8192 ||
            format(src) != ARGB || (format(dst) != ARGB && format(dst) != XRGB) || !connected())
        return false;
    Region region;
    init_region(&region);
    int visible = compute_region(&region, src, NULL, dst, sx, sy, 0, 0, dx, dy, w, h);
    Box box = region.bounds;
    finish_region(&region);
    if (!visible || box.left < 0 || box.top < 0) return false;
    int width = box.right - box.left, height = box.bottom - box.top;
    if (width <= 0 || height <= 0 || width > w || height > h) return false;
    int count = width * height;
    if (count < 256 || count > MAX_PIXELS) return false;
    if (!storage) storage = malloc((2 * MAX_PIXELS + 4) * sizeof(uint32_t));
    if (!storage) return false;
    uint32_t *front = storage + 4, *back = front + count;
    void *a = bits(ARGB, width, height, front, width * 4);
    void *b = bits(ARGB, width, height, back, width * 4);
    bool applied = false;
    if (!a || !b) goto finish;
    // Pixman handles source transform/filter and final destination clipping.
    // Only the GPU mixes the two layers. The original destination stays intact
    // on timeout, rejected output, missing peer or an incomplete read.
    compose(SRC, src, NULL, a, sx + box.left - dx, sy + box.top - dy, 0, 0, 0, 0, width, height);
    int sample = 0;
    while (sample < count && (!(front[sample] >> 24) || (front[sample] >> 24) == 255)) sample++;
    if (sample == count) goto finish;
    compose(SRC, dst, NULL, b, box.left, box.top, 0, 0, 0, 0, width, height);
    uint32_t expected = expected_over(front[sample], back[sample]);
    storage[0] = htonl(0x4f424c31); // OBL1
    storage[1] = htonl(++serial);
    storage[2] = htonl(width);
    storage[3] = htonl(height);
    uint32_t response;
    int64_t until = now_ms() + 180;
    if (!transfer(true, storage, 16 + 8 * count, until) ||
            !transfer(false, &response, 4, until) || response != storage[1] ||
            !transfer(false, back, 4 * count, until) || back[sample] != expected) {
        disconnect_peer();
        goto finish;
    }
    compose(SRC, b, NULL, dst, 0, 0, 0, 0, box.left, box.top, width, height);
    applied = true;
    if (!transfer(true, &response, 4, until)) disconnect_peer();
finish:
    if (a) unref(a);
    if (b) unref(b);
    return applied;
}

__attribute__((visibility("default"))) void pixman_image_composite32(int op, void *src,
        void *mask, void *dst, int sx, int sy, int mx, int my, int dx, int dy, int w, int h) {
    if (!compose) compose = dlsym(RTLD_NEXT, "pixman_image_composite32");
    if (!compose) return;
    if (server >= 0 && op == OVER && !mask && getpid() == owner && gettid() == owner) {
        Dl_info caller;
        if (dladdr(__builtin_return_address(0), &caller) && caller.dli_fname &&
                strstr(caller.dli_fname, "/libwlroots") &&
                blend(src, dst, sx, sy, dx, dy, w, h)) return;
    }
    compose(op, src, mask, dst, sx, sy, mx, my, dx, dy, w, h);
}
