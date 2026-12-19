package io.github.nyzeep.orchestella;

import java.util.Objects;

/**
 * Deterministic 3-tier graphics presentation policy and runtime downgrade state machine.
 *
 * <p>Cascade order (SPEC §2.4):
 * <ol>
 *   <li><b>Tier 1 ({@link PresentationTier#HOST_COMPOSITE_ACTIVE})</b>: zero-readback AHardwareBuffer
 *       host compositing when {@code VKREM_FLAG_HOST_COMPOSITE} is negotiated, required EGL
 *       extensions are present, and {@code --composite-sock} is authenticated.</li>
 *   <li><b>Tier 2 ({@link PresentationTier#FALLBACK_SHM})</b>: zero-copy 3-slot SHM mailbox
 *       ({@code UmlShmDisplayChannel}) when {@code preferShm} is enabled and SHM is available.</li>
 *   <li><b>Tier 3 ({@link PresentationTier#FALLBACK_ZRLE})</b>: 60 FPS RFB ZRLE stream
 *       ({@code RfbDisplaySession}).</li>
 * </ol>
 *
 * <p>Runtime composite failures (socket disconnect, AHB allocation failure, {@code eglCreateImageKHR}
 * error) cleanly downgrade to Tier 2 or Tier 3 without terminating the guest VM session.
 */
public final class HostCompositePolicy {

    public enum PresentationTier {
        HOST_COMPOSITE_ACTIVE,
        FALLBACK_SHM,
        FALLBACK_ZRLE
    }

    public enum ReasonCode {
        HOST_COMPOSITE_ACTIVE,
        HOST_COMPOSITE_DISABLED,
        HOST_COMPOSITE_EGL_UNSUPPORTED,
        HOST_COMPOSITE_BACKEND_UNAVAILABLE,
        HOST_COMPOSITE_SOCKET_UNAUTHENTICATED,
        HOST_COMPOSITE_SOCKET_DISCONNECTED,
        HOST_COMPOSITE_AHB_ALLOC_FAILED,
        HOST_COMPOSITE_EGL_IMAGE_FAILED,
        SHM_ACTIVE,
        SHM_DISABLED,
        SHM_UNAVAILABLE,
        ZRLE_FALLBACK
    }

    public record SelectionInputs(
            boolean hostCompositeRequested,
            boolean eglExtensionsSupported,
            boolean hostGpuBackendRunning,
            boolean compositeSocketAuthenticated,
            boolean preferShm,
            boolean shmAvailable) {}

    public record Decision(
            PresentationTier tier,
            ReasonCode reasonCode,
            String diagnosticDetail) {
        public Decision {
            Objects.requireNonNull(tier, "tier");
            Objects.requireNonNull(reasonCode, "reasonCode");
            diagnosticDetail = diagnosticDetail != null ? diagnosticDetail : "";
        }
    }

    /** Thread-safe mutable diagnostic holder attached to a display session. */
    public static final class SessionState {
        private Decision current;
        private int downgradeCount;
        private ReasonCode lastFailureReason;

        public SessionState(Decision initial) {
            this.current = Objects.requireNonNull(initial, "initial");
        }

        public synchronized Decision current() {
            return current;
        }

        public synchronized int downgradeCount() {
            return downgradeCount;
        }

        public synchronized ReasonCode lastFailureReason() {
            return lastFailureReason;
        }

        public synchronized Decision update(Decision next) {
            this.current = Objects.requireNonNull(next, "next");
            return next;
        }

        public synchronized Decision downgrade(
                ReasonCode failureReason, boolean preferShm, boolean shmAvailable) {
            Objects.requireNonNull(failureReason, "failureReason");
            Decision next =
                    downgradeOnRuntimeFailure(current.tier(), failureReason, preferShm, shmAvailable);
            if (next.tier() != current.tier()) {
                downgradeCount++;
                lastFailureReason = failureReason;
                current = next;
            }
            return current;
        }
    }

