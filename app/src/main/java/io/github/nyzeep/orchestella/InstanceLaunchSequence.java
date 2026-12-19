package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.RuntimeProcessSupervisor.StopResult;
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle;
import java.io.IOException;

/**
 * Host-side launch lifecycle sequencing for one instance. The Full Linux
 * contract v0 only allows CREATED -> PROVISIONING -> STOPPED -> RUNNING ->
 * STOPPED, so a launch must drive the provisioning record before the RUNNING
 * transition, and an observed guest exit may only record RUNNING -> STOPPED.
 */
public final class InstanceLaunchSequence {
    private InstanceLaunchSequence() {}

    /**
     * Drives the normal pre-launch transitions: first boot records CREATED ->
     * PROVISIONING -> STOPPED (host-side provisioning of verified inputs), then
     * every boot takes the single RUNNING slot via STOPPED -> RUNNING.
     */
    public static void beforeLaunch(InstanceLifecycle.Controller controller,
            InstanceLifecycle.Instance instance) throws IOException {
        beforeLaunch(controller, instance, InstanceLifecycle.ConcurrencyPolicy.SINGLE_RUNNING_INSTANCE);
    }

    /**
     * Drives pre-launch transitions under the caller's explicit concurrency policy (ADR-0016).
     */
    public static void beforeLaunch(InstanceLifecycle.Controller controller,
            InstanceLifecycle.Instance instance,
            InstanceLifecycle.ConcurrencyPolicy concurrencyPolicy) throws IOException {
        if (instance.state() == InstanceLifecycle.State.CREATED) {
            controller.beginProvisioning(instance.id());
            controller.completeProvisioning(instance.id());
        }
        if (instance.state() == InstanceLifecycle.State.CRASHED
                || instance.state() == InstanceLifecycle.State.INTERRUPTED) {
            controller.coldRestore(instance.id(), concurrencyPolicy);
        } else {
            controller.start(instance.id(), concurrencyPolicy);
        }
    }

    public enum ExitStatus { NORMAL, CRASHED, WAIT_FAILED, STOP_UNCONFIRMED, STALE }

    /** Bounded window granted to the supervisor after the guest process exited. */
    private static final long EXIT_STOP_GRACE_MS = 3000L;

    /** Result of the registered owner's wait, consumed by the existing foreground/UI adapter. */
    public static final class ExitResult {
        private final ExitStatus status;
        private final int exitCode;
        private final PersistentTerminalSessionPool.StopIntent stopIntent;

        ExitResult(ExitStatus status, int exitCode) {
            this(status, exitCode, PersistentTerminalSessionPool.StopIntent.NONE);
        }

        ExitResult(ExitStatus status, int exitCode, PersistentTerminalSessionPool.StopIntent stopIntent) {
            this.status = status;
            this.exitCode = exitCode;
            this.stopIntent = stopIntent != null
                    ? stopIntent
                    : PersistentTerminalSessionPool.StopIntent.NONE;
        }

        public ExitStatus status() { return status; }
        public int exitCode() { return exitCode; }
        public PersistentTerminalSessionPool.StopIntent stopIntent() { return stopIntent; }
    }

