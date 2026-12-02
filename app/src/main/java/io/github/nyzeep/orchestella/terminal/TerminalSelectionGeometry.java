package io.github.nyzeep.orchestella.terminal;

/**
 * W2-02: display-text cell geometry shared by the Canvas renderer, canvas selection
 * and the accessibility helper. Pure JVM so the column↔offset mapping can be tested
 * without Robolectric.
 *
 * <p>The VT model projects one flat display text in which every cell is one grapheme
 * cluster (a base code point plus the marks, ZWJ sequences, flag pairs, skin-tone
 * modifiers and presentation selectors the model merged into it) and occupies
 * {@link TerminalGraphemeLayout} columns. Wide-character continuation cells never
 * appear in the text, so a single forward walk reconstructs the exact logical grid.
 *
 * <p>W03-02: the walk segments with the same {@link TerminalGraphemeLayout} engine the
 * grid itself uses, so a ZWJ emoji or flag is one cell here exactly when it is one
 * cell in {@code TerminalScreenModel}.
 *
 * <p>Selection and cursor boundaries are always <em>cell starts</em> (hit testing and
 * cursor offsets produce them by construction); the helpers clamp defensively.
 */
public final class TerminalSelectionGeometry {
    private TerminalSelectionGeometry() {}

    /** A half-open range of UTF-16 offsets in the display text. */
    public record Range(int start, int endExclusive) {}

    /**
     * Selects a run of identifier, path or URL characters or a run of whitespace.
     * Other cells, including CJK characters and ZWJ emoji, are selected one grapheme at a time.
     * The line bounds must describe a display row's content. A hit before it selects the first
     * cell's word, and a hit at or beyond its end returns an empty range at {@code lineEnd}.
     */
    public static Range wordRangeAt(String text, int lineStart, int lineEnd, int offset) {
        int hit = Math.max(lineStart, offset);
        if (hit >= lineEnd) return new Range(lineEnd, lineEnd);

        TerminalGraphemeLayout.Scanner scanner = new TerminalGraphemeLayout.Scanner();
        int wordStart = lineStart;
        WordKind previous = null;
        for (int start = lineStart; start < lineEnd; ) {
            WordKind kind = wordKind(codePointAt(text, start, lineEnd));
            if (kind != previous || kind == WordKind.CELL) {
                if (start > hit) return new Range(wordStart, start);
                wordStart = start;
                previous = kind;
            }
            start = nextCellEnd(text, start, lineEnd, scanner);
        }
        return new Range(wordStart, lineEnd);
    }

    /** Returns the display row's cell content, with the terminating newline excluded. */
    public static Range lineRange(TerminalCanvasRenderer.LineModel model, int line) {
        return new Range(model.lineStart(line), model.lineEnd(line));
    }

    /** Orders two cell boundaries into a direction-independent half-open range. */
    public static Range selectionRange(int anchor, int extent) {
        return new Range(Math.min(anchor, extent), Math.max(anchor, extent));
    }

    /** Returns the width in columns of the cell containing {@code offset}, or one outside the line. */
    public static int cellWidthAtOffset(String text, int lineStart, int lineEnd, int offset) {
        if (offset < lineStart || offset >= lineEnd) return 1;

        TerminalGraphemeLayout.Scanner scanner = new TerminalGraphemeLayout.Scanner();
        int end = lineStart;
        while (end <= offset) {
            end = nextCellEnd(text, end, lineEnd, scanner);
        }
        return Math.max(1, scanner.width());
    }

    private enum WordKind { TOKEN, WHITESPACE, CELL }

    private static WordKind wordKind(int firstCodePoint) {
        if (Character.isWhitespace(firstCodePoint) || Character.isSpaceChar(firstCodePoint)) {
            return WordKind.WHITESPACE;
        }
        if (firstCodePoint < 128 && (Character.isLetterOrDigit(firstCodePoint)
                || "/._-~:@%?&=#+$".indexOf(firstCodePoint) >= 0)) {
            return WordKind.TOKEN;
        }
        return WordKind.CELL;
    }

    private static int nextCellEnd(String text, int start, int lineEnd, TerminalGraphemeLayout.Scanner scanner) {
        scanner.reset();
        int first = codePointAt(text, start, lineEnd);
        scanner.append(first);
        int end = start + Character.charCount(first);
        while (end < lineEnd) {
            int next = codePointAt(text, end, lineEnd);
            if (!scanner.joins(next)) break;
            scanner.append(next);
            end += Character.charCount(next);
        }
        return end;
    }

