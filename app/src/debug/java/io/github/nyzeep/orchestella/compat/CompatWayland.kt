package io.github.nyzeep.orchestella.compat

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.annotation.Keep
import androidx.annotation.WorkerThread
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.nyzeep.orchestella.flutterbridge.CompatLaunchPolicy
import io.github.nyzeep.orchestella.ui.design.tokens.OeFonts
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3BackButton
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Button
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3ButtonStyle
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

internal enum class WaylandMode(val command: String, val label: String) {
    LINUX_CLIENT("wlclient", "Linux 客户端"),
    HOST_SAMPLE("wlview", "宿主示例"),
}

internal data class WaylandCloseStats(
    val hadSession: Boolean,
    val reaped: Boolean,
    val sessionZeroed: Boolean,
    val drained: Boolean,
    val exitCode: Int?,
    val frameCount: Int,
    val forcedKill: Boolean = false,
    val exitedBeforeReap: Boolean = false,
    val protocolError: Boolean = false,
    val peerClosed: Boolean = false,
) {
    companion object {
        const val FLAG_HAD_SESSION = 1 shl 0
        const val FLAG_REAPED = 1 shl 1
        const val FLAG_SESSION_ZEROED = 1 shl 2
        const val FLAG_DRAINED = 1 shl 3
        const val FLAG_FORCED_KILL = 1 shl 4
        const val FLAG_EXITED_BEFORE_REAP = 1 shl 5
        const val FLAG_PROTOCOL_ERROR = 1 shl 6
        const val FLAG_PEER_CLOSED = 1 shl 7

        fun fromNative(raw: IntArray?): WaylandCloseStats {
            if (raw == null || raw.size < 3) {
                return WaylandCloseStats(
                    hadSession = false,
                    reaped = false,
                    sessionZeroed = false,
                    drained = false,
                    exitCode = null,
                    frameCount = 0,
                )
            }
            val flags = raw[0]
            return WaylandCloseStats(
                hadSession = (flags and FLAG_HAD_SESSION) != 0,
                reaped = (flags and FLAG_REAPED) != 0,
                sessionZeroed = (flags and FLAG_SESSION_ZEROED) != 0,
                drained = (flags and FLAG_DRAINED) != 0,
                exitCode = raw[1].takeIf { it >= 0 },
                frameCount = raw[2].coerceAtLeast(0),
                forcedKill = (flags and FLAG_FORCED_KILL) != 0,
                exitedBeforeReap = (flags and FLAG_EXITED_BEFORE_REAP) != 0,
                protocolError = (flags and FLAG_PROTOCOL_ERROR) != 0,
                peerClosed = (flags and FLAG_PEER_CLOSED) != 0,
            )
        }
    }
}

internal enum class WaylandCloseReason(
    val wire: String,
    val isFailure: Boolean,
    val isUserAction: Boolean = false,
) {
    USER_BACK("user_back", isFailure = false, isUserAction = true),
    USER_ESC("user_esc", isFailure = false, isUserAction = true),
    USER_KEY_Q("user_key_q", isFailure = false, isUserAction = true),
    MODE_SWITCHED("mode_switched", isFailure = false, isUserAction = false),
    CLIENT_START_FAILED("client_start_failed", isFailure = true),
    START_FAILED_FALLBACK("start_failed_fallback", isFailure = true),
    PROTOCOL_ERROR("protocol_error", isFailure = true),
    CLIENT_UNEXPECTED_EXIT("client_unexpected_exit", isFailure = true),
    CLIENT_STATUS_MISSING("client_status_missing", isFailure = true),
    NO_FRAME("no_frame", isFailure = true),
    REAP_TIMEOUT("reap_timeout", isFailure = true),
    HOST_RENDER_FAILED("host_render_failed", isFailure = true),
    CANCELLED_OR_DISPOSED("cancelled_or_disposed", isFailure = false);

    companion object {
        fun fromWire(value: String): WaylandCloseReason =
            entries.firstOrNull { it.wire == value } ?: CANCELLED_OR_DISPOSED
    }
}

