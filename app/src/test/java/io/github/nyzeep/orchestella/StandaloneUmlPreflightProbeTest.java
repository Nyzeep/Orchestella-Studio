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
    public void fullProfileVersionsNeedAssemblyToolsAndSystemdBootstrapBeforeCreation() {
        for (var entry : UmlDistroCapabilityCatalog.VersionedInstall.values()) {
            assertTrue(StandaloneUmlPreflightProbe.creationBlocker(entry, name -> false).contains("装配"));
            assertEquals(entry == UmlDistroCapabilityCatalog.VersionedInstall.VOID_MUSL,
                    StandaloneUmlPreflightProbe.creationBlocker(entry, "initramfs.cpio.gz"::equals) == null);
            assertEquals(null, StandaloneUmlPreflightProbe.creationBlocker(entry, name -> true));
            assertFalse(entry.availableInBuild(false, false, true));
            assertFalse(entry.availableInBuild(true, true, false));
            assertEquals(entry != UmlDistroCapabilityCatalog.VersionedInstall.VOID_MUSL,
                    entry.availableInBuild(true, false, false));
            assertEquals(entry.seed().version(),
                    UmlInstanceLauncher.resolveDistroVersionOrNull(entry.seed().rootfsFileName()));
        }
    }

    @Test
    public void nixosTrialIsNeverAnInstallSeedEvenInDistroQa() {
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(
                true, "io.github.nyzeep.orchestella.qa.w0211", "nixos", "26.11"));
        assertEquals(null, UmlDistroCapabilityCatalog.versionedSeed("nixos", "26.11"));
        assertFalse(UmlDistroCapabilityCatalog.evaluate("nixos", "26.11",
                UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64).isCreatable());
    }

    @Test
    public void voidRequiresAnIsolatedChannelAndThePinnedRunitAgent() throws Exception {
        String app = "io.github.nyzeep.orchestella.qa.w0211";
        assertTrue(StandaloneUmlPreflightProbe.allowsDistroValidation(true, app, "void", "20250202-musl"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(false, app, "void", "20250202-musl"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, app, "void", "20250202-glibc"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(true, app, "ubuntu", "26.04.2"));
        var root = tmp.newFolder().toPath();
        assertFalse(StandaloneUmlPreflightProbe.hasVoidAgent(root));
        Files.write(Files.createDirectory(root.resolve("distro-inputs")).resolve("void-runit-agent"),
                new byte[663560]);
        assertFalse(StandaloneUmlPreflightProbe.hasVoidAgent(root));
        var seed = UmlDistroCapabilityCatalog.VersionedInstall.VOID_MUSL.verdict();
        Files.write(Files.createDirectory(root.resolve("uml-rootfs")).resolve(seed.expectedFileName()), new byte[1]);
        assertEquals(UmlKernelAssets.StagedSeedStatus.NOT_STAGED,
                UmlKernelAssets.probeStagedDistroSeed(root, seed).status());
        var imported = Files.write(root.resolve("distro-inputs").resolve(seed.expectedFileName()), new byte[2]);
        assertEquals(imported, UmlKernelAssets.probeStagedDistroSeed(root, seed).file());
        assertEquals("", FirstBootProvisionPipeline.generateScriptForDistro("void"));
        assertEquals("void", UmlInstanceLauncher.resolveDistroIdOrNull("void-aarch64-musl-ROOTFS-20250202.tar.xz"));
    }

    @Test
    public void umlApiFloorDoesNotChangeQemuCompatibility() {
        for (int api : new int[] {26, 27, 28, 29}) {
            assertTrue(StandaloneUmlPreflightProbe.hostRestriction(api, true).contains("API 30"));
            var device = new io.github.nyzeep.orchestella.runtime.capability.DeviceCapabilityEvaluator.DeviceProfile(
                    api, java.util.List.of("arm64-v8a"), 4L << 30, false);
            assertTrue(io.github.nyzeep.orchestella.runtime.capability.DeviceCapabilityEvaluator
                    .evaluate(device).canCreateFullLinuxInstance());
        }
        assertEquals(null, StandaloneUmlPreflightProbe.hostRestriction(30, true));
        assertEquals(null, StandaloneUmlPreflightProbe.hostRestriction(36, true));
        assertTrue(StandaloneUmlPreflightProbe.hostRestriction(30, false).contains("物理设备"));
    }

    @Test
    public void installedProfilesRequireEachProfilePairAndBothNetworkHelpers() {
        var intact = StandaloneUmlPreflightProbe.installedProfiles(null, true, true, name -> true);
        assertTrue(intact.fast() && intact.full());
        var fastOnly = StandaloneUmlPreflightProbe.installedProfiles(
                null, true, true, name -> !name.equals("libuml_stub_full.so"));
        assertTrue(fastOnly.fast());
        assertFalse(fastOnly.full());
        var fullOnly = StandaloneUmlPreflightProbe.installedProfiles(
                null, false, true, name -> true);
        assertFalse(fullOnly.fast());
        assertTrue(fullOnly.full());
        for (String helper : java.util.List.of("libuml_net.so", "libuml_passt.so")) {
            var broken = StandaloneUmlPreflightProbe.installedProfiles(
                    null, true, true, name -> !name.equals(helper));
            assertFalse(broken.fast() || broken.full());
        }
    }

    @Test
    public void hostPageProbeDoesNotInvent4kWhenSysconfFails() {
        assertEquals(-1, StandaloneUmlPreflightProbe.detectHostPageSizeBytes(() -> {
            throw new IllegalStateException("sysconf failure");
        }));
        assertEquals(-1, StandaloneUmlPreflightProbe.detectHostPageSizeBytes(() -> 0L));
        assertEquals(-1, StandaloneUmlPreflightProbe.detectHostPageSizeBytes(() -> -1L));
        assertEquals(-1, StandaloneUmlPreflightProbe.detectHostPageSizeBytes(() -> (long) Integer.MAX_VALUE + 1L));
        assertEquals(2048, StandaloneUmlPreflightProbe.detectHostPageSizeBytes(() -> 2048L));
        assertEquals(4096, StandaloneUmlPreflightProbe.detectHostPageSizeBytes(() -> 4096L));
        assertEquals(16384, StandaloneUmlPreflightProbe.detectHostPageSizeBytes(() -> 16384L));
    }

    @Test
    public void only4kCanBePublicAnd16kCanBeIsolatedValidationOnly() {
        assertTrue(StandaloneUmlPreflightProbe.allowsHostPageSize(4096L, false));
        assertTrue(StandaloneUmlPreflightProbe.allowsHostPageSize(4096L, true));
        assertFalse(StandaloneUmlPreflightProbe.allowsHostPageSize(16384L, false));
        assertTrue(StandaloneUmlPreflightProbe.allowsHostPageSize(16384L, true));
        for (long size : new long[] {-1L, 0L, 2048L, 8192L, 65536L}) {
            assertFalse(StandaloneUmlPreflightProbe.allowsHostPageSize(size, false));
            assertFalse(StandaloneUmlPreflightProbe.allowsHostPageSize(size, true));
        }
    }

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
    public void publicFastProfileRequiresVerifiedPairAndSeedOnlyOnFirstBoot() throws IOException {
        File libs = tmp.newFolder("fast-public");
        File kernel = new File(libs, "libuml_kernel.so");
        File stub = new File(libs, "libuml_stub.so");
        Files.write(kernel.toPath(), "fast-k".getBytes(StandardCharsets.UTF_8));
        Files.write(stub.toPath(), "fast-s".getBytes(StandardCharsets.UTF_8));
        assertTrue(kernel.setExecutable(true));
        assertTrue(stub.setExecutable(true));
        var pins = Map.of(kernel.getName(), UmlKernelAssets.sha256Hex(kernel),
                stub.getName(), UmlKernelAssets.sha256Hex(stub));
        var fast = UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64;
        assertEquals(ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
                StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                        fast, "alpine", 4096, libs, pins, pins, false, false, false).status());
        assertEquals(ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.ASSETS_MISSING,
                StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                        fast, "alpine", 4096, libs, pins, pins, false, true, false).status());
        assertEquals(ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.UNSUPPORTED_HOST_PAGE_SIZE,
                StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                        fast, "alpine", 16384, libs, pins, pins, true, true, false).status());
        Files.write(kernel.toPath(), "tampered".getBytes(StandardCharsets.UTF_8));
        assertEquals(ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.ASSETS_MISSING,
                StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                        fast, "alpine", 4096, libs, pins, pins, true, true, false).status());
    }

    @Test
    public void fullProfilePreflightAllowsVerified4kPublicAndRefuses16kOrQaCandidates() throws IOException {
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

        // 1. 4 KB public build admits verified CREATABLE Debian 13 full-profile.
        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight public4kDebian =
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
                ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
                public4kDebian.status());

        // 2. 16 KB public build remains fail-closed even for verified distros.
        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight public16kDebian =
                StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        "debian",
                        16384,
                        libDir,
                        pins,
                        pins,
                        true,
                        false,
                        false);
        assertEquals(
                ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.UNSUPPORTED_HOST_PAGE_SIZE,
                public16kDebian.status());
        assertTrue(public16kDebian.detail().contains("16 KB"));

        // 3. QA_CANDIDATE distros (e.g. arch) remain restricted to isolated QA even on 4 KB.
        ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight public4kArch =
                StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        "arch",
                        4096,
                        libDir,
                        pins,
                        pins,
                        true,
                        false,
                        false);
        assertEquals(
                ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.UNAVAILABLE,
                public4kArch.status());
        assertTrue(public4kArch.detail().contains("QA"));

        for (String selector : java.util.List.of("ubuntu-26.04", "fedora-45")) {
            var full = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64;
            for (int page : new int[] {-1, 0, 4096, 8192, 16384}) {
                var check = StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                        full, selector, page, libDir, pins, pins, true, true, false);
                assertEquals(page == 4096, check.status() ==
                        ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY);
            }
            assertEquals(ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.ASSETS_MISSING,
                    StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                            full, selector, 4096, libDir, pins, pins, false, true, false).status());
            assertEquals(ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
                    StandaloneUmlPreflightProbe.evaluateDistroProfilePreflight(
                            full, selector, 4096, libDir, pins, pins, false, false, false).status());
        }

        // The QA override remains specific to the designated validation packages.
        assertTrue(StandaloneUmlPreflightProbe.allowsDistroValidation(
                true, "io.github.nyzeep.orchestella.qa.w0211", "ubuntu-26.04"));
        assertTrue(StandaloneUmlPreflightProbe.allowsDistroValidation(
                true, "io.github.nyzeep.orchestella.qa.w0211", "ubuntu", "26.04.1"));
        assertTrue(StandaloneUmlPreflightProbe.allowsDistroValidation(
                true, "io.github.nyzeep.orchestella.qa.w04", "ubuntu-26.04.1"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(
                false, "io.github.nyzeep.orchestella.qa.w0211", "ubuntu-26.04"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(
                true, "io.github.nyzeep.orchestella", "ubuntu-26.04"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(
                true, "io.github.nyzeep.orchestella.qa.w0211", "ubuntu", "24.04"));
        assertFalse(StandaloneUmlPreflightProbe.allowsDistroValidation(
                true, "io.github.nyzeep.orchestella.qa.w0207", "ubuntu-26.04"));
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

        // Unknown values also fail closed, but a failed sysconf is not a known incompatibility.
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
                    badPageSize > 0
                            ? ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.UNSUPPORTED_HOST_PAGE_SIZE
                            : ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.UNAVAILABLE,
                    unsupported.status());
            assertEquals(badPageSize, unsupported.hostPageSizeBytes());
            if (badPageSize <= 0) assertTrue(unsupported.detail().contains("重试"));
        }

        // Repository release evidence keeps 16 KB sign-off false until real physical 16 KB validation.
        assertFalse(UmlReleaseEvidenceCatalog.current().host16kMatrixPassed());
        assertFalse(UmlReleaseEvidenceCatalog.current().verifiedHostPageSizes().contains(16384));
    }
}
