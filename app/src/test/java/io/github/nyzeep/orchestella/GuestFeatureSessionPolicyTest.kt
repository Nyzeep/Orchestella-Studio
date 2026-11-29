package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestFeatureSessionPolicyTest {

    @Test
    fun umlExposesDockerEngineOnlyForDebianFullProfileInIsolatedQaBuild() {
        assertEquals(
            listOf("docker-engine"),
            GuestFeatureSessionPolicy.supportedProfilesFor(
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                "debian",
                "full-smp-arm64",
                isolatedQaFullProfileEnabled = true,
            ),
        )

        // Standard/release build stays fail-closed even for debian + full-smp-arm64.
        assertTrue(
            GuestFeatureSessionPolicy.supportedProfilesFor(
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                "debian",
                "full-smp-arm64",
                isolatedQaFullProfileEnabled = false,
            ).isEmpty(),
        )

        // Fast-profile or Alpine UML never exposes Docker/desktop/podman/code-server.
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
        // Ubuntu UML stays honest until Ubuntu guest container profiles are verified.
        assertTrue(
            GuestFeatureSessionPolicy.supportedProfilesFor(
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                "ubuntu",
                "full-smp-arm64",
                isolatedQaFullProfileEnabled = true,
            ).isEmpty(),
        )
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
