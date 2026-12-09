package io.github.nyzeep.orchestella;

import android.view.KeyEvent;

/** Android key codes mapped to Linux input codes without assuming a host keyboard layout. */
public final class DesktopKeyMapper {
    private static final int SHIFT_MASK =
            KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON | KeyEvent.META_SHIFT_RIGHT_ON;
    private static final int CTRL_MASK =
            KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON | KeyEvent.META_CTRL_RIGHT_ON;
    private static final int ALT_MASK =
            KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON | KeyEvent.META_ALT_RIGHT_ON;
    private static final int SUPER_MASK =
            KeyEvent.META_META_ON | KeyEvent.META_META_LEFT_ON | KeyEvent.META_META_RIGHT_ON;

    private static final int[] LETTERS = {30, 48, 46, 32, 18, 33, 34, 35, 23, 36, 37, 38, 50,
            49, 24, 25, 16, 19, 31, 20, 22, 47, 17, 45, 21, 44};
    private DesktopKeyMapper() { }

    /** Only exact physical Ctrl+Alt chords; ordinary guest keys and additional modifiers pass through. */
    static boolean hostShortcut(KeyEvent event) {
        if (!event.hasModifiers(KeyEvent.META_CTRL_ON | KeyEvent.META_ALT_ON)) return false;
        return switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_H, KeyEvent.KEYCODE_T, KeyEvent.KEYCODE_R, KeyEvent.KEYCODE_K,
                 KeyEvent.KEYCODE_P, KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_COMMA, KeyEvent.KEYCODE_X -> true;
            default -> false;
        };
    }

    public static int linuxCode(int androidCode) {
        if (androidCode >= 29 && androidCode <= 54) return LETTERS[androidCode - 29];
        if (androidCode == 7) return 11;
        if (androidCode >= 8 && androidCode <= 16) return androidCode - 6;
        if (androidCode >= 131 && androidCode <= 140) return 59 + androidCode - 131;
        return switch (androidCode) {
            case 19 -> 103; case 20 -> 108; case 21 -> 105; case 22 -> 106;
            case 55 -> 51; case 56 -> 52; case 57 -> 56; case 58 -> 100;
            case 59 -> 42; case 60 -> 54; case 61 -> 15; case 62 -> 57;
            case 66 -> 28; case 67 -> 14; case 68 -> 41; case 69 -> 12;
            case 70 -> 13; case 71 -> 26; case 72 -> 27; case 73 -> 43;
            case 74 -> 39; case 75 -> 40; case 76 -> 53; case 92 -> 104;
            case 93 -> 109; case 111 -> 1; case 112 -> 111;
            case 113 -> 29; case 114 -> 97; case 115 -> 58;
            case 117 -> 125; case 118 -> 126; case 122 -> 102;
            case 123 -> 107; case 124 -> 110; case 141 -> 87; case 142 -> 88;
            default -> 0;
        };
    }

    /**
     * Maps Android {@link KeyEvent} meta-state bitmasks onto the contract's
     * {@link io.github.nyzeep.orchestella.runtime.contract.KeyEvent} modifier bitmask.
     */
    public static int modifiers(int androidMeta) {
        int result = 0;
        if ((androidMeta & SHIFT_MASK) != 0) result |= io.github.nyzeep.orchestella.runtime.contract.KeyEvent.MOD_SHIFT;
        if ((androidMeta & CTRL_MASK) != 0) result |= io.github.nyzeep.orchestella.runtime.contract.KeyEvent.MOD_CTRL;
        if ((androidMeta & ALT_MASK) != 0) result |= io.github.nyzeep.orchestella.runtime.contract.KeyEvent.MOD_ALT;
        if ((androidMeta & SUPER_MASK) != 0) result |= io.github.nyzeep.orchestella.runtime.contract.KeyEvent.MOD_SUPER;
        if ((androidMeta & KeyEvent.META_CAPS_LOCK_ON) != 0) {
            result |= io.github.nyzeep.orchestella.runtime.contract.KeyEvent.MOD_CAPS_LOCK;
        }
        if ((androidMeta & KeyEvent.META_NUM_LOCK_ON) != 0) {
            result |= io.github.nyzeep.orchestella.runtime.contract.KeyEvent.MOD_NUM_LOCK;
        }
        return result;
    }

    /**
     * Maps a common ASCII shortcut character to its Linux evdev keycode so virtual
     * Ctrl/Alt/Super latches work with soft-keyboard {@code commitText} input.
     */
    public static int mapAsciiCharToLinuxKeycode(char ch) {
        if (ch >= 'a' && ch <= 'z') {
            return LETTERS[ch - 'a'];
        }
        if (ch >= 'A' && ch <= 'Z') {
            return LETTERS[ch - 'A'];
        }
        if (ch == '0') {
            return 11;
        }
        if (ch >= '1' && ch <= '9') {
            return 2 + (ch - '1');
        }
        return switch (ch) {
            case ' ' -> 57;
            case '\t' -> 15;
            case '\n', '\r' -> 28;
            case '-' -> 12;
            case '=' -> 13;
            case '[' -> 26;
            case ']' -> 27;
            case '/' -> 53;
            case '.' -> 52;
            case ',' -> 51;
            case ';' -> 39;
            case '\'' -> 40;
            case '`' -> 41;
            case '\\' -> 43;
            default -> 0;
        };
    }

    /** Returns true if the Linux evdev keycode is a modifier or lock key. */
    public static boolean isModifierKey(int linuxCode) {
        return switch (linuxCode) {
            case 29, 42, 54, 56, 58, 69, 97, 100, 125, 126 -> true;
            default -> false;
        };
    }
}
