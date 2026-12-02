package io.github.nyzeep.orchestella.terminal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.terminal.TerminalScreenModel.Snapshot;
import io.github.nyzeep.orchestella.terminal.TerminalScreenModel.Snapshot.CommandBlockSpan;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import org.junit.Test;

public final class ShellCommandTranscriptTest {
    private static String marker(String value) {
        return "\u001b]133;" + value + "\u0007";
    }

    private static void prompt(TerminalScreenModel model) {
        model.append(marker("A;orchestella=1") + "guest:~\r\n$ " + marker("B"));
    }

    private static String commandMarker(String command) {
        return marker("C;cmd=" + Base64.getEncoder().encodeToString(command.getBytes(StandardCharsets.UTF_8)));
    }

    private static void startCommand(TerminalScreenModel model, String command) {
        prompt(model);
        model.append(command + "\r\n" + commandMarker(command));
    }

    @Test public void synchronizedTranscriptFrameKeepsItsPresentedCursorStyle() {
        TerminalScreenModel model = new TerminalScreenModel(40, 8);
        model.setNanoClock(() -> 0L);
        model.takePresentation();
        model.append("\u001b[?2026h\u001b[2 q");
        prompt(model);
        model.append("\u001b[?2026l\u001b[?2026h\u001b[3 qnext");

        TerminalScreenModel.DisplayFrame frozen = model.takePresentation().frame();
        assertEquals(TerminalScreenModel.CursorShape.BLOCK, frozen.cursorShape());
        assertFalse(frozen.cursorStyleBlink());
        assertFalse(frozen.snapshot().text().contains("next"));
        assertTrue(frozen.snapshotVersion() < model.snapshotVersion());

        model.append("\u001b[?2026l");
        TerminalScreenModel.DisplayFrame released = model.takePresentation().frame();
        assertEquals(TerminalScreenModel.CursorShape.UNDERLINE, released.cursorShape());
        assertTrue(released.cursorStyleBlink());
        assertTrue(released.snapshot().text().contains("next"));
        assertEquals(model.snapshotVersion(), released.snapshotVersion());
    }

    @Test public void activeAndArchivedBlocksExposeOnlyTheBodyAsOutput() {
        TerminalScreenModel model = new TerminalScreenModel(40, 8);
        startCommand(model, "run");
        model.append("result-a\r\n\r\n  result-b\r\n\r\n");
        assertCommandBody(model.displaySnapshot());

        model.append(marker("D;0"));
        assertCommandBody(model.displaySnapshot());
    }

    private static void assertCommandBody(Snapshot snapshot) {
        CommandBlockSpan block = new CommandBlockSpan(0, 2, 3, 6);
        assertEquals(List.of(block), snapshot.commandBlockSpans());
        assertEquals(List.of(new Snapshot.CommandRange(0, 2)), snapshot.commandLineRanges());
        String[] lines = snapshot.text().split("\n", -1);
        assertEquals(List.of("result-a", "", "  result-b"),
                Arrays.asList(lines).subList(block.outputStartLine(), block.outputEndExclusive()));
        assertEquals(block, snapshot.commandBlockAtLine(0));
        assertEquals(block, snapshot.commandBlockAtLine(4));
        assertNull(snapshot.commandBlockAtLine(2));
        assertNull(snapshot.commandBlockAtLine(6));
    }

