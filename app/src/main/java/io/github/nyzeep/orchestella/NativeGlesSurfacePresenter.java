package io.github.nyzeep.orchestella;

import android.view.Surface;
import android.view.SurfaceHolder;
import io.github.nyzeep.orchestella.runtime.contract.display.DisplayViewportBudget;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongConsumer;

/**
 * High-performance native OpenGL ES 3.0 presenter using ANativeWindow and dual-PBO ping-pong streaming.
 *
 * <p>Conforms to Ticket 56, ADR-0017, and ADR-0019:
 * <ul>
 *   <li>All EGL/GL lifecycle and presentation calls execute strictly on a single dedicated render
 *       thread ({@code orchestella-gles}) to honor EGL context/surface thread affinity;</li>
 *   <li>Accepts read-only RGBA_8888 buffers directly via {@link #presentRgba} and dual PBO upload,
 *       skipping ARGB integer conversion;</li>
 *   <li>SurfaceHolder callbacks are routed once from {@link WaylandSurfaceView} /
 *       {@link WaylandSurfaceController} rather than registering a duplicate callback.</li>
 * </ul>
 */
public class NativeGlesSurfacePresenter implements DoubleBufferedRenderer.SurfacePresenter, SurfaceHolder.Callback {

    private static volatile boolean isNativeLoaded = false;

    static {
        try {
            System.loadLibrary("orchestella_gles");
            isNativeLoaded = true;
        } catch (Throwable ignored) {
            try {
                System.loadLibrary("droidlayer_gles");
                isNativeLoaded = true;
            } catch (Throwable ignored2) {
                isNativeLoaded = false;
            }
        }
    }

    public static boolean isNativeAvailable() {
        return isNativeLoaded;
    }

    public static String getNativeVersion() {
        if (isNativeLoaded) {
            try {
                return nativeGetVersion();
            } catch (Throwable ignored) {
                // Defensive read: an unloading/uninitialized native layer falls through to
                // the fixed unavailable marker below instead of crashing the caller.
            }
        }
        return "GLES presenter unavailable";
    }

    /** Optional hook allowing queued presentation tasks to release read pins if drained on shutdown. */
    interface CancellablePresentationTask extends Runnable {
        void onCancelled();
    }

    /** Execution seam pinning all native EGL/GLES calls to a single owning thread. */
    interface RenderExecutor {
        boolean post(Runnable task);
        void runSync(Runnable task);
        boolean isOnRenderThread();
        void shutdown();

        RenderExecutor DIRECT = new RenderExecutor() {
            @Override public boolean post(Runnable task) { task.run(); return true; }
            @Override public void runSync(Runnable task) { task.run(); }
            @Override public boolean isOnRenderThread() { return true; }
            @Override public void shutdown() {}
        };
    }

    static final class SingleThreadRenderExecutor implements RenderExecutor {
        private final ExecutorService executor;
        private final AtomicBoolean shutdown = new AtomicBoolean(false);
        private volatile Thread renderThread;

