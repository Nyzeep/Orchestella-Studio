/* SPDX-License-Identifier: GPL-3.0-or-later */
#define _POSIX_C_SOURCE 200809L

#include "uml_shm_capture_core.h"

#include <errno.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#ifdef __ARM_NEON
#include <arm_neon.h>
#endif

bool uml_shm_clamp_rect(int64_t x, int64_t y, int64_t w, int64_t h,
                        uint32_t frame_w, uint32_t frame_h,
                        UmlRect *out_rect) {
    if (!out_rect || frame_w == 0u || frame_h == 0u || w <= 0 || h <= 0) {
        return false;
    }
    if (x >= (int64_t)frame_w || y >= (int64_t)frame_h) {
        return false;
    }
    int64_t x0 = x < 0 ? 0 : x;
    int64_t y0 = y < 0 ? 0 : y;
    int64_t x1 = (w > (int64_t)frame_w - x) ? (int64_t)frame_w : (x + w);
    int64_t y1 = (h > (int64_t)frame_h - y) ? (int64_t)frame_h : (y + h);
    if (x0 >= x1 || y0 >= y1) {
        return false;
    }
    out_rect->x = (uint32_t)x0;
    out_rect->y = (uint32_t)y0;
    out_rect->w = (uint32_t)(x1 - x0);
    out_rect->h = (uint32_t)(y1 - y0);
    return true;
}

UmlRect uml_shm_rect_union(UmlRect a, UmlRect b) {
    if (a.w == 0u || a.h == 0u) return b;
    if (b.w == 0u || b.h == 0u) return a;
    uint64_t x0 = a.x < b.x ? a.x : b.x;
    uint64_t y0 = a.y < b.y ? a.y : b.y;
    uint64_t ax1 = (uint64_t)a.x + (uint64_t)a.w;
    uint64_t ay1 = (uint64_t)a.y + (uint64_t)a.h;
    uint64_t bx1 = (uint64_t)b.x + (uint64_t)b.w;
    uint64_t by1 = (uint64_t)b.y + (uint64_t)b.h;
    uint64_t x1 = ax1 > bx1 ? ax1 : bx1;
    uint64_t y1 = ay1 > by1 ? ay1 : by1;
    uint64_t uw = x1 - x0;
    uint64_t uh = y1 - y0;
    if (uw > UINT32_MAX) uw = UINT32_MAX;
    if (uh > UINT32_MAX) uh = UINT32_MAX;
    UmlRect u = { (uint32_t)x0, (uint32_t)y0, (uint32_t)uw, (uint32_t)uh };
    return u;
}

bool uml_shm_convert_row_to_rgba(uint32_t wl_shm_format,
                                 const uint8_t *src_row,
                                 uint8_t *dst_rgba,
                                 uint32_t pixel_count) {
    if (!src_row || !dst_rgba) {
        return false;
    }
    if (pixel_count == 0u) {
        return wl_shm_format == UML_WL_SHM_FORMAT_XRGB8888
            || wl_shm_format == UML_WL_SHM_FORMAT_ARGB8888
            || wl_shm_format == UML_WL_SHM_FORMAT_XBGR8888
            || wl_shm_format == UML_WL_SHM_FORMAT_ABGR8888;
    }

    if (wl_shm_format == UML_WL_SHM_FORMAT_ABGR8888) {
        memcpy(dst_rgba, src_row, (size_t)pixel_count * 4u);
        return true;
    }

    if (wl_shm_format == UML_WL_SHM_FORMAT_XBGR8888) {
        uint32_t i = 0u;
#ifdef __ARM_NEON
        const uint8x16_t alpha_mask = vreinterpretq_u8_u32(vdupq_n_u32(0xFF000000u));
        for (; i + 4u <= pixel_count; i += 4u) {
            uint8x16_t v = vld1q_u8(src_row + (size_t)i * 4u);
            vst1q_u8(dst_rgba + (size_t)i * 4u, vorrq_u8(v, alpha_mask));
        }
#endif
        for (; i < pixel_count; ++i) {
            const uint8_t *s = src_row + (size_t)i * 4u;
            uint8_t *d = dst_rgba + (size_t)i * 4u;
            d[0] = s[0];
            d[1] = s[1];
            d[2] = s[2];
            d[3] = 0xFFu;
        }
        return true;
    }

    if (wl_shm_format == UML_WL_SHM_FORMAT_XRGB8888 ||
        wl_shm_format == UML_WL_SHM_FORMAT_ARGB8888) {
        uint32_t i = 0u;
#ifdef __ARM_NEON
        const uint8x16_t opaque = vdupq_n_u8(0xFFu);
        for (; i + 16u <= pixel_count; i += 16u) {
            uint8x16x4_t bgra = vld4q_u8(src_row + (size_t)i * 4u);
            uint8x16x4_t rgba;
            rgba.val[0] = bgra.val[2]; /* R */
            rgba.val[1] = bgra.val[1]; /* G */
            rgba.val[2] = bgra.val[0]; /* B */
            rgba.val[3] = opaque;      /* A = 0xFF */
            vst4q_u8(dst_rgba + (size_t)i * 4u, rgba);
        }
#endif
        for (; i < pixel_count; ++i) {
            const uint8_t *s = src_row + (size_t)i * 4u;
            uint8_t *d = dst_rgba + (size_t)i * 4u;
            d[0] = s[2]; /* R */
            d[1] = s[1]; /* G */
            d[2] = s[0]; /* B */
            d[3] = 0xFFu;
        }
        return true;
    }

    return false;
}

