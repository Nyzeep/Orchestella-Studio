package io.github.nyzeep.orchestella.compat

import io.github.nyzeep.orchestella.terminal.TerminalGraphemeLayout
import io.github.nyzeep.orchestella.terminal.TerminalPasteGuard
import java.nio.charset.CharacterCodingException

/** One terminal session. The cursor is a UTF-16 boundary in [text], never a cell count. */
internal class CompatLineEditor {
    sealed interface Event
    data object Edit : Event
    data class Submit(val command: String) : Event
    data object Interrupt : Event
    data object Eof : Event
    data object Clear : Event
    data object Viewer : Event
    data class Rejected(val message: String) : Event

    var text: String = ""
        private set
    var cursor: Int = 0
        private set

    private val history = mutableListOf<String>()
    private var index = 0
    private var draft = ""
    private var draftCursor = 0
    private var draftNeedsEdit = false
    private var needsEdit = false

    fun reset() {
        text = ""
        cursor = 0
        index = history.size
        draft = ""
        draftCursor = 0
        draftNeedsEdit = false
        needsEdit = false
    }

    /** TerminalInputConnection sends a complete key, UTF-8 commit or framed paste per write. */
    fun feed(bytes: ByteArray): Event {
        if (bytes.size > MAX_BYTES + PASTE_START.length + PASTE_END.length) return reject(TOO_LONG)
        val input = try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            return reject(INVALID_TEXT)
        }
        if (input.startsWith(PASTE_START) && input.endsWith(PASTE_END)) {
            return paste(input.substring(PASTE_START.length, input.length - PASTE_END.length))
        }
        return when (input) {
            "", "\u001b" -> Edit
            "\u0003" -> {
                reset()
                Interrupt
            }
            "\u000c" -> Clear
            "\u0004" -> if (text.isEmpty()) Eof else erase(cursor, next())
            "\b", "\u007f" -> erase(previous(), cursor)
            "\u001b[3~" -> erase(cursor, next())
            "\u0015" -> erase(0, cursor) // Ctrl+U
            "\u000b" -> erase(cursor, text.length) // Ctrl+K
            "\u001b[A", "\u001bOA", "\u0010" -> recall(-1)
            "\u001b[B", "\u001bOB", "\u000e" -> recall(1)
            "\u001b[C", "\u001bOC", "\u0006" -> move(next())
            "\u001b[D", "\u001bOD", "\u0002" -> move(previous())
            "\u001b[H", "\u001bOH", "\u001b[1~", "\u001b[7~", "\u0001" -> move(0)
            "\u001b[F", "\u001bOF", "\u001b[4~", "\u001b[8~", "\u0005" -> move(text.length)
            "\t" -> complete()
            else -> if (input.last() == '\r' || input.last() == '\n') submit(input) else paste(input)
        }
    }

    // IME Go may include the composed suffix and Enter in one atomic write.
    private fun submit(input: String): Event {
        if (needsEdit) return Rejected("请修改当前命令或按 Ctrl+C 清空后再运行")
        val result = paste(input.removeSuffix("\n").removeSuffix("\r"))
        if (result is Rejected) return result
        val command = text.ifBlank { "" }
        if (command.isNotEmpty() && command != history.lastOrNull()) {
            if (history.size == HISTORY_LIMIT) history.removeAt(0)
            history.add(command)
        }
        reset()
        // UI actions are never triggered by native output or script contents.
        return if (command == "vkview") Viewer else Submit(command)
    }

    /** Clipboard data can only insert text, even if it looks exactly like a key sequence. */
    fun paste(value: String): Event {
        if (value.isEmpty()) return Edit
        if (value.length > MAX_BYTES - text.length) return reject(TOO_LONG)
        if (TerminalPasteGuard.requiresConfirmation(value)) return reject(INVALID_TEXT)
        val line = text.replaceRange(cursor, cursor, value)
        val size = try {
            line.encodeToByteArray(throwOnInvalidSequence = true).size
        } catch (_: CharacterCodingException) {
            return reject(INVALID_TEXT)
        }
        if (size > MAX_BYTES) return reject(TOO_LONG)
        return update(line, cursor + value.length)
    }

    private fun reject(message: String): Rejected {
        // A later Enter must never execute just the prefix that fit.
        needsEdit = text.isNotEmpty()
        return Rejected(message)
    }

    private fun complete(): Event {
        if (cursor != text.length || text.isBlank()) return Edit
        val prefix = text.trimStart()
        val match = COMMANDS.singleOrNull { it.startsWith(prefix) } ?: return Edit
        return paste(match.substring(prefix.length) + if (match == "vkview" || match == "wlview") "" else " ")
    }

    private fun recall(step: Int): Event {
        val target = index + step
        if (target !in 0..history.size) return Edit
        if (index == history.size) {
            draft = text
            draftCursor = cursor
            draftNeedsEdit = needsEdit
        }
        index = target
        if (index != history.size) return update(history[index], history[index].length)
        text = draft
        needsEdit = draftNeedsEdit
        return move(draftCursor)
    }

    private fun previous(): Int {
        var previous = 0
        TerminalGraphemeLayout.forEachCluster(text, 0, cursor) { start, _, _ -> previous = start }
        return previous
    }

    private fun next(): Int = TerminalGraphemeLayout.clusterEnd(text, cursor, text.length)

    private fun erase(start: Int, end: Int): Event =
        if (start == end) Edit else update(text.removeRange(start, end), start)

    private fun update(line: String, position: Int): Event {
        text = line
        cursor = position
        needsEdit = false
        // Insertion or removal can join the surrounding characters into one grapheme.
        if (position in 1 until line.length) {
            TerminalGraphemeLayout.forEachCluster(line, 0, line.length) { start, end, _ ->
                if (start < position && position < end) cursor = end
            }
        }
        return Edit
    }

    private fun move(position: Int): Event {
        cursor = position
        return Edit
    }

    private companion object {
        const val MAX_BYTES = 4096
        const val HISTORY_LIMIT = 64
        const val TOO_LONG = "命令不能超过 4096 个 UTF-8 字节"
        const val INVALID_TEXT = "请输入单行 UTF-8 文本，不能包含控制字符"
        const val PASTE_START = "\u001b[200~"
        const val PASTE_END = "\u001b[201~"
        val COMMANDS = listOf("help", "pwd", "cd", "ls", "mkdir", "cat", "echo", "wc", "id", "uname",
            "bench", "lua", "edit", "exit", "clear", "vkview", "grep", "cut", "sort", "uniq", "head", "tail",
            "touch", "cp", "mv", "rm", "rmdir", "sh", "printf", "files", "projects", "apps", "wlview") +
            LinuxApp.entries.map { it.command }
    }
}
