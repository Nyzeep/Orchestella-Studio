package io.github.nyzeep.orchestella.runtime.capability;

import java.util.Locale;
import java.util.Objects;

/**
 * W04-08 pure-JVM capability evaluator for standalone UML GPU hardware acceleration
 * (Vulkan + Mesa Zink) and honest three-tier fallback projection.
 *
 * <p>Decoupled from {@link GpuCapabilityEvaluator} (which stays strictly owned by the QEMU
 * GL-less VirGL contract). Enforces fail-closed honesty: CPU/software renderers such as
 * {@code llvmpipe}, {@code lavapipe}, {@code pixman}, {@code softpipe}, {@code swiftshader},
 * {@code swrast}, {@code software}, or {@code cpu} can never evaluate as hardware accelerated.
 */
public final class UmlGpuCapabilityEvaluator {
    public static final String FALLBACK_REASON_NONE = "NONE";
    public static final String FALLBACK_REASON_QA_CHANNEL_REQUIRED = "QA_CHANNEL_REQUIRED";
    public static final String FALLBACK_REASON_FULL_PROFILE_REQUIRED = "FULL_PROFILE_REQUIRED";
    public static final String FALLBACK_REASON_BACKEND_NOT_BUNDLED = "BACKEND_NOT_BUNDLED";
    public static final String FALLBACK_REASON_HOST_VULKAN_UNAVAILABLE = "HOST_VULKAN_UNAVAILABLE";
    public static final String FALLBACK_REASON_CPU_SOFTWARE_RENDERER_REJECTED =
            "CPU_SOFTWARE_RENDERER_REJECTED";
    public static final String FALLBACK_REASON_USER_DISABLED = "USER_DISABLED";
    public static final String FALLBACK_REASON_PENDING_GUEST_PROBE = "PENDING_GUEST_PROBE";
    public static final String FALLBACK_REASON_RUNTIME_FALLBACK = "RUNTIME_FALLBACK";

    public static final String TOGGLE_LABEL = "UML GPU 硬件加速（Vulkan + Zink）";
    public static final String BADGE_VULKAN_ZINK = "GPU 硬件加速 (Vulkan/Zink)";
    public static final String BADGE_BASIC_3D = "GPU 硬件加速 (Vulkan/Zink 基础 3D)";
    public static final String BADGE_LLVMPIPE_FALLBACK = "2D 回退 (llvmpipe)";

    private static final String[] SOFTWARE_RENDERER_TOKENS = {
        "llvmpipe",
        "lavapipe",
        "pixman",
        "softpipe",
        "swiftshader",
        "swrast",
        "software",
        "cpu"
    };

    private UmlGpuCapabilityEvaluator() {}

    /** Three-tier UML graphics capability classification plus unavailable fail-closed state. */
    public enum Tier {
        VULKAN_ZINK("vulkan-zink", true, true, BADGE_VULKAN_ZINK),
        BASIC_3D("basic-3d", true, false, BADGE_BASIC_3D),
        LLVMPIPE("llvmpipe", false, false, BADGE_LLVMPIPE_FALLBACK),
        UNAVAILABLE("unavailable", false, false, BADGE_LLVMPIPE_FALLBACK);

        private final String wireValue;
        private final boolean hardwareAccelerated;
        private final boolean productivityGl43OrVk12Ready;
        private final String statusBadgeText;

        Tier(
                String wireValue,
                boolean hardwareAccelerated,
                boolean productivityGl43OrVk12Ready,
                String statusBadgeText) {
            this.wireValue = wireValue;
            this.hardwareAccelerated = hardwareAccelerated;
            this.productivityGl43OrVk12Ready = productivityGl43OrVk12Ready;
            this.statusBadgeText = statusBadgeText;
        }

        public String wireValue() {
            return wireValue;
        }

        public boolean isHardwareAccelerated() {
            return hardwareAccelerated;
        }

        public boolean isProductivityGl43OrVk12Ready() {
            return productivityGl43OrVk12Ready;
        }

        public String statusBadgeText() {
            return statusBadgeText;
        }

