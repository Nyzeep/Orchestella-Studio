package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.runtime.contract.BridgeClient;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import io.github.nyzeep.orchestella.runtime.contract.DisplayListener;
import io.github.nyzeep.orchestella.runtime.contract.DisplayMode;
import io.github.nyzeep.orchestella.runtime.contract.display.RfbDisplayChannel;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlShmDisplayChannel;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlShmRingFormat;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.channels.Pipe;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

/**
 * Pure-JVM tests for W04·10 {@link UmlDisplaySession} SHM/ZRLE transport selection, automatic
 * seamless fallback, {@link DesktopPresentationGate} zero-change compatibility, clean unmap errno
 * reporting, and {@link NativeGlesSurfacePresenter#presentRgbaSubRectSeqlock}.
 */
public final class UmlDisplaySessionTest {
    private static final String TOKEN = "01234567".repeat(8);
    private static final String GENERATION = "abcdef01".repeat(4);
    private static final byte[] RFB_PIXEL_FORMAT = {
        32, 24, 0, 1, 0, (byte) 255, 0, (byte) 255, 0, (byte) 255, 16, 8, 0, 0, 0, 0
    };

    @Test(timeout = 10_000)
    public void shmSessionDeliversDirectFrameThroughUntouchedPresentationGateAndUnmapsCleanly()
            throws Exception {
        ByteBuffer ring = createTestRing(2, 2);
        writeCommittedFrame(ring, 0, 2L, 1L, GENERATION, 2, 2, 0, 0, 2, 2);
        UmlShmDisplayChannel.ByteBufferShmRegion region = new UmlShmDisplayChannel.ByteBufferShmRegion(ring, 0);

        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            int port = server.getLocalPort();
            Thread mockShmRelay = new Thread(() -> {
                try (Socket client = server.accept()) {
                    client.setSoTimeout(5_000);
                    DataInputStream in = new DataInputStream(client.getInputStream());
                    DataOutputStream out = new DataOutputStream(client.getOutputStream());
                    String preamble = readAsciiLine(in);
                    if (!("ORCHESTELLA/DISPLAY-SHM 1 " + TOKEN + "\n").equals(preamble)) {
                        return;
                    }
                    out.write("ORCHESTELLA/DISPLAY-SHM READY 1\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    // Send 16-byte NOTIFY_FRAME for slot 0, frame_seq 1
                    ByteBuffer notify = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
                    notify.put((byte) UmlShmDisplayChannel.NOTIFY_FRAME);
                    notify.put((byte) 0);
                    notify.putShort((short) 1);
                    notify.putInt(0);
                    notify.putLong(1L);
                    out.write(notify.array());
                    out.flush();
                    Thread.sleep(2_000L);
                } catch (Exception ignored) {
                    // Closed by test teardown.
                }
            }, "mock-shm-relay");
            mockShmRelay.setDaemon(true);
            mockShmRelay.start();

            RfbDisplayChannel.StreamConnector connector = () -> openLoopback(port);
            UmlDisplaySession session = new UmlDisplaySession(
                    connector, TOKEN, () -> null, () -> region, () -> true);
            try {
                session.onGenerationObserved(GENERATION);
                BlockingQueue<DisplayChannel.FrameData> received = new LinkedBlockingQueue<>();
                session.registerFrameListener(received::offer);

                DesktopPresentationGate gate = new DesktopPresentationGate();
                assertTrue(gate.observe(GENERATION, GENERATION, 2, 2, System.nanoTime()));

                assertTrue(session.connect(new RfbDisplayChannel.InputCapabilities(true, true, true), true));
                assertEquals(UmlDisplaySession.ActiveTransport.SHM, session.activeTransport());
                assertTrue(session.isShmActive());
                assertEquals("SHM", session.activeTransportLabel());

                DisplayChannel.FrameData frame = received.poll(5, TimeUnit.SECONDS);
                assertNotNull("expected SHM direct frame", frame);
                assertTrue("fast path must stay direct ByteBuffer", frame.asReadOnlyBuffer().isDirect());
                // DesktopPresentationGate.java (untouched) calls frame.data() and checks pixel variance.
                DesktopPresentationGate.Confirmation ticket = gate.begin(frame);
                assertNotNull("untouched DesktopPresentationGate must accept SHM frame", ticket);
                assertEquals(GENERATION, ticket.generation());
            } finally {
                session.close();
                mockShmRelay.interrupt();
            }
            assertEquals("clean munmap must report errno 0", 0, session.lastSharedUnmapErrno());
            assertEquals(1, region.unmapCalls());
        }
    }

    @Test(timeout = 10_000)
    public void shmUnavailableAutomaticallyFallsBackToRfbZrle() throws Exception {
        expectRfbFirstFrameAfterShmFailure(false);
    }

    @Test(timeout = 10_000)
    public void establishedShmStreamEofAutomaticallyFallsBackToRfbZrle() throws Exception {
        expectRfbFirstFrameAfterShmFailure(true);
    }

