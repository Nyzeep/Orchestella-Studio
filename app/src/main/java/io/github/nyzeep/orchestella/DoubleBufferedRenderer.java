package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Lock-free latest-frame double-buffered graphics presentation scheduler for display frame data.
 *
 * <p>Conforms to ADR-0017 and Ticket 39:
 * <ul>
 *   <li>Lock-free O(1) {@link #onFrameAvailable(DisplayChannel.FrameData)} latest-frame exchange so
 *       the RFB reader thread is never blocked by pixel unpacking or GLES upload;</li>
 *   <li>Zero-clone RGBA pass-through via {@link SurfacePresenter#presentRgba} when the channel
 *       delivers {@code FORMAT_RGBA_8888}, with automatic fallback bridge for legacy presenters;</li>
 *   <li>Maintains aspect-ratio-preserving viewport geometry (letterboxing / pillarboxing);</li>
 *   <li>Synchronized with VSYNC and single-flight presentation scheduling so slow consumers drop
 *       stale intermediate frames without queuing backlogs.</li>
 * </ul>
 */
public class DoubleBufferedRenderer implements DisplayChannel.FrameListener {

    /**
     * Strategy-neutral seam for actual presentation to the underlying surface (Hardware Canvas / GLES).
     */
    public interface SurfacePresenter {
        boolean isReady();
        default void setReady(boolean ready) {}
        void present(int[] pixels, int width, int height, ViewportAspectCalculator.ViewportMapping mapping);

        /**
         * Presents a read-only RGBA_8888 buffer directly to the underlying surface without an
         * intermediate {@code int[]} conversion. Legacy presenters inherit a bridge to
         * {@link #present(int[], int, int, ViewportAspectCalculator.ViewportMapping)}.
         */
        default void presentRgba(
                ByteBuffer rgbaPixels,
                int width,
                int height,
                int strideBytes,
                ViewportAspectCalculator.ViewportMapping mapping) {
            if (rgbaPixels == null || mapping == null || width <= 0 || height <= 0
                    || strideBytes < width * 4) {
                return;
            }
            ByteBuffer ro = rgbaPixels.slice();
            if (ro.remaining() < strideBytes * height) {
                return;
            }
            int[] argb = new int[width * height];
            for (int y = 0; y < height; y++) {
                int rowBase = y * strideBytes;
                int destBase = y * width;
                for (int x = 0; x < width; x++) {
                    int off = rowBase + (x * 4);
                    int r = ro.get(off) & 0xFF;
                    int g = ro.get(off + 1) & 0xFF;
                    int b = ro.get(off + 2) & 0xFF;
                    int a = ro.get(off + 3) & 0xFF;
                    argb[destBase + x] = (a << 24) | (r << 16) | (g << 8) | b;
                }
            }
            present(argb, width, height, mapping);
        }

        /**
         * Presents a read-only RGBA_8888 buffer with explicit dirty-rectangle bounds so GPU
         * presenters can upload only the changed sub-rectangle.
         */
        default void presentRgba(
                ByteBuffer rgbaPixels,
                int width,
                int height,
                int strideBytes,
                int dirtyX,
                int dirtyY,
                int dirtyWidth,
                int dirtyHeight,
                ViewportAspectCalculator.ViewportMapping mapping) {
            presentRgba(rgbaPixels, width, height, strideBytes, mapping);
        }

        /**
         * Dispatches a frame presentation task on the presenter's owning execution context
         * (e.g., dedicated single-thread EGL worker). Synchronous presenters run inline.
         */
        default boolean submitPresentation(Runnable task) {
            task.run();
            return true;
        }

        default boolean lastPresentationSucceeded() { return isReady(); }
        void clear(int color);
        void release();
    }

    /**
     * Strategy-neutral seam for vertical synchronization (VSYNC) clock callbacks.
     */
    @FunctionalInterface
    public interface VsyncScheduler {
        void requestVsync(Runnable callback);
        default void cancel() {}
    }

    private static final class PendingFrame {
        final DisplayChannel.FrameData frame;
        final int dirtyX;
        final int dirtyY;
        final int dirtyWidth;
        final int dirtyHeight;
        final boolean fullFrameDirty;

        PendingFrame(
                DisplayChannel.FrameData frame,
                int dirtyX,
                int dirtyY,
                int dirtyWidth,
                int dirtyHeight,
                boolean fullFrameDirty) {
            this.frame = frame;
            this.dirtyX = dirtyX;
            this.dirtyY = dirtyY;
            this.dirtyWidth = dirtyWidth;
            this.dirtyHeight = dirtyHeight;
            this.fullFrameDirty = fullFrameDirty;
        }

        static PendingFrame from(DisplayChannel.FrameData frame) {
            return new PendingFrame(
                    frame,
                    frame.dirtyX(),
                    frame.dirtyY(),
                    frame.dirtyWidth(),
                    frame.dirtyHeight(),
                    frame.isFullFrameDirty());
        }

        static PendingFrame merge(PendingFrame dropped, DisplayChannel.FrameData next) {
            if (dropped == null) {
                return from(next);
            }
            int w = next.width();
            int h = next.height();
            if (dropped.fullFrameDirty
                    || next.isFullFrameDirty()
                    || dropped.frame.width() != w
                    || dropped.frame.height() != h) {
                return new PendingFrame(next, 0, 0, w, h, true);
            }
            int minX = Math.min(dropped.dirtyX, next.dirtyX());
            int minY = Math.min(dropped.dirtyY, next.dirtyY());
            int maxX = Math.max(dropped.dirtyX + dropped.dirtyWidth, next.dirtyX() + next.dirtyWidth());
            int maxY = Math.max(dropped.dirtyY + dropped.dirtyHeight, next.dirtyY() + next.dirtyHeight());
            int unionW = maxX - minX;
            int unionH = maxY - minY;
            boolean full = minX == 0 && minY == 0 && unionW == w && unionH == h;
            return new PendingFrame(next, minX, minY, unionW, unionH, full);
        }
    }

    private final SurfacePresenter presenter;
    private final VsyncScheduler vsyncScheduler;
    private final Runnable vsyncTick = this::tickVsync;
    private final Object consumerLock = new Object();

    private final AtomicInteger viewportWidth = new AtomicInteger(1920);
    private final AtomicInteger viewportHeight = new AtomicInteger(1080);

    private final AtomicReference<PendingFrame> pendingFrame = new AtomicReference<>();
    private final AtomicReference<DisplayChannel.FrameData> frontBuffer = new AtomicReference<>();
    private record PresentedViewport(long generation, ViewportAspectCalculator.ViewportMapping mapping) {}
    private final AtomicLong renderGeneration = new AtomicLong();
    private volatile PresentedViewport presentedViewport;

    private final AtomicBoolean vsyncRequested = new AtomicBoolean(false);
    private final AtomicBoolean presentInFlight = new AtomicBoolean(false);
    private final AtomicBoolean active = new AtomicBoolean(true);
    private final AtomicBoolean released = new AtomicBoolean(false);

    // Consumer-only state; guarded exclusively by consumerLock (forceFullFrameNext atomic for reset/submit races).
    private int[] pixelBuffer = null;
    private int pixelBufferCapacity = 0;
    private final AtomicBoolean forceFullFrameNext = new AtomicBoolean(true);

    private final AtomicInteger renderedFramesCount = new AtomicInteger(0);
    private final AtomicInteger droppedFramesCount = new AtomicInteger(0);
    private final AtomicLong lastFrameTimestampNs = new AtomicLong(0);
    private final AtomicInteger currentFps = new AtomicInteger(0);

    // Consumer-only FPS window tracking; guarded exclusively by consumerLock.
    private long fpsWindowStartNs = 0;
    private int fpsFrameCount = 0;

    private volatile java.util.function.Consumer<DisplayChannel.FrameData> presentationObserver;

    public void setPresentationObserver(java.util.function.Consumer<DisplayChannel.FrameData> observer) {
        presentationObserver = observer;
    }

    public DoubleBufferedRenderer(SurfacePresenter presenter, VsyncScheduler vsyncScheduler) {
        this.presenter = Objects.requireNonNull(presenter, "presenter");
        this.vsyncScheduler = Objects.requireNonNull(vsyncScheduler, "vsyncScheduler");
    }

    public DoubleBufferedRenderer(SurfacePresenter presenter) {
        this(presenter, Runnable::run);
    }

    public SurfacePresenter getPresenter() {
        return presenter;
    }

    public void setViewportSize(int width, int height) {
        if (width > 0 && height > 0) {
            viewportWidth.set(width);
            viewportHeight.set(height);
        }
    }

    public int getViewportWidth() {
        return viewportWidth.get();
    }

    public int getViewportHeight() {
        return viewportHeight.get();
    }

    /**
     * Lock-free O(1) producer callback invoked when a new frame arrives from the display channel.
     * Atomically exchanges the latest pending slot; any overwritten unconsumed frame is counted as dropped.
     */
    @Override
    public void onFrameAvailable(DisplayChannel.FrameData frame) {
        if (frame == null || !active.get() || released.get()) {
            return;
        }

        // Pin the backing storage before enqueueing for the GLES thread.
        if (!frame.acquireRead()) {
            return;
        }
        PendingFrame overwrittenFrame;
        while (true) {
            PendingFrame current = pendingFrame.get();
            PendingFrame merged = PendingFrame.merge(current, frame);
            if (pendingFrame.compareAndSet(current, merged)) {
                overwrittenFrame = current;
                break;
            }
        }
        if (overwrittenFrame != null) {
            overwrittenFrame.frame.releaseRead();
            droppedFramesCount.incrementAndGet();
        }

        if (!active.get() || released.get()) {
            clearPendingFrame();
            forceFullFrameNext.set(true);
            return;
        }

        schedulePendingIfNeeded();
    }

    /**
     * Consumer callback invoked on VSYNC tick. Pops the latest pending frame without blocking the
     * producer and dispatches upload/swap onto the presenter's owning execution context.
     */
    public void tickVsync() {
        long frameGeneration = renderGeneration.get();
        vsyncRequested.set(false);

        if (!active.get() || released.get()) {
            clearPendingFrame();
            forceFullFrameNext.set(true);
            return;
        }

        if (!presentInFlight.compareAndSet(false, true)) {
            return;
        }

        PendingFrame pending = pendingFrame.getAndSet(null);
        if (pending == null) {
            presentInFlight.set(false);
            schedulePendingIfNeeded();
            return;
        }

        final AtomicBoolean finalized = new AtomicBoolean(false);
        NativeGlesSurfacePresenter.CancellablePresentationTask task =
                new NativeGlesSurfacePresenter.CancellablePresentationTask() {
                    @Override
                    public void run() {
                        try {
                            presentConsumedFrame(pending, frameGeneration);
                        } finally {
                            if (finalized.compareAndSet(false, true)) {
                                pending.frame.releaseRead();
                                presentInFlight.set(false);
                                schedulePendingIfNeeded();
                            }
                        }
                    }

                    @Override
                    public void onCancelled() {
                        if (finalized.compareAndSet(false, true)) {
                            pending.frame.releaseRead();
                            forceFullFrameNext.set(true);
                            presentInFlight.set(false);
                            schedulePendingIfNeeded();
                        }
                    }
                };

        boolean submitted = false;
        try {
            submitted = presenter.submitPresentation(task);
        } finally {
            if (!submitted) {
                task.onCancelled();
            }
        }
    }

    private void clearPendingFrame() {
        PendingFrame dropped = pendingFrame.getAndSet(null);
        if (dropped != null) {
            dropped.frame.releaseRead();
        }
    }

    private void schedulePendingIfNeeded() {
        // The active upload rechecks the mailbox on completion (including cancellation).
        // A VSYNC while it holds the slot cannot consume any frame.
        if (active.get() && !released.get()
                && pendingFrame.get() != null && !presentInFlight.get()
                && vsyncRequested.compareAndSet(false, true)) {
            vsyncScheduler.requestVsync(vsyncTick);
        }
    }

    private void presentConsumedFrame(PendingFrame pending, long frameGeneration) {
        DisplayChannel.FrameData frame = pending.frame;
        synchronized (consumerLock) {
            if (!active.get() || released.get() || frameGeneration != renderGeneration.get()) {
                forceFullFrameNext.set(true);
                return;
            }

            frontBuffer.set(frame);

            if (!presenter.isReady()) {
                forceFullFrameNext.set(true);
                return;
            }

            int width = frame.width();
            int height = frame.height();
            PresentedViewport viewport = presentedViewport;
            boolean contentChanged = viewport == null || viewport.generation() != frameGeneration
                    || viewport.mapping().contentWidth() != width || viewport.mapping().contentHeight() != height;
            boolean forcedFull = forceFullFrameNext.getAndSet(false);
            boolean needFullFrame = forcedFull || pending.fullFrameDirty || contentChanged;
            int dirtyX = needFullFrame ? 0 : pending.dirtyX;
            int dirtyY = needFullFrame ? 0 : pending.dirtyY;
            int dirtyW = needFullFrame ? width : pending.dirtyWidth;
            int dirtyH = needFullFrame ? height : pending.dirtyHeight;

            int vw = viewportWidth.get();
            int vh = viewportHeight.get();
            if (contentChanged || viewport.mapping().viewportWidth() != vw
                    || viewport.mapping().viewportHeight() != vh) {
                viewport = new PresentedViewport(
                        frameGeneration, ViewportAspectCalculator.calculate(width, height, vw, vh));
            }
            ViewportAspectCalculator.ViewportMapping mapping = viewport.mapping();

            if (frame.format() == DisplayChannel.FrameData.FORMAT_RGBA_8888) {
                if (frame.hasSeqlock() && presenter instanceof NativeGlesSurfacePresenter glesPresenter) {
                    int seqlockResult = glesPresenter.presentRgbaSubRectSeqlock(
                            frame.asReadOnlyBuffer(),
                            width,
                            height,
                            frame.stride(),
                            dirtyX,
                            dirtyY,
                            dirtyW,
                            dirtyH,
                            mapping,
                            frame.seqlockBaseAddress(),
                            frame.seqlockSeqOffset(),
                            frame.seqlockExpectedSeq());
                    if (seqlockResult == NativeGlesSurfacePresenter.RESULT_RETRY_TORN) {
                        forceFullFrameNext.set(true);
                        droppedFramesCount.incrementAndGet();
                        return;
                    }
                } else {
                    presenter.presentRgba(
                            frame.asReadOnlyBuffer(),
                            width,
                            height,
                            frame.stride(),
                            dirtyX,
                            dirtyY,
                            dirtyW,
                            dirtyH,
                            mapping);
                }
            } else {
                int requiredSize = width * height;
                if (pixelBuffer == null || pixelBufferCapacity < requiredSize) {
                    pixelBuffer = new int[requiredSize];
                    pixelBufferCapacity = requiredSize;
                }
                frame.unpackArgbInto(pixelBuffer);
                presenter.present(pixelBuffer, width, height, mapping);
            }

            if (!presenter.lastPresentationSucceeded()) {
                forceFullFrameNext.set(true);
                droppedFramesCount.incrementAndGet();
                return;
            }

            if (!active.get() || released.get() || frameGeneration != renderGeneration.get()) {
                forceFullFrameNext.set(true);
                return;
            }

            presentedViewport = viewport;

            renderedFramesCount.incrementAndGet();
            long nowNs = System.nanoTime();
            lastFrameTimestampNs.set(nowNs);
            updateFpsMetrics(nowNs);

            java.util.function.Consumer<DisplayChannel.FrameData> observer = presentationObserver;
            if (observer != null && active.get() && !released.get()
                    && frameGeneration == renderGeneration.get()) {
                observer.accept(frame);
            }
        }
    }

    private void updateFpsMetrics(long nowNs) {
        if (fpsWindowStartNs == 0) {
            fpsWindowStartNs = nowNs;
            fpsFrameCount = 1;
            return;
        }

        fpsFrameCount++;
        long elapsedNs = nowNs - fpsWindowStartNs;
        if (elapsedNs >= 1_000_000_000L) {
            int fps = (int) Math.round((fpsFrameCount * 1_000_000_000.0) / elapsedNs);
            currentFps.set(fps);
            fpsFrameCount = 0;
            fpsWindowStartNs = nowNs;
            logRenderBench(
                    fps,
                    renderedFramesCount.get(),
                    droppedFramesCount.get(),
                    viewportWidth.get(),
                    viewportHeight.get());
        }
    }

    static String formatRenderBenchLine(
            int fps, int rendered, int dropped, int viewportW, int viewportH) {
        return String.format(
                java.util.Locale.US,
                "fps=%d rendered=%d dropped=%d viewport=%dx%d",
                fps,
                rendered,
                dropped,
                viewportW,
                viewportH);
    }

    private static void logRenderBench(
            int fps, int rendered, int dropped, int viewportW, int viewportH) {
        if (!BuildConfig.IS_ISOLATED_QA_BUILD) {
            return;
        }
        try {
            android.util.Log.i(
                    "OrchestellaRenderBench",
                    formatRenderBenchLine(fps, rendered, dropped, viewportW, viewportH));
        } catch (RuntimeException ignored) {
            // Plain JVM unit tests use the unmocked android.jar stub.
        }
    }

    public float getLastPresentTimeMs() {
        if (presenter instanceof NativeGlesSurfacePresenter glesPresenter) {
            return glesPresenter.getLastPresentTimeMs();
        }
        return Float.NaN;
    }

    public int getRenderedFrameCount() {
        return renderedFramesCount.get();
    }

    public int getDroppedFrameCount() {
        return droppedFramesCount.get();
    }

    public int getFps() {
        return currentFps.get();
    }

    public long getLastFrameTimestampNs() {
        return lastFrameTimestampNs.get();
    }

    public boolean hasNewFrame() {
        return pendingFrame.get() != null;
    }

    public DisplayChannel.FrameData getFrontBuffer() {
        return frontBuffer.get();
    }

    /** Returns the presented viewport mapping iff it matches {@code width x height} and the current generation. */
    public ViewportAspectCalculator.ViewportMapping presentedViewport(int width, int height) {
        PresentedViewport received = presentedViewport;
        ViewportAspectCalculator.ViewportMapping mapping =
                (received != null && received.generation() == renderGeneration.get())
                        ? received.mapping()
                        : null;
        return mapping != null && mapping.viewportWidth() == width && mapping.viewportHeight() == height
                ? mapping
                : null;
    }

    public DisplayChannel.FrameData getBackBuffer() {
        PendingFrame pending = pendingFrame.get();
        return pending == null ? null : pending.frame;
    }

    /** Pausing rejects producer callbacks until the controller explicitly resumes presentation. */
    public void setActive(boolean isActive) {
        if (released.get()) {
            return;
        }
        active.set(isActive);
        if (!isActive) {
            reset();
        }
    }

    public void reset() {
        renderGeneration.incrementAndGet();
        vsyncScheduler.cancel();
        vsyncRequested.set(false);
        clearPendingFrame();
        frontBuffer.set(null);
        presentedViewport = null;
        forceFullFrameNext.set(true);
    }

    public void release() {
        if (!released.compareAndSet(false, true)) {
            return;
        }
        active.set(false);
        presentationObserver = null;
        reset();
        synchronized (consumerLock) {
            pixelBuffer = null;
            pixelBufferCapacity = 0;
        }
        presenter.release();
    }
}
