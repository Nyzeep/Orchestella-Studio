package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuRuntimeReceipt;
import org.junit.Test;

/**
 * G-10：HUD 文本面 diff/节流纯逻辑。500ms 节拍语义不变；不变段预组装缓存 + 变化才
 * setText 的 diff 门控由控制器套用。W1-03 将通路文案更正为 RFB CPU 拷贝呈现通路。
 */
public final class DesktopHudTextPlaneTest {

    private static final String BADGE = "60 FPS | 1920x1080 @ 1.0x | CONNECTED";

    @Test
    public void composeStatusSuffixIsByteIdenticalToControllerContract() {
        String suffix = DesktopHudTextPlane.composeStatusSuffix("实例未运行");
        assertEquals(
                "\nRFB 显示通路 · 实例未运行\n2D 软件渲染 · 帧流连接不代表 GPU 加速",
                suffix);
        assertFalse("Obsolete Unicode disclaimer must be removed", suffix.contains("Unicode 输入未验证"));
        assertTrue(suffix.contains("2D 软件渲染"));
        assertEquals(DesktopHudController.composeStatusSuffix("实例未运行"), suffix);
        assertEquals(DesktopHudController.composeStatusSuffix("显示数据面不可用"),
                DesktopHudTextPlane.composeStatusSuffix("显示数据面不可用"));
    }

    @Test
    public void composeStatusSuffixDistinguishes2DAndGpuHonestly() {
        String gpuSuffix = DesktopHudTextPlane.composeStatusSuffix("已连接", true);
        assertEquals("\nRFB 显示通路 · 已连接\nGPU 硬件加速", gpuSuffix);
        assertEquals(DesktopHudController.composeStatusSuffix("已连接", true), gpuSuffix);

        DesktopHudTextPlane plane = new DesktopHudTextPlane();
        String first = plane.composeTickText(BADGE, "已连接");
        assertTrue(first.contains("2D 软件渲染"));
        plane.setGpuAccelerated(true);
        String second = plane.composeTickText(BADGE, "已连接");
        assertTrue(second.contains("GPU 硬件加速"));
    }

    @Test
    public void firstTickAppliesFullBadgePlusSuffixText() {
        DesktopHudTextPlane plane = new DesktopHudTextPlane();
        String applied = plane.composeTickText(BADGE, "实例未运行");
        assertEquals(BADGE + DesktopHudController.composeStatusSuffix("实例未运行"), applied);
    }

    @Test
    public void unchangedTickReturnsNullSoControllerSkipsSetText() {
        DesktopHudTextPlane plane = new DesktopHudTextPlane();
        plane.composeTickText(BADGE, "实例未运行");
        assertNull(plane.composeTickText(BADGE, "实例未运行"));
        assertNull(plane.composeTickText(BADGE, "实例未运行"));
    }

    @Test
    public void badgeChangeReappliesTextWhileSuffixStaysCached() {
        DesktopHudTextPlane plane = new DesktopHudTextPlane();
        plane.composeTickText(BADGE, "实例未运行");
        String next = plane.composeTickText("61 FPS | 1920x1080 @ 1.0x | CONNECTED", "实例未运行");
        assertEquals("61 FPS | 1920x1080 @ 1.0x | CONNECTED"
                + DesktopHudController.composeStatusSuffix("实例未运行"), next);
    }

    @Test
    public void statusChangeRecomposesSuffixAndReappliesText() {
        DesktopHudTextPlane plane = new DesktopHudTextPlane();
        plane.composeTickText(BADGE, "实例未运行");
        String next = plane.composeTickText(BADGE, "显示数据面不可用");
        assertEquals(BADGE + DesktopHudController.composeStatusSuffix("显示数据面不可用"), next);
    }

    @Test
    public void statusSuffixCacheReusesInstanceWhileStatusUnchanged() {
        DesktopHudTextPlane plane = new DesktopHudTextPlane();
        String first = plane.statusSuffixFor("实例未运行");
        // Steady state: unchanged status reuses the composed suffix instance (no rebuild).
        assertSame(first, plane.statusSuffixFor("实例未运行"));
        String other = plane.statusSuffixFor("显示数据面不可用");
        assertEquals(DesktopHudController.composeStatusSuffix("显示数据面不可用"), other);
        assertSame(other, plane.statusSuffixFor("显示数据面不可用"));
    }

