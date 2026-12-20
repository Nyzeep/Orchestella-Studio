package io.github.nyzeep.orchestella;

import android.view.Surface;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGpuEndpointLayout;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlShmDisplayChannel;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

/**
 * JNI bridge for multi-layer {@code AHardwareBuffer} / {@code EGLImageKHR} host compositing
 * inside {@code liborchestella_gles.so} ({@code uml_ahb_compositor_jni.cpp}).
 *
 * <p>Owns the lifecycle of one native {@code HostCompositor} instance:
 * <ol>
 *   <li>Binds and listens on the {@code 0600} {@code AF_UNIX} {@code --composite-sock} before
 *       {@code libuml_vk_host.so} is spawned.</li>
 *   <li>Receives {@code ORCHESTELLA/LAYERS 1} scene metadata updates via
 *       {@link #updateSceneLayer} / {@link #clearSceneLayers}.</li>
 *   <li>Renders base SHM/ZRLE canvas ({@code z_order=0}) + Vulkan AHB layers ({@code z_order>0})
 *       either onto an owned {@link Surface} or inside {@link NativeGlesSurfacePresenter}'s active
 *       EGL thread/context.</li>
 * </ol>
 */
public class HostCompositorBridge implements AutoCloseable {

    private static volatile boolean nativeLoaded = NativeGlesSurfacePresenter.isNativeAvailable();

    static {
        if (!nativeLoaded) {
            try {
                System.loadLibrary("orchestella_gles");
                nativeLoaded = true;
            } catch (Throwable ignored) {
                nativeLoaded = false;
            }
        }
    }

    public static boolean isNativeAvailable() {
        return nativeLoaded;
    }

    // Private JNI outcome. The base or existing layers were redrawn without a fresh AHB.
    static final int REPAINT_ONLY = 0x10000;

    public record Stats(
            long compositeFrames,
            long activeLayers,
            long ahbCacheHits,
            long ahbErrors,
            long lastAcquireLatencyUs) {
        public static final Stats ZERO = new Stats(0L, 0L, 0L, 0L, 0L);
    }

    public record SceneLayer(
            long surfaceId,
            int zOrder,
            int x,
            int y,
            int width,
            int height,
            int cropX,
            int cropY,
            int cropWidth,
            int cropHeight,
            int transform,
            float alpha,
            boolean visible) {}

    /** Testable native call seam mirroring {@code uml_ahb_compositor_jni.cpp}. */
    interface NativeAdapter {
        boolean available();

        long create();

        void destroy(long handle);

        boolean startSocket(long handle, String socketPath, String expectedToken);

        void stopSocket(long handle);

        boolean onSurfaceCreated(long handle, Surface surface);

        void onSurfaceChanged(long handle, int width, int height);

        void onSurfaceDestroyed(long handle);

        default void onSharedGlContextLost(long handle) {}

        void updateSceneLayer(
                long handle,
                long surfaceId,
                int zOrder,
                int x,
                int y,
                int w,
                int h,
                int cropX,
                int cropY,
                int cropW,
                int cropH,
                int transform,
                float alpha,
                boolean visible);

        void clearSceneLayers(long handle);

        default void applySceneLayers(long handle, List<SceneLayer> layers) {
            clearSceneLayers(handle);
            if (layers != null) {
                for (SceneLayer layer : layers) {
                    if (layer != null) {
                        updateSceneLayer(
                                handle,
                                layer.surfaceId(),
                                layer.zOrder(),
                                layer.x(),
                                layer.y(),
                                layer.width(),
                                layer.height(),
                                layer.cropX(),
                                layer.cropY(),
                                layer.cropWidth(),
                                layer.cropHeight(),
                                layer.transform(),
                                layer.alpha(),
                                layer.visible());
                    }
                }
            }
        }

        default boolean hasActiveLayers(long handle) {
            long[] raw = getStats(handle);
            return raw != null && raw.length >= 2 && raw[1] > 0L;
        }

        int renderCompositeFrame(
                long handle, long shmPresenterHandle, int viewportW, int viewportH);

