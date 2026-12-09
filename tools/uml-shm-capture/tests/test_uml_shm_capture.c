/* SPDX-License-Identifier: GPL-3.0-or-later */
#define _POSIX_C_SOURCE 200809L

/* Optional white-box host run. Only Wayland proxy I/O is stubbed; the actual
 * allocation, replacement, failed callback, retry and copy decision run. The
 * ordinary portable core suite below keeps its existing link requirements. */
#ifdef UML_CAPTURE_TEST_CALLBACKS
#define main capture_daemon_main_for_test
#include "../src/uml_shm_capture_main.c"
#undef main
#endif

#include "uml_shm_capture_core.h"

#include <assert.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#ifdef UML_CAPTURE_TEST_CALLBACKS
static char fake_pool, fake_frame;
static unsigned copy_opcode;
static struct wl_proxy *new_test_proxy(struct wl_proxy *p, uint32_t op,
                                        const struct wl_interface *iface, ...) {
    (void)p; (void)op; (void)iface;
    return (struct wl_proxy *)&fake_pool;
}
static void record_opcode(struct wl_proxy *p, uint32_t op, ...) {
    if (p == (struct wl_proxy *)&fake_frame) copy_opcode = op;
}
static void forget_test_proxy(struct wl_proxy *p) { (void)p; }
static void test_resize_and_failed_callbacks_force_next_copy(void) {
    CaptureApp app = {0};
    g_wl.proxy_marshal_constructor = new_test_proxy;
    g_wl.proxy_marshal = record_opcode;
    g_wl.proxy_destroy = forget_test_proxy;
    app.screencopy_ver = 3;
    app.has_published_first = true;
    app.active_frame = (struct zwlr_screencopy_frame_v1 *)&fake_frame;
    app.frame_fmt = UML_WL_SHM_FORMAT_XRGB8888;
    app.frame_w = 8; app.frame_h = 4; app.frame_stride = 32;
    app.frame_has_shm_info = true;
    assert(shm_buffer_ensure(&app, app.frame_fmt, 4, 4, 16));
    app.pending_full_frame = false; /* fixture: old size was published */
    submit_frame_copy(&app);
    assert(app.pending_full_frame && !app.active_frame_waiting_damage);
    assert(copy_opcode == ZWLR_SCREENCOPY_FRAME_COPY_OP);
    app.pending_full_frame = false; /* fixture: replacement was published */
    app.active_frame_copy_sent = false;
    submit_frame_copy(&app);
    assert(copy_opcode == ZWLR_SCREENCOPY_FRAME_COPY_WITH_DAMAGE_OP);
    sc_frame_failed_cb(&app, NULL); /* stale callback cannot alter active frame */
    assert(!app.pending_full_frame && app.active_frame != NULL);
    sc_frame_failed_cb(&app, app.active_frame);
    assert(app.pending_full_frame && app.active_frame == NULL && app.retry_after_ns != 0);
    app.active_frame = (struct zwlr_screencopy_frame_v1 *)&fake_frame;
    app.frame_has_shm_info = true;
    submit_frame_copy(&app);
    assert(copy_opcode == ZWLR_SCREENCOPY_FRAME_COPY_OP);
    shm_buffer_destroy(&app.wl_buf);
}
#endif

static void test_abi_layout(void) {
    assert(UML_SHM_MAGIC == 0x4D485355u);
    assert(UML_SHM_VERSION == 1u);
    assert(UML_SHM_DEFAULT_SLOTS == 3u);
    assert(UML_SHM_SLOT_STRIDE_BYTES == 16777216u);
    assert(UML_SHM_SLOTS_BASE_OFFSET == 4096u);
    assert(UML_SHM_TOTAL_FILE_SIZE == 50335744u);
    assert(sizeof(UmlShmGlobalHeader) == 128u);
    assert(sizeof(UmlShmSlotHeader) == 128u);
    assert(sizeof(UmlShmDamageHistoryEntry) == 32u);
    assert(UML_SHM_SLOT_HDR_BASE + 3u * UML_SHM_SLOT_HDR_STRIDE == UML_SHM_DAMAGE_HIST_OFFSET);
}

