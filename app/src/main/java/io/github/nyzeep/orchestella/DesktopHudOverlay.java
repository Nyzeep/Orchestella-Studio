package io.github.nyzeep.orchestella;

import android.view.View;
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract;

/**
 * Controller for the in-desktop HUD floating badge overlay.
 *
 * <p>Supports clicking to toggle between expanded metrics mode and collapsed minimal mode
 * to avoid obstructing Linux desktop window controls. G-10: the badge line is formatted
 * here ({@link #formatBadge}) and applied by the controller's diff-gated text plane.
 */
public class DesktopHudOverlay {

    private final View containerView;
    private final FullLinuxContract.CapabilityMatrix capabilityMatrix;
    private DesktopHudFormatter.RuntimeContext runtimeContext;
    private boolean collapsed = false;

    public DesktopHudOverlay(
            View containerView,
            FullLinuxContract.CapabilityMatrix capabilityMatrix) {
        this.containerView = containerView;
        this.capabilityMatrix = capabilityMatrix;
        if (capabilityMatrix != null) {
            this.runtimeContext = DesktopHudFormatter.resolveRuntimeContext(
                    null, capabilityMatrix, "Raw", capabilityMatrix.supportsGpuAcceleration());
        }

        if (this.containerView != null) {
            this.containerView.setOnClickListener(v -> toggleCollapsed());
        }
    }

    /**
     * Updates the unified runtime context; GPU flag is strictly gated by the capability matrix.
     */
    public DesktopHudFormatter.RuntimeContext setRuntimeContext(
            ExecutionStrategyPresentation.RuntimeIdentity identity,
            String encodingLabel,
            boolean gpuAccelerated) {
        return setRuntimeContext(identity, encodingLabel, gpuAccelerated, null);
    }

    /**
     * Updates the unified runtime context with an optional W04-08 UML GPU runtime verdict.
     */
    public DesktopHudFormatter.RuntimeContext setRuntimeContext(
            ExecutionStrategyPresentation.RuntimeIdentity identity,
            String encodingLabel,
            boolean gpuAccelerated,
            UmlGpuCapabilityEvaluator.RuntimeVerdict umlGpuVerdict) {
        this.runtimeContext = DesktopHudFormatter.resolveRuntimeContext(
                identity, capabilityMatrix, encodingLabel, gpuAccelerated, umlGpuVerdict);
        return this.runtimeContext;
    }

    /** Updates only the negotiated RFB encoding label (e.g. {@code ZRLE} / {@code Raw}). */
    public DesktopHudFormatter.RuntimeContext setEncodingLabel(String encodingLabel) {
        if (this.runtimeContext == null) {
            this.runtimeContext = DesktopHudFormatter.resolveRuntimeContext(
                    null, capabilityMatrix, encodingLabel,
                    capabilityMatrix != null && capabilityMatrix.supportsGpuAcceleration());
        } else {
            this.runtimeContext = this.runtimeContext.withEncodingLabel(encodingLabel);
        }
        return this.runtimeContext;
    }

    public DesktopHudFormatter.RuntimeContext getRuntimeContext() {
        return runtimeContext;
    }

    public boolean isCollapsed() {
        return collapsed;
    }

    /** Collapse state only; the render follows on the next 500 ms tick (G-10 text plane). */
    public void setCollapsed(boolean collapsed) {
        this.collapsed = collapsed;
    }

    public void toggleCollapsed() {
        this.collapsed = !this.collapsed;
    }

    /**
     * Formats the badge line for the current collapse state without touching any view.
     * G-10: the controller composes badge + cached status suffix and applies one
     * diff-gated setText, so the overlay is a pure formatter plus collapse-state holder.
     */
    public String formatBadge(WaylandSurfaceController.HudBadgeInfo info) {
        if (runtimeContext != null) {
            return collapsed
                    ? DesktopHudFormatter.formatUnifiedCollapsed(info, runtimeContext)
                    : DesktopHudFormatter.formatUnifiedExpanded(info, runtimeContext);
        }
        return collapsed
                ? DesktopHudFormatter.formatCollapsed(info)
                : DesktopHudFormatter.formatExpanded(info, capabilityMatrix);
    }
}
