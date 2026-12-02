package io.github.nyzeep.orchestella.terminal;

/**
 * W03-02: clean-room Unicode UAX&nbsp;#29 grapheme-cluster segmentation and the single
 * authoritative terminal cell width.
 *
 * <p>Before this class the grid judged one code point at a time, so a ZWJ sequence
 * ({@code 🧑‍💻}), a flag ({@code 🇨🇳}), a skin-tone modifier ({@code 👍🏽}) or a
 * {@code VS16} presentation selector ({@code ⚠️}) landed on the wrong number of
 * columns, and the selection/cursor geometry disagreed with the grid. The VT grid
 * ({@link TerminalScreenModel}), the selection geometry
 * ({@link TerminalSelectionGeometry}), the Canvas draw plan
 * ({@link TerminalCanvasRenderer}) and the semantic transcript wrap
 * ({@link ShellCommandTranscript}) now all segment text with this class, so a cell
 * is one grapheme cluster everywhere.
 *
 * <p>Rules implemented (the terminal-relevant subset of UAX&nbsp;#29):
 * <ul>
 *   <li>GB9 — combining marks, variation selectors, the zero-width joiner and other
 *       format characters never start a new cluster.</li>
 *   <li>GB11 — a pictographic base after a ZWJ joins the previous cluster
 *       (approximated by {@link #isEmojiBase(int)}).</li>
 *   <li>GB12/GB13 — regional indicators pair up, so a flag is one two-column cell.</li>
 *   <li>Emoji modifiers and tag sequences ride along with their base.</li>
 *   <li>{@code VS16} promotes a cluster to two columns, {@code VS15} pins it to one;
 *       an explicit text presentation wins over the base's default width.</li>
 * </ul>
 *
 * <p>Pure JVM, no allocation on the hot path ({@link Scanner} is reusable and
 * {@link #forEachCluster} only reads the {@link CharSequence}).
 */
public final class TerminalGraphemeLayout {
    public static final int ZWJ = 0x200d;
    public static final int VS15 = 0xfe0e;
    public static final int VS16 = 0xfe0f;

    /** {@code IDEOGRAPHIC HALF FILL SPACE} is Narrow even though it sits in a wide block. */
    private static final int IDEOGRAPHIC_HALF_FILL_SPACE = 0x303f;

    /**
     * Sorted, disjoint {@code [start, end]} pairs of wide (East Asian W/F plus default
     * emoji presentation) code points. Binary searched; no per-call allocation.
     */
    private static final int[] WIDE_RANGES = {
            0x1100, 0x115f,   // Hangul Jamo initial consonants
            0x231a, 0x231b,   // watch, hourglass
            0x2329, 0x232a,   // angle brackets
            0x23e9, 0x23ec,   // media controls
            0x23f0, 0x23f0,   // alarm clock
            0x23f3, 0x23f3,   // hourglass flowing
            0x25fd, 0x25fe,   // medium squares
            0x2614, 0x2615,   // umbrella, hot beverage
            0x2648, 0x2653,   // zodiac
            0x267f, 0x267f,   // wheelchair
            0x2693, 0x2693,   // anchor
            0x26a1, 0x26a1,   // high voltage
            0x26aa, 0x26ab,   // circles
            0x26bd, 0x26be,   // soccer, baseball
            0x26c4, 0x26c5,   // snowman, sun behind cloud
            0x26ce, 0x26ce,   // ophiuchus
            0x26d4, 0x26d4,   // no entry
            0x26ea, 0x26ea,   // church
            0x26f2, 0x26f3,   // fountain, golf
            0x26f5, 0x26f5,   // sailboat
            0x26fa, 0x26fa,   // tent
            0x26fd, 0x26fd,   // fuel pump
            0x2705, 0x2705,   // white heavy check mark
            0x270a, 0x270b,   // fists
            0x2728, 0x2728,   // sparkles
            0x274c, 0x274c,   // cross mark
            0x274e, 0x274e,   // negative cross mark
            0x2753, 0x2755,   // question/exclamation ornaments
            0x2757, 0x2757,   // heavy exclamation
            0x2795, 0x2797,   // math signs
            0x27b0, 0x27b0,   // curly loop
            0x27bf, 0x27bf,   // double curly loop
            0x2b1b, 0x2b1c,   // large squares
            0x2b50, 0x2b50,   // star
            0x2b55, 0x2b55,   // heavy circle
            0x2e80, 0x303e,   // CJK radicals, Kana punctuation supplements
            0x3041, 0x33ff,   // Kana, CJK compatibility
            0x3400, 0x4dbf,   // CJK extension A
            0x4e00, 0x9fff,   // CJK unified ideographs
            0xa000, 0xa4cf,   // Yi
            0xa960, 0xa97f,   // Hangul Jamo Extended-A
            0xac00, 0xd7a3,   // Hangul syllables
            0xf900, 0xfaff,   // CJK compatibility ideographs
            0xfe10, 0xfe19,   // vertical forms
            0xfe30, 0xfe6f,   // CJK compatibility forms, small form variants
            0xff00, 0xff60,   // fullwidth forms
            0xffe0, 0xffe6,   // fullwidth signs
            0x16fe0, 0x16fe4, // ideographic symbols
            0x17000, 0x18cff, // Tangut, Khitan
            0x1b000, 0x1b2ff, // Kana supplement/extended
            0x1f004, 0x1f004, // mahjong red dragon
            0x1f0cf, 0x1f0cf, // joker
            0x1f18e, 0x1f18e, // AB button
            0x1f191, 0x1f19a, // squared CL..VS
            0x1f1e6, 0x1f1ff, // regional indicators
            0x1f200, 0x1f2ff, // enclosed ideographic supplement
            0x1f300, 0x1faff, // emoji, transport, supplemental symbols
            0x20000, 0x3fffd, // CJK extension B and beyond
    };

