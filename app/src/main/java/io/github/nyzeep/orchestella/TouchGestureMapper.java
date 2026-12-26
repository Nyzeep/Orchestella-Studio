package io.github.nyzeep.orchestella;

import android.view.MotionEvent;
import io.github.nyzeep.orchestella.runtime.contract.PointerEvent;
import io.github.nyzeep.orchestella.runtime.contract.TouchEvent;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import java.util.Objects;

/**
 * High-precision mobile touch gesture mapping engine.
 *
 * <p>Conforms to ADR-0017 and Ticket 40:
 * <ul>
 *   <li>Maps viewport coordinates to guest Wayland content coordinates via {@link ViewportAspectCalculator};</li>
 *   <li>Single-finger tap (&lt;200ms, displacement &lt;8dp): emits BTN_LEFT click (DOWN + UP);</li>
 *   <li>Single-finger drag: emits relative PointerEvent.motion with dynamic acceleration (Trackpad mode) or direct tracking (Touchscreen mode);</li>
 *   <li>Long press (&ge;500ms): emits BTN_RIGHT click;</li>
 *   <li>Two-finger tap (&lt;250ms): emits BTN_RIGHT click;</li>
 *   <li>Two-finger scroll: emits smooth PointerEvent.scroll;</li>
 *   <li>Runtime switching between Touchscreen and Trackpad modes;</li>
 *   <li>100% pure JVM testable without requiring Android framework stubs.</li>
 * </ul>
 */
public final class TouchGestureMapper {

    public enum TouchMode {
        /** Direct absolute touch: coordinates map 1:1, dispatches TouchEvents and absolute pointer motion. */
        TOUCHSCREEN,
        /** Relative virtual trackpad: maintains virtual cursor position, applies dynamic velocity acceleration. */
        TRACKPAD
    }

    public interface PinchListener {
        void onPinch(double scaleFactor, double focusX, double focusY);
    }

    /** Seam scheduling stationary long-press callbacks without requiring Android Looper in JVM tests. */
    public interface LongPressScheduler {
        void schedule(Runnable task, long delayMs);
        void cancel(Runnable task);
    }

    public static final long DEFAULT_TAP_TIMEOUT_MS = 200L;
    public static final float DEFAULT_TAP_SLOP_PX = 8.0f;
    public static final long DEFAULT_TWO_FINGER_TAP_TIMEOUT_MS = 250L;
    public static final long DEFAULT_LONG_PRESS_TIMEOUT_MS = 500L;
    public static final long DEFAULT_DOUBLE_TAP_TIMEOUT_MS = 250L;
    public static final double DEFAULT_DAMPING_FACTOR = 1.0;
    public static final double DEFAULT_JITTER_DEADZONE_PX = 0.5;
    public static final double SCROLL_PIXELS_PER_NOTCH = 32.0;
    public static final double MAX_SCROLL_NOTCHES = 32.0;

    private DisplayChannel channel;
    private ViewportAspectCalculator.ViewportMapping mapping;
    private TouchMode touchMode = TouchMode.TRACKPAD;
    private double dampingFactor = DEFAULT_DAMPING_FACTOR;
    private double jitterDeadzonePx = DEFAULT_JITTER_DEADZONE_PX;
    private PinchListener pinchListener;
    private LongPressScheduler longPressScheduler;

    private long tapTimeoutMs = DEFAULT_TAP_TIMEOUT_MS;
    private float tapSlopPx = DEFAULT_TAP_SLOP_PX;
    private long twoFingerTapTimeoutMs = DEFAULT_TWO_FINGER_TAP_TIMEOUT_MS;
    private long longPressTimeoutMs = DEFAULT_LONG_PRESS_TIMEOUT_MS;
    private long doubleTapTimeoutMs = DEFAULT_DOUBLE_TAP_TIMEOUT_MS;

    // Virtual cursor position in content coordinates
    private double cursorX;
    private double cursorY;

    // Single-finger tracking
    private int primaryPointerId = -1;
    private float downX;
    private float downY;
    private float lastX;
    private float lastY;
    private long downTimeNs;
    private long lastTimeNs;
    private boolean isDragging;
    private boolean isLongPressTriggered;
    private boolean isDownAccepted;
    private boolean suppressCursorUntilAllUp;
    private boolean directTouchMouseFallbackActive;

