package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract
import io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry
import io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog
import io.github.nyzeep.orchestella.runtime.engineuml.UmlKernelPayloadContract
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.AcceleratorFactProvider
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.AcceleratorFacts
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.CompileBackend
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.PvmCompilerManifest
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.runtime.instance.duallane.LaneClock
import io.github.nyzeep.orchestella.runtime.instance.duallane.LaneEventSink
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Clock
import java.util.Optional
import java.util.function.BooleanSupplier
import java.util.function.Supplier

/**
 * Deep module owning the Full Linux instance launch orchestration that used to
 * live inline in [MainActivity].launchInstance: admission (attach fast path,
 * orphan reconciliation, launch-guard generation), provisioning inputs
 * (mirror/firstboot assembly), strategy + accelerator dispatch, the guest-exit
 * watcher thread and the failure cleanup sequence (ADR-0020 cleanup bridge,
 * foreground-service stop, metadata decisions).
 *
 * <p>The module is pure JVM: every Android-typed resource it needs arrives as a
 * narrow injected port — the foreground-service handle, the settings reads, the
 * copy/resource-string resolution, the log instrumentation, the cleanup bridge
 * and the AVF/QEMU/custom-VM/PVM launch seams. UI feedback flows through
 * [LaunchUi]: this coordinator decides when to surface what (including the
 * generation guards that gate every late UI update), the Activity decides how
 * it is presented. `launch` returns a fixed [LaunchOutcome] terminal state for
 * callers that need the synchronous result.
 *
 * <p>Behavioral contract (kept verbatim from the extracted implementation):
 * the attach fast path, the guard-refused path, foreground service
 * start×2/stop×2 call sites and arguments, `takeLastCleanupResult` consumed
 * exactly once per failed launch, the watcher daemon thread with its
 * WAIT_FAILED/STALE guards, and the double generation gate
 * ([InstanceLaunchGuard.isLatest] + registry identity) before every success or
 * exit UI update.
 *
 * <p>Lane A (2026-11-13): the ride-along UML face ([UmlFaceLane]) arms once
 * per successful flag-on dispatch with the same double-gate value the dispatch
 * consumed, and disarms at the three accelerator-coordinator close points
 * (watcher exit, watcher exception, launch failure). A gate-off dispatch
 * returns a null coordinator and never touches the face lane at all.
 */