    private HostCompositePolicy() {}

    public static Decision selectInitialTier(SelectionInputs inputs) {
        Objects.requireNonNull(inputs, "inputs");
        if (inputs.hostCompositeRequested()) {
            if (!inputs.eglExtensionsSupported()) {
                return fallbackAfterCompositeRejection(
                        ReasonCode.HOST_COMPOSITE_EGL_UNSUPPORTED,
                        "Host EGL AHardwareBuffer extensions unavailable",
                        inputs.preferShm(),
                        inputs.shmAvailable());
            }
            if (!inputs.hostGpuBackendRunning()) {
                return fallbackAfterCompositeRejection(
                        ReasonCode.HOST_COMPOSITE_BACKEND_UNAVAILABLE,
                        "Host Vulkan daemon unavailable",
                        inputs.preferShm(),
                        inputs.shmAvailable());
            }
            if (!inputs.compositeSocketAuthenticated()) {
                return fallbackAfterCompositeRejection(
                        ReasonCode.HOST_COMPOSITE_SOCKET_UNAUTHENTICATED,
                        "--composite-sock peer authentication not established",
                        inputs.preferShm(),
                        inputs.shmAvailable());
            }
            return new Decision(
                    PresentationTier.HOST_COMPOSITE_ACTIVE,
                    ReasonCode.HOST_COMPOSITE_ACTIVE,
                    "Tier 1 zero-readback host composite active");
        }
        return selectFallbackTier(
                ReasonCode.HOST_COMPOSITE_DISABLED,
                "Host composite disabled",
                inputs.preferShm(),
                inputs.shmAvailable());
    }

    public static Decision downgradeOnRuntimeFailure(
            PresentationTier currentTier,
            ReasonCode failureReason,
            boolean preferShm,
            boolean shmAvailable) {
        Objects.requireNonNull(currentTier, "currentTier");
        Objects.requireNonNull(failureReason, "failureReason");
        if (currentTier == PresentationTier.HOST_COMPOSITE_ACTIVE) {
            return fallbackAfterCompositeRejection(
                    failureReason,
                    "Runtime host composite downgrade: " + failureReason.name(),
                    preferShm,
                    shmAvailable);
        }
        if (currentTier == PresentationTier.FALLBACK_SHM) {
            return new Decision(
                    PresentationTier.FALLBACK_ZRLE,
                    ReasonCode.ZRLE_FALLBACK,
                    "Runtime SHM downgrade to ZRLE: " + failureReason.name());
        }
        return new Decision(
                PresentationTier.FALLBACK_ZRLE,
                ReasonCode.ZRLE_FALLBACK,
                "Already on Tier 3 ZRLE fallback");
    }

    private static Decision fallbackAfterCompositeRejection(
            ReasonCode compositeReason,
            String detailPrefix,
            boolean preferShm,
            boolean shmAvailable) {
        if (preferShm && shmAvailable) {
            return new Decision(
                    PresentationTier.FALLBACK_SHM,
                    compositeReason,
                    detailPrefix + "; downgraded to Tier 2 SHM");
        }
        return new Decision(
                PresentationTier.FALLBACK_ZRLE,
                compositeReason,
                detailPrefix + "; downgraded to Tier 3 ZRLE");
    }

    private static Decision selectFallbackTier(
            ReasonCode upstreamReason,
            String detailPrefix,
            boolean preferShm,
            boolean shmAvailable) {
        if (preferShm && shmAvailable) {
            return new Decision(
                    PresentationTier.FALLBACK_SHM,
                    ReasonCode.SHM_ACTIVE,
                    detailPrefix + "; Tier 2 SHM active");
        }
        ReasonCode reason = preferShm ? ReasonCode.SHM_UNAVAILABLE : ReasonCode.ZRLE_FALLBACK;
        return new Decision(
                PresentationTier.FALLBACK_ZRLE,
                reason,
                detailPrefix + "; Tier 3 ZRLE active");
    }
}
