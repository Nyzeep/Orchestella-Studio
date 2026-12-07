package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator;
import java.util.Objects;

/**
 * HUD text-plane pure logic (G-10): the pre-G-10 500 ms tick did
 * {@code setText(badge) + append(statusSuffix)} every beat, rebuilding the suffix
 * string each time. This class pre-assembles the invariant suffix segments once,
 * caches the composed suffix while the status is unchanged, and gates the view
 * update on a full-text diff — the controller applies one {@code setText} only
 * when badge or status actually changed. The copy stays byte-identical
 * ({@link DesktopHudController#composeStatusSuffix} delegates here).
 */
public final class DesktopHudTextPlane {

    /** Status suffix invariant head for the RFB display data plane. */
    static final String SUFFIX_HEAD = "\nRFB 显示通路 · ";

    /** Honest status suffix head when streaming frames via UML dirty-rect SHM. */
    static final String SUFFIX_HEAD_SHM = "\nSHM 共享内存显示通路 · ";

    private static String suffixHeadFor(String displayStatus) {
        return displayStatus != null && displayStatus.startsWith("display-shm")
                ? SUFFIX_HEAD_SHM
                : SUFFIX_HEAD;
    }

    /** Honest 2D software-render disclosure (obsolete Unicode/touch disclaimers removed). */
    static final String SUFFIX_TAIL_2D = "\n2D 软件渲染 · 帧流连接不代表 GPU 加速";

    /** Honest GPU disclosure shown only when CapabilityMatrix genuinely supports GPU acceleration. */
    static final String SUFFIX_TAIL_GPU = "\nGPU 硬件加速";

    private boolean gpuAccelerated;
    private UmlGpuCapabilityEvaluator.RuntimeVerdict umlGpuVerdict;
    private String cachedSuffixStatus;
    private boolean cachedSuffixGpu;
    private UmlGpuCapabilityEvaluator.RuntimeVerdict cachedSuffixVerdict;
    private String cachedSuffix;
    private String lastAppliedText;

    /** The status suffix composed for honest 2D rendering by default. */
    public static String composeStatusSuffix(String displayStatus) {
        return composeStatusSuffix(displayStatus, false);
    }

    /** The status suffix composed with honest 2D vs GPU disclosure. */
    public static String composeStatusSuffix(String displayStatus, boolean gpuAccelerated) {
        return suffixHeadFor(displayStatus) + displayStatus + (gpuAccelerated ? SUFFIX_TAIL_GPU : SUFFIX_TAIL_2D);
    }

    /**
     * The status suffix composed with optional W04-08 UML GPU runtime verdict.
     *
     * <p>Honesty invariant: verified non-CPU Vulkan/Zink {@code ACTIVE} displays
     * {@code GPU 硬件加速 (Vulkan/Zink)} (with GL/Vulkan versions when present); {@code FALLBACK}
     * and {@code DISABLED} (including rejected {@code lavapipe}/{@code llvmpipe}) display
     * {@code 2D 回退 (llvmpipe)} (with fallback reason when present) and never claim GPU acceleration.
     */
    public static String composeStatusSuffix(
            String displayStatus,
            boolean gpuAccelerated,
            UmlGpuCapabilityEvaluator.RuntimeVerdict umlGpuVerdict) {
        if (umlGpuVerdict == null) {
            return composeStatusSuffix(displayStatus, gpuAccelerated);
        }
        if (umlGpuVerdict.state() == UmlGpuCapabilityEvaluator.RuntimeState.ACTIVE
                && umlGpuVerdict.hardwareAccelerated()
                && umlGpuVerdict.tier().isHardwareAccelerated()
                && !UmlGpuCapabilityEvaluator.isSoftwareRendererToken(umlGpuVerdict.renderer())) {
            StringBuilder tail = new StringBuilder("\n").append(umlGpuVerdict.statusBadgeText());
            String gl = umlGpuVerdict.glVersion();
            String vk = umlGpuVerdict.vkApiVersion();
            if (!gl.isEmpty() && !vk.isEmpty()) {
                tail.append(" · GL ").append(gl).append(" / Vulkan ").append(vk);
            } else if (!gl.isEmpty()) {
                tail.append(" · GL ").append(gl);
            } else if (!vk.isEmpty()) {
                tail.append(" · Vulkan ").append(vk);
            }
            return suffixHeadFor(displayStatus) + displayStatus + tail;
        }
        if (umlGpuVerdict.state() == UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK
                || umlGpuVerdict.state() == UmlGpuCapabilityEvaluator.RuntimeState.DISABLED) {
            StringBuilder tail =
                    new StringBuilder("\n").append(UmlGpuCapabilityEvaluator.BADGE_LLVMPIPE_FALLBACK);
            String localizedReason = localizeFallbackReason(umlGpuVerdict.fallbackReason());
            if (!localizedReason.isEmpty()) {
                tail.append(" · ").append(localizedReason);
            }
            return suffixHeadFor(displayStatus) + displayStatus + tail;
        }
        return suffixHeadFor(displayStatus) + displayStatus + SUFFIX_TAIL_2D;
    }

