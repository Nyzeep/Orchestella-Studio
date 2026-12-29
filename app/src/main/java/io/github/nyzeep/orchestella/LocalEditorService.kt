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
    data class StartRevision(val job: String, val verifiedBoot: String? = null, val currentBoot: String? = null)

    companion object {
        const val PORT = 8080
        private const val SHA = "e5cc78da1d631c6cf6162f9b18eeaa8ee9d3239e1a88bb99d0602cdc5fa1852d"
        private val uuid = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        private fun bootId(value: String) = value.matches(uuid) && value.any { it != '0' && it != '-' }

        private fun pinned(json: JSONObject, user: String) =
            GuestFeatureSessionPolicy.editorAccount(user) && json.opt("user") == user &&
                json.opt("distro") == "debian" && json.opt("distro_version") == "13" &&
                json.opt("architecture") == "arm64" && json.opt("input_sha256") == SHA &&
                json.opt("exposed") == false && json.opt("job_active") == false

        private fun runtime(json: JSONObject) = json.opt("code_server_version") == "4.141.0" &&
            json.opt("service_origin") == "http://127.0.0.1:8080"

        fun verified(payload: String?, user: String, expected: String?): Boolean {
            val status = LocalEditorReadiness.parse(payload) ?: return false
            if (!status.ready() || !status.authenticationConfigured() || status.exposed() ||
                expected != null && status.generation() != expected) return false
            // PROBE rechecks os-release, architecture, boot, systemd invocation, config and listener.
            // Require explicit booleans even if an older helper would default a missing field to false.
            val json = JSONObject(requireNotNull(payload))
            return pinned(json, user) && runtime(json) && json.opt("runtime_verified") == true &&
                json.opt("reason") == "none" && json.opt("phase") == "authenticated-http" &&
                json.opt("guest_relay") == false && json.opt("job_active_verified") == true &&
                json.opt("editor_unit_current") == true && json.opt("editor_data_version") == 1 &&
                json.opt("editor_scoped") == true
        }

        /** This classifies an existing editor's PROBE. Only VERIFIED can authorize access. */
        fun checkProbe(accepted: Boolean, kind: String, payload: String?, user: String, expected: String): EditorCheck {
            if (!accepted) {
                return if (kind == "features-unavailable" && payload == null) EditorCheck.UNAVAILABLE
                else EditorCheck.REJECTED
            }
            if (kind != "ok-features" || payload == null) return EditorCheck.REJECTED
            if (verified(payload, user, expected)) return EditorCheck.VERIFIED
            val state = LocalEditorReadiness.parse(payload) ?: return EditorCheck.REJECTED
            if (!state.installed() || state.state() != "failed" ||
                state.reason() !in setOf("command-timeout", "command-failed")) return EditorCheck.REJECTED
            val json = JSONObject(payload)
            // A read of systemd timed out. The controller clears the public generation, retaining
            // the prior job only. This is neither an authorization nor evidence of a stopped service.
            return if (pinned(json, user) && runtime(json) && json.opt("phase") == "verification-pending" &&
                json.opt("generation") == "none" && json.opt("job_id") == expected &&
                json.opt("job_active_verified") == true && json.opt("guest_relay") == false &&
                json.opt("editor_data_version") == 1 && !json.has("editor_unit_current") &&
                json.opt("runtime_verified") == false && json.opt("editor_scoped") == false &&
                json.opt("health") == "unverified" && json.opt("authenticationConfigured") == false
            ) EditorCheck.PROBE_PENDING else EditorCheck.REJECTED
        }

        fun stopped(payload: String?): Boolean {
            val status = LocalEditorReadiness.parse(payload) ?: return false
            val receipt = JSONObject(requireNotNull(payload))
            return status.state() in setOf("installed", "planned") && status.generation() == "none" &&
                receipt.opt("phase") == "stopped" && receipt.opt("exposed") == false &&
                receipt.opt("job_active_verified") == true && receipt.opt("job_active") == false &&
                receipt.opt("authenticationConfigured") == false
        }

        /** A plain stopped receipt never certifies the state of a service from a previous boot. */
        fun startRevision(payload: String?, user: String): String? =
            startRevision(payload, user, null)?.job

        /** Only the explicit project path can provide independent proof of an idle unit and port. */
        fun startRevision(payload: String?, user: String, currentBoot: (() -> String)?): StartRevision? {
            val state = LocalEditorReadiness.parse(payload) ?: return null
            if (!state.installed() || state.state() != "installed" || state.generation() != "none") return null
            val json = JSONObject(requireNotNull(payload))
            if (!pinned(json, user) || json.opt("editor_unit_current") != true ||
                json.opt("job_active_verified") != true || json.opt("authenticationConfigured") != false) return null
            val job = (json.opt("job_id") as? String)?.takeIf { it.matches(Regex("[0-9a-f]{32}")) } ?: return null
            if (state.reason() == "none" && json.opt("phase") in setOf("complete", "stopped")) return StartRevision(job)
            // profilectl clears the generation after reboot but retains the last verification phase.
            if (state.reason() != "restart-required" || json.opt("phase") != "authenticated-http" ||
                !runtime(json) || json.opt("generation") != "none" || json.opt("health") != "unverified" ||
                json.opt("guest_relay") != false || json.opt("runtime_verified") != false ||
                json.opt("editor_scoped") != false || json.opt("editor_data_version") != 1) return null
            val previous = (json.opt("verified_boot") as? String)?.takeIf { bootId(it) } ?: return null
            val actual = currentBoot?.invoke() ?: return null
            return if (actual != previous && bootId(actual)) StartRevision(job, previous, actual) else null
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

    fun check(client: BridgeClient, expected: String): EditorCheck =
        check(client, expected, null)

    fun check(
        client: BridgeClient,
        expected: String,
        onProbe: ((EditorTelemetry.ProbeSummary) -> Unit)?,
    ): EditorCheck = synchronized(client) {
        val target = instance(client)
        val response = client.feature("PROBE", "code-server")
        val payload = response.payload()
        onProbe?.invoke(summarizeProbe(response.accepted(), response.responseKind(), payload, expected))
        if (!current(client)) return@synchronized EditorCheck.OWNER_LOST
        checkProbe(response.accepted(), response.responseKind(), payload, target.defaultUser(), expected)
    }

    private fun summarizeProbe(
        accepted: Boolean,
        kind: String?,
        payload: String?,
        expected: String,
    ): EditorTelemetry.ProbeSummary {
        var state: String? = null
        var phase: String? = null
        var reason: String? = null
        var genPresent = false
        var genMatches = false
        if (payload != null) {
            try {
                val json = JSONObject(payload)
                state = json.opt("state") as? String
                phase = json.opt("phase") as? String
                reason = json.opt("reason") as? String
                val generation = json.opt("generation") as? String
                genPresent = !generation.isNullOrEmpty() && generation != "none"
                genMatches = !generation.isNullOrEmpty() && generation == expected
            } catch (_: Exception) {
                state = "unparsed"
            }
        }
        return EditorTelemetry.probeSummary(accepted, kind, state, phase, reason, genPresent, genMatches)
    }

    /** Pin the real directory chain as the provisioned account on a fresh private PTY. */
    fun directory(project: ProjectIdentity) = inspectDirectory(project) { guest, target -> guest.authorize(target) }

    fun restartEvidence(project: ProjectIdentity) =
        inspectDirectory(project) { guest, target -> guest.restartEvidence(target) }

    private fun <T> inspectDirectory(project: ProjectIdentity, inspect: (WebLabGuest, WebLabGuest.Target) -> T): T {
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
            val key = inspect(access, WebLabGuest.Target(account, project.name, project.previewEntry))
            if (!current(client)) throw ProjectProblem("实例已切换，请返回原项目。")
            return key
        } finally {
            timeout.cancel()
            child.close()
        }
    }

    /** Re-read under the component RPC lock. Never retry an ambiguous START. */
    fun startOnce(
        revision: StartRevision, project: ProjectIdentity, directory: String, allowed: () -> Boolean,
    ): String {
        val client = session.bridgeClient() ?: throw IOException("missing control channel")
        return synchronized(client) {
            val user = instance(client).defaultUser()
            val state = client.feature("PROBE", "code-server")
            val verified = if (!state.accepted() || !allowed()) null else startRevision(state.payload(), user) {
                val proof = restartEvidence(project)
                if (proof.directory() != directory) throw ProjectProblem("项目目录已变化，请重新检查。")
                proof.bootId()
            }
            if (verified != revision || !allowed())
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