    @Test
    public void invalidateForcesReapplyAfterOutOfBandOverwrite() {
        DesktopHudTextPlane plane = new DesktopHudTextPlane();
        plane.composeTickText(BADGE, "实例未运行");
        // showNegotiationFailure replaced the view copy outright; the next tick must
        // re-apply badge+suffix even though it matches the cached value.
        plane.invalidate();
        assertEquals(BADGE + DesktopHudController.composeStatusSuffix("实例未运行"),
                plane.composeTickText(BADGE, "实例未运行"));
    }

    @Test
    public void nullBadgeComposesSuffixOnlyLine() {
        DesktopHudTextPlane plane = new DesktopHudTextPlane();
        assertEquals(DesktopHudController.composeStatusSuffix("实例未运行"),
                plane.composeTickText(null, "实例未运行"));
    }

    @Test
    public void umlGpuVerdictProjectsActiveVersionsAndHonestFallbackReasons() {
        UmlGpuCapabilityEvaluator.Assessment preLaunch = UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                true, true, true, "vulkan-zink", true, "Adreno Vulkan 1.3");
        UmlGpuCapabilityEvaluator.RuntimeVerdict activeVerdict = UmlGpuCapabilityEvaluator.evaluateRuntime(
                preLaunch, true,
                new UmlGpuRuntimeReceipt("vulkan-zink", "4.5", "1.3.275", true, "", true, true));
        UmlGpuCapabilityEvaluator.RuntimeVerdict lavapipeVerdict = UmlGpuCapabilityEvaluator.evaluateRuntime(
                preLaunch, true,
                new UmlGpuRuntimeReceipt("lavapipe", "4.5", "1.3.0", true, "NONE", true, true));
        UmlGpuCapabilityEvaluator.RuntimeVerdict disabledVerdict = UmlGpuCapabilityEvaluator.evaluateRuntime(
                preLaunch, false, null);

        String activeSuffix = DesktopHudTextPlane.composeStatusSuffix("已连接", true, activeVerdict);
        assertEquals(
                "\nRFB 显示通路 · 已连接\nGPU 硬件加速 (Vulkan/Zink) · GL 4.5 / Vulkan 1.3.275",
                activeSuffix);

        String fallbackSuffix = DesktopHudTextPlane.composeStatusSuffix("已连接", false, lavapipeVerdict);
        assertTrue(fallbackSuffix.contains("2D 回退 (llvmpipe)"));
        assertTrue(fallbackSuffix.contains("已拒绝 CPU 软渲染"));
        assertFalse(fallbackSuffix.contains("GPU 硬件加速"));
        assertFalse("Internal reason tokens must not leak into user HUD",
                fallbackSuffix.toLowerCase(java.util.Locale.ROOT).contains("backend"));

        String disabledSuffix = DesktopHudTextPlane.composeStatusSuffix("已连接", false, disabledVerdict);
        assertTrue(disabledSuffix.contains("2D 回退 (llvmpipe)"));
        assertTrue(disabledSuffix.contains("已手动关闭加速"));
        assertFalse(disabledSuffix.contains("GPU 硬件加速"));

        UmlGpuCapabilityEvaluator.Assessment missingComponent = UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                true, true, false, "", false, "未打包");
        UmlGpuCapabilityEvaluator.RuntimeVerdict missingVerdict = UmlGpuCapabilityEvaluator.evaluateRuntime(
                missingComponent, true, null);
        String missingSuffix = DesktopHudTextPlane.composeStatusSuffix("已连接", false, missingVerdict);
        assertTrue(missingSuffix.contains("2D 回退 (llvmpipe)"));
        assertTrue(missingSuffix.contains("未内置图形加速组件"));
        assertFalse("Must not expose implementation term BACKEND in user copy",
                missingSuffix.toUpperCase(java.util.Locale.ROOT).contains("BACKEND"));

        DesktopHudTextPlane plane = new DesktopHudTextPlane();
        plane.setUmlGpuVerdict(activeVerdict);
        String tick1 = plane.composeTickText(BADGE, "已连接");
        assertTrue(tick1.contains("GPU 硬件加速 (Vulkan/Zink) · GL 4.5 / Vulkan 1.3.275"));
        assertNull("unchanged tick with same verdict must be diff-gated",
                plane.composeTickText(BADGE, "已连接"));

        plane.setUmlGpuVerdict(lavapipeVerdict);
        String tick2 = plane.composeTickText(BADGE, "已连接");
        assertTrue(tick2.contains("2D 回退 (llvmpipe)"));
        assertFalse(tick2.contains("GPU 硬件加速"));
    }
}
