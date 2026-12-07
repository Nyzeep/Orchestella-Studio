package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.contract.BridgeClient;
import io.github.nyzeep.orchestella.runtime.contract.DisplayControl;
import io.github.nyzeep.orchestella.runtime.contract.DisplayListener;
import io.github.nyzeep.orchestella.runtime.contract.DisplayMode;
import io.github.nyzeep.orchestella.runtime.contract.InputEvent;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import io.github.nyzeep.orchestella.runtime.contract.display.DisplayViewportBudget;
import io.github.nyzeep.orchestella.runtime.contract.display.RfbDisplayChannel;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * The neutral RFB display session shared by QEMU and AVF, implementing {@link DisplayChannel}.
 * The current production data plane is authenticated RFB 3.8 CPU-copy frames plus
 * keyboard/pointer input over an engine-supplied stream (see ADR-0017); the channel
 * abstraction stays protocol-neutral.
 */
public final class RfbDisplaySession implements DisplayChannel, DisplayControl {
    static final long DEFAULT_RECONNECT_SETTLE_MS = 350L;
    private final RfbDisplayChannel.StreamConnector connector;
    private final String token;
    private final Supplier<BridgeClient> control;
    private final long reconnectSettleMs;
    private final boolean defaultZrleEnabled;
    private final boolean defaultExtendedClipboardEnabled;
    private final int defaultTargetFps;
    private final Set<StateListener> states = new CopyOnWriteArraySet<>();
    private final Set<FrameListener> frames = new CopyOnWriteArraySet<>();
    private final Set<ClipboardListener> clipboards = new CopyOnWriteArraySet<>();
    private final Set<DisplayListener> displays = new CopyOnWriteArraySet<>();
    private final ThreadPoolExecutor requests = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(2), task -> {
                Thread thread = new Thread(task, "guest-display-mode");
                thread.setDaemon(true);
                return thread;
            });
    private final java.util.concurrent.atomic.AtomicLong totalReceivedFrames = new java.util.concurrent.atomic.AtomicLong(0);
    private volatile RfbDisplayChannel stream;
    private volatile FrameData latestFrame;
    private volatile boolean closed;
    private volatile String message = "显示尚未启动";
    private volatile int width = 1280, height = 720;
    private volatile double scale = 1.0;

    public RfbDisplaySession(RfbDisplayChannel.StreamConnector connector, String token,
            Supplier<BridgeClient> control) {
        this(connector, token, control, DEFAULT_RECONNECT_SETTLE_MS, false, false, 15);
    }

    public RfbDisplaySession(RfbDisplayChannel.StreamConnector connector, String token,
            Supplier<BridgeClient> control, boolean defaultZrleEnabled,
            boolean defaultExtendedClipboardEnabled, int defaultTargetFps) {
        this(connector, token, control, DEFAULT_RECONNECT_SETTLE_MS,
                defaultZrleEnabled, defaultExtendedClipboardEnabled, defaultTargetFps);
    }

    RfbDisplaySession(RfbDisplayChannel.StreamConnector connector, String token,
            Supplier<BridgeClient> control, long reconnectSettleMs) {
        this(connector, token, control, reconnectSettleMs, false, false, 15);
    }

    RfbDisplaySession(RfbDisplayChannel.StreamConnector connector, String token,
            Supplier<BridgeClient> control, long reconnectSettleMs,
            boolean defaultZrleEnabled, boolean defaultExtendedClipboardEnabled,
            int defaultTargetFps) {
        this.connector = connector;
        this.token = token;
        this.control = control;
        this.reconnectSettleMs = Math.max(0L, reconnectSettleMs);
        this.defaultZrleEnabled = defaultZrleEnabled;
        this.defaultExtendedClipboardEnabled = defaultExtendedClipboardEnabled;
        this.defaultTargetFps = defaultTargetFps >= DisplayMode.MIN_FPS && defaultTargetFps <= DisplayMode.MAX_FPS
                ? defaultTargetFps
                : 15;
    }

    public synchronized boolean connect(RfbDisplayChannel.InputCapabilities capabilities) {
        return connect(capabilities, false);
    }

    public synchronized boolean connect(RfbDisplayChannel.InputCapabilities capabilities, boolean force) {
        return connect(capabilities, force, (String) null);
    }

    /** Connects an RFB stream bound to a STATUS-verified guest capture generation. */
    public synchronized boolean connect(RfbDisplayChannel.InputCapabilities capabilities, boolean force,
            String boundCaptureGeneration) {
        boolean forceRaw = BuildConfig.IS_ISOLATED_QA_BUILD && DesktopEntryPolicy.isQaForceRawFallbackEnabled();
        boolean useZrle = !forceRaw
                && (defaultZrleEnabled
                        || (BuildConfig.IS_ISOLATED_QA_BUILD && DesktopEntryPolicy.isQaExperimentalZrleEnabled()));
        RfbDisplayChannel.Options options = (useZrle || defaultExtendedClipboardEnabled)
                ? new RfbDisplayChannel.Options(64, 15_000, 30_000, useZrle, defaultExtendedClipboardEnabled)
                : RfbDisplayChannel.Options.DEFAULT;
        return connect(capabilities, force, options, boundCaptureGeneration);
    }

    public synchronized boolean connect(RfbDisplayChannel.InputCapabilities capabilities, boolean force,
            RfbDisplayChannel.Options options) {
        return connect(capabilities, force, options, null);
    }

    public synchronized boolean connect(RfbDisplayChannel.InputCapabilities capabilities, boolean force,
            RfbDisplayChannel.Options options, String boundCaptureGeneration) {
        if (closed) return false;
        if (!force && stream != null && stream.isConnected()) return true;
        latestFrame = null;
        RfbDisplayChannel previous = stream;
        stream = null;
        if (previous != null) {
            logBenchmark(previous);
            previous.close();
            if (reconnectSettleMs > 0L) {
                try {
                    Thread.sleep(reconnectSettleMs);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        RfbDisplayChannel.Options resolvedOptions =
                options != null ? options : RfbDisplayChannel.Options.DEFAULT;
        final String streamGeneration = boundCaptureGeneration;
        RfbDisplayChannel next = new RfbDisplayChannel(connector, token, capabilities, resolvedOptions);
        stream = next;
        next.addStateListener((state, detail) -> {
            synchronized (this) {
                if (stream != next || closed) return;
                message = detail;
            }
            for (StateListener listener : states) {
                if (stream != next || closed) break;
                listener.onStateChanged(state, detail);
            }
        });
        next.registerFrameListener(frame -> {
            FrameData emitted = (streamGeneration != null && frame != null && frame.captureGeneration() == null)
                    ? frame.withCaptureGeneration(streamGeneration)
                    : frame;
            long frameCount = 0L;
            synchronized (this) {
                if (stream != next || closed) return;
                latestFrame = emitted;
                width = emitted.width();
                height = emitted.height();
                totalReceivedFrames.incrementAndGet();
                if (BuildConfig.IS_ISOLATED_QA_BUILD) {
                    frameCount = next.statistics().frames();
                }
            }
            if (BuildConfig.IS_ISOLATED_QA_BUILD && frameCount > 0 && frameCount % 30L == 0L) {
                logBenchmark(next);
            }
            for (FrameListener listener : frames) {
                if (stream != next || closed) break;
                listener.onFrameAvailable(emitted);
            }
        });
        next.registerClipboardListener(text -> {
            synchronized (this) {
                if (stream != next || closed) return;
            }
            for (ClipboardListener listener : clipboards) {
                if (stream != next || closed) break;
                listener.onClipboardText(text);
            }
        });
        return next.connect();
    }

    public RfbDisplayChannel.Statistics statistics() {
        RfbDisplayChannel current = stream;
        return current == null
                ? new RfbDisplayChannel.Statistics(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
                : current.statistics();
    }

    public long totalDecodeNanos() {
        RfbDisplayChannel current = stream;
        return current == null ? 0L : current.totalDecodeNanos();
    }

    public long totalReceivedFrames() {
        return totalReceivedFrames.get();
    }

    public boolean isExperimentalZrleEnabled() {
        RfbDisplayChannel current = stream;
        return current != null && current.isExperimentalZrleEnabled();
    }

    public boolean isExtendedClipboardEnabled() {
        RfbDisplayChannel current = stream;
        return current != null && current.isExtendedClipboardEnabled();
    }

    private static void logBenchmark(RfbDisplayChannel channel) {
        if (!BuildConfig.IS_ISOLATED_QA_BUILD || channel == null) {
            return;
        }
        RfbDisplayChannel.Statistics stats = channel.statistics();
        long decodeMs = channel.totalDecodeNanos() / 1_000_000L;
        double fps = stats.averageReceiveFps().orElse(0.0);
        String line = String.format(
                Locale.US,
                "zrle=%b frames=%d updates=%d rects=%d receivedBytes=%d pixelBytes=%d decodeMs=%d fps=%.2f",
                channel.isExperimentalZrleEnabled(),
                stats.frames(),
                stats.updates(),
                stats.rectangles(),
                stats.receivedBytes(),
                stats.pixelBytes(),
                decodeMs,
                fps);
        try {
            android.util.Log.i("OrchestellaRfbBench", line);
        } catch (RuntimeException ignored) {
            // Plain JVM unit tests use the unmocked android.jar stub.
        }
    }

    public String message() { return message; }
    @Override public ConnectionState state() {
        RfbDisplayChannel current = stream;
        return closed || current == null ? ConnectionState.DISCONNECTED : current.state();
    }
    @Override public void addStateListener(StateListener listener) {
        if (listener != null) { states.add(listener); listener.onStateChanged(state(), message); }
    }
    @Override public void removeStateListener(StateListener listener) { states.remove(listener); }
    @Override public void registerFrameListener(FrameListener listener) {
        if (listener != null) {
            frames.add(listener);
            FrameData frame = latestFrame;
            if (frame != null && isConnected()) listener.onFrameAvailable(frame);
        }
    }
    @Override public void unregisterFrameListener(FrameListener listener) { frames.remove(listener); }
    @Override public void registerClipboardListener(ClipboardListener listener) {
        if (listener != null) clipboards.add(listener);
    }
    @Override public void unregisterClipboardListener(ClipboardListener listener) { clipboards.remove(listener); }
    @Override public boolean sendInputEvent(InputEvent event) {
        RfbDisplayChannel current = stream;
        return !closed && current != null && current.sendInputEvent(event);
    }
    @Override public boolean sendClipboardText(String text) {
        RfbDisplayChannel current = stream;
        return !closed && current != null && current.sendClipboardText(text);
    }
    @Override public DisplayMode currentMode() { return new DisplayMode(width, height, scale, 160, defaultTargetFps); }
    @Override public boolean resizeDisplay(int width, int height) { return setMode(width, height, scale); }
    @Override public boolean setMode(int width, int height, double scale) {
        if (closed || !DisplayViewportBudget.isWithinBudget(width, height)
                || !Double.isFinite(scale) || scale < DisplayMode.MIN_SCALE || scale > DisplayMode.MAX_SCALE)
            return false;
        BridgeClient client = control.get();
        if (client == null || !client.isReady()) return false;
        try {
            requests.execute(() -> {
                try {
                    if (closed || control.get() != client) return;
                    BridgeClient.Result result = client.displayMode(width, height, scale);
                    if (closed || control.get() != client) return;
                    if (result.accepted()) {
                        this.scale = scale;
                        for (DisplayListener listener : displays) listener.onModeChanged(currentMode());
                    } else {
                        message = result.responseKind();
                    }
                } catch (Exception failure) { message = "显示尺寸协商失败"; }
            });
            return true;
        } catch (RejectedExecutionException busy) { return false; }
    }
    @Override public boolean updateScale(double scale) { return setMode(width, height, scale); }
    @Override public boolean updateTargetFps(int fps) { return false; }
    @Override public void addDisplayListener(DisplayListener listener) { if (listener != null) displays.add(listener); }
    @Override public void removeDisplayListener(DisplayListener listener) { displays.remove(listener); }
    /**
     * Closes only the active RFB stream while keeping this session reusable for a later
     * {@link #connect} call (used when {@link UmlDisplaySession} switches between SHM and RFB).
     */
    synchronized void disconnectStream() {
        RfbDisplayChannel previous = stream;
        stream = null;
        latestFrame = null;
        if (previous != null) {
            logBenchmark(previous);
            previous.close();
        }
    }

    @Override public synchronized void close() {
        closed = true;
        RfbDisplayChannel previous = stream;
        if (previous != null) {
            logBenchmark(previous);
        }
        stream = null;
        if (previous != null) previous.close();
        requests.getQueue().clear();
        // An in-flight command uses the shared authenticated control client; do not interrupt it.
        requests.shutdown();
        latestFrame = null;
        frames.clear(); states.clear(); clipboards.clear(); displays.clear();
    }
}
