package io.github.nyzeep.orchestella;

import android.os.Bundle;
import android.os.Handler;
import android.view.KeyEvent;
import android.view.inputmethod.CompletionInfo;
import android.view.inputmethod.CorrectionInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputContentInfo;
import android.view.inputmethod.SurroundingText;
import io.github.nyzeep.orchestella.terminal.ImeCompositionBuffer;
import java.nio.charset.StandardCharsets;
import java.util.function.IntPredicate;
import java.util.function.Predicate;

/**
 * Direct native terminal {@link InputConnection} streaming typed characters, control codes,
 * backspaces, carriage returns, and ANSI navigation escape sequences directly into the Linux PTY.
 *
 * <p>Conforms to Ticket 06:
 * <ul>
 *   <li>Streams typed ASCII and multibyte UTF-8 characters directly to {@link TerminalInputSink};</li>
 *   <li>Converts soft keyboard Enter (and '\n') to standard Linux Carriage Return ({@code 0x0D});</li>
 *   <li>Converts Backspace (KEYCODE_DEL & deleteSurroundingText) to ASCII DEL ({@code 0x7F});</li>
 *   <li>Converts Tab to horizontal tab ({@code 0x09});</li>
 *   <li>Converts DPAD arrows to VT100 / ANSI escape sequences;</li>
 *   <li>Integrates seamlessly with {@link StickyModifierStateMachine} for Ctrl / Alt combinations;</li>
 *   <li>100% pure JVM testable without relying on Android framework stubs.</li>
 * </ul>
 */
public class TerminalInputConnection implements InputConnection {

    public static final byte ASCII_DEL = 0x7F;
    public static final byte ASCII_CR = 0x0D;
    public static final byte ASCII_TAB = 0x09;
    private static final int[] FUNCTION_TILDE_KEYS = {15, 17, 18, 19, 20, 21, 23, 24};

    @FunctionalInterface
    public interface ComposingListener {
        void onComposingChanged(String text, int cursorUtf16);
    }

    private final TerminalInputSink sink;
    private final StickyModifierStateMachine stickyStateMachine;
    private final ImeCompositionBuffer composition = new ImeCompositionBuffer();
    private java.util.function.BooleanSupplier applicationCursorKeys = () -> false;
    private java.util.function.BooleanSupplier bracketedPaste = () -> false;
    private IntPredicate contextMenuHandler;
    private Predicate<String> bulkCommitHandler;
    private ComposingListener composingListener;
    private Runnable onInputWritten;
    private Runnable onHostCompositionCancelled;
    private boolean closed;
    private int pendingDeadAccent;
    private int suppressedEnterKey = KeyEvent.KEYCODE_UNKNOWN;
    private int localDeleteKey = KeyEvent.KEYCODE_UNKNOWN;
    private final java.util.function.IntBinaryOperator deadCharacterResolver;

    public void setTerminalModes(java.util.function.BooleanSupplier applicationCursorKeys,
            java.util.function.BooleanSupplier bracketedPaste) {
        this.applicationCursorKeys = applicationCursorKeys;
        this.bracketedPaste = bracketedPaste;
    }

    public void setContextMenuHandler(IntPredicate handler) {
        contextMenuHandler = handler;
    }

    /** An IME can deliver clipboard text via commitText with no paste action or source marker. */
    public void setBulkCommitHandler(Predicate<String> handler) {
        bulkCommitHandler = handler;
    }

    public void setComposingListener(ComposingListener listener) {
        composingListener = listener;
        if (!composition.isEmpty()) publishComposition();
    }

    void setInputWrittenListener(Runnable listener) {
        onInputWritten = listener;
    }

    void setHostCompositionCancelledListener(Runnable listener) {
        onHostCompositionCancelled = listener;
    }

    void continueKeyPressesFrom(TerminalInputConnection previous) {
        pendingDeadAccent = previous.pendingDeadAccent;
        suppressedEnterKey = previous.suppressedEnterKey;
        localDeleteKey = previous.localDeleteKey;
    }

    /** Discards local editing state when the terminal no longer owns an active composition. */
    public void cancelComposition() {
        pendingDeadAccent = 0;
        clearComposition();
    }

    private void clearComposition() {
        if (composition.isEmpty()) return;
        composition.clear();
        publishComposition();
    }

    private void publishComposition() {
        if (composingListener != null) {
            composingListener.onComposingChanged(composition.value(), composition.cursor());
        }
    }

