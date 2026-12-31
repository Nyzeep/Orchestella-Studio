package io.github.nyzeep.orchestella.runtime.network;

import io.github.nyzeep.orchestella.runtime.contract.PortForwardingEngine;
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import io.github.nyzeep.orchestella.runtime.contract.Protocol;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * JVM-level live TCP & UDP socket port forwarder implementing {@link PortForwardingEngine}.
 *
 * <p>Serves dynamic port forwarding rules on {@code 127.0.0.1} or a specific approved LAN address
 * by opening host-side {@link ServerSocket} (TCP) or {@link DatagramSocket} (UDP) listeners
 * and relaying traffic to target guest endpoints. Hot-removal immediately unbinds and closes
 * the host port (Ticket 29 AC-1, AC-2).
 */
public final class SocketPortForwarder implements PortForwardingEngine, Closeable {
    public static final int MAX_UDP_SESSIONS_PER_RULE = 64;
    public static final long DEFAULT_UDP_IDLE_TIMEOUT_MS = 60_000L;
    public static final int MAX_UDP_PACKET = 65_507;

    /** Session-only, supplied by the host after network validation. Never bind the stored wildcard. */
    public record LanBinding(Inet4Address address, Predicate<InetAddress> permits) {
        public LanBinding {
            Objects.requireNonNull(permits, "permits");
            if (address == null || !(address.isSiteLocalAddress() || address.isLoopbackAddress())) {
                throw new IllegalArgumentException("a specific LAN address is required");
            }
        }
    }

    @FunctionalInterface
    public interface GuestConnector {
        Socket connect(PortForwardingRule rule) throws IOException;
    }

    public interface UdpRelaySession extends Closeable {
        void sendDatagram(byte[] data, int offset, int length) throws IOException;

        /** Blocks until one datagram is received from guest, or returns {@code null} on EOF/idle close. */
        byte[] receiveDatagram() throws IOException;
    }

    @FunctionalInterface
    public interface UdpGuestConnector {
        UdpRelaySession connectUdp(PortForwardingRule rule) throws IOException;
    }

    /** Wraps an authenticated length-prefixed ({@code uint16_be len + payload}) stream socket as a UDP session. */
    public static UdpRelaySession wrapUdpStream(Socket socket) throws IOException {
        Objects.requireNonNull(socket, "socket");
        return new StreamUdpRelaySession(socket);
    }

    private static final class StreamUdpRelaySession implements UdpRelaySession {
        private final Socket socket;
        private final DataInputStream in;
        private final DataOutputStream out;
        private final Object writeLock = new Object();

        StreamUdpRelaySession(Socket socket) throws IOException {
            this.socket = socket;
            this.in = new DataInputStream(socket.getInputStream());
            this.out = new DataOutputStream(socket.getOutputStream());
        }

        @Override
        public void sendDatagram(byte[] data, int offset, int length) throws IOException {
            if (length < 0 || length > MAX_UDP_PACKET) {
                throw new IOException("UDP datagram exceeds maximum payload size: " + length);
            }
            synchronized (writeLock) {
                out.writeShort(length);
                if (length > 0) {
                    out.write(data, offset, length);
                }
                out.flush();
            }
        }

