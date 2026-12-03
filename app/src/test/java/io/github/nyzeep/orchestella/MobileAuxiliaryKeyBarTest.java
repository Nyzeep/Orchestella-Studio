package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.text.TextPaint;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/**
 * Auxiliary key button behavior through a bound terminal and its PTY input sink.
 */
@RunWith(AndroidJUnit4.class)
@Config(sdk = 35)
public final class MobileAuxiliaryKeyBarTest {

    private ByteArrayOutputStream ptyStream;
    private Context context;
    private ModernTerminalView terminalView;
    private MobileAuxiliaryKeyBar keyBar;
    private StickyModifierStateMachine modifiers;

    @Before
    public void setUp() {
        context = ApplicationProvider.getApplicationContext();
        ptyStream = new ByteArrayOutputStream();
        TerminalInputSink inputSink = bytes -> ptyStream.write(bytes, 0, bytes.length);
        modifiers = new StickyModifierStateMachine();
        terminalView = new ModernTerminalView(context);
        terminalView.setInputSink(inputSink);
        terminalView.setStickyStateMachine(modifiers);
        terminalView.setTerminalInputEnabled(true);
        keyBar = new MobileAuxiliaryKeyBar(context);
        keyBar.setInputSink(inputSink);
        keyBar.setStateMachine(modifiers);
        keyBar.setTerminalView(terminalView);
    }

    @Test
    public void testCalculateTargetBottomPaddingWithImeExpanded() {
        // Soft keyboard is visible with 850px height, nav bar is 48px
        int targetPadding = MobileAuxiliaryKeyBar.calculateTargetBottomPadding(850, 48);
        assertEquals(850, targetPadding);
    }

    @Test
    public void testCalculateTargetBottomPaddingWithImeRetracted() {
        // Soft keyboard is closed (imeBottom = 0), nav bar is 48px
        int targetPadding = MobileAuxiliaryKeyBar.calculateTargetBottomPadding(0, 48);
        assertEquals(48, targetPadding);
    }

    @Test
    public void testCalculateTargetBottomPaddingWithFullscreenEdgeToEdge() {
        // Both keyboard and nav bar are 0 (e.g., gesture navigation or full screen)
        int targetPadding = MobileAuxiliaryKeyBar.calculateTargetBottomPadding(0, 0);
        assertEquals(0, targetPadding);
    }

    @Test
    public void testCalculateTargetBottomPaddingWithNegativeValuesSafeguard() {
        int targetPadding = MobileAuxiliaryKeyBar.calculateTargetBottomPadding(-1, -10);
        assertEquals(0, targetPadding);
    }

    @Test
    public void testShouldCollapseAuxiliaryBarOnlyWhenLandscapeImeCrushesViewport() {
        // Portrait 2400px with 850px IME leaves plenty of height -> keep auxiliary bar.
        org.junit.Assert.assertFalse(
                TerminalActivity.shouldCollapseAuxiliaryBarForViewport(2400, 90, 850, 192, 288));
        // Landscape 1080px without IME -> keep auxiliary bar.
        org.junit.Assert.assertFalse(
                TerminalActivity.shouldCollapseAuxiliaryBarForViewport(1080, 90, 0, 192, 288));
        // Landscape 1080px with 760px IME would crush viewport below 288px -> collapse auxiliary bar.
        org.junit.Assert.assertTrue(
                TerminalActivity.shouldCollapseAuxiliaryBarForViewport(1080, 90, 760, 192, 288));
    }