static void test_pixel_conversion(void) {
    /* Non-multiple-of-16 width (19 pixels) to exercise both SIMD 16px blocks and scalar tail */
    const uint32_t n = 19u;
    uint8_t src[19 * 4];
    uint8_t dst[19 * 4];

    /* XRGB8888 / ARGB8888 in little-endian memory is [B, G, R, A/X] */
    for (uint32_t i = 0; i < n; ++i) {
        src[i * 4 + 0] = (uint8_t)(0x10u + i);       /* B */
        src[i * 4 + 1] = (uint8_t)(0x40u + i);       /* G */
        src[i * 4 + 2] = (uint8_t)(0x80u + i);       /* R */
        src[i * 4 + 3] = (uint8_t)(i & 1u ? 0x00u : 0x7Fu); /* non-opaque source alpha */
    }
    memset(dst, 0xCC, sizeof(dst));
    assert(uml_shm_convert_row_to_rgba(UML_WL_SHM_FORMAT_XRGB8888, src, dst, n));
    for (uint32_t i = 0; i < n; ++i) {
        assert(dst[i * 4 + 0] == (uint8_t)(0x80u + i)); /* R */
        assert(dst[i * 4 + 1] == (uint8_t)(0x40u + i)); /* G */
        assert(dst[i * 4 + 2] == (uint8_t)(0x10u + i)); /* B */
        assert(dst[i * 4 + 3] == 0xFFu);                /* forced opaque A */
    }

    memset(dst, 0xCC, sizeof(dst));
    assert(uml_shm_convert_row_to_rgba(UML_WL_SHM_FORMAT_ARGB8888, src, dst, n));
    for (uint32_t i = 0; i < n; ++i) {
        assert(dst[i * 4 + 0] == (uint8_t)(0x80u + i));
        assert(dst[i * 4 + 1] == (uint8_t)(0x40u + i));
        assert(dst[i * 4 + 2] == (uint8_t)(0x10u + i));
        assert(dst[i * 4 + 3] == 0xFFu);
    }

    /* ABGR8888 -> fast memcpy preserving RGBA bytes */
    for (uint32_t i = 0; i < n; ++i) {
        src[i * 4 + 0] = (uint8_t)(0xA0u + i); /* R */
        src[i * 4 + 1] = (uint8_t)(0x50u + i); /* G */
        src[i * 4 + 2] = (uint8_t)(0x20u + i); /* B */
        src[i * 4 + 3] = 0xFEu;
    }
    memset(dst, 0xCC, sizeof(dst));
    assert(uml_shm_convert_row_to_rgba(UML_WL_SHM_FORMAT_ABGR8888, src, dst, n));
    assert(memcmp(dst, src, sizeof(src)) == 0);

    /* XBGR8888 -> copies RGB and forces opaque alpha 0xFF */
    for (uint32_t i = 0; i < n; ++i) {
        src[i * 4 + 3] = 0x12u;
    }
    memset(dst, 0xCC, sizeof(dst));
    assert(uml_shm_convert_row_to_rgba(UML_WL_SHM_FORMAT_XBGR8888, src, dst, n));
    for (uint32_t i = 0; i < n; ++i) {
        assert(dst[i * 4 + 0] == (uint8_t)(0xA0u + i));
        assert(dst[i * 4 + 1] == (uint8_t)(0x50u + i));
        assert(dst[i * 4 + 2] == (uint8_t)(0x20u + i));
        assert(dst[i * 4 + 3] == 0xFFu);
    }

    assert(!uml_shm_convert_row_to_rgba(0xDEADBEEFu, src, dst, n));
}

