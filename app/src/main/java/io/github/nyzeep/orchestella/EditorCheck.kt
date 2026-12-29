package io.github.nyzeep.orchestella

internal enum class EditorCheck {
    VERIFIED, REJECTED, UNAVAILABLE, PROBE_PENDING, HTTP_TIMEOUT, HTTP_DENIED, OWNER_LOST, FORWARD_LOST;
    val temporary get() = this == UNAVAILABLE || this == PROBE_PENDING || this == HTTP_TIMEOUT

    fun message() = when (this) {
        OWNER_LOST -> "实例、项目或权限已变化。请返回工作站重新打开。"
        FORWARD_LOST -> "本机入口已失效。请重新检查连接。"
        HTTP_TIMEOUT -> "未能及时确认本机连接。请重新检查。"
        HTTP_DENIED -> "本机服务健康检查未通过。请重新检查。"
        UNAVAILABLE, PROBE_PENDING -> "仍无法确认服务状态。请重新检查。"
        REJECTED -> "未能核实当前服务身份和认证。请重新检查。"
        VERIFIED -> "服务复核已过期。请重新检查连接。"
    }
}

/** One UI-thread ticket for the covered page. A late result cannot consume a newer ticket. */
internal class EditorRecheck {
    companion object {
        const val LIMIT_MS = 11_000L
        const val DELAY_MS = 400L
    }
    enum class Action { IGNORE, DISPLAY, COVER, CLOSE }
    class Attempt(val begun: Long, val release: () -> Unit)
    var pending: Attempt? = null
        private set
    fun cancel() { pending?.let { expire(it) } }
    fun expire(attempt: Attempt): Boolean {
        if (pending !== attempt) return false
        pending = null
        attempt.release()
        return true
    }
    fun complete(
        attempt: Attempt?, check: EditorCheck, current: Boolean, eligible: Boolean, now: Long,
        release: () -> Unit = {},
    ): Action {
        if (!current || attempt !== pending) return Action.IGNORE
        if (attempt != null && (!eligible || now - attempt.begun !in 0L until LIMIT_MS || check != EditorCheck.VERIFIED)) {
            expire(attempt)
            return Action.CLOSE
        }
        pending = null
        if (check == EditorCheck.VERIFIED) return Action.DISPLAY
        if (!eligible || !check.temporary) return Action.CLOSE
        pending = Attempt(now, release)
        return Action.COVER
    }
}

internal class EditorForeground {
    @Volatile var current: Any? = null
        private set
    fun resume() { current = Any() }
    fun pause() { current = null }
}

internal class EditorOperations {
    @Volatile var current = 0L
        private set
    fun begin(): Long = ++current
    fun applyIfCurrent(epoch: Long, update: () -> Unit) {
        if (epoch == current) update()
    }
}

internal class EditorStartOffer(
    private val owner: Any, val revision: LocalEditorService.StartRevision, private val directory: String,
    private val epoch: Long, private val expires: Long, private val visible: Any,
) {
    private val consumed = java.util.concurrent.atomic.AtomicBoolean()

    fun matches(
        service: Any, confirmed: LocalEditorService.StartRevision?, path: String, currentEpoch: Long,
        now: Long, foreground: Any?,
    ) = owner === service && revision == confirmed && directory == path && epoch == currentEpoch &&
        now < expires && foreground === visible

    fun <T> once(
        service: Any, confirmed: LocalEditorService.StartRevision?, path: String, currentEpoch: Long,
        now: Long, foreground: Any?, issue: () -> T,
    ): T? {
        if (!consumed.compareAndSet(false, true) ||
            !matches(service, confirmed, path, currentEpoch, now, foreground)) return null
        return issue()
    }
}

/** Pure-JVM redacted telemetry formatter. Emits only enums, booleans, ints, durations, and safe class names. */
internal object EditorTelemetry {
    const val LOG_TAG = "OrchestellaEditor"
    private val safeEnumPattern = Regex("[a-z][a-z0-9_-]{0,31}")
    private val safeClassPattern = Regex("[A-Za-z][A-Za-z0-9_\$]{0,47}")
    private val longHexPattern = Regex("[0-9a-f]{16,}")

