package io.github.nyzeep.orchestella.runtime.engineuml;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class UmlGuestComponentUpgraderTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    private static GuestFeatureBundleExtractor.Bundle loadPackagedBundle() throws IOException {
        Path guestInit = Path.of("..", "..", "app", "src", "main", "resources", "guest_init");
        if (!Files.isRegularFile(guestInit)) {
            guestInit = Path.of("app", "src", "main", "resources", "guest_init");
        }
        try (InputStream in = Files.newInputStream(guestInit)) {
            return GuestFeatureBundleExtractor.extract(in);
        }
    }

    @Test
    public void buildsRecoverablePlanAndUpgradesWithoutTouchingHomeOrInstanceUser() throws Exception {
        UmlDistroRuntimeProfile debianProfile = UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                "debian", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        GuestFeatureBundleExtractor.Bundle bundle = loadPackagedBundle();

        UmlGuestComponentUpgrader.UpgradePlan plan =
                UmlGuestComponentUpgrader.buildUpgradePlan(debianProfile, bundle, true, "/mnt/target");
        assertEquals("debian", plan.distroId());
        assertEquals(bundle.bundleSha256(), plan.targetBundleSha256());
        assertTrue(plan.updatesGuestAgent());
        assertTrue(plan.managedTargets().contains("/mnt/target/usr/local/lib/orchestella/profilectl"));
        assertTrue(plan.managedTargets().contains("/mnt/target/usr/bin/orchestella-guest-agent"));
        assertTrue(plan.preservedPaths().contains("/mnt/target/home"));
        assertTrue(plan.preservedPaths().contains("/mnt/target/etc/orchestella/instance-user"));
        assertTrue(plan.atomicUpgradeScript().contains("rollback_upgrade"));
        assertTrue(plan.atomicUpgradeScript().contains(".next"));

        Path mountedRoot = tempFolder.newFolder("old-rootfs").toPath();
        Path homeFile = mountedRoot.resolve("home/orchdev/notes.txt");
        Files.createDirectories(homeFile.getParent());
        Files.writeString(homeFile, "user-owned-data\n");

        Path instanceUser = mountedRoot.resolve("etc/orchestella/instance-user");
        Files.createDirectories(instanceUser.getParent());
        Files.writeString(instanceUser, "orchdev\n");

        Path oldProfilectl = mountedRoot.resolve("usr/local/lib/orchestella/profilectl");
        Files.createDirectories(oldProfilectl.getParent());
        Files.writeString(oldProfilectl, "#!/bin/sh\necho old\n");

        byte[] newAgentBytes = new byte[] {0x7f, 'E', 'L', 'F', 2, 1, 1, 0};
        UmlGuestComponentUpgrader.applyToMountedRoot(mountedRoot, debianProfile, bundle, newAgentBytes);

        assertEquals("user-owned-data\n", Files.readString(homeFile));
        assertEquals("orchdev\n", Files.readString(instanceUser));
        assertEquals(
                "sha256=" + bundle.bundleSha256() + "\n",
                Files.readString(mountedRoot.resolve("etc/orchestella/feature-bundle-version")));
        assertEquals(
                "version=2\nstatus=ready\nruntime=uml\n",
                Files.readString(mountedRoot.resolve("var/lib/orchestella/provision/state")));
        assertArrayEquals(
                newAgentBytes,
                Files.readAllBytes(mountedRoot.resolve("usr/bin/orchestella-guest-agent")));
        assertTrue(Files.readString(oldProfilectl).contains("docker-engine"));
    }

    @Test
    public void failsClosedOnNonSystemdProfileAndRollsBackOnMidUpgradeError() throws Exception {
        UmlDistroRuntimeProfile alpineProfile = UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                "alpine", UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);
        GuestFeatureBundleExtractor.Bundle bundle = loadPackagedBundle();

        assertThrows(
                IllegalArgumentException.class,
                () -> UmlGuestComponentUpgrader.buildUpgradePlan(alpineProfile, bundle, false, "/mnt/target"));

        for (String unsafeRoot : List.of(
                "/mnt/\"pwn",
                "/mnt/$HOME",
                "/mnt/a\\b",
                "/mnt/`id`",
                "/mnt/with space",
                "/mnt/../escape")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> UmlGuestComponentUpgrader.buildUpgradePlan(
                            UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                                    "debian", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64),
                            bundle,
                            false,
                            unsafeRoot));
        }

        UmlDistroRuntimeProfile debianProfile = UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                "debian", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        UmlGuestComponentUpgrader.UpgradePlan okPlan =
                UmlGuestComponentUpgrader.buildUpgradePlan(debianProfile, bundle, false, "/mnt/target");
        assertTrue(okPlan.atomicUpgradeScript().contains("chmod 0700 \"/mnt/target/var/lib/orchestella/features\""));

        Path mountedRoot = tempFolder.newFolder("rollback-rootfs").toPath();
        Path oldProfilectl = mountedRoot.resolve("usr/local/lib/orchestella/profilectl");
        Files.createDirectories(oldProfilectl.getParent());
        Files.writeString(oldProfilectl, "OLD_PROFILECTL_V1");
        // Make etc/orchestella/feature-bundle-version a directory so writing a file fails mid-upgrade.
        Files.createDirectories(mountedRoot.resolve("etc/orchestella/feature-bundle-version"));

        assertThrows(
                IOException.class,
                () -> UmlGuestComponentUpgrader.applyToMountedRoot(mountedRoot, debianProfile, bundle, null));

        // Rolled back cleanly to original V1 content.
        assertEquals("OLD_PROFILECTL_V1", Files.readString(oldProfilectl));
        assertFalse(Files.exists(mountedRoot.resolve("var/lib/orchestella/provision/state")));
    }
}