static void test_dirty_rect_clamping(void) {
    UmlRect r = {0, 0, 0, 0};
    assert(uml_shm_clamp_rect(-5, -10, 20, 30, 100, 80, &r));
    assert(r.x == 0 && r.y == 0 && r.w == 15 && r.h == 20);

    assert(uml_shm_clamp_rect(90, 70, 50, 50, 100, 80, &r));
    assert(r.x == 90 && r.y == 70 && r.w == 10 && r.h == 10);

    /* Completely out of bounds or non-positive size -> rejected */
    assert(!uml_shm_clamp_rect(100, 0, 10, 10, 100, 80, &r));
    assert(!uml_shm_clamp_rect(-20, 0, 10, 10, 100, 80, &r));
    assert(!uml_shm_clamp_rect(10, 10, 0, 10, 100, 80, &r));
    assert(!uml_shm_clamp_rect(10, 10, 10, -1, 100, 80, &r));
    assert(!uml_shm_clamp_rect(0, 0, 10, 10, 0, 80, &r));

    UmlRect a = {10, 20, 5, 6};
    UmlRect b = {30, 5, 10, 10};
    UmlRect u = uml_shm_rect_union(a, b);
    assert(u.x == 10 && u.y == 5 && u.w == 30 && u.h == 21);
}

static void fill_xrgb_rect(uint8_t *buf, uint32_t stride, uint32_t x, uint32_t y,
                           uint32_t w, uint32_t h, uint8_t r, uint8_t g, uint8_t b) {
    for (uint32_t row = y; row < y + h; ++row) {
        uint8_t *p = buf + (size_t)row * stride + (size_t)x * 4u;
        for (uint32_t col = 0; col < w; ++col) {
            p[col * 4u + 0] = b;
            p[col * 4u + 1] = g;
            p[col * 4u + 2] = r;
            p[col * 4u + 3] = 0x00u;
        }
    }
}

static void assert_slot_pixel_rgba(int fd, uint32_t slot, uint32_t stride,
                                   uint32_t x, uint32_t y,
                                   uint8_t r, uint8_t g, uint8_t b, uint8_t a) {
    uint8_t px[4] = {0, 0, 0, 0};
    off_t off = (off_t)UML_SHM_SLOTS_BASE_OFFSET
              + (off_t)slot * (off_t)UML_SHM_SLOT_STRIDE_BYTES
              + (off_t)y * (off_t)stride
              + (off_t)x * 4;
    ssize_t rd = pread(fd, px, sizeof(px), off);
    assert(rd == 4);
    assert(px[0] == r && px[1] == g && px[2] == b && px[3] == a);
}

