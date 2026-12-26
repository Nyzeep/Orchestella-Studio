package io.github.nyzeep.orchestella;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Persistent foreground service for running Linux instances and LAN server leases (ADR-0011, AC-2).
 *
 * <p>Responsibilities:
 * <ul>
 *   <li>Presents persistent notification with running state, performance badge, and battery policy</li>
 *   <li>Runs a periodic 15-minute renewal loop + battery/lease reaction for {@code PARTIAL_WAKE_LOCK}</li>
 *   <li>Manages {@link WifiManager.WifiLock} exclusively while a network-serving lease is active</li>
 *   <li>Drives headless {@link BootAutoStartCoordinator} when started via {@link #ACTION_BOOT_AUTO_START}</li>
 * </ul>
 */
public class OrchestellaForegroundService extends Service {
    private static final String TAG = "OrchestellaFgs";
    public static final String CHANNEL_ID = "orchestella_runtime_persistent";
    public static final int NOTIFICATION_ID = 1001;

    public static final String ACTION_START = "io.github.nyzeep.orchestella.action.START_PERSISTENT";
    public static final String ACTION_STOP = "io.github.nyzeep.orchestella.action.STOP_PERSISTENT";
    public static final String ACTION_BOOT_AUTO_START = "io.github.nyzeep.orchestella.action.BOOT_AUTO_START";

    public static final String EXTRA_INSTANCE_ID = "extra_instance_id";
    public static final String EXTRA_DISTRO_TITLE = "extra_distro_title";
    public static final String EXTRA_PERFORMANCE_BADGE = "extra_performance_badge";
    public static final String EXTRA_BATTERY_POLICY = "extra_battery_policy";
    public static final String EXTRA_SESSION_GENERATION = "extra_session_generation";

    private static final long WAKE_LOCK_TIMEOUT_MS = WakeLockPolicy.WAKE_LOCK_TIMEOUT_MS;
    private static final long WAKE_LOCK_RENEW_THRESHOLD_MS = WakeLockPolicy.WAKE_LOCK_RENEW_THRESHOLD_MS;
    static final long WAKE_LOCK_CHECK_INTERVAL_MS = WakeLockPolicy.WAKE_LOCK_CHECK_INTERVAL_MS;

    /** Narrow platform WakeLock handle for pure-JVM testing. */
    public interface WakeLockHandle {
        boolean isHeld();
        void acquire(long timeoutMs);
        void release();
    }

    /** Narrow platform WifiLock handle for pure-JVM testing. */
    public interface WifiLockHandle {
        boolean isHeld();
        void acquire(int lockMode);
        void release();
    }

    /**
     * Pure-JVM testable power keep-alive coordinator executing {@link WakeLockPolicy#evaluate}
     * on a periodic scheduler, battery-state changes, and {@link ServerLeaseRegistry} mutations.
     */
    public static final class PowerCoordinator {
        private final Object lock = new Object();
        private final ServerLeaseRegistry leaseRegistry;
        private final LongSupplier clockMs;
        private final WakeLockHandle wakeLock;
        private final WifiLockHandle wifiLock;
        private final ScheduledExecutorService scheduler;
        private final boolean ownsScheduler;
        private final BooleanSupplier interactiveSessionSupplier;
        private final Supplier<BatteryPolicy> policySupplier;
        private final int sdkInt;
        private final Runnable leaseListener = this::tick;

        private ScheduledFuture<?> tickerFuture;
        private long wakeLockAcquiredAtMs = WakeLockPolicy.NOT_HELD;
        private int activeWifiMode = -1;
        private int batteryPercent = 100;
        private boolean isCharging;
        private boolean powerSaveMode;
        private boolean started;
        private volatile Runnable snapshotUpdater;

        public PowerCoordinator(
                ServerLeaseRegistry leaseRegistry,
                LongSupplier clockMs,
                WakeLockHandle wakeLock,
                WifiLockHandle wifiLock,
                ScheduledExecutorService scheduler,
                boolean ownsScheduler,
                BooleanSupplier interactiveSessionSupplier,
                Supplier<BatteryPolicy> policySupplier,
                int sdkInt) {
            this.leaseRegistry = Objects.requireNonNull(leaseRegistry, "leaseRegistry");
            this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
            this.wakeLock = wakeLock;
            this.wifiLock = wifiLock;
            this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
            this.ownsScheduler = ownsScheduler;
            this.interactiveSessionSupplier = interactiveSessionSupplier != null
                    ? interactiveSessionSupplier
                    : () -> false;
            this.policySupplier = policySupplier != null
                    ? policySupplier
                    : leaseRegistry::effectiveBatteryPolicy;
            this.sdkInt = sdkInt;
        }

        void setSnapshotUpdater(Runnable updater) {
            this.snapshotUpdater = updater;
        }

        public void start() {
            synchronized (lock) {
                if (started) {
                    return;
                }
                started = true;
                leaseRegistry.addListener(leaseListener);
                tickerFuture = scheduler.scheduleWithFixedDelay(
                        this::tick,
                        WAKE_LOCK_CHECK_INTERVAL_MS,
                        WAKE_LOCK_CHECK_INTERVAL_MS,
                        TimeUnit.MILLISECONDS);
            }
            tick();
        }

        public void updateBatteryState(int batteryPercent, boolean isCharging, boolean powerSaveMode) {
            synchronized (lock) {
                this.batteryPercent = batteryPercent;
                this.isCharging = isCharging;
                this.powerSaveMode = powerSaveMode;
            }
            tick();
        }

        public void updatePowerSaveMode(boolean powerSaveMode) {
            synchronized (lock) {
                this.powerSaveMode = powerSaveMode;
            }
            tick();
        }

        public void tick() {
            synchronized (lock) {
                if (!started) {
                    return;
                }
                boolean hasAnyLease = leaseRegistry.hasAnyActiveLease();
                boolean hasNetworkServing = leaseRegistry.hasNetworkServingLease();
                boolean hasWatchdogRecovery = leaseRegistry.hasWatchdogRecoveryLease();
                boolean interactive = interactiveSessionSupplier.getAsBoolean();
                BatteryPolicy policy = policySupplier.get();
                WakeLockPolicy.WakeLockDecision decision = WakeLockPolicy.evaluate(
                        policy,
                        hasAnyLease,
                        hasNetworkServing,
                        interactive,
                        batteryPercent,
                        isCharging,
                        true,
                        powerSaveMode,
                        hasWatchdogRecovery);

                if (decision.holdWakeLock()) {
                    ensureWakeLockLocked();
                } else {
                    releaseWakeLockLocked();
                }

                if (decision.holdWifiLock()) {
                    int mode = WakeLockPolicy.chooseWifiLockMode(
                            sdkInt, interactive || hasNetworkServing);
                    ensureWifiLockLocked(mode);
                } else {
                    releaseWifiLockLocked();
                }
            }
            Runnable updater = snapshotUpdater;
            if (updater != null) {
                updater.run();
            }
        }

        private void ensureWakeLockLocked() {
            if (wakeLock == null) {
                return;
            }
            long nowMs = clockMs.getAsLong();
            long heldSinceMs = wakeLock.isHeld() ? wakeLockAcquiredAtMs : WakeLockPolicy.NOT_HELD;
            WakeLockPolicy.Decision decision = WakeLockPolicy.decide(
                    nowMs, heldSinceMs, WAKE_LOCK_TIMEOUT_MS, WAKE_LOCK_RENEW_THRESHOLD_MS);
            if (decision == WakeLockPolicy.Decision.NOOP) {
                return;
            }
            wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS);
            if (wakeLock.isHeld()) {
                wakeLockAcquiredAtMs = nowMs;
            } else {
                wakeLockAcquiredAtMs = WakeLockPolicy.NOT_HELD;
            }
        }

        private void releaseWakeLockLocked() {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
            wakeLockAcquiredAtMs = WakeLockPolicy.NOT_HELD;
        }

        private void ensureWifiLockLocked(int mode) {
            if (wifiLock == null) {
                return;
            }
            if (wifiLock.isHeld() && activeWifiMode == mode) {
                return;
            }
            if (wifiLock.isHeld()) {
                wifiLock.release();
            }
            wifiLock.acquire(mode);
            activeWifiMode = mode;
        }

        private void releaseWifiLockLocked() {
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
            activeWifiMode = -1;
        }

        public boolean isWakeLockHeld() {
            synchronized (lock) {
                return wakeLock != null && wakeLock.isHeld();
            }
        }

        public boolean isWifiLockHeld() {
            synchronized (lock) {
                return wifiLock != null && wifiLock.isHeld();
            }
        }

        public void stop() {
            synchronized (lock) {
                started = false;
                leaseRegistry.removeListener(leaseListener);
                if (tickerFuture != null) {
                    tickerFuture.cancel(false);
                    tickerFuture = null;
                }
                releaseWakeLockLocked();
                releaseWifiLockLocked();
                if (ownsScheduler) {
                    scheduler.shutdownNow();
                }
            }
        }
    }

    public record LeaseSnapshot(
            int activeCount,
            List<String> instanceIds,
            Map<String, String> generationByInstance,
            boolean wakeLockHeld,
            boolean serviceRunning,
            boolean wifiLockHeld,
            String activeLeaseSummary) {
        public LeaseSnapshot(
                int activeCount,
                List<String> instanceIds,
                Map<String, String> generationByInstance,
                boolean wakeLockHeld,
                boolean serviceRunning) {
            this(activeCount, instanceIds, generationByInstance,
                    wakeLockHeld, serviceRunning, false, "");
        }

        static LeaseSnapshot empty() {
            return new LeaseSnapshot(
                    0, Collections.emptyList(), Collections.emptyMap(),
                    false, false, false, "空闲 (0)");
        }
    }

    private static volatile LeaseSnapshot lastSnapshot = LeaseSnapshot.empty();
    private static volatile String lastStartBlockReason = "";

    public static LeaseSnapshot leaseSnapshot() {
        return lastSnapshot;
    }

    public static String lastStartBlockReason() {
        return lastStartBlockReason;
    }

    /** Never starts a service. Keep an existing foreground VM protected across an explicit restart. */
    public static AutoCloseable retainForRestart(String instanceId, String generation) {
        LeaseSnapshot snapshot = lastSnapshot;
        if (!snapshot.serviceRunning() || generation == null
                || !generation.equals(snapshot.generationByInstance().get(instanceId))) return null;
        Handler timer = new Handler(Looper.getMainLooper());
        Runnable release = ServerLeaseRegistry.getInstance().retainForRestart(instanceId, generation);
        if (release == null) return null;
        // The worker normally closes this in finally. Bound even a stuck control request or launch.
        if (!timer.postDelayed(release, TimeUnit.MINUTES.toMillis(2))) {
            release.run();
            return null;
        }
        return () -> {
            timer.removeCallbacks(release);
            release.run();
        };
    }

    private final ForegroundSessionBinding binding = new ForegroundSessionBinding();
    private PowerCoordinator powerCoordinator;
    private BroadcastReceiver powerReceiver;
    private ExecutorService bootExecutor;
    private Handler mainHandler;
    private String currentInstanceId;
    private volatile boolean serviceRunning;
    private volatile boolean bootAutoStartInProgress;
    private final Runnable idleStopRunnable = () -> {
        if (serviceRunning
                && !bootAutoStartInProgress
                && !binding.isActive()
                && !ServerLeaseRegistry.getInstance().hasAnyActiveLease()) {
            stopRunning();
        }
    };
    private final Runnable leaseStopChecker = () -> {
        if (serviceRunning
                && !bootAutoStartInProgress
                && !binding.isActive()
                && !ServerLeaseRegistry.getInstance().hasAnyActiveLease()) {
            Handler handler = mainHandler;
            if (handler != null) {
                handler.removeCallbacks(idleStopRunnable);
                handler.post(idleStopRunnable);
            }
        }
    };

    public static void start(
            Context context,
            String instanceId,
            String distroTitle,
            String performanceBadge,
            BatteryPolicy policy) {
        start(context, instanceId, distroTitle, performanceBadge, policy, null);
    }

    public static void start(Context context, String instanceId, String distroTitle,
            String performanceBadge, BatteryPolicy policy, String generation) {
        Intent intent = new Intent(context, OrchestellaForegroundService.class);
        intent.setAction(ACTION_START);
        intent.putExtra(EXTRA_SESSION_GENERATION, generation);
        intent.putExtra(EXTRA_INSTANCE_ID, instanceId);
        intent.putExtra(EXTRA_DISTRO_TITLE, distroTitle);
        intent.putExtra(EXTRA_PERFORMANCE_BADGE, performanceBadge);
        intent.putExtra(EXTRA_BATTERY_POLICY, policy != null ? policy.name() : BatteryPolicy.BALANCED.name());
        try {
            startServiceCompat(context, intent);
            lastStartBlockReason = "";
        } catch (IllegalStateException restricted) {
            String kind = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    && restricted.getClass().getSimpleName().contains("ServiceStartNotAllowed"))
                    ? "fgs_start_not_allowed"
                    : "illegal_state";
            lastStartBlockReason = kind;
            Log.w(TAG, "fgs-start-blocked reason=" + kind);
        } catch (SecurityException denied) {
            lastStartBlockReason = "security_exception";
            Log.w(TAG, "fgs-start-blocked reason=security_exception");
        }
    }

    public static void startForBootAutoStart(Context context) {
        Intent intent = new Intent(context, OrchestellaForegroundService.class);
        intent.setAction(ACTION_BOOT_AUTO_START);
        startServiceCompat(context, intent);
    }

    private static void startServiceCompat(Context context, Intent intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    public static void stop(Context context) {
        stop(context, null, null);
    }

    public static void stop(Context context, String instanceId, String generation) {
        Intent intent = new Intent(context, OrchestellaForegroundService.class);
        intent.setAction(ACTION_STOP);
        intent.putExtra(EXTRA_INSTANCE_ID, instanceId);
        intent.putExtra(EXTRA_SESSION_GENERATION, generation);
        try {
            context.startService(intent);
        } catch (IllegalStateException backgroundRestricted) {
            // Service is already stopped while app is backgrounded on Android 8+;
            // clear any stale VM lease defensively without crashing the watcher thread.
            if (instanceId != null) {
                ServerLeaseRegistry.getInstance().unregisterVmInstance(instanceId, generation);
            }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        mainHandler = new Handler(Looper.getMainLooper());
        createNotificationChannel();
        initPowerCoordinator();
        registerPowerBroadcastReceiver();
        ServerLeaseRegistry.getInstance().addListener(leaseStopChecker);
    }

    private void initPowerCoordinator() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        PowerManager.WakeLock rawWakeLock = pm != null
                ? pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "orchestella:runtime_wakelock")
                : null;
        if (rawWakeLock != null) {
            rawWakeLock.setReferenceCounted(false);
        }
        WakeLockHandle wakeHandle = rawWakeLock == null ? null : new WakeLockHandle() {
            @Override public boolean isHeld() {
                try { return rawWakeLock.isHeld(); } catch (RuntimeException ignored) { return false; }
            }
            @Override public void acquire(long timeoutMs) {
                try { rawWakeLock.acquire(timeoutMs); } catch (RuntimeException ignored) {}
            }
            @Override public void release() {
                try { if (rawWakeLock.isHeld()) rawWakeLock.release(); } catch (RuntimeException ignored) {}
            }
        };

        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        WifiLockHandle wifiHandle = wm == null ? null : new WifiLockHandle() {
            private WifiManager.WifiLock lock;
            @Override public boolean isHeld() {
                try { return lock != null && lock.isHeld(); } catch (RuntimeException ignored) { return false; }
            }
            @Override public void acquire(int lockMode) {
                try {
                    lock = wm.createWifiLock(lockMode, "orchestella:server_wifilock");
                    lock.setReferenceCounted(false);
                    lock.acquire();
                } catch (RuntimeException ignored) {
                    lock = null;
                }
            }
            @Override public void release() {
                try {
                    if (lock != null && lock.isHeld()) {
                        lock.release();
                    }
                } catch (RuntimeException ignored) {
                }
            }
        };

        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "orchestella-fgs-lease");
            t.setDaemon(true);
            return t;
        });

        ServerLeaseRegistry registry = ServerLeaseRegistry.getInstance();
        powerCoordinator = new PowerCoordinator(
                registry,
                SystemClock::elapsedRealtime,
                wakeHandle,
                wifiHandle,
                scheduler,
                true,
                registry::isInteractiveUiActive,
                () -> (binding.effectiveBatteryPolicy() == BatteryPolicy.PERFORMANCE
                        || registry.effectiveBatteryPolicy() == BatteryPolicy.PERFORMANCE)
                        ? BatteryPolicy.PERFORMANCE
                        : BatteryPolicy.BALANCED,
                Build.VERSION.SDK_INT);
        powerCoordinator.setSnapshotUpdater(() -> {
            if (serviceRunning) {
                publishSnapshot(true);
            }
        });
        powerCoordinator.start();
    }

    private void registerPowerBroadcastReceiver() {
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_BATTERY_CHANGED);
        filter.addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
        powerReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || powerCoordinator == null) {
                    return;
                }
                String action = intent.getAction();
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                boolean powerSave = pm != null && pm.isPowerSaveMode();
                if (Intent.ACTION_BATTERY_CHANGED.equals(action)) {
                    int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                    int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                    int pct = (level >= 0 && scale > 0) ? (level * 100) / scale : -1;
                    int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                    boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                            || status == BatteryManager.BATTERY_STATUS_FULL;
                    powerCoordinator.updateBatteryState(pct, charging, powerSave);
                } else if (PowerManager.ACTION_POWER_SAVE_MODE_CHANGED.equals(action)) {
                    powerCoordinator.updatePowerSaveMode(powerSave);
                }
            }
        };
        Intent stickyBattery;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            stickyBattery = registerReceiver(powerReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            stickyBattery = registerReceiver(powerReceiver, filter);
        }
        if (powerCoordinator != null) {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            boolean powerSave = pm != null && pm.isPowerSaveMode();
            if (stickyBattery != null) {
                int level = stickyBattery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = stickyBattery.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                int pct = (level >= 0 && scale > 0) ? (level * 100) / scale : -1;
                int status = stickyBattery.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                        || status == BatteryManager.BATTERY_STATUS_FULL;
                powerCoordinator.updateBatteryState(pct, charging, powerSave);
            } else {
                powerCoordinator.updatePowerSaveMode(powerSave);
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            if (!binding.isActive() && !ServerLeaseRegistry.getInstance().hasAnyActiveLease()) {
                stopSelfResult(startId);
            }
            return START_NOT_STICKY;
        }
        String action = intent.getAction();
        if (ACTION_BOOT_AUTO_START.equals(action)) {
            if (mainHandler != null) {
                mainHandler.removeCallbacks(idleStopRunnable);
            }
            bootAutoStartInProgress = true;
            boolean foregroundRaised = false;
            try {
                startForegroundNotification(buildBootAutoStartNotification("正在检查开机自启实例…"));
                foregroundRaised = true;
                serviceRunning = true;
                publishSnapshot(true);
                dispatchBootAutoStart();
            } finally {
                if (!foregroundRaised) {
                    bootAutoStartInProgress = false;
                    publishSnapshot(binding.activeCount() > 0);
                }
            }
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            String stopId = intent.getStringExtra(EXTRA_INSTANCE_ID);
            String stopGen = intent.getStringExtra(EXTRA_SESSION_GENERATION);
            // This intent retires a notification and wake lease, not the VM.
            // Only a confirmed exit may release a live Arch launch's protection.
            for (Map.Entry<String, String> entry : binding.generationByInstance().entrySet()) {
                if (stopId == null ? entry.getValue() != null : !stopId.equals(entry.getKey())) continue;
                ExecutionSession owner = ExecutionSessionRegistry.get(entry.getKey());
                if (ArchPowerGuard.keepsLease(owner)) return START_NOT_STICKY;
            }
            Map<String, String> beforeGenerations = stopId == null ? binding.generationByInstance() : null;
            ForegroundSessionBinding.StopOutcome outcome = binding.stopLease(stopId, stopGen);
            if (stopId != null) {
                ServerLeaseRegistry.getInstance().unregisterVmInstance(stopId, stopGen);
            } else if (beforeGenerations != null
                    && outcome != ForegroundSessionBinding.StopOutcome.IGNORED) {
                Map<String, String> afterGenerations = binding.generationByInstance();
                for (Map.Entry<String, String> entry : beforeGenerations.entrySet()) {
                    if (!afterGenerations.containsKey(entry.getKey())) {
                        ServerLeaseRegistry.getInstance().unregisterVmInstance(
                                entry.getKey(), entry.getValue());
                    }
                }
            }
            if (outcome == ForegroundSessionBinding.StopOutcome.LAST_LEASE_RELEASED
                    && !ServerLeaseRegistry.getInstance().hasAnyActiveLease()) {
                stopRunning();
            } else if (outcome == ForegroundSessionBinding.StopOutcome.LEASE_RELEASED_OTHERS_ACTIVE
                    || (outcome == ForegroundSessionBinding.StopOutcome.LAST_LEASE_RELEASED
                            && ServerLeaseRegistry.getInstance().hasAnyActiveLease())) {
                if (powerCoordinator != null) {
                    powerCoordinator.tick();
                }
                ForegroundSessionBinding.Lease primary = binding.primaryLease();
                currentInstanceId = primary != null ? primary.instanceId() : null;
                Notification refreshed = buildLeaseNotification(binding, primary);
                if (serviceRunning) {
                    updateNotification(refreshed);
                    serviceRunning = true;
                    publishSnapshot(true);
                } else {
                    boolean foregroundRaised = false;
                    try {
                        startForegroundNotification(refreshed);
                        foregroundRaised = true;
                        serviceRunning = true;
                        publishSnapshot(true);
                    } catch (IllegalStateException restricted) {
                        String kind = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                                && restricted.getClass().getSimpleName().contains("ServiceStartNotAllowed"))
                                ? "fgs_start_not_allowed"
                                : "illegal_state";
                        lastStartBlockReason = kind;
                        Log.w(TAG, "fgs-stop-refresh-blocked reason=" + kind);
                        updateNotification(refreshed);
                    } catch (SecurityException denied) {
                        lastStartBlockReason = "security_exception";
                        Log.w(TAG, "fgs-stop-refresh-blocked reason=security_exception");
                        updateNotification(refreshed);
                    } finally {
                        if (!foregroundRaised) {
                            serviceRunning = false;
                            publishSnapshot(false);
                        }
                    }
                }
            } else if (!binding.isActive() && !ServerLeaseRegistry.getInstance().hasAnyActiveLease()) {
                stopSelfResult(startId);
                serviceRunning = false;
                publishSnapshot(false);
            }
            return (binding.isActive() || ServerLeaseRegistry.getInstance().hasAnyActiveLease())
                    ? START_STICKY
                    : START_NOT_STICKY;
        }

        if (ACTION_START.equals(action)) {
            if (mainHandler != null) {
                mainHandler.removeCallbacks(idleStopRunnable);
            }
            String requestedId = intent.getStringExtra(EXTRA_INSTANCE_ID);
            String generation = intent.getStringExtra(EXTRA_SESSION_GENERATION);
            if (generation != null && (!InstanceLaunchGuard.isLatest(requestedId, generation)
                    || (!generation.equals(InstanceLaunchGuard.generation(requestedId))
                        && !generation.equals(ExecutionSessionRegistry.generation(requestedId,
                                ExecutionSessionRegistry.get(requestedId)))))) {
                if (!binding.isActive() && !ServerLeaseRegistry.getInstance().hasAnyActiveLease()) {
                    stopSelfResult(startId);
                    serviceRunning = false;
                    publishSnapshot(false);
                }
                return (binding.isActive() || ServerLeaseRegistry.getInstance().hasAnyActiveLease())
                        ? START_STICKY
                        : START_NOT_STICKY;
            }
            if (generation == null && binding.isActive()) return START_STICKY;
            String distroTitle = intent.getStringExtra(EXTRA_DISTRO_TITLE);
            if (distroTitle == null || distroTitle.isBlank()) {
                distroTitle = "Linux";
            }
            String badge = intent.getStringExtra(EXTRA_PERFORMANCE_BADGE);
            if (badge == null || badge.isBlank()) {
                badge = "完整 Linux";
            }
            String policyName = intent.getStringExtra(EXTRA_BATTERY_POLICY);
            BatteryPolicy policy = BatteryPolicy.BALANCED;
            if (policyName != null) {
                try {
                    policy = BatteryPolicy.valueOf(policyName);
                } catch (IllegalArgumentException ignored) {
                    policy = BatteryPolicy.BALANCED;
                }
            }
            binding.start(requestedId, generation, distroTitle, badge, policy);
            if (generation != null) {
                ServerLeaseRegistry.getInstance().registerVmInstance(requestedId, generation, policy);
            }
            ForegroundSessionBinding.Lease primary = binding.primaryLease();
            currentInstanceId = primary != null ? primary.instanceId() : requestedId;

            PersistentTerminalSessionPool.getInstance();

            Notification notification = buildLeaseNotification(binding, primary);
            boolean foregroundRaised = false;
            try {
                if (powerCoordinator != null) {
                    powerCoordinator.tick();
                }
                startForegroundNotification(notification);
                foregroundRaised = true;
                serviceRunning = true;
                publishSnapshot(true);
            } finally {
                if (!foregroundRaised) {
                    binding.stopLease(requestedId, generation);
                    if (generation != null) {
                        ServerLeaseRegistry.getInstance().unregisterVmInstance(requestedId, generation);
                    }
                    ForegroundSessionBinding.Lease remainingPrimary = binding.primaryLease();
                    currentInstanceId = remainingPrimary != null ? remainingPrimary.instanceId() : null;
                    if (powerCoordinator != null) {
                        powerCoordinator.tick();
                    }
                    publishSnapshot(binding.activeCount() > 0);
                }
            }
            return START_STICKY;
        }

        return START_NOT_STICKY;
    }

    private void dispatchBootAutoStart() {
        if (bootExecutor == null) {
            bootExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "orchestella-boot-autostart");
                t.setDaemon(true);
                return t;
            });
        }
        bootExecutor.execute(() -> {
            try {
                BootAutoStartCoordinator coordinator = BootAutoStartCoordinator.forAndroid(this);
                BootAutoStartCoordinator.Outcome outcome = coordinator.run();
                if (outcome.launchedCount() > 0 && powerCoordinator != null) {
                    powerCoordinator.tick();
                    publishSnapshot(true);
                }
            } catch (Exception failure) {
                BootAutoStartCoordinator.recordDiagnostic(
                        "boot auto-start error: " + failure.getClass().getSimpleName());
            } finally {
                bootAutoStartInProgress = false;
                Handler handler = mainHandler;
                if (handler != null) {
                    handler.removeCallbacks(idleStopRunnable);
                    handler.post(idleStopRunnable);
                }
            }
        });
    }

    @Override
    public void onDestroy() {
        ServerLeaseRegistry.getInstance().removeListener(leaseStopChecker);
        if (mainHandler != null) {
            mainHandler.removeCallbacks(idleStopRunnable);
            mainHandler = null;
        }
        bootAutoStartInProgress = false;
        if (powerReceiver != null) {
            try {
                unregisterReceiver(powerReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            powerReceiver = null;
        }
        if (bootExecutor != null) {
            bootExecutor.shutdownNow();
            bootExecutor = null;
        }
        binding.generationByInstance().forEach(ServerLeaseRegistry.getInstance()::unregisterVmInstance);
        binding.clear();
        if (powerCoordinator != null) {
            powerCoordinator.stop();
        }
        currentInstanceId = null;
        serviceRunning = false;
        publishSnapshot(false);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void stopRunning() {
        currentInstanceId = null;
        serviceRunning = false;
        if (powerCoordinator != null) {
            powerCoordinator.tick();
        }
        publishSnapshot(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
        stopSelf();
    }

    private void publishSnapshot(boolean running) {
        ServerLeaseRegistry registry = ServerLeaseRegistry.getInstance();
        int count = Math.max(binding.activeCount(), registry.activeLeaseCount());
        boolean wakeHeld = powerCoordinator != null && powerCoordinator.isWakeLockHeld();
        boolean wifiHeld = powerCoordinator != null && powerCoordinator.isWifiLockHeld();
        lastSnapshot = new LeaseSnapshot(
                count,
                binding.activeInstanceIds(),
                binding.generationByInstance(),
                wakeHeld,
                running,
                wifiHeld,
                registry.activeLeaseSummary());
    }

    private Notification buildBootAutoStartNotification(String statusText) {
        return buildStatusNotification("Orchestella 开机自启", statusText);
    }

    private Notification buildStatusNotification(String title, String statusText) {
        Intent notificationIntent = new Intent(this, MainActivity.class);
        notificationIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pendingIntent =
                PendingIntent.getActivity(this, 0, notificationIntent, pendingFlags);
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return builder
                .setContentTitle(title)
                .setContentText(statusText)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .build();
    }

    private Notification buildLeaseNotification(
            ForegroundSessionBinding leases, ForegroundSessionBinding.Lease primary) {
        if (primary == null) {
            ServerLeaseRegistry registry = ServerLeaseRegistry.getInstance();
            if (registry.hasRestartHold()) {
                return buildStatusNotification("正在重启 Linux 实例", registry.activeLeaseSummary());
            }
            if (registry.hasWatchdogRecoveryLease()) {
                return buildStatusNotification(
                        "正在自动恢复 Linux 实例",
                        "看门狗等待重启 · " + registry.activeLeaseSummary());
            }
            if (registry.hasNetworkServingLease()) {
                return buildStatusNotification(
                        "Orchestella 网络服务运行中",
                        "状态: RUNNING · " + registry.activeLeaseSummary());
            }
            return buildPersistentNotification("Linux", "完整 Linux", BatteryPolicy.BALANCED, null);
        }
        int activeCount = leases.activeCount();
        if (activeCount <= 1) {
            return buildPersistentNotification(
                    primary.distroTitle(),
                    primary.performanceBadge(),
                    primary.batteryPolicy(),
                    primary.instanceId());
        }
        Intent notificationIntent = new Intent(this, MainActivity.class);
        notificationIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pendingIntent =
                PendingIntent.getActivity(this, 0, notificationIntent, pendingFlags);
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return builder
                .setContentTitle(activeCount + " 个 Linux 实例正在运行")
                .setContentText("状态: RUNNING · " + primary.distroTitle() + " · " + primary.performanceBadge())
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .build();
    }

    void startForegroundNotification(Notification notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    void updateNotification(Notification notification) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID, notification);
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Orchestella 运行中实例状态",
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("持续展示当前运行态 Linux 实例、执行徽章与电池策略");
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    private Notification buildPersistentNotification(
            String distroTitle, String performanceBadge, BatteryPolicy policy, String instanceId) {
        Intent notificationIntent;
        if (instanceId != null && !instanceId.isEmpty()) {
            notificationIntent = new Intent(this, TerminalActivity.class);
            notificationIntent.putExtra("instanceId", instanceId);
        } else {
            notificationIntent = new Intent(this, MainActivity.class);
        }
        notificationIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pendingIntent = PendingIntent.getActivity(this, 0, notificationIntent, pendingFlags);

        String title = distroTitle + " 实例正在运行";
        String content = "状态: RUNNING · " + performanceBadge + " · 策略: " + policy.displayName();

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        return builder
                .setContentTitle(title)
                .setContentText(content)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .build();
    }
}
