package io.github.nyzeep.orchestella.terminal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

public class TerminalPasteGuardTest {

    @Test
    public void plainSingleLineIsPastedWithoutConfirmation() {
        assertFalse(TerminalPasteGuard.requiresConfirmation("printf 你好"));
    }

    @Test
    public void lineBreaksAndUnsafeCharactersRequireConfirmation() {
        for (String separator : List.of("\n", "\r", "\r\n", "\u0085", "\u2028", "\u2029")) {
            assertTrue(TerminalPasteGuard.requiresConfirmation("one" + separator + "two"));
        }
        for (String control : List.of("\t", "\u0000", "\u0007", "\u001b", "\u007f", "\u009b", "\u202e")) {
            assertTrue(TerminalPasteGuard.requiresConfirmation("one" + control));
        }
    }

    @Test
    public void lengthThresholdCountsUnicodeCharacters() {
        String withinLimit = "🙂".repeat(4096);
        assertFalse(TerminalPasteGuard.requiresConfirmation(withinLimit));
        assertTrue(TerminalPasteGuard.requiresConfirmation(withinLimit + "中"));
    }

    @Test
    public void summaryCountsCrLfAsOneLineBreakAndKeepsBracketedMode() {
        TerminalPasteGuard.Summary summary = TerminalPasteGuard.summarize("中🙂\r\n甲\r乙\n丙", true);
        assertEquals(4, summary.lineCount());
        assertEquals(9, summary.characterCount());
        assertEquals(List.of("中🙂", "甲", "乙"), summary.previewLines());
        assertTrue(summary.bracketedPaste());
    }

    @Test
    public void summaryMasksCredentialsAndControlsAndTruncatesAtAUnicodeBoundary() {
        String longLine = "a".repeat(39) + "🙂" + "z".repeat(40);
        TerminalPasteGuard.Summary summary = TerminalPasteGuard.summarize(
                "sample\u001b\u202e\nexport EXAMPLE_TOKEN=hidden\n" + longLine + "\nnot visible", false);
        assertEquals(List.of("sample��", "••••", "a".repeat(39) + "🙂…"), summary.previewLines());
        assertFalse(summary.bracketedPaste());
    }

    @Test
    public void summaryMasksCredentialLabelsSeparatedByTabs() {
        assertEquals(List.of("••••", "••••", "plain�tab"), TerminalPasteGuard.summarize(
                "export EXAMPLE_TOKEN\t=\tfixture\n--password\tfixture\nplain\ttab",
                false).previewLines());
    }

    @Test
    public void summaryMasksPrivateKeyLinesAndEmbeddedUrlCredentials() {
        assertEquals(List.of("••••", "••••", "••••"), TerminalPasteGuard.summarize(
                "-----BEGIN " + "PRIVATE KEY-----\nexample body\n-----END PRIVATE KEY-----",
                false).previewLines());
        assertEquals(List.of("••••"), TerminalPasteGuard.summarize(
                "curl https://example-user:hidden@" + "example.invalid/", false).previewLines());
    }
}
