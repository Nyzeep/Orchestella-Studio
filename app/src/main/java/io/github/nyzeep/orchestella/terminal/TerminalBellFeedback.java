package io.github.nyzeep.orchestella.terminal;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.View;

import androidx.annotation.GuardedBy;
import androidx.annotation.MainThread;
import androidx.annotation.Nullable;

import io.github.nyzeep.orchestella.R;
import io.github.nyzeep.orchestella.ui.oe3.motion.Oe3MotionSystem;

/** Hosts BEL feedback for the active screen without making the PTY pump wait for UI work. */
public final class TerminalBellFeedback {
    private static final float EDGE_ALPHA = 0.20f;
    private static final int HAPTIC = 1;
    private static final int FLASH = 1 << 1;

    private final View host;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Paint edgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int flashDurationMillis;
    private final Runnable dispatchTask = this::dispatch;
    private final Runnable hideFlashTask = this::hideFlash;
    private final Object pendingLock = new Object();

    @GuardedBy("pendingLock") private final TerminalBellRateLimiter limiter = new TerminalBellRateLimiter();
    @GuardedBy("pendingLock") private ScreenBinding activeBinding;
    @GuardedBy("pendingLock") private int enabledChannels = HAPTIC | FLASH;
    @GuardedBy("pendingLock") private int pendingChannels;
    private ScreenBinding flashingBinding;

    @MainThread
    public TerminalBellFeedback(View host) {
        this.host = host;
        flashDurationMillis = host.getResources().getInteger(R.integer.oe_motion_duration_micro);
        edgePaint.setStyle(Paint.Style.STROKE);
        edgePaint.setStrokeWidth(2f * host.getResources().getDisplayMetrics().density);
    }

    /** Bind only the foreground terminal's model. Pass null when the terminal loses its binding. */
    @MainThread
    public void setActiveScreen(@Nullable TerminalScreenModel screen) {
        ScreenBinding previous;
        ScreenBinding next;
        synchronized (pendingLock) {
            previous = activeBinding;
            if ((previous == null ? null : previous.screen) == screen
                    && (previous == null || previous.isCurrent())) return;
            next = screen == null ? null : new ScreenBinding(screen);
            activeBinding = next;
            cancelPendingDispatch();
            limiter.clearSuppressionDelay();
        }
        cancelFlash();
        if (previous != null) previous.screen.clearBellListener(previous);
        if (next != null) next.screen.setBellListener(next);
    }

    @MainThread
    public void setEnabled(boolean haptic, boolean flash) {
        synchronized (pendingLock) {
            int channels = (haptic ? HAPTIC : 0) | (flash ? FLASH : 0);
            if ((channels & ~enabledChannels) != 0) limiter.clearSuppressionDelay();
            enabledChannels = channels;
            // A queued BEL can lose a channel, but an enabled switch must not replay it.
            pendingChannels &= enabledChannels;
            if (pendingChannels == 0) cancelPendingDispatch();
        }
        if (!flash) cancelFlash();
    }

    private void enqueue(ScreenBinding source) {
        synchronized (pendingLock) {
            if (activeBinding != source || enabledChannels == 0 || !source.isCurrent()) return;
            if (!limiter.trySchedule(SystemClock.uptimeMillis())) return;
            pendingChannels = enabledChannels;
            if (!mainHandler.post(dispatchTask)) {
                pendingChannels = 0;
                limiter.cancelPending();
            }
        }
    }

    @GuardedBy("pendingLock")
    private void cancelPendingDispatch() {
        pendingChannels = 0;
        if (limiter.cancelPending()) mainHandler.removeCallbacks(dispatchTask);
    }

    @MainThread
    private void dispatch() {
        ScreenBinding source;
        int channels;
        synchronized (pendingLock) {
            source = activeBinding;
            channels = pendingChannels;
        }
        if (source == null || channels == 0) return;

        // Keep the slot reserved while checking UI policy, without holding the PTY lock.
        boolean foreground = isHostForeground();
        boolean haptic = foreground && (channels & HAPTIC) != 0;
        boolean flash = foreground && (channels & FLASH) != 0
                && !Oe3MotionSystem.INSTANCE.isReducedMotion(host.getContext());
        synchronized (pendingLock) {
            pendingChannels = 0;
            if (!source.isCurrent()) {
                limiter.cancelPending();
                return;
            }
            long now = SystemClock.uptimeMillis();
            if (!haptic && !flash) {
                limiter.markSuppressed(now);
                return;
            }
            limiter.markDispatched(now);
        }
        if (haptic) host.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        if (flash) {
            flashingBinding = source;
            host.invalidate();
            mainHandler.postDelayed(hideFlashTask, flashDurationMillis);
        }
    }

    @MainThread
    private boolean isHostForeground() {
        return host.isAttachedToWindow() && host.getWindowVisibility() == View.VISIBLE
                && host.isShown() && host.hasWindowFocus();
    }

    @MainThread
    private void cancelFlash() {
        if (flashingBinding == null) return;
        mainHandler.removeCallbacks(hideFlashTask);
        hideFlash();
    }

    @MainThread
    private void hideFlash() {
        flashingBinding = null;
        host.invalidate();
    }

    /** Draw after content with the terminal viewport bounds in the host canvas's coordinates. */
    @MainThread
    public void draw(Canvas canvas, int left, int top, int right, int bottom, int color) {
        if (flashingBinding == null) return;
        if (!flashingBinding.isCurrent() || !isHostForeground()
                || Oe3MotionSystem.INSTANCE.isReducedMotion(host.getContext())) {
            cancelFlash();
            return;
        }
        float inset = edgePaint.getStrokeWidth() / 2f;
        if (right - left <= inset * 2f || bottom - top <= inset * 2f) return;
        edgePaint.setColor(color);
        edgePaint.setAlpha(Math.round(Color.alpha(color) * EDGE_ALPHA));
        canvas.drawRect(left + inset, top + inset, right - inset, bottom - inset, edgePaint);
    }

    private final class ScreenBinding implements Runnable {
        private final TerminalScreenModel screen;

        ScreenBinding(TerminalScreenModel screen) {
            this.screen = screen;
        }

        boolean isCurrent() {
            return screen.hasBellListener(this);
        }

        @Override public void run() {
            enqueue(this);
        }
    }
}
