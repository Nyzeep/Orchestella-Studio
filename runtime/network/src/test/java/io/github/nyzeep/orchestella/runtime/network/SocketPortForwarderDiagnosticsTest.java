package io.github.nyzeep.orchestella.runtime.network;

import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import io.github.nyzeep.orchestella.runtime.contract.Protocol;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.Test;

/**
 * Diagnostics contract for {@link SocketPortForwarder}: every silent failure the forwarder used
 * to swallow must now reach a {@link PortForwardingObserver}, without the observer ever being
 * able to break forwarding.
 *
 * <p>Runs both as a {@code JavaExec main} (this module's {@code test} task excludes everything,
 * see {@code socketForwarderDiagnosticsTest} in {@code build.gradle.kts}) and as a plain JUnit
 * test class.
 */
public final class SocketPortForwarderDiagnosticsTest {

    private static final long TIMEOUT_MILLIS = 5000L;

    public static void main(String[] args) throws Exception {
        SocketPortForwarderDiagnosticsTest suite = new SocketPortForwarderDiagnosticsTest();
        suite.throwingObserverCannotBreakForwarding();
        suite.guestPortWithoutListenerIsReported();
        suite.repeatedFailuresAreThrottled();
        suite.sameIdReplacesAndClosesThePreviousListener();
        suite.retargetsInPlaceAndKeepsOriginalOnBindConflict();
        suite.rejectsUdpAndReservedCompilerPortsAndTracksIsApplied();
        suite.removeReplaceAndCloseReleaseHostPortForImmediateRebind();
        suite.concurrentRemoveAndSamePortReaddAndReentrantObserverDoNotRaceOrDeadlock();
        suite.closeEmitsOneSummaryPerRule();
        suite.revocationClosesAQuietUpstreamEvenAfterClientHalfClose();
        suite.editorProgressSeparatesConnectionsAndHalfCloses();
        suite.editorProgressDetachesOnCloseAndRetarget();
        suite.editorProgressRejectsOtherRulesAndSurvivesObserverFailure();
        System.out.println("SOCKET_FORWARDER_DIAGNOSTICS_TEST_OK");
    }

    @Test
    public void editorProgressSeparatesConnectionsAndHalfCloses() throws Exception {
        var loop = InetAddress.getByName("127.0.0.1");
        var rule = PortForwardingRule.defaultRule("private-8080-test", Protocol.TCP, freePort(), 8080);
        var events = new ConcurrentLinkedQueue<String>();
        try (var server = new ServerSocket(0, 2, loop);
                var forward = new SocketPortForwarder(r -> new Socket(loop, server.getLocalPort()), 2, 5000)) {
            server.setSoTimeout(2000);
            forward.addRule(rule);
            var trace = forward.observeEditorTransfers(rule, (id, upload, bytes, eof) ->
                    events.add(id + (upload ? " up " : " down ") + bytes + (eof ? " EOF" : "")));
            try (trace) {
                for (int i = 1; i <= 2; i++) {
                    try (var client = new Socket(loop, rule.hostPort()); var backend = server.accept()) {
                        client.setSoTimeout(2000);
                        backend.setSoTimeout(2000);
                        client.getOutputStream().write(1);
                        assertEquals(1, backend.getInputStream().read(), "first upload");
                        backend.getOutputStream().write(new byte[3]);
                        backend.shutdownOutput();
                        assertEquals(3, client.getInputStream().readAllBytes().length, "guest FIN reaches client");
                        client.getOutputStream().write(2);
                        client.shutdownOutput();
                        assertEquals(2, backend.getInputStream().read(), "reverse path still open");
                        assertEquals(-1, backend.getInputStream().read(), "client FIN reaches guest");
                        String id = Integer.toString(i);
                        await(() -> events.contains(id + " up 2 EOF") && events.contains(id + " down 3 EOF"),
                                "each half closes with its own cumulative total");
                        assertTrue(events.contains(id + " up 1") && events.contains(id + " up 2")
                                && events.contains(id + " down 3"), "flushed bytes for one connection");
                    }
                }
            }
        }
    }