    // Stationary long-press timer tracking
    private int activeGestureGeneration;
    private Runnable pendingLongPress;

    // Double-tap-and-hold drag tracking (trackpad mode)
    private long lastTapUpTimeNs;
    private float lastTapUpX;
    private float lastTapUpY;
    private boolean isDoubleTapCandidate;
    private boolean isDoubleTapDragging;

    // Two-finger tracking
    private int secondaryPointerId = -1;
    private float secondDownX;
    private float secondDownY;
    private float secondLastX;
    private float secondLastY;
    private boolean isTwoFingerGesture;
    private boolean scrolling;
    private boolean twoFingerTapTriggered;
    private float initialTwoFingerDistance;
    private boolean isPinchGesture;

    public void setPinchListener(PinchListener pinchListener) {
        this.pinchListener = pinchListener;
    }

    public synchronized void setLongPressScheduler(LongPressScheduler longPressScheduler) {
        cancelPendingLongPress();
        this.longPressScheduler = longPressScheduler;
    }

    public TouchGestureMapper(DisplayChannel channel, ViewportAspectCalculator.ViewportMapping mapping) {
        this(channel, mapping, createDefaultScheduler());
    }

    public TouchGestureMapper(
            DisplayChannel channel,
            ViewportAspectCalculator.ViewportMapping mapping,
            LongPressScheduler longPressScheduler) {
        this.channel = channel;
        this.longPressScheduler = longPressScheduler;
        setViewportMapping(mapping);
    }

    private static LongPressScheduler createDefaultScheduler() {
        try {
            android.os.Looper mainLooper = android.os.Looper.getMainLooper();
            if (mainLooper != null) {
                final android.os.Handler handler = new android.os.Handler(mainLooper);
                return new LongPressScheduler() {
                    @Override
                    public void schedule(Runnable task, long delayMs) {
                        handler.postDelayed(task, delayMs);
                    }

                    @Override
                    public void cancel(Runnable task) {
                        handler.removeCallbacks(task);
                    }
                };
            }
        } catch (Throwable ignored) {
            // Pure JVM tests have no Android Looper; move-time long-press check remains active.
        }
        return null;
    }

    public synchronized void setViewportMapping(ViewportAspectCalculator.ViewportMapping mapping) {
        this.mapping = Objects.requireNonNull(mapping, "mapping");
        // Center cursor initially if uninitialized
        if (cursorX == 0.0 && cursorY == 0.0) {
            cursorX = mapping.contentWidth() / 2.0;
            cursorY = mapping.contentHeight() / 2.0;
        } else {
            clampCursor();
        }
    }

    public synchronized ViewportAspectCalculator.ViewportMapping getViewportMapping() {
        return mapping;
    }

    public void setChannel(DisplayChannel channel) {
        this.channel = channel;
    }

    public DisplayChannel getChannel() {
        return channel;
    }

    public TouchMode getTouchMode() {
        return touchMode;
    }

    public void setTouchMode(TouchMode touchMode) {
        this.touchMode = Objects.requireNonNull(touchMode, "touchMode");
    }

    public synchronized TouchMode toggleTouchMode() {
        if (touchMode == TouchMode.TRACKPAD) {
            touchMode = TouchMode.TOUCHSCREEN;
        } else {
            touchMode = TouchMode.TRACKPAD;
        }
        return touchMode;
    }

    public void setDampingFactor(double factor) {
        this.dampingFactor = Math.max(0.1, Math.min(5.0, factor));
    }

    public double getDampingFactor() {
        return dampingFactor;
    }

    public void setJitterDeadzonePx(double px) {
        this.jitterDeadzonePx = Math.max(0.0, px);
    }

    public double getJitterDeadzonePx() {
        return jitterDeadzonePx;
    }

    public double getCursorX() {
        return cursorX;
    }

    public double getCursorY() {
        return cursorY;
    }

    public synchronized void setCursorPosition(double x, double y) {
        this.cursorX = x;
        this.cursorY = y;
        clampCursor();
    }

    private void clampCursor() {
        if (mapping != null) {
            cursorX = Math.max(0.0, Math.min(cursorX, (double) mapping.contentWidth()));
            cursorY = Math.max(0.0, Math.min(cursorY, (double) mapping.contentHeight()));
        }
    }

    public void setTapTimeoutMs(long ms) {
        this.tapTimeoutMs = ms;
    }