    private TerminalGraphemeLayout() {}

    /** True when {@code cp} never occupies its own cell (Mn, Me, Cf — includes ZWJ and vs15/16). */
    public static boolean isZeroWidth(int cp) {
        int type = Character.getType(cp);
        return type == Character.NON_SPACING_MARK || type == Character.ENCLOSING_MARK
                || type == Character.FORMAT;
    }

    public static boolean isRegionalIndicator(int cp) {
        return cp >= 0x1f1e6 && cp <= 0x1f1ff;
    }

    public static boolean isEmojiModifier(int cp) {
        return cp >= 0x1f3fb && cp <= 0x1f3ff;
    }

    /**
     * Approximation of {@code Extended_Pictographic}: the bases that may follow a ZWJ
     * in an emoji sequence. Deliberately conservative — joining a non-pictographic
     * pair would hide real characters inside one cell.
     */
    public static boolean isEmojiBase(int cp) {
        if (cp < 0xa9) return false;
        if (cp == 0xa9 || cp == 0xae) return true;
        if (cp >= 0x203c && cp <= 0x3299) {
            return cp == 0x203c || cp == 0x2049 || cp == 0x2122 || cp == 0x2139
                    || (cp >= 0x2194 && cp <= 0x2199) || (cp >= 0x21a9 && cp <= 0x21aa)
                    || (cp >= 0x231a && cp <= 0x231b) || cp == 0x2328 || cp == 0x23cf
                    || (cp >= 0x23e9 && cp <= 0x23f3) || (cp >= 0x23f8 && cp <= 0x23fa)
                    || cp == 0x24c2 || (cp >= 0x25aa && cp <= 0x25ab) || cp == 0x25b6
                    || cp == 0x25c0 || (cp >= 0x25fb && cp <= 0x25fe)
                    || (cp >= 0x2600 && cp <= 0x27bf) || (cp >= 0x2934 && cp <= 0x2935)
                    || (cp >= 0x2b05 && cp <= 0x2b07) || (cp >= 0x2b1b && cp <= 0x2b1c)
                    || cp == 0x2b50 || cp == 0x2b55 || cp == 0x3030 || cp == 0x303d
                    || cp == 0x3297 || cp == 0x3299;
        }
        return cp >= 0x1f000 && cp <= 0x1faff;
    }

    /** Grid width of a single code point in isolation (never negative; 0 for extenders). */
    public static int codePointWidth(int cp) {
        if (isZeroWidth(cp)) return 0;
        if (cp == IDEOGRAPHIC_HALF_FILL_SPACE) return 1;
        return isWide(cp) ? 2 : 1;
    }