    @Test
    public void editorProgressDetachesOnCloseAndRetarget() throws Exception {
        var observed = new AtomicInteger();
        var rule = PortForwardingRule.defaultRule("private-8080-local", Protocol.TCP, freePort(), 8080);
        try (var guest = startEchoServer(0);
                var forward = new SocketPortForwarder(r -> new Socket("127.0.0.1", guest.getLocalPort()), 8, 5000)) {
            forward.addRule(rule);
            var first = forward.observeEditorTransfers(rule, (id, up, n, fin) -> observed.incrementAndGet());
            try {
                forward.observeEditorTransfers(rule, (id, up, n, fin) -> {});
                throw new AssertionError("only one registration per listener");
            } catch (IllegalStateException expected) {
                assertTrue(forward.isApplied(rule), "duplicate observation must not close the listener");
            }
            first.close();
            assertEquals("PONG", readLine(rule.hostPort()), "unobserved connection");
            var second = forward.observeEditorTransfers(rule, (id, up, n, fin) -> observed.incrementAndGet());
            try (second) {
                first.close();
                assertEquals(0, observed.get(), "closed registration must never resume");
                assertEquals("PONG", readLine(rule.hostPort()), "new registration");
                await(() -> observed.get() > 0, "old close does not cancel new registration");
                var next = PortForwardingRule.builder(rule).description("new lease").build();
                forward.replaceRule(rule, next);
                var third = forward.observeEditorTransfers(next, (id, up, n, fin) -> {});
                try (third) {
                    forward.removeRule(next);
                    try {
                        forward.observeEditorTransfers(next, (id, up, n, fin) -> {});
                        throw new AssertionError("retired listener must reject observation");
                    } catch (IllegalStateException expected) {
                        assertTrue(!forward.isApplied(next), "removed");
                    }
                }
            }
        }
    }

    @Test
    public void editorProgressRejectsOtherRulesAndSurvivesObserverFailure() throws Exception {
        try (var guest = startEchoServer(0);
                var forward = new SocketPortForwarder(r -> new Socket("127.0.0.1", guest.getLocalPort()), 4, 5000)) {
            for (var other : new PortForwardingRule[] {
                    PortForwardingRule.defaultRule("manual", Protocol.TCP, freePort(), 8080),
                    PortForwardingRule.defaultRule("private-8080-wrong", Protocol.TCP, freePort(), 8000)}) {
                forward.addRule(other);
                try {
                    forward.observeEditorTransfers(other, (id, up, n, fin) -> {});
                    throw new AssertionError("other services must not opt in");
                } catch (IllegalArgumentException expected) {
                    assertEquals("PONG", readLine(other.hostPort()), "other traffic unaffected");
                }
                forward.removeRule(other);
            }
            var rule = PortForwardingRule.defaultRule("private-8080-test", Protocol.TCP, freePort(), 8080);
            var lan = PortForwardingRule.builder(rule).bindAddress(PortForwardingRule.LAN_EXPOSED_ADDRESS)
                    .allowLanExposure(true).build();
            try {
                forward.observeEditorTransfers(lan, (id, up, n, fin) -> {});
                throw new AssertionError("LAN rules are never eligible");
            } catch (IllegalArgumentException expected) {
                assertTrue(!forward.isApplied(lan), "no LAN endpoint");
            }
            forward.addRule(rule);
            var called = new CountDownLatch(1);
            var trace = forward.observeEditorTransfers(rule, (id, up, n, fin) -> {
                called.countDown();
                throw new IllegalStateException("counter failed");
            });
            try (trace) {
                assertEquals("PONG", readLine(rule.hostPort()), "observer failure must not interrupt relay");
                assertTrue(called.await(2, TimeUnit.SECONDS), "observer invoked");
            }
        }
    }

