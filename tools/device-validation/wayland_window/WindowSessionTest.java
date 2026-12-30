// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.s2r04window;

import java.io.File;
import java.nio.file.Files;

import static io.github.nyzeep.orchestella.qa.s2r04window.WindowSession.Phase.*;

public final class WindowSessionTest {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    public static void main(String[] args) throws Exception {
        WindowSession s = new WindowSession();
        check(!s.ready() && !s.active() && !s.submitted(0));
        check(WindowSession.visibility(false, 800, 448, true) == PAUSED);
        check(WindowSession.visibility(true, 799, 448, true) == TOO_SMALL);
        check(WindowSession.visibility(true, 800, 447, true) == TOO_SMALL);
        check(s.transition(WindowSession.visibility(true, 800, 448, false), false) && !s.active());
        check(!s.transition(NO_HARDWARE, false) && !s.active());
        check(s.transition(WindowSession.visibility(true, 800, 448, true), false));
        int cold = s.epoch();
        check(s.active() && !s.ready() && s.scroll(1) == 0);
        check(s.transition(TOO_SMALL, false) && !s.submitted(cold));
        check(!s.transition(TOO_SMALL, false) && !s.active());
        check(s.transition(CONNECTING, false) && s.submitted(s.epoch()));
        check(!s.transition(CONNECTING, false) && s.ready());
        long first = s.beginInput(), second = s.beginInput();
        check(!s.ownsInput(first) && !s.endInput(first) && s.ownsInput(second));
        check(s.endInput(second) && !s.ownsInput(second));
        check(s.scroll(.25f) == 0 && s.scroll(.5f) == 0 && s.scroll(1.25f) == 2);
        check(s.scroll(-2.5f) == -2 && s.scroll(Float.NaN) == 0 && s.scroll(-.5f) == -1);
        check(s.scroll(Float.POSITIVE_INFINITY) == 0 && s.scroll(100f) == 8);
        check(s.scroll(.5f) == 0);
        for (WindowSession.Phase loss : new WindowSession.Phase[]{PAUSED, TOO_SMALL, CONNECTING}) {
            int ticket = s.epoch();
            long old = s.beginInput();
            check(s.transition(loss, true) && !s.ownsInput(old) && !s.submitted(ticket));
            if (loss != CONNECTING) check(s.transition(CONNECTING, false));
            check(s.submitted(s.epoch()) && !s.submitted(s.epoch()) && s.scroll(.5f) == 0);
            check(!s.endInput(old));
        }
        check(s.transition(CLOSED, false) && s.closed() && !s.active());
        check(!s.transition(CONNECTING, true) && !s.submitted(s.epoch()));

        File endpoint = new File("endpoint");
        byte[] key = new byte[32];
        check(!s.publish(endpoint, 1100, key));
        WindowSession old = new WindowSession();
        check(old.publish(endpoint, 1200, key));
        WindowSession fresh = new WindowSession();
        check(fresh.publish(endpoint, 1300, key));
        check(!old.publish(endpoint, 1400, key));
        check(old.retire(endpoint) && endpoint.exists());
        check(Files.readAllBytes(endpoint.toPath())[1] == '3');
        check(fresh.retire(endpoint) && !endpoint.exists());
    }
}