    /**
     * Maps internal fallback reason codes to user-facing localized copy without exposing
     * implementation-layer terms (e.g. {@code backend}/{@code engine}/{@code supervisor}).
     */
    static String localizeFallbackReason(String reason) {
        if (reason == null) {
            return "";
        }
        String trimmed = reason.trim();
        if (trimmed.isEmpty()
                || UmlGpuCapabilityEvaluator.FALLBACK_REASON_NONE.equalsIgnoreCase(trimmed)) {
            return "";
        }
        String normalized = trimmed.toUpperCase(java.util.Locale.ROOT);
        if (normalized.equals(UmlGpuCapabilityEvaluator.FALLBACK_REASON_USER_DISABLED)
                || normalized.equals("GPU-DISABLED")) {
            return "已手动关闭加速";
        }
        if (normalized.equals(UmlGpuCapabilityEvaluator.FALLBACK_REASON_QA_CHANNEL_REQUIRED)) {
            return "仅限隔离测试通道";
        }
        if (normalized.equals(UmlGpuCapabilityEvaluator.FALLBACK_REASON_FULL_PROFILE_REQUIRED)) {
            return "需要完整内核档位";
        }
        if (normalized.equals(UmlGpuCapabilityEvaluator.FALLBACK_REASON_BACKEND_NOT_BUNDLED)) {
            return "未内置图形加速组件";
        }
        if (normalized.equals(UmlGpuCapabilityEvaluator.FALLBACK_REASON_HOST_VULKAN_UNAVAILABLE)) {
            return "设备 Vulkan 不可用";
        }
        if (normalized.equals(UmlGpuCapabilityEvaluator.FALLBACK_REASON_CPU_SOFTWARE_RENDERER_REJECTED)
                || normalized.equals("CPU-VULKAN-REJECTED")) {
            return "已拒绝 CPU 软渲染";
        }
        if (normalized.startsWith("HOST_SUPERVISOR_")) {
            return "图形加速通道已回退";
        }
        if (normalized.equals("COMPOSITOR-INIT-FAILED")) {
            return "桌面合成器已回退";
        }
        if (normalized.equals(UmlGpuCapabilityEvaluator.FALLBACK_REASON_RUNTIME_FALLBACK)) {
            return "已回退至软件渲染";
        }
        if (normalized.equals("VULKAN-PROBE-FAILED")) {
            return "Vulkan 探测失败";
        }
        if (normalized.equals("NO-GPU-CHANNEL")) {
            return "未检测到 GPU 通道";
        }
        if (normalized.equals(UmlGpuCapabilityEvaluator.FALLBACK_REASON_PENDING_GUEST_PROBE)) {
            return "等待图形能力回执";
        }
        return "已回退至软件渲染";
    }

    /** Updates whether the current session genuinely uses GPU acceleration. */
    public void setGpuAccelerated(boolean gpuAccelerated) {
        if (this.gpuAccelerated != gpuAccelerated) {
            this.gpuAccelerated = gpuAccelerated;
            this.cachedSuffix = null;
            this.lastAppliedText = null;
        }
    }

    public boolean isGpuAccelerated() {
        return gpuAccelerated;
    }

    /** Updates the W04-08 UML GPU runtime verdict projected onto the HUD text plane. */
    public void setUmlGpuVerdict(UmlGpuCapabilityEvaluator.RuntimeVerdict umlGpuVerdict) {
        if (!Objects.equals(this.umlGpuVerdict, umlGpuVerdict)) {
            this.umlGpuVerdict = umlGpuVerdict;
            this.cachedSuffix = null;
            this.lastAppliedText = null;
        }
    }

    public UmlGpuCapabilityEvaluator.RuntimeVerdict umlGpuVerdict() {
        return umlGpuVerdict;
    }

    /**
     * The suffix for {@code displayStatus}. While the status and render mode are unchanged
     * (the per-tick steady state) the cached composition instance is reused, so no string is
     * rebuilt on the main thread.
     */
    public String statusSuffixFor(String displayStatus) {
        if (cachedSuffix != null
                && cachedSuffixGpu == gpuAccelerated
                && Objects.equals(cachedSuffixVerdict, umlGpuVerdict)
                && Objects.equals(cachedSuffixStatus, displayStatus)) {
            return cachedSuffix;
        }
        String composed = composeStatusSuffix(displayStatus, gpuAccelerated, umlGpuVerdict);
        cachedSuffixStatus = displayStatus;
        cachedSuffixGpu = gpuAccelerated;
        cachedSuffixVerdict = umlGpuVerdict;
        cachedSuffix = composed;
        return composed;
    }

    /**
     * Full HUD text for one 500 ms tick (badge line + status suffix). Returns
     * {@code null} when the text is unchanged — the caller skips {@code setText}.
     */
    public String composeTickText(String badgeText, String displayStatus) {
        String full = (badgeText != null ? badgeText : "") + statusSuffixFor(displayStatus);
        if (full.equals(lastAppliedText)) {
            return null;
        }
        lastAppliedText = full;
        return full;
    }

    /**
     * The view text was replaced out-of-band (negotiation failure line); the next
     * tick must re-apply the full text even if it matches the cached value.
     */
    public void invalidate() {
        lastAppliedText = null;
    }
}