    public void setTapSlopPx(float px) {
        if (px > 0f) {
            this.tapSlopPx = px;
        }
    }

    public float getTapSlopPx() {
        return tapSlopPx;
    }

    public void setTwoFingerTapTimeoutMs(long ms) {
        this.twoFingerTapTimeoutMs = ms;
    }

    public void setLongPressTimeoutMs(long ms) {
        this.longPressTimeoutMs = ms;
    }

    /**
     * Primary entry point for primary pointer DOWN.
     */
    public synchronized void onDown(int pointerId, float vx, float vy, long timestampNs) {
        cancelPendingLongPress();
        suppressCursorUntilAllUp = false;
        directTouchMouseFallbackActive = false;
        isDoubleTapCandidate = false;
        isDoubleTapDragging = false;

        if (mapping == null) {
            return;
        }

        // In Touchscreen mode, ignore touches falling strictly in letterbox/pillarbox bars
        if (touchMode == TouchMode.TOUCHSCREEN && !mapping.isInsideContent(vx, vy)) {
            isDownAccepted = false;
            return;
        }

        isDownAccepted = true;
        primaryPointerId = pointerId;
        downX = vx;
        downY = vy;
        lastX = vx;
        lastY = vy;
        downTimeNs = timestampNs;
        lastTimeNs = timestampNs;
        isDragging = false;
        isLongPressTriggered = false;
        isTwoFingerGesture = false;
        twoFingerTapTriggered = false;
        isPinchGesture = false;
        int generation = ++activeGestureGeneration;

        if (touchMode == TouchMode.TRACKPAD && lastTapUpTimeNs > 0L) {
            long sinceLastTapMs = (timestampNs - lastTapUpTimeNs) / 1_000_000L;
            float distFromLastTap = (float) Math.hypot(vx - lastTapUpX, vy - lastTapUpY);
            if (sinceLastTapMs >= 0L && sinceLastTapMs <= doubleTapTimeoutMs
                    && distFromLastTap <= (tapSlopPx * 4.0f)) {
                isDoubleTapCandidate = true;
            }
        }

        if (!isDoubleTapCandidate) {
            schedulePendingLongPress(generation);
        }

        if (touchMode == TouchMode.TOUCHSCREEN) {
            float[] contentCoords = mapping.mapViewportToContent(vx, vy);
            cursorX = Math.max(0.0, Math.min(contentCoords[0], mapping.contentWidth()));
            cursorY = Math.max(0.0, Math.min(contentCoords[1], mapping.contentHeight()));
            double normX = Math.max(0.0, Math.min(cursorX / mapping.contentWidth(), 1.0));
            double normY = Math.max(0.0, Math.min(cursorY / mapping.contentHeight(), 1.0));

            if (channel != null && channel.isConnected()) {
                boolean touchAccepted = channel.sendInputEvent(TouchEvent.down(pointerId, normX, normY, timestampNs));
                if (!touchAccepted) {
                    directTouchMouseFallbackActive = true;
                    channel.sendInputEvent(PointerEvent.motion(cursorX, cursorY, 0.0, 0.0, timestampNs));
                    channel.sendInputEvent(PointerEvent.buttonDown(cursorX, cursorY, PointerEvent.BUTTON_LEFT, timestampNs));
                }
            }
        }
    }

    /**
     * Entry point for secondary pointer DOWN in multi-touch sequences.
     */
    public synchronized void onPointerDown(int pointerId, float vx, float vy, long timestampNs) {
        if (!isDownAccepted || mapping == null) {
            return;
        }
        cancelPendingLongPress();
        isDoubleTapCandidate = false;
        if (isDoubleTapDragging) {
            sendEvent(PointerEvent.buttonUp(cursorX, cursorY, PointerEvent.BUTTON_LEFT, timestampNs));
            isDoubleTapDragging = false;
        }
        if (directTouchMouseFallbackActive) {
            sendEvent(PointerEvent.buttonUp(cursorX, cursorY, PointerEvent.BUTTON_LEFT, timestampNs));
            directTouchMouseFallbackActive = false;
        }
        secondaryPointerId = pointerId;
        scrolling = false;
        secondDownX = vx;
        secondDownY = vy;
        secondLastX = vx;
        secondLastY = vy;
        initialTwoFingerDistance = (float) Math.hypot(vx - lastX, vy - lastY);
        isTwoFingerGesture = true;
        isPinchGesture = false;
    }

