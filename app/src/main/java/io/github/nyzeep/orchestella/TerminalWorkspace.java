package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.PersistentTerminalSessionPool.SessionHolder;
import io.github.nyzeep.orchestella.terminal.MultiTerminalSessionManager;
import io.github.nyzeep.orchestella.terminal.TerminalSessionInstance;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Tabs belong to one launch's owner, not to an Activity or an instance-id
 * singleton. Each PTY has exactly one continuously running VT parser, bounded
 * writer and history. A re-launch with the same id cannot adopt its old PTYs.
 */
final class TerminalWorkspace implements AutoCloseable {
    final MultiTerminalSessionManager tabs = new MultiTerminalSessionManager();
    private final SessionHolder owner;
    private final Map<TerminalSessionInstance, SessionHolder> sessions = new IdentityHashMap<>();
    private boolean closed;

    TerminalWorkspace(SessionHolder owner) {
        this.owner = owner;
        bind(tabs.createSession(owner.instanceId(), "终端 1"), owner);
    }

    private void bind(TerminalSessionInstance tab, SessionHolder holder) {
        tab.bindScreenModel(holder.getScreenModel());
        sessions.put(tab, holder);
    }

    synchronized SessionHolder resolve(TerminalSessionInstance tab) {
        return sessions.get(tab);
    }

    synchronized boolean canOpen() {
        if (closed || !owner.hasOwner() || sessions.size() >= MultiTerminalSessionManager.DEFAULT_MAX_SESSIONS) {
            return false;
        }
        TerminalPtyHub hub = owner.rawSession().secondaryTerminals();
        return hub != null && hub.available();
    }

    /** Commit a previously acknowledged private PTY, or give it back. */
    synchronized TerminalSessionInstance adopt(ExecutionSession pty) {
        if (pty == null || pty == owner.rawSession()) return null;
        if (closed || !owner.hasOwner() || sessions.size() >= MultiTerminalSessionManager.DEFAULT_MAX_SESSIONS) {
            pty.close();
            return null;
        }
        SessionHolder holder = new SessionHolder(owner.instanceId(), pty);
        TerminalSessionInstance tab = tabs.createSession(owner.instanceId(), null);
        bind(tab, holder);
        tabs.switchActiveSession(owner.instanceId(), tab.getSessionId());
        return tab;
    }

    synchronized boolean closeTab(TerminalSessionInstance tab) {
        SessionHolder child = resolve(tab);
        if (child == null || child == owner) return false;
        sessions.remove(tab);
        tabs.closeSession(owner.instanceId(), tab.getSessionId());
        child.close(); // CLOSE frame, never the VM owner's close()
        return true;
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        for (SessionHolder child : sessions.values()) if (child != owner) child.close();
        sessions.clear();
        tabs.closeAllSessions(owner.instanceId());
    }
}
