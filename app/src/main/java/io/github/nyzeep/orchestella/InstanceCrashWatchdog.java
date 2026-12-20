package io.github.nyzeep.orchestella;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingEngine;
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle;
import io.github.nyzeep.orchestella.runtime.network.PortForwardingManager;
import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * Bounded exponential-backoff crash recovery watchdog for running instances.
 *
 * <p>Intentional stops ({@link PersistentTerminalSessionPool.StopIntent#GRACEFUL} or
 * {@link PersistentTerminalSessionPool.StopIntent#FORCE}) never trigger restarts.
 * Unexpected exits when {@code stopIntent == StopIntent.NONE} and {@code watchdogEnabled}
 * trigger bounded exponential backoff ({@code 2s -> 4s -> 8s ... <= 32s}, max 3 retries
 * within a 10-minute window -> {@link State#EXHAUSTED}).
 */
public final class InstanceCrashWatchdog {
    private static final String TAG = "OrchestellaWatchdog";
    public static final String ALERT_CHANNEL_ID = "orchestella_watchdog_alerts";
    private static final int ALERT_NOTIFICATION_BASE_ID = 2001;

    public enum State {
        IDLE,
        BACKOFF_WAIT,
        RESTARTING,
        EXHAUSTED
    }

    public record Config(
            long initialDelayMs,
            int multiplier,
            long maxDelayMs,
            int maxRetriesInWindow,
            long windowMs,
            long stabilityResetMs,
            long recoveryPollIntervalMs,
            int recoveryMaxAttempts) {
        public static final long DEFAULT_RECOVERY_POLL_INTERVAL_MS = 500L;
        public static final int DEFAULT_RECOVERY_MAX_ATTEMPTS = 20;

        public Config(
                long initialDelayMs,
                int multiplier,
                long maxDelayMs,
                int maxRetriesInWindow,
                long windowMs,
                long stabilityResetMs) {
            this(initialDelayMs, multiplier, maxDelayMs, maxRetriesInWindow, windowMs,
                    stabilityResetMs, DEFAULT_RECOVERY_POLL_INTERVAL_MS, DEFAULT_RECOVERY_MAX_ATTEMPTS);
        }

        public static Config defaults() {
            return new Config(2_000L, 2, 32_000L, 3, 10L * 60 * 1000L, 30_000L);
        }
    }

    public record WatchdogStatus(
            String instanceId,
            boolean enabled,
            String state,
            int attemptCount,
            int maxAttempts,
            Long nextRetryAtMillis,
            String lastError) {}

    @FunctionalInterface
    public interface RestartHandler {
        boolean restart(String instanceId) throws Exception;
    }

    @FunctionalInterface
    public interface ForwardingReapplier {
        void reapply(String instanceId);
    }

    /**
     * Readiness-aware forwarding reapplier returning {@code true} once forwarding rules have been
     * applied (or no further retries are needed), or {@code false} if the restarted runtime's
     * forwarding engine / loopback epoch is not ready yet and should be retried boundedly.
     */
    @FunctionalInterface
    public interface ReadinessForwardingReapplier {
        boolean tryReapply(String instanceId);
    }

    @FunctionalInterface
    public interface LanSshRecoveryCallback {
        void onInstanceRestarted(String instanceId);
    }

    @FunctionalInterface
    public interface ExhaustedNotifier {
        void notifyExhausted(String instanceId, WatchdogStatus status);
    }

    private static final class Entry {
        final String instanceId;
        final Deque<Long> attemptTimestamps = new ArrayDeque<>();
        boolean enabled;
        State state = State.IDLE;
        int attemptCount;
        Long nextRetryAtMillis;
        String lastError;
        long restartGeneration;
        long stabilityGeneration;
        boolean restartInFlight;
        ScheduledFuture<?> pendingRestart;
        ScheduledFuture<?> pendingRecovery;
        ScheduledFuture<?> stabilityCheck;

        Entry(String instanceId) {
            this.instanceId = instanceId;
        }
    }

    private static final InstanceCrashWatchdog INSTANCE = new InstanceCrashWatchdog();

    private final LongSupplier clockMs;
    private final ScheduledExecutorService scheduler;
    private final Executor restartExecutor;
    private final Config config;
    private final ServerLeaseRegistry leaseRegistry;
    private volatile RestartHandler restartHandler;
    private volatile ReadinessForwardingReapplier readinessForwardingReapplier;
    private volatile ExhaustedNotifier exhaustedNotifier;
    private final CopyOnWriteArrayList<LanSshRecoveryCallback> lanSshCallbacks =
            new CopyOnWriteArrayList<>();
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final AtomicBoolean androidConfigured = new AtomicBoolean(false);

    private InstanceCrashWatchdog() {
        this(
                SystemClock::elapsedRealtime,
                Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "orchestella-crash-watchdog");
                    t.setDaemon(true);
                    return t;
                }),
                defaultRestartExecutor(),
                Config.defaults(),
                id -> false,
                asReadinessReapplier(id -> {}),
                (id, status) -> {},
                ServerLeaseRegistry.getInstance());
    }

    static ExecutorService defaultRestartExecutor() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                2,
                2,
                30L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(16),
                r -> {
                    Thread t = new Thread(r, "orchestella-crash-watchdog-worker");
                    t.setDaemon(true);
                    return t;
                });
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    public InstanceCrashWatchdog(
            LongSupplier clockMs,
            ScheduledExecutorService scheduler,
            Config config,
            RestartHandler restartHandler,
            ForwardingReapplier forwardingReapplier,
            ExhaustedNotifier exhaustedNotifier) {
        this(
                clockMs,
                scheduler,
                Runnable::run,
                config,
                restartHandler,
                asReadinessReapplier(Objects.requireNonNull(forwardingReapplier, "forwardingReapplier")),
                exhaustedNotifier,
                new ServerLeaseRegistry());
    }

    public static InstanceCrashWatchdog withReadinessReapplier(
            LongSupplier clockMs,
            ScheduledExecutorService scheduler,
            Config config,
            RestartHandler restartHandler,
            ReadinessForwardingReapplier readinessForwardingReapplier,
            ExhaustedNotifier exhaustedNotifier) {
        return withReadinessReapplier(
                clockMs,
                scheduler,
                config,
                restartHandler,
                readinessForwardingReapplier,
                exhaustedNotifier,
                new ServerLeaseRegistry());
    }

    public static InstanceCrashWatchdog withReadinessReapplier(
            LongSupplier clockMs,
            ScheduledExecutorService scheduler,
            Config config,
            RestartHandler restartHandler,
            ReadinessForwardingReapplier readinessForwardingReapplier,
            ExhaustedNotifier exhaustedNotifier,
            ServerLeaseRegistry leaseRegistry) {
        return withReadinessReapplier(
                clockMs,
                scheduler,
                config,
                restartHandler,
                readinessForwardingReapplier,
                exhaustedNotifier,
                leaseRegistry,
                Runnable::run);
    }

    public static InstanceCrashWatchdog withReadinessReapplier(
            LongSupplier clockMs,
            ScheduledExecutorService scheduler,
            Config config,
            RestartHandler restartHandler,
            ReadinessForwardingReapplier readinessForwardingReapplier,
            ExhaustedNotifier exhaustedNotifier,
            ServerLeaseRegistry leaseRegistry,
            Executor restartExecutor) {
        return new InstanceCrashWatchdog(
                clockMs,
                scheduler,
                restartExecutor,
                config,
                restartHandler,
                readinessForwardingReapplier,
                exhaustedNotifier,
                leaseRegistry);
    }

    private InstanceCrashWatchdog(
            LongSupplier clockMs,
            ScheduledExecutorService scheduler,
            Executor restartExecutor,
            Config config,
            RestartHandler restartHandler,
            ReadinessForwardingReapplier readinessForwardingReapplier,
            ExhaustedNotifier exhaustedNotifier,
            ServerLeaseRegistry leaseRegistry) {
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.restartExecutor = Objects.requireNonNull(restartExecutor, "restartExecutor");
        this.config = Objects.requireNonNull(config, "config");
        this.restartHandler = Objects.requireNonNull(restartHandler, "restartHandler");
        this.readinessForwardingReapplier = Objects.requireNonNull(
                readinessForwardingReapplier, "readinessForwardingReapplier");
        this.exhaustedNotifier = Objects.requireNonNull(exhaustedNotifier, "exhaustedNotifier");
        this.leaseRegistry = Objects.requireNonNull(leaseRegistry, "leaseRegistry");
    }

    private static ReadinessForwardingReapplier asReadinessReapplier(ForwardingReapplier legacy) {
        return instanceId -> {
            legacy.reapply(instanceId);
            return true;
        };
    }

    public static InstanceCrashWatchdog getInstance() {
        return INSTANCE;
    }

    public void configureAndroid(Context context) {
        if (context == null || !androidConfigured.compareAndSet(false, true)) {
            return;
        }
        Context appContext = context.getApplicationContext();
        this.restartHandler = instanceId -> restartOnAndroid(appContext, instanceId);
        this.readinessForwardingReapplier = instanceId -> tryReapplyForwardingRules(appContext, instanceId);
        this.exhaustedNotifier = (instanceId, status) -> postExhaustedNotification(appContext, instanceId);
    }

    public void registerLanSshRecoveryCallback(LanSshRecoveryCallback callback) {
        if (callback != null) {
            lanSshCallbacks.addIfAbsent(callback);
        }
    }

    public void unregisterLanSshRecoveryCallback(LanSshRecoveryCallback callback) {
        if (callback != null) {
            lanSshCallbacks.remove(callback);
        }
    }

    public WatchdogStatus status(String instanceId) {
        if (instanceId == null) {
            return new WatchdogStatus("", false, State.IDLE.name(), 0,
                    config.maxRetriesInWindow(), null, null);
        }
        Entry entry = entries.get(instanceId);
        if (entry == null) {
            return new WatchdogStatus(instanceId, false, State.IDLE.name(), 0,
                    config.maxRetriesInWindow(), null, null);
        }
        synchronized (entry) {
            return snapshot(entry, entry.enabled);
        }
    }

    public WatchdogStatus status(String instanceId, boolean enabled) {
        if (instanceId == null) {
            return new WatchdogStatus("", enabled, State.IDLE.name(), 0,
                    config.maxRetriesInWindow(), null, null);
        }
        Entry entry = entries.get(instanceId);
        if (entry == null) {
            return new WatchdogStatus(instanceId, enabled, State.IDLE.name(), 0,
                    config.maxRetriesInWindow(), null, null);
        }
        synchronized (entry) {
            return snapshot(entry, enabled);
        }
    }

    public void setEnabled(String instanceId, boolean enabled) {
        if (instanceId == null || instanceId.trim().isEmpty()) {
            return;
        }
        Entry entry = entryFor(instanceId);
        synchronized (entry) {
            entry.enabled = enabled;
            if (!enabled) {
                cancelPendingLocked(entry);
                entry.state = State.IDLE;
                entry.nextRetryAtMillis = null;
                leaseRegistry.unregisterWatchdogRecovery(instanceId);
            }
        }
    }

    public void reset(String instanceId) {
        if (instanceId == null) {
            return;
        }
        Entry entry = entries.get(instanceId);
        if (entry == null) {
            return;
        }
        synchronized (entry) {
            cancelPendingLocked(entry);
            entry.attemptTimestamps.clear();
            entry.attemptCount = 0;
            entry.nextRetryAtMillis = null;
            entry.lastError = null;
            entry.state = State.IDLE;
            leaseRegistry.unregisterWatchdogRecovery(instanceId);
        }
    }

    public void onExplicitStop(String instanceId) {
        reset(instanceId);
    }

    public void onRuntimeReady(String instanceId) {
        if (instanceId == null || instanceId.trim().isEmpty()) {
            return;
        }
        Entry entry = entries.get(instanceId);
        if (entry == null) {
            return;
        }
        final long stabilityGen;
        synchronized (entry) {
            if (!entry.enabled && entry.state == State.IDLE) {
                if (entry.stabilityCheck != null) {
                    entry.stabilityCheck.cancel(false);
                    entry.stabilityCheck = null;
                }
                leaseRegistry.unregisterWatchdogRecovery(instanceId);
                return;
            }
            if (entry.stabilityCheck != null) {
                entry.stabilityCheck.cancel(false);
            }
            // Increment ONLY stabilityGeneration so an in-flight executeRestart() triggered by
            // InstanceLaunchCoordinator.launch() calling onRuntimeReady() never aborts post-restart
            // forwarding reapply or LAN SSH recovery callbacks.
            stabilityGen = ++entry.stabilityGeneration;
            leaseRegistry.unregisterWatchdogRecovery(instanceId);
            entry.stabilityCheck = scheduler.schedule(
                    () -> handleStabilityHold(instanceId, stabilityGen),
                    config.stabilityResetMs(),
                    TimeUnit.MILLISECONDS);
        }
    }

    public void onSessionExited(
            String instanceId,
            PersistentTerminalSessionPool.StopIntent stopIntent,
            boolean watchdogEnabled,
            int exitCode,
            String errorDetail) {
        if (instanceId == null || instanceId.trim().isEmpty()) {
            return;
        }
        Entry entry = entryFor(instanceId);
        WatchdogStatus exhaustedStatus;
        synchronized (entry) {
            entry.enabled = watchdogEnabled;
            if (stopIntent != PersistentTerminalSessionPool.StopIntent.NONE || !watchdogEnabled) {
                cancelPendingLocked(entry);
                if (stopIntent != PersistentTerminalSessionPool.StopIntent.NONE) {
                    entry.attemptTimestamps.clear();
                    entry.attemptCount = 0;
                    entry.lastError = null;
                }
                entry.state = State.IDLE;
                entry.nextRetryAtMillis = null;
                leaseRegistry.unregisterWatchdogRecovery(instanceId);
                return;
            }
            exhaustedStatus = scheduleNextRestartLocked(
                    entry, errorDetail != null ? errorDetail : ("exitCode=" + exitCode));
        }
        if (exhaustedStatus != null) {
            dispatchExhausted(instanceId, exhaustedStatus);
        }
    }

    private WatchdogStatus scheduleNextRestartLocked(Entry entry, String errorDetail) {
        cancelPendingLocked(entry);
        long now = clockMs.getAsLong();
        pruneOldAttemptsLocked(entry, now);

        if (entry.attemptTimestamps.size() >= config.maxRetriesInWindow()) {
            entry.state = State.EXHAUSTED;
            entry.nextRetryAtMillis = null;
            entry.lastError = errorDetail;
            leaseRegistry.unregisterWatchdogRecovery(entry.instanceId);
            return snapshot(entry, true);
        }

        int attemptIndex = entry.attemptTimestamps.size();
        entry.attemptTimestamps.addLast(now);
        entry.attemptCount = entry.attemptTimestamps.size();
        long delayMs = computeBackoffDelayMs(attemptIndex);
        entry.state = State.BACKOFF_WAIT;
        entry.nextRetryAtMillis = now + delayMs;
        entry.lastError = errorDetail;
        // Hold a foreground recovery lease across the backoff and restart attempt so Android 12+
        // keeps OrchestellaForegroundService + WakeLock active and prevents OEM cgroup freeze
        // or ForegroundServiceStartNotAllowedException when restarting in the background.
        leaseRegistry.registerWatchdogRecovery(entry.instanceId);
        long restartGen = ++entry.restartGeneration;
        entry.pendingRestart = scheduler.schedule(
                () -> executeRestart(entry.instanceId, restartGen),
                delayMs,
                TimeUnit.MILLISECONDS);
        return null;
    }

    private void dispatchExhausted(String instanceId, WatchdogStatus exhaustedStatus) {
        try {
            restartExecutor.execute(() -> {
                try {
                    exhaustedNotifier.notifyExhausted(instanceId, exhaustedStatus);
                } catch (RuntimeException ignored) {
                }
            });
        } catch (RejectedExecutionException rejected) {
            Log.w(TAG, "watchdog-exhausted-notify-rejected");
        }
    }

    private void executeRestart(String instanceId, long expectedRestartGen) {
        Entry entry = entries.get(instanceId);
        if (entry == null) {
            return;
        }
        boolean defer;
        synchronized (entry) {
            if (entry.restartGeneration != expectedRestartGen
                    || !entry.enabled
                    || entry.state != State.BACKOFF_WAIT) {
                return;
            }
            if (entry.restartInFlight) {
                defer = true;
                entry.pendingRestart = null;
            } else {
                defer = false;
                entry.state = State.RESTARTING;
                entry.restartInFlight = true;
                entry.nextRetryAtMillis = null;
                entry.pendingRestart = null;
            }
        }

        if (defer) {
            long pollDelayMs = Math.max(10L, config.recoveryPollIntervalMs());
            synchronized (entry) {
                if (entry.restartGeneration == expectedRestartGen
                        && entry.enabled
                        && entry.state == State.BACKOFF_WAIT) {
                    entry.pendingRestart = scheduler.schedule(
                            () -> executeRestart(instanceId, expectedRestartGen),
                            pollDelayMs,
                            TimeUnit.MILLISECONDS);
                }
            }
            return;
        }

        try {
            restartExecutor.execute(() -> runRestartWorker(entry, instanceId, expectedRestartGen));
        } catch (RejectedExecutionException rejected) {
            WatchdogStatus exhaustedStatus = null;
            synchronized (entry) {
                entry.restartInFlight = false;
                if (entry.restartGeneration == expectedRestartGen
                        && entry.enabled
                        && entry.state == State.RESTARTING) {
                    exhaustedStatus = scheduleNextRestartLocked(entry, "restart executor busy");
                }
            }
            if (exhaustedStatus != null) {
                dispatchExhausted(instanceId, exhaustedStatus);
            }
        }
    }

    private void runRestartWorker(Entry entry, String instanceId, long expectedRestartGen) {
        WatchdogStatus exhaustedStatus = null;
        try {
            boolean succeeded = false;
            String failureMessage = null;
            try {
                succeeded = restartHandler.restart(instanceId);
                if (!succeeded) {
                    failureMessage = "restart returned false";
                }
            } catch (Exception failure) {
                succeeded = false;
                failureMessage = failure.getMessage() != null
                        ? failure.getMessage()
                        : failure.getClass().getSimpleName();
            }

            if (succeeded) {
                boolean proceed;
                synchronized (entry) {
                    proceed = entry.restartGeneration == expectedRestartGen
                            && entry.enabled
                            && entry.state == State.RESTARTING;
                }
                if (!proceed) {
                    return;
                }
                runForwardingReapplyAttempt(instanceId, expectedRestartGen, 0);
                for (LanSshRecoveryCallback callback : lanSshCallbacks) {
                    boolean callbackValid;
                    synchronized (entry) {
                        callbackValid = entry.restartGeneration == expectedRestartGen
                                && entry.enabled
                                && entry.state == State.RESTARTING;
                    }
                    if (!callbackValid) {
                        return;
                    }
                    try {
                        callback.onInstanceRestarted(instanceId);
                    } catch (RuntimeException ignored) {
                    }
                }
                boolean readyValid;
                synchronized (entry) {
                    readyValid = entry.restartGeneration == expectedRestartGen
                            && entry.enabled
                            && entry.state == State.RESTARTING;
                }
                if (readyValid) {
                    onRuntimeReady(instanceId);
                }
            } else {
                synchronized (entry) {
                    if (entry.restartGeneration == expectedRestartGen
                            && entry.enabled
                            && entry.state == State.RESTARTING) {
                        exhaustedStatus = scheduleNextRestartLocked(entry, failureMessage);
                    }
                }
            }
        } finally {
            synchronized (entry) {
                entry.restartInFlight = false;
            }
        }
        if (exhaustedStatus != null) {
            dispatchExhausted(instanceId, exhaustedStatus);
        }
    }

    private void attemptForwardingReapply(String instanceId, long expectedRestartGen, int attempt) {
        Entry entry = entries.get(instanceId);
        if (entry == null) {
            return;
        }
        synchronized (entry) {
            if (entry.restartGeneration != expectedRestartGen
                    || !entry.enabled
                    || entry.state == State.EXHAUSTED) {
                return;
            }
            entry.pendingRecovery = null;
        }
        try {
            restartExecutor.execute(() ->
                    runForwardingReapplyAttempt(instanceId, expectedRestartGen, attempt));
        } catch (RejectedExecutionException rejected) {
            scheduleForwardingRetry(entry, instanceId, expectedRestartGen, attempt + 1);
        }
    }

    private void runForwardingReapplyAttempt(String instanceId, long expectedRestartGen, int attempt) {
        Entry entry = entries.get(instanceId);
        if (entry == null) {
            return;
        }
        synchronized (entry) {
            if (entry.restartGeneration != expectedRestartGen
                    || !entry.enabled
                    || entry.state == State.EXHAUSTED) {
                return;
            }
            entry.pendingRecovery = null;
        }

        boolean applied;
        try {
            applied = readinessForwardingReapplier.tryReapply(instanceId);
        } catch (RuntimeException ignored) {
            applied = false;
        }
        if (applied || attempt >= Math.max(0, config.recoveryMaxAttempts())) {
            return;
        }
        scheduleForwardingRetry(entry, instanceId, expectedRestartGen, attempt + 1);
    }

    private void scheduleForwardingRetry(
            Entry entry, String instanceId, long expectedRestartGen, int nextAttempt) {
        if (nextAttempt > Math.max(0, config.recoveryMaxAttempts())) {
            return;
        }
        long pollDelayMs = Math.max(10L, config.recoveryPollIntervalMs());
        synchronized (entry) {
            if (entry.restartGeneration != expectedRestartGen
                    || !entry.enabled
                    || entry.state == State.EXHAUSTED) {
                return;
            }
            entry.pendingRecovery = scheduler.schedule(
                    () -> attemptForwardingReapply(instanceId, expectedRestartGen, nextAttempt),
                    pollDelayMs,
                    TimeUnit.MILLISECONDS);
        }
    }

    private void handleStabilityHold(String instanceId, long expectedStabilityGen) {
        Entry entry = entries.get(instanceId);
        if (entry == null) {
            return;
        }
        synchronized (entry) {
            if (entry.stabilityGeneration != expectedStabilityGen) {
                return;
            }
            entry.stabilityCheck = null;
            if (entry.state == State.RESTARTING || entry.state == State.BACKOFF_WAIT || entry.state == State.IDLE) {
                entry.attemptTimestamps.clear();
                entry.attemptCount = 0;
                entry.nextRetryAtMillis = null;
                entry.lastError = null;
                entry.state = State.IDLE;
            }
        }
    }

    long computeBackoffDelayMs(int attemptIndex) {
        long delay = config.initialDelayMs();
        int mult = Math.max(1, config.multiplier());
        for (int i = 0; i < attemptIndex; i++) {
            if (delay >= config.maxDelayMs()) {
                return config.maxDelayMs();
            }
            if (delay > Long.MAX_VALUE / mult) {
                return config.maxDelayMs();
            }
            delay *= mult;
        }
        return Math.min(config.maxDelayMs(), delay);
    }

    private void pruneOldAttemptsLocked(Entry entry, long now) {
        long cutoff = now - config.windowMs();
        while (!entry.attemptTimestamps.isEmpty() && entry.attemptTimestamps.peekFirst() < cutoff) {
            entry.attemptTimestamps.removeFirst();
        }
    }

    private static void cancelPendingLocked(Entry entry) {
        entry.restartGeneration++;
        entry.stabilityGeneration++;
        if (entry.pendingRestart != null) {
            entry.pendingRestart.cancel(false);
            entry.pendingRestart = null;
        }
        if (entry.pendingRecovery != null) {
            entry.pendingRecovery.cancel(false);
            entry.pendingRecovery = null;
        }
        if (entry.stabilityCheck != null) {
            entry.stabilityCheck.cancel(false);
            entry.stabilityCheck = null;
        }
    }

    private Entry entryFor(String instanceId) {
        return entries.computeIfAbsent(instanceId, Entry::new);
    }

    private WatchdogStatus snapshot(Entry entry, boolean enabled) {
        return new WatchdogStatus(
                entry.instanceId,
                enabled,
                entry.state.name(),
                entry.attemptCount,
                config.maxRetriesInWindow(),
                entry.nextRetryAtMillis,
                entry.lastError);
    }

    private static boolean restartOnAndroid(Context appContext, String instanceId) throws IOException {
        File instancesDir = new File(appContext.getFilesDir(), "instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(instancesDir.toPath());
        InstanceLifecycle.Instance instance = store.load(instanceId);
        if (instance == null) {
            return false;
        }
        SettingsManager settings = new SettingsManager(appContext);
        AndroidLaunchBindings bindings = new AndroidLaunchBindings(
                appContext, store, settings, () -> null);
        InstanceLaunchCoordinator coordinator = bindings.coordinator(new HeadlessWatchdogLaunchUi());
        InstanceLaunchCoordinator.LaunchOutcome outcome = coordinator.launch(instance);
        if (outcome instanceof InstanceLaunchCoordinator.LaunchOutcome.Launched launched) {
            HeadlessGuestControl.start(launched);
        }
        return outcome instanceof InstanceLaunchCoordinator.LaunchOutcome.Launched
                || outcome == InstanceLaunchCoordinator.LaunchOutcome.Attached.INSTANCE;
    }

    private static boolean tryReapplyForwardingRules(Context appContext, String instanceId) {
        try {
            ExecutionSession session = ExecutionSessionRegistry.get(instanceId);
            if (session == null) {
                return false;
            }
            if (ExecutionSessionRegistry.stopIntent(instanceId, session)
                    != PersistentTerminalSessionPool.StopIntent.NONE) {
                return true;
            }
            PortForwardingEngine.Live engine = session.portForwardingEngine();
            if (engine == null || !engine.isRunning()) {
                return false;
            }
            if (engine instanceof UmlPasstNetwork umlNet && umlNet.loopbackEpoch() <= 0L) {
                return false;
            }
            PortForwardingManager manager = PortForwardingManager.forInstance(
                    instanceId, appContext.getFilesDir().toPath().resolve("network"));
            boolean allApplied = true;
            // Editing a rule takes the manager lock before the engine lock. Keep that order
            // and let the manager re-read the saved target before opening any listener.
            engine.refresh();
            for (PortForwardingRule rule : manager.listRules()) {
                if (ExecutionSessionRegistry.get(instanceId) != session ||
                        ExecutionSessionRegistry.stopIntent(instanceId, session)
                                != PersistentTerminalSessionPool.StopIntent.NONE) return true;
                // A reboot never carries the user's current-network grant across sessions.
                // applyRule checks the scope again under the manager lock after concurrent edits.
                if (!rule.isLanExposed() && engine.supportsRule(rule) && !engine.isApplied(rule)) {
                    try {
                        manager.applyRule(rule.id(), engine);
                    } catch (IOException ignored) {
                        allApplied = false;
                    }
                }
            }
            return allApplied;
        } catch (IOException | RuntimeException failure) {
            Log.w(TAG, "watchdog-reapply-forwards-failed type=" + failure.getClass().getSimpleName());
            return false;
        }
    }

    private static void postExhaustedNotification(Context appContext, String instanceId) {
        try {
            NotificationManager nm = appContext.getSystemService(NotificationManager.class);
            if (nm == null) {
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel channel = new NotificationChannel(
                        ALERT_CHANNEL_ID,
                        "实例崩溃看门狗告警",
                        NotificationManager.IMPORTANCE_HIGH);
                channel.setDescription("当实例连续崩溃达到恢复重试上限时发出告警");
                nm.createNotificationChannel(channel);
            }
            Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(appContext, ALERT_CHANNEL_ID)
                    : new Notification.Builder(appContext);
            Notification notification = builder
                    .setContentTitle("实例崩溃恢复已达到上限")
                    .setContentText("实例已停止自动重启，请检查日志后手动恢复")
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setAutoCancel(true)
                    .build();
            int notifId = ALERT_NOTIFICATION_BASE_ID + Math.floorMod(instanceId.hashCode(), 1000);
            nm.notify(notifId, notification);
        } catch (RuntimeException ignored) {
        }
    }

    private static final class HeadlessWatchdogLaunchUi implements InstanceLaunchCoordinator.LaunchUi {
        @Override public void runOnUi(Runnable update) { update.run(); }
        @Override public void resetCreateButtons() {}
        @Override public void showStatus(String message) {}
        @Override public void showAttached(InstanceLifecycle.Instance instance) {}
        @Override public void showLaunchBusyStatus() {}
        @Override public void showLaunchSuccess(InstanceLaunchCoordinator.LaunchNavigation navigation) {}
        @Override public void surfaceLaunchFailure(String message) {}
        @Override public void showInstances() {}
    }
}
