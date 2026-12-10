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
import android.provider.Settings
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.time.Clock
import io.github.nyzeep.orchestella.BuildConfig
import io.github.nyzeep.orchestella.ColdBackupGuard
import io.github.nyzeep.orchestella.DesktopEntryPolicy
import io.github.nyzeep.orchestella.DesktopLaunchIntent
import io.github.nyzeep.orchestella.DistroCreatabilityProjection
import io.github.nyzeep.orchestella.DistroInstanceCreator
import io.github.nyzeep.orchestella.ExecutionSessionRegistry
import io.github.nyzeep.orchestella.ExecutionStrategyPresentation
import io.github.nyzeep.orchestella.HostHardwareDetector
import io.github.nyzeep.orchestella.InstanceActionSafety
import io.github.nyzeep.orchestella.InstanceDetailActionRules
import io.github.nyzeep.orchestella.InstanceDetailActivity
import io.github.nyzeep.orchestella.InstanceHardwareConfigEditor
import io.github.nyzeep.orchestella.InstanceLaunchGuard
import io.github.nyzeep.orchestella.LaunchDiagnosticStore
import io.github.nyzeep.orchestella.LocalEditorActivity
import io.github.nyzeep.orchestella.MainActivity
import io.github.nyzeep.orchestella.PortForwardingRuleValidator
import io.github.nyzeep.orchestella.TerminalActivity
import io.github.nyzeep.orchestella.UmlRootfsProvisioner
import io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingEngine
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule
import io.github.nyzeep.orchestella.runtime.contract.Protocol
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig
import io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig
import io.github.nyzeep.orchestella.runtime.network.PortForwardingManager
import io.github.nyzeep.orchestella.ssh.SshProfile
import io.github.nyzeep.orchestella.ssh.SshProfileStore
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3DistroIcons
import io.github.nyzeep.orchestella.ui.oe3.motion.Oe3MotionSystem
import io.github.nyzeep.orchestella.ui.screens.config.ConfigPreferences
import io.github.nyzeep.orchestella.ui.screens.config.SectionMotion
import io.github.nyzeep.orchestella.ui.screens.config.SharedPreferencesConfigStore
import java.io.IOException
import java.util.UUID

/**
 * Production Android host adapter binding [FlutterWorkspaceController] to
 * Orchestella's authoritative Java/Kotlin instance store, live sessions,
 * native TerminalActivity / DesktopActivity intents, and fallback Compose routes.
 */
