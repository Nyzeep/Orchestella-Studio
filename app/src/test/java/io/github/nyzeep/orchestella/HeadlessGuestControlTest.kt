package io.github.nyzeep.orchestella

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.flutterbridge.FlutterRestartHandoff
import io.github.nyzeep.orchestella.runtime.contract.BridgeClient
import io.github.nyzeep.orchestella.runtime.contract.BridgeControl
import io.github.nyzeep.orchestella.runtime.engineuml.UmlBridgeAdapter
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class HeadlessGuestControlTest {
    private class Guest : RuntimeOwnedSession {
        private val console = PipedInputStream()
        private val keepOpen = PipedOutputStream(console)
        private val fromHost = PipedInputStream()
        private val toGuest = PipedOutputStream(fromHost)
        private val fromGuest = PipedInputStream()
        private val toHost = PipedOutputStream(fromGuest)
        private val client = BridgeClient(fromGuest, toGuest)
        private val serving = AtomicBoolean()
        var clipboard: BridgeControl.Clipboard? = null
        val shutdown = AtomicBoolean()
        val resized = AtomicInteger()
        override fun waitFor() = 0
        override fun terminalInput() = ByteArrayOutputStream()
        override fun terminalOutput() = console
        override fun controlInput() = toGuest
        override fun controlOutput() = fromGuest
        override fun bridgeClient() = client
        override fun clipboardBridge() = clipboard
        override fun markBridgeServing() = serving.compareAndSet(false, true)
        override fun isRuntimeAlive() = true
        override fun stopRuntime(graceMs: Long): RuntimeProcessSupervisor.StopResult {
            close()
            return RuntimeProcessSupervisor.StopResult.CONFIRMED
        }

        override fun close() {
            listOf(keepOpen, console, toGuest, fromHost, toHost, fromGuest).forEach { it.close() }
        }

        fun startAgent(token: String) = thread(isDaemon = true) {
            try {
                UmlBridgeAdapter(fromHost, toHost, token, { cols, _ ->
                    resized.set(cols)
                    true
                }, { action ->
                    shutdown.set(action == BridgeControl.PowerAction.SHUTDOWN)
                    true
                }).serve()
            } catch (_: java.io.IOException) {
                // Session teardown closes the pipes.
            }
        }
    }

    private fun fixture(test: (String, String, String, Guest) -> Unit) {
        val id = UUID.randomUUID().toString()
        val token = "a".repeat(64)
        val generation = InstanceLaunchGuard.begin(id)
        val guest = Guest()
        ExecutionSessionRegistry.register(id, guest)
        try {
            test(id, generation, token, guest)
        } finally {
            ExecutionSessionRegistry.unregister(id)
            InstanceLaunchGuard.end(id)
        }
    }

    private fun launch(id: String, generation: String, token: String) =
        InstanceLaunchCoordinator.LaunchOutcome.Launched(
            InstanceLaunchCoordinator.LaunchNavigation(token, id, "server", "guest"),
            false, null, sessionGeneration = generation,
        )

    @Test fun newBootSupportsPowerAndLaterTerminalWithoutOpeningAnActivity() = fixture { id, generation, token, guest ->
        guest.startAgent(token)
        val control = requireNotNull(HeadlessGuestControl.start(launch(id, generation, token)))
        assertTrue("control must be authenticated without a terminal", control.awaitReady(5_000))
        assertFalse("terminal attachment must reuse the reader", guest.markBridgeServing())
        assertTrue(guest.bridgeClient().resize(108, 32).accepted())
        assertEquals(108, guest.resized.get())
        FlutterRestartHandoff.requestShutdown(guest)
        assertTrue(guest.shutdown.get())
    }

    @Test fun timeoutDoesNotReplayStartupOrPreventLateAuthentication() = fixture { id, generation, token, guest ->
        assertNull(HeadlessGuestControl.start(launch(id, "stale", token)))
        val control = requireNotNull(HeadlessGuestControl.start(launch(id, generation, token)))
        assertFalse(control.awaitReady(10))
        guest.startAgent(token)
        assertTrue(control.awaitReady(5_000))
        assertFalse(control.onClipboardPut("untrusted"))
        assertNull(control.onClipboardGet())
        ExecutionSessionRegistry.unregister(id)
        assertFalse(control.awaitReady(10))
    }

    @Test fun wrongTokenNeverConfirmsControl() = fixture { id, generation, token, guest ->
        guest.startAgent(token)
        val control = requireNotNull(HeadlessGuestControl.start(launch(id, generation, "b".repeat(64))))
        assertFalse(control.awaitReady(5_000))
        assertFalse(guest.shutdown.get())
    }

    @Test fun guestUiCallbacksRequireAnAttachedTerminalAndRespectItsDetachment() = fixture { id, generation, token, guest ->
        guest.startAgent(token)
        val control = requireNotNull(HeadlessGuestControl.start(launch(id, generation, token)))
        assertTrue(control.awaitReady(5_000))
        val owner = requireNotNull(ExecutionSessionRegistry.getLiveSession(id)).holder()
        var notifications = 0
        var urls = 0
        var value = "host"
        guest.clipboard = object : BridgeControl.Clipboard {
            override fun onClipboardGet() = value
            override fun onClipboardPut(text: String): Boolean {
                value = text
                return true
            }
        }
        fun bind() = owner.bindTerminalActions(
            BridgeControl.Seams.of({ _, _ -> notifications++; true }, { _ -> urls++; true }),
        )
        fun checkBlocked() {
            assertFalse(control.notify("title", "message"))
            assertFalse(control.openUrl("https://example.org"))
            assertFalse(control.onClipboardPut("background"))
            assertNull(control.onClipboardGet())
        }
        checkBlocked()
        val stale = bind()
        val attached = bind()
        stale.run()
        assertTrue(control.notify("title", "message"))
        assertTrue(control.openUrl("https://example.org"))
        assertEquals("host", control.onClipboardGet())
        assertTrue(control.onClipboardPut("foreground"))
        attached.run()
        checkBlocked()
        assertEquals("foreground", value)
        assertEquals(1, notifications)
        assertEquals(1, urls)
    }
}
