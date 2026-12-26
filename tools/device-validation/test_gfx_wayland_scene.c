/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Native ASan/UBSan protocol test for gfx_wayland_scene.c xdg-shell state machine
 * against real libwayland-client.so.0 over an AF_UNIX socketpair. */
#define GFX_SCENE_TEST 1
#include "gfx_wayland_scene.c"

#include <assert.h>
#include <pthread.h>
#include <stdatomic.h>

typedef struct MockWlServer {
    int             fd;
    pthread_t       tid;
    bool            advertise_xdg;
    bool            send_initial_configure;
    int32_t         initial_w;
    int32_t         initial_h;
    atomic_bool     stop;
    uint32_t        reg_id;
    uint32_t        comp_id;
    uint32_t        wm_base_id;
    uint32_t        output_id;
    uint32_t        surf_id;
    uint32_t        xdg_surf_id;
    uint32_t        xdg_tl_id;
    uint32_t        last_frame_cb_id;
    atomic_uint     seen_pong_serial;
    atomic_uint     seen_ack_serial;
    atomic_uint     seen_ack_count;
    atomic_int      seen_geom_w;
    atomic_int      seen_geom_h;
    atomic_uint     seen_commits;
    atomic_uint     seen_frame_reqs;
    char            seen_app_id[64];
    char            seen_title[128];
} MockWlServer;

