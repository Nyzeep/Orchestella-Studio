package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.contract.BridgeClient;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import io.github.nyzeep.orchestella.runtime.contract.DisplayControl;
import io.github.nyzeep.orchestella.runtime.contract.DisplayListener;
import io.github.nyzeep.orchestella.runtime.contract.DisplayMode;
import io.github.nyzeep.orchestella.runtime.contract.InputEvent;
import io.github.nyzeep.orchestella.runtime.contract.display.RfbDisplayChannel;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlShmDisplayChannel;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlShmRingFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Strategy-specific UML display session coordinating the upgraded dirty-rect 3-slot Mailbox SHM
 * channel ({@link UmlShmDisplayChannel}) with seamless automatic fallback to the 60 FPS RFB ZRLE
 * session ({@link RfbDisplaySession}).
 *
 * <p>Exposes a single stable {@link DisplayChannel} and {@link DisplayControl} identity to
 * {@link DesktopActivity}, {@link DesktopSessionCoordinator}, {@link DesktopSurfaceController},
 * and {@link DesktopPresentationGate} (zero modifications to {@code DesktopPresentationGate}).
 */
public final class UmlDisplaySession implements DisplayChannel, DisplayControl {
    public enum ActiveTransport {
        NONE,
        SHM,
        RFB
    }

    /** Factory seam creating a fresh {@link UmlShmDisplayChannel} per connect attempt. */
    @FunctionalInterface
    public interface ShmChannelFactory {
        UmlShmDisplayChannel create(String expectedGeneration);
    }

    private final RfbDisplaySession rfbFallback;
    private final ShmChannelFactory shmChannelFactory;
    private final BooleanSupplier preferShmSupplier;
    private final RfbDisplayChannel.StreamConnector layersConnector;
    private final String layersToken;

    private final Set<StateListener> states = new CopyOnWriteArraySet<>();
    private final Set<FrameListener> frames = new CopyOnWriteArraySet<>();
    private final Set<ClipboardListener> clipboards = new CopyOnWriteArraySet<>();
    private final Set<DisplayListener> displays = new CopyOnWriteArraySet<>();

    private final AtomicLong totalReceivedFrames = new AtomicLong(0L);
    private final AtomicLong acceptedInputs = new AtomicLong();
    private volatile ActiveTransport activeTransport = ActiveTransport.NONE;
    private volatile UmlShmDisplayChannel activeShm;
    private volatile UmlShmDisplayChannel.LayersClient activeLayersClient;
    private volatile Thread layersConnectThread;
    private volatile long layersGeneration;
    private boolean layersPaused;
    private volatile HostCompositorBridge hostCompositorBridge;
    private volatile DesktopLayerBlend desktopBlend;
    private boolean desktopGpuEnabled;
    // Independent of client Vulkan. The round trip can cost more than a local
    // Pixman OVER, so do not allocate the extra queue without a session opt-in.
    private boolean layerBlendRequested;
    private volatile FrameData latestFrame;
    private volatile long shmDimensions;
    private volatile String expectedGeneration;
    private volatile String message = "显示尚未启动";
    private volatile boolean closed;
    private volatile int lastSharedUnmapErrno;
    private volatile boolean shmFallbackTriggered;
    private volatile String lastFallbackReason;
    private final boolean requireShm;
    private final HostCompositePolicy.SessionState compositePolicyState =
            new HostCompositePolicy.SessionState(
                    new HostCompositePolicy.Decision(
                            HostCompositePolicy.PresentationTier.FALLBACK_ZRLE,
                            HostCompositePolicy.ReasonCode.HOST_COMPOSITE_DISABLED,
                            "display session initialized"));

    public UmlDisplaySession(
            RfbDisplayChannel.StreamConnector connector,
            String token,
            Supplier<BridgeClient> control,
            UmlShmDisplayChannel.ShmRegionMapper shmRegionMapper,
            BooleanSupplier preferShmSupplier) {
        this(connector, token, control, shmRegionMapper, preferShmSupplier, false);
    }