        /**
         * Maps host preflight tier tokens or guest renderer tokens into a {@link Tier}.
         *
         * <p>Software/CPU renderer tokens always map to {@link #LLVMPIPE} first, and unknown or
         * empty inputs default fail-closed to {@link #UNAVAILABLE}.
         */
        public static Tier fromWireOrRenderer(String wireOrRenderer) {
            if (wireOrRenderer == null || wireOrRenderer.isBlank()) {
                return UNAVAILABLE;
            }
            String norm = wireOrRenderer.trim().toLowerCase(Locale.ROOT);
            if (isSoftwareRendererToken(norm)) {
                return LLVMPIPE;
            }
            if (norm.equals("unavailable") || norm.equals("disabled") || norm.equals("none")) {
                return UNAVAILABLE;
            }
            if (norm.contains("vulkan 1.1")
                    || norm.contains("vulkan-1.1")
                    || norm.contains("vulkan-native-1.1")) {
                return BASIC_3D;
            }
            if (norm.equals("vulkan-native-1.2")
                    || norm.equals("vulkan-zink-gl43")
                    || norm.equals("vulkan-zink")
                    || norm.equals("zink")
                    || norm.equals("vulkan")
                    || norm.startsWith("vulkan-native")
                    || norm.startsWith("vulkan-zink")
                    || norm.startsWith("zink")) {
                return VULKAN_ZINK;
            }
            if (norm.equals("basic-3d")
                    || norm.equals("vulkan-gles3")
                    || norm.equals("virgl")
                    || norm.equals("gles2")
                    || norm.equals("gles3")
                    || norm.startsWith("basic-3d")
                    || norm.startsWith("vulkan-gles3")
                    || norm.startsWith("virgl")
                    || norm.startsWith("gles")) {
                return BASIC_3D;
            }
            return UNAVAILABLE;
        }
    }

    /** Pre-launch UML GPU capability verdict consumed by Wizard and VmHardwarePage. */
    public record Assessment(
            boolean available,
            boolean defaultEnabled,
            Tier tier,
            boolean productivityGl43OrVk12Ready,
            String fallbackReason,
            String diagnosticReason) {

        public Assessment {
            tier = tier != null ? tier : Tier.UNAVAILABLE;
            fallbackReason = fallbackReason != null ? fallbackReason.trim() : FALLBACK_REASON_HOST_VULKAN_UNAVAILABLE;
            diagnosticReason = diagnosticReason != null ? diagnosticReason.trim() : "";
            if (!tier.isHardwareAccelerated()) {
                available = false;
                defaultEnabled = false;
                productivityGl43OrVk12Ready = false;
            } else if (!available) {
                defaultEnabled = false;
                productivityGl43OrVk12Ready = false;
            }
        }

        public String toggleLabel() {
            return TOGGLE_LABEL;
        }

        public String statusBadgeText() {
            return available ? tier.statusBadgeText() : BADGE_LLVMPIPE_FALLBACK;
        }
    }

    /** Runtime/session UML graphics state projected to cards, detail views, and desktop HUD. */
    public enum RuntimeState {
        ACTIVE,
        FALLBACK,
        DISABLED,
        PENDING_GUEST_PROBE
    }

    /** Immutable runtime/session UML GPU verdict consumed by UI projections and desktop HUD. */
    public record RuntimeVerdict(
            RuntimeState state,
            boolean hardwareAccelerated,
            Tier tier,
            boolean productivityGl43OrVk12Ready,
            String renderer,
            String glVersion,
            String vkApiVersion,
            String fallbackReason,
            String statusBadgeText) {

        public RuntimeVerdict {
            state = Objects.requireNonNull(state, "state");
            tier = tier != null ? tier : Tier.UNAVAILABLE;
            renderer = renderer != null ? renderer.trim() : "";
            glVersion = glVersion != null ? glVersion.trim() : "";
            vkApiVersion = vkApiVersion != null ? vkApiVersion.trim() : "";
            fallbackReason = fallbackReason != null ? fallbackReason.trim() : "";
            boolean honestActive =
                    state == RuntimeState.ACTIVE
                            && hardwareAccelerated
                            && tier.isHardwareAccelerated()
                            && !isSoftwareRendererToken(renderer);
            if (!honestActive) {
                if (state == RuntimeState.ACTIVE) {
                    state = RuntimeState.FALLBACK;
                }
                hardwareAccelerated = false;
                productivityGl43OrVk12Ready = false;
                statusBadgeText = BADGE_LLVMPIPE_FALLBACK;
            } else {
                statusBadgeText = tier.statusBadgeText();
            }
        }
    }

