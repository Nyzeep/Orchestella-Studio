package io.github.nyzeep.orchestella;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.Objects;

/**
 * Manages user preferences and system settings (ADR-0011, ADR-0015, AC-3).
 *
 * <p>Settings include:
 * <ul>
 *   <li>Boot auto-start: disabled by default (ADR-0011 §4, US-35)</li>
 *   <li>GitHub update check: enabled by default, fully disableable with 0 telemetry (ADR-0015 §1, US-36)</li>
 *   <li>Battery policy: Balanced (default) vs Performance (ADR-0011 §5, US-25)</li>
 *   <li>Last active instance ID: used for cold restore and auto-start</li>
 * </ul>
 */
public final class SettingsManager {
    public static final String PREFS_NAME = "orchestella_settings";
    public static final String LEGACY_PREFS_NAME = "droidlayer_settings";

    public static final String KEY_BOOT_AUTO_START = "boot_auto_start";
    public static final String KEY_UPDATE_CHECK = "update_check_enabled";
    public static final String KEY_BATTERY_POLICY = "battery_policy";
    public static final String KEY_LAST_ACTIVE_INSTANCE_ID = "last_active_instance_id";
    private static final String KEY_SELECTION_MIGRATED = "last_active_instance_migrated";
    public static final String KEY_ONBOARDING_COMPLETED = "onboarding_completed";
    public static final String KEY_TERMINAL_CURSOR_BLINK = "terminal_cursor_blink";
    /** W2-02：终端页屏幕常亮开关；默认关闭，避免长任务期间熄屏可被用户显式打开。 */
    public static final String KEY_TERMINAL_KEEP_SCREEN_ON = "terminal_keep_screen_on";
    /** 终端 Canvas 渲染器偏好，关闭时使用经典文本视图。 */
    public static final String KEY_TERMINAL_CANVAS_RENDERER = "terminal_canvas_renderer";
    public static final String KEY_TERMINAL_BELL_HAPTIC = "terminal_bell_haptic";
    public static final String KEY_TERMINAL_BELL_FLASH = "terminal_bell_flash";
    // The previous full-settings form wrote the build default on unrelated edits.
    // Neither its absence nor a historical true is evidence of consent for pVM.
    public static final String KEY_ACCELERATOR_LANE = "accelerator_lane_enabled";
    public static final String KEY_PVM_COMPILE_OPT_IN = "pvm_compile_opt_in";
    /** Opt-in launch stage diagnostics (ticket 27); strictly off by default. */
    public static final String KEY_STAGE_TRACE_DIAGNOSTICS = "stage_trace_diagnostics_enabled";
    /** W04-04: Bidirectional Android <-> Linux desktop clipboard sync; enabled by default. */
    public static final String KEY_DESKTOP_CLIPBOARD_SYNC = "desktop_clipboard_sync";
    /** W04-10: UML dirty-rect lock-free SHM display transport; falls back to 60 FPS ZRLE when disabled. */
    public static final String KEY_UML_DISPLAY_SHM_ENABLED = "uml_display_shm_enabled";
    public static final String KEY_UML_MAX_CONNECTIONS = "network_uml_max_connections";
    public static final String KEY_UML_TCP_IDLE_TIMEOUT_MS = "network_uml_tcp_idle_timeout_ms";
    public static final String KEY_LAN_SSH_MAX_CLIENTS = "network_lan_ssh_max_clients";
    public static final String KEY_LAN_SSH_IDLE_TIMEOUT_MS = "network_lan_ssh_idle_timeout_ms";

    private final SharedPreferences preferences;

    public SettingsManager(SharedPreferences preferences) {
        this.preferences = Objects.requireNonNull(preferences, "preferences");
    }

    public SettingsManager(Context context) {
        this(resolveWithMigration(context));
    }

