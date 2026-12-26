// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.compat

internal data class CompatCheckRequest(val json: Boolean, val output: String?) {
    companion object {
        fun parse(line: String, cwd: String): CompatCheckRequest? {
            val json = when (line.substringBefore('>').trimEnd()) {
                "apps --check" -> false
                "apps --check --json" -> true
                else -> return null
            }
            if ('>' !in line) return CompatCheckRequest(json, null)
            val target = line.substringAfter('>').trim()
            if (target.split('/').any { it.trim('\'', '"') == ".." }) return null
            if (UpstreamCliRequest.tokenize(target)?.size != 1) return null
            return CompatCheckRequest(json, CompatScript.resolvePath(target, cwd) ?: return null)
        }
    }
}

internal enum class CheckPhaseStatus(val wire: String) {
    PASS("pass"),
    FAIL("fail"),
    NOT_RUN("not_run"),
    PENDING_RUNTIME("pending_runtime"),
    NOT_APPLICABLE("not_applicable"),
}

internal data class CompatCheckEntry(
    val id: String,
    val command: String,
    val kind: String,
    val dependencies: List<String>,
    val dependencyStatus: CheckPhaseStatus,
    val executionStatus: CheckPhaseStatus,
    val outputStatus: CheckPhaseStatus,
    val interactiveStatus: CheckPhaseStatus,
    val reapStatus: CheckPhaseStatus,
    val roundtripCompressStatus: CheckPhaseStatus = CheckPhaseStatus.NOT_APPLICABLE,
    val roundtripDecompressStatus: CheckPhaseStatus = CheckPhaseStatus.NOT_APPLICABLE,
    val passed: Boolean,
    val statusText: String,
) {
    fun formatTextLine(): String =
        "$command [$kind] · $statusText · dep=${dependencyStatus.wire} exec=${executionStatus.wire} " +
            "out=${outputStatus.wire} interactive=${interactiveStatus.wire} reap=${reapStatus.wire} · " +
            dependencies.joinToString(" + ")
}

internal data class CompatCheckReport(val entries: List<CompatCheckEntry>) {
    val exitCode: Int get() = if (entries.all { it.passed }) 0 else 1

    fun formatText(): String {
        val depPassed = entries.count { it.dependencyStatus == CheckPhaseStatus.PASS }
        val execPassed = entries.count { it.executionStatus == CheckPhaseStatus.PASS }
        val outPassed = entries.count { it.outputStatus == CheckPhaseStatus.PASS }
        val reapPassed = entries.count { it.reapStatus == CheckPhaseStatus.PASS }
        val interactivePending = entries.count { it.interactiveStatus == CheckPhaseStatus.PENDING_RUNTIME }
        val failed = entries.count { !it.passed }
        return buildString {
            appendLine("ARM64 Linux · manifest/v1、16KB 对齐、PT_INTERP、动态库、seccomp、输出与回收")
            appendLine("摘要: 总计 ${entries.size} · 失败 $failed · 依赖通过 $depPassed · 执行通过 $execPassed · 输出通过 $outPassed · 回收通过 $reapPassed · 待交互验收 $interactivePending")
            for (entry in entries) appendLine(entry.formatTextLine())
        }.trimEnd()
    }

    fun formatJson(): String = buildString {
        val passed = entries.count { it.passed }
        val failed = entries.size - passed
        val depPassed = entries.count { it.dependencyStatus == CheckPhaseStatus.PASS }
        val execPassed = entries.count { it.executionStatus == CheckPhaseStatus.PASS }
        val outPassed = entries.count { it.outputStatus == CheckPhaseStatus.PASS }
        val reapPassed = entries.count { it.reapStatus == CheckPhaseStatus.PASS }
        val interactivePending = entries.count { it.interactiveStatus == CheckPhaseStatus.PENDING_RUNTIME }
        append("{\"schema\":\"orchestella.compat.check/v1\",\"exit_code\":").append(exitCode)
        append(",\"summary\":{\"total\":").append(entries.size)
        append(",\"passed\":").append(passed)
        append(",\"failed\":").append(failed)
        append(",\"dependency_passed\":").append(depPassed)
        append(",\"execution_passed\":").append(execPassed)
        append(",\"output_passed\":").append(outPassed)
        append(",\"reap_passed\":").append(reapPassed)
        append(",\"interactive_pending\":").append(interactivePending)
        append("},\"entries\":[")
        entries.forEachIndexed { index, e ->
            if (index > 0) append(',')
            append("{\"id\":").append(jsonString(e.id))
            append(",\"command\":").append(jsonString(e.command))
            append(",\"kind\":").append(jsonString(e.kind))
            append(",\"ok\":").append(e.passed)
            append(",\"status\":").append(jsonString(e.statusText))
            append(",\"dependency\":").append(jsonString(e.dependencyStatus.wire))
            append(",\"execution\":").append(jsonString(e.executionStatus.wire))
            append(",\"output\":").append(jsonString(e.outputStatus.wire))
            append(",\"interactive\":").append(jsonString(e.interactiveStatus.wire))
            append(",\"reap\":").append(jsonString(e.reapStatus.wire))
            append(",\"roundtrip_compress\":").append(jsonString(e.roundtripCompressStatus.wire))
            append(",\"roundtrip_decompress\":").append(jsonString(e.roundtripDecompressStatus.wire))
            append(",\"dependencies\":[")
            e.dependencies.forEachIndexed { dIndex, dep ->
                if (dIndex > 0) append(',')
                append(jsonString(dep))
            }
            append("]}")
        }
        append("]}")
    }
}

