package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.runtime.contract.BridgeClient;
import io.github.nyzeep.orchestella.runtime.engineqemu.QemuProcessLauncher;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/**
 * Pure JVM cache/lifecycle tests; no Android socket or VM is opened.
 *
 * <p>T2 (2026-11-10): driven through the extracted {@link ControlChannelLifecycle}
 * via the session's package-private test seams instead of field reflection.
 * Every intermediate cache state (a failed transport whose reader has not
 * exited, a client mid-handshake) is installed with
 * {@code installControlClientForTest}, and the terminal monitor is taken with
 * {@code terminalMonitorForTest} to prove the control protocol never needs
 * terminal-lock ownership. Assertion semantics are unchanged from the
 * reflection-driven version.
 */
public final class ControlChannelRecoveryTest {
    private static final AtomicInteger IDS = new AtomicInteger();
    private static final String TOKEN = "a".repeat(64);

    @Test
    public void unsupportedSessionRecoveryHasNoSideEffects() {
        CountingSession session = new CountingSession();
        assertFalse(session.recoverControlChannel());
        assertEquals(0, session.calls);
    }

    @Test
    public void avfDoesNotPretendItsCachedControlChannelCanReopen() throws Exception {
        BridgeClient failed = failedClient();
        AvfInstanceLauncher.AvfSession session = new AvfInstanceLauncher.AvfSession(null, failed);
        assertTrue(session.markBridgeServing());
        assertFalse(session.recoverControlChannel());
        assertSame(failed, session.bridgeClient());
        assertFalse(session.markBridgeServing());
    }

    @Test
    public void failedLiveClientIsRetiredWithoutStoppingTerminalOrVm() throws Exception {
        String id = nextId();
        FakeHandle handle = new FakeHandle();
        QemuInstanceLauncher.Session session = session(id, handle);
        assertTrue(session.markBridgeServing());
        BridgeClient failed = failedClient();
        session.installControlClientForTest(failed);
        assertSame(failed, session.bridgeClient());
        withLiveHolder(id, session, holder -> {
            assertTrue(session.recoverControlChannel());
            assertNull(session.cachedControlClientForTest());
            assertTrue(session.markBridgeServing());
            assertFalse(session.markBridgeServing());
            assertFalse(session.recoverControlChannel());
            assertTrue(holder.isAlive());
            assertSame(session, holder.rawSession());
            assertEquals(0, handle.destroyed);
        });
    }

    @Test
    public void healthyAndHandshakingClientsKeepTheirCacheAndServingOwner() throws Exception {
        String id = nextId();
        QemuInstanceLauncher.Session session = session(id, new FakeHandle());
        BridgeClient healthy = new BridgeClient(
                new ByteArrayInputStream("ORCHESTELLA/READY 1\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII)),
                new ByteArrayOutputStream());
        assertTrue(healthy.handshake(TOKEN).accepted());
        assertTrue(session.markBridgeServing());
        session.installControlClientForTest(healthy);
        withLiveHolder(id, session, holder -> {
            assertFalse(session.recoverControlChannel());
            assertSame(healthy, session.bridgeClient());
            assertFalse(session.markBridgeServing());
            HeldTransport transport = new HeldTransport();
            BridgeClient handshaking = new BridgeClient(transport, new ByteArrayOutputStream());
            handshaking.startResponsePump(null, 1000L);
            Thread hello = new Thread(() -> {
                try { handshaking.handshake(TOKEN); } catch (IOException ignored) { }
            });
            hello.start();
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                while (!"handshaking".equals(handshaking.readinessState()) && System.nanoTime() < deadline) {
                    Thread.yield();
                }
                assertEquals("handshaking", handshaking.readinessState());
                session.installControlClientForTest(handshaking);
                assertFalse(session.recoverControlChannel());
                assertSame(handshaking, session.bridgeClient());
            } finally {
                transport.release.countDown();
                hello.join(2000L);
                assertFalse(hello.isAlive());
                assertTrue(handshaking.awaitDisconnectedReader(2000L));
            }
        });
    }