    @Test public void navigationFindsStrictlyAdjacentSubmittedAndCurrentPrompts() {
        TerminalScreenModel model = new TerminalScreenModel(40, 8);
        prompt(model);
        assertEquals(-1, model.displaySnapshot().nextPromptLine(-1));

        model.append("first\r\n" + commandMarker("first") + "one\r\n" + marker("D;0"));
        startCommand(model, "second");
        model.append("two\r\n");
        Snapshot active = model.displaySnapshot();
        assertEquals(-1, active.previousPromptLine(0));
        assertEquals(0, active.nextPromptLine(-1));
        assertEquals(5, active.nextPromptLine(0));
        assertEquals(0, active.previousPromptLine(5));
        assertEquals(5, active.previousPromptLine(6));
        assertEquals(-1, active.nextPromptLine(5));

        model.append(marker("D;0") + marker("A;orchestella=1") + "guest:~\r\n");
        assertEquals(-1, model.displaySnapshot().nextPromptLine(5));
        model.append("$ " + marker("B") + "draft");
        Snapshot editing = model.displaySnapshot();
        assertEquals(10, editing.nextPromptLine(5));
        assertEquals(5, editing.previousPromptLine(10));
        assertEquals(10, editing.previousPromptLine(11));
        assertEquals(-1, editing.nextPromptLine(10));
        assertNull(editing.commandBlockAtLine(10));

        assertTrue(model.clearVisibleHistory());
        assertEquals(-1, model.displaySnapshot().nextPromptLine(-1));
    }

    @Test public void outputEndOffsetKeepsPrintedSpacesAndOmitsCursorAndErasePadding() {
        TerminalScreenModel model = new TerminalScreenModel(40, 8);
        startCommand(model, "print");
        model.append("  \u001b[31m\uD83D\uDE00 line  \u001b[0m\r\n\r\n    tail  "
                + "\u001b[25G\u001b[41m\u001b[K\u001b[0m");
        String expected = "  \uD83D\uDE00 line  \n\n    tail  ";
        Snapshot active = model.displaySnapshot();
        assertTrue(active.text().endsWith("tail" + " ".repeat(32)));
        assertEquals(expected, outputThroughEndOffset(active));

        model.append("\r\n\r\n" + marker("D;0"));
        assertEquals(expected, outputThroughEndOffset(model.displaySnapshot()));
    }

    private static String outputThroughEndOffset(Snapshot snapshot) {
        CommandBlockSpan block = snapshot.commandBlockSpans().get(0);
        String text = snapshot.text();
        int start = 0;
        for (int i = 0; i < block.outputStartLine(); i++) {
            start = text.indexOf('\n', start) + 1;
        }
        return text.substring(start, snapshot.commandOutputEndOffset(block));
    }

    @Test public void copyingBodySkipsCursorPaddingOnAnEarlierLine() {
        TerminalScreenModel model = new TerminalScreenModel(40, 8);
        startCommand(model, "update");
        model.append("first  \r\nsecond\u001b[1;25H");
        Snapshot active = model.displaySnapshot();
        assertTrue(active.text().contains("first" + " ".repeat(20) + "\nsecond"));
        assertEquals("first  \nsecond", active.commandOutputText(active.commandBlockAtLine(0)));

        model.append(marker("D;0"));
        Snapshot archived = model.displaySnapshot();
        assertEquals("first  \nsecond", archived.commandOutputText(archived.commandBlockAtLine(0)));
    }

    @Test public void copyingBodySkipsColoredErasePaddingOnEarlierRows() {
        TerminalScreenModel model = new TerminalScreenModel(40, 8);
        startCommand(model, "paint");
        model.append("A  \u001b[41m\u001b[K\u001b[0m\r\n"
                + "\u001b[44m\u001b[K\u001b[0m\r\nB  ");
        Snapshot active = model.displaySnapshot();
        model.append(marker("D;0"));
        Snapshot archived = model.displaySnapshot();
        String expected = "A  \n\nB  ";
        assertEquals(List.of(expected, expected), List.of(
                active.commandOutputText(active.commandBlockAtLine(0)),
                archived.commandOutputText(archived.commandBlockAtLine(0))));

        String coloredRows = "A" + " ".repeat(39) + "\n" + " ".repeat(40) + "\nB";
        assertTrue(active.text().contains(coloredRows));
        assertTrue(archived.text().contains(coloredRows));

        model.resize(3, 8);
        Snapshot narrowed = model.displaySnapshot();
        assertEquals(expected, narrowed.commandOutputText(narrowed.commandBlockAtLine(0)));
    }