        @Override
        public byte[] receiveDatagram() throws IOException {
            int len;
            try {
                len = in.readUnsignedShort();
            } catch (EOFException eof) {
                return null;
            }
            if (len > MAX_UDP_PACKET) {
                throw new IOException("UDP relay returned oversized datagram: " + len);
            }
            byte[] buf = new byte[len];
            if (len > 0) {
                in.readFully(buf);
            }
            return buf;
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private static final class DirectLoopbackUdpSession implements UdpRelaySession {
        private final DatagramSocket socket;
        private final byte[] recvBuf = new byte[MAX_UDP_PACKET];

        DirectLoopbackUdpSession(int guestPort, int idleTimeoutMs) throws IOException {
            this.socket = new DatagramSocket();
            this.socket.connect(new InetSocketAddress(PortForwardingRule.LOOPBACK_ADDRESS, guestPort));
            if (idleTimeoutMs > 0) {
                this.socket.setSoTimeout(idleTimeoutMs);
            }
        }

        @Override
        public void sendDatagram(byte[] data, int offset, int length) throws IOException {
            socket.send(new DatagramPacket(data, offset, length));
        }

        @Override
        public byte[] receiveDatagram() throws IOException {
            DatagramPacket packet = new DatagramPacket(recvBuf, recvBuf.length);
            try {
                socket.receive(packet);
            } catch (SocketException closed) {
                return null;
            }
            byte[] copy = new byte[packet.getLength()];
            System.arraycopy(packet.getData(), packet.getOffset(), copy, 0, packet.getLength());
            return copy;
        }

        @Override
        public void close() {
            socket.close();
        }
    }

    private static final long THROTTLE_NANOS = 1_000_000_000L;
    private static final long INITIAL_BACKOFF_MILLIS = 50L;
    private static final long MAX_BACKOFF_MILLIS = 1000L;
    private static final int MAX_CONSECUTIVE_ACCEPT_FAILURES = 10;
    private static final int RELAY_BUFFER_BYTES = 32 * 1024;
    private static final long LISTENER_CLOSE_WAIT_MILLIS = 1_000L;
    private static final int UDP_POLL_SLICE_MS = 2_000;

    /** Per-rule totals reported once at {@link #close()}. */
    private static final class Counters {
        final AtomicLong suppressed = new AtomicLong();
        final AtomicLong failures = new AtomicLong();
    }

    private static final class UdpNatEntry {
        final InetSocketAddress clientAddress;
        final UdpRelaySession upstream;
        final AtomicLong lastActivityMillis;
        final AtomicBoolean closed = new AtomicBoolean();
        volatile Future<?> readerFuture;

        UdpNatEntry(InetSocketAddress clientAddress, UdpRelaySession upstream, long nowMillis) {
            this.clientAddress = clientAddress;
            this.upstream = upstream;
            this.lastActivityMillis = new AtomicLong(nowMillis);
        }

        void touch(long nowMillis) {
            lastActivityMillis.set(nowMillis);
        }

        void closeUpstream() {
            if (closed.compareAndSet(false, true)) closeQuietly(upstream);
        }

        void close() {
            closeUpstream();
            Future<?> future = readerFuture;
            if (future != null) {
                future.cancel(true);
            }
        }
    }

    private final Map<String, ActiveListener> listeners = new ConcurrentHashMap<>();
    private final Set<ActiveListener> draining = ConcurrentHashMap.newKeySet();
    private final Map<String, Counters> counters = new ConcurrentHashMap<>();
    /** One slot per throttle key: {@code [0] = last emit nanoTime} ({@code Long.MIN_VALUE} = never). */
    private final Map<String, long[]> throttle = new ConcurrentHashMap<>();
    private final PortForwardingObserver observer;
    private final GuestConnector connector;
    private final UdpGuestConnector udpConnector;
    private final Semaphore connectionSlots;
    private final int idleTimeoutMillis;
    private final long udpIdleTimeoutMillis;
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "orchestella-port-forwarder");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean running = true;
    private volatile boolean summaryEmitted;

    /** Counts only. A diagnostic consumer must return immediately and may run on either relay thread. */
    @FunctionalInterface
    interface TransferObserver {
        void onTransfer(long connection, boolean upload, long flushedBytes, boolean endOfStream);
    }

    private static final class TransferTrace {
        final AtomicLong connections = new AtomicLong();
        volatile TransferObserver observer;

        TransferTrace(TransferObserver observer) {
            this.observer = Objects.requireNonNull(observer);
        }

        void report(long connection, boolean upload, long total, boolean eof) {
            TransferObserver current = observer;
            if (current == null) return;
            try {
                current.onTransfer(connection, upload, total, eof);
            } catch (RuntimeException ignored) {
                // The connection must survive a failed diagnostic consumer.
                observer = null;
            }
        }
    }

    private static final class ActiveListener {
        final ServerSocket serverSocket;
        final DatagramSocket datagramSocket;
        final LanBinding binding;
        final Set<Socket> clients = ConcurrentHashMap.newKeySet();
        final Set<Socket> upstreams = ConcurrentHashMap.newKeySet();
        final ConcurrentHashMap<InetSocketAddress, UdpNatEntry> udpSessions = new ConcurrentHashMap<>();
        // Guarded by this listener. Even switching A -> B -> A invalidates a pending handshake.
        long udpGeneration;
        final AtomicBoolean closed = new AtomicBoolean(false);
        volatile PortForwardingRule rule;
        volatile TransferTrace trace;
        volatile Future<?> acceptFuture;
        volatile Thread acceptThread;

        ActiveListener(ServerSocket serverSocket, PortForwardingRule rule, LanBinding binding) {
            this.serverSocket = serverSocket;
            this.datagramSocket = null;
            this.rule = rule;
            this.binding = binding;
        }

        ActiveListener(DatagramSocket datagramSocket, PortForwardingRule rule, LanBinding binding) {
            this.serverSocket = null;
            this.datagramSocket = datagramSocket;
            this.rule = rule;
            this.binding = binding;
        }

        boolean permits(InetAddress peer) {
            return !closed.get() && (binding == null || binding.permits().test(peer));
        }

        boolean isClosed() {
            if (closed.get()) return true;
            if (serverSocket != null) return serverSocket.isClosed();
            return datagramSocket == null || datagramSocket.isClosed();
        }

        synchronized void replaceTarget(PortForwardingRule next) {
            stopTrace();
            boolean invalidate = datagramSocket != null && rule.guestPort() != next.guestPort();
            rule = next;
            if (invalidate) clearUdpSessions();
        }