static bool pwrite_all(int fd, const void *buf, size_t len, off_t offset) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t done = 0u;
    while (done < len) {
        ssize_t n = pwrite(fd, p + done, len - done, offset + (off_t)done);
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            return false;
        }
        if (n == 0) {
            return false;
        }
        done += (size_t)n;
    }
    return true;
}

bool uml_shm_is_valid_generation(const char *gen, size_t len) {
    if (!gen || len != UML_SHM_GENERATION_LEN) {
        return false;
    }
    for (size_t i = 0u; i < UML_SHM_GENERATION_LEN; ++i) {
        char c = gen[i];
        bool ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
        if (!ok) {
            return false;
        }
    }
    return true;
}

static uint16_t read_le16(const uint8_t *p) {
    return (uint16_t)p[0] | (uint16_t)((uint16_t)p[1] << 8);
}

static uint32_t read_le32(const uint8_t *p) {
    return (uint32_t)p[0]
         | ((uint32_t)p[1] << 8)
         | ((uint32_t)p[2] << 16)
         | ((uint32_t)p[3] << 24);
}

void uml_shm_encode_notify(uint8_t out_buf[UML_SHM_NOTIFY_WIRE_SIZE],
                           uint8_t slot_index,
                           uint16_t flags,
                           uint64_t frame_seq) {
    if (!out_buf) {
        return;
    }
    out_buf[0] = UML_SHM_NOTIFY_TYPE_FRAME;
    out_buf[1] = slot_index;
    out_buf[2] = (uint8_t)(flags & 0xFFu);
    out_buf[3] = (uint8_t)((flags >> 8) & 0xFFu);
    out_buf[4] = 0u;
    out_buf[5] = 0u;
    out_buf[6] = 0u;
    out_buf[7] = 0u;
    for (int i = 0; i < 8; ++i) {
        out_buf[8 + i] = (uint8_t)((frame_seq >> (i * 8)) & 0xFFu);
    }
}

uint64_t uml_shm_capture_retry_backoff_ns(uint32_t consecutive_failures) {
    return consecutive_failures <= 1u
        ? UML_SHM_FIRST_RETRY_BACKOFF_NS
        : UML_SHM_STEADY_RETRY_BACKOFF_NS;
}

