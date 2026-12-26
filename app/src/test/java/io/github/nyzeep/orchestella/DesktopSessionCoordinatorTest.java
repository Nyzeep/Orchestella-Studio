package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuRuntimeReceipt;
import io.github.nyzeep.orchestella.runtime.contract.BridgeClient;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * G-03: the desktop launch negotiation state machine must behave exactly like the
 * pre-split activity — desktopLaunch → STATUS polling → applyDesktopEvidence →
 * displayMode — with the displayGeneration/isCurrentDisplay guard semantics intact.
 *
 * <p>Robolectric runner: the coordinator parses guest STATUS payloads with
 * {@code org.json.JSONObject}, which the plain JVM android.jar stub does not carry.
 * The control client itself is a real {@link BridgeClient} over scripted reply lines,
 * so result classification and the outbound request stream stay production-faithful.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public final class DesktopSessionCoordinatorTest {

    /** Canonical synthetic token (same shape discipline as QemuReadinessProbeTest). */
    private static final String TOKEN =
            "0123abcd" + "4567ef01" + "2345abcd" + "6789ef01"
                    + "0123abcd" + "4567ef01" + "2345abcd" + "6789ef01";

    private static final String GENERATION_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String GENERATION_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

    private static final String INSTANCE_ID = "coordinator-test-inst";

    /**
     * Unique registry id per test: the session pool refuses a second owner while the
     * previous runtime "may still be alive", and a fake session never confirms a stop,
     * so each test claims its own id instead.
     */
    private final String instanceId = INSTANCE_ID + "-" + IDS.incrementAndGet();
    private static final java.util.concurrent.atomic.AtomicInteger IDS =
            new java.util.concurrent.atomic.AtomicInteger();

    // ---------------------------------------------------------------- fakes

    /** Records the guard's host-liveness inputs. */
    private static final class FakeHost implements DesktopSessionCoordinator.Host {
        boolean finishing;
        boolean destroyed;

        @Override public boolean isFinishing() {
            return finishing;
        }

        @Override public boolean isDestroyed() {
            return destroyed;
        }
    }

    /** ExecutionSession fake: only the display paths the coordinator touches are live. */
    private static final class FakeSession implements ExecutionSession {
        DisplayChannel channel;
        BridgeClient client;
        boolean reconnectReturnValue = true;
        boolean canUpdateCaptureOnLiveStream;
        boolean requiresVerifiedCaptureGeneration;
        boolean quiesceReturnValue;
        int quiesceCalls;
        long desktopTransportEpoch;
        final List<boolean[]> reconnectCalls = new ArrayList<>();
        final List<Boolean> desktopFeatureReadyCalls = new ArrayList<>();
        final List<Boolean> desktopAudioReadyCalls = new ArrayList<>();
        final List<UmlGpuRuntimeReceipt> gpuReceipts = new ArrayList<>();
        UmlGpuCapabilityEvaluator.RuntimeVerdict gpuVerdict;

        @Override public int waitFor() {
            return 0;
        }

        @Override public OutputStream terminalInput() {
            return new ByteArrayOutputStream();
        }

        @Override public InputStream terminalOutput() {
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override public OutputStream controlInput() {
            return new ByteArrayOutputStream();
        }

        @Override public InputStream controlOutput() {
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override public void close() {
        }

        @Override public DisplayChannel displayChannel() {
            return channel;
        }

        @Override public BridgeClient bridgeClient() {
            return client;
        }

        @Override public boolean reconnectDisplay(boolean keyboard, boolean unicodeText, boolean pointer) {
            reconnectCalls.add(new boolean[] {keyboard, unicodeText, pointer});
            return reconnectReturnValue;
        }

        @Override public long desktopTransportEpoch() {
            return desktopTransportEpoch;
        }

        @Override public boolean canUpdateCaptureOnLiveStream() {
            return canUpdateCaptureOnLiveStream;
        }

        @Override public boolean quiesceDisplayStreamForResize() {
            quiesceCalls++;
            if (quiesceReturnValue && channel instanceof FakeChannel fake) {
                fake.connected = false;
            }
            return quiesceReturnValue;
        }

        @Override public boolean requiresVerifiedCaptureGeneration() {
            return requiresVerifiedCaptureGeneration;
        }

        @Override public void markDesktopFeatureReady(boolean ready) {
            desktopFeatureReadyCalls.add(ready);
        }

        @Override public void observeDesktopAudioRelay(boolean ready) {
            desktopAudioReadyCalls.add(ready);
        }

        @Override public void updateUmlGpuRuntimeReceipt(UmlGpuRuntimeReceipt receipt) {
            gpuReceipts.add(receipt);
            gpuVerdict = UmlGpuCapabilityEvaluator.evaluateRuntime(null, true, receipt);
        }

        @Override public UmlGpuCapabilityEvaluator.RuntimeVerdict umlGpuRuntimeVerdict() {
            return gpuVerdict;
        }
    }

    /** Channel fake whose connection state the negotiation probes. */
    private static final class FakeChannel implements DisplayChannel {
        boolean connected;

        @Override public ConnectionState state() {
            return connected ? ConnectionState.CONNECTED : ConnectionState.DISCONNECTED;
        }

        @Override public void addStateListener(StateListener listener) {
        }

        @Override public void removeStateListener(StateListener listener) {
        }

        @Override public void registerFrameListener(FrameListener listener) {
        }

        @Override public void unregisterFrameListener(FrameListener listener) {
        }

        @Override public boolean sendInputEvent(io.github.nyzeep.orchestella.runtime.contract.InputEvent event) {
            return true;
        }

        @Override public void close() {
        }
    }

    /** Failure sink recording the (target, client, lifecycle, message) tuple verbatim. */
    private static final class RecordingFailureSink implements DesktopSessionCoordinator.NegotiationFailureSink {
        ExecutionSession target;
        DesktopControlClient client;
        long lifecycle = -1;
        String message;

        @Override public void onNegotiationFailed(ExecutionSession target, DesktopControlClient client,
                long lifecycle, String message) {
            this.target = target;
            this.client = client;
            this.lifecycle = lifecycle;
            this.message = message;
        }
    }

    /**
     * Direct executor for confirm dispatch; optionally rejects submissions to exercise
     * the shutdown race path.
     */
    private static final class DirectExecutor implements java.util.concurrent.ScheduledExecutorService {
        boolean rejectSubmissions;
        boolean deferExecutions;
        boolean deferTimers;
        final List<Runnable> timers = new ArrayList<>();
        final List<Runnable> deferredCommands = new ArrayList<>();

        private void checkReject() {
            if (rejectSubmissions) throw new RejectedExecutionException("executor already shut down");
        }

        @Override public void execute(Runnable command) {
            checkReject();
            if (deferExecutions) {
                deferredCommands.add(command);
            } else {
                command.run();
            }
        }

        @Override public java.util.concurrent.ScheduledFuture<?> schedule(Runnable command, long delay,
                TimeUnit unit) {
            checkReject();
            if (deferTimers) timers.add(command);
            else command.run();
            return null;
        }

        @Override public <V> java.util.concurrent.ScheduledFuture<V> schedule(
                java.util.concurrent.Callable<V> callable, long delay, TimeUnit unit) {
            checkReject();
            try {
                callable.call();
            } catch (Exception failure) {
                throw new RuntimeException(failure);
            }
            return null;
        }

        @Override public java.util.concurrent.ScheduledFuture<?> scheduleAtFixedRate(Runnable command,
                long initialDelay, long period, TimeUnit unit) {
            throw new UnsupportedOperationException("not used by the coordinator tests");
        }

        @Override public java.util.concurrent.ScheduledFuture<?> scheduleWithFixedDelay(Runnable command,
                long initialDelay, long delay, TimeUnit unit) {
            throw new UnsupportedOperationException("not used by the coordinator tests");
        }

        @Override public void shutdown() {
        }

        @Override public List<Runnable> shutdownNow() {
            return List.of();
        }

        @Override public boolean isShutdown() {
            return false;
        }

        @Override public boolean isTerminated() {
            return false;
        }

        @Override public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }

        @Override public <T> java.util.concurrent.Future<T> submit(java.util.concurrent.Callable<T> task) {
            throw new UnsupportedOperationException();
        }

        @Override public <T> java.util.concurrent.Future<T> submit(Runnable task, T result) {
            throw new UnsupportedOperationException();
        }

        @Override public java.util.concurrent.Future<?> submit(Runnable task) {
            throw new UnsupportedOperationException();
        }

        @Override public <T> List<java.util.concurrent.Future<T>> invokeAll(
                java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks) {
            throw new UnsupportedOperationException();
        }

        @Override public <T> List<java.util.concurrent.Future<T>> invokeAll(
                java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks, long timeout,
                TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override public <T> T invokeAny(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks) {
            throw new UnsupportedOperationException();
        }

        @Override public <T> T invokeAny(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks,
                long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }
    }

    // ---------------------------------------------------------------- builders

    /** Scripted reply client: each exchange consumes its reply line synchronously (no pump). */
    private static final class ScriptedClient {
        final BridgeClient client;
        private final ByteArrayOutputStream outbound = new ByteArrayOutputStream();

        ScriptedClient(String... replies) {
            StringBuilder script = new StringBuilder("ORCHESTELLA/READY 1\n");
            for (String reply : replies) {
                script.append(reply).append('\n');
            }
            this.client = new BridgeClient(
                    new ByteArrayInputStream(script.toString().getBytes(StandardCharsets.US_ASCII)),
                    outbound);
        }

        String requests() {
            return outbound.toString(StandardCharsets.US_ASCII);
        }
    }

    private static String evidencePayload(String generation, String state) {
        return "{\"state\":\"" + state + "\",\"generation\":\"" + generation
                + "\",\"capture_generation\":\"" + generation + "\",\"capture_width\":1920,\"capture_height\":1080,"
                + "\"input\":{\"keyboard\":true,\"unicodeText\":false,\"pointer\":true}}";
    }

    private FakeSession registeredSession() throws java.io.IOException {
        FakeSession session = new FakeSession();
        ExecutionSessionRegistry.register(instanceId, session);
        return session;
    }

    @After
    public void releaseRegistryEntry() {
        ExecutionSessionRegistry.unregister(instanceId);
    }

    private DesktopSessionCoordinator coordinator(FakeSession session, FakeHost host,
            RecordingFailureSink sink, java.util.concurrent.ScheduledExecutorService executor) {
        return new DesktopSessionCoordinator(session, instanceId, session.channel, 2560, 1440, 1.25, host,
                sink, executor);
    }

    // ---------------------------------------------------------------- negotiation

    @Test
    public void negotiationRunsLaunchStatusEvidenceThenDisplayMode() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        session.channel = channel;
        ScriptedClient client = new ScriptedClient(
                "ORCHESTELLA/OK display",
                "ORCHESTELLA/OK features " + evidencePayload(GENERATION_A, "awaiting-frame"),
                "ORCHESTELLA/OK display");
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());

        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();
        DesktopSessionCoordinator coordinator = coordinator(session, host, sink, new DirectExecutor());
        coordinator.onForeground();
        coordinator.negotiateOnce(session, 1L);

        assertNull(sink.message);
        String requests = client.requests();
        assertTrue("desktopLaunch must precede STATUS polling",
                requests.contains("ORCHESTELLA/DISPLAY LAUNCH"));
        assertTrue(requests.contains("ORCHESTELLA/FEATURES 1 STATUS desktop-labwc"));
        assertTrue("displayMode uses DisplayViewportBudget without clamping 2560x1440 down to 1920x1080",
                requests.contains("ORCHESTELLA/DISPLAY MODE 2560 1440 1.25"));
        assertEquals(1, session.reconnectCalls.size());
        assertTrue(session.reconnectCalls.get(0)[0]);
        assertFalse(session.reconnectCalls.get(0)[1]);
        assertTrue(session.reconnectCalls.get(0)[2]);
    }

    @Test
    public void negotiationSkipsLaunchWhenChannelAlreadyConnected() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        channel.connected = true;
        session.channel = channel;
        ScriptedClient client = new ScriptedClient("ORCHESTELLA/OK display");
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());

        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();
        DesktopSessionCoordinator coordinator = coordinator(session, host, sink, new DirectExecutor());
        coordinator.onForeground();
        coordinator.negotiateOnce(session, 1L);

        assertNull(sink.message);
        String requests = client.requests();
        assertFalse("connected channel must not re-launch the compositor",
                requests.contains("ORCHESTELLA/DISPLAY LAUNCH"));
        assertTrue(requests.contains("ORCHESTELLA/DISPLAY MODE 2560 1440 1.25"));
    }

    @Test
    public void resumeAfterRotationNegotiatesCurrentViewportInsteadOfLaunchSize() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        channel.connected = true;
        session.channel = channel;
        ScriptedClient client = new ScriptedClient("ORCHESTELLA/OK display", "ORCHESTELLA/OK display");
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());
        RecordingFailureSink sink = new RecordingFailureSink();
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
                session, instanceId, channel, 1080, 2400, 2.0, new FakeHost(), sink, new DirectExecutor());
        coordinator.onForeground(1080, 2400);
        coordinator.negotiateOnce(session, coordinator.generationForTest());
        coordinator.onBackground();
        coordinator.onForeground(2400, 1080);
        coordinator.negotiateOnce(session, coordinator.generationForTest());

        assertNull(sink.message);
        String requests = client.requests();
        assertTrue(requests.contains("ORCHESTELLA/DISPLAY MODE 1080 2400 2.0"));
        assertTrue(requests.lastIndexOf("ORCHESTELLA/DISPLAY MODE 2400 1080 2.0")
                > requests.lastIndexOf("ORCHESTELLA/DISPLAY MODE 1080 2400 2.0"));
    }

    @Test
    public void rejectedImeRestoreRetriesOnceWithoutAnotherLayoutAndNeedsFullFrame() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        channel.connected = true;
        session.channel = channel;
        ScriptedClient client = new ScriptedClient("ORCHESTELLA/OK display",
                "ORCHESTELLA/ERROR resize-unavailable", "ORCHESTELLA/OK display");
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());
        DirectExecutor worker = new DirectExecutor();
        worker.deferTimers = true;
        DesktopSessionCoordinator c = coordinator(session, new FakeHost(), new RecordingFailureSink(), worker);
        c.onForeground(2166, 386);
        c.negotiateOnce(session, c.generationForTest());
        c.reconcileForegroundViewport(2166, 1080);
        DisplayResizeDebounce surface = new DisplayResizeDebounce(
                (w, h) -> c.requestLiveResize(w, h, 1.25), 0, (delay, task) -> () -> {});
        surface.requestResize(2166, 1080);
        surface.requestResize(2166, 1080);
        assertEquals(1, surface.getDispatchedCount());
        assertFalse(c.latestResizeTelemetry().isCompositorApplied());
        assertEquals("A queued request can be rejected after debounce", 1, worker.timers.size());
        worker.timers.remove(0).run();
        assertEquals(3, c.latestResizeTelemetry().generation());
        assertTrue(c.latestResizeTelemetry().isCompositorApplied());
        c.confirmFrame(frameOf(2166, 386));
        assertFalse(c.latestResizeTelemetry().isFirstFramePresented());
        c.confirmFrame(frameOf(2166, 1080));
        assertTrue(c.latestResizeTelemetry().isFirstFramePresented());
        assertTrue(worker.timers.isEmpty());
    }

    @Test
    public void rejectedImeRestoreCannotOutliveLayoutOrLifecycleOrRetryForever() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        channel.connected = true;
        session.channel = channel;
        for (String scenario : List.of("layout", "background", "newer", "rejected")) {
            ScriptedClient client = new ScriptedClient(
                    "ORCHESTELLA/ERROR resize-unavailable", "ORCHESTELLA/ERROR resize-unavailable");
            session.client = client.client;
            assertTrue(client.client.handshake(TOKEN).accepted());
            DirectExecutor worker = new DirectExecutor();
            worker.deferTimers = true;
            DesktopSessionCoordinator c = coordinator(session, new FakeHost(), new RecordingFailureSink(), worker);
            c.onForeground(2166, 1080);
            assertTrue(c.requestLiveResize(2166, 1080, 1.25));
            assertEquals(1, worker.timers.size());
            if (scenario.equals("layout")) c.reconcileForegroundViewport(2166, 386);
            if (scenario.equals("background")) {
                c.onBackground();
                c.onForeground(2166, 1080);
            }
            if (scenario.equals("newer")) c.enqueueResize(2166, 1080, 1.25);
            worker.timers.remove(0).run();
            assertEquals(scenario, scenario.equals("rejected") ? 2 : 1,
                    client.requests().split("DISPLAY MODE", -1).length - 1);
            assertTrue(worker.timers.isEmpty());
            assertFalse(c.latestResizeTelemetry().isCompositorApplied());
            c.onActivityDestroyed();
        }
    }

    @Test
    public void surfaceResizeDuringResumeWinsOverStaleMetrics() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        channel.connected = true;
        session.channel = channel;
        ScriptedClient client = new ScriptedClient("ORCHESTELLA/OK display");
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());
        RecordingFailureSink sink = new RecordingFailureSink();
        DesktopSessionCoordinator coordinator = coordinator(session, new FakeHost(), sink, new DirectExecutor());
        coordinator.onForeground(1080, 2400);
        assertTrue(coordinator.requestLiveResize(2400, 1080, 1.25));
        coordinator.negotiateOnce(session, coordinator.generationForTest());

        assertNull(sink.message);
        assertTrue(client.requests().contains("ORCHESTELLA/DISPLAY MODE 2400 1080 1.25"));
        assertFalse(client.requests().contains("ORCHESTELLA/DISPLAY MODE 1080 2400"));
    }

    @Test
    public void negotiationPreservesPortraitAspectRatioAndFits2kPlusWithinBudget() throws Exception {
        FakeSession portraitSession = registeredSession();
        FakeChannel portraitChannel = new FakeChannel();
        portraitChannel.connected = true;
        portraitSession.channel = portraitChannel;
        ScriptedClient portraitClient = new ScriptedClient("ORCHESTELLA/OK display");
        portraitSession.client = portraitClient.client;
        assertTrue(portraitClient.client.handshake(TOKEN).accepted());

        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();
        DesktopSessionCoordinator portraitCoordinator = new DesktopSessionCoordinator(
                portraitSession, instanceId, portraitChannel, 1080, 2400, 2.0, host, sink, new DirectExecutor());
        portraitCoordinator.onForeground();
        portraitCoordinator.negotiateOnce(portraitSession, 1L);

        assertNull(sink.message);
        assertTrue("portrait 1080x2400 must not be squashed to 1080x1080",
                portraitClient.requests().contains("ORCHESTELLA/DISPLAY MODE 1080 2400 2.0"));

        FakeSession qhdSession = new FakeSession();
        String qhdId = instanceId + "-qhd";
        ExecutionSessionRegistry.register(qhdId, qhdSession);
        try {
            FakeChannel qhdChannel = new FakeChannel();
            qhdChannel.connected = true;
            qhdSession.channel = qhdChannel;
            ScriptedClient qhdClient = new ScriptedClient("ORCHESTELLA/OK display");
            qhdSession.client = qhdClient.client;
            assertTrue(qhdClient.client.handshake(TOKEN).accepted());

            DesktopSessionCoordinator qhdCoordinator = new DesktopSessionCoordinator(
                    qhdSession, qhdId, qhdChannel, 1440, 3120, 2.0, host, sink, new DirectExecutor());
            qhdCoordinator.onForeground();
            qhdCoordinator.negotiateOnce(qhdSession, 1L);

            assertNull(sink.message);
            assertTrue("1440x3120 must fit within 4_194_304 budget preserving aspect ratio",
                    qhdClient.requests().contains("ORCHESTELLA/DISPLAY MODE 1390 3014 2.0"));

            try (RfbDisplaySession rfbSession = new RfbDisplaySession(
                    () -> { throw new java.io.IOException("unused"); }, TOKEN, () -> qhdClient.client)) {
                assertFalse("raw 1440x3120 exceeds pixel budget and must be rejected",
                        rfbSession.setMode(1440, 3120, 2.0));
                assertTrue("budgeted 1390x3014 must be accepted by RfbDisplaySession",
                        rfbSession.setMode(1390, 3014, 2.0));
            }
        } finally {
            ExecutionSessionRegistry.unregister(qhdId);
        }
    }

    @Test
    public void negotiationFailureCarriesGuestReasonAndHumanizedCopy() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        session.channel = channel;
        ScriptedClient client = new ScriptedClient(
                "ORCHESTELLA/OK display",
                "ORCHESTELLA/OK features {\"state\":\"failed\",\"reason\":\"disk-full\"}");
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());

        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();
        DesktopSessionCoordinator coordinator = coordinator(session, host, sink, new DirectExecutor());
        coordinator.onForeground();
        coordinator.negotiateOnce(session, 1L);

        assertEquals("桌面连接失败：disk-full。可返回终端查看日志。", sink.message);
        assertEquals(session, sink.target);
        assertEquals(1L, sink.lifecycle);
        assertFalse("no displayMode after a failed negotiation",
                client.requests().contains("ORCHESTELLA/DISPLAY MODE"));
    }

    @Test
    public void negotiationWithoutWaylandChannelFailsWithChannelCopy() throws Exception {
        FakeSession session = registeredSession();
        session.channel = null;
        ScriptedClient client = new ScriptedClient();
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());

        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();
        DesktopSessionCoordinator coordinator = coordinator(session, host, sink, new DirectExecutor());
        coordinator.onForeground();
        coordinator.negotiateOnce(session, 1L);

        assertEquals("桌面连接失败：显示通道在当前实例不可用。可返回终端查看日志。", sink.message);
    }

    @Test
    public void negotiationAbortsWhenGuardDisarmed() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        session.channel = channel;
        ScriptedClient client = new ScriptedClient("ORCHESTELLA/OK display", "ORCHESTELLA/OK display");
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());

        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();
        DesktopSessionCoordinator coordinator = coordinator(session, host, sink, new DirectExecutor());
        // No onForeground(): displayForeground stays false.
        coordinator.negotiateOnce(session, coordinator.generationForTest());

        assertNull(sink.message);
        assertFalse(client.requests().contains("ORCHESTELLA/DISPLAY LAUNCH"));
        assertFalse(client.requests().contains("ORCHESTELLA/DISPLAY MODE"));
        assertEquals(0, session.reconnectCalls.size());
    }

    @Test
    public void negotiationAbortsWhenStaleGeneration() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        session.channel = channel;
        ScriptedClient client = new ScriptedClient("ORCHESTELLA/OK display", "ORCHESTELLA/OK display");
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());

        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();
        DesktopSessionCoordinator coordinator = coordinator(session, host, sink, new DirectExecutor());
        coordinator.onForeground();
        coordinator.onBackground(); // generation bumped, foreground disarmed
        coordinator.negotiateOnce(session, 1L); // stale lifecycle captured before onBackground

        assertNull(sink.message);
        assertFalse(client.requests().contains("ORCHESTELLA/DISPLAY MODE"));
    }

    @Test
    public void guardRejectsReplacedSessionClient() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        session.channel = channel;
        ScriptedClient original = new ScriptedClient();
        session.client = original.client;
        assertTrue(original.client.handshake(TOKEN).accepted());

        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();
        DesktopSessionCoordinator coordinator = coordinator(session, host, sink, new DirectExecutor());
        coordinator.onForeground();
        DesktopControlClient originalSeam = DesktopControlClient.of(original.client);
        assertTrue(coordinator.isCurrentDisplay(session, originalSeam, coordinator.generationForTest()));

        // A recovered control channel swaps in a fresh client mid-flight; in-flight
        // operations bound to the retired client must abort.
        ScriptedClient replacement = new ScriptedClient();
        assertTrue(replacement.client.handshake(TOKEN).accepted());
        session.client = replacement.client;
        assertFalse("retired client identity must fail the guard",
                coordinator.isCurrentDisplay(session, originalSeam, coordinator.generationForTest()));
        assertTrue(coordinator.isCurrentDisplay(session, DesktopControlClient.of(replacement.client),
                coordinator.generationForTest()));
    }

    @Test
    public void negotiationWithoutClientIsANoOp() throws Exception {
        FakeSession session = registeredSession();
        session.channel = new FakeChannel();
        session.client = null;
        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();
        DesktopSessionCoordinator coordinator = coordinator(session, host, sink, new DirectExecutor());
        coordinator.onForeground();
        coordinator.negotiateOnce(session, 1L);
        assertNull(sink.message);
    }

    @Test
    public void negotiationAbortsWhenHostIsDestroyed() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        session.channel = channel;
        ScriptedClient client = new ScriptedClient("ORCHESTELLA/OK display", "ORCHESTELLA/OK display");
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());

        FakeHost host = new FakeHost();
        host.destroyed = true;
        RecordingFailureSink sink = new RecordingFailureSink();
        DesktopSessionCoordinator coordinator = coordinator(session, host, sink, new DirectExecutor());
        coordinator.onForeground();
        coordinator.negotiateOnce(session, 1L);

        assertNull(sink.message);
        assertFalse(client.requests().contains("ORCHESTELLA/DISPLAY LAUNCH"));
    }

    // ---------------------------------------------------------------- evidence polling

    @Test
    public void pollOnceAppliesFreshEvidenceAndReconnects() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        session.channel = channel;
        ScriptedClient client = new ScriptedClient(
                "ORCHESTELLA/OK features " + evidencePayload(GENERATION_A, "awaiting-frame"));
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());

        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();
        DesktopSessionCoordinator coordinator = coordinator(session, host, sink, new DirectExecutor());
        coordinator.onForeground();
        coordinator.pollOnce();

        assertEquals(1, session.reconnectCalls.size());
        assertEquals(GENERATION_A, coordinator.observedGenerationForTest());
        assertEquals(List.of(Boolean.TRUE), session.desktopFeatureReadyCalls);

        // Same evidence again: the gate sees an unchanged generation, no reconnect.
        ScriptedClient repeat = new ScriptedClient(
                "ORCHESTELLA/OK features " + evidencePayload(GENERATION_A, "awaiting-frame"));
        session.client = repeat.client;
        assertTrue(repeat.client.handshake(TOKEN).accepted());
        coordinator.pollOnce();
        assertEquals(1, session.reconnectCalls.size());

        // A new guest generation re-opens the gate and re-connects the display.
        ScriptedClient next = new ScriptedClient(
                "ORCHESTELLA/OK features " + evidencePayload(GENERATION_B, "ready"));
        session.client = next.client;
        assertTrue(next.client.handshake(TOKEN).accepted());
        coordinator.pollOnce();
        assertEquals(2, session.reconnectCalls.size());
    }

    @Test
    public void unchangedCaptureRecoversOnceAfterLoopbackReauthenticates() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        session.channel = channel;
        String reply = "ORCHESTELLA/OK features " + evidencePayload(GENERATION_A, "ready");
        ScriptedClient scripted = new ScriptedClient(reply, reply, reply, reply);
        session.client = scripted.client;
        assertTrue(session.client.handshake(TOKEN).accepted());
        DesktopSessionCoordinator coordinator = coordinator(
                session, new FakeHost(), new RecordingFailureSink(), new DirectExecutor());

        coordinator.onForeground();
        session.desktopTransportEpoch = 1L;
        coordinator.pollOnce();
        assertEquals(1, session.reconnectCalls.size());

        channel.connected = false;
        session.desktopTransportEpoch = 0L;
        coordinator.pollOnce();
        assertEquals("Wait for the authenticated replacement loopback", 1, session.reconnectCalls.size());

        session.desktopTransportEpoch = 2L;
        coordinator.pollOnce();
        assertEquals("The original guest generation must recover after the relay restart",
                2, session.reconnectCalls.size());
        coordinator.pollOnce();
        assertEquals("A failed reconnect must not start a retry loop", 2, session.reconnectCalls.size());
        assertEquals(GENERATION_A, coordinator.observedGenerationForTest());
    }

    @Test
    public void verifiedResizeKeepsTheLiveCaptureTransport() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        session.channel = channel;
        ScriptedClient scripted = new ScriptedClient(
                "ORCHESTELLA/OK features " + evidencePayload(GENERATION_A, "ready"),
                "ORCHESTELLA/OK features " + evidencePayload(GENERATION_B, "awaiting-frame"));
        session.client = scripted.client;
        assertTrue(session.client.handshake(TOKEN).accepted());
        DesktopSessionCoordinator coordinator = coordinator(
                session, new FakeHost(), new RecordingFailureSink(), new DirectExecutor());
        coordinator.onForeground();
        coordinator.pollOnce();
        assertEquals(1, session.reconnectCalls.size());

        channel.connected = true;
        session.canUpdateCaptureOnLiveStream = true;
        coordinator.pollOnce();
        assertEquals("In-band capture generation update leaves the authenticated stream open",
                1, session.reconnectCalls.size());
        assertEquals(GENERATION_B, coordinator.observedGenerationForTest());
    }

    @Test
    public void pollOnceSkipsUnreadyOrDisarmedClients() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        session.channel = channel;
        ScriptedClient client = new ScriptedClient(
                "ORCHESTELLA/OK features {\"state\":\"running\"}");
        session.client = client.client;
        // No handshake: the client is not ready.

        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();
        DesktopSessionCoordinator coordinator = coordinator(session, host, sink, new DirectExecutor());
        coordinator.onForeground();
        coordinator.pollOnce();
        assertFalse(client.requests().contains("ORCHESTELLA/FEATURES"));

        host.finishing = true;
        assertTrue(client.client.handshake(TOKEN).accepted());
        coordinator.pollOnce();
        assertFalse("a finishing host must not poll",
                client.requests().contains("ORCHESTELLA/FEATURES 1 STATUS"));
    }

    @Test
    public void pollOnceSurvivesRejectedAndNonAttachRounds() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        session.channel = channel;
        ScriptedClient rejected = new ScriptedClient("ORCHESTELLA/ERROR busy");
        session.client = rejected.client;
        assertTrue(rejected.client.handshake(TOKEN).accepted());
        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();
        DesktopSessionCoordinator coordinator = coordinator(session, host, sink, new DirectExecutor());
        coordinator.onForeground();
        coordinator.pollOnce(); // rejected STATUS: silent skip, no state reset
        assertEquals(0, session.reconnectCalls.size());
        assertNull(sink.message);

        ScriptedClient running = new ScriptedClient(
                "ORCHESTELLA/OK features {\"state\":\"running\"}");
        session.client = running.client;
        assertTrue(running.client.handshake(TOKEN).accepted());
        coordinator.pollOnce(); // neither awaiting-frame nor ready: gate invalidated, no reconnect
        assertEquals(0, session.reconnectCalls.size());
        assertNull(coordinator.observedGenerationForTest());
        assertEquals(List.of(Boolean.FALSE), session.desktopFeatureReadyCalls);
    }

    // ---------------------------------------------------------------- frame confirmation

    @Test
    public void confirmFrameRequiresFreshEvidence() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        session.channel = channel;
        ScriptedClient client = new ScriptedClient(
                "ORCHESTELLA/OK features " + evidencePayload(GENERATION_A, "awaiting-frame"),
                "ORCHESTELLA/OK features " + evidencePayload(GENERATION_A, "awaiting-frame"));
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());
        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();
        DirectExecutor executor = new DirectExecutor();
        DesktopSessionCoordinator coordinator = coordinator(session, host, sink, executor);
        coordinator.onForeground();

        coordinator.confirmFrame(frameOf(1920, 1080)); // no evidence observed yet: begin() returns null
        assertFalse(coordinator.hasConfirmedPresentation());
        assertFalse(client.requests().contains("CONFIRM-FRAME"));

        coordinator.pollOnce(); // observe generation A
        channel.connected = true;
        assertFalse(coordinator.hasConfirmedPresentation());
        // The frame must postdate the observation: the gate stamps notBeforeNs at observe.
        coordinator.confirmFrame(frameOf(1920, 1080)); // now the ticket flows through to the bridge
        assertTrue(client.requests()
                .contains("ORCHESTELLA/FEATURES 1 CONFIRM-FRAME desktop-labwc " + GENERATION_A));
        assertTrue(coordinator.hasConfirmedPresentation());
        session.desktopTransportEpoch++;
        assertFalse(coordinator.hasConfirmedPresentation());
        coordinator.onBackground();
        assertFalse(coordinator.hasConfirmedPresentation());
    }

    @Test
    public void manualRecoveryIsSingleFlightAndCannotRunAfterItsEpochOrForeground() throws Exception {
        FakeSession session = registeredSession();
        session.channel = new FakeChannel();
        ScriptedClient client = new ScriptedClient(
                "ORCHESTELLA/OK features " + evidencePayload(GENERATION_A, "awaiting-frame"));
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());
        DirectExecutor executor = new DirectExecutor();
        executor.deferExecutions = true;
        var coordinator = coordinator(session, new FakeHost(), new RecordingFailureSink(), executor);
        assertFalse(coordinator.requestDisplayRecovery());
        coordinator.onForeground();
        assertTrue(coordinator.requestDisplayRecovery());
        assertFalse(coordinator.requestDisplayRecovery());
        session.desktopTransportEpoch++;
        executor.deferredCommands.remove(0).run();
        assertTrue(session.reconnectCalls.isEmpty());
        assertTrue(coordinator.requestDisplayRecovery());
        coordinator.onBackground();
        executor.deferredCommands.remove(0).run();
        assertTrue(session.reconnectCalls.isEmpty());
        coordinator.onForeground();
        assertTrue(coordinator.requestDisplayRecovery());
        executor.deferredCommands.remove(0).run();
        assertEquals(1, session.reconnectCalls.size());
        assertFalse(coordinator.hasConfirmedPresentation());
    }

    @Test
    public void sameGenerationRecoveryRequiresFreshNonPlaceholderWithoutAnyNewRuntimeCommand() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        session.channel = channel;
        session.requiresVerifiedCaptureGeneration = true;
        session.desktopTransportEpoch = 7;
        String json = evidencePayload(GENERATION_A, "ready").replace("1920", "16").replace("1080", "8");
        String status = "ORCHESTELLA/OK features " + json;
        ScriptedClient wire = new ScriptedClient(status, status, "ORCHESTELLA/ERROR not-ready", status, status, status);
        session.client = wire.client;
        assertTrue(wire.client.handshake(TOKEN).accepted());
        DirectExecutor executor = new DirectExecutor();
        var c = coordinator(session, new FakeHost(), new RecordingFailureSink(), executor);
        c.onForeground();
        c.pollOnce();
        channel.connected = true;
        c.confirmFrame(frameOf(16, 8).withCaptureGeneration(GENERATION_A));
        assertTrue(c.hasConfirmedPresentation());
        var stale = frameOf(16, 8).withCaptureGeneration(GENERATION_A);
        int reconnects = session.reconnectCalls.size();
        channel.connected = false;
        c.onStreamDiscontinuity();
        channel.connected = true;
        c.confirmFrame(stale);
        assertFalse(c.hasCurrentPresentationEvidence());
        c.pollOnce(); // rejected STATUS cannot arm an observational gate
        c.confirmFrame(frameOf(16, 8).withCaptureGeneration(GENERATION_A));
        assertFalse(c.hasCurrentPresentationEvidence());
        c.pollOnce();
        c.confirmFrame(stale);
        assertFalse(c.hasCurrentPresentationEvidence());
        c.confirmFrame(new DisplayChannel.FrameData(16, 8, 64, DisplayChannel.FrameData.FORMAT_RGBA_8888,
                new byte[512], 2L, System.nanoTime()).withCaptureGeneration(GENERATION_A));
        assertFalse(c.hasCurrentPresentationEvidence());
        c.confirmFrame(frameOf(16, 8).withCaptureGeneration(GENERATION_B));
        assertFalse(c.hasCurrentPresentationEvidence());
        ScriptedClient other = new ScriptedClient();
        assertTrue(other.client.handshake(TOKEN).accepted());
        session.client = other.client;
        c.confirmFrame(frameOf(16, 8).withCaptureGeneration(GENERATION_A));
        assertFalse("still-ready old bridge cannot complete a local observer", c.hasCurrentPresentationEvidence());
        session.client = wire.client;
        assertFalse("frame from the wrong bridge was never accepted", c.hasCurrentPresentationEvidence());
        c.confirmFrame(frameOf(16, 8).withCaptureGeneration(GENERATION_A));
        assertFalse("a retired observer cannot revive on identity reuse", c.hasCurrentPresentationEvidence());
        c.pollOnce();
        c.confirmFrame(frameOf(16, 8).withCaptureGeneration(GENERATION_A));
        assertTrue("HUD can now report a newly presented frame", c.hasCurrentPresentationEvidence());
        assertFalse("local observation must not masquerade as a fresh runtime receipt", c.hasConfirmedPresentation());
        c.pollOnce();
        assertTrue(c.hasCurrentPresentationEvidence());
        assertEquals(reconnects, session.reconnectCalls.size());
        assertEquals("no new handshake or CONFIRM-FRAME", 1, wire.requests().split("CONFIRM-FRAME", -1).length - 1);
        assertEquals(0L, c.latestResizeTelemetry().generation());
        session.client = other.client;
        assertFalse("old local proof must not survive bridge replacement", c.hasCurrentPresentationEvidence());
        session.client = wire.client;
        session.desktopTransportEpoch++;
        assertFalse(c.hasCurrentPresentationEvidence());
        c.onBackground();
        assertFalse(c.hasCurrentPresentationEvidence());
    }

    @Test
    public void serverProofBindsBridgeDisplayAndVerifiedRelayButReentryCanProveNewLink() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel first = new FakeChannel();
        FakeChannel second = new FakeChannel();
        first.connected = second.connected = true;
        session.channel = first;
        session.requiresVerifiedCaptureGeneration = true;
        session.desktopTransportEpoch = 7;
        String status = "ORCHESTELLA/OK features " + evidencePayload(GENERATION_A, "ready")
                .replace("1920", "16").replace("1080", "8");
        ScriptedClient a = new ScriptedClient(status, status);
        ScriptedClient b = new ScriptedClient(status, status);
        assertTrue(a.client.handshake(TOKEN).accepted()); assertTrue(b.client.handshake(TOKEN).accepted());
        session.client = a.client;
        var old = coordinator(session, new FakeHost(), new RecordingFailureSink(), new DirectExecutor());
        old.onForeground(); old.pollOnce(); old.confirmFrame(frameOf(16, 8).withCaptureGeneration(GENERATION_A));
        assertTrue(old.hasConfirmedPresentation());
        session.client = b.client;
        assertTrue(a.client.isReady());
        assertFalse("same epoch, wrong bridge", old.hasCurrentPresentationEvidence());
        session.client = a.client;
        session.desktopTransportEpoch = 0;
        assertFalse(old.hasCurrentPresentationEvidence());
        session.desktopTransportEpoch = 7;
        session.channel = second;
        assertFalse("old channel still online is not authority for replacement", old.hasCurrentPresentationEvidence());
        first.connected = false;
        assertFalse(old.hasCurrentPresentationEvidence());
        old.onBackground();
        session.client = b.client;
        var current = coordinator(session, new FakeHost(), new RecordingFailureSink(), new DirectExecutor());
        current.onForeground(); current.pollOnce();
        assertFalse(current.hasCurrentPresentationEvidence());
        current.confirmFrame(frameOf(16, 8).withCaptureGeneration(GENERATION_A));
        assertTrue(current.hasConfirmedPresentation());
    }

    @Test
    public void staticDesktopSurvivesHudSamplingDuringRealStatusReauthentication() throws Exception {
        FakeSession s = registeredSession();
        FakeChannel ch = new FakeChannel(); ch.connected = true; s.channel = ch;
        s.requiresVerifiedCaptureGeneration = true;
        s.desktopTransportEpoch = 4;
        String status = "ORCHESTELLA/OK features " + evidencePayload(GENERATION_A, "ready")
                .replace("1920", "16").replace("1080", "8") + "\n";
        List<Boolean> sampled = new ArrayList<>();
        var c = coordinator(s, new FakeHost(), new RecordingFailureSink(), new DirectExecutor());
        try (var replies = new java.io.PipedInputStream(8192);
                var guest = new java.io.PipedOutputStream(replies)) {
            var requests = new ByteArrayOutputStream() {
                int confirms;
                @Override public void flush() throws java.io.IOException {
                    String line = toString("US-ASCII");
                    reset();
                    String reply = status;
                    if (line.startsWith("ORCHESTELLA/HELLO ")) {
                        if (confirms > 0) {
                            assertEquals("reauthenticating", s.client.readinessState());
                            assertFalse(s.client.isReady());
                            assertFalse(c.hasConfirmedPresentation());
                            sampled.add(c.hasCurrentPresentationEvidence());
                        }
                        reply = "ORCHESTELLA/READY 1\n";
                    } else if (line.startsWith("ORCHESTELLA/PING")) {
                        reply = "ORCHESTELLA/PONG 1\n";
                    } else if (line.contains("CONFIRM-FRAME")) {
                        confirms++;
                    }
                    guest.write(reply.getBytes(StandardCharsets.US_ASCII));
                    guest.flush();
                }
            };
            s.client = new BridgeClient(replies, requests);
            s.client.startResponsePump(ignored -> null, 2000);
            assertTrue(s.client.handshake(TOKEN).accepted());
            c.onForeground();
            c.pollOnce();
            c.confirmFrame(frameOf(16, 8).withCaptureGeneration(GENERATION_A));
            assertTrue(c.hasConfirmedPresentation());
            long stamp = System.nanoTime();
            for (int i = 0; i < 3; i++) c.pollOnce(); // no new pixels on an idle desktop
            assertTrue("same authenticated desktop lost its only frame", c.hasCurrentPresentationEvidence());
            assertEquals(List.of(true, true, true), sampled);
            assertTrue(c.hasConfirmedPresentation());
            assertTrue(c.isCurrentComposite(stamp));
            c.confirmFrame(frameOf(16, 8).withCaptureGeneration(GENERATION_A));
            assertEquals(1, requests.confirms);
            c.onStreamDiscontinuity();
            assertFalse(c.hasCurrentPresentationEvidence());
            assertFalse(c.isCurrentComposite(stamp));
        }
    }

    @Test
    public void newControlBridgeNeedsFreshReadyAndMatchingPixelsEvenOnTheSameDisplay() throws Exception {
        FakeSession s = registeredSession();
        FakeChannel ch = new FakeChannel(); ch.connected = true; s.channel = ch;
        s.requiresVerifiedCaptureGeneration = true;
        s.desktopTransportEpoch = 4;
        String status = "ORCHESTELLA/OK features " + evidencePayload(GENERATION_A, "ready")
                .replace("1920", "16").replace("1080", "8");
        ScriptedClient initial = new ScriptedClient(status, status);
        ScriptedClient replacement = new ScriptedClient(status);
        s.client = initial.client;
        assertTrue(s.client.handshake(TOKEN).accepted());
        var c = coordinator(s, new FakeHost(), new RecordingFailureSink(), new DirectExecutor());
        c.onForeground();
        c.pollOnce();
        c.confirmFrame(frameOf(16, 8).withCaptureGeneration(GENERATION_A));
        assertTrue(c.hasConfirmedPresentation());
        var old = frameOf(16, 8).withCaptureGeneration(GENERATION_A);
        s.client = replacement.client;
        assertTrue(s.client.handshake(TOKEN).accepted());
        assertFalse(c.hasCurrentPresentationEvidence());
        c.confirmFrame(frameOf(16, 8).withCaptureGeneration(GENERATION_A));
        assertFalse(c.hasCurrentPresentationEvidence());
        c.pollOnce();
        c.confirmFrame(old);
        c.confirmFrame(frameOf(8, 8).withCaptureGeneration(GENERATION_A));
        c.confirmFrame(frameOf(16, 8).withCaptureGeneration(GENERATION_B));
        assertFalse(c.hasCurrentPresentationEvidence());
        c.confirmFrame(frameOf(16, 8).withCaptureGeneration(GENERATION_A));
        assertTrue(c.hasCurrentPresentationEvidence());
        assertFalse(c.hasConfirmedPresentation());
        assertFalse(replacement.requests().contains("CONFIRM-FRAME"));
    }

    @Test
    public void renderedPixelsAndCompositesAreHudEvidenceOnlyForTheirOwnStream() throws Exception {
        FakeSession s = registeredSession();
        FakeChannel ch = new FakeChannel(); ch.connected = true; s.channel = ch;
        s.requiresVerifiedCaptureGeneration = true;
        s.desktopTransportEpoch = 4;
        String status = "ORCHESTELLA/OK features " + evidencePayload(GENERATION_A, "ready")
                .replace("1920", "16").replace("1080", "8");
        ScriptedClient wire = new ScriptedClient(status, status, status);
        s.client = wire.client;
        assertTrue(wire.client.handshake(TOKEN).accepted());
        DirectExecutor executor = new DirectExecutor();
        executor.deferExecutions = true;
        var c = coordinator(s, new FakeHost(), new RecordingFailureSink(), executor);
        c.onForeground();
        long old = System.nanoTime();
        c.pollOnce();
        assertFalse(c.isCurrentComposite(old));
        assertTrue(c.isCurrentComposite(System.nanoTime()));
        c.confirmFrame(frameOf(16, 8).withCaptureGeneration(GENERATION_B));
        c.confirmFrame(new DisplayChannel.FrameData(16, 8, 64, DisplayChannel.FrameData.FORMAT_RGBA_8888,
                new byte[512], 1L, System.nanoTime()).withCaptureGeneration(GENERATION_A));
        assertFalse(c.hasCurrentPresentationEvidence());
        c.confirmFrame(frameOf(16, 8).withCaptureGeneration(GENERATION_A));
        assertTrue(c.hasCurrentPresentationEvidence());
        assertFalse(c.hasConfirmedPresentation());
        long composite = System.nanoTime();
        c.onStreamDiscontinuity();
        executor.deferredCommands.remove(0).run();
        assertFalse(c.hasCurrentPresentationEvidence());
        assertFalse(c.isCurrentComposite(composite));
        c.pollOnce();
        assertFalse(c.isCurrentComposite(composite));
        assertTrue(c.isCurrentComposite(System.nanoTime()));
        s.desktopTransportEpoch++;
        assertFalse(c.isCurrentComposite(System.nanoTime()));
        c.onBackground();
        assertFalse(c.isCurrentComposite(System.nanoTime()));
    }

    @Test
    public void coldResizeShowsOnlyMatchingSwappedPixelsWhileGuestConfirmationIsDelayed() throws Exception {
        FakeSession s = registeredSession();
        FakeChannel ch = new FakeChannel(); ch.connected = true; s.channel = ch;
        s.requiresVerifiedCaptureGeneration = true;
        s.desktopTransportEpoch = 3;
        String status = "ORCHESTELLA/OK features " + evidencePayload(GENERATION_A, "awaiting-frame");
        ScriptedClient wire = new ScriptedClient(status, status);
        s.client = wire.client;
        assertTrue(wire.client.handshake(TOKEN).accepted());
        DirectExecutor executor = new DirectExecutor();
        executor.deferExecutions = true;
        var c = coordinator(s, new FakeHost(), new RecordingFailureSink(), executor);
        c.onForeground();
        long resize = c.enqueueResize(1920, 1080, 1);
        assertTrue(c.onResizeCompositorApplied(resize, true));
        c.pollOnce();
        c.confirmFrame(frameOf(1920, 1080).withCaptureGeneration(GENERATION_B));
        c.confirmFrame(frameOf(16, 8).withCaptureGeneration(GENERATION_A));
        assertFalse(c.hasDisplayedPendingResize());
        c.confirmFrame(frameOf(1920, 1080).withCaptureGeneration(GENERATION_A));
        assertTrue(c.hasDisplayedPendingResize());
        assertTrue(c.isWaitingForResizeFrame());
        assertFalse(c.hasConfirmedPresentation());
        assertFalse(c.latestResizeTelemetry().isFirstFramePresented());
        c.enqueueResize(1280, 720, 1);
        assertFalse(c.hasDisplayedPendingResize());
        executor.deferredCommands.remove(0).run();
        assertTrue(c.isWaitingForResizeFrame());
        assertFalse(c.hasDisplayedPendingResize());
    }

    @Test
    public void verifiedUmlCannotUseZeroEpochEvenWhenItNeverChanges() throws Exception {
        FakeSession s = registeredSession();
        FakeChannel ch = new FakeChannel(); ch.connected = true; s.channel = ch;
        s.requiresVerifiedCaptureGeneration = true;
        String status = "ORCHESTELLA/OK features " + evidencePayload(GENERATION_A, "ready")
                .replace("1920", "16").replace("1080", "8");
        ScriptedClient wire = new ScriptedClient(status, status); s.client = wire.client;
        assertTrue(wire.client.handshake(TOKEN).accepted());
        var c = coordinator(s, new FakeHost(), new RecordingFailureSink(), new DirectExecutor());
        c.onForeground(); c.pollOnce(); c.confirmFrame(frameOf(16, 8).withCaptureGeneration(GENERATION_A));
        assertFalse(c.hasCurrentPresentationEvidence());
    }

    @Test
    public void explicitRecoveryProtectsPendingModeButCanRescueAnAcceptedResizeWithoutAFrame() throws Exception {
        FakeSession s = registeredSession(); FakeChannel ch = new FakeChannel(); s.channel = ch;
        ScriptedClient wire = new ScriptedClient("ORCHESTELLA/OK features " + evidencePayload(GENERATION_A, "ready"));
        s.client = wire.client; assertTrue(wire.client.handshake(TOKEN).accepted());
        AtomicLong time = new AtomicLong(1);
        var c = new DesktopSessionCoordinator(s, instanceId, ch, 360, 640, 1, new FakeHost(),
                new RecordingFailureSink(), new DirectExecutor(), t -> DesktopControlClient.of(t.bridgeClient()), time::get);
        c.onForeground();
        long gen = c.enqueueResize(640, 480, 1);
        assertFalse(c.requestDisplayRecovery());
        assertTrue(c.onResizeCompositorApplied(gen, true));
        assertFalse(c.requestDisplayRecovery());
        time.addAndGet(TimeUnit.SECONDS.toNanos(3));
        assertTrue(c.requestDisplayRecovery());
        assertEquals(1, s.reconnectCalls.size());
        assertEquals(gen, c.latestResizeTelemetry().generation());
        assertFalse(c.latestResizeTelemetry().isFirstFramePresented());
        assertFalse(c.hasConfirmedPresentation());
    }

    @Test
    public void confirmFrameRejectedWhenExecutorShutDown() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        session.channel = channel;
        ScriptedClient client = new ScriptedClient(
                "ORCHESTELLA/OK features " + evidencePayload(GENERATION_A, "awaiting-frame"));
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());
        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();
        DirectExecutor executor = new DirectExecutor();
        DesktopSessionCoordinator coordinator = coordinator(session, host, sink, executor);
        coordinator.onForeground();
        coordinator.pollOnce();

        executor.rejectSubmissions = true; // mirrors displayEvidence.shutdown() on a live render
        coordinator.confirmFrame(frameOf(1920, 1080));
        assertFalse(client.requests().contains("CONFIRM-FRAME"));

        // The gate dropped the rejected ticket: a later, healthy round may try again.
        executor.rejectSubmissions = false;
        coordinator.confirmFrame(frameOf(1920, 1080));
        assertTrue(client.requests().contains("CONFIRM-FRAME"));
    }

    @Test
    public void confirmFrameAbortsWhenForegroundLost() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        session.channel = channel;
        ScriptedClient client = new ScriptedClient(
                "ORCHESTELLA/OK features " + evidencePayload(GENERATION_A, "awaiting-frame"));
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());
        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();
        DesktopSessionCoordinator coordinator = coordinator(session, host, sink, new DirectExecutor());
        coordinator.onForeground();
        coordinator.pollOnce();
        coordinator.onBackground();
        coordinator.confirmFrame(frameOf(1920, 1080));
        assertFalse(client.requests().contains("CONFIRM-FRAME"));
    }

    // ---------------------------------------------------------------- lifecycle + headless

    @Test
    public void headlessJudgmentMatchesSessionChannelPresence() {
        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();

        DesktopSessionCoordinator withoutSession = new DesktopSessionCoordinator(null, "inst-1", null,
                1920, 1080, 1.0, host, sink, new DirectExecutor());
        assertTrue(withoutSession.isHeadlessInstance());

        FakeSession channelless = new FakeSession();
        DesktopSessionCoordinator noChannel = new DesktopSessionCoordinator(channelless, "inst-1", null,
                1920, 1080, 1.0, host, sink, new DirectExecutor());
        assertTrue(noChannel.isHeadlessInstance());

        FakeSession live = new FakeSession();
        live.channel = new FakeChannel();
        DesktopSessionCoordinator graphical = new DesktopSessionCoordinator(live, "inst-1", live.channel,
                1920, 1080, 1.0, host, sink, new DirectExecutor());
        assertFalse(graphical.isHeadlessInstance());
    }

    @Test
    public void foregroundFlipBumpsGenerationEachTime() {
        FakeSession session = new FakeSession();
        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();
        DesktopSessionCoordinator coordinator = coordinator(session, host, sink, new DirectExecutor());
        long first = coordinator.generationForTest();
        coordinator.onForeground();
        long afterForeground = coordinator.generationForTest();
        coordinator.onBackground();
        coordinator.onForeground();
        assertTrue(afterForeground > first);
        assertTrue(coordinator.generationForTest() > afterForeground);
    }

    // ---------------------------------------------------------------- W04·04 three-stage resize telemetry

    @Test
    public void umlResizeRejectsSameSizeOldPixelsIndependentlyOfStatusArrival() throws Exception {
        FakeSession session = registeredSession();
        session.requiresVerifiedCaptureGeneration = true;
        session.channel = new FakeChannel();
        ScriptedClient client = new ScriptedClient(
                "ORCHESTELLA/OK features " + evidencePayload(GENERATION_B, "ready"));
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());
        DesktopControlClient control = DesktopControlClient.of(client.client);
        DesktopSessionCoordinator coordinator = coordinator(
                session, new FakeHost(), new RecordingFailureSink(), new DirectExecutor());
        coordinator.onForeground();
        assertTrue(coordinator.applyDesktopEvidence(new org.json.JSONObject(
                evidencePayload(GENERATION_A, "awaiting-frame")), session, control, 1L));

        long resize = coordinator.enqueueResize(1920, 1080, 1.0);
        assertTrue(coordinator.onResizeCompositorApplied(resize, true));
        coordinator.confirmFrame(frameOf(1920, 1080).withCaptureGeneration(GENERATION_A));
        assertFalse("An old capture cannot complete a resize even at the requested dimensions",
                coordinator.latestResizeTelemetry().isFirstFramePresented());
        assertFalse(client.requests().contains("CONFIRM-FRAME"));

        assertTrue(coordinator.applyDesktopEvidence(new org.json.JSONObject(
                evidencePayload(GENERATION_B, "awaiting-frame")), session, control, 1L));
        coordinator.confirmFrame(frameOf(1920, 1080).withCaptureGeneration(GENERATION_A));
        assertFalse("New STATUS must not make a delayed old frame current",
                coordinator.latestResizeTelemetry().isFirstFramePresented());
        assertFalse(client.requests().contains("CONFIRM-FRAME"));

        coordinator.confirmFrame(frameOf(1920, 1080).withCaptureGeneration(GENERATION_B));
        assertTrue(coordinator.latestResizeTelemetry().isFirstFramePresented());
        assertEquals(GENERATION_B, coordinator.latestResizeTelemetry().confirmedCaptureGeneration());
        assertTrue(client.requests().contains("CONFIRM-FRAME desktop-labwc " + GENERATION_B));
    }

    @Test
    public void umlResizeDoesNotCompleteWhenConfirmFrameIsRejected() throws Exception {
        FakeSession session = registeredSession();
        session.requiresVerifiedCaptureGeneration = true;
        session.channel = new FakeChannel();
        ScriptedClient client = new ScriptedClient(
                "ORCHESTELLA/ERROR stale-frame",
                "ORCHESTELLA/OK features " + evidencePayload(GENERATION_B, "ready"));
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());
        DesktopControlClient control = DesktopControlClient.of(client.client);
        DesktopSessionCoordinator coordinator = coordinator(
                session, new FakeHost(), new RecordingFailureSink(), new DirectExecutor());
        coordinator.onForeground();
        assertTrue(coordinator.applyDesktopEvidence(new org.json.JSONObject(
                evidencePayload(GENERATION_A, "awaiting-frame")), session, control, 1L));

        long resize = coordinator.enqueueResize(1920, 1080, 1.0);
        assertTrue(coordinator.onResizeCompositorApplied(resize, true));
        assertTrue(coordinator.applyDesktopEvidence(new org.json.JSONObject(
                evidencePayload(GENERATION_B, "awaiting-frame")), session, control, 1L));

        coordinator.confirmFrame(frameOf(1920, 1080).withCaptureGeneration(GENERATION_B));
        assertFalse("Rejected CONFIRM-FRAME must not mark resize presented",
                coordinator.latestResizeTelemetry().isFirstFramePresented());
        assertNull(coordinator.latestResizeTelemetry().confirmedCaptureGeneration());

        coordinator.confirmFrame(frameOf(1920, 1080).withCaptureGeneration(GENERATION_B));
        assertTrue(coordinator.latestResizeTelemetry().isFirstFramePresented());
        assertEquals(GENERATION_B, coordinator.latestResizeTelemetry().confirmedCaptureGeneration());
    }

    @Test
    public void verifiedAudioEndpointEvidenceIsDeliveredWithoutARelayEpochChange() throws Exception {
        FakeSession session = registeredSession();
        session.channel = new FakeChannel();
        session.desktopTransportEpoch = 1L;
        ScriptedClient client = new ScriptedClient();
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());
        DesktopControlClient control = DesktopControlClient.of(client.client);
        DesktopSessionCoordinator coordinator = coordinator(
                session, new FakeHost(), new RecordingFailureSink(), new DirectExecutor());
        coordinator.onForeground();
        org.json.JSONObject desktop = new org.json.JSONObject(evidencePayload(GENERATION_A, "ready"));
        assertTrue(coordinator.applyDesktopEvidence(
                desktop.put("audio_relay", "unverified"), session, control, 1L));
        assertTrue(coordinator.applyDesktopEvidence(
                desktop.put("audio_relay", "verified"), session, control, 1L));
        assertEquals(List.of(false, true), session.desktopAudioReadyCalls);
        assertEquals("Audio readiness alone does not reopen display", 1, session.reconnectCalls.size());
    }

    @Test
    public void threeRapidRotationsDropOutOfOrderConfirmationsAndGuardStaleFrames() throws Exception {
        FakeSession session = registeredSession();
        session.channel = new FakeChannel();
        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();
        AtomicLong clockNs = new AtomicLong(1_000_000L);

        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
                session, instanceId, session.channel, 1920, 1080, 1.0, host, sink,
                new DirectExecutor(), target -> DesktopControlClient.of(target.bridgeClient()),
                clockNs::get);
        coordinator.onForeground();

        long g1 = coordinator.enqueueResize(1920, 1080, 1.0);
        clockNs.set(2_000_000L);
        long g2 = coordinator.enqueueResize(1080, 2400, 2.0);
        clockNs.set(3_000_000L);
        long g3 = coordinator.enqueueResize(2401, 1081, 1.5);

        assertEquals(1L, g1);
        assertEquals(2L, g2);
        assertEquals(3L, g3);

        // Delayed completions for G1 and G2 arrive out of order and must be dropped without touching G3.
        clockNs.set(4_000_000L);
        assertFalse(coordinator.onResizeCompositorApplied(g1, true));
        clockNs.set(5_000_000L);
        assertFalse(coordinator.onResizeCompositorApplied(g2, true));

        DesktopSessionCoordinator.ResizeTelemetrySnapshot afterDrops = coordinator.latestResizeTelemetry();
        assertEquals(g3, afterDrops.generation());
        assertEquals(2400, afterDrops.width());
        assertEquals(1080, afterDrops.height());
        assertEquals(1.5, afterDrops.scale(), 0.0001);
        assertEquals(3_000_000L, afterDrops.tResizeEnqueuedNs());
        assertFalse(afterDrops.isCompositorApplied());
        assertFalse(afterDrops.isFirstFramePresented());
        assertEquals(2, afterDrops.staleConfirmationsDropped());

        // G3 compositor confirmation succeeds.
        clockNs.set(6_000_000L);
        assertTrue(coordinator.onResizeCompositorApplied(g3, true));
        DesktopSessionCoordinator.ResizeTelemetrySnapshot afterApplied = coordinator.latestResizeTelemetry();
        assertTrue(afterApplied.isCompositorApplied());
        assertFalse(afterApplied.isFirstFramePresented());
        assertEquals(6_000_000L, afterApplied.tCompositorAppliedNs());
        assertEquals(3_000_000L, afterApplied.enqueueToAppliedNanos());

        // Stale frame with G1 dimensions must NOT stamp t_generation_first_frame_presented.
        clockNs.set(7_000_000L);
        coordinator.confirmFrame(frameOf(1920, 1080));
        DesktopSessionCoordinator.ResizeTelemetrySnapshot afterStaleFrame = coordinator.latestResizeTelemetry();
        assertFalse(afterStaleFrame.isFirstFramePresented());
        assertEquals(0L, afterStaleFrame.tGenerationFirstFramePresentedNs());

        // Matching frame with G3 dimensions stamps stage 3 with monotonic timestamps.
        clockNs.set(9_500_000L);
        coordinator.confirmFrame(frameOf(2400, 1080));
        DesktopSessionCoordinator.ResizeTelemetrySnapshot presented = coordinator.latestResizeTelemetry();
        assertTrue(presented.isCompositorApplied());
        assertTrue(presented.isFirstFramePresented());
        assertEquals(9_500_000L, presented.tGenerationFirstFramePresentedNs());
        assertEquals(3_000_000L, presented.enqueueToAppliedNanos());
        assertEquals(3_500_000L, presented.appliedToPresentedNanos());
        assertEquals(6_500_000L, presented.totalNanos());
        assertTrue(presented.tResizeEnqueuedNs() <= presented.tCompositorAppliedNs());
        assertTrue(presented.tCompositorAppliedNs() <= presented.tGenerationFirstFramePresentedNs());
        assertEquals(2, presented.staleConfirmationsDropped());

        // Subsequent matching frames must not overwrite the first-frame timestamp.
        clockNs.set(12_000_000L);
        coordinator.confirmFrame(frameOf(2400, 1080));
        assertEquals(9_500_000L, coordinator.latestResizeTelemetry().tGenerationFirstFramePresentedNs());
    }

    @Test
    public void backgroundInvalidatesInFlightResizeSoDelayedCompletionIsDropped() throws Exception {
        FakeSession session = registeredSession();
        session.channel = new FakeChannel();
        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();
        AtomicLong clockNs = new AtomicLong(10_000L);

        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
                session, instanceId, session.channel, 1920, 1080, 1.0, host, sink,
                new DirectExecutor(), target -> DesktopControlClient.of(target.bridgeClient()),
                clockNs::get);
        coordinator.onForeground();

        long gen = coordinator.enqueueResize(1920, 1080, 1.0);
        assertEquals(1L, gen);

        coordinator.onBackground();
        clockNs.set(20_000L);
        assertFalse(coordinator.onResizeCompositorApplied(gen, true));

        DesktopSessionCoordinator.ResizeTelemetrySnapshot snapshot = coordinator.latestResizeTelemetry();
        assertEquals(0L, snapshot.generation());
        assertFalse(snapshot.isCompositorApplied());
        assertFalse(snapshot.isFirstFramePresented());
        assertEquals(1, snapshot.staleConfirmationsDropped());

        // Even after returning to foreground, the invalidated pre-background generation stays dropped.
        coordinator.onForeground();
        assertFalse(coordinator.onResizeCompositorApplied(gen, true));
        assertEquals(2, coordinator.latestResizeTelemetry().staleConfirmationsDropped());
    }

    @Test
    public void surfaceControllerRoutesDebouncedLiveResizeThroughCoordinatorTelemetry() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        channel.connected = true;
        session.channel = channel;
        ScriptedClient client = new ScriptedClient("ORCHESTELLA/OK display");
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());

        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();
        AtomicLong clockNs = new AtomicLong(5_000_000L);
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
                session, instanceId, channel, 1920, 1080, 2.0, host, sink,
                new DirectExecutor(), target -> DesktopControlClient.of(target.bridgeClient()),
                clockNs::get);
        coordinator.onForeground();

        List<Runnable> scheduled = new ArrayList<>();
        DoubleBufferedRenderer.SurfacePresenter noopPresenter = new DoubleBufferedRenderer.SurfacePresenter() {
            private boolean ready;
            @Override public boolean isReady() { return ready; }
            @Override public void setReady(boolean ready) { this.ready = ready; }
            @Override public void present(int[] pixels, int width, int height,
                    ViewportAspectCalculator.ViewportMapping mapping) {}
            @Override public void clear(int color) {}
            @Override public void release() { ready = false; }
        };
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(noopPresenter, Runnable::run);
        WaylandSurfaceController surfaceCtrl = new WaylandSurfaceController(
                renderer,
                (delayMs, task) -> {
                    scheduled.add(task);
                    return () -> scheduled.remove(task);
                });
        WaylandSurfaceView view = new WaylandSurfaceView(
                org.robolectric.RuntimeEnvironment.getApplication(), surfaceCtrl);
        DesktopSurfaceController desktopSurface =
                new DesktopSurfaceController(view, session, channel, 2.0, coordinator);

        view.surfaceChanged(new FakeSurfaceHolder(), 0, 1441, 3121);
        assertEquals(1, scheduled.size());

        clockNs.set(6_000_000L);
        scheduled.remove(0).run();

        assertTrue("live resize must reach bridge DISPLAY MODE with budgeted even dimensions",
                client.requests().contains("ORCHESTELLA/DISPLAY MODE 1390 3014 2.0"));
        DesktopSessionCoordinator.ResizeTelemetrySnapshot applied = coordinator.latestResizeTelemetry();
        assertEquals(1L, applied.generation());
        assertEquals(1390, applied.width());
        assertEquals(3014, applied.height());
        assertTrue(applied.isCompositorApplied());
        assertFalse(applied.isFirstFramePresented());

        clockNs.set(8_500_000L);
        coordinator.confirmFrame(frameOf(1390, 3014));
        DesktopSessionCoordinator.ResizeTelemetrySnapshot presented = coordinator.latestResizeTelemetry();
        assertTrue(presented.isFirstFramePresented());
        assertEquals(8_500_000L, presented.tGenerationFirstFramePresentedNs());

        desktopSurface.onActivityDestroyed();
    }

    @Test
    public void applyDesktopEvidenceDefaultsUnicodeTextToTrueWhenKeyboardEnabledUnlessDisabled() throws Exception {
        FakeSession session = registeredSession();
        session.channel = new FakeChannel();
        ScriptedClient client = new ScriptedClient();
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());

        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();
        DesktopSessionCoordinator coordinator = coordinator(session, host, sink, new DirectExecutor());
        coordinator.onForeground();
        DesktopControlClient control = DesktopControlClient.of(client.client);

        // Omitted unicodeText with keyboard=true -> defaults unicodeText=true.
        org.json.JSONObject omittedUnicode = new org.json.JSONObject(
                "{\"state\":\"awaiting-frame\",\"generation\":\"" + GENERATION_A
                        + "\",\"capture_generation\":\"" + GENERATION_A
                        + "\",\"capture_width\":1920,\"capture_height\":1080,"
                        + "\"input\":{\"keyboard\":true,\"pointer\":true}}");
        assertTrue(coordinator.applyDesktopEvidence(omittedUnicode, session, control, 1L));
        assertEquals(1, session.reconnectCalls.size());
        assertTrue(session.reconnectCalls.get(0)[0]);
        assertTrue(session.reconnectCalls.get(0)[1]);
        assertTrue(session.reconnectCalls.get(0)[2]);

        // Explicitly disabled unicodeText=false -> respected as false.
        org.json.JSONObject disabledUnicode = new org.json.JSONObject(
                "{\"state\":\"awaiting-frame\",\"generation\":\"" + GENERATION_B
                        + "\",\"capture_generation\":\"" + GENERATION_B
                        + "\",\"capture_width\":1920,\"capture_height\":1080,"
                        + "\"input\":{\"keyboard\":true,\"unicodeText\":false,\"pointer\":true}}");
        assertTrue(coordinator.applyDesktopEvidence(disabledUnicode, session, control, 1L));
        assertEquals(2, session.reconnectCalls.size());
        assertTrue(session.reconnectCalls.get(1)[0]);
        assertFalse(session.reconnectCalls.get(1)[1]);
        assertTrue(session.reconnectCalls.get(1)[2]);
    }

    @Test
    public void formatResizeBenchLineMatchesStructuredTelemetryContract() {
        DesktopSessionCoordinator.ResizeTelemetrySnapshot snapshot =
                new DesktopSessionCoordinator.ResizeTelemetrySnapshot(
                        3L,
                        1920,
                        1080,
                        1.5,
                        10_000_000L,
                        45_000_000L,
                        120_000_000L,
                        1);
        assertEquals(
                "gen=3 size=1920x1080 enqueueToCompositorMs=35 compositorToFirstFrameMs=75 totalMs=110 staleDropped=1",
                DesktopSessionCoordinator.formatResizeBenchLine(snapshot));
    }

    @Test
    public void pixmanCompositionIsIndependentOfClientVulkanAndInputReadiness() throws Exception {
        org.json.JSONObject status = new org.json.JSONObject(
                "{\"version\":1,\"profile\":\"desktop-labwc\",\"state\":\"awaiting-frame\","
                        + "\"installed\":true,\"capture\":\"verified\",\"protocols\":\"verified\","
                        + "\"generation\":\"" + GENERATION_A + "\",\"capture_generation\":\"" + GENERATION_A
                        + "\",\"capture_width\":1280,\"capture_height\":720,\"compositor_renderer\":\"pixman\","
                        + "\"renderer\":\"vulkan-gles3\",\"vk_api_version\":\"1.1.0\","
                        + "\"hardware_accelerated\":true,\"input\":{\"keyboard\":true,\"pointer\":true}}");
        DesktopGraphicsEvidence evidence = DesktopGraphicsEvidence.read(status);
        assertTrue(evidence.interactive());
        assertTrue(evidence.pixman());
        assertTrue(evidence.gpu().isHardwareAccelerated());
        assertEquals(UmlGpuCapabilityEvaluator.Tier.BASIC_3D, evidence.gpu().tier());
        status.getJSONObject("input").put("pointer", false);
        assertTrue(DesktopGraphicsEvidence.read(status).captured());
        assertFalse(DesktopGraphicsEvidence.read(status).interactive());
        status.put("capture_width", 4096).put("capture_height", 4096);
        assertFalse(DesktopGraphicsEvidence.read(status).captured());
        assertNull(DesktopGraphicsEvidence.read(status).gpu());
    }

    @Test
    public void applyDesktopEvidenceParsesUmlGpuReceiptAndRejectsSoftwareSpoofing() throws Exception {
        FakeSession session = registeredSession();
        session.channel = new FakeChannel();
        ScriptedClient client = new ScriptedClient();
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());

        FakeHost host = new FakeHost();
        RecordingFailureSink sink = new RecordingFailureSink();
        DesktopSessionCoordinator coordinator = coordinator(session, host, sink, new DirectExecutor());
        List<UmlGpuCapabilityEvaluator.RuntimeVerdict> observedVerdicts = new ArrayList<>();
        coordinator.setUmlGpuVerdictListener(observedVerdicts::add);
        coordinator.onForeground();
        DesktopControlClient control = DesktopControlClient.of(client.client);

        String verified = "\"version\":1,\"profile\":\"desktop-labwc\",\"installed\":true,"
                + "\"protocols\":\"verified\",\"capture\":\"verified\",";
        org.json.JSONObject vulkanPayload = new org.json.JSONObject(
                "{" + verified + "\"state\":\"ready\",\"generation\":\"" + GENERATION_A
                        + "\",\"capture_generation\":\"" + GENERATION_A
                        + "\",\"capture_width\":1920,\"capture_height\":1080,"
                        + "\"renderer\":\"vulkan-zink\",\"gl_version\":\"4.5\","
                        + "\"vk_api_version\":\"1.3.275\",\"hardware_accelerated\":true,"
                        + "\"fallback_reason\":\"\"}");
        assertTrue(coordinator.applyDesktopEvidence(vulkanPayload, session, control, 1L));
        assertEquals(1, session.gpuReceipts.size());
        UmlGpuRuntimeReceipt vulkanReceipt = session.gpuReceipts.get(0);
        assertEquals("vulkan-zink", vulkanReceipt.renderer());
        assertEquals("4.5", vulkanReceipt.glVersion());
        assertEquals("1.3.275", vulkanReceipt.vkApiVersion());
        assertTrue(vulkanReceipt.isHardwareAccelerated());
        assertEquals(1, observedVerdicts.size());
        assertEquals(UmlGpuCapabilityEvaluator.RuntimeState.ACTIVE, observedVerdicts.get(0).state());
        assertTrue(observedVerdicts.get(0).hardwareAccelerated());

        // Forged lavapipe claiming hardware_accelerated=true must fail closed to software fallback.
        org.json.JSONObject forgedLavapipe = new org.json.JSONObject(
                "{" + verified + "\"state\":\"ready\",\"generation\":\"" + GENERATION_A
                        + "\",\"capture_generation\":\"" + GENERATION_A
                        + "\",\"capture_width\":1920,\"capture_height\":1080,"
                        + "\"renderer\":\"lavapipe\",\"gl_version\":\"4.5\","
                        + "\"vk_api_version\":\"1.3.0\",\"hardware_accelerated\":true,"
                        + "\"fallback_reason\":\"NONE\"}");
        assertTrue(coordinator.applyDesktopEvidence(forgedLavapipe, session, control, 1L));
        assertEquals(2, session.gpuReceipts.size());
        assertFalse(session.gpuReceipts.get(1).isHardwareAccelerated());
        assertEquals(2, observedVerdicts.size());
        assertEquals(UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK, observedVerdicts.get(1).state());
        assertFalse(observedVerdicts.get(1).hardwareAccelerated());

        // Stale lifecycle must not update GPU receipt.
        org.json.JSONObject stalePayload = new org.json.JSONObject(
                "{\"state\":\"ready\",\"renderer\":\"vulkan-zink\",\"hardware_accelerated\":true}");
        assertFalse(coordinator.applyDesktopEvidence(stalePayload, session, control, 999L));
        assertEquals(2, session.gpuReceipts.size());

        // A new capture without GPU fields, a stale generation or a stopped
        // compositor must retire a previous GPU badge even with the same boot.
        for (String field : List.of("renderer", "hardware_accelerated", "capture_generation",
                "protocols", "capture", "capture_width", "state")) {
            assertTrue(coordinator.applyDesktopEvidence(vulkanPayload, session, control, 1L));
            assertTrue(session.umlGpuRuntimeVerdict().hardwareAccelerated());
            org.json.JSONObject next = new org.json.JSONObject(vulkanPayload.toString());
            switch (field) {
                case "renderer" -> next.put(field, "virgl");
                case "hardware_accelerated" -> next.put(field, "true");
                case "capture_generation" -> next.put(field, GENERATION_B);
                case "capture_width" -> next.put(field, 0);
                case "state" -> next.put(field, "installed");
                default -> next.remove(field);
            }
            coordinator.applyDesktopEvidence(next, session, control, 1L);
            assertFalse(field, session.umlGpuRuntimeVerdict().hardwareAccelerated());
            assertFalse(field, observedVerdicts.get(observedVerdicts.size() - 1).hardwareAccelerated());
        }
        assertTrue(coordinator.applyDesktopEvidence(vulkanPayload, session, control, 1L));
        org.json.JSONObject noGraphics = new org.json.JSONObject(vulkanPayload.toString());
        for (String key : List.of("renderer", "hardware_accelerated", "gl_version", "vk_api_version", "fallback_reason")) {
            noGraphics.remove(key);
        }
        assertTrue(coordinator.applyDesktopEvidence(noGraphics, session, control, 1L));
        assertEquals(UmlGpuCapabilityEvaluator.RuntimeState.PENDING_GUEST_PROBE,
                session.umlGpuRuntimeVerdict().state());
        assertFalse(observedVerdicts.get(observedVerdicts.size() - 1).hardwareAccelerated());
    }

    @Test
    public void zrleLiveResizeQuiescesRfbBeforeDisplayModeAndReconnectsOnNewAndNoOpAndRejected() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        channel.connected = true;
        session.channel = channel;
        session.requiresVerifiedCaptureGeneration = true;
        session.canUpdateCaptureOnLiveStream = false;
        session.quiesceReturnValue = true;
        session.desktopTransportEpoch = 1L;

        ScriptedClient client = new ScriptedClient(
                "ORCHESTELLA/OK display",
                "ORCHESTELLA/OK features " + evidencePayload(GENERATION_B, "awaiting-frame"),
                "ORCHESTELLA/OK display",
                "ORCHESTELLA/OK features " + evidencePayload(GENERATION_B, "awaiting-frame"),
                "ORCHESTELLA/ERROR resize-unavailable",
                "ORCHESTELLA/OK features " + evidencePayload(GENERATION_B, "ready"));
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());

        DesktopSessionCoordinator coordinator = coordinator(
                session, new FakeHost(), new RecordingFailureSink(), new DirectExecutor());
        coordinator.onForeground();

        // 1. Normal ZRLE resize: quiesces old RFB before DISPLAY MODE, then STATUS reconnects new gen.
        assertTrue(coordinator.requestLiveResize(1920, 1080, 2.0));
        assertEquals(1, session.quiesceCalls);
        assertEquals(1, session.reconnectCalls.size());
        assertEquals(GENERATION_B, coordinator.observedGenerationForTest());

        // 2. No-op same-size resize (same generation returned by STATUS): still restores quiesced RFB.
        channel.connected = true;
        assertTrue(coordinator.requestLiveResize(1920, 1080, 2.0));
        assertEquals(2, session.quiesceCalls);
        assertEquals(2, session.reconnectCalls.size());

        // 3. Rejected DISPLAY MODE after quiesce: immediately restores RFB instead of leaving blank screen.
        channel.connected = true;
        assertTrue(coordinator.requestLiveResize(1080, 1920, 2.0));
        assertEquals(3, session.quiesceCalls);
        assertEquals(3, session.reconnectCalls.size());
    }

    @Test
    public void shmLiveResizeNeverQuiescesActiveStream() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        channel.connected = true;
        session.channel = channel;
        session.requiresVerifiedCaptureGeneration = true;
        session.canUpdateCaptureOnLiveStream = true;
        session.quiesceReturnValue = true;
        session.desktopTransportEpoch = 1L;

        ScriptedClient client = new ScriptedClient(
                "ORCHESTELLA/OK display",
                "ORCHESTELLA/OK features " + evidencePayload(GENERATION_B, "awaiting-frame"));
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());

        DesktopSessionCoordinator coordinator = coordinator(
                session, new FakeHost(), new RecordingFailureSink(), new DirectExecutor());
        coordinator.onForeground();

        assertTrue(coordinator.requestLiveResize(1920, 1080, 2.0));
        assertEquals("SHM live stream must not be quiesced on resize", 0, session.quiesceCalls);
        assertEquals("SHM generation update stays in-band without reconnect", 0, session.reconnectCalls.size());
        assertTrue(channel.connected);
    }

    @Test
    public void scheduledPollSkipsDuringActiveResizeThrottlesSteadyReadyAndWakesOnRelayEpoch() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        channel.connected = true;
        session.channel = channel;
        session.desktopTransportEpoch = 1L;
        String readyPayload = "ORCHESTELLA/OK features " + evidencePayload(GENERATION_A, "ready");
        ScriptedClient client = new ScriptedClient(readyPayload, readyPayload, readyPayload);
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());

        AtomicLong clockNs = new AtomicLong(TimeUnit.SECONDS.toNanos(10));
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
                session, instanceId, channel, 1920, 1080, 1.0,
                new FakeHost(), new RecordingFailureSink(), new DirectExecutor(),
                target -> DesktopControlClient.of(target.bridgeClient()),
                clockNs::get);
        coordinator.onForeground();

        // First scheduled tick runs immediately and records steady-state healthy ready.
        coordinator.pollScheduledTick();
        assertEquals(1, session.reconnectCalls.size());

        // 1 s later while healthy steady-state: throttled (no second STATUS RPC yet).
        clockNs.addAndGet(TimeUnit.SECONDS.toNanos(1));
        int reqsBeforeThrottle = client.requests().length();
        coordinator.pollScheduledTick();
        assertEquals(reqsBeforeThrottle, client.requests().length());

        // Active resize in flight (<2s): scheduled tick defers even after 4s steady window.
        clockNs.addAndGet(TimeUnit.SECONDS.toNanos(5));
        coordinator.enqueueResize(1080, 1920, 2.0);
        coordinator.pollScheduledTick();
        assertEquals(reqsBeforeThrottle, client.requests().length());

        // Complete resize, then bump relay epoch (network switch): wakes immediately without waiting 4s.
        coordinator.onResizeCompositorApplied(1L, true);
        coordinator.confirmFrame(frameOf(1080, 1920));
        clockNs.addAndGet(TimeUnit.MILLISECONDS.toNanos(500));
        session.desktopTransportEpoch = 2L;
        coordinator.pollScheduledTick();
        assertTrue(client.requests().length() > reqsBeforeThrottle);
        assertEquals(2, session.reconnectCalls.size());
    }

    @Test
    public void duplicateIdenticalStartupResizeBetweenSurfaceAndNegotiationDoesNotDropStaleConfirmation() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        channel.connected = true;
        session.channel = channel;
        ScriptedClient client = new ScriptedClient("ORCHESTELLA/OK display");
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());

        // Defer live resize execution so it stays in-flight while negotiateOnce runs.
        DirectExecutor deferredExecutor = new DirectExecutor();
        deferredExecutor.deferExecutions = true;
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
                session, instanceId, channel, 1080, 2400, 2.0,
                new FakeHost(), new RecordingFailureSink(), deferredExecutor);
        coordinator.onForeground();

        // 1. SurfaceChanged debounced resize enqueues 1080x2400@2.0 (in-flight, not yet applied).
        assertTrue(coordinator.requestLiveResize(1080, 2400, 2.0));
        assertEquals(1, deferredExecutor.deferredCommands.size());

        // 2. Concurrent duplicate requestLiveResize for same in-flight dimensions is coalesced.
        assertTrue(coordinator.requestLiveResize(1080, 2400, 2.0));
        assertEquals(1, deferredExecutor.deferredCommands.size());

        // 3. Concurrent negotiateOnce for same initial 1080x2400@2.0 skips duplicate DISPLAY MODE.
        coordinator.negotiateOnce(session, coordinator.generationForTest());
        assertEquals(1L, coordinator.latestResizeTelemetry().generation());
        assertEquals(0, coordinator.latestResizeTelemetry().staleConfirmationsDropped());

        // 4. Original in-flight resize completes cleanly with 0 stale confirmations dropped.
        deferredExecutor.deferredCommands.remove(0).run();
        assertTrue(coordinator.latestResizeTelemetry().isCompositorApplied());
        assertEquals(0, coordinator.latestResizeTelemetry().staleConfirmationsDropped());
    }

    @Test
    public void rejectedLiveResizeDoesNotPoisonSameViewportRetryOrStartupNegotiationOrPolling() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        channel.connected = true;
        session.channel = channel;
        ScriptedClient client = new ScriptedClient(
                "ORCHESTELLA/ERROR desktop-not-running",
                "ORCHESTELLA/OK features " + evidencePayload(GENERATION_A, "ready"),
                "ORCHESTELLA/OK display",
                "ORCHESTELLA/ERROR busy",
                "ORCHESTELLA/OK display");
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());

        AtomicLong clockNs = new AtomicLong(TimeUnit.SECONDS.toNanos(10));
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
                session, instanceId, channel, 1080, 2400, 2.0,
                new FakeHost(), new RecordingFailureSink(), new DirectExecutor(),
                target -> DesktopControlClient.of(target.bridgeClient()),
                clockNs::get);
        coordinator.onForeground();

        // 1. Early requestLiveResize fails (e.g. desktop-not-running before startup completes).
        assertTrue(coordinator.requestLiveResize(1080, 2400, 2.0));
        assertFalse(coordinator.latestResizeTelemetry().isCompositorApplied());
        assertEquals(1L, coordinator.latestResizeTelemetry().generation());

        // 2. Scheduled poll must NOT defer for 2s on an already-rejected resize.
        clockNs.addAndGet(TimeUnit.MILLISECONDS.toNanos(200));
        coordinator.pollScheduledTick();
        assertEquals("Rejected resize must not suppress STATUS polling", 1, session.reconnectCalls.size());

        // 3. Startup negotiateOnce for the exact same viewport must NOT skip DISPLAY MODE after earlier rejection.
        coordinator.negotiateOnce(session, coordinator.generationForTest());
        assertEquals("negotiateOnce must issue a fresh generation after prior rejection",
                2L, coordinator.latestResizeTelemetry().generation());
        assertTrue("negotiateOnce DISPLAY MODE must succeed",
                coordinator.latestResizeTelemetry().isCompositorApplied());

        // 4. A later rejected live resize must NOT poison an immediate retry for the same viewport.
        assertTrue(coordinator.requestLiveResize(2400, 1080, 2.0));
        assertEquals(3L, coordinator.latestResizeTelemetry().generation());
        assertFalse(coordinator.latestResizeTelemetry().isCompositorApplied());

        assertTrue(coordinator.requestLiveResize(2400, 1080, 2.0));
        assertEquals("Retry of rejected viewport must not be coalesced/dropped",
                4L, coordinator.latestResizeTelemetry().generation());
        assertTrue("Retry DISPLAY MODE must apply cleanly",
                coordinator.latestResizeTelemetry().isCompositorApplied());
    }

    @Test
    public void quiescedRfbRecoversOnNextScheduledPollWhenImmediatePostResizeStatusFails() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        channel.connected = true;
        session.channel = channel;
        session.requiresVerifiedCaptureGeneration = true;
        session.canUpdateCaptureOnLiveStream = false;
        session.quiesceReturnValue = true;
        session.desktopTransportEpoch = 1L;

        String payloadA = evidencePayload(GENERATION_A, "ready");
        ScriptedClient client = new ScriptedClient(
                // Initial steady-state STATUS
                "ORCHESTELLA/OK features " + payloadA,
                // Case A: rejected DISPLAY MODE + transient immediate STATUS error + next tick STATUS
                "ORCHESTELLA/ERROR resize-unavailable",
                "ORCHESTELLA/ERROR busy",
                "ORCHESTELLA/OK features " + payloadA,
                // Case B: accepted no-op same-size DISPLAY MODE + transient immediate STATUS error + next tick STATUS
                "ORCHESTELLA/OK display",
                "ORCHESTELLA/ERROR busy",
                "ORCHESTELLA/OK features " + payloadA);
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());

        AtomicLong clockNs = new AtomicLong(TimeUnit.SECONDS.toNanos(10));
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
                session, instanceId, channel, 1920, 1080, 2.0,
                new FakeHost(), new RecordingFailureSink(), new DirectExecutor(),
                target -> DesktopControlClient.of(target.bridgeClient()),
                clockNs::get);
        coordinator.onForeground();
        coordinator.pollScheduledTick();
        assertEquals(1, session.reconnectCalls.size());

        // Case A: rejected resize after quiesce + immediate STATUS error -> next tick must restore RFB immediately.
        clockNs.addAndGet(TimeUnit.MILLISECONDS.toNanos(500));
        assertTrue(coordinator.requestLiveResize(1080, 1920, 2.0));
        assertEquals(1, session.quiesceCalls);
        assertEquals("Immediate STATUS failed so RFB is still disconnected", 1, session.reconnectCalls.size());
        channel.connected = false;

        clockNs.addAndGet(TimeUnit.MILLISECONDS.toNanos(200));
        coordinator.pollScheduledTick();
        assertEquals("Next scheduled poll must restore quiesced RFB even when generation is unchanged",
                2, session.reconnectCalls.size());

        // Case B: accepted no-op same-size resize after quiesce + immediate STATUS error -> next tick restores RFB.
        channel.connected = true;
        clockNs.addAndGet(TimeUnit.MILLISECONDS.toNanos(500));
        assertTrue(coordinator.requestLiveResize(1920, 1080, 2.0));
        assertEquals(2, session.quiesceCalls);
        assertEquals(2, session.reconnectCalls.size());
        channel.connected = false;

        clockNs.addAndGet(TimeUnit.MILLISECONDS.toNanos(200));
        coordinator.pollScheduledTick();
        assertEquals("Next scheduled poll must restore quiesced RFB after no-op resize with transient STATUS failure",
                3, session.reconnectCalls.size());
    }

    @Test
    public void supersededZrleResizeKeepsRfbQuiescedUntilLatestDisplayModeCompletes() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        channel.connected = true;
        session.channel = channel;
        session.requiresVerifiedCaptureGeneration = true;
        session.canUpdateCaptureOnLiveStream = false;
        session.quiesceReturnValue = true;
        session.desktopTransportEpoch = 1L;

        ScriptedClient client = new ScriptedClient(
                "ORCHESTELLA/OK display",
                "ORCHESTELLA/OK features " + evidencePayload(GENERATION_B, "awaiting-frame"));
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());

        DirectExecutor deferred = new DirectExecutor();
        deferred.deferExecutions = true;
        AtomicLong clockNs = new AtomicLong(TimeUnit.SECONDS.toNanos(20));
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
                session, instanceId, channel, 1920, 1080, 2.0,
                new FakeHost(), new RecordingFailureSink(), deferred,
                target -> DesktopControlClient.of(target.bridgeClient()),
                clockNs::get);
        coordinator.onForeground();

        // Enqueue gen 1 and gen 2 back-to-back before gen 1 finishes.
        assertTrue(coordinator.requestLiveResize(2400, 1080, 2.0));
        assertTrue(coordinator.requestLiveResize(1080, 2400, 2.0));
        assertEquals(2, deferred.deferredCommands.size());

        // Gen 1 executes and is immediately superseded; gen 2 is still pending.
        deferred.deferredCommands.remove(0).run();
        // A scheduled tick while gen 2 is still pending must defer and not trigger STATUS/reconnect.
        clockNs.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));
        coordinator.pollScheduledTick();
        assertEquals(0, session.reconnectCalls.size());

        // Gen 2 executes, quiesces RFB, applies DISPLAY MODE, and reconnects new generation.
        deferred.deferredCommands.remove(0).run();
        assertEquals(1, session.quiesceCalls);
        assertEquals(1, session.reconnectCalls.size());
        assertEquals(GENERATION_B, coordinator.observedGenerationForTest());
    }

    @Test
    public void wakeFromScreenOffReconcilesLiveViewportInsteadOfLockingStalePortraitMetrics() throws Exception {
        FakeSession session = registeredSession();
        FakeChannel channel = new FakeChannel();
        channel.connected = true;
        session.channel = channel;

        ScriptedClient client = new ScriptedClient(
                "ORCHESTELLA/OK display",
                "ORCHESTELLA/OK display",
                "ORCHESTELLA/OK display");
        session.client = client.client;
        assertTrue(client.client.handshake(TOKEN).accepted());

        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
                session, instanceId, channel, 2400, 1080, 2.0,
                new FakeHost(), new RecordingFailureSink(), new DirectExecutor(),
                target -> DesktopControlClient.of(target.bridgeClient()));

        // Simulate 3x landscape screen-off/wake where DisplayMetrics briefly reports stale portrait 1080x2400
        // while the laid-out safe surface is 2200x1080 (landscape).
        for (int i = 0; i < 3; i++) {
            coordinator.onBackground();
            coordinator.onForeground(1080, 2400);
            coordinator.reconcileForegroundViewport(2200, 1080);
            coordinator.negotiateOnce(session, coordinator.generationForTest());
            DesktopSessionCoordinator.ResizeTelemetrySnapshot snap = coordinator.latestResizeTelemetry();
            assertTrue("Expected landscape width after wake reconciliation, got " + snap.width() + "x" + snap.height(),
                    snap.width() > snap.height());
        }
    }

    // ---------------------------------------------------------------- helpers

    private static DisplayChannel.FrameData frameOf(int width, int height) {
        int stride = width * 4;
        byte[] pixels = new byte[stride * height];
        // Two distinct colors so the presentation gate's uniform-color check passes.
        for (int row = 0; row < height; row++) {
            for (int column = 0; column < width; column++) {
                int offset = row * stride + column * 4;
                boolean alternate = ((row / 8) + (column / 8)) % 2 == 0;
                pixels[offset] = (byte) (alternate ? 20 : 200);
                pixels[offset + 1] = (byte) (alternate ? 40 : 180);
                pixels[offset + 2] = (byte) (alternate ? 60 : 160);
                pixels[offset + 3] = (byte) 255;
            }
        }
        return new DisplayChannel.FrameData(width, height, stride, DisplayChannel.FrameData.FORMAT_RGBA_8888,
                pixels, 1L, System.nanoTime());
    }
}
