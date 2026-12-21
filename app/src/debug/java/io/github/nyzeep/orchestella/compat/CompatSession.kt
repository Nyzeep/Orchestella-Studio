package io.github.nyzeep.orchestella.compat

import android.content.Context
import io.github.nyzeep.orchestella.ProjectProblem
import io.github.nyzeep.orchestella.ProjectTarget
import io.github.nyzeep.orchestella.flutterbridge.CompatLaunchPolicy
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class CompatResult(
    val exitCode: Int,
    val output: String,
    val elapsedUs: Long,
    val cwd: String,
)

/**
 * The installed broker runs under our UID. It must verify its own filter,
 * the pipe-only interpreter and both standalone tools before accepting input.
 * Only trusted scripts are supported. No direct or unrestricted fallback.
 * Call start/execute on a worker thread. close can interrupt a pending read.
 */
class CompatSession(context: Context) : Closeable {
    private val app = context.applicationContext
    private val process = AtomicReference<Process?>()
    private val closed = AtomicBoolean()
    private var cwd = "/home"

    @Synchronized
    @Throws(IOException::class)
    fun start(): CompatResult {
        if (closed.get() || process.get() != null) throw IOException("Session already used")
        val startNs = System.nanoTime()
        val shell = CompatLaunchPolicy.shell(app)
            ?: throw IOException("Packaged arm64 Linux commands are unavailable")
        // Only executables installed with this APK. No host shell, PATH lookup,
        // user-controlled argv, writable executable directory or downloaded code.
        val child = ProcessBuilder(shell.absolutePath)
            .directory(app.noBackupFilesDir)
            .apply { environment().clear() }
            .start()
        process.set(child)
        if (closed.get()) {
            close()
            throw IOException("Session closed during startup")
        }
        val result = exchange(child, null, startNs).text()
        if (!CompatProtocol.restrictedStartup(result)) {
            close()
            throw IOException("Linux workspace or required restrictions unavailable")
        }
        return result
    }

    @Synchronized
    @Throws(IOException::class)
    internal fun editFile(path: String, source: String? = null): CompatResult {
        val child = process.get() ?: throw IOException("No active session")
        val frame = CompatScript.frame(path, source)
            ?: return CompatResult(2, "无效的文件名或文本内容", 0L, cwd)
        return exchange(child, frame, System.nanoTime(), framed = true).text(preserveOutput = true)
    }

    @Synchronized
    @Throws(IOException::class)
    internal fun transfer(name: String? = null, data: ByteArray? = null): CompatProtocol.Reply {
        val child = process.get() ?: throw IOException("No active session")
        val frame = CompatFiles.frame(name, data) ?: throw IllegalArgumentException("Invalid transfer")
        return exchange(child, frame, System.nanoTime(), framed = true)
    }

    internal fun projectTarget(onDisconnect: () -> Unit): ProjectTarget {
        val owner = process.get()
        return CompatProjectTarget(
            connected = {
                val same = owner != null && process.get() === owner && !closed.get()
                if (same && !owner.isAlive) {
                    onDisconnect()
                    false
                } else same
            },
        ) { request ->
            // Serialize a complete OCP1 exchange with terminal, editor and OCX1 traffic.
            synchronized(this) {
                if (owner == null || process.get() !== owner || closed.get() || Thread.currentThread().isInterrupted) {
                    throw ProjectProblem("轻量会话已更换或操作已取消，请重新打开项目。")
                }
                try {
                    withWatchdog(30) {
                        val output = DataOutputStream(owner.outputStream.buffered())
                        request.writeTo(output)
                        output.flush()
                        request.readFrom(DataInputStream(owner.inputStream))
                    }
                } catch (_: IOException) {
                    onDisconnect()
                    throw ProjectProblem("轻量会话已断开。请点按「重连」，用 ls /home 检查项目后再试。")
                }
            }
        }
    }

    @Synchronized
    @Throws(IOException::class)
    fun execute(command: String): CompatResult {
        val child = process.get() ?: throw IOException("No active session")
        val startNs = System.nanoTime()
        val bytes = CompatProtocol.encode(command)
            ?: return CompatResult(2, "Expected one command of 1–4096 UTF-8 bytes", 0L, cwd)
        return exchange(child, bytes, startNs).text()
    }

