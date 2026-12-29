package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.PersistentTerminalSessionPool.StopIntent
import io.github.nyzeep.orchestella.runtime.contract.BridgeClient
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import org.json.JSONObject
import java.io.IOException
import java.util.Timer
import java.util.concurrent.TimeUnit
import kotlin.concurrent.schedule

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
                json.opt("runtime_verified") == true && json.opt("editor_scoped") == true &&
                json.opt("job_active") == false
        }

        fun stopped(payload: String?): Boolean {
            val status = LocalEditorReadiness.parse(payload) ?: return false
            val receipt = JSONObject(requireNotNull(payload))
            return status.state() in setOf("installed", "planned") && status.generation() == "none" &&
                receipt.opt("phase") == "stopped" && receipt.opt("exposed") == false &&
                receipt.opt("job_active_verified") == true && receipt.opt("job_active") == false &&
                receipt.opt("authenticationConfigured") == false
        }

        /** The stopped job is the revision to which an explicit Start click applies. */
        fun startRevision(payload: String?, user: String): String? {
            val state = LocalEditorReadiness.parse(payload) ?: return null
            if (!state.installed() || state.state() != "installed" || state.generation() != "none" ||
                state.reason() != "none" || !GuestFeatureSessionPolicy.editorAccount(user)) return null
            val json = JSONObject(requireNotNull(payload))
            if (json.opt("editor_unit_current") != true || json.opt("job_active_verified") != true ||
                json.opt("job_active") != false || json.opt("exposed") != false || json.opt("user") != user ||
                json.opt("authenticationConfigured") != false || json.opt("input_sha256") != SHA ||
                json.opt("distro") != "debian" || json.opt("distro_version") != "13" ||
                json.opt("architecture") != "arm64" || json.opt("phase") !in setOf("complete", "stopped")) return null
            return (json.opt("job_id") as? String)?.takeIf { it.matches(Regex("[0-9a-f]{32}")) }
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
        if (stopped(payload)) {
            reservation?.close()
            reservation = null
        }
    }

    fun authenticated(client: BridgeClient, expected: String?): Boolean = synchronized(client) {
        val target = instance(client)
        val response = client.feature("PROBE", "code-server")
        response.accepted() && verified(response.payload(), target.defaultUser(), expected) && current(client)
    }

    /** Pin the real directory chain as the provisioned account on a fresh private PTY. */
    fun directory(project: ProjectIdentity): String {
        val client = session.bridgeClient() ?: throw IOException("missing control channel")
        val account = instance(client).defaultUser()
        if (project.instanceId != id || project.root != ProjectRoots.PRIVATE)
            throw ProjectProblem("请在当前实例的普通用户目录中选择项目。")
        val hub = session.secondaryTerminals() ?: throw ProjectProblem("请等待独立终端可用。")
        val child = hub.open(132, 32, 5000)
        val timeout = Timer("editor-project-check", true)
        try {
            timeout.schedule(15000) { runCatching { child.close() } }
            val access = WebLabGuest(child.terminalOutput(), child.terminalInput()) { current(client) }
            val key = access.authorize(WebLabGuest.Target(account, project.name, project.previewEntry))
            if (!current(client)) throw ProjectProblem("实例已切换，请返回原项目。")
            return key
        } finally {
            timeout.cancel()
            child.close()
        }
    }

    /** Re-read under the component RPC lock. Never retry an ambiguous START. */
    fun startOnce(revision: String, allowed: () -> Boolean): String {
        val client = session.bridgeClient() ?: throw IOException("missing control channel")
        return synchronized(client) {
            val user = instance(client).defaultUser()
            val state = client.feature("PROBE", "code-server")
            if (!state.accepted() || startRevision(state.payload(), user) != revision || !allowed())
                throw ProjectProblem("服务或项目状态已变化，请重新检查。")
            before(client, "START")
            if (!current(client) || !allowed()) throw ProjectProblem("本次启动确认已失效。")
            val result = client.feature("START", "code-server")
            if (!result.accepted()) throw ProjectProblem("启动请求未获确认，请检查服务状态。")
            result.payload() ?: throw ProjectProblem("未收到启动回执，请检查服务状态。")
        }
    }

    /** One confirmed mutation, followed only by generation-checked status reads. */
    fun stop(expected: String): Boolean {
        val client = session.bridgeClient() ?: return false
        synchronized(client) {
            if (!authenticated(client, expected)) return false
            before(client, "STOP")
            if (!current(client) || !client.feature("STOP", "code-server").accepted()) return false
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
        while (System.nanoTime() < deadline && current(client)) {
            synchronized(client) {
                if (!current(client)) return false
                val response = client.feature("STATUS", "code-server")
                if (response.accepted()) {
                    observe(client, response.payload())
                    if (stopped(response.payload())) return reservation == null && current(client)
                    val state = LocalEditorReadiness.parse(response.payload())
                    if (state?.ready() == true && state.generation() != expected) return false
                }
            }
            Thread.sleep(400)
        }
        return false
    }

    @Throws(IOException::class)
    fun open(): ExecutionSession.ServiceForward = openBound(null)

    fun openBound(expected: String?): ExecutionSession.ServiceForward {
        val client = session.bridgeClient() ?: throw IOException("missing control channel")
        return synchronized(client) {
            if (!authenticated(client, expected)) throw IOException("editor verification failed")
            before(client, "START")
            requireNotNull(reservation).open { current(client) }
        }
    }
}
