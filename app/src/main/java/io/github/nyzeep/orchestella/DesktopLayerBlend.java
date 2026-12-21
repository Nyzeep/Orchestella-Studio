package io.github.nyzeep.orchestella;

import androidx.annotation.Keep;
import io.github.nyzeep.orchestella.runtime.contract.display.RfbDisplayChannel;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/** An optional, independently authenticated labwc layer stream. No window or app frames. */
@Keep
final class DesktopLayerBlend implements AutoCloseable {
    private static final int MAX_PIXELS = 262144;
    static final int STAGING_BYTES = 64 * 1024;
    private static final int MAGIC = 0x4f424c31;
    private static final byte[] READY = "ORCHESTELLA/BLEND READY 1\n".getBytes(StandardCharsets.US_ASCII);
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile RfbDisplayChannel.Streams streams;
    private volatile String state = "connecting";
    private static final class Evidence {
        volatile long applied;
        volatile long pixels;
        long payloadBytes, exchangeNs, computeNs;
    }
    private volatile Evidence evidence = new Evidence();
    private long generation;

    record Stats(long generation, long applied, long pixels, long payloadBytes, long exchangeNs, long computeNs) {}

    interface Kernel {
        boolean blend(ByteBuffer pair, int count);
    }

    void start(RfbDisplayChannel.StreamConnector connector, String token) {
        if (connector == null || token == null || !token.matches("[a-f0-9]{64}")) {
            closed.set(true);
            return;
        }
        Thread worker = new Thread(() -> {
            long gpu = 0;
            try {
                // Compile the fixed shader before exposing a peer to labwc's render loop.
                state = "device";
                gpu = nativeCreate();
                if (gpu == 0 || closed.get()) return;
                long handle = gpu;
                // The worker is the sole owner. The mapping never leaves this stack and
                // nativeDestroy runs here only after serve (including a blocked read) exits.
                ByteBuffer mapped = nativeMapping(handle);
                if (mapped == null || !mapped.isDirect() || mapped.capacity() != MAX_PIXELS * 8) return;
                state = "relay";
                try (var opened = connector.open()) {
                    streams = opened;
                    if (closed.get()) return;
                    opened.setReadTimeoutMillis(5000);
                    var input = new DataInputStream(new BufferedInputStream(opened.input()));
                    var output = new DataOutputStream(opened.output());
                    output.write(("ORCHESTELLA/BLEND 1 " + token + "\n").getBytes(StandardCharsets.US_ASCII));
                    output.flush();
                    for (byte b : READY) if (input.readByte() != b) return;
                    serve(input, output, mapped, (pair, n) -> nativeApply(handle, pair, n));
                }
            } catch (IOException | RuntimeException | LinkageError failure) {
                // Guest uses the original Pixman operation. Never log socket contents or credentials.
            } finally {
                closed.set(true);
                streams = null;
                if (gpu != 0) nativeDestroy(gpu);
            }
        }, "desktop-vulkan-blend");
        worker.setDaemon(true);
        worker.start();
    }

    void serve(DataInputStream input, DataOutputStream output, ByteBuffer pair, Kernel kernel)
            throws IOException {
        byte[] bytes = new byte[STAGING_BYTES];
        int previous = 0;
        boolean first = true;
        while (!closed.get()) {
            // An idle desktop has no deadline. After a request begins, a
            // truncated header, payload or acknowledgement must release the GPU.
            var connection = streams;
            if (connection != null) connection.setReadTimeoutMillis(0);
            state = "ready";
            int firstByte = input.readUnsignedByte();
            long started = System.nanoTime();
            Evidence current = evidence;
            if (connection != null) connection.setReadTimeoutMillis(2000);
            if (firstByte != (MAGIC >>> 24) || input.readUnsignedByte() != ((MAGIC >>> 16) & 255)
                    || input.readUnsignedShort() != (MAGIC & 65535)) throw new IOException("blend header");
            state = "request";
            int serial = input.readInt();
            int width = input.readInt();
            int height = input.readInt();
            if ((!first && serial != previous + 1) || width < 1 || width > 4096 ||
                    height < 1 || height > 4096 || width * height > MAX_PIXELS)
                throw new IOException("blend limits");
            int n = width * height;
            if (pair.capacity() < n * 8) throw new IOException("blend capacity");
            pair.clear();
            pair.limit(n * 8);
            while (pair.hasRemaining()) {
                int size = Math.min(bytes.length, pair.remaining());
                input.readFully(bytes, 0, size);
                pair.put(bytes, 0, size);
            }
            pair.flip();
            state = "compute";
            long computeStart = System.nanoTime();
            if (closed.get() || !kernel.blend(pair, n)) throw new IOException("blend failed");
            long computeNs = System.nanoTime() - computeStart;
            state = "reply";
            output.writeInt(serial);
            pair.position(0);
            pair.limit(n * 4);
            while (pair.hasRemaining()) {
                int size = Math.min(bytes.length, pair.remaining());
                pair.get(bytes, 0, size);
                output.write(bytes, 0, size);
            }
            output.flush();
            state = "ack";
            // The peer checks a sample and copies the result to wlroots' clipped
            // render target before acknowledging. Dispatches alone never count.
            if (input.readInt() != serial) throw new IOException("blend not applied");
            long exchangeNs = System.nanoTime() - started;
            previous = serial;
            first = false;
            synchronized (this) {
                if (closed.get()) return;
                if (current != evidence) continue;
                current.payloadBytes += 12L * n; // excludes framing, serial reply and ACK
                current.exchangeNs += exchangeNs;
                current.computeNs += computeNs;
                current.pixels += n;
                current.applied++;
            }
        }
    }

    synchronized void reset() {
        generation++;
        evidence = new Evidence();
    }
    synchronized Stats stats() {
        return new Stats(generation, evidence.applied, evidence.pixels, evidence.payloadBytes,
                evidence.exchangeNs, evidence.computeNs);
    }
    long applied() { return evidence.applied; }
    long pixels() { return evidence.pixels; }
    boolean live() { return !closed.get(); }
    String stage() { return state; }

    @Override public void close() {
        synchronized (this) { closed.set(true); }
        var current = streams;
        if (current != null) current.close();
    }

    private static native long nativeCreate();
    private static native ByteBuffer nativeMapping(long handle);
    private static native boolean nativeApply(long handle, ByteBuffer pair, int count);
    private static native void nativeDestroy(long handle);
}
