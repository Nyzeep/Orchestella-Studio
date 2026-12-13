package io.github.nyzeep.orchestella.terminal;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PointF;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RenderNode;
import android.graphics.Typeface;
import android.graphics.fonts.Font;
import android.graphics.fonts.FontStyle;
import android.graphics.text.PositionedGlyphs;
import android.graphics.text.TextRunShaper;
import android.os.Build;
import android.text.Layout;
import android.text.TextPaint;
import androidx.annotation.RequiresApi;
import androidx.core.graphics.ColorUtils;
import io.github.nyzeep.orchestella.DraculaPalette;
import io.github.nyzeep.orchestella.TerminalSpan;
import java.util.Arrays;
import java.util.List;

/**
 * W2-02: draws only the viewport-visible display lines straight from the VT model's
 * cached snapshot, replacing the ~100k-character Spannable + StaticLayout rebuild.
 *
 * <p>Every cell is anchored at {@code x = originX + column * cellStepPx}, so fallback
 * glyphs (CJK/Emoji shapes a mono font borrows from the system) can never push later
 * columns, the cursor or the selection off the logical grid. A cell joins a same-style
 * run only while its shaped advance matches the grid step; everything else — wide
 * cells, emoji, any glyph the font renders off-grid — is drawn solo at its own slot.
 * This is a clean-room structure reference of a visible-row canvas renderer (per-run
 * grouping, per-column anchors, effective-color resolution); no GPLv3 code was copied.
 *
 * <p>The per-line draw plan is a static pure function over the line model and a
 * pluggable advance oracle, so column anchoring is unit-tested on the plain JVM.
 */
public final class TerminalCanvasRenderer {
    /** A shaped advance differing from the grid step by more than this fraction breaks a run. */
    private static final float RUN_TOLERANCE = 0.01f;
    private static final double MIN_BLOCK_CURSOR_CONTRAST = 1.5;

    /** Immutable line-indexed projection of one display snapshot. */
    public static final class LineModel {
        public final String text;
        public final int lineCount;
        final int textLength;
        final int[] lineStarts;
        final TerminalSpan[] spans;
        /** Span i covers {@code [spanStarts[i], spanStarts[i+1])}; the runs partition the text. */
        final int[] spanStarts;

        private LineModel(String text, int[] lineStarts, TerminalSpan[] spans, int[] spanStarts) {
            this.text = text;
            this.textLength = text.length();
            this.lineCount = lineStarts.length;
            this.lineStarts = lineStarts;
            this.spans = spans;
            this.spanStarts = spanStarts;
        }

        /** Projects a display snapshot into the line model the renderer consumes. */
        public static LineModel from(TerminalScreenModel.Snapshot snapshot) {
            String text = snapshot.text();
            List<TerminalSpan> spanList = snapshot.spans;
            int spanCount = spanList.size();
            int[] spanStarts = new int[spanCount + 1];
            int total = 0;
            for (int i = 0; i < spanCount; i++) {
                spanStarts[i] = total;
                total += spanList.get(i).getText().length();
            }
            spanStarts[spanCount] = total;

            int lineCount = 1;
            for (int i = 0; i < text.length(); i++) {
                if (text.charAt(i) == '\n') lineCount++;
            }
            int[] lineStarts = new int[lineCount];
            int line = 0;
            for (int i = 0; i < text.length(); i++) {
                if (text.charAt(i) == '\n') {
                    line++;
                    lineStarts[line] = i + 1;
                }
            }
            return new LineModel(text, lineStarts, spanList.toArray(new TerminalSpan[0]), spanStarts);
        }

        /** Char offset of the line's first cell. */
        public int lineStart(int line) { return lineStarts[line]; }

        /** Exclusive end of the line's cell content; see {@link #lineEnd(int[], int, int, int)}. */
        public int lineEnd(int line) {
            return lineEnd(lineStarts, lineCount, textLength, line);
        }

        int lineColumns(int line) {
            return TerminalSelectionGeometry.lineColumns(text, lineStart(line), lineEnd(line));
        }

        /** Span index covering {@code offset} (clamped into the text); caller checks non-empty spans. */
        int spanIndexAt(int offset) {
            int probe = Math.max(0, Math.min(offset, textLength - 1));
            int low = 0;
            int high = spans.length - 1;
            while (low < high) {
                int mid = (low + high + 1) >>> 1;
                if (spanStarts[mid] <= probe) low = mid;
                else high = mid - 1;
            }
            return low;
        }

        /** Style run covering {@code offset} (clamped into the text). */
        TerminalSpan styleAt(int offset) {
            if (spans.length == 0) return null;
            return spans[spanIndexAt(offset)];
        }

        /** Display line owning {@code offset}; public for cross-package selection geometry. */
        public int lineOfOffset(int offset) {
            return TerminalSelectionGeometry.lineOfOffset(lineStarts, lineCount, textLength, offset);
        }

        /** Exclusive end of the line's cell content (the terminating {@code '\n'} excluded). */
        static int lineEnd(int[] lineStarts, int lineCount, int textLength, int line) {
            if (line + 1 >= lineCount) return textLength;
            return Math.max(lineStarts[line], lineStarts[line + 1] - 1);
        }
    }

    /** Per-line draw plan: anchored text ops plus grouped background runs (tests read these). */
    static final class LinePlan {
        int row = -1;
        int textOpCount;
        int[] opStart = new int[32];
        int[] opEnd = new int[32];
        int[] opColumn = new int[32];
        boolean[] opSolo = new boolean[32];
        TerminalSpan[] opStyle = new TerminalSpan[32];

        int bgRunCount;
        int[] bgColumn = new int[16];
        int[] bgWidth = new int[16];
        int[] bgArgb = new int[16];

        void reset() {
            textOpCount = 0;
            bgRunCount = 0;
        }
    }

    /** Reuses visible row plans while scrolling an unchanged snapshot. */
    static final class ViewportLinePlans {
        private static final int MAX_CACHED_ROWS = 128;

        private LineModel model;
        private int firstVisibleRow;
        private int foreground;
        private LinePlan scratch;
        private LinePlan[] cachedPlans;
        private boolean staticScrollActive;
        private boolean reuseThisFrame;

        void beginFrame(LineModel model, int firstRow, int visibleRows, int foreground) {
            beginFrame(model, firstRow, visibleRows, foreground, true);
        }