    private fun exchange(
        child: Process,
        bytes: ByteArray?,
        startNs: Long,
        framed: Boolean = false,
    ): CompatProtocol.Reply = withWatchdog(5) {
        if (bytes != null) {
            DataOutputStream(child.outputStream).apply {
                if (!framed) writeInt(bytes.size)
                write(bytes)
                flush()
            }
        }
        CompatProtocol.readReply(DataInputStream(child.inputStream), startNs).also { cwd = it.cwd }
    }

    // A partial write or read loses framing. Never reuse that child, even
    // when the caller cancelled rather than the remote end closing the pipe.
    private inline fun <T> withWatchdog(seconds: Long, block: () -> T): T {
        val done = AtomicBoolean()
        val timeout = watchdog.schedule({
            if (done.compareAndSet(false, true)) close()
        }, seconds, TimeUnit.SECONDS)
        try {
            val result = block()
            if (!done.compareAndSet(false, true)) throw IOException("Session timed out")
            return result
        } catch (e: IOException) {
            close()
            if (done.get()) throw IOException("Linux command timed out", e)
            throw IOException("Linux session disconnected", e)
        } finally {
            done.set(true)
            timeout.cancel(false)
        }
    }

    override fun close() {
        closed.set(true)
        process.getAndSet(null)?.destroyForcibly()
    }

    private companion object {
        val watchdog = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "CompatSessionTimeout").apply { isDaemon = true }
        }.apply {
            removeOnCancelPolicy = true
        }
    }
}

/** Big-endian lengths mirror compat.c. Reject incorrect sizes before allocation. */
internal object CompatProtocol {
    private const val MAGIC = 0x4f435331 // OCS1

    // Reject a legacy ELF even if it sends a valid OCS1 success frame.
    // Trust is rooted in APK installation. The marker versions the handshake.
    fun restrictedStartup(result: CompatResult): Boolean =
        result.exitCode == 0 && result.cwd == CompatFiles.HOME &&
            result.output.endsWith("\nseccomp-v1 broker interpreter lua wc")

    fun encode(command: String): ByteArray? {
        if (command.length > 4096 || command.isBlank() || command.any { it < ' ' && it != '\t' }) {
            return null
        }
        return command.toByteArray(Charsets.UTF_8).takeIf { it.size <= 4096 }
    }

    class Reply(val exitCode: Int, val data: ByteArray, val elapsedUs: Long, val cwd: String) {
        fun text(preserveOutput: Boolean = false): CompatResult {
            val output = data.toString(Charsets.UTF_8)
            if (preserveOutput && exitCode == 0 && ('\u0000' in output || !output.toByteArray().contentEquals(data))) {
                return CompatResult(1, "仅可编辑 UTF-8 文本文件", 0L, cwd)
            }
            // The terminal supplies its own line break. In source files every newline is data.
            val text = if (preserveOutput) output else output.removeSuffix("\n")
            return CompatResult(exitCode, text, elapsedUs, cwd)
        }
    }

    fun read(input: DataInputStream, startNs: Long, preserveOutput: Boolean = false): CompatResult =
        readReply(input, startNs).text(preserveOutput)

    class Header(val code: Int, val cwd: String, val size: Int)

    fun readHeader(input: DataInputStream, maxSuccessBytes: Int): Header {
        if (input.readInt() != MAGIC) throw IOException("Unknown session protocol")
        val code = input.readInt()
        val cwdSize = input.readInt()
        val size = input.readInt()
        val limit = if (code == 0) maxSuccessBytes else CompatFiles.LIMIT
        if (code !in 0..255 || cwdSize !in 1..1023 || size !in 0..limit) {
            throw IOException("Invalid session frame")
        }
        val cwd = ByteArray(cwdSize).also { input.readFully(it) }.toString(Charsets.UTF_8)
        if (!cwd.startsWith('/') || cwd.any { it < ' ' }) throw IOException("Invalid session path")
        return Header(code, cwd, size)
    }

    fun readReply(input: DataInputStream, startNs: Long): Reply {
        val header = readHeader(input, CompatFiles.LIMIT)
        val bytes = ByteArray(header.size).also { input.readFully(it) }
        return Reply(header.code, bytes, (System.nanoTime() - startNs) / 1000, header.cwd)
    }
}
