package io.github.nyzeep.orchestella;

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

    /** Honest 2D software-render disclosure (obsolete Unicode/touch disclaimers removed). */
    static final String SUFFIX_TAIL_2D = "\n2D 软件渲染 · 帧流连接不代表 GPU 加速";

    /** Honest GPU disclosure shown only when CapabilityMatrix genuinely supports GPU acceleration. */
    static final String SUFFIX_TAIL_GPU = "\nGPU 硬件加速";

    private boolean gpuAccelerated;
    private String cachedSuffixStatus;
    private boolean cachedSuffixGpu;
    private String cachedSuffix;
    private String lastAppliedText;

    /** The status suffix composed for honest 2D rendering by default. */
    public static String composeStatusSuffix(String displayStatus) {
        return composeStatusSuffix(displayStatus, false);
    }

    /** The status suffix composed with honest 2D vs GPU disclosure. */
    public static String composeStatusSuffix(String displayStatus, boolean gpuAccelerated) {
        return SUFFIX_HEAD + displayStatus + (gpuAccelerated ? SUFFIX_TAIL_GPU : SUFFIX_TAIL_2D);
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

    /**
     * The suffix for {@code displayStatus}. While the status and render mode are unchanged
     * (the per-tick steady state) the cached composition instance is reused, so no string is
     * rebuilt on the main thread.
     */
    public String statusSuffixFor(String displayStatus) {
        if (cachedSuffix != null
                && cachedSuffixGpu == gpuAccelerated
                && Objects.equals(cachedSuffixStatus, displayStatus)) {
            return cachedSuffix;
        }
        String composed = composeStatusSuffix(displayStatus, gpuAccelerated);
        cachedSuffixStatus = displayStatus;
        cachedSuffixGpu = gpuAccelerated;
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
