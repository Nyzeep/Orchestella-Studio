package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.ArchPowerGuard
import io.github.nyzeep.orchestella.ArchRecoveryProtocol
import io.github.nyzeep.orchestella.ExecutionSessionRegistry
import io.github.nyzeep.orchestella.InstanceDetailActionRules
import io.github.nyzeep.orchestella.InstanceLaunchGuard
import io.github.nyzeep.orchestella.InstanceLaunchSequence
import io.github.nyzeep.orchestella.PersistentTerminalSessionPool.StopIntent
import io.github.nyzeep.orchestella.RuntimeOwnedSession
import io.github.nyzeep.orchestella.RuntimeProcessSupervisor.StopResult
import io.github.nyzeep.orchestella.runtime.contract.BridgeClient
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.CapabilityMatrix
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.time.Clock
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FlutterRestartHandoffTest {
    @get:Rule val folder = TemporaryFolder()

    private class Guest(reply: String) : RuntimeOwnedSession, ArchPowerGuard.Owner {
        var guard: ArchPowerGuard? = null
        override fun archPowerGuard() = guard
        val wire = ByteArrayOutputStream()
        private val input = ByteArrayInputStream(("ORCHESTELLA/READY 1\n$reply\n").toByteArray())
        private val client = BridgeClient(input, wire)
        private val console = PipedInputStream()
        private val keepOpen = PipedOutputStream(console)
        var stopResult = StopResult.CONFIRMED
        var exitCode = 0
        var alive = true

        init {
            assertTrue(client.handshake("a".repeat(64)).accepted())
            wire.reset()
        }

        override fun waitFor() = exitCode
        override fun capabilityMatrix() = CapabilityMatrix.userModeKernelBaseline()
        override fun terminalInput() = ByteArrayOutputStream()
        override fun terminalOutput() = console
        override fun controlInput() = wire
        override fun controlOutput() = input
        override fun bridgeClient() = client
        override fun isRuntimeAlive() = alive
        override fun stopRuntime(graceMs: Long): StopResult {
            if (stopResult != StopResult.UNCONFIRMED) close()
            return stopResult
        }

        override fun close() {
            alive = false
            keepOpen.close()
            console.close()
        }
    }

    private inner class Boot(reply: String) {
        val store = InstanceLifecycle.FileStore(folder.newFolder().toPath())
        val controller = InstanceLifecycle.Controller(store, Clock.systemUTC())
        val instance = controller.create(
            InstanceLifecycle.DistroReference("debian", "13"), folder.newFile().toPath(),
        )
        val id = instance.id()
        val guest = Guest(reply)
        var time = 0L
        var requested = true
        var starts = 0
        var holds = 0

        init {
            InstanceLaunchGuard.begin(id)
            InstanceLaunchSequence.beforeLaunch(controller, instance)
            ExecutionSessionRegistry.register(id, guest)
        }

        private val source = requireNotNull(ExecutionSessionRegistry.getLiveSession(id))

        fun restart(onWait: () -> Unit): String? = FlutterRestartHandoff.run(
            id, source, store, { requested }, { time },
            pause = {
                assertEquals(1, holds)
                time += it
                onWait()
            },
            retainForeground = { target, generation ->
                assertEquals(id, target)
                assertEquals(source.holder().generation(), generation)
                holds++
                AutoCloseable { holds-- }
            },
        ) { stopped ->
            assertEquals(1, holds)
            assertEquals(id, stopped.id())
            assertEquals(InstanceLifecycle.State.STOPPED, stopped.state())
            assertFalse(InstanceLaunchGuard.isInFlight(id))
            assertNull(ExecutionSessionRegistry.get(id))
            starts++
            InstanceLaunchSequence.beforeLaunch(controller, stopped)
            null
        }

        fun exit() = InstanceLaunchSequence.awaitGuestExit(controller, id, guest) {}
    }

    private fun fixture(reply: String = "ORCHESTELLA/OK power", test: Boot.() -> Unit) {
        val boot = Boot(reply)
        try {
            boot.test()
            assertEquals("No restart hold survives a terminal outcome", 0, boot.holds)
        } finally {
            boot.guest.stopResult = StopResult.CONFIRMED
            ExecutionSessionRegistry.unregister(boot.id)
            InstanceLaunchGuard.end(boot.id)
        }
    }

    @Test fun archUpgradeBlocksRestartTerminalForceAndDetailWithoutSettingStopIntent() = fixture {
        val guard = ArchPowerGuard { error("PTY disconnected") }
        guest.guard = guard
        assertTrue(ArchPowerGuard.keepsLease(guest))
        fun refused() {
            for (force in listOf(false, true)) {
                assertThrows(ArchPowerGuard.Blocked::class.java) {
                    ExecutionSessionRegistry.requestStop(id, guest, if (force) StopIntent.FORCE else StopIntent.GRACEFUL) {
                        fail("blocked power action ran")
                    }
                }
            }
            assertThrows(ArchPowerGuard.Blocked::class.java) { InstanceDetailActionRules.requestShutdown(guest) }
            assertTrue(restart { fail("shutdown queued") }.orEmpty().contains("Arch"))
            assertEquals(StopIntent.NONE, ExecutionSessionRegistry.stopIntent(id, guest))
            assertEquals(0, guest.wire.size())
            assertEquals(0, starts)
        }
        guard.reserveUpgrade().use {
            assertFalse(guard.canTerminateLiveGuest())
            refused()
        }
        refused() // a failed live read after the action cannot silently unlock power
        guest.alive = false
        assertFalse(ArchPowerGuard.keepsLease(guest))
    }

    @Test fun freshArchGuestsNeedNoProbeOrPowerRetry() = fixture {
        assertFalse(ArchPowerGuard.isProbeHost("arch-linux"))
        assertFalse(ArchPowerGuard.isProbeHost("w0207-arch-" + "a".repeat(13)))
        assertTrue(ArchPowerGuard.isProbeHost("w0207-arch-" + "a".repeat(12)))
        val empty = mapOf("SCRIPT_PRESENT" to "0", "IDLE_SEED" to "1")
        guest.guard = ArchPowerGuard { ArchRecoveryProtocol.classifySnapshot(id, "g", 0, empty, null, null, null) }
        ArchPowerGuard.power(guest, true) { assertTrue(guest.guard!!.canTerminateLiveGuest()) }
        assertFalse(guest.guard!!.canTerminateLiveGuest())
        assertNull(restart { exit() })
        assertEquals(1, starts)
    }

    @Test fun publicationFailureAndInterruptedInstallPermitGracefulShutdownOnly() {
        val common = mapOf(
            "OPERATION_ID" to "a".repeat(32), "RUNNER_STATUS" to "STALE",
            "PACMAN_ACTIVE" to "0", "DB_LOCK_PRESENT" to "0", "RETRY_SAFE" to "0",
        )
        for (receipt in listOf(
            common + mapOf("STATE_VALID" to "0", "READ_ONLY" to "1", "POWER_GRACEFUL_ONLY" to "1",
                "FAILURE_REASON" to "STATE_COMMIT_INCOMPLETE"),
            common + mapOf("STATE_VALID" to "1", "FAILURE_REASON" to "INTERRUPTED_TRANSACTION",
                "UPGRADE_PHASE_CLASS" to "post", "UPGRADE_STATE_STAGE" to "POST_CHECK",
                "INSTALL_STARTED" to "1", "INSTALL_EVER_STARTED" to "1", "INSTALL_COMPLETED" to "0",
                "BACKUP_READY" to "0", "RECOVERY_ACTION" to "RESTORE_BACKUP"),
            common + mapOf("STATE_VALID" to "1", "FAILURE_REASON" to "INTERRUPTED_TRANSACTION",
                "UPGRADE_PHASE_CLASS" to "transaction", "UPGRADE_STATE_STAGE" to "INSTALL_UPGRADE",
                "INSTALL_STARTED" to "1", "INSTALL_EVER_STARTED" to "1", "INSTALL_COMPLETED" to "0",
                "BACKUP_READY" to "1", "BACKUP_KIND" to "config_and_metadata", "RECOVERY_ACTION" to "RESTORE_BACKUP"),
        )) fixture {
            var checks = 0
            guest.guard = ArchPowerGuard {
                checks++
                ArchRecoveryProtocol.classifySnapshot(id, "g", 1, receipt, null, null, null)
            }
            assertEquals(ArchPowerGuard.RECOVER, restart { fail("no restart after interruption") })
            assertThrows(ArchPowerGuard.Blocked::class.java) {
                ExecutionSessionRegistry.requestStop(id, guest, StopIntent.FORCE) { fail("force stop ran") }
            }
            assertEquals(0, guest.wire.size())
            ExecutionSessionRegistry.requestStop(id, guest, StopIntent.GRACEFUL) {
                assertFalse(guest.guard!!.canTerminateLiveGuest())
                FlutterRestartHandoff.requestShutdown(guest)
            }
            assertEquals(3, checks) // nested shutdown shares the same command's inspection
            assertEquals("ORCHESTELLA/POWER shutdown\n", guest.wire.toString())
        }
    }

    @Test fun externalArchLockBlocksUntilTheSameGuestReturnsAFreshTerminalReceipt() = fixture {
        val end = mapOf(
            "STATE_VALID" to "1", "OPERATION_ID" to "a".repeat(32), "UPGRADE_STATE_STAGE" to "FINALIZED",
            "INSTALL_STARTED" to "0", "INSTALL_EVER_STARTED" to "1", "INSTALL_COMPLETED" to "1",
            "RUNNER_STATUS" to "ABSENT", "PACMAN_ACTIVE" to "0", "DB_LOCK_PRESENT" to "0",
        )
        var fields = end + ("DB_LOCK_PRESENT" to "1")
        guest.guard = ArchPowerGuard { ArchRecoveryProtocol.classifySnapshot(id, "g", 0, fields, null, null, null) }
        assertTrue(restart { fail("locked guest stopped") }.orEmpty().contains("Arch"))
        fields = end - "RUNNER_STATUS"
        assertTrue(restart { fail("unknown guest stopped") }.orEmpty().contains("Arch"))
        assertEquals(0, guest.wire.size())
        fields = end
        assertNull(restart { exit() })
        assertEquals(1, starts)
        assertEquals("ORCHESTELLA/POWER shutdown\n", guest.wire.toString())
    }

    @Test fun acceptedShutdownWaitsForTheOwnerThenRestartsExactlyOnce() = fixture {
        var waits = 0
        val failure = restart {
            assertEquals(0, starts)
            if (++waits == 3) assertEquals(InstanceLaunchSequence.ExitStatus.NORMAL, exit().status())
        }
        assertNull(failure)
        assertEquals(3, waits)
        assertEquals("ORCHESTELLA/POWER shutdown\n", guest.wire.toString())
        assertEquals(1, starts)
        assertEquals(InstanceLifecycle.State.RUNNING, store.load(id).state())
    }

    @Test fun unconfirmedExitTimesOutWithoutResetOrForce() = fixture {
        guest.stopResult = StopResult.UNCONFIRMED
        val failure = restart {
            assertEquals(InstanceLaunchSequence.ExitStatus.STOP_UNCONFIRMED, exit().status())
            time = 60_000
        }
        assertTrue(failure.orEmpty().contains("停止未确认"))
        assertSame(guest, ExecutionSessionRegistry.get(id))
        assertTrue(InstanceLaunchGuard.isInFlight(id))
        assertEquals(InstanceLifecycle.State.RUNNING, store.load(id).state())
        assertEquals(0, starts)
    }

    @Test fun oldRequestCannotLaunchAfterReplacementHasAlreadyExited() = fixture {
        assertNotNull(restart {
            exit()
            assertNotNull(InstanceLaunchGuard.begin(id))
            InstanceLaunchGuard.end(id)
        })
        assertEquals(0, starts)
    }

    @Test fun freshStopCancelsThePendingRestart() = fixture {
        assertNotNull(restart {
            requested = false
            exit()
        })
        assertEquals(0, starts)
    }

    @Test fun forceStopAndConfirmedExitBetweenPollsCancelRestart() = fixture {
        assertNotNull(restart {
            ExecutionSessionRegistry.requestStop(id, guest, StopIntent.FORCE) {}
            guest.exitCode = 137
            assertEquals(InstanceLaunchSequence.ExitStatus.NORMAL, exit().status())
            assertNull(ExecutionSessionRegistry.get(id))
        })
        assertEquals(0, starts)
        assertEquals(InstanceLifecycle.State.STOPPED, store.load(id).state())
    }

    @Test fun crashDoesNotBecomeANormalRestart() = fixture {
        guest.exitCode = 1
        assertNotNull(restart { exit() })
        assertEquals(0, starts)
        assertEquals(InstanceLifecycle.State.CRASHED, store.load(id).state())
    }

    @Test fun rejectedShutdownDoesNotStartOrReset() = fixture("ORCHESTELLA/ERROR power-failed") {
        assertNotNull(restart { fail("Rejected requests must not wait for an exit") })
        assertEquals(0, starts)
        assertEquals(InstanceLifecycle.State.RUNNING, store.load(id).state())
        assertSame(guest, ExecutionSessionRegistry.get(id))
    }

    @Test fun interruptedWaitReleasesForegroundAndLeavesExitToItsOwner() = fixture {
        assertThrows(InterruptedException::class.java) {
            restart { throw InterruptedException() }
        }
        assertEquals(0, starts)
        assertSame(guest, ExecutionSessionRegistry.get(id))
        exit()
        assertEquals(0, starts)
        assertEquals(InstanceLifecycle.State.STOPPED, store.load(id).state())
    }

    @Test fun evenConfirmedLateExitCannotStartBeyondDeadline() = fixture {
        assertNotNull(restart {
            time = 60_001
            exit()
        })
        assertEquals(0, starts)
        assertEquals(InstanceLifecycle.State.STOPPED, store.load(id).state())
    }
}
