package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.flutterbridge.GuestDesktopPolicy.Action
import io.github.nyzeep.orchestella.flutterbridge.GuestDesktopPolicy.DESKTOP
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestDesktopPolicyTest {
    private val policy = GuestDesktopPolicy
    private val read = mapOf("instanceId" to UUID.randomUUID().toString(), "profile" to DESKTOP)
    private val pinned = read + ("sessionGeneration" to "observed-boot")

    @Test fun onlyInitialStatusMayDiscoverABoot() {
        assertTrue(requireNotNull(policy.decode("STATUS", read)).matches("observed-boot"))
        for (op in Action.entries.filterNot { it == Action.DRAFT }) {
            if (op != Action.STATUS) assertNull(policy.decode(op.name, read))
            val request = requireNotNull(policy.decode(op.name, pinned))
            assertTrue(request.matches("observed-boot"))
            assertFalse(request.matches("replacement"))
            assertFalse(request.matches(""))
        }
        assertNull(policy.decode("STATUS", read + ("sessionGeneration" to 4)))
        assertNull(policy.decode("OPEN", pinned + ("instanceId" to "../instance")))
        assertNull(policy.decode("ENABLE_OPEN", pinned + ("profile" to "code-server")))
        assertNull(policy.decode("INSTALL", pinned + ("command" to "ignored")))
        assertNull(policy.decode("START", pinned + ("profile" to "docker-engine")))
        assertNull(policy.decode("EXPOSE", pinned + ("profile" to "code-server")))
        assertNull(policy.decode("CONFIRM-FRAME", pinned))
    }

    @Test fun terminalDraftAcceptsOnlyTheSelectedIdAndNoCommandText() {
        val args = mapOf("instanceId" to read.getValue("instanceId"))
        val draft = requireNotNull(policy.decode("DRAFT", args))
        assertFalse(draft.matches("different-boot"))
        assertNull(policy.decode("DRAFT", args + ("command" to "unexpected")))
        assertNull(policy.decode("DRAFT", pinned))
        assertNull(policy.decode("DRAFT", read))
    }

    @Test fun admitOnlyVerifiedProfilesForTheLiveStrategyAndDistro() {
        val uml = ExecutionStrategy.USER_MODE_KERNEL
        val qemu = ExecutionStrategy.SOFTWARE_VIRTUALIZATION
        assertEquals(listOf(DESKTOP), policy.supported(uml, "ubuntu", "24.04", "full-smp-arm64", true))
        assertEquals(listOf(DESKTOP), policy.supported(uml, "debian", "13", "full-smp-arm64", true))
        assertTrue(policy.supported(uml, "debian", "13", "full-smp-arm64", false).isEmpty())
        assertTrue(policy.supported(uml, "debian", "13", "fast-up-arm64", true).isEmpty())
        assertTrue(policy.supported(uml, "ubuntu", "22.04", "full-smp-arm64", true).isEmpty())
        assertTrue(policy.supported(null, "debian", "13", null, true).isEmpty())
        assertTrue(policy.supported(ExecutionStrategy.HARDWARE_VIRTUALIZATION, "debian", "13", null, true).isEmpty())
        assertEquals(listOf(DESKTOP, "podman", "code-server", "docker-cli"),
            policy.supported(qemu, "debian", "13", null, false))
        assertEquals(listOf("podman", "code-server"), policy.supported(qemu, "ubuntu", "24.04", null, false))
    }

    private fun status(state: String, fields: String = "") =
        """{"version":1,"profile":"desktop-labwc","state":"$state"$fields}"""

    @Test fun malformedOrUnverifiedReceiptsCannotEnableTheDesktop() {
        val duplicate = status("planned", ""","state":"installed"""")
        val invalid = listOf(
            duplicate, status("installed"), status("ready"), status("awaiting-frame", ""","installed":true"""),
            status("planned").replace(DESKTOP, "docker-cli"), status("failed") + "x".repeat(4096),
        )
        for (payload in invalid) {
            assertThrows(IllegalArgumentException::class.java) { policy.verify(DESKTOP, payload) }
        }
    }

    @Test fun installedIsNotCapturedAndOpenNeverImpliesFirstFrameConfirmation() {
        val installed = policy.verify(DESKTOP, status("installed", ""","installed":true"""))
        assertEquals(listOf(Action.START), policy.actions(installed, "stopped", true, true))
        val capture = ""","installed":true,"capture":"verified","protocols":"verified","generation":"${"a".repeat(32)}","capture_generation":"${"a".repeat(32)}""""
        val waiting = policy.verify(DESKTOP, status("awaiting-frame", capture))
        assertFalse(waiting.ready())
        assertEquals(listOf(Action.STOP), policy.actions(waiting, "host-frame-confirmation", false, false))
        assertEquals(listOf(Action.ENABLE_OPEN, Action.STOP), policy.actions(waiting, "host-frame-confirmation", false, true))
        assertEquals(listOf(Action.OPEN, Action.STOP), policy.actions(waiting, "host-frame-confirmation", true, false))
        assertTrue(policy.verify(DESKTOP, status("ready", capture)).ready())
        val stale = capture.replace("capture_generation\":\"a", "capture_generation\":\"b")
        assertThrows(IllegalArgumentException::class.java) { policy.verify(DESKTOP, status("awaiting-frame", stale)) }
    }

    @Test fun transitionsPermitCancellationAndRecoveryButNoOverlappingJob() {
        fun allowed(state: String, phase: String) =
            policy.actions(policy.verify(DESKTOP, status(state)), phase, true, true)
        assertEquals(listOf(Action.INSTALL), allowed("planned", "none"))
        assertEquals(listOf(Action.CANCEL), allowed("installing", "packages"))
        assertEquals(listOf(Action.CANCEL), allowed("starting", "guest-capture"))
        assertTrue(allowed("starting", "stop").isEmpty())
        assertTrue(allowed("cancelled", "cancelling").isEmpty())
        assertEquals(listOf(Action.INSTALL), allowed("failed", "recovery-required"))
        assertEquals(listOf(Action.INSTALL), allowed("failed", "stop"))
    }
}