    private static SharedPreferences resolveWithMigration(Context context) {
        Context appContext = context.getApplicationContext();
        SharedPreferences current = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        SharedPreferences legacy = appContext.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE);
        migrateFromLegacy(legacy, current);
        return current;
    }

    public static synchronized void migrateFromLegacy(SharedPreferences legacyPrefs, SharedPreferences currentPrefs) {
        if (legacyPrefs == null || currentPrefs == null) {
            return;
        }
        java.util.Map<String, ?> legacyMap = legacyPrefs.getAll();
        if (legacyMap == null || legacyMap.isEmpty()) {
            return;
        }
        SharedPreferences.Editor editor = currentPrefs.edit();
        boolean changed = false;
        for (java.util.Map.Entry<String, ?> entry : legacyMap.entrySet()) {
            String key = entry.getKey();
            // A later deletion must not make the legacy selection eligible again.
            if (KEY_SELECTION_MIGRATED.equals(key)) continue;
            if (KEY_LAST_ACTIVE_INSTANCE_ID.equals(key)) {
                if (currentPrefs.contains(KEY_SELECTION_MIGRATED)) continue;
                editor.putBoolean(KEY_SELECTION_MIGRATED, true);
                changed = true;
            }
            if (!KEY_PVM_COMPILE_OPT_IN.equals(key) && !currentPrefs.contains(key)) {
                Object value = entry.getValue();
                if (value instanceof Boolean) {
                    editor.putBoolean(key, (Boolean) value);
                    changed = true;
                } else if (value instanceof String) {
                    editor.putString(key, (String) value);
                    changed = true;
                } else if (value instanceof Integer) {
                    editor.putInt(key, (Integer) value);
                    changed = true;
                } else if (value instanceof Long) {
                    editor.putLong(key, (Long) value);
                    changed = true;
                } else if (value instanceof Float) {
                    editor.putFloat(key, (Float) value);
                    changed = true;
                }
            }
        }
        if (changed) {
            editor.apply();
        }
    }

    /** Boot auto-start setting: strictly false by default per ADR-0011. */
    public boolean isBootAutoStartEnabled() {
        return preferences.getBoolean(KEY_BOOT_AUTO_START, false);
    }

    public void setBootAutoStartEnabled(boolean enabled) {
        preferences.edit().putBoolean(KEY_BOOT_AUTO_START, enabled).apply();
    }

    /** GitHub update check setting: true by default, disableable per ADR-0015. */
    public boolean isUpdateCheckEnabled() {
        return preferences.getBoolean(KEY_UPDATE_CHECK, true);
    }

    public void setUpdateCheckEnabled(boolean enabled) {
        preferences.edit().putBoolean(KEY_UPDATE_CHECK, enabled).apply();
    }

    /** Battery policy setting: default BALANCED per ADR-0011. */
    public BatteryPolicy getBatteryPolicy() {
        String name = preferences.getString(KEY_BATTERY_POLICY, BatteryPolicy.BALANCED.name());
        try {
            return BatteryPolicy.valueOf(name);
        } catch (IllegalArgumentException ex) {
            return BatteryPolicy.BALANCED;
        }
    }

    public void setBatteryPolicy(BatteryPolicy policy) {
        Objects.requireNonNull(policy, "policy");
        preferences.edit().putString(KEY_BATTERY_POLICY, policy.name()).apply();
    }

    /** Tracks the last active instance ID for auto-start or cold restore. */
    public String getLastActiveInstanceId() {
        return preferences.getString(KEY_LAST_ACTIVE_INSTANCE_ID, null);
    }

    public void setLastActiveInstanceId(String instanceId) {
        synchronized (SettingsManager.class) {
            if (instanceId == null) {
                preferences.edit().remove(KEY_LAST_ACTIVE_INSTANCE_ID).apply();
            } else {
                preferences.edit().putString(KEY_LAST_ACTIVE_INSTANCE_ID, instanceId).apply();
            }
        }
    }

    /** A list or deletion result can arrive after another Activity selected a guest. */
    public boolean replaceLastActiveInstanceIfUnchanged(String expected, String replacement) {
        synchronized (SettingsManager.class) {
            if (!Objects.equals(expected, getLastActiveInstanceId())) return false;
            setLastActiveInstanceId(replacement);
            return true;
        }
    }

    /** Explicit pVM request, never a claim about platform or runtime readiness. */
    public boolean isAcceleratorLaneEnabled() {
        return Boolean.TRUE.equals(preferences.getAll().get(KEY_PVM_COMPILE_OPT_IN));
    }

    public void setAcceleratorLaneEnabled(boolean enabled) {
        preferences.edit().putBoolean(KEY_PVM_COMPILE_OPT_IN, enabled).apply();
    }

    /** Preserve the previous ride-along UML preference independently of pVM. */
    public boolean isUmlCompileFaceEnabled() {
        return preferences.getBoolean(KEY_ACCELERATOR_LANE, BuildConfig.ACCELERATOR_LANE_ENABLED);
    }

    /** Affects the terminal renderer; defaults to the existing blinking behavior. */
    public boolean isTerminalCursorBlinkEnabled() {
        return preferences.getBoolean(KEY_TERMINAL_CURSOR_BLINK, true);
    }

    public void setTerminalCursorBlinkEnabled(boolean enabled) {
        preferences.edit().putBoolean(KEY_TERMINAL_CURSOR_BLINK, enabled).apply();
    }

    /** 终端页屏幕常亮：长任务运行期间防止熄屏，默认关闭（W2-02）。 */
    public boolean isTerminalKeepScreenOn() {
        return preferences.getBoolean(KEY_TERMINAL_KEEP_SCREEN_ON, false);
    }

    public void setTerminalKeepScreenOn(boolean enabled) {
        preferences.edit().putBoolean(KEY_TERMINAL_KEEP_SCREEN_ON, enabled).apply();
    }

    /** 终端默认使用 Canvas，已显式关闭的用户继续使用经典文本视图。 */
    public boolean isTerminalCanvasRendererEnabled() {
        return preferences.getBoolean(KEY_TERMINAL_CANVAS_RENDERER, true);
    }

    public void setTerminalCanvasRendererEnabled(boolean enabled) {
        preferences.edit().putBoolean(KEY_TERMINAL_CANVAS_RENDERER, enabled).apply();
    }

    public boolean isTerminalBellHapticEnabled() {
        return preferences.getBoolean(KEY_TERMINAL_BELL_HAPTIC, true);
    }

    public void setTerminalBellHapticEnabled(boolean enabled) {
        preferences.edit().putBoolean(KEY_TERMINAL_BELL_HAPTIC, enabled).apply();
    }

    public boolean isTerminalBellFlashEnabled() {
        return preferences.getBoolean(KEY_TERMINAL_BELL_FLASH, true);
    }

    public void setTerminalBellFlashEnabled(boolean enabled) {
        preferences.edit().putBoolean(KEY_TERMINAL_BELL_FLASH, enabled).apply();
    }

    /**
     * Launch stage diagnostics (ticket 27): strictly off by default so normal
     * launches create no trace file, queue or thread. When enabled, one
     * bounded versioned JSONL trace is written per launch attempt into the
     * app's private {@code stage-traces} directory.
     */
    public boolean isStageTraceDiagnosticsEnabled() {
        return preferences.getBoolean(KEY_STAGE_TRACE_DIAGNOSTICS, false);
    }

    public void setStageTraceDiagnosticsEnabled(boolean enabled) {
        preferences.edit().putBoolean(KEY_STAGE_TRACE_DIAGNOSTICS, enabled).apply();
    }

    /** Bidirectional Android <-> Linux graphical desktop clipboard sync (default enabled). */
    public boolean isDesktopClipboardSyncEnabled() {
        return preferences.getBoolean(KEY_DESKTOP_CLIPBOARD_SYNC, true);
    }

    public void setDesktopClipboardSyncEnabled(boolean enabled) {
        preferences.edit().putBoolean(KEY_DESKTOP_CLIPBOARD_SYNC, enabled).apply();
    }

    /** W04-10: UML shared-memory dirty-rect display channel (false switches to 60 FPS ZRLE fallback). */
    public boolean isUmlDisplayShmEnabled() {
        return preferences.getBoolean(KEY_UML_DISPLAY_SHM_ENABLED, true);
    }

    public void setUmlDisplayShmEnabled(boolean enabled) {
        preferences.edit().putBoolean(KEY_UML_DISPLAY_SHM_ENABLED, enabled).apply();
    }

    public NetworkLimitPolicy getNetworkLimitPolicy() {
        int umlMax = preferences.getInt(
                KEY_UML_MAX_CONNECTIONS, NetworkLimitPolicy.DEFAULT_UML_MAX_CONNECTIONS);
        int umlIdle = preferences.getInt(
                KEY_UML_TCP_IDLE_TIMEOUT_MS, NetworkLimitPolicy.DEFAULT_UML_TCP_IDLE_TIMEOUT_MS);
        int sshMax = preferences.getInt(
                KEY_LAN_SSH_MAX_CLIENTS, NetworkLimitPolicy.DEFAULT_LAN_SSH_MAX_CLIENTS);
        int sshIdle = preferences.getInt(
                KEY_LAN_SSH_IDLE_TIMEOUT_MS, NetworkLimitPolicy.DEFAULT_LAN_SSH_IDLE_TIMEOUT_MS);
        return NetworkLimitPolicy.clamped(umlMax, umlIdle, sshMax, sshIdle);
    }

    public void setNetworkLimitPolicy(NetworkLimitPolicy policy) {
        Objects.requireNonNull(policy, "policy");
        preferences.edit()
                .putInt(KEY_UML_MAX_CONNECTIONS, policy.umlMaxConnections())
                .putInt(KEY_UML_TCP_IDLE_TIMEOUT_MS, policy.umlTcpIdleTimeoutMs())
                .putInt(KEY_LAN_SSH_MAX_CLIENTS, policy.lanSshMaxClients())
                .putInt(KEY_LAN_SSH_IDLE_TIMEOUT_MS, policy.lanSshIdleTimeoutMs())
                .apply();
    }

    /** Keep the listener strongly referenced; register in onStart and remove in onStop. */
    public void addOnSettingsChangeListener(SharedPreferences.OnSharedPreferenceChangeListener listener) {
        preferences.registerOnSharedPreferenceChangeListener(Objects.requireNonNull(listener, "listener"));
    }

    public void removeOnSettingsChangeListener(SharedPreferences.OnSharedPreferenceChangeListener listener) {
        preferences.unregisterOnSharedPreferenceChangeListener(Objects.requireNonNull(listener, "listener"));
    }

    /** Legacy completion flag retained for compatibility; never a prerequisite to opening the app. */
    public boolean isOnboardingCompleted() {
        return preferences.getBoolean(KEY_ONBOARDING_COMPLETED, false);
    }

    public void setOnboardingCompleted(boolean completed) {
        preferences.edit().putBoolean(KEY_ONBOARDING_COMPLETED, completed).apply();
    }
}
