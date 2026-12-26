package io.github.nyzeep.orchestella.runtime.engineuml;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry;
import io.github.nyzeep.orchestella.runtime.distro.DistroManifest;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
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
        for (String id : List.of("gentoo", "slackware")) {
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
        assertFalse(runtime.requiresIsolatedQaChannel());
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
        assertFalse(debianFull.requiresIsolatedQaChannel());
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
        assertFalse(full.requiresIsolatedQaChannel());
        // Unverified UML distros must not enter the verified package manager matrix.
        assertEquals(null, UmlDistroCapabilityCatalog.packageManagerSpecFor("arch"));
    }

    @Test
    public void almalinuxAdmitsOnlyTheIsolatedFourKilobyteFullProfileRun() {
        UmlDistroCapabilityCatalog.DistroGateVerdict fast =
                UmlDistroCapabilityCatalog.evaluate(
                        "almalinux", UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);
        assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.REFUSED, fast.status());
        assertTrue(
                fast.missingRequirements()
                        .containsAll(
                                List.of(
                                        UmlDistroCapabilityCatalog.KernelRequirementGap
                                                .MISSING_CGROUP_MEMCG,
                                        UmlDistroCapabilityCatalog.KernelRequirementGap
                                                .MISSING_AUTOFS_FS,
                                        UmlDistroCapabilityCatalog.KernelRequirementGap
                                                .MISSING_SECURITY_SELINUX)));

        UmlDistroCapabilityCatalog.DistroGateVerdict full =
                UmlDistroCapabilityCatalog.evaluate(
                        "almalinux", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.QA_CANDIDATE, full.status());
        assertEquals("9.9", full.version());
        assertEquals(
                "AlmaLinux-9.9-Container-Base-20261116.aarch64-uml-rootfs.tar.gz",
                full.expectedFileName());
        assertEquals(68_561_576L, full.expectedSizeBytes());
        assertEquals(null, full.signedSnapshot());
        assertFalse(full.isCreatable());
        assertFalse(full.canRunInQa(false));
        assertTrue(full.canRunInQa(true));
        assertTrue(full.allowsHostPageSize(4096));
        assertFalse(full.allowsHostPageSize(16384));
        // The full kernel has no SELinux LSM, so the distro default cannot be enforced yet.
        assertTrue(
                full.missingRequirements()
                        .contains(UmlDistroCapabilityCatalog.KernelRequirementGap
                                .MISSING_SECURITY_SELINUX));

        UmlDistroRuntimeProfile profile =
                UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                        "almalinux", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        assertEquals(UmlDistroRuntimeProfile.ArchiveFormat.TAR_GZ, profile.archiveFormat());
        assertTrue(profile.usesNativeSystemdInit());
        assertTrue(profile.requiresGuestAgent());
        assertEquals("/sbin/init", profile.nativeInitPath());
        assertEquals("qa-uml-almalinux", profile.defaultQaHostname());
        assertEquals(768, profile.provisionMemMb());
        assertEquals(
                UmlInstanceRootfsProvisioner.DEFAULT_RPM_PROVISION_TIMEOUT_MS,
                profile.provisionTimeoutMs());
        assertTrue(profile.requiresIsolatedQaChannel());

        UmlDistroCapabilityCatalog.PackageManagerSpec pm = profile.packageManagerSpec();
        assertEquals("almalinux-dnf", pm.id());
        assertEquals("dnf", pm.commandName());
        assertEquals("/etc/dnf/dnf.conf", pm.configPath());
        assertEquals("https://repo.almalinux.org/almalinux/9/BaseOS/aarch64/os/", pm.expectedPrimaryRepository());
        assertTrue(pm.defaultSignatureVerificationRequired());
        assertTrue(UmlDistroCapabilityCatalog.listKnownForProfile(
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64)
                .contains(full));
    }

    @Test
    public void rockyAdmitsOnlyTheIsolatedFourKilobyteFullProfileRunWithDerivedInit() {
        UmlDistroCapabilityCatalog.DistroGateVerdict fast =
                UmlDistroCapabilityCatalog.evaluate(
                        "rocky", UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);
        assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.REFUSED, fast.status());

        UmlDistroCapabilityCatalog.DistroGateVerdict full =
                UmlDistroCapabilityCatalog.evaluate(
                        "rocky", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.QA_CANDIDATE, full.status());
        assertEquals("9.9", full.version());
        assertEquals(
                "Rocky-9.9-20261112.0.aarch64-uml-systemd-rootfs.tar.gz",
                full.expectedFileName());
        assertEquals(75_305_955L, full.expectedSizeBytes());
        assertTrue(full.missingRequirements().contains(
                UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_SECURITY_SELINUX));
        assertFalse(full.canRunInQa(false));
        assertTrue(full.canRunInQa(true));
        assertTrue(full.allowsHostPageSize(4096));
        assertFalse(full.allowsHostPageSize(16384));

        UmlDistroRuntimeProfile profile =
                UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                        "rocky", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        assertEquals("/sbin/init", profile.nativeInitPath());
        assertTrue(profile.usesNativeSystemdInit());
        assertEquals("qa-uml-rocky", profile.defaultQaHostname());
        assertEquals(
                UmlInstanceRootfsProvisioner.DEFAULT_RPM_PROVISION_TIMEOUT_MS,
                profile.provisionTimeoutMs());
        assertEquals("rocky-dnf", profile.packageManagerSpec().id());
        assertEquals(
                "https://dl.rockylinux.org/pub/rocky/9/BaseOS/aarch64/os/",
                profile.packageManagerSpec().expectedPrimaryRepository());
    }

    @Test
    public void fedoraAdmitsOnlyThePinnedFourKilobyteConversionWithDnf5() {
        var profile45 = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64;
        for (String id : List.of("fedora", "fedora-45")) {
            for (String version : List.of("43", "44", "46", "latest", "")) {
                assertFalse(UmlDistroCapabilityCatalog.evaluate(id, version, profile45).canRunInQa(true));
                assertNull(UmlDistroCapabilityCatalog.versionedSeed(id, version));
            }
        }
        assertEquals("45", UmlDistroCapabilityCatalog.versionedSeed("fedora-45", null).version());
        assertNull(UmlDistroCapabilityCatalog.versionedSeed("fedora", null));
        UmlDistroCapabilityCatalog.DistroGateVerdict fast =
                UmlDistroCapabilityCatalog.evaluate(
                        "fedora", UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);
        assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.REFUSED, fast.status());
        assertTrue(
                fast.missingRequirements()
                        .containsAll(
                                List.of(
                                        UmlDistroCapabilityCatalog.KernelRequirementGap
                                                .MISSING_CGROUP_MEMCG,
                                        UmlDistroCapabilityCatalog.KernelRequirementGap
                                                .MISSING_AUTOFS_FS,
                                        UmlDistroCapabilityCatalog.KernelRequirementGap
                                                .MISSING_SECURITY_SELINUX)));

        UmlDistroCapabilityCatalog.DistroGateVerdict full =
                UmlDistroCapabilityCatalog.evaluate(
                        "fedora", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.CREATABLE, full.status());
        assertEquals("45", full.version());
        assertEquals("Fedora-45-1.4-aarch64-uml-rootfs.tar.gz", full.expectedFileName());
        assertEquals(
                "21506706d0e7a524c6463e70367edb12f1c882e8c70541b4fe31668554d96989",
                full.expectedSha256());
        assertEquals(156_969_489L, full.expectedSizeBytes());
        assertEquals(null, full.signedSnapshot());
        assertTrue(full.isCreatable());
        assertTrue(full.canRunInQa(false));
        assertTrue(full.canRunInQa(true));
        assertTrue(full.allowsHostPageSize(4096));
        assertFalse(full.allowsHostPageSize(16384));
        assertEquals(
                List.of(
                        UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_SECURITY_SELINUX),
                full.missingRequirements());
        assertTrue(full.summary().contains("dnf5"));

        UmlDistroRuntimeProfile profile =
                UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                        "fedora", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        assertEquals(UmlDistroRuntimeProfile.ArchiveFormat.TAR_GZ, profile.archiveFormat());
        assertEquals("/sbin/init", profile.nativeInitPath());
        assertTrue(profile.usesNativeSystemdInit());
        assertTrue(profile.requiresGuestAgent());
        assertEquals("qa-uml-fedora", profile.defaultQaHostname());
        assertEquals(1024, profile.provisionMemMb());
        assertEquals(
                UmlInstanceRootfsProvisioner.DEFAULT_FEDORA_PROVISION_TIMEOUT_MS,
                profile.provisionTimeoutMs());
        assertFalse(profile.requiresIsolatedQaChannel());

        UmlDistroCapabilityCatalog.PackageManagerSpec pm = profile.packageManagerSpec();
        assertEquals("fedora-dnf5", pm.id());
        assertEquals("dnf5", pm.commandName());
        assertEquals("Fedora DNF5", pm.displayLabel());
        assertEquals("/etc/dnf/dnf.conf", pm.configPath());
        assertEquals("https://dl.fedoraproject.org/pub/fedora/linux/", pm.expectedPrimaryRepository());
        assertTrue(pm.defaultSignatureVerificationRequired());
        DistroManifest seed = UmlDistroCapabilityCatalog.rpmFullProfileManifest("FEDORA ");
        assertEquals("fedora", seed.id());
        assertEquals("45", seed.version());
        assertEquals(full.expectedFileName(), seed.rootfsFileName());
        assertEquals(full.expectedSha256(), seed.sha256());
        assertEquals(full.expectedSizeBytes(), seed.sizeBytes());
        assertTrue(UmlDistroCapabilityCatalog.listKnownForProfile(
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64)
                .contains(full));
        assertTrue(UmlDistroCapabilityCatalog.listKnownForProfile(
                        UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64)
                .contains(fast));
    }

    @Test
    public void opensuseAdmitsOnlyTheIsolatedFourKilobyteFullProfileRunWithZypper() {
        UmlDistroCapabilityCatalog.DistroGateVerdict fast =
                UmlDistroCapabilityCatalog.evaluate(
                        "opensuse", UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);
        assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.REFUSED, fast.status());
        assertEquals("opensuse", fast.distroId());
        assertEquals("16.1", fast.version());
        assertTrue(
                fast.missingRequirements()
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
                                                .MISSING_BUSYBOX_INIT_CONTRACT,
                                        UmlDistroCapabilityCatalog.KernelRequirementGap
                                                .MISSING_SECURITY_SELINUX)));

        UmlDistroCapabilityCatalog.DistroGateVerdict full =
                UmlDistroCapabilityCatalog.evaluate(
                        "opensuse", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.QA_CANDIDATE, full.status());
        assertEquals("16.1", full.version());
        assertEquals(
                "openSUSE-Leap-16.1-Build3.29-aarch64-uml-rootfs.tar.gz",
                full.expectedFileName());
        assertEquals(
                "dbe9dd5e4a6e1a6b5c901a2541c49246e95e7c5a132c413ef56f9275dcba099e",
                full.expectedSha256());
        assertEquals(49_786_864L, full.expectedSizeBytes());
        assertEquals(null, full.signedSnapshot());
        assertFalse(full.isCreatable());
        assertFalse(full.canRunInQa(false));
        assertTrue(full.canRunInQa(true));
        assertTrue(full.allowsHostPageSize(4096));
        assertFalse(full.allowsHostPageSize(16384));
        assertEquals(
                List.of(
                        UmlDistroCapabilityCatalog.KernelRequirementGap.UNVERIFIED_ON_PROFILE,
                        UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_SECURITY_SELINUX),
                full.missingRequirements());
        assertTrue(full.summary().contains("zypper"));
        assertTrue(full.summary().contains("systemd"));

        UmlDistroRuntimeProfile profile =
                UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                        "opensuse", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        assertEquals(UmlDistroRuntimeProfile.ArchiveFormat.TAR_GZ, profile.archiveFormat());
        assertEquals("/sbin/init", profile.nativeInitPath());
        assertTrue(profile.usesNativeSystemdInit());
        assertTrue(profile.requiresGuestAgent());
        assertEquals("qa-uml-opensuse", profile.defaultQaHostname());
        assertEquals(1024, profile.provisionMemMb());
        assertEquals(
                UmlInstanceRootfsProvisioner.DEFAULT_RPM_PROVISION_TIMEOUT_MS,
                profile.provisionTimeoutMs());
        assertTrue(profile.requiresIsolatedQaChannel());

        UmlDistroCapabilityCatalog.PackageManagerSpec pm = profile.packageManagerSpec();
        assertEquals("opensuse-zypper", pm.id());
        assertEquals("zypper", pm.commandName());
        assertEquals("openSUSE Zypper", pm.displayLabel());
        assertEquals("/usr/etc/zypp/zypp.conf", pm.configPath());
        assertEquals(
                "https://download.opensuse.org/distribution/leap/16.1/repo/oss/",
                pm.expectedPrimaryRepository());
        assertTrue(pm.defaultSignatureVerificationRequired());

        DistroManifest seed = UmlDistroCapabilityCatalog.rpmFullProfileManifest("OPENSUSE ");
        assertEquals("opensuse", seed.id());
        assertEquals("16.1", seed.version());
        assertEquals(full.expectedFileName(), seed.rootfsFileName());
        assertEquals(full.expectedSha256(), seed.sha256());
        assertEquals(full.expectedSizeBytes(), seed.sizeBytes());
        assertTrue(UmlDistroCapabilityCatalog.listKnownForProfile(
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64)
                .contains(full));
        assertTrue(UmlDistroCapabilityCatalog.listKnownForProfile(
                        UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64)
                .contains(fast));
    }

    @Test
    public void ubuntu2604IsExplicitFullProfileOptInWithResoluteIdentity() {
        UmlDistroCapabilityCatalog.DistroGateVerdict fast =
                UmlDistroCapabilityCatalog.evaluate(
                        "ubuntu", "26.04.1", UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);
        assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.REFUSED, fast.status());
        assertEquals("ubuntu", fast.distroId());
        assertEquals("26.04.1", fast.version());
        assertEquals("ubuntu-26.04-server-cloudimg-arm64-root.tar.xz", fast.expectedFileName());
        assertEquals(
                "ba571e764a704e8b51ae92fddb5e1d9646884f07a563abda78b90ec5f3e3d335",
                fast.expectedSha256());
        assertEquals(241_502_076L, fast.expectedSizeBytes());
        assertTrue(fast.missingRequirements().contains(
                UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_CGROUP_PIDS));

        UmlDistroCapabilityCatalog.DistroGateVerdict full =
                UmlDistroCapabilityCatalog.evaluate(
                        "ubuntu", "26.04.1", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.CREATABLE, full.status());
        assertEquals("ubuntu", full.distroId());
        assertEquals("26.04.1", full.version());
        assertEquals("ubuntu-26.04-server-cloudimg-arm64-root.tar.xz", full.expectedFileName());
        assertEquals(
                "ba571e764a704e8b51ae92fddb5e1d9646884f07a563abda78b90ec5f3e3d335",
                full.expectedSha256());
        assertEquals(241_502_076L, full.expectedSizeBytes());
        assertTrue(full.isCreatable());
        assertTrue(full.canRunInQa(false));
        assertTrue(full.canRunInQa(true));
        assertTrue(full.allowsHostPageSize(4096));
        assertFalse(full.allowsHostPageSize(16384));
        assertFalse(full.allowsHostPageSize(-1));

        // Alias and short version resolve to the same exact digest.
        assertEquals(full, UmlDistroCapabilityCatalog.evaluate(
                "ubuntu", "26.04", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64));
        assertEquals(full, UmlDistroCapabilityCatalog.evaluate(
                "ubuntu-26.04", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64));
        assertEquals(full, UmlDistroCapabilityCatalog.evaluate(
                "ubuntu-26.04.1", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64));

        // Legacy versionless Ubuntu stays pinned to 24.04 (noble, TAR_GZ, CREATABLE).
        for (String legacyVersion : new String[] {null, "", "latest", "24.04", "24.04.5"}) {
            UmlDistroCapabilityCatalog.DistroGateVerdict legacy =
                    UmlDistroCapabilityCatalog.evaluate(
                            "ubuntu", legacyVersion, UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
            assertEquals("24.04", legacy.version());
            assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.CREATABLE, legacy.status());
            assertEquals("ubuntu-24.04.5-uml-arm64-rootfs.tar.gz", legacy.expectedFileName());
        }

        // Unknown Ubuntu versions MUST be refused, never mapped to 24.04 (noble).
        for (String badVersion : List.of("26.04.2", "26.10", "25.04", "99.04", "unknown")) {
            UmlDistroCapabilityCatalog.DistroGateVerdict refused =
                    UmlDistroCapabilityCatalog.evaluate(
                            "ubuntu", badVersion, UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
            assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.REFUSED, refused.status());
            assertFalse(refused.isCreatable());
            assertFalse(refused.canRunInQa(true));
            assertTrue(refused.missingRequirements().contains(
                    UmlDistroCapabilityCatalog.KernelRequirementGap.UNVERIFIED_ON_PROFILE));
        }

        UmlDistroRuntimeProfile runtime = UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                "ubuntu", "26.04.1", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        assertEquals(UmlDistroRuntimeProfile.ArchiveFormat.TAR_XZ, runtime.archiveFormat());
        assertEquals("/sbin/init", runtime.nativeInitPath());
        assertTrue(runtime.usesNativeSystemdInit());
        assertTrue(runtime.requiresGuestAgent());
        assertEquals("qa-uml-ubuntu26", runtime.defaultQaHostname());
        assertEquals(1024, runtime.provisionMemMb());
        assertEquals(
                UmlInstanceRootfsProvisioner.DEFAULT_UBUNTU_2604_PROVISION_TIMEOUT_MS,
                runtime.provisionTimeoutMs());
        assertFalse(runtime.requiresIsolatedQaChannel());

        UmlDistroCapabilityCatalog.PackageManagerSpec pm =
                UmlDistroCapabilityCatalog.packageManagerSpecFor("ubuntu", "26.04.1");
        assertEquals("ubuntu-apt-deb822", pm.id());
        assertEquals("apt-get", pm.commandName());
        assertEquals("/etc/apt/sources.list.d/ubuntu.sources", pm.configPath());
        assertEquals("https://archive.ubuntu.com/ubuntu/", pm.expectedPrimaryRepository());
        assertTrue(pm.defaultSignatureVerificationRequired());

        // Legacy 24.04 APT spec stays unchanged.
        UmlDistroCapabilityCatalog.PackageManagerSpec pm24 =
                UmlDistroCapabilityCatalog.packageManagerSpecFor("ubuntu", "24.04");
        assertEquals("/etc/apt/sources.list", pm24.configPath());
        assertEquals("http://ports.ubuntu.com/ubuntu-ports/", pm24.expectedPrimaryRepository());

        List<UmlDistroCapabilityCatalog.DistroGateVerdict> qaVersions =
                UmlDistroCapabilityCatalog.listQaVersionCandidatesForProfile(
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        assertFalse(qaVersions.contains(full));
        assertTrue(UmlDistroCapabilityCatalog.listQaVersionCandidatesForProfile(
                UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64).isEmpty());
    }

    @Test
    public void voidUsesItsOwnDatedMuslSeedAndRunitOnlyOnIsolatedFull4k() {
        var full = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64;
        var fast = UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64;
        var profile = UmlDistroCapabilityCatalog.resolveRuntimeProfile("void", "20250202-musl", full);
        var gate = profile.verdict();
        assertFalse(gate.isCreatable());
        assertFalse(gate.canRunInQa(false));
        assertTrue(gate.canRunInQa(true));
        assertTrue(gate.allowsHostPageSize(4096));
        assertFalse(gate.allowsHostPageSize(16384));
        assertFalse(UmlDistroCapabilityCatalog.evaluate("void", fast).canRunInQa(true));
        assertFalse(UmlDistroCapabilityCatalog.evaluate("void", "20250202-glibc", full).canRunInQa(true));
        assertEquals("void-aarch64-musl-ROOTFS-20250202.tar.xz", gate.expectedFileName());
        assertEquals(35_854_920L, gate.expectedSizeBytes());
        assertEquals("8f66e05401a953d151b3e82d132437840e0b24a51edff27f13202c9010dfa27d", gate.expectedSha256());
        assertFalse(profile.usesNativeSystemdInit());
        assertTrue(profile.requiresGuestAgent());
        assertEquals("/sbin/init", profile.nativeInitPath());
        assertEquals("xbps-install", profile.packageManagerSpec().commandName());
        assertTrue(profile.packageManagerSpec().defaultSignatureVerificationRequired());
        assertFalse(DistroCatalogRegistry.getInstance().supportsQemuMigration("void", "20250202-musl"));
        assertEquals("ubuntu-apt-deb822",
                UmlDistroCapabilityCatalog.resolveRuntimeProfile("ubuntu", "26.04.1", full).packageManagerSpec().id());
    }

    @Test
    public void listKnownForProfileCoversAllEightDistrosExactlyOnceWithStrictProfileGates() {
        Set<String> expectedIds = new LinkedHashSet<>(
                DistroCatalogRegistry.getInstance().supportedDistroIds());
        assertEquals(7, expectedIds.size());
        assertTrue(expectedIds.add("alpine"));
        assertEquals(8, expectedIds.size());

        Set<String> expectedFullCreatable = Set.of("alpine", "debian", "ubuntu", "fedora");
        Set<String> expectedFullQaCandidates =
                Set.of("arch", "almalinux", "rocky", "opensuse");

        for (UmlDistroCapabilityCatalog.KernelProfile profile :
                UmlDistroCapabilityCatalog.KernelProfile.values()) {
            List<UmlDistroCapabilityCatalog.DistroGateVerdict> verdicts =
                    UmlDistroCapabilityCatalog.listKnownForProfile(profile);
            assertEquals(expectedIds.size(), verdicts.size());

            Map<String, Long> counts = verdicts.stream()
                    .collect(Collectors.groupingBy(
                            UmlDistroCapabilityCatalog.DistroGateVerdict::distroId,
                            Collectors.counting()));
            assertEquals(expectedIds, counts.keySet());
            for (String distroId : expectedIds) {
                assertEquals(
                        "expected exactly 1 row for " + distroId + " on " + profile,
                        Long.valueOf(1L),
                        counts.get(distroId));
            }

            for (UmlDistroCapabilityCatalog.DistroGateVerdict verdict : verdicts) {
                assertEquals(profile, verdict.profile());
                if (profile == UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64) {
                    if ("alpine".equals(verdict.distroId())) {
                        assertEquals(
                                UmlDistroCapabilityCatalog.DistroProfileStatus.CREATABLE,
                                verdict.status());
                        assertTrue(verdict.isCreatable());
                    } else {
                        assertEquals(
                                UmlDistroCapabilityCatalog.DistroProfileStatus.REFUSED,
                                verdict.status());
                        assertFalse(verdict.isCreatable());
                    }
                } else if (profile == UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64) {
                    if (expectedFullCreatable.contains(verdict.distroId())) {
                        assertEquals(
                                UmlDistroCapabilityCatalog.DistroProfileStatus.CREATABLE,
                                verdict.status());
                        assertTrue(verdict.isCreatable());
                    } else {
                        assertTrue(expectedFullQaCandidates.contains(verdict.distroId()));
                        assertEquals(
                                UmlDistroCapabilityCatalog.DistroProfileStatus.QA_CANDIDATE,
                                verdict.status());
                        assertFalse(verdict.isCreatable());
                        assertFalse(verdict.canRunInQa(false));
                        assertTrue(verdict.canRunInQa(true));
                        assertTrue(verdict.allowsHostPageSize(4096));
                        assertFalse(verdict.allowsHostPageSize(16384));
                    }
                }
            }
        }
    }
}