        default long waitForFrame(long handle, long lastSeenSeq, int timeoutMs) {
            return -1L;
        }

        long[] getStats(long handle);
    }

    private static final NativeAdapter JNI =
            new NativeAdapter() {
                @Override
                public boolean available() {
                    return nativeLoaded;
                }

                @Override
                public long create() {
                    return nativeCreate();
                }

                @Override
                public void destroy(long handle) {
                    nativeDestroy(handle);
                }

                @Override
                public boolean startSocket(long handle, String socketPath, String expectedToken) {
                    return nativeStartSocket(handle, socketPath, expectedToken);
                }

                @Override
                public void stopSocket(long handle) {
                    nativeStopSocket(handle);
                }

                @Override
                public boolean onSurfaceCreated(long handle, Surface surface) {
                    return nativeOnSurfaceCreated(handle, surface);
                }

                @Override
                public void onSurfaceChanged(long handle, int width, int height) {
                    nativeOnSurfaceChanged(handle, width, height);
                }

                @Override
                public void onSurfaceDestroyed(long handle) {
                    nativeOnSurfaceDestroyed(handle);
                }

                @Override
                public void onSharedGlContextLost(long handle) {
                    nativeOnSharedGlContextLost(handle);
                }

                @Override
                public void updateSceneLayer(
                        long handle,
                        long surfaceId,
                        int zOrder,
                        int x,
                        int y,
                        int w,
                        int h,
                        int cropX,
                        int cropY,
                        int cropW,
                        int cropH,
                        int transform,
                        float alpha,
                        boolean visible) {
                    nativeUpdateSceneLayer(
                            handle,
                            surfaceId,
                            zOrder,
                            x,
                            y,
                            w,
                            h,
                            cropX,
                            cropY,
                            cropW,
                            cropH,
                            transform,
                            alpha,
                            visible);
                }

                @Override
                public void clearSceneLayers(long handle) {
                    nativeClearSceneLayers(handle);
                }

                @Override
                public void applySceneLayers(long handle, List<SceneLayer> layers) {
                    if (layers == null) {
                        nativeClearSceneLayers(handle);
                        return;
                    }
                    if (layers.size() > UmlShmDisplayChannel.MAX_LAYERS_PER_FRAME) return;
                    int count = 0;
                    for (SceneLayer layer : layers) {
                        if (layer != null) {
                            count++;
                        }
                    }
                    // Zero length is an authoritative scene with no visible windows.
                    // Only clearSceneLayers() reverts to per-buffer placement.
                    long[] surfaceIds = new long[count];
                    int[] ints = new int[count * 10];
                    float[] alphas = new float[count];
                    boolean[] visibles = new boolean[count];
                    int idx = 0;
                    for (SceneLayer layer : layers) {
                        if (layer == null) {
                            continue;
                        }
                        int base = idx * 10;
                        surfaceIds[idx] = layer.surfaceId();
                        ints[base] = layer.zOrder();
                        ints[base + 1] = layer.x();
                        ints[base + 2] = layer.y();
                        ints[base + 3] = layer.width();
                        ints[base + 4] = layer.height();
                        ints[base + 5] = layer.cropX();
                        ints[base + 6] = layer.cropY();
                        ints[base + 7] = layer.cropWidth();
                        ints[base + 8] = layer.cropHeight();
                        ints[base + 9] = layer.transform();
                        alphas[idx] = layer.alpha();
                        visibles[idx] = layer.visible();
                        idx++;
                    }
                    nativeApplySceneLayers(handle, surfaceIds, ints, alphas, visibles);
                }

                @Override
                public boolean hasActiveLayers(long handle) {
                    return nativeHasActiveLayers(handle);
                }

                @Override
                public int renderCompositeFrame(
                        long handle, long shmPresenterHandle, int viewportW, int viewportH) {
                    return nativeRenderCompositeFrame(
                            handle, shmPresenterHandle, viewportW, viewportH);
                }

                @Override
                public long waitForFrame(long handle, long lastSeenSeq, int timeoutMs) {
                    return nativeWaitForFrame(handle, lastSeenSeq, timeoutMs);
                }

                @Override
                public long[] getStats(long handle) {
                    return nativeGetStats(handle);
                }
            };

