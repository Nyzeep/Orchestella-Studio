package io.github.nyzeep.orchestella;

import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Output-aware {@code SIGIO} lost-wakeup guard for UML host PTY writes.
 *
 * <p>On ARM64 UML ({@code con0=fd:0,fd:1}), a small fraction (~1%) of single-byte PTY writes
 * can miss the host-to-guest {@code SIGIO}/{@code epoll} wakeup edge while the guest is idle,
 * leaving the byte buffered until another host fd event arrives. After each PTY write, this
 * guard schedules at most two coalesced checks (+12 ms and +60 ms) and sends {@code SIGIO} to
 * the UML kernel leader only if no guest output has arrived since that write. On the ~99% fast
 * path where echo arrives within 12 ms, zero signals are sent.
 */
final class UmlPtySigioGuard implements AutoCloseable {
    static final long FIRST_NUDGE_DELAY_MS = 12L;
    static final long SECOND_NUDGE_DELAY_MS = 40L;

    private static final ScheduledExecutorService SHARED_SCHEDULER = createSharedScheduler();

    private final BooleanSupplier canSignal;
    private final Runnable nudgeAction;
    private final LongSupplier clockNanos;
    private final ScheduledExecutorService scheduler;
    private final Object lock = new Object();

    private volatile boolean hasOutput;
    private volatile long lastOutputNanos;
    private volatile boolean closed;
    private ScheduledFuture<?> firstNudge;
    private ScheduledFuture<?> secondNudge;

    UmlPtySigioGuard(BooleanSupplier canSignal, Runnable nudgeAction) {
        this(canSignal, nudgeAction, System::nanoTime, SHARED_SCHEDULER);
    }

    UmlPtySigioGuard(
            BooleanSupplier canSignal,
            Runnable nudgeAction,
            LongSupplier clockNanos,
            ScheduledExecutorService scheduler) {
        this.canSignal = Objects.requireNonNull(canSignal, "canSignal");
        this.nudgeAction = Objects.requireNonNull(nudgeAction, "nudgeAction");
        this.clockNanos = Objects.requireNonNull(clockNanos, "clockNanos");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    }

    void onOutputObserved() {
        lastOutputNanos = clockNanos.getAsLong();
        hasOutput = true;
    }

    void onWriteFlushed() {
        onWriteFlushed(clockNanos.getAsLong());
    }

    private void onWriteFlushed(long writtenAt) {
        if (closed || !hasOutput || !canSignal.getAsBoolean()) {
            return;
        }
        synchronized (lock) {
            if (closed || !hasOutput || !canSignal.getAsBoolean()) {
                return;
            }
            cancelQuietly(firstNudge);
            cancelQuietly(secondNudge);
            firstNudge = scheduler.schedule(
                    () -> maybeNudge(writtenAt, true), FIRST_NUDGE_DELAY_MS, TimeUnit.MILLISECONDS);
            secondNudge = scheduler.schedule(
                    () -> maybeNudge(writtenAt, false), SECOND_NUDGE_DELAY_MS, TimeUnit.MILLISECONDS);
        }
    }

    private void maybeNudge(long writtenAt, boolean suppressOnOutput) {
        if (closed || !hasOutput || !canSignal.getAsBoolean()) {
            return;
        }
        // Signed subtraction is immune to nanoTime wrap-around. The first check avoids
        // signaling on the fast interactive echo path; the coalesced second check still
        // fires once even if concurrent guest output (such as a prior command's prompt or
        // an active flood during Ctrl+C) advanced lastOutputNanos without polling input.
        if (suppressOnOutput && lastOutputNanos - writtenAt >= 0L) {
            return;
        }
        synchronized (lock) {
            if (closed || !hasOutput || !canSignal.getAsBoolean()) {
                return;
            }
            if (suppressOnOutput && lastOutputNanos - writtenAt >= 0L) {
                return;
            }
            nudgeAction.run();
        }
    }

    OutputStream wrapInput(OutputStream delegate) {
        return new FilterOutputStream(delegate) {
            @Override
            public void write(int b) throws IOException {
                long writtenAt = clockNanos.getAsLong();
                out.write(b);
                onWriteFlushed(writtenAt);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                long writtenAt = clockNanos.getAsLong();
                out.write(b, off, len);
                if (len > 0) {
                    onWriteFlushed(writtenAt);
                }
            }

            @Override
            public void flush() throws IOException {
                out.flush();
            }
        };
    }

    InputStream wrapOutput(InputStream delegate) {
        return new FilterInputStream(delegate) {
            @Override
            public int read() throws IOException {
                int value = in.read();
                if (value >= 0) {
                    onOutputObserved();
                }
                return value;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                int count = in.read(b, off, len);
                if (count > 0) {
                    onOutputObserved();
                }
                return count;
            }
        };
    }

    @Override
    public void close() {
        closed = true;
        synchronized (lock) {
            cancelQuietly(firstNudge);
            cancelQuietly(secondNudge);
            firstNudge = null;
            secondNudge = null;
        }
    }

    private static void cancelQuietly(ScheduledFuture<?> future) {
        if (future != null) {
            future.cancel(false);
        }
    }

    private static ScheduledExecutorService createSharedScheduler() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "uml-sigio-nudge");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }
}