        synchronized void stopTrace() {
            if (trace != null) trace.observer = null;
            trace = null;
        }

        synchronized void clearUdpSessions() {
            udpGeneration++;
            for (UdpNatEntry entry : udpSessions.values()) entry.close();
            udpSessions.clear();
        }

        boolean owns(UdpNatEntry entry) {
            return !closed.get() && !entry.closed.get() && udpSessions.get(entry.clientAddress) == entry;
        }

        void closeSockets() {
            closed.set(true);
            stopTrace();
            if (serverSocket != null) {
                closeQuietly(serverSocket);
            }
            if (datagramSocket != null) {
                datagramSocket.close();
            }
            for (Socket client : clients) closeQuietly(client);
            // A client may already have sent FIN. Closing it again does not
            // interrupt a thread blocked on the other half of its upstream.
            for (Socket target : upstreams) closeQuietly(target);
            clearUdpSessions();
            Thread thread = acceptThread;
            if (thread != null && thread != Thread.currentThread()) {
                thread.interrupt();
            }
        }

        void awaitAcceptExit() {
            Future<?> future = acceptFuture;
            if (future == null || future.isDone() || Thread.currentThread() == acceptThread) {
                return;
            }
            try {
                future.get(LISTENER_CLOSE_WAIT_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (CancellationException | ExecutionException | TimeoutException ignored) {
                // Best-effort bound while waiting for accept/receive to finish unwinding the native fd.
            }
        }
    }

    public SocketPortForwarder() {
        this(PortForwardingObserver.NOOP);
    }

    /** Reports forwarding failures to {@code observer}; {@code null} behaves like NOOP. */
    public SocketPortForwarder(PortForwardingObserver observer) {
        this(rule -> new Socket(PortForwardingRule.LOOPBACK_ADDRESS, rule.guestPort()),
                null,
                Integer.MAX_VALUE,
                0,
                DEFAULT_UDP_IDLE_TIMEOUT_MS,
                observer);
    }

    /** Loopback TCP + UDP forwarder for contract verification without an explicit UML relay. */
    public static SocketPortForwarder loopbackTcpUdp() {
        return new SocketPortForwarder(
                rule -> new Socket(PortForwardingRule.LOOPBACK_ADDRESS, rule.guestPort()),
                rule -> new DirectLoopbackUdpSession(rule.guestPort(), (int) DEFAULT_UDP_IDLE_TIMEOUT_MS),
                Integer.MAX_VALUE,
                0,
                DEFAULT_UDP_IDLE_TIMEOUT_MS,
                PortForwardingObserver.NOOP);
    }

    /** Route an approved LAN endpoint to the gateway's private listener on the same host port. */
    public static SocketPortForwarder gatewayRelay(
            BooleanSupplier gatewayAlive, int maxConnections, int idleTimeoutMillis) {
        return new SocketPortForwarder(
                rule -> {
                    if (!gatewayAlive.getAsBoolean()) throw new IOException("gateway is not running");
                    return new Socket(PortForwardingRule.LOOPBACK_ADDRESS, rule.hostPort());
                },
                rule -> {
                    if (!gatewayAlive.getAsBoolean()) throw new IOException("gateway is not running");
                    return new DirectLoopbackUdpSession(rule.hostPort(), (int) DEFAULT_UDP_IDLE_TIMEOUT_MS);
                },
                maxConnections, idleTimeoutMillis);
    }

    public SocketPortForwarder(GuestConnector connector, int maxConnections, int idleTimeoutMillis) {
        this(connector, null, maxConnections, idleTimeoutMillis, DEFAULT_UDP_IDLE_TIMEOUT_MS,
                PortForwardingObserver.NOOP);
    }

    public SocketPortForwarder(
            GuestConnector connector,
            UdpGuestConnector udpConnector,
            int maxConnections,
            int idleTimeoutMillis) {
        this(connector, udpConnector, maxConnections, idleTimeoutMillis, DEFAULT_UDP_IDLE_TIMEOUT_MS,
                PortForwardingObserver.NOOP);
    }

    public SocketPortForwarder(
            GuestConnector connector,
            UdpGuestConnector udpConnector,
            int maxConnections,
            int idleTimeoutMillis,
            long udpIdleTimeoutMillis,
            PortForwardingObserver observer) {
        this.connector = Objects.requireNonNull(connector, "connector");
        this.udpConnector = udpConnector;
        this.connectionSlots = new Semaphore(maxConnections);
        this.idleTimeoutMillis = idleTimeoutMillis;
        this.udpIdleTimeoutMillis = udpIdleTimeoutMillis > 0 ? udpIdleTimeoutMillis : DEFAULT_UDP_IDLE_TIMEOUT_MS;
        this.observer = observer == null ? PortForwardingObserver.NOOP : observer;
    }

    @Override
    public void addRule(PortForwardingRule rule) throws IOException {
        addRule(rule, null);
    }

    public void addRule(PortForwardingRule rule, LanBinding binding) throws IOException {
        Objects.requireNonNull(rule, "rule");
        validateRule(rule, binding);
        Set<ActiveListener> alreadyAwaited = new HashSet<>();
        ActiveListener replaced;
        while (true) {
            List<ActiveListener> pending;
            synchronized (this) {
                if (!running) {
                    throw new IOException("SocketPortForwarder is closed");
                }
                ActiveListener previous = listeners.get(rule.id());
                if (previous != null
                        && previous.isClosed()
                        && conflictsOnHostEndpoint(previous.rule, rule)) {
                    draining.add(previous);
                }
                pending = drainingForListener(rule, alreadyAwaited);
                if (pending == null) {
                    replaced = addRuleLocked(rule, binding);
                    break;
                }
            }
            alreadyAwaited.addAll(pending);
            awaitDraining(pending);
        }
        if (replaced != null) {
            awaitDraining(List.of(replaced));
        }
    }

    private ActiveListener addRuleLocked(PortForwardingRule rule, LanBinding binding) throws IOException {
        if (!running) {
            throw new IOException("SocketPortForwarder is closed");
        }

        ActiveListener previous = listeners.get(rule.id());
        if (previous != null && !previous.isClosed() && previous.rule.hasSameListener(rule)) {
            if (previous.binding != binding) throw new IOException("LAN authorization changed");
            previous.replaceTarget(rule);
            notify(() -> observer.onListenerReplaced(rule.id(), rule.hostPort()));
            return null;
        }

        InetAddress bindAddr = binding != null ? binding.address()
                : InetAddress.getByName(PortForwardingRule.LOOPBACK_ADDRESS);
        ActiveListener listener;
        if (rule.protocol() == Protocol.TCP) {
            ServerSocket serverSocket = new ServerSocket();
            try {
                serverSocket.setReuseAddress(true);
                serverSocket.bind(new InetSocketAddress(bindAddr, rule.hostPort()), 50);
            } catch (IOException | RuntimeException failure) {
                closeQuietly(serverSocket);
                throw failure;
            }
            listener = new ActiveListener(serverSocket, rule, binding);
        } else {
            DatagramSocket datagramSocket = new DatagramSocket(null);
            try {
                datagramSocket.setReuseAddress(false);
                datagramSocket.bind(new InetSocketAddress(bindAddr, rule.hostPort()));
                int sliceMs = (int) Math.min(UDP_POLL_SLICE_MS, udpIdleTimeoutMillis);
                datagramSocket.setSoTimeout(Math.max(100, sliceMs));
            } catch (IOException | RuntimeException failure) {
                datagramSocket.close();
                throw failure;
            }
            listener = new ActiveListener(datagramSocket, rule, binding);
        }

        listeners.put(rule.id(), listener);
        counters.computeIfAbsent(rule.id(), id -> new Counters());
        try {
            listener.acceptFuture = executor.submit(
                    rule.protocol() == Protocol.TCP
                            ? () -> acceptLoop(listener)
                            : () -> udpLoop(listener));
        } catch (RejectedExecutionException rejected) {
            listeners.remove(rule.id(), listener);
            listener.closeSockets();
            throw new IOException("SocketPortForwarder is closed", rejected);
        }
        if (previous != null) {
            previous.closeSockets();
            draining.add(previous);
            notify(() -> observer.onListenerReplaced(rule.id(), rule.hostPort()));
        }
        return previous;
    }

    @Override
    public void removeRule(PortForwardingRule rule) {
        Objects.requireNonNull(rule, "rule");
        ActiveListener removed = null;
        synchronized (this) {
            ActiveListener listener = listeners.get(rule.id());
            if (listener != null && listener.rule.equals(rule) && listeners.remove(rule.id(), listener)) {
                listener.closeSockets();
                draining.add(listener);
                removed = listener;
            }
        }
        if (removed != null) {
            awaitDraining(List.of(removed));
        }
    }

    public void replaceRule(PortForwardingRule previous, PortForwardingRule replacement)
            throws IOException {
        replaceRule(previous, replacement, null);
    }

    public void replaceRule(PortForwardingRule previous, PortForwardingRule replacement, LanBinding binding)
            throws IOException {
        Objects.requireNonNull(previous, "previous");
        Objects.requireNonNull(replacement, "replacement");
        validateRule(replacement, binding);
        ActiveListener overlappingPrevious = null;
        synchronized (this) {
            if (!previous.id().equals(replacement.id()) || !isApplied(previous)) {
                throw new IOException("the previous forwarding listener is not active");
            }
            ActiveListener current = listeners.get(previous.id());
            if (current != null
                    && !current.isClosed()
                    && !current.rule.hasSameListener(replacement)
                    && conflictsOnHostEndpoint(current.rule, replacement)) {
                // Close & drain an overlapping listener on the same (protocol, hostPort) before
                // binding e.g. 127.0.0.1:P -> 0.0.0.0:P, restoring previous if the new bind fails.
                listeners.remove(previous.id(), current);
                current.closeSockets();
                draining.add(current);
                overlappingPrevious = current;
            }
        }
        if (overlappingPrevious != null) {
            awaitDraining(List.of(overlappingPrevious));
            try {
                addRule(replacement, binding);
                return;
            } catch (IOException | RuntimeException failure) {
                try {
                    addRule(previous, overlappingPrevious.binding);
                } catch (IOException | RuntimeException ignored) {
                }
                throw failure;
            }
        }
        Set<ActiveListener> alreadyAwaited = new HashSet<>();
        ActiveListener replaced;
        while (true) {
            List<ActiveListener> pending;
            synchronized (this) {
                if (!previous.id().equals(replacement.id()) || !isApplied(previous)) {
                    throw new IOException("the previous forwarding listener is not active");
                }
                pending = drainingForListener(replacement, alreadyAwaited);
                if (pending == null) {
                    replaced = addRuleLocked(replacement, binding);
                    break;
                }
            }
            alreadyAwaited.addAll(pending);
            awaitDraining(pending);
        }
        if (replaced != null) {
            awaitDraining(List.of(replaced));
        }
    }

    private List<ActiveListener> drainingForListener(
            PortForwardingRule target, Set<ActiveListener> alreadyAwaited) {
        List<ActiveListener> pending = null;
        Thread current = Thread.currentThread();
        for (ActiveListener listener : draining) {
            if (conflictsOnHostEndpoint(listener.rule, target)
                    && listener.acceptThread != current
                    && !alreadyAwaited.contains(listener)) {
                if (pending == null) {
                    pending = new ArrayList<>();
                }
                pending.add(listener);
            }
        }
        return pending;
    }

    private static boolean conflictsOnHostEndpoint(PortForwardingRule a, PortForwardingRule b) {
        return a.protocol() == b.protocol()
                && a.hostPort() == b.hostPort()
                && isAddressOverlap(a.bindAddress(), b.bindAddress());
    }

    private static boolean isAddressOverlap(String addr1, String addr2) {
        if (Objects.equals(addr1, addr2)) {
            return true;
        }
        return PortForwardingRule.LAN_EXPOSED_ADDRESS.equals(addr1)
                || PortForwardingRule.LAN_EXPOSED_ADDRESS.equals(addr2);
    }

    private void awaitDraining(List<ActiveListener> pending) {
        for (ActiveListener listener : pending) {
            try {
                listener.awaitAcceptExit();
            } finally {
                if (listener.acceptFuture == null || listener.acceptFuture.isDone()) {
                    draining.remove(listener);
                }
            }
        }
    }

    private void validateRule(PortForwardingRule rule, LanBinding binding) throws IOException {
        if (rule.isLanExposed() != (binding != null)) {
            throw new IOException("LAN forwarding requires a current, approved network");
        }
        if (rule.protocol() != Protocol.TCP && rule.protocol() != Protocol.UDP) {
            throw new IOException("SocketPortForwarder supports TCP and UDP rules only");
        }
        if (rule.protocol() == Protocol.UDP && udpConnector == null) {
            throw new IOException("UDP forwarding connector is unavailable");
        }
        boolean validBind = PortForwardingRule.LOOPBACK_ADDRESS.equals(rule.bindAddress())
                || (PortForwardingRule.LAN_EXPOSED_ADDRESS.equals(rule.bindAddress())
                        && rule.isLanExposed());
        if (!validBind) {
            throw new IOException("SocketPortForwarder only permits 127.0.0.1 or confirmed 0.0.0.0");
        }
        if (PortForwardingRule.isReservedHostPort(rule.hostPort())) {
            throw new IOException("host port is reserved for the compiler bridge");
        }
    }

    public boolean isApplied(PortForwardingRule rule) {
        ActiveListener active = listeners.get(rule.id());
        return running && active != null && !active.isClosed() && active.rule.equals(rule);
    }

    /** Opt in for new connections on this exact private editor listener. No addresses or data escape. */
    AutoCloseable observeEditorTransfers(PortForwardingRule rule, TransferObserver observer) {
        if (rule.protocol() != Protocol.TCP || rule.isLanExposed() || rule.guestPort() != 8080
                || !rule.id().startsWith("private-8080-")) {
            throw new IllegalArgumentException("private editor rule required");
        }
        ActiveListener listener = listeners.get(rule.id());
        if (listener == null) throw new IllegalStateException("listener unavailable");
        synchronized (listener) {
            if (!running || listeners.get(rule.id()) != listener || listener.isClosed()
                    || listener.rule != rule || listener.trace != null) {
                throw new IllegalStateException("listener unavailable");
            }
            var registration = new TransferTrace(observer);
            listener.trace = registration;
            return () -> {
                synchronized (listener) {
                    if (listener.trace == registration) listener.stopTrace();
                }
            };
        }
    }

    /** Returns the active UDP NAT session count for a rule (useful for testing/diagnostics). */
    public int activeUdpSessionCount(String ruleId) {
        ActiveListener active = listeners.get(ruleId);
        return active != null ? active.udpSessions.size() : 0;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public void close() {
        List<ActiveListener> toAwait;
        synchronized (this) {
            running = false;
            List<ActiveListener> activeListeners = new ArrayList<>(listeners.values());
            listeners.clear();
            for (ActiveListener listener : activeListeners) {
                listener.closeSockets();
                draining.add(listener);
            }
            for (Runnable unstarted : executor.shutdownNow()) {
                if (unstarted instanceof Future<?>) {
                    ((Future<?>) unstarted).cancel(false);
                }
            }
            toAwait = new ArrayList<>(draining);
        }
        awaitDraining(toAwait);
        emitSummaryOnce();
    }

    private synchronized void emitSummaryOnce() {
        if (!summaryEmitted) {
            summaryEmitted = true;
            for (Map.Entry<String, Counters> entry : counters.entrySet()) {
                String ruleId = entry.getKey();
                Counters ruleCounters = entry.getValue();
                long suppressedEvents = ruleCounters.suppressed.get();
                long failures = ruleCounters.failures.get();
                notify(() -> observer.onSummary(ruleId, suppressedEvents, failures));
            }
            throttle.clear();
        }
    }

    private void acceptLoop(ActiveListener listener) {
        listener.acceptThread = Thread.currentThread();
        try {
            int consecutiveFailures = 0;
            long backoffMillis = INITIAL_BACKOFF_MILLIS;
            while (running && !listener.closed.get() && !listener.serverSocket.isClosed()) {
                try {
                    Socket clientSocket = listener.serverSocket.accept();
                    consecutiveFailures = 0;
                    backoffMillis = INITIAL_BACKOFF_MILLIS;
                    if (!listener.permits(clientSocket.getInetAddress()) || !connectionSlots.tryAcquire()) {
                        closeQuietly(clientSocket);
                        continue;
                    }
                    listener.clients.add(clientSocket);
                    if (listener.closed.get() || listener.serverSocket.isClosed()) {
                        releaseClient(listener, clientSocket);
                        continue;
                    }
                    try {
                        executor.submit(() -> handleClient(clientSocket, listener, listener.rule));
                    } catch (RejectedExecutionException stopping) {
                        releaseClient(listener, clientSocket);
                    }
                } catch (SocketException closedByUs) {
                    break;
                } catch (IOException failure) {
                    if (listener.closed.get() || listener.serverSocket.isClosed()) {
                        break;
                    }
                    consecutiveFailures++;
                    boolean fatal = consecutiveFailures >= MAX_CONSECUTIVE_ACCEPT_FAILURES;
                    recordFailure(listener.rule.id());
                    if (fatal || shouldEmit(listener.rule.id(), "accept", failure)) {
                        notify(() -> observer.onAcceptFailure(
                                listener.rule.id(), listener.rule.hostPort(), failure, fatal));
                    }
                    if (fatal) {
                        draining.add(listener);
                        listener.closeSockets();
                        listeners.remove(listener.rule.id(), listener);
                        break;
                    }
                    if (!backoff(backoffMillis)) {
                        break;
                    }
                    backoffMillis = Math.min(backoffMillis * 2, MAX_BACKOFF_MILLIS);
                }
            }
        } finally {
            listener.acceptThread = null;
            draining.remove(listener);
        }
    }

    private void udpLoop(ActiveListener listener) {
        listener.acceptThread = Thread.currentThread();
        byte[] buffer = new byte[MAX_UDP_PACKET];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        long sweepInterval = Math.min(UDP_POLL_SLICE_MS, udpIdleTimeoutMillis);
        long lastSweep = monotonicMillis();
        try {
            while (running && !listener.closed.get() && !listener.datagramSocket.isClosed()) {
                try {
                    packet.setLength(buffer.length);
                    listener.datagramSocket.receive(packet);
                    long now = monotonicMillis();
                    if (now - lastSweep >= sweepInterval) {
                        sweepIdleUdpSessions(listener, now);
                        lastSweep = now;
                    }

                    if (!listener.permits(packet.getAddress())) continue;
                    InetSocketAddress clientAddr = new InetSocketAddress(
                            packet.getAddress(), packet.getPort());
                    PortForwardingRule rule = listener.rule;
                    UdpNatEntry entry = getOrCreateUdpSession(listener, clientAddr, rule, now);
                    if (entry != null && listener.owns(entry) && listener.permits(packet.getAddress())) {
                        entry.touch(monotonicMillis());
                        try {
                            entry.upstream.sendDatagram(
                                    packet.getData(), packet.getOffset(), packet.getLength());
                        } catch (IOException sendFailure) {
                            if (!listener.udpSessions.remove(clientAddr, entry)) continue;
                            entry.close();
                            recordFailure(rule.id());
                            if (shouldEmit(rule.id(), "udp-send", sendFailure)) {
                                notify(() -> observer.onClientFailure(
                                        rule.id(), rule.guestPort(), sendFailure));
                            }
                        }
                    }
                } catch (SocketTimeoutException idleTick) {
                    lastSweep = monotonicMillis();
                    sweepIdleUdpSessions(listener, lastSweep);
                } catch (SocketException closedByUs) {
                    break;
                } catch (IOException failure) {
                    if (listener.closed.get() || listener.datagramSocket.isClosed()) {
                        break;
                    }
                    recordFailure(listener.rule.id());
                    if (shouldEmit(listener.rule.id(), "udp-recv", failure)) {
                        notify(() -> observer.onAcceptFailure(
                                listener.rule.id(), listener.rule.hostPort(), failure, false));
                    }
                }
            }
        } finally {
            listener.clearUdpSessions();
            listener.acceptThread = null;
            draining.remove(listener);
        }
    }

    private UdpNatEntry getOrCreateUdpSession(
            ActiveListener listener,
            InetSocketAddress clientAddr,
            PortForwardingRule rule,
            long now) {
        final long generation;
        synchronized (listener) {
            if (listener.isClosed() || listener.rule != rule) return null;
            UdpNatEntry existing = listener.udpSessions.get(clientAddr);
            if (existing != null) return existing;
            generation = listener.udpGeneration;
        }
        if (listener.udpSessions.size() >= MAX_UDP_SESSIONS_PER_RULE) {
            sweepIdleUdpSessions(listener, now);
            if (listener.udpSessions.size() >= MAX_UDP_SESSIONS_PER_RULE) {
                evictOldestUdpSession(listener);
            }
        }
        if (listener.udpSessions.size() >= MAX_UDP_SESSIONS_PER_RULE) {
            return null;
        }
        final UdpRelaySession upstream;
        try {
            upstream = udpConnector.connectUdp(rule);
        } catch (IOException connectFailure) {
            recordFailure(rule.id());
            if (shouldEmit(rule.id(), "udp-connect", connectFailure)) {
                notify(() -> observer.onClientFailure(rule.id(), rule.guestPort(), connectFailure));
            }
            return null;
        }
        // connectUdp may block on authentication. Only publish into the original generation
        // and install the reader before replacement or teardown can detach this entry.
        UdpNatEntry entry = new UdpNatEntry(clientAddr, upstream, monotonicMillis());
        synchronized (listener) {
            if (running && !listener.isClosed() && listener.udpGeneration == generation) {
                listener.udpSessions.put(clientAddr, entry); // single receive loop per listener
                try {
                    entry.readerFuture = executor.submit(() -> udpReturnLoop(listener, entry, rule));
                    return entry;
                } catch (RejectedExecutionException stopping) {
                    listener.udpSessions.remove(clientAddr, entry);
                }
            }
        }
        entry.close();
        return null;
    }

    private void udpReturnLoop(ActiveListener listener, UdpNatEntry entry, PortForwardingRule rule) {
        try {
            while (running && listener.owns(entry)) {
                byte[] payload = entry.upstream.receiveDatagram();
                if (payload == null || !listener.owns(entry)
                        || !listener.permits(entry.clientAddress.getAddress())) {
                    break;
                }
                entry.touch(monotonicMillis());
                DatagramPacket response = new DatagramPacket(
                        payload, payload.length, entry.clientAddress);
                listener.datagramSocket.send(response);
            }
        } catch (IOException failure) {
            if (running && listener.owns(entry)) {
                recordFailure(rule.id());
                if (shouldEmit(rule.id(), "udp-relay", failure)) {
                    notify(() -> observer.onRelayFailure(rule.id(), "s2c", failure));
                }
            }
        } finally {
            listener.udpSessions.remove(entry.clientAddress, entry);
            entry.closeUpstream();
        }
    }

    private static long monotonicMillis() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }

    private void sweepIdleUdpSessions(ActiveListener listener, long nowMillis) {
        Iterator<Map.Entry<InetSocketAddress, UdpNatEntry>> it =
                listener.udpSessions.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<InetSocketAddress, UdpNatEntry> pair = it.next();
            UdpNatEntry entry = pair.getValue();
            if (nowMillis - entry.lastActivityMillis.get() >= udpIdleTimeoutMillis) {
                if (listener.udpSessions.remove(pair.getKey(), entry)) {
                    entry.close();
                }
            }
        }
    }