internal data class WaylandCloseReceipt(
    val requestedMode: WaylandMode,
    val actualMode: WaylandMode,
    val frameCount: Int,
    val closeReason: WaylandCloseReason,
    val firstError: WaylandCloseReason? = closeReason.takeIf { it.isFailure },
    val userTrigger: WaylandCloseReason? = closeReason.takeIf { it.isUserAction },
    val clientStartFailed: Boolean = closeReason == WaylandCloseReason.CLIENT_START_FAILED ||
        closeReason == WaylandCloseReason.START_FAILED_FALLBACK ||
        firstError == WaylandCloseReason.CLIENT_START_FAILED,
    val clientReaped: Boolean? = null,
    val clientExitCode: Int? = null,
    val clientForcedKill: Boolean = false,
    val clientDrained: Boolean? = null,
    val sessionZeroed: Boolean = true,
    val generation: Long = 0L,
    val clientGeneration: Long = 0L,
    val clientExitedEarly: Boolean = false,
) {
    val exitReason: String get() = closeReason.wire
    val presented: Boolean get() = frameCount > 0
    val redrew: Boolean get() = frameCount >= 2
    val fallbackFromClientFailure: Boolean
        get() = requestedMode == WaylandMode.LINUX_CLIENT &&
            actualMode == WaylandMode.HOST_SAMPLE &&
            (clientStartFailed || firstError?.isFailure == true)
    val wlClientRedrew: Boolean
        get() = actualMode == WaylandMode.LINUX_CLIENT && redrew && !hasFunctionalFailure
    val hasClientNonZeroExit: Boolean
        get() = clientExitCode != null && clientExitCode != 0
    val hasReapOrCleanupFailure: Boolean
        get() = !sessionZeroed ||
            clientForcedKill ||
            clientDrained == false ||
            clientReaped == false
    val hasFunctionalFailure: Boolean
        get() = clientStartFailed ||
            firstError?.isFailure == true ||
            closeReason.isFailure ||
            clientExitedEarly ||
            (actualMode == WaylandMode.LINUX_CLIENT && (clientExitCode == null || clientReaped != true)) ||
            hasClientNonZeroExit ||
            hasReapOrCleanupFailure

    val terminalExitCode: Int
        get() = when {
            hasFunctionalFailure -> 1
            !presented -> 1
            else -> 0
        }

    fun formatTerminalLine(): String {
        val reapedText = clientReaped?.toString() ?: "none"
        val sessionText = if (sessionZeroed) "0" else "active"
        val firstErrorSuffix = firstError?.let { " · first_error=${it.wire}" }.orEmpty()
        val triggerSuffix = userTrigger?.takeIf { it != closeReason }
            ?.let { " · trigger=${it.wire}" }.orEmpty()
        val forcedKillSuffix = if (clientForcedKill) " · forced_kill=true" else ""
        val exitCodeSuffix = clientExitCode?.let { " · child_exit=$it" }.orEmpty()
        val genSuffix = if (generation > 0L) " · gen=$generation" else ""
        val childSuffix = if (clientGeneration > 0L) " · child_gen=$clientGeneration" else ""
        val drainSuffix = clientDrained?.let { " · drained=$it" }.orEmpty()
        val earlySuffix = if (clientExitedEarly) " · early_exit=true" else ""
        val commonFields = "frames=$frameCount · reason=${closeReason.wire}$firstErrorSuffix" +
            "$triggerSuffix · reaped=$reapedText$forcedKillSuffix · session=$sessionText" +
            "$exitCodeSuffix$earlySuffix$drainSuffix$genSuffix$childSuffix · rc=$terminalExitCode"
        return when {
            fallbackFromClientFailure -> {
                val sampleStatus = when {
                    redrew -> "宿主示例已重绘"
                    presented -> "宿主示例仅首帧"
                    else -> "宿主示例未呈现"
                }
                val failureLead = if (clientStartFailed) {
                    "请求 wlclient 启动失败"
                } else {
                    "请求 wlclient 异常 (${(firstError ?: closeReason).wire})"
                }
                "Wayland · $failureLead，实际模式为宿主示例 (wlview) · wl_shm · 480 × 300 · " +
                    "$sampleStatus · wlclient_redrew=false · $commonFields"
            }
            requestedMode != actualMode -> {
                val modeName = if (actualMode == WaylandMode.LINUX_CLIENT) {
                    "独立 Linux 进程 (wlclient)"
                } else {
                    "宿主内私有示例 (wlview)"
                }
                val status = formatModeStatus(isFailure = hasFunctionalFailure)
                "Wayland · 已从 ${requestedMode.command} 切至 $modeName · wl_shm · 480 × 300 · " +
                    "$status · $commonFields"
            }
            actualMode == WaylandMode.LINUX_CLIENT -> {
                val status = formatModeStatus(isFailure = hasFunctionalFailure)
                "Wayland · 独立 Linux 进程 (wlclient) · wl_shm · 480 × 300 · $status · $commonFields"
            }
            else -> {
                val status = formatModeStatus(isFailure = hasFunctionalFailure)
                "Wayland · 宿主内私有示例 (wlview) · wl_shm · 480 × 300 · $status · $commonFields"
            }
        }
    }

    private fun formatModeStatus(isFailure: Boolean): String {
        val primary = firstError ?: closeReason
        if (isFailure) {
            return when (primary) {
                WaylandCloseReason.CLIENT_START_FAILED,
                WaylandCloseReason.START_FAILED_FALLBACK -> "启动失败（未重绘）"
                WaylandCloseReason.PROTOCOL_ERROR ->
                    if (presented) "协议异常（已呈 $frameCount 帧）" else "协议异常（未呈现）"
                WaylandCloseReason.CLIENT_UNEXPECTED_EXIT ->
                    if (presented) "子进程异常退出（已呈 $frameCount 帧）" else "子进程异常退出（未呈现）"
                WaylandCloseReason.CLIENT_STATUS_MISSING -> "未取得子进程退出状态"
                WaylandCloseReason.NO_FRAME -> "未呈现首帧"
                WaylandCloseReason.REAP_TIMEOUT ->
                    if (presented) "回收超时或未排空（已呈 $frameCount 帧）" else "回收超时或未排空（未呈现）"
                WaylandCloseReason.HOST_RENDER_FAILED ->
                    if (presented) "宿主渲染异常（已呈 $frameCount 帧）" else "宿主渲染异常（未呈现）"
                else -> when {
                    hasClientNonZeroExit -> "子进程异常退出（child_exit=$clientExitCode）"
                    hasReapOrCleanupFailure -> "回收异常（未完全清理）"
                    else -> "异常退出"
                }
            }
        }
        return when {
            redrew -> "已重绘"
            presented -> "仅首帧（未重绘）"
            else -> "未呈现"
        }
    }
}

/**
 * Pure generation-scoped error latch and receipt resolver.
 * Preserves the first failure in the active generation (and across a fallback
 * from failed wlclient to wlview) so subsequent Back/Esc or clean reaping can
 * never mask functional failure as exitCode 0.
 */
internal class WaylandCloseTracker(val requestedMode: WaylandMode) {
    var currentMode: WaylandMode = requestedMode
        private set
    var generation: Long = 0L
        private set
    var firstError: WaylandCloseReason? = null
        private set
    var clientStartFailed: Boolean = false
        private set
    var fallbackClientError: WaylandCloseReason? = null
        private set
    var lastClientStats: WaylandCloseStats? = null
        private set
    var clientGeneration: Long = 0L
        private set

    fun restoreSavedFailure(startFailed: Boolean, savedFirstErrorWire: String?) {
        if (startFailed) clientStartFailed = true
        val parsed = savedFirstErrorWire?.let(WaylandCloseReason::fromWire)?.takeIf { it.isFailure }
        if (parsed != null && firstError == null) {
            firstError = parsed
        }
        if (requestedMode == WaylandMode.LINUX_CLIENT && (clientStartFailed || firstError != null)) {
            fallbackClientError = firstError ?: WaylandCloseReason.CLIENT_START_FAILED
        }
    }

    fun beginGeneration(mode: WaylandMode, generation: Long) {
        val switchingToHostAfterClientFailure =
            requestedMode == WaylandMode.LINUX_CLIENT &&
                mode == WaylandMode.HOST_SAMPLE &&
                (clientStartFailed || firstError?.isFailure == true || fallbackClientError != null)
        if (switchingToHostAfterClientFailure && fallbackClientError == null) {
            fallbackClientError = firstError ?: if (clientStartFailed) {
                WaylandCloseReason.CLIENT_START_FAILED
            } else {
                null
            }
        }
        currentMode = mode
        this.generation = generation
        if (mode == WaylandMode.LINUX_CLIENT) {
            // Explicit retry / fresh LINUX_CLIENT generation resets per-generation error state.
            firstError = null
            clientStartFailed = false
            fallbackClientError = null
            lastClientStats = null
            clientGeneration = generation
        } else if (switchingToHostAfterClientFailure) {
            firstError = fallbackClientError
        }
    }

    fun recordError(error: WaylandCloseReason) {
        if (!error.isFailure) return
        if (error == WaylandCloseReason.CLIENT_START_FAILED || error == WaylandCloseReason.START_FAILED_FALLBACK) {
            clientStartFailed = true
        }
        val latched = if (error == WaylandCloseReason.START_FAILED_FALLBACK) {
            WaylandCloseReason.CLIENT_START_FAILED
        } else {
            error
        }
        if (firstError == null) {
            firstError = latched
        }
    }