    static String normalizeLineBreaks(CharSequence text) {
        if (text == null || text.length() == 0) return "";
        String value = text.toString();
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\r') {
                if (i + 1 < value.length() && value.charAt(i + 1) == '\n') {
                    i++;
                }
                out.append('\r');
            } else if (ch == '\n' || ch == '\u0085' || ch == '\u2028' || ch == '\u2029') {
                out.append('\r');
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }

    /** Paste bypasses sticky shortcuts and is framed only when the guest enabled DECSET 2004. */
    public boolean pasteText(CharSequence text) {
        if (closed || sink == null) return false;
        if (text == null || text.length() == 0) return true;
        boolean wasComposing = !composition.isEmpty();
        cancelComposition();
        String value = normalizeLineBreaks(text);
        // Neither 7-bit ESC nor 8-bit C1 CSI may terminate a bracketed paste early.
        value = value.replace("\u001b", "").replace("\u009b", "");
        if (bracketedPaste.getAsBoolean()) value = "\u001b[200~" + value + "\u001b[201~";
        boolean sent = !closed && sink.trySendBytes(value.getBytes(StandardCharsets.UTF_8));
        if (sent && onInputWritten != null) onInputWritten.run();
        notifyHostCompositionCancelled(wasComposing);
        return sent;
    }

    public TerminalInputConnection(TerminalInputSink sink, StickyModifierStateMachine stickyStateMachine) {
        this(sink, stickyStateMachine, android.view.KeyCharacterMap::getDeadChar);
    }

    /** The resolver is the Android layout boundary; it returns zero for an uncombinable pair. */
    public TerminalInputConnection(TerminalInputSink sink, StickyModifierStateMachine stickyStateMachine,
            java.util.function.IntBinaryOperator deadCharacterResolver) {
        this.sink = sink;
        this.stickyStateMachine = stickyStateMachine;
        this.deadCharacterResolver = java.util.Objects.requireNonNull(deadCharacterResolver);
    }

    public boolean isClosed() { return closed; }

    public TerminalInputSink getSink() {
        return sink;
    }

    public StickyModifierStateMachine getStickyStateMachine() {
        return stickyStateMachine;
    }

    @Override
    public boolean commitText(CharSequence text, int newCursorPosition) {
        // A candidate belongs to the IME. Keep sticky shortcuts armed for the next terminal key.
        return commitInputText(text, bulkCommitHandler, composition.isEmpty());
    }

    boolean commitTerminalText(CharSequence text) {
        boolean wasComposing = !composition.isEmpty();
        boolean sent = commitInputText(text, null, true);
        notifyHostCompositionCancelled(wasComposing);
        return sent;
    }

    private void notifyHostCompositionCancelled(boolean wasComposing) {
        if (wasComposing && composition.isEmpty() && onHostCompositionCancelled != null) {
            onHostCompositionCancelled.run();
        }
    }

    private boolean commitInputText(CharSequence text, Predicate<String> interceptor, boolean applyStickyModifiers) {
        if (closed) return false;
        cancelComposition();
        if (closed) return false;
        if (text == null || text.length() == 0) return true;
        if (sink == null) return false;
        String value = text.toString();
        if (interceptor != null && interceptor.test(value)) {
            return true;
        }
        value = normalizeLineBreaks(value);
        if (!applyStickyModifiers || (!stickyCtrl() && !stickyAlt())) {
            return writeUtf8(value);
        }
        for (int offset = 0; offset < value.length();) {
            int codePoint = value.codePointAt(offset);
            if (!writeCodePoint(codePoint, false, false)) return false;
            offset += Character.charCount(codePoint);
        }
        return true;
    }

    private boolean writeCodePoint(int codePoint, boolean ctrl, boolean alt) {
        ctrl |= stickyCtrl();
        alt |= stickyAlt();
        if (codePoint == '\n') codePoint = '\r';
        if (ctrl) codePoint = StickyModifierStateMachine.toControlCodePoint(codePoint);
        String value = (alt ? "\u001b" : "") + new String(Character.toChars(codePoint));
        return writeKeySequence(value);
    }

    private boolean stickyCtrl() {
        return stickyStateMachine != null && stickyStateMachine.isCtrlActive();
    }

    private boolean stickyAlt() {
        return stickyStateMachine != null && stickyStateMachine.isAltActive();
    }

    private void consumeModifiers() {
        if (stickyStateMachine != null) stickyStateMachine.consumeLatched();
    }

    @Override
    public boolean deleteSurroundingText(int beforeLength, int afterLength) {
        return deleteText(beforeLength, afterLength, false);
    }

