package io.github.nyzeep.orchestella;

/** The unobscured viewport used by the QA driver's taps and vertical gestures. */
record W0204ScrollGeometry(int left, int top, int right, int bottom) {
    enum Position { VISIBLE, ABOVE_TOP, BELOW_BOTTOM, MISSING }

    enum Move { FORWARD, NUDGE_FORWARD, NUDGE_BACK, STOP }

    record Swipe(int x, int startY, int endY) {
    }

    W0204ScrollGeometry within(int containerLeft, int containerTop, int containerRight, int containerBottom) {
        return new W0204ScrollGeometry(
                Math.max(left, containerLeft), Math.max(top, containerTop),
                Math.min(right, containerRight), Math.min(bottom, containerBottom));
    }

    Position positionOf(int nodeLeft, int nodeTop, int nodeRight, int nodeBottom) {
        if (left >= right || top >= bottom || nodeLeft >= nodeRight || nodeTop >= nodeBottom) {
            return Position.MISSING;
        }
        int x = nodeLeft + (nodeRight - nodeLeft) / 2;
        if (x < left || x >= right) {
            return Position.MISSING;
        }
        int y = nodeTop + (nodeBottom - nodeTop) / 2;
        if (y < top) {
            return Position.ABOVE_TOP;
        }
        return y >= bottom ? Position.BELOW_BOTTOM : Position.VISIBLE;
    }

    Swipe swipe(Move move) {
        int height = bottom - top;
        if (left >= right || height < 2) {
            return null;
        }
        int x = left + (right - left) / 2;
        Swipe planned = switch (move) {
            case FORWARD -> new Swipe(x, top + height * 72 / 100, top + height * 36 / 100);
            case NUDGE_FORWARD -> new Swipe(x, top + height * 60 / 100, top + height * 46 / 100);
            case NUDGE_BACK -> new Swipe(x, top + height * 46 / 100, top + height * 56 / 100);
            case STOP -> null;
        };
        return planned == null || planned.startY() == planned.endY() ? null : planned;
    }

    /** Limits how far the driver searches and recovers a target that crossed the header. */
    static final class Search {
        private static final int MAX_ROLLBACKS = 2;

        private final int maxForwardSteps;
        private int forwardSteps;
        private int rollbacks;
        private boolean targetSeen;
        private boolean boundaryReported;
        private Move lastMove = Move.STOP;

        Search(int maxForwardSteps) {
            this.maxForwardSteps = maxForwardSteps;
        }

        Move next(Position position, boolean previousReportedBoundary) {
            boolean unseenTargetMissing = position == Position.MISSING && !targetSeen;
            if (unseenTargetMissing && lastMove == Move.NUDGE_BACK) {
                return Move.STOP;
            }
            boolean recover = position == Position.ABOVE_TOP || (targetSeen && position == Position.MISSING);
            targetSeen |= position != Position.MISSING;
            boolean sameDirection = recover == (lastMove == Move.NUDGE_BACK);
            boolean atBoundary = previousReportedBoundary && sameDirection;
            // Lazy lists can report the final item while it is still partly clipped.
            boolean confirmedBoundary = atBoundary && boundaryReported;
            boundaryReported = atBoundary;
            if (recover) {
                if (rollbacks >= MAX_ROLLBACKS || confirmedBoundary) {
                    return Move.STOP;
                }
            } else if (forwardSteps >= maxForwardSteps || confirmedBoundary) {
                if (!unseenTargetMissing || forwardSteps == 0) {
                    return Move.STOP;
                }
                // Start fresh boundary detection for the reverse gesture.
                boundaryReported = false;
            } else {
                forwardSteps++;
                // A visible card marker can still have its action below the fold.
                lastMove = position == Position.MISSING && rollbacks == 0 && !atBoundary
                        ? Move.FORWARD : Move.NUDGE_FORWARD;
                return lastMove;
            }
            rollbacks++;
            lastMove = Move.NUDGE_BACK;
            return lastMove;
        }
    }
}