    @Test
    public void missingOrForeignTerminalHolderRejectsRecovery() throws Exception {
        String id = nextId();
        FakeHandle handle = new FakeHandle();
        QemuInstanceLauncher.Session session = session(id, handle);
        BridgeClient failed = failedClient();
        session.installControlClientForTest(failed);
        try {
            assertFalse(session.recoverControlChannel());
            PersistentTerminalSessionPool.getInstance().register(id, new CountingSession());
            assertFalse(session.recoverControlChannel());
            assertSame(failed, session.bridgeClient());
            assertEquals(0, handle.destroyed);
        } finally {
            PersistentTerminalSessionPool.getInstance().unregister(id);
            session.close();
        }
    }

    @Test
    public void legacySessionWithUnknownIdentityRejectsRecovery() throws Exception {
        QemuInstanceLauncher.Session session = session(null, new FakeHandle());
        BridgeClient failed = failedClient();
        session.installControlClientForTest(failed);
        try {
            assertFalse(session.recoverControlChannel());
            assertSame(failed, session.bridgeClient());
        } finally {
            session.close();
        }
    }

    @Test(timeout = 9000L)
    public void activeFailedReaderCannotBeReplacedAfterBoundedWait() throws Exception {
        String id = nextId();
        FakeHandle handle = new FakeHandle();
        QemuInstanceLauncher.Session session = session(id, handle);
        HeldTransport transport = new HeldTransport();
        BridgeClient failed = failedClient(transport);
        session.installControlClientForTest(failed);
        try {
            withLiveHolder(id, session, holder -> {
                assertFalse(session.recoverControlChannel());
                assertSame(failed, session.bridgeClient());
                assertFalse(session.markBridgeServing());
                assertTrue(holder.isAlive());
                assertEquals(0, handle.destroyed);
            });
        } finally {
            transport.release.countDown();
            assertTrue(failed.awaitDisconnectedReader(2000L));
        }
    }

    @Test
    public void interruptedReaderWaitPreservesCacheAndInterrupt() throws Exception {
        String id = nextId();
        QemuInstanceLauncher.Session session = session(id, new FakeHandle());
        HeldTransport transport = new HeldTransport();
        BridgeClient failed = failedClient(transport);
        session.installControlClientForTest(failed);
        try {
            withLiveHolder(id, session, holder -> {
                Thread.currentThread().interrupt();
                try {
                    assertFalse(session.recoverControlChannel());
                    assertTrue(Thread.currentThread().isInterrupted());
                    assertSame(failed, session.bridgeClient());
                } finally {
                    Thread.interrupted();
                }
            });
        } finally {
            transport.release.countDown();
            assertTrue(failed.awaitDisconnectedReader(2000L));
        }
    }

    @Test
    public void closedSessionCannotRecoverOrClaimServing() throws Exception {
        String id = nextId();
        QemuInstanceLauncher.Session session = session(id, new FakeHandle());
        BridgeClient failed = failedClient();
        session.installControlClientForTest(failed);
        PersistentTerminalSessionPool pool = PersistentTerminalSessionPool.getInstance();
        synchronized (session.terminalMonitorForTest()) {
            assertTrue(pool.register(id, session).isAlive());
            // Retirement must be safe while the caller still owns the terminal
            // monitor: the actual stop runs outside the pool transition lock, and
            // recovery must fail on the closed control channel, not on a lock
            // that the caller happens to hold.
            session.close();
            assertFalse(session.recoverControlChannel());
            assertFalse(session.markBridgeServing());
            assertNull(session.bridgeClient());
            assertSame(failed, session.cachedControlClientForTest());
        }
        pool.unregister(id);
    }

