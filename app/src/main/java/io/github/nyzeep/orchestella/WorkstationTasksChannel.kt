package io.github.nyzeep.orchestella

import android.content.Intent
import androidx.lifecycle.Lifecycle
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import io.github.nyzeep.orchestella.PersistentTerminalSessionPool.StopIntent
import io.github.nyzeep.orchestella.flutterbridge.OrchestellaFlutterActivity
import io.github.nyzeep.orchestella.flutterbridge.InstallProgress
import io.github.nyzeep.orchestella.flutterbridge.maintenanceStatus
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The observer stores no guest payload, path, port or credentials. */
internal class EditorChecks {
    private val receipts = ConcurrentHashMap<String, Pair<String, String>>()

    fun observe(id: String, boot: String, payload: String?) {
        val status = payload?.let(LocalEditorReadiness::parse)
        val state = when {
            status?.reason() == "editor-upgrade-required" -> "repair"
            LocalEditorReadiness.ready(status) -> "verified"
            status?.state() in setOf("installing", "starting", "planned", "installed", "cancelled", "failed") ->
                requireNotNull(status).state()
            else -> "unknown"
        }
        receipts[id] = boot to state
    }

    fun state(id: String, boot: String) = receipts[id]?.takeIf { it.first == boot }?.second ?: "unknown"
}

internal class ProjectOpenRequest(val id: String, val token: String, val start: Boolean) {
    fun matches(project: ProjectSummary?): Boolean = project != null && project.instanceId == id &&
        project.state == "ready" && !project.pendingWriteback && project.token == token

    fun privateProject(identity: ProjectIdentity?): Boolean =
        identity != null && identity.instanceId == id && identity.token == token &&
            identity.root == ProjectRoots.PRIVATE

    fun verified(links: ProjectLinks, summary: ProjectSummary? = links.recent(id)): Boolean =
        matches(summary) && try {
            privateProject(links.resolve(id, token))
        } catch (_: ProjectProblem) {
            false
        }

    companion object {
        private val tokenPattern = Regex("[a-f0-9]{64}")
        fun decode(args: Map<*, *>): ProjectOpenRequest? {
            if (args.keys != setOf("instanceId", "projectToken", "start")) return null
            val id = args["instanceId"] as? String ?: return null
            val token = args["projectToken"] as? String ?: return null
            val start = args["start"] as? Boolean ?: return null
            if (!tokenPattern.matches(token) || !validGuestId(id)) return null
            return ProjectOpenRequest(id, token, start)
        }
    }
}

private fun validGuestId(id: String) =
    id.length == 36 && runCatching { UUID.fromString(id).toString() }.getOrNull() == id

/** One foreground route per engine. Scope cancellation abandons navigation,
 * never the cold boot or disk transaction already admitted by the host. */
