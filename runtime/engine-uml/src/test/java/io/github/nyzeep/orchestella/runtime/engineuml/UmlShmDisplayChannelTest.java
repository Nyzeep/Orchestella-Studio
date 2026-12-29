package io.github.nyzeep.orchestella.runtime.engineuml;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import io.github.nyzeep.orchestella.runtime.contract.KeyEvent;
import io.github.nyzeep.orchestella.runtime.contract.PointerEvent;
import io.github.nyzeep.orchestella.runtime.contract.TextCommitEvent;
import io.github.nyzeep.orchestella.runtime.contract.display.RfbDisplayChannel;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

public final class UmlShmDisplayChannelTest {
    private static final String TOKEN = "01234567".repeat(8);
    private static final String GEN_1 = "aaaa".repeat(8);
    private static final String GEN_2 = "bbbb".repeat(8);
    private static final int SLOT_STRIDE = 65_536;
    private static final int RING_BYTES = UmlShmRingFormat.SLOTS_BASE_OFFSET + 3 * SLOT_STRIDE;

    @Test(timeout = 5000)
    public void connectsAuthenticatesPicksLatestMailboxSlotAndClosesCleanly() throws Exception {
        ByteBuffer ring = allocateRing(GEN_1);
        UmlShmDisplayChannel.ByteBufferShmRegion region =
                new UmlShmDisplayChannel.ByteBufferShmRegion(ring);

        try (RelayHarness relay = new RelayHarness()) {
            UmlShmDisplayChannel channel =
                    new UmlShmDisplayChannel(relay.connector(), () -> region, TOKEN, GEN_1);
            BlockingQueue<DisplayChannel.FrameData> frames = new LinkedBlockingQueue<>();
            channel.registerFrameListener(frames::add);

            Thread server = relay.acceptReadyAsync();
            assertTrue(channel.connect());
            server.join(2000);
            assertEquals(DisplayChannel.ConnectionState.CONNECTED, channel.state());
            assertEquals("ORCHESTELLA/DISPLAY-SHM 1 " + TOKEN, relay.receivedPreamble());

            // Expect SET_GENERATION (0x13) and REQUEST_FULL_FRAME (0x16)
            RelayHarness.HostMsg genMsg = relay.readHostMessage();
            assertEquals(UmlShmDisplayChannel.MSG_SET_GENERATION, genMsg.type);
            assertEquals(GEN_1, new String(genMsg.payload, StandardCharsets.US_ASCII));
            RelayHarness.HostMsg fullReq = relay.readHostMessage();
            assertEquals(UmlShmDisplayChannel.MSG_REQUEST_FULL_FRAME, fullReq.type);
            assertEquals(0, fullReq.payload.length);

            // Publish frame 1 into slot 0, then immediately publish frame 2 into slot 1 before notifying.
            byte[] pixels1 = solidRgba(4, 2, (byte) 0x10, (byte) 0x20, (byte) 0x30, (byte) 0xFF);
            byte[] pixels2 = solidRgba(4, 2, (byte) 0xAA, (byte) 0xBB, (byte) 0xCC, (byte) 0xFF);
            publishFrame(ring, 0, 2L, 1L, 1000L, 4, 2, 16, 0, 0, 4, 2, true, pixels1);
            publishFrame(ring, 1, 2L, 2L, 2000L, 4, 2, 16, 1, 0, 2, 2, false, pixels2);

            // Notify for stale slot 0; mailbox picks latest slot 1 (frame 2) as full first frame.
            relay.sendFrameNotify(0, 0, 1L);

            DisplayChannel.FrameData received = frames.poll(2, TimeUnit.SECONDS);
            assertNotNull(received);
            assertEquals(2L, received.frameId());
            assertEquals(4, received.width());
            assertEquals(2, received.height());
            assertTrue(received.isFullFrameDirty());
            assertTrue(received.asReadOnlyBuffer().isDirect());
            assertTrue(received.asReadOnlyBuffer().isReadOnly());
            assertArrayEquals(pixels2, received.data());

            // Publish frame 3 (dirty rect) into slot 2 and notify.
            byte[] pixels3 = solidRgba(4, 2, (byte) 0x55, (byte) 0x66, (byte) 0x77, (byte) 0xFF);
            publishFrame(ring, 2, 2L, 3L, 3000L, 4, 2, 16, 2, 1, 2, 1, false, pixels3);
            relay.sendFrameNotify(2, 0, 3L);

            DisplayChannel.FrameData dirty = frames.poll(2, TimeUnit.SECONDS);
            assertNotNull(dirty);
            assertEquals(3L, dirty.frameId());
            assertFalse(dirty.isFullFrameDirty());
            assertEquals(2, dirty.dirtyX());
            assertEquals(1, dirty.dirtyY());
            assertEquals(2, dirty.dirtyWidth());
            assertEquals(1, dirty.dirtyHeight());
            assertArrayEquals(pixels3, dirty.data());
            assertTrue(channel.isSlotUnchanged(2, 2L));

            channel.close();
            channel.close(); // idempotent

            assertEquals(DisplayChannel.ConnectionState.DISCONNECTED, channel.state());
            assertFalse(region.isMapped());
            assertEquals(1, region.unmapCalls());
            UmlShmDisplayChannel.Statistics stats = channel.statistics();
            assertEquals(2L, stats.frames());
            assertEquals(1L, stats.fullFrames());
            assertEquals(1L, stats.dirtyFrames());
            assertEquals(0L, stats.invalidFrames());
            assertEquals(0, stats.sharedUnmapErrno());
            assertTrue(stats.firstFrameNanos() > 0L);
            assertTrue(stats.lastFrameNanos() >= stats.firstFrameNanos());
        }
    }

