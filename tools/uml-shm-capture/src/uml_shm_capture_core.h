/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef ORCHESTELLA_UML_SHM_CAPTURE_CORE_H
#define ORCHESTELLA_UML_SHM_CAPTURE_CORE_H

#include "uml_shm_proto.h"

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct UmlRect {
    uint32_t x;
    uint32_t y;
    uint32_t w;
    uint32_t h;
} UmlRect;

/* Validates and clamps a damage rectangle against [0..frame_w) x [0..frame_h).
 * Returns false if the resulting rectangle is empty or completely out of bounds. */
bool uml_shm_clamp_rect(int64_t x, int64_t y, int64_t w, int64_t h,
                        uint32_t frame_w, uint32_t frame_h,
                        UmlRect *out_rect);

/* Computes the bounding-box union of two rectangles (empty rect is identity). */
UmlRect uml_shm_rect_union(UmlRect a, UmlRect b);

/* Converts one pixel row of `pixel_count` pixels from a supported wl_shm format
 * (XRGB8888, ARGB8888, XBGR8888, ABGR8888) into tightly packed RGBA8888 with
 * opaque alpha (0xFF). Returns false for unsupported formats. */
bool uml_shm_convert_row_to_rgba(uint32_t wl_shm_format,
                                 const uint8_t *src_row,
                                 uint8_t *dst_rgba,
                                 uint32_t pixel_count);

/* Validates a 32-byte ASCII lowercase hex generation token ([0-9a-f]{32}). */
bool uml_shm_is_valid_generation(const char *gen, size_t len);

/* Encodes a 16-byte Guest -> Host frame notification packet (LE). */
void uml_shm_encode_notify(uint8_t out_buf[UML_SHM_NOTIFY_WIRE_SIZE],
                           uint8_t slot_index,
                           uint16_t flags,
                           uint64_t frame_seq);

/* Capture retry backoff durations (ns): fast 2 ms retry on transient 1st failure
 * (e.g. output resize cancelling parked copy_with_damage), 20 ms steady backoff thereafter. */
#define UML_SHM_FIRST_RETRY_BACKOFF_NS  2000000ull
#define UML_SHM_STEADY_RETRY_BACKOFF_NS 20000000ull

uint64_t uml_shm_capture_retry_backoff_ns(uint32_t consecutive_failures);

/* Per-slot ring writer with local RGBA shadow and pwrite() hostfs coherency. */
typedef struct UmlShmRingWriter {
    int                shm_fd;
    uint32_t           slot_count;
    uint32_t           width;
    uint32_t           height;
    uint32_t           stride;
    uint8_t           *shadow_rgba;
    size_t             shadow_capacity;
    uint64_t           frame_seq;
    uint32_t           next_slot;
    uint64_t           slot_write_seq[UML_SHM_MAX_SLOTS];
    UmlRect            slot_accum_damage[UML_SHM_MAX_SLOTS];
    bool               slot_needs_full[UML_SHM_MAX_SLOTS];
    UmlShmGlobalHeader global_hdr;
    bool               generation_pending;
    bool               initialized;
} UmlShmRingWriter;

typedef struct UmlShmPublishResult {
    uint64_t frame_seq;
    uint32_t slot_index;
    uint32_t flags;
    UmlRect  frame_damage;
    UmlRect  slot_write_rect;
} UmlShmPublishResult;

bool uml_shm_writer_init(UmlShmRingWriter *w, int shm_fd, uint32_t slot_count);
void uml_shm_writer_destroy(UmlShmRingWriter *w);
bool uml_shm_writer_set_generation(UmlShmRingWriter *w, const char generation[UML_SHM_GENERATION_LEN]);

/* Publishes a captured wl_shm frame into the next ring slot via pwrite().
 * `damage_rects` may be NULL or `damage_count == 0` for a full frame. */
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
                                  UmlShmPublishResult *out_res);

/* Host -> Guest control stream binary message parser */
typedef enum UmlCtrlParseStatus {
    UML_CTRL_OK = 0,
    UML_CTRL_NEED_MORE = 1,
    UML_CTRL_ERR = -1,
} UmlCtrlParseStatus;

typedef struct UmlCtrlMessage {
    uint8_t  type;
    uint8_t  flags;
    uint16_t payload_len;
    union {
        struct {
            uint16_t x;
            uint16_t y;
            uint16_t width;
            uint16_t height;
            uint32_t button_mask;
        } pointer_abs;
        struct {
            uint32_t keycode_or_keysym;
            uint8_t  down;
            uint8_t  is_linux_keycode;
            uint16_t reserved;
        } key;
        struct {
            const uint8_t *utf8;
            uint16_t       len;
        } text;
        struct {
            char generation[UML_SHM_GENERATION_LEN];
        } set_generation;
        struct {
            int32_t  dx;
            int32_t  dy;
            uint32_t button_mask;
        } pointer_rel;
        struct {
            int32_t dx;
            int32_t dy;
        } scroll;
    } u;
} UmlCtrlMessage;

UmlCtrlParseStatus uml_shm_ctrl_parse(const uint8_t *buf,
                                      size_t buf_len,
                                      UmlCtrlMessage *out_msg,
                                      size_t *out_consumed);

#ifdef __cplusplus
}
#endif

#endif /* ORCHESTELLA_UML_SHM_CAPTURE_CORE_H */
