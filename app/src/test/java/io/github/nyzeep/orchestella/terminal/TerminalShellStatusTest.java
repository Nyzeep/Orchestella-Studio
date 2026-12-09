package io.github.nyzeep.orchestella.terminal;

import static org.junit.Assert.*;
import org.junit.Test;

public class TerminalShellStatusTest {
    private final TerminalScreenModel screen = new TerminalScreenModel(80, 24);
    private void marker(String value) { screen.append("\033]133;"+value+"\007"); }
    private void start() { marker("A;orchestella=1"); marker("B"); marker("C"); }
    @Test public void trustsOnlyPairedBoundedNumericExitCodesAndNeverReusesOlderResults() {
        marker("D;0"); assertNull(screen.reportedShellStatus().exitCode());
        for(String code : new String[]{"0","23","255"}) {
            start(); assertTrue(screen.reportedShellStatus().executing());
            assertNull(screen.reportedShellStatus().exitCode());
            marker("D;"+code);
            assertFalse(screen.reportedShellStatus().executing());
            assertEquals(Integer.valueOf(code),screen.reportedShellStatus().exitCode());
        }
        for(String invalid : new String[]{"D","D;","D;-1","D;256","D;0;extra","D;１２","D;0000"}) {
            start(); marker(invalid); assertNull(screen.reportedShellStatus().exitCode());
        }
        start(); marker("A;orchestella=1"); assertNull(screen.reportedShellStatus().exitCode());
        marker("D;0"); assertNull(screen.reportedShellStatus().exitCode());
    }
    @Test public void alternateAndResetCannotBorrowOldStatusOrParseVisibleText() {
        start(); marker("D;9"); screen.append("\033[?1049h");
        assertNull(screen.reportedShellStatus().exitCode());
        screen.reset(); screen.append("133;D;0");
        assertNull(screen.reportedShellStatus().exitCode());
        assertFalse(screen.reportedShellStatus().executing());
    }
}
