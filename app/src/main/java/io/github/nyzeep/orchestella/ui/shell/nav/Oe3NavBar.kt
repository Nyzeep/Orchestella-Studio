package io.github.nyzeep.orchestella.ui.shell.nav

import android.graphics.BlurMaskFilter
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import io.github.nyzeep.orchestella.ui.design.tokens.OeMotion
import io.github.nyzeep.orchestella.ui.oe3.glass.Oe3GlassSurface
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3Icon
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3Icons
import io.github.nyzeep.orchestella.ui.oe3.motion.rememberOe3Transition
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3ThemeValues
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Colors
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Glass
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3MotionTokens
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Shapes
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Sizes
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3TextRole
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Typography
import io.github.nyzeep.orchestella.ui.oe3.tokens.OeSpring
import io.github.nyzeep.orchestella.ui.shell.Oe3NavStyle
import io.github.nyzeep.orchestella.ui.shell.Oe3Tab
import io.github.nyzeep.orchestella.ui.theme.ThemeColors
import kotlin.math.abs


/**
 * Selected-pill geometry and motion (spec §2.5, ticket UI3-10).
 *
 * The pill lives inside its cell — the exact structure the previous shell
 * drew — so the resting pixels are unchanged. Selecting another tab re-homes
 * the pill and animates [travel] from the old cell back to zero on the
 * selection spring: the pill visually slides between cells while every
 * static frame stays identical to the shipped bar.
 */
object Oe3NavPillSpec {

    val overhang: Dp = Oe3Sizes.navPillOverhang

    /** The pill bleeds over its cell by [overhang]; the bar capsule clips it. */
    fun width(cellWidth: Dp): Dp = cellWidth + overhang

    /**
     * Where the pill starts when the selection moves from [fromIndex] to
     * [toIndex]: one cell-width per skipped tab, in the direction of travel.
     * No selection change means no travel.
     */
    fun travel(cellWidth: Dp, fromIndex: Int, toIndex: Int): Dp =
        cellWidth * (fromIndex - toIndex)

    /**
     * ≈400ms, dampingRatio 0.85 (spec §2.5). Reduced motion withdraws the
     * spring entirely, so the pill lands instead of springing.
     */
    fun selectionSpring(motion: Oe3MotionTokens): SpringSpec<Float>? = motion.navSelectionSpring

    /** ≈250ms press/release spring — the M1 [OeSpring.Press] token (W1-02). */
    fun pressSpring(motion: Oe3MotionTokens): SpringSpec<Float> = OeSpring.Press

    /**
     * W2-04: horizontal stretch while the pill travels across cells. The
     * travelled fraction of one cell pitch scales [OeMotion.NAV_PILL_STRETCH_MAX]
     * (so `scaleX <= 1.04`), and a settled travel returns to 1.0. Reduced
     * motion never stretches. Pure math so tests pin the bounds.
     */
    fun stretchFor(travelPx: Float, cellWidthPx: Float, motion: Oe3MotionTokens): Float {
        if (motion.navSelectionSpring == null || cellWidthPx <= 0f) return 1f
        val travelled = (abs(travelPx) / cellWidthPx).coerceIn(0f, 1f)
        return 1f + OeMotion.NAV_PILL_STRETCH_MAX * travelled
    }

    /**
     * W2-04: pointer release velocity fed to the settle spring, clamped to a
     * legal bound — the tracker can spike far beyond any human fling and an
     * unbounded launch would throw the pill across the bar.
     */
    fun clampSettleVelocity(velocityPxPerSec: Float): Float = velocityPxPerSec.coerceIn(
        -OeMotion.NAV_PILL_SETTLE_MAX_VELOCITY_PX_PER_SEC,
        OeMotion.NAV_PILL_SETTLE_MAX_VELOCITY_PX_PER_SEC,
    )

    /**
     * Icon/label colour transition: the 300ms standard themeTween colour
     * curve (spec §2.5 主题切换行), instead of the page fade curve it
     * borrowed before the token had a consumer.
     */
    fun colorTransition(motion: Oe3MotionTokens) = tween<Color>(
        durationMillis = motion.themeTween.durationMillis,
        easing = motion.themeTween.easing,
    )

    const val PRESS_SCALE = OeMotion.NAV_PRESS_SCALE
    const val REST_SCALE = 1f
}

