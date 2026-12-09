package io.github.nyzeep.orchestella.terminal;

import io.github.nyzeep.orchestella.AnsiEscapeParser;
import io.github.nyzeep.orchestella.TerminalSpan;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Bounded VT screen state, independent of Android and of the guest's line editor.
 * Implements the cursor, erase, scrolling and DEC modes needed by shell/readline,
 * top and ordinary text-mode editors. Unrecognised control strings are discarded.
 */
public final class TerminalScreenModel {
    private static final int MAX_CONTROL_CHARS = 4096;
    private static final int MAX_HISTORY_CELLS = 100_000;
    private static final int MAX_HISTORY_ROWS = 2_000;
    /**
     * W03-02: a synchronized-output block may hold the frame at most this long. A guest
     * that emits {@code CSI ? 2026 h} and dies (or never closes) must never freeze the
     * display, so the guard releases the frame regardless of the guest.
     */
    private static final long SYNCHRONIZED_OUTPUT_TIMEOUT_NANOS = 200_000_000L;
    private static final TerminalSpan DEFAULT_STYLE = new TerminalSpan("", null, null, false, false, false, false);
    private static final Runnable NO_BELL_LISTENER = () -> {};
    private final AnsiEscapeParser styles = new AnsiEscapeParser();
    private TerminalSpan style = defaultStyle();
    private int columns;
    private int rows;
    private Screen primary;
    private Screen alternate;
    private Screen screen;
    private final Deque<Cell[]> history = new ArrayDeque<>();
    private int historyCells;
    private long evictedHistoryRows;
    private final StringBuilder control = new StringBuilder();
    private int state;
    private char pendingHighSurrogate;
    private boolean applicationCursorKeys;
    private boolean bracketedPaste;
    private boolean cursorVisible = true;
    private boolean autoWrap = true;
    private boolean originMode;
    private boolean insertMode;
    private boolean decGraphics;
    /** Grapheme cluster currently open; -1 when the grid is at a cell boundary. */
    private final TerminalGraphemeLayout.Scanner cluster = new TerminalGraphemeLayout.Scanner();
    private int clusterColumn = -1;
    private int clusterRow = -1;
    private Screen clusterScreen;
    private int clusterWidth;
    private final AtomicReference<Runnable> bellListener = new AtomicReference<>(NO_BELL_LISTENER);
    private CursorShape cursorShape = CursorShape.DEFAULT;
    private boolean cursorStyleBlink = true;
    private boolean synchronizedOutput;
    private boolean captureCompletedFrame;
    private boolean synchronizedBlockClosed;
    private DisplayFrame completedFrame;
    private long synchronizedOutputSinceNanos;
    private boolean graphemeClustering = true;
    private LongSupplier nanoClock = System::nanoTime;
    private Consumer<String> responseSink = ignored -> {};
    private final boolean shellIntegration;
    private ShellCommandTranscript commandTranscript;
    private boolean oscString;
    private boolean oscOverflow;
    private final StringBuilder osc = new StringBuilder();
    private boolean shellPromptObserved;
    private long displayEpoch;
    private long snapshotVersion;
    private long snapshotProbe;
    private long cachedDisplayVersion = -1;
    private Snapshot cachedDisplaySnapshot;
    private long cachedRawVersion = -1;
    private Snapshot cachedRawSnapshot;
    private boolean appending;

    public synchronized long displayEpoch() { return displayEpoch; }

    /**
     * Monotonic input version: advances on every text-modifying input path (append,
     * reset, clearVisibleHistory, resize), including ordinary output. Conservative
     * by construction — a call may advance the version without changing the rendered
     * grid (e.g. an ignored OSC title), but it never misses a real change, so upper
     * layers can use it to skip redraws cheaply. Unlike {@link #displayEpoch()}
     * clear-screen and full resets advance both counters.
     */
    public synchronized long snapshotVersion() { return snapshotVersion; }

    /** Maximum retained history for rows written at the current width. */
    public synchronized int historyRowCapacity() { return Math.min(MAX_HISTORY_ROWS, MAX_HISTORY_CELLS / columns); }

    /** Test probe: number of {@link #snapshot()} builds (package-private observability). */
    synchronized long snapshotBuildProbe() { return snapshotProbe; }

    /** Test probe: snapshot() builds inside the integrated display pane (-1 when shell integration is off). */
    synchronized long paneSnapshotBuildProbe() {
        return commandTranscript == null ? -1 : commandTranscript.paneSnapshotBuildProbe();
    }

    /** True after this stream's first complete integrated prompt. */
    /** Read on explicit chrome refresh, never during a render pass. */
    public record ReportedShellStatus(boolean executing, Integer exitCode) {
        static final ReportedShellStatus UNKNOWN = new ReportedShellStatus(false, null);
    }

    public synchronized ReportedShellStatus reportedShellStatus() {
        return screen != primary || commandTranscript == null || !commandTranscript.enabled()
                ? ReportedShellStatus.UNKNOWN : commandTranscript.reportedShellStatus();
    }

    public synchronized boolean hasObservedShellPrompt() { return shellPromptObserved; }

    /** Local visible-history action; no cursor reset, process input or shell history mutation. */
    public synchronized boolean clearVisibleHistory() {
        if (screen == alternate) return false;
        history.clear(); historyCells = 0; evictedHistoryRows = 0;
        if (commandTranscript != null) commandTranscript.clearVisibleHistory(true, false);
        displayEpoch++;
        snapshotVersion++;
        return true;
    }

    private static final class Cell {
        final String text;
        final TerminalSpan style;
        final int width;
        final boolean printed;
        Cell(String text, TerminalSpan style, int width) {
            this(text, style, width, true);
        }
        Cell(String text, TerminalSpan style, int width, boolean printed) {
            this.text = text;
            this.style = style;
            this.width = width;
            this.printed = printed;
        }
    }

    private static final class Screen {
        Cell[][] lines;
        int row;
        int column;
        int savedRow;
        int savedColumn;
        TerminalSpan savedStyle;
        int top;
        int bottom;
        boolean wrapPending;
        Screen(int columns, int rows) {
            lines = new Cell[rows][columns];
            bottom = rows - 1;
        }
    }

    /** Offsets within the output body for a row's trailing cells used only for display. */
    record OutputPadding(int startOffset, int endOffset) {}

    public static final class Snapshot {
        /** Half-open display-line range [startLine, endLineExclusive) carrying a semantic command head. */
        public record CommandRange(int startLine, int endLineExclusive) {}

