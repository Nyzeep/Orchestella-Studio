package io.github.nyzeep.orchestella.flutterbridge

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import java.io.File
import java.io.FileOutputStream
import io.github.nyzeep.orchestella.BuildConfig
import io.github.nyzeep.orchestella.DesktopEntryPolicy
import io.github.nyzeep.orchestella.DesktopLaunchIntent
import io.github.nyzeep.orchestella.ExecutionSessionRegistry
import io.github.nyzeep.orchestella.ExecutionStrategyPresentation
import io.github.nyzeep.orchestella.HostHardwareDetector
import io.github.nyzeep.orchestella.InstanceDetailActivity
import io.github.nyzeep.orchestella.MainActivity
import io.github.nyzeep.orchestella.TerminalActivity
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3DistroIcons
import io.github.nyzeep.orchestella.ui.oe3.motion.Oe3MotionSystem
import io.github.nyzeep.orchestella.ui.screens.config.ConfigPreferences
import io.github.nyzeep.orchestella.ui.screens.config.SectionMotion
import io.github.nyzeep.orchestella.ui.screens.config.SharedPreferencesConfigStore
import java.io.IOException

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
) : WorkspaceHostPort {

    private val appContext: Context = activity.applicationContext
    private val configPreferences = ConfigPreferences(SharedPreferencesConfigStore(appContext))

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

    companion object {
        private const val GIB = 1024L * 1024L * 1024L
    }
}
