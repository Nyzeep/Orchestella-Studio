package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import io.github.nyzeep.orchestella.StickyModifierStateMachine.Modifier;
import io.github.nyzeep.orchestella.StickyModifierStateMachine.State;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Test;

/**
 * Unit tests for TerminalInputConnection verifying direct translation of IME input,
 * key events, backspace, enter, and sticky modifiers to raw PTY byte streams.
 */
public final class TerminalInputConnectionTest {

    private ByteArrayOutputStream ptyStream;
    private TerminalInputSink inputSink;
    private StickyModifierStateMachine stickyStateMachine;
    private TerminalInputConnection inputConnection;

    @Test
    public void pasteReturnsFalseWhenTheTransportRejectsIt() {
        TerminalInputSink saturated = new TerminalInputSink() {
            @Override public void sendBytes(byte[] bytes) {
                throw new AssertionError("paste must ask whether the queue accepted it");
            }
            @Override public boolean trySendBytes(byte[] bytes) { return false; }
        };
        TerminalInputConnection connection = new TerminalInputConnection(
                saturated, new StickyModifierStateMachine(), (accent, base) -> 0);

        assertFalse(connection.pasteText("echo ready"));
    }

    @Before
    public void setUp() {
        ptyStream = new ByteArrayOutputStream();
        inputSink = new TerminalInputSink() {
            @Override
            public void sendBytes(byte[] bytes) {
                if (bytes != null) {
                    ptyStream.write(bytes, 0, bytes.length);
                }
            }
        };
        stickyStateMachine = new StickyModifierStateMachine();
        inputConnection = new TerminalInputConnection(inputSink, stickyStateMachine,
                (accent, base) -> {
                    if (accent == 0x00b4 && base == 'e') return 0x00e9;
                    if (accent == 0x00b4 && base == ' ') return 0x00b4;
                    return 0;
                });
    }

    @Test
    public void testCommitAsciiCharactersWithNewlineTranslatesToCarriageReturn() {
        boolean accepted = inputConnection.commitText("ls -l\n", 1);
        assertTrue(accepted);

        byte[] expected = new byte[]{0x6c, 0x73, 0x20, 0x2d, 0x6c, 0x0d};
        assertArrayEquals(expected, ptyStream.toByteArray());
    }

    @Test
    public void testCommitUtf8MultibyteCharacters() {
        boolean accepted = inputConnection.commitText("你好\n", 1);
        assertTrue(accepted);

        byte[] chineseBytes = "你好".getBytes(StandardCharsets.UTF_8);
        byte[] expected = new byte[chineseBytes.length + 1];
        System.arraycopy(chineseBytes, 0, expected, 0, chineseBytes.length);
        expected[expected.length - 1] = 0x0d;

        assertArrayEquals(expected, ptyStream.toByteArray());
    }

    @Test
    public void testDeleteSurroundingTextSendsDelBytes() {
        boolean accepted = inputConnection.deleteSurroundingText(2, 0);
        assertTrue(accepted);

        byte[] expected = new byte[]{(byte) 0x7f, (byte) 0x7f};
        assertArrayEquals(expected, ptyStream.toByteArray());
    }

    @Test
    public void testKeyEventBackspaceSendsDelByte() {
        boolean accepted = inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL);
        assertTrue(accepted);

