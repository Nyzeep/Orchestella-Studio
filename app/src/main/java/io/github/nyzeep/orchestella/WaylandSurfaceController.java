package io.github.nyzeep.orchestella;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Build;
import android.view.Choreographer;
import android.view.SurfaceHolder;
import io.github.nyzeep.orchestella.runtime.contract.DisplayControl;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Controller and presentation coordinator decoupling Android view lifecycle, SurfaceHolder state,
 * and display mode renegotiation from the underlying Wayland graphics channel and hardware renderer.
 *
 * <p>Conforms to ADR-0017 and Ticket 39. The class name is retained for historical product
 * naming (View layer); the data channel abstraction is {@link DisplayChannel} (see ADR-0017).
 */
public final class WaylandSurfaceController {

    public enum SurfaceState {
        UNINITIALIZED,
        CREATED,
        CHANGED,
        DESTROYED
    }

    public enum LifecycleState {
        UNINITIALIZED,
        RESUMED,
        PAUSED,
        STOPPED,
        DESTROYED
    }

    /** Optional coordinator-owned live resize handler invoked after debounce settles. */
    @FunctionalInterface
    public interface ResizeHandler {
        boolean onResize(int width, int height, double scale);
    }

    /**
     * Snapshot container for head-up display (HUD) badge metrics.
     */
    public static final class HudBadgeInfo {
        private final int fps;
        private final DisplayChannel.ConnectionState connectionState;
        private final int viewportWidth;
        private final int viewportHeight;
        private final int contentWidth;
        private final int contentHeight;
        private final long renderedFrames;
        private final long droppedFrames;
        private final double scale;

        public HudBadgeInfo(
                int fps,
                DisplayChannel.ConnectionState connectionState,
                int viewportWidth,
                int viewportHeight,
                int contentWidth,
                int contentHeight,
                long renderedFrames,
                long droppedFrames) {
            this(fps, connectionState, viewportWidth, viewportHeight, contentWidth, contentHeight, renderedFrames, droppedFrames, 1.0);
        }

        public HudBadgeInfo(
                int fps,
                DisplayChannel.ConnectionState connectionState,
                int viewportWidth,
                int viewportHeight,
                int contentWidth,
                int contentHeight,
                long renderedFrames,
                long droppedFrames,
                double scale) {
            this.fps = fps;
            this.connectionState = connectionState;
            this.viewportWidth = viewportWidth;
            this.viewportHeight = viewportHeight;
            this.contentWidth = contentWidth;
            this.contentHeight = contentHeight;
            this.renderedFrames = renderedFrames;
            this.droppedFrames = droppedFrames;
            this.scale = scale > 0.0 ? scale : 1.0;
        }

        public double scale() {
            return scale;
        }

        public int fps() {
            return fps;
        }

        public DisplayChannel.ConnectionState connectionState() {
            return connectionState;
        }

        public int viewportWidth() {
            return viewportWidth;
        }

        public int viewportHeight() {
            return viewportHeight;
        }

        public int contentWidth() {
            return contentWidth;
        }

        public int contentHeight() {
            return contentHeight;
        }

        public long renderedFrames() {
            return renderedFrames;
        }

        public long droppedFrames() {
            return droppedFrames;
        }

        public String toBadgeText() {
            return String.format(
                    Locale.ROOT,
                    "RFB [%s] | %d FPS | %dx%d -> %dx%d | R:%d D:%d",
                    connectionState,
                    fps,
                    contentWidth > 0 ? contentWidth : viewportWidth,
                    contentHeight > 0 ? contentHeight : viewportHeight,
                    viewportWidth,
                    viewportHeight,
                    renderedFrames,
                    droppedFrames);
        }

        @Override
        public String toString() {
            return toBadgeText();
        }
    }

    /**
     * Default Android Surface presentation pipeline using hardware-accelerated Canvas.
     */
    public static final class HardwareCanvasSurfacePresenter implements DoubleBufferedRenderer.SurfacePresenter {
        private final SurfaceHolder holder;
        private Bitmap bitmap = null;
        private final Paint paint = new Paint();
        private boolean ready = false;

        public HardwareCanvasSurfacePresenter(SurfaceHolder holder) {
            this.holder = holder;
            this.paint.setFilterBitmap(true);
        }