        /**
         * Half-open head and output line ranges in {@link Snapshot#text()}.
         * An empty output has equal bounds. Use {@link Snapshot#commandOutputEndOffset}
         * for the exact copying boundary inside the final output line.
         */
        public record CommandBlockSpan(int headStartLine, int headEndExclusive,
                                       int outputStartLine, int outputEndExclusive) {}

        record CommandBlock(CommandBlockSpan span, int outputStartOffset, int outputEndOffset,
                            List<OutputPadding> outputPadding) {}

        public final List<TerminalSpan> spans;
        public final int cursorOffset;
        public final int historyRows;
        public final long evictedHistoryRows;
        private final List<CommandRange> commandLineRanges;
        private final List<CommandBlockSpan> commandBlockSpans;
        private final List<CommandBlock> commandBlocks;
        private final int currentPromptLine;
        private final int printedTextEnd;
        private final List<OutputPadding> outputPadding;
        private final int logicalCursorOffset;
        Snapshot(List<TerminalSpan> spans, int cursorOffset, int historyRows, long evictedHistoryRows) {
            this(spans, cursorOffset, historyRows, evictedHistoryRows, List.of());
        }
        Snapshot(List<TerminalSpan> spans, int cursorOffset, int historyRows, long evictedHistoryRows,
                List<CommandRange> commandLineRanges) {
            this(spans, cursorOffset, historyRows, evictedHistoryRows, commandLineRanges, List.of(), -1);
        }
        Snapshot(List<TerminalSpan> spans, int cursorOffset, int historyRows, long evictedHistoryRows,
                List<CommandRange> commandLineRanges, List<CommandBlock> commandBlocks, int currentPromptLine) {
            this(spans, cursorOffset, historyRows, evictedHistoryRows, commandLineRanges, commandBlocks,
                    currentPromptLine, 0, List.of(), cursorOffset);
        }
        private Snapshot(List<TerminalSpan> spans, int cursorOffset, int historyRows, long evictedHistoryRows,
                List<CommandRange> commandLineRanges, List<CommandBlock> commandBlocks, int currentPromptLine,
                int printedTextEnd, List<OutputPadding> outputPadding, int logicalCursorOffset) {
            this.spans = List.copyOf(spans);
            this.cursorOffset = cursorOffset;
            this.historyRows = historyRows;
            this.evictedHistoryRows = evictedHistoryRows;
            this.commandLineRanges = List.copyOf(commandLineRanges);
            this.commandBlocks = List.copyOf(commandBlocks);
            if (commandBlocks.isEmpty()) {
                this.commandBlockSpans = List.of();
            } else {
                List<CommandBlockSpan> blockSpans = new ArrayList<>(commandBlocks.size());
                for (CommandBlock block : commandBlocks) blockSpans.add(block.span());
                this.commandBlockSpans = List.copyOf(blockSpans);
            }
            this.currentPromptLine = currentPromptLine;
            this.printedTextEnd = printedTextEnd;
            this.outputPadding = List.copyOf(outputPadding);
            this.logicalCursorOffset = logicalCursorOffset;
        }
        /**
         * Read-only display-line ranges of command heads (prompt plus
         * submitted command), for renderers that draw left-side emphasis without
         * touching the text buffer. Indexes address {@link #text()} split by '\n'.
         */
        public List<CommandRange> commandLineRanges() { return commandLineRanges; }

        /** Submitted command blocks in display order, including one still producing output. */
        public List<CommandBlockSpan> commandBlockSpans() { return commandBlockSpans; }

        /**
         * Exclusive UTF-16 offset of the output in {@link #text()}, or {@code -1} for an
         * empty or unknown block. Use {@link #commandOutputText} when copying output, so
         * synthetic row-end padding inside the body is also excluded.
         */
        public int commandOutputEndOffset(CommandBlockSpan span) {
            CommandBlock block = findCommandBlock(span);
            return block == null ? -1 : block.outputEndOffset();
        }

        /** Copyable displayed body, with printed spaces and internal line breaks preserved. */
        public String commandOutputText(CommandBlockSpan span) {
            CommandBlock block = findCommandBlock(span);
            if (block == null || block.outputEndOffset() < 0) return "";
            String display = text();
            int start = block.outputStartOffset();
            int end = block.outputEndOffset();
            if (block.outputPadding().isEmpty()) return display.substring(start, end);
            StringBuilder body = new StringBuilder(end - start);
            int offset = start;
            for (OutputPadding padding : block.outputPadding()) {
                body.append(display, offset, start + padding.startOffset());
                offset = start + padding.endOffset();
            }
            return body.append(display, offset, end).toString();
        }

        private CommandBlock findCommandBlock(CommandBlockSpan span) {
            for (CommandBlock block : commandBlocks) {
                if (block.span().equals(span)) return block;
            }
            return null;
        }

        /** Returns the block whose head or output covers this line, or {@code null}. */
        public CommandBlockSpan commandBlockAtLine(int line) {
            for (CommandBlockSpan block : commandBlockSpans) {
                if (line < block.headStartLine()) break;
                if (line < block.headEndExclusive()
                        || (line >= block.outputStartLine() && line < block.outputEndExclusive())) {
                    return block;
                }
            }
            return null;
        }

        /** Nearest prompt strictly above {@code line}, or {@code -1} if there is none. */
        public int previousPromptLine(int line) {
            if (currentPromptLine >= 0 && currentPromptLine < line) return currentPromptLine;
            for (int i = commandBlockSpans.size() - 1; i >= 0; i--) {
                int headStart = commandBlockSpans.get(i).headStartLine();
                if (headStart < line) return headStart;
            }
            return -1;
        }

        /** Nearest prompt strictly below {@code line}, or {@code -1} if there is none. */
        public int nextPromptLine(int line) {
            for (CommandBlockSpan block : commandBlockSpans) {
                if (block.headStartLine() > line) return block.headStartLine();
            }
            return currentPromptLine >= 0 && currentPromptLine > line ? currentPromptLine : -1;
        }

        int printedTextEnd() { return printedTextEnd; }
        List<OutputPadding> outputPadding() { return outputPadding; }

        /** Text boundary at the VT cursor column, used when capturing guest prompt markers. */
        int logicalCursorOffset() { return logicalCursorOffset; }

        public String text() {
            StringBuilder value = new StringBuilder();
            for (TerminalSpan span : spans) value.append(span.getText());
            return value.toString();
        }
    }