class AndroidWorkspaceHostPort(
    private val activity: Activity,
    private val instanceStore: InstanceLifecycle.FileStore,
    private val onStartRequested: (String) -> HostActionOutcome,
    private val onStopRequested: (String, Boolean) -> HostActionOutcome,
    private val onPickWallpaperRequested: () -> HostActionOutcome = {
        HostActionOutcome(accepted = false, errorCode = "PICKER_UNAVAILABLE", message = "未挂载系统壁纸选择器")
    },
    private val onExportBackupRequested: (String) -> HostActionOutcome = {
        HostActionOutcome(accepted = false, errorCode = "BACKUP_UNAVAILABLE", message = "未挂载冷备份导出器")
    },
    private val onRestartRequested: (String) -> HostActionOutcome = { id ->
        onStopRequested(id, false)
    },
    private val onPickCustomRootfsRequested: () -> HostActionOutcome = {
        HostActionOutcome(accepted = false, errorCode = "PICKER_UNAVAILABLE", message = "未挂载根盘选择器")
    },
    private val onImportArchiveRequested: () -> HostActionOutcome = {
        HostActionOutcome(accepted = false, errorCode = "IMPORT_UNAVAILABLE", message = "未挂载归档导入器")
    },
) : WorkspaceHostPort {

    private val appContext: Context = activity.applicationContext
    private val configPreferences = ConfigPreferences(SharedPreferencesConfigStore(appContext))
    private val lifecycleController = InstanceLifecycle.Controller(instanceStore, Clock.systemUTC())
    private val sshProfileStore = SshProfileStore(appContext)

    override fun listInstances(): List<HostInstanceRecord> {
        val instances = try {
            instanceStore.list()
        } catch (_: IOException) {
            return emptyList()
        }
        return instances.map { instance ->
            val session = ExecutionSessionRegistry.get(instance.id())
            val liveAlive = ExecutionSessionRegistry.getLiveSession(instance.id())?.isAlive == true
            val identity = ExecutionStrategyPresentation.forInstance(instance, session)
            val hw = instance.hardwareConfig()
            val distroId = instance.distro().id()
            val brand = Oe3DistroIcons.brandOf(distroId)?.displayName
                ?: distroId.replaceFirstChar { it.uppercase() }
            val version = instance.distro().version().trim()
            val displayName = if (version.isEmpty()) brand else "$brand $version"

            val status = when (instance.state()) {
                InstanceLifecycle.State.RUNNING ->
                    if (liveAlive) InstanceStatus.RUNNING else InstanceStatus.DISCONNECTED
                InstanceLifecycle.State.PROVISIONING -> InstanceStatus.PREPARING
                InstanceLifecycle.State.STOPPED,
                InstanceLifecycle.State.CREATED -> InstanceStatus.STOPPED
                InstanceLifecycle.State.SUSPENDED -> InstanceStatus.SUSPENDED
                InstanceLifecycle.State.INTERRUPTED,
                InstanceLifecycle.State.CRASHED -> InstanceStatus.ERROR
            }

            HostInstanceRecord(
                id = instance.id(),
                name = displayName,
                hostname = instance.hostname(),
                distroId = distroId,
                defaultUser = instance.defaultUser(),
                bridgeToken = instance.bridgeToken(),
                status = status,
                engineId = instance.executionIdentity().strategy().strategy().name.lowercase(),
                engineLabel = identity.compactLabel,
                cpuCores = (hw?.cpuCores() ?: 2).toLong(),
                ramMb = (hw?.ramMegabytes() ?: 2048).toLong(),
                diskGb = ((hw?.diskCapacityBytes() ?: (8L * GIB)) / GIB),
                liveSessionAlive = liveAlive,
                supportsRfbDisplay = session?.capabilityMatrix()?.supportsRfbDisplay() == true,
                blocked = false,
                statusDetail = when (status) {
                    InstanceStatus.DISCONNECTED -> "运行会话已中断，请检查或重新启动实例"
                    InstanceStatus.ERROR -> "实例上次运行异常中断，建议检查日志后重启"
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
            legacyComposeShellAvailable = true,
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
        if (routeKey.startsWith("instance_detail:")) {
            val id = routeKey.substringAfter("instance_detail:")
            val intent = Intent(activity, InstanceDetailActivity::class.java)
                .putExtra("instanceId", id)
            activity.startActivity(intent)
            return HostActionOutcome(accepted = true, completed = true)
        }
        if (routeKey == "legacy_workstation") {
            FlutterShellConfig.setEnabled(appContext, false)
        }
        val intent = Intent(activity, MainActivity::class.java)
            .putExtra(FlutterShellConfig.EXTRA_FORCE_LEGACY_SHELL, true)
            .putExtra(FlutterShellConfig.EXTRA_LEGACY_ROUTE, routeKey)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        activity.startActivity(intent)
        return HostActionOutcome(accepted = true, completed = true)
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

    override fun recommendationSummary(): Pair<String?, String?> {
        return if (BuildConfig.UML_BUNDLED_FAST_PROFILE) {
            Pair(
                "当前环境推荐 · UML 快速档",
                "已内置轻量 UML 载荷，支持复用本地离线根盘镜像快速启动。",
            )
        } else {
            Pair(
                "当前环境推荐 · QEMU 兼容档",
                "可前往发行版目录创建或导入现有 Linux 归档。",
            )
        }
    }

    // --- Stage 2A: Instance detail, lifecycle, hardware, SSH & port forwarding ---

    override fun readInstanceDetail(instanceId: String): InstanceDetailData? {
        val instance = try {
            instanceStore.load(instanceId)
        } catch (_: IOException) {
            null
        } ?: return null

        val session = ExecutionSessionRegistry.get(instance.id())
        val liveAlive = ExecutionSessionRegistry.getLiveSession(instance.id())?.isAlive == true
        val launching = InstanceLaunchGuard.isInFlight(instance.id())
        val hw = instance.hardwareConfig() ?: VmHardwareConfig.defaultConfig()
        val identity = ExecutionStrategyPresentation.forInstance(instance, session)
        val distroId = instance.distro().id()
        val brand = Oe3DistroIcons.brandOf(distroId)?.displayName
            ?: distroId.replaceFirstChar { it.uppercase() }
        val version = instance.distro().version().trim()
        val displayName = if (version.isEmpty()) brand else "$brand $version"

        val status = when (instance.state()) {
            InstanceLifecycle.State.RUNNING ->
                if (liveAlive) InstanceStatus.RUNNING else InstanceStatus.DISCONNECTED
            InstanceLifecycle.State.PROVISIONING -> InstanceStatus.PREPARING
            InstanceLifecycle.State.STOPPED,
            InstanceLifecycle.State.CREATED -> InstanceStatus.STOPPED
            InstanceLifecycle.State.SUSPENDED -> InstanceStatus.SUSPENDED
            InstanceLifecycle.State.INTERRUPTED,
            InstanceLifecycle.State.CRASHED -> InstanceStatus.ERROR
        }

        val canOpenDesktop = DesktopEntryPolicy.effectiveCanLaunchDesktop(
            instanceRunning = status == InstanceStatus.RUNNING,
            supportsRfbDisplay = session?.capabilityMatrix()?.supportsRfbDisplay() == true,
        )
        val summary = InstanceSummary(
            id = instance.id(),
            name = displayName,
            hostname = instance.hostname(),
            distroId = distroId,
            status = status,
            engineId = instance.executionIdentity().strategy().strategy().name.lowercase(),
            engineLabel = identity.compactLabel,
            cpuCores = hw.cpuCores().toLong(),
            ramMb = hw.ramMegabytes().toLong(),
            diskGb = (hw.diskCapacityBytes() / GIB).coerceAtLeast(1L),
            canOpenTerminal = status == InstanceStatus.RUNNING,
            canOpenDesktop = canOpenDesktop,
            canLaunch = status == InstanceStatus.STOPPED || status == InstanceStatus.SUSPENDED,
            canStop = status == InstanceStatus.RUNNING ||
                status == InstanceStatus.PREPARING ||
                status == InstanceStatus.DISCONNECTED,
            statusDetail = when (status) {
                InstanceStatus.DISCONNECTED -> "运行会话已中断，请复位状态或重新启动"
                InstanceStatus.ERROR -> "实例上次运行异常中断，建议查看日志或复位"
                else -> null
            },
        )

        val physicalBytes = try {
            if (Files.exists(instance.rootVolume())) Files.size(instance.rootVolume()) else 0L
        } catch (_: Exception) {
            0L
        }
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
            InstanceDetailActionRules.sshCommand(instance.defaultUser(), pfRules)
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
            val msg = diag.message()?.takeIf { it.isNotBlank() } ?: "运行异常退出"
            "$msg（退出码 ${diag.exitCode()}）"
        }
        val canExport = ColdBackupGuard.canExport(
            instance.state(),
            hasSession = session != null,
            launching = launching,
        )
        val canModifyHw = InstanceActionSafety.canUpdateHardware(instance.state())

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
            canClone = InstanceActionSafety.canClone(instance.state()),
            canResetState = instance.state() == InstanceLifecycle.State.INTERRUPTED ||
                instance.state() == InstanceLifecycle.State.CRASHED ||
                status == InstanceStatus.DISCONNECTED ||
                instance.state() == InstanceLifecycle.State.SUSPENDED,
            canDelete = InstanceActionSafety.canDelete(instance.state()),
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
            HostActionOutcome(
                accepted = false,
                errorCode = "CLONE_FAILED",
                message = ex.message ?: "克隆实例失败",
                retryable = true,
            )
        }
    }

    override fun resetInstanceState(instanceId: String): HostActionOutcome {
        return try {
            val current = instanceStore.load(instanceId)
                ?: return HostActionOutcome(false, errorCode = "INSTANCE_NOT_FOUND", message = "实例不存在")
            when (current.state()) {
                InstanceLifecycle.State.RUNNING,
                InstanceLifecycle.State.SUSPENDED ->
                    lifecycleController.reconcileAfterHostDeath(current.id(), InstanceLifecycle.State.STOPPED)
                else -> lifecycleController.resetToStopped(current.id())
            }
            HostActionOutcome(accepted = true, completed = true, message = "实例状态已复位为已停止")
        } catch (ex: Exception) {
            HostActionOutcome(
                accepted = false,
                errorCode = "RESET_FAILED",
                message = ex.message ?: "状态复位失败",
                retryable = true,
            )
        }
    }

    override fun deleteInstance(instanceId: String): HostActionOutcome {
        return try {
            lifecycleController.delete(instanceId)
            HostActionOutcome(accepted = true, completed = true, message = "实例及磁盘卷已永久删除")
        } catch (ex: Exception) {
            HostActionOutcome(
                accepted = false,
                errorCode = "DELETE_FAILED",
                message = ex.message ?: "删除实例失败",
                retryable = false,
            )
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
            HostActionOutcome(
                accepted = false,
                errorCode = "HARDWARE_UPDATE_REJECTED",
                message = ex.message ?: "硬件配额更新失败",
                retryable = false,
            )
        }
    }

    override fun exportInstanceBackup(instanceId: String): HostActionOutcome =
        onExportBackupRequested(instanceId)

    override fun launchLocalEditor(record: HostInstanceRecord): HostActionOutcome {
        return try {
            val intent = Intent(activity, LocalEditorActivity::class.java)
                .putExtra("instanceId", record.id)
                .putExtra("bridgeToken", record.bridgeToken)
            activity.startActivity(intent)
            HostActionOutcome(accepted = true, completed = true, message = "已打开原生本地编辑器")
        } catch (ex: Exception) {
            HostActionOutcome(
                accepted = false,
                errorCode = "EDITOR_LAUNCH_FAILED",
                message = ex.message ?: "无法打开本地编辑器",
                retryable = true,
            )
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
        val pageSize = try {
            Os.sysconf(OsConstants._SC_PAGESIZE).coerceAtLeast(4096L)
        } catch (_: Throwable) {
            4096L
        }
        val arch = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        val kernelVer = System.getProperty("os.version") ?: "Linux"
        val totalCores = (profile?.totalCores() ?: Runtime.getRuntime().availableProcessors()).coerceAtLeast(1)
        val totalRamMb = (profile?.totalRamMb() ?: 0).coerceAtLeast(0)
        val availRamMb = (profile?.availRamMb() ?: 0).coerceAtLeast(0)
        val recCores = profile?.recommendedCpuCores() ?: (totalCores - 1).coerceAtLeast(1)
        val recRamMb = profile?.recommendedRamMegabytesAligned(256) ?: 2048
        val maxSafeRamMb = (totalRamMb - 2048).coerceAtLeast(512)

        val umlFast = BuildConfig.UML_BUNDLED_FAST_PROFILE
        val umlFull = BuildConfig.UML_BUNDLED_FULL_PROFILE
        val engines = listOf(
            EngineCapabilityEntry(
                engineId = "uml_fast",
                title = "UML 快速档（用户态内核）",
                available = umlFast,
                recommended = umlFast,
                statusLabel = if (umlFast) "已内置就绪" else "当前通道未打包",
                detail = if (umlFast) {
                    "免 Root 直接执行，兼容 4 KB/16 KB 页大小与本地离线根盘。"
                } else {
                    "当前构建通道未内置 UML Fast 载荷。"
                },
            ),
            EngineCapabilityEntry(
                engineId = "uml_full",
                title = "UML 完整档（桌面/扩展内核）",
                available = umlFull,
                recommended = !umlFast && umlFull,
                statusLabel = if (umlFull) "隔离通道可用" else "未启用",
                detail = "面向隔离 QA 与增强访客特性测试的完整内核配置。",
            ),
            EngineCapabilityEntry(
                engineId = "qemu",
                title = "QEMU TCG 兼容引擎",
                available = true,
                recommended = !umlFast && !umlFull,
                statusLabel = "通用兼容可用",
                detail = "跨设备标准软件虚拟化基线，支持多发行版云镜像与端口转发。",
            ),
            EngineCapabilityEntry(
                engineId = "avf",
                title = "Android AVF / pVM 硬件加速",
                available = Build.VERSION.SDK_INT >= 34 && BuildConfig.ACCELERATOR_LANE_ENABLED,
                recommended = false,
                statusLabel = if (Build.VERSION.SDK_INT >= 34) "需系统权限校验" else "当前系统不支持",
                detail = "需 Android 14+ 设备及厂商开启受保护虚拟机（pVM）支持。",
            ),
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
            recommendedEngineId = if (umlFast) "uml_fast" else "qemu",
            recommendedEngineLabel = if (umlFast) "UML 快速档" else "QEMU 兼容档",
            engines = engines,
        )
    }

    override fun listSshProfiles(instanceId: String?): List<SshProfileData> {
        val all = sshProfileStore.getAllProfiles()
        val filtered = if (instanceId.isNullOrBlank()) all else all.filter { it.instanceId == instanceId || it.instanceId == null }
        return filtered.map { profile ->
            SshProfileData(
                id = profile.id,
                label = profile.label,
                host = profile.host,
                port = profile.port.toLong(),
                username = profile.username,
                authMode = profile.authMode.name,
                instanceId = profile.instanceId,
                cliCommand = profile.buildCliCommand(),
                uriString = profile.buildUriString(),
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
            val model = SshProfile(
                id = profile.id.ifBlank { UUID.randomUUID().toString() },
                label = profile.label.trim().ifEmpty { "${profile.username}@${profile.host}" },
                host = profile.host.trim(),
                port = profile.port.toInt(),
                username = profile.username.trim(),
                authMode = mode,
                instanceId = profile.instanceId?.takeIf { it.isNotBlank() },
            )
            sshProfileStore.saveOrUpdate(model)
            HostActionOutcome(accepted = true, completed = true, message = "SSH 配置已保存")
        } catch (ex: Exception) {
            HostActionOutcome(false, errorCode = "SSH_SAVE_FAILED", message = ex.message ?: "保存 SSH 配置失败")
        }
    }

    override fun deleteSshProfile(profileId: String): HostActionOutcome {
        return try {
            sshProfileStore.deleteProfile(profileId)
            HostActionOutcome(accepted = true, completed = true, message = "SSH 配置已删除")
        } catch (ex: Exception) {
            HostActionOutcome(false, errorCode = "SSH_DELETE_FAILED", message = ex.message ?: "删除 SSH 配置失败")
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
        return manager.listRules().map { rule ->
            val supported = !PortForwardingRule.isReservedHostPort(rule.hostPort()) &&
                (engine == null || engine.supportsRule(rule))
            val applied = engine != null && supported && engine.isApplied(rule)
            val statusLabel = when {
                PortForwardingRule.isReservedHostPort(rule.hostPort()) -> "宿主编译通道保留端口"
                !supported -> "仅支持 TCP 127.0.0.1"
                applied -> "已在当前会话生效"
                else -> "已保存，启动会话后应用"
            }
            PortForwardRuleData(
                id = rule.id(),
                instanceId = instanceId,
                protocol = if (rule.protocol() == Protocol.UDP) PortProtocolValue.UDP else PortProtocolValue.TCP,
                hostPort = rule.hostPort().toLong(),
                guestPort = rule.guestPort().toLong(),
                description = rule.description(),
                statusLabel = statusLabel,
                enabled = applied,
                canToggle = engine != null && supported,
            )
        }
    }

    override fun addPortForward(request: PortForwardMutationRequest): HostActionOutcome {
        return try {
            val manager = PortForwardingManager.forInstance(
                request.instanceId,
                appContext.filesDir.toPath().resolve("network"),
            )
            val existing = manager.listRules()
            val validation = PortForwardingRuleValidator.validateRule(
                request.hostPort.toString(),
                request.guestPort.toString(),
                Protocol.TCP,
                existing,
            )
            if (!validation.isValid) {
                return HostActionOutcome(
                    accepted = false,
                    errorCode = validation.status.name,
                    message = validation.errorMessage ?: "端口转发规则校验失败",
                    retryable = false,
                )
            }
            val rule = PortForwardingRule.builder()
                .hostPort(request.hostPort.toInt())
                .guestPort(request.guestPort.toInt())
                .description(request.description.trim())
                .build()
            val session = ExecutionSessionRegistry.get(request.instanceId)
            val engine = session?.portForwardingEngine()?.takeIf { it.isRunning }
            manager.addRule(rule, engine)
            val applied = engine != null && engine.isApplied(rule)
            HostActionOutcome(
                accepted = true,
                completed = true,
                message = if (applied) "端口转发规则已即时启用" else "规则已保存，将在会话启动时生效",
            )
        } catch (ex: Exception) {
            HostActionOutcome(
                accepted = false,
                errorCode = "PORT_FORWARD_ADD_FAILED",
                message = ex.message ?: "添加端口转发规则失败",
                retryable = false,
            )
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
            if (enabled) {
                manager.applyRule(ruleId, engine)
            } else {
                val rule = manager.getRule(ruleId).orElse(null)
                    ?: return HostActionOutcome(false, errorCode = "RULE_NOT_FOUND", message = "规则不存在")
                engine.removeRule(rule)
            }
            HostActionOutcome(
                accepted = true,
                completed = true,
                message = if (enabled) "端口转发监听已启用" else "端口转发监听已暂停",
            )
        } catch (ex: Exception) {
            HostActionOutcome(
                accepted = false,
                errorCode = "PORT_FORWARD_TOGGLE_FAILED",
                message = ex.message ?: "切换端口转发状态失败",
                retryable = true,
            )
        }
    }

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
            HostActionOutcome(
                accepted = false,
                errorCode = "PORT_FORWARD_DELETE_FAILED",
                message = ex.message ?: "删除端口转发规则失败",
                retryable = true,
            )
        }
    }

    // --- Stage 2B: Distro Catalog & 4-Step Creation Wizard ---

    override fun listDistroCatalog(): List<DistroCatalogEntryData> {
        val filesPath = appContext.filesDir.toPath()
        val catalog = DistroCatalogRegistry.getInstance()
        val qemuProj = try {
            DistroCreatabilityProjection.project(
                strategy = FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
                filesDir = filesPath,
                catalog = catalog,
            ).associateBy { it.distroId }
        } catch (_: Exception) {
            emptyMap()
        }
        val umlProj = try {
            DistroCreatabilityProjection.project(
                strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                filesDir = filesPath,
                catalog = catalog,
            ).associateBy { it.distroId }
        } catch (_: Exception) {
            emptyMap()
        }

        return catalog.listAll().map { manifest ->
            val id = manifest.id()
            val brand = Oe3DistroIcons.brandOf(id)?.displayName
                ?: id.replaceFirstChar { it.uppercase() }
            val qStatus = qemuProj[id]
            val uStatus = umlProj[id]
            val umlReady = uStatus?.verificationState == DistroCreatabilityProjection.VerificationState.VERIFIED_READY
            val qemuReady = qStatus?.verificationState == DistroCreatabilityProjection.VerificationState.VERIFIED_READY
            val localFile = when {
                umlReady -> filesPath.resolve(UmlRootfsProvisioner.UML_ROOTFS_DIR_NAME).resolve(uStatus?.rootfsFileName.orEmpty())
                qemuReady -> filesPath.resolve("distro-inputs").resolve(manifest.rootfsFileName())
                else -> null
            }
            val localReady = umlReady || qemuReady
            val supportsUml = uStatus != null && uStatus.creatable
            val recommendedEngine = if (supportsUml && BuildConfig.UML_BUNDLED_FAST_PROFILE) "uml" else "qemu"
            val category = when (id) {
                "alpine" -> "lightweight"
                "arch", "archlinux", "opensuse" -> "rolling"
                "rocky", "almalinux", "fedora" -> "enterprise"
                "kali" -> "security"
                else -> "server_lts"
            }
            val localSummary = when {
                umlReady -> "本机 UML 离线根盘已校验就绪（免下载复用）"
                qemuReady -> "本机离线根盘已缓存校验就绪（免下载复用）"
                else -> "未检测到本机缓存，将通过镜像源下载或自定义导入"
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
                supportsUml = supportsUml,
                supportsQemu = true,
                recommendedEngine = recommendedEngine,
                localAssetReady = localReady,
                localAssetPath = localFile?.toString(),
                localAssetSummary = localSummary,
                creatable = true,
                refusalReason = null,
            )
        }
    }

    override fun pickCustomRootfs(): HostActionOutcome = onPickCustomRootfsRequested()

    override fun importInstanceArchive(): HostActionOutcome = onImportArchiveRequested()

    override fun createInstance(request: CreateInstanceRequestData): CreateInstanceResultData {
        val manifest = DistroCatalogRegistry.getInstance().get(request.distroId)
            ?: return CreateInstanceResultData(
                requestId = request.requestId,
                status = CommandStatus.REJECTED,
                createdInstanceId = null,
                errorCode = "DISTRO_NOT_FOUND",
                message = "发行版目录中不存在：${request.distroId}",
                retryable = false,
            )
        val filesPath = appContext.filesDir.toPath()
        val localStaged = filesPath.resolve("distro-inputs").resolve(manifest.rootfsFileName())
        val hasLocalStaged = Files.isRegularFile(localStaged)
        val customUri = request.customRootfsUri?.takeIf { it.isNotBlank() }

        if (!hasLocalStaged && customUri == null) {
            // Honest refusal when offline rootfs is not yet staged — never fabricate an instance!
            // Guide user cleanly to legacy online download coordinator or local rootfs import.
            return CreateInstanceResultData(
                requestId = request.requestId,
                status = CommandStatus.FAILED,
                createdInstanceId = null,
                errorCode = "ROOTFS_NOT_STAGED",
                message = "本机尚未缓存 ${manifest.rootfsFileName()}，请先选择本地离线根盘文件或通过镜像下载装配。",
                retryable = true,
            )
        }

        return try {
            val diskBytes = request.diskGb * GIB
            val hw = VmHardwareConfig.builder()
                .cpuCores(request.cpuCores.toInt())
                .ramMegabytes(request.ramMb.toInt())
                .diskCapacityBytes(diskBytes)
                .gpuAccelerationEnabled(false)
                .build()
            val userCfg = InstanceUserConfig(
                request.defaultUser.trim(),
                request.password.ifEmpty { InstanceLifecycle.newGuestPassword() },
                true,
                request.hostname.trim(),
            )
            val creator = DistroInstanceCreator(
                manifest,
                lifecycleController,
                filesPath,
                diskBytes,
            )
            val created = if (customUri != null) {
                appContext.contentResolver.openInputStream(Uri.parse(customUri))?.use { stream ->
                    creator.create(stream, manifest.sizeBytes(), hw, userCfg, null, null, null)
                } ?: throw IOException("无法读取所选自定义根盘 URI")
            } else {
                Files.newInputStream(localStaged).use { stream ->
                    creator.create(stream, manifest.sizeBytes(), hw, userCfg, null, null, null)
                }
            }
            if (request.enableSshForward) {
                try {
                    val pf = PortForwardingManager.forInstance(
                        created.id(),
                        filesPath.resolve("network"),
                    )
                    pf.addRule(
                        PortForwardingRule.builder()
                            .hostPort(request.sshHostPort.toInt())
                            .guestPort(22)
                            .description("OpenSSH")
                            .build(),
                        null,
                    )
                } catch (_: Exception) {
                    // Instance already created; non-fatal if port rule conflicts.
                }
            }
            CreateInstanceResultData(
                requestId = request.requestId,
                status = CommandStatus.COMPLETED,
                createdInstanceId = created.id(),
                errorCode = null,
                message = "实例 ${created.hostname()} 装配完成，已设为当前焦点",
                retryable = false,
            )
        } catch (ex: Exception) {
            CreateInstanceResultData(
                requestId = request.requestId,
                status = CommandStatus.FAILED,
                createdInstanceId = null,
                errorCode = "CREATE_INSTANCE_FAILED",
                message = ex.message ?: "实例创建失败，请检查存储空间与根盘校验值",
                retryable = true,
            )
        }
    }

    companion object {
        private const val GIB = 1024L * 1024L * 1024L
    }
}
