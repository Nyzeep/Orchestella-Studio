package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.ArchPowerGuard
import io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract
import io.github.nyzeep.orchestella.runtime.instance.InstanceStorageManager.ImportSpaceException
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.file.NoSuchFileException
import java.security.NoSuchAlgorithmException
import java.util.concurrent.TimeoutException
import java.util.zip.ZipException

/**
 * Pure JVM error mapper for Flutter host bridge surfaces (backup import/export,
 * wallpaper picker, instance stop, and recent-instances channel).
 *
 * Keeps lower-level Java storage/SAF exception contracts intact for existing
 * contract tests while ensuring user-facing surfaces receive natural Simplified
 * Chinese copy with an actionable next step and a sanitized diagnostic code.
 * Raw exception messages, SAF URIs, and private filesystem paths are NEVER
 * forwarded into user-facing text. Only codes and exception types are logged.
 */
internal object FlutterHostErrorCopy {

    enum class Operation(
        val defaultOuterCode: String,
        val defaultDetailCode: String,
        val defaultHeadline: String,
        val defaultNextStep: String,
        val defaultRetryable: Boolean,
    ) {
        EXPORT(
            defaultOuterCode = "EXPORT_FAILED",
            defaultDetailCode = "EXPORT_FAILED",
            defaultHeadline = "实例冷备份导出失败",
            defaultNextStep = "请确认目标位置可写且空间充足后重试",
            defaultRetryable = true,
        ),
        EXPORT_PRECHECK(
            defaultOuterCode = "COLD_BACKUP_BLOCKED",
            defaultDetailCode = "COLD_BACKUP_BLOCKED",
            defaultHeadline = "当前实例暂不可导出冷备份",
            defaultNextStep = "请先完全关机后再试",
            defaultRetryable = false,
        ),
        IMPORT_INSPECT(
            defaultOuterCode = "IMPORT_FAILED",
            defaultDetailCode = "ARCHIVE_INSPECT_FAILED",
            defaultHeadline = "无法核对备份归档",
            defaultNextStep = "请确认所选文件是完整的应用备份 ZIP 后重试",
            defaultRetryable = true,
        ),
        IMPORT(
            defaultOuterCode = "IMPORT_FAILED",
            defaultDetailCode = "IMPORT_FAILED",
            defaultHeadline = "导入实例归档失败",
            defaultNextStep = "请确认备份文件完整且存储空间充足后重试",
            defaultRetryable = true,
        ),
        WALLPAPER_PICKER(
            defaultOuterCode = "PICKER_LAUNCH_FAILED",
            defaultDetailCode = "WALLPAPER_LAUNCH_FAILED",
            defaultHeadline = "无法打开系统图片选择器",
            defaultNextStep = "请稍后重试或检查系统文件选择器是否可用",
            defaultRetryable = true,
        ),
        STOP_INSTANCE(
            defaultOuterCode = "STOP_FAILED",
            defaultDetailCode = "STOP_FAILED",
            defaultHeadline = "停止实例失败",
            defaultNextStep = "请返回工作站确认实例状态后重试",
            defaultRetryable = true,
        ),
    }

    data class MappedError(
        val operation: Operation,
        val code: String,
        val detailCode: String,
        val headline: String,
        val nextStep: String,
        val retryable: Boolean,
        val isCancelled: Boolean,
        val diagnosticDetail: String,
    ) {
        val userMessage: String
            get() = if (isCancelled) {
                headline
            } else {
                "$headline，$nextStep（错误码：$detailCode）"
            }

        fun logLine(): String =
            "${operation.name} failed [code=$code, detail=$detailCode]: $diagnosticDetail"
    }

    private val PREFLIGHT_CODE_PATTERN = Regex("\\[([A-Z][A-Z0-9_]{2,63})]")
    private const val MAX_CAUSE_DEPTH = 6

