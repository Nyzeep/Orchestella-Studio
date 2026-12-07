package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuRuntimeReceipt;
import io.github.nyzeep.orchestella.runtime.contract.BridgeClient;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import io.github.nyzeep.orchestella.runtime.contract.display.DisplayViewportBudget;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * Control-plane coordinator split out of DesktopActivity (G-03): launch negotiation
 * ({@code desktopLaunch} → STATUS polling → {@code applyDesktopEvidence} →
 * {@code displayMode}), evidence polling scheduling, the frame-confirmation path over
 * the presentation gate, and the headless redirect judgment.
 *
 * <p>The {@code displayGeneration}/{@code isCurrentDisplay} guard semantics are preserved
 * verbatim from the pre-split activity: a foreground flip, a generation bump, a session
 * or client replacement, or host teardown invalidates every in-flight negotiation,
 * polling round and frame confirmation. All collaborators are seams — {@link ExecutionSession}
 * (interface), {@link DesktopControlClient} (BridgeClient command surface) and
 * {@link DisplayChannel} (G-02 naming) — so the negotiation state machine runs on the JVM.
 */
public final class DesktopSessionCoordinator {

    /** Host liveness the guard needs from the activity; the activity passes itself through. */
    public interface Host {
        boolean isFinishing();

        boolean isDestroyed();
    }

    /**
     * Negotiation failure surface. The sink runs on the negotiation worker thread and must
     * re-check liveness on the UI thread (via {@link #isCurrentDisplay}) before showing
     * anything — identical to the pre-split activity's posted failure path.
     */
    public interface NegotiationFailureSink {
        void onNegotiationFailed(ExecutionSession target, DesktopControlClient client, long lifecycle, String message);
    }

    /**
     * Immutable three-stage monotonic resize telemetry snapshot (W04·04):
     * Stage 1 ({@code tResizeEnqueuedNs}) -> Stage 2 ({@code tCompositorAppliedNs})
     * -> Stage 3 ({@code tGenerationFirstFramePresentedNs}).
     */
    public record ResizeTelemetrySnapshot(
            long generation,
            int width,
            int height,
            double scale,
            long tResizeEnqueuedNs,
            long tCompositorAppliedNs,
            long tGenerationFirstFramePresentedNs,
            int staleConfirmationsDropped) {

        public static final ResizeTelemetrySnapshot EMPTY =
                new ResizeTelemetrySnapshot(0L, 0, 0, 1.0, 0L, 0L, 0L, 0);

        public boolean isCompositorApplied() {
            return tCompositorAppliedNs != 0L;
        }

        public boolean isFirstFramePresented() {
            return tGenerationFirstFramePresentedNs != 0L;
        }

        public long enqueueToAppliedNanos() {
            return isCompositorApplied() ? Math.max(0L, tCompositorAppliedNs - tResizeEnqueuedNs) : 0L;
        }

        public long appliedToPresentedNanos() {
            return (isCompositorApplied() && isFirstFramePresented())
                    ? Math.max(0L, tGenerationFirstFramePresentedNs - tCompositorAppliedNs)
                    : 0L;
        }

        public long totalNanos() {
            return isFirstFramePresented()
                    ? Math.max(0L, tGenerationFirstFramePresentedNs - tResizeEnqueuedNs)
                    : 0L;
        }
    }

    private final ExecutionSession session;
    private final String instanceId;
    private final DisplayChannel waylandChannel;
    private final int screenWidth;
    private final int screenHeight;
    private final double targetScale;
    private final Host host;
    private final NegotiationFailureSink failureSink;
    private final ScheduledExecutorService displayEvidence;
    private final Function<ExecutionSession, DesktopControlClient> controlClientResolver;
    private final LongSupplier monotonicClockNs;
    private final DesktopPresentationGate presentationGate = new DesktopPresentationGate();
    private final Object resizeTelemetryLock = new Object();
    private volatile Consumer<UmlGpuCapabilityEvaluator.RuntimeVerdict> umlGpuVerdictListener;
    private volatile boolean displayForeground;
    private volatile long displayGeneration;
    private long resizeGenerationSeq;
    private long activeResizeGeneration;
    private int activeResizeWidth;
    private int activeResizeHeight;
    private double activeResizeScale = 1.0;
    private long tResizeEnqueuedNs;
    private long tCompositorAppliedNs;
    private long tGenerationFirstFramePresentedNs;
    private long pendingFirstFramePresentedNs;
    private int staleConfirmationsDropped;