    fun recordClientClose(
        stats: WaylandCloseStats?,
        timedOut: Boolean,
        owner: Long = clientGeneration,
    ) {
        // A delayed finally from A may arrive after retry B has switched to the host.
        if (owner != clientGeneration) return
        if (stats != null && (stats.hadSession || lastClientStats == null)) {
            lastClientStats = stats
        }
        if (stats?.hadSession == true) {
            when {
                stats.protocolError -> recordError(WaylandCloseReason.PROTOCOL_ERROR)
                stats.peerClosed || stats.exitedBeforeReap -> recordError(WaylandCloseReason.CLIENT_UNEXPECTED_EXIT)
                !stats.reaped || stats.forcedKill -> recordError(WaylandCloseReason.REAP_TIMEOUT)
                stats.exitCode == null -> recordError(WaylandCloseReason.CLIENT_STATUS_MISSING)
                stats.exitCode != 0 -> recordError(WaylandCloseReason.CLIENT_UNEXPECTED_EXIT)
                !stats.drained -> recordError(WaylandCloseReason.REAP_TIMEOUT)
            }
        }
        if (timedOut) recordError(WaylandCloseReason.REAP_TIMEOUT)
    }

    fun resolveReceipt(
        frameCount: Int,
        trigger: WaylandCloseReason,
        closeStats: WaylandCloseStats?,
        sessionZeroed: Boolean,
        timedOut: Boolean = false,
    ): WaylandCloseReceipt {
        if (trigger.isFailure) recordError(trigger)
        recordClientClose(closeStats, timedOut = timedOut)
        if (!sessionZeroed) {
            recordError(WaylandCloseReason.REAP_TIMEOUT)
        }
        val effectiveStats = lastClientStats
        val hadClientSession = effectiveStats?.hadSession == true
        if (!hadClientSession && (requestedMode == WaylandMode.LINUX_CLIENT || clientGeneration > 0L)) {
            recordError(WaylandCloseReason.CLIENT_STATUS_MISSING)
        }
        if (frameCount == 0) recordError(WaylandCloseReason.NO_FRAME)
        val effectiveFirstError = firstError ?: fallbackClientError
        val isFallbackAfterStartFail =
            requestedMode == WaylandMode.LINUX_CLIENT &&
                currentMode == WaylandMode.HOST_SAMPLE &&
                clientStartFailed &&
                (effectiveFirstError == null || effectiveFirstError == WaylandCloseReason.CLIENT_START_FAILED)
        val resolvedReason = when {
            isFallbackAfterStartFail -> WaylandCloseReason.START_FAILED_FALLBACK
            effectiveFirstError != null -> effectiveFirstError
            requestedMode != currentMode -> WaylandCloseReason.MODE_SWITCHED
            else -> trigger
        }
        val effectiveUserTrigger = trigger.takeIf { it.isUserAction }
        return WaylandCloseReceipt(
            requestedMode = requestedMode,
            actualMode = currentMode,
            frameCount = frameCount,
            closeReason = resolvedReason,
            firstError = effectiveFirstError,
            userTrigger = effectiveUserTrigger,
            clientStartFailed = clientStartFailed,
            clientReaped = if (hadClientSession) effectiveStats.reaped else null,
            clientExitCode = if (hadClientSession) effectiveStats.exitCode else null,
            clientForcedKill = if (hadClientSession) effectiveStats.forcedKill else false,
            clientDrained = if (hadClientSession) effectiveStats.drained else null,
            sessionZeroed = sessionZeroed,
            generation = generation,
            clientGeneration = clientGeneration,
            clientExitedEarly = hadClientSession && (effectiveStats.exitedBeforeReap || effectiveStats.peerClosed),
        )
    }
}

internal interface WaylandClientHandle {
    @WorkerThread fun step(timeoutMs: Int = 16): Int
    @WorkerThread fun movePointer(x: Int, y: Int): Boolean
    @WorkerThread fun buttonPointer(x: Int, y: Int, down: Boolean): Boolean
    @WorkerThread fun sendKey(evdevCode: Int, down: Boolean): Boolean
    @WorkerThread fun closeWithStats(): WaylandCloseStats
}

/**
 * Explicit, idempotent, generation-scoped owner for a single Wayland client handle.
 * Closes any handle returned after cancellation so withContext cancellation can never
 * leak a native child process.
 */
