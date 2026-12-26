package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuRuntimeReceipt;
import io.github.nyzeep.orchestella.runtime.contract.BridgeClient;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import io.github.nyzeep.orchestella.runtime.contract.display.DisplayViewportBudget;
import java.io.IOException;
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
            int staleConfirmationsDropped,
            String confirmedCaptureGeneration) {

        public ResizeTelemetrySnapshot(
                long generation,
                int width,
                int height,
                double scale,
                long tResizeEnqueuedNs,
                long tCompositorAppliedNs,
                long tGenerationFirstFramePresentedNs,
                int staleConfirmationsDropped) {
            this(generation, width, height, scale, tResizeEnqueuedNs, tCompositorAppliedNs,
                    tGenerationFirstFramePresentedNs, staleConfirmationsDropped, null);
        }

        public static final ResizeTelemetrySnapshot EMPTY =
                new ResizeTelemetrySnapshot(0L, 0, 0, 1.0, 0L, 0L, 0L, 0, null);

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

    private static final long ACTIVE_RESIZE_POLL_DEFER_NS = TimeUnit.SECONDS.toNanos(2);
    private static final long STEADY_STATE_POLL_INTERVAL_NS = TimeUnit.SECONDS.toNanos(4);

    private record EnqueuedResize(long generation, long enqueuedAtNs) {}

    private final ExecutionSession session;
    private final String instanceId;
    private final DisplayChannel waylandChannel;
    private final int screenWidth;
    private final int screenHeight;
    private volatile DisplayViewportBudget.FittedViewport foregroundViewport;
    private final double targetScale;
    private final Host host;
    private final NegotiationFailureSink failureSink;
    private final ScheduledExecutorService displayEvidence;
    private final Function<ExecutionSession, DesktopControlClient> controlClientResolver;
    private final LongSupplier monotonicClockNs;
    private final DesktopPresentationGate presentationGate = new DesktopPresentationGate();
    private final Object resizeTelemetryLock = new Object();
    // Worker threads only. A late startup MODE must not overtake a live IME restore.
    private final Object modeDispatchLock = new Object();
    private final java.util.concurrent.atomic.AtomicLong streamRevision = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicBoolean retryQueued = new java.util.concurrent.atomic.AtomicBoolean();
    private record Presented(long lifecycle, long transportEpoch, long revision,
            DesktopControlClient client, DisplayChannel link) {}
    private volatile Presented presented;
    private record LostStream(long lifecycle, long revision, String generation) {}
    private record HudObservation(Presented scope, String generation, DesktopPresentationGate pixels) {}
    private volatile LostStream lostStream;
    private volatile HudObservation observation;
    private volatile Presented locallyPresented;
    private record HudResize(Presented scope, long generation) {}
    private volatile HudResize hudResize;
    private record HudStream(Presented scope, long sinceNs) {}
    private volatile HudStream hudStream;

    /** Channel transition callback, including a disconnect/reconnect between two HUD samples. */
    void forgetPresentation() {
        streamRevision.incrementAndGet();
        presented = null;
        lostStream = null;
        observation = null;
        locallyPresented = null;
        hudResize = null;
        hudStream = null;
    }

    boolean hasConfirmedPresentation() {
        Presented receipt = presented;
        return currentProof(receipt) && receipt.client().isReady();
    }

    /** Each pumped STATUS starts with HELLO/PING. During that exchange the SAME authenticated
     * bridge is briefly unavailable for commands. It has not retired the pixels on screen. */
    private static boolean retainsDisplayBinding(DesktopControlClient client) {
        BridgeClient raw = client.raw();
        if (raw == null) return client.isReady();
        String state = raw.readinessState();
        return "ready".equals(state) || "reauthenticating".equals(state);
    }

    private boolean currentProof(Presented p) {
        boolean valid = p != null && p.link() != null && p.link() == session.displayChannel() && p.link().isConnected()
                && (!session.requiresVerifiedCaptureGeneration() || p.transportEpoch() > 0)
                && session.desktopTransportEpoch() == p.transportEpoch() && streamRevision.get() == p.revision()
                && retainsDisplayBinding(p.client()) && isCurrentDisplay(session, p.client(), p.lifecycle());
        if (!valid && p != null) {
            // A control bridge can be replaced without a display-channel callback. The
            // already-confirmed gate will issue no second ticket for this capture. Require
            // the same READY + fresh pixel check as for an explicit stream transition.
            if ((presented == p || locallyPresented == p) && displayForeground
                    && p.lifecycle() == displayGeneration && p.revision() == streamRevision.get()) {
                onStreamDiscontinuity();
            }
            HudStream stream = hudStream;
            if (stream != null && stream.scope() == p) hudStream = null;
            HudObservation o = observation;
            if (o != null && o.scope() == p) observation = null;
        }
        return valid;
    }

    boolean needsNewDisplayBinding() {
        return session != null && session.displayChannel() != waylandChannel;
    }

    long currentStreamRevision() { return streamRevision.get(); }

    /** Local display evidence for the control pill (not an input or runtime authorization). */
    boolean hasCurrentPresentationEvidence() { return currentProof(presented) || currentProof(locallyPresented); }

    /** AHB frames have no capture tag. Only count swaps after this stream's verified STATUS. */
    boolean isCurrentComposite(long timestampNs) {
        HudStream stream = hudStream;
        return stream != null && timestampNs > stream.sinceNs() && currentProof(stream.scope());
    }

    void onStreamDiscontinuity() {
        String generation = presentationGate.observedGenerationForTest();
        forgetPresentation();
        if (displayForeground && generation != null)
            lostStream = new LostStream(displayGeneration, streamRevision.get(), generation);
    }

    /** A fresh authenticated, same-epoch READY poll can arm ONE observational pixel check.
     * This gate is private to the HUD. It never signs a runtime command or authorizes input. */
    private void armHudObservation(LostStream loss, long epoch, DesktopControlClient client,
            org.json.JSONObject status) {
        if (loss == null || lostStream != loss || observation != null || locallyPresented != null
                || epoch <= 0 || epoch != session.desktopTransportEpoch() || !client.isReady()
                || !isCurrentDisplay(session, client, loss.lifecycle()) || !session.requiresVerifiedCaptureGeneration()
                || streamRevision.get() != loss.revision() || needsNewDisplayBinding()
                || waylandChannel == null || !waylandChannel.isConnected()
                || isWaitingForResizeFrame() || !"ready".equals(status.optString("state"))
                || !loss.generation().equals(status.optString("generation"))
                || !loss.generation().equals(lastConfirmedCaptureGeneration)
                || !loss.generation().equals(presentationGate.observedGenerationForTest())) return;
        DesktopPresentationGate pixels = new DesktopPresentationGate();
        if (pixels.observe(loss.generation(), status.optString("capture_generation"), status.optInt("capture_width"),
                status.optInt("capture_height"), System.nanoTime()) && lostStream == loss) {
            observation = new HudObservation(new Presented(loss.lifecycle(), epoch, loss.revision(), client, waylandChannel),
                    loss.generation(), pixels);
        }
    }

    private void observeLocalPresentation(DisplayChannel.FrameData frame) {
        HudObservation o = observation;
        if (o == null || !currentProof(o.scope()) || frame == null || !o.generation().equals(frame.captureGeneration()))
            return;
        var receipt = o.pixels().begin(frame);
        if (receipt == null) return;
        boolean current = observation == o && currentProof(o.scope());
        o.pixels().finish(receipt, current);
        if (current) locallyPresented = o.scope();
    }

    /** Manual retry is a STATUS observation with the existing authenticated capability negotiation.
     * Returning true only means queued, never that the guest acknowledged a frame. */
    boolean requestDisplayRecovery() {
        return requestDisplayRecovery(true);
    }

    boolean requestDisplayRecovery(boolean forceIfReady) {
        long lifecycle = displayGeneration;
        if (session == null || !displayForeground || host.isFinishing() || host.isDestroyed()
                || ExecutionSessionRegistry.get(instanceId) != session || needsNewDisplayBinding() || protectActiveResize()
                || !retryQueued.compareAndSet(false, true)) return false;
        long epoch = session.desktopTransportEpoch();
        try {
            displayEvidence.execute(() -> {
                DesktopControlClient client = null;
                try {
                    if (!displayForeground || displayGeneration != lifecycle || session.desktopTransportEpoch() != epoch
                            || needsNewDisplayBinding() || protectActiveResize()) return;
                    client = controlClientResolver.apply(session);
                    if (client == null || !client.isReady() || !isCurrentDisplay(session, client, lifecycle)) return;
                    BridgeClient.Result result = client.feature("STATUS", "desktop-labwc");
                    if (result.accepted() && session.desktopTransportEpoch() == epoch
                            && isCurrentDisplay(session, client, lifecycle)) {
                        applyDesktopEvidence(new org.json.JSONObject(result.payload()), session, client,
                                lifecycle, false, forceIfReady);
                    }
                } catch (Exception unavailable) {
                    if (client != null && isCurrentDisplay(session, client, lifecycle))
                        failureSink.onNegotiationFailed(session, client, lifecycle, "未收到桌面状态回执，可重试或返回终端。");
                } finally { retryQueued.set(false); }
            });
            return true;
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            retryQueued.set(false);
            return false;
        }
    }
    private volatile Consumer<UmlGpuCapabilityEvaluator.RuntimeVerdict> umlGpuVerdictListener;
    private volatile boolean displayForeground;
    private volatile long displayGeneration;
    private long lastAttemptedTransportEpoch = -1L;
    private long resizeGenerationSeq;
    private long activeResizeGeneration;
    private int activeResizeWidth;
    private int activeResizeHeight;
    private double activeResizeScale = 1.0;
    private long tResizeEnqueuedNs;
    private long tCompositorAppliedNs;
    private long tGenerationFirstFramePresentedNs;
    private long pendingFirstFramePresentedNs;
    private String pendingFirstFrameCaptureGeneration;
    private String activeResizePriorCaptureGeneration;
    private String activeResizeExpectedCaptureGeneration;
    private String activeResizeConfirmedCaptureGeneration;
    private boolean activeResizeRejected;
    private volatile String lastConfirmedCaptureGeneration;
    private volatile boolean rfbQuiescedForResize;
    private volatile boolean lastEvidenceReady;
    private volatile boolean lastEvidenceAudioVerified = true;
    private volatile long lastEvidencePollNs;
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
        onForeground(0, 0);
    }

    /** Snapshot the current window on the UI thread, even when Android reuses the same surface. */
    void onForeground(int width, int height) {
        foregroundViewport = width > 0 && height > 0
                ? DesktopSurfaceController.negotiateViewport(width, height, targetScale) : null;
        displayGeneration++;
        displayForeground = true;
    }

    /**
     * Replaces a stale pre-layout wake snapshot (e.g. portrait DisplayMetrics during landscape
     * screen-off/wake) with the laid-out safe surface size, re-negotiating if needed.
     */
    void reconcileForegroundViewport(int width, int height) {
        if (width < DisplayViewportBudget.MIN_EDGE || height < DisplayViewportBudget.MIN_EDGE || !displayForeground) {
            return;
        }
        // Keep a single live resize producer. The surface debounces IME animation and relayout.
        foregroundViewport = DesktopSurfaceController.negotiateViewport(width, height, targetScale);
    }

    /** Background exit: disarms the guard and invalidates every in-flight presentation ticket. */
    public void onBackground() {
        displayForeground = false;
        foregroundViewport = null;
        forgetPresentation();
        displayGeneration++;
        rfbQuiescedForResize = false;
        invalidateActiveResize();
        presentationGate.invalidate();
    }

    /** Activity teardown: stops the shared evidence executor and invalidates the gate. */
    public void onActivityDestroyed() {
        displayForeground = false;
        forgetPresentation();
        rfbQuiescedForResize = false;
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
            return enqueueResizeLocked(fitted).generation();
        }
    }

    private EnqueuedResize enqueueResizeLocked(DisplayViewportBudget.FittedViewport fitted) {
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
        pendingFirstFrameCaptureGeneration = null;
        activeResizePriorCaptureGeneration = presentationGate.observedGenerationForTest();
        activeResizeExpectedCaptureGeneration = null;
        activeResizeConfirmedCaptureGeneration = null;
        activeResizeRejected = false;
        return new EnqueuedResize(generation, nowNs);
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
            if (!accepted) {
                if (tCompositorAppliedNs == 0L) {
                    activeResizeRejected = true;
                }
                return false;
            }
            if (tCompositorAppliedNs != 0L) {
                return false;
            }
            activeResizeRejected = false;
            long nowNs = monotonicClockNs.getAsLong();
            tCompositorAppliedNs = Math.max(nowNs, tResizeEnqueuedNs);
            if (pendingFirstFramePresentedNs != 0L && tGenerationFirstFramePresentedNs == 0L) {
                tGenerationFirstFramePresentedNs = Math.max(tCompositorAppliedNs, pendingFirstFramePresentedNs);
                activeResizeConfirmedCaptureGeneration = pendingFirstFrameCaptureGeneration;
                pendingFirstFramePresentedNs = 0L;
                pendingFirstFrameCaptureGeneration = null;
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
        return requestLiveResize(width, height, scale, 0L);
    }

    private boolean requestLiveResize(int width, int height, double scale, long retryOf) {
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
        final EnqueuedResize enqueued;
        synchronized (resizeTelemetryLock) {
            if (!displayForeground || displayGeneration != lifecycle) return false;
            if (retryOf != 0L && (retryOf != activeResizeGeneration || !activeResizeRejected
                    || !matchesForegroundViewport(fitted))) return false;
            // Atomically avoid clobbering an identical in-flight startup/negotiation DISPLAY MODE
            // for the exact same viewport, while never swallowing a retry after rejection.
            if (displayForeground
                    && activeResizeGeneration > 0L
                    && !activeResizeRejected
                    && tCompositorAppliedNs == 0L
                    && activeResizeWidth == fitted.width()
                    && activeResizeHeight == fitted.height()
                    && Double.compare(activeResizeScale, fitted.displayScale()) == 0) {
                return true;
            }
            enqueued = enqueueResizeLocked(fitted);
        }
        final long resizeGen = enqueued.generation();
        final long enqueuedAtNs = enqueued.enqueuedAtNs();
        try {
            displayEvidence.execute(() -> {
                if (!isCurrentDisplay(target, client, lifecycle) || !isActiveResizeGeneration(resizeGen)) {
                    onResizeCompositorApplied(resizeGen, false);
                    return;
                }
                long execStartNs = monotonicClockNs.getAsLong();
                boolean quiescedNow = false;
                if (target.requiresVerifiedCaptureGeneration() && !target.canUpdateCaptureOnLiveStream()) {
                    quiescedNow = target.quiesceDisplayStreamForResize();
                    if (quiescedNow) {
                        rfbQuiescedForResize = true;
                    }
                }
                long afterQuiesceNs = monotonicClockNs.getAsLong();
                boolean applied = false;
                try {
                    synchronized (modeDispatchLock) {
                        if (isCurrentDisplay(target, client, lifecycle) && isActiveResizeGeneration(resizeGen)
                                && (retryOf == 0L || matchesForegroundViewport(fitted))) {
                            BridgeClient.Result result = client.displayMode(
                                    fitted.width(), fitted.height(), fitted.displayScale());
                            applied = result.accepted() && isCurrentDisplay(target, client, lifecycle);
                        }
                    }
                } catch (Exception ignored) {
                    applied = false;
                }
                long afterDisplayModeNs = monotonicClockNs.getAsLong();
                onResizeCompositorApplied(resizeGen, applied);
                if (!applied && retryOf == 0L) {
                    retryMeasuredResize(target, client, lifecycle, resizeGen, fitted);
                }
                boolean needsPostResizeStatus = (target.desktopTransportEpoch() > 0L
                        || target.requiresVerifiedCaptureGeneration())
                        && isActiveResizeGeneration(resizeGen);
                long afterStatusNs = afterDisplayModeNs;
                if (applied && needsPostResizeStatus) {
                    // STATUS binds the acknowledged mode to its guest capture generation.
                    // Request it now so an idle SHM stream or quiesced RFB stream produces a fresh frame.
                    pollOnceAfterResize(rfbQuiescedForResize);
                    afterStatusNs = monotonicClockNs.getAsLong();
                } else if (!applied && rfbQuiescedForResize
                        && isCurrentDisplay(target, client, lifecycle)
                        && isActiveResizeGeneration(resizeGen)) {
                    // Resize was rejected after quiescing RFB: restore the live stream immediately.
                    pollOnceAfterResize(true);
                    afterStatusNs = monotonicClockNs.getAsLong();
                }
                logResizeSubstageTrace(
                        resizeGen,
                        fitted.width(),
                        fitted.height(),
                        quiescedNow,
                        applied,
                        Math.max(0L, execStartNs - enqueuedAtNs),
                        Math.max(0L, afterQuiesceNs - execStartNs),
                        Math.max(0L, afterDisplayModeNs - afterQuiesceNs),
                        Math.max(0L, afterStatusNs - afterDisplayModeNs));
            });
            return true;
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            onResizeCompositorApplied(resizeGen, false);
            return false;
        }
    }

    private boolean matchesForegroundViewport(DisplayViewportBudget.FittedViewport fitted) {
        var measured = foregroundViewport;
        return measured != null && measured.width() == fitted.width() && measured.height() == fitted.height()
                && Double.compare(measured.displayScale(), fitted.displayScale()) == 0;
    }

    private void retryMeasuredResize(ExecutionSession target, DesktopControlClient client, long lifecycle,
            long rejected, DisplayViewportBudget.FittedViewport fitted) {
        // Surface debounce remembers dispatch, even if the asynchronous bridge later
        // rejects it. Recheck the actual measured viewport after one quiet interval.
        if (!matchesForegroundViewport(fitted) || !isActiveResizeGeneration(rejected)) return;
        try {
            displayEvidence.schedule(() -> {
                if (isCurrentDisplay(target, client, lifecycle)) {
                    requestLiveResize(fitted.width(), fitted.height(), fitted.displayScale(), rejected);
                }
            }, DisplayResizeDebounce.DEFAULT_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            // Activity teardown. Keep the original rejection visible.
        }
    }

    /** Returns an immutable snapshot of the latest three-stage resize telemetry. */
    public ResizeTelemetrySnapshot latestResizeTelemetry() {
        synchronized (resizeTelemetryLock) {
            return snapshotLocked();
        }
    }

    boolean isWaitingForResizeFrame() {
        synchronized (resizeTelemetryLock) {
            return activeResizeGeneration > 0 && !activeResizeRejected && tGenerationFirstFramePresentedNs == 0;
        }
    }

    /** Only the HUD may show these pixels before CONFIRM-FRAME completes the resize telemetry. */
    boolean hasDisplayedPendingResize() {
        HudResize local = hudResize;
        if (local == null || local.scope() != locallyPresented || !currentProof(local.scope())) return false;
        synchronized (resizeTelemetryLock) {
            return local.generation() == activeResizeGeneration && !activeResizeRejected
                    && tGenerationFirstFramePresentedNs == 0 && hudResize == local;
        }
    }

    private boolean protectActiveResize() {
        synchronized (resizeTelemetryLock) {
            return isWaitingForResizeFrame() && (tCompositorAppliedNs == 0
                    || monotonicClockNs.getAsLong() - tCompositorAppliedNs < ACTIVE_RESIZE_POLL_DEFER_NS);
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
                staleConfirmationsDropped,
                activeResizeConfirmedCaptureGeneration);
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

    private static void logResizeSubstageTrace(
            long generation,
            int width,
            int height,
            boolean quiescedRfb,
            boolean applied,
            long queueWaitNs,
            long quiesceNs,
            long displayModeNs,
            long postStatusAndReconnectNs) {
        if (!BuildConfig.IS_ISOLATED_QA_BUILD) {
            return;
        }
        try {
            android.util.Log.i(
                    "OrchestellaResizeTrace",
                    String.format(
                            java.util.Locale.US,
                            "gen=%d size=%dx%d quiescedRfb=%b applied=%b queueWaitMs=%d quiesceMs=%d displayModeMs=%d postStatusAndReconnectMs=%d",
                            generation,
                            width,
                            height,
                            quiescedRfb,
                            applied,
                            TimeUnit.NANOSECONDS.toMillis(queueWaitNs),
                            TimeUnit.NANOSECONDS.toMillis(quiesceNs),
                            TimeUnit.NANOSECONDS.toMillis(displayModeNs),
                            TimeUnit.NANOSECONDS.toMillis(postStatusAndReconnectNs)));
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
            pendingFirstFrameCaptureGeneration = null;
            activeResizePriorCaptureGeneration = null;
            activeResizeExpectedCaptureGeneration = null;
            activeResizeConfirmedCaptureGeneration = null;
            activeResizeRejected = false;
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
            if (frame.timestampNs() < tResizeEnqueuedNs
                    || frame.width() != activeResizeWidth || frame.height() != activeResizeHeight) {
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

    private void recordVerifiedResizeFirstFramePresented(
            long resizeGen,
            String confirmedGeneration,
            int frameWidth,
            int frameHeight,
            long frameTimestampNs,
            long presentedNs) {
        if (!displayForeground || (host != null && (host.isFinishing() || host.isDestroyed()))) {
            return;
        }
        ResizeTelemetrySnapshot completed = null;
        synchronized (resizeTelemetryLock) {
            if (!displayForeground
                    || resizeGen <= 0L
                    || activeResizeGeneration != resizeGen
                    || tGenerationFirstFramePresentedNs != 0L) {
                return;
            }
            if (confirmedGeneration == null
                    || !confirmedGeneration.equals(activeResizeExpectedCaptureGeneration)
                    || frameTimestampNs < tResizeEnqueuedNs
                    || frameWidth != activeResizeWidth
                    || frameHeight != activeResizeHeight) {
                return;
            }
            if (tCompositorAppliedNs != 0L) {
                tGenerationFirstFramePresentedNs = Math.max(presentedNs, tCompositorAppliedNs);
                activeResizeConfirmedCaptureGeneration = confirmedGeneration;
                completed = snapshotLocked();
            } else if (tResizeEnqueuedNs != 0L && pendingFirstFramePresentedNs == 0L) {
                pendingFirstFramePresentedNs = Math.max(presentedNs, tResizeEnqueuedNs);
                pendingFirstFrameCaptureGeneration = confirmedGeneration;
            }
        }
        if (completed != null) {
            logResizeBench(completed);
        }
    }

    /** The frame-confirmation observer for the surface renderer; owns the presentation gate semantics. */
    public void confirmFrame(DisplayChannel.FrameData frame) {
        final long presentedNs = monotonicClockNs.getAsLong();
        ExecutionSession target = session;
        boolean verifiedCaptureRequired = target != null && target.requiresVerifiedCaptureGeneration();
        if (!verifiedCaptureRequired) {
            recordResizeFirstFramePresented(frame);
        }
        DesktopControlClient client = target != null ? controlClientResolver.apply(target) : null;
        long lifecycle = displayGeneration;
        if (client == null || !isCurrentDisplay(target, client, lifecycle)) return;
        long resizeGenForFrame = 0L;
        if (verifiedCaptureRequired) {
            if (frame == null) return;
            String frameGen = frame.captureGeneration();
            String observedGen = presentationGate.observedGenerationForTest();
            if (frameGen == null || observedGen == null || !observedGen.equals(frameGen)) {
                return;
            }
            synchronized (resizeTelemetryLock) {
                if (activeResizeGeneration > 0L && tGenerationFirstFramePresentedNs == 0L) {
                    if (activeResizeExpectedCaptureGeneration == null
                            || !frameGen.equals(activeResizeExpectedCaptureGeneration)) {
                        return;
                    }
                    if (frame.timestampNs() >= tResizeEnqueuedNs
                            && frame.width() == activeResizeWidth
                            && frame.height() == activeResizeHeight) {
                        resizeGenForFrame = activeResizeGeneration;
                    }
                }
            }
        }
        long revisionAtFrame = streamRevision.get();
        long transportAtFrame = target.desktopTransportEpoch();
        DesktopPresentationGate.Confirmation ticket = presentationGate.begin(frame);
        if (ticket == null) {
            observeLocalPresentation(frame);
            if (verifiedCaptureRequired && resizeGenForFrame > 0L
                    && frame.captureGeneration() != null
                    && frame.captureGeneration().equals(lastConfirmedCaptureGeneration)) {
                recordVerifiedResizeFirstFramePresented(
                        resizeGenForFrame,
                        frame.captureGeneration(),
                        frame.width(),
                        frame.height(),
                        frame.timestampNs(),
                        presentedNs);
            }
            return;
        }
        final long boundResizeGen = resizeGenForFrame;
        final int boundWidth = frame.width();
        final int boundHeight = frame.height();
        final long boundTimestampNs = frame.timestampNs();
        // The renderer has already swapped a fresh, non-uniform frame checked by begin().
        // The HUD can acknowledge those pixels while the separate guest receipt is pending.
        // Recovered streams still require their own READY observation and fresh pixel check.
        HudStream stream = hudStream;
        if (verifiedCaptureRequired && lostStream == null && stream != null
                && currentProof(stream.scope()) && presentationGate.isCurrent(ticket)) {
            Presented local = new Presented(lifecycle, transportAtFrame, revisionAtFrame, client, waylandChannel);
            if (currentProof(local)) {
                locallyPresented = local;
                if (boundResizeGen > 0L) hudResize = new HudResize(local, boundResizeGen);
            }
        }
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
                synchronized (presentationGate) {
                    Presented proof = new Presented(lifecycle, transportAtFrame, revisionAtFrame, client, waylandChannel);
                    if (accepted && presentationGate.isCurrent(ticket) && currentProof(proof)) presented = proof;
                    presentationGate.finish(ticket, accepted);
                }
                if (accepted) {
                    lastConfirmedCaptureGeneration = ticket.generation();
                    if (verifiedCaptureRequired && boundResizeGen > 0L) {
                        recordVerifiedResizeFirstFramePresented(
                                boundResizeGen,
                                ticket.generation(),
                                boundWidth,
                                boundHeight,
                                boundTimestampNs,
                                presentedNs);
                    }
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            presentationGate.finish(ticket, false);
        }
    }

    /** Starts the 1 s STATUS evidence polling loop on the shared evidence executor. */
    public void startEvidencePolling() {
        displayEvidence.scheduleWithFixedDelay(this::pollScheduledTick, 1, 1, TimeUnit.SECONDS);
    }

    /** Periodic tick: avoids contending with active resizes and throttles steady-state healthy RPCs. */
    void pollScheduledTick() {
        ExecutionSession target = session;
        if (!displayForeground || target == null) {
            return;
        }
        long nowNs = monotonicClockNs.getAsLong();
        boolean displayModePending;
        boolean activeResizeInFlight;
        synchronized (resizeTelemetryLock) {
            displayModePending = activeResizeGeneration > 0L
                    && !activeResizeRejected
                    && tCompositorAppliedNs == 0L;
            activeResizeInFlight = activeResizeGeneration > 0L
                    && !activeResizeRejected
                    && tGenerationFirstFramePresentedNs == 0L
                    && (nowNs - tResizeEnqueuedNs) < ACTIVE_RESIZE_POLL_DEFER_NS;
        }
        boolean needsQuiescedRestore = rfbQuiescedForResize && !displayModePending;
        if (activeResizeInFlight && !needsQuiescedRestore) {
            return;
        }
        long epoch = target.desktopTransportEpoch();
        boolean relayReplaced = epoch > 0L && lastAttemptedTransportEpoch >= 0L
                && epoch > lastAttemptedTransportEpoch;
        boolean steadyHealthy = lastEvidenceReady
                && lastEvidenceAudioVerified
                && !rfbQuiescedForResize
                && !relayReplaced
                && waylandChannel != null
                && waylandChannel.isConnected();
        if (steadyHealthy && lastEvidencePollNs != 0L
                && (nowNs - lastEvidencePollNs) < STEADY_STATE_POLL_INTERVAL_NS) {
            return;
        }
        if (needsQuiescedRestore) {
            pollOnceInternal(true, true);
        } else {
            pollOnceInternal(false, false);
        }
    }

    /** One polling round; also the test seam for the scheduled loop body. */
    void pollOnce() {
        pollOnceInternal(false, false);
    }

    private void pollOnceAfterResize(boolean forceReconnect) {
        pollOnceInternal(true, forceReconnect);
    }

    private void pollOnceInternal(boolean postResizeStatus, boolean forceReconnect) {
        ExecutionSession target = session;
        DesktopControlClient client = target != null ? controlClientResolver.apply(target) : null;
        long lifecycle = displayGeneration;
        if (client == null || !client.isReady() || !isCurrentDisplay(target, client, lifecycle)) return;
        LostStream lossAtRequest = lostStream;
        long epochAtRequest = target.desktopTransportEpoch();
        try {
            BridgeClient.Result state = client.feature("STATUS", "desktop-labwc");
            if (state.accepted()) {
                org.json.JSONObject status = new org.json.JSONObject(state.payload());
                applyDesktopEvidence(
                        status,
                        target,
                        client,
                        lifecycle,
                        postResizeStatus,
                        forceReconnect);
                if (lossAtRequest != null && !forceReconnect)
                    armHudObservation(lossAtRequest, epochAtRequest, client, status);
            }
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
            DisplayViewportBudget.FittedViewport current = foregroundViewport;
            DisplayViewportBudget.FittedViewport fitted = current != null ? current
                    : DesktopSurfaceController.negotiateViewport(screenWidth, screenHeight, targetScale);
            final long resizeGen;
            synchronized (resizeTelemetryLock) {
                // A live surface measurement for this foreground entry supersedes the
                // metrics captured before negotiation. A rejected mode is still retryable.
                if (displayGeneration != lifecycle || !displayForeground) return;
                if (current != null && activeResizeGeneration > 0L && !activeResizeRejected) return;
                // Atomically skip duplicate DISPLAY MODE if onSurfaceChanged already enqueued or
                // completed the exact same initial viewport during this foreground lifecycle,
                // while never skipping if the prior attempt was rejected.
                if (displayForeground
                        && activeResizeGeneration > 0L
                        && !activeResizeRejected
                        && activeResizeWidth == fitted.width()
                        && activeResizeHeight == fitted.height()
                        && Double.compare(activeResizeScale, fitted.displayScale()) == 0) {
                    return;
                }
                resizeGen = enqueueResizeLocked(fitted).generation();
            }
            BridgeClient.Result mode;
            synchronized (modeDispatchLock) {
                if (!isCurrentDisplay(target, client, lifecycle) || !isActiveResizeGeneration(resizeGen)) return;
                mode = client.displayMode(fitted.width(), fitted.height(), fitted.displayScale());
            }
            boolean modeApplied = mode.accepted() && isCurrentDisplay(target, client, lifecycle);
            onResizeCompositorApplied(resizeGen, modeApplied);
            if (!mode.accepted()) {
                retryMeasuredResize(target, client, lifecycle, resizeGen, fitted);
                throw new IOException(mode.responseKind());
            }
            if (modeApplied && (target.requiresVerifiedCaptureGeneration() || target.desktopTransportEpoch() > 0L)
                    && isActiveResizeGeneration(resizeGen)) {
                try {
                    BridgeClient.Result postMode = client.feature("STATUS", "desktop-labwc");
                    if (postMode.accepted() && isCurrentDisplay(target, client, lifecycle)) {
                        applyDesktopEvidence(new org.json.JSONObject(postMode.payload()), target, client, lifecycle, true);
                    }
                } catch (Exception ignored) {
                    // Best-effort post-mode STATUS refresh; periodic polling covers transient gaps.
                }
            }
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
     * Applies one STATUS evidence round: only fresh, verified guest capture generations
     * drive a display reconnect; anything else invalidates the presentation gate.
     */
    synchronized boolean applyDesktopEvidence(org.json.JSONObject guest, ExecutionSession target,
            DesktopControlClient client, long lifecycle) {
        return applyDesktopEvidence(guest, target, client, lifecycle, false, false);
    }

    synchronized boolean applyDesktopEvidence(org.json.JSONObject guest, ExecutionSession target,
            DesktopControlClient client, long lifecycle, boolean postResizeStatus) {
        return applyDesktopEvidence(guest, target, client, lifecycle, postResizeStatus, false);
    }

    synchronized boolean applyDesktopEvidence(org.json.JSONObject guest, ExecutionSession target,
            DesktopControlClient client, long lifecycle, boolean postResizeStatus, boolean forceReconnect) {
        if (!isCurrentDisplay(target, client, lifecycle)) return false;
        lastEvidencePollNs = monotonicClockNs.getAsLong();
        UmlGpuRuntimeReceipt gpuReceipt = DesktopGraphicsEvidence.read(guest).gpu();
        UmlGpuCapabilityEvaluator.RuntimeVerdict previous = target.umlGpuRuntimeVerdict();
        if (gpuReceipt != null || previous != null) {
            // A valid STATUS supersedes the previous round even when GPU evidence
            // has disappeared. A missing RPC reply still leaves the round untouched.
            target.updateUmlGpuRuntimeReceipt(gpuReceipt);
            UmlGpuCapabilityEvaluator.RuntimeVerdict current = target.umlGpuRuntimeVerdict();
            Consumer<UmlGpuCapabilityEvaluator.RuntimeVerdict> listener = umlGpuVerdictListener;
            if (listener != null && !java.util.Objects.equals(previous, current)) {
                listener.accept(current);
            }
        }
        String state = guest.optString("state");
        if (!"awaiting-frame".equals(state) && !"ready".equals(state)) {
            forgetPresentation();
            lastEvidenceReady = false;
            rfbQuiescedForResize = false;
            target.markDesktopFeatureReady(GuestFeatureSessionPolicy.isDesktopFeatureReadyState(state));
            if (guest.has("audio_relay")) {
                lastEvidenceAudioVerified = false;
                target.observeDesktopAudioRelay(false);
            }
            presentationGate.invalidate();
            return false;
        }
        lastEvidenceReady = "ready".equals(state);
        target.markDesktopFeatureReady(true);
        if (guest.has("audio_relay")) {
            boolean audioVerified = "verified".equals(guest.optString("audio_relay"));
            lastEvidenceAudioVerified = audioVerified;
            target.observeDesktopAudioRelay(audioVerified);
        }
        String generation = guest.optString("generation");
        String captureGeneration = guest.optString("capture_generation");
        int width = guest.optInt("capture_width");
        int height = guest.optInt("capture_height");
        boolean changed = presentationGate.observe(
                generation, captureGeneration, width, height, System.nanoTime());
        if (changed || presentationGate.observedGenerationForTest() == null) forgetPresentation();
        if (!generation.equals(presentationGate.observedGenerationForTest())) return false;

        synchronized (resizeTelemetryLock) {
            if (activeResizeGeneration > 0L && tGenerationFirstFramePresentedNs == 0L
                    && width == activeResizeWidth && height == activeResizeHeight) {
                boolean distinctGeneration = activeResizePriorCaptureGeneration == null
                        || !generation.equals(activeResizePriorCaptureGeneration);
                boolean confirmedNoOpSameSize = postResizeStatus
                        && tCompositorAppliedNs != 0L
                        && guest.optInt("resize_width", width) == activeResizeWidth
                        && guest.optInt("resize_height", height) == activeResizeHeight;
                if (distinctGeneration || confirmedNoOpSameSize) {
                    activeResizeExpectedCaptureGeneration = generation;
                }
            }
        }

        long epoch = target.desktopTransportEpoch();
        boolean relayReplaced = epoch > 0L && lastAttemptedTransportEpoch >= 0L
                && epoch > lastAttemptedTransportEpoch;
        boolean displayModePending;
        synchronized (resizeTelemetryLock) {
            displayModePending = activeResizeGeneration > 0L
                    && !activeResizeRejected
                    && tCompositorAppliedNs == 0L;
        }
        boolean restoreQuiesced = forceReconnect
                || (rfbQuiescedForResize && (postResizeStatus || !displayModePending));
        if ((relayReplaced || restoreQuiesced) && !changed) {
            forgetPresentation();
            presentationGate.invalidate();
            presentationGate.observe(generation, captureGeneration, width, height, System.nanoTime());
        }
        if (target.requiresVerifiedCaptureGeneration() && epoch > 0 && client.isReady()) {
            HudStream prior = hudStream;
            if (prior == null || !currentProof(prior.scope())) {
                hudStream = new HudStream(new Presented(lifecycle, epoch, streamRevision.get(), client, waylandChannel),
                        System.nanoTime());
            }
        }
        if (!changed && !relayReplaced && !restoreQuiesced) return target.displayChannel() != null;
        target.onDisplayGenerationObserved(generation);
        if (changed && !relayReplaced && !restoreQuiesced && target.canUpdateCaptureOnLiveStream()) {
            if (epoch != 0L) lastAttemptedTransportEpoch = epoch;
            return true;
        }

        org.json.JSONObject inputs = guest.optJSONObject("input");
        boolean keyboard = inputs != null && inputs.optBoolean("keyboard");
        boolean unicodeText = keyboard && (!inputs.has("unicodeText") || inputs.optBoolean("unicodeText"));
        boolean pointer = inputs != null && inputs.optBoolean("pointer");
        // Reauthentication of a replacement relay admits one attempt even with an unchanged
        // guest capture generation. Polling does not repeatedly reopen a failed stream.
        lastAttemptedTransportEpoch = epoch;
        rfbQuiescedForResize = false;
        boolean connected = target.reconnectDisplay(keyboard, unicodeText, pointer);
        if (connected && epoch == 0L) lastAttemptedTransportEpoch = target.desktopTransportEpoch();
        return connected;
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
