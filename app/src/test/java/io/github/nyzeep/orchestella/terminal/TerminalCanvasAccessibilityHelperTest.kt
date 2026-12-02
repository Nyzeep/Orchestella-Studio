package io.github.nyzeep.orchestella.terminal

import android.content.Context
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import androidx.core.view.ViewCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.R
import io.github.nyzeep.orchestella.TerminalSpan
import io.github.nyzeep.orchestella.terminal.TerminalScreenModel.Snapshot
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class TerminalCanvasAccessibilityHelperTest {
    @Test
    fun scrollingRetiresAnOffscreenRowsCopyAction() {
        val rows = CanvasRows(plainSnapshot("alpha\nbravo\ncharlie"))
        val copy = AccessibilityAction.ACTION_COPY.id
        assertEquals(2, rows.childCount)
        assertEquals("alpha", rows.node(0)!!.text.toString())
        rows.perform(0, AccessibilityAction.ACTION_SELECT.id)
        assertTrue(rows.perform(0, copy))

        rows.viewportTop += rows.rowHeight

        assertEquals(2, rows.childCount)
        assertEquals("bravo", rows.node(1)!!.text.toString())
        assertEquals("charlie", rows.node(2)!!.text.toString())
        assertFalse(rows.perform(0, copy))
        assertFalse(rows.perform(0, AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS.id))
        assertNull(rows.node(0))
        assertNull(rows.node(Int.MIN_VALUE))
        assertNull(rows.node(Int.MAX_VALUE))
        assertEquals(1, rows.copies)
    }

    @Test
    fun touchExplorationUsesTheCanvasCoordinatesOfPartiallyVisibleRows() {
        val rows = CanvasRows(plainSnapshot("alpha\nbravo\ncharlie\ndelta"))
        val accessibility = shadowOf(rows.host.context.getSystemService(AccessibilityManager::class.java))
        accessibility.setEnabled(true)
        accessibility.setTouchExplorationEnabled(true)
        rows.viewportTop += rows.rowHeight + 1

        assertEquals(3, rows.childCount)
        assertFalse(rows.hover(rows.viewportTop - 1))
        assertTrue(rows.hover(rows.viewportTop))
        assertTrue(rows.hover(rows.viewportTop + rows.rowHeight * 2 - 1))
        assertFalse(rows.hover(rows.viewportTop + rows.rowHeight * 2))
    }

    @Test
    fun progressRowUpdatesKeepTheUnchangedRowsVirtualId() {
        val rows = CanvasRows(plainSnapshot("history\nprogress 10%"))
        assertEquals("history", rows.node(0)!!.text.toString())
        assertEquals("progress 10%", rows.node(1)!!.text.toString())

        rows.present(plainSnapshot("history\nprogress 20%"))

        assertEquals("history", rows.node(0)!!.text.toString())
        assertNull(rows.node(1))
        assertEquals("progress 20%", rows.node(2)!!.text.toString())
    }

    @Test
    fun aReplacedRowCannotInvokeAnActionThroughItsOldId() {
        val rows = CanvasRows(semanticSnapshot("run", "first"))
        val copyOutput = R.id.terminal_copy_command_output
        assertTrue(rows.node(0)!!.actionList.any { it.id == copyOutput })
        assertTrue(rows.perform(0, AccessibilityAction.ACTION_SELECT.id))

        rows.present(semanticSnapshot("next", "second"))

        assertEquals(2, rows.childCount)
        assertNull(rows.node(0))
        assertFalse(rows.perform(0, copyOutput))
        assertFalse(rows.perform(0, AccessibilityAction.ACTION_SELECT.id))
        assertFalse(rows.perform(0, AccessibilityAction.ACTION_COPY.id))
        assertTrue(rows.outputCopies.isEmpty())
        assertNull(rows.selectedRow)
        assertEquals(0, rows.copies)
    }

    @Test
    fun appendingRowsKeepsExistingVisibleIds() {
        val rows = CanvasRows(plainSnapshot("alpha\nbravo"))
        assertEquals("alpha", rows.node(0)!!.text.toString())

        rows.present(plainSnapshot("alpha\nbravo\ncharlie"))

        assertEquals("alpha", rows.node(0)!!.text.toString())
        assertTrue(rows.perform(0, AccessibilityAction.ACTION_SELECT.id))
    }

    @Test
    fun eachCommandHeadHasASpokenRoleAndOnlyTheBlockCanCopyOutput() {
        val rows = CanvasRows(semanticSnapshot("run", "result-a\r\n\r\n  result-b"), viewportRows = 7)
        val copyOutput = R.id.terminal_copy_command_output
        assertEquals("命令：guest:~", rows.node(0)!!.contentDescription.toString())
        assertEquals("命令：$ run", rows.node(1)!!.contentDescription.toString())
        assertEquals("$ run", rows.node(1)!!.text.toString())
        assertEquals("空行", rows.node(2)!!.text.toString())
        assertNull(rows.node(2)!!.contentDescription)
        assertEquals("result-a", rows.node(3)!!.text.toString())
        assertNull(rows.node(3)!!.contentDescription)
        assertEquals("复制输出", rows.node(0)!!.actionList.single { it.id == copyOutput }.label.toString())
        assertTrue(rows.node(4)!!.actionList.any { it.id == copyOutput })
        assertFalse(rows.node(2)!!.actionList.any { it.id == copyOutput })
        assertFalse(rows.perform(2, copyOutput))
        assertTrue(rows.perform(0, copyOutput))
        assertTrue(rows.perform(4, copyOutput))
        assertEquals(listOf("result-a\n\n  result-b", "result-a\n\n  result-b"), rows.outputCopies)
    }

    @Test
    fun aCommandWithoutOutputStillHasASpokenHead() {
        val rows = CanvasRows(semanticSnapshot("quiet", ""))
        val head = rows.node(1)!!
        assertEquals("命令：$ quiet", head.contentDescription.toString())
        assertFalse(head.actionList.any { it.id == R.id.terminal_copy_command_output })
        assertFalse(rows.perform(1, R.id.terminal_copy_command_output))
        assertTrue(rows.outputCopies.isEmpty())
    }

    @Test
    fun selectionExposesStateAndCopyWhileAnEmptyLastRowStaysReadable() {
        val rows = CanvasRows(plainSnapshot("alpha\n"))
        val copy = AccessibilityAction.ACTION_COPY.id
        val select = AccessibilityAction.ACTION_SELECT.id
        val row = rows.node(0)!!
        val blank = rows.node(1)!!
        assertFalse(row.isSelected)
        assertNull(row.stateDescription)
        assertFalse(row.actionList.any { it.id == copy })
        assertEquals("空行", blank.text.toString())
        assertFalse(blank.actionList.any { it.id == select || it.id == R.id.terminal_select_row })
        assertFalse(rows.perform(1, select))
        assertEquals("选择此行", row.actionList.single { it.id == R.id.terminal_select_row }.label.toString())

        assertTrue(rows.perform(0, R.id.terminal_select_row))

        val selected = rows.node(0)!!
        assertTrue(selected.isSelected)
        assertEquals("已选中", selected.stateDescription.toString())
        assertFalse(rows.node(1)!!.isSelected)
        assertTrue(selected.actionList.any { it.id == copy })
        assertTrue(rows.perform(0, R.id.terminal_copy_selection))
        assertTrue(rows.perform(0, copy))
        assertEquals(2, rows.copies)
    }

    private class CanvasRows(private var snapshot: Snapshot, viewportRows: Int = 2) {
        private val context: Context = ApplicationProvider.getApplicationContext()
        val host = View(context)
        private val renderer = TerminalCanvasRenderer().apply {
            // Give the viewport a sub-row scroll offset even with legacy font metrics.
            configure(Typeface.MONOSPACE, 16f, 0f, 4f, 0, 0, 0)
            setOrigin(0, 4)
        }
        val rowHeight = renderer.rowHeightPx()
        var viewportTop = renderer.originYPx()
        var copies = 0
            private set
        var selectedRow: Int? = null
            private set
        val outputCopies = mutableListOf<String>()
        private var model = TerminalCanvasRenderer.LineModel.from(snapshot)
        private val helper = TerminalCanvasAccessibilityHelper(
            host, { model }, { renderer }, { viewportTop }, { rowHeight * viewportRows },
            { selectedRow != null }, { copies++ }, { snapshot }, { selectedRow == it },
            { selectedRow = it; true },
            { row ->
                val block = snapshot.commandBlockAtLine(row)
                if (block == null) false else outputCopies.add(snapshot.commandOutputText(block))
            },
        )
        private val provider get() = host.accessibilityNodeProvider!!
        val childCount get() = node(View.NO_ID)!!.childCount

        init {
            layoutHost()
            ViewCompat.setAccessibilityDelegate(host, helper)
        }

        fun node(id: Int): AccessibilityNodeInfo? = provider.createAccessibilityNodeInfo(id)

        fun perform(id: Int, action: Int): Boolean = provider.performAction(id, action, null)

        fun hover(y: Int): Boolean {
            val event = MotionEvent.obtain(0, 0, MotionEvent.ACTION_HOVER_MOVE, 20f, y.toFloat(), 0)
            return try {
                helper.dispatchHoverEvent(event)
            } finally {
                event.recycle()
            }
        }

        fun present(snapshot: Snapshot) {
            this.snapshot = snapshot
            model = TerminalCanvasRenderer.LineModel.from(snapshot)
            selectedRow = null
            layoutHost()
            helper.invalidateRoot()
        }

        private fun layoutHost() {
            host.layout(0, 0, 200, renderer.contentHeightPx(model.lineCount))
        }
    }

    companion object {
        private fun plainSnapshot(text: String) = Snapshot(
            listOf(TerminalSpan(text, null, null, false, false, false, false)), 0, 0, 0,
        )

        private fun semanticSnapshot(command: String, output: String): Snapshot {
            val model = TerminalScreenModel(40, 8)
            val encoded = Base64.getEncoder().encodeToString(command.toByteArray())
            model.append(marker("A;orchestella=1") + "guest:~\r\n$ " + marker("B"))
            model.append(command + "\r\n" + marker("C;cmd=$encoded") + output + marker("D;0"))
            return model.displaySnapshot()
        }

        private fun marker(value: String) = "\u001b]133;$value\u0007"
    }
}
