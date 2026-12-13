package io.github.nyzeep.orchestella.ui.oe3.motion

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.nyzeep.orchestella.ui.design.tokens.OeMotion
import io.github.nyzeep.orchestella.ui.oe3.tokens.OeSpring
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Main-thread physical coordinate. [target] changes in the input event; rendering is a
 * follower, not an acknowledgement. One animator per coordinate, also across reversals.
 */
@Stable
class Oe3InterruptibleTransitionState internal constructor(
    initial: Float,
    private val spec: SpringSpec<Float>,
    private val scope: CoroutineScope,
) {
    private val animator = Animatable(initial)
    private var job: Job? = null
    var value by mutableFloatStateOf(initial)
        private set
    var target by mutableFloatStateOf(initial)
        private set
    var velocity by mutableFloatStateOf(0f)
        private set

    /** Same target is idempotent; zero scale overrides even a flight to that same target. */
    fun moveTo(next: Float, reduced: Boolean = false, initialVelocity: Float = velocity): Boolean {
        require(next.isFinite() && initialVelocity.isFinite())
        val changed = target != next
        if (!reduced && !changed && (job?.isActive == true || value == next)) return false
        job?.cancel()
        target = next
        if (reduced || (value == next && initialVelocity == 0f)) {
            value = next
            velocity = 0f
            job = null
        } else {
            val start = value
            velocity = initialVelocity
            job = scope.launch {
                animator.snapTo(start)
                animator.animateTo(next, spec, initialVelocity = initialVelocity) {
                    this@Oe3InterruptibleTransitionState.value = this.value
                    this@Oe3InterruptibleTransitionState.velocity = this.velocity
                }
                value = next
                velocity = 0f
            }
        }
        return changed
    }

    /** A new pointer owns the currently drawn position, not the previous destination. */
    fun grab(at: Float = value) {
        require(at.isFinite())
        job?.cancel()
        job = null
        value = at
        target = at
        velocity = 0f
    }
}

@Composable
fun rememberOe3Transition(initial: Float, spring: SpringSpec<Float>): Oe3InterruptibleTransitionState {
    val scope = rememberCoroutineScope()
    return remember(scope, spring) { Oe3InterruptibleTransitionState(initial, spring, scope) }
}

/** An offscreen row must pass visible=false; leaving composition also disposes the infinite clock. */
@Composable
fun Oe3LiveDot(ink: Color, running: Boolean, visible: Boolean, reduced: Boolean, modifier: Modifier = Modifier) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val alpha = if (visible && running && !reduced && lifecycle.isAtLeast(Lifecycle.State.RESUMED)) {
        val loop = rememberInfiniteTransition(label = "instance running")
        loop.animateFloat(OeMotion.LIVE_PULSE_MIN_ALPHA, 1f,
            infiniteRepeatable(tween(OeMotion.LIVE_PULSE_PERIOD_MS / 2), RepeatMode.Reverse), label = "dot")
    } else null
    Canvas(modifier.size(OeMotion.LIVE_PULSE_MAX_DP.dp)) {
        drawCircle(ink, radius = minOf(size.minDimension, OeMotion.LIVE_PULSE_MAX_DP.dp.toPx()) / 2f,
            alpha = alpha?.value ?: 1f)
    }
}

/** Use the platform's accessibility-adjusted long-press timeout, not a competing fixed timer. */
fun Modifier.oe3HoldFeedback(
    reduced: Boolean, outline: Color, holdLabel: String, onClick: () -> Unit, onHold: () -> Unit,
): Modifier = composed {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    var confirmed by remember { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current
    LaunchedEffect(pressed) { if (!pressed) confirmed = false }
    val lift = rememberOe3Transition(1f, OeSpring.Press)
    SideEffect { lift.moveTo(if (confirmed && !reduced) OeMotion.HOLD_PREVIEW_SCALE else 1f, reduced) }
    this.graphicsLayer { scaleX = if (reduced) 1f else lift.value; scaleY = scaleX }
        .drawWithContent { drawContent(); if (confirmed) drawRect(outline, style = Stroke(1.dp.toPx())) }
        .combinedClickable(interactionSource = source, indication = LocalIndication.current,
            onLongClickLabel = holdLabel, hapticFeedbackEnabled = false, onLongClick = {
                confirmed = true
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onHold()
            }, onClick = onClick)
}
