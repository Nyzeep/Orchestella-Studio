package io.github.nyzeep.orchestella.runtime.engineuml;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

public final class UmlDistroCapabilityCatalogTest {

    @Test
    public void alpineIsCreatableOnFastUpArm64WithExactPinnedEntry() throws Exception {
        UmlDistroCapabilityCatalog.DistroGateVerdict verdict =
                UmlDistroCapabilityCatalog.evaluate(
                        "alpine", UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);

        assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.CREATABLE, verdict.status());
        assertEquals("alpine", verdict.distroId());
        assertEquals("3.22.2", verdict.version());
        assertEquals("alpine-minirootfs-3.22.2-aarch64.tar.gz", verdict.expectedFileName());
        assertEquals(
                "6bf491907b705caa5fc65773fbbc1d0954530b6c455d4446f670a4c1fdcea489",
                verdict.expectedSha256());
        assertEquals(3_981_043L, verdict.expectedSizeBytes());
        assertTrue(verdict.missingRequirements().isEmpty());

        UmlDistroCapabilityCatalog.DistroGateVerdict required =
                UmlDistroCapabilityCatalog.requireCreatable(
                        "ALPINE", UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);
        assertEquals(verdict, required);
    }

    @Test
    public void debian13IsRefusedWithSystemdAndCgroupRequirements() {
        UmlDistroCapabilityCatalog.DistroGateVerdict verdict =
                UmlDistroCapabilityCatalog.evaluate(
                        "debian", UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);

        assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.REFUSED, verdict.status());
        assertEquals("debian", verdict.distroId());
        assertEquals("13", verdict.version());
        assertEquals("debian-13-rootfs.tar.xz", verdict.expectedFileName());
        assertEquals(
                "e4d504e13e43a384227639b74391ef164a67d916aa8f8a9871ecd73dc577db91",
                verdict.expectedSha256());
        assertEquals(90_346_224L, verdict.expectedSizeBytes());
        assertTrue(
                verdict.missingRequirements()
                        .containsAll(
                                List.of(
                                        UmlDistroCapabilityCatalog.KernelRequirementGap
                                                .MISSING_CGROUP_MEMCG,
                                        UmlDistroCapabilityCatalog.KernelRequirementGap
                                                .MISSING_CGROUP_PIDS,
                                        UmlDistroCapabilityCatalog.KernelRequirementGap
                                                .MISSING_USER_NS,
                                        UmlDistroCapabilityCatalog.KernelRequirementGap
                                                .MISSING_PID_NS,
                                        UmlDistroCapabilityCatalog.KernelRequirementGap
                                                .MISSING_AUTOFS_FS,
                                        UmlDistroCapabilityCatalog.KernelRequirementGap
                                                .MISSING_BPF_SYSCALL,
                                        UmlDistroCapabilityCatalog.KernelRequirementGap
                                                .MISSING_PSI,
                                        UmlDistroCapabilityCatalog.KernelRequirementGap
                                                .MISSING_BUSYBOX_INIT_CONTRACT)));

        UmlDistroCapabilityCatalog.DistroNotCreatableException ex =
                assertThrows(
                        UmlDistroCapabilityCatalog.DistroNotCreatableException.class,
                        () ->
                                UmlDistroCapabilityCatalog.requireCreatable(
                                        "debian",
                                        UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64));
        assertEquals(verdict, ex.verdict());
        assertFalse(ex.getMessage().isBlank());
    }

    @Test
    public void archIsRefusedWithLandlockAndSystemdGaps() {
        UmlDistroCapabilityCatalog.DistroGateVerdict verdict =
                UmlDistroCapabilityCatalog.evaluate(
                        "arch", UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);

        assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.REFUSED, verdict.status());
        assertEquals("arch", verdict.distroId());
        assertEquals("rolling", verdict.version());
        assertEquals("ArchLinuxARM-aarch64-latest.tar.gz", verdict.expectedFileName());
        assertEquals(
                "42a4eeaa038994ffd31fa173256ef2f0ef511358eeb41b9ea1f8626391b9b319",
                verdict.expectedSha256());
        assertEquals(829_367_415L, verdict.expectedSizeBytes());
        assertTrue(
                verdict.missingRequirements()
                        .contains(
                                UmlDistroCapabilityCatalog.KernelRequirementGap
                                        .MISSING_SECURITY_LANDLOCK));
        assertTrue(
                verdict.missingRequirements()
                        .contains(
                                UmlDistroCapabilityCatalog.KernelRequirementGap
                                        .MISSING_CGROUP_PIDS));
        assertThrows(
                UmlDistroCapabilityCatalog.DistroNotCreatableException.class,
                () ->
                        UmlDistroCapabilityCatalog.requireCreatable(
                                "arch", UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64));
    }

    @Test
    public void unverifiedOrUnknownDistrosAreRefused() {
        for (String id : List.of("fedora", "opensuse", "almalinux", "rocky", "gentoo")) {
            UmlDistroCapabilityCatalog.DistroGateVerdict verdict =
                    UmlDistroCapabilityCatalog.evaluate(
                            id, UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);
            assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.REFUSED, verdict.status());
            assertTrue(
                    verdict.missingRequirements()
                            .contains(
                                    UmlDistroCapabilityCatalog.KernelRequirementGap
                                            .UNVERIFIED_ON_PROFILE));
        }
    }

    @Test
    public void ubuntu2404IsRefusedOnFastProfileAndCreatableOnFullSmpProfile() throws Exception {
        UmlDistroCapabilityCatalog.DistroGateVerdict fast =
                UmlDistroCapabilityCatalog.evaluate(
                        "ubuntu", UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);
        assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.REFUSED, fast.status());
        assertEquals("ubuntu", fast.distroId());
        assertEquals("24.04", fast.version());
        assertEquals("ubuntu-24.04.5-uml-arm64-rootfs.tar.gz", fast.expectedFileName());
        assertEquals(
                "73fc53a8659b8afddd6d7d095798ea69ec61b157def404fd518fbba4ff5fa6b7",
                fast.expectedSha256());
        assertEquals(50_108_016L, fast.expectedSizeBytes());
        assertTrue(
                fast.missingRequirements()
                        .containsAll(
                                List.of(
                                        UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_CGROUP_MEMCG,
                                        UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_CGROUP_PIDS,
                                        UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_USER_NS,
                                        UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_PID_NS,
                                        UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_BUSYBOX_INIT_CONTRACT)));

        UmlDistroCapabilityCatalog.DistroGateVerdict full =
                UmlDistroCapabilityCatalog.requireCreatable(
                        "ubuntu", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.CREATABLE, full.status());
        assertEquals("ubuntu-24.04.5-uml-arm64-rootfs.tar.gz", full.expectedFileName());
        assertTrue(full.missingRequirements().isEmpty());

        UmlDistroRuntimeProfile runtime =
                UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                        "ubuntu", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        assertEquals(UmlDistroRuntimeProfile.ArchiveFormat.TAR_GZ, runtime.archiveFormat());
        assertTrue(runtime.archiveFormat().matchesFileName("ubuntu-24.04.5-uml-arm64-rootfs.tar.gz"));
        assertFalse(runtime.archiveFormat().matchesFileName("ubuntu-24.04.5-uml-arm64-rootfs.tar.xz"));
        assertTrue(runtime.usesNativeSystemdInit());
        assertEquals("/sbin/init", runtime.nativeInitPath());
        assertTrue(runtime.requiresGuestAgent());
        assertEquals("qa-uml-ubuntu", runtime.defaultQaHostname());
        assertEquals(768, runtime.provisionMemMb());
        assertEquals(
                UmlInstanceRootfsProvisioner.DEFAULT_DEBIAN_PROVISION_TIMEOUT_MS,
                runtime.provisionTimeoutMs());
        assertTrue(runtime.requiresIsolatedQaChannel());
        assertTrue(
                UmlDistroCapabilityCatalog.listKnownForProfile(
                                UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64)
                        .stream()
                        .anyMatch(v -> "ubuntu".equals(v.distroId()) && v.isCreatable()));
    }

    @Test
    public void fullSmpArm64SupportsAlpineAndDebianAndIdentifiesTheArchQaCandidate()
            throws Exception {
        UmlDistroCapabilityCatalog.DistroGateVerdict alpine =
                UmlDistroCapabilityCatalog.requireCreatable(
                        "alpine", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.CREATABLE, alpine.status());
        assertEquals("alpine-minirootfs-3.22.2-aarch64.tar.gz", alpine.expectedFileName());
        assertTrue(alpine.missingRequirements().isEmpty());

        UmlDistroCapabilityCatalog.DistroGateVerdict debian =
                UmlDistroCapabilityCatalog.requireCreatable(
                        "debian", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.CREATABLE, debian.status());
        assertEquals("debian-13-rootfs.tar.xz", debian.expectedFileName());
        assertEquals(
                "e4d504e13e43a384227639b74391ef164a67d916aa8f8a9871ecd73dc577db91",
                debian.expectedSha256());
        assertEquals(90_346_224L, debian.expectedSizeBytes());
        assertTrue(debian.missingRequirements().isEmpty());

        UmlDistroCapabilityCatalog.DistroGateVerdict arch =
                UmlDistroCapabilityCatalog.evaluate(
                        "arch", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.QA_CANDIDATE, arch.status());
        assertEquals("2026-10", arch.signedSnapshot().id());
        assertFalse(arch.canRunInQa(false));
        assertTrue(arch.canRunInQa(true));
        assertTrue(arch.allowsHostPageSize(4096));
        assertFalse(arch.allowsHostPageSize(16384));
        assertFalse(arch.isCreatable());
        assertThrows(
                UmlDistroCapabilityCatalog.DistroNotCreatableException.class,
                () -> UmlDistroCapabilityCatalog.requireCreatable("arch", arch.profile()));
        assertEquals(
                List.of(UmlDistroCapabilityCatalog.KernelRequirementGap.UNVERIFIED_ON_PROFILE),
                arch.missingRequirements());
    }

    @Test
    public void resolveRuntimeProfileConvergesInitArchiveResourcesAndQaChannelRules() {
        UmlDistroRuntimeProfile alpineFast =
                UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                        "alpine", UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);
        assertEquals("alpine", alpineFast.distroId());
        assertEquals("3.22.2", alpineFast.version());
        assertEquals("aarch64", alpineFast.architecture());
        assertEquals("fast-up-arm64", alpineFast.profileDescriptor().profileId());
        assertEquals(UmlDistroRuntimeProfile.ArchiveFormat.TAR_GZ, alpineFast.archiveFormat());
        assertTrue(alpineFast.archiveFormat().matchesFileName("alpine-minirootfs-3.22.2-aarch64.tar.gz"));
        assertFalse(alpineFast.usesNativeSystemdInit());
        assertEquals(null, alpineFast.nativeInitPath());
        assertEquals("qa-uml-alpine", alpineFast.defaultQaHostname());
        assertEquals(UmlLaunchSpec.DEFAULT_MEMORY_MB, alpineFast.provisionMemMb());
        assertEquals(UmlInstanceRootfsProvisioner.DEFAULT_PROVISION_TIMEOUT_MS, alpineFast.provisionTimeoutMs());
        assertFalse(alpineFast.requiresIsolatedQaChannel());
        assertTrue(alpineFast.verdict().isCreatable());

        UmlDistroRuntimeProfile debianFull =
                UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                        "debian", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        assertEquals("debian", debianFull.distroId());
        assertEquals("13", debianFull.version());
        assertEquals("aarch64", debianFull.architecture());
        assertEquals("full-smp-arm64", debianFull.profileDescriptor().profileId());
        assertEquals(UmlDistroRuntimeProfile.ArchiveFormat.TAR_XZ, debianFull.archiveFormat());
        assertTrue(debianFull.archiveFormat().matchesFileName("debian-13-rootfs.tar.xz"));
        assertTrue(debianFull.usesNativeSystemdInit());
        assertEquals("/sbin/init", debianFull.nativeInitPath());
        assertEquals("qa-uml-debian", debianFull.defaultQaHostname());
        assertEquals(768, debianFull.provisionMemMb());
        assertEquals(
                UmlInstanceRootfsProvisioner.DEFAULT_DEBIAN_PROVISION_TIMEOUT_MS,
                debianFull.provisionTimeoutMs());
        assertTrue(debianFull.requiresIsolatedQaChannel());
        assertTrue(debianFull.verdict().isCreatable());

        UmlDistroRuntimeProfile debianFast =
                UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                        "debian", UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);
        assertFalse(debianFast.verdict().isCreatable());
        assertEquals("/sbin/init", debianFast.nativeInitPath());
    }

    @Test
    public void alpinePackageManagerSpecDistinguishesAlpineApkFromAndroidApkOnBothProfiles() {
        UmlDistroRuntimeProfile fast = UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                "alpine", UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);
        UmlDistroRuntimeProfile full = UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                "alpine", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);

        for (UmlDistroRuntimeProfile profile : List.of(fast, full)) {
            assertEquals("3.22.2", profile.version());
            assertEquals("alpine-minirootfs-3.22.2-aarch64.tar.gz", profile.verdict().expectedFileName());
            assertEquals(
                    "6bf491907b705caa5fc65773fbbc1d0954530b6c455d4446f670a4c1fdcea489",
                    profile.verdict().expectedSha256());
            assertEquals(3_981_043L, profile.verdict().expectedSizeBytes());
            assertEquals("/um-command.sh", profile.markerInitPath());
            assertFalse(profile.usesNativeSystemdInit());
            assertTrue(profile.verdict().summary().contains("Alpine apk"));
            assertTrue(profile.verdict().summary().contains("non-OpenRC"));
            assertFalse(profile.verdict().summary().contains("Android APK"));

            UmlDistroCapabilityCatalog.PackageManagerSpec pm = profile.packageManagerSpec();
            assertEquals("alpine-apk", pm.id());
            assertEquals("apk", pm.commandName());
            assertEquals("Alpine apk (apk-tools)", pm.displayLabel());
            assertEquals("/etc/apk/repositories", pm.configPath());
            assertEquals("https://dl-cdn.alpinelinux.org/alpine/v3.22/main", pm.expectedPrimaryRepository());
            assertTrue(pm.defaultSignatureVerificationRequired());
        }
        assertFalse(fast.requiresIsolatedQaChannel());
        assertTrue(full.requiresIsolatedQaChannel());
        // Unverified UML distros must not enter the verified package manager matrix.
        assertEquals(null, UmlDistroCapabilityCatalog.packageManagerSpecFor("arch"));
    }
}