    @Test
    public void revocationClosesAQuietUpstreamEvenAfterClientHalfClose() throws Exception {
        var target = new AtomicReference<Socket>();
        var loop = InetAddress.getByName("127.0.0.1");
        try (var server = new ServerSocket(0, 1, loop);
                var forward = new SocketPortForwarder(rule -> {
                    var peer = new Socket(loop, server.getLocalPort());
                    target.set(peer);
                    return peer;
                }, 1, 30000)) {
            server.setSoTimeout(2000);
            var rule = PortForwardingRule.defaultRule("quiet", Protocol.TCP, freePort(), server.getLocalPort());
            forward.addRule(rule);
            try (var client = new Socket(loop, rule.hostPort()); var backend = server.accept()) {
                backend.setSoTimeout(2000);
                client.shutdownOutput();
                assertEquals(-1, backend.getInputStream().read(), "upstream must receive the half close");
                assertTrue(!target.get().isClosed(), "a half close must allow a response");
                forward.removeRule(rule);
                assertTrue(target.get().isClosed(), "revocation must close both ends before the idle timeout");
            }
        }
    }

    @Test
    public void throwingObserverCannotBreakForwarding() throws Exception {
        int guestPort = freePort();
        int hostPort = freePort();
        PortForwardingObserver hostile = new PortForwardingObserver() {
            @Override
            public void onAcceptFailure(String ruleId, int port, IOException cause, boolean fatal) {
                throw new IllegalStateException("observer exploded");
            }

            @Override
            public void onClientFailure(String ruleId, int port, IOException cause) {
                throw new IllegalStateException("observer exploded");
            }

            @Override
            public void onRelayFailure(String ruleId, String direction, IOException cause) {
                throw new IllegalStateException("observer exploded");
            }

            @Override
            public void onListenerReplaced(String ruleId, int port) {
                throw new IllegalStateException("observer exploded");
            }

            @Override
            public void onSummary(String ruleId, long suppressed, long failures) {
                throw new IllegalStateException("observer exploded");
            }
        };
        SocketPortForwarder forwarder = new SocketPortForwarder(hostile);
        try {
            PortForwardingRule rule = PortForwardingRule.defaultRule("hostile", Protocol.TCP, hostPort, guestPort);
            forwarder.addRule(rule);
            // First connection hits a dead guest port, so onClientFailure throws inside the accept
            // loop's worker; the loop itself must survive and keep accepting.
            assertEquals(-1, readOneByteOrEof(hostPort), "dead guest port closes the client");

            try (ServerSocket guest = startEchoServer(guestPort)) {
                assertTrue(guest.isBound(), "guest fixture bound");
                assertEquals("PONG", readLine(hostPort), "accept loop still forwards after observer threw");
            }
        } finally {
            forwarder.close();
        }
    }

    @Test
    public void guestPortWithoutListenerIsReported() throws Exception {
        RecordingObserver observer = new RecordingObserver();
        int guestPort = freePort();
        int hostPort = freePort();
        SocketPortForwarder forwarder = new SocketPortForwarder(observer);
        try {
            forwarder.addRule(PortForwardingRule.defaultRule("dead-guest", Protocol.TCP, hostPort, guestPort));
            assertEquals(-1, readOneByteOrEof(hostPort), "dead guest port closes the client");
            await(() -> observer.clientFailures.get() >= 1, "onClientFailure must be reported");
        } finally {
            forwarder.close();
        }
    }

