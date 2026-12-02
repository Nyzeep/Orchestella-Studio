package io.github.nyzeep.orchestella.ui.screens.theme

import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FakeTerminalShellTest {

    private val theme = ThemeCatalog.constructivistWorkstation

    @Test
    fun bootTranscriptCarriesAnsiAndTheActivePaletteName() {
        val shell = FakeTerminalShell()
        val screen = shell.render(theme)
        assertTrue(screen.contains("\u001B["))
        assertTrue(screen.contains(theme.displayName))
        assertTwoLinePromptTail(screen)
    }

    /**
     * The preview must draw the same prompt as the guest's
     * `orchestella-prompt.sh`: a cyan `user@host:path` line, then a green `❯ `.
     * A single-line `user@host:~$ ` prompt is explicitly rejected — it hides the
     * two-line shape the user actually meets in the VM.
     */
    @Test
    fun promptIsTheTwoLineOrchestellaStyle() {
        val prompt = promptOnly()

        assertEquals("prompt must be exactly two lines: $prompt", 2, prompt.split("\r\n").size)
        val lines = prompt.split("\r\n")

        val context = lines[0]
        assertTrue("context line must be cyan: $context", context.startsWith("\u001B[36m"))
        assertTrue("context line must name user@host:path: $context", context.contains("user@orchestella:~"))

        val arrow = lines[1]
        assertTrue("arrow line must be green: $arrow", arrow.startsWith("\u001B[32m"))
        assertTrue("arrow line must end with `❯ ` and a space: $arrow", arrow.endsWith("❯\u001B[0m "))

        // No shell-classic suffixes, no deprecated blue path segment.
        assertFalse("prompt must not end with `$ `: $prompt", prompt.endsWith("$ "))
        assertFalse("prompt must not end with `# `: $prompt", prompt.endsWith("# "))
        assertFalse("prompt must not use the old blue `~`: $prompt", prompt.contains("\u001B[34m~"))
    }

    /** `clear` hides the banner and empties the transcript, leaving only the prompt. */
    private fun promptOnly(): String {
        val shell = FakeTerminalShell()
        shell.submit("clear", theme)
        return shell.render(theme)
    }

    private fun assertTwoLinePromptTail(screen: String) {
        val lines = screen.split("\r\n")
        assertTrue("prompt must end on the `❯ ` arrow line: $screen", lines.last().endsWith("❯\u001B[0m "))
        assertTrue("prompt must carry the cyan context line: $screen", lines[lines.size - 2].contains("\u001B[36m"))
        assertTrue("arrow line must be green: $screen", lines.last().startsWith("\u001B[32m"))
        assertFalse("single-line `$ ` prompt is obsolete: $screen", screen.endsWith("$ "))
        assertFalse("old blue `~` segment is obsolete: $screen", screen.contains("\u001B[34m~"))
    }

    @Test
    fun seededSampleOpensOnACommandAndItsColourStrip() {
        val shell = FakeTerminalShell()
        shell.seedSample(theme)
        val screen = shell.render(theme)

        assertTrue("sample must echo a typed command", screen.contains("theme"))
        assertTrue("sample must show the 16-colour strip", screen.contains("■"))
        assertTrue("seeding must not pollute the user's history", shell.historySnapshot().isEmpty())

        val rows = shell.transcriptSnapshot().size
        shell.seedSample(theme)
        assertEquals("seeding twice must not stack a second copy", rows, shell.transcriptSnapshot().size)
    }

    @Test
    fun helpListsExactlyTheFiveSupportedCommands() {
        val output = FakeTerminalShell().submit("help", theme).output
        listOf("help", "echo", "ls", "theme", "clear").forEach {
            assertTrue("help must mention $it", output.contains(it))
        }
    }

    @Test
    fun echoPrintsItsArgument() {
        assertEquals("hello world", FakeTerminalShell().submit("echo hello world", theme).output)
    }

    @Test
    fun lsListsTheFakeHomeDirectory() {
        val output = FakeTerminalShell().submit("ls", theme).output
        assertTrue(output.contains("Desktop"))
        assertTrue(output.contains("Projects"))
    }

    @Test
    fun themePrintsTheCurrentPaletteNameAndSixteenColourStrip() {
        val shell = FakeTerminalShell()
        val output = shell.submit("theme", theme).output
        assertTrue(output.contains(theme.displayName))
        assertTrue(output.contains("■"))
        assertTrue(output.contains("\u001B[9"))
    }

    @Test
    fun clearDropsTheTranscriptAndTheBanner() {
        val shell = FakeTerminalShell()
        shell.submit("echo old", theme)
        val result = shell.submit("clear", theme)
        assertTrue(result.cleared)
        assertTrue(shell.transcriptSnapshot().isEmpty())
        val screen = shell.render(theme)
        assertFalse(screen.contains("old"))
        assertFalse(screen.contains("Terminal Preview"))
        assertEquals("only the prompt survives a clear", promptOnly(), screen)
        assertTrue(screen.endsWith("❯\u001B[0m "))
    }

    @Test
    fun unknownCommandReportsNotFound() {
        val output = FakeTerminalShell().submit("dance", theme).output
        assertTrue(output.contains("command not found"))
        assertTrue(output.contains("dance"))
    }

    @Test
    fun historyKeepsTheLatestTwentyCommands() {
        val shell = FakeTerminalShell()
        repeat(25) { index -> shell.submit("echo $index", theme) }
        val history = shell.historySnapshot()
        assertEquals(ThemeStudioSpec.terminalHistoryLimit, history.size)
        assertEquals("echo 5", history.first())
        assertEquals("echo 24", history.last())
    }
}
