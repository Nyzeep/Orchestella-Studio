package io.github.nyzeep.orchestella

import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.BooleanSupplier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One self-tested helper, one foreground prompt and at most one temporary phone listener. */
internal suspend fun withWebLabAccess(
    current: () -> Boolean,
    waitForExit: () -> Unit,
    disconnect: () -> Unit,
    request: suspend () -> Boolean,
    preview: suspend CoroutineScope.(BooleanSupplier) -> Unit,
): Boolean = coroutineScope {
    val retired = AtomicBoolean()
    fun revoke() {
        if (retired.compareAndSet(false, true)) disconnect()
    }
    val live = BooleanSupplier {
        // Losing this launch or transport permanently retires this particular offer.
        if (!retired.get() && (!isActive || !current())) revoke()
        !retired.get()
    }

    // CLOSE from the PTY mux withdraws even an unanswered prompt. Revoke on the
    // worker so a blocked first HTTP read cannot keep a phone socket alive.
    val watcher = launch(Dispatchers.IO) {
        try {
            runInterruptible { waitForExit() }
            throw ProjectProblem("预览终端已断开，请重新启动预览。")
        } finally {
            revoke()
        }
    }
    try {
        if (!live.asBoolean) throw ProjectProblem("预览服务已变化，请重新启动。")
        // Leave a margin inside the helper's 25-second idle timeout.
        if (withTimeoutOrNull(20_000L) { request() } != true) return@coroutineScope false
        if (!live.asBoolean) throw ProjectProblem("本次预览授权已失效，请重新启动。")
        preview(live)
        true
    } finally {
        watcher.cancel()
        withContext(NonCancellable + Dispatchers.IO) { revoke() }
    }
}
