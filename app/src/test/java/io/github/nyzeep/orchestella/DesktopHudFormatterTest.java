package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import io.github.nyzeep.orchestella.runtime.contract.SessionCapabilities;
import org.junit.Test;

/**
 * TDD Red Phase: Unit tests for DesktopHudFormatter.
 * Verifies FPS formatting, resolution and scale formatting, connection state transitions,
 * virtualization graphics strategy badges, and boundary condition defenses.
 */
public final class DesktopHudFormatterTest {

    @Test
    public void testFormatFpsNormalAndClamped() {
        assertEquals("60 FPS", DesktopHudFormatter.formatFps(60));
        assertEquals("120 FPS", DesktopHudFormatter.formatFps(120));
        assertEquals("0 FPS", DesktopHudFormatter.formatFps(0));
        assertEquals("0 FPS", DesktopHudFormatter.formatFps(-10));
    }

    @Test
    public void testFormatResolutionAndScale() {
        assertEquals("1920x1080 @ 1.0x", DesktopHudFormatter.formatResolution(1920, 1080, 1.0));
        assertEquals("2400x1080 @ 1.5x", DesktopHudFormatter.formatResolution(2400, 1080, 1.5));
        assertEquals("0x0 @ 1.0x", DesktopHudFormatter.formatResolution(0, 0, 1.0));
        assertEquals("1280x720 @ 1.0x", DesktopHudFormatter.formatResolution(1280, 720, 0.0));
        assertEquals("1280x720 @ 1.0x", DesktopHudFormatter.formatResolution(1280, 720, -0.5));
    }

    @Test
    public void testFormatConnectionState() {
        assertEquals("CONNECTED", DesktopHudFormatter.formatConnectionState(DisplayChannel.ConnectionState.CONNECTED));
        assertEquals("DISCONNECTED", DesktopHudFormatter.formatConnectionState(DisplayChannel.ConnectionState.DISCONNECTED));
        assertEquals("ERROR", DesktopHudFormatter.formatConnectionState(DisplayChannel.ConnectionState.ERROR));
        assertEquals("DISCONNECTED", DesktopHudFormatter.formatConnectionState(null));
    }

    @Test
    public void testFormatGraphicsBadge() {
        FullLinuxContract.CapabilityMatrix softwareWithGfx =
                FullLinuxContract.CapabilityMatrix.softwareVirtualizationWithGraphics();
        assertEquals("RFB 显示（本地套接字）", DesktopHudFormatter.formatBadge(softwareWithGfx));

        FullLinuxContract.CapabilityMatrix hardwareWithGfx =
                FullLinuxContract.CapabilityMatrix.hardwareVirtualizationWithGraphics();
        assertEquals("RFB 显示（vsock CPU 拷贝）", DesktopHudFormatter.formatBadge(hardwareWithGfx));

        FullLinuxContract.CapabilityMatrix softwareNoGfx =
                FullLinuxContract.CapabilityMatrix.softwareVirtualizationBaseline();
        assertEquals("无图形通道", DesktopHudFormatter.formatBadge(softwareNoGfx));

        assertEquals("未知通道", DesktopHudFormatter.formatBadge((FullLinuxContract.CapabilityMatrix) null));
        assertEquals("未知通道", DesktopHudFormatter.formatBadge((String) null));
    }

    @Test
    public void testFormatExpandedComposite() {
        String formatted = DesktopHudFormatter.formatExpanded(
                60, 1920, 1080, 1.0,
                DisplayChannel.ConnectionState.CONNECTED,
                "Wayland 原生通道（共享内存）"
        );
        assertEquals("60 FPS | 1920x1080 @ 1.0x | CONNECTED | Wayland 原生通道（共享内存）", formatted);
    }

    @Test
    public void testFormatCollapsedComposite() {
        String formatted = DesktopHudFormatter.formatCollapsed(
                60, DisplayChannel.ConnectionState.CONNECTED
        );
        assertEquals("60 FPS | CONNECTED", formatted);

        String disconnected = DesktopHudFormatter.formatCollapsed(
                0, DisplayChannel.ConnectionState.DISCONNECTED
        );
        assertEquals("0 FPS | DISCONNECTED", disconnected);
    }

