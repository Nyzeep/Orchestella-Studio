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
