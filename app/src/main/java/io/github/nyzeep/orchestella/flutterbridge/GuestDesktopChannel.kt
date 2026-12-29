package io.github.nyzeep.orchestella.flutterbridge

import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import io.github.nyzeep.orchestella.BuildConfig
import io.github.nyzeep.orchestella.DesktopEntryPolicy
import io.github.nyzeep.orchestella.DesktopGraphicsEvidence
import io.github.nyzeep.orchestella.DesktopLaunchIntent
import io.github.nyzeep.orchestella.ExecutionSessionRegistry
import io.github.nyzeep.orchestella.EditorChecks
import io.github.nyzeep.orchestella.GuestFeatureSessionPolicy
import io.github.nyzeep.orchestella.InstanceLaunchGuard
import io.github.nyzeep.orchestella.PersistentTerminalSessionPool.StopIntent
import io.github.nyzeep.orchestella.TerminalActivity
import io.github.nyzeep.orchestella.UmlDisplaySession
import io.github.nyzeep.orchestella.UmlInstanceLauncher
import io.github.nyzeep.orchestella.flutterbridge.GuestDesktopPolicy.Action
import io.github.nyzeep.orchestella.flutterbridge.GuestDesktopPolicy.DESKTOP
import io.github.nyzeep.orchestella.flutterbridge.GuestDesktopPolicy.Request
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors

/** A page can stop observing a job without cancelling the job in Linux. */
internal class GuestDesktopChannel(
    private val activity: OrchestellaFlutterActivity,
    messenger: BinaryMessenger,
    private val store: InstanceLifecycle.Store,
    private val editorChecks: EditorChecks,
    private val toolchain: (String) -> String?,
) {
    private val channel = MethodChannel(messenger, "orchestella/guest_desktop/v1")
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "guest-feature-control") }
    private val main = Handler(Looper.getMainLooper())
    private var attached = true
    private val requests = GuestDesktopPolicy.PageRequests()
    private val observer = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_PAUSE) requests.pause()
    }

    init {
        activity.lifecycle.addObserver(observer)
        channel.setMethodCallHandler { call, reply ->
            if (call.method == "leave") {
                (call.arguments as? Int)?.let(requests::leave)
                reply.success(null)
                return@setMethodCallHandler
            }
            val request = GuestDesktopPolicy.decode(call.method, call.arguments)
            when {
                request == null -> reply.error("BAD_REQUEST", "无效的访客操作", null)
                !foreground() -> reply.error("PAUSED", "管理页已暂停", null)
                request.generation == null -> {
                    // Pin the boot before waiting behind any previous page's I/O.
                    val boot = ExecutionSessionRegistry.getLiveSession(request.id)?.holder()?.generation()
                    dispatch(request.copy(generation = boot), reply)
                }
                else -> dispatch(request, reply)
            }
        }
    }

    private fun foreground() = attached && !activity.isFinishing && !activity.isDestroyed &&
        activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    fun detach() {
        attached = false
        requests.pause()
        activity.lifecycle.removeObserver(observer)
        channel.setMethodCallHandler(null)
        worker.shutdownNow()
    }

    private fun dispatch(request: Request, reply: MethodChannel.Result) {
        if (!requests.begin(request)) {
            reply.error("BUSY", "管理页已变更或正在等待实例回执", null)
            return
        }
        worker.execute {
            val finish = try {
                prepare(request) { requests.current(request) }
            } catch (_: Exception) {
                { unavailable(request, "未能核实操作结果，请刷新状态。") }
            }
            main.post {
                if (!attached) return@post
                if (!requests.current(request) || !foreground()) {
                    requests.finish(request)
                    reply.error("PAUSED", "管理页已变更", null)
                    return@post
                }
                val result = try {
                    finish()
                } catch (_: Exception) {
                    unavailable(request, "无法打开所选窗口，请刷新后重试。")
                } finally {
                    requests.finish(request)
                }
                reply.success(result)
            }
        }
    }

    private fun unavailable(request: Request, message: String, profiles: List<String> = emptyList()) =
        mapOf("instanceId" to request.id, "profile" to request.profile, "profiles" to profiles, "message" to message)

    // All storage and authenticated RPCs happen off the platform thread. The final
    // closure checks ownership again before publishing anything or starting an Activity.
    private fun prepare(request: Request, active: () -> Boolean): () -> Map<String, Any?> {
        val (id, profile, action) = request
        val changed = "实例会话已变更，请刷新状态。"
        if (!active()) return { unavailable(request, changed) }
        val target = store.load(id).takeIf { it.id() == id }
            ?: return { unavailable(request, "找不到所选实例，请返回实例列表。") }
        val declared = target.executionIdentity().strategy()
        val strategy = if (declared.isAbsent) ExecutionStrategy.SOFTWARE_VIRTUALIZATION else declared.strategy()
        val fullQa = DesktopEntryPolicy.isolatedWaylandProfile
        fun profiles(kernel: String?) = GuestDesktopPolicy.supported(
            strategy, target.distro().id(), target.distro().version(), kernel, fullQa, target.defaultUser(),
        )
        val allowed = profiles(target.kernelProfile())
        fun unsupported() = GuestDesktopPolicy.unsupportedDesktop(
            strategy, target.kernelProfile(), BuildConfig.UML_BUNDLED_FULL_PROFILE, fullQa,
        )
        if (request.generation == null) {
            // Static blockers can be explained without asking the user to boot a guest.
            return {
                val message = if (profile == DESKTOP && profile !in allowed) {
                    unsupported()
                } else "请先启动此实例，再刷新状态。"
                val missingBackend = profile == DESKTOP && strategy == ExecutionStrategy.USER_MODE_KERNEL &&
                    !BuildConfig.UML_BUNDLED_GPU_BACKEND
                val detail = if (missingBackend) InstanceGraphicsOption.UML_BACKEND_MISSING else null
                unavailable(request, message) + ("graphicsDetail" to detail)
            }
        }
        val live = ExecutionSessionRegistry.getLiveSession(id)
            ?: return { unavailable(request, "请先启动此实例，再刷新状态。") }
        val session = live.rawSession()
        val boot = live.holder().generation()
        fun sameBoot() = active() && live.isAlive && request.matches(boot) &&
            ExecutionSessionRegistry.generation(id, session) == boot && !InstanceLaunchGuard.isSuperseded(id, boot) &&
            ExecutionSessionRegistry.stopIntent(id, session) == StopIntent.NONE

        if (!sameBoot()) return { unavailable(request, changed) }
        if (action == Action.DRAFT) {
            // Only the trusted host catalog supplies a draft. TerminalActivity
            // presents its normal editable confirmation without writing to the PTY.
            val command = toolchain(id) ?: return { unavailable(request, "此实例没有可用的工具链命令。") }
            return draft@{
                if (!sameBoot()) return@draft unavailable(request, changed)
                activity.startActivity(Intent(activity, TerminalActivity::class.java)
                    .putExtra("instanceId", id)
                    .putExtra("bridgeToken", target.bridgeToken())
                    .putExtra("hostname", target.hostname())
                    .putExtra("defaultUser", target.defaultUser())
                    .putExtra(TerminalActivity.EXTRA_COMMAND_DRAFT, command))
                mapOf("instanceId" to id, "drafted" to true)
            }
        }
        fun failure(message: String): () -> Map<String, Any?> = { unavailable(request, message, allowed) }
        if (session.capabilityMatrix().executionStrategy() != strategy) {
            return failure("运行环境与实例配置不一致，请返回实例列表核对。")
        }
        fun graphics(pixman: Boolean = false): String? = when {
            profile != DESKTOP -> null
            strategy == ExecutionStrategy.USER_MODE_KERNEL -> InstanceGraphicsOption.umlDesktop(
                session.umlGpuRuntimeVerdict(),
                BuildConfig.UML_BUNDLED_FULL_PROFILE && session.kernelProfile() == "full-smp-arm64",
                BuildConfig.UML_BUNDLED_GPU_BACKEND, pixman,
                (session.displayChannel() as? UmlDisplaySession)?.desktopVulkanBlends() ?: 0L,
            )
            strategy == ExecutionStrategy.SOFTWARE_VIRTUALIZATION ->
                InstanceGraphicsOption.qemuDesktop(session.gpuAccelerationStatus())
            else -> null
        }
        if (profile !in allowed) {
            if (profile != DESKTOP) return failure("当前实例不支持此组件。")
            return {
                if (!sameBoot()) unavailable(request, changed)
                else unavailable(request, unsupported(), allowed) + ("graphicsDetail" to graphics())
            }
        }
        if (profile !in profiles(session.kernelProfile())) {
            return failure("运行环境与实例配置不一致，请返回实例列表核对。")
        }
        val editor = if (profile == "code-server" && strategy == ExecutionStrategy.USER_MODE_KERNEL) {
            (session as? UmlInstanceLauncher.Session)?.editorService()
                ?: return failure("当前启动不支持私有编辑器。")
        } else null
        val offline = action == Action.INSTALL && hostOffline()
        // An ambiguous mutation may have been accepted. Only retry reads of the same boot.
        fun transient(message: String): () -> Map<String, Any?> = {
            if (!sameBoot()) unavailable(request, changed)
            else if (action == Action.STATUS) unavailable(request, message, allowed) +
                mapOf("sessionGeneration" to boot, "retryable" to true)
            else unavailable(request, if (offline) "$message 当前手机网络离线。" else message, allowed)
        }
        val client = session.bridgeClient() ?: return transient("控制连接尚未就绪，请稍后刷新。")
        fun current() = sameBoot() && session.bridgeClient() === client

        if (!current()) return failure(changed)

        fun entryAllowed() = session.displayChannel() != null && DesktopEntryPolicy.effectiveCanLaunchDesktop(
            true, session.capabilityMatrix().supportsRfbDisplay(),
        )
        val qaSetup = session is UmlInstanceLauncher.Session && DesktopEntryPolicy.offersWaylandSetup(
            live.isAlive, strategy, target.distro().id(), session.kernelProfile(),
        )
        fun canEnable() = qaSetup && session.displayChannel() != null && !DesktopEntryPolicy.isQaDesktopEntryEnabled()

        // A stale button cannot start an operation in a different state. Re-read
        // before a mutation or OPEN. Never resend a mutation after a lost reply.
        var operation = Action.STATUS
        while (true) {
            if (!current()) return failure(changed)
            if (!client.isReady) return transient("请等待终端完成认证后刷新。")
            val result = try {
                // feature() shares this monitor with the desktop STATUS loop.
                // Re-check ownership after waiting for any in-flight bridge RPC.
                synchronized(client) {
                    if (!sameBoot()) return failure(changed)
                    if (profile == "code-server") editorChecks.observe(id, boot, null)
                    try {
                        editor?.before(client, operation.name)
                    } catch (_: IOException) {
                        return failure("请检查本次启动及指向实例 8080 的局域网规则。未启动编辑器，也未更改规则。")
                    }
                    if (!sameBoot()) return failure(changed)
                    client.feature(operation.name, profile).also {
                        if (it.accepted()) editor?.observe(client, it.payload())
                    }
                }
            } catch (_: IOException) {
                return transient("未收到控制回执，请刷新状态确认结果。")
            }
            if (!current()) return failure(changed)
            if (!result.accepted()) {
                val kind = result.responseKind().takeIf { it == "unsupported-command" || it == "features-unavailable" }
                val message = GuestFeatureSessionPolicy.formatBridgeRejection(kind, offline)
                return if (kind == "features-unavailable") transient(message) else failure(message)
            }
            val payload = requireNotNull(result.payload())
            val status = GuestDesktopPolicy.verify(profile, payload)
            if (profile == "code-server" && sameBoot()) editorChecks.observe(id, boot, payload)
            val json = JSONObject(payload)
            val phase = json.optString("phase", json.optString("stage", "none"))
                .takeIf { it.matches(Regex("[a-z0-9-]{1,64}")) } ?: "none"
            if (!current()) return failure(changed)
            val evidence = if (profile == DESKTOP) DesktopGraphicsEvidence.read(json) else null
            if (evidence != null) {
                session.markDesktopFeatureReady(evidence.interactive())
                if (session is UmlInstanceLauncher.Session) session.updateUmlGpuRuntimeReceipt(evidence.gpu())
            }
            val allowedEntry = profile == DESKTOP && entryAllowed()
            val optIn = profile == DESKTOP && canEnable()
            val blocker = evidence?.let {
                GuestDesktopPolicy.entryBlocker(
                    status, it, hasDisplay = session.displayChannel() != null,
                    channelAllowed = allowedEntry, canOptIn = optIn, qaSetup = qaSetup,
                )
            }
            val actions = GuestDesktopPolicy.actions(status, phase, allowedEntry && blocker == null, optIn && blocker == null)
            if (operation == Action.STATUS && action != Action.STATUS && action in actions && !request.opening) {
                operation = action
                continue
            }
            val versions = json.optJSONObject("versions")
            val snapshot = mapOf(
                "instanceId" to id, "profile" to profile, "profiles" to allowed,
                "sessionGeneration" to boot, "state" to status.state(), "installed" to status.installed(),
                "phase" to phase, "reason" to status.reason(), "actions" to actions.map { it.name },
                "versions" to GuestDesktopPolicy.versions(profile) { name ->
                    versions?.opt(name) ?: if (name == "code-server") json.opt("code_server_version") else null
                },
                "recovery" to GuestDesktopPolicy.needsRecovery(status, phase),
                "entryLimited" to (blocker != null),
                "entryBlocker" to blocker,
                "graphicsDetail" to graphics(evidence?.pixman() == true),
                "changed" to (operation == Action.STATUS && action != Action.STATUS && action !in actions),
            )
            return finish@{
                if (!current()) return@finish unavailable(request, changed)
                if (request.opening && action in actions) {
                    if (!client.isReady || evidence?.interactive() != true) return@finish unavailable(request, changed)
                    val enable = action == Action.ENABLE_OPEN && canEnable()
                    if (enable) check(DesktopEntryPolicy.setQaDesktopEntryEnabled(true))
                    try {
                        check(current() && entryAllowed())
                        activity.startActivity(DesktopLaunchIntent.create(activity, id, target.bridgeToken(), false))
                    } catch (failure: Exception) {
                        if (enable) DesktopEntryPolicy.setQaDesktopEntryEnabled(false)
                        throw failure
                    }
                    if (enable) return@finish snapshot + ("actions" to listOf(Action.OPEN.name, Action.STOP.name))
                }
                snapshot
            }
        }
    }

    // Network information is an install diagnostic only. A local authenticated
    // bridge may still be usable without an Internet connection.
    private fun hostOffline(): Boolean = try {
        val network = activity.getSystemService(ConnectivityManager::class.java)
        network != null && network.getNetworkCapabilities(network.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true
    } catch (_: SecurityException) {
        false
    }
}
