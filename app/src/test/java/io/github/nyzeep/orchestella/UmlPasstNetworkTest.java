package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.runtime.contract.PortForwardingEngine.Live.InactiveReason;
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import io.github.nyzeep.orchestella.runtime.contract.Protocol;
import io.github.nyzeep.orchestella.runtime.contract.StorageContract;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlNetworkProfile;
import io.github.nyzeep.orchestella.runtime.network.FilePortForwardingStore;
import io.github.nyzeep.orchestella.runtime.network.LoopbackEndpointRegistry;
import io.github.nyzeep.orchestella.runtime.network.PortConflictDetector;
import io.github.nyzeep.orchestella.runtime.network.PortForwardingManager;
import io.github.nyzeep.orchestella.runtime.network.PortForwardingStore;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class UmlPasstNetworkTest {
    @Test
    public void onlyAssembledFedora45MayNeedTheLateBasicTarget() {
        assertEquals(60_000L, UmlPasstNetwork.initialTimeoutMs("fedora", "45", true));
        assertEquals(8_000L, UmlPasstNetwork.initialTimeoutMs("fedora", "45", false));
        assertEquals(8_000L, UmlPasstNetwork.initialTimeoutMs("fedora", "43", true));
        assertEquals(8_000L, UmlPasstNetwork.initialTimeoutMs("ubuntu", "26.04.1", true));
    }

    private static final String TOKEN =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Rule public final TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void argvContainsRequiredIsolationFlagsAndUnreachableDnsFallback() {
        Path pidFile = tmp.getRoot().toPath().resolve("passt.pid");
        List<String> withDns = Arrays.asList(
                UmlPasstNetwork.argv("/lib/libuml_passt.so", pidFile, 41234, "8.8.8.8"));
        assertTrue(withDns.contains("--no-map-gw"));
        assertFalse(withDns.contains("--no-icmp"));
        assertTrue(withDns.contains("--no-dhcp"));
        assertTrue(withDns.contains("10.0.2.3"));
        assertTrue(withDns.contains("8.8.8.8"));
        assertTrue(withDns.contains("127.0.0.1/41234:65353"));
        assertTrue(withDns.contains("none"));

        List<String> withoutDns = Arrays.asList(
                UmlPasstNetwork.argv("/lib/libuml_passt.so", pidFile, 41234, null));
        assertTrue(withoutDns.contains("192.0.2.53"));
    }

    @Test
    public void argvMapsHostLoopbackToGatewayOnlyWhenGpuRoutingEnabled() {
        Path pidFile = tmp.getRoot().toPath().resolve("passt-gpu.pid");
        List<String> gpuDisabled = Arrays.asList(
                UmlPasstNetwork.argv("/lib/libuml_passt.so", pidFile, 41234, "8.8.8.8", false));
        assertTrue(gpuDisabled.contains("--no-map-gw"));
        assertFalse(gpuDisabled.contains("--map-host-loopback"));

        List<String> gpuEnabled = Arrays.asList(
                UmlPasstNetwork.argv("/lib/libuml_passt.so", pidFile, 41234, "8.8.8.8", true));
        assertFalse(gpuEnabled.contains("--no-map-gw"));
        int flagIdx = gpuEnabled.indexOf("--map-host-loopback");
        assertTrue("GPU-enabled passt argv must include --map-host-loopback", flagIdx >= 0);
        assertEquals(UmlNetworkProfile.GUEST_GATEWAY, gpuEnabled.get(flagIdx + 1));
        assertFalse(gpuEnabled.contains("--no-icmp"));
        assertTrue(gpuEnabled.contains("--no-dhcp"));
        assertTrue(gpuEnabled.contains("127.0.0.1/41234:65353"));
        assertTrue(gpuEnabled.contains("none"));
    }

    @Test(timeout = 15000)
    public void spawnedPasstUsesGpuHostLoopbackFlagWhenConfigured() throws Exception {
        Path runtimeDir = tmp.newFolder("runtime-gpu-passt").toPath();
        Path netRoot = tmp.newFolder("network-gpu-passt").toPath();
        AtomicReference<List<String>> capturedArgv = new AtomicReference<>();
        try (FakeRelayServer relay = new FakeRelayServer(TOKEN, true)) {
            UmlPasstNetwork.PasstLauncher baseLauncher =
                    createFakeRelayLauncher(relay, new AtomicInteger(), false, () -> false);
            UmlPasstNetwork.PasstLauncher recordingLauncher = (argv, pidFile) -> {
                capturedArgv.compareAndSet(null, Arrays.asList(argv));
                return baseLauncher.spawn(argv, pidFile);
            };
            UmlPasstNetwork network = new UmlPasstNetwork(
                    runtimeDir,
                    netRoot,
                    "inst-gpu-passt",
                    "gen-gpu",
                    TOKEN,
                    () -> "/fake/libuml_passt.so",
                    10,
                    () -> {},
                    recordingLauncher,
                    new FakeRouteMonitor("wifi-net", "8.8.8.8"),
                    new io.github.nyzeep.orchestella.runtime.network.LoopbackEndpointRegistry(),
                    true);
            try {
                network.restoreBeforePublish();
                network.start();
                awaitStatus(network, UmlPasstNetwork.Status.READY, 5_000L);
            } finally {
                network.closeAfterGuestExit();
            }
        }
        List<String> argv = capturedArgv.get();
        assertTrue("expected passt spawn argv", argv != null && !argv.isEmpty());
        assertFalse(argv.contains("--no-map-gw"));
        int flagIdx = argv.indexOf("--map-host-loopback");
        assertTrue(flagIdx >= 0);
        assertEquals(UmlNetworkProfile.GUEST_GATEWAY, argv.get(flagIdx + 1));
    }

    @Test
    public void supportsRuleAllowsLoopbackTcpAndRejectsReservedOrNonLoopback() {
        UmlPasstNetwork network = new UmlPasstNetwork(
                tmp.getRoot().toPath(),
                tmp.getRoot().toPath().resolve("network"),
                "inst-1",
                TOKEN,
                () -> "/fake/libuml_passt.so",
                0,
                () -> {},
                (argv, pidFile) -> null,
                new FakeRouteMonitor(null, null));

        assertTrue(network.supportsRule(rule("ok", Protocol.TCP, 18080, 8080, false)));
        assertTrue(network.supportsRule(rule("udp", Protocol.UDP, 18080, 8080, false)));
        assertTrue(network.supportsRule(rule("lan-tcp", Protocol.TCP, 18080, 8080, true)));
        assertTrue(network.supportsRule(rule("lan-udp", Protocol.UDP, 18080, 8080, true)));
        assertFalse(network.supportsRule(rule("compile-w", Protocol.TCP, 3632, 3632, false)));
        assertFalse(network.supportsRule(rule("compile-s", Protocol.TCP, 3633, 3633, false)));
        assertFalse(network.supportsRule(rule(
                "relay", Protocol.TCP, 18080, UmlNetworkProfile.GUEST_RELAY_PORT, false)));
        assertFalse(network.supportsRule(rule(
                "display-relay", Protocol.TCP, 18081, UmlNetworkProfile.GUEST_DISPLAY_RELAY_PORT, false)));
        assertFalse(network.supportsRule(rule(
                "audio-relay", Protocol.TCP, 18082, UmlNetworkProfile.GUEST_AUDIO_RELAY_PORT, false)));
        assertFalse(network.supportsRule(rule(
                "udp-relay", Protocol.UDP, 18083, UmlNetworkProfile.GUEST_RELAY_PORT, false)));
        assertThrows(SecurityException.class, () -> PortForwardingRule.builder()
                .id("unconfirmed-lan").protocol(Protocol.TCP).hostPort(18084).guestPort(8080)
                .bindAddress("0.0.0.0").allowLanExposure(false).build());
    }

    @Test(timeout = 15000)
    public void udpForwardingAuthenticatesU1AndRegistersLanForwardingLease() throws Exception {
        Path runtimeDir = tmp.newFolder("runtime-udp").toPath();
        Path netRoot = tmp.newFolder("network-udp").toPath();
        ServerLeaseRegistry.getInstance().clear();
        int udpHostPort = freePort();
        PortForwardingRule lanUdp = rule("lan-udp-1", Protocol.UDP, udpHostPort, 5353, true);
        try (FakeRelayServer relay = new FakeRelayServer(TOKEN, true)) {
            FakeRouteMonitor routes = new FakeRouteMonitor("wifi-net", "8.8.8.8");
            UmlPasstNetwork network = new UmlPasstNetwork(
                    runtimeDir, netRoot, "inst-udp", TOKEN,
                    () -> "/fake/libuml_passt.so",
                    10, () -> {},
                    createFakeRelayLauncher(relay, new AtomicInteger(), false, () -> false),
                    routes);
            try {
                network.restoreBeforePublish();
                network.start();
                awaitStatus(network, UmlPasstNetwork.Status.READY, 5_000L);

                network.addRule(lanUdp);
                assertTrue(network.isApplied(lanUdp));
                assertTrue(ServerLeaseRegistry.getInstance().hasNetworkServingLease());
                assertEquals(1, ServerLeaseRegistry.getInstance().lanForwardingLeaseCount());

                try (java.net.DatagramSocket client = new java.net.DatagramSocket()) {
                    client.setSoTimeout(3_000);
                    byte[] payload = "ping-u1".getBytes(StandardCharsets.US_ASCII);
                    client.send(new java.net.DatagramPacket(
                            payload, payload.length, InetAddress.getByName("127.0.0.1"), udpHostPort));
                    byte[] respBuf = new byte[1024];
                    java.net.DatagramPacket resp = new java.net.DatagramPacket(respBuf, respBuf.length);
                    client.receive(resp);
                    assertEquals("udp-guest:5353:ping-u1",
                            new String(resp.getData(), resp.getOffset(), resp.getLength(), StandardCharsets.US_ASCII));
                }

                network.removeRule(lanUdp);
                assertFalse(network.isApplied(lanUdp));
                assertEquals(0, ServerLeaseRegistry.getInstance().lanForwardingLeaseCount());
            } finally {
                network.closeAfterGuestExit();
                ServerLeaseRegistry.getInstance().clear();
            }
        }
    }

    @Test(timeout = 15000)
    public void tcpAndUdpCoexistOnSameHostPortAndBindUpgradeAndUdpRetargetWork() throws Exception {
        Path runtimeDir = tmp.newFolder("runtime-coexist").toPath();
        Path netRoot = tmp.newFolder("network-coexist").toPath();
        ServerLeaseRegistry.getInstance().clear();
        int sharedPort = freePort();
        int upgradePort = freePort();
        PortForwardingRule lanTcp = rule("coexist-tcp", Protocol.TCP, sharedPort, 9100, true);
        PortForwardingRule lanUdp = rule("coexist-udp", Protocol.UDP, sharedPort, 5353, true);
        PortForwardingRule lanUdpRetarget = rule("coexist-udp", Protocol.UDP, sharedPort, 5354, true);
        PortForwardingRule loopTcp = rule("upgrade-tcp", Protocol.TCP, upgradePort, 9200, false);
        PortForwardingRule upgradedLanTcp = rule("upgrade-tcp", Protocol.TCP, upgradePort, 9200, true);
        try (FakeRelayServer relay = new FakeRelayServer(TOKEN, true)) {
            FakeRouteMonitor routes = new FakeRouteMonitor("wifi-net", "8.8.8.8");
            UmlPasstNetwork network = new UmlPasstNetwork(
                    runtimeDir, netRoot, "inst-coexist", "gen-c", TOKEN,
                    () -> "/fake/libuml_passt.so",
                    10, () -> {},
                    createFakeRelayLauncher(relay, new AtomicInteger(), false, () -> false),
                    routes,
                    new io.github.nyzeep.orchestella.runtime.network.LoopbackEndpointRegistry());
            try {
                network.restoreBeforePublish();
                network.start();
                awaitStatus(network, UmlPasstNetwork.Status.READY, 5_000L);

                // TCP + UDP on the exact same 0.0.0.0:sharedPort must coexist.
                network.addRule(lanTcp);
                network.addRule(lanUdp);
                assertTrue(network.isApplied(lanTcp));
                assertTrue(network.isApplied(lanUdp));
                assertEquals("guest:9100", echoRoundTrip(sharedPort, "tcp-ok"));

                // Same UDP client socket must switch from guest 5353 -> 5354 after replaceRule.
                try (java.net.DatagramSocket client = new java.net.DatagramSocket()) {
                    client.setSoTimeout(3_000);
                    byte[] p1 = "pkt1".getBytes(StandardCharsets.US_ASCII);
                    client.send(new java.net.DatagramPacket(
                            p1, p1.length, InetAddress.getByName("127.0.0.1"), sharedPort));
                    byte[] r1Buf = new byte[256];
                    java.net.DatagramPacket r1 = new java.net.DatagramPacket(r1Buf, r1Buf.length);
                    client.receive(r1);
                    assertEquals("udp-guest:5353:pkt1",
                            new String(r1.getData(), r1.getOffset(), r1.getLength(), StandardCharsets.US_ASCII));

                    network.replaceRule(lanUdp, lanUdpRetarget);
                    assertTrue(network.isApplied(lanUdpRetarget));

                    byte[] p2 = "pkt2".getBytes(StandardCharsets.US_ASCII);
                    client.send(new java.net.DatagramPacket(
                            p2, p2.length, InetAddress.getByName("127.0.0.1"), sharedPort));
                    byte[] r2Buf = new byte[256];
                    java.net.DatagramPacket r2 = new java.net.DatagramPacket(r2Buf, r2Buf.length);
                    client.receive(r2);
                    assertEquals("udp-guest:5354:pkt2",
                            new String(r2.getData(), r2.getOffset(), r2.getLength(), StandardCharsets.US_ASCII));
                }

                // Upgrading 127.0.0.1:upgradePort -> 0.0.0.0:upgradePort on the same rule must succeed.
                network.addRule(loopTcp);
                assertTrue(network.isApplied(loopTcp));
                network.replaceRule(loopTcp, upgradedLanTcp);
                assertTrue(network.isApplied(upgradedLanTcp));
                assertEquals("guest:9200", echoRoundTrip(upgradePort, "upgraded"));

                routes.lan.switchLink("second-wifi");
                assertFalse(network.isApplied(lanTcp));
                assertFalse(network.isApplied(lanUdpRetarget));
                assertFalse(network.isApplied(upgradedLanTcp));
                assertTrue(routes.lan.unregistered.await(3, TimeUnit.SECONDS));
                assertEquals(0, ServerLeaseRegistry.getInstance().lanForwardingLeaseCount());
                // A fresh explicit request can reuse the released endpoint.
                network.addRule(lanTcp);
                assertTrue(network.isApplied(lanTcp));
                assertEquals("guest:9100", echoRoundTrip(sharedPort, "reopened"));
            } finally {
                network.closeAfterGuestExit();
                ServerLeaseRegistry.getInstance().clear();
            }
        }
    }

    @Test(timeout = 15000)
    public void openAuthenticatedGuestLoopbackAuthenticatesAndClearsSocketTimeoutForStreaming()
            throws Exception {
        Path runtimeDir = tmp.newFolder("runtime-internal-loopback").toPath();
        Path netRoot = tmp.newFolder("network-internal-loopback").toPath();
        try (FakeRelayServer relay = new FakeRelayServer(TOKEN, true)) {
            FakeRouteMonitor routes = new FakeRouteMonitor("wifi-net", "8.8.8.8");
            UmlPasstNetwork network = new UmlPasstNetwork(
                    runtimeDir, netRoot, "inst-loopback", TOKEN,
                    () -> "/fake/libuml_passt.so",
                    10, () -> {},
                    createFakeRelayLauncher(relay, new AtomicInteger(), false, () -> false),
                    routes);
            try {
                assertThrows(IOException.class, () ->
                        network.openAuthenticatedGuestLoopback(UmlNetworkProfile.GUEST_DISPLAY_RELAY_PORT));
                assertThrows(IllegalArgumentException.class, () ->
                        network.openAuthenticatedGuestLoopback(UmlNetworkProfile.GUEST_RELAY_PORT));
                assertThrows(IllegalArgumentException.class, () ->
                        network.openAuthenticatedGuestLoopback(0));

                network.restoreBeforePublish();
                network.start();
                awaitStatus(network, UmlPasstNetwork.Status.READY, 5_000L);

                try (Socket displaySocket = network.openAuthenticatedGuestLoopback(
                        UmlNetworkProfile.GUEST_DISPLAY_RELAY_PORT)) {
                    assertEquals("streaming socket must clear auth timeout", 0, displaySocket.getSoTimeout());
                    assertTrue("streaming socket must enable TCP_NODELAY", displaySocket.getTcpNoDelay());
                    displaySocket.getOutputStream().write("ping\n".getBytes(StandardCharsets.US_ASCII));
                    displaySocket.getOutputStream().flush();
                    BufferedReader reader = new BufferedReader(
                            new InputStreamReader(displaySocket.getInputStream(), StandardCharsets.US_ASCII));
                    assertEquals("guest:" + UmlNetworkProfile.GUEST_DISPLAY_RELAY_PORT, reader.readLine());
                }
            } finally {
                network.closeAfterGuestExit();
            }
        }
    }

    @Test(timeout = 15000)
    public void awaitReadyWaitsAcrossColdStartRaceAndReturnsFalseOnTimeoutOrClose() throws Exception {
        Path runtimeDir = tmp.newFolder("runtime-await-ready").toPath();
        Path netRoot = tmp.newFolder("network-await-ready").toPath();
        try (FakeRelayServer relay = new FakeRelayServer(TOKEN, true)) {
            FakeRouteMonitor routes = new FakeRouteMonitor("wifi-net", "8.8.8.8");
            AtomicInteger spawns = new AtomicInteger();
            UmlPasstNetwork.PasstLauncher delayedLauncher = (argv, pidFile) -> {
                int pid = 7500 + spawns.incrementAndGet();
                int relayPort = extractRelayPort(argv);
                relay.acceptForPort(relayPort);
                Thread writer = new Thread(() -> {
                    try {
                        Thread.sleep(250L);
                        Files.write(pidFile, (pid + "\n").getBytes(StandardCharsets.US_ASCII));
                    } catch (Exception ignored) {
                    }
                }, "delayed-pid-writer");
                writer.setDaemon(true);
                writer.start();
                CountDownLatch stopped = new CountDownLatch(1);
                return new UmlPasstNetwork.PasstProcess() {
                    @Override public int pid() { return pid; }
                    @Override public void pump(int guestFd) {
                        try { stopped.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    }
                    @Override public void stopPump() { stopped.countDown(); }
                    @Override public boolean reap(boolean force) { return true; }
                    @Override public void close() { stopped.countDown(); }
                };
            };
            UmlPasstNetwork network = new UmlPasstNetwork(
                    runtimeDir, netRoot, "inst-await-ready", TOKEN,
                    () -> "/fake/libuml_passt.so",
                    10, () -> {}, delayedLauncher, routes);
            try {
                // Before start(), awaitReady fails fast without waiting out the timeout.
                long beforeStartNs = System.nanoTime();
                assertFalse(network.awaitReady(5_000L));
                assertTrue("unstarted awaitReady should fail fast",
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - beforeStartNs) < 1_000L);

                network.restoreBeforePublish();
                network.start();
                assertTrue("awaitReady must wait for delayed passt readiness", network.awaitReady(5_000L));
                try (Socket socket = network.openAuthenticatedGuestLoopback(
                        UmlNetworkProfile.GUEST_DISPLAY_RELAY_PORT)) {
                    socket.getOutputStream().write("hello\n".getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().flush();
                    BufferedReader reader = new BufferedReader(
                            new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    assertEquals("guest:" + UmlNetworkProfile.GUEST_DISPLAY_RELAY_PORT, reader.readLine());
                }
            } finally {
                network.closeAfterGuestExit();
            }
            assertFalse("closed network must return false from awaitReady", network.awaitReady(5_000L));

            // Verify UmlInstanceLauncher.openUmlDisplayStreams waits across cold start without racing.
            UmlPasstNetwork coldNetwork = new UmlPasstNetwork(
                    runtimeDir, netRoot, "inst-cold-display", TOKEN,
                    () -> "/fake/libuml_passt.so",
                    10, () -> {}, delayedLauncher, routes);
            try {
                coldNetwork.restoreBeforePublish();
                try (var streams = UmlInstanceLauncher.openUmlDisplayStreams(coldNetwork)) {
                    streams.output().write("ping\n".getBytes(StandardCharsets.US_ASCII));
                    streams.output().flush();
                    BufferedReader reader = new BufferedReader(
                            new InputStreamReader(streams.input(), StandardCharsets.US_ASCII));
                    assertEquals("guest:" + UmlNetworkProfile.GUEST_DISPLAY_RELAY_PORT, reader.readLine());
                }
            } finally {
                coldNetwork.closeAfterGuestExit();
            }
        }

        assertEquals(
                "audio-relay consumer-listening socket=orchestella-audio-inst1-abc12345",
                UmlInstanceLauncher.formatAudioRelayEvent(
                        "consumer-listening", "socket=orchestella-audio-inst1-abc12345"));
        assertEquals(
                "audio-relay transport-ready",
                UmlInstanceLauncher.formatAudioRelayEvent("transport-ready", ""));
        assertEquals(
                "audio-relay transport-ready",
                UmlInstanceLauncher.formatAudioRelayEvent("transport-ready", null));

        // Unready helper times out boundedly.
        Path runtimeDir2 = tmp.newFolder("runtime-await-timeout").toPath();
        Path netRoot2 = tmp.newFolder("network-await-timeout").toPath();
        try (FakeRelayServer relay = new FakeRelayServer(TOKEN, true)) {
            UmlPasstNetwork neverReady = new UmlPasstNetwork(
                    runtimeDir2, netRoot2, "inst-await-timeout", TOKEN,
                    () -> "/fake/libuml_passt.so",
                    10, () -> {},
                    createFakeRelayLauncher(relay, new AtomicInteger(), true, () -> false),
                    new FakeRouteMonitor("wifi-net", "8.8.8.8"));
            try {
                neverReady.restoreBeforePublish();
                neverReady.start();
                assertFalse("unready network must time out", neverReady.awaitReady(200L));
            } finally {
                neverReady.closeAfterGuestExit();
            }
        }
    }

    @Test(timeout = 15000)
    public void recoveryRetryHonorsATemporarilyPausedListenerUntilExplicitResume() throws Exception {
        Path root = tmp.newFolder("paused").toPath();
        PortForwardingRule ssh = rule("local", Protocol.TCP, freePort(), 22, false);
        PortForwardingManager manager = PortForwardingManager.forInstance("inst-1", root);
        manager.addRule(ssh);
        UmlPasstNetwork network = new UmlPasstNetwork(
                tmp.getRoot().toPath(), root, "inst-1", TOKEN, () -> "/fake/libuml_passt.so",
                10, () -> {}, (argv, pidFile) -> null, new FakeRouteMonitor(null, null));
        try {
            network.restoreBeforePublish();
            assertTrue(network.isApplied(ssh));
            manager.setListening(ssh.id(), network, false);
            assertFalse(network.isApplied(ssh));
            assertEquals(InactiveReason.PAUSED, network.inactiveReason(ssh));
            manager.applyRule(ssh.id(), network);
            assertFalse("recovery must respect a manual pause", network.isApplied(ssh));
            PortForwardingRule edited = PortForwardingRule.builder(ssh).description("new label").build();
            PortForwardingManager failedSave = new PortForwardingManager("inst-1", new PortForwardingStore() {
                @Override public List<PortForwardingRule> loadRules(String id) { return List.of(ssh); }
                @Override public void saveRules(String id, List<PortForwardingRule> rules) throws IOException {
                    throw new IOException("save failed");
                }
                @Override public void clearRules(String id) { throw new AssertionError(); }
            }, new PortConflictDetector());
            assertThrows(IOException.class, () -> failedSave.updateRule(edited, network));
            failedSave.applyRule(ssh.id(), network);
            assertFalse(network.isApplied(ssh));
            assertEquals(InactiveReason.PAUSED, network.inactiveReason(ssh));
            assertTrue(manager.updateRule(edited, network));
            manager.applyRule(edited.id(), network);
            assertEquals(InactiveReason.PAUSED, network.inactiveReason(edited));
            assertFalse(network.isApplied(edited));
            manager.setListening(ssh.id(), network, true);
            assertTrue(network.isApplied(edited));
            assertEquals(InactiveReason.NONE, network.inactiveReason(edited));
            manager.setListening(ssh.id(), network, false);
            assertTrue(manager.removeRule(ssh.id(), network));
            assertEquals(InactiveReason.NONE, network.inactiveReason(edited));
            manager.applyRule(ssh.id(), network);
            assertFalse(network.isApplied(edited));
        } finally {
            network.closeAfterGuestExit();
        }
    }

    @Test(timeout = 15000)
    public void startupConflictCanRecoverIndependentlyWithoutClaimingSshReadiness() throws Exception {
        Path root = tmp.newFolder("conflict").toPath();
        PortForwardingManager manager = PortForwardingManager.forInstance("inst-1", root);
        UmlPasstNetwork network = new UmlPasstNetwork(
                tmp.getRoot().toPath(), root, "inst-1", TOKEN, () -> "/fake/libuml_passt.so",
                10, () -> {}, (argv, pidFile) -> null, new FakeRouteMonitor(null, null));
        try {
            PortForwardingRule ssh;
            PortForwardingRule web;
            try (ServerSocket blocker = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                ssh = rule("local", Protocol.TCP, blocker.getLocalPort(), 22, false);
                web = rule("web", Protocol.TCP, freePort(), 8080, false);
                manager.addRule(ssh);
                manager.addRule(web);
                network.restoreBeforePublish();
                assertEquals(InactiveReason.PORT_UNAVAILABLE, network.inactiveReason(ssh));
                assertFalse(network.isApplied(ssh));
                assertTrue(network.isApplied(web));
                manager.setListening(web.id(), network, false);
                assertThrows(IOException.class, () -> manager.applyRule(ssh.id(), network));
            }
            manager.applyRule(web.id(), network);
            manager.applyRule(ssh.id(), network);
            assertFalse(network.isApplied(web));
            assertTrue(network.isApplied(ssh));
            assertEquals(InactiveReason.NONE, network.inactiveReason(ssh));
            assertFalse(LocalSshCheck.listening(network, ssh));
            assertTrue(LocalSshCheck.unavailable(List.of(ssh), network).contains("通道尚未就绪"));
        } finally {
            network.closeAfterGuestExit();
        }
    }

    @Test(timeout = 15000)
    public void offlineToOnlineTransitionForwardingHotSwapAndRestartRestoreWork() throws Exception {
        Path runtimeDir = tmp.newFolder("runtime").toPath();
        Path netRoot = tmp.newFolder("network").toPath();
        FilePortForwardingStore store = new FilePortForwardingStore(netRoot);

        int hostPortA = freePort();
        int hostPortB = freePort();
        PortForwardingRule persisted = rule("persisted", Protocol.TCP, hostPortA, 9001, false);
        PortForwardingRule savedLan = rule("lan", Protocol.UDP, hostPortA, 9001, true);
        store.saveRules("inst-1", List.of(persisted, savedLan));

        try (FakeRelayServer relay = new FakeRelayServer(TOKEN, true)) {
            FakeRouteMonitor routes = new FakeRouteMonitor(null, null);
            List<UmlPasstNetwork.Status> observedStatuses = new CopyOnWriteArrayList<>();
            AtomicInteger spawnCount = new AtomicInteger();

            UmlPasstNetwork.PasstLauncher launcher = createFakeRelayLauncher(relay, spawnCount, false, () -> false);
            UmlPasstNetwork network = new UmlPasstNetwork(
                    runtimeDir, netRoot, "inst-1", TOKEN,
                    () -> "/fake/libuml_passt.so",
                    10, () -> {}, launcher, routes);
            try {
                network.restoreBeforePublish();
                assertTrue(network.isRunning());
                assertTrue(network.isApplied(persisted));
                assertFalse(network.isApplied(savedLan));
                assertThrows(IOException.class, () -> network.addRule(savedLan));

                network.start();
                awaitStatus(network, UmlPasstNetwork.Status.OFFLINE, 5_000L);
                // Persisted rule restores forwarding as soon as guest relay is ready.
                assertEquals("guest:9001", echoRoundTrip(hostPortA, "hello"));

                // Transition offline -> online with IPv4 DNS without spurious HELPER_EXITED.
                routes.update("wifi-net", "8.8.8.8", observedStatuses::add, network);
                awaitStatus(network, UmlPasstNetwork.Status.READY, 5_000L);
                assertTrue(spawnCount.get() >= 2);
                assertFalse(network.isApplied(savedLan));
                assertFalse("route transition must not report HELPER_EXITED",
                        observedStatuses.contains(UmlPasstNetwork.Status.HELPER_EXITED));

                // Hot update retargets guest port on same host port.
                PortForwardingRule retargeted = rule("persisted", Protocol.TCP, hostPortA, 9002, false);
                network.replaceRule(persisted, retargeted);
                assertTrue(network.isApplied(retargeted));
                assertEquals("guest:9002", echoRoundTrip(hostPortA, "world"));

                // Conflict keeps original listener alive and serving.
                try (ServerSocket blocker = new ServerSocket(hostPortB, 1, InetAddress.getByName("127.0.0.1"))) {
                    PortForwardingRule conflicting = rule("persisted", Protocol.TCP, hostPortB, 9003, false);
                    assertThrows(IOException.class, () -> network.replaceRule(retargeted, conflicting));
                    assertTrue(network.isApplied(retargeted));
                    assertEquals("guest:9002", echoRoundTrip(hostPortA, "still-alive"));
                }

                // Revoke releases host listener.
                network.removeRule(retargeted);
                assertFalse(network.isApplied(retargeted));
            } finally {
                network.closeAfterGuestExit();
            }
            assertEquals(UmlPasstNetwork.Status.STOPPED, network.status());
            assertFalse(network.isRunning());
        }
    }

    @Test(timeout = 15000)
    public void routeChangeAloneRevokesLanButKeepsLocalRulesWhenLanCallbackIsMissed() throws Exception {
        var routes = new FakeRouteMonitor("first", null);
        try (FakeRelayServer relay = new FakeRelayServer(TOKEN, true)) {
            var network = new UmlPasstNetwork(tmp.newFolder("runtime-switched").toPath(),
                    tmp.newFolder("network-switched").toPath(), "inst-switch", TOKEN,
                    () -> "/fake/libuml_passt.so", 10, () -> {},
                    createFakeRelayLauncher(relay, new AtomicInteger(), false, () -> false), routes);
            try {
                network.restoreBeforePublish();
                network.start();
                assertTrue(network.awaitReady(5000));
                long previous = network.loopbackEpoch();
                var local = rule("local", Protocol.TCP, freePort(), 9001, false);
                network.addRule(local);
                var lan = rule("lan", Protocol.TCP, freePort(), 9002, true);
                network.addRule(lan);
                assertEquals("guest:9002", echoRoundTrip(lan.hostPort(), "hello"));
                // Simulate only the default-route callback arriving. Two private
                // networks can assign the same address to the phone.
                routes.current.set(new UmlPasstNetwork.HostRoute("second", null));
                routes.callback.run();
                assertFalse(network.isApplied(lan));
                assertTrue(routes.lan.unregistered.await(2, TimeUnit.SECONDS));
                assertTrue(network.awaitReady(5000));
                assertTrue(network.loopbackEpoch() > previous);
                assertEquals("guest:9001", echoRoundTrip(local.hostPort(), "hello"));
                assertThrows(IOException.class, () -> new Socket("127.0.0.1", lan.hostPort()).close());
            } finally {
                network.closeAfterGuestExit();
            }
        }
    }

    @Test(timeout = 15000)
    public void healthIsLiveAndOnlyApprovedRecoveryReplacesABrokenRelay() throws Exception {
        var routes = new FakeRouteMonitor("first", null);
        var starts = new AtomicInteger();
        try (FakeRelayServer initial = new FakeRelayServer(TOKEN, true);
             FakeRelayServer restored = new FakeRelayServer(TOKEN, true)) {
            var network = new UmlPasstNetwork(tmp.newFolder("runtime-check").toPath(),
                    tmp.newFolder("network-check").toPath(), "inst-check", TOKEN,
                    () -> "/fake/libuml_passt.so", 10, () -> {},
                    (args, pidFile) -> createFakeRelayLauncher(starts.get() == 0 ? initial : restored,
                            starts, false, () -> false).spawn(args, pidFile), routes);
            try {
                network.restoreBeforePublish();
                assertFalse(network.checkRelay());
                network.start();
                assertTrue(network.awaitReady(5000));
                assertTrue(network.checkRelay());
                assertTrue(network.recoverRelay(() -> true));
                assertEquals(1, starts.get());
                var local = rule("local", Protocol.TCP, freePort(), 9001, false);
                network.addRule(local);
                var lan = rule("lan", Protocol.TCP, freePort(), 9002, true);
                network.addRule(lan);
                initial.close(); // the helper is still running, but no longer serving
                assertFalse(network.checkRelay());
                assertFalse(network.recoverRelay(() -> false));
                assertEquals(1, starts.get());
                assertTrue(network.recoverRelay(() -> true));
                assertEquals(2, starts.get());
                assertFalse(network.isApplied(lan));
                assertEquals("guest:9001", echoRoundTrip(local.hostPort(), "hello"));
            } finally {
                network.closeAfterGuestExit();
            }
            assertFalse(network.checkRelay());
            assertThrows(IOException.class, () -> network.recoverRelay(() -> true));
            assertEquals(2, starts.get());
        }
    }

    @Test(timeout = 15000)
    public void helperCrashCannotReopenALanListenerOnTheSameNetwork() throws Exception {
        var routes = new FakeRouteMonitor("wifi", null);
        var running = new AtomicReference<UmlPasstNetwork.PasstProcess>();
        try (FakeRelayServer relay = new FakeRelayServer(TOKEN, true)) {
            var launcher = createFakeRelayLauncher(relay, new AtomicInteger(), false, () -> false);
            var network = new UmlPasstNetwork(tmp.newFolder("runtime-crash").toPath(),
                    tmp.newFolder("network-crash").toPath(), "inst-crash", TOKEN,
                    () -> "/fake/libuml_passt.so", 10, () -> {}, (args, pidFile) -> {
                        var child = launcher.spawn(args, pidFile);
                        running.set(child);
                        return child;
                    }, routes);
            try {
                network.restoreBeforePublish();
                var lan = rule("lan", Protocol.TCP, freePort(), 9002, true);
                assertThrows(IOException.class, () -> network.addRule(lan));
                network.start();
                assertTrue(network.awaitReady(5000));
                network.addRule(lan);
                long previous = network.loopbackEpoch();
                running.get().stopPump();
                assertTrue(routes.lan.unregistered.await(3, TimeUnit.SECONDS));
                assertTrue(network.awaitReady(5000));
                assertTrue(network.loopbackEpoch() > previous);
                assertFalse(network.isApplied(lan));
                assertThrows(IOException.class, () -> new Socket("127.0.0.1", lan.hostPort()).close());
                // A fresh, explicit grant on the new transport can still be used.
                network.addRule(lan);
                assertEquals("guest:9002", echoRoundTrip(lan.hostPort(), "again"));
            } finally {
                network.closeAfterGuestExit();
            }
        }
    }

    @Test(timeout = 40000)
    public void invalidRelayTokenFailsAuthAndMarksGuestSetupUnavailable() throws Exception {
        Path runtimeDir = tmp.newFolder("runtime-badauth").toPath();
        Path netRoot = tmp.newFolder("network-badauth").toPath();
        String wrongToken = "f".repeat(64);
        AtomicInteger starts = new AtomicInteger();
        try (FakeRelayServer relay = new FakeRelayServer(wrongToken, true)) {
            FakeRouteMonitor routes = new FakeRouteMonitor("net", null);
            UmlPasstNetwork network = new UmlPasstNetwork(
                    runtimeDir, netRoot, "inst-badauth", TOKEN,
                    () -> "/fake/libuml_passt.so",
                    10, () -> {},
                    createFakeRelayLauncher(relay, starts, false, () -> false),
                    routes);
            try {
                network.restoreBeforePublish();
                network.start();
                // Wait for the exhausted worker. STARTING can mask the first failure.
                assertFalse(network.awaitReady(35000));
                assertEquals(3, starts.get());
                assertEquals(0, network.loopbackEpoch());
                assertFalse(network.startup().coldRetryUsed());
                assertEquals(UmlPasstNetwork.Status.GUEST_SETUP_UNAVAILABLE, network.status());
            } finally {
                network.closeAfterGuestExit();
            }
        }
    }

    @Test(timeout = 20000)
    public void onlyCurrentShellCanWakeAnExhaustedColdRelay() throws Exception {
        exerciseColdRelay(false, false);
    }

    @Test(timeout = 20000)
    public void shellDuringLastAttemptAllowsExactlyOneExtraAttempt() throws Exception {
        exerciseColdRelay(true, false);
    }

    @Test(timeout = 20000)
    public void replacementAfterShellRegistrationCannotSpendTheRetry() throws Exception {
        exerciseColdRelay(true, true);
    }

    private void exerciseColdRelay(boolean earlyShell, boolean superseded) throws Exception {
        AtomicInteger starts = new AtomicInteger();
        AtomicInteger readyEvents = new AtomicInteger();
        AtomicBoolean owner = new AtomicBoolean(true);
        CountDownLatch thirdSpawn = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        try (FakeRelayServer late = new FakeRelayServer("f".repeat(64), true);
             FakeRelayServer live = new FakeRelayServer(TOKEN, true)) {
            UmlPasstNetwork.PasstLauncher launcher = (argv, pid) -> {
                int n = starts.incrementAndGet();
                if (n < 3 || n == 4 && earlyShell) throw new IOException("not ready yet");
                if (n == 3 && earlyShell) {
                    thirdSpawn.countDown();
                    try {
                        assertTrue(resume.await(3, TimeUnit.SECONDS));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException(interrupted);
                    }
                }
                return createFakeRelayLauncher(n == 3 ? late : live, new AtomicInteger(), false, () -> false)
                        .spawn(argv, pid);
            };
            var network = new UmlPasstNetwork(tmp.newFolder().toPath(), tmp.newFolder().toPath(),
                    "cold", "boot", TOKEN, () -> "/fake/libuml_passt.so", 10, () -> {}, launcher,
                    new FakeRouteMonitor(null, null), new LoopbackEndpointRegistry());
            try {
                network.restoreBeforePublish();
                network.setLoopbackReadyListener(readyEvents::incrementAndGet);
                network.start();
                if (earlyShell) {
                    assertTrue(thirdSpawn.await(5, TimeUnit.SECONDS));
                    network.shellReady("boot", owner::get);
                    if (superseded) owner.set(false);
                    resume.countDown();
                    if (superseded) {
                        assertFalse(network.awaitReady(12000));
                        assertEquals(UmlPasstNetwork.Status.GUEST_SETUP_UNAVAILABLE, network.status());
                        assertFalse(network.startup().coldRetryUsed());
                        assertEquals(3, starts.get());
                        assertEquals(0, readyEvents.get());
                        return;
                    }
                } else {
                    assertFalse(network.awaitReady(12000));
                    assertEquals(UmlPasstNetwork.Status.GUEST_SETUP_UNAVAILABLE, network.status());
                    network.shellReady("old", () -> true);
                    network.shellReady("boot", () -> false);
                    assertFalse(network.awaitReady(300));
                    assertEquals(3, starts.get());
                    network.shellReady("boot", () -> true);
                }
                assertEquals(!earlyShell, network.awaitReady(12000));
                assertEquals(4, starts.get());
                assertTrue(network.startup().coldRetryUsed());
                assertEquals(0, network.startup().refreshRequests());
                network.shellReady("boot", () -> true);
                if (earlyShell) {
                    assertEquals(-1, network.startup().relayReadyNanos());
                    assertFalse(network.awaitReady(300));
                    assertEquals(4, starts.get());
                    network.refresh();
                    assertTrue(network.awaitReady(3000));
                    assertEquals(1, network.startup().refreshRequests());
                }
                assertTrue(network.checkRelay());
                assertTrue(network.startup().relayReadyNanos() > 0);
                assertEquals(1, network.loopbackEpoch());
                assertEquals(UmlPasstNetwork.Status.OFFLINE, network.status());
            } finally {
                resume.countDown();
                network.closeAfterGuestExit();
            }
            network.shellReady("boot", () -> true);
            assertEquals(earlyShell ? 5 : 4, starts.get());
            assertEquals(1, readyEvents.get());
        }
    }

    @Test(timeout = 15000)
    public void refreshResetsExhaustedRetryBudgetAndUnconfirmedExitThrows() throws Exception {
        Path runtimeDir = tmp.newFolder("runtime-retry").toPath();
        Path netRoot = tmp.newFolder("network-retry").toPath();
        try (FakeRelayServer relay = new FakeRelayServer(TOKEN, true)) {
            FakeRouteMonitor routes = new FakeRouteMonitor("cell", null);
            AtomicInteger spawnCount = new AtomicInteger();
            AtomicBoolean failSpawns = new AtomicBoolean(true);
            AtomicBoolean refuseReap = new AtomicBoolean(false);
            AtomicInteger transportCloses = new AtomicInteger();

            UmlPasstNetwork.PasstLauncher launcher = (argv, pidFile) -> {
                int attempt = spawnCount.incrementAndGet();
                if (failSpawns.get()) {
                    throw new IOException("transient spawn failure " + attempt);
                }
                return createFakeRelayLauncher(relay, new AtomicInteger(), false, refuseReap::get)
                        .spawn(argv, pidFile);
            };
            UmlPasstNetwork network = new UmlPasstNetwork(
                    runtimeDir, netRoot, "inst-retry", TOKEN,
                    () -> "/fake/libuml_passt.so",
                    10, transportCloses::incrementAndGet, launcher, routes);
            try {
                network.restoreBeforePublish();
                network.start();
                long deadline = System.currentTimeMillis() + 5_000L;
                while (spawnCount.get() < 3 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(30L);
                }
                assertEquals(3, spawnCount.get());

                // Exhausted retries should recover when refresh() is called after issue resolves.
                failSpawns.set(false);
                network.refresh();
                awaitStatus(network, UmlPasstNetwork.Status.NO_IPV4_DNS, 5_000L);
                assertTrue(spawnCount.get() >= 4);

                var local = rule("retry-local", Protocol.TCP, freePort(), 9001, false);
                network.addRule(local);
                var lan = rule("retry-lan", Protocol.TCP, freePort(), 9002, true);
                network.addRule(lan);
                assertEquals("guest:9002", echoRoundTrip(lan.hostPort(), "before-stop"));
                refuseReap.set(true);
                IllegalStateException unconfirmed = assertThrows(
                        IllegalStateException.class, network::closeAfterGuestExit);
                assertTrue(unconfirmed.getMessage().contains("unconfirmed"));
                // A stuck helper keeps its transport reservation, never a user listener.
                assertEquals(0, transportCloses.get());
                for (var rule : List.of(local, lan)) {
                    assertThrows(IOException.class, () -> new Socket("127.0.0.1", rule.hostPort()).close());
                }
                assertTrue(routes.lan.unregistered.await(1, TimeUnit.SECONDS));
                assertFalse(ServerLeaseRegistry.getInstance().hasNetworkServingLease());
            } finally {
                refuseReap.set(false);
                network.closeAfterGuestExit();
            }
            assertEquals(1, transportCloses.get());
        }
    }

    @Test(timeout = 15000)
    public void refreshProbesRouteSnapshotWhenRouteMonitorObserveFailedOnStartup() throws Exception {
        Path runtimeDir = tmp.getRoot().toPath().resolve("runtime-refresh-route");
        Path netRoot = tmp.getRoot().toPath().resolve("network-refresh-route");
        Files.createDirectories(runtimeDir);
        Files.createDirectories(netRoot);
        try (FakeRelayServer relay = new FakeRelayServer(TOKEN, true)) {
            AtomicReference<UmlPasstNetwork.HostRoute> snapshotRoute =
                    new AtomicReference<>(new UmlPasstNetwork.HostRoute(null, null));
            UmlPasstNetwork.RouteMonitor failingObserverMonitor = new UmlPasstNetwork.RouteMonitor() {
                @Override public UmlPasstNetwork.HostRoute snapshot() {
                    return snapshotRoute.get();
                }

                @Override public AutoCloseable observe(Runnable onChange) {
                    throw new SecurityException("connectivity callback restricted");
                }
            };
            UmlPasstNetwork network = new UmlPasstNetwork(
                    runtimeDir, netRoot, "inst-refresh-route", TOKEN,
                    () -> "/fake/libuml_passt.so",
                    10, () -> {},
                    createFakeRelayLauncher(relay, new AtomicInteger(), false, () -> false),
                    failingObserverMonitor);
            try {
                network.restoreBeforePublish();
                network.start();
                awaitStatus(network, UmlPasstNetwork.Status.OFFLINE, 5_000L);

                snapshotRoute.set(new UmlPasstNetwork.HostRoute("wlan0", "8.8.8.8"));
                network.refresh();
                awaitStatus(network, UmlPasstNetwork.Status.READY, 5_000L);
            } finally {
                network.closeAfterGuestExit();
            }
        }
    }

    @Test(timeout = 20000)
    public void privateServiceRejectsSavedAndLiveLanAndRevokesOnRouteChange() throws Exception {
        var routes = new FakeRouteMonitor("first", null);
        var registry = new LoopbackEndpointRegistry();
        var directory = tmp.newFolder("network-private").toPath();
        var store = new FilePortForwardingStore(directory);
        var lan = rule("shared", Protocol.TCP, freePort(), 8080, true);
        var other = rule("other", Protocol.TCP, freePort(), 8001, true);
        var local = rule("mine", Protocol.TCP, freePort(), 8080, false);
        store.saveRules("private", List.of(lan, local));
        try (FakeRelayServer relay = new FakeRelayServer(TOKEN, true)) {
            var network = new UmlPasstNetwork(tmp.newFolder("runtime-private").toPath(),
                    directory, "private", "boot-one", TOKEN, () -> "/fake/libuml_passt.so", 10, () -> {},
                    createFakeRelayLauncher(relay, new AtomicInteger(), false, () -> false), routes, registry);
            try {
                network.restoreBeforePublish();
                network.start();
                assertTrue(network.awaitReady(5000));
                assertThrows(IOException.class, () -> network.reserveService(18080));
                assertThrows(IOException.class, () -> network.reserveService(8080));
                assertEquals(List.of(lan, local), store.loadRules("private"));
                store.saveRules("private", List.of(local));
                network.addRule(lan);
                assertThrows(IOException.class, () -> network.reserveService(8080));
                assertTrue(network.isApplied(lan));
                network.removeRule(lan);
                // Race the same two operations, without assuming which will acquire the lock first.
                var start = new CountDownLatch(1);
                var shared = new java.util.concurrent.FutureTask<>(() -> {
                    start.await();
                    try {
                        network.addRule(lan);
                        return true;
                    } catch (IOException denied) {
                        return false;
                    }
                });
                new Thread(shared).start();
                start.countDown();
                UmlPasstNetwork.PrivateService winner = null;
                try { winner = network.reserveService(8080); } catch (IOException denied) { /* LAN won */ }
                assertEquals(winner == null, shared.get(3, TimeUnit.SECONDS));
                if (winner != null) winner.close();
                else network.removeRule(lan);
                try (var service = network.reserveService(8080)) {
                    assertThrows(IOException.class, () -> network.addRule(lan));
                    network.addRule(other);
                    var changed = PortForwardingRule.builder(other).guestPort(8080).build();
                    assertThrows(IOException.class, () -> network.replaceRule(other, changed));
                    assertTrue(network.isApplied(other));
                    var forward = service.open(() -> true);
                    int port = forward.hostPort();
                    assertTrue(forward.isActive());
                    var lease = registry.ownerOf("127.0.0.1", port);
                    assertEquals("private", lease.instanceId());
                    assertEquals("boot-one", lease.generation());
                    assertEquals("guest:8080", echoRoundTrip(port, "hello"));
                    assertEquals(List.of(local), store.loadRules("private"));
                    routes.current.set(new UmlPasstNetwork.HostRoute("second", null));
                    routes.callback.run();
                    assertFalse(forward.isActive());
                    assertTrue(lease.isReleased());
                    assertThrows(IOException.class, () -> new Socket("127.0.0.1", port).close());
                    assertTrue(network.awaitReady(5000));
                    assertThrows(IOException.class, () -> network.addRule(lan));
                    try (var fresh = service.open(() -> true)) {
                        forward.close();
                        assertTrue(fresh.isActive());
                    }
                    assertTrue(network.isApplied(local));
                }
                network.addRule(lan);
                assertTrue(network.isApplied(lan));
            } finally {
                network.closeAfterGuestExit();
                assertEquals(0, registry.activeEndpointCount());
            }
        }
    }

    @Test(timeout = 15000)
    public void pendingPreviewCannotBeBypassedWithManualLoopbackOrHotRetarget() throws Exception {
        var directory = tmp.newFolder("preview-rules").toPath();
        var store = new FilePortForwardingStore(directory);
        var manual = rule("manual", Protocol.TCP, freePort(), WebLabGuest.PORT, false);
        store.saveRules("preview", List.of(manual));
        var registry = new LoopbackEndpointRegistry();
        try (FakeRelayServer relay = new FakeRelayServer(TOKEN, true)) {
            var network = new UmlPasstNetwork(tmp.newFolder("preview-runtime").toPath(),
                    directory, "preview", "boot", TOKEN, () -> "/fake/libuml_passt.so", 10, () -> {},
                    createFakeRelayLauncher(relay, new AtomicInteger(), false, () -> false),
                    new FakeRouteMonitor("test-link", null), registry);
            try {
                network.restoreBeforePublish();
                network.start();
                assertTrue(network.awaitReady(5000));
                assertThrows(IOException.class, () -> network.reserveService(8001));
                assertThrows(IOException.class, () -> network.reserveService(WebLabGuest.PORT));
                assertTrue(network.isApplied(manual));
                network.pauseRule(manual);
                var unrelated = rule("other", Protocol.TCP, freePort(), 8001, false);
                network.addRule(unrelated);
                int baseline = registry.activeEndpointCount();
                var service = network.reserveService(WebLabGuest.PORT);
                assertEquals(baseline, registry.activeEndpointCount());
                assertThrows(IOException.class, () -> network.addRule(manual));
                var retarget = PortForwardingRule.builder(unrelated).guestPort(WebLabGuest.PORT).build();
                assertThrows(IOException.class, () -> network.replaceRule(unrelated, retarget));
                assertTrue(network.isApplied(unrelated));
                assertEquals("guest:8001", echoRoundTrip(unrelated.hostPort(), "other"));
                var temporary = service.open(() -> true);
                assertEquals(baseline + 1, registry.activeEndpointCount());
                assertEquals("guest:8000", echoRoundTrip(temporary.hostPort(), "page"));
                service.endWeb(732);
                assertFalse(temporary.isActive());
                assertEquals(baseline, registry.activeEndpointCount());
                assertThrows(IOException.class, () -> network.addRule(manual));
                network.verifyWebExit(pid -> assertEquals(732, pid));
                assertFalse(network.isApplied(manual));
                assertEquals(InactiveReason.PAUSED, network.inactiveReason(manual));
                assertEquals(List.of(manual), store.loadRules("preview"));
                network.addRule(manual);
                assertEquals("guest:8000", echoRoundTrip(manual.hostPort(), "restored"));
            } finally {
                network.closeAfterGuestExit();
                assertEquals(0, registry.activeEndpointCount());
            }
        }
    }

    @Test(timeout = 15000)
    public void stalledF1WithdrawalAndGuestExitReleaseEveryPrivateSocket() throws Exception {
        var registry = new LoopbackEndpointRegistry();
        var permission = new AtomicBoolean(true);
        try (FakeRelayServer relay = new FakeRelayServer(TOKEN, true)) {
            var network = new UmlPasstNetwork(tmp.newFolder("runtime-expiry").toPath(),
                    tmp.newFolder("network-expiry").toPath(), "expiry", "boot", TOKEN,
                    () -> "/fake/libuml_passt.so", 10, () -> {},
                    createFakeRelayLauncher(relay, new AtomicInteger(), false, () -> false),
                    new FakeRouteMonitor("test-link", null), registry);
            network.restoreBeforePublish();
            network.start();
            try {
                assertTrue(network.awaitReady(5000));
                var service = network.reserveService(8000);
                relay.stallF1 = true;
                var stalled = service.open(permission::get);
                try (var child = new Socket("127.0.0.1", stalled.hostPort())) {
                    child.setSoTimeout(4000);
                    assertEquals(-1, child.getInputStream().read());
                }
                assertFalse(stalled.isActive());
                relay.stallF1 = false;
                var live = service.open(permission::get);
                assertEquals("guest:8000", echoRoundTrip(live.hostPort(), "ok"));
                permission.set(false);
                assertFalse(live.isActive());
                assertThrows(IOException.class, () -> new Socket("127.0.0.1", live.hostPort()).close());
                assertThrows(IOException.class, () -> service.open(permission::get));
                var finalPage = service.open(() -> true);
                service.endWeb(731);
                assertFalse(finalPage.isActive());
                var lan = rule("attempt", Protocol.TCP, freePort(), 8000, true);
                assertThrows(IOException.class, () -> network.addRule(lan));
                assertThrows(IOException.class, () -> service.open(() -> true));
                assertThrows(IOException.class, () -> network.verifyWebExit(pid -> { throw new IOException(); }));
                assertThrows(IOException.class, () -> network.addRule(lan));
                network.verifyWebExit(pid -> assertEquals(731, pid));
                network.addRule(lan);
                assertTrue(network.isApplied(lan));
                network.removeRule(lan);
                var replacement = network.reserveService(8000).open(() -> true);
                service.close();
                assertTrue(replacement.isActive());
                network.closeAfterGuestExit();
                assertFalse(replacement.isActive());
                assertThrows(IOException.class, () -> new Socket("127.0.0.1", replacement.hostPort()).close());
            } finally {
                network.closeAfterGuestExit();
                assertEquals(0, registry.activeEndpointCount());
            }
        }
    }

    private static UmlPasstNetwork.PasstLauncher createFakeRelayLauncher(
            FakeRelayServer relay,
            AtomicInteger spawnCount,
            boolean neverWritePid,
            java.util.function.BooleanSupplier refuseReap) {
        return (argv, pidFile) -> {
            int pid = 7000 + spawnCount.incrementAndGet();
            int relayPort = extractRelayPort(argv);
            relay.acceptForPort(relayPort);
            if (!neverWritePid) {
                Files.write(pidFile, (pid + "\n").getBytes(StandardCharsets.US_ASCII));
            }
            CountDownLatch stopped = new CountDownLatch(1);
            return new UmlPasstNetwork.PasstProcess() {
                @Override public int pid() { return pid; }
                @Override public void pump(int guestFd) {
                    try {
                        stopped.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                @Override public void stopPump() { stopped.countDown(); }
                @Override public boolean reap(boolean force) { return !refuseReap.getAsBoolean(); }
                @Override public void close() { stopped.countDown(); }
            };
        };
    }

    private static int extractRelayPort(String[] argv) {
        for (int i = 0; i < argv.length - 1; i++) {
            if ("-t".equals(argv[i])) {
                String spec = argv[i + 1];
                int slash = spec.indexOf('/');
                int colon = spec.indexOf(':');
                return Integer.parseInt(spec.substring(slash + 1, colon));
            }
        }
        throw new AssertionError("missing -t option");
    }

    private static void awaitStatus(UmlPasstNetwork network, UmlPasstNetwork.Status expected, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (network.status() == expected) return;
            Thread.sleep(25L);
        }
        assertEquals(expected, network.status());
    }

    private static String echoRoundTrip(int port, String body) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
            socket.setSoTimeout(3_000);
            socket.getOutputStream().write((body + "\n").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            return reader.readLine();
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    private static PortForwardingRule rule(String id, Protocol protocol, int host, int guest, boolean lan) {
        return PortForwardingRule.builder()
                .id(id).protocol(protocol).hostPort(host).guestPort(guest)
                .bindAddress(lan ? "0.0.0.0" : "127.0.0.1").allowLanExposure(lan).build();
    }

    private static final class FakeRouteMonitor implements UmlPasstNetwork.RouteMonitor {
        private final AtomicReference<UmlPasstNetwork.HostRoute> current;
        private final TestLanMonitor lan;
        private Runnable callback;

        FakeRouteMonitor(Object key, String dns) {
            this.current = new AtomicReference<>(new UmlPasstNetwork.HostRoute(key, dns));
            this.lan = new TestLanMonitor(key, "127.0.0.1");
        }
        @Override public LanForwardingScope.Monitor lanMonitor() { return lan; }

        void update(Object key, String dns,
                java.util.function.Consumer<UmlPasstNetwork.Status> statusProbe,
                UmlPasstNetwork network) {
            statusProbe.accept(network.status());
            current.set(new UmlPasstNetwork.HostRoute(key, dns));
            lan.switchLink(key);
            if (callback != null) callback.run();
        }

        @Override public UmlPasstNetwork.HostRoute snapshot() { return current.get(); }
        @Override public AutoCloseable observe(Runnable onChange) {
            callback = onChange;
            return () -> callback = null;
        }
    }

    @Test(timeout = 6000)
    public void closingFakeRelayRetiresAuthenticatedClientsAndRejectsLateListeners() throws Exception {
        int port = freePort();
        try (FakeRelayServer relay = new FakeRelayServer(TOKEN, true)) {
            relay.acceptForPort(port);
            try (Socket client = new Socket("127.0.0.1", port)) {
                client.setSoTimeout(1000);
                var in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
                client.getOutputStream().write(("H1 " + "a".repeat(64) + "\n").getBytes(StandardCharsets.US_ASCII));
                assertTrue(in.readLine().startsWith("G1 "));
                relay.close();
                // The authenticated worker used to wait up to three more seconds for F1.
                assertEquals(-1, in.read());
                assertThrows(IOException.class, () -> new Socket("127.0.0.1", port).close());
                assertThrows(IOException.class, () -> relay.acceptForPort(freePort()));
            }
        }
    }

    /** Test-only local TCP server mimicking passt -t + forward-connection.sh on a single relay port. */
    private static final class FakeRelayServer implements AutoCloseable {
        private final String token;
        private final boolean acceptLoop;
        private final List<ServerSocket> sockets = new ArrayList<>();
        private final List<Socket> clients = new ArrayList<>();
        private final List<Thread> workers = new ArrayList<>();
        private volatile boolean stallF1;
        private volatile boolean closed;

        FakeRelayServer(String token, boolean acceptLoop) {
            this.token = token;
            this.acceptLoop = acceptLoop;
        }

        synchronized void acceptForPort(int relayPort) throws IOException {
            if (closed) throw new IOException("fake relay already closed");
            ServerSocket server = new ServerSocket();
            try {
                server.setReuseAddress(true);
                server.bind(new InetSocketAddress("127.0.0.1", relayPort));
            } catch (IOException failure) {
                server.close();
                throw failure;
            }
            sockets.add(server);
            Thread t = new Thread(() -> {
                while (!closed && !server.isClosed() && acceptLoop) {
                    try {
                        Socket client = server.accept();
                        handleClient(client);
                    } catch (IOException ignored) {
                        break;
                    }
                }
            }, "fake-relay-" + relayPort);
            t.setDaemon(true);
            workers.add(t);
            t.start();
        }

        private synchronized void handleClient(Socket client) throws IOException {
            // A blocked accept can complete during close. Register it before teardown
            // or discard it here, never answer a fresh health probe after shutdown.
            if (closed) {
                client.close();
                return;
            }
            clients.add(client);
            Thread handler = new Thread(() -> {
                try (Socket s = client) {
                    s.setSoTimeout(3_000);
                    BufferedReader reader = new BufferedReader(
                            new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
                    OutputStream out = s.getOutputStream();
                    String h1 = reader.readLine();
                    if (h1 == null || !h1.startsWith("H1 ")) return;
                    String challenge = h1.substring(3).trim();
                    String nonce = "a".repeat(64);
                    String proof = StorageContract.sha256Hex(
                            ("G1:" + challenge + ":" + token).getBytes(StandardCharsets.US_ASCII));
                    out.write(("G1 " + proof + " " + nonce + "\n").getBytes(StandardCharsets.US_ASCII));
                    out.flush();

                    String f1 = reader.readLine();
                    if (f1 == null) return;
                    String[] parts = f1.split(" ");
                    if (parts.length != 3 || (!"F1".equals(parts[0]) && !"U1".equals(parts[0]))) return;
                    int guestPort = Integer.parseInt(parts[1]);
                    String expectedProof = StorageContract.sha256Hex(
                            (parts[0] + ":" + nonce + ":" + guestPort + ":" + token)
                                    .getBytes(StandardCharsets.US_ASCII));
                    if (!expectedProof.equals(parts[2])) return;
                    if (stallF1) {
                        reader.readLine();
                        return;
                    }
                    out.write("OK\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();

                    if ("U1".equals(parts[0])) {
                        java.io.DataInputStream din = new java.io.DataInputStream(s.getInputStream());
                        java.io.DataOutputStream dout = new java.io.DataOutputStream(out);
                        while (true) {
                            int len;
                            try {
                                len = din.readUnsignedShort();
                            } catch (java.io.EOFException eof) {
                                break;
                            }
                            byte[] data = new byte[len];
                            din.readFully(data);
                            byte[] reply = ("udp-guest:" + guestPort + ":"
                                    + new String(data, StandardCharsets.US_ASCII))
                                    .getBytes(StandardCharsets.US_ASCII);
                            dout.writeShort(reply.length);
                            dout.write(reply);
                            dout.flush();
                        }
                        return;
                    }

                    String payload = reader.readLine();
                    if (payload != null) {
                        out.write(("guest:" + guestPort + "\n").getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                    }
                } catch (IOException ignored) {
                } finally {
                    synchronized (FakeRelayServer.this) {
                        clients.remove(client);
                    }
                }
            }, "fake-relay-client");
            handler.setDaemon(true);
            workers.add(handler);
            handler.start();
        }

        @Override public void close() {
            List<Thread> stopping;
            synchronized (this) {
                closed = true;
                for (ServerSocket s : sockets) {
                    try { s.close(); } catch (IOException ignored) {}
                }
                for (Socket client : clients) {
                    try { client.close(); } catch (IOException ignored) {}
                }
                stopping = List.copyOf(workers);
            }
            // Joining under the monitor would block the handlers' finally clauses.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            for (Thread worker : stopping) {
                try {
                    TimeUnit.NANOSECONDS.timedJoin(worker, deadline - System.nanoTime());
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("interrupted while closing fake relay", interrupted);
                }
                assertFalse("fake relay still running: " + worker.getName(), worker.isAlive());
            }
        }
    }

    @Test
    public void userStatusHintDisclosesProtocolSupportAndOfflineCauses() {
        String ready = UmlPasstNetwork.userStatusHint(UmlPasstNetwork.Status.READY);
        assertTrue(ready.contains("ICMP") && ready.contains("TCP/UDP/DNS"));
        assertTrue(UmlPasstNetwork.userStatusHint(UmlPasstNetwork.Status.NO_IPV4_DNS).contains("IPv4 DNS"));
        assertTrue(UmlPasstNetwork.userStatusHint(UmlPasstNetwork.Status.OFFLINE).contains("离线"));
    }
}
