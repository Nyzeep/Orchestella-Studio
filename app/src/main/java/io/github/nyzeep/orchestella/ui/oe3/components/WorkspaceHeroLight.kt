package io.github.nyzeep.orchestella.ui.oe3.components

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import io.github.nyzeep.orchestella.ui.theme.ThemeColors

/** Opaque content plane, not glass. Both normal and muted text must remain readable. */
internal fun workspaceHeroHighlight(surface: Int, primary: Int, title: Int, muted: Int, pureBlack: Boolean): Int {
    val tint = ThemeColors.blend(surface, primary, if (pureBlack) 0.10f else 0.20f)
    return if (ThemeColors.contrast(title, tint) >= 4.5 && ThemeColors.contrast(muted, tint) >= 4.5) tint else surface
}

/** A local light at the upper right, scaled to the card rather than the screen. */
internal fun Modifier.workspaceHeroLight(surface: Int, primary: Int, title: Int, muted: Int, pureBlack: Boolean) =
    drawWithCache {
        val highlight = workspaceHeroHighlight(surface, primary, title, muted, pureBlack)
        val light = Brush.radialGradient(
            colors = listOf(highlight.oe3Color(), surface.oe3Color()),
            center = Offset(size.width, 0f),
            radius = size.width.coerceAtLeast(1f),
        )
        onDrawBehind { drawRect(light) }
    }
