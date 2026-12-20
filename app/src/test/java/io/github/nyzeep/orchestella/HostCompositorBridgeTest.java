package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.graphics.SurfaceTexture;
import android.view.Surface;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

public final class HostCompositorBridgeTest {
    private static final String TOKEN = "01234567".repeat(8);

    private static class FakeBridgeAdapter implements HostCompositorBridge.NativeAdapter {
        boolean available = true;
        long handle = 42L;
        boolean startSocketResult = true;
        boolean surfaceCreatedResult = true;
        int renderResult = 1;
        RuntimeException renderException;
        long[] stats = new long[] {12L, 3L, 9L, 1L, 450L};

        String lastSocketPath;
        String lastToken;
        int startSocketCalls;
        int stopSocketCalls;
        int surfaceCreatedCalls;
        int surfaceChangedCalls;
        int surfaceDestroyedCalls;
        int sharedGlContextLostCalls;
        int clearLayersCalls;
        int destroyCalls;
        final List<HostCompositorBridge.SceneLayer> updatedLayers = new ArrayList<>();
        long lastShmHandle;
        int lastViewportW;
        int lastViewportH;

        @Override
        public boolean available() {
            return available;
        }

        @Override
        public long create() {
            return handle;
        }

        @Override
        public void destroy(long h) {
            destroyCalls++;
        }

        @Override
        public boolean startSocket(long h, String socketPath, String expectedToken) {
            startSocketCalls++;
            lastSocketPath = socketPath;
            lastToken = expectedToken;
            return startSocketResult;
        }

        @Override
        public void stopSocket(long h) {
            stopSocketCalls++;
        }

        @Override
        public boolean onSurfaceCreated(long h, Surface surface) {
            surfaceCreatedCalls++;
            return surfaceCreatedResult;
        }

        @Override
        public void onSurfaceChanged(long h, int width, int height) {
            surfaceChangedCalls++;
        }

        @Override
        public void onSurfaceDestroyed(long h) {
            surfaceDestroyedCalls++;
        }

        @Override
        public void onSharedGlContextLost(long h) {
            sharedGlContextLostCalls++;
        }

        @Override
        public void updateSceneLayer(
                long h,
                long surfaceId,
                int zOrder,
                int x,
                int y,
                int w,
                int hPx,
                int cropX,
                int cropY,
                int cropW,
                int cropH,
                int transform,
                float alpha,
                boolean visible) {
            updatedLayers.add(
                    new HostCompositorBridge.SceneLayer(
                            surfaceId, zOrder, x, y, w, hPx, cropX, cropY, cropW, cropH,
                            transform, alpha, visible));
        }

        @Override
        public void clearSceneLayers(long h) {
            clearLayersCalls++;
            updatedLayers.clear();
        }

        @Override
        public int renderCompositeFrame(long h, long shmPresenterHandle, int viewportW, int viewportH) {
            if (renderException != null) {
                throw renderException;
            }
            lastShmHandle = shmPresenterHandle;
            lastViewportW = viewportW;
            lastViewportH = viewportH;
            return renderResult;
        }

        @Override
        public long[] getStats(long h) {
            return stats;
        }
    }

    @Test
    public void validatesSocketPathAndTokenBeforeBindingNativeSocket() {
        FakeBridgeAdapter adapter = new FakeBridgeAdapter();
        HostCompositorBridge bridge = new HostCompositorBridge(adapter);
        assertTrue(bridge.isInitialized());

        // Path exceeding 107-byte sun_path limit must be rejected cleanly without calling native.
        String longPath = "/data/user/0/io.github.nyzeep.orchestella/" + "a".repeat(80) + "/c.sock";
        assertFalse(bridge.startSocket(Paths.get(longPath), TOKEN));
        assertEquals(0, adapter.startSocketCalls);

        // Non-hex or wrong-length token must be rejected.
        Path validSock = Paths.get("/tmp/ug-0123456789ab/c.sock");
        assertFalse(bridge.startSocket(validSock, "not-a-64-hex-token"));
        assertEquals(0, adapter.startSocketCalls);

        assertTrue(bridge.startSocket(validSock, TOKEN));
        assertTrue(bridge.isSocketListening());
        assertEquals(1, adapter.startSocketCalls);
        assertEquals(TOKEN, adapter.lastToken);

        bridge.stopSocket();
        assertFalse(bridge.isSocketListening());
        assertEquals(1, adapter.stopSocketCalls);

        bridge.close();
        bridge.close(); // idempotent
        assertFalse(bridge.isInitialized());
        assertEquals(1, adapter.destroyCalls);
    }

