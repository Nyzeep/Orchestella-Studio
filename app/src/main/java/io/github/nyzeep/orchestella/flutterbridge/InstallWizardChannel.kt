package io.github.nyzeep.orchestella.flutterbridge

import android.app.Activity
import android.os.Handler
import android.os.Looper
import io.flutter.plugin.common.BasicMessageChannel
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.github.nyzeep.orchestella.SettingsManager
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.ui.screens.wizard.CreationPhase
import io.github.nyzeep.orchestella.ui.screens.wizard.HardwareBadge
import io.github.nyzeep.orchestella.ui.screens.wizard.NetworkTestResult
import io.github.nyzeep.orchestella.ui.screens.wizard.WizardController.AuthDialog
import io.github.nyzeep.orchestella.ui.screens.wizard.WizardDecisionFlow
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The isolated wizard sends only measured phases. It cannot settle a
 * deployment or supply arbitrary provider text to the parent engine. */
internal data class InstallProgress(val request: String, val phase: String, val percent: Int?) {
    companion object {
        val changes = MutableSharedFlow<InstallProgress>(extraBufferCapacity = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST)

        fun from(request: String?, snapshot: Map<String, Any?>): InstallProgress? {
            if (request.isNullOrBlank()) return null
            val phase = snapshot["phase"] as? String ?: return null
            if (phase !in setOf("CheckingInput", "Fetching", "Provisioning", "Finalizing", "Stopping", "Failed", "KeptRunning")) {
                return null
            }
            val percent = (snapshot["progress"] as? Int)?.takeIf { it in 0..100 }
            return InstallProgress(request, phase, percent)
        }
    }
}