    /** Production constructor: the control client is re-derived from the session at each entry point. */
    public DesktopSessionCoordinator(ExecutionSession session, String instanceId, DisplayChannel waylandChannel,
            int screenWidth, int screenHeight, double targetScale, Host host, NegotiationFailureSink failureSink,
            ScheduledExecutorService displayEvidence) {
        this(session, instanceId, waylandChannel, screenWidth, screenHeight, targetScale, host, failureSink,
                displayEvidence, target -> DesktopControlClient.of(target.bridgeClient()), System::nanoTime);
    }

    /** Test constructor: the resolver injects a controllable control-client seam. */
    public DesktopSessionCoordinator(ExecutionSession session, String instanceId, DisplayChannel waylandChannel,
            int screenWidth, int screenHeight, double targetScale, Host host, NegotiationFailureSink failureSink,
            ScheduledExecutorService displayEvidence,
            Function<ExecutionSession, DesktopControlClient> controlClientResolver) {
        this(session, instanceId, waylandChannel, screenWidth, screenHeight, targetScale, host, failureSink,
                displayEvidence, controlClientResolver, System::nanoTime);
    }

    /** Test constructor: injects both a control-client seam and a monotonic nanosecond clock. */
    public DesktopSessionCoordinator(ExecutionSession session, String instanceId, DisplayChannel waylandChannel,
            int screenWidth, int screenHeight, double targetScale, Host host, NegotiationFailureSink failureSink,
            ScheduledExecutorService displayEvidence,
            Function<ExecutionSession, DesktopControlClient> controlClientResolver,
            LongSupplier monotonicClockNs) {
        this.session = session;
        this.instanceId = instanceId;
        this.waylandChannel = waylandChannel;
        this.screenWidth = screenWidth;
        this.screenHeight = screenHeight;
        this.targetScale = targetScale;
        this.host = host;
        this.failureSink = failureSink;
        this.displayEvidence = displayEvidence;
        this.controlClientResolver = controlClientResolver;
        this.monotonicClockNs = monotonicClockNs != null ? monotonicClockNs : System::nanoTime;
    }

    /**
     * Foreground entry: bumps the generation and arms the guard. The pre-split activity
     * ran the negotiation right after these two writes ({@code onResume}); call
     * {@link #runStartupNegotiation()} separately to preserve that order.
     */
    public void onForeground() {
        displayGeneration++;
        displayForeground = true;
    }

    /** Background exit: disarms the guard and invalidates every in-flight presentation ticket. */
    public void onBackground() {
        displayForeground = false;
        displayGeneration++;
        invalidateActiveResize();
        presentationGate.invalidate();
    }

    /** Activity teardown: stops the shared evidence executor and invalidates the gate. */
    public void onActivityDestroyed() {
        displayForeground = false;
        umlGpuVerdictListener = null;
        if (session instanceof UmlInstanceLauncher.Session umlSession) {
            umlSession.setUmlGpuVerdictChangeListener(null);
        }
        invalidateActiveResize();
        displayEvidence.shutdown();
        presentationGate.invalidate();
    }

    /**
     * Stage 1 of W04·04 resize telemetry: fits raw dimensions via {@link DisplayViewportBudget},
     * advances the monotonic resize generation, and stamps {@code t_resize_enqueued}.
     */
    public long enqueueResize(int rawWidth, int rawHeight, double scale) {
        DisplayViewportBudget.FittedViewport fitted =
                DisplayViewportBudget.fitWithinBudget(rawWidth, rawHeight, scale);
        synchronized (resizeTelemetryLock) {
            long nowNs = monotonicClockNs.getAsLong();
            long generation = ++resizeGenerationSeq;
            activeResizeGeneration = generation;
            activeResizeWidth = fitted.width();
            activeResizeHeight = fitted.height();
            activeResizeScale = fitted.displayScale();
            tResizeEnqueuedNs = nowNs;
            tCompositorAppliedNs = 0L;
            tGenerationFirstFramePresentedNs = 0L;
            pendingFirstFramePresentedNs = 0L;
            return generation;
        }
    }

