package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.ModifierKeyStateMachine.ModifierKey;
import io.github.nyzeep.orchestella.runtime.contract.KeyEvent;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import java.util.Objects;

/**
 * Controller and presentation bridge for the floating/fixed virtual extra keys bar.
 *
 * <p>Conforms to ADR-0017 and Ticket 40:
 * <ul>
 *   <li>Coordinates Esc, Tab, Ctrl, Alt, Shift, Super, Arrow keys (↑, ↓, ←, →);</li>
 *   <li>Integrates with {@link ModifierKeyStateMachine} for latching and locking;</li>
 *   <li>Dispatches serialized {@link KeyEvent} pairs (press + release) to {@link DisplayChannel};</li>
 *   <li>Supports toggling the Android host soft keyboard.</li>
 * </ul>
 */
public final class VirtualKeyBar {

    @FunctionalInterface
    public interface SoftKeyboardToggleListener {
        void onToggleSoftKeyboard();
    }

    private DisplayChannel channel;
    private final ModifierKeyStateMachine stateMachine;
    private SoftKeyboardToggleListener keyboardToggleListener;

    public VirtualKeyBar(DisplayChannel channel) {
        this(channel, new ModifierKeyStateMachine());
    }

    public VirtualKeyBar(DisplayChannel channel, ModifierKeyStateMachine stateMachine) {
        this.channel = channel;
        this.stateMachine = Objects.requireNonNull(stateMachine, "stateMachine");
    }

    public void setChannel(DisplayChannel channel) {
        this.channel = channel;
    }

    public DisplayChannel getChannel() {
        return channel;
    }

    public ModifierKeyStateMachine getStateMachine() {
        return stateMachine;
    }

    public void setOnSoftKeyboardToggleListener(SoftKeyboardToggleListener listener) {
        this.keyboardToggleListener = listener;
    }

    public void pressModifier(ModifierKey key) {
        pressModifier(key, System.currentTimeMillis());
    }

    public void pressModifier(ModifierKey key, long timestampMs) {
        stateMachine.onModifierClicked(key, timestampMs);
    }

    public boolean pressKey(int linuxKeyCode) {
        return pressKey(linuxKeyCode, System.nanoTime());
    }

    public synchronized boolean pressKey(int linuxKeyCode, long timestampNs) {
        int modifiers = stateMachine.getActiveModifiers();
        boolean sent = true;
        if (channel != null && channel.isConnected()) {
            boolean pressSent = channel.sendInputEvent(KeyEvent.press(linuxKeyCode, modifiers, timestampNs));
            boolean releaseSent = channel.sendInputEvent(KeyEvent.release(linuxKeyCode, modifiers, timestampNs));
            sent = pressSent && releaseSent;
        } else {
            sent = false;
        }

        // Non-modifier key triggers consumption of latched modifiers
        stateMachine.onNonModifierKeyPressed();
        return sent;
    }

    public boolean pressEsc() {
        return pressKey(KeyEvent.KEY_ESC);
    }

    enum WindowShortcut {
        LEFT(KeyEvent.KEY_LEFT), RIGHT(KeyEvent.KEY_RIGHT), MAXIMIZE(50 /* KEY_M */),
        TERMINAL(KeyEvent.KEY_ENTER), NEXT(KeyEvent.KEY_TAB);

        final int key;
        WindowShortcut(int key) { this.key = key; }
    }

    /** SHM carries evdev edges, not a modifier mask. Release on the same channel
     * even when a later event is rejected. Leave latched typing modifiers intact. */
    synchronized boolean pressWindowShortcut(WindowShortcut shortcut) {
        DisplayChannel target = channel;
        if (target == null || !target.isConnected()) return false;
        boolean next = shortcut == WindowShortcut.NEXT;
        // The supplied labwc profile binds Super_L alone to ShowMenu. Super_R
        // carries the same Mod4 mask without consuming the chord on key-down.
        int modifier = next ? KeyEvent.KEY_LEFTALT : 126; // KEY_RIGHTMETA
        int mask = next ? KeyEvent.MOD_ALT : KeyEvent.MOD_SUPER;
        if (!target.sendInputEvent(KeyEvent.press(modifier, mask, System.nanoTime()))) return false;
        boolean sent = target.sendInputEvent(KeyEvent.press(shortcut.key, mask, System.nanoTime()));
        if (sent) sent = target.sendInputEvent(KeyEvent.release(shortcut.key, mask, System.nanoTime()));
        return target.sendInputEvent(KeyEvent.release(modifier, KeyEvent.MOD_NONE, System.nanoTime())) && sent;
    }

    public boolean pressTab() {
        return pressKey(KeyEvent.KEY_TAB);
    }

    public boolean pressUp() {
        return pressKey(KeyEvent.KEY_UP);
    }

    public boolean pressDown() {
        return pressKey(KeyEvent.KEY_DOWN);
    }

    public boolean pressLeft() {
        return pressKey(KeyEvent.KEY_LEFT);
    }

    public boolean pressRight() {
        return pressKey(KeyEvent.KEY_RIGHT);
    }

    public void toggleSoftKeyboard() {
        if (keyboardToggleListener != null) {
            keyboardToggleListener.onToggleSoftKeyboard();
        }
    }
}