    @Test(timeout = 10000L)
    public void closingWithSecondaryUnderTerminalLockRetiresControlFirstThenClosesSecondary() throws Exception {
        String id = nextId();
        QemuInstanceLauncher.Session session = session(id, new FakeHandle());
        BridgeClient failed = failedClient();
        session.installControlClientForTest(failed);
        CountDownLatch secondaryClosed = new CountDownLatch(1);
        HeldTransport ptyInput = new HeldTransport();
        TerminalPtyHub hub = new TerminalPtyHub(ptyInput, new ByteArrayOutputStream(), () -> {
            ptyInput.release.countDown();
            secondaryClosed.countDown();
        });
        session.installSecondaryForTest(hub);
        PersistentTerminalSessionPool pool = PersistentTerminalSessionPool.getInstance();
        try {
            synchronized (session.terminalMonitorForTest()) {
                assertTrue(pool.register(id, session).isAlive());
                session.close();
                assertFalse(session.recoverControlChannel());
                assertFalse(session.markBridgeServing());
                assertNull(session.bridgeClient());
                assertSame(failed, session.cachedControlClientForTest());
            }
            assertTrue("secondary hub must close once terminalLock is released",
                    secondaryClosed.await(3L, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (session.secondaryTerminals() != null && System.nanoTime() < deadline) {
                Thread.yield();
            }
            assertNull(session.secondaryTerminals());
        } finally {
            ptyInput.release.countDown();
            hub.close();
            pool.unregister(id);
        }
    }

    // T2 (2026-11-08): wall-clock budgets relaxed for cold-start load — a device
    // or CI host under load can spin past the old 1s readiness deadline and the
    // 4s junit timeout before the pump even schedules. Semantics and assertions
    // are unchanged; only the time budget grew (5s in-test budgets, 10s overall).
    @Test(timeout = 10000L)
    public void reenteredTerminalWaitsForTheExistingHandshakeWithoutAnotherReader() throws Exception {
        java.io.PipedInputStream inbound = new java.io.PipedInputStream(8192);
        try (java.io.PipedOutputStream replies = new java.io.PipedOutputStream(inbound)) {
            java.util.Set<Thread> readers = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
            BridgeClient client = new BridgeClient(new java.io.FilterInputStream(inbound) {
                @Override public int read() throws IOException {
                    readers.add(Thread.currentThread());
                    return super.read();
                }
            }, new ByteArrayOutputStream());
            client.startResponsePump(null, 1000L, 2000L);
            java.util.concurrent.ExecutorService callers = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                java.util.concurrent.Future<BridgeClient.Result> handshake = callers.submit(() -> client.handshake(TOKEN));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!"handshaking".equals(client.readinessState()) && System.nanoTime() < deadline) Thread.yield();
                assertEquals("handshaking", client.readinessState());
                java.util.concurrent.Future<Boolean> reentered = callers.submit(
                        () -> TerminalActivity.awaitCurrentControlReady(client, () -> true, 1500L));
                assertFalse(reentered.isDone());
                replies.write("ORCHESTELLA/READY 1\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                replies.flush();
                assertTrue(handshake.get(5L, TimeUnit.SECONDS).accepted());
                assertTrue(reentered.get(5L, TimeUnit.SECONDS));
                assertEquals(1, readers.size());
            } finally {
                callers.shutdownNow();
            }
        }
    }

    // T2 (2026-11-08): same wall-clock relaxation as the pump test above — the
    // retire-before-ready scenario keeps every assertion, only the budgets grow.
    @Test(timeout = 10000L)
    public void obsoleteTerminalWaiterRetiresWithoutInterruptingThePersistentHandshake() throws Exception {
        java.io.PipedInputStream inbound = new java.io.PipedInputStream(8192);
        try (java.io.PipedOutputStream replies = new java.io.PipedOutputStream(inbound)) {
            CountDownLatch helloWritten = new CountDownLatch(1);
            ByteArrayOutputStream outbound = new ByteArrayOutputStream() {
                @Override public void flush() throws IOException {
                    super.flush();
                    if (size() > 0) helloWritten.countDown();
                }
            };
            BridgeClient client = new BridgeClient(inbound, outbound);
            client.startResponsePump(null, 1000L, 2000L);
            java.util.concurrent.atomic.AtomicBoolean current = new java.util.concurrent.atomic.AtomicBoolean(true);
            java.util.concurrent.ExecutorService callers = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                java.util.concurrent.Future<BridgeClient.Result> handshake = callers.submit(() -> client.handshake(TOKEN));
                CountDownLatch checking = new CountDownLatch(1);
                java.util.concurrent.Future<Boolean> retired = callers.submit(() ->
                        TerminalActivity.awaitCurrentControlReady(client, () -> {
                            checking.countDown();
                            return current.get();
                        }, 1500L));
                assertTrue(checking.await(5L, TimeUnit.SECONDS));
                current.set(false);
                assertFalse(retired.get(5L, TimeUnit.SECONDS));
                // Wait until HELLO has actually been written (budget + pending armed) before sending READY.
                assertTrue(helloWritten.await(5L, TimeUnit.SECONDS));
                assertFalse(handshake.isDone());
                replies.write("ORCHESTELLA/READY 1\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                replies.flush();
                assertTrue(handshake.get(5L, TimeUnit.SECONDS).accepted());
                assertTrue(client.isReady());
            } finally {
                callers.shutdownNow();
            }
        }
    }

    @Test(timeout = 2000L)
    public void currentTerminalWaitHasABoundedDeadlineAndDoesNotSendAnotherHello() throws Exception {
        ByteArrayOutputStream outbound = new ByteArrayOutputStream();
        BridgeClient client = new BridgeClient(new ByteArrayInputStream(new byte[0]), outbound);
        assertFalse(TerminalActivity.awaitCurrentControlReady(client, () -> true, 30L));
        assertEquals(0, outbound.size());
    }

    private static String nextId() {
        return "control-recovery-test-" + IDS.incrementAndGet();
    }

    private static QemuInstanceLauncher.Session session(String id, FakeHandle handle) {
        return new QemuInstanceLauncher.Session("test-control", "test-terminal", null, handle, id);
    }

    private static BridgeClient failedClient() throws Exception {
        BridgeClient client = new BridgeClient(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());
        client.startResponsePump(null, 10L);
        try { client.awaitResponsePump(); } catch (IOException expected) { }
        assertEquals("failed", client.readinessState());
        return client;
    }

    private static BridgeClient failedClient(HeldTransport transport) throws Exception {
        BridgeClient client = new BridgeClient(transport, new ByteArrayOutputStream());
        client.startResponsePump(null, 10L);
        assertTrue(transport.entered.await(1L, TimeUnit.SECONDS));
        try {
            client.handshake(TOKEN);
            throw new AssertionError("Silent transport must fail the bounded handshake");
        } catch (IOException expected) {
            assertEquals("failed", client.readinessState());
        }
        return client;
    }

    private interface HolderCheck {
        void run(PersistentTerminalSessionPool.SessionHolder holder) throws Exception;
    }

    private static void withLiveHolder(String id, QemuInstanceLauncher.Session session, HolderCheck check)
            throws Exception {
        // Hold the terminal's existing lock so its pump remains live without
        // entering Android socket code. Recovery must not need this lock.
        PersistentTerminalSessionPool pool = PersistentTerminalSessionPool.getInstance();
        try {
            synchronized (session.terminalMonitorForTest()) {
                PersistentTerminalSessionPool.SessionHolder holder = pool.register(id, session);
                assertTrue(holder.isAlive());
                check.run(holder);
            }
        } finally {
            // Channel cleanup runs on the supervisor's bounded daemon worker, so a
            // caller-held session monitor must not span the retirement call.
            pool.unregister(id);
        }
    }

    /** Simulates a transport whose closed reader has not exited yet. */
    private static final class HeldTransport extends InputStream {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Override public int read() throws IOException {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Synthetic interrupted read", interrupted);
            }
            throw new IOException("Synthetic disconnected transport");
        }

        @Override public void close() { }
    }

    private static final class FakeHandle implements QemuProcessLauncher.ProcessHandle {
        int destroyed;
        @Override public int waitFor() { return 0; }
        @Override public boolean waitFor(long timeout, java.util.concurrent.TimeUnit unit) { return true; }
        @Override public void destroy() { destroyed++; }
        @Override public void destroyForcibly() { destroyed++; }
        @Override public boolean isAlive() { return false; }
    }

    private static final class CountingSession implements ExecutionSession {
        int calls;
        @Override public int waitFor() { calls++; return 0; }
        @Override public OutputStream terminalInput() { calls++; return new ByteArrayOutputStream(); }
        @Override public InputStream terminalOutput() { calls++; return new ByteArrayInputStream(new byte[0]); }
        @Override public OutputStream controlInput() { calls++; return new ByteArrayOutputStream(); }
        @Override public InputStream controlOutput() { calls++; return new ByteArrayInputStream(new byte[0]); }
        @Override public void close() { calls++; }
        @Override public void terminate() { calls++; }
    }
}
