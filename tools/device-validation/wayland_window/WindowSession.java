// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.s2r04window;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.atomic.AtomicLong;

/** One presentation attempt per epoch. This object owns no guest or background service. */
final class WindowSession {
    enum Phase { PAUSED, TOO_SMALL, NO_HARDWARE, CONNECTING, READY, CLOSED }

    private volatile Phase phase = Phase.PAUSED;
    private volatile int epoch;
    private long editor;
    private float remainder;

    // Activity destruction does not wait for its worker to terminate. Older workers
    // must neither overwrite nor retire the next Activity's private rendezvous file.
    private static final AtomicLong latest = new AtomicLong();
    private static long published;
    private final long instance = latest.incrementAndGet();

    boolean publish(File endpoint, int port, byte[] key) throws IOException {
        synchronized (WindowSession.class) {
            if (latest.get() != instance || closed()) return false;
            File pending = File.createTempFile("pending", ".tmp", endpoint.getAbsoluteFile().getParentFile());
            try {
                try (FileOutputStream stream = new FileOutputStream(pending)) {
                    stream.write((port + "\n").getBytes(StandardCharsets.US_ASCII));
                    stream.write(key);
                }
                if (latest.get() != instance || closed()) return false;
                Files.move(pending.toPath(), endpoint.toPath(), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
                published = instance;
                return true;
            } finally {
                Files.deleteIfExists(pending.toPath());
            }
        }
    }

    boolean retire(File endpoint) {
        synchronized (WindowSession.class) {
            if (published != instance) return true;
            published = 0;
            return !endpoint.exists() || endpoint.delete();
        }
    }

    static Phase visibility(boolean foreground, int width, int height, boolean accelerated) {
        if (!foreground) return Phase.PAUSED;
        if (width < WindowLink.WIDTH || height < WindowLink.HEIGHT) return Phase.TOO_SMALL;
        return accelerated ? Phase.CONNECTING : Phase.NO_HARDWARE;
    }

    int epoch() { return epoch; }
    boolean closed() { return phase == Phase.CLOSED; }
    boolean ready() { return phase == Phase.READY; }
    boolean active() {
        Phase current = phase;
        return current == Phase.CONNECTING || current == Phase.READY;
    }

    synchronized boolean transition(Phase next, boolean reconnect) {
        if (next == Phase.READY) throw new IllegalArgumentException("a committed first frame is required");
        if (closed() || (!reconnect && (phase == next || (ready() && next == Phase.CONNECTING)))) return false;
        phase = next;
        epoch++;
        editor++;
        remainder = 0;
        return true;
    }

    synchronized boolean submitted(int ticket) {
        if (epoch != ticket || phase != Phase.CONNECTING) return false;
        phase = Phase.READY;
        return true;
    }

    synchronized long beginInput() { return ++editor; }

    synchronized boolean ownsInput(long owner) { return ready() && owner == editor; }

    synchronized boolean endInput(long owner) {
        if (owner != editor) return false;
        editor++;
        return true;
    }

    synchronized int scroll(float delta) {
        if (!ready() || !Float.isFinite(delta)) return 0;
        // High-resolution wheels may send fractional detents. Bound one event's queue usage.
        remainder += Math.max(-8f, Math.min(8f, delta));
        int steps = (int)remainder;
        remainder -= steps;
        return steps;
    }
}
