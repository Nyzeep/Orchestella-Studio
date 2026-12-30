package io.github.nyzeep.orchestella

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.BooleanSupplier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Run on the UI thread. A partly covered activity can pause without ever stopping. */
internal suspend fun Lifecycle.withForegroundPreview(preview: suspend () -> Unit) = coroutineScope {
    if (currentState != Lifecycle.State.RESUMED) return@coroutineScope
    val observer = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_PAUSE) cancel()
    }
    addObserver(observer)
    try {
        preview()
    } finally {
        removeObserver(observer)
    }
}

/** A cancelled HTTP read may fail with a socket error when the listener is withdrawn. */
internal suspend fun monitorWebLabRead(read: () -> Unit) {
    try {
        runInterruptible { read() }
    } catch (failure: IOException) {
        currentCoroutineContext().ensureActive()
        throw failure
    }
}

/** One self-tested helper, one foreground prompt and at most one temporary phone listener. */
internal suspend fun withWebLabAccess(
    current: () -> Boolean,
    waitForExit: () -> Unit,
    disconnect: () -> Unit,
    request: suspend () -> Boolean,
    checkProject: () -> Unit = {},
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
    suspend fun checkOffer() = runInterruptible(Dispatchers.IO) {
        if (!live.asBoolean) throw ProjectProblem("本次预览授权已失效，请重新启动。")
        checkProject()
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
        checkOffer()
        // One prompt, bounded by the helper's 25-second idle timeout. Only recheck
        // local ownership while it is visible. Never repeat the prompt or probe a port.
        val granted = withTimeoutOrNull(20_000L) {
            val prompt = async { request() }
            while (withTimeoutOrNull(1_000L) { prompt.join() } == null) checkOffer()
            prompt.await()
        }
        if (granted != true) return@coroutineScope false
        checkOffer()
        preview(live)
        true
    } finally {
        watcher.cancel()
        withContext(NonCancellable + Dispatchers.IO) { revoke() }
    }
}