    /**
     * Primary entry point for pointer MOVE.
     */
    public synchronized void onMove(int pointerId, float vx, float vy, long timestampNs) {
        if (!isDownAccepted || mapping == null) {
            return;
        }
        if (suppressCursorUntilAllUp) {
            if (pointerId == primaryPointerId) {
                lastX = vx;
                lastY = vy;
                lastTimeNs = timestampNs;
            }
            return;
        }
        if (pointerId != primaryPointerId) {
            return;
        }

        float dxFromDown = vx - downX;
        float dyFromDown = vy - downY;
        float distFromDown = (float) Math.hypot(dxFromDown, dyFromDown);

        if (distFromDown > tapSlopPx) {
            isDragging = true;
            cancelPendingLongPress();
            if (touchMode == TouchMode.TRACKPAD && isDoubleTapCandidate && !isDoubleTapDragging) {
                isDoubleTapDragging = true;
                isDoubleTapCandidate = false;
                sendEvent(PointerEvent.buttonDown(cursorX, cursorY, PointerEvent.BUTTON_LEFT, timestampNs));
            }
        }

        // Check for long press (held in place without moving beyond slop)
        if (!isDragging && !isLongPressTriggered && !isDoubleTapCandidate && !isDoubleTapDragging) {
            long holdDurationMs = (timestampNs - downTimeNs) / 1_000_000L;
            if (holdDurationMs >= longPressTimeoutMs) {
                triggerLongPressAt(vx, vy, timestampNs);
            }
        }

        float deltaVx = vx - lastX;
        float deltaVy = vy - lastY;
        long elapsedNs = timestampNs - lastTimeNs;

        if (touchMode == TouchMode.TRACKPAD) {
            double deltaX = deltaVx / mapping.scaleX();
            double deltaY = deltaVy / mapping.scaleY();
            double dist = Math.hypot(deltaX, deltaY);

            if (dist < jitterDeadzonePx) {
                lastX = vx;
                lastY = vy;
                lastTimeNs = timestampNs;
                return;
            }

            // Dynamic velocity acceleration curve
            double dtMs = Math.max(1.0, elapsedNs / 1_000_000.0);
            double velocity = dist / dtMs; // px per ms
            double accelFactor = 1.0 + Math.min(3.0, velocity * 0.1);

            double finalDeltaX = deltaX * accelFactor * dampingFactor;
            double finalDeltaY = deltaY * accelFactor * dampingFactor;

            cursorX += finalDeltaX;
            cursorY += finalDeltaY;
            clampCursor();

            if (dist > 0.0) {
                sendEvent(PointerEvent.motion(cursorX, cursorY, finalDeltaX, finalDeltaY, timestampNs));
            }
        } else {
            // Touchscreen absolute tracking
            float[] contentCoords = mapping.mapViewportToContent(vx, vy);
            double prevX = cursorX;
            double prevY = cursorY;
            cursorX = Math.max(0.0, Math.min(contentCoords[0], mapping.contentWidth()));
            cursorY = Math.max(0.0, Math.min(contentCoords[1], mapping.contentHeight()));

            if (directTouchMouseFallbackActive) {
                sendEvent(PointerEvent.motion(cursorX, cursorY, cursorX - prevX, cursorY - prevY, timestampNs));
            } else {
                double normX = Math.max(0.0, Math.min(cursorX / mapping.contentWidth(), 1.0));
                double normY = Math.max(0.0, Math.min(cursorY / mapping.contentHeight(), 1.0));

                sendEvent(TouchEvent.move(pointerId, normX, normY, timestampNs));
                sendEvent(PointerEvent.motion(cursorX, cursorY, cursorX - prevX, cursorY - prevY, timestampNs));
            }
        }

        lastX = vx;
        lastY = vy;
        lastTimeNs = timestampNs;
    }

