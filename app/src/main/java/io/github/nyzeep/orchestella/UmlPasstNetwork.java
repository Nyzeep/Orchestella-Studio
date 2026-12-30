package io.github.nyzeep.orchestella;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingEngine;
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import io.github.nyzeep.orchestella.runtime.contract.Protocol;
import io.github.nyzeep.orchestella.runtime.contract.StorageContract;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlNetworkProfile;
import io.github.nyzeep.orchestella.runtime.instance.GatewaySlotArbiter;
import io.github.nyzeep.orchestella.runtime.network.FilePortForwardingStore;
import io.github.nyzeep.orchestella.runtime.network.LoopbackEndpointRegistry;
import io.github.nyzeep.orchestella.runtime.network.SocketPortForwarder;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.BindException;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Per-session passt owner and authenticated transport for local and scoped LAN TCP/UDP rules. */
final class UmlPasstNetwork implements PortForwardingEngine.Live {
    enum Status {
        WAITING_FOR_SHELL, STARTING, OFFLINE, NO_IPV4_DNS, READY,
        MISSING_HELPER, TRANSPORT_UNAVAILABLE, HELPER_EXITED, GUEST_SETUP_UNAVAILABLE, STOPPED
    }

    @FunctionalInterface
    interface ExecutableSupplier {
        String resolve() throws IOException;
    }

    interface PasstProcess extends Closeable {
        int pid();
        void pump(int guestFd);
        void stopPump();
        boolean reap(boolean force);
        @Override void close();
    }

    @FunctionalInterface
    interface PasstLauncher {
        PasstProcess spawn(String[] argv, Path pidFile) throws IOException;
    }

    interface RouteMonitor {
        HostRoute snapshot();
        AutoCloseable observe(Runnable onChange);
        default LanForwardingScope.Monitor lanMonitor() { return null; }
    }

    record HostRoute(Object networkKey, String dns) {
        Status status() {
            if (networkKey == null) return Status.OFFLINE;
            return dns == null ? Status.NO_IPV4_DNS : Status.READY;
        }
    }

    private static final String TAG = "OrchestellaUmlNetwork";
    private static final String PASST_LIBRARY = "libuml_passt.so";
    private static final String LOOPBACK = PortForwardingRule.LOOPBACK_ADDRESS;
    private static final String UNREACHABLE_RESOLVER = "192.0.2.53";
    private static final int START_ATTEMPTS = 3;
    static final long START_TIMEOUT_MS = 8_000L;
    // Older Fedora volumes reached network.service at ~49.45s. Never rewrite their units.
    static long initialTimeoutMs(String distro, String version, boolean assembled) {
        return assembled && "fedora".equals(distro) && "45".equals(version) ? 60_000L : START_TIMEOUT_MS;
    }
    private static final long HEALTHY_INTERVAL_MS = 30_000L;
    private static final int AUTH_TIMEOUT_MS = 2_000;
    private static final int CONNECT_TIMEOUT_MS = 500;
    private static final long FORCE_AFTER_MS = 250L;
    private static final long CLOSE_TIMEOUT_MS = 1_500L;
    private static final long READINESS_JOIN_TIMEOUT_MS = 500L;
    private static final Set<Integer> RESERVED_RELAY_PORTS = ConcurrentHashMap.newKeySet();

    private static final class Attempt {
        final int pid;
        final int relayPort;
        final PasstProcess process;
        final HostRoute route;
        boolean cancelled;
        boolean intentionalCancel;
        boolean ready;
        long authenticationEpoch;

        Attempt(int pid, int relayPort, PasstProcess process, HostRoute route) {
            this.pid = pid;
            this.relayPort = relayPort;
            this.process = process;
            this.route = route;
        }
    }

    private final Object lock = new Object();
    private final Path runtimeDir;
    private final FilePortForwardingStore store;
    private final String instanceId;
    private final String generation;
    private final String token;
    private final ExecutableSupplier executableSupplier;
    private final int guestFd;
    private final Closeable guestSocketCloser;
    private final PasstLauncher passtLauncher;
    private final RouteMonitor routeMonitor;
    private final LoopbackEndpointRegistry endpointRegistry;
    private final boolean allowHostLoopbackForGpu;
    private final Map<String, LoopbackEndpointRegistry.EndpointLease> ownedEndpoints =
            new LinkedHashMap<>();
    // Guarded by lock. Only persisted user rules have an entry, never transient SSH leases.
    // Pause follows the saved rule ID through edits, not the previous port or description.
    private final Map<String, InactiveReason> inactive = new LinkedHashMap<>();
    private final Map<String, Integer> conflictingTcpTargets = new LinkedHashMap<>();
    private final Map<Integer, PrivateService> services = new LinkedHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final NetworkLimitPolicy limitPolicy;
    private final SocketPortForwarder forwarding;
    private final LanForwardingScope lan;
    private volatile Status status = Status.WAITING_FOR_SHELL;
    private String executable;
    private HostRoute route;
    private int attemptCount;
    private BooleanSupplier shellOwner;
    private boolean coldRetryUsed;
    private long relayReadyNanos = -1;
    private int refreshRequests;
    private java.util.function.LongSupplier clock = System::nanoTime;
    private long nextReadinessTimeoutMs = START_TIMEOUT_MS;
    private int relayLeaseSeq;
    private long authenticationEpoch;
    private Runnable loopbackReadyListener;
    private Thread worker;
    private Attempt attempt;
    private boolean closed;
    private boolean listenersStarted;

    UmlPasstNetwork(Context context, Path runtimeDir, String instanceId, String token,
            ParcelFileDescriptor guestSocket) {
        this(context, runtimeDir, instanceId, "uml-net", token, guestSocket,
                LoopbackEndpointRegistry.defaultRegistry());
    }

    UmlPasstNetwork(Context context, Path runtimeDir, String instanceId, String generation,
            String token, ParcelFileDescriptor guestSocket,
            LoopbackEndpointRegistry endpointRegistry) {
        this(context, runtimeDir, instanceId, generation, token, guestSocket, endpointRegistry, false);
    }