/**
 * 浮动坞的两层投影（v4 spec §1.3 / 工单 UI-03）：black@0.08 blur24 y8 +
 * black@0.04 blur3 y1。坞与卡片的辨识度三要素「高一个色阶 + 阴影 +
 * 外露 21dp」中，阴影由这里给出数值真源；固定坞保留贴边向上淡影，与列表卡片分层。
 *
 * 硬件画布自 API 28 起支持 `BlurMaskFilter`；26/27 上直接跳过投影，
 * 不画硬边黑块。
 */
object Oe3NavShadowSpec {

    /** 一层投影：颜色恒黑，alpha/模糊半径/纵向位移按规格。 */
    data class Layer(val alpha: Float, val blur: Dp, val offsetY: Dp)

    val layers: List<Layer> = listOf(
        Layer(alpha = 0.08f, blur = 24.dp, offsetY = 8.dp),
        Layer(alpha = 0.04f, blur = 3.dp, offsetY = 1.dp),
    )

    private val fixedLayers: List<Layer> = listOf(
        Layer(alpha = 0.10f, blur = 12.dp, offsetY = (-2).dp),
    )

    fun layersFor(style: Oe3NavStyle): List<Layer> = when (style) {
        Oe3NavStyle.Floating -> layers
        Oe3NavStyle.Fixed -> fixedLayers
    }

    /** 浮动与固定底栏均有各自的分层投影。 */
    fun appliesTo(style: Oe3NavStyle): Boolean = true
}

/** Top corners of the docked (fixed) bar; the bottom edge stays square. */
private val FixedBarShape = RoundedCornerShape(
    topStart = Oe3Shapes.md,
    topEnd = Oe3Shapes.md,
)

/** The dock surface clips the outer half of the stroke to its silhouette. */
private fun Modifier.navRim(shape: Shape, isDark: Boolean): Modifier = drawWithCache {
    val outline = shape.createOutline(size, layoutDirection, this)
    val highlight = if (isDark) Oe3Glass.DARK_RIM_HIGHLIGHT_ALPHA else Oe3Glass.LIGHT_RIM_HIGHLIGHT_ALPHA
    val shade = if (isDark) Oe3Glass.DARK_RIM_SHADE_ALPHA else Oe3Glass.LIGHT_RIM_SHADE_ALPHA
    val brush = Brush.linearGradient(
        0f to Color.White.copy(alpha = highlight),
        0.5f to Color.Transparent,
        1f to Color.Black.copy(alpha = shade),
        start = Offset.Zero,
        end = Offset(size.width, size.height),
    )
    val stroke = Stroke(width = Oe3Glass.rimWidth.toPx() * 2f)
    onDrawBehind { drawOutline(outline = outline, brush = brush, style = stroke) }
}

/**
 * Bottom navigation bar (spec §2.3, Theme Studio 底栏样式).
 *
 * UI3-10 upgrade: the background is the glass layer (`Oe3GlassSurface`) —
 * level `None` (the default) keeps the exact solid surface the shell shipped;
 * `Standard`/`Ultra` blur the content behind the bar through the shared
 * [glassState], and any environment without real blur renders the scrimmed
 * fallback. The selected pill now springs between cells, the icon/label
 * colours cross-fade on the themeTween colour curve, and pressing a tab dips the
 * content on the ≈250ms press spring. Geometry, `Role.Tab` semantics and the
 * 48dp hit floor are owned here; [glassState] is optional so existing callers
 * (previews, goldens) keep compiling.
 *
 * [style] picks the geometry (UI3-12 wires Theme Studio's 底栏样式): the
 * default [Oe3NavStyle.Floating] is the shipped capsule; [Oe3NavStyle.Fixed]
 * docks the bar flush to the bottom edge as a full-width surface with rounded
 * top corners, extending behind the system navigation bar. Both share the
 * same 62dp tab strip, pill and semantics — only the container geometry
 * differs, so the preference never changes what a tab is or does.
 *
 * W2-04 motion: a horizontal scrub releases with the pointer's velocity so
 * the pill keeps its momentum into the settle spring (clamped, half-cell
 * releases snap to the nearest cell), a cross-cell travel stretches the pill
 * horizontally up to [OeMotion.NAV_PILL_STRETCH_MAX] and relaxes as the
 * travel settles, and tapping the already-selected tab raises
 * [onTabReselected] so pages can scroll back to their top (W2-06).
 */
