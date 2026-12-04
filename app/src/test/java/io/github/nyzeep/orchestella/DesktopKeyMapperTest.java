package io.github.nyzeep.orchestella;

import android.view.KeyEvent;
import org.junit.Test;
import static org.junit.Assert.*;

public class DesktopKeyMapperTest {
    @Test public void mapsPhysicalLettersNavigationAndModifiersToLinuxCodes() {
        assertEquals(30, DesktopKeyMapper.linuxCode(29));
        assertEquals(44, DesktopKeyMapper.linuxCode(54));
        assertEquals(103, DesktopKeyMapper.linuxCode(19));
        assertEquals(106, DesktopKeyMapper.linuxCode(22));
        assertEquals(29, DesktopKeyMapper.linuxCode(113));
        assertEquals(97, DesktopKeyMapper.linuxCode(114));
        assertEquals(125, DesktopKeyMapper.linuxCode(117));
        assertEquals(0, DesktopKeyMapper.linuxCode(24));
        assertEquals(0, DesktopKeyMapper.linuxCode(4));
    }

    @Test public void mapsRealAndroidMetaStateBitmasksToContractModifiers() {
        // Individual left/right/general modifier bits
        assertEquals(1, DesktopKeyMapper.modifiers(KeyEvent.META_SHIFT_ON));
        assertEquals(1, DesktopKeyMapper.modifiers(KeyEvent.META_SHIFT_LEFT_ON));
        assertEquals(1, DesktopKeyMapper.modifiers(KeyEvent.META_SHIFT_RIGHT_ON));

        assertEquals(2, DesktopKeyMapper.modifiers(KeyEvent.META_CTRL_ON));
        assertEquals(2, DesktopKeyMapper.modifiers(KeyEvent.META_CTRL_LEFT_ON));
        assertEquals(2, DesktopKeyMapper.modifiers(KeyEvent.META_CTRL_RIGHT_ON));

        assertEquals(4, DesktopKeyMapper.modifiers(KeyEvent.META_ALT_ON));
        assertEquals(4, DesktopKeyMapper.modifiers(KeyEvent.META_ALT_LEFT_ON));
        assertEquals(4, DesktopKeyMapper.modifiers(KeyEvent.META_ALT_RIGHT_ON));

        assertEquals(8, DesktopKeyMapper.modifiers(KeyEvent.META_META_ON));
        assertEquals(8, DesktopKeyMapper.modifiers(KeyEvent.META_META_LEFT_ON));
        assertEquals(8, DesktopKeyMapper.modifiers(KeyEvent.META_META_RIGHT_ON));

        assertEquals(16, DesktopKeyMapper.modifiers(KeyEvent.META_CAPS_LOCK_ON));
        assertEquals(32, DesktopKeyMapper.modifiers(KeyEvent.META_NUM_LOCK_ON));

        // Combined modifiers
        int allPrimary = KeyEvent.META_SHIFT_ON
                | KeyEvent.META_CTRL_ON
                | KeyEvent.META_ALT_ON
                | KeyEvent.META_META_ON;
        assertEquals(15, DesktopKeyMapper.modifiers(allPrimary));
        assertEquals(63, DesktopKeyMapper.modifiers(
                allPrimary | KeyEvent.META_CAPS_LOCK_ON | KeyEvent.META_NUM_LOCK_ON));
        assertEquals(0, DesktopKeyMapper.modifiers(0));
    }

    @Test public void mapsAsciiShortcutCharsToLinuxKeycodes() {
        assertEquals(30, DesktopKeyMapper.mapAsciiCharToLinuxKeycode('a'));
        assertEquals(30, DesktopKeyMapper.mapAsciiCharToLinuxKeycode('A'));
        assertEquals(46, DesktopKeyMapper.mapAsciiCharToLinuxKeycode('c'));
        assertEquals(46, DesktopKeyMapper.mapAsciiCharToLinuxKeycode('C'));
        assertEquals(47, DesktopKeyMapper.mapAsciiCharToLinuxKeycode('v'));
        assertEquals(44, DesktopKeyMapper.mapAsciiCharToLinuxKeycode('z'));
        assertEquals(11, DesktopKeyMapper.mapAsciiCharToLinuxKeycode('0'));
        assertEquals(2, DesktopKeyMapper.mapAsciiCharToLinuxKeycode('1'));
        assertEquals(10, DesktopKeyMapper.mapAsciiCharToLinuxKeycode('9'));
        assertEquals(57, DesktopKeyMapper.mapAsciiCharToLinuxKeycode(' '));
        assertEquals(15, DesktopKeyMapper.mapAsciiCharToLinuxKeycode('\t'));
        assertEquals(28, DesktopKeyMapper.mapAsciiCharToLinuxKeycode('\n'));
        assertEquals(12, DesktopKeyMapper.mapAsciiCharToLinuxKeycode('-'));
        assertEquals(13, DesktopKeyMapper.mapAsciiCharToLinuxKeycode('='));
        assertEquals(26, DesktopKeyMapper.mapAsciiCharToLinuxKeycode('['));
        assertEquals(27, DesktopKeyMapper.mapAsciiCharToLinuxKeycode(']'));
        assertEquals(53, DesktopKeyMapper.mapAsciiCharToLinuxKeycode('/'));
        assertEquals(52, DesktopKeyMapper.mapAsciiCharToLinuxKeycode('.'));
        assertEquals(51, DesktopKeyMapper.mapAsciiCharToLinuxKeycode(','));
        assertEquals(39, DesktopKeyMapper.mapAsciiCharToLinuxKeycode(';'));
        assertEquals(40, DesktopKeyMapper.mapAsciiCharToLinuxKeycode('\''));
        assertEquals(41, DesktopKeyMapper.mapAsciiCharToLinuxKeycode('`'));
        assertEquals(43, DesktopKeyMapper.mapAsciiCharToLinuxKeycode('\\'));
        // Non-ASCII characters must not map to shortcut keycodes
        assertEquals(0, DesktopKeyMapper.mapAsciiCharToLinuxKeycode('中'));
    }

    @Test public void identifiesLinuxModifierKeycodes() {
        assertTrue(DesktopKeyMapper.isModifierKey(29));
        assertTrue(DesktopKeyMapper.isModifierKey(42));
        assertTrue(DesktopKeyMapper.isModifierKey(56));
        assertTrue(DesktopKeyMapper.isModifierKey(125));
        assertTrue(DesktopKeyMapper.isModifierKey(58));
        assertFalse(DesktopKeyMapper.isModifierKey(46));
        assertFalse(DesktopKeyMapper.isModifierKey(28));
    }
}
