package io.github.nyzeep.orchestella;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import java.util.Objects;

/**
 * Checks Android battery optimization (Doze) exemption status and builds
 * user-triggered system settings intents without requesting
 * {@code REQUEST_IGNORE_BATTERY_OPTIMIZATIONS} in the manifest.
 */
public final class BatteryOptimizationHelper {
    private BatteryOptimizationHelper() {}

    public static boolean isIgnoringBatteryOptimizations(Context context) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return false;
        }
        Context appContext = context.getApplicationContext();
        String packageName = appContext.getPackageName();
        if (packageName == null || packageName.trim().isEmpty()) {
            return false;
        }
        try {
            PowerManager pm = (PowerManager) appContext.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(packageName);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    public static Intent buildExemptionSettingsIntent(Context context) {
        Objects.requireNonNull(context, "context");
        Context appContext = context.getApplicationContext();
        String packageName = appContext.getPackageName();

        Intent batteryListIntent = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
        batteryListIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

        PackageManager pm = appContext.getPackageManager();
        if (pm != null && batteryListIntent.resolveActivity(pm) != null) {
            return batteryListIntent;
        }

        Intent appDetailsIntent = new Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName != null ? packageName : "", null));
        appDetailsIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return appDetailsIntent;
    }
}
