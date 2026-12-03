package io.github.nyzeep.orchestella;

import android.os.Looper;
import io.github.nyzeep.orchestella.terminal.TerminalScreenModel;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONException;
import org.json.JSONObject;

/** PTY/UI callbacks publish primitive counters and one in-flight correlated sample. */
final class W03TerminalIoTrace implements PersistentTerminalSessionPool.TracedIoProbe {
    static final class Counters {
        private final AtomicLong submitted = new AtomicLong();
        private final AtomicLong completed = new AtomicLong();
        private final AtomicLong dropped = new AtomicLong();
        private final AtomicLong saturated = new AtomicLong();
        private final AtomicLong pumpChunks = new AtomicLong();
        private final AtomicLong pumpChars = new AtomicLong();
        private final AtomicInteger maxDepth = new AtomicInteger();

        JSONObject toJson() throws JSONException {
            return new JSONObject().put("submitted", submitted.get()).put("completed", completed.get())
                    .put("dropped", dropped.get()).put("saturated", saturated.get())
                    .put("max_depth", maxDepth.get()).put("pump_chunks", pumpChunks.get())
                    .put("pump_chars", pumpChars.get());
        }
    }

    private final Thread uiThread = Looper.getMainLooper().getThread();
    private volatile Counters counters;
    private volatile W03TerminalLatency.Trial trial;
    // Only the main thread installs and reads this reference while admitting the stimulus.
    private W03TerminalLatency.Trial inputOnUi;

    void beginPhase() { counters = new Counters(); }

    Counters endPhase() {
        Counters result = counters;
        counters = null;
        return result;
    }

    boolean send(ModernTerminalView view, String input, W03TerminalLatency.Trial active) {
        trial = active;
        inputOnUi = active;
        try {
            return view.sendTerminalText(input);
        } finally {
            inputOnUi = null;
        }
    }

    void clearTrial() { trial = null; }

    long currentPhasePumpChars() {
        Counters active = counters;
        return active == null ? 0L : active.pumpChars.get();
    }

    @Override public void onEnqueuing(long nanos, Object key) {
        if (Thread.currentThread() == uiThread && inputOnUi != null) {
            inputOnUi.enqueuing(nanos, key);
        }
    }

    @Override public void onWriteFinished(long nanos, Object key) {
        W03TerminalLatency.Trial active = trial;
        if (active != null) active.written(nanos, key);
    }

    @Override public void onModelAppended(long nanos, String chunk, long version) {
        W03TerminalLatency.Trial active = trial;
        if (active != null) active.appended(nanos, chunk, version);
    }

    @Override public boolean isTracingPresentation() { return trial != null; }

    @Override public void onModelPresented(long nanos, long version,
            TerminalScreenModel.Snapshot snapshot, int start, int end) {
        W03TerminalLatency.Trial active = trial;
        if (active != null) active.presented(nanos, version, marker ->
                W03TerminalLatency.visibleEcho(snapshot.text(), snapshot.cursorOffset, start, end, marker));
    }

    @Override public void onWriteSubmitted(long nanos, int bytes, int depth) {
        Counters active = counters;
        if (active != null) {
            active.submitted.incrementAndGet();
            active.maxDepth.accumulateAndGet(depth, Math::max);
        }
    }

    @Override public void onWriteCompleted(long nanos, int bytes, long duration) {
        Counters active = counters;
        if (active != null) active.completed.incrementAndGet();
    }

    @Override public void onWriteDropped(long nanos, int bytes, int depth) {
        Counters active = counters;
        if (active != null) {
            active.dropped.incrementAndGet();
            active.maxDepth.accumulateAndGet(depth, Math::max);
        }
    }

    @Override public void onQueueFull() {
        Counters active = counters;
        if (active != null) active.saturated.incrementAndGet();
    }

    @Override public void onPumpChunkAppended(long nanos, int chars) {
        Counters active = counters;
        if (active != null) {
            active.pumpChunks.incrementAndGet();
            active.pumpChars.addAndGet(chars);
        }
    }
}
