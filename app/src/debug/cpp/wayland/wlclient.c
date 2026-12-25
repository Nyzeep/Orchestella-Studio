// SPDX-License-Identifier: GPL-3.0-or-later
// Real lightweight Linux user-space Wayland client (wl_shm + xdg_shell + wl_seat).
// Communicates solely over pre-connected AF_UNIX socket fd 3 using standard
// Wayland v1 wire framing and sealed memfd_create() double-buffered pools.
// Zero Android APIs, zero X11, zero filesystem paths, zero arbitrary shaders.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <unistd.h>

#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001u
#endif
#ifndef MFD_ALLOW_SEALING
#define MFD_ALLOW_SEALING 0x0002u
#endif
#ifndef F_ADD_SEALS
#define F_ADD_SEALS 1033
#endif
#ifndef F_SEAL_SEAL
#define F_SEAL_SEAL 0x0001
#endif
#ifndef F_SEAL_SHRINK
#define F_SEAL_SHRINK 0x0002
#endif
#ifndef F_SEAL_GROW
#define F_SEAL_GROW 0x0004
#endif

typedef uint32_t Word;

enum {
    WIDTH = 480,
    HEIGHT = 300,
    PIXELS = WIDTH * HEIGHT,
    FRAME_BYTES = PIXELS * 4u,
    POOL_BYTES = 2u * FRAME_BYTES,
    ARGB8888 = 0u,
    BTN_LEFT = 0x110u,
    WAYLAND_FD = 3,
    HOME_X = 240,
    HOME_Y = 148,
};

enum {
    OBJ_DISPLAY = 1,
    OBJ_REGISTRY = 2,
    OBJ_DISCOVERY = 3,
    OBJ_COMPOSITOR = 4,
    OBJ_SHM = 5,
    OBJ_WM = 6,
    OBJ_SURFACE = 7,
    OBJ_XDG_SURFACE = 8,
    OBJ_TOPLEVEL = 9,
    OBJ_SHM_POOL = 10,
    OBJ_BUFFER0 = 11,
    OBJ_BUFFER1 = 12,
    OBJ_SEAT = 13,
    OBJ_SEAT_SYNC = 14,
    OBJ_POINTER = 15,
    OBJ_KEYBOARD = 16,
    OBJ_FIRST_CB = 17,
};

struct Message {
    Word object;
    Word header;
    Word args[62];
};

struct Global {
    Word id;
    const char *name;
    Word numeric;
    Word version;
};

struct Theme {
    Word bg;
    Word surface;
    Word fg;
    Word accent;
    Word muted;
};

struct AppState {
    int sock;
    int shm_fd;
    Word *pool;
    int busy[2];
    int argb_ok;
    int caps;
    int ptr_entered;
    int ptr_down;
    int x;
    int y;
    int clicks;
    int tab;
    int show_grid;
    int should_close;
    int dirty;
    int configured;
    int awaiting_frame;
    Word frame_count;
    Word next_cb;
    Word active_cb;
    int max_frames;
    char last_key[16];
    struct Theme theme;
    struct Global globals[4];
};

static volatile sig_atomic_t g_stop;

static void on_stop(int sig) {
    (void)sig;
    g_stop = 1;
}

static int parse_hex_color(const char *s, Word *out) {
    if (!s || s[0] != '#' || strlen(s) != 7) return 0;
    Word v = 0xff000000u;
    for (int i = 1; i <= 6; ++i) {
        char c = s[i];
        Word d;
        if (c >= '0' && c <= '9') d = (Word)(c - '0');
        else if (c >= 'a' && c <= 'f') d = (Word)(10 + c - 'a');
        else if (c >= 'A' && c <= 'F') d = (Word)(10 + c - 'A');
        else return 0;
        v = (v << 4) | d;
    }
    *out = v;
    return 1;
}

