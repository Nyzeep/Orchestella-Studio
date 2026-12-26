package io.github.nyzeep.orchestella.flutterbridge

import android.content.Context
import android.content.Intent
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import io.github.nyzeep.orchestella.NotificationPermissionPrompt
import java.util.UUID
import kotlinx.coroutines.launch

/** A terminal can open a new Flutter detail and return to the same session.
 * Never accept an arbitrary route, command, or bearer token from caller extras. */
object WorkstationRoute {
    private const val EXTRA = "orchestella.workspace.ticket"
    private const val CHANNEL = "orchestella/workspace_entry/v1"
    private data class Entry(val ticket: String, val page: String, val id: String?)
    private var pending: Entry? = null

    @JvmStatic @JvmOverloads
    fun advanced(context: Context, id: String? = null): Intent = issue(context, "system", id)
    @JvmStatic fun guestFeatures(context: Context, id: String): Intent = issue(context, "guest_features", id)

    @JvmStatic fun instanceDetail(context: Context, id: String): Intent = issue(context, "instance_detail", id)

    @Synchronized
    private fun issue(context: Context, page: String, id: String?): Intent {
        val ticket = UUID.randomUUID().toString()
        pending = Entry(ticket, page, id)
        return OrchestellaFlutterActivity.createIntent(context).putExtra(EXTRA, ticket)
    }

    @Synchronized
    internal fun take(intent: Intent?): List<String?>? {
        val entry = pending ?: return null
        if (intent?.getStringExtra(EXTRA) != entry.ticket) return null
        pending = null
        if (FlutterShellConfig.fromHistory(intent)) return null
        return listOf(entry.page, entry.id)
    }

    private var homePermissionChecked = false

    internal fun attach(messenger: BinaryMessenger, activity: OrchestellaFlutterActivity): MethodChannel {
        val intent = activity.intent
        val fromTerminal = intent?.hasExtra(EXTRA) == true
        var initial = take(intent)
        return MethodChannel(messenger, CHANNEL).apply {
            setMethodCallHandler { call, result ->
                if (call.method == "initial") {
                    result.success(initial)
                    initial = null
                    // Dart requests this after the first workstation frame. A
                    // terminal detail, installer or shortcut never owns the prompt.
                    if (!fromTerminal && !homePermissionChecked) {
                        activity.lifecycleScope.launch {
                            activity.lifecycle.withResumed {
                                if (!activity.isFinishing && !homePermissionChecked) {
                                    homePermissionChecked = true
                                    NotificationPermissionPrompt.requestIfNeeded(activity)
                                }
                            }
                        }
                    }
                } else result.notImplemented()
            }
        }
    }
}
