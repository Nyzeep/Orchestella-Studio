package io.github.nyzeep.orchestella;

import android.os.SystemClock;
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/** Bounded TCP relay, never an SSH implementation or arbitrary LAN forwarder. */
final class LanSshRelay implements Closeable {
    private static final int BANNER_MS = 5000;
    private static final int MAX_SOCKET_TIMEOUT_SLICE_MS = 5000;

    /** Immutable snapshot of one tracked LAN SSH client connection. */
    static final class ClientConnection {
        final String id;
        final String remoteAddress;
        final int remotePort;
        final long connectedAtMillis;
        final long lastActivityMillis;
        final long bytesToGuest;
        final long bytesFromGuest;

        ClientConnection(
                String id,
                String remoteAddress,
                int remotePort,
                long connectedAtMillis,
                long lastActivityMillis,
                long bytesToGuest,
                long bytesFromGuest) {
            this.id = id;
            this.remoteAddress = remoteAddress;
            this.remotePort = remotePort;
            this.connectedAtMillis = connectedAtMillis;
            this.lastActivityMillis = lastActivityMillis;
            this.bytesToGuest = bytesToGuest;
            this.bytesFromGuest = bytesFromGuest;
        }

        Map<String, Object> toMap() {
            Map<String, Object> map = new HashMap<>();
            map.put("id", id);
            map.put("remoteAddress", remoteAddress);
            map.put("remotePort", remotePort);
            map.put("connectedAtMillis", connectedAtMillis);
            map.put("lastActivityMillis", lastActivityMillis);
            map.put("bytesToGuest", bytesToGuest);
            map.put("bytesFromGuest", bytesFromGuest);
            return map;
        }
    }

    private static final class ActiveClient {
        final String id;
        final String remoteAddress;
        final int remotePort;
        final long connectedAtMillis;
        final AtomicLong lastActivityMillis;
        final AtomicLong lastActivityElapsedMs;
        final LongSupplier elapsedClockMs;
        final AtomicLong bytesToGuest = new AtomicLong();
        final AtomicLong bytesFromGuest = new AtomicLong();
        final Socket clientSocket;
        final Socket guestSocket;

        ActiveClient(
                String id,
                Socket clientSocket,
                Socket guestSocket,
                long nowMs,
                LongSupplier elapsedClockMs) {
            this.id = id;
            InetAddress remote = clientSocket.getInetAddress();
            this.remoteAddress = remote != null ? remote.getHostAddress() : "";
            this.remotePort = clientSocket.getPort();
            this.connectedAtMillis = nowMs;
            this.elapsedClockMs = elapsedClockMs;
            this.lastActivityMillis = new AtomicLong(nowMs);
            this.lastActivityElapsedMs = new AtomicLong(elapsedClockMs.getAsLong());
            this.clientSocket = clientSocket;
            this.guestSocket = guestSocket;
        }

        void touchActivity() {
            lastActivityMillis.set(System.currentTimeMillis());
            lastActivityElapsedMs.set(elapsedClockMs.getAsLong());
        }

        boolean isIdleFor(long timeoutMs, long nowElapsedMs) {
            return (nowElapsedMs - lastActivityElapsedMs.get()) >= timeoutMs;
        }

        ClientConnection snapshot() {
            return new ClientConnection(
                    id,
                    remoteAddress,
                    remotePort,
                    connectedAtMillis,
                    lastActivityMillis.get(),
                    bytesToGuest.get(),
                    bytesFromGuest.get());
        }

        void closeSockets() {
            closeQuietly(clientSocket);
            closeQuietly(guestSocket);
        }
    }

    interface EndpointOps {
        ServerSocket bind(LanSshPolicy.Subnet subnet, int port, int backlog) throws IOException;
        boolean permits(LanSshPolicy.Subnet subnet, Socket client);
    }

