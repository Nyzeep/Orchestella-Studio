package io.github.nyzeep.orchestella

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class ArtifactControlTest {
    private enum class Stall { CREATE, WRITE, CLOSE, READ, READ_CLOSE }

    /** Deliberately ignore interrupts until the test provider acknowledges release. */
    private fun hold(latch: CountDownLatch) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (true) {
            try {
                check(latch.await(end - System.nanoTime(), TimeUnit.NANOSECONDS))
                return
            } catch (_: InterruptedException) {
                // A real provider can finish much later than cancellation.
            }
        }
    }

    private inner class SlowStore(val stall: Stall) : ArtifactDestination {
        val entered = CountDownLatch(1)
        val closing = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val creates = AtomicInteger()
        val writes = AtomicInteger()
        val reads = AtomicInteger()
        val writeCloses = AtomicInteger()
        val readCloses = AtomicInteger()
        override val attempted get() = creates.get() != 0

        private fun pause() {
            entered.countDown()
            hold(resume)
        }

        override fun create(): OutputStream {
            check(creates.incrementAndGet() == 1)
            if (stall == Stall.CREATE) pause()
            return object : OutputStream() {
                override fun write(b: Int) = error("unexpected")
                override fun write(bytes: ByteArray, offset: Int, count: Int) {
                    writes.incrementAndGet()
                    if (stall == Stall.WRITE) {
                        entered.countDown()
                        hold(closing)
                    }
                }

                override fun close() {
                    check(writeCloses.incrementAndGet() == 1)
                    if (stall == Stall.CLOSE || stall == Stall.WRITE) {
                        closing.countDown()
                        pause()
                    }
                }
            }
        }

        override fun reopen(size: Long): InputStream {
            check(writeCloses.get() == 1)
            return object : ByteArrayInputStream(ByteArray(size.toInt())) {
                override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                    reads.incrementAndGet()
                    if (stall == Stall.READ) {
                        entered.countDown()
                        hold(closing)
                    }
                    return super.read(bytes, offset, count)
                }

                override fun close() {
                    check(readCloses.incrementAndGet() == 1)
                    closing.countDown()
                    pause()
                }
            }
        }

        override fun checkComplete(size: Long) = error("no success after interruption")
    }

    private fun verifyStop(stall: Stall, reason: ArtifactStop) = runBlocking {
        val controlClock = AtomicLong()
        val samples = CopyOnWriteArrayList<ArtifactStatus>()
        val control = ArtifactControl(controlClock::get) { samples.add(it) }
        val lane = ArtifactLane()
        val dest = SlowStore(stall)
        val queryCancelled = CountDownLatch(1)
        val portClosed = CountDownLatch(1)
        val queryReturned = CountDownLatch(1)
        val transfer = checkNotNull(lane.start {
            control.run({ true }, {
                queryCancelled.countDown()
                hold(queryReturned)
            }, { portClosed.countDown() }) {
                try {
                    val size = 65_537
                    ArtifactTransfer.export(ByteArray(size).inputStream(), size.toLong(), dest,
                        { if (control.halt != null) throw InterruptedIOException() },
                        control::progress, control.handles)
                    fail("unexpected completion")
                } catch (e: ArtifactFailure) {
                    assertEquals(ArtifactResidue.CHECK, e.cleanup)
                }
            }
            control.finish(false, dest.attempted)
        })
        // A dismissing Activity is merely an observer, never the owner of the slot.
        val waiter = launch(start = CoroutineStart.UNDISPATCHED) { transfer.await() }
        try {
            assertTrue(dest.entered.await(5, TimeUnit.SECONDS))
            if (reason == ArtifactStop.TIMEOUT) controlClock.set(90_001) else control.stop(reason)
            assertTrue(queryCancelled.await(3, TimeUnit.SECONDS))
            assertTrue(portClosed.await(3, TimeUnit.SECONDS))
            control.stop(ArtifactStop.LEFT)
            waiter.cancelAndJoin()
            if (stall != Stall.CREATE) assertTrue(dest.closing.await(3, TimeUnit.SECONDS))
            assertEquals(ArtifactPhase.STOPPING, samples.last().phase)
            assertEquals(reason, control.halt)
            assertTrue(lane.occupied())
            assertFalse(transfer.isCompleted)
            assertNull(lane.start { error("duplicate write") })
            dest.resume.countDown()
            // A late create or close cannot drop the slot while binder cancellation is pending.
            assertNull(lane.start { error("early release") })
        } finally {
            dest.resume.countDown()
            queryReturned.countDown()
        }
        val result = withTimeout(5000) { transfer.await() }
        assertEquals(if (reason == ArtifactStop.TIMEOUT) ArtifactPhase.FAILED else ArtifactPhase.CANCELLED, result.phase)
        assertEquals(ArtifactResidue.CHECK, result.residue)
        assertEquals(result, samples.last())
        assertEquals(1, samples.count { it.phase == ArtifactPhase.STOPPING })
        assertEquals(0, samples.count { it.phase == ArtifactPhase.COMPLETE })
        assertEquals(1, dest.creates.get())
        assertEquals(1, dest.writeCloses.get())
        if (stall == Stall.CREATE) assertEquals(0, dest.writes.get())
        if (stall == Stall.WRITE) assertEquals(1, dest.writes.get())
        if (stall == Stall.READ) assertEquals(1, dest.reads.get())
        assertEquals(if (stall == Stall.READ || stall == Stall.READ_CLOSE) 1 else 0, dest.readCloses.get())
        assertFalse(lane.occupied())
        assertEquals(1, checkNotNull(lane.start { 1 }).await())
    }

    @Test(timeout = 30_000) fun cancellationInterruptsProviderWriteAndReadback() {
        verifyStop(Stall.WRITE, ArtifactStop.CANCELLED)
        verifyStop(Stall.READ, ArtifactStop.CANCELLED)
    }

    @Test(timeout = 30_000) fun stopWaitingDoesNotReleaseABlockedCloseOrReplay() {
        verifyStop(Stall.CLOSE, ArtifactStop.LEFT)
        verifyStop(Stall.READ_CLOSE, ArtifactStop.CANCELLED)
    }

    @Test(timeout = 30_000) fun timeoutRetiresALateDescriptorWithoutWritingOrReopening() {
        verifyStop(Stall.CREATE, ArtifactStop.TIMEOUT)
        verifyStop(Stall.READ, ArtifactStop.TIMEOUT)
    }
}