static int send_msg(int fd, Word obj, Word op, const Word *args, Word nargs, int pass_fd) {
    struct Message m;
    memset(&m, 0, sizeof m);
    if (nargs > 62) return 0;
    m.object = obj;
    Word bytes = 8u + nargs * 4u;
    m.header = (op & 0xffffu) | (bytes << 16);
    if (nargs && args) memcpy(m.args, args, nargs * 4u);

    struct iovec iov = {&m, bytes};
    char cbuf[CMSG_SPACE(sizeof(int))];
    memset(cbuf, 0, sizeof cbuf);
    struct msghdr mh;
    memset(&mh, 0, sizeof mh);
    mh.msg_iov = &iov;
    mh.msg_iovlen = 1;
    if (pass_fd >= 0) {
        mh.msg_control = cbuf;
        mh.msg_controllen = sizeof cbuf;
        struct cmsghdr *c = CMSG_FIRSTHDR(&mh);
        c->cmsg_level = SOL_SOCKET;
        c->cmsg_type = SCM_RIGHTS;
        c->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(c), &pass_fd, sizeof(int));
    }
    ssize_t n;
    do {
        n = sendmsg(fd, &mh, MSG_NOSIGNAL);
    } while (n < 0 && errno == EINTR);
    return n == (ssize_t)bytes;
}

static int read_exact_close_extra_fds(int fd, void *buf, size_t size) {
    char *cur = (char *)buf;
    while (size) {
        struct iovec iov = {cur, size};
        char cbuf[CMSG_SPACE(sizeof(int) * 4)];
        memset(cbuf, 0, sizeof cbuf);
        struct msghdr mh;
        memset(&mh, 0, sizeof mh);
        mh.msg_iov = &iov;
        mh.msg_iovlen = 1;
        mh.msg_control = cbuf;
        mh.msg_controllen = sizeof cbuf;
        ssize_t n = recvmsg(fd, &mh, MSG_CMSG_CLOEXEC);
        if (n < 0 && errno == EINTR) {
            if (g_stop) return 0;
            continue;
        }
        if (n <= 0) return 0;
        size_t coff = 0;
        while (coff + sizeof(struct cmsghdr) <= mh.msg_controllen) {
            struct cmsghdr *c = (struct cmsghdr *)(cbuf + coff);
            if (c->cmsg_len < sizeof(struct cmsghdr) || coff + c->cmsg_len > mh.msg_controllen) break;
            if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS) {
                for (size_t off = 0; CMSG_LEN(off + sizeof(int)) <= c->cmsg_len; off += sizeof(int)) {
                    int extra;
                    memcpy(&extra, CMSG_DATA(c) + off, sizeof extra);
                    close(extra);
                }
            }
            size_t step = CMSG_ALIGN(c->cmsg_len);
            if (!step) break;
            coff += step;
        }
        cur += n;
        size -= (size_t)n;
    }
    return 1;
}

static int recv_msg(int fd, struct Message *m) {
    if (!read_exact_close_extra_fds(fd, m, 8)) return 0;
    Word bytes = m->header >> 16;
    if (bytes < 8 || bytes > sizeof(*m) || (bytes & 3u)) return 0;
    if (bytes > 8 && !read_exact_close_extra_fds(fd, m->args, bytes - 8u)) return 0;
    return 1;
}

static int bind_global(struct AppState *s, const struct Global *g) {
    if (!g->numeric) return 0;
    Word slen = (Word)strlen(g->name) + 1u;
    Word words = (slen + 3u) / 4u;
    Word args[16];
    memset(args, 0, sizeof args);
    args[0] = g->numeric;
    args[1] = slen;
    memcpy(&args[2], g->name, slen);
    args[2 + words] = 1u;
    args[3 + words] = g->id;
    return send_msg(s->sock, OBJ_REGISTRY, 0, args, 4u + words, -1);
}

static void discover_global(struct AppState *s, const struct Message *m) {
    Word op = m->header & 0xffffu;
    if (m->object != OBJ_REGISTRY || op != 0) return;
    Word bytes = m->header >> 16;
    if (bytes < 16) return;
    Word slen = m->args[1];
    Word words = (slen + 3u) / 4u;
    if (bytes != 8u + (words + 3u) * 4u) return;
    for (int i = 0; i < 4; ++i) {
        size_t want = strlen(s->globals[i].name) + 1u;
        if (slen == want && !memcmp(&m->args[2], s->globals[i].name, want)) {
            s->globals[i].numeric = m->args[0];
            s->globals[i].version = m->args[2 + words];
        }
    }
}

