package io.github.nyzeep.orchestella.compat

import android.content.Context
import io.github.nyzeep.orchestella.ProjectProblem
import io.github.nyzeep.orchestella.ProjectTarget
import io.github.nyzeep.orchestella.flutterbridge.CompatLaunchPolicy
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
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
    private val toolProcess = AtomicReference<Process?>()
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
        val line = command.trim()
        val streamParse = CompatStreamRequest.parse(line, cwd)
        if (streamParse !is CompatStreamRequest.ParseResult.NotStream) {
            if (closed.get() || !child.isAlive) throw IOException("No active session")
            return when (streamParse) {
                is CompatStreamRequest.ParseResult.Invalid ->
                    CompatResult(2, streamParse.message, (System.nanoTime() - startNs) / 1000, cwd)
                is CompatStreamRequest.ParseResult.Valid ->
                    executeChunkedStream(child, streamParse.request, startNs)
                CompatStreamRequest.ParseResult.NotStream -> error("unreachable")
            }
        }
        val request = LinuxRequest.parse(if (line == "apps --license") "sql --license" else line, cwd)
        val cliRequest = if (request == null) UpstreamCliRequest.parse(line, cwd) else null
        if (LinuxRequest.command(line) == "apps" || request != null || cliRequest != null) {
            if (closed.get() || !child.isAlive) throw IOException("No active session")
            if (cliRequest != null) return executeCliPipeline(child, cliRequest, startNs)
            return executeApp(child, line, request, startNs)
        }
        // The restricted interpreter owns quoting, expansion, file access
        // and pipes. Service only typed callbacks on this command exchange.
        return withWatchdog(5) {
            val input = DataInputStream(child.inputStream)
            val output = DataOutputStream(child.outputStream)
            var usedApp = false
            val reply = CompatProtocol.command(
                bytes,
                input,
                output,
                startNs,
                cliStage = { cli, args, data ->
                    usedApp = true
                    runCliStage(cli, args, data)
                },
            ) { tool, arg, data ->
                usedApp = true
                runStage(tool, arg, data)
            }
            cwd = reply.cwd
            if (usedApp && reply.exitCode == 0 && !textData(reply.data)) {
                CompatResult(1, "结果包含二进制数据。请用 > 新文件名 保存。", reply.elapsedUs, cwd)
            } else reply.text()
        }
    }

    private fun runCliStage(cli: UpstreamCliApp, args: List<String>, data: ByteArray): CompatProtocol.Reply {
        fun error(code: Int, message: String) = CompatProtocol.Reply(code, message.toByteArray(), 0, cwd)
        val directory = CompatLaunchPolicy.shell(app)?.parentFile
            ?: return error(122, "无法确认随包应用的安装目录。")
        val install = try {
            CompatLinuxImages.inspect(directory, cli)
        } catch (e: IOException) {
            return error(122, "${e.message}。输入 apps --check 检查随包应用。")
        }
        return runCliTool(install.loader, cli.manifestId, args, data)
    }

    private fun runStage(tool: LinuxApp, argument: ByteArray, data: ByteArray): CompatProtocol.Reply {
        fun error(code: Int, message: String) = CompatProtocol.Reply(code, message.toByteArray(), 0, cwd)
        val directory = CompatLaunchPolicy.shell(app)?.parentFile
            ?: return error(122, "无法确认随包应用的安装目录。")
        val install = try {
            CompatLinuxImages.inspect(directory, tool)
        } catch (e: IOException) {
            return error(122, "${e.message}。输入 apps --check 检查随包应用。")
        }
        if ((tool == LinuxApp.SQL && (data.isEmpty() || !textData(data))) ||
            (tool.needsQuery && (!textData(argument) || !textData(data)))) {
            return error(2, "SQL 查询需要 UTF-8 文本。")
        }
        val payload = if (tool.needsQuery) argument + 0.toByte() + data else data
        return runTool(install.loader, tool, payload)
    }

    private fun executeApp(broker: Process, line: String, request: LinuxRequest?, started: Long): CompatResult {
        fun result(code: Int, text: String) = CompatResult(code, text, (System.nanoTime() - started) / 1000, cwd)
        fun file(path: String, data: ByteArray? = null) =
            exchange(broker, requireNotNull(LinuxRequest.frame(path, data)), started, framed = true)
        if (line == "apps" || line == "apps --help") return result(0, LinuxApp.help)
        if (line == "apps --manifest") return result(0, CompatAppManifest.formatManifest())
        if (line == "apps --sample") return result(0, CompatAppManifest.sampleProjectGuide())
        if (line == "apps --sessions") {
            val active = CompatWayland.activeGeneration()
                ?: return result(1, "wlclient session=unknown")
            return result(0, "wlclient session=${if (active == 0L) 0 else 1} gen=$active")
        }
        if (line.startsWith("apps --info ")) {
            val target = line.removePrefix("apps --info ").trim()
            return result(if (CompatAppManifest.byCommand(target) != null || CompatAppManifest.entry(target) != null) 0 else 2,
                CompatAppManifest.formatInfo(target))
        }
        val check = CompatCheckRequest.parse(line, cwd)
        fun checkResult(code: Int, text: String): CompatResult {
            val path = check?.output ?: return result(code, text)
            val bytes = text.toByteArray()
            if (bytes.size > CompatFiles.LIMIT) return result(1, "自检结果过大，未新建文件。")
            val saved = file(path, bytes)
            if (saved.exitCode != 0) return result(saved.exitCode, "未新建文件 · ${saved.text().output}")
            return result(code, "自检退出码 $code · 已保存 $path · ${bytes.size} 字节")
        }
        val directory = CompatLaunchPolicy.shell(app)?.parentFile
            ?: return if (check?.json == true) {
                checkResult(122, "{\"schema\":\"orchestella.compat.check/v1\",\"exit_code\":122,\"error\":\"无法确认随包应用的安装目录\"}")
            } else {
                checkResult(122, "无法确认随包应用的安装目录。")
            }
        if (check != null) {
            val entries = mutableListOf<CompatCheckEntry>()
            for (tool in LinuxApp.entries) {
                if (closed.get()) throw IOException("Session closed")
                val install = try {
                    CompatLinuxImages.inspect(directory, tool)
                } catch (error: IOException) {
                    entries.add(CompatCheckEvaluator.evaluateDependencyFailure(
                        id = tool.command,
                        command = tool.command,
                        kind = LinuxAppKind.FRAMED_V1,
                        message = error.message ?: "依赖不可用",
                    ))
                    continue
                }
                val (sample, expected) = tool.probe()
                val response = runTool(install.loader, tool, sample)
                entries.add(CompatCheckEvaluator.evaluateFramed(
                    id = tool.command,
                    command = tool.command,
                    dependencies = install.dependencies,
                    responseExitCode = response.exitCode,
                    responseMessage = response.text().output,
                    outputMatched = response.data.contentEquals(expected),
                    childReaped = response.reaped,
                ))
            }
            for (cli in UpstreamCliApp.entries) {
                if (closed.get()) throw IOException("Session closed")
                val install = try {
                    CompatLinuxImages.inspect(directory, cli)
                } catch (error: IOException) {
                    entries.add(CompatCheckEvaluator.evaluateDependencyFailure(
                        id = cli.manifestId,
                        command = cli.command,
                        kind = LinuxAppKind.ELF_CLI_V1,
                        message = error.message ?: "依赖不可用",
                    ))
                    continue
                }
                val ldCheck = runLoaderCheck(install.loader, cli.manifestId)
                // Only processes that actually started can contribute a wait result.
                val reaps = mutableListOf<Boolean>()
                fun recordReap(reply: CompatProtocol.Reply) {
                    reply.reaped?.let { reaps.add(it) }
                }
                recordReap(ldCheck)
                val (args, input, expected) = cli.probe()
                val run = if (ldCheck.exitCode == 0) {
                    runCliTool(install.loader, cli.manifestId, args, input).also(::recordReap)
                } else {
                    CompatProtocol.Reply(-1, ByteArray(0), 0, cwd)
                }
                val deny = if (ldCheck.exitCode == 0 && run.exitCode == 0 && run.data.contentEquals(expected)) {
                    runCliTool(install.loader, cli.manifestId, cli.securityDenialProbe(), ByteArray(0))
                        .also(::recordReap)
                } else {
                    null
                }
                val deniedOk = deny != null && cli.matchesDenial(deny.exitCode, deny.data)
                val roundtripRequired = cli == UpstreamCliApp.MINIGZIP
                var compressCode: Int? = null
                var compressValidGzip = false
                var decompressCode: Int? = null
                var decompressMatched = false
                if (roundtripRequired && ldCheck.exitCode == 0 && run.exitCode == 0 &&
                    run.data.contentEquals(expected) && deniedOk
                ) {
                    val enc = runCliTool(install.loader, cli.manifestId, emptyList(), expected)
                    recordReap(enc)
                    compressCode = enc.exitCode
                    compressValidGzip = enc.exitCode == 0 && enc.data.size >= 2 &&
                        enc.data[0] == 0x1f.toByte() && enc.data[1] == 0x8b.toByte()
                    if (compressValidGzip) {
                        val dec = runCliTool(install.loader, cli.manifestId, listOf("-d"), enc.data)
                        recordReap(dec)
                        decompressCode = dec.exitCode
                        decompressMatched = dec.exitCode == 0 && dec.data.contentEquals(expected)
                    }
                }
                entries.add(CompatCheckEvaluator.evaluateCli(
                    id = cli.manifestId,
                    command = cli.command,
                    dependencies = install.dependencies,
                    ldCheckCode = ldCheck.exitCode,
                    runCode = run.exitCode,
                    runMessage = run.text().output,
                    runMatched = run.data.contentEquals(expected),
                    deniedOk = deniedOk,
                    roundtripRequired = roundtripRequired,
                    compressCode = compressCode,
                    compressValidGzip = compressValidGzip,
                    decompressCode = decompressCode,
                    decompressMatched = decompressMatched,
                    allReaped = reaps.takeIf { it.isNotEmpty() }?.all { it },
                ))
            }
            for (wl in CompatAppManifest.wlEntries) {
                if (closed.get()) throw IOException("Session closed")
                val install = try {
                    CompatLinuxImages.inspectEntry(directory, wl.id)
                } catch (error: IOException) {
                    entries.add(CompatCheckEvaluator.evaluateDependencyFailure(
                        id = wl.id,
                        command = wl.command ?: wl.id,
                        kind = LinuxAppKind.WAYLAND_CLIENT_V1,
                        message = error.message ?: "依赖不可用",
                    ))
                    continue
                }
                val ldCheck = runLoaderCheck(install.loader, wl.id)
                entries.add(CompatCheckEvaluator.evaluateWayland(
                    id = wl.id,
                    command = wl.command ?: wl.id,
                    dependencies = install.dependencies,
                    ldCheckCode = ldCheck.exitCode,
                    childReaped = ldCheck.reaped,
                ))
            }
            val report = CompatCheckReport(entries)
            return checkResult(report.exitCode, if (check.json) report.formatJson() else report.formatText())
        }
        if (request == null) return result(2, LinuxApp.help)
        val installs = try {
            request.stages.map { CompatLinuxImages.inspect(directory, it) }
        } catch (error: IOException) {
            return result(122, "${error.message}。输入 apps --check 检查随包应用。")
        }
        var data = if (request.input != null) {
            val read = file(request.input)
            if (read.exitCode != 0) return result(read.exitCode, "读取失败 · ${read.text().output}")
            read.data
        } else {
            CompatScript.sourceBytes(requireNotNull(request.text)) ?: return result(2, "请输入有效的 UTF-8 文本。")
        }
        for ((index, tool) in request.stages.withIndex()) {
            if (closed.get() || !broker.isAlive) throw IOException("Session closed")
            if (tool == LinuxApp.SQL && (data.isEmpty() || !textData(data))) {
                return result(2, "SQL 需要非空的 UTF-8 文本。")
            }
            val reply = runTool(installs[index].loader, tool, data)
            if (reply.exitCode != 0) return result(reply.exitCode, reply.text().output)
            data = reply.data
        }
        if (request.output != null) {
            if (closed.get()) throw IOException("Session closed")
            val saved = file(request.output, data)
            if (saved.exitCode != 0) return result(saved.exitCode, "未新建文件 · ${saved.text().output}")
            return result(0, "已保存 ${request.output} · ${data.size} 字节")
        }
        if (!textData(data)) return result(1, "结果包含二进制数据。请用 > 新文件名 保存。")
        return result(0, data.toString(Charsets.UTF_8).removeSuffix("\n"))
    }

    private fun executeCliPipeline(broker: Process, request: UpstreamCliRequest, started: Long): CompatResult {
        fun result(code: Int, text: String) = CompatResult(code, text, (System.nanoTime() - started) / 1000, cwd)
        fun file(path: String, data: ByteArray? = null) =
            exchange(broker, requireNotNull(LinuxRequest.frame(path, data)), started, framed = true)
        val directory = CompatLaunchPolicy.shell(app)?.parentFile
            ?: return result(122, "无法确认随包应用的安装目录。")
        val installs = try {
            request.stages.map { stage ->
                when (stage) {
                    is RequestStage.Cli -> CompatLinuxImages.inspect(directory, stage.app)
                    is RequestStage.Framed -> CompatLinuxImages.inspect(directory, stage.app)
                }
            }
        } catch (error: IOException) {
            return result(122, "${error.message}。输入 apps --check 检查随包应用。")
        }
        var data = if (request.input != null) {
            val read = file(request.input)
            if (read.exitCode != 0) {
                val readText = read.text().output
                val singleCli = request.stages.singleOrNull() as? RequestStage.Cli
                val hint = if (singleCli != null &&
                    (read.exitCode == CompatFiles.TOO_LARGE || readText.contains("too large"))
                ) {
                    CompatStreamRequest.streamHint(singleCli.app, singleCli.args, request.input, request.output)
                        ?.let { "\n$it" }.orEmpty()
                } else ""
                return result(read.exitCode, "读取失败 · $readText$hint")
            }
            read.data
        } else ByteArray(0)
        for ((index, stage) in request.stages.withIndex()) {
            if (closed.get() || !broker.isAlive) throw IOException("Session closed")
            val reply = when (stage) {
                is RequestStage.Cli -> runCliTool(installs[index].loader, stage.app.manifestId, stage.args, data)
                is RequestStage.Framed -> {
                    if (stage.app == LinuxApp.SQL && (data.isEmpty() || !textData(data))) {
                        return result(2, "SQL 需要非空的 UTF-8 文本。")
                    }
                    runTool(installs[index].loader, stage.app, data)
                }
            }
            if (reply.exitCode != 0) {
                val base = reply.text().output
                val singleCli = request.stages.singleOrNull() as? RequestStage.Cli
                val stageHint = if (singleCli != null && base.contains("超过 64 KiB")) {
                    CompatStreamRequest.streamHint(singleCli.app, singleCli.args, request.input, request.output)
                        ?.let { "\n$it" }.orEmpty()
                } else ""
                return result(reply.exitCode, base + stageHint)
            }
            data = reply.data
        }
        if (request.output != null) {
            if (closed.get()) throw IOException("Session closed")
            val saved = file(request.output, data)
            if (saved.exitCode != 0) return result(saved.exitCode, "未新建文件 · ${saved.text().output}")
            return result(0, "已保存 ${request.output} · ${data.size} 字节")
        }
        if (!textData(data)) return result(1, "结果包含二进制数据。请用 > 新文件名 保存。")
        return result(0, data.toString(Charsets.UTF_8).removeSuffix("\n"))
    }

    private fun executeChunkedStream(
        broker: Process,
        streamRequest: CompatStreamRequest,
        started: Long,
    ): CompatResult {
        fun result(code: Int, text: String) = CompatResult(code, text, (System.nanoTime() - started) / 1000, cwd)
        val directory = CompatLaunchPolicy.shell(app)?.parentFile
            ?: return result(122, "无法确认随包应用的安装目录。")
        val install = try {
            CompatLinuxImages.inspect(directory, streamRequest.app)
        } catch (error: IOException) {
            return result(122, "${error.message}。输入 apps --check 检查随包应用。")
        }
        return withWatchdog(15) {
            try {
                CompatChunkedStream.execute(
                    brokerIn = DataInputStream(broker.inputStream),
                    brokerOut = DataOutputStream(broker.outputStream.buffered()),
                    request = streamRequest,
                    spoolDir = app.cacheDir,
                    cancelled = { closed.get() || Thread.currentThread().isInterrupted },
                    startChild = { cli, args ->
                        val cmd = listOf(install.loader.absolutePath, "--elf-run", cli.manifestId, "--") + args
                        ProcessBuilder(cmd)
                            .directory(install.loader.parentFile)
                            .apply { environment().clear() }
                            .start()
                            .also { toolProcess.set(it) }
                    },
                    onCwd = { cwd = it },
                )
            } finally {
                toolProcess.getAndSet(null)?.let { if (it.isAlive) it.destroyForcibly() }
            }
        }
    }

    private fun runLoaderCheck(loader: File, manifestId: String): CompatProtocol.Reply {
        val started = System.nanoTime()
        fun reply(code: Int, bytes: ByteArray, reaped: Boolean? = null) =
            CompatProtocol.Reply(code, bytes, (System.nanoTime() - started) / 1000, cwd, reaped)
        val child = try {
            ProcessBuilder(loader.absolutePath, "--check-elf", manifestId)
                .redirectErrorStream(true)
                .directory(loader.parentFile)
                .apply { environment().clear() }
                .start()
        } catch (_: IOException) {
            return reply(122, "无法启动随包加载器".toByteArray())
        } catch (_: SecurityException) {
            return reply(122, "系统拒绝启动加载器".toByteArray())
        }
        toolProcess.set(child)
        val timeout = watchdog.schedule({ child.destroyForcibly() }, 5, TimeUnit.SECONDS)
        var exitCode = 122
        var payload = ByteArray(0)
        try {
            child.outputStream.close()
            val out = readBounded(child.inputStream, 16384)
            if (out == null) {
                exitCode = 1
                payload = "依赖列表过长".toByteArray()
            } else {
                exitCode = child.waitFor()
                payload = out
            }
        } catch (_: IOException) {
            exitCode = 122
            payload = "加载器自检中断".toByteArray()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            exitCode = 124
            payload = "加载器自检中断".toByteArray()
        } finally {
            timeout.cancel(false)
            toolProcess.compareAndSet(child, null)
            child.destroyForcibly()
            try { child.waitFor(500, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            for (pipe in listOf(child.inputStream, child.errorStream, child.outputStream)) {
                try { pipe.close() } catch (_: IOException) { /* Already disconnected. */ }
            }
        }
        return reply(exitCode, payload, reaped = !child.isAlive)
    }

    private fun runCliTool(
        loader: File,
        manifestId: String,
        args: List<String>,
        inputData: ByteArray,
    ): CompatProtocol.Reply {
        val started = System.nanoTime()
        fun result(code: Int, bytes: ByteArray, reaped: Boolean? = null) =
            CompatProtocol.Reply(code, bytes, (System.nanoTime() - started) / 1000, cwd, reaped)
        fun error(code: Int, text: String) = result(code, "$manifestId · $text".toByteArray())
        val cmd = listOf(loader.absolutePath, "--elf-run", manifestId, "--") + args
        val child = try {
            ProcessBuilder(cmd).directory(loader.parentFile)
                .apply { environment().clear() }
                .start()
        } catch (_: IOException) {
            return error(122, "无法启动随包加载器。")
        } catch (_: SecurityException) {
            return error(122, "系统拒绝启动加载器。")
        }
        toolProcess.set(child)
        val timeout = watchdog.schedule({ child.destroyForcibly() }, 5, TimeUnit.SECONDS)
        var stderrBytes = ByteArray(0)
        val stderrReader = Thread {
            stderrBytes = try {
                readBounded(child.errorStream, 16384) ?: "stderr exceeds 16 KiB".toByteArray()
            } catch (_: IOException) {
                ByteArray(0) // The process may have been closed by the watchdog.
            }
        }.apply { isDaemon = true; start() }
        var stdinWriteError: String? = null
        var stdoutBytes = ByteArray(0)
        var stdoutOverflow = false
        var stdoutReadFailed = false
        var childExitCode: Int? = null
        var interrupted = false
        try {
            if (closed.get()) return error(1, "会话已关闭。")
            // Do not let an early child exit (e.g. md2html --nope printing to stderr
            // and exiting 1 before reading stdin) throw EPIPE and overwrite the real error.
            try {
                child.outputStream.use { if (inputData.isNotEmpty()) it.write(inputData) }
            } catch (e: IOException) {
                stdinWriteError = e.message ?: "broken pipe"
            }
            val out = try {
                readBounded(child.inputStream, CompatScript.MAX_BYTES)
            } catch (_: IOException) {
                stdoutReadFailed = true
                ByteArray(0)
            }
            if (out == null) {
                stdoutOverflow = true
                child.destroyForcibly()
            } else {
                stdoutBytes = out
            }
            childExitCode = child.waitFor()
            stderrReader.join(500)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            interrupted = true
        } finally {
            timeout.cancel(false)
            toolProcess.compareAndSet(child, null)
            child.destroyForcibly()
            try { child.waitFor(500, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            for (pipe in listOf(child.inputStream, child.errorStream, child.outputStream)) {
                try { pipe.close() } catch (_: IOException) { /* Already disconnected. */ }
            }
        }
        val resolved = CliRunDiagnostic(
            manifestId = manifestId,
            stdinWriteError = stdinWriteError,
            stdoutOverflow = stdoutOverflow,
            stdoutReadFailed = stdoutReadFailed,
            outputLimitBytes = CompatScript.MAX_BYTES,
            exitCode = childExitCode,
            stderrBytes = stderrBytes,
            stdoutBytes = stdoutBytes,
            interrupted = interrupted,
            reaped = !child.isAlive,
        ).resolve()
        return result(resolved.exitCode, resolved.payload, reaped = resolved.reaped)
    }

    private fun readBounded(stream: java.io.InputStream, limit: Int): ByteArray? {
        val bytes = ByteArray(limit + 1)
        var size = 0
        while (size < bytes.size) {
            val n = stream.read(bytes, size, bytes.size - size)
            if (n < 0) break
            size += n
        }
        return if (size == bytes.size) null else bytes.copyOf(size)
    }

    private fun textData(bytes: ByteArray): Boolean =
        !bytes.contains(0) && bytes.toString(Charsets.UTF_8).toByteArray().contentEquals(bytes)

    // The broker cannot load DSOs. This separate process receives no
    // workspace handle, user path, environment or arbitrary argv.
    private fun runTool(loader: File, tool: LinuxApp, data: ByteArray): CompatProtocol.Reply {
        val started = System.nanoTime()
        fun result(code: Int, bytes: ByteArray, reaped: Boolean? = null) =
            CompatProtocol.Reply(code, bytes, (System.nanoTime() - started) / 1000, cwd, reaped)
        fun error(code: Int, text: String) = result(code, "${tool.command} · $text".toByteArray())
        val unavailable = "加载失败或无法确认运行限制，未发送数据。"
        val child = try {
            ProcessBuilder(loader.absolutePath, tool.command).directory(loader.parentFile)
                .apply { environment().clear() }.start()
        } catch (_: IOException) {
            return error(122, "无法启动随包加载器。")
        } catch (_: SecurityException) {
            return error(122, "系统拒绝启动加载器。")
        }
        toolProcess.set(child)
        val timeout = watchdog.schedule({ child.destroyForcibly() }, 5, TimeUnit.SECONDS)
        var restricted = false
        var exitCode = 122
        var payload = "${tool.command} · $unavailable".toByteArray()
        try {
            if (closed.get()) throw IOException("Session closed")
            val input = DataInputStream(child.inputStream)
            val marker = "restricted-v1\n".toByteArray()
            val header = ByteArray(marker.size)
            input.readFully(header)
            if (marker.contentEquals(header)) {
                restricted = true
                val sent = try {
                    child.outputStream.use { it.write(data) }
                    true
                } catch (_: IOException) {
                    false // Keep a real failure from the tool, but refuse a partial success.
                }
                val bytes = ByteArray(CompatScript.MAX_BYTES + 1)
                var size = 0
                while (size < bytes.size) {
                    val n = input.read(bytes, size, bytes.size - size)
                    if (n < 0) break
                    size += n
                }
                if (size == bytes.size) {
                    exitCode = 1
                    payload = "${tool.command} · 输出超过 64 KiB。".toByteArray()
                } else {
                    val code = child.waitFor()
                    when {
                        code !in 0..2 -> {
                            exitCode = 124
                            payload = "${tool.command} · 执行中断或超时。".toByteArray()
                        }
                        code == 0 && !sent -> {
                            exitCode = 1
                            payload = "${tool.command} · 输入未完整送达。".toByteArray()
                        }
                        code != 0 && size == 0 -> {
                            exitCode = code
                            payload = "${tool.command} · 输入无效或执行失败。".toByteArray()
                        }
                        else -> {
                            exitCode = code
                            payload = bytes.copyOf(size)
                        }
                    }
                }
            }
        } catch (_: IOException) {
            if (restricted) {
                exitCode = 1
                payload = "${tool.command} · 执行中断。".toByteArray()
            } else {
                exitCode = 122
                payload = "${tool.command} · $unavailable".toByteArray()
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            exitCode = 124
            payload = "${tool.command} · 执行中断。".toByteArray()
        } finally {
            timeout.cancel(false)
            toolProcess.compareAndSet(child, null)
            child.destroyForcibly()
            try { child.waitFor(500, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            // A broken pipe here must not disconnect the independent workspace.
            for (pipe in listOf(child.inputStream, child.errorStream, child.outputStream)) {
                try { pipe.close() } catch (_: IOException) { /* Already disconnected. */ }
            }
        }
        return result(exitCode, payload, reaped = !child.isAlive)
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
        toolProcess.getAndSet(null)?.destroyForcibly()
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

    class Reply(
        val exitCode: Int,
        val data: ByteArray,
        val elapsedUs: Long,
        val cwd: String,
        val reaped: Boolean? = null,
    ) {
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

    fun readHeader(input: DataInputStream, maxSuccessBytes: Int, magic: Int = input.readInt()): Header {
        if (magic != MAGIC) throw IOException("Unknown session protocol")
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

    fun readReply(input: DataInputStream, startNs: Long, magic: Int = input.readInt()): Reply {
        val header = readHeader(input, CompatFiles.LIMIT, magic)
        val bytes = ByteArray(header.size).also { input.readFully(it) }
        return Reply(header.code, bytes, (System.nanoTime() - startNs) / 1000, header.cwd)
    }

    /** OCT1 opts in to OCA1/OCC1 requests. Never accepted during startup, editor or project traffic. */
    fun command(
        bytes: ByteArray,
        input: DataInputStream,
        output: DataOutputStream,
        startNs: Long,
        cliStage: ((UpstreamCliApp, List<String>, ByteArray) -> Reply)? = null,
        stage: (LinuxApp, ByteArray, ByteArray) -> Reply,
    ): Reply {
        output.writeInt(0x4f435431)
        output.writeInt(bytes.size)
        output.write(bytes)
        output.flush()
        while (true) {
            val magic = input.readInt()
            val reply = when (magic) {
                0x4f434131 -> {
                    val id = input.readInt()
                    val arg = input.readInt()
                    val size = input.readInt()
                    if (id !in 1..32 || arg !in 0..4096 || size !in 0..CompatFiles.LIMIT)
                        throw IOException("Invalid application frame")
                    val tool = LinuxApp.named(ByteArray(id).also(input::readFully).toString(Charsets.US_ASCII))
                        ?: throw IOException("Unknown application")
                    if (tool.needsQuery != (arg > 0)) throw IOException("Invalid application argument")
                    stage(tool, ByteArray(arg).also(input::readFully), ByteArray(size).also(input::readFully))
                }
                0x4f434331 -> {
                    val handler = cliStage ?: throw IOException("Unexpected CLI application frame")
                    val id = input.readInt()
                    val argc = input.readInt()
                    val argvLen = input.readInt()
                    val size = input.readInt()
                    if (id !in 1..32 || argc !in 0..16 || argvLen !in 0..4096 ||
                        size !in 0..CompatFiles.LIMIT || (argc == 0) != (argvLen == 0)
                    ) {
                        throw IOException("Invalid CLI application frame")
                    }
                    val app = UpstreamCliApp.named(ByteArray(id).also(input::readFully).toString(Charsets.US_ASCII))
                        ?: throw IOException("Unknown CLI application")
                    val argvRaw = ByteArray(argvLen).also(input::readFully)
                    val args = parseNullSeparatedArgs(argvRaw, argc)
                        ?: throw IOException("Invalid CLI application arguments")
                    handler(app, args, ByteArray(size).also(input::readFully))
                }
                else -> return readReply(input, startNs, magic)
            }
            if (reply.exitCode !in 0..255 || reply.data.size > CompatFiles.LIMIT)
                throw IOException("Invalid application response")
            output.writeInt(reply.exitCode)
            output.writeInt(reply.data.size)
            output.write(reply.data)
            output.flush()
        }
    }

    private fun parseNullSeparatedArgs(raw: ByteArray, expectedCount: Int): List<String>? {
        if (expectedCount == 0) return if (raw.isEmpty()) emptyList() else null
        if (raw.isEmpty() || raw.last() != 0.toByte()) return null
        val out = ArrayList<String>(expectedCount)
        var start = 0
        for (i in raw.indices) {
            if (raw[i] == 0.toByte()) {
                val len = i - start
                if (len > 512) return null
                val slice = raw.copyOfRange(start, i)
                val decoded = slice.toString(Charsets.UTF_8)
                if (!decoded.toByteArray(Charsets.UTF_8).contentEquals(slice)) return null
                out.add(decoded)
                start = i + 1
            }
        }
        return out.takeIf { it.size == expectedCount && start == raw.size }
    }
}