@Composable
fun Oe3NavBar(
    selected: Oe3Tab,
    onSelect: (Oe3Tab) -> Unit,
    modifier: Modifier = Modifier,
    style: Oe3NavStyle = Oe3NavStyle.Floating,
    glassState: HazeState? = null,
    onTabReselected: ((Oe3Tab) -> Unit)? = null,
) {
    val colors = Oe3ThemeValues.colors
    val motion = Oe3ThemeValues.motion
    val info = Oe3ThemeValues.info
    val systemBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val density = LocalDensity.current
    val fixed = style == Oe3NavStyle.Fixed
    val barShape = if (fixed) FixedBarShape else Oe3Shapes.pill
    val selectionFill = remember(colors, info.isDark) { Oe3Colors.navigationSelection(colors, info.isDark) }
    val selectedInk = remember(colors.primary, selectionFill) {
        Color(ThemeColors.readable(colors.primary, selectionFill))
    }
    val inactiveInk = remember(colors.onSurfaceVariant, colors.surfaceFloating) {
        Color(ThemeColors.readable(colors.onSurfaceVariant, colors.surfaceFloating))
    }

    // 分层投影：浮动坞双层外投影，固定坞上缘 2dp 分离投影；API < 28 跳过 BlurMaskFilter。
    val drawShadow = Oe3NavShadowSpec.appliesTo(style) && Build.VERSION.SDK_INT >= 28
    val shadowPaints = remember(drawShadow, style, density) {
        Oe3NavShadowSpec.layersFor(style).map { layer ->
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.argb((layer.alpha * 255).toInt(), 0, 0, 0)
                maskFilter = BlurMaskFilter(
                    with(density) { layer.blur.toPx() },
                    BlurMaskFilter.Blur.NORMAL,
                )
            }
            paint to with(density) { layer.offsetY.toPx() }
        }
    }
    val shadowRect = remember { RectF() }
    val fixedCornerPx = with(density) { Oe3Shapes.md.toPx() }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (fixed) {
                    Modifier
                } else {
                    Modifier
                        .padding(horizontal = Oe3Sizes.navSideMargin)
                        .padding(bottom = Oe3Sizes.navBottomInset(systemBottom))
                },
            )
            .drawBehind {
                if (!drawShadow) return@drawBehind
                drawIntoCanvas { canvas ->
                    val native = canvas.nativeCanvas
                    val radius = if (fixed) fixedCornerPx else size.height / 2f
                    shadowPaints.forEach { (paint, dy) ->
                        shadowRect.set(0f, dy, size.width, size.height + dy)
                        native.drawRoundRect(shadowRect, radius, radius, paint)
                    }
                }
            },
    ) {
        val tabs = Oe3Tab.entries
        val cellWidth = (maxWidth - Oe3Sizes.navPadding * 2) / tabs.size
        val cellWidthPx = with(density) { cellWidth.toPx() }
        // Measure at the narrowest pixel allocation of an equal-weight cell. Let full labels
        // wrap instead of replacing the end of a tab name with an ellipsis at large font sizes.
        val measurer = rememberTextMeasurer()
        val labelStyle = Oe3Typography.style(Oe3TextRole.NavLabel)
        val labelWidth = cellWidthPx.toInt().coerceAtLeast(1)
        val labelHeight = remember(measurer, labelStyle, labelWidth) {
            val constraints = Constraints(maxWidth = labelWidth)
            tabs.maxOf { measurer.measure(it.label, style = labelStyle, constraints = constraints).size.height }
        }
        val contentHeight = Oe3Sizes.navIcon + Oe3Sizes.navIconLabelGap + with(density) { labelHeight.toDp() }
        val scaleExtra = (info.fontScale - 1.35f).coerceAtLeast(0f)
        val navHeight = maxOf(Oe3Sizes.navBar + (scaleExtra * 14f).dp, contentHeight + Oe3Sizes.navPadding * 2)
        val pillHeight = maxOf(Oe3Sizes.navPill + (scaleExtra * 12f).dp, contentHeight)
        // Store absolute cell coordinates. Re-homing the pill no longer restarts it from the
        // previously selected cell while another selection or fling is still moving.
        val selectedIndex = selected.ordinal
        val sign = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f
        val pill = rememberOe3Transition(selectedIndex.toFloat(), OeSpring.LensTravel)
        var draggingPill by remember { mutableStateOf(false) }
        val instant = motion.navSelectionSpring == null
        val latestSelect by rememberUpdatedState(onSelect)
        val latestSelected by rememberUpdatedState(selectedIndex)
        val latestInstant by rememberUpdatedState(instant)
        var releaseCount by remember { mutableIntStateOf(0) }
        LaunchedEffect(selectedIndex, instant, cellWidthPx, releaseCount, draggingPill) {
            if (!draggingPill) pill.moveTo(selectedIndex.toFloat(), instant)
        }

        Oe3GlassSurface(
            level = info.glassLevel,
            modifier = Modifier
                .fillMaxWidth()
                .height(if (fixed) navHeight + systemBottom else navHeight)
                // 测试锚点挂在玻璃背板（视觉坞体）上：语义边界即坞体几何，
                // 不含悬浮形态的外边距（透传测试量 21dp 边距时依赖这一点）。
                .testTag("shell:nav-bar"),
            shape = barShape,
            state = glassState,
        ) {
            val scrubModifier = if (cellWidthPx <= 0f) {
                Modifier
            } else {
                Modifier.pointerInput(tabs.size, cellWidthPx, selectedIndex, instant, sign) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val tracker = VelocityTracker().apply { addPosition(down.uptimeMillis, down.position) }
                        var dragging = false
                        var released = false
                        var origin = pill.value
                        try {
                            while (true) {
                                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                if (change.isConsumed) break
                                tracker.addPosition(change.uptimeMillis, change.position)
                                if (!change.pressed) {
                                    if (dragging) {
                                        change.consume()
                                        val target = kotlin.math.floor(pill.value + .5f).toInt().coerceIn(tabs.indices)
                                        val velocity = Oe3NavPillSpec.clampSettleVelocity(tracker.calculateVelocity().x)
                                        draggingPill = false
                                        released = true
                                        pill.moveTo(target.toFloat(), instant, sign * velocity / cellWidthPx)
                                        releaseCount++ // A controlled parent may legitimately decline a selection.
                                        if (target != selectedIndex) latestSelect(tabs[target])
                                    }
                                    break
                                }
                                val dx = change.position.x - down.position.x
                                val dy = change.position.y - down.position.y
                                if (!dragging && abs(dy) > viewConfiguration.touchSlop && abs(dy) > abs(dx)) break
                                if (!dragging && abs(dx) > viewConfiguration.touchSlop && abs(dx) >= abs(dy)) {
                                    dragging = true
                                    draggingPill = true
                                    origin = pill.value
                                    pill.grab()
                                }
                                if (dragging) {
                                    change.consume()
                                    pill.grab((origin + sign * dx / cellWidthPx).coerceIn(0f, tabs.lastIndex.toFloat()))
                                }
                            }
                        } finally {
                            if (dragging && !released) {
                                draggingPill = false
                                pill.moveTo(latestSelected.toFloat(), latestInstant)
                            }
                        }
                    }
                }
            }
            val focusRequesters = remember(tabs.size) { List(tabs.size) { FocusRequester() } }
            Row(
                modifier = Modifier
                    .then(scrubModifier)
                    .then(
                        if (fixed) {
                            Modifier
                                .height(navHeight)
                                .padding(horizontal = Oe3Sizes.navPadding)
                        } else {
                            Modifier
                                .fillMaxSize()
                                .padding(Oe3Sizes.navPadding)
                        },
                    )
                    .selectableGroup()
                    .focusGroup(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                tabs.forEachIndexed { index, tab ->
                    val isSelected = index == selectedIndex
                    val interaction = remember { MutableInteractionSource() }
                    val pressed by interaction.collectIsPressedAsState()
                    var focused by remember { mutableStateOf(false) }
                    val focusRingColor = remember(colors.primary, colors.surfaceFloating) {
                        Color(ThemeColors.readable(colors.primary, colors.surfaceFloating, 3.0))
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .sizeIn(
                                minWidth = Oe3Sizes.minTouchTarget,
                                minHeight = Oe3Sizes.minTouchTarget,
                            )
                            // Use selectable's own focus target, including explicit programmatic focus
                            // before an Android input-mode switch. Do not insert another focusable.
                            .focusProperties { canFocus = true }
                            .focusRequester(focusRequesters[index])
                            .onFocusChanged { focused = it.isFocused }
                            .onPreviewKeyEvent { event ->
                                val step = when (event.key) {
                                    Key.DirectionLeft -> if (sign > 0f) -1 else 1
                                    Key.DirectionRight -> if (sign > 0f) 1 else -1
                                    else -> return@onPreviewKeyEvent false
                                }
                                if (event.type == KeyEventType.KeyDown) {
                                    val next = (index + step).coerceIn(tabs.indices)
                                    if (next != index) {
                                        focusRequesters[next].requestFocus()
                                        onSelect(tabs[next])
                                    }
                                }
                                true
                            }
                            .drawBehind {
                                if (focused) {
                                    val outline = Oe3Shapes.pill.createOutline(size, layoutDirection, this)
                                    drawOutline(outline, SolidColor(focusRingColor), style = Stroke(2.dp.toPx()))
                                }
                            }
                            .selectable(
                                selected = isSelected,
                                role = Role.Tab,
                                interactionSource = interaction,
                                indication = LocalIndication.current,
                                // W2-04: tapping the already-selected tab keeps the
                                // selection passthrough and additionally raises the
                                // reselect hook (W2-06 wires pages' scroll-to-top).
                                // Drag scrubs consume the release, so a reselect
                                // only ever fires from a true tap.
                                onClick = {
                                    if (tab == selected) {
                                        onTabReselected?.invoke(tab)
                                    }
                                    onSelect(tab)
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (isSelected) {
                            Box(
                                modifier = Modifier
                                    .graphicsLayer {
                                        // W2-04: the pill stretches horizontally in
                                        // proportion to its cross-cell travel and
                                        // relaxes back to 1.0 as the travel settles.
                                        val travelPx = if (instant && !draggingPill) 0f else sign * (pill.value - selectedIndex) * cellWidthPx
                                        translationX = travelPx
                                        scaleX = Oe3NavPillSpec.stretchFor(travelPx, cellWidthPx, motion)
                                    }
                                    // requiredWidth: the cell constrains width to its
                                    // slot, so plain width() would clamp away the 8dp
                                    // overhang. The bar's capsule clip keeps the
                                    // overflow inside the chrome.
                                    .testTag("shell:nav-pill")
                                    .requiredWidth(Oe3NavPillSpec.width(cellWidth))
                                    .height(pillHeight)
                                    .clip(Oe3Shapes.pill)
                                    .background(Color(selectionFill)),
                            )
                        }
                        Oe3NavItemContent(
                            tab = tab,
                            isSelected = isSelected,
                            pressed = pressed,
                            ink = if (isSelected) selectedInk else inactiveInk,
                            motion = motion,
                        )
                    }
                }
            }
            Box(Modifier.matchParentSize().navRim(barShape, info.isDark))
        }
    }
}