    const val FAIL_CLOSED = 1 shl 0
    const val FAIL_STOPPING = 1 shl 1
    const val FAIL_NOT_FOREGROUND = 1 shl 2
    const val FAIL_COOKIES_NOT_READY = 1 shl 3
    const val FAIL_OWNER = 1 shl 4
    const val FAIL_EPOCH = 1 shl 5
    const val FAIL_POLICY = 1 shl 6
    const val FAIL_WEB = 1 shl 7
    const val FAIL_VISIBILITY = 1 shl 8

    enum class CloseReason {
        HEALTH_CHECK, RECHECK_EXPIRED, ON_PAUSE, ON_STOP, ON_NEW_INTENT,
        PAGE_FINISHED_DENIED, WEBVIEW_RENDER_GONE, WEBVIEW_UNAVAILABLE,
        CONNECT_FAIL, SIGN_OUT_TIMEOUT, USER_STOP, RETIRE,
        VISIBILITY_CHANGED, LOGIN_CHECK_FAILED,
    }

    enum class HttpStage { NONE, HEALTHZ, ROOT }

    enum class HttpFailure {
        NONE, OK, CONNECT_TIMEOUT, READ_TIMEOUT, CONNECT_REFUSED, EOF,
        HTTP_STATUS, BAD_JSON, BODY_LIMIT, OWNER_LOST, OTHER_IO, OTHER_ERROR,
    }

    data class HttpResult(
        val check: EditorCheck,
        val stage: HttpStage,
        val failure: HttpFailure,
        val statusCode: Int,
        val elapsedMs: Long,
        val errorClass: String = "none",
    )

    data class ProbeSummary(
        val accepted: Boolean,
        val kind: String,
        val state: String,
        val phase: String,
        val reason: String,
        val genPresent: Boolean,
        val genMatches: Boolean,
    )

    class FirstCloseRecorder {
        private val recorded = java.util.concurrent.atomic.AtomicBoolean(false)
        @Volatile var firstReason: CloseReason? = null
            private set

        fun record(
            reason: CloseReason,
            samePageFailMask: Int,
            recheckPending: Boolean,
            check: EditorCheck?,
            detail: String = "none",
        ): String? {
            if (!recorded.compareAndSet(false, true)) return null
            firstReason = reason
            return formatFirstClose(reason, samePageFailMask, recheckPending, check, detail)
        }
    }

    fun samePageMask(
        closed: Boolean,
        stopping: Boolean,
        foreground: Boolean,
        cookiesReady: Boolean,
        ownerMatch: Boolean,
        epochMatch: Boolean,
        policyMatch: Boolean,
        webMatch: Boolean,
        visibilityMatch: Boolean,
    ): Int {
        var mask = 0
        if (closed) mask = mask or FAIL_CLOSED
        if (stopping) mask = mask or FAIL_STOPPING
        if (!foreground) mask = mask or FAIL_NOT_FOREGROUND
        if (!cookiesReady) mask = mask or FAIL_COOKIES_NOT_READY
        if (!ownerMatch) mask = mask or FAIL_OWNER
        if (!epochMatch) mask = mask or FAIL_EPOCH
        if (!policyMatch) mask = mask or FAIL_POLICY
        if (!webMatch) mask = mask or FAIL_WEB
        if (!visibilityMatch) mask = mask or FAIL_VISIBILITY
        return mask
    }

    fun safeEnum(raw: String?): String {
        if (raw.isNullOrEmpty()) return "none"
        val normalized = raw.lowercase(java.util.Locale.ROOT)
        if (normalized.matches(longHexPattern)) return "redacted"
        return if (normalized.matches(safeEnumPattern)) normalized else "other"
    }

    fun safeClassName(error: Throwable?): String {
        val simple = error?.javaClass?.simpleName ?: return "none"
        return safeClassToken(simple)
    }

