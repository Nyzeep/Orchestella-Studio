package io.github.nyzeep.orchestella.terminal;

import static org.junit.Assert.*;
import io.github.nyzeep.orchestella.TerminalSpan;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.Test;

/**
 * W03-02: 字素簇引擎（{@link TerminalGraphemeLayout}）、VT 网格（{@link TerminalScreenModel}）与
 * 选择几何（{@link TerminalSelectionGeometry}）必须把同一段文本切成同样的格。
 *
 * <p>纯 JVM：不依赖 Robolectric / Android。emoji 一律写成 Unicode 转义，避免源码编码把
 * ZWJ（U+200D）或变体选择符吃掉。
 */
public final class TerminalGraphemeClusterTest {

    /** 🧑‍💻 U+1F9D1 ZWJ U+1F4BB —— 5 个 char、2 列。 */
    private static final String TECHNOLOGIST = "\uD83E\uDDD1\u200D\uD83D\uDCBB";
    /** 👨‍👩‍👧‍👦 —— 11 个 char、2 列。 */
    private static final String FAMILY = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66";
    /** 🇨🇳 —— 两个 Regional Indicator，4 个 char、2 列。 */
    private static final String CHINA = "\uD83C\uDDE8\uD83C\uDDF3";
    /** 🇺🇸 */
    private static final String USA = "\uD83C\uDDFA\uD83C\uDDF8";
    /** 👍🏽 —— 基字符 + 肤色修饰符，2 列。 */
    private static final String THUMBS_MEDIUM = "\uD83D\uDC4D\uD83C\uDFFD";
    /** ⚠️ —— U+26A0 + VS16，升级为 2 列。 */
    private static final String WARNING_EMOJI = "\u26A0\uFE0F";
    /** ⚠︎ —— U+26A0 + VS15，钉死为 1 列。 */
    private static final String WARNING_TEXT = "\u26A0\uFE0E";

    private static final String[] FRAGMENTS = {
            TECHNOLOGIST,
            CHINA,
            FAMILY,
            THUMBS_MEDIUM,
            WARNING_EMOJI,
            "e\u0301",
            "\u4F60\u597D",
            "\u001b[31m",
            "\u001b[0m",
            "\u001b]133;A;orchestella=1\u0007",
            "\u001b]133;B\u0007",
            "\u001b]3008;start=abc\u0007",
            "\u001b]3008;end=abc\u0007",
            "abc",
            "\r\n",
    };

    private static String line(TerminalScreenModel model, int row) {
        return model.snapshot().text().split("\n", -1)[row].stripTrailing();
    }

    private static int columns(String text) {
        return TerminalGraphemeLayout.columns(text, 0, text.length());
    }

    private static int lineColumns(String line) {
        return TerminalSelectionGeometry.lineColumns(line, 0, line.length());
    }

    // ---------------------------------------------------------------- A. 引擎层

    @Test public void columnsMatchesTheDeclaredSingleCellWidthOfEveryClusterShape() {
        assertEquals("ZWJ technologist is one two-column cell", 2, columns(TECHNOLOGIST));
        assertEquals("ZWJ family is one two-column cell", 2, columns(FAMILY));
        assertEquals("Flag pair is one two-column cell", 2, columns(CHINA));
        assertEquals("Skin-tone modifier rides along", 2, columns(THUMBS_MEDIUM));
        assertEquals("VS16 promotes to emoji presentation", 2, columns(WARNING_EMOJI));
        assertEquals("VS15 keeps text presentation", 1, columns(WARNING_TEXT));
        assertEquals("Red heart + VS16", 2, columns("\u2764\uFE0F"));
        assertEquals("Red heart + VS15", 1, columns("\u2764\uFE0E"));
        assertEquals("Keycap sequence 1\uFE0F\u20E3", 2, columns("1\uFE0F\u20E3"));
        assertEquals("CJK ideograph is wide", 2, columns("\u4F60"));
        assertEquals("Base + combining acute is still one column", 1, columns("e\u0301"));
        assertEquals("ASCII", 1, columns("a"));
        // 孤立的扩展字符没有基字符可依附：columns() 仍按 1 列推进，网格不能塌成 0 列。
        assertEquals("Orphan combining mark still advances one column", 1, columns("\u0301"));
    }