static void test_ring_writer_three_slot_damage_and_seqlock(void) {
    char tmpl[] = "/tmp/uml_shm_test_XXXXXX";
    int fd = mkstemp(tmpl);
    assert(fd >= 0);
    unlink(tmpl);

    UmlShmRingWriter w;
    assert(uml_shm_writer_init(&w, fd, UML_SHM_DEFAULT_SLOTS));
    /* Default generation must already be valid 32-char lowercase hex before SET_GENERATION */
    assert(uml_shm_is_valid_generation(w.global_hdr.generation, UML_SHM_GENERATION_LEN));

    char gen[32];
    memset(gen, 'a', sizeof(gen));
    assert(uml_shm_writer_set_generation(&w, gen));

    const uint32_t W = 32u, H = 24u, S = W * 4u;
    uint8_t src[32 * 24 * 4];
    /* Frame 1 (slot 0): full solid blue-ish (R=10, G=20, B=30) */
    fill_xrgb_rect(src, S, 0, 0, W, H, 10, 20, 30);

    UmlShmPublishResult res;
    assert(uml_shm_writer_publish_frame(
        &w, src, W, H, S, UML_WL_SHM_FORMAT_XRGB8888, false, false, NULL, 0, 1000ull, &res));
    assert(res.frame_seq == 1u);
    assert(res.slot_index == 0u);
    assert((res.flags & UML_SHM_SLOT_FLAG_FULL_FRAME) != 0u);
    assert(res.slot_write_rect.x == 0 && res.slot_write_rect.y == 0
           && res.slot_write_rect.w == W && res.slot_write_rect.h == H);

    /* Frame 2 (slot 1): dirty rect A at (2, 2, 4, 4) -> red (R=200, G=10, B=10) */
    fill_xrgb_rect(src, S, 2, 2, 4, 4, 200, 10, 10);
    UmlRect rectA = {2, 2, 4, 4};
    assert(uml_shm_writer_publish_frame(
        &w, src, W, H, S, UML_WL_SHM_FORMAT_XRGB8888, false, false, &rectA, 1, 2000ull, &res));
    assert(res.frame_seq == 2u);
    assert(res.slot_index == 1u);
    /* Slot 1 was never written yet, so slot_write_rect must be full frame! */
    assert(res.slot_write_rect.x == 0 && res.slot_write_rect.y == 0
           && res.slot_write_rect.w == W && res.slot_write_rect.h == H);
    /* But frame_damage itself is rectA */
    assert(res.frame_damage.x == 2 && res.frame_damage.y == 2
           && res.frame_damage.w == 4 && res.frame_damage.h == 4);

    /* Frame 3 (slot 2): dirty rect B at (20, 16, 4, 4) -> green (R=10, G=220, B=10) */
    fill_xrgb_rect(src, S, 20, 16, 4, 4, 10, 220, 10);
    UmlRect rectB = {20, 16, 4, 4};
    assert(uml_shm_writer_publish_frame(
        &w, src, W, H, S, UML_WL_SHM_FORMAT_XRGB8888, false, false, &rectB, 1, 3000ull, &res));
    assert(res.frame_seq == 3u);
    assert(res.slot_index == 2u);
    /* Slot 2 was never written yet -> full frame write, containing BOTH rectA and rectB! */
    assert_slot_pixel_rgba(fd, 2, S, 3, 3, 200, 10, 10, 255);
    assert_slot_pixel_rgba(fd, 2, S, 21, 17, 10, 220, 10, 255);

    /* Frame 4 (back to slot 0!): dirty rect C at (10, 10, 2, 2) -> yellow (250, 240, 0).
     * Slot 0 missed rectA (y=2..6) and rectB (y=16..20), plus rectC (y=10..12).
     * Slot 0's accumulated write rect MUST cover union(rectA, rectB, rectC) = (2, 2, 22, 18)! */
    fill_xrgb_rect(src, S, 10, 10, 2, 2, 250, 240, 0);
    UmlRect rectC = {10, 10, 2, 2};
    assert(uml_shm_writer_publish_frame(
        &w, src, W, H, S, UML_WL_SHM_FORMAT_XRGB8888, false, false, &rectC, 1, 4000ull, &res));
    assert(res.frame_seq == 4u);
    assert(res.slot_index == 0u);
    assert((res.flags & UML_SHM_SLOT_FLAG_FULL_FRAME) == 0u);
    assert(res.slot_write_rect.x == 2 && res.slot_write_rect.y == 2
           && res.slot_write_rect.w == 22 && res.slot_write_rect.h == 18);
    /* Verify slot 0 caught up ALL missed rects from frames 2, 3, and 4! */
    assert_slot_pixel_rgba(fd, 0, S, 0, 0, 10, 20, 30, 255);
    assert_slot_pixel_rgba(fd, 0, S, 3, 3, 200, 10, 10, 255);
    assert_slot_pixel_rgba(fd, 0, S, 21, 17, 10, 220, 10, 255);
    assert_slot_pixel_rgba(fd, 0, S, 10, 10, 250, 240, 0, 255);

    /* Verify on-disk Global Header, Slot 0 Header (seqlock even == 4), and Damage History[4] */
    UmlShmGlobalHeader gh;
    assert(pread(fd, &gh, sizeof(gh), UML_SHM_GLOBAL_HDR_OFFSET) == (ssize_t)sizeof(gh));
    assert(gh.magic == UML_SHM_MAGIC);
    assert(gh.version == UML_SHM_VERSION);
    assert(gh.slot_count == 3u);
    assert(gh.slot_stride_bytes == UML_SHM_SLOT_STRIDE_BYTES);
    assert(gh.slots_base_offset == UML_SHM_SLOTS_BASE_OFFSET);
    assert(gh.max_damage_history == UML_SHM_MAX_DAMAGE_HISTORY);
    assert(gh.latest_frame_seq == 4u);
    assert(gh.latest_slot_index == 0u);
    assert(gh.active_width == W && gh.active_height == H && gh.active_stride == S);
    assert(gh.active_format == UML_SHM_FORMAT_RGBA_8888);
    assert(gh.latest_publish_ns == 4000ull);
    assert(memcmp(gh.generation, gen, 32) == 0);

    UmlShmSlotHeader sh0;
    assert(pread(fd, &sh0, sizeof(sh0), UML_SHM_SLOT_HDR_BASE) == (ssize_t)sizeof(sh0));
    assert(sh0.write_seq == 4u); /* Frame 1 wrote seq 1->2, Frame 4 wrote seq 3->4 */
    assert((sh0.write_seq & 1u) == 0u);
    assert(sh0.frame_seq == 4u);
    assert(sh0.publish_ns == 4000ull);
    assert(sh0.width == W && sh0.height == H && sh0.stride == S);
    assert(sh0.format == UML_SHM_FORMAT_RGBA_8888);
    assert(sh0.damage_count == 1u);
    assert(sh0.union_dirty_x == 10 && sh0.union_dirty_y == 10
           && sh0.union_dirty_w == 2 && sh0.union_dirty_h == 2);
    assert(sh0.rects[0][0] == 10 && sh0.rects[0][1] == 10
           && sh0.rects[0][2] == 2 && sh0.rects[0][3] == 2);

    UmlShmDamageHistoryEntry dh;
    off_t dh_off = (off_t)(UML_SHM_DAMAGE_HIST_OFFSET + (4u & UML_SHM_DAMAGE_HIST_MASK) * sizeof(dh));
    assert(pread(fd, &dh, sizeof(dh), dh_off) == (ssize_t)sizeof(dh));
    assert(dh.frame_seq == 4u);
    assert(dh.width == W && dh.height == H);
    assert(dh.dirty_x == 10 && dh.dirty_y == 10 && dh.dirty_w == 2 && dh.dirty_h == 2);

    /* Test y_invert: top row (y=0) in output comes from bottom row (y=H-1) in source */
    memset(src, 0, sizeof(src));
    fill_xrgb_rect(src, S, 0, H - 1u, W, 1u, 77, 88, 99);
    assert(uml_shm_writer_publish_frame(
        &w, src, W, H, S, UML_WL_SHM_FORMAT_XRGB8888, true, true, NULL, 0, 5000ull, &res));
    assert(res.frame_seq == 5u);
    assert(res.slot_index == 1u);
    assert_slot_pixel_rgba(fd, 1, S, 0, 0, 77, 88, 99, 255);
    assert_slot_pixel_rgba(fd, 1, S, 0, H - 1u, 0, 0, 0, 255);

    /* Test OOB/invalid dimensions rejected */
    assert(!uml_shm_writer_publish_frame(
        &w, src, 0, H, S, UML_WL_SHM_FORMAT_XRGB8888, false, true, NULL, 0, 6000ull, &res));
    assert(!uml_shm_writer_publish_frame(
        &w, src, 4097u, 10u, 4097u * 4u, UML_WL_SHM_FORMAT_XRGB8888, false, true, NULL, 0, 6000ull, &res));
    assert(!uml_shm_writer_publish_frame(
        &w, src, 2048u, 2049u, 2048u * 4u, UML_WL_SHM_FORMAT_XRGB8888, false, true, NULL, 0, 6000ull, &res));

    uml_shm_writer_destroy(&w);
    close(fd);
}