    public record DisplayFrame(Snapshot snapshot, long epoch, CursorShape cursorShape,
                               boolean cursorVisible, boolean alternateScreen, boolean cursorStyleBlink,
                               long snapshotVersion) {
        public DisplayFrame(Snapshot snapshot, long epoch, CursorShape cursorShape,
                            boolean cursorVisible, boolean alternateScreen, boolean cursorStyleBlink) {
            this(snapshot, epoch, cursorShape, cursorVisible, alternateScreen, cursorStyleBlink, -1);
        }

        public DisplayFrame(Snapshot snapshot, long epoch, CursorShape cursorShape,
                            boolean cursorVisible, boolean alternateScreen) {
            this(snapshot, epoch, cursorShape, cursorVisible, alternateScreen, true);
        }
    }

    public record Presentation(DisplayFrame frame, long retryAfterMillis) {}

    public TerminalScreenModel(int columns, int rows) {
        this(columns, rows, true);
    }

    TerminalScreenModel(int columns, int rows, boolean shellIntegration) {
        this.shellIntegration = shellIntegration;
        this.columns = clamp(columns, 2, 512);
        this.rows = clamp(rows, 2, 256);
        reset();
    }

    public synchronized void setResponseSink(Consumer<String> sink) { responseSink = sink == null ? ignored -> {} : sink; }
    public synchronized int columns() { return columns; }
    public synchronized int rows() { return rows; }
    public synchronized int cursorRow() { return screen.row; }
    public synchronized int cursorColumn() { return screen.column; }
    public synchronized boolean isAlternateScreen() { return screen == alternate; }
    public synchronized boolean isApplicationCursorKeys() { return applicationCursorKeys; }
    public synchronized boolean isBracketedPaste() { return bracketedPaste; }
    public synchronized boolean isCursorVisible() { return cursorVisible; }
    public AnsiEscapeParser getStyleParser() { return styles; }

    /** W03-02: {@code DECSCUSR} cursor shapes ({@code CSI Ps SP q}); {@code ESC c} restores DEFAULT. */
    public enum CursorShape { DEFAULT, BLOCK, UNDERLINE, BAR }

    /** Immutable cursor shape requested by the guest; renderers may draw their own default. */
    public synchronized CursorShape cursorShape() { return cursorShape; }

    /** Whether the requested cursor shape blinks (DECSCUSR odd parameters and the default). */
    public synchronized boolean cursorStyleBlink() { return cursorStyleBlink; }

    /**
     * W03-02: independent {@code BEL (0x07)} hook. Only a bell in the ordinary byte
     * stream fires it — the {@code BEL} that terminates an OSC/DCS string is consumed
     * as a string terminator and must not ring. Callbacks run on the appending
     * thread. Registration is independent of parsing, so a replaced callback
     * already in flight may still finish.
     */
    public void setBellListener(Runnable listener) {
        bellListener.set(listener == null ? NO_BELL_LISTENER : listener);
    }

    /** Removes a view's registration without clearing a newer view's listener on the same screen. */
    void clearBellListener(Runnable expected) {
        bellListener.compareAndSet(expected, NO_BELL_LISTENER);
    }

    boolean hasBellListener(Runnable expected) {
        return bellListener.get() == expected;
    }

    /**
     * W03-02: {@code DECSET 2026} frame atomicity. While active the view must defer
     * presenting intermediate frames; the block self-releases after
     * {@value #SYNCHRONIZED_OUTPUT_TIMEOUT_MS} ms so a broken guest cannot freeze the
     * display. Reading this getter also applies the timeout.
     */
    public synchronized boolean isSynchronizedOutputActive() {
        return synchronizedOutputRemainingMillis() > 0;
    }

    /** Milliseconds left in the current synchronized-output block; 0 when inactive. */
    public synchronized long synchronizedOutputRemainingMillis() {
        if (!synchronizedOutput) return 0;
        long elapsed = nanoClock.getAsLong() - synchronizedOutputSinceNanos;
        long remaining = SYNCHRONIZED_OUTPUT_TIMEOUT_NANOS - elapsed;
        if (remaining <= 0) {
            finishSynchronizedOutput();
            return 0;
        }
        // Round up so a whole-millisecond callback cannot fire before the deadline.
        return 1L + (remaining - 1L) / 1_000_000L;
    }

    /** Monotonic timestamp of the {@code CSI ? 2026 h} that opened the current block (0 when none). */
    public synchronized long synchronizedOutputSinceNanos() {
        return synchronizedOutput ? synchronizedOutputSinceNanos : 0;
    }

    /** {@code DECSET 2027} awareness: modern TUIs query this before emitting grapheme clusters. */
    public synchronized boolean isGraphemeClustering() { return graphemeClustering; }

    /** Test seam: inject a deterministic monotonic clock for the synchronized-output guard. */
    synchronized void setNanoClock(LongSupplier clock) { nanoClock = clock == null ? System::nanoTime : clock; }

    private static final long SYNCHRONIZED_OUTPUT_TIMEOUT_MS = SYNCHRONIZED_OUTPUT_TIMEOUT_NANOS / 1_000_000L;

    public synchronized void reset() {
        displayEpoch++;
        snapshotVersion++;
        primary = new Screen(columns, rows);
        alternate = new Screen(columns, rows);
        screen = primary;
        history.clear();
        historyCells = 0;
        evictedHistoryRows = 0;
        styles.reset();
        style = defaultStyle();
        state = 0;
        control.setLength(0);
        pendingHighSurrogate = 0;
        applicationCursorKeys = bracketedPaste = originMode = insertMode = decGraphics = false;
        cursorVisible = autoWrap = true;
        osc.setLength(0); oscString = oscOverflow = false;
        cluster.reset(); clusterColumn = -1; clusterWidth = 0;
        synchronizedOutput = false;
        synchronizedBlockClosed = false;
        completedFrame = null;
        graphemeClustering = true;
        cursorShape = CursorShape.DEFAULT; cursorStyleBlink = true;
        commandTranscript = shellIntegration ? new ShellCommandTranscript(columns, rows) : null;
        cachedDisplayVersion = -1;
        cachedDisplaySnapshot = null;
        cachedRawVersion = -1;
        cachedRawSnapshot = null;
    }

