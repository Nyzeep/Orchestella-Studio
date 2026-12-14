package io.github.nyzeep.orchestella;

import static io.github.nyzeep.orchestella.terminal.PtyMultiplexerProtocol.*;
import static org.junit.Assert.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.BlockingQueue;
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

    @Before public void setUp() throws IOException {
        PipedInputStream input = new PipedInputStream(16384);
        guest = new PipedOutputStream(input);
        hub = new TerminalPtyHub(input, new ByteArrayOutputStream() {
            @Override public void flush() {
                host.add(toByteArray());
                reset();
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
}