    @Test public void forEachClusterReportsExactBoundariesWidthsAndCharLengths() {
        String text = "a" + TECHNOLOGIST + CHINA + "e\u0301";
        assertEquals("Java char length of the sample", 12, text.length());
        List<int[]> seen = new ArrayList<>();
        TerminalGraphemeLayout.forEachCluster(text, 0, text.length(),
                (start, end, width) -> seen.add(new int[]{start, end, width}));
        assertEquals("Exactly four clusters", 4, seen.size());
        int[][] expected = {
                {0, 1, 1},    // 'a'
                {1, 6, 2},    // 🧑‍💻：代理对 + ZWJ + 代理对 = 5 char
                {6, 10, 2},   // 🇨🇳：两个 Regional Indicator = 4 char
                {10, 12, 1},  // e + U+0301
        };
        for (int i = 0; i < expected.length; i++) {
            assertArrayEquals("Cluster " + i + " boundaries and width", expected[i], seen.get(i));
        }
        assertEquals("Column total of the sample", 6, columns(text));
    }

    @Test public void clusterEndSurvivesTruncatedAndOrphanSurrogates() {
        // 单独的半个代理对：读成 U+FFFD 并按 1 个 char 前进，而不是抛异常。
        assertEquals("Lone high surrogate ends after itself", 1,
                TerminalGraphemeLayout.clusterEnd("\uD83D", 0, 1));
        assertEquals("Lone low surrogate ends after itself", 1,
                TerminalGraphemeLayout.clusterEnd("\uDC4D", 0, 1));
        // limit 砍在代理对中间：同样不能越界。
        assertEquals("Limit inside a surrogate pair clamps", 2,
                TerminalGraphemeLayout.clusterEnd(TECHNOLOGIST, 0, 2));
        // limit 恰好砍在代理对中间：截断处读成 U+FFFD，索引停在 limit 上而不是越过它。
        assertEquals("Truncated pair stops at the limit", 3,
                TerminalGraphemeLayout.clusterEnd("ab\uD83D\uDC4D", 2, 3));
        // 完整的代理对则前进两个 char。
        assertEquals("Complete pair advances two chars", 4,
                TerminalGraphemeLayout.clusterEnd("ab\uD83D\uDC4D", 2, 4));
    }

    @Test public void scannerJoinsReportsWhetherCodePointContinuesTheCluster() {
        TerminalGraphemeLayout.Scanner scanner = new TerminalGraphemeLayout.Scanner();
        scanner.reset();
        assertFalse("Fresh scanner has no cluster", scanner.hasCluster());
        assertEquals("👩 is one two-column cell", 2, scanner.append(0x1F469));
        assertTrue("Scanner now holds a cluster", scanner.hasCluster());
        assertTrue("ZWJ continues the cluster", scanner.joins(0x200D));
        assertFalse("ASCII 'a' starts a new cluster", scanner.joins('a'));
        assertTrue("Skin-tone modifier continues the cluster", scanner.joins(0x1F3FD));
        assertTrue("VS16 continues the cluster", scanner.joins(0xFE0F));

        TerminalGraphemeLayout.Scanner flag = new TerminalGraphemeLayout.Scanner();
        flag.append(0x1F1E8);                 // 🇨
        assertTrue("Second regional indicator pairs up", flag.joins(0x1F1F3)); // 🇳
        flag.append(0x1F1F3);
        assertEquals("Flag pair resolves to two columns", 2, flag.width());
        assertFalse("Third regional indicator starts a new flag", flag.joins(0x1F1FA)); // 🇺
    }

    // ------------------------------------------------------------ B. 网格建格

    @Test public void zwjSequenceTakesOneCellOneSpanAndThreeColumnsWithTrailingAscii() {
        TerminalScreenModel model = new TerminalScreenModel(20, 4);
        model.append(TECHNOLOGIST + "X");
        assertEquals("Cluster 2 columns + X 1 column", 3, model.cursorColumn());
        assertEquals("Cluster and X share the first line", TECHNOLOGIST + "X", line(model, 0));
        assertTrue("The whole ZWJ sequence is one span", containsSpan(model, TECHNOLOGIST));
        assertEquals("No replacement characters", -1, model.snapshot().text().indexOf('\ufffd'));
    }

