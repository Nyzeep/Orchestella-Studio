package io.github.nyzeep.orchestella.runtime.network;

import io.github.nyzeep.orchestella.runtime.contract.PortConflictException;
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingEngine;
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import io.github.nyzeep.orchestella.runtime.contract.Protocol;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Contract tests for port forwarding manager, conflict detector, persistent store,
 * dynamic engine reconciliation, and live socket traffic (ADR-0008, ADR-0010, Ticket 29 AC-1 to AC-5).
 *
 * <p>The scenario set is strategy-neutral: {@link #main(String[])} runs it with
 * the QEMU-profile {@link SocketPortForwarder}, and other execution strategies
 * run the SAME scenarios by supplying their own live engine through
 * {@link #runAllScenarios(Path, LiveEngineFactory)} (Ticket 36 AC-3 — the AVF
 * profile re-runs this exact suite over its vsock forwarding engine).
 */
public final class PortForwardingManagerContractTest {

    /**
     * Supplies one started live engine for the traffic scenario, bound to the
     * given guest service port (the port the guest-side target listens on).
     */
    @FunctionalInterface
    public interface LiveEngineFactory {
        PortForwardingEngine create(int guestServicePort) throws Exception;
    }

    public static void main(String[] args) throws Exception {
        Path tempDir = args.length > 0 ? Paths.get(args[0]) : Files.createTempDirectory("pf-test");
        runAllScenarios(tempDir, guestServicePort -> new SocketPortForwarder());
        runUdpAndLanSocketForwarderScenarios(tempDir);
        revokedTcpGrantStopsExistingConnectionsBeforeUnbind();
        replacingUdpRuleDiscardsLateHandshakesAndReplies();
    }

    private static void revokedTcpGrantStopsExistingConnectionsBeforeUnbind() throws Exception {
        var loopback = (java.net.Inet4Address) InetAddress.getByName("127.0.0.1");
        for (boolean upload : new boolean[] {true, false}) {
            try (ServerSocket guest = new ServerSocket(0, 1, loopback);
                    SocketPortForwarder forwarder = new SocketPortForwarder()) {
                guest.setSoTimeout(3_000);
                int hostPort;
                try (ServerSocket probe = new ServerSocket(0, 1, loopback)) {
                    hostPort = probe.getLocalPort();
                }
                var allowed = new java.util.concurrent.atomic.AtomicBoolean(true);
                var rule = PortForwardingRule.builder().hostPort(hostPort).guestPort(guest.getLocalPort())
                        .bindAddress("0.0.0.0").allowLanExposure(true).build();
                forwarder.addRule(rule, new SocketPortForwarder.LanBinding(loopback, peer -> allowed.get()));
                try (Socket client = new Socket(loopback, hostPort); Socket service = guest.accept()) {
                    Socket sender = upload ? client : service;
                    Socket receiver = upload ? service : client;
                    receiver.setSoTimeout(3_000);
                    sender.getOutputStream().write(1);
                    assertEquals(1, receiver.getInputStream().read(), "established connection forwards");
                    allowed.set(false);
                    sender.getOutputStream().write(2);
                    try {
                        assertEquals(-1, receiver.getInputStream().read(), "no bytes after revocation");
                    } catch (java.net.SocketException reset) {
                        // A closed peer can report reset instead of EOF, depending on the OS.
                    }
                }
            }
        }
    }

    private static void replacingUdpRuleDiscardsLateHandshakesAndReplies() throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        int port;
        try (DatagramSocket probe = new DatagramSocket(0, loopback)) {
            port = probe.getLocalPort();
        }
        CountDownLatch connecting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch readerStarted = new CountDownLatch(1);
        CountDownLatch lateReply = new CountDownLatch(1);
        CountDownLatch replyReturned = new CountDownLatch(1);
        AtomicInteger closed = new AtomicInteger();
        LinkedBlockingQueue<Integer> destinations = new LinkedBlockingQueue<>();
        SocketPortForwarder.UdpGuestConnector connector = rule -> {
            int target = rule.guestPort();
            if (target == 8101) {
                connecting.countDown();
                awaitLatch(release);
            }
            return new SocketPortForwarder.UdpRelaySession() {
                @Override public void sendDatagram(byte[] data, int offset, int length) {
                    destinations.add(target);
                }

                @Override public byte[] receiveDatagram() throws IOException {
                    if (target == 8102) {
                        readerStarted.countDown();
                        // Simulate a reply already in the transport as the rule is revoked.
                        while (lateReply.getCount() != 0) {
                            try { lateReply.await(); } catch (InterruptedException ignored) { }
                        }
                        replyReturned.countDown();
                        return new byte[] {2};
                    }
                    awaitLatch(lateReply);
                    return null;
                }

                @Override public void close() { closed.incrementAndGet(); }
            };
        };
        try (DatagramSocket client = new DatagramSocket(0, loopback);
             SocketPortForwarder fwd = new SocketPortForwarder(r -> { throw new IOException(); },
                     connector, 4, 0)) {
            PortForwardingRule a = PortForwardingRule.defaultRule("hot", Protocol.UDP, port, 8101);
            PortForwardingRule b = PortForwardingRule.builder(a).guestPort(8102).build();
            PortForwardingRule c = PortForwardingRule.builder(a).guestPort(8103).build();
            fwd.addRule(a);
            DatagramPacket packet = new DatagramPacket(new byte[] {1}, 1, loopback, port);
            client.send(packet);
            awaitLatch(connecting);
            fwd.replaceRule(a, b);
            release.countDown();
            client.send(packet);
            assertEquals(8102, destinations.poll(3, TimeUnit.SECONDS), "old handshake must be discarded");
            awaitLatch(readerStarted);
            fwd.replaceRule(b, c);
            lateReply.countDown();
            awaitLatch(replyReturned);
            client.setSoTimeout(300);
            assertThrows(java.net.SocketTimeoutException.class, () -> client.receive(packet),
                    "replaced guest must not deliver a late reply");
            assertEquals(2, closed.get(), "each obsolete upstream must close exactly once");
        } finally {
            release.countDown();
            lateReply.countDown();
        }
    }

    private static void awaitLatch(CountDownLatch latch) throws IOException {
        try {
            if (!latch.await(3, TimeUnit.SECONDS)) throw new IOException("timed out waiting for UDP test");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(interrupted);
        }
    }

    /** Runs every scenario against the engine produced by {@code liveEngineFactory}. */
    public static void runAllScenarios(Path tempDir, LiveEngineFactory liveEngineFactory)
            throws Exception {
        cleanDirectory(tempDir);
        Files.createDirectories(tempDir);

        try {
            addsAndListsRulesWithDefaultLoopback(tempDir);
            detectsConflictOnDuplicateHostPortSameProtocol(tempDir);
            detectsConflictOnLanExposureOverlappingLoopback(tempDir);
            persistsRulesAcrossStoreAndManagerReconstruction(tempDir);
            reconcilesWithRunningEngineOnAdditionAndRemoval(tempDir);
            attachingRunningEngineReplaysExistingRules(tempDir);
            compilerEndpointsStayReservedWhenLoadingOldRules(tempDir);
            openPagesShareRuleChanges(tempDir);
            updatesRulesAtomicallyRollsBackSaveFailuresAndSerializesApplyRule(tempDir);
            removesRuleAndUpdatesStore(tempDir);
            verifiesLiveTrafficForwardingAndImmediateInvalidationOnRemoval(
                    tempDir, liveEngineFactory);
            System.out.println("PORT_FORWARDING_MANAGER_CONTRACT_TEST_OK");
        } finally {
            cleanDirectory(tempDir);
        }
    }

    private static void runUdpAndLanSocketForwarderScenarios(Path dir) throws Exception {
        cleanDirectory(dir);
        Files.createDirectories(dir);
        try (java.net.DatagramSocket guestUdp = new java.net.DatagramSocket(0, InetAddress.getByName("127.0.0.1"))) {
            int guestUdpPort = guestUdp.getLocalPort();
            Thread echoThread = new Thread(() -> {
                byte[] buf = new byte[4096];
                while (!guestUdp.isClosed()) {
                    try {
                        java.net.DatagramPacket p = new java.net.DatagramPacket(buf, buf.length);
                        guestUdp.receive(p);
                        byte[] reply = ("udp-echo:" + new String(p.getData(), p.getOffset(), p.getLength(), StandardCharsets.UTF_8))
                                .getBytes(StandardCharsets.UTF_8);
                        guestUdp.send(new java.net.DatagramPacket(reply, reply.length, p.getSocketAddress()));
                    } catch (IOException ignored) {
                        break;
                    }
                }
            }, "udp-guest-echo");
            echoThread.setDaemon(true);
            echoThread.start();

            int hostPort;
            try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                hostPort = s.getLocalPort();
            }

            try (SocketPortForwarder forwarder = SocketPortForwarder.loopbackTcpUdp()) {
                PortForwardingRule tcpRule = PortForwardingRule.builder()
                        .id("coexist-tcp").protocol(Protocol.TCP).hostPort(hostPort).guestPort(guestUdpPort)
                        .bindAddress("0.0.0.0").allowLanExposure(true).build();
                PortForwardingRule udpRule = PortForwardingRule.builder()
                        .id("coexist-udp").protocol(Protocol.UDP).hostPort(hostPort).guestPort(guestUdpPort)
                        .bindAddress("0.0.0.0").allowLanExposure(true).build();
                assertThrows(IOException.class, () -> forwarder.addRule(tcpRule),
                        "a saved wildcard cannot bind without a live network grant");
                var allowPeer = new java.util.concurrent.atomic.AtomicBoolean(false);
                var binding = new SocketPortForwarder.LanBinding(
                        (java.net.Inet4Address) InetAddress.getByName("127.0.0.1"),
                        peer -> allowPeer.get() && peer.isLoopbackAddress());
                forwarder.addRule(tcpRule, binding);
                forwarder.addRule(udpRule, binding);
                assertTrue(forwarder.isApplied(tcpRule), "scoped TCP rule must be applied");
                assertTrue(forwarder.isApplied(udpRule), "scoped UDP rule must coexist on same hostPort");

                try (java.net.DatagramSocket client = new java.net.DatagramSocket()) {
                    byte[] msg = "hello-udp".getBytes(StandardCharsets.UTF_8);
                    client.setSoTimeout(250);
                    client.send(new java.net.DatagramPacket(
                            msg, msg.length, InetAddress.getByName("127.0.0.1"), hostPort));
                    assertThrows(java.net.SocketTimeoutException.class,
                            () -> client.receive(new DatagramPacket(new byte[64], 64)),
                            "a denied peer must not receive a UDP reply");
                    assertEquals(0, forwarder.activeUdpSessionCount(udpRule.id()),
                            "denied traffic cannot allocate a guest relay");
                    allowPeer.set(true);
                    client.setSoTimeout(3_000);
                    client.send(new java.net.DatagramPacket(
                            msg, msg.length, InetAddress.getByName("127.0.0.1"), hostPort));
                    byte[] recv = new byte[1024];
                    java.net.DatagramPacket resp = new java.net.DatagramPacket(recv, recv.length);
                    client.receive(resp);
                    assertEquals("udp-echo:hello-udp",
                            new String(resp.getData(), resp.getOffset(), resp.getLength(), StandardCharsets.UTF_8),
                            "UDP forwarding round-trip");
                }

                forwarder.removeRule(udpRule);
                assertFalse(forwarder.isApplied(udpRule), "removed UDP rule must unbind");
                assertTrue(forwarder.isApplied(tcpRule), "removing UDP rule must keep coexisting TCP rule");
            }
        } finally {
            cleanDirectory(dir);
        }
    }

    private static void verifiesLiveTrafficForwardingAndImmediateInvalidationOnRemoval(
            Path dir, LiveEngineFactory liveEngineFactory) throws Exception {
        // Start a mock guest server
        ServerSocket guestServer = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        int guestPort = guestServer.getLocalPort();

        Thread serverThread = new Thread(() -> {
            try {
                while (!guestServer.isClosed()) {
                    Socket client = guestServer.accept();
                    try (client; OutputStream out = client.getOutputStream()) {
                        out.write("HELLO FROM GUEST\n".getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                }
            } catch (IOException ignored) {}
        }, "mock-guest-server");
        serverThread.setDaemon(true);
        serverThread.start();

        // Pick an available host port
        int hostPort;
        try (ServerSocket probe = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            hostPort = probe.getLocalPort();
        }

        PortForwardingStore store = new FilePortForwardingStore(dir);
        PortConflictDetector detector = new PortConflictDetector();
        PortForwardingManager manager = new PortForwardingManager("inst-live", store, detector);

        PortForwardingEngine engine = liveEngineFactory.create(guestPort);
        manager.attachEngine(engine);

        PortForwardingRule rule = PortForwardingRule.defaultRule("live-rule", Protocol.TCP, hostPort, guestPort);
        manager.addRule(rule);

        // AC-1: Connect to hostPort, traffic must reach guest server and receive payload
        try (Socket clientSocket = new Socket("127.0.0.1", hostPort)) {
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(clientSocket.getInputStream(), StandardCharsets.UTF_8));
            String line = reader.readLine();
            assertEquals("HELLO FROM GUEST", line, "AC-1: host port forward reaches guest server");
        }

        // AC-2: Remove rule hot without stopping
        boolean removed = manager.removeRule("live-rule");
        assertTrue(removed, "rule removed successfully");

        // Allow OS brief moment to close listener
        Thread.sleep(100);

        // Immediate connection attempt to hostPort must fail (Connection refused)
        assertThrows(
                IOException.class,
                () -> {
                    try (Socket socket = new Socket()) {
                        socket.connect(new InetSocketAddress("127.0.0.1", hostPort), 500);
                    }
                },
                "AC-2: connection after hot-removal must immediately fail without VM restart");

        if (engine instanceof AutoCloseable closeable) {
            closeable.close();
        }
        guestServer.close();
    }

    private static void addsAndListsRulesWithDefaultLoopback(Path dir) throws IOException {
        PortForwardingStore store = new FilePortForwardingStore(dir);
        PortConflictDetector detector = new PortConflictDetector();
        PortForwardingManager manager = new PortForwardingManager("inst-1", store, detector);

        PortForwardingRule rule1 = PortForwardingRule.defaultRule("r1", Protocol.TCP, 8080, 80);
        manager.addRule(rule1);

        List<PortForwardingRule> rules = manager.listRules();
        assertEquals(1, rules.size(), "rules size");
        assertEquals("r1", rules.get(0).id(), "rule id");
        assertEquals(PortForwardingRule.LOOPBACK_ADDRESS, rules.get(0).bindAddress(), "bindAddress");
        assertFalse(rules.get(0).isLanExposed(), "isLanExposed");

        Optional<PortForwardingRule> fetched = manager.getRule("r1");
        assertTrue(fetched.isPresent(), "fetched rule present");
        assertEquals(8080, fetched.get().hostPort(), "fetched hostPort");
    }

    private static void detectsConflictOnDuplicateHostPortSameProtocol(Path dir) throws IOException {
        PortForwardingStore store = new FilePortForwardingStore(dir);
        PortConflictDetector detector = new PortConflictDetector();
        PortForwardingManager manager = new PortForwardingManager("inst-conflict", store, detector);

        PortForwardingRule r1 = PortForwardingRule.defaultRule("r1", Protocol.TCP, 9090, 80);
        manager.addRule(r1);

        // Conflict: Same protocol (TCP) and same host port (9090)
        PortForwardingRule duplicate = PortForwardingRule.defaultRule("r2", Protocol.TCP, 9090, 8080);
        PortConflictException ex = assertThrows(
                PortConflictException.class,
                () -> manager.addRule(duplicate),
                "duplicate host port must throw PortConflictException (AC-5)");

        assertEquals(Protocol.TCP, ex.protocol(), "exception protocol");
        assertEquals(9090, ex.hostPort(), "exception hostPort");
        assertEquals("r1", ex.conflictingRuleId(), "conflictingRuleId");

        // Allowed: Different protocol (UDP) on same host port (9090)
        PortForwardingRule udpRule = PortForwardingRule.defaultRule("r-udp", Protocol.UDP, 9090, 90);
        manager.addRule(udpRule);
        assertEquals(2, manager.listRules().size(), "both TCP and UDP on same port allowed");
    }

    private static void detectsConflictOnLanExposureOverlappingLoopback(Path dir) throws IOException {
        PortForwardingStore store = new FilePortForwardingStore(dir);
        PortConflictDetector detector = new PortConflictDetector();
        PortForwardingManager manager = new PortForwardingManager("inst-lan-conflict", store, detector);

        PortForwardingRule loopback = PortForwardingRule.defaultRule("r-loopback", Protocol.TCP, 7070, 80);
        manager.addRule(loopback);

        // Adding 0.0.0.0 on same host port must conflict with existing 127.0.0.1
        PortForwardingRule lanRule = PortForwardingRule.builder()
                .id("r-lan")
                .protocol(Protocol.TCP)
                .hostPort(7070)
                .guestPort(80)
                .bindAddress(PortForwardingRule.LAN_EXPOSED_ADDRESS)
                .allowLanExposure(true)
                .build();

        assertThrows(
                PortConflictException.class,
                () -> manager.addRule(lanRule),
                "LAN exposed 0.0.0.0 rule must conflict with existing loopback rule on same port (AC-5)");
    }

    private static void persistsRulesAcrossStoreAndManagerReconstruction(Path dir) throws IOException {
        PortForwardingStore store1 = new FilePortForwardingStore(dir);
        PortConflictDetector detector1 = new PortConflictDetector();
        PortForwardingManager manager1 = new PortForwardingManager("inst-persist", store1, detector1);

        manager1.addRule(PortForwardingRule.defaultRule("r1", Protocol.TCP, 3000, 3000));
        manager1.addRule(PortForwardingRule.builder()
                .id("r2")
                .protocol(Protocol.UDP)
                .hostPort(4000)
                .guestPort(4000)
                .bindAddress(PortForwardingRule.LAN_EXPOSED_ADDRESS)
                .allowLanExposure(true)
                .description("Telemetry")
                .build());

        assertEquals(2, manager1.listRules().size(), "manager1 rules count");

        // Simulate application restart: create brand new store and manager pointing to same directory
        PortForwardingStore store2 = new FilePortForwardingStore(dir);
        PortConflictDetector detector2 = new PortConflictDetector();
        PortForwardingManager manager2 = new PortForwardingManager("inst-persist", store2, detector2);

        List<PortForwardingRule> restored = manager2.listRules();
        assertEquals(2, restored.size(), "restored rules count across restart (AC-3)");

        PortForwardingRule restoredR1 = manager2.getRule("r1").orElseThrow();
        assertEquals(Protocol.TCP, restoredR1.protocol(), "r1 protocol");
        assertEquals(3000, restoredR1.hostPort(), "r1 hostPort");
        assertEquals(PortForwardingRule.LOOPBACK_ADDRESS, restoredR1.bindAddress(), "r1 bindAddress");

        PortForwardingRule restoredR2 = manager2.getRule("r2").orElseThrow();
        assertEquals(Protocol.UDP, restoredR2.protocol(), "r2 protocol");
        assertEquals(4000, restoredR2.hostPort(), "r2 hostPort");
        assertEquals(PortForwardingRule.LAN_EXPOSED_ADDRESS, restoredR2.bindAddress(), "r2 bindAddress");
        assertTrue(restoredR2.isLanExposed(), "r2 isLanExposed");
        assertEquals("Telemetry", restoredR2.description(), "r2 description");
    }

    private static void reconcilesWithRunningEngineOnAdditionAndRemoval(Path dir) throws IOException {
        PortForwardingStore store = new FilePortForwardingStore(dir);
        PortConflictDetector detector = new PortConflictDetector();
        PortForwardingManager manager = new PortForwardingManager("inst-reconcile", store, detector);

        MockEngine engine = new MockEngine();
        manager.attachEngine(engine);

        PortForwardingRule rule = PortForwardingRule.defaultRule("dyn-1", Protocol.TCP, 5000, 80);
        manager.addRule(rule);

        assertEquals(1, engine.addedRules.size(), "engine received dynamic addition");
        assertEquals("dyn-1", engine.addedRules.get(0).id(), "added rule id");

        // Remove rule: engine must receive removeRule immediately (hot-reload, AC-2)
        boolean removed = manager.removeRule("dyn-1");
        assertTrue(removed, "removeRule return value");
        assertEquals(1, engine.removedRules.size(), "engine received dynamic removal");
        assertEquals("dyn-1", engine.removedRules.get(0).id(), "removed rule id");
        assertEquals(0, manager.listRules().size(), "manager rules empty after removal");
    }

    private static void attachingRunningEngineReplaysExistingRules(Path dir) throws IOException {
        PortForwardingStore store = new FilePortForwardingStore(dir);
        PortConflictDetector detector = new PortConflictDetector();
        PortForwardingManager manager = new PortForwardingManager("inst-replay", store, detector);

        manager.addRule(PortForwardingRule.defaultRule("r-pre-1", Protocol.TCP, 6001, 80));
        manager.addRule(PortForwardingRule.defaultRule("r-pre-2", Protocol.TCP, 6002, 80));

        manager.addRule(PortForwardingRule.builder().id("lan").hostPort(6003).guestPort(80)
                .bindAddress("0.0.0.0").allowLanExposure(true).build());
        // A new engine receives local rules only. A saved LAN template is not consent.
        MockEngine engine = new MockEngine();
        manager.attachEngine(engine);

        assertEquals(2, engine.addedRules.size(), "engine replayed rules on attach");
        assertTrue(engine.addedRules.stream().noneMatch(PortForwardingRule::isLanExposed),
                "restarting must not restore network access");
    }

    private static void removesRuleAndUpdatesStore(Path dir) throws IOException {
        PortForwardingStore store = new FilePortForwardingStore(dir);
        PortConflictDetector detector = new PortConflictDetector();
        PortForwardingManager manager = new PortForwardingManager("inst-remove", store, detector);

        manager.addRule(PortForwardingRule.defaultRule("to-del", Protocol.TCP, 7777, 80));
        assertEquals(1, manager.listRules().size(), "before removal");

        assertTrue(manager.removeRule("to-del"), "successful remove");
        assertFalse(manager.removeRule("non-existent"), "remove non-existent returns false");

        // Verify store on disk has 0 rules
        PortForwardingStore store2 = new FilePortForwardingStore(dir);
        assertEquals(0, store2.loadRules("inst-remove").size(), "store has 0 rules after removal");
    }

    private static void compilerEndpointsStayReservedWhenLoadingOldRules(Path dir) throws IOException {
        String instance = "inst-compiler-endpoints";
        PortForwardingStore store = new FilePortForwardingStore(dir);
        PortForwardingRule legacy = PortForwardingRule.defaultRule("legacy", Protocol.TCP, 3632, 80);
        store.saveRules(instance, List.of(legacy));
        PortForwardingManager manager = new PortForwardingManager(instance, store, new PortConflictDetector());
        MockEngine engine = new MockEngine();

        manager.attachEngine(engine);
        assertTrue(engine.addedRules.isEmpty(), "restart skips the reserved host endpoint");
        assertEquals(List.of(legacy), manager.listRules(), "old configuration remains available for removal");

        PortForwardingRule compileListener = PortForwardingRule.defaultRule(
                "new", Protocol.UDP, 3633, 8080);
        assertThrows(IOException.class, () -> manager.addRule(compileListener),
                "adding a reserved host endpoint is rejected");
        assertTrue(manager.removeRule(legacy.id()), "the user can delete the old rule");
        assertTrue(engine.removedRules.isEmpty(), "deleting the old rule cannot touch the compiler listener");
    }

    private static void openPagesShareRuleChanges(Path dir) throws IOException {
        String instance = "inst-shared-page";
        PortForwardingManager first = PortForwardingManager.forInstance(instance, dir);
        PortForwardingManager second = PortForwardingManager.forInstance(instance, dir);
        PortForwardingRule web = PortForwardingRule.defaultRule("web", Protocol.TCP, 8000, 80);
        PortForwardingRule ssh = PortForwardingRule.defaultRule("ssh", Protocol.TCP, 2222, 22);

        first.addRule(web);
        second.addRule(ssh);

        assertEquals(List.of(web, ssh), new FilePortForwardingStore(dir).loadRules(instance),
                "one page cannot overwrite an edit from another page");
    }

    private static void updatesRulesAtomicallyRollsBackSaveFailuresAndSerializesApplyRule(Path dir)
            throws IOException {
        Path storeDir = dir.resolve("update-contract");
        Files.createDirectories(storeDir);
        FailingSaveStore store = new FailingSaveStore(new FilePortForwardingStore(storeDir));
        PortForwardingManager manager = new PortForwardingManager(
                "inst-update", store, new PortConflictDetector());
        TrackingLiveEngine engine = new TrackingLiveEngine();

        PortForwardingRule first = PortForwardingRule.defaultRule("r1", Protocol.TCP, 8101, 80);
        PortForwardingRule other = PortForwardingRule.defaultRule("r2", Protocol.TCP, 8102, 81);
        manager.addRule(first, engine);
        manager.addRule(other, engine);

        // Update colliding with another rule's host port fails and leaves original applied.
        PortForwardingRule conflict = PortForwardingRule.builder(first).hostPort(8102).build();
        assertThrows(PortConflictException.class, () -> manager.updateRule(conflict, engine),
                "conflicting update must reject");
        assertTrue(engine.isApplied(first), "conflict preserves original rule");

        // Update onto reserved compiler port fails.
        PortForwardingRule reserved = PortForwardingRule.builder(first)
                .hostPort(PortForwardingRule.COMPILE_WORKER_HOST_PORT).build();
        assertThrows(IOException.class, () -> manager.updateRule(reserved, engine),
                "reserved host port update must reject");
        assertTrue(engine.isApplied(first), "reserved rejection preserves original rule");

        // Save failure rolls back live engine replacement.
        store.failNextSave = true;
        PortForwardingRule moved = PortForwardingRule.builder(first).hostPort(8103).guestPort(8080).build();
        assertThrows(IOException.class, () -> manager.updateRule(moved, engine),
                "store failure must fail update");
        assertTrue(engine.isApplied(first), "save failure must roll back live replacement");
        assertFalse(engine.isApplied(moved), "rolled-back replacement must not remain applied");
        assertEquals(first, manager.getRule("r1").orElseThrow(), "manager retains original rule");

        // Successful update and applyRule on an unapplied saved rule.
        assertTrue(manager.updateRule(moved, engine), "valid update returns true");
        assertTrue(engine.isApplied(moved), "moved rule is live");
        engine.removeRule(moved);
        assertFalse(engine.isApplied(moved), "manually stopped before applyRule");
        manager.applyRule("r1", engine);
        assertTrue(engine.isApplied(moved), "applyRule re-activates saved rule under lock");

        // A watchdog may hold an old loopback snapshot while the user edits the same ID.
        PortForwardingRule lan = PortForwardingRule.builder(moved)
                .bindAddress("0.0.0.0").allowLanExposure(true).build();
        manager.updateRule(lan, engine);
        manager.setListening(lan.id(), engine, false);
        manager.applyRule(moved.id(), engine);
        assertFalse(engine.isApplied(lan), "watchdog cannot apply a LAN template by stale ID");
        manager.setListening(lan.id(), engine, true);
        assertTrue(engine.isApplied(lan), "explicit re-enable still works");
        store.failNextSave = true;
        assertThrows(IOException.class, () -> manager.updateRule(moved, engine),
                "failed LAN-to-local save must be reported");
        assertFalse(engine.isApplied(lan) || engine.isApplied(moved),
                "a failed switch to loopback must not restore a LAN grant");
        manager.setListening(lan.id(), engine, true);
        store.failNextSave = true;
        assertThrows(IOException.class, () -> manager.removeRule(lan.id(), engine),
                "failed template deletion must be reported");
        assertFalse(engine.isApplied(lan), "rollback never grants LAN access after a revocation");
    }

    private static final class FailingSaveStore implements PortForwardingStore {
        private final PortForwardingStore delegate;
        boolean failNextSave;

        FailingSaveStore(PortForwardingStore delegate) {
            this.delegate = delegate;
        }

        @Override public List<PortForwardingRule> loadRules(String instanceId) throws IOException {
            return delegate.loadRules(instanceId);
        }

        @Override public void saveRules(String instanceId, List<PortForwardingRule> rules) throws IOException {
            if (failNextSave) {
                failNextSave = false;
                throw new IOException("simulated save failure");
            }
            delegate.saveRules(instanceId, rules);
        }

        @Override public void clearRules(String instanceId) throws IOException {
            delegate.clearRules(instanceId);
        }
    }

    private static final class TrackingLiveEngine implements PortForwardingEngine.Live {
        private final java.util.Map<String, PortForwardingRule> applied = new java.util.HashMap<>();

        @Override public void addRule(PortForwardingRule rule) throws IOException {
            applied.put(rule.id(), rule);
        }

        @Override public void removeRule(PortForwardingRule rule) throws IOException {
            applied.remove(rule.id(), rule);
        }

        @Override public boolean isRunning() { return true; }
        @Override public void refresh() {}
        @Override public boolean isApplied(PortForwardingRule rule) {
            return rule.equals(applied.get(rule.id()));
        }
    }

    private static final class MockEngine implements PortForwardingEngine {
        final List<PortForwardingRule> addedRules = new ArrayList<>();
        final List<PortForwardingRule> removedRules = new ArrayList<>();
        boolean running = true;

        @Override
        public void addRule(PortForwardingRule rule) {
            addedRules.add(rule);
        }

        @Override
        public void removeRule(PortForwardingRule rule) {
            removedRules.add(rule);
        }

        @Override
        public boolean isRunning() {
            return running;
        }
    }

    private static void cleanDirectory(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        Files.walk(dir)
                .sorted(Comparator.reverseOrder())
                .forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ignored) {
                    }
                });
    }

    private static void assertTrue(boolean condition, String description) {
        if (!condition) {
            throw new AssertionError(description);
        }
    }

    private static void assertFalse(boolean condition, String description) {
        if (condition) {
            throw new AssertionError(description);
        }
    }

    private static void assertEquals(Object expected, Object actual, String description) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(description + ": expected=" + expected + ", actual=" + actual);
        }
    }

    private static <T extends Throwable> T assertThrows(
            Class<T> type, ThrowingRunnable operation, String description) {
        try {
            operation.run();
        } catch (Throwable throwable) {
            if (type.isInstance(throwable)) {
                return type.cast(throwable);
            }
            throw new AssertionError(description + ": unexpected exception", throwable);
        }
        throw new AssertionError(description + ": expected exception " + type.getName());
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Throwable;
    }
}
