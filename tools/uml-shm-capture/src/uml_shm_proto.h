/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Shared binary ABI ("USHM" v1, Little-Endian) between Guest ARM64
 * orchestella-shm-capture and Host Android UmlShmRingFormat / JNI bridge. */
#ifndef ORCHESTELLA_UML_SHM_PROTO_H
#define ORCHESTELLA_UML_SHM_PROTO_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Ring file layout constants */
#define UML_SHM_MAGIC               0x4D485355u /* "USHM" little-endian */
#define UML_SHM_VERSION             1u
#define UML_SHM_MIN_SLOTS           2u
#define UML_SHM_MAX_SLOTS           3u
#define UML_SHM_DEFAULT_SLOTS       3u
#define UML_SHM_SLOT_STRIDE_BYTES   16777216u   /* 16 MiB */
#define UML_SHM_SLOTS_BASE_OFFSET   4096u       /* 0x1000 */
#define UML_SHM_TOTAL_FILE_SIZE     50335744u   /* 4096 + 3 * 16777216 */

#define UML_SHM_GLOBAL_HDR_OFFSET   0x000u
#define UML_SHM_SLOT_HDR_BASE       0x080u
#define UML_SHM_SLOT_HDR_STRIDE     0x080u
#define UML_SHM_DAMAGE_HIST_OFFSET  0x200u
#define UML_SHM_MAX_DAMAGE_HISTORY  16u
#define UML_SHM_DAMAGE_HIST_MASK    15u
#define UML_SHM_SLOT_GENERATION_BASE 0x400u
#define UML_SHM_MAX_SLOT_RECTS      4u

#define UML_SHM_MAX_EDGE            4096u
#define UML_SHM_MAX_PIXELS          4194304u    /* 4096 * 1024 / 2048 * 2048 */

#define UML_SHM_FORMAT_RGBA_8888    1u
#define UML_SHM_GLOBAL_FLAG_SLOT_GENERATIONS 0x00000001u
#define UML_SHM_SLOT_FLAG_FULL_FRAME 0x00000001u

#define UML_SHM_GENERATION_LEN      32u

/* Wayland wl_shm format constants */
#define UML_WL_SHM_FORMAT_ARGB8888  0x00000000u
#define UML_WL_SHM_FORMAT_XRGB8888  0x00000001u
/* FourCC DRM/wl_shm formats: 'XB24' = XBGR8888, 'AB24' = ABGR8888 */
#define UML_WL_SHM_FORMAT_XBGR8888  0x34324258u
#define UML_WL_SHM_FORMAT_ABGR8888  0x34324241u

/* Control / notify stream constants */
#define UML_SHM_READY_BANNER        "ORCHESTELLA/DISPLAY-SHM READY 1\n"
#define UML_SHM_ERROR_INIT_BANNER   "ORCHESTELLA/DISPLAY ERROR shm-init-failed\n"

/* Guest -> Host 16-byte notify frame */
#define UML_SHM_NOTIFY_TYPE_FRAME   0x01u
#define UML_SHM_NOTIFY_WIRE_SIZE    16u

/* Host -> Guest framed messages (4-byte header: u8 type, u8 flags, u16 payload_len) */
#define UML_CTRL_HDR_SIZE           4u
#define UML_CTRL_MAX_TEXT_LEN       4096u

#define UML_CTRL_INPUT_POINTER_ABS  0x10u /* 12 B */
#define UML_CTRL_INPUT_KEY          0x11u /* 8 B */
#define UML_CTRL_INPUT_TEXT_UTF8    0x12u /* 1..4096 B */
#define UML_CTRL_SET_GENERATION     0x13u /* 32 B ASCII lowercase hex */
#define UML_CTRL_INPUT_POINTER_REL  0x14u /* 12 B */
#define UML_CTRL_INPUT_SCROLL       0x15u /* 8 B */
#define UML_CTRL_REQUEST_FULL_FRAME 0x16u /* 0 B */

typedef struct UmlShmGlobalHeader {
    uint32_t magic;               /* 0x00 */
    uint32_t version;             /* 0x04 */
    uint32_t slot_count;          /* 0x08 */
    uint32_t slot_stride_bytes;   /* 0x0C */
    uint32_t slots_base_offset;   /* 0x10 */
    uint32_t max_damage_history;  /* 0x14 */
    uint64_t latest_frame_seq;    /* 0x18 */
    uint32_t latest_slot_index;   /* 0x20 */
    uint32_t active_width;        /* 0x24 */
    uint32_t active_height;       /* 0x28 */
    uint32_t active_stride;       /* 0x2C */
    uint32_t active_format;       /* 0x30 */
    uint32_t flags;               /* 0x34 */
    char     generation[32];      /* 0x38 */
    uint64_t latest_publish_ns;   /* 0x58 */
    uint8_t  reserved[32];        /* 0x60 */
} UmlShmGlobalHeader;

typedef struct UmlShmSlotHeader {
    uint64_t write_seq;           /* 0x00 */
    uint64_t frame_seq;           /* 0x08 */
    uint64_t publish_ns;          /* 0x10 */
    uint32_t width;               /* 0x18 */
    uint32_t height;              /* 0x1C */
    uint32_t stride;              /* 0x20 */
    uint32_t format;              /* 0x24 */
    uint32_t damage_count;        /* 0x28 */
    uint32_t flags;               /* 0x2C */
    uint32_t union_dirty_x;       /* 0x30 */
    uint32_t union_dirty_y;       /* 0x34 */
    uint32_t union_dirty_w;       /* 0x38 */
    uint32_t union_dirty_h;       /* 0x3C */
    uint32_t rects[4][4];         /* 0x40 */
} UmlShmSlotHeader;