    UmlPasstNetwork(Context context, Path runtimeDir, String instanceId, String generation,
            String token, ParcelFileDescriptor guestSocket,
            LoopbackEndpointRegistry endpointRegistry,
            boolean allowHostLoopbackForGpu) {
        this(context, runtimeDir, instanceId, generation, token, guestSocket, endpointRegistry,
                allowHostLoopbackForGpu, NetworkLimitPolicy.defaults(), START_TIMEOUT_MS);
    }

    UmlPasstNetwork(Context context, Path runtimeDir, String instanceId, String generation,
            String token, ParcelFileDescriptor guestSocket,
            LoopbackEndpointRegistry endpointRegistry,
            boolean allowHostLoopbackForGpu,
            NetworkLimitPolicy limitPolicy, long initialNetworkTimeout) {
        this(
                runtimeDir,
                context.getFilesDir().toPath().resolve("network"),
                instanceId,
                generation,
                token,
                () -> NativeExecutableStore.ensure(context, PASST_LIBRARY),
                guestSocket != null ? guestSocket.getFd() : -1,
                guestSocket != null ? guestSocket : () -> {},
                androidPasstLauncher(),
                new AndroidRouteMonitor(context.getSystemService(ConnectivityManager.class)),
                endpointRegistry,
                allowHostLoopbackForGpu,
                limitPolicy);
        nextReadinessTimeoutMs = initialNetworkTimeout;
        clock = android.os.SystemClock::elapsedRealtimeNanos;
    }

    UmlPasstNetwork(
            Path runtimeDir,
            Path networkStoreRoot,
            String instanceId,
            String token,
            ExecutableSupplier executableSupplier,
            int guestFd,
            Closeable guestSocketCloser,
            PasstLauncher passtLauncher,
            RouteMonitor routeMonitor) {
        this(runtimeDir, networkStoreRoot, instanceId, "uml-net", token, executableSupplier,
                guestFd, guestSocketCloser, passtLauncher, routeMonitor,
                LoopbackEndpointRegistry.defaultRegistry());
    }

    UmlPasstNetwork(
            Path runtimeDir,
            Path networkStoreRoot,
            String instanceId,
            String generation,
            String token,
            ExecutableSupplier executableSupplier,
            int guestFd,
            Closeable guestSocketCloser,
            PasstLauncher passtLauncher,
            RouteMonitor routeMonitor,
            LoopbackEndpointRegistry endpointRegistry) {
        this(runtimeDir, networkStoreRoot, instanceId, generation, token, executableSupplier,
                guestFd, guestSocketCloser, passtLauncher, routeMonitor, endpointRegistry, false);
    }

    UmlPasstNetwork(
            Path runtimeDir,
            Path networkStoreRoot,
            String instanceId,
            String generation,
            String token,
            ExecutableSupplier executableSupplier,
            int guestFd,
            Closeable guestSocketCloser,
            PasstLauncher passtLauncher,
            RouteMonitor routeMonitor,
            LoopbackEndpointRegistry endpointRegistry,
            boolean allowHostLoopbackForGpu) {
        this(runtimeDir, networkStoreRoot, instanceId, generation, token, executableSupplier,
                guestFd, guestSocketCloser, passtLauncher, routeMonitor, endpointRegistry,
                allowHostLoopbackForGpu, NetworkLimitPolicy.defaults());
    }

    UmlPasstNetwork(
            Path runtimeDir,
            Path networkStoreRoot,
            String instanceId,
            String generation,
            String token,
            ExecutableSupplier executableSupplier,
            int guestFd,
            Closeable guestSocketCloser,
            PasstLauncher passtLauncher,
            RouteMonitor routeMonitor,
            LoopbackEndpointRegistry endpointRegistry,
            boolean allowHostLoopbackForGpu,
            NetworkLimitPolicy limitPolicy) {
        this.runtimeDir = Objects.requireNonNull(runtimeDir, "runtimeDir");
        this.store = new FilePortForwardingStore(Objects.requireNonNull(networkStoreRoot, "networkStoreRoot"));
        this.instanceId = Objects.requireNonNull(instanceId, "instanceId");
        this.generation = (generation == null || generation.isBlank()) ? "uml-net" : generation;
        this.token = Objects.requireNonNull(token, "token");
        this.executableSupplier = Objects.requireNonNull(executableSupplier, "executableSupplier");
        this.guestFd = guestFd;
        this.guestSocketCloser = Objects.requireNonNull(guestSocketCloser, "guestSocketCloser");
        this.passtLauncher = Objects.requireNonNull(passtLauncher, "passtLauncher");
        this.routeMonitor = Objects.requireNonNull(routeMonitor, "routeMonitor");
        this.endpointRegistry = Objects.requireNonNull(endpointRegistry, "endpointRegistry");
        this.allowHostLoopbackForGpu = allowHostLoopbackForGpu;
        this.limitPolicy = limitPolicy != null ? limitPolicy : NetworkLimitPolicy.defaults();
        this.lan = new LanForwardingScope(lock, instanceId, routeMonitor.lanMonitor(), this::unbindLocked);
        this.forwarding = new SocketPortForwarder(
                this::connectGuest,
                this::connectUdpGuest,
                this.limitPolicy.umlMaxConnections(),
                this.limitPolicy.umlTcpIdleTimeoutMs(),
                SocketPortForwarder.DEFAULT_UDP_IDLE_TIMEOUT_MS,
                io.github.nyzeep.orchestella.runtime.network.PortForwardingObserver.NOOP);
    }

    void restoreBeforePublish() {
        synchronized (lock) {
            if (closed || listenersStarted) return;
            if (guestFd < 0) {
                setStatus(Status.TRANSPORT_UNAVAILABLE);
                lock.notifyAll();
                return;
            }
            try {
                executable = executableSupplier.resolve();
            } catch (IOException | RuntimeException unavailable) {
                setStatus(Status.MISSING_HELPER);
                lock.notifyAll();
                return;
            }
            restoreRules();
            listenersStarted = true;
            lock.notifyAll();
        }
    }

