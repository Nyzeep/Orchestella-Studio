package io.github.nyzeep.orchestella

import java.io.Closeable
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One owner for the current document handle. Claiming it does not run close under
 * a lock. A close already in progress keeps its worker until it actually returns.
 */
internal class ArtifactHandles {
    private val closing = AtomicBoolean()
    private val current = AtomicReference<Closeable?>()

    fun <T : Closeable> track(resource: T, use: (T) -> Unit) {
        check(current.compareAndSet(null, resource))
        val owner = Closeable {
            if (current.compareAndSet(resource, null)) resource.close()
        }
        owner.use {
            if (closing.get()) throw InterruptedIOException()
            use(resource)
        }
    }

    fun abort() {
        closing.set(true)
        current.getAndSet(null)?.close()
    }
}

internal enum class ArtifactStop { CANCELLED, LEFT, SESSION, TIMEOUT }

/**
 * An uncooperative provider must neither block the UI nor admit a second export.
 * Cancellation requests only signal the monitor. Interrupt, binder cancellation,
 * PTY teardown and document close run separately, all joined before returning.
 */
internal class ArtifactControl(
    private val clock: () -> Long,
    private val publish: (ArtifactStatus) -> Unit,
) {
    val handles = ArtifactHandles()
    private val wake = CompletableDeferred<Unit>()
    @Volatile private var progressAt = clock()
    @Volatile var halt: ArtifactStop? = null
        private set
    @Volatile var status = ArtifactStatus(ArtifactPhase.PREPARING)
        private set
    private var finished = false

    @Synchronized fun stop(reason: ArtifactStop) {
        if (finished || halt != null) return
        halt = reason
        status = status.copy(phase = ArtifactPhase.STOPPING)
        publish(status)
        wake.complete(Unit)
    }

    @Synchronized fun progress(value: ArtifactStatus) {
        if (finished || halt != null) return
        progressAt = clock()
        status = value
        publish(value)
    }

    @Synchronized fun finish(verified: Boolean, attempted: Boolean): ArtifactStatus {
        check(!finished)
        finished = true
        val phase = when {
            halt == ArtifactStop.LEFT || halt == ArtifactStop.CANCELLED -> ArtifactPhase.CANCELLED
            halt != null || !verified -> ArtifactPhase.FAILED
            else -> ArtifactPhase.COMPLETE
        }
        val checkTarget = attempted && phase != ArtifactPhase.COMPLETE
        status = status.copy(phase = phase, residue = if (checkTarget) ArtifactResidue.CHECK else ArtifactResidue.NONE)
        publish(status)
        return status
    }

    suspend fun run(
        current: () -> Boolean,
        cancelQuery: () -> Unit,
        releasePort: () -> Unit,
        work: () -> Unit,
    ) = withContext(Dispatchers.IO) {
        progress(status)
        val worker = launch {
            try {
                if (halt == null) runInterruptible { work() }
            } finally {
                wake.complete(Unit)
            }
        }
        while (withTimeoutOrNull(200) { wake.await() } == null) {
            if (!current()) stop(ArtifactStop.SESSION)
            if (clock() - progressAt >= 90_000L) stop(ArtifactStop.TIMEOUT)
        }
        if (halt != null) {
            // CancellationSignal.cancel() may itself call a slow provider. Never
            // serialize the other wakeups behind it or join them from an Activity.
            launch { worker.cancel() }
            launch { runCatching(cancelQuery) }
            launch { runCatching(releasePort) }
            launch { runCatching(handles::abort) }
        }
        worker.join()
    }
}

/**
 * Independent of the project-wide mutation lock. The worker owns the slot, not
 * the dialog waiting for it. There is no queue, deferred retry or URI replay.
 */
internal class ArtifactLane {
    private val busy = AtomicBoolean()
    private val owner = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun occupied() = busy.get()

    fun <T> start(work: suspend () -> T): Deferred<T>? {
        if (!busy.compareAndSet(false, true)) return null
        return owner.async {
            try {
                work()
            } finally {
                busy.set(false)
            }
        }
    }
}