    @Test
    public void repeatedFailuresAreThrottled() throws Exception {
        RecordingObserver observer = new RecordingObserver();
        int guestPort = freePort();
        int hostPort = freePort();
        SocketPortForwarder forwarder = new SocketPortForwarder(observer);
        try {
            forwarder.addRule(PortForwardingRule.defaultRule("throttled", Protocol.TCP, hostPort, guestPort));
            for (int attempt = 0; attempt < 5; attempt++) {
                readOneByteOrEof(hostPort);
            }
            await(() -> observer.clientFailures.get() >= 1, "the first failure of a key must always be reported");
            assertTrue(observer.clientFailures.get() < 5,
                    "same key within one second must be throttled, saw " + observer.clientFailures.get());
            // Let the remaining handlers finish so close() sees their suppressed counters.
            Thread.sleep(250L);
        } finally {
            forwarder.close();
        }
        assertTrue(observer.suppressedReports.get() >= 1, "the summary must report suppressed events");
    }

    @Test
    public void sameIdReplacesAndClosesThePreviousListener() throws Exception {
        RecordingObserver observer = new RecordingObserver();
        int guestPort = freePort();
        int firstHostPort = freePort();
        int secondHostPort = freePort();
        SocketPortForwarder forwarder = new SocketPortForwarder(observer);
        try (ServerSocket guest = startEchoServer(guestPort)) {
            assertTrue(guest.isBound(), "guest fixture bound");
            forwarder.addRule(PortForwardingRule.defaultRule("dup", Protocol.TCP, firstHostPort, guestPort));
            assertEquals("PONG", readLine(firstHostPort), "first listener forwards");

            forwarder.addRule(PortForwardingRule.defaultRule("dup", Protocol.TCP, secondHostPort, guestPort));
            assertEquals(1, observer.replaced.get(), "onListenerReplaced must fire once");

            await(() -> !isConnectable(firstHostPort), "the previous listener must be closed");
            assertEquals("PONG", readLine(secondHostPort), "the replacement listener forwards");

            forwarder.removeRule(PortForwardingRule.defaultRule("dup", Protocol.TCP, secondHostPort, guestPort));
            await(() -> !isConnectable(secondHostPort), "removed listener must refuse new connections");
        } finally {
            forwarder.close();
        }
    }

    @Test
    public void closeEmitsOneSummaryPerRule() throws Exception {
        RecordingObserver observer = new RecordingObserver();
        SocketPortForwarder forwarder = new SocketPortForwarder(observer);
        forwarder.addRule(PortForwardingRule.defaultRule("summary", Protocol.TCP, freePort(), freePort()));
        forwarder.close();
        assertTrue(observer.summaries.get() >= 1, "close() must emit onSummary");
    }

    @Test
    public void retargetsInPlaceAndKeepsOriginalOnBindConflict() throws Exception {
        try (SocketPortForwarder forwarder = new SocketPortForwarder();
                ServerSocket firstGuest = startEchoServer(0, "first");
                ServerSocket secondGuest = startEchoServer(0, "second");
                ServerSocket conflicting = new ServerSocket(
                        0, 50, InetAddress.getByName("127.0.0.1"))) {
            int hostPort = freePort();
            PortForwardingRule original = PortForwardingRule.defaultRule(
                    "stable", Protocol.TCP, hostPort, firstGuest.getLocalPort());
            forwarder.addRule(original);
            assertEquals("first", readLine(hostPort), "initial target");

            PortForwardingRule occupied = PortForwardingRule.builder(original)
                    .hostPort(conflicting.getLocalPort()).guestPort(secondGuest.getLocalPort()).build();
            try {
                forwarder.replaceRule(original, occupied);
                throw new AssertionError("the occupied host endpoint must reject the replacement");
            } catch (IOException expected) {
                assertEquals("first", readLine(hostPort), "bind conflict preserves the original target");
            }

            PortForwardingRule retargeted = PortForwardingRule.builder(original)
                    .guestPort(secondGuest.getLocalPort()).build();
            forwarder.replaceRule(original, retargeted);
            assertTrue(!forwarder.isApplied(original), "replaced rule must no longer report applied");
            assertTrue(forwarder.isApplied(retargeted), "replacement rule must report applied");
            assertEquals("second", readLine(hostPort), "same endpoint reaches the new target");

            PortForwardingRule redescribed = PortForwardingRule.builder(retargeted)
                    .description("Updated description").build();
            forwarder.replaceRule(retargeted, redescribed);
            assertTrue(forwarder.isApplied(redescribed), "description-only update updates active rule");
            forwarder.removeRule(redescribed);
            assertTrue(!forwarder.isApplied(redescribed), "removed rule must report not applied");
            await(() -> !isConnectable(hostPort), "revocation releases the listener");
        }
    }

