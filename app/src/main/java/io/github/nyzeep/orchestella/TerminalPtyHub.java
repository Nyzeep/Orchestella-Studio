package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.terminal.PtyMultiplexerProtocol;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One launch's private guest PTY channel. The original serial console has
 * neither a route nor a fallback here. A tab only exists after CREATE ack.
 */
final class TerminalPtyHub implements Closeable {
    interface Source {
        TerminalPtyHub terminalHub();
    }

    private static final int CHUNK = 4096;
    private static final int ID_LENGTH = 16;
    private static final int MAX_CHILDREN = 15;
    private static final byte[] END = new byte[0];
    private static final byte READY = 5;
    private final ConcurrentHashMap<String, Channel> channels = new ConcurrentHashMap<>();
    private final AtomicLong counter = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final java.util.concurrent.CopyOnWriteArraySet<Runnable> availabilityListeners =
            new java.util.concurrent.CopyOnWriteArraySet<>();
    private final ArrayBlockingQueue<byte[]> writes = new ArrayBlockingQueue<>(128 + MAX_CHILDREN);
    private final Closeable transport;
    private final Thread writer;
    private final Thread reader;
    private volatile boolean online;

    TerminalPtyHub(InputStream input, OutputStream output, Closeable transport) {
        this.transport = transport;
        writer = new Thread(() -> {
            try {
                while (!closed.get()) {
                    output.write(writes.take());
                    output.flush();
                }
            } catch (IOException | InterruptedException stopped) {
                // One transport has failed; never migrate its frames elsewhere.
            } finally {
                close();
            }
        }, "pty-mux-write");
        reader = new Thread(() -> {
            try (DataInputStream stream = new DataInputStream(input)) {
                while (!closed.get()) receive(stream);
            } catch (IOException stopped) {
                // EOF and malformed input end this secondary transport only.
            } finally {
                close();
            }
        }, "pty-mux-read");
        writer.setDaemon(true);
        reader.setDaemon(true);
        writer.start();
        reader.start();
    }

    boolean available() {
        return online && !closed.get() && channels.size() < MAX_CHILDREN;
    }

    void observeAvailability(Runnable listener) { availabilityListeners.add(listener); }
    void stopObservingAvailability(Runnable listener) { availabilityListeners.remove(listener); }

    private void publishAvailability() {
        for (Runnable listener : availabilityListeners) {
            try { listener.run(); } catch (RuntimeException ignored) { /* never terminate PTYs for a lost UI */ }
        }
    }

    /** Called off the UI thread. A timeout never leaves an unowned child. */
    ExecutionSession open(int columns, int rows) throws IOException, InterruptedException {
        return open(columns, rows, 8000);
    }

    ExecutionSession open(int columns, int rows, long timeoutMs) throws IOException, InterruptedException {
        if (!available()) throw new IOException("secondary terminal unavailable");
        String id = String.format(Locale.ROOT, "%016x", counter.incrementAndGet());
        Channel child = new Channel(id);
        channels.put(id, child);
        boolean admitted = false;
        try {
            if (!send(PtyMultiplexerProtocol.encodeFrame(PtyMultiplexerProtocol.FRAME_TYPE_CREATE,
                    id, grid(columns, rows)))) throw new IOException("terminal create not sent");
            if (!child.ack.await(timeoutMs, TimeUnit.MILLISECONDS)
                    || !child.started || child.ended.get()) {
                throw new IOException("terminal not acknowledged");
            }
            admitted = true;
            return child;
        } finally {
            if (!admitted) child.close();
        }
    }

    private static byte[] grid(int columns, int rows) {
        return ByteBuffer.allocate(8)
                .putInt(Math.min(4096, Math.max(1, columns)))
                .putInt(Math.min(4096, Math.max(1, rows))).array();
    }

    private synchronized boolean send(byte[] frame) {
        // Reserve one CLOSE per live slot. A flood from a single writer
        // must not prevent another shell from being closed cleanly.
        return !closed.get() && (frame[2] == PtyMultiplexerProtocol.FRAME_TYPE_CLOSE
                || writes.remainingCapacity() > MAX_CHILDREN) && writes.offer(frame);
    }