    private final NativeAdapter adapter;
    private final Object lifecycleLock = new Object();
    private final ReentrantReadWriteLock nativeRwLock = new ReentrantReadWriteLock();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile long nativeHandle;
    private volatile boolean socketListening;
    private volatile boolean surfaceAttached;
    private volatile Consumer<HostCompositePolicy.ReasonCode> errorListener;
    private volatile Runnable frameAvailableListener;
    private volatile LongConsumer compositePresentedListener;
    private static final class Scene { volatile long lastCompositeNs; }
    private volatile Scene scene = new Scene();
    private int clearingScenes;
    private final AtomicReference<Runnable> firstCompositeListener = new AtomicReference<>();
    private Thread frameWatcherThread;

    public HostCompositorBridge() {
        this(JNI);
    }

    HostCompositorBridge(NativeAdapter adapter) {
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        if (adapter.available()) {
            try {
                this.nativeHandle = adapter.create();
            } catch (RuntimeException | LinkageError ignored) {
                this.nativeHandle = 0L;
            }
        }
    }

    public boolean isInitialized() {
        return !closed.get() && nativeHandle != 0L && adapter.available();
    }

    public boolean isSocketListening() {
        return !closed.get() && socketListening;
    }

    public boolean isOwnSurfaceAttached() {
        return !closed.get() && surfaceAttached;
    }

    public boolean hasActiveLayers() {
        nativeRwLock.readLock().lock();
        try {
            long handle = nativeHandle;
            if (closed.get() || handle == 0L || !adapter.available()) {
                return false;
            }
            return adapter.hasActiveLayers(handle);
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        } finally {
            nativeRwLock.readLock().unlock();
        }
    }

    public void setErrorListener(Consumer<HostCompositePolicy.ReasonCode> listener) {
        this.errorListener = listener;
    }

    void setFirstCompositeListener(Runnable listener) {
        firstCompositeListener.set(listener);
    }

    /** Registers a lightweight completion listener invoked with {@link System#nanoTime()} after each drawn composite frame. */
    public void setCompositePresentedListener(LongConsumer listener) {
        this.compositePresentedListener = listener;
    }

    /** Fresh AHB swaps only. A base repaint or a retired scene cannot prove a visible app. */
    long lastCompositeNs() {
        Scene current = scene;
        return !closed.get() && current != null ? current.lastCompositeNs : 0;
    }

    // Native clears and renders share the read lock. Retire the whole receipt holder
    // across the native call so a late swap can write only into its discarded scene.
    private synchronized void beginSceneClear() {
        clearingScenes++;
        scene = null;
    }

    private synchronized void endSceneClear() {
        if (--clearingScenes == 0) scene = new Scene();
    }

    /**
     * Registers a listener notified when a new AHB frame or scene layer update arrives.
     * Starts a lightweight daemon waiter thread while the composite socket is listening.
     */
    public void setFrameAvailableListener(Runnable listener) {
        this.frameAvailableListener = listener;
        synchronized (lifecycleLock) {
            if (listener != null && socketListening && isInitialized()) {
                ensureFrameWatcherLocked();
            }
        }
    }

    private void ensureFrameWatcherLocked() {
        if (frameWatcherThread != null && frameWatcherThread.isAlive()) {
            return;
        }
        final long handle = nativeHandle;
        if (handle == 0L || closed.get() || !socketListening) {
            return;
        }
        Thread watcher = new Thread(() -> {
            long lastSeq = 0L;
            while (!closed.get() && socketListening) {
                long nextSeq;
                nativeRwLock.readLock().lock();
                try {
                    long cur = nativeHandle;
                    if (closed.get() || !socketListening || cur != handle || cur == 0L) {
                        break;
                    }
                    nextSeq = adapter.waitForFrame(cur, lastSeq, 250);
                } catch (RuntimeException | LinkageError ignored) {
                    break;
                } finally {
                    nativeRwLock.readLock().unlock();
                }
                if (nextSeq < 0L) {
                    break;
                }
                if (nextSeq > lastSeq) {
                    lastSeq = nextSeq;
                    notifyFrameAvailable();
                }
            }
        }, "orchestella-comp-wake");
        watcher.setDaemon(true);
        frameWatcherThread = watcher;
        watcher.start();
    }