typedef struct UmlShmDamageHistoryEntry {
    uint64_t frame_seq;           /* 0x00 */
    uint32_t width;               /* 0x08 */
    uint32_t height;              /* 0x0C */
    uint32_t dirty_x;             /* 0x10 */
    uint32_t dirty_y;             /* 0x14 */
    uint32_t dirty_w;             /* 0x18 */
    uint32_t dirty_h;             /* 0x1C */
} UmlShmDamageHistoryEntry;

#if defined(__STDC_VERSION__) && __STDC_VERSION__ >= 201112L
_Static_assert(sizeof(UmlShmGlobalHeader) == 128, "Global header must be 128 bytes");
_Static_assert(offsetof(UmlShmGlobalHeader, magic) == 0x00, "offset magic");
_Static_assert(offsetof(UmlShmGlobalHeader, version) == 0x04, "offset version");
_Static_assert(offsetof(UmlShmGlobalHeader, slot_count) == 0x08, "offset slot_count");
_Static_assert(offsetof(UmlShmGlobalHeader, slot_stride_bytes) == 0x0C, "offset slot_stride_bytes");
_Static_assert(offsetof(UmlShmGlobalHeader, slots_base_offset) == 0x10, "offset slots_base_offset");
_Static_assert(offsetof(UmlShmGlobalHeader, max_damage_history) == 0x14, "offset max_damage_history");
_Static_assert(offsetof(UmlShmGlobalHeader, latest_frame_seq) == 0x18, "offset latest_frame_seq");
_Static_assert(offsetof(UmlShmGlobalHeader, latest_slot_index) == 0x20, "offset latest_slot_index");
_Static_assert(offsetof(UmlShmGlobalHeader, active_width) == 0x24, "offset active_width");
_Static_assert(offsetof(UmlShmGlobalHeader, active_height) == 0x28, "offset active_height");
_Static_assert(offsetof(UmlShmGlobalHeader, active_stride) == 0x2C, "offset active_stride");
_Static_assert(offsetof(UmlShmGlobalHeader, active_format) == 0x30, "offset active_format");
_Static_assert(offsetof(UmlShmGlobalHeader, flags) == 0x34, "offset flags");
_Static_assert(offsetof(UmlShmGlobalHeader, generation) == 0x38, "offset generation");
_Static_assert(offsetof(UmlShmGlobalHeader, latest_publish_ns) == 0x58, "offset latest_publish_ns");
_Static_assert(offsetof(UmlShmGlobalHeader, reserved) == 0x60, "offset reserved");

_Static_assert(sizeof(UmlShmSlotHeader) == 128, "Slot header must be 128 bytes");
_Static_assert(offsetof(UmlShmSlotHeader, write_seq) == 0x00, "offset write_seq");
_Static_assert(offsetof(UmlShmSlotHeader, frame_seq) == 0x08, "offset frame_seq");
_Static_assert(offsetof(UmlShmSlotHeader, publish_ns) == 0x10, "offset publish_ns");
_Static_assert(offsetof(UmlShmSlotHeader, width) == 0x18, "offset width");
_Static_assert(offsetof(UmlShmSlotHeader, height) == 0x1C, "offset height");
_Static_assert(offsetof(UmlShmSlotHeader, stride) == 0x20, "offset stride");
_Static_assert(offsetof(UmlShmSlotHeader, format) == 0x24, "offset format");
_Static_assert(offsetof(UmlShmSlotHeader, damage_count) == 0x28, "offset damage_count");
_Static_assert(offsetof(UmlShmSlotHeader, flags) == 0x2C, "offset flags");
_Static_assert(offsetof(UmlShmSlotHeader, union_dirty_x) == 0x30, "offset union_dirty_x");
_Static_assert(offsetof(UmlShmSlotHeader, union_dirty_y) == 0x34, "offset union_dirty_y");
_Static_assert(offsetof(UmlShmSlotHeader, union_dirty_w) == 0x38, "offset union_dirty_w");
_Static_assert(offsetof(UmlShmSlotHeader, union_dirty_h) == 0x3C, "offset union_dirty_h");
_Static_assert(offsetof(UmlShmSlotHeader, rects) == 0x40, "offset rects");

_Static_assert(sizeof(UmlShmDamageHistoryEntry) == 32, "Damage history entry must be 32 bytes");
_Static_assert(offsetof(UmlShmDamageHistoryEntry, frame_seq) == 0x00, "offset dh frame_seq");
_Static_assert(offsetof(UmlShmDamageHistoryEntry, width) == 0x08, "offset dh width");
_Static_assert(offsetof(UmlShmDamageHistoryEntry, height) == 0x0C, "offset dh height");
_Static_assert(offsetof(UmlShmDamageHistoryEntry, dirty_x) == 0x10, "offset dh dirty_x");
_Static_assert(offsetof(UmlShmDamageHistoryEntry, dirty_y) == 0x14, "offset dh dirty_y");
_Static_assert(offsetof(UmlShmDamageHistoryEntry, dirty_w) == 0x18, "offset dh dirty_w");
_Static_assert(offsetof(UmlShmDamageHistoryEntry, dirty_h) == 0x1C, "offset dh dirty_h");
#endif

#ifdef __cplusplus
}
#endif

#endif /* ORCHESTELLA_UML_SHM_PROTO_H */