    /**
     * Returns {@code true} when {@code token} identifies a CPU/software rasterizer or Vulkan CPU
     * implementation (e.g. {@code llvmpipe}, {@code lavapipe}, {@code pixman}, {@code softpipe},
     * {@code swiftshader}, {@code swrast}, {@code software}, or {@code cpu}).
     */
    public static boolean isSoftwareRendererToken(String token) {
        if (token == null || token.isBlank()) {
            return false;
        }
        String norm = token.trim().toLowerCase(Locale.ROOT);
        for (String banned : SOFTWARE_RENDERER_TOKENS) {
            if (norm.contains(banned)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Evaluates static / pre-launch UML GPU hardware acceleration eligibility.
     *
     * <p>Fail-closed: returns {@code available=true} only when the isolated QA channel is active,
     * the {@code full-smp-arm64} UML profile is selected, the host Vulkan acceleration binary is
     * bundled, and host preflight verified a real non-CPU hardware tier.
     */
    public static Assessment evaluatePreLaunch(
            boolean qaChannelEnabled,
            boolean fullUmlProfileSelected,
            boolean hostVulkanBackendBundled,
            String hostPreflightTierWire,
            boolean hostPreflightHardwareAccelerated,
            String hostDiagnosticReason) {
        String diagnostic = hostDiagnosticReason != null ? hostDiagnosticReason.trim() : "";
        if (!qaChannelEnabled) {
            return new Assessment(
                    false,
                    false,
                    Tier.UNAVAILABLE,
                    false,
                    FALLBACK_REASON_QA_CHANNEL_REQUIRED,
                    diagnostic);
        }
        if (!fullUmlProfileSelected) {
            return new Assessment(
                    false,
                    false,
                    Tier.UNAVAILABLE,
                    false,
                    FALLBACK_REASON_FULL_PROFILE_REQUIRED,
                    diagnostic);
        }
        if (!hostVulkanBackendBundled) {
            return new Assessment(
                    false,
                    false,
                    Tier.UNAVAILABLE,
                    false,
                    FALLBACK_REASON_BACKEND_NOT_BUNDLED,
                    diagnostic);
        }

        Tier parsedTier = Tier.fromWireOrRenderer(hostPreflightTierWire);
        if (isSoftwareRendererToken(hostPreflightTierWire) || parsedTier == Tier.LLVMPIPE) {
            return new Assessment(
                    false,
                    false,
                    Tier.LLVMPIPE,
                    false,
                    FALLBACK_REASON_CPU_SOFTWARE_RENDERER_REJECTED,
                    diagnostic);
        }
        if (!hostPreflightHardwareAccelerated || !parsedTier.isHardwareAccelerated()) {
            return new Assessment(
                    false,
                    false,
                    Tier.UNAVAILABLE,
                    false,
                    FALLBACK_REASON_HOST_VULKAN_UNAVAILABLE,
                    diagnostic);
        }

        return new Assessment(
                true,
                true,
                parsedTier,
                parsedTier.isProductivityGl43OrVk12Ready(),
                FALLBACK_REASON_NONE,
                diagnostic);
    }

    /**
     * Evaluates runtime/session UML GPU status by combining optional pre-launch eligibility,
     * the user's GPU toggle, and the Guest graphics probe receipt.
     *
     * <p>Fail-closed: never reports {@link RuntimeState#ACTIVE} or {@code hardwareAccelerated=true}
     * when the user disabled GPU acceleration, when a supplied pre-launch assessment is unavailable,
     * when the Guest receipt is absent/unprobed, or when the Guest renderer is a CPU/software
     * rasterizer.
     */
    public static RuntimeVerdict evaluateRuntime(
            Assessment preLaunch, boolean userGpuEnabled, UmlGpuRuntimeReceipt guestReceipt) {
        if (!userGpuEnabled) {
            String renderer =
                    (guestReceipt != null && !guestReceipt.renderer().isEmpty())
                            ? guestReceipt.renderer()
                            : "llvmpipe";
            return new RuntimeVerdict(
                    RuntimeState.DISABLED,
                    false,
                    Tier.LLVMPIPE,
                    false,
                    renderer,
                    guestReceipt != null ? guestReceipt.glVersion() : "",
                    guestReceipt != null ? guestReceipt.vkApiVersion() : "",
                    FALLBACK_REASON_USER_DISABLED,
                    BADGE_LLVMPIPE_FALLBACK);
        }

        if (preLaunch != null && !preLaunch.available()) {
            String renderer =
                    (guestReceipt != null && !guestReceipt.renderer().isEmpty())
                            ? guestReceipt.renderer()
                            : (preLaunch.tier() == Tier.LLVMPIPE ? "llvmpipe" : "");
            return new RuntimeVerdict(
                    RuntimeState.FALLBACK,
                    false,
                    preLaunch.tier(),
                    false,
                    renderer,
                    guestReceipt != null ? guestReceipt.glVersion() : "",
                    guestReceipt != null ? guestReceipt.vkApiVersion() : "",
                    preLaunch.fallbackReason(),
                    BADGE_LLVMPIPE_FALLBACK);
        }

        if (guestReceipt == null) {
            return new RuntimeVerdict(
                    RuntimeState.PENDING_GUEST_PROBE,
                    false,
                    preLaunch != null ? preLaunch.tier() : Tier.UNAVAILABLE,
                    false,
                    "",
                    "",
                    "",
                    FALLBACK_REASON_PENDING_GUEST_PROBE,
                    BADGE_LLVMPIPE_FALLBACK);
        }

        Tier guestTier = guestReceipt.tier();
        if (guestReceipt.isHardwareAccelerated()
                && !isSoftwareRendererToken(guestReceipt.renderer())
                && guestTier.isHardwareAccelerated()) {
            boolean vk12Allowed =
                    UmlGpuRuntimeReceipt.meetsMinVersion(guestReceipt.vkApiVersion(), 1, 2);
            boolean gl43Allowed =
                    UmlGpuRuntimeReceipt.meetsMinVersion(guestReceipt.glVersion(), 4, 3);
            boolean productivityReady =
                    guestTier.isProductivityGl43OrVk12Ready()
                            && (preLaunch == null || (preLaunch.tier().isProductivityGl43OrVk12Ready()
                                    && preLaunch.productivityGl43OrVk12Ready()))
                            && vk12Allowed
                            && gl43Allowed
                            && guestReceipt.blenderGl43Supported()
                            && guestReceipt.blenderVk12Supported();
            Tier effectiveTier =
                    (guestTier == Tier.VULKAN_ZINK && !productivityReady)
                            ? Tier.BASIC_3D
                            : guestTier;
            return new RuntimeVerdict(
                    RuntimeState.ACTIVE,
                    true,
                    effectiveTier,
                    productivityReady,
                    guestReceipt.renderer(),
                    guestReceipt.glVersion(),
                    guestReceipt.vkApiVersion(),
                    FALLBACK_REASON_NONE,
                    effectiveTier.statusBadgeText());
        }

        String reason = guestReceipt.fallbackReason();
        if (reason.isEmpty() || FALLBACK_REASON_NONE.equalsIgnoreCase(reason)) {
            reason =
                    isSoftwareRendererToken(guestReceipt.renderer())
                            ? FALLBACK_REASON_CPU_SOFTWARE_RENDERER_REJECTED
                            : FALLBACK_REASON_RUNTIME_FALLBACK;
        }
        return new RuntimeVerdict(
                RuntimeState.FALLBACK,
                false,
                guestTier,
                false,
                guestReceipt.renderer(),
                guestReceipt.glVersion(),
                guestReceipt.vkApiVersion(),
                reason,
                BADGE_LLVMPIPE_FALLBACK);
    }
}