        @Override
        public boolean isReady() {
            return ready && holder != null && holder.getSurface() != null && holder.getSurface().isValid();
        }

        @Override
        public void setReady(boolean ready) {
            this.ready = ready;
        }

        @Override
        public void present(int[] pixels, int width, int height, ViewportAspectCalculator.ViewportMapping mapping) {
            if (holder == null || !holder.getSurface().isValid()) {
                return;
            }
            if (bitmap == null || bitmap.getWidth() != width || bitmap.getHeight() != height) {
                if (bitmap != null) {
                    bitmap.recycle();
                }
                bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            }
            bitmap.setPixels(pixels, 0, width, 0, 0, width, height);

            Canvas canvas = null;
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    canvas = holder.lockHardwareCanvas();
                } else {
                    canvas = holder.lockCanvas();
                }
                if (canvas != null) {
                    canvas.drawColor(Color.BLACK);
                    Rect src = new Rect(0, 0, width, height);
                    Rect dst = new Rect(
                            mapping.destX(),
                            mapping.destY(),
                            mapping.destX() + mapping.destWidth(),
                            mapping.destY() + mapping.destHeight());
                    canvas.drawBitmap(bitmap, src, dst, paint);
                }
            } catch (Exception ignored) {
                // A failed frame is dropped self-healing: the next frame repaints, and the
                // finally block below still posts whatever canvas was locked.
            } finally {
                if (canvas != null) {
                    try {
                        holder.unlockCanvasAndPost(canvas);
                    } catch (Exception ignored) {
                        // unlockCanvasAndPost failing is a surface teardown race; nothing can
                        // be re-posted at this point.
                    }
                }
            }
        }

        @Override
        public void clear(int color) {
            if (holder == null || !holder.getSurface().isValid()) {
                return;
            }
            Canvas canvas = null;
            try {
                canvas = holder.lockCanvas();
                if (canvas != null) {
                    canvas.drawColor(color);
                }
            } catch (Exception ignored) {
                // Decorative solid-fill clear: a failure just keeps the previous frame content.
            } finally {
                if (canvas != null) {
                    try {
                        holder.unlockCanvasAndPost(canvas);
                    } catch (Exception ignored) {
                        // unlockCanvasAndPost failing is a surface teardown race; nothing can
                        // be re-posted at this point.
                    }
                }
            }
        }

        @Override
        public void release() {
            ready = false;
            if (bitmap != null) {
                bitmap.recycle();
                bitmap = null;
            }
        }
    }

    /**
     * Default Android VSYNC scheduler delegating to Choreographer frame callbacks.
     */
    public static final class ChoreographerVsyncScheduler implements DoubleBufferedRenderer.VsyncScheduler {
        private final Consumer<Choreographer.FrameCallback> post;
        private final Consumer<Choreographer.FrameCallback> remove;
        private volatile Tick tick = new Tick();

        // Constructed with the SurfaceView on its UI looper. Choreographer accepts
        // posts from the SHM reader and EGL worker directly, without a Handler hop.
        public ChoreographerVsyncScheduler() {
            Choreographer ui = Choreographer.getInstance();
            post = ui::postFrameCallback;
            remove = ui::removeFrameCallback;
        }

        ChoreographerVsyncScheduler(Consumer<Choreographer.FrameCallback> post,
                Consumer<Choreographer.FrameCallback> remove) {
            this.post = post;
            this.remove = remove;
        }

        private final class Tick implements Choreographer.FrameCallback {
            final AtomicReference<Runnable> pending = new AtomicReference<>();

            @Override public void doFrame(long frameTimeNanos) {
                Runnable callback = pending.getAndSet(null);
                if (tick == this && callback != null) callback.run();
            }
        }

        @Override public void requestVsync(Runnable callback) {
            Tick current = tick;
            if (current.pending.compareAndSet(null, callback)) post.accept(current);
        }

        @Override public void cancel() {
            // A callback already dequeued by the UI looper may still run after removal.
            Tick retired = tick;
            tick = new Tick();
            if (retired.pending.getAndSet(null) != null) remove.accept(retired);
        }
    }

    private static final class ActiveBinding {
        final DisplayChannel channel;

        ActiveBinding(DisplayChannel channel) {
            this.channel = channel;
        }
    }

    private final DoubleBufferedRenderer renderer;
    private final DisplayResizeDebounce resizeDebounce;

    private SurfaceState surfaceState = SurfaceState.UNINITIALIZED;
    private LifecycleState lifecycleState = LifecycleState.RESUMED;

    private DisplayControl displayControl = null;
    private volatile ResizeHandler resizeHandler = null;
    private DisplayChannel waylandChannel = null;
    private DisplayChannel.StateListener channelStateListener;
    private DisplayChannel.FrameListener channelFrameListener;
    private volatile ActiveBinding activeBinding;
    private volatile DisplayChannel.ConnectionState connectionState = DisplayChannel.ConnectionState.DISCONNECTED;
    private boolean isBound = false;
    private volatile double targetScale = 1.0;

    public WaylandSurfaceController(
            DoubleBufferedRenderer renderer,
            DisplayResizeDebounce.TaskScheduler scheduler) {
        this.renderer = Objects.requireNonNull(renderer, "renderer");
        this.resizeDebounce = new DisplayResizeDebounce(
                this::dispatchResize,
                DisplayResizeDebounce.DEFAULT_DEBOUNCE_MS,
                scheduler != null ? scheduler : (delay, task) -> () -> {}
        );
    }

    public WaylandSurfaceController(
            DoubleBufferedRenderer renderer,
            DisplayResizeDebounce resizeDebounce) {
        this.renderer = Objects.requireNonNull(renderer, "renderer");
        this.resizeDebounce = Objects.requireNonNull(resizeDebounce, "resizeDebounce");
    }

    public WaylandSurfaceController(SurfaceHolder holder) {
        this.renderer = new DoubleBufferedRenderer(
                new NativeGlesSurfacePresenter(holder),
                new ChoreographerVsyncScheduler()
        );
        this.resizeDebounce = new DisplayResizeDebounce(this::dispatchResize);
    }

    private boolean dispatchResize(int width, int height) {
        ResizeHandler handler = this.resizeHandler;
        if (handler != null) {
            return handler.onResize(width, height, targetScale);
        }
        DisplayControl control = this.displayControl;
        if (control != null) {
            return control.setMode(width, height, targetScale);
        }
        return false;
    }

    public synchronized void setResizeHandler(ResizeHandler resizeHandler) {
        this.resizeHandler = resizeHandler;
    }

    public synchronized ResizeHandler getResizeHandler() {
        return resizeHandler;
    }

    public synchronized void setTargetScale(double scale) {
        this.targetScale = scale;
        if (displayControl != null) {
            displayControl.updateScale(scale);
        }
    }

    public double getTargetScale() {
        return targetScale;
    }

    /**
     * Binds the Wayland channel and display control contract to this presentation controller.
     */
    public synchronized void bind(DisplayControl displayControl, DisplayChannel waylandChannel) {
        if (isBound) {
            unbind();
        }

        this.displayControl = displayControl;
        this.waylandChannel = waylandChannel;

        if (displayControl != null && targetScale != 1.0) {
            displayControl.updateScale(targetScale);
        }

        ActiveBinding binding = new ActiveBinding(waylandChannel);
        this.activeBinding = binding;
        renderer.reset();
        if (waylandChannel != null) {
            channelFrameListener = frame -> {
                if (this.activeBinding == binding) {
                    renderer.onFrameAvailable(frame);
                }
            };
            channelStateListener = (state, message) -> {
                if (this.activeBinding == binding) {
                    this.connectionState = state;
                }
            };
            waylandChannel.registerFrameListener(channelFrameListener);
            waylandChannel.addStateListener(channelStateListener);
            this.connectionState = waylandChannel.state();
        }

        this.isBound = true;
    }

    /**
     * Unbinds the channel and display control, unregistering all frame and state observers.
     */
    public synchronized void unbind() {
        this.activeBinding = null;
        if (waylandChannel != null) {
            waylandChannel.unregisterFrameListener(channelFrameListener);
            waylandChannel.removeStateListener(channelStateListener);
            this.connectionState = DisplayChannel.ConnectionState.DISCONNECTED;
        }
        channelFrameListener = null;
        channelStateListener = null;
        renderer.reset();
        resizeDebounce.reset();

        this.displayControl = null;
        this.waylandChannel = null;
        this.isBound = false;
    }

    public synchronized boolean isBound() {
        return isBound;
    }

    public synchronized void onSurfaceCreated(SurfaceHolder holder) {
        this.surfaceState = SurfaceState.CREATED;
        if (renderer.getPresenter() instanceof SurfaceHolder.Callback) {
            ((SurfaceHolder.Callback) renderer.getPresenter()).surfaceCreated(holder);
        }
        renderer.getPresenter().setReady(true);
        renderer.setActive(lifecycleState == LifecycleState.RESUMED);
        replayGuestFrame();
        restoreViewport();
    }

    public synchronized void onSurfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        this.surfaceState = SurfaceState.CHANGED;
        if (renderer.getPresenter() instanceof SurfaceHolder.Callback) {
            ((SurfaceHolder.Callback) renderer.getPresenter()).surfaceChanged(holder, format, width, height);
        }
        renderer.setViewportSize(width, height);
        if (isRenderingActive()) resizeDebounce.requestResize(width, height);
    }

    public synchronized void onSurfaceDestroyed(SurfaceHolder holder) {
        this.surfaceState = SurfaceState.DESTROYED;
        if (renderer.getPresenter() instanceof SurfaceHolder.Callback) {
            ((SurfaceHolder.Callback) renderer.getPresenter()).surfaceDestroyed(holder);
        }
        renderer.getPresenter().setReady(false);
        resizeDebounce.reset();
        renderer.setActive(false);
    }

    /** Re-requests resize for the active viewport when safe insets settle without surfaceChanged. */
    public synchronized void reconcileViewport(int width, int height) {
        if (width <= 0 || height <= 0 || lifecycleState == LifecycleState.DESTROYED) return;
        renderer.setViewportSize(width, height);
        if (isRenderingActive()) resizeDebounce.requestResize(width, height);
    }

    private void restoreViewport() {
        if (isRenderingActive()) {
            resizeDebounce.requestResize(renderer.getViewportWidth(), renderer.getViewportHeight());
        }
    }

    private void replayGuestFrame() {
        if (isRenderingActive() && waylandChannel != null && renderer.getPresenter().isReady()) {
            waylandChannel.unregisterFrameListener(channelFrameListener);
            waylandChannel.registerFrameListener(channelFrameListener);
        }
    }

    public synchronized void onResume() {
        if (lifecycleState == LifecycleState.DESTROYED) return;
        this.lifecycleState = LifecycleState.RESUMED;
        renderer.setActive(isRenderingActive());
        replayGuestFrame();
        restoreViewport();
    }

    public synchronized void onPause() {
        this.lifecycleState = LifecycleState.PAUSED;
        // An accepted command from the old lifecycle is not evidence of the mode after wake.
        resizeDebounce.reset();
        renderer.setActive(false);
    }

    public synchronized void onStop() {
        this.lifecycleState = LifecycleState.STOPPED;
        resizeDebounce.reset();
        renderer.setActive(false);
    }

    public synchronized void onDestroy() {
        this.lifecycleState = LifecycleState.DESTROYED;
        this.resizeHandler = null;
        unbind();
        resizeDebounce.close();
        renderer.release();
    }

    public synchronized boolean isRenderingActive() {
        return lifecycleState == LifecycleState.RESUMED
                && (surfaceState == SurfaceState.CREATED || surfaceState == SurfaceState.CHANGED);
    }

    public synchronized SurfaceState getSurfaceState() {
        return surfaceState;
    }

    public synchronized LifecycleState getLifecycleState() {
        return lifecycleState;
    }

    public synchronized DoubleBufferedRenderer getRenderer() {
        return renderer;
    }

    public synchronized DisplayResizeDebounce getResizeDebounce() {
        return resizeDebounce;
    }

    public synchronized DisplayControl getDisplayControl() {
        return displayControl;
    }

    public synchronized DisplayChannel getDisplayChannel() {
        return waylandChannel;
    }

    public HudBadgeInfo getHudBadgeInfo() {
        DisplayChannel.FrameData front = renderer.getFrontBuffer();
        int contentWidth = front != null ? front.width() : 0;
        int contentHeight = front != null ? front.height() : 0;

        return new HudBadgeInfo(
                renderer.getFps(),
                connectionState,
                renderer.getViewportWidth(),
                renderer.getViewportHeight(),
                contentWidth,
                contentHeight,
                renderer.getRenderedFrameCount(),
                renderer.getDroppedFrameCount(),
                targetScale
        );
    }
}
