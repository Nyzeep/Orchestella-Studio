package io.github.nyzeep.orchestella.clipboard;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import io.github.nyzeep.orchestella.runtime.contract.BridgeClient;
import io.github.nyzeep.orchestella.runtime.contract.BridgeControl;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Android host bi-directional clipboard synchronization bridge with echo suppression state machine.
 *
 * <p>Conforms to ADR-0018 and Ticket 46:
 * <ul>
 *   <li><b>Foreground Focus-Driven</b>: Listens to system clipboard only when the window has focus;
 *       automatically unregisters upon losing focus or app backgrounding (mitigating Android 14/15/16 restrictions);</li>
 *   <li><b>Echo Suppression State Machine</b>: Tracks SHA-256 digests of synchronized text payloads and marks
 *       {@code isApplyingRemote = true} during remote injection to 100% eliminate ping-pong loops;</li>
 *   <li><b>Payload Guard</b>: Enforces strict 256KB (262,144 bytes) UTF-8 ceiling, rejecting oversized payloads;</li>
 *   <li><b>Decoupled Seams</b>: Pure JVM testable via {@link SystemClipboardSeam} and {@link RemoteClipboardSender}.</li>
 * </ul>
 */
public class ClipboardBridgeManager implements BridgeControl.Clipboard {

    public static final int MAX_PAYLOAD_BYTES = BridgeControl.MAX_CLIPBOARD_PAYLOAD_BYTES;

    /** Seam interface abstracting Android system clipboard operations. */
    public interface SystemClipboardSeam {
        void setText(String text);
        String getText();
        void setListener(Runnable listener);
        void clearListener();
    }

    /** Seam interface for dispatching clipboard content to the guest Bridge. */
    @FunctionalInterface
    public interface RemoteClipboardSender {
        boolean sendClipboardPut(String text);
    }

    private SystemClipboardSeam systemClipboard;
    private final RemoteClipboardSender remoteSender;
    private final ExecutorService outboundExecutor;
    private final boolean ownsOutboundExecutor;
    private DisplayChannel displayChannel;
    private final DisplayChannel.ClipboardListener displayChannelListener = this::onDisplayChannelClipboardText;

    private volatile boolean enabled = true;
    private boolean isWindowFocused = false;
    private boolean isApplyingRemote = false;
    private boolean isListenerRegistered = false;

    private String lastHostHash = null;
    private String lastRemoteHash = null;
    private String lastSyncedHash = null;

    private int suppressionCount = 0;
    private int syncCount = 0;
    private int droppedPayloadCount = 0;

    /**
     * Constructs a manager with explicitly injected seams (pure JVM test friendly, synchronous dispatch).
     */
    public ClipboardBridgeManager(SystemClipboardSeam systemClipboard, RemoteClipboardSender remoteSender) {
        this(systemClipboard, remoteSender, null, false);
    }

    /**
     * Constructs a manager with explicitly injected seams and an executor for off-main-thread
     * outbound bridge delivery.
     */
    public ClipboardBridgeManager(
            SystemClipboardSeam systemClipboard,
            RemoteClipboardSender remoteSender,
            ExecutorService outboundExecutor) {
        this(systemClipboard, remoteSender, outboundExecutor, false);
    }

    private ClipboardBridgeManager(
            SystemClipboardSeam systemClipboard,
            RemoteClipboardSender remoteSender,
            ExecutorService outboundExecutor,
            boolean ownsOutboundExecutor) {
        this.systemClipboard = systemClipboard;
        this.remoteSender = Objects.requireNonNull(remoteSender, "remoteSender");
        this.outboundExecutor = outboundExecutor;
        this.ownsOutboundExecutor = ownsOutboundExecutor;
    }

    static ExecutorService createDefaultOutboundExecutor() {
        return Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "orchestella-clipboard-io");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Constructs a manager with an Android Context and strategy-neutral BridgeClient.
     * Outbound bridge socket I/O runs on an internal daemon executor so UI focus/clip callbacks
     * never perform blocking network I/O on the Android main thread.
     */
    public ClipboardBridgeManager(Context context, BridgeClient bridgeClient) {
        this(
                new AndroidSystemClipboard(Objects.requireNonNull(context, "context")),
                text -> {
                    try {
                        BridgeClient.Result res = Objects.requireNonNull(bridgeClient, "bridgeClient")
                                .clipboardPut(text);
                        return res != null && res.accepted();
                    } catch (IOException e) {
                        return false;
                    }
                },
                createDefaultOutboundExecutor(),
                true);
    }