    /* Strict bounded streaming decoder. Do not use the offline decoder's
     * resynchronization: a corrupt length may otherwise route payload as header. */
    private void receive(DataInputStream in) throws IOException {
        if (in.readByte() != PtyMultiplexerProtocol.MAGIC_0
                || in.readByte() != PtyMultiplexerProtocol.MAGIC_1) throw malformed();
        int type = in.readUnsignedByte();
        if (in.readUnsignedShort() != ID_LENGTH) throw malformed();
        byte[] name = new byte[ID_LENGTH];
        in.readFully(name);
        String id = new String(name, StandardCharsets.US_ASCII);
        int length = in.readInt();
        if (!online) {
            if (type != READY || length != 0 || !"orchestella-pty1".equals(id)) throw malformed();
            online = true;
            publishAvailability();
            return;
        }
        if (length < 0 || length > CHUNK || (type == PtyMultiplexerProtocol.FRAME_TYPE_DATA
                ? length == 0 : length != 0)) throw malformed();
        byte[] body = new byte[length];
        in.readFully(body);
        Channel child = channels.get(id);
        if (child == null) return; // late output / ack after a close or timeout
        switch (type) {
            case PtyMultiplexerProtocol.FRAME_TYPE_CREATE -> {
                if (child.started) throw malformed();
                child.started = true;
                child.ack.countDown();
            }
            case PtyMultiplexerProtocol.FRAME_TYPE_CLOSE -> child.finish(false);
            case PtyMultiplexerProtocol.FRAME_TYPE_DATA -> {
                if (!child.started) throw malformed();
                // Never stall every other PTY behind one unconsumed transcript.
                if (!child.received.offer(body)) child.close();
            }
            default -> throw malformed();
        }
    }

    private static IOException malformed() {
        return new IOException("invalid PTY frame");
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        publishAvailability();
        availabilityListeners.clear();
        writer.interrupt();
        for (Channel child : channels.values()) child.finish(false);
        try { transport.close(); } catch (IOException ignored) { }
    }

    private final class Channel implements ExecutionSession {
        private final String id;
        private final AtomicBoolean ended = new AtomicBoolean();
        private final CountDownLatch ack = new CountDownLatch(1);
        private final CountDownLatch done = new CountDownLatch(1);
        private final ArrayBlockingQueue<byte[]> received = new ArrayBlockingQueue<>(256);
        private volatile boolean started;

        private final InputStream input = new InputStream() {
            private byte[] current = END;
            private int offset;

            @Override public int read() throws IOException {
                byte[] one = new byte[1];
                return read(one, 0, 1) == -1 ? -1 : one[0] & 0xff;
            }

            @Override public int read(byte[] out, int start, int count) throws IOException {
                if (count == 0) return 0;
                if (current.length == offset) {
                    if (ended.get() && received.isEmpty()) return -1;
                    try {
                        current = received.take();
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                        throw new IOException("PTY read interrupted", stopped);
                    }
                    offset = 0;
                    if (current == END) return -1;
                }
                int n = Math.min(count, current.length - offset);
                System.arraycopy(current, offset, out, start, n);
                offset += n;
                return n;
            }
        };

        private final OutputStream output = new OutputStream() {
            @Override public void write(int b) throws IOException { write(new byte[]{(byte)b}); }

            @Override public void write(byte[] bytes, int start, int count) throws IOException {
                for (int off = start; off < start + count; off += CHUNK) {
                    byte[] data = Arrays.copyOfRange(bytes, off, Math.min(start + count, off + CHUNK));
                    if (ended.get() || !send(PtyMultiplexerProtocol.encodeDataFrame(id, data))) {
                        Channel.this.close();
                        throw new IOException("PTY input unavailable");
                    }
                }
            }
        };

        Channel(String id) { this.id = id; }

        @Override public boolean resizeTerminalHost(int columns, int rows) {
            return !ended.get() && send(PtyMultiplexerProtocol.encodeFrame(
                    PtyMultiplexerProtocol.FRAME_TYPE_RESIZE, id, grid(columns, rows)));
        }
        @Override public int waitFor() throws InterruptedException { done.await(); return 0; }
        @Override public OutputStream terminalInput() { return output; }
        @Override public InputStream terminalOutput() { return input; }
        @Override public OutputStream controlInput() throws IOException { throw new IOException("PTY only"); }
        @Override public InputStream controlOutput() throws IOException { throw new IOException("PTY only"); }
        @Override public void close() { finish(true); }

        private void finish(boolean notify) {
            if (!ended.compareAndSet(false, true)) return;
            channels.remove(id, this);
            ack.countDown();
            received.offer(END); // if full, reader sees ended after draining
            done.countDown();
            if (notify && !send(PtyMultiplexerProtocol.encodeCloseFrame(id))) {
                // Do not silently orphan a child after a broken transport.
                TerminalPtyHub.this.close();
            }
        }
    }
}