    UmlDisplaySession(
            RfbDisplayChannel.StreamConnector connector,
            String token,
            Supplier<BridgeClient> control,
            UmlShmDisplayChannel.ShmRegionMapper shmRegionMapper,
            BooleanSupplier preferShmSupplier,
            boolean requireShm) {
        this(
                // UML display uses TCP loopback (listen backlog), not QEMU's single-FD virtio-serial,
                // so a 350 ms virtio settle sleep adds pure resize latency without preventing races.
                new RfbDisplaySession(connector, token, control, 0L, true, true, 60),
                shmRegionMapper != null
                        ? gen -> new UmlShmDisplayChannel(connector, shmRegionMapper, token, gen)
                        : null,
                preferShmSupplier,
                requireShm,
                connector,
                token);
    }

    UmlDisplaySession(
            RfbDisplaySession rfbFallback,
            ShmChannelFactory shmChannelFactory,
            BooleanSupplier preferShmSupplier) {
        this(rfbFallback, shmChannelFactory, preferShmSupplier, false, null, null);
    }

    UmlDisplaySession(
            RfbDisplaySession rfbFallback,
            ShmChannelFactory shmChannelFactory,
            BooleanSupplier preferShmSupplier,
            boolean requireShm) {
        this(rfbFallback, shmChannelFactory, preferShmSupplier, requireShm, null, null);
    }

    UmlDisplaySession(
            RfbDisplaySession rfbFallback,
            ShmChannelFactory shmChannelFactory,
            BooleanSupplier preferShmSupplier,
            boolean requireShm,
            RfbDisplayChannel.StreamConnector layersConnector,
            String layersToken) {
        this.rfbFallback = Objects.requireNonNull(rfbFallback, "rfbFallback");
        this.shmChannelFactory = shmChannelFactory;
        this.preferShmSupplier = preferShmSupplier != null ? preferShmSupplier : () -> false;
        this.requireShm = requireShm;
        this.layersConnector = layersConnector;
        this.layersToken = layersToken;

        this.rfbFallback.addStateListener((state, detail) -> {
            if (closed || activeTransport != ActiveTransport.RFB) {
                return;
            }
            message = detail;
            if (state == ConnectionState.CONNECTED) {
                synchronized (UmlDisplaySession.this) {
                    if (!closed && activeTransport == ActiveTransport.RFB && isConnected()) {
                        connectLayersClientIfEligibleLocked();
                    }
                }
            }
            notifyStateListeners(state, detail);
        });
        this.rfbFallback.registerFrameListener(frame -> {
            if (closed || activeTransport != ActiveTransport.RFB || frame == null) {
                return;
            }
            latestFrame = frame;
            totalReceivedFrames.incrementAndGet();
            notifyFrameListeners(frame);
        });
        this.rfbFallback.registerClipboardListener(text -> {
            if (closed || activeTransport != ActiveTransport.RFB) {
                return;
            }
            for (ClipboardListener listener : clipboards) {
                if (closed || activeTransport != ActiveTransport.RFB) {
                    break;
                }
                listener.onClipboardText(text);
            }
        });
        this.rfbFallback.addDisplayListener(new DisplayListener() {
            @Override
            public void onModeChanged(DisplayMode mode) {
                notifyDisplayListeners();
            }

            @Override
            public void onDisplayResized(int width, int height) {
                if (closed) {
                    return;
                }
                long dims = shmDimensions;
                int shW = unpackWidth(dims);
                int shH = unpackHeight(dims);
                boolean useShm = activeTransport == ActiveTransport.SHM && shW > 0 && shH > 0;
                int w = useShm ? shW : width;
                int h = useShm ? shH : height;
                for (DisplayListener listener : displays) {
                    if (closed) {
                        break;
                    }
                    listener.onDisplayResized(w, h);
                }
            }

            @Override
            public void onFpsUpdated(int currentFps) {
                if (closed) {
                    return;
                }
                for (DisplayListener listener : displays) {
                    if (closed) {
                        break;
                    }
                    listener.onFpsUpdated(currentFps);
                }
            }
        });
    }