// Compact 5x7 ASCII glyph table (32..95). Rendered strictly in Linux user space.
static const uint8_t *glyph5x7(char c) {
    if (c >= 'a' && c <= 'z') c = (char)(c - 'a' + 'A');
    static const uint8_t blank[7] = {0};
    struct Entry { char ch; uint8_t r[7]; };
    static const struct Entry table[] = {
        {'0', {14, 17, 19, 21, 25, 17, 14}}, {'1', {4, 12, 4, 4, 4, 4, 14}},
        {'2', {14, 17, 1, 6, 8, 16, 31}},   {'3', {30, 1, 1, 14, 1, 1, 30}},
        {'4', {2, 6, 10, 18, 31, 2, 2}},    {'5', {31, 16, 30, 1, 1, 17, 14}},
        {'6', {6, 8, 16, 30, 17, 17, 14}},  {'7', {31, 1, 2, 4, 8, 8, 8}},
        {'8', {14, 17, 17, 14, 17, 17, 14}},{'9', {14, 17, 17, 15, 1, 2, 12}},
        {'A', {14, 17, 17, 31, 17, 17, 17}},{'B', {30, 17, 17, 30, 17, 17, 30}},
        {'C', {14, 17, 16, 16, 16, 17, 14}},{'D', {28, 18, 17, 17, 17, 18, 28}},
        {'E', {31, 16, 16, 30, 16, 16, 31}},{'F', {31, 16, 16, 30, 16, 16, 16}},
        {'G', {14, 17, 16, 23, 17, 17, 15}},{'H', {17, 17, 17, 31, 17, 17, 17}},
        {'I', {14, 4, 4, 4, 4, 4, 14}},     {'J', {7, 2, 2, 2, 18, 18, 12}},
        {'K', {17, 18, 20, 24, 20, 18, 17}},{'L', {16, 16, 16, 16, 16, 16, 31}},
        {'M', {17, 27, 21, 21, 17, 17, 17}},{'N', {17, 25, 21, 19, 17, 17, 17}},
        {'O', {14, 17, 17, 17, 17, 17, 14}},{'P', {30, 17, 17, 30, 16, 16, 16}},
        {'Q', {14, 17, 17, 17, 21, 18, 13}},{'R', {30, 17, 17, 30, 20, 18, 17}},
        {'S', {15, 16, 16, 14, 1, 1, 30}},  {'T', {31, 4, 4, 4, 4, 4, 4}},
        {'U', {17, 17, 17, 17, 17, 17, 14}},{'V', {17, 17, 17, 17, 17, 10, 4}},
        {'W', {17, 17, 17, 21, 21, 27, 17}},{'X', {17, 17, 10, 4, 10, 17, 17}},
        {'Y', {17, 17, 10, 4, 4, 4, 4}},    {'Z', {31, 1, 2, 4, 8, 16, 31}},
        {':', {0, 4, 4, 0, 4, 4, 0}},       {'.', {0, 0, 0, 0, 0, 12, 12}},
        {',', {0, 0, 0, 0, 4, 4, 8}},       {'-', {0, 0, 0, 31, 0, 0, 0}},
        {'/', {1, 2, 2, 4, 8, 8, 16}},      {'_', {0, 0, 0, 0, 0, 0, 31}},
        {'(', {2, 4, 8, 8, 8, 4, 2}},       {')', {8, 4, 2, 2, 2, 4, 8}},
        {'=', {0, 0, 31, 0, 31, 0, 0}},     {'*', {0, 4, 21, 14, 21, 4, 0}},
    };
    for (size_t i = 0; i < sizeof table / sizeof table[0]; ++i) {
        if (table[i].ch == c) return table[i].r;
    }
    return blank;
}

static Word blend(Word dst, Word src, int alpha255) {
    int inv = 255 - alpha255;
    Word r = (((dst >> 16) & 255) * inv + ((src >> 16) & 255) * alpha255) / 255;
    Word g = (((dst >> 8) & 255) * inv + ((src >> 8) & 255) * alpha255) / 255;
    Word b = ((dst & 255) * inv + (src & 255) * alpha255) / 255;
    return 0xff000000u | (r << 16) | (g << 8) | b;
}

