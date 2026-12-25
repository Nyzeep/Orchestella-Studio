// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.compat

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
    val interactiveStatus: CheckPhaseStatus,
    val roundtripCompressStatus: CheckPhaseStatus = CheckPhaseStatus.NOT_APPLICABLE,
    val roundtripDecompressStatus: CheckPhaseStatus = CheckPhaseStatus.NOT_APPLICABLE,
    val passed: Boolean,
    val statusText: String,
) {
    fun formatTextLine(): String =
        "$command [$kind] · $statusText · dep=${dependencyStatus.wire} exec=${executionStatus.wire} " +
            "interactive=${interactiveStatus.wire} · ${dependencies.joinToString(" + ")}"
}

internal data class CompatCheckReport(val entries: List<CompatCheckEntry>) {
    val exitCode: Int get() = if (entries.all { it.passed }) 0 else 1

    fun formatText(): String {
        val depPassed = entries.count { it.dependencyStatus == CheckPhaseStatus.PASS }
        val execPassed = entries.count { it.executionStatus == CheckPhaseStatus.PASS }
        val interactivePending = entries.count { it.interactiveStatus == CheckPhaseStatus.PENDING_RUNTIME }
        val failed = entries.count { !it.passed }
        return buildString {
            appendLine("ARM64 Linux · manifest/v1、16KB 对齐、PT_INTERP、动态库、seccomp 与输出")
            appendLine("摘要: 总计 ${entries.size} · 失败 $failed · 依赖通过 $depPassed · 执行通过 $execPassed · 待交互验收 $interactivePending")
            for (entry in entries) appendLine(entry.formatTextLine())
        }.trimEnd()
    }

    fun formatJson(): String = buildString {
        val passed = entries.count { it.passed }
        val failed = entries.size - passed
        val depPassed = entries.count { it.dependencyStatus == CheckPhaseStatus.PASS }
        val execPassed = entries.count { it.executionStatus == CheckPhaseStatus.PASS }
        val interactivePending = entries.count { it.interactiveStatus == CheckPhaseStatus.PENDING_RUNTIME }
        append("{\"schema\":\"orchestella.compat.check/v1\",\"exit_code\":").append(exitCode)
        append(",\"summary\":{\"total\":").append(entries.size)
        append(",\"passed\":").append(passed)
        append(",\"failed\":").append(failed)
        append(",\"dependency_passed\":").append(depPassed)
        append(",\"execution_passed\":").append(execPassed)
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
            append(",\"interactive\":").append(jsonString(e.interactiveStatus.wire))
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
    fun evaluateFramed(
        id: String,
        command: String,
        dependencies: List<String>,
        responseExitCode: Int,
        responseMessage: String,
        outputMatched: Boolean,
    ): CompatCheckEntry {
        val ok = responseExitCode == 0 && outputMatched
        val status = when {
            responseExitCode != 0 -> "运行失败($responseExitCode): ${responseMessage.ifEmpty { "无输出" }}"
            !outputMatched -> "结果不符"
            else -> "通过"
        }
        return CompatCheckEntry(
            id = id,
            command = command,
            kind = LinuxAppKind.FRAMED_V1.wireName,
            dependencies = dependencies,
            dependencyStatus = CheckPhaseStatus.PASS,
            executionStatus = if (ok) CheckPhaseStatus.PASS else CheckPhaseStatus.FAIL,
            interactiveStatus = CheckPhaseStatus.NOT_APPLICABLE,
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
        interactiveStatus = if (kind == LinuxAppKind.WAYLAND_CLIENT_V1) {
            CheckPhaseStatus.PENDING_RUNTIME
        } else {
            CheckPhaseStatus.NOT_APPLICABLE
        },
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
        val ok = depOk && runCode == 0 && runMatched && deniedOk && roundtripOk
        val status = when {
            !depOk -> "加载器自检失败($ldCheckCode)"
            runCode != 0 -> "运行失败($runCode): ${runMessage.ifEmpty { "无输出" }}"
            !runMatched -> "结果不符"
            !deniedOk -> "seccomp 拒绝校验失败"
            roundtripRequired && compressCode != 0 -> "往返压缩失败(${compressCode ?: -1})"
            roundtripRequired && !compressValidGzip -> "往返压缩输出非有效 gzip"
            roundtripRequired && decompressCode != 0 -> "往返解压失败(${decompressCode ?: -1})"
            roundtripRequired && !decompressMatched -> "往返解压结果不符"
            else -> "通过 (PT_INTERP + seccomp)"
        }
        val execStatus = when {
            !depOk -> CheckPhaseStatus.NOT_RUN
            runCode == 0 && runMatched && deniedOk && roundtripOk -> CheckPhaseStatus.PASS
            else -> CheckPhaseStatus.FAIL
        }
        return CompatCheckEntry(
            id = id,
            command = command,
            kind = LinuxAppKind.ELF_CLI_V1.wireName,
            dependencies = dependencies,
            dependencyStatus = if (depOk) CheckPhaseStatus.PASS else CheckPhaseStatus.FAIL,
            executionStatus = execStatus,
            interactiveStatus = CheckPhaseStatus.NOT_APPLICABLE,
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
    ): CompatCheckEntry {
        val depOk = ldCheckCode == 0
        return CompatCheckEntry(
            id = id,
            command = command,
            kind = LinuxAppKind.WAYLAND_CLIENT_V1.wireName,
            dependencies = dependencies,
            dependencyStatus = if (depOk) CheckPhaseStatus.PASS else CheckPhaseStatus.FAIL,
            executionStatus = CheckPhaseStatus.NOT_RUN,
            interactiveStatus = CheckPhaseStatus.PENDING_RUNTIME,
            passed = depOk,
            statusText = if (depOk) {
                "依赖与加载器通过（运行时需启动 $command 验收交互）"
            } else {
                "加载器自检失败($ldCheckCode)"
            },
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
