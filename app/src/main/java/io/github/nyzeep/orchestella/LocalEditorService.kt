package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.PersistentTerminalSessionPool.StopIntent
import io.github.nyzeep.orchestella.runtime.contract.BridgeClient
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import org.json.JSONObject
import java.io.IOException

/** Only constructed for an admitted persistent W04 launch. Serialize mutations with its bridge RPCs. */
internal class LocalEditorService(
    private val session: UmlInstanceLauncher.Session,
    private val id: String,
    private val store: InstanceLifecycle.Store,
) {
    companion object {
        const val PORT = 8080
        private const val SHA = "e5cc78da1d631c6cf6162f9b18eeaa8ee9d3239e1a88bb99d0602cdc5fa1852d"

        fun verified(payload: String?, user: String, expected: String?): Boolean {
            val status = LocalEditorReadiness.parse(payload) ?: return false
            if (!status.ready() || !status.authenticationConfigured() || status.exposed() ||
                expected != null && status.generation() != expected) return false
            // PROBE rechecks os-release, architecture, boot, systemd invocation, config and listener.
            // Require explicit booleans even if an older helper would default a missing field to false.
            val json = JSONObject(requireNotNull(payload))
            return json.opt("distro") == "debian" && json.opt("distro_version") == "13" &&
                json.opt("architecture") == "arm64" && json.opt("user") == user && GuestFeatureSessionPolicy.editorAccount(user) &&
                json.opt("service_origin") == "http://127.0.0.1:8080" && json.opt("exposed") == false &&
                json.opt("code_server_version") == "4.141.0" && json.opt("input_sha256") == SHA &&
                json.opt("runtime_verified") == true && json.opt("job_active") == false
        }
    }

    private var reservation: UmlPasstNetwork.PrivateService? = null

    private fun current(client: BridgeClient): Boolean {
        val boot = session.launchGeneration()
        // A concurrent control RPC briefly clears isReady during its reauthentication barrier.
        return client.isControlAuthenticated && session.editorService() === this &&
            ExecutionSessionRegistry.generation(id, session) == boot &&
            !InstanceLaunchGuard.isSuperseded(id, boot) && ExecutionSessionRegistry.stopIntent(id, session) == StopIntent.NONE &&
            session.bridgeClient() === client
    }

    private fun instance(client: BridgeClient): InstanceLifecycle.Instance {
        val instance = store.load(id)
        if (!current(client) || instance.id() != id || !LocalEditorReadiness.supported(instance, session)) {
            throw IOException("stale editor owner")
        }
        return instance
    }

    // Called under the authenticated client's monitor, including status reconciliation. A lost
    // START acknowledgement must leave the exclusion in place until a confirmed STOP or VM exit.
    fun before(client: BridgeClient, action: String) {
        if (action == "INSTALL") {
            instance(client)
            reservation?.disconnect()
        } else if (action == "START") {
            instance(client)
            val network = session.portForwardingEngine() as? UmlPasstNetwork ?: throw IOException("missing relay")
            if (reservation == null) reservation = network.reserveService(PORT)
        } else if (action == "STOP" || action == "CANCEL") {
            reservation?.disconnect()
        }
    }

    fun observe(client: BridgeClient, payload: String?) {
        if (reservation == null || !current(client)) return
        val status = LocalEditorReadiness.parse(payload) ?: return
        if (!status.ready()) reservation?.disconnect()
        if (status.state() !in setOf("installed", "planned") || status.exposed() ||
            status.generation() != "none") return
        val json = JSONObject(requireNotNull(payload))
        if (json.opt("phase") == "stopped" && json.opt("job_active") == false && json.opt("exposed") == false) {
            reservation?.close()
            reservation = null
        }
    }

    fun authenticated(client: BridgeClient, expected: String?): Boolean = synchronized(client) {
        val target = instance(client)
        val response = client.feature("PROBE", "code-server")
        response.accepted() && verified(response.payload(), target.defaultUser(), expected) && current(client)
    }

    @Throws(IOException::class)
    fun open(): ExecutionSession.ServiceForward {
        val client = session.bridgeClient() ?: throw IOException("missing control channel")
        return synchronized(client) {
            if (!authenticated(client, null)) throw IOException("editor verification failed")
            before(client, "START")
            requireNotNull(reservation).open { current(client) }
        }
    }
}
