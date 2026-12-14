package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** The one-parser invariant is per guest PTY, not per VM. */
public final class TerminalSessionSwitchBindingTest {
    private PersistentTerminalSessionPool.SessionHolder owner;

    @Before public void setUp() {
        owner = new PersistentTerminalSessionPool.SessionHolder("switch-vm", new EmptyExecutionSession());
    }

    @After public void tearDown() { owner.close(); }

    @Test public void backgroundTabsKeepTheirOwnCanonicalModelAndReattachAfterDetach() {
        var workspace = owner.workspace();
        var primary = workspace.tabs.getActiveSession(owner.instanceId());
        var second = workspace.adopt(new EmptyExecutionSession());
        assertSame(second, workspace.tabs.getActiveSession(owner.instanceId()));
        assertSame(owner.getScreenModel(), primary.getScreenModel());
        assertSame(workspace.resolve(second).getScreenModel(), second.getScreenModel());
        assertNotSame(primary.getScreenModel(), second.getScreenModel());
        primary.getScreenModel().append("primary-only\r\n");
        second.getScreenModel().append("second-only\r\n");
        assertTrue(workspace.tabs.switchActiveSession(owner.instanceId(), primary.getSessionId()));
        assertTrue(primary.getScreenModel().displaySnapshot().text().contains("primary-only"));
        assertFalse(primary.getScreenModel().displaySnapshot().text().contains("second-only"));
        assertFalse(second.getScreenModel().displaySnapshot().text().contains("primary-only"));
        assertSame(workspace, owner.workspace());
        assertTrue(second.getScreenModel().displaySnapshot().text().contains("second-only"));
    }

    @Test public void closeIsScopedAndCannotRetireThePrimary() {
        var workspace = owner.workspace();
        var primary = workspace.tabs.getPrimarySession(owner.instanceId());
        var second = workspace.adopt(new EmptyExecutionSession());
        var third = workspace.adopt(new EmptyExecutionSession());
        var child = workspace.resolve(second);
        assertFalse(workspace.closeTab(primary));
        assertTrue(workspace.closeTab(second));
        assertFalse(workspace.closeTab(second));
        assertFalse(child.hasOwner());
        assertTrue(workspace.resolve(third).hasOwner());
        assertSame(third, workspace.tabs.getActiveSession(owner.instanceId()));
        assertTrue(workspace.closeTab(third));
        assertSame(primary, workspace.tabs.getActiveSession(owner.instanceId()));
        assertTrue(owner.hasOwner());
    }

    @Test public void stoppedLaunchCannotAdoptOrLeakIntoANewLaunchWithTheSameId() {
        var old = owner.workspace();
        var tab = old.adopt(new EmptyExecutionSession());
        var holder = old.resolve(tab);
        owner.close();
        assertFalse(holder.hasOwner());
        assertNull(owner.workspace());
        assertNull(old.adopt(new EmptyExecutionSession()));
        owner = new PersistentTerminalSessionPool.SessionHolder("switch-vm", new EmptyExecutionSession());
        var current = owner.workspace();
        assertNull(current.resolve(tab));
        assertFalse(current.closeTab(tab));
        assertEquals(1, current.tabs.getSessionCount(owner.instanceId()));
        assertFalse(current.canOpen());
        assertNull(current.adopt(owner.rawSession()));
    }

    /** Minimal live-pipe session: both streams stay open, nothing ever flows. */
    private static final class EmptyExecutionSession implements ExecutionSession {
        private final OutputStream input = new ByteArrayOutputStream();

        @Override public int waitFor() { return 0; }
        @Override public OutputStream terminalInput() { return input; }
        @Override public InputStream terminalOutput() { return new ByteArrayInputStream(new byte[0]); }
        @Override public OutputStream controlInput() { return new ByteArrayOutputStream(); }
        @Override public InputStream controlOutput() { return new ByteArrayInputStream(new byte[0]); }
        @Override public void close() { }
    }
}