    void start() {
        synchronized (lock) {
            if (closed || worker != null || executable == null) return;
            worker = new Thread(this::run, "uml-passt-" + instanceId);
            worker.setDaemon(true);
            worker.start();
            lock.notifyAll();
        }
    }

    /**
     * Bounded wait for the active passt forwarding attempt to authenticate with the guest relay.
     * Returns immediately when already ready, unstarted, closed, or parked in a terminal state.
     */
    boolean awaitReady(long timeoutMs) {
        long boundedTimeoutMs = Math.max(0L, timeoutMs);
        long deadline = monotonicMillis() + boundedTimeoutMs;
        synchronized (lock) {
            while (true) {
                if (closed) return false;
                if (attempt != null && attempt.ready && !attempt.cancelled) return true;
                if (worker == null || executable == null
                        || status == Status.MISSING_HELPER
                        || status == Status.TRANSPORT_UNAVAILABLE
                        || status == Status.STOPPED) {
                    return false;
                }
                if (attempt == null && attemptCount >= START_ATTEMPTS
                        && status != Status.STARTING && status != Status.WAITING_FOR_SHELL
                        && !canRetryColdStart()) {
                    return false;
                }
                long remainingMs = deadline - monotonicMillis();
                if (remainingMs <= 0L) {
                    return false;
                }
                try {
                    lock.wait(remainingMs);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
    }

    Status status() {
        return status;
    }

    /** Offline NAT can still authenticate the guest loopback relay. */
    long loopbackEpoch() {
        synchronized (lock) {
            return !closed && attempt != null && !attempt.cancelled ? attempt.authenticationEpoch : 0L;
        }
    }

    void setLoopbackReadyListener(Runnable listener) {
        synchronized (lock) {
            loopbackReadyListener = listener;
        }
    }

    private Attempt readyAttempt() {
        synchronized (lock) {
            return closed || attempt == null || attempt.cancelled || !attempt.ready ? null : attempt;
        }
    }

    // A bridge-authenticated shell prompt can arrive before or after the last
    // readiness timeout. Only the original worker may spend this extra attempt.
    void shellReady(String expectedGeneration, BooleanSupplier current) {
        synchronized (lock) {
            if (closed || !generation.equals(expectedGeneration) || shellOwner != null
                    || coldRetryUsed || authenticationEpoch != 0 || !current.getAsBoolean()) return;
            shellOwner = current;
            if (attemptCount >= START_ATTEMPTS) lock.notifyAll();
        }
    }

    private boolean canRetryColdStart() {
        return status == Status.GUEST_SETUP_UNAVAILABLE && authenticationEpoch == 0
                && !coldRetryUsed && shellOwner != null && shellOwner.getAsBoolean();
    }

    record Startup(long relayReadyNanos, boolean coldRetryUsed, int refreshRequests) {}

    Startup startup() {
        synchronized (lock) {
            return new Startup(relayReadyNanos, coldRetryUsed, refreshRequests);
        }
    }

    /** A live, read-only check. No forwarded port is selected and no listeners are bound. */
    boolean checkRelay() {
        return checkRelay(readyAttempt());
    }

    private boolean checkRelay(Attempt active) {
        if (active == null) return false;
        try (Socket probe = authenticate(active.relayPort, null)) {
            return active == readyAttempt();
        } catch (IOException unavailable) {
            return false;
        }
    }

    /** Explicit foreground action only. A late failed probe cannot retire a replacement. */
    boolean recoverRelay(BooleanSupplier current) throws IOException {
        if (Thread.currentThread().isInterrupted() || !current.getAsBoolean()) return false;
        refresh();
        Attempt previous = readyAttempt();
        if (checkRelay(previous)) return true;
        if (Thread.currentThread().isInterrupted() || !current.getAsBoolean()) return false;
        synchronized (lock) {
            requireListeners();
            if (previous != null && previous == readyAttempt()) {
                lan.invalidateCurrent();
                attemptCount = 0;
                setStatus(Status.STARTING);
                cancelAttemptLocked(true);
                lock.notifyAll();
            }
        }
        return awaitReady(START_TIMEOUT_MS + 4000L) && current.getAsBoolean() && checkRelay();
    }

    private void run() {
        AutoCloseable observerHandle = null;
        try {
            try {
                observerHandle = routeMonitor.observe(this::refreshRoute);
            } catch (RuntimeException unavailable) {
                // A launch-time snapshot can still be used on a restricted host.
            }
            refreshRoute();
            HostRoute attemptedRoute = null;
            while (true) {
                final HostRoute next;
                synchronized (lock) {
                    while (!closed && attemptCount >= START_ATTEMPTS && Objects.equals(attemptedRoute, route)) {
                        if (canRetryColdStart()) {
                            coldRetryUsed = true;
                            shellOwner = null;
                            break;
                        }
                        lock.wait();
                    }
                    if (closed) return;
                    next = route;
                    if (!Objects.equals(next, attemptedRoute)) attemptCount = 0;
                    attemptedRoute = next;
                    attemptCount++;
                    setStatus(Status.STARTING);
                }
                long startedAt = monotonicMillis();
                boolean reachedGuest = runAttempt(executable, next);
                synchronized (lock) {
                    if (reachedGuest && monotonicMillis() - startedAt >= HEALTHY_INTERVAL_MS) {
                        attemptCount = 0;
                    }
                    if (!closed && Objects.equals(next, route) && attemptCount < START_ATTEMPTS) {
                        // A route callback or refresh() wakes this wait immediately. Crashes have a bounded budget.
                        lock.wait(250L << attemptCount);
                    }
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            if (observerHandle != null) {
                try {
                    observerHandle.close();
                } catch (Exception ignored) {
                    // The observer was already unregistered.
                }
            }
            synchronized (lock) {
                if (closed) finishClose();
            }
        }
    }

    private void refreshRoute() {
        // Serialize snapshots and callbacks so a late notification cannot publish an older network.
        synchronized (lock) {
            if (closed) return;
            HostRoute latest = routeMonitor.snapshot();
            if (!Objects.equals(latest, route)) {
                // The LAN observer can lag behind this callback. Never carry an
                // old grant across a default-network switch, even at the same IP.
                if (route != null && !Objects.equals(route.networkKey(), latest.networkKey())) {
                    lan.invalidateCurrent();
                }
                route = latest;
                attemptCount = 0;
                if (worker != null) setStatus(Status.STARTING);
                cancelAttemptLocked(true);
                lock.notifyAll();
            }
        }
    }

    private boolean runAttempt(String executable, HostRoute next) {
        Path pidFile = null;
        Integer reservedPort = null;
        LoopbackEndpointRegistry.EndpointLease relayLease = null;
        Attempt candidate = null;
        Thread readiness = null;
        try {
            relayLease = acquireRelayPortLease("passt-relay-");
            int port = relayLease.hostPort();
            reservedPort = port;
            pidFile = Files.createTempFile(runtimeDir, "passt-", ".pid");
            PasstProcess process = passtLauncher.spawn(
                    argv(executable, pidFile, port, next.dns(), allowHostLoopbackForGpu), pidFile);
            candidate = new Attempt(process.pid(), port, process, next);
            final Path readinessFile = pidFile;
            final Attempt active = candidate;
            synchronized (lock) {
                attempt = active;
                if (closed || !next.equals(route)) cancelAttemptLocked(true);
            }
            if (!active.cancelled) {
                long timeoutMs = nextReadinessTimeoutMs;
                nextReadinessTimeoutMs = START_TIMEOUT_MS;
                readiness = new Thread(
                        () -> confirmReadiness(active, readinessFile, timeoutMs),
                        "uml-passt-readiness-" + instanceId);
                readiness.setDaemon(true);
                readiness.start();
                process.pump(guestFd);
            }
        } catch (IOException | RuntimeException unavailable) {
            synchronized (lock) {
                if (!closed && Objects.equals(next, route) && status != Status.GUEST_SETUP_UNAVAILABLE) {
                    setStatus(Status.HELPER_EXITED);
                    lock.notifyAll();
                }
            }
        } finally {
            if (candidate != null) {
                synchronized (lock) {
                    // A replacement helper authenticates separately. Retire the
                    // old LAN grant before waiting for an unexpectedly dead pump.
                    if (candidate.ready && !candidate.intentionalCancel) lan.invalidateCurrent();
                    if (attempt == candidate) disconnectServices();
                    candidate.cancelled = true;
                    candidate.process.stopPump();
                    candidate.process.close();
                }
                if (readiness != null) {
                    try {
                        readiness.join(READINESS_JOIN_TIMEOUT_MS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                reap(candidate.process);
                synchronized (lock) {
                    if (attempt == candidate) attempt = null;
                    if (!closed && !candidate.intentionalCancel && Objects.equals(next, route)
                            && status != Status.GUEST_SETUP_UNAVAILABLE) {
                        setStatus(Status.HELPER_EXITED);
                    }
                    lock.notifyAll();
                }
            }
            if (relayLease != null) {
                endpointRegistry.release(relayLease);
            }
            if (reservedPort != null) {
                RESERVED_RELAY_PORTS.remove(reservedPort);
            }
            if (pidFile != null) {
                try {
                    Files.deleteIfExists(pidFile);
                } catch (IOException ignored) {
                    // This file contains no address or credentials and cannot be reused by another launch.
                }
            }
        }
        return candidate != null && candidate.ready;
    }

    private LoopbackEndpointRegistry.EndpointLease acquireRelayPortLease(String prefix) throws IOException {
        final int ordinal;
        synchronized (lock) {
            ordinal = ++relayLeaseSeq;
        }
        String relayRuleId = prefix + ordinal;
        for (int attempt = 0; attempt < 16; attempt++) {
            int port;
            try (ServerSocket pickPort = new ServerSocket()) {
                pickPort.bind(new InetSocketAddress(LOOPBACK, 0));
                port = pickPort.getLocalPort();
            }
            if (!PortForwardingRule.isReservedHostPort(port)
                    && (port < GatewaySlotArbiter.PORT_BASE
                            || port >= GatewaySlotArbiter.PORT_BASE + GatewaySlotArbiter.PORT_SLOTS)
                    && RESERVED_RELAY_PORTS.add(port)) {
                try {
                    return endpointRegistry.acquire(
                            LOOPBACK, port, instanceId, generation, relayRuleId);
                } catch (IOException ownedElsewhere) {
                    RESERVED_RELAY_PORTS.remove(port);
                }
            }
        }
        throw new IOException("no unreserved local relay port available");
    }

    static String userStatusHint(Status status) {
        if (status == null) {
            return "UML 网络状态未知";
        }
        return switch (status) {
            case READY ->
                    "UML 联网就绪（passt IPv4/TCP/UDP/DNS/ICMP；若宿主限制 ping 则自动仅保留 TCP/UDP/DNS）";
            case NO_IPV4_DNS ->
                    "UML 网络受限：当前宿主网络缺少可用 IPv4 DNS（仅保留本机回环转发）";
            case OFFLINE ->
                    "UML 网络离线：当前宿主无默认网络（仅保留本机回环转发）";
            case WAITING_FOR_SHELL, STARTING ->
                    "UML 网络辅助进程正在启动";
            case STOPPED ->
                    "UML 网络已停止";
            case MISSING_HELPER, TRANSPORT_UNAVAILABLE, HELPER_EXITED, GUEST_SETUP_UNAVAILABLE ->
                    "UML 网络辅助进程异常（" + status.name() + "），请检查日志或重启实例";
        };
    }

    static String[] argv(String executable, Path pidFile, int relayPort, String resolver) {
        return argv(executable, pidFile, relayPort, resolver, false);
    }

    static String[] argv(
            String executable,
            Path pidFile,
            int relayPort,
            String resolver,
            boolean allowHostLoopbackForGpu) {
        List<String> args = new ArrayList<>(20);
        args.add(executable);
        args.add("-f");
        args.add("-q");
        args.add("-F");
        args.add("3");
        args.add("-4");
        args.add("-a");
        args.add(UmlNetworkProfile.GUEST_ADDRESS + "/" + UmlNetworkProfile.PREFIX_LENGTH);
        args.add("-g");
        args.add(UmlNetworkProfile.GUEST_GATEWAY);
        if (allowHostLoopbackForGpu) {
            args.add("--map-host-loopback");
            args.add(UmlNetworkProfile.GUEST_GATEWAY);
        } else {
            args.add("--no-map-gw");
        }
        // Allow passt's unprivileged SOCK_DGRAM/IPPROTO_ICMP echo proxy so guest ping works on
        // Android kernels permitting ping_group_range (Android 5.0+); if a device restricts ICMP
        // sockets, passt's icmp_ping_new() logs a warning and degrades non-fatally while keeping
        // TCP/UDP/DNS intact. Keep -4, --no-dhcp, --no-map-gw (unless GPU routing), and -u none.
        args.add("--no-dhcp");
        args.add("--dns-forward");
        args.add(UmlNetworkProfile.GUEST_DNS);
        args.add("--dns-host");
        args.add(resolver != null ? resolver : UNREACHABLE_RESOLVER);
        args.add("-t");
        args.add(LOOPBACK + "/" + relayPort + ":" + UmlNetworkProfile.GUEST_RELAY_PORT);
        args.add("-u");
        args.add("none");
        args.add("-P");
        args.add(pidFile.toAbsolutePath().toString());
        return args.toArray(new String[0]);
    }

    private void confirmReadiness(Attempt candidate, Path pidFile, long timeoutMs) {
        long deadline = monotonicMillis() + timeoutMs;
        boolean sawHelper = false;
        while (monotonicMillis() < deadline) {
            synchronized (lock) {
                if (candidate.cancelled) return;
            }
            try {
                String owner = new String(Files.readAllBytes(pidFile), StandardCharsets.US_ASCII).trim();
                if (String.valueOf(candidate.pid).equals(owner)) {
                    sawHelper = true;
                    try (Socket probe = authenticate(candidate.relayPort, null)) {
                        Runnable readyListener;
                        synchronized (lock) {
                            if (candidate.cancelled) return;
                            candidate.ready = true;
                            candidate.authenticationEpoch = ++authenticationEpoch;
                            if (relayReadyNanos < 0) relayReadyNanos = clock.getAsLong();
                            shellOwner = null;
                            setStatus(candidate.route.status());
                            readyListener = loopbackReadyListener;
                            lock.notifyAll();
                        }
                        if (readyListener != null) readyListener.run();
                        return;
                    }
                }
            } catch (IOException ignored) {
                // The guest link may still be coming up. Probe again within the startup budget.
            }
            if (!sleepMillis(100L)) return;
        }
        synchronized (lock) {
            if (candidate.cancelled) return;
            setStatus(sawHelper ? Status.GUEST_SETUP_UNAVAILABLE : Status.HELPER_EXITED);
            cancelAttemptLocked(true);
            lock.notifyAll();
        }
    }

    private void restoreRules() {
        try {
            for (PortForwardingRule rule : store.loadRules(instanceId)) {
                if (rule.isLanExposed() || !supportsRule(rule)) continue;
                try {
                    applyRuleWithLeaseLocked(rule, null);
                } catch (IOException refused) {
                    inactive.put(rule.id(), refused instanceof BindException
                            ? InactiveReason.PORT_UNAVAILABLE : InactiveReason.RESTORE_FAILED);
                    Log.w(TAG, "forwarding=RESTORE_BIND_REFUSED endpoint=USER_LOOPBACK");
                }
            }
        } catch (IOException | RuntimeException refused) {
            Log.w(TAG, "forwarding=RESTORE_CONFIG_UNAVAILABLE endpoint=USER_LOOPBACK");
        }
    }

    // Keep the exclusion for the guest process lifetime. A browser may come and go,
    // and the passt authentication epoch can change without the service stopping.
    PrivateService reserveService(int port) throws IOException {
        synchronized (lock) {
            requireListeners();
            if (port != WebLabGuest.PORT && port != 8080) throw new IOException("unsupported private service");
            if (services.containsKey(port)) throw new IOException("private service already reserved");
            requirePrivate(port);
            PrivateService service = new PrivateService(port);
            services.put(port, service);
            return service;
        }
    }

    // The page starts inside the guest before the user grants temporary phone access.
    // An already listening manual TCP rule would bypass that decision, even on loopback.
    private static boolean conflictsWithPrivateService(PortForwardingRule rule) {
        return rule.protocol() == Protocol.TCP && (rule.isLanExposed() || rule.guestPort() == WebLabGuest.PORT);
    }

    private void requirePrivate(int port) throws IOException {
        if (conflictingTcpTargets.containsValue(port)) throw new IOException("guest service already shared");
        for (PortForwardingRule rule : store.loadRules(instanceId)) {
            if (rule.protocol() == Protocol.TCP && rule.isLanExposed() && rule.guestPort() == port) {
                throw new IOException("saved LAN rule targets private service");
            }
        }
    }

    @FunctionalInterface
    interface ExitCheck { void verify(int pid) throws IOException; }

    void verifyWebExit(ExitCheck check) throws IOException {
        PrivateService previous;
        int pid;
        synchronized (lock) {
            previous = services.get(WebLabGuest.PORT);
            if (previous == null || previous.pendingPid == 0) return;
            pid = previous.pendingPid;
        }
        // A slow PTY cannot block unrelated forwarding or launch teardown.
        check.verify(pid);
        synchronized (lock) {
            if (previous.pendingPid == pid) {
                previous.pendingPid = 0;
                previous.close();
            }
        }
    }

    final class PrivateService implements AutoCloseable {
        private final int port;
        private ServiceListener listener;
        private int pendingPid;

        private PrivateService(int port) { this.port = port; }

        ExecutionSession.ServiceForward open(BooleanSupplier current) throws IOException {
            if (!current.getAsBoolean()) throw new IOException("stale service");
            synchronized (lock) {
                Attempt owner = readyAttempt();
                if (owner == null || services.get(port) != this || listener != null || pendingPid != 0) {
                    throw new IOException("service unavailable");
                }
                requirePrivate(port);
                for (int retry = 0; retry < 4; retry++) {
                    var lease = acquireRelayPortLease("private-" + port + "-");
                    try {
                        listener = new ServiceListener(this, owner, lease, current);
                        return listener;
                    } catch (IOException | RuntimeException failure) {
                        releasePort(lease);
                        if (!(failure instanceof BindException)) throw failure;
                    }
                }
                throw new IOException("no private listener available");
            }
        }

        void disconnect() {
            synchronized (lock) {
                if (listener != null) listener.close();
            }
        }

        void endWeb(int unconfirmedPid) {
            synchronized (lock) {
                if (port != WebLabGuest.PORT || services.get(port) != this) return;
                if (pendingPid == 0) pendingPid = unconfirmedPid;
                close();
            }
        }

        @Override public void close() {
            synchronized (lock) {
                disconnect();
                if (pendingPid == 0) services.remove(port, this);
            }
        }
    }

    private void releasePort(LoopbackEndpointRegistry.EndpointLease lease) {
        endpointRegistry.release(lease);
        RESERVED_RELAY_PORTS.remove(lease.hostPort());
    }

    private final class ServiceListener implements ExecutionSession.ServiceForward {
        private final PrivateService service;
        private final Attempt owner;
        private final LoopbackEndpointRegistry.EndpointLease lease;
        private final BooleanSupplier current;
        private final PortForwardingRule rule;
        private final SocketPortForwarder relay;

        ServiceListener(PrivateService service, Attempt owner, LoopbackEndpointRegistry.EndpointLease lease,
                BooleanSupplier current) throws IOException {
            this.service = service;
            this.owner = owner;
            this.lease = lease;
            this.current = current;
            rule = PortForwardingRule.defaultRule(lease.ruleId(), Protocol.TCP, lease.hostPort(), service.port);
            relay = new SocketPortForwarder(ignored -> connect(), limitPolicy.umlMaxConnections(),
                    limitPolicy.umlTcpIdleTimeoutMs());
            try {
                relay.addRule(rule);
            } catch (IOException | RuntimeException failure) {
                relay.close();
                throw failure;
            }
        }

        private Socket connect() throws IOException {
            if (!isActive()) throw new IOException("private service revoked");
            try {
                Socket socket = openAuthenticatedGuestLoopback(service.port);
                if (isActive()) return socket;
                closeQuietly(socket);
                throw new IOException("private service replaced");
            } catch (IOException failure) {
                // Never leave a browser or a WebSocket attached after a failed F1 proof.
                close();
                throw failure;
            }
        }

        @Override public int hostPort() { return lease.hostPort(); }

        @Override public boolean isActive() {
            // Registry and PTY callbacks must never run under the engine lock.
            if (!current.getAsBoolean()) {
                close();
                return false;
            }
            synchronized (lock) {
                return service.listener == this && readyAttempt() == owner && relay.isApplied(rule)
                        && endpointRegistry.ownerOf(LOOPBACK, hostPort()) == lease;
            }
        }

        @Override public void close() {
            synchronized (lock) {
                if (service.listener != this) return;
                service.listener = null;
                relay.close();
                releasePort(lease);
            }
        }
    }

    private void disconnectServices() {
        for (PrivateService service : services.values()) service.disconnect();
    }

    private Socket connectGuest(PortForwardingRule rule) throws IOException {
        Socket socket = connectAuthenticatedGuest("F1", rule.guestPort(), false);
        synchronized (lock) {
            // A hot retarget can race an accepted connection's F1 handshake.
            if (conflictsWithPrivateService(rule) && (services.containsKey(rule.guestPort())
                    || !Objects.equals(conflictingTcpTargets.get(rule.id()), rule.guestPort()))) {
                closeQuietly(socket);
                throw new IOException("forwarding target changed");
            }
        }
        return socket;
    }

    private SocketPortForwarder.UdpRelaySession connectUdpGuest(PortForwardingRule rule) throws IOException {
        Socket socket = connectAuthenticatedGuest("U1", rule.guestPort(), false);
        try {
            socket.setSoTimeout(0);
            return SocketPortForwarder.wrapUdpStream(socket);
        } catch (IOException | RuntimeException failure) {
            closeQuietly(socket);
            throw failure;
        }
    }

    /**
     * Opens an authenticated guest loopback TCP stream for internal engine channels (such as
     * display or audio relays), clearing the handshake read timeout and enabling TCP_NODELAY for
     * long-lived streaming.
     */
    Socket openAuthenticatedGuestLoopback(int guestPort) throws IOException {
        if (guestPort <= 0 || guestPort > 65535 || guestPort == UmlNetworkProfile.GUEST_RELAY_PORT) {
            throw new IllegalArgumentException("invalid UML guest loopback port: " + guestPort);
        }
        return connectAuthenticatedGuest("F1", guestPort, true);
    }

    private Socket connectAuthenticatedGuest(String commandPrefix, int guestPort, boolean lowLatencyStream)
            throws IOException {
        final Attempt active;
        synchronized (lock) {
            if (closed || attempt == null || !attempt.ready || attempt.cancelled) {
                throw new IOException("UML loopback forwarding relay unavailable");
            }
            active = attempt;
        }
        Socket connection = authenticate(active.relayPort, commandPrefix, guestPort);
        boolean handedOff = false;
        try {
            if (lowLatencyStream) {
                connection.setSoTimeout(0);
                connection.setTcpNoDelay(true);
            }
            synchronized (lock) {
                if (attempt == active && !active.cancelled && !closed) {
                    handedOff = true;
                    return connection;
                }
            }
            throw new IOException("UML loopback forwarding relay replaced");
        } finally {
            if (!handedOff) {
                closeQuietly(connection);
            }
        }
    }

    private Socket authenticate(int port, Integer guestPort) throws IOException {
        return authenticate(port, "F1", guestPort);
    }

    private Socket authenticate(int port, String commandPrefix, Integer guestPort) throws IOException {
        byte[] nonce = new byte[32];
        random.nextBytes(nonce);
        String challenge = StorageContract.bytesToHex(nonce);
        Socket socket = new Socket();
        boolean authenticated = false;
        try {
            socket.connect(new InetSocketAddress(LOOPBACK, port), CONNECT_TIMEOUT_MS);
            long authDeadline = monotonicMillis() + AUTH_TIMEOUT_MS;
            var output = socket.getOutputStream();
            output.write(("H1 " + challenge + "\n").getBytes(StandardCharsets.US_ASCII));
            output.flush();
            String[] response = readLine(socket, authDeadline).split(" ", -1);
            if (response.length != 3 || !"G1".equals(response[0])
                    || !response[2].matches("[0-9a-f]{64}")
                    || !equalProof(response[1], digest("G1:" + challenge + ":" + token))) {
                throw new IOException("guest forwarding relay did not authenticate");
            }
            if (guestPort != null) {
                String proof = digest(commandPrefix + ":" + response[2] + ":" + guestPort + ":" + token);
                output.write((commandPrefix + " " + guestPort + " " + proof + "\n")
                        .getBytes(StandardCharsets.US_ASCII));
                output.flush();
                if (!"OK".equals(readLine(socket, authDeadline))) {
                    throw new IOException("guest forwarding relay declined");
                }
            }
            authenticated = true;
            return socket;
        } finally {
            if (!authenticated) closeQuietly(socket);
        }
    }

    private static String readLine(Socket socket, long deadline) throws IOException {
        InputStream input = socket.getInputStream();
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < 135; i++) {
            long remaining = deadline - monotonicMillis();
            if (remaining <= 0) throw new SocketTimeoutException("guest relay authentication timeout");
            socket.setSoTimeout((int) remaining);
            int value = input.read();
            if (value == '\n') return line.toString();
            if (value < 32 || value > 126) break;
            line.append((char) value);
        }
        throw new IOException("invalid guest forwarding reply");
    }

    private static boolean equalProof(String left, String right) {
        return MessageDigest.isEqual(left.getBytes(StandardCharsets.US_ASCII),
                right.getBytes(StandardCharsets.US_ASCII));
    }

    private static String digest(String message) {
        return StorageContract.sha256Hex(message.getBytes(StandardCharsets.US_ASCII));
    }

    private void cancelAttemptLocked(boolean intentional) {
        if (attempt != null) {
            if (intentional) attempt.intentionalCancel = true;
            if (!attempt.cancelled) {
                attempt.cancelled = true;
                disconnectServices();
                attempt.process.stopPump();
            }
        }
    }

    private static void reap(PasstProcess process) {
        long forceAt = monotonicMillis() + FORCE_AFTER_MS;
        while (!process.reap(monotonicMillis() >= forceAt)) {
            if (!sleepMillis(40L)) return;
        }
    }

    void closeAfterGuestExit() {
        final Thread running;
        synchronized (lock) {
            closed = true;
            // A stuck helper must not retain user-facing listeners, accepted
            // clients or LAN power leases while the supervisor awaits a reap.
            loopbackReadyListener = null;
            disconnectServices();
            services.clear();
            conflictingTcpTargets.clear();
            if (listenersStarted) {
                lan.close();
                forwarding.close();
                for (LoopbackEndpointRegistry.EndpointLease lease : ownedEndpoints.values()) {
                    endpointRegistry.release(lease);
                }
                ownedEndpoints.clear();
                inactive.clear();
                listenersStarted = false;
            }
            cancelAttemptLocked(true);
            lock.notifyAll();
            running = worker;
        }
        if (running != null) {
            try {
                running.join(CLOSE_TIMEOUT_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            if (running.isAlive()) {
                // Existing supervisor retains the session/root reservation until this worker reaps.
                throw new IllegalStateException("UML passt exit unconfirmed");
            }
        }
        synchronized (lock) {
            finishClose();
        }
    }

    private void finishClose() {
        // The worker and the joining owner can both reach this point. The
        // guest descriptor must stay pinned until the pump has finished.
        if (status == Status.STOPPED) return;
        closeQuietly(guestSocketCloser);
        setStatus(Status.STOPPED);
    }

    private void setStatus(Status next) {
        Status previous = status;
        status = next;
        if (previous != next) Log.i(TAG, "status=" + next.name() + " endpoint=UML_IPV4");
    }

    @Override
    public boolean supportsRule(PortForwardingRule rule) {
        return PortForwardingEngine.Live.supportsControlledTcpUdp(rule)
                && !UmlNetworkProfile.isInternalRelayPort(rule.guestPort());
    }

    @Override
    public boolean isRunning() {
        synchronized (lock) {
            return !closed && listenersStarted;
        }
    }

    private void requireListeners() throws IOException {
        if (!isRunning()) throw new IOException("UML loopback listeners unavailable");
    }

    @Override
    public void addRule(PortForwardingRule rule) throws IOException {
        synchronized (lock) {
            requireListeners();
            if (!supportsRule(rule)) throw new IOException("unsupported UML loopback forwarding rule");
            applyRuleWithLeaseLocked(rule, null);
        }
    }

    @Override
    public void replaceRule(PortForwardingRule previous, PortForwardingRule replacement) throws IOException {
        synchronized (lock) {
            requireListeners();
            if (!supportsRule(replacement)) throw new IOException("unsupported UML loopback forwarding rule");
            if (!previous.id().equals(replacement.id())) {
                throw new IOException("the previous forwarding listener is not active");
            }
            applyRuleWithLeaseLocked(replacement, previous);
        }
    }

    private void applyRuleWithLeaseLocked(PortForwardingRule target, PortForwardingRule previous)
            throws IOException {
        if (conflictsWithPrivateService(target) && services.containsKey(target.guestPort())) {
            if (target.guestPort() == WebLabGuest.PORT) {
                throw new IOException("网页预览占用此端口。请先确认预览服务已停止。");
            }
            throw new IOException("此端口正在用于仅本机可访问的服务。请先停止服务。");
        }
        if (target.isLanExposed() && readyAttempt() == null) {
            throw new IOException("实例转发通道尚未就绪，请复查后重新确认局域网访问");
        }
        lan.apply(target, binding -> {
            LoopbackEndpointRegistry.EndpointLease existing = ownedEndpoints.get(target.id());
            LoopbackEndpointRegistry.EndpointLease acquired = endpointRegistry.acquire(
                    target.protocol(), target.bindAddress(), target.hostPort(), instanceId, generation, target.id());
            try {
                if (previous != null) {
                    forwarding.replaceRule(previous, target, binding);
                } else {
                    forwarding.addRule(target, binding);
                }
            } catch (IOException | RuntimeException failure) {
                if (acquired != existing) endpointRegistry.release(acquired);
                throw failure;
            }
            ownedEndpoints.put(target.id(), acquired);
            if (conflictsWithPrivateService(target)) {
                conflictingTcpTargets.put(target.id(), target.guestPort());
            } else {
                conflictingTcpTargets.remove(target.id());
            }
            if (existing != null && existing != acquired) endpointRegistry.release(existing);
        });
        inactive.remove(target.id());
    }

    @Override
    public boolean isTransportReady() {
        return readyAttempt() != null;
    }

    @Override
    public InactiveReason inactiveReason(PortForwardingRule rule) {
        synchronized (lock) {
            return inactive.getOrDefault(rule.id(), InactiveReason.NONE);
        }
    }

    @Override
    public void pauseRule(PortForwardingRule rule) throws IOException {
        synchronized (lock) {
            requireListeners();
            removeRule(rule);
            if (!rule.isLanExposed()) inactive.put(rule.id(), InactiveReason.PAUSED);
        }
    }

    @Override
    public void removeRule(PortForwardingRule rule) throws IOException {
        synchronized (lock) {
            inactive.remove(rule.id());
            if (!forwarding.isApplied(rule)) return;
            unbindLocked(rule);
            lan.remove(rule.id());
        }
    }

    private void unbindLocked(PortForwardingRule rule) {
        forwarding.removeRule(rule);
        LoopbackEndpointRegistry.EndpointLease lease = ownedEndpoints.get(rule.id());
        if (lease != null
                && lease.protocol() == rule.protocol()
                && lease.hostPort() == rule.hostPort()
                && Objects.equals(lease.bindAddress(), rule.bindAddress())) {
            ownedEndpoints.remove(rule.id());
            conflictingTcpTargets.remove(rule.id());
            endpointRegistry.release(lease);
        }
    }

    @Override
    public void refresh() throws IOException {
        synchronized (lock) {
            requireListeners();
            refreshRequests++;
            if (attemptCount >= START_ATTEMPTS) {
                attemptCount = 0;
                lock.notifyAll();
            }
        }
        refreshRoute();
    }

    @Override
    public boolean isApplied(PortForwardingRule rule) {
        synchronized (lock) {
            return isRunning() && forwarding.isApplied(rule) && boundAddress(rule) != null;
        }
    }

    @Override
    public String boundAddress(PortForwardingRule rule) {
        synchronized (lock) {
            return rule.isLanExposed() ? lan.address(rule) : rule.bindAddress();
        }
    }

    private static long monotonicMillis() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }

    private static boolean sleepMillis(long delayMs) {
        try {
            Thread.sleep(delayMs);
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (IOException ignored) {
            // The owned descriptor is already unusable.
        }
    }

    private static PasstLauncher androidPasstLauncher() {
        return (argv, pidFile) -> {
            int[] handles = nativeSpawnPasst(argv);
            int pid = handles[0];
            ParcelFileDescriptor stream = ParcelFileDescriptor.adoptFd(handles[1]);
            return new PasstProcess() {
                @Override public int pid() { return pid; }
                @Override public void pump(int guestFd) { nativePumpPasst(guestFd, stream.getFd()); }
                @Override public void stopPump() { nativeStopPump(stream.getFd()); }
                @Override public boolean reap(boolean force) { return nativeReapPasst(pid, force); }
                @Override public void close() { closeQuietly(stream); }
            };
        };
    }

    private static final class AndroidRouteMonitor implements RouteMonitor {
        private final ConnectivityManager connectivity;

        AndroidRouteMonitor(ConnectivityManager connectivity) {
            this.connectivity = connectivity;
        }

        @Override
        public LanForwardingScope.Monitor lanMonitor() {
            return LanForwardingScope.android(connectivity);
        }

        @Override
        public HostRoute snapshot() {
            Network active = null;
            String dns = null;
            if (connectivity != null) {
                try {
                    active = connectivity.getActiveNetwork();
                    LinkProperties properties = active == null ? null : connectivity.getLinkProperties(active);
                    if (properties != null) {
                        dns = properties.getDnsServers().stream()
                                .filter(a -> a instanceof Inet4Address && !a.isLoopbackAddress()
                                        && !a.isAnyLocalAddress() && !a.isMulticastAddress())
                                .map(a -> a.getHostAddress()).findFirst().orElse(null);
                    }
                } catch (RuntimeException unavailable) {
                    // Continue with the available snapshot and report missing resolver separately.
                }
            }
            return new HostRoute(active, dns);
        }

        @Override
        public AutoCloseable observe(Runnable onChange) {
            if (connectivity == null) return () -> {};
            ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) { onChange.run(); }
                @Override public void onLost(Network network) { onChange.run(); }
                @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
                    onChange.run();
                }
            };
            connectivity.registerDefaultNetworkCallback(callback);
            return () -> connectivity.unregisterNetworkCallback(callback);
        }
    }

    private static native int[] nativeSpawnPasst(String[] argv) throws IOException;
    private static native void nativePumpPasst(int guestFd, int streamFd);
    private static native void nativeStopPump(int streamFd);
    private static native boolean nativeReapPasst(int pid, boolean force);
}
