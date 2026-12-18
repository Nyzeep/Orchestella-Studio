package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.audio.StreamConnection;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract;
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import io.github.nyzeep.orchestella.runtime.contract.Protocol;
import io.github.nyzeep.orchestella.runtime.contract.display.RfbDisplayChannel;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlNetworkProfile;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlProcessHandle;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlReadinessTracker;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlRootReservationRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Contract tests for UML host display/audio channel wiring, honest RFB capability truth table,
 * per-instance/per-generation audio socket isolation, and clean teardown (W04·03).
 */
public final class UmlDisplayChannelContractTest {
    private static final String TOKEN = "01234567".repeat(8);
    private static final byte[] RFB_PIXEL_FORMAT = {
        32, 24, 0, 1, 0, (byte) 255, 0, (byte) 255, 0, (byte) 255, 16, 8, 0, 0, 0, 0
    };

    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void onlyIsolatedQaCanInitializeUmlHostDesktopTransport() {
        assertEquals(BuildConfig.IS_ISOLATED_QA_BUILD,
                UmlInstanceLauncher.isUmlDesktopTransportEnabledForBuild());
        if ("release".equals(BuildConfig.BUILD_CHANNEL)) {
            assertFalse(UmlInstanceLauncher.isUmlDesktopTransportEnabledForBuild());
        }
    }

    @Test
    public void audioConsumerSocketNameIsolatesByInstanceAndGeneration() {
        String nameA1 = UmlInstanceLauncher.audioConsumerSocketName("inst-alpha-00112233", "gen-1111aaaa");
        String nameA2 = UmlInstanceLauncher.audioConsumerSocketName("inst-alpha-00112233", "gen-2222bbbb");
        String nameB1 = UmlInstanceLauncher.audioConsumerSocketName("inst-bravo-99887766", "gen-1111aaaa");

        assertTrue(nameA1.startsWith("orchestella-audio-"));
        assertEquals(
                QemuInstanceLauncher.audioConsumerSocketName("inst-alpha-00112233", "gen-1111aaaa"),
                nameA1);
        assertEquals("orchestella-audio-instalpha001-gen1111a", nameA1);
        assertNotEquals("different generations of same instance must not share socket name", nameA1, nameA2);
        assertNotEquals("different instances must not share socket name", nameA1, nameB1);
    }

