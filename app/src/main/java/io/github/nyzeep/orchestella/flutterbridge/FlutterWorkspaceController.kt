package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.DesktopEntryPolicy
import io.github.nyzeep.orchestella.SettingsManager
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Colors
import io.github.nyzeep.orchestella.ui.theme.CustomThemeSlot
import io.github.nyzeep.orchestella.ui.theme.OeTextScaleMode
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Decoupled Android host port so [FlutterWorkspaceController] is 100% pure-JVM
 * unit testable without spinning up a FlutterEngine or Robolectric.
 */
interface WorkspaceHostPort {
    fun listInstances(): List<HostInstanceRecord>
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
    private val onSnapshotUpdated: ((WorkspaceSnapshot) -> Unit)? = null,
) : OrchestellaHostApi {

    private val versionCounter = AtomicLong(0L)
    private val snapshotLock = Any()
    private val seenRequestLock = Any()
    private val seenRequestIds = LinkedHashSet<String>()
    private val inFlightStarts = ConcurrentHashMap.newKeySet<String>()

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

    /**
     * Called when host Activity resumes after delegating launch to MainActivity:
     * clears an accepted start pending marker if the backend instance never left
     * STOPPED/SUSPENDED (e.g. user pressed Back without starting).
     */
    fun reconcilePendingOnHostResume() {
        val current = pendingCommand ?: return
        if (current.action != "start") return
        val record = findRecord(current.instanceId)
        if (record == null ||
            record.status == InstanceStatus.STOPPED ||
            record.status == InstanceStatus.SUSPENDED
        ) {
            pendingCommand = null
            inFlightStarts.remove(current.instanceId)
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
                message = "未找到指定实例：$instanceId",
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
            ?: return rejectedResult(request.requestId, "INSTANCE_NOT_FOUND", "实例不存在：${request.instanceId}")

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
        val existingPending = pendingCommand
        if ((existingPending != null &&
                existingPending.action == "start" &&
                existingPending.instanceId == record.id) ||
            !inFlightStarts.add(record.id)
        ) {
            return deduplicatedResult(request.requestId)
        }

        pendingCommand = PendingCommandInfo(
            requestId = request.requestId,
            instanceId = record.id,
            action = "start",
        )
        val outcome = try {
            hostPort.requestStartInstance(record.id)
        } catch (ex: Exception) {
            inFlightStarts.remove(record.id)
            pendingCommand = null
            HostActionOutcome(
                accepted = false,
                errorCode = "START_EXCEPTION",
                message = ex.message ?: "启动实例异常",
                retryable = true,
            )
        }

        return if (outcome.accepted || outcome.completed) {
            if (outcome.completed) {
                inFlightStarts.remove(record.id)
                pendingCommand = null
            }
            lastError = null
            settingsManager.lastActiveInstanceId = record.id
            val snap = buildAndPublishSnapshot()
            // Accepted start stays ACCEPTED (preparing), NEVER optimistically RUNNING.
            CommandResult(
                requestId = request.requestId,
                status = if (outcome.completed) CommandStatus.COMPLETED else CommandStatus.ACCEPTED,
                resultingVersion = snap.version,
                errorCode = null,
                message = outcome.message ?: "启动请求已提交",
                retryable = false,
            )
        } else {
            inFlightStarts.remove(record.id)
            pendingCommand = null
            val err = BridgeError(
                code = outcome.errorCode ?: "START_FAILED",
                message = outcome.message ?: "实例启动失败",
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

    override fun stopInstance(request: CommandRequest): CommandResult {
        if (!recordRequestId(request.requestId)) {
            return deduplicatedResult(request.requestId)
        }
        val record = findRecord(request.instanceId)
            ?: return rejectedResult(request.requestId, "INSTANCE_NOT_FOUND", "实例不存在：${request.instanceId}")

        inFlightStarts.remove(record.id)
        val outcome = hostPort.requestStopInstance(record.id, request.force)
        return if (outcome.accepted || outcome.completed) {
            pendingCommand = if (outcome.completed) {
                null
            } else {
                PendingCommandInfo(
                    requestId = request.requestId,
                    instanceId = record.id,
                    action = if (request.force) "force_stop" else "stop",
                )
            }
            lastError = null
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
            pendingCommand = null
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
            ?: return rejectedResult(request.requestId, "INSTANCE_NOT_FOUND", "实例不存在：${request.instanceId}")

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
            ?: return rejectedResult(request.requestId, "INSTANCE_NOT_FOUND", "实例不存在：${request.instanceId}")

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

    fun buildAndPublishSnapshot(): WorkspaceSnapshot = synchronized(snapshotLock) {
        val records = hostPort.listInstances()
        val savedId = settingsManager.lastActiveInstanceId
        val active = records.firstOrNull { it.id == savedId }
            ?: records.firstOrNull { it.status == InstanceStatus.RUNNING && it.liveSessionAlive }
            ?: records.firstOrNull()
        val telemetry = hostPort.readTelemetry(active?.id)
        val capabilities = hostPort.readCapabilities()
        val theme = buildThemeTokens(capabilities)

        val summaries = records.map { rec ->
            val effectiveStatus = when {
                rec.blocked -> InstanceStatus.UNAVAILABLE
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
                canStop = effectiveStatus == InstanceStatus.RUNNING ||
                    effectiveStatus == InstanceStatus.PREPARING ||
                    effectiveStatus == InstanceStatus.DISCONNECTED,
                statusDetail = rec.statusDetail,
            )
        }

        // Clear pending command only when the target reaches a terminal state
        // for that action (never wipe an accepted async start while FileStore is
        // still transitioning out of STOPPED).
        val currentPending = pendingCommand
        if (currentPending != null) {
            val pendingTarget = summaries.firstOrNull { it.id == currentPending.instanceId }
            val shouldClear = when {
                pendingTarget == null -> true
                currentPending.action == "start" ->
                    pendingTarget.status == InstanceStatus.RUNNING ||
                        pendingTarget.status == InstanceStatus.ERROR ||
                        pendingTarget.status == InstanceStatus.DISCONNECTED ||
                        pendingTarget.status == InstanceStatus.UNAVAILABLE
                currentPending.action == "stop" || currentPending.action == "force_stop" ->
                    pendingTarget.status == InstanceStatus.STOPPED ||
                        pendingTarget.status == InstanceStatus.SUSPENDED ||
                        pendingTarget.status == InstanceStatus.ERROR
                else -> true
            }
            if (shouldClear) {
                pendingCommand = null
                inFlightStarts.remove(currentPending.instanceId)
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

    private fun buildThemeTokens(capabilities: HostCapabilities): ThemeTokens {
        val systemDark = hostPort.isSystemDark()
        val appTheme = themeStore.resolveForMode(systemDark)
        val pureBlack = appTheme.isDark && themeStore.uiPureBlack()
        val oe3 = Oe3Colors.resolve(appTheme, pureBlack = pureBlack)

        val glassMode = when (themeStore.uiGlassMode()) {
            "off" -> GlassModeValue.OFF
            "always" -> GlassModeValue.ALWAYS
            else -> GlassModeValue.AUTO
        }
        val legacyGlassOff = themeStore.uiGlassLevelKeyOrNull() == "none"
        val deviceCapped = themeStore.uiGlassDeviceCap() == "l0"
        val glassTier = when {
            capabilities.reduceTransparency || capabilities.highContrast || capabilities.lowRamDevice ->
                GlassTierValue.SOLID
            glassMode == GlassModeValue.OFF -> GlassTierValue.SOLID
            glassMode == GlassModeValue.AUTO && (legacyGlassOff || deviceCapped) -> GlassTierValue.SOLID
            glassMode == GlassModeValue.ALWAYS -> GlassTierValue.FULL
            themeStore.uiGlassLevel() == "ultra" -> GlassTierValue.FULL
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
            cornerRadiusDp = themeStore.cornerRadiusDp().toLong(),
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
            customAccentArgb = themeStore.customAccent()?.let { it.toLong() and 0xFFFFFFFFL },
            customTextArgb = themeStore.customText()?.let { it.toLong() and 0xFFFFFFFFL },
            backgroundUri = bgUri,
            backgroundFilePath = bgPath,
            terminalScrimAlpha = themeStore.terminalScrimAlpha().toLong(),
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
    }
}
