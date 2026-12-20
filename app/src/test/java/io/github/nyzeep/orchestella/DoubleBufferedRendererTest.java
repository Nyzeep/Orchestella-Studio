package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public final class DoubleBufferedRendererTest {

    private static class TestPresenter implements DoubleBufferedRenderer.SurfacePresenter {
        static final class PresentationRecord {
            final int[] pixels;
            final int width;
            final int height;
            final ViewportAspectCalculator.ViewportMapping mapping;

            PresentationRecord(int[] pixels, int width, int height, ViewportAspectCalculator.ViewportMapping mapping) {
                this.pixels = pixels.clone();
                this.width = width;
                this.height = height;
                this.mapping = mapping;
            }
        }

        boolean ready = true;
        final List<PresentationRecord> presentations = new ArrayList<>();
        int clearCount = 0;
        int releaseCount = 0;

        @Override
        public boolean isReady() {
            return ready;
        }

        @Override
        public void present(int[] pixels, int width, int height, ViewportAspectCalculator.ViewportMapping mapping) {
            presentations.add(new PresentationRecord(pixels, width, height, mapping));
        }

        @Override
        public void clear(int color) {
            clearCount++;
        }

        @Override
        public void release() {
            releaseCount++;
            ready = false;
        }
    }

    private static final class TestVsyncScheduler implements DoubleBufferedRenderer.VsyncScheduler {
        Runnable registeredCallback;
        int requestCount = 0;
        int cancelCount = 0;

        @Override
        public void requestVsync(Runnable callback) {
            this.registeredCallback = callback;
            requestCount++;
        }

        @Override
        public void cancel() {
            this.registeredCallback = null;
            cancelCount++;
        }

        void triggerVsync() {
            Runnable cb = registeredCallback;
            registeredCallback = null;
            if (cb != null) {
                cb.run();
            }
        }
    }

    private DisplayChannel.FrameData createFrame(int width, int height, int format, byte[] data, long frameId) {
        return new DisplayChannel.FrameData(
                width,
                height,
                width * 4,
                format,
                data,
                frameId,
                System.nanoTime()
        );
    }

    @Test
    public void doubleBufferingPingPongSwap() {
        TestPresenter presenter = new TestPresenter();
        TestVsyncScheduler scheduler = new TestVsyncScheduler();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, scheduler);
        renderer.setViewportSize(1920, 1080);

        byte[] pixels1 = new byte[4 * 4]; // 2x2
        DisplayChannel.FrameData frame1 = createFrame(2, 2, DisplayChannel.FrameData.FORMAT_RGBA_8888, pixels1, 101);

        renderer.onFrameAvailable(frame1);
        assertTrue(renderer.hasNewFrame());
        assertEquals(0, presenter.presentations.size());

        // VSYNC tick consumes frame1
        scheduler.triggerVsync();
        assertEquals(1, presenter.presentations.size());
        assertEquals(1, renderer.getRenderedFrameCount());
        assertFalse(renderer.hasNewFrame());

        // Frame 2
        byte[] pixels2 = new byte[4 * 4];
        DisplayChannel.FrameData frame2 = createFrame(2, 2, DisplayChannel.FrameData.FORMAT_RGBA_8888, pixels2, 102);

        renderer.onFrameAvailable(frame2);
        assertTrue(renderer.hasNewFrame());

        scheduler.triggerVsync();
        assertEquals(2, presenter.presentations.size());
        assertEquals(2, renderer.getRenderedFrameCount());
        assertEquals(0, renderer.getDroppedFrameCount());
    }

    @Test
    public void staticSceneDoesNotRedrawOnVsync() {
        TestPresenter presenter = new TestPresenter();
        TestVsyncScheduler scheduler = new TestVsyncScheduler();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, scheduler);
        renderer.setViewportSize(1920, 1080);

        byte[] pixels = new byte[4 * 4];
        renderer.onFrameAvailable(createFrame(2, 2, DisplayChannel.FrameData.FORMAT_RGBA_8888, pixels, 1));
        scheduler.triggerVsync();
        assertEquals(1, presenter.presentations.size());

        // Without any new frame, multiple VSYNC ticks should not perform redrawing
        for (int i = 0; i < 10; i++) {
            scheduler.triggerVsync();
        }

        assertEquals(1, presenter.presentations.size());
        assertEquals(1, renderer.getRenderedFrameCount());
    }

    @Test
    public void dropsLaggingStaleFramesWhenProducerOutpacesConsumer() {
        TestPresenter presenter = new TestPresenter();
        TestVsyncScheduler scheduler = new TestVsyncScheduler();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, scheduler);
        renderer.setViewportSize(1920, 1080);

        byte[] p1 = new byte[]{1, 1, 1, (byte) 255, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
        byte[] p2 = new byte[]{2, 2, 2, (byte) 255, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
        byte[] p3 = new byte[]{3, 3, 3, (byte) 255, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
        byte[] p4 = new byte[]{4, 4, 4, (byte) 255, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};

        // Producer pushes 4 frames before VSYNC fires
        renderer.onFrameAvailable(createFrame(2, 2, DisplayChannel.FrameData.FORMAT_RGBA_8888, p1, 1));
        renderer.onFrameAvailable(createFrame(2, 2, DisplayChannel.FrameData.FORMAT_RGBA_8888, p2, 2));
        renderer.onFrameAvailable(createFrame(2, 2, DisplayChannel.FrameData.FORMAT_RGBA_8888, p3, 3));
        renderer.onFrameAvailable(createFrame(2, 2, DisplayChannel.FrameData.FORMAT_RGBA_8888, p4, 4));

        assertEquals(3, renderer.getDroppedFrameCount());
        assertTrue(renderer.hasNewFrame());

        // VSYNC consumes only the latest frame (p4)
        scheduler.triggerVsync();
        assertEquals(1, presenter.presentations.size());
        assertEquals(1, renderer.getRenderedFrameCount());
        assertEquals(3, renderer.getDroppedFrameCount());

        // Check that pixel 0 corresponds to p4 (R=4, G=4, B=4, A=255)
        int presentedPixel = presenter.presentations.get(0).pixels[0];
        int expectedArgb = (0xFF << 24) | (4 << 16) | (4 << 8) | 4;
        assertEquals(expectedArgb, presentedPixel);
    }

    @Test
    public void pixelFormatConversionRgba8888() {
        TestPresenter presenter = new TestPresenter();
        TestVsyncScheduler scheduler = new TestVsyncScheduler();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, scheduler);
        renderer.setViewportSize(100, 100);

        // 1x2 image:
        // Pixel 0: R=255, G=0, B=0, A=255 (Red) -> 0xFFFF0000
        // Pixel 1: R=0, G=255, B=0, A=128 (Semi-transparent Green) -> 0x8000FF00
        byte[] bytes = new byte[]{
                (byte) 255, 0, 0, (byte) 255,
                0, (byte) 255, 0, (byte) 128
        };
        renderer.onFrameAvailable(new DisplayChannel.FrameData(
                1, 2, 4, DisplayChannel.FrameData.FORMAT_RGBA_8888, bytes, 1, 0));
        scheduler.triggerVsync();

        assertEquals(1, presenter.presentations.size());
        int[] pixels = presenter.presentations.get(0).pixels;
        assertEquals(0xFFFF0000, pixels[0]);
        assertEquals(0x8000FF00, pixels[1]);
    }

    @Test
    public void pixelFormatConversionRgbx8888() {
        TestPresenter presenter = new TestPresenter();
        TestVsyncScheduler scheduler = new TestVsyncScheduler();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, scheduler);
        renderer.setViewportSize(100, 100);

        // RGBX: X is ignored, Alpha forced to 0xFF
        byte[] bytes = new byte[]{
                (byte) 255, (byte) 128, 0, 0 // R=255, G=128, B=0, X=0
        };
        renderer.onFrameAvailable(new DisplayChannel.FrameData(
                1, 1, 4, DisplayChannel.FrameData.FORMAT_RGBX_8888, bytes, 1, 0));
        scheduler.triggerVsync();

        int[] pixels = presenter.presentations.get(0).pixels;
        assertEquals(0xFFFF8000, pixels[0]);
    }

    @Test
    public void pixelFormatConversionBgra8888() {
        TestPresenter presenter = new TestPresenter();
        TestVsyncScheduler scheduler = new TestVsyncScheduler();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, scheduler);
        renderer.setViewportSize(100, 100);

        // BGRA: B=255, G=0, R=0, A=255 -> 0xFF0000FF (Blue in ARGB)
        byte[] bytes = new byte[]{
                (byte) 255, 0, 0, (byte) 255
        };
        renderer.onFrameAvailable(new DisplayChannel.FrameData(
                1, 1, 4, DisplayChannel.FrameData.FORMAT_BGRA_8888, bytes, 1, 0));
        scheduler.triggerVsync();

        int[] pixels = presenter.presentations.get(0).pixels;
        assertEquals(0xFF0000FF, pixels[0]);
    }

    @Test
    public void pixelFormatConversionBgrx8888() {
        TestPresenter presenter = new TestPresenter();
        TestVsyncScheduler scheduler = new TestVsyncScheduler();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, scheduler);
        renderer.setViewportSize(100, 100);

        // BGRX: B=0, G=255, R=255, X=12 -> ARGB Yellow (0xFFFFFF00)
        byte[] bytes = new byte[]{
                0, (byte) 255, (byte) 255, 12
        };
        renderer.onFrameAvailable(new DisplayChannel.FrameData(
                1, 1, 4, DisplayChannel.FrameData.FORMAT_BGRX_8888, bytes, 1, 0));
        scheduler.triggerVsync();

        int[] pixels = presenter.presentations.get(0).pixels;
        assertEquals(0xFFFFFF00, pixels[0]);
    }

    @Test
    public void handlesStrideGreaterThanWidthTimesFour() {
        TestPresenter presenter = new TestPresenter();
        TestVsyncScheduler scheduler = new TestVsyncScheduler();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, scheduler);
        renderer.setViewportSize(100, 100);

        // 1x2 image, but stride is 8 bytes (4 bytes padding per line)
        byte[] bytes = new byte[]{
                (byte) 255, 0, 0, (byte) 255, 99, 99, 99, 99, // row 0 + padding
                0, 0, (byte) 255, (byte) 255, 88, 88, 88, 88  // row 1 + padding
        };

        renderer.onFrameAvailable(new DisplayChannel.FrameData(
                1, 2, 8, DisplayChannel.FrameData.FORMAT_RGBA_8888, bytes, 1, 0));
        scheduler.triggerVsync();

        int[] pixels = presenter.presentations.get(0).pixels;
        assertEquals(0xFFFF0000, pixels[0]);
        assertEquals(0xFF0000FF, pixels[1]);
    }

    @Test
    public void memoryBoundedOver1000Frames() {
        TestPresenter presenter = new TestPresenter();
        TestVsyncScheduler scheduler = new TestVsyncScheduler();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, scheduler);
        renderer.setViewportSize(1920, 1080);

        byte[] frameBytes = new byte[64 * 64 * 4];
        var callbacks = new java.util.IdentityHashMap<Runnable, Boolean>();
        var mappings = new java.util.IdentityHashMap<ViewportAspectCalculator.ViewportMapping, Boolean>();

        // Push and render 1000 frames
        for (int i = 0; i < 1000; i++) {
            renderer.onFrameAvailable(new DisplayChannel.FrameData(
                    64, 64, 64 * 4, DisplayChannel.FrameData.FORMAT_RGBA_8888, frameBytes, i, i * 16_666_666L));
            callbacks.put(scheduler.registeredCallback, true);
            scheduler.triggerVsync();
            mappings.put(renderer.presentedViewport(1920, 1080), true);
        }

        System.out.printf("stable geometry: rendered=%d vsync=%d callbacks=%d mappings=%d%n",
                renderer.getRenderedFrameCount(), scheduler.requestCount, callbacks.size(), mappings.size());
        assertEquals(1000, renderer.getRenderedFrameCount());
        assertEquals(0, renderer.getDroppedFrameCount());
        assertEquals(1000, presenter.presentations.size());
        assertEquals(1000, scheduler.requestCount);
        assertEquals(1, mappings.size());
        assertEquals(1, callbacks.size());
        assertFalse(mappings.containsKey(null));
        assertFalse(callbacks.containsKey(null));
    }

    @Test
    public void slowSwapDoesNotRequestEmptyVsyncTicksAndStillDeliversTheLastFrame() {
        java.util.ArrayDeque<Runnable> uploads = new java.util.ArrayDeque<>();
        TestPresenter presenter = new TestPresenter() {
            @Override public boolean submitPresentation(Runnable task) { return uploads.offer(task); }
        };
        TestVsyncScheduler scheduler = new TestVsyncScheduler();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, scheduler);
        List<Long> presented = new ArrayList<>();
        renderer.setPresentationObserver(frame -> presented.add(frame.frameId()));
        for (int id = 1; id <= 12; id++) {
            renderer.onFrameAvailable(createFrame(2, 2, 1, new byte[16], id));
            scheduler.triggerVsync(); // EGL stays busy for this entire burst.
        }
        assertEquals(1, uploads.size());
        uploads.removeFirst().run();
        scheduler.triggerVsync();
        uploads.removeFirst().run();
        System.out.printf("busy replay: vsync=%d presented=%s dropped=%d%n",
                scheduler.requestCount, presented, renderer.getDroppedFrameCount());
        assertEquals(List.of(1L, 12L), presented);
        assertEquals(10, renderer.getDroppedFrameCount());
        assertEquals(2, scheduler.requestCount);
        assertFalse(renderer.hasNewFrame());
        assertTrue(uploads.isEmpty());
        renderer.release();
    }

    @Test
    public void cancelledUploadRearmsTheMailboxForTheReplacementStream() {
        java.util.ArrayDeque<Runnable> uploads = new java.util.ArrayDeque<>();
        TestPresenter presenter = new TestPresenter() {
            @Override public boolean submitPresentation(Runnable task) { return uploads.offer(task); }
        };
        TestVsyncScheduler scheduler = new TestVsyncScheduler();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, scheduler);
        var pins = new java.util.concurrent.atomic.AtomicInteger();
        renderer.onFrameAvailable(DisplayChannel.FrameData.fromOwned(
                2, 2, 8, DisplayChannel.FrameData.FORMAT_RGBA_8888, new byte[16], 1, 1,
                0, 0, 2, 2, pins));
        scheduler.triggerVsync();
        var retired = (NativeGlesSurfacePresenter.CancellablePresentationTask) uploads.removeFirst();
        renderer.reset();
        renderer.onFrameAvailable(DisplayChannel.FrameData.fromOwned(
                2, 2, 8, DisplayChannel.FrameData.FORMAT_RGBA_8888, new byte[16], 2, 2,
                1, 1, 1, 1, pins));
        assertEquals(2, pins.get());
        assertEquals(null, scheduler.registeredCallback);
        retired.onCancelled();
        retired.onCancelled();
        assertEquals(1, pins.get());
        assertEquals(2, scheduler.requestCount);
        scheduler.triggerVsync();
        uploads.removeFirst().run();
        assertEquals(2L, renderer.getFrontBuffer().frameId());
        assertEquals(1, renderer.getRenderedFrameCount());
        assertEquals(0, pins.get());
        renderer.release();
    }

    @Test
    public void pausedAndReleasedRenderersRejectLateFramesAndPresentationCallbacks() {
        TestPresenter presenter = new TestPresenter();
        TestVsyncScheduler scheduler = new TestVsyncScheduler();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, scheduler);
        int[] confirmations = {0};
        renderer.setPresentationObserver(frame -> confirmations[0]++);
        DisplayChannel.FrameData frame = createFrame(2, 2, 1, new byte[16], 1);
        renderer.onFrameAvailable(frame);
        Runnable staleVsync = scheduler.registeredCallback;
        renderer.setActive(false);
        renderer.onFrameAvailable(frame);
        staleVsync.run();
        assertFalse(renderer.hasNewFrame());
        assertEquals(0, presenter.presentations.size());
        assertEquals(0, confirmations[0]);
        renderer.setActive(true);
        renderer.onFrameAvailable(frame);
        scheduler.triggerVsync();
        assertEquals(1, presenter.presentations.size());
        assertEquals(1, confirmations[0]);
        renderer.release();
        renderer.setActive(true);
        renderer.onFrameAvailable(frame);
        renderer.tickVsync();
        assertFalse(renderer.hasNewFrame());
        assertEquals(1, presenter.presentations.size());
        assertEquals(1, confirmations[0]);
        renderer.release();
        assertEquals(1, presenter.releaseCount);
    }

    @Test
    public void aspectRatioPreservedInPresentedViewportMapping() {
        TestPresenter presenter = new TestPresenter();
        TestVsyncScheduler scheduler = new TestVsyncScheduler();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, scheduler);

        // Viewport is 2400x1080 (20:9)
        renderer.setViewportSize(2400, 1080);

        // Content is 1920x1080 (16:9)
        byte[] bytes = new byte[1920 * 1080 * 4];
        renderer.onFrameAvailable(new DisplayChannel.FrameData(
                1920, 1080, 1920 * 4, DisplayChannel.FrameData.FORMAT_RGBA_8888, bytes, 1, 0));
        scheduler.triggerVsync();

        assertEquals(1, presenter.presentations.size());
        ViewportAspectCalculator.ViewportMapping mapping = presenter.presentations.get(0).mapping;
        assertNotNull(mapping);
        assertEquals(240, mapping.destX());
        assertEquals(0, mapping.destY());
        assertEquals(1920, mapping.destWidth());
        assertEquals(1080, mapping.destHeight());
        assertTrue(mapping.isPillarbox());
    }

    @Test
    public void propagatesDirtyRectsUnionsDroppedFramesPinsDuringReadAndPromotesOnResizeOrFailure() {
        final List<int[]> dirtyRects = new ArrayList<>();
        final java.util.concurrent.atomic.AtomicInteger observedPinDuringPresent =
                new java.util.concurrent.atomic.AtomicInteger(-1);
        final java.util.concurrent.atomic.AtomicInteger slotPin =
                new java.util.concurrent.atomic.AtomicInteger(0);
        final boolean[] succeed = {true};

        DoubleBufferedRenderer.SurfacePresenter dirtyPresenter = new DoubleBufferedRenderer.SurfacePresenter() {
            @Override public boolean isReady() { return true; }
            @Override public boolean lastPresentationSucceeded() { return succeed[0]; }
            @Override public void present(int[] pixels, int width, int height, ViewportAspectCalculator.ViewportMapping mapping) {}
            @Override public void presentRgba(
                    java.nio.ByteBuffer rgbaPixels, int width, int height, int strideBytes,
                    int dirtyX, int dirtyY, int dirtyWidth, int dirtyHeight,
                    ViewportAspectCalculator.ViewportMapping mapping) {
                observedPinDuringPresent.set(slotPin.get());
                dirtyRects.add(new int[] {dirtyX, dirtyY, dirtyWidth, dirtyHeight});
            }
            @Override public void clear(int color) {}
            @Override public void release() {}
        };

        TestVsyncScheduler scheduler = new TestVsyncScheduler();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(dirtyPresenter, scheduler);
        renderer.setViewportSize(200, 200);

        byte[] buf100 = new byte[100 * 100 * 4];
        // Frame 1: even if marked partial, first presentation promotes to full frame and pins slot during read
        renderer.onFrameAvailable(DisplayChannel.FrameData.fromOwned(
                100, 100, 400, DisplayChannel.FrameData.FORMAT_RGBA_8888, buf100, 1, 1,
                10, 10, 20, 20, slotPin));
        scheduler.triggerVsync();
        assertEquals(1, observedPinDuringPresent.get());
        assertEquals(0, slotPin.get());
        assertEquals(1, dirtyRects.size());
        org.junit.Assert.assertArrayEquals(new int[] {0, 0, 100, 100}, dirtyRects.get(0));

        // Frame 2: single partial update propagates exact dirty rect
        renderer.onFrameAvailable(DisplayChannel.FrameData.fromOwned(
                100, 100, 400, DisplayChannel.FrameData.FORMAT_RGBA_8888, buf100, 2, 2,
                12, 16, 24, 28, slotPin));
        scheduler.triggerVsync();
        org.junit.Assert.assertArrayEquals(new int[] {12, 16, 24, 28}, dirtyRects.get(1));

        // Frames 3 + 4 before VSYNC: dropped intermediate frame's dirty rect must union with latest
        renderer.onFrameAvailable(DisplayChannel.FrameData.fromOwned(
                100, 100, 400, DisplayChannel.FrameData.FORMAT_RGBA_8888, buf100, 3, 3,
                5, 10, 15, 20, slotPin));
        renderer.onFrameAvailable(DisplayChannel.FrameData.fromOwned(
                100, 100, 400, DisplayChannel.FrameData.FORMAT_RGBA_8888, buf100, 4, 4,
                60, 70, 20, 15, slotPin));
        scheduler.triggerVsync();
        // Union: minX=5, minY=10, maxX=80 (w=75), maxY=85 (h=75)
        org.junit.Assert.assertArrayEquals(new int[] {5, 10, 75, 75}, dirtyRects.get(2));
        assertEquals(1, renderer.getDroppedFrameCount());

        // Frame 5 fails presentation -> Frame 6 (partial) must promote to full frame!
        succeed[0] = false;
        renderer.onFrameAvailable(DisplayChannel.FrameData.fromOwned(
                100, 100, 400, DisplayChannel.FrameData.FORMAT_RGBA_8888, buf100, 5, 5,
                1, 1, 10, 10, slotPin));
        scheduler.triggerVsync();
        org.junit.Assert.assertArrayEquals(new int[] {1, 1, 10, 10}, dirtyRects.get(3));

        succeed[0] = true;
        renderer.onFrameAvailable(DisplayChannel.FrameData.fromOwned(
                100, 100, 400, DisplayChannel.FrameData.FORMAT_RGBA_8888, buf100, 6, 6,
                2, 2, 10, 10, slotPin));
        scheduler.triggerVsync();
        org.junit.Assert.assertArrayEquals(new int[] {0, 0, 100, 100}, dirtyRects.get(4));

        // Frame 7: dimension change (100x100 -> 80x60) must promote partial rect to full frame
        byte[] buf80 = new byte[80 * 60 * 4];
        renderer.onFrameAvailable(DisplayChannel.FrameData.fromOwned(
                80, 60, 320, DisplayChannel.FrameData.FORMAT_RGBA_8888, buf80, 7, 7,
                4, 4, 16, 16, slotPin));
        scheduler.triggerVsync();
        org.junit.Assert.assertArrayEquals(new int[] {0, 0, 80, 60}, dirtyRects.get(5));
        assertEquals(0, slotPin.get());
    }

    @Test
    public void formatRenderBenchLineAndLastPresentTimeMsDelegateHonestly() {
        assertEquals(
                "fps=28 rendered=120 dropped=3 viewport=1920x1080",
                DoubleBufferedRenderer.formatRenderBenchLine(28, 120, 3, 1920, 1080));

        TestPresenter nonGles = new TestPresenter();
        DoubleBufferedRenderer nonGlesRenderer = new DoubleBufferedRenderer(nonGles, Runnable::run);
        assertTrue(Float.isNaN(nonGlesRenderer.getLastPresentTimeMs()));

        NativeGlesSurfacePresenter glesPresenter = new NativeGlesSurfacePresenter(
                new NativeGlesSurfacePresenter.NativeAdapter() {
                    @Override public boolean available() { return true; }
                    @Override public boolean isSurfaceValid(android.view.Surface surface) { return true; }
                    @Override public long create() { return 42L; }
                    @Override public void release(long handle) {}
                    @Override public boolean surfaceCreated(long handle, android.view.Surface surface) { return true; }
                    @Override public void surfaceChanged(long handle, int width, int height) {}
                    @Override public void surfaceDestroyed(long handle) {}
                    @Override public boolean present(long handle, int[] pixels, int width, int height,
                            ViewportAspectCalculator.ViewportMapping mapping) { return true; }
                    @Override public boolean presentRgba(long handle, java.nio.ByteBuffer directRgba,
                            int offsetBytes, int width, int height, int strideBytes,
                            ViewportAspectCalculator.ViewportMapping mapping) { return true; }
                    @Override public void clear(long handle, int color) {}
                    @Override public float lastPresentTimeMs(long handle) { return 4.25f; }
                },
                NativeGlesSurfacePresenter.RenderExecutor.DIRECT);
        DoubleBufferedRenderer glesRenderer = new DoubleBufferedRenderer(glesPresenter, Runnable::run);
        assertEquals(0.0f, glesRenderer.getLastPresentTimeMs(), 0.001f);
        glesRenderer.release();
    }

    @Test
    public void presentationRejectedOrCancelledOnShutdownReleasesFrameReadPin() {
        java.util.concurrent.atomic.AtomicInteger acquires = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger releases = new java.util.concurrent.atomic.AtomicInteger();
        DisplayChannel.FrameData.ReadAccess readAccess = new DisplayChannel.FrameData.ReadAccess() {
            @Override public boolean tryAcquire() { acquires.incrementAndGet(); return true; }
            @Override public void release() { releases.incrementAndGet(); }
        };
        java.nio.ByteBuffer direct = java.nio.ByteBuffer.allocateDirect(16);
        DisplayChannel.FrameData frame = DisplayChannel.FrameData.fromMappedReadOnly(
                2, 2, 8, DisplayChannel.FrameData.FORMAT_RGBA_8888,
                direct, 1L, 100L, 0, 0, 2, 2, readAccess, 0L, 0, 0L);

        java.util.List<Runnable> queued = new java.util.ArrayList<>();
        NativeGlesSurfacePresenter.RenderExecutor queueingExecutor = new NativeGlesSurfacePresenter.RenderExecutor() {
            boolean down = false;
            @Override public boolean post(Runnable task) {
                if (down) return false;
                queued.add(task);
                return true;
            }
            @Override public void runSync(Runnable task) { task.run(); }
            @Override public boolean isOnRenderThread() { return true; }
            @Override public void shutdown() {
                down = true;
                for (Runnable r : queued) {
                    if (r instanceof NativeGlesSurfacePresenter.CancellablePresentationTask c) {
                        c.onCancelled();
                    }
                }
                queued.clear();
            }
        };
        NativeGlesSurfacePresenter presenter = new NativeGlesSurfacePresenter(
                new NativeGlesSurfacePresenter.NativeAdapter() {
                    @Override public boolean available() { return true; }
                    @Override public boolean isSurfaceValid(android.view.Surface surface) { return true; }
                    @Override public long create() { return 7L; }
                    @Override public void release(long handle) {}
                    @Override public boolean surfaceCreated(long handle, android.view.Surface surface) { return true; }
                    @Override public void surfaceChanged(long handle, int width, int height) {}
                    @Override public void surfaceDestroyed(long handle) {}
                    @Override public boolean present(long handle, int[] pixels, int width, int height,
                            ViewportAspectCalculator.ViewportMapping mapping) { return true; }
                    @Override public void clear(long handle, int color) {}
                    @Override public float lastPresentTimeMs(long handle) { return 1.0f; }
                },
                queueingExecutor);

        DoubleBufferedRenderer r = new DoubleBufferedRenderer(presenter, Runnable::run);
        r.setActive(true);
        r.onFrameAvailable(frame);
        assertEquals("Frame read pin must be acquired when queued", 1, acquires.get());
        assertEquals("Task is still queued before shutdown", 0, releases.get());

        // Shutdown cancels queued task and must release the read pin cleanly without running GL.
        presenter.release();
        assertEquals("Drained presentation task must release SHM read pin", 1, releases.get());

        // Late frame after shutdown: submitPresentation returns false, immediately releasing read pin.
        r.onFrameAvailable(frame);
        assertEquals(2, acquires.get());
        assertEquals(2, releases.get());
        r.release();
    }

    @Test
    public void presentedViewportTracksGenerationAndClearsOnReset() {
        TestPresenter presenter = new TestPresenter();
        TestVsyncScheduler scheduler = new TestVsyncScheduler();
        DoubleBufferedRenderer renderer = new DoubleBufferedRenderer(presenter, scheduler);
        renderer.setViewportSize(800, 600);
        assertEquals(null, renderer.presentedViewport(800, 600));

        byte[] pixels = new byte[4 * 4];
        renderer.onFrameAvailable(createFrame(2, 2, DisplayChannel.FrameData.FORMAT_RGBA_8888, pixels, 1));
        scheduler.triggerVsync();

        ViewportAspectCalculator.ViewportMapping mapping = renderer.presentedViewport(800, 600);
        assertNotNull(mapping);
        assertEquals(800, mapping.viewportWidth());
        assertEquals(600, mapping.viewportHeight());
        assertEquals(null, renderer.presentedViewport(640, 480));

        renderer.setViewportSize(640, 480);
        renderer.onFrameAvailable(createFrame(2, 2, 1, pixels, 2));
        scheduler.triggerVsync();
        assertEquals(null, renderer.presentedViewport(800, 600));
        assertEquals(640, renderer.presentedViewport(640, 480).viewportWidth());
        renderer.onFrameAvailable(createFrame(1, 4, 1, pixels, 3));
        scheduler.triggerVsync();
        var portrait = renderer.presentedViewport(640, 480);
        assertEquals(1, portrait.contentWidth());
        assertEquals(4, portrait.contentHeight());
        assertTrue(portrait.isPillarbox());

        renderer.reset();
        assertEquals(null, renderer.presentedViewport(640, 480));
        renderer.onFrameAvailable(createFrame(1, 4, 1, pixels, 4));
        scheduler.triggerVsync();
        org.junit.Assert.assertNotSame(portrait, renderer.presentedViewport(640, 480));
        renderer.release();
    }
}
