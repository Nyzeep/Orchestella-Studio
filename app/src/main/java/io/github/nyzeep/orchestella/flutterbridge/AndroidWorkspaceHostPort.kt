package io.github.nyzeep.orchestella.flutterbridge

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.time.Clock
import io.github.nyzeep.orchestella.BuildConfig
import io.github.nyzeep.orchestella.DevToolchainPolicy
import io.github.nyzeep.orchestella.BatteryOptimizationHelper
import io.github.nyzeep.orchestella.PvmCompileGate
import io.github.nyzeep.orchestella.SettingsManager
import io.github.nyzeep.orchestella.ColdBackupGuard
import io.github.nyzeep.orchestella.DesktopEntryPolicy
import io.github.nyzeep.orchestella.DesktopLaunchIntent
import io.github.nyzeep.orchestella.DistroCreatabilityProjection
import io.github.nyzeep.orchestella.ExecutionSessionRegistry
import io.github.nyzeep.orchestella.ExecutionStrategyPresentation
import io.github.nyzeep.orchestella.RootVolumeUsage
import io.github.nyzeep.orchestella.GuestConsoleLogWriter
import io.github.nyzeep.orchestella.HostHardwareDetector
import io.github.nyzeep.orchestella.InstanceActionSafety
import io.github.nyzeep.orchestella.InstanceCrashWatchdog
import io.github.nyzeep.orchestella.ArchPowerGuard
import io.github.nyzeep.orchestella.InstanceDetailActionRules
import io.github.nyzeep.orchestella.InstanceHardwareConfigEditor
import io.github.nyzeep.orchestella.InstanceLaunchGuard
import io.github.nyzeep.orchestella.LaunchDiagnosticStore
import io.github.nyzeep.orchestella.GuestFeatureSessionPolicy
import io.github.nyzeep.orchestella.LocalEditorActivity
import io.github.nyzeep.orchestella.LocalEditorReadiness
import io.github.nyzeep.orchestella.OfflineInstanceStopReset
import io.github.nyzeep.orchestella.OrchestellaForegroundService
import io.github.nyzeep.orchestella.PackagedAssetStreams
import io.github.nyzeep.orchestella.PortForwardingRuleValidator
import io.github.nyzeep.orchestella.QemuInstanceLauncher
import io.github.nyzeep.orchestella.ServerLeaseRegistry
import io.github.nyzeep.orchestella.StandaloneUmlPreflightProbe
import io.github.nyzeep.orchestella.TerminalActivity
import io.github.nyzeep.orchestella.UmlInstanceLauncher
import io.github.nyzeep.orchestella.UmlGuestMaintenance
import io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingEngine
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule
import io.github.nyzeep.orchestella.runtime.contract.Protocol
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig
import io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry
import io.github.nyzeep.orchestella.runtime.distro.OfficialAlpineCatalog
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog.VersionedInstall
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog
import io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceRootfsProvisioner.ProvisionPhase
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.runtime.network.PortForwardingManager
import io.github.nyzeep.orchestella.ssh.SshProfile
import io.github.nyzeep.orchestella.ssh.SshProfileDraft
import io.github.nyzeep.orchestella.ssh.SshProfileStore
import io.github.nyzeep.orchestella.ssh.clientUri
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3DistroIcons
import io.github.nyzeep.orchestella.ui.oe3.motion.Oe3MotionSystem
import io.github.nyzeep.orchestella.ui.screens.config.ConfigPreferences
import io.github.nyzeep.orchestella.ui.screens.config.DefaultMirror
import io.github.nyzeep.orchestella.ui.screens.config.SectionMotion
import io.github.nyzeep.orchestella.ui.screens.config.SharedPreferencesConfigStore
import io.github.nyzeep.orchestella.ui.screens.dashboard.DashboardEditSpec
import io.github.nyzeep.orchestella.ui.screens.dashboard.SharedPreferencesDashboardEditStore
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.BindException
import java.nio.charset.StandardCharsets
import java.util.UUID

internal fun projectedInstanceStatus(state: InstanceLifecycle.State, live: Boolean, launching: Boolean): InstanceStatus =
    when (state) {
        InstanceLifecycle.State.RUNNING -> when {
            live -> InstanceStatus.RUNNING
            launching -> InstanceStatus.PREPARING
            else -> InstanceStatus.DISCONNECTED
        }
        InstanceLifecycle.State.PROVISIONING -> InstanceStatus.PREPARING
        InstanceLifecycle.State.STOPPED,
        InstanceLifecycle.State.CREATED -> if (launching) InstanceStatus.PREPARING else InstanceStatus.STOPPED
        InstanceLifecycle.State.SUSPENDED -> if (launching) InstanceStatus.PREPARING else InstanceStatus.SUSPENDED
        InstanceLifecycle.State.INTERRUPTED,
        InstanceLifecycle.State.CRASHED -> InstanceStatus.ERROR
    }

internal fun maintenanceStatus(phase: String): String? = when (phase) {
    "IDLE" -> null
    "CHECKING" -> "正在检查来宾组件，请等待检查结束。"
    "APPLYING" -> "正在更新来宾组件并验证副本，请勿启动或修改实例。"
    "STOP_UNCONFIRMED" -> "维护进程退出未确认，原盘仍锁定。请先核对运行状态和备份。"
    else -> "组件维护状态待核对，请稍后刷新。"
}

private fun launchDetail(instanceId: String, launching: Boolean): String? {
    if (!launching) return null
    val progress = UmlInstanceLauncher.currentProvisionProgress(instanceId)
        ?: return "正在启动 Linux，终端就绪后可连接"
    return firstBootDetail(progress, SystemClock.elapsedRealtimeNanos())
}

internal fun firstBootDetail(progress: UmlInstanceLauncher.ProvisionProgress, nowNanos: Long): String {
    val phase = when (progress.phase()) {
        ProvisionPhase.VERIFYING_SEED -> "校验镜像"
        ProvisionPhase.CHECKING_STORAGE -> "检查空间"
        ProvisionPhase.STAGING_TOOLS -> "准备工具"
        ProvisionPhase.BOOTSTRAPPING_EXTRACTOR -> "准备解包"
        ProvisionPhase.EXTRACTING -> "解包和配置系统"
        ProvisionPhase.SYNCING -> "同步磁盘"
        ProvisionPhase.PUBLISHED -> "系统盘已就绪"
    }
    val seconds = (nowNanos - progress.startedNanos()).coerceAtLeast(0L) / 1_000_000_000L
    val elapsed = if (seconds < 60) "${seconds}秒" else "${seconds / 60}分${seconds % 60}秒"
    return "首次装配 · $phase · 已用$elapsed"
}

/** VM lifecycle status means the emulator is alive, not that a guest command can run. */
internal fun qemuTerminalStatusDetail(shellReady: Boolean, provisioned: Boolean): String = when {
    shellReady -> "终端已就绪，可输入命令"
    provisioned -> "虚拟机已启动，等待终端提示符"
    else -> "虚拟机已启动，正在准备 Linux"
}

internal fun projectPortForwardRule(
    instanceId: String,
    rule: PortForwardingRule,
    engine: PortForwardingEngine.Live?,
): PortForwardRuleData {
    val controlled = PortForwardingEngine.Live.supportsControlledTcpUdp(rule)
    val supported = controlled && (engine == null || engine.supportsRule(rule))
    val listeningAddress = engine?.takeIf { supported && it.isApplied(rule) }?.boundAddress(rule)
    val applied = listeningAddress != null
    val statusLabel = when {
        PortForwardingRule.isReservedHostPort(rule.hostPort()) -> "宿主编译通道保留端口"
        !controlled -> "仅支持 127.0.0.1 或已确认的 0.0.0.0"
        !supported -> "当前运行时不支持此规则"
        applied && engine?.isTransportReady == false -> "本机已监听，等待实例转发通道就绪"
        applied -> "已在当前会话生效"
        rule.isLanExposed() -> if (engine == null) "已保存，启动后需确认开启" else "已关闭，开启前需确认当前网络"
        // Pausing the listener is session-only; its saved rule is not removed.
        engine != null -> when (engine.inactiveReason(rule)) {
            PortForwardingEngine.Live.InactiveReason.PORT_UNAVAILABLE ->
                "启动时本机端口绑定失败，请释放端口后开启或编辑规则换端口"
            PortForwardingEngine.Live.InactiveReason.RESTORE_FAILED -> "启动时未能恢复监听，请检查网络后重新开启"
            PortForwardingEngine.Live.InactiveReason.PAUSED -> "本次会话已暂停，重启后自动恢复"
            else -> "当前会话未启用"
        }
        else -> "已保存，启动会话后应用"
    }
    return PortForwardRuleData(
        id = rule.id(),
        instanceId = instanceId,
        protocol = if (rule.protocol() == Protocol.UDP) PortProtocolValue.UDP else PortProtocolValue.TCP,
        hostPort = rule.hostPort().toLong(),
        guestPort = rule.guestPort().toLong(),
        description = rule.description(),
        statusLabel = statusLabel,
        enabled = applied,
        canToggle = engine != null && supported,
        bindAddress = listeningAddress ?: rule.bindAddress(),
        lanExposed = rule.isLanExposed(),
    )
}

private fun qemuTerminalStatusDetail(
    live: ExecutionSessionRegistry.LiveSession?,
    provisioned: Boolean,
): String? {
    if (live == null || live.rawSession() !is QemuInstanceLauncher.Session) return null
    // Read the same holder used for liveness. A replaced session must not inherit
    // the first prompt from the preceding boot, and merely opening it is not proof.
    return qemuTerminalStatusDetail(live.holder().screenModel.hasObservedShellPrompt(), provisioned)
}

/**
 * Production Android host adapter binding [FlutterWorkspaceController] to
 * Orchestella's authoritative Java/Kotlin instance store, live sessions,
 * native TerminalActivity / DesktopActivity intents and application preferences.
 */
