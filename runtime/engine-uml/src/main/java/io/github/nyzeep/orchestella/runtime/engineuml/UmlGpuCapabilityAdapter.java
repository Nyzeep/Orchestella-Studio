package io.github.nyzeep.orchestella.runtime.engineuml;

import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuRuntimeReceipt;

/**
 * Type-safe bridge connecting W04-07 {@code :runtime:engine-uml} types
 * ({@link UmlGpuPreflightResult}, {@link UmlGpuBackendSupervisor.State},
 * {@link UmlDistroCapabilityCatalog.KernelProfile}) to the pure-JVM
 * {@link UmlGpuCapabilityEvaluator} in {@code :runtime:capability}.
 */
public final class UmlGpuCapabilityAdapter {
    private UmlGpuCapabilityAdapter() {}

    /**
     * Converts a W04-07 {@link UmlGpuPreflightResult} plus QA channel, UML profile, and bundled
     * asset flags into a {@link UmlGpuCapabilityEvaluator.Assessment}.
     */
    public static UmlGpuCapabilityEvaluator.Assessment assessPreLaunch(
            boolean qaChannelEnabled,
            boolean fullUmlProfileSelected,
            boolean hostVulkanBackendBundled,
            UmlGpuPreflightResult preflightResult) {
        if (preflightResult == null) {
            return UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                    qaChannelEnabled,
                    fullUmlProfileSelected,
                    hostVulkanBackendBundled,
                    null,
                    false,
                    "Host Vulkan preflight has not completed");
        }

        boolean cpuDevice =
                "CPU".equalsIgnoreCase(preflightResult.deviceType().trim())
                        || preflightResult.tier() == UmlGpuTier.LLVMPIPE
                        || UmlGpuCapabilityEvaluator.isSoftwareRendererToken(
                                preflightResult.deviceName());
        String tierWire = cpuDevice ? "llvmpipe" : preflightResult.tier().wireValue();
        boolean verifiedHardware =
                !cpuDevice
                        && preflightResult.available()
                        && preflightResult.renderSmokePassed()
                        && preflightResult.tier().isHardwareAccelerated();

        return UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                qaChannelEnabled,
                fullUmlProfileSelected,
                hostVulkanBackendBundled,
                tierWire,
                verifiedHardware,
                preflightResult.diagnosticReason());
    }

    /**
     * Convenience overload taking {@link UmlDistroCapabilityCatalog.KernelProfile} instead of a
     * raw boolean profile flag.
     */
    public static UmlGpuCapabilityEvaluator.Assessment assessPreLaunch(
            boolean qaChannelEnabled,
            UmlDistroCapabilityCatalog.KernelProfile kernelProfile,
            boolean hostVulkanBackendBundled,
            UmlGpuPreflightResult preflightResult) {
        boolean fullProfile =
                kernelProfile == UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64;
        return assessPreLaunch(
                qaChannelEnabled, fullProfile, hostVulkanBackendBundled, preflightResult);
    }

    /**
     * Decides whether {@link UmlLaunchSpec.Builder#gpuAccelerationEnabled(boolean)} should pass
     * {@code orchestella.gpu=1} ({@code true}) or {@code orchestella.gpu=0} ({@code false}).
     *
     * <p>Fail-closed: returns {@code true} only when pre-launch eligibility passed, the user left
     * GPU acceleration enabled, and the isolated host Vulkan supervisor is actively
     * {@link UmlGpuBackendSupervisor.State#RUNNING}.
     */
    public static boolean shouldEnableGuestGpu(
            UmlGpuCapabilityEvaluator.Assessment preLaunch,
            boolean userGpuEnabled,
            UmlGpuBackendSupervisor.State hostSupervisorState) {
        return preLaunch != null
                && preLaunch.available()
                && userGpuEnabled
                && hostSupervisorState == UmlGpuBackendSupervisor.State.RUNNING;
    }

    /**
     * Combines pre-launch eligibility, user toggle, live {@link UmlGpuBackendSupervisor.State},
     * and the latest {@link UmlGpuRuntimeReceipt} into an honest
     * {@link UmlGpuCapabilityEvaluator.RuntimeVerdict}.
     *
     * <p>If the host Vulkan supervisor transitions into {@link UmlGpuBackendSupervisor.State#FALLBACK},
     * {@link UmlGpuBackendSupervisor.State#UNAVAILABLE}, or {@link UmlGpuBackendSupervisor.State#STOPPED},
     * any stale hardware receipt is immediately superseded by an honest software fallback verdict.
     */
    public static UmlGpuCapabilityEvaluator.RuntimeVerdict assessRuntime(
            UmlGpuCapabilityEvaluator.Assessment preLaunch,
            boolean userGpuEnabled,
            UmlGpuBackendSupervisor.State hostSupervisorState,
            UmlGpuRuntimeReceipt guestReceipt) {
        if (!userGpuEnabled) {
            return UmlGpuCapabilityEvaluator.evaluateRuntime(preLaunch, false, guestReceipt);
        }
        if (hostSupervisorState == UmlGpuBackendSupervisor.State.FALLBACK
                || hostSupervisorState == UmlGpuBackendSupervisor.State.UNAVAILABLE
                || hostSupervisorState == UmlGpuBackendSupervisor.State.STOPPED) {
            UmlGpuRuntimeReceipt supervisorFallback =
                    UmlGpuRuntimeReceipt.softwareFallback(
                            "llvmpipe", "HOST_SUPERVISOR_" + hostSupervisorState.name());
            return UmlGpuCapabilityEvaluator.evaluateRuntime(preLaunch, true, supervisorFallback);
        }
        return UmlGpuCapabilityEvaluator.evaluateRuntime(preLaunch, true, guestReceipt);
    }
}
