package io.github.nyzeep.orchestella;

import static io.github.nyzeep.orchestella.terminal.PtyMultiplexerProtocol.*;
import static org.junit.Assert.*;

import io.github.nyzeep.orchestella.WaylandAppControl.Action;
import io.github.nyzeep.orchestella.WaylandAppControl.Result;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public final class WaylandAppControlTest {
    @Test public void onlyOptedInW04UmlDesktopsExposeTheAction() {
        String qa = "io.github.nyzeep.orchestella.qa.w04";
        assertTrue(WaylandAppControl.supported(true, qa, true, true));
        assertFalse(WaylandAppControl.supported(false, qa, true, true));
        assertFalse(WaylandAppControl.supported(true, qa + "0", true, true));
        assertFalse(WaylandAppControl.supported(true, qa, false, true));
        assertFalse(WaylandAppControl.supported(true, qa, true, false));
    }

    @Test public void absentChannelEchoOrReplacedSessionCannotStartAnApp() throws Exception {
        assertEquals(Result.NO_CHANNEL, WaylandAppControl.run(null, Action.CUBE, () -> true));
        var wire = new ByteArrayOutputStream();
        assertEquals(Result.NO_CHANNEL, WaylandAppControl.exchange(
                replies("echo OEWL:READY\nOEWL:LAYERS\n"), wire, Action.CUBE, () -> true));
        var calls = new AtomicInteger();
        assertEquals(Result.NO_CHANNEL, WaylandAppControl.exchange(
                replies("OEWL:READY\n"), wire, Action.CUBE, () -> calls.incrementAndGet() == 1));
        assertEquals(Result.FAILED, WaylandAppControl.exchange(
                replies("OEWL:READY\nOEWL:PART512\n"), wire, Action.CUBE, () -> true));
        assertFalse(wire.toString("US-ASCII").contains("python3"));
    }

    @Test public void acceptsOnlyKnownReceiptsForTheRequestedAction() throws Exception {
        assertArrayEquals(new Action[]{Action.CUBE, Action.STOP, Action.FOOT}, Action.values());
        assertEquals(Result.BUSY, WaylandAppControl.decode(Action.CUBE, "BUSY"));
        assertEquals(Result.NO_LAUNCHER, WaylandAppControl.decode(Action.CUBE, "NO_LAUNCHER"));
        assertEquals(Result.NO_USER, WaylandAppControl.decode(Action.CUBE, "NO_USER"));
        assertEquals(Result.NO_CUBE, WaylandAppControl.decode(Action.CUBE, "NO_CUBE"));
        assertEquals(Result.DESKTOP, WaylandAppControl.decode(Action.CUBE, "DESKTOP"));
        assertEquals(Result.TIMEOUT, WaylandAppControl.decode(Action.CUBE, "TIMEOUT"));
        assertEquals(Result.EARLY_EXIT, WaylandAppControl.decode(Action.CUBE, "EARLY_EXIT"));
        assertEquals(Result.TERMINAL, WaylandAppControl.decode(Action.FOOT, "TERMINAL"));
        assertEquals(Result.IDLE, WaylandAppControl.decode(Action.STOP, "IDLE"));
        assertEquals(Result.STOPPED, WaylandAppControl.decode(Action.STOP, "STOPPED"));
        assertEquals(Result.FAILED, WaylandAppControl.decode(Action.STOP, "LAYERS"));
        assertEquals(Result.FAILED, WaylandAppControl.decode(Action.CUBE, "untrusted output"));
    }

    private static ByteArrayInputStream replies(String lines) {
        return new ByteArrayInputStream(lines.getBytes(StandardCharsets.US_ASCII));
    }

    @Test(timeout = 8000) public void opensAndClosesOnlyItsOwnPtyWhileAnotherTabIsLive() throws Exception {
        var frames = new LinkedBlockingQueue<PtyFrame>();
        var fromGuest = new PipedInputStream(16384);
        var guest = new PipedOutputStream(fromGuest);
        var outbound = new ByteArrayOutputStream() {
            @Override public void flush() throws IOException {
                frames.add(decodeFrame(toByteArray()));
                reset();
            }
        };
        try (var hub = new TerminalPtyHub(fromGuest, outbound, () -> { guest.close(); fromGuest.close(); })) {
            guest.write(encodeFrame((byte) 5, "orchestella-pty1", new byte[0]));
            guest.flush();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!hub.available() && System.nanoTime() < until) Thread.sleep(5);
            assertTrue(hub.available());
            var tab = new FutureTask<>(() -> hub.open(80, 24));
            new Thread(tab).start();
            String active = frames.poll(2, TimeUnit.SECONDS).sessionId();
            guest.write(encodeFrame(FRAME_TYPE_CREATE, active, new byte[0]));
            guest.flush();
            var live = tab.get(2, TimeUnit.SECONDS);
            var work = new FutureTask<>(() -> WaylandAppControl.run(hub, Action.CUBE, () -> true));
            new Thread(work).start();
            var create = frames.poll(2, TimeUnit.SECONDS);
            assertEquals(FRAME_TYPE_CREATE, create.type());
            String id = create.sessionId();
            assertNotEquals(active, id);
            guest.write(encodeFrame(FRAME_TYPE_CREATE, id, new byte[0]));
            guest.flush();
            var prepare = frames.poll(2, TimeUnit.SECONDS);
            assertEquals(id, prepare.sessionId());
            assertTrue(prepare.payloadAsString().contains("stty -echo"));
            guest.write(encodeDataFrame(id, "OEWL:READY\r\n"));
            guest.flush();
            StringBuilder request = new StringBuilder();
            int offset = 0;
            while (true) {
                var part = frames.poll(2, TimeUnit.SECONDS);
                assertEquals(id, part.sessionId());
                String payload = part.payloadAsString();
                assertTrue(payload.length() <= 1024);
                if (payload.contains("/usr/bin/python3 -IB - CUBE\nexit\n")) break;
                assertTrue(payload.endsWith("OEWL:PART" + offset + "\\n'\n"));
                request.append(payload.substring(payload.indexOf('\'') + 1, payload.lastIndexOf("'\nprintf"))
                        .replace("'\\''", "'"));
                guest.write(encodeDataFrame(id, "OEWL:PART" + offset + "\r\n"));
                guest.flush();
                offset += 512;
            }
            String program = request.toString();
            assertTrue(offset > 512);
            assertTrue(program.contains("/etc/orchestella/instance-user"));
            assertTrue(program.indexOf("os.setuid(uid)") > program.indexOf("os.setgid(gid)"));
            assertTrue(program.indexOf("os.setuid(uid)") < program.indexOf("sp.Popen("));
            assertTrue(program.contains("exec /run/orchestella/bin/wl-vk"));
            guest.write(encodeDataFrame(id, "OEWL:LAYERS\r\n"));
            guest.flush();
            assertEquals(Result.LAYERS, work.get(2, TimeUnit.SECONDS));
            var close = frames.poll(2, TimeUnit.SECONDS);
            assertEquals(FRAME_TYPE_CLOSE, close.type());
            assertEquals(id, close.sessionId());
            live.terminalInput().write('a');
            assertEquals(active, frames.poll(2, TimeUnit.SECONDS).sessionId());
            live.close();
        }
    }
}
