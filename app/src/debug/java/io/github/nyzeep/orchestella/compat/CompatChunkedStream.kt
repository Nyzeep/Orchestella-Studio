// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.compat

import io.github.nyzeep.orchestella.ProjectRules
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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
        if (interrupted && exitCode == null) {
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

/**
 * Explicit bounded chunked-stream request:
 *   apps --stream <minigzip|md2html> [args...] < input > output
 * Never splits silently inside single-call OCC1 commands and always reports
 * mode=chunked-stream in the terminal receipt.
 */
internal data class CompatStreamRequest(
    val app: UpstreamCliApp,
    val args: List<String>,
    val input: String,
    val output: String,
) {
    companion object {
        const val PREFIX = "apps --stream"
        const val CHUNK_BYTES = CompatFiles.LIMIT // 64 KiB fixed chunk buffer
        const val MAX_BYTES = ProjectRules.EACH   // 4 MiB single-file streaming cap

        val SUPPORTED_APPS: Set<UpstreamCliApp> = setOf(UpstreamCliApp.MINIGZIP, UpstreamCliApp.MD2HTML)
        val REJECTED_OVER_64K_LABELS: List<String> = listOf(
            "lua54", "sql", "query", "csvsql", "json", "crc32", "gzip", "gunzip",
            "base64", "unbase64", "sha3sum", "cat", "edit", "files", "grep/sort/uniq/cut/head/tail",
        )

        fun isSupported(app: UpstreamCliApp): Boolean = app in SUPPORTED_APPS

        fun streamHint(app: UpstreamCliApp, args: List<String>, input: String?, output: String?): String? {
            if (!isSupported(app)) return null
            val argPart = if (args.isEmpty()) "" else " " + args.joinToString(" ")
            val inPart = input ?: "<输入文件>"
            val outPart = output ?: "<新输出文件>"
            return "请改用显式分块流（上限 4 MiB，64 KiB/块）：apps --stream ${app.command}$argPart < $inPart > $outPart"
        }

        fun formatCapabilities(): String =
            "显式分块流 (apps --stream，上限 4 MiB，固定 64 KiB/块，原子新建无半成品):\n" +
            "  支持: minigzip（压缩/解压）、md2html（Markdown -> HTML）\n" +
            "  仅限单次 64 KiB 帧（超限明确拒绝）: " + REJECTED_OVER_64K_LABELS.joinToString("、")

        fun parse(line: String, cwd: String): ParseResult {
            val trimmed = line.trim()
            if (trimmed != PREFIX && !trimmed.startsWith("$PREFIX ")) return ParseResult.NotStream
            if (trimmed == PREFIX) {
                return ParseResult.Invalid("用法: apps --stream <minigzip|md2html> [选项] < 输入文件 > 新输出文件\n" + formatCapabilities())
            }
            if (">>" in trimmed) {
                return ParseResult.Invalid("分块流仅支持 > 新建输出文件，不支持 >> 追加。")
            }
            val rest = trimmed.removePrefix("$PREFIX ").trim()
            val outParts = splitUnquoted(rest, '>') ?: return ParseResult.Invalid("引号未闭合。")
            if (outParts.size != 2) {
                return ParseResult.Invalid("分块流必须显式指定 > 新输出文件。")
            }
            val output = CompatScript.resolvePath(outParts[1], cwd)
                ?: return ParseResult.Invalid("输出路径仅限 /home 或 /tmp 下的有效文件名。")
            if ('|' in outParts[0]) {
                // Only reject unquoted pipes.
                val pipeParts = splitUnquoted(outParts[0], '|') ?: return ParseResult.Invalid("引号未闭合。")
                if (pipeParts.size > 1) return ParseResult.Invalid("分块流暂不支持管道，请单工具文件输入输出。")
            }
            val inParts = splitUnquoted(outParts[0], '<') ?: return ParseResult.Invalid("引号未闭合。")
            if (inParts.size != 2) {
                return ParseResult.Invalid("分块流必须显式指定 < 输入文件。")
            }
            val input = CompatScript.resolvePath(inParts[1], cwd)
                ?: return ParseResult.Invalid("输入路径仅限 /home 或 /tmp 下的有效文件名。")
            if (input == output) {
                return ParseResult.Invalid("输入与输出文件不能相同。")
            }
            val tokens = UpstreamCliRequest.tokenize(inParts[0].trim())
                ?: return ParseResult.Invalid("命令参数含不支持的控制字符或操作符。")
            if (tokens.isEmpty() || tokens.size - 1 > 16) {
                return ParseResult.Invalid("分块流工具名缺失或参数超过 16 个。")
            }
            val app = UpstreamCliApp.named(tokens.first())
                ?: return ParseResult.Invalid("不支持的流式工具: ${tokens.first()}。\n" + formatCapabilities())
            if (!isSupported(app)) {
                return ParseResult.Invalid("${app.command} 仅支持单次 64 KiB 帧，不支持 apps --stream。\n" + formatCapabilities())
            }
            val args = tokens.drop(1)
            if (args.any { it.toByteArray(Charsets.UTF_8).size > 512 }) {
                return ParseResult.Invalid("单个参数超过 512 字节。")
            }
            return ParseResult.Valid(CompatStreamRequest(app, args, input, output))
        }

        private fun splitUnquoted(text: String, sep: Char): List<String>? {
            val parts = mutableListOf<String>()
            val cur = StringBuilder()
            var quote = '\u0000'
            for (c in text) {
                when {
                    quote != '\u0000' -> {
                        if (c == quote) quote = '\u0000'
                        cur.append(c)
                    }
                    c == '\'' || c == '"' -> {
                        quote = c
                        cur.append(c)
                    }
                    c == sep -> {
                        parts.add(cur.toString())
                        cur.clear()
                    }
                    else -> cur.append(c)
                }
            }
            if (quote != '\u0000') return null
            parts.add(cur.toString())
            return parts
        }
    }

    sealed interface ParseResult {
        data object NotStream : ParseResult
        data class Invalid(val message: String) : ParseResult
        data class Valid(val request: CompatStreamRequest) : ParseResult
    }
}

/**
 * Wire client for broker OCR1 (bounded chunked read) and OCW1 (atomic chunked create-only write).
 * Strictly caps memory at a single 64 KiB buffer per direction and files at 4 MiB (ProjectRules.EACH).
 */
internal object CompatChunkedStream {
    const val MAGIC_READ = 0x4f435231  // OCR1
    const val MAGIC_WRITE = 0x4f435731 // OCW1
    const val CHUNK_BYTES = CompatStreamRequest.CHUNK_BYTES
    const val MAX_BYTES = CompatStreamRequest.MAX_BYTES

    data class StreamResult(
        val exitCode: Int,
        val bytes: Long,
        val chunks: Int,
        val message: String = "",
        val cwd: String = CompatFiles.HOME,
    )

    fun readTo(
        input: DataInputStream,
        output: DataOutputStream,
        path: String,
        limit: Int = MAX_BYTES,
        cancelled: () -> Boolean = { false },
        onChunk: (ByteArray, Int, Int) -> Unit,
    ): StreamResult {
        val pathBytes = path.toByteArray(Charsets.UTF_8)
        require(pathBytes.size in 1..1023) { "Invalid stream path" }
        output.writeInt(MAGIC_READ)
        output.writeInt(pathBytes.size)
        output.write(pathBytes)
        output.flush()

        val firstHeader = CompatProtocol.readHeader(input, 4)
        if (firstHeader.code != 0) {
            val msg = ByteArray(firstHeader.size).also(input::readFully).toString(Charsets.UTF_8)
            return StreamResult(firstHeader.code, 0L, 0, msg, firstHeader.cwd)
        }
        if (firstHeader.size != 4) throw IOException("Invalid stream length frame")
        val total = ByteBuffer.wrap(ByteArray(4).also(input::readFully)).int
        if (total < 0 || total > limit) throw IOException("Stream size exceeds limit: $total")

        val buffer = ByteArray(CHUNK_BYTES)
        var received = 0L
        var chunks = 0
        var finalCwd = firstHeader.cwd
        var callbackFailure: IOException? = null
        while (true) {
            val header = CompatProtocol.readHeader(input, CHUNK_BYTES)
            finalCwd = header.cwd
            if (header.code != 0) {
                val msg = ByteArray(header.size).also(input::readFully).toString(Charsets.UTF_8)
                return StreamResult(header.code, received, chunks, msg, finalCwd)
            }
            if (header.size == 0) {
                if (callbackFailure != null) throw callbackFailure
                if (received != total.toLong()) throw IOException("Truncated stream: $received != $total")
                return StreamResult(0, received, chunks, "", finalCwd)
            }
            input.readFully(buffer, 0, header.size)
            received += header.size
            if (received > total.toLong()) throw IOException("Stream exceeded declared length")
            chunks++
            if (callbackFailure == null) {
                if (cancelled()) {
                    callbackFailure = IOException("Stream cancelled")
                } else {
                    try {
                        onChunk(buffer, 0, header.size)
                    } catch (e: IOException) {
                        callbackFailure = e
                    }
                }
            }
        }
    }

    fun writeFrom(
        input: DataInputStream,
        output: DataOutputStream,
        path: String,
        totalSize: Long,
        source: InputStream,
        cancelled: () -> Boolean = { false },
    ): StreamResult {
        val pathBytes = path.toByteArray(Charsets.UTF_8)
        require(pathBytes.size in 1..1023) { "Invalid stream path" }
        if (totalSize < 0 || totalSize > MAX_BYTES) {
            return StreamResult(CompatFiles.TOO_LARGE, 0L, 0, "File or output too large")
        }
        fun stopping() = cancelled() || Thread.currentThread().isInterrupted
        if (stopping()) return StreamResult(1, 0, 0, "Stream cancelled")
        // OCW1 commits as soon as the advertised length arrives, even for zero.
        // Check EOF before the final frame so a changed spool cannot be truncated.
        fun exactEnd() = try { source.read() == -1 } catch (_: IOException) { false }
        if (totalSize == 0L && !exactEnd()) return StreamResult(1, 0, 0, "输出缓存已变化，未保存。")
        output.writeInt(MAGIC_WRITE)
        output.writeInt(pathBytes.size)
        output.writeInt(totalSize.toInt())
        output.write(pathBytes)
        output.flush()

        fun ack(): CompatProtocol.Reply {
            val h = CompatProtocol.readHeader(input, 0)
            return CompatProtocol.Reply(h.code, ByteArray(h.size).also(input::readFully), 0, h.cwd)
        }
        val ready = ack()
        if (ready.exitCode != 0) return StreamResult(ready.exitCode, 0, 0, ready.text().output, ready.cwd)
        val buffer = ByteArray(CHUNK_BYTES)
        var sent = 0L
        var chunks = 0
        fun abort(reason: String): StreamResult {
            output.writeInt(0)
            output.flush()
            val reply = ack()
            if (reply.exitCode == 0) throw IOException("Invalid OCW1 cancellation reply")
            return StreamResult(reply.exitCode, sent, chunks, reason, reply.cwd)
        }
        while (sent < totalSize) {
            if (chunks > 0 && stopping()) return abort("Stream cancelled")
            val want = minOf(totalSize - sent, CHUNK_BYTES.toLong()).toInt()
            val n = try {
                source.read(buffer, 0, want)
            } catch (_: IOException) {
                return abort("缓存读取失败，未保存。")
            }
            if (n <= 0) return abort("Unexpected EOF in spool file")
            if (sent + n == totalSize) {
                if (!exactEnd()) return abort("输出缓存已变化，未保存。")
                if (stopping()) return abort("Stream cancelled")
            }
            output.writeInt(n)
            output.write(buffer, 0, n)
            sent += n
            chunks++
        }
        output.flush()
        val done = ack()
        return StreamResult(done.exitCode, sent, chunks, done.text().output, done.cwd)
    }

    /**
     * Pump an input stream into [outFile] with strict byte ceiling and bounded 64 KiB heap buffer.
     * Returns byte count, or null if output exceeded [limit].
     */
    fun spoolBounded(
        stream: InputStream,
        outFile: File,
        limit: Int = MAX_BYTES,
        cancelled: () -> Boolean = { false },
    ): Long? {
        val buffer = ByteArray(CHUNK_BYTES)
        var total = 0L
        FileOutputStream(outFile).use { sink ->
            while (true) {
                if (cancelled() || Thread.currentThread().isInterrupted) {
                    throw IOException("Stream cancelled")
                }
                val remaining = limit - total
                val toRead = minOf(buffer.size.toLong(), remaining + 1L).toInt()
                val n = stream.read(buffer, 0, toRead)
                if (n < 0) break
                if (n == 0) throw IOException("Stream stalled")
                if (n.toLong() > remaining) return null
                sink.write(buffer, 0, n)
                total += n
            }
            sink.flush()
        }
        return total
    }

    /**
     * End-to-end streaming execution over an already-connected broker pipe and a
     * trusted child launcher. Uses a private spool file in [spoolDir] (deleted in
     * finally) so stdin and stdout run concurrently with 64 KiB bounded memory and
     * zero half-written artifacts ever appear in the workspace.
     */
    fun execute(
        brokerIn: DataInputStream,
        brokerOut: DataOutputStream,
        request: CompatStreamRequest,
        spoolDir: File,
        cancelled: () -> Boolean,
        startChild: (UpstreamCliApp, List<String>) -> Process,
        onCwd: (String) -> Unit,
    ): CompatResult {
        val startNs = System.nanoTime()
        fun finish(code: Int, text: String, cwd: String) =
            CompatResult(code, text, (System.nanoTime() - startNs) / 1000, cwd)

        val spool = try {
            File.createTempFile("compat-stream-", ".tmp", spoolDir)
        } catch (_: IOException) {
            return finish(1, "无法创建缓存，请检查可用空间。", CompatFiles.HOME)
        }
        var currentCwd = CompatFiles.HOME
        try {
            val child = try {
                startChild(request.app, request.args)
            } catch (e: IOException) {
                return finish(122, "${request.app.manifestId} · 无法启动随包加载器。", currentCwd)
            } catch (e: SecurityException) {
                return finish(122, "${request.app.manifestId} · 系统拒绝启动加载器。", currentCwd)
            }

            val outBytesRef = AtomicLong(-1L)
            val outOverflow = AtomicBoolean(false)
            val outErr = AtomicReference<IOException?>(null)
            val stderrBytes = AtomicReference(ByteArray(0))
            val stdinErr = AtomicReference<String?>(null)

            val stdoutReader = Thread({
                try {
                    val count = spoolBounded(child.inputStream, spool, MAX_BYTES, cancelled)
                    if (count == null) {
                        outOverflow.set(true)
                        child.destroyForcibly()
                    } else {
                        outBytesRef.set(count)
                    }
                } catch (e: IOException) {
                    outErr.set(e)
                    child.destroyForcibly()
                }
            }, "CompatStreamStdout").apply { isDaemon = true; start() }

            val stderrReader = Thread({
                stderrBytes.set(try {
                    readBoundedBytes(child.errorStream, 16384) ?: "stderr exceeds 16 KiB".toByteArray()
                } catch (_: IOException) {
                    ByteArray(0)
                })
            }, "CompatStreamStderr").apply { isDaemon = true; start() }

            val brokerRead: StreamResult
            val exitCode: Int
            try {
                val stdin = child.outputStream
                // Framing failures must reach withWatchdog, even after EPIPE.
                brokerRead = readTo(brokerIn, brokerOut, request.input, cancelled = cancelled) { buf, off, len ->
                    if (stdinErr.get() == null) {
                        try {
                            stdin.write(buf, off, len)
                        } catch (e: IOException) {
                            stdinErr.set(e.message ?: "broken pipe")
                        }
                    }
                }
                currentCwd = brokerRead.cwd
                onCwd(currentCwd)
                try {
                    stdin.close()
                } catch (e: IOException) {
                    stdinErr.compareAndSet(null, e.message ?: "broken pipe")
                }
                exitCode = child.waitFor()
                stdoutReader.join(1000)
                stderrReader.join(1000)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Stream interrupted", e)
            } finally {
                if (child.isAlive) child.destroyForcibly()
                try {
                    child.waitFor(500, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                for (pipe in listOf(child.inputStream, child.errorStream, child.outputStream)) {
                    try { pipe.close() } catch (_: IOException) { /* Already closed. */ }
                }
            }
            if (brokerRead.exitCode != 0) {
                return finish(brokerRead.exitCode, "读取失败 · ${brokerRead.message}", currentCwd)
            }
            if (cancelled()) return finish(1, "已取消，未保存。", currentCwd)
            if (outErr.get() != null || stdoutReader.isAlive) {
                return finish(1, "输出读取或缓存写入失败，请检查可用空间。", currentCwd)
            }
            val resolved = CliRunDiagnostic(
                manifestId = request.app.manifestId,
                stdinWriteError = stdinErr.get(),
                stdoutOverflow = outOverflow.get(),
                outputLimitBytes = MAX_BYTES,
                exitCode = exitCode,
                stderrBytes = stderrBytes.get(),
                reaped = !child.isAlive,
            ).resolve()
            if (resolved.exitCode != 0) {
                return finish(resolved.exitCode, resolved.payload.toString(Charsets.UTF_8), currentCwd)
            }
            val outBytes = outBytesRef.get()
            if (outErr.get() != null || outBytes < 0L) {
                return finish(1, "${request.app.manifestId} · 流式输出读取失败。", currentCwd)
            }
            val writeResult = FileInputStream(spool).use { stream ->
                writeFrom(brokerIn, brokerOut, request.output, outBytes, stream, cancelled)
            }
            currentCwd = writeResult.cwd
            onCwd(currentCwd)
            if (writeResult.exitCode != 0) {
                return finish(writeResult.exitCode, "未新建文件 · ${writeResult.message}", currentCwd)
            }
            val inBytes = brokerRead.bytes
            val inChunks = brokerRead.chunks
            return finish(
                0,
                "已保存 ${request.output} · $outBytes 字节 · mode=chunked-stream · chunk=$CHUNK_BYTES · " +
                    "in=$inBytes B ($inChunks 块) · out=$outBytes B (${writeResult.chunks} 块)",
                currentCwd,
            )
        } finally {
            spool.delete()
        }
    }

    private fun readBoundedBytes(stream: InputStream, limit: Int): ByteArray? {
        val bytes = ByteArray(limit + 1)
        var size = 0
        while (size < bytes.size) {
            val n = stream.read(bytes, size, bytes.size - size)
            if (n < 0) break
            size += n
        }
        if (size < bytes.size) return bytes.copyOf(size)
        while (stream.read(bytes) > 0) { /* drain without accumulating */ }
        return null
    }
}
