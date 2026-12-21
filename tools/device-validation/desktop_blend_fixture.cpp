/* SPDX-License-Identifier: GPL-3.0-or-later */
// Linux fixture only. Exercise the actual pipeline after proving the production
// device selector refuses the explicitly chosen CPU driver.
#include "../../app/src/main/cpp/graphics/desktop_blend.cpp"
#include <algorithm>

namespace {
Blend fixture;
}

extern "C" bool prepare_cpu_fixture() {
    if (fixture.init() || !fixture.instance || fixture.device || !fixture.EnumeratePhysicalDevices)
        return false;
    VkPhysicalDevice physical{};
    uint32_t count = 1;
    if (fixture.EnumeratePhysicalDevices(fixture.instance, &count, &physical) != VK_SUCCESS ||
            count != 1) return false;
    VkPhysicalDeviceProperties properties{};
    fixture.GetPhysicalDeviceProperties(physical, &properties);
    if (properties.deviceType != VK_PHYSICAL_DEVICE_TYPE_CPU || !fixture.setup(physical, 0))
        return false;
    uint32_t warmup[] = {0x8000007f, 0xff00ff00};
    return !fixture.apply(warmup, 0) && !fixture.apply(warmup, kMaxPixels + 1) &&
            fixture.apply(warmup, 1) && warmup[0] == 0xff007f7f;
}

extern "C" bool verify_blend(uint8_t *data, uint32_t pixels) {
    if (!data || !pixels || pixels > kMaxPixels) return false;
    auto expected = new uint8_t[pixels * 4];
    for (uint32_t i = 0; i < pixels * 4; i++) {
        int alpha = data[i / 4 * 4 + 3];
        expected[i] = std::min(255, data[i] + (data[pixels * 4 + i] * (255 - alpha) + 127) / 255);
    }
    std::memcpy(fixture.mapped, data, pixels * 8);
    bool ok = fixture.apply(fixture.mapped, pixels) &&
            !std::memcmp(expected, fixture.mapped, pixels * 4);
    if (ok) std::memcpy(data, fixture.mapped, pixels * 4);
    delete[] expected;
    return ok;
}
