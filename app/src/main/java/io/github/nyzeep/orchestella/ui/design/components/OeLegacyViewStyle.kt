package io.github.nyzeep.orchestella.ui.design.components

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.widget.Button
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.annotation.DimenRes
import androidx.core.content.res.ResourcesCompat
import androidx.core.widget.TextViewCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.shape.CornerFamily
import io.github.nyzeep.orchestella.R
import io.github.nyzeep.orchestella.ui.design.tokens.OeType
import io.github.nyzeep.orchestella.ui.design.tokens.OeTypeRole
import io.github.nyzeep.orchestella.ui.theme.ThemeApplier
import io.github.nyzeep.orchestella.ui.theme.ThemeColors
import kotlin.math.roundToInt

/** Applies the design system's typography and action geometry to programmatic Android Views. */
object OeLegacyViewStyle {

    enum class ButtonSize(@DimenRes internal val inset: Int, @DimenRes internal val radius: Int) {
        STANDARD(R.dimen.oe_btn_visual_inset, R.dimen.oe_btn_pill_radius),
        COMPACT(R.dimen.oe_btn_section_visual_inset, R.dimen.oe_corner_md),
        TERMINAL(R.dimen.oe_btn_section_visual_inset, R.dimen.oe_btn_compact_pill_radius),
    }

    /**
     * W1-06: the one monospace face for legacy Views — JetBrains Mono NL via the
     * font-family XML, so [Typeface.create] resolves a real shipped weight
     * instead of synthesizing fake bold. Falls back to the platform monospace
     * when resources cannot load (unit-test environments, R not resolvable).
     */
    @JvmStatic
    @JvmOverloads
    fun monoTypeface(context: Context, style: Int = Typeface.NORMAL): Typeface {
        return try {
            val family = ResourcesCompat.getFont(context, R.font.jetbrains_mono)
            when {
                family == null -> Typeface.MONOSPACE
                style == Typeface.NORMAL -> family
                else -> Typeface.create(family, style)
            }
        } catch (error: RuntimeException) {
            // Resource load failure (e.g. NotFoundException) must never break
            // view construction; the platform monospace keeps terminal cell
            // indexing correct. Byte-level drift is pinned by the notice test,
            // so anything thrown here is an environment problem, not a
            // shipped-asset one; Errors (OOM etc.) must still propagate.
            Typeface.MONOSPACE
        }
    }

