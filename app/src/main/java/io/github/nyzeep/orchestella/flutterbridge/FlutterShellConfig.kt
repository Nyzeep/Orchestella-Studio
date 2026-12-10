package io.github.nyzeep.orchestella.flutterbridge

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import io.github.nyzeep.orchestella.SettingsManager

/**
 * Rollbackable shell-selection preference stored in the shared
 * `orchestella_settings` file so Flutter Workstation and legacy Compose
 * `MainActivity` can coexist cleanly during phased migration.
 *
 * On branch `ui/flutter-migration` (Phase 3+), Flutter is the default entry
 * when [KEY_FLUTTER_WORKSTATION_ENABLED] has not been explicitly turned off;
 * Robolectric unit tests instantiating `MainActivity` directly stay on the
 * legacy Compose shell unless they opt in explicitly.
 */
object FlutterShellConfig {
    const val KEY_FLUTTER_WORKSTATION_ENABLED = "ui_flutter_workstation_enabled"
    const val DEFAULT_ENABLED = true
    const val EXTRA_FORCE_LEGACY_SHELL = "orchestella.force_legacy_shell"
    const val EXTRA_LEGACY_ROUTE = "orchestella.legacy_route"
    const val ACTION_OPEN_FLUTTER_WORKSTATION =
        "io.github.nyzeep.orchestella.action.OPEN_FLUTTER_WORKSTATION"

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

    fun shouldRedirectFromMainActivity(
        prefs: SharedPreferences,
        forceLegacy: Boolean,
        hasLegacyRoute: Boolean,
        isRobolectric: Boolean,
    ): Boolean {
        if (forceLegacy || hasLegacyRoute) return false
        if (isRobolectric && !prefs.contains(KEY_FLUTTER_WORKSTATION_ENABLED)) {
            return false
        }
        return isEnabled(prefs)
    }

    fun shouldRedirectFromMainActivity(context: Context, intent: Intent?): Boolean {
        val forceLegacy = intent?.getBooleanExtra(EXTRA_FORCE_LEGACY_SHELL, false) == true
        val hasLegacyRoute = !intent?.getStringExtra(EXTRA_LEGACY_ROUTE).isNullOrBlank()
        val prefs = context.applicationContext.getSharedPreferences(
            SettingsManager.PREFS_NAME,
            Context.MODE_PRIVATE,
        )
        return shouldRedirectFromMainActivity(
            prefs = prefs,
            forceLegacy = forceLegacy,
            hasLegacyRoute = hasLegacyRoute,
            isRobolectric = isRobolectricRuntime(),
        )
    }
}