    @Test
    public void appliesSceneLayersNotifiesErrorsAndReportsStats() {
        FakeBridgeAdapter adapter = new FakeBridgeAdapter();
        HostCompositorBridge bridge = new HostCompositorBridge(adapter);
        AtomicReference<HostCompositePolicy.ReasonCode> errorRef = new AtomicReference<>();
        bridge.setErrorListener(errorRef::set);

        HostCompositorBridge.SceneLayer layer =
                new HostCompositorBridge.SceneLayer(
                        77L, 2, 10, 20, 800, 600, 0, 0, 800, 600, 0, 0.9f, true);
        bridge.applySceneLayers(List.of(layer));
        assertEquals(1, adapter.clearLayersCalls);
        assertEquals(1, adapter.updatedLayers.size());
        assertEquals(77L, adapter.updatedLayers.get(0).surfaceId());

        assertEquals(1, bridge.renderCompositeFrame(9001L, 1920, 1080));
        assertEquals(9001L, adapter.lastShmHandle);
        assertEquals(1920, adapter.lastViewportW);
        assertEquals(1080, adapter.lastViewportH);

        HostCompositorBridge.Stats stats = bridge.getStats();
        assertEquals(12L, stats.compositeFrames());
        assertEquals(3L, stats.activeLayers());
        assertEquals(9L, stats.ahbCacheHits());
        assertEquals(1L, stats.ahbErrors());
        assertEquals(450L, stats.lastAcquireLatencyUs());

        adapter.renderResult = -1;
        assertEquals(-1, bridge.renderCompositeFrame(9001L, 1920, 1080));
        assertEquals(
                HostCompositePolicy.ReasonCode.HOST_COMPOSITE_EGL_IMAGE_FAILED, errorRef.get());

        errorRef.set(null);
        adapter.renderException = new IllegalStateException("eglMakeCurrent lost");
        assertEquals(-1, bridge.renderCompositeFrame(9001L, 1920, 1080));
        assertEquals(
                HostCompositePolicy.ReasonCode.HOST_COMPOSITE_EGL_IMAGE_FAILED, errorRef.get());

        bridge.close();
        assertEquals(HostCompositorBridge.Stats.ZERO, bridge.getStats());
    }

    @Test
    public void nativeGlesSurfacePresenterDelegatesCompositeFrameOnRenderThread() {
        FakeBridgeAdapter bridgeAdapter = new FakeBridgeAdapter();
        HostCompositorBridge bridge = new HostCompositorBridge(bridgeAdapter);

        Surface fakeSurface = new Surface((SurfaceTexture) null);
        NativeGlesSurfacePresenter.NativeAdapter presenterAdapter =
                new NativeGlesSurfacePresenter.NativeAdapter() {
                    @Override public boolean available() { return true; }
                    @Override public boolean isSurfaceValid(Surface candidate) {
                        return candidate == fakeSurface;
                    }
                    @Override public long create() { return 555L; }
                    @Override public void release(long handle) {}
                    @Override public boolean surfaceCreated(long handle, Surface surface) { return true; }
                    @Override public void surfaceChanged(long handle, int width, int height) {}
                    @Override public void surfaceDestroyed(long handle) {}
                    @Override public boolean present(long h, int[] p, int w, int ht,
                            ViewportAspectCalculator.ViewportMapping m) { return true; }
                    @Override public void clear(long handle, int color) {}
                    @Override public float lastPresentTimeMs(long handle) { return 1.0f; }
                };

        NativeGlesSurfacePresenter presenter =
                new NativeGlesSurfacePresenter(
                        presenterAdapter, NativeGlesSurfacePresenter.RenderExecutor.DIRECT);
        try {
            presenter.onSurfaceCreated(fakeSurface);
            presenter.onSurfaceChanged(1280, 720);
            presenter.setHostCompositorBridge(bridge);

            assertTrue(presenter.renderCompositeFrame(1280, 720));
            assertEquals(555L, bridgeAdapter.lastShmHandle);
            assertEquals(1280, bridgeAdapter.lastViewportW);
            assertEquals(720, bridgeAdapter.lastViewportH);
            assertTrue(presenter.lastPresentationSucceeded());
            assertEquals(1L, presenter.getPresentCallCount());

            bridgeAdapter.renderResult = -1;
            assertFalse(presenter.renderCompositeFrame(1280, 720));
            assertFalse(presenter.isReady());
        } finally {
            presenter.release();
            bridge.close();
        }
    }

