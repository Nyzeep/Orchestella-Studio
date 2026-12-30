package io.github.nyzeep.orchestella.flutterbridge

/** Stable bridge codes double as the only operation names allowed in shared reports. */
internal enum class WorkspaceFailure(val copy: String, val retryable: Boolean = false) {
    INSTANCE_LIST_FAILED("无法读取实例列表，请刷新后重试"),
    START_EXCEPTION("启动请求未确认，请刷新实例状态后再试", true),
    RESTART_EXCEPTION("重启请求未确认，请刷新实例状态后再试", true),
    CLONE_FAILED("克隆实例失败，请确认已关机且存储空间充足", true),
    DELETE_FAILED("未完成删除。请确认实例已停止、组件维护已结束，并核对磁盘和备份。"),
    HARDWARE_UPDATE_REJECTED("无法更新硬件配额，请确认实例已关机并检查可用资源"),
    EDITOR_LAUNCH_FAILED("无法打开本地编辑器，请返回工作站重试", true),
    SSH_SAVE_FAILED("保存 SSH 配置失败，请检查配置后重试"),
    SSH_DELETE_FAILED("删除 SSH 配置失败，请刷新后重试"),
    PORT_FORWARD_ADD_FAILED("添加端口转发规则失败，请检查端口和实例状态"),
    PORT_FORWARD_TOGGLE_FAILED("切换端口转发状态失败，请刷新后重试", true),
    PORT_FORWARD_DELETE_FAILED("删除端口转发规则失败，请刷新后重试", true),
    CONSOLE_READ_FAILED("读取 Linux 控制台日志失败，请检查实例状态"),
    LOGCAT_READ_FAILED("无法读取应用日志，请检查系统权限"),
    LOG_CLEAR_FAILED("清空日志失败，请检查权限后重试"),
    LOG_EXPORT_FAILED("分享日志失败，请检查是否有可用的分享应用"),
    BATTERY_SETTINGS_OPEN_FAILED("无法打开电池优化设置，请从系统设置中查看"),
    BOOT_AUTO_START_UPDATE_FAILED("无法更新实例开机自启状态，请刷新后重试"),
    WATCHDOG_UPDATE_FAILED("无法更新崩溃看门狗状态，请刷新后重试"),
    ARCHIVE_LAUNCH_FAILED("无法打开系统文档选择器，请检查系统文件应用"),
    ARCHIVE_REFRESH_FAILED("备份已导入，请先刷新列表核对实例"),
    RESET_STOPPED_FAILED("无法复位离线实例状态，请刷新后再试", true),
    ;

    fun logLine(error: Throwable) = "$name failed [code=$name]: ${FlutterHostErrorCopy.buildDiagnosticDetail(error)}"

    fun outcome() = HostActionOutcome(false, errorCode = name, message = copy, retryable = retryable)
}

/** Fail through Pigeon's typed error envelope instead of fabricating a log row. */
internal fun readWorkspaceLog(kind: String, warn: (String) -> Unit, read: () -> String): String {
    try {
        return read()
    } catch (error: Exception) {
        if (error is InterruptedException) Thread.currentThread().interrupt()
        val issue = if (kind == "app") WorkspaceFailure.LOGCAT_READ_FAILED else WorkspaceFailure.CONSOLE_READ_FAILED
        warn(issue.logLine(error))
        throw OrchestellaBridgeException(issue.name, issue.copy)
    }
}

