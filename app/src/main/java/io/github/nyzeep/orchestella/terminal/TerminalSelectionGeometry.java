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
}
