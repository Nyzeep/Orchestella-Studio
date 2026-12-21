package io.github.nyzeep.orchestella;

import static io.github.nyzeep.orchestella.terminal.PtyMultiplexerProtocol.*;
import static org.junit.Assert.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class TerminalPtyHubTest {
    private TerminalPtyHub hub;
    private PipedOutputStream guest;
    private final BlockingQueue<byte[]> host = new LinkedBlockingQueue<>();
    private volatile CountDownLatch writerGate;

    @Before public void setUp() throws IOException {
        PipedInputStream input = new PipedInputStream(16384);
        guest = new PipedOutputStream(input);
        hub = new TerminalPtyHub(input, new ByteArrayOutputStream() {
            @Override public void flush() throws IOException {
                host.add(toByteArray());
                reset();
                CountDownLatch gate = writerGate;
                if (gate != null) {
                    try {
                        gate.await();
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                        throw new IOException(stopped);
                    }
                }
            }
        }, () -> { guest.close(); input.close(); });
    }
    @After public void cleanUp() { hub.close(); }

    private void receive(byte[] frame) throws IOException {
        guest.write(frame);
        guest.flush();
    }

    private void announce() throws Exception {
        assertFalse(hub.available());
        receive(encodeFrame((byte)5, "orchestella-pty1", new byte[0]));
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!hub.available() && System.nanoTime() < limit) Thread.sleep(5);
        assertTrue(hub.available());
    }

    private PtyFrame expect(byte type) throws Exception {
        byte[] frame = host.poll(2, TimeUnit.SECONDS);
        assertNotNull(frame);
        PtyFrame result = decodeFrame(frame);
        assertEquals(type, result.type());
        return result;
    }

    private FutureTask<ExecutionSession> request() {
        FutureTask<ExecutionSession> open = new FutureTask<>(() -> hub.open(80, 24));
        new Thread(open).start();
        return open;
    }

    @Test(timeout=6000) public void alreadyOpenMenuObservesHandshakeAndDisconnectButNotAfterDetach() throws Exception {
        BlockingQueue<Boolean> states = new LinkedBlockingQueue<>();
        Runnable detached = () -> states.offer(false);
        hub.observeAvailability(detached);
        hub.stopObservingAvailability(detached);
        hub.observeAvailability(() -> states.offer(hub.available()));
        announce();
        assertEquals(Boolean.TRUE, states.poll(2, TimeUnit.SECONDS));
        hub.close();
        assertEquals(Boolean.FALSE, states.poll(2, TimeUnit.SECONDS));
        assertTrue(states.isEmpty());
    }

    @Test(timeout=6000) public void ackBeforePublicationAndIndependentInputOutputResizeAndEof() throws Exception {
        announce();
        var first = request();
        String a = expect(FRAME_TYPE_CREATE).sessionId();
        assertFalse(first.isDone());
        receive(encodeFrame(FRAME_TYPE_CREATE, a, null));
        ExecutionSession tabA = first.get(2, TimeUnit.SECONDS);
        var second = request();
        String b = expect(FRAME_TYPE_CREATE).sessionId();
        assertNotEquals(a, b);
        receive(encodeFrame(FRAME_TYPE_CREATE, b, null));
        ExecutionSession tabB = second.get(2, TimeUnit.SECONDS);
        receive(encodeDataFrame(b, "你好"));
        receive(encodeDataFrame(a, "A"));
        byte[] hello = new byte[6];
        assertEquals(6, tabB.terminalOutput().read(hello));
        assertEquals("你好", new String(hello, StandardCharsets.UTF_8));
        assertEquals('A', tabA.terminalOutput().read());
        tabB.terminalInput().write("B".getBytes(StandardCharsets.UTF_8));
        var input = expect(FRAME_TYPE_DATA);
        assertEquals(b, input.sessionId());
        assertEquals("B", input.payloadAsString());
        assertTrue(tabA.resizeTerminalHost(43, 21));
        var resize = expect(FRAME_TYPE_RESIZE);
        assertEquals(a, resize.sessionId());
        assertEquals(43, resize.resizeColumns());
        assertEquals(21, resize.resizeRows());
        tabA.close();
        assertEquals(a, expect(FRAME_TYPE_CLOSE).sessionId());
        assertThrows(IOException.class, () -> tabA.terminalInput().write('X'));
        receive(encodeDataFrame(a, "stale"));
        receive(encodeDataFrame(b, "b"));
        receive(encodeCloseFrame(b));
        assertEquals('b', tabB.terminalOutput().read());
        assertEquals(-1, tabB.terminalOutput().read());
        assertEquals(-1, tabA.terminalOutput().read());
        assertTrue(hub.available());
    }

    @Test(timeout=5000) public void timeoutCancelsGuestOpenAndLateAckCannotReclaimTheNextId() throws Exception {
        assertThrows(IOException.class, () -> hub.open(80, 24));
        announce();
        assertThrows(IOException.class, () -> hub.open(80, 24, 25));
        String old = expect(FRAME_TYPE_CREATE).sessionId();
        assertEquals(old, expect(FRAME_TYPE_CLOSE).sessionId());
        receive(encodeFrame(FRAME_TYPE_CREATE, old, null));
        receive(encodeDataFrame(old, "late"));
        var retry = request();
        String fresh = expect(FRAME_TYPE_CREATE).sessionId();
        assertNotEquals(old, fresh);
        receive(encodeFrame(FRAME_TYPE_CREATE, fresh, null));
        receive(encodeDataFrame(fresh, "Y"));
        assertEquals('Y', retry.get().terminalOutput().read());
    }

    @Test(timeout=5000) public void partialAndMalformedFramesCannotRebindOtherSession() throws Exception {
        announce();
        var request = request();
        String key = expect(FRAME_TYPE_CREATE).sessionId();
        byte[] ack = encodeFrame(FRAME_TYPE_CREATE, key, null);
        receive(Arrays.copyOfRange(ack, 0, 3));
        receive(Arrays.copyOfRange(ack, 3, ack.length));
        ExecutionSession child = request.get();
        byte[] invalid = encodeDataFrame(key, "x");
        invalid[21] = 127;
        receive(invalid);
        assertEquals(-1, child.terminalOutput().read());
        assertFalse(hub.available());
    }

    @Test(timeout=10000) public void concurrentOpensReserveTheLastSlotBeforeGuestAck() throws Exception {
        announce();
        for (int i = 0; i < 14; i++) {
            var pending = request();
            receive(encodeFrame(FRAME_TYPE_CREATE, expect(FRAME_TYPE_CREATE).sessionId(), null));
            pending.get(2, TimeUnit.SECONDS);
        }
        BlockingQueue<Boolean> availability = new LinkedBlockingQueue<>();
        hub.observeAvailability(() -> availability.add(hub.available()));
        CountDownLatch ready = new CountDownLatch(8);
        CountDownLatch start = new CountDownLatch(1);
        var requests = new ArrayList<FutureTask<ExecutionSession>>();
        for (int i = 0; i < 8; i++) {
            var open = new FutureTask<ExecutionSession>(() -> {
                ready.countDown();
                start.await();
                return hub.open(80, 24);
            });
            requests.add(open);
            new Thread(open).start();
        }
        try {
            assertTrue(ready.await(2, TimeUnit.SECONDS));
        } finally {
            start.countDown();
        }
        String id = expect(FRAME_TYPE_CREATE).sessionId();
        assertFalse(hub.available());
        assertEquals(Boolean.FALSE, availability.poll(2, TimeUnit.SECONDS));
        receive(encodeFrame(FRAME_TYPE_CREATE, id, null));
        ExecutionSession last = null;
        for (var request : requests) {
            try {
                ExecutionSession session = request.get(2, TimeUnit.SECONDS);
                assertNull("only one final slot", last);
                last = session;
            } catch (ExecutionException refused) {
                assertTrue(refused.getCause() instanceof IOException);
            }
        }
        assertNotNull(last);
        assertTrue(host.isEmpty());
        last.close();
        assertEquals(id, expect(FRAME_TYPE_CLOSE).sessionId());
        assertEquals(Boolean.TRUE, availability.poll(2, TimeUnit.SECONDS));
        assertTrue(hub.available());
        assertTrue(availability.isEmpty());
    }

    @Test(timeout=5000) public void invalidSlicesCannotSendPartialDataOrConsumeGuestBytes() throws Exception {
        announce();
        var pending = request();
        String id = expect(FRAME_TYPE_CREATE).sessionId();
        receive(encodeFrame(FRAME_TYPE_CREATE, id, null));
        ExecutionSession tab = pending.get(2, TimeUnit.SECONDS);
        byte[] data = new byte[8199];
        for (int i = 0; i < data.length; i++) data[i] = (byte) i;
        assertThrows(IndexOutOfBoundsException.class,
                () -> tab.terminalInput().write(data, 5, data.length));
        assertThrows(IndexOutOfBoundsException.class,
                () -> tab.terminalInput().write(data, 10, Integer.MAX_VALUE));
        tab.terminalInput().write(data, 2, 8195);
        byte[] expected = Arrays.copyOfRange(data, 2, 8197);
        Arrays.fill(data, (byte) 0);
        for (int i = 0; i < expected.length; i += 4096) {
            PtyFrame frame = expect(FRAME_TYPE_DATA);
            assertEquals(id, frame.sessionId());
            assertArrayEquals(Arrays.copyOfRange(expected, i, Math.min(expected.length, i + 4096)),
                    frame.payload());
        }
        receive(encodeDataFrame(id, new byte[] {(byte) 255, 0, 3}));
        receive(encodeCloseFrame(id));
        var input = tab.terminalOutput();
        assertThrows(IndexOutOfBoundsException.class, () -> input.read(data, -1, 0));
        assertEquals(255, input.read());
        assertEquals(2, input.read(data, 3, 10));
        assertEquals(0, data[3]);
        assertEquals(3, data[4]);
        assertEquals(-1, input.read());
        assertEquals(-1, input.read());
    }

    @Test(timeout=6000) public void unsentCreatesCannotConsumeReservedCloseFrames() throws Exception {
        announce();
        var pending = request();
        String id = expect(FRAME_TYPE_CREATE).sessionId();
        receive(encodeFrame(FRAME_TYPE_CREATE, id, null));
        ExecutionSession tab = pending.get(2, TimeUnit.SECONDS);
        writerGate = new CountDownLatch(1);
        try {
            tab.terminalInput().write(1);
            expect(FRAME_TYPE_DATA);
            for (int i = 0; i < 128; i++) tab.terminalInput().write(i);
            for (int i = 0; i < 20; i++) {
                assertThrows(IOException.class, () -> hub.open(80, 24, 0));
            }
            assertTrue("a full queue must not tear down the PTY transport", hub.available());
            tab.close();
        } finally {
            writerGate.countDown();
        }
        for (int i = 0; i < 128; i++) {
            assertArrayEquals(new byte[] {(byte) i}, expect(FRAME_TYPE_DATA).payload());
        }
        assertEquals(id, expect(FRAME_TYPE_CLOSE).sessionId());
        assertTrue(host.isEmpty());
    }

    @Test(timeout=8000) public void bulkWaitsForSpaceWithoutBlockingInputCloseOrCancellation() throws Exception {
        announce();
        var pending = request();
        String id = expect(FRAME_TYPE_CREATE).sessionId();
        receive(encodeFrame(FRAME_TYPE_CREATE, id, null));
        var terminal = pending.get(2, TimeUnit.SECONDS);
        var bulk = new FutureTask<>(() -> hub.openTransfer(80, 24));
        new Thread(bulk).start();
        String other = expect(FRAME_TYPE_CREATE).sessionId();
        receive(encodeFrame(FRAME_TYPE_CREATE, other, null));
        var transfer = bulk.get(2, TimeUnit.SECONDS);

        writerGate = new CountDownLatch(1);
        try {
            terminal.terminalInput().write('x');
            expect(FRAME_TYPE_DATA);
            for (int i = 0; i < 64; i++) terminal.terminalInput().write(i);
            var send = new FutureTask<>(() -> {
                transfer.terminalInput().write('A');
                return true;
            });
            Thread worker = new Thread(send);
            worker.start();
            waitForSpace(worker);
            terminal.terminalInput().write('y');
            worker.interrupt();
            assertTrue(assertThrows(ExecutionException.class,
                    () -> send.get(1, TimeUnit.SECONDS)).getCause() instanceof IOException);

            var retry = new FutureTask<>(() -> {
                transfer.terminalInput().write('B');
                return true;
            });
            worker = new Thread(retry);
            worker.start();
            waitForSpace(worker);
            terminal.close();
            writerGate.countDown();
            assertTrue(retry.get(2, TimeUnit.SECONDS));
            for (int i = 0; i < 64; i++) assertEquals(id, expect(FRAME_TYPE_DATA).sessionId());
            assertEquals("y", expect(FRAME_TYPE_DATA).payloadAsString());
            assertEquals(id, expect(FRAME_TYPE_CLOSE).sessionId());
            assertEquals("B", expect(FRAME_TYPE_DATA).payloadAsString());
            transfer.close();
            assertEquals(other, expect(FRAME_TYPE_CLOSE).sessionId());
            assertTrue(hub.available());
        } finally {
            writerGate.countDown();
        }
    }

    private static void waitForSpace(Thread worker) throws Exception {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (worker.getState() != Thread.State.WAITING && System.nanoTime() < limit) Thread.sleep(5);
        assertEquals(Thread.State.WAITING, worker.getState());
    }
}
