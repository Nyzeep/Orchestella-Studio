package io.github.nyzeep.orchestella.flutterbridge

import android.content.Context
import android.content.SharedPreferences
import io.github.nyzeep.orchestella.SettingsManager

/**
 * Rollbackable shell-selection preference stored in the shared
 * `orchestella_settings` file so Flutter Workstation and legacy Compose
 * `MainActivity` can coexist cleanly during phased migration.
 */
object FlutterShellConfig {
    const val KEY_FLUTTER_WORKSTATION_ENABLED = "ui_flutter_workstation_enabled"
    const val EXTRA_FORCE_LEGACY_SHELL = "orchestella.force_legacy_shell"
    const val EXTRA_LEGACY_ROUTE = "orchestella.legacy_route"
    const val ACTION_OPEN_FLUTTER_WORKSTATION =
        "io.github.nyzeep.orchestella.action.OPEN_FLUTTER_WORKSTATION"

    fun isEnabled(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(KEY_FLUTTER_WORKSTATION_ENABLED, false)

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
}
