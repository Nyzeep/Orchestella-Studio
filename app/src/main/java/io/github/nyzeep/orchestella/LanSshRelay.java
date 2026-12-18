package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Bounded TCP relay, never an SSH implementation or arbitrary LAN forwarder. */
final class LanSshRelay implements Closeable {
    private static final int CLIENTS = 4;
    private static final int BANNER_MS = 5000;
    private static final int IDLE_MS = 180000;
    private final LanSshPolicy.Subnet subnet;
    private final ServerSocket listener;
    private final int targetPort;
    private final String marker;
    private final BooleanSupplier current;
    private final Runnable onFailure;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final Semaphore capacity = new Semaphore(CLIENTS);
    private final ExecutorService workers = Executors.newFixedThreadPool(CLIENTS * 2, r -> {
        Thread t = new Thread(r, "ssh-lan-stream");
        t.setDaemon(true);
        return t;
    });

    LanSshRelay(LanSshPolicy.Subnet subnet, int port, int targetPort, String marker,
                BooleanSupplier current, Runnable onFailure) throws IOException {
        this.subnet = subnet;
        this.targetPort = targetPort;
        this.marker = marker;
        this.current = current;
        this.onFailure = onFailure;
        listener = new ServerSocket();
        try {
            listener.setReuseAddress(false);
            listener.bind(new InetSocketAddress(subnet.address, port), CLIENTS);
        } catch (IOException | RuntimeException failure) {
            close();
            throw failure;
        }
    }

    void start() {
        Thread acceptor = new Thread(this::accept, "ssh-lan-accept");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    private void accept() {
        try {
            while (!closed.get()) {
                Socket client = listener.accept();
                if (!subnet.address.equals(client.getLocalAddress())
                        || !subnet.permits(client.getInetAddress()) || !capacity.tryAcquire()) {
                    closeQuietly(client);
                    continue;
                }
                sockets.add(client);
                try {
                    if (closed.get()) {
                        release(client);
                        return;
                    }
                    workers.execute(() -> serve(client));
                } catch (RejectedExecutionException stopping) {
                    release(client);
                    return;
                }
            }
        } catch (IOException | RuntimeException failure) {
            if (!closed.get()) onFailure.run();
        } finally {
            close();
        }
    }

    private void serve(Socket client) {
        Socket guest = new Socket();
        sockets.add(guest);
        try {
            if (closed.get() || !current.getAsBoolean()) return;
            byte[] banner = handshake(guest, targetPort, marker);
            if (closed.get() || !current.getAsBoolean()) return;
            // SSH hashes the exact identification bytes into key exchange.
            // Do not trim, replace or buffer past the first CRLF.
            guest.setSoTimeout(IDLE_MS);
            client.setSoTimeout(IDLE_MS);
            client.setTcpNoDelay(true);
            client.getOutputStream().write(banner);
            workers.execute(() -> pump(client, guest));
            pump(guest, client);
        } catch (IOException | RuntimeException rejected) {
            // Do not log user/network data or let a bad peer close other sessions.
        } finally {
            closeQuietly(guest);
            sockets.remove(guest);
            release(client);
        }
    }

    private void release(Socket client) {
        closeQuietly(client);
        sockets.remove(client);
        capacity.release();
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

    private static void pump(Socket source, Socket destination) {
        try {
            InputStream input = source.getInputStream();
            OutputStream output = destination.getOutputStream();
            byte[] chunk = new byte[32 * 1024];
            int n;
            while ((n = input.read(chunk)) != -1) output.write(chunk, 0, n);
            destination.shutdownOutput();
        } catch (IOException failure) {
            closeQuietly(source);
            closeQuietly(destination);
        }
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        closeQuietly(listener);
        for (Socket socket : sockets) closeQuietly(socket);
        workers.shutdownNow();
    }

    private static void closeQuietly(Closeable socket) {
        try { socket.close(); } catch (IOException ignored) { }
    }
}
