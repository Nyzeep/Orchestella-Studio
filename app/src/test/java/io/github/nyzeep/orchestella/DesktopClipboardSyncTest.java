package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.clipboard.ClipboardBridgeManager;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import io.github.nyzeep.orchestella.runtime.contract.InputEvent;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.Before;
import org.junit.Test;

/**
 * W04·04 Slice C: Bidirectional desktop clipboard synchronization over DisplayChannel (RFB),
 * 256 KiB UTF-8 cap, SHA-256 anti-loop echo suppression, SettingsManager toggle, and
 * zero plaintext leakage in state/exception surfaces.
 */
public final class DesktopClipboardSyncTest {

    private FakeSystemClipboard systemClipboard;
    private FakeDisplayChannel displayChannel;
    private RecordingFallbackSender fallbackSender;
    private ClipboardBridgeManager manager;

    private static final class FakeSystemClipboard implements ClipboardBridgeManager.SystemClipboardSeam {
        String text;
        Runnable listener;
        boolean fireListenerSynchronously = true;
        boolean throwOnSetText = false;
        int setTextCalls = 0;

        @Override
        public void setText(String text) {
            setTextCalls++;
            if (throwOnSetText) {
                throw new IllegalStateException("clipboard service busy");
            }
            this.text = text;
            if (fireListenerSynchronously && listener != null) {
                listener.run();
            }
        }

        @Override
        public String getText() {
            return text;
        }

        @Override
        public void setListener(Runnable listener) {
            this.listener = listener;
        }

        @Override
        public void clearListener() {
            this.listener = null;
        }

        void simulateUserCopy(String newText) {
            this.text = newText;
            if (listener != null) {
                listener.run();
            }
        }

        void fireAsyncClipChanged() {
            if (listener != null) {
                listener.run();
            }
        }
    }

    private static final class FakeDisplayChannel implements DisplayChannel {
        final List<String> sentClipboardTexts = new ArrayList<>();
        final List<ClipboardListener> clipboardListeners = new CopyOnWriteArrayList<>();
        ConnectionState state = ConnectionState.CONNECTED;
        boolean acceptClipboardSend = true;
        boolean echoBackOnSend = false;

        @Override
        public ConnectionState state() {
            return state;
        }

        @Override
        public void addStateListener(StateListener listener) {}

        @Override
        public void removeStateListener(StateListener listener) {}

        @Override
        public void registerFrameListener(FrameListener listener) {}

        @Override
        public void unregisterFrameListener(FrameListener listener) {}

        @Override
        public boolean sendInputEvent(InputEvent event) {
            return state == ConnectionState.CONNECTED;
        }

        @Override
        public void registerClipboardListener(ClipboardListener listener) {
            if (listener != null && !clipboardListeners.contains(listener)) {
                clipboardListeners.add(listener);
            }
        }

        @Override
        public void unregisterClipboardListener(ClipboardListener listener) {
            clipboardListeners.remove(listener);
        }

        @Override
        public boolean sendClipboardText(String text) {
            if (state != ConnectionState.CONNECTED || !acceptClipboardSend) {
                return false;
            }
            sentClipboardTexts.add(text);
            if (echoBackOnSend) {
                simulateRemoteClipboard(text);
            }
            return true;
        }

        void simulateRemoteClipboard(String text) {
            for (ClipboardListener listener : clipboardListeners) {
                listener.onClipboardText(text);
            }
        }

        @Override
        public void close() {
            state = ConnectionState.DISCONNECTED;
        }
    }

    private static final class RecordingFallbackSender implements ClipboardBridgeManager.RemoteClipboardSender {
        final List<String> sentTexts = new ArrayList<>();

        @Override
        public boolean sendClipboardPut(String text) {
            sentTexts.add(text);
            return true;
        }
    }

    /** Minimal in-memory SharedPreferences fake for SettingsManager JVM tests. */
    private static final class InMemoryPrefs implements android.content.SharedPreferences {
        private final Map<String, Object> values = new HashMap<>();

        @Override public Map<String, ?> getAll() { return new HashMap<>(values); }
        @Override public String getString(String key, String defValue) {
            Object v = values.get(key);
            return v instanceof String ? (String) v : defValue;
        }
        @Override @SuppressWarnings("unchecked")
        public Set<String> getStringSet(String key, Set<String> defValues) {
            Object v = values.get(key);
            return v instanceof Set ? (Set<String>) v : defValues;
        }
        @Override public int getInt(String key, int defValue) {
            Object v = values.get(key);
            return v instanceof Integer ? (Integer) v : defValue;
        }
        @Override public long getLong(String key, long defValue) {
            Object v = values.get(key);
            return v instanceof Long ? (Long) v : defValue;
        }
        @Override public float getFloat(String key, float defValue) {
            Object v = values.get(key);
            return v instanceof Float ? (Float) v : defValue;
        }
        @Override public boolean getBoolean(String key, boolean defValue) {
            Object v = values.get(key);
            return v instanceof Boolean ? (Boolean) v : defValue;
        }
        @Override public boolean contains(String key) { return values.containsKey(key); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}