    @Test(timeout = 5000)
    public void detectsSeqlockTearRetriesAndFallsBackToCommittedSlot() throws Exception {
        ByteBuffer ring = allocateRing(GEN_1);
        byte[] pixels1 = solidRgba(2, 2, (byte) 0x01, (byte) 0x02, (byte) 0x03, (byte) 0xFF);
        publishFrame(ring, 0, 2L, 1L, 100L, 2, 2, 8, 0, 0, 2, 2, true, pixels1);

        // Simulate writer actively updating slot 1 (odd write_seq = 3), global points to slot 1.
        int slot1Base = UmlShmRingFormat.slotHeaderOffset(1);
        ring.putLong(slot1Base + UmlShmRingFormat.OFF_SLOT_WRITE_SEQ, 3L);
        ring.putLong(slot1Base + UmlShmRingFormat.OFF_SLOT_FRAME_SEQ, 2L);
        ring.putInt(UmlShmRingFormat.OFF_GLOBAL_LATEST_SLOT_INDEX, 1);
        ring.putLong(UmlShmRingFormat.OFF_GLOBAL_LATEST_FRAME_SEQ, 2L);

        UmlShmDisplayChannel.ByteBufferShmRegion region =
                new UmlShmDisplayChannel.ByteBufferShmRegion(ring);

        try (RelayHarness relay = new RelayHarness()) {
            UmlShmDisplayChannel channel =
                    new UmlShmDisplayChannel(relay.connector(), () -> region, TOKEN, GEN_1);
            BlockingQueue<DisplayChannel.FrameData> frames = new LinkedBlockingQueue<>();
            channel.registerFrameListener(frames::add);

            Thread server = relay.acceptReadyAsync();
            assertTrue(channel.connect());
            server.join(2000);
            relay.readHostMessage(); // SET_GENERATION
            relay.readHostMessage(); // REQUEST_FULL_FRAME

            // pollLatestFrame sees slot 1 is odd (writing), falls back to committed slot 0!
            assertTrue(channel.pollLatestFrame());
            DisplayChannel.FrameData fallback = frames.poll(1, TimeUnit.SECONDS);
            assertNotNull(fallback);
            assertEquals(1L, fallback.frameId());
            assertArrayEquals(pixels1, fallback.data());
            assertTrue(channel.statistics().tornRetries() >= 1L);
            assertEquals(0L, channel.statistics().invalidFrames());

            channel.close();
        }
    }

    @Test(timeout = 5000)
    public void retriesWhenWriteSeqChangesMidValidationAndRecovers() throws Exception {
        ByteBuffer ring = allocateRing(GEN_1);
        byte[] pixels = solidRgba(2, 2, (byte) 0x44, (byte) 0x55, (byte) 0x66, (byte) 0xFF);
        publishFrame(ring, 0, 2L, 5L, 500L, 2, 2, 8, 0, 0, 2, 2, true, pixels);

        int slot0WriteSeqOffset =
                UmlShmRingFormat.slotHeaderOffset(0) + UmlShmRingFormat.OFF_SLOT_WRITE_SEQ;
        AtomicInteger readCount = new AtomicInteger(0);

        UmlShmDisplayChannel.ShmRegion tearingRegion =
                new UmlShmDisplayChannel.ByteBufferShmRegion(ring) {
                    @Override
                    public long loadAcquireLong(int offset) {
                        if (offset == slot0WriteSeqOffset) {
                            int n = readCount.incrementAndGet();
                            // First attempt: before=2, validation read=2, after-check sees 4 (tear!).
                            // Second attempt: before=4, validation read=4, after-check sees 4 (stable!).
                            return n <= 2 ? 2L : 4L;
                        }
                        return super.loadAcquireLong(offset);
                    }
                };

        try (RelayHarness relay = new RelayHarness()) {
            UmlShmDisplayChannel channel =
                    new UmlShmDisplayChannel(relay.connector(), () -> tearingRegion, TOKEN, GEN_1);
            BlockingQueue<DisplayChannel.FrameData> frames = new LinkedBlockingQueue<>();
            channel.registerFrameListener(frames::add);

            Thread server = relay.acceptReadyAsync();
            assertTrue(channel.connect());
            server.join(2000);
            relay.readHostMessage();
            relay.readHostMessage();

            assertTrue(channel.pollLatestFrame());
            DisplayChannel.FrameData frame = frames.poll(1, TimeUnit.SECONDS);
            assertNotNull(frame);
            assertEquals(5L, frame.frameId());
            assertEquals(1L, channel.statistics().tornRetries());
            assertEquals(0L, channel.statistics().invalidFrames());

            channel.close();
        }
    }

    @Test(timeout = 5000)
    public void rejectsCorruptAndOutOfBoundsHeadersFailClosed() throws Exception {
        ByteBuffer ring = allocateRing(GEN_1);
        byte[] pixels = solidRgba(4, 2, (byte) 0x11, (byte) 0x22, (byte) 0x33, (byte) 0xFF);
        publishFrame(ring, 0, 2L, 1L, 100L, 4, 2, 16, 0, 0, 4, 2, true, pixels);

        // Corrupt union_dirty_w to exceed frame width.
        int slot0Base = UmlShmRingFormat.slotHeaderOffset(0);
        ring.putInt(slot0Base + UmlShmRingFormat.OFF_SLOT_UNION_DIRTY_W, 999);

        UmlShmDisplayChannel.ByteBufferShmRegion region =
                new UmlShmDisplayChannel.ByteBufferShmRegion(ring);

        try (RelayHarness relay = new RelayHarness()) {
            UmlShmDisplayChannel channel =
                    new UmlShmDisplayChannel(relay.connector(), () -> region, TOKEN, GEN_1);
            BlockingQueue<DisplayChannel.FrameData> frames = new LinkedBlockingQueue<>();
            channel.registerFrameListener(frames::add);

            Thread server = relay.acceptReadyAsync();
            assertTrue(channel.connect());
            server.join(2000);
            relay.readHostMessage();
            relay.readHostMessage();

            assertFalse(channel.pollLatestFrame());
            assertTrue(frames.isEmpty());
            assertEquals(1L, channel.statistics().invalidFrames());
            assertEquals(0L, channel.statistics().frames());

            // Corrupt magic in global header as well.
            ring.putInt(UmlShmRingFormat.OFF_GLOBAL_MAGIC, 0xBAD0BEEF);
            assertFalse(channel.pollLatestFrame());
            assertEquals(2L, channel.statistics().invalidFrames());

            channel.close();
        }
    }