static void fill_rect(Word *px, int x0, int y0, int w, int h, Word color) {
    int x1 = x0 + w, y1 = y0 + h;
    if (x0 < 0) x0 = 0;
    if (y0 < 0) y0 = 0;
    if (x1 > WIDTH) x1 = WIDTH;
    if (y1 > HEIGHT) y1 = HEIGHT;
    for (int y = y0; y < y1; ++y) {
        Word *row = px + y * WIDTH;
        for (int x = x0; x < x1; ++x) row[x] = color;
    }
}

static void stroke_rect(Word *px, int x0, int y0, int w, int h, Word color) {
    fill_rect(px, x0, y0, w, 1, color);
    fill_rect(px, x0, y0 + h - 1, w, 1, color);
    fill_rect(px, x0, y0, 1, h, color);
    fill_rect(px, x0 + w - 1, y0, 1, h, color);
}

static void draw_text(Word *px, int x, int y, const char *s, Word color, int scale) {
    for (; *s; ++s) {
        const uint8_t *g = glyph5x7(*s);
        for (int r = 0; r < 7; ++r) {
            for (int c = 0; c < 5; ++c) {
                if (g[r] & (1u << (4 - c))) {
                    fill_rect(px, x + c * scale, y + r * scale, scale, scale, color);
                }
            }
        }
        x += 6 * scale;
    }
}

static void render_frame(const struct AppState *s, Word *px) {
    const struct Theme *t = &s->theme;
    // Background
    fill_rect(px, 0, 0, WIDTH, HEIGHT, t->bg);
    // Header bar
    fill_rect(px, 0, 0, WIDTH, 34, t->surface);
    fill_rect(px, 0, 33, WIDTH, 1, blend(t->surface, t->accent, 110));
    draw_text(px, 14, 13, "ORCHESTELLA WL_SHM CLIENT", t->fg, 1);
    char badge[32];
    snprintf(badge, sizeof badge, "PID %ld", (long)getpid());
    draw_text(px, WIDTH - 14 - (int)strlen(badge) * 6, 13, badge, t->accent, 1);

    // Interactive canvas area
    const int cx = 14, cy = 44, cw = 296, ch = 196;
    fill_rect(px, cx, cy, cw, ch, blend(t->bg, t->surface, 140));
    if (s->show_grid) {
        Word grid = blend(t->bg, t->muted, 48);
        for (int gx = cx + 24; gx < cx + cw; gx += 24) fill_rect(px, gx, cy, 1, ch, grid);
        for (int gy = cy + 24; gy < cy + ch; gy += 24) fill_rect(px, cx, gy, cw, 1, grid);
    }
    stroke_rect(px, cx, cy, cw, ch, blend(t->surface, t->accent, 90));

    // Clamp beacon strictly inside canvas
    int bx = s->x;
    int by = s->y;
    if (bx < cx + 8) bx = cx + 8;
    if (bx > cx + cw - 9) bx = cx + cw - 9;
    if (by < cy + 8) by = cy + 8;
    if (by > cy + ch - 9) by = cy + ch - 9;

    // Crosshair + soft glow
    Word cross = blend(t->bg, t->accent, 120);
    fill_rect(px, cx + 1, by, cw - 2, 1, cross);
    fill_rect(px, bx, cy + 1, 1, ch - 2, cross);
    for (int dy = -26; dy <= 26; ++dy) {
        int py = by + dy;
        if (py <= cy || py >= cy + ch - 1) continue;
        for (int dx = -26; dx <= 26; ++dx) {
            int pxx = bx + dx;
            if (pxx <= cx || pxx >= cx + cw - 1) continue;
            int d2 = dx * dx + dy * dy;
            if (d2 <= 64) {
                px[py * WIDTH + pxx] = t->accent;
            } else if (d2 <= 676) {
                int a = (676 - d2) * 140 / 612;
                px[py * WIDTH + pxx] = blend(px[py * WIDTH + pxx], t->accent, a);
            }
        }
    }
    fill_rect(px, bx - 2, by - 2, 5, 5, t->fg);
    draw_text(px, cx + 8, cy + ch - 14, "DRAG / ARROWS / TAB / SPACE / R", t->muted, 1);

    // Three right-hand live telemetry cards (Tab selects active card)
    const char *titles[3] = {"PROCESS", "INPUT", "BUFFER"};
    char line1[32], line2[32];
    for (int i = 0; i < 3; ++i) {
        int rx = 322, ry = 44 + i * 67, rw = 144, rh = 60;
        int active = (s->tab % 3) == i;
        fill_rect(px, rx, ry, rw, rh, t->surface);
        stroke_rect(px, rx, ry, rw, rh, active ? t->accent : blend(t->surface, t->muted, 80));
        if (active) fill_rect(px, rx, ry, 3, rh, t->accent);
        draw_text(px, rx + 10, ry + 10, titles[i], active ? t->accent : t->fg, 1);
        if (i == 0) {
            snprintf(line1, sizeof line1, "FRAME %u", s->frame_count);
            snprintf(line2, sizeof line2, "LINUX ELF");
        } else if (i == 1) {
            snprintf(line1, sizeof line1, "XY %d,%d", s->x, s->y);
            snprintf(line2, sizeof line2, "K:%s C:%d", s->last_key, s->clicks);
        } else {
            snprintf(line1, sizeof line1, "480X300 SHM");
            snprintf(line2, sizeof line2, "MEMFD %s", s->show_grid ? "GRID" : "FLAT");
        }
        draw_text(px, rx + 10, ry + 26, line1, t->fg, 1);
        draw_text(px, rx + 10, ry + 41, line2, t->muted, 1);
    }

    // Honest footer
    fill_rect(px, 0, HEIGHT - 46, WIDTH, 46, t->surface);
    fill_rect(px, 0, HEIGHT - 46, WIDTH, 1, blend(t->surface, t->muted, 80));
    draw_text(px, 14, HEIGHT - 33, "REAL LINUX MUSL PROCESS  *  SECCOMP + NO_NEW_PRIVS", t->fg, 1);
    draw_text(px, 14, HEIGHT - 18, "CPU WL_SHM DOUBLE BUFFER  *  NOT HOST GPU ACCEL", t->muted, 1);
}

