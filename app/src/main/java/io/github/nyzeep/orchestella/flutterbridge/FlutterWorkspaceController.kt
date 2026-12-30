package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.BatteryPolicy
import io.github.nyzeep.orchestella.DesktopEntryPolicy
import io.github.nyzeep.orchestella.SettingsManager
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Colors
import io.github.nyzeep.orchestella.ui.screens.config.ConfigPreferences
import io.github.nyzeep.orchestella.ui.screens.config.DefaultMirror
import io.github.nyzeep.orchestella.ui.screens.config.SectionMotion
import io.github.nyzeep.orchestella.ui.screens.dashboard.DashboardCardId
import io.github.nyzeep.orchestella.ui.screens.dashboard.DashboardEditSpec
import io.github.nyzeep.orchestella.ui.screens.dashboard.DashboardEditStore
import io.github.nyzeep.orchestella.ui.theme.CustomThemeSlot
import io.github.nyzeep.orchestella.ui.theme.OeTextScaleMode
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Decoupled Android host port so [FlutterWorkspaceController] is 100% pure-JVM
 * unit testable without spinning up a FlutterEngine or Robolectric.
 */
interface WorkspaceHostPort {
    fun listInstances(): List<HostInstanceRecord>
    // Listing can omit unreadable metadata. Absence alone is not proof of deletion.
    fun confirmedMissing(instanceId: String): Boolean = false
    fun readTelemetry(): TelemetrySnapshot
    fun readTelemetry(activeInstanceId: String?): TelemetrySnapshot = readTelemetry()
    fun readCapabilities(): HostCapabilities
    fun isSystemDark(): Boolean
    fun requestStartInstance(instanceId: String): HostActionOutcome
    fun requestStopInstance(instanceId: String, force: Boolean): HostActionOutcome
    fun launchNativeTerminal(record: HostInstanceRecord): HostActionOutcome
    fun launchNativeDesktop(record: HostInstanceRecord): HostActionOutcome
    fun openLegacyRoute(routeKey: String): HostActionOutcome
    fun pickBackgroundWallpaper(): HostActionOutcome = HostActionOutcome(
        accepted = false,
        errorCode = "PICKER_UNAVAILABLE",
        message = "当前宿主不支持壁纸选择器",
    )
    fun resolveWallpaperFilePath(uriString: String?): String? = null
    fun recommendationSummary(): Pair<String?, String?> = Pair(null, null)

    // --- Stage 2A host ports (with safe defaults for unit-test fakes) ---
    fun readInstanceDetail(instanceId: String): InstanceDetailData? = null
    fun requestRestartInstance(instanceId: String): HostActionOutcome = HostActionOutcome(
        accepted = false,
        errorCode = "RESTART_UNSUPPORTED",
        message = "当前宿主未挂载重启能力",
    )
    fun cloneInstance(instanceId: String): HostActionOutcome = HostActionOutcome(
        accepted = false,
        errorCode = "CLONE_UNSUPPORTED",
        message = "当前宿主未挂载克隆能力",
    )
    fun resetInstanceState(instanceId: String): HostActionOutcome = HostActionOutcome(
        accepted = false,
        errorCode = "RESET_UNSUPPORTED",
        message = "当前宿主未挂载状态复位能力",
    )
    fun deleteInstance(instanceId: String): HostActionOutcome = HostActionOutcome(
        accepted = false,
        errorCode = "DELETE_UNSUPPORTED",
        message = "当前宿主未挂载删除能力",
    )
    fun updateInstanceHardware(request: InstanceHardwareUpdateRequest): HostActionOutcome = HostActionOutcome(
        accepted = false,
        errorCode = "HARDWARE_EDIT_UNSUPPORTED",
        message = "当前宿主未挂载硬件配置编辑能力",
    )
    fun exportInstanceBackup(instanceId: String, requestId: String): HostActionOutcome = HostActionOutcome(
        accepted = false,
        errorCode = "BACKUP_UNSUPPORTED",
        message = "当前宿主未挂载冷备份导出能力",
    )
    fun launchLocalEditor(record: HostInstanceRecord): HostActionOutcome = HostActionOutcome(
        accepted = false,
        errorCode = "EDITOR_UNSUPPORTED",
        message = "当前宿主未挂载本地编辑器",
    )
    fun readHostHardwareInfo(): HostHardwareInfoData = HostHardwareInfoData(
        totalCores = 0L,
        recommendedCores = 1L,
        totalRamMb = 0L,
        availRamMb = 0L,
        recommendedRamMb = 512L,
        maxSafeRamMb = 512L,
        storageTotalBytes = 0L,
        storageAvailBytes = 0L,
        architecture = "arm64-v8a",
        pageSizeBytes = 4096L,
        kernelVersion = "unknown",
        recommendedEngineId = "uml_fast",
        recommendedEngineLabel = "UML · arm64",
        engines = emptyList(),
    )
    fun listSshProfiles(instanceId: String?): List<SshProfileData> = emptyList()
    fun saveSshProfile(profile: SshProfileData): HostActionOutcome = HostActionOutcome(
        accepted = false,
        errorCode = "SSH_UNSUPPORTED",
        message = "当前宿主未挂载 SSH 配置存储",
    )
    fun deleteSshProfile(profileId: String): HostActionOutcome = HostActionOutcome(
        accepted = false,
        errorCode = "SSH_UNSUPPORTED",
        message = "当前宿主未挂载 SSH 配置存储",
    )
    fun listPortForwards(instanceId: String): List<PortForwardRuleData> = emptyList()
    fun addPortForward(request: PortForwardMutationRequest): HostActionOutcome = HostActionOutcome(
        accepted = false,
        errorCode = "PORT_FORWARD_UNSUPPORTED",
        message = "当前宿主未挂载端口转发管理",
    )
    fun togglePortForward(instanceId: String, ruleId: String, enabled: Boolean): HostActionOutcome = HostActionOutcome(
        accepted = false,
        errorCode = "PORT_FORWARD_UNSUPPORTED",
        message = "当前宿主未挂载端口转发管理",
    )
    fun deletePortForward(instanceId: String, ruleId: String): HostActionOutcome = HostActionOutcome(
        accepted = false,
        errorCode = "PORT_FORWARD_UNSUPPORTED",
        message = "当前宿主未挂载端口转发管理",
    )

    // --- Stage 2B host ports ---
    fun listDistroCatalog(): List<DistroCatalogEntryData> = emptyList()
    fun pickCustomRootfs(): HostActionOutcome = HostActionOutcome(
        accepted = false,
        errorCode = "PICKER_UNAVAILABLE",
        message = "当前宿主未挂载自定义根盘选择器",
    )
    fun importInstanceArchive(requestId: String): HostActionOutcome = HostActionOutcome(
        accepted = false,
        errorCode = "IMPORT_UNAVAILABLE",
        message = "当前宿主未挂载实例归档导入器",
    )
    fun createInstance(request: CreateInstanceRequestData): CreateInstanceResultData =
        CreateInstanceResultData(
            requestId = request.requestId,
            status = CommandStatus.FAILED,
            createdInstanceId = null,
            errorCode = "CREATE_UNSUPPORTED",
            message = "当前宿主未挂载实例装配器",
            retryable = false,
        )

    // --- Stage 2C host ports ---
    fun readConfigPreferences(): Pair<String, String> = Pair("standard", "MULTI_TIER")
    fun writeConfigPreferences(sectionMotion: String, defaultMirror: String) = Unit
    fun readDashboardLayout(): Pair<List<String>, List<String>> = Pair(
        DashboardEditSpec.DEFAULT_ORDER.map { it.name },
        emptyList(),
    )
    fun writeDashboardLayout(order: List<String>, hidden: List<String>) = Unit
    fun isFlutterShellEnabled(): Boolean = true
    fun setFlutterShellEnabled(enabled: Boolean): HostActionOutcome = HostActionOutcome(
        accepted = true,
        completed = true,
        message = if (enabled) "已启用 Flutter 界面外壳" else "已切换回旧版 Compose 界面外壳",
    )
    fun readGuestFeatures(instanceId: String?): GuestFeaturesSnapshotData = GuestFeaturesSnapshotData(
        instanceId = instanceId,
        instanceName = "未选择实例",
        toolchainCommand = "",
        desktopEntryAllowed = DesktopEntryPolicy.supportsDesktop(),
        desktopDisabledReason = "公开构建默认采用纯终端工作流，图形桌面入口受策略门控。",
        features = emptyList(),
    )
    fun dockerEngine(
        instanceId: String,
        action: DockerEngineAction,
        sessionGeneration: String?,
    ): DockerEngineSnapshot = DockerEngineSnapshot(instanceId, "unsupported", false, message = "此设备未提供 Docker 管理。")
    fun readCompatExplanations(): List<CompatSectionData> = emptyList()
    fun readAppAboutInfo(): AppAboutInfoData = AppAboutInfoData(
        appName = "Orchestella",
        versionName = "dev",
        versionCode = 1L,
        buildChannel = "dev",
        packageName = "io.github.nyzeep.orchestella.dev",
        architecture = "arm64-v8a",
        flutterEngineSummary = "Flutter 3.50.2 · Impeller",
        licensesText = "Orchestella 开源许可声明",
    )
    fun readLogs(kind: String, instanceId: String?): LogSnapshotData = LogSnapshotData(
        kind = kind,
        sourceLabel = if (kind == "app") "应用进程日志" else "Linux 控制台日志",
        rawText = "",
        entries = emptyList(),
        lineCount = 0L,
    )
    fun clearLogs(kind: String, instanceId: String?): HostActionOutcome = HostActionOutcome(
        accepted = true,
        completed = true,
        message = "日志已清空",
    )
    fun exportLogs(kind: String, instanceId: String?): HostActionOutcome = HostActionOutcome(
        accepted = true,
        completed = true,
        message = "已打开日志导出分享",
    )