        void beginFrame(LineModel model, int firstRow, int visibleRows, int foreground,
                boolean allocateRowPlans) {
            if (this.model != model || this.foreground != foreground) {
                this.model = model;
                this.foreground = foreground;
                staticScrollActive = false;
                cachedPlans = null;
                if (scratch != null) Arrays.fill(scratch.opStyle, null);
            } else if (!staticScrollActive && firstVisibleRow != firstRow
                    && visibleRows > 0 && visibleRows <= MAX_CACHED_ROWS) {
                staticScrollActive = true;
            }
            if (staticScrollActive && allocateRowPlans && cachedPlans == null) {
                cachedPlans = new LinePlan[MAX_CACHED_ROWS];
            }
            firstVisibleRow = firstRow;
            reuseThisFrame = staticScrollActive && visibleRows > 0 && visibleRows <= MAX_CACHED_ROWS;
        }

        LinePlan get(int row, AdvanceOracle advance, float cellStep) {
            return get(row, advance, cellStep, null);
        }

        LinePlan get(int row, AdvanceOracle advance, float cellStep, boolean[] asciiFaithful) {
            if (!reuseThisFrame || cachedPlans == null) {
                if (scratch == null) scratch = new LinePlan();
                planLine(model, row, advance, cellStep, asciiFaithful, scratch);
                return scratch;
            }
            int slot = row % cachedPlans.length;
            LinePlan plan = cachedPlans[slot];
            if (plan == null) {
                plan = new LinePlan();
                cachedPlans[slot] = plan;
            }
            if (plan.row != row) planLine(model, row, advance, cellStep, asciiFaithful, plan);
            return plan;
        }

        void clear() {
            model = null;
            scratch = null;
            cachedPlans = null;
            staticScrollActive = false;
            reuseThisFrame = false;
        }
    }

    /** Shaped advance lookup for run faithfulness; tests inject fixed values. */
    interface AdvanceOracle { float advance(int codePoint); }

    private TextPaint textPaint;
    private TextPaint measurementPaint;
    private final Paint fillPaint = new Paint();
    private final Paint railPaint = new Paint();
    private final Paint cursorPaint = new Paint();
    private final Paint blockCursorPaint = new Paint();
    private final Paint selectionPaint = new Paint();
    private final Paint handlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private android.graphics.drawable.Drawable handleFace;

    private final Typeface[] styledTypefaces = new Typeface[4];
    /** DEFAULT keeps the existing vertical bar until the guest selects a shape via {@code DECSCUSR}. */
    private TerminalScreenModel.CursorShape cursorShape = TerminalScreenModel.CursorShape.DEFAULT;
    private int defaultBlockCursorColor;
    private float textSizePx;
    private float letterSpacingPx;
    private float cellStepPx;
    private int rowHeightPx;
    private float ascentPx;
    private int originX;
    private int originY;
    private int railGapPx;
    private int railWidthPx;
    private float handleRadiusPx = 4f;
    private float handleStemWidthPx = 2f;
    private float handleStemHeightPx = 5f;
    private float handleVerticalGapPx;

    private final float[] asciiAdvances = new float[128];
    private final boolean[] asciiFaithful = new boolean[128];
    private final java.util.HashMap<Integer, Float> codePointAdvances = new java.util.HashMap<>();
    // Draw-scratch reused across frames (single UI-thread caller).
    private Rect drawClipRect;
    private final RectF cursorBounds = new RectF();
    private final PointF startHandle = new PointF();
    private final PointF endHandle = new PointF();
    private final ViewportLinePlans linePlans = new ViewportLinePlans();
    private Object recordedGlyphTiles;
    private Object asciiGlyphTables;
    // Canvas's String overload can copy the entire snapshot through JNI before slicing it.
    // Pass only the current text run. Longer runs use a temporary array.
    private final char[] textRunBuffer = new char[256];
    private final int[] glyphIdBuffer = new int[256];
    private final float[] glyphPosBuffer = new float[512];

    /** Test probe: rows the last {@link #draw} actually walked (never scales with history). */
    public int lastDrawnRowCount;

    /** Configures fonts, metrics and paint colors; call again when theme or text size changes. */
    public void configure(Typeface typeface, float textSizePx, float letterSpacingEm,
            float lineSpacingExtraPx, int selectionArgb, int cursorArgb, int railArgb) {
        clearLinePlans();
        textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        textPaint.setTypeface(typeface);
        textPaint.setTextSize(textSizePx);
        textPaint.setLetterSpacing(letterSpacingEm);
        // Column measurements use the configured typeface while drawing applies each run's style.
        measurementPaint = new TextPaint(textPaint);
        letterSpacingPx = letterSpacingEm * textSizePx;
        // The TextView path measures the mono cell the same way; exactly one
        // letterSpacing term (W1-06 P2-2), never twice.
        cellStepPx = Layout.getDesiredWidth("MM", textPaint) - Layout.getDesiredWidth("M", textPaint);
        if (cellStepPx <= 0) cellStepPx = textPaint.measureText("M");
        rowHeightPx = Math.max(1, (int) Math.ceil(textPaint.getFontSpacing() + Math.max(0f, lineSpacingExtraPx)));
        ascentPx = textPaint.ascent();
        this.textSizePx = textSizePx;
        // Explicit variants: lint's WrongConstant cannot prove computed style ints.
        styledTypefaces[0] = typeface;
        styledTypefaces[1] = Typeface.create(typeface, Typeface.BOLD);
        styledTypefaces[2] = Typeface.create(typeface, Typeface.ITALIC);
        styledTypefaces[3] = Typeface.create(typeface, Typeface.BOLD_ITALIC);
        Arrays.fill(asciiAdvances, 0f);
        float tolerance = cellStepPx * RUN_TOLERANCE;
        char[] probeChar = new char[1];
        for (int ch = 0x20; ch < 0x7F; ch++) {
            probeChar[0] = (char) ch;
            float adv = measurementPaint.measureText(probeChar, 0, 1);
            asciiAdvances[ch] = adv;
            asciiFaithful[ch] = Math.abs((adv + letterSpacingPx) - cellStepPx) <= tolerance;
        }
        codePointAdvances.clear();
        asciiGlyphTables = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                ? new AsciiGlyphTables(styledTypefaces, textPaint)
                : null;
        fillPaint.setStyle(Paint.Style.FILL);
        railPaint.setStyle(Paint.Style.FILL);
        railPaint.setColor(railArgb);
        cursorPaint.setStyle(Paint.Style.FILL);
        cursorPaint.setColor(cursorArgb);
        defaultBlockCursorColor = ColorUtils.setAlphaComponent(
                cursorArgb, Math.round(Color.alpha(cursorArgb) * 0.30f));
        selectionPaint.setStyle(Paint.Style.FILL);
        selectionPaint.setColor(selectionArgb);
        handlePaint.setColor(railArgb);
        handleFace = null;
    }