    @Test public void flagsSkinToneAndVariationSelectorsAdvanceTheirDeclaredColumns() {
        TerminalScreenModel flags = new TerminalScreenModel(20, 4);
        flags.append(CHINA + USA);
        assertEquals("Two flag cells are four columns", 4, flags.cursorColumn());

        TerminalScreenModel thumbs = new TerminalScreenModel(20, 4);
        thumbs.append(THUMBS_MEDIUM);
        assertEquals("Skin-tone cluster is two columns", 2, thumbs.cursorColumn());

        TerminalScreenModel emoji = new TerminalScreenModel(20, 4);
        emoji.append(WARNING_EMOJI);
        assertEquals("VS16 presentation is two columns", 2, emoji.cursorColumn());

        TerminalScreenModel textPresentation = new TerminalScreenModel(20, 4);
        textPresentation.append(WARNING_TEXT);
        assertEquals("VS15 presentation stays one column", 1, textPresentation.cursorColumn());
    }

    @Test public void wideClusterAtTheLineEndWrapsAsAWholeCell() {
        TerminalScreenModel model = new TerminalScreenModel(4, 3);
        model.append("AAA" + TECHNOLOGIST);
        assertEquals("Full row stays on row 0", "AAA", line(model, 0));
        assertEquals("Cluster wraps whole onto row 1", TECHNOLOGIST, line(model, 1));
        assertEquals("Cluster landed on row 1", 1, model.cursorRow());
        assertEquals("Cursor sits after the two-column cluster", 2, model.cursorColumn());
        String[] rows = model.snapshot().text().split("\n", -1);
        assertEquals("Row 0 uses three columns", 3, lineColumns(rows[0].stripTrailing()));
        assertEquals("Row 1 uses two columns", 2, lineColumns(rows[1].stripTrailing()));
    }

    @Test public void backspaceOverWideCellClearsBothHalvesWithoutOrphanColumns() {
        // 你 占 0-1 列；两次退格后 X 落在列 0，整个宽字符连后半格一起清掉。
        TerminalScreenModel model = new TerminalScreenModel(10, 4);
        model.append("\u4F60\b\bX");
        assertEquals("Only X is left", "X", line(model, 0));
        assertEquals("Cursor follows the written X", 1, model.cursorColumn());
        assertEquals("Line is one column wide", 1, lineColumns(line(model, 0)));
        assertFalse("No orphan half cell of the wide glyph", model.snapshot().text().contains("\u4F60"));

        // 保留 A 的情形：A 仍在列 2，X 覆盖列 1（你 的续格），列 0 留一个空格占位。
        // 网格不会留下孤立的半格，但列 0 的占位空格仍然占 1 列，故文本是 " XA"。
        TerminalScreenModel kept = new TerminalScreenModel(10, 4);
        kept.append("\u4F60A\b\bX");
        assertEquals("A stays at column 2", " XA", line(kept, 0));
        assertEquals("Whole wide glyph was dropped", -1, kept.snapshot().text().indexOf('\u4F60'));
        assertEquals("Placeholder blank + X + A", 3, lineColumns(line(kept, 0)));
        assertEquals("Cursor is right after X", 2, kept.cursorColumn());
        assertEquals("No replacement characters", -1, kept.snapshot().text().indexOf('\ufffd'));
    }

    @Test public void vs16PromotesAOneColumnBaseInPlaceWithoutShiftingTheLine() {
        // 一次 append：⚠ 与 VS16 在同一个 put 序列里。
        TerminalScreenModel whole = new TerminalScreenModel(10, 4);
        whole.append(WARNING_EMOJI + "Z");
        assertEquals("⚠️ took two columns then Z", 3, whole.cursorColumn());
        assertEquals("Line holds the promoted cluster", WARNING_EMOJI + "Z", line(whole, 0));

        // 逐字符 append：base 先落格，VS16 稍后把它原地升级为 2 列。
        TerminalScreenModel incremental = new TerminalScreenModel(10, 4);
        incremental.append("\u26A0");
        assertEquals("Bare warning sign is one column", 1, incremental.cursorColumn());
        incremental.append("\uFE0F");
        assertEquals("VS16 widens the existing cell in place", 2, incremental.cursorColumn());
        incremental.append("Z");
        assertEquals("Z follows the widened cell", 3, incremental.cursorColumn());
        assertEquals("Both paths render the same line", WARNING_EMOJI + "Z", line(incremental, 0));
        assertEquals("Both paths agree on the snapshot", whole.snapshot().text(), incremental.snapshot().text());
    }

