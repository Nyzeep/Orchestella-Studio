package io.github.nyzeep.orchestella.ui.oe3.components


import io.github.nyzeep.orchestella.ui.oe3.motion.rememberOe3Transition
import androidx.compose.foundation.background
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import io.github.nyzeep.orchestella.ui.design.tokens.OeMotion
import io.github.nyzeep.orchestella.ui.oe3.glass.Oe3GlassBackdrop
import io.github.nyzeep.orchestella.ui.oe3.glass.Oe3GlassSurface
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3ThemeValues
import io.github.nyzeep.orchestella.ui.oe3.tokens.*
import io.github.nyzeep.orchestella.ui.theme.ThemeColors
import kotlin.math.abs
import kotlin.math.roundToInt

/** Optical rim for the selected lens or keyboard focus only, never a generic card outline. */
private fun Modifier.lensEdge(width: Dp, ink: Brush) = drawWithCache {
    val px = width.toPx().coerceAtMost(size.minDimension)
    val inset = px / 2f
    val bounds = Size((size.width - px).coerceAtLeast(0f), (size.height - px).coerceAtLeast(0f))
    val corner = CornerRadius(bounds.minDimension / 2f)
    val stroke = Stroke(px)
    onDrawWithContent {
        drawContent()
        drawRoundRect(ink, topLeft = Offset(inset, inset), size = bounds, cornerRadius = corner, style = stroke)
    }
}

enum class Oe3GlassTabSize(val visual: Dp) { Compact(36.dp), Regular(44.dp) }

/** In-page choices, not destinations. Pass a source only when this strip is its sibling, never its child. */
@Composable
fun Oe3GlassTabs(
    labels: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    size: Oe3GlassTabSize = Oe3GlassTabSize.Regular,
    backdrop: Oe3GlassBackdrop? = null,
    leadingIcon: (@Composable (Int) -> Unit)? = null,
) {
    require(labels.size in 2..5 && labels.none(String::isBlank)) { "Expected 2–5 labeled choices" }
    require(selectedIndex in labels.indices) { "The selected tab must exist" }
    val colors = Oe3ThemeValues.colors
    val info = Oe3ThemeValues.info
    val motion = Oe3ThemeValues.motion.navSelectionSpring
    val target = selectedIndex.toFloat()
    val position = rememberOe3Transition(target, OeSpring.LensTravel)
    val instant = motion == null || info.reducedMotion
    SideEffect { position.moveTo(target, instant) }
    val focus = remember(labels.size) { List(labels.size) { FocusRequester() } }
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
    val trackInk = remember(colors) { Color(ThemeColors.readable(colors.onSurface, colors.surfaceRaised)) }
    val lensInk = remember(colors) { Color(ThemeColors.readable(colors.onSurface,
        ThemeColors.blend(colors.surfaceFloating, colors.primary, Oe3Glass.LIGHT_RIM_SHADE_ALPHA))) }
    val focusInk = remember(colors) { Color(ThemeColors.readable(colors.primary, colors.surfaceRaised, 3.0)) }
    val edge = remember(colors, info.isDark) {
        Brush.verticalGradient(listOf(
            Color.White.copy(alpha = if (info.isDark) Oe3Glass.DARK_RIM_HIGHLIGHT_ALPHA else Oe3Glass.LIGHT_RIM_HIGHLIGHT_ALPHA),
            Color(colors.onSurface).copy(alpha = if (info.isDark) Oe3Glass.DARK_RIM_SHADE_ALPHA else Oe3Glass.LIGHT_RIM_SHADE_ALPHA),
        ))
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        // Narrow panes scroll instead of shrinking touch targets or overlapping siblings.
        val cell = (if (maxWidth != Dp.Infinity) maxWidth / labels.size else 0.dp)
            .coerceAtLeast(Oe3Sizes.minTouchTarget)
        Box(Modifier.horizontalScroll(rememberScrollState()).width(cell * labels.size),
            contentAlignment = Alignment.CenterStart) {
            Box(Modifier.fillMaxWidth().height(size.visual).clip(CircleShape).background(Color(colors.surfaceRaised)))
            Oe3GlassSurface(
                role = Oe3MaterialRole.ControlChrome, level = info.glassLevel, state = backdrop, shape = CircleShape,
                // Only a selection/size change places the lens. Keep the original integer-pixel
                // resting bounds (including RTL); remaining spring travel is draw-only.
                modifier = Modifier.offset { IntOffset((cell.toPx() * target).roundToInt(), 0) }
                    .graphicsLayer {
                        translationX = if (instant) 0f else direction * cell.toPx() * (position.value - target)
                    }.width(cell).height(size.visual).padding(2.dp)
                    .graphicsLayer {
                        scaleX = if (instant) 1f else 1f + OeMotion.NAV_PILL_STRETCH_MAX * abs(target - position.value).coerceAtMost(1f)
                    }.testTag("oe3:tabs-lens").lensEdge(Oe3Glass.rimWidth, edge),
            ) {
                Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(
                    Color(colors.primary).copy(alpha = Oe3Glass.LIGHT_RIM_SHADE_ALPHA), Color.Transparent,
                ))))
            }
            Row(Modifier.selectableGroup().focusGroup()) {
                labels.forEachIndexed { i, label ->
                    var focused by remember { mutableStateOf(false) }
                    Row(
                        Modifier.width(cell).heightIn(min = Oe3Sizes.minTouchTarget).focusRequester(focus[i])
                            .onFocusChanged { focused = it.isFocused }
                            .onPreviewKeyEvent { event ->
                                val delta = when (event.key) {
                                    Key.DirectionRight -> direction
                                    Key.DirectionLeft -> -direction
                                    else -> return@onPreviewKeyEvent false
                                }
                                if (event.type == KeyEventType.KeyDown) {
                                    val next = (i + delta + labels.size) % labels.size
                                    focus[next].requestFocus()
                                    onSelect(next)
                                }
                                true
                            }
                            .clip(CircleShape)
                            .then(if (focused) Modifier.lensEdge(2.dp, SolidColor(focusInk)) else Modifier)
                            .selectable(selected = i == selectedIndex, role = Role.Tab, onClick = { onSelect(i) })
                            .padding(horizontal = 4.dp),
                        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
                    ) {
                        leadingIcon?.let { it(i); Spacer(Modifier.width(2.dp)) }
                        Text(label, color = if (i == selectedIndex) lensInk else trackInk, style = Oe3Typography.style(Oe3TextRole.Caption),
                            fontWeight = if (i == selectedIndex) FontWeight.Bold else FontWeight.Normal,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
