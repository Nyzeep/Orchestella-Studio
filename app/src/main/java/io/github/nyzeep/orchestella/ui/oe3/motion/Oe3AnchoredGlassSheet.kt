package io.github.nyzeep.orchestella.ui.oe3.motion

import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier

import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Sizes
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import io.github.nyzeep.orchestella.ui.design.tokens.OeMotion
import io.github.nyzeep.orchestella.ui.oe3.tokens.OeSpring
import kotlinx.coroutines.CancellationException
import kotlin.math.abs

enum class Oe3SheetAnchor(val offset: Float) {
    Expanded(0f), Half(.5f), Peek(1f - OeMotion.SHEET_PEEK_VISIBLE_FRACTION), Hidden(1f)
}

/** Coordinates are normalized to usable height after IME/system bars; rotation doesn't retain stale pixels. */
@Stable
class Oe3GlassSheetState internal constructor(initial: Oe3SheetAnchor, private val motion: Oe3InterruptibleTransitionState) {
    var anchor by mutableStateOf(initial)
        private set
    val offset: Float get() = motion.value
    /** Normalized viewport heights per second; survives programmatic mid-flight reversals. */
    val velocity: Float get() = motion.velocity
    var backProgress by mutableFloatStateOf(0f)
        private set
    val isFlying: Boolean get() = offset != anchor.offset
    private var rawDrag = initial.offset
    private var dragging = false
    internal var intentGeneration = 0L
        private set
    fun settle(to: Oe3SheetAnchor, reduced: Boolean, velocity: Float = motion.velocity) {
        intentGeneration++
        backProgress = 0f
        dragging = false
        anchor = to
        motion.moveTo(to.offset, reduced, velocity)
    }
    fun grab() {
        intentGeneration++
        backProgress = 0f
        dragging = true
        val shown = offset
        rawDrag = when {
            shown < 0f -> shown / OeMotion.SHEET_RUBBER_BAND_FACTOR
            shown > 1f -> 1f + (shown - 1f) / OeMotion.SHEET_RUBBER_BAND_FACTOR
            else -> shown
        }
        motion.grab()
    }
    fun dragBy(deltaPx: Float, heightPx: Float) {
        if (!dragging || heightPx <= 0f) return
        rawDrag += deltaPx / heightPx
        val bounded = rawDrag.coerceIn(0f, 1f)
        motion.grab(bounded + (rawDrag - bounded) * OeMotion.SHEET_RUBBER_BAND_FACTOR)
    }
    fun release(velocityPx: Float, heightPx: Float, density: Float, reduced: Boolean) {
        if (!dragging || heightPx <= 0f) return
        val anchors = Oe3SheetAnchor.entries
        val speed = velocityPx.coerceIn(-OeMotion.NAV_PILL_SETTLE_MAX_VELOCITY_PX_PER_SEC,
            OeMotion.NAV_PILL_SETTLE_MAX_VELOCITY_PX_PER_SEC)
        val target = if (reduced || abs(speed) < OeMotion.SHEET_FLING_VELOCITY_THRESHOLD_DP * density)
            anchors.minBy { abs(it.offset - offset) }
        else if (speed > 0f) anchors.firstOrNull { it.offset > offset } ?: anchors.last()
        else anchors.lastOrNull { it.offset < offset } ?: anchors.first()
        settle(target, reduced, speed / heightPx)
    }
    internal fun syncReduced(reduced: Boolean) {
        if (reduced) {
            backProgress = 0f
            if (!dragging) motion.moveTo(anchor.offset, reduced = true)
        }
    }
    internal fun backPreview(from: Float, progress: Float, reduced: Boolean) {
        backProgress = if (reduced) 0f else progress.coerceIn(0f, 1f)
        if (!reduced) motion.grab(from + (1f - from) * backProgress)
    }
}

@Composable
fun rememberOe3GlassSheetState(initial: Oe3SheetAnchor = Oe3SheetAnchor.Hidden): Oe3GlassSheetState {
    val motion = rememberOe3Transition(initial.offset, OeSpring.SheetSettle)
    return remember(motion) { Oe3GlassSheetState(initial, motion) }
}

/** Place in a bounded overlay slot. Only the translated sheet is a hit target, not the viewport. */
@Composable
fun Oe3AnchoredGlassSheet(
    state: Oe3GlassSheetState,
    reduced: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val density = LocalDensity.current
    val latestReduced by rememberUpdatedState(reduced)
    SideEffect { state.syncReduced(reduced) }
    if (LocalOnBackPressedDispatcherOwner.current != null) PredictiveBackHandler(enabled = state.anchor != Oe3SheetAnchor.Hidden) { events ->
        val from = state.offset
        val original = state.anchor
        val generation = state.intentGeneration
        try {
            events.collect {
                if (generation == state.intentGeneration) {
                    state.backPreview(from, it.progress, latestReduced)
                }
            }
            if (generation == state.intentGeneration) state.settle(Oe3SheetAnchor.Hidden, latestReduced)
        } catch (cancelled: CancellationException) {
            if (generation == state.intentGeneration) state.settle(original, latestReduced)
            throw cancelled
        }
    }
    BoxWithConstraints(modifier.imePadding().navigationBarsPadding().clipToBounds()) {
        val heightPx = constraints.maxHeight.toFloat()
        if (!constraints.hasBoundedHeight || heightPx <= 0f) return@BoxWithConstraints
        val interactive = state.anchor != Oe3SheetAnchor.Hidden
        val driver = rememberDraggableState { state.dragBy(it, heightPx) }
        val flying by remember(state) { derivedStateOf { state.isFlying } }
        val lastFrame = rememberGraphicsLayer()
        val controls = if (interactive) Modifier.draggable(driver, Orientation.Vertical,
            startDragImmediately = flying, onDragStarted = { state.grab() },
            onDragStopped = { state.release(it, heightPx, density.density, reduced) })
            .semantics {
                customActions = listOf(
                    CustomAccessibilityAction("展开") { state.settle(Oe3SheetAnchor.Expanded, reduced); true },
                    CustomAccessibilityAction("半屏") { state.settle(Oe3SheetAnchor.Half, reduced); true },
                    CustomAccessibilityAction("收起预览") { state.settle(Oe3SheetAnchor.Peek, reduced); true },
                    CustomAccessibilityAction("关闭") { state.settle(Oe3SheetAnchor.Hidden, reduced); true },
                )
            } else Modifier.clearAndSetSemantics { }
        Box(Modifier.fillMaxSize().graphicsLayer {
            translationY = state.offset * heightPx
            scaleX = if (reduced) 1f else 1f - OeMotion.NAV_PILL_STRETCH_MAX * state.backProgress
        }.then(controls)) {
            // Keep only a drawing during dismissal. No child (including a clickable slot or
            // TextField) can intercept hits, retain IME focus, or remain in the semantics tree.
            if (interactive) Box(Modifier.fillMaxSize().drawWithContent {
                lastFrame.record { this@drawWithContent.drawContent() }
                drawLayer(lastFrame)
            }, content = content)
            else {
                Spacer(Modifier.fillMaxSize().drawWithContent { drawLayer(lastFrame) })
                // The retiring sheet's leading grab strip stays draggable while visible.
                // The rest is paint only, so even a formerly clickable body passes taps through.
                if (flying) Spacer(Modifier.fillMaxWidth().height(Oe3Sizes.minTouchTarget)
                    .draggable(driver, Orientation.Vertical, startDragImmediately = true,
                        onDragStarted = { state.grab() },
                        onDragStopped = { state.release(it, heightPx, density.density, reduced) }))
            }
        }
    }
}
