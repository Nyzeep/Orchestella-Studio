package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestFeatureSessionPolicyTest {

    @Test
    fun umlExposesDesktopAndDockerOnlyForVerifiedFullProfileDistrosInIsolatedQaBuild() {
        assertEquals(
            listOf("desktop-labwc", "docker-engine"),
            GuestFeatureSessionPolicy.supportedProfilesFor(
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                "debian",
                "full-smp-arm64",
                isolatedQaFullProfileEnabled = true,
            ),
        )
        assertEquals(
            listOf("desktop-labwc"),
            GuestFeatureSessionPolicy.supportedProfilesFor(
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                "ubuntu",
                "full-smp-arm64",
                isolatedQaFullProfileEnabled = true,
            ),
        )

        // Bundling the 4 KB full profile does not enable optional public integrations.
        assertEquals(
            emptyList<String>(),
            GuestFeatureSessionPolicy.supportedProfilesFor(
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                "debian",
                "full-smp-arm64",
                isolatedQaFullProfileEnabled = false,
                publicFullProfileEnabled = true,
            ),
        )
        assertTrue(
            GuestFeatureSessionPolicy.supportedProfilesFor(
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                "ubuntu",
                "full-smp-arm64",
                isolatedQaFullProfileEnabled = false,
                publicFullProfileEnabled = true,
            ).isEmpty(),
        )
        assertTrue(
            GuestFeatureSessionPolicy.supportedProfilesFor(
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                "debian",
                "fast-up-arm64",
                isolatedQaFullProfileEnabled = false,
                publicFullProfileEnabled = true,
            ).isEmpty(),
        )

        // Standard/release build without bundled full-profile stays fail-closed even for debian/ubuntu + full-smp-arm64.
        assertTrue(
            GuestFeatureSessionPolicy.supportedProfilesFor(
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                "debian",
                "full-smp-arm64",
                isolatedQaFullProfileEnabled = false,
            ).isEmpty(),
        )
        assertTrue(
            GuestFeatureSessionPolicy.supportedProfilesFor(
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                "ubuntu",
                "full-smp-arm64",
                isolatedQaFullProfileEnabled = false,
            ).isEmpty(),
        )

        // Fast-profile, Alpine, and unverified distros stay fail-closed.
        assertTrue(
            GuestFeatureSessionPolicy.supportedProfilesFor(
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                "alpine",
                "fast-up-arm64",
                isolatedQaFullProfileEnabled = true,
            ).isEmpty(),
        )
        assertTrue(
            GuestFeatureSessionPolicy.supportedProfilesFor(
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                "debian",
                "fast-up-arm64",
                isolatedQaFullProfileEnabled = true,
            ).isEmpty(),
        )
        assertTrue(
            GuestFeatureSessionPolicy.supportedProfilesFor(
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                "ubuntu",
                "fast-up-arm64",
                isolatedQaFullProfileEnabled = true,
            ).isEmpty(),
        )
        assertTrue(
            GuestFeatureSessionPolicy.supportedProfilesFor(
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                "fedora",
                "full-smp-arm64",
                isolatedQaFullProfileEnabled = true,
            ).isEmpty(),
        )
    }

    @Test
    fun staleOptionalChoicesCannotReachThePublicUmlGuest() {
        val uml = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL
        val qemu = FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION
        assertFalse(GuestFeatureSessionPolicy.allowsAutomaticOptionalFeatures(uml, false))
        assertTrue(GuestFeatureSessionPolicy.allowsAutomaticOptionalFeatures(uml, true))
        // A saved wizard choice cannot claim an interactive editor or skip the LAN interlock.
        assertFalse(GuestFeatureSessionPolicy.automaticProfile(uml, true, "code-server"))
        assertTrue(GuestFeatureSessionPolicy.automaticProfile(qemu, false, "code-server"))
        assertFalse(GuestFeatureSessionPolicy.automaticProfile(uml, false, "docker-engine"))
        assertTrue(GuestFeatureSessionPolicy.allowsAutomaticOptionalFeatures(qemu, false))
        assertFalse(GuestFeatureSessionPolicy.allowsAutomaticOptionalFeatures(null, true))
    }

    @Test
    fun desktopFeatureReadyStateAcceptsOnlyInstalledOrActiveStates() {
        for (readyState in listOf("installed", "starting", "awaiting-frame", "ready")) {
            assertTrue(readyState, GuestFeatureSessionPolicy.isDesktopFeatureReadyState(readyState))
        }
        for (notReadyState in listOf(null, "", "not-installed", "installing", "stopped", "failed", "cancelled")) {
            assertFalse(notReadyState.toString(), GuestFeatureSessionPolicy.isDesktopFeatureReadyState(notReadyState))
        }
    }

    @Test
    fun qemuPreservesExistingDistroProfilesAndFormatsBridgeRejections() {
        assertEquals(
            listOf("desktop-labwc", "podman", "code-server", "docker-cli", "docker-engine"),
            GuestFeatureSessionPolicy.supportedProfilesFor(
                FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
                "debian",
                null,
                isolatedQaFullProfileEnabled = false,
            ),
        )
        assertEquals(
            listOf("podman", "code-server"),
            GuestFeatureSessionPolicy.supportedProfilesFor(
                FullLinuxContract.ExecutionStrategy.HARDWARE_VIRTUALIZATION,
                "ubuntu",
                null,
                isolatedQaFullProfileEnabled = false,
            ),
        )

        assertTrue(
            GuestFeatureSessionPolicy.formatBridgeRejection("unsupported-command", false)
                .contains("unsupported-command"),
        )
        assertTrue(
            GuestFeatureSessionPolicy.formatBridgeRejection("features-unavailable", false)
                .contains("features-unavailable"),
        )
        assertTrue(
            GuestFeatureSessionPolicy.formatBridgeRejection("busy", true)
                .contains("离线"),
        )
    }
}