    private fun safeClassToken(simple: String): String {
        if (simple == "none") return "none"
        if (simple.lowercase(java.util.Locale.ROOT).matches(longHexPattern)) return "redacted"
        return if (simple.matches(safeClassPattern)) simple else "Throwable"
    }

    fun classifyHttpException(error: Throwable, connected: Boolean): HttpFailure = when (error) {
        is java.net.SocketTimeoutException ->
            if (connected) HttpFailure.READ_TIMEOUT else HttpFailure.CONNECT_TIMEOUT
        is java.net.ConnectException -> HttpFailure.CONNECT_REFUSED
        is java.io.EOFException -> HttpFailure.EOF
        is java.io.IOException -> HttpFailure.OTHER_IO
        else -> if (error.javaClass.simpleName == "JSONException") HttpFailure.BAD_JSON else HttpFailure.OTHER_ERROR
    }

    fun probeSummary(
        accepted: Boolean,
        kind: String?,
        state: String?,
        phase: String?,
        reason: String?,
        genPresent: Boolean,
        genMatches: Boolean,
    ) = ProbeSummary(
        accepted = accepted,
        kind = safeEnum(kind),
        state = safeEnum(state),
        phase = safeEnum(phase),
        reason = safeEnum(reason),
        genPresent = genPresent,
        genMatches = genMatches,
    )

    fun handleRenderProcessGone(
        didCrash: Boolean,
        priorityAtExit: Int,
        log: (String) -> Unit,
        onClose: (String) -> Unit,
    ): Boolean {
        log(formatRenderGone(didCrash, priorityAtExit))
        onClose("WebView 渲染进程已退出。请重新检查连接。")
        return true
    }

    fun formatFirstClose(
        reason: CloseReason,
        samePageFailMask: Int,
        recheckPending: Boolean,
        check: EditorCheck?,
        detail: String = "none",
    ) = "event=first_close reason=${safeEnum(reason.name)} fail_mask=$samePageFailMask " +
        "recheck_pending=$recheckPending check=${check?.let { safeEnum(it.name) } ?: "none"} " +
        "detail=${safeEnum(detail)}"

    fun formatCheck(
        result: EditorCheck,
        probe: EditorCheck?,
        http: HttpResult?,
        elapsedMs: Long,
        hasForward: Boolean,
        sameForward: Boolean,
        leaseActive: Boolean,
        resuming: Boolean,
        recheckPending: Boolean,
        samePageFailMask: Int,
        stage: String = "none",
        errorClass: String = "none",
    ) = "event=health_check check=${safeEnum(result.name)} " +
        "probe=${probe?.let { safeEnum(it.name) } ?: "none"} " +
        "http_stage=${http?.let { safeEnum(it.stage.name) } ?: "none"} " +
        "http_fail=${http?.let { safeEnum(it.failure.name) } ?: "none"} " +
        "http_status=${http?.statusCode ?: -1} " +
        "elapsed_ms=${elapsedMs.coerceAtLeast(0L)} " +
        "has_forward=$hasForward same_forward=$sameForward lease_active=$leaseActive " +
        "resuming=$resuming recheck_pending=$recheckPending fail_mask=$samePageFailMask " +
        "stage=${safeEnum(stage)} error=${safeClassToken(errorClass)}"

    fun formatProbe(summary: ProbeSummary) =
        "event=probe accepted=${summary.accepted} kind=${safeEnum(summary.kind)} " +
            "state=${safeEnum(summary.state)} phase=${safeEnum(summary.phase)} " +
            "reason=${safeEnum(summary.reason)} gen_present=${summary.genPresent} " +
            "gen_matches=${summary.genMatches}"

    fun formatRenderGone(didCrash: Boolean, priorityAtExit: Int) =
        "event=webview_render_gone did_crash=$didCrash priority=$priorityAtExit"

    fun formatBindingError(stage: String, error: Throwable) =
        "event=binding_error stage=${safeEnum(stage)} error=${safeClassName(error)}"

    fun formatConnectError(error: Throwable, hasForward: Boolean, leaseActive: Boolean) =
        "event=connect_error error=${safeClassName(error)} has_forward=$hasForward lease_active=$leaseActive"
}