    public synchronized boolean connect(RfbDisplayChannel.InputCapabilities capabilities, boolean force) {
        if (closed) {
            return false;
        }
        boolean wantShm = shmChannelFactory != null && (requireShm || preferShmSupplier.getAsBoolean());
        if (!force && isConnected()) {
            if ((wantShm && activeTransport == ActiveTransport.SHM)
                    || (activeTransport == ActiveTransport.RFB && (!wantShm || shmFallbackTriggered))) {
                connectLayersClientIfEligibleLocked();
                return true;
            }
        }

        shmFallbackTriggered = false;
        lastFallbackReason = null;

        if (wantShm) {
            if (connectShmLocked(capabilities)) {
                connectLayersClientIfEligibleLocked();
                return true;
            }
            shmFallbackTriggered = !requireShm;
            lastFallbackReason = message;
        } else {
            closeActiveShmLocked();
        }
        if (requireShm) {
            return rejectDisplayWithoutShmLocked();
        }
        boolean rfbOk = connectRfbLocked(capabilities, true);
        if (rfbOk) {
            connectLayersClientIfEligibleLocked();
        }
        return rfbOk;
    }

    private boolean rejectDisplayWithoutShmLocked() {
        closeActiveShmLocked();
        latestFrame = null;
        shmDimensions = 0L;
        activeTransport = ActiveTransport.NONE;
        message = "本机共享内存图形不可用；不会回退到 RFB，请返回终端";
        compositePolicyState.update(
                new HostCompositePolicy.Decision(
                        HostCompositePolicy.PresentationTier.FALLBACK_SHM,
                        HostCompositePolicy.ReasonCode.SHM_UNAVAILABLE,
                        message));
        notifyStateListeners(ConnectionState.ERROR, message);
        return false;
    }

    private boolean connectShmLocked(RfbDisplayChannel.InputCapabilities capabilities) {
        // Disconnect RFB first so wayvnc drops nr_clients to 0 and stops duplicate screencopy.
        disconnectRfbStreamLocked();
        closeActiveShmLocked();
        latestFrame = null;

        UmlShmDisplayChannel candidate;
        try {
            candidate = shmChannelFactory.create(expectedGeneration);
        } catch (RuntimeException creationFailure) {
            message = "SHM 通道初始化失败，回退至 60 FPS ZRLE";
            return false;
        }
        if (candidate == null) {
            message = "SHM 通道不可用，回退至 60 FPS ZRLE";
            return false;
        }

        AtomicBoolean established = new AtomicBoolean();
        AtomicBoolean connectedNotified = new AtomicBoolean();
        candidate.addStateListener((state, detail) -> {
            if (closed || activeShm != candidate) {
                return;
            }
            if (state == ConnectionState.CONNECTED) {
                established.set(true);
                connectedNotified.set(true);
            } else if (state == ConnectionState.ERROR && established.get()) {
                onShmStreamFailure(candidate, capabilities, detail);
                return;
            }
            message = detail;
            notifyStateListeners(state, detail);
        });
        candidate.registerFrameListener(frame -> {
            if (closed || activeShm != candidate || frame == null) {
                return;
            }
            latestFrame = frame;
            if (frame.width() > 0 && frame.height() > 0) {
                shmDimensions = packDimensions(frame.width(), frame.height());
            }
            long total = totalReceivedFrames.incrementAndGet();
            if (BuildConfig.IS_ISOLATED_QA_BUILD && total % 60L == 0L) {
                logShmBenchmark(candidate);
            }
            notifyFrameListeners(frame);
        });

        activeShm = candidate;
        activeTransport = ActiveTransport.SHM;
        if (candidate.connect()) {
            startDesktopBlendLocked();
            message = candidate.statusMessage();
            if (compositePolicyState.current().tier()
                    != HostCompositePolicy.PresentationTier.HOST_COMPOSITE_ACTIVE) {
                compositePolicyState.update(
                        new HostCompositePolicy.Decision(
                                HostCompositePolicy.PresentationTier.FALLBACK_SHM,
                                HostCompositePolicy.ReasonCode.SHM_ACTIVE,
                                message));
            }
            if (connectedNotified.compareAndSet(false, true)) {
                notifyStateListeners(ConnectionState.CONNECTED, message);
            }
            return true;
        }

        message = candidate.statusMessage();
        closeActiveShmLocked();
        activeTransport = ActiveTransport.NONE;
        return false;
    }

    private synchronized void onShmStreamFailure(
            UmlShmDisplayChannel failed, RfbDisplayChannel.InputCapabilities capabilities, String detail) {
        if (closed || activeShm != failed) {
            return;
        }
        shmFallbackTriggered = !requireShm;
        lastFallbackReason = detail;
        if (requireShm) {
            rejectDisplayWithoutShmLocked();
        } else {
            connectRfbLocked(capabilities, true);
        }
    }

