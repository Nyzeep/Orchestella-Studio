package io.github.nyzeep.orchestella

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PointF
import android.os.Looper
import android.view.ActionMode
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.terminal.TerminalScreenModel
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import io.github.nyzeep.orchestella.terminal.TerminalSelectionGeometry
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * W2-02: integrated Canvas-renderer gates on [ModernTerminalView]. The selectable
 * TextView stays the runtime fallback, so every behavior here must hold in both
 * modes: same content, same pure-text clipboard, same scroll semantics.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w412dp-h9000dp-mdpi")
class ModernTerminalViewCanvasTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun idleMainLooper() {
        // flushPendingOutput is throttled by FLUSH_INTERVAL_MS (32ms).
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(64))
    }

    private fun layoutView(view: ModernTerminalView, width: Int = 1080, height: Int = 1600) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, width, height)
    }

    private fun drawView(view: ModernTerminalView): Bitmap =
        Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }

    private fun newSessionView(vararg chunks: String): Pair<ModernTerminalView, TerminalScreenModel> {
        val view = ModernTerminalView(context)
        val model = TerminalScreenModel(80, 24)
        view.setSessionScreen(model)
        chunks.forEach { view.appendSessionOutput(it) }
        return view to model
    }

    private fun touch(view: View, action: Int, down: Long, time: Long, x: Float, y: Float) {
        val event = MotionEvent.obtain(down, time, action, x, y, 0)
        try {
            view.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun tap(view: View, time: Long, x: Float, y: Float) {
        touch(view, MotionEvent.ACTION_DOWN, time, time, x, y)
        touch(view, MotionEvent.ACTION_UP, time, time + 20, x, y)
    }

    class CanvasTestActivity : Activity() {
        var floatingMode: ActionMode? = null

        override fun onActionModeStarted(mode: ActionMode) {
            super.onActionModeStarted(mode)
            if (mode.type == ActionMode.TYPE_FLOATING) floatingMode = mode
        }

        override fun onActionModeFinished(mode: ActionMode) {
            super.onActionModeFinished(mode)
            if (floatingMode === mode) floatingMode = null
        }
    }

    private fun attachedCanvas(height: Int, content: String): Pair<ModernTerminalView, CanvasTestActivity> {
        val activity = Robolectric.buildActivity(CanvasTestActivity::class.java).setup().get()
        val view = ModernTerminalView(activity)
        val root = FrameLayout(activity)
        root.addView(view, FrameLayout.LayoutParams(400, height))
        activity.setContentView(root)
        view.setSessionScreen(TerminalScreenModel(80, 24))
        view.setCanvasRenderingEnabled(true)
        view.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, 400, height)
        view.appendSessionOutput(content)
        idleMainLooper()
        view.scrollTo(0, 0)
        return view to activity
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun canvasDoubleTapCopiesAPathAndThirdTapSelectsItsRow() {
        val (view, _) = attachedCanvas(300, "open /var/log/syslog now\r\nnext row")
        view.clearFocus()
        val renderer = view.canvasRenderer
        val x = renderer.originXPx() + renderer.cellStepPx() * 9.5f
        val y = renderer.originYPx() + renderer.rowHeightPx() / 2f
        val clipboard = view.context.getSystemService(ClipboardManager::class.java)

        tap(view, 100, x, y)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("the first tap focuses the IME host immediately", view.hasFocus())
        assertFalse(view.isCanvasSelectionActive)
        tap(view, 200, x, y)
        assertTrue(view.copySelection())
        assertEquals("/var/log/syslog", clipboard.primaryClip!!.getItemAt(0).text.toString())

        tap(view, 300, x, y)
        assertTrue(view.copySelection())
        assertEquals("open /var/log/syslog now", clipboard.primaryClip!!.getItemAt(0).text.toString())

        val nextWordX = renderer.originXPx() + renderer.cellStepPx() * 1.5f
        val nextRowY = y + renderer.rowHeightPx()
        tap(view, 800, nextWordX, nextRowY)
        tap(view, 900, nextWordX, nextRowY)
        assertTrue(view.copySelection())
        assertEquals("next", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun tapsInDifferentRowsOrOnTheAlternateScreenDoNotSelectText() {
        val (view, _) = attachedCanvas(300, "alpha row\r\nbeta row")
        val renderer = view.canvasRenderer
        val x = renderer.originXPx() + renderer.cellStepPx() * 1.5f
        val firstRow = renderer.originYPx() + renderer.rowHeightPx() / 2f
        tap(view, 100, x, firstRow)
        tap(view, 200, x, firstRow + renderer.rowHeightPx())
        assertFalse(view.isCanvasSelectionActive)
        tap(view, 230, x, firstRow + renderer.rowHeightPx())
        assertFalse("a rapid unrelated tap is not chained", view.isCanvasSelectionActive)

        view.appendSessionOutput("\u001b[?1049h\u001b[?1000hinteractive screen")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(160))
        tap(view, 500, x, firstRow)
        tap(view, 600, x, firstRow)
        tap(view, 700, x, firstRow)
        assertFalse(view.isCanvasSelectionActive)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun imeInputWithNoPtyEchoBreaksTheTapSequence() {
        val (view, _) = attachedCanvas(240, "same word")
        val sent = ByteArrayOutputStream()
        view.setInputSink { bytes -> sent.writeBytes(bytes) }
        val renderer = view.canvasRenderer
        val x = renderer.originXPx() + renderer.cellStepPx() * 1.5f
        val y = renderer.originYPx() + renderer.rowHeightPx() / 2f
        tap(view, 100, x, y)
        val connection = checkNotNull(view.onCreateInputConnection(EditorInfo()))
        assertTrue(connection.commitText("a", 1))
        assertEquals("a", sent.toString(Charsets.UTF_8))

        tap(view, 200, x, y)
        assertFalse(view.isCanvasSelectionActive)
        tap(view, 300, x, y)
        assertTrue("two taps with no intervening input still select", view.isCanvasSelectionActive)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun eitherHandleCanBeDraggedAfterTheStartHandleCrossesTheEnd() {
        val (view, _) = attachedCanvas(300, "left middle right")
        val renderer = view.canvasRenderer
        fun x(column: Float) = renderer.originXPx() + renderer.cellStepPx() * column
        val y = renderer.originYPx() + renderer.rowHeightPx() / 2f
        val clipboard = view.context.getSystemService(ClipboardManager::class.java)
        tap(view, 100, x(7.5f), y)
        tap(view, 200, x(7.5f), y)

        fun dragHandle(offset: Int, start: Boolean, nextColumn: Float, time: Long) {
            val handle = PointF()
            assertTrue(renderer.selectionHandleAnchor(view.canvasModel, offset, start, handle))
            touch(view, MotionEvent.ACTION_DOWN, time, time, handle.x, handle.y)
            touch(view, MotionEvent.ACTION_MOVE, time, time + 40, x(nextColumn), handle.y)
            touch(view, MotionEvent.ACTION_UP, time, time + 60, x(nextColumn), handle.y)
        }
        dragHandle(5, true, 15f, 700)
        assertTrue(view.copySelection())
        assertEquals(" rig", clipboard.primaryClip!!.getItemAt(0).text.toString())
        dragHandle(15, false, 17f, 850)
        assertTrue(view.copySelection())
        assertEquals(" right", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun singleFingerSwipeStillScrollsWithoutStartingASelection() {
        val (view, _) = attachedCanvas(240, (0..75).joinToString("\r\n") { "row-$it text" })
        touch(view, MotionEvent.ACTION_DOWN, 100, 100, 120f, 200f)
        touch(view, MotionEvent.ACTION_MOVE, 100, 150, 120f, 150f)
        touch(view, MotionEvent.ACTION_MOVE, 100, 200, 120f, 70f)
        touch(view, MotionEvent.ACTION_UP, 100, 220, 120f, 70f)
        assertTrue(view.scrollY > 0)
        assertFalse(view.isCanvasSelectionActive)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun draggingNearTheViewportEdgeKeepsExtendingUntilThePointerLifts() {
        val (view, _) = attachedCanvas(240, (0..75).joinToString("\r\n") { "row-$it text" })
        val renderer = view.canvasRenderer
        val x = renderer.originXPx() + renderer.cellStepPx() * 2.5f
        val y = renderer.originYPx() + renderer.rowHeightPx() * 3.5f
        tap(view, 100, x, y)
        tap(view, 200, x, y)
        val handle = PointF()
        assertTrue(renderer.selectionHandleAnchor(view.canvasModel, view.canvasSelectionEnd(), false, handle))
        val nearBottom = view.height - 2f
        touch(view, MotionEvent.ACTION_DOWN, 700, 700, handle.x, handle.y)
        touch(view, MotionEvent.ACTION_MOVE, 700, 740, handle.x, nearBottom)
        val atEdge = view.canvasSelectionEnd()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(144))

        assertTrue(view.scrollY > 0)
        assertTrue(view.canvasSelectionEnd() > atEdge)
        touch(view, MotionEvent.ACTION_UP, 700, 900, handle.x, nearBottom)
        val releasedAt = view.scrollY
        val releasedEnd = view.canvasSelectionEnd()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(240))
        assertEquals(releasedAt, view.scrollY)
        assertEquals(releasedEnd, view.canvasSelectionEnd())

        view.clearCanvasSelection()
        shadowOf(Looper.getMainLooper()).idle()
        tap(view, 1100, x, y)
        tap(view, 1200, x, y)
        val end = view.canvasSelectionEnd()
        val start = view.canvasModel.text.lastIndexOf("row-", end - 1)
        assertTrue(renderer.selectionHandleAnchor(view.canvasModel, start, true, handle))
        val startScrollY = view.scrollY
        touch(view, MotionEvent.ACTION_DOWN, 1600, 1600, handle.x, handle.y - startScrollY)
        touch(view, MotionEvent.ACTION_MOVE, 1600, 1640, handle.x, 2f)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(96))
        assertTrue("the top edge scrolls toward older rows", view.scrollY < startScrollY)
        assertEquals("the end handle stays anchored", end, view.canvasSelectionEnd())
        touch(view, MotionEvent.ACTION_CANCEL, 1600, 1760, handle.x, 2f)
        val cancelledAt = view.scrollY
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(144))
        assertEquals(cancelledAt, view.scrollY)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun edgeDragReachesTheFinalRowWhenTheHandleWasGrabbedBelowItsCenter() {
        val (view, _) = attachedCanvas(240, (0..28).joinToString("\r\n") { "row-$it content" })
        val model = view.canvasModel
        val renderer = view.canvasRenderer
        val x = renderer.originXPx() + renderer.cellStepPx() * 2.5f
        val y = renderer.originYPx() + renderer.rowHeightPx() * 3.5f
        tap(view, 100, x, y)
        tap(view, 200, x, y)
        val handle = PointF()
        assertTrue(renderer.selectionHandleAnchor(model, view.canvasSelectionEnd(), false, handle))
        touch(view, MotionEvent.ACTION_DOWN, 700, 700, handle.x, handle.y + 20f)
        touch(view, MotionEvent.ACTION_MOVE, 700, 740, 360f, view.height - 2f)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
        assertEquals(model.lineEnd(model.lineCount - 1), view.canvasSelectionEnd())
        touch(view, MotionEvent.ACTION_UP, 700, 1400, 360f, view.height - 2f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun switchingToAnIdenticalSessionRetiresItsOldAccessibilityActions() {
        val (view, _) = attachedCanvas(240, "same first row")
        val provider = checkNotNull(view.canvasChild().accessibilityNodeProvider)
        assertEquals("same first row", provider.createAccessibilityNodeInfo(0)!!.text.toString().trimEnd())

        val next = TerminalScreenModel(80, 24).apply { append("same first row") }
        view.setSessionScreen(next)
        assertEquals(1, provider.createAccessibilityNodeInfo(View.NO_ID)!!.childCount)
        assertEquals(null, provider.createAccessibilityNodeInfo(0))
        assertFalse(provider.performAction(0, AccessibilityNodeInfo.ACTION_SELECT, null))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun switchingBuffersRetiresTheVirtualIdEvenWhenTheRowTextMatches() {
        val (view, _) = attachedCanvas(240, "same first row")
        val provider = checkNotNull(view.canvasChild().accessibilityNodeProvider)
        assertEquals("same first row", provider.createAccessibilityNodeInfo(0)!!.text.toString().trimEnd())

        view.appendSessionOutput("\u001b[?1049hsame first row")
        idleMainLooper()
        assertEquals("same first row", view.canvasModel.text.substringBefore('\n').trimEnd())
        assertEquals(null, provider.createAccessibilityNodeInfo(0))
        assertFalse(provider.performAction(0, AccessibilityNodeInfo.ACTION_SELECT, null))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun openingPasteConfirmationCancelsAnArmedLongPress() {
        val (view, _) = attachedCanvas(240, "first row")
        val renderer = view.canvasRenderer
        val y = renderer.originYPx() + renderer.rowHeightPx() / 2f
        touch(view, MotionEvent.ACTION_DOWN, 100, 100, 25f, y)
        view.setPasteConfirmationVisible(true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout() + 20L))
        assertFalse(view.isCanvasSelectionActive)
        touch(view, MotionEvent.ACTION_CANCEL, 100, 700, 25f, y)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun canvasCommandMenuCopiesOnlyOutputAndNavigatesSemanticPrompts() {
        fun osc(marker: String) = "\u001b]133;$marker\u0007"
        fun block(command: String, output: String) = osc("A;orchestella=1") + "guest:~\r\n$ " + osc("B") +
            command + "\r\n" + osc("C;cmd=" + Base64.getEncoder().encodeToString(command.toByteArray())) +
            output + osc("D;0")
        val firstOutput = (0..22).joinToString("\r\n") { "sample-line-$it" }
        val (view, activity) = attachedCanvas(240, block("first", firstOutput) + block("second", "done") +
            osc("A;orchestella=1") + "guest:~\r\n$ " + osc("B"))
        val renderer = view.canvasRenderer
        val provider = checkNotNull(view.canvasChild().accessibilityNodeProvider)
        val commandNode = checkNotNull(provider.createAccessibilityNodeInfo(0))
        assertEquals(view.context.getString(R.string.terminal_a11y_command_row, "guest:~"), commandNode.contentDescription)
        assertTrue(provider.performAction(0, R.id.terminal_copy_command_output, null))
        val clipboard = view.context.getSystemService(ClipboardManager::class.java)
        assertEquals(firstOutput.replace("\r\n", "\n"), clipboard.primaryClip!!.getItemAt(0).text.toString())
        assertTrue(provider.performAction(0, AccessibilityNodeInfo.ACTION_SELECT, null))
        assertTrue(provider.createAccessibilityNodeInfo(0)!!.isSelected)
        assertTrue(provider.performAction(0, AccessibilityNodeInfo.ACTION_COPY, null))
        assertEquals("guest:~", clipboard.primaryClip!!.getItemAt(0).text.toString())
        view.clearCanvasSelection()

        val x = renderer.originXPx() + renderer.cellStepPx()
        val y = renderer.originYPx() + renderer.rowHeightPx() / 2f
        tap(view, 100, x, y)
        tap(view, 200, x, y)
        val menu = checkNotNull(activity.floatingMode).menu
        assertTrue(menu.findItem(R.id.terminal_copy_command_output).isVisible)
        assertTrue(menu.findItem(R.id.terminal_next_command).isVisible)
        assertFalse(menu.findItem(R.id.terminal_previous_command).isVisible)
        view.scrollTo(0, renderer.originYPx() + 4 * renderer.rowHeightPx())
        assertTrue(menu.findItem(R.id.terminal_previous_command).isVisible)
        view.scrollTo(0, 0)
        assertFalse(menu.findItem(R.id.terminal_previous_command).isVisible)
        menu.performIdentifierAction(R.id.terminal_copy_command_output, 0)
        assertEquals(firstOutput.replace("\r\n", "\n"), clipboard.primaryClip!!.getItemAt(0).text.toString())

        assertTrue(view.scrollToNextCommand())
        assertTrue(view.scrollY > 0)
        assertTrue(view.scrollToNextCommand())
        assertFalse(view.scrollToNextCommand())
        assertTrue(view.scrollToPreviousCommand())
        assertTrue(view.scrollToPreviousCommand())
        assertFalse(view.scrollToPreviousCommand())
        assertEquals(renderer.originYPx(), view.scrollY)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun plainCanvasTranscriptHasNoCommandNavigationOrOutputAction() {
        val (view, activity) = attachedCanvas(240, "guest:~\r\n$ plain text")
        val renderer = view.canvasRenderer
        val x = renderer.originXPx() + renderer.cellStepPx()
        val y = renderer.originYPx() + renderer.rowHeightPx() / 2f
        tap(view, 100, x, y)
        tap(view, 200, x, y)
        val menu = checkNotNull(activity.floatingMode).menu
        assertFalse(menu.findItem(R.id.terminal_copy_command_output).isVisible)
        assertFalse(view.scrollToPreviousCommand())
        assertFalse(view.scrollToNextCommand())
    }

    @Test
    fun canvasModeRendersTheSameContentAsTheTextViewFallback() {
        val (view, model) = newSessionView("\u001b[32mgreen\u001b[0m plain\r\n中文混排\r\n")
        idleMainLooper()
        val modelText = model.displaySnapshot().text()
        assertEquals(modelText, (view.getChildAt(0) as android.widget.TextView).text.toString())

        view.setCanvasRenderingEnabled(true)
        val canvasModel = view.canvasModel
        assertEquals(modelText, canvasModel!!.text)
        assertEquals(3, canvasModel.lineCount)

        view.setCanvasRenderingEnabled(false)
        assertEquals(modelText, (view.getChildAt(0) as android.widget.TextView).text.toString())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun lateTextSelectionCannotOpenAnActionModeAfterSwitchingToCanvas() {
        val (view, activity) = attachedCanvas(300, "select this text")
        view.setCanvasRenderingEnabled(false)
        val transcript = view.transcriptView
        val callback = transcript.customSelectionActionModeCallback

        // Deliver the framework callback on the next UI turn, as text classification can do.
        view.post { activity.startActionMode(callback, ActionMode.TYPE_FLOATING) }
        view.setCanvasRenderingEnabled(true)
        idleMainLooper()

        assertNull(activity.floatingMode)
        assertTrue(view.onCheckIsTextEditor())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun lateSelectionCannotReopenAfterReturningToTextView() {
        val (view, activity) = attachedCanvas(300, "select this text")
        view.setCanvasRenderingEnabled(false)
        val oldCallback = view.transcriptView.customSelectionActionModeCallback
        view.post { activity.startActionMode(oldCallback, ActionMode.TYPE_FLOATING) }

        view.setCanvasRenderingEnabled(true)
        view.setCanvasRenderingEnabled(false)
        layoutView(view, 400, 300)
        idleMainLooper()

        assertNull(activity.floatingMode)
        assertTrue(view.onCheckIsTextEditor())
        val currentCallback = view.transcriptView.customSelectionActionModeCallback
        checkNotNull(activity.startActionMode(currentCallback, ActionMode.TYPE_FLOATING)).finish()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aQueuedTapOnlyRequestsTheKeyboardForItsOwnRenderer() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        var focusRequests = 0
        val view = object : ModernTerminalView(activity) {
            override fun requestTerminalFocus() { focusRequests++ }
        }
        activity.setContentView(view)
        view.setSessionScreen(TerminalScreenModel(80, 24))
        view.appendSessionOutput("tap here")
        layoutView(view, 400, 300)
        idleMainLooper()

        for ((index, canvas) in listOf(false, true).withIndex()) {
            val time = 1000L * (index + 1)
            view.setCanvasRenderingEnabled(canvas)
            layoutView(view, 400, 300)

            tap(view, time, 30f, 20f)
            idleMainLooper()
            assertEquals(index + 1, focusRequests)

            tap(view, time + 500, 30f, 20f)
            view.setCanvasRenderingEnabled(!canvas)
            idleMainLooper()
            assertEquals(index + 1, focusRequests)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun hotSwitchFinishesBothSelectionModesAndIgnoresAnOldDestroyCallback() {
        val (view, activity) = attachedCanvas(300, "select this text")
        view.selectAllTerminalText()
        assertTrue(view.copySelection())
        checkNotNull(activity.floatingMode)

        view.setCanvasRenderingEnabled(false)
        assertNull(activity.floatingMode)
        assertFalse(view.copySelection())
        assertTrue(view.onCheckIsTextEditor())

        val transcript = view.transcriptView
        android.text.Selection.setSelection(transcript.text as android.text.Spannable, 0, 6)
        val callback = transcript.customSelectionActionModeCallback
        val oldMode = checkNotNull(activity.startActionMode(callback, ActionMode.TYPE_FLOATING))
        assertTrue(view.copySelection())

        view.setCanvasRenderingEnabled(true)
        assertNull(activity.floatingMode)
        assertFalse(view.copySelection())
        assertFalse(transcript.hasSelection())
        assertTrue(view.onCheckIsTextEditor())

        view.selectAllTerminalText()
        val currentMode = checkNotNull(activity.floatingMode)
        view.post { callback.onDestroyActionMode(oldMode) }
        idleMainLooper()

        assertSame(currentMode, activity.floatingMode)
        assertTrue(view.copySelection())
        assertFalse(view.onCheckIsTextEditor())
    }

    @Test
    fun realRendererSwitchDiscardsPreeditWhileReapplyingTheRendererIsANoop() {
        val (view, _) = newSessionView("guest> ")
        val pty = ByteArrayOutputStream()
        view.setInputSink { pty.write(it) }
        view.setCanvasRenderingEnabled(true)
        assertTrue(view.requestFocus())
        layoutView(view)

        for (canvas in listOf(true, false)) {
            val child = view.getChildAt(0)
            val composing = view.onCreateInputConnection(EditorInfo())
            assertTrue(composing.setComposingText("\u672a\u63d0\u4ea4", 1))

            view.setCanvasRenderingEnabled(canvas)
            assertSame(child, view.getChildAt(0))
            assertEquals("\u672a\u63d0\u4ea4", composing.getTextBeforeCursor(8, 0).toString())

            view.setCanvasRenderingEnabled(!canvas)
            layoutView(view)
            assertTrue(view.isFocused)
            assertFalse(composing.finishComposingText())
            assertFalse(composing.commitText("\u65e7", 1))
            assertEquals(0, pty.size())
        }

        val input = view.onCreateInputConnection(EditorInfo())
        assertTrue(input.commitText("\u4f60\u597d", 1))
        assertEquals("\u4f60\u597d", pty.toString(Charsets.UTF_8.name()))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun rendererRoundTripKeepsTheHistoryRowAndContinuesFollowingTheBottom() {
        val (view, _) = newSessionView()
        view.applyTheme(ThemeCatalog.constructivistWorkstation, 14, 0f, 1.5f)
        // Exercise children with different row heights, as with Android font/layout rounding.
        view.transcriptView.setLineSpacing(4f, 1f)
        view.setCanvasRenderingEnabled(true)
        layoutView(view, 400, 300)
        view.appendSessionOutput((0..359).joinToString("\r\n") { "History row $it" })
        layoutView(view, 400, 300)

        val renderer = view.canvasRenderer
        view.scrollTo(0, renderer.originYPx() + 180 * renderer.rowHeightPx() + 3)
        touch(view, MotionEvent.ACTION_DOWN, 100, 100, 100f, 100f)
        touch(view, MotionEvent.ACTION_CANCEL, 100, 110, 100f, 100f)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(120))

        fun topVisibleText(canvas: Boolean): String = if (canvas) {
            val row = (view.scrollY - renderer.originYPx()) / renderer.rowHeightPx()
            val model = view.canvasModel
            model.text.substring(model.lineStart(row), model.lineEnd(row))
        } else {
            val transcript = view.transcriptView
            val layout = transcript.layout
            val row = layout.getLineForVertical(view.scrollY - transcript.totalPaddingTop)
            transcript.text.subSequence(layout.getLineStart(row), layout.getLineEnd(row)).toString().trimEnd()
        }

        assertEquals("History row 180", topVisibleText(true))
        for (canvas in listOf(false, true)) {
            view.setCanvasRenderingEnabled(canvas)
            layoutView(view, 400, 300)
            assertEquals("History row 180", topVisibleText(canvas))
            view.appendSessionOutput("\r\nWhile reading")
            layoutView(view, 400, 300)
            assertEquals("History row 180", topVisibleText(canvas))
        }

        view.scrollToBottom()
        idleMainLooper()
        for (canvas in listOf(false, true)) {
            view.setCanvasRenderingEnabled(canvas)
            layoutView(view, 400, 300)
            assertEquals(view.getChildAt(0).height - view.height, view.scrollY)
            view.appendSessionOutput("\r\nWhile following")
            layoutView(view, 400, 300)
            assertEquals(view.getChildAt(0).height - view.height, view.scrollY)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun anOldFlingCannotScrollOverTheRestoredHistoryRow() {
        val (view, _) = newSessionView()
        view.transcriptView.setLineSpacing(10f, 1f)
        view.setCanvasRenderingEnabled(true)
        layoutView(view, 400, 300)
        view.appendSessionOutput((0..219).joinToString("\r\n") { "History row $it" })
        layoutView(view, 400, 300)

        val renderer = view.canvasRenderer
        view.scrollTo(0, renderer.originYPx() + 100 * renderer.rowHeightPx())
        touch(view, MotionEvent.ACTION_DOWN, 100, 100, 100f, 100f)
        touch(view, MotionEvent.ACTION_CANCEL, 100, 110, 100f, 100f)
        view.fling(2200)

        view.setCanvasRenderingEnabled(false)
        layoutView(view, 400, 300)
        val transcript = view.transcriptView
        val row = transcript.layout.getLineForOffset(transcript.text.indexOf("History row 100"))
        val expectedY = transcript.totalPaddingTop + transcript.layout.getLineTop(row)
        assertEquals(expectedY, view.scrollY)

        view.computeScroll()
        assertEquals("the old animation cannot replay its pixel position", expectedY, view.scrollY)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun liftingTheOldDragAfterASwitchCannotStartASecondFling() {
        val (view, _) = newSessionView()
        view.transcriptView.setLineSpacing(10f, 1f)
        view.setCanvasRenderingEnabled(true)
        layoutView(view, 400, 300)
        view.appendSessionOutput((0..219).joinToString("\r\n") { "History row $it" })
        layoutView(view, 400, 300)

        val renderer = view.canvasRenderer
        val initialY = renderer.originYPx() + 100 * renderer.rowHeightPx()
        view.scrollTo(0, initialY)
        touch(view, MotionEvent.ACTION_DOWN, 100, 100, 120f, 240f)
        touch(view, MotionEvent.ACTION_MOVE, 100, 120, 120f, 180f)
        touch(view, MotionEvent.ACTION_MOVE, 100, 140, 120f, 100f)
        assertTrue("the parent must have started dragging", view.scrollY > initialY)

        view.setCanvasRenderingEnabled(false)
        layoutView(view, 400, 300)
        val restoredY = view.scrollY
        touch(view, MotionEvent.ACTION_UP, 100, 150, 120f, 30f)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(80))
        view.computeScroll()
        assertEquals("lifting the outgoing drag must leave the restored viewport in place", restoredY, view.scrollY)

        touch(view, MotionEvent.ACTION_DOWN, 300, 300, 120f, 240f)
        touch(view, MotionEvent.ACTION_MOVE, 300, 420, 120f, 175f)
        touch(view, MotionEvent.ACTION_MOVE, 300, 540, 120f, 100f)
        touch(view, MotionEvent.ACTION_CANCEL, 300, 550, 120f, 100f)
        assertTrue("the incoming renderer can still start a new drag", view.scrollY > restoredY)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun tallerFallbackKeepsTheAlternateScreensFirstRowVisibleAndItsFooterReachable() {
        val (view, model) = newSessionView()
        view.transcriptView.setLineSpacing(10f, 1f)
        view.setCanvasRenderingEnabled(true)
        layoutView(view, 400, 300)
        val sizes = mutableListOf<Pair<Int, Int>>()
        view.setSizeListener { columns, rows -> sizes += columns to rows }
        val rows = model.rows()
        view.appendSessionOutput("\u001b[?1049h\u001b[HTUI title\u001b[${rows};1HTUI footer")
        layoutView(view, 400, 300)

        view.setCanvasRenderingEnabled(false)
        view.setSessionScreen(model)
        layoutView(view, 400, 300)
        val transcript = view.transcriptView
        val footer = transcript.text.indexOf("TUI footer")
        assertTrue(footer >= 0)
        fun isRowVisible(offset: Int): Boolean {
            val layout = checkNotNull(transcript.layout)
            val row = layout.getLineForOffset(offset)
            val top = transcript.top + transcript.totalPaddingTop + layout.getLineTop(row)
            val bottom = transcript.top + transcript.totalPaddingTop + layout.getLineBottom(row)
            return top >= view.scrollY && bottom <= view.scrollY + view.height
        }

        assertTrue("the first TUI row remains visible after the switch", isRowVisible(0))
        assertFalse("the test needs a footer below the viewport", isRowVisible(footer))
        touch(view, MotionEvent.ACTION_DOWN, 100, 100, 120f, 240f)
        touch(view, MotionEvent.ACTION_MOVE, 100, 180, 120f, 175f)
        touch(view, MotionEvent.ACTION_MOVE, 100, 260, 120f, 25f)
        touch(view, MotionEvent.ACTION_CANCEL, 100, 280, 120f, 25f)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(120))
        assertTrue("a swipe can bring the TUI footer into view", isRowVisible(footer))

        view.appendSessionOutput("!")
        layoutView(view, 400, 300)
        assertTrue("a TUI update keeps the footer in view", isRowVisible(footer))
        assertEquals(rows, model.rows())
        assertEquals(1, sizes.size)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun alternateScreenSurvivesTheRoundTripAndRestoresTheMainHistoryViewport() {
        val (view, model) = newSessionView()
        val pty = ByteArrayOutputStream()
        view.setInputSink { pty.write(it) }
        view.setCanvasRenderingEnabled(true)
        layoutView(view, 400, 300)
        view.appendSessionOutput((0..259).joinToString("\r\n") { "Primary row $it" })
        layoutView(view, 400, 300)

        val renderer = view.canvasRenderer
        val mainHistoryY = renderer.originYPx() + 100 * renderer.rowHeightPx()
        view.scrollTo(0, mainHistoryY)
        touch(view, MotionEvent.ACTION_DOWN, 100, 100, 100f, 100f)
        touch(view, MotionEvent.ACTION_CANCEL, 100, 110, 100f, 100f)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(120))
        assertEquals(mainHistoryY, view.scrollY)

        view.appendSessionOutput("\u001b[?1049h\u001b[?1h\u001b[HTUI title\u001b[${model.rows()};1HTUI footer")
        layoutView(view, 400, 300)
        val alternateText = model.displaySnapshot().text()
        assertTrue(alternateText.startsWith("TUI title\n"))
        assertTrue(alternateText.trimEnd().endsWith("TUI footer"))

        for (canvas in listOf(false, true)) {
            view.setCanvasRenderingEnabled(canvas)
            view.setSessionScreen(model)
            layoutView(view, 400, 300)
            assertTrue(model.isAlternateScreen)
            val text = if (canvas) view.canvasModel.text else view.transcriptView.text.toString()
            assertEquals(alternateText, text)
        }

        val up = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP)
        assertTrue(view.dispatchKeyEvent(up))
        assertTrue(view.sendTerminalKey(KeyEvent.KEYCODE_DPAD_DOWN))
        assertTrue(view.sendTerminalText("j"))
        assertTrue(view.pasteConfirmedText("pasted"))
        assertEquals("\u001bOA\u001bOBjpasted", pty.toString(Charsets.UTF_8.name()))
        view.appendSessionOutput("\u001b[?1l\u001b[?1049l")
        layoutView(view, 400, 300)
        assertEquals(mainHistoryY, view.scrollY)
        assertTrue(view.canvasModel.text.contains("Primary row 259"))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun hotSwitchAndSameSessionRebindKeepThePtyGridUntilTheViewportResizes() {
        val (view, model) = newSessionView()
        view.transcriptView.setLineSpacing(4f, 1f)
        view.setCanvasRenderingEnabled(true)
        layoutView(view, 400, 300)
        val sizes = mutableListOf<Pair<Int, Int>>()
        view.setSizeListener { columns, rows -> sizes += columns to rows }
        val initialSize = sizes.single()

        for (canvas in listOf(false, true)) {
            view.setCanvasRenderingEnabled(canvas)
            view.setSessionScreen(model)
            layoutView(view, 400, 300)
            assertEquals(initialSize, model.columns() to model.rows())
        }
        assertEquals(listOf(initialSize), sizes)

        layoutView(view, 400, 400)
        assertEquals(2, sizes.size)
        assertTrue(sizes.last().second > initialSize.second)
        assertEquals(sizes.last(), model.columns() to model.rows())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun composingTextIsPaintedWithoutChangingEitherTranscript() {
        for (canvas in listOf(false, true)) {
            val (view, model) = newSessionView("guest> ")
            val bytes = ByteArrayOutputStream()
            view.setInputSink { bytes.write(it) }
            view.setCanvasRenderingEnabled(canvas)
            assertTrue(view.requestFocus())
            layoutView(view)
            idleMainLooper()
            val connection = view.onCreateInputConnection(EditorInfo())
            val initialText = model.displaySnapshot().text()
            val child = view.getChildAt(0)
            val baseline = drawView(view)

            assertTrue(connection.setComposingText("nihao", 1))
            val preview = drawView(view)
            assertFalse("the ${if (canvas) "Canvas" else "TextView"} frame shows preedit", baseline.sameAs(preview))
            assertEquals(0, bytes.size())
            assertEquals(initialText, model.displaySnapshot().text())
            val rendered = if (canvas) view.canvasModel.text else (child as android.widget.TextView).text.toString()
            assertEquals(initialText, rendered)

            assertTrue(connection.commitText("你好", 1))
            assertTrue(baseline.sameAs(drawView(view)))
            assertEquals("你好", bytes.toString(Charsets.UTF_8.name()))
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun losingFocusOrDisablingInputClearsThePaintedPreeditInEitherRenderer() {
        for (canvas in listOf(false, true)) {
            val (view, _) = newSessionView("guest> ")
            val other = View(context).apply { isFocusableInTouchMode = true }
            FrameLayout(context).apply {
                addView(view)
                addView(other)
            }
            val bytes = ByteArrayOutputStream()
            view.setInputSink { bytes.write(it) }
            view.setCanvasRenderingEnabled(canvas)
            assertTrue(view.requestFocus())
            layoutView(view)
            idleMainLooper()
            val baseline = drawView(view)
            val connection = view.currentInputConnection

            assertTrue(connection.setComposingText("nihao", 1))
            assertFalse(baseline.sameAs(drawView(view)))
            assertTrue(other.requestFocus())
            assertTrue(baseline.sameAs(drawView(view)))

            assertTrue(view.requestFocus())
            val nextConnection = view.currentInputConnection
            assertTrue(nextConnection.setComposingText("nihao", 1))
            assertFalse(baseline.sameAs(drawView(view)))
            view.setTerminalInputEnabled(false)
            view.setTerminalInputEnabled(true)
            assertTrue(baseline.sameAs(drawView(view)))
            assertFalse(nextConnection.commitText("\u4f60\u597d", 1))
            assertEquals(0, bytes.size())
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun switchingSessionClearsCompositionAndClosesItsInputConnection() {
        val (view, _) = newSessionView("guest>")
        val bytes = ByteArrayOutputStream()
        view.setInputSink { bytes.write(it) }
        view.setCanvasRenderingEnabled(true)
        assertTrue(view.requestFocus())
        layoutView(view)
        val base = drawView(view)
        val oldConnection = view.currentInputConnection
        assertTrue(oldConnection.setComposingText("未提交", 1))
        assertFalse(base.sameAs(drawView(view)))

        val next = TerminalScreenModel(view.terminalColumns, view.terminalRows)
        next.append("guest>")
        view.setSessionScreen(next)
        layoutView(view)

        assertTrue(base.sameAs(drawView(view)))
        assertFalse(oldConnection.commitText("旧会话", 1))
        assertEquals(0, bytes.size())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun selectionCopyAndScrollToBottomMatchAcrossModes() {
        val (view, model) = newSessionView("shared-cmd\r\nshared-out\r\n")
        idleMainLooper()
        layoutView(view)
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

        // TextView fallback mode: select the whole transcript and copy.
        val transcript = view.getChildAt(0) as android.widget.TextView
        android.text.Selection.setSelection(transcript.text as android.text.Spannable, 0, transcript.text.length)
        assertTrue(view.copySelection())
        val fromTextView = clipboard.primaryClip!!.getItemAt(0).text.toString()

        // Canvas mode: the same snapshot must yield the exact same pure text.
        view.setCanvasRenderingEnabled(true)
        view.selectAllTerminalText()
        assertTrue(view.copySelection())
        val fromCanvas = clipboard.primaryClip!!.getItemAt(0).text.toString()
        assertEquals(model.displaySnapshot().text(), fromTextView)
        assertEquals(fromTextView, fromCanvas)

        // Follow semantics: scrollToBottom lands on the maximum scroll in canvas mode too.
        view.setCanvasRenderingEnabled(false)
        idleMainLooper()
        layoutView(view)
        view.setCanvasRenderingEnabled(true)
        idleMainLooper()
        layoutView(view)
        view.scrollToBottom()
        idleMainLooper()
        val viewport = view.height - view.paddingTop - view.paddingBottom
        val expectedMax = maxOf(0, (view.canvasChild() as View).height - viewport)
        assertEquals(
            "scrollToBottom must reach the bottom in canvas mode",
            expectedMax,
            view.scrollY,
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun letterSpacingIsCountedExactlyOnceAgainstTheMonoCell() {
        // W1-06 P2-2 hard gate on the production formula: cellStep comes from
        // measure("MM") - measure("M"), and a drawn run adds exactly one
        // inter-cell spacing term per glyph — the two must agree, or runs silently
        // shatter into per-cell draws (correct but slow) or drift (wrong).
        val view = ModernTerminalView(context)
        view.applyTheme(ThemeCatalog.constructivistWorkstation, 14, 0.1f, 0f)
        val renderer = view.canvasRenderer
        val cellStep = renderer.cellStepPx()

        val paint = android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        paint.typeface = io.github.nyzeep.orchestella.ui.design.components.OeLegacyViewStyle.monoTypeface(context)
        paint.textSize = renderer.textSizePx()
        paint.letterSpacing = 0.1f
        val advance = paint.measureText("M")
        val spacing = 0.1f * paint.textSize
        assertTrue(
            "cell step must carry exactly one letterSpacing term: advance=$advance spacing=$spacing cellStep=$cellStep",
            kotlin.math.abs(advance + spacing - cellStep) <= cellStep * 0.01f,
        )
    }

    @Test
    fun canvasCopySelectionIsPureTextWithoutRailPollution() {
        val (view, model) = newSessionView("cmd-echo\r\nplain output\r\n")
        idleMainLooper()
        view.setCanvasRenderingEnabled(true)

        view.selectAllTerminalText()
        assertTrue(view.copySelection())
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val copied = clipboard.primaryClip!!.getItemAt(0).text.toString()
        assertEquals(model.displaySnapshot().text(), copied)
        // The 2dp command rail is paint-only: no decoration can enter the clipboard.
        assertFalse(copied.contains("\u258c"))

        view.clearCanvasSelection()
        assertFalse(view.copySelection())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun canvasDrawsOnlyTheVisibleWindowRegardlessOfHistorySize() {
        val (view, _) = newSessionView()
        layoutView(view)
        view.setCanvasRenderingEnabled(true)
        val canvasView = view.canvasChild() as View

        val first = StringBuilder()
        repeat(500) { first.append("row-").append(it).append("\r\n") }
        view.appendSessionOutput(first.toString())
        layoutView(view)
        view.scrollTo(0, 0)

        val bitmap = Bitmap.createBitmap(1080, 600, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val clipHeight = 400
        canvas.clipRect(0, 0, 1080, clipHeight)
        canvasView.draw(canvas)
        val renderer = view.canvasRenderer
        val maxRows = clipHeight / renderer.rowHeightPx() + 2
        assertTrue(
            "drawn rows must stay within the viewport: ${renderer.lastDrawnRowCount} > $maxRows",
            renderer.lastDrawnRowCount in 1..maxRows,
        )
        val drawnAt500Lines = renderer.lastDrawnRowCount

        val second = StringBuilder()
        repeat(1500) { second.append("more-").append(it).append("\r\n") }
        view.appendSessionOutput(second.toString())
        layoutView(view)
        view.scrollTo(0, 0)
        canvasView.draw(canvas)
        assertEquals(
            "drawn rows must not grow with history depth",
            drawnAt500Lines,
            renderer.lastDrawnRowCount,
        )
    }

    @Test
    fun canvasSelectionHitTestRoundTripsThroughCellGeometry() {
        val (view, _) = newSessionView("ab中文de\r\n")
        idleMainLooper()
        view.setCanvasRenderingEnabled(true)
        val model = view.canvasModel!!
        // "ab中文de": a b 中[2 cols] 文[2 cols] d e — mid-wide columns snap to cell starts.
        assertEquals(2, TerminalSelectionGeometry.offsetAtColumn(model.text, model.lineStart(0), model.lineEnd(0), 3))
        assertEquals(3, TerminalSelectionGeometry.offsetAtColumn(model.text, model.lineStart(0), model.lineEnd(0), 4))
        assertEquals(4, TerminalSelectionGeometry.offsetAtColumn(model.text, model.lineStart(0), model.lineEnd(0), 6))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun commandRailAndSelectionPaintDoNotTouchTheTextBuffer() {
        val (view, _) = newSessionView("before\r\n")
        idleMainLooper()
        view.setCanvasRenderingEnabled(true)
        val canvasView = view.canvasChild() as View
        val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.clipRect(0, 0, 400, 400)
        // Selection on: the renderer must not modify model text while painting bands.
        view.selectAllTerminalText()
        canvasView.draw(canvas)
        val textDuringSelection = view.canvasModel!!.text
        view.clearCanvasSelection()
        canvasView.draw(canvas)
        assertEquals(textDuringSelection, view.canvasModel!!.text)
    }

    @Test
    fun presentationProbeFiresOncePerContentRender() {
        val view = ModernTerminalView(context)
        var fired = 0
        var stamp = 0L
        view.setPresentProbe { stamp = it; fired++ }

        view.appendOutput("probe\r\n")
        idleMainLooper()
        // No draw yet: the probe stays armed, not fired.
        assertEquals(0, fired)
        (view.getChildAt(0) as android.widget.TextView).draw(Canvas())
        assertEquals(1, fired)
        assertTrue(stamp > 0)
        // A redraw without a content render must not fire again.
        (view.getChildAt(0) as android.widget.TextView).draw(Canvas())
        assertEquals(1, fired)

        view.appendOutput("more\r\n")
        idleMainLooper()
        (view.getChildAt(0) as android.widget.TextView).draw(Canvas())
        assertEquals(2, fired)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun presentationProbeReportsTheDrawnModelVersionInBothRenderers() {
        for (canvas in listOf(false, true)) {
            val (view, model) = newSessionView()
            view.setCanvasRenderingEnabled(canvas)
            layoutView(view)
            val presented = mutableListOf<Long>()
            view.setModelPresentProbe({ true }) { source, _, version, snapshot, first, end ->
                assertTrue(source === model)
                assertTrue(snapshot.text().substring(first, end).contains("drawn version"))
                presented.add(version)
            }

            view.appendSessionOutput("drawn version\r\n")
            layoutView(view)
            val drawnVersion = model.snapshotVersion()
            model.append("newer PTY output not projected yet\r\n")
            assertTrue(model.snapshotVersion() > drawnVersion)
            assertTrue(presented.isEmpty())

            drawView(view).recycle()
            assertEquals(listOf(drawnVersion), presented)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun presentationProbeWorksThroughTheCanvasPathToo() {
        val (view, _) = newSessionView()
        var fired = 0
        view.setPresentProbe { fired++ }
        view.setCanvasRenderingEnabled(true)
        view.appendSessionOutput("canvas probe\r\n")
        (view.canvasChild() as View).draw(Canvas(Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)))
        assertEquals(1, fired)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun longPressSelectionRunsThroughTheRealTouchPipeline() {
        // Regression for the two-axis review P1-1: the canvas child must claim the
        // DOWN so MOVE/UP/CANCEL reach its listener — otherwise a held scroll
        // triggers an unrecoverable phantom selection and drags stay dead.
        val (view, _) = newSessionView("touch-target\r\n")
        layoutView(view)
        view.setCanvasRenderingEnabled(true)
        val canvas = view.canvasChild() as View
        val renderer = view.canvasRenderer

        val down = android.view.MotionEvent.obtain(0, 0, android.view.MotionEvent.ACTION_DOWN, 20f, 22f, 0)
        assertTrue("the canvas must claim the DOWN to stay in the touch pipeline", canvas.dispatchTouchEvent(down))
        down.recycle()

        // Hold past the long-press timeout: selection begins at the touched cell.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout() + 100L))
        assertTrue("held press must start a canvas selection", view.isCanvasSelectionActive)
        val start = view.canvasSelectionEnd()

        // A drag past the slop extends the selection (MOVE reaches the listener).
        val move = android.view.MotionEvent.obtain(0, 50, android.view.MotionEvent.ACTION_MOVE, 20f + renderer.cellStepPx() * 5f, 22f, 0)
        canvas.dispatchTouchEvent(move)
        move.recycle()
        assertTrue("drag must extend the selection", view.canvasSelectionEnd() > start)

        // UP after a drag keeps the selection for the floating action mode.
        val up = android.view.MotionEvent.obtain(0, 60, android.view.MotionEvent.ACTION_UP, 20f + renderer.cellStepPx() * 5f, 22f, 0)
        canvas.dispatchTouchEvent(up)
        up.recycle()
        assertTrue("dragged selection must survive the UP", view.isCanvasSelectionActive)

        // A fresh tap without drag dismisses it.
        val tapDown = android.view.MotionEvent.obtain(0, 70, android.view.MotionEvent.ACTION_DOWN, 40f, 40f, 0)
        canvas.dispatchTouchEvent(tapDown)
        tapDown.recycle()
        val tapUp = android.view.MotionEvent.obtain(0, 80, android.view.MotionEvent.ACTION_UP, 40f, 40f, 0)
        canvas.dispatchTouchEvent(tapUp)
        tapUp.recycle()
        assertFalse("a tap must dismiss the selection", view.isCanvasSelectionActive)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun reverseSelectionExposesCopyAndLongPressSurvivesLift() {
        val (view, _) = newSessionView("touch-target\r\n")
        view.setCanvasRenderingEnabled(true)
        layoutView(view)
        val canvas = view.canvasChild()
        val renderer = view.canvasRenderer
        val y = renderer.originYPx() + renderer.rowHeightPx() / 2f
        val left = renderer.originXPx() + renderer.cellStepPx() * 0.5f
        val right = left + renderer.cellStepPx() * 5f
        fun send(action: Int, x: Float) {
            val event = android.view.MotionEvent.obtain(0, 0, action, x, y, 0)
            canvas.dispatchTouchEvent(event)
            event.recycle()
        }
        send(android.view.MotionEvent.ACTION_DOWN, right)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout().toLong()))
        send(android.view.MotionEvent.ACTION_UP, right)
        assertTrue(view.isCanvasSelectionActive)
        send(android.view.MotionEvent.ACTION_DOWN, right)
        send(android.view.MotionEvent.ACTION_MOVE, left)
        send(android.view.MotionEvent.ACTION_UP, left)

        val provider = canvas.accessibilityNodeProvider!!
        val copy = android.view.accessibility.AccessibilityNodeInfo.ACTION_COPY
        assertTrue(provider.createAccessibilityNodeInfo(0)!!.actions and copy != 0)
        assertTrue(provider.performAction(0, copy, null))
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals("touch", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun canvasChildDrawsOnlyTheScrollViewportOnAnUnclippedRecording() {
        val (view, _) = newSessionView((1..300).joinToString("\r\n") { "Row $it" })
        view.setCanvasRenderingEnabled(true)
        layoutView(view)
        view.scrollTo(0, 1000)
        val child = view.canvasChild()
        val renderer = view.canvasRenderer
        assertTrue(child.height > view.height * 2)
        val bitmap = Bitmap.createBitmap(child.width, child.height, Bitmap.Config.ARGB_8888)
        child.draw(Canvas(bitmap))
        assertTrue(renderer.lastDrawnRowCount in 1..(view.height / renderer.rowHeightPx() + 2))
        bitmap.recycle()
    }

    @Test
    fun canvasModeKeepsTheCjkImePathIntact() {
        // Ticket acceptance #4: CJK composition must survive the canvas switch —
        // the IME connection lives on the host ScrollView, not the swapped child.
        val view = ModernTerminalView(context)
        val pty = ByteArrayOutputStream()
        val sink = object : TerminalInputSink {
            override fun sendBytes(bytes: ByteArray) { pty.writeBytes(bytes) }
        }
        view.setInputSink(sink)
        view.setCanvasRenderingEnabled(true)

        val connection = view.currentInputConnection!!
        assertTrue(connection.setComposingText("你好", 1))
        assertTrue(connection.finishComposingText())
        assertTrue(view.sendTerminalText("\n"))
        idleMainLooper()

        val sent = pty.toString(java.nio.charset.StandardCharsets.UTF_8)
        assertTrue("CJK composition bytes must reach the PTY: <$sent>", sent.contains("你好"))
        assertTrue("commit newline must reach the PTY", sent.contains("\r"))
    }

    @Test
    fun newlinePastedThroughImeCommitNeedsConsentAndTheEditorActionStillSendsEnter() {
        val view = ModernTerminalView(context)
        val bytes = ByteArrayOutputStream()
        val requested = mutableListOf<String>()
        view.setInputSink { bytes.write(it) }
        view.setPasteInterceptor {
            requested += it
            false
        }
        val input = view.currentInputConnection

        for (lineBreak in listOf("\n", "\r", "\r\n")) {
            assertTrue(input.commitText(lineBreak, 1))
        }
        assertEquals(listOf("\n", "\r", "\r\n"), requested)
        assertEquals(0, bytes.size())
        assertTrue(input.performEditorAction(EditorInfo.IME_ACTION_GO))
        assertEquals("\r", bytes.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun aRejectedImePasteCannotFallBackToUnframedTerminalInput() {
        val (view, _) = newSessionView("\u001b[?2004h")
        val attempts = mutableListOf<String>()
        view.setInputSink(object : TerminalInputSink {
            override fun sendBytes(bytes: ByteArray) = error("Unexpected unframed write")
            override fun trySendBytes(bytes: ByteArray): Boolean {
                attempts += bytes.toString(Charsets.UTF_8)
                return false
            }
        })
        view.setPasteInterceptor { true }

        assertTrue(view.currentInputConnection.commitText("one\ntwo", 1))
        assertEquals(listOf("\u001b[200~one\rtwo\u001b[201~"), attempts)
    }

    @Test
    fun softKeyboardEnterSendsPreeditOnceEvenWithKeyRepeats() {
        val view = ModernTerminalView(context)
        val bytes = ByteArrayOutputStream()
        view.setInputSink { bytes.write(it) }
        val input = view.currentInputConnection
        assertTrue(input.setComposingText("pwd", 1))
        fun enter(action: Int, repeat: Int) = KeyEvent(
            0L, 1L, action, KeyEvent.KEYCODE_ENTER, repeat, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_SOFT_KEYBOARD
        )
        assertTrue(input.sendKeyEvent(enter(KeyEvent.ACTION_DOWN, 0)))
        assertTrue(input.sendKeyEvent(enter(KeyEvent.ACTION_DOWN, 1)))
        assertTrue(input.sendKeyEvent(enter(KeyEvent.ACTION_UP, 0)))
        assertTrue(input.finishComposingText())
        assertEquals("pwd\r", bytes.toString(Charsets.UTF_8.name()))

        // A keyboard calling InputConnection directly need not set FLAG_SOFT_KEYBOARD.
        assertTrue(input.setComposingText("id", 1))
        assertTrue(input.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
        assertTrue(input.finishComposingText())
        assertEquals("pwd\rid\r", bytes.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun cancellingPreeditRejectsOldImeCallbacksAndKeepsEnterRepeatSuppression() {
        val view = ModernTerminalView(context)
        val bytes = ByteArrayOutputStream()
        view.setInputSink { bytes.write(it) }
        val oldInput = view.currentInputConnection
        assertTrue(oldInput.setComposingText("nihao", 1))

        val enter = KeyEvent.KEYCODE_ENTER
        assertTrue(view.sendTerminalKey(enter))
        assertFalse(oldInput.commitText("nihao", 1))
        assertFalse(oldInput.setComposingText("nihao", 1))
        assertFalse(oldInput.finishComposingText())
        assertTrue(view.dispatchKeyEvent(KeyEvent(0L, 1L, KeyEvent.ACTION_DOWN, enter, 1)))
        assertEquals(0, bytes.size())
        assertTrue(view.sendTerminalKey(enter))
        assertEquals("\r", bytes.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun aHardwareDeadKeyCanReplacePreeditAndSurviveTheImeConnectionRestart() {
        val view = ModernTerminalView(context)
        val bytes = ByteArrayOutputStream()
        view.setInputSink { bytes.write(it) }
        val oldInput = view.currentInputConnection
        assertTrue(oldInput.setComposingText("nihao", 1))
        assertTrue(oldInput.sendKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_GRAVE, 0) {
            KeyCharacterMap.COMBINING_ACCENT or '`'.code
        })
        assertFalse(oldInput.commitText("nihao", 1))
        assertEquals(0, bytes.size())

        val freshInput = view.onCreateInputConnection(EditorInfo()) as TerminalInputConnection
        assertTrue(freshInput.sendKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_E, 'e'.code))
        assertEquals("\u00e8", bytes.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun selectableTextViewShowsAPasteActionThatGoesThroughTheInterceptor() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val view = ModernTerminalView(activity)
        activity.setContentView(view)
        val bytes = ByteArrayOutputStream()
        val requested = mutableListOf<String>()
        view.setInputSink { bytes.write(it) }
        view.setPasteInterceptor {
            requested += it
            false
        }
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("terminal", "line 1\nline 2"))

        val mode = checkNotNull(activity.startActionMode(view.transcriptView.customSelectionActionModeCallback))
        assertTrue(mode.menu.performIdentifierAction(android.R.id.paste, 0))
        assertEquals(listOf("line 1\nline 2"), requested)
        assertEquals(0, bytes.size())
    }

    @Test
    fun pasteInterceptorCanDeferPasting() {
        val view = ModernTerminalView(context)
        val pty = ByteArrayOutputStream()
        val sink = object : TerminalInputSink {
            override fun sendBytes(bytes: ByteArray) { pty.writeBytes(bytes) }
            override fun trySendBytes(bytes: ByteArray): Boolean {
                pty.writeBytes(bytes); return true
            }
        }
        view.setInputSink(sink)
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("t", "hello"))

        view.setPasteInterceptor { false }
        assertTrue(view.pasteFromClipboard())
        assertEquals(0, pty.size())

        view.setPasteInterceptor { true }
        assertTrue(view.pasteFromClipboard())
        assertTrue(pty.size() > 0)
    }

    @Test
    fun canvasGeometryTreatsAZwjEmojiAsOneWideCell() {
        // W03-02: the grid, the canvas plan and the selection geometry must agree that
        // a ZWJ sequence is one two-column cell, not two emoji plus a zero-width joiner.
        val (view, _) = newSessionView("🧑‍💻ab\r\n")
        idleMainLooper()
        view.setCanvasRenderingEnabled(true)
        val model = view.canvasModel!!
        val start = model.lineStart(0)
        val end = model.lineEnd(0)
        assertEquals(4, TerminalSelectionGeometry.lineColumns(model.text, start, end))
        assertEquals(0, TerminalSelectionGeometry.offsetAtColumn(model.text, start, end, 1))
        assertEquals(6, TerminalSelectionGeometry.offsetAtColumn(model.text, start, end, 3))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun accessibilityHelperExposesVisibleRowsAsTextNodes() {
        val (view, _) = newSessionView("alpha\r\n\r\nbeta\r\n")
        idleMainLooper()
        view.setCanvasRenderingEnabled(true)
        layoutView(view)
        val renderer = view.canvasRenderer
        val provider = view.canvasChild().accessibilityNodeProvider!!
        fun nodeFor(id: Int) = provider.createAccessibilityNodeInfo(id)!!

        // Viewport of four rows over a three-line model (plus the trailing cursor row).
        assertEquals(4, nodeFor(android.view.View.NO_ID).childCount)

        val node0 = nodeFor(0)
        assertEquals("alpha", node0.text.toString())
        val bounds0 = android.graphics.Rect()
        node0.getBoundsInParent(bounds0)
        assertEquals(renderer.originYPx(), bounds0.top)

        val node1 = nodeFor(1)
        assertEquals(context.getString(R.string.terminal_a11y_blank_row), node1.text.toString())

        assertEquals("beta", nodeFor(2).text.toString())
        assertEquals(0, node0.actions and androidx.core.view.accessibility.AccessibilityNodeInfoCompat.ACTION_COPY)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun detachCancelsPendingFlushSyncTimeoutAndSelectionResume() {
        val (view, _) = newSessionView("alpha beta\r\n")
        idleMainLooper()
        view.setCanvasRenderingEnabled(true)
        layoutView(view, 400, 300)

        // Arm selection, synchronized-output deadline (DECSET 2026), and a pending output flush.
        view.selectAllTerminalText()
        view.appendSessionOutput("\u001b[?2026hdeferred")
        view.appendOutput("trailing")

        val modelBeforeDetach = view.canvasModel
        val presentCount = java.util.concurrent.atomic.AtomicInteger(0)
        view.setPresentProbe { presentCount.incrementAndGet() }

        val host = android.widget.FrameLayout(context)
        host.addView(view)
        host.removeView(view)

        // Advancing past both the 32 ms flush and 200 ms sync-output deadlines must not render a detached view.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        assertEquals(0, presentCount.get())
        assertTrue(view.canvasModel === modelBeforeDetach)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun applyThemeUpdatesCustomTerminalForegroundAndFollowBottomAlignsTopRow() {
        val transcript = (1..40).joinToString("\r\n") { "line-$it" } + "\r\n"
        val (view, _) = newSessionView(transcript)
        idleMainLooper()
        view.setCanvasRenderingEnabled(true)
        layoutView(view, 400, 305)
        idleMainLooper()
        view.scrollToBottom()
        idleMainLooper()

        assertEquals(view.getChildAt(0).height - view.height, view.scrollY)
        val renderer = view.canvasRenderer
        val topClip = view.scrollY - renderer.originYPx()
        assertTrue("expected overflowed transcript to scroll past top origin", topClip > 0)
        assertEquals(
            "follow-bottom scrollY must land on a row boundary to avoid slicing the top line",
            0,
            topClip % renderer.rowHeightPx(),
        )

        val customGreen = 0xFF50FA7B.toInt()
        val customBg = 0xFF0B0910.toInt()
        val customTheme = ThemeCatalog.constructivistWorkstation.copy(
            terminalBackground = customBg,
            terminalForeground = customGreen,
        )
        try {
            view.applyTheme(customTheme, 14, 0f, 0f)
            assertEquals(customGreen, DraculaPalette.themedForeground())
            assertEquals(customBg, DraculaPalette.themedBackground())
            val plainSpan = TerminalSpan("echo ok", null, null, false, false, false, false)
            assertEquals(customGreen, plainSpan.effectiveForegroundColor)
        } finally {
            DraculaPalette.setPaletteOverride(null, 0, 0)
        }
    }
}
