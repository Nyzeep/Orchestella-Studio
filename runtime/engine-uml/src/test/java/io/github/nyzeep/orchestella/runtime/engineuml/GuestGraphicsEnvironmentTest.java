package io.github.nyzeep.orchestella.runtime.engineuml;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuRuntimeReceipt;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import org.junit.Test;

/**
 * W04-08 pure-JVM contract tests for UML Guest graphics launch wiring ({@code orchestella.gpu=0/1}),
 * {@link UmlGpuCapabilityAdapter} bridging W04-07 preflight/supervisor state into
 * {@link UmlGpuCapabilityEvaluator}, and end-to-end {@link UmlGpuRuntimeReceipt} honesty invariants.
 */
public class GuestGraphicsEnvironmentTest {

    @Test
    public void launchSpecEmitsOrchestellaGpuZeroWhenExplicitlyDisabledAndOneWhenEnabled() {
        Path runtimeDir = Paths.get("/data/user/0/app/files/runtime/w04-08");
        Path rootVolume = Paths.get("/data/user/0/app/files/root-volumes/w04-08.raw");

        UmlLaunchSpec disabledSpec =
                UmlLaunchSpec.builder()
                        .kernelPath("/data/app/lib/arm64/libuml_kernel_full.so")
                        .stubExePath("/data/app/lib/arm64/libuml_stub_full.so")
                        .memMb(1024)
                        .vcpus(4)
                        .smpKernel(true)
                        .rootMode(UmlLaunchSpec.RootMode.EXT4_UBD)
                        .ubd0Path(rootVolume)
                        .runtimeDir(runtimeDir)
                        .gpuAccelerationEnabled(false)
                        .build();

        assertFalse(disabledSpec.gpuAccelerationEnabled());
        assertTrue(disabledSpec.gpuAccelerationExplicitlyDisabled());
        assertTrue(disabledSpec.argv().contains("orchestella.gpu=0"));
        assertFalse(disabledSpec.argv().contains("orchestella.gpu=1"));

        UmlLaunchSpec enabledSpec =
                UmlLaunchSpec.builder()
                        .kernelPath("/data/app/lib/arm64/libuml_kernel_full.so")
                        .stubExePath("/data/app/lib/arm64/libuml_stub_full.so")
                        .memMb(1024)
                        .vcpus(4)
                        .smpKernel(true)
                        .rootMode(UmlLaunchSpec.RootMode.EXT4_UBD)
                        .ubd0Path(rootVolume)
                        .runtimeDir(runtimeDir)
                        .gpuAccelerationEnabled(true)
                        .build();

        assertTrue(enabledSpec.gpuAccelerationEnabled());
        assertFalse(enabledSpec.gpuAccelerationExplicitlyDisabled());
        assertTrue(enabledSpec.argv().contains("orchestella.gpu=1"));
        assertFalse(enabledSpec.argv().contains("orchestella.gpu=0"));

        UmlLaunchSpec legacyDefaultSpec =
                UmlLaunchSpec.builder()
                        .kernelPath("/data/app/lib/arm64/libuml_kernel_full.so")
                        .stubExePath("/data/app/lib/arm64/libuml_stub_full.so")
                        .memMb(1024)
                        .vcpus(4)
                        .smpKernel(true)
                        .rootMode(UmlLaunchSpec.RootMode.EXT4_UBD)
                        .ubd0Path(rootVolume)
                        .runtimeDir(runtimeDir)
                        .build();

        assertFalse(legacyDefaultSpec.gpuAccelerationEnabled());
        assertFalse(legacyDefaultSpec.gpuAccelerationExplicitlyDisabled());
        assertFalse(legacyDefaultSpec.argv().contains("orchestella.gpu=0"));
        assertFalse(legacyDefaultSpec.argv().contains("orchestella.gpu=1"));
    }

