package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import java.util.Locale;

/**
 * Pure JVM formatter decoupling Wayland HUD metrics (FPS, resolution, scale,
 * connection state, and virtualization strategy badge) from Android views.
 *
 * <p>Conforms to ADR-0017 and Ticket 43.
 */
public final class DesktopHudFormatter {

    private DesktopHudFormatter() {}

    enum Recovery { CONNECTING, LIVE, FALLBACK, RECONNECTING, STALE, DISCONNECTED }

    /** Missing durations are -1. A static desktop without accepted input never becomes stale. */
    static Recovery project(DisplayChannel.ConnectionState channel, boolean confirmed, boolean seen,
            long reconnectMs, long unansweredMs, boolean fallback, boolean failed) {
        if (failed) return Recovery.DISCONNECTED;
        if (reconnectMs >= 0) return reconnectMs < 15_000L ? Recovery.RECONNECTING : Recovery.DISCONNECTED;
        if (channel == DisplayChannel.ConnectionState.ERROR) return Recovery.DISCONNECTED;
        if (channel == DisplayChannel.ConnectionState.DISCONNECTED && seen) return Recovery.DISCONNECTED;
        if (channel != DisplayChannel.ConnectionState.CONNECTED || !confirmed) return Recovery.CONNECTING;
        if (unansweredMs >= 3_000L) return Recovery.STALE;
        return fallback ? Recovery.FALLBACK : Recovery.LIVE;
    }

    /**
     * Immutable unified runtime badge context (engine · protocol · encoding · renderer).
     * Renderer label is strictly {@code 2D} unless GPU acceleration is genuinely verified.
     */
    public static final class RuntimeContext {
        private final String engineLabel;
        private final String displayProtocol;
        private final String encodingLabel;
        private final boolean gpuAccelerated;
        private final UmlGpuCapabilityEvaluator.RuntimeVerdict umlGpuVerdict;

        public RuntimeContext(
                String engineLabel,
                String displayProtocol,
                String encodingLabel,
                boolean gpuAccelerated) {
            this(engineLabel, displayProtocol, encodingLabel, gpuAccelerated, null);
        }

        public RuntimeContext(
                String engineLabel,
                String displayProtocol,
                String encodingLabel,
                boolean gpuAccelerated,
                UmlGpuCapabilityEvaluator.RuntimeVerdict umlGpuVerdict) {
            this.engineLabel = (engineLabel == null || engineLabel.trim().isEmpty())
                    ? "未知引擎" : engineLabel.trim();
            this.displayProtocol = (displayProtocol == null || displayProtocol.trim().isEmpty())
                    ? "Wayland" : displayProtocol.trim();
            this.encodingLabel = (encodingLabel == null || encodingLabel.trim().isEmpty())
                    ? "—" : encodingLabel.trim();
            this.umlGpuVerdict = umlGpuVerdict;
            if (umlGpuVerdict != null) {
                this.gpuAccelerated = gpuAccelerated
                        && umlGpuVerdict.state() == UmlGpuCapabilityEvaluator.RuntimeState.ACTIVE
                        && umlGpuVerdict.hardwareAccelerated()
                        && umlGpuVerdict.tier().isHardwareAccelerated()
                        && !UmlGpuCapabilityEvaluator.isSoftwareRendererToken(umlGpuVerdict.renderer());
            } else {
                this.gpuAccelerated = gpuAccelerated;
            }
        }

        public String engineLabel() {
            return engineLabel;
        }

        public String displayProtocol() {
            return displayProtocol;
        }

        public String encodingLabel() {
            return encodingLabel;
        }

        String controlTransportLabel() {
            // This preference is observable; the wire encoding of each RFB rectangle is not.
            return "ZRLE".equals(encodingLabel) ? "RFB（ZRLE 优先）" : encodingLabel;
        }

        String controlRendererLabel() {
            if (umlGpuVerdict != null && gpuAccelerated) return rendererLabel();
            if (umlGpuVerdict != null && (umlGpuVerdict.state() == UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK
                    || umlGpuVerdict.state() == UmlGpuCapabilityEvaluator.RuntimeState.DISABLED)) return "2D 软件回退";
            return gpuAccelerated ? "GPU 能力已声明，运行未核实" : "2D（硬件未验证）";
        }

        public boolean gpuAccelerated() {
            return gpuAccelerated;
        }

        public UmlGpuCapabilityEvaluator.RuntimeVerdict umlGpuVerdict() {
            return umlGpuVerdict;
        }

        public String rendererLabel() {
            if (umlGpuVerdict != null) {
                if (gpuAccelerated
                        && umlGpuVerdict.hardwareAccelerated()
                        && !UmlGpuCapabilityEvaluator.isSoftwareRendererToken(umlGpuVerdict.renderer())) {
                    return umlGpuVerdict.tier() == UmlGpuCapabilityEvaluator.Tier.BASIC_3D
                            ? "Vulkan/Zink 基础 3D"
                            : "Vulkan/Zink";
                }
                if (umlGpuVerdict.state() == UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK
                        || umlGpuVerdict.state() == UmlGpuCapabilityEvaluator.RuntimeState.DISABLED) {
                    return "2D (llvmpipe)";
                }
                return "2D";
            }
            return gpuAccelerated ? "GPU" : "2D";
        }

