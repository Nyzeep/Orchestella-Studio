package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.ArchPowerGuard
import io.github.nyzeep.orchestella.ExecutionSession
import io.github.nyzeep.orchestella.ExecutionSessionRegistry
import io.github.nyzeep.orchestella.InstanceLaunchGuard
import io.github.nyzeep.orchestella.OrchestellaForegroundService
import io.github.nyzeep.orchestella.PersistentTerminalSessionPool.StopIntent
import io.github.nyzeep.orchestella.runtime.contract.BridgeControl
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import java.io.IOException

/** Runs on the launch worker. Only the existing exit watcher may release the guest and its disk. */
internal object FlutterRestartHandoff {
    private const val EXIT_TIMEOUT_MS = 60_000L
    private const val REPLACED = "运行会话已变化，已取消本次重启。"

    fun requestShutdown(session: ExecutionSession) {
        ArchPowerGuard.power(session, false) { shutdownChecked(session) }
    }

    private fun shutdownChecked(session: ExecutionSession) {
        val client = session.bridgeClient() ?: throw IOException("控制通道尚未就绪")
        if (!client.isReady) throw IOException("控制通道仍在初始化")
        if (!client.power(BridgeControl.PowerAction.SHUTDOWN).accepted()) throw IOException("Linux 拒绝关机请求")
    }

    fun run(
        instanceId: String,
        source: ExecutionSessionRegistry.LiveSession,
        store: InstanceLifecycle.Store,
        requested: () -> Boolean,
        elapsedMillis: () -> Long,
        pause: (Long) -> Unit = Thread::sleep,
        retainForeground: (String, String) -> AutoCloseable? = OrchestellaForegroundService::retainForRestart,
        start: (InstanceLifecycle.Instance) -> String?,
    ): String? {
        val session = source.rawSession()
        val holder = source.holder()
        val generation = holder.generation()
        // A force-stop and completeExit can both occur between two polls. The
        // original holder keeps that intent even after disappearing from the registry.
        fun current() = requested() && holder.stopIntent() != StopIntent.FORCE &&
            !InstanceLaunchGuard.isSuperseded(instanceId, generation)
        if (!current() || ExecutionSessionRegistry.generation(instanceId, session) != generation ||
            holder.stopIntent() != StopIntent.NONE
        ) return REPLACED
        retainForeground(instanceId, generation).use {
            var sent = false
            try {
                ArchPowerGuard.power(session, requiresCleanState = true) {
                    ExecutionSessionRegistry.requestStop(instanceId, session, StopIntent.GRACEFUL) {
                        if (!current()) throw IOException(REPLACED)
                        requestShutdown(session)
                        sent = true
                    }
                }
            } catch (blocked: ArchPowerGuard.Blocked) {
                return FlutterHostErrorCopy.archBlockReason(blocked)
            } catch (_: IOException) {
                return "未能确认 Linux 接受关机请求，已取消重启。请检查控制连接。"
            }
            // An overlapping explicit stop can own the intent without running our action.
            if (!sent) return REPLACED

            val deadline = elapsedMillis() + EXIT_TIMEOUT_MS
            while (current()) {
                if (elapsedMillis() >= deadline) return "停止未确认：60 秒内未能确认实例退出，已取消重启。"
                val owner = ExecutionSessionRegistry.get(instanceId)
                if (owner != null && owner !== session) return REPLACED
                if (owner == null && !InstanceLaunchGuard.isInFlight(instanceId)) {
                    val instance = store.load(instanceId)
                    if (instance?.state() != InstanceLifecycle.State.STOPPED) {
                        return "实例未正常关机，已取消重启。请检查运行日志。"
                    }
                    // Reading metadata can race a new owner, even one that has already exited.
                    if (!current() || ExecutionSessionRegistry.get(instanceId) != null ||
                        InstanceLaunchGuard.isInFlight(instanceId)
                    ) return REPLACED
                    return start(instance)
                }
                pause(250L)
            }
            return REPLACED
        }
    }
}