bool uml_shm_writer_init(UmlShmRingWriter *w, int shm_fd, uint32_t slot_count) {
    if (!w || shm_fd < 0 || slot_count < UML_SHM_MIN_SLOTS || slot_count > UML_SHM_MAX_SLOTS) {
        return false;
    }
    memset(w, 0, sizeof(*w));
    w->shm_fd = shm_fd;
    w->slot_count = slot_count;

    struct stat st;
    if (fstat(shm_fd, &st) == 0 && S_ISREG(st.st_mode)) {
        off_t expected_size = (off_t)UML_SHM_SLOTS_BASE_OFFSET
                            + (off_t)slot_count * (off_t)UML_SHM_SLOT_STRIDE_BYTES;
        if (st.st_size < expected_size) {
            if (ftruncate(shm_fd, expected_size) != 0) {
                return false;
            }
        }
    }

    w->global_hdr.magic = UML_SHM_MAGIC;
    w->global_hdr.version = UML_SHM_VERSION;
    w->global_hdr.slot_count = slot_count;
    w->global_hdr.slot_stride_bytes = UML_SHM_SLOT_STRIDE_BYTES;
    w->global_hdr.slots_base_offset = UML_SHM_SLOTS_BASE_OFFSET;
    w->global_hdr.max_damage_history = UML_SHM_MAX_DAMAGE_HISTORY;
    w->global_hdr.active_format = UML_SHM_FORMAT_RGBA_8888;
    w->global_hdr.flags = UML_SHM_GLOBAL_FLAG_SLOT_GENERATIONS;
    memset(w->global_hdr.generation, '0', UML_SHM_GENERATION_LEN);

    uint8_t hdr_page[UML_SHM_SLOTS_BASE_OFFSET];
    memset(hdr_page, 0, sizeof(hdr_page));
    memcpy(hdr_page + UML_SHM_GLOBAL_HDR_OFFSET, &w->global_hdr, sizeof(w->global_hdr));
    if (!pwrite_all(shm_fd, hdr_page, sizeof(hdr_page), 0)) {
        return false;
    }

    for (uint32_t s = 0u; s < UML_SHM_MAX_SLOTS; ++s) {
        w->slot_needs_full[s] = true;
    }
    w->initialized = true;
    return true;
}

void uml_shm_writer_destroy(UmlShmRingWriter *w) {
    if (!w) {
        return;
    }
    free(w->shadow_rgba);
    memset(w, 0, sizeof(*w));
    w->shm_fd = -1;
}

bool uml_shm_writer_set_generation(UmlShmRingWriter *w, const char generation[UML_SHM_GENERATION_LEN]) {
    if (!w || !w->initialized || !uml_shm_is_valid_generation(generation, UML_SHM_GENERATION_LEN)) {
        return false;
    }
    if (memcmp(w->global_hdr.generation, generation, UML_SHM_GENERATION_LEN) != 0) {
        memcpy(w->global_hdr.generation, generation, UML_SHM_GENERATION_LEN);
        w->generation_pending = true;
    }
    return true;
}

static bool is_supported_wl_format(uint32_t fmt) {
    return fmt == UML_WL_SHM_FORMAT_XRGB8888
        || fmt == UML_WL_SHM_FORMAT_ARGB8888
        || fmt == UML_WL_SHM_FORMAT_XBGR8888
        || fmt == UML_WL_SHM_FORMAT_ABGR8888;
}