    /**
     * Stage 2 of W04·04 resize telemetry with strict out-of-order and lifecycle guarding.
     * Delayed confirmations from superseded or background-invalidated generations are dropped
     * and never overwrite the current generation's state.
     */
    public boolean onResizeCompositorApplied(long generation, boolean accepted) {
        ResizeTelemetrySnapshot completed = null;
        synchronized (resizeTelemetryLock) {
            if (!displayForeground || generation <= 0L || generation != activeResizeGeneration) {
                if (generation > 0L && (generation < activeResizeGeneration
                        || (activeResizeGeneration == 0L && generation <= resizeGenerationSeq))) {
                    staleConfirmationsDropped++;
                }
                return false;
            }
            if (!accepted || tCompositorAppliedNs != 0L) {
                return false;
            }
            long nowNs = monotonicClockNs.getAsLong();
            tCompositorAppliedNs = Math.max(nowNs, tResizeEnqueuedNs);
            if (pendingFirstFramePresentedNs != 0L && tGenerationFirstFramePresentedNs == 0L) {
                tGenerationFirstFramePresentedNs = Math.max(tCompositorAppliedNs, pendingFirstFramePresentedNs);
                pendingFirstFramePresentedNs = 0L;
                completed = snapshotLocked();
            }
        }
        if (completed != null) {
            logResizeBench(completed);
        }
        return true;
    }

    /**
     * Non-blocking live resize entry point for {@link WaylandSurfaceController} and
     * {@link DesktopSurfaceController}: enqueues a monotonic generation and dispatches
     * {@code DISPLAY MODE} on the coordinator's background executor.
     */
    public boolean requestLiveResize(int width, int height, double scale) {
        ExecutionSession target = session;
        DesktopControlClient client = target != null ? controlClientResolver.apply(target) : null;
        long lifecycle = displayGeneration;
        if (client == null || !client.isReady() || !isCurrentDisplay(target, client, lifecycle)) {
            return false;
        }
        if (width < DisplayViewportBudget.MIN_EDGE || height < DisplayViewportBudget.MIN_EDGE) {
            return false;
        }
        DisplayViewportBudget.FittedViewport fitted =
                DisplayViewportBudget.fitWithinBudget(width, height, scale);
        long resizeGen = enqueueResize(fitted.width(), fitted.height(), fitted.displayScale());
        try {
            displayEvidence.execute(() -> {
                if (!isCurrentDisplay(target, client, lifecycle) || !isActiveResizeGeneration(resizeGen)) {
                    onResizeCompositorApplied(resizeGen, false);
                    return;
                }
                boolean applied = false;
                try {
                    BridgeClient.Result result = client.displayMode(
                            fitted.width(), fitted.height(), fitted.displayScale());
                    applied = result.accepted() && isCurrentDisplay(target, client, lifecycle);
                } catch (Exception ignored) {
                    applied = false;
                }
                onResizeCompositorApplied(resizeGen, applied);
            });
            return true;
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            onResizeCompositorApplied(resizeGen, false);
            return false;
        }
    }

    /** Returns an immutable snapshot of the latest three-stage resize telemetry. */
    public ResizeTelemetrySnapshot latestResizeTelemetry() {
        synchronized (resizeTelemetryLock) {
            return snapshotLocked();
        }
    }

    private ResizeTelemetrySnapshot snapshotLocked() {
        return new ResizeTelemetrySnapshot(
                activeResizeGeneration,
                activeResizeWidth,
                activeResizeHeight,
                activeResizeScale,
                tResizeEnqueuedNs,
                tCompositorAppliedNs,
                tGenerationFirstFramePresentedNs,
                staleConfirmationsDropped);
    }

    static String formatResizeBenchLine(ResizeTelemetrySnapshot snapshot) {
        long enqueueToCompositorMs = TimeUnit.NANOSECONDS.toMillis(snapshot.enqueueToAppliedNanos());
        long compositorToFirstFrameMs = TimeUnit.NANOSECONDS.toMillis(snapshot.appliedToPresentedNanos());
        long totalMs = TimeUnit.NANOSECONDS.toMillis(snapshot.totalNanos());
        return String.format(
                java.util.Locale.US,
                "gen=%d size=%dx%d enqueueToCompositorMs=%d compositorToFirstFrameMs=%d totalMs=%d staleDropped=%d",
                snapshot.generation(),
                snapshot.width(),
                snapshot.height(),
                enqueueToCompositorMs,
                compositorToFirstFrameMs,
                totalMs,
                snapshot.staleConfirmationsDropped());
    }