static void handle_key(struct AppState *s, Word key, Word state) {
    if (state != 1) return; // key press only
    s->dirty = 1;
    switch (key) {
        case 105: case 30: s->x -= 12; snprintf(s->last_key, sizeof s->last_key, "LEFT"); break;
        case 106: case 32: s->x += 12; snprintf(s->last_key, sizeof s->last_key, "RIGHT"); break;
        case 103: case 17: s->y -= 12; snprintf(s->last_key, sizeof s->last_key, "UP"); break;
        case 108: case 31: s->y += 12; snprintf(s->last_key, sizeof s->last_key, "DOWN"); break;
        case 15: s->tab = (s->tab + 1) % 3; snprintf(s->last_key, sizeof s->last_key, "TAB"); break;
        case 57: s->show_grid = !s->show_grid; snprintf(s->last_key, sizeof s->last_key, "SPC"); break;
        case 19: s->x = HOME_X; s->y = HOME_Y; s->clicks = 0; snprintf(s->last_key, sizeof s->last_key, "RST"); break;
        case 16: case 1: s->should_close = 1; snprintf(s->last_key, sizeof s->last_key, "QUIT"); break;
        default: snprintf(s->last_key, sizeof s->last_key, "#%u", key); break;
    }
    if (s->x < 0) s->x = 0;
    if (s->x >= WIDTH) s->x = WIDTH - 1;
    if (s->y < 0) s->y = 0;
    if (s->y >= HEIGHT) s->y = HEIGHT - 1;
}

