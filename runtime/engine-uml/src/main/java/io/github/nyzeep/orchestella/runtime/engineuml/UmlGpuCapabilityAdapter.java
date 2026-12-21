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

        String deviceType = preflightResult.deviceType().trim();
        boolean cpuDevice =
                "CPU".equalsIgnoreCase(deviceType)
                        || preflightResult.tier() == UmlGpuTier.LLVMPIPE
                        || UmlGpuCapabilityEvaluator.isSoftwareRendererToken(
                                preflightResult.deviceName());
        // The native probe anonymizes the device name. Require an identified GPU and
        // cap the advertised tier at the lower of the loader and physical device APIs.
        String instanceApi = preflightResult.instanceApiVersion();
        String deviceApi = preflightResult.deviceApiVersion();
        boolean verifiedHardware =
                !cpuDevice
                        && ("integrated_gpu".equalsIgnoreCase(deviceType)
                                || "discrete_gpu".equalsIgnoreCase(deviceType))
                        && isVulkanVersion(instanceApi)
                        && isVulkanVersion(deviceApi)
                        && preflightResult.available()
                        && preflightResult.renderSmokePassed()
                        && preflightResult.tier().isHardwareAccelerated();
        UmlGpuTier tier = preflightResult.tier();
        if (verifiedHardware && (!UmlGpuRuntimeReceipt.meetsMinVersion(instanceApi, 1, 2)
                || !UmlGpuRuntimeReceipt.meetsMinVersion(deviceApi, 1, 2))) {
            tier = UmlGpuTier.BASIC_3D;
        }

        return UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                qaChannelEnabled,
                fullUmlProfileSelected,
                hostVulkanBackendBundled,
                cpuDevice ? "llvmpipe" : tier.wireValue(),
                verifiedHardware,
                preflightResult.diagnosticReason());
    }

    private static boolean isVulkanVersion(String version) {
        return version.matches("[1-9][0-9]{0,2}\\.[0-9]{1,3}(\\.[0-9]{1,4})?");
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
     * <p>A guest receipt cannot promote the session unless the host still satisfies the
     * same conditions as {@link #shouldEnableGuestGpu}.
     */
    public static UmlGpuCapabilityEvaluator.RuntimeVerdict assessRuntime(
            UmlGpuCapabilityEvaluator.Assessment preLaunch,
            boolean userGpuEnabled,
            UmlGpuBackendSupervisor.State hostSupervisorState,
            UmlGpuRuntimeReceipt guestReceipt) {
        if (!userGpuEnabled) {
            return UmlGpuCapabilityEvaluator.evaluateRuntime(preLaunch, false, guestReceipt);
        }
        if (!shouldEnableGuestGpu(preLaunch, true, hostSupervisorState)) {
            String reason = preLaunch == null
                    ? UmlGpuCapabilityEvaluator.FALLBACK_REASON_HOST_VULKAN_UNAVAILABLE
                    : "HOST_SUPERVISOR_" + (hostSupervisorState == null ? "UNKNOWN" : hostSupervisorState.name());
            return UmlGpuCapabilityEvaluator.evaluateRuntime(
                    preLaunch, true, UmlGpuRuntimeReceipt.softwareFallback("llvmpipe", reason));
        }
        return UmlGpuCapabilityEvaluator.evaluateRuntime(preLaunch, true, guestReceipt);
    }
}
