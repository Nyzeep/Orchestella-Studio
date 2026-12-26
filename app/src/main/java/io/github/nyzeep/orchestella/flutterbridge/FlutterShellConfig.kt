package io.github.nyzeep.orchestella.flutterbridge

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import io.github.nyzeep.orchestella.BuildConfig
import io.github.nyzeep.orchestella.DesktopEntryPolicy
import io.github.nyzeep.orchestella.SettingsManager

/** The workstation has one launcher. Keep the historical preference key
 * readable for settings imports, but retire stale opt-outs on real launches. */
object FlutterShellConfig {
    const val KEY_FLUTTER_WORKSTATION_ENABLED = "ui_flutter_workstation_enabled"
    const val DEFAULT_ENABLED = true
    const val EXTRA_FORCE_LEGACY_SHELL = "orchestella.force_legacy_shell"
    const val EXTRA_LEGACY_ROUTE = "orchestella.legacy_route"
    const val ACTION_OPEN_FLUTTER_WORKSTATION =
        "io.github.nyzeep.orchestella.action.OPEN_FLUTTER_WORKSTATION"

    private const val EXTRA_ACTION_LAUNCH_INSTANCE_ID = "action_launch_instance_id"
    private const val EXTRA_QA_ENABLE_DESKTOP_ENTRY = "qa_enable_desktop_entry"
    private const val EXTRA_QA_ENABLE_EXPERIMENTAL_ZRLE = "qa_enable_experimental_zrle"
    private const val EXTRA_QA_FORCE_RAW_FALLBACK = "qa_force_raw_fallback"
    private const val EXTRA_QA_OPEN_DESKTOP_INSTANCE_ID = "qa_open_desktop_instance_id"
    private const val EXTRA_QA_LAUNCH_STANDALONE_UML_ALPINE = "qa_launch_standalone_uml_alpine"
    private const val EXTRA_QA_LAUNCH_STANDALONE_UML_DEBIAN = "qa_launch_standalone_uml_debian"

    fun isEnabled(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(KEY_FLUTTER_WORKSTATION_ENABLED, DEFAULT_ENABLED)

    fun isEnabled(context: Context): Boolean = isEnabled(
        context.applicationContext.getSharedPreferences(
            SettingsManager.PREFS_NAME,
            Context.MODE_PRIVATE,
        ),
    )

    fun setEnabled(prefs: SharedPreferences, enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FLUTTER_WORKSTATION_ENABLED, enabled).commit()
    }

    fun setEnabled(context: Context, enabled: Boolean) = setEnabled(
        context.applicationContext.getSharedPreferences(
            SettingsManager.PREFS_NAME,
            Context.MODE_PRIVATE,
        ),
        enabled,
    )

    // Only a named instance or an isolated QA operation needs a native
    // handoff. An absent target always goes to Prism, including old shortcuts.
    internal enum class Kind { INSTANCE, DESKTOP, ALPINE, DEBIAN }
    internal data class Launch(val kind: Kind, val id: String?)

    // Keep only scalar launch state. An anonymous QA provisioning request
    // cannot safely be replayed after process death. Rotation retains its worker.
    internal fun save(request: Launch): Bundle = Bundle().apply {
        val id = request.id ?: return@apply
        if (request.kind == Kind.DESKTOP) putString(EXTRA_QA_OPEN_DESKTOP_INSTANCE_ID, id)
        else putString(EXTRA_ACTION_LAUNCH_INSTANCE_ID, id)
        if (BuildConfig.IS_ISOLATED_QA_BUILD) {
            if (request.kind == Kind.ALPINE) putBoolean(EXTRA_QA_LAUNCH_STANDALONE_UML_ALPINE, true)
            if (request.kind == Kind.DEBIAN) putBoolean(EXTRA_QA_LAUNCH_STANDALONE_UML_DEBIAN, true)
            putBoolean(EXTRA_QA_ENABLE_DESKTOP_ENTRY, DesktopEntryPolicy.isQaDesktopEntryEnabled())
            putBoolean(EXTRA_QA_ENABLE_EXPERIMENTAL_ZRLE, DesktopEntryPolicy.isQaExperimentalZrleEnabled())
            putBoolean(EXTRA_QA_FORCE_RAW_FALLBACK, DesktopEntryPolicy.isQaForceRawFallbackEnabled())
        }
    }

    internal fun restore(saved: Bundle): Launch? = consume(Intent().putExtras(saved))

    internal fun retireOptOut(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(SettingsManager.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.contains(KEY_FLUTTER_WORKSTATION_ENABLED) && prefs.all[KEY_FLUTTER_WORKSTATION_ENABLED] != true) {
            prefs.edit().remove(KEY_FLUTTER_WORKSTATION_ENABLED).apply()
        }
    }

    internal fun fromHistory(intent: Intent?): Boolean =
        intent != null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0

    /** Decode only the documented scalar extras. Never forward caller intents,
     * data, grant flags or a free-form route to the Flutter engine. */
    internal fun consume(intent: Intent?): Launch? {
        if (intent == null || fromHistory(intent)) return null
        return try {
            val id = intent.getStringExtra(EXTRA_ACTION_LAUNCH_INSTANCE_ID)?.takeIf { it.isNotBlank() }
            val direct = id?.let { Launch(Kind.INSTANCE, it) }
            if (!BuildConfig.IS_ISOLATED_QA_BUILD) return direct?.takeIf { id.length <= 64 }

            // W04 also sends policy-only updates when reusing a running VM.
            // Apply explicit false values, preserve omitted switches and let a
            // dedicated action own its ID even if another ID was also supplied.
            if (intent.hasExtra(EXTRA_QA_ENABLE_DESKTOP_ENTRY)) {
                DesktopEntryPolicy.setQaDesktopEntryEnabled(intent.getBooleanExtra(EXTRA_QA_ENABLE_DESKTOP_ENTRY, false))
            }
            if (intent.hasExtra(EXTRA_QA_ENABLE_EXPERIMENTAL_ZRLE)) {
                DesktopEntryPolicy.setQaExperimentalZrleEnabled(
                    intent.getBooleanExtra(EXTRA_QA_ENABLE_EXPERIMENTAL_ZRLE, false),
                )
            }
            if (intent.hasExtra(EXTRA_QA_FORCE_RAW_FALLBACK)) {
                DesktopEntryPolicy.setQaForceRawFallbackEnabled(intent.getBooleanExtra(EXTRA_QA_FORCE_RAW_FALLBACK, false))
            }
            val desktop = intent.getStringExtra(EXTRA_QA_OPEN_DESKTOP_INSTANCE_ID)
            when {
                !desktop.isNullOrBlank() -> Launch(Kind.DESKTOP, desktop).takeIf { desktop.length <= 64 }
                id != null && id.length > 64 -> null
                intent.getBooleanExtra(EXTRA_QA_LAUNCH_STANDALONE_UML_ALPINE, false) -> Launch(Kind.ALPINE, id)
                intent.getBooleanExtra(EXTRA_QA_LAUNCH_STANDALONE_UML_DEBIAN, false) -> Launch(Kind.DEBIAN, id)
                else -> direct
            }
        } catch (_: RuntimeException) {
            null // Malformed parcel from an external launcher.
        }
    }
}