    @Test public void writingAClusterOverHalfOfAWideCellStaysInBounds() {
        TerminalScreenModel model = new TerminalScreenModel(6, 3);
        model.append("\u4F60");
        assertEquals("Wide glyph occupies columns 0-1", 2, model.cursorColumn());
        model.append("\u001b[1;2H" + CHINA);   // 直接落在 你 的续格上
        assertEquals("Flag ends after its two columns", 3, model.cursorColumn());
        String first = line(model, 0);
        assertTrue("Line still fits the grid", lineColumns(first) <= 6);
        assertEquals("No replacement characters", -1, model.snapshot().text().indexOf('\ufffd'));
        assertFalse("The overwritten half cell is not left behind", first.startsWith("\u4F60"));
    }

    @Test public void wholeAndCharSplitStreamsProduceTheSameText() {
        String stream = "a" + TECHNOLOGIST + CHINA + THUMBS_MEDIUM + WARNING_EMOJI + "e\u0301" + "Z";
        TerminalScreenModel whole = new TerminalScreenModel(40, 6);
        TerminalScreenModel split = new TerminalScreenModel(40, 6);
        whole.append(stream);
        for (int i = 0; i < stream.length(); i++) split.append(stream.substring(i, i + 1));
        assertEquals("Fragmentation must not change the text", whole.snapshot().text(), split.snapshot().text());
        assertEquals("Fragmentation must not change the cursor", whole.cursorColumn(), split.cursorColumn());
        assertEquals("No replacement characters", -1, split.snapshot().text().indexOf('\ufffd'));
    }

    // ------------------------------------------------------------ C. 几何一致性

    @Test public void selectionGeometrySnapsColumnsToClusterStarts() {
        String text = TECHNOLOGIST + "ab";   // char: 簇[0,5) 'a'@5 'b'@6
        assertEquals("Seven chars in the sample", 7, text.length());
        assertEquals("Two-column cluster + a + b", 4,
                TerminalSelectionGeometry.lineColumns(text, 0, text.length()));
        assertEquals("Column 1 inside the cluster snaps to its start", 0,
                TerminalSelectionGeometry.offsetAtColumn(text, 0, text.length(), 1));
        assertEquals("Column 3 is the char offset of 'b'", 6,
                TerminalSelectionGeometry.offsetAtColumn(text, 0, text.length(), 3));
        assertEquals("Exclusive end of the cluster maps to 'a' start", 2,
                TerminalSelectionGeometry.columnAtOffset(text, 0, text.length(), 5));
        assertEquals("Cluster start maps to column 0", 0,
                TerminalSelectionGeometry.columnAtOffset(text, 0, text.length(), 0));
    }

    @Test public void gridAndGeometryAgreeOnClusterColumns() {
        String text = "a" + CHINA + "b";
        TerminalScreenModel model = new TerminalScreenModel(20, 4);
        model.append(text);
        assertEquals("Grid cursor after a + flag + b", 4, model.cursorColumn());
        assertEquals("Geometry columns of the same text", 4,
                TerminalSelectionGeometry.lineColumns(text, 0, text.length()));
    }

    // ------------------------------------------------------------ D. 模糊分片