static bool write_all(int fd, const void *buf, size_t n) {
    const uint8_t *p = (const uint8_t *)buf;
    while (n > 0u) {
        ssize_t w = write(fd, p, n);
        if (w < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        p += (size_t)w;
        n -= (size_t)w;
    }
    return true;
}

static bool read_all(int fd, void *buf, size_t n) {
    uint8_t *p = (uint8_t *)buf;
    while (n > 0u) {
        ssize_t r = read(fd, p, n);
        if (r < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (r == 0) return false;
        p += (size_t)r;
        n -= (size_t)r;
    }
    return true;
}

static void send_wl_msg(int fd, uint32_t obj_id, uint16_t opcode,
                        const void *payload, size_t payload_bytes) {
    uint32_t hdr[2];
    hdr[0] = obj_id;
    hdr[1] = (((uint32_t)(8u + payload_bytes)) << 16) | (uint32_t)opcode;
    assert(write_all(fd, hdr, sizeof(hdr)));
    if (payload_bytes > 0u) {
        assert(write_all(fd, payload, payload_bytes));
    }
}

static void send_registry_global(int fd, uint32_t reg_id, uint32_t name_id,
                                 const char *iface, uint32_t version) {
    uint32_t slen = (uint32_t)strlen(iface) + 1u;
    uint32_t padded = (slen + 3u) & ~3u;
    uint8_t buf[128];
    memset(buf, 0, sizeof(buf));
    uint32_t off = 0u;
    memcpy(buf + off, &name_id, 4u); off += 4u;
    memcpy(buf + off, &slen, 4u); off += 4u;
    memcpy(buf + off, iface, slen); off += padded;
    memcpy(buf + off, &version, 4u); off += 4u;
    /* wl_registry.global opcode = 0 */
    send_wl_msg(fd, reg_id, 0u, buf, off);
}

static void send_xdg_configure(int fd, uint32_t tl_id, uint32_t xs_id,
                               int32_t w, int32_t h, uint32_t serial) {
    /* xdg_toplevel.configure(op=0): int32 width, int32 height, array states (len=0) */
    uint32_t tl_payload[3] = {(uint32_t)w, (uint32_t)h, 0u};
    send_wl_msg(fd, tl_id, 0u, tl_payload, sizeof(tl_payload));
    /* xdg_surface.configure(op=0): uint32 serial */
    send_wl_msg(fd, xs_id, 0u, &serial, sizeof(serial));
}

static void *mock_wl_server_thread(void *arg) {
    MockWlServer *s = (MockWlServer *)arg;
    while (!atomic_load(&s->stop)) {
        struct pollfd pfd = {.fd = s->fd, .events = POLLIN, .revents = 0};
        int pr = poll(&pfd, 1, 20);
        if (pr <= 0) continue;
        if (pfd.revents & (POLLHUP | POLLERR)) break;
        uint32_t hdr[2];
        if (!read_all(s->fd, hdr, sizeof(hdr))) break;
        uint32_t obj = hdr[0];
        uint32_t sz = hdr[1] >> 16;
        uint16_t op = (uint16_t)(hdr[1] & 0xFFFFu);
        assert(sz >= 8u && sz <= 4096u);
        uint32_t body_len = sz - 8u;
        uint8_t body[4096];
        if (body_len > 0u) {
            if (!read_all(s->fd, body, body_len)) break;
        }
        if (obj == 1u && op == 0u && body_len >= 4u) {
            /* wl_display.sync(new_id cb) -> wl_callback.done + wl_display.delete_id */
            uint32_t cb_id = 0u;
            memcpy(&cb_id, body, 4u);
            uint32_t done_arg = 0u;
            send_wl_msg(s->fd, cb_id, 0u, &done_arg, sizeof(done_arg));
            send_wl_msg(s->fd, 1u, 1u, &cb_id, sizeof(cb_id));
        } else if (obj == 1u && op == 1u && body_len >= 4u) {
            /* wl_display.get_registry(new_id reg) */
            memcpy(&s->reg_id, body, 4u);
            send_registry_global(s->fd, s->reg_id, 1u, "wl_compositor", 4u);
            if (s->advertise_xdg) {
                send_registry_global(s->fd, s->reg_id, 2u, "xdg_wm_base", 2u);
            }
            send_registry_global(s->fd, s->reg_id, 3u, "wl_output", 2u);
        } else if (obj == s->reg_id && op == 0u && body_len >= 12u) {
            /* wl_registry.bind(uint name, string iface, uint ver, new_id id) */
            uint32_t name = 0u, slen = 0u;
            memcpy(&name, body, 4u);
            memcpy(&slen, body + 4u, 4u);
            uint32_t padded = (slen + 3u) & ~3u;
            uint32_t new_id = 0u;
            if (8u + padded + 8u <= body_len) {
                memcpy(&new_id, body + 8u + padded + 4u, 4u);
            }
            if (name == 1u) s->comp_id = new_id;
            else if (name == 2u) s->wm_base_id = new_id;
            else if (name == 3u) s->output_id = new_id;
        } else if (s->comp_id && obj == s->comp_id && op == 0u && body_len >= 4u) {
            /* wl_compositor.create_surface(new_id surf) */
            memcpy(&s->surf_id, body, 4u);
        } else if (s->wm_base_id && obj == s->wm_base_id && op == XDG_WM_BASE_GET_XDG_SURFACE_OP &&
                   body_len >= 8u) {
            uint32_t xs = 0u, sf = 0u;
            memcpy(&xs, body, 4u);
            memcpy(&sf, body + 4u, 4u);
            assert(sf == s->surf_id);
            s->xdg_surf_id = xs;
        } else if (s->wm_base_id && obj == s->wm_base_id && op == XDG_WM_BASE_PONG_OP &&
                   body_len >= 4u) {
            uint32_t ser = 0u;
            memcpy(&ser, body, 4u);
            atomic_store(&s->seen_pong_serial, ser);
        } else if (s->xdg_surf_id && obj == s->xdg_surf_id && op == XDG_SURFACE_GET_TOPLEVEL_OP &&
                   body_len >= 4u) {
            memcpy(&s->xdg_tl_id, body, 4u);
        } else if (s->xdg_surf_id && obj == s->xdg_surf_id && op == XDG_SURFACE_ACK_CONFIGURE_OP &&
                   body_len >= 4u) {
            uint32_t ser = 0u;
            memcpy(&ser, body, 4u);
            atomic_store(&s->seen_ack_serial, ser);
            atomic_fetch_add(&s->seen_ack_count, 1u);
        } else if (s->xdg_surf_id && obj == s->xdg_surf_id && op == XDG_SURFACE_SET_GEOMETRY_OP &&
                   body_len >= 16u) {
            int32_t gw = 0, gh = 0;
            memcpy(&gw, body + 8u, 4u);
            memcpy(&gh, body + 12u, 4u);
            atomic_store(&s->seen_geom_w, gw);
            atomic_store(&s->seen_geom_h, gh);
        } else if (s->xdg_tl_id && obj == s->xdg_tl_id && op == XDG_TOPLEVEL_SET_APP_ID_OP &&
                   body_len >= 4u) {
            uint32_t slen = 0u;
            memcpy(&slen, body, 4u);
            if (slen > 0u && 4u + slen <= body_len) {
                size_t cp = slen < sizeof(s->seen_app_id) ? slen : sizeof(s->seen_app_id) - 1u;
                memcpy(s->seen_app_id, body + 4u, cp);
                s->seen_app_id[cp] = '\0';
            }
        } else if (s->xdg_tl_id && obj == s->xdg_tl_id && op == XDG_TOPLEVEL_SET_TITLE_OP &&
                   body_len >= 4u) {
            uint32_t slen = 0u;
            memcpy(&slen, body, 4u);
            if (slen > 0u && 4u + slen <= body_len) {
                size_t cp = slen < sizeof(s->seen_title) ? slen : sizeof(s->seen_title) - 1u;
                memcpy(s->seen_title, body + 4u, cp);
                s->seen_title[cp] = '\0';
            }
        } else if (s->surf_id && obj == s->surf_id && op == WL_SURFACE_COMMIT_OP) {
            uint32_t c = atomic_fetch_add(&s->seen_commits, 1u) + 1u;
            if (c == 1u && s->send_initial_configure && s->wm_base_id && s->xdg_surf_id && s->xdg_tl_id) {
                uint32_t ping_ser = 0x1001u;
                send_wl_msg(s->fd, s->wm_base_id, 0u, &ping_ser, sizeof(ping_ser));
                send_xdg_configure(s->fd, s->xdg_tl_id, s->xdg_surf_id,
                                   s->initial_w, s->initial_h, 0x2001u);
            }
        } else if (s->surf_id && obj == s->surf_id && op == WL_SURFACE_FRAME_OP && body_len >= 4u) {
            uint32_t cb_id = 0u;
            memcpy(&cb_id, body, 4u);
            s->last_frame_cb_id = cb_id;
            atomic_fetch_add(&s->seen_frame_reqs, 1u);
            uint32_t cb_time = 4242u;
            send_wl_msg(s->fd, cb_id, 0u, &cb_time, sizeof(cb_time));
            send_wl_msg(s->fd, 1u, 1u, &cb_id, sizeof(cb_id));
        }
    }
    return NULL;
}

static void test_xdg_shell_full_lifecycle(void) {
    int pair[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, pair) == 0);
    MockWlServer srv;
    memset(&srv, 0, sizeof(srv));
    srv.fd = pair[1];
    srv.advertise_xdg = true;
    srv.send_initial_configure = true;
    srv.initial_w = 320;
    srv.initial_h = 240;
    assert(pthread_create(&srv.tid, NULL, mock_wl_server_thread, &srv) == 0);

    XdgWindowState win;
    memset(&win, 0, sizeof(win));
    assert(scene_wl_load(&win.api));
    win.disp_cb_cap = 16;
    win.disp_cb_us = (uint64_t *)calloc(16u, sizeof(uint64_t));
    struct wl_display *dpy = win.api.connect_to_fd(pair[0]);
    assert(dpy != NULL);

    int rc = xdg_window_init_on_display(&win, dpy, 256, 192,
                                        "orchestella-gfx-scene", "L2 Test (r15_b1)", 2000);
    assert(rc == 0);
    assert(win.configured && win.acked_count == 1 && win.ping_count == 1);
    assert(win.window_id == srv.surf_id && win.window_id > 0u);
    assert(win.width == 320 && win.height == 240);
    assert(!win.mapped && !win.output_entered && !win.resize_pending && !win.close_requested);
    assert(win.api.roundtrip(dpy) >= 0);
    assert(atomic_load(&srv.seen_pong_serial) == 0x1001u);
    assert(atomic_load(&srv.seen_ack_serial) == 0x2001u);
    assert(atomic_load(&srv.seen_geom_w) == 320 && atomic_load(&srv.seen_geom_h) == 240);
    assert(strcmp(srv.seen_app_id, "orchestella-gfx-scene") == 0);
    assert(strcmp(srv.seen_title, "L2 Test (r15_b1)") == 0);

    /* Simulate mapping + frame callback + output enter. */
    win.mapped = true;
    xdg_window_request_frame_callback(&win, 11);
    xdg_window_request_frame_callback(&win, 12);
    assert(win.frame_cb_seq == 11);
    assert(win.frame_cb_pending);
    assert(win.api.flush(dpy) >= 0);
    for (int i = 0; i < 20 && win.frame_cb_pending; ++i) {
        assert(xdg_window_pump_events(&win, 20));
    }
    assert(!win.frame_cb_pending && win.frame_callbacks == 1 && win.disp_cb_n == 1);
    assert(win.frame_cb_seq == 0);
    assert(atomic_load(&srv.seen_frame_reqs) == 1u);

    /* Client binds wl_output so compositor can deliver a valid wl_surface.enter(output) event. */
    const struct wl_interface *output_if = dlsym(win.api.lib, "wl_output_interface");
    assert(output_if != NULL);
    struct wl_proxy *wl_out = win.api.bind_ver(win.registry, WL_REGISTRY_BIND_OP,
                                               output_if, 1u, 3u, "wl_output", 1u, NULL);
    assert(wl_out != NULL && win.api.roundtrip(dpy) >= 0 && srv.output_id > 0u);
    uint32_t out_obj = srv.output_id;
    send_wl_msg(srv.fd, srv.surf_id, 0u, &out_obj, sizeof(out_obj));
    assert(xdg_window_pump_events(&win, 50));
    assert(win.output_entered && win.output_enter_count == 1);
    win.api.destroy(wl_out);

    /* Compositor sends resize configure (640x480) -> client acks & sets resize_pending. */
    send_xdg_configure(srv.fd, srv.xdg_tl_id, srv.xdg_surf_id, 640, 480, 0x2002u);
    assert(xdg_window_pump_events(&win, 50));
    assert(win.resize_pending && win.width == 640 && win.height == 480 && win.acked_count == 2);
    assert(win.api.roundtrip(dpy) >= 0);
    assert(atomic_load(&srv.seen_ack_serial) == 0x2002u);
    assert(atomic_load(&srv.seen_geom_w) == 640 && atomic_load(&srv.seen_geom_h) == 480);

    /* Compositor sends xdg_toplevel.close (opcode 1, empty payload). */
    send_wl_msg(srv.fd, srv.xdg_tl_id, 1u, NULL, 0u);
    assert(xdg_window_pump_events(&win, 50));
    assert(win.close_requested);

    xdg_window_destroy(&win);
    atomic_store(&srv.stop, true);
    shutdown(srv.fd, SHUT_RDWR);
    pthread_join(srv.tid, NULL);
    close(srv.fd);
    puts("PASS test_xdg_shell_full_lifecycle");
}

static void test_missing_xdg_wm_base_fails_cleanly(void) {
    int pair[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, pair) == 0);
    MockWlServer srv;
    memset(&srv, 0, sizeof(srv));
    srv.fd = pair[1];
    srv.advertise_xdg = false;
    assert(pthread_create(&srv.tid, NULL, mock_wl_server_thread, &srv) == 0);

    XdgWindowState win;
    memset(&win, 0, sizeof(win));
    assert(scene_wl_load(&win.api));
    struct wl_display *dpy = win.api.connect_to_fd(pair[0]);
    assert(dpy != NULL);

    int rc = xdg_window_init_on_display(&win, dpy, 256, 192,
                                        "orchestella-gfx-scene", "No XDG", 500);
    assert(rc == -5); /* strict xdg_wm_base required; never falls back to bare surface */

    xdg_window_destroy(&win);
    atomic_store(&srv.stop, true);
    shutdown(srv.fd, SHUT_RDWR);
    pthread_join(srv.tid, NULL);
    close(srv.fd);
    puts("PASS test_missing_xdg_wm_base_fails_cleanly");
}

