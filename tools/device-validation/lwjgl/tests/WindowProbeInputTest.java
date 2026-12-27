// SPDX-License-Identifier: GPL-3.0-or-later
/** Test the probe state without a native library, compositor or device. */
public final class WindowProbeInputTest {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    private static void clickAndMove(WindowProbe.Input events) {
        events.left = events.right = events.scroll = events.relative = true;
    }

    public static void main(String[] args) {
        WindowProbe.Input events = new WindowProbe.Input();
        events.capture(true, 1, 1);
        check(!events.captured);
        events.focus(true);
        check(events.focusRegain == 0);
        events.capture(true, 1, 1);
        clickAndMove(events);
        events.leftDown = events.rightDown = events.up = true;
        events.focus(false);
        events.recordCursorRestore(true);
        check(!events.down && !events.up && !events.captured && !events.leftDown && !events.rightDown);
        check(!events.left && !events.right && !events.scroll && !events.relative);
        events.capture(true, 1, 1);
        check(!events.captured && events.recovery().equals("incomplete"));

        events.focus(true);
        events.focus(true);
        check(events.focusLoss == 1 && events.focusRegain == 1);
        events.capture(false, 1, 1);
        check(!events.captured && !events.down);
        events.capture(true, 2, 2);
        events.up = true;
        events.release(true);
        check(!events.complete() && events.recovery().equals("incomplete"));

        events = new WindowProbe.Input();
        events.focus(true);
        events.capture(true, 1, 1);
        clickAndMove(events);
        events.up = true;
        events.capture(true, 2, 2);
        check(!events.up && !events.left && !events.right && !events.scroll && !events.relative);
        events.focus(false);
        events.recordCursorRestore(true);
        events.focus(true);
        events.capture(true, 3, 3);
        clickAndMove(events);
        events.up = true;
        events.release(true);
        check(events.complete() && events.cursorRestored && events.recovery().equals("complete"));
        events.focus(false);
        events.recordCursorRestore(true);
        check(!events.released && !events.complete() && events.recovery().equals("incomplete"));

        // Focus lost during grab without cursor returning to NORMAL must fail recovery.
        events = new WindowProbe.Input();
        events.focus(true);
        events.capture(true, 1, 1);
        events.focus(false);
        events.recordCursorRestore(false);
        events.focus(true);
        events.capture(true, 2, 2);
        clickAndMove(events);
        events.up = true;
        events.release(true);
        check(events.complete() && !events.cursorRestored && events.recovery().equals("incomplete"));

        events = new WindowProbe.Input();
        events.focus(true);
        events.capture(true, 1, 1);
        clickAndMove(events);
        events.up = true;
        events.release(true);
        check(events.complete() && events.recovery().equals("unmeasured"));
        events.focus(false);
        events.recordCursorRestore(true);
        events.focus(true);
        events.capture(true, 2, 2);
        clickAndMove(events);
        events.up = true;
        events.release(true);
        check(events.complete() && events.recovery().equals("incomplete"));
    }
}
