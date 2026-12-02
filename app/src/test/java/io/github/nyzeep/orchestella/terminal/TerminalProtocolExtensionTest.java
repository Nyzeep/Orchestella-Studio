package io.github.nyzeep.orchestella.terminal;

import static org.junit.Assert.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

/**
 * W03-02: extended VT protocol surface — synchronized output (DECSET 2026) with its
 * anti-deadlock guard, grapheme-cluster awareness (DECSET 2027), DECRQM capability
 * answers, DECSCUSR cursor shapes, the independent BEL hook and the OSC 3008 budget.
 */
public final class TerminalProtocolExtensionTest {
    private static String line(TerminalScreenModel model, int row) {
        return model.snapshot().text().split("\n", -1)[row].replaceFirst(" +$", "");
    }

    private static String marker(String value) { return "\u001b]133;" + value + "\u0007"; }

    @Test public void synchronizedOutputHoldsUntilTheGuestClosesTheBlock() {
        long[] now = {0};
        TerminalScreenModel model = new TerminalScreenModel(20, 4, false);
        model.setNanoClock(() -> now[0]);
        model.append("\u001b[?2026h");
        assertTrue(model.isSynchronizedOutputActive());
        model.append("half-frame");
        now[0] += 100_000_000L;
        assertTrue("100 ms is inside the 200 ms guard", model.isSynchronizedOutputActive());
        assertTrue(model.synchronizedOutputRemainingMillis() > 0);
        model.append("\u001b[?2026l");
        assertFalse(model.isSynchronizedOutputActive());
        assertEquals(0L, model.synchronizedOutputSinceNanos());
        assertEquals("half-frame", line(model, 0));
    }

    @Test public void unclosedSynchronizedBlockSelfReleasesAfterTheGuard() {
        long[] now = {0};
        TerminalScreenModel model = new TerminalScreenModel(20, 4, false);
        model.setNanoClock(() -> now[0]);
        model.append("\u001b[?2026h");
        now[0] += 199_000_000L;
        assertTrue(model.isSynchronizedOutputActive());
        now[0] += 2_000_000L;
        assertFalse("the 200 ms guard must release a hung frame", model.isSynchronizedOutputActive());
        assertEquals(0L, model.synchronizedOutputRemainingMillis());
    }

    @Test public void repeatedEnableCannotExtendAHungBlockForever() {
        long[] now = {0};
        TerminalScreenModel model = new TerminalScreenModel(20, 4, false);
        model.setNanoClock(() -> now[0]);
        model.append("\u001b[?2026h");
        now[0] += 150_000_000L;
        model.append("\u001b[?2026h");
        now[0] += 60_000_000L;
        assertFalse("re-asserting 2026 h must not reset the guard clock", model.isSynchronizedOutputActive());
    }

    @Test public void guestResetAndFullScreenSwitchDropAPendingFrame() {
        TerminalScreenModel model = new TerminalScreenModel(20, 4, false);
        model.append("\u001b[?2026h");
        assertTrue(model.isSynchronizedOutputActive());
        model.append("\u001bc");
        assertFalse(model.isSynchronizedOutputActive());

        model.append("\u001b[?2026h\u001b[?1049h");
        assertFalse("leaving the buffer ends a block the guest cannot close", model.isSynchronizedOutputActive());
        model.append("\u001b[?2026h");
        assertTrue(model.isSynchronizedOutputActive());
        model.append("\u001b[?1049l");
        assertFalse("returning to the primary buffer ends it too", model.isSynchronizedOutputActive());

        // A redundant `1049 l` while already on the primary buffer changes nothing, so
        // the legally opened block must survive it (no torn frame of our own making).
        model.append("\u001b[?2026h\u001b[?1049l");
        assertTrue(model.isSynchronizedOutputActive());
        model.append("\u001b[?2026l");
        assertFalse(model.isSynchronizedOutputActive());
    }

