package io.github.nyzeep.orchestella.runtime.engineuml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Isolated lifecycle supervisor for the out-of-process Vulkan host service
 * ({@code libuml_vk_host.so}) attached to one UML instance generation.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Isolated subprocess preflight probing — never {@code dlopen}s {@code libvulkan.so} inside
 *       the JVM process and never blocks instance launch when hardware acceleration is absent.</li>
 *   <li>Per-instance, per-generation private {@code 0700} endpoint directories with {@code 0600}
 *       {@code gpu.token} files; authentication tokens never appear in CLI arguments or process
 *       environment.</li>
 *   <li>Non-blocking stderr draining (capped 4 KiB tail) so child processes cannot deadlock on
 *       pipe buffers.</li>
 *   <li>Self-healing crash isolation: unexpected exits while {@link State#RUNNING} atomically
 *       transition to {@link State#FALLBACK}, wipe credentials, clean endpoint files, and emit a
 *       human-readable diagnostic event without disturbing the host process.</li>
 *   <li>Fail-closed {@link #stop(long)} confirmation mirroring {@link UmlRuntimeSupervisor}:
 *       never holds the state lock across blocking process waits, and stubborn un-reaped processes
 *       remain tracked and return {@link StopResult#UNCONFIRMED} with accurate
 *       {@link #residualProcessCount()}.</li>
 * </ul>
 */
public final class UmlGpuBackendSupervisor {
    public static final long DEFAULT_FORCE_WAIT_MS = 2_000L;
    private static final long READY_POLL_INTERVAL_MS = 10L;
    private static final int MAX_STDERR_TAIL_BYTES = 4096;
    private static final int MAX_STDERR_SNIPPET_CHARS = 512;
    private static final long STDERR_DRAIN_JOIN_MS = 50L;

    public enum State {
        IDLE,
        STARTING,
        RUNNING,
        FALLBACK,
        UNAVAILABLE,
        STOPPED
    }

    public enum StopResult {
        CONFIRMED,
        UNCONFIRMED,
        ALREADY_STOPPED
    }

    public record GpuDiagnosticEvent(
            String instanceId,
            String launchGeneration,
            State state,
            int exitCode,
            boolean unexpectedExit,
            String code,
            String userMessage,
            String detail) {
        public GpuDiagnosticEvent {
            instanceId = instanceId != null ? instanceId : "";
            launchGeneration = launchGeneration != null ? launchGeneration : "";
            state = Objects.requireNonNull(state, "state");
            code = code != null ? code : "";
            userMessage = userMessage != null ? userMessage : "";
            detail = detail != null ? detail : "";
        }
    }

    @FunctionalInterface
    public interface DiagnosticListener {
        void onEvent(GpuDiagnosticEvent event);
    }

    public record StartRequest(
            String instanceId,
            String launchGeneration,
            Path runtimeDir,
            Path hostBinaryPath,
            int listenPort,
            String authTokenHex,
            UmlGpuQuotaPolicy quotaPolicy,
            boolean enableHostfsBulk,
            long readyTimeoutMs,
            long preflightTimeoutMs,
            Path compositeSocketPath) {
        /** Legacy 10-argument constructor preserving binary/source compatibility. */
        public StartRequest(
                String instanceId,
                String launchGeneration,
                Path runtimeDir,
                Path hostBinaryPath,
                int listenPort,
                String authTokenHex,
                UmlGpuQuotaPolicy quotaPolicy,
                boolean enableHostfsBulk,
                long readyTimeoutMs,
                long preflightTimeoutMs) {
            this(
                    instanceId,
                    launchGeneration,
                    runtimeDir,
                    hostBinaryPath,
                    listenPort,
                    authTokenHex,
                    quotaPolicy,
                    enableHostfsBulk,
                    readyTimeoutMs,
                    preflightTimeoutMs,
                    null);
        }
    }

    public record StartOutcome(
            State state,
            int listenPort,
            long daemonPid,
            UmlGpuPreflightResult preflight,
            UmlGpuEndpointLayout.EndpointPaths endpointPaths,
            String diagnosticReason) {
        public StartOutcome {
            state = Objects.requireNonNull(state, "state");
            diagnosticReason = diagnosticReason != null ? diagnosticReason : "";
        }
    }

    public record StopEvidence(
            StopResult result,
            String stage,
            long pid,
            int exitCode,
            boolean reaped,
            boolean forced,
            boolean endpointCleaned,
            int residualProcessCount) {
        public StopEvidence {
            result = Objects.requireNonNull(result, "result");
            stage = Objects.requireNonNull(stage, "stage");
            residualProcessCount = Math.max(0, residualProcessCount);
        }
    }

    private final UmlGpuProcessFactory processFactory;
    private final DiagnosticListener diagnosticListener;
    private final long forceWaitMs;
    private final long maxVramQuotaBytes;

    /** Short-held lock protecting state snapshots and transitions (never held across blocking waits). */
    private final Object lock = new Object();
    /** Serializes concurrent {@link #stop(long)} invocations without blocking state readers. */
    private final Object stopLock = new Object();

    private final AtomicInteger activeProcessCount = new AtomicInteger(0);
    private final AtomicBoolean stopRequested = new AtomicBoolean(false);

    private State state = State.IDLE;
    private TrackedProcess activeDaemon;
    private UmlGpuEndpointLayout.EndpointPaths activeEndpointPaths;
    private Thread watcherThread;
    private String activeInstanceId = "";
    private String activeLaunchGeneration = "";
    private long lastDaemonPid = -1L;
    private int lastDaemonExitCode = -1;
    private boolean forcedStopUsed;
    private StartOutcome lastStartOutcome;
    private StopEvidence lastStopEvidence;

    public UmlGpuBackendSupervisor(
            UmlGpuProcessFactory processFactory, DiagnosticListener diagnosticListener) {
        this(
                processFactory,
                diagnosticListener,
                DEFAULT_FORCE_WAIT_MS,
                UmlGpuQuotaPolicy.MAX_CONFIGURABLE_VRAM_QUOTA_BYTES);
    }

    public UmlGpuBackendSupervisor(
            UmlGpuProcessFactory processFactory,
            DiagnosticListener diagnosticListener,
            long forceWaitMs) {
        this(
                processFactory,
                diagnosticListener,
                forceWaitMs,
                UmlGpuQuotaPolicy.MAX_CONFIGURABLE_VRAM_QUOTA_BYTES);
    }

    public UmlGpuBackendSupervisor(
            UmlGpuProcessFactory processFactory,
            DiagnosticListener diagnosticListener,
            long forceWaitMs,
            long maxVramQuotaBytes) {
        this.processFactory = Objects.requireNonNull(processFactory, "processFactory");
        this.diagnosticListener = diagnosticListener;
        this.forceWaitMs = Math.max(0L, forceWaitMs);
        this.maxVramQuotaBytes =
                maxVramQuotaBytes > 0L
                        ? Math.min(
                                maxVramQuotaBytes,
                                UmlGpuQuotaPolicy.MAX_CONFIGURABLE_VRAM_QUOTA_BYTES)
                        : UmlGpuQuotaPolicy.MAX_CONFIGURABLE_VRAM_QUOTA_BYTES;
    }

    public State state() {
        synchronized (lock) {
            return state;
        }
    }

    /** Current count of live/un-reaped GPU subprocesses (probe + service). */
    public int residualProcessCount() {
        return activeProcessCount.get();
    }

    public StartOutcome lastStartOutcome() {
        synchronized (lock) {
            return lastStartOutcome;
        }
    }

    public StopEvidence lastStopEvidence() {
        synchronized (lock) {
            return lastStopEvidence;
        }
    }

    /** Package-private test hook for verifying watcher interruption semantics. */
    Thread activeWatcherThreadForTest() {
        synchronized (lock) {
            return watcherThread;
        }
    }

    /** Convenience overload running isolated preflight for {@code request}. */
    public UmlGpuPreflightResult preflight(StartRequest request) {
        if (request == null) {
            return UmlGpuPreflightResult.unavailable("GPU start request is null");
        }
        return preflight(
                request.hostBinaryPath(),
                request.runtimeDir(),
                request.instanceId(),
                request.launchGeneration(),
                request.quotaPolicy(),
                request.preflightTimeoutMs());
    }

    /**
     * Runs an isolated {@code libuml_vk_host.so --probe} subprocess. Never throws uncaught
     * exceptions and always attempts to reap the probe process before returning.
     */
    public UmlGpuPreflightResult preflight(
            Path hostBinaryPath,
            Path runtimeDir,
            String instanceId,
            String launchGeneration,
            UmlGpuQuotaPolicy quotaPolicy,
            long timeoutMs) {
        long startedNs = System.nanoTime();
        UmlGpuEndpointLayout.EndpointPaths probePaths = null;
        boolean createdProbeDir = false;
        try {
            if (quotaPolicy == null) {
                return UmlGpuPreflightResult.unavailable("GPU quota policy is missing");
            }
            if (hostBinaryPath == null
                    || !Files.exists(hostBinaryPath)
                    || !Files.isRegularFile(hostBinaryPath)
                    || !Files.isExecutable(hostBinaryPath)) {
                return UmlGpuPreflightResult.unavailable(
                        "GPU host binary is missing or not executable: " + hostBinaryPath);
            }

            UmlGpuEndpointLayout.EndpointPaths resolved =
                    UmlGpuEndpointLayout.resolve(runtimeDir, instanceId, launchGeneration);
            boolean existedBefore = Files.exists(resolved.endpointDir());
            probePaths =
                    UmlGpuEndpointLayout.prepareProbeDirectory(
                            runtimeDir, instanceId, launchGeneration);
            createdProbeDir = !existedBefore;
            Files.deleteIfExists(probePaths.probeOutFile());

            List<String> argv =
                    List.of(
                            hostBinaryPath.toString(),
                            "--probe",
                            "--probe-out",
                            probePaths.probeOutFile().toString(),
                            "--quota-bytes",
                            Long.toString(quotaPolicy.vramQuotaBytes()));
            Map<String, String> env = Map.of("TMPDIR", probePaths.endpointDir().toString());

            TrackedProcess probe = spawnTracked(argv, env, probePaths.endpointDir());
            long boundedTimeoutMs = Math.max(1L, timeoutMs);
            boolean exited = awaitProcessExit(probe.handle, boundedTimeoutMs);
            if (!exited) {
                reapTrackedProcess(probe, Math.min(100L, forceWaitMs));
                long elapsedMs = elapsedMillis(startedNs);
                if (probe.isReaped()) {
                    cleanupProbeArtifacts(probePaths, createdProbeDir);
                }
                return UmlGpuPreflightResult.unavailable(
                        "GPU preflight probe timed out after " + boundedTimeoutMs + "ms",
                        elapsedMs);
            }

            if (!probe.handle.isAlive()) {
                probe.markReaped(activeProcessCount);
            }
            int exitCode = readExitCodeSafe(probe.handle);
            long elapsedMs = elapsedMillis(startedNs);
            if (exitCode != 0) {
                String stderr = probe.stderrTail();
                cleanupProbeArtifacts(probePaths, createdProbeDir);
                String reason =
                        "GPU preflight probe exited with code "
                                + exitCode
                                + (stderr.isEmpty() ? "" : ": " + stderr);
                return UmlGpuPreflightResult.unavailable(reason, elapsedMs);
            }

            if (!Files.isRegularFile(probePaths.probeOutFile())) {
                cleanupProbeArtifacts(probePaths, createdProbeDir);
                return UmlGpuPreflightResult.unavailable(
                        "GPU preflight probe did not produce output file", elapsedMs);
            }

            String json =
                    new String(
                            Files.readAllBytes(probePaths.probeOutFile()),
                            StandardCharsets.UTF_8);
            UmlGpuPreflightResult parsed = UmlGpuPreflightResult.fromProbeJson(json);
            if (parsed.probeLatencyMs() == 0L && elapsedMs > 0L) {
                parsed =
                        new UmlGpuPreflightResult(
                                parsed.available(),
                                parsed.tier(),
                                parsed.deviceName(),
                                parsed.instanceApiVersion(),
                                parsed.deviceApiVersion(),
                                parsed.deviceType(),
                                parsed.quotaBytes(),
                                elapsedMs,
                                parsed.renderSmokePassed(),
                                parsed.missingCapabilities(),
                                parsed.diagnosticReason());
            }
            cleanupProbeArtifacts(probePaths, !parsed.available() && createdProbeDir);
            return parsed;
        } catch (Exception failure) {
            cleanupProbeArtifacts(probePaths, createdProbeDir);
            String msg = failure.getMessage();
            return UmlGpuPreflightResult.unavailable(
                    "GPU preflight failed" + (msg != null && !msg.isBlank() ? ": " + msg : ""),
                    elapsedMillis(startedNs));
        }
    }

    /**
     * Validates inputs, executes isolated preflight, prepares private endpoint layout, spawns the
     * isolated GPU acceleration service, and awaits readiness.
     */
    public StartOutcome start(StartRequest request) {
        return start(request, null);
    }

    /**
     * Starts the isolated GPU acceleration service using an optional pre-verified preflight result
     * (runs isolated preflight automatically when {@code preVerifiedPreflight} is {@code null}).
     */
    public StartOutcome start(StartRequest request, UmlGpuPreflightResult preVerifiedPreflight) {
        String validationError = validateStartRequest(request);
        if (validationError != null) {
            UmlGpuPreflightResult unavailable = UmlGpuPreflightResult.unavailable(validationError);
            StartOutcome outcome =
                    new StartOutcome(State.UNAVAILABLE, 0, -1L, unavailable, null, validationError);
            String instId =
                    request != null && request.instanceId() != null ? request.instanceId() : "";
            String gen =
                    request != null && request.launchGeneration() != null
                            ? request.launchGeneration()
                            : "";
            synchronized (lock) {
                if (state != State.STARTING && state != State.RUNNING && activeDaemon == null) {
                    state = State.UNAVAILABLE;
                    activeInstanceId = instId;
                    activeLaunchGeneration = gen;
                    lastStartOutcome = outcome;
                }
            }
            emitDiagnostic(
                    new GpuDiagnosticEvent(
                            instId,
                            gen,
                            State.UNAVAILABLE,
                            -1,
                            false,
                            "GPU_INVALID_REQUEST",
                            "GPU acceleration configuration was rejected; using software rendering.",
                            validationError));
            return outcome;
        }

        State busyState = null;
        boolean residualActive = false;
        synchronized (lock) {
            if (state == State.STARTING || state == State.RUNNING) {
                busyState = state;
            } else if (activeDaemon != null) {
                busyState = state;
                residualActive = true;
            } else {
                stopRequested.set(false);
                forcedStopUsed = false;
                activeInstanceId = request.instanceId().trim();
                activeLaunchGeneration = request.launchGeneration().trim();
                state = State.STARTING;
            }
        }
        if (busyState != null) {
            String reason =
                    residualActive
                            ? "Concurrent GPU start rejected: previous un-reaped GPU process is still active"
                            : "Concurrent GPU start rejected: supervisor state is " + busyState;
            UmlGpuPreflightResult unavailable = UmlGpuPreflightResult.unavailable(reason);
            emitDiagnostic(
                    new GpuDiagnosticEvent(
                            request.instanceId(),
                            request.launchGeneration(),
                            busyState,
                            -1,
                            false,
                            "GPU_START_REJECTED_BUSY",
                            "GPU acceleration service is already starting or running.",
                            reason));
            return new StartOutcome(State.UNAVAILABLE, 0, -1L, unavailable, null, reason);
        }

        UmlGpuPreflightResult preflightResult =
                preVerifiedPreflight != null ? preVerifiedPreflight : preflight(request);
        if (stopRequested.get()) {
            return handleStartCancelled(preflightResult);
        }
        if (!preflightResult.available()) {
            UmlGpuEndpointLayout.EndpointPaths resolved =
                    UmlGpuEndpointLayout.resolve(
                            request.runtimeDir(),
                            request.instanceId(),
                            request.launchGeneration());
            UmlGpuEndpointLayout.cleanup(resolved);
            StartOutcome outcome =
                    new StartOutcome(
                            State.UNAVAILABLE,
                            0,
                            -1L,
                            preflightResult,
                            null,
                            preflightResult.diagnosticReason());
            synchronized (lock) {
                state = State.UNAVAILABLE;
                lastStartOutcome = outcome;
            }
            emitDiagnostic(
                    new GpuDiagnosticEvent(
                            request.instanceId(),
                            request.launchGeneration(),
                            State.UNAVAILABLE,
                            -1,
                            false,
                            "GPU_PREFLIGHT_UNAVAILABLE",
                            "Hardware GPU acceleration is unavailable on this device; running in software mode.",
                            preflightResult.diagnosticReason()));
            return outcome;
        }

        UmlGpuEndpointLayout.EndpointPaths endpointPaths;
        try {
            endpointPaths =
                    UmlGpuEndpointLayout.prepare(
                            request.runtimeDir(),
                            request.instanceId(),
                            request.launchGeneration(),
                            request.authTokenHex());
            Files.deleteIfExists(endpointPaths.readyFile());
            Files.deleteIfExists(endpointPaths.probeOutFile());
        } catch (IOException ioFailure) {
            String reason =
                    "Failed to prepare private GPU endpoint directory: " + ioFailure.getMessage();
            return failStartToFallback(
                    request, preflightResult, null, -1, false, "GPU_ENDPOINT_PREPARE_FAILED", reason);
        }

        List<String> argv = buildDaemonArgv(request, endpointPaths);
        Map<String, String> env = Map.of("TMPDIR", endpointPaths.endpointDir().toString());

        TrackedProcess daemon;
        try {
            daemon = spawnTracked(argv, env, endpointPaths.endpointDir());
        } catch (IOException | RuntimeException spawnFailure) {
            UmlGpuEndpointLayout.cleanup(endpointPaths);
            String reason =
                    "Failed to spawn GPU acceleration process: " + spawnFailure.getMessage();
            return failStartToFallback(
                    request, preflightResult, null, -1, false, "GPU_SPAWN_FAILED", reason);
        }

        synchronized (lock) {
            activeDaemon = daemon;
            activeEndpointPaths = endpointPaths;
            lastDaemonPid = daemon.handle.pid();
        }

        ReadyCheckResult readyCheck =
                awaitReadyFile(
                        daemon,
                        endpointPaths.readyFile(),
                        request.listenPort(),
                        Math.max(1L, request.readyTimeoutMs()));

        if (stopRequested.get()) {
            return handleStartCancelled(preflightResult);
        }

        if (!readyCheck.ready) {
            boolean exitedEarly = readyCheck.exitedEarly;
            reapTrackedProcess(daemon, Math.min(100L, forceWaitMs));
            boolean reaped = daemon.isReaped() && !daemon.handle.isAlive();
            int exitCode = reaped ? readExitCodeSafe(daemon.handle) : -1;
            String stderr = reaped ? daemon.stderrTail() : "";
            UmlGpuEndpointLayout.EndpointPaths retainedPaths = null;
            if (reaped) {
                UmlGpuEndpointLayout.cleanup(endpointPaths);
                synchronized (lock) {
                    if (activeDaemon == daemon) {
                        activeDaemon = null;
                        activeEndpointPaths = null;
                    }
                    lastDaemonExitCode = exitCode;
                }
            } else {
                // Fail-closed: retain stubborn daemon and endpoint so stop() can retry reaping.
                retainedPaths = endpointPaths;
            }
            String code = exitedEarly ? "GPU_EARLY_EXIT" : "GPU_READY_TIMEOUT";
            String detail =
                    readyCheck.reason
                            + (reaped ? "" : " (process still alive; stop retry required)")
                            + (stderr.isEmpty() ? "" : " (stderr: " + stderr + ")");
            return failStartToFallback(
                    request, preflightResult, retainedPaths, exitCode, exitedEarly, code, detail);
        }

        long resolvedPid = daemon.handle.pid() > 0L ? daemon.handle.pid() : readyCheck.readyPid;
        StartOutcome outcome =
                new StartOutcome(
                        State.RUNNING,
                        request.listenPort(),
                        resolvedPid,
                        preflightResult,
                        endpointPaths,
                        "");
        boolean cancelledBeforeRunning = false;
        synchronized (lock) {
            if (stopRequested.get() || activeDaemon != daemon) {
                cancelledBeforeRunning = true;
            } else {
                lastDaemonPid = resolvedPid;
                state = State.RUNNING;
                lastStartOutcome = outcome;
                watcherThread = startWatcherThread(daemon, endpointPaths);
            }
        }
        if (cancelledBeforeRunning) {
            return handleStartCancelled(preflightResult);
        }
        return outcome;
    }

    /**
     * Thread-safe, idempotent bounded stop mirroring {@link UmlRuntimeSupervisor}: sends
     * {@code destroy()}, waits {@code graceMs}, escalates to {@code destroyForcibly()} plus
     * {@code forceWaitMs}, and reports {@link StopResult#UNCONFIRMED} fail-closed if the process
     * cannot be confirmed dead.
     *
     * <p>Never holds {@code lock} across blocking process waits so concurrent state observers
     * remain responsive.
     */
    public StopEvidence stop(long graceMs) {
        long boundedGrace = Math.max(0L, graceMs);
        stopRequested.set(true);

        synchronized (stopLock) {
            TrackedProcess daemon;
            UmlGpuEndpointLayout.EndpointPaths paths;
            long pid;
            int prevExitCode;
            boolean prevForced;

            synchronized (lock) {
                daemon = activeDaemon;
                paths = activeEndpointPaths;
                pid =
                        lastDaemonPid > 0L
                                ? lastDaemonPid
                                : (daemon != null ? daemon.handle.pid() : -1L);
                prevExitCode = lastDaemonExitCode;
                prevForced = forcedStopUsed;
                if (daemon == null) {
                    activeEndpointPaths = null;
                }
            }

            if (daemon == null) {
                boolean cleaned = UmlGpuEndpointLayout.cleanup(paths);
                StopEvidence already =
                        new StopEvidence(
                                StopResult.ALREADY_STOPPED,
                                "already-stopped",
                                pid,
                                prevExitCode,
                                true,
                                false,
                                cleaned,
                                residualProcessCount());
                synchronized (lock) {
                    lastStopEvidence = already;
                }
                return already;
            }

            boolean forced = prevForced;
            int exitCode = prevExitCode;

            if (!daemon.isReaped()) {
                if (daemon.handle.isAlive()) {
                    try {
                        daemon.handle.destroy();
                    } catch (RuntimeException failure) {
                        return recordUnconfirmedStop(pid, "destroy", forced);
                    }
                    if (!awaitProcessExit(daemon.handle, boundedGrace)) {
                        forced = true;
                        try {
                            daemon.handle.destroyForcibly();
                        } catch (RuntimeException failure) {
                            return recordUnconfirmedStop(pid, "force", true);
                        }
                        if (!awaitProcessExit(daemon.handle, forceWaitMs)) {
                            return recordUnconfirmedStop(pid, "reap", true);
                        }
                    }
                }
                if (daemon.handle.isAlive()) {
                    return recordUnconfirmedStop(pid, "reap", forced);
                }
                daemon.markReaped(activeProcessCount);
                exitCode = readExitCodeSafe(daemon.handle);
            }

            boolean cleaned = UmlGpuEndpointLayout.cleanup(paths);
            Thread watcher;
            StopEvidence confirmed;
            synchronized (lock) {
                forcedStopUsed = forced;
                lastDaemonExitCode = exitCode;
                if (activeDaemon == daemon) {
                    activeDaemon = null;
                    activeEndpointPaths = null;
                }
                state = State.STOPPED;
                watcher = watcherThread;
                watcherThread = null;
                confirmed =
                        new StopEvidence(
                                StopResult.CONFIRMED,
                                "stopped",
                                pid,
                                exitCode,
                                true,
                                forced,
                                cleaned,
                                residualProcessCount());
                lastStopEvidence = confirmed;
            }

            if (watcher != null && watcher != Thread.currentThread()) {
                watcher.interrupt();
            }
            return confirmed;
        }
    }

    private StopEvidence recordUnconfirmedStop(long pid, String stage, boolean forced) {
        synchronized (lock) {
            forcedStopUsed = forcedStopUsed || forced;
            StopEvidence unconfirmed =
                    new StopEvidence(
                            StopResult.UNCONFIRMED,
                            stage,
                            pid,
                            -1,
                            false,
                            forcedStopUsed,
                            false,
                            residualProcessCount());
            lastStopEvidence = unconfirmed;
            return unconfirmed;
        }
    }

    private StartOutcome handleStartCancelled(UmlGpuPreflightResult preflightResult) {
        StopEvidence stopEv = stop(0L);
        if (stopEv.result() == StopResult.UNCONFIRMED) {
            UmlGpuEndpointLayout.EndpointPaths retainedPaths;
            State currentState;
            synchronized (lock) {
                retainedPaths = activeEndpointPaths;
                currentState = state;
            }
            return new StartOutcome(
                    currentState,
                    0,
                    stopEv.pid(),
                    preflightResult,
                    retainedPaths,
                    "GPU acceleration start cancelled; stop unconfirmed at stage " + stopEv.stage());
        }
        synchronized (lock) {
            if (state == State.STARTING) {
                state = State.STOPPED;
            }
        }
        return new StartOutcome(
                State.STOPPED, 0, -1L, preflightResult, null, "GPU acceleration start cancelled");
    }

    private Thread startWatcherThread(
            TrackedProcess daemon, UmlGpuEndpointLayout.EndpointPaths endpointPaths) {
        String threadName =
                "uml-gpu-watch-"
                        + endpointPaths.instanceId()
                        + "-"
                        + endpointPaths.safeGeneration();
        Thread thread =
                new Thread(() -> watchDaemonProcess(daemon, endpointPaths), threadName);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private void watchDaemonProcess(
            TrackedProcess daemon, UmlGpuEndpointLayout.EndpointPaths endpointPaths) {
        int exitCode = -1;
        try {
            exitCode = daemon.handle.waitFor();
        } catch (InterruptedException interrupted) {
            if (daemon.handle.isAlive()) {
                return;
            }
            exitCode = readExitCodeSafe(daemon.handle);
        } catch (Throwable unexpected) {
            if (daemon.handle.isAlive()) {
                return;
            }
            exitCode = readExitCodeSafe(daemon.handle);
        }

        // Fail-closed: never mark reaped or decrement activeProcessCount while handle is still alive.
        if (daemon.handle.isAlive()) {
            return;
        }

        daemon.markReaped(activeProcessCount);
        String stderr = daemon.stderrTail();
        GpuDiagnosticEvent crashEvent = null;
        boolean shouldCleanup = false;

        synchronized (lock) {
            lastDaemonExitCode = exitCode;
            if (activeDaemon == daemon && state == State.RUNNING && !stopRequested.get()) {
                state = State.FALLBACK;
                activeDaemon = null;
                activeEndpointPaths = null;
                watcherThread = null;
                shouldCleanup = true;
                String detail =
                        "Isolated GPU acceleration process exited unexpectedly with code "
                                + exitCode
                                + (stderr.isEmpty() ? "" : " (stderr: " + stderr + ")");
                crashEvent =
                        new GpuDiagnosticEvent(
                                activeInstanceId,
                                activeLaunchGeneration,
                                State.FALLBACK,
                                exitCode,
                                true,
                                "GPU_BACKEND_CRASHED",
                                "GPU hardware acceleration stopped unexpectedly; switched to software rendering while your terminal and app stay active.",
                                detail);
            }
        }

        if (shouldCleanup) {
            UmlGpuEndpointLayout.cleanup(endpointPaths);
        }
        if (crashEvent != null) {
            emitDiagnostic(crashEvent);
        }
    }

    private StartOutcome failStartToFallback(
            StartRequest request,
            UmlGpuPreflightResult preflightResult,
            UmlGpuEndpointLayout.EndpointPaths paths,
            int exitCode,
            boolean unexpectedExit,
            String code,
            String detail) {
        StartOutcome outcome =
                new StartOutcome(State.FALLBACK, 0, -1L, preflightResult, paths, detail);
        synchronized (lock) {
            state = State.FALLBACK;
            lastStartOutcome = outcome;
        }
        emitDiagnostic(
                new GpuDiagnosticEvent(
                        request.instanceId(),
                        request.launchGeneration(),
                        State.FALLBACK,
                        exitCode,
                        unexpectedExit,
                        code,
                        "GPU acceleration service did not become ready; falling back to software rendering.",
                        detail));
        return outcome;
    }

    private String validateStartRequest(StartRequest request) {
        if (request == null) {
            return "GPU start request must not be null";
        }
        if (request.listenPort() < 1 || request.listenPort() > 65535) {
            return "Invalid GPU listen port: " + request.listenPort();
        }
        if (!UmlGpuEndpointLayout.isValidHexToken(request.authTokenHex())) {
            return "Invalid GPU auth token: expected 64 lowercase hex characters";
        }
        if (request.quotaPolicy() == null) {
            return "GPU quota policy must not be null";
        }
        try {
            request.quotaPolicy().validateAgainstCeiling(maxVramQuotaBytes);
        } catch (UmlGpuQuotaPolicy.QuotaViolationException violation) {
            return violation.getMessage();
        }
        if (request.hostBinaryPath() == null) {
            return "GPU host binary path must not be null";
        }
        try {
            UmlGpuEndpointLayout.resolve(
                    request.runtimeDir(), request.instanceId(), request.launchGeneration());
        } catch (IllegalArgumentException invalidLayout) {
            return invalidLayout.getMessage();
        }
        if (request.compositeSocketPath() != null) {
            String rawSock = request.compositeSocketPath().toString();
            if (rawSock.contains("..") || rawSock.indexOf('\0') >= 0) {
                return "Composite socket path contains disallowed characters";
            }
            if (!UmlGpuEndpointLayout.isValidUnixSocketPath(request.compositeSocketPath())) {
                return "Composite socket path exceeds "
                        + UmlGpuEndpointLayout.MAX_UNIX_SUN_PATH_BYTES
                        + "-byte sun_path limit";
            }
        }
        return null;
    }

    private static List<String> buildDaemonArgv(
            StartRequest request, UmlGpuEndpointLayout.EndpointPaths paths) {
        List<String> argv = new ArrayList<>(18);
        argv.add(request.hostBinaryPath().toString());
        argv.add("--port");
        argv.add(Integer.toString(request.listenPort()));
        argv.add("--token-file");
        argv.add(paths.tokenFile().toString());
        argv.addAll(request.quotaPolicy().toCliArgs());
        if (request.enableHostfsBulk()) {
            argv.add("--hostfs-dir");
            argv.add(paths.hostfsDir().toString());
        }
        if (request.compositeSocketPath() != null) {
            argv.add("--composite-sock");
            argv.add(request.compositeSocketPath().toAbsolutePath().normalize().toString());
        }
        argv.add("--ready-file");
        argv.add(paths.readyFile().toString());
        return List.copyOf(argv);
    }

    private ReadyCheckResult awaitReadyFile(
            TrackedProcess daemon, Path readyFile, int expectedPort, long timeoutMs) {
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (true) {
            if (stopRequested.get()) {
                return ReadyCheckResult.failed(false, "stop requested during startup");
            }
            long parsedPid = tryReadReadyPid(readyFile, expectedPort);
            if (parsedPid > 0L) {
                return ReadyCheckResult.ready(parsedPid);
            }
            if (!daemon.handle.isAlive()) {
                return ReadyCheckResult.failed(
                        true, "GPU acceleration service exited before signaling readiness");
            }
            long remainingNs = deadlineNs - System.nanoTime();
            if (remainingNs <= 0L) {
                return ReadyCheckResult.failed(
                        false,
                        "GPU acceleration service did not signal READY within "
                                + timeoutMs
                                + "ms");
            }
            long sleepMs =
                    Math.min(
                            READY_POLL_INTERVAL_MS,
                            Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNs)));
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return ReadyCheckResult.failed(false, "interrupted while awaiting GPU readiness");
            }
        }
    }

    private static long tryReadReadyPid(Path readyFile, int expectedPort) {
        if (!Files.isRegularFile(readyFile)) {
            return -1L;
        }
        try {
            String content =
                    new String(Files.readAllBytes(readyFile), StandardCharsets.UTF_8).trim();
            if (!content.startsWith("READY ")) {
                return -1L;
            }
            String[] parts = content.split("\\s+");
            if (parts.length != 3 || !"READY".equals(parts[0])) {
                return -1L;
            }
            int port = Integer.parseInt(parts[1]);
            long pid = Long.parseLong(parts[2]);
            if (port == expectedPort && pid > 0L) {
                return pid;
            }
            return -1L;
        } catch (IOException | NumberFormatException ignored) {
            return -1L;
        }
    }

    private TrackedProcess spawnTracked(
            List<String> argv, Map<String, String> env, Path workingDir) throws IOException {
        UmlGpuProcessHandle handle = processFactory.spawn(argv, env, workingDir);
        if (handle == null) {
            throw new IOException("GPU process factory returned null handle");
        }
        activeProcessCount.incrementAndGet();
        return new TrackedProcess(handle);
    }

    private void reapTrackedProcess(TrackedProcess tracked, long graceMs) {
        if (tracked == null || tracked.isReaped()) {
            return;
        }
        if (tracked.handle.isAlive()) {
            try {
                tracked.handle.destroy();
            } catch (RuntimeException ignored) {
            }
            if (!awaitProcessExit(tracked.handle, graceMs)) {
                try {
                    tracked.handle.destroyForcibly();
                } catch (RuntimeException ignored) {
                }
                awaitProcessExit(tracked.handle, forceWaitMs);
            }
        }
        if (!tracked.handle.isAlive()) {
            tracked.markReaped(activeProcessCount);
        }
    }

    private static boolean awaitProcessExit(UmlGpuProcessHandle handle, long timeoutMs) {
        try {
            boolean exited = handle.waitFor(Math.max(0L, timeoutMs), TimeUnit.MILLISECONDS);
            return exited || !handle.isAlive();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return !handle.isAlive();
        }
    }

    private static int readExitCodeSafe(UmlGpuProcessHandle handle) {
        try {
            return handle.exitValue();
        } catch (IllegalThreadStateException stillAlive) {
            return -1;
        }
    }

    private static void cleanupProbeArtifacts(
            UmlGpuEndpointLayout.EndpointPaths probePaths, boolean removeDirectory) {
        if (probePaths == null) {
            return;
        }
        try {
            Files.deleteIfExists(probePaths.probeOutFile());
        } catch (IOException ignored) {
        }
        if (removeDirectory) {
            UmlGpuEndpointLayout.cleanup(probePaths);
        }
    }

    private static long elapsedMillis(long startedNs) {
        return TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startedNs));
    }

    private void emitDiagnostic(GpuDiagnosticEvent event) {
        if (diagnosticListener == null || event == null) {
            return;
        }
        try {
            diagnosticListener.onEvent(event);
        } catch (Throwable ignored) {
            // Listener faults must never disrupt supervision or fallback.
        }
    }

    /** Tracks one spawned process handle, its idempotent reap state, and bounded stderr drain. */
    private static final class TrackedProcess {
        final UmlGpuProcessHandle handle;
        private final AtomicBoolean reaped = new AtomicBoolean(false);
        private final BoundedStderrDrainer stderrDrainer;

        TrackedProcess(UmlGpuProcessHandle handle) {
            this.handle = handle;
            InputStream stderr = null;
            try {
                stderr = handle.stderr();
            } catch (RuntimeException ignored) {
            }
            this.stderrDrainer =
                    stderr != null ? BoundedStderrDrainer.start(stderr, handle.pid()) : null;
        }

        boolean isReaped() {
            return reaped.get();
        }

        void markReaped(AtomicInteger activeCounter) {
            if (reaped.compareAndSet(false, true)) {
                activeCounter.decrementAndGet();
            }
        }

        String stderrTail() {
            return stderrDrainer != null ? stderrDrainer.readTail(STDERR_DRAIN_JOIN_MS) : "";
        }
    }

    /** Daemon drainer keeping only the trailing {@value #MAX_STDERR_TAIL_BYTES} bytes of stderr. */
    private static final class BoundedStderrDrainer {
        private final byte[] ring = new byte[MAX_STDERR_TAIL_BYTES];
        private int writePos;
        private int count;
        private final Thread thread;

        private BoundedStderrDrainer(InputStream stream, long pid) {
            this.thread =
                    new Thread(
                            () -> drain(stream),
                            "uml-gpu-stderr-" + (pid > 0L ? pid : "unknown"));
            this.thread.setDaemon(true);
            this.thread.start();
        }

        static BoundedStderrDrainer start(InputStream stream, long pid) {
            return new BoundedStderrDrainer(stream, pid);
        }

        private void drain(InputStream stream) {
            byte[] buf = new byte[512];
            try (InputStream in = stream) {
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n == 0) {
                        continue;
                    }
                    synchronized (this) {
                        appendLocked(buf, n);
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                // Stream closed or process terminated.
            }
        }

        private void appendLocked(byte[] src, int len) {
            if (len >= ring.length) {
                System.arraycopy(src, len - ring.length, ring, 0, ring.length);
                writePos = 0;
                count = ring.length;
                return;
            }
            int firstPart = Math.min(len, ring.length - writePos);
            System.arraycopy(src, 0, ring, writePos, firstPart);
            int remaining = len - firstPart;
            if (remaining > 0) {
                System.arraycopy(src, firstPart, ring, 0, remaining);
            }
            writePos = (writePos + len) % ring.length;
            count = Math.min(ring.length, count + len);
        }

        String readTail(long joinTimeoutMs) {
            if (joinTimeoutMs > 0L) {
                try {
                    thread.join(joinTimeoutMs);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] snapshot;
            synchronized (this) {
                if (count == 0) {
                    return "";
                }
                snapshot = new byte[count];
                if (count < ring.length) {
                    System.arraycopy(ring, 0, snapshot, 0, count);
                } else {
                    int tailLen = ring.length - writePos;
                    System.arraycopy(ring, writePos, snapshot, 0, tailLen);
                    System.arraycopy(ring, 0, snapshot, tailLen, writePos);
                }
            }
            String text = new String(snapshot, StandardCharsets.UTF_8).trim();
            if (text.length() > MAX_STDERR_SNIPPET_CHARS) {
                return text.substring(text.length() - MAX_STDERR_SNIPPET_CHARS);
            }
            return text;
        }
    }

    private record ReadyCheckResult(boolean ready, boolean exitedEarly, long readyPid, String reason) {
        static ReadyCheckResult ready(long pid) {
            return new ReadyCheckResult(true, false, pid, "");
        }

        static ReadyCheckResult failed(boolean exitedEarly, String reason) {
            return new ReadyCheckResult(false, exitedEarly, -1L, reason);
        }
    }
}
