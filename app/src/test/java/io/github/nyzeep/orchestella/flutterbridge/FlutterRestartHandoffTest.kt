package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.ExecutionSessionRegistry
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

    private class Guest(reply: String) : RuntimeOwnedSession {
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
