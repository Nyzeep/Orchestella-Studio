package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuRuntimeReceipt;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.CapabilityMatrix;
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy;
import io.github.nyzeep.orchestella.runtime.contract.SessionCapabilities;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/**
 * G-03: HUD copy assembly and refresh-loop gating split out of DesktopActivity.
 * The status suffix must stay byte-identical between the controller and the text
 * plane (W1-03 corrected the data-plane wording to RFB CPU 拷贝呈现通路), and
 * the loop must keep its single-flight start/stop contract ({@code isHudUpdating}).
 */
public final class DesktopHudControllerTest {

    @Test
    public void liveHostFramesAnswerInputEvenWhenTheDesktopIsStaticAndRetireWithTheLayer() {
        var tracker = new DesktopHudController.RecoveryTracker();
        var frame = new WaylandSurfaceController.HudBadgeInfo(0, DisplayChannel.ConnectionState.CONNECTED,
                640, 480, 640, 480, 1, 0);
        var waiting = new DesktopHudController.Signals(false, true, 4, null, false, null, 0, false, null, 0, true, false);
        var visible = new DesktopHudController.Signals(false, true, 4, null, false, null, 0, false, null, 10, true, false);
        var input = new DesktopHudController.Signals(false, true, 4, null, false, null, 1, false, null, 10, true, false);
        var next = new DesktopHudController.Signals(false, true, 4, null, false, null, 1, false, null, 20, true, false);
        assertEquals("CONNECTING", tracker.observe(waiting, frame, 0, false).name());
        assertEquals("LIVE", tracker.observe(visible, frame, 1, false).name());
        tracker.observe(input, frame, 2, false);
        assertEquals("LIVE", tracker.observe(next, frame, 4000, false).name());
        assertEquals("CONNECTING", tracker.observe(waiting, frame, 5000, false).name());
        var fallback = new DesktopHudController.Signals(true, true, 4, null, true, null, 1, false, null, 0, true, false);
        assertEquals("FALLBACK", tracker.observe(fallback, frame, 6000, false).name());
        var resizing = new DesktopHudController.Signals(true, true, 4, null, false, null, 1, true, null, 30, true, false);
        assertEquals("CONNECTING", tracker.observe(resizing, frame, 7000, false).name());
        var swapped = new DesktopHudController.Signals(true, true, 4, null, false, null, 1, true, null, 0, true, true);
        assertEquals("LIVE", tracker.observe(swapped, frame, 7100, false).name());
        assertEquals("新尺寸已显示，等待来宾确认", swapped.windowStatus(true, true));
        assertEquals("全屏应用已呈现 · Android 合成", visible.windowStatus(true, true));
        assertEquals("桌面未聚焦", visible.windowStatus(false, true));
        assertEquals("桌面连接不可用", visible.windowStatus(true, false));
        assertEquals("已回退至共享内存桌面", fallback.windowStatus(true, true));
        assertEquals("等待当前桌面画面", waiting.windowStatus(true, true));
        var lost = new DesktopHudController.Signals(false, true, 0, null, false, null, 1, false, null, 30, true, false);
        assertEquals("RECONNECTING", tracker.observe(lost, frame, 8000, false).name());
        assertEquals("RECONNECTING", tracker.observe(lost, frame, 9000, false).name());
    }

    @Test
    public void relayAndAcceptedInputAreDifferentFromOfflineInternetAndAnIdleStaticFrame() {
        var tracker = new DesktopHudController.RecoveryTracker();
        var connected = io.github.nyzeep.orchestella.runtime.contract.DisplayChannel.ConnectionState.CONNECTED;
        var lost = io.github.nyzeep.orchestella.runtime.contract.DisplayChannel.ConnectionState.DISCONNECTED;
        var frame = new WaylandSurfaceController.HudBadgeInfo(0, connected, 10, 10, 10, 10, 5, 0);
        var dis = new WaylandSurfaceController.HudBadgeInfo(0, lost, 10, 10, 10, 10, 5, 0);
        var noInput = new DesktopHudController.Signals(true, true, 5, "uml-network-offline", false, null, 0, false, null);
        var input = new DesktopHudController.Signals(true, true, 5, null, false, null, 1, false, null);
        assertEquals("LIVE", tracker.observe(noInput, frame, 0, false).name());
        assertEquals("LIVE", tracker.observe(noInput, frame, 9000, false).name());
        assertEquals("LIVE", tracker.observe(input, frame, 9001, false).name());
        assertEquals("STALE", tracker.observe(input, frame, 12001, false).name());
        var next = new WaylandSurfaceController.HudBadgeInfo(0, connected, 10, 10, 10, 10, 6, 0);
        assertEquals("LIVE", tracker.observe(input, next, 12002, false).name());
        var offline = new DesktopHudController.Signals(false, true, 0, "uml-network-starting", false, null, 1, false, null);
        assertEquals("RECONNECTING", tracker.observe(offline, dis, 12003, false).name());
        assertEquals("DISCONNECTED", tracker.observe(offline, dis, 28000, false).name());
        var newEpoch = new DesktopHudController.Signals(false, true, 6, null, false, null, 1, false, null);
        assertFalse(tracker.observe(newEpoch, next, 28001, false).name().equals("LIVE"));
        var proved = new DesktopHudController.Signals(true, true, 6, null, false, null, 1, false, null);
        assertEquals("LIVE", tracker.observe(proved, next, 28002, false).name());
    }

