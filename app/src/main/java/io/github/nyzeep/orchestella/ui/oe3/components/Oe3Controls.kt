package io.github.nyzeep.orchestella.ui.oe3.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import io.github.nyzeep.orchestella.ui.design.tokens.OeMotion
import io.github.nyzeep.orchestella.ui.oe3.glass.LocalOe3GlassEnabled
import io.github.nyzeep.orchestella.ui.oe3.glass.rememberOe3GlassGuard
import io.github.nyzeep.orchestella.ui.oe3.theme.LocalOe3CornerRadius
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3ThemeValues
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Shapes
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3GlassLevel
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Sizes
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Spacing
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3TextRole
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Typography
import io.github.nyzeep.orchestella.ui.oe3.tokens.OeSpring
import io.github.nyzeep.orchestella.ui.shell.LocalOeSurfaceAlpha
import io.github.nyzeep.orchestella.ui.theme.ThemeColors

@Composable
private fun rememberPressScale(
    interactionSource: MutableInteractionSource,
    enabled: Boolean,
): State<Float> {
    val motion = Oe3ThemeValues.motion
    val pressed by interactionSource.collectIsPressedAsState()
    return animateFloatAsState(
        targetValue = if (enabled && pressed) OeMotion.CONTROL_PRESS_SCALE else 1f,
        animationSpec = if (motion.press.durationMillis == 0) snap() else OeSpring.Press,
        label = "oe3ControlPress",
    )
}

/**
 * A compact filter/selection chip. The drawn surface is 32dp;
 * `minimumInteractiveComponentSize` reserves the 48dp layout box and the
 * platform expands the touch target at the input layer. [selected] is exposed
 * to accessibility services for every interactive chip, not only selected ones.
 */