    @Test public void synchronizedOutputSurvivesAFragmentedEnableSequence() {
        long[] now = {0};
        TerminalScreenModel model = new TerminalScreenModel(20, 4, false);
        model.setNanoClock(() -> now[0]);
        for (char ch : "\u001b[?2026h".toCharArray()) model.append(String.valueOf(ch));
        assertTrue(model.isSynchronizedOutputActive());
        for (char ch : "\u001b[?2026l".toCharArray()) model.append(String.valueOf(ch));
        assertFalse(model.isSynchronizedOutputActive());
    }

    @Test public void decrqmAnswersTheModesModernTuisProbe() {
        TerminalScreenModel model = new TerminalScreenModel(20, 4, false);
        List<String> responses = new ArrayList<>();
        model.setResponseSink(responses::add);
        model.append("\u001b[?2026$p\u001b[?2027$p\u001b[?2004$p\u001b[?9999$p\u001b[4$p");
        assertEquals(Arrays.asList(
                "\u001b[?2026;2$y",   // synchronized output: reset
                "\u001b[?2027;1$y",   // grapheme clustering: set
                "\u001b[?2004;2$y",   // bracketed paste: reset
                "\u001b[?9999;0$y",   // unrecognised mode
                "\u001b[4;2$y"),      // insert mode (ANSI, not private)
                responses);

        responses.clear();
        model.append("\u001b[?2004h\u001b[?2027l\u001b[?2026h\u001b[?2026$p\u001b[?2027$p");
        assertTrue(model.isBracketedPaste());
        assertEquals(Arrays.asList("\u001b[?2026;1$y", "\u001b[?2027;2$y"), responses);
    }

    @Test public void echoedDecrqmRepliesAreNotTreatedAsQueries() {
        TerminalScreenModel model = new TerminalScreenModel(20, 4, false);
        List<String> responses = new ArrayList<>();
        model.setResponseSink(responses::add);
        model.append("\u001b[?2026$p");
        assertEquals(1, responses.size());
        model.append(responses.get(0));
        assertEquals("a DECRQM reply must never become another reply", 1, responses.size());
    }

    @Test public void decrqmQuerySurvivesATruncatedChunkBoundary() {
        TerminalScreenModel model = new TerminalScreenModel(20, 4, false);
        List<String> responses = new ArrayList<>();
        model.setResponseSink(responses::add);
        model.append("\u001b[?202");
        model.append("6$p");
        assertEquals(Arrays.asList("\u001b[?2026;2$y"), responses);
    }

    @Test public void decscusrTracksShapeAndBlinkUntilReset() {
        TerminalScreenModel model = new TerminalScreenModel(20, 4, false);
        assertEquals(TerminalScreenModel.CursorShape.DEFAULT, model.cursorShape());
        assertTrue(model.cursorStyleBlink());

        model.append("\u001b[2 q");
        assertEquals(TerminalScreenModel.CursorShape.BLOCK, model.cursorShape());
        assertFalse(model.cursorStyleBlink());

        model.append("\u001b[5 q");
        assertEquals(TerminalScreenModel.CursorShape.BAR, model.cursorShape());
        assertTrue(model.cursorStyleBlink());

        model.append("\u001b[3 q");
        assertEquals(TerminalScreenModel.CursorShape.UNDERLINE, model.cursorShape());
        assertTrue(model.cursorStyleBlink());

        model.append("\u001b[99 q");
        assertEquals("unknown DECSCUSR parameters are ignored", TerminalScreenModel.CursorShape.UNDERLINE, model.cursorShape());

        model.append("\u001b[0 q");
        assertEquals(TerminalScreenModel.CursorShape.DEFAULT, model.cursorShape());

        model.append("\u001b[2 q\u001bc");
        assertEquals(TerminalScreenModel.CursorShape.DEFAULT, model.cursorShape());
        assertTrue(model.cursorStyleBlink());
    }