        public RuntimeContext withEncodingLabel(String newEncodingLabel) {
            return new RuntimeContext(
                    engineLabel, displayProtocol, newEncodingLabel, gpuAccelerated, umlGpuVerdict);
        }
    }

    /** Short unified engine token ({@code UML} / {@code QEMU} / {@code AVF}). */
    public static String shortEngineLabel(
            ExecutionStrategyPresentation.RuntimeIdentity identity,
            FullLinuxContract.CapabilityMatrix matrix) {
        FullLinuxContract.ExecutionStrategy strategy = (identity != null && identity.getStrategy() != null)
                ? identity.getStrategy()
                : (matrix != null ? matrix.executionStrategy() : null);
        if (strategy == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL) {
            return "UML";
        }
        if (strategy == FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION) {
            return "QEMU";
        }
        if (strategy == FullLinuxContract.ExecutionStrategy.HARDWARE_VIRTUALIZATION) {
            return "AVF";
        }
        if (identity != null && identity.getCompactLabel() != null && !identity.getCompactLabel().trim().isEmpty()) {
            return identity.getCompactLabel().trim();
        }
        return "未知引擎";
    }

    /**
     * Resolves a unified {@link RuntimeContext}, strictly preventing false GPU disclosure:
     * {@code GPU} is reported only when the capability matrix genuinely declares GPU acceleration.
     */
    public static RuntimeContext resolveRuntimeContext(
            ExecutionStrategyPresentation.RuntimeIdentity identity,
            FullLinuxContract.CapabilityMatrix matrix,
            String encodingLabel,
            boolean requestedGpuAccelerated) {
        return resolveRuntimeContext(identity, matrix, encodingLabel, requestedGpuAccelerated, null);
    }

    /**
     * Resolves a unified {@link RuntimeContext} with optional W04-08 UML GPU runtime verdict.
     *
     * <p>For UML ({@code USER_MODE_KERNEL}) with a live {@code umlGpuVerdict}, GPU acceleration is
     * reported only when the verdict is verified {@code ACTIVE} on a non-CPU hardware tier; any
     * software renderer ({@code lavapipe}/{@code llvmpipe}/{@code pixman}) or {@code DISABLED}
     * state fails closed to {@code 2D (llvmpipe)}. Non-UML strategies (QEMU/AVF) stay strictly
     * gated on {@link FullLinuxContract.CapabilityMatrix#supportsGpuAcceleration()}.
     */
    public static RuntimeContext resolveRuntimeContext(
            ExecutionStrategyPresentation.RuntimeIdentity identity,
            FullLinuxContract.CapabilityMatrix matrix,
            String encodingLabel,
            boolean requestedGpuAccelerated,
            UmlGpuCapabilityEvaluator.RuntimeVerdict umlGpuVerdict) {
        FullLinuxContract.ExecutionStrategy strategy =
                (identity != null && identity.getStrategy() != null)
                        ? identity.getStrategy()
                        : (matrix != null ? matrix.executionStrategy() : null);
        if (strategy == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL
                && umlGpuVerdict != null) {
            boolean honestUmlGpu =
                    umlGpuVerdict.state() == UmlGpuCapabilityEvaluator.RuntimeState.ACTIVE
                            && umlGpuVerdict.hardwareAccelerated()
                            && umlGpuVerdict.tier().isHardwareAccelerated()
                            && !UmlGpuCapabilityEvaluator.isSoftwareRendererToken(
                                    umlGpuVerdict.renderer());
            return new RuntimeContext(
                    shortEngineLabel(identity, matrix),
                    "Wayland",
                    encodingLabel,
                    honestUmlGpu,
                    umlGpuVerdict);
        }
        boolean honestGpu;
        if (matrix != null) {
            honestGpu = requestedGpuAccelerated && matrix.supportsGpuAcceleration();
        } else {
            honestGpu = requestedGpuAccelerated
                    && identity != null
                    && isVerifiedGpuGraphicsLabel(identity.getGraphicsLabel());
        }
        return new RuntimeContext(
                shortEngineLabel(identity, matrix), "Wayland", encodingLabel, honestGpu, null);
    }

    private static boolean isVerifiedGpuGraphicsLabel(String graphicsLabel) {
        if (graphicsLabel == null || graphicsLabel.trim().isEmpty()) {
            return false;
        }
        String trimmed = graphicsLabel.trim();
        return "GPU 硬件加速".equals(trimmed)
                || UmlGpuCapabilityEvaluator.BADGE_VULKAN_ZINK.equals(trimmed)
                || UmlGpuCapabilityEvaluator.BADGE_BASIC_3D.equals(trimmed);
    }