    /**
     * Handles simultaneous two-finger movement for smooth scrolling or pinch-to-zoom.
     */
    public synchronized void onTwoFingerMove(int[] pointerIds, float[] xs, float[] ys, long timestampNs) {
        if (!isDownAccepted || mapping == null || !isTwoFingerGesture || pointerIds.length != 2
                || xs.length < 2 || ys.length < 2) {
            return;
        }
        int first = pointerIds[0] == primaryPointerId ? 0 : 1;
        int second = 1 - first;
        if (pointerIds[first] != primaryPointerId || pointerIds[second] != secondaryPointerId) return;
        cancelPendingLongPress();
        suppressCursorUntilAllUp = true;

        float curDist = (float) Math.hypot(xs[1] - xs[0], ys[1] - ys[0]);
        float distDelta = Math.abs(curDist - initialTwoFingerDistance);
        float distRatio = initialTwoFingerDistance > 0f ? distDelta / initialTwoFingerDistance : 0f;

        if ((distRatio > 0.15f && distDelta >= tapSlopPx) || isPinchGesture) {
            isPinchGesture = true;
            double scaleFactor = initialTwoFingerDistance > 0f ? (double) curDist / initialTwoFingerDistance : 1.0;
            double focusX = (xs[0] + xs[1]) / 2.0;
            double focusY = (ys[0] + ys[1]) / 2.0;
            sendEvent(io.github.nyzeep.orchestella.runtime.contract.GestureEvent.pinch(scaleFactor, focusX, focusY, timestampNs));
            if (pinchListener != null) {
                pinchListener.onPinch(scaleFactor, focusX, focusY);
            }
        } else {
            float deltaX0 = xs[first] - lastX;
            float deltaY0 = ys[first] - lastY;
            float deltaX1 = xs[second] - secondLastX;
            float deltaY1 = ys[second] - secondLastY;

            float avgDeltaVx = (deltaX0 + deltaX1) / 2.0f;
            float avgDeltaVy = (deltaY0 + deltaY1) / 2.0f;
            // Keep the original anchor while within slop. A deliberate slow
            // scroll still gets its full displacement on the first event.
            if (!scrolling && Math.hypot(avgDeltaVx, avgDeltaVy) < tapSlopPx) return;
            scrolling = true;
            isDragging = true;

            double rawScrollX = (avgDeltaVx / mapping.scaleX()) / SCROLL_PIXELS_PER_NOTCH;
            double rawScrollY = (avgDeltaVy / mapping.scaleY()) / SCROLL_PIXELS_PER_NOTCH;
            double scrollX = clampScrollNotches(rawScrollX);
            double scrollY = clampScrollNotches(rawScrollY);

            if (scrollX != 0.0 || scrollY != 0.0) {
                sendEvent(PointerEvent.scroll(cursorX, cursorY, scrollX, scrollY, timestampNs));
            }
        }

        lastX = xs[first];
        lastY = ys[first];
        secondLastX = xs[second];
        secondLastY = ys[second];
        lastTimeNs = timestampNs;
    }

    /**
     * Entry point for secondary pointer UP.
     */
    public synchronized void onPointerUp(int pointerId, float vx, float vy, long timestampNs) {
        if (isTwoFingerGesture) {
            suppressCursorUntilAllUp = true;
        }
        if (isTwoFingerGesture && !twoFingerTapTriggered && !isDragging && !isLongPressTriggered
                && (pointerId == secondaryPointerId || pointerId == primaryPointerId)) {
            long durationMs = (timestampNs - downTimeNs) / 1_000_000L;
            boolean primary = pointerId == primaryPointerId;
            double dist0 = Math.hypot((primary ? vx : lastX) - downX, (primary ? vy : lastY) - downY);
            double dist1 = Math.hypot((primary ? secondLastX : vx) - secondDownX,
                                      (primary ? secondLastY : vy) - secondDownY);

            if (!isPinchGesture && durationMs < twoFingerTapTimeoutMs
                    && dist0 < (tapSlopPx * 2.5f) && dist1 < (tapSlopPx * 2.5f)) {
                twoFingerTapTriggered = true;
                sendEvent(PointerEvent.buttonDown(cursorX, cursorY, PointerEvent.BUTTON_RIGHT, timestampNs));
                sendEvent(PointerEvent.buttonUp(cursorX, cursorY, PointerEvent.BUTTON_RIGHT, timestampNs));
            }
        }
    }

