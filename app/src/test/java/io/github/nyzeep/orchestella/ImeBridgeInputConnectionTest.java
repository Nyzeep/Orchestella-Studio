package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.runtime.contract.InputEvent;
import io.github.nyzeep.orchestella.runtime.contract.KeyEvent;
import io.github.nyzeep.orchestella.runtime.contract.TextCommitEvent;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Test;

/**
 * Unit tests for ImeBridgeInputConnection and IME text / key passthrough.
 *
 * <p>Verifies 100% loss-free transmission of Chinese characters, full-width punctuation,
 * emojis, backspace translation, and focus pan geometry.
 */
public final class ImeBridgeInputConnectionTest {

    private FakeDisplayChannel channel;
    private ImeBridgeInputConnection inputConnection;

    private static class FakeDisplayChannel implements DisplayChannel {
        final List<InputEvent> sentEvents = new ArrayList<>();
        ConnectionState state = ConnectionState.CONNECTED;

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
            if (state != ConnectionState.CONNECTED) {
                return false;
            }
            sentEvents.add(event);
            return true;
        }

        @Override
        public void close() {
            state = ConnectionState.DISCONNECTED;
        }
    }

    @Before
    public void setUp() {
        channel = new FakeDisplayChannel();
        inputConnection = new ImeBridgeInputConnection(channel);
    }

    @Test
    public void testCommitAsciiText() {
        boolean accepted = inputConnection.commitText("echo 'Hello World'\n", 1);
        assertTrue(accepted);
        assertEquals(1, channel.sentEvents.size());

        InputEvent event = channel.sentEvents.get(0);
        assertTrue(event instanceof TextCommitEvent);
        TextCommitEvent textEvent = (TextCommitEvent) event;
        assertEquals("echo 'Hello World'\n", textEvent.text());
        assertTrue(textEvent.timestampNs() > 0);
    }

    @Test
    public void testCommitChineseCharacters() {
        String chineseText = "你好，Linux 图形桌面！";
        boolean accepted = inputConnection.commitText(chineseText, 1);
        assertTrue(accepted);
        assertEquals(1, channel.sentEvents.size());

        TextCommitEvent textEvent = (TextCommitEvent) channel.sentEvents.get(0);
        assertEquals(chineseText, textEvent.text());
    }

    @Test
    public void testCommitFullWidthPunctuation() {
        String fullWidthPunctuation = "【】《》（）！：；？“”‘’——……、";
        boolean accepted = inputConnection.commitText(fullWidthPunctuation, 1);
        assertTrue(accepted);
        assertEquals(1, channel.sentEvents.size());

        TextCommitEvent textEvent = (TextCommitEvent) channel.sentEvents.get(0);
        assertEquals(fullWidthPunctuation, textEvent.text());
    }

    @Test
    public void testCommitEmojiAndSurrogatePairs() {
        String emojiText = "🚀 🐧 💻 🎉 🇨🇳 🛠️";
        boolean accepted = inputConnection.commitText(emojiText, 1);
        assertTrue(accepted);
        assertEquals(1, channel.sentEvents.size());

        TextCommitEvent textEvent = (TextCommitEvent) channel.sentEvents.get(0);
        assertEquals(emojiText, textEvent.text());
    }

    @Test
    public void testCommitMixedComplexText() {
        String mixed = "Orchestella 2026：测试 CJK 混合输入 🚀 (100% 完整) - 路径: /home/droidlayer/";
        boolean accepted = inputConnection.commitText(mixed, 1);
        assertTrue(accepted);
        assertEquals(1, channel.sentEvents.size());

        TextCommitEvent textEvent = (TextCommitEvent) channel.sentEvents.get(0);
        assertEquals(mixed, textEvent.text());
    }

    @Test
    public void testCommitNullOrEmptyTextIsNoop() {
        assertTrue(inputConnection.commitText(null, 1));
        assertTrue(inputConnection.commitText("", 1));
        assertEquals(0, channel.sentEvents.size());
    }

    @Test
    public void testCommitLargeTextIsChunkedSafely() {
        // Build a large text that would exceed single-event wire length
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            sb.append("多字节中文测试段落-").append(i).append("；");
        }
        String largeText = sb.toString();
        assertTrue(largeText.length() > 1000);

        boolean accepted = inputConnection.commitText(largeText, 1);
        assertTrue(accepted);
        assertTrue(channel.sentEvents.size() >= 2);

        // Reassemble and verify complete text is preserved 100% without loss
        StringBuilder reassembled = new StringBuilder();
        for (InputEvent ev : channel.sentEvents) {
            assertTrue(ev instanceof TextCommitEvent);
            TextCommitEvent tc = (TextCommitEvent) ev;
            // Ensure each individual chunk does not exceed wire serialization constraint
            assertNotNull(tc.serialize());
            reassembled.append(tc.text());
        }
        assertEquals(largeText, reassembled.toString());
    }

    @Test public void emojiAtChunkBoundaryRemainsAWholeCodePointOnWire() {
        String text = "a".repeat(ImeBridgeInputConnection.MAX_SAFE_CHUNK_CHARS - 1) + "😀" + "b".repeat(410);
        assertTrue(inputConnection.commitText(text, 1));
        StringBuilder decoded = new StringBuilder();
        for (InputEvent event : channel.sentEvents) {
            String chunk = ((TextCommitEvent) event).text();
            assertFalse(Character.isHighSurrogate(chunk.charAt(chunk.length() - 1)));
            assertFalse(Character.isLowSurrogate(chunk.charAt(0)));
            decoded.append(new String(chunk.getBytes(java.nio.charset.StandardCharsets.UTF_8), java.nio.charset.StandardCharsets.UTF_8));
        }
        assertEquals(text, decoded.toString());
    }

    @Test public void compositionBackspaceAndCommitStayLocalUntilFinalCandidate() {
        inputConnection.setComposingText("ni", 1);
        inputConnection.deleteSurroundingText(1, 0);
        assertEquals("n", inputConnection.getTextBeforeCursor(10, 0));
        assertEquals(0, channel.sentEvents.size());
        inputConnection.commitText("你", 1);
        inputConnection.finishComposingText();
        assertEquals(1, channel.sentEvents.size());
        assertEquals("你", ((TextCommitEvent) channel.sentEvents.get(0)).text());
    }

    @Test public void failedChunkStopsFurtherSends() {
        final int[] sends = {0};
        DisplayChannel failing = new FakeDisplayChannel() {
            @Override public boolean sendInputEvent(InputEvent event) { return ++sends[0] < 2; }
        };
        ImeBridgeInputConnection connection = new ImeBridgeInputConnection(failing);
        assertFalse(connection.commitText("x".repeat(1600), 1));
        assertEquals(2, sends[0]);
    }

    @Test
    public void testDeleteSurroundingTextTranslatesToBackspace() {
        // Calling deleteSurroundingText(2, 0) should send 2 Backspace key events (press + release)
        boolean accepted = inputConnection.deleteSurroundingText(2, 0);
        assertTrue(accepted);
        // 2 deletions -> 2 presses + 2 releases = 4 events
        assertEquals(4, channel.sentEvents.size());

        for (int i = 0; i < 4; i++) {
            InputEvent ev = channel.sentEvents.get(i);
            assertTrue(ev instanceof KeyEvent);
            KeyEvent ke = (KeyEvent) ev;
            assertEquals(14, ke.keyCode()); // Linux KEY_BACKSPACE
            if (i % 2 == 0) {
                assertEquals(KeyEvent.Action.PRESS, ke.action());
            } else {
                assertEquals(KeyEvent.Action.RELEASE, ke.action());
            }
        }
    }

    @Test
    public void testDisconnectedChannelReturnsFalse() {
        channel.close();
        boolean accepted = inputConnection.commitText("Hello", 1);
        assertFalse(accepted);
    }

    @Test
    public void testSoftKeyboardFocusPanCalculation() {
        // Viewport: 1080 x 2400. Content: 1920 x 1080. ScaleType: FIT_CENTER.
        // Viewport aspect calculator gives dest=[0, 896, 1080x608] (letterbox bars top/bottom).
        ViewportAspectCalculator.ViewportMapping mapping =
                ViewportAspectCalculator.calculate(1920, 1080, 1080, 2400);

        // Let's say input focus in content is at (960, 1000) (near the bottom of content)
        float[] focusViewport = mapping.mapContentToViewport(960, 1000);
        float vy = focusViewport[1];

        // Soft keyboard appears with height 1000px (occupying viewport from y=1400 to 2400)
        int keyboardHeight = 1000;
        int viewportHeight = 2400;

        float panOffset = ImeBridgeInputConnection.calculateFocusPanOffset(
                vy, keyboardHeight, viewportHeight, 32.0f);

        // vy (approx 1459px) will be within the occluded keyboard area (ceiling at 1368px) -> must produce negative pan translation (pushed up)
        assertTrue("panOffset must be negative (shift upward)", panOffset < 0);
        float finalVisualY = vy + panOffset;
        assertTrue("visual Y must be above the keyboard ceiling",
                finalVisualY <= (viewportHeight - keyboardHeight - 32.0f));
    }

    @Test
    public void testSoftKeyboardFocusPanNotNeededWhenAboveKeyboard() {
        // Focus is at top of screen (y = 200)
        float panOffset = ImeBridgeInputConnection.calculateFocusPanOffset(
                200.0f, 800, 2400, 32.0f);
        assertEquals(0.0f, panOffset, 0.001f);
    }

    @Test
    public void virtualCtrlModifierTurnsCommitTextIntoCtrlShortcutAndConsumesLatch() {
        ModifierKeyStateMachine sm = new ModifierKeyStateMachine();
        final int[] consumedCallbacks = {0};
        ImeBridgeInputConnection conn = new ImeBridgeInputConnection(channel, sm, () -> consumedCallbacks[0]++);

        sm.onModifierClicked(ModifierKeyStateMachine.ModifierKey.CTRL, 100L);
        assertTrue(conn.commitText("c", 1));

        assertEquals(2, channel.sentEvents.size());
        KeyEvent press = (KeyEvent) channel.sentEvents.get(0);
        KeyEvent release = (KeyEvent) channel.sentEvents.get(1);
        assertEquals(KeyEvent.Action.PRESS, press.action());
        assertEquals(KeyEvent.KEY_C, press.keyCode());
        assertEquals(KeyEvent.MOD_CTRL, press.modifiers());
        assertEquals(KeyEvent.Action.RELEASE, release.action());
        assertEquals(KeyEvent.KEY_C, release.keyCode());
        assertEquals(KeyEvent.MOD_CTRL, release.modifiers());

        assertEquals(ModifierKeyStateMachine.ModifierState.RELEASED,
                sm.getState(ModifierKeyStateMachine.ModifierKey.CTRL));
        assertEquals(1, consumedCallbacks[0]);
    }

    @Test
    public void virtualSuperAndAltShortcutsWorkFromCommitText() {
        ModifierKeyStateMachine sm = new ModifierKeyStateMachine();
        ImeBridgeInputConnection conn = new ImeBridgeInputConnection(channel, sm, null);

        // Super + Space
        sm.onModifierClicked(ModifierKeyStateMachine.ModifierKey.SUPER, 100L);
        assertTrue(conn.commitText(" ", 1));
        KeyEvent superSpace = (KeyEvent) channel.sentEvents.get(0);
        assertEquals(KeyEvent.KEY_SPACE, superSpace.keyCode());
        assertEquals(KeyEvent.MOD_SUPER, superSpace.modifiers());

        // Alt + Tab
        channel.sentEvents.clear();
        sm.onModifierClicked(ModifierKeyStateMachine.ModifierKey.ALT, 200L);
        assertTrue(conn.commitText("\t", 1));
        KeyEvent altTab = (KeyEvent) channel.sentEvents.get(0);
        assertEquals(KeyEvent.KEY_TAB, altTab.keyCode());
        assertEquals(KeyEvent.MOD_ALT, altTab.modifiers());
    }

    @Test
    public void chineseImeCommitPassesThroughTextCommitEvenWhenModifierLatched() {
        ModifierKeyStateMachine sm = new ModifierKeyStateMachine();
        ImeBridgeInputConnection conn = new ImeBridgeInputConnection(channel, sm, null);
        sm.onModifierClicked(ModifierKeyStateMachine.ModifierKey.CTRL, 100L);

        assertTrue(conn.commitText("你好", 1));
        assertEquals(1, channel.sentEvents.size());
        assertTrue(channel.sentEvents.get(0) instanceof TextCommitEvent);
        assertEquals("你好", ((TextCommitEvent) channel.sentEvents.get(0)).text());
    }

    @Test
    public void sendMappedKeyMergesPhysicalAndVirtualModifiersAndConsumesLatch() {
        ModifierKeyStateMachine sm = new ModifierKeyStateMachine();
        final int[] consumed = {0};
        ImeBridgeInputConnection conn = new ImeBridgeInputConnection(channel, sm, () -> consumed[0]++);
        sm.onModifierClicked(ModifierKeyStateMachine.ModifierKey.CTRL, 100L);

        // Android KEYCODE_V = 50 -> Linux 47, combined with physical Shift
        assertTrue(conn.sendMappedKey(50, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.META_SHIFT_ON));
        assertTrue(conn.sendMappedKey(50, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.META_SHIFT_ON));

        assertEquals(2, channel.sentEvents.size());
        KeyEvent down = (KeyEvent) channel.sentEvents.get(0);
        KeyEvent up = (KeyEvent) channel.sentEvents.get(1);
        assertEquals(47, down.keyCode());
        assertEquals(KeyEvent.MOD_CTRL | KeyEvent.MOD_SHIFT, down.modifiers());
        assertEquals(KeyEvent.MOD_SHIFT, up.modifiers());
        assertEquals(1, consumed[0]);
    }

    @Test
    public void rejectionMessageUsesUpdatedCopyWithoutObsoleteUnicodeDisclaimer() {
        DisplayChannel rejecting = new FakeDisplayChannel() {
            @Override public boolean sendInputEvent(InputEvent event) { return false; }
        };
        ImeBridgeInputConnection conn = new ImeBridgeInputConnection(rejecting);
        final String[] captured = {null};
        conn.setUnsupportedInputListener(msg -> captured[0] = msg);

        assertFalse(conn.commitText("测试", 1));
        assertEquals("桌面输入通道暂不可用，请稍后重试", captured[0]);
        assertFalse(captured[0].contains("Unicode 输入请先使用 Linux 终端"));
    }
}
