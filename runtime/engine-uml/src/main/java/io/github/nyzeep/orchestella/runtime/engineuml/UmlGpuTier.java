package io.github.nyzeep.orchestella.runtime.engineuml;

import java.util.Locale;

/**
 * Capability tier reported by isolated GPU preflight probing ({@code libuml_vk_host.so --probe}).
 */
public enum UmlGpuTier {
    VULKAN_NATIVE_1_2("vulkan-native-1.2", true),
    VULKAN_ZINK_GL43("vulkan-zink-gl43", true),
    BASIC_3D("basic-3d", true),
    LLVMPIPE("llvmpipe", false),
    UNAVAILABLE("unavailable", false);

    private final String wireValue;
    private final boolean hardwareAccelerated;

    UmlGpuTier(String wireValue, boolean hardwareAccelerated) {
        this.wireValue = wireValue;
        this.hardwareAccelerated = hardwareAccelerated;
    }

    /** Stable lowercase wire identifier serialized in {@code gpu.probe.json}. */
    public String wireValue() {
        return wireValue;
    }

    /** True iff this tier provides real host GPU hardware acceleration (not CPU/llvmpipe). */
    public boolean isHardwareAccelerated() {
        return hardwareAccelerated;
    }

    /** Maps a wire string to {@link UmlGpuTier}, defaulting fail-closed to {@link #UNAVAILABLE}. */
    public static UmlGpuTier fromWireValue(String value) {
        if (value == null) {
            return UNAVAILABLE;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        for (UmlGpuTier tier : values()) {
            if (tier.wireValue.equals(normalized)) {
                return tier;
            }
        }
        return UNAVAILABLE;
    }
}
