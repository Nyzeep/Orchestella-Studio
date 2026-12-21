package io.github.nyzeep.orchestella;

import android.content.Context;
import android.text.InputType;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewConfiguration;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import io.github.nyzeep.orchestella.peripherals.PointerCaptureHandler;
import io.github.nyzeep.orchestella.runtime.contract.DisplayControl;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;

/**
 * Custom SurfaceView widget presenting high-performance Wayland compositor graphics.
 *
 * <p>Conforms to ADR-0017 and Ticket 39:
 * <ul>
 *   <li>Inherits from {@link SurfaceView} and implements {@link SurfaceHolder.Callback};</li>
 *   <li>Integrates double-buffered hardware presentation via {@link WaylandSurfaceController};</li>
 *   <li>Delegates dynamic resolution renegotiation to {@link DisplayControl};</li>
 *   <li>Integrates with Activity foreground/background lifecycle.</li>
 * </ul>
 *
 * <p>The class name is retained for historical product naming (View layer); the data channel
 * it consumes is {@link DisplayChannel} (see ADR-0017).
 */
public class WaylandSurfaceView extends SurfaceView implements SurfaceHolder.Callback {

    public static final float MIN_VIEWPORT_ZOOM = 1.0f;
    public static final float MAX_VIEWPORT_ZOOM = 4.0f;

    private WaylandSurfaceController controller;
    private TouchGestureMapper touchGestureMapper;
    private ImeBridgeInputConnection imeBridge;
    private PointerCaptureHandler pointerCaptureHandler;
    private ModifierKeyStateMachine modifierStateMachine;
    private Runnable onModifierConsumed;
    private float viewportZoom = MIN_VIEWPORT_ZOOM;
    private float pinchBaseZoom = MIN_VIEWPORT_ZOOM;
    private boolean pinchGestureActive;
    private volatile DisplayChannel boundChannel;
    private DisplayChannel.FrameListener sizeObserver;
    private final java.util.concurrent.atomic.AtomicBoolean mappingPending = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile int pendingWidth, pendingHeight;
    private ViewportAspectCalculator.ViewportMapping inputViewport;
    private int activePointerId = -1;
    private float lastTouchX;
    private float lastTouchY;

    private void updateFrameSize(int frameWidth, int frameHeight, DisplayChannel expected) {
        if (boundChannel != expected || pendingWidth == frameWidth && pendingHeight == frameHeight) return;
        pendingWidth = frameWidth;
        pendingHeight = frameHeight;
        if (!mappingPending.compareAndSet(false, true)) return;
        try {
            post(() -> {
                mappingPending.set(false);
                if (boundChannel == null || touchGestureMapper == null) return;
                // Keep active touch gestures locked to the presented viewport until lifted/cancelled.
                if (inputViewport != null && activePointerId >= 0) return;
                int frameWidthNow = pendingWidth, frameHeightNow = pendingHeight;
                int width = controller.getRenderer().getViewportWidth();
                int height = controller.getRenderer().getViewportHeight();
                if (frameWidthNow > 0 && frameHeightNow > 0 && width > 0 && height > 0) {
                    touchGestureMapper.setViewportMapping(
                            ViewportAspectCalculator.calculate(frameWidthNow, frameHeightNow, width, height));
                }
            });
        } catch (RuntimeException ignored) {
            mappingPending.set(false);
        }
    }

    public WaylandSurfaceView(Context context) {
        super(context);
        init(null);
    }

