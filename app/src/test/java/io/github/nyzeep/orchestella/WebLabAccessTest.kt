package io.github.nyzeep.orchestella

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java.io.FilterInputStream
import java.io.IOException
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.BooleanSupplier
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WebLabAccessTest {
    @Test(timeout = 5000)
    fun pauseWithoutStopWithdrawsTheOfferAndTheActiveListener() = runBlocking {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        for (granted in listOf(false, true)) {
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            val ready = CompletableDeferred<Unit>()
            val lateAnswer = CompletableDeferred<Boolean>()
            val disconnected = AtomicInteger()
            val exit = CountDownLatch(1)
            var opened = 0
            var active: BooleanSupplier? = null
            val window = launch {
                owner.lifecycle.withForegroundPreview {
                    withWebLabAccess({ true }, exit::await, { disconnected.incrementAndGet() }, {
                        if (!granted) ready.complete(Unit)
                        granted || lateAnswer.await()
                    }) { allowed ->
                        ++opened
                        active = allowed
                        ready.complete(Unit)
                        awaitCancellation()
                    }
                }
            }
            try {
                ready.await()
                owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
                assertEquals(Lifecycle.State.STARTED, owner.lifecycle.currentState)
                assertFalse(active?.asBoolean == true)
                owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
                lateAnswer.complete(true)
                window.join()
                assertTrue(window.isCancelled)
                assertEquals(if (granted) 1 else 0, opened)
                assertFalse(active?.asBoolean == true)
                assertEquals(1, disconnected.get())
                assertEquals(0, owner.lifecycle.observerCount)
            } finally {
                window.cancelAndJoin()
            }
        }
    }

    @Test
    fun previewOnlyStartsWhileResumedAndNeverAutoResumes() = runBlocking {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        var starts = 0
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        owner.lifecycle.withForegroundPreview { ++starts }
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        assertEquals(0, starts)
        owner.lifecycle.withForegroundPreview { ++starts }
        assertEquals(0, owner.lifecycle.observerCount)
        owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        assertEquals(1, starts)
    }

    @Test
    fun rendererLossRetiresOnlyItsWindowOnceEvenIfTheProviderFails() {
        val page = Any()
        val exits = mutableListOf<WebLabExit>()
        var disposed = 0
        lateinit var window: WebLabWindow<Any>
        window = WebLabWindow(page, {
            assertTrue(it === page)
            disposed++
            window.close()
            throw IllegalStateException("provider unavailable")
        }, exits::add)
        assertTrue(window.rendererGone(Any()))
        assertTrue(window.active)
        assertTrue(window.rendererGone(page))
        assertFalse(window.active)
        window.close()
        assertTrue(window.rendererGone(page))
        assertEquals(1, disposed)
        assertEquals(listOf(WebLabExit.RENDERER_GONE), exits)

        val next = WebLabWindow(page, { disposed++ }, exits::add)
        next.close()
        assertTrue(next.rendererGone(page))
        assertEquals(2, disposed)
        assertEquals(listOf(WebLabExit.RENDERER_GONE, WebLabExit.CLOSED), exits)
    }

    @Test(timeout = 5000)
    fun cancelledReadFailingOnDisconnectStillDrainsStopped() = runBlocking {
        val exit = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val reading = CompletableDeferred<Unit>()
        val failed = AtomicBoolean()
        Helper().use { helper ->
            val granted = withWebLabAccess({ true }, exit::await, closed::countDown, { true }) {
                helper.web.confirm(helper.ticket)
                val monitor = launch(Dispatchers.IO) {
                    monitorWebLabRead {
                        reading.complete(Unit)
                        // A socket read can ignore the thread interrupt until close.
                        while (true) {
                            try {
                                assertTrue(closed.await(2, TimeUnit.SECONDS))
                                break
                            } catch (_: InterruptedException) { /* keep waiting for disconnect */ }
                        }
                        failed.set(true)
                        throw IOException("socket closed")
                    }
                }
                reading.await()
                monitor.cancel()
            }
            assertTrue(granted)
            assertTrue(failed.get())
            helper.web.stop()
            assertEquals(0, helper.web.pendingPid())
        }
    }

    @Test(timeout = 5000)
    fun activeMonitorStillReportsTheOriginalReadFailure() = runBlocking {
        val failure = IOException("unexpected EOF")
        val result = runCatching { monitorWebLabRead { throw failure } }
        val reported = result.exceptionOrNull()
        assertTrue(reported is IOException)
        assertEquals(failure.message, reported?.message)
        // Coroutine stack-trace recovery can copy the exception and attach the original as its cause.
        assertTrue(reported === failure || reported?.cause === failure)
    }

    @Test(timeout = 5000)
    fun pendingPromptWithdrawsOnceOnRelayOrProjectChangeWhilePtyLives() = runBlocking {
        for (relayChanged in listOf(true, false)) {
            val exit = CountDownLatch(1)
            val shown = AtomicInteger()
            val dismissed = AtomicInteger()
            val disconnected = AtomicInteger()
            val foreground = Thread.currentThread()
            val result = runCatching {
                withWebLabAccess(
                    current = { !relayChanged || shown.get() == 0 },
                    waitForExit = exit::await,
                    disconnect = { disconnected.incrementAndGet() },
                    request = {
                        shown.incrementAndGet()
                        try { awaitCancellation() } finally { dismissed.incrementAndGet() }
                    },
                    checkProject = {
                        assertTrue(Thread.currentThread() !== foreground)
                        if (!relayChanged && shown.get() != 0) throw ProjectProblem("project changed")
                    },
                ) { error("stale offer") }
            }
            assertTrue(result.exceptionOrNull() is ProjectProblem)
            assertEquals(1L, exit.count)
            assertEquals(1, shown.get())
            assertEquals(1, dismissed.get())
            assertEquals(1, disconnected.get())
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test(timeout = 5000)
    fun unacknowledgedOfferExpiresBeforeTheGuestIdleDeadline() = runTest {
        val exit = CountDownLatch(1)
        val disconnected = AtomicInteger()
        val granted = withWebLabAccess({ true }, exit::await, { disconnected.incrementAndGet() },
            { awaitCancellation() }) { error("expired") }
        assertFalse(granted)
        assertEquals(20_000L, testScheduler.currentTime)
        assertEquals(1, disconnected.get())
    }

    @Test(timeout = 5000)
    fun declinedStaleAndCancelledOffersNeverBind() = runBlocking {
        val disconnected = AtomicInteger()
        val exit = CountDownLatch(1)
        val disconnect = { disconnected.incrementAndGet(); Unit }
        assertFalse(withWebLabAccess({ true }, exit::await, disconnect, { false }) { error("declined") })
        var current = true
        val stale = runCatching {
            withWebLabAccess({ current }, exit::await, disconnect, { current = false; true }) { error("stale") }
        }
        assertTrue(stale.exceptionOrNull() is ProjectProblem)
        val pending = CompletableDeferred<Unit>()
        val job = launch {
            withWebLabAccess({ true }, exit::await, disconnect, {
                pending.complete(Unit)
                awaitCancellation()
            }) { error("cancelled") }
        }
        pending.await()
        job.cancelAndJoin()
        assertEquals(3, disconnected.get())
    }

    @Test(timeout = 5000)
    fun ptyExitWithdrawsPendingOfferAndRevokesLiveAccessWithoutAHealthPoll() = runBlocking {
        for (granted in listOf(false, true)) {
            val exit = CountDownLatch(1)
            val disconnected = AtomicInteger()
            var listener: BooleanSupplier? = null
            val result = runCatching {
                withWebLabAccess({ true }, exit::await, { disconnected.incrementAndGet() }, {
                    if (!granted) {
                        exit.countDown()
                        awaitCancellation()
                    }
                    true
                }) { live ->
                    assertTrue(live.asBoolean)
                    listener = live
                    exit.countDown()
                    awaitCancellation()
                }
            }
            assertTrue(result.exceptionOrNull() is ProjectProblem)
            assertEquals(granted, listener != null)
            assertFalse(listener?.asBoolean == true)
            assertEquals(1, disconnected.get())
        }
    }

    @Test(timeout = 5000)
    fun grantIsBoundToThisGenerationAndCannotSurviveTheWindow() = runBlocking {
        val exit = CountDownLatch(1)
        var current = true
        lateinit var listener: BooleanSupplier
        val closed = AtomicInteger()
        assertTrue(withWebLabAccess({ current }, exit::await, { closed.incrementAndGet() }, { true }) { live ->
            listener = live
            assertTrue(live.asBoolean)
            current = false
            assertFalse(live.asBoolean)
            current = true
            assertFalse(live.asBoolean)
        })
        assertFalse(listener.asBoolean)
        assertEquals(1, closed.get())
    }

    // Complete the real upload framing, then answer from this helper's private PTY.
    private class Helper(val proof: String = "VERIFIED " + "b".repeat(32)) : AutoCloseable {
        private val input = PipedInputStream()
        private val peer = PipedOutputStream(input)
        var current = true
        var loseOwnerOnVerify = false
        var dropProof = false
        var attempts = 0
        private val stream = object : FilterInputStream(input) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (attempts > 0 && dropProof) throw IOException("interrupted")
                return super.read(buffer, offset, length)
            }
        }
        private val terminal = object : OutputStream() {
            var size = -1
            var sent = 0
            override fun write(b: Int) = error("unexpected byte")
            override fun write(bytes: ByteArray) {
                val command = bytes.toString(Charsets.US_ASCII)
                val reply = when {
                    size < 0 -> {
                        size = command.substringAfter(" n=").substringBefore(';').toInt()
                        "BOOT"
                    }
                    sent < size -> {
                        sent += bytes.size
                        if (sent == size) "REQUEST 31" else "PART $sent"
                    }
                    command.startsWith("START ") -> "READY " + "a".repeat(64) + " " + "b".repeat(32)
                    command == "VERIFY\n" -> {
                        attempts++
                        if (loseOwnerOnVerify) current = false
                        proof
                    }
                    command == "STOP\n" -> "STOPPED"
                    else -> error("unexpected command")
                }
                peer.write("WEB:$reply\n".toByteArray())
            }
        }
        val web = WebLabGuest(stream, terminal) { current }
        val ticket = web.start(WebLabGuest.Target("developer", "web-lab-1beefa", "index.html"), "page".toByteArray())
        override fun close() {
            peer.close()
            input.close()
        }
    }

    @Test(timeout = 5000)
    fun aReceiptCannotAuthorizeADifferentHelperOrBeReplayed() {
        Helper().use { first ->
            Helper().use { second ->
                assertThrows(IOException::class.java) { first.web.confirm(second.ticket) }
                assertEquals(0, first.attempts)
                first.web.confirm(first.ticket)
                assertThrows(IOException::class.java) { first.web.confirm(first.ticket) }
                assertEquals(1, first.attempts)
                first.web.stop()
                second.web.stop()
            }
        }
        for (reply in listOf("STALE", "BUSY", "CHANGED", "VERIFIED " + "c".repeat(32), "VERIFIED")) {
            Helper(reply).use { helper ->
                assertThrows(IOException::class.java) { helper.web.confirm(helper.ticket) }
                assertEquals(31, helper.web.pendingPid())
                helper.web.stop()
                assertEquals(0, helper.web.pendingPid())
            }
        }
        Helper().use { helper ->
            helper.loseOwnerOnVerify = true
            assertThrows(IOException::class.java) { helper.web.confirm(helper.ticket) }
            assertEquals(31, helper.web.pendingPid())
            helper.web.stop()
        }
    }

    @Test(timeout = 5000)
    fun anInterruptedConfirmationStillRequiresTheStopReceipt() {
        Helper().use { helper ->
            helper.dropProof = true
            assertThrows(IOException::class.java) { helper.web.confirm(helper.ticket) }
            assertEquals(31, helper.web.pendingPid())
            helper.dropProof = false
            helper.web.stop()
            assertEquals(0, helper.web.pendingPid())
            assertEquals(1, helper.attempts)
        }
    }
}
