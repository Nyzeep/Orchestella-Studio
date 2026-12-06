package io.github.nyzeep.orchestella.runtime.engineuml;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

public final class UmlGpuPreflightResultTest {

    @Test
    public void mapsAllGpuTiersToAndFromWireStrings() {
        assertEquals("vulkan-native-1.2", UmlGpuTier.VULKAN_NATIVE_1_2.wireValue());
        assertEquals("vulkan-zink-gl43", UmlGpuTier.VULKAN_ZINK_GL43.wireValue());
        assertEquals("basic-3d", UmlGpuTier.BASIC_3D.wireValue());
        assertEquals("llvmpipe", UmlGpuTier.LLVMPIPE.wireValue());
        assertEquals("unavailable", UmlGpuTier.UNAVAILABLE.wireValue());

        assertEquals(UmlGpuTier.VULKAN_NATIVE_1_2, UmlGpuTier.fromWireValue("vulkan-native-1.2"));
        assertEquals(UmlGpuTier.VULKAN_ZINK_GL43, UmlGpuTier.fromWireValue("VULKAN-ZINK-GL43"));
        assertEquals(UmlGpuTier.BASIC_3D, UmlGpuTier.fromWireValue(" basic-3d "));
        assertEquals(UmlGpuTier.LLVMPIPE, UmlGpuTier.fromWireValue("llvmpipe"));
        assertEquals(UmlGpuTier.UNAVAILABLE, UmlGpuTier.fromWireValue("unavailable"));
        assertEquals(UmlGpuTier.UNAVAILABLE, UmlGpuTier.fromWireValue("unknown-tier"));
        assertEquals(UmlGpuTier.UNAVAILABLE, UmlGpuTier.fromWireValue(null));

        assertTrue(UmlGpuTier.VULKAN_NATIVE_1_2.isHardwareAccelerated());
        assertTrue(UmlGpuTier.VULKAN_ZINK_GL43.isHardwareAccelerated());
        assertTrue(UmlGpuTier.BASIC_3D.isHardwareAccelerated());
        assertFalse(UmlGpuTier.LLVMPIPE.isHardwareAccelerated());
        assertFalse(UmlGpuTier.UNAVAILABLE.isHardwareAccelerated());
    }

    @Test
    public void parsesValidHardwareProbeJsonInCamelAndSnakeCase() {
        String camelJson =
                """
                {
                  "available": true,
                  "tier": "vulkan-native-1.2",
                  "deviceName": "Synthetic Mobile GPU",
                  "instanceApiVersion": "1.3.275",
                  "deviceApiVersion": "1.2.270",
                  "deviceType": "INTEGRATED_GPU",
                  "quotaBytes": 536870912,
                  "probeLatencyMs": 42,
                  "renderSmokePassed": true,
                  "missingCapabilities": [],
                  "diagnosticReason": ""
                }
                """;

        UmlGpuPreflightResult result = UmlGpuPreflightResult.fromProbeJson(camelJson);
        assertTrue(result.available());
        assertEquals(UmlGpuTier.VULKAN_NATIVE_1_2, result.tier());
        assertEquals("Synthetic Mobile GPU", result.deviceName());
        assertEquals("1.3.275", result.instanceApiVersion());
        assertEquals("1.2.270", result.deviceApiVersion());
        assertEquals("INTEGRATED_GPU", result.deviceType());
        assertEquals(536870912L, result.quotaBytes());
        assertEquals(42L, result.probeLatencyMs());
        assertTrue(result.renderSmokePassed());
        assertEquals(List.of(), result.missingCapabilities());
        assertEquals("", result.diagnosticReason());

        String snakeJson =
                """
                {
                  "available": true,
                  "tier": "vulkan-zink-gl43",
                  "device_name": "Synthetic \\"Zink\\" GPU",
                  "instance_api_version": "1.2.0",
                  "device_api_version": "1.1.128",
                  "device_type": "DISCRETE_GPU",
                  "quota_bytes": 268435456,
                  "probe_latency_ms": 19,
                  "render_smoke_passed": true,
                  "missing_capabilities": ["shaderInt64", "timelineSemaphore"],
                  "extra_nested": {"ignored": [1, 2, true, null, "ok"]},
                  "diagnostic_reason": ""
                }
                """;

        UmlGpuPreflightResult snake = UmlGpuPreflightResult.fromProbeJson(snakeJson);
        assertTrue(snake.available());
        assertEquals(UmlGpuTier.VULKAN_ZINK_GL43, snake.tier());
        assertEquals("Synthetic \"Zink\" GPU", snake.deviceName());
        assertEquals(List.of("shaderInt64", "timelineSemaphore"), snake.missingCapabilities());
    }