class InstanceLaunchCoordinator @JvmOverloads constructor(
    private val store: InstanceLifecycle.FileStore,
    private val settings: LaunchSettings,
    private val foreground: ForegroundServiceHandle,
    private val ui: LaunchUi,
    private val copy: LaunchCopy,
    private val diagnostics: LaunchDiagnostics,
    private val cleanupBridge: CleanupBridge,
    private val filesDir: File,
    private val performanceBadge: PerformanceBadgeSource,
    private val preferAvf: BooleanSupplier,
    private val avfLaunch: InstanceStrategyLauncher.AvfLaunch,
    private val qemuLaunch: InstanceStrategyLauncher.QemuLaunch,
    private val customVmBackend: CustomVmBackend,
    private val pvmPayloadBackend: PvmPayloadBackend,
    private val factsSource: FactsSource,
    private val payloadManifestSource: PayloadManifestSource,
    private val laneEventSink: LaneEventSink,
    private val laneClock: LaneClock,
    private val clock: Clock,
    private val orphanReconciler: Runnable,
    private val umlFaceLane: UmlFaceLane,
    private val isolatedQaEnabled: BooleanSupplier = BooleanSupplier { false },
    private val standaloneUmlLaunch: InstanceStrategyLauncher.UserModeKernelLaunch? = null,
    private val launchDiagnosticSink: LaunchDiagnosticSink = LaunchDiagnosticSink { },
    private val explicitUmlLaunchAllowed: BooleanSupplier = isolatedQaEnabled,
    private val umlAtomicFallbackEnabled: BooleanSupplier = BooleanSupplier { false },
    private val umlLeaseVerifier: UmlLeaseVerifier = UmlLeaseVerifier { id, rootVolume ->
        UmlInstanceLauncher.areLeasesReleased(id, rootVolume)
    },
    private val qemuFallbackDistroSupport: QemuFallbackDistroSupport = QemuFallbackDistroSupport { distroId ->
        DistroCatalogRegistry.getInstance().get(distroId) != null
    },
    private val crashWatchdog: InstanceCrashWatchdog? = InstanceCrashWatchdog.getInstance(),
) {

    /** Settings values the orchestration consumes (SettingsManager handle). */
    interface LaunchSettings {
        fun setLastActiveInstanceId(instanceId: String)
        fun batteryPolicy(): BatteryPolicy
        fun isAcceleratorLaneEnabled(): Boolean
    }

    /** Android retains the old companion choice; it never grants pVM permission. */
    interface CompanionSettings : LaunchSettings {
        fun isUmlCompileFaceEnabled(): Boolean
    }

    private data class CompileGates(val uml: Boolean, val pvm: Boolean) {
        val assembly get() = uml || pvm
    }

    /** Foreground service binding seam (OrchestellaForegroundService handle). */
    interface ForegroundServiceHandle {
        fun start(
            instanceId: String,
            distroTitle: String,
            performanceBadge: String,
            batteryPolicy: BatteryPolicy,
            launchGeneration: String?,
        )
        fun stop(instanceId: String, generation: String?)
    }

    /**
     * UI presentation seam. The typed methods must run on the UI thread;
     * [runOnUi] schedules that (Activity.runOnUiThread). The coordinator keeps
     * every decision of when/what, including the generation guards.
     */
    interface LaunchUi {
        fun runOnUi(update: Runnable)
        /** Reset the create buttons to the device-derived default enablement. */
        fun resetCreateButtons()
        /** Write the launch status line. */
        fun showStatus(message: String)
        /** Attach presentation: "已连接到运行中的实例" + terminal handoff. */
        fun showAttached(instance: InstanceLifecycle.Instance)
        /** Guard-refused presentation: "实例正在启动，请稍后再试". */
        fun showLaunchBusyStatus()
        /** Success presentation: open the terminal for this navigation payload. */
        fun showLaunchSuccess(navigation: LaunchNavigation)
        /** Loud failure presentation: status line + long toast with the same text. */
        fun surfaceLaunchFailure(message: String)
        /** Repaint the instance list. */
        fun showInstances()
    }

    /** Copy/resource-string resolution seam (ErrorCopy + launch status strings). */
    interface LaunchCopy {
        fun detailMessage(failure: Throwable): String
        fun guestExitedStatus(): String
        fun launchStartedHardwareStatus(): String
        fun launchDegradedToSoftwareStatus(reason: String): String
    }

    /** Instrumentation seam for the launch-path log call sites. */
    interface LaunchDiagnostics {
        fun logAcceleratorSnapshot(line: String)
        fun logLaunchFailure(failureType: String)
    }

    /**
     * Cleanup-outcome bridge (ADR-0020): the failed launch consumes the most
     * recent QEMU cleanup result exactly once; null when there is none.
     */
    fun interface CleanupBridge {
        fun takeLastCleanupResult(instanceId: String): RuntimeProcessSupervisor.StopResult?
    }

    /** Deferred custom-VM (accelerator image + AVF engine) backend factory. */
    fun interface CustomVmBackend {
        fun create(instanceId: String): AcceleratorVmLauncher
    }

    /** Deferred PVM payload lane factory; refuses with a fixed code when absent. */
    fun interface PvmPayloadBackend {
        fun create(instanceId: String): PvmPayloadLaneStarter
    }

    /** Per-launch accelerator facts provider source (Android edge supplies it). */
    fun interface FactsSource {
        fun create(): AcceleratorFactProvider
    }

    /** Per-launch payload-manifest read for the compiler identity snapshot. */
    fun interface PayloadManifestSource {
        fun read(): Optional<PvmCompilerManifest>
    }

    /**
     * Ride-along UML face lane port (Lane A, 2026-11-13): the launch chain
     * arms the UML compile-worker face through the assembly's
     * spawner-injecting `umlFace` slot after a successful dispatch, and
     * disarms it exactly where the accelerator coordinator closes (the
     * watcher's exit and exception paths, plus the launch failure path). The
     * gate is the same double-gate value the dispatch consumed. Implementations
     * must be honest: a refused start (GATE_DISABLED / MISSING_ASSET /
     * SPAWN_FAILED) never fakes a state — width stays 0, no keep-alive is
     * touched, and at most one face is ever bound at a time.
     */
    interface UmlFaceLane {
        /** Arms the face; answers the armed launcher, or null when declined/refused. */
        fun arm(instanceId: String, gateEnabled: Boolean): UmlFaceLauncher?

        /** Stops the face and releases its status; idempotent, mirrors [close]. */
        fun disarm(instanceId: String)

        /**
         * Gate 1 (compile bridge, ACR 2026-11-13 方案 A): publishes the
         * launch's fabric orchestrator to the lane — the compile-bridge
         * submitter dispatches through it until [disarm]. Default no-op: lanes
         * without a compile bridge ignore it.
         */
        fun bindFabric(orchestrator: FabricOrchestrator?) {}

        /** Scope compiler-only bindings too: they have no UML generation. */
        fun bindFabric(instanceId: String, orchestrator: FabricOrchestrator) {
            bindFabric(orchestrator)
        }
    }

    /** Performance badge source for the first foreground-service start. */
    fun interface PerformanceBadgeSource {
        fun current(): String
    }

    /** Per-launch ephemeral policy diagnostic observer; never persisted into instance metadata. */
    fun interface LaunchDiagnosticSink {
        fun onDiagnostic(diagnostic: ExecutionPolicyContract.LaunchDiagnostic)
    }

    /** Verifies whether standalone UML leases (root, RAM budget, loopback ports) are all released. */
    fun interface UmlLeaseVerifier {
        fun areLeasesReleased(instanceId: String, rootVolume: java.nio.file.Path?): Boolean
    }

    /** Reports whether the fallback QEMU path supports the instance's distribution manifest. */
    fun interface QemuFallbackDistroSupport {
        fun supportsDistro(distroId: String): Boolean
    }

    /**
     * Raised when standalone UML fails to launch and atomic fallback to QEMU is refused
     * because at least one mandatory precondition (confirmed exit, released leases, unwritten
     * user disk, or compatible format) is not proven. User disk and metadata are preserved.
     */
    class AtomicFallbackRefusedException(
        val decision: ExecutionPolicyContract.AtomicFallbackDecision,
        cause: Throwable,
    ) : IOException(
        if (decision.recoveryGuidance().isNotBlank()) {
            decision.summary() + "：" + decision.recoveryGuidance()
        } else {
            decision.summary()
        },
        cause,
    )

    /** Fixed terminal states of one coordinated launch attempt. */
    sealed interface LaunchOutcome {
        /** A live session already owns the instance; the UI was pointed at it. */
        object Attached : LaunchOutcome

        /** Another launch holds the admission slot; the UI was told to wait. */
        object Busy : LaunchOutcome

        /** Dispatch finished, watcher armed, success UI posted. */
        data class Launched @JvmOverloads constructor(
            val navigation: LaunchNavigation,
            val hardwareAccelerated: Boolean,
            val degradationReason: String?,
            val capabilityMatrix: FullLinuxContract.CapabilityMatrix? = null,
            val sessionGeneration: String? = null,
        ) : LaunchOutcome

        /** Launch failed; cleanup, metadata and failure UI were handled. */
        data class Failed(val failure: Throwable) : LaunchOutcome
    }

    /** TerminalActivity navigation payload for a successful launch. */
    data class LaunchNavigation(
        val bridgeToken: String,
        val instanceId: String,
        val hostname: String,
        val defaultUser: String,
    )

    fun launch(instance: InstanceLifecycle.Instance): LaunchOutcome {
        // A live session means the VM is already running: launching again would fork a
        // second QEMU that fails to bind the instance's sockets AND unregister the live
        // session in the failure path (observed on-device as "无法输入指令"). Attach instead.
        if (ExecutionSessionRegistry.get(instance.id()) != null) {
            ui.runOnUi {
                ui.resetCreateButtons()
                ui.showAttached(instance)
            }
            return LaunchOutcome.Attached
        }
        orphanReconciler.run()
        val controller = InstanceLifecycle.Controller(store, clock)
        var running = false
        var launchGeneration: String? = null
        var acceleratorCoordinator: DualLaneCoordinator? = null
        var consumedCleanupResult: RuntimeProcessSupervisor.StopResult? = null
        try {
            val availableStrategies = java.util.EnumSet.of(
                FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
                FullLinuxContract.ExecutionStrategy.HARDWARE_VIRTUALIZATION,
            ).apply {
                if (instance.distro().id() == "void" ||
                    OfficialUbuntuCatalog.isUbuntu2604(instance.distro().id(), instance.distro().version())) {
                    clear()
                }
                if (explicitUmlLaunchAllowed.asBoolean && standaloneUmlLaunch != null) {
                    add(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL)
                }
            }
            val preflight = ExecutionPolicyContract.evaluateLaunch(
                instance.executionIdentity(),
                instance.rootVolume(),
                availableStrategies,
                clock.millis(),
            )
            recordDiagnostic(instance.id(), preflight)
            if (preflight.preflightVerdict().isRefused) {
                throw ExecutionPolicyContract.ExecutionPolicyRefusalException(preflight)
            }
            var resolvedUmlRuntimeProfile:
                io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroRuntimeProfile? = null
            if (preflight.resolvedStrategy() == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL) {
                val requestedProfileId = instance.kernelProfile()
                val profile = if (requestedProfileId.isNullOrBlank()) {
                    UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64
                } else {
                    try {
                        UmlKernelPayloadContract.fromProfileId(requestedProfileId)
                    } catch (unknown: IllegalArgumentException) {
                        val profileRefusal = ExecutionPolicyContract.LaunchDiagnostic(
                            instance.executionIdentity(),
                            null,
                            ExecutionPolicyContract.PreflightVerdict(
                                ExecutionPolicyContract.PreflightStatus.REFUSED,
                                ExecutionPolicyContract.PreflightCode.CAPABILITY_INTERSECTION_UNSATISFIED,
                                unknown.message ?: "unknown UML kernel profileId: $requestedProfileId",
                            ),
                            ExecutionPolicyContract.FallbackReason.NONE,
                            null,
                            clock.millis(),
                            "实例配置了当前版本不支持的内核档位（$requestedProfileId），已保留元数据与原盘。",
                        )
                        recordDiagnostic(instance.id(), profileRefusal)
                        throw ExecutionPolicyContract.ExecutionPolicyRefusalException(profileRefusal)
                    }
                }
                val runtimeProfile = UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                    instance.distro().id(),
                    instance.distro().version(),
                    profile,
                )
                if (runtimeProfile.requiresIsolatedQaChannel() && !isolatedQaEnabled.asBoolean) {
                    val channelRefusal = ExecutionPolicyContract.LaunchDiagnostic(
                        instance.executionIdentity(),
                        null,
                        ExecutionPolicyContract.PreflightVerdict(
                            ExecutionPolicyContract.PreflightStatus.REFUSED,
                            ExecutionPolicyContract.PreflightCode.PROMOTION_GATE_LOCKED,
                            "kernel profile ${runtimeProfile.profileDescriptor().profileId()} is restricted to isolated QA builds",
                        ),
                        ExecutionPolicyContract.FallbackReason.NONE,
                        null,
                        clock.millis(),
                        "完整档内核仅允许在隔离 QA 通道运行，已保留实例元数据与原盘。",
                    )
                    recordDiagnostic(instance.id(), channelRefusal)
                    throw ExecutionPolicyContract.ExecutionPolicyRefusalException(channelRefusal)
                }
                resolvedUmlRuntimeProfile = runtimeProfile
            }
            val isolated = UmlDistroCapabilityCatalog.isolatedSeed(instance.distro().id(), instance.distro().version())
            if (isolated != null) {
                DistroResourceRequirements.requireBootRam(isolated.sizeBytes(), instance.hardwareConfig().ramMegabytes())
            } else if (preflight.resolvedStrategy() == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL
                && DistroCatalogRegistry.getInstance().get(instance.distro().id()) == null
            ) {
                require(instance.hardwareConfig().ramMegabytes() >= 512) {
                    "insufficient RAM for uncatalogued distro under USER_MODE_KERNEL: ${instance.hardwareConfig().ramMegabytes()}MB < 512MB"
                }
            } else {
                DistroResourceRequirements.requireBootRam(
                    instance.distro().id(),
                    instance.hardwareConfig().ramMegabytes(),
                )
            }
            launchGeneration = InstanceLaunchGuard.begin(instance.id())
            if (launchGeneration == null) {
                ui.runOnUi {
                    ui.showLaunchBusyStatus()
                    ui.resetCreateButtons()
                }
                return LaunchOutcome.Busy
            }
            val concurrencyPolicy = if (
                isolatedQaEnabled.asBoolean &&
                preflight.resolvedStrategy() == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL
            ) {
                InstanceLifecycle.ConcurrencyPolicy.ISOLATED_MULTI_USER_MODE_KERNEL
            } else {
                InstanceLifecycle.ConcurrencyPolicy.SINGLE_RUNNING_INSTANCE
            }
            InstanceLaunchSequence.beforeLaunch(controller, instance, concurrencyPolicy)
            running = true
            val distroTitle = instance.distro().id().replaceFirstChar { it.uppercase() } + " " + instance.distro().version()
            val badge = if (preflight.resolvedStrategy() == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL) {
                FullLinuxContract.CapabilityMatrix.userModeKernelBaseline().performanceBadge()
            } else {
                performanceBadge.current()
            }
            settings.setLastActiveInstanceId(instance.id())
            foreground.start(instance.id(), distroTitle, badge, settings.batteryPolicy(), launchGeneration)
            val rootfsFileName = resolvedUmlRuntimeProfile
                ?.verdict()
                ?.expectedFileName()
                ?: DistroCatalogRegistry.getInstance().get(instance.distro().id())?.rootfsFileName()
                ?: if (instance.distro().id() == "alpine") UmlKernelAssets.FastProfile.ROOTFS_TAR
                else "${instance.distro().id()}-rootfs.tar.xz"
            val mirrorConfigFile = filesDir.resolve("instances").resolve("${instance.id()}.mirror")
            val firstbootFile = filesDir.resolve("instances").resolve("${instance.id()}.firstboot")
            val mirrorConfigName = DistroMirrorProvisioner.getConfigFileName(
                instance.distro().id(),
                instance.distro().version(),
            )
            val mirrorBytes = if (mirrorConfigFile.exists()) Files.readAllBytes(mirrorConfigFile.toPath()) else null
            val firstbootBytes = if (firstbootFile.exists()) {
                Files.readAllBytes(firstbootFile.toPath())
            } else FirstBootProvisionPipeline.generateScriptForDistro(instance.distro().id())
                .toByteArray(Charsets.UTF_8)

            val parameters = InstanceStrategyLauncher.LaunchParameters(
                instance.id(),
                instance.bridgeToken(),
                rootfsFileName,
                instance.rootVolume().toString(),
                filesDir.resolve("runtime").resolve(instance.id()).absolutePath,
                filesDir.resolve("distro-inputs").absolutePath,
                instance.guestPassword(),
                instance.hardwareConfig(),
                mirrorConfigName,
                mirrorBytes,
                firstbootBytes,
                instance.hostname(),
                instance.defaultUser(),
                instance.hasSudo(),
                null,
                instance.kernelProfile(),
            )
            val strategyLauncher = InstanceStrategyLauncher(
                avfLaunch,
                qemuLaunch,
            ) { failure ->
                AvfDegradationLog(
                    filesDir.resolve("avf-degradations.txt").toPath(),
                ).record(failure)
            }
            // Capture one consent snapshot per launch. A legacy UML companion can
            // still run without probing a protected VM or opening a payload.
            val build = BuildConfig.ACCELERATOR_LANE_ENABLED
            val requested = build && settings.isAcceleratorLaneEnabled()
            val gates = CompileGates(
                uml = build && ((settings as? CompanionSettings)?.isUmlCompileFaceEnabled() ?: requested),
                pvm = requested && BuildConfig.UML_COMPILE_BRIDGE,
            )
            val dispatchResult = dispatchByExecutionPolicy(
                instance,
                preflight,
                gates,
                parameters,
                strategyLauncher,
            ) { consumed -> consumedCleanupResult = consumed }
            acceleratorCoordinator = dispatchResult.coordinator
            if (dispatchResult.coordinator != null) {
                diagnostics.logAcceleratorSnapshot(
                    "backend=${dispatchResult.backend} ${dispatchResult.decisionJson}",
                )
                if (gates.pvm) {
                    val payload = runCatching { payloadManifestSource.read() }.getOrNull()
                    diagnostics.logAcceleratorSnapshot("payload-compiler present=" + (payload?.isPresent == true))
                }
                armRideAlongUmlFace(instance.id(), gates, dispatchResult)
            }
            val outcome = dispatchResult.outcome
            if (outcome.degradationReason != null) {
                recordDiagnostic(
                    instance.id(),
                    preflight.withFallback(
                        outcome.strategy,
                        outcome.fallbackReason(),
                        outcome.degradationDetail,
                    ),
                )
            }
            val session = outcome.session
            val capabilityMatrix = session.capabilityMatrix()
            val sessionGeneration = ExecutionSessionRegistry.generation(instance.id(), session)
                ?: throw IOException("运行会话已变化")
            crashWatchdog?.onRuntimeReady(instance.id())
            Thread {
                try {
                    var stopForegroundOnExit = false
                    val exit = InstanceLaunchSequence.awaitGuestExit(controller, instance.id(), session) {
                        stopForegroundOnExit = true
                    }
                    try {
                        // The guest session is over (or no longer ours): the
                        // accelerator lane must not outlive the launch that
                        // armed it. A WAIT_FAILED keeps both lanes untouched.
                        if (exit.status() != InstanceLaunchSequence.ExitStatus.WAIT_FAILED) {
                            closeAndDisarmAccelerator(acceleratorCoordinator, instance.id())
                        }
                        if (exit.status() == InstanceLaunchSequence.ExitStatus.NORMAL ||
                            (exit.status() == InstanceLaunchSequence.ExitStatus.CRASHED &&
                                exit.stopIntent() != PersistentTerminalSessionPool.StopIntent.NONE)
                        ) {
                            LanSshServer.onExplicitStop(instance.id())
                        }
                        // Arm the watchdog recovery lease BEFORE releasing the VM's foreground
                        // service lease so Android 12+ keeps the FGS + WakeLock continuously active
                        // across crash backoff and restart without hitting FGS background restrictions.
                        if (exit.status() == InstanceLaunchSequence.ExitStatus.CRASHED) {
                            val latestWatchdogEnabled = runCatching {
                                store.load(instance.id()).crashWatchdogEnabled()
                            }.getOrDefault(instance.crashWatchdogEnabled())
                            crashWatchdog?.onSessionExited(
                                instance.id(),
                                exit.stopIntent(),
                                latestWatchdogEnabled,
                                exit.exitCode(),
                                "exitCode=${exit.exitCode()}",
                            )
                        } else if (exit.status() == InstanceLaunchSequence.ExitStatus.NORMAL &&
                            exit.stopIntent() != PersistentTerminalSessionPool.StopIntent.NONE
                        ) {
                            crashWatchdog?.onExplicitStop(instance.id())
                        }
                    } finally {
                        if (stopForegroundOnExit) {
                            foreground.stop(instance.id(), sessionGeneration)
                        }
                    }
                    if (exit.status() != InstanceLaunchSequence.ExitStatus.STALE) ui.runOnUi {
                        if (!InstanceLaunchGuard.isLatest(instance.id(), sessionGeneration)) return@runOnUi
                        ui.showStatus(
                            when (exit.status()) {
                                InstanceLaunchSequence.ExitStatus.NORMAL -> copy.guestExitedStatus()
                                InstanceLaunchSequence.ExitStatus.CRASHED ->
                                    "实例异常退出（退出码 ${exit.exitCode()}），可查看诊断并冷恢复"
                                InstanceLaunchSequence.ExitStatus.STOP_UNCONFIRMED ->
                                    "停止未确认：运行时未在时限内停止，实例仍保留，请检查运行日志"
                                else -> "无法确认虚拟机退出，已保留运行会话，请检查运行状态"
                            }
                        )
                        ui.resetCreateButtons()
                        ui.showInstances()
                    }
                } catch (failure: Exception) {
                    // The watcher only throws after the guest was observed
                    // exiting, so the QEMU runtime is already gone; the
                    // accelerator lane must not survive it unattended.
                    closeAndDisarmAccelerator(acceleratorCoordinator, instance.id())
                    ui.runOnUi {
                        if (!InstanceLaunchGuard.isLatest(instance.id(), sessionGeneration)) return@runOnUi
                        ui.showStatus(copy.detailMessage(failure))
                    }
                }
            }.apply { isDaemon = true }.start()
            val sessionBadge = when (outcome.strategy) {
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL -> capabilityMatrix.performanceBadge()
                FullLinuxContract.ExecutionStrategy.HARDWARE_VIRTUALIZATION -> "AVF 硬件虚拟化"
                FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION -> "QEMU 软件模拟"
            }
            foreground.start(instance.id(), distroTitle, sessionBadge,
                settings.batteryPolicy(), sessionGeneration)
            ui.runOnUi {
                if (!InstanceLaunchGuard.isLatest(instance.id(), sessionGeneration)
                    || ExecutionSessionRegistry.get(instance.id()) !== session) return@runOnUi
                if (outcome.hardwareAccelerated()) {
                    ui.showStatus(copy.launchStartedHardwareStatus())
                } else if (outcome.degradationReason != null) {
                    ui.showStatus(copy.launchDegradedToSoftwareStatus(outcome.degradationReason))
                }
                ui.showLaunchSuccess(launchNavigation(instance))
            }
            return LaunchOutcome.Launched(
                launchNavigation(instance),
                outcome.hardwareAccelerated(),
                outcome.degradationReason,
                capabilityMatrix,
                sessionGeneration,
            )
        } catch (failure: Throwable) {
            val failedGeneration = launchGeneration
            // A failed launch may have left a runtime whose stop was not
            // confirmed; keep RUNNING metadata and the foreground binding in
            // that case instead of pretending the instance crashed.
            closeAndDisarmAccelerator(acceleratorCoordinator, instance.id())
            val cleanupResult = consumedCleanupResult ?: cleanupBridge.takeLastCleanupResult(instance.id())
            try {
                if (failure is io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceBudget.BudgetRefusalException) {
                    InstanceLaunchSequence.afterPrelaunchRefusal(
                        controller, instance.id(), failedGeneration, running
                    ) {
                        foreground.stop(instance.id(), failedGeneration)
                    }
                } else {
                    InstanceLaunchSequence.afterLaunchFailure(
                        controller, instance.id(), failedGeneration, running, cleanupResult
                    ) {
                        foreground.stop(instance.id(), failedGeneration)
                    }
                }
            } catch (_: Exception) {
                // A metadata/observer failure is not evidence of VM death; retain its owner.
            }
            val message = copy.detailMessage(failure)
            ui.runOnUi {
                if (failedGeneration != null && !InstanceLaunchGuard.isLatest(instance.id(), failedGeneration)) return@runOnUi
                ui.surfaceLaunchFailure(message)
                diagnostics.logLaunchFailure(failure.javaClass.simpleName)
                ui.resetCreateButtons()
                ui.showInstances()
            }
            return LaunchOutcome.Failed(failure)
        }
    }

    /** Submit only to actual workers. A protected lane reuses the one
     * existing compile bridge even when the companion UML face is absent. */
    private fun armRideAlongUmlFace(
        instanceId: String,
        gates: CompileGates,
        dispatchResult: AcceleratorLaunchDispatcher.Dispatch,
    ) {
        val assembly = dispatchResult.assemblyResult ?: return
        val owner = assembly.coordinator()
        val uml = if (gates.uml) umlFaceLane.arm(instanceId, true) else null
        val workers = mutableMapOf<FabricWidthDecision.Face, FabricOrchestrator.FaceWorker>()
        if (gates.pvm && dispatchResult.backend == CompileBackend.PVM_PAYLOAD) {
            val compiler = owner.protectedCompiler()
            PvmCompileGate.onAttempt(compiler != null)
            if (compiler != null) workers[FabricWidthDecision.Face.HOST_NATIVE] = compiler
        }
        if (uml == null && workers.isEmpty()) return
        if (uml != null) workers[FabricWidthDecision.Face.UML] = uml.faceWorker()
        val width = uml?.widthSupplier() ?: java.util.function.IntSupplier { 0 }
        val fabric = AcceleratorLaneAssembly.fabricOrchestrator(
            gates.assembly, assembly, dispatchResult.qemuFaceWidth,
            dispatchResult.nativeFaceWidth, width, workers,
        )
        umlFaceLane.bindFabric(instanceId, fabric)
        val widths = FabricOrchestrator.ledgerBackedWidths(
            owner.ledger(), dispatchResult.qemuFaceWidth, dispatchResult.nativeFaceWidth, width,
        ).budgetWidths()
        diagnostics.logAcceleratorSnapshot(
            "fabric orchestrator constructed: " +
                "workers=${workers.keys} " +
                "host-native=${widths[FabricWidthDecision.Face.HOST_NATIVE]}" +
                " uml=${widths[FabricWidthDecision.Face.UML]}" +
                " qemu=${widths[FabricWidthDecision.Face.QEMU_TCG]}" +
                " sum=${widths.values.sum()} ledger-budget=${owner.ledger().budget().cpuCores()}",
        )
    }

    private fun dispatchByExecutionPolicy(
        instance: InstanceLifecycle.Instance,
        preflight: ExecutionPolicyContract.LaunchDiagnostic,
        gates: CompileGates,
        parameters: InstanceStrategyLauncher.LaunchParameters,
        strategyLauncher: InstanceStrategyLauncher,
        onCleanupConsumed: (RuntimeProcessSupervisor.StopResult?) -> Unit,
    ): AcceleratorLaunchDispatcher.Dispatch {
        val strategyDecl = instance.executionIdentity().strategy()
        if (strategyDecl.isAbsent) {
            return dispatchWithAcceleratorGate(gates, instance.id(), parameters) {
                strategyLauncher.launch(parameters, preferAvf.asBoolean)
            }
        }
        return when (strategyDecl.strategy()) {
            FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION ->
                dispatchWithAcceleratorGate(gates, instance.id(), parameters) {
                    strategyLauncher.launch(parameters, false)
                }
            FullLinuxContract.ExecutionStrategy.HARDWARE_VIRTUALIZATION -> {
                val session = avfLaunch.launch(parameters)
                AcceleratorLaunchDispatcher.Dispatch(
                    InstanceStrategyLauncher.Outcome(
                        FullLinuxContract.ExecutionStrategy.HARDWARE_VIRTUALIZATION,
                        session,
                        null,
                        null,
                    ),
                    null,
                    "",
                    CompileBackend.NONE,
                )
            }
            FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL -> {
                val umlLauncher = checkNotNull(standaloneUmlLaunch) {
                    "standalone UML launcher missing after preflight"
                }
                val preLaunchDisk = UmlDiskWriteProbe.captureBeforeLaunch(
                    instance.rootVolume(),
                    instance.provisioningEvidence(),
                )
                try {
                    val session = umlLauncher.launch(parameters)
                    AcceleratorLaunchDispatcher.Dispatch(
                        InstanceStrategyLauncher.Outcome(
                            FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                            session,
                            null,
                            null,
                        ),
                        null,
                        "",
                        CompileBackend.NONE,
                    )
                } catch (umlFailure: Throwable) {
                    if (umlFailure is io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceBudget.BudgetRefusalException ||
                        umlFailure is UmlInstanceLauncher.UmlLaunchAdmissionException ||
                        umlFailure is UmlInstanceLauncher.UmlVolumeRecoveryException ||
                        umlFailure is UmlInstanceLauncher.UmlPayloadVerificationException ||
                        umlFailure is UmlDistroCapabilityCatalog.DistroNotCreatableException ||
                        !umlAtomicFallbackEnabled.asBoolean
                    ) {
                        throw umlFailure
                    }
                    val cleanupResult = cleanupBridge.takeLastCleanupResult(instance.id())
                    onCleanupConsumed(cleanupResult)
                    val oldProcessExitConfirmed =
                        cleanupResult == RuntimeProcessSupervisor.StopResult.CONFIRMED ||
                            cleanupResult == RuntimeProcessSupervisor.StopResult.ALREADY_STOPPED
                    val anotherInstanceActive = try {
                        store.list().any { other ->
                            other.id() != instance.id() && (
                                other.state() == InstanceLifecycle.State.RUNNING ||
                                    other.state() == InstanceLifecycle.State.PROVISIONING ||
                                    ExecutionSessionRegistry.get(other.id()) != null
                                )
                        }
                    } catch (_: Exception) {
                        true
                    }
                    val leasesReleased = !anotherInstanceActive &&
                        umlLeaseVerifier.areLeasesReleased(
                            instance.id(),
                            instance.rootVolume(),
                        )
                    val latestEvidence = try {
                        store.load(instance.id()).provisioningEvidence()
                    } catch (_: Exception) {
                        instance.provisioningEvidence()
                    }
                    val userDiskUnwritten = UmlDiskWriteProbe.isUserDiskUnwritten(
                        preLaunchDisk,
                        instance.rootVolume(),
                        latestEvidence,
                    )
                    val volumeFormatCompatible = UmlDiskWriteProbe.isVolumeFormatCompatibleForQemuFallback(
                        instance.rootVolume(),
                        instance.executionIdentity().volumeFormat(),
                        instance.distro().id() != "void" && !OfficialUbuntuCatalog.isUbuntu2604(
                            instance.distro().id(), instance.distro().version(),
                        ) && qemuFallbackDistroSupport.supportsDistro(instance.distro().id()),
                    )
                    val failureDetail = umlFailure.message?.takeIf { it.isNotBlank() }
                        ?: umlFailure.javaClass.simpleName
                    val decision = ExecutionPolicyContract.evaluateAtomicFallback(
                        ExecutionPolicyContract.AtomicFallbackPreconditions(
                            oldProcessExitConfirmed,
                            leasesReleased,
                            userDiskUnwritten,
                            volumeFormatCompatible,
                            failureDetail,
                        ),
                    )
                    if (!decision.allowed()) {
                        recordDiagnostic(
                            instance.id(),
                            preflight.withRecoveryGuidance(decision.recoveryGuidance()),
                        )
                        throw AtomicFallbackRefusedException(decision, umlFailure)
                    }
                    // Clear the consumed UML cleanup result before launching QEMU so a subsequent
                    // QEMU launch failure reads QEMU's own StopResult (ADR-0020).
                    onCleanupConsumed(null)
                    // Atomic fallback to QEMU: persisted executionIdentity stays untouched,
                    // and the fallback reason is explicitly surfaced in the outcome and diagnostics.
                    val fallbackDispatch = dispatchWithAcceleratorGate(gates, instance.id(), parameters) {
                        strategyLauncher.launch(parameters, false)
                    }
                    val fallbackOutcome = InstanceStrategyLauncher.Outcome(
                        fallbackDispatch.outcome.strategy,
                        fallbackDispatch.outcome.session,
                        ExecutionPolicyContract.FallbackReason.UML_LAUNCH_FAILED_ATOMIC_FALLBACK.name,
                        decision.summary(),
                    )
                    AcceleratorLaunchDispatcher.Dispatch(
                        fallbackOutcome,
                        fallbackDispatch.coordinator,
                        fallbackDispatch.decisionJson,
                        fallbackDispatch.backend,
                        fallbackDispatch.assemblyResult,
                        fallbackDispatch.qemuFaceWidth,
                        fallbackDispatch.nativeFaceWidth,
                    )
                }
            }
            null -> throw IllegalStateException("unexpected null execution strategy")
        }
    }

    private fun dispatchWithAcceleratorGate(
        gates: CompileGates,
        instanceId: String,
        parameters: InstanceStrategyLauncher.LaunchParameters,
        legacyStrategyLaunch: () -> InstanceStrategyLauncher.Outcome,
    ): AcceleratorLaunchDispatcher.Dispatch =
        AcceleratorLaunchDispatcher.dispatch(
            gates.assembly,
            parameters,
            { params -> qemuLaunch.launch(params) },
            AcceleratorLaunchDispatcher.AccelBackends(
                customVm = { customVmBackend.create(instanceId) },
                pvmPayload = { pvmPayloadBackend.create(instanceId) },
            ),
            if (gates.pvm) AcceleratorFactProvider { factsSource.create().read() }
            else AcceleratorFactProvider { AcceleratorFacts.unknown() },
            { ExecutionSessionRegistry.get(instanceId) },
            AcceleratorLaunchDispatcher.GUEST_COMPILER_TRIPLE,
            laneClock,
            laneEventSink,
            legacyStrategyLaunch,
        )

    private fun closeAndDisarmAccelerator(
        coord: DualLaneCoordinator?,
        instanceId: String,
    ) {
        if (coord == null) return
        try {
            umlFaceLane.disarm(instanceId)
        } finally {
            coord.close()
        }
    }

    private fun recordDiagnostic(
        instanceId: String,
        diagnostic: ExecutionPolicyContract.LaunchDiagnostic,
    ) {
        LaunchDiagnosticStore.record(instanceId, diagnostic)
        launchDiagnosticSink.onDiagnostic(diagnostic)
    }

    private fun launchNavigation(instance: InstanceLifecycle.Instance) = LaunchNavigation(
        bridgeToken = instance.bridgeToken(),
        instanceId = instance.id(),
        hostname = instance.hostname(),
        defaultUser = instance.defaultUser(),
    )
}
