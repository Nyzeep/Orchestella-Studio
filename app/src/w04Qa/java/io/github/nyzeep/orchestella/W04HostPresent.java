// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella;

import android.app.Activity;
import android.os.SystemClock;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewGroup;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Single-use QA overlay for the dedicated W04 {@code host_present} phase, delegating
 * AHardwareBuffer/EGLImage presentation to {@link HostCompositorBridge} inside
 * {@code liborchestella_gles.so} with zero duplicated {@code w04Qa/cpp} code.
 */
final class W04HostPresent implements SurfaceHolder.Callback {

    private final SurfaceView view;
    private final HostCompositorBridge bridge;
    private final CompletableFuture<Integer> consumed = new CompletableFuture<>();
    private final AtomicBoolean stopping = new AtomicBoolean(false);
    private volatile int surfaceWidth;
    private volatile int surfaceHeight;
    private volatile boolean surfaceAttached;

    /** Called on the UI thread after the normal desktop has passed its own gate. */
    W04HostPresent(Activity desktop, HostCompositorBridge bridge) {
        this.bridge = Objects.requireNonNull(bridge, "bridge");
        this.view = new SurfaceView(Objects.requireNonNull(desktop, "desktop"));
        this.view.setZOrderMediaOverlay(true);
        this.view.setSecure(true);
        this.view.getHolder().addCallback(this);
        desktop.addContentView(
                this.view,
                new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    boolean ready() {
        Surface surface = view.getHolder().getSurface();
        return surface != null && surface.isValid() && surfaceAttached;
    }

    void start(int stopAfter) {
        start(stopAfter, 45_000L);
    }

    void start(int stopAfter, long timeoutMs) {
        long boundedTimeoutMs = Math.max(5_000L, timeoutMs);
        long startFrames = bridge.getStats().compositeFrames();
        Thread worker =
                new Thread(
                        () -> {
                            try {
                                int drawn = 0;
                                long deadlineMs = SystemClock.elapsedRealtime() + boundedTimeoutMs;
                                while (!stopping.get()
                                        && SystemClock.elapsedRealtime() < deadlineMs) {
                                    int w = surfaceWidth > 0 ? surfaceWidth : view.getWidth();
                                    int h = surfaceHeight > 0 ? surfaceHeight : view.getHeight();
                                    if (surfaceAttached && w > 0 && h > 0) {
                                        int res = bridge.renderCompositeFrame(0L, w, h);
                                        if (res < 0) {
                                            break;
                                        }
                                        if (res > 0) {
                                            drawn =
                                                    (int)
                                                            Math.max(
                                                                    0L,
                                                                    bridge.getStats()
                                                                                    .compositeFrames()
                                                                            - startFrames);
                                            if (stopAfter > 0 && drawn >= stopAfter) {
                                                break;
                                            }
                                            continue;
                                        }
                                    }
                                    SystemClock.sleep(4L);
                                }
                                consumed.complete(drawn);
                            } catch (Throwable error) {
                                consumed.completeExceptionally(error);
                            } finally {
                                view.post(this::remove);
                            }
                        },
                        "w04-ahb-consumer");
        worker.setDaemon(true);
        worker.start();
    }

    int frames() throws Exception {
        return frames(50L);
    }

    int frames(long timeoutSeconds) throws Exception {
        stopping.set(true);
        return consumed.get(Math.max(2L, timeoutSeconds), TimeUnit.SECONDS);
    }

    void remove() {
        stopping.set(true);
        try {
            view.getHolder().removeCallback(this);
        } catch (RuntimeException ignored) {
        }
        if (surfaceAttached) {
            surfaceAttached = false;
            bridge.onSurfaceDestroyed();
        }
        if (view.getParent() instanceof ViewGroup parent) {
            parent.removeView(view);
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        Surface surface = holder != null ? holder.getSurface() : null;
        if (surface != null && surface.isValid()) {
            surfaceAttached = bridge.onSurfaceCreated(surface);
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        surfaceWidth = width;
        surfaceHeight = height;
        if (surfaceAttached && width > 0 && height > 0) {
            bridge.onSurfaceChanged(width, height);
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceAttached = false;
        bridge.onSurfaceDestroyed();
    }
}