    @Test public void copyingArchivedBodySkipsPaddingWhenRetentionClipsIntoARow() {
        TerminalScreenModel model = new TerminalScreenModel(80, 8);
        startCommand(model, "paint");
        model.append("A  \u001b[41m\u001b[K\u001b[0m\r\n".repeat(400) + "last-row" + marker("D;0"));
        Snapshot archived = model.displaySnapshot();
        // The 32,000-char history limit cuts after the three printed cells on row six.
        // Only that row's newline survives copying, followed by the remaining full rows.
        assertEquals("\n" + "A  \n".repeat(394) + "last-row",
                archived.commandOutputText(archived.commandBlockAtLine(0)));
    }

    @Test public void cursorInWideContinuationUsesBaseOffsetAndKeepsItsLogicalColumn() {
        TerminalScreenModel model = new TerminalScreenModel(40, 8, false);
        model.append("\u4E2DX\r\u001b[2G");
        Snapshot snapshot = model.snapshot();
        assertEquals("\u4E2DX", snapshot.text());
        assertEquals(1, model.cursorColumn());
        assertEquals(0, snapshot.cursorOffset);
    }

    @Test public void emptyOutputLeavesANavigableHeadWithNothingToCopy() {
        TerminalScreenModel model = new TerminalScreenModel(40, 8);
        startCommand(model, "silent");
        model.append("\r\n\u001b[18G\u001b[41m\u001b[K\u001b[0m");
        assertEmptyOutput(model.displaySnapshot());

        model.append(marker("D;0"));
        assertEmptyOutput(model.displaySnapshot());
    }

    private static void assertEmptyOutput(Snapshot snapshot) {
        CommandBlockSpan block = new CommandBlockSpan(0, 2, 2, 2);
        assertEquals(List.of(block), snapshot.commandBlockSpans());
        assertEquals(-1, snapshot.commandOutputEndOffset(block));
        assertEquals("", snapshot.commandOutputText(block));
        assertEquals(0, snapshot.nextPromptLine(-1));
        assertEquals(block, snapshot.commandBlockAtLine(1));
        assertNull(snapshot.commandBlockAtLine(2));
    }

    @Test public void rangesRequireAnExplicitIntegrationAndAValidSubmissionOnThePrimaryScreen() {
        TerminalScreenModel plain = new TerminalScreenModel(40, 8);
        plain.append(marker("A") + "looks like a prompt $ " + marker("B") + commandMarker("fake")
                + "\r\nraw\r\n" + marker("D;0"));
        assertNoCommandBlocks(plain.displaySnapshot());

        TerminalScreenModel disabled = new TerminalScreenModel(40, 8, false);
        startCommand(disabled, "print");
        disabled.append("output" + marker("D;0"));
        assertNoCommandBlocks(disabled.displaySnapshot());

        TerminalScreenModel integrated = new TerminalScreenModel(40, 8);
        prompt(integrated);
        integrated.append("hidden\r\n" + marker("C") + "plain\r\n" + marker("D;0"));
        assertNoCommandBlocks(integrated.displaySnapshot());
        startCommand(integrated, "visible");
        integrated.append("body" + marker("D;0") + "\u001b[?1049h");
        startCommand(integrated, "fake");
        integrated.append("full-screen output" + marker("D;0"));
        assertNoCommandBlocks(integrated.displaySnapshot());
        integrated.append("\u001b[?1049l");
        Snapshot restored = integrated.displaySnapshot();
        assertEquals(1, restored.commandBlockSpans().size());
        assertEquals("body", restored.commandOutputText(restored.commandBlockSpans().get(0)));
    }

    private static void assertNoCommandBlocks(Snapshot snapshot) {
        assertTrue(snapshot.commandLineRanges().isEmpty());
        assertTrue(snapshot.commandBlockSpans().isEmpty());
        assertNull(snapshot.commandBlockAtLine(0));
        assertEquals(-1, snapshot.previousPromptLine(5));
        assertEquals(-1, snapshot.nextPromptLine(-1));
    }

