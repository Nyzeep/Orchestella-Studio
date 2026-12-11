package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.runtime.capability.ExecutionStrategyAdmissionEvaluator;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Pure-JVM unit tests for {@link StandaloneUmlPreflightProbe}: verifies bounded timeout
 * classification, failure/incomplete handling, and strict isolation from ride-along face state.
 */
public final class StandaloneUmlPreflightProbeTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void onlyEachDistrosDedicatedQaPackageAllowsCandidateValidation() {
        String rpmQa = "io.github.nyzeep.orchestella.qa.w0208";
        String archQa = "io.github.nyzeep.orchestella.qa.w0207";
        String fedoraQa = "io.github.nyzeep.orchestella.qa.w0209";
        String openSuseQa = "io.github.nyzeep.orchestella.qa.w0210";
        String matrixQa = "io.github.nyzeep.orchestella.qa.w0211";
        assertTrue(StandaloneUmlPreflightProbe.allowsDistroValidation(true, rpmQa, "almalinux"));
        assertTrue(StandaloneUmlPreflightProbe.allowsDistroValidation(true, rpmQa, "rocky"));
        assertTrue(StandaloneUmlPreflightProbe.allowsDistroValidation(true, archQa, "arch"));
        assertTrue(StandaloneUmlPreflightProbe.allowsDistroValidation(true, fedoraQa, "fedora"));
        assertTrue(StandaloneUmlPreflightProbe.allowsDistroValidation(true, openSuseQa, "opensuse"));
        for (String candidate : java.util.List.of("arch", "almalinux", "rocky", "fedora", "opensuse")) {
            assertTrue(StandaloneUmlPreflightProbe.allowsDistroValidation(true, matrixQa, candidate));
            assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(false, matrixQa, candidate));
            assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, matrixQa + ".test", candidate));
        }
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, matrixQa, "gentoo"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, rpmQa, "arch"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, archQa, "rocky"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, rpmQa, "fedora"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, fedoraQa, "rocky"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, fedoraQa, "arch"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, rpmQa, "opensuse"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, fedoraQa, "opensuse"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, archQa, "opensuse"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, openSuseQa, "fedora"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, openSuseQa, "rocky"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, openSuseQa, "arch"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, rpmQa + ".test", "rocky"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, fedoraQa + ".test", "fedora"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, openSuseQa + ".test", "opensuse"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(false, rpmQa, "rocky"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(false, fedoraQa, "fedora"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(false, openSuseQa, "opensuse"));
    }

    @Test
    public void wave03QaCanResumeWave02CandidatesWithoutOpeningOtherChannels() {
        String wave03Qa = "io.github.nyzeep.orchestella.qa.w03";
        for (String candidate : java.util.List.of("arch", "almalinux", "rocky", "fedora", "opensuse")) {
            assertTrue(candidate, StandaloneUmlPreflightProbe.allowsDistroValidation(true, wave03Qa, candidate));
            assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(false, wave03Qa, candidate));
            assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, wave03Qa + ".test", candidate));
            assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(
                    true, "io.github.nyzeep.orchestella", candidate));
            assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(
                    true, "io.github.nyzeep.orchestella.dev", candidate));
        }
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, wave03Qa, "gentoo"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, wave03Qa, null));
    }

    @Test
    public void wave04QaCanResumeWave02CandidatesWithoutOpeningOtherChannels() {
        String wave04Qa = "io.github.nyzeep.orchestella.qa.w04";
        for (String candidate : java.util.List.of("arch", "almalinux", "rocky", "fedora", "opensuse")) {
            assertTrue(candidate, StandaloneUmlPreflightProbe.allowsDistroValidation(true, wave04Qa, candidate));
            assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(false, wave04Qa, candidate));
            assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, wave04Qa + ".test", candidate));
        }
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, wave04Qa, "gentoo"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, wave04Qa, null));
    }

    @Test
    public void returnsReadyWhenCheckSucceedsWithinTimeout() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        StandaloneUmlPreflightProbe probe = new StandaloneUmlPreflightProbe(
                () -> {
                    clock.addAndGet(15_000_000L);
                    return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                            ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
                            4096,
                            15L,
                            "4 KB host & bundled UML assets verified");
                },
                500L,
                clock::get);

        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight result = probe.probe();
        assertEquals(ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY, result.status());
        assertEquals(4096, result.hostPageSizeBytes());
        assertTrue(result.elapsedMs() >= 15L);
    }

    @Test
    public void returnsTimedOutWhenCheckExceedsBoundedTimeout() {
        StandaloneUmlPreflightProbe probe = new StandaloneUmlPreflightProbe(
                () -> {
                    Thread.sleep(2_000L);
                    return new ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                            ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
                            4096,
                            2_000L,
                            "too slow");
                },
                50L,
                System::nanoTime);

        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight result = probe.probe();
        assertEquals(ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.TIMED_OUT, result.status());
        assertTrue(result.detail().contains("超时"));
    }

    @Test
    public void returnsIncompleteWhenCheckThrowsAndIgnoresRideAlongFaceState() {
        // Even if ride-along compile face were active or idle, standalone preflight only reflects its own probe.
        StandaloneUmlPreflightProbe probe = new StandaloneUmlPreflightProbe(
                () -> {
                    throw new IllegalStateException("sysconf unavailable");
                },
                500L,
                System::nanoTime);

        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight result = probe.probe();
        assertEquals(ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.INCOMPLETE, result.status());
        assertTrue(result.detail().contains("sysconf unavailable"));
    }

    @Test
    public void fullProfilePreflightRefusesFastOnlyPayloadWithExplicitProfileMismatchCode()
            throws IOException {
        File libDir = tmp.newFolder("preflight-full-mismatch");
        File fastKernel = new File(libDir, "libuml_kernel.so");
        File fastStub = new File(libDir, "libuml_stub.so");
        Files.write(fastKernel.toPath(), "fast-k".getBytes(StandardCharsets.UTF_8));
        Files.write(fastStub.toPath(), "fast-s".getBytes(StandardCharsets.UTF_8));
        assertTrue(fastKernel.setExecutable(true));
        assertTrue(fastStub.setExecutable(true));

        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight result =
                StandaloneUmlPreflightProbe.evaluateProfilePreflight(
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        4096,
                        libDir,
                        Map.of(),
                        Map.of(
                                "libuml_kernel_full.so", "a".repeat(64),
                                "libuml_stub_full.so", "b".repeat(64)),
                        true);

        assertEquals(
                ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.ASSETS_MISSING,
                result.status());
        assertTrue(result.detail().contains("PROFILE_MISMATCH"));
    }

    @Test
    public void fullProfilePreflightReturnsReadyWhenFullAssetsAndRootfsAreValid()
            throws IOException {
        File libDir = tmp.newFolder("preflight-full-ok");
        File fullKernel = new File(libDir, "libuml_kernel_full.so");
        File fullStub = new File(libDir, "libuml_stub_full.so");
        Files.write(fullKernel.toPath(), "full-k".getBytes(StandardCharsets.UTF_8));
        Files.write(fullStub.toPath(), "full-s".getBytes(StandardCharsets.UTF_8));
        assertTrue(fullKernel.setExecutable(true));
        assertTrue(fullStub.setExecutable(true));
        Map<String, String> pins = Map.of(
                "libuml_kernel_full.so", UmlKernelAssets.sha256Hex(fullKernel),
                "libuml_stub_full.so", UmlKernelAssets.sha256Hex(fullStub));

        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight result =
                StandaloneUmlPreflightProbe.evaluateProfilePreflight(
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        4096,
                        libDir,
                        pins,
                        pins,
                        true);

        assertEquals(
                ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
                result.status());
        assertTrue(result.detail().contains("full-smp-arm64"));
    }

    @Test
    public void debianFullProfilePreflightRequiresDebianSeedAndRejectsFastProfile()
            throws IOException {
        File libDir = tmp.newFolder("preflight-debian-libs");
        File fullKernel = new File(libDir, "libuml_kernel_full.so");
        File fullStub = new File(libDir, "libuml_stub_full.so");
        Files.write(fullKernel.toPath(), "full-k".getBytes(StandardCharsets.UTF_8));
        Files.write(fullStub.toPath(), "full-s".getBytes(StandardCharsets.UTF_8));
        assertTrue(fullKernel.setExecutable(true));
        assertTrue(fullStub.setExecutable(true));
        Map<String, String> pins = Map.of(
                "libuml_kernel_full.so", UmlKernelAssets.sha256Hex(fullKernel),
                "libuml_stub_full.so", UmlKernelAssets.sha256Hex(fullStub));

        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight missingSeed =
                StandaloneUmlPreflightProbe.evaluateProfilePreflight(
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        4096,
                        libDir,
                        pins,
                        pins,
                        false);
        assertEquals(
                ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.ASSETS_MISSING,
                missingSeed.status());

        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight fastDebian =
                StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                        UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
                        "debian",
                        4096,
                        libDir,
                        pins,
                        pins,
                        true);
        assertEquals(
                ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.ASSETS_MISSING,
                fastDebian.status());

        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight fullDebian =
                StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        "debian",
                        4096,
                        libDir,
                        pins,
                        pins,
                        true);
        assertEquals(
                ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
                fullDebian.status());
    }

    @Test
    public void assembledExistingVolumePreflightSucceedsWithoutRootfsSeed() throws IOException {
        File libDir = tmp.newFolder("preflight-assembled-no-seed");
        File fullKernel = new File(libDir, "libuml_kernel_full.so");
        File fullStub = new File(libDir, "libuml_stub_full.so");
        Files.write(fullKernel.toPath(), "full-k".getBytes(StandardCharsets.UTF_8));
        Files.write(fullStub.toPath(), "full-s".getBytes(StandardCharsets.UTF_8));
        assertTrue(fullKernel.setExecutable(true));
        assertTrue(fullStub.setExecutable(true));
        Map<String, String> pins = Map.of(
                "libuml_kernel_full.so", UmlKernelAssets.sha256Hex(fullKernel),
                "libuml_stub_full.so", UmlKernelAssets.sha256Hex(fullStub));

        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight result =
                StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        "debian",
                        4096,
                        libDir,
                        pins,
                        pins,
                        false,
                        false,
                        true);
        assertEquals(
                ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
                result.status());
    }

    @Test
    public void fullProfilePreflightRefusesOutsideIsolatedQaChannel() throws IOException {
        File libDir = tmp.newFolder("preflight-non-qa");
        File fullKernel = new File(libDir, "libuml_kernel_full.so");
        File fullStub = new File(libDir, "libuml_stub_full.so");
        Files.write(fullKernel.toPath(), "full-k".getBytes(StandardCharsets.UTF_8));
        Files.write(fullStub.toPath(), "full-s".getBytes(StandardCharsets.UTF_8));
        assertTrue(fullKernel.setExecutable(true));
        assertTrue(fullStub.setExecutable(true));
        Map<String, String> pins = Map.of(
                "libuml_kernel_full.so", UmlKernelAssets.sha256Hex(fullKernel),
                "libuml_stub_full.so", UmlKernelAssets.sha256Hex(fullStub));

        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight result =
                StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        "debian",
                        4096,
                        libDir,
                        pins,
                        pins,
                        true,
                        false,
                        false);
        assertEquals(
                ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.UNAVAILABLE,
                result.status());
        assertTrue(result.detail().contains("QA"));
    }

    @Test
    public void assembledExistingVolumeStillRefusesMissingOrTamperedFullKernelOrStub()
            throws IOException {
        File libDir = tmp.newFolder("preflight-assembled-tampered");
        File fullKernel = new File(libDir, "libuml_kernel_full.so");
        File fullStub = new File(libDir, "libuml_stub_full.so");
        Files.write(fullKernel.toPath(), "full-k".getBytes(StandardCharsets.UTF_8));
        Files.write(fullStub.toPath(), "tampered-stub".getBytes(StandardCharsets.UTF_8));
        assertTrue(fullKernel.setExecutable(true));
        assertTrue(fullStub.setExecutable(true));
        Map<String, String> pins = Map.of(
                "libuml_kernel_full.so", UmlKernelAssets.sha256Hex(fullKernel),
                "libuml_stub_full.so", "b".repeat(64));

        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight badStub =
                StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        "debian",
                        4096,
                        libDir,
                        pins,
                        pins,
                        false,
                        false,
                        true);
        assertEquals(
                ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.ASSETS_MISSING,
                badStub.status());
        assertTrue(badStub.detail().contains("STUB_CONFIG_MISMATCH"));
    }

    @Test
    public void handles16kbAndUnsupportedHostPageSizesWithHonestStatus() throws IOException {
        File libDir = tmp.newFolder("preflight-16kb");
        File fullKernel = new File(libDir, "libuml_kernel_full.so");
        File fullStub = new File(libDir, "libuml_stub_full.so");
        Files.write(fullKernel.toPath(), "full-k".getBytes(StandardCharsets.UTF_8));
        Files.write(fullStub.toPath(), "full-s".getBytes(StandardCharsets.UTF_8));
        assertTrue(fullKernel.setExecutable(true));
        assertTrue(fullStub.setExecutable(true));
        Map<String, String> pins = Map.of(
                "libuml_kernel_full.so", UmlKernelAssets.sha256Hex(fullKernel),
                "libuml_stub_full.so", UmlKernelAssets.sha256Hex(fullStub));

        // 16384 is recognized as a valid Android page size for Debian/Ubuntu preflight probe,
        // while 4 KB-only candidate distros (e.g. arch) refuse 16384 explicitly.
        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight debian16k =
                StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        "debian",
                        16384,
                        libDir,
                        pins,
                        pins,
                        true);
        assertEquals(
                ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
                debian16k.status());
        assertEquals(16384, debian16k.hostPageSizeBytes());

        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight arch16k =
                StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        "arch",
                        16384,
                        libDir,
                        pins,
                        pins,
                        true,
                        true,
                        true);
        assertEquals(16384, arch16k.hostPageSizeBytes());
        assertEquals(
                ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.ASSETS_MISSING,
                arch16k.status());

        // Non-standard page sizes (8192, -1, 0) fail closed with UNSUPPORTED_HOST_PAGE_SIZE.
        for (int badPageSize : new int[] {8192, -1, 0}) {
            ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight unsupported =
                    StandaloneUmlPreflightProbe.evaluateProfilePreflight(
                            UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                            badPageSize,
                            libDir,
                            pins,
                            pins,
                            true);
            assertEquals(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus
                            .UNSUPPORTED_HOST_PAGE_SIZE,
                    unsupported.status());
            assertEquals(badPageSize, unsupported.hostPageSizeBytes());
        }

        // Repository release evidence keeps 16 KB sign-off false until real physical 16 KB validation.
        assertFalse(UmlReleaseEvidenceCatalog.current().host16kMatrixPassed());
        assertFalse(UmlReleaseEvidenceCatalog.current().verifiedHostPageSizes().contains(16384));
    }
}