    /**
     * Enables or disables bidirectional clipboard sync (both host->guest and guest->host).
     */
    public synchronized void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /** Returns true when bidirectional clipboard sync is enabled. */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * Binds a strategy-neutral {@link DisplayChannel} (RFB ServerCutText/ClientCutText primary path)
     * so remote clipboard updates flow through the same 256 KiB cap and SHA-256 anti-loop filter.
     */
    public synchronized void attachDisplayChannel(DisplayChannel channel) {
        detachDisplayChannel();
        if (channel != null) {
            this.displayChannel = channel;
            channel.registerClipboardListener(displayChannelListener);
        }
    }

    /** Unregisters from any attached {@link DisplayChannel}. */
    public synchronized void detachDisplayChannel() {
        if (this.displayChannel != null) {
            this.displayChannel.unregisterClipboardListener(displayChannelListener);
            this.displayChannel = null;
        }
    }

    private void onDisplayChannelClipboardText(String text) {
        onClipboardPut(text);
    }

    /**
     * Attaches an Android context to this clipboard bridge manager.
     */
    public synchronized void attach(Context context) {
        if (context == null) {
            return;
        }
        unregisterListenerInternal();
        this.systemClipboard = new AndroidSystemClipboard(context);
        if (isWindowFocused) {
            registerListenerInternal();
        }
    }

    /**
     * Detaches this manager and releases clipboard and display-channel listeners.
     */
    public synchronized void detach() {
        unregisterListenerInternal();
        detachDisplayChannel();
        if (ownsOutboundExecutor && outboundExecutor != null) {
            outboundExecutor.shutdownNow();
        }
    }

    /**
     * Handles window focus changes from the host Activity.
     *
     * @param hasFocus true when foreground window acquires focus, false when lost or backgrounded
     */
    public void onWindowFocusChanged(boolean hasFocus) {
        synchronized (this) {
            this.isWindowFocused = hasFocus;
            if (hasFocus) {
                registerListenerInternal();
            } else {
                unregisterListenerInternal();
                return;
            }
        }
        // Probe local clipboard immediately on gaining focus
        checkAndSyncLocalClip();
    }

    private void registerListenerInternal() {
        if (systemClipboard != null && !isListenerRegistered) {
            systemClipboard.setListener(this::onSystemClipChanged);
            isListenerRegistered = true;
        }
    }

    private void unregisterListenerInternal() {
        if (systemClipboard != null && isListenerRegistered) {
            systemClipboard.clearListener();
            isListenerRegistered = false;
        }
    }

    /**
     * Invoked when the local Android primary clip changes.
     */
    public void onSystemClipChanged() {
        synchronized (this) {
            if (!enabled) {
                return;
            }
            if (isApplyingRemote) {
                // Echo suppression: synchronous local listener triggered by our own remote write
                suppressionCount++;
                return;
            }
        }
        checkAndSyncLocalClip();
    }

    private void checkAndSyncLocalClip() {
        final String localText;
        final String hash;
        final String previousHostHash;
        final String previousSyncedHash;
        final DisplayChannel channelSnapshot;
        synchronized (this) {
            if (!enabled || systemClipboard == null) {
                return;
            }
            localText = systemClipboard.getText();
            if (localText == null || localText.isEmpty()) {
                return;
            }
            byte[] utf8Bytes = localText.getBytes(StandardCharsets.UTF_8);
            if (utf8Bytes.length > MAX_PAYLOAD_BYTES) {
                droppedPayloadCount++;
                return;
            }
            hash = computeSha256(localText);
            if (hash.equals(lastSyncedHash)) {
                // Echo suppression: duplicate local copy or asynchronous echo of remote write
                suppressionCount++;
                return;
            }
            previousHostHash = lastHostHash;
            previousSyncedHash = lastSyncedHash;
            // Optimistically commit before dispatch so synchronous server bounces are suppressed.
            lastHostHash = hash;
            lastSyncedHash = hash;
            syncCount++;
            channelSnapshot = this.displayChannel;
        }
        // Dispatch outbound outside the lock to prevent lock-inversion with remote echo callbacks.
        boolean sent = false;
        boolean asyncPending = false;
        try {
            if (channelSnapshot != null && channelSnapshot.isConnected()) {
                sent = channelSnapshot.sendClipboardText(localText);
            }
            if (!sent && remoteSender != null) {
                if (outboundExecutor != null) {
                    try {
                        outboundExecutor.execute(() -> {
                            boolean remoteSent = false;
                            try {
                                remoteSent = remoteSender.sendClipboardPut(localText);
                            } finally {
                                if (!remoteSent) {
                                    rollbackOptimisticSync(hash, previousHostHash, previousSyncedHash);
                                }
                            }
                        });
                        asyncPending = true;
                    } catch (RejectedExecutionException rejected) {
                        sent = false;
                    }
                } else {
                    sent = remoteSender.sendClipboardPut(localText);
                }
            }
        } finally {
            if (!sent && !asyncPending) {
                rollbackOptimisticSync(hash, previousHostHash, previousSyncedHash);
            }
        }
    }