internal object CompatCheckEvaluator {
    private fun reapStatus(reaped: Boolean?) = when (reaped) {
        true -> CheckPhaseStatus.PASS
        false -> CheckPhaseStatus.FAIL
        null -> CheckPhaseStatus.NOT_RUN
    }

    fun evaluateFramed(
        id: String,
        command: String,
        dependencies: List<String>,
        responseExitCode: Int,
        responseMessage: String,
        outputMatched: Boolean,
        childReaped: Boolean? = true,
    ): CompatCheckEntry {
        val execOk = responseExitCode == 0
        val outStatus = when {
            !execOk -> CheckPhaseStatus.NOT_RUN
            outputMatched -> CheckPhaseStatus.PASS
            else -> CheckPhaseStatus.FAIL
        }
        val ok = execOk && outputMatched && childReaped == true
        val status = when {
            !execOk -> "运行失败($responseExitCode): ${responseMessage.ifEmpty { "无输出" }}"
            !outputMatched -> "结果不符"
            childReaped == null -> "未启动子进程"
            !childReaped -> "回收失败（子进程未退出）"
            else -> "通过"
        }
        return CompatCheckEntry(
            id = id,
            command = command,
            kind = LinuxAppKind.FRAMED_V1.wireName,
            dependencies = dependencies,
            dependencyStatus = CheckPhaseStatus.PASS,
            executionStatus = if (execOk) CheckPhaseStatus.PASS else CheckPhaseStatus.FAIL,
            outputStatus = outStatus,
            interactiveStatus = CheckPhaseStatus.NOT_APPLICABLE,
            reapStatus = reapStatus(childReaped),
            passed = ok,
            statusText = status,
        )
    }

    fun evaluateDependencyFailure(
        id: String,
        command: String,
        kind: LinuxAppKind,
        message: String,
    ): CompatCheckEntry = CompatCheckEntry(
        id = id,
        command = command,
        kind = kind.wireName,
        dependencies = emptyList(),
        dependencyStatus = CheckPhaseStatus.FAIL,
        executionStatus = CheckPhaseStatus.NOT_RUN,
        outputStatus = CheckPhaseStatus.NOT_RUN,
        interactiveStatus = if (kind == LinuxAppKind.WAYLAND_CLIENT_V1) {
            CheckPhaseStatus.PENDING_RUNTIME
        } else {
            CheckPhaseStatus.NOT_APPLICABLE
        },
        reapStatus = CheckPhaseStatus.NOT_RUN,
        passed = false,
        statusText = "依赖校验失败: $message",
    )