    @Test
    public void rejectsUdpAndReservedCompilerPortsAndTracksIsApplied() throws Exception {
        SocketPortForwarder forwarder = new SocketPortForwarder();
        try {
            int free = freePort();
            PortForwardingRule udp = PortForwardingRule.defaultRule("udp", Protocol.UDP, free, 8080);
            try {
                forwarder.addRule(udp);
                throw new AssertionError("UDP forwarding must be rejected");
            } catch (IOException expected) {
                assertTrue(!forwarder.isApplied(udp), "rejected UDP rule cannot be applied");
            }
            for (int reserved : new int[] {
                    PortForwardingRule.COMPILE_WORKER_HOST_PORT,
                    PortForwardingRule.COMPILE_SUBMITTER_HOST_PORT}) {
                PortForwardingRule compile = PortForwardingRule.defaultRule("res-" + reserved, Protocol.TCP, reserved, 22);
                try {
                    forwarder.addRule(compile);
                    throw new AssertionError("reserved compiler port " + reserved + " must be rejected");
                } catch (IOException expected) {
                    assertTrue(!forwarder.isApplied(compile), "reserved port cannot be applied");
                }
            }
            PortForwardingRule valid = PortForwardingRule.defaultRule("valid", Protocol.TCP, free, 8080);
            forwarder.addRule(valid);
            assertTrue(forwarder.isApplied(valid), "valid TCP rule must be applied");
        } finally {
            forwarder.close();
        }
        assertTrue(!forwarder.isRunning(), "closed forwarder must not be running");
    }

