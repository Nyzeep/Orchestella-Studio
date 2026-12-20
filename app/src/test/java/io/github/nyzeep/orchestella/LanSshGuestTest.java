package io.github.nyzeep.orchestella;

import static io.github.nyzeep.orchestella.terminal.PtyMultiplexerProtocol.*;
import static org.junit.Assert.*;

import io.github.nyzeep.orchestella.runtime.contract.PortForwardingEngine;
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import io.github.nyzeep.orchestella.runtime.engineqemu.QemuProcessLauncher;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Exercise the real private PTY framing and lease lifecycle with no guest process or LAN traffic. */
public class LanSshGuestTest {
    private static final String HOST = "SHA256:" + "s".repeat(43);
    private static final class Engine implements PortForwardingEngine.Live {
        volatile PortForwardingRule added;
        int removals;
        boolean collision;
        @Override public boolean isRunning() { return true; }
        @Override public void refresh() {}
        @Override public boolean isApplied(PortForwardingRule rule) { return collision || added == rule; }
        @Override public void addRule(PortForwardingRule rule) { added = rule; }
        @Override public void removeRule(PortForwardingRule rule) {
            assertSame(added, rule);
            added = null;
            removals++;
        }
    }

    private final Engine engine = new Engine();
    private final CountDownLatch disconnected = new CountDownLatch(1);
    private final BlockingQueue<byte[]> host = new LinkedBlockingQueue<>();
    private final LanSshPolicy.Access access = new LanSshPolicy.Access(
            "visitor", 2222, LanSshTest.publicKey() + " comment-not-sent");
    private final QemuInstanceLauncher.Session session = new QemuInstanceLauncher.Session(
            "test-control", "test-terminal", null, new QemuProcessLauncher.ProcessHandle() {
                @Override public int waitFor() { return 0; }
                @Override public boolean waitFor(long timeout, TimeUnit unit) { return true; }
                @Override public boolean isAlive() { return true; }
                @Override public void destroy() {}
                @Override public void destroyForcibly() {}
            }, "guest-test");
    private PipedOutputStream input;
    private TerminalPtyHub hub;
    private String id;