        @Override
        public Editor edit() {
            return new Editor() {
                private final Map<String, Object> pending = new HashMap<>();
                private final Set<String> removals = new HashSet<>();
                private boolean clearAll = false;

                @Override public Editor putString(String k, String v) { pending.put(k, v); return this; }
                @Override public Editor putStringSet(String k, Set<String> v) { pending.put(k, v); return this; }
                @Override public Editor putInt(String k, int v) { pending.put(k, v); return this; }
                @Override public Editor putLong(String k, long v) { pending.put(k, v); return this; }
                @Override public Editor putFloat(String k, float v) { pending.put(k, v); return this; }
                @Override public Editor putBoolean(String k, boolean v) { pending.put(k, v); return this; }
                @Override public Editor remove(String k) { removals.add(k); return this; }
                @Override public Editor clear() { clearAll = true; return this; }
                @Override public boolean commit() { apply(); return true; }
                @Override public void apply() {
                    if (clearAll) values.clear();
                    for (String r : removals) values.remove(r);
                    values.putAll(pending);
                }
            };
        }
    }

    @Before
    public void setUp() {
        systemClipboard = new FakeSystemClipboard();
        displayChannel = new FakeDisplayChannel();
        fallbackSender = new RecordingFallbackSender();
        manager = new ClipboardBridgeManager(systemClipboard, fallbackSender);
        manager.attachDisplayChannel(displayChannel);
        manager.onWindowFocusChanged(true);
    }

    @Test
    public void bidirectionalRfbClipboardSyncUsesDisplayChannelPrimaryPath() {
        // Android -> Wayland (RFB primary)
        systemClipboard.simulateUserCopy("你好 Wayland 剪贴板 🚀");
        assertEquals(1, displayChannel.sentClipboardTexts.size());
        assertEquals("你好 Wayland 剪贴板 🚀", displayChannel.sentClipboardTexts.get(0));
        assertEquals("RFB primary path handled it; Bridge fallback should not double-send",
                0, fallbackSender.sentTexts.size());

        // Wayland -> Android (via DisplayChannel.ClipboardListener)
        displayChannel.simulateRemoteClipboard("from-labwc-wl-copy");
        assertEquals("from-labwc-wl-copy", systemClipboard.getText());
        assertEquals("Remote clipboard update must not echo back to RFB",
                1, displayChannel.sentClipboardTexts.size());
    }

    @Test
    public void fallsBackToBridgeSenderWhenDisplayChannelRejectsOrDisconnects() {
        displayChannel.acceptClipboardSend = false;
        systemClipboard.simulateUserCopy("fallback payload");

        assertEquals(0, displayChannel.sentClipboardTexts.size());
        assertEquals(1, fallbackSender.sentTexts.size());
        assertEquals("fallback payload", fallbackSender.sentTexts.get(0));
    }

    @Test
    public void sha256AntiLoopBlocksBothSyncAndAsyncEchoesAndServerBounce() {
        // 1. Server immediately bounces back what client sent
        displayChannel.echoBackOnSend = true;
        systemClipboard.simulateUserCopy("no-ping-pong");
        assertEquals(1, displayChannel.sentClipboardTexts.size());
        assertEquals(0, systemClipboard.setTextCalls);

        // 2. Async Android clip-changed callback after remote write completes
        displayChannel.echoBackOnSend = false;
        systemClipboard.fireListenerSynchronously = false;
        displayChannel.simulateRemoteClipboard("remote-async-text");
        assertFalse("isApplyingRemote must be cleared immediately in finally", manager.isApplyingRemote());
        assertEquals("remote-async-text", systemClipboard.getText());

        // Android delivers OnPrimaryClipChanged asynchronously later
        systemClipboard.fireAsyncClipChanged();
        assertEquals("Async echo must be suppressed by SHA-256 lastSyncedHash",
                1, displayChannel.sentClipboardTexts.size());
        assertTrue(manager.getSuppressionCount() >= 1);

        // Next genuine user copy MUST NOT be swallowed
        systemClipboard.simulateUserCopy("next-user-copy");
        assertEquals(2, displayChannel.sentClipboardTexts.size());
        assertEquals("next-user-copy", displayChannel.sentClipboardTexts.get(1));
    }

    @Test
    public void isApplyingRemoteRecoversEvenWhenSystemClipboardThrows() {
        systemClipboard.throwOnSetText = true;
        try {
            displayChannel.simulateRemoteClipboard("boom");
        } catch (IllegalStateException expected) {
            // Expected from fake seam
        }
        assertFalse("finally block must clear isApplyingRemote even on exception",
                manager.isApplyingRemote());

        systemClipboard.throwOnSetText = false;
        systemClipboard.simulateUserCopy("still-works");
        assertEquals(1, displayChannel.sentClipboardTexts.size());
        assertEquals("still-works", displayChannel.sentClipboardTexts.get(0));
    }

