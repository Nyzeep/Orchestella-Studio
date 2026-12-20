package io.github.nyzeep.orchestella.compat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompatTerminalBufferTest {
    private val buffer = CompatTerminalBuffer()
    private val editor = CompatLineEditor()

    @Test fun lineEditsReplaceThePromptWithoutDuplicatingCommands() {
        buffer.connected()
        buffer.draw(editor)
        editor.feed("pw".toByteArray())
        buffer.draw(editor)
        editor.feed("d".toByteArray())
        buffer.draw(editor)
        val submitted = editor.feed("\r".toByteArray()) as CompatLineEditor.Submit
        buffer.begin(submitted.command)
        buffer.finish(CompatResult(0, "/home", 200, "/home"))
        buffer.draw(editor)
        val text = buffer.screen.snapshot().text()
        assertEquals(1, "pwd".toRegex().findAll(text).count())
        assertTrue(text.contains("/home"))
        assertTrue(text.contains("app@lite:~$"))
        assertTrue(buffer.screen.isCursorVisible)
        val display = buffer.screen.displaySnapshot()
        val block = display.commandBlockSpans().single()
        assertEquals("/home", display.commandOutputText(block).trim())
        assertEquals(1, "pwd".toRegex().findAll(display.text()).count())
    }

    @Test fun pasteAndRedrawKeepTheCursorOnTheSameRowAtNarrowWidths() {
        buffer.screen.resize(20, 7)
        editor.paste("测试".repeat(32))
        buffer.draw(editor)
        val row = buffer.screen.cursorRow()
        repeat(10) {
            editor.feed("\u001b[D".toByteArray())
            buffer.draw(editor)
            assertEquals(row, buffer.screen.cursorRow())
        }
        buffer.screen.resize(32, 7)
        buffer.draw(editor)
        assertTrue(buffer.screen.cursorColumn() in 1 until 32)
    }

    @Test fun commandOutputCannotClearTheScreenOrForgeTerminalControls() {
        buffer.begin("lua example.lua")
        buffer.finish(CompatResult(1, "\u001b[2J\u001b[?1049hbad\nline", 8, "/tmp"))
        buffer.draw(editor)
        val text = buffer.screen.snapshot().text()
        assertTrue(text.contains("lua example.lua"))
        assertTrue(text.contains("退出码 1"))
        assertTrue(text.contains("/tmp"))
        assertFalse(buffer.screen.isAlternateScreen)
    }
}