/** Icon and label of one tab, above the pill. */
@Composable
private fun Oe3NavItemContent(
    tab: Oe3Tab,
    isSelected: Boolean,
    pressed: Boolean,
    ink: Color,
    motion: Oe3MotionTokens,
) {
    val pressScale = animateFloatAsState(
        targetValue = if (pressed) Oe3NavPillSpec.PRESS_SCALE else Oe3NavPillSpec.REST_SCALE,
        animationSpec = if (motion.press.durationMillis == 0) snap() else Oe3NavPillSpec.pressSpring(motion),
        label = "oe3NavPress",
    )
    val labelColor by animateColorAsState(
        targetValue = ink,
        animationSpec = Oe3NavPillSpec.colorTransition(motion),
        label = "oe3NavLabel",
    )

    Column(
        modifier = Modifier.graphicsLayer {
            val s = if (motion.press.durationMillis == 0) 1f else pressScale.value
            scaleX = s
            scaleY = s
        },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Oe3Icon(
            image = tab.icon,
            contentDescription = null,
            selected = isSelected,
            tint = labelColor,
        )
        Spacer(Modifier.height(Oe3Sizes.navIconLabelGap))
        Text(
            text = tab.label,
            modifier = Modifier.fillMaxWidth(),
            style = Oe3Typography.style(Oe3TextRole.NavLabel),
            color = labelColor,
            textAlign = TextAlign.Center,
        )
    }
}

private val Oe3Tab.icon: ImageVector
    get() = when (this) {
        Oe3Tab.Workstation -> Oe3Icons.Workstation
        Oe3Tab.Instances -> Oe3Icons.Instances
        Oe3Tab.Hardware -> Oe3Icons.Hardware
        Oe3Tab.Distros -> Oe3Icons.Distros
        Oe3Tab.Config -> Oe3Icons.Config
    }