    private boolean connectRfbLocked(RfbDisplayChannel.InputCapabilities capabilities, boolean force) {
        closeActiveShmLocked();
        latestFrame = null;
        activeTransport = ActiveTransport.RFB;
        boolean ok = rfbFallback.connect(capabilities, force, expectedGeneration);
        message = rfbFallback.message();
        compositePolicyState.update(
                new HostCompositePolicy.Decision(
                        HostCompositePolicy.PresentationTier.FALLBACK_ZRLE,
                        HostCompositePolicy.ReasonCode.ZRLE_FALLBACK,
                        message));
        notifyStateListeners(rfbFallback.state(), message);
        return ok;
    }

    private void disconnectRfbStreamLocked() {
        // Use a zero-side-effect close only when switching away from an active RFB stream?
        // RfbDisplaySession.close() is terminal, so we keep rfbFallback alive unless switching
        // from an already-connected RFB stream via reconnect on fallback.
        // Instead, when RFB was never connected, nothing is open; if RFB WAS connected,
        // disconnect its live stream via RfbDisplaySession.disconnectStream()!
        rfbFallback.disconnectStream();
    }

    /**
     * Disconnects an active RFB fallback stream right before a live resize so guest wayvnc
     * drops its client count to 0 and stops encoding doomed pre-resize frames on UML CPU.
     * Never disconnects an active SHM stream.
     */
    public synchronized boolean quiesceRfbForResize() {
        if (closed || activeTransport != ActiveTransport.RFB || !rfbFallback.isConnected()) {
            return false;
        }
        latestFrame = null;
        rfbFallback.disconnectStream();
        return true;
    }

    private void closeActiveShmLocked() {
        stopDesktopBlendLocked();
        UmlShmDisplayChannel prev = activeShm;
        activeShm = null;
        shmDimensions = 0L;
        if (prev != null) {
            logShmBenchmark(prev);
            prev.close();
            lastSharedUnmapErrno = prev.statistics().sharedUnmapErrno();
        }
    }

    /** Updates the expected 32-char lowercase hex guest generation for SHM frame validation. */
    public void onGenerationObserved(String generation) {
        if (!UmlShmRingFormat.isValidGeneration(generation)) {
            return;
        }
        if (!generation.equals(this.expectedGeneration)) {
            this.expectedGeneration = generation;
            latestFrame = null;
            DesktopLayerBlend blend = desktopBlend;
            if (blend != null) blend.reset();
        }
        UmlShmDisplayChannel current = activeShm;
        if (current != null && activeTransport == ActiveTransport.SHM && !closed) {
            current.updateExpectedGeneration(generation);
        }
    }

    public ActiveTransport activeTransport() {
        return activeTransport;
    }

    public boolean isShmActive() {
        UmlShmDisplayChannel current = activeShm;
        return activeTransport == ActiveTransport.SHM
                && current != null
                && current.state() == ConnectionState.CONNECTED;
    }

    public String activeTransportLabel() {
        if (!isConnected()) {
            return "—";
        }
        if (isShmActive()) {
            return "SHM";
        }
        return rfbFallback.isExperimentalZrleEnabled() ? "ZRLE" : "Raw";
    }

    public boolean wasShmFallbackTriggered() {
        return shmFallbackTriggered;
    }

    public String lastFallbackReason() {
        return lastFallbackReason;
    }

    public boolean isRequireShm() {
        return requireShm;
    }

    public HostCompositePolicy.Decision presentationPolicyDecision() {
        return compositePolicyState.current();
    }

    public HostCompositePolicy.ReasonCode presentationReasonCode() {
        return compositePolicyState.current().reasonCode();
    }

    public void updatePresentationPolicy(HostCompositePolicy.Decision decision) {
        if (decision != null) {
            compositePolicyState.update(decision);
        }
    }