internal class WorkstationTasksChannel(
    private val activity: OrchestellaFlutterActivity,
    messenger: BinaryMessenger,
    private val store: InstanceLifecycle.Store,
    private val editor: EditorChecks,
    private val pendingInstall: () -> String?,
    private val selection: () -> String?,
    private val selectIfUnchanged: (String?, String) -> Unit,
    private val bootProject: suspend (ProjectOpenRequest) -> String?,
) {
    private val app = activity.applicationContext
    private val channel = MethodChannel(messenger, "orchestella/workstation_tasks/v1")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var epoch = 0L
    private var opening = false
    private var maintaining = false
    private var review: Triple<String, String, String?>? = null

    init {
        scope.launch {
            InstallProgress.changes.collect { event ->
                if (pendingInstall() == event.request) {
                    channel.invokeMethod("deployment", mapOf("phase" to event.phase, "percent" to event.percent))
                }
            }
        }
        channel.setMethodCallHandler { call, reply ->
            val args = call.arguments as? Map<*, *> ?: emptyMap<Any, Any>()
            scope.launch {
                try {
                    val result = when (call.method) {
                        "read" -> withContext(Dispatchers.IO) { read() }
                        "sample" -> withContext(Dispatchers.IO) {
                            val ids = requireNotNull(call.arguments as? List<*>)
                            ids.filterIsInstance<String>().filter(::validGuestId).associateWith(::sample)
                        }
                        "leave" -> { leave(); null }
                        "openProject" -> open(requireNotNull(ProjectOpenRequest.decode(args)))
                        "inspect", "apply" -> maintenance(args, call.method == "apply")
                        else -> return@launch reply.notImplemented()
                    }
                    reply.success(result)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    reply.error("WORKSTATION_UNCONFIRMED", "操作结果未确认，请重新核对实例。", null)
                }
            }
        }
    }

    fun leave() {
        epoch++
        review = null
    }

    fun detach() {
        leave()
        channel.setMethodCallHandler(null)
        scope.cancel()
    }

    private fun foreground() = !activity.isFinishing && !activity.isDestroyed &&
        activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    private fun sameBoot(id: String, boot: String, session: ExecutionSession): Boolean =
        (session.launchGeneration() == null || session.launchGeneration() == boot) &&
            ExecutionSessionRegistry.generation(id, session) == boot &&
            !InstanceLaunchGuard.isSuperseded(id, boot) &&
            ExecutionSessionRegistry.stopIntent(id, session) == StopIntent.NONE &&
            ExecutionSessionRegistry.getLiveSession(id)?.isAlive == true

    private fun sample(id: String): Map<String, Any?> =
        serviceSample(id) + ("artifact" to ArtifactReceipts.status(id)?.publicFields())

    private fun serviceSample(id: String): Map<String, String> {
        val live = ExecutionSessionRegistry.getLiveSession(id) ?: return emptyMap()
        val session = live.rawSession()
        val boot = live.holder().generation()
        if (!sameBoot(id, boot, session)) return emptyMap()
        val network = session.portForwardingEngine()
        val relay = when {
            network == null -> "unknown"
            !network.isTransportReady -> "waiting"
            session.networkDiagnostic() != null -> "limited"
            else -> "ready"
        }
        if (!sameBoot(id, boot, session)) return emptyMap()
        return mapOf("relay" to relay, "service" to editor.state(id, boot))
    }

    private fun editorSupported(instance: InstanceLifecycle.Instance): Boolean {
        val declared = instance.executionIdentity().strategy()
        if (declared.isAbsent || declared.strategy() != ExecutionStrategy.USER_MODE_KERNEL ||
            !DesktopEntryPolicy.isolatedWaylandProfile || instance.distro().id() != "debian" ||
            instance.distro().version() != "13" || instance.kernelProfile() != "full-smp-arm64"
        ) return false
        val strategy = declared.strategy()
        val session = ExecutionSessionRegistry.getLiveSession(instance.id())?.rawSession()
        if (session != null) return LocalEditorReadiness.supported(instance, session)
        return LocalEditorReadiness.supportsForwarding(
            strategy, strategy, instance.distro().id(), instance.distro().version(),
            instance.kernelProfile(), instance.kernelProfile(), DesktopEntryPolicy.isolatedWaylandProfile,
            instance.defaultUser(),
        )
    }

    private fun canInspect(instance: InstanceLifecycle.Instance) =
        DesktopEntryPolicy.isolatedWaylandProfile && instance.isProvisioned &&
            instance.state() == InstanceLifecycle.State.STOPPED &&
            ExecutionSessionRegistry.get(instance.id()) == null &&
            !InstanceLaunchGuard.isInFlight(instance.id()) && UmlGuestMaintenance.supported(instance)

    private fun read(): List<Map<String, Any?>> {
        val links = ProjectLinks(app)
        return store.list().map { instance ->
            val id = instance.id()
            val project = links.recent(id)?.takeIf { it.instanceId == id }
            val editable = project != null && ProjectOpenRequest(id, project.token, false).verified(links, project)
            mapOf(
                "instanceId" to id,
                "editorSupported" to runCatching { editorSupported(instance) }.getOrDefault(false),
                "canInspect" to runCatching { canInspect(instance) }.getOrDefault(false),
                "maintenance" to maintenanceStatus(UmlGuestMaintenance.phase(id)),
                "project" to project?.let {
                    mapOf(
                        "name" to it.name, "token" to it.token.takeIf { editable },
                        "mode" to it.mode, "state" to it.state, "editable" to editable,
                        "hasPreview" to it.hasPreview, "pendingWriteback" to it.pendingWriteback,
                    )
                },
            ) + sample(id)
        }
    }

    private suspend fun open(request: ProjectOpenRequest): String {
        if (opening || maintaining || !foreground()) return "left"
        opening = true
        val owner = epoch
        val id = request.id
        val origin = selection()
        val initial = ExecutionSessionRegistry.getLiveSession(id)?.holder()?.generation()
        fun current() = epoch == owner && foreground() && selection().let { it == origin || it == id }
        try {
            val supported = withContext(Dispatchers.IO) {
                val target = store.load(id)
                if (target?.id() != id || !request.verified(ProjectLinks(app))) null
                else editorSupported(target)
            } ?: return "changed"
            if (!supported) return "unsupported"
            if (!current()) return "left"
            val boot = if (request.start) {
                if (initial != null) return "changed"
                bootProject(request) ?: return "startFailed"
            } else initial ?: return "changed"
            if (!current()) return "left"
            val session = ExecutionSessionRegistry.getLiveSession(id)?.rawSession() ?: return "changed"
            val verified = withContext(Dispatchers.IO) {
                val target = store.load(id)
                target?.id() == id && sameBoot(id, boot, session) &&
                    LocalEditorReadiness.supported(target, session) &&
                    request.verified(ProjectLinks(app))
            }
            if (!current()) return "left"
            if (!verified || !sameBoot(id, boot, session)) return "changed"
            // LocalEditorActivity independently resolves this token again on IO.
            activity.startActivity(Intent(activity, LocalEditorActivity::class.java)
                .putExtra("instanceId", id).putExtra(LocalEditorActivity.EXTRA_PROJECT_TOKEN, request.token))
            selectIfUnchanged(origin, id)
            return "opened"
        } finally {
            opening = false
        }
    }

    private suspend fun maintenance(args: Map<*, *>, apply: Boolean): Map<String, Any> {
        val id = requireNotNull(args["instanceId"] as? String)
        require(validGuestId(id) && !maintaining && !opening && foreground())
        val ticket = if (apply) {
            require(args.keys == setOf("instanceId", "ticket"))
            requireNotNull(args["ticket"] as? String).also { require(review == Triple(id, it, selection())) }
        } else {
            require(args.size == 1)
            null
        }
        review = null
        maintaining = true
        val owner = epoch
        val selected = selection()
        try {
            val result = withContext(Dispatchers.IO) {
                val instance = requireNotNull(store.load(id))
                require(instance.id() == id && canInspect(instance))
                if (ticket == null) UmlGuestMaintenance.inspect(app, id)
                else UmlGuestMaintenance.apply(app, id, ticket)
            }
            val response = mutableMapOf<String, Any>(
                "instanceId" to id, "state" to result.state(), "message" to result.message(),
            )
            if (result.state() == "AVAILABLE") {
                check(!apply && epoch == owner && foreground() && selection() == selected &&
                    result.confirmationToken().isNotBlank())
                review = Triple(id, result.confirmationToken(), selected)
                response["ticket"] = result.confirmationToken()
                response["files"] = result.changedFiles()
                response["current"] = result.currentSha256()
                response["target"] = result.targetSha256()
            }
            return response
        } finally {
            maintaining = false
        }
    }
}