    static final EndpointOps PRODUCTION_ENDPOINT_OPS = new EndpointOps() {
        @Override
        public ServerSocket bind(LanSshPolicy.Subnet subnet, int port, int backlog) throws IOException {
            ServerSocket ss = new ServerSocket();
            try {
                ss.setReuseAddress(false);
                ss.bind(new InetSocketAddress(subnet.address, port), backlog);
                return ss;
            } catch (IOException | RuntimeException failure) {
                closeQuietly(ss);
                throw failure;
            }
        }

        @Override
        public boolean permits(LanSshPolicy.Subnet subnet, Socket client) {
            return subnet != null
                    && subnet.address.equals(client.getLocalAddress())
                    && subnet.permits(client.getInetAddress());
        }
    };

    private final Object listenerLock = new Object();
    private final Object clientCountNotifyLock = new Object();
    private volatile LanSshPolicy.Subnet currentSubnet;
    private volatile ServerSocket listener;
    private final int listenPort;
    private final int targetPort;
    private final String marker;
    private final int maxClients;
    private final long idleTimeoutMs;
    private final Predicate<InetAddress> peerAllowFilter;
    private final EndpointOps endpointOps;
    private final LongSupplier clockMs;
    private final BooleanSupplier current;
    private final Runnable onFailure;
    private final IntConsumer onClientCountChanged;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean suspended = new AtomicBoolean();
    private final AtomicLong rejectedCount = new AtomicLong();
    private final ConcurrentHashMap<String, ActiveClient> activeConnections = new ConcurrentHashMap<>();
    private final Semaphore capacity;
    private final ExecutorService workers;
    private final ScheduledExecutorService reaper;

    LanSshRelay(LanSshPolicy.Subnet subnet, int port, int targetPort, String marker,
                BooleanSupplier current, Runnable onFailure) throws IOException {
        this(subnet, port, targetPort, marker,
                LanSshPolicy.DEFAULT_MAX_CLIENTS, LanSshPolicy.DEFAULT_IDLE_TIMEOUT_MS,
                peer -> true, PRODUCTION_ENDPOINT_OPS, SystemClock::elapsedRealtime,
                current, onFailure, null);
    }

    LanSshRelay(
            LanSshPolicy.Subnet subnet,
            int port,
            int targetPort,
            String marker,
            int maxClients,
            long idleTimeoutMs,
            Predicate<InetAddress> peerAllowFilter,
            BooleanSupplier current,
            Runnable onFailure,
            IntConsumer onClientCountChanged) throws IOException {
        this(subnet, port, targetPort, marker, maxClients, idleTimeoutMs,
                peerAllowFilter, PRODUCTION_ENDPOINT_OPS, SystemClock::elapsedRealtime,
                current, onFailure, onClientCountChanged);
    }

    LanSshRelay(
            LanSshPolicy.Subnet subnet,
            int port,
            int targetPort,
            String marker,
            int maxClients,
            long idleTimeoutMs,
            Predicate<InetAddress> peerAllowFilter,
            EndpointOps endpointOps,
            BooleanSupplier current,
            Runnable onFailure,
            IntConsumer onClientCountChanged) throws IOException {
        this(subnet, port, targetPort, marker, maxClients, idleTimeoutMs,
                peerAllowFilter, endpointOps, SystemClock::elapsedRealtime,
                current, onFailure, onClientCountChanged);
    }