    @Test
    public void adapterMapsPreflightTiersAndRejectsCpuOrFailedSmokeFailClosed() {
        UmlGpuPreflightResult tier1Native =
                new UmlGpuPreflightResult(
                        true,
                        UmlGpuTier.VULKAN_NATIVE_1_2,
                        "Adreno 740",
                        "1.3.255",
                        "1.3.255",
                        "INTEGRATED_GPU",
                        512L * 1024L * 1024L,
                        18L,
                        true,
                        List.of(),
                        "");
        UmlGpuCapabilityEvaluator.Assessment nativeAssessment =
                UmlGpuCapabilityAdapter.assessPreLaunch(
                        true,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        true,
                        tier1Native);
        assertTrue(nativeAssessment.available());
        assertTrue(nativeAssessment.defaultEnabled());
        assertEquals(UmlGpuCapabilityEvaluator.Tier.VULKAN_ZINK, nativeAssessment.tier());
        assertTrue(nativeAssessment.productivityGl43OrVk12Ready());
        assertEquals("GPU 硬件加速 (Vulkan/Zink)", nativeAssessment.statusBadgeText());

        // Fast-up profile must be blocked even with verified Tier 1 host preflight.
        UmlGpuCapabilityEvaluator.Assessment fastUpAssessment =
                UmlGpuCapabilityAdapter.assessPreLaunch(
                        true,
                        UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
                        true,
                        tier1Native);
        assertFalse(fastUpAssessment.available());
        assertEquals(
                UmlGpuCapabilityEvaluator.FALLBACK_REASON_FULL_PROFILE_REQUIRED,
                fastUpAssessment.fallbackReason());

        // Tier 2 basic-3d maps to BASIC_3D with honest badge and productivity=false.
        UmlGpuPreflightResult tier2 =
                new UmlGpuPreflightResult(
                        true,
                        UmlGpuTier.BASIC_3D,
                        "Mali-G68",
                        "1.1.0",
                        "1.1.0",
                        "INTEGRATED_GPU",
                        256L * 1024L * 1024L,
                        22L,
                        true,
                        List.of("geometryShader"),
                        "missing geometryShader");
        UmlGpuCapabilityEvaluator.Assessment tier2Assessment =
                UmlGpuCapabilityAdapter.assessPreLaunch(true, true, true, tier2);
        assertTrue(tier2Assessment.available());
        assertEquals(UmlGpuCapabilityEvaluator.Tier.BASIC_3D, tier2Assessment.tier());
        assertFalse(tier2Assessment.productivityGl43OrVk12Ready());
        assertEquals("GPU 硬件加速 (Vulkan/Zink 基础 3D)", tier2Assessment.statusBadgeText());

        // CPU deviceType spoof must be rejected even if preflight record claims available=true.
        UmlGpuPreflightResult cpuSpoof =
                new UmlGpuPreflightResult(
                        true,
                        UmlGpuTier.VULKAN_ZINK_GL43,
                        "llvmpipe",
                        "1.3.255",
                        "1.3.255",
                        "CPU",
                        256L * 1024L * 1024L,
                        10L,
                        true,
                        List.of(),
                        "");
        UmlGpuCapabilityEvaluator.Assessment cpuRejected =
                UmlGpuCapabilityAdapter.assessPreLaunch(true, true, true, cpuSpoof);
        assertFalse(cpuRejected.available());
        assertEquals(UmlGpuCapabilityEvaluator.Tier.LLVMPIPE, cpuRejected.tier());
        assertEquals(
                UmlGpuCapabilityEvaluator.FALLBACK_REASON_CPU_SOFTWARE_RENDERER_REJECTED,
                cpuRejected.fallbackReason());

        // Failed render smoke or null preflight fails closed.
        UmlGpuPreflightResult smokeFailed =
                new UmlGpuPreflightResult(
                        true,
                        UmlGpuTier.VULKAN_ZINK_GL43,
                        "Adreno 740",
                        "1.3.255",
                        "1.3.255",
                        "INTEGRATED_GPU",
                        512L * 1024L * 1024L,
                        18L,
                        false,
                        List.of(),
                        "render smoke failed");
        assertFalse(UmlGpuCapabilityAdapter.assessPreLaunch(true, true, true, smokeFailed).available());
        assertFalse(UmlGpuCapabilityAdapter.assessPreLaunch(true, true, true, null).available());
    }