static void put_le16(uint8_t *p, uint16_t v) {
    p[0] = (uint8_t)(v & 0xFFu);
    p[1] = (uint8_t)((v >> 8) & 0xFFu);
}

static void put_le32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v & 0xFFu);
    p[1] = (uint8_t)((v >> 8) & 0xFFu);
    p[2] = (uint8_t)((v >> 16) & 0xFFu);
    p[3] = (uint8_t)((v >> 24) & 0xFFu);
}

static void test_capture_generation_commits_only_a_fresh_full_frame(void) {
    char path[] = "/tmp/uml_shm_generation_XXXXXX";
    int fd = mkstemp(path);
    assert(fd >= 0);
    unlink(path);
    UmlShmRingWriter writer;
    assert(uml_shm_writer_init(&writer, fd, UML_SHM_DEFAULT_SLOTS));
    char first[32];
    char second[32];
    memset(first, 'a', sizeof(first));
    memset(second, 'b', sizeof(second));
    uint8_t pixels[16] = {0};
    UmlShmPublishResult frame;
    assert(uml_shm_writer_set_generation(&writer, first));
    assert(uml_shm_writer_publish_frame(&writer, pixels, 2, 2, 8, UML_WL_SHM_FORMAT_XRGB8888,
                                        false, false, NULL, 0, 100, &frame));
    const uint32_t old_slot = frame.slot_index;

    assert(uml_shm_writer_set_generation(&writer, second));
    UmlShmGlobalHeader header;
    assert(pread(fd, &header, sizeof(header), UML_SHM_GLOBAL_HDR_OFFSET) == sizeof(header));
    assert(memcmp(header.generation, first, sizeof(first)) == 0);
    assert(header.latest_frame_seq == 1);

    const UmlRect damage = {0, 0, 1, 1};
    assert(uml_shm_writer_publish_frame(&writer, pixels, 2, 2, 8, UML_WL_SHM_FORMAT_XRGB8888,
                                        false, false, &damage, 1, 200, &frame));
    assert((frame.flags & UML_SHM_SLOT_FLAG_FULL_FRAME) != 0);
    assert(pread(fd, &header, sizeof(header), UML_SHM_GLOBAL_HDR_OFFSET) == sizeof(header));
    assert(memcmp(header.generation, second, sizeof(second)) == 0);
    assert(header.latest_frame_seq == 2 && header.latest_slot_index == frame.slot_index);
    assert((header.flags & UML_SHM_GLOBAL_FLAG_SLOT_GENERATIONS) != 0);
    char slot_generation[32];
    assert(pread(fd, slot_generation, sizeof(slot_generation),
                 UML_SHM_SLOT_GENERATION_BASE
                     + frame.slot_index * sizeof(slot_generation)) == sizeof(slot_generation));
    assert(memcmp(slot_generation, second, sizeof(second)) == 0);
    assert(pread(fd, slot_generation, sizeof(slot_generation),
                 UML_SHM_SLOT_GENERATION_BASE
                     + old_slot * sizeof(slot_generation)) == sizeof(slot_generation));
    assert(memcmp(slot_generation, first, sizeof(first)) == 0);
    UmlShmSlotHeader old;
    const off_t old_slot_offset = UML_SHM_SLOT_HDR_BASE + old_slot * UML_SHM_SLOT_HDR_STRIDE;
    assert(pread(fd, &old, sizeof(old), old_slot_offset) == sizeof(old));
    assert((old.write_seq & 1u) != 0u);
    uml_shm_writer_destroy(&writer);
    close(fd);
}

