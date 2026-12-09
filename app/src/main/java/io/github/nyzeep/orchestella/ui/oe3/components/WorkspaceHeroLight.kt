package io.github.nyzeep.orchestella.ui.oe3.components

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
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

/**
 * Subtle directional optical rim for Precision Optical Workbench surfaces.
 *
 * Drawn strictly in the draw phase over a clipped shape (zero static elevation
 * shadows, zero outline modifiers) so content planes read with crisp studio
 * definition across dark, pure-black OLED, and porcelain light palettes.
 */
internal fun Modifier.oe3OpticalSurfaceRim(
    shape: Shape,
    isDark: Boolean,
    pureBlack: Boolean = false,
    emphasized: Boolean = false,
): Modifier = drawWithCache {
    val outline = shape.createOutline(size, layoutDirection, this)
    val topAlpha = when {
        !isDark -> if (emphasized) 0.85f else 0.72f
        pureBlack -> if (emphasized) 0.16f else 0.12f
        else -> if (emphasized) 0.18f else 0.11f
    }
    val bottomAlpha = when {
        !isDark -> if (emphasized) 0.11f else 0.08f
        pureBlack -> if (emphasized) 0.06f else 0.04f
        else -> if (emphasized) 0.22f else 0.16f
    }
    val brush = Brush.linearGradient(
        0f to Color.White.copy(alpha = topAlpha),
        0.48f to Color.Transparent,
        1f to Color.Black.copy(alpha = bottomAlpha),
        start = Offset.Zero,
        end = Offset(size.width, size.height),
    )
    // Clipped container retains the inner half, giving a crisp 1dp optical bevel.
    val bevel = Stroke(width = 2.dp.toPx())
    onDrawWithContent {
        drawContent()
        drawOutline(outline = outline, brush = brush, style = bevel)
    }
}
