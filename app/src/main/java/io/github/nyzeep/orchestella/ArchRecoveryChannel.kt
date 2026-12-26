package io.github.nyzeep.orchestella

import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMethodCodec
import io.github.nyzeep.orchestella.PersistentTerminalSessionPool.StopIntent
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Isolated-QA Flutter MethodChannel exposing real read-only inspection and
 * confirmed recovery actions for Arch Linux ARM UML instances.
 *
 * Strictly confined to isolated QA builds with the full UML profile; standard
 * releases never register this channel. Serializes per-instance requests to
 * prevent duplicate submissions across re-entry, rotation, resume, or double-taps.
 */
internal class ArchRecoveryChannel private constructor(
    messenger: BinaryMessenger,
    private val store: InstanceLifecycle.Store,
) {
    companion object {
        const val CHANNEL_NAME = "orchestella/arch_recovery/v1"
        private val inFlight = ConcurrentHashMap<String, AtomicBoolean>()

        fun attach(messenger: BinaryMessenger, store: InstanceLifecycle.Store): ArchRecoveryChannel? =
            if (BuildConfig.IS_ISOLATED_QA_BUILD && BuildConfig.UML_BUNDLED_FULL_PROFILE) {
                ArchRecoveryChannel(messenger, store)
            } else {
                null
            }
    }

    private val channel = MethodChannel(
        messenger,
        CHANNEL_NAME,
        StandardMethodCodec.INSTANCE,
        messenger.makeBackgroundTaskQueue(),
    )
    @Volatile private var attached = true

    init {
        channel.setMethodCallHandler { call, reply ->
            val instanceId = call.argument<String>("instanceId")
            if (instanceId.isNullOrBlank()) {
                reply.error("BAD_REQUEST", "缺少实例标识", null)
                return@setMethodCallHandler
            }
            val gate = inFlight.computeIfAbsent(instanceId) { AtomicBoolean(false) }
            if (!gate.compareAndSet(false, true)) {
                reply.error("BUSY", "该实例已有恢复检查或操作正在执行，请勿重复提交。", null)
                return@setMethodCallHandler
            }
            try {
                reply.success(handle(call, instanceId))
            } catch (e: IllegalArgumentException) {
                reply.error("BAD_REQUEST", e.message ?: "无效的恢复请求参数", null)
            } catch (_: Exception) {
                reply.error("UNCONFIRMED", "未能确认 Arch 恢复状态，请先刷新只读检查后再决定下一步。", null)
            } finally {
                gate.set(false)
            }
        }
    }

    fun detach() {
        attached = false
        channel.setMethodCallHandler(null)
    }

    private fun handle(call: MethodCall, instanceId: String): Map<String, Any?> {
        val action = call.method
        val expectedOpId = call.argument<String>("expectedOperationId")
        ArchRecoveryProtocol.validate(action, expectedOpId)

        val instance = store.load(instanceId)
        val strategy = instance.executionIdentity().strategy().strategy()
        val live = ExecutionSessionRegistry.getLiveSession(instanceId)
        val generation = live?.holder()?.generation() ?: ""

        if (instance.distro().id() != "arch" || strategy != ExecutionStrategy.USER_MODE_KERNEL) {
            return ArchRecoveryProtocol.unsupportedSnapshot(
                instanceId,
                generation,
                "仅隔离 QA 通道的 Arch Linux UML 实例支持受控升级恢复。",
            ).toChannelMap()
        }
        val requestedGen = call.argument<String>("sessionGeneration")
        if (live == null || !live.isAlive) {
            return ArchRecoveryProtocol.unsupportedSnapshot(
                instanceId,
                "",
                "实例当前未运行。如需检查或继续升级恢复，请先启动该实例；若已进入安装故障，请先导出/从宿主侧完整冷备恢复。",
            ).toChannelMap()
        }
        val session = live.rawSession()
        if (session !is UmlInstanceLauncher.Session) {
            return ArchRecoveryProtocol.unsupportedSnapshot(
                instanceId,
                generation,
                "当前会话不是独立 UML 运行时，不支持 QA 恢复入口。",
            ).toChannelMap()
        }
        if (action != "inspect" && (requestedGen.isNullOrBlank() || requestedGen != generation)) {
            throw IllegalStateException("stale session generation")
        }
        fun current() = attached && live.isAlive &&
            ExecutionSessionRegistry.generation(instanceId, session) == generation &&
            !InstanceLaunchGuard.isSuperseded(instanceId, generation) &&
            ExecutionSessionRegistry.stopIntent(instanceId, session) == StopIntent.NONE

        check(current())
        val hub = checkNotNull(session.secondaryTerminals()) { "secondary PTY unavailable" }
        val pty = hub.open(132, 32)
        val timeoutSeconds = if (action == "resume") 1800L else 45L
        val task = FutureTask {
            ArchRecoveryProtocol.exchange(
                pty.terminalOutput(),
                pty.terminalInput(),
                instanceId,
                generation,
                action,
                expectedOpId,
                ::current,
            )
        }
        val snapshot = try {
            Thread(task, "arch-recovery-pty").apply { isDaemon = true }.start()
            task.get(timeoutSeconds, TimeUnit.SECONDS)
        } finally {
            task.cancel(true)
            pty.close()
        }
        val verified = ArchRecoveryProtocol.checkColdCopy(snapshot, instance.rootVolume())
        check(current())
        return verified.toChannelMap()
    }
}
