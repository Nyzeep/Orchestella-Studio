package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuRuntimeReceipt;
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
    public void unknownTransportIsNotRawAndWaitingIsNotConnected() {
        var ctx = new DesktopHudFormatter.RuntimeContext("UML", "Wayland", " ", false);
        assertEquals("—", ctx.encodingLabel());
        var info = new WaylandSurfaceController.HudBadgeInfo(42,
                DisplayChannel.ConnectionState.DISCONNECTED, 480, 800, 480, 800, 8, 0);
        var stale = new DesktopHudFormatter.RuntimeContext("UML", "Wayland", "SHM", false);
        assertFalse(DesktopHudFormatter.formatUnifiedCollapsed(info, stale).contains("SHM"));
    }

    @Test
    public void lifecycleProjectionRequiresFreshProofAndDistinguishesAllSixStates() {
        var connected = DisplayChannel.ConnectionState.CONNECTED;
        var lost = DisplayChannel.ConnectionState.DISCONNECTED;
        assertEquals("CONNECTING", DesktopHudFormatter.project(connected, false, false, -1, -1, false, false).name());
        assertEquals("LIVE", DesktopHudFormatter.project(connected, true, true, -1, -1, false, false).name());
        assertEquals("FALLBACK", DesktopHudFormatter.project(connected, true, true, -1, -1, true, false).name());
        assertEquals("CONNECTING", DesktopHudFormatter.project(connected, false, true, -1, -1, true, false).name());
        assertEquals("STALE", DesktopHudFormatter.project(connected, true, true, -1, 3500, true, false).name());
        assertEquals("RECONNECTING", DesktopHudFormatter.project(lost, false, true, 2400, -1, false, false).name());
        assertEquals("DISCONNECTED", DesktopHudFormatter.project(lost, false, true, 18000, -1, false, false).name());
        assertEquals("DISCONNECTED", DesktopHudFormatter.project(connected, true, true, -1, -1, false, true).name());
    }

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

    @Test
    public void testUmlGpuVerdictProjectsVulkanZinkFallbackDisabledAndProtectsQemu() {
        WaylandSurfaceController.HudBadgeInfo info = new WaylandSurfaceController.HudBadgeInfo(
                60, DisplayChannel.ConnectionState.CONNECTED, 1080, 2400, 1920, 1080, 100L, 0L, 1.0);
        FullLinuxContract.CapabilityMatrix umlMatrix = FullLinuxContract.CapabilityMatrix.from(
                SessionCapabilities.builder(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL)
                        .terminal(true)
                        .bridge(true)
                        .display(SessionCapabilities.DisplayTransport.RFB)
                        .build());
        UmlGpuCapabilityEvaluator.Assessment preLaunch = UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                true, true, true, "vulkan-zink", true, "Adreno Vulkan 1.3");

        // Verified Vulkan/Zink ACTIVE
        UmlGpuCapabilityEvaluator.RuntimeVerdict activeVerdict = UmlGpuCapabilityEvaluator.evaluateRuntime(
                preLaunch, true,
                new UmlGpuRuntimeReceipt("vulkan-zink", "4.5", "1.3.275", true, "", true, true));
        ExecutionStrategyPresentation.RuntimeIdentity activeIdentity =
                ExecutionStrategyPresentation.forStrategy(
                        FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                        "full-smp-arm64", umlMatrix, activeVerdict);
        DesktopHudFormatter.RuntimeContext activeCtx = DesktopHudFormatter.resolveRuntimeContext(
                activeIdentity, umlMatrix, "ZRLE", false, activeVerdict);
        assertTrue(activeCtx.gpuAccelerated());
        assertEquals("Vulkan/Zink", activeCtx.rendererLabel());
        assertEquals("UML · Wayland · ZRLE · Vulkan/Zink · 60 FPS",
                DesktopHudFormatter.formatUnifiedCollapsed(info, activeCtx));

        // Null-matrix identity bugfix: recognizes GPU 硬件加速 (Vulkan/Zink) and Basic 3D labels
        DesktopHudFormatter.RuntimeContext nullMatrixActive = DesktopHudFormatter.resolveRuntimeContext(
                activeIdentity, null, "ZRLE", true);
        assertTrue(nullMatrixActive.gpuAccelerated());

        // Verified Basic 3D ACTIVE
        UmlGpuCapabilityEvaluator.RuntimeVerdict basic3dVerdict = UmlGpuCapabilityEvaluator.evaluateRuntime(
                preLaunch, true,
                new UmlGpuRuntimeReceipt("basic-3d", "3.2", "1.1.0", true, "", false, false));
        DesktopHudFormatter.RuntimeContext basic3dCtx = DesktopHudFormatter.resolveRuntimeContext(
                activeIdentity, umlMatrix, "ZRLE", false, basic3dVerdict);
        assertTrue(basic3dCtx.gpuAccelerated());
        assertEquals("Vulkan/Zink 基础 3D", basic3dCtx.rendererLabel());

        // Forged lavapipe -> FALLBACK -> 2D (llvmpipe)
        UmlGpuCapabilityEvaluator.RuntimeVerdict lavapipeVerdict = UmlGpuCapabilityEvaluator.evaluateRuntime(
                preLaunch, true,
                new UmlGpuRuntimeReceipt("lavapipe", "4.5", "1.3.0", true, "NONE", true, true));
        DesktopHudFormatter.RuntimeContext fallbackCtx = DesktopHudFormatter.resolveRuntimeContext(
                activeIdentity, umlMatrix, "ZRLE", true, lavapipeVerdict);
        assertFalse(fallbackCtx.gpuAccelerated());
        assertEquals("2D (llvmpipe)", fallbackCtx.rendererLabel());
        assertEquals("UML · Wayland · ZRLE · 2D (llvmpipe) · 60 FPS",
                DesktopHudFormatter.formatUnifiedCollapsed(info, fallbackCtx));

        // User disabled -> DISABLED -> 2D (llvmpipe)
        UmlGpuCapabilityEvaluator.RuntimeVerdict disabledVerdict = UmlGpuCapabilityEvaluator.evaluateRuntime(
                preLaunch, false, null);
        DesktopHudFormatter.RuntimeContext disabledCtx = DesktopHudFormatter.resolveRuntimeContext(
                activeIdentity, umlMatrix, "Raw", true, disabledVerdict);
        assertFalse(disabledCtx.gpuAccelerated());
        assertEquals("2D (llvmpipe)", disabledCtx.rendererLabel());

        // Pending guest probe -> 2D (never fakes GPU before probe receipt)
        UmlGpuCapabilityEvaluator.RuntimeVerdict pendingVerdict = UmlGpuCapabilityEvaluator.evaluateRuntime(
                preLaunch, true, null);
        DesktopHudFormatter.RuntimeContext pendingCtx = DesktopHudFormatter.resolveRuntimeContext(
                activeIdentity, umlMatrix, "Raw", true, pendingVerdict);
        assertFalse(pendingCtx.gpuAccelerated());
        assertEquals("2D", pendingCtx.rendererLabel());

        // QEMU must NEVER adopt a UML GPU verdict; strictly gated on CapabilityMatrix.supportsGpuAcceleration()
        FullLinuxContract.CapabilityMatrix qemuSwMatrix =
                FullLinuxContract.CapabilityMatrix.softwareVirtualizationWithGraphics();
        DesktopHudFormatter.RuntimeContext qemuGuarded = DesktopHudFormatter.resolveRuntimeContext(
                ExecutionStrategyPresentation.forStrategy(
                        FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION, null, qemuSwMatrix),
                qemuSwMatrix, "Raw", true, activeVerdict);
        assertFalse(qemuGuarded.gpuAccelerated());
        assertEquals("2D", qemuGuarded.rendererLabel());
        assertEquals("QEMU", qemuGuarded.engineLabel());
    }
}
