package io.github.nyzeep.orchestella.ui.oe3.components

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import io.github.nyzeep.orchestella.ui.oe3.glass.LocalOe3ControlBackdrop
import io.github.nyzeep.orchestella.ui.oe3.glass.LocalOe3GlassEnabled
import io.github.nyzeep.orchestella.ui.oe3.glass.Oe3GlassBackdrop
import io.github.nyzeep.orchestella.ui.oe3.glass.Oe3GlassSurface
import io.github.nyzeep.orchestella.ui.oe3.glass.rememberOe3GlassGuard
import io.github.nyzeep.orchestella.ui.oe3.motion.rememberOe3Transition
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

enum class Oe3GlassTabSize(val visual: Dp) { Compact(48.dp), Regular(56.dp) }

/**
 * A single moving lens for in-page choices. Null is a real unselected value
 * (e.g. a custom disk size); never light an unrelated preset in that case.
 */
@Composable
fun Oe3GlassTabs(
    labels: List<String>,
    selectedIndex: Int?,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    size: Oe3GlassTabSize = Oe3GlassTabSize.Regular,
    backdrop: Oe3GlassBackdrop? = null,
    enabled: Boolean = true,
    descriptions: List<String>? = null,
    itemTags: List<String>? = null,
    leadingIcon: (@Composable (Int) -> Unit)? = null,
) {
    require(labels.size in 2..6 && labels.none(String::isBlank)) { "Expected 2–6 labeled choices" }
    require(selectedIndex == null || selectedIndex in labels.indices)
    require(descriptions == null || descriptions.size == labels.size)
    require(itemTags == null || itemTags.size == labels.size)
    val colors = Oe3ThemeValues.colors
    val info = Oe3ThemeValues.info
    val instant = Oe3ThemeValues.motion.navSelectionSpring == null || info.reducedMotion
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
    val focus = remember(labels.size) { List(labels.size) { FocusRequester() } }
    val glass = enabled && info.glassLevel != Oe3GlassLevel.None && !info.pureBlack && !instant &&
        LocalOe3GlassEnabled.current && !rememberOe3GlassGuard().requiresSolid
    val rail = if (glass) colors.surfaceFloating else colors.surfaceRaised
    val trackInk = remember(colors, rail) { Color(ThemeColors.readable(colors.onSurfaceVariant, rail)) }
    val fill = remember(colors, rail, info.isDark) {
        // The dock's platter is dark on dark, pale on light. Keep primary
        // as the text color instead of hiding the glass under a solid fill.
        ThemeColors.blend(if (info.isDark) 0xff000000.toInt() else 0xffffffff.toInt(), colors.accent,
            if (info.isDark) .10f else .17f)
    }
    val lensInk = remember(colors, fill) { Color(ThemeColors.readable(colors.primary, fill)) }
    val edge = remember(colors, info.isDark) {
        Brush.verticalGradient(listOf(
            Color.White.copy(alpha = if (info.isDark) Oe3Glass.DARK_RIM_HIGHLIGHT_ALPHA else Oe3Glass.LIGHT_RIM_HIGHLIGHT_ALPHA),
            Color(colors.onSurface).copy(alpha = if (info.isDark) Oe3Glass.DARK_RIM_SHADE_ALPHA else Oe3Glass.LIGHT_RIM_SHADE_ALPHA),
        ))
    }

    // Measure the widest label once, including font scaling. An overflowing
    // rail can be scrolled from any cell except the draggable lens itself.
    val density = LocalDensity.current
    val style = Oe3Typography.style(Oe3TextRole.Caption).copy(fontWeight = FontWeight.SemiBold)
    val measurer = rememberTextMeasurer()
    val textSize = remember(labels, measurer, style) {
        labels.map { measurer.measure(it, style, softWrap = false, maxLines = 1).size }
    }
    val minPitch = with(density) {
        maxOf(Oe3Sizes.minTouchTarget.roundToPx(), textSize.maxOf { it.width } +
            (if (leadingIcon == null) 12.dp else 34.dp).roundToPx())
    }
    val visual = with(density) { maxOf(size.visual, textSize.maxOf { it.height }.toDp() + 10.dp) }
    val target = selectedIndex?.toFloat() ?: 0f
    val position = rememberOe3Transition(target, OeSpring.LensTravel)
    var dragging by remember { mutableStateOf(false) }
    var release by remember { mutableIntStateOf(0) }
    val latestSelect by rememberUpdatedState(onSelect)
    val latestTarget by rememberUpdatedState(target)
    val latestInstant by rememberUpdatedState(instant)
    LaunchedEffect(selectedIndex, instant, dragging, release) {
        // A controlled caller may decline a choice. Its model always wins.
        if (!dragging) position.moveTo(target, instant || selectedIndex == null)
    }

    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val viewport = if (constraints.hasBoundedWidth) constraints.maxWidth else minPitch * labels.size
        val pitch = maxOf(minPitch, viewport / labels.size)
        val trackWidth = pitch * labels.size
        val cell = with(density) { pitch.toDp() }
        val overflow = trackWidth > viewport
        val scroll = rememberScrollState()
        LaunchedEffect(selectedIndex, pitch, viewport) {
            if (overflow && selectedIndex != null) {
                scroll.scrollTo((selectedIndex * pitch + (pitch - viewport) / 2).coerceIn(0, trackWidth - viewport))
            }
        }
        val scrub = if (!enabled) Modifier else Modifier.pointerInput(
            labels, selectedIndex, pitch, direction, instant, overflow,
        ) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                fun cellAt(x: Float) = (if (direction > 0) x else trackWidth - x) / pitch - .5f
                val offset = cellAt(down.position.x) - position.value
                val onLens = selectedIndex != null && abs(offset) <= .5f
                val bias = if (onLens) offset else 0f
                var owned = false
                var panning = false
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.singleOrNull() ?: break
                        if (change.id != down.id || change.isConsumed) break
                        val delta = change.position - down.position
                        if (!owned) {
                            if (!change.pressed) {
                                // A pan inside a single 48dp hit target can otherwise
                                // become a tap when its scroll parent is at the edge.
                                if (panning) change.consume()
                                break
                            }
                            val slop = viewConfiguration.touchSlop
                            if (panning || (abs(delta.y) > slop && abs(delta.y) > abs(delta.x)) ||
                                (overflow && !onLens && abs(delta.x) > slop)) {
                                panning = true
                                // A real parent scroll cancels the child's tap itself.
                                // In that case leave UP unconsumed for fling velocity.
                                awaitPointerEvent(PointerEventPass.Final)
                                if (change.isConsumed) break
                                continue
                            }
                            if (abs(delta.x) <= slop) continue
                            owned = true
                            dragging = true
                        }
                        change.consume()
                        position.grab((cellAt(change.position.x) - bias).coerceIn(0f, labels.lastIndex.toFloat()))
                        if (!change.pressed) {
                            val next = position.value.roundToInt()
                            owned = false
                            dragging = false
                            position.moveTo(next.toFloat(), instant)
                            release++
                            if (next != selectedIndex) latestSelect(next)
                            break
                        }
                    }
                } finally {
                    if (owned) {
                        dragging = false
                        position.moveTo(latestTarget, latestInstant)
                    }
                }
            }
        }

        Box(
            Modifier.then(if (overflow) Modifier.horizontalScroll(scroll) else Modifier)
                .width(with(density) { trackWidth.toDp() })
                .graphicsLayer { alpha = if (enabled) 1f else .56f },
            contentAlignment = Alignment.CenterStart,
        ) {
            // Spend the single backdrop pass on the moving lens, never on the
            // whole scrollable rail. The other labels remain real, crisp text.
            val track = Modifier.fillMaxWidth().height(visual).clip(CircleShape)
                .background(Color(rail).copy(alpha = if (glass) .91f else 1f))
            Box(if (glass) track.lensEdge(Oe3Glass.rimWidth, edge) else track)
            val hasLens = selectedIndex != null || dragging
            val raised = dragging && glass
            val inset = if (raised) 0.dp else 4.dp
            // Match the sampling window and text mask, including in RTL.
            fun lensX(): Float {
                val value = if (instant && !dragging) target else position.value.coerceIn(0f, labels.lastIndex.toFloat())
                return (pitch * (if (direction > 0) value else labels.lastIndex - value)).roundToInt().toFloat()
            }
            if (hasLens) {
                val lens = Modifier.align(Alignment.CenterStart)
                    // Placement (not just a graphics translation) updates the
                    // Haze source coordinates without remeasuring the labels.
                    .absoluteOffset {
                        val origin = if (direction > 0) 0 else trackWidth - pitch
                        IntOffset(lensX().toInt() - origin, 0)
                    }
                    .width(cell).height(visual).padding(inset).testTag("oe3:tabs-lens")
                if (glass) {
                    Oe3GlassSurface(
                        role = Oe3MaterialRole.ControlChrome, level = info.glassLevel,
                        state = backdrop ?: LocalOe3ControlBackdrop.current, shape = CircleShape,
                        modifier = if (raised) lens.lensEdge(Oe3Glass.rimWidth, edge) else lens,
                    ) {
                        Box(Modifier.fillMaxSize().background(Color(fill).copy(alpha = if (raised) .22f else .74f)))
                    }
                } else Box(lens.background(Color(fill), CircleShape))
            }
            Row(
                Modifier.then(scrub).selectableGroup().focusGroup()
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .drawWithContent {
                        drawContent()
                        if (hasLens) {
                            val pad = inset.roundToPx().toFloat()
                            val height = visual.roundToPx() - 2f * pad
                            drawRoundRect(
                                lensInk, Offset(lensX() + pad, (this.size.height - height) / 2f),
                                Size(pitch - 2f * pad, height), CornerRadius(height / 2f),
                                blendMode = BlendMode.SrcAtop,
                            )
                        }
                    },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                labels.forEachIndexed { i, label ->
                    var focused by remember { mutableStateOf(false) }
                    Row(
                        Modifier.width(cell).height(maxOf(Oe3Sizes.minTouchTarget, visual))
                            .then(if (itemTags == null) Modifier else Modifier.testTag(itemTags[i]))
                            .then(if (descriptions == null) Modifier else Modifier.semantics { contentDescription = descriptions[i] })
                            .focusRequester(focus[i]).onFocusChanged { focused = it.isFocused }
                            .onPreviewKeyEvent { event ->
                                if (!enabled) return@onPreviewKeyEvent false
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
                            .then(if (focused) Modifier.lensEdge(2.dp, SolidColor(lensInk)) else Modifier)
                            .selectable(
                                selected = i == selectedIndex, enabled = enabled, role = Role.Tab,
                                interactionSource = remember { MutableInteractionSource() }, indication = null,
                                onClick = { if (enabled) onSelect(i) },
                            )
                            .padding(horizontal = 4.dp),
                        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
                    ) {
                        leadingIcon?.let { it(i); Spacer(Modifier.width(2.dp)) }
                        Text(label, color = trackInk, style = style, textAlign = TextAlign.Center,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
