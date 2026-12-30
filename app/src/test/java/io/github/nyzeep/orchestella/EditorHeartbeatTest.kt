package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.EditorHeartbeat.Response
import io.github.nyzeep.orchestella.EditorTelemetry.HttpFailure
import org.junit.Assert.assertEquals
import org.junit.Test

class EditorHeartbeatTest {
    private val expired = Response(200, """{"status":"expired","lastHeartbeat":120000}""")
    private val live = Response(200, """ { "lastHeartbeat" : 180001, "status" : "alive" } """)
    private val calls = mutableListOf<String>()

    private fun verify(
        before: Response = expired, after: Response = live, root: Int = 302,
        current: () -> Boolean = { true }, elapsed: () -> Long = { 0L },
    ): HttpFailure {
        calls.clear()
        return EditorHeartbeat.verify(current, elapsed, { refresh ->
            if (refresh) {
                calls.add("refresh")
                after
            } else {
                calls.add("health")
                before
            }
        }, {
            calls.add("root")
            root
        })
    }

    @Test fun ordinaryHealthStillRequiresAnAnonymousChallenge() {
        for (code in listOf(302, 303, 401, 403)) {
            assertEquals(HttpFailure.OK, verify(live, root = code))
            assertEquals(listOf("health", "root"), calls)
        }
    }

    @Test fun expiredNeedsNewerHeartbeatAfterChallenge() {
        assertEquals(HttpFailure.OK, verify())
        assertEquals(listOf("health", "root", "refresh"), calls)
        for (time in listOf(120000, 119999)) {
            assertEquals(HttpFailure.STALE_HEARTBEAT,
                verify(after = Response(200, live.body.replace("180001", time.toString()))))
        }
        assertEquals(HttpFailure.EXPIRED_HEARTBEAT, verify(after = expired))
        assertEquals(listOf("health", "root", "refresh"), calls)
    }

    @Test fun badRootDeniesBothPathsWithoutFollowup() {
        for (initial in listOf(live, expired)) for (code in listOf(200, 301, 307, 404, 500)) {
            assertEquals(HttpFailure.HTTP_STATUS, verify(initial, root = code))
            assertEquals(listOf("health", "root"), calls)
        }
    }

    @Test fun statusAndBodyLimitsApplyToBothHealthReads() {
        for ((response, failure) in listOf(
            Response(302, live.body) to HttpFailure.HTTP_STATUS,
            Response(503, expired.body) to HttpFailure.HTTP_STATUS,
            Response(200, live.body.padEnd(1025)) to HttpFailure.BODY_LIMIT,
        )) {
            assertEquals(failure, verify(response))
            assertEquals(listOf("health"), calls)
            assertEquals(failure, verify(after = response))
        }
        assertEquals(HttpFailure.OK, verify(Response(200, live.body.padEnd(1024))))
    }

    @Test fun onlyTheTwoTypedFieldsCanTriggerRecovery() {
        val bad = listOf(
            "", "{}", "[]", """{"status":"alive"}""", """{"lastHeartbeat":9}""",
            expired.body + "{}", expired.body.replace("expired", "unknown"),
            expired.body.replace("expired", "Expired"), expired.body.replace("\"expired\"", "true"),
            expired.body.replace("{", """{"status":"alive","""),
            expired.body.replace("}", ""","lastHeartbeat":5}"""),
            expired.body.replace("}", ""","extra":true}"""),
            expired.body.replace("\"", "'"), expired.body.replace(",", "\u000c,"),
        ) + listOf("0", "-1", "\"1\"", "1e2", "1.2", "null", "01", (1L shl 53).toString()).map {
            expired.body.replace("120000", it)
        }
        for (body in bad) {
            assertEquals(HttpFailure.BAD_JSON, verify(Response(200, body)))
            assertEquals(listOf("health"), calls)
            assertEquals(HttpFailure.BAD_JSON, verify(after = Response(200, body)))
        }
    }

    @Test fun anyChangeOfOwnerEndsThisCheck() {
        for (cutoff in 0..3) {
            assertEquals(HttpFailure.OWNER_LOST, verify(current = { calls.size < cutoff }))
            assertEquals(cutoff, calls.size)
        }
    }

    @Test fun sharedDeadlineCoversRootAndLateCompletion() {
        for (cutoff in 0..3) {
            assertEquals(HttpFailure.BUDGET_EXHAUSTED,
                verify(elapsed = { if (calls.size < cutoff) 0L else EditorHeartbeat.BUDGET_MS }))
            assertEquals(cutoff, calls.size)
        }
        assertEquals(HttpFailure.OK, verify(elapsed = { EditorHeartbeat.BUDGET_MS - 1 }))
    }

    @Test fun logoutDiagnosticsContainOnlyKnownStagesAndElapsedTime() {
        for (stage in EditorTelemetry.LogoutStage.entries) {
            assertEquals("event=logout stage=" + stage.name.lowercase() + " elapsed_ms=0",
                EditorTelemetry.formatLogout(stage, -1L))
        }
    }
}