    /** Records scheduling calls without touching the Android Handler. */
    private static final class RecordingScheduler implements DesktopHudController.UiScheduler {
        final List<Runnable> posted = new ArrayList<>();
        final List<Runnable> delayed = new ArrayList<>();
        final List<Runnable> removed = new ArrayList<>();

        @Override public void post(Runnable task) {
            posted.add(task);
        }

        @Override public void postDelayed(Runnable task, long delayMs) {
            delayed.add(task);
        }

        @Override public void removeCallbacks(Runnable task) {
            removed.add(task);
        }
    }

    private static final class FixedHost implements DesktopHudController.Host {
        boolean finishing;

        @Override public boolean isFinishing() {
            return finishing;
        }
    }

    @Test
    public void composeStatusSuffixKeepsControllerTextPlaneParity() {
        String suffix = DesktopHudController.composeStatusSuffix("实例未运行");
        assertEquals(
                "\nRFB 显示通路 · 实例未运行\n2D 软件渲染 · 帧流连接不代表 GPU 加速",
                suffix);
        assertFalse(suffix.contains("Unicode 输入未验证"));
        assertEquals(
                "\nRFB 显示通路 · 显示数据面不可用\n2D 软件渲染 · 帧流连接不代表 GPU 加速",
                DesktopHudController.composeStatusSuffix("显示数据面不可用"));
    }

    @Test
    public void runtimeContextUpdatesOverlayCapsuleAndEnforcesHonestGpuFlag() {
        RecordingScheduler scheduler = new RecordingScheduler();
        FixedHost host = new FixedHost();
        CapabilityMatrix umlMatrix = CapabilityMatrix.from(
                SessionCapabilities.builder(ExecutionStrategy.USER_MODE_KERNEL)
                        .terminal(true)
                        .bridge(true)
                        .display(SessionCapabilities.DisplayTransport.RFB)
                        .build());
        DesktopHudOverlay overlay = new DesktopHudOverlay(null, umlMatrix);
        overlay.setCollapsed(true);
        DesktopHudController controller = new DesktopHudController(
                host, () -> "已连接", scheduler, overlay, null, null);

        ExecutionStrategyPresentation.RuntimeIdentity identity =
                ExecutionStrategyPresentation.forStrategy(ExecutionStrategy.USER_MODE_KERNEL, "full-smp-arm64", umlMatrix);
        // Requesting gpuAccelerated=true on a 2D-only matrix must stay honestly 2D
        controller.setRuntimeContext(identity, "ZRLE", true);

        WaylandSurfaceController.HudBadgeInfo info = new WaylandSurfaceController.HudBadgeInfo(
                60, DisplayChannel.ConnectionState.CONNECTED, 1080, 2400, 1920, 1080, 10L, 0L, 1.0);
        assertEquals("UML · Wayland · ZRLE · 2D · 60 FPS", overlay.formatBadge(info));

        overlay.setCollapsed(false);
        assertEquals("UML · Wayland · ZRLE · 2D · 60 FPS | 1920x1080 @ 1.0x | CONNECTED",
                overlay.formatBadge(info));

        controller.setEncodingLabel("Raw");
        overlay.setCollapsed(true);
        assertEquals("UML · Wayland · Raw · 2D · 60 FPS", overlay.formatBadge(info));
    }