    private boolean deleteText(int beforeLength, int afterLength, boolean codePoints) {
        if (closed || sink == null || beforeLength < 0 || afterLength < 0) return false;
        if (beforeLength > 0 && pendingDeadAccent != 0) {
            pendingDeadAccent = 0;
            beforeLength--;
        }
        int[] remaining = deleteComposition(beforeLength, afterLength, codePoints);
        for (int i = 0; i < remaining[0]; i++) {
            String sequence = terminalKeySequence(KeyEvent.KEYCODE_DEL, stickyCtrl(), stickyAlt(), false);
            if (!writeKeySequence(sequence)) return false;
        }
        for (int i = 0; i < remaining[1]; i++) {
            String sequence = terminalKeySequence(KeyEvent.KEYCODE_FORWARD_DEL, stickyCtrl(), stickyAlt(), false);
            if (!writeKeySequence(sequence)) return false;
        }
        return true;
    }

    private int[] deleteComposition(int before, int after, boolean codePoints) {
        int length = composition.length();
        int[] remaining = composition.delete(before, after, codePoints);
        if (composition.length() != length) publishComposition();
        return remaining;
    }

    @Override
    public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
        return deleteText(beforeLength, afterLength, true);
    }

    public boolean sendKey(int action, int keyCode) {
        return handleKeyEvent(action, keyCode, 0, false, false);
    }

    private static boolean isSystemKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_BACK
                || keyCode == KeyEvent.KEYCODE_VOLUME_UP
                || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                || keyCode == KeyEvent.KEYCODE_VOLUME_MUTE
                || keyCode == KeyEvent.KEYCODE_POWER
                || keyCode == KeyEvent.KEYCODE_HOME
                || keyCode == KeyEvent.KEYCODE_APP_SWITCH;
    }

    private static boolean isHandledTerminalKeyCode(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_DEL
                || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
                || keyCode == KeyEvent.KEYCODE_TAB
                || keyCode == KeyEvent.KEYCODE_INSERT
                || keyCode == KeyEvent.KEYCODE_FORWARD_DEL
                || keyCode == KeyEvent.KEYCODE_DPAD_UP
                || keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                || keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                || keyCode == KeyEvent.KEYCODE_PAGE_UP
                || keyCode == KeyEvent.KEYCODE_PAGE_DOWN
                || keyCode == KeyEvent.KEYCODE_MOVE_HOME
                || keyCode == KeyEvent.KEYCODE_MOVE_END
                || keyCode == KeyEvent.KEYCODE_ESCAPE
                || (keyCode >= KeyEvent.KEYCODE_F1 && keyCode <= KeyEvent.KEYCODE_F12);
    }

    public boolean sendKey(int action, int keyCode, int unicode) {
        return handleKeyEvent(action, keyCode, unicode, false, false);
    }

    static boolean isClipboardShortcut(KeyEvent event) {
        return event != null && clipboardShortcutAction(event.getKeyCode(), event.getMetaState()) != 0;
    }

    private static int clipboardShortcutAction(int keyCode, int meta) {
        if ((meta & KeyEvent.META_CTRL_MASK) == 0 || (meta & KeyEvent.META_SHIFT_MASK) == 0) return 0;
        return switch (keyCode) {
            case KeyEvent.KEYCODE_C -> android.R.id.copy;
            case KeyEvent.KEYCODE_V -> android.R.id.paste;
            default -> 0;
        };
    }

    @Override
    public boolean sendKeyEvent(KeyEvent event) {
        // This is the InputConnection callback, including IMEs that send unflagged Enter.
        return dispatchKey(event, true);
    }

    boolean dispatchViewKey(KeyEvent event) {
        return dispatchKey(event, event != null && (event.getFlags() & KeyEvent.FLAG_SOFT_KEYBOARD) != 0);
    }

    private boolean dispatchKey(KeyEvent event, boolean fromIme) {
        if (closed || sink == null || event == null) {
            return false;
        }
        try {
            int action = event.getAction();
            int keyCode = event.getKeyCode();
            int meta = event.getMetaState();
            boolean repeating = action == KeyEvent.ACTION_DOWN && event.getRepeatCount() > 0;
            boolean enterConsumed = suppressedEnterKey != KeyEvent.KEYCODE_UNKNOWN && keyCode == suppressedEnterKey;
            if (repeating && (enterConsumed || (contextMenuHandler != null && isClipboardShortcut(event)))) {
                return true;
            }
            if (enterConsumed) suppressedEnterKey = KeyEvent.KEYCODE_UNKNOWN;
            if (fromIme && action == KeyEvent.ACTION_DOWN && !composition.isEmpty()
                    && (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)
                    && event.hasNoModifiers() && !stickyCtrl() && !stickyAlt()) {
                suppressedEnterKey = keyCode;
                return submitImeComposition();
            }
            if (localDeleteKey != KeyEvent.KEYCODE_UNKNOWN && keyCode == localDeleteKey) {
                if (repeating) {
                    // A press that started in preedit stays local until the key is released.
                    boolean wasComposing = !composition.isEmpty();
                    deleteLocalKey(keyCode);
                    notifyHostCompositionCancelled(wasComposing);
                    return true;
                }
                localDeleteKey = KeyEvent.KEYCODE_UNKNOWN;
            }
            // Android's modified unicode can be zero for Ctrl keys, and Alt may compose
            // a layout character. Encode the terminal modifiers ourselves from the base key.
            return sendKeyEvent(action, keyCode, meta, event::getUnicodeChar);
        } catch (Exception e) {
            return false;
        }
    }

    /** Layout lookup boundary; production uses KeyEvent.getUnicodeChar, tests supply a fixed map. */
    public boolean sendKeyEvent(int action, int keyCode, int meta,
            java.util.function.IntUnaryOperator unicodeResolver) {
        if (closed || sink == null || unicodeResolver == null) return false;
        boolean ctrl = (meta & KeyEvent.META_CTRL_MASK) != 0;
        boolean shift = (meta & KeyEvent.META_SHIFT_MASK) != 0;
        int clipboardAction = contextMenuHandler == null ? 0 : clipboardShortcutAction(keyCode, meta);
        if (clipboardAction != 0) {
            if (action == KeyEvent.ACTION_DOWN) performContextMenuAction(clipboardAction);
            return action == KeyEvent.ACTION_DOWN || action == KeyEvent.ACTION_UP;
        }
        boolean altGr = (meta & KeyEvent.META_ALT_RIGHT_ON) != 0
                && (meta & KeyEvent.META_ALT_LEFT_ON) == 0 && !ctrl;
        int layoutMeta = meta & ~KeyEvent.META_CTRL_MASK;
        if (!altGr) layoutMeta &= ~KeyEvent.META_ALT_MASK;
        int unicode = unicodeResolver.applyAsInt(layoutMeta);
        return handleKeyEvent(action, keyCode, unicode, ctrl,
                !altGr && (meta & KeyEvent.META_ALT_MASK) != 0, shift);
    }

    public boolean handleKeyEvent(int action, int keyCode, int unicode, boolean isCtrl, boolean isAlt) {
        return handleKeyEvent(action, keyCode, unicode, isCtrl, isAlt, false);
    }

    public boolean handleKeyEvent(int action, int keyCode, int unicode,
            boolean ctrl, boolean alt, boolean shift) {
        if (closed || sink == null || isSystemKey(keyCode)) return false;
        if (action == KeyEvent.ACTION_UP) return isHandledTerminalKeyCode(keyCode) || unicode != 0;
        if (action != KeyEvent.ACTION_DOWN) return false;
        boolean wasComposing = !composition.isEmpty();
        boolean handled = handleTerminalKeyDown(keyCode, unicode, ctrl, alt, shift);
        notifyHostCompositionCancelled(wasComposing);
        return handled;
    }

    private boolean handleTerminalKeyDown(int keyCode, int unicode, boolean ctrl, boolean alt, boolean shift) {
        ctrl |= stickyCtrl();
        alt |= stickyAlt();

        if (!composition.isEmpty()
                && (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            // A raw Enter that bypassed the IME cannot select a candidate or submit the guest line.
            cancelComposition();
            suppressedEnterKey = keyCode;
            return true;
        }
        if (!ctrl && !alt && (!shift || keyCode == KeyEvent.KEYCODE_DEL) && deleteLocalKey(keyCode)) {
            localDeleteKey = keyCode;
            return true;
        }

        String sequence = terminalKeySequence(keyCode, ctrl, alt, shift);
        if (sequence != null) {
            cancelComposition();
            return writeKeySequence(sequence);
        }
        if (unicode == 0 && keyCode >= KeyEvent.KEYCODE_A && keyCode <= KeyEvent.KEYCODE_Z) {
            unicode = (shift ? 'A' : 'a') + keyCode - KeyEvent.KEYCODE_A;
        }
        if ((unicode & android.view.KeyCharacterMap.COMBINING_ACCENT) != 0) {
            int accent = unicode & android.view.KeyCharacterMap.COMBINING_ACCENT_MASK;
            if (!isUnicodeScalar(accent)) return false;
            clearComposition();
            if (closed) return false;
            if (pendingDeadAccent == accent) {
                pendingDeadAccent = 0;
                return writeCodePoint(accent, ctrl, alt);
            }
            if (pendingDeadAccent != 0 && !writeCodePoint(pendingDeadAccent, false, false)) return false;
            pendingDeadAccent = accent;
            return true;
        }
        if (unicode == 0 || !isUnicodeScalar(unicode)) return false;
        clearComposition();
        if (pendingDeadAccent != 0) {
            int accent = pendingDeadAccent;
            pendingDeadAccent = 0;
            if (!ctrl && !alt) {
                int combined = deadCharacterResolver.applyAsInt(accent, unicode);
                if (combined != 0 && isUnicodeScalar(combined)) unicode = combined;
                else if (!writeCodePoint(accent, false, false)) return false;
            }
        }
        return writeCodePoint(unicode, ctrl, alt);
    }

    private boolean deleteLocalKey(int keyCode) {
        boolean backward = keyCode == KeyEvent.KEYCODE_DEL;
        if (!backward && keyCode != KeyEvent.KEYCODE_FORWARD_DEL) return false;
        if (backward && pendingDeadAccent != 0) {
            pendingDeadAccent = 0;
            return true;
        }
        if (composition.isEmpty()) return false;
        deleteComposition(backward ? 1 : 0, backward ? 0 : 1, true);
        return true;
    }

    private boolean writeKeySequence(String sequence) {
        if (!writeUtf8(sequence)) return false;
        consumeModifiers();
        return true;
    }

    private boolean writeUtf8(String text) {
        if (closed) return false;
        sink.sendBytes(text.getBytes(StandardCharsets.UTF_8));
        if (onInputWritten != null) onInputWritten.run();
        return true;
    }

    private String terminalKeySequence(int keyCode, boolean ctrl, boolean alt, boolean shift) {
        int modifier = 1 + (shift ? 1 : 0) + (alt ? 2 : 0) + (ctrl ? 4 : 0);
        String sequence = null;
        String finalKey = null;
        int tildeKey = 0;
        switch (keyCode) {
            case KeyEvent.KEYCODE_DEL: sequence = (alt ? "\u001b" : "") + (ctrl ? "\b" : "\u007f"); break;
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER: sequence = (alt ? "\u001b" : "") + "\r"; break;
            case KeyEvent.KEYCODE_TAB: sequence = shift ? "\u001b[Z" : (alt ? "\u001b\t" : "\t"); break;
            case KeyEvent.KEYCODE_ESCAPE: sequence = alt ? "\u001b\u001b" : "\u001b"; break;
            case KeyEvent.KEYCODE_DPAD_UP: finalKey = "A"; break;
            case KeyEvent.KEYCODE_DPAD_DOWN: finalKey = "B"; break;
            case KeyEvent.KEYCODE_DPAD_RIGHT: finalKey = "C"; break;
            case KeyEvent.KEYCODE_DPAD_LEFT: finalKey = "D"; break;
            case KeyEvent.KEYCODE_MOVE_HOME: finalKey = "H"; break;
            case KeyEvent.KEYCODE_MOVE_END: finalKey = "F"; break;
            case KeyEvent.KEYCODE_INSERT: tildeKey = 2; break;
            case KeyEvent.KEYCODE_FORWARD_DEL: tildeKey = 3; break;
            case KeyEvent.KEYCODE_PAGE_UP: tildeKey = 5; break;
            case KeyEvent.KEYCODE_PAGE_DOWN: tildeKey = 6; break;
            default: break;
        }
        if (finalKey != null) {
            sequence = modifier != 1 ? "\u001b[1;" + modifier + finalKey
                    : (applicationCursorKeys.getAsBoolean() ? "\u001bO" : "\u001b[") + finalKey;
        } else if (tildeKey != 0) {
            sequence = "\u001b[" + tildeKey + (modifier == 1 ? "" : ";" + modifier) + "~";
        } else if (keyCode >= KeyEvent.KEYCODE_F1 && keyCode <= KeyEvent.KEYCODE_F12) {
            int index = keyCode - KeyEvent.KEYCODE_F1;
            if (index < 4) sequence = (modifier == 1 ? "\u001bO" : "\u001b[1;" + modifier) + (char) ('P' + index);
            else {
                int number = FUNCTION_TILDE_KEYS[index - 4];
                sequence = "\u001b[" + number + (modifier == 1 ? "" : ";" + modifier) + "~";
            }
        }
        return sequence;
    }

    private static boolean isUnicodeScalar(int value) {
        return Character.isValidCodePoint(value)
                && (value < Character.MIN_SURROGATE || value > Character.MAX_SURROGATE);
    }

    @Override
    public boolean performEditorAction(int editorAction) {
        if (!composition.isEmpty() && (editorAction == EditorInfo.IME_ACTION_GO
                || editorAction == EditorInfo.IME_ACTION_DONE || editorAction == EditorInfo.IME_ACTION_SEND
                || editorAction == EditorInfo.IME_ACTION_UNSPECIFIED)) {
            return submitImeComposition();
        }
        return sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER);
    }

    // Some IMEs send Go before finishComposingText. Admit the visible suffix and CR
    // as one write so a full queue cannot execute a partial command or lose the suffix.
    private boolean submitImeComposition() {
        if (closed || sink == null) return false;
        String text = composition.value();
        if (bulkCommitHandler != null && bulkCommitHandler.test(text)) {
            cancelComposition();
            return true;
        }
        if (closed || !sink.trySendBytes((text + "\r").getBytes(StandardCharsets.UTF_8))) return false;
        cancelComposition();
        if (onInputWritten != null) onInputWritten.run();
        return true;
    }

    @Override
    public CharSequence getTextBeforeCursor(int n, int flags) {
        return composition.before(n);
    }

    @Override
    public CharSequence getTextAfterCursor(int n, int flags) {
        return composition.after(n);
    }

    @Override
    public CharSequence getSelectedText(int flags) {
        return "";
    }

    @Override
    public int getCursorCapsMode(int reqModes) {
        return 0;
    }

    @Override
    public ExtractedText getExtractedText(ExtractedTextRequest request, int flags) {
        return null;
    }

    @Override
    public boolean setComposingText(CharSequence text, int newCursorPosition) {
        if (closed) return false;
        pendingDeadAccent = 0;
        composition.replace(text, newCursorPosition);
        publishComposition();
        return true;
    }

    @Override
    public boolean setComposingRegion(int start, int end) {
        return !closed;
    }

    @Override
    public boolean finishComposingText() {
        if (closed) return false;
        String value = composition.value();
        if (value.isEmpty()) return true;
        return commitText(value, 1);
    }

    @Override
    public boolean commitCompletion(CompletionInfo text) {
        if (text != null && text.getText() != null) {
            return commitText(text.getText(), 1);
        }
        return true;
    }

    @Override
    public boolean commitCorrection(CorrectionInfo correctionInfo) {
        return true;
    }

    @Override
    public boolean setSelection(int start, int end) {
        if (closed) return false;
        int previous = composition.cursor();
        if (!composition.select(start, end)) return false;
        if (previous != end) publishComposition();
        return true;
    }

    @Override
    public boolean performContextMenuAction(int id) {
        return !closed && contextMenuHandler != null && contextMenuHandler.test(id);
    }

    @Override
    public boolean beginBatchEdit() {
        return true;
    }

    @Override
    public boolean endBatchEdit() {
        return true;
    }

    @Override
    public boolean clearMetaKeyStates(int states) {
        return true;
    }

    @Override
    public boolean reportFullscreenMode(boolean enabled) {
        return false;
    }

    @Override
    public boolean performPrivateCommand(String action, Bundle data) {
        return false;
    }

    @Override
    public boolean requestCursorUpdates(int cursorUpdateMode) {
        return false;
    }

    @Override
    public Handler getHandler() {
        return null;
    }

    @Override
    public void closeConnection() {
        closeConnection(false);
    }

    void retireForImeRestart() {
        closeConnection(true);
    }

    private void closeConnection(boolean keepDeadKey) {
        if (closed) return;
        closed = true;
        if (!keepDeadKey) pendingDeadAccent = 0;
        clearComposition();
        composingListener = null;
        onInputWritten = null;
        onHostCompositionCancelled = null;
        bulkCommitHandler = null;
        contextMenuHandler = null;
    }

    @Override
    public boolean commitContent(InputContentInfo inputContentInfo, int flags, Bundle opts) {
        return false;
    }

    @Override
    public SurroundingText getSurroundingText(int beforeLength, int afterLength, int flags) {
        return null;
    }
}