    /**
     * Primary entry point for pointer UP.
     */
    public synchronized void onUp(int pointerId, float vx, float vy, long timestampNs) {
        cancelPendingLongPress();
        if (!isDownAccepted || mapping == null) {
            suppressCursorUntilAllUp = false;
            return;
        }

        boolean wasDirectTouchFallback = directTouchMouseFallbackActive;
        if (touchMode == TouchMode.TOUCHSCREEN) {
            float[] contentCoords = mapping.mapViewportToContent(vx, vy);
            double cx = Math.max(0.0, Math.min(contentCoords[0], mapping.contentWidth()));
            double cy = Math.max(0.0, Math.min(contentCoords[1], mapping.contentHeight()));
            if (wasDirectTouchFallback) {
                sendEvent(PointerEvent.buttonUp(cx, cy, PointerEvent.BUTTON_LEFT, timestampNs));
            } else {
                double normX = Math.max(0.0, Math.min(cx / mapping.contentWidth(), 1.0));
                double normY = Math.max(0.0, Math.min(cy / mapping.contentHeight(), 1.0));
                sendEvent(TouchEvent.up(pointerId, normX, normY, timestampNs));
            }
        }

        if (isDoubleTapDragging) {
            sendEvent(PointerEvent.buttonUp(cursorX, cursorY, PointerEvent.BUTTON_LEFT, timestampNs));
            lastTapUpTimeNs = 0L;
        } else if (!wasDirectTouchFallback && !isLongPressTriggered && !twoFingerTapTriggered && !isTwoFingerGesture) {
            // Tap evaluation
            long durationMs = (timestampNs - downTimeNs) / 1_000_000L;
            float dist = (float) Math.hypot(vx - downX, vy - downY);

            if (durationMs < tapTimeoutMs && dist < tapSlopPx) {
                double targetX = cursorX;
                double targetY = cursorY;
                if (touchMode == TouchMode.TOUCHSCREEN) {
                    float[] cc = mapping.mapViewportToContent(vx, vy);
                    targetX = cc[0];
                    targetY = cc[1];
                }
                sendEvent(PointerEvent.buttonDown(targetX, targetY, PointerEvent.BUTTON_LEFT, timestampNs));
                sendEvent(PointerEvent.buttonUp(targetX, targetY, PointerEvent.BUTTON_LEFT, timestampNs));
                if (touchMode == TouchMode.TRACKPAD) {
                    if (isDoubleTapCandidate) {
                        lastTapUpTimeNs = 0L;
                    } else {
                        lastTapUpTimeNs = timestampNs;
                        lastTapUpX = vx;
                        lastTapUpY = vy;
                    }
                }
            }
        }

        resetGestureState();
    }

    /**
     * Entry point for gesture cancellation.
     */
    public synchronized void onCancel(int pointerId, float vx, float vy, long timestampNs) {
        cancelPendingLongPress();
        if (isDownAccepted && touchMode == TouchMode.TOUCHSCREEN) {
            if (directTouchMouseFallbackActive) {
                sendEvent(PointerEvent.buttonUp(cursorX, cursorY, PointerEvent.BUTTON_LEFT, timestampNs));
            } else if (mapping != null) {
                float[] cc = mapping.mapViewportToContent(vx, vy);
                double normX = Math.max(0.0, Math.min(cc[0] / mapping.contentWidth(), 1.0));
                double normY = Math.max(0.0, Math.min(cc[1] / mapping.contentHeight(), 1.0));
                sendEvent(TouchEvent.cancel(pointerId, normX, normY, timestampNs));
            }
        }
        if (isDoubleTapDragging) {
            sendEvent(PointerEvent.buttonUp(cursorX, cursorY, PointerEvent.BUTTON_LEFT, timestampNs));
        }
        resetGestureState();
    }

    private void resetGestureState() {
        primaryPointerId = -1;
        secondaryPointerId = -1;
        isDownAccepted = false;
        isDragging = false;
        isLongPressTriggered = false;
        isTwoFingerGesture = false;
        twoFingerTapTriggered = false;
        isPinchGesture = false;
        suppressCursorUntilAllUp = false;
        directTouchMouseFallbackActive = false;
        isDoubleTapCandidate = false;
        isDoubleTapDragging = false;
    }

    private void schedulePendingLongPress(int generation) {
        if (longPressScheduler == null) {
            return;
        }
        Runnable task = () -> onStationaryLongPressTimeout(generation);
        pendingLongPress = task;
        longPressScheduler.schedule(task, longPressTimeoutMs);
    }

