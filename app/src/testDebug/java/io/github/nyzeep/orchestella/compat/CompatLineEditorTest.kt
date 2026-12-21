package io.github.nyzeep.orchestella.compat

import io.github.nyzeep.orchestella.compat.CompatLineEditor.Edit
import io.github.nyzeep.orchestella.compat.CompatLineEditor.Rejected
import io.github.nyzeep.orchestella.compat.CompatLineEditor.Submit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CompatLineEditorTest {
    private val editor = CompatLineEditor()
    private fun send(s: String) = editor.feed(s.toByteArray())

    private fun checkLine(value: String, position: Int = value.length) {
        assertEquals(value, editor.text)
        assertEquals(position, editor.cursor)
    }

    @Test fun imeGoCommitsOneSuffixAndOneEnter() {
        assertEquals(Edit, send("echo "))
        assertEquals(Submit("echo 你好"), send("你好\r"))
        checkLine("")
        assertEquals(Submit(""), send("\r\n"))
        assertEquals(Submit("pwd"), send("pwd\n"))
        assertEquals(Submit(""), send("   \r"))
    }

    @Test fun navigationAndDeletionFollowTerminalGraphemes() {
        for (cluster in listOf("中", "e\u0301", "🧑‍💻", "👍🏽", "🇨🇳", "⚠️")) {
            send("A" + cluster + "B")
            send("\u001b[D")
            checkLine("A" + cluster + "B", 1 + cluster.length)
            send("\u007f")
            checkLine("AB", 1)
            send(cluster)
            send("\u001bOD")
            checkLine("A" + cluster + "B", 1)
            send("\u001b[C")
            checkLine("A" + cluster + "B", 1 + cluster.length)
            send("\u001b[D")
            send("\u001b[3~")
            checkLine("AB", 1)
            editor.reset()
        }
    }

    @Test fun rejoiningCharactersCannotLeaveCursorInsideCluster() {
        send("🧑💻")
        send("\u001b[D")
        send("\u200d")
        checkLine("🧑‍💻")
        send("\b")
        checkLine("")
        send("🇨X🇳")
        send("\u001b[D")
        send("\b")
        checkLine("🇨🇳")
    }

    @Test fun homeEndAndCommonControlKeys() {
        send("边界")
        send("\u001b[H")
        send("x")
        checkLine("x边界", 1)
        send("\u0004")
        checkLine("x界", 1)
        send("\u001bOF")
        checkLine("x界")
        assertEquals(Edit, send("\u0004"))
        send("\u0001")
        checkLine("x界", 0)
        assertEquals(CompatLineEditor.Clear, send("\u000c"))
        checkLine("x界", 0)
        send("\u0005")
        checkLine("x界")
        assertEquals(CompatLineEditor.Interrupt, send("\u0003"))
        checkLine("")
        assertEquals(CompatLineEditor.Eof, send("\u0004"))
        send("\u001b[A")
        checkLine("")
    }

    @Test fun historyRestoresUnsubmittedTextAndCursorWithoutChangingOldEntries() {
        send("pwd\r")
        send("ls\r")
        send("ls\r")
        send("draft")
        send("\u001b[D")
        send("\u001b[A")
        checkLine("ls")
        send(" -a")
        send("\u001bOA")
        checkLine("pwd")
        send("\u001b[A")
        checkLine("pwd")
        send("\u001b[B")
        checkLine("ls")
        send("\u001bOB")
        checkLine("draft", 4)
        send("\u001b[B")
        checkLine("draft", 4)
    }

    @Test fun historyIsBoundedAndSessionLocal() {
        repeat(70) { send("echo $it\r") }
        repeat(80) { send("\u001b[A") }
        checkLine("echo 6")
        val fresh = CompatLineEditor()
        fresh.feed("\u001b[A".toByteArray())
        assertEquals("", fresh.text)
    }

    @Test fun tabCompletesOnlyUniqueCommandPrefixes() {
        send("lu")
        send("\t")
        checkLine("lua ")
        send("ec")
        send("\t")
        checkLine("lua ec")
        editor.reset()
        send("  ec")
        send("\t")
        checkLine("  echo ")
        editor.reset()
        send("c")
        send("\t")
        checkLine("c")
    }

    @Test fun onlyExactViewerCommandOnEnterCanLaunchAndIsRecallable() {
        send("vkv")
        send("\t")
        checkLine("vkview")
        assertEquals(CompatLineEditor.Viewer, send("\r"))
        checkLine("")
        send("\u001b[A")
        checkLine("vkview")
        send("\u0003")
        for (text in listOf("vkview ", " vkview", "vkview arg", "./vkview", "VKVIEW",
            "vkview | wc", "vkview>file", "'vkview'", "echo vkview")) {
            assertEquals(Submit(text), send("$text\r"))
        }
        assertEquals(Edit, editor.paste("vkview"))
        assertEquals(CompatLineEditor.Viewer, send("\r"))
    }

    @Test fun waylandAndSqlAreCompletedAsSeparateTerminalCommands() {
        send("wlv")
        send("\t")
        checkLine("wlview")
        assertEquals(Submit("wlview"), send("\r"))
        send("sq")
        send("\t")
        checkLine("sql ")
        assertEquals(Submit("sql select 6*7"), send("select 6*7\r"))
    }

    @Test fun clipboardAndBracketedPasteInsertTextOnly() {
        assertEquals(Edit, editor.paste("lua -e 'print(1)'"))
        assertEquals(Edit, send("\u001b[200~ | wc -l\u001b[201~"))
        checkLine("lua -e 'print(1)' | wc -l")
        assertEquals(Submit("lua -e 'print(1)' | wc -l"), send("\r"))
        for (value in listOf("\n", "pwd\r", "\u0003", "\u001b[A", "\u001b[201~pwd", "echo\tx", "\ud800")) {
            assertTrue(editor.paste(value) is Rejected)
            checkLine("")
        }
    }

    @Test fun multilineControlsAndInvalidUtf8NeverPartiallyExecute() {
        for (value in listOf("id\rpwd\r", "id\npwd", "pwd\r\n\n", "id\u0085pwd", "id\u2028pwd",
            "id\u2029pwd", "id\u202e", "id\u0000", "id\u009b2J", "\u001b[2J", "\u001b[200~id\rpwd\u001b[201~")) {
            editor.reset()
            send("echo safe")
            assertTrue(send(value) is Rejected)
            checkLine("echo safe")
            assertTrue(send("\r") is Rejected)
        }
        editor.reset()
        assertTrue(editor.feed(byteArrayOf(65, 0xc0.toByte(), 13)) is Rejected)
        checkLine("")
    }

    @Test fun sizeLimitCountsUtf8AndRejectsTheWholeCommit() {
        val full = "汉".repeat(1365) + "!"
        assertEquals(Submit(full), send(full + "\r"))
        send(full)
        assertTrue(send("x") is Rejected)
        checkLine(full)
        send("\u001b[D")
        assertTrue(send("\r") is Rejected)
        send("\u001b[3~")
        assertEquals(Submit(full.dropLast(1)), send("\r"))
        send("echo ")
        assertTrue(send("汉".repeat(1364) + "\r") is Rejected)
        checkLine("echo ")
        send("\u001b[A")
        send("\u001b[B")
        checkLine("echo ")
        assertTrue(send("\r") is Rejected)
        send("\u0003")
        assertTrue(editor.paste("x".repeat(4097)) is Rejected)
        checkLine("")
    }
}