static void test_pixel_pattern_hash_and_percentiles(void) {
    const int w = 128, h = 72;
    size_t sz = (size_t)w * (size_t)h * 4u;
    uint8_t *f1 = (uint8_t *)malloc(sz);
    uint8_t *f2 = (uint8_t *)malloc(sz);
    assert(f1 && f2);
    fill_moving_bars_bgra(f1, w, h, 1);
    fill_moving_bars_bgra(f2, w, h, 2);
    uint64_t h1 = scene_fnv1a64(f1, sz);
    uint64_t h2 = scene_fnv1a64(f2, sz);
    assert(h1 != h2);
    /* Mutating 1 byte changes readback hash. */
    f2[sz - 2u] ^= 0x01u;
    assert(scene_fnv1a64(f2, sz) != h2);
    free(f1);
    free(f2);

    uint64_t vals[10] = {100, 20, 90, 10, 50, 80, 40, 60, 70, 30};
    uint64_t p50 = 0, p95 = 0, mx = 0;
    compute_percentiles_us(vals, 10, &p50, &p95, &mx);
    assert(p50 == 50 && p95 == 90 && mx == 100);

    char tok[64];
    sanitize_token("r15/bad id!@#ok_1", tok, sizeof(tok), "unset");
    assert(strcmp(tok, "r15badidok_1") == 0);
    sanitize_token("", tok, sizeof(tok), "unset");
    assert(strcmp(tok, "unset") == 0);
    puts("PASS test_pixel_pattern_hash_and_percentiles");
}

int main(void) {
    alarm(15);
    test_xdg_shell_full_lifecycle();
    test_missing_xdg_wm_base_fails_cleanly();
    test_pixel_pattern_hash_and_percentiles();
    puts("ALL_GFX_SCENE_XDG_TESTS_PASSED");
    return 0;
}