    private void cancelPendingLongPress() {
        if (pendingLongPress != null && longPressScheduler != null) {
            longPressScheduler.cancel(pendingLongPress);
        }
        pendingLongPress = null;
    }

    private synchronized void onStationaryLongPressTimeout(int generation) {
        pendingLongPress = null;
        if (!isDownAccepted || generation != activeGestureGeneration
                || isDragging || isTwoFingerGesture || isLongPressTriggered || isDoubleTapDragging) {
            return;
        }
        triggerLongPressAt(downX, downY, System.nanoTime());
    }

    private void triggerLongPressAt(float vx, float vy, long timestampNs) {
        cancelPendingLongPress();
        isLongPressTriggered = true;
        double targetX = cursorX;
        double targetY = cursorY;
        if (touchMode == TouchMode.TOUCHSCREEN && mapping != null) {
            float[] cc = mapping.mapViewportToContent(vx, vy);
            targetX = Math.max(0.0, Math.min(cc[0], mapping.contentWidth()));
            targetY = Math.max(0.0, Math.min(cc[1], mapping.contentHeight()));
            if (directTouchMouseFallbackActive) {
                sendEvent(PointerEvent.buttonUp(targetX, targetY, PointerEvent.BUTTON_LEFT, timestampNs));
                directTouchMouseFallbackActive = false;
            }
        }
        sendEvent(PointerEvent.buttonDown(targetX, targetY, PointerEvent.BUTTON_RIGHT, timestampNs));
        sendEvent(PointerEvent.buttonUp(targetX, targetY, PointerEvent.BUTTON_RIGHT, timestampNs));
    }

    private static double clampScrollNotches(double rawNotches) {
        if (!Double.isFinite(rawNotches)) {
            return 0.0;
        }
        return Math.max(-MAX_SCROLL_NOTCHES, Math.min(MAX_SCROLL_NOTCHES, rawNotches));
    }

    /**
     * Adapts Android framework {@link MotionEvent} to gesture engine.
     *
     * @param event Android motion event
     * @return true if handled
     */
    public boolean onTouchEvent(MotionEvent event) {
        if (event == null) {
            return false;
        }
        try {
            int actionMasked = event.getActionMasked();
            int actionIndex = event.getActionIndex();
            int pointerCount = event.getPointerCount();
            long eventTimeNs = event.getEventTime() * 1_000_000L;

            switch (actionMasked) {
                case MotionEvent.ACTION_DOWN: {
                    int id = event.getPointerId(0);
                    onDown(id, event.getX(0), event.getY(0), eventTimeNs);
                    return true;
                }
                case MotionEvent.ACTION_POINTER_DOWN: {
                    if (actionIndex < pointerCount) {
                        int id = event.getPointerId(actionIndex);
                        onPointerDown(id, event.getX(actionIndex), event.getY(actionIndex), eventTimeNs);
                    }
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    if (pointerCount >= 2) {
                        int[] ids = new int[pointerCount];
                        float[] xs = new float[pointerCount];
                        float[] ys = new float[pointerCount];
                        for (int i = 0; i < pointerCount; i++) {
                            ids[i] = event.getPointerId(i);
                            xs[i] = event.getX(i);
                            ys[i] = event.getY(i);
                        }
                        onTwoFingerMove(ids, xs, ys, eventTimeNs);
                    } else if (pointerCount == 1) {
                        onMove(event.getPointerId(0), event.getX(0), event.getY(0), eventTimeNs);
                    }
                    return true;
                }
                case MotionEvent.ACTION_POINTER_UP: {
                    if (actionIndex < pointerCount) {
                        int id = event.getPointerId(actionIndex);
                        onPointerUp(id, event.getX(actionIndex), event.getY(actionIndex), eventTimeNs);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP: {
                    int id = event.getPointerId(0);
                    onUp(id, event.getX(0), event.getY(0), eventTimeNs);
                    return true;
                }
                case MotionEvent.ACTION_CANCEL: {
                    int id = event.getPointerId(0);
                    onCancel(id, event.getX(0), event.getY(0), eventTimeNs);
                    return true;
                }
                default:
                    return false;
            }
        } catch (Exception ignored) {
            return false;
        }
    }

    private void sendEvent(io.github.nyzeep.orchestella.runtime.contract.InputEvent event) {
        if (channel != null && channel.isConnected()) {
            channel.sendInputEvent(event);
        }
    }
}
