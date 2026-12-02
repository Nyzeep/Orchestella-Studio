package io.github.nyzeep.orchestella;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.TextPaint;

import androidx.core.graphics.ColorUtils;

import io.github.nyzeep.orchestella.terminal.TerminalGraphemeLayout;
import io.github.nyzeep.orchestella.ui.theme.ThemeColors;

/** Paints the IME's transient preedit using the active renderer's cursor geometry. */
final class TerminalCompositionOverlay {
    private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint backgroundPaint = new Paint();
    private String text = "";
    private int cursorOffset;

    boolean update(String next, int cursor) {
        if (text.equals(next) && cursorOffset == cursor) return false;
        text = next;
        cursorOffset = cursor;
        return true;
    }

    boolean isEmpty() {
        return text.isEmpty();
    }

    void draw(Canvas canvas, TextPaint style, float anchorX, float rowTop, float baseline,
            float rowHeight, float left, float right, float viewportTop, float viewportBottom,
            int foreground, int background) {
        if (isEmpty() || rowHeight <= 0 || right <= left
                || rowTop + rowHeight <= viewportTop || rowTop >= viewportBottom) return;
        int surface = ColorUtils.blendARGB(background, foreground, 0.15f);
        textPaint.set(style);
        textPaint.setColor(ThemeColors.INSTANCE.readable(foreground, surface, 4.5));
        textPaint.setUnderlineText(true);
        backgroundPaint.setColor(surface);

        int saved = canvas.save();
        canvas.clipRect(left, viewportTop, right, viewportBottom);
        int start = 0;
        float x = Math.max(left, Math.min(anchorX, right - 1f));
        while (start < text.length() && rowTop < viewportBottom) {
            boolean canWrap = rowTop + rowHeight * 2 <= viewportBottom;
            int end = fittingEnd(start, right - x);
            if (end == start && (!canWrap || x == left)) {
                // Clip an oversized cluster on a full row or when no more rows are visible.
                end = TerminalGraphemeLayout.clusterEnd(text, start, text.length());
                x = Math.max(left, Math.min(x, right - textPaint.measureText(text, start, end)));
            }
            if (end > start) {
                float edge = x + Math.max(1f, textPaint.measureText(text, start, end));
                canvas.drawRect(x, rowTop, edge, rowTop + rowHeight, backgroundPaint);
                canvas.drawText(text, start, end, x, baseline, textPaint);
                boolean lastSegment = end == text.length() || !canWrap;
                if (cursorOffset >= start && (cursorOffset < end || cursorOffset == end && lastSegment)) {
                    float caret = Math.min(edge - 1f, x + textPaint.measureText(text, start, cursorOffset));
                    canvas.drawRect(caret, rowTop, caret + 1f, rowTop + rowHeight, textPaint);
                }
                start = end;
            }
            if (!canWrap) break;
            x = left;
            rowTop += rowHeight;
            baseline += rowHeight;
        }
        canvas.restoreToCount(saved);
    }

    /** Admits only complete grapheme clusters at the right edge. */
    private int fittingEnd(int start, float availableWidth) {
        int measuredEnd = start + textPaint.breakText(text, start, text.length(), true, availableWidth, null);
        if (measuredEnd == text.length()) return measuredEnd;
        int end = start;
        while (end < measuredEnd) {
            int next = TerminalGraphemeLayout.clusterEnd(text, end, text.length());
            if (next > measuredEnd) break;
            end = next;
        }
        return end;
    }
}
