package io.github.nyzeep.orchestella;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.Assert.*;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

/**
 * Pure-JVM unit & loopback integration tests for LAN SSH policy, guest launch args,
 * connection tracking, per-client disconnect, forwarding config, concurrency limits,
 * idle timeout reaping, and network suspend/rebind recovery.
 */
public class LanSshRelayAndPolicyTest {
    private static final String MARKER = "01234567" + "89abcdef" + "01234567" + "89abcdef";
    private static final String BANNER = "SSH-2.0-OpenSSH_10.0p1 Debian-1 orch-" + MARKER + "\r\n";

    private static Inet4Address ip(String literal) throws Exception {
        return (Inet4Address) InetAddress.getByName(literal);
    }

    private static LanSshRelay.EndpointOps loopbackEndpointOps() {
        return new LanSshRelay.EndpointOps() {
            @Override
            public ServerSocket bind(LanSshPolicy.Subnet subnet, int port, int backlog)
                    throws IOException {
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), backlog);
                return ss;
            }

            @Override
            public boolean permits(LanSshPolicy.Subnet subnet, Socket client) {
                return subnet != null && client.getInetAddress().isLoopbackAddress();
            }
        };
    }

    @Test
    public void accessPolicyValidatesForwardingLimitsAndSubnets() throws Exception {
        String key = LanSshTest.publicKey();

        LanSshPolicy.Access defaults = new LanSshPolicy.Access("devuser", 2222, key);
        assertFalse(defaults.allowTcpForwarding);
        assertTrue(defaults.permitOpenTargets.isEmpty());
        assertEquals(LanSshPolicy.DEFAULT_MAX_CLIENTS, defaults.maxClients);
        assertEquals(LanSshPolicy.DEFAULT_IDLE_TIMEOUT_MS, defaults.idleTimeoutMs);
        assertFalse(defaults.autoResumeOnRestart);

        LanSshPolicy.Access configured = new LanSshPolicy.Access(
                "devuser",
                2222,
                key,
                true,
                Arrays.asList("127.0.0.1:8080", "127.0.0.1:3000", "127.0.0.1:8080"),
                12,
                120_000L,
                true,
                Collections.singletonList("192.168.77.0/24"));
        assertTrue(configured.allowTcpForwarding);
        assertEquals(Arrays.asList("127.0.0.1:8080", "127.0.0.1:3000"), configured.permitOpenTargets);
        assertEquals(12, configured.maxClients);
        assertEquals(120_000L, configured.idleTimeoutMs);
        assertTrue(configured.autoResumeOnRestart);

        LanSshPolicy.Subnet subnet = new LanSshPolicy.Subnet(ip("192.168.77.10"), 24);
        assertTrue(configured.permitsPeer(subnet, ip("192.168.77.50")));
        assertFalse(configured.permitsPeer(subnet, ip("192.168.78.50")));

        // Forwarding enabled without explicit targets must fail closed
        assertThrows(IllegalArgumentException.class, () -> new LanSshPolicy.Access(
                "devuser", 2222, key, true, Collections.emptyList(), 8, 600_000L, false, null));

        // Wildcard / 0.0.0.0 / reserved / invalid targets must be rejected
        for (String badTarget : new String[] {
                "any", "*:8080", "0.0.0.0:8080", "192.168.1.1:80", "127.0.0.1:0",
                "127.0.0.1:3632", "127.0.0.1:3633", "127.0.0.1:65536", "localhost:8080"
        }) {
            assertThrows("rejected target: " + badTarget, IllegalArgumentException.class,
                    () -> new LanSshPolicy.Access("devuser", 2222, key, true,
                            Collections.singletonList(badTarget), 8, 600_000L, false, null));
        }

        // >16 PermitOpen targets rejected
        List<String> seventeen = new ArrayList<>();
        for (int i = 0; i < 17; i++) seventeen.add("127.0.0.1:" + (8000 + i));
        assertThrows(IllegalArgumentException.class, () -> new LanSshPolicy.Access(
                "devuser", 2222, key, true, seventeen, 8, 600_000L, false, null));

        // maxClients and idleTimeoutMs bounds enforced
        assertThrows(IllegalArgumentException.class, () -> new LanSshPolicy.Access(
                "devuser", 2222, key, false, null, 0, 600_000L, false, null));
        assertThrows(IllegalArgumentException.class, () -> new LanSshPolicy.Access(
                "devuser", 2222, key, false, null, 17, 600_000L, false, null));
        assertThrows(IllegalArgumentException.class, () -> new LanSshPolicy.Access(
                "devuser", 2222, key, false, null, 8, 59_999L, false, null));
        assertThrows(IllegalArgumentException.class, () -> new LanSshPolicy.Access(
                "devuser", 2222, key, false, null, 8, 3_600_001L, false, null));

        // Non-RFC1918 or overly broad CIDR allowlist rejected
        assertThrows(IllegalArgumentException.class, () -> new LanSshPolicy.Access(
                "devuser", 2222, key, false, null, 8, 600_000L, false,
                Collections.singletonList("8.8.8.0/24")));
        assertThrows(IllegalArgumentException.class, () -> new LanSshPolicy.Access(
                "devuser", 2222, key, false, null, 8, 600_000L, false,
                Collections.singletonList("192.168.0.0/8")));
    }

    @Test
    public void guestBuildLaunchArgsMatchesBackwardCompatAndForwardingModes() {
        String key = LanSshTest.publicKey();
        LanSshPolicy.Access noFwd = new LanSshPolicy.Access("devuser", 2222, key);
        String args5 = LanSshGuest.buildLaunchArgs(noFwd, "127.0.0.1", 25000, MARKER);
        assertEquals(7, args5.split(" ").length);
        assertFalse(args5.contains("yes"));

        LanSshPolicy.Access withFwd = new LanSshPolicy.Access(
                "devuser", 2222, key, true,
                Arrays.asList("127.0.0.1:8080", "127.0.0.1:3000"),
                8, 600_000L, false, null);
        String args7 = LanSshGuest.buildLaunchArgs(withFwd, "127.0.0.1", 25000, MARKER);
        assertTrue(args7.endsWith(" yes 127.0.0.1:8080,127.0.0.1:3000"));

        // Non-default idle timeouts emit validated seconds (6-arg without fwd, 8-arg with fwd).
        LanSshPolicy.Access shortIdleNoFwd = new LanSshPolicy.Access(
                "devuser", 2222, key, false, null, 8, 60_000L, false, null);
        String args6 = LanSshGuest.buildLaunchArgs(shortIdleNoFwd, "127.0.0.1", 25000, MARKER);
        assertEquals(8, args6.split(" ").length);
        assertTrue(args6.endsWith(" " + MARKER + " 60"));

        LanSshPolicy.Access longIdleWithFwd = new LanSshPolicy.Access(
                "devuser", 2222, key, true,
                Arrays.asList("127.0.0.1:8080"),
                8, 1_800_000L, false, null);
        String args8 = LanSshGuest.buildLaunchArgs(longIdleWithFwd, "127.0.0.1", 25000, MARKER);
        assertEquals(10, args8.split(" ").length);
        assertTrue(args8.endsWith(" yes 127.0.0.1:8080 1800"));
    }

    @Test
    public void scriptSupportsForwardingBranchWhileKeepingDefaultDisableForwarding() throws Exception {
        Path asset = Path.of("src/main/assets/lan-ssh-session.sh");
        if (!Files.exists(asset)) asset = Path.of("app").resolve(asset);
        String source = new String(Files.readAllBytes(asset), US_ASCII).replace("\r\n", "\n");
        assertTrue(source.contains("\nDisableForwarding yes\n"));
        assertTrue(source.contains("AllowTcpForwarding local"));
        assertTrue(source.contains("PermitOpen 127.0.0.1:"));
        assertTrue(source.contains("MaxStartups 16:30:32"));
        assertTrue(source.contains("MaxSessions 16"));
        assertTrue(source.contains("ChannelTimeout *=%s"));
        assertTrue(source.contains("UnusedConnectionTimeout %s"));
        assertTrue(source.contains("ClientAliveInterval 0"));
        assertFalse(source.contains("PermitOpen any"));
        assertFalse(source.contains("0.0.0.0"));
    }

    @Test
    public void relayTracksBytesDisconnectsIndividualClientAndEnforcesMaxClients() throws Exception {
        LanSshPolicy.Subnet subnet = new LanSshPolicy.Subnet(ip("192.168.77.142"), 24);
        AtomicBoolean alive = new AtomicBoolean(true);
        AtomicBoolean failed = new AtomicBoolean(false);
        CopyOnWriteArrayList<Socket> guestAccepted = new CopyOnWriteArrayList<>();

        try (ServerSocket mockGuest = new ServerSocket(0, 16, ip("127.0.0.1"))) {
            Thread guestServer = new Thread(() -> {
                while (!mockGuest.isClosed()) {
                    try {
                        Socket peer = mockGuest.accept();
                        guestAccepted.add(peer);
                        Thread t = new Thread(() -> {
                            try {
                                peer.getOutputStream().write(BANNER.getBytes(US_ASCII));
                                peer.getOutputStream().flush();
                                byte[] buf = new byte[1024];
                                InputStream in = peer.getInputStream();
                                int n;
                                while ((n = in.read(buf)) != -1) {
                                    peer.getOutputStream().write(buf, 0, n);
                                    peer.getOutputStream().flush();
                                }
                            } catch (IOException ignored) {
                            }
                        });
                        t.setDaemon(true);
                        t.start();
                    } catch (IOException ignored) {
                        break;
                    }
                }
            }, "mock-guest-sshd");
            guestServer.setDaemon(true);
            guestServer.start();

            AtomicInteger countEvents = new AtomicInteger();
            try (LanSshRelay relay = new LanSshRelay(
                    subnet,
                    0,
                    mockGuest.getLocalPort(),
                    MARKER,
                    2,
                    5_000L,
                    peer -> true,
                    loopbackEndpointOps(),
                    () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime()),
                    alive::get,
                    () -> failed.set(true),
                    c -> countEvents.incrementAndGet())) {
                relay.start();
                int port = relay.localPort();

                try (Socket c1 = new Socket("127.0.0.1", port);
                     Socket c2 = new Socket("127.0.0.1", port)) {
                    byte[] b1 = new byte[BANNER.length()];
                    byte[] b2 = new byte[BANNER.length()];
                    readFully(c1.getInputStream(), b1);
                    readFully(c2.getInputStream(), b2);
                    assertEquals(BANNER, new String(b1, US_ASCII));
                    assertEquals(BANNER, new String(b2, US_ASCII));

                    // Send payload on c1 and verify byte counters update
                    byte[] payload = "hello-ssh-relay".getBytes(US_ASCII);
                    c1.getOutputStream().write(payload);
                    c1.getOutputStream().flush();
                    byte[] echoed = new byte[payload.length];
                    readFully(c1.getInputStream(), echoed);
                    assertArrayEquals(payload, echoed);

                    // Wait briefly for counter update visibility
                    Thread.sleep(50);
                    List<LanSshRelay.ClientConnection> conns = relay.listConnections();
                    assertEquals(2, conns.size());
                    LanSshRelay.ClientConnection first = conns.stream()
                            .filter(c -> c.bytesToGuest >= payload.length)
                            .findFirst()
                            .orElseThrow(AssertionError::new);
                    assertTrue(first.bytesFromGuest >= payload.length);

                    // Third client exceeds maxClients=2 and is immediately rejected
                    try (Socket c3 = new Socket("127.0.0.1", port)) {
                        c3.setSoTimeout(1000);
                        int r = c3.getInputStream().read();
                        assertEquals(-1, r);
                    }
                    long deadline = System.currentTimeMillis() + 1000;
                    while (relay.rejectedCount() < 1 && System.currentTimeMillis() < deadline) {
                        Thread.sleep(20);
                    }
                    assertTrue(relay.rejectedCount() >= 1);

                    // Disconnect only the first client; c2 stays completely functional!
                    assertTrue(relay.disconnectClient(first.id));
                    assertFalse(relay.disconnectClient("nonexistent"));
                    c1.setSoTimeout(1000);
                    assertEquals(-1, c1.getInputStream().read());

                    byte[] msg2 = "still-alive".getBytes(US_ASCII);
                    c2.getOutputStream().write(msg2);
                    c2.getOutputStream().flush();
                    byte[] echo2 = new byte[msg2.length];
                    readFully(c2.getInputStream(), echo2);
                    assertArrayEquals(msg2, echo2);
                    assertEquals(1, relay.listConnections().size());
                }
            }
            assertFalse(failed.get());
        } finally {
            for (Socket s : guestAccepted) {
                try { s.close(); } catch (IOException ignored) { }
            }
        }
    }

    @Test
    public void relayReapsIdleConnectionsAndSupportsSuspendRebind() throws Exception {
        LanSshPolicy.Subnet subnet1 = new LanSshPolicy.Subnet(ip("192.168.77.142"), 24);
        LanSshPolicy.Subnet subnet2 = new LanSshPolicy.Subnet(ip("10.0.0.42"), 24);
        AtomicBoolean alive = new AtomicBoolean(true);
        AtomicBoolean failed = new AtomicBoolean(false);
        CopyOnWriteArrayList<Socket> guestAccepted = new CopyOnWriteArrayList<>();

        try (ServerSocket mockGuest = new ServerSocket(0, 8, ip("127.0.0.1"))) {
            Thread guestServer = new Thread(() -> {
                while (!mockGuest.isClosed()) {
                    try {
                        Socket peer = mockGuest.accept();
                        guestAccepted.add(peer);
                        Thread t = new Thread(() -> {
                            try {
                                peer.getOutputStream().write(BANNER.getBytes(US_ASCII));
                                peer.getOutputStream().flush();
                                while (peer.getInputStream().read() != -1) {
                                    // drain
                                }
                            } catch (IOException ignored) {
                            }
                        });
                        t.setDaemon(true);
                        t.start();
                    } catch (IOException ignored) {
                        break;
                    }
                }
            }, "mock-guest-idle");
            guestServer.setDaemon(true);
            guestServer.start();

            try (LanSshRelay relay = new LanSshRelay(
                    subnet1,
                    0,
                    mockGuest.getLocalPort(),
                    MARKER,
                    4,
                    150L,
                    peer -> true,
                    loopbackEndpointOps(),
                    () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime()),
                    alive::get,
                    () -> failed.set(true),
                    null)) {
                relay.start();
                int port1 = relay.localPort();

                // Silent client is reaped after idleTimeoutMs (150ms)
                try (Socket idleClient = new Socket("127.0.0.1", port1)) {
                    byte[] banner = new byte[BANNER.length()];
                    readFully(idleClient.getInputStream(), banner);
                    assertEquals(1, relay.activeClientCount());
                    idleClient.setSoTimeout(2000);
                    assertEquals(-1, idleClient.getInputStream().read());
                }
                long deadline = System.currentTimeMillis() + 1500;
                while (relay.activeClientCount() != 0 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20);
                }
                assertEquals(0, relay.activeClientCount());

                // Suspend listener while a client is connected: disconnects stale client & updates count
                try (Socket activeBeforeSuspend = new Socket("127.0.0.1", port1)) {
                    byte[] banner = new byte[BANNER.length()];
                    readFully(activeBeforeSuspend.getInputStream(), banner);
                    assertEquals(1, relay.activeClientCount());
                    relay.suspendListener();
                    assertTrue(relay.isSuspended());
                    assertFalse(failed.get());
                    assertEquals(0, relay.activeClientCount());
                    activeBeforeSuspend.setSoTimeout(1000);
                    assertEquals(-1, activeBeforeSuspend.getInputStream().read());
                }

                // Rebind on new subnet without killing relay
                relay.rebind(subnet2);
                assertFalse(relay.isSuspended());
                assertEquals(subnet2, relay.currentSubnet());
                int port2 = relay.localPort();
                try (Socket afterRebind = new Socket("127.0.0.1", port2)) {
                    byte[] banner = new byte[BANNER.length()];
                    readFully(afterRebind.getInputStream(), banner);
                    assertEquals(BANNER, new String(banner, US_ASCII));
                    assertEquals(1, relay.activeClientCount());
                    // Switching to another subnet disconnects active clients from old subnet.
                    relay.rebind(subnet1);
                    assertEquals(0, relay.activeClientCount());
                    afterRebind.setSoTimeout(1000);
                    assertEquals(-1, afterRebind.getInputStream().read());
                }
                assertFalse(failed.get());
            }
        } finally {
            for (Socket s : guestAccepted) {
                try { s.close(); } catch (IOException ignored) { }
            }
        }
    }

    @Test
    public void relaySurvivesRapidMaxClientsChurnWithoutKillingListener() throws Exception {
        LanSshPolicy.Subnet subnet = new LanSshPolicy.Subnet(ip("192.168.77.142"), 24);
        AtomicBoolean alive = new AtomicBoolean(true);
        AtomicBoolean failed = new AtomicBoolean(false);
        CopyOnWriteArrayList<Socket> guestAccepted = new CopyOnWriteArrayList<>();

        try (ServerSocket mockGuest = new ServerSocket(0, 32, ip("127.0.0.1"))) {
            Thread guestServer = new Thread(() -> {
                while (!mockGuest.isClosed()) {
                    try {
                        Socket peer = mockGuest.accept();
                        guestAccepted.add(peer);
                        Thread t = new Thread(() -> {
                            try {
                                peer.getOutputStream().write(BANNER.getBytes(US_ASCII));
                                peer.getOutputStream().flush();
                                while (peer.getInputStream().read() != -1) {
                                }
                            } catch (IOException ignored) {
                            } finally {
                                try { peer.close(); } catch (IOException ignored) { }
                            }
                        });
                        t.setDaemon(true);
                        t.start();
                    } catch (IOException ignored) {
                        break;
                    }
                }
            }, "mock-guest-churn");
            guestServer.setDaemon(true);
            guestServer.start();

            try (LanSshRelay relay = new LanSshRelay(
                    subnet,
                    0,
                    mockGuest.getLocalPort(),
                    MARKER,
                    2,
                    5_000L,
                    peer -> true,
                    loopbackEndpointOps(),
                    () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime()),
                    alive::get,
                    () -> failed.set(true),
                    null)) {
                relay.start();
                int port = relay.localPort();
                int bannersReceived = 0;
                for (int i = 0; i < 16; i++) {
                    try (Socket s1 = new Socket("127.0.0.1", port);
                         Socket s2 = new Socket("127.0.0.1", port);
                         Socket s3 = new Socket("127.0.0.1", port)) {
                        for (Socket s : new Socket[] { s1, s2, s3 }) {
                            s.setSoTimeout(2000);
                            try {
                                byte[] b = new byte[BANNER.length()];
                                readFully(s.getInputStream(), b);
                                assertEquals(BANNER, new String(b, US_ASCII));
                                bannersReceived++;
                            } catch (IOException rejectedAtCapacity) {
                                // Expected when maxClients=2 is saturated during rapid overlap.
                            }
                        }
                    }
                }
                assertTrue("must serve connections during churn", bannersReceived > 0);
                long drainDeadline = System.currentTimeMillis() + 2000;
                while (relay.activeClientCount() > 0 && System.currentTimeMillis() < drainDeadline) {
                    Thread.sleep(10);
                }
                // Relay must still be alive and accepting after rapid saturation churn.
                try (Socket probe = new Socket("127.0.0.1", port)) {
                    probe.setSoTimeout(2000);
                    byte[] b = new byte[BANNER.length()];
                    readFully(probe.getInputStream(), b);
                    assertEquals(BANNER, new String(b, US_ASCII));
                }
                assertFalse(failed.get());
            }
        } finally {
            for (Socket s : guestAccepted) {
                try { s.close(); } catch (IOException ignored) { }
            }
        }
    }

    @Test
    public void relayExpiresIdleClientAcrossSimulatedDeepSuspendClockJump() throws Exception {
        LanSshPolicy.Subnet subnet = new LanSshPolicy.Subnet(ip("192.168.77.142"), 24);
        AtomicBoolean alive = new AtomicBoolean(true);
        AtomicBoolean failed = new AtomicBoolean(false);
        AtomicLong bootClockMs = new AtomicLong(10_000L);
        CopyOnWriteArrayList<Socket> guestAccepted = new CopyOnWriteArrayList<>();

        try (ServerSocket mockGuest = new ServerSocket(0, 8, ip("127.0.0.1"))) {
            Thread guestServer = new Thread(() -> {
                while (!mockGuest.isClosed()) {
                    try {
                        Socket peer = mockGuest.accept();
                        guestAccepted.add(peer);
                        Thread t = new Thread(() -> {
                            try {
                                peer.getOutputStream().write(BANNER.getBytes(US_ASCII));
                                peer.getOutputStream().flush();
                                while (peer.getInputStream().read() != -1) {
                                    // hold open until relay reaps the idle client
                                }
                            } catch (IOException ignored) {
                            }
                        });
                        t.setDaemon(true);
                        t.start();
                    } catch (IOException ignored) {
                        break;
                    }
                }
            }, "mock-guest-suspend");
            guestServer.setDaemon(true);
            guestServer.start();

            try (LanSshRelay relay = new LanSshRelay(
                    subnet,
                    0,
                    mockGuest.getLocalPort(),
                    MARKER,
                    4,
                    200L,
                    peer -> true,
                    loopbackEndpointOps(),
                    bootClockMs::get,
                    alive::get,
                    () -> failed.set(true),
                    null)) {
                relay.start();
                try (Socket client = new Socket("127.0.0.1", relay.localPort())) {
                    byte[] banner = new byte[BANNER.length()];
                    readFully(client.getInputStream(), banner);
                    assertEquals(1, relay.activeClientCount());

                    // Simulate deep suspend: elapsedRealtime jumps 10 minutes while wall sleep is minimal.
                    bootClockMs.addAndGet(600_000L);
                    client.setSoTimeout(2000);
                    assertEquals(-1, client.getInputStream().read());
                }
                long deadline = System.currentTimeMillis() + 1500;
                while (relay.activeClientCount() != 0 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20);
                }
                assertEquals(0, relay.activeClientCount());
                assertFalse(failed.get());
            }
        } finally {
            for (Socket s : guestAccepted) {
                try { s.close(); } catch (IOException ignored) { }
            }
        }
    }

    private static void readFully(InputStream in, byte[] dst) throws IOException {
        int off = 0;
        while (off < dst.length) {
            int n = in.read(dst, off, dst.length - off);
            if (n < 0) throw new IOException("unexpected EOF at " + off);
            off += n;
        }
    }
}