    /**
     * 固定种子分片：整体 append 与按 1..7 个 char 随机切分后的 append 必须渲染成同一块屏。
     * 按 char 切分（而不是按 UTF-8 字节）才是真实 chunk 的口径：模型自身缓存跨 chunk 的
     * 半个代理对，所以任何切点都不该产生 U+FFFD。
     */
    @Test public void fixedSeedCharFragmentsKeepSplitAndWholeStreamsIdentical() {
        Random random = new Random(20260302);
        for (int round = 0; round < 200; round++) {
            StringBuilder stream = new StringBuilder();
            int parts = 6 + random.nextInt(15);
            for (int i = 0; i < parts; i++) stream.append(FRAGMENTS[random.nextInt(FRAGMENTS.length)]);
            String text = stream.toString();

            TerminalScreenModel whole = new TerminalScreenModel(30, 8);
            TerminalScreenModel split = new TerminalScreenModel(30, 8);
            whole.append(text);
            for (int at = 0; at < text.length();) {
                int length = Math.min(1 + random.nextInt(7), text.length() - at);
                split.append(text.substring(at, at + length));
                at += length;
            }

            String rendered = split.displaySnapshot().text();
            assertEquals("Round " + round + " split must match the whole stream",
                    whole.displaySnapshot().text(), rendered);
            assertEquals("Round " + round + " must not leak replacement characters",
                    -1, rendered.indexOf('\ufffd'));
        }
    }

    /** 字节层拆包（会在片段边界产生残缺 UTF-8）：只要求不抛异常、模型仍然可用。 */
    @Test public void utf8ByteSplitsNeverThrowEvenMidSequence() {
        Random random = new Random(20260302);
        for (int round = 0; round < 40; round++) {
            StringBuilder stream = new StringBuilder();
            int parts = 6 + random.nextInt(15);
            for (int i = 0; i < parts; i++) stream.append(FRAGMENTS[random.nextInt(FRAGMENTS.length)]);
            byte[] bytes = stream.toString().getBytes(StandardCharsets.UTF_8);

            TerminalScreenModel split = new TerminalScreenModel(30, 8);
            for (int at = 0; at < bytes.length;) {
                int length = Math.min(1 + random.nextInt(7), bytes.length - at);
                split.append(new String(bytes, at, length, StandardCharsets.UTF_8));
                at += length;
            }

            assertNotNull("Round " + round + " still renders", split.displaySnapshot().text());
            assertEquals("Round " + round + " keeps its width", 30, split.columns());
            split.append("X");
            assertTrue("Round " + round + " accepts more input afterwards", split.snapshot().text().contains("X"));
        }
    }

    /** 行推进（LF/IND）后到达的组合符不得按旧行坐标并入上一行同列的格子。 */
    @Test public void combiningMarkAfterALineFeedCannotJoinTheRowAbove() {
        TerminalScreenModel model = new TerminalScreenModel(10, 4);
        model.append("abcd");
        assertEquals("Open cluster sits at row 0 column 3", 4, model.cursorColumn());
        model.append("\n");
        model.append("\u0301");
        assertEquals("Row 0 keeps its text", "abcd", line(model, 0));
        assertFalse("The mark must not attach to the previous row's cell",
                model.snapshot().text().contains("d\u0301"));

        TerminalScreenModel indexed = new TerminalScreenModel(10, 4);
        indexed.append("abcd\u001bD\u0301");
        assertEquals("ESC D also closes the row's cluster", "abcd", line(indexed, 0));
        assertFalse(indexed.snapshot().text().contains("d\u0301"));
    }

    @Test public void insertModeAndResizeKeepClustersWhole() {
        TerminalScreenModel model = new TerminalScreenModel(10, 3);
        model.append("\u001b[4h" + CHINA);
        assertEquals("A wide cluster still claims two columns under insert mode", 2, model.cursorColumn());
        model.append("\u001b[1;1H" + TECHNOLOGIST);
        assertTrue("Every row stays inside the grid",
                lineColumns(line(model, 0)) <= 10);

        TerminalScreenModel resized = new TerminalScreenModel(10, 3);
        resized.append("abc\u26A0");
        resized.resize(6, 3);
        resized.append("\uFE0F");
        assertEquals("Resize keeps the base cell addressable for a late selector", 6, resized.columns());
        assertTrue(lineColumns(line(resized, 0)) <= 6);
        assertFalse(resized.snapshot().text().contains("\ufffd"));
    }

    private static boolean containsSpan(TerminalScreenModel model, String cluster) {
        for (TerminalSpan span : model.snapshot().spans) if (span.getText().contains(cluster)) return true;
        return false;
    }
}
