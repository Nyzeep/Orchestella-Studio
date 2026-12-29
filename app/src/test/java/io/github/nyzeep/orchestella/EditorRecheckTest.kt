package io.github.nyzeep.orchestella

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class EditorRecheckTest {
    @Test fun queuedErrorsCannotDismissAFresherPageOrReenableAnOldAction() {
        val operations = EditorOperations()
        val first = operations.begin()
        var displayed = 0
        var submitted = 0
        val obsoleteFailure = { operations.applyIfCurrent(first) { displayed-- } }
        val disconnect = operations.begin()
        val oldClose = { operations.applyIfCurrent(disconnect) { displayed-- } }
        val current = operations.begin()
        operations.applyIfCurrent(current) { displayed++ }
        obsoleteFailure()
        oldClose()
        assertEquals(1, displayed)
        operations.begin()
        operations.applyIfCurrent(current) { submitted++ }
        assertEquals(0, submitted)
    }

    @Test fun neitherSuccessfulRecoveryNorExpiryCanReplayTheOriginalInputOrServiceActions() {
        val state = EditorRecheck()
        var closed = 0
        var displayed = 0
        for (next in listOf(EditorCheck.VERIFIED, EditorCheck.UNAVAILABLE, EditorCheck.REJECTED)) {
            assertEquals(EditorRecheck.Action.COVER,
                state.complete(null, EditorCheck.PROBE_PENDING, true, true, 100) { closed++ })
            val pending = checkNotNull(state.pending)
            if (state.complete(pending, next, true, true, 200) == EditorRecheck.Action.DISPLAY) displayed++
            assertFalse(state.expire(pending))
            assertEquals(EditorRecheck.Action.IGNORE, state.complete(pending, EditorCheck.VERIFIED, true, true, 250))
        }
        assertEquals(2, closed)
        assertEquals(1, displayed)
    }

    @Test fun expiryRevokesOnlyTheCapturedLeaseEvenWhileTheOnlyWorkerIsBlocked() {
        val state = EditorRecheck()
        val blocked = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = thread { blocked.countDown(); finish.await(5, TimeUnit.SECONDS) }
        try {
            assertTrue(blocked.await(1, TimeUnit.SECONDS))
            var closes = 0
            state.complete(null, EditorCheck.UNAVAILABLE, true, true, 10) { closes++; release.countDown() }
            val ticket = checkNotNull(state.pending)
            assertTrue(state.expire(ticket))
            assertTrue(release.await(1, TimeUnit.SECONDS))
            assertTrue(worker.isAlive)
            assertEquals(1, closes)
            state.complete(null, EditorCheck.PROBE_PENDING, true, true, 20) { closes++ }
            assertFalse(state.expire(ticket))
            assertEquals(1, closes)
            state.cancel()
            assertEquals(2, closes)
            assertFalse(state.expire(ticket))
        } finally { finish.countDown(); worker.join() }
    }

    @Test fun aPausedSessionCannotReuseAnOfferOrCommitAStaleResult() {
        val active = EditorForeground()
        val revision = LocalEditorService.StartRevision("a".repeat(32), "before", "after")
        val owner = Any()
        fun offer() = EditorStartOffer(owner, revision, "directory", 1, 200, checkNotNull(active.current))
        var issued = 0
        fun send(ticket: EditorStartOffer, expected: LocalEditorService.StartRevision = revision, time: Long = 20) =
            ticket.once(owner, expected, "directory", 1, time, active.current) { issued++; "accepted" }
        active.resume()
        val previous = offer()
        active.pause()
        assertNull(send(previous))
        active.resume()
        assertNull(send(previous))
        assertNull(send(offer(), revision.copy(currentBoot = "other")))
        assertNull(send(offer(), revision.copy(job = "b".repeat(32))))
        assertNull(send(offer(), time = 200))
        assertNull(offer().once(owner, revision, "other", 1, 15, active.current) { issued++ })
        assertNull(offer().once(Any(), revision, "directory", 1, 15, active.current) { issued++ })
        assertNull(offer().once(owner, revision, "directory", 2, 15, active.current) { issued++ })
        assertEquals(0, issued)
        val first = offer()
        assertEquals("accepted", send(first))
        assertNull(send(first))
        val next = offer()
        try {
            next.once(owner, revision, "directory", 1, 15, active.current) { issued++; throw java.io.IOException() }
            throw AssertionError("missing acknowledgement")
        } catch (_: java.io.IOException) {}
        assertNull(send(next))
        assertEquals(2, issued)
    }

    private val temporary = setOf(EditorCheck.UNAVAILABLE, EditorCheck.PROBE_PENDING, EditorCheck.HTTP_TIMEOUT)

    @Test fun onlyAConfirmedLivePageCanSurviveOneUncertainRead() {
        for (reason in temporary) {
            val state = EditorRecheck()
            assertEquals(EditorRecheck.Action.COVER, state.complete(null, reason, true, true, 50))
            val attempt = checkNotNull(state.pending)
            assertEquals(EditorRecheck.Action.DISPLAY, state.complete(attempt, EditorCheck.VERIFIED, true, true, 1050))
            assertNull(state.pending)
            assertEquals(EditorRecheck.Action.IGNORE, state.complete(attempt, EditorCheck.VERIFIED, true, true, 1100))
        }
    }

    @Test fun unknownIdentityAndUnconfirmedLogoutNeverGainASecondRead() {
        for (check in EditorCheck.entries - EditorCheck.VERIFIED) {
            assertEquals(EditorRecheck.Action.CLOSE, EditorRecheck().complete(null, check, true, false, 0))
            if (check !in temporary) assertEquals(EditorRecheck.Action.CLOSE,
                EditorRecheck().complete(null, check, true, true, 0))
        }
    }

    @Test fun noRevivalAcrossExpiryReplacementOrAnySecondFailure() {
        for (check in EditorCheck.entries) {
            val state = EditorRecheck()
            assertEquals(EditorRecheck.Action.COVER, state.complete(null, EditorCheck.UNAVAILABLE, true, true, 5))
            val ticket = checkNotNull(state.pending)
            assertEquals(EditorRecheck.Action.IGNORE, state.complete(ticket, check, false, true, 6))
            assertSame(ticket, state.pending)
            val t = if (check == EditorCheck.VERIFIED) 5L + EditorRecheck.LIMIT_MS else 7L
            assertEquals(EditorRecheck.Action.CLOSE, state.complete(ticket, check, true, true, t))
            assertNull(state.pending)
            assertEquals(EditorRecheck.Action.IGNORE, state.complete(ticket, EditorCheck.VERIFIED, true, true, t))
        }
        val state = EditorRecheck()
        state.complete(null, EditorCheck.HTTP_TIMEOUT, true, true, 10)
        val stale = checkNotNull(state.pending)
        state.cancel()
        state.complete(null, EditorCheck.HTTP_TIMEOUT, true, true, 20)
        val replacement = checkNotNull(state.pending)
        assertEquals(EditorRecheck.Action.IGNORE, state.complete(stale, EditorCheck.VERIFIED, true, true, 30))
        assertSame(replacement, state.pending)
    }
}