    @JvmStatic
    fun map(operation: Operation, error: Throwable?): MappedError {
        if (error == null) return defaultError(operation, "null")
        val causes = causeChain(error)
        val diagnostic = diagnosticTypes(causes)
        val rawMessages = causes.mapNotNull { it.message?.trim()?.takeIf(String::isNotEmpty) }

        return when (operation) {
            Operation.WALLPAPER_PICKER -> mapWallpaperError(causes, diagnostic)
            Operation.STOP_INSTANCE -> mapStopError(causes, diagnostic)
            Operation.EXPORT_PRECHECK -> mapExportPrecheckError(causes, rawMessages, diagnostic)
            Operation.EXPORT -> mapArchiveError(operation, causes, rawMessages, diagnostic)
            Operation.IMPORT_INSPECT -> mapArchiveError(operation, causes, rawMessages, diagnostic)
            Operation.IMPORT -> mapArchiveError(operation, causes, rawMessages, diagnostic)
        }
    }

    @JvmStatic
    fun recentsErrorMessage(code: String): String = when (code) {
        "BAD_RECENTS" -> "最近实例列表格式无效，请重试"
        "RECENTS_WRITE" -> "无法保存最近实例列表，请检查存储空间后重试"
        "RECENTS_IO" -> "暂时无法读取最近实例列表，请稍后重试"
        else -> "最近实例列表暂不可用，请稍后重试"
    }

    @JvmStatic
    fun recentsLogLine(error: Throwable?): String =
        "RECENTS_IO failed [code=RECENTS_IO]: ${buildDiagnosticDetail(error)}"

    private fun List<Throwable>.timedOut() = any { it is TimeoutException || it is SocketTimeoutException }

    private fun List<Throwable>.interrupted() = any { it is InterruptedIOException || it is InterruptedException }

    private fun mapWallpaperError(causes: List<Throwable>, diagnostic: String): MappedError {
        val op = Operation.WALLPAPER_PICKER
        return when {
            causes.any { it.javaClass.name == "android.content.ActivityNotFoundException" } ->
                MappedError(
                    operation = op,
                    code = op.defaultOuterCode,
                    detailCode = "WALLPAPER_UNAVAILABLE",
                    headline = "未找到可用的系统图片选择器",
                    nextStep = "请检查系统文件选择器是否已启用后重试",
                    retryable = true,
                    isCancelled = false,
                    diagnosticDetail = diagnostic,
                )
            causes.any { it is SecurityException } ->
                MappedError(
                    operation = op,
                    code = op.defaultOuterCode,
                    detailCode = "WALLPAPER_PERMISSION_DENIED",
                    headline = "系统未允许打开图片选择器",
                    nextStep = "请检查应用权限设置后重试",
                    retryable = false,
                    isCancelled = false,
                    diagnosticDetail = diagnostic,
                )
            causes.any { it is IllegalStateException } ->
                MappedError(
                    operation = op,
                    code = op.defaultOuterCode,
                    detailCode = "WALLPAPER_STATE_INVALID",
                    headline = "当前页面状态无法打开图片选择器",
                    nextStep = "请返回工作站页面后再试",
                    retryable = true,
                    isCancelled = false,
                    diagnosticDetail = diagnostic,
                )
            else -> defaultError(op, diagnostic)
        }
    }

    internal fun archBlockReason(blocked: ArchPowerGuard.Blocked): String = when (blocked.message) {
        ArchPowerGuard.BUSY -> ArchPowerGuard.BUSY
        ArchPowerGuard.RECOVER -> ArchPowerGuard.RECOVER
        else -> ArchPowerGuard.UNKNOWN
    }