    @Test(timeout = 10_000)
    public void displayChannelConnectsWithAuthenticatedPreambleAndRfbHandshakeOverLoopback()
            throws Exception {
        AtomicReference<String> observedPreamble = new AtomicReference<>();
        AtomicReference<Throwable> serverFailure = new AtomicReference<>();
        CountDownLatch serverDone = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            int port = server.getLocalPort();
            Thread mockDisplayRelay = new Thread(() -> {
                try (Socket client = server.accept()) {
                    client.setSoTimeout(5_000);
                    DataInputStream in = new DataInputStream(client.getInputStream());
                    DataOutputStream out = new DataOutputStream(client.getOutputStream());

                    String preamble = readAsciiLine(in);
                    observedPreamble.set(preamble);
                    assertEquals("ORCHESTELLA/DISPLAY 1 " + TOKEN + "\n", preamble);

                    out.write("ORCHESTELLA/DISPLAY READY 1\nRFB 003.008\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();

                    byte[] clientVersion = new byte[12];
                    in.readFully(clientVersion);
                    assertEquals("RFB 003.008\n", new String(clientVersion, StandardCharsets.US_ASCII));

                    // Security type None (1)
                    out.write(new byte[] {1, 1});
                    out.flush();
                    assertEquals(1, in.readUnsignedByte());
                    out.writeInt(0); // SecurityResult OK
                    out.flush();
                    assertEquals(1, in.readUnsignedByte()); // ClientInit shared=1

                    // ServerInit 2x2 desktop
                    out.writeShort(2);
                    out.writeShort(2);
                    out.write(RFB_PIXEL_FORMAT);
                    out.writeInt(3);
                    out.write("uml".getBytes(StandardCharsets.US_ASCII));
                    out.flush();

                    // Client SetPixelFormat (20 bytes) + SetEncodings (4 + 4*n bytes)
                    byte[] setPixelFormat = new byte[20];
                    in.readFully(setPixelFormat);
                    assertEquals(2, in.readUnsignedByte());
                    in.readUnsignedByte();
                    int encodingCount = in.readUnsignedShort();
                    for (int i = 0; i < encodingCount; i++) {
                        in.readInt();
                    }

                    // FramebufferUpdateRequest (10 bytes)
                    byte[] fbReq = new byte[10];
                    in.readFully(fbReq);
                    assertEquals(3, fbReq[0]);

                    // Send one 2x2 Raw rectangle (16 bytes)
                    out.writeByte(0); // FramebufferUpdate
                    out.writeByte(0); // padding
                    out.writeShort(1); // 1 rectangle
                    out.writeShort(0);
                    out.writeShort(0);
                    out.writeShort(2);
                    out.writeShort(2);
                    out.writeInt(0); // Raw encoding
                    out.write(new byte[] {
                        0, 0, (byte) 255, 0,
                        0, (byte) 255, 0, 0,
                        (byte) 255, 0, 0, 0,
                        (byte) 255, (byte) 255, (byte) 255, 0
                    });
                    out.flush();
                    serverDone.countDown();
                    // Keep socket open briefly until test closes the session.
                    Thread.sleep(2_000L);
                } catch (Throwable failure) {
                    if (!(failure instanceof InterruptedException)) {
                        serverFailure.compareAndSet(null, failure);
                    }
                } finally {
                    serverDone.countDown();
                }
            }, "mock-uml-display-relay");
            mockDisplayRelay.setDaemon(true);
            mockDisplayRelay.start();

            RfbDisplayChannel.StreamConnector connector = () -> {
                Socket socket = new Socket();
                socket.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
                socket.setTcpNoDelay(true);
                return new RfbDisplayChannel.Streams(socket.getInputStream(), socket.getOutputStream(), socket);
            };
            UmlInstanceLauncher.Session session = newSession("inst-rfb-loopback", "gen-0001", connector, TOKEN, () -> true);
            try {
                assertNotNull(session.displayChannel());
                assertNotNull(session.displayControl());
                assertSame(session.displayChannel(), session.displayControl());

                BlockingQueue<DisplayChannel.FrameData> frames = new LinkedBlockingQueue<>();
                session.displayChannel().registerFrameListener(frames::offer);
                String generationA = "a".repeat(32);
                String generationB = "b".repeat(32);
                session.onDisplayGenerationObserved(generationA);
                assertTrue(session.requiresVerifiedCaptureGeneration());
                assertTrue(session.connectDisplay(true, false, true));

                DisplayChannel.FrameData frame = frames.poll(5, TimeUnit.SECONDS);
                assertNotNull("expected decoded RFB frame: " + session.displayStatus(), frame);
                assertEquals(2, frame.width());
                assertEquals(2, frame.height());
                assertEquals("RFB frames bind to the connection's STATUS-verified generation",
                        generationA, frame.captureGeneration());
                session.onDisplayGenerationObserved(generationB);
                assertEquals("Updating expected generation must not relabel existing RFB frames",
                        generationA, frame.captureGeneration());
                assertEquals(DisplayChannel.ConnectionState.CONNECTED, session.displayChannel().state());
                assertEquals("ORCHESTELLA/DISPLAY 1 " + TOKEN + "\n", observedPreamble.get());
                assertNull("mock display relay failed: " + serverFailure.get(), serverFailure.get());
            } finally {
                session.stopRuntime(500L);
                mockDisplayRelay.interrupt();
            }
        }
    }

