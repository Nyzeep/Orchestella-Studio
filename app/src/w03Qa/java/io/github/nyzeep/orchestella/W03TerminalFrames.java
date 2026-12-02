package io.github.nyzeep.orchestella;

import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Display;
import android.view.FrameMetrics;
import android.view.Window;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONException;
import org.json.JSONObject;

/** Captures window frame reports on a private looper and summarizes closed phase windows. */
final class W03TerminalFrames implements AutoCloseable {
    private static final int MAX_REPORTS = 12_000;

    private record Frame(long durationNanos, int precedingDroppedReports) {}

    private static final class Phase {
        final long startNs = System.nanoTime();
        final double refreshHz;
        final List<Frame> frames = new ArrayList<>();
        final CountDownLatch drained = new CountDownLatch(1);
        volatile long endNs = Long.MAX_VALUE;
        int pendingDroppedReports;
        boolean sawReport;
        boolean sameRefreshRate = true;

        Phase(double refreshHz) { this.refreshHz = refreshHz; }
    }

    private final Window window;
    private final Display display;
    private final DisplayManager displays;
    private final HandlerThread thread = new HandlerThread("w03-frame-metrics");
    private final Handler handler;
    private final Window.OnFrameMetricsAvailableListener listener = this::onFrame;
    private final DisplayManager.DisplayListener refreshListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) {}
        @Override public void onDisplayRemoved(int id) { onDisplayChanged(id); }
        @Override public void onDisplayChanged(int id) {
            if (id == display.getDisplayId()) checkRefreshRate(phase);
        }
    };
    private volatile Phase phase;

    W03TerminalFrames(Window window, Display display) {
        this.window = window;
        this.display = java.util.Objects.requireNonNull(display);
        displays = window.getContext().getSystemService(DisplayManager.class);
        thread.start();
        handler = new Handler(thread.getLooper());
        displays.registerDisplayListener(refreshListener, handler);
        window.addOnFrameMetricsAvailableListener(listener, handler);
    }

    void begin(double refreshHz) {
        phase = new Phase(refreshHz);
    }

    JSONObject end() throws InterruptedException, JSONException {
        Phase finished = phase;
        finished.endNs = System.nanoTime();
        // Request a frame outside the measured window to delimit queued tail reports.
        window.getDecorView().postInvalidateOnAnimation();
        if (!finished.drained.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("frame drain timeout");
        if (!finished.sameRefreshRate) throw new IllegalStateException("display refresh rate changed during phase");

        double budgetNanos = 1_000_000_000.0 / finished.refreshHz;
        int janky = 0;
        int streak = 0;
        int longest = 0;
        long dropped = finished.pendingDroppedReports;
        List<Long> durations = new ArrayList<>(finished.frames.size());
        for (Frame frame : finished.frames) {
            durations.add(frame.durationNanos());
            dropped += frame.precedingDroppedReports();
            if (frame.precedingDroppedReports() > 0) streak = 0;
            if (frame.durationNanos() > budgetNanos) {
                janky++;
                longest = Math.max(longest, ++streak);
            } else {
                streak = 0;
            }
        }
        JSONObject result = quantileJson(W03TerminalLatency.quantiles(durations));
        return result.put("janky", janky)
                .put("janky_ratio", durations.isEmpty() ? JSONObject.NULL : (double) janky / durations.size())
                .put("max_consecutive_janky", longest)
                .put("dropped_reports", dropped)
                .put("frame_budget_ms", budgetNanos / 1_000_000);
    }

    private void onFrame(Window ignored, FrameMetrics metrics, int dropped) {
        Phase active = phase;
        if (active == null) return;
        long vsync = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP);
        if (vsync < active.startNs) return;
        if (vsync >= active.endNs) {
            checkRefreshRate(active);
            phase = null;
            active.drained.countDown();
            return;
        }
        // The first callback's loss interval can include reports before this phase.
        int precedingDrops = active.sawReport ? dropped : 0;
        active.sawReport = true;
        long duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION);
        if (duration <= 0 || active.frames.size() >= MAX_REPORTS) {
            active.pendingDroppedReports += 1 + precedingDrops;
            return;
        }
        active.frames.add(new Frame(duration, precedingDrops + active.pendingDroppedReports));
        active.pendingDroppedReports = 0;
    }

    static boolean sameRefreshRate(double first, double second) {
        return first > 0 && second > 0 && Math.abs(first - second) <= 0.5;
    }

    private void checkRefreshRate(Phase active) {
        if (active != null && active.sameRefreshRate) {
            active.sameRefreshRate = display.isValid() && sameRefreshRate(active.refreshHz, display.getRefreshRate());
        }
    }

    static JSONObject quantileJson(W03TerminalLatency.Quantiles values) throws JSONException {
        return new JSONObject().put("count", values.count())
                .put("p50_ms", nullable(values.p50Ms()))
                .put("p95_ms", nullable(values.p95Ms()))
                .put("p99_ms", nullable(values.p99Ms()));
    }

    private static Object nullable(Double value) { return value == null ? JSONObject.NULL : value; }

    @Override
    public void close() {
        phase = null;
        displays.unregisterDisplayListener(refreshListener);
        window.removeOnFrameMetricsAvailableListener(listener);
        thread.quitSafely();
    }
}