    private fun mapStopError(causes: List<Throwable>, diagnostic: String): MappedError {
        val op = Operation.STOP_INSTANCE
        val blocked = causes.filterIsInstance<ArchPowerGuard.Blocked>().firstOrNull()
        return when {
            causes.any { it is SecurityException } ->
                MappedError(
                    operation = op,
                    code = op.defaultOuterCode,
                    detailCode = "STOP_PERMISSION_DENIED",
                    headline = "缺少停止实例所需的权限",
                    nextStep = "请返回工作站确认状态后重试",
                    retryable = false,
                    isCancelled = false,
                    diagnosticDetail = diagnostic,
                )
            causes.timedOut() ->
                MappedError(
                    operation = op,
                    code = op.defaultOuterCode,
                    detailCode = "STOP_TIMEOUT",
                    headline = "等待实例停止超时",
                    nextStep = "运行状态尚未确认，请稍后刷新查看或重试",
                    retryable = true,
                    isCancelled = false,
                    diagnosticDetail = diagnostic,
                )
            causes.interrupted() ->
                MappedError(
                    operation = op,
                    code = op.defaultOuterCode,
                    detailCode = "STOP_INTERRUPTED",
                    headline = "停止操作被中断",
                    nextStep = "请先刷新确认实例状态后再试",
                    retryable = true,
                    isCancelled = false,
                    diagnosticDetail = diagnostic,
                )
            causes.any { it is IllegalStateException } ->
                MappedError(
                    operation = op,
                    code = op.defaultOuterCode,
                    detailCode = "STOP_INVALID_STATE",
                    headline = "当前实例状态不支持此次停止操作",
                    nextStep = "请刷新实例列表确认运行状态后再试",
                    retryable = true,
                    isCancelled = false,
                    diagnosticDetail = diagnostic,
                )
            blocked != null ->
                MappedError(
                    operation = op,
                    code = op.defaultOuterCode,
                    detailCode = when (archBlockReason(blocked)) {
                        ArchPowerGuard.BUSY -> "STOP_ARCH_BUSY"
                        ArchPowerGuard.RECOVER -> "STOP_ARCH_RECOVERY"
                        else -> "STOP_ARCH_UNCONFIRMED"
                    },
                    headline = "当前无法安全完成关机",
                    nextStep = archBlockReason(blocked).removeSuffix("。"),
                    retryable = false,
                    isCancelled = false,
                    diagnosticDetail = diagnostic,
                )
            causes.any { it is IOException } ->
                MappedError(
                    operation = op,
                    code = op.defaultOuterCode,
                    detailCode = "STOP_IO",
                    headline = "发送停止指令时发生读写异常",
                    nextStep = "请返回工作站确认实例状态后重试",
                    retryable = true,
                    isCancelled = false,
                    diagnosticDetail = diagnostic,
                )
            else -> defaultError(op, diagnostic)
        }
    }

    private fun mapExportPrecheckError(
        causes: List<Throwable>,
        messages: List<String>,
        diagnostic: String,
    ): MappedError {
        val op = Operation.EXPORT_PRECHECK
        return when {
            messages.any { containsAny(it, "实例已不存在", "not found") } ->
                MappedError(
                    operation = op,
                    code = op.defaultOuterCode,
                    detailCode = "EXPORT_INSTANCE_NOT_FOUND",
                    headline = "未找到目标实例",
                    nextStep = "请刷新实例列表后重试",
                    retryable = false,
                    isCancelled = false,
                    diagnosticDetail = diagnostic,
                )
            messages.any { containsAny(it, "PROVISIONING", "准备中", "装配中") } ->
                MappedError(
                    operation = op,
                    code = op.defaultOuterCode,
                    detailCode = "EXPORT_INSTANCE_PROVISIONING",
                    headline = "实例正在准备中",
                    nextStep = "请等待准备完成并完全关机后再导出冷备份",
                    retryable = false,
                    isCancelled = false,
                    diagnosticDetail = diagnostic,
                )
            messages.any { containsAny(it, "RUNNING", "请先完全关机", "运行中") } ->
                MappedError(
                    operation = op,
                    code = op.defaultOuterCode,
                    detailCode = "EXPORT_INSTANCE_RUNNING",
                    headline = "实例尚未完全关机",
                    nextStep = "请先完全关机后再导出完整冷备份",
                    retryable = false,
                    isCancelled = false,
                    diagnosticDetail = diagnostic,
                )
            causes.any { it is SecurityException } ->
                MappedError(
                    operation = op,
                    code = op.defaultOuterCode,
                    detailCode = "EXPORT_PERMISSION_DENIED",
                    headline = "缺少读取实例状态所需的权限",
                    nextStep = "请检查应用权限后重试",
                    retryable = false,
                    isCancelled = false,
                    diagnosticDetail = diagnostic,
                )
            causes.any { it is IOException } ->
                MappedError(
                    operation = op,
                    code = op.defaultOuterCode,
                    detailCode = "EXPORT_STATE_READ_FAILED",
                    headline = "无法核对实例冷备份状态",
                    nextStep = "请刷新实例列表确认已关机后再试",
                    retryable = true,
                    isCancelled = false,
                    diagnosticDetail = diagnostic,
                )
            else -> defaultError(op, diagnostic)
        }
    }