    @Test
    public void sceneLayerOrAhbArrivalAutoSchedulesCompositeAndDefersBaseSwap() {
        FakeBridgeAdapter bridgeAdapter = new FakeBridgeAdapter();
        HostCompositorBridge bridge = new HostCompositorBridge(bridgeAdapter);

        Surface fakeSurface = new Surface((SurfaceTexture) null);
        List<Boolean> deferSwapHistory = new ArrayList<>();
        NativeGlesSurfacePresenter.NativeAdapter presenterAdapter =
                new NativeGlesSurfacePresenter.NativeAdapter() {
                    @Override public boolean available() { return true; }
                    @Override public boolean isSurfaceValid(Surface candidate) {
                        return candidate == fakeSurface;
                    }
                    @Override public long create() { return 777L; }
                    @Override public void release(long handle) {}
                    @Override public boolean surfaceCreated(long handle, Surface surface) { return true; }
                    @Override public void surfaceChanged(long handle, int width, int height) {}
                    @Override public void surfaceDestroyed(long handle) {}
                    @Override public boolean present(long h, int[] p, int w, int ht,
                            ViewportAspectCalculator.ViewportMapping m) { return true; }
                    @Override public boolean presentRgbaDirty(long h, java.nio.ByteBuffer b, int off,
                            int w, int ht, int stride, int dx, int dy, int dw, int dh,
                            ViewportAspectCalculator.ViewportMapping m) { return true; }
                    @Override public void setDeferSwap(long handle, boolean defer) {
                        deferSwapHistory.add(defer);
                    }
                    @Override public void clear(long handle, int color) {}
                    @Override public float lastPresentTimeMs(long handle) { return 1.0f; }
                };

        NativeGlesSurfacePresenter presenter =
                new NativeGlesSurfacePresenter(
                        presenterAdapter, NativeGlesSurfacePresenter.RenderExecutor.DIRECT);
        try {
            presenter.onSurfaceCreated(fakeSurface);
            presenter.onSurfaceChanged(1280, 720);
            presenter.setHostCompositorBridge(bridge);

            List<Long> presenterTs = new ArrayList<>();
            List<Long> compositeTs = new ArrayList<>();
            presenter.setPresentationTimestampListener(presenterTs::add);
            bridge.setCompositePresentedListener(compositeTs::add);

            // Scene layer update triggers coalesced composite draw even with zero SHM frames.
            bridge.applySceneLayers(List.of(
                    new HostCompositorBridge.SceneLayer(
                            11L, 1, 0, 0, 800, 600, 0, 0, 800, 600, 0, 1.0f, true)));
            assertEquals(777L, bridgeAdapter.lastShmHandle);
            assertEquals(1L, presenter.getPresentCallCount());
            assertEquals(1, presenterTs.size());
            assertEquals(1, compositeTs.size());

            // Base SHM frame with active AHB layers defers solo swap and composites in one swap.
            java.nio.ByteBuffer rgba = java.nio.ByteBuffer.allocateDirect(4 * 4 * 4);
            ViewportAspectCalculator.ViewportMapping mapping =
                    ViewportAspectCalculator.calculate(4, 4, 1280, 720);
            presenter.presentRgba(rgba, 4, 4, 16, mapping);
            assertEquals(List.of(true, false), deferSwapHistory);
            assertTrue(presenter.lastPresentationSucceeded());
            assertEquals(2L, presenter.getPresentCallCount());
            assertEquals(2, presenterTs.size());
            assertEquals(2, compositeTs.size());
            assertTrue(presenterTs.get(1) >= presenterTs.get(0));
            assertTrue(compositeTs.get(1) >= compositeTs.get(0));

            bridgeAdapter.renderResult = HostCompositorBridge.REPAINT_ONLY;
            presenter.presentRgba(rgba, 4, 4, 16, mapping);
            assertTrue(presenter.lastPresentationSucceeded());
            assertEquals(3, presenterTs.size());
            assertEquals("Base repaint must not inflate the AHB rate", 2, compositeTs.size());
            assertEquals((long) compositeTs.get(1), bridge.lastCompositeNs());
            bridge.clearSceneLayers();
            assertEquals(0L, bridge.lastCompositeNs());

            // Destroying shared EGL surface must notify bridge before tearing down shared context.
            presenter.onSurfaceDestroyed();
            assertEquals(1, bridgeAdapter.sharedGlContextLostCalls);
        } finally {
            presenter.release();
            bridge.close();
        }
    }

