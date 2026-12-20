package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.runtime.instance.GatewaySlotLease
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle.State
import java.io.File
import java.io.IOException

/**
 * DW-09：仅在探活确认会话、进程和租约都已释放后才改写离线元数据。
 * Flutter 还可恢复失联的 RUNNING / SUSPENDED 记录。两种路径都保留用户根盘。
 */
internal object OfflineInstanceStopReset {
    enum class Outcome {
        RESET_TO_STOPPED,
        ALREADY_STOPPED,
        NOT_FOUND,
        REJECTED_UNCONFIRMED,
        REJECTED_INVALID_STATE,
    }

    fun interface RuntimeLivenessProbe {
        fun probe(instance: InstanceLifecycle.Instance): RuntimeProcessSupervisor.StopResult
    }

    fun tryResetOffline(
        store: InstanceLifecycle.Store,
        controller: InstanceLifecycle.Controller,
        instanceId: String,
        hasLiveSession: () -> Boolean = { ExecutionSessionRegistry.get(instanceId) != null },
        isLaunchInFlight: () -> Boolean = { InstanceLaunchGuard.isInFlight(instanceId) },
        runtimeProbe: RuntimeLivenessProbe,
        reconcileDisconnected: Boolean = false,
    ): Outcome {
        if (hasLiveSession() || isLaunchInFlight()) {
            return Outcome.REJECTED_UNCONFIRMED
        }
        val current = try {
            store.load(instanceId)?.takeIf { it.id() == instanceId }
        } catch (_: IOException) {
            null
        } ?: return Outcome.NOT_FOUND
        val state = current.state()
        if (state == State.STOPPED || (reconcileDisconnected && state == State.CREATED)) return Outcome.ALREADY_STOPPED
        val disconnected = reconcileDisconnected && (state == State.RUNNING || state == State.SUSPENDED)
        if (!disconnected && state != State.CRASHED && state != State.INTERRUPTED) {
            return Outcome.REJECTED_INVALID_STATE
        }
        // Socket and process checks run outside the store monitor, on the caller's IO queue.
        val probeResult = try {
            runtimeProbe.probe(current)
        } catch (_: Exception) {
            RuntimeProcessSupervisor.StopResult.UNCONFIRMED
        }
        val confirmedStopped =
            probeResult == RuntimeProcessSupervisor.StopResult.ALREADY_STOPPED ||
                probeResult == RuntimeProcessSupervisor.StopResult.CONFIRMED
        if (!confirmedStopped) return Outcome.REJECTED_UNCONFIRMED
        // Match the lifecycle controller's lock order. Reject a replaced record or a
        // concurrent launch even if this probe saw the previous guest fully stopped.
        synchronized(controller) {
            synchronized(store.stateMonitor()) {
                val latest = store.load(instanceId) ?: return Outcome.NOT_FOUND
                if (latest.id() != instanceId || latest.state() != state ||
                    latest.updatedAtMillis() != current.updatedAtMillis() || latest.rootVolume() != current.rootVolume() ||
                    hasLiveSession() || isLaunchInFlight()
                ) return Outcome.REJECTED_UNCONFIRMED
                if (disconnected) controller.reconcileAfterHostDeath(instanceId, State.STOPPED)
                else controller.resetToStopped(instanceId)
            }
        }
        return Outcome.RESET_TO_STOPPED
    }