    @Test(timeout = 5000)
    public void encodesAllInputEventsAndGenerationUpdatesOnControlStream() throws Exception {
        ByteBuffer ring = allocateRing(GEN_1);
        byte[] pixels = solidRgba(100, 50, (byte) 0x10, (byte) 0x20, (byte) 0x30, (byte) 0xFF);
        publishFrame(ring, 0, 2L, 1L, 100L, 100, 50, 400, 0, 0, 100, 50, true, pixels);

        UmlShmDisplayChannel.ByteBufferShmRegion region =
                new UmlShmDisplayChannel.ByteBufferShmRegion(ring);

        try (RelayHarness relay = new RelayHarness()) {
            UmlShmDisplayChannel channel =
                    new UmlShmDisplayChannel(relay.connector(), () -> region, TOKEN, GEN_1);
            Thread server = relay.acceptReadyAsync();
            assertTrue(channel.connect());
            server.join(2000);
            relay.readHostMessage(); // SET_GENERATION
            relay.readHostMessage(); // REQUEST_FULL_FRAME

            // Seed active width/height (100x50) via pollLatestFrame
            assertTrue(channel.pollLatestFrame());

            // 1. Pointer button down (abs)
            assertTrue(channel.sendInputEvent(PointerEvent.buttonDown(40.2, 25.8, PointerEvent.BUTTON_LEFT, 1L)));
            RelayHarness.HostMsg absMsg = relay.readHostMessage();
            assertEquals(UmlShmDisplayChannel.MSG_INPUT_POINTER_ABS, absMsg.type);
            assertEquals(12, absMsg.payload.length);
            ByteBuffer absBuf = ByteBuffer.wrap(absMsg.payload).order(ByteOrder.LITTLE_ENDIAN);
            assertEquals(40, Short.toUnsignedInt(absBuf.getShort(0)));
            assertEquals(26, Short.toUnsignedInt(absBuf.getShort(2)));
            assertEquals(100, Short.toUnsignedInt(absBuf.getShort(4)));
            assertEquals(50, Short.toUnsignedInt(absBuf.getShort(6)));
            assertEquals(PointerEvent.BUTTON_PRIMARY, absBuf.getInt(8));

            // 2. Pointer relative motion
            assertTrue(channel.sendInputEvent(PointerEvent.relativeMotion(-5, 12, PointerEvent.BUTTON_SECONDARY, 2L)));
            RelayHarness.HostMsg relMsg = relay.readHostMessage();
            assertEquals(UmlShmDisplayChannel.MSG_INPUT_POINTER_REL, relMsg.type);
            assertEquals(12, relMsg.payload.length);
            ByteBuffer relBuf = ByteBuffer.wrap(relMsg.payload).order(ByteOrder.LITTLE_ENDIAN);
            assertEquals(-5, relBuf.getInt(0));
            assertEquals(12, relBuf.getInt(4));
            assertEquals(PointerEvent.BUTTON_SECONDARY, relBuf.getInt(8));

            // 3. Pointer scroll
            assertTrue(channel.sendInputEvent(PointerEvent.scroll(10, 10, 2, -3, 3L)));
            RelayHarness.HostMsg scrollMsg = relay.readHostMessage();
            assertEquals(UmlShmDisplayChannel.MSG_INPUT_SCROLL, scrollMsg.type);
            assertEquals(8, scrollMsg.payload.length);
            ByteBuffer scrollBuf = ByteBuffer.wrap(scrollMsg.payload).order(ByteOrder.LITTLE_ENDIAN);
            assertEquals(2, scrollBuf.getInt(0));
            assertEquals(-3, scrollBuf.getInt(4));

            // 4. Key event
            assertTrue(channel.sendInputEvent(KeyEvent.press(KeyEvent.KEY_ENTER, KeyEvent.MOD_CTRL, 4L)));
            RelayHarness.HostMsg keyMsg = relay.readHostMessage();
            assertEquals(UmlShmDisplayChannel.MSG_INPUT_KEY, keyMsg.type);
            assertEquals(8, keyMsg.payload.length);
            ByteBuffer keyBuf = ByteBuffer.wrap(keyMsg.payload).order(ByteOrder.LITTLE_ENDIAN);
            assertEquals(KeyEvent.KEY_ENTER, keyBuf.getInt(0));
            assertEquals(1, keyBuf.get(4));
            assertEquals(1, keyBuf.get(5));
            assertEquals(0, keyBuf.getShort(6));

            // 5. Text commit UTF-8
            assertTrue(channel.sendInputEvent(new TextCommitEvent("hello 世界", 5L)));
            RelayHarness.HostMsg textMsg = relay.readHostMessage();
            assertEquals(UmlShmDisplayChannel.MSG_INPUT_TEXT_UTF8, textMsg.type);
            assertEquals("hello 世界", new String(textMsg.payload, StandardCharsets.UTF_8));

            // 6. Reject empty or oversized (>4096 bytes) text commit
            assertFalse(channel.sendInputEvent(new TextCommitEvent("", 6L)));
            assertFalse(channel.sendInputEvent(new TextCommitEvent("a".repeat(4097), 7L)));

            // 7. updateExpectedGeneration sends SET_GENERATION + REQUEST_FULL_FRAME
            channel.updateExpectedGeneration(GEN_2);
            RelayHarness.HostMsg newGen = relay.readHostMessage();
            assertEquals(UmlShmDisplayChannel.MSG_SET_GENERATION, newGen.type);
            assertEquals(GEN_2, new String(newGen.payload, StandardCharsets.US_ASCII));
            RelayHarness.HostMsg reqFull = relay.readHostMessage();
            assertEquals(UmlShmDisplayChannel.MSG_REQUEST_FULL_FRAME, reqFull.type);
            assertEquals(0, reqFull.payload.length);

            channel.close();
            assertFalse(channel.sendInputEvent(KeyEvent.press(KeyEvent.KEY_ESC, 0, 8L)));
        }
    }

    @Test(timeout = 5000)
    public void tearsDownCleanlyOnAuthFailureAndMapFailureWithoutLeakingToken() throws Exception {
        // Case 1: Map failure never opens stream and transitions to ERROR.
        AtomicBoolean connectorCalled = new AtomicBoolean(false);
        UmlShmDisplayChannel mapFailChannel =
                new UmlShmDisplayChannel(
                        () -> {
                            connectorCalled.set(true);
                            throw new AssertionError("connector must not run when mmap fails");
                        },
                        () -> {
                            throw new IOException("mmap failed: ENOENT");
                        },
                        TOKEN,
                        GEN_1);
        assertFalse(mapFailChannel.connect());
        assertFalse(connectorCalled.get());
        assertEquals(DisplayChannel.ConnectionState.ERROR, mapFailChannel.state());

        // Case 2: Auth failure unmaps SHM region and never leaks token in status message.
        ByteBuffer ring = allocateRing(GEN_1);
        UmlShmDisplayChannel.ByteBufferShmRegion region =
                new UmlShmDisplayChannel.ByteBufferShmRegion(ring);
        try (RelayHarness relay = new RelayHarness()) {
            UmlShmDisplayChannel authFailChannel =
                    new UmlShmDisplayChannel(relay.connector(), () -> region, TOKEN, GEN_1);
            CountDownLatch errorSeen = new CountDownLatch(1);
            AtomicBoolean tokenLeaked = new AtomicBoolean(false);
            authFailChannel.addStateListener((state, msg) -> {
                if (msg != null && msg.contains(TOKEN)) {
                    tokenLeaked.set(true);
                }
                if (state == DisplayChannel.ConnectionState.ERROR) {
                    errorSeen.countDown();
                }
            });

            Thread server = relay.rejectAuthAsync("ORCHESTELLA/DISPLAY ERROR unauthorized " + TOKEN + "\n");
            assertFalse(authFailChannel.connect());
            server.join(2000);

            assertTrue(errorSeen.await(1, TimeUnit.SECONDS));
            assertEquals(DisplayChannel.ConnectionState.ERROR, authFailChannel.state());
            assertFalse(tokenLeaked.get());
            assertFalse(region.isMapped());
            assertEquals(1, region.unmapCalls());
            assertEquals(0, authFailChannel.statistics().sharedUnmapErrno());
        }
    }

