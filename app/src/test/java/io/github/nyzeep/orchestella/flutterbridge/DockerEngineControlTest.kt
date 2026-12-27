package io.github.nyzeep.orchestella.flutterbridge

import android.app.Activity
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ExecutionSessionRegistry
import io.github.nyzeep.orchestella.RuntimeOwnedSession
import io.github.nyzeep.orchestella.RuntimeProcessSupervisor
import io.github.nyzeep.orchestella.SettingsManager
import io.github.nyzeep.orchestella.runtime.contract.BridgeClient
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.CapabilityMatrix
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.time.Clock
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class DockerEngineControlTest {
    private class Session(
        replies: String,
        val matrix: CapabilityMatrix = CapabilityMatrix.softwareVirtualizationBaseline(),
    ) : RuntimeOwnedSession {
        val wire = ByteArrayOutputStream()
        private val input = ByteArrayInputStream(("ORCHESTELLA/READY 1\n" + replies).toByteArray())
        val client = BridgeClient(input, wire)
        private val console = PipedInputStream()
        private val keepOpen = PipedOutputStream(console)
        override fun waitFor() = 0
        override fun capabilityMatrix() = matrix
        override fun hasAvailableSecondaryTerminal() = true
        override fun terminalInput() = ByteArrayOutputStream()
        override fun terminalOutput() = console
        override fun controlInput() = wire
        override fun controlOutput() = input
        override fun bridgeClient() = client
        @Volatile private var running = true
        override fun isRuntimeAlive() = running
        override fun stopRuntime(graceMs: Long): RuntimeProcessSupervisor.StopResult {
            close()
            return RuntimeProcessSupervisor.StopResult.CONFIRMED
        }

        override fun close() {
            running = false
            keepOpen.close()
            console.close()
        }

        fun authenticate() {
            assertTrue(client.handshake("a".repeat(64)).accepted())
            wire.reset()
        }
    }

    private fun fixture(test: (OrchestellaHostApi, String, String) -> Unit) {
        Robolectric.buildActivity(Activity::class.java).setup().use { source ->
            val activity = source.get()
            val files = activity.filesDir.toPath()
            val store = InstanceLifecycle.FileStore(files.resolve("instances"))
            val creator = InstanceLifecycle.Controller(store, Clock.systemUTC())
            fun create(name: String) = creator.create(
                InstanceLifecycle.DistroReference("debian", "13"), files.resolve("$name.raw"),
            ).id()
            val active = create("active")
            val selected = create("selected")
            val settings = SettingsManager(activity).apply { lastActiveInstanceId = active }
            val host = AndroidWorkspaceHostPort(activity, store, { error("unexpected start") }, { _, _ -> error("unexpected stop") })
            val controller = FlutterWorkspaceController(host, settings, ThemeStore(activity))
            try {
                test(controller, active, selected)
                assertEquals(active, settings.lastActiveInstanceId)
                assertNull(shadowOf(activity).nextStartedActivity)
            } finally {
                ExecutionSessionRegistry.unregister(active)
                ExecutionSessionRegistry.unregister(selected)
            }
        }
    }

    private fun response(state: String, fields: String = "") =
        """ORCHESTELLA/OK features {"version":1,"profile":"docker-engine","state":"$state"$fields}""" + "\n"

    @Test fun diagnosticsNeverBorrowTheLastGuestOrWriteToItsBridge() = fixture { api, active, id ->
        val session = Session("").apply { authenticate() }
        ExecutionSessionRegistry.register(active, session)
        for (unavailable in listOf(null, "missing", id)) {
            val page = api.getGuestFeatures(unavailable)
            assertTrue(page.toolchainCommand.isEmpty())
            assertFalse(page.features.any { it.profileId == "dev-toolchain" && it.available })
            if (unavailable == null) assertEquals(active, page.instanceId)
            if (unavailable == "missing") assertNull(page.instanceId)
        }
        val selected = api.getGuestFeatures(active)
        assertTrue(selected.toolchainCommand.contains("id -u"))
        assertTrue(selected.toolchainCommand.contains("apt-get"))
        val guide = selected.features.single { it.profileId == "dev-toolchain" }
        assertEquals(selected.toolchainCommand, guide.recommendedCommand)
        assertFalse(guide.statusLabel.contains("可用于"))
        val files = selected.features.single { it.profileId == "file-exchange" }
        assertTrue(files.statusLabel.contains("目录写入未验证"))
        assertEquals(0, session.wire.size())
    }

    @Test fun selectedGuestGetsOnlyFixedProfileCommandsAndVerifiedState() = fixture { api, active, id ->
        val a = Session("").apply { authenticate() }
        val b = Session(
            response("planned") +
                response("installing", ""","phase":"packages"""") +
                response("cancelled", ""","phase":"cancelling"""") +
                response("installed", ""","installed":true,"versions":{"docker.io":"26.1.5+dfsg1"}""") +
                response("starting", ""","phase":"container-run","installed":true""") +
                response("ready", ""","installed":true,"generation":"${"b".repeat(32)}","docker_daemon":"verified","docker_seccomp":"verified","docker_storage":"overlay2","container_info":"verified","container_run":"verified"""") +
                response("starting", ""","phase":"stop","installed":true"""),
        ).apply { authenticate() }
        ExecutionSessionRegistry.register(active, a)
        ExecutionSessionRegistry.register(id, b)
        assertEquals(id, api.getGuestFeatures(id).instanceId)
        val first = api.dockerEngine(id, DockerEngineAction.STATUS, null)
        assertEquals("planned", first.state)
        val generation = requireNotNull(first.sessionGeneration)
        fun act(action: DockerEngineAction) = api.dockerEngine(id, action, generation)
        assertEquals("packages", act(DockerEngineAction.INSTALL).phase)
        assertEquals("cancelling", act(DockerEngineAction.CANCEL).phase)
        assertEquals("26.1.5+dfsg1", act(DockerEngineAction.STATUS).engineVersion)
        assertEquals("starting", act(DockerEngineAction.START).state)
        assertEquals("ready", act(DockerEngineAction.STATUS).state)
        assertEquals("stop", act(DockerEngineAction.STOP).phase)
        val expected = listOf("STATUS", "INSTALL", "CANCEL", "STATUS", "START", "STATUS", "STOP")
        assertEquals(expected.joinToString("") { "ORCHESTELLA/FEATURES 1 $it docker-engine\n" }, b.wire.toString())
        assertEquals(0, a.wire.size())
    }

    @Test fun missingStoppedUnauthenticatedAndReplacedSessionsCannotReceiveCommands() = fixture { api, _, id ->
        assertNull(api.getGuestFeatures("missing").instanceId)
        assertEquals("unavailable", api.dockerEngine(id, DockerEngineAction.STATUS, null).state)
        val original = Session(response("planned"))
        ExecutionSessionRegistry.register(id, original)
        assertEquals("unavailable", api.dockerEngine(id, DockerEngineAction.STATUS, null).state)
        assertEquals(0, original.wire.size())
        original.authenticate()
        val generation = requireNotNull(api.dockerEngine(id, DockerEngineAction.STATUS, null).sessionGeneration)
        ExecutionSessionRegistry.unregister(id)
        val replacement = Session("").apply { authenticate() }
        ExecutionSessionRegistry.register(id, replacement)
        for (g in listOf(null, generation)) {
            assertEquals("unavailable", api.dockerEngine(id, DockerEngineAction.INSTALL, g).state)
        }
        assertEquals("unavailable", api.dockerEngine(id, DockerEngineAction.STATUS, generation).state)
        assertEquals("unavailable", api.dockerEngine("missing", DockerEngineAction.INSTALL, generation).state)
        assertEquals(0, replacement.wire.size())
    }

    @Test fun ambiguousStatusIsScopedAndDoesNotInventAnIdentityFailureOrReplayMutations() = fixture { api, _, id ->
        val unavailable = "ORCHESTELLA/ERROR features-unavailable\n"
        val session = Session(
            response("installing", ""","phase":"packages"""") +
                unavailable +
                response("installed", ""","installed":true,"phase":"complete"""") +
                unavailable +
                "ORCHESTELLA/ERROR unsupported-command\n",
        ).apply { authenticate() }
        ExecutionSessionRegistry.register(id, session)
        val boot = requireNotNull(api.dockerEngine(id, DockerEngineAction.STATUS, null).sessionGeneration)
        val interrupted = api.dockerEngine(id, DockerEngineAction.STATUS, boot)
        assertEquals("unavailable", interrupted.state)
        assertEquals("features-unavailable", interrupted.reason)
        assertEquals(boot, interrupted.sessionGeneration)
        assertFalse(interrupted.message.orEmpty().contains("缺少"))
        assertEquals("installed", api.dockerEngine(id, DockerEngineAction.STATUS, boot).state)
        val uncertainStart = api.dockerEngine(id, DockerEngineAction.START, boot)
        assertNull(uncertainStart.sessionGeneration)
        assertNull(uncertainStart.reason)
        assertTrue(uncertainStart.message.orEmpty().contains("未确认"))
        val unsupported = api.dockerEngine(id, DockerEngineAction.STATUS, null)
        assertTrue(unsupported.message.orEmpty().contains("unsupported-command"))
        assertNull(unsupported.sessionGeneration)
        assertNull(unsupported.reason)
        val expected = listOf("STATUS", "STATUS", "STATUS", "START", "STATUS")
        assertEquals(expected.joinToString("") { "ORCHESTELLA/FEATURES 1 $it docker-engine\n" }, session.wire.toString())
    }

    @Test fun rejectsWrongProfilesUnverifiedReadyAndUnsupportedAgents() = fixture { api, _, id ->
        val session = Session(
            response("installed", ""","installed":true""").replace("docker-engine", "docker-cli") +
                response("ready", ""","installed":true""") +
                "ORCHESTELLA/ERROR features-unavailable\n" +
                response("failed", ""","reason":"package-install-failed""""),
        ).apply { authenticate() }
        ExecutionSessionRegistry.register(id, session)
        fun status() = api.dockerEngine(id, DockerEngineAction.STATUS, null)
        repeat(2) { assertEquals("unavailable", status().state) }
        assertTrue(status().message.orEmpty().contains("features-unavailable"))
        assertEquals("package-install-failed", status().reason)
    }

    @Test fun onlyDebianQemuAndIsolatedFullUmlAreAdmitted() {
        val qemu = ExecutionStrategy.SOFTWARE_VIRTUALIZATION
        val uml = ExecutionStrategy.USER_MODE_KERNEL
        assertTrue(DockerEngineControl.supported(qemu, "debian", "13", null, false))
        assertFalse(DockerEngineControl.supported(qemu, "debian", "12", null, true))
        assertFalse(DockerEngineControl.supported(qemu, "ubuntu", "24.04", null, true))
        assertTrue(DockerEngineControl.supported(uml, "debian", "13", "full-smp-arm64", true))
        assertFalse(DockerEngineControl.supported(uml, "debian", "13", "full-smp-arm64", false))
        assertFalse(DockerEngineControl.supported(uml, "debian", "13", "fast-up-arm64", true))
        assertFalse(DockerEngineControl.supported(ExecutionStrategy.HARDWARE_VIRTUALIZATION, "debian", "13", null, true))
    }

    @Test fun legacyMetadataCannotBypassLiveUmlPolicy() = fixture { api, _, id ->
        val session = Session("", CapabilityMatrix.userModeKernelBaseline()).apply { authenticate() }
        ExecutionSessionRegistry.register(id, session)
        assertEquals("unavailable", api.dockerEngine(id, DockerEngineAction.STATUS, null).state)
        assertEquals(0, session.wire.size())
    }
}
