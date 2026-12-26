package io.github.nyzeep.orchestella

import android.os.Looper
import io.github.nyzeep.orchestella.ArchRecoveryProtocol.Power
import java.io.IOException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/** One guard per isolated Arch launch. No state is inherited by a replacement session. */
internal class ArchPowerGuard(private val inspect: () -> ArchRecoveryProtocol.Snapshot) {
    interface Owner {
        fun archPowerGuard(): ArchPowerGuard?
    }

    class Blocked(message: String) : IOException(message)

    private val lock = ReentrantLock()
    private var authorized = Power.DENY
    val busy get() = lock.isLocked

    // Only the thread executing a checked power action can retire a live
    // runtime. A concurrent unregister or pool replacement has no such grant.
    fun canTerminateLiveGuest() = lock.isHeldByCurrentThread && authorized == Power.ALLOW

    fun reserveUpgrade(): AutoCloseable {
        if (lock.isHeldByCurrentThread || !lock.tryLock()) throw Blocked(BUSY)
        return AutoCloseable { lock.unlock() }
    }

    private fun runPower(requiresCleanState: Boolean, action: PersistentTerminalSessionPool.ExitAction) {
        // A registry action may delegate to the native terminate/shutdown path.
        if (lock.isHeldByCurrentThread && authorized != Power.DENY) {
            if (requiresCleanState && authorized == Power.SHUTDOWN_ONLY) throw Blocked(RECOVER)
            return action.run()
        }
        reserveUpgrade().use {
            val live = try {
                inspect()
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw Blocked(UNKNOWN)
            } catch (_: Exception) {
                throw Blocked(UNKNOWN)
            }
            if (live.power == Power.DENY || live.inFlight || live.dbLockPresent) {
                throw Blocked(if (live.inFlight) BUSY else UNKNOWN)
            }
            if (requiresCleanState && live.power == Power.SHUTDOWN_ONLY) throw Blocked(RECOVER)
            authorized = live.power
            try {
                action.run()
            } finally {
                authorized = Power.DENY
            }
        }
    }

    companion object {
        const val BUSY = "Arch 升级正在进行，已阻止停止和重启。请等待完成后再操作。"
        const val UNKNOWN = "无法确认 Arch 升级状态。请关闭空闲终端后到实例诊断重新检查，勿强制停机或删锁。"
        const val RECOVER = "Arch 升级中断。请先正常关机并核对整盘冷备，勿直接重启或强制停机。"

        // Matches check_target in w0207_arch_guest.sh. Ordinary Arch instances
        // cannot run this QA transaction and need no auxiliary console to stop.
        @JvmStatic fun isProbeHost(hostname: String?) =
            hostname != null && Regex("w0207-arch-[0-9a-f]{12}").matches(hostname)

        @JvmStatic fun of(session: ExecutionSession?): ArchPowerGuard? = (session as? Owner)?.archPowerGuard()

        @JvmStatic fun keepsLease(session: ExecutionSession?): Boolean =
            of(session) != null && session is RuntimeOwnedSession && session.isRuntimeAlive

        @JvmStatic @Throws(IOException::class)
        fun power(session: ExecutionSession, requiresCleanState: Boolean, action: PersistentTerminalSessionPool.ExitAction) {
            val guard = of(session) ?: return action.run()
            guard.runPower(requiresCleanState, action)
        }

        @JvmStatic fun create(session: ExecutionSession, id: String, generation: String) = ArchPowerGuard {
            // Also covers a transaction started from the primary QA console,
            // an Activity recreation, or a previous recovery PTY timeout.
            check(Looper.myLooper() != Looper.getMainLooper())
            val pty = checkNotNull(session.secondaryTerminals()).open(132, 32, 3_000)
            val task = FutureTask {
                ArchRecoveryProtocol.exchange(
                    pty.terminalOutput(), pty.terminalInput(), id, generation, "inspect", null,
                    current = { ExecutionSessionRegistry.generation(id, session) == generation },
                )
            }
            try {
                Thread(task, "arch-power-check").apply { isDaemon = true }.start()
                task.get(12, TimeUnit.SECONDS)
            } finally {
                task.cancel(true)
                pty.close()
            }
        }
    }
}