internal class WaylandSessionOwner<H : WaylandClientHandle>(
    val generation: Long = 0L,
    private val onInvalidate: (Long) -> WaylandCloseStats? = { null },
) {
    private enum class State { IDLE, STARTING, RUNNING, CLOSING, CLOSED }

    private val lock = Any()
    private var state = State.IDLE
    private var cancelRequested = false
    private var active: H? = null
    private var closeLatch: CountDownLatch? = null
    private var startLatch: CountDownLatch? = null
    private var lastCloseStats: WaylandCloseStats? = null

    fun current(): H? = synchronized(lock) { if (state == State.RUNNING) active else null }

    fun lastStats(): WaylandCloseStats? = synchronized(lock) { lastCloseStats }

    @WorkerThread
    fun start(starter: () -> H?): H? {
        val localStartLatch = CountDownLatch(1)
        synchronized(lock) {
            if (state != State.IDLE || cancelRequested) return null
            state = State.STARTING
            startLatch = localStartLatch
        }
        val handle = try {
            starter()
        } catch (t: Throwable) {
            synchronized(lock) {
                state = State.CLOSED
                startLatch = null
                localStartLatch.countDown()
            }
            throw t
        }
        val closeAfterReturn: H
        synchronized(lock) {
            if (handle == null) {
                state = State.CLOSED
                startLatch = null
                localStartLatch.countDown()
                return null
            }
            if (cancelRequested || state != State.STARTING) {
                state = State.CLOSING
                closeLatch = CountDownLatch(1)
                closeAfterReturn = handle
            } else {
                active = handle
                state = State.RUNNING
                startLatch = null
                localStartLatch.countDown()
                return handle
            }
        }
        try {
            runCloseAndFinish(closeAfterReturn)
        } finally {
            synchronized(lock) {
                startLatch = null
                localStartLatch.countDown()
            }
        }
        return null
    }

    @WorkerThread
    fun close(expectedHandle: H? = null): WaylandCloseStats? {
        val toClose: H?
        var shouldInvalidate = false
        synchronized(lock) {
            if (expectedHandle != null && active !== expectedHandle && state == State.RUNNING) {
                return null
            }
            cancelRequested = true
            shouldInvalidate = generation > 0L
            when (state) {
                State.IDLE -> {
                    state = State.CLOSED
                    toClose = null
                }
                State.STARTING -> toClose = null
                State.CLOSED -> return lastCloseStats
                State.CLOSING -> return null
                State.RUNNING -> {
                    val h = active
                    active = null
                    if (h == null) {
                        state = State.CLOSED
                        toClose = null
                    } else {
                        state = State.CLOSING
                        closeLatch = CountDownLatch(1)
                        toClose = h
                    }
                }
            }
        }
        if (toClose != null) return runCloseAndFinish(toClose)
        if (shouldInvalidate) {
            val inv = safeInvalidate()
            if (inv != null) {
                synchronized(lock) {
                    if (inv.hadSession || lastCloseStats == null) lastCloseStats = inv
                }
            }
        }
        return synchronized(lock) { lastCloseStats }
    }

    @WorkerThread
    fun closeAwait(timeoutMs: Long = 1500): WaylandCloseStats? =
        closeAwaitResult(timeoutMs).first

    @WorkerThread
    fun closeAwaitResult(timeoutMs: Long = 1500): Pair<WaylandCloseStats?, Boolean> {
        val toClose: H?
        val waitStart: CountDownLatch?
        val waitClose: CountDownLatch?
        var shouldInvalidate = false
        synchronized(lock) {
            cancelRequested = true
            // A concurrent closer must wait for the token owner. Invalidating
            // here could steal the native receipt before closeWithStats runs.
            shouldInvalidate = generation > 0L && state != State.CLOSED && state != State.CLOSING
            when (state) {
                State.IDLE -> {
                    state = State.CLOSED
                    toClose = null
                    waitStart = null
                    waitClose = null
                }
                State.CLOSED -> return lastCloseStats to false
                State.STARTING -> {
                    toClose = null
                    waitStart = startLatch
                    waitClose = null
                }
                State.CLOSING -> {
                    toClose = null
                    waitStart = null
                    waitClose = closeLatch
                }
                State.RUNNING -> {
                    val h = active
                    active = null
                    if (h == null) {
                        state = State.CLOSED
                        toClose = null
                    } else {
                        state = State.CLOSING
                        closeLatch = CountDownLatch(1)
                        toClose = h
                    }
                    waitStart = null
                    waitClose = null
                }
            }
        }
        if (toClose != null) {
            val stats = runCloseAndFinish(toClose)
            if (shouldInvalidate) safeInvalidate()
            return stats to false
        }
        if (shouldInvalidate) {
            val inv = safeInvalidate()
            if (inv != null) {
                synchronized(lock) {
                    if (inv.hadSession || lastCloseStats == null) lastCloseStats = inv
                }
            }
        }
        var timedOut = false
        if (waitStart != null) {
            if (!waitStart.await(timeoutMs, TimeUnit.MILLISECONDS)) timedOut = true
        } else if (waitClose != null) {
            if (!waitClose.await(timeoutMs, TimeUnit.MILLISECONDS)) timedOut = true
        }
        return synchronized(lock) { lastCloseStats } to timedOut
    }

    private fun safeInvalidate(): WaylandCloseStats? = try {
        onInvalidate(generation)
    } catch (_: Throwable) {
        null
    }

    private fun runCloseAndFinish(handle: H): WaylandCloseStats {
        val stats = try {
            handle.closeWithStats()
        } catch (_: Throwable) {
            WaylandCloseStats(
                hadSession = true,
                reaped = false,
                sessionZeroed = false,
                drained = false,
                exitCode = null,
                frameCount = 0,
            )
        }
        synchronized(lock) {
            if (stats.hadSession || lastCloseStats == null) lastCloseStats = stats
            state = State.CLOSED
            closeLatch?.countDown()
        }
        return synchronized(lock) { lastCloseStats ?: stats }
    }
}

/**
 * Monotonic generation coordinator across retries, mode switches, rotations,
 * and rapid exit/re-open races. Guarantees that a cancelled older launch A
 * returning after newer launch B has published can never evict B and always
 * closes only A's own resources.
 */
internal class WaylandSessionCoordinator<H : WaylandClientHandle>(
    private val nextGeneration: () -> Long,
    private val onInvalidate: (Long) -> WaylandCloseStats? = { null },
) {
    private val lock = Any()
    private var latestGeneration: Long = 0L
    private var activeGeneration: Long = 0L
    private var activeHandle: H? = null
    private val owners = LinkedHashMap<Long, WaylandSessionOwner<H>>()
    private var latestClientGeneration = 0L

    fun latestGeneration(): Long = synchronized(lock) { latestGeneration }

    fun activeGeneration(): Long = synchronized(lock) { activeGeneration }

    fun isSuperseded(generation: Long): Boolean = synchronized(lock) {
        generation < latestGeneration
    }

    fun current(expectedGeneration: Long? = null): H? = synchronized(lock) {
        if (expectedGeneration == null || activeGeneration == expectedGeneration) activeHandle else null
    }

    fun allocateAttempt(mode: WaylandMode = WaylandMode.LINUX_CLIENT): Long {
        val gen = nextGeneration()
        require(gen > 0L) { "Wayland generation must be positive" }
        synchronized(lock) {
            if (gen > latestGeneration) latestGeneration = gen
            // A host example has no child of its own. Keep the preceding
            // client's receipt across a switch, never across a client retry.
            if (mode == WaylandMode.LINUX_CLIENT && gen > latestClientGeneration) {
                latestClientGeneration = gen
            }
            owners[gen] = WaylandSessionOwner(gen, onInvalidate)
            while (owners.size > 32) {
                val oldestKey = owners.keys.firstOrNull {
                    it != activeGeneration && it != latestClientGeneration && it < latestGeneration
                } ?: break
                owners.remove(oldestKey)
            }
        }
        return gen
    }

    @WorkerThread
    fun start(generation: Long, starter: (Long) -> H?): H? {
        val owner = synchronized(lock) {
            if (generation != latestGeneration || generation != latestClientGeneration) return null
            owners[generation] ?: return null
        }
        val started = owner.start {
            if (isSuperseded(generation)) return@start null
            starter(generation)
        } ?: return null

        var staleToClose: WaylandSessionOwner<H>? = null
        var olderOwnerToClose: WaylandSessionOwner<H>? = null
        synchronized(lock) {
            if (generation < latestGeneration || owner.current() !== started) {
                staleToClose = owner
            } else {
                if (activeHandle != null && activeGeneration < generation) {
                    olderOwnerToClose = owners[activeGeneration]
                }
                activeHandle = started
                activeGeneration = generation
            }
        }
        if (staleToClose != null) {
            // Stale late completion: close ONLY this stale handle, never touch activeHandle.
            staleToClose!!.closeAwait()
            return null
        }
        olderOwnerToClose?.closeAwait()
        return started
    }

    @WorkerThread
    fun closeGeneration(generation: Long, timeoutMs: Long = 1500): Pair<WaylandCloseStats?, Boolean> {
        val owner = synchronized(lock) {
            if (activeGeneration == generation) {
                activeHandle = null
                activeGeneration = 0L
            }
            owners[generation]
        }
        if (owner == null) {
            val inv = if (generation > 0L) safeInvalidate(generation) else null
            return inv to false
        }
        return owner.closeAwaitResult(timeoutMs)
    }

    @WorkerThread
    fun closeAll(timeoutMs: Long = 1500): Pair<WaylandCloseStats?, Boolean> {
        val snapshot: List<WaylandSessionOwner<H>>
        val targetGen: Long
        val receiptGen: Long
        synchronized(lock) {
            targetGen = latestGeneration
            receiptGen = latestClientGeneration
            activeHandle = null
            activeGeneration = 0L
            snapshot = owners.values.toList()
        }
        var anyTimedOut = false
        var clientStats: WaylandCloseStats? = null
        // Close the child first. An idle host generation must not invalidate
        // its predecessor before that child's native token returns exit data.
        for (owner in snapshot.sortedByDescending { it.generation == receiptGen }) {
            val (stats, timedOut) = owner.closeAwaitResult(timeoutMs)
            if (timedOut) anyTimedOut = true
            if (owner.generation == receiptGen) clientStats = stats
        }
        if (targetGen > 0L) {
            val inv = safeInvalidate(targetGen)
            if (targetGen == receiptGen && inv?.hadSession == true) clientStats = inv
        }
        return clientStats to anyTimedOut
    }

    private fun safeInvalidate(generation: Long): WaylandCloseStats? = try {
        onInvalidate(generation)
    } catch (_: Throwable) {
        null
    }

}