static int commit_next_frame(struct AppState *s) {
    int slot = -1;
    if (!s->busy[0]) slot = 0;
    else if (!s->busy[1]) slot = 1;
    if (slot < 0) return 1; // Wait cleanly for wl_buffer.release.
    s->frame_count++;
    render_frame(s, s->pool + (size_t)slot * PIXELS);
    Word buf_id = (Word)(OBJ_BUFFER0 + slot);
    Word cb_id = s->next_cb++;
    if (s->next_cb > 0x100000u) s->next_cb = OBJ_FIRST_CB;
    s->active_cb = cb_id;
    s->awaiting_frame = 1;
    s->busy[slot] = 1;
    s->dirty = 0;
    Word attach_args[3] = {buf_id, 0, 0};
    Word dmg_args[4] = {0, 0, WIDTH, HEIGHT};
    Word frame_args[1] = {cb_id};
    return send_msg(s->sock, OBJ_SURFACE, 1, attach_args, 3, -1) &&
           send_msg(s->sock, OBJ_SURFACE, 2, dmg_args, 4, -1) &&
           send_msg(s->sock, OBJ_SURFACE, 3, frame_args, 1, -1) &&
           send_msg(s->sock, OBJ_SURFACE, 6, NULL, 0, -1);
}

static int handle_event(struct AppState *s, const struct Message *m, Word sync_target) {
    Word op = m->header & 0xffffu;
    if (m->object == OBJ_DISPLAY && op == 0) return -1; // wl_display.error
    if (m->object == OBJ_DISPLAY && op == 1) return 0;  // delete_id
    if (m->object == OBJ_REGISTRY && sync_target == OBJ_DISCOVERY) {
        discover_global(s, m);
        return 0;
    }
    if (m->object == OBJ_SHM && op == 0) {
        if ((m->header >> 16) == 12 && m->args[0] == ARGB8888) s->argb_ok = 1;
        return 0;
    }
    if (m->object == OBJ_WM && op == 0 && (m->header >> 16) == 12) {
        Word serial = m->args[0];
        return send_msg(s->sock, OBJ_WM, 3, &serial, 1, -1) ? 0 : -1; // pong
    }
    if (m->object == OBJ_TOPLEVEL && op == 0) return 0; // configure
    if (m->object == OBJ_TOPLEVEL && op == 1) { s->should_close = 1; return 0; } // close
    if (m->object == OBJ_XDG_SURFACE && op == 0 && (m->header >> 16) == 12) {
        Word serial = m->args[0];
        if (!send_msg(s->sock, OBJ_XDG_SURFACE, 4, &serial, 1, -1)) return -1;
        s->configured = 1;
        return sync_target == OBJ_XDG_SURFACE ? 1 : 0;
    }
    if (m->object == OBJ_BUFFER0 && op == 0) { s->busy[0] = 0; return 0; }
    if (m->object == OBJ_BUFFER1 && op == 0) { s->busy[1] = 0; return 0; }
    if (m->object == OBJ_SEAT && op == 0 && (m->header >> 16) == 12) {
        s->caps = (int)m->args[0];
        return 0;
    }
    if (m->object == OBJ_POINTER) {
        if (op == 0 && (m->header >> 16) == 24 && m->args[1] == OBJ_SURFACE) {
            Word sx = m->args[2], sy = m->args[3];
            if (sx < WIDTH * 256u && sy < HEIGHT * 256u) {
                s->x = (int)(sx >> 8);
                s->y = (int)(sy >> 8);
                s->ptr_entered = 1;
                s->dirty = 1;
            }
        } else if (op == 1) {
            s->ptr_entered = 0;
            s->ptr_down = 0;
        } else if (op == 2 && (m->header >> 16) == 20 && s->ptr_entered) {
            Word sx = m->args[1], sy = m->args[2];
            if (sx < WIDTH * 256u && sy < HEIGHT * 256u) {
                s->x = (int)(sx >> 8);
                s->y = (int)(sy >> 8);
                s->dirty = 1;
            }
        } else if (op == 3 && (m->header >> 16) == 24 && s->ptr_entered && m->args[2] == BTN_LEFT) {
            int down = m->args[3] == 1;
            if (!down && s->ptr_down) s->clicks++;
            s->ptr_down = down;
            s->dirty = 1;
        }
        return 0;
    }
    if (m->object == OBJ_KEYBOARD && op == 3 && (m->header >> 16) == 24) {
        handle_key(s, m->args[2], m->args[3]);
        return 0;
    }
    if (sync_target && m->object == sync_target && op == 0) return 1;
    if (s->awaiting_frame && m->object == s->active_cb && op == 0) {
        s->awaiting_frame = 0;
        return 0;
    }
    return 0;
}

