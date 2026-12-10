package io.github.nyzeep.orchestella.ui.oe3.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.nyzeep.orchestella.ui.design.tokens.OeMotion
import io.github.nyzeep.orchestella.ui.theme.ThemeColors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Opaque content plane, not glass. Both normal and muted text must remain readable. */
internal fun workspaceHeroHighlight(surface: Int, primary: Int, title: Int, muted: Int, pureBlack: Boolean): Int {
    val tint = ThemeColors.blend(surface, primary, if (pureBlack) 0.10f else 0.20f)
    return if (ThemeColors.contrast(title, tint) >= 4.5 && ThemeColors.contrast(muted, tint) >= 4.5) tint else surface
}

/** A local dual-zone light at the upper right + subtle micro-dot constellation inside the Hero card. */
internal fun Modifier.workspaceHeroLight(surface: Int, primary: Int, title: Int, muted: Int, pureBlack: Boolean) =
    drawWithCache {
        val highlight = workspaceHeroHighlight(surface, primary, title, muted, pureBlack)
        val light = Brush.radialGradient(
            colors = listOf(highlight.oe3Color(), surface.oe3Color()),
            center = Offset(size.width * 0.94f, size.height * 0.06f),
            radius = size.width.coerceAtLeast(1f) * 1.05f,
        )
        val step = 12.dp.toPx()
        val baseRadius = 1.05.dp.toPx()
        val accentDot = primary.oe3Color()
        val inkDot = title.oe3Color()
        val dotPeakAlpha = if (pureBlack) 0.16f else 0.22f
        onDrawBehind {
            drawRect(light)
            // Precision micro-dot telemetry constellation concentrated in the upper-right accent halo.
            val originX = size.width * 0.96f
            val originY = size.height * 0.08f
            val reach = (size.width * 0.68f).coerceAtLeast(1f)
            var y = step * 0.6f
            while (y < size.height * 0.72f) {
                var x = size.width * 0.30f
                while (x < size.width - step * 0.4f) {
                    val distNorm = hypot(x - originX, y - originY) / reach
                    if (distNorm < 1f) {
                        val falloff = (1f - distNorm) * (1f - distNorm)
                        val dotColor = lerp(inkDot, accentDot, (1f - distNorm).coerceIn(0f, 1f))
                        drawCircle(
                            color = dotColor.copy(alpha = dotPeakAlpha * falloff),
                            radius = baseRadius * (0.75f + 0.55f * falloff),
                            center = Offset(x, y),
                        )
                    }
                    x += step
                }
                y += step
            }
        }
    }

/**
 * Animated precision dot-matrix atmospheric backdrop for the Workstation page.
 *
 * Driven strictly in the Canvas draw phase over [OeMotion.GLOW_CYCLE_MS] (zero
 * recomposition per frame, zero offscreen blur or shader compilation). Collapses
 * to a crisp static constellation when [reducedMotion] is enabled.
 */
@Composable
internal fun rememberDotMatrixWavePhase(active: Boolean, reducedMotion: Boolean): State<Float> {
    if (!active || reducedMotion) {
        return rememberUpdatedState(0.36f)
    }
    return rememberInfiniteTransition(label = "oe3DotMatrixWave").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = OeMotion.GLOW_CYCLE_MS, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "oe3DotMatrixWavePhase",
    )
}