    @JvmStatic
    fun text(view: TextView, role: OeTypeRole) {
        val spec = OeType.spec(role)
        val metrics = view.resources.displayMetrics
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, spec.sizeSp)
        TextViewCompat.setLineHeight(
            view,
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, spec.lineHeightSp, metrics).roundToInt(),
        )
        val family = if (role == OeTypeRole.Mono) monoTypeface(view.context) else Typeface.SANS_SERIF
        view.typeface = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Typeface.create(family, spec.weight.weight, false)
        } else {
            Typeface.create(family, if (spec.weight.weight >= 600) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    @JvmStatic
    @JvmOverloads
    fun action(view: TextView, size: ButtonSize = ButtonSize.STANDARD) {
        text(view, OeTypeRole.BodyStrong)
        view.setAllCaps(false)
        view.gravity = Gravity.CENTER
        view.includeFontPadding = false
        val resources = view.resources
        val minTarget = resources.getDimensionPixelSize(R.dimen.oe_btn_h_secondary)
        val inset = resources.getDimensionPixelSize(size.inset)
        view.minHeight = minTarget
        view.minWidth = minTarget
        view.minimumHeight = minTarget
        view.minimumWidth = minTarget

        when (view) {
            is MaterialButton -> {
                view.iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
                view.insetTop = inset
                view.insetBottom = inset
                val radius = resources.getDimensionPixelSize(size.radius)
                view.cornerRadius = radius
                view.shapeAppearanceModel = view.shapeAppearanceModel.toBuilder()
                    .setAllCorners(CornerFamily.ROUNDED, radius.toFloat())
                    .build()
            }
            is Button -> {
                val fill = MaterialColors.getColor(view, com.google.android.material.R.attr.colorPrimary, Color.DKGRAY)
                paintNativeButton(view, size, fill, ThemeColors.onColor(fill), Color.TRANSPARENT)
            }
        }
        val padding = resources.getDimensionPixelSize(R.dimen.oe_space_sm)
        view.setPaddingRelative(padding, inset, padding, inset)
    }

    /** Updates a platform button with an opaque surface and caller-managed theme colors. */
    @JvmStatic
    @JvmOverloads
    fun nativeButtonColors(
        view: Button,
        size: ButtonSize,
        @ColorInt fill: Int,
        @ColorInt foreground: Int,
        @ColorInt stroke: Int = Color.TRANSPARENT,
    ) {
        ThemeApplier.setRole(view, ThemeApplier.Role.PRESERVE)
        paintNativeButton(view, size, fill, foreground, stroke)
    }

    /** A quiet 36dp face inside the existing 48dp terminal action target. */
    @JvmStatic
    @JvmOverloads
    fun terminalAction(
        view: Button,
        chrome: TerminalChrome,
        @ColorInt fill: Int,
        @ColorInt ink: Int,
        icon: Int = 0,
        size: ButtonSize = ButtonSize.TERMINAL,
    ) {
        ThemeApplier.setRole(view, ThemeApplier.Role.PRESERVE)
        paintNativeButton(view, size, fill, ink, Color.TRANSPARENT, chrome)
        if (icon == 0) return
        val mark = view.context.getDrawable(icon)?.mutate() ?: return
        val iconSize = view.resources.getDimensionPixelSize(R.dimen.oe_btn_icon)
        mark.setBounds(0, 0, iconSize, iconSize)
        mark.setTintList(view.textColors)
        view.compoundDrawablePadding = view.resources.getDimensionPixelSize(R.dimen.oe_space_xs)
        view.setCompoundDrawablesRelative(mark, null, null, null)
    }

    private fun paintNativeButton(
        view: Button, size: ButtonSize, fill: Int, foreground: Int, stroke: Int, chrome: TerminalChrome? = null,
    ) {
        val normalInk = ThemeColors.readable(foreground, fill)
        val activeFill = ThemeColors.pressedFill(fill, normalInk)
        val activeInk = ThemeColors.readable(normalInk, activeFill)
        val disabledInk = ThemeColors.readable(ThemeColors.blend(normalInk, fill, 0.38f), fill)
        val states = arrayOf(
            intArrayOf(-android.R.attr.state_enabled),
            intArrayOf(android.R.attr.state_pressed),
            intArrayOf(android.R.attr.state_focused),
            intArrayOf(),
        )
        val resources = view.resources
        val radius = chrome?.radiusPx ?: resources.getDimension(size.radius)
        val face = if (chrome?.isGlass == true) StateListDrawable().apply {
            addState(states[1], chrome.surface(activeFill, radius, activeInk).apply { setStroke(0, Color.TRANSPARENT) })
            addState(states[2], chrome.surface(activeFill, radius, activeInk).apply {
                setStroke(resources.getDimensionPixelSize(R.dimen.oe_stroke_hairline), activeInk)
            })
            addState(states[3], chrome.surface(fill, radius, normalInk).apply { setStroke(0, Color.TRANSPARENT) })
        } else GradientDrawable().apply {
            cornerRadius = radius
            setColor(ColorStateList(states, intArrayOf(fill, activeFill, activeFill, fill)))
            if (chrome != null) {
                val outline = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
                    intArrayOf(normalInk, Color.TRANSPARENT),
                )
                setStroke(resources.getDimensionPixelSize(R.dimen.oe_stroke_hairline), outline)
            } else if (Color.alpha(stroke) > 0) {
                setStroke(resources.getDimensionPixelSize(R.dimen.oe_stroke_hairline), stroke)
            }
        }
        val inset = resources.getDimensionPixelSize(size.inset)
        val paddingStart = view.paddingStart
        val paddingTop = view.paddingTop
        val paddingEnd = view.paddingEnd
        val paddingBottom = view.paddingBottom
        view.stateListAnimator = null
        view.backgroundTintList = null
        view.background = InsetDrawable(face, 0, inset, 0, inset)
        view.setPaddingRelative(paddingStart, paddingTop, paddingEnd, paddingBottom)
        view.setTextColor(ColorStateList(states, intArrayOf(disabledInk, activeInk, activeInk, normalInk)))
    }
}