static int wait_for(struct AppState *s, Word target) {
    struct Message m;
    for (int i = 0; i < 256 && !g_stop; ++i) {
        if (!recv_msg(s->sock, &m)) return 0;
        int rc = handle_event(s, &m, target);
        if (rc < 0) return 0;
        if (rc > 0) return 1;
    }
    return 0;
}

static int create_sealed_pool(struct AppState *s) {
    int fd = (int)syscall(__NR_memfd_create, "orchestella-wl-client", MFD_CLOEXEC | MFD_ALLOW_SEALING);
    if (fd < 0) return 0;
    if (ftruncate(fd, POOL_BYTES) != 0) {
        close(fd);
        return 0;
    }
    void *ptr = mmap(NULL, POOL_BYTES, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (ptr == MAP_FAILED) {
        close(fd);
        return 0;
    }
    // Prevent shrinking/growing after passing the descriptor to the compositor.
    if (fcntl(fd, F_ADD_SEALS, F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_SEAL) != 0) {
        munmap(ptr, POOL_BYTES);
        close(fd);
        return 0;
    }
    s->shm_fd = fd;
    s->pool = (Word *)ptr;
    return 1;
}

static int install_stop_handlers(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_handler = on_stop;
    sigemptyset(&sa.sa_mask);
    // Do not set SA_RESTART so SIGTERM/SIGINT interrupts recvmsg promptly.
    if (sigaction(SIGINT, &sa, NULL) || sigaction(SIGTERM, &sa, NULL)) return 0;
    sa.sa_handler = SIG_IGN;
    if (sigaction(SIGPIPE, &sa, NULL)) return 0;
    return 1;
}

int main(int argc, char **argv) {
    if (!install_stop_handlers()) return 1;

    struct AppState s;
    memset(&s, 0, sizeof s);
    s.sock = WAYLAND_FD;
    s.shm_fd = -1;
    s.x = HOME_X;
    s.y = HOME_Y;
    s.show_grid = 1;
    s.next_cb = OBJ_FIRST_CB;
    s.theme.bg = 0xff0d1321u;
    s.theme.surface = 0xff182235u;
    s.theme.fg = 0xffe6edf7u;
    s.theme.accent = 0xff4cc9f0u;
    s.theme.muted = 0xff8ea2bfu;
    snprintf(s.last_key, sizeof s.last_key, "-");
    s.globals[0] = (struct Global){OBJ_COMPOSITOR, "wl_compositor", 0, 0};
    s.globals[1] = (struct Global){OBJ_SHM, "wl_shm", 0, 0};
    s.globals[2] = (struct Global){OBJ_WM, "xdg_wm_base", 0, 0};
    s.globals[3] = (struct Global){OBJ_SEAT, "wl_seat", 0, 0};

    for (int i = 1; i < argc; ++i) {
        if (!strcmp(argv[i], "--bg") && i + 1 < argc) {
            if (!parse_hex_color(argv[++i], &s.theme.bg)) return 2;
        } else if (!strcmp(argv[i], "--surface") && i + 1 < argc) {
            if (!parse_hex_color(argv[++i], &s.theme.surface)) return 2;
        } else if (!strcmp(argv[i], "--fg") && i + 1 < argc) {
            if (!parse_hex_color(argv[++i], &s.theme.fg)) return 2;
        } else if (!strcmp(argv[i], "--accent") && i + 1 < argc) {
            if (!parse_hex_color(argv[++i], &s.theme.accent)) return 2;
        } else if (!strcmp(argv[i], "--muted") && i + 1 < argc) {
            if (!parse_hex_color(argv[++i], &s.theme.muted)) return 2;
        } else if (!strcmp(argv[i], "--max-frames") && i + 1 < argc) {
            int limit = atoi(argv[++i]);
            if (limit < 1 || limit > 10000) return 2;
            s.max_frames = limit;
        } else if (!strcmp(argv[i], "--grid") && i + 1 < argc) {
            s.show_grid = strcmp(argv[++i], "0") != 0;
        } else {
            fprintf(stderr, "wlclient: invalid argument\n");
            return 2;
        }
    }

    Word reg_arg = OBJ_REGISTRY, disc_arg = OBJ_DISCOVERY;
    if (!send_msg(s.sock, OBJ_DISPLAY, 1, &reg_arg, 1, -1) ||
        !send_msg(s.sock, OBJ_DISPLAY, 0, &disc_arg, 1, -1) ||
        !wait_for(&s, OBJ_DISCOVERY)) {
        fprintf(stderr, "wlclient: registry discovery failed\n");
        return 1;
    }
    for (int i = 0; i < 3; ++i) {
        if (!bind_global(&s, &s.globals[i])) {
            fprintf(stderr, "wlclient: missing %s\n", s.globals[i].name);
            return 1;
        }
    }
    Word surf_id = OBJ_SURFACE, xdg_args[2] = {OBJ_XDG_SURFACE, OBJ_SURFACE}, top_id = OBJ_TOPLEVEL;
    if (!send_msg(s.sock, OBJ_COMPOSITOR, 0, &surf_id, 1, -1) ||
        !send_msg(s.sock, OBJ_WM, 2, xdg_args, 2, -1) ||
        !send_msg(s.sock, OBJ_XDG_SURFACE, 1, &top_id, 1, -1) ||
        !send_msg(s.sock, OBJ_SURFACE, 6, NULL, 0, -1) ||
        !wait_for(&s, OBJ_XDG_SURFACE) || !s.argb_ok) {
        fprintf(stderr, "wlclient: xdg_shell or wl_shm ARGB8888 unavailable\n");
        return 1;
    }
    if (!create_sealed_pool(&s)) {
        fprintf(stderr, "wlclient: memfd_create or sealing failed\n");
        return 1;
    }
    Word pool_args[2] = {OBJ_SHM_POOL, POOL_BYTES};
    if (!send_msg(s.sock, OBJ_SHM, 0, pool_args, 2, s.shm_fd)) {
        fprintf(stderr, "wlclient: create_pool failed\n");
        return 1;
    }
    for (Word i = 0; i < 2; ++i) {
        Word buf_args[6] = {OBJ_BUFFER0 + i, i * FRAME_BYTES, WIDTH, HEIGHT, WIDTH * 4u, ARGB8888};
        if (!send_msg(s.sock, OBJ_SHM_POOL, 0, buf_args, 6, -1)) return 1;
    }
    if (s.globals[3].numeric) {
        Word seat_sync = OBJ_SEAT_SYNC;
        if (!bind_global(&s, &s.globals[3]) ||
            !send_msg(s.sock, OBJ_DISPLAY, 0, &seat_sync, 1, -1) ||
            !wait_for(&s, OBJ_SEAT_SYNC)) return 1;
        if (s.caps & 1) {
            Word ptr_id = OBJ_POINTER;
            if (!send_msg(s.sock, OBJ_SEAT, 0, &ptr_id, 1, -1)) return 1;
        }
        if (s.caps & 2) {
            Word kbd_id = OBJ_KEYBOARD;
            if (!send_msg(s.sock, OBJ_SEAT, 1, &kbd_id, 1, -1)) return 1;
        }
    }

    s.dirty = 1;
    int ok = commit_next_frame(&s);
    while (ok && !g_stop && !s.should_close) {
        if (s.max_frames > 0 && s.frame_count >= (Word)s.max_frames && !s.awaiting_frame) break;
        struct Message m;
        if (!recv_msg(s.sock, &m)) break;
        if (handle_event(&s, &m, 0) < 0) {
            ok = 0;
            break;
        }
        if (s.dirty && !s.awaiting_frame) {
            ok = commit_next_frame(&s);
        }
    }

    if (s.pool && s.pool != MAP_FAILED) munmap(s.pool, POOL_BYTES);
    if (s.shm_fd >= 0) close(s.shm_fd);
    if (s.sock >= 0) close(s.sock);
    return ok ? 0 : 1;
}
