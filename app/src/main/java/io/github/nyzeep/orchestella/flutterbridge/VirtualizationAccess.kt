package io.github.nyzeep.orchestella.flutterbridge

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import io.flutter.plugin.common.MethodChannel
import io.github.nyzeep.orchestella.AndroidShizukuTransport
import io.github.nyzeep.orchestella.AvfHostFactsProbe
import io.github.nyzeep.orchestella.R
import io.github.nyzeep.orchestella.runtime.capability.AvfAuthorizationWizardModel
import io.github.nyzeep.orchestella.runtime.capability.AvfCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.capability.ShizukuClientController
import io.github.nyzeep.orchestella.runtime.capability.ShizukuClientController.Status
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The Flutter compatibility page owns this observer only while its consent UI is visible. */
internal class VirtualizationAccess(
    private val activity: Activity,
    private val channel: MethodChannel,
    private val scope: CoroutineScope,
) {
    private var epoch = 0
    private var eligible = false
    private var client: ShizukuClientController? = null
    private var deadline: Job? = null
    private var request = -1

    suspend fun read(): Map<String, Any> {
        val current = ++epoch
        val (facts, monitor) = withContext(Dispatchers.IO) {
            val context = activity.applicationContext
            AvfHostFactsProbe.probe(context) to processMonitorCode(Build.VERSION.SDK_INT) {
                Settings.Global.getString(context.contentResolver, "settings_enable_monitor_phantom_procs")
            }
        }
        check(epoch == current)
        val readiness = AvfCapabilityEvaluator.evaluate(facts)
        eligible = readiness.wizardEligible()
        if (!eligible) stop()
        val details = buildString {
            appendLine("Android API ${facts.sdkInt()} · AVF ${if (facts.virtualizationFrameworkFeature()) "已声明" else "未声明"}")
            appendLine("虚拟机模式  ${AvfHostFactsProbe.modeSummary(facts.modeFacts())}")
            appendLine("平台访问  ${AvfHostFactsProbe.platformSummary(facts.platformFacts())}")
            appendLine("MANAGE  ${AvfHostFactsProbe.permissionLabel(facts.manageVirtualMachinePermissionState())}")
            appendLine("CUSTOM  ${AvfHostFactsProbe.permissionLabel(facts.useCustomVirtualMachinePermissionState())}")
            if (readiness.reasons().isNotEmpty()) appendLine(readiness.reasons().joinToString("，"))
            append(activity.getString(R.string.avf_preflight_boundary))
        }
        return mapOf("details" to details, "eligible" to eligible, "processMonitor" to monitor,
            "boundary" to activity.getString(R.string.shizuku_client_boundary))
    }

    fun action(method: String) {
        check(eligible && activity.hasWindowFocus() && !activity.isFinishing && !activity.isDestroyed)
        if (method == "compat.check" && client == null) {
            val observer = ShizukuClientController(AndroidShizukuTransport(activity), ::changed)
            client = observer
            observer.start()
            return
        }
        val active = checkNotNull(client)
        when (method) {
            "compat.check" -> active.refresh()
            "compat.request" -> active.requestPermission()
            "compat.manager" -> {
                val intent = if (active.snapshot().status() == Status.NOT_INSTALLED) {
                    Intent(Intent.ACTION_VIEW, Uri.parse(AndroidShizukuTransport.DOWNLOAD_URL))
                } else {
                    checkNotNull(activity.packageManager.getLaunchIntentForPackage(AndroidShizukuTransport.MANAGER_PACKAGE))
                }
                activity.startActivity(intent)
            }
            "compat.setup" -> activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(AndroidShizukuTransport.SETUP_URL)))
            "compat.copy" -> {
                val commands = AvfAuthorizationWizardModel.adbGrantCommand(activity.packageName)
                checkNotNull(activity.getSystemService(ClipboardManager::class.java))
                    .setPrimaryClip(ClipData.newPlainText("ADB", commands))
            }
        }
    }

    private fun changed(state: ShizukuClientController.Snapshot) {
        val active = client ?: return
        val status = when (state.status()) {
            Status.NOT_INSTALLED -> R.string.shizuku_state_missing
            Status.BINDER_PENDING -> R.string.shizuku_state_pending
            Status.UNAUTHORIZED -> R.string.shizuku_state_unauthorized
            Status.REQUESTING -> R.string.shizuku_state_requesting
            Status.DENIED -> R.string.shizuku_state_denied
            Status.DENIED_REMEMBERED -> R.string.shizuku_state_denied_remembered
            Status.AUTHORIZED -> R.string.shizuku_state_authorized
            Status.DEAD -> R.string.shizuku_state_dead
            Status.UNSUPPORTED -> R.string.shizuku_state_unsupported
            Status.TIMED_OUT -> R.string.shizuku_state_timeout
            Status.ERROR -> R.string.shizuku_state_error
            Status.STOPPED -> R.string.shizuku_state_stopped
        }
        channel.invokeMethod("compat.changed", mapOf(
            "status" to activity.getString(status),
            "requestable" to state.canRequestPermission(),
            "missing" to (state.status() == Status.NOT_INSTALLED),
        ))
        if (request == state.requestCode()) return
        deadline?.cancel()
        request = state.requestCode()
        if (request != -1) deadline = scope.launch {
            delay(30_000)
            active.requestTimedOut(state.requestCode())
        }
    }

    fun stop() {
        epoch++
        eligible = false
        deadline?.cancel()
        request = -1
        val previous = client
        client = null
        previous?.stop()
    }
}

// Android 12 introduced phantom process trimming. The Global override was
// added in 12L. Missing data cannot establish the system property or OEM policy.
internal fun processMonitorCode(sdk: Int, read: () -> String?): String {
    if (sdk < 31) return "PROCESS_MONITOR_UNSUPPORTED"
    if (sdk == 31) return "PROCESS_MONITOR_UNKNOWN"
    val value = try {
        read()
    } catch (_: RuntimeException) {
        null
    }
    return when {
        value.equals("true", ignoreCase = true) -> "PROCESS_MONITOR_ON"
        value.equals("false", ignoreCase = true) -> "PROCESS_MONITOR_OFF"
        else -> "PROCESS_MONITOR_UNKNOWN"
    }
}
