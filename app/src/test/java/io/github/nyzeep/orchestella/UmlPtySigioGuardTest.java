package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

public class UmlPtySigioGuardTest {

    @Test
    public void sendsNoSignalWhenGuestOutputArrivesBeforeFirstCheck() throws Exception {
        FakeScheduler scheduler = new FakeScheduler();
        AtomicLong clock = new AtomicLong(1_000_000L);
        AtomicInteger nudges = new AtomicInteger();
        try (UmlPtySigioGuard guard = new UmlPtySigioGuard(
                () -> true, nudges::incrementAndGet, clock::get, scheduler)) {
            OutputStream in = guard.wrapInput(new ByteArrayOutputStream());
            InputStream out = guard.wrapOutput(new ByteArrayInputStream(new byte[] {'b', 'a'}));

            assertEquals('b', out.read());
            clock.addAndGet(1_000_000L);
            in.write('a');
            clock.addAndGet(3_000_000L); // +3 ms echo arrived
            assertEquals('a', out.read());

            scheduler.runAllDue(UmlPtySigioGuard.FIRST_NUDGE_DELAY_MS);
            assertEquals(0, nudges.get());
            // One coalesced safety-net nudge still fires at SECOND_NUDGE_DELAY_MS so concurrent
            // output (e.g. flood during Ctrl+C or a trailing prompt) cannot mask a lost wakeup.
            scheduler.runAllDue(100L);
            assertEquals(1, nudges.get());
        }
    }

    @Test
    public void sendsNoSignalBeforeInitialGuestOutputObserved() {
        FakeScheduler scheduler = new FakeScheduler();
        AtomicLong clock = new AtomicLong(1_000_000L);
        AtomicInteger nudges = new AtomicInteger();
        try (UmlPtySigioGuard guard = new UmlPtySigioGuard(
                () -> true, nudges::incrementAndGet, clock::get, scheduler)) {
            guard.onWriteFlushed();
            scheduler.runAllDue(100L);
            assertEquals(0, nudges.get());
        }
    }

    @Test
    public void capturesWriteTimestampBeforeInstantEchoDuringWrite() throws Exception {
        FakeScheduler scheduler = new FakeScheduler();
        AtomicLong clock = new AtomicLong(5_000_000L);
        AtomicInteger nudges = new AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<UmlPtySigioGuard> ref =
                new java.util.concurrent.atomic.AtomicReference<>();
        try (UmlPtySigioGuard guard = new UmlPtySigioGuard(
                () -> true, nudges::incrementAndGet, clock::get, scheduler)) {
            ref.set(guard);
            guard.onOutputObserved();
            clock.addAndGet(1_000_000L);
            OutputStream in = guard.wrapInput(new OutputStream() {
                @Override
                public void write(int b) {
                    // Simulate echo arriving on reader thread before write() returns.
                    clock.addAndGet(200_000L);
                    ref.get().onOutputObserved();
                    clock.addAndGet(200_000L);
                }
            });
            in.write('x');
            scheduler.runAllDue(UmlPtySigioGuard.FIRST_NUDGE_DELAY_MS);
            assertEquals(0, nudges.get());
            scheduler.runAllDue(100L);
            assertEquals(1, nudges.get());
        }
    }

    @Test
    public void sendsSafetyNetNudgeEvenWhenConcurrentFloodOutputKeepsArriving() {
        FakeScheduler scheduler = new FakeScheduler();
        AtomicLong clock = new AtomicLong(10_000_000L);
        AtomicInteger nudges = new AtomicInteger();
        try (UmlPtySigioGuard guard = new UmlPtySigioGuard(
                () -> true, nudges::incrementAndGet, clock::get, scheduler)) {
            guard.onOutputObserved();
            clock.addAndGet(1_000_000L);
            guard.onWriteFlushed();
            // Simulate continuous guest flood output arriving before both checks.
            clock.addAndGet(5_000_000L);
            guard.onOutputObserved();
            scheduler.runAllDue(UmlPtySigioGuard.FIRST_NUDGE_DELAY_MS);
            assertEquals(0, nudges.get());

            clock.addAndGet(25_000_000L);
            guard.onOutputObserved();
            scheduler.runAllDue(UmlPtySigioGuard.SECOND_NUDGE_DELAY_MS);
            assertEquals(1, nudges.get());
        }
    }