    @Test public void bellFiresOnlyForAStandaloneBellByte() {
        TerminalScreenModel model = new TerminalScreenModel(20, 4);
        int[] bells = {0};
        model.setBellListener(() -> bells[0]++);
        model.append("\u0007");
        assertEquals(1, bells[0]);

        // OSC terminated by BEL: that 0x07 is a string terminator, not a ring.
        model.append("\u001b]0;title\u0007");
        assertEquals(1, bells[0]);
        model.append(marker("A;orchestella=1") + "❯ " + marker("B"));
        assertEquals("OSC 133 hosts also use BEL as their terminator", 1, bells[0]);

        model.append("\u001b[2;3H\u0007");
        assertEquals(2, bells[0]);

        model.append("\u001bPpayload\u0007");
        assertEquals("a DCS terminator stays silent too", 2, bells[0]);
    }

    @Test public void bellListenerIsOptionalAndReplaceable() {
        TerminalScreenModel model = new TerminalScreenModel(10, 3, false);
        model.append("\u0007");
        int[] bells = {0};
        model.setBellListener(() -> bells[0]++);
        model.append("\u0007");
        model.setBellListener(null);
        model.append("\u0007");
        assertEquals(1, bells[0]);
    }

    /**
     * OSC 3008 (shell's "current directory is a file URL" hint) arrives on every
     * prompt from Arch/Fedora systemd shells. It must cost zero snapshot builds and
     * must never swallow the text around it.
     */
    @Test public void osc3008StormBuildsNoSnapshotsAndSwallowsNothing() {
        TerminalScreenModel model = new TerminalScreenModel(40, 8);
        model.append(marker("A;orchestella=1") + "❯ " + marker("B"));
        long outer = model.snapshotBuildProbe();
        long pane = model.paneSnapshotBuildProbe();
        StringBuilder storm = new StringBuilder();
        for (int i = 0; i < 500; i++) {
            storm.append("\u001b]3008;start=file:///home/user/project").append(i).append("\u0007");
            storm.append("\u001b]3008;end=file:///home/user/project").append(i).append("\u0007");
        }
        model.append(storm.toString());
        assertEquals("OSC 3008 must not build a display snapshot", outer, model.snapshotBuildProbe());
        assertEquals("OSC 3008 must not build a pane snapshot", pane, model.paneSnapshotBuildProbe());

        model.append("visible-after-storm\r\n");
        assertTrue(model.snapshot().text().contains("visible-after-storm"));
    }

    @Test public void oversizedOsc3008DoesNotEatFollowingText() {
        TerminalScreenModel model = new TerminalScreenModel(40, 8);
        String oversized = "\u001b]3008;" + "x".repeat(13_000) + "\u0007";
        model.append(oversized + "after-overflow\r\n" + marker("3008;end=file:///tmp") + "tail");
        String text = model.snapshot().text();
        assertTrue("an overflowing OSC must not swallow the next line", text.contains("after-overflow"));
        assertTrue(text.contains("tail"));
    }

    @Test public void interleavedOsc3008AndOsc133KeepCommandSemantics() {
        TerminalScreenModel model = new TerminalScreenModel(50, 6);
        model.append(marker("A;orchestella=1") + "root@guest:~\r\n❯ " + marker("B"));
        model.append("echo cwd\r\n"
                + marker("C;cmd=" + java.util.Base64.getEncoder().encodeToString(
                        "echo cwd".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                + "\u001b]3008;start=file:///root\u0007"
                + "cwd-output\r\n"
                + "\u001b]3008;end=file:///root\u0007"
                + marker("D;0"));
        String rendered = model.displaySnapshot().text();
        assertTrue(rendered.contains("❯ echo cwd\n\ncwd-output"));
        assertFalse(rendered.contains("3008"));
    }

    @Test public void graphemeClusteringIsAdvertisedAndTrackedWithoutLosingClusters() {
        TerminalScreenModel model = new TerminalScreenModel(20, 4, false);
        assertTrue(model.isGraphemeClustering());
        model.append("\u001b[?2027l");
        assertFalse(model.isGraphemeClustering());
        // Advertising the mode is a capability statement: the grid must not regress to
        // per-code-point cells just because a guest asked what we support.
        model.append("🧑‍💻");
        assertEquals(2, model.cursorColumn());
        model.append("\u001b[?2027h");
        assertTrue(model.isGraphemeClustering());
        model.append("🇨🇳");
        assertEquals(4, model.cursorColumn());
    }
}