    @Test(timeout = 5000)
    public void unexpectedStreamEofRetiresMappingUntilLastReadFinishes() throws Exception {
        ByteBuffer ring = allocateRing(GEN_1);
        byte[] pixels = solidRgba(4, 2, (byte) 0x10, (byte) 0x20, (byte) 0x30, (byte) 0xFF);
        publishFrame(ring, 0, 2L, 1L, 1000L, 4, 2, 16, 0, 0, 4, 2, true, pixels);
        UmlShmDisplayChannel.ByteBufferShmRegion region =
                new UmlShmDisplayChannel.ByteBufferShmRegion(ring);

        try (RelayHarness relay = new RelayHarness()) {
            UmlShmDisplayChannel channel =
                    new UmlShmDisplayChannel(relay.connector(), () -> region, TOKEN, GEN_1);
            BlockingQueue<DisplayChannel.FrameData> frames = new LinkedBlockingQueue<>();
            CountDownLatch errorNotified = new CountDownLatch(1);
            channel.registerFrameListener(frames::add);
            channel.addStateListener((state, detail) -> {
                if (state == DisplayChannel.ConnectionState.ERROR) {
                    errorNotified.countDown();
                }
            });

            Thread server = relay.acceptReadyAsync();
            assertTrue(channel.connect());
            server.join(2000);
            relay.readHostMessage(); // SET_GENERATION
            relay.readHostMessage(); // REQUEST_FULL_FRAME

            relay.sendFrameNotify(0, 0, 1L);
            DisplayChannel.FrameData received = frames.poll(2, TimeUnit.SECONDS);
            assertNotNull(received);

            // Simulate active GLES consumer reading the mapped SHM buffer when peer drops stream.
            assertTrue(received.acquireRead());
            try {
                relay.guestToHost.close();

                assertTrue("EOF must be reported while the last read is still active",
                        errorNotified.await(2, TimeUnit.SECONDS));
                assertEquals(DisplayChannel.ConnectionState.ERROR, channel.state());
                assertTrue("SHM region must remain mapped while active read pin is held",
                        region.isMapped());
                assertEquals("unmap must not run while active read pin is held",
                        0, region.unmapCalls());
                assertFalse("retired mapping must reject new readers", received.acquireRead());
            } finally {
                received.releaseRead();
            }

            assertFalse("SHM region must unmap once active read pin drains", region.isMapped());
            assertEquals(1, region.unmapCalls());
            assertEquals(0, channel.statistics().sharedUnmapErrno());

            channel.close();
            assertEquals(1, region.unmapCalls());
        }
    }

    @Test(timeout = 5000)
    public void sendInputEventAndUpdateGenerationNeverPerformSocketIoOnCallerThread()
            throws Exception {
        ByteBuffer ring = allocateRing(GEN_1);
        UmlShmDisplayChannel.ByteBufferShmRegion region =
                new UmlShmDisplayChannel.ByteBufferShmRegion(ring);
        Thread callerThread = Thread.currentThread();
        AtomicBoolean postConnectWriteOnCaller = new AtomicBoolean(false);
        AtomicBoolean armed = new AtomicBoolean(false);

        try (RelayHarness relay = new RelayHarness()) {
            RfbDisplayChannel.StreamConnector guardedConnector = () -> {
                RfbDisplayChannel.Streams raw = relay.connector().open();
                OutputStream guardedOut = new OutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        if (armed.get() && Thread.currentThread() == callerThread) {
                            postConnectWriteOnCaller.set(true);
                            throw new RuntimeException("NetworkOnMainThreadException simulation");
                        }
                        raw.output().write(b);
                    }

                    @Override
                    public void write(byte[] b, int off, int len) throws IOException {
                        if (armed.get() && Thread.currentThread() == callerThread) {
                            postConnectWriteOnCaller.set(true);
                            throw new RuntimeException("NetworkOnMainThreadException simulation");
                        }
                        raw.output().write(b, off, len);
                    }

                    @Override
                    public void flush() throws IOException {
                        if (armed.get() && Thread.currentThread() == callerThread) {
                            postConnectWriteOnCaller.set(true);
                            throw new RuntimeException("NetworkOnMainThreadException simulation");
                        }
                        raw.output().flush();
                    }

                    @Override
                    public void close() throws IOException {
                        raw.output().close();
                    }
                };
                return new RfbDisplayChannel.Streams(raw.input(), guardedOut, raw::close);
            };

            UmlShmDisplayChannel channel =
                    new UmlShmDisplayChannel(guardedConnector, () -> region, TOKEN, GEN_1);
            Thread server = relay.acceptReadyAsync();
            assertTrue(channel.connect());
            server.join(2000);
            relay.readHostMessage(); // SET_GENERATION
            relay.readHostMessage(); // REQUEST_FULL_FRAME

            // Arm main-thread socket I/O guard after connect() finishes.
            armed.set(true);
            assertTrue(channel.sendInputEvent(KeyEvent.press(KeyEvent.KEY_ENTER, 0, 1L)));
            assertTrue(channel.sendInputEvent(PointerEvent.buttonDown(12.0, 24.0, PointerEvent.BUTTON_LEFT, 2L)));
            channel.updateExpectedGeneration(GEN_2);