        SingleThreadRenderExecutor() {
            this.executor = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "orchestella-gles");
                thread.setDaemon(true);
                renderThread = thread;
                return thread;
            });
        }

        @Override
        public boolean post(Runnable task) {
            if (shutdown.get()) {
                return false;
            }
            try {
                executor.execute(task);
                return true;
            } catch (RejectedExecutionException ignored) {
                // Shutdown race: caller releases any acquired frame read pins.
                return false;
            }
        }

        @Override
        public void runSync(Runnable task) {
            if (isOnRenderThread()) {
                task.run();
                return;
            }
            if (shutdown.get()) {
                return;
            }
            try {
                Future<?> future = executor.submit(task);
                future.get();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException | RejectedExecutionException ignored) {
                // Shutdown or native boundary failure is handled by caller state.
            }
        }

        @Override
        public boolean isOnRenderThread() {
            return Thread.currentThread() == renderThread;
        }

        @Override
        public void shutdown() {
            if (!shutdown.compareAndSet(false, true)) {
                return;
            }
            executor.shutdown();
            if (!isOnRenderThread()) {
                try {
                    if (!executor.awaitTermination(500, TimeUnit.MILLISECONDS)) {
                        cancelDrainedTasks(executor.shutdownNow());
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    cancelDrainedTasks(executor.shutdownNow());
                }
            }
        }

        private static void cancelDrainedTasks(java.util.List<Runnable> drained) {
            for (Runnable task : drained) {
                if (task instanceof CancellablePresentationTask cancellable) {
                    cancellable.onCancelled();
                }
            }
        }
    }

    /** Native calls are injected explicitly by host tests; production always uses the JNI adapter. */
    interface NativeAdapter {
        boolean available();
        boolean isSurfaceValid(Surface surface);
        long create();
        void release(long handle);
        boolean surfaceCreated(long handle, Surface surface);
        void surfaceChanged(long handle, int width, int height);
        void surfaceDestroyed(long handle);
        boolean present(long handle, int[] pixels, int width, int height,
                ViewportAspectCalculator.ViewportMapping mapping);
        default boolean presentRgba(long handle, ByteBuffer directRgba, int offsetBytes,
                int width, int height, int strideBytes,
                ViewportAspectCalculator.ViewportMapping mapping) {
            return false;
        }
        default boolean presentRgbaDirty(long handle, ByteBuffer directRgba, int offsetBytes,
                int width, int height, int strideBytes,
                int dirtyX, int dirtyY, int dirtyWidth, int dirtyHeight,
                ViewportAspectCalculator.ViewportMapping mapping) {
            return presentRgba(handle, directRgba, offsetBytes, width, height, strideBytes, mapping);
        }
        default int presentRgbaDirtySeqlock(long handle, ByteBuffer directRgba, int offsetBytes,
                int width, int height, int strideBytes,
                int dirtyX, int dirtyY, int dirtyWidth, int dirtyHeight,
                ViewportAspectCalculator.ViewportMapping mapping,
                long shmBaseAddress, int seqByteOffset, long expectedWriteSeq) {
            return presentRgbaDirty(handle, directRgba, offsetBytes, width, height, strideBytes,
                    dirtyX, dirtyY, dirtyWidth, dirtyHeight, mapping) ? RESULT_PRESENTED : RESULT_FAILED;
        }
        void clear(long handle, int color);
        default void setDeferSwap(long handle, boolean defer) {}
        default boolean flushDeferredSwap(long handle) { return false; }
        float lastPresentTimeMs(long handle);
    }

    private static final NativeAdapter JNI = new NativeAdapter() {
        @Override public boolean available() { return isNativeLoaded; }
        @Override public boolean isSurfaceValid(Surface surface) { return surface != null && surface.isValid(); }
        @Override public long create() { return nativeCreate(); }
        @Override public void release(long handle) { nativeRelease(handle); }
        @Override public boolean surfaceCreated(long handle, Surface surface) { return nativeOnSurfaceCreated(handle, surface); }
        @Override public void surfaceChanged(long handle, int width, int height) { nativeOnSurfaceChanged(handle, width, height); }
        @Override public void surfaceDestroyed(long handle) { nativeOnSurfaceDestroyed(handle); }
        @Override public boolean present(long handle, int[] pixels, int width, int height,
                ViewportAspectCalculator.ViewportMapping mapping) {
            return nativePresent(handle, pixels, width, height, mapping.destX(), mapping.destY(),
                    mapping.destWidth(), mapping.destHeight(), mapping.viewportWidth(), mapping.viewportHeight());
        }
        @Override public boolean presentRgba(long handle, ByteBuffer directRgba, int offsetBytes,
                int width, int height, int strideBytes,
                ViewportAspectCalculator.ViewportMapping mapping) {
            return nativePresentRgba(handle, directRgba, offsetBytes, width, height, strideBytes,
                    mapping.destX(), mapping.destY(), mapping.destWidth(), mapping.destHeight(),
                    mapping.viewportWidth(), mapping.viewportHeight());
        }
        @Override public boolean presentRgbaDirty(long handle, ByteBuffer directRgba, int offsetBytes,
                int width, int height, int strideBytes,
                int dirtyX, int dirtyY, int dirtyWidth, int dirtyHeight,
                ViewportAspectCalculator.ViewportMapping mapping) {
            return nativePresentRgbaDirty(handle, directRgba, offsetBytes, width, height, strideBytes,
                    dirtyX, dirtyY, dirtyWidth, dirtyHeight,
                    mapping.destX(), mapping.destY(), mapping.destWidth(), mapping.destHeight(),
                    mapping.viewportWidth(), mapping.viewportHeight());
        }
        @Override public int presentRgbaDirtySeqlock(long handle, ByteBuffer directRgba, int offsetBytes,
                int width, int height, int strideBytes,
                int dirtyX, int dirtyY, int dirtyWidth, int dirtyHeight,
                ViewportAspectCalculator.ViewportMapping mapping,
                long shmBaseAddress, int seqByteOffset, long expectedWriteSeq) {
            return nativePresentRgbaDirtySeqlock(handle, directRgba, offsetBytes, width, height, strideBytes,
                    dirtyX, dirtyY, dirtyWidth, dirtyHeight,
                    mapping.destX(), mapping.destY(), mapping.destWidth(), mapping.destHeight(),
                    mapping.viewportWidth(), mapping.viewportHeight(),
                    shmBaseAddress, seqByteOffset, expectedWriteSeq);
        }
        @Override public void clear(long handle, int color) { nativeClear(handle, color); }
        @Override public void setDeferSwap(long handle, boolean defer) { nativeSetDeferSwap(handle, defer); }
        @Override public boolean flushDeferredSwap(long handle) { return nativeFlushDeferredSwap(handle); }
        @Override public float lastPresentTimeMs(long handle) { return nativeGetLastPresentTimeMs(handle); }
    };

    public static final int RESULT_PRESENTED = 1;
    public static final int RESULT_FAILED = 0;
    public static final int RESULT_RETRY_TORN = -1;

    private final NativeAdapter nativeAdapter;
    private final RenderExecutor renderExecutor;
    private volatile boolean enabled = true;
    private volatile long nativeHandle = 0;
    private volatile SurfaceHolder holder = null;
    private volatile Surface surface = null;
    private volatile boolean ready = false;
    private volatile int surfaceWidth = 0;
    private volatile int surfaceHeight = 0;
    private volatile float lastPresentTimeMs = 0.0f;
    private volatile long presentCallCount = 0;
    private volatile boolean released = false;
    private volatile long nextRecoveryNs;
    private volatile boolean lastSuccess;
    private volatile CompositeWake compositeWake;
    private volatile LongConsumer presentationTimestampListener;
    private ByteBuffer stagingDirectBuffer = null;
    private boolean stagingValidForCurrentFrame = false;
    private int stagingWidth = 0;
    private int stagingHeight = 0;
    private int stagingStride = 0;

    @Override
    public boolean lastPresentationSucceeded() {
        return lastSuccess;
    }

    public void setHostCompositorBridge(HostCompositorBridge bridge) {
        CompositeWake current = compositeWake;
        if (current != null && current.bridge != bridge) {
            current.bridge.setFrameAvailableListener(null);
            current = null;
        }
        if (bridge == null || released) {
            compositeWake = null;
            return;
        }
        if (current == null) {
            current = new CompositeWake(bridge);
            compositeWake = current;
        }
        bridge.setFrameAvailableListener(current::request);
    }

    public HostCompositorBridge getHostCompositorBridge() {
        CompositeWake current = compositeWake;
        return current == null ? null : current.bridge;
    }

    /** Registers a lightweight listener receiving {@link System#nanoTime()} after each completed EGL swap. */
    public void setPresentationTimestampListener(LongConsumer listener) {
        this.presentationTimestampListener = listener;
    }

    private void notifyPresentationTimestamp() {
        LongConsumer listener = presentationTimestampListener;
        if (listener != null && !released) {
            try {
                listener.accept(System.nanoTime());
            } catch (RuntimeException ignored) {
            }
        }
    }

    /** Each binding owns its queued work. A retired task cannot drain the next bridge's wake. */
    private final class CompositeWake implements Runnable {
        final HostCompositorBridge bridge;
        private final AtomicBoolean dirty = new AtomicBoolean();
        private final AtomicBoolean scheduled = new AtomicBoolean();

        CompositeWake(HostCompositorBridge bridge) {
            this.bridge = bridge;
        }

        void request() {
            if (released || compositeWake != this || bridge.isOwnSurfaceAttached()) return;
            dirty.set(true);
            postIfNeeded();
        }

        private void postIfNeeded() {
            if (dirty.get() && scheduled.compareAndSet(false, true) && !renderExecutor.post(this)) {
                scheduled.set(false);
            }
        }

        // A base upload and a queued wake run on the same EGL thread. Claim only work
        // published before this draw. A new wake during draw/swap must stay pending.
        int renderWithBase(ViewportAspectCalculator.ViewportMapping mapping) {
            if (compositeWake != this || bridge.isOwnSurfaceAttached()) return 0;
            int vw = mapping.viewportWidth();
            int vh = mapping.viewportHeight();
            boolean claimed = vw == surfaceWidth && vh == surfaceHeight && dirty.compareAndSet(true, false);
            int outcome = bridge.renderCompositeFrame(nativeHandle, vw, vh);
            if (claimed && outcome <= 0) dirty.set(true);
            return outcome;
        }

        @Override public void run() {
            try {
                if (!dirty.getAndSet(false) || released || compositeWake != this || bridge.isOwnSurfaceAttached()) {
                    return;
                }
                int vw = surfaceWidth;
                int vh = surfaceHeight;
                if (!isReady() || nativeHandle == 0L || vw <= 0 || vh <= 0) {
                    return;
                }
                int outcome = bridge.renderCompositeFrame(nativeHandle, vw, vh);
                if (outcome >= 1) {
                    lastSuccess = true;
                    presentCallCount++;
                    notifyPresentationTimestamp();
                } else if (outcome < 0) {
                    markPresentationFailed();
                }
            } finally {
                scheduled.set(false);
                postIfNeeded();
            }
        }
    }

    private CompositeWake activeDesktopCompositor() {
        CompositeWake current = compositeWake;
        if (current != null && !current.bridge.isOwnSurfaceAttached() && current.bridge.hasActiveLayers()) {
            return current;
        }
        return null;
    }

    /**
     * Composites active Vulkan AHB layers (if any) atop the current base texture on the
     * dedicated {@code orchestella-gles} EGL thread. Returns {@code true} if a composite frame
     * was drawn.
     */
    public boolean renderCompositeFrame(int viewportWidth, int viewportHeight) {
        HostCompositorBridge bridge = getHostCompositorBridge();
        if (bridge == null || released || viewportWidth <= 0 || viewportHeight <= 0) {
            return false;
        }
        final boolean[] drawn = { false };
        renderExecutor.runSync(() -> {
            if (!isReady() || nativeHandle == 0L) {
                return;
            }
            int outcome = bridge.renderCompositeFrame(nativeHandle, viewportWidth, viewportHeight);
            if (outcome >= 1) {
                lastSuccess = true;
                presentCallCount++;
                notifyPresentationTimestamp();
                drawn[0] = true;
            } else if (outcome < 0) {
                markPresentationFailed();
            }
        });
        return drawn[0];
    }

    public NativeGlesSurfacePresenter() {
        this(JNI, new SingleThreadRenderExecutor());
    }

    NativeGlesSurfacePresenter(NativeAdapter nativeAdapter) {
        this(nativeAdapter, RenderExecutor.DIRECT);
    }

    NativeGlesSurfacePresenter(NativeAdapter nativeAdapter, RenderExecutor renderExecutor) {
        this.nativeAdapter = Objects.requireNonNull(nativeAdapter, "nativeAdapter");
        this.renderExecutor = Objects.requireNonNull(renderExecutor, "renderExecutor");
        this.renderExecutor.runSync(this::initHandleOnRenderThread);
    }

    public NativeGlesSurfacePresenter(SurfaceHolder holder) {
        this(holder, JNI, new SingleThreadRenderExecutor());
    }

    NativeGlesSurfacePresenter(SurfaceHolder holder, NativeAdapter nativeAdapter) {
        this(holder, nativeAdapter, RenderExecutor.DIRECT);
    }

    NativeGlesSurfacePresenter(
            SurfaceHolder holder,
            NativeAdapter nativeAdapter,
            RenderExecutor renderExecutor) {
        this(nativeAdapter, renderExecutor);
        this.holder = holder;
    }

    public NativeGlesSurfacePresenter(Surface surface) {
        this(JNI, new SingleThreadRenderExecutor());
        if (validSurface(surface)) {
            onSurfaceCreated(surface);
        }
    }

    private boolean validSurface(Surface candidate) {
        return candidate != null && nativeAdapter.isSurfaceValid(candidate);
    }

    private void initHandleOnRenderThread() {
        if (nativeAdapter.available() && nativeHandle == 0 && !released) {
            try {
                nativeHandle = nativeAdapter.create();
            } catch (RuntimeException | LinkageError ignored) {
                nativeHandle = 0;
            }
        }
    }

    @Override
    public boolean isReady() {
        if (!ready && enabled && !released && nativeAdapter.available() && validSurface(surface)
                && System.nanoTime() >= nextRecoveryNs) {
            if (renderExecutor.isOnRenderThread()) {
                onSurfaceCreatedOnRenderThread(surface);
            } else {
                renderExecutor.runSync(() -> {
                    if (!ready && enabled && !released && validSurface(surface)
                            && System.nanoTime() >= nextRecoveryNs) {
                        onSurfaceCreatedOnRenderThread(surface);
                    }
                });
            }
        }
        return ready && enabled && !released && nativeHandle != 0
                && nativeAdapter.available() && validSurface(surface);
    }

    @Override
    public void setReady(boolean ready) {
        // This is a presentation enable switch, never evidence that EGL initialization succeeded.
        enabled = ready && !released;
        if (!enabled) {
            lastSuccess = false;
        }
    }

    public void onSurfaceCreated(Surface surface) {
        if (released) {
            return;
        }
        renderExecutor.runSync(() -> onSurfaceCreatedOnRenderThread(surface));
    }

    private void onSurfaceCreatedOnRenderThread(Surface candidate) {
        if (released) {
            return;
        }
        if (!validSurface(candidate)) {
            onSurfaceDestroyedOnRenderThread();
            return;
        }
        if (this.surface == candidate && this.ready) {
            return;
        }
        this.surface = candidate;
        ready = false;
        lastSuccess = false;
        lastPresentTimeMs = Float.NaN;
        invalidateStaging();
        nextRecoveryNs = System.nanoTime() + 2_000_000_000L;
        if (nativeAdapter.available()) {
            initHandleOnRenderThread();
            if (nativeHandle != 0) {
                try {
                    ready = nativeAdapter.surfaceCreated(nativeHandle, candidate);
                } catch (RuntimeException | LinkageError ignored) {
                    // Initialization failure never becomes readiness, including under host tests.
                }
            }
        }
    }

    public void onSurfaceChanged(int width, int height) {
        if (released) {
            return;
        }
        renderExecutor.runSync(() -> onSurfaceChangedOnRenderThread(width, height));
    }

    private void onSurfaceChangedOnRenderThread(int width, int height) {
        if (released) {
            return;
        }
        this.surfaceWidth = width;
        this.surfaceHeight = height;

        if (nativeAdapter.available() && nativeHandle != 0) {
            try {
                nativeAdapter.surfaceChanged(nativeHandle, width, height);
            } catch (RuntimeException | LinkageError ignored) {
                ready = false;
                lastSuccess = false;
            }
        }
    }

    public void onSurfaceDestroyed() {
        renderExecutor.runSync(this::onSurfaceDestroyedOnRenderThread);
    }

    private void onSurfaceDestroyedOnRenderThread() {
        ready = false;
        lastSuccess = false;
        lastPresentTimeMs = Float.NaN;
        invalidateStaging();
        HostCompositorBridge bridge = getHostCompositorBridge();
        if (bridge != null && !bridge.isOwnSurfaceAttached()) {
            bridge.onSharedGlContextLost();
        }
        if (!released && surface != null && nativeAdapter.available() && nativeHandle != 0) {
            try {
                nativeAdapter.surfaceDestroyed(nativeHandle);
            } catch (RuntimeException | LinkageError ignored) {
                // The surface stays invalid even when native cleanup fails.
            }
        }
        surface = null;
    }

    @Override
    public boolean submitPresentation(Runnable task) {
        if (released) {
            return false;
        }
        return renderExecutor.post(task);
    }

    @Override
    public void present(int[] pixels, int width, int height, ViewportAspectCalculator.ViewportMapping mapping) {
        if (pixels == null || mapping == null || !isWithinRenderBudget(width, height)
                || pixels.length < (long) width * height) {
            lastSuccess = false;
            return;
        }
        renderExecutor.runSync(() -> presentArgbOnRenderThread(pixels, width, height, mapping));
    }

    private void presentArgbOnRenderThread(
            int[] pixels, int width, int height, ViewportAspectCalculator.ViewportMapping mapping) {
        lastSuccess = false;
        if (!isReady()) {
            return;
        }
        invalidateStaging();
        lastPresentTimeMs = Float.NaN;
        CompositeWake compositeBridge = activeDesktopCompositor();
        try {
            if (compositeBridge != null) {
                nativeAdapter.setDeferSwap(nativeHandle, true);
            }
            boolean uploaded;
            try {
                uploaded = nativeAdapter.present(nativeHandle, pixels, width, height, mapping);
            } finally {
                if (compositeBridge != null) {
                    nativeAdapter.setDeferSwap(nativeHandle, false);
                }
            }
            if (uploaded) {
                if (compositeBridge != null) {
                    int compOutcome = compositeBridge.renderWithBase(mapping);
                    if (compOutcome >= 1) {
                        recordSuccessfulPresent();
                        return;
                    }
                    // Fallback to swapping the already-uploaded base texture if compositor failed or was idle.
                    if (nativeAdapter.flushDeferredSwap(nativeHandle)
                            || nativeAdapter.present(nativeHandle, pixels, width, height, mapping)) {
                        recordSuccessfulPresent();
                        return;
                    }
                } else {
                    recordSuccessfulPresent();
                    return;
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            // A failed JNI call has no presentation evidence.
        }
        markPresentationFailed();
    }

    @Override
    public void presentRgba(
            ByteBuffer rgbaPixels,
            int width,
            int height,
            int strideBytes,
            ViewportAspectCalculator.ViewportMapping mapping) {
        presentRgba(rgbaPixels, width, height, strideBytes, 0, 0, width, height, mapping);
    }

    /**
     * Presents a dirty sub-rectangle of an RGBA_8888 buffer via dual-PBO {@code glTexSubImage2D}.
     */
    public void presentRgbaSubRect(
            ByteBuffer rgbaPixels,
            int width,
            int height,
            int strideBytes,
            int dirtyX,
            int dirtyY,
            int dirtyWidth,
            int dirtyHeight,
            ViewportAspectCalculator.ViewportMapping mapping) {
        presentRgba(rgbaPixels, width, height, strideBytes, dirtyX, dirtyY, dirtyWidth, dirtyHeight, mapping);
    }

    /**
     * Presents a direct read-only SHM RGBA_8888 sub-rectangle with native pre- and post-PBO-copy
     * seqlock verification. Returns {@link #RESULT_RETRY_TORN} without swapping torn pixels when
     * the guest writer modified the slot concurrently.
     */
    public int presentRgbaSubRectSeqlock(
            ByteBuffer directRgbaPixels,
            int width,
            int height,
            int strideBytes,
            int dirtyX,
            int dirtyY,
            int dirtyWidth,
            int dirtyHeight,
            ViewportAspectCalculator.ViewportMapping mapping,
            long shmBaseAddress,
            int seqByteOffset,
            long expectedWriteSeq) {
        if (directRgbaPixels == null || !directRgbaPixels.isDirect() || mapping == null
                || !isWithinRenderBudget(width, height)
                || strideBytes < width * 4 || (strideBytes & 3) != 0
                || (long) strideBytes * height > DisplayViewportBudget.MAX_BYTES
                || dirtyX < 0 || dirtyY < 0 || dirtyWidth <= 0 || dirtyHeight <= 0
                || (long) dirtyX + dirtyWidth > width
                || (long) dirtyY + dirtyHeight > height
                || shmBaseAddress == 0L || seqByteOffset < 0 || (seqByteOffset & 7) != 0
                || expectedWriteSeq <= 0L || (expectedWriteSeq & 1L) != 0L) {
            lastSuccess = false;
            return RESULT_FAILED;
        }
        final int[] resultHolder = { RESULT_FAILED };
        renderExecutor.runSync(() -> {
            lastSuccess = false;
            int requiredBytes = strideBytes * height;
            if (!isReady() || directRgbaPixels.remaining() < requiredBytes) {
                resultHolder[0] = RESULT_FAILED;
                return;
            }
            lastPresentTimeMs = Float.NaN;
            CompositeWake compositeBridge = activeDesktopCompositor();
            try {
                if (compositeBridge != null) {
                    nativeAdapter.setDeferSwap(nativeHandle, true);
                }
                int outcome;
                try {
                    outcome = nativeAdapter.presentRgbaDirtySeqlock(
                            nativeHandle, directRgbaPixels, directRgbaPixels.position(),
                            width, height, strideBytes,
                            dirtyX, dirtyY, dirtyWidth, dirtyHeight,
                            mapping, shmBaseAddress, seqByteOffset, expectedWriteSeq);
                } finally {
                    if (compositeBridge != null) {
                        nativeAdapter.setDeferSwap(nativeHandle, false);
                    }
                }
                if (outcome == RESULT_PRESENTED && compositeBridge != null) {
                    int compOutcome = compositeBridge.renderWithBase(mapping);
                    if (compOutcome <= 0) {
                        if (!nativeAdapter.flushDeferredSwap(nativeHandle)) {
                            outcome = nativeAdapter.presentRgbaDirtySeqlock(
                                    nativeHandle, directRgbaPixels, directRgbaPixels.position(),
                                    width, height, strideBytes,
                                    dirtyX, dirtyY, dirtyWidth, dirtyHeight,
                                    mapping, shmBaseAddress, seqByteOffset, expectedWriteSeq);
                        }
                    }
                }
                resultHolder[0] = outcome;
                if (outcome == RESULT_PRESENTED) {
                    recordSuccessfulPresent();
                } else if (outcome == RESULT_FAILED) {
                    markPresentationFailed();
                }
            } catch (RuntimeException | LinkageError ignored) {
                resultHolder[0] = RESULT_FAILED;
                markPresentationFailed();
            }
        });
        return resultHolder[0];
    }

    @Override
    public void presentRgba(
            ByteBuffer rgbaPixels,
            int width,
            int height,
            int strideBytes,
            int dirtyX,
            int dirtyY,
            int dirtyWidth,
            int dirtyHeight,
            ViewportAspectCalculator.ViewportMapping mapping) {
        if (rgbaPixels == null || mapping == null || !isWithinRenderBudget(width, height)
                || strideBytes < width * 4 || (strideBytes & 3) != 0
                || (long) strideBytes * height > DisplayViewportBudget.MAX_BYTES
                || dirtyX < 0 || dirtyY < 0 || dirtyWidth <= 0 || dirtyHeight <= 0
                || (long) dirtyX + dirtyWidth > width
                || (long) dirtyY + dirtyHeight > height) {
            lastSuccess = false;
            return;
        }
        renderExecutor.runSync(() -> presentRgbaOnRenderThread(
                rgbaPixels, width, height, strideBytes,
                dirtyX, dirtyY, dirtyWidth, dirtyHeight, mapping));
    }

    private void presentRgbaOnRenderThread(
            ByteBuffer rgbaPixels,
            int width,
            int height,
            int strideBytes,
            int dirtyX,
            int dirtyY,
            int dirtyWidth,
            int dirtyHeight,
            ViewportAspectCalculator.ViewportMapping mapping) {
        lastSuccess = false;
        int requiredBytes = strideBytes * height;
        if (!isReady() || rgbaPixels.remaining() < requiredBytes) {
            return;
        }
        lastPresentTimeMs = Float.NaN;
        ByteBuffer directBuffer;
        int offsetBytes;
        if (rgbaPixels.isDirect()) {
            directBuffer = rgbaPixels;
            offsetBytes = rgbaPixels.position();
        } else {
            boolean stagingMatches = stagingValidForCurrentFrame
                    && stagingDirectBuffer != null
                    && stagingDirectBuffer.capacity() >= requiredBytes
                    && stagingWidth == width
                    && stagingHeight == height
                    && stagingStride == strideBytes;
            boolean isStrictSubRect = !(dirtyX == 0 && dirtyY == 0
                    && dirtyWidth == width && dirtyHeight == height);
            if (stagingMatches && isStrictSubRect) {
                ByteBuffer srcBase = rgbaPixels.slice();
                int copyRowBytes = dirtyWidth * 4;
                int xOffsetBytes = dirtyX * 4;
                for (int row = 0; row < dirtyHeight; row++) {
                    int rowOffset = (dirtyY + row) * strideBytes + xOffsetBytes;
                    srcBase.limit(requiredBytes).position(rowOffset).limit(rowOffset + copyRowBytes);
                    stagingDirectBuffer.limit(requiredBytes).position(rowOffset).limit(rowOffset + copyRowBytes);
                    stagingDirectBuffer.put(srcBase);
                }
                stagingDirectBuffer.limit(requiredBytes).position(0);
            } else {
                if (stagingDirectBuffer == null || stagingDirectBuffer.capacity() < requiredBytes) {
                    stagingDirectBuffer = ByteBuffer.allocateDirect(requiredBytes);
                }
                stagingDirectBuffer.clear();
                ByteBuffer sourceSlice = rgbaPixels.slice();
                sourceSlice.limit(requiredBytes);
                stagingDirectBuffer.put(sourceSlice);
                stagingDirectBuffer.flip();
                stagingValidForCurrentFrame = true;
                stagingWidth = width;
                stagingHeight = height;
                stagingStride = strideBytes;
            }
            directBuffer = stagingDirectBuffer;
            offsetBytes = 0;
        }

        CompositeWake compositeBridge = activeDesktopCompositor();
        try {
            if (compositeBridge != null) {
                nativeAdapter.setDeferSwap(nativeHandle, true);
            }
            boolean uploaded;
            try {
                uploaded = nativeAdapter.presentRgbaDirty(
                        nativeHandle, directBuffer, offsetBytes, width, height, strideBytes,
                        dirtyX, dirtyY, dirtyWidth, dirtyHeight, mapping);
            } finally {
                if (compositeBridge != null) {
                    nativeAdapter.setDeferSwap(nativeHandle, false);
                }
            }
            if (uploaded) {
                if (compositeBridge != null) {
                    int compOutcome = compositeBridge.renderWithBase(mapping);
                    if (compOutcome >= 1) {
                        recordSuccessfulPresent();
                        return;
                    }
                    if (nativeAdapter.flushDeferredSwap(nativeHandle)
                            || nativeAdapter.presentRgbaDirty(
                                    nativeHandle, directBuffer, offsetBytes, width, height, strideBytes,
                                    dirtyX, dirtyY, dirtyWidth, dirtyHeight, mapping)) {
                        recordSuccessfulPresent();
                        return;
                    }
                } else {
                    recordSuccessfulPresent();
                    return;
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            // A failed JNI call has no presentation evidence.
        }
        markPresentationFailed();
    }

    private void invalidateStaging() {
        stagingValidForCurrentFrame = false;
        stagingWidth = 0;
        stagingHeight = 0;
        stagingStride = 0;
    }

    private static boolean isWithinRenderBudget(int width, int height) {
        return width > 0 && height > 0
                && width <= DisplayViewportBudget.MAX_EDGE
                && height <= DisplayViewportBudget.MAX_EDGE
                && (long) width * height <= DisplayViewportBudget.MAX_PIXELS;
    }

    private void markPresentationFailed() {
        ready = false;
        invalidateStaging();
        nextRecoveryNs = System.nanoTime() + 2_000_000_000L;
    }

    private void recordSuccessfulPresent() {
        lastSuccess = true;
        presentCallCount++;
        try {
            lastPresentTimeMs = nativeAdapter.lastPresentTimeMs(nativeHandle);
        } catch (RuntimeException | LinkageError ignored) {
            // Missing metrics do not undo a real swap.
        }
        notifyPresentationTimestamp();
    }

    @Override
    public void clear(int color) {
        if (released) {
            return;
        }
        renderExecutor.runSync(() -> {
            if (!isReady()) {
                return;
            }
            try {
                nativeAdapter.clear(nativeHandle, color);
            } catch (RuntimeException | LinkageError ignored) {
                ready = false;
                lastSuccess = false;
            }
        });
    }

    @Override
    public void release() {
        if (released) {
            return;
        }
        renderExecutor.runSync(() -> {
            if (released) {
                return;
            }
            this.ready = false;
            this.enabled = false;
            this.lastSuccess = false;
            this.lastPresentTimeMs = Float.NaN;
            this.released = true;
            HostCompositorBridge bridge = getHostCompositorBridge();
            this.compositeWake = null;
            this.presentationTimestampListener = null;
            if (bridge != null) {
                bridge.setFrameAvailableListener(null);
                if (!bridge.isOwnSurfaceAttached()) {
                    bridge.onSharedGlContextLost();
                }
            }
            this.holder = null;
            this.stagingDirectBuffer = null;
            invalidateStaging();

            if (nativeHandle != 0) {
                long handle = nativeHandle;
                nativeHandle = 0;
                try {
                    nativeAdapter.release(handle);
                } catch (RuntimeException | LinkageError ignored) {
                    // The detached handle is never retried or revived after release.
                }
            }
            this.surface = null;
        });
        renderExecutor.shutdown();
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        if (released) {
            return;
        }
        this.holder = holder;
        onSurfaceCreated(holder == null ? null : holder.getSurface());
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        this.holder = holder;
        onSurfaceChanged(width, height);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        onSurfaceDestroyed();
        this.holder = null;
    }

    public float getLastPresentTimeMs() {
        return lastPresentTimeMs;
    }

    public long getPresentCallCount() {
        return presentCallCount;
    }

    public int getSurfaceWidth() {
        return surfaceWidth;
    }

    public int getSurfaceHeight() {
        return surfaceHeight;
    }

    public long getNativeHandle() {
        return nativeHandle;
    }

    public Surface getSurface() {
        return surface;
    }

    public boolean isReleased() {
        return released;
    }

    // JNI Native declarations
    private static native long nativeCreate();
    private static native void nativeRelease(long handle);
    private static native boolean nativeOnSurfaceCreated(long handle, Surface surface);
    private static native void nativeOnSurfaceChanged(long handle, int width, int height);
    private static native void nativeOnSurfaceDestroyed(long handle);
    private static native boolean nativePresent(
            long handle,
            int[] pixels,
            int width,
            int height,
            int destX,
            int destY,
            int destWidth,
            int destHeight,
            int viewportWidth,
            int viewportHeight);
    private static native boolean nativePresentRgba(
            long handle,
            ByteBuffer rgbaBuffer,
            int offsetBytes,
            int width,
            int height,
            int strideBytes,
            int destX,
            int destY,
            int destWidth,
            int destHeight,
            int viewportWidth,
            int viewportHeight);
    private static native boolean nativePresentRgbaDirty(
            long handle,
            ByteBuffer rgbaBuffer,
            int offsetBytes,
            int width,
            int height,
            int strideBytes,
            int dirtyX,
            int dirtyY,
            int dirtyWidth,
            int dirtyHeight,
            int destX,
            int destY,
            int destWidth,
            int destHeight,
            int viewportWidth,
            int viewportHeight);
    private static native int nativePresentRgbaDirtySeqlock(
            long handle,
            ByteBuffer rgbaBuffer,
            int offsetBytes,
            int width,
            int height,
            int strideBytes,
            int dirtyX,
            int dirtyY,
            int dirtyWidth,
            int dirtyHeight,
            int destX,
            int destY,
            int destWidth,
            int destHeight,
            int viewportWidth,
            int viewportHeight,
            long shmBaseAddress,
            int seqByteOffset,
            long expectedWriteSeq);
    private static native void nativeClear(long handle, int argbColor);
    private static native void nativeSetDeferSwap(long handle, boolean defer);
    private static native boolean nativeFlushDeferredSwap(long handle);
    private static native float nativeGetLastPresentTimeMs(long handle);
    private static native String nativeGetVersion();
}