    @Test(timeout = 10_000)
    public void activeTransportLabelReportsDashWhenDisconnectedAndSwitchesShmToZrleAsynchronously()
            throws Exception {
        ByteBuffer ring = createTestRing(2, 2);
        writeCommittedFrame(ring, 0, 2L, 1L, GENERATION, 2, 2, 0, 0, 2, 2);
        UmlShmDisplayChannel.ByteBufferShmRegion region =
                new UmlShmDisplayChannel.ByteBufferShmRegion(ring, 0);

        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            int port = server.getLocalPort();
            Thread mockRelay = new Thread(() -> {
                for (int conn = 0; conn < 2; conn++) {
                    try (Socket client = server.accept()) {
                        client.setSoTimeout(5_000);
                        DataInputStream in = new DataInputStream(client.getInputStream());
                        DataOutputStream out = new DataOutputStream(client.getOutputStream());
                        String preamble = readAsciiLine(in);
                        if (preamble.startsWith("ORCHESTELLA/DISPLAY-SHM 1 ")) {
                            out.write("ORCHESTELLA/DISPLAY-SHM READY 1\n".getBytes(StandardCharsets.US_ASCII));
                            out.flush();
                            sendShmNotify(out, 0, 1L);
                            // Wait until client disconnects on switch to ZRLE.
                            while (in.read() != -1) {
                                // Drain input events if any.
                            }
                            continue;
                        }
                        if (preamble.equals("ORCHESTELLA/DISPLAY 1 " + TOKEN + "\n")) {
                            serveMinimalRfbOnce(in, out);
                            Thread.sleep(2_000L);
                        }
                    } catch (Exception ignored) {
                        // Test teardown.
                    }
                }
            }, "mock-shm-to-zrle-relay");
            mockRelay.setDaemon(true);
            mockRelay.start();

            AtomicBoolean preferShm = new AtomicBoolean(true);
            RfbDisplayChannel.StreamConnector connector = () -> openLoopback(port);
            UmlDisplaySession session = new UmlDisplaySession(
                    new RfbDisplaySession(connector, TOKEN, () -> null, 0L, true, true, 60),
                    gen -> new UmlShmDisplayChannel(connector, () -> region, TOKEN, gen),
                    preferShm::get);
            session.onGenerationObserved(GENERATION);
            try {
                // Disconnected session must report "—" so HUD never shows stale transport.
                assertEquals("—", session.activeTransportLabel());

                BlockingQueue<DisplayChannel.FrameData> received = new LinkedBlockingQueue<>();
                session.registerFrameListener(received::offer);

                assertTrue(session.connect(new RfbDisplayChannel.InputCapabilities(true, true, true), true));
                assertTrue(session.isShmActive());
                assertEquals("SHM", session.activeTransportLabel());
                assertNotNull("expected initial SHM frame", received.poll(5, TimeUnit.SECONDS));

                // Explicit switch from SHM -> ZRLE: RFB handshakes asynchronously.
                received.clear();
                preferShm.set(false);
                assertTrue(session.connect(new RfbDisplayChannel.InputCapabilities(true, true, true), true));
                assertEquals(UmlDisplaySession.ActiveTransport.RFB, session.activeTransport());
                assertFalse(session.isShmActive());
                assertFalse("explicit ZRLE switch must not mark SHM fallback", session.wasShmFallbackTriggered());

                DisplayChannel.FrameData zrleFrame = received.poll(5, TimeUnit.SECONDS);
                assertNotNull("expected ZRLE frame after switch", zrleFrame);
                assertTrue(session.isConnected());
                assertEquals("ZRLE", session.activeTransportLabel());
            } finally {
                session.close();
                mockRelay.interrupt();
            }
        }
    }

    private static void expectRfbFirstFrameAfterShmFailure(boolean connectShmFirst) throws Exception {
        CountDownLatch closeShm = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            int port = server.getLocalPort();
            Thread mockRelay = new Thread(() -> {
                for (int conn = 0; conn < 2; conn++) {
                    try (Socket client = server.accept()) {
                        client.setSoTimeout(5_000);
                        DataInputStream in = new DataInputStream(client.getInputStream());
                        DataOutputStream out = new DataOutputStream(client.getOutputStream());
                        String preamble = readAsciiLine(in);
                        if (preamble.startsWith("ORCHESTELLA/DISPLAY-SHM 1 ")) {
                            String reply = connectShmFirst ? "ORCHESTELLA/DISPLAY-SHM READY 1\n"
                                    : "ORCHESTELLA/DISPLAY ERROR shm-unavailable\n";
                            out.write(reply.getBytes(StandardCharsets.US_ASCII));
                            out.flush();
                            if (connectShmFirst) {
                                closeShm.await(3, TimeUnit.SECONDS);
                            }
                            continue;
                        }
                        if (preamble.equals("ORCHESTELLA/DISPLAY 1 " + TOKEN + "\n")) {
                            serveMinimalRfbOnce(in, out);
                            Thread.sleep(2_000L);
                        }
                    } catch (Exception ignored) {
                        // Test teardown.
                    }
                }
            }, "mock-fallback-relay");
            mockRelay.setDaemon(true);
            mockRelay.start();

            AtomicBoolean preferShm = new AtomicBoolean(true);
            RfbDisplayChannel.StreamConnector connector = () -> openLoopback(port);
            UmlDisplaySession session = new UmlDisplaySession(
                    new RfbDisplaySession(connector, TOKEN, () -> null, 0L, true, true, 60),
                    gen -> new UmlShmDisplayChannel(
                            connector,
                            () -> new UmlShmDisplayChannel.ByteBufferShmRegion(createTestRing(2, 2), 0),
                            TOKEN,
                            gen),
                    preferShm::get);
            try {
                BlockingQueue<DisplayChannel.FrameData> received = new LinkedBlockingQueue<>();
                session.registerFrameListener(received::offer);

                assertTrue(session.connect(new RfbDisplayChannel.InputCapabilities(true, true, true), true));
                if (connectShmFirst) {
                    assertEquals(UmlDisplaySession.ActiveTransport.SHM, session.activeTransport());
                    closeShm.countDown();
                }
                DisplayChannel.FrameData frame = received.poll(5, TimeUnit.SECONDS);
                assertNotNull("fallback RFB ZRLE session must deliver frames", frame);
                assertTrue("must record SHM fallback", session.wasShmFallbackTriggered());
                assertEquals(UmlDisplaySession.ActiveTransport.RFB, session.activeTransport());
                assertEquals("ZRLE", session.activeTransportLabel());

                assertEquals(2, frame.width());
                assertEquals(2, frame.height());
            } finally {
                closeShm.countDown();
                session.close();
                mockRelay.interrupt();
            }
            assertEquals(0, session.lastSharedUnmapErrno());
        }
    }

    @Test(timeout = 10_000)
    public void shmResizeUpdatesCurrentModeAndUpdateScaleUsesLiveShmDimensions() throws Exception {
        ByteBuffer ring = createTestRing(640, 360);
        writeCommittedFrame(ring, 0, 2L, 1L, GENERATION, 320, 240, 0, 0, 320, 240);
        UmlShmDisplayChannel.ByteBufferShmRegion region =
                new UmlShmDisplayChannel.ByteBufferShmRegion(ring, 0);

        BlockingQueue<String> bridgeCommands = new LinkedBlockingQueue<>();
        try (ServerSocket shmServer = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             ServerSocket bridgeServer = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            int shmPort = shmServer.getLocalPort();
            int bridgePort = bridgeServer.getLocalPort();

            Thread mockBridge = new Thread(() -> {
                try (Socket client = bridgeServer.accept()) {
                    client.setSoTimeout(5_000);
                    InputStream in = client.getInputStream();
                    DataOutputStream out = new DataOutputStream(client.getOutputStream());
                    while (true) {
                        String line = readAsciiLine(in);
                        bridgeCommands.offer(line);
                        if (line.startsWith("ORCHESTELLA/HELLO ")) {
                            out.write("ORCHESTELLA/READY 1\n".getBytes(StandardCharsets.US_ASCII));
                        } else if (line.startsWith("ORCHESTELLA/DISPLAY ")) {
                            out.write("ORCHESTELLA/OK display\n".getBytes(StandardCharsets.US_ASCII));
                        } else {
                            out.write("ORCHESTELLA/ERROR unsupported\n".getBytes(StandardCharsets.US_ASCII));
                        }
                        out.flush();
                    }
                } catch (Exception ignored) {
                    // Closed by test teardown.
                }
            }, "mock-bridge-resize");
            mockBridge.setDaemon(true);
            mockBridge.start();

            AtomicReference<DataOutputStream> shmServerOutRef = new AtomicReference<>();
            Thread mockShmRelay = new Thread(() -> {
                try (Socket client = shmServer.accept()) {
                    client.setSoTimeout(5_000);
                    DataInputStream in = new DataInputStream(client.getInputStream());
                    DataOutputStream out = new DataOutputStream(client.getOutputStream());
                    shmServerOutRef.set(out);
                    String preamble = readAsciiLine(in);
                    if (!("ORCHESTELLA/DISPLAY-SHM 1 " + TOKEN + "\n").equals(preamble)) {
                        return;
                    }
                    out.write("ORCHESTELLA/DISPLAY-SHM READY 1\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    sendShmNotify(out, 0, 1L);
                    Thread.sleep(5_000L);
                } catch (Exception ignored) {
                    // Closed by test teardown.
                }
            }, "mock-shm-resize-relay");
            mockShmRelay.setDaemon(true);
            mockShmRelay.start();

            try (Socket bridgeSocket = new Socket("127.0.0.1", bridgePort)) {
                BridgeClient bridge = new BridgeClient(
                        bridgeSocket.getInputStream(), bridgeSocket.getOutputStream());
                assertTrue(bridge.handshake(TOKEN).accepted());
                assertNotNull(bridgeCommands.poll(2, TimeUnit.SECONDS)); // HELLO

                RfbDisplayChannel.StreamConnector connector = () -> openLoopback(shmPort);
                UmlDisplaySession session = new UmlDisplaySession(
                        connector, TOKEN, () -> bridge, () -> region, () -> true);
                try {
                    session.onGenerationObserved(GENERATION);
                    BlockingQueue<DisplayChannel.FrameData> received = new LinkedBlockingQueue<>();
                    BlockingQueue<DisplayMode> modeEvents = new LinkedBlockingQueue<>();
                    session.registerFrameListener(received::offer);
                    session.addDisplayListener(new DisplayListener() {
                        @Override
                        public void onModeChanged(DisplayMode mode) {
                            modeEvents.offer(mode);
                        }

                        @Override
                        public void onDisplayResized(int width, int height) {}

                        @Override
                        public void onFpsUpdated(int currentFps) {}
                    });

                    assertTrue(session.connect(new RfbDisplayChannel.InputCapabilities(true, true, true), true));
                    DisplayChannel.FrameData first = received.poll(5, TimeUnit.SECONDS);
                    assertNotNull(first);
                    assertEquals(320, session.currentMode().width());
                    assertEquals(240, session.currentMode().height());

                    // Publish a resized 640x360 SHM frame in slot 1.
                    writeCommittedFrame(ring, 1, 2L, 2L, GENERATION, 640, 360, 0, 0, 640, 360);
                    sendShmNotify(shmServerOutRef.get(), 1, 2L);
                    DisplayChannel.FrameData resized = received.poll(5, TimeUnit.SECONDS);
                    assertNotNull(resized);
                    assertEquals(640, session.currentMode().width());
                    assertEquals(360, session.currentMode().height());

                    // updateScale must send the live SHM 640x360 dimensions, never stale RFB 1280x720.
                    assertTrue(session.updateScale(2.0));
                    String modeCmd = bridgeCommands.poll(5, TimeUnit.SECONDS);
                    assertEquals("ORCHESTELLA/DISPLAY MODE 640 360 2.0\n", modeCmd);

                    DisplayMode notified = modeEvents.poll(5, TimeUnit.SECONDS);
                    assertNotNull(notified);
                    assertEquals(640, notified.width());
                    assertEquals(360, notified.height());
                    assertEquals(2.0, notified.scale(), 0.001);
                    assertEquals(640, session.currentMode().width());
                    assertEquals(360, session.currentMode().height());
                    assertEquals(2.0, session.currentMode().scale(), 0.001);
                    assertFalse("SHM active session must never be quiesced by quiesceRfbForResize",
                            session.quiesceRfbForResize());
                    assertTrue(session.isShmActive());
                } finally {
                    session.close();
                    mockShmRelay.interrupt();
                    mockBridge.interrupt();
                }
            }
        }
    }

    private static void sendShmNotify(DataOutputStream out, int slot, long frameSeq) throws IOException {
        ByteBuffer notify = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        notify.put((byte) UmlShmDisplayChannel.NOTIFY_FRAME);
        notify.put((byte) slot);
        notify.putShort((short) 1);
        notify.putInt(0);
        notify.putLong(frameSeq);
        out.write(notify.array());
        out.flush();
    }

    @Test
    public void nativeGlesSurfacePresenterSubRectSeqlockHandlesPresentedTornAndInvalidBounds() {
        AtomicInteger nextOutcome = new AtomicInteger(NativeGlesSurfacePresenter.RESULT_PRESENTED);
        AtomicReference<int[]> lastDirtyRect = new AtomicReference<>();
        NativeGlesSurfacePresenter.NativeAdapter fakeAdapter = new NativeGlesSurfacePresenter.NativeAdapter() {
            @Override public boolean available() { return true; }
            @Override public boolean isSurfaceValid(android.view.Surface surface) { return true; }
            @Override public long create() { return 42L; }
            @Override public void release(long handle) {}
            @Override public boolean surfaceCreated(long handle, android.view.Surface surface) { return true; }
            @Override public void surfaceChanged(long handle, int width, int height) {}
            @Override public void surfaceDestroyed(long handle) {}
            @Override public boolean present(long handle, int[] pixels, int w, int h,
                    ViewportAspectCalculator.ViewportMapping mapping) { return true; }
            @Override public boolean presentRgbaDirty(long handle, ByteBuffer directRgba, int off,
                    int w, int h, int stride, int dx, int dy, int dw, int dh,
                    ViewportAspectCalculator.ViewportMapping mapping) {
                lastDirtyRect.set(new int[] { dx, dy, dw, dh });
                return true;
            }
            @Override public int presentRgbaDirtySeqlock(long handle, ByteBuffer directRgba, int off,
                    int w, int h, int stride, int dx, int dy, int dw, int dh,
                    ViewportAspectCalculator.ViewportMapping mapping,
                    long shmBaseAddress, int seqByteOffset, long expectedWriteSeq) {
                lastDirtyRect.set(new int[] { dx, dy, dw, dh });
                return nextOutcome.get();
            }
            @Override public void clear(long handle, int color) {}
            @Override public float lastPresentTimeMs(long handle) { return 1.25f; }
        };

        NativeGlesSurfacePresenter presenter = new NativeGlesSurfacePresenter(fakeAdapter);
        android.view.Surface fakeSurface = new android.view.Surface((android.graphics.SurfaceTexture) null);
        presenter.onSurfaceCreated(fakeSurface);
        ViewportAspectCalculator.ViewportMapping mapping =
                ViewportAspectCalculator.calculate(8, 8, 8, 8);
        ByteBuffer direct = ByteBuffer.allocateDirect(8 * 8 * 4);

        // 1. Sub-rect present succeeds
        presenter.presentRgbaSubRect(direct, 8, 8, 32, 2, 3, 4, 4, mapping);
        assertTrue(presenter.lastPresentationSucceeded());
        assertEquals(2, lastDirtyRect.get()[0]);
        assertEquals(3, lastDirtyRect.get()[1]);
        assertEquals(4, lastDirtyRect.get()[2]);
        assertEquals(4, lastDirtyRect.get()[3]);

        // 2. Seqlock RESULT_PRESENTED succeeds
        assertEquals(NativeGlesSurfacePresenter.RESULT_PRESENTED,
                presenter.presentRgbaSubRectSeqlock(direct, 8, 8, 32, 1, 1, 2, 2, mapping, 0x1000L, 128, 2L));
        assertTrue(presenter.lastPresentationSucceeded());

        // 3. Seqlock RESULT_RETRY_TORN does NOT tear down EGL readiness
        nextOutcome.set(NativeGlesSurfacePresenter.RESULT_RETRY_TORN);
        assertEquals(NativeGlesSurfacePresenter.RESULT_RETRY_TORN,
                presenter.presentRgbaSubRectSeqlock(direct, 8, 8, 32, 1, 1, 2, 2, mapping, 0x1000L, 128, 2L));
        assertTrue("torn seqlock retry must keep EGL presenter ready", presenter.isReady());

        // 4. Rejects odd writeSeq, OOB dirty rect, and non-direct buffer
        assertEquals(NativeGlesSurfacePresenter.RESULT_FAILED,
                presenter.presentRgbaSubRectSeqlock(direct, 8, 8, 32, 1, 1, 2, 2, mapping, 0x1000L, 128, 3L));
        assertEquals(NativeGlesSurfacePresenter.RESULT_FAILED,
                presenter.presentRgbaSubRectSeqlock(direct, 8, 8, 32, 6, 1, 4, 2, mapping, 0x1000L, 128, 2L));
        assertEquals(NativeGlesSurfacePresenter.RESULT_FAILED,
                presenter.presentRgbaSubRectSeqlock(ByteBuffer.allocate(8 * 8 * 4), 8, 8, 32, 0, 0, 8, 8,
                        mapping, 0x1000L, 128, 2L));

        // 5. DoubleBufferedRenderer routes seqlock-bearing SHM frames to presentRgbaSubRectSeqlock
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter);
        renderer.setViewportSize(8, 8);
        nextOutcome.set(NativeGlesSurfacePresenter.RESULT_PRESENTED);
        AtomicInteger pin = new AtomicInteger(0);
        DisplayChannel.FrameData seqlockFrame = DisplayChannel.FrameData.fromDirectReadOnly(
                8, 8, 32, DisplayChannel.FrameData.FORMAT_RGBA_8888,
                direct, 1L, System.nanoTime(), 1, 2, 3, 4, pin, 0x1000L, 128, 2L);
        renderer.onFrameAvailable(seqlockFrame);
        assertEquals(1, renderer.getRenderedFrameCount());
        assertEquals("readPin must return to 0 after render completes", 0, pin.get());

        // Torn seqlock during render increments droppedFrames without failing EGL readiness
        nextOutcome.set(NativeGlesSurfacePresenter.RESULT_RETRY_TORN);
        DisplayChannel.FrameData tornFrame = DisplayChannel.FrameData.fromDirectReadOnly(
                8, 8, 32, DisplayChannel.FrameData.FORMAT_RGBA_8888,
                direct, 2L, System.nanoTime(), 1, 2, 3, 4, pin, 0x1000L, 128, 4L);
        renderer.onFrameAvailable(tornFrame);
        assertEquals(1, renderer.getRenderedFrameCount());
        assertEquals(1, renderer.getDroppedFrameCount());
        assertEquals(0, pin.get());
        assertTrue(presenter.isReady());

        // 6. Honest HUD status suffix distinguishes SHM vs RFB
        String shmSuffix = DesktopHudTextPlane.composeStatusSuffix("display-shm connected", false);
        assertTrue(shmSuffix.contains("SHM 共享内存显示通路"));
        assertFalse(shmSuffix.contains("RFB 显示通路"));
        presenter.release();
    }

    private static RfbDisplayChannel.Streams openLoopback(int port) throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
        socket.setTcpNoDelay(true);
        return new RfbDisplayChannel.Streams(socket.getInputStream(), socket.getOutputStream(), socket);
    }

    private static ByteBuffer createTestRing(int width, int height) {
        int slotStride = Math.max(4096, width * height * 4);
        int total = UmlShmRingFormat.SLOTS_BASE_OFFSET + 3 * slotStride;
        ByteBuffer buf = ByteBuffer.allocateDirect(total).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(UmlShmRingFormat.OFF_GLOBAL_MAGIC, UmlShmRingFormat.MAGIC);
        buf.putInt(UmlShmRingFormat.OFF_GLOBAL_VERSION, UmlShmRingFormat.VERSION);
        buf.putInt(UmlShmRingFormat.OFF_GLOBAL_SLOT_COUNT, 3);
        buf.putInt(UmlShmRingFormat.OFF_GLOBAL_SLOT_STRIDE_BYTES, slotStride);
        buf.putInt(UmlShmRingFormat.OFF_GLOBAL_SLOTS_BASE_OFFSET, UmlShmRingFormat.SLOTS_BASE_OFFSET);
        buf.putInt(UmlShmRingFormat.OFF_GLOBAL_MAX_DAMAGE_HISTORY, UmlShmRingFormat.MAX_DAMAGE_HISTORY);
        return buf;
    }

    private static void writeCommittedFrame(
            ByteBuffer ring, int slot, long writeSeq, long frameSeq, String generation,
            int w, int h, int dx, int dy, int dw, int dh) {
        int slotStride = ring.getInt(UmlShmRingFormat.OFF_GLOBAL_SLOT_STRIDE_BYTES);
        int payloadOff = UmlShmRingFormat.SLOTS_BASE_OFFSET + slot * slotStride;
        // Write varied non-solid RGBA pixels so DesktopPresentationGate accepts the frame.
        byte[] pixels = {
            (byte) 255, 0, 0, (byte) 255,
            0, (byte) 255, 0, (byte) 255,
            0, 0, (byte) 255, (byte) 255,
            (byte) 255, (byte) 255, (byte) 255, (byte) 255
        };
        for (int i = 0; i < pixels.length; i++) {
            ring.put(payloadOff + i, pixels[i]);
        }
        int slotHdr = UmlShmRingFormat.slotHeaderOffset(slot);
        ring.putLong(slotHdr + UmlShmRingFormat.OFF_SLOT_WRITE_SEQ, writeSeq);
        ring.putLong(slotHdr + UmlShmRingFormat.OFF_SLOT_FRAME_SEQ, frameSeq);
        ring.putLong(slotHdr + UmlShmRingFormat.OFF_SLOT_PUBLISH_NS, System.nanoTime());
        ring.putInt(slotHdr + UmlShmRingFormat.OFF_SLOT_WIDTH, w);
        ring.putInt(slotHdr + UmlShmRingFormat.OFF_SLOT_HEIGHT, h);
        ring.putInt(slotHdr + UmlShmRingFormat.OFF_SLOT_STRIDE, w * 4);
        ring.putInt(slotHdr + UmlShmRingFormat.OFF_SLOT_FORMAT, DisplayChannel.FrameData.FORMAT_RGBA_8888);
        ring.putInt(slotHdr + UmlShmRingFormat.OFF_SLOT_DAMAGE_COUNT, 1);
        ring.putInt(slotHdr + UmlShmRingFormat.OFF_SLOT_FLAGS, UmlShmRingFormat.SLOT_FLAG_FULL_FRAME);
        ring.putInt(slotHdr + UmlShmRingFormat.OFF_SLOT_UNION_DIRTY_X, dx);
        ring.putInt(slotHdr + UmlShmRingFormat.OFF_SLOT_UNION_DIRTY_Y, dy);
        ring.putInt(slotHdr + UmlShmRingFormat.OFF_SLOT_UNION_DIRTY_W, dw);
        ring.putInt(slotHdr + UmlShmRingFormat.OFF_SLOT_UNION_DIRTY_H, dh);
        ring.putInt(slotHdr + UmlShmRingFormat.OFF_SLOT_RECTS, dx);
        ring.putInt(slotHdr + UmlShmRingFormat.OFF_SLOT_RECTS + 4, dy);
        ring.putInt(slotHdr + UmlShmRingFormat.OFF_SLOT_RECTS + 8, dw);
        ring.putInt(slotHdr + UmlShmRingFormat.OFF_SLOT_RECTS + 12, dh);

        int histOff = UmlShmRingFormat.damageHistoryEntryOffset(frameSeq);
        ring.putLong(histOff + UmlShmRingFormat.OFF_HIST_FRAME_SEQ, frameSeq);
        ring.putInt(histOff + UmlShmRingFormat.OFF_HIST_WIDTH, w);
        ring.putInt(histOff + UmlShmRingFormat.OFF_HIST_HEIGHT, h);
        ring.putInt(histOff + UmlShmRingFormat.OFF_HIST_DIRTY_X, dx);
        ring.putInt(histOff + UmlShmRingFormat.OFF_HIST_DIRTY_Y, dy);
        ring.putInt(histOff + UmlShmRingFormat.OFF_HIST_DIRTY_W, dw);
        ring.putInt(histOff + UmlShmRingFormat.OFF_HIST_DIRTY_H, dh);

        byte[] genBytes = generation.getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < 32; i++) {
            ring.put(UmlShmRingFormat.OFF_GLOBAL_GENERATION + i, genBytes[i]);
        }
        ring.putLong(UmlShmRingFormat.OFF_GLOBAL_LATEST_FRAME_SEQ, frameSeq);
        ring.putInt(UmlShmRingFormat.OFF_GLOBAL_LATEST_SLOT_INDEX, slot);
        ring.putInt(UmlShmRingFormat.OFF_GLOBAL_ACTIVE_WIDTH, w);
        ring.putInt(UmlShmRingFormat.OFF_GLOBAL_ACTIVE_HEIGHT, h);
        ring.putInt(UmlShmRingFormat.OFF_GLOBAL_ACTIVE_STRIDE, w * 4);
        ring.putInt(UmlShmRingFormat.OFF_GLOBAL_ACTIVE_FORMAT, DisplayChannel.FrameData.FORMAT_RGBA_8888);
    }

    private static void serveMinimalRfbOnce(DataInputStream in, DataOutputStream out) throws IOException {
        out.write("ORCHESTELLA/DISPLAY READY 1\nRFB 003.008\n".getBytes(StandardCharsets.US_ASCII));
        out.flush();
        byte[] clientVersion = new byte[12];
        in.readFully(clientVersion);
        out.write(new byte[] {1, 1});
        out.flush();
        in.readUnsignedByte();
        out.writeInt(0);
        out.flush();
        in.readUnsignedByte();
        out.writeShort(2);
        out.writeShort(2);
        out.write(RFB_PIXEL_FORMAT);
        out.writeInt(3);
        out.write("uml".getBytes(StandardCharsets.US_ASCII));
        out.flush();
        byte[] setPixelFormat = new byte[20];
        in.readFully(setPixelFormat);
        in.readUnsignedByte();
        in.readUnsignedByte();
        int encCount = in.readUnsignedShort();
        for (int i = 0; i < encCount; i++) {
            in.readInt();
        }
        byte[] fbReq = new byte[10];
        in.readFully(fbReq);
        out.writeByte(0);
        out.writeByte(0);
        out.writeShort(1);
        out.writeShort(0);
        out.writeShort(0);
        out.writeShort(2);
        out.writeShort(2);
        out.writeInt(0);
        out.write(new byte[] {
            0, 0, (byte) 255, 0,
            0, (byte) 255, 0, 0,
            (byte) 255, 0, 0, 0,
            (byte) 255, (byte) 255, (byte) 255, 0
        });
        out.flush();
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
        throw new IOException("unexpected EOF");
    }

    @Test
    public void rfbFallbackReconnectHasZeroSettleDelayAndQuiesceDropsActiveStreamCleanly() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            int port = server.getLocalPort();
            Thread mockRelay = new Thread(() -> {
                while (!Thread.currentThread().isInterrupted()) {
                    try (Socket client = server.accept()) {
                        client.setSoTimeout(5_000);
                        DataInputStream in = new DataInputStream(client.getInputStream());
                        DataOutputStream out = new DataOutputStream(client.getOutputStream());
                        String preamble = readAsciiLine(in);
                        if (!("ORCHESTELLA/DISPLAY 1 " + TOKEN + "\n").equals(preamble)) {
                            continue;
                        }
                        out.write("ORCHESTELLA/DISPLAY READY 1\nRFB 003.008\n".getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        in.readFully(new byte[12]);
                        out.write(new byte[] {1, 1});
                        out.flush();
                        in.readUnsignedByte();
                        out.writeInt(0);
                        out.flush();
                        in.readUnsignedByte();
                        out.writeShort(2);
                        out.writeShort(2);
                        out.write(RFB_PIXEL_FORMAT);
                        out.writeInt(3);
                        out.write("uml".getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        in.readFully(new byte[20]);
                        in.readUnsignedByte();
                        in.readUnsignedByte();
                        int encCount = in.readUnsignedShort();
                        for (int i = 0; i < encCount; i++) {
                            in.readInt();
                        }
                        in.readFully(new byte[10]);
                        out.writeByte(0);
                        out.writeByte(0);
                        out.writeShort(1);
                        out.writeShort(0);
                        out.writeShort(0);
                        out.writeShort(2);
                        out.writeShort(2);
                        out.writeInt(0);
                        out.write(new byte[] {
                            0, 0, (byte) 255, 0,
                            0, (byte) 255, 0, 0,
                            (byte) 255, 0, 0, 0,
                            (byte) 255, (byte) 255, (byte) 255, 0
                        });
                        out.flush();
                        while (in.read() >= 0) {
                            // Keep stream open until host quiesces or reconnects.
                        }
                    } catch (IOException ignored) {
                        if (server.isClosed()) {
                            break;
                        }
                    }
                }
            }, "mock-uml-rfb-zero-settle");
            mockRelay.setDaemon(true);
            mockRelay.start();

            UmlDisplaySession session = new UmlDisplaySession(
                    () -> openLoopback(port), TOKEN, () -> null, null, () -> false);
            try {
                BlockingQueue<DisplayChannel.FrameData> received = new LinkedBlockingQueue<>();
                session.registerFrameListener(received::offer);
                session.onGenerationObserved(GENERATION);
                assertTrue(session.connect(RfbDisplayChannel.InputCapabilities.NONE, true));
                assertNotNull(received.poll(5, TimeUnit.SECONDS));
                assertTrue(session.isConnected());

                // Quiescing active RFB drops stream cleanly and reconnection has zero 350ms virtio settle sleep.
                assertTrue(session.quiesceRfbForResize());
                assertFalse(session.quiesceRfbForResize());
                long beforeReconnectNs = System.nanoTime();
                assertTrue(session.connect(RfbDisplayChannel.InputCapabilities.NONE, true));
                assertNotNull(received.poll(5, TimeUnit.SECONDS));
                long reconnectElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - beforeReconnectNs);
                assertTrue("UML RFB reconnect should not incur 350ms settle sleep, took "
                        + reconnectElapsedMs + "ms", reconnectElapsedMs < 300L);
            } finally {
                session.close();
                mockRelay.interrupt();
            }
        }
    }

    @Test(timeout = 10_000)
    public void requireShmRefusesSilentRfbFallbackAndTracksPolicyDiagnostics() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {
            int port = server.getLocalPort();
            Thread mockRelay = new Thread(() -> {
                try (Socket client = server.accept()) {
                    DataInputStream in = new DataInputStream(client.getInputStream());
                    DataOutputStream out = new DataOutputStream(client.getOutputStream());
                    readAsciiLine(in);
                    out.write("ORCHESTELLA/DISPLAY ERROR shm-unavailable\n"
                            .getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                } catch (Exception ignored) {
                }
            }, "mock-require-shm-fail");
            mockRelay.setDaemon(true);
            mockRelay.start();

            RfbDisplayChannel.StreamConnector connector = () -> openLoopback(port);
            UmlDisplaySession session = new UmlDisplaySession(
                    new RfbDisplaySession(connector, TOKEN, () -> null, 0L, true, true, 60),
                    gen -> new UmlShmDisplayChannel(
                            connector,
                            () -> new UmlShmDisplayChannel.ByteBufferShmRegion(createTestRing(2, 2), 0),
                            TOKEN,
                            gen),
                    () -> false,
                    true);
            try {
                assertTrue(session.isRequireShm());
                assertFalse(session.connect(RfbDisplayChannel.InputCapabilities.NONE, true));
                assertEquals(UmlDisplaySession.ActiveTransport.NONE, session.activeTransport());
                assertFalse(session.wasShmFallbackTriggered());
                assertEquals(
                        HostCompositePolicy.ReasonCode.SHM_UNAVAILABLE,
                        session.presentationReasonCode());

                session.updatePresentationPolicy(
                        new HostCompositePolicy.Decision(
                                HostCompositePolicy.PresentationTier.HOST_COMPOSITE_ACTIVE,
                                HostCompositePolicy.ReasonCode.HOST_COMPOSITE_ACTIVE,
                                "active"));
                HostCompositePolicy.Decision downgraded = session.downgradeHostComposite(
                        HostCompositePolicy.ReasonCode.HOST_COMPOSITE_SOCKET_DISCONNECTED);
                assertEquals(HostCompositePolicy.PresentationTier.FALLBACK_ZRLE, downgraded.tier());
                assertEquals(
                        HostCompositePolicy.ReasonCode.HOST_COMPOSITE_SOCKET_DISCONNECTED,
                        downgraded.reasonCode());

                java.util.List<HostCompositorBridge.SceneLayer> captured =
                        new java.util.ArrayList<>();
                HostCompositorBridge bridge =
                        new HostCompositorBridge(new HostCompositorBridge.NativeAdapter() {
                            @Override public boolean available() { return true; }
                            @Override public long create() { return 11L; }
                            @Override public void destroy(long handle) {}
                            @Override public boolean startSocket(long h, String s, String t) { return true; }
                            @Override public void stopSocket(long h) {}
                            @Override public boolean onSurfaceCreated(long h, android.view.Surface s) { return true; }
                            @Override public void onSurfaceChanged(long h, int w, int hPx) {}
                            @Override public void onSurfaceDestroyed(long h) {}
                            @Override public void updateSceneLayer(long h, long surfaceId, int zOrder,
                                    int x, int y, int w, int hPx, int cropX, int cropY, int cropW,
                                    int cropH, int transform, float alpha, boolean visible) {
                                captured.add(new HostCompositorBridge.SceneLayer(
                                        surfaceId, zOrder, x, y, w, hPx, cropX, cropY, cropW, cropH,
                                        transform, alpha, visible));
                            }
                            @Override public void clearSceneLayers(long h) { captured.clear(); }
                            @Override public int renderCompositeFrame(long h, long s, int vw, int vh) { return 1; }
                            @Override public long[] getStats(long h) { return new long[5]; }
                        });
                session.setHostCompositorBridge(bridge);
                session.onSceneLayersUpdated(new UmlShmDisplayChannel.SceneLayersFrame(
                        3L,
                        java.util.List.of(new UmlShmDisplayChannel.LayerMetadata(
                                101L, 1, 12, 24, 500, 400, 0, 0, 500, 400, 0, 0.85f, true))));
                assertEquals(1, captured.size());
                assertEquals(101L, captured.get(0).surfaceId());
                assertEquals(12, captured.get(0).x());
                assertEquals(24, captured.get(0).y());
                bridge.close();
            } finally {
                session.close();
                mockRelay.interrupt();
            }
        }
    }

    @Test(timeout = 10_000)
    public void setHostCompositorBridgeAfterConnectStartsAndCyclesLayersClient() throws Exception {
        ByteBuffer ring = createTestRing(2, 2);
        writeCommittedFrame(ring, 0, 2L, 1L, GENERATION, 2, 2, 0, 0, 2, 2);
        UmlShmDisplayChannel.ByteBufferShmRegion region =
                new UmlShmDisplayChannel.ByteBufferShmRegion(ring, 0);

        AtomicInteger layersConnections = new AtomicInteger(0);
        CountDownLatch firstLayersClosed = new CountDownLatch(1);
        CountDownLatch secondLayersClosed = new CountDownLatch(1);
        CountDownLatch handshakeStarted = new CountDownLatch(1);
        CountDownLatch handshakeClosed = new CountDownLatch(1);

        try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            int port = server.getLocalPort();
            Thread mockRelay = new Thread(() -> {
                while (!Thread.currentThread().isInterrupted() && !server.isClosed()) {
                    final Socket client;
                    try {
                        client = server.accept();
                    } catch (IOException e) {
                        break;
                    }
                    Thread handler = new Thread(() -> {
                        try (Socket sock = client) {
                            sock.setSoTimeout(5_000);
                            DataInputStream in = new DataInputStream(sock.getInputStream());
                            DataOutputStream out = new DataOutputStream(sock.getOutputStream());
                            String preamble = readAsciiLine(in);
                            if (preamble.equals("ORCHESTELLA/DISPLAY-SHM 1 " + TOKEN + "\n")) {
                                out.write("ORCHESTELLA/DISPLAY-SHM READY 1\n"
                                        .getBytes(StandardCharsets.US_ASCII));
                                out.flush();
                                sendShmNotify(out, 0, 1L);
                                while (in.read() >= 0) {
                                    // Keep SHM session alive until teardown.
                                }
                            } else if (preamble.equals("ORCHESTELLA/LAYERS 1 " + TOKEN + "\n")) {
                                int connNo = layersConnections.incrementAndGet();
                                if (connNo == 3) {
                                    // This peer reads the preamble but never sends READY. Interrupt
                                    // alone does not wake the client's blocking socket read.
                                    handshakeStarted.countDown();
                                    if (in.read() < 0) handshakeClosed.countDown();
                                    return;
                                }
                                out.write("ORCHESTELLA/LAYERS READY 1\n"
                                        .getBytes(StandardCharsets.US_ASCII));
                                String frameLine = "ORCHESTELLA/LAYERS FRAME {\"generation\":"
                                        + connNo + ",\"layers\":[{\"surface_id\":" + (1000L + connNo)
                                        + ",\"z_order\":1,\"x\":10,\"y\":20,\"w\":640,\"h\":480,"
                                        + "\"crop_x\":0,\"crop_y\":0,\"crop_w\":640,\"crop_h\":480,"
                                        + "\"transform\":0,\"alpha\":1.0,\"visible\":true}]}\n";
                                out.write(frameLine.getBytes(StandardCharsets.US_ASCII));
                                out.flush();
                                while (in.read() >= 0) {
                                    // Hold open until client cycles/closes the layers stream.
                                }
                                if (connNo == 1) {
                                    firstLayersClosed.countDown();
                                } else if (connNo == 2) {
                                    secondLayersClosed.countDown();
                                }
                            }
                        } catch (Exception ignored) {
                            // Closed by test teardown or cycling.
                        }
                    }, "mock-layers-conn");
                    handler.setDaemon(true);
                    handler.start();
                }
            }, "mock-layers-late-attach");
            mockRelay.setDaemon(true);
            mockRelay.start();

            RfbDisplayChannel.StreamConnector connector = () -> openLoopback(port);
            UmlDisplaySession session = new UmlDisplaySession(
                    connector, TOKEN, () -> null, () -> region, () -> true);
            BlockingQueue<Long> bridge1Surfaces = new LinkedBlockingQueue<>();
            BlockingQueue<Long> bridge2Surfaces = new LinkedBlockingQueue<>();
            HostCompositorBridge bridge1 = new HostCompositorBridge(
                    recordingLayersAdapter(bridge1Surfaces));
            HostCompositorBridge bridge2 = new HostCompositorBridge(
                    recordingLayersAdapter(bridge2Surfaces));
            try {
                session.onGenerationObserved(GENERATION);
                assertTrue(session.connect(new RfbDisplayChannel.InputCapabilities(true, true, true), true));
                assertTrue(session.isShmActive());
                assertEquals("no LAYERS connection before bridge attached", 0, layersConnections.get());

                // Late attach after connect() MUST launch ORCHESTELLA/LAYERS 1 and deliver scene layers.
                session.setHostCompositorBridge(bridge1);
                Long s1 = bridge1Surfaces.poll(5, TimeUnit.SECONDS);
                assertNotNull("late-attached bridge must receive LAYERS frame", s1);
                assertEquals(1001L, s1.longValue());
                assertEquals(1, layersConnections.get());
                assertEquals(HostCompositePolicy.PresentationTier.FALLBACK_SHM,
                        session.presentationPolicyDecision().tier());
                assertEquals(1, bridge1.renderCompositeFrame(1L, 640, 480));
                assertEquals(HostCompositePolicy.PresentationTier.HOST_COMPOSITE_ACTIVE,
                        session.presentationPolicyDecision().tier());

                // Replacing bridge MUST cleanly close old LAYERS stream and reconnect for bridge2.
                session.setHostCompositorBridge(bridge2);
                assertTrue("previous LAYERS stream must close on bridge replacement",
                        firstLayersClosed.await(5, TimeUnit.SECONDS));
                Long s2 = bridge2Surfaces.poll(5, TimeUnit.SECONDS);
                assertNotNull("replacement bridge must receive fresh LAYERS frame", s2);
                assertEquals(1002L, s2.longValue());
                assertEquals(2, layersConnections.get());
                assertTrue("old bridge must not receive replacement frame", bridge1Surfaces.isEmpty());
                bridge1.renderCompositeFrame(1L, 640, 480);
                assertEquals(HostCompositePolicy.PresentationTier.FALLBACK_SHM,
                        session.presentationPolicyDecision().tier());
                bridge2.renderCompositeFrame(1L, 640, 480);
                assertEquals(HostCompositePolicy.PresentationTier.HOST_COMPOSITE_ACTIVE,
                        session.presentationPolicyDecision().tier());

                // Detaching bridge closes the active LAYERS stream cleanly.
                session.setHostCompositorBridge(null);
                assertTrue("LAYERS stream must close when bridge detached",
                        secondLayersClosed.await(5, TimeUnit.SECONDS));
                session.downgradeHostComposite(HostCompositePolicy.ReasonCode.HOST_COMPOSITE_EGL_IMAGE_FAILED);
                assertEquals(HostCompositePolicy.PresentationTier.FALLBACK_SHM,
                        session.presentationPolicyDecision().tier());
                session.setHostCompositorBridge(bridge1);
                assertTrue(handshakeStarted.await(2, TimeUnit.SECONDS));
                session.setHostCompositorBridge(null);
                assertTrue("detach must close the socket even before READY",
                        handshakeClosed.await(2, TimeUnit.SECONDS));
                assertTrue(bridge1Surfaces.isEmpty());
                assertTrue(bridge2Surfaces.isEmpty());
                assertTrue(session.isShmActive());
            } finally {
                bridge1.close();
                bridge2.close();
                session.close();
                mockRelay.interrupt();
            }
        }
    }

    @Test(timeout = 10_000)
    public void emptySceneEndsAtRemoteEofAndSameBridgeCanReconnectWithoutRestartingShm() throws Exception {
        ByteBuffer ring = createTestRing(2, 2);
        writeCommittedFrame(ring, 0, 2L, 1L, GENERATION, 2, 2, 0, 0, 2, 2);
        AtomicInteger opens = new AtomicInteger();
        BlockingQueue<Integer> updates = new LinkedBlockingQueue<>();
        try (PipedInputStream input = new PipedInputStream();
             PipedOutputStream relay = new PipedOutputStream(input);
             HostCompositorBridge bridge = new HostCompositorBridge(recordingLayersAdapter(new LinkedBlockingQueue<>())) {
                 @Override public void applySceneLayers(java.util.List<SceneLayer> layers) {
                     updates.offer(layers.size());
                 }
                 @Override public void clearSceneLayers() { updates.offer(-1); }
             }) {
            relay.write("ORCHESTELLA/DISPLAY-SHM READY 1\n".getBytes(StandardCharsets.US_ASCII));
            sendShmNotify(new DataOutputStream(relay), 0, 1L);
            RfbDisplayChannel.StreamConnector connector = () -> {
                int n = opens.incrementAndGet();
                if (n == 1) return new RfbDisplayChannel.Streams(input, new ByteArrayOutputStream(), input);
                String layers = n == 2 ? "[]" : "[{\"surface_id\":42}]";
                String response = "ORCHESTELLA/LAYERS READY 1\nORCHESTELLA/LAYERS FRAME "
                        + "{\"generation\":1,\"layers\":" + layers + "}\n";
                return new RfbDisplayChannel.Streams(
                        new ByteArrayInputStream(response.getBytes(StandardCharsets.US_ASCII)),
                        new ByteArrayOutputStream(), () -> {});
            };
            UmlDisplaySession session = new UmlDisplaySession(connector, TOKEN, () -> null,
                    () -> new UmlShmDisplayChannel.ByteBufferShmRegion(ring, 0), () -> true);
            try {
                session.onGenerationObserved(GENERATION);
                assertTrue(session.connect(RfbDisplayChannel.InputCapabilities.NONE, true));
                session.setHostCompositorBridge(bridge);
                assertEquals(Integer.valueOf(0), updates.poll(2, TimeUnit.SECONDS));
                assertEquals(Integer.valueOf(-1), updates.poll(2, TimeUnit.SECONDS));
                assertTrue(session.connect(RfbDisplayChannel.InputCapabilities.NONE, false));
                assertEquals(Integer.valueOf(1), updates.poll(2, TimeUnit.SECONDS));
                assertEquals(Integer.valueOf(-1), updates.poll(2, TimeUnit.SECONDS));
                assertEquals(3, opens.get());
                assertTrue(session.isShmActive());
            } finally {
                session.close();
            }
        }
    }

    @Test(timeout = 10_000)
    public void userPauseSurvivesRefreshAndReattachesWithoutReopeningShm() throws Exception {
        ByteBuffer ring = createTestRing(2, 2);
        writeCommittedFrame(ring, 0, 2L, 1L, GENERATION, 2, 2, 0, 0, 2, 2);
        AtomicInteger opens = new AtomicInteger();
        BlockingQueue<Long> layers = new LinkedBlockingQueue<>();
        // READY and the first frame may be buffered by the handshake thread.
        // PipedInputStream treats that thread's exit as a dead reader even
        // after the layer reader has consumed the buffered frame.
        Pipe resumed = Pipe.open();
        try (PipedInputStream input = new PipedInputStream();
             PipedOutputStream relay = new PipedOutputStream(input);
             PipedInputStream first = new PipedInputStream();
             PipedOutputStream sender = new PipedOutputStream(first);
             InputStream next = Channels.newInputStream(resumed.source());
             OutputStream replacement = Channels.newOutputStream(resumed.sink());
             HostCompositorBridge bridge = new HostCompositorBridge(recordingLayersAdapter(layers))) {
            relay.write("ORCHESTELLA/DISPLAY-SHM READY 1\n".getBytes(StandardCharsets.US_ASCII));
            sendShmNotify(new DataOutputStream(relay), 0, 1L);
            RfbDisplayChannel.StreamConnector connector = () -> {
                InputStream stream = switch (opens.incrementAndGet()) {
                    case 1 -> input;
                    case 2 -> first;
                    case 3 -> next;
                    default -> throw new IOException("unexpected reconnect");
                };
                return new RfbDisplayChannel.Streams(stream, new ByteArrayOutputStream(), stream);
            };
            UmlDisplaySession session = new UmlDisplaySession(connector, TOKEN, () -> null,
                    () -> new UmlShmDisplayChannel.ByteBufferShmRegion(ring, 0), () -> true);
            try {
                assertFalse(session.setWindowComposition(true));
                session.onGenerationObserved(GENERATION);
                assertTrue(session.connect(RfbDisplayChannel.InputCapabilities.NONE, true));
                assertTrue(session.setWindowComposition(false));
                session.setHostCompositorBridge(bridge);
                assertEquals(1, opens.get());
                String prefix = "ORCHESTELLA/LAYERS READY 1\nORCHESTELLA/LAYERS FRAME "
                        + "{\"generation\":1,\"layers\":[{\"surface_id\":";
                sender.write((prefix + "42}]}\n").getBytes(StandardCharsets.US_ASCII));
                assertTrue(session.setWindowComposition(true));
                assertEquals(Long.valueOf(42), layers.poll(2, TimeUnit.SECONDS));
                assertTrue(session.setWindowComposition(true));
                assertTrue(session.setWindowComposition(false));
                assertFalse(session.hasSceneStream());
                assertTrue(session.connect(RfbDisplayChannel.InputCapabilities.NONE, false));
                assertEquals(2, opens.get());
                replacement.write((prefix + "43}]}\n").getBytes(StandardCharsets.US_ASCII));
                assertTrue(session.setWindowComposition(true));
                assertEquals(Long.valueOf(43), layers.poll(2, TimeUnit.SECONDS));
                assertEquals(3, opens.get());
                // The relay's TCP stream is still open. An empty layout can
                // resume. Only an explicit end must retire this generation.
                replacement.write(("ORCHESTELLA/LAYERS FRAME {\"generation\":2,\"layers\":[]}\n"
                        + "ORCHESTELLA/LAYERS FRAME {\"generation\":3,\"layers\":[{\"surface_id\":44}]}\n")
                        .getBytes(StandardCharsets.US_ASCII));
                replacement.flush();
                assertEquals(Long.valueOf(44), layers.poll(2, TimeUnit.SECONDS));
                replacement.write("ORCHESTELLA/LAYERS END 1\n".getBytes(StandardCharsets.US_ASCII));
                replacement.flush();
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (session.hasSceneStream() && System.nanoTime() < end) Thread.sleep(10);
                assertFalse(session.hasSceneStream());
                assertTrue(session.isShmActive());
                assertFalse(session.wasShmFallbackTriggered());
            } finally {
                session.close();
            }
            assertFalse(session.setWindowComposition(true));
        }
    }

    @Test(timeout = 10_000)
    public void setHostCompositorBridgeDoesNotStartLayersWhenSessionNotConnected() throws Exception {
        AtomicInteger connectAttempts = new AtomicInteger(0);
        RfbDisplayChannel.StreamConnector failingConnector = () -> {
            connectAttempts.incrementAndGet();
            throw new IOException("connection refused");
        };
        UmlDisplaySession session = new UmlDisplaySession(
                failingConnector, TOKEN, () -> null, null, () -> false);
        BlockingQueue<Long> received = new LinkedBlockingQueue<>();
        HostCompositorBridge bridge = new HostCompositorBridge(recordingLayersAdapter(received));
        try {
            assertTrue(session.connect(new RfbDisplayChannel.InputCapabilities(true, true, true), true));
            long deadline = System.currentTimeMillis() + 3_000L;
            while (session.state() != DisplayChannel.ConnectionState.ERROR
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(15L);
            }
            assertEquals(DisplayChannel.ConnectionState.ERROR, session.state());
            assertFalse(session.isConnected());
            int attemptsAfterFailedConnect = connectAttempts.get();

            // Even though connectRfbLocked set activeTransport=RFB, isConnected() is false so
            // late-attaching a bridge MUST NOT spawn an unnecessary LAYERS connection attempt.
            session.setHostCompositorBridge(bridge);
            Thread.sleep(150L);
            assertEquals(attemptsAfterFailedConnect, connectAttempts.get());
        } finally {
            bridge.close();
            session.close();
        }
    }

    private static HostCompositorBridge.NativeAdapter recordingLayersAdapter(
            BlockingQueue<Long> receivedSurfaceIds) {
        return new HostCompositorBridge.NativeAdapter() {
            @Override public boolean available() { return true; }
            @Override public long create() { return 21L; }
            @Override public void destroy(long handle) {}
            @Override public boolean startSocket(long h, String s, String t) { return true; }
            @Override public void stopSocket(long h) {}
            @Override public boolean onSurfaceCreated(long h, android.view.Surface s) { return true; }
            @Override public void onSurfaceChanged(long h, int w, int hPx) {}
            @Override public void onSurfaceDestroyed(long h) {}
            @Override public void updateSceneLayer(long h, long surfaceId, int zOrder,
                    int x, int y, int w, int hPx, int cropX, int cropY, int cropW,
                    int cropH, int transform, float alpha, boolean visible) {
                receivedSurfaceIds.offer(surfaceId);
            }
            @Override public void clearSceneLayers(long h) {}
            @Override public int renderCompositeFrame(long h, long s, int vw, int vh) { return 1; }
            @Override public long[] getStats(long h) { return new long[5]; }
        };
    }
}