    private static void logResizeBench(ResizeTelemetrySnapshot snapshot) {
        if (!BuildConfig.IS_ISOLATED_QA_BUILD || snapshot == null) {
            return;
        }
        try {
            android.util.Log.i("OrchestellaResizeBench", formatResizeBenchLine(snapshot));
        } catch (RuntimeException ignored) {
            // Plain JVM unit tests use the unmocked android.jar stub.
        }
    }

    private void invalidateActiveResize() {
        synchronized (resizeTelemetryLock) {
            activeResizeGeneration = 0L;
            activeResizeWidth = 0;
            activeResizeHeight = 0;
            tResizeEnqueuedNs = 0L;
            tCompositorAppliedNs = 0L;
            tGenerationFirstFramePresentedNs = 0L;
            pendingFirstFramePresentedNs = 0L;
        }
    }

    private boolean isActiveResizeGeneration(long generation) {
        synchronized (resizeTelemetryLock) {
            return displayForeground && generation > 0L && generation == activeResizeGeneration;
        }
    }

    private void recordResizeFirstFramePresented(DisplayChannel.FrameData frame) {
        if (frame == null || !displayForeground || (host != null && (host.isFinishing() || host.isDestroyed()))) {
            return;
        }
        ResizeTelemetrySnapshot completed = null;
        synchronized (resizeTelemetryLock) {
            if (!displayForeground
                    || activeResizeGeneration <= 0L
                    || tGenerationFirstFramePresentedNs != 0L) {
                return;
            }
            if (frame.width() != activeResizeWidth || frame.height() != activeResizeHeight) {
                return;
            }
            long nowNs = monotonicClockNs.getAsLong();
            if (tCompositorAppliedNs != 0L) {
                tGenerationFirstFramePresentedNs = Math.max(nowNs, tCompositorAppliedNs);
                completed = snapshotLocked();
            } else if (tResizeEnqueuedNs != 0L && pendingFirstFramePresentedNs == 0L) {
                // RFB delivered and rendered the resized WxH frame before the control bridge ack returned.
                pendingFirstFramePresentedNs = Math.max(nowNs, tResizeEnqueuedNs);
            }
        }
        if (completed != null) {
            logResizeBench(completed);
        }
    }

    /**
     * Headless redirect judgment: an instance without a Wayland channel cannot host the
     * graphical desktop, so the activity offers the terminal hand-off instead.
     */
    public boolean isHeadlessInstance() {
        return session == null || session.displayChannel() == null;
    }

    /** The frame-confirmation observer for the surface renderer; owns the presentation gate semantics. */
    public void confirmFrame(DisplayChannel.FrameData frame) {
        recordResizeFirstFramePresented(frame);
        ExecutionSession target = session;
        DesktopControlClient client = target != null ? controlClientResolver.apply(target) : null;
        long lifecycle = displayGeneration;
        if (client == null || !isCurrentDisplay(target, client, lifecycle)) return;
        DesktopPresentationGate.Confirmation ticket = presentationGate.begin(frame);
        if (ticket == null) return;
        try {
            displayEvidence.execute(() -> {
                boolean accepted = false;
                try {
                    if (isCurrentDisplay(target, client, lifecycle) && presentationGate.isCurrent(ticket)) {
                        accepted = client.confirmDesktopFrame(ticket.generation()).accepted()
                                && isCurrentDisplay(target, client, lifecycle);
                    }
                } catch (Exception ignored) {
                    // The failed confirm is not silent: finish(ticket, accepted=false)
                    // below is the failure surface the presentation gate already records.
                }
                presentationGate.finish(ticket, accepted);
            });
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            presentationGate.finish(ticket, false);
        }
    }

    /** Starts the 1 s STATUS evidence polling loop on the shared evidence executor. */
    public void startEvidencePolling() {
        displayEvidence.scheduleWithFixedDelay(this::pollOnce, 1, 1, TimeUnit.SECONDS);
    }