    @Test
    public void parsesHostBinaryAnonymizedProbeSchemaVersion1() {
        String hostProbeJson =
                """
                {
                  "schemaVersion": 1,
                  "available": true,
                  "tier": "vulkan-native-1.2",
                  "reason": "ok",
                  "deviceType": "integrated_gpu",
                  "instanceApiVersion": "1.3.275",
                  "deviceApiVersion": "1.2.270",
                  "quotaBytes": 536870912,
                  "clampedHeapBytes": 536870912,
                  "graphicsQueue": true,
                  "computeQueue": true,
                  "mapMemorySmokeOk": true,
                  "allowedExtensionCount": 1,
                  "allowedExtensions": ["VK_KHR_swapchain"],
                  "missingCapabilities": []
                }
                """;

        UmlGpuPreflightResult result = UmlGpuPreflightResult.fromProbeJson(hostProbeJson);
        assertTrue(result.available());
        assertEquals(UmlGpuTier.VULKAN_NATIVE_1_2, result.tier());
        assertEquals("", result.deviceName());
        assertEquals("integrated_gpu", result.deviceType());
        assertEquals("1.3.275", result.instanceApiVersion());
        assertEquals("1.2.270", result.deviceApiVersion());
        assertEquals(536870912L, result.quotaBytes());
        assertTrue(result.renderSmokePassed());
        assertEquals("ok", result.diagnosticReason());
    }

    @Test
    public void rejectsCpuOnlyAndLlvmpipeAsUnavailableForHardwareAcceleration() {
        String cpuDeviceJson =
                """
                {
                  "available": true,
                  "tier": "vulkan-native-1.2",
                  "deviceName": "Software Rasterizer",
                  "instanceApiVersion": "1.3.0",
                  "deviceApiVersion": "1.3.0",
                  "deviceType": "CPU",
                  "quotaBytes": 134217728,
                  "probeLatencyMs": 15,
                  "renderSmokePassed": true,
                  "missingCapabilities": []
                }
                """;
        UmlGpuPreflightResult cpuResult = UmlGpuPreflightResult.fromProbeJson(cpuDeviceJson);
        assertFalse(cpuResult.available());
        assertEquals(UmlGpuTier.LLVMPIPE, cpuResult.tier());
        assertFalse(cpuResult.diagnosticReason().isBlank());

        String llvmpipeJson =
                """
                {
                  "available": true,
                  "tier": "llvmpipe",
                  "deviceName": "Software Renderer",
                  "deviceType": "OTHER",
                  "renderSmokePassed": true
                }
                """;
        UmlGpuPreflightResult llvmpipeResult = UmlGpuPreflightResult.fromProbeJson(llvmpipeJson);
        assertFalse(llvmpipeResult.available());
        assertEquals(UmlGpuTier.LLVMPIPE, llvmpipeResult.tier());

        String smokeFailedJson =
                """
                {
                  "available": true,
                  "tier": "vulkan-native-1.2",
                  "deviceName": "Synthetic Mobile GPU",
                  "deviceType": "INTEGRATED_GPU",
                  "renderSmokePassed": false
                }
                """;
        UmlGpuPreflightResult smokeFailed = UmlGpuPreflightResult.fromProbeJson(smokeFailedJson);
        assertFalse(smokeFailed.available());
        assertFalse(smokeFailed.renderSmokePassed());
        assertFalse(smokeFailed.diagnosticReason().isBlank());
    }

    @Test
    public void degradesGracefullyToUnavailableOnMalformedOrTruncatedJson() {
        String[] badPayloads = {
            null,
            "",
            "   ",
            "not json",
            "[1, 2, 3]",
            "{\"available\": true, \"tier\": \"vulkan-native-1.2\"",
            "{\"available\": \"not-a-bool\"}",
            "{".repeat(128) + "}".repeat(128)
        };

        for (String payload : badPayloads) {
            UmlGpuPreflightResult result = UmlGpuPreflightResult.fromProbeJson(payload);
            assertFalse("expected unavailable for payload: " + payload, result.available());
            assertEquals(UmlGpuTier.UNAVAILABLE, result.tier());
            assertFalse(result.diagnosticReason().isBlank());
        }
    }
}
