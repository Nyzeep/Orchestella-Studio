/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef UML_VK_SHM_PIXELS_H
#define UML_VK_SHM_PIXELS_H
#include <stdbool.h>
#include <stdint.h>
#include <string.h>
#include <vulkan/vulkan.h>

/* Native-endian 0xAARRGGBB is the Wayland ARGB8888 wire layout. */
static inline bool wsi_packed_ten(VkFormat format) {
    return format == VK_FORMAT_A2R10G10B10_UNORM_PACK32 ||
           format == VK_FORMAT_A2B10G10R10_UNORM_PACK32;
}

static inline uint32_t wsi_unorm10(uint32_t channel) {
    return ((channel & 1023u) * 255u + 511u) / 1023u;
}

static inline void wsi_unpack_ten(uint8_t *data, size_t count, VkFormat format, bool opaque) {
    const bool low_red = format == VK_FORMAT_A2B10G10R10_UNORM_PACK32;
    for (size_t i = 0; i < count; ++i) {
        uint32_t v;
        memcpy(&v, data + 4 * i, sizeof(v));
        uint32_t a = opaque ? 255u : (v >> 30) * 85u;
        uint32_t r = wsi_unorm10(low_red ? v : (v >> 20));
        uint32_t g = wsi_unorm10(v >> 10);
        uint32_t b = wsi_unorm10(low_red ? (v >> 20) : v);
        uint32_t packed = (a << 24) | (r << 16) | (g << 8) | b;
        memcpy(data + 4 * i, &packed, sizeof(packed));
    }
}
#endif