    fun isGatewaySlotOccupied(
        privateRoot: java.nio.file.Path,
        instanceId: String,
        portBoundProbe: (Int) -> Boolean,
        processAliveProbe: (Int, Long) -> Boolean,
    ): Boolean {
        val derivedPort =
            io.github.nyzeep.orchestella.runtime.instance.GatewaySlotArbiter.derivedPort(instanceId)
        if (portBoundProbe(derivedPort)) {
            return true
        }
        val ownerPath = privateRoot.resolve("net-slots").resolve("$derivedPort.owner")
        if (!java.nio.file.Files.isRegularFile(ownerPath)) {
            return false
        }
        val lines = String(
            java.nio.file.Files.readAllBytes(ownerPath),
            java.nio.charset.StandardCharsets.UTF_8,
        ).split('\n')
        if (lines.getOrNull(1) != instanceId) {
            return false
        }
        val pid = lines.getOrNull(3)?.toIntOrNull() ?: return true
        val startTicks = lines.getOrNull(4)?.toLongOrNull() ?: return true
        if (pid > 0) {
            return processAliveProbe(pid, startTicks)
        }
        val launcherPid = lines.getOrNull(6)?.toIntOrNull() ?: 0
        val launcherStartTicks = lines.getOrNull(7)?.toLongOrNull() ?: 0L
        return launcherPid > 0 && processAliveProbe(launcherPid, launcherStartTicks)
    }

    fun androidProbe(filesDir: File) = RuntimeLivenessProbe { instance ->
        val instanceId = instance.id()
        try {
            if (ExecutionSessionRegistry.get(instanceId) != null ||
                InstanceLaunchGuard.isInFlight(instanceId) ||
                !UmlInstanceLauncher.areLeasesReleased(instanceId, instance.rootVolume()) ||
                NetworkGatewayDaemon.forwardingEngine(instanceId) != null
            ) {
                return@RuntimeLivenessProbe RuntimeProcessSupervisor.StopResult.UNCONFIRMED
            }
            if (isAbstractSocketReachable(TerminalActivity.controlSocketName(instanceId)) ||
                isAbstractSocketReachable(TerminalActivity.terminalSocketName(instanceId))
            ) {
                return@RuntimeLivenessProbe RuntimeProcessSupervisor.StopResult.UNCONFIRMED
            }
            if (isGatewaySlotOccupied(
                    privateRoot = filesDir.canonicalFile.toPath(),
                    instanceId = instanceId,
                    portBoundProbe = { port ->
                        GatewaySlotLease.tcpListenerBound(port)
                    },
                    processAliveProbe = ::isRecordedProcessAlive,
                )
            ) {
                return@RuntimeLivenessProbe RuntimeProcessSupervisor.StopResult.UNCONFIRMED
            }
            RuntimeProcessSupervisor.StopResult.ALREADY_STOPPED
        } catch (_: Exception) {
            RuntimeProcessSupervisor.StopResult.UNCONFIRMED
        }
    }

    private fun isRecordedProcessAlive(pid: Int, expectedStartTicks: Long): Boolean {
        val observation = NetworkGatewayDaemon.inspectProcess(
            pid,
            expectedStartTicks,
            {
                val statPath = java.nio.file.Paths.get("/proc/$pid/stat")
                if (!java.nio.file.Files.isRegularFile(statPath)) {
                    0L
                } else {
                    val stat = String(
                        java.nio.file.Files.readAllBytes(statPath),
                        java.nio.charset.StandardCharsets.UTF_8,
                    )
                    NetworkGatewayDaemon.parseStartTicksFromStat(stat)
                }
            },
            {
                try {
                    android.system.Os.kill(pid, 0)
                    GatewaySlotLease.ProcessState.RUNNING
                } catch (error: android.system.ErrnoException) {
                    if (error.errno == android.system.OsConstants.ESRCH) {
                        GatewaySlotLease.ProcessState.EXITED
                    } else {
                        GatewaySlotLease.ProcessState.UNAVAILABLE
                    }
                }
            },
            { emptyList() },
        )
        return observation.state() != GatewaySlotLease.ProcessState.EXITED
    }

    private fun isAbstractSocketReachable(socketName: String): Boolean =
        try {
            android.net.LocalSocket().use { socket ->
                socket.connect(
                    android.net.LocalSocketAddress(
                        socketName,
                        android.net.LocalSocketAddress.Namespace.ABSTRACT,
                    ),
                )
            }
            true
        } catch (_: IOException) {
            false
        }
}