            RelayHarness.HostMsg keyMsg = relay.readHostMessage();
            RelayHarness.HostMsg ptrMsg = relay.readHostMessage();
            RelayHarness.HostMsg genMsg = relay.readHostMessage();
            RelayHarness.HostMsg reqMsg = relay.readHostMessage();
            assertEquals(UmlShmDisplayChannel.MSG_INPUT_KEY, keyMsg.type);
            assertEquals(UmlShmDisplayChannel.MSG_INPUT_POINTER_ABS, ptrMsg.type);
            assertEquals(UmlShmDisplayChannel.MSG_SET_GENERATION, genMsg.type);
            assertEquals(UmlShmDisplayChannel.MSG_REQUEST_FULL_FRAME, reqMsg.type);
            assertFalse("Post-connect socket I/O must run off caller thread", postConnectWriteOnCaller.get());

            channel.close();
        }
    }

    private static ByteBuffer allocateRing(String generation) {
        ByteBuffer buf = ByteBuffer.allocateDirect(RING_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(UmlShmRingFormat.OFF_GLOBAL_MAGIC, UmlShmRingFormat.MAGIC);
        buf.putInt(UmlShmRingFormat.OFF_GLOBAL_VERSION, UmlShmRingFormat.VERSION);
        buf.putInt(UmlShmRingFormat.OFF_GLOBAL_SLOT_COUNT, 3);
        buf.putInt(UmlShmRingFormat.OFF_GLOBAL_SLOT_STRIDE_BYTES, SLOT_STRIDE);
        buf.putInt(UmlShmRingFormat.OFF_GLOBAL_SLOTS_BASE_OFFSET, UmlShmRingFormat.SLOTS_BASE_OFFSET);
        buf.putInt(UmlShmRingFormat.OFF_GLOBAL_MAX_DAMAGE_HISTORY, UmlShmRingFormat.MAX_DAMAGE_HISTORY);
        byte[] gen = generation.getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < 32; i++) {
            buf.put(UmlShmRingFormat.OFF_GLOBAL_GENERATION + i, gen[i]);
        }
        return buf;
    }

    private static void publishFrame(
            ByteBuffer ring,
            int slotIndex,
            long writeSeq,
            long frameSeq,
            long publishNs,
            int width,
            int height,
            int stride,
            int dx,
            int dy,
            int dw,
            int dh,
            boolean fullFrame,
            byte[] pixels) {
        int payloadOffset = UmlShmRingFormat.SLOTS_BASE_OFFSET + slotIndex * SLOT_STRIDE;
        for (int i = 0; i < pixels.length; i++) {
            ring.put(payloadOffset + i, pixels[i]);
        }
        int base = UmlShmRingFormat.slotHeaderOffset(slotIndex);
        ring.putLong(base + UmlShmRingFormat.OFF_SLOT_WRITE_SEQ, writeSeq - 1L);
        ring.putLong(base + UmlShmRingFormat.OFF_SLOT_FRAME_SEQ, frameSeq);
        ring.putLong(base + UmlShmRingFormat.OFF_SLOT_PUBLISH_NS, publishNs);
        ring.putInt(base + UmlShmRingFormat.OFF_SLOT_WIDTH, width);
        ring.putInt(base + UmlShmRingFormat.OFF_SLOT_HEIGHT, height);
        ring.putInt(base + UmlShmRingFormat.OFF_SLOT_STRIDE, stride);
        ring.putInt(base + UmlShmRingFormat.OFF_SLOT_FORMAT, UmlShmRingFormat.FORMAT_RGBA_8888);
        ring.putInt(base + UmlShmRingFormat.OFF_SLOT_DAMAGE_COUNT, 1);
        ring.putInt(
                base + UmlShmRingFormat.OFF_SLOT_FLAGS,
                fullFrame ? UmlShmRingFormat.SLOT_FLAG_FULL_FRAME : 0);
        ring.putInt(base + UmlShmRingFormat.OFF_SLOT_UNION_DIRTY_X, dx);
        ring.putInt(base + UmlShmRingFormat.OFF_SLOT_UNION_DIRTY_Y, dy);
        ring.putInt(base + UmlShmRingFormat.OFF_SLOT_UNION_DIRTY_W, dw);
        ring.putInt(base + UmlShmRingFormat.OFF_SLOT_UNION_DIRTY_H, dh);
        ring.putInt(base + UmlShmRingFormat.OFF_SLOT_RECTS, dx);
        ring.putInt(base + UmlShmRingFormat.OFF_SLOT_RECTS + 4, dy);
        ring.putInt(base + UmlShmRingFormat.OFF_SLOT_RECTS + 8, dw);
        ring.putInt(base + UmlShmRingFormat.OFF_SLOT_RECTS + 12, dh);
        ring.putLong(base + UmlShmRingFormat.OFF_SLOT_WRITE_SEQ, writeSeq);

        int histBase = UmlShmRingFormat.damageHistoryEntryOffset(frameSeq);
        ring.putLong(histBase + UmlShmRingFormat.OFF_HIST_FRAME_SEQ, frameSeq);
        ring.putInt(histBase + UmlShmRingFormat.OFF_HIST_WIDTH, width);
        ring.putInt(histBase + UmlShmRingFormat.OFF_HIST_HEIGHT, height);
        ring.putInt(histBase + UmlShmRingFormat.OFF_HIST_DIRTY_X, dx);
        ring.putInt(histBase + UmlShmRingFormat.OFF_HIST_DIRTY_Y, dy);
        ring.putInt(histBase + UmlShmRingFormat.OFF_HIST_DIRTY_W, dw);
        ring.putInt(histBase + UmlShmRingFormat.OFF_HIST_DIRTY_H, dh);

        ring.putInt(UmlShmRingFormat.OFF_GLOBAL_ACTIVE_WIDTH, width);
        ring.putInt(UmlShmRingFormat.OFF_GLOBAL_ACTIVE_HEIGHT, height);
        ring.putInt(UmlShmRingFormat.OFF_GLOBAL_ACTIVE_STRIDE, stride);
        ring.putInt(UmlShmRingFormat.OFF_GLOBAL_ACTIVE_FORMAT, UmlShmRingFormat.FORMAT_RGBA_8888);
        ring.putInt(UmlShmRingFormat.OFF_GLOBAL_LATEST_SLOT_INDEX, slotIndex);
        ring.putLong(UmlShmRingFormat.OFF_GLOBAL_LATEST_PUBLISH_NS, publishNs);
        ring.putLong(UmlShmRingFormat.OFF_GLOBAL_LATEST_FRAME_SEQ, frameSeq);
    }

    private static byte[] solidRgba(int width, int height, byte r, byte g, byte b, byte a) {
        byte[] out = new byte[width * height * 4];
        for (int i = 0; i < out.length; i += 4) {
            out[i] = r;
            out[i + 1] = g;
            out[i + 2] = b;
            out[i + 3] = a;
        }
        return out;
    }

    private static final class RelayHarness implements AutoCloseable {
        final BytePipe hostToGuest = new BytePipe();
        final BytePipe guestToHost = new BytePipe();
        final DataInputStream guestDataIn = new DataInputStream(hostToGuest.input());
        volatile String preamble;

        RfbDisplayChannel.StreamConnector connector() {
            return () -> new RfbDisplayChannel.Streams(guestToHost.input(), hostToGuest.output(), this);
        }

        Thread acceptReadyAsync() {
            Thread t = new Thread(() -> {
                try {
                    preamble = readLineAscii();
                    guestToHost.output().write("ORCHESTELLA/DISPLAY-SHM READY 1\n".getBytes(StandardCharsets.US_ASCII));
                    guestToHost.output().flush();
                } catch (IOException ignored) {
                }
            }, "test-shm-relay");
            t.setDaemon(true);
            t.start();
            return t;
        }

        Thread rejectAuthAsync(String errorLine) {
            Thread t = new Thread(() -> {
                try {
                    preamble = readLineAscii();
                    guestToHost.output().write(errorLine.getBytes(StandardCharsets.US_ASCII));
                    guestToHost.output().flush();
                } catch (IOException ignored) {
                }
            }, "test-shm-relay-reject");
            t.setDaemon(true);
            t.start();
            return t;
        }

        String receivedPreamble() {
            return preamble;
        }

        void sendFrameNotify(int slotIndex, int flags, long frameSeq) throws IOException {
            ByteBuffer msg = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
            msg.put((byte) UmlShmDisplayChannel.NOTIFY_FRAME);
            msg.put((byte) slotIndex);
            msg.putShort((short) flags);
            msg.putInt(0);
            msg.putLong(frameSeq);
            guestToHost.output().write(msg.array());
            guestToHost.output().flush();
        }

        HostMsg readHostMessage() throws IOException {
            byte[] header = new byte[4];
            guestDataIn.readFully(header);
            int type = header[0] & 0xFF;
            int flags = header[1] & 0xFF;
            int len = (header[2] & 0xFF) | ((header[3] & 0xFF) << 8);
            byte[] payload = new byte[len];
            guestDataIn.readFully(payload);
            return new HostMsg(type, flags, payload);
        }

        private String readLineAscii() throws IOException {
            StringBuilder sb = new StringBuilder();
            int b;
            while ((b = hostToGuest.input().read()) != -1) {
                if (b == '\n') {
                    break;
                }
                sb.append((char) b);
            }
            return sb.toString();
        }

        @Override
        public void close() {
            hostToGuest.close();
            guestToHost.close();
        }

        record HostMsg(int type, int flags, byte[] payload) {}
    }

    /** Thread-agnostic in-memory byte pipe (avoids PipedInputStream thread-liveness errors). */
    private static final class BytePipe {
        private final ArrayDeque<Byte> queue = new ArrayDeque<>();
        private boolean closed;

        InputStream input() {
            return new InputStream() {
                @Override
                public int read() throws IOException {
                    synchronized (queue) {
                        while (queue.isEmpty()) {
                            if (closed) {
                                return -1;
                            }
                            try {
                                queue.wait();
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IOException("interrupted", interrupted);
                            }
                        }
                        return queue.removeFirst() & 0xFF;
                    }
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    if (len == 0) {
                        return 0;
                    }
                    synchronized (queue) {
                        while (queue.isEmpty()) {
                            if (closed) {
                                return -1;
                            }
                            try {
                                queue.wait();
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IOException("interrupted", interrupted);
                            }
                        }
                        int count = 0;
                        while (count < len && !queue.isEmpty()) {
                            b[off + count++] = queue.removeFirst();
                        }
                        return count;
                    }
                }

                @Override
                public void close() {
                    BytePipe.this.close();
                }
            };
        }

        OutputStream output() {
            return new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    synchronized (queue) {
                        if (closed) {
                            throw new IOException("pipe closed");
                        }
                        queue.addLast((byte) b);
                        queue.notifyAll();
                    }
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    synchronized (queue) {
                        if (closed) {
                            throw new IOException("pipe closed");
                        }
                        for (int i = 0; i < len; i++) {
                            queue.addLast(b[off + i]);
                        }
                        queue.notifyAll();
                    }
                }

                @Override
                public void close() {
                    BytePipe.this.close();
                }
            };
        }

        void close() {
            synchronized (queue) {
                closed = true;
                queue.notifyAll();
            }
        }
    }

    @Test(timeout = 10000)
    public void highPriorityControlAndButtonUpSurviveFullWriteQueue() throws Exception {
        ByteBuffer ring = allocateRing(GEN_1);
        UmlShmDisplayChannel.ByteBufferShmRegion region =
                new UmlShmDisplayChannel.ByteBufferShmRegion(ring);
        CountDownLatch releaseWriter = new CountDownLatch(1);
        CountDownLatch writerBlocked = new CountDownLatch(1);
        java.util.List<byte[]> written = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        BytePipe guestToHost = new BytePipe();

        // After handshake + initial connect frames, block writer on the very first input write so the 512-entry writeQueue fills.
        OutputStream blockingHostToGuest = new OutputStream() {
            private final java.io.ByteArrayOutputStream handshakeBuf = new java.io.ByteArrayOutputStream();
            private boolean handshakeDone = false;
            private int postHandshakeWrites = 0;

            @Override
            public void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                if (!handshakeDone) {
                    handshakeBuf.write(b, off, len);
                    if (handshakeBuf.toString(StandardCharsets.US_ASCII).contains("\n")) {
                        handshakeDone = true;
                        guestToHost.output().write("ORCHESTELLA/DISPLAY-SHM READY 1\n".getBytes(StandardCharsets.US_ASCII));
                        guestToHost.output().flush();
                    }
                    return;
                }
                postHandshakeWrites++;
                // Skip initial SET_GENERATION + REQUEST_FULL_FRAME sent synchronously inside connect().
                if (postHandshakeWrites >= 3 && writerBlocked.getCount() > 0) {
                    writerBlocked.countDown();
                    try {
                        releaseWriter.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted", interrupted);
                    }
                }
                byte[] copy = new byte[len];
                System.arraycopy(b, off, copy, 0, len);
                written.add(copy);
            }
        };

        UmlShmDisplayChannel channel = new UmlShmDisplayChannel(
                () -> new RfbDisplayChannel.Streams(
                        guestToHost.input(), blockingHostToGuest, guestToHost::close),
                () -> region,
                TOKEN,
                GEN_1);
        try {
            assertTrue(channel.connect());
            // First input event blocks writer thread so subsequent events fill the 512-entry writeQueue.
            assertTrue(channel.sendInputEvent(new PointerEvent(
                    PointerEvent.Action.BUTTON_DOWN, 10, 10, 0, 0, PointerEvent.BUTTON_LEFT, 0L)));
            assertTrue(writerBlocked.await(3, TimeUnit.SECONDS));

            for (int i = 0; i < 600; i++) {
                channel.sendInputEvent(new PointerEvent(
                        PointerEvent.Action.MOVE, i, i, 0, 0, PointerEvent.BUTTON_NONE, 0L));
            }
            // High-priority generation update and BUTTON_UP must evict stale moves and survive.
            channel.updateExpectedGeneration(GEN_2);
            assertTrue(channel.sendInputEvent(new PointerEvent(
                    PointerEvent.Action.BUTTON_UP, 10, 10, 0, 0, PointerEvent.BUTTON_LEFT, 0L)));

            releaseWriter.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            boolean sawGen2 = false;
            boolean sawZeroMask = false;
            while (System.nanoTime() < deadline && (!sawGen2 || !sawZeroMask)) {
                synchronized (written) {
                    for (byte[] chunk : written) {
                        if (chunk.length >= 36 && (chunk[0] & 0xFF) == UmlShmDisplayChannel.MSG_SET_GENERATION) {
                            String gen = new String(chunk, 4, 32, StandardCharsets.US_ASCII);
                            if (GEN_2.equals(gen)) {
                                sawGen2 = true;
                            }
                        }
                        if (chunk.length == 16 && (chunk[0] & 0xFF) == UmlShmDisplayChannel.MSG_INPUT_POINTER_ABS) {
                            int mask = ByteBuffer.wrap(chunk, 12, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                            if (mask == 0) {
                                sawZeroMask = true;
                            }
                        }
                    }
                }
                Thread.sleep(10);
            }
            assertTrue("SET_GENERATION(GEN_2) must not be dropped when writeQueue is full", sawGen2);
            assertTrue("BUTTON_UP (mask=0) must not be dropped when writeQueue is full", sawZeroMask);
        } finally {
            releaseWriter.countDown();
            channel.close();
            guestToHost.close();
        }
    }

    @Test(timeout = 5000)
    public void parsesAndValidatesLayersFrameLinesAndClampsAlpha() {
        UmlShmDisplayChannel.SceneLayersFrame parsed =
                UmlShmDisplayChannel.parseLayersFrameLine(
                        "ORCHESTELLA/LAYERS FRAME {\"generation\":42,\"layers\":["
                                + "{\"surface_id\":7,\"z_order\":2,\"x\":10,\"y\":20,"
                                + "\"w\":800,\"h\":600,\"crop_x\":1,\"crop_y\":2,"
                                + "\"crop_w\":798,\"crop_h\":596,\"transform\":3,"
                                + "\"alpha\":1.5,\"visible\":true},"
                                + "{\"surface_id\":8,\"z_order\":1,\"visible\":false}]}");
        assertEquals(42L, parsed.generation());
        assertEquals(2, parsed.layers().size());
        UmlShmDisplayChannel.LayerMetadata first = parsed.layers().get(0);
        assertEquals(7L, first.surfaceId());
        assertEquals(2, first.zOrder());
        assertEquals(10, first.x());
        assertEquals(20, first.y());
        assertEquals(800, first.width());
        assertEquals(600, first.height());
        assertEquals(1, first.cropX());
        assertEquals(2, first.cropY());
        assertEquals(798, first.cropWidth());
        assertEquals(596, first.cropHeight());
        assertEquals(3, first.transform());
        assertEquals(1.0f, first.alpha(), 0.0001f);
        assertTrue(first.visible());

        UmlShmDisplayChannel.LayerMetadata second = parsed.layers().get(1);
        assertEquals(8L, second.surfaceId());
        assertEquals(1, second.zOrder());
        assertFalse(second.visible());

        StringBuilder tooMany = new StringBuilder("ORCHESTELLA/LAYERS FRAME {\"generation\":1,\"layers\":[");
        for (int i = 0; i <= UmlShmDisplayChannel.MAX_LAYERS_PER_FRAME; i++) {
            if (i > 0) {
                tooMany.append(',');
            }
            tooMany.append("{\"surface_id\":").append(i + 1).append('}');
        }
        tooMany.append("]}");
        boolean rejected = false;
        try {
            UmlShmDisplayChannel.parseLayersFrameLine(tooMany.toString());
        } catch (IllegalArgumentException expected) {
            rejected = true;
        }
        assertTrue("layer count > MAX_LAYERS_PER_FRAME must be rejected", rejected);

        // 64-bit (pid << 32) | seq surface_id is valid; surface_id == 0 is rejected.
        long pidSurfaceId = (1234L << 32) | 5L;
        UmlShmDisplayChannel.SceneLayersFrame wide = UmlShmDisplayChannel.parseLayersFrameLine(
                "ORCHESTELLA/LAYERS FRAME {\"generation\":2,\"layers\":[{\"surface_id\":"
                        + pidSurfaceId + ",\"z_order\":1}]}");
        assertEquals(pidSurfaceId, wide.layers().get(0).surfaceId());
        boolean zeroRejected = false;
        try {
            UmlShmDisplayChannel.parseLayersFrameLine(
                    "ORCHESTELLA/LAYERS FRAME {\"generation\":2,\"layers\":[{\"surface_id\":0}]}");
        } catch (IllegalArgumentException expected) {
            zeroRejected = true;
        }
        assertTrue("surface_id == 0 must be rejected", zeroRejected);
    }

    @Test(timeout = 5000)
    public void layersClientAuthenticatesAndDeliversSceneUpdates() throws Exception {
        BytePipe hostToClient = new BytePipe();
        BytePipe clientToHost = new BytePipe();
        BlockingQueue<UmlShmDisplayChannel.SceneLayersFrame> received = new LinkedBlockingQueue<>();
        CountDownLatch handshakeSeen = new CountDownLatch(1);
        AtomicBoolean authOk = new AtomicBoolean(false);

        Thread mockRelay = new Thread(() -> {
            try {
                byte[] lineBuf = new byte[512];
                int len = 0;
                InputStream in = clientToHost.input();
                while (len < lineBuf.length) {
                    int b = in.read();
                    if (b < 0 || b == '\n') {
                        break;
                    }
                    lineBuf[len++] = (byte) b;
                }
                String preamble = new String(lineBuf, 0, len, StandardCharsets.US_ASCII);
                authOk.set((UmlShmDisplayChannel.LAYERS_PREAMBLE_PREFIX + TOKEN).equals(preamble));
                handshakeSeen.countDown();
                OutputStream out = hostToClient.output();
                out.write((UmlShmDisplayChannel.LAYERS_READY_LINE + "\n")
                        .getBytes(StandardCharsets.US_ASCII));
                out.write(("ORCHESTELLA/LAYERS FRAME {\"generation\":9,\"layers\":[{\"surface_id\":55,"
                        + "\"z_order\":1,\"x\":4,\"y\":8,\"w\":640,\"h\":480,\"alpha\":0.75,\"visible\":true}]}\n")
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
            } catch (IOException ignored) {
            }
        }, "mock-layers-relay");
        mockRelay.setDaemon(true);
        mockRelay.start();

        try (UmlShmDisplayChannel.LayersClient client =
                new UmlShmDisplayChannel.LayersClient(
                        () -> new RfbDisplayChannel.Streams(
                                hostToClient.input(),
                                clientToHost.output(),
                                () -> {
                                    hostToClient.close();
                                    clientToHost.close();
                                }),
                        TOKEN,
                        received::offer)) {
            assertTrue(client.connect());
            assertTrue(handshakeSeen.await(2, TimeUnit.SECONDS));
            assertTrue(authOk.get());
            UmlShmDisplayChannel.SceneLayersFrame frame = received.poll(2, TimeUnit.SECONDS);
            assertNotNull(frame);
            assertEquals(9L, frame.generation());
            assertEquals(1, frame.layers().size());
            assertEquals(55L, frame.layers().get(0).surfaceId());
            assertEquals(0.75f, frame.layers().get(0).alpha(), 0.001f);
        } finally {
            hostToClient.close();
            clientToHost.close();
        }
    }

    @Test(timeout = 5000)
    public void readerRecoversFrameOnSocketTimeoutAndPreservesPartialNotifyOffset() throws Exception {
        ByteBuffer backing = allocateRing(GEN_1);
        UmlShmDisplayChannel.ByteBufferShmRegion region =
                new UmlShmDisplayChannel.ByteBufferShmRegion(backing);
        byte[] pixels1 = new byte[4 * 2 * 4];
        byte[] pixels2 = new byte[4 * 2 * 4];

        BytePipe clientToHost = new BytePipe();
        CountDownLatch timeoutTriggered = new CountDownLatch(1);
        CountDownLatch partialReadDone = new CountDownLatch(1);
        AtomicBoolean emitNextNotify = new AtomicBoolean(false);
        byte[] notify2 = new byte[UmlShmDisplayChannel.NOTIFY_FRAME_BYTES];
        notify2[0] = (byte) UmlShmDisplayChannel.NOTIFY_FRAME;
        notify2[1] = 1;
        notify2[8] = 2;

        InputStream flakyIn = new InputStream() {
            private int phase;
            private int secondPos;
            private final byte[] readyBytes =
                    (UmlShmDisplayChannel.READY_LINE + "\n").getBytes(StandardCharsets.US_ASCII);
            private int readyPos;

            @Override
            public int read() throws IOException {
                if (readyPos < readyBytes.length) {
                    return readyBytes[readyPos++] & 0xFF;
                }
                return -1;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (phase == 0) {
                    phase = 1;
                    int take = Math.min(5, len);
                    System.arraycopy(notify2, 0, b, off, take);
                    secondPos = take;
                    return take;
                }
                if (phase == 1) {
                    partialReadDone.countDown();
                    if (!emitNextNotify.get()) {
                        try {
                            Thread.sleep(10L);
                        } catch (InterruptedException stop) {
                            return -1;
                        }
                        timeoutTriggered.countDown();
                        throw new java.net.SocketTimeoutException("simulated stalled wakeup");
                    }
                    phase = 2;
                }
                if (secondPos < notify2.length) {
                    int take = Math.min(notify2.length - secondPos, len);
                    System.arraycopy(notify2, secondPos, b, off, take);
                    secondPos += take;
                    return take;
                }
                try {
                    Thread.sleep(100L);
                } catch (InterruptedException stop) {
                    return -1;
                }
                return -1;
            }
        };

        BlockingQueue<Long> seqs = new LinkedBlockingQueue<>();
        AtomicLong recoveryCountAtFrame1 = new AtomicLong(-1L);
        try (UmlShmDisplayChannel channel = new UmlShmDisplayChannel(
                () -> new RfbDisplayChannel.Streams(flakyIn, clientToHost.output(), clientToHost::close),
                () -> region,
                TOKEN,
                GEN_1)) {
            channel.registerFrameListener(frame -> {
                if (frame.frameId() == 1L) {
                    recoveryCountAtFrame1.compareAndSet(-1L, channel.timeoutRecoveryFrames());
                }
                seqs.offer(frame.frameId());
            });
            assertTrue(channel.connect());
            assertTrue(partialReadDone.await(2, TimeUnit.SECONDS));
            assertTrue(timeoutTriggered.await(2, TimeUnit.SECONDS));
            // Publish frame 1 into mmap without sending any TCP notify; next timeout must recover it.
            publishFrame(backing, 0, 2L, 1L, 1000L, 4, 2, 16, 0, 0, 4, 2, true, pixels1);
            Long seq1 = seqs.poll(2, TimeUnit.SECONDS);
            assertEquals(Long.valueOf(1L), seq1);
            assertTrue(recoveryCountAtFrame1.get() >= 1L);
            assertTrue(channel.timeoutRecoveryFrames() >= 1L);

            // Now publish frame 2 and release the remaining 11 bytes of the partial notify frame.
            publishFrame(backing, 1, 2L, 2L, 2000L, 4, 2, 16, 0, 0, 4, 2, true, pixels2);
            emitNextNotify.set(true);
            Long seq2 = seqs.poll(2, TimeUnit.SECONDS);
            assertEquals(Long.valueOf(2L), seq2);
        } finally {
            clientToHost.close();
        }
    }
}
