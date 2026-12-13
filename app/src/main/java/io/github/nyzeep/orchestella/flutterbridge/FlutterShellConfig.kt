package io.github.nyzeep.orchestella.flutterbridge

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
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

    fun isRobolectricRuntime(): Boolean =
        "robolectric".equals(Build.FINGERPRINT, ignoreCase = true)

    fun hasDirectLaunchExtra(intent: Intent?): Boolean =
        directLaunchInstanceId(intent) != null || hasQaAction(intent)

    fun directLaunchInstanceId(intent: Intent?): String? =
        intent?.getStringExtra(EXTRA_ACTION_LAUNCH_INSTANCE_ID)?.takeIf { it.isNotBlank() }

    // These QA routes have their own handlers ahead of the instance launch. An
    // incidental instance ID (e.g. the standalone UML fixture's requested ID)
    // does not turn one of them into an instance launch trampoline.
    internal fun hasSpecializedQaRoute(intent: Intent?): Boolean =
        intent != null && (
            !intent.getStringExtra(EXTRA_QA_OPEN_DESKTOP_INSTANCE_ID).isNullOrBlank() ||
                intent.getBooleanExtra(EXTRA_QA_LAUNCH_STANDALONE_UML_ALPINE, false) ||
                intent.getBooleanExtra(EXTRA_QA_LAUNCH_STANDALONE_UML_DEBIAN, false)
            )

    fun hasQaAction(intent: Intent?): Boolean {
        if (intent == null) return false
        if (intent.hasExtra(EXTRA_QA_ENABLE_DESKTOP_ENTRY)) return true
        if (intent.hasExtra(EXTRA_QA_ENABLE_EXPERIMENTAL_ZRLE)) return true
        if (intent.hasExtra(EXTRA_QA_FORCE_RAW_FALLBACK)) return true
        return hasSpecializedQaRoute(intent)
    }

    @JvmOverloads
    fun shouldRedirectFromMainActivity(
        prefs: SharedPreferences,
        forceLegacy: Boolean,
        hasLegacyRoute: Boolean,
        isRobolectric: Boolean,
        hasDirectLaunchExtra: Boolean = false,
    ): Boolean {
        if (hasDirectLaunchExtra) return false
        // A previous build persisted false on a tap of the toolbar wrench.
        // Never let a stale route or preference strand a user in that shell.
        if (!isRobolectric) return true
        if (forceLegacy || hasLegacyRoute) return false
        if (isRobolectric && !prefs.contains(KEY_FLUTTER_WORKSTATION_ENABLED)) {
            return false
        }
        return isEnabled(prefs)
    }

    fun shouldRedirectFromMainActivity(context: Context, intent: Intent?): Boolean {
        val forceLegacy = intent?.getBooleanExtra(EXTRA_FORCE_LEGACY_SHELL, false) == true
        val hasLegacyRoute = !intent?.getStringExtra(EXTRA_LEGACY_ROUTE).isNullOrBlank()
        val hasDirectLaunch = hasDirectLaunchExtra(intent)
        val prefs = context.applicationContext.getSharedPreferences(
            SettingsManager.PREFS_NAME,
            Context.MODE_PRIVATE,
        )
        if (!isRobolectricRuntime() && !isEnabled(prefs)) {
            prefs.edit().remove(KEY_FLUTTER_WORKSTATION_ENABLED).apply()
        }
        return shouldRedirectFromMainActivity(
            prefs = prefs,
            forceLegacy = forceLegacy,
            hasLegacyRoute = hasLegacyRoute,
            isRobolectric = isRobolectricRuntime(),
            hasDirectLaunchExtra = hasDirectLaunch,
        )
    }
}