    @Test
    public void capabilityMatrixEnforcesHonestRfbTruthTableAndNeverClaimsWayland() throws Exception {
        AtomicBoolean qaSwitch = new AtomicBoolean(false);
        RfbDisplayChannel.StreamConnector unusedConnector = () -> {
            throw new IOException("unused");
        };
        UmlInstanceLauncher.Session session = newSession(
                "inst-truth", "gen-truth", unusedConnector, TOKEN, qaSwitch::get);
        try {
            // qa=false, ready=false -> false
            assertFalse(session.hasReadyDesktopTransport());
            assertFalse(session.capabilityMatrix().supportsRfbDisplay());
            assertFalse(session.capabilityMatrix().supports(FullLinuxContract.Capability.GRAPHICS_WAYLAND));
            assertEquals("无图形通道", session.capabilityMatrix().graphicsBadge());

            // qa=false, ready=true -> false
            session.markDesktopFeatureReady(true);
            assertTrue("ready to offer opt-in before capability is advertised", session.hasReadyDesktopTransport());
            assertFalse(session.capabilityMatrix().supportsRfbDisplay());
            assertEquals("无图形通道", session.capabilityMatrix().graphicsBadge());

            // qa=true, ready=false -> false
            session.markDesktopFeatureReady(false);
            qaSwitch.set(true);
            assertFalse(session.capabilityMatrix().supportsRfbDisplay());
            assertEquals("无图形通道", session.capabilityMatrix().graphicsBadge());

            // qa=true, ready=true -> true (RFB only, never Wayland)
            session.markDesktopFeatureReady(true);
            FullLinuxContract.CapabilityMatrix readyMatrix = session.capabilityMatrix();
            assertTrue(readyMatrix.supportsRfbDisplay());
            assertTrue(readyMatrix.supports(FullLinuxContract.Capability.GRAPHICS_RFB));
            assertFalse(readyMatrix.supports(FullLinuxContract.Capability.GRAPHICS_WAYLAND));
            assertFalse(readyMatrix.supportsAudio());
            assertFalse(readyMatrix.supports(FullLinuxContract.Capability.HARDWARE_ACCELERATION));
            assertEquals("RFB 显示（UML 私有回环）", readyMatrix.graphicsBadge());
            assertTrue(readyMatrix.graphicsBadge().contains("RFB"));
            assertFalse(readyMatrix.graphicsBadge().contains("Wayland"));
        } finally {
            session.stopRuntime(500L);
        }

        // Session with no display channel stays false even if qaSwitch=true and desktopReady=true.
        UmlInstanceLauncher.Session headless = newSession("inst-headless", "gen-headless", null, null, () -> true);
        try {
            headless.markDesktopFeatureReady(true);
            assertFalse(headless.hasReadyDesktopTransport());
            assertNull(headless.displayChannel());
            assertNull(headless.displayControl());
            assertFalse(headless.connectDisplay(true, false, true));
            assertFalse(headless.capabilityMatrix().supportsRfbDisplay());
            assertEquals("显示数据面不可用", headless.displayStatus());
        } finally {
            headless.stopRuntime(500L);
        }
    }