    private static boolean isWide(int cp) {
        int low = 0;
        int high = (WIDE_RANGES.length >> 1) - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            int from = WIDE_RANGES[mid << 1];
            int to = WIDE_RANGES[(mid << 1) + 1];
            if (cp < from) high = mid - 1;
            else if (cp > to) low = mid + 1;
            else return true;
        }
        return false;
    }

    /**
     * Mutable per-cluster state. Call {@link #reset()} at every cell boundary (and on
     * every cursor/erase/reset path in the grid) and {@link #append(int)} for each code
     * point in stream order.
     */
    public static final class Scanner {
        private int firstCodePoint = -1;
        private int width;
        private boolean zwjPending;
        private boolean emojiPresentation;
        private boolean textPresentation;
        private int regionalRun;

        public void reset() {
            firstCodePoint = -1;
            width = 0;
            zwjPending = false;
            emojiPresentation = false;
            textPresentation = false;
            regionalRun = 0;
        }

        public boolean hasCluster() { return firstCodePoint >= 0; }

        /** Resolved width of the cluster fed so far. */
        public int width() { return width; }

        /** True when {@code cp} continues the cluster instead of starting a new cell. */
        public boolean joins(int cp) {
            if (firstCodePoint < 0) return false;
            if (zwjPending) return isEmojiBase(cp);
            if (isZeroWidth(cp)) return true;
            if (isEmojiModifier(cp)) return true;
            return isRegionalIndicator(cp) && (regionalRun & 1) == 1;
        }

        /** Feeds one code point and returns the cluster width after it. */
        public int append(int cp) {
            if (firstCodePoint < 0) {
                firstCodePoint = cp;
                width = codePointWidth(cp);
                emojiPresentation = width == 2;
                regionalRun = isRegionalIndicator(cp) ? 1 : 0;
                zwjPending = cp == ZWJ;
                return width;
            }
            if (!joins(cp)) {
                // Callers that ignore joins() still get a coherent single-cluster view.
                reset();
                return append(cp);
            }
            if (isRegionalIndicator(cp)) regionalRun++;
            else if (!isZeroWidth(cp)) regionalRun = 0;
            if (cp == VS16) {
                emojiPresentation = true;
                textPresentation = false;
            } else if (cp == VS15) {
                textPresentation = true;
                emojiPresentation = false;
            } else if (isEmojiModifier(cp)) {
                width = Math.max(width, 2);
            } else if (zwjPending && !isZeroWidth(cp)) {
                width = Math.max(width, 2);
            } else if (isRegionalIndicator(cp) && regionalRun >= 2) {
                width = 2;
            }
            zwjPending = cp == ZWJ;
            if (textPresentation) width = 1;
            else if (emojiPresentation) width = 2;
            return width;
        }
    }

    /** Receives one grapheme cluster of {@code [start, end)}. */
    public interface ClusterVisitor { void cluster(int start, int end, int width); }

    /** Exclusive char index after the cluster starting at {@code start}. */
    public static int clusterEnd(CharSequence text, int start, int limit) {
        return clusterEnd(text, start, limit, null);
    }

    /**
     * Exclusive char index after the cluster starting at {@code start}; when
     * {@code widthOut} is non-null, {@code widthOut[0]} receives the resolved cluster
     * width so callers need not re-scan the cluster.
     */
    public static int clusterEnd(CharSequence text, int start, int limit, int[] widthOut) {
        Scanner scanner = new Scanner();
        int index = start;
        while (index < limit) {
            int cp = codePointAt(text, index, limit);
            int chars = Character.charCount(cp);
            if (!scanner.hasCluster() || scanner.joins(cp)) {
                scanner.append(cp);
            } else {
                break;
            }
            index += chars;
        }
        if (widthOut != null) widthOut[0] = scanner.width();
        return Math.min(index, limit);
    }

    /** Width of the complete cluster in {@code [start, end)}; orphan extenders report 0. */
    public static int clusterWidth(CharSequence text, int start, int end) {
        Scanner scanner = new Scanner();
        int index = start;
        while (index < end) {
            int cp = codePointAt(text, index, end);
            scanner.append(cp);
            index += Character.charCount(cp);
        }
        return scanner.width();
    }

    /** Walks every grapheme cluster of {@code [start, end)} in order. */
    public static void forEachCluster(CharSequence text, int start, int end, ClusterVisitor visitor) {
        Scanner scanner = new Scanner();
        int index = start;
        int clusterStart = -1;
        while (index < end) {
            int cp = codePointAt(text, index, end);
            int chars = Character.charCount(cp);
            if (clusterStart >= 0 && scanner.joins(cp)) {
                scanner.append(cp);
                index += chars;
                continue;
            }
            if (clusterStart >= 0) visitor.cluster(clusterStart, index, scanner.width());
            scanner.reset();
            scanner.append(cp);
            clusterStart = index;
            index += chars;
        }
        if (clusterStart >= 0) visitor.cluster(clusterStart, Math.min(index, end), scanner.width());
    }

    /** Total grid columns of {@code [start, end)}; a leading extender still moves one column. */
    public static int columns(CharSequence text, int start, int end) {
        Scanner scanner = new Scanner();
        int total = 0;
        int index = start;
        int clusterStart = -1;
        while (index < end) {
            int cp = codePointAt(text, index, end);
            int chars = Character.charCount(cp);
            if (clusterStart >= 0 && scanner.joins(cp)) {
                scanner.append(cp);
                index += chars;
                continue;
            }
            if (clusterStart >= 0) total += scanner.width() <= 0 ? 1 : scanner.width();
            scanner.reset();
            scanner.append(cp);
            clusterStart = index;
            index += chars;
        }
        if (clusterStart >= 0) total += scanner.width() <= 0 ? 1 : scanner.width();
        return total;
    }

    /** {@link Character#codePointAt} clamped to {@code limit}; a dangling surrogate reads as U+FFFD. */
    private static int codePointAt(CharSequence text, int index, int limit) {
        char high = text.charAt(index);
        if (!Character.isHighSurrogate(high)) return Character.isLowSurrogate(high) ? 0xfffd : high;
        if (index + 1 >= limit) return 0xfffd;
        char low = text.charAt(index + 1);
        return Character.isLowSurrogate(low) ? Character.toCodePoint(high, low) : 0xfffd;
    }
}
