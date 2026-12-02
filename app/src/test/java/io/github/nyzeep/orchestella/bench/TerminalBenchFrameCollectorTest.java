package io.github.nyzeep.orchestella.bench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

public final class TerminalBenchFrameCollectorTest {
    @Test public void closesByFrameTimeAfterDelayedReportsReachTheListener() {
        AtomicLong clock = new AtomicLong(100_000_000L);
        TerminalBenchActivity.FrameCollector collector =
                new TerminalBenchActivity.FrameCollector(clock::get);
        collector.begin(60f);
        collector.record(99_999_999L, 90_000_000L, 0, 0, 9);
        collector.record(100_000_000L, 10_000_000L, 0, 0, 5);

        clock.set(160_000_000L);
        collector.closeWindow();
        collector.record(130_000_000L, 11_000_000L, 0, 0, 2);
        assertFalse(collector.isDrained());

        collector.record(160_000_000L, 80_000_000L, 0, 0, 7);
        assertTrue(collector.isDrained());
        TerminalBenchActivity.FrameCollector.Summary summary = collector.summarize();
        assertEquals(2, summary.frames);
        assertEquals(2, summary.dropped);
        assertEquals(11.0, summary.maxMs, 0.0);
    }

    @Test public void measuresTheDisplayBudgetAndBreaksStreaksAtUnobservedFrames() {
        AtomicLong clock = new AtomicLong(100_000_000L);
        TerminalBenchActivity.FrameCollector collector =
                new TerminalBenchActivity.FrameCollector(clock::get);
        collector.begin(50f);
        collector.record(100_000_000L, 25_000_000L, 0, 0, 0);
        collector.record(120_000_000L, 21_000_000L, 0, 0, 0);
        collector.record(140_000_000L, 42_000_000L, 4_000_000L, 3_000_000L, 1);
        collector.record(160_000_000L, 20_000_000L, 0, 0, 0);
        collector.record(180_000_000L, 23_000_000L, 0, 0, 0);
        collector.record(200_000_000L, -1L, -1L, -1L, 0);
        collector.record(220_000_000L, 27_000_000L, 0, 0, 0);
        collector.record(240_000_000L, 30_000_000L, 0, 0, 0);
        clock.set(260_000_000L);
        collector.closeWindow();
        collector.record(260_000_000L, 20_000_000L, 0, 0, 0);

        TerminalBenchActivity.FrameCollector.Summary summary = collector.summarize();
        assertEquals(7, summary.frames);
        assertEquals(1, summary.jankyFrames);
        assertEquals(1, summary.dropped);
        assertEquals(20.0, summary.frameBudgetMs, 0.0);
        assertEquals(6.0 / 7.0, summary.jankyRatio, 1.0e-12);
        assertEquals(2, summary.maxConsecutiveJanky);
        assertEquals(25.0, summary.p50Ms, 0.0);
        assertEquals(42.0, summary.p95Ms, 0.0);
        assertEquals(4.0, summary.drawP95Ms, 0.0);
        assertEquals(3.0, summary.layoutP95Ms, 0.0);
    }
}
