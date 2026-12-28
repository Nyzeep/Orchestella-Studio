package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.DesktopGraphicsEvidence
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
    private val read = mapOf("instanceId" to UUID.randomUUID().toString(), "profile" to DESKTOP, "page" to 1)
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
        assertNull(policy.decode("STATUS", read - "page"))
        assertNull(policy.decode("STATUS", read + ("page" to 0)))
        assertNull(policy.decode("STATUS", read + ("page" to "1")))
        assertNull(policy.decode("OPEN", pinned + ("instanceId" to "../instance")))
        assertNull(policy.decode("ENABLE_OPEN", pinned + ("profile" to "code-server")))
        assertNull(policy.decode("INSTALL", pinned + ("command" to "ignored")))
        assertNull(policy.decode("START", pinned + ("profile" to "docker-engine")))
        assertNull(policy.decode("EXPOSE", pinned + ("profile" to "code-server")))
        assertNull(policy.decode("CONFIRM-FRAME", pinned))
    }

    @Test fun newPageCanReadBeforeOldDisposeAndLateCompletionsCannotClearItsWork() {
        val requests = GuestDesktopPolicy.PageRequests()
        val first = requireNotNull(policy.decode("STATUS", read))
        val second = first.copy(page = 2)
        assertTrue(requests.begin(first))
        assertFalse(requests.begin(first.copy()))
        assertFalse(requests.begin(second.copy(action = Action.OPEN, generation = "boot")))
        assertTrue(requests.begin(second))
        assertFalse(requests.current(first))
        requests.leave(first.page)
        requests.finish(first)
        assertTrue(requests.current(second))
        requests.finish(second)
        assertFalse(requests.begin(first))
        assertFalse(requests.begin(second.copy(id = UUID.randomUUID().toString())))
        val open = second.copy(action = Action.ENABLE_OPEN, generation = "boot")
        assertTrue(requests.begin(open))
        requests.pause()
        assertFalse(requests.current(open))
        val resumed = second.copy()
        assertTrue(requests.begin(resumed))
        requests.finish(second)
        assertTrue(requests.current(resumed))
        requests.leave(resumed.page)
        assertFalse(requests.current(resumed))
        assertFalse(requests.begin(open))
        assertFalse(requests.begin(resumed.copy()))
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
        assertEquals(listOf(DESKTOP, "code-server"), policy.supported(uml, "debian", "13", "full-smp-arm64", true, "orchdev"))
        for (user in listOf(null, "root", "nobody", "", "bad/path")) {
            assertEquals(listOf(DESKTOP), policy.supported(uml, "debian", "13", "full-smp-arm64", true, user))
        }
        assertTrue(policy.supported(uml, "debian", "12", "full-smp-arm64", true).isEmpty())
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

    @Test fun staticDesktopBlockersExplainWhichPrerequisiteIsMissingWithoutOfferingQa() {
        fun why(
            engine: ExecutionStrategy = ExecutionStrategy.USER_MODE_KERNEL,
            kernel: String? = "full-smp-arm64", bundled: Boolean = true, qa: Boolean = false,
        ) = policy.unsupportedDesktop(engine, kernel, bundled, qa)
        assertTrue(why(bundled = false).contains("未包含 UML 完整档"))
        assertTrue(why(kernel = "fast-up-arm64").contains("未使用 UML 完整档"))
        assertTrue(why().contains("尚未开放 UML 桌面"))
        assertFalse(why().contains("QA"))
        assertTrue(why(qa = true).contains("Ubuntu 24.04"))
        assertTrue(why(ExecutionStrategy.SOFTWARE_VIRTUALIZATION).contains("Debian 13"))
        assertTrue(why(ExecutionStrategy.HARDWARE_VIRTUALIZATION).contains("当前引擎不支持"))
    }

    @Test fun desktopNeedsBothACurrentCaptureAndInputBeforeOptInOrOpen() {
        val generation = "a".repeat(32)
        val captured = policy.verify(DESKTOP, status("awaiting-frame",
            ""","installed":true,"capture":"verified","protocols":"verified","generation":"$generation","capture_generation":"$generation""""))
        fun blocked(
            capture: Boolean = true, input: Boolean = true, display: Boolean = true,
            allowed: Boolean = false, optIn: Boolean = true, setup: Boolean = true,
        ) = policy.entryBlocker(captured, DesktopGraphicsEvidence(capture, input, false, null),
            display, allowed, optIn, setup)

        assertNull(blocked())
        assertNull(blocked(allowed = true, optIn = false))
        assertTrue(blocked(setup = false)!!.contains("未开放"))
        assertTrue(blocked(display = false)!!.contains("没有显示连接"))
        assertTrue(blocked(optIn = false)!!.contains("显示连接尚未就绪"))
        for (enabled in listOf(false, true)) {
            assertTrue(blocked(capture = false, allowed = enabled)!!.contains("尺寸"))
            assertTrue(blocked(input = false, allowed = enabled)!!.contains("键盘或指针"))
        }
    }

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
        val ready = policy.verify(DESKTOP, status("ready", capture))
        assertTrue(ready.ready())
        assertFalse(policy.needsRecovery(ready, "complete"))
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

    @Test fun recoveryRetainsTheReportedCauseAndNeverInstallsOverAnActiveJob() {
        fun observed(state: String, reason: String) =
            policy.verify(DESKTOP, status(state, ""","reason":"$reason""""))
        for ((state, phase, reason) in listOf(
            Triple("failed", "install", "apt-failed"),
            Triple("installing", "recovery-required", "none"),
            Triple("planned", "none", "interrupted"),
            Triple("installing", "packages", "busy"),
            Triple("failed", "identity", "ordinary-user-missing"),
        )) {
            val snapshot = observed(state, reason)
            assertEquals(reason, snapshot.reason())
            assertTrue(policy.needsRecovery(snapshot, phase))
            val available = policy.actions(snapshot, phase, false, false)
            assertEquals(state != "installing", Action.INSTALL in available)
        }
        assertFalse(policy.needsRecovery(observed("planned", "none"), "none"))
        val installed = policy.verify(DESKTOP, status("installed", ""","installed":true"""))
        assertFalse(policy.needsRecovery(installed, "complete"))
    }

    @Test fun packageVersionsKeepExactValuesInStableOrderWithoutOtherGuestFields() {
        val packages = linkedMapOf(
            "wayvnc" to "0.9.1+dfsg1-9+deb13u1+b1",
            "labwc" to "0.8.3~rc1-1",
            "foot" to "1:1.20.2-2+b1",
            "grim" to "1.4.1-1",
            "private" to "unrelated",
            "podman" to "5.4.2",
            "waybar" to "0.11\ninvalid",
            "python3" to 3,
        )
        assertEquals(
            "foot 1:1.20.2-2+b1 · grim 1.4.1-1 · labwc 0.8.3~rc1-1 · wayvnc 0.9.1+dfsg1-9+deb13u1+b1",
            policy.versions(DESKTOP, packages::get),
        )
        assertEquals("podman 5.4.2", policy.versions("podman", packages::get))
        assertNull(policy.versions(DESKTOP) { null })
        assertNull(policy.versions(DESKTOP) { "" })
        assertNull(policy.versions(DESKTOP) { "1".repeat(97) })
        assertNull(policy.versions("other", packages::get))
    }
}