    @Test
    public void enforces256KiBUtf8CapInBothDirectionsOverDisplayChannel() {
        byte[] exact = new byte[ClipboardBridgeManager.MAX_PAYLOAD_BYTES];
        Arrays.fill(exact, (byte) 'K');
        String exactStr = new String(exact, StandardCharsets.UTF_8);

        displayChannel.simulateRemoteClipboard(exactStr);
        assertEquals(exactStr, systemClipboard.getText());

        // 256 KiB + 1 byte rejected in both directions
        String oversized = exactStr + "!";
        displayChannel.simulateRemoteClipboard(oversized);
        assertEquals("Oversized remote payload must not overwrite local clipboard",
                exactStr, systemClipboard.getText());

        systemClipboard.simulateUserCopy(oversized);
        assertEquals("Oversized local payload must not be sent to RFB",
                0, displayChannel.sentClipboardTexts.size());
        assertTrue(manager.getDroppedPayloadCount() >= 2);
    }

    @Test
    public void disabledToggleBlocksBothDirectionsAndClipboardGet() {
        assertTrue(manager.isEnabled());
        manager.setEnabled(false);
        assertFalse(manager.isEnabled());

        systemClipboard.simulateUserCopy("secret-token-123");
        assertEquals(0, displayChannel.sentClipboardTexts.size());
        assertEquals(0, fallbackSender.sentTexts.size());

        displayChannel.simulateRemoteClipboard("remote-secret-456");
        assertEquals("secret-token-123", systemClipboard.getText());
        assertNull("onClipboardGet must return null when sync is disabled", manager.onClipboardGet());

        // Re-enabling resumes sync cleanly
        manager.setEnabled(true);
        displayChannel.simulateRemoteClipboard("re-enabled-text");
        assertEquals("re-enabled-text", systemClipboard.getText());
    }

    @Test
    public void detachDisplayChannelStopsReceivingRemoteUpdates() {
        assertEquals(1, displayChannel.clipboardListeners.size());
        manager.detachDisplayChannel();
        assertEquals(0, displayChannel.clipboardListeners.size());

        displayChannel.simulateRemoteClipboard("after-detach");
        assertNull(systemClipboard.getText());
    }

    @Test
    public void settingsManagerDesktopClipboardSyncDefaultsTrueAndPersistsToggle() {
        SettingsManager settings = new SettingsManager(new InMemoryPrefs());
        assertEquals("desktop_clipboard_sync", SettingsManager.KEY_DESKTOP_CLIPBOARD_SYNC);
        assertTrue("Desktop clipboard sync should default to enabled",
                settings.isDesktopClipboardSyncEnabled());

        settings.setDesktopClipboardSyncEnabled(false);
        assertFalse(settings.isDesktopClipboardSyncEnabled());

        settings.setDesktopClipboardSyncEnabled(true);
        assertTrue(settings.isDesktopClipboardSyncEnabled());
    }

    @Test
    public void failedRemoteFallbackRollsBackHashSoRetrySucceeds() {
        displayChannel.acceptClipboardSend = false;
        java.util.concurrent.atomic.AtomicBoolean acceptRemote = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.List<String> attempts = new ArrayList<>();
        ClipboardBridgeManager retrying = new ClipboardBridgeManager(
                systemClipboard,
                text -> {
                    attempts.add(text);
                    return acceptRemote.get();
                });
        retrying.attachDisplayChannel(displayChannel);
        retrying.onWindowFocusChanged(true);

        systemClipboard.simulateUserCopy("retry-me-shm");
        assertEquals(1, attempts.size());
        assertEquals("Failed remote fallback must roll back syncCount", 0, retrying.getSyncCount());

        acceptRemote.set(true);
        systemClipboard.simulateUserCopy("retry-me-shm");
        assertEquals("Rolled-back hash must allow retry of identical text", 2, attempts.size());
        assertEquals(1, retrying.getSyncCount());
    }

    @Test
    public void outboundExecutorDispatchesFallbackOffCallerThread() throws Exception {
        displayChannel.acceptClipboardSend = false;
        java.util.concurrent.ExecutorService bg = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "test-clipboard-bg");
            t.setDaemon(true);
            return t;
        });
        try {
            java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.atomic.AtomicReference<String> threadName = new java.util.concurrent.atomic.AtomicReference<>();
            ClipboardBridgeManager asyncManager = new ClipboardBridgeManager(
                    systemClipboard,
                    text -> {
                        threadName.set(Thread.currentThread().getName());
                        latch.countDown();
                        return true;
                    },
                    bg);
            asyncManager.attachDisplayChannel(displayChannel);
            asyncManager.onWindowFocusChanged(true);

            String callerThread = Thread.currentThread().getName();
            systemClipboard.simulateUserCopy("off-main-thread-payload");
            assertTrue("Background fallback send must complete", latch.await(3, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals("test-clipboard-bg", threadName.get());
            assertFalse("Fallback send must not execute on caller thread", callerThread.equals(threadName.get()));
        } finally {
            bg.shutdownNow();
        }
    }
}