    @Test
    public void anonymousHostStillRequiresAnIdentifiedGpuAndBothApiVersions() {
        for (String[] fields : new String[][] {
                {"unknown", "1.3.0", "1.3.0"}, {"", "1.3.0", "1.3.0"},
                {"virtual_gpu", "1.3.0", "1.3.0"}, {"cpu", "1.3.0", "1.3.0"},
                {"integrated_gpu", "", "1.3.0"}, {"discrete_gpu", "1.3.0", "unknown"},
        }) {
            assertFalse(anonymousAssessment(fields[0], fields[1], fields[2]).available());
        }
        assertEquals(UmlGpuCapabilityEvaluator.Tier.VULKAN_ZINK,
                anonymousAssessment("integrated_gpu", "1.3.0", "1.2.0").tier());
        assertEquals(UmlGpuCapabilityEvaluator.Tier.BASIC_3D,
                anonymousAssessment("integrated_gpu", "1.1.0", "1.3.0").tier());
        assertEquals(UmlGpuCapabilityEvaluator.Tier.BASIC_3D,
                anonymousAssessment("discrete_gpu", "1.3.0", "1.1.0").tier());
    }

    private static UmlGpuCapabilityEvaluator.Assessment anonymousAssessment(
            String type, String instanceApi, String deviceApi) {
        UmlGpuPreflightResult probe = new UmlGpuPreflightResult(
                true, UmlGpuTier.VULKAN_NATIVE_1_2, "", instanceApi, deviceApi, type,
                0L, 10L, true, List.of(), "");
        return UmlGpuCapabilityAdapter.assessPreLaunch(true, true, true, probe);
    }