    @Test(timeout = 10_000)
    public void stopRuntimeClosesDisplayAudioRelayClearsSocketNameAndResetsReadiness() throws Exception {
        RfbDisplayChannel.StreamConnector unusedConnector = () -> {
            throw new IOException("unused");
        };
        UmlInstanceLauncher.Session session = newSession(
                "inst-teardown", "gen-teardown", unusedConnector, TOKEN, () -> true);

        AtomicBoolean acceptorClosed = new AtomicBoolean(false);
        CountDownLatch acceptorBlocked = new CountDownLatch(1);
        AudioHostRelay relay = AudioHostRelay.forTesting(
                new AudioHostRelay.ConsumerAcceptor() {
                    @Override
                    public StreamConnection accept() throws IOException {
                        acceptorBlocked.countDown();
                        try {
                            Thread.sleep(60_000L);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        throw new IOException("closed");
                    }

                    @Override
                    public void close() {
                        acceptorClosed.set(true);
                    }
                },
                () -> {
                    throw new IOException("no guest audio in teardown test");
                },
                TOKEN,
                null,
                50L,
                100L,
                50L);
        relay.start();
        assertTrue(acceptorBlocked.await(2, TimeUnit.SECONDS));

        String audioSocketName = UmlInstanceLauncher.audioConsumerSocketName("inst-teardown", "gen-teardown");
        session.attachAudioRelay(relay, audioSocketName);
        session.markDesktopFeatureReady(true);

        assertEquals(audioSocketName, session.audioConsumerSocketName());
        assertTrue(session.capabilityMatrix().supportsRfbDisplay());

        RuntimeProcessSupervisor.StopResult result = session.stopRuntime(500L);
        assertEquals(RuntimeProcessSupervisor.StopResult.CONFIRMED, result);
        assertEquals(AudioHostRelay.State.CLOSED, relay.state());
        assertTrue("audio relay acceptor must close on teardown", acceptorClosed.get());
        assertTrue("audio relay threads must terminate cleanly", relay.awaitTerminationForTest(2_000L));
        assertNull("audioConsumerSocketName must clear on teardown", session.audioConsumerSocketName());
        assertEquals(DisplayChannel.ConnectionState.DISCONNECTED, session.displayChannel().state());
        assertFalse(session.hasReadyDesktopTransport());
        assertFalse("desktop readiness must reset on teardown", session.capabilityMatrix().supportsRfbDisplay());
    }

    @Test
    public void umlPasstNetworkRejectsInternalRelayPortsInUserPortForwardingRules() {
        UmlPasstNetwork network = new UmlPasstNetwork(
                tmp.getRoot().toPath(),
                tmp.getRoot().toPath().resolve("network"),
                "inst-ports",
                TOKEN,
                () -> "/fake/libuml_passt.so",
                0,
                () -> {},
                (argv, pidFile) -> null,
                new UmlPasstNetwork.RouteMonitor() {
                    @Override public UmlPasstNetwork.HostRoute snapshot() {
                        return new UmlPasstNetwork.HostRoute(null, null);
                    }
                    @Override public AutoCloseable observe(Runnable onChange) {
                        return () -> {};
                    }
                });

        assertTrue(network.supportsRule(rule("ok", 18080, 8080)));
        assertFalse(network.supportsRule(rule("relay", 18081, UmlNetworkProfile.GUEST_RELAY_PORT)));
        assertFalse(network.supportsRule(rule("display", 18082, UmlNetworkProfile.GUEST_DISPLAY_RELAY_PORT)));
        assertFalse(network.supportsRule(rule("audio", 18083, UmlNetworkProfile.GUEST_AUDIO_RELAY_PORT)));
    }

    private UmlInstanceLauncher.Session newSession(
            String instanceId,
            String generation,
            RfbDisplayChannel.StreamConnector displayConnector,
            String displayToken,
            java.util.function.BooleanSupplier qaDesktopSwitchProvider) throws Exception {
        return newSession(tmp.newFolder("rt-" + instanceId).toPath(), instanceId, generation,
                displayConnector, displayToken, qaDesktopSwitchProvider);
    }

    static UmlInstanceLauncher.Session newSession(
            Path runtimeDir,
            String instanceId,
            String generation,
            RfbDisplayChannel.StreamConnector displayConnector,
            String displayToken,
            java.util.function.BooleanSupplier qaDesktopSwitchProvider) throws Exception {
        Path rootVolume = runtimeDir.resolve("root.img");
        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        UmlRootReservationRegistry.Reservation reservation =
                registry.acquire(rootVolume, instanceId, generation);
        UmlReadinessTracker readiness = new UmlReadinessTracker(instanceId, generation);
        LaunchTimeline timeline = LaunchTimeline.open(
                runtimeDir, instanceId, "debian", 1024, 2, System::nanoTime);
        return new UmlInstanceLauncher.Session(
                instanceId,
                generation,
                new StubProcessHandle(),
                null,
                null,
                registry,
                reservation,
                null,
                null,
                readiness,
                timeline,
                new LaunchStageObserver() {},
                System::nanoTime,
                500L,
                500L,
                500L,
                500L,
                "full-smp-arm64",
                displayConnector,
                displayToken,
                qaDesktopSwitchProvider);
    }

    private static PortForwardingRule rule(String id, int hostPort, int guestPort) {
        return PortForwardingRule.builder()
                .id(id)
                .protocol(Protocol.TCP)
                .hostPort(hostPort)
                .guestPort(guestPort)
                .bindAddress("127.0.0.1")
                .allowLanExposure(false)
                .build();
    }

    private static String readAsciiLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            buf.write(b);
            if (b == '\n') {
                return buf.toString(StandardCharsets.US_ASCII);
            }
        }
        throw new IOException("unexpected EOF reading preamble");
    }

    private static final class StubProcessHandle implements UmlProcessHandle {
        private final AtomicBoolean alive = new AtomicBoolean(true);
        private final CountDownLatch exitLatch = new CountDownLatch(1);
        private final ByteArrayOutputStream termIn = new ByteArrayOutputStream();
        private final ByteArrayInputStream termOut = new ByteArrayInputStream(new byte[0]);
        private final ByteArrayOutputStream ctrlIn = new ByteArrayOutputStream();
        private final ByteArrayInputStream ctrlOut = new ByteArrayInputStream(new byte[0]);

        @Override public long pid() { return 4242L; }
        @Override public boolean isAlive() { return alive.get(); }
        @Override public void destroy() { alive.set(false); exitLatch.countDown(); }
        @Override public void destroyForcibly() { alive.set(false); exitLatch.countDown(); }
        @Override public int waitFor() throws InterruptedException { exitLatch.await(); return 0; }
        @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            return exitLatch.await(timeout, unit);
        }
        @Override public OutputStream terminalInput() { return termIn; }
        @Override public InputStream terminalOutput() { return termOut; }
        @Override public OutputStream controlInput() { return ctrlIn; }
        @Override public InputStream controlOutput() { return ctrlOut; }
        @Override public boolean resizeTerminal(int columns, int rows) { return true; }
        @Override public void closeChannels() {}
    }
}
