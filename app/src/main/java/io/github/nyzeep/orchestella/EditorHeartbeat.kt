package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.EditorTelemetry.HttpFailure

/** The pinned code-server excludes /healthz from activity. Only the anonymous root may renew it. */
internal object EditorHeartbeat {
    const val BUDGET_MS = 8_000L
    const val LIMIT = 1024

    data class Response(val code: Int, val body: String)
    private data class Pulse(val alive: Boolean, val timestamp: Long)

    // Match the two-field wire format in either order. Reject coercion, duplicates and extra fields.
    private const val WS = """[ \t\r\n]*"""
    private const val STATUS = "\"status\"$WS:$WS\"(alive|expired)\""
    private const val TIME = "\"lastHeartbeat\"$WS:$WS([1-9][0-9]{0,15})"
    private val statusFirst = Regex("$WS\\{$WS$STATUS$WS,$WS$TIME$WS\\}$WS")
    private val timeFirst = Regex("$WS\\{$WS$TIME$WS,$WS$STATUS$WS\\}$WS")

    private fun parse(body: String): Pulse? {
        val first = statusFirst.matchEntire(body)
        val fields = first ?: timeFirst.matchEntire(body) ?: return null
        val time = fields.groupValues[if (first != null) 2 else 1].toLongOrNull() ?: return null
        if (time > 9_007_199_254_740_991L) return null
        return Pulse(fields.groupValues[if (first != null) 1 else 2] == "alive", time)
    }

    fun verify(
        current: () -> Boolean, elapsed: () -> Long,
        health: (refresh: Boolean) -> Response, anonymousRoot: () -> Int,
    ): HttpFailure {
        fun guard(): HttpFailure? = when {
            !current() -> HttpFailure.OWNER_LOST
            elapsed() !in 0L until BUDGET_MS -> HttpFailure.BUDGET_EXHAUSTED
            else -> null
        }
        guard()?.let { return it }
        val initial = health(false)
        if (initial.code != 200) return HttpFailure.HTTP_STATUS
        if (initial.body.length > LIMIT) return HttpFailure.BODY_LIMIT
        val before = parse(initial.body) ?: return HttpFailure.BAD_JSON
        guard()?.let { return it }
        when (anonymousRoot()) {
            302, 303, 401, 403 -> Unit
            else -> return HttpFailure.HTTP_STATUS
        }
        guard()?.let { return it }
        if (before.alive) return HttpFailure.OK

        // Exactly one extra read, under the original deadline. Never retry a user operation.
        val refreshed = health(true)
        guard()?.let { return it }
        if (refreshed.code != 200) return HttpFailure.HTTP_STATUS
        if (refreshed.body.length > LIMIT) return HttpFailure.BODY_LIMIT
        val after = parse(refreshed.body) ?: return HttpFailure.BAD_JSON
        return when {
            !after.alive -> HttpFailure.EXPIRED_HEARTBEAT
            after.timestamp <= before.timestamp -> HttpFailure.STALE_HEARTBEAT
            else -> HttpFailure.OK
        }
    }
}
