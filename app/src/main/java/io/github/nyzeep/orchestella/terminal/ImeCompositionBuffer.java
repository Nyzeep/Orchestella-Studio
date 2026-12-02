package io.github.nyzeep.orchestella.terminal;

/** Local, uncommitted IME text. It never mirrors or stores the guest's command line. */
public final class ImeCompositionBuffer {
    private final StringBuilder text = new StringBuilder();
    private int cursor;

    public void replace(CharSequence value, int newCursorPosition) {
        text.setLength(0);
        if (value != null) text.append(value);
        cursor = clamp(newCursorPosition > 0
                ? (long) text.length() + newCursorPosition - 1 : newCursorPosition);
    }

    /** Only a collapsed caret within the local composition is addressable. */
    public boolean select(int start, int end) {
        if (start != end || start < 0 || end > text.length() || splitsSurrogatePair(end)) return false;
        cursor = end;
        return true;
    }

    public String before(int count) {
        int start = Math.max(0, cursor - Math.max(0, count));
        if (splitsSurrogatePair(start)) start++;
        return text.substring(start, cursor);
    }

    public String after(int count) {
        int end = clamp((long) cursor + Math.max(0, count));
        if (splitsSurrogatePair(end)) end--;
        return text.substring(cursor, end);
    }

    /** Removes composition first and returns only the remaining guest deletion counts. An invalid
     * code-point range is ignored entirely, including any guest remainder.
     */
    public int[] delete(int before, int after, boolean codePoints) {
        int left = codePoints ? text.codePointCount(0, cursor) : cursor;
        int right = codePoints ? text.codePointCount(cursor, text.length()) : text.length() - cursor;
        int consumedBefore = Math.min(before, left);
        int consumedAfter = Math.min(after, right);
        if (consumedBefore == 0 && consumedAfter == 0) return new int[]{before, after};
        int start = codePoints ? text.offsetByCodePoints(cursor, -consumedBefore) : cursor - consumedBefore;
        int end = codePoints ? text.offsetByCodePoints(cursor, consumedAfter) : cursor + consumedAfter;
        if (codePoints && hasUnpairedSurrogate(start, end)) return new int[]{0, 0};
        // A UTF-16 deletion must not leave half of a supplementary character behind.
        if (splitsSurrogatePair(start)) start--;
        if (splitsSurrogatePair(end)) end++;
        text.delete(start, end);
        cursor = start;
        return new int[]{before - consumedBefore, after - consumedAfter};
    }

    public String value() { return text.toString(); }
    public int length() { return text.length(); }
    public boolean isEmpty() { return length() == 0; }
    public int cursor() { return cursor; }
    public void clear() { text.setLength(0); cursor = 0; }
    private boolean hasUnpairedSurrogate(int start, int end) {
        for (int offset = start; offset < end;) {
            int codePoint = text.codePointAt(offset);
            if (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE) return true;
            offset += Character.charCount(codePoint);
        }
        return false;
    }

    private boolean splitsSurrogatePair(int offset) {
        return offset > 0 && offset < text.length()
                && Character.isSurrogatePair(text.charAt(offset - 1), text.charAt(offset));
    }

    private int clamp(long position) { return (int) Math.max(0, Math.min(position, text.length())); }
}