    /** Public watcher seam used by MainActivity; terminal I/O remains in the single pool pump. */
    public static ExitResult awaitGuestExit(InstanceLifecycle.Controller controller, String instanceId,
            ExecutionSession session, Runnable onConfirmedExit) throws IOException {
        final String generation = ExecutionSessionRegistry.generation(instanceId, session);
        if (generation == null) {
            // Ticket 27: a superseded generation's trace is cancelled, never
            // revived; the newer generation's own trace is unaffected.
            cancelStageTrace(session);
            return new ExitResult(ExitStatus.STALE, -1);
        }
        final int exitCode;
        try {
            exitCode = session.waitFor();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new ExitResult(ExitStatus.WAIT_FAILED, -1);
        } catch (Exception failure) {
            // A failed observer has no evidence that the VM stopped. Keep its owner,
            // foreground binding and metadata, and report only the typed failure.
            return new ExitResult(ExitStatus.WAIT_FAILED, -1);
        }
        // Gateway release must be confirmed before metadata can become STOPPED or a
        // restart can reuse the fixed port. UNCONFIRMED keeps the owner and state.
        if (stopAfterExit(session) == StopResult.UNCONFIRMED) {
            return new ExitResult(ExitStatus.STOP_UNCONFIRMED, exitCode);
        }
        final boolean[] normal = {exitCode == 0};
        final PersistentTerminalSessionPool.StopIntent[] stopIntentBox = {
                PersistentTerminalSessionPool.StopIntent.NONE
        };
        boolean completed = ExecutionSessionRegistry.completeExit(instanceId, session, () -> {
            PersistentTerminalSessionPool.StopIntent intent =
                    ExecutionSessionRegistry.stopIntent(instanceId, session);
            stopIntentBox[0] = intent;
            normal[0] |= intent == PersistentTerminalSessionPool.StopIntent.FORCE;
            if (normal[0]) afterGuestExit(controller, instanceId);
            else controller.recordCrash(instanceId, exitCode, null, "Virtual machine exited unexpectedly");
            InstanceLaunchGuard.end(instanceId, generation);
        });
        // Notification delivery may fail on Android. The confirmed owner has already
        // been retired; its generation still guards a delayed STOP intent.
        if (completed) onConfirmedExit.run();
        else cancelStageTrace(session);
        return new ExitResult(!completed ? ExitStatus.STALE
                : normal[0] ? ExitStatus.NORMAL : ExitStatus.CRASHED, exitCode, stopIntentBox[0]);
    }

    /** Observation only: a late, superseded trace is cancelled, not completed. */
    private static void cancelStageTrace(ExecutionSession session) {
        LaunchStageObserver trace = session.launchStageObserver();
        if (trace != null) trace.onCancel();
    }

    private static StopResult stopAfterExit(ExecutionSession session) {
        if (session instanceof RuntimeOwnedSession owned) {
            return owned.stopRuntime(EXIT_STOP_GRACE_MS);
        }
        // A session that cannot be stopped or observed is not evidence of a
        // confirmed stop. Keep its owner and RUNNING metadata (ADR-0021).
        return StopResult.UNCONFIRMED;
    }

    /**
     * Only an unregistered failed launch may release its own running slot.
     *
     * <p>Freshness is decided by the launch guard's latest generation and the
     * session registry, not by a pool-wide monitor: the pool's per-instance
     * transition lock is the only lock that serializes ownership changes, and
     * taking the singleton monitor here would not exclude it. When cleanup
     * reported {@link StopResult#UNCONFIRMED}, the runtime may still be alive;
     * keep the RUNNING metadata, launch guard, foreground binding and any
     * port/disk reservation (ADR-0020) instead of recording a crash.
     */
    public static boolean afterLaunchFailure(InstanceLifecycle.Controller controller, String instanceId,
            String generation, boolean enteredRunning, StopResult cleanupResult,
            Runnable stopForeground) throws IOException {
        if (!InstanceLaunchGuard.isLatest(instanceId, generation)
                || ExecutionSessionRegistry.get(instanceId) != null) return false;
        if (enteredRunning && cleanupResult == StopResult.UNCONFIRMED) return false;
        if (enteredRunning) controller.recordCrash(instanceId, -1, null, "Launch failed before VM owner registration");
        InstanceLaunchGuard.end(instanceId, generation);
        stopForeground.run();
        return true;
    }

    /**
     * Reverts a pre-spawn admission refusal (before any guest process or disk state was created):
     * transitions {@code RUNNING -> STOPPED} cleanly without recording a crash.
     */
    public static boolean afterPrelaunchRefusal(InstanceLifecycle.Controller controller, String instanceId,
            String generation, boolean enteredRunning, Runnable stopForeground) throws IOException {
        if (!InstanceLaunchGuard.isLatest(instanceId, generation)
                || ExecutionSessionRegistry.get(instanceId) != null) return false;
        if (enteredRunning) controller.recordNormalGuestStop(instanceId);
        InstanceLaunchGuard.end(instanceId, generation);
        stopForeground.run();
        return true;
    }

    /** Records an observed normal guest-initiated stop: RUNNING -> STOPPED. */
    public static void afterGuestExit(InstanceLifecycle.Controller controller, String instanceId)
            throws IOException {
        controller.recordNormalGuestStop(instanceId);
    }
}