    /** One polling round; also the test seam for the scheduled loop body. */
    void pollOnce() {
        ExecutionSession target = session;
        DesktopControlClient client = target != null ? controlClientResolver.apply(target) : null;
        long lifecycle = displayGeneration;
        if (client == null || !client.isReady() || !isCurrentDisplay(target, client, lifecycle)) return;
        try {
            BridgeClient.Result state = client.feature("STATUS", "desktop-labwc");
            if (state.accepted())
                applyDesktopEvidence(new org.json.JSONObject(state.payload()), target, client, lifecycle);
        } catch (Exception ignored) {
            // Polling probe: a failed round only skips one evidence refresh and the
            // next tick retries, so no error path or state reset belongs here.
        }
    }

    /** Re-runs the launch negotiation on a dedicated worker thread, once per foreground entry. */
    public void runStartupNegotiation() {
        ExecutionSession target = session;
        long lifecycle = displayGeneration;
        if (target == null) return;
        new Thread(() -> negotiateOnce(target, lifecycle), "desktop-launch-and-mode-negotiation").start();
    }

    /** The negotiation body; split out of the thread spawn so JVM tests drive it directly. */
    void negotiateOnce(ExecutionSession target, long lifecycle) {
        DesktopControlClient client = controlClientResolver.apply(target);
        if (client == null) return;
        try {
            long startupDeadline = System.nanoTime() + TimeUnit.MILLISECONDS
                    .toNanos(BridgeClient.DEFAULT_STARTUP_TIMEOUT_MS);
            while (isCurrentDisplay(target, client, lifecycle) && !client.isReady()
                    && System.nanoTime() < startupDeadline) {
                client.awaitReady(1000L);
            }
            if (!isCurrentDisplay(target, client, lifecycle) || !client.isReady()) return;
            if (waylandChannel == null) throw new IOException("显示通道在当前实例不可用");
            if (!waylandChannel.isConnected()) {
                BridgeClient.Result launched = client.desktopLaunch();
                if (!launched.accepted()) throw new IOException(launched.responseKind());
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
                boolean attached = false;
                while (isCurrentDisplay(target, client, lifecycle) && System.nanoTime() < deadline) {
                    BridgeClient.Result result = client.feature("STATUS", "desktop-labwc");
                    if (!result.accepted()) throw new IOException(result.responseKind());
                    org.json.JSONObject guest = new org.json.JSONObject(result.payload());
                    String state = guest.optString("state");
                    if ("failed".equals(state) || "cancelled".equals(state))
                        throw new IOException(guest.optString("reason", "桌面启动失败"));
                    if ("awaiting-frame".equals(state) || "ready".equals(state)) {
                        attached = applyDesktopEvidence(guest, target, client, lifecycle);
                        if (!attached && isCurrentDisplay(target, client, lifecycle))
                            throw new IOException("显示连接请求未受理");
                        break;
                    }
                    Thread.sleep(500);
                }
                if (!isCurrentDisplay(target, client, lifecycle)) return;
                if (!attached) throw new IOException("桌面启动超过期限，请返回终端查看 guest 状态");
            }
            if (!isCurrentDisplay(target, client, lifecycle)) return;
            DisplayViewportBudget.FittedViewport fitted =
                    DesktopSurfaceController.negotiateViewport(screenWidth, screenHeight, targetScale);
            long resizeGen = enqueueResize(fitted.width(), fitted.height(), fitted.displayScale());
            BridgeClient.Result mode = client.displayMode(
                    fitted.width(), fitted.height(), fitted.displayScale());
            onResizeCompositorApplied(resizeGen, mode.accepted() && isCurrentDisplay(target, client, lifecycle));
            if (!mode.accepted()) throw new IOException(mode.responseKind());
        } catch (Exception failure) {
            failureSink.onNegotiationFailed(target, client, lifecycle,
                    "桌面连接失败：" + failure.getMessage() + "。可返回终端查看日志。");
        }
    }

    /**
     * The display guard, preserved verbatim from the pre-split activity: foreground flag,
     * generation match, session identity (field and registry), client identity and host
     * liveness must all agree, or every in-flight operation aborts.
     */
    public boolean isCurrentDisplay(ExecutionSession target, DesktopControlClient client, long lifecycle) {
        return displayForeground && displayGeneration == lifecycle && session == target
                && ExecutionSessionRegistry.get(instanceId) == target && target.bridgeClient() == client.raw()
                && !host.isFinishing() && !host.isDestroyed();
    }

