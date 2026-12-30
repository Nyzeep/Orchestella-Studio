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

    @Test fun firstCloseRecorderKeepsOnlyTheInitialReason() {
        val recorder = EditorTelemetry.FirstCloseRecorder()
        val first = recorder.record(
            EditorTelemetry.CloseReason.HEALTH_CHECK,
            EditorTelemetry.FAIL_WEB or EditorTelemetry.FAIL_VISIBILITY,
            recheckPending = true,
            check = EditorCheck.HTTP_TIMEOUT,
            detail = "READ_TIMEOUT",
        )
        assertTrue(first != null && first.contains("reason=health_check") &&
            first.contains("fail_mask=${EditorTelemetry.FAIL_WEB or EditorTelemetry.FAIL_VISIBILITY}") &&
            first.contains("recheck_pending=true") && first.contains("check=http_timeout") &&
            first.contains("detail=read_timeout"))
        assertEquals(EditorTelemetry.CloseReason.HEALTH_CHECK, recorder.firstReason)
        assertNull(recorder.record(EditorTelemetry.CloseReason.ON_STOP, 0, false, null))
        assertEquals(EditorTelemetry.CloseReason.HEALTH_CHECK, recorder.firstReason)
    }

    @Test fun samePageMaskFlagsEachIndependentClause() {
        assertEquals(0, EditorTelemetry.samePageMask(false, false, true, true, true, true, true, true, true))
        val expectedBits = listOf(
            EditorTelemetry.FAIL_CLOSED,
            EditorTelemetry.FAIL_STOPPING,
            EditorTelemetry.FAIL_NOT_FOREGROUND,
            EditorTelemetry.FAIL_COOKIES_NOT_READY,
            EditorTelemetry.FAIL_OWNER,
            EditorTelemetry.FAIL_EPOCH,
            EditorTelemetry.FAIL_POLICY,
            EditorTelemetry.FAIL_WEB,
            EditorTelemetry.FAIL_VISIBILITY,
        )
        val masks = listOf(
            EditorTelemetry.samePageMask(true, false, true, true, true, true, true, true, true),
            EditorTelemetry.samePageMask(false, true, true, true, true, true, true, true, true),
            EditorTelemetry.samePageMask(false, false, false, true, true, true, true, true, true),
            EditorTelemetry.samePageMask(false, false, true, false, true, true, true, true, true),
            EditorTelemetry.samePageMask(false, false, true, true, false, true, true, true, true),
            EditorTelemetry.samePageMask(false, false, true, true, true, false, true, true, true),
            EditorTelemetry.samePageMask(false, false, true, true, true, true, false, true, true),
            EditorTelemetry.samePageMask(false, false, true, true, true, true, true, false, true),
            EditorTelemetry.samePageMask(false, false, true, true, true, true, true, true, false),
        )
        assertEquals(expectedBits, masks)
    }

    @Test fun telemetryNeverLeaksUrlsQueriesPasswordsCookiesOrLongHex() {
        val secretHex = "a1b2c3d4e5f60718293a4b5c6d7e8f90"
        val secretUrl = "http://127.0.0.1:41234/login?folder=/mnt/oe-projects/secret&token=$secretHex"
        val cookie = "code-server-session=supersecretvalue"
        val summary = EditorTelemetry.probeSummary(
            accepted = true,
            kind = secretUrl,
            state = cookie,
            phase = secretHex,
            reason = "command-timeout",
            genPresent = true,
            genMatches = false,
        )
        val lines = listOf(
            EditorTelemetry.formatProbe(summary),
            EditorTelemetry.formatCheck(
                result = EditorCheck.HTTP_DENIED,
                probe = EditorCheck.VERIFIED,
                http = EditorTelemetry.HttpResult(
                    EditorCheck.HTTP_DENIED, EditorTelemetry.HttpStage.ROOT,
                    EditorTelemetry.HttpFailure.CONNECT_TIMEOUT, -1, 2001L, secretHex,
                ),
                elapsedMs = 2005L,
                hasForward = true,
                sameForward = true,
                leaseActive = true,
                resuming = false,
                recheckPending = false,
                samePageFailMask = 0,
                stage = secretUrl,
                errorClass = secretHex,
            ),
            EditorTelemetry.formatFirstClose(
                EditorTelemetry.CloseReason.PAGE_FINISHED_DENIED, 0, false, null, secretUrl,
            ),
            EditorTelemetry.formatBindingError(cookie, java.io.IOException(secretUrl)),
            EditorTelemetry.formatConnectError(java.lang.IllegalStateException(cookie), false, false),
        )
        for (line in lines) {
            for (forbidden in listOf(secretHex, "127.0.0.1", "login", "folder=", "secret", "code-server-session")) {
                assertFalse("leaked $forbidden in $line", line.contains(forbidden))
            }
        }
        assertTrue(lines[0].contains("reason=command-timeout"))
        assertTrue(lines[0].contains("phase=redacted"))
        assertTrue(lines[1].contains("http_stage=root") && lines[1].contains("http_fail=connect_timeout"))
        assertTrue(lines[1].contains("error=redacted"))
        assertTrue(lines[3].contains("error=IOException"))
    }

    @Test fun classifyHttpExceptionDistinguishesConnectFromReadTimeout() {
        assertEquals(EditorTelemetry.HttpFailure.CONNECT_TIMEOUT,
            EditorTelemetry.classifyHttpException(java.net.SocketTimeoutException("c"), connected = false))
        assertEquals(EditorTelemetry.HttpFailure.READ_TIMEOUT,
            EditorTelemetry.classifyHttpException(java.net.SocketTimeoutException("r"), connected = true))
        assertEquals(EditorTelemetry.HttpFailure.CONNECT_REFUSED,
            EditorTelemetry.classifyHttpException(java.net.ConnectException("ref"), connected = false))
        assertEquals(EditorTelemetry.HttpFailure.EOF,
            EditorTelemetry.classifyHttpException(java.io.EOFException(), connected = true))
        assertEquals(EditorTelemetry.HttpFailure.OTHER_IO,
            EditorTelemetry.classifyHttpException(java.io.IOException("x"), connected = true))
        assertEquals(EditorTelemetry.HttpFailure.OTHER_ERROR,
            EditorTelemetry.classifyHttpException(IllegalArgumentException("x"), connected = true))
    }

    @Test fun renderProcessGoneLogsMetadataClosesFailClosedAndSurvivesProcess() {
        val logs = mutableListOf<String>()
        val closed = mutableListOf<String>()
        val handled = EditorTelemetry.handleRenderProcessGone(
            didCrash = true,
            priorityAtExit = 2,
            log = { logs.add(it) },
            onClose = { closed.add(it) },
        )
        assertTrue(handled)
        assertEquals(listOf("event=webview_render_gone did_crash=true priority=2"), logs)
        assertEquals(1, closed.size)
        assertTrue(closed[0].contains("WebView 渲染进程已退出"))
    }

    @Test fun classifyCloseDistinguishesTimeoutIneligibleAndRepeatFailure() {
        val state = EditorRecheck()
        assertEquals(EditorRecheck.CloseOutcome.NONE, state.classifyClose(null, EditorCheck.VERIFIED, true, 10))
        assertEquals(EditorRecheck.CloseOutcome.FAILED, state.classifyClose(null, EditorCheck.REJECTED, true, 10))
        assertEquals(EditorRecheck.Action.COVER, state.complete(null, EditorCheck.UNAVAILABLE, true, true, 100))
        val ticket = checkNotNull(state.pending)
        // True timeout (>= LIMIT_MS)
        assertEquals(EditorRecheck.CloseOutcome.EXPIRED,
            state.classifyClose(ticket, EditorCheck.VERIFIED, true, 100L + EditorRecheck.LIMIT_MS))
        // Negative clock jump outside [0, LIMIT_MS)
        assertEquals(EditorRecheck.CloseOutcome.EXPIRED,
            state.classifyClose(ticket, EditorCheck.VERIFIED, true, 99L))
        // Eligibility lost inside window
        assertEquals(EditorRecheck.CloseOutcome.INELIGIBLE,
            state.classifyClose(ticket, EditorCheck.HTTP_TIMEOUT, false, 500L))
        // Repeat/fatal failure while still eligible inside window
        assertEquals(EditorRecheck.CloseOutcome.FAILED,
            state.classifyClose(ticket, EditorCheck.HTTP_TIMEOUT, true, 500L))
        assertEquals(EditorRecheck.CloseOutcome.FAILED,
            state.classifyClose(ticket, EditorCheck.REJECTED, true, 500L))
        // Pre-close state is preserved when passed explicitly after complete() clears pending
        val recorder = EditorTelemetry.FirstCloseRecorder()
        val line = recorder.record(
            EditorTelemetry.CloseReason.RECHECK_FAILED,
            0,
            recheckPending = true,
            check = EditorCheck.HTTP_TIMEOUT,
            detail = "repeat_fail",
        )
        assertTrue(line != null && line.contains("reason=recheck_failed") &&
            line.contains("recheck_pending=true") && line.contains("detail=repeat_fail"))
        assertEquals(EditorRecheck.Action.CLOSE, state.complete(ticket, EditorCheck.HTTP_TIMEOUT, true, true, 500L))
        assertNull(state.pending)
    }

    @Test fun probeTelemetryAllowlistMapsUnknownShortStringsToOther() {
        for (unknown in listOf("tok_abc123", "pw_hunter2", "alice-key", "z9-secret")) {
            val summary = EditorTelemetry.probeSummary(
                accepted = false,
                kind = unknown,
                state = unknown,
                phase = unknown,
                reason = unknown,
                genPresent = false,
                genMatches = false,
            )
            assertEquals("kind leaked $unknown", "other", summary.kind)
            assertEquals("state leaked $unknown", "other", summary.state)
            assertEquals("phase leaked $unknown", "other", summary.phase)
            assertEquals("reason leaked $unknown", "other", summary.reason)
            val line = EditorTelemetry.formatProbe(summary)
            assertFalse("formatted probe leaked $unknown: $line", line.contains(unknown))
        }
        val valid = EditorTelemetry.probeSummary(
            accepted = true,
            kind = "ok-features",
            state = "installed",
            phase = "authenticated-http",
            reason = "restart-required",
            genPresent = true,
            genMatches = true,
        )
        assertEquals("ok-features", valid.kind)
        assertEquals("installed", valid.state)
        assertEquals("authenticated-http", valid.phase)
        assertEquals("restart-required", valid.reason)
        assertEquals("unparsed", EditorTelemetry.probeSummary(true, "ok-features", "unparsed", "verification-pending", "command-timeout", false, false).state)
    }

    @Test fun revocationTrackerStaysBlockedUntilSessionLeavesRegistry() {
        val session = Any()
        val other = Any()
        val tracker = EditorRevocationTracker()
        assertFalse(tracker.isStillUnconfirmed(session))
        tracker.markUnconfirmed(session)
        assertTrue(tracker.isStillUnconfirmed(session))
        assertFalse(tracker.isStillUnconfirmed(other))
        assertFalse(tracker.isStillUnconfirmed(session))
        val cause = QemuInstanceLauncher.UnconfirmedForwardRevocationException("本地转发撤销未确认，请停止实例以关闭监听", java.io.IOException("boom"))
        assertTrue(EditorRevocationTracker.containsUnconfirmedForwardRevocation(cause))
        assertTrue(EditorRevocationTracker.containsUnconfirmedForwardRevocation(java.io.IOException("wrap", cause)))
        assertFalse(EditorRevocationTracker.containsUnconfirmedForwardRevocation(java.io.IOException("plain")))
    }
}
