package io.github.nyzeep.orchestella.flutterbridge

import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import io.github.nyzeep.orchestella.BuildConfig
import io.github.nyzeep.orchestella.DesktopEntryPolicy
import io.github.nyzeep.orchestella.DesktopLaunchIntent
import io.github.nyzeep.orchestella.ExecutionSessionRegistry
import io.github.nyzeep.orchestella.GuestFeatureSessionPolicy
import io.github.nyzeep.orchestella.InstanceLaunchGuard
import io.github.nyzeep.orchestella.PersistentTerminalSessionPool.StopIntent
import io.github.nyzeep.orchestella.TerminalActivity
import io.github.nyzeep.orchestella.UmlInstanceLauncher
import io.github.nyzeep.orchestella.flutterbridge.GuestDesktopPolicy.Action
import io.github.nyzeep.orchestella.flutterbridge.GuestDesktopPolicy.DESKTOP
import io.github.nyzeep.orchestella.flutterbridge.GuestDesktopPolicy.Request
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import org.json.JSONObject
import java.util.concurrent.Executors

/** A page can stop observing a job without cancelling the job in Linux. */
internal class GuestDesktopChannel(
    private val activity: OrchestellaFlutterActivity,
    messenger: BinaryMessenger,
    private val store: InstanceLifecycle.Store,
    private val toolchain: (String) -> String?,
) {
    private val channel = MethodChannel(messenger, "orchestella/guest_desktop/v1")
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var attached = true
    @Volatile private var revision = 0L
    private var busy = false
    private val observer = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_PAUSE) invalidate()
    }

    init {
        activity.lifecycle.addObserver(observer)
        channel.setMethodCallHandler { call, reply ->
            if (call.method == "leave") {
                invalidate()
                reply.success(null)
                return@setMethodCallHandler
            }
            val request = GuestDesktopPolicy.decode(call.method, call.arguments)
            when {
                request == null -> reply.error("BAD_REQUEST", "无效的访客操作", null)
                busy -> reply.error("BUSY", "正在等待实例回执", null)
                !foreground() -> reply.error("PAUSED", "管理页已暂停", null)
                request.action == Action.DRAFT -> {
                    val boot = ExecutionSessionRegistry.getLiveSession(request.id)?.holder()?.generation()
                    if (boot == null) reply.success(unavailable(request, "请先启动此实例。"))
                    else dispatch(request.copy(generation = boot), reply)
                }
                else -> dispatch(request, reply)
            }
        }
    }

    private fun foreground() = attached && !activity.isFinishing && !activity.isDestroyed &&
        activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    private fun invalidate() {
        revision++
        busy = false
    }

    fun detach() {
        attached = false
        invalidate()
        activity.lifecycle.removeObserver(observer)
        channel.setMethodCallHandler(null)
        worker.shutdownNow()
    }

    private fun dispatch(request: Request, reply: MethodChannel.Result) {
        busy = true
        val expected = revision
        worker.execute {
            val finish = try {
                prepare(request) { revision == expected }
            } catch (_: Exception) {
                { unavailable(request, "未能核实操作结果，请刷新状态。") }
            }
            main.post {
                if (!attached) return@post
                if (expected != revision || !foreground()) {
                    if (expected == revision) busy = false
                    reply.error("PAUSED", "管理页已变更", null)
                    return@post
                }
                busy = false
                reply.success(try {
                    finish()
                } catch (_: Exception) {
                    unavailable(request, "无法打开所选窗口，请刷新后重试。")
                })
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
        val target = store.load(id).takeIf { it.id() == id }
            ?: return { unavailable(request, "找不到所选实例，请返回实例列表。") }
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
        val declared = target.executionIdentity().strategy()
        val strategy = if (declared.isAbsent) ExecutionStrategy.SOFTWARE_VIRTUALIZATION else declared.strategy()
        val fullQa = BuildConfig.IS_ISOLATED_QA_BUILD && BuildConfig.UML_BUNDLED_FULL_PROFILE &&
            BuildConfig.APPLICATION_ID == "io.github.nyzeep.orchestella.qa.w04"
        fun profiles(kernel: String?) = GuestDesktopPolicy.supported(
            strategy, target.distro().id(), target.distro().version(), kernel, fullQa,
        )
        val allowed = profiles(target.kernelProfile())
        fun failure(message: String): () -> Map<String, Any?> = { unavailable(request, message, allowed) }
        if (profile !in allowed) {
            return failure("当前实例不支持此组件。Wayland 桌面支持 Debian 13 的 QEMU，以及 W04 测试版中运行 Debian 13 或 Ubuntu 24.04 的 UML 完整档。")
        }
        if (session.capabilityMatrix().executionStrategy() != strategy || profile !in profiles(session.kernelProfile())) {
            return failure("运行环境与实例配置不一致，请返回实例列表核对。")
        }
        val client = session.bridgeClient() ?: return failure("控制连接尚未就绪，请稍后刷新。")
        fun current() = sameBoot() && session.bridgeClient() === client

        if (!current()) return failure(changed)
        if (!client.isReady) return failure("请等待终端完成认证后刷新。")

        fun entryAllowed() = session.displayChannel() != null && DesktopEntryPolicy.effectiveCanLaunchDesktop(
            true, session.capabilityMatrix().supportsRfbDisplay(),
        )
        fun hasQaTransport() = fullQa && session is UmlInstanceLauncher.Session && session.displayChannel() != null
        fun canEnable() = hasQaTransport() && !DesktopEntryPolicy.isQaDesktopEntryEnabled()

        // A stale button cannot start an operation in a different state. Re-read
        // before a mutation or OPEN. Never resend a mutation after a lost reply.
        var operation = Action.STATUS
        while (true) {
            if (!current() || !client.isReady) return failure(changed)
            val result = client.feature(operation.name, profile)
            if (!current()) return failure(changed)
            if (!result.accepted()) {
                val kind = result.responseKind().takeIf { it == "unsupported-command" || it == "features-unavailable" }
                return failure(GuestFeatureSessionPolicy.formatBridgeRejection(kind, false))
            }
            val payload = requireNotNull(result.payload())
            val status = GuestDesktopPolicy.verify(profile, payload)
            val json = JSONObject(payload)
            val phase = json.optString("phase", json.optString("stage", "none"))
                .takeIf { it.matches(Regex("[a-z0-9-]{1,64}")) } ?: "none"
            if (!current()) return failure(changed)
            if (profile == DESKTOP) session.markDesktopFeatureReady(status.captureVerified())
            val allowedEntry = profile == DESKTOP && entryAllowed()
            val actions = GuestDesktopPolicy.actions(status, phase, allowedEntry, canEnable())
            if (operation == Action.STATUS && action != Action.STATUS && action in actions && !request.opening) {
                operation = action
                continue
            }
            val snapshot = mapOf(
                "instanceId" to id, "profile" to profile, "profiles" to allowed,
                "sessionGeneration" to boot, "state" to status.state(), "installed" to status.installed(),
                "phase" to phase, "reason" to status.reason(), "actions" to actions.map { it.name },
                "versions" to versions(json, profile),
                "entryLimited" to (profile == DESKTOP && !allowedEntry && !hasQaTransport()),
                "changed" to (operation == Action.STATUS && action != Action.STATUS && action !in actions),
            )
            return finish@{
                if (!current()) return@finish unavailable(request, changed)
                if (request.opening && action in actions) {
                    if (!client.isReady) return@finish unavailable(request, changed)
                    val enable = action == Action.ENABLE_OPEN && canEnable()
                    if (enable) DesktopEntryPolicy.setQaDesktopEntryEnabled(true)
                    try {
                        check(current() && entryAllowed())
                        activity.startActivity(DesktopLaunchIntent.create(activity, id, target.bridgeToken(), false))
                    } catch (failure: Exception) {
                        if (enable) DesktopEntryPolicy.setQaDesktopEntryEnabled(false)
                        throw failure
                    }
                }
                snapshot
            }
        }
    }

    private fun versions(json: JSONObject, profile: String): String? {
        val packages = json.optJSONObject("versions") ?: return null
        val name = if (profile == DESKTOP) "labwc" else profile
        val version = packages.optString(name).takeIf { it.matches(Regex("[a-zA-Z0-9.+:~-]{1,96}")) }
        return version?.let { "$name $it" }
    }
}