    public HostCompositePolicy.Decision downgradeHostComposite(HostCompositePolicy.ReasonCode reason) {
        // A second compositor error is not evidence that the independent SHM transport failed.
        if (compositePolicyState.current().tier() != HostCompositePolicy.PresentationTier.HOST_COMPOSITE_ACTIVE) {
            return compositePolicyState.current();
        }
        boolean preferShm = shmChannelFactory != null && (requireShm || preferShmSupplier.getAsBoolean());
        boolean shmUp = isShmActive();
        HostCompositePolicy.Decision next = compositePolicyState.downgrade(reason, preferShm, shmUp);
        lastFallbackReason = next.diagnosticDetail();
        return next;
    }

    public int lastSharedUnmapErrno() {
        UmlShmDisplayChannel current = activeShm;
        if (current != null) {
            return current.statistics().sharedUnmapErrno();
        }
        return lastSharedUnmapErrno;
    }

    public UmlShmDisplayChannel.Statistics shmStatistics() {
        UmlShmDisplayChannel current = activeShm;
        return current != null
                ? current.statistics()
                : new UmlShmDisplayChannel.Statistics(0, 0, 0, 0, 0, 0, 0, lastSharedUnmapErrno);
    }

    public RfbDisplayChannel.Statistics rfbStatistics() {
        return rfbFallback.statistics();
    }

    public long totalReceivedFrames() {
        return totalReceivedFrames.get();
    }

    public String message() {
        return message;
    }

    @Override
    public ConnectionState state() {
        if (closed) {
            return ConnectionState.DISCONNECTED;
        }
        if (activeTransport == ActiveTransport.SHM) {
            UmlShmDisplayChannel current = activeShm;
            return current == null ? ConnectionState.DISCONNECTED : current.state();
        }
        if (activeTransport == ActiveTransport.RFB) {
            return rfbFallback.state();
        }
        return ConnectionState.DISCONNECTED;
    }

    @Override
    public void addStateListener(StateListener listener) {
        if (listener != null) {
            states.add(listener);
            listener.onStateChanged(state(), message);
        }
    }

    @Override
    public void removeStateListener(StateListener listener) {
        states.remove(listener);
    }

    @Override
    public void registerFrameListener(FrameListener listener) {
        if (listener != null) {
            frames.add(listener);
            FrameData frame = latestFrame;
            if (frame != null && isConnected()) {
                listener.onFrameAvailable(frame);
            }
        }
    }

    @Override
    public void unregisterFrameListener(FrameListener listener) {
        frames.remove(listener);
    }

    @Override
    public void registerClipboardListener(ClipboardListener listener) {
        if (listener != null) {
            clipboards.add(listener);
        }
    }

    @Override
    public void unregisterClipboardListener(ClipboardListener listener) {
        clipboards.remove(listener);
    }

    @Override
    public boolean sendInputEvent(InputEvent event) {
        if (closed || event == null) {
            return false;
        }
        boolean sent;
        if (activeTransport == ActiveTransport.SHM) {
            UmlShmDisplayChannel current = activeShm;
            sent = current != null && current.sendInputEvent(event);
        } else {
            sent = activeTransport == ActiveTransport.RFB && rfbFallback.sendInputEvent(event);
        }
        if (sent) acceptedInputs.incrementAndGet();
        return sent;
    }

    long acceptedInputCount() { return acceptedInputs.get(); }

    @Override
    public boolean sendClipboardText(String text) {
        if (closed) {
            return false;
        }
        if (activeTransport == ActiveTransport.RFB) {
            return rfbFallback.sendClipboardText(text);
        }
        // In SHM mode, return false so DesktopPeripheralController routes clipboard over
        // the decoupled serial BridgeClient control channel without touching the pixel plane.
        return false;
    }

    @Override
    public DisplayMode currentMode() {
        DisplayMode rfbMode = rfbFallback.currentMode();
        if (activeTransport == ActiveTransport.SHM) {
            long dims = shmDimensions;
            int w = unpackWidth(dims);
            int h = unpackHeight(dims);
            if (hasValidModeDimensions(w, h)) {
                return rfbMode.withDimensions(w, h);
            }
        }
        return rfbMode;
    }

    @Override
    public boolean resizeDisplay(int width, int height) {
        return rfbFallback.resizeDisplay(width, height);
    }

    @Override
    public boolean setMode(int width, int height, double scale) {
        return rfbFallback.setMode(width, height, scale);
    }

