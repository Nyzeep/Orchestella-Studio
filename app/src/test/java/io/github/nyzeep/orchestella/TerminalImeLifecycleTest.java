package io.github.nyzeep.orchestella;

import static org.junit.Assert.*;

import android.app.Activity;
import android.os.Looper;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import io.github.nyzeep.orchestella.terminal.TerminalScreenModel;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowInputMethodManager;

/** The IME only sees connections returned to Android, not ones lazily made by the rail. */
@RunWith(AndroidJUnit4.class)
@Config(sdk = 35, shadows = TerminalImeLifecycleTest.RecordingIme.class)
public class TerminalImeLifecycleTest {
    @Implements(InputMethodManager.class)
    public static class RecordingIme extends ShadowInputMethodManager {
        TerminalInputConnection editor;
        int starts;
        int shows;

        @Implementation @Override protected void restartInput(View target) {
            if (target instanceof ModernTerminalView view) {
                starts++;
                editor = (TerminalInputConnection) view.onCreateInputConnection(new EditorInfo());
            }
        }

        @Implementation @Override protected boolean showSoftInput(View target, int flags) {
            shows++;
            return true;
        }
    }

    private static void drain() { Shadows.shadowOf(Looper.getMainLooper()).idle(); }

    @Test public void windowReturnsWithoutResumeAndRailInputCannotMaskADeadIme() {
        try (var host = Robolectric.buildActivity(Activity.class).setup()) {
            var view = new ModernTerminalView(host.get());
            var bytes = new ByteArrayOutputStream();
            view.setInputSink(bytes::writeBytes);
            host.get().setContentView(view);
            host.visible().windowFocusChanged(true);
            assertTrue(view.requestFocus());
            drain();
            RecordingIme ime = (RecordingIme) Shadows.shadowOf(
                    view.getContext().getSystemService(InputMethodManager.class));
            ime.restartInput(view);
            TerminalInputConnection old = ime.editor;
            assertTrue(old.setComposingText("ni", 1));
            int before = ime.starts;
            int shows = ime.shows;
            host.windowFocusChanged(false);
            assertFalse(old.commitText("过期", 1));
            host.windowFocusChanged(true);
            assertNotNull(view.getCurrentInputConnection());
            drain();
            assertEquals("Android needs a replacement for the closed connection", before + 1, ime.starts);
            assertEquals("a temporary focus loss must not force the keyboard open", shows, ime.shows);
            assertNotSame(old, ime.editor);
            assertTrue(ime.editor.setComposingText("ni", 1));
            assertTrue(ime.editor.setComposingText("nihao", 1));
            view.requestTerminalFocus();
            drain();
            assertEquals("a normal tap must preserve preedit", before + 1, ime.starts);
            assertTrue(ime.editor.commitText("你好", 1));
            assertTrue(ime.editor.finishComposingText());
            assertTrue(ime.editor.commitText("ab", 1));
            assertTrue(ime.editor.deleteSurroundingText(1, 0));
            assertTrue(ime.editor.performEditorAction(EditorInfo.IME_ACTION_GO));
            assertEquals("你好ab\u007f\r", bytes.toString(StandardCharsets.UTF_8));
        }
    }

    @Test public void replacingTheSinkRebindsEvenWhenTheViewKeptFocus() {
        try (var host = Robolectric.buildActivity(Activity.class).setup()) {
            var view = new ModernTerminalView(host.get());
            var first = new ByteArrayOutputStream();
            var second = new ByteArrayOutputStream();
            view.setInputSink(first::writeBytes);
            host.get().setContentView(view);
            host.visible().windowFocusChanged(true);
            assertTrue(view.requestFocus());
            drain();
            RecordingIme ime = (RecordingIme) Shadows.shadowOf(
                    view.getContext().getSystemService(InputMethodManager.class));
            ime.restartInput(view);
            var old = ime.editor;
            assertTrue(old.setComposingText("orphan", 1));
            view.setInputSink(second::writeBytes);
            drain();
            assertFalse(old.commitText("旧输入", 1));
            assertNotSame(old, ime.editor);
            assertTrue(ime.editor.commitText("live", 1));
            var previous = ime.editor;
            view.setSessionScreen(new TerminalScreenModel(80, 24));
            drain();
            assertFalse(previous.performEditorAction(EditorInfo.IME_ACTION_GO));
            assertTrue(ime.editor.commitText("!", 1));
            assertEquals(0, first.size());
            assertEquals("live!", second.toString(StandardCharsets.UTF_8));
        }
    }

    @Test public void pauseCancelsQueuedShowAndOnlyTheLiveResumedEditorCanSubmit() {
        try (var host = Robolectric.buildActivity(Activity.class).setup()) {
            var view = new ModernTerminalView(host.get());
            var bytes = new ByteArrayOutputStream();
            view.setInputSink(bytes::writeBytes);
            host.get().setContentView(view);
            host.visible().windowFocusChanged(true);
            assertTrue(view.requestFocus());
            drain();
            RecordingIme ime = (RecordingIme) Shadows.shadowOf(
                    view.getContext().getSystemService(InputMethodManager.class));
            ime.restartInput(view);
            var before = ime.editor;
            int shows = ime.shows;
            view.requestTerminalFocus();
            view.setEditorForeground(false);
            drain();
            assertEquals(shows, ime.shows);
            assertFalse(before.commitText("background", 1));
            assertNull(view.onCreateInputConnection(new EditorInfo()));
            assertFalse(view.sendTerminalText("background rail"));
            host.windowFocusChanged(false);
            view.setEditorForeground(true);
            view.requestTerminalFocus();
            drain();
            assertEquals(shows, ime.shows);
            host.windowFocusChanged(true);
            drain();
            assertEquals(shows + 1, ime.shows);
            assertTrue(ime.editor.commitText("ok", 1));
            ime.editor.closeConnection(); // IME hide, no window change
            assertNotNull(view.getCurrentInputConnection());
            view.requestTerminalFocus();
            drain();
            assertTrue(ime.editor.commitText("!", 1));
            view.setPasteConfirmationVisible(true);
            assertFalse(ime.editor.commitText("blocked", 1));
            view.setPasteConfirmationVisible(false);
            drain();
            assertTrue(ime.editor.performEditorAction(EditorInfo.IME_ACTION_GO));
            assertEquals("ok!\r", bytes.toString(StandardCharsets.UTF_8));
        }
    }
}
