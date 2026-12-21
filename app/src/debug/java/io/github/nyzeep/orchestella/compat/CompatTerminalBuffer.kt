package io.github.nyzeep.orchestella.compat

import io.github.nyzeep.orchestella.terminal.TerminalGraphemeLayout
import io.github.nyzeep.orchestella.terminal.TerminalScreenModel
import java.util.Base64

/** The shared screen owns scrollback and OSC 133 command blocks, including across rotation. */
internal class CompatTerminalBuffer {
    val screen = TerminalScreenModel(40, 24)
    private var cwd = "/home"

    fun connected() {
        cwd = "/home"
        screen.append("\u001b[5 q轻量 Linux · ARM64\r\n系统调用已受限，仍以应用身份运行。\r\n仅运行可信脚本。\r\n" +
            "sql 试用 SQLite · wlview 打开 Wayland 窗口\r\nhelp 查看命令 · projects 管理项目\r\n\r\n")
    }

    fun clear() {
        screen.reset()
        screen.append("\u001b[5 q")
    }

    private fun prompt(compact: Boolean): String {
        val path = when {
            cwd == "/home" -> "~"
            cwd.startsWith("/home/") -> "~" + cwd.drop(5)
            else -> cwd
        }
        val left = if (compact) "" else "\u001b[36mapp@lite\u001b[0m:\u001b[34m$path\u001b[0m"
        return "$left\u001b[1;32m$ \u001b[0m"
    }

    private fun columns(value: String) = TerminalGraphemeLayout.columns(value, 0, value.length)

    /** Keep a single live line, scroll it by whole graphemes, and commit the entire line on Enter. */
    fun draw(editor: CompatLineEditor) {
        val line = editor.text
        val cursor = editor.cursor
        val cols = screen.columns()
        val longPrompt = 11 + columns(cwd)
        val compact = longPrompt + 8 > cols
        val capacity = (cols - (if (compact) 2 else longPrompt) - 2).coerceAtLeast(1)
        val width = IntArray(1)
        var start = 0
        var before = TerminalGraphemeLayout.columns(line, 0, cursor)
        while (start < cursor && before > capacity) {
            start = TerminalGraphemeLayout.clusterEnd(line, start, cursor, width)
            before -= width[0].coerceAtLeast(1)
        }
        var end = cursor
        var after = 0
        while (end < line.length) {
            val next = TerminalGraphemeLayout.clusterEnd(line, end, line.length, width)
            val cells = width[0].coerceAtLeast(1)
            if (before + after + cells > capacity) break
            after += cells
            end = next
        }
        screen.append(buildString {
            append(ERASE).append(prompt(compact))
            append(line, start, end)
            if (after > 0) append("\u001b[").append(after).append('D')
        })
    }

    fun begin(command: String) {
        // The native renderer uses the submitted text for the command rail,
        // jump targets and copy-output action, not the echo in the active row.
        val encoded = Base64.getEncoder().encodeToString(command.toByteArray(Charsets.UTF_8))
        screen.append(ERASE + "\u001b]133;A;orchestella=1\u0007" + prompt(false) +
            "\u001b]133;B\u0007" + plain(command) + "\r\n\u001b]133;C;cmd=$encoded\u0007")
    }

    fun finish(result: CompatResult) {
        cwd = plain(result.cwd)
        if (result.output.isNotEmpty()) screen.append(plain(result.output) + "\r\n")
        if (result.exitCode != 0) screen.append("\u001b[31m退出码 " + result.exitCode + "\u001b[0m\r\n")
        screen.append("\u001b]133;D;" + result.exitCode + "\u0007")
    }

    fun notice(text: String) {
        screen.append(ERASE + plain(text) + "\r\n\u001b]133;D\u0007")
    }

    // Never let script output or file contents send terminal controls, links or forged OSC markers.
    private fun plain(text: String) = buildString {
        for (ch in text) when (ch) {
            '\n' -> append("\r\n")
            '\t' -> append("    ")
            else -> append(if (ch.isISOControl()) '�' else ch)
        }
    }

    private companion object {
        const val ERASE = "\r\u001b[2K"
    }
}