    @Override
    public boolean updateScale(double scale) {
        if (activeTransport == ActiveTransport.SHM) {
            long dims = shmDimensions;
            int w = unpackWidth(dims);
            int h = unpackHeight(dims);
            if (hasValidModeDimensions(w, h)) {
                return setMode(w, h, scale);
            }
        }
        return rfbFallback.updateScale(scale);
    }

    @Override
    public boolean updateTargetFps(int fps) {
        return rfbFallback.updateTargetFps(fps);
    }

    @Override
    public void addDisplayListener(DisplayListener listener) {
        if (listener != null) {
            displays.add(listener);
        }
    }

    @Override
    public void removeDisplayListener(DisplayListener listener) {
        displays.remove(listener);
    }

    @Override
    public void close() {
        UmlShmDisplayChannel shmToClose;
        UmlShmDisplayChannel.LayersClient layersToClose;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            stopDesktopBlendLocked();
            shmToClose = activeShm;
            activeShm = null;
            layersToClose = detachLayersLocked(hostCompositorBridge);
            shmDimensions = 0L;
            activeTransport = ActiveTransport.NONE;
            latestFrame = null;
            message = "显示通道已关闭";
            shmFallbackTriggered = false;
            lastFallbackReason = null;
            states.clear();
            frames.clear();
            clipboards.clear();
            displays.clear();
        }
        // Close outside monitor so reader EOF callbacks invoking onShmStreamFailure()
        // see closed == true without waiting on this lock (prevents 500 ms join stall).
        if (layersToClose != null) {
            layersToClose.close();
        }
        if (shmToClose != null) {
            logShmBenchmark(shmToClose);
            shmToClose.close();
            lastSharedUnmapErrno = shmToClose.statistics().sharedUnmapErrno();
        }
        rfbFallback.close();
    }

    public void setHostCompositorBridge(HostCompositorBridge bridge) {
        UmlShmDisplayChannel.LayersClient toClose = null;
        synchronized (this) {
            HostCompositorBridge previous = this.hostCompositorBridge;
            this.hostCompositorBridge = bridge;
            if (previous != bridge) {
                if (previous != null) {
                    previous.setFirstCompositeListener(null);
                    previous.setErrorListener(null);
                    downgradeHostComposite(HostCompositePolicy.ReasonCode.HOST_COMPOSITE_SOCKET_DISCONNECTED);
                }
                if (bridge != null) {
                    // Socket bind alone proves neither peer authentication nor an EGL swap.
                    bridge.setFirstCompositeListener(() -> {
                        synchronized (UmlDisplaySession.this) {
                            if (!closed && hostCompositorBridge == bridge) {
                                compositePolicyState.update(new HostCompositePolicy.Decision(
                                        HostCompositePolicy.PresentationTier.HOST_COMPOSITE_ACTIVE,
                                        HostCompositePolicy.ReasonCode.HOST_COMPOSITE_ACTIVE,
                                        "Presented authenticated AHB frame"));
                            }
                        }
                    });
                    bridge.setErrorListener(reason -> {
                        synchronized (UmlDisplaySession.this) {
                            if (!closed && hostCompositorBridge == bridge) downgradeHostComposite(reason);
                        }
                    });
                }
            }
            if (bridge == null || (previous != null && previous != bridge)) {
                toClose = detachLayersLocked(previous);
            }
        }
        if (toClose != null) {
            toClose.close();
        }
        if (bridge != null) {
            synchronized (this) {
                if (this.hostCompositorBridge == bridge && !closed && isConnected()) {
                    connectLayersClientIfEligibleLocked();
                }
            }
        }
    }

    public HostCompositorBridge hostCompositorBridge() {
        return hostCompositorBridge;
    }

    synchronized void setDesktopGpuEnabled(boolean enabled) {
        desktopGpuEnabled = enabled;
        if (enabled) startDesktopBlendLocked();
        else {
            layerBlendRequested = false;
            stopDesktopBlendLocked();
        }
    }

    synchronized boolean offersLayerBlend() {
        return !closed && desktopGpuEnabled && isShmActive() && layersConnector != null
                && HostCompositorBridge.isNativeAvailable();
    }

    synchronized boolean layerBlendActive() {
        return layerBlendRequested && desktopBlend != null && desktopBlend.live();
    }

    synchronized boolean requestLayerBlend(boolean enabled) {
        if (enabled && !offersLayerBlend()) return false;
        layerBlendRequested = enabled;
        if (!enabled || (desktopBlend != null && !desktopBlend.live())) stopDesktopBlendLocked();
        if (enabled) startDesktopBlendLocked();
        return !enabled || layerBlendActive();
    }

    private void startDesktopBlendLocked() {
        if (!layerBlendRequested || desktopBlend != null || !offersLayerBlend()) return;
        DesktopLayerBlend blend = new DesktopLayerBlend();
        desktopBlend = blend;
        blend.start(layersConnector, layersToken);
    }

    private void stopDesktopBlendLocked() {
        DesktopLayerBlend blend = desktopBlend;
        desktopBlend = null;
        if (blend != null) blend.close();
    }

    DesktopLayerBlend desktopBlend() { return desktopBlend; }

    /** Count only completed labwc OVER operations on the current SHM connection. */
    public long desktopVulkanBlends() {
        DesktopLayerBlend blend = desktopBlend;
        if (blend == null || !isShmActive() || closed || latestFrame == null) return 0;
        long applied = blend.applied();
        return blend.live() && desktopBlend == blend ? applied : 0;
    }

    /** Only the optional metadata stream changes. Call off the UI thread, since
     * closing a reader may join it. Preserve a user's pause across display refresh. */
    boolean setWindowComposition(boolean enabled) {
        UmlShmDisplayChannel.LayersClient previous;
        synchronized (this) {
            if (closed) return false;
            if (enabled) {
                if (!isShmActive() || hostCompositorBridge == null) return false;
                layersPaused = false;
                connectLayersClientIfEligibleLocked();
                return activeLayersClient != null;
            }
            layersPaused = true;
            previous = detachLayersLocked(hostCompositorBridge);
        }
        if (previous != null) previous.close();
        return true;
    }

    boolean hasSceneStream() {
        return !closed && layersConnectThread == null && activeLayersClient != null;
    }

    /** A late producer can join without dropping the SHM stream or resetting GPU diagnostics. */
    void reconnectSceneLayers() {
        UmlShmDisplayChannel.LayersClient previous;
        synchronized (this) {
            if (closed || !isConnected() || hostCompositorBridge == null) return;
            layersPaused = false;
            previous = detachLayersLocked(hostCompositorBridge);
        }
        if (previous != null) previous.close();
        synchronized (this) {
            if (!closed && isConnected()) connectLayersClientIfEligibleLocked();
        }
    }

    private UmlShmDisplayChannel.LayersClient detachLayersLocked(HostCompositorBridge bridge) {
        layersGeneration++;
        UmlShmDisplayChannel.LayersClient previous = activeLayersClient;
        activeLayersClient = null;
        if (layersConnectThread != null) layersConnectThread.interrupt();
        layersConnectThread = null;
        if (bridge != null) bridge.clearSceneLayers();
        return previous;
    }

    private synchronized void onLayersStreamEnded(HostCompositorBridge bridge, long generation) {
        if (closed || generation != layersGeneration || hostCompositorBridge != bridge) return;
        // An explicit empty scene suppresses all buffers. Restore their own
        // placement on channel loss, and permit a later connect to open a fresh stream.
        detachLayersLocked(bridge);
    }

    public void onSceneLayersUpdated(UmlShmDisplayChannel.SceneLayersFrame frame) {
        applySceneLayers(hostCompositorBridge, layersGeneration, frame);
    }

    private void applySceneLayers(HostCompositorBridge bridge, long generation,
            UmlShmDisplayChannel.SceneLayersFrame frame) {
        if (closed || bridge == null || frame == null || generation != layersGeneration
                || hostCompositorBridge != bridge) {
            return;
        }
        java.util.List<HostCompositorBridge.SceneLayer> mapped =
                new java.util.ArrayList<>(frame.layers().size());
        for (UmlShmDisplayChannel.LayerMetadata m : frame.layers()) {
            mapped.add(new HostCompositorBridge.SceneLayer(
                    m.surfaceId(),
                    m.zOrder(),
                    m.x(),
                    m.y(),
                    m.width(),
                    m.height(),
                    m.cropX(),
                    m.cropY(),
                    m.cropWidth(),
                    m.cropHeight(),
                    m.transform(),
                    m.alpha(),
                    m.visible()));
        }
        synchronized (this) {
            if (!closed && layersGeneration == generation && hostCompositorBridge == bridge) {
                bridge.applySceneLayers(mapped);
            }
        }
    }

    private void connectLayersClientIfEligibleLocked() {
        if (closed || layersPaused || activeLayersClient != null || layersConnectThread != null
                || hostCompositorBridge == null
                || layersConnector == null || layersToken == null) {
            return;
        }
        final RfbDisplayChannel.StreamConnector connector = layersConnector;
        final String token = layersToken;
        final HostCompositorBridge targetBridge = hostCompositorBridge;
        final long generation = ++layersGeneration;
        final UmlShmDisplayChannel.LayersClient client;
        try {
            client = new UmlShmDisplayChannel.LayersClient(
                    connector, token, frame -> applySceneLayers(targetBridge, generation, frame),
                    () -> onLayersStreamEnded(targetBridge, generation));
        } catch (IllegalArgumentException invalidOptionalChannel) {
            return;
        }
        activeLayersClient = client;
        // Connect asynchronously off synchronized(this) so an optional ORCHESTELLA/LAYERS 1
        // peer can never stall or deadlock the primary SHM/RFB display session.
        Thread t = new Thread(() -> {
            boolean connected = false;
            try {
                connected = client.connect();
            } finally {
                synchronized (UmlDisplaySession.this) {
                    if (layersConnectThread == Thread.currentThread()) {
                        layersConnectThread = null;
                        if (!connected) activeLayersClient = null;
                    }
                }
                if (!connected) client.close();
            }
        }, "uml-layers-connect");
        t.setDaemon(true);
        layersConnectThread = t;
        t.start();
    }

    private static long packDimensions(int width, int height) {
        return (((long) width) << 32) | (height & 0xFFFF_FFFFL);
    }

    private static int unpackWidth(long packed) {
        return (int) (packed >>> 32);
    }

    private static int unpackHeight(long packed) {
        return (int) packed;
    }

    private static boolean hasValidModeDimensions(int width, int height) {
        return width >= DisplayMode.MIN_DIMENSION
                && width <= DisplayMode.MAX_DIMENSION
                && height >= DisplayMode.MIN_DIMENSION
                && height <= DisplayMode.MAX_DIMENSION;
    }

    private void notifyDisplayListeners() {
        if (closed) {
            return;
        }
        DisplayMode mode = currentMode();
        for (DisplayListener listener : displays) {
            if (closed) {
                break;
            }
            listener.onModeChanged(mode);
        }
    }

    private void notifyStateListeners(ConnectionState state, String detail) {
        for (StateListener listener : states) {
            if (closed) {
                break;
            }
            listener.onStateChanged(state, detail);
        }
    }

    private void notifyFrameListeners(FrameData frame) {
        for (FrameListener listener : frames) {
            if (closed) {
                break;
            }
            listener.onFrameAvailable(frame);
        }
    }

    private static void logShmBenchmark(UmlShmDisplayChannel channel) {
        if (!BuildConfig.IS_ISOLATED_QA_BUILD || channel == null) {
            return;
        }
        UmlShmDisplayChannel.Statistics stats = channel.statistics();
        double fps = 0.0;
        if (stats.frames() >= 2L && stats.lastFrameNanos() > stats.firstFrameNanos()) {
            double sec = (stats.lastFrameNanos() - stats.firstFrameNanos()) / 1_000_000_000.0;
            fps = sec > 0.0 ? (stats.frames() - 1L) / sec : 0.0;
        }
        String line = String.format(
                Locale.US,
                "shm=true frames=%d dirty=%d full=%d invalid=%d tornRetries=%d timeoutRecover=%d unmapErrno=%d fps=%.2f",
                stats.frames(),
                stats.dirtyFrames(),
                stats.fullFrames(),
                stats.invalidFrames(),
                stats.tornRetries(),
                channel.timeoutRecoveryFrames(),
                stats.sharedUnmapErrno(),
                fps);
        try {
            android.util.Log.i("OrchestellaShmBench", line);
        } catch (RuntimeException ignored) {
            // Plain JVM unit tests use the unmocked android.jar stub.
        }
    }
}