    /** Receives one cell of a display line in left-to-right column order. */
    public interface CellVisitor { void cell(int column, int charStart, int charEnd, int width); }

    /** Walks the cells of the content range {@code [lineStart, lineEnd)} in column order. */
    public static void forEachCell(String text, int lineStart, int lineEnd, CellVisitor visitor) {
        // Hand-rolled walk over the shared scanner: one small object per line instead of
        // a lambda plus a column holder per call, and the same cluster boundaries the
        // grid used when it built these cells.
        TerminalGraphemeLayout.Scanner scanner = new TerminalGraphemeLayout.Scanner();
        int column = 0;
        int index = lineStart;
        int cellStart = -1;
        while (index < lineEnd) {
            int codePoint = codePointAt(text, index, lineEnd);
            int chars = Character.charCount(codePoint);
            if (cellStart >= 0 && scanner.joins(codePoint)) {
                scanner.append(codePoint);
                index += chars;
                continue;
            }
            if (cellStart >= 0) {
                column += emit(visitor, column, cellStart, index, scanner.width());
            }
            scanner.reset();
            scanner.append(codePoint);
            cellStart = index;
            index += chars;
        }
        if (cellStart >= 0) emit(visitor, column, cellStart, lineEnd, scanner.width());
    }

    /** Emits one cell and returns the columns it occupies (an orphan extender still moves one). */
    private static int emit(CellVisitor visitor, int column, int start, int end, int width) {
        int cells = width <= 0 ? 1 : width;
        visitor.cell(column, start, end, cells);
        return cells;
    }

    private static int codePointAt(String text, int index, int limit) {
        char high = text.charAt(index);
        if (!Character.isHighSurrogate(high)) return Character.isLowSurrogate(high) ? 0xfffd : high;
        if (index + 1 >= limit) return 0xfffd;
        char low = text.charAt(index + 1);
        return Character.isLowSurrogate(low) ? Character.toCodePoint(high, low) : 0xfffd;
    }

    /** Total logical columns of the content range {@code [lineStart, lineEnd)}. */
    public static int lineColumns(String text, int lineStart, int lineEnd) {
        return TerminalGraphemeLayout.columns(text, lineStart, lineEnd);
    }

    /**
     * Display line owning {@code offset}. A line owns its content range plus its
     * terminating {@code '\n'}; {@code lineStarts} must be ascending and cover
     * {@code [0, textLength]}.
     */
    public static int lineOfOffset(int[] lineStarts, int lineCount, int textLength, int offset) {
        if (offset <= 0) return 0;
        if (offset >= textLength) return lineCount - 1;
        int low = 0;
        int high = lineCount - 1;
        while (low < high) {
            int mid = (low + high + 1) >>> 1;
            if (lineStarts[mid] <= offset) low = mid;
            else high = mid - 1;
        }
        return low;
    }

    /**
     * Column of the cell at or after {@code charOffset} within
     * {@code [lineStart, lineEnd)}; offsets beyond the line clamp to the line's
     * total columns, so exclusive selection ends land on the next cell boundary.
     */
    public static int columnAtOffset(String text, int lineStart, int lineEnd, int charOffset) {
        int[] result = {Integer.MAX_VALUE};
        forEachCell(text, lineStart, lineEnd, (column, charStart, charEnd, width) -> {
            if (result[0] == Integer.MAX_VALUE && charEnd > charOffset) result[0] = column;
        });
        if (result[0] == Integer.MAX_VALUE) result[0] = TerminalSelectionGeometry.lineColumns(text, lineStart, lineEnd);
        return result[0];
    }

    /**
     * Char offset of the cell start at or after {@code column}; a column past the
     * line's end clamps to {@code lineEnd} (a stable "end of line" anchor).
     */
    public static int offsetAtColumn(String text, int lineStart, int lineEnd, int column) {
        int[] result = {lineEnd};
        forEachCell(text, lineStart, lineEnd, (cellColumn, charStart, charEnd, width) -> {
            if (result[0] == lineEnd && column < cellColumn + width) result[0] = charStart;
        });
        return result[0];
    }

    /** Closest selection boundary in cell space, using the midpoint of a whole grapheme. */
    public static int nearestBoundaryAtColumn(String text, int lineStart, int lineEnd, float column) {
        int[] result = {lineEnd};
        forEachCell(text, lineStart, lineEnd, (cellColumn, start, end, width) -> {
            if (result[0] == lineEnd && column < cellColumn + width) {
                result[0] = column < cellColumn + width / 2f ? start : end;
            }
        });
        return result[0];
    }
}
