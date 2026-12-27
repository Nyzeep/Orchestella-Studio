package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class W0211RunitTest {
    @Test public void onlyOneCurrentCompleteFrameCounts() {
        String command = W0211Runit.command("a12b");
        assertTrue(command.contains("id -un") && command.contains("id -u"));
        // QA acceptance gate is stricter than provisioning's non-root (uid > 0) check.
        assertTrue(command.contains("[ \"$(id -u)\" -ge 1000 ]"));
        assertTrue(command.contains("sudo -n sv status"));
        assertTrue(command.contains("orchdev") && command.indexOf("orchdev") < command.indexOf("sudo -n"));
        String echo = "orchdev$ " + command + "\r\nrunit\r\n";
        String frame = "ORC_a12b=runit,18,23,37\r\n";
        assertFalse(W0211Runit.valid(echo, "a12b"));
        assertTrue(W0211Runit.valid(echo + "\033[?2004l\033[32m" + frame + "\033[0m", "a12b"));
        assertFalse(W0211Runit.valid(frame, "b23c"));
        assertFalse(W0211Runit.valid(frame + frame, "a12b"));
        assertFalse(W0211Runit.valid(frame.replace("runit", "init"), "a12b"));
        for (String pid : new String[]{"18", "23", "37"}) {
            assertFalse(W0211Runit.valid(frame.replace(pid, "0"), "a12b"));
            assertFalse(W0211Runit.valid(frame.replace(pid, ""), "a12b"));
        }
    }
}