internal sealed interface WaylandInputEvent {
    data class Move(val x: Int, val y: Int) : WaylandInputEvent
    data class Button(val x: Int, val y: Int, val down: Boolean) : WaylandInputEvent
    data class Key(val evdevCode: Int, val down: Boolean) : WaylandInputEvent
}

/**
 * Single-consumer ordered input queue. Coalesces consecutive Move events so drag
 * stays responsive while strictly preserving Button and Key ordering and never
 * blocking the UI thread or spawning a thread per event.
 */
internal class WaylandInputQueue(private val maxEvents: Int = 128) {
    private val lock = Any()
    private val queue = ArrayDeque<WaylandInputEvent>()
    private val signal = Channel<Unit>(Channel.CONFLATED)

    fun offer(event: WaylandInputEvent): Boolean {
        val added = synchronized(lock) {
            if (event is WaylandInputEvent.Move && queue.peekLast() is WaylandInputEvent.Move) {
                queue.removeLast()
                queue.addLast(event)
                true
            } else if (queue.size < maxEvents) {
                queue.addLast(event)
                true
            } else {
                false
            }
        }
        if (added) signal.trySend(Unit)
        return added
    }

    suspend fun drainLoop(dispatch: (WaylandInputEvent) -> Unit) {
        while (true) {
            val next = synchronized(lock) { queue.pollFirst() }
            if (next != null) {
                dispatch(next)
                continue
            }
            if (signal.receiveCatching().isClosed) break
        }
    }

    fun close() {
        signal.close()
    }
}

/**
 * Hosts two strictly distinct wl_shm modes:
 *  - wlclient: real persistent Linux musl user-space child process over AF_UNIX
 *    socketpair + sealed memfd pool + single-pass copy into double-buffered Bitmaps.
 *  - wlview: legacy in-process Android host sample retained for regression.
 * Neither provides generic Linux GPU / Vulkan acceleration.
 */
@Keep
internal object CompatWayland {
    const val WIDTH = 480
    const val HEIGHT = 300
    const val BTN_LEFT = 0x110

    @JvmStatic private external fun renderNative(x: Int, y: Int): IntArray?
    @JvmStatic private external fun startClientNative(loader: String, args: Array<String>, generation: Long): Long
    @JvmStatic private external fun stepClientNative(token: Long, bitmap: Bitmap, timeoutMs: Int): Int
    @JvmStatic private external fun pointerClientNative(token: Long, type: Int, x: Int, y: Int, button: Int, state: Int): Boolean
    @JvmStatic private external fun keyClientNative(token: Long, keycode: Int, state: Int): Boolean
    @JvmStatic private external fun closeClientNative(token: Long): IntArray?
    @JvmStatic private external fun invalidateGenerationNative(generation: Long): IntArray?
    @JvmStatic private external fun hasActiveSessionNative(): Boolean
    @JvmStatic private external fun activeGenerationNative(): Long

    @Volatile private var loaded = false
    private val generationCounter = AtomicLong(0L)
    private val cleanupExecutor = Executors.newCachedThreadPool { task ->
        Thread(task, "CompatWaylandCleanup").apply { isDaemon = true }
    }

    fun allocateGeneration(): Long = generationCounter.incrementAndGet()

    fun runCleanupAsync(task: () -> Unit) {
        cleanupExecutor.execute {
            try {
                task()
            } catch (_: Throwable) {
                // Best-effort background cleanup on dispose.
            }
        }
    }

