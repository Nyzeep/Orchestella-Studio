package io.github.nyzeep.orchestella

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import io.github.nyzeep.orchestella.runtime.capability.AvfCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.capability.DeviceCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.engineavf.AvfVirtualMachineEngine
import io.github.nyzeep.orchestella.runtime.engineavf.ReflectiveAvfVirtualMachineApi
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.AcceleratorFactProvider
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.runtime.instance.duallane.LaneClock
import io.github.nyzeep.orchestella.runtime.instance.duallane.LaneEventSink
import io.github.nyzeep.orchestella.runtime.instance.duallane.LaneStartException
import java.time.Clock
import java.util.function.BooleanSupplier

/** Shared Android ports. Starting a guest must never require mounting a second UI. */
internal class AndroidLaunchBindings(
    private val context: Context,
    private val instanceStore: InstanceLifecycle.FileStore,
    private val settingsManager: SettingsManager,
    private val avfReadiness: () -> AvfCapabilityEvaluator.AvfReadiness?,
) {
    init {
        InstanceCrashWatchdog.getInstance().configureAndroid(context)
    }

    private val filesDir get() = context.filesDir

    // Lane A（2026-11-13）：随行 UML face 的 Android 侧绑定。face 经装配槽的
    // spawner 注入重载构造（drain 线程消费内置 initramfs 的 §4 契约串），生命
    // 周期由 InstanceLaunchCoordinator 的 UmlFaceLane 端口驱动；日志沿
    // OrchestellaUml 家族 tag（UmlFaceKeepAliveService 既有 tag），不发明新 tag。
    private val umlFaceConsoleLog: (String) -> Unit = { line ->
        android.util.Log.i("OrchestellaUml", line)
    }
    private val umlFaceConsoleSink = UmlFaceConsoleSink(
        faceSource = { UmlFaceStatusRegistry.current()?.face },
        log = umlFaceConsoleLog,
    )
    // Gate 2（2026-11-13，umnet 候选 a）：net supervisor 包装层包住 drain spawner。
    // compileBridge flag 为 off 时逐字节透传原命令（既有行为）；为 on 且
    // nativeLibraryDir 两库（libuml_net.so/libuml_passt.so，stageUmlNetHelper
    // staged）在位时重写为 umnet supervisor 调用并附 PASST_ANDROID_NO_ISOLATION=1；
    // 为 on 而库缺时 spawn 抛指名 IOException——launcher 的 SPAWN_FAILED 固定码
    // 接住，绝不静默降级冒充可路由。console 链不破：drain 仍归
    // ConsoleDrainingUmlSpawner，umnet stdout=内核 console（fd 透传）。
    private val umlConsoleSpawner = UmlNetSupervisorSpawner(
        delegate = ConsoleDrainingUmlSpawner(umlFaceConsoleSink),
        enabled = BuildConfig.UML_COMPILE_BRIDGE,
        nativeLibraryDir = { java.io.File(context.applicationInfo.nativeLibraryDir) },
    )
    // Gate 1（2026-11-13，编译桥 D-1 接线）：第四 flag（orchestella.uml.
    // compileBridge）为 off 时 wiring 全程惰性——arm 日志保持逐字节 channel=
    // unwired、无 submitter listener；为 on 时 arm 供给 UML-TCP lane 通道
    // （UmlChannels.overTcpLane 经装配槽 6 参重载入缝），arm 日志翻转为
    // channel=wired。launch 形态（fastProfile）与可路由（compileBridge）是
    // 两个独立 flag，互不推导。
    private val umlCompileBridge = UmlCompileBridgeWiring(
        enabled = BuildConfig.UML_COMPILE_BRIDGE,
        log = umlFaceConsoleLog,
    )
    private val umlFaceRideAlong = UmlFaceRideAlong(
        backend = { _, gate, channel ->
            // Gate 2 E2E（launcher v2 wiring，2026-11-13）：wired arm（compileBridge
            // flag on 且 D-1 lane 通道已开）且 rootfs 解包树就绪时，face 命令行经既有
            // extraArgs 缝追加外置根三参数（umroot=<解包树绝对路径> /
            // umrootfstype=hostfs / um.net=1）——fastProfileCommand 之后逐字追加，
            // initramfs init switch_root 进注入的 v2 启动器（passt DHCP 出网 +
            // distccd 驻留）。其余形态（flag off / lane 未开 / rootfs 未就绪或未装）
            // 零 extraArgs，探针形态逐字节不变——unwired face 的 EOF 收割契约依赖
            // 探针自终止，绝不把 unwired face 变成长驻内核。512M / host-1 单核
            // （fast 形态语义宽 1）保持 defaults 不变。
            val defaults = UmlFaceLauncher.LaunchParams.defaults()
            val launchParams = UmlFaceLauncher.LaunchParams(
                defaults.memMb(),
                defaults.ncpus(),
                if (channel != null) umlRootfsExtraArgs() else UmlRootfsExtraArgs.NONE,
            )
            if (channel != null) {
                AcceleratorLaneAssembly.umlFace(
                    gate,
                    UmlFaceKeepAliveService.environment(context),
                    launchParams,
                    UmlFaceKeepAliveService.keepAlive(context),
                    umlConsoleSpawner,
                    channel,
                )
            } else {
                AcceleratorLaneAssembly.umlFace(
                    gate,
                    UmlFaceKeepAliveService.environment(context),
                    launchParams,
                    UmlFaceKeepAliveService.keepAlive(context),
                    umlConsoleSpawner,
                )
            }
        },
        compileBridge = umlCompileBridge,
        log = umlFaceConsoleLog,
    )

    private fun umlRootfsExtraArgs(): List<String> {
        return try {
            UmlRootfsExtraArgs.forArm(
                BuildConfig.UML_COMPILE_BRIDGE,
                UmlRootfsProvisioner.readiness(filesDir.toPath()),
            )
        } catch (_: java.io.IOException) {
            UmlRootfsExtraArgs.NONE
        }
    }

    fun reconcileOrphanInstances() {
        try {
            val controller = InstanceLifecycle.Controller(instanceStore, Clock.systemUTC())
            for (instance in instanceStore.list()) {
                if (InstanceLaunchGuard.isInFlight(instance.id())) {
                    continue
                }
                if (instance.state() == InstanceLifecycle.State.RUNNING && ExecutionSessionRegistry.get(instance.id()) == null) {
                    try {
                        controller.reconcileAfterHostDeath(instance.id(), InstanceLifecycle.State.INTERRUPTED)
                    } catch (failure: Exception) {
                        // A failed per-instance reconcile must not abort the pass, but leaving it
                        // unlogged strands the instance in a ghost RUNNING state with no trail.
                        android.util.Log.w(
                            "OrchestellaLaunch",
                            "orphan reconcile failed id=${instance.id()} type=${failure.javaClass.simpleName}"
                        )
                    }
                }
            }
        } catch (failure: Exception) {
            // Store-level failure (list/controller construction): skip the pass, keep a trail.
            android.util.Log.w("OrchestellaLaunch", "orphan reconcile pass failed type=${failure.javaClass.simpleName}")
        }
    }

    private fun currentBadge(assessment: DeviceCapabilityEvaluator.Assessment): String {
        val readiness = avfReadiness()
        if (assessment.canCreateFullLinuxInstance() && readiness != null &&
            readiness.status() == AvfCapabilityEvaluator.AvfStatus.READY
        ) {
            return readiness.performanceBadge()
        }
        return assessment.performanceBadge()
    }

    @JvmOverloads
    fun coordinator(
        launchFeedback: InstanceLaunchCoordinator.LaunchUi,
        rememberSelection: Boolean = true,
    ): InstanceLaunchCoordinator = InstanceLaunchCoordinator(
        store = instanceStore,
        settings = launchSettings(rememberSelection),
        foreground = launchForeground,
        ui = launchFeedback,
        copy = launchCopy,
        diagnostics = launchDiagnostics,
        cleanupBridge = InstanceLaunchCoordinator.CleanupBridge { instanceId ->
            UmlInstanceLauncher.takeLastCleanupResult(instanceId)
                ?: QemuInstanceLauncher.takeLastCleanupResult(instanceId)
        },
        filesDir = filesDir,
        performanceBadge = { currentBadge(DeviceCapabilityEvaluator.evaluate(deviceProfile())) },
        preferAvf = BooleanSupplier {
            avfReadiness()?.status() == AvfCapabilityEvaluator.AvfStatus.READY
        },
        avfLaunch = InstanceStrategyLauncher.AvfLaunch { params ->
            AvfInstanceLauncher(context).launch(params)
        },
        qemuLaunch = InstanceStrategyLauncher.QemuLaunch { params ->
            QemuInstanceLauncher(context).launch(params)
        },
        customVmBackend = InstanceLaunchCoordinator.CustomVmBackend { instanceId ->
            AcceleratorVmLauncher(
                "accel-" + instanceId,
                filesDir.resolve("accelerator-image").resolve("kernel").toPath(),
                filesDir.resolve("accelerator-image").resolve("initrd").toPath(),
                filesDir.resolve("accelerator-image").resolve("rootfs.ext4").toPath(),
                AcceleratorLaunchDispatcher.ACCEL_REQUEST.ramMiB,
            ) {
                AcceleratorVmLauncher.engine(
                    AvfVirtualMachineEngine(
                        ReflectiveAvfVirtualMachineApi(
                            context, context.classLoader, AvfHiddenApiExemption::installOnce,
                        ),
                    ),
                )
            }
        },
        pvmPayloadBackend = InstanceLaunchCoordinator.PvmPayloadBackend { instanceId ->
            // Built only when the verdict selected PVM_PAYLOAD,
            // which already implies the manifest parsed. An
            // absent payload at that point is a load failure,
            // never a silent QEMU-only run.
            PvmPayloadLaneStarter.createIfInstalled(
                context,
                "accel-pvm-" + instanceId,
                AcceleratorLaunchDispatcher.GUEST_COMPILER_TRIPLE,
                AcceleratorLaunchDispatcher.PAYLOAD_READY_TIMEOUT_MS,
                AcceleratorLaunchDispatcher.STOP_GRACE_MS,
            ).orElseThrow {
                LaneStartException(PvmPayloadLaneStarter.PAYLOAD_LOAD_FAILED)
            }
        },
        factsSource = InstanceLaunchCoordinator.FactsSource {
            AcceleratorFactProvider {
                val check = PvmCompileGate.inspect(context, settingsManager.isAcceleratorLaneEnabled)
                launchDiagnostics.logAcceleratorSnapshot("pvm-preflight=${check.status}")
                check.facts
            }
        },
        payloadManifestSource = InstanceLaunchCoordinator.PayloadManifestSource {
            java.util.Optional.ofNullable(AccelExtensionResolver.admissibleExtensionManifest(context))
        },
        laneEventSink = LaneEventSink { event ->
            android.util.Log.i(
                "OrchestellaAccelerator",
                "${event.name()} ${event.lane()} ${event.code()} ${event.durationMs()}ms",
            )
        },
        laneClock = LaneClock.system(),
        clock = Clock.systemUTC(),
        orphanReconciler = Runnable { reconcileOrphanInstances() },
        umlFaceLane = umlFaceRideAlong,
        isolatedQaEnabled = BooleanSupplier { BuildConfig.IS_ISOLATED_QA_BUILD },
        standaloneUmlLaunch = InstanceStrategyLauncher.UserModeKernelLaunch { params ->
            UmlInstanceLauncher(context, instanceStore).launch(params)
        },
        explicitUmlLaunchAllowed = BooleanSupplier(::explicitUmlPayloadAvailable),
        umlAtomicFallbackEnabled = BooleanSupplier(::explicitUmlPayloadAvailable),
    )

    internal fun launchSettings(rememberSelection: Boolean) = object : InstanceLaunchCoordinator.CompanionSettings {
        override fun setLastActiveInstanceId(instanceId: String) {
            // Flutter remembers the accepted request. A delayed launch worker
            // must not undo a newer explicit switch while boot was in flight.
            if (rememberSelection) settingsManager.lastActiveInstanceId = instanceId
        }
        override fun batteryPolicy(): BatteryPolicy = settingsManager.batteryPolicy
        override fun isAcceleratorLaneEnabled(): Boolean = settingsManager.isAcceleratorLaneEnabled()
        override fun isUmlCompileFaceEnabled(): Boolean = settingsManager.isUmlCompileFaceEnabled()
    }

    private val launchForeground = object : InstanceLaunchCoordinator.ForegroundServiceHandle {
        override fun start(instanceId: String, distroTitle: String, performanceBadge: String,
            batteryPolicy: BatteryPolicy, launchGeneration: String?) {
            OrchestellaForegroundService.start(context, instanceId, distroTitle,
                performanceBadge, batteryPolicy, launchGeneration)
        }
        override fun stop(instanceId: String, generation: String?) {
            OrchestellaForegroundService.stop(context, instanceId, generation)
        }
    }

    private val launchCopy = object : InstanceLaunchCoordinator.LaunchCopy {
        override fun detailMessage(failure: Throwable): String = ErrorCopy.detailMessage(context, failure)
        override fun guestExitedStatus(): String = context.getString(R.string.launch_guest_exited)
        override fun launchStartedHardwareStatus(): String = context.getString(R.string.launch_started_hardware)
        override fun launchDegradedToSoftwareStatus(reason: String): String =
            context.getString(R.string.launch_degraded_to_software, reason)
    }

    private val launchDiagnostics = object : InstanceLaunchCoordinator.LaunchDiagnostics {
        override fun logAcceleratorSnapshot(line: String) {
            android.util.Log.i("OrchestellaAccelerator", line)
        }
        override fun logLaunchFailure(failureType: String) {
            android.util.Log.w("OrchestellaLaunch", "launch failed type=$failureType")
        }
    }

    fun explicitUmlPayloadAvailable(): Boolean {
        val profiles = StandaloneUmlPreflightProbe.installedProfiles(context)
        return profiles.hostRestriction() == null && (profiles.fast() || profiles.full()) &&
            StandaloneUmlPreflightProbe.allowsHostPageSize(
                StandaloneUmlPreflightProbe.detectHostPageSizeBytes().toLong(),
                false, // User-initiated launch is not a dedicated isolated page-size validation run.
            )
    }

    fun deviceProfile(): DeviceCapabilityEvaluator.DeviceProfile {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo().also(activityManager::getMemoryInfo)
        return DeviceCapabilityEvaluator.DeviceProfile(
            Build.VERSION.SDK_INT,
            Build.SUPPORTED_ABIS.toList(),
            memoryInfo.totalMem,
            isEmulator(),
        )
    }

    private fun isEmulator(): Boolean =
        Build.FINGERPRINT.startsWith("generic") ||
            Build.FINGERPRINT.startsWith("unknown") ||
            Build.MODEL.contains("google_sdk", ignoreCase = true) ||
            Build.MODEL.contains("Emulator", ignoreCase = true) ||
            Build.MANUFACTURER.contains("Genymotion", ignoreCase = true) ||
            Build.BRAND.startsWith("generic") ||
            Build.DEVICE.startsWith("generic") ||
            "google_sdk" == Build.PRODUCT
}