    // --- Server Base host ports ---
    fun readServerPowerStatus(): ServerPowerStatusData = ServerPowerStatusData(
        isIgnoringBatteryOptimizations = false,
        wakeLockHeld = false,
        wifiLockHeld = false,
        activeLeaseCount = 0L,
        activeLeaseSummary = "",
    )
    fun openBatteryOptimizationSettings(): HostActionOutcome = HostActionOutcome(
        accepted = false,
        errorCode = "BATTERY_SETTINGS_UNAVAILABLE",
        message = "当前宿主未挂载电池优化设置引导",
    )
    fun readWatchdogStatus(instanceId: String): WatchdogStatusData = WatchdogStatusData(
        instanceId = instanceId,
        enabled = false,
        bootAutoStart = false,
        state = "IDLE",
        attemptCount = 0L,
        maxAttempts = 3L,
        nextRetryAtMillis = null,
        lastError = null,
    )
    fun setInstanceBootAutoStart(instanceId: String, enabled: Boolean): HostActionOutcome = HostActionOutcome(
        accepted = false,
        errorCode = "BOOT_AUTO_START_UNSUPPORTED",
        message = "当前宿主未挂载实例开机自启配置",
    )
    fun setInstanceCrashWatchdog(instanceId: String, enabled: Boolean): HostActionOutcome = HostActionOutcome(
        accepted = false,
        errorCode = "WATCHDOG_UNSUPPORTED",
        message = "当前宿主未挂载崩溃看门狗配置",
    )
}

data class HostInstanceRecord(
    val id: String,
    val name: String,
    val hostname: String,
    val distroId: String,
    val defaultUser: String,
    val bridgeToken: String,
    val status: InstanceStatus,
    val engineId: String,
    val engineLabel: String,
    val cpuCores: Long,
    val ramMb: Long,
    val diskGb: Long,
    val liveSessionAlive: Boolean,
    val supportsRfbDisplay: Boolean,
    val blocked: Boolean,
    val statusDetail: String? = null,
    val powerBlockReason: String? = null,
    val maintenance: String? = null,
)

data class HostActionOutcome(
    val accepted: Boolean,
    val completed: Boolean = false,
    val errorCode: String? = null,
    val message: String? = null,
    val retryable: Boolean = false,
)

/**
 * Authoritative Android-side implementation of [OrchestellaHostApi].
 *
 * Enforces:
 * - Monotonic snapshot version numbers.
 * - Request deduplication by `requestId` and in-flight `(action, instanceId)`.
 * - Honest instance status (never marks accepted start as RUNNING).
 * - Desktop launch gated through [DesktopEntryPolicy].
 * - Active instance ID persisted via [SettingsManager.setLastActiveInstanceId].
 * - Theme tokens read/written strictly through [ThemeStore] (50 keys preserved).
 */