    @Test
    public void sendsFirstAndCoalescedSafetyNetNudgeWhenNoOutputArrives() {
        FakeScheduler scheduler = new FakeScheduler();
        AtomicLong clock = new AtomicLong(10_000_000L);
        AtomicInteger nudges = new AtomicInteger();
        try (UmlPtySigioGuard guard = new UmlPtySigioGuard(
                () -> true, nudges::incrementAndGet, clock::get, scheduler)) {
            guard.onOutputObserved();
            clock.addAndGet(1_000_000L);
            guard.onWriteFlushed();

            scheduler.runAllDue(UmlPtySigioGuard.FIRST_NUDGE_DELAY_MS);
            assertEquals(1, nudges.get());

            scheduler.runAllDue(UmlPtySigioGuard.SECOND_NUDGE_DELAY_MS);
            assertEquals(2, nudges.get());
        }
    }

    @Test
    public void capsAtTwoNudgesForSilentNoEchoInputAndCoalescesBursts() {
        FakeScheduler scheduler = new FakeScheduler();
        AtomicLong clock = new AtomicLong(50_000_000L);
        AtomicInteger nudges = new AtomicInteger();
        try (UmlPtySigioGuard guard = new UmlPtySigioGuard(
                () -> true, nudges::incrementAndGet, clock::get, scheduler)) {
            guard.onOutputObserved();
            clock.addAndGet(1_000_000L);
            for (int i = 0; i < 100; i++) {
                clock.addAndGet(100_000L);
                guard.onWriteFlushed();
            }
            scheduler.runAllDue(UmlPtySigioGuard.SECOND_NUDGE_DELAY_MS);
            assertEquals(2, nudges.get());
        }
    }

    @Test
    public void sendsNoSignalAfterCloseOrProcessExit() {
        FakeScheduler scheduler = new FakeScheduler();
        AtomicLong clock = new AtomicLong(1_000_000L);
        AtomicBoolean alive = new AtomicBoolean(true);
        AtomicInteger nudges = new AtomicInteger();
        UmlPtySigioGuard guard = new UmlPtySigioGuard(
                alive::get, nudges::incrementAndGet, clock::get, scheduler);
        guard.onOutputObserved();
        clock.addAndGet(1_000_000L);
        guard.onWriteFlushed();
        guard.close();
        scheduler.runAllDue(100L);
        assertEquals(0, nudges.get());

        UmlPtySigioGuard guard2 = new UmlPtySigioGuard(
                alive::get, nudges::incrementAndGet, clock::get, scheduler);
        guard2.onOutputObserved();
        clock.addAndGet(1_000_000L);
        guard2.onWriteFlushed();
        alive.set(false);
        scheduler.runAllDue(100L);
        assertEquals(0, nudges.get());
        guard2.close();
    }

    private static final class FakeScheduler extends java.util.concurrent.AbstractExecutorService
            implements ScheduledExecutorService {
        private static final class Entry implements ScheduledFuture<Object> {
            final long dueMs;
            final Runnable task;
            boolean cancelled;
            boolean done;

            Entry(long dueMs, Runnable task) {
                this.dueMs = dueMs;
                this.task = task;
            }

            @Override public long getDelay(TimeUnit unit) { return unit.convert(dueMs, TimeUnit.MILLISECONDS); }
            @Override public int compareTo(Delayed o) { return Long.compare(dueMs, o.getDelay(TimeUnit.MILLISECONDS)); }
            @Override public boolean cancel(boolean mayInterruptIfRunning) { cancelled = true; return true; }
            @Override public boolean isCancelled() { return cancelled; }
            @Override public boolean isDone() { return done || cancelled; }
            @Override public Object get() { return null; }
            @Override public Object get(long timeout, TimeUnit unit) { return null; }
        }

        private final List<Entry> entries = new ArrayList<>();

        void runAllDue(long upToMs) {
            entries.sort((a, b) -> Long.compare(a.dueMs, b.dueMs));
            for (Entry entry : new ArrayList<>(entries)) {
                if (!entry.cancelled && !entry.done && entry.dueMs <= upToMs) {
                    entry.done = true;
                    entry.task.run();
                }
            }
        }

        @Override public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            Entry entry = new Entry(unit.toMillis(delay), command);
            entries.add(entry);
            return entry;
        }
        @Override public <V> ScheduledFuture<V> schedule(Callable<V> c, long d, TimeUnit u) { throw new UnsupportedOperationException(); }
        @Override public ScheduledFuture<?> scheduleAtFixedRate(Runnable c, long i, long p, TimeUnit u) { throw new UnsupportedOperationException(); }
        @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable c, long i, long d, TimeUnit u) { throw new UnsupportedOperationException(); }
        @Override public void shutdown() {}
        @Override public List<Runnable> shutdownNow() { return List.of(); }
        @Override public boolean isShutdown() { return false; }
        @Override public boolean isTerminated() { return false; }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
        @Override public void execute(Runnable command) { command.run(); }
    }
}