    @Test
    public void runtimeIdentityUsesTheResolvedProfileAndGraphicsLabel() {
        assertEquals("UML 独立内核（完整档 SMP） · 纯终端", DesktopHudController.formatRuntimeIdentity(
                ExecutionStrategyPresentation.forStrategy(ExecutionStrategy.USER_MODE_KERNEL,
                        "full-smp-arm64", CapabilityMatrix.userModeKernelBaseline())));
        assertEquals("运行引擎待确认", DesktopHudController.formatRuntimeIdentity(
                ExecutionStrategyPresentation.forInstance(null, null)));
    }

    @Test
    public void refreshIntervalStaysAt500MsUntilG10TightensIt() {
        assertEquals(500L, DesktopHudController.REFRESH_INTERVAL_MS);
    }

    @Test
    public void startSchedulesExactlyOnceAndStopRemovesPendingTick() {
        RecordingScheduler scheduler = new RecordingScheduler();
        FixedHost host = new FixedHost();
        DesktopHudController controller = new DesktopHudController(
                host, () -> "实例未运行", scheduler, null, null, null);

        controller.start();
        controller.start(); // second start is a no-op while the loop is live
        assertEquals(1, scheduler.posted.size());
        Runnable updater = scheduler.posted.get(0);

        controller.stop();
        assertEquals(1, scheduler.removed.size());
        assertSame(updater, scheduler.removed.get(0));

        controller.start();
        assertEquals(2, scheduler.posted.size());
    }

    @Test
    public void updaterTickWithoutSurfaceDoesNotReschedule() {
        RecordingScheduler scheduler = new RecordingScheduler();
        FixedHost host = new FixedHost();
        DesktopHudController controller = new DesktopHudController(
                host, () -> "实例未运行", scheduler, null, null, null);
        controller.start();

        // Surface not wired yet: the tick exits without re-arming the 500 ms delay.
        scheduler.posted.get(0).run();
        assertTrue(scheduler.delayed.isEmpty());
        assertFalse(host.finishing);
    }

    @Test
    public void stopPreventsAnyFurtherTickWork() {
        RecordingScheduler scheduler = new RecordingScheduler();
        FixedHost host = new FixedHost();
        DesktopHudController controller = new DesktopHudController(
                host, () -> "实例未运行", scheduler, null, null, null);
        controller.start();
        controller.stop();
        // A tick that raced past stop must be inert (isHudUpdating already false).
        scheduler.posted.get(0).run();
        assertTrue(scheduler.delayed.isEmpty());
    }

    @Test
    public void runtimeContextWithUmlGpuVerdictUpdatesOverlayAndTextPlaneHonestly() {
        RecordingScheduler scheduler = new RecordingScheduler();
        FixedHost host = new FixedHost();
        CapabilityMatrix umlMatrix = CapabilityMatrix.from(
                SessionCapabilities.builder(ExecutionStrategy.USER_MODE_KERNEL)
                        .terminal(true)
                        .bridge(true)
                        .display(SessionCapabilities.DisplayTransport.RFB)
                        .build());
        DesktopHudOverlay overlay = new DesktopHudOverlay(null, umlMatrix);
        overlay.setCollapsed(true);
        DesktopHudController controller = new DesktopHudController(
                host, () -> "已连接", scheduler, overlay, null, null);
        WaylandSurfaceController.HudBadgeInfo info = new WaylandSurfaceController.HudBadgeInfo(
                60, DisplayChannel.ConnectionState.CONNECTED, 1080, 2400, 1920, 1080, 10L, 0L, 1.0);

        UmlGpuCapabilityEvaluator.Assessment preLaunch = UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                true, true, true, "vulkan-zink", true, "Adreno Vulkan 1.3");
        UmlGpuCapabilityEvaluator.RuntimeVerdict activeVerdict = UmlGpuCapabilityEvaluator.evaluateRuntime(
                preLaunch, true,
                new UmlGpuRuntimeReceipt("vulkan-zink", "4.5", "1.3.275", true, "", true, true));
        ExecutionStrategyPresentation.RuntimeIdentity activeIdentity =
                ExecutionStrategyPresentation.forStrategy(
                        ExecutionStrategy.USER_MODE_KERNEL, "full-smp-arm64", umlMatrix, activeVerdict);

