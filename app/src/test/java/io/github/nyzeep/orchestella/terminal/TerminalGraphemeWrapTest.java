package io.github.nyzeep.orchestella.terminal;

import static org.junit.Assert.*;
import io.github.nyzeep.orchestella.TerminalSpan;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.Test;

/**
 * W03-02: semantic command wrapping is a grapheme-cluster operation.
 *
 * <p>Every assertion walks the real chain ({@link TerminalScreenModel} plus guest
 * OSC 133 markers), so the text under test is exactly what the renderer projects:
 * a wrap may only break between UAX #29 clusters, and each display line has to fit
 * the terminal's column budget as measured by the shared
 * {@link TerminalGraphemeLayout} engine.
 */
public final class TerminalGraphemeWrapTest {
    /** 🧑‍💻 — ZWJ sequence, one two-column cell. */
    private static final String ZWJ_TECHNOLOGIST = "\uD83E\uDDD1\u200D\uD83D\uDCBB";
    /** 🇨🇳 — regional-indicator pair, one two-column cell. */
    private static final String FLAG_CN = "\uD83C\uDDE8\uD83C\uDDF3";
    /** 👍🏽 — emoji plus skin-tone modifier, one two-column cell. */
    private static final String THUMBS_MEDIUM = "\uD83D\uDC4D\uD83C\uDFFD";
    /** ⚠️ — text-default base promoted by VS16, one two-column cell. */
    private static final String WARNING_VS16 = "\u26A0\uFE0F";
    /** e + COMBINING ACUTE ACCENT, one single-column cell. */
    private static final String E_ACUTE = "e\u0301";
    /** One unit of every cluster shape the wrap must keep whole. */
    private static final String MIXED =
            ZWJ_TECHNOLOGIST + FLAG_CN + THUMBS_MEDIUM + WARNING_VS16 + E_ACUTE;

    private static String marker(String value) { return "\u001b]133;" + value + "\u0007"; }
    private static String commandMarker(String command) {
        return marker("C;cmd=" + Base64.getEncoder().encodeToString(command.getBytes(StandardCharsets.UTF_8)));
    }
    private static void prompt(TerminalScreenModel model) {
        model.append(marker("A;orchestella=1") + "root@guest:~\r\n❯ " + marker("B"));
    }
    private static String highlightedCommand(TerminalScreenModel.Snapshot snapshot) {
        StringBuilder result = new StringBuilder();
        for (TerminalSpan span : snapshot.spans)
            if (span.isBold() && !span.isInverse()) result.append(span.getText());
        return result.toString();
    }
    private static String[] rows(String text) { return text.split("\n", -1); }

    private static void assertEveryLineFits(TerminalScreenModel.Snapshot snapshot, int columns) {
        for (String row : rows(snapshot.text())) {
            int width = TerminalSelectionGeometry.lineColumns(row, 0, row.length());
            assertTrue("Display line exceeds " + columns + " columns (" + width + "): " + row,
                    width <= columns);
        }
    }

    /** No line break may fall inside any of the cluster shapes above. */
    private static void assertClustersStayWhole(String text) {
        assertFalse("ZWJ sequence split across display lines", text.contains("\u200d\n"));
        assertFalse("ZWJ sequence split across display lines", text.contains("\n\u200d"));
        assertFalse("flag split across display lines", text.contains("\uD83C\uDDE8\n"));
        assertFalse("flag split across display lines", text.contains("\n\uD83C\uDDF3"));
        assertFalse("skin tone split from its base", text.contains("\uD83D\uDC4D\n"));
        assertFalse("VS16 split from its base", text.contains("\u26A0\n"));
        assertFalse("combining mark split from its base", text.contains("\n\u0301"));
        for (String row : rows(text)) {
            assertFalse("No display line may start with a low surrogate",
                    !row.isEmpty() && Character.isLowSurrogate(row.charAt(0)));
            assertFalse("No display line may end with a high surrogate",
                    !row.isEmpty() && Character.isHighSurrogate(row.charAt(row.length() - 1)));
        }
    }