/** This engine has no workspace command API. Authorization and SAF remain user-initiated. */
internal class InstallWizardChannel(
    private val activity: Activity,
    messenger: BinaryMessenger,
    private val session: NativeInstallActivity.Session,
    private val pickArchive: (String) -> Unit,
    private val leave: (Boolean) -> Unit,
) {
    private val controller = session.controller
    private val channel = MethodChannel(messenger, "orchestella/install/v1")
    private val theme = BasicMessageChannel(messenger, "orchestella/install/theme/v1", OrchestellaHostApi.codec)
    private val compatibility = MethodChannel(messenger, "orchestella/secondary_pages/v1")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val access = VirtualizationAccess(activity, compatibility, scope)
    private val main = Handler(Looper.getMainLooper())
    private var revision = 0L
    private var connected = false
    private var queued = false
    private val publish = Runnable {
        queued = false
        if (connected && !activity.isFinishing) channel.invokeMethod("changed", snapshot())
    }

    init {
        theme.setMessageHandler { _, reply ->
            scope.launch {
                val appearance = withContext(Dispatchers.IO) {
                    runCatching {
                        val host = AndroidWorkspaceHostPort(
                            activity, InstanceLifecycle.FileStore(activity.filesDir.toPath().resolve("instances")),
                            onStartRequested = { HostActionOutcome(false) },
                            onStopRequested = { _, _ -> HostActionOutcome(false) },
                        )
                        val capabilities = host.readCapabilities()
                        val tokens = FlutterWorkspaceController(host, SettingsManager(activity), ThemeStore(activity))
                            .buildThemeTokens(capabilities)
                        listOf(tokens, capabilities)
                    }.getOrNull()
                }
                reply.reply(appearance)
            }
        }
        controller.onProjectionChanged = ::refresh
        channel.setMethodCallHandler { call, reply ->
            try {
                check(!activity.isFinishing && !activity.isDestroyed)
                if (call.method == "read") {
                    connected = true
                } else if (!dispatch(call)) {
                    reply.notImplemented()
                    return@setMethodCallHandler
                }
                // Return the resulting state atomically to the caller. A preflight update or
                // progress callback arriving later publishes through onProjectionChanged.
                main.removeCallbacks(publish)
                queued = false
                reply.success(snapshot())
            } catch (_: Exception) {
                reply.error("INSTALL_UNAVAILABLE", "未能完成操作，请核对当前配置。", null)
            }
        }
        compatibility.setMethodCallHandler { call, reply ->
            scope.launch {
                try {
                    if (call.method == "compat.close") {
                        stopAuthorization()
                        reply.success(null)
                    } else {
                        check(session.showClient && controller.authDialog.value == AuthDialog.ShizukuSteps)
                        when (call.method) {
                            "compat.read" -> reply.success(access.read())
                            "compat.check", "compat.request", "compat.manager", "compat.setup", "compat.copy" -> {
                                access.action(call.method)
                                reply.success(null)
                            }
                            else -> reply.notImplemented()
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    reply.error("UNAVAILABLE", "无法读取授权状态，请重新检查连接。", null)
                }
            }
        }
    }

    private fun snapshot() = controller.installationSnapshot(activity).also { data ->
        InstallProgress.from(activity.intent.getStringExtra(NativeInstallActivity.REQUEST), data)
            ?.let(InstallProgress.changes::tryEmit)
    } + mapOf(
        "revision" to ++revision,
        "client" to session.showClient,
        "picker" to session.picker,
        "focus" to session.editor,
        "draft" to controller.consumeDraftNotice(),
    )

    fun refresh() {
        if (connected && !queued) {
            queued = true
            main.post(publish)
        }
    }

    private fun dispatch(call: MethodCall): Boolean {
        val state = controller.state.value
        val step = WizardDecisionFlow.steps.indexOf(state.step)
        val value = call.argument<Any>("value")
        // An old Next tap can never advance a second page, nor can an old Exit
        // confirmation dismiss an active submission or a pending system picker.
        if (call.argument<Int>("step") != step || session.picker != null) return true
        if (state.isCreating) {
            when {
                call.method == "stop" && state.creation.phase.canCancel -> controller.cancelPreparation()
                call.method == "leave" && state.creation.phase in setOf(CreationPhase.KeptRunning, CreationPhase.Ready) -> {
                    controller.leaveUnknown()
                    leave(true)
                }
            }
            return true
        }
        val auth = controller.authDialog.value
        if (auth != AuthDialog.None) {
            when (call.method) {
                "dismiss" -> {
                    stopAuthorization()
                    if (session.showClient) session.showClient = false else controller.dismissAuthDialog()
                }
                "client" -> if (auth == AuthDialog.ShizukuSteps) controller.authUseShizukuClient()
                "adb" -> if (auth == AuthDialog.ShizukuSteps) controller.authChooseAdbFallback()
                "guide" -> if (auth is AuthDialog.AdbSteps) controller.authBackToShizuku()
                "copy" -> if (auth is AuthDialog.AdbSteps) controller.authCopyCommand()
                "recheck" -> if (auth is AuthDialog.AdbSteps || auth == AuthDialog.ShizukuSteps) {
                    stopAuthorization()
                    session.showClient = false
                    controller.authDone()
                }
            }
            return true
        }
        val storage = state.storage
        val hw = state.hardware
        val startup = state.startup
        when (call.method) {
            "exit" -> leave(false)
            "voidAgent" -> if (step == 0 && state.voidAgentRequired) pickArchive("voidAgent")
            "back" -> if (state.canGoBack) controller.goBack()
            "return" -> if (value is Int && value in 0 until step) controller.goBackTo(WizardDecisionFlow.steps[value])
            "next" -> if (step < WizardDecisionFlow.steps.lastIndex) controller.goNext()
            "distro" -> if (step == 0 && value is String && storage.distroOptions.any { it.id == value }) {
                controller.selectDistro(value)
            }
            "strategy" -> hw.executionStrategy?.takeIf { it.shouldShowCard }?.selectableStrategies
                ?.firstOrNull { it.name == value }?.let(controller::selectExecutionStrategy)
            "cpu" -> if (step == 1 && value is Int && value in 1..hw.cpuMax) controller.onCpuCoresChange(value)
            "ram" -> if (step == 1 && hw.ramEnabled && value is Int && value in hw.ramMinMb..hw.ramMaxMb) {
                controller.onRamMbChange(value)
            }
            "recoverRam" -> if (step == 1) controller.recoverRam()
            "gpu" -> if (step == 1) controller.onUmlGpuAccelerationChange(value as Boolean)
            "expand" -> if (step == 1) controller.toggleAvfDetails()
            "authorize" -> if (step == 1 && hw.needsAuthEntry) controller.openAvfAuthorization()
            "preset" -> if (step == 2 && value is Int && value in 2..64 &&
                (value in storage.presets || value == storage.minimumDiskGb || value == storage.recoveryDiskGb)) {
                controller.selectDiskPreset(value)
            }
            "disk" -> if (step == 2) controller.onCustomDiskInput(value as String)
            "checkDisk" -> if (step == 2) controller.revalidateStorage()
            "mirror" -> if (step == 2) controller.selectMirror(value as Int)
            "network", "speed" -> if (step == 2 && state.network.testResult != NetworkTestResult.Testing) {
                if (call.method == "speed") controller.runMirrorSpeedTest() else controller.testNetworkConnectivity()
            }
            "focus" -> session.editor = (value as? String)?.takeIf { it in setOf("disk", "user", "host") }
            "user", "host" -> if (step == 3) {
                controller.clearIdentityError()
                if (call.method == "user") controller.onIdentityChange(value as String, startup.hostname)
                else controller.onIdentityChange(startup.username, value as String)
            }
            "sudo" -> if (step == 3) controller.onSudoChange(value as Boolean)
            "upgrade" -> if (step == 3) controller.onAutoUpdateChange(value as Boolean)
            "desktop", "podman", "editor" -> if (step == 3) {
                fun update(field: String, enabled: Boolean, old: Boolean) =
                    if (call.method == field && enabled) value as Boolean else old
                controller.onOptionalProfileChange(
                    update("desktop", startup.desktopEnabled, startup.desktopSelected),
                    update("podman", startup.podmanEnabled, startup.podmanSelected),
                    update("editor", startup.editorEnabled, startup.editorSelected),
                )
            }
            "create", "archive" -> if (step == 3) {
                when {
                    hw.badge is HardwareBadge.Error -> controller.jumpToHardwareStep()
                    !state.canProceed -> Unit
                    call.method == "archive" -> pickArchive("archive")
                    else -> controller.startCreation()
                }
            }
            else -> return false
        }
        return true
    }

    fun stopAuthorization() = access.stop()

    fun detach() {
        connected = false
        controller.onProjectionChanged = null
        main.removeCallbacks(publish)
        channel.setMethodCallHandler(null)
        compatibility.setMethodCallHandler(null)
        theme.setMessageHandler(null)
        access.stop()
        scope.cancel()
    }
}