bool uml_shm_writer_publish_frame(UmlShmRingWriter *w,
                                  const uint8_t *src_pixels,
                                  uint32_t width,
                                  uint32_t height,
                                  uint32_t src_stride,
                                  uint32_t wl_shm_format,
                                  bool y_invert,
                                  bool force_full_frame,
                                  const UmlRect *damage_rects,
                                  uint32_t damage_count,
                                  uint64_t publish_ns,
                                  UmlShmPublishResult *out_res) {
    if (!w || !w->initialized || !src_pixels) {
        return false;
    }
    if (width == 0u || height == 0u || width > UML_SHM_MAX_EDGE || height > UML_SHM_MAX_EDGE) {
        return false;
    }
    if ((uint64_t)width * (uint64_t)height > (uint64_t)UML_SHM_MAX_PIXELS) {
        return false;
    }
    const uint32_t dst_stride = width * 4u;
    if (src_stride < dst_stride || (uint64_t)dst_stride * (uint64_t)height > (uint64_t)UML_SHM_SLOT_STRIDE_BYTES) {
        return false;
    }
    if (!is_supported_wl_format(wl_shm_format)) {
        return false;
    }

    const size_t frame_bytes = (size_t)dst_stride * (size_t)height;
    bool is_full_frame = force_full_frame || w->generation_pending;
    if (w->width != width || w->height != height || !w->shadow_rgba) {
        if (w->shadow_capacity < frame_bytes) {
            uint8_t *new_shadow = (uint8_t *)malloc(frame_bytes);
            if (!new_shadow) {
                return false;
            }
            free(w->shadow_rgba);
            w->shadow_rgba = new_shadow;
            w->shadow_capacity = frame_bytes;
        }
        w->width = width;
        w->height = height;
        w->stride = dst_stride;
        for (uint32_t s = 0u; s < w->slot_count; ++s) {
            w->slot_needs_full[s] = true;
            w->slot_accum_damage[s] = (UmlRect){0, 0, 0, 0};
        }
        is_full_frame = true;
    }

    UmlRect stored_rects[UML_SHM_MAX_SLOT_RECTS];
    uint32_t stored_rect_count = 0u;
    UmlRect frame_damage = {0, 0, 0, 0};
    bool overflowed_rects = false;

    if (!is_full_frame && damage_rects && damage_count > 0u) {
        for (uint32_t i = 0u; i < damage_count; ++i) {
            UmlRect clamped;
            if (!uml_shm_clamp_rect((int64_t)damage_rects[i].x,
                                    (int64_t)damage_rects[i].y,
                                    (int64_t)damage_rects[i].w,
                                    (int64_t)damage_rects[i].h,
                                    width, height, &clamped)) {
                continue;
            }
            frame_damage = uml_shm_rect_union(frame_damage, clamped);
            if (stored_rect_count < UML_SHM_MAX_SLOT_RECTS) {
                stored_rects[stored_rect_count++] = clamped;
            } else {
                overflowed_rects = true;
            }
        }
        if (frame_damage.w == 0u || frame_damage.h == 0u) {
            is_full_frame = true;
        } else if (frame_damage.x == 0u && frame_damage.y == 0u
                   && frame_damage.w == width && frame_damage.h == height) {
            is_full_frame = true;
        }
    } else {
        is_full_frame = true;
    }

    if (is_full_frame) {
        frame_damage = (UmlRect){0u, 0u, width, height};
        stored_rects[0] = frame_damage;
        stored_rect_count = 1u;
        overflowed_rects = false;
    } else if (overflowed_rects) {
        stored_rects[0] = frame_damage;
        stored_rect_count = 1u;
    }

    /* Convert only the frame's dirty rects into local RGBA shadow buffer */
    for (uint32_t r = 0u; r < stored_rect_count; ++r) {
        const UmlRect dr = stored_rects[r];
        for (uint32_t row = 0u; row < dr.h; ++row) {
            const uint32_t dst_y = dr.y + row;
            const uint32_t src_y = y_invert ? (height - 1u - dst_y) : dst_y;
            const uint8_t *src_row = src_pixels + (size_t)src_y * (size_t)src_stride + (size_t)dr.x * 4u;
            uint8_t *dst_row = w->shadow_rgba + (size_t)dst_y * (size_t)dst_stride + (size_t)dr.x * 4u;
            if (!uml_shm_convert_row_to_rgba(wl_shm_format, src_row, dst_row, dr.w)) {
                return false;
            }
        }
    }

    /* Compute per-slot write rect without mutating ring state until all pwrite_all() steps succeed */
    const uint32_t slot = w->next_slot;
    UmlRect slot_write_rect;
    if (w->slot_needs_full[slot] || is_full_frame) {
        slot_write_rect = (UmlRect){0u, 0u, width, height};
    } else {
        slot_write_rect = uml_shm_rect_union(w->slot_accum_damage[slot], frame_damage);
    }

    const off_t slot_hdr_off = (off_t)UML_SHM_SLOT_HDR_BASE
                             + (off_t)slot * (off_t)UML_SHM_SLOT_HDR_STRIDE;

    /* Step 1: Begin seqlock write (odd write_seq) */
    const uint64_t odd_seq = w->slot_write_seq[slot] + 1u;
    const uint64_t even_seq = odd_seq + 1u;
    const uint64_t next_frame_seq = w->frame_seq + 1u;
    const uint32_t slot_flags = is_full_frame ? UML_SHM_SLOT_FLAG_FULL_FRAME : 0u;

    UmlShmSlotHeader sh;
    memset(&sh, 0, sizeof(sh));
    sh.write_seq = odd_seq;
    sh.frame_seq = next_frame_seq;
    sh.publish_ns = publish_ns;
    sh.width = width;
    sh.height = height;
    sh.stride = dst_stride;
    sh.format = UML_SHM_FORMAT_RGBA_8888;
    sh.damage_count = stored_rect_count;
    sh.flags = slot_flags;
    sh.union_dirty_x = frame_damage.x;
    sh.union_dirty_y = frame_damage.y;
    sh.union_dirty_w = frame_damage.w;
    sh.union_dirty_h = frame_damage.h;
    for (uint32_t r = 0u; r < stored_rect_count; ++r) {
        sh.rects[r][0] = stored_rects[r].x;
        sh.rects[r][1] = stored_rects[r].y;
        sh.rects[r][2] = stored_rects[r].w;
        sh.rects[r][3] = stored_rects[r].h;
    }

    if (!pwrite_all(w->shm_fd, &sh, sizeof(sh), slot_hdr_off)) {
        return false;
    }

    /* Step 2: Single contiguous row-band pwrite() for [slot_write_rect.y .. y + h) */
    const size_t band_offset = (size_t)slot_write_rect.y * (size_t)dst_stride;
    const size_t band_bytes = (size_t)slot_write_rect.h * (size_t)dst_stride;
    const off_t slot_data_off = (off_t)UML_SHM_SLOTS_BASE_OFFSET
                              + (off_t)slot * (off_t)UML_SHM_SLOT_STRIDE_BYTES
                              + (off_t)band_offset;
    if (!pwrite_all(w->shm_fd, w->shadow_rgba + band_offset, band_bytes, slot_data_off)) {
        return false;
    }

    /* The capture token and pixels belong to the same slot seqlock transaction. */
    const off_t slot_generation_off = (off_t)UML_SHM_SLOT_GENERATION_BASE
                                   + (off_t)slot * UML_SHM_GENERATION_LEN;
    if (!pwrite_all(w->shm_fd, w->global_hdr.generation, UML_SHM_GENERATION_LEN,
                    slot_generation_off)) {
        return false;
    }

    /* Step 3: Commit seqlock (even write_seq) */
    sh.write_seq = even_seq;
    if (!pwrite_all(w->shm_fd, &sh, sizeof(sh), slot_hdr_off)) {
        return false;
    }

    /* Step 4: Write Damage History entry @ 0x200 + (frame_seq & 15) * 32 */
    UmlShmDamageHistoryEntry dh;
    dh.frame_seq = next_frame_seq;
    dh.width = width;
    dh.height = height;
    dh.dirty_x = frame_damage.x;
    dh.dirty_y = frame_damage.y;
    dh.dirty_w = frame_damage.w;
    dh.dirty_h = frame_damage.h;
    const off_t dh_off = (off_t)UML_SHM_DAMAGE_HIST_OFFSET
                       + (off_t)((next_frame_seq & UML_SHM_DAMAGE_HIST_MASK) * sizeof(dh));
    if (!pwrite_all(w->shm_fd, &dh, sizeof(dh), dh_off)) {
        return false;
    }

    /* Retire the other generation's slots before allowing the new generation to be read.
     * This also prevents the reader's fallback scan from choosing an old, even slot. */
    if (w->generation_pending) {
        for (uint32_t s = 0u; s < w->slot_count; ++s) {
            if (s == slot || w->slot_write_seq[s] == 0u) continue;
            const uint64_t invalid = w->slot_write_seq[s] + 1u;
            const off_t old_off = (off_t)UML_SHM_SLOT_HDR_BASE + (off_t)s * UML_SHM_SLOT_HDR_STRIDE;
            if (!pwrite_all(w->shm_fd, &invalid, sizeof(invalid), old_off)) return false;
        }
    }

    /* Step 5: Publish the freshly committed slot and its generation together. */
    w->global_hdr.latest_frame_seq = next_frame_seq;
    w->global_hdr.latest_slot_index = slot;
    w->global_hdr.active_width = width;
    w->global_hdr.active_height = height;
    w->global_hdr.active_stride = dst_stride;
    w->global_hdr.active_format = UML_SHM_FORMAT_RGBA_8888;
    w->global_hdr.latest_publish_ns = publish_ns;
    if (!pwrite_all(w->shm_fd, &w->global_hdr, sizeof(w->global_hdr), UML_SHM_GLOBAL_HDR_OFFSET)) {
        return false;
    }
    w->generation_pending = false;

    /* Commit writer state only after all pwrite_all steps succeeded */
    w->slot_needs_full[slot] = false;
    w->slot_accum_damage[slot] = (UmlRect){0u, 0u, 0u, 0u};
    for (uint32_t s = 0u; s < w->slot_count; ++s) {
        if (s == slot) {
            continue;
        }
        if (is_full_frame) {
            w->slot_needs_full[s] = true;
            w->slot_accum_damage[s] = (UmlRect){0u, 0u, 0u, 0u};
        } else if (!w->slot_needs_full[s]) {
            w->slot_accum_damage[s] = uml_shm_rect_union(w->slot_accum_damage[s], frame_damage);
        }
    }
    w->slot_write_seq[slot] = even_seq;
    w->frame_seq = next_frame_seq;
    w->next_slot = (slot + 1u) % w->slot_count;

    if (out_res) {
        out_res->frame_seq = next_frame_seq;
        out_res->slot_index = slot;
        out_res->flags = slot_flags;
        out_res->frame_damage = frame_damage;
        out_res->slot_write_rect = slot_write_rect;
    }
    return true;
}