/** Logcat and the guest console may contain arbitrary user text. Never share raw lines, tags or IDs. */
internal object WorkspaceLogSummary {
    private val codes = WorkspaceFailure.entries.map { it.name }.toSet() + "RECENTS_IO"
    private val types = setOf(
        "IOException", "SecurityException", "IllegalStateException", "IllegalArgumentException",
        "FileNotFoundException", "NoSuchFileException", "SocketTimeoutException", "TimeoutException",
        "InterruptedException", "InterruptedIOException", "ZipException", "EOFException", "ControlFailure",
        "Blocked", "RuntimeException", "UnsupportedOperationException", "ActivityNotFoundException",
        "NoSuchAlgorithmException",
    )
    private val diagnostic = Regex(
        """(?:[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{3} W/""" +
            """(?:OrchestellaFlutter|FlutterLifecycle|AndroidWorkspaceHostPort)\s*\(\s*\d+\): )?""" +
            """([A-Z_]{1,64}) failed \[code=([A-Z_]{1,64})(?:, detail=([A-Z0-9_]{1,96}))?\]: ([A-Za-z]{1,64}(?: <- [A-Za-z]{1,64}){0,5})""",
    )
    // Match whole, allowlisted operation/code/detail combinations. Treat arbitrary
    // console text, unknown tags and even well-shaped unrecognized codes as data.
    private val details = mapOf(
        "IMPORT_FAILED" to setOf(
            "IMPORT_FAILED", "ARCHIVE_INSPECT_FAILED", "IMPORT_TIMEOUT", "IMPORT_INTERRUPTED",
            "ARCHIVE_SPACE_FULL", "ARCHIVE_TRUNCATED", "ARCHIVE_NOT_ZIP", "ARCHIVE_HEADER_CORRUPT",
            "ARCHIVE_UNSUPPORTED_METHOD", "ARCHIVE_EOF", "ARCHIVE_CHECKSUM_MISMATCH", "ARCHIVE_MISSING_ENTRY",
            "ARCHIVE_DUPLICATE_ENTRY", "ARCHIVE_ENTRY_UNSAFE", "ARCHIVE_ENTRY_TOO_LARGE",
            "ARCHIVE_METADATA_INVALID", "ARCHIVE_MIGRATION_NO_QEMU", "ARCHIVE_MIGRATION_REJECTED",
            "ARCHIVE_POLICY_REFUSED", "ARCHIVE_TARGET_EXISTS", "ARCHIVE_INSTANCE_EXISTS",
            "ARCHIVE_INVALID_INSTANCE_ID", "ARCHIVE_VOLUME_MISSING", "ARCHIVE_INSTANCE_NOT_FOUND",
            "ARCHIVE_CRYPTO_UNAVAILABLE", "ARCHIVE_CORRUPT_ZIP", "SAF_TREE_UNSUPPORTED",
            "SAF_READ_OPEN_FAILED", "SAF_READ_PERMISSION_DENIED", "SAF_NOT_FOUND", "SAF_UNSUPPORTED",
        ) + io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract.PreflightCode.values().map { "ARCHIVE_POLICY_${it.name}" },
        "EXPORT_FAILED" to setOf(
            "EXPORT_FAILED", "EXPORT_TIMEOUT", "EXPORT_INTERRUPTED", "EXPORT_SPACE_FULL",
            "EXPORT_INSTANCE_PROVISIONING", "EXPORT_INSTANCE_RUNNING", "ARCHIVE_INSTANCE_NOT_FOUND",
            "ARCHIVE_VOLUME_MISSING", "ARCHIVE_CRYPTO_UNAVAILABLE", "SAF_TREE_UNSUPPORTED",
            "SAF_CREATE_FAILED", "SAF_WRITE_OPEN_FAILED", "SAF_WRITE_PERMISSION_DENIED", "SAF_NOT_FOUND",
            "SAF_UNSUPPORTED",
        ),
        "COLD_BACKUP_BLOCKED" to setOf(
            "COLD_BACKUP_BLOCKED", "EXPORT_INSTANCE_NOT_FOUND", "EXPORT_INSTANCE_PROVISIONING",
            "EXPORT_INSTANCE_RUNNING", "EXPORT_PERMISSION_DENIED", "EXPORT_STATE_READ_FAILED",
        ),
        "STOP_FAILED" to setOf(
            "STOP_FAILED", "STOP_PERMISSION_DENIED", "STOP_TIMEOUT", "STOP_INTERRUPTED", "STOP_INVALID_STATE",
            "STOP_ARCH_BUSY", "STOP_ARCH_RECOVERY", "STOP_ARCH_UNCONFIRMED", "STOP_IO",
        ),
        "PICKER_LAUNCH_FAILED" to setOf(
            "WALLPAPER_LAUNCH_FAILED", "WALLPAPER_UNAVAILABLE", "WALLPAPER_PERMISSION_DENIED",
            "WALLPAPER_STATE_INVALID",
        ),
        "IMPORT_CANCELLED" to setOf(
            "IMPORT_CANCELLED",
        ),
        "EXPORT_CANCELLED" to setOf(
            "EXPORT_CANCELLED",
        ),
    )

    private fun group(line: String): String? {
        val (operation, code, detail, chain) = diagnostic.matchEntire(line)?.destructured ?: return null
        val expected = when (code) {
            "IMPORT_FAILED" -> operation == "IMPORT" || operation == "IMPORT_INSPECT"
            "EXPORT_FAILED" -> operation == "EXPORT"
            "COLD_BACKUP_BLOCKED" -> operation == "EXPORT_PRECHECK"
            "STOP_FAILED" -> operation == "STOP_INSTANCE"
            "PICKER_LAUNCH_FAILED" -> operation == "WALLPAPER_PICKER"
            "IMPORT_CANCELLED" -> operation == "IMPORT" || operation == "IMPORT_INSPECT"
            "EXPORT_CANCELLED" -> operation == "EXPORT"
            else -> operation == code && code in codes && detail.isEmpty()
        }
        if (!expected || (code in details && detail !in details.getValue(code))) return null
        val causes = chain.split(" <- ")
        if (causes.any { it !in types }) return null
        return listOf(code, detail, causes.last()).filter(String::isNotEmpty).distinct().joinToString(" · ")
    }

    fun share(snapshot: LogSnapshotData): String = buildString {
        val entries = snapshot.entries
        append("共 ${entries.size} 行日志，已省略原文")
        for (level in listOf("E", "W", "I", "D")) {
            append(" · $level ${entries.count { it.level == level }}")
        }
        if (snapshot.kind == "app") {
            val failures = entries.mapNotNull { group(it.message) }
            failures.groupingBy { it }.eachCount().forEach { (failure, count) ->
                append("\n$failure × $count")
            }
        }
    }
}
