package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.PersistentTerminalSessionPool.StopIntent
import io.github.nyzeep.orchestella.runtime.contract.BridgeControl
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

/** A boot that does not open TerminalActivity still needs its authenticated control reader. */
internal class HeadlessGuestControl private constructor(
    private val holder: PersistentTerminalSessionPool.SessionHolder,
) : BridgeConnector.Events, BridgeControl.Notification, BridgeControl.UrlOpener, BridgeControl.Clipboard {
    private val session = holder.rawSession()
    private val ready = CompletableFuture<Boolean>()

    private fun current() = holder.hasOwner() && holder.stopIntent() == StopIntent.NONE &&
        ExecutionSessionRegistry.generation(holder.instanceId(), session) == holder.generation() &&
        !InstanceLaunchGuard.isSuperseded(holder.instanceId(), holder.generation())

    private fun serve(token: String) {
        try {
            if (!current()) return
            val client = session.bridgeClient() ?: return
            if (!current()) return
            if (!session.markBridgeServing()) {
                // An interactive terminal won the claim. It owns the handshake.
                ready.complete(client.awaitReady(READY_TIMEOUT_MS))
                return
            }
            BridgeConnector().serveSession(session, token, 0, 0, this, this, this, this)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (failure: Exception) {
            if (current()) android.util.Log.w("OrchestellaBridge", "Control ended: ${failure.javaClass.simpleName}")
        } finally {
            ready.complete(false)
        }
    }

    // No guest-driven UI is enabled by the background launch. A clipboard
    // provider must be explicitly registered by the existing desktop session.
    private fun actions() = if (current()) holder.terminalActions() else null
    override fun notify(title: String, message: String) = actions()?.notification()?.notify(title, message) == true
    override fun openUrl(url: String) = actions()?.urlOpener()?.openUrl(url) == true
    override fun onClipboardPut(text: String) = actions() != null && session.clipboardBridge()?.onClipboardPut(text) == true
    override fun onClipboardGet(): String? = if (actions() != null) session.clipboardBridge()?.onClipboardGet() else null
    override fun onReady() = Unit
    override fun onResize(columns: Int, rows: Int) = Unit
    override fun onPong() {
        ready.complete(true)
    }

    /** The caller waits only on the launch worker. The session owns the reader after this deadline. */
    fun awaitReady(timeoutMs: Long = READY_TIMEOUT_MS): Boolean = try {
        ready.get(timeoutMs, TimeUnit.MILLISECONDS) && current() && session.bridgeClient()?.isReady == true
    } catch (_: TimeoutException) {
        false
    }

    companion object {
        private const val READY_TIMEOUT_MS = 60_000L

        @JvmStatic
        fun start(launch: InstanceLaunchCoordinator.LaunchOutcome.Launched): HeadlessGuestControl? {
            val navigation = launch.navigation
            val owner = ExecutionSessionRegistry.getLiveSession(navigation.instanceId)?.holder() ?: return null
            if (owner.generation() != launch.sessionGeneration) return null
            val control = HeadlessGuestControl(owner)
            if (!control.current()) return null
            thread(isDaemon = true, name = "headless-bridge-serve") { control.serve(navigation.bridgeToken) }
            return control
        }
    }
}