static void test_notify_encode_and_ctrl_parser(void) {
    /* 1. Notify encoder: 16 bytes LE */
    uint8_t notify[16];
    const uint64_t expected_seq = ((uint64_t) 0x01020304u << 32) | 0x05060708ull;
    uml_shm_encode_notify(notify, 2u, 0x0001u, expected_seq);
    assert(notify[0] == 0x01u);
    assert(notify[1] == 0x02u);
    assert(notify[2] == 0x01u && notify[3] == 0x00u);
    assert(notify[4] == 0x00u && notify[5] == 0x00u && notify[6] == 0x00u && notify[7] == 0x00u);
    assert(notify[8] == 0x08u && notify[9] == 0x07u && notify[15] == 0x01u);

    UmlCtrlMessage msg;
    size_t consumed = 999u;

    /* 2. Truncated header */
    uint8_t short_hdr[3] = { UML_CTRL_REQUEST_FULL_FRAME, 0, 0 };
    assert(uml_shm_ctrl_parse(short_hdr, sizeof(short_hdr), &msg, &consumed) == UML_CTRL_NEED_MORE);
    assert(consumed == 0u);

    /* 3. REQUEST_FULL_FRAME (0x16, 0 B) */
    uint8_t req_full[4] = { UML_CTRL_REQUEST_FULL_FRAME, 0, 0, 0 };
    assert(uml_shm_ctrl_parse(req_full, sizeof(req_full), &msg, &consumed) == UML_CTRL_OK);
    assert(consumed == 4u && msg.type == UML_CTRL_REQUEST_FULL_FRAME && msg.payload_len == 0u);

    /* 4. INPUT_POINTER_ABS (0x10, 12 B) */
    uint8_t ptr_abs[4 + 12];
    ptr_abs[0] = UML_CTRL_INPUT_POINTER_ABS;
    ptr_abs[1] = 0;
    put_le16(ptr_abs + 2, 12u);
    put_le16(ptr_abs + 4, 320u);
    put_le16(ptr_abs + 6, 240u);
    put_le16(ptr_abs + 8, 1280u);
    put_le16(ptr_abs + 10, 720u);
    put_le32(ptr_abs + 12, 0x05u);
    /* Truncated payload -> NEED_MORE */
    assert(uml_shm_ctrl_parse(ptr_abs, 10u, &msg, &consumed) == UML_CTRL_NEED_MORE);
    assert(uml_shm_ctrl_parse(ptr_abs, sizeof(ptr_abs), &msg, &consumed) == UML_CTRL_OK);
    assert(consumed == 16u);
    assert(msg.u.pointer_abs.x == 320u && msg.u.pointer_abs.y == 240u);
    assert(msg.u.pointer_abs.width == 1280u && msg.u.pointer_abs.height == 720u);
    assert(msg.u.pointer_abs.button_mask == 0x05u);

    /* 5. INPUT_KEY (0x11, 8 B) */
    uint8_t key_buf[4 + 8];
    key_buf[0] = UML_CTRL_INPUT_KEY;
    key_buf[1] = 0;
    put_le16(key_buf + 2, 8u);
    put_le32(key_buf + 4, 0x0000FF0Du);
    key_buf[8] = 1u;
    key_buf[9] = 0u;
    put_le16(key_buf + 10, 0u);
    assert(uml_shm_ctrl_parse(key_buf, sizeof(key_buf), &msg, &consumed) == UML_CTRL_OK);
    assert(consumed == 12u);
    assert(msg.u.key.keycode_or_keysym == 0xFF0Du && msg.u.key.down == 1u && msg.u.key.is_linux_keycode == 0u);

    /* 6. INPUT_TEXT_UTF8 (0x12, 1..4096 B) */
    const char *hello = "Hi\xE4\xBD\xA0\xE5\xA5\xBD";
    size_t hello_len = strlen(hello);
    uint8_t text_buf[64];
    text_buf[0] = UML_CTRL_INPUT_TEXT_UTF8;
    text_buf[1] = 0;
    put_le16(text_buf + 2, (uint16_t)hello_len);
    memcpy(text_buf + 4, hello, hello_len);
    assert(uml_shm_ctrl_parse(text_buf, 4u + hello_len, &msg, &consumed) == UML_CTRL_OK);
    assert(consumed == 4u + hello_len);
    assert(msg.u.text.len == hello_len && memcmp(msg.u.text.utf8, hello, hello_len) == 0);

    /* Empty text (0 B) or oversized text (4097 B) rejected */
    uint8_t bad_text_0[4] = { UML_CTRL_INPUT_TEXT_UTF8, 0, 0, 0 };
    assert(uml_shm_ctrl_parse(bad_text_0, sizeof(bad_text_0), &msg, &consumed) == UML_CTRL_ERR);
    uint8_t bad_text_big[4] = { UML_CTRL_INPUT_TEXT_UTF8, 0, 0x01, 0x10 }; /* 4097 */
    assert(uml_shm_ctrl_parse(bad_text_big, sizeof(bad_text_big), &msg, &consumed) == UML_CTRL_ERR);

    /* 7. SET_GENERATION (0x13, 32 B lowercase hex) */
    uint8_t gen_buf[4 + 32];
    gen_buf[0] = UML_CTRL_SET_GENERATION;
    gen_buf[1] = 0;
    put_le16(gen_buf + 2, 32u);
    memset(gen_buf + 4, 'f', 32u);
    assert(uml_shm_ctrl_parse(gen_buf, sizeof(gen_buf), &msg, &consumed) == UML_CTRL_OK);
    assert(consumed == 36u && memcmp(msg.u.set_generation.generation, gen_buf + 4, 32u) == 0);

    /* Uppercase hex rejected */
    gen_buf[4] = 'A';
    assert(uml_shm_ctrl_parse(gen_buf, sizeof(gen_buf), &msg, &consumed) == UML_CTRL_ERR);

    /* 8. INPUT_POINTER_REL (0x14, 12 B) */
    uint8_t rel_buf[4 + 12];
    rel_buf[0] = UML_CTRL_INPUT_POINTER_REL;
    rel_buf[1] = 0;
    put_le16(rel_buf + 2, 12u);
    put_le32(rel_buf + 4, (uint32_t)(int32_t)-15);
    put_le32(rel_buf + 8, (uint32_t)(int32_t)27);
    put_le32(rel_buf + 12, 0x01u);
    assert(uml_shm_ctrl_parse(rel_buf, sizeof(rel_buf), &msg, &consumed) == UML_CTRL_OK);
    assert(consumed == 16u && msg.u.pointer_rel.dx == -15 && msg.u.pointer_rel.dy == 27 && msg.u.pointer_rel.button_mask == 1u);

    /* 9. INPUT_SCROLL (0x15, 8 B) */
    uint8_t scr_buf[4 + 8];
    scr_buf[0] = UML_CTRL_INPUT_SCROLL;
    scr_buf[1] = 0;
    put_le16(scr_buf + 2, 8u);
    put_le32(scr_buf + 4, (uint32_t)(int32_t)-3);
    put_le32(scr_buf + 8, (uint32_t)(int32_t)12);
    assert(uml_shm_ctrl_parse(scr_buf, sizeof(scr_buf), &msg, &consumed) == UML_CTRL_OK);
    assert(consumed == 12u && msg.u.scroll.dx == -3 && msg.u.scroll.dy == 12);

    /* 10. Unknown type & mismatched payload len rejected */
    uint8_t unk[4] = { 0x99u, 0, 0, 0 };
    assert(uml_shm_ctrl_parse(unk, sizeof(unk), &msg, &consumed) == UML_CTRL_ERR);
    uint8_t bad_len[4] = { UML_CTRL_INPUT_KEY, 0, 4, 0 };
    assert(uml_shm_ctrl_parse(bad_len, sizeof(bad_len), &msg, &consumed) == UML_CTRL_ERR);
}