    public synchronized void append(String text) {
        if (text == null) return;
        if (!text.isEmpty()) snapshotVersion++;
        boolean wasAppending = appending;
        appending = true;
        try {
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (pendingHighSurrogate != 0) {
                    char high = pendingHighSurrogate;
                    pendingHighSurrogate = 0;
                    if (Character.isLowSurrogate(ch)) {
                        accept(Character.toCodePoint(high, ch));
                        continue;
                    }
                    accept(0xfffd);
                }
                if (Character.isHighSurrogate(ch)) pendingHighSurrogate = ch;
                else accept(Character.isLowSurrogate(ch) ? 0xfffd : ch);
            }
            if (commandTranscript != null) commandTranscript.flush();
        } finally {
            appending = wasAppending;
        }
    }

    private void accept(int codePoint) {
        // Keep only a bounded OSC payload. Unknown OSC/DCS/APC/PM has no side effects.
        if (state == 3 || state == 4) {
            closeCluster();
            if (codePoint == 7 || (state == 4 && codePoint == '\\')) {
                if (commandTranscript != null) {
                    // The display pane also saw ESC ] / ESC P; close that ignored control
                    // string so a title/clipboard OSC cannot swallow later plain output.
                    if (codePoint == 7) commandTranscript.accept(7);
                    else { commandTranscript.accept(27); commandTranscript.accept('\\'); }
                }
                if (oscString && !oscOverflow && commandTranscript != null && screen == primary) {
                    String oscValue = osc.toString();
                    if ("133;B;orchestella=prompt".equals(oscValue)) {
                        shellPromptObserved = true;
                    } else {
                        // Deferred: the transcript decides whether it needs the archived
                        // snapshot at all, so ignored OSC 0/7/52 sequences never rebuild one.
                        shellPromptObserved |= commandTranscript.marker(oscValue, this::snapshot);
                    }
                }
                state = 0; osc.setLength(0); oscString = oscOverflow = false;
            } else if (codePoint == 27) state = 4;
            else {
                state = 3;
                if (oscString && !oscOverflow) {
                    if (osc.length() < 12_000) osc.appendCodePoint(codePoint);
                    else { oscOverflow = true; osc.setLength(0); }
                }
            }
            return;
        }
        // The projection's own primary/alternate buffers consume the same VT stream;
        // it restores primary content after full-screen exit without archiving editor pixels.
        if (commandTranscript != null) commandTranscript.accept(codePoint);
        if (codePoint == 24 || codePoint == 26) { state = 0; control.setLength(0); closeCluster(); return; }
        if (codePoint == 27) { state = 1; control.setLength(0); closeCluster(); return; }
        if (state == 1) {
            state = 0;
            switch (codePoint) {
                case '[': state = 2; break;
                case ']': state = 3; oscString = true; oscOverflow = false; osc.setLength(0); break;
                case 'P': case '^': case '_': state = 3; oscString = false; break;
                case '(': case ')': state = 5; break;
                case '7': saveCursor(); break;
                case '8': restoreCursor(); break;
                case 'D': index(); break;
                case 'E': screen.column = 0; index(); break;
                case 'M': reverseIndex(); break;
                case 'c':
                    ShellCommandTranscript retainedCommands = commandTranscript;
                    reset();
                    // A user-requested terminal reset starts a new visible display epoch.
                    if (retainedCommands != null) retainedCommands.clearVisibleHistory(false, true);
                    commandTranscript = retainedCommands;
                    break;
                default: break;
            }
            return;
        }
        if (state == 5) { decGraphics = codePoint == '0'; state = 0; return; }
        if (state == 2) {
            if (codePoint >= 0x40 && codePoint <= 0x7e) {
                String params = control.toString();
                state = 0;
                control.setLength(0);
                csi((char) codePoint, params);
            } else if (codePoint >= 0x20 && codePoint <= 0x3f && control.length() < MAX_CONTROL_CHARS) {
                control.append((char) codePoint);
            } else if (codePoint < 0x20) {
                controlCharacter(codePoint);
            } else { state = 0; control.setLength(0); }
            return;
        }
        if (codePoint < 0x20 || codePoint == 0x7f) { closeCluster(); controlCharacter(codePoint); }
        else put(codePoint);
    }

    private void closeCluster() {
        cluster.reset();
        clusterColumn = -1;
        clusterRow = -1;
        clusterScreen = null;
        clusterWidth = 0;
    }

    private void controlCharacter(int codePoint) {
        switch (codePoint) {
            case '\r': screen.column = 0; screen.wrapPending = false; break;
            case '\n': case 11: case 12: index(); break;
            case '\b': screen.column = Math.max(0, screen.column - 1); screen.wrapPending = false; break;
            case '\t': screen.column = Math.min(columns - 1, (screen.column / 8 + 1) * 8); screen.wrapPending = false; break;
            case 7: bellListener.get().run(); break;
            case 14: decGraphics = true; break;
            case 15: decGraphics = false; break;
            default: break;
        }
    }

    private void put(int codePoint) {
        if (decGraphics && codePoint >= 'j' && codePoint <= 'x') {
            String graphics = "┘┐┌└┼⎺⎻─⎼⎽├┤┴┬│";
            codePoint = graphics.charAt(codePoint - 'j');
        }
        // W03-02: a code point that continues the open grapheme cluster appends to its
        // base cell. Without this a ZWJ sequence, a flag pair, a skin-tone modifier or a
        // VS16 selector started a new cell and pushed the rest of the line right.
        if (clusterColumn >= 0 && clusterAnchorValid() && cluster.joins(codePoint)) {
            joinCluster(codePoint);
            return;
        }
        closeCluster();
        int width = cluster.append(codePoint);
        if (width == 0) {
            appendOrphanExtender(codePoint);
            return;
        }
        if ((screen.wrapPending || (width == 2 && screen.column == columns - 1)) && autoWrap) {
            screen.column = 0;
            indexKeepingCluster();
        }
        screen.wrapPending = false;
        if (width == 2 && screen.column == columns - 1) width = 1;
        int startColumn = screen.column;
        Cell[] line = screen.lines[screen.row];
        if (insertMode) shiftCharacters(width, true);
        clearWideCell(line, startColumn);
        if (width == 2) clearWideCell(line, startColumn + 1);
        line[startColumn] = new Cell(new String(Character.toChars(codePoint)), style, width);
        if (width == 2) line[startColumn + 1] = new Cell("", style, 0);
        if (startColumn + width >= columns) {
            screen.column = columns - 1;
            screen.wrapPending = autoWrap;
        } else screen.column = startColumn + width;
        clusterColumn = startColumn;
        clusterRow = screen.row;
        clusterScreen = screen;
        clusterWidth = width;
    }

    /** The tracked cluster base is still the cell that ends at the cursor, on this row and buffer. */
    private boolean clusterAnchorValid() {
        if (clusterColumn < 0 || clusterColumn >= columns) return false;
        if (clusterScreen != screen || clusterRow != screen.row) return false;
        if (screen.lines[screen.row][clusterColumn] == null) return false;
        int expected = screen.column + (screen.wrapPending ? 1 : 0);
        return clusterColumn + clusterWidth == expected;
    }

    /**
     * Appends {@code codePoint} to the open cluster's base cell, promoting a one-column
     * base to two columns in place (and displacing whatever the continuation column held)
     * or narrowing it back when {@code VS15} asks for text presentation.
     */
    private void joinCluster(int codePoint) {
        Cell[] line = screen.lines[screen.row];
        int column = clusterColumn;
        Cell base = line[column];
        int resolved = cluster.append(codePoint);
        String text = base.text + new String(Character.toChars(codePoint));
        boolean wide = resolved == 2 && column + 1 < columns;
        if (wide) {
            // Widening is a write of a two-column cell at the base position: whatever the
            // continuation column held (including another wide cell's tail) is displaced,
            // exactly as writing a wide glyph there would. No shift — the line's columns
            // keep their addresses so the rest of the row cannot be "eaten" silently.
            Cell neighbor = line[column + 1];
            if (neighbor != null && neighbor.width == 2 && column + 2 < columns) line[column + 2] = null;
            line[column] = new Cell(text, base.style, 2);
            line[column + 1] = new Cell("", base.style, 0);
        } else {
            if (base.width == 2 && column + 1 < columns) line[column + 1] = blank();
            line[column] = new Cell(text, base.style, 1);
        }
        clusterWidth = wide ? 2 : 1;
        int next = column + clusterWidth;
        if (next >= columns) {
            screen.column = columns - 1;
            screen.wrapPending = autoWrap;
        } else {
            screen.column = next;
            screen.wrapPending = false;
        }
    }

    /** A mark/selector/joiner with no open cluster attaches to the cell on its left, as before. */
    private void appendOrphanExtender(int codePoint) {
        Cell[] line = screen.lines[screen.row];
        int column = screen.wrapPending ? screen.column : screen.column - 1;
        while (column > 0 && line[column] != null && line[column].width == 0) column--;
        if (column < 0 || line[column] == null) return;
        Cell base = line[column];
        String text = base.text + new String(Character.toChars(codePoint));
        line[column] = new Cell(text, base.style, base.width);
        // Re-open the cluster so a following ZWJ/modifier still lands in this cell.
        cluster.reset();
        for (int index = 0; index < text.length(); ) {
            int cp = text.codePointAt(index);
            cluster.append(cp);
            index += Character.charCount(cp);
        }
        clusterColumn = column;
        clusterRow = screen.row;
        clusterScreen = screen;
        clusterWidth = base.width;
    }

    private void clearWideCell(Cell[] line, int column) {
        Cell old = line[column];
        if (old != null && old.width == 0 && column > 0) line[column - 1] = null;
        if (old != null && old.width == 2 && column + 1 < columns) line[column + 1] = null;
        line[column] = null;
    }

    private void index() {
        // Any row movement invalidates an open cluster: a mark arriving after a scroll
        // must not land on the cell that now occupies the old coordinates.
        closeCluster();
        indexKeepingCluster();
    }

    /** Row advance without touching the open-cluster state (the writer owns it). */
    private void indexKeepingCluster() {
        screen.wrapPending = false;
        if (screen.row == screen.bottom) scroll(1, true);
        else screen.row = Math.min(rows - 1, screen.row + 1);
    }

    private void reverseIndex() {
        closeCluster();
        screen.wrapPending = false;
        if (screen.row == screen.top) scroll(1, false);
        else screen.row = Math.max(0, screen.row - 1);
    }

    private void scroll(int count, boolean up) {
        count = Math.min(count, screen.bottom - screen.top + 1);
        for (int n = 0; n < count; n++) {
            if (up) {
                Cell[] removed = screen.lines[screen.top];
                if (screen == primary && screen.top == 0 && screen.bottom == rows - 1) addHistory(removed);
                System.arraycopy(screen.lines, screen.top + 1, screen.lines, screen.top, screen.bottom - screen.top);
                screen.lines[screen.bottom] = blankLine();
            } else {
                System.arraycopy(screen.lines, screen.top, screen.lines, screen.top + 1, screen.bottom - screen.top);
                screen.lines[screen.top] = blankLine();
            }
        }
    }

    private void addHistory(Cell[] line) {
        history.addLast(line);
        historyCells += line.length;
        while (historyCells > MAX_HISTORY_CELLS || history.size() > MAX_HISTORY_ROWS) {
            historyCells -= history.removeFirst().length;
            evictedHistoryRows++;
        }
    }

    private void csi(char command, String raw) {
        // W03-02: split parameters from intermediate bytes so `CSI Ps SP q` (DECSCUSR)
        // and `CSI ? Ps $ p` (DECRQM) keep their distinct grammar. Intermediates are
        // always a suffix, and SGR (the highest-volume CSI in any TUI) has none, so the
        // common path allocates nothing and the scan is four comparisons.
        int paramsEnd = raw.length();
        while (paramsEnd > 0 && raw.charAt(paramsEnd - 1) >= 0x20 && raw.charAt(paramsEnd - 1) <= 0x2f) paramsEnd--;
        String intermediates = paramsEnd == raw.length() ? "" : raw.substring(paramsEnd);
        String params = paramsEnd == raw.length() ? raw : raw.substring(0, paramsEnd);
        boolean privateMode = params.startsWith("?");
        String clean = privateMode || params.startsWith(">") ? params.substring(1) : params;
        String[] values = clean.split(";", -1);
        int n = parameter(values, 0, 1);
        if (command == 'm' && !privateMode && !params.startsWith(">")) {
            List<TerminalSpan> parsed = styles.parse("\u001b[" + params + "m ");
            if (!parsed.isEmpty()) style = parsed.get(parsed.size() - 1);
            return;
        }
        if (command == 'q' && intermediates.equals(" ")) { cursorStyle(parse(values[0], 0)); return; }
        if (command == 'p' && intermediates.equals("$")) { reportMode(values, privateMode); return; }
        if (!intermediates.isEmpty()) {
            // Any other intermediate byte is an unsupported form (`CSI 6 SP n`, `CSI $ r`,
            // …). Ignore it instead of answering with the plain-parameter interpretation:
            // writing bytes to guest input for an unknown query corrupts the shell line.
            screen.wrapPending = false;
            closeCluster();
            return;
        }
        if (command == 'h' || command == 'l') {
            for (String value : values) mode(parse(value, 0), privateMode, command == 'h');
            return;
        }
        int top = originMode ? screen.top : 0;
        int bottom = originMode ? screen.bottom : rows - 1;
        switch (command) {
            case 'A': screen.row = Math.max(top, screen.row - n); break;
            case 'B': case 'e': screen.row = Math.min(bottom, screen.row + n); break;
            case 'C': case 'a': screen.column = Math.min(columns - 1, screen.column + n); break;
            case 'D': screen.column = Math.max(0, screen.column - n); break;
            case 'E': screen.row = Math.min(bottom, screen.row + n); screen.column = 0; break;
            case 'F': screen.row = Math.max(top, screen.row - n); screen.column = 0; break;
            case 'G': case '`': screen.column = clamp(n - 1, 0, columns - 1); break;
            case 'd': screen.row = clamp(top + n - 1, top, bottom); break;
            case 'H': case 'f':
                screen.row = clamp(top + n - 1, top, bottom);
                screen.column = clamp(parameter(values, 1, 1) - 1, 0, columns - 1);
                break;
            case 'J': eraseDisplay(parse(values[0], 0)); break;
            case 'K': eraseLine(parse(values[0], 0)); break;
            case 'X': erase(screen.lines[screen.row], screen.column, Math.min(columns, screen.column + n)); break;
            case '@': shiftCharacters(n, true); break;
            case 'P': shiftCharacters(n, false); break;
            case 'L': case 'M':
                if (screen.row >= screen.top && screen.row <= screen.bottom) {
                    int savedTop = screen.top;
                    screen.top = screen.row;
                    scroll(n, command == 'M');
                    screen.top = savedTop;
                }
                break;
            case 'S': scroll(n, true); break;
            case 'T': scroll(n, false); break;
            case 'r':
                int first = clamp(n - 1, 0, rows - 1);
                int last = clamp(parameter(values, 1, rows) - 1, 0, rows - 1);
                if (!privateMode && first < last) {
                    screen.top = first; screen.bottom = last;
                    screen.row = originMode ? first : 0; screen.column = 0;
                }
                break;
            case 's': saveCursor(); break;
            case 'u': restoreCursor(); break;
            case 'n':
                if (params.equals("5")) responseSink.accept("\u001b[0n");
                if (params.equals("6")) responseSink.accept("\u001b[" + (screen.row + 1) + ";" + (screen.column + 1) + "R");
                break;
            case 'c':
                // Serial terminals can echo replies; capability reports are not queries.
                if (params.isEmpty() || params.equals("0")) responseSink.accept("\u001b[?1;2c");
                break;
            default: break;
        }
        screen.wrapPending = false;
        closeCluster();
    }

    /** {@code DECSCUSR}: Ps 0 default, 1/2 block, 3/4 underline, 5/6 bar; odd shapes blink. */
    private void cursorStyle(int value) {
        switch (value) {
            case 0: cursorShape = CursorShape.DEFAULT; cursorStyleBlink = true; break;
            case 1: cursorShape = CursorShape.BLOCK; cursorStyleBlink = true; break;
            case 2: cursorShape = CursorShape.BLOCK; cursorStyleBlink = false; break;
            case 3: cursorShape = CursorShape.UNDERLINE; cursorStyleBlink = true; break;
            case 4: cursorShape = CursorShape.UNDERLINE; cursorStyleBlink = false; break;
            case 5: cursorShape = CursorShape.BAR; cursorStyleBlink = true; break;
            case 6: cursorShape = CursorShape.BAR; cursorStyleBlink = false; break;
            default: break;
        }
    }

    /**
     * {@code DECRQM}: reply {@code CSI ? Ps ; Pm $ y} with 1=set, 2=reset, 0=not
     * recognised, so vim/tmux/neovim can detect synchronized output (2026), grapheme
     * clustering (2027) and bracketed paste (2004) instead of guessing.
     */
    private void reportMode(String[] values, boolean privateMode) {
        if (values.length == 0 || values[0].isEmpty()) return;
        int queried = parse(values[0], 0);
        String prefix = privateMode ? "\u001b[?" : "\u001b[";
        responseSink.accept(prefix + queried + ";" + modeState(queried, privateMode) + "$y");
    }

    private int modeState(int mode, boolean privateMode) {
        if (!privateMode) {
            if (mode == 4) return insertMode ? 1 : 2;
            return 0;
        }
        switch (mode) {
            case 1: return applicationCursorKeys ? 1 : 2;
            case 6: return originMode ? 1 : 2;
            case 7: return autoWrap ? 1 : 2;
            case 25: return cursorVisible ? 1 : 2;
            case 47: case 1047: case 1049: return screen == alternate ? 1 : 2;
            case 1048: return 2;
            case 2004: return bracketedPaste ? 1 : 2;
            case 2026: return isSynchronizedOutputActive() ? 1 : 2;
            case 2027: return graphemeClustering ? 1 : 2;
            default: return 0;
        }
    }

    private void mode(int mode, boolean privateMode, boolean enabled) {
        if (!privateMode) { if (mode == 4) insertMode = enabled; return; }
        switch (mode) {
            case 1: applicationCursorKeys = enabled; break;
            case 6: originMode = enabled; screen.row = enabled ? screen.top : 0; screen.column = 0; break;
            case 7: autoWrap = enabled; break;
            case 25: cursorVisible = enabled; break;
            case 47: case 1047: case 1049:
                if (enabled && screen != alternate) {
                    if (mode == 1049) saveCursor();
                    if (mode != 47) alternate = new Screen(columns, rows);
                    screen = alternate;
                    finishSynchronizedOutputForScreenSwitch();
                    closeCluster();
                } else if (!enabled && screen != primary) {
                    screen = primary;
                    if (mode == 1049) restoreCursor();
                    finishSynchronizedOutputForScreenSwitch();
                    closeCluster();
                }
                break;
            case 1048: if (enabled) saveCursor(); else restoreCursor(); break;
            case 2004: bracketedPaste = enabled; break;
            case 2026:
                // Deliberately not refreshing an already-open block: a guest that keeps
                // re-asserting 2026 h must not extend the anti-deadlock window forever.
                if (enabled) {
                    if (!synchronizedOutput) beginSynchronizedOutput();
                } else {
                    finishSynchronizedOutput();
                }
                break;
            case 2027: graphemeClustering = enabled; break;
            default: break;
        }
    }

    private void beginSynchronizedOutput() {
        synchronizedOutput = true;
        synchronizedOutputSinceNanos = nanoClock.getAsLong();
        if (synchronizedBlockClosed && captureCompletedFrame && completedFrame == null) {
            // The pump can close and reopen blocks between UI ticks. Keep one complete
            // frame available for that tick without building a snapshot for every block.
            completedFrame = displayFrame(buildDisplaySnapshot());
            // The remainder of this same PTY chunk may write text behind the saved frame.
            snapshotVersion++;
        }
        synchronizedBlockClosed = false;
    }

    private void finishSynchronizedOutput() {
        synchronizedBlockClosed |= synchronizedOutput;
        synchronizedOutput = false;
    }

    private void finishSynchronizedOutputForScreenSwitch() {
        finishSynchronizedOutput();
        synchronizedBlockClosed |= completedFrame != null;
        completedFrame = null;
    }

    private void saveCursor() {
        screen.savedRow = screen.row; screen.savedColumn = screen.column; screen.savedStyle = style;
    }

    private void restoreCursor() {
        closeCluster();
        screen.row = clamp(screen.savedRow, 0, rows - 1);
        screen.column = clamp(screen.savedColumn, 0, columns - 1);
        screen.wrapPending = false;
        if (screen.savedStyle != null) {
            style = screen.savedStyle;
            StringBuilder sgr = new StringBuilder("0");
            if (style.isBold()) sgr.append(";1");
            if (style.isItalic()) sgr.append(";3");
            if (style.isUnderline()) sgr.append(";4");
            if (style.isInverse()) sgr.append(";7");
            appendColor(sgr, 38, style.getForegroundColor());
            appendColor(sgr, 48, style.getBackgroundColor());
            styles.parse("\u001b[" + sgr + "m");
        }
    }

    private static void appendColor(StringBuilder sgr, int kind, Integer color) {
        if (color != null) sgr.append(';').append(kind).append(";2;")
                .append((color >> 16) & 255).append(';').append((color >> 8) & 255).append(';').append(color & 255);
    }

    private void eraseLine(int mode) {
        if (mode == 0) erase(screen.lines[screen.row], screen.column, columns);
        else if (mode == 1) erase(screen.lines[screen.row], 0, screen.column + 1);
        else if (mode == 2) erase(screen.lines[screen.row], 0, columns);
    }

    private void eraseDisplay(int mode) {
        if (mode == 3) {
            evictedHistoryRows += history.size();
            history.clear(); historyCells = 0;
            if (screen == primary && commandTranscript != null && commandTranscript.enabled()) {
                // 3J 只清回看，编辑中的输入必须留下来。
                commandTranscript.clearVisibleHistory(true, false);
                displayEpoch++;
            }
            return;
        }
        if (mode == 2) {
            // Readline Ctrl+L clears from HOME while editing. Output/TUI redraws
            // alone do not erase committed blocks; clear's explicit 3J does.
            if (screen == primary && screen.row == 0 && screen.column == 0
                    && commandTranscript != null && commandTranscript.enabled() && commandTranscript.isEditingPrompt()) {
                // Readline 的 Ctrl+L 就是 HOME + 2J。此前这里丢弃编辑态，
                // 随后的 133;C 落到 BETWEEN 被丢弃，PS2 的 "> " 变成裸文本残留。
                commandTranscript.clearVisibleHistory(true, true);
                displayEpoch++;
            }
            for (int row = 0; row < rows; row++) screen.lines[row] = blankLine();
        } else if (mode == 0) {
            // vt220/ncurses clear emits HOME + ED with an omitted (zero) parameter.
            // At the absolute top-left ED0 erases the entire visible screen, in
            // both input and command-output phases. Partial ED0 and alternate
            // redraws keep their existing grid and semantic-history behavior.
            if (screen == primary && screen.row == 0 && screen.column == 0
                    && commandTranscript != null && commandTranscript.enabled()) {
                commandTranscript.clearVisibleHistory(true, true);
                displayEpoch++;
            }
            eraseLine(0);
            for (int row = screen.row + 1; row < rows; row++) screen.lines[row] = blankLine();
        } else if (mode == 1) {
            eraseLine(1);
            for (int row = 0; row < screen.row; row++) screen.lines[row] = blankLine();
        }
    }

    private Cell blank() { return new Cell(" ", style, 1, false); }
    private Cell[] blankLine() { Cell[] result = new Cell[columns]; Arrays.fill(result, blank()); return result; }
    private void erase(Cell[] line, int from, int to) {
        if (from >= to) return;
        clearWideCell(line, from);
        clearWideCell(line, to - 1);
        Arrays.fill(line, from, to, blank());
    }

    private void shiftCharacters(int count, boolean insert) {
        Cell[] line = screen.lines[screen.row];
        count = Math.min(count, columns - screen.column);
        if (insert) {
            System.arraycopy(line, screen.column, line, screen.column + count, columns - screen.column - count);
            Arrays.fill(line, screen.column, screen.column + count, blank());
        } else {
            System.arraycopy(line, screen.column + count, line, screen.column, columns - screen.column - count);
            Arrays.fill(line, columns - count, columns, blank());
        }
        // Remove orphan wide-cell halves after shifting at a boundary.
        for (int col = 0; col < columns; col++) {
            if (line[col] != null && line[col].width == 0
                    && (col == 0 || line[col - 1] == null || line[col - 1].width != 2)) line[col] = blank();
            if (line[col] != null && line[col].width == 2
                    && (col + 1 == columns || line[col + 1] == null || line[col + 1].width != 0)) line[col] = blank();
        }
    }

    /** Resize preserves screen contents and keeps the cursor visible; primary overflow becomes history. */
    public synchronized void resize(int newColumns, int newRows) {
        newColumns = clamp(newColumns, 2, 512);
        newRows = clamp(newRows, 2, 256);
        if (newColumns == columns && newRows == rows) return;
        snapshotVersion++;
        closeCluster();
        resizeScreen(primary, newColumns, newRows, true);
        resizeScreen(alternate, newColumns, newRows, false);
        columns = newColumns; rows = newRows;
        if (commandTranscript != null) commandTranscript.resize(columns, rows);
    }

    private void resizeScreen(Screen target, int width, int height, boolean saveHistory) {
        int offset = Math.max(0, target.row - height + 1);
        if (saveHistory) for (int row = 0; row < offset; row++) addHistory(target.lines[row]);
        Cell[][] result = new Cell[height][width];
        for (int row = 0; row < height && row + offset < target.lines.length; row++) {
            System.arraycopy(target.lines[row + offset], 0, result[row], 0, Math.min(columns, width));
            if (width < columns && result[row][width - 1] != null && result[row][width - 1].width == 2)
                result[row][width - 1] = null;
        }
        target.lines = result;
        target.row = clamp(target.row - offset, 0, height - 1);
        target.column = clamp(target.column, 0, width - 1);
        target.savedRow = clamp(target.savedRow - offset, 0, height - 1);
        target.savedColumn = clamp(target.savedColumn, 0, width - 1);
        target.top = 0; target.bottom = height - 1; target.wrapPending = false;
    }

    /** Takes the next complete frame and its cursor state under the PTY model lock. */
    public synchronized Presentation takePresentation() {
        captureCompletedFrame = true;
        long remaining = synchronizedOutputRemainingMillis();
        DisplayFrame frame = completedFrame;
        completedFrame = null;
        if (remaining == 0) {
            synchronizedBlockClosed = false;
            frame = displayFrame(displaySnapshot());
        }
        return new Presentation(frame, remaining);
    }

    private DisplayFrame displayFrame(Snapshot snapshot) {
        return new DisplayFrame(snapshot, displayEpoch, cursorShape, cursorVisible,
                screen == alternate, cursorStyleBlink, snapshotVersion);
    }

    private Snapshot buildDisplaySnapshot() {
        if (screen != primary || commandTranscript == null || !commandTranscript.enabled()) return snapshot();
        // A synchronized frame can close before the PTY chunk has flushed its pane.
        commandTranscript.flush();
        return commandTranscript.snapshot();
    }

    /** Display projection only; VT cursor reports and full-screen programs use the original grid. */
    public synchronized Snapshot displaySnapshot() {
        if (cachedDisplayVersion != snapshotVersion) {
            cachedDisplaySnapshot = buildDisplaySnapshot();
            cachedDisplayVersion = snapshotVersion;
        }
        return cachedDisplaySnapshot;
    }

    public synchronized Snapshot snapshot() {
        if (appending) return snapshot(false);
        if (cachedRawVersion != snapshotVersion) {
            cachedRawSnapshot = snapshot(false);
            cachedRawVersion = snapshotVersion;
        }
        return cachedRawSnapshot;
    }

    /** The transcript keeps printed spaces and needs to distinguish them from cursor/erase padding. */
    synchronized Snapshot snapshotCommandOutput() { return snapshot(true); }

    private Snapshot snapshot(boolean keepPrintedSpaces) {
        snapshotProbe++;
        int historyRows = screen == primary ? history.size() : 0;
        int last = screen == alternate ? rows - 1 : screen.row;
        for (int row = rows - 1; row > last; row--) {
            if (lineLength(screen.lines[row], keepPrintedSpaces) > 0) { last = row; break; }
        }
        int totalRows = historyRows + last + 1;
        List<TerminalSpan> spans = new ArrayList<>(Math.max(16, totalRows * 2));
        StringBuilder run = new StringBuilder(Math.max(64, totalRows * 16));
        TerminalSpan runStyle = null;
        int total = 0;
        int cursorOffset = 0;
        int logicalCursorOffset = 0;
        int printedTextEnd = 0;
        List<OutputPadding> outputPadding = null;
        Iterator<Cell[]> historyIt = historyRows > 0 ? history.iterator() : null;
        for (int row = 0; row < totalRows; row++) {
            Cell[] line = row < historyRows ? historyIt.next() : screen.lines[row - historyRows];
            int rowStart = total;
            int length = lineLength(line, keepPrintedSpaces);
            int cursorColumn = -1;
            int cursorContinuationChars = 0;
            if (row == historyRows + screen.row) {
                cursorColumn = screen.column;
                length = Math.max(length, cursorColumn + 1);
                Cell cursorCell = line[cursorColumn];
                Cell previousCell = cursorColumn == 0 ? null : line[cursorColumn - 1];
                if (cursorCell != null && cursorCell.width == 0 && previousCell != null && previousCell.width == 2) {
                    // Render the cursor on the whole wide glyph while retaining the VT column.
                    cursorColumn--;
                    cursorContinuationChars = previousCell.text.length();
                }
            }
            for (int col = 0; col < length; col++) {
                Cell cell = col < line.length ? line[col] : null;
                if (col == cursorColumn) {
                    cursorOffset = total;
                    logicalCursorOffset = total + cursorContinuationChars;
                }
                if (cell != null && cell.width == 0) continue;
                TerminalSpan cellStyle = cell == null ? defaultStyle() : cell.style;
                if (cellStyle != runStyle) {
                    flushRun(spans, run, runStyle);
                    runStyle = cellStyle;
                }
                String value = cell == null ? " " : cell.text;
                run.append(value); total += value.length();
                if (keepPrintedSpaces && cell != null && cell.printed) printedTextEnd = total;
            }
            if (row + 1 < totalRows) {
                int printedRowEnd = Math.max(rowStart, printedTextEnd);
                if (keepPrintedSpaces && printedRowEnd < total) {
                    if (outputPadding == null) outputPadding = new ArrayList<>();
                    outputPadding.add(new OutputPadding(printedRowEnd, total));
                }
                run.append('\n'); total++;
            }
        }
        flushRun(spans, run, runStyle);
        if (outputPadding == null) outputPadding = List.of();
        // Padding after all printed cells is already excluded by printedTextEnd.
        for (int i = outputPadding.size() - 1; i >= 0 && outputPadding.get(i).startOffset() >= printedTextEnd; i--) {
            outputPadding.remove(i);
        }
        return new Snapshot(spans, cursorOffset, historyRows, screen == primary ? evictedHistoryRows : 0,
                List.of(), List.of(), -1, printedTextEnd, outputPadding, logicalCursorOffset);
    }

    private static int lineLength(Cell[] line, boolean keepPrintedSpaces) {
        for (int col = line.length - 1; col >= 0; col--) {
            Cell cell = line[col];
            if (cell != null && ((keepPrintedSpaces && cell.printed) || hasNonWhitespace(cell.text)
                    || cell.width == 0 || cell.style.getBackgroundColor() != null || cell.style.isInverse())) {
                return col + 1;
            }
        }
        return 0;
    }

    /** Zero-allocation equivalent of {@code !text.trim().isEmpty()}. */
    private static boolean hasNonWhitespace(String text) {
        int length = text.length();
        if (length == 1) return text.charAt(0) > ' ';
        for (int i = 0; i < length; i++) {
            if (text.charAt(i) > ' ') return true;
        }
        return false;
    }

    private static void flushRun(List<TerminalSpan> spans, StringBuilder run, TerminalSpan style) {
        if (run.length() == 0) return;
        if (style == null) style = defaultStyle();
        spans.add(new TerminalSpan(run.toString(), style.getForegroundColor(), style.getBackgroundColor(),
                style.isBold(), style.isItalic(), style.isUnderline(), style.isInverse()));
        run.setLength(0);
    }

    private static TerminalSpan defaultStyle() { return DEFAULT_STYLE; }
    private static int parameter(String[] values, int index, int fallback) {
        int value = index >= values.length ? fallback : parse(values[index], fallback);
        return value == 0 ? fallback : Math.min(value, 65535);
    }
    private static int parse(String value, int fallback) {
        try { return Math.max(0, Integer.parseInt(value)); } catch (NumberFormatException ignored) { return fallback; }
    }
    private static int clamp(int value, int min, int max) { return Math.max(min, Math.min(value, max)); }
}