    /** Formats collapsed unified runtime capsule (e.g. {@code UML · Wayland · ZRLE · 2D · 60 FPS}). */
    public static String formatUnifiedCollapsed(
            WaylandSurfaceController.HudBadgeInfo info,
            RuntimeContext context) {
        RuntimeContext safe = context != null
                ? context
                : new RuntimeContext("未知引擎", "Wayland", "—", false);
        int fps = info != null ? info.fps() : 0;
        return String.format(
                Locale.ROOT,
                "%s · %s · %s · %s · %s",
                safe.engineLabel(),
                safe.displayProtocol(),
                info != null && info.connectionState() == DisplayChannel.ConnectionState.CONNECTED
                        ? safe.encodingLabel() : "—",
                safe.rendererLabel(),
                formatFps(fps));
    }

    /** Formats expanded unified runtime capsule adding resolution/scale and connection state. */
    public static String formatUnifiedExpanded(
            WaylandSurfaceController.HudBadgeInfo info,
            RuntimeContext context) {
        String head = formatUnifiedCollapsed(info, context);
        if (info == null) {
            return String.format(
                    Locale.ROOT,
                    "%s | %s | %s",
                    head,
                    formatResolution(0, 0, 1.0),
                    formatConnectionState(DisplayChannel.ConnectionState.DISCONNECTED));
        }
        int w = info.contentWidth() > 0 ? info.contentWidth() : info.viewportWidth();
        int h = info.contentHeight() > 0 ? info.contentHeight() : info.viewportHeight();
        double scale = info.scale() > 0.0 ? info.scale() : 1.0;
        return String.format(
                Locale.ROOT,
                "%s | %s | %s",
                head,
                formatResolution(w, h, scale),
                formatConnectionState(info.connectionState()));
    }

    /**
     * Formats frame rate into human-readable FPS string. Clamps non-positive values to 0 FPS.
     */
    public static String formatFps(int fps) {
        int safeFps = Math.max(0, fps);
        return safeFps + " FPS";
    }

    /**
     * Formats resolution and scaling factor (e.g. {@code 1920x1080 @ 1.0x}).
     */
    public static String formatResolution(int width, int height, double scale) {
        int safeW = Math.max(0, width);
        int safeH = Math.max(0, height);
        double safeScale = scale > 0.0 ? scale : 1.0;
        return String.format(Locale.ROOT, "%dx%d @ %.1fx", safeW, safeH, safeScale);
    }

    /**
     * Formats connection lifecycle state into display badge text.
     */
    public static String formatConnectionState(DisplayChannel.ConnectionState state) {
        if (state == null) {
            return DisplayChannel.ConnectionState.DISCONNECTED.name();
        }
        return state.name();
    }

    /**
     * Formats graphics strategy badge from the strategy-neutral capability matrix.
     */
    public static String formatBadge(FullLinuxContract.CapabilityMatrix matrix) {
        if (matrix == null) {
            return "未知通道";
        }
        return matrix.graphicsBadge();
    }

    /**
     * Formats a raw badge string with fallback defense.
     */
    public static String formatBadge(String badge) {
        if (badge == null || badge.trim().isEmpty()) {
            return "未知通道";
        }
        return badge.trim();
    }

    /**
     * Formats expanded HUD badge text with full metrics.
     */
    public static String formatExpanded(
            int fps,
            int width,
            int height,
            double scale,
            DisplayChannel.ConnectionState state,
            String graphicsBadge) {
        return String.format(
                Locale.ROOT,
                "%s | %s | %s | %s",
                formatFps(fps),
                formatResolution(width, height, scale),
                formatConnectionState(state),
                formatBadge(graphicsBadge));
    }

    /**
     * Formats expanded HUD text directly from controller badge info snapshot and capability matrix.
     */
    public static String formatExpanded(
            WaylandSurfaceController.HudBadgeInfo info,
            FullLinuxContract.CapabilityMatrix matrix) {
        if (info == null) {
            return formatExpanded(0, 0, 0, 1.0, DisplayChannel.ConnectionState.DISCONNECTED, formatBadge(matrix));
        }
        int w = info.contentWidth() > 0 ? info.contentWidth() : info.viewportWidth();
        int h = info.contentHeight() > 0 ? info.contentHeight() : info.viewportHeight();
        double scale = info.scale() > 0.0 ? info.scale() : 1.0;
        return formatExpanded(info.fps(), w, h, scale, info.connectionState(), formatBadge(matrix));
    }

    /**
     * Formats compact/collapsed HUD badge text to minimize screen obstruction.
     */
    public static String formatCollapsed(int fps, DisplayChannel.ConnectionState state) {
        return String.format(
                Locale.ROOT,
                "%s | %s",
                formatFps(fps),
                formatConnectionState(state));
    }

    /**
     * Formats collapsed HUD text directly from controller badge info snapshot.
     */
    public static String formatCollapsed(WaylandSurfaceController.HudBadgeInfo info) {
        if (info == null) {
            return formatCollapsed(0, DisplayChannel.ConnectionState.DISCONNECTED);
        }
        return formatCollapsed(info.fps(), info.connectionState());
    }
}
