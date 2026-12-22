package io.github.nyzeep.orchestella;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;
import androidx.core.graphics.ColorUtils;
import com.google.android.material.button.MaterialButton;
import io.github.nyzeep.orchestella.ui.design.tokens.OeMotion;
import io.github.nyzeep.orchestella.ui.theme.ThemeApplier;
import io.github.nyzeep.orchestella.ui.theme.ThemeStore;

/** One sliding highlight for the desktop tools. Never samples the guest surface. */
final class DesktopActionRail extends LinearLayout {
    private final GradientDrawable highlight = new GradientDrawable();
    private final int ink;
    private final int radius;
    private final int fill;
    private final int accent;
    private final int gutter;
    private int active = -1;
    private float position = -1;
    private boolean solid;
    private ValueAnimator motion;

    DesktopActionRail(Context context, boolean useSolid) {
        super(context);
        var store = new ThemeStore(context);
        var palette = store.resolve(context);
        fill = palette.getSurface();
        ink = palette.getText();
        accent = palette.getPrimary();
        radius = dp(Math.min(22, store.surfaceCornerRadiusDp()));
        gutter = dp(3);
        setOrientation(VERTICAL);
        setBaselineAligned(false);
        setWillNotDraw(false);
        ThemeApplier.setRole(this, ThemeApplier.Role.PRESERVE);
        material(useSolid);
    }

    void material(boolean useSolid) {
        solid = useSolid;
        int tint = ColorUtils.blendARGB(fill, accent, solid ? .19f : .28f);
        highlight.setCornerRadius(radius);
        highlight.setOrientation(GradientDrawable.Orientation.TL_BR);
        highlight.setColors(solid ? new int[]{tint, tint} : new int[]{
                ColorUtils.blendARGB(tint, Color.WHITE, .17f),
                tint, ColorUtils.blendARGB(tint, accent, .1f)});
        highlight.setStroke(Math.max(1, dp(1)), ColorUtils.blendARGB(tint, accent, .62f));
        if (solid) stopMotion();
        invalidate();
    }

    void style(MaterialButton item) {
        ThemeApplier.setRole(item, ThemeApplier.Role.PRESERVE);
        item.setBackgroundTintList(ColorStateList.valueOf(Color.TRANSPARENT));
        item.setStrokeWidth(0);
        item.setStateListAnimator(null);
        item.setElevation(0);
        item.setCornerRadius(radius);
        item.setTextColor(new ColorStateList(new int[][]{
                new int[]{-android.R.attr.state_enabled}, new int[0]},
                new int[]{ColorUtils.blendARGB(fill, ink, .48f), ink}));
        item.setRippleColor(ColorStateList.valueOf(ColorUtils.setAlphaComponent(accent, 50)));
        item.setGravity(Gravity.CENTER);
        item.setInsetTop(0);
        item.setInsetBottom(0);
        item.setPaddingRelative(gutter, 0, gutter, 0);
        item.setMinWidth(0);
        item.setMinimumWidth(0);
        item.setTextSize(13);
        item.setMaxLines(2);
        item.setAllCaps(false);
        item.setOnFocusChangeListener((v, focus) -> { if (focus) focusItem(v); });
        int height = Math.max(dp(48), item.getLineHeight() * 2 + dp(8));
        item.setLayoutParams(new LayoutParams(LayoutParams.MATCH_PARENT, height));
    }

    int viewportHeight(int available) {
        if (getChildCount() == 0) return available;
        int row = getChildAt(0).getLayoutParams().height;
        if (row <= 0 || available < row) return available;
        return Math.min(getChildCount(), available / row) * row;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void stopMotion() {
        if (motion != null) motion.cancel();
        motion = null;
        if (active >= 0 && active < getChildCount()) position = getChildAt(active).getTop();
    }

    void focusItem(View item) {
        int next = indexOfChild(item);
        if (next < 0 || next == active || !item.isEnabled()) return;
        if (motion != null) motion.cancel();
        active = next;
        float end = item.getTop();
        if (solid || position < 0 || !ValueAnimator.areAnimatorsEnabled() || !isShown()) {
            position = end;
            invalidate();
            return;
        }
        motion = ValueAnimator.ofFloat(position, end);
        motion.setDuration(OeMotion.DURATION_MICRO_MS);
        motion.addUpdateListener(value -> {
            position = (float) value.getAnimatedValue();
            invalidate();
        });
        motion.start();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        // The ScrollView still owns vertical drags. Only a normal click invokes a tool.
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
            for (int i = 0; i < getChildCount(); i++) {
                View item = getChildAt(i);
                if (item.getVisibility() == VISIBLE && event.getY() >= item.getTop()
                        && event.getY() < item.getBottom()) {
                    focusItem(item);
                    break;
                }
            }
        }
        return super.dispatchTouchEvent(event);
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        if (active < 0 && getChildCount() > 0) active = 0;
        if (changed || position < 0) stopMotion();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (active < 0 || active >= getChildCount() || position < 0) return;
        View item = getChildAt(active);
        if (!item.isEnabled() || item.getVisibility() != VISIBLE) return;
        int top = Math.round(position);
        highlight.setBounds(gutter, top + gutter, getWidth() - gutter, top + item.getHeight() - gutter);
        highlight.draw(canvas);
    }

    @Override protected void onDetachedFromWindow() {
        stopMotion();
        super.onDetachedFromWindow();
    }
}
