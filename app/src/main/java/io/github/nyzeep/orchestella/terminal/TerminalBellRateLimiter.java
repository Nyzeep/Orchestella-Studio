package io.github.nyzeep.orchestella.terminal;

/** Coalesces queued BEL feedback and spaces dispatches on a monotonic uptime clock. */
final class TerminalBellRateLimiter {
    private static final long MIN_INTERVAL_MILLIS = 250L;

    private long nextDispatchMillis;
    private long nextRetryMillis;
    private boolean pending;

    boolean trySchedule(long uptimeMillis) {
        if (pending || uptimeMillis < nextDispatchMillis || uptimeMillis < nextRetryMillis) return false;
        pending = true;
        return true;
    }

    void markDispatched(long uptimeMillis) {
        pending = false;
        nextDispatchMillis = uptimeMillis + MIN_INTERVAL_MILLIS;
    }

    // Cap main-thread checks when foreground or motion policy suppresses both channels.
    void markSuppressed(long uptimeMillis) {
        pending = false;
        nextRetryMillis = uptimeMillis + MIN_INTERVAL_MILLIS;
    }

    void clearSuppressionDelay() {
        nextRetryMillis = 0;
    }

    boolean cancelPending() {
        boolean wasPending = pending;
        pending = false;
        return wasPending;
    }
}