    @Test public void visibleControlAndFunctionKeysReachTheSameTerminalConnection() {
        TerminalInputConnection connection = terminalView.getCurrentInputConnection();
        connection.setComposingText("nihao", 1);
        for (String label : new String[]{"^C", "^D", "^Z", "^L", "^A", "^E"}) clickKey(label);
        for (int number = 1; number <= 12; number++) clickKey("F" + number);

        assertEquals("", connection.getTextBeforeCursor(20, 0));
        assertEquals("\u0003\u0004\u001a\u000c\u0001\u0005\u001bOP\u001bOQ\u001bOR\u001bOS"
                + "\u001b[15~\u001b[17~\u001b[18~\u001b[19~\u001b[20~\u001b[21~\u001b[23~\u001b[24~",
                new String(ptyStream.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test public void lockedModifiersApplyToAuxiliaryArrowsControlKeysAndHardwareLetters() {
        clickKey("CTRL");
        clickKey("CTRL");
        clickKey("ALT");
        clickKey("ALT");
        terminalView.getCurrentInputConnection().setComposingText("nihao", 1);
        clickKey("←");
        clickKey("^L");
        terminalView.getCurrentInputConnection().sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_R);

        assertEquals(StickyModifierStateMachine.State.LOCKED,
                modifiers.getState(StickyModifierStateMachine.Modifier.CTRL));
        assertEquals(StickyModifierStateMachine.State.LOCKED,
                modifiers.getState(StickyModifierStateMachine.Modifier.ALT));
        assertArrayEquals(new byte[]{0x1b, '[', '1', ';', '7', 'D', 0x1b, 12, 0x1b, 18}, ptyStream.toByteArray());
    }

    @Test public void auxiliaryEscapeDropsCompositionAndSendsOnlyEscape() {
        TerminalInputConnection connection = terminalView.getCurrentInputConnection();
        connection.setComposingText("nihao", 1);
        clickKey("ESC");

        assertEquals("", connection.getTextBeforeCursor(20, 0));
        assertArrayEquals(new byte[]{0x1b}, ptyStream.toByteArray());
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void narrowViewportClipsPreeditAtTheAnchorUntilAuxiliaryEscape() {
        TerminalCompositionOverlay overlay = new TerminalCompositionOverlay();
        TerminalInputConnection connection = terminalView.getCurrentInputConnection();
        connection.setComposingListener(overlay::update);
        connection.setComposingText("W", 1);
        TextPaint style = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        style.setTextSize(20f);
        Bitmap frame = Bitmap.createBitmap(20, 96, Bitmap.Config.ARGB_8888);

        overlay.draw(new Canvas(frame), style, 4f, 4f, 24f, 32f, 4f, 9f, 0f, 96f, Color.WHITE, Color.BLACK);

        assertEquals(255, Color.alpha(frame.getPixel(5, 6)));
        assertEquals(Color.TRANSPARENT, frame.getPixel(9, 6));
        assertEquals(Color.TRANSPARENT, frame.getPixel(5, 70));
        assertEquals(0, ptyStream.size());
        clickKey("ESC");
        assertTrue(overlay.isEmpty());
        assertArrayEquals(new byte[]{0x1b}, ptyStream.toByteArray());
    }

    @Test public void holdingEnterWhileCancellingCompositionCannotSubmitTheGuestLine() {
        terminalView.getCurrentInputConnection().setComposingText("nihao", 1);
        assertTrue(terminalView.dispatchKeyEvent(new KeyEvent(10, 10, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0)));
        assertTrue(terminalView.dispatchKeyEvent(new KeyEvent(10, 530, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 1)));
        assertTrue(terminalView.dispatchKeyEvent(new KeyEvent(10, 580, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0)));
        assertEquals(0, ptyStream.size());

        assertTrue(terminalView.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)));
        assertArrayEquals(new byte[]{0x0d}, ptyStream.toByteArray());
    }

    @Test public void holdingBackspaceAfterClearingPreeditDoesNotDeleteGuestText() {
        TerminalInputConnection connection = terminalView.getCurrentInputConnection();
        connection.setComposingText("ni", 1);
        assertTrue(terminalView.dispatchKeyEvent(new KeyEvent(10, 10, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL, 0)));
        assertEquals("n", connection.getTextBeforeCursor(20, 0));
        assertTrue(terminalView.dispatchKeyEvent(new KeyEvent(10, 530, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL, 1)));
        assertEquals("", connection.getTextBeforeCursor(20, 0));
        assertTrue(terminalView.dispatchKeyEvent(new KeyEvent(10, 580, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL, 2)));
        assertTrue(terminalView.dispatchKeyEvent(new KeyEvent(10, 590, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL, 0)));
        assertEquals(0, ptyStream.size());

        assertTrue(terminalView.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)));
        assertArrayEquals(new byte[]{0x7f}, ptyStream.toByteArray());
    }

    @Test public void pasteCannotBypassConfirmationWhenTheBarIsUnbound() {
        ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
        clipboard.setPrimaryClip(ClipData.newPlainText("test", "first\nsecond"));
        keyBar.setTerminalView(null);
        clickKey("PASTE");

        assertEquals(0, ptyStream.size());
    }

    private void clickKey(String label) {
        Button key = findKey(keyBar, label);
        assertNotNull(label, key);
        assertTrue(key.performClick());
    }

    private static Button findKey(View view, String label) {
        if (view instanceof Button button && label.contentEquals(button.getText())) return button;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                Button key = findKey(group.getChildAt(i), label);
                if (key != null) return key;
            }
        }
        return null;
    }
}
