package io.github.nyzeep.orchestella;

import android.content.Context;
import android.util.Log;
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * Coordinates headless sequential boot auto-start for instances with
 * {@link InstanceLifecycle.Instance#bootAutoStart()} enabled when
 * {@link SettingsManager#isBootAutoStartEnabled()} is {@code true}.
 */
public final class BootAutoStartCoordinator {
    private static final String TAG = "OrchestellaBootAutoStart";
    public static final long DEFAULT_STAGGER_MS = 2_000L;

    public enum Status {
        LAUNCHED,
        PARTIAL_FAILURE,
        FAILED,
        NONE_CONFIGURED,
        DISABLED
    }

    public record Outcome(
            Status status,
            int eligibleCount,
            int launchedCount,
            int failedCount,
            String message) {}

    @FunctionalInterface
    public interface InstanceStarter {
        boolean start(InstanceLifecycle.Instance instance);
    }

    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private static volatile String lastDiagnosticMessage = "";

    private final InstanceLifecycle.Store store;
    private final BooleanSupplier bootAutoStartEnabled;
    private final Runnable orphanReconciler;
    private final InstanceStarter starter;
    private final ServerLeaseRegistry leaseRegistry;
    private final BatteryPolicy batteryPolicy;
    private final long staggerMs;
    private final Sleeper sleeper;

    public BootAutoStartCoordinator(
            InstanceLifecycle.Store store,
            BooleanSupplier bootAutoStartEnabled,
            Runnable orphanReconciler,
            InstanceStarter starter,
            ServerLeaseRegistry leaseRegistry,
            BatteryPolicy batteryPolicy,
            long staggerMs,
            Sleeper sleeper) {
        this.store = Objects.requireNonNull(store, "store");
        this.bootAutoStartEnabled = Objects.requireNonNull(bootAutoStartEnabled, "bootAutoStartEnabled");
        this.orphanReconciler = orphanReconciler != null ? orphanReconciler : () -> {};
        this.starter = Objects.requireNonNull(starter, "starter");
        this.leaseRegistry = leaseRegistry != null ? leaseRegistry : ServerLeaseRegistry.getInstance();
        this.batteryPolicy = batteryPolicy != null ? batteryPolicy : BatteryPolicy.BALANCED;
        this.staggerMs = Math.max(0L, staggerMs);
        this.sleeper = sleeper != null ? sleeper : Thread::sleep;
    }

    public static BootAutoStartCoordinator forAndroid(Context context) throws IOException {
        Context appContext = Objects.requireNonNull(context, "context").getApplicationContext();
        SettingsManager settings = new SettingsManager(appContext);
        File instancesDir = new File(appContext.getFilesDir(), "instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(instancesDir.toPath());
        AndroidLaunchBindings bindings = new AndroidLaunchBindings(
                appContext, store, settings, () -> null);
        InstanceLaunchCoordinator coordinator = bindings.coordinator(new HeadlessLaunchUi());
        return new BootAutoStartCoordinator(
                store,
                settings::isBootAutoStartEnabled,
                bindings::reconcileOrphanInstances,
                instance -> {
                    InstanceLaunchCoordinator.LaunchOutcome outcome = coordinator.launch(instance);
                    if (outcome instanceof InstanceLaunchCoordinator.LaunchOutcome.Launched launched) {
                        HeadlessGuestControl.start(launched);
                    }
                    return outcome instanceof InstanceLaunchCoordinator.LaunchOutcome.Launched
                            || outcome == InstanceLaunchCoordinator.LaunchOutcome.Attached.INSTANCE;
                },
                ServerLeaseRegistry.getInstance(),
                settings.getBatteryPolicy(),
                DEFAULT_STAGGER_MS,
                Thread::sleep);
    }

    public static String lastStatusMessage() {
        return lastDiagnosticMessage;
    }

    static void recordDiagnostic(String message) {
        lastDiagnosticMessage = message != null ? message : "";
    }

    public Outcome run() {
        if (!bootAutoStartEnabled.getAsBoolean()) {
            recordDiagnostic("boot auto-start disabled");
            return new Outcome(Status.DISABLED, 0, 0, 0, lastDiagnosticMessage);
        }

        orphanReconciler.run();

        List<InstanceLifecycle.Instance> eligible = new ArrayList<>();
        try {
            for (InstanceLifecycle.Instance instance : store.list()) {
                if (instance.bootAutoStart()) {
                    eligible.add(instance);
                }
            }
        } catch (IOException | RuntimeException failure) {
            String msg = "failed to scan auto-start instances: " + failure.getClass().getSimpleName();
            recordDiagnostic(msg);
            return new Outcome(Status.FAILED, 0, 0, 0, msg);
        }

        if (eligible.isEmpty()) {
            recordDiagnostic("no auto-start instances configured");
            return new Outcome(Status.NONE_CONFIGURED, 0, 0, 0, lastDiagnosticMessage);
        }

        int launched = 0;
        int failed = 0;
        for (int i = 0; i < eligible.size(); i++) {
            if (i > 0 && staggerMs > 0L) {
                try {
                    sleeper.sleep(staggerMs);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    failed += eligible.size() - i;
                    break;
                }
            }
            InstanceLifecycle.Instance instance = eligible.get(i);
            boolean started = false;
            try {
                started = starter.start(instance);
            } catch (RuntimeException ignored) {
                started = false;
            }
            if (started) {
                launched++;
                ExecutionSession session = ExecutionSessionRegistry.get(instance.id());
                String generation = session != null
                        ? ExecutionSessionRegistry.generation(instance.id(), session)
                        : null;
                if (session != null && generation != null) {
                    leaseRegistry.registerVmInstance(instance.id(), generation, batteryPolicy);
                }
            } else {
                failed++;
            }
        }

        Status status;
        if (failed == 0 && launched == eligible.size()) {
            status = Status.LAUNCHED;
        } else if (launched > 0) {
            status = Status.PARTIAL_FAILURE;
        } else {
            status = Status.FAILED;
        }
        String msg = "boot auto-start completed: launched=" + launched + " failed=" + failed;
        recordDiagnostic(msg);
        return new Outcome(status, eligible.size(), launched, failed, msg);
    }

    private static final class HeadlessLaunchUi implements InstanceLaunchCoordinator.LaunchUi {
        @Override public void runOnUi(Runnable update) { update.run(); }
        @Override public void resetCreateButtons() {}
        @Override public void showStatus(String message) {
            Log.i(TAG, "status=" + message);
        }
        @Override public void showAttached(InstanceLifecycle.Instance instance) {}
        @Override public void showLaunchBusyStatus() {}
        @Override public void showLaunchSuccess(InstanceLaunchCoordinator.LaunchNavigation navigation) {}
        @Override public void surfaceLaunchFailure(String message) {
            Log.w(TAG, "launch-failed: " + message);
        }
        @Override public void showInstances() {}
    }
}