    @Test public void resizeReprojectsWrappedHeadsAndBodiesIncludingImplicitArchiveAtA() {
        TerminalScreenModel model = new TerminalScreenModel(40, 8);
        startCommand(model, "abcdefgh");
        model.append("\uD83D\uDE00abcdef  ");
        Snapshot wide = model.displaySnapshot();
        assertSame(wide, model.displaySnapshot());
        assertEquals(List.of(new CommandBlockSpan(0, 2, 3, 4)), wide.commandBlockSpans());

        // A subsequent prompt finalizes an active command even when D is absent.
        prompt(model);
        model.resize(6, 8);
        Snapshot narrow = model.displaySnapshot();
        CommandBlockSpan wrapped = new CommandBlockSpan(0, 4, 5, 7);
        assertEquals(List.of(wrapped), narrow.commandBlockSpans());
        assertEquals(List.of(new Snapshot.CommandRange(0, 4)), narrow.commandLineRanges());
        assertEquals("\uD83D\uDE00abcd\nef  ", narrow.commandOutputText(wrapped));
        assertEquals(8, narrow.nextPromptLine(0));
        assertSame(narrow, model.displaySnapshot());
        assertEquals("\uD83D\uDE00abcdef  ", wide.commandOutputText(wide.commandBlockAtLine(0)));
    }

    @Test public void promptCaptureKeepsAWideGlyphEndingAtTheRightMargin() {
        TerminalScreenModel model = new TerminalScreenModel(4, 8);
        model.append(marker("A;orchestella=1") + "ab\u4E2D" + marker("B") + commandMarker("x"));
        Snapshot snapshot = model.displaySnapshot();
        assertTrue(snapshot.text().startsWith("ab\u4E2D\nx\n\n"));
        assertEquals(List.of(new Snapshot.CommandRange(0, 2)), snapshot.commandLineRanges());
    }

    @Test public void paneScrollbackEvictionKeepsTheHeadAndOnlyRetainedOutput() {
        TerminalScreenModel model = new TerminalScreenModel(12, 4);
        startCommand(model, "emit");
        StringBuilder stream = new StringBuilder();
        for (int i = 0; i < 2100; i++) stream.append("row").append(i).append("\r\n");
        model.append(stream.toString());
        Snapshot active = model.displaySnapshot();
        CommandBlockSpan block = new CommandBlockSpan(0, 2, 3, 2006);
        assertEquals(List.of(block), active.commandBlockSpans());
        assertEquals(97L, active.evictedHistoryRows);
        String body = active.commandOutputText(block);
        assertTrue(body.startsWith("row97\n"));
        assertTrue(body.endsWith("\nrow2099"));
        assertNull(active.commandBlockAtLine(2006));

        model.append(marker("D;0"));
        Snapshot archived = model.displaySnapshot();
        assertEquals(List.of(block), archived.commandBlockSpans());
        assertEquals(body, archived.commandOutputText(block));
    }

    @Test public void archivedBlockEvictionRebasesRangesAndCopyOffsets() {
        TerminalScreenModel model = new TerminalScreenModel(40, 8);
        for (int i = 0; i < 32; i++) {
            startCommand(model, "cmd" + i);
            model.append("out" + i + marker("D;0"));
        }
        Snapshot before = model.displaySnapshot();
        assertEquals("out0", before.commandOutputText(before.commandBlockAtLine(0)));

        startCommand(model, "latest");
        model.append("  latest body  " + marker("D;0"));
        prompt(model);
        Snapshot after = model.displaySnapshot();
        assertEquals(5L, after.evictedHistoryRows);
        assertEquals(32, after.commandBlockSpans().size());
        assertEquals("out1", after.commandOutputText(after.commandBlockAtLine(0)));
        CommandBlockSpan block = new CommandBlockSpan(155, 157, 158, 159);
        assertEquals(block, after.commandBlockAtLine(158));
        assertEquals("  latest body  ", after.commandOutputText(block));
        assertEquals(160, after.nextPromptLine(155));
        assertEquals(155, after.previousPromptLine(160));
        assertEquals("out0", before.commandOutputText(before.commandBlockAtLine(0)));
    }
}