    @Test
    public void removeReplaceAndCloseReleaseHostPortForImmediateRebind() throws Exception {
        int sharedPort = freePort();
        int movedPort = freePort();
        SocketPortForwarder first = new SocketPortForwarder();
        SocketPortForwarder second = new SocketPortForwarder();
        try (ServerSocket guest = startEchoServer(0, "HANDOFF")) {
            int guestPort = guest.getLocalPort();
            PortForwardingRule ruleA = PortForwardingRule.defaultRule("handoff-a", Protocol.TCP, sharedPort, guestPort);
            PortForwardingRule ruleB = PortForwardingRule.defaultRule("handoff-b", Protocol.TCP, sharedPort, guestPort);

            for (int iteration = 0; iteration < 20; iteration++) {
                first.addRule(ruleA);
                if (iteration % 2 == 0) {
                    assertEquals("HANDOFF", readLine(sharedPort), "first forwards before handoff");
                }
                first.removeRule(ruleA);

                second.addRule(ruleB);
                assertTrue(second.isApplied(ruleB), "second immediately rebinds released port on iteration " + iteration);
                if (iteration % 2 == 1) {
                    assertEquals("HANDOFF", readLine(sharedPort), "second forwards after handoff");
                }
                second.removeRule(ruleB);
            }

            first.addRule(ruleA);
            PortForwardingRule movedA = PortForwardingRule.builder(ruleA).hostPort(movedPort).build();
            first.replaceRule(ruleA, movedA);
            second.addRule(ruleB);
            assertEquals("HANDOFF", readLine(sharedPort), "second immediately rebinds port vacated by replaceRule");
            assertEquals("HANDOFF", readLine(movedPort), "first serves replacement port");

            second.close();
            try (ServerSocket rebound = new ServerSocket()) {
                rebound.setReuseAddress(true);
                rebound.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), sharedPort), 16);
                assertTrue(rebound.isBound(), "close() releases port before returning");
            }
        } finally {
            first.close();
            second.close();
        }
    }

    @Test
    public void concurrentRemoveAndSamePortReaddAndReentrantObserverDoNotRaceOrDeadlock() throws Exception {
        int sharedPort = freePort();
        int movedPort = freePort();
        try (ServerSocket guest = startEchoServer(0, "CONCURRENT")) {
            int guestPort = guest.getLocalPort();
            // 1. Rapid remove + immediate same-port re-add across distinct rule IDs on the SAME forwarder
            //    plus concurrent close() racing with removeRule().
            try (SocketPortForwarder forwarder = new SocketPortForwarder()) {
                for (int i = 0; i < 20; i++) {
                    PortForwardingRule ruleA = PortForwardingRule.defaultRule("race-a-" + i, Protocol.TCP, sharedPort, guestPort);
                    PortForwardingRule ruleB = PortForwardingRule.defaultRule("race-b-" + i, Protocol.TCP, sharedPort, guestPort);
                    forwarder.addRule(ruleA);
                    CountDownLatch removeStarted = new CountDownLatch(1);
                    AtomicReference<Throwable> removeError = new AtomicReference<>();
                    Thread remover = new Thread(() -> {
                        try {
                            removeStarted.countDown();
                            forwarder.removeRule(ruleA);
                        } catch (Throwable t) {
                            removeError.set(t);
                        }
                    }, "test-remover");
                    remover.start();
                    assertTrue(removeStarted.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS), "remover started");
                    // Spin briefly until removeRule drops ruleA from active listeners (the exact window
                    // where removeRule has released synchronized(this) and is draining acceptLoop).
                    await(() -> !forwarder.isApplied(ruleA), "ruleA must leave active listeners");
                    forwarder.addRule(ruleB);
                    remover.join(TIMEOUT_MILLIS);
                    assertTrue(!remover.isAlive(), "removeRule must finish promptly");
                    if (removeError.get() != null) {
                        throw new AssertionError("removeRule threw", removeError.get());
                    }
                    if (i % 4 == 0) {
                        assertEquals("CONCURRENT", readLine(sharedPort), "re-added rule forwards on iteration " + i);
                    }
                    forwarder.removeRule(ruleB);
                }
            }

            // 2. Concurrent removeRule() and close() must both leave the host port immediately bindable.
            SocketPortForwarder closing = new SocketPortForwarder();
            PortForwardingRule closingRule = PortForwardingRule.defaultRule("close-race", Protocol.TCP, sharedPort, guestPort);
            closing.addRule(closingRule);
            CountDownLatch startGate = new CountDownLatch(1);
            AtomicReference<Throwable> bgError = new AtomicReference<>();
            Thread remover = new Thread(() -> {
                try {
                    startGate.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
                    closing.removeRule(closingRule);
                } catch (Throwable t) {
                    bgError.set(t);
                }
            }, "test-close-race-remover");
            remover.start();
            startGate.countDown();
            closing.close();
            remover.join(TIMEOUT_MILLIS);
            if (bgError.get() != null) {
                throw new AssertionError("concurrent removeRule threw", bgError.get());
            }
            try (ServerSocket rebound = new ServerSocket()) {
                rebound.setReuseAddress(true);
                rebound.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), sharedPort), 16);
                assertTrue(rebound.isBound(), "close() racing removeRule() must release host port before returning");
            }

            // 3. Reentrant observer calling removeRule() inside onListenerReplaced() must not deadlock.
            AtomicReference<SocketPortForwarder> selfRef = new AtomicReference<>();
            PortForwardingRule original = PortForwardingRule.defaultRule("reentrant", Protocol.TCP, sharedPort, guestPort);
            PortForwardingRule replacement = PortForwardingRule.builder(original).hostPort(movedPort).build();
            PortForwardingObserver reentrant = new PortForwardingObserver() {
                @Override
                public void onListenerReplaced(String ruleId, int hostPort) {
                    SocketPortForwarder fw = selfRef.get();
                    if (fw != null) {
                        fw.removeRule(replacement);
                    }
                }
            };
            try (SocketPortForwarder forwarder = new SocketPortForwarder(reentrant)) {
                selfRef.set(forwarder);
                forwarder.addRule(original);
                forwarder.replaceRule(original, replacement);
                assertTrue(!forwarder.isApplied(replacement), "reentrant removeRule inside observer must succeed without deadlock");
                try (ServerSocket reboundOld = new ServerSocket(); ServerSocket reboundNew = new ServerSocket()) {
                    reboundOld.setReuseAddress(true);
                    reboundOld.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), sharedPort), 16);
                    reboundNew.setReuseAddress(true);
                    reboundNew.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), movedPort), 16);
                    assertTrue(reboundOld.isBound() && reboundNew.isBound(),
                            "both original and replaced ports must be released after reentrant removal");
                }
            }
        }
    }

    /** Counts the events the scenarios assert on instead of scraping log output. */
    private static final class RecordingObserver implements PortForwardingObserver {
        final AtomicInteger clientFailures = new AtomicInteger();
        final AtomicInteger replaced = new AtomicInteger();
        final AtomicInteger summaries = new AtomicInteger();
        final AtomicInteger suppressedReports = new AtomicInteger();

        @Override
        public void onClientFailure(String ruleId, int guestPort, IOException cause) {
            clientFailures.incrementAndGet();
        }

        @Override
        public void onListenerReplaced(String ruleId, int hostPort) {
            replaced.incrementAndGet();
        }

        @Override
        public void onSummary(String ruleId, long suppressedEvents, long failures) {
            summaries.incrementAndGet();
            if (suppressedEvents > 0) {
                suppressedReports.incrementAndGet();
            }
        }
    }

    /** Minimal guest service that answers one line per connection; closing it ends the thread. */
    private static ServerSocket startEchoServer(int port) throws IOException {
        return startEchoServer(port, "PONG");
    }

    private static ServerSocket startEchoServer(int port, String response) throws IOException {
        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 50);
        Thread thread = new Thread(() -> {
            while (!server.isClosed()) {
                try (Socket client = server.accept();
                        OutputStream out = client.getOutputStream()) {
                    client.getInputStream().read();
                    out.write((response + "\n").getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                } catch (IOException closing) {
                    return;
                }
            }
        }, "diagnostics-guest-server");
        thread.setDaemon(true);
        thread.start();
        return server;
    }

    private static String readLine(int port) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(2000);
            OutputStream out = socket.getOutputStream();
            out.write('x');
            out.flush();
            return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))
                    .readLine();
        }
    }

    /** Returns the first byte of the forwarded stream, or -1 when the peer closed it. */
    private static int readOneByteOrEof(int port) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(2000);
            return socket.getInputStream().read();
        }
    }

    private static boolean isConnectable(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 200);
            return true;
        } catch (IOException refused) {
            return false;
        }
    }

    private static int freePort() throws IOException {
        // OS ephemeral ranges can overlap the compiler bridge reservation.
        for (int attempt = 0; attempt < 32; attempt++) {
            try (ServerSocket probe = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
                if (!PortForwardingRule.isReservedHostPort(probe.getLocalPort())) {
                    return probe.getLocalPort();
                }
            }
        }
        throw new IOException("No non-reserved loopback port available for diagnostics");
    }

    private static void await(BooleanSupplier condition, String message) throws InterruptedException {
        long deadline = System.nanoTime() + TIMEOUT_MILLIS * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(25L);
        }
        throw new AssertionError(message);
    }

    private static void assertTrue(boolean value, String message) {
        if (!value) {
            throw new AssertionError(message);
        }
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(message + ": expected " + expected + " but was " + actual);
        }
    }
}
