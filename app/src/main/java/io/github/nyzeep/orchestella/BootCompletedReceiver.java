package io.github.nyzeep.orchestella;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/**
 * Handles device boot completion (ADR-0011 §4, US-35, AC-3).
 *
 * <p>Strictly disabled by default. When enabled by the user, delegates to
 * {@link OrchestellaForegroundService#startForBootAutoStart(Context)} and handles
 * Android 12+ {@code ForegroundServiceStartNotAllowedException} gracefully.
 */
public class BootCompletedReceiver extends BroadcastReceiver {
    private static final String TAG = "OrchestellaBootReceiver";
    public static final String ACTION_BOOT_COMPLETED = Intent.ACTION_BOOT_COMPLETED;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        if (!ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            return;
        }

        SettingsManager settings = new SettingsManager(context);
        if (!settings.isBootAutoStartEnabled()) {
            return; // strictly disabled by default; 0 background consumption
        }

        try {
            OrchestellaForegroundService.startForBootAutoStart(context);
        } catch (IllegalStateException restricted) {
            String kind = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    && restricted.getClass().getSimpleName().contains("ForegroundServiceStartNotAllowed"))
                    ? "fgs_start_not_allowed"
                    : "illegal_state";
            BootAutoStartCoordinator.recordDiagnostic("boot start blocked: " + kind);
            Log.w(TAG, "boot-auto-start-blocked reason=" + kind);
        } catch (SecurityException denied) {
            BootAutoStartCoordinator.recordDiagnostic("boot start blocked: security_exception");
            Log.w(TAG, "boot-auto-start-blocked reason=security_exception");
        } catch (RuntimeException failure) {
            BootAutoStartCoordinator.recordDiagnostic(
                    "boot start failed: " + failure.getClass().getSimpleName());
            Log.w(TAG, "boot-auto-start-failed type=" + failure.getClass().getSimpleName());
        }
    }
}