    @Test
    public void adapterEnforcesGuestGpuLaunchGateAndImmediateFallbackOnHostSupervisorCrash() {
        UmlGpuPreflightResult tier1 =
                new UmlGpuPreflightResult(
                        true,
                        UmlGpuTier.VULKAN_ZINK_GL43,
                        "Adreno 740",
                        "1.3.255",
                        "1.3.255",
                        "INTEGRATED_GPU",
                        512L * 1024L * 1024L,
                        15L,
                        true,
                        List.of(),
                        "");
        UmlGpuCapabilityEvaluator.Assessment preLaunch =
                UmlGpuCapabilityAdapter.assessPreLaunch(true, true, true, tier1);

        assertTrue(
                UmlGpuCapabilityAdapter.shouldEnableGuestGpu(
                        preLaunch, true, UmlGpuBackendSupervisor.State.RUNNING));
        assertFalse(
                UmlGpuCapabilityAdapter.shouldEnableGuestGpu(
                        preLaunch, false, UmlGpuBackendSupervisor.State.RUNNING));
        assertFalse(
                UmlGpuCapabilityAdapter.shouldEnableGuestGpu(
                        preLaunch, true, UmlGpuBackendSupervisor.State.FALLBACK));
        assertFalse(
                UmlGpuCapabilityAdapter.shouldEnableGuestGpu(
                        preLaunch, true, UmlGpuBackendSupervisor.State.UNAVAILABLE));
        assertFalse(
                UmlGpuCapabilityAdapter.shouldEnableGuestGpu(
                        preLaunch, true, UmlGpuBackendSupervisor.State.IDLE));

        UmlGpuRuntimeReceipt zinkReceipt =
                UmlGpuRuntimeReceipt.fromJson(
                        "{\"renderer\":\"vulkan-zink\",\"gl_version\":\"4.6\","
                                + "\"vk_api_version\":\"1.3.255\",\"hardware_accelerated\":true,"
                                + "\"blender_gl43_supported\":true,\"blender_vk12_supported\":true}");

        UmlGpuCapabilityEvaluator.RuntimeVerdict active =
                UmlGpuCapabilityAdapter.assessRuntime(
                        preLaunch, true, UmlGpuBackendSupervisor.State.RUNNING, zinkReceipt);
        assertEquals(UmlGpuCapabilityEvaluator.RuntimeState.ACTIVE, active.state());
        assertTrue(active.hardwareAccelerated());
        assertEquals("GPU 硬件加速 (Vulkan/Zink)", active.statusBadgeText());

        // A valid receipt cannot outrun the host that was actually admitted at boot.
        for (UmlGpuBackendSupervisor.State state : UmlGpuBackendSupervisor.State.values()) {
            if (state == UmlGpuBackendSupervisor.State.RUNNING) continue;
            UmlGpuCapabilityEvaluator.RuntimeVerdict inactive =
                    UmlGpuCapabilityAdapter.assessRuntime(preLaunch, true, state, zinkReceipt);
            assertFalse(state.name(), inactive.hardwareAccelerated());
            assertEquals("HOST_SUPERVISOR_" + state.name(), inactive.fallbackReason());
        }
        assertFalse(UmlGpuCapabilityAdapter.assessRuntime(
                preLaunch, true, null, zinkReceipt).hardwareAccelerated());
        assertFalse(UmlGpuCapabilityAdapter.assessRuntime(
                null, true, UmlGpuBackendSupervisor.State.RUNNING, zinkReceipt).hardwareAccelerated());
        UmlGpuCapabilityEvaluator.Assessment basic =
                UmlGpuCapabilityEvaluator.evaluatePreLaunch(true, true, true, "basic-3d", true, "");
        UmlGpuCapabilityEvaluator.RuntimeVerdict capped = UmlGpuCapabilityAdapter.assessRuntime(
                basic, true, UmlGpuBackendSupervisor.State.RUNNING, zinkReceipt);
        assertTrue(capped.hardwareAccelerated());
        assertEquals(UmlGpuCapabilityEvaluator.Tier.BASIC_3D, capped.tier());
        assertFalse(capped.productivityGl43OrVk12Ready());

        // Host supervisor crashes into FALLBACK -> stale guest receipt must NOT keep ACTIVE!
        UmlGpuCapabilityEvaluator.RuntimeVerdict crashed =
                UmlGpuCapabilityAdapter.assessRuntime(
                        preLaunch, true, UmlGpuBackendSupervisor.State.FALLBACK, zinkReceipt);
        assertEquals(UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK, crashed.state());
        assertFalse(crashed.hardwareAccelerated());
        assertEquals("HOST_SUPERVISOR_FALLBACK", crashed.fallbackReason());
        assertEquals("2D 回退 (llvmpipe)", crashed.statusBadgeText());

        // Spoofed lavapipe receipt with RUNNING supervisor still falls back honestly.
        UmlGpuRuntimeReceipt lavapipeSpoof =
                UmlGpuRuntimeReceipt.fromJson(
                        "{\"renderer\":\"lavapipe\",\"gl_version\":\"4.5\","
                                + "\"vk_api_version\":\"1.3.255\",\"hardware_accelerated\":true}");
        UmlGpuCapabilityEvaluator.RuntimeVerdict spoofVerdict =
                UmlGpuCapabilityAdapter.assessRuntime(
                        preLaunch, true, UmlGpuBackendSupervisor.State.RUNNING, lavapipeSpoof);
        assertEquals(UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK, spoofVerdict.state());
        assertFalse(spoofVerdict.hardwareAccelerated());
        assertEquals(
                UmlGpuCapabilityEvaluator.FALLBACK_REASON_CPU_SOFTWARE_RENDERER_REJECTED,
                spoofVerdict.fallbackReason());
        assertEquals("2D 回退 (llvmpipe)", spoofVerdict.statusBadgeText());

        // User forced disabled -> DISABLED even when supervisor RUNNING and receipt present.
        UmlGpuCapabilityEvaluator.RuntimeVerdict disabled =
                UmlGpuCapabilityAdapter.assessRuntime(
                        preLaunch, false, UmlGpuBackendSupervisor.State.RUNNING, zinkReceipt);
        assertEquals(UmlGpuCapabilityEvaluator.RuntimeState.DISABLED, disabled.state());
        assertFalse(disabled.hardwareAccelerated());
        assertEquals(
                UmlGpuCapabilityEvaluator.FALLBACK_REASON_USER_DISABLED,
                disabled.fallbackReason());
    }
}