    /** Bind once per theme. The thumb follows the existing selection anchor, not its own animation. */
    public void setSelectionHandleStyle(int color, android.graphics.drawable.Drawable face) {
        handlePaint.setColor(color);
        handleFace = face;
        if (face != null) {
            int radius = Math.round(handleRadiusPx);
            face.setBounds(-radius, -radius, radius, radius);
        }
    }

    /** Releases plans, style references, and hardware glyph display lists. */
    public void clearLinePlans() {
        linePlans.clear();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && recordedGlyphTiles != null) {
            ((RecordedGlyphTiles) recordedGlyphTiles).clear();
        }
    }

    public void setOrigin(int x, int y) {
        if (originX != x || originY != y) clearLinePlans();
        this.originX = x;
        this.originY = y;
    }

    /** Applies the guest's {@code DECSCUSR} shape; null restores the default bar. */
    public void setCursorStyle(TerminalScreenModel.CursorShape shape) {
        this.cursorShape = shape == null ? TerminalScreenModel.CursorShape.DEFAULT : shape;
    }

    /** Writes the pixel bounds of the configured cursor shape in unscrolled canvas coordinates. */
    public boolean cursorRect(LineModel model, int cursorOffset, Rect out) {
        if (model == null || textPaint == null) {
            out.setEmpty();
            return false;
        }
        int offset = Math.max(0, Math.min(cursorOffset, model.textLength));
        setCursorBounds(model, model.lineOfOffset(offset), offset);
        cursorBounds.roundOut(out);
        return !out.isEmpty();
    }

    /** Gap between the text origin and the command rail, and the rail thickness. */
    public void setRailGeometry(int gapPx, int widthPx) {
        this.railGapPx = gapPx;
        this.railWidthPx = widthPx;
    }

    /**
     * Sets the selection handle dimensions in view pixels. The stem rises above the
     * row bottom by its height and reaches down to the circle. A zero radius hides both handles.
     */
    public void setSelectionHandleGeometry(float radiusPx, float stemWidthPx, float stemHeightPx,
            float verticalGapPx) {
        handleRadiusPx = Math.max(0f, radiusPx);
        handleStemWidthPx = Math.max(0f, stemWidthPx);
        handleStemHeightPx = Math.max(0f, stemHeightPx);
        handleVerticalGapPx = Math.max(0f, verticalGapPx);
    }

    /**
     * Writes the handle center in unscrolled canvas coordinates. X is the selection
     * column boundary; Y is the owning row's bottom plus the handle gap and radius.
     * An exclusive end immediately after a newline belongs to the preceding row.
     * Returns false when the offset or renderer geometry is unavailable.
     */
    public boolean selectionHandleAnchor(LineModel model, int offset, boolean start, PointF out) {
        if (model == null || textPaint == null || !(handleRadiusPx > 0f)
                || offset < 0 || offset > model.textLength) {
            return false;
        }
        int row = model.lineOfOffset(start ? offset : Math.max(0, offset - 1));
        int column = TerminalSelectionGeometry.columnAtOffset(
                model.text, model.lineStart(row), model.lineEnd(row), offset);
        float rowBottom = originY + (row + 1) * rowHeightPx;
        out.set(originX + column * cellStepPx, rowBottom + handleVerticalGapPx + handleRadiusPx);
        return true;
    }

    public float cellStepPx() { return cellStepPx; }
    public int rowHeightPx() { return rowHeightPx; }
    public float ascentPx() { return ascentPx; }
    public int originXPx() { return originX; }
    public int originYPx() { return originY; }
    public float textSizePx() { return textSizePx; }

    /** Content height the canvas child must occupy so the ScrollView can scroll it. */
    public int contentHeightPx(int lineCount) {
        return originY * 2 + rowHeightPx * lineCount;
    }

    private float advanceOf(int codePoint) {
        if (codePoint < 128) {
            float cached = asciiAdvances[codePoint];
            if (cached == 0f) {
                cached = measurementPaint.measureText(String.valueOf((char) codePoint));
                asciiAdvances[codePoint] = cached;
            }
            return cached;
        }
        Integer key = codePoint;
        Float cached = codePointAdvances.get(key);
        if (cached == null) {
            cached = measurementPaint.measureText(new String(Character.toChars(codePoint)));
            // Bounded cache: pathological streams cannot grow it without limit.
            if (codePointAdvances.size() >= 512) codePointAdvances.clear();
            codePointAdvances.put(key, cached);
        }
        return cached;
    }

    /**
     * Per-cell advance inside a drawn run: the shaped glyph width plus the inter-cell
     * letter spacing the shaper inserts. Wide or solo cells never use this (they are
     * anchored individually), so the spacing term applies exactly once per cell.
     */
    private final AdvanceOracle measuredAdvance = codePoint -> advanceOf(codePoint) + letterSpacingPx;

    /** First and last (inclusive) rows intersecting the clip, clamped into the model. */
    static int[] visibleRowRange(int clipTop, int clipBottom, int originY, int rowHeightPx, int lineCount) {
        if (clipBottom <= clipTop || clipBottom <= originY || clipTop >= originY + rowHeightPx * lineCount)
            return new int[]{0, -1};
        int first = 0;
        if (clipTop > originY) first = (clipTop - originY) / rowHeightPx;
        // Exclusive clip bottom: a row starting exactly at the edge is not visible.
        int last = Math.min(lineCount - 1, (clipBottom - originY - 1) / rowHeightPx);
        first = Math.max(0, Math.min(first, lineCount - 1));
        last = Math.max(first, Math.min(last, lineCount - 1));
        return new int[]{first, last};
    }

    /**
     * Plans one line: same-style runs of grid-faithful half-width cells share one
     * anchored draw; wide or off-grid cells draw solo at their own slot. Backgrounds
     * group per effective color. Package-private and pure for tests.
     */
    static void planLine(LineModel model, int line, AdvanceOracle advance, float cellStep, LinePlan out) {
        planLine(model, line, advance, cellStep, null, out);
    }

    static void planLine(LineModel model, int line, AdvanceOracle advance, float cellStep,
            boolean[] precomputedAsciiFaithful, LinePlan out) {
        out.reset();
        out.row = line;
        int lineStart = model.lineStart(line);
        int lineEnd = model.lineEnd(line);
        if (lineStart >= lineEnd) return;
        if (tryPlanPrintableAsciiLine(model, lineStart, lineEnd, advance, cellStep,
                precomputedAsciiFaithful, out)) return;
        // The cell walk rides the shared geometry so the run/background grouping can
        // never drift from the selection and hit-test semantics.
        PlanWalker walker = new PlanWalker(model, advance, cellStep, out);
        TerminalSelectionGeometry.forEachCell(model.text, lineStart, lineEnd, walker);
        walker.finish();
    }

    /**
     * Fast path for pure printable ASCII lines (0x20..0x7E): every code unit is a single-column,
     * non-joining UAX #29 grapheme, so we walk spans linearly without allocating a grapheme scanner
     * or binary-searching styles per character.
     */
    private static boolean tryPlanPrintableAsciiLine(LineModel model, int lineStart, int lineEnd,
            AdvanceOracle advance, float cellStep, boolean[] precomputedAsciiFaithful, LinePlan out) {
        String text = model.text;
        boolean allFaithful = precomputedAsciiFaithful != null;
        for (int i = lineStart; i < lineEnd; i++) {
            char ch = text.charAt(i);
            if (ch < 0x20 || ch >= 0x7F) return false;
            if (allFaithful && !precomputedAsciiFaithful[ch]) allFaithful = false;
        }
        if (model.spans.length == 0) return false;

        int spanIndex = model.spanIndexAt(lineStart);
        TerminalSpan style = model.spans[spanIndex];
        int spanEnd = model.spanStarts[spanIndex + 1];
        Integer firstBg = style.getEffectiveBackgroundColor();
        int styleBgArgb = firstBg == null ? 0 : firstBg;

        if (allFaithful && lineEnd <= spanEnd) {
            emitText(out, lineStart, lineEnd, 0, style, false);
            if (styleBgArgb != 0) emitBackground(out, 0, lineEnd - lineStart, styleBgArgb);
            return true;
        }

        TerminalSpan runStyle = null;
        int runStart = -1;
        int runEnd = -1;
        int runColumn = -1;
        int bgColumn = -1;
        int bgWidth = 0;
        int bgArgb = 0;
        float tolerance = cellStep * RUN_TOLERANCE;

        for (int i = lineStart, column = 0; i < lineEnd; i++, column++) {
            if (i >= spanEnd) {
                while (spanIndex + 1 < model.spans.length && i >= model.spanStarts[spanIndex + 1]) {
                    spanIndex++;
                }
                style = model.spans[spanIndex];
                spanEnd = model.spanStarts[spanIndex + 1];
                Integer nextBg = style.getEffectiveBackgroundColor();
                styleBgArgb = nextBg == null ? 0 : nextBg;
            }
            if (styleBgArgb != bgArgb) {
                if (bgColumn >= 0 && bgArgb != 0) emitBackground(out, bgColumn, bgWidth, bgArgb);
                bgColumn = column;
                bgArgb = styleBgArgb;
            }
            bgWidth = column + 1 - bgColumn;

            char ch = text.charAt(i);
            boolean faithful = precomputedAsciiFaithful != null
                    ? precomputedAsciiFaithful[ch]
                    : Math.abs(advance.advance(ch) - cellStep) <= tolerance;
            if (faithful) {
                if (runStart < 0 || runStyle != style) {
                    if (runStart >= 0) emitText(out, runStart, runEnd, runColumn, runStyle, false);
                    runStart = i;
                    runEnd = i + 1;
                    runColumn = column;
                    runStyle = style;
                } else {
                    runEnd = i + 1;
                }
            } else {
                if (runStart >= 0) emitText(out, runStart, runEnd, runColumn, runStyle, false);
                emitText(out, i, i + 1, column, style, true);
                runStart = -1;
                runStyle = null;
            }
        }
        if (runStart >= 0) emitText(out, runStart, runEnd, runColumn, runStyle, false);
        if (bgColumn >= 0 && bgArgb != 0) emitBackground(out, bgColumn, bgWidth, bgArgb);
        return true;
    }

    /** Accumulates run/background state while the shared cell walk feeds cells in. */
    private static final class PlanWalker implements TerminalSelectionGeometry.CellVisitor {
        private final LineModel model;
        private final AdvanceOracle advance;
        private final float cellStep;
        private final LinePlan out;
        // Run state: a run is a streak of grid-faithful half-width cells sharing one style.
        private TerminalSpan runStyle;
        private int runStart = -1;
        private int runEnd = -1;
        private int runColumn = -1;
        // Background state: a streak of cells sharing one effective background color.
        private int bgColumn = -1;
        private int bgWidth = 0;
        private int bgArgb = 0;

        PlanWalker(LineModel model, AdvanceOracle advance, float cellStep, LinePlan out) {
            this.model = model;
            this.advance = advance;
            this.cellStep = cellStep;
            this.out = out;
        }

        void finish() {
            if (runStart >= 0) emitText(out, runStart, runEnd, runColumn, runStyle, false);
            if (bgColumn >= 0 && bgArgb != 0) emitBackground(out, bgColumn, bgWidth, bgArgb);
        }

        @Override public void cell(int column, int cellStart, int cellEnd, int width) {
            TerminalSpan style = model.styleAt(cellStart);
            Integer background = style.getEffectiveBackgroundColor();
            int argb = background == null ? 0 : background;
            if (argb != bgArgb) {
                if (bgColumn >= 0 && bgArgb != 0) emitBackground(out, bgColumn, bgWidth, bgArgb);
                bgColumn = column;
                bgArgb = argb;
            }
            bgWidth = column + width - bgColumn;

            boolean faithful = width == 1;
            if (faithful) {
                float step = advance.advance(model.text.codePointAt(cellStart));
                faithful = Math.abs(step - cellStep) <= cellStep * RUN_TOLERANCE;
            }
            if (faithful) {
                if (runStart < 0 || runStyle != style) {
                    if (runStart >= 0) emitText(out, runStart, runEnd, runColumn, runStyle, false);
                    runStart = cellStart;
                    runEnd = cellEnd;
                    runColumn = column;
                    runStyle = style;
                } else {
                    runEnd = cellEnd;
                }
            } else {
                if (runStart >= 0) emitText(out, runStart, runEnd, runColumn, runStyle, false);
                emitText(out, cellStart, cellEnd, column, style, true);
                runStart = -1;
                runStyle = null;
            }
        }
    }

    private static void emitText(LinePlan out, int start, int end, int column, TerminalSpan style, boolean solo) {
        if (out.textOpCount >= out.opStart.length) {
            out.opStart = growInt(out.opStart);
            out.opEnd = growInt(out.opEnd);
            out.opColumn = growInt(out.opColumn);
            out.opSolo = growBool(out.opSolo);
            out.opStyle = growStyle(out.opStyle);
        }
        out.opStart[out.textOpCount] = start;
        out.opEnd[out.textOpCount] = end;
        out.opColumn[out.textOpCount] = column;
        out.opSolo[out.textOpCount] = solo;
        out.opStyle[out.textOpCount] = style;
        out.textOpCount++;
    }

    private static void emitBackground(LinePlan out, int column, int width, int argb) {
        if (out.bgRunCount >= out.bgColumn.length) {
            out.bgColumn = growInt(out.bgColumn);
            out.bgWidth = growInt(out.bgWidth);
            out.bgArgb = growInt(out.bgArgb);
        }
        out.bgColumn[out.bgRunCount] = column;
        out.bgWidth[out.bgRunCount] = width;
        out.bgArgb[out.bgRunCount] = argb;
        out.bgRunCount++;
    }

    private static int[] growInt(int[] array) {
        int[] result = new int[array.length * 2];
        System.arraycopy(array, 0, result, 0, array.length);
        return result;
    }

    private static boolean[] growBool(boolean[] array) {
        boolean[] result = new boolean[array.length * 2];
        System.arraycopy(array, 0, result, 0, array.length);
        return result;
    }

    private static TerminalSpan[] growStyle(TerminalSpan[] array) {
        TerminalSpan[] result = new TerminalSpan[array.length * 2];
        System.arraycopy(array, 0, result, 0, array.length);
        return result;
    }

    /**
     * Draws the visible window of {@code model}. The ScrollView translates the canvas
     * by the scroll offset, so clip bounds are already in content coordinates.
     */
    public void draw(Canvas canvas, LineModel model, int cursorOffset, boolean cursorShown,
            boolean selecting, int selectionStart, int selectionEnd,
            List<TerminalScreenModel.Snapshot.CommandRange> commandRanges) {
        if (drawClipRect == null) drawClipRect = new Rect();
        Rect clip = drawClipRect;
        lastDrawnRowCount = 0;
        if (!canvas.getClipBounds(clip)) return;
        int[] range = visibleRowRange(clip.top, clip.bottom, originY, rowHeightPx, model.lineCount);
        lastDrawnRowCount = range[1] - range[0] + 1;
        int from = Math.max(0, Math.min(selectionStart, model.textLength));
        int to = Math.max(0, Math.min(selectionEnd, model.textLength));
        boolean hasSelection = selecting && from < to;
        boolean showHandles = hasSelection
                && selectionHandleAnchor(model, from, true, startHandle)
                && selectionHandleAnchor(model, to, false, endHandle);
        if (range[0] > range[1] && !showHandles) return;

        if (range[0] <= range[1]) {
            int clampedCursor = Math.max(0, Math.min(cursorOffset, model.textLength));
            int cursorLine = cursorShown ? model.lineOfOffset(clampedCursor) : -1;
            boolean blockCursor = cursorShape == TerminalScreenModel.CursorShape.BLOCK;
            if (cursorLine >= range[0] && cursorLine <= range[1]) {
                setCursorBounds(model, cursorLine, clampedCursor);
            }
            int themeForeground = DraculaPalette.themedForeground();
            boolean hardwareAccelerated = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    && canvas.isHardwareAccelerated() && canvas.getWidth() > 0;
            linePlans.beginFrame(model, range[0], lastDrawnRowCount, themeForeground, !hardwareAccelerated);
            if (hardwareAccelerated && linePlans.reuseThisFrame) {
                RecordedGlyphTiles tiles = (RecordedGlyphTiles) recordedGlyphTiles;
                if (tiles == null) {
                    tiles = new RecordedGlyphTiles();
                    recordedGlyphTiles = tiles;
                }
                tiles.draw(canvas, this, model, range[0], range[1], canvas.getWidth(),
                        themeForeground, DraculaPalette.themedBackground(),
                        commandRanges, hasSelection, from, to, showHandles, clip,
                        cursorLine, blockCursor, clampedCursor);
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && recordedGlyphTiles != null) {
                    ((RecordedGlyphTiles) recordedGlyphTiles).clear();
                }
                int commandRangeIndex = firstCommandRangeAtOrAfter(commandRanges, range[0]);
                for (int row = range[0]; row <= range[1]; row++) {
                    int top = originY + row * rowHeightPx;
                    int bottom = top + rowHeightPx;
                    while (commandRangeIndex < commandRanges.size() &&
                            commandRanges.get(commandRangeIndex).endLineExclusive() <= row) {
                        commandRangeIndex++;
                    }
                    if (commandRangeIndex < commandRanges.size() && commandRanges.get(commandRangeIndex).startLine() <= row) {
                        float left = originX - railGapPx - railWidthPx;
                        canvas.drawRect(left, top, left + railWidthPx, bottom, railPaint);
                    }
                    LinePlan plan = linePlans.get(row, measuredAdvance, cellStepPx, asciiFaithful);
                    for (int i = 0; i < plan.bgRunCount; i++) {
                        fillPaint.setColor(plan.bgArgb[i]);
                        float left = originX + plan.bgColumn[i] * cellStepPx;
                        float right = left + plan.bgWidth[i] * cellStepPx;
                        canvas.drawRect(left, top, right, bottom, fillPaint);
                    }
                    if (hasSelection) {
                        drawSelectionBand(canvas, model, row, top, bottom, from, to);
                    }
                    if (showHandles) drawSelectionHandles(canvas, clip, top, bottom);
                    if (row == cursorLine && blockCursor) {
                        // Apply the wash below the original glyphs, preserving their foreground and emoji colors.
                        blockCursorPaint.setColor(blockCursorColorAt(model, row, clampedCursor));
                        canvas.drawRect(cursorBounds, blockCursorPaint);
                    }
                    drawTextRuns(canvas, model, plan, top - ascentPx);
                    if (row == cursorLine && !blockCursor) {
                        canvas.drawRect(cursorBounds, cursorPaint);
                    }
                }
            }
        }
        int contentBottom = originY + model.lineCount * rowHeightPx;
        if (showHandles && clip.bottom > contentBottom) {
            drawSelectionHandles(canvas, clip, contentBottom, clip.bottom);
        }
    }

    private void drawTextRuns(Canvas canvas, LineModel model, LinePlan plan, float baseline) {
        AsciiGlyphTables glyphTables = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                ? (AsciiGlyphTables) asciiGlyphTables : null;
        for (int i = 0; i < plan.textOpCount; i++) {
            TerminalSpan style = plan.opStyle[i];
            if (style == null) continue;
            int styleIndex = (style.isBold() ? 1 : 0) | (style.isItalic() ? 2 : 0);
            textPaint.setTypeface(styledTypefaces[styleIndex]);
            textPaint.setColor(style.getEffectiveForegroundColor());
            boolean underline = style.isUnderline();
            textPaint.setUnderlineText(underline);
            int start = plan.opStart[i];
            int end = plan.opEnd[i];
            int count = end - start;
            char[] chars = count <= textRunBuffer.length ? textRunBuffer : new char[count];
            model.text.getChars(start, end, chars, 0);
            float x = originX + plan.opColumn[i] * cellStepPx;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !underline && glyphTables != null
                    && glyphTables.tryDrawAscii(canvas, styleIndex, chars, count, x, baseline,
                            cellStepPx, textPaint, glyphIdBuffer, glyphPosBuffer)) {
                continue;
            }
            canvas.drawText(chars, 0, count, x, baseline, textPaint);
        }
    }

    /**
     * Lazily pre-shapes printable ASCII (0x21..0x7E) per style on API 31+ so cold monospace
     * runs render via {@link Canvas#drawGlyphs} without per-line ICU BiDi, Minikin layout-cache
     * hashing, or HarfBuzz shaping while preserving exact shaped glyph X/Y offsets (including
     * non-zero letterSpacing).
     */
    @RequiresApi(Build.VERSION_CODES.S)
    private static final class AsciiGlyphTables {
        private final Typeface[] styledTypefaces;
        private final TextPaint probePaint;
        private final boolean[] attempted = new boolean[4];
        private final Font[] fonts = new Font[4];
        private final int[][] glyphIds = new int[4][];
        private final float[][] glyphOffsetX = new float[4][];
        private final float[][] glyphOffsetY = new float[4][];

        AsciiGlyphTables(Typeface[] styledTypefaces, TextPaint basePaint) {
            this.styledTypefaces = Arrays.copyOf(styledTypefaces, styledTypefaces.length);
            this.probePaint = new TextPaint(basePaint);
            this.probePaint.setUnderlineText(false);
        }

        private void ensureStyle(int styleIndex) {
            if (attempted[styleIndex]) return;
            attempted[styleIndex] = true;
            Typeface tf = styledTypefaces[styleIndex];
            if (tf == null) return;
            probePaint.setTypeface(tf);
            char[] single = new char[1];
            try {
                Font commonFont = null;
                int[] ids = new int[128];
                float[] xOff = new float[128];
                float[] yOff = new float[128];
                for (int ch = 0x21; ch < 0x7F; ch++) {
                    single[0] = (char) ch;
                    PositionedGlyphs shaped = TextRunShaper.shapeTextRun(
                            single, 0, 1, 0, 1, 0f, 0f, false, probePaint);
                    if (shaped.glyphCount() != 1) return;
                    Font font = shaped.getFont(0);
                    int glyphId = shaped.getGlyphId(0);
                    if (font == null || glyphId == 0) return;
                    if (commonFont == null) commonFont = font;
                    else if (!commonFont.equals(font)) return;
                    ids[ch] = glyphId;
                    xOff[ch] = shaped.getGlyphX(0);
                    yOff[ch] = shaped.getGlyphY(0);
                }
                if (commonFont == null) return;
                boolean wantBold = (styleIndex & 1) != 0;
                boolean wantItalic = (styleIndex & 2) != 0;
                FontStyle fs = commonFont.getStyle();
                boolean boldMatches = !wantBold || fs.getWeight() >= FontStyle.FONT_WEIGHT_BOLD;
                boolean italicMatches = !wantItalic || fs.getSlant() != FontStyle.FONT_SLANT_UPRIGHT;
                if (boldMatches && italicMatches) {
                    fonts[styleIndex] = commonFont;
                    glyphIds[styleIndex] = ids;
                    glyphOffsetX[styleIndex] = xOff;
                    glyphOffsetY[styleIndex] = yOff;
                }
            } catch (RuntimeException | LinkageError ignored) {
                // Fall back to Canvas.drawText if the host runtime lacks TextRunShaper support.
            }
        }

        boolean tryDrawAscii(Canvas canvas, int styleIndex, char[] chars, int count,
                float x, float baseline, float cellStepPx, TextPaint paint,
                int[] idScratch, float[] posScratch) {
            if (!attempted[styleIndex]) ensureStyle(styleIndex);
            Font font = fonts[styleIndex];
            int[] table = glyphIds[styleIndex];
            if (font == null || table == null) return false;
            float[] xOff = glyphOffsetX[styleIndex];
            float[] yOff = glyphOffsetY[styleIndex];
            int[] ids = count <= idScratch.length ? idScratch : new int[count];
            float[] pos = (count * 2) <= posScratch.length ? posScratch : new float[count * 2];
            int emitted = 0;
            for (int i = 0; i < count; i++) {
                char ch = chars[i];
                if (ch == ' ') continue;
                if (ch < 0x21 || ch >= 0x7F) return false;
                ids[emitted] = table[ch];
                int p = emitted * 2;
                pos[p] = x + i * cellStepPx + xOff[ch];
                pos[p + 1] = baseline + yOff[ch];
                emitted++;
            }
            if (emitted > 0) {
                canvas.drawGlyphs(ids, 0, pos, 0, emitted, font, paint);
            }
            return true;
        }
    }

    /**
     * Batches static-scroll glyphs into 4-row hardware {@link RenderNode} tiles across up to
     * 2,048 rows so a 48-row viewport replays only 12-13 display lists, cold frames stay small,
     * and eviction/clear immediately discards native display lists.
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    private static final class RecordedGlyphTiles {
        private static final int TILE_SHIFT = 2;
        private static final int ROWS_PER_TILE = 1 << TILE_SHIFT;
        private static final int MAX_CACHED_TILES = 512;

        private static final class Tile {
            final int tileIndex;
            final RenderNode node;
            final int bgCount;
            final int[] bgRow;
            final int[] bgColumn;
            final int[] bgWidth;
            final int[] bgArgb;

            Tile(int tileIndex, RenderNode node, int bgCount,
                    int[] bgRow, int[] bgColumn, int[] bgWidth, int[] bgArgb) {
                this.tileIndex = tileIndex;
                this.node = node;
                this.bgCount = bgCount;
                this.bgRow = bgRow;
                this.bgColumn = bgColumn;
                this.bgWidth = bgWidth;
                this.bgArgb = bgArgb;
            }
        }

        private final Tile[] slots = new Tile[MAX_CACHED_TILES];
        private final LinePlan scratchPlan = new LinePlan();
        private boolean hasActiveTiles;
        private LineModel model;
        private int width;
        private int foreground;
        private int background;
        private int[] bgRowScratch = new int[16];
        private int[] bgColScratch = new int[16];
        private int[] bgWidthScratch = new int[16];
        private int[] bgArgbScratch = new int[16];

        void clear() {
            if (!hasActiveTiles && model == null) return;
            for (int i = 0; i < slots.length; i++) {
                Tile existing = slots[i];
                if (existing != null) {
                    if (existing.node != null) existing.node.discardDisplayList();
                    slots[i] = null;
                }
            }
            Arrays.fill(scratchPlan.opStyle, null);
            hasActiveTiles = false;
            model = null;
        }

        void draw(Canvas canvas, TerminalCanvasRenderer renderer, LineModel model,
                int firstRow, int lastRow, int width, int foreground, int background,
                List<TerminalScreenModel.Snapshot.CommandRange> commandRanges,
                boolean hasSelection, int selectionFrom, int selectionTo,
                boolean showHandles, Rect clip,
                int cursorLine, boolean blockCursor, int clampedCursor) {
            if (firstRow > lastRow || firstRow < 0) return;
            if (this.model != model || this.width != width
                    || this.foreground != foreground || this.background != background) {
                clear();
                this.model = model;
                this.width = width;
                this.foreground = foreground;
                this.background = background;
            }

            int firstTile = firstRow >>> TILE_SHIFT;
            int lastTile = lastRow >>> TILE_SHIFT;
            if (!commandRanges.isEmpty()) {
                int commandRangeIndex = firstCommandRangeAtOrAfter(commandRanges, firstRow);
                float left = renderer.originX - renderer.railGapPx - renderer.railWidthPx;
                for (int row = firstRow; row <= lastRow; row++) {
                    while (commandRangeIndex < commandRanges.size()
                            && commandRanges.get(commandRangeIndex).endLineExclusive() <= row) {
                        commandRangeIndex++;
                    }
                    if (commandRangeIndex < commandRanges.size()
                            && commandRanges.get(commandRangeIndex).startLine() <= row) {
                        int top = renderer.originY + row * renderer.rowHeightPx;
                        canvas.drawRect(left, top, left + renderer.railWidthPx,
                                top + renderer.rowHeightPx, renderer.railPaint);
                    }
                }
            }

            for (int tileIndex = firstTile; tileIndex <= lastTile; tileIndex++) {
                Tile tile = getOrRecord(tileIndex, renderer, model, width);
                if (tile.bgCount > 0) {
                    for (int i = 0; i < tile.bgCount; i++) {
                        int row = tile.bgRow[i];
                        if (row < firstRow || row > lastRow) continue;
                        int top = renderer.originY + row * renderer.rowHeightPx;
                        renderer.fillPaint.setColor(tile.bgArgb[i]);
                        float left = renderer.originX + tile.bgColumn[i] * renderer.cellStepPx;
                        float right = left + tile.bgWidth[i] * renderer.cellStepPx;
                        canvas.drawRect(left, top, right, top + renderer.rowHeightPx, renderer.fillPaint);
                    }
                }
            }

            if (hasSelection || showHandles) {
                for (int row = firstRow; row <= lastRow; row++) {
                    int top = renderer.originY + row * renderer.rowHeightPx;
                    int bottom = top + renderer.rowHeightPx;
                    if (hasSelection) {
                        renderer.drawSelectionBand(canvas, model, row, top, bottom, selectionFrom, selectionTo);
                    }
                    if (showHandles) renderer.drawSelectionHandles(canvas, clip, top, bottom);
                }
            }

            if (cursorLine >= firstRow && cursorLine <= lastRow && blockCursor) {
                renderer.blockCursorPaint.setColor(renderer.blockCursorColorAt(model, cursorLine, clampedCursor));
                canvas.drawRect(renderer.cursorBounds, renderer.blockCursorPaint);
            }

            for (int tileIndex = firstTile; tileIndex <= lastTile; tileIndex++) {
                Tile tile = slots[tileIndex & (MAX_CACHED_TILES - 1)];
                if (tile != null && tile.tileIndex == tileIndex && tile.node != null) {
                    canvas.drawRenderNode(tile.node);
                }
            }

            if (cursorLine >= firstRow && cursorLine <= lastRow && !blockCursor) {
                canvas.drawRect(renderer.cursorBounds, renderer.cursorPaint);
            }
        }

        private Tile getOrRecord(int tileIndex, TerminalCanvasRenderer renderer,
                LineModel model, int width) {
            int slot = tileIndex & (MAX_CACHED_TILES - 1);
            Tile existing = slots[slot];
            if (existing != null && existing.tileIndex == tileIndex
                    && (existing.node == null || existing.node.hasDisplayList())) {
                return existing;
            }
            if (existing != null && existing.node != null) {
                existing.node.discardDisplayList();
            }

            int startRow = tileIndex << TILE_SHIFT;
            int endRow = Math.min(model.lineCount, startRow + ROWS_PER_TILE);
            int tileTop = renderer.originY + startRow * renderer.rowHeightPx;
            int tileHeight = (endRow - startRow) * renderer.rowHeightPx;
            RenderNode node = new RenderNode("Terminal glyph tile");
            node.setPosition(0, tileTop, width, tileTop + tileHeight);
            // The parent viewport clips visible content while glyphs can overhang a row.
            node.setClipToBounds(false);

            int bgCount = 0;
            boolean hasGlyphs = false;
            Canvas recording = node.beginRecording();
            try {
                for (int row = startRow; row < endRow; row++) {
                    planLine(model, row, renderer.measuredAdvance, renderer.cellStepPx,
                            renderer.asciiFaithful, scratchPlan);
                    for (int i = 0; i < scratchPlan.bgRunCount; i++) {
                        if (bgCount >= bgRowScratch.length) {
                            bgRowScratch = growInt(bgRowScratch);
                            bgColScratch = growInt(bgColScratch);
                            bgWidthScratch = growInt(bgWidthScratch);
                            bgArgbScratch = growInt(bgArgbScratch);
                        }
                        bgRowScratch[bgCount] = row;
                        bgColScratch[bgCount] = scratchPlan.bgColumn[i];
                        bgWidthScratch[bgCount] = scratchPlan.bgWidth[i];
                        bgArgbScratch[bgCount] = scratchPlan.bgArgb[i];
                        bgCount++;
                    }
                    if (scratchPlan.textOpCount > 0) {
                        hasGlyphs = true;
                        float baseline = (row - startRow) * renderer.rowHeightPx - renderer.ascentPx;
                        renderer.drawTextRuns(recording, model, scratchPlan, baseline);
                    }
                }
            } finally {
                node.endRecording();
                Arrays.fill(scratchPlan.opStyle, null);
            }

            if (!hasGlyphs) {
                node.discardDisplayList();
                node = null;
            }
            Tile recorded = bgCount == 0
                    ? new Tile(tileIndex, node, 0, null, null, null, null)
                    : new Tile(tileIndex, node, bgCount,
                            Arrays.copyOf(bgRowScratch, bgCount),
                            Arrays.copyOf(bgColScratch, bgCount),
                            Arrays.copyOf(bgWidthScratch, bgCount),
                            Arrays.copyOf(bgArgbScratch, bgCount));
            slots[slot] = recorded;
            hasActiveTiles = true;
            return recorded;
        }
    }

    /** Paint each part of the handle after the row background and before its text. */
    private void drawSelectionHandles(Canvas canvas, Rect clip, int top, int bottom) {
        float stemExtent = handleRadiusPx + handleVerticalGapPx + Math.min(handleStemHeightPx, rowHeightPx);
        boolean drawStart = handleIntersectsRow(startHandle, stemExtent, top, bottom);
        boolean drawEnd = handleIntersectsRow(endHandle, stemExtent, top, bottom);
        if (!drawStart && !drawEnd) return;
        int saved = canvas.save();
        canvas.clipRect(clip.left, top, clip.right, bottom);
        if (drawStart) drawSelectionHandle(canvas, startHandle, stemExtent);
        if (drawEnd) drawSelectionHandle(canvas, endHandle, stemExtent);
        canvas.restoreToCount(saved);
    }

    private boolean handleIntersectsRow(PointF anchor, float stemExtent, int top, int bottom) {
        return anchor.y + handleRadiusPx > top && anchor.y - stemExtent < bottom;
    }

    private void drawSelectionHandle(Canvas canvas, PointF anchor, float stemExtent) {
        float halfWidth = handleStemWidthPx / 2f;
        canvas.drawRect(anchor.x - halfWidth, anchor.y - stemExtent,
                anchor.x + halfWidth, anchor.y, handlePaint);
        if (handleFace == null) {
            canvas.drawCircle(anchor.x, anchor.y, handleRadiusPx, handlePaint);
        } else {
            int checkpoint = canvas.save();
            canvas.translate(anchor.x, anchor.y);
            handleFace.draw(canvas);
            canvas.restoreToCount(checkpoint);
        }
    }

    private int blockCursorColorAt(LineModel model, int row, int offset) {
        TerminalSpan style = offset < model.lineEnd(row) ? model.styleAt(offset) : null;
        Integer cellBackground = style == null ? null : style.getEffectiveBackgroundColor();
        if (cellBackground == null || Color.alpha(cellBackground) == 0) return defaultBlockCursorColor;

        int background = cellBackground;
        if (Color.alpha(background) < 255) {
            int themedBackground = ColorUtils.setAlphaComponent(DraculaPalette.themedBackground(), 255);
            background = ColorUtils.compositeColors(background, themedBackground);
        }
        if (ColorUtils.calculateContrast(defaultBlockCursorColor, background) >= MIN_BLOCK_CURSOR_CONTRAST) {
            return defaultBlockCursorColor;
        }

        // Reverse video can paint the configured cursor color as the cell background.
        int alpha = Color.alpha(defaultBlockCursorColor);
        int foregroundTint = ColorUtils.setAlphaComponent(style.getEffectiveForegroundColor(), alpha);
        if (ColorUtils.calculateContrast(foregroundTint, background) >= MIN_BLOCK_CURSOR_CONTRAST) {
            return foregroundTint;
        }
        int darkTint = ColorUtils.setAlphaComponent(Color.BLACK, alpha);
        int lightTint = ColorUtils.setAlphaComponent(Color.WHITE, alpha);
        return ColorUtils.calculateContrast(darkTint, background) >= ColorUtils.calculateContrast(lightTint, background)
                ? darkTint : lightTint;
    }

    private void setCursorBounds(LineModel model, int row, int offset) {
        int lineStart = model.lineStart(row);
        int lineEnd = model.lineEnd(row);
        int column = TerminalSelectionGeometry.columnAtOffset(model.text, lineStart, lineEnd, offset);
        float left = originX + column * cellStepPx;
        float top = originY + row * rowHeightPx;
        float bottom = top + rowHeightPx;
        float barWidth = Math.max(2f, textSizePx / 10f);
        switch (cursorShape) {
            case BLOCK:
                int cells = TerminalSelectionGeometry.cellWidthAtOffset(model.text, lineStart, lineEnd, offset);
                cursorBounds.set(left, top, left + cells * cellStepPx, bottom);
                break;
            case UNDERLINE:
                int underlineCells = TerminalSelectionGeometry.cellWidthAtOffset(model.text, lineStart, lineEnd, offset);
                float thickness = Math.max(2f, rowHeightPx * 0.1f);
                cursorBounds.set(left, bottom - thickness, left + underlineCells * cellStepPx, bottom);
                break;
            case BAR:
            case DEFAULT:
            default:
                cursorBounds.set(left, top, left + barWidth, bottom);
                break;
        }
    }

    /** The transcript emits command ranges in display order, without overlap. */
    private static int firstCommandRangeAtOrAfter(List<TerminalScreenModel.Snapshot.CommandRange> ranges, int row) {
        int low = 0;
        int high = ranges.size();
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (ranges.get(mid).endLineExclusive() <= row) low = mid + 1;
            else high = mid;
        }
        return low;
    }

    /** Selection band for one row in cell-space; boundaries are cell starts by construction. */
    private void drawSelectionBand(Canvas canvas, LineModel model, int row, int top, int bottom,
            int selectionStart, int selectionEnd) {
        int rowStart = model.lineStarts[row];
        int rowEnd = model.lineEnd(row);
        int firstRow = model.lineOfOffset(selectionStart);
        int lastRow = model.lineOfOffset(Math.max(selectionStart, selectionEnd - 1));
        if (row < firstRow || row > lastRow) return;
        int startColumn = row == firstRow
                ? TerminalSelectionGeometry.columnAtOffset(model.text, rowStart, rowEnd, selectionStart) : 0;
        int endColumn = row == lastRow
                ? TerminalSelectionGeometry.columnAtOffset(model.text, rowStart, rowEnd, selectionEnd)
                : model.lineColumns(row);
        if (endColumn <= startColumn) return;
        float left = originX + startColumn * cellStepPx;
        float right = originX + endColumn * cellStepPx;
        canvas.drawRect(left, top, right, bottom, selectionPaint);
    }
}