static void test_capture_retry_backoff(void) {
    assert(uml_shm_capture_retry_backoff_ns(0u) == UML_SHM_FIRST_RETRY_BACKOFF_NS);
    assert(uml_shm_capture_retry_backoff_ns(1u) == UML_SHM_FIRST_RETRY_BACKOFF_NS);
    assert(uml_shm_capture_retry_backoff_ns(2u) == UML_SHM_STEADY_RETRY_BACKOFF_NS);
    assert(uml_shm_capture_retry_backoff_ns(10u) == UML_SHM_STEADY_RETRY_BACKOFF_NS);
    assert(uml_shm_capture_retry_backoff_ns(UINT32_MAX) == UML_SHM_STEADY_RETRY_BACKOFF_NS);
}

int main(void) {
    test_abi_layout();
    test_pixel_conversion();
    test_dirty_rect_clamping();
    test_ring_writer_three_slot_damage_and_seqlock();
    test_capture_generation_commits_only_a_fresh_full_frame();
    test_notify_encode_and_ctrl_parser();
    test_capture_retry_backoff();
#ifdef UML_CAPTURE_TEST_CALLBACKS
    test_resize_and_failed_callbacks_force_next_copy();
    puts("PASS production resize/failure callbacks: COPY vs COPY_WITH_DAMAGE");
#endif
    printf("PASS all uml_shm_capture unit tests\n");
    return 0;
}
