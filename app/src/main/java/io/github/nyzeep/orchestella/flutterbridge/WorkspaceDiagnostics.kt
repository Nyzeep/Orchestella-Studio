package io.github.nyzeep.orchestella.flutterbridge

/** Stable bridge codes double as the only operation names allowed in shared reports. */
internal enum class WorkspaceFailure(val copy: String, val retryable: Boolean = false) {
    INSTANCE_LIST_FAILED("无法读取实例列表，请刷新后重试"),
    START_EXCEPTION("启动请求未确认，请刷新实例状态后再试", true),
    RESTART_EXCEPTION("重启请求未确认，请刷新实例状态后再试", true),
    CLONE_FAILED("克隆实例失败，请确认已关机且存储空间充足", true),
    DELETE_FAILED("删除实例失败，请先刷新列表并核对实例状态"),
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

/** Logcat and the guest console may contain arbitrary user text. Never share raw lines, tags or IDs. */
internal object WorkspaceLogSummary {
    private val codes = WorkspaceFailure.entries.map { it.name }.toSet() +
        FlutterHostErrorCopy.Operation.entries.map { it.defaultOuterCode } + "RECENTS_IO"
    private val types = setOf(
        "IOException", "SecurityException", "IllegalStateException", "IllegalArgumentException",
        "FileNotFoundException", "NoSuchFileException", "SocketTimeoutException", "TimeoutException",
        "InterruptedException", "InterruptedIOException", "ZipException", "EOFException",
    )
    private val diagnostic = Regex(
        """ failed \[code=([A-Z_]{1,64})(?:, detail=[A-Z0-9_]{1,96})?]: ([A-Za-z]{1,64}(?: <- [A-Za-z]{1,64}){0,5})$""",
    )

    fun share(snapshot: LogSnapshotData): String = buildString {
        val entries = snapshot.entries
        append("共 ${entries.size} 行日志，已省略原文")
        for (level in listOf("E", "W", "I", "D")) {
            append(" · $level ${entries.count { it.level == level }}")
        }
        if (snapshot.kind == "app") {
            val failures = entries.mapNotNull { entry ->
                val match = diagnostic.find(entry.message) ?: return@mapNotNull null
                val code = match.groupValues[1].takeIf { it in codes } ?: return@mapNotNull null
                val type = match.groupValues[2].split(" <- ").lastOrNull { it in types } ?: "Throwable"
                "$code · $type"
            }
            failures.groupingBy { it }.eachCount().forEach { (failure, count) ->
                append("\n$failure × $count")
            }
        }
    }
}