    @Test
    public void testFormatFromBadgeInfo() {
        WaylandSurfaceController.HudBadgeInfo info = new WaylandSurfaceController.HudBadgeInfo(
                60,
                DisplayChannel.ConnectionState.CONNECTED,
                1080,
                2400,
                1920,
                1080,
                1200L,
                2L
        );
        FullLinuxContract.CapabilityMatrix matrix =
                FullLinuxContract.CapabilityMatrix.hardwareVirtualizationWithGraphics();

        String expanded = DesktopHudFormatter.formatExpanded(info, matrix);
        assertTrue(expanded.contains("60 FPS"));
        assertTrue(expanded.contains("1920x1080 @ 1.0x"));
        assertTrue(expanded.contains("CONNECTED"));
        assertTrue(expanded.contains("RFB"));

        WaylandSurfaceController.HudBadgeInfo scaledInfo = new WaylandSurfaceController.HudBadgeInfo(
                60,
                DisplayChannel.ConnectionState.CONNECTED,
                1264,
                2736,
                1264,
                2736,
                1200L,
                2L,
                2.0
        );
        String scaledExpanded = DesktopHudFormatter.formatExpanded(scaledInfo, matrix);
        assertTrue(scaledExpanded.contains("1264x2736 @ 2.0x"));

        String collapsed = DesktopHudFormatter.formatCollapsed(info);
        assertEquals("60 FPS | CONNECTED", collapsed);

        assertNotNull(DesktopHudFormatter.formatExpanded(null, null));
        assertNotNull(DesktopHudFormatter.formatCollapsed((WaylandSurfaceController.HudBadgeInfo) null));
    }

    @Test
    public void testUnifiedRuntimeCapsuleCollapsedAndExpandedFormatting() {
        WaylandSurfaceController.HudBadgeInfo info = new WaylandSurfaceController.HudBadgeInfo(
                60, DisplayChannel.ConnectionState.CONNECTED, 1080, 2400, 1920, 1080, 100L, 0L, 1.0);
        FullLinuxContract.CapabilityMatrix umlMatrix = FullLinuxContract.CapabilityMatrix.from(
                SessionCapabilities.builder(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL)
                        .terminal(true)
                        .bridge(true)
                        .display(SessionCapabilities.DisplayTransport.RFB)
                        .build());
        ExecutionStrategyPresentation.RuntimeIdentity umlIdentity =
                ExecutionStrategyPresentation.forStrategy(
                        FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL, "full-smp-arm64", umlMatrix);

        DesktopHudFormatter.RuntimeContext ctx = DesktopHudFormatter.resolveRuntimeContext(
                umlIdentity, umlMatrix, "ZRLE", false);
        assertEquals("UML · Wayland · ZRLE · 2D · 60 FPS",
                DesktopHudFormatter.formatUnifiedCollapsed(info, ctx));
        assertEquals("UML · Wayland · ZRLE · 2D · 60 FPS | 1920x1080 @ 1.0x | CONNECTED",
                DesktopHudFormatter.formatUnifiedExpanded(info, ctx));
    }

    @Test
    public void testUnifiedRuntimeContextNeverFakesGpuAcceleration() {
        FullLinuxContract.CapabilityMatrix swMatrix =
                FullLinuxContract.CapabilityMatrix.softwareVirtualizationWithGraphics();
        assertFalse(swMatrix.supportsGpuAcceleration());

        // Even if caller passes gpuAccelerated = true, CapabilityMatrix says false -> MUST stay 2D!
        DesktopHudFormatter.RuntimeContext coerced = DesktopHudFormatter.resolveRuntimeContext(
                ExecutionStrategyPresentation.forStrategy(
                        FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION, null, swMatrix),
                swMatrix, "Raw", true);
        assertFalse(coerced.gpuAccelerated());
        assertEquals("2D", coerced.rendererLabel());
        assertEquals("QEMU", coerced.engineLabel());

        // Genuine GPU capability matrix reports GPU honestly
        FullLinuxContract.CapabilityMatrix gpuMatrix = FullLinuxContract.CapabilityMatrix.from(
                SessionCapabilities.builder(FullLinuxContract.ExecutionStrategy.HARDWARE_VIRTUALIZATION)
                        .hardwareAcceleration(true)
                        .terminal(true)
                        .bridge(true)
                        .display(SessionCapabilities.DisplayTransport.RFB)
                        .gpuAcceleration(true)
                        .build());
        assertTrue(gpuMatrix.supportsGpuAcceleration());
        DesktopHudFormatter.RuntimeContext honestGpu = DesktopHudFormatter.resolveRuntimeContext(
                ExecutionStrategyPresentation.forStrategy(
                        FullLinuxContract.ExecutionStrategy.HARDWARE_VIRTUALIZATION, null, gpuMatrix),
                gpuMatrix, "ZRLE", true);
        assertTrue(honestGpu.gpuAccelerated());
        assertEquals("GPU", honestGpu.rendererLabel());
        assertEquals("AVF", honestGpu.engineLabel());
    }
}