class AndroidWorkspaceHostPort(
    private val activity: Activity,
    private val instanceStore: InstanceLifecycle.FileStore,
    private val onStartRequested: (String) -> HostActionOutcome,
    private val onStopRequested: (String, Boolean) -> HostActionOutcome,
    private val onPickWallpaperRequested: () -> HostActionOutcome = {
        HostActionOutcome(accepted = false, errorCode = "PICKER_UNAVAILABLE", message = "未挂载系统壁纸选择器")
    },
    private val onExportBackupRequested: (String, String) -> HostActionOutcome = { _, _ ->
        HostActionOutcome(accepted = false, errorCode = "BACKUP_UNAVAILABLE", message = "未挂载冷备份导出器")
    },
    private val onRestartRequested: (String) -> HostActionOutcome = { id ->
        onStopRequested(id, false)
    },
    private val onImportArchiveRequested: (String) -> HostActionOutcome = {
        HostActionOutcome(accepted = false, errorCode = "IMPORT_UNAVAILABLE", message = "未挂载归档导入器")
    },
) : WorkspaceHostPort {

    private val appContext: Context = activity.applicationContext
    private val configPreferences = ConfigPreferences(SharedPreferencesConfigStore(appContext))
    private val dashboardEditStore = SharedPreferencesDashboardEditStore(appContext)
    private val lifecycleController = InstanceLifecycle.Controller(instanceStore, Clock.systemUTC())
    private val sshProfileStore = SshProfileStore(appContext)
    // Android replaces the app process on install. No APK scan or payload hashing on list refresh.
    private val umlProfiles by lazy { StandaloneUmlPreflightProbe.installedProfiles(appContext) }
    private val fastCreationEnabled get() = umlProfiles.fast() && BuildConfig.UML_ROOTFS_DOWNLOAD_ENABLED

    private fun hostPageSizeBytes(): Long =
        StandaloneUmlPreflightProbe.detectHostPageSizeBytes().toLong()

    private fun umlLaunchBlocker(instance: InstanceLifecycle.Instance): String? {
        val strategy = instance.executionIdentity().strategy()
        if (!strategy.isKnown || strategy.strategy() != FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL) {
            return null
        }
        return umlProfileBlocker(instance.kernelProfile(), instance.distro().id(), umlProfiles,
            hostPageSizeBytes(), instance.distro().version())
            ?.let { "$it。实例与原盘已保留，可导出冷备份并在兼容设备上恢复。" }
    }

    override fun confirmedMissing(instanceId: String): Boolean = synchronized(instanceStore.stateMonitor()) {
        // A failed list or corrupt record must not erase a valid user choice.
        // Only check the app-private store and never resolve an arbitrary path.
        val directory = appContext.filesDir.toPath().resolve("instances")
        if (runCatching { UUID.fromString(instanceId) }.isFailure) return@synchronized true
        Files.isDirectory(directory) && Files.notExists(directory.resolve("$instanceId.properties"))
    }

    override fun listInstances(): List<HostInstanceRecord> {
        val instances = try {
            instanceStore.list()
        } catch (error: IOException) {
            Log.w(TAG, WorkspaceFailure.INSTANCE_LIST_FAILED.logLine(error))
            return emptyList()
        }
        return instances.map { instance ->
            val live = ExecutionSessionRegistry.getLiveSession(instance.id())
            val session = live?.rawSession()
            val liveAlive = live?.isAlive == true
            val identity = ExecutionStrategyPresentation.forInstance(instance, session)
            val hw = instance.hardwareConfig()
            val distroId = instance.distro().id()
            val brand = Oe3DistroIcons.brandOf(distroId)?.displayName
                ?: distroId.replaceFirstChar { it.uppercase() }
            val version = instance.distro().version().trim()
            val displayName = if (version.isEmpty()) brand else "$brand $version"

            val launching = InstanceLaunchGuard.isInFlight(instance.id())
            val maintenance = maintenanceStatus(UmlGuestMaintenance.phase(instance.id()))
            val status = if (maintenance != null) InstanceStatus.UNAVAILABLE
                else projectedInstanceStatus(instance.state(), liveAlive, launching)
            val umlBlocker = if (liveAlive) null else umlLaunchBlocker(instance)
            val liveNetworkHint = session?.networkStatusHint()

            HostInstanceRecord(
                id = instance.id(),
                name = displayName,
                hostname = instance.hostname(),
                distroId = distroId,
                defaultUser = instance.defaultUser(),
                bridgeToken = instance.bridgeToken(),
                status = status,
                engineId = resolveEngineId(instance, identity),
                engineLabel = identity.compactLabel,
                cpuCores = (hw?.cpuCores() ?: 2).toLong(),
                ramMb = (hw?.ramMegabytes() ?: 2048).toLong(),
                diskGb = ((hw?.diskCapacityBytes() ?: (8L * GIB)) / GIB),
                liveSessionAlive = liveAlive,
                supportsRfbDisplay = session?.capabilityMatrix()?.supportsRfbDisplay() == true,
                blocked = maintenance != null || umlBlocker != null,
                maintenance = maintenance,
                powerBlockReason = ArchPowerGuard.BUSY.takeIf { ArchPowerGuard.of(session)?.busy == true },
                statusDetail = maintenance ?: when {
                    umlBlocker != null -> umlBlocker
                    status == InstanceStatus.PREPARING -> launchDetail(instance.id(), launching)
                    status == InstanceStatus.RUNNING ->
                        qemuTerminalStatusDetail(live, instance.isProvisioned) ?: liveNetworkHint
                    status == InstanceStatus.DISCONNECTED ->
                        "运行会话已中断，请检查或重新启动实例"
                    status == InstanceStatus.ERROR ->
                        "实例上次运行异常中断，建议检查日志后重启"
                    else -> null
                },
            )
        }
    }

    override fun readTelemetry(): TelemetrySnapshot = readTelemetry(null)

    override fun readTelemetry(activeInstanceId: String?): TelemetrySnapshot {
        val profile = try {
            HostHardwareDetector.detect(appContext)
        } catch (_: Exception) {
            null
        }
        val instances = try {
            instanceStore.list()
        } catch (_: Exception) {
            emptyList()
        }
        val targetInstance = activeInstanceId?.let { id ->
            instances.firstOrNull { it.id() == id }
        } ?: instances.firstOrNull()
        val hostCores = profile?.totalCores()?.coerceAtLeast(0) ?: 0
        val allocatedCores = targetInstance?.hardwareConfig()?.cpuCores() ?: 0
        val cpuKnown = hostCores > 0 && targetInstance != null
        val cpuFraction = if (cpuKnown) {
            (allocatedCores.toDouble() / hostCores.toDouble()).coerceIn(0.0, 1.0)
        } else {
            null
        }

        val ramTotal = profile?.totalRamBytes()?.coerceAtLeast(0L) ?: 0L
        val ramAvail = profile?.availRamBytes()?.coerceIn(0L, ramTotal) ?: 0L
        val ramKnown = ramTotal > 0L
        val ramUsed = if (ramKnown) (ramTotal - ramAvail).coerceAtLeast(0L) else 0L
        val ramFraction = if (ramKnown) {
            (ramUsed.toDouble() / ramTotal.toDouble()).coerceIn(0.0, 1.0)
        } else {
            null
        }

        val (storageTotal, storageFree) = try {
            val fs = StatFs(appContext.filesDir.path)
            Pair(fs.totalBytes.coerceAtLeast(0L), fs.availableBytes.coerceAtLeast(0L))
        } catch (_: Exception) {
            Pair(0L, 0L)
        }
        val storageKnown = storageTotal > 0L
        val storageUsed = if (storageKnown) (storageTotal - storageFree).coerceAtLeast(0L) else 0L
        val storageFraction = if (storageKnown) {
            (storageUsed.toDouble() / storageTotal.toDouble()).coerceIn(0.0, 1.0)
        } else {
            null
        }

        return TelemetrySnapshot(
            cpuKnown = cpuKnown,
            cpuHostCores = hostCores.toLong(),
            cpuAllocatedCores = allocatedCores.toLong(),
            cpuFraction = cpuFraction,
            ramKnown = ramKnown,
            ramUsedBytes = ramUsed,
            ramTotalBytes = ramTotal,
            ramFraction = ramFraction,
            storageKnown = storageKnown,
            storageUsedBytes = storageUsed,
            storageTotalBytes = storageTotal,
            storageFraction = storageFraction,
            sampledAtEpochMs = System.currentTimeMillis(),
        )
    }

    override fun readCapabilities(): HostCapabilities {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val lowRam = am?.isLowRamDevice ?: false
        val powerSave = pm?.isPowerSaveMode ?: false
        val systemScale = try {
            Settings.Global.getFloat(
                appContext.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            )
        } catch (_: Exception) {
            1f
        }
        val sectionMotion = configPreferences.sectionMotion()
        val reduceMotion = systemScale == 0f || sectionMotion == SectionMotion.Off ||
            Oe3MotionSystem.isReducedMotion(appContext)
        val highContrast = try {
            Settings.Secure.getInt(
                appContext.contentResolver,
                "high_text_contrast_enabled",
                0,
            ) == 1
        } catch (_: Exception) {
            false
        }
        return HostCapabilities(
            supportsDesktopPublicEntry = DesktopEntryPolicy.supportsDesktop(),
            reduceMotion = reduceMotion,
            reduceTransparency = powerSave,
            highContrast = highContrast,
            lowRamDevice = lowRam,
            legacyComposeShellAvailable = false,
        )
    }

    override fun isSystemDark(): Boolean {
        val uiMode = appContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return uiMode == Configuration.UI_MODE_NIGHT_YES
    }

    override fun requestStartInstance(instanceId: String): HostActionOutcome =
        onStartRequested(instanceId)

    override fun requestStopInstance(instanceId: String, force: Boolean): HostActionOutcome =
        onStopRequested(instanceId, force)

    override fun launchNativeTerminal(record: HostInstanceRecord): HostActionOutcome {
        val intent = Intent(activity, TerminalActivity::class.java)
            .putExtra("bridgeToken", record.bridgeToken)
            .putExtra("instanceId", record.id)
            .putExtra("hostname", record.hostname)
            .putExtra("defaultUser", record.defaultUser)
        activity.startActivity(intent)
        return HostActionOutcome(accepted = true, completed = true, message = "已打开原生终端")
    }

    override fun launchNativeDesktop(record: HostInstanceRecord): HostActionOutcome {
        val intent = DesktopLaunchIntent.create(
            activity,
            record.id,
            record.bridgeToken,
            false,
        )
        activity.startActivity(intent)
        return HostActionOutcome(accepted = true, completed = true, message = "已打开原生桌面")
    }

    override fun openLegacyRoute(routeKey: String): HostActionOutcome {
        // Flutter selects detail by ID using getInstanceDetail. Older callers must never
        // launch a second Activity above it, even for a valid stored instance.
        return HostActionOutcome(accepted = false, errorCode = "ROUTE_RETIRED", message = "请在工作站中打开此功能")
    }

    override fun pickBackgroundWallpaper(): HostActionOutcome = onPickWallpaperRequested()

    override fun resolveWallpaperFilePath(uriString: String?): String? {
        if (uriString.isNullOrBlank() || !uriString.startsWith("content://")) return null
        val hash = uriString.hashCode().toUInt().toString(16)
        val cached = File(appContext.cacheDir, "orchestella_flutter_wallpaper_$hash.jpg")
        if (cached.isFile && cached.length() > 0L) {
            return cached.absolutePath
        }
        return try {
            val uri = Uri.parse(uriString)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            appContext.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
            var sample = 1
            while (maxDim / sample > 1600) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bitmap = appContext.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            } ?: return null
            try {
                FileOutputStream(cached).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)
                }
            } finally {
                bitmap.recycle()
            }
            cached.absolutePath
        } catch (_: Exception) {
            null
        }
    }

    override fun recommendationSummary(): Pair<String?, String?> =
        projectRecommendationSummary(
            isolatedQa = BuildConfig.IS_ISOLATED_QA_BUILD,
            umlFastBundled = fastCreationEnabled,
            umlFullBundled = umlProfiles.full(),
            hostRestriction = umlProfiles.hostRestriction(),
            hostPageSizeBytes = hostPageSizeBytes(),
        )

    // --- Stage 2A: Instance detail, lifecycle, hardware, SSH & port forwarding ---

    override fun readInstanceDetail(instanceId: String): InstanceDetailData? {
        val instance = try {
            instanceStore.load(instanceId).takeIf { it.id() == instanceId }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IOException) {
            null
        } ?: return null

        val live = ExecutionSessionRegistry.getLiveSession(instance.id())
        val session = live?.rawSession()
        val liveAlive = live?.isAlive == true
        val launching = InstanceLaunchGuard.isInFlight(instance.id())
        val hw = instance.hardwareConfig() ?: VmHardwareConfig.defaultConfig()
        val identity = ExecutionStrategyPresentation.forInstance(instance, session)
        val distroId = instance.distro().id()
        val brand = Oe3DistroIcons.brandOf(distroId)?.displayName
            ?: distroId.replaceFirstChar { it.uppercase() }
        val version = instance.distro().version().trim()
        val displayName = if (version.isEmpty()) brand else "$brand $version"

        val maintenance = maintenanceStatus(UmlGuestMaintenance.phase(instance.id()))
        val status = if (maintenance != null) InstanceStatus.UNAVAILABLE
            else projectedInstanceStatus(instance.state(), liveAlive, launching)

        val canOpenDesktop = DesktopEntryPolicy.effectiveCanLaunchDesktop(
            instanceRunning = status == InstanceStatus.RUNNING,
            supportsRfbDisplay = session?.capabilityMatrix()?.supportsRfbDisplay() == true,
        )
        val umlBlocker = if (liveAlive) null else umlLaunchBlocker(instance)
        val powerBlocked = ArchPowerGuard.of(session)?.busy == true
        val summary = InstanceSummary(
            id = instance.id(),
            name = displayName,
            hostname = instance.hostname(),
            distroId = distroId,
            status = status,
            engineId = resolveEngineId(instance, identity),
            engineLabel = identity.compactLabel,
            cpuCores = hw.cpuCores().toLong(),
            ramMb = hw.ramMegabytes().toLong(),
            diskGb = (hw.diskCapacityBytes() / GIB).coerceAtLeast(1L),
            canOpenTerminal = status == InstanceStatus.RUNNING,
            canOpenDesktop = canOpenDesktop,
            canLaunch = umlBlocker == null &&
                (status == InstanceStatus.STOPPED || status == InstanceStatus.SUSPENDED),
            canStop = !powerBlocked && (status == InstanceStatus.RUNNING ||
                (status == InstanceStatus.PREPARING && !launching) ||
                status == InstanceStatus.DISCONNECTED),
            statusDetail = maintenance ?: if (powerBlocked) ArchPowerGuard.BUSY else umlBlocker ?: when (status) {
                InstanceStatus.PREPARING -> launchDetail(instance.id(), launching)
                InstanceStatus.RUNNING -> qemuTerminalStatusDetail(live, instance.isProvisioned)
                InstanceStatus.DISCONNECTED -> "运行会话已中断，请复位状态或重新启动"
                InstanceStatus.ERROR -> "实例上次运行异常中断，建议查看日志或复位"
                else -> null
            },
        )

        val physicalBytes = RootVolumeUsage.physicalBytes(instance)
        val pfManager = try {
            PortForwardingManager.forInstance(instance.id(), appContext.filesDir.toPath().resolve("network"))
        } catch (_: Exception) {
            null
        }
        val pfRules = try {
            pfManager?.listRules().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        val sshCmd = try {
            InstanceDetailActionRules.sshCommand(instance.defaultUser(), pfRules,
                session?.capabilityMatrix()?.executionStrategy() ?: instance.executionIdentity().strategy().strategy(),
                session?.takeIf { liveAlive }?.portForwardingEngine())
        } catch (_: Exception) {
            null
        }
        val liveMatrix = session?.capabilityMatrix()
            ?: ExecutionStrategyPresentation.baselineMatrixFor(instance.executionIdentity().strategy().strategy())
        val capItems = buildList {
            if (liveMatrix.supports(FullLinuxContract.Capability.TERMINAL)) add("原生终端")
            if (liveMatrix.supports(FullLinuxContract.Capability.BRIDGE_HANDSHAKE)) add("控制通道")
            if (liveMatrix.supports(FullLinuxContract.Capability.PORT_FORWARDING)) add("端口转发")
            if (liveMatrix.supportsSharedDirectory()) add("共享目录")
            if (liveMatrix.supportsGpuAcceleration()) add("GPU 加速")
            if (liveMatrix.supportsRfbDisplay()) add("图形显示")
        }
        val launchDiag = LaunchDiagnosticStore.latest(instance.id())
        val recovery = launchDiag?.recoveryGuidance()?.takeIf { it.isNotBlank() }
        val crashSummary = instance.crashDiagnostic()?.let { diag ->
            "上次运行异常退出（退出码 ${diag.exitCode()}），请检查实例日志"
        }
        val canExport = maintenance == null && ColdBackupGuard.canExport(
            instance.state(),
            hasSession = session != null,
            launching = launching,
        )
        val canModifyHw = maintenance == null && InstanceActionSafety.canUpdateHardware(instance.state())

        return InstanceDetailData(
            summary = summary,
            defaultUser = instance.defaultUser(),
            rootVolumePath = instance.rootVolume().toString(),
            rootVolumeFormat = ExecutionStrategyPresentation.rootVolumeFormatLabel(
                instance.executionIdentity().volumeFormat(),
            ),
            diskPhysicalBytes = physicalBytes,
            diskCapacityBytes = hw.diskCapacityBytes(),
            gpuAccelerationEnabled = hw.gpuAccelerationEnabled(),
            ipAddress = if (status == InstanceStatus.RUNNING) "127.0.0.1（本机回环）" else "离线",
            sshCommand = sshCmd,
            capabilitySummary = if (capItems.isEmpty()) {
                "CLI 基础隔离能力"
            } else {
                capItems.joinToString(" · ")
            },
            displayTransportLabel = liveMatrix.graphicsBadge(),
            recoveryGuidance = recovery,
            crashSummary = crashSummary,
            canModifyHardware = canModifyHw,
            hardwareLockReason = if (canModifyHw) null else "请先关机后再调整硬件配额",
            canClone = maintenance == null && InstanceActionSafety.canClone(instance.state()),
            canResetState = maintenance == null && (instance.state() == InstanceLifecycle.State.INTERRUPTED ||
                instance.state() == InstanceLifecycle.State.CRASHED ||
                status == InstanceStatus.DISCONNECTED ||
                instance.state() == InstanceLifecycle.State.SUSPENDED),
            canDelete = maintenance == null && InstanceActionSafety.canDelete(instance.state()),
            canExportBackup = canExport,
            exportBlockReason = if (canExport) null else "仅完全关机且无活动会话时支持冷备份导出",
            portForwardCount = pfRules.size.toLong(),
        )
    }

    override fun requestRestartInstance(instanceId: String): HostActionOutcome =
        onRestartRequested(instanceId)

    override fun cloneInstance(instanceId: String): HostActionOutcome {
        return try {
            val cloned = lifecycleController.cloneInstance(instanceId)
            HostActionOutcome(
                accepted = true,
                completed = true,
                message = "已克隆新实例：${cloned.hostname()}（${cloned.id().take(8)}）",
            )
        } catch (ex: Exception) {
            failed(WorkspaceFailure.CLONE_FAILED, ex)
        }
    }

    override fun resetInstanceState(instanceId: String): HostActionOutcome =
        FlutterLifecycleDelegation.reconcileOfflineStop(
            instanceStore, instanceId, OfflineInstanceStopReset.androidProbe(appContext.filesDir),
        )

    override fun deleteInstance(instanceId: String): HostActionOutcome {
        if (InstanceLaunchGuard.isInFlight(instanceId)) return WorkspaceFailure.DELETE_FAILED.outcome()
        return try {
            lifecycleController.delete(instanceId)
            // Removal has already succeeded. Only release grants owned by this feature.
            runCatching { io.github.nyzeep.orchestella.ProjectLinks(appContext).deleted(instanceId) }
            HostActionOutcome(accepted = true, completed = true, message = "已删除实例及其受管磁盘。")
        } catch (ex: Exception) {
            failed(WorkspaceFailure.DELETE_FAILED, ex)
        }
    }

    override fun updateInstanceHardware(request: InstanceHardwareUpdateRequest): HostActionOutcome {
        return try {
            val instance = instanceStore.load(request.instanceId)
                ?: return HostActionOutcome(false, errorCode = "INSTANCE_NOT_FOUND", message = "实例不存在")
            val currentHw = instance.hardwareConfig() ?: VmHardwareConfig.defaultConfig()
            val targetDiskBytes = request.diskGb * GIB
            val expandedBytes = if (targetDiskBytes > currentHw.diskCapacityBytes()) targetDiskBytes else null
            val newConfig = VmHardwareConfig.builder()
                .cpuCores(request.cpuCores.toInt())
                .ramMegabytes(request.ramMb.toInt())
                .diskCapacityBytes(currentHw.diskCapacityBytes())
                .gpuAccelerationEnabled(request.gpuAccelerationEnabled)
                .extraKernelArguments(currentHw.extraKernelArguments())
                .build()
            val hostProfile = try {
                HostHardwareDetector.detect(appContext)
            } catch (_: Exception) {
                null
            }
            val res = InstanceHardwareConfigEditor.apply(
                instance,
                newConfig,
                expandedBytes,
                lifecycleController,
                hostProfile,
                null,
            )
            HostActionOutcome(
                accepted = true,
                completed = true,
                message = res.noticeMessage,
            )
        } catch (ex: Exception) {
            failed(WorkspaceFailure.HARDWARE_UPDATE_REJECTED, ex)
        }
    }

    override fun exportInstanceBackup(instanceId: String, requestId: String): HostActionOutcome =
        onExportBackupRequested(instanceId, requestId)

    override fun launchLocalEditor(record: HostInstanceRecord): HostActionOutcome {
        return try {
            val intent = Intent(activity, LocalEditorActivity::class.java)
                .putExtra("instanceId", record.id)
            activity.startActivity(intent)
            HostActionOutcome(accepted = true, completed = true, message = "已打开原生本地编辑器")
        } catch (ex: Exception) {
            failed(WorkspaceFailure.EDITOR_LAUNCH_FAILED, ex)
        }
    }

    override fun readHostHardwareInfo(): HostHardwareInfoData {
        val profile = try {
            HostHardwareDetector.detect(appContext)
        } catch (_: Exception) {
            null
        }
        val (storageTotal, storageAvail) = try {
            val fs = StatFs(appContext.filesDir.path)
            Pair(fs.totalBytes.coerceAtLeast(0L), fs.availableBytes.coerceAtLeast(0L))
        } catch (_: Exception) {
            Pair(0L, 0L)
        }
        val pageSize = hostPageSizeBytes()
        val arch = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        val kernelVer = System.getProperty("os.version") ?: "Linux"
        val totalCores = (profile?.totalCores() ?: Runtime.getRuntime().availableProcessors()).coerceAtLeast(1)
        val totalRamMb = (profile?.totalRamMb() ?: 0).coerceAtLeast(0)
        val availRamMb = (profile?.availRamMb() ?: 0).coerceAtLeast(0)
        val recCores = profile?.recommendedCpuCores() ?: (totalCores - 1).coerceAtLeast(1)
        val recRamMb = profile?.recommendedRamMegabytesAligned(256) ?: 2048
        val maxSafeRamMb = (totalRamMb - 2048).coerceAtLeast(512)

        val pvm = PvmCompileGate.display(appContext, SettingsManager(appContext).isAcceleratorLaneEnabled)
        val projection = projectEngineCapabilities(
            isolatedQa = BuildConfig.IS_ISOLATED_QA_BUILD,
            umlFastBundled = fastCreationEnabled,
            umlFullBundled = umlProfiles.full(),
            hostRestriction = umlProfiles.hostRestriction(),
            pvmLabel = pvm.label,
            pvmDetail = pvm.detail(),
            hostPageSizeBytes = pageSize,
        )
        return HostHardwareInfoData(
            totalCores = totalCores.toLong(),
            recommendedCores = recCores.toLong(),
            totalRamMb = totalRamMb.toLong(),
            availRamMb = availRamMb.toLong(),
            recommendedRamMb = recRamMb.toLong(),
            maxSafeRamMb = maxSafeRamMb.toLong(),
            storageTotalBytes = storageTotal,
            storageAvailBytes = storageAvail,
            architecture = arch,
            pageSizeBytes = pageSize,
            kernelVersion = kernelVer,
            recommendedEngineId = projection.recommendedEngineId,
            recommendedEngineLabel = projection.recommendedEngineLabel,
            engines = projection.engines,
        )
    }

    override fun listSshProfiles(instanceId: String?): List<SshProfileData> {
        val all = sshProfileStore.getAllProfiles()
        val filtered = if (instanceId.isNullOrBlank()) all else all.filter { it.instanceId == instanceId || it.instanceId == null }
        return filtered.map { profile ->
            val address = profile.clientUri()
            SshProfileData(
                id = profile.id,
                label = profile.label,
                host = profile.host,
                port = profile.port.toLong(),
                username = profile.username,
                authMode = profile.authMode.name,
                instanceId = profile.instanceId,
                cliCommand = if (address == null) "" else profile.buildCliCommand(),
                uriString = address.orEmpty(),
            )
        }
    }

    override fun saveSshProfile(profile: SshProfileData): HostActionOutcome {
        return try {
            val mode = try {
                SshProfile.AuthMode.valueOf(profile.authMode)
            } catch (_: Exception) {
                SshProfile.AuthMode.PASSWORD
            }
            val existing = sshProfileStore.getAllProfiles().firstOrNull { it.id == profile.id }
            val base = existing ?: SshProfile(
                id = profile.id.ifBlank { UUID.randomUUID().toString() },
                label = profile.label,
                authMode = mode,
                instanceId = profile.instanceId?.takeIf { it.isNotBlank() },
            )
            val draft = SshProfileDraft(profile.label, profile.host, profile.port.toString(), profile.username)
            if (draft.portError) return HostActionOutcome(false, errorCode = "INVALID_SSH_PORT", message = "请检查 SSH 端口")
            val model = draft.toProfile(base, base.instanceId, "${profile.username}@${profile.host}")
            if (model.clientUri() == null) {
                return HostActionOutcome(false, errorCode = "INVALID_SSH_PROFILE", message = "请检查 SSH 用户名和主机地址")
            }
            sshProfileStore.saveOrUpdate(model)
            HostActionOutcome(accepted = true, completed = true, message = "SSH 配置已保存")
        } catch (ex: Exception) {
            failed(WorkspaceFailure.SSH_SAVE_FAILED, ex)
        }
    }

    override fun deleteSshProfile(profileId: String): HostActionOutcome {
        return try {
            sshProfileStore.deleteProfile(profileId)
            HostActionOutcome(accepted = true, completed = true, message = "SSH 配置已删除")
        } catch (ex: Exception) {
            failed(WorkspaceFailure.SSH_DELETE_FAILED, ex)
        }
    }

    override fun listPortForwards(instanceId: String): List<PortForwardRuleData> {
        val manager = try {
            PortForwardingManager.forInstance(instanceId, appContext.filesDir.toPath().resolve("network"))
        } catch (_: Exception) {
            return emptyList()
        }
        val session = ExecutionSessionRegistry.get(instanceId)
        val engine = if (session != null &&
            session.capabilityMatrix().supports(FullLinuxContract.Capability.PORT_FORWARDING)
        ) {
            session.portForwardingEngine()?.takeIf { it.isRunning }
        } else {
            null
        }
        return manager.listRules().map { rule -> projectPortForwardRule(instanceId, rule, engine) }
    }

    override fun addPortForward(request: PortForwardMutationRequest): HostActionOutcome {
        return try {
            val manager = PortForwardingManager.forInstance(
                request.instanceId,
                appContext.filesDir.toPath().resolve("network"),
            )
            val existing = manager.listRules()
            val editing = request.ruleId?.let { id ->
                existing.firstOrNull { it.id() == id }
                    ?: return HostActionOutcome(false, errorCode = "RULE_NOT_FOUND", message = "规则已变化，请刷新后再试")
            }
            if (editing != null && !PortForwardingEngine.Live.supportsControlledTcpUdp(editing)) {
                return HostActionOutcome(false, errorCode = "UNSUPPORTED_RULE", message = "此规则当前无法编辑")
            }
            val protocol = if (request.protocol == PortProtocolValue.UDP) Protocol.UDP else Protocol.TCP
            val bindAddress = PortForwardingRuleValidator.normalizeBindAddress(request.bindAddress)
            val validation = PortForwardingRuleValidator.validateRule(
                request.hostPort.toString(),
                request.guestPort.toString(),
                protocol,
                bindAddress,
                request.allowLanExposure,
                existing.filterNot { it.id() == request.ruleId },
            )
            if (!validation.isValid) {
                return HostActionOutcome(
                    accepted = false,
                    errorCode = validation.status.name,
                    message = if (validation.status == PortForwardingRuleValidator.ValidationStatus.CONFLICT_HOST_PORT)
                        "本机端口已有同协议规则，请编辑已有规则或换用其他端口"
                    else validation.errorMessage ?: "端口转发规则校验失败",
                    retryable = false,
                )
            }
            val rule = (if (editing == null) PortForwardingRule.builder() else PortForwardingRule.builder(editing))
                .hostPort(request.hostPort.toInt())
                .guestPort(request.guestPort.toInt())
                .protocol(protocol)
                .bindAddress(bindAddress)
                .allowLanExposure(request.allowLanExposure)
                .description(request.description.trim())
                .build()
            val session = ExecutionSessionRegistry.get(request.instanceId)
            val engine = session?.portForwardingEngine()?.takeIf { it.isRunning }
            if (editing == null) {
                manager.addRule(rule, engine)
            } else if (!manager.updateRule(rule, engine)) {
                return HostActionOutcome(false, errorCode = "RULE_NOT_FOUND", message = "规则已变化，请刷新后再试")
            }
            val applied = engine != null && engine.isApplied(rule)
            HostActionOutcome(
                accepted = true,
                completed = true,
                message = when {
                    applied && engine?.isTransportReady == false -> "已开始监听，等待实例转发通道就绪"
                    applied -> "转发规则已应用，尚未验证目标服务"
                    engine?.inactiveReason(rule) == PortForwardingEngine.Live.InactiveReason.PAUSED ->
                        "规则已更新，本次会话仍暂停监听"
                    rule.isLanExposed() -> "局域网规则已保存，启动实例后需确认开启"
                    else -> "规则已保存，将在会话启动时生效"
                },
            )
        } catch (_: PortForwardingEngine.ListenerRetargetUnsupported) {
            HostActionOutcome(false, errorCode = "RETARGET_UNSUPPORTED", message = "请更换宿主端口后再更新目标端口")
        } catch (_: BindException) {
            portBindFailure()
        } catch (ex: Exception) {
            failed(WorkspaceFailure.PORT_FORWARD_ADD_FAILED, ex)
        }
    }

    override fun togglePortForward(instanceId: String, ruleId: String, enabled: Boolean): HostActionOutcome {
        return try {
            val manager = PortForwardingManager.forInstance(
                instanceId,
                appContext.filesDir.toPath().resolve("network"),
            )
            val session = ExecutionSessionRegistry.get(instanceId)
            val engine = session?.portForwardingEngine()?.takeIf { it.isRunning }
                ?: return HostActionOutcome(
                    accepted = false,
                    errorCode = "NO_LIVE_PORT_ENGINE",
                    message = "实例未在运行中，仅运行态会话可实时开关监听",
                    retryable = false,
                )
            manager.setListening(ruleId, engine, enabled)
            HostActionOutcome(
                accepted = true,
                completed = true,
                message = when {
                    !enabled -> "端口转发监听已暂停"
                    !engine.isTransportReady -> "已开始监听，等待实例转发通道就绪"
                    else -> "已开启监听，尚未验证目标服务"
                },
            )
        } catch (_: BindException) {
            portBindFailure()
        } catch (ex: Exception) {
            failed(WorkspaceFailure.PORT_FORWARD_TOGGLE_FAILED, ex)
        }
    }

    private fun portBindFailure() = HostActionOutcome(
        accepted = false,
        errorCode = "PORT_BIND_FAILED",
        message = "本机端口无法绑定，可能已被其他实例或应用占用。请释放端口后重试，或换用其他端口。",
        retryable = true,
    )

    override fun deletePortForward(instanceId: String, ruleId: String): HostActionOutcome {
        return try {
            val manager = PortForwardingManager.forInstance(
                instanceId,
                appContext.filesDir.toPath().resolve("network"),
            )
            val session = ExecutionSessionRegistry.get(instanceId)
            val engine = session?.portForwardingEngine()?.takeIf { it.isRunning }
            val removed = manager.removeRule(ruleId, engine)
            HostActionOutcome(
                accepted = removed,
                completed = removed,
                errorCode = if (removed) null else "RULE_NOT_FOUND",
                message = if (removed) "端口转发规则已删除" else "规则不存在",
            )
        } catch (ex: Exception) {
            failed(WorkspaceFailure.PORT_FORWARD_DELETE_FAILED, ex)
        }
    }

    // --- Stage 2B: Distro Catalog & 4-Step Creation Wizard ---

    override fun listDistroCatalog(): List<DistroCatalogEntryData> {
        val filesPath = appContext.filesDir.toPath()
        val catalog = DistroCatalogRegistry.getInstance()
        val packagedQemu = CatalogPayloadFacts.installed(appContext)
        val hostPageSize = hostPageSizeBytes().toInt()
        val qemuProj = try {
            DistroCreatabilityProjection.project(
                strategy = FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
                filesDir = filesPath,
                catalog = catalog,
            ).associateBy { it.distroId }
        } catch (_: Exception) {
            emptyMap()
        }
        val umlFastProj = if (umlProfiles.hostRestriction() != null || !fastCreationEnabled) {
            emptyMap()
        } else {
            try {
                DistroCreatabilityProjection.project(
                    strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                    filesDir = filesPath,
                    catalog = catalog,
                    kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
                    hostPageSizeBytes = hostPageSize,
                    publicUmlProfileAllowed = fastCreationEnabled,
                ).associateBy { it.distroId }
            } catch (_: Exception) {
                emptyMap()
            }
        }
        val umlFullProj = if (umlProfiles.hostRestriction() != null || !umlProfiles.full()) {
            emptyMap()
        } else {
            try {
                DistroCreatabilityProjection.project(
                    strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                    filesDir = filesPath,
                    catalog = catalog,
                    kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                    hostPageSizeBytes = hostPageSize,
                    publicUmlProfileAllowed = umlProfiles.full(),
                ).associateBy { it.distroId }
            } catch (_: Exception) {
                emptyMap()
            }
        }

        val standardEntries = catalog.listAll().map { manifest ->
            val id = manifest.id()
            val brand = Oe3DistroIcons.brandOf(id)?.displayName
                ?: id.replaceFirstChar { it.uppercase() }
            val qStatus = qemuProj[id]
            val uFullStatus = umlFullProj[id]?.takeUnless {
                UmlDistroCapabilityCatalog.versionedSeed(id, it.version) != null
            }
            val uFastStatus = umlFastProj[id]
            val uStatus = uFullStatus?.takeIf { it.creatable } ?: uFastStatus ?: uFullStatus
            val umlReady = uStatus?.verificationState == DistroCreatabilityProjection.VerificationState.VERIFIED_READY
            val qemuReady = qStatus?.verificationState == DistroCreatabilityProjection.VerificationState.VERIFIED_READY
            // This catalog row names the regular manifest. A UML kernel seed has
            // another identity and cannot establish that the displayed archive is cached.
            val localFile = if (qemuReady) filesPath.resolve("distro-inputs").resolve(manifest.rootfsFileName()) else null
            val localReady = qemuReady
            val options = CatalogPayloadFacts.options(
                packagedQemu,
                qStatus?.creatable,
                uStatus?.creatable == true,
            )
            // A verified QEMU payload must not hide the separate, QA-only UML version.
            // This is metadata for the native preflight, not a new creation grant.
            val fullProfile = UmlDistroCapabilityCatalog.evaluate(
                id, manifest.version(), UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
            )
            val canReview = umlProfiles.hostRestriction() == null &&
                StandaloneUmlPreflightProbe.allowsHostPageSize(hostPageSize.toLong(), false) &&
                CatalogPayloadFacts.qaReviewAllowed(
                    BuildConfig.IS_ISOLATED_QA_BUILD, umlProfiles.full(),
                ) { fullProfile.canRunInQa(StandaloneUmlPreflightProbe.isDistroValidationBuild(id)) }
            val nativeQaReview = !options.configurable && canReview
            val candidate = fullProfile.version().takeIf {
                canReview && fullProfile.status() == UmlDistroCapabilityCatalog.DistroProfileStatus.QA_CANDIDATE
            }
            val category = when (id) {
                "alpine" -> "lightweight"
                "arch", "archlinux" -> "rolling"
                "fedora", "opensuse" -> "stable"
                "rocky", "almalinux" -> "enterprise"
                "kali" -> "security"
                else -> "server_lts"
            }
            val localSummary = when {
                qemuReady -> "镜像已校验，使用匹配的配置时不用重复下载。"
                umlReady -> "检测到独立 UML 种子，本条目录镜像尚未缓存。"
                qStatus == null -> "尚未核实本机的镜像缓存。"
                qStatus.verificationState == DistroCreatabilityProjection.VerificationState.CHECKSUM_MISMATCH ||
                    qStatus.verificationState == DistroCreatabilityProjection.VerificationState.SIZE_MISMATCH ->
                    "本地镜像未通过校验，不能复用。"
                else -> "尚无匹配的已校验镜像；需要下载时由安装向导在确认后准备。"
            }
            DistroCatalogEntryData(
                id = id,
                displayName = brand,
                version = manifest.version(),
                architecture = manifest.architecture(),
                category = category,
                rootfsFileName = manifest.rootfsFileName(),
                rootfsSizeBytes = manifest.sizeBytes(),
                sha256Prefix = manifest.sha256().take(8),
                supportsUml = options.uml,
                supportsQemu = options.qemu,
                recommendedEngine = options.recommended,
                localAssetReady = localReady,
                localAssetPath = localFile?.toString(),
                localAssetSummary = if (nativeQaReview)
                    "$localSummary 本隔离测试版允许在原生向导中核对其他配置，尚未确认可创建。" else localSummary,
                creatable = options.configurable || nativeQaReview,
                refusalReason = if (nativeQaReview) null else options.reason,
                umlCandidateVersion = candidate,
            )
        }
        val alpineEntry = if (fastCreationEnabled) {
            val alpineManifest = OfficialAlpineCatalog.alpineUmlFast()
            val alpineStatus = umlFastProj["alpine"]
            val alpineBundled = runCatching {
                PackagedAssetStreams.openResource(appContext, alpineManifest.rootfsFileName())?.use { true } == true
            }.getOrDefault(false)
            val alpineCached = alpineBundled ||
                alpineStatus?.verificationState == DistroCreatabilityProjection.VerificationState.VERIFIED_READY
            val alpineCreatable = alpineStatus?.creatable == true
            val alpineSummary = when {
                alpineCreatable && alpineBundled ->
                    "已内置离线 minirootfs，4 KB 设备可直接通过 UML 快速档创建（无需额外下载）。"
                alpineCreatable && alpineCached ->
                    "本地 Alpine minirootfs 已校验，可直接通过 UML 快速档创建。"
                alpineCreatable ->
                    "支持 4 KB 物理设备 UML 快速档（约 4 MB 精简根盘，向导确认后准备）。"
                else ->
                    umlProfiles.hostRestriction() ?: alpineStatus?.refusalReason
                        ?: "Alpine UML 快速档当前仅开放 4 KB 物理设备。"
            }
            listOf(
                DistroCatalogEntryData(
                    id = alpineManifest.id(),
                    displayName = Oe3DistroIcons.brandOf("alpine")?.displayName ?: "Alpine Linux",
                    version = alpineManifest.version(),
                    architecture = alpineManifest.architecture(),
                    category = "lightweight",
                    rootfsFileName = alpineManifest.rootfsFileName(),
                    rootfsSizeBytes = alpineManifest.sizeBytes(),
                    sha256Prefix = alpineManifest.sha256().take(8),
                    supportsUml = alpineCreatable,
                    supportsQemu = false,
                    recommendedEngine = "",
                    localAssetReady = alpineCached,
                    localAssetPath = null,
                    localAssetSummary = alpineSummary,
                    creatable = alpineCreatable,
                    refusalReason = if (alpineCreatable) null else alpineSummary,
                ),
            )
        } else {
            emptyList()
        }
        val versions = VersionedInstall.values().mapNotNull { entry ->
            val m = entry.seed()
            val qa = entry.verdict().status() == UmlDistroCapabilityCatalog.DistroProfileStatus.QA_CANDIDATE
            if (qa && !StandaloneUmlPreflightProbe.offers(entry)) return@mapNotNull null
            val blocker = umlProfileBlocker(
                "full-smp-arm64", m.id(), umlProfiles, hostPageSize.toLong(), m.version(),
            ) ?: if (!StandaloneUmlPreflightProbe.offers(entry)) "当前通道未开放此版本。"
                else StandaloneUmlPreflightProbe.creationBlocker(appContext, entry)
            val file = filesPath.resolve("distro-inputs").resolve(m.rootfsFileName())
            val state = if (blocker != null) null else if (entry == VersionedInstall.FEDORA_45) {
                umlFullProj[m.id()]?.verificationState
            } else {
                DistroCreatabilityProjection.verifyInputFile(file, m.sizeBytes(), m.sha256())
            }
            val ready = state == DistroCreatabilityProjection.VerificationState.VERIFIED_READY
            val (name, category, source) = when (entry) {
                VersionedInstall.RESOLUTE -> Triple("Ubuntu 26.04.1 LTS", "server_lts",
                    "Canonical cloudimg · resolute。首次装配实测约 6–7 分钟，复用镜像仍需装配。")
                VersionedInstall.FEDORA_45 -> Triple("Fedora 45", "stable",
                    "项目镜像，基于 Fedora WSL Base。首次装配约 2 分钟，未启用 SELinux。")
                VersionedInstall.VOID_MUSL -> Triple("Void Linux (QA)", "rolling",
                    "Void musl · runit · XBPS。隔离测试，需另行导入专用关机代理。")
            }
            val cache = when (state) {
                DistroCreatabilityProjection.VerificationState.VERIFIED_READY -> "本地镜像已校验，可直接复用。"
                DistroCreatabilityProjection.VerificationState.CHECKSUM_MISMATCH,
                DistroCreatabilityProjection.VerificationState.SIZE_MISMATCH -> "本地镜像校验失败，须重新下载或导入。"
                else -> "可下载或导入同一份归档。"
            }
            DistroCatalogEntryData(
                id = entry.selector(), displayName = name, version = m.version(),
                architecture = m.architecture(), category = category,
                rootfsFileName = m.rootfsFileName(), rootfsSizeBytes = m.sizeBytes(),
                sha256Prefix = m.sha256().take(12),
                supportsUml = blocker == null && !qa, supportsQemu = false, recommendedEngine = "",
                localAssetReady = ready, localAssetPath = if (ready) file.toString() else null,
                localAssetSummary = "$source UML 完整档。${blocker ?: cache}",
                creatable = blocker == null, refusalReason = blocker,
                umlCandidateVersion = m.version().takeIf { qa },
            )
        }
        return standardEntries + alpineEntry + versions
    }


    override fun importInstanceArchive(requestId: String): HostActionOutcome = onImportArchiveRequested(requestId)

    // Legacy direct-create inherits the unsupported host default; never bypass native admission.

    // --- Stage 2C: Settings Hub, Guest Features, Compat, Logs & About ---

    override fun readConfigPreferences(): Pair<String, String> = Pair(
        configPreferences.sectionMotion().key,
        configPreferences.defaultMirror().key,
    )

    override fun writeConfigPreferences(sectionMotion: String, defaultMirror: String) {
        configPreferences.setSectionMotion(SectionMotion.fromKey(sectionMotion))
        configPreferences.setDefaultMirror(DefaultMirror.fromKey(defaultMirror))
    }

    override fun readDashboardLayout(): Pair<List<String>, List<String>> {
        val order = DashboardEditSpec.ensureCompleteOrder(
            DashboardEditSpec.parseOrder(dashboardEditStore.getString(DashboardEditSpec.KEY_ORDER)),
        ).map { it.name }
        val hidden = DashboardEditSpec.parseHidden(
            dashboardEditStore.getString(DashboardEditSpec.KEY_HIDDEN),
        ).map { it.name }
        return Pair(order, hidden)
    }

    override fun writeDashboardLayout(order: List<String>, hidden: List<String>) {
        // SharedPreferencesDashboardEditStore uses synchronous .commit() per Wave 3 rule.
        dashboardEditStore.putString(DashboardEditSpec.KEY_ORDER, order.joinToString(","))
        dashboardEditStore.putString(DashboardEditSpec.KEY_HIDDEN, hidden.joinToString(","))
    }

    override fun isFlutterShellEnabled(): Boolean = true

    override fun setFlutterShellEnabled(enabled: Boolean): HostActionOutcome =
        if (enabled) HostActionOutcome(accepted = true, completed = true)
        else HostActionOutcome(accepted = false, errorCode = "ROUTE_RETIRED", message = "已统一使用新版工作站")

    override fun readGuestFeatures(instanceId: String?): GuestFeaturesSnapshotData {
        // A missing or stale selection must never borrow another guest's catalog.
        val target = try {
            instanceId?.let { id -> instanceStore.load(id).takeIf { it.id() == id } }
        } catch (_: Exception) {
            null
        }
        val distroId = target?.distro()?.id()
        val session = target?.id()?.let { ExecutionSessionRegistry.getLiveSession(it) }
            ?.takeIf { it.isAlive }?.rawSession()
        val running = session != null
        val fileChannel = session?.hasAvailableSecondaryTerminal() == true
        val supportsRfb = session?.capabilityMatrix()?.supportsRfbDisplay() == true
        val desktopAllowed = DesktopEntryPolicy.effectiveCanLaunchDesktop(running, supportsRfb)
        val editorSupported = target != null && session != null && LocalEditorReadiness.supported(target, session)
        val toolchain = if (running && target != null) {
            DevToolchainPolicy.guide(distroId, target.distro().version())
        } else null
        val toolchainStatus = when {
            target == null -> "请先选择有效实例。"
            !running -> "请先启动所选实例，再检查开发工具。"
            else -> "等待在终端检查"
        }
        val features = listOf(
            GuestFeatureItemData(
                profileId = "dev-toolchain",
                title = "检查开发工具",
                description = toolchain?.description ?: toolchainStatus,
                statusLabel = toolchainStatus,
                available = toolchain != null,
                recommendedCommand = toolchain?.command,
            ),
            GuestFeatureItemData(
                profileId = "ssh-server",
                title = "OpenSSH 服务与局域网接入",
                description = "本机连接请在实例详情配置 TCP 转发到实例端口 22，登录时仍需核对主机密钥并认证。局域网 SSH 使用独立服务，需在「硬件与连接 → SSH」单独确认并配置公钥。",
                statusLabel = if (running) "登录状态未验证" else "需启动实例",
                available = target != null,
                recommendedCommand = if (distroId == "debian" || distroId == "ubuntu")
                    "systemctl --no-pager status ssh.service ssh.socket" else null,
            ),
            GuestFeatureItemData(
                profileId = "file-exchange",
                title = "手机与 Linux 交换文件",
                description = "在实例终端选择「文件」交换单个文件。导入需要当前账号对 /mnt/exchange 有写入权限，导出需要读取权限。终端连接不会验证这些权限。",
                statusLabel = when {
                    !running -> "需启动实例"
                    fileChannel -> "终端通道可用，目录写入未验证"
                    else -> "终端通道暂不可用"
                },
                available = fileChannel,
                recommendedCommand = null,
            ),
            GuestFeatureItemData(
                profileId = "code-server",
                title = "实例内代码编辑器",
                description = when {
                    !running -> "请先启动实例，再检查是否支持 code-server。"
                    session is UmlInstanceLauncher.Session && session.editorService() != null &&
                        !GuestFeatureSessionPolicy.editorAccount(target?.defaultUser()) ->
                        "编辑器需要实例普通用户。请在新建 Debian 13 实例时填写非 root 的 Linux 用户名。现有实例仍可使用终端。"
                    !editorSupported -> LocalEditorReadiness.UNSUPPORTED
                    session is UmlInstanceLauncher.Session ->
                        "在上方切换到 code-server，安装并启动。登录密码见 /home/${target?.defaultUser()}/.config/code-server/config.yaml。仅此手机可访问。"
                    else -> "在上方组件卡片切换到 code-server，安装并启动服务。打开本地编辑器时会检查认证与转发。"
                },
                statusLabel = when {
                    !running -> "需启动实例"
                    !editorSupported -> "可用终端编辑"
                    else -> "打开时检查"
                },
                available = editorSupported,
                recommendedCommand = null,
            ),
            GuestFeatureItemData(
                profileId = "desktop-labwc",
                title = "应用内图形桌面（Wayland / RFB）",
                description = "受 DesktopEntryPolicy 与实时能力矩阵严格门控，公开构建默认保持纯终端优先。",
                statusLabel = if (desktopAllowed) "可启动桌面" else "策略门控关闭",
                available = desktopAllowed,
                recommendedCommand = null,
            ),
        )
        return GuestFeaturesSnapshotData(
            instanceId = target?.id(),
            instanceName = target?.let { "${it.distro().id()} · ${it.hostname()}" } ?: "未选择有效实例",
            toolchainCommand = toolchain?.command.orEmpty(),
            desktopEntryAllowed = desktopAllowed,
            desktopDisabledReason = if (desktopAllowed) {
                "当前运行会话已满足图形桌面启动条件。"
            } else {
                "公开默认构建未开放图形桌面入口（DesktopEntryPolicy），或实例尚未进入带 RFB 显示的运行态。"
            },
            features = features,
        )
    }

    override fun dockerEngine(
        instanceId: String,
        action: DockerEngineAction,
        sessionGeneration: String?,
    ): DockerEngineSnapshot = DockerEngineControl.request(instanceStore, instanceId, action, sessionGeneration)

    override fun readCompatExplanations(): List<CompatSectionData> = listOf(
        CompatSectionData(
            title = "为什么部分设备无法开启 pVM / AVF 硬件虚拟化？",
            badge = "AVF / pVM",
            body = "仅凭 Android 版本无法判断可用性。pVM 编译默认关闭，需系统明确支持、具备授权且载荷匹配。开启后冷启动 QEMU，在「硬件」的 pVM 项查看编译桥状态和 distcc 示例。它不替代实例引擎，也不会让普通命令自动加速。",
        ),
        CompatSectionData(
            title = "UML 快速档 / 完整档与 4 KB / 16 KB 页大小分桶门禁",
            badge = "UML · 4 KB / 16 KB",
            body = "4 KB 物理设备已开放 Alpine 3.22.2 UML 快速档（内置离线根盘，约 2 秒冷启）以及内置完整档安装包上的 Debian 13 / Ubuntu 24.04 UML 完整档（默认仍使用 QEMU，可在向导手动切换）。16 KB 宿主页设备在完成物理真机矩阵前保持 fail-closed 回落 QEMU；请在「硬件」查看本机页大小与可用引擎。",
        ),
        CompatSectionData(
            title = "QEMU TCG 兼容引擎适用场景",
            badge = "QEMU TCG",
            body = "QEMU TCG 是跨 4 KB 与 16 KB 设备的通用默认引擎，完整支持全部官方发行版云镜像、标准引导链、容器与端口转发；配合本地离线 rootfs 缓存可避免重复下载。",
        ),
        CompatSectionData(
            title = "原生终端与图形桌面入口边界",
            badge = "架构边界",
            body = "启动实例后可进入终端。桌面入口只在当前版本、设备和运行会话均支持时显示。",
        ),
    )

    override fun readAppAboutInfo(): AppAboutInfoData {
        val notices = try {
            appContext.assets.open("third-party-notices.txt")
                .bufferedReader(StandardCharsets.UTF_8)
                .use { it.readText() }
        } catch (_: Exception) {
            "Orchestella Android Studio · 开源组件许可声明（详见应用打包资产 third-party-notices.txt）"
        }
        return AppAboutInfoData(
            appName = "Orchestella",
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE.toLong(),
            buildChannel = BuildConfig.BUILD_TYPE,
            packageName = appContext.packageName,
            architecture = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a",
            flutterEngineSummary = "Flutter 3.50.2 · Add-to-App AAR · Impeller 三档液态玻璃",
            licensesText = notices,
        )
    }

    override fun readLogs(kind: String, instanceId: String?): LogSnapshotData {
        val raw = readWorkspaceLog(kind, { Log.w(TAG, it) }) {
            if (kind == "app") {
                readOwnLogcatBounded()
            } else {
                val file = GuestConsoleLogWriter.logFile(File(appContext.filesDir, "logs"), instanceId)
                if (file == null || Files.notExists(file.toPath())) "" else {
                    String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).takeLast(MAX_LOG_CHARS)
                }
            }
        }
        val lines = raw.lineSequence()
            .filter { it.isNotEmpty() }
            .toList()
            .takeLast(MAX_LOG_LINES)
        val entries = lines.map { line -> parseLogLine(line) }
        return LogSnapshotData(
            kind = kind,
            sourceLabel = if (kind == "app") {
                "应用进程诊断日志（PID ${android.os.Process.myPid()}）"
            } else {
                "Linux 控制台日志（${instanceId ?: "未选实例"}）"
            },
            rawText = lines.joinToString("\n"),
            entries = entries,
            lineCount = entries.size.toLong(),
        )
    }

    private fun readOwnLogcatBounded(): String {
        val process = Runtime.getRuntime().exec(
            arrayOf("logcat", "-d", "-v", "time", "-t", "200", "--pid=${android.os.Process.myPid()}"),
        )
        try {
            val text = StringBuilder()
            BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { reader ->
                // Drain all 200 lines even at the display limit so a truncated
                // read cannot conceal a non-zero process exit.
                reader.forEachLine { line ->
                    if (text.length < MAX_LOG_CHARS) text.append(line).append('\n')
                }
            }
            if (process.waitFor() != 0) throw IOException("LOGCAT_READ_FAILED")
            return text.toString()
        } finally {
            process.destroy()
        }
    }

    private fun parseLogLine(line: String): LogEntryData {
        val level = when {
            line.contains(" E/") || line.contains("ERROR", ignoreCase = true) || line.contains("FATAL", ignoreCase = true) -> "E"
            line.contains(" W/") || line.contains("WARN", ignoreCase = true) -> "W"
            line.contains(" D/") || line.contains("DEBUG", ignoreCase = true) -> "D"
            else -> "I"
        }
        val ts = if (line.length >= 18 && line[2] == '-' && line[5] == ' ') line.substring(0, 18) else ""
        return LogEntryData(timestamp = ts, level = level, message = line)
    }

    override fun clearLogs(kind: String, instanceId: String?): HostActionOutcome {
        return try {
            if (kind == "app") {
                val process = Runtime.getRuntime().exec(arrayOf("logcat", "-c"))
                // A live process only proves submission. Do not wait on the platform thread.
                if (process.isAlive) return HostActionOutcome(true, message = "已请求清空应用日志，请刷新核对")
                if (process.exitValue() != 0) {
                    return failed(WorkspaceFailure.LOG_CLEAR_FAILED, IOException())
                }
            } else {
                val file = GuestConsoleLogWriter.logFile(File(appContext.filesDir, "logs"), instanceId)
                    ?: return HostActionOutcome(false, errorCode = "INSTANCE_NOT_FOUND", message = "请先选择实例")
                if (file.isFile && !file.delete()) {
                    return HostActionOutcome(false, errorCode = "LOG_CLEAR_FAILED", message = "清空日志失败，请重试")
                }
            }
            HostActionOutcome(accepted = true, completed = true, message = "日志已清空")
        } catch (ex: Exception) {
            failed(WorkspaceFailure.LOG_CLEAR_FAILED, ex)
        }
    }

    override fun exportLogs(kind: String, instanceId: String?): HostActionOutcome {
        return try {
            val snap = readLogs(kind, instanceId)
            val content = WorkspaceLogSummary.share(snap)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, if (kind == "app") "应用日志摘要" else "Linux 控制台日志摘要")
                putExtra(Intent.EXTRA_TEXT, content)
            }
            activity.startActivity(Intent.createChooser(send, "分享诊断摘要"))
            HostActionOutcome(accepted = true, completed = true, message = "已打开系统分享面板，仅分享诊断摘要")
        } catch (_: OrchestellaBridgeException) {
            // The source could have become unreadable after the viewer loaded.
            (if (kind == "app") WorkspaceFailure.LOGCAT_READ_FAILED else WorkspaceFailure.CONSOLE_READ_FAILED).outcome()
        } catch (ex: Exception) {
            failed(WorkspaceFailure.LOG_EXPORT_FAILED, ex)
        }
    }

    override fun readServerPowerStatus(): ServerPowerStatusData {
        val snapshot = OrchestellaForegroundService.leaseSnapshot()
        val registry = ServerLeaseRegistry.getInstance()
        val activeCount = maxOf(snapshot.activeCount(), registry.activeLeaseCount())
        val summary = snapshot.activeLeaseSummary().ifBlank { registry.activeLeaseSummary() }
        return ServerPowerStatusData(
            isIgnoringBatteryOptimizations = BatteryOptimizationHelper.isIgnoringBatteryOptimizations(appContext),
            wakeLockHeld = snapshot.wakeLockHeld(),
            wifiLockHeld = snapshot.wifiLockHeld(),
            activeLeaseCount = activeCount.toLong(),
            activeLeaseSummary = summary,
        )
    }

    override fun openBatteryOptimizationSettings(): HostActionOutcome {
        return try {
            val intent = BatteryOptimizationHelper.buildExemptionSettingsIntent(appContext).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
            HostActionOutcome(
                accepted = true,
                completed = true,
                message = "已打开系统电池优化设置",
            )
        } catch (ex: Exception) {
            failed(WorkspaceFailure.BATTERY_SETTINGS_OPEN_FAILED, ex)
        }
    }

    override fun readWatchdogStatus(instanceId: String): WatchdogStatusData {
        val instance = runCatching { instanceStore.load(instanceId) }.getOrNull()
        val enabled = instance?.crashWatchdogEnabled() == true
        val bootAutoStart = instance?.bootAutoStart() == true
        val status = InstanceCrashWatchdog.getInstance().status(instanceId, enabled)
        return WatchdogStatusData(
            instanceId = instanceId,
            enabled = status.enabled(),
            bootAutoStart = bootAutoStart,
            state = status.state(),
            attemptCount = status.attemptCount().toLong(),
            maxAttempts = status.maxAttempts().toLong(),
            nextRetryAtMillis = status.nextRetryAtMillis(),
            lastError = status.lastError()?.takeIf { it.isNotBlank() }?.let {
                "未能自动重启实例，请检查运行状态和可用资源（错误码：WATCHDOG_RESTART_FAILED）"
            },
        )
    }

    override fun setInstanceBootAutoStart(instanceId: String, enabled: Boolean): HostActionOutcome {
        return try {
            lifecycleController.setBootAutoStart(instanceId, enabled)
            // Match the native settings page. Selecting an instance must not opt every
            // previously selected instance into boot recovery by changing the global switch.
            HostActionOutcome(
                accepted = true,
                completed = true,
                message = if (enabled) "已开启该实例的开机自启" else "已关闭该实例的开机自启",
            )
        } catch (ex: Exception) {
            failed(WorkspaceFailure.BOOT_AUTO_START_UPDATE_FAILED, ex)
        }
    }

    override fun setInstanceCrashWatchdog(instanceId: String, enabled: Boolean): HostActionOutcome {
        return try {
            lifecycleController.setCrashWatchdogEnabled(instanceId, enabled)
            val watchdog = InstanceCrashWatchdog.getInstance()
            watchdog.configureAndroid(appContext)
            watchdog.setEnabled(instanceId, enabled)
            HostActionOutcome(
                accepted = true,
                completed = true,
                message = if (enabled) "已开启崩溃自动拉起看门狗" else "已关闭崩溃自动拉起看门狗",
            )
        } catch (ex: Exception) {
            failed(WorkspaceFailure.WATCHDOG_UPDATE_FAILED, ex)
        }
    }

    private fun failed(issue: WorkspaceFailure, error: Exception): HostActionOutcome {
        if (error is InterruptedException) Thread.currentThread().interrupt()
        Log.w(TAG, issue.logLine(error))
        return issue.outcome()
    }

    internal data class EngineCapabilityProjection(
        val recommendedEngineId: String,
        val recommendedEngineLabel: String,
        val engines: List<EngineCapabilityEntry>,
    )

    companion object {
        private const val TAG = "AndroidWorkspaceHostPort"
        private const val GIB = 1024L * 1024L * 1024L
        private const val MAX_LOG_CHARS = 65536
        private const val MAX_LOG_LINES = 400

        /**
         * Aligns workstation recommendation copy with the per-page-size bucket admission gate:
         * public builds keep QEMU as the honest default while disclosing available 4 KB UML opt-in
         * profiles and keeping 16 KB hosts fail-closed on QEMU.
         */
        internal fun projectRecommendationSummary(
            isolatedQa: Boolean,
            umlFastBundled: Boolean,
            umlFullBundled: Boolean = false,
            hostPageSizeBytes: Long,
            hostRestriction: String? = null,
        ): Pair<String?, String?> {
            val is4kHost = StandaloneUmlPreflightProbe.allowsHostPageSize(hostPageSizeBytes, false)
            val qemuTitle = "当前环境推荐 · QEMU 兼容档"
            return when {
                hostRestriction != null -> Pair(qemuTitle, "$hostRestriction，请使用 QEMU 兼容引擎。")
                isolatedQa && is4kHost && umlFastBundled -> Pair(
                    "当前环境推荐 · UML 快速档",
                    "隔离 QA 通道已内置轻量 UML 载荷，支持复用本地离线根盘镜像快速启动。",
                )
                isolatedQa && is4kHost && umlFullBundled -> Pair(
                    "当前环境推荐 · UML 完整档",
                    "隔离 QA 通道已内置完整档 UML 内核，可测试 Debian / Ubuntu 的 systemd 等增强特性。",
                )
                !isolatedQa && is4kHost && umlFastBundled && umlFullBundled -> Pair(
                    qemuTitle,
                    "默认使用 QEMU 兼容引擎；4 KB 设备已在目录开放 Alpine UML 快速档与 Debian / Ubuntu UML 完整档可选。",
                )
                !isolatedQa && is4kHost && umlFastBundled -> Pair(
                    qemuTitle,
                    "默认使用 QEMU 兼容引擎；4 KB 设备已在目录开放 Alpine UML 快速档可选。",
                )
                !isolatedQa && is4kHost && umlFullBundled -> Pair(
                    qemuTitle,
                    "默认使用 QEMU 兼容引擎；4 KB 设备已在向导开放 Debian / Ubuntu UML 完整档可选。",
                )
                !is4kHost -> Pair(
                    qemuTitle,
                    "${umlPageSizeRestriction(hostPageSizeBytes)}；新建实例使用 QEMU 兼容引擎。",
                )
                else -> Pair(
                    qemuTitle,
                    "可前往发行版目录创建 Linux 实例，或导入现有归档。",
                )
            }
        }

        /**
         * Projects the hardware engine matrix honestly against bundled payloads, channel isolation,
         * and the 4 KB / 16 KB host page-size admission buckets.
         */
        internal fun projectEngineCapabilities(
            isolatedQa: Boolean,
            umlFastBundled: Boolean,
            umlFullBundled: Boolean,
            pvmLabel: String,
            pvmDetail: String,
            hostPageSizeBytes: Long,
            hostRestriction: String? = null,
        ): EngineCapabilityProjection {
            val is4kHost = StandaloneUmlPreflightProbe.allowsHostPageSize(hostPageSizeBytes, false)
            val umlFastAvailable = hostRestriction == null && umlFastBundled && is4kHost
            val umlFullAvailable = hostRestriction == null && umlFullBundled && is4kHost
            val umlFastRecommended = isolatedQa && umlFastAvailable
            val umlFullRecommended = isolatedQa && !umlFastAvailable && umlFullAvailable
            val qemuRecommended = !umlFastRecommended && !umlFullRecommended

            val qemuEntry = EngineCapabilityEntry(
                engineId = "qemu",
                title = "QEMU TCG 兼容引擎",
                available = true,
                recommended = qemuRecommended,
                statusLabel = "通用兼容可用",
                detail = "跨设备标准软件虚拟化基线，支持多发行版云镜像与端口转发。",
            )
            val umlFastEntry = EngineCapabilityEntry(
                engineId = "uml_fast",
                title = "UML 快速档（用户态内核）",
                available = umlFastAvailable,
                recommended = umlFastRecommended,
                statusLabel = when {
                    umlFastAvailable && isolatedQa -> "隔离通道可用"
                    umlFastAvailable -> "4 KB 设备可选"
                    hostRestriction != null -> "宿主不兼容"
                    umlFastBundled -> umlPageSizeBlockLabel(hostPageSizeBytes)
                    else -> "当前通道未打包"
                },
                detail = when {
                    umlFastAvailable && isolatedQa -> "无需 Root，可在隔离 QA 通道创建并复用已缓存的离线根盘。"
                    umlFastAvailable -> "无需 Root，可在发行版目录选择 Alpine 3.22.2 快速档，向导将检查根盘镜像。"
                    hostRestriction != null -> "$hostRestriction；请使用 QEMU 兼容引擎。"
                    umlFastBundled -> "${umlPageSizeRestriction(hostPageSizeBytes)}；请使用 QEMU 兼容引擎。"
                    else -> "当前构建通道未内置 UML Fast 载荷。"
                },
            )
            val umlFullEntry = EngineCapabilityEntry(
                engineId = "uml_full",
                title = "UML 完整档（SMP / systemd 扩展内核）",
                available = umlFullAvailable,
                recommended = umlFullRecommended,
                statusLabel = when {
                    umlFullAvailable && isolatedQa -> "隔离通道可用"
                    umlFullAvailable -> "4 KB 设备可选"
                    hostRestriction != null -> "宿主不兼容"
                    umlFullBundled -> umlPageSizeBlockLabel(hostPageSizeBytes)
                    else -> "当前通道未打包"
                },
                detail = when {
                    umlFullAvailable && isolatedQa -> "面向隔离 QA 与增强访客特性测试的完整内核配置。"
                    umlFullAvailable -> "支持 4 KB 物理设备上的 Debian 13 与 Ubuntu 24.04 原生 systemd，可在向导手动切换。"
                    hostRestriction != null -> "$hostRestriction；请使用 QEMU 兼容引擎。"
                    umlFullBundled -> "${umlPageSizeRestriction(hostPageSizeBytes)}；请使用 QEMU 兼容引擎。"
                    else -> "当前构建通道未内置 UML 完整档载荷。"
                },
            )
            val avfEntry = EngineCapabilityEntry(
                engineId = "avf",
                title = "AVF / pVM 编译加速（实验）",
                // This is never a selectable main-instance engine. A bound
                // listener is not a successful compile or a usable AVF OS.
                available = false,
                recommended = false,
                statusLabel = pvmLabel,
                detail = pvmDetail,
            )

            val engines = if (qemuRecommended) {
                listOf(qemuEntry, umlFastEntry, umlFullEntry, avfEntry)
            } else {
                listOf(umlFastEntry, umlFullEntry, qemuEntry, avfEntry)
            }
            val recommendedId = when {
                umlFastRecommended -> "uml_fast"
                umlFullRecommended -> "uml_full"
                else -> "qemu"
            }
            val recommendedLabel = when {
                umlFastRecommended -> "UML 快速档"
                umlFullRecommended -> "UML 完整档"
                else -> "QEMU 兼容档"
            }
            return EngineCapabilityProjection(
                recommendedEngineId = recommendedId,
                recommendedEngineLabel = recommendedLabel,
                engines = engines,
            )
        }

        /** An explicit UML archive never changes engines merely because this host lacks its profile. */
        internal fun umlProfileBlocker(
            kernelProfile: String?,
            distroId: String,
            profiles: StandaloneUmlPreflightProbe.InstalledProfiles,
            hostPageSizeBytes: Long,
            distroVersion: String? = null,
        ): String? {
            profiles.hostRestriction()?.let { return it }
            if (!StandaloneUmlPreflightProbe.allowsHostPageSize(hostPageSizeBytes, false)) {
                return umlPageSizeRestriction(hostPageSizeBytes)
            }
            val profile = when (kernelProfile?.trim()?.lowercase()) {
                // Legacy explicit UML metadata is fast-only, just as in UmlBootPlanResolver.
                null, "", "fast-up-arm64" -> {
                    if (!profiles.fast()) return "当前安装包缺少 UML 快速档载荷"
                    UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64
                }
                "full-smp-arm64" -> {
                    if (!profiles.full()) return "当前安装包缺少 UML 完整档载荷"
                    UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64
                }
                else -> return "当前版本无法识别此 UML 内核档位"
            }
            val distro = UmlDistroCapabilityCatalog.evaluate(distroId, distroVersion, profile)
            if (!distro.canRunInQa(StandaloneUmlPreflightProbe.isDistroValidationBuild(distroId, distroVersion))) {
                return "当前内核档位尚不支持此发行版"
            }
            return null
        }

        private fun umlPageSizeBlockLabel(bytes: Long): String = when {
            bytes <= 0L -> "宿主页大小未知"
            bytes == 16384L -> "待 16 KB 真机验证"
            else -> "不支持此宿主页大小"
        }

        private fun umlPageSizeRestriction(bytes: Long): String = when {
            bytes <= 0L -> "无法读取宿主页大小，暂不可用 UML"
            bytes == 16384L -> "当前宿主为 16 KB 页，尚未通过 UML 真机验证"
            else -> "UML 不支持当前宿主页大小（${bytes} B）"
        }

        private fun resolveEngineId(
            instance: InstanceLifecycle.Instance,
            identity: ExecutionStrategyPresentation.RuntimeIdentity,
        ): String =
            identity.strategy?.name?.lowercase()
                ?: if (instance.executionIdentity().strategy().isUnknown) {
                    "unknown"
                } else {
                    "software_virtualization"
                }
    }
}
