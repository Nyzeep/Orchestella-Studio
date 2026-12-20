package io.github.nyzeep.orchestella.flutterbridge

import android.content.Context
import android.content.Intent
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.util.UUID

/** A terminal can open a new Flutter detail and return to the same session.
 * Never accept an arbitrary route, command, or bearer token from caller extras. */
object WorkstationRoute {
    private const val EXTRA = "orchestella.workspace.ticket"
    private const val CHANNEL = "orchestella/workspace_entry/v1"
    private data class Entry(val ticket: String, val page: String, val id: String?)
    private var pending: Entry? = null

    @JvmStatic fun advanced(context: Context): Intent = issue(context, "system", null)
    @JvmStatic fun guestFeatures(context: Context, id: String): Intent = issue(context, "guest_features", id)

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
        return listOf(entry.page, entry.id)
    }

    internal fun attach(messenger: BinaryMessenger, intent: Intent?): MethodChannel {
        var initial = take(intent)
        return MethodChannel(messenger, CHANNEL).apply {
            setMethodCallHandler { call, result ->
                if (call.method == "initial") {
                    result.success(initial)
                    initial = null
                } else result.notImplemented()
            }
        }
    }
}
