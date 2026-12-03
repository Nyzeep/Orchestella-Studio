package io.github.nyzeep.orchestella;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/** Samples only the marked guest output and the first draw that included its model version. */
final class W03TerminalLatency {
    private W03TerminalLatency() {}

    record Quantiles(int count, Double p50Ms, Double p95Ms, Double p99Ms) {}

    record Summary(Quantiles submitToWrite, Quantiles writeToEcho, Quantiles echoToPresent,
                   Quantiles submitToPresent, int incomplete, int writeEchoOverlaps) {}

    private record ModelEvent(long nanos, long version) {}

    private record Draw(long nanos, long version, Predicate<String> visibleEcho) {}

    // One in-flight stimulus per PTY. Submit and draw run on the UI thread, while
    // the writer and the pump each publish their own result without waiting for it.
    static final class Trial {
        private static final int MAX_PENDING_DRAWS = 128;
        private final EchoMarker marker;
        private final Object drawLock = new Object();
        private final ArrayDeque<Draw> draws = new ArrayDeque<>(MAX_PENDING_DRAWS);
        private long submitted;
        private volatile Object writeKey;
        private volatile long written = -1;
        private volatile ModelEvent echo;
        private volatile long presented = -1;
        private volatile boolean lostDraws;

        Trial(String marker) {
            this.marker = new EchoMarker(marker);
        }

        void enqueuing(long nanos, Object key) {
            submitted = nanos;
            writeKey = key;
        }

        void written(long nanos, Object key) {
            if (key == writeKey) written = nanos;
        }

        void appended(long nanos, String chunk, long version) {
            if (writeKey != null && echo == null && marker.accept(chunk)) {
                echo = new ModelEvent(nanos, version);
            }
        }

        void presented(long nanos, long version, Predicate<String> visibleEcho) {
            if (writeKey == null || presented >= 0 || lostDraws) return;
            ModelEvent appended = echo;
            synchronized (drawLock) {
                if (presented >= 0 || lostDraws) return;
                if (draws.size() >= MAX_PENDING_DRAWS) {
                    if (appended == null) {
                        draws.pollFirst();
                    } else {
                        Draw oldest = draws.peekFirst();
                        if (oldest != null
                                && (oldest.version() < appended.version()
                                        || oldest.nanos() < appended.nanos())) {
                            draws.pollFirst();
                        } else {
                            lostDraws = true;
                            return;
                        }
                    }
                }
                draws.addLast(new Draw(nanos, version, visibleEcho));
            }
        }

        boolean complete() {
            return !lostDraws && written >= 0 && hasPresentation();
        }

        boolean hasWritten() { return written >= 0; }

        boolean hasEcho() { return echo != null; }

        boolean echoedBetween(long startNanos, long endNanos) {
            ModelEvent appended = echo;
            return appended != null && appended.nanos() >= startNanos && appended.nanos() <= endNanos;
        }

        boolean hasPresentation() {
            if (presented >= 0) return true;
            ModelEvent appended = echo;
            if (appended == null || lostDraws) return false;
            // The renderer can report before the pump's out-of-lock notification arrives.
            for (; ; ) {
                Draw draw;
                synchronized (drawLock) {
                    if (presented >= 0) return true;
                    if (lostDraws) return false;
                    draw = draws.pollFirst();
                }
                if (draw == null) return false;
                if (draw.version() >= appended.version() && draw.nanos() >= appended.nanos()
                        && draw.visibleEcho().test(marker.pattern)) {
                    presented = draw.nanos();
                    return true;
                }
            }
        }
    }

    static boolean visibleEcho(String text, int cursor, int firstOffset, int endOffset, String marker) {
        int from = Math.min(firstOffset, text.length());
        int end = Math.min(endOffset, text.length());
        if (from >= end) return false;
        if (marker.length() == 1) {
            // During raw typing only the newly echoed character adjacent to the cursor is relevant.
            int at = Math.min(cursor, text.length()) - 1;
            if (at >= 0 && text.charAt(at) == '\n') at--;
            return at >= from && at < end && text.charAt(at) == marker.charAt(0);
        }
        return text.substring(from, end).replace("\n", "").contains(marker);
    }

    /** Streaming match over decoded PTY chunks, with bounded work and no retained transcript. */
    static final class EchoMarker {
        private final String pattern;
        private final int[] fallback;
        private int matched;

        EchoMarker(String pattern) {
            if (pattern.isEmpty()) throw new IllegalArgumentException("empty echo marker");
            this.pattern = pattern;
            fallback = new int[pattern.length()];
            for (int i = 1, prefix = 0; i < pattern.length(); i++) {
                prefix = advance(prefix, pattern.charAt(i));
                fallback[i] = prefix;
            }
        }

        boolean accept(String chunk) {
            for (int i = 0; i < chunk.length(); i++) {
                matched = advance(matched, chunk.charAt(i));
                if (matched == pattern.length()) {
                    matched = fallback[matched - 1];
                    return true;
                }
            }
            return false;
        }

        private int advance(int prefix, char next) {
            while (prefix > 0 && next != pattern.charAt(prefix)) prefix = fallback[prefix - 1];
            return next == pattern.charAt(prefix) ? prefix + 1 : prefix;
        }
    }

    static Summary summarize(List<Trial> trials) {
        List<Long> submitToWrite = new ArrayList<>();
        List<Long> writeToEcho = new ArrayList<>();
        List<Long> echoToPresent = new ArrayList<>();
        List<Long> submitToPresent = new ArrayList<>();
        int incomplete = 0;
        int overlaps = 0;
        for (Trial trial : trials) {
            if (!trial.complete() || trial.written < trial.submitted
                    || trial.echo.nanos() < trial.submitted || trial.presented < trial.echo.nanos()) {
                incomplete++;
                continue;
            }
            submitToWrite.add(trial.written - trial.submitted);
            if (trial.echo.nanos() >= trial.written) writeToEcho.add(trial.echo.nanos() - trial.written);
            else overlaps++;
            echoToPresent.add(trial.presented - trial.echo.nanos());
            submitToPresent.add(trial.presented - trial.submitted);
        }
        return new Summary(quantiles(submitToWrite), quantiles(writeToEcho), quantiles(echoToPresent),
                quantiles(submitToPresent), incomplete, overlaps);
    }

    static Quantiles quantiles(List<Long> nanos) {
        if (nanos.isEmpty()) return new Quantiles(0, null, null, null);
        List<Long> sorted = new ArrayList<>(nanos);
        sorted.sort(null);
        return new Quantiles(sorted.size(), nearestRank(sorted, .50), nearestRank(sorted, .95),
                nearestRank(sorted, .99));
    }

    private static double nearestRank(List<Long> sorted, double percentile) {
        int index = (int) Math.ceil(percentile * sorted.size()) - 1;
        return sorted.get(index) / 1_000_000.0;
    }
}
