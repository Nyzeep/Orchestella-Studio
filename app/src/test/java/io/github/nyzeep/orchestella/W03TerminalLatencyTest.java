package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

public class W03TerminalLatencyTest {
    private static final long MS = 1_000_000;

    @Test
    public void splitEchoAndFirstDrawAreMatchedToTheMeasuredWrite() {
        W03TerminalLatency.Trial trial = new W03TerminalLatency.Trial("[w03_42]");
        Object measured = new Object();
        trial.enqueuing(MS, measured);
        trial.written(2 * MS, new Object());
        trial.appended(3 * MS, "unrelated prompt", 3);
        trial.appended(4 * MS, "noise [w03_", 4);
        trial.presented(5 * MS, 4, marker -> true);
        trial.written(6 * MS, measured);
        trial.appended(7 * MS, "42]\r\n", 7);
        trial.presented(8 * MS, 6, marker -> true);
        assertFalse(trial.complete());
        trial.presented(9 * MS, 7, marker -> true);
        trial.presented(10 * MS, 8, marker -> true);
        assertTrue(trial.complete());

        W03TerminalLatency.Summary result = W03TerminalLatency.summarize(List.of(trial));
        assertEquals(5, result.submitToWrite().p50Ms(), 0);
        assertEquals(1, result.writeToEcho().p50Ms(), 0);
        assertEquals(2, result.echoToPresent().p50Ms(), 0);
        assertEquals(8, result.submitToPresent().p50Ms(), 0);
    }

    @Test
    public void writeAndEchoCanOverlapWithoutInventingAPositiveInterval() {
        W03TerminalLatency.Trial overlap = new W03TerminalLatency.Trial("echo");
        Object key = new Object();
        overlap.enqueuing(MS, key);
        overlap.appended(2 * MS, "echo", 1);
        overlap.written(3 * MS, key);
        overlap.presented(4 * MS, 1, marker -> true);
        W03TerminalLatency.Trial missingDraw = new W03TerminalLatency.Trial("done");

        W03TerminalLatency.Summary result = W03TerminalLatency.summarize(List.of(overlap, missingDraw));
        assertEquals(1, result.writeEchoOverlaps());
        assertEquals(1, result.incomplete());
        assertEquals(0, result.writeToEcho().count());
        assertNull(result.writeToEcho().p99Ms());
        assertEquals(3, result.submitToPresent().p99Ms(), 0);
    }

    @Test
    public void markerWithRepeatedPrefixSurvivesChunkBoundaries() {
        W03TerminalLatency.EchoMarker marker = new W03TerminalLatency.EchoMarker("aabaa");
        assertFalse(marker.accept("noise aaa"));
        assertFalse(marker.accept("ba"));
        assertTrue(marker.accept("a tail"));
    }

    @Test
    public void drawCallbackCanArriveBeforeTheAppendCallback() {
        W03TerminalLatency.Trial trial = new W03TerminalLatency.Trial("marker");
        Object write = new Object();
        trial.enqueuing(MS, write);
        trial.written(2 * MS, write);
        trial.presented(3 * MS, 4, marker -> true);
        trial.presented(5 * MS, 5, marker -> true);
        assertFalse(trial.complete());
        trial.appended(4 * MS, "marker", 5);

        assertTrue(trial.complete());
        assertEquals(1, W03TerminalLatency.summarize(List.of(trial)).echoToPresent().p95Ms(), 0);
    }

    @Test
    public void skipsDrawsWhoseViewportClipsTheEcho() {
        W03TerminalLatency.Trial trial = new W03TerminalLatency.Trial("marker");
        Object write = new Object();
        trial.enqueuing(MS, write);
        trial.written(2 * MS, write);
        trial.appended(3 * MS, "marker", 7);
        String screen = "history\nmar\nker\n";
        trial.presented(4 * MS, 7, marker -> W03TerminalLatency.visibleEcho(screen, 15, 0, 8, marker));
        assertFalse(trial.complete());
        trial.presented(8 * MS, 7, marker -> W03TerminalLatency.visibleEcho(screen, 15, 8, 15, marker));
        assertTrue(trial.complete());
        assertEquals(5, W03TerminalLatency.summarize(List.of(trial)).echoToPresent().p99Ms(), 0);
    }

    @Test
    public void nearestRankPreservesTailAndEmptySampleSet() {
        W03TerminalLatency.Quantiles quantiles = W03TerminalLatency.quantiles(
                List.of(99 * MS, MS, 5 * MS, 4 * MS));
        assertEquals(4, quantiles.count());
        assertEquals(4, quantiles.p50Ms(), 0);
        assertEquals(99, quantiles.p95Ms(), 0);
        assertEquals(99, quantiles.p99Ms(), 0);
        assertNull(W03TerminalLatency.quantiles(List.of()).p50Ms());
    }

    @Test
    public void evictsPreEchoDrawsDuringLongCommandsWithoutLosingPostEchoDraw() {
        W03TerminalLatency.Trial trial = new W03TerminalLatency.Trial("marker");
        Object write = new Object();
        trial.enqueuing(MS, write);
        trial.written(2 * MS, write);
        for (int i = 1; i <= 250; i++) {
            trial.presented((2L + i) * MS, i, marker -> true);
        }
        assertFalse(trial.complete());
        trial.appended(253 * MS, "marker", 251);
        trial.presented(255 * MS, 251, marker -> true);

        assertTrue(trial.complete());
        W03TerminalLatency.Summary result = W03TerminalLatency.summarize(List.of(trial));
        assertEquals(0, result.incomplete());
        assertEquals(2, result.echoToPresent().p50Ms(), 0);
        assertEquals(254, result.submitToPresent().p50Ms(), 0);
    }

    @Test
    public void stillMarksLostDrawsWhenPostEchoDrawsOverflow() {
        W03TerminalLatency.Trial trial = new W03TerminalLatency.Trial("marker");
        Object write = new Object();
        trial.enqueuing(MS, write);
        trial.written(2 * MS, write);
        trial.appended(3 * MS, "marker", 7);
        for (int i = 0; i < 129; i++) {
            trial.presented((4L + i) * MS, 7 + i, marker -> false);
        }
        trial.presented(200 * MS, 200, marker -> true);

        assertFalse(trial.complete());
    }
}