UmlCtrlParseStatus uml_shm_ctrl_parse(const uint8_t *buf,
                                      size_t buf_len,
                                      UmlCtrlMessage *out_msg,
                                      size_t *out_consumed) {
    if (out_consumed) {
        *out_consumed = 0u;
    }
    if (!buf || !out_msg) {
        return UML_CTRL_ERR;
    }
    if (buf_len < UML_CTRL_HDR_SIZE) {
        return UML_CTRL_NEED_MORE;
    }

    const uint8_t type = buf[0];
    const uint8_t flags = buf[1];
    const uint16_t payload_len = read_le16(buf + 2);

    /* Validate type & expected payload length BEFORE waiting for full payload,
     * so malformed/oversized frames fail fast without buffering unbounded bytes. */
    switch (type) {
        case UML_CTRL_INPUT_POINTER_ABS:
            if (payload_len != 12u) return UML_CTRL_ERR;
            break;
        case UML_CTRL_INPUT_KEY:
            if (payload_len != 8u) return UML_CTRL_ERR;
            break;
        case UML_CTRL_INPUT_TEXT_UTF8:
            if (payload_len == 0u || payload_len > UML_CTRL_MAX_TEXT_LEN) return UML_CTRL_ERR;
            break;
        case UML_CTRL_SET_GENERATION:
            if (payload_len != UML_SHM_GENERATION_LEN) return UML_CTRL_ERR;
            break;
        case UML_CTRL_INPUT_POINTER_REL:
            if (payload_len != 12u) return UML_CTRL_ERR;
            break;
        case UML_CTRL_INPUT_SCROLL:
            if (payload_len != 8u) return UML_CTRL_ERR;
            break;
        case UML_CTRL_REQUEST_FULL_FRAME:
            if (payload_len != 0u) return UML_CTRL_ERR;
            break;
        default:
            return UML_CTRL_ERR;
    }

    const size_t total_len = (size_t)UML_CTRL_HDR_SIZE + (size_t)payload_len;
    if (buf_len < total_len) {
        return UML_CTRL_NEED_MORE;
    }

    memset(out_msg, 0, sizeof(*out_msg));
    out_msg->type = type;
    out_msg->flags = flags;
    out_msg->payload_len = payload_len;
    const uint8_t *p = buf + UML_CTRL_HDR_SIZE;

    switch (type) {
        case UML_CTRL_INPUT_POINTER_ABS:
            out_msg->u.pointer_abs.x = read_le16(p + 0);
            out_msg->u.pointer_abs.y = read_le16(p + 2);
            out_msg->u.pointer_abs.width = read_le16(p + 4);
            out_msg->u.pointer_abs.height = read_le16(p + 6);
            out_msg->u.pointer_abs.button_mask = read_le32(p + 8);
            break;
        case UML_CTRL_INPUT_KEY:
            out_msg->u.key.keycode_or_keysym = read_le32(p + 0);
            out_msg->u.key.down = p[4];
            out_msg->u.key.is_linux_keycode = p[5];
            out_msg->u.key.reserved = read_le16(p + 6);
            break;
        case UML_CTRL_INPUT_TEXT_UTF8:
            out_msg->u.text.utf8 = p;
            out_msg->u.text.len = payload_len;
            break;
        case UML_CTRL_SET_GENERATION:
            if (!uml_shm_is_valid_generation((const char *)p, UML_SHM_GENERATION_LEN)) {
                return UML_CTRL_ERR;
            }
            memcpy(out_msg->u.set_generation.generation, p, UML_SHM_GENERATION_LEN);
            break;
        case UML_CTRL_INPUT_POINTER_REL:
            out_msg->u.pointer_rel.dx = (int32_t)read_le32(p + 0);
            out_msg->u.pointer_rel.dy = (int32_t)read_le32(p + 4);
            out_msg->u.pointer_rel.button_mask = read_le32(p + 8);
            break;
        case UML_CTRL_INPUT_SCROLL:
            out_msg->u.scroll.dx = (int32_t)read_le32(p + 0);
            out_msg->u.scroll.dy = (int32_t)read_le32(p + 4);
            break;
        case UML_CTRL_REQUEST_FULL_FRAME:
            break;
        default:
            return UML_CTRL_ERR;
    }

    if (out_consumed) {
        *out_consumed = total_len;
    }
    return UML_CTRL_OK;
}