    private void notifyFrameAvailable() {
        Runnable listener = frameAvailableListener;
        if (listener != null && !closed.get()) {
            try {
                listener.run();
            } catch (RuntimeException ignored) {
            }
        }
    }

    public boolean startSocket(Path socketPath, String expectedToken) {
        if (!UmlGpuEndpointLayout.isValidUnixSocketPath(socketPath)
                || !UmlGpuEndpointLayout.isValidHexToken(expectedToken)) {
            return false;
        }
        String normalizedPath = socketPath.toAbsolutePath().normalize().toString();
        synchronized (lifecycleLock) {
            nativeRwLock.readLock().lock();
            try {
                if (!isInitialized()) {
                    return false;
                }
                boolean ok = adapter.startSocket(nativeHandle, normalizedPath, expectedToken);
                socketListening = ok;
                if (ok && frameAvailableListener != null) {
                    ensureFrameWatcherLocked();
                }
                return ok;
            } catch (RuntimeException | LinkageError failure) {
                socketListening = false;
                return false;
            } finally {
                nativeRwLock.readLock().unlock();
            }
        }
    }

    public void stopSocket() {
        Thread watcherToJoin;
        synchronized (lifecycleLock) {
            socketListening = false;
            watcherToJoin = frameWatcherThread;
            frameWatcherThread = null;
            nativeRwLock.readLock().lock();
            try {
                long handle = nativeHandle;
                if (handle != 0L && adapter.available()) {
                    adapter.stopSocket(handle);
                }
            } catch (RuntimeException | LinkageError ignored) {
            } finally {
                nativeRwLock.readLock().unlock();
            }
        }
        joinWatcherQuietly(watcherToJoin);
    }