        controller.setRuntimeContext(activeIdentity, "ZRLE", false, activeVerdict);
        assertEquals("UML · Wayland · ZRLE · Vulkan/Zink · 60 FPS", overlay.formatBadge(info));
        assertTrue(controller.statusSuffixForCurrentContext("已连接")
                .contains("GPU 硬件加速 (Vulkan/Zink) · GL 4.5 / Vulkan 1.3.275"));

        // Changing encoding label preserves the live UML GPU verdict.
        controller.setEncodingLabel("Raw");
        assertEquals("UML · Wayland · Raw · Vulkan/Zink · 60 FPS", overlay.formatBadge(info));

        // Transitioning to software fallback (forged lavapipe) drops GPU claims everywhere.
        UmlGpuCapabilityEvaluator.RuntimeVerdict lavapipeVerdict = UmlGpuCapabilityEvaluator.evaluateRuntime(
                preLaunch, true,
                new UmlGpuRuntimeReceipt("lavapipe", "4.5", "1.3.0", true, "NONE", true, true));
        controller.setRuntimeContext(activeIdentity, "ZRLE", true, lavapipeVerdict);
        assertEquals("UML · Wayland · ZRLE · 2D (llvmpipe) · 60 FPS", overlay.formatBadge(info));
        String fallbackSuffix = controller.statusSuffixForCurrentContext("已连接");
        assertTrue(fallbackSuffix.contains("2D 回退 (llvmpipe)"));
        assertFalse(fallbackSuffix.contains("GPU 硬件加速"));

        // Transitioning to DISABLED shows honest 2D fallback with localized user-disabled copy.
        UmlGpuCapabilityEvaluator.RuntimeVerdict disabledVerdict = UmlGpuCapabilityEvaluator.evaluateRuntime(
                preLaunch, false, null);
        controller.setRuntimeContext(activeIdentity, "ZRLE", false, disabledVerdict);
        assertEquals("UML · Wayland · ZRLE · 2D (llvmpipe) · 60 FPS", overlay.formatBadge(info));
        String disabledSuffix = controller.statusSuffixForCurrentContext("已连接");
        assertTrue(disabledSuffix.contains("2D 回退 (llvmpipe)"));
        assertTrue(disabledSuffix.contains("已手动关闭加速"));
        assertFalse(disabledSuffix.contains("GPU 硬件加速"));
    }

    @Test
    public void encodingLabelSupplierSyncsShmToZrleFallbackOnTick() {
        RecordingScheduler scheduler = new RecordingScheduler();
        FixedHost host = new FixedHost();
        CapabilityMatrix umlMatrix = CapabilityMatrix.from(
                SessionCapabilities.builder(ExecutionStrategy.USER_MODE_KERNEL)
                        .terminal(true)
                        .bridge(true)
                        .display(SessionCapabilities.DisplayTransport.RFB)
                        .build());
        DesktopHudOverlay overlay = new DesktopHudOverlay(null, umlMatrix);
        overlay.setCollapsed(true);
        java.util.concurrent.atomic.AtomicReference<String> transport =
                new java.util.concurrent.atomic.AtomicReference<>("SHM");
        DesktopHudController controller = new DesktopHudController(
                host, () -> "display-shm-active", scheduler, overlay, null, null);
        controller.setEncodingLabelSupplier(transport::get);
        ExecutionStrategyPresentation.RuntimeIdentity identity =
                ExecutionStrategyPresentation.forStrategy(
                        ExecutionStrategy.USER_MODE_KERNEL, "full-smp-arm64", umlMatrix);
        controller.setRuntimeContext(identity, "SHM", false);

        WaylandSurfaceController.HudBadgeInfo info = new WaylandSurfaceController.HudBadgeInfo(
                60, DisplayChannel.ConnectionState.CONNECTED, 1080, 2400, 1920, 1080, 10L, 0L, 1.0);
        assertFalse("Steady SHM tick should not mark encoding changed",
                controller.syncEncodingLabelIfNeeded());
        assertEquals("UML · Wayland · SHM · 2D · 60 FPS", overlay.formatBadge(info));

        transport.set("ZRLE");
        assertTrue("Fallback to ZRLE must refresh live encoding label",
                controller.syncEncodingLabelIfNeeded());
        assertEquals("UML · Wayland · ZRLE · 2D · 60 FPS", overlay.formatBadge(info));
        assertFalse("Second steady ZRLE tick should be a no-op",
                controller.syncEncodingLabelIfNeeded());
    }
}