    @Test public void emojiClustersAreNeverSplitAcrossDisplayLines() {
        TerminalScreenModel model = new TerminalScreenModel(25, 20);
        prompt(model);
        String command = "echo " + MIXED.repeat(5);
        model.append(command + "\r\n" + commandMarker(command) + "ok\r\n" + marker("D;0"));
        TerminalScreenModel.Snapshot display = model.displaySnapshot();
        String text = display.text();
        assertTrue("Every cluster survives the wrap", text.contains(ZWJ_TECHNOLOGIST));
        assertTrue("Every cluster survives the wrap", text.contains(FLAG_CN));
        assertTrue("Every cluster survives the wrap", text.contains(THUMBS_MEDIUM));
        assertTrue("Every cluster survives the wrap", text.contains(WARNING_VS16));
        assertTrue("Every cluster survives the wrap", text.contains(E_ACUTE));
        assertEquals("Wrap may only add line breaks",
                command, highlightedCommand(display).replace("\n", ""));
        assertClustersStayWhole(text);
        assertEveryLineFits(display, 25);
    }

    @Test public void longEmojiCommandAt41ColumnsKeepsEveryCluster() {
        TerminalScreenModel model = new TerminalScreenModel(41, 24);
        prompt(model);
        String command = "echo " + MIXED.repeat(6);
        model.append(command + "\r\n" + commandMarker(command) + "done\r\n" + marker("D;0"));
        TerminalScreenModel.Snapshot display = model.displaySnapshot();
        String highlighted = highlightedCommand(display);
        assertTrue("Wrapped command must span more than one display line", highlighted.contains("\n"));
        assertEquals("Wrap may only add line breaks", command, highlighted.replace("\n", ""));
        assertClustersStayWhole(display.text());
        assertEveryLineFits(display, 41);
    }

    @Test public void resizedTranscriptKeepsClustersWholeAt19And160Columns() {
        TerminalScreenModel model = new TerminalScreenModel(41, 24);
        prompt(model);
        String command = "echo " + MIXED.repeat(6);
        model.append(commandMarker(command) + "done\r\n" + marker("D;0"));
        assertEquals("Baseline wrap changes nothing but line breaks",
                command, highlightedCommand(model.displaySnapshot()).replace("\n", ""));
        assertEveryLineFits(model.displaySnapshot(), 41);

        model.resize(19, 24);
        TerminalScreenModel.Snapshot narrow = model.displaySnapshot();
        assertClustersStayWhole(narrow.text());
        assertEveryLineFits(narrow, 19);
        assertEquals("Narrow resize must not drop or split a cluster",
                command, highlightedCommand(narrow).replace("\n", ""));

        model.resize(160, 24);
        TerminalScreenModel.Snapshot wide = model.displaySnapshot();
        assertClustersStayWhole(wide.text());
        assertEveryLineFits(wide, 160);
        assertEquals("Wide resize lays the command out on one line",
                command, highlightedCommand(wide));
    }

    @Test public void trailingResultCursorMapsPastTheWrappedEmojiCommand() {
        TerminalScreenModel model = new TerminalScreenModel(41, 24);
        prompt(model);
        String command = "echo " + MIXED.repeat(6);
        model.append(commandMarker(command) + "result");
        TerminalScreenModel.Snapshot display = model.displaySnapshot();
        assertTrue("Command must actually wrap", highlightedCommand(display).contains("\n"));
        assertEquals("Cursor lands right after the last result character",
                display.text().lastIndexOf("result") + 6, display.cursorOffset);
    }

    /**
     * Regression guard for the shared width engine: measuring one code point at a
     * time counted VS16 as zero width and a flag pair as four columns, so this
     * transcript overflowed its 8-column budget. Each cluster is two columns here.
     */
    @Test public void perCodePointWidthsWouldOverflowTheColumnBudget() {
        TerminalScreenModel model = new TerminalScreenModel(8, 24);
        prompt(model);
        String command = "echo " + WARNING_VS16.repeat(6) + FLAG_CN.repeat(6);
        model.append(commandMarker(command) + "done\r\n" + marker("D;0"));
        TerminalScreenModel.Snapshot display = model.displaySnapshot();
        assertEveryLineFits(display, 8);
        assertClustersStayWhole(display.text());
        assertEquals("Every cluster stays inside the highlighted command",
                command, highlightedCommand(display).replace("\n", ""));
        // The VS16 run alone is twelve columns: it must occupy two 8-column lines.
        String highlighted = highlightedCommand(display);
        int lines = 0;
        for (String row : rows(highlighted)) if (!row.isEmpty()) lines++;
        assertTrue("A twelve-column emoji run cannot fit on one 8-column line", lines >= 2);
    }
}