    public WaylandSurfaceView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init(null);
    }

    public WaylandSurfaceView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(null);
    }

    /** Constructor allowing injection of a testable or custom controller seam. */
    public WaylandSurfaceView(Context context, WaylandSurfaceController controller) {
        super(context);
        init(controller);
    }

    private void init(WaylandSurfaceController customController) {
        try {
            setFocusable(true);
            setFocusableInTouchMode(true);
        } catch (Exception ignored) {
            // These view flags are nice-to-have for the pointer path; init must continue so
            // the surface itself stays usable even if a ROM rejects the call.
        }

        SurfaceHolder holder = null;
        try {
            holder = getHolder();
        } catch (Exception ignored) {
            // A null holder only disables the drawing path; the view still initializes and
            // the callback registration below is guarded on holder != null.
        }

        if (customController != null) {
            this.controller = customController;
        } else {
            this.controller = new WaylandSurfaceController(holder);
        }

        if (holder != null) {
            holder.addCallback(this);
        }
    }

    public WaylandSurfaceController getController() {
        return controller;
    }

    public TouchGestureMapper getTouchGestureMapper() {
        return touchGestureMapper;
    }

    public void setTouchGestureMapper(TouchGestureMapper touchGestureMapper) {
        this.touchGestureMapper = touchGestureMapper;
    }

    public ImeBridgeInputConnection getImeBridgeInputConnection() {
        return imeBridge;
    }

    public void setImeBridgeInputConnection(ImeBridgeInputConnection imeBridge) {
        this.imeBridge = imeBridge;
    }

    public PointerCaptureHandler getPointerCaptureHandler() {
        return pointerCaptureHandler;
    }

    public void setPointerCaptureHandler(PointerCaptureHandler pointerCaptureHandler) {
        this.pointerCaptureHandler = pointerCaptureHandler;
    }

    /**
     * Binds the virtual modifier state machine so soft-keyboard {@code commitText} and
     * {@code sendKeyEvent} inherit Ctrl/Alt/Super/Shift latches across rebinds.
     */
    public void setModifierKeyStateMachine(
            ModifierKeyStateMachine modifierStateMachine,
            Runnable onModifierConsumed) {
        this.modifierStateMachine = modifierStateMachine;
        this.onModifierConsumed = onModifierConsumed;
        if (this.imeBridge != null) {
            this.imeBridge.setModifierStateMachine(modifierStateMachine, onModifierConsumed);
        }
    }

    /** Current local pinch-to-zoom multiplier (1.0x..4.0x). */
    public float getViewportZoom() {
        return viewportZoom;
    }

    /** Resets local viewport pinch zoom back to 1.0x. */
    public void resetViewportZoom() {
        viewportZoom = MIN_VIEWPORT_ZOOM;
        pinchBaseZoom = MIN_VIEWPORT_ZOOM;
        pinchGestureActive = false;
        try {
            setScaleX(MIN_VIEWPORT_ZOOM);
            setScaleY(MIN_VIEWPORT_ZOOM);
            setTranslationX(0f);
            setTranslationY(0f);
        } catch (Exception ignored) {
            // Pure JVM view stubs may ignore transform calls.
        }
    }

    void applyPinchZoom(double scaleFactor, double focusX, double focusY) {
        if (!Double.isFinite(scaleFactor) || scaleFactor <= 0.0) {
            return;
        }
        if (!pinchGestureActive) {
            pinchGestureActive = true;
            pinchBaseZoom = viewportZoom;
        }
        float target = Math.max(MIN_VIEWPORT_ZOOM,
                Math.min(MAX_VIEWPORT_ZOOM, (float) (pinchBaseZoom * scaleFactor)));
        if (target < 1.02f) {
            target = MIN_VIEWPORT_ZOOM;
        }
        viewportZoom = target;
        try {
            int w = getWidth();
            int h = getHeight();
            if (w > 0 && h > 0) {
                setPivotX((float) Math.max(0.0, Math.min(focusX, w)));
                setPivotY((float) Math.max(0.0, Math.min(focusY, h)));
            }
            setScaleX(target);
            setScaleY(target);
            if (target <= MIN_VIEWPORT_ZOOM) {
                setTranslationX(0f);
                setTranslationY(0f);
            }
        } catch (Exception ignored) {
            // Pure JVM view stubs may ignore transform calls.
        }
    }

    private void applyScaledTouchSlop(TouchGestureMapper mapper) {
        if (mapper == null) {
            return;
        }
        try {
            Context ctx = getContext();
            if (ctx != null) {
                int slop = ViewConfiguration.get(ctx).getScaledTouchSlop();
                if (slop > 0) {
                    mapper.setTapSlopPx((float) slop);
                }
            }
        } catch (Exception ignored) {
            // Pure JVM tests retain TouchGestureMapper.DEFAULT_TAP_SLOP_PX (8.0f).
        }
    }

    public void bind(DisplayControl displayControl, DisplayChannel waylandChannel) {
        if (waylandChannel == null) { unbind(); return; }
        if (imeBridge != null) imeBridge.closeConnection();
        if (boundChannel != null) boundChannel.unregisterFrameListener(sizeObserver);
        boundChannel = waylandChannel;
        inputViewport = null;
        activePointerId = -1;
        pendingWidth = 0; pendingHeight = 0;
        sizeObserver = frame -> updateFrameSize(frame.width(), frame.height(), waylandChannel);
        controller.bind(displayControl, waylandChannel);
        if (controller.getRenderer() != null
                && controller.getRenderer().getPresenter() instanceof NativeGlesSurfacePresenter glesPresenter) {
            glesPresenter.setHostCompositorBridge(
                    waylandChannel instanceof UmlDisplaySession umlDisplay
                            ? umlDisplay.hostCompositorBridge()
                            : null);
        }
        if (waylandChannel != null) {
            int cw = (displayControl != null && displayControl.currentMode() != null)
                    ? displayControl.currentMode().width() : 1920;
            int ch = (displayControl != null && displayControl.currentMode() != null)
                    ? displayControl.currentMode().height() : 1080;
            int vw = controller.getRenderer() != null ? controller.getRenderer().getViewportWidth() : 1920;
            int vh = controller.getRenderer() != null ? controller.getRenderer().getViewportHeight() : 1080;
            if (vw <= 0) {
                vw = 1920;
            }
            if (vh <= 0) {
                vh = 1080;
            }
            ViewportAspectCalculator.ViewportMapping mapping =
                    ViewportAspectCalculator.calculate(cw, ch, vw, vh);
            this.touchGestureMapper = new TouchGestureMapper(waylandChannel, mapping);
            applyScaledTouchSlop(this.touchGestureMapper);
            this.touchGestureMapper.setPinchListener(this::applyPinchZoom);
            this.imeBridge = newImeBridge(waylandChannel);
            waylandChannel.registerFrameListener(sizeObserver);
        }
    }

    public void unbind() {
        if (imeBridge != null) imeBridge.closeConnection();
        if (boundChannel != null) boundChannel.unregisterFrameListener(sizeObserver);
        boundChannel = null;
        inputViewport = null;
        activePointerId = -1;
        if (controller != null && controller.getRenderer() != null
                && controller.getRenderer().getPresenter() instanceof NativeGlesSurfacePresenter glesPresenter) {
            glesPresenter.setHostCompositorBridge(null);
        }
        resetViewportZoom();
        controller.unbind();
        this.touchGestureMapper = null;
        this.imeBridge = null;
        this.pointerCaptureHandler = null;
    }


    public void onResume() {
        controller.onResume();
    }

    public void onPause() {
        cancelActiveGestureForViewportChange(System.nanoTime());
        controller.onPause();
    }

    public void onStop() {
        controller.onStop();
    }

    public void onDestroy() {
        try {
            SurfaceHolder holder = getHolder();
            if (holder != null) {
                holder.removeCallback(this);
            }
        } catch (Exception ignored) {
            // Best-effort callback cleanup during view teardown.
        }
        unbind();
        controller.onDestroy();
    }

    public WaylandSurfaceController.HudBadgeInfo getHudBadgeInfo() {
        return controller.getHudBadgeInfo();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (event != null) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                if (!hasFocus()) requestFocus();
                activePointerId = event.getPointerId(0);
                lastTouchX = event.getX(0);
                lastTouchY = event.getY(0);
            } else if (action == MotionEvent.ACTION_MOVE && event.getPointerCount() > 0) {
                lastTouchX = event.getX(0);
                lastTouchY = event.getY(0);
            } else if (action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_CANCEL
                    || action == MotionEvent.ACTION_POINTER_UP) {
                pinchGestureActive = false;
                if (action != MotionEvent.ACTION_POINTER_UP) {
                    activePointerId = -1;
                }
            }
            if (touchGestureMapper != null && controller != null && controller.getRenderer() != null) {
                int vw = getWidth();
                int vh = getHeight();
                if (vw > 0 && vh > 0) {
                    ViewportAspectCalculator.ViewportMapping visible =
                            controller.getRenderer().presentedViewport(vw, vh);
                    if (visible != null) {
                        if (!sameGeometry(inputViewport, visible)) {
                            cancelActiveGestureForViewportChange(event.getEventTime() * 1_000_000L);
                            inputViewport = visible;
                            touchGestureMapper.setViewportMapping(visible);
                        }
                        if (action == MotionEvent.ACTION_DOWN
                                && !visible.isInsideContent(event.getX(), event.getY())) {
                            activePointerId = -1;
                            return true;
                        }
                    }
                }
            }
        }
        if (touchGestureMapper != null && touchGestureMapper.onTouchEvent(event)) {
            return true;
        }
        try {
            return super.onTouchEvent(event);
        } catch (Exception fallback) {
            return false;
        }
    }

    @Override
    public boolean onCapturedPointerEvent(MotionEvent event) {
        if (pointerCaptureHandler != null && pointerCaptureHandler.onCapturedPointerEvent(event)) {
            return true;
        }
        return super.onCapturedPointerEvent(event);
    }


    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        if (outAttrs != null) {
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE;
            outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE | EditorInfo.IME_FLAG_NO_FULLSCREEN;
        }
        DisplayChannel channel = boundChannel;
        if (channel != null) {
            if (imeBridge != null) {
                imeBridge.closeConnection();
            }
            imeBridge = newImeBridge(channel);
        }
        return imeBridge;
    }

    @Override
    public boolean onCheckIsTextEditor() {
        return boundChannel != null && boundChannel.isConnected();
    }

    private ImeBridgeInputConnection newImeBridge(DisplayChannel channel) {
        ImeBridgeInputConnection result = new ImeBridgeInputConnection(
                channel, modifierStateMachine, onModifierConsumed);
        result.setUnsupportedInputListener(message -> post(() -> android.widget.Toast.makeText(
                getContext(), message, android.widget.Toast.LENGTH_SHORT).show()));
        return result;
    }

    private void cancelActiveGestureForViewportChange(long timestampNs) {
        if (touchGestureMapper != null && activePointerId >= 0) {
            touchGestureMapper.onCancel(activePointerId, lastTouchX, lastTouchY, timestampNs);
            activePointerId = -1;
        }
        inputViewport = null;
    }

    private static boolean sameGeometry(
            ViewportAspectCalculator.ViewportMapping oldViewport,
            ViewportAspectCalculator.ViewportMapping newViewport) {
        return oldViewport == newViewport || (oldViewport != null && newViewport != null
                && oldViewport.contentWidth() == newViewport.contentWidth()
                && oldViewport.contentHeight() == newViewport.contentHeight()
                && oldViewport.viewportWidth() == newViewport.viewportWidth()
                && oldViewport.viewportHeight() == newViewport.viewportHeight());
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        controller.onSurfaceCreated(holder);
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        controller.onSurfaceChanged(holder, format, width, height);
        cancelActiveGestureForViewportChange(System.nanoTime());
        if (touchGestureMapper != null && width > 0 && height > 0) {
            DisplayChannel.FrameData front = controller.getRenderer() != null
                    ? controller.getRenderer().getFrontBuffer() : null;
            int cw;
            int ch;
            if (pendingWidth > 0 && pendingHeight > 0) {
                cw = pendingWidth;
                ch = pendingHeight;
            } else if (front != null && front.width() > 0 && front.height() > 0) {
                cw = front.width();
                ch = front.height();
            } else if (controller.getDisplayControl() != null && controller.getDisplayControl().currentMode() != null) {
                cw = controller.getDisplayControl().currentMode().width();
                ch = controller.getDisplayControl().currentMode().height();
            } else {
                cw = 1920;
                ch = 1080;
            }
            touchGestureMapper.setViewportMapping(
                    ViewportAspectCalculator.calculate(cw, ch, width, height));
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        cancelActiveGestureForViewportChange(System.nanoTime());
        controller.onSurfaceDestroyed(holder);
    }
}