@Composable
internal fun Oe3DotMatrixBackdrop(
    primaryColor: Int,
    accentColor: Int,
    inkColor: Int,
    isDark: Boolean,
    pureBlack: Boolean,
    reducedMotion: Boolean,
    active: Boolean = true,
    ambientHalo: Boolean = true,
    topClearance: Dp = 0.dp,
    modifier: Modifier = Modifier,
) {
    val phase = rememberDotMatrixWavePhase(active = active, reducedMotion = reducedMotion)
    val primary = primaryColor.oe3Color()
    val accent = accentColor.oe3Color()
    val ink = inkColor.oe3Color()

    Canvas(modifier = modifier.fillMaxSize().clearAndSetSemantics {}) {
        val pitch = 18.dp.toPx()
        val baseRadius = 1.1.dp.toPx()
        val maxBoostRadius = 0.85.dp.toPx()
        val p = phase.value
        // Diagonal luminous wave sweeps cleanly from upper-left to lower-right.
        val waveCenter = -0.25f + p * 1.55f
        val baseAlpha = when {
            !isDark -> 0.11f
            pureBlack -> 0.10f
            else -> 0.13f
        }
        val crestBoost = when {
            !isDark -> 0.24f
            pureBlack -> 0.24f
            else -> 0.28f
        }
        // Soft atmospheric ambient glow behind top-right header & hero area.
        if (ambientHalo) {
            val haloAlpha = when {
                !isDark -> 0.10f
                pureBlack -> 0.08f
                else -> 0.14f
            }
            val breathe = 0.88f + 0.12f * cos((p * 2f * PI).toFloat())
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(primary.copy(alpha = haloAlpha * breathe), Color.Transparent),
                    center = Offset(size.width * 0.88f, size.height * 0.10f),
                    radius = size.width.coerceAtLeast(1f) * 0.95f,
                ),
                size = Size(size.width, size.height * 0.65f),
            )
        }

        val fieldHeight = size.height * 0.64f
        val startY = topClearance.toPx() + pitch * 0.5f
        val cols = (size.width / pitch).toInt()
        if (cols <= 0 || startY >= fieldHeight) return@Canvas

        var y = startY
        while (y <= fieldHeight) {
            val vNorm = (y / fieldHeight).coerceIn(0f, 1f)
            // Vertical mask: sharp in upper workbench zone, smoothly dissolving toward the bottom dock.
            val verticalMask = (1f - vNorm * vNorm).coerceIn(0f, 1f)
            if (verticalMask > 0.02f) {
                for (c in 0..cols) {
                    val x = pitch * 0.5f + c * pitch
                    val uNorm = (x / size.width.coerceAtLeast(1f)).coerceIn(0f, 1f)
                    // Diagonal projection for living wave band.
                    val diag = uNorm * 0.65f + vNorm * 0.35f
                    val delta = diag - waveCenter
                    val wave = exp((-delta * delta * 26f).toDouble()).toFloat()
                    val alpha = (baseAlpha + crestBoost * wave) * verticalMask
                    if (alpha <= 0.01f) continue
                    val dotTint = lerp(
                        ink,
                        lerp(primary, accent, (uNorm * 0.5f + vNorm * 0.5f).coerceIn(0f, 1f)),
                        (0.18f + 0.82f * wave).coerceIn(0f, 1f),
                    )
                    drawCircle(
                        color = dotTint.copy(alpha = alpha.coerceIn(0f, 0.55f)),
                        radius = baseRadius + maxBoostRadius * wave * verticalMask,
                        center = Offset(x, y),
                    )
                }
            }
            y += pitch
        }
    }
}

/**
 * Precision segmented telemetry gauge bar (12 micro-capsule LED cells) for
 * storage and host CPU/RAM instrument wells.
 */
@Composable
internal fun Oe3SegmentedTelemetryBar(
    progress: Float,
    activeColor: Color,
    trackColor: Color,
    segments: Int = 12,
    barHeight: Dp = 6.dp,
    modifier: Modifier = Modifier,
) {
    val clamped = progress.coerceIn(0f, 1f)
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(barHeight)
            .clearAndSetSemantics {},
    ) {
        val count = segments.coerceAtLeast(4)
        val gap = 3.dp.toPx()
        val cellWidth = ((size.width - gap * (count - 1)) / count).coerceAtLeast(2f)
        val radius = CornerRadius(size.height / 2f, size.height / 2f)
        val exactFill = clamped * count
        val fullCells = exactFill.toInt()
        val partial = exactFill - fullCells
        for (i in 0 until count) {
            val left = i * (cellWidth + gap)
            val color = when {
                i < fullCells -> activeColor
                i == fullCells && partial >= 0.15f -> lerp(trackColor, activeColor, partial.coerceIn(0.25f, 1f))
                else -> trackColor
            }
            drawRoundRect(
                color = color,
                topLeft = Offset(left, 0f),
                size = Size(cellWidth, size.height),
                cornerRadius = radius,
            )
        }
    }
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
        !isDark -> if (emphasized) 0.90f else 0.78f
        pureBlack -> if (emphasized) 0.22f else 0.15f
        else -> if (emphasized) 0.24f else 0.14f
    }
    val bottomAlpha = when {
        !isDark -> if (emphasized) 0.13f else 0.09f
        pureBlack -> if (emphasized) 0.08f else 0.05f
        else -> if (emphasized) 0.26f else 0.18f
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
