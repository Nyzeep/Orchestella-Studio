package io.github.nyzeep.orchestella.ui.design.components

import android.app.ActivityManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.PowerManager
import android.provider.Settings
import androidx.core.graphics.ColorUtils
import io.github.nyzeep.orchestella.R
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3ColorTokens
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Colors
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Glass
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3GlassLevel
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3GlassTokens
import io.github.nyzeep.orchestella.ui.theme.AppTheme
import io.github.nyzeep.orchestella.ui.theme.SurfaceOpacity
import io.github.nyzeep.orchestella.ui.theme.ThemeColors
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import kotlin.math.roundToInt

/**
 * Snapshot shared by the native terminal controls. Never capture live shell/IME
 * pixels: use the existing glass fallback tint and rim, not a second Flutter
 * engine or a blur pass on every terminal frame.
 */
class TerminalChrome private constructor(
    val colors: Oe3ColorTokens,
    private val glass: Oe3GlassTokens,
    private val rim: Int,
    private val strokePx: Int,
    val opacity: Int,
    val radiusPx: Float,
    val handleColor: Int,
    val selectionColor: Int,
) {
    val isGlass: Boolean get() = glass.level != Oe3GlassLevel.None

    /** Preserve contrast even when an arbitrary wallpaper is behind a button. */
    fun surface(fill: Int, radius: Float, ink: Int): GradientDrawable {
        if (!isGlass) return GradientDrawable().apply {
            cornerRadius = radius
            setColor(fill)
        }
        val depth = 1f - glass.tintAlpha
        val alpha = minOf(Color.alpha(glass.fallbackTint), opacity * 255 / 100)
        val worstBackdrop = if (ThemeColors.onColor(ink) == Color.BLACK) Color.WHITE else Color.BLACK
        fun stop(tint: Int, mix: Float): Int {
            val tone = ThemeColors.blend(fill, tint, mix) or Color.BLACK
            val translucent = ColorUtils.setAlphaComponent(tone, alpha)
            return when {
                ThemeColors.contrast(ink, ColorUtils.compositeColors(translucent, worstBackdrop)) >= 4.5 -> translucent
                ThemeColors.contrast(ink, tone) >= 4.5 -> tone
                else -> fill or Color.BLACK
            }
        }
        return GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(stop(Color.WHITE, depth * 0.28f), stop(glass.tint, depth * 0.12f), stop(Color.BLACK, depth * 0.14f)),
        ).apply {
            cornerRadius = radius
            setStroke(strokePx, rim)
        }
    }

    companion object {
        @JvmStatic
        @JvmOverloads
        fun resolve(context: Context, theme: AppTheme, store: ThemeStore = ThemeStore(context)): TerminalChrome {
            val constrained = context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true ||
                context.getSystemService(ActivityManager::class.java)?.isLowRamDevice == true ||
                try {
                    Settings.Secure.getInt(context.contentResolver, "high_text_contrast_enabled", 0) == 1
                } catch (_: SecurityException) {
                    true
                }
            val mode = store.uiGlassMode()
            val preference = store.uiGlassLevelKeyOrNull()
            val level = when {
                constrained || mode == "off" -> Oe3GlassLevel.None
                mode == "always" -> Oe3GlassLevel.Ultra
                preference == "none" || store.uiGlassDeviceCap() == "l0" -> Oe3GlassLevel.None
                preference == "standard" -> Oe3GlassLevel.Standard
                else -> Oe3GlassLevel.Ultra
            }
            val colors = Oe3Colors.resolve(theme, theme.isDark && store.uiPureBlack())
            val glass = Oe3Glass.resolve(colors.surfaceFloating, level)
            val rimAlpha = if (theme.isDark) Oe3Glass.DARK_RIM_HIGHLIGHT_ALPHA else Oe3Glass.LIGHT_RIM_HIGHLIGHT_ALPHA
            val handle = ThemeColors.readable(theme.accent, theme.terminalBackground, 3.0)
            return TerminalChrome(
                colors,
                glass,
                ColorUtils.setAlphaComponent(Color.WHITE, (rimAlpha * 255).roundToInt()),
                context.resources.getDimensionPixelSize(R.dimen.oe_stroke_hairline),
                if (level == Oe3GlassLevel.None) SurfaceOpacity.MAX_PERCENT else store.surfaceOpacityPercent(),
                store.surfaceCornerRadiusDp() * context.resources.displayMetrics.density,
                handle,
                ThemeColors.blend(theme.terminalBackground, handle, 0.35f),
            )
        }
    }
}