    private synchronized void rollbackOptimisticSync(
            String hash, String previousHostHash, String previousSyncedHash) {
        if (hash.equals(lastSyncedHash)) {
            lastHostHash = previousHostHash;
            lastSyncedHash = previousSyncedHash;
            syncCount = Math.max(0, syncCount - 1);
        }
    }

    /**
     * BridgeControl.Clipboard implementation: handles incoming remote clipboard text from Guest.
     *
     * @param text remote clipboard text
     * @return true if accepted and applied, false otherwise
     */
    @Override
    public synchronized boolean onClipboardPut(String text) {
        if (!enabled || text == null) {
            return false;
        }
        byte[] utf8Bytes = text.getBytes(StandardCharsets.UTF_8);
        if (utf8Bytes.length > MAX_PAYLOAD_BYTES) {
            droppedPayloadCount++;
            return false;
        }
        String hash = computeSha256(text);
        if (hash.equals(lastSyncedHash)) {
            // Already in sync with remote (blocks server bounce / ping-pong)
            suppressionCount++;
            return true;
        }

        // Guard remote write in finally so isApplyingRemote can never stick true;
        // asynchronous Android clip callbacks are independently suppressed by lastSyncedHash.
        isApplyingRemote = true;
        lastRemoteHash = hash;
        lastSyncedHash = hash;
        syncCount++;

        try {
            if (systemClipboard != null) {
                systemClipboard.setText(text);
            }
        } finally {
            isApplyingRemote = false;
        }
        return true;
    }

    /**
     * BridgeControl.Clipboard implementation: retrieves current local clipboard text.
     */
    @Override
    public synchronized String onClipboardGet() {
        if (!enabled) {
            return null;
        }
        return systemClipboard != null ? systemClipboard.getText() : null;
    }

    public static String computeSha256(String text) {
        if (text == null) {
            return "";
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hexString = new StringBuilder();
            for (byte b : hash) {
                String hex = Integer.toHexString(0xff & b);
                if (hex.length() == 1) {
                    hexString.append('0');
                }
                hexString.append(hex);
            }
            return hexString.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 algorithm unavailable", e);
        }
    }

    public synchronized boolean isWindowFocused() {
        return isWindowFocused;
    }

    public synchronized boolean isApplyingRemote() {
        return isApplyingRemote;
    }

    public synchronized boolean isListenerRegistered() {
        return isListenerRegistered;
    }

    public synchronized String getLastHostHash() {
        return lastHostHash;
    }

    public synchronized String getLastRemoteHash() {
        return lastRemoteHash;
    }

    public synchronized String getLastSyncedHash() {
        return lastSyncedHash;
    }

    public synchronized int getSuppressionCount() {
        return suppressionCount;
    }

    public synchronized int getSyncCount() {
        return syncCount;
    }

    public synchronized int getDroppedPayloadCount() {
        return droppedPayloadCount;
    }

    /**
     * Android framework clipboard seam implementation.
     */
    public static final class AndroidSystemClipboard
            implements SystemClipboardSeam, ClipboardManager.OnPrimaryClipChangedListener {

        private final ClipboardManager clipboardManager;
        private Runnable clipChangedCallback;

        public AndroidSystemClipboard(Context context) {
            this.clipboardManager = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        }

        public AndroidSystemClipboard(ClipboardManager clipboardManager) {
            this.clipboardManager = clipboardManager;
        }

        @Override
        public void setText(String text) {
            if (clipboardManager != null) {
                ClipData clip = ClipData.newPlainText("Orchestella", text);
                clipboardManager.setPrimaryClip(clip);
            }
        }

        @Override
        public String getText() {
            if (clipboardManager == null || !clipboardManager.hasPrimaryClip()) {
                return null;
            }
            ClipData clip = clipboardManager.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) {
                return null;
            }
            CharSequence seq = clip.getItemAt(0).getText();
            return seq != null ? seq.toString() : null;
        }

        @Override
        public void setListener(Runnable listener) {
            this.clipChangedCallback = listener;
            if (clipboardManager != null) {
                clipboardManager.addPrimaryClipChangedListener(this);
            }
        }

        @Override
        public void clearListener() {
            if (clipboardManager != null) {
                clipboardManager.removePrimaryClipChangedListener(this);
            }
            this.clipChangedCallback = null;
        }

        @Override
        public void onPrimaryClipChanged() {
            if (clipChangedCallback != null) {
                clipChangedCallback.run();
            }
        }
    }
}
