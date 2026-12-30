package io.github.nyzeep.orchestella

import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.SystemClock
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Deferred

internal data class ArtifactRequest(
    val target: TerminalProjectTarget,
    val location: ProjectLocation,
    val path: String,
    val name: String,
)

/** One process-local receipt. Never persist source names, picker grants or paths. */
internal object ArtifactReceipts {
    val lane = ArtifactLane()
    @Volatile private var latest: Pair<String, ArtifactStatus>? = null

    fun status(id: String) = latest?.takeIf { it.first == id }?.second
    fun publish(id: String, value: ArtifactStatus) { latest = id to value }
}

/** The worker owns both handles until close, even if the foreground route disappears. */
internal class ArtifactExport(private val request: ArtifactRequest) {
    private val target = request.target
    private val signal = CancellationSignal()
    private val port = AtomicReference<ExecutionSession?>()
    private val control = ArtifactControl(SystemClock::elapsedRealtime) {
        ArtifactReceipts.publish(target.bindingKey, it)
    }
    val status get() = control.status
    private val started = java.util.concurrent.atomic.AtomicBoolean()

    fun cancel() { control.stop(ArtifactStop.CANCELLED) }
    fun leave() { control.stop(ArtifactStop.LEFT) }

    private fun active() = control.halt == null && target.current()

    private fun releasePort() {
        // The PTY is retired even if the terminal transport also went away.
        try {
            port.getAndSet(null)?.close()
        } catch (_: RuntimeException) {
            // Its handle cannot be reused.
        }
    }

    fun start(context: Context, links: ProjectLinks, tree: Uri, flags: Int): Deferred<String>? {
        if (!started.compareAndSet(false, true)) return null
        return ArtifactReceipts.lane.start {
            var failure: Exception? = null
            var sink: AndroidArtifactDestination? = null
            var verified = false
            control.run(target::current, signal::cancel, ::releasePort) {
                try {
                    val destination = AndroidArtifactDestination(
                        context, tree, flags, request.name, signal, target::current,
                        { links.checkArtifactDestination(target, request.location, tree) }, ::active,
                    )
                    sink = destination
                    links.checkArtifactDestination(target, request.location, tree)
                    export(destination)
                    verified = true
                } catch (e: Exception) {
                    failure = e
                } finally {
                    releasePort()
                }
            }
            val result = control.finish(verified, sink?.attempted == true)
            detail(result, failure)
        }
    }

    private fun export(destination: AndroidArtifactDestination) {
        fun check() {
            if (!active()) throw InterruptedIOException()
            destination.checkAccess()
        }
        check()
        val child = target.openTransferPort()
        port.set(child)
        check()
        val protocol = TerminalArtifactProtocol(child.terminalOutput(), child.terminalInput(),
            ::active, target.bound.umlSerial, target.projectAccount)
        protocol.open(request.path).use { input ->
            ArtifactTransfer.export(input, input.size(), destination, ::check, control::progress, control.handles)
        }
    }

    private fun detail(result: ArtifactStatus, failure: Exception?): String {
        if (result.phase == ArtifactPhase.COMPLETE) {
            return "已完整回读，长度和 SHA-256 一致。\n${request.name}"
        }
        val cause = (failure as? ArtifactFailure)?.cause ?: failure
        val detail = when {
            control.halt == ArtifactStop.TIMEOUT -> "通道长时间没有进展。请核对实例和存储位置。"
            result.phase == ArtifactPhase.CANCELLED -> "导出已取消。"
            control.halt == ArtifactStop.SESSION || !target.current() -> "会话已更换或停止。请在原实例重试。"
            cause is ProjectProblem -> cause.message.orEmpty()
            cause is SecurityException -> "读写授权不可用。请重新选择文件夹。"
            else -> "未能核验文件。请检查空间，或选择支持新建和完整回读的本地文件夹。"
        }
        return detail + when (result.residue) {
            ArtifactResidue.NONE -> " 未向目标新建文件。"
            ArtifactResidue.CHECK -> "\n请检查目标文件夹。可能留有未核验的副本，应用不会自动删除。\n${request.name}"
        }
    }
}
