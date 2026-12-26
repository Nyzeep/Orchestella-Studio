// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.compat

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Drain both output pipes before the first stdin write. The session owns the watchdog. */
internal object CompatCliIo {
    fun bounded(stream: InputStream, limit: Int): ByteArray? {
        val bytes = ByteArray(limit + 1)
        var size = 0
        while (size < bytes.size) {
            val n = stream.read(bytes, size, bytes.size - size)
            if (n < 0) return bytes.copyOf(size)
            if (n == 0) throw IOException("Stalled process pipe")
            size += n
        }
        return null
    }

    fun stderr(stream: InputStream): ByteArray = try {
        bounded(stream, 16384) ?: run {
            // Stop retaining bytes, but keep draining until the child can exit.
            val discard = ByteArray(8192)
            while (stream.read(discard) > 0) Unit
            "stderr exceeds 16 KiB".toByteArray()
        }
    } catch (_: IOException) {
        ByteArray(0)
    }

    fun close(child: Process) {
        if (child.isAlive) child.destroyForcibly()
        try {
            child.waitFor(500, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        for (pipe in listOf(child.inputStream, child.errorStream, child.outputStream)) {
            try { pipe.close() } catch (_: IOException) { /* Already disconnected. */ }
        }
    }

    fun exchange(child: Process, manifestId: String, data: ByteArray): CliRunDiagnostic.Resolved {
        var diagnostics = ByteArray(0)
        var payload: ByteArray? = ByteArray(0)
        var failed = false
        var writeError: String? = null
        var code: Int? = null
        var interrupted = false
        val errors = thread(isDaemon = true, name = "CompatCliStderr") {
            diagnostics = stderr(child.errorStream)
        }
        val output = thread(isDaemon = true, name = "CompatCliStdout") {
            try {
                payload = bounded(child.inputStream, CompatScript.MAX_BYTES)
                if (payload == null) child.destroyForcibly()
            } catch (_: IOException) {
                failed = true
                child.destroyForcibly()
            }
        }
        try {
            try {
                child.outputStream.use { if (data.isNotEmpty()) it.write(data) }
            } catch (e: IOException) {
                writeError = e.message ?: "broken pipe"
            }
            code = child.waitFor()
            output.join(1000)
            errors.join(1000)
        } catch (_: InterruptedException) {
            interrupted = true
            Thread.currentThread().interrupt()
        } finally {
            close(child)
        }
        val complete = !output.isAlive
        return CliRunDiagnostic(
            manifestId = manifestId,
            stdinWriteError = writeError,
            stdoutOverflow = complete && payload == null,
            stdoutReadFailed = !complete || failed,
            outputLimitBytes = CompatScript.MAX_BYTES,
            exitCode = code,
            stderrBytes = if (errors.isAlive) ByteArray(0) else diagnostics,
            stdoutBytes = if (complete) payload ?: ByteArray(0) else ByteArray(0),
            interrupted = interrupted,
            reaped = !child.isAlive,
        ).resolve()
    }
}

/**
 * Structured first-error tracker for bundled CLI invocations.
 * Separates launch, argument, library-load, stdin-pipe, exit, stderr, and
 * pipeline-tail states so cleanup or an early EPIPE never masks root cause.
 */
internal data class CliRunDiagnostic(
    val manifestId: String,
    val startError: String? = null,
    val argsError: String? = null,
    val libLoadError: String? = null,
    val stdinWriteError: String? = null,
    val stdoutOverflow: Boolean = false,
    val stdoutReadFailed: Boolean = false,
    val outputLimitBytes: Int = CompatFiles.LIMIT,
    val exitCode: Int? = null,
    val stderrBytes: ByteArray = ByteArray(0),
    val stdoutBytes: ByteArray = ByteArray(0),
    val interrupted: Boolean = false,
    val reaped: Boolean? = null,
    val pipeTailStatus: Int? = null,
) {
    fun resolve(): Resolved {
        if (startError != null) return Resolved(122, "$manifestId · $startError", "start", reaped)
        if (argsError != null) return Resolved(2, "$manifestId · $argsError", "args", reaped)
        if (libLoadError != null) return Resolved(122, "$manifestId · $libLoadError", "lib_load", reaped)
        if (interrupted && (exitCode == null || exitCode == 0)) {
            return Resolved(124, "$manifestId · 执行中断。", "interrupted", reaped)
        }
        val code = exitCode
        if (code == 122) {
            val detail = stderrBytes.takeIf { it.isNotEmpty() }?.toString(Charsets.UTF_8)?.trim()
                ?.takeIf { it.isNotEmpty() }
            val text = if (detail != null) {
                "$manifestId · 加载失败或运行限制拒绝: $detail"
            } else {
                "$manifestId · 加载失败、ELF/环境校验拒绝或无法确认运行限制。"
            }
            return Resolved(122, text, "lib_load", reaped)
        }
        if (stdoutOverflow) {
            val limitLabel = if (outputLimitBytes >= 1024 * 1024) {
                "${outputLimitBytes / (1024 * 1024)} MiB"
            } else {
                "${outputLimitBytes / 1024} KiB"
            }
            return Resolved(1, "$manifestId · 输出超过 $limitLabel。", "output_limit", reaped)
        }
        if (code == 124 || code == 137 || code == 142 || code == 152) {
            return Resolved(124, "$manifestId · 执行超出时间或资源限制。", "timeout", reaped)
        }
        // Preserve child's real exit code and stderr even if stdin hit EPIPE
        // (e.g. `echo '# Hi' | md2html --nope > never.html` exits 1 before reading stdin).
        if (code != null && code != 0) {
            val merged = if (stderrBytes.isNotEmpty()) stderrBytes else stdoutBytes
            val text = if (merged.isEmpty()) {
                "$manifestId · 执行失败（退出码 $code）。".toByteArray(Charsets.UTF_8)
            } else merged
            return Resolved(code, text, "exit", reaped)
        }
        if (stdoutReadFailed) return Resolved(1, "$manifestId · 输出读取失败，未保存。", "stdout_pipe", reaped)
        if (stdinWriteError != null) {
            return Resolved(1, "$manifestId · 输入未完整送达（$stdinWriteError）。", "stdin_pipe", reaped)
        }
        if (code == null) {
            return Resolved(1, "$manifestId · 未取得退出状态。", "exit_missing", reaped)
        }
        if (reaped == false) return Resolved(1, "$manifestId · 进程未退出，未保存。", "reap", false)
        return Resolved(0, stdoutBytes, "ok", reaped)
    }

    class Resolved(
        val exitCode: Int,
        val payload: ByteArray,
        val firstErrorStage: String,
        val reaped: Boolean?,
    ) {
        constructor(exitCode: Int, text: String, firstErrorStage: String, reaped: Boolean?) :
            this(exitCode, text.toByteArray(Charsets.UTF_8), firstErrorStage, reaped)
    }
}