    private static void joinWatcherQuietly(Thread watcher) {
        if (watcher != null && watcher != Thread.currentThread()) {
            try {
                watcher.join(1000L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public boolean onSurfaceCreated(Surface surface) {
        if (surface == null) {
            return false;
        }
        synchronized (lifecycleLock) {
            nativeRwLock.readLock().lock();
            try {
                if (!isInitialized()) {
                    return false;
                }
                boolean ok = adapter.onSurfaceCreated(nativeHandle, surface);
                surfaceAttached = ok;
                return ok;
            } catch (RuntimeException | LinkageError failure) {
                surfaceAttached = false;
                return false;
            } finally {
                nativeRwLock.readLock().unlock();
            }
        }
    }

    public void onSurfaceChanged(int width, int height) {
        if (width <= 0 || height <= 0) {
            return;
        }
        synchronized (lifecycleLock) {
            nativeRwLock.readLock().lock();
            try {
                if (!isInitialized()) {
                    return;
                }
                adapter.onSurfaceChanged(nativeHandle, width, height);
            } catch (RuntimeException | LinkageError ignored) {
            } finally {
                nativeRwLock.readLock().unlock();
            }
        }
    }

    public void onSurfaceDestroyed() {
        synchronized (lifecycleLock) {
            surfaceAttached = false;
            nativeRwLock.readLock().lock();
            try {
                long handle = nativeHandle;
                if (handle != 0L && adapter.available()) {
                    adapter.onSurfaceDestroyed(handle);
                }
            } catch (RuntimeException | LinkageError ignored) {
            } finally {
                nativeRwLock.readLock().unlock();
            }
        }
    }

    /**
     * Notifies the compositor on the shared GL render thread right before the shared EGLContext
     * and EGLDisplay (owned by {@link NativeGlesSurfacePresenter}) are torn down.
     */
    public void onSharedGlContextLost() {
        nativeRwLock.readLock().lock();
        try {
            long handle = nativeHandle;
            if (closed.get() || handle == 0L || !adapter.available() || surfaceAttached) {
                return;
            }
            adapter.onSharedGlContextLost(handle);
        } catch (RuntimeException | LinkageError ignored) {
        } finally {
            nativeRwLock.readLock().unlock();
        }
    }

    public void updateSceneLayer(SceneLayer layer) {
        if (layer == null) {
            return;
        }
        updateSceneLayer(
                layer.surfaceId(),
                layer.zOrder(),
                layer.x(),
                layer.y(),
                layer.width(),
                layer.height(),
                layer.cropX(),
                layer.cropY(),
                layer.cropWidth(),
                layer.cropHeight(),
                layer.transform(),
                layer.alpha(),
                layer.visible());
    }

    public void updateSceneLayer(
            long surfaceId,
            int zOrder,
            int x,
            int y,
            int w,
            int h,
            int cropX,
            int cropY,
            int cropW,
            int cropH,
            int transform,
            float alpha,
            boolean visible) {
        nativeRwLock.readLock().lock();
        try {
            long handle = nativeHandle;
            if (closed.get() || handle == 0L || !adapter.available()) {
                return;
            }
            adapter.updateSceneLayer(
                    handle, surfaceId, zOrder, x, y, w, h, cropX, cropY, cropW, cropH, transform,
                    alpha, visible);
        } catch (RuntimeException | LinkageError ignored) {
        } finally {
            nativeRwLock.readLock().unlock();
        }
    }

    public void applySceneLayers(List<SceneLayer> layers) {
        boolean applied = false;
        boolean empty = layers != null && layers.isEmpty();
        if (empty) beginSceneClear();
        nativeRwLock.readLock().lock();
        try {
            long handle = nativeHandle;
            if (closed.get() || handle == 0L || !adapter.available()) {
                return;
            }
            adapter.applySceneLayers(handle, layers);
            applied = true;
        } catch (RuntimeException | LinkageError ignored) {
        } finally {
            nativeRwLock.readLock().unlock();
            if (empty) endSceneClear();
        }
        if (applied) {
            // When the native wake thread is active, nativeApplySceneLayers() already bumped
            // incomingFrameSeq_ and notified frameCv_ only on state change; avoid redundant
            // caller-thread wakeups. Keep synchronous fallback when no watcher thread is active.
            boolean watcherActive;
            synchronized (lifecycleLock) {
                watcherActive = socketListening
                        && frameWatcherThread != null
                        && frameWatcherThread.isAlive();
            }
            if (!watcherActive) {
                notifyFrameAvailable();
            }
        }
    }

    public void clearSceneLayers() {
        beginSceneClear();
        nativeRwLock.readLock().lock();
        try {
            long handle = nativeHandle;
            if (closed.get() || handle == 0L || !adapter.available()) {
                return;
            }
            adapter.clearSceneLayers(handle);
        } catch (RuntimeException | LinkageError ignored) {
        } finally {
            nativeRwLock.readLock().unlock();
            endSceneClear();
        }
    }

    /**
     * Renders one multi-layer composite frame. Returns {@code >= 1} if drawn, {@code 0} if idle
     * or not ready, or {@code -1} on fatal EGL/GL error (notifying {@code errorListener}).
     */
    public int renderCompositeFrame(long shmPresenterHandle, int viewportW, int viewportH) {
        if (viewportW <= 0 || viewportH <= 0) {
            return 0;
        }
        Scene rendering = scene;
        int result;
        nativeRwLock.readLock().lock();
        try {
            long handle = nativeHandle;
            if (closed.get() || handle == 0L || !adapter.available()) {
                return 0;
            }
            if (shmPresenterHandle == 0L && !surfaceAttached) {
                return 0;
            }
            result = adapter.renderCompositeFrame(handle, shmPresenterHandle, viewportW, viewportH);
        } catch (RuntimeException | LinkageError failure) {
            result = -1;
        } finally {
            nativeRwLock.readLock().unlock();
        }
        if (result == REPAINT_ONLY) return 1;
        if (result >= 1) {
            long stamp = System.nanoTime();
            if (rendering == null || rendering != scene) return result;
            rendering.lastCompositeNs = stamp;
            Runnable first = firstCompositeListener.getAndSet(null);
            if (first != null && !closed.get()) {
                first.run();
            }
            LongConsumer listener = compositePresentedListener;
            if (listener != null && !closed.get()) {
                try {
                    listener.accept(stamp);
                } catch (RuntimeException ignored) {
                }
            }
        } else if (result < 0) {
            Consumer<HostCompositePolicy.ReasonCode> listener = errorListener;
            if (listener != null) {
                listener.accept(HostCompositePolicy.ReasonCode.HOST_COMPOSITE_EGL_IMAGE_FAILED);
            }
        }
        return result;
    }

    public Stats getStats() {
        nativeRwLock.readLock().lock();
        try {
            long handle = nativeHandle;
            if (closed.get() || handle == 0L || !adapter.available()) {
                return Stats.ZERO;
            }
            long[] raw = adapter.getStats(handle);
            if (raw == null || raw.length < 5) {
                return Stats.ZERO;
            }
            return new Stats(raw[0], raw[1], raw[2], raw[3], raw[4]);
        } catch (RuntimeException | LinkageError ignored) {
            return Stats.ZERO;
        } finally {
            nativeRwLock.readLock().unlock();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        errorListener = null;
        frameAvailableListener = null;
        firstCompositeListener.set(null);
        compositePresentedListener = null;
        Thread watcherToJoin;
        synchronized (lifecycleLock) {
            socketListening = false;
            surfaceAttached = false;
            watcherToJoin = frameWatcherThread;
            frameWatcherThread = null;
            nativeRwLock.readLock().lock();
            try {
                long handle = nativeHandle;
                if (handle != 0L && adapter.available()) {
                    adapter.stopSocket(handle);
                }
            } catch (RuntimeException | LinkageError ignored) {
            } finally {
                nativeRwLock.readLock().unlock();
            }
        }
        // Wait for the wake thread to exit waitForFrame() before destroying native HostCompositor.
        joinWatcherQuietly(watcherToJoin);
        // Acquire exclusive writeLock so no in-flight JNI render/update/stats call can UAF nativeHandle.
        nativeRwLock.writeLock().lock();
        try {
            long handle = nativeHandle;
            nativeHandle = 0L;
            if (handle != 0L && adapter.available()) {
                try {
                    adapter.onSurfaceDestroyed(handle);
                } catch (RuntimeException | LinkageError ignored) {
                }
                try {
                    adapter.destroy(handle);
                } catch (RuntimeException | LinkageError ignored) {
                }
            }
        } finally {
            nativeRwLock.writeLock().unlock();
        }
    }

    // JNI bindings matching app/src/main/cpp/uml_ahb_compositor_jni.cpp
    private static native long nativeCreate();

    private static native void nativeDestroy(long handle);

    private static native boolean nativeStartSocket(
            long handle, String socketPath, String expectedToken);

    private static native void nativeStopSocket(long handle);

    private static native boolean nativeOnSurfaceCreated(long handle, Surface surface);

    private static native void nativeOnSurfaceChanged(long handle, int width, int height);

    private static native void nativeOnSurfaceDestroyed(long handle);

    private static native void nativeOnSharedGlContextLost(long handle);

    private static native void nativeUpdateSceneLayer(
            long handle,
            long surfaceId,
            int zOrder,
            int x,
            int y,
            int w,
            int h,
            int cropX,
            int cropY,
            int cropW,
            int cropH,
            int transform,
            float alpha,
            boolean visible);

    private static native void nativeApplySceneLayers(
            long handle,
            long[] surfaceIds,
            int[] ints,
            float[] alphas,
            boolean[] visibles);

    private static native void nativeClearSceneLayers(long handle);

    private static native boolean nativeHasActiveLayers(long handle);

    private static native int nativeRenderCompositeFrame(
            long handle, long shmPresenterHandle, int viewportW, int viewportH);

    private static native long nativeWaitForFrame(long handle, long lastSeenSeq, int timeoutMs);

    private static native long[] nativeGetStats(long handle);
}
