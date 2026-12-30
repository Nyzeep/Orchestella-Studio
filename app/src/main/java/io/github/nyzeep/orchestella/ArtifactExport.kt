package io.github.nyzeep.orchestella

import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.SystemClock
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ArtifactRequest(
    val target: TerminalProjectTarget,
    val location: ProjectLocation,
    val path: String,
    val name: String,
)

/** One process-local receipt. Never persist source names, picker grants or paths. */
internal object ArtifactReceipts {
    @Volatile private var latest: Pair<String, ArtifactStatus>? = null

    fun status(id: String) = latest?.takeIf { it.first == id }?.second
    fun publish(id: String, value: ArtifactStatus) { latest = id to value }
}

/** The worker owns both handles until close, even if the foreground route disappears. */
internal class ArtifactExport(private val request: ArtifactRequest) {
    private val target = request.target
    private val signal = CancellationSignal()
    private val cleanupSignal = CancellationSignal()
    private val port = AtomicReference<ExecutionSession?>()
    @Volatile private var left = false
    @Volatile private var cancelled = false
    @Volatile private var stalled = false
    @Volatile private var lastProgress = SystemClock.elapsedRealtime()
    @Volatile var status = ArtifactStatus(ArtifactPhase.PREPARING)
        private set

    fun cancel() { cancelled = true }
    fun leave() { left = true }

    private fun releasePort() {
        // Never discard a document receipt or hide the original failure if
        // the terminal transport also goes away during teardown.
        try {
            port.getAndSet(null)?.close()
        } catch (_: RuntimeException) {
            // The channel was retired. Its handle cannot be reused.
        }
    }

    private fun current() = !left && !stalled && target.current()
    private fun active() = !cancelled && current()

    private fun report(value: ArtifactStatus) {
        lastProgress = SystemClock.elapsedRealtime()
        status = value
        ArtifactReceipts.publish(target.bindingKey, value)
    }

    suspend fun run(context: Context, links: ProjectLinks, tree: Uri, flags: Int): String =
        withContext(Dispatchers.IO) {
            coroutineScope {
                val timer = launch {
                    try {
                        while (current()) {
                            delay(250)
                            if (cancelled && !signal.isCanceled) {
                                releasePort()
                                signal.cancel()
                            }
                            val deadline = if (status.phase == ArtifactPhase.CLEANING) 15_000L else 90_000L
                            if (SystemClock.elapsedRealtime() - lastProgress > deadline) stalled = true
                        }
                    } finally {
                        // Wakes a stalled PTY read as well as a cancellable provider query.
                        releasePort()
                        signal.cancel()
                        cleanupSignal.cancel()
                    }
                }
                try {
                    transfer(context, links, tree, flags)
                } finally {
                    timer.cancel()
                }
            }
        }

    private fun transfer(context: Context, links: ProjectLinks, tree: Uri, flags: Int): String {
        report(status)
        try {
            fun check() {
                if (!active()) throw InterruptedIOException()
            }
            check()
            val destination = AndroidArtifactDestination(
                context, tree, flags, request.name, signal, ::current,
                { links.checkArtifactDestination(target, request.location, tree) }, cleanupSignal, ::active,
            )
            links.checkArtifactDestination(target, request.location, tree)
            destination.checkAccess()
            check()
            val child = target.openTransferPort()
            port.set(child)
            try {
                check()
                val protocol = TerminalArtifactProtocol(child.terminalOutput(), child.terminalInput(),
                    ::active, target.bound.umlSerial, target.projectAccount)
                protocol.open(request.path).use { input ->
                    ArtifactTransfer.export(input, input.size(), destination, {
                        check()
                        destination.checkAccess()
                    }, ::report)
                    report(ArtifactStatus(ArtifactPhase.COMPLETE, input.size(), input.size()))
                }
            } finally {
                releasePort()
            }
            return "已完整回读，长度和 SHA-256 一致。\n${request.name}"
        } catch (failure: Exception) {
            val cause = (failure as? ArtifactFailure)?.cause ?: failure
            val residue = (failure as? ArtifactFailure)?.cleanup ?: ArtifactResidue.NONE
            val interrupted = cancelled || left
            val detail = when {
                stalled -> "通道长时间没有进展。请核对实例和存储位置。"
                interrupted -> "导出已取消。"
                !target.current() -> "会话已更换或停止。请在原实例重试。"
                cause is ProjectProblem -> cause.message.orEmpty()
                cause is SecurityException -> "读写授权不可用。请重新选择文件夹。"
                else -> "未能核验文件。请检查空间，或选择支持新建和完整回读的本地文件夹。"
            }
            report(status.copy(phase = if (interrupted) ArtifactPhase.CANCELLED else ArtifactPhase.FAILED,
                residue = residue))
            return detail + when (residue) {
                ArtifactResidue.NONE -> " 未向目标新建文件。"
                ArtifactResidue.REMOVED -> " 已移除本次创建的未完成文件。"
                ArtifactResidue.CHECK -> "\n请检查目标文件夹，可能留有未核验的副本。\n${request.name}"
            }
        }
    }
}
