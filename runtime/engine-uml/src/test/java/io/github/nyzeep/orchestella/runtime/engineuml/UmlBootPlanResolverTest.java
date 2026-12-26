package io.github.nyzeep.orchestella.runtime.engineuml;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract;
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract;
import io.github.nyzeep.orchestella.runtime.contract.StorageContract;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

public final class UmlBootPlanResolverTest {
    private static final Path VOL_A = Paths.get("qa-uml-debian.raw");
    private static final Path VOL_B = Paths.get("other-volume.raw");

    @Test
    public void firstCreateWithoutProvisioningEvidenceRequiresRootfsSeed() {
        UmlBootPlan plan = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("debian", "full-smp-arm64", VOL_A),
                UmlBootPlanResolver.PersistedMetadata.absent(),
                new UmlVolumeInspector.VolumeInspection(
                        UmlVolumeInspector.VolumeState.EMPTY_OR_PLACEHOLDER, 0L, "zero-byte"),
                true);

        assertEquals(UmlBootPlan.Status.ALLOWED, plan.status());
        assertEquals(UmlBootPlan.ResolutionKind.DETERMINISTIC, plan.resolutionKind());
        assertEquals(UmlBootPlan.BootMode.FIRST_PROVISION, plan.bootMode());
        assertTrue(plan.requireRootfsSeed());
        assertEquals("/sbin/init", plan.runtimeProfile().nativeInitPath());
        assertEquals("full-smp-arm64", plan.runtimeProfile().profileDescriptor().profileId());
    }

    @Test
    public void assembledExt4VolumeRebootsWithoutSeedRequirement() {
        UmlBootPlan plan = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("debian", null, VOL_A),
                new UmlBootPlanResolver.PersistedMetadata(
                        true,
                        "debian",
                        "full-smp-arm64",
                        VOL_A,
                        ExecutionPolicyContract.InstanceExecutionIdentity.explicit(
                                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                                StorageContract.RootVolumeFormat.RAW_SPARSE),
                        true),
                new UmlVolumeInspector.VolumeInspection(
                        UmlVolumeInspector.VolumeState.EXT4_READY, 4096L, "ext4"),
                true);

        assertEquals(UmlBootPlan.Status.ALLOWED, plan.status());
        assertEquals(UmlBootPlan.ResolutionKind.DETERMINISTIC, plan.resolutionKind());
        assertEquals(UmlBootPlan.BootMode.ASSEMBLED_REBOOT, plan.bootMode());
        assertFalse(plan.requireRootfsSeed());
        assertEquals("/sbin/init", plan.runtimeProfile().nativeInitPath());
    }

    @Test
    public void provisionedInstanceWithMissingVolumeRefusesSilentReprovisionAndMarksRecovery() {
        UmlBootPlan plan = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("debian", "full-smp-arm64", VOL_A),
                new UmlBootPlanResolver.PersistedMetadata(
                        true,
                        "debian",
                        "full-smp-arm64",
                        VOL_A,
                        ExecutionPolicyContract.InstanceExecutionIdentity.explicit(
                                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                                StorageContract.RootVolumeFormat.RAW_SPARSE),
                        true),
                new UmlVolumeInspector.VolumeInspection(
                        UmlVolumeInspector.VolumeState.ABSENT, 0L, "absent"),
                true);

        assertEquals(UmlBootPlan.Status.REFUSED, plan.status());
        assertEquals(UmlBootPlan.ResolutionKind.REFUSED_RECOVERY_REQUIRED, plan.resolutionKind());
        assertEquals(UmlBootPlan.RefusalCode.MISSING_ASSEMBLED_ROOT_VOLUME, plan.refusalCode());
        assertNull(plan.bootMode());
        assertFalse(plan.recoveryGuidance().isBlank());
    }

    @Test
    public void corruptOrConflictingVolumeRefusesWithoutTouchingMetadata() {
        UmlBootPlan plan = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("alpine", "fast-up-arm64", VOL_A),
                UmlBootPlanResolver.PersistedMetadata.absent(),
                new UmlVolumeInspector.VolumeInspection(
                        UmlVolumeInspector.VolumeState.UNRECOGNIZED_NON_EMPTY, 4096L, "garbage"),
                true);

        assertEquals(UmlBootPlan.Status.REFUSED, plan.status());
        assertEquals(UmlBootPlan.ResolutionKind.REFUSED_RECOVERY_REQUIRED, plan.resolutionKind());
        assertEquals(UmlBootPlan.RefusalCode.INVALID_ROOT_VOLUME, plan.refusalCode());
    }

    @Test
    public void fullProfileAllowsVerifiedDistrosOutsideQaAndRefusesQaCandidates() {
        UmlBootPlan verifiedDebian = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("debian", "full-smp-arm64", VOL_A),
                UmlBootPlanResolver.PersistedMetadata.absent(),
                new UmlVolumeInspector.VolumeInspection(
                        UmlVolumeInspector.VolumeState.EXT4_READY, 4096L, "ext4"),
                false);

        assertEquals(UmlBootPlan.Status.ALLOWED, verifiedDebian.status());
        assertEquals(UmlBootPlan.BootMode.ASSEMBLED_REBOOT, verifiedDebian.bootMode());
        assertEquals("full-smp-arm64", verifiedDebian.runtimeProfile().profileDescriptor().profileId());

        for (String candidate : java.util.List.of("arch", "fedora", "almalinux", "rocky", "opensuse")) {
            UmlBootPlan plan = UmlBootPlanResolver.resolve(
                    new UmlBootPlanResolver.RequestInputs(candidate, "full-smp-arm64", VOL_A),
                    UmlBootPlanResolver.PersistedMetadata.absent(),
                    new UmlVolumeInspector.VolumeInspection(
                            UmlVolumeInspector.VolumeState.EXT4_READY, 4096L, "ext4"),
                    false);

            assertEquals(candidate, UmlBootPlan.Status.REFUSED, plan.status());
            assertEquals(candidate, UmlBootPlan.ResolutionKind.REFUSED_DETERMINISTIC, plan.resolutionKind());
            assertEquals(candidate, UmlBootPlan.RefusalCode.CHANNEL_NOT_ALLOWED, plan.refusalCode());
            assertTrue(candidate, plan.detail().contains("full-smp-arm64"));
        }
    }

    @Test
    public void refusesExplicitVsPersistedProfileConflict() {
        UmlBootPlan conflict = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("debian", "fast-up-arm64", VOL_A),
                persistedDebianFull(VOL_A, true),
                new UmlVolumeInspector.VolumeInspection(
                        UmlVolumeInspector.VolumeState.EXT4_READY, 4096L, "ext4"),
                true);
        assertEquals(UmlBootPlan.RefusalCode.CONFIG_MISMATCH, conflict.refusalCode());
    }

    @Test
    public void refusesRootVolumePathAndDistroMismatches() {
        UmlBootPlan pathMismatch = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("debian", "full-smp-arm64", VOL_A),
                persistedDebianFull(VOL_B, true),
                new UmlVolumeInspector.VolumeInspection(
                        UmlVolumeInspector.VolumeState.EXT4_READY, 4096L, "ext4"),
                true);
        assertEquals(UmlBootPlan.RefusalCode.CONFIG_MISMATCH, pathMismatch.refusalCode());

        UmlBootPlan distroMismatch = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("alpine", "full-smp-arm64", VOL_A),
                persistedDebianFull(VOL_A, true),
                new UmlVolumeInspector.VolumeInspection(
                        UmlVolumeInspector.VolumeState.EXT4_READY, 4096L, "ext4"),
                true);
        assertEquals(UmlBootPlan.RefusalCode.CONFIG_MISMATCH, distroMismatch.refusalCode());
    }

    @Test
    public void nullRequestDistroRebootsFromPersistedDebianMetadataWithoutSeed() {
        UmlBootPlan plan = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs(null, null, VOL_A),
                persistedDebianFull(VOL_A, true),
                new UmlVolumeInspector.VolumeInspection(
                        UmlVolumeInspector.VolumeState.EXT4_READY, 4096L, "ext4"),
                true);
        assertTrue(plan.isAllowed());
        assertEquals(UmlBootPlan.BootMode.ASSEMBLED_REBOOT, plan.bootMode());
        assertFalse(plan.requireRootfsSeed());
        assertEquals("debian", plan.runtimeProfile().distroId());
        assertEquals("/sbin/init", plan.runtimeProfile().nativeInitPath());
    }

    @Test
    public void refusesUnknownStrategyUnrecognizedVolumeUnknownProfileAndUnsupportedDistro() {
        UmlBootPlan unknownStrategy = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("alpine", null, VOL_A),
                new UmlBootPlanResolver.PersistedMetadata(
                        true,
                        "alpine",
                        "fast-up-arm64",
                        VOL_A,
                        ExecutionPolicyContract.InstanceExecutionIdentity.of(
                                ExecutionPolicyContract.StrategyDeclaration.parse("UNKNOWN_ENGINE"),
                                ExecutionPolicyContract.VolumeFormatDeclaration.of(
                                        StorageContract.RootVolumeFormat.RAW_SPARSE)),
                        true),
                new UmlVolumeInspector.VolumeInspection(
                        UmlVolumeInspector.VolumeState.EXT4_READY, 4096L, "ext4"),
                true);
        assertEquals(UmlBootPlan.RefusalCode.CONFIG_MISMATCH, unknownStrategy.refusalCode());
        assertEquals(UmlBootPlan.ResolutionKind.REFUSED_RECOVERY_REQUIRED, unknownStrategy.resolutionKind());

        UmlBootPlan unknownFormat = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("alpine", null, VOL_A),
                new UmlBootPlanResolver.PersistedMetadata(
                        true,
                        "alpine",
                        "fast-up-arm64",
                        VOL_A,
                        ExecutionPolicyContract.InstanceExecutionIdentity.of(
                                ExecutionPolicyContract.StrategyDeclaration.of(
                                        FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL),
                                ExecutionPolicyContract.VolumeFormatDeclaration.parse("QCOW2")),
                        true),
                new UmlVolumeInspector.VolumeInspection(
                        UmlVolumeInspector.VolumeState.EXT4_READY, 4096L, "ext4"),
                true);
        assertEquals(UmlBootPlan.RefusalCode.CONFIG_MISMATCH, unknownFormat.refusalCode());
        assertEquals(UmlBootPlan.ResolutionKind.REFUSED_RECOVERY_REQUIRED, unknownFormat.resolutionKind());

        UmlBootPlan unknownProfile = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("alpine", "experimental-next", VOL_A),
                UmlBootPlanResolver.PersistedMetadata.absent(),
                new UmlVolumeInspector.VolumeInspection(
                        UmlVolumeInspector.VolumeState.EXT4_READY, 4096L, "ext4"),
                true);
        assertEquals(UmlBootPlan.RefusalCode.UNKNOWN_KERNEL_PROFILE, unknownProfile.refusalCode());
        assertEquals(UmlBootPlan.ResolutionKind.REFUSED_RECOVERY_REQUIRED, unknownProfile.resolutionKind());

        UmlBootPlan unsupportedDistro = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("debian", "fast-up-arm64", VOL_A),
                UmlBootPlanResolver.PersistedMetadata.absent(),
                new UmlVolumeInspector.VolumeInspection(
                        UmlVolumeInspector.VolumeState.ABSENT, 0L, "missing"),
                true);
        assertEquals(UmlBootPlan.RefusalCode.DISTRO_UNSUPPORTED_ON_PROFILE, unsupportedDistro.refusalCode());
    }

    @Test
    public void keepsLegacyFastDefaultReadable() {
        UmlBootPlan legacyFast = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("alpine", null, VOL_A),
                new UmlBootPlanResolver.PersistedMetadata(
                        true,
                        "alpine",
                        null,
                        VOL_A,
                        ExecutionPolicyContract.InstanceExecutionIdentity.legacyAbsent(),
                        false),
                new UmlVolumeInspector.VolumeInspection(
                        UmlVolumeInspector.VolumeState.EXT4_READY, 4096L, "ext4"),
                false);
        assertEquals(UmlBootPlan.Status.ALLOWED, legacyFast.status());
        assertEquals(UmlBootPlan.ResolutionKind.LEGACY_DEFAULT_PROFILE, legacyFast.resolutionKind());
        assertEquals(UmlBootPlan.BootMode.ASSEMBLED_REBOOT, legacyFast.bootMode());
        assertNotNull(legacyFast.runtimeProfile());
        assertEquals("fast-up-arm64", legacyFast.runtimeProfile().profileDescriptor().profileId());
    }

    @Test
    public void alpineRefusesCrossProfileSwitchInBothDirectionsAndRebootsExistingVolumeWithoutSeed() {
        UmlBootPlanResolver.PersistedMetadata persistedAlpineFast =
                new UmlBootPlanResolver.PersistedMetadata(
                        true,
                        "alpine",
                        "fast-up-arm64",
                        VOL_A,
                        ExecutionPolicyContract.InstanceExecutionIdentity.explicit(
                                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                                StorageContract.RootVolumeFormat.RAW_SPARSE),
                        true);
        UmlBootPlanResolver.PersistedMetadata persistedAlpineFull =
                new UmlBootPlanResolver.PersistedMetadata(
                        true,
                        "alpine",
                        "full-smp-arm64",
                        VOL_A,
                        ExecutionPolicyContract.InstanceExecutionIdentity.explicit(
                                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                                StorageContract.RootVolumeFormat.RAW_SPARSE),
                        true);
        UmlVolumeInspector.VolumeInspection ext4Ready =
                new UmlVolumeInspector.VolumeInspection(
                        UmlVolumeInspector.VolumeState.EXT4_READY, 4096L, "ext4");

        // fast-up-arm64 persisted volume must refuse explicit full-smp-arm64 override
        UmlBootPlan fastToFull = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("alpine", "full-smp-arm64", VOL_A),
                persistedAlpineFast,
                ext4Ready,
                true);
        assertEquals(UmlBootPlan.Status.REFUSED, fastToFull.status());
        assertEquals(UmlBootPlan.RefusalCode.CONFIG_MISMATCH, fastToFull.refusalCode());

        // full-smp-arm64 persisted volume must refuse explicit fast-up-arm64 override
        UmlBootPlan fullToFast = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("alpine", "fast-up-arm64", VOL_A),
                persistedAlpineFull,
                ext4Ready,
                true);
        assertEquals(UmlBootPlan.Status.REFUSED, fullToFast.status());
        assertEquals(UmlBootPlan.RefusalCode.CONFIG_MISMATCH, fullToFast.refusalCode());

        // Same-profile reboot works without seed on both profiles
        UmlBootPlan fastReboot = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("alpine", null, VOL_A),
                persistedAlpineFast,
                ext4Ready,
                false);
        assertTrue(fastReboot.isAllowed());
        assertEquals(UmlBootPlan.BootMode.ASSEMBLED_REBOOT, fastReboot.bootMode());
        assertFalse(fastReboot.requireRootfsSeed());
        assertEquals("fast-up-arm64", fastReboot.runtimeProfile().profileDescriptor().profileId());

        UmlBootPlan fullReboot = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("alpine", null, VOL_A),
                persistedAlpineFull,
                ext4Ready,
                true);
        assertTrue(fullReboot.isAllowed());
        assertEquals(UmlBootPlan.BootMode.ASSEMBLED_REBOOT, fullReboot.bootMode());
        assertFalse(fullReboot.requireRootfsSeed());
        assertEquals("full-smp-arm64", fullReboot.runtimeProfile().profileDescriptor().profileId());

        // Verified CREATABLE Alpine on full-smp-arm64 reboots cleanly outside isolated QA channel.
        UmlBootPlan fullOutsideQa = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("alpine", "full-smp-arm64", VOL_A),
                persistedAlpineFull,
                ext4Ready,
                false);
        assertEquals(UmlBootPlan.Status.ALLOWED, fullOutsideQa.status());
        assertEquals(UmlBootPlan.BootMode.ASSEMBLED_REBOOT, fullOutsideQa.bootMode());

        // Legacy Schema 0 Alpine (persistedProfile == null) is bound to fast-up-arm64 and
        // must refuse explicit full-smp-arm64 override with CONFIG_MISMATCH.
        UmlBootPlan legacyToFull = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("alpine", "full-smp-arm64", VOL_A),
                new UmlBootPlanResolver.PersistedMetadata(
                        true,
                        "alpine",
                        null,
                        VOL_A,
                        ExecutionPolicyContract.InstanceExecutionIdentity.legacyAbsent(),
                        false),
                ext4Ready,
                true);
        assertEquals(UmlBootPlan.Status.REFUSED, legacyToFull.status());
        assertEquals(UmlBootPlan.RefusalCode.CONFIG_MISMATCH, legacyToFull.refusalCode());
    }

    @Test
    public void ubuntu2604PreservesVersionIdentityAndRefusesCrossVersionMismatch() {
        UmlVolumeInspector.VolumeInspection ext4Ready =
                new UmlVolumeInspector.VolumeInspection(
                        UmlVolumeInspector.VolumeState.EXT4_READY, 4096L, "ext4");
        UmlBootPlanResolver.PersistedMetadata persisted2604 =
                new UmlBootPlanResolver.PersistedMetadata(
                        true,
                        "ubuntu",
                        "26.04.1",
                        "full-smp-arm64",
                        VOL_A,
                        ExecutionPolicyContract.InstanceExecutionIdentity.explicit(
                                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                                StorageContract.RootVolumeFormat.RAW_SPARSE),
                        true);

        // Same-version reboot stays pinned to 26.04.1 TAR_XZ without needing the seed tarball.
        UmlBootPlan reboot2604 = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("ubuntu", "26.04.1", "full-smp-arm64", VOL_A),
                persisted2604,
                ext4Ready,
                true,
                true);
        assertTrue(reboot2604.isAllowed());
        assertEquals("26.04.1", reboot2604.runtimeProfile().version());
        assertEquals(
                UmlDistroRuntimeProfile.ArchiveFormat.TAR_XZ,
                reboot2604.runtimeProfile().archiveFormat());

        // Cross-version request (24.04 against persisted 26.04.1) fails closed with CONFIG_MISMATCH.
        UmlBootPlan mismatch = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("ubuntu", "24.04", "full-smp-arm64", VOL_A),
                persisted2604,
                ext4Ready,
                true,
                true);
        assertEquals(UmlBootPlan.Status.REFUSED, mismatch.status());
        assertEquals(UmlBootPlan.RefusalCode.CONFIG_MISMATCH, mismatch.refusalCode());

        // Isolated QA boundary: 26.04.1 stays refused outside isolated QA channel.
        UmlBootPlan outsideQa = UmlBootPlanResolver.resolve(
                new UmlBootPlanResolver.RequestInputs("ubuntu", "26.04.1", "full-smp-arm64", VOL_A),
                persisted2604,
                ext4Ready,
                false,
                true);
        assertEquals(UmlBootPlan.Status.REFUSED, outsideQa.status());
        assertEquals(UmlBootPlan.RefusalCode.CHANNEL_NOT_ALLOWED, outsideQa.refusalCode());
    }

    private static UmlBootPlanResolver.PersistedMetadata persistedDebianFull(
            Path rootVolume, boolean hasProvisioningEvidence) {
        return new UmlBootPlanResolver.PersistedMetadata(
                true,
                "debian",
                "full-smp-arm64",
                rootVolume,
                ExecutionPolicyContract.InstanceExecutionIdentity.explicit(
                        FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                        StorageContract.RootVolumeFormat.RAW_SPARSE),
                hasProvisioningEvidence);
    }
}
