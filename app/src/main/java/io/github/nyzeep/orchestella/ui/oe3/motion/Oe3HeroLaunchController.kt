package io.github.nyzeep.orchestella.ui.oe3.motion

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import io.github.nyzeep.orchestella.ui.design.tokens.OeMotion
import io.github.nyzeep.orchestella.ui.oe3.tokens.OeSpring

sealed interface Oe3HeroPhase {
    data object Idle : Oe3HeroPhase
    data class Pressing(val cardId: String) : Oe3HeroPhase
    data class Lifting(val cardId: String, val progress: Float?) : Oe3HeroPhase
    data class HandedOff(val cardId: String) : Oe3HeroPhase
    data class ReboundingFailure(val cardId: String, val reason: String) : Oe3HeroPhase
}

/** Bind attempt callbacks to their receipt; late results cannot repaint a newer launch of the same card. */
@Stable
class Oe3HeroLaunchController internal constructor(
    private val lift: Oe3InterruptibleTransitionState,
    private val reduced: () -> Boolean,
) {
    class Attempt internal constructor(val cardId: String)
    var phase by mutableStateOf<Oe3HeroPhase>(Oe3HeroPhase.Idle)
        private set
    var sourceBounds: Rect? by mutableStateOf(null)
        private set
    private var active: Attempt? = null
    val liftFraction: Float get() = lift.value.coerceIn(0f, 1f)

    fun press(cardId: String, bounds: Rect? = null) {
        if (active != null) return
        sourceBounds = bounds
        phase = Oe3HeroPhase.Pressing(cardId)
    }
    fun cancelPress() {
        if (phase is Oe3HeroPhase.Pressing) phase = Oe3HeroPhase.Idle
    }
    fun launch(cardId: String, bounds: Rect? = null, start: (Attempt) -> Unit) {
        if (active?.cardId == cardId) return // one coordinator request per in-flight attempt
        val receipt = Attempt(cardId)
        active = receipt
        sourceBounds = bounds ?: sourceBounds.takeIf { (phase as? Oe3HeroPhase.Pressing)?.cardId == cardId }
        phase = Oe3HeroPhase.Lifting(cardId, null)
        lift.moveTo(1f, reduced())
        start(receipt)
    }
    fun progress(attempt: Attempt, value: Float) {
        if (attempt === active && value.isFinite()) phase = Oe3HeroPhase.Lifting(attempt.cardId, value.coerceIn(0f, 1f))
    }
    fun finish(attempt: Attempt, error: String? = null) {
        if (attempt !== active) return
        active = null
        phase = if (error == null) Oe3HeroPhase.HandedOff(attempt.cardId)
            else Oe3HeroPhase.ReboundingFailure(attempt.cardId, error)
        lift.moveTo(0f, reduced())
    }
}

@Composable
fun rememberOe3HeroLaunchController(reduced: Boolean): Oe3HeroLaunchController {
    val lift = rememberOe3Transition(0f, OeSpring.HeroMorph)
    val policy = rememberUpdatedState(reduced)
    val controller = remember(lift) { Oe3HeroLaunchController(lift) { policy.value } }
    SideEffect { if (reduced) lift.moveTo(lift.target, reduced = true) }
    return controller
}

/** The card is its own anchored layer: never place a second full-screen card over the destination. */
@Composable
fun Oe3HeroCardFeedback(
    controller: Oe3HeroLaunchController,
    cardId: String,
    reduced: Boolean,
    highlight: Color,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.(bounds: Rect?) -> Unit,
) {
    var bounds by remember { mutableStateOf<Rect?>(null) }
    val ownsLift = when (val phase = controller.phase) {
        is Oe3HeroPhase.Lifting -> phase.cardId == cardId
        is Oe3HeroPhase.ReboundingFailure -> phase.cardId == cardId
        is Oe3HeroPhase.HandedOff -> phase.cardId == cardId
        else -> false
    }
    Box(modifier.onGloballyPositioned { bounds = it.boundsInRoot() }.graphicsLayer {
        val scale = if (ownsLift && !reduced) 1f + (OeMotion.HOLD_PREVIEW_SCALE - 1f) * controller.liftFraction else 1f
        scaleX = scale; scaleY = scale
    }.drawWithContent {
        drawContent()
        if (ownsLift) drawRect(highlight.copy(alpha = OeMotion.HERO_HIGHLIGHT_ALPHA * controller.liftFraction))
    }) { content(bounds) }
}