    private void evictOldestUdpSession(ActiveListener listener) {
        Map.Entry<InetSocketAddress, UdpNatEntry> oldest = null;
        for (Map.Entry<InetSocketAddress, UdpNatEntry> candidate : listener.udpSessions.entrySet()) {
            if (oldest == null
                    || candidate.getValue().lastActivityMillis.get()
                            < oldest.getValue().lastActivityMillis.get()) {
                oldest = candidate;
            }
        }
        if (oldest != null && listener.udpSessions.remove(oldest.getKey(), oldest.getValue())) {
            oldest.getValue().close();
        }
    }

    /** Sleeps between accept retries; returns false when the thread was asked to stop. */
    private static boolean backoff(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void handleClient(Socket clientSocket, ActiveListener listener, PortForwardingRule rule) {
        Socket upstream = null;
        try (clientSocket) {
            InetAddress peer = clientSocket.getInetAddress();
            BooleanSupplier authorized = () -> listener.permits(peer);
            if (!authorized.getAsBoolean()) return;
            try (Socket targetSocket = connector.connect(rule)) {
                upstream = targetSocket;
                listener.upstreams.add(targetSocket);
                // A concurrent revocation may have finished while connect was pending.
                if (!authorized.getAsBoolean()) return;
                clientSocket.setSoTimeout(idleTimeoutMillis);
                targetSocket.setSoTimeout(idleTimeoutMillis);
                clientSocket.setTcpNoDelay(true);
                targetSocket.setTcpNoDelay(true);
                TransferTrace candidate = listener.trace;
                TransferTrace trace = listener.rule == rule ? candidate : null;
                long connection = trace == null ? 0 : trace.connections.incrementAndGet();
                Thread upload = new Thread(
                        () -> relay(clientSocket, targetSocket, rule, true, authorized, trace, connection), "forward-c2s");
                upload.setDaemon(true);
                upload.start();
                relay(targetSocket, clientSocket, rule, false, authorized, trace, connection);
                upload.join();
            }
        } catch (IOException failure) {
            recordFailure(rule.id());
            if (shouldEmit(rule.id(), "client", failure)) {
                notify(() -> observer.onClientFailure(rule.id(), rule.guestPort(), failure));
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException failure) {
            recordFailure(rule.id());
            IOException reported = new IOException("client-handler-crashed", failure);
            if (shouldEmit(rule.id(), "client-crash", reported)) {
                notify(() -> observer.onClientFailure(rule.id(), rule.guestPort(), reported));
            }
            throw failure;
        } finally {
            if (upstream != null) listener.upstreams.remove(upstream);
            releaseClient(listener, clientSocket);
        }
    }

    private void releaseClient(ActiveListener listener, Socket client) {
        closeQuietly(client);
        listener.clients.remove(client);
        connectionSlots.release();
    }

    private static void closeQuietly(Closeable resource) {
        if (resource == null) return;
        try {
            resource.close();
        } catch (IOException ignored) {
            // Continue closing other owned sockets.
        }
    }

    private void relay(Socket source, Socket dest, PortForwardingRule rule, boolean upload,
            BooleanSupplier authorized, TransferTrace trace, long connection) {
        try {
            InputStream in = source.getInputStream();
            OutputStream out = dest.getOutputStream();
            byte[] buf = new byte[RELAY_BUFFER_BYTES];
            int n;
            long flushed = 0;
            while ((n = in.read(buf)) != -1) {
                // Reads may outlive the grant while another rule is waiting for gateway cleanup.
                if (!authorized.getAsBoolean()) {
                    closeQuietly(source);
                    closeQuietly(dest);
                    return;
                }
                out.write(buf, 0, n);
                out.flush();
                if (trace != null) {
                    flushed += n;
                    trace.report(connection, upload, flushed, false);
                }
            }
            dest.shutdownOutput();
            if (trace != null) trace.report(connection, upload, flushed, true);
        } catch (IOException failure) {
            if (running && !source.isClosed() && !dest.isClosed()) {
                String direction = upload ? "c2s" : "s2c";
                recordFailure(rule.id());
                if (shouldEmit(rule.id(), "relay-" + direction, failure)) {
                    notify(() -> observer.onRelayFailure(rule.id(), direction, failure));
                }
            }
            closeQuietly(source);
            closeQuietly(dest);
        }
    }

    private void recordFailure(String ruleId) {
        counters.computeIfAbsent(ruleId, id -> new Counters()).failures.incrementAndGet();
    }

    private boolean shouldEmit(String ruleId, String eventKind, IOException cause) {
        String key = ruleId + "|" + eventKind + "|" + cause.getClass().getSimpleName();
        long[] slot = throttle.computeIfAbsent(key, unused -> new long[] {Long.MIN_VALUE});
        long now = System.nanoTime();
        synchronized (slot) {
            long last = slot[0];
            if (last != Long.MIN_VALUE && now - last < THROTTLE_NANOS) {
                counters.computeIfAbsent(ruleId, id -> new Counters()).suppressed.incrementAndGet();
                return false;
            }
            slot[0] = now;
            return true;
        }
    }

    private void notify(Runnable event) {
        try {
            event.run();
        } catch (RuntimeException ignored) {
            // Best-effort diagnostics: a broken observer cannot be allowed to stop forwarding.
        }
    }
}
