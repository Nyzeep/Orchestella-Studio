package io.github.nyzeep.orchestella.terminal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class TerminalBellRateLimiterTest {
    @Test public void oneHundredBellsWithinOneHundredMillisDeliverOneFeedback() {
        TerminalBellRateLimiter limiter = new TerminalBellRateLimiter();
        int deliveries = 0;
        for (int millis = 0; millis < 100; millis++) {
            if (limiter.trySchedule(millis)) {
                limiter.markDispatched(millis);
                deliveries++;
            }
        }
        assertEquals(1, deliveries);
        assertFalse(limiter.trySchedule(249));
        assertTrue(limiter.trySchedule(250));
    }

    @Test public void busyUiQueuesOneBellAndSpacingStartsAtDispatch() {
        TerminalBellRateLimiter limiter = new TerminalBellRateLimiter();
        assertTrue(limiter.trySchedule(0));
        assertFalse(limiter.trySchedule(2000));
        limiter.markDispatched(2000);
        assertFalse(limiter.trySchedule(2249));
        assertTrue(limiter.trySchedule(2250));
    }

    @Test public void droppingAnUndeliveredBellDoesNotConsumeTheInterval() {
        TerminalBellRateLimiter limiter = new TerminalBellRateLimiter();
        assertTrue(limiter.trySchedule(0));
        assertTrue(limiter.cancelPending());
        assertFalse(limiter.cancelPending());
        assertTrue(limiter.trySchedule(1));
    }
}