class FlutterWorkspaceController(
    private val hostPort: WorkspaceHostPort,
    private val settingsManager: SettingsManager,
    private val themeStore: ThemeStore,
    private val nativeInstaller: ((String, String, (Result<CreateInstanceResultData>) -> Unit) -> Unit)? = null,
    private val onDiagnostic: (String) -> Unit = {},
    private val onSnapshotUpdated: ((WorkspaceSnapshot) -> Unit)? = null,
) : OrchestellaHostApi {

    private val versionCounter = AtomicLong(0L)
    private val snapshotLock = Any()
    private val seenRequestLock = Any()
    private val seenRequestIds = LinkedHashSet<String>()
    private val inFlightStarts = ConcurrentHashMap<String, PendingCommandInfo>()
    // pendingCommand is the single snapshot hint, not the owner of callbacks.
    // Guard each guest's latest stop with the same lock as snapshot settlement.
    private val inFlightStops = mutableMapOf<String, PendingCommandInfo>()
    private val startTransitionStates = setOf(
        InstanceStatus.STOPPED, InstanceStatus.SUSPENDED, InstanceStatus.RUNNING, InstanceStatus.DISCONNECTED,
    )

    @Volatile
    private var lastError: BridgeError? = null

    @Volatile
    private var pendingCommand: PendingCommandInfo? = null

    @Volatile
    private var lastSnapshot: WorkspaceSnapshot? = null

    private fun recordRequestId(requestId: String): Boolean = synchronized(seenRequestLock) {
        if (!seenRequestIds.add(requestId)) return false
        if (seenRequestIds.size > MAX_SEEN_REQUEST_IDS) {
            val iterator = seenRequestIds.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
        true
    }

    // An accepted cold start can still be STOPPED on disk or RUNNING before
    // its terminal socket is published. Only its own result may release it.
    internal fun startRequestId(id: String): String? = inFlightStarts[id]?.requestId

    internal fun finishStart(id: String, requestId: String?, failure: String?): CommandResult? =
        synchronized(snapshotLock) {
            val launch = inFlightStarts[id] ?: return null
            if (launch.requestId != requestId || !inFlightStarts.remove(id, launch)) return null
            if (pendingCommand == launch) pendingCommand = null
            val code = when {
                failure == null -> null
                launch.action == "restart" -> "RESTART_FAILED"
                else -> "START_FAILED"
            }
            if (failure != null && code != null) lastError = BridgeError(code, failure, true, id)
            // A different guest can replace lastError before the next refresh.
            // Even a successful handoff needs a snapshot taken after this lock.
            CommandResult(
                requestId = launch.requestId,
                status = if (failure == null) CommandStatus.COMPLETED else CommandStatus.FAILED,
                resultingVersion = versionCounter.get() + 1,
                errorCode = code,
                message = failure,
                retryable = failure != null,
            )
        }

    fun reconcilePendingOnHostResume() {
        synchronized(snapshotLock) {
            val current = pendingCommand ?: return
            if (current.action == "start" && !inFlightStarts.containsKey(current.instanceId)) {
                pendingCommand = null
            }
        }
    }

    override fun getWorkspaceSnapshot(): WorkspaceSnapshot {
        return lastSnapshot ?: buildAndPublishSnapshot()
    }

    override fun refreshWorkspace(): WorkspaceSnapshot {
        return buildAndPublishSnapshot()
    }

    override fun selectActiveInstance(instanceId: String): CommandResult {
        val records = hostPort.listInstances()
        val match = records.firstOrNull { it.id == instanceId }
            ?: return CommandResult(
                requestId = "select:$instanceId",
                status = CommandStatus.REJECTED,
                resultingVersion = versionCounter.get(),
                errorCode = "INSTANCE_NOT_FOUND",
                message = "未找到指定实例，请刷新实例列表。",
                retryable = false,
            )
        settingsManager.lastActiveInstanceId = match.id
        val snap = buildAndPublishSnapshot()
        return CommandResult(
            requestId = "select:$instanceId",
            status = CommandStatus.COMPLETED,
            resultingVersion = snap.version,
            errorCode = null,
            message = "已切换至 ${match.name}",
            retryable = false,
        )
    }

    override fun startInstance(request: CommandRequest): CommandResult {
        if (!recordRequestId(request.requestId)) {
            return deduplicatedResult(request.requestId)
        }
        val record = findRecord(request.instanceId)
            ?: return rejectedResult(request.requestId, "INSTANCE_NOT_FOUND", "实例不存在，请刷新实例列表。")

        if (inFlightStarts.containsKey(record.id)) return deduplicatedResult(request.requestId)
        record.maintenance?.let { return rejectedResult(request.requestId, "COMPONENT_BUSY", it) }
        if (record.status == InstanceStatus.RUNNING && record.liveSessionAlive) {
            return CommandResult(
                requestId = request.requestId,
                status = CommandStatus.COMPLETED,
                resultingVersion = versionCounter.get(),
                errorCode = null,
                message = "实例已在运行中",
                retryable = false,
            )
        }
        if (record.blocked || record.status == InstanceStatus.UNAVAILABLE) {
            return rejectedResult(
                request.requestId,
                "INSTANCE_UNAVAILABLE",
                record.statusDetail ?: "实例当前不可启动",
            )
        }
        return submitLaunch(request, record, restart = false)
    }

    // The project route revalidates its token off-thread. Admit a cold boot
    // only here, sharing the normal launch exclusion and completion receipt.
    internal fun startForProject(id: String, launch: () -> HostActionOutcome): CommandResult {
        val requestId = "project:${UUID.randomUUID()}"
        val record = findRecord(id)
        if (record == null || record.blocked || record.maintenance != null || record.powerBlockReason != null ||
            record.liveSessionAlive || record.status != InstanceStatus.STOPPED || stopRequestId(id) != null
        ) return rejectedResult(requestId, "PROJECT_CHANGED", "实例状态已变化，请重新核对项目。")
        return submitLaunch(CommandRequest(requestId, id, versionCounter.get(), false), record, false, launch)
    }

    private fun submitLaunch(
        request: CommandRequest,
        record: HostInstanceRecord,
        restart: Boolean,
        projectLaunch: (() -> HostActionOutcome)? = null,
    ): CommandResult {
        val launch = PendingCommandInfo(
            requestId = request.requestId,
            instanceId = record.id,
            action = if (projectLaunch != null) "project" else if (restart) "restart" else "start",
        )
        if (inFlightStarts.putIfAbsent(record.id, launch) != null) {
            return deduplicatedResult(request.requestId)
        }

        val previousSelection = settingsManager.lastActiveInstanceId
        synchronized(snapshotLock) {
            inFlightStops.remove(record.id)
            pendingCommand = launch
        }
        val outcome = try {
            when {
                projectLaunch != null -> projectLaunch()
                restart -> hostPort.requestRestartInstance(record.id)
                else -> hostPort.requestStartInstance(record.id)
            }
        } catch (ex: Exception) {
            val issue = if (restart) WorkspaceFailure.RESTART_EXCEPTION else WorkspaceFailure.START_EXCEPTION
            onDiagnostic(issue.logLine(ex))
            issue.outcome()
        }

        return if (outcome.accepted || outcome.completed) {
            if (outcome.completed) {
                finishStart(record.id, request.requestId, null)
            }
            lastError = null
            settingsManager.replaceLastActiveInstanceIfUnchanged(previousSelection, record.id)
            val snap = buildAndPublishSnapshot()
            // Accepted start stays ACCEPTED (preparing), NEVER optimistically RUNNING.
            CommandResult(
                requestId = request.requestId,
                status = if (outcome.completed) CommandStatus.COMPLETED else CommandStatus.ACCEPTED,
                resultingVersion = snap.version,
                errorCode = null,
                message = outcome.message ?: if (restart) "重启请求已提交" else "启动请求已提交",
                retryable = false,
            )
        } else {
            finishStart(record.id, request.requestId, null)
            val err = BridgeError(
                code = outcome.errorCode ?: if (restart) "RESTART_FAILED" else "START_FAILED",
                message = outcome.message ?: if (restart) "实例重启失败" else "实例启动失败",
                retryable = outcome.retryable,
                instanceId = record.id,
            )
            lastError = err
            val snap = buildAndPublishSnapshot()
            CommandResult(
                requestId = request.requestId,
                status = CommandStatus.FAILED,
                resultingVersion = snap.version,
                errorCode = err.code,
                message = err.message,
                retryable = err.retryable,
            )
        }
    }

    internal fun stopRequestId(id: String): String? = synchronized(snapshotLock) {
        inFlightStops[id]?.requestId
    }

    private fun finishStop(id: String, requestId: String?): Boolean = synchronized(snapshotLock) {
        val stop = inFlightStops[id] ?: return false
        if (stop.requestId != requestId) return false
        inFlightStops.remove(id)
        if (pendingCommand == stop) pendingCommand = null
        true
    }

    internal fun failStop(id: String, requestId: String?, message: String, retryable: Boolean = true): CommandResult? =
        synchronized(snapshotLock) {
            if (requestId == null || !finishStop(id, requestId)) return null
            lastError = BridgeError("STOP_FAILED", message, retryable, id)
            CommandResult(requestId, CommandStatus.FAILED, versionCounter.get(), "STOP_FAILED", message, retryable)
        }

    override fun stopInstance(request: CommandRequest): CommandResult {
        if (!recordRequestId(request.requestId)) {
            return deduplicatedResult(request.requestId)
        }
        val record = findRecord(request.instanceId)
            ?: return rejectedResult(request.requestId, "INSTANCE_NOT_FOUND", "实例不存在，请刷新实例列表。")

        record.maintenance?.let { return rejectedResult(request.requestId, "COMPONENT_BUSY", it) }
        record.powerBlockReason?.let { return rejectedResult(request.requestId, "ARCH_UPGRADE_BUSY", it) }
        if (inFlightStarts.containsKey(record.id) && !record.liveSessionAlive) {
            return rejectedResult(request.requestId, "START_IN_PROGRESS", "实例正在启动，终端就绪后可关机")
        }
        inFlightStarts.remove(record.id)
        val stop = PendingCommandInfo(
            requestId = request.requestId,
            instanceId = record.id,
            action = if (request.force) "force_stop" else "stop",
        )
        synchronized(snapshotLock) {
            inFlightStops[record.id] = stop
            pendingCommand = stop
            lastError = null
        }
        val outcome = try {
            hostPort.requestStopInstance(record.id, request.force)
        } catch (ex: Exception) {
            val mapped = FlutterHostErrorCopy.map(FlutterHostErrorCopy.Operation.STOP_INSTANCE, ex)
            onDiagnostic(mapped.logLine())
            HostActionOutcome(false, errorCode = mapped.code, message = mapped.userMessage, retryable = mapped.retryable)
        }
        return if (outcome.accepted || outcome.completed) {
            if (outcome.completed) finishStop(record.id, request.requestId)
            val snap = buildAndPublishSnapshot()
            CommandResult(
                requestId = request.requestId,
                status = if (outcome.completed) CommandStatus.COMPLETED else CommandStatus.ACCEPTED,
                resultingVersion = snap.version,
                errorCode = null,
                message = outcome.message ?: "停止请求已提交",
                retryable = false,
            )
        } else {
            finishStop(record.id, request.requestId)
            val err = BridgeError(
                code = outcome.errorCode ?: "STOP_FAILED",
                message = outcome.message ?: "停止实例失败",
                retryable = outcome.retryable,
                instanceId = record.id,
            )
            lastError = err
            val snap = buildAndPublishSnapshot()
            CommandResult(
                requestId = request.requestId,
                status = CommandStatus.FAILED,
                resultingVersion = snap.version,
                errorCode = err.code,
                message = err.message,
                retryable = err.retryable,
            )
        }
    }

    override fun openTerminal(request: CommandRequest): CommandResult {
        if (!recordRequestId(request.requestId)) {
            return deduplicatedResult(request.requestId)
        }
        val record = findRecord(request.instanceId)
            ?: return rejectedResult(request.requestId, "INSTANCE_NOT_FOUND", "实例不存在，请刷新实例列表。")

        if (record.status != InstanceStatus.RUNNING || !record.liveSessionAlive) {
            return rejectedResult(
                request.requestId,
                "INSTANCE_NOT_RUNNING",
                "实例当前未处于可连接的运行态",
            )
        }
        settingsManager.lastActiveInstanceId = record.id
        val outcome = hostPort.launchNativeTerminal(record)
        return if (outcome.completed || outcome.accepted) {
            pendingCommand = null
            lastError = null
            val snap = buildAndPublishSnapshot()
            CommandResult(
                requestId = request.requestId,
                status = CommandStatus.COMPLETED,
                resultingVersion = snap.version,
                errorCode = null,
                message = outcome.message ?: "已切换至原生终端",
                retryable = false,
            )
        } else {
            CommandResult(
                requestId = request.requestId,
                status = CommandStatus.FAILED,
                resultingVersion = versionCounter.get(),
                errorCode = outcome.errorCode ?: "TERMINAL_LAUNCH_FAILED",
                message = outcome.message ?: "无法打开原生终端",
                retryable = outcome.retryable,
            )
        }
    }

    override fun openDesktop(request: CommandRequest): CommandResult {
        if (!recordRequestId(request.requestId)) {
            return deduplicatedResult(request.requestId)
        }
        val record = findRecord(request.instanceId)
            ?: return rejectedResult(request.requestId, "INSTANCE_NOT_FOUND", "实例不存在，请刷新实例列表。")

        val desktopAllowed = DesktopEntryPolicy.effectiveCanLaunchDesktop(
            instanceRunning = record.status == InstanceStatus.RUNNING && record.liveSessionAlive,
            supportsRfbDisplay = record.supportsRfbDisplay,
        )
        if (!desktopAllowed) {
            return rejectedResult(
                request.requestId,
                "DESKTOP_GATE_CLOSED",
                "图形桌面公开入口尚未启用或实例未运行",
            )
        }
        settingsManager.lastActiveInstanceId = record.id
        val outcome = hostPort.launchNativeDesktop(record)
        return if (outcome.completed || outcome.accepted) {
            CommandResult(
                requestId = request.requestId,
                status = CommandStatus.COMPLETED,
                resultingVersion = buildAndPublishSnapshot().version,
                errorCode = null,
                message = outcome.message ?: "已打开原生桌面",
                retryable = false,
            )
        } else {
            CommandResult(
                requestId = request.requestId,
                status = CommandStatus.FAILED,
                resultingVersion = versionCounter.get(),
                errorCode = outcome.errorCode ?: "DESKTOP_LAUNCH_FAILED",
                message = outcome.message ?: "无法打开原生桌面",
                retryable = outcome.retryable,
            )
        }
    }

    override fun openLegacyRoute(routeKey: String): CommandResult {
        val outcome = hostPort.openLegacyRoute(routeKey)
        return CommandResult(
            requestId = "route:$routeKey",
            status = if (outcome.completed || outcome.accepted) CommandStatus.COMPLETED else CommandStatus.FAILED,
            resultingVersion = versionCounter.get(),
            errorCode = outcome.errorCode,
            message = outcome.message,
            retryable = outcome.retryable,
        )
    }

    override fun setThemeId(themeId: String): WorkspaceSnapshot {
        themeStore.setThemeId(themeId)
        return buildAndPublishSnapshot()
    }

    override fun setThemeMode(mode: ThemeModeValue): WorkspaceSnapshot {
        val storeMode = when (mode) {
            ThemeModeValue.SYSTEM -> ThemeStore.Mode.SYSTEM
            ThemeModeValue.LIGHT -> ThemeStore.Mode.LIGHT
            ThemeModeValue.DARK -> ThemeStore.Mode.DARK
            ThemeModeValue.FIXED -> ThemeStore.Mode.FIXED
        }
        themeStore.setMode(storeMode)
        return buildAndPublishSnapshot()
    }

    override fun setGlassMode(mode: GlassModeValue): WorkspaceSnapshot {
        val (rawMode, rawLevel) = when (mode) {
            GlassModeValue.OFF -> "off" to "none"
            GlassModeValue.AUTO -> "auto" to "standard"
            GlassModeValue.ALWAYS -> "always" to "ultra"
        }
        themeStore.setUiGlassMode(rawMode)
        themeStore.setUiGlassLevel(rawLevel)
        return buildAndPublishSnapshot()
    }

    override fun setPureBlack(enabled: Boolean): WorkspaceSnapshot {
        themeStore.setUiPureBlack(enabled)
        return buildAndPublishSnapshot()
    }

    override fun setCustomAccent(argb: Long?): WorkspaceSnapshot {
        themeStore.setCustomAccent(argb?.toInt())
        return buildAndPublishSnapshot()
    }

    override fun setTerminalCustomForeground(argb: Long?): WorkspaceSnapshot {
        themeStore.setTerminalCustomForeground(argb?.toInt())
        return buildAndPublishSnapshot()
    }

    override fun setTerminalPromptAccent(argb: Long?): WorkspaceSnapshot {
        themeStore.setTerminalPromptAccent(argb?.toInt())
        return buildAndPublishSnapshot()
    }

    override fun setTelemetryGlow(argb: Long?): WorkspaceSnapshot {
        themeStore.setTelemetryGlow(argb?.toInt())
        return buildAndPublishSnapshot()
    }

    override fun setSurfaceOpacityPercent(percent: Long): WorkspaceSnapshot {
        themeStore.setUiSurfaceOpacityPercent(percent.toInt())
        return buildAndPublishSnapshot()
    }

    override fun setCornerRadiusDp(dp: Long): WorkspaceSnapshot {
        themeStore.setCornerRadiusDp(dp.toInt())
        return buildAndPublishSnapshot()
    }

    override fun setFontChoice(choice: String): WorkspaceSnapshot {
        themeStore.setUiFontChoice(choice)
        return buildAndPublishSnapshot()
    }

    override fun setTerminalScrimAlpha(alpha: Long): WorkspaceSnapshot {
        themeStore.setTerminalScrimAlpha(alpha.toInt())
        return buildAndPublishSnapshot()
    }

    override fun setCursorBlink(enabled: Boolean): WorkspaceSnapshot {
        settingsManager.isTerminalCursorBlinkEnabled = enabled
        return buildAndPublishSnapshot()
    }

    override fun saveCustomSlot(slot: CustomThemeSlotData, applyImmediately: Boolean): WorkspaceSnapshot {
        val index = slot.slotIndex.toInt()
        if (index in 0 until CustomThemeSlot.SLOT_COUNT) {
            themeStore.setCustomSlot(
                index,
                CustomThemeSlot(
                    name = slot.name.trim().ifEmpty { "自定义 ${index + 1}" },
                    isDark = slot.isDark,
                    background = slot.backgroundArgb.toInt(),
                    surface = slot.surfaceArgb.toInt(),
                    primary = slot.primaryArgb.toInt(),
                    accent = slot.accentArgb.toInt(),
                    text = slot.textArgb.toInt(),
                    textDim = slot.textDimArgb.toInt(),
                    terminalBackground = slot.terminalBgArgb.toInt(),
                    terminalForeground = slot.terminalFgArgb.toInt(),
                ),
            )
            if (applyImmediately) {
                themeStore.setThemeId("${CustomThemeSlot.ID_PREFIX}${index + 1}")
            }
        }
        return buildAndPublishSnapshot()
    }

    override fun clearCustomSlot(slotIndex: Long): WorkspaceSnapshot {
        val index = slotIndex.toInt()
        if (index in 0 until CustomThemeSlot.SLOT_COUNT) {
            themeStore.setCustomSlot(index, null)
            if (themeStore.themeId() == "${CustomThemeSlot.ID_PREFIX}${index + 1}") {
                themeStore.setThemeId(ThemeCatalog.default.id)
            }
        }
        return buildAndPublishSnapshot()
    }

    override fun pickBackgroundWallpaper(): CommandResult {
        val outcome = hostPort.pickBackgroundWallpaper()
        return CommandResult(
            requestId = "theme:pick_wallpaper",
            status = when {
                outcome.completed -> CommandStatus.COMPLETED
                outcome.accepted -> CommandStatus.ACCEPTED
                else -> CommandStatus.FAILED
            },
            resultingVersion = versionCounter.get(),
            errorCode = outcome.errorCode,
            message = outcome.message,
            retryable = outcome.retryable,
        )
    }

    override fun clearBackgroundWallpaper(): WorkspaceSnapshot {
        themeStore.setBackgroundUri(null)
        return buildAndPublishSnapshot()
    }

    override fun exportThemeJson(): ThemeExportResult = ThemeExportResult(
        schemaVersion = ThemeJsonCodec.SCHEMA_VERSION.toLong(),
        jsonPayload = ThemeJsonCodec.exportJson(themeStore),
    )

    override fun importThemeJson(jsonPayload: String): ThemeImportResult {
        val result = ThemeJsonCodec.importJson(themeStore, jsonPayload)
        if (result.applied) {
            buildAndPublishSnapshot()
        }
        return result
    }

    // --- Stage 2A: Instances, Instance Detail & Hardware / Connections ---

    override fun getInstanceDetail(instanceId: String): InstanceDetailData? =
        hostPort.readInstanceDetail(instanceId)

    override fun restartInstance(request: CommandRequest): CommandResult {
        if (!recordRequestId(request.requestId)) {
            return deduplicatedResult(request.requestId)
        }
        val record = findRecord(request.instanceId)
            ?: return rejectedResult(request.requestId, "INSTANCE_NOT_FOUND", "实例不存在，请刷新实例列表。")
        record.maintenance?.let { return rejectedResult(request.requestId, "COMPONENT_BUSY", it) }
        record.powerBlockReason?.let { return rejectedResult(request.requestId, "ARCH_UPGRADE_BUSY", it) }
        if (inFlightStarts.containsKey(record.id)) return deduplicatedResult(request.requestId)
        if (record.status != InstanceStatus.RUNNING && record.status != InstanceStatus.DISCONNECTED) {
            return rejectedResult(request.requestId, "INSTANCE_NOT_RUNNING", "仅运行中或会话断开的实例支持重启")
        }
        return submitLaunch(request, record, restart = true)
    }

    override fun cloneInstance(request: CommandRequest): CommandResult {
        if (!recordRequestId(request.requestId)) {
            return deduplicatedResult(request.requestId)
        }
        val record = findRecord(request.instanceId)
            ?: return rejectedResult(request.requestId, "INSTANCE_NOT_FOUND", "实例不存在，请刷新实例列表。")
        record.maintenance?.let { return rejectedResult(request.requestId, "COMPONENT_BUSY", it) }
        if (record.status == InstanceStatus.RUNNING || record.status == InstanceStatus.PREPARING) {
            return rejectedResult(request.requestId, "INSTANCE_RUNNING", "请先关机后再克隆实例，确保磁盘镜像一致")
        }
        val outcome = hostPort.cloneInstance(record.id)
        return mapMutationOutcome(request.requestId, outcome, refreshOnSuccess = true, defaultError = "CLONE_FAILED")
    }

    override fun resetInstanceState(request: CommandRequest): CommandResult {
        if (!recordRequestId(request.requestId)) {
            return deduplicatedResult(request.requestId)
        }
        val record = findRecord(request.instanceId)
            ?: return rejectedResult(request.requestId, "INSTANCE_NOT_FOUND", "实例不存在，请刷新实例列表。")
        record.maintenance?.let { return rejectedResult(request.requestId, "COMPONENT_BUSY", it) }
        if (record.liveSessionAlive) {
            return rejectedResult(request.requestId, "LIVE_SESSION_ACTIVE", "运行会话仍在线，请使用正常关机或强制断电")
        }
        if (inFlightStarts.containsKey(record.id) || record.status == InstanceStatus.PREPARING) {
            return rejectedResult(request.requestId, "START_IN_PROGRESS", "实例正在准备或启动，请稍后再复位")
        }
        val outcome = hostPort.resetInstanceState(record.id)
        return mapMutationOutcome(request.requestId, outcome, refreshOnSuccess = true, defaultError = "RESET_FAILED")
    }

    override fun deleteInstance(request: InstanceDeleteRequest): CommandResult {
        if (!recordRequestId(request.requestId)) {
            return deduplicatedResult(request.requestId)
        }
        if (request.confirmPhrase.trim() != DELETE_CONFIRM_PHRASE) {
            return rejectedResult(
                request.requestId,
                "DELETE_CONFIRM_MISMATCH",
                "请输入「$DELETE_CONFIRM_PHRASE」以确认永久删除该实例",
            )
        }
        val record = findRecord(request.instanceId)
            ?: return rejectedResult(request.requestId, "INSTANCE_NOT_FOUND", "实例不存在，请刷新实例列表。")
        record.maintenance?.let { return rejectedResult(request.requestId, "COMPONENT_BUSY", it) }
        if (record.status == InstanceStatus.RUNNING ||
            record.status == InstanceStatus.PREPARING ||
            record.status == InstanceStatus.SUSPENDED
        ) {
            return rejectedResult(
                request.requestId,
                "DELETE_RUNNING_FORBIDDEN",
                "实例当前处于运行或活动状态，请先彻底关机后再删除",
            )
        }
        val outcome = hostPort.deleteInstance(record.id)
        if (outcome.completed) settingsManager.replaceLastActiveInstanceIfUnchanged(record.id, null)
        return mapMutationOutcome(request.requestId, outcome, refreshOnSuccess = true, defaultError = "DELETE_FAILED")
    }

    override fun updateInstanceHardware(request: InstanceHardwareUpdateRequest): CommandResult {
        if (!recordRequestId(request.requestId)) {
            return deduplicatedResult(request.requestId)
        }
        val record = findRecord(request.instanceId)
            ?: return rejectedResult(request.requestId, "INSTANCE_NOT_FOUND", "实例不存在，请刷新实例列表。")
        record.maintenance?.let { return rejectedResult(request.requestId, "COMPONENT_BUSY", it) }
        if (record.status != InstanceStatus.STOPPED) {
            return rejectedResult(
                request.requestId,
                "HARDWARE_EDIT_REQUIRES_STOPPED",
                "请先关机后再调整硬件配额",
            )
        }
        if (request.cpuCores < 1L || request.cpuCores > 8L) {
            return rejectedResult(request.requestId, "INVALID_CPU", "vCPU 核数必须在 1 到 8 之间")
        }
        if (request.ramMb < 512L || request.ramMb > 16384L) {
            return rejectedResult(request.requestId, "INVALID_RAM", "内存配额必须在 512 MB 到 16384 MB 之间")
        }
        if (request.diskGb < record.diskGb) {
            return rejectedResult(request.requestId, "DISK_SHRINK_FORBIDDEN", "不支持缩减已有磁盘容量（当前 ${record.diskGb} GB）")
        }
        val outcome = hostPort.updateInstanceHardware(request)
        return mapMutationOutcome(request.requestId, outcome, refreshOnSuccess = true, defaultError = "HARDWARE_UPDATE_FAILED")
    }

    override fun exportInstanceBackup(request: CommandRequest): CommandResult {
        if (!recordRequestId(request.requestId)) {
            return deduplicatedResult(request.requestId)
        }
        val record = findRecord(request.instanceId)
            ?: return rejectedResult(request.requestId, "INSTANCE_NOT_FOUND", "实例不存在，请刷新实例列表。")
        record.maintenance?.let { return rejectedResult(request.requestId, "COMPONENT_BUSY", it) }
        if (record.status == InstanceStatus.RUNNING ||
            record.status == InstanceStatus.PREPARING ||
            record.status == InstanceStatus.SUSPENDED ||
            record.liveSessionAlive
        ) {
            return rejectedResult(
                request.requestId,
                "COLD_BACKUP_REQUIRES_STOPPED",
                "请先完全关机后再导出完整冷备份",
            )
        }
        val outcome = hostPort.exportInstanceBackup(record.id, request.requestId)
        return mapMutationOutcome(request.requestId, outcome, refreshOnSuccess = false, defaultError = "EXPORT_FAILED")
    }

    override fun openLocalEditor(instanceId: String): CommandResult {
        val record = findRecord(instanceId)
            ?: return rejectedResult("editor:$instanceId", "INSTANCE_NOT_FOUND", "实例不存在，请刷新实例列表。")
        record.maintenance?.let { return rejectedResult("editor:$instanceId", "COMPONENT_BUSY", it) }
        val outcome = hostPort.launchLocalEditor(record)
        return mapMutationOutcome("editor:$instanceId", outcome, refreshOnSuccess = false, defaultError = "EDITOR_FAILED")
    }

    override fun getHostHardwareInfo(): HostHardwareInfoData = hostPort.readHostHardwareInfo()

    override fun listSshProfiles(instanceId: String?): List<SshProfileData> =
        hostPort.listSshProfiles(instanceId)

    override fun saveSshProfile(profile: SshProfileData): CommandResult {
        if (profile.host.trim().isEmpty()) {
            return rejectedResult("ssh:save:${profile.id}", "INVALID_SSH_HOST", "SSH 主机地址不能为空")
        }
        if (profile.username.trim().isEmpty()) {
            return rejectedResult("ssh:save:${profile.id}", "INVALID_SSH_USER", "SSH 用户名不能为空")
        }
        if (profile.port < 1L || profile.port > 65535L) {
            return rejectedResult("ssh:save:${profile.id}", "INVALID_SSH_PORT", "SSH 端口必须在 1 到 65535 之间")
        }
        val outcome = hostPort.saveSshProfile(profile)
        return mapMutationOutcome("ssh:save:${profile.id}", outcome, refreshOnSuccess = false, defaultError = "SSH_SAVE_FAILED")
    }

    override fun deleteSshProfile(profileId: String): CommandResult {
        if (profileId.isBlank()) {
            return rejectedResult("ssh:delete", "INVALID_SSH_ID", "无效的 SSH 配置 ID")
        }
        val outcome = hostPort.deleteSshProfile(profileId)
        return mapMutationOutcome("ssh:delete:$profileId", outcome, refreshOnSuccess = false, defaultError = "SSH_DELETE_FAILED")
    }

    override fun listPortForwards(instanceId: String): List<PortForwardRuleData> =
        hostPort.listPortForwards(instanceId)

    override fun addPortForward(request: PortForwardMutationRequest): CommandResult {
        if (!recordRequestId(request.requestId)) {
            return deduplicatedResult(request.requestId)
        }
        val bindAddr = request.bindAddress.trim().ifEmpty { "127.0.0.1" }
        if (bindAddr != "127.0.0.1" && bindAddr != "0.0.0.0") {
            return rejectedResult(request.requestId, "INVALID_BIND_ADDRESS", "绑定地址仅支持 127.0.0.1 或已确认的 0.0.0.0")
        }
        if (bindAddr == "0.0.0.0" && !request.allowLanExposure) {
            return rejectedResult(request.requestId, "LAN_EXPOSURE_UNCONFIRMED", "暴露到 0.0.0.0 必须先经用户明确确认")
        }
        if (request.hostPort < 1024L || request.hostPort > 65535L) {
            return rejectedResult(request.requestId, "INVALID_HOST_PORT", "宿主端口必须在 1024 到 65535 之间（非特权端口）")
        }
        if (request.guestPort < 1L || request.guestPort > 65535L) {
            return rejectedResult(request.requestId, "INVALID_GUEST_PORT", "Guest 端口必须在 1 到 65535 之间")
        }
        val outcome = hostPort.addPortForward(request)
        return mapMutationOutcome(request.requestId, outcome, refreshOnSuccess = true, defaultError = "PORT_FORWARD_ADD_FAILED")
    }

    override fun togglePortForward(instanceId: String, ruleId: String, enabled: Boolean): CommandResult {
        val outcome = hostPort.togglePortForward(instanceId, ruleId, enabled)
        return mapMutationOutcome("pf:toggle:$ruleId", outcome, refreshOnSuccess = false, defaultError = "PORT_FORWARD_TOGGLE_FAILED")
    }

    override fun deletePortForward(instanceId: String, ruleId: String): CommandResult {
        val outcome = hostPort.deletePortForward(instanceId, ruleId)
        return mapMutationOutcome("pf:delete:$ruleId", outcome, refreshOnSuccess = true, defaultError = "PORT_FORWARD_DELETE_FAILED")
    }

    // --- Stage 2B: Distro Catalog & 4-Step Creation Wizard ---

    override fun listDistroCatalog(): List<DistroCatalogEntryData> =
        hostPort.listDistroCatalog()

    override fun openNativeInstaller(requestId: String, distroId: String, callback: (Result<CreateInstanceResultData>) -> Unit) {
        val launch = nativeInstaller
        if (!recordRequestId(requestId)) {
            callback(Result.success(CreateInstanceResultData(requestId, CommandStatus.DEDUPLICATED,
                null, "INSTALL_DUPLICATE", "原请求已提交，请核对实例列表。", false)))
        } else if (launch == null) {
            callback(Result.success(CreateInstanceResultData(requestId, CommandStatus.REJECTED,
                null, "INSTALL_UNAVAILABLE", "当前宿主无法打开安装向导。", true)))
        } else launch(requestId, distroId, callback)
    }

    override fun pickCustomRootfs(): CommandResult {
        val outcome = hostPort.pickCustomRootfs()
        return mapMutationOutcome("distro:pick_rootfs", outcome, refreshOnSuccess = false, defaultError = "PICK_ROOTFS_FAILED")
    }

    override fun importInstanceArchive(): CommandResult {
        // This Pigeon method has no request argument. Return the same unique
        // ID that the picker will use for its eventual terminal event.
        val id = "distro:import_archive:${UUID.randomUUID()}"
        val outcome = hostPort.importInstanceArchive(id)
        return mapMutationOutcome(id, outcome, refreshOnSuccess = false, defaultError = "IMPORT_ARCHIVE_FAILED")
    }

    override fun createInstance(request: CreateInstanceRequestData): CreateInstanceResultData {
        if (!recordRequestId(request.requestId)) {
            return CreateInstanceResultData(
                requestId = request.requestId,
                status = CommandStatus.DEDUPLICATED,
                createdInstanceId = null,
                errorCode = "COMMAND_DEDUPLICATED",
                message = "重复创建请求已忽略",
                retryable = false,
            )
        }
        val hostname = request.hostname.trim()
        if (!HOSTNAME_PATTERN.matches(hostname)) {
            return CreateInstanceResultData(
                requestId = request.requestId,
                status = CommandStatus.REJECTED,
                createdInstanceId = null,
                errorCode = "INVALID_HOSTNAME",
                message = "主机名仅支持字母、数字与连字符（1-63 位，不能以连字符开头）",
                retryable = false,
            )
        }
        val username = request.defaultUser.trim()
        if (!USERNAME_PATTERN.matches(username)) {
            return CreateInstanceResultData(
                requestId = request.requestId,
                status = CommandStatus.REJECTED,
                createdInstanceId = null,
                errorCode = "INVALID_USERNAME",
                message = "用户名须以小写字母或下划线开头，仅含小写字母/数字/_/-（2-32 位）",
                retryable = false,
            )
        }
        if (request.cpuCores < 1L || request.cpuCores > 8L) {
            return CreateInstanceResultData(
                requestId = request.requestId,
                status = CommandStatus.REJECTED,
                createdInstanceId = null,
                errorCode = "INVALID_CPU",
                message = "vCPU 核数须在 1 到 8 之间",
                retryable = false,
            )
        }
        if (request.ramMb < 512L || request.ramMb > 16384L) {
            return CreateInstanceResultData(
                requestId = request.requestId,
                status = CommandStatus.REJECTED,
                createdInstanceId = null,
                errorCode = "INVALID_RAM",
                message = "内存配额须在 512 MB 到 16384 MB 之间",
                retryable = false,
            )
        }
        if (request.diskGb < 2L || request.diskGb > 64L) {
            return CreateInstanceResultData(
                requestId = request.requestId,
                status = CommandStatus.REJECTED,
                createdInstanceId = null,
                errorCode = "INVALID_DISK",
                message = "磁盘容量须在 2 GB 到 64 GB 之间",
                retryable = false,
            )
        }
        if (request.enableSshForward && (request.sshHostPort < 1024L || request.sshHostPort > 65535L)) {
            return CreateInstanceResultData(
                requestId = request.requestId,
                status = CommandStatus.REJECTED,
                createdInstanceId = null,
                errorCode = "INVALID_SSH_PORT",
                message = "SSH 转发宿主端口须在 1024 到 65535 之间",
                retryable = false,
            )
        }

        val previousSelection = settingsManager.lastActiveInstanceId
        val result = hostPort.createInstance(request)
        if (result.status == CommandStatus.COMPLETED && !result.createdInstanceId.isNullOrBlank()) {
            settingsManager.replaceLastActiveInstanceIfUnchanged(previousSelection, result.createdInstanceId)
            buildAndPublishSnapshot()
        }
        return result
    }

    // --- Stage 2C: Settings Hub, Guest Features, Compat, Logs & About ---

    override fun getAppSettings(): AppSettingsData {
        val (sectionMotion, defaultMirror) = hostPort.readConfigPreferences()
        val (order, hidden) = hostPort.readDashboardLayout()
        return AppSettingsData(
            bootAutoStart = settingsManager.isBootAutoStartEnabled,
            updateCheckEnabled = settingsManager.isUpdateCheckEnabled,
            batteryPolicy = settingsManager.batteryPolicy.name,
            terminalCursorBlink = settingsManager.isTerminalCursorBlinkEnabled,
            terminalKeepScreenOn = settingsManager.isTerminalKeepScreenOn,
            terminalCanvasRenderer = settingsManager.isTerminalCanvasRendererEnabled,
            terminalBellHaptic = settingsManager.isTerminalBellHapticEnabled,
            terminalBellFlash = settingsManager.isTerminalBellFlashEnabled,
            acceleratorLaneEnabled = settingsManager.isAcceleratorLaneEnabled,
            stageTraceDiagnosticsEnabled = settingsManager.isStageTraceDiagnosticsEnabled,
            desktopClipboardSync = settingsManager.isDesktopClipboardSyncEnabled,
            umlDisplayShmEnabled = settingsManager.isUmlDisplayShmEnabled,
            sectionMotion = sectionMotion,
            defaultMirror = defaultMirror,
            dashboardCardOrder = order,
            dashboardHiddenCards = hidden,
            flutterShellEnabled = hostPort.isFlutterShellEnabled(),
        )
    }

    override fun updateAppSettings(settings: AppSettingsData): AppSettingsData {
        settingsManager.isBootAutoStartEnabled = settings.bootAutoStart
        settingsManager.isUpdateCheckEnabled = settings.updateCheckEnabled
        val policy = try {
            BatteryPolicy.valueOf(settings.batteryPolicy)
        } catch (_: IllegalArgumentException) {
            BatteryPolicy.BALANCED
        }
        settingsManager.batteryPolicy = policy
        settingsManager.isTerminalCursorBlinkEnabled = settings.terminalCursorBlink
        settingsManager.isTerminalKeepScreenOn = settings.terminalKeepScreenOn
        settingsManager.isTerminalCanvasRendererEnabled = settings.terminalCanvasRenderer
        settingsManager.isTerminalBellHapticEnabled = settings.terminalBellHaptic
        settingsManager.isTerminalBellFlashEnabled = settings.terminalBellFlash
        settingsManager.isAcceleratorLaneEnabled = settings.acceleratorLaneEnabled
        settingsManager.isStageTraceDiagnosticsEnabled = settings.stageTraceDiagnosticsEnabled
        settingsManager.isDesktopClipboardSyncEnabled = settings.desktopClipboardSync
        settingsManager.isUmlDisplayShmEnabled = settings.umlDisplayShmEnabled

        val validMotion = SectionMotion.fromKey(settings.sectionMotion).key
        val validMirror = DefaultMirror.fromKey(settings.defaultMirror).key
        hostPort.writeConfigPreferences(validMotion, validMirror)

        val validOrder = DashboardEditSpec.ensureCompleteOrder(
            DashboardEditSpec.parseOrder(settings.dashboardCardOrder.joinToString(",")),
        ).map { it.name }
        val validHidden = DashboardEditSpec.parseHidden(
            settings.dashboardHiddenCards.joinToString(","),
        ).map { it.name }
        hostPort.writeDashboardLayout(validOrder, validHidden)
        hostPort.setFlutterShellEnabled(settings.flutterShellEnabled)

        buildAndPublishSnapshot()
        return getAppSettings()
    }

    override fun setFlutterShellEnabled(enabled: Boolean): CommandResult {
        val outcome = hostPort.setFlutterShellEnabled(enabled)
        return mapMutationOutcome("settings:flutter_shell", outcome, refreshOnSuccess = false, defaultError = "SHELL_TOGGLE_FAILED")
    }

    override fun getGuestFeatures(instanceId: String?): GuestFeaturesSnapshotData {
        val page = hostPort.readGuestFeatures(readTarget(instanceId)?.id)
        // A default selection can supply display metadata, never a terminal draft.
        if (!instanceId.isNullOrBlank() && instanceId == page.instanceId) return page
        return page.copy(toolchainCommand = "", features = page.features.filterNot { it.profileId == "dev-toolchain" })
    }

    override fun dockerEngine(
        instanceId: String,
        action: DockerEngineAction,
        sessionGeneration: String?,
    ): DockerEngineSnapshot = hostPort.dockerEngine(instanceId, action, sessionGeneration)

    override fun getCompatExplanations(): List<CompatSectionData> =
        hostPort.readCompatExplanations()

    override fun getAppAboutInfo(): AppAboutInfoData =
        hostPort.readAppAboutInfo()

    override fun readLogs(kind: String, instanceId: String?): LogSnapshotData {
        if (kind == "app") return hostPort.readLogs("app", null)
        val target = readTarget(instanceId)
            ?: return LogSnapshotData("guest", "实例不可用，请重新选择", "", emptyList(), 0L)
        return hostPort.readLogs("guest", target.id)
    }

    override fun clearLogs(kind: String, instanceId: String?): CommandResult =
        logAction("clear", kind, instanceId, "LOG_CLEAR_FAILED", hostPort::clearLogs)

    override fun exportLogs(kind: String, instanceId: String?): CommandResult =
        logAction("export", kind, instanceId, "LOG_EXPORT_FAILED", hostPort::exportLogs)

    private fun logAction(
        action: String,
        kind: String,
        instanceId: String?,
        defaultError: String,
        perform: (String, String?) -> HostActionOutcome,
    ): CommandResult {
        val request = "logs:$action:$kind"
        // Only a pinned, still registered guest may be cleared or shared.
        val target = when (kind) {
            "app" -> null
            "guest" -> instanceId?.let(::findRecord)?.id
                ?: return rejectedResult(request, "INSTANCE_NOT_FOUND", "实例不可用，请重新选择")
            else -> return rejectedResult(request, "INVALID_LOG_KIND", "请选择日志来源")
        }
        return mapMutationOutcome(request, perform(kind, target), refreshOnSuccess = false, defaultError)
    }

    override fun getServerPowerStatus(): ServerPowerStatusData =
        hostPort.readServerPowerStatus()

    override fun openBatteryOptimizationSettings(): CommandResult {
        val outcome = hostPort.openBatteryOptimizationSettings()
        return mapMutationOutcome("server:open_battery_settings", outcome, refreshOnSuccess = false, defaultError = "BATTERY_SETTINGS_FAILED")
    }

    override fun getWatchdogStatus(instanceId: String): WatchdogStatusData =
        hostPort.readWatchdogStatus(instanceId)

    override fun setInstanceBootAutoStart(instanceId: String, enabled: Boolean): CommandResult {
        val outcome = hostPort.setInstanceBootAutoStart(instanceId, enabled)
        return mapMutationOutcome("server:boot_auto:$instanceId:$enabled", outcome, refreshOnSuccess = true, defaultError = "BOOT_AUTO_START_FAILED")
    }

    override fun setInstanceCrashWatchdog(instanceId: String, enabled: Boolean): CommandResult {
        val outcome = hostPort.setInstanceCrashWatchdog(instanceId, enabled)
        return mapMutationOutcome("server:watchdog:$instanceId:$enabled", outcome, refreshOnSuccess = true, defaultError = "WATCHDOG_FAILED")
    }

    private fun mapMutationOutcome(
        requestId: String,
        outcome: HostActionOutcome,
        refreshOnSuccess: Boolean,
        defaultError: String,
    ): CommandResult {
        return if (outcome.completed || outcome.accepted) {
            val ver = if (refreshOnSuccess) buildAndPublishSnapshot().version else versionCounter.get()
            CommandResult(
                requestId = requestId,
                status = if (outcome.completed) CommandStatus.COMPLETED else CommandStatus.ACCEPTED,
                resultingVersion = ver,
                errorCode = null,
                message = outcome.message,
                retryable = false,
            )
        } else {
            CommandResult(
                requestId = requestId,
                status = CommandStatus.FAILED,
                resultingVersion = versionCounter.get(),
                errorCode = outcome.errorCode ?: defaultError,
                message = outcome.message ?: "操作未能完成",
                retryable = outcome.retryable,
            )
        }
    }

    private fun readTarget(instanceId: String?): HostInstanceRecord? {
        if (instanceId != null) return findRecord(instanceId)
        return activeRecord(hostPort.listInstances())
    }

    private fun activeRecord(records: List<HostInstanceRecord>): HostInstanceRecord? {
        val savedId = settingsManager.lastActiveInstanceId
        if (savedId != null) {
            records.firstOrNull { it.id == savedId }?.let { return it }
            if (hostPort.confirmedMissing(savedId)) {
                settingsManager.replaceLastActiveInstanceIfUnchanged(savedId, null)
            }
            val latest = settingsManager.lastActiveInstanceId
            if (latest != savedId) records.firstOrNull { it.id == latest }?.let { return it }
        }
        // A display fallback is not a user selection.
        return records.firstOrNull { it.status == InstanceStatus.RUNNING && it.liveSessionAlive }
            ?: records.firstOrNull()
    }

    fun buildAndPublishSnapshot(): WorkspaceSnapshot = synchronized(snapshotLock) {
        val records = hostPort.listInstances()
        val active = activeRecord(records)
        val telemetry = hostPort.readTelemetry(active?.id)
        val capabilities = hostPort.readCapabilities()
        val theme = buildThemeTokens(capabilities)

        val summaries = records.map { rec ->
            val launch = inFlightStarts[rec.id]
            val restarting = launch?.action == "restart"
            // The previous boot may still be RUNNING or have reached STOPPED.
            // Neither is the result of the replacement launch.
            val starting = restarting || launch?.action == "project" || (launch != null && !rec.liveSessionAlive)
            val effectiveStatus = when {
                rec.maintenance != null -> InstanceStatus.UNAVAILABLE
                restarting -> InstanceStatus.PREPARING
                rec.blocked -> InstanceStatus.UNAVAILABLE
                starting && rec.status in startTransitionStates -> InstanceStatus.PREPARING
                rec.status == InstanceStatus.RUNNING && !rec.liveSessionAlive -> InstanceStatus.DISCONNECTED
                else -> rec.status
            }
            val canOpenDesktop = DesktopEntryPolicy.effectiveCanLaunchDesktop(
                instanceRunning = effectiveStatus == InstanceStatus.RUNNING,
                supportsRfbDisplay = rec.supportsRfbDisplay,
            )
            InstanceSummary(
                id = rec.id,
                name = rec.name,
                hostname = rec.hostname,
                distroId = rec.distroId,
                status = effectiveStatus,
                engineId = rec.engineId,
                engineLabel = rec.engineLabel,
                cpuCores = rec.cpuCores,
                ramMb = rec.ramMb,
                diskGb = rec.diskGb,
                canOpenTerminal = effectiveStatus == InstanceStatus.RUNNING,
                canOpenDesktop = canOpenDesktop,
                canLaunch = effectiveStatus == InstanceStatus.STOPPED ||
                    effectiveStatus == InstanceStatus.SUSPENDED,
                canStop = rec.powerBlockReason == null && (effectiveStatus == InstanceStatus.RUNNING ||
                    (effectiveStatus == InstanceStatus.PREPARING && !starting) ||
                    effectiveStatus == InstanceStatus.DISCONNECTED),
                statusDetail = rec.maintenance ?: rec.powerBlockReason ?: when {
                    restarting -> "正在重启 Linux，终端就绪后可连接"
                    starting && effectiveStatus == InstanceStatus.PREPARING ->
                        rec.statusDetail?.takeIf { rec.status == InstanceStatus.PREPARING && it.isNotBlank() }
                            ?: "正在启动 Linux，终端就绪后可连接"
                    else -> rec.statusDetail
                },
            )
        }

        // An unreadable metadata file can disappear for a sample. Only a
        // confirmed deletion or a terminal state can retire a pending stop.
        val missing = mutableMapOf<String, Boolean>()
        fun deleted(id: String) = missing.getOrPut(id) { hostPort.confirmedMissing(id) }
        if (inFlightStops.isNotEmpty()) {
            val states = summaries.associate { it.id to it.status }
            inFlightStops.entries.removeAll { (id, stop) ->
                val settled = when (states[id]) {
                    null -> deleted(id)
                    InstanceStatus.STOPPED, InstanceStatus.SUSPENDED, InstanceStatus.ERROR -> true
                    else -> false
                }
                if (settled && pendingCommand == stop) pendingCommand = null
                settled
            }
        }
        val error = lastError
        val errorId = error?.instanceId
        if (error?.code == "STOP_FAILED" && errorId != null) {
            val status = summaries.firstOrNull { it.id == errorId }?.status
            if (status == InstanceStatus.STOPPED || status == InstanceStatus.SUSPENDED ||
                (status == null && deleted(errorId))) lastError = null
        }

        // Clear pending command only when the target reaches a terminal state
        // for that action (never wipe an accepted async start while FileStore is
        // still transitioning out of STOPPED).
        val currentPending = pendingCommand
        if (currentPending != null) {
            val pendingTarget = summaries.firstOrNull { it.id == currentPending.instanceId }
            val shouldClear = when {
                currentPending.action == "restart" || currentPending.action == "project" -> false
                pendingTarget == null -> deleted(currentPending.instanceId)
                currentPending.action == "start" ->
                    pendingTarget.status == InstanceStatus.RUNNING ||
                        pendingTarget.status == InstanceStatus.ERROR ||
                        pendingTarget.status == InstanceStatus.DISCONNECTED ||
                        pendingTarget.status == InstanceStatus.UNAVAILABLE
                currentPending.action == "stop" || currentPending.action == "force_stop" -> false
                else -> true
            }
            if (shouldClear) {
                pendingCommand = null
                inFlightStarts.remove(currentPending.instanceId, currentPending)
            }
        }

        val (recLabel, recDetail) = hostPort.recommendationSummary()
        val snapshot = WorkspaceSnapshot(
            version = versionCounter.incrementAndGet(),
            activeInstanceId = active?.id,
            instances = summaries,
            telemetry = telemetry,
            theme = theme,
            capabilities = capabilities,
            lastError = lastError,
            pendingCommand = pendingCommand,
            recommendationLabel = recLabel,
            recommendationDetail = recDetail,
        )
        lastSnapshot = snapshot
        onSnapshotUpdated?.invoke(snapshot)
        snapshot
    }

    internal fun buildThemeTokens(capabilities: HostCapabilities): ThemeTokens {
        val systemDark = hostPort.isSystemDark()
        val appTheme = themeStore.resolveForMode(systemDark)
        val pureBlack = appTheme.isDark && themeStore.uiPureBlack()
        val oe3 = Oe3Colors.resolve(appTheme, pureBlack = pureBlack)

        val glassMode = when (themeStore.uiGlassMode()) {
            "off" -> GlassModeValue.OFF
            "always" -> GlassModeValue.ALWAYS
            else -> GlassModeValue.AUTO
        }
        val glassLevel = themeStore.uiGlassLevelKeyOrNull()
        val deviceCapped = themeStore.uiGlassDeviceCap() == "l0"
        val glassTier = when {
            capabilities.reduceTransparency || capabilities.highContrast || capabilities.lowRamDevice ->
                GlassTierValue.SOLID
            glassMode == GlassModeValue.OFF -> GlassTierValue.SOLID
            glassMode == GlassModeValue.AUTO && (glassLevel == "none" || deviceCapped) -> GlassTierValue.SOLID
            glassMode == GlassModeValue.ALWAYS -> GlassTierValue.FULL
            // Fresh AUTO uses Prism. Explicit frost, off and device constraints survive imports.
            glassLevel == null || glassLevel == "ultra" -> GlassTierValue.FULL
            else -> GlassTierValue.LIGHT
        }

        val modeValue = when (themeStore.mode()) {
            ThemeStore.Mode.SYSTEM -> ThemeModeValue.SYSTEM
            ThemeStore.Mode.LIGHT -> ThemeModeValue.LIGHT
            ThemeStore.Mode.DARK -> ThemeModeValue.DARK
            ThemeStore.Mode.FIXED -> ThemeModeValue.FIXED
        }

        val bgUri = themeStore.backgroundUri()
        val bgPath = hostPort.resolveWallpaperFilePath(bgUri)
        val terminalUri = themeStore.resolvedTerminalWallpaperUri()
        val terminalPath = if (terminalUri == bgUri) bgPath else hostPort.resolveWallpaperFilePath(terminalUri)
        val slots = themeStore.customSlots().mapIndexed { idx, slot ->
            slot?.let {
                CustomThemeSlotData(
                    slotIndex = idx.toLong(),
                    name = it.name,
                    isDark = it.isDark,
                    backgroundArgb = it.background.toLong() and 0xFFFFFFFFL,
                    surfaceArgb = it.surface.toLong() and 0xFFFFFFFFL,
                    primaryArgb = it.primary.toLong() and 0xFFFFFFFFL,
                    accentArgb = it.accent.toLong() and 0xFFFFFFFFL,
                    textArgb = it.text.toLong() and 0xFFFFFFFFL,
                    textDimArgb = it.textDim.toLong() and 0xFFFFFFFFL,
                    terminalBgArgb = it.terminalBackground.toLong() and 0xFFFFFFFFL,
                    terminalFgArgb = it.terminalForeground.toLong() and 0xFFFFFFFFL,
                )
            }
        }

        return ThemeTokens(
            themeId = appTheme.id,
            mode = modeValue,
            isDark = appTheme.isDark,
            pureBlack = pureBlack,
            glassMode = glassMode,
            glassTier = glassTier,
            navStyle = themeStore.uiNavStyle(),
            fontChoice = themeStore.uiFontChoice(),
            surfaceOpacityPercent = themeStore.uiSurfaceOpacityPercent().toLong(),
            // The Flutter card default is independent from the legacy button default.
            cornerRadiusDp = themeStore.explicitCornerRadiusDp()?.toLong() ?: -1L,
            textScaleMode = if (themeStore.textScaleMode() == OeTextScaleMode.Custom) "custom" else "follow_system",
            textScalePercent = themeStore.textScalePercent().toLong(),
            backgroundArgb = oe3.background.toLong() and 0xFFFFFFFFL,
            surfaceArgb = oe3.surface.toLong() and 0xFFFFFFFFL,
            surfaceRaisedArgb = oe3.surfaceRaised.toLong() and 0xFFFFFFFFL,
            primaryArgb = oe3.primary.toLong() and 0xFFFFFFFFL,
            accentArgb = oe3.accent.toLong() and 0xFFFFFFFFL,
            textArgb = oe3.onSurface.toLong() and 0xFFFFFFFFL,
            textDimArgb = oe3.onSurfaceVariant.toLong() and 0xFFFFFFFFL,
            terminalBgArgb = appTheme.terminalBackground.toLong() and 0xFFFFFFFFL,
            terminalFgArgb = appTheme.terminalForeground.toLong() and 0xFFFFFFFFL,
            telemetryGlowArgb = themeStore.telemetryGlow()?.let { it.toLong() and 0xFFFFFFFFL },
            customAccentArgb = themeStore.customAccent()?.let { it.toLong() and 0xFFFFFFFFL },
            customTextArgb = themeStore.customText()?.let { it.toLong() and 0xFFFFFFFFL },
            terminalCustomFgArgb = themeStore.terminalCustomForeground()?.let { it.toLong() and 0xFFFFFFFFL },
            terminalPromptAccentArgb = themeStore.terminalPromptAccent()?.let { it.toLong() and 0xFFFFFFFFL },
            backgroundUri = bgUri,
            backgroundFilePath = bgPath,
            terminalScrimAlpha = themeStore.terminalScrimAlpha().toLong(),
            terminalFontSizeSp = themeStore.terminalFontSizeSp().toLong(),
            terminalLetterSpacingEm = themeStore.terminalLetterSpacingEm().toDouble(),
            terminalLineSpacingPx = themeStore.terminalLineSpacingPx().toDouble(),
            terminalBackgroundFilePath = terminalPath,
            cursorBlink = settingsManager.isTerminalCursorBlinkEnabled,
            customSlots = slots,
            ansiColors = appTheme.ansi.map { it.toLong() and 0xFFFFFFFFL },
        )
    }

    private fun findRecord(instanceId: String): HostInstanceRecord? =
        hostPort.listInstances().firstOrNull { it.id == instanceId }

    private fun deduplicatedResult(requestId: String) = CommandResult(
        requestId = requestId,
        status = CommandStatus.DEDUPLICATED,
        resultingVersion = versionCounter.get(),
        errorCode = "COMMAND_DEDUPLICATED",
        message = "重复请求已忽略",
        retryable = false,
    )

    private fun rejectedResult(requestId: String, code: String, message: String) = CommandResult(
        requestId = requestId,
        status = CommandStatus.REJECTED,
        resultingVersion = versionCounter.get(),
        errorCode = code,
        message = message,
        retryable = false,
    )

    companion object {
        private const val MAX_SEEN_REQUEST_IDS = 512
        const val DELETE_CONFIRM_PHRASE = "确认删除"
        private val HOSTNAME_PATTERN = Regex("^[a-zA-Z0-9][a-zA-Z0-9-]{0,62}$")
        private val USERNAME_PATTERN = Regex("^[a-z_][a-z0-9_-]{1,31}$")
    }
}