@Composable
fun Oe3Chip(
    label: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    leading: (@Composable () -> Unit)? = null,
) {
    val colors = Oe3ThemeValues.colors
    val fill = if (selected) colors.primaryContainer else colors.surfaceHigh
    val ink = if (selected) colors.primary else colors.onSurfaceVariant
    val shape: Shape = RoundedCornerShape(Oe3Shapes.sm)
    val interaction = remember { MutableInteractionSource() }
    val pressScale = rememberPressScale(interaction, enabled = enabled && onClick != null)

    Row(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .then(
                if (onClick != null) {
                    Modifier
                        .clickable(
                            interactionSource = interaction,
                            indication = null,
                            enabled = enabled,
                            role = Role.Button,
                            onClick = onClick,
                        )
                        .semantics { this.selected = selected }
                } else {
                    Modifier
                },
            )
            .graphicsLayer {
                val scale = pressScale.value
                scaleX = scale
                scaleY = scale
            }
            .clip(shape)
            .background(fill.oe3Color().copy(alpha = if (enabled) 1f else 0.4f))
            .then(
                if (onClick != null) Modifier.indication(interaction, LocalIndication.current) else Modifier,
            )
            .heightIn(min = Oe3Sizes.chip)
            .padding(horizontal = Oe3Spacing.sm, vertical = Oe3Spacing.xxs),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(Oe3Spacing.xs))
        }
        Text(
            text = label,
            style = Oe3Typography.style(Oe3TextRole.Body),
            color = ink.oe3Color().copy(alpha = if (enabled) 1f else 0.5f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

enum class Oe3ButtonStyle { Pill, Tonal, Text }

enum class Oe3ButtonSize(val visualHeight: Dp, val horizontalPadding: Dp) {
    Standard(Oe3Sizes.interactiveVisual, Oe3Spacing.lg),
    Compact(Oe3Sizes.sectionActionVisual, Oe3Spacing.sm),
}

/**
 * Pill, Tonal and Text set the action emphasis. Use the same [size] for all
 * buttons in a row. Both sizes reserve a 48dp square minimum touch target.
 * For Text actions outside the standard card surface, pass [textContainerColor]
 * to resolve the label's contrast against its container.
 */
@Composable
fun Oe3Button(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: Oe3ButtonStyle = Oe3ButtonStyle.Pill,
    enabled: Boolean = true,
    size: Oe3ButtonSize = if (style == Oe3ButtonStyle.Text) Oe3ButtonSize.Compact else Oe3ButtonSize.Standard,
    textContainerColor: Color = Color.Unspecified,
    leading: (@Composable () -> Unit)? = null,
) {
    val colors = Oe3ThemeValues.colors
    val paint = when (style) {
        Oe3ButtonStyle.Pill -> ButtonPaint(
            fill = colors.primary.oe3Color(),
            ink = colors.onPrimary.oe3Color(),
            shape = Oe3Shapes.pill,
        )
        Oe3ButtonStyle.Tonal -> ButtonPaint(
            fill = colors.surfaceHigh.oe3Color(),
            ink = ThemeColors.readable(colors.primary, colors.surfaceHigh).oe3Color(),
            shape = Oe3Shapes.pill,
        )
        Oe3ButtonStyle.Text -> {
            val background = if (textContainerColor.isSpecified) textContainerColor else colors.surface.oe3Color()
            // Translucent cards may reveal arbitrary wallpaper pixels under the label.
            val backed = !textContainerColor.isSpecified && LocalOeSurfaceAlpha.current < 1f
            textButtonPaint(size, colors.primary, background, backed)
        }
    }
    Oe3ButtonContent(text, onClick, modifier, enabled, size, paint, maxLines = 1, leading = leading)
}

/** Text action for either dialog host. Long labels can wrap inside the action. */
@Composable
internal fun Oe3DialogButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
    containerColor: Color = AlertDialogDefaults.containerColor,
) {
    val colors = Oe3ThemeValues.colors
    val size = Oe3ButtonSize.Compact
    val paint = if (destructive) {
        ButtonPaint(colors.error.oe3Color(), ThemeColors.onColor(colors.error).oe3Color(), Oe3Shapes.pill)
    } else {
        textButtonPaint(size, colors.primary, containerColor)
    }
    Oe3ButtonContent(
        text = text,
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        size = size,
        paint = paint,
        maxLines = Int.MAX_VALUE,
    )
}

@Composable
private fun Oe3ButtonContent(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    size: Oe3ButtonSize,
    paint: ButtonPaint,
    maxLines: Int,
    leading: (@Composable () -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressScale = rememberPressScale(interaction, enabled = enabled)
    val info = Oe3ThemeValues.info
    val sheen = enabled && paint.fill.alpha > 0f && !info.pureBlack && !info.reducedMotion &&
        info.glassLevel != Oe3GlassLevel.None && LocalOe3GlassEnabled.current && !rememberOe3GlassGuard().requiresSolid

    Row(
        modifier = modifier
            .sizeIn(minWidth = Oe3Sizes.minTouchTarget, minHeight = Oe3Sizes.minTouchTarget)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .wrapContentHeight()
            .graphicsLayer {
                val scale = pressScale.value
                scaleX = scale
                scaleY = scale
            }
            .clip(LocalOe3CornerRadius.current?.let { RoundedCornerShape(it) } ?: paint.shape)
            .background(
                paint.fill.copy(alpha = if (enabled) paint.fill.alpha else paint.fill.alpha * 0.4f),
            )
            .then(if (!sheen) Modifier else Modifier.drawWithCache {
                val highlight = Brush.verticalGradient(
                    listOf(Color.White.copy(alpha = if (info.isDark) .10f else .16f), Color.Transparent),
                    endY = this.size.height * .69f,
                )
                onDrawBehind { drawRect(highlight) }
            })
            .indication(interaction, LocalIndication.current)
            .heightIn(min = size.visualHeight)
            .padding(horizontal = size.horizontalPadding),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(Oe3Spacing.xs))
        }
        Text(
            text = text,
            style = Oe3Typography.style(Oe3TextRole.BodyStrong),
            textAlign = TextAlign.Center,
            color = paint.ink.copy(alpha = if (enabled) 1f else 0.5f),
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private data class ButtonPaint(
    val fill: Color,
    val ink: Color,
    val shape: Shape,
)

private fun textButtonPaint(size: Oe3ButtonSize, ink: Int, container: Color, backed: Boolean = false): ButtonPaint =
    ButtonPaint(
        fill = if (backed) container else Color.Transparent,
        ink = ThemeColors.readable(ink, container.toArgb()).oe3Color(),
        shape = if (size == Oe3ButtonSize.Standard) Oe3Shapes.pill else RoundedCornerShape(Oe3Shapes.sm),
    )