    // Keep both sides exact, including a one-byte shortfall. Never infer
    // quantities from provider text or treat this margin as the archive size.
    private fun importSpaceDetail(error: ImportSpaceException): String? {
        val available = error.usableBytes()
        val minimum = error.minimumBytes()
        if (available < 0 || minimum <= available || minimum / (1024 * 1024) > 999999) return null
        fun size(bytes: Long) = buildList {
            val mib = bytes / (1024 * 1024)
            val kib = bytes / 1024 % 1024
            if (mib > 0) add("$mib MiB")
            if (kib > 0) add("$kib KiB")
            if (bytes == 0L || bytes % 1024 != 0L) add("${bytes % 1024} 字节")
        }.joinToString(" ")
        return "可用存储空间不足，当前可用${size(available)}，导入前至少需预留${size(minimum)}"
    }

    private fun mapArchiveError(
        op: Operation,
        causes: List<Throwable>,
        messages: List<String>,
        diagnostic: String,
    ): MappedError {
        val isExport = op == Operation.EXPORT
        // Entry names are untrusted and can themselves contain any other error phrase.
        if (messages.any {
                it.startsWith("unsafe archive entry name:") ||
                    it.startsWith("invalid archive entry name:") ||
                    it == "archive contains an entry with an empty name"
            }
        ) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "ARCHIVE_ENTRY_UNSAFE",
                headline = "备份归档包含不安全的文件路径，已拒绝导入",
                nextStep = "请使用本应用重新导出的备份包",
                retryable = false,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (causes.any { it is SecurityException }) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = if (isExport) "SAF_WRITE_PERMISSION_DENIED" else "SAF_READ_PERMISSION_DENIED",
                headline = if (isExport) "缺少目标位置的写入权限" else "缺少所选备份文件的读取权限",
                nextStep = "请重新授权或换用本机文件后重试",
                retryable = true,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        // SocketTimeoutException extends InterruptedIOException. Check the entire
        // cause chain before any message-based SAF open/stream fallback.
        if (causes.timedOut()) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = if (isExport) "EXPORT_TIMEOUT" else "IMPORT_TIMEOUT",
                headline = if (isExport) "等待备份导出超时" else "等待备份导入超时",
                nextStep = "请先核对文件和实例状态，确认未完成后再试",
                retryable = true,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (causes.interrupted()) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = if (isExport) "EXPORT_INTERRUPTED" else "IMPORT_INTERRUPTED",
                headline = if (isExport) "备份导出已中断" else "备份导入已中断",
                nextStep = "请确认文件状态后重试",
                retryable = true,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        // InstanceStorageManager emits a plain IOException with one exact,
        // operation-specific sentinel. A provider path or filename is not a receipt.
        val cancelled = if (isExport) "archive export cancelled" else "archive import cancelled"
        val leaf = causes.last()
        if (leaf.javaClass == IOException::class.java && leaf.cause == null && leaf.message == cancelled) {
            return MappedError(
                operation = op,
                code = if (isExport) "EXPORT_CANCELLED" else "IMPORT_CANCELLED",
                detailCode = if (isExport) "EXPORT_CANCELLED" else "IMPORT_CANCELLED",
                headline = if (isExport) "已取消导出实例备份" else "已取消导入实例备份",
                nextStep = "",
                retryable = false,
                isCancelled = true,
                diagnosticDetail = diagnostic,
            )
        }

        // 2. Cold backup lifecycle gates (ColdBackupGuard / InstanceStorageManager:121,124).
        if (messages.any { containsAny(it, "实例已不存在") }) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "ARCHIVE_INSTANCE_NOT_FOUND",
                headline = "未找到目标实例",
                nextStep = "请刷新实例列表后重试",
                retryable = false,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (messages.any { containsAny(it, "cannot export a PROVISIONING instance", "PROVISIONING") } && isExport) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "EXPORT_INSTANCE_PROVISIONING",
                headline = "实例正在准备中",
                nextStep = "请等待准备完成并完全关机后再导出冷备份",
                retryable = false,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (messages.any { containsAny(it, "cannot export a RUNNING instance", "请先完全关机") } && isExport) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "EXPORT_INSTANCE_RUNNING",
                headline = "实例尚未完全关机",
                nextStep = "请先完全关机后再导出完整冷备份",
                retryable = false,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }

        // 3. Space exhaustion (InstanceStorageManager:849, ENOSPC, kernel messages).
        if (messages.any {
                containsAny(
                    it,
                    "insufficient disk space",
                    "no space left",
                    "enospc",
                    "空间不足",
                    "disk full",
                )
            }
        ) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = if (isExport) "EXPORT_SPACE_FULL" else "ARCHIVE_SPACE_FULL",
                headline = causes.filterIsInstance<ImportSpaceException>().firstOrNull()
                    ?.takeIf { op == Operation.IMPORT }?.let(::importSpaceDetail) ?: "可用存储空间不足",
                nextStep = if (isExport) {
                    "请清理目标位置空间后重新导出"
                } else {
                    "请清理手机存储空间后重新导入"
                },
                retryable = true,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }

        // 4. ZIP structural checks (InstanceStorageManager:725, :741, :779, :798, :838).
        if (messages.any { containsAny(it, "Archive is truncated", "too small to be a ZIP") }) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "ARCHIVE_TRUNCATED",
                headline = "所选文件不完整或过小",
                nextStep = "请重新选择有效的备份 ZIP 文件",
                retryable = true,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (messages.any { containsAny(it, "not a valid ZIP", "missing EOCD") }) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "ARCHIVE_NOT_ZIP",
                headline = "所选文件不是有效的 ZIP 备份归档",
                nextStep = "请确认备份导出已完成后重新选择",
                retryable = true,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (messages.any { containsAny(it, "corrupt ZIP local header") }) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "ARCHIVE_HEADER_CORRUPT",
                headline = "备份归档的元数据头已损坏",
                nextStep = "请重新导出或更换完整的备份文件",
                retryable = true,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (messages.any { containsAny(it, "unsupported ZIP compression method") }) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "ARCHIVE_UNSUPPORTED_METHOD",
                headline = "暂不支持此备份归档的压缩方式",
                nextStep = "请使用本应用导出的备份包重新导入",
                retryable = false,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (messages.any { containsAny(it, "unexpected EOF reading ZIP") } || causes.any { it is EOFException }) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "ARCHIVE_EOF",
                headline = "读取备份归档时文件提前结束",
                nextStep = "文件可能未下载或未写完，请确认完整后重试",
                retryable = true,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }

        // 5. Integrity, manifest, metadata, and entry safety checks in InstanceStorageManager.
        if (messages.any {
                containsAny(it, "checksum mismatch", "sha256RootVolume mismatch", "does not match volume hash")
            }
        ) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "ARCHIVE_CHECKSUM_MISMATCH",
                headline = "备份归档校验未通过（内容与摘要不一致）",
                nextStep = "已拒绝导入，请重新导出或更换完整备份文件",
                retryable = true,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (messages.any {
                containsAny(
                    it,
                    "Archive is missing",
                    "archive is missing",
                    "missing exported",
                    "SHA256SUMS does not include",
                )
            }
        ) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "ARCHIVE_MISSING_ENTRY",
                headline = "备份归档缺少必要文件",
                nextStep = "请使用包含根卷、元数据与校验清单的完整备份包",
                retryable = true,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (messages.any { containsAny(it, "duplicate entry") }) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "ARCHIVE_DUPLICATE_ENTRY",
                headline = "备份归档包含重复条目，已拒绝导入",
                nextStep = "请使用本应用重新导出的备份包",
                retryable = false,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (messages.any { containsAny(it, "exceeds limit", "exceeds maximum supported size", "exceeds ") }) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "ARCHIVE_ENTRY_TOO_LARGE",
                headline = "备份归档条目超出大小上限",
                nextStep = "已拒绝导入，请确认选择了正确的备份包",
                retryable = false,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (messages.any {
                containsAny(
                    it,
                    "Invalid SHA256SUMS manifest",
                    "Invalid instance metadata format",
                    "Invalid runtime class in instance metadata",
                )
            }
        ) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "ARCHIVE_METADATA_INVALID",
                headline = "备份归档中的实例信息无效或版本不兼容",
                nextStep = "请使用本应用导出的兼容备份包重试",
                retryable = false,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }

        // 6. Migration & execution-policy checks (InstanceStorageManager:200,618,876-895,1088-1138).
        if (messages.any { containsAny(it, "没有匹配的 QEMU 镜像") }) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "ARCHIVE_MIGRATION_NO_QEMU",
                headline = "此发行版版本没有匹配的 QEMU 镜像",
                nextStep = "请改按原 UML 策略导入",
                retryable = false,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (messages.any {
                containsAny(
                    it,
                    "UML full-profile migration requested",
                    "UML full-profile volume is neither ext4",
                )
            }
        ) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "ARCHIVE_MIGRATION_REJECTED",
                headline = "此备份归档不符合迁移至 QEMU 的条件",
                nextStep = "请改按原策略导入或检查原备份卷状态",
                retryable = false,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (messages.any {
                containsAny(
                    it,
                    "Unsupported execution strategy",
                    "Unrecognized root volume format",
                    "root volume format conflict",
                    "Refusing disk resize",
                )
            }
        ) {
            val preflightCode = extractKnownPreflightCode(messages)
            val detailCode = if (preflightCode != null) {
                "ARCHIVE_POLICY_$preflightCode"
            } else {
                "ARCHIVE_POLICY_REFUSED"
            }
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = detailCode,
                headline = "备份归档的执行策略或卷格式不受当前版本支持",
                nextStep = "已拒绝导入，请确认应用版本或使用兼容备份",
                retryable = false,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }

        // 7. Target collision / invalid ID (InstanceStorageManager:859,903,911).
        if (messages.any { containsAny(it, "refusing to overwrite existing root volume") }) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "ARCHIVE_TARGET_EXISTS",
                headline = "目标磁盘卷已存在，已拒绝覆盖",
                nextStep = "请勿重复导入，先检查现有实例列表",
                retryable = false,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (messages.any { containsAny(it, "instance already exists") }) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "ARCHIVE_INSTANCE_EXISTS",
                headline = "目标实例标识已存在，已拒绝覆盖",
                nextStep = "请刷新实例列表后重试",
                retryable = false,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (messages.any { containsAny(it, "invalid target instance id") }) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "ARCHIVE_INVALID_INSTANCE_ID",
                headline = "目标实例标识无效",
                nextStep = "请重新发起导入操作",
                retryable = false,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }

        // 8. Missing root volume (InstanceStorageManager:194,238,323, AndroidSafExportAdapter:120).
        if (messages.any { containsAny(it, "root volume file does not exist") }) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "ARCHIVE_VOLUME_MISSING",
                headline = "未找到实例根磁盘卷文件",
                nextStep = "请确认实例文件完整后重试",
                retryable = false,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }

        // 9. SAF adapter stream & tree errors (AndroidSafImportAdapter:47,74,102,134;
        //    AndroidSafExportAdapter:55,63,67,98,113,120,130,138,158,173; Activity:126).
        if (messages.any { containsAny(it, "TreeDirectoryWriter is not configured") }) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "SAF_TREE_UNSUPPORTED",
                headline = "当前版本暂不支持此目录树导出方式",
                nextStep = "请改用单个 ZIP 备份文件导出",
                retryable = false,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (messages.any {
                containsAny(
                    it,
                    "Failed to create document in SAF tree",
                    "Cannot create root-volume in SAF tree",
                    "Cannot create metadata in SAF tree",
                    "Cannot create checksums in SAF tree",
                )
            }
        ) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "SAF_CREATE_FAILED",
                headline = "无法在所选目录创建备份文件",
                nextStep = "请检查写入权限与剩余空间后重新选择位置",
                retryable = true,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (messages.any {
                containsAny(
                    it,
                    "Failed to open input stream for SAF URI",
                    "Cannot open input stream for SAF URI",
                )
            }
        ) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "SAF_READ_OPEN_FAILED",
                headline = "无法读取所选备份文件",
                nextStep = "请重新授权文件访问或换用本机文件后重试",
                retryable = true,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (messages.any {
                containsAny(
                    it,
                    "Failed to open stream for URI",
                    "Failed to open stream for created document",
                    "Cannot open output stream for SAF URI",
                    "无法打开目标备份文件",
                )
            }
        ) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "SAF_WRITE_OPEN_FAILED",
                headline = "无法写入所选导出位置",
                nextStep = "请重新选择目录或换用本机文件后重试",
                retryable = true,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }

        // 10. Crypto & generic exception classes.
        if (causes.any { it is NoSuchAlgorithmException } || messages.any { containsAny(it, "SHA-256 unavailable") }) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "ARCHIVE_CRYPTO_UNAVAILABLE",
                headline = "当前系统缺少必需的 SHA-256 校验组件",
                nextStep = "无法安全完成备份校验，请检查系统环境",
                retryable = false,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (causes.any { it is FileNotFoundException || it is NoSuchFileException }) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "SAF_NOT_FOUND",
                headline = if (isExport) "目标导出位置已失效" else "找不到所选备份文件",
                nextStep = "请重新选择文件或目录后重试",
                retryable = true,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (causes.any { it is ZipException }) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "ARCHIVE_CORRUPT_ZIP",
                headline = "备份归档结构损坏，无法解压读取",
                nextStep = "请重新导出或更换完整的备份 ZIP 文件",
                retryable = true,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        if (causes.any { it is UnsupportedOperationException }) {
            return MappedError(
                operation = op,
                code = op.defaultOuterCode,
                detailCode = "SAF_UNSUPPORTED",
                headline = "所选存储位置不支持此操作",
                nextStep = "请换用本机文件存储位置后重试",
                retryable = false,
                isCancelled = false,
                diagnosticDetail = diagnostic,
            )
        }
        return defaultError(op, diagnostic)
    }

    private fun extractKnownPreflightCode(messages: List<String>): String? {
        val known = ExecutionPolicyContract.PreflightCode.values().mapTo(HashSet()) { it.name }
        for (msg in messages) {
            for (match in PREFLIGHT_CODE_PATTERN.findAll(msg)) {
                val candidate = match.groupValues[1]
                if (candidate in known) return candidate
            }
        }
        return null
    }

    private fun defaultError(op: Operation, diagnostic: String): MappedError = MappedError(
        operation = op,
        code = op.defaultOuterCode,
        detailCode = op.defaultDetailCode,
        headline = op.defaultHeadline,
        nextStep = op.defaultNextStep,
        retryable = op.defaultRetryable,
        isCancelled = false,
        diagnosticDetail = diagnostic,
    )

    private fun containsAny(text: String, vararg needles: String): Boolean =
        needles.any { text.contains(it, ignoreCase = true) }

    private fun causeChain(root: Throwable): List<Throwable> {
        val result = ArrayList<Throwable>(MAX_CAUSE_DEPTH)
        val seen = HashSet<Throwable>()
        var current: Throwable? = root
        while (current != null && result.size < MAX_CAUSE_DEPTH && seen.add(current)) {
            result.add(current)
            current = current.cause
        }
        return result
    }

    internal fun buildDiagnosticDetail(error: Throwable?): String =
        if (error == null) "null" else diagnosticTypes(causeChain(error))

    private fun diagnosticTypes(causes: List<Throwable>): String =
        causes.joinToString(" <- ") { it.javaClass.simpleName.ifEmpty { "Throwable" }.take(64) }
}