    @Test
    public void closeWaitsForInFlightRenderAndFrameWatcherBeforeDestroy() throws Exception {
        java.util.concurrent.CountDownLatch inRender = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseRender = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch inWaiter = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean destroyedWhileBusy =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean renderBusy =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean waiterBusy =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean socketStopped =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        FakeBridgeAdapter adapter = new FakeBridgeAdapter() {
            @Override
            public void stopSocket(long h) {
                super.stopSocket(h);
                socketStopped.set(true);
            }

            @Override
            public long waitForFrame(long h, long lastSeenSeq, int timeoutMs) {
                waiterBusy.set(true);
                inWaiter.countDown();
                try {
                    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(500);
                    while (!socketStopped.get() && System.nanoTime() < deadline) {
                        Thread.sleep(5);
                    }
                    return -1L;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return -1L;
                } finally {
                    waiterBusy.set(false);
                }
            }

            @Override
            public int renderCompositeFrame(long h, long shmPresenterHandle, int viewportW, int viewportH) {
                renderBusy.set(true);
                inRender.countDown();
                try {
                    releaseRender.await(2, java.util.concurrent.TimeUnit.SECONDS);
                    return 1;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return 0;
                } finally {
                    renderBusy.set(false);
                }
            }

            @Override
            public void destroy(long h) {
                if (renderBusy.get() || waiterBusy.get()) {
                    destroyedWhileBusy.set(true);
                }
                super.destroy(h);
            }
        };

        HostCompositorBridge bridge = new HostCompositorBridge(adapter);
        bridge.setFrameAvailableListener(() -> {});
        assertTrue(bridge.startSocket(Paths.get("/tmp/ug-0123456789ab/c.sock"), TOKEN));
        assertTrue(inWaiter.await(2, java.util.concurrent.TimeUnit.SECONDS));

        Thread renderThread = new Thread(() -> bridge.renderCompositeFrame(99L, 640, 480));
        renderThread.start();
        assertTrue(inRender.await(2, java.util.concurrent.TimeUnit.SECONDS));

        Thread closer = new Thread(bridge::close);
        closer.start();
        Thread.sleep(40);
        assertEquals("destroy must wait for in-flight render", 0, adapter.destroyCalls);
        releaseRender.countDown();

        closer.join(3000);
        renderThread.join(3000);
        assertFalse(closer.isAlive());
        assertFalse(destroyedWhileBusy.get());
        assertEquals(1, adapter.destroyCalls);
    }