    fun evaluateCli(
        id: String,
        command: String,
        dependencies: List<String>,
        ldCheckCode: Int,
        runCode: Int,
        runMessage: String,
        runMatched: Boolean,
        deniedOk: Boolean,
        roundtripRequired: Boolean = false,
        compressCode: Int? = null,
        compressValidGzip: Boolean = false,
        decompressCode: Int? = null,
        decompressMatched: Boolean = false,
        allReaped: Boolean? = true,
    ): CompatCheckEntry {
        val depOk = ldCheckCode == 0
        val compressStatus = when {
            !roundtripRequired -> CheckPhaseStatus.NOT_APPLICABLE
            !depOk || runCode != 0 || !runMatched || !deniedOk -> CheckPhaseStatus.NOT_RUN
            compressCode == 0 && compressValidGzip -> CheckPhaseStatus.PASS
            else -> CheckPhaseStatus.FAIL
        }
        val decompressStatus = when {
            !roundtripRequired -> CheckPhaseStatus.NOT_APPLICABLE
            compressStatus != CheckPhaseStatus.PASS -> CheckPhaseStatus.NOT_RUN
            decompressCode == 0 && decompressMatched -> CheckPhaseStatus.PASS
            else -> CheckPhaseStatus.FAIL
        }
        val roundtripOk = !roundtripRequired ||
            (compressStatus == CheckPhaseStatus.PASS && decompressStatus == CheckPhaseStatus.PASS)
        val execStatus = when {
            !depOk -> CheckPhaseStatus.NOT_RUN
            runCode != 0 -> CheckPhaseStatus.FAIL
            runMatched && !deniedOk -> CheckPhaseStatus.FAIL
            roundtripRequired && runMatched && deniedOk && compressCode != 0 -> CheckPhaseStatus.FAIL
            roundtripRequired && compressStatus == CheckPhaseStatus.PASS && decompressCode != 0 -> CheckPhaseStatus.FAIL
            else -> CheckPhaseStatus.PASS
        }
        val outputStatus = when {
            !depOk || runCode != 0 -> CheckPhaseStatus.NOT_RUN
            !runMatched -> CheckPhaseStatus.FAIL
            !deniedOk -> CheckPhaseStatus.PASS
            !roundtripRequired -> CheckPhaseStatus.PASS
            compressCode != 0 -> CheckPhaseStatus.NOT_RUN
            !compressValidGzip -> CheckPhaseStatus.FAIL
            decompressCode != 0 -> CheckPhaseStatus.NOT_RUN
            !decompressMatched -> CheckPhaseStatus.FAIL
            else -> CheckPhaseStatus.PASS
        }
        val ok = depOk && runCode == 0 && runMatched && deniedOk && roundtripOk && allReaped == true
        val status = when {
            !depOk -> "加载器自检失败($ldCheckCode)"
            runCode != 0 -> "运行失败($runCode): ${runMessage.ifEmpty { "无输出" }}"
            !runMatched -> "结果不符"
            !deniedOk -> "seccomp 拒绝校验失败"
            roundtripRequired && compressCode != 0 -> "往返压缩失败(${compressCode ?: -1})"
            roundtripRequired && !compressValidGzip -> "往返压缩输出非有效 gzip"
            roundtripRequired && decompressCode != 0 -> "往返解压失败(${decompressCode ?: -1})"
            roundtripRequired && !decompressMatched -> "往返解压结果不符"
            allReaped == null -> "未启动子进程"
            !allReaped -> "子进程回收失败"
            else -> "通过 (PT_INTERP + seccomp)"
        }
        return CompatCheckEntry(
            id = id,
            command = command,
            kind = LinuxAppKind.ELF_CLI_V1.wireName,
            dependencies = dependencies,
            dependencyStatus = if (depOk) CheckPhaseStatus.PASS else CheckPhaseStatus.FAIL,
            executionStatus = execStatus,
            outputStatus = outputStatus,
            interactiveStatus = CheckPhaseStatus.NOT_APPLICABLE,
            reapStatus = reapStatus(allReaped),
            roundtripCompressStatus = compressStatus,
            roundtripDecompressStatus = decompressStatus,
            passed = ok,
            statusText = status,
        )
    }

    fun evaluateWayland(
        id: String,
        command: String,
        dependencies: List<String>,
        ldCheckCode: Int,
        childReaped: Boolean? = true,
    ): CompatCheckEntry {
        val depOk = ldCheckCode == 0
        val ok = depOk && childReaped == true
        val status = when {
            !depOk -> "加载器自检失败($ldCheckCode)"
            childReaped == null -> "未启动加载器自检子进程"
            !childReaped -> "加载器自检子进程回收失败"
            else -> "依赖与加载器通过（运行时需启动 $command 验收交互）"
        }
        return CompatCheckEntry(
            id = id,
            command = command,
            kind = LinuxAppKind.WAYLAND_CLIENT_V1.wireName,
            dependencies = dependencies,
            dependencyStatus = if (depOk) CheckPhaseStatus.PASS else CheckPhaseStatus.FAIL,
            executionStatus = CheckPhaseStatus.NOT_RUN,
            outputStatus = CheckPhaseStatus.NOT_RUN,
            interactiveStatus = CheckPhaseStatus.PENDING_RUNTIME,
            reapStatus = reapStatus(childReaped),
            passed = ok,
            statusText = status,
        )
    }
}

private fun jsonString(value: String): String = buildString(value.length + 2) {
    append('"')
    for (ch in value) {
        when (ch) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch < ' ') append(String.format("\\u%04x", ch.code)) else append(ch)
        }
    }
    append('"')
}