    /**
     * Registers an optional listener notified whenever desktop evidence or a live host GPU
     * supervisor fallback updates the UML GPU runtime verdict.
     */
    public void setUmlGpuVerdictListener(Consumer<UmlGpuCapabilityEvaluator.RuntimeVerdict> listener) {
        this.umlGpuVerdictListener = listener;
        if (session instanceof UmlInstanceLauncher.Session umlSession) {
            if (listener == null) {
                umlSession.setUmlGpuVerdictChangeListener(null);
            } else {
                umlSession.setUmlGpuVerdictChangeListener(verdict -> {
                    Consumer<UmlGpuCapabilityEvaluator.RuntimeVerdict> current = this.umlGpuVerdictListener;
                    if (current != null
                            && session != null
                            && ExecutionSessionRegistry.get(instanceId) == session
                            && (host == null || (!host.isFinishing() && !host.isDestroyed()))) {
                        current.accept(verdict);
                    }
                });
            }
        }
    }

    /**
     * Parses W04-08 UML GPU graphics fields from a {@code FEATURE STATUS desktop-labwc} JSON payload,
     * or returns {@code null} when the payload carries no graphics evidence keys.
     */
    static UmlGpuRuntimeReceipt parseUmlGpuRuntimeReceipt(org.json.JSONObject guest) {
        if (guest == null) {
            return null;
        }
        String[] keys = {
            "renderer",
            "graphics_backend",
            "graphicsBackend",
            "gl_version",
            "glVersion",
            "vk_api_version",
            "vkApiVersion",
            "hardware_accelerated",
            "hardwareAccelerated",
            "fallback_reason",
            "fallbackReason",
            "blender_gl43_supported",
            "blenderGl43Supported",
            "blender_vk12_supported",
            "blenderVk12Supported"
        };
        Map<String, Object> fields = null;
        for (String key : keys) {
            if (guest.has(key) && !guest.isNull(key)) {
                if (fields == null) {
                    fields = new LinkedHashMap<>();
                }
                fields.put(key, guest.opt(key));
            }
        }
        return fields == null ? null : UmlGpuRuntimeReceipt.fromMap(fields);
    }

    /**
     * Applies one STATUS evidence round: only fresh, verified guest capture generations
     * drive a display reconnect; anything else invalidates the presentation gate.
     */
    synchronized boolean applyDesktopEvidence(org.json.JSONObject guest, ExecutionSession target,
            DesktopControlClient client, long lifecycle) {
        if (!isCurrentDisplay(target, client, lifecycle)) return false;
        UmlGpuRuntimeReceipt gpuReceipt = parseUmlGpuRuntimeReceipt(guest);
        if (gpuReceipt != null) {
            target.updateUmlGpuRuntimeReceipt(gpuReceipt);
            Consumer<UmlGpuCapabilityEvaluator.RuntimeVerdict> listener = umlGpuVerdictListener;
            if (listener != null) {
                listener.accept(target.umlGpuRuntimeVerdict());
            }
        }
        String state = guest.optString("state");
        if (!"awaiting-frame".equals(state) && !"ready".equals(state)) {
            target.markDesktopFeatureReady(GuestFeatureSessionPolicy.isDesktopFeatureReadyState(state));
            presentationGate.invalidate();
            return false;
        }
        target.markDesktopFeatureReady(true);
        boolean changed = presentationGate.observe(guest.optString("generation"), guest.optString("capture_generation"),
                guest.optInt("capture_width"), guest.optInt("capture_height"), System.nanoTime());
        if (changed) {
            target.onDisplayGenerationObserved(guest.optString("generation"));
            org.json.JSONObject inputs = guest.optJSONObject("input");
            boolean keyboard = inputs != null && inputs.optBoolean("keyboard");
            boolean unicodeText = keyboard && (!inputs.has("unicodeText") || inputs.optBoolean("unicodeText"));
            boolean pointer = inputs != null && inputs.optBoolean("pointer");
            return session.reconnectDisplay(keyboard, unicodeText, pointer);
        }
        return session.displayChannel() != null;
    }

    /** Test seam: the current display generation. */
    long generationForTest() {
        return displayGeneration;
    }

    /** Test seam: the guest generation the presentation gate currently holds, or null. */
    String observedGenerationForTest() {
        return presentationGate.observedGenerationForTest();
    }
}