    private fun ensureLoaded(): Boolean {
        if (loaded) return true
        return try {
            System.loadLibrary("orchestella_wlshm")
            loaded = true
            true
        } catch (_: LinkageError) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    @WorkerThread
    fun activeGeneration(): Long? {
        if (!ensureLoaded()) return null
        return try {
            activeGenerationNative()
        } catch (_: LinkageError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    @WorkerThread
    fun invalidateGeneration(generation: Long): WaylandCloseStats? {
        if (generation <= 0L || !loaded) return null
        return try {
            invalidateGenerationNative(generation)?.let(WaylandCloseStats::fromNative)
        } catch (_: LinkageError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    @WorkerThread
    @Synchronized
    fun render(x: Int, y: Int): Bitmap? {
        if (x !in 0 until WIDTH || y !in 0 until HEIGHT) return null
        if (!ensureLoaded()) return null
        return try {
            val pixels = renderNative(x, y)?.takeIf { it.size == WIDTH * HEIGHT } ?: return null
            Bitmap.createBitmap(pixels, WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        } catch (_: LinkageError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    class ClientSession(private val token: Long) : WaylandClientHandle, AutoCloseable {
        private val closed = AtomicBoolean(false)
        // Double buffer prevents HWUI/Compose RenderThread from reading a Bitmap
        // while the IO thread writes the next single-pass copy into it.
        private val buffers = arrayOf(
            Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888),
            Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888),
        )
        @Volatile private var frontIndex = 0
        @Volatile private var lastCloseStats: WaylandCloseStats? = null

        val bitmap: Bitmap get() = buffers[frontIndex]

        @WorkerThread
        override fun step(timeoutMs: Int): Int {
            val backIndex = 1 - frontIndex
            val rc = stepClientNative(token, buffers[backIndex], timeoutMs)
            if (rc > 0) frontIndex = backIndex
            return rc
        }

        @WorkerThread
        override fun movePointer(x: Int, y: Int): Boolean =
            pointerClientNative(token, 0, x.coerceIn(0, WIDTH - 1), y.coerceIn(0, HEIGHT - 1), 0, 0)

        @WorkerThread
        override fun buttonPointer(x: Int, y: Int, down: Boolean): Boolean =
            pointerClientNative(token, 1, x.coerceIn(0, WIDTH - 1), y.coerceIn(0, HEIGHT - 1), BTN_LEFT, if (down) 1 else 0)

        @WorkerThread
        override fun sendKey(evdevCode: Int, down: Boolean): Boolean =
            keyClientNative(token, evdevCode, if (down) 1 else 0)

        @WorkerThread
        override fun closeWithStats(): WaylandCloseStats {
            if (!closed.compareAndSet(false, true)) {
                return lastCloseStats ?: WaylandCloseStats(
                    hadSession = false,
                    reaped = true,
                    sessionZeroed = activeGeneration() == 0L,
                    drained = true,
                    exitCode = null,
                    frameCount = 0,
                )
            }
            val stats = WaylandCloseStats.fromNative(closeClientNative(token))
            lastCloseStats = stats
            return stats
        }

        override fun close() {
            closeWithStats()
        }
    }

    @WorkerThread
    fun startLinuxClient(
        directory: File,
        themeArgs: Array<String>,
        generation: Long = allocateGeneration(),
    ): ClientSession? {
        if (generation <= 0L || !ensureLoaded()) return null
        val install = try {
            CompatLinuxImages.inspectEntry(directory, "wlclient")
        } catch (_: IOException) {
            return null
        }
        val token = try {
            startClientNative(install.loader.absolutePath, themeArgs, generation)
        } catch (_: LinkageError) {
            0L
        } catch (_: SecurityException) {
            0L
        }
        if (token == 0L) return null
        return ClientSession(token)
    }
}

/** Format an ARGB color int as strict #RRGGBB for wlclient theme synchronization. */
internal fun waylandHexColor(argb: Int): String = String.format("#%06X", argb and 0xFFFFFF)

/** Map Compose keys to Linux evdev keycodes (linux/input-event-codes.h). */
internal fun waylandEvdevKey(key: Key): Int? = when (key) {
    Key.DirectionLeft -> 105
    Key.DirectionRight -> 106
    Key.DirectionUp -> 103
    Key.DirectionDown -> 108
    Key.W -> 17
    Key.A -> 30
    Key.S -> 31
    Key.D -> 32
    Key.Tab -> 15
    Key.Spacebar -> 57
    Key.R -> 19
    Key.Q -> 16
    Key.Escape -> 1
    else -> null
}

/** Dragging outside the image stays on the edge until release. */
internal fun waylandPoint(x: Float, y: Float, width: Int, height: Int): IntOffset? {
    if (width <= 0 || height <= 0 || !x.isFinite() || !y.isFinite()) return null
    return IntOffset(
        (x * CompatWayland.WIDTH / width).toInt().coerceIn(0, CompatWayland.WIDTH - 1),
        (y * CompatWayland.HEIGHT / height).toInt().coerceIn(0, CompatWayland.HEIGHT - 1),
    )
}

@Composable
internal fun WaylandPanel(
    initialMode: WaylandMode = WaylandMode.LINUX_CLIENT,
    onClose: (WaylandCloseReceipt) -> Unit,
) {
    val requestedMode = rememberSaveable(initialMode) { initialMode }
    var mode by rememberSaveable(initialMode) { mutableStateOf(initialMode) }
    var x by rememberSaveable { mutableIntStateOf(322) }
    var y by rememberSaveable { mutableIntStateOf(82) }
    var retry by remember { mutableIntStateOf(0) }
    var image by remember { mutableStateOf<Bitmap?>(null) }
    var frameRev by remember { mutableIntStateOf(0) }
    var frameCount by remember { mutableIntStateOf(0) }
    var shown by remember { mutableStateOf(IntOffset(240, 148)) }
    var failed by remember { mutableStateOf<String?>(null) }
    var savedStartFailed by rememberSaveable(initialMode) { mutableStateOf(false) }
    var savedFirstErrorWire by rememberSaveable(initialMode) { mutableStateOf<String?>(null) }
    var activeInputQueue by remember { mutableStateOf<WaylandInputQueue?>(null) }
    val tracker = remember(initialMode) {
        WaylandCloseTracker(requestedMode).apply {
            restoreSavedFailure(savedStartFailed, savedFirstErrorWire)
        }
    }
    val coordinator = remember(initialMode) {
        WaylandSessionCoordinator<CompatWayland.ClientSession>(
            nextGeneration = CompatWayland::allocateGeneration,
            onInvalidate = CompatWayland::invalidateGeneration,
        )
    }
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val closeOnce = remember(initialMode) { AtomicBoolean(false) }
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val store = remember(context) { ThemeStore(context) }
    val theme = remember(store) { store.resolve() }
    val bgHex = waylandHexColor(theme.terminalBackground)
    val surfaceHex = waylandHexColor(MaterialTheme.colorScheme.surfaceVariant.toArgb())
    val fgHex = waylandHexColor(MaterialTheme.colorScheme.onSurface.toArgb())
    val accentHex = waylandHexColor(MaterialTheme.colorScheme.primary.toArgb())
    val mutedHex = waylandHexColor(MaterialTheme.colorScheme.onSurfaceVariant.toArgb())

    fun syncSavedErrors() {
        savedStartFailed = tracker.clientStartFailed
        savedFirstErrorWire = (tracker.firstError ?: tracker.fallbackClientError)?.wire
    }

    fun closeWithReason(reason: WaylandCloseReason) {
        if (!closeOnce.compareAndSet(false, true)) return
        val currentFrames = frameCount
        scope.launch {
            val (closedStats, timedOut, activeGeneration) = withContext(NonCancellable + Dispatchers.IO) {
                val (stats, timeout) = coordinator.closeAll()
                Triple(stats, timeout, CompatWayland.activeGeneration())
            }
            val sessionZeroed = activeGeneration == 0L &&
                (closedStats?.takeIf { it.hadSession }?.sessionZeroed ?: true)
            val receipt = tracker.resolveReceipt(
                frameCount = currentFrames,
                trigger = reason,
                closeStats = closedStats,
                sessionZeroed = sessionZeroed,
                timedOut = timedOut,
            )
            syncSavedErrors()
            onClose(receipt)
        }
    }

    val currentClose by rememberUpdatedState(::closeWithReason)
    val currentInputQueue by rememberUpdatedState(activeInputQueue)
    val currentImage by rememberUpdatedState(image)
    BackHandler { currentClose(WaylandCloseReason.USER_BACK) }

    // Restore keyboard focus when returning from background while a frame is active.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && currentImage != null) {
                try {
                    focus.requestFocus()
                } catch (_: IllegalStateException) {
                    // FocusRequester not yet attached.
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Ensure session cleanup runs on a dedicated non-cancellable executor even if
    // Activity rotation tears down this composition and cancels rememberCoroutineScope.
    DisposableEffect(coordinator) {
        onDispose {
            CompatWayland.runCleanupAsync {
                coordinator.closeAll()
            }
        }
    }

    LaunchedEffect(mode, retry) {
        if (closeOnce.get()) return@LaunchedEffect
        val generation = coordinator.allocateAttempt(mode)
        tracker.beginGeneration(mode, generation)
        syncSavedErrors()
        failed = null
        image = null
        frameCount = 0
        activeInputQueue = null
        if (mode == WaylandMode.HOST_SAMPLE) {
            snapshotFlow { IntOffset(x, y) }.conflate().collect { point ->
                val next = withContext(Dispatchers.Default) { CompatWayland.render(point.x, point.y) }
                if (next == null) {
                    tracker.recordError(WaylandCloseReason.HOST_RENDER_FAILED)
                    syncSavedErrors()
                    failed = "未能完成宿主 Wayland 共享内存示例提交。"
                } else {
                    failed = null
                    shown = point
                    image = next
                    frameCount++
                    frameRev++
                }
                delay(32)
            }
        } else {
            val directory = CompatLaunchPolicy.shell(context)?.parentFile
            if (directory == null) {
                tracker.recordError(WaylandCloseReason.CLIENT_START_FAILED)
                syncSavedErrors()
                failed = "未找到受信任的随包运行目录。"
                return@LaunchedEffect
            }
            val inputQueue = WaylandInputQueue()
            var unexpectedExit = false
            var inputJob: kotlinx.coroutines.Job? = null
            try {
                val session = withContext(Dispatchers.IO) {
                    coordinator.start(generation) { gen ->
                        CompatWayland.startLinuxClient(
                            directory,
                            arrayOf(
                                "--bg", bgHex,
                                "--surface", surfaceHex,
                                "--fg", fgHex,
                                "--accent", accentHex,
                                "--muted", mutedHex,
                            ),
                            generation = gen,
                        )
                    }
                }
                if (session == null) {
                    if (isActive && !closeOnce.get() && !coordinator.isSuperseded(generation)) {
                        tracker.recordError(WaylandCloseReason.CLIENT_START_FAILED)
                        syncSavedErrors()
                        failed = "未能启动独立 Linux Wayland 客户端（需 memfd_create 与 seccomp 支持）。可切换宿主示例对照。"
                    }
                    return@LaunchedEffect
                }
                activeInputQueue = inputQueue
                inputJob = launch(Dispatchers.IO) {
                    inputQueue.drainLoop { event ->
                        val active = coordinator.current(generation) ?: return@drainLoop
                        when (event) {
                            is WaylandInputEvent.Move -> active.movePointer(event.x, event.y)
                            is WaylandInputEvent.Button -> active.buttonPointer(event.x, event.y, event.down)
                            is WaylandInputEvent.Key -> active.sendKey(event.evdevCode, event.down)
                        }
                    }
                }
                while (isActive) {
                    val rc = withContext(Dispatchers.IO) { session.step(16) }
                    if (rc > 0) {
                        image = session.bitmap
                        frameCount++
                        frameRev++
                    } else if (rc == -1) {
                        if (!closeOnce.get() && isActive && !coordinator.isSuperseded(generation)) {
                            unexpectedExit = true
                            tracker.recordError(WaylandCloseReason.CLIENT_UNEXPECTED_EXIT)
                            syncSavedErrors()
                        }
                        break
                    } else if (rc < -1) {
                        tracker.recordError(WaylandCloseReason.PROTOCOL_ERROR)
                        syncSavedErrors()
                        failed = "Wayland 客户端协议或共享内存校验异常。"
                        break
                    }
                }
            } finally {
                if (activeInputQueue === inputQueue) activeInputQueue = null
                inputQueue.close()
                inputJob?.cancel()
                val (stats, timedOut) = withContext(NonCancellable + Dispatchers.IO) {
                    coordinator.closeGeneration(generation)
                }
                if (tracker.clientGeneration == generation) {
                    tracker.recordClientClose(stats, timedOut = timedOut, owner = generation)
                    syncSavedErrors()
                }
            }
            if (unexpectedExit && !closeOnce.get() && !coordinator.isSuperseded(generation)) {
                currentClose(WaylandCloseReason.CLIENT_UNEXPECTED_EXIT)
            }
        }
    }

    val hasFrame = image != null
    LaunchedEffect(hasFrame, mode) {
        if (hasFrame) focus.requestFocus()
    }

    fun move(nextX: Int, nextY: Int) {
        x = nextX.coerceIn(0, CompatWayland.WIDTH - 1)
        y = nextY.coerceIn(0, CompatWayland.HEIGHT - 1)
    }

    fun sendLinuxKey(code: Int, down: Boolean) {
        if (code == 1 && down) {
            currentClose(WaylandCloseReason.USER_ESC)
            return
        }
        if (code == 16 && down) {
            currentClose(WaylandCloseReason.USER_KEY_Q)
            return
        }
        currentInputQueue?.offer(WaylandInputEvent.Key(code, down))
    }

    fun tapLinuxKey(code: Int) {
        sendLinuxKey(code, true)
        sendLinuxKey(code, false)
    }

    val frame = image
    val header: @Composable () -> Unit = {
        Row(Modifier.widthIn(max = 720.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Oe3BackButton(onBack = { currentClose(WaylandCloseReason.USER_BACK) }, contentDescription = "返回终端")
            Text(
                if (mode == WaylandMode.LINUX_CLIENT) "Wayland 客户端" else "Wayland 示例",
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge,
            )
            Oe3Button(
                if (mode == WaylandMode.LINUX_CLIENT) "宿主示例" else "Linux 进程",
                { mode = if (mode == WaylandMode.LINUX_CLIENT) WaylandMode.HOST_SAMPLE else WaylandMode.LINUX_CLIENT },
                style = Oe3ButtonStyle.Text,
            )
        }
    }
    val preview: @Composable (Modifier) -> Unit = { modifier ->
        if (frame != null) {
            val description = if (mode == WaylandMode.LINUX_CLIENT) {
                "独立 Linux musl 进程渲染的 Wayland 窗口，帧数 $frameCount，指针坐标 ${shown.x}, ${shown.y}"
            } else {
                "山间月色，月亮位于横坐标 ${shown.x}、纵坐标 ${shown.y}"
            }
            // Keep one stable node across all frames so focus, key repeats, and
            // cross-frame drags are never torn down when frameRev increments.
            Box(
                modifier = modifier
                    .aspectRatio(CompatWayland.WIDTH.toFloat() / CompatWayland.HEIGHT)
                    .clip(MaterialTheme.shapes.large)
                    .border(
                        if (focused) 2.dp else 1.dp,
                        if (focused) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                        MaterialTheme.shapes.large,
                    )
                    .semantics { contentDescription = description }
                    .focusRequester(focus)
                    .onFocusChanged { focused = it.isFocused }
                    .onPreviewKeyEvent { event ->
                        if (event.key == Key.Escape && event.type == KeyEventType.KeyDown) {
                            currentClose(WaylandCloseReason.USER_ESC)
                            return@onPreviewKeyEvent true
                        }
                        if (mode == WaylandMode.LINUX_CLIENT) {
                            val code = waylandEvdevKey(event.key) ?: return@onPreviewKeyEvent false
                            when (event.type) {
                                KeyEventType.KeyDown -> sendLinuxKey(code, true)
                                KeyEventType.KeyUp -> sendLinuxKey(code, false)
                                else -> return@onPreviewKeyEvent false
                            }
                            return@onPreviewKeyEvent true
                        }
                        val step = when (event.key) {
                            Key.DirectionLeft -> IntOffset(-8, 0)
                            Key.DirectionRight -> IntOffset(8, 0)
                            Key.DirectionUp -> IntOffset(0, -8)
                            Key.DirectionDown -> IntOffset(0, 8)
                            else -> return@onPreviewKeyEvent false
                        }
                        if (event.type == KeyEventType.KeyDown) move(x + step.x, y + step.y)
                        true
                    }
                    .focusable()
                    .pointerInput(mode) {
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            focus.requestFocus()
                            var lastPoint = waylandPoint(down.position.x, down.position.y, size.width, size.height)
                            lastPoint?.let { pt ->
                                shown = pt
                                if (mode == WaylandMode.LINUX_CLIENT) {
                                    currentInputQueue?.offer(WaylandInputEvent.Button(pt.x, pt.y, true))
                                } else {
                                    move(pt.x, pt.y)
                                }
                            }
                            down.consume()
                            var sentUp = false
                            while (true) {
                                val next = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                if (next.isConsumed) break
                                waylandPoint(next.position.x, next.position.y, size.width, size.height)?.let { pt ->
                                    lastPoint = pt
                                    shown = pt
                                    if (mode == WaylandMode.LINUX_CLIENT) {
                                        if (next.pressed) {
                                            currentInputQueue?.offer(WaylandInputEvent.Move(pt.x, pt.y))
                                        } else {
                                            sentUp = true
                                            currentInputQueue?.offer(WaylandInputEvent.Button(pt.x, pt.y, false))
                                        }
                                    } else {
                                        move(pt.x, pt.y)
                                    }
                                }
                                next.consume()
                                if (!next.pressed) break
                            }
                            if (mode == WaylandMode.LINUX_CLIENT && !sentUp && lastPoint != null) {
                                // Ensure release isn't lost if the gesture ends abruptly.
                                val pt = lastPoint!!
                                currentInputQueue?.offer(WaylandInputEvent.Button(pt.x, pt.y, false))
                            }
                        }
                    },
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    // Reading frameRev here invalidates only the draw phase.
                    @Suppress("UNUSED_VARIABLE")
                    val rev = frameRev
                    val bmp = image ?: return@Canvas
                    drawImage(
                        image = bmp.asImageBitmap(),
                        dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
                        filterQuality = FilterQuality.Low,
                    )
                }
            }
        }
    }
    val controls: @Composable () -> Unit = {
        val error = failed
        if (error != null) {
            Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            Oe3Button("重试", { retry++ }, style = Oe3ButtonStyle.Tonal)
        } else if (frame != null) {
            Text(
                if (mode == WaylandMode.LINUX_CLIENT) "拖动、方向键/WASD 移动，Tab 切卡，Space 网格，R 重置，Esc 返回。"
                else "轻触、拖动或用方向键移动月亮。",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                if (mode == WaylandMode.LINUX_CLIENT) {
                    "wl_shm · 独立 Linux musl 进程 · memfd 单拷贝\n480 × 300 · 帧 $frameCount · 指针 ${shown.x}, ${shown.y} · 非 GPU 加速 · gen=${tracker.generation}"
                } else {
                    "wl_shm · 宿主内私有示例（与 vkview 独立）\n480 × 300 · 帧 $frameCount · 坐标 ${shown.x}, ${shown.y} · gen=${tracker.generation}"
                },
                fontFamily = OeFonts.JetBrainsMono,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (mode == WaylandMode.LINUX_CLIENT) {
                WaylandClientActions(::tapLinuxKey)
            } else {
                val home = x == 322 && y == 82
                Oe3Button(
                    if (home) "移动月亮" else "恢复初始位置",
                    { if (home) move(117, 61) else move(322, 82) },
                    style = Oe3ButtonStyle.Tonal,
                )
            }
        } else {
            Text("正在启动 Wayland 会话并等待首帧…")
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp)) {
        val sideWidth = landscapeFrameWidth(maxWidth.value, maxHeight.value)
        if (frame != null && sideWidth > 0f) {
            Row(
                Modifier.fillMaxSize(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally),
            ) {
                preview(Modifier.width(sideWidth.dp))
                Column(
                    Modifier.weight(1f, fill = false).widthIn(max = 312.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    header()
                    controls()
                }
            }
        } else {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                header()
                preview(Modifier.widthIn(max = 720.dp).fillMaxWidth())
                controls()
            }
        }
    }
}

@Composable
internal fun WaylandClientActions(tapLinuxKey: (Int) -> Unit) {
    // The landscape rail can be only 208 dp wide. Wrap whole touch targets
    // into its scrolling column instead of clipping the final action.
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Oe3Button("切卡 (Tab)", { tapLinuxKey(15) }, style = Oe3ButtonStyle.Tonal)
        Oe3Button("网格 (Space)", { tapLinuxKey(57) }, style = Oe3ButtonStyle.Tonal)
        Oe3Button("重置 (R)", { tapLinuxKey(19) }, style = Oe3ButtonStyle.Text)
    }
}

/** Inputs are usable dp after insets and padding. Reserve a 208 dp rail and its gap. */
internal fun landscapeFrameWidth(width: Float, height: Float): Float {
    if (width <= height || width < 448f || height < 140f) return 0f
    val ratio = CompatWayland.WIDTH.toFloat() / CompatWayland.HEIGHT
    return minOf(height * ratio, width - 224f, 720f)
}
