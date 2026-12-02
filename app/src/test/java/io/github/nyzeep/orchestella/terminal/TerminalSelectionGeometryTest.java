package io.github.nyzeep.orchestella.terminal;

import static org.junit.Assert.assertEquals;

import io.github.nyzeep.orchestella.terminal.TerminalSelectionGeometry.Range;
import org.junit.Test;

public class TerminalSelectionGeometryTest {
    @Test public void selectsTheWholeAbsolutePathInsideADisplayLine() {
        String text = "echo\ncat /var/log/syslog now\npwd";
        Range path = new Range(9, 24);
        assertEquals(path, TerminalSelectionGeometry.wordRangeAt(text, 5, 28, 9));
        assertEquals(path, TerminalSelectionGeometry.wordRangeAt(text, 5, 28, 13));
        assertEquals(path, TerminalSelectionGeometry.wordRangeAt(text, 5, 28, 23));
    }

    @Test public void keepsUrlQueryAndFragmentTogetherBetweenDelimiters() {
        String url = "https://example.test/a%20b?x=1&y=two#log";
        String text = "get (" + url + ") status";
        Range expected = new Range(5, 5 + url.length());
        assertEquals(expected, TerminalSelectionGeometry.wordRangeAt(text, 0, text.length(), text.indexOf('?')));
        assertEquals(expected, TerminalSelectionGeometry.wordRangeAt(text, 0, text.length(), text.indexOf('#')));
    }

    @Test public void selectsAContiguousRunOfAsciiAndUnicodeSpaces() {
        String text = "cmd \t\u3000\u00a0next";
        assertEquals(new Range(3, 7), TerminalSelectionGeometry.wordRangeAt(text, 0, text.length(), 4));
    }

    @Test public void separatesCjkCellsFromAnAsciiIdentifier() {
        String text = "中文net_if-0工作";
        assertEquals(new Range(0, 1), TerminalSelectionGeometry.wordRangeAt(text, 0, text.length(), 0));
        assertEquals(new Range(2, 10), TerminalSelectionGeometry.wordRangeAt(text, 0, text.length(), 6));
        assertEquals(new Range(10, 11), TerminalSelectionGeometry.wordRangeAt(text, 0, text.length(), 10));
    }

    @Test public void selectsTheWholeZwjGraphemeFromAnyOfItsUtf16Offsets() {
        String text = "ok🧑‍💻🙂done";
        for (int offset = 2; offset < 7; offset++) {
            assertEquals(new Range(2, 7), TerminalSelectionGeometry.wordRangeAt(text, 0, text.length(), offset));
        }
        assertEquals(new Range(7, 9), TerminalSelectionGeometry.wordRangeAt(text, 0, text.length(), 7));
    }

    @Test public void selectsDisplayLineContentWithoutItsTerminatingNewline() {
        TerminalScreenModel screen = new TerminalScreenModel(20, 3, false);
        screen.append("one\r\n\r\ntwo\r");
        TerminalCanvasRenderer.LineModel model = TerminalCanvasRenderer.LineModel.from(screen.displaySnapshot());
        assertEquals(new Range(0, 3), TerminalSelectionGeometry.lineRange(model, 0));
        assertEquals(new Range(4, 4), TerminalSelectionGeometry.lineRange(model, 1));
        assertEquals(new Range(5, 8), TerminalSelectionGeometry.lineRange(model, 2));
    }

    @Test public void ordersDragBoundariesAndKeepsCollapsedSelectionsEmpty() {
        assertEquals(new Range(4, 14), TerminalSelectionGeometry.selectionRange(4, 14));
        assertEquals(new Range(4, 14), TerminalSelectionGeometry.selectionRange(14, 4));
        assertEquals(new Range(4, 4), TerminalSelectionGeometry.selectionRange(4, 4));
    }

    @Test public void readsCursorCellWidthFromNarrowWideAndJoinedGraphemes() {
        String text = "log\nA中🧑‍💻\nend";
        assertEquals(1, TerminalSelectionGeometry.cellWidthAtOffset(text, 4, 11, 4));
        assertEquals(2, TerminalSelectionGeometry.cellWidthAtOffset(text, 4, 11, 5));
        assertEquals(2, TerminalSelectionGeometry.cellWidthAtOffset(text, 4, 11, 8));
        assertEquals(1, TerminalSelectionGeometry.cellWidthAtOffset(text, 4, 11, 11));
    }

    @Test public void clampsWordHitsToTheGivenDisplayLine() {
        String text = "log\n中\nnext";
        assertEquals(new Range(4, 5), TerminalSelectionGeometry.wordRangeAt(text, 4, 5, 3));
        assertEquals(new Range(5, 5), TerminalSelectionGeometry.wordRangeAt(text, 4, 5, 5));
        assertEquals(new Range(5, 5), TerminalSelectionGeometry.wordRangeAt(text, 4, 5, 6));
        assertEquals(new Range(0, 0), TerminalSelectionGeometry.wordRangeAt("", 0, 0, 0));
    }

    @Test public void draggingAHandleSnapsToTheEdgesOfAWideGrapheme() {
        String text = "x👩‍💻z";
        assertEquals(1, TerminalSelectionGeometry.nearestBoundaryAtColumn(text, 0, text.length(), 1.9f));
        assertEquals(6, TerminalSelectionGeometry.nearestBoundaryAtColumn(text, 0, text.length(), 2.1f));
    }
}