    LanSshRelay(
            LanSshPolicy.Subnet subnet,
            int port,
            int targetPort,
            String marker,
            int maxClients,
            long idleTimeoutMs,
            Predicate<InetAddress> peerAllowFilter,
            EndpointOps endpointOps,
            LongSupplier clockMs,
            BooleanSupplier current,
            Runnable onFailure,
            IntConsumer onClientCountChanged) throws IOException {
        if (subnet == null) throw new IllegalArgumentException("subnet");
        if (maxClients < LanSshPolicy.MIN_MAX_CLIENTS || maxClients > LanSshPolicy.MAX_MAX_CLIENTS) {
            throw new IllegalArgumentException("maxClients out of range: " + maxClients);
        }
        if (idleTimeoutMs < 50L || idleTimeoutMs > LanSshPolicy.MAX_IDLE_TIMEOUT_MS) {
            throw new IllegalArgumentException("idleTimeoutMs out of range: " + idleTimeoutMs);
        }
        this.currentSubnet = subnet;
        this.listenPort = port;
        this.targetPort = targetPort;
        this.marker = marker;
        this.maxClients = maxClients;
        this.idleTimeoutMs = idleTimeoutMs;
        this.peerAllowFilter = peerAllowFilter != null ? peerAllowFilter : (peer -> true);
        this.endpointOps = endpointOps != null ? endpointOps : PRODUCTION_ENDPOINT_OPS;
        this.clockMs = clockMs != null ? clockMs : SystemClock::elapsedRealtime;
        this.current = current;
        this.onFailure = onFailure;
        this.onClientCountChanged = onClientCountChanged;
        this.capacity = new Semaphore(maxClients);
        int poolThreads = maxClients * 2 + 8;
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                poolThreads,
                poolThreads,
                30L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(poolThreads),
                r -> {
                    Thread t = new Thread(r, "ssh-lan-stream");
                    t.setDaemon(true);
                    return t;
                });
        pool.allowCoreThreadTimeOut(true);
        this.workers = pool;
        this.reaper = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "ssh-lan-idle-reaper");
            t.setDaemon(true);
            return t;
        });

        try {
            this.listener = this.endpointOps.bind(subnet, port, Math.max(maxClients * 2, 16));
        } catch (IOException | RuntimeException failure) {
            close();
            throw failure;
        }
    }

    int localPort() {
        ServerSocket ss = listener;
        return ss != null ? ss.getLocalPort() : listenPort;
    }

    void start() {
        long reaperIntervalMs = Math.max(50L, Math.min(idleTimeoutMs / 2L, 15_000L));
        reaper.scheduleWithFixedDelay(
                this::reapIdleConnections,
                reaperIntervalMs,
                reaperIntervalMs,
                TimeUnit.MILLISECONDS);
        Thread acceptor = new Thread(this::accept, "ssh-lan-accept");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    /** Suspends listening (e.g. when LAN drops) and closes stale client sockets without shutting down guest sshd. */
    void suspendListener() {
        synchronized (listenerLock) {
            suspended.set(true);
            ServerSocket old = listener;
            listener = null;
            if (old != null) closeQuietly(old);
            listenerLock.notifyAll();
        }
        closeActiveClients();
    }

    /** Rebinds ServerSocket to a new RFC1918 subnet address without dropping guest sshd. */
    void rebind(LanSshPolicy.Subnet newSubnet) throws IOException {
        if (newSubnet == null) throw new IllegalArgumentException("newSubnet");
        if (closed.get()) throw new IOException("relay closed");
        boolean subnetChanged;
        synchronized (listenerLock) {
            if (closed.get()) throw new IOException("relay closed");
            subnetChanged = currentSubnet != null && !currentSubnet.equals(newSubnet);
            ServerSocket old = listener;
            listener = null;
            if (old != null) closeQuietly(old);

            ServerSocket rebound = null;
            try {
                rebound = endpointOps.bind(newSubnet, listenPort, Math.max(maxClients * 2, 16));
                currentSubnet = newSubnet;
                listener = rebound;
                suspended.set(false);
                listenerLock.notifyAll();
            } catch (IOException | RuntimeException failure) {
                if (rebound != null) closeQuietly(rebound);
                suspended.set(true);
                listenerLock.notifyAll();
                throw failure;
            }
        }
        if (subnetChanged) {
            closeActiveClients();
        }
    }

    private void closeActiveClients() {
        boolean removedAny = false;
        for (Map.Entry<String, ActiveClient> entry : activeConnections.entrySet()) {
            ActiveClient client = entry.getValue();
            if (activeConnections.remove(entry.getKey(), client)) {
                removedAny = true;
            }
            client.closeSockets();
        }
        if (removedAny) {
            notifyClientCountChanged();
        }
    }

    List<ClientConnection> listConnections() {
        List<ClientConnection> result = new ArrayList<>(activeConnections.size());
        for (ActiveClient client : activeConnections.values()) {
            result.add(client.snapshot());
        }
        result.sort(Comparator.comparingLong(c -> c.connectedAtMillis));
        return result;
    }

    boolean disconnectClient(String connectionId) {
        if (connectionId == null || connectionId.isEmpty()) return false;
        ActiveClient removed = activeConnections.remove(connectionId);
        if (removed == null) return false;
        removed.closeSockets();
        notifyClientCountChanged();
        return true;
    }

    long rejectedCount() {
        return rejectedCount.get();
    }

    int maxClients() {
        return maxClients;
    }

    long idleTimeoutMs() {
        return idleTimeoutMs;
    }

    int activeClientCount() {
        return activeConnections.size();
    }

    LanSshPolicy.Subnet currentSubnet() {
        return currentSubnet;
    }

    boolean isSuspended() {
        return suspended.get();
    }

    private void notifyClientCountChanged() {
        if (onClientCountChanged != null) {
            synchronized (clientCountNotifyLock) {
                try {
                    onClientCountChanged.accept(activeConnections.size());
                } catch (RuntimeException ignored) {
                    // Listener errors must never destabilize relay loops.
                }
            }
        }
    }

    private void reapIdleConnections() {
        if (closed.get()) return;
        long nowElapsedMs = clockMs.getAsLong();
        boolean removedAny = false;
        for (Map.Entry<String, ActiveClient> entry : activeConnections.entrySet()) {
            ActiveClient client = entry.getValue();
            if (client.isIdleFor(idleTimeoutMs, nowElapsedMs)) {
                if (activeConnections.remove(entry.getKey(), client)) {
                    removedAny = true;
                }
                client.closeSockets();
            }
        }
        if (removedAny) {
            notifyClientCountChanged();
        }
    }

    private void accept() {
        try {
            while (!closed.get()) {
                ServerSocket activeListener;
                synchronized (listenerLock) {
                    while (!closed.get()
                            && (suspended.get() || listener == null || listener.isClosed())) {
                        try {
                            listenerLock.wait();
                        } catch (InterruptedException interrupted) {
                            if (closed.get()) return;
                        }
                    }
                    if (closed.get()) return;
                    activeListener = listener;
                }

                Socket client;
                try {
                    client = activeListener.accept();
                } catch (IOException | RuntimeException acceptFailure) {
                    if (closed.get()) return;
                    synchronized (listenerLock) {
                        if (suspended.get()
                                || activeListener != listener
                                || listener == null
                                || listener.isClosed()) {
                            continue;
                        }
                    }
                    if (!closed.get()) onFailure.run();
                    return;
                }

                LanSshPolicy.Subnet subnet = currentSubnet;
                if (suspended.get()
                        || subnet == null
                        || !endpointOps.permits(subnet, client)
                        || !peerAllowFilter.test(client.getInetAddress())) {
                    closeQuietly(client);
                    continue;
                }
                if (!capacity.tryAcquire()) {
                    rejectedCount.incrementAndGet();
                    closeQuietly(client);
                    continue;
                }
                try {
                    if (closed.get()) {
                        closeQuietly(client);
                        capacity.release();
                        return;
                    }
                    workers.execute(() -> serve(client));
                } catch (RejectedExecutionException stopping) {
                    closeQuietly(client);
                    capacity.release();
                    if (closed.get()) {
                        return;
                    }
                    rejectedCount.incrementAndGet();
                    continue;
                }
            }
        } finally {
            close();
        }
    }

    private void serve(Socket client) {
        Socket guest = new Socket();
        String connectionId = UUID.randomUUID().toString();
        ActiveClient tracked = new ActiveClient(
                connectionId, client, guest, System.currentTimeMillis(), clockMs);
        activeConnections.put(connectionId, tracked);
        notifyClientCountChanged();
        CountDownLatch secondaryPumpDone = new CountDownLatch(1);
        boolean spawnedSecondary = false;
        try {
            if (closed.get() || !current.getAsBoolean()) return;
            byte[] banner = handshake(guest, targetPort, marker);
            if (closed.get() || !current.getAsBoolean()) return;
            // SSH hashes the exact identification bytes into key exchange.
            // Do not trim, replace or buffer past the first CRLF.
            int sliceMs = (int) Math.min(idleTimeoutMs, MAX_SOCKET_TIMEOUT_SLICE_MS);
            guest.setSoTimeout(sliceMs);
            client.setSoTimeout(sliceMs);
            client.setTcpNoDelay(true);
            tracked.touchActivity();
            client.getOutputStream().write(banner);
            workers.execute(() -> {
                try {
                    pump(client, guest, tracked, true);
                } finally {
                    secondaryPumpDone.countDown();
                }
            });
            spawnedSecondary = true;
            pump(guest, client, tracked, false);
        } catch (IOException | RuntimeException rejected) {
            // Do not log user/network data or let a bad peer close other sessions.
        } finally {
            tracked.closeSockets();
            if (spawnedSecondary) {
                try {
                    secondaryPumpDone.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            if (activeConnections.remove(connectionId, tracked)) {
                notifyClientCountChanged();
            }
            capacity.release();
        }
    }

    /** Probe the identical private route before accepting any LAN peers. */
    static void probe(int port, String marker, BooleanSupplier current)
            throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        while (current.getAsBoolean()) {
            try (Socket probe = new Socket()) {
                handshake(probe, port, marker);
                return;
            } catch (IOException notYetListening) {
                if (System.nanoTime() >= deadline) break;
                Thread.sleep(250);
            }
        }
        throw new IOException("专用 SSH 服务未就绪，请检查实例网络和 OpenSSH；没有开放局域网端口");
    }

    static byte[] handshake(Socket socket, int port, String marker) throws IOException {
        socket.connect(new InetSocketAddress(InetAddress.getByName(
                PortForwardingRule.LOOPBACK_ADDRESS), port), 2500);
        socket.setTcpNoDelay(true);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(BANNER_MS);
        InputStream in = socket.getInputStream();
        byte[] line = new byte[255];
        for (int i = 0; i < line.length; i++) {
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining <= 0) break;
            socket.setSoTimeout((int) remaining);
            int b = in.read();
            if (b == -1) break;
            if (i > 0 && line[i - 1] == '\r' && b != '\n') break;
            line[i] = (byte) b;
            if (b == '\n') {
                String id = new String(line, 0, i + 1, StandardCharsets.US_ASCII);
                if (id.startsWith("SSH-2.0-OpenSSH_") && id.endsWith(" orch-" + marker + "\r\n")) {
                    return Arrays.copyOf(line, i + 1);
                }
                break;
            }
            if (b != '\r' && (b < 32 || b > 126)) break;
        }
        // The public version marker detects stale port reuse; identity is
        // authenticated by the user's SSH client against the shown host key.
        throw new IOException("SSH 会话标识不匹配");
    }

    private void pump(Socket source, Socket destination, ActiveClient tracked, boolean toGuest) {
        try {
            InputStream input = source.getInputStream();
            OutputStream output = destination.getOutputStream();
            byte[] chunk = new byte[32 * 1024];
            while (!closed.get()) {
                int n;
                try {
                    n = input.read(chunk);
                } catch (SocketTimeoutException timeout) {
                    if (tracked.isIdleFor(idleTimeoutMs, clockMs.getAsLong())) {
                        tracked.closeSockets();
                        return;
                    }
                    continue;
                }
                if (n == -1) break;
                output.write(chunk, 0, n);
                tracked.touchActivity();
                if (toGuest) {
                    tracked.bytesToGuest.addAndGet(n);
                } else {
                    tracked.bytesFromGuest.addAndGet(n);
                }
            }
            destination.shutdownOutput();
        } catch (IOException failure) {
            tracked.closeSockets();
        }
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        synchronized (listenerLock) {
            ServerSocket old = listener;
            listener = null;
            if (old != null) closeQuietly(old);
            listenerLock.notifyAll();
        }
        for (ActiveClient client : activeConnections.values()) {
            client.closeSockets();
        }
        activeConnections.clear();
        reaper.shutdownNow();
        workers.shutdownNow();
    }

    private static void closeQuietly(Closeable socket) {
        try { socket.close(); } catch (IOException ignored) { }
    }
}