        assertArrayEquals(new byte[]{(byte) 0x7f}, ptyStream.toByteArray());
    }

    @Test
    public void testKeyEventEnterSendsCarriageReturn() {
        boolean accepted = inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER);
        assertTrue(accepted);

        assertArrayEquals(new byte[]{0x0d}, ptyStream.toByteArray());
    }

    @Test
    public void testKeyEventTabSendsTabByte() {
        boolean accepted = inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB);
        assertTrue(accepted);

        assertArrayEquals(new byte[]{'\t'}, ptyStream.toByteArray());
    }

    @Test
    public void testKeyEventDirectionArrowsSendAnsiSequences() {
        inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP);
        inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN);
        inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT);
        inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT);

        String expected = "\u001B[A\u001B[B\u001B[D\u001B[C";
        assertEquals(expected, new String(ptyStream.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test
    public void testStickyCtrlModifierWithCommitText() {
        // User clicked CTRL on auxiliary bar -> LATCHED
        stickyStateMachine.onModifierClicked(Modifier.CTRL);
        assertTrue(stickyStateMachine.isCtrlActive());

        // IME commits 'c' -> should produce 0x03 (SIGINT) and consume modifier
        boolean accepted = inputConnection.commitText("c", 1);
        assertTrue(accepted);

        assertArrayEquals(new byte[]{0x03}, ptyStream.toByteArray());
        assertFalse(stickyStateMachine.isCtrlActive());
        assertEquals(State.OFF, stickyStateMachine.getState(Modifier.CTRL));
    }

    @Test
    public void testStickyCtrlModifierWithKeyEvent() {
        stickyStateMachine.onModifierClicked(Modifier.CTRL);
        assertTrue(stickyStateMachine.isCtrlActive());

        // Press 'd' -> EOF (0x04)
        boolean accepted = inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_D);
        assertTrue(accepted);

        assertArrayEquals(new byte[]{0x04}, ptyStream.toByteArray());
        assertFalse(stickyStateMachine.isCtrlActive());
    }

    @Test
    public void testHardwareModifierKeysWithHandleKeyEvent() {
        // Hardware physical Ctrl+C
        boolean ctrlC = inputConnection.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C, 'c', true, false);
        assertTrue(ctrlC);
        assertArrayEquals(new byte[]{0x03}, ptyStream.toByteArray());

        ptyStream.reset();
        // Hardware physical Alt+B
        boolean altB = inputConnection.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_B, 'b', false, true);
        assertTrue(altB);
        assertArrayEquals(new byte[]{0x1B, 'b'}, ptyStream.toByteArray());
    }

    @Test
    public void testStickyAltModifierWithCommitText() {
        stickyStateMachine.onModifierClicked(Modifier.ALT);
        assertTrue(stickyStateMachine.isAltActive());

        // IME commits 'f' -> ESC + 'f'
        boolean accepted = inputConnection.commitText("f", 1);
        assertTrue(accepted);

        assertArrayEquals(new byte[]{0x1B, 'f'}, ptyStream.toByteArray());
        assertFalse(stickyStateMachine.isAltActive());
        assertEquals(State.OFF, stickyStateMachine.getState(Modifier.ALT));
    }

    @Test
    public void testPerformEditorActionSendsCarriageReturn() {
        boolean handledSend = inputConnection.performEditorAction(EditorInfo.IME_ACTION_SEND);
        boolean handledDone = inputConnection.performEditorAction(EditorInfo.IME_ACTION_DONE);

        assertTrue(handledSend);
        assertTrue(handledDone);
        assertArrayEquals(new byte[]{0x0d, 0x0d}, ptyStream.toByteArray());
    }

    @Test public void editorGoSubmitsTheVisibleCompositionAndEnterExactlyOnce() {
        inputConnection.commitText("echo ", 1);
        inputConnection.setComposingText("te", 1);
        inputConnection.setComposingText("test", 1);
        assertTrue(inputConnection.performEditorAction(EditorInfo.IME_ACTION_GO));
        assertTrue(inputConnection.finishComposingText());
        assertEquals("echo test\r", ptyStream.toString(StandardCharsets.UTF_8));
    }

    @Test public void editorGoNeverSubmitsThePreviousLineWhenPasteConfirmationIsPending() {
        List<String> intercepted = new ArrayList<>();
        inputConnection.setBulkCommitHandler(text -> intercepted.add(text));
        inputConnection.setComposingText("first\nsecond", 1);
        assertTrue(inputConnection.performEditorAction(EditorInfo.IME_ACTION_GO));
        assertEquals(List.of("first\nsecond"), intercepted);
        assertEquals(0, ptyStream.size());
    }

    @Test public void editorGoRetainsTheWholeCompositionWhenTheInputQueueIsFull() {
        List<String> attempts = new ArrayList<>();
        TerminalInputSink sink = new TerminalInputSink() {
            @Override public void sendBytes(byte[] bytes) { throw new AssertionError(); }
            @Override public boolean trySendBytes(byte[] bytes) {
                attempts.add(new String(bytes, StandardCharsets.UTF_8));
                return attempts.size() > 1;
            }
        };
        TerminalInputConnection editor = new TerminalInputConnection(
                sink, stickyStateMachine, (accent, base) -> 0);
        editor.setComposingText("pwd", 1);
        assertFalse(editor.performEditorAction(EditorInfo.IME_ACTION_GO));
        assertEquals("pwd", editor.getTextBeforeCursor(8, 0));
        assertTrue(editor.performEditorAction(EditorInfo.IME_ACTION_GO));
        assertEquals(List.of("pwd\r", "pwd\r"), attempts);
        assertEquals("", editor.getTextBeforeCursor(8, 0));
    }

    @Test public void compositionReplacementCommitsExactlyOnce() {
        inputConnection.setComposingText("n", 1);
        inputConnection.setComposingText("ni", 1);
        inputConnection.setComposingText("你", 1);
        assertEquals("你", inputConnection.getTextBeforeCursor(10, 0));
        assertEquals(0, ptyStream.size());
        inputConnection.finishComposingText();
        inputConnection.finishComposingText();
        assertEquals("你", new String(ptyStream.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test public void committingCandidateReplacesCompositionAndDoesNotDoubleSend() {
        inputConnection.setComposingText("ni", 1);
        inputConnection.commitText("你", 1);
        inputConnection.finishComposingText();
        assertEquals("你", new String(ptyStream.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test public void escapeAndNavigationDiscardCompositionBeforeSendingTheKey() {
        inputConnection.setComposingText("nihao", 1);
        assertTrue(inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE));
        assertEquals("", inputConnection.getTextBeforeCursor(20, 0));

        inputConnection.setComposingText("zaijian", 1);
        assertTrue(inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT));
        assertEquals("", inputConnection.getTextBeforeCursor(20, 0));
        assertArrayEquals(new byte[]{0x1b, 0x1b, '[', 'D'}, ptyStream.toByteArray());
    }

    @Test public void enterDiscardsUnclaimedCompositionBeforeASecondEnterReachesTheGuest() {
        inputConnection.setComposingText("nihao", 1);
        assertTrue(inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER));
        assertEquals("", inputConnection.getTextBeforeCursor(20, 0));
        assertEquals(0, ptyStream.size());

        assertTrue(inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER));
        assertArrayEquals(new byte[]{0x0d}, ptyStream.toByteArray());
    }

    @Test public void modifiedEnterCancelsPreeditWithoutSubmittingTheGuestLine() {
        stickyStateMachine.onModifierClicked(Modifier.ALT, 1000);
        inputConnection.setComposingText("nihao", 1);

        assertTrue(inputConnection.sendKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_NUMPAD_ENTER,
                KeyEvent.META_SHIFT_ON, meta -> 0));
        assertEquals("", inputConnection.getTextBeforeCursor(20, 0));
        assertEquals(0, ptyStream.size());
        assertEquals(State.LATCHED, stickyStateMachine.getState(Modifier.ALT));

        assertTrue(inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER));
        assertArrayEquals(new byte[]{0x1b, 0x0d}, ptyStream.toByteArray());
        assertEquals(State.OFF, stickyStateMachine.getState(Modifier.ALT));
    }

    @Test public void hardwareBackspaceEditsCompositionLocally() {
        inputConnection.setComposingText("ni😀", 1);
        assertTrue(inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL));
        assertEquals("ni", inputConnection.getTextBeforeCursor(20, 0));
        assertEquals(0, ptyStream.size());
    }

    @Test public void pasteDiscardsAnyPreeditWithoutSendingItToTheGuest() {
        inputConnection.setComposingText("nihao", 1);
        inputConnection.setTerminalModes(() -> false, () -> true);
        assertTrue(inputConnection.pasteText("hello"));
        assertEquals("", inputConnection.getTextBeforeCursor(20, 0));
        assertArrayEquals("\u001b[200~hello\u001b[201~".getBytes(StandardCharsets.UTF_8), ptyStream.toByteArray());
    }

    @Test public void composingListenerTracksTextAndUtf16CaretWithoutWritingToTheGuest() {
        List<String> previews = new ArrayList<>();
        inputConnection.setComposingListener((text, cursor) -> previews.add(text + ":" + cursor));
        inputConnection.setComposingText("ni😀", 1);
        inputConnection.setSelection(2, 2);
        inputConnection.deleteSurroundingTextInCodePoints(0, 1);
        assertEquals(List.of("ni😀:4", "ni😀:2", "ni:2"), previews);
        assertEquals(0, ptyStream.size());

        inputConnection.commitText("你好", 1);
        assertEquals(List.of("ni😀:4", "ni😀:2", "ni:2", ":0"), previews);
        assertArrayEquals("你好".getBytes(StandardCharsets.UTF_8), ptyStream.toByteArray());
    }

    @Test public void compositionSelectionAndCursorQueriesPreserveSupplementaryCharacters() {
        inputConnection.setComposingText("a😀b", 1);
        assertFalse(inputConnection.setSelection(2, 2));
        assertFalse(inputConnection.setSelection(1, 3));
        assertEquals("a😀b", inputConnection.getTextBeforeCursor(20, 0));
        assertEquals("", inputConnection.getSelectedText(0));

        assertTrue(inputConnection.setSelection(1, 1));
        assertEquals("", inputConnection.getTextAfterCursor(1, 0));
        assertEquals("😀", inputConnection.getTextAfterCursor(2, 0));
        assertTrue(inputConnection.setSelection(3, 3));
        assertEquals("", inputConnection.getTextBeforeCursor(1, 0));
        assertEquals("😀", inputConnection.getTextBeforeCursor(2, 0));

        assertTrue(inputConnection.deleteSurroundingText(1, 0));
        assertEquals("a", inputConnection.getTextBeforeCursor(20, 0));
        assertEquals("b", inputConnection.getTextAfterCursor(20, 0));
        assertEquals(0, ptyStream.size());
    }

    @Test public void codePointDeletionWithUnpairedSurrogateLeavesPreeditAndPtyIntact() {
        List<String> previews = new ArrayList<>();
        inputConnection.setComposingListener((text, cursor) -> previews.add(text));
        String preedit = "n" + Character.MIN_HIGH_SURROGATE;
        inputConnection.setComposingText(preedit, 1);

        assertTrue(inputConnection.deleteSurroundingTextInCodePoints(3, 0));
        assertEquals(preedit, inputConnection.getTextBeforeCursor(20, 0));
        assertEquals(List.of(preedit), previews);
        assertEquals(0, ptyStream.size());
    }

    @Test public void explicitFinishAndCloseBothRemoveThePreview() {
        List<String> previews = new ArrayList<>();
        inputConnection.setComposingListener((text, cursor) -> previews.add(text));
        inputConnection.setComposingText("你", 1);
        inputConnection.finishComposingText();
        inputConnection.setComposingText("hao", 1);
        inputConnection.closeConnection();
        assertEquals(List.of("你", "", "hao", ""), previews);
        assertArrayEquals("你".getBytes(StandardCharsets.UTF_8), ptyStream.toByteArray());
    }

    @Test public void imeCommitCanBeConsumedByThePasteGuardWithoutChangingOrdinaryEnter() {
        List<String> bulkCommits = new ArrayList<>();
        inputConnection.setBulkCommitHandler(text -> {
            if (!text.contains("\n")) return false;
            bulkCommits.add(text);
            return true;
        });
        inputConnection.setComposingText("nihao", 1);
        assertTrue(inputConnection.commitText("first\nsecond", 1));
        assertEquals(List.of("first\nsecond"), bulkCommits);
        assertEquals("", inputConnection.getTextBeforeCursor(20, 0));
        assertEquals(0, ptyStream.size());

        assertTrue(inputConnection.commitText("\n", 1));
        assertEquals(0, ptyStream.size());
        assertTrue(inputConnection.performEditorAction(EditorInfo.IME_ACTION_GO));
        assertTrue(inputConnection.commitText("你", 1));
        assertArrayEquals("\r你".getBytes(StandardCharsets.UTF_8), ptyStream.toByteArray());
        assertEquals(List.of("first\nsecond", "\n"), bulkCommits);
    }

    @Test public void imeShortcutUsesContextMenuEvenWhenPasteWaitsForConfirmation() {
        List<Integer> actions = new ArrayList<>();
        inputConnection.setContextMenuHandler(id -> {
            actions.add(id);
            return false;
        });
        int meta = KeyEvent.META_CTRL_ON | KeyEvent.META_SHIFT_ON;
        assertTrue(inputConnection.sendKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_V, meta, ignored -> 'V'));
        assertTrue(inputConnection.sendKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_V, meta, ignored -> 'V'));
        assertEquals(List.of(android.R.id.paste), actions);
        assertEquals(0, ptyStream.size());
    }

    @Test public void composingBackspaceStaysLocalUntilGuestDeletionIsRequired() {
        inputConnection.setComposingText("ab😀", 1);
        assertTrue(inputConnection.deleteSurroundingTextInCodePoints(1, 0));
        assertEquals("ab", inputConnection.getTextBeforeCursor(20, 0));
        assertEquals(0, ptyStream.size());
        assertTrue(inputConnection.deleteSurroundingText(3, 0));
        assertArrayEquals(new byte[]{0x7f}, ptyStream.toByteArray());
        assertFalse(inputConnection.deleteSurroundingText(-1, 0));
    }

    @Test public void composingCandidateCommitsVerbatimWhileAltStaysLockedForTerminalKeys() {
        stickyStateMachine.onModifierClicked(Modifier.ALT, 1000);
        stickyStateMachine.onModifierClicked(Modifier.ALT, 1100);
        inputConnection.setComposingText("nihao", 1);
        assertEquals(0, ptyStream.size());

        assertTrue(inputConnection.commitText("你好😀", 1));
        assertEquals("", inputConnection.getTextBeforeCursor(20, 0));
        assertArrayEquals("你好😀".getBytes(StandardCharsets.UTF_8), ptyStream.toByteArray());
        assertEquals(State.LOCKED, stickyStateMachine.getState(Modifier.ALT));

        assertTrue(inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_B, 'b'));
        assertArrayEquals("你好😀\u001bb".getBytes(StandardCharsets.UTF_8), ptyStream.toByteArray());
    }

    @Test public void ctrlAndAltCombineWithFullUnicodeAndConsumeOnce() {
        stickyStateMachine.onModifierClicked(Modifier.CTRL);
        stickyStateMachine.onModifierClicked(Modifier.ALT);
        inputConnection.commitText("cx", 1);
        assertArrayEquals(new byte[]{0x1b, 3, 'x'}, ptyStream.toByteArray());
        ptyStream.reset();
        stickyStateMachine.onModifierClicked(Modifier.ALT);
        inputConnection.commitText("😀", 1);
        assertEquals("\u001b😀", new String(ptyStream.toByteArray(), StandardCharsets.UTF_8));
        assertFalse(stickyStateMachine.isAltActive());
    }

    @Test public void lockedCtrlPreservesUnmappedUnicodeRatherThanTruncating() {
        stickyStateMachine.onModifierClicked(Modifier.CTRL, 1000);
        stickyStateMachine.onModifierClicked(Modifier.CTRL, 1100);
        inputConnection.commitText("你好", 1);
        assertEquals("你好", new String(ptyStream.toByteArray(), StandardCharsets.UTF_8));
        assertTrue(stickyStateMachine.isCtrlActive());
    }

    @Test public void arrowsHonorApplicationModeAndCombinedModifiers() {
        inputConnection.setTerminalModes(() -> true, () -> false);
        inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP);
        stickyStateMachine.onModifierClicked(Modifier.CTRL);
        inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT);
        inputConnection.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, 0, true, true, true);
        assertEquals("\u001bOA\u001b[1;5D\u001b[1;8C", new String(ptyStream.toByteArray(), StandardCharsets.UTF_8));
        assertFalse(stickyStateMachine.isCtrlActive());
    }

    @Test public void realTabShiftTabAndFunctionKeysReachGuest() {
        inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB);
        inputConnection.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB, 0, false, false, true);
        inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F1);
        inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F12);
        assertEquals("\t\u001b[Z\u001bOP\u001b[24~", new String(ptyStream.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test public void hardwareControlAndAltShortcutsEncodeKnownShellBindings() {
        int[] controlKeys = {KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_D, KeyEvent.KEYCODE_Z,
                KeyEvent.KEYCODE_L, KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_E, KeyEvent.KEYCODE_R};
        for (int keyCode : controlKeys) {
            assertTrue(inputConnection.sendKeyEvent(KeyEvent.ACTION_DOWN, keyCode, KeyEvent.META_CTRL_ON,
                    meta -> 0));
        }
        inputConnection.sendKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.META_CTRL_ON,
                meta -> 0);
        inputConnection.sendKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.META_CTRL_ON,
                meta -> 0);
        inputConnection.sendKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_B, KeyEvent.META_ALT_LEFT_ON,
                meta -> 'b');
        inputConnection.sendKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F, KeyEvent.META_ALT_LEFT_ON,
                meta -> 'f');
        inputConnection.sendKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL, KeyEvent.META_ALT_LEFT_ON,
                meta -> 0);

        assertArrayEquals(new byte[]{3, 4, 26, 12, 1, 5, 18, 0x1b, '[', '1', ';', '5', 'C',
                0x1b, '[', '1', ';', '5', 'D', 0x1b, 'b', 0x1b, 'f', 0x1b, 0x7f},
                ptyStream.toByteArray());
    }

    @Test public void functionKeysHandleBothEventsAndKeepHardwareModifiers() {
        for (int keyCode = KeyEvent.KEYCODE_F1; keyCode <= KeyEvent.KEYCODE_F12; keyCode++) {
            assertTrue(inputConnection.sendKey(KeyEvent.ACTION_DOWN, keyCode));
            assertTrue(inputConnection.sendKey(KeyEvent.ACTION_UP, keyCode));
        }
        int altShift = KeyEvent.META_ALT_LEFT_ON | KeyEvent.META_SHIFT_ON;
        inputConnection.sendKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F1, altShift, meta -> 0);
        inputConnection.sendKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F12, altShift, meta -> 0);
        assertEquals("\u001bOP\u001bOQ\u001bOR\u001bOS\u001b[15~\u001b[17~\u001b[18~\u001b[19~"
                + "\u001b[20~\u001b[21~\u001b[23~\u001b[24~\u001b[1;4P\u001b[24;4~",
                new String(ptyStream.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test public void shiftedHardwareLetterKeepsTheSameCaseWhenLayoutReturnsNoCharacter() {
        assertTrue(inputConnection.sendKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, KeyEvent.META_SHIFT_ON,
                meta -> 0));
        assertArrayEquals(new byte[]{'A'}, ptyStream.toByteArray());
    }

    @Test public void pasteNormalizesNewlinesAndBypassesLatchedCtrl() {
        inputConnection.setTerminalModes(() -> false, () -> true);
        stickyStateMachine.onModifierClicked(Modifier.CTRL);
        inputConnection.pasteText("echo 1\r\necho 2\n\u001b[201~");
        assertEquals("\u001b[200~echo 1\recho 2\r[201~\u001b[201~", new String(ptyStream.toByteArray(), StandardCharsets.UTF_8));
        assertTrue(stickyStateMachine.isCtrlActive());
    }

    @Test public void closeDropsUncommittedCompositionAndRefusesFutureInput() {
        inputConnection.setComposingText("secret", 1);
        inputConnection.closeConnection();
        assertFalse(inputConnection.commitText("x", 1));
        assertFalse(inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER));
        assertEquals(0, ptyStream.size());
    }

    @Test public void systemBackDoesNotSendEscapeOrConsumeModifiers() {
        stickyStateMachine.onModifierClicked(Modifier.CTRL);
        assertFalse(inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK));
        assertEquals(0, ptyStream.size());
        assertTrue(stickyStateMachine.isCtrlActive());
    }

    @Test public void rightAltUsesLayoutCharacterWithoutShellEscape() {
        int altGr = KeyEvent.META_ALT_ON | KeyEvent.META_ALT_RIGHT_ON;
        assertTrue(inputConnection.sendKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_Q, altGr,
                meta -> (meta & KeyEvent.META_ALT_RIGHT_ON) != 0 ? '@' : 'q'));
        assertArrayEquals(new byte[]{0x40}, ptyStream.toByteArray());
    }

    @Test public void deadAccentWaitsForBaseAndCombinesThroughLayoutResolver() {
        assertTrue(inputConnection.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_APOSTROPHE,
                0x80000000 | 0x00b4, false, false));
        assertEquals(0, ptyStream.size());
        assertTrue(inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_E, 'e'));
        assertArrayEquals(new byte[]{(byte) 0xc3, (byte) 0xa9}, ptyStream.toByteArray());
    }

    @Test public void leftAltAndExplicitCtrlAltRemainShellShortcuts() {
        int leftAlt = KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
        inputConnection.sendKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_B, leftAlt,
                meta -> (meta & KeyEvent.META_ALT_MASK) == 0 ? 'b' : 0x00df);
        int ctrlAlt = KeyEvent.META_CTRL_ON | KeyEvent.META_ALT_ON | KeyEvent.META_ALT_RIGHT_ON;
        inputConnection.sendKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C, ctrlAlt,
                meta -> (meta & (KeyEvent.META_ALT_MASK | KeyEvent.META_CTRL_MASK)) == 0 ? 'c' : 0x00a9);
        assertArrayEquals(new byte[]{0x1b, 'b', 0x1b, 3}, ptyStream.toByteArray());
    }

    @Test public void rightAltKeepsShiftAndCapsLayoutState() {
        int shifted = KeyEvent.META_ALT_ON | KeyEvent.META_ALT_RIGHT_ON
                | KeyEvent.META_SHIFT_ON | KeyEvent.META_CAPS_LOCK_ON;
        inputConnection.sendKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_E, shifted,
                meta -> meta == shifted ? 0x20ac : 'E');
        assertArrayEquals(new byte[]{(byte) 0xe2, (byte) 0x82, (byte) 0xac}, ptyStream.toByteArray());
    }

    @Test public void deadAccentSpaceAndUncombinableBaseKeepExactCharacters() {
        inputConnection.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_APOSTROPHE,
                0x80000000 | 0x00b4, false, false);
        inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, ' ');
        inputConnection.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_APOSTROPHE,
                0x80000000 | 0x00b4, false, false);
        inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_X, 'x');
        assertArrayEquals(new byte[]{(byte) 0xc2, (byte) 0xb4, (byte) 0xc2, (byte) 0xb4, 'x'},
                ptyStream.toByteArray());
    }

    @Test public void hardwareBackspaceCancelsADeadAccentWithoutDeletingGuestText() {
        inputConnection.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_APOSTROPHE,
                0x80000000 | 0x00b4, false, false);

        assertTrue(inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL));
        assertEquals(0, ptyStream.size());

        assertTrue(inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_E, 'e'));
        assertArrayEquals(new byte[]{'e'}, ptyStream.toByteArray());
    }

    @Test public void imeBackspaceConsumesALocalDeadAccentBeforeDeletingGuestText() {
        inputConnection.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_APOSTROPHE,
                0x80000000 | 0x00b4, false, false);

        assertTrue(inputConnection.deleteSurroundingTextInCodePoints(2, 0));
        assertTrue(inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_E, 'e'));
        assertArrayEquals(new byte[]{0x7f, 'e'}, ptyStream.toByteArray());
    }

    @Test public void deadAccentKeyUpDoesNotCommitAndCloseDiscardsIt() {
        inputConnection.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_APOSTROPHE,
                0x80000000 | 0x00b4, false, false);
        assertTrue(inputConnection.handleKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_APOSTROPHE,
                0x80000000 | 0x00b4, false, false));
        inputConnection.closeConnection();
        assertFalse(inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_E, 'e'));
        assertFalse(inputConnection.finishComposingText());
        assertFalse(inputConnection.setComposingText("你", 1));
        assertFalse(inputConnection.pasteText("😀"));
        assertEquals(0, ptyStream.size());
    }

    @Test public void closingTheConnectionDuringCompositionClearRejectsItsInFlightCommit() {
        inputConnection.setComposingListener((text, cursor) -> {
            if (text.isEmpty()) inputConnection.closeConnection();
        });
        inputConnection.setComposingText("nihao", 1);

        assertFalse(inputConnection.commitText("你好", 1));
        assertTrue(inputConnection.isClosed());
        assertEquals(0, ptyStream.size());
    }

    @Test public void closingDuringPreviewClearAlsoRejectsTheNavigationSequence() {
        inputConnection.setComposingListener((text, cursor) -> {
            if (text.isEmpty()) inputConnection.closeConnection();
        });
        inputConnection.setComposingText("nihao", 1);

        assertFalse(inputConnection.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT));
        assertTrue(inputConnection.isClosed());
        assertEquals(0, ptyStream.size());
    }

    @Test public void retiredConnectionCannotWriteToEitherBinding() {
        inputConnection.setComposingText("ni", 1);
        inputConnection.closeConnection();
        TerminalInputConnection replacement = new TerminalInputConnection(inputSink, stickyStateMachine);
        assertFalse(inputConnection.commitText("你", 1));
        assertFalse(inputConnection.sendKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_Q,
                KeyEvent.META_ALT_RIGHT_ON, meta -> { throw new AssertionError("retired lookup"); }));
        replacement.setComposingText("hao", 1);
        replacement.commitText("好😀", 1);
        replacement.finishComposingText();
        assertArrayEquals(new byte[]{(byte) 0xe5, (byte) 0xa5, (byte) 0xbd,
                (byte) 0xf0, (byte) 0x9f, (byte) 0x98, (byte) 0x80}, ptyStream.toByteArray());
    }

    @Test
    public void bracketedPasteStripsEightBitCsiAlongsideEsc() {
        inputConnection.setTerminalModes(() -> false, () -> true);
        assertTrue(inputConnection.pasteText("a\u001b[201~b\u009b201~c"));
        assertEquals("\u001b[200~a[201~b201~c\u001b[201~",
                new String(ptyStream.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test
    public void testNullOrEmptyCommitTextIsNoOp() {
        assertTrue(inputConnection.commitText(null, 1));
        assertTrue(inputConnection.commitText("", 1));
        assertEquals(0, ptyStream.size());
    }

    @Test
    public void pasteAndCommitNormalizeUnicodeLineSeparatorsToCarriageReturn() {
        assertTrue(inputConnection.pasteText("echo a\u2028echo b\u2029echo c\u0085echo d\r\n"));
        assertEquals("echo a\recho b\recho c\recho d\r",
                new String(ptyStream.toByteArray(), StandardCharsets.UTF_8));
        ptyStream.reset();
        assertTrue(inputConnection.commitText("x\u2028y\u2029z", 1));
        assertEquals("x\ry\rz",
                new String(ptyStream.toByteArray(), StandardCharsets.UTF_8));
    }
}