    @Before public void attachPrivateTransport() throws Exception {
        PipedInputStream source = new PipedInputStream(16384);
        input = new PipedOutputStream(source);
        hub = new TerminalPtyHub(source, new ByteArrayOutputStream() {
            @Override public void flush() {
                host.offer(toByteArray());
                reset();
            }
        }, () -> { source.close(); input.close(); });
        session.installSecondaryForTest(hub);
        receive(encodeFrame((byte) 5, "orchestella-pty1", new byte[0]));
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!hub.available() && System.nanoTime() < until) Thread.sleep(5);
        assertTrue(hub.available());
    }

    @After public void close() { hub.close(); }

    private void receive(byte[] message) throws IOException {
        input.write(message);
        input.flush();
    }

    private PtyFrame next(byte type) throws Exception {
        var bytes = host.poll(3, TimeUnit.SECONDS);
        assertNotNull(bytes);
        var message = decodeFrame(bytes);
        assertEquals(type, message.type());
        if (id != null) assertEquals(id, message.sessionId());
        return message;
    }

    private FutureTask<LanSshGuest> begin() throws Exception {
        return begin("# synthetic script");
    }

    private FutureTask<LanSshGuest> begin(String asset) throws Exception {
        var pending = new FutureTask<>(() -> LanSshGuest.open(
                session, engine, access, asset, disconnected::countDown));
        Thread thread = new Thread(pending, "synthetic-guest");
        thread.setDaemon(true);
        thread.start();
        id = next(FRAME_TYPE_CREATE).sessionId();
        receive(encodeFrame(FRAME_TYPE_CREATE, id, null));
        String setup = next(FRAME_TYPE_DATA).payloadAsString();
        assertTrue(setup.contains("stty -echo"));
        assertFalse(setup.contains(access.encodedKey));
        assertFalse(setup.contains("ORCHSSH:PREPARED"));
        assertNull(engine.added);
        receive(encodeDataFrame(id, setup + "\r\nORCHSSH:PREPARED\r\n"));
        String script = next(FRAME_TYPE_DATA).payloadAsString();
        assertTrue(script.startsWith("set -- visitor " + access.encodedKey + " "
                + NetworkGatewayDaemon.GUEST_IP + " "));
        assertFalse(script.contains("comment-not-sent"));
        if (asset.contains("# ORCHSSH_STAGE")) {
            assertTrue(script.contains("ORCHSSH:STAGED:0"));
            assertFalse(script.contains("# synthetic script"));
            assertTrue(host.isEmpty());
            receive(encodeDataFrame(id, "ORCHSSH:STAGED:0\r\n"));
            script = next(FRAME_TYPE_DATA).payloadAsString();
        }
        assertTrue(script.endsWith("# synthetic script\n"));
        assertNull(engine.added);
        return pending;
    }

    @Test(timeout=10000) public void stopRevokesOnlyThisEphemeralForwardAndDoesNotTouchPrimary() throws Exception {
        var pending = begin("# first\n# ORCHSSH_STAGE\n# synthetic script");
        receive(encodeDataFrame(id, "ORCHSSH:HOST:" + HOST + "\r\n"));
        var guest = pending.get(3, TimeUnit.SECONDS);
        assertTrue(guest.alive());
        assertTrue(guest.renew());
        assertEquals("ORCHSSH:ALIVE\n", next(FRAME_TYPE_DATA).payloadAsString());
        assertEquals(HOST, guest.fingerprint());
        assertEquals(PortForwardingRule.LOOPBACK_ADDRESS, engine.added.bindAddress());
        assertEquals(guest.localPort(), engine.added.hostPort());
        assertTrue(engine.added.guestPort() >= 20000 && engine.added.guestPort() < 60000);
        var stopping = new FutureTask<Void>(() -> { guest.close(); return null; });
        new Thread(stopping).start();
        assertEquals("ORCHSSH:STOP\n", next(FRAME_TYPE_DATA).payloadAsString());
        receive(encodeCloseFrame(id));
        stopping.get(3, TimeUnit.SECONDS);
        guest.close();
        assertFalse(guest.alive());
        assertFalse(guest.renew());
        assertNull(engine.added);
        assertEquals(1, engine.removals);
        assertEquals(1, disconnected.getCount());
    }

    @Test(timeout=10000) public void deniedGuestAccountsNeverGetAForward() throws Exception {
        var pending = begin();
        receive(encodeDataFrame(id, "ORCHSSH:ERROR:privileged\r\n"));
        var failed = assertThrows(ExecutionException.class, () -> pending.get(3, TimeUnit.SECONDS));
        assertTrue(failed.getCause().getMessage().contains("sudo"));
        next(FRAME_TYPE_CLOSE);
        assertNull(engine.added);
        assertEquals(0, engine.removals);
    }

    private void prerequisiteDoesNotGrantForward(String reason) throws Exception {
        var pending = begin();
        receive(encodeDataFrame(id, "ORCHSSH:ERROR:" + reason + "\r\n"));
        var failed = assertThrows(ExecutionException.class, () -> pending.get(3, TimeUnit.SECONDS));
        assertTrue(failed.getCause() instanceof LanSshGuest.PrerequisiteException);
        assertEquals(reason, ((LanSshGuest.PrerequisiteException) failed.getCause()).reason);
        next(FRAME_TYPE_CLOSE);
        assertNull(engine.added);
        assertEquals(0, engine.removals);
    }

    @Test(timeout=10000) public void missingServerKeepsItsReasonWithoutGranting() throws Exception {
        prerequisiteDoesNotGrantForward("server");
    }

    @Test(timeout=10000) public void dockerAdminCannotReceiveAnSshForward() throws Exception {
        prerequisiteDoesNotGrantForward("docker");
    }

    @Test(timeout=10000) public void missingHostKeyKeepsItsReasonWithoutGranting() throws Exception {
        prerequisiteDoesNotGrantForward("hostkey");
    }

    @Test(timeout=10000) public void otherServicePrerequisiteKeepsGeneralReasonWithoutGranting() throws Exception {
        prerequisiteDoesNotGrantForward("service");
    }

    @Test(timeout=10000) public void preexistingPortIsNeitherAdoptedNorRemoved() throws Exception {
        engine.collision = true;
        var pending = begin();
        receive(encodeDataFrame(id, "ORCHSSH:HOST:" + HOST + "\r\n"));
        assertEquals("ORCHSSH:STOP\n", next(FRAME_TYPE_DATA).payloadAsString());
        receive(encodeCloseFrame(id));
        var failed = assertThrows(ExecutionException.class, () -> pending.get(3, TimeUnit.SECONDS));
        assertTrue(failed.getCause().getMessage().contains("端口冲突"));
        assertNull(engine.added);
        assertEquals(0, engine.removals);
    }

    @Test(timeout=10000) public void channelDeathRevokesWithoutReconnectingToAnotherTerminal() throws Exception {
        var pending = begin();
        receive(encodeDataFrame(id, "ORCHSSH:HOST:" + HOST + "\r\n"));
        try (var guest = pending.get(3, TimeUnit.SECONDS)) {
            receive(encodeCloseFrame(id));
            assertTrue(disconnected.await(2, TimeUnit.SECONDS));
            assertFalse(guest.alive());
            assertTrue(host.isEmpty());
        }
        assertEquals(1, engine.removals);
    }
}