    @Test
    public void renderDuringNativeClearCannotProveTheNextScene() throws Exception {
        var clearing = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        FakeBridgeAdapter adapter = new FakeBridgeAdapter() {
            @Override public void clearSceneLayers(long handle) {
                clearing.countDown();
                try {
                    release.await(3, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                super.clearSceneLayers(handle);
            }
        };
        try (var bridge = new HostCompositorBridge(adapter)) {
            bridge.renderCompositeFrame(1, 640, 480);
            assertTrue(bridge.lastCompositeNs() > 0);
            Thread reset = new Thread(bridge::clearSceneLayers);
            reset.start();
            try {
                assertTrue(clearing.await(2, java.util.concurrent.TimeUnit.SECONDS));
                bridge.renderCompositeFrame(1, 640, 480);
                assertEquals(0L, bridge.lastCompositeNs());
            } finally {
                release.countDown();
                reset.join(2000);
            }
            assertFalse(reset.isAlive());
            assertEquals(0L, bridge.lastCompositeNs());
            bridge.renderCompositeFrame(1, 640, 480);
            assertTrue(bridge.lastCompositeNs() > 0);
        }
    }

    @Test
    public void hasActiveLayersUsesFastPathAndApplySceneLayersIsBatched() {
        java.util.concurrent.atomic.AtomicInteger getStatsCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger hasActiveCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger batchCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        List<HostCompositorBridge.SceneLayer> batchPayload = new ArrayList<>();
        FakeBridgeAdapter adapter = new FakeBridgeAdapter() {
            @Override
            public long[] getStats(long h) {
                getStatsCalls.incrementAndGet();
                return super.getStats(h);
            }

            @Override
            public boolean hasActiveLayers(long h) {
                hasActiveCalls.incrementAndGet();
                return true;
            }

            @Override
            public void applySceneLayers(long h, List<HostCompositorBridge.SceneLayer> layers) {
                batchCalls.incrementAndGet();
                batchPayload.clear();
                batchPayload.addAll(layers);
            }
        };

        HostCompositorBridge bridge = new HostCompositorBridge(adapter);
        try {
            assertTrue(bridge.hasActiveLayers());
            assertEquals(1, hasActiveCalls.get());
            assertEquals(0, getStatsCalls.get());

            HostCompositorBridge.SceneLayer a =
                    new HostCompositorBridge.SceneLayer(1L, 1, 0, 0, 640, 480, 0, 0, 640, 480, 0, 1.0f, true);
            HostCompositorBridge.SceneLayer b =
                    new HostCompositorBridge.SceneLayer(2L, 2, 10, 10, 320, 240, 0, 0, 320, 240, 0, 0.8f, true);
            bridge.applySceneLayers(List.of(a, b));
            assertEquals(1, batchCalls.get());
            assertEquals(0, adapter.clearLayersCalls);
            assertEquals(2, batchPayload.size());
        } finally {
            bridge.close();
        }
    }

    @Test
    public void scheduleCompositeFrameCoalescesWakesArrivingDuringRender() {
        FakeBridgeAdapter bridgeAdapter = new FakeBridgeAdapter();
        HostCompositorBridge bridge = new HostCompositorBridge(bridgeAdapter);
        Surface fakeSurface = new Surface((SurfaceTexture) null);
        NativeGlesSurfacePresenter.NativeAdapter presenterAdapter =
                new NativeGlesSurfacePresenter.NativeAdapter() {
                    @Override public boolean available() { return true; }
                    @Override public boolean isSurfaceValid(Surface candidate) {
                        return candidate == fakeSurface;
                    }
                    @Override public long create() { return 888L; }
                    @Override public void release(long handle) {}
                    @Override public boolean surfaceCreated(long handle, Surface surface) { return true; }
                    @Override public void surfaceChanged(long handle, int width, int height) {}
                    @Override public void surfaceDestroyed(long handle) {}
                    @Override public boolean present(long h, int[] p, int w, int ht,
                            ViewportAspectCalculator.ViewportMapping m) { return true; }
                    @Override public void clear(long handle, int color) {}
                    @Override public float lastPresentTimeMs(long handle) { return 1.0f; }
                };

        java.util.ArrayDeque<Runnable> queue = new java.util.ArrayDeque<>();
        NativeGlesSurfacePresenter.RenderExecutor queuedExecutor =
                new NativeGlesSurfacePresenter.RenderExecutor() {
                    @Override public boolean post(Runnable task) { queue.addLast(task); return true; }
                    @Override public void runSync(Runnable task) { task.run(); }
                    @Override public boolean isOnRenderThread() { return true; }
                    @Override public void shutdown() { queue.clear(); }
                };
        java.util.concurrent.atomic.AtomicInteger renderCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        NativeGlesSurfacePresenter presenter = new NativeGlesSurfacePresenter(presenterAdapter, queuedExecutor);
        try {
            presenter.onSurfaceCreated(fakeSurface);
            presenter.onSurfaceChanged(1280, 720);
            presenter.setHostCompositorBridge(bridge);
            bridgeAdapter.renderResult = 1;
            bridge.setCompositePresentedListener(ts -> {
                if (renderCalls.incrementAndGet() == 1) {
                    // Simulate 3 bursts arriving while the first composite render is executing.
                    bridge.applySceneLayers(List.of());
                    bridge.applySceneLayers(List.of());
                    bridge.applySceneLayers(List.of());
                }
            });

            bridge.applySceneLayers(List.of());
            assertEquals("Only one render task should be queued initially", 1, queue.size());
            queue.removeFirst().run();
            assertEquals("Bursts during render must coalesce into one follow-up task", 1, queue.size());
            queue.removeFirst().run();
            assertEquals("Exactly two renders total (initial + coalesced follow-up)", 2, renderCalls.get());
            assertEquals(0, queue.size());
        } finally {
            presenter.release();
            bridge.close();
        }
    }
}
