package io.github.nyzeep.orchestella.ui.shell

import androidx.compose.animation.core.tween
import androidx.compose.ui.unit.IntOffset
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3MotionTokens

/** Shared timing and offset calculations used by the step transition contract. */
object Oe3PageTransitionSpec {

    /** Slide distance as a fraction of the page width (wizard steps). */
    const val SLIDE_DISTANCE_FRACTION = 0.25f

    /** The 220ms easeInOut page fade, from the token. */
    fun fade(motion: Oe3MotionTokens) = tween<Float>(
        durationMillis = motion.pageFade.durationMillis,
        easing = motion.pageFade.easing,
    )

    /** The 300ms decelerate page slide, from the token. */
    fun slide(motion: Oe3MotionTokens) = tween<IntOffset>(
        durationMillis = motion.pageSlide.durationMillis,
        easing = motion.pageSlide.easing,
    )

    /** Outgoing fade-through window: 90ms emphasized-accelerate. */
    fun exitFade(motion: Oe3MotionTokens) = tween<Float>(
        durationMillis = motion.pageFadeExit.durationMillis,
        easing = motion.pageFadeExit.easing,
    )

    /** Incoming fade-through window: 210ms emphasized-decelerate, delayed past the exit window. */
    fun enterFade(motion: Oe3MotionTokens) = tween<Float>(
        durationMillis = motion.pageFadeEnter.durationMillis,
        easing = motion.pageFadeEnter.easing,
        delayMillis = motion.pageFadeEnterDelayMillis,
    )

    /** Outgoing slide for the fade-through timeline (same 90ms window). */
    fun exitSlide(motion: Oe3MotionTokens) = tween<IntOffset>(
        durationMillis = motion.pageFadeExit.durationMillis,
        easing = motion.pageFadeExit.easing,
    )

    /** Incoming slide for the fade-through timeline (210ms, delayed past the exit window). */
    fun enterSlide(motion: Oe3MotionTokens) = tween<IntOffset>(
        durationMillis = motion.pageFadeEnter.durationMillis,
        easing = motion.pageFadeEnter.easing,
        delayMillis = motion.pageFadeEnterDelayMillis,
    )

    /**
     * Travel direction between two tabs: +1 when the target tab sits to the
     * right, -1 to the left, 0 when the tab does not change.
     */
    fun slideDirection(fromOrdinal: Int, toOrdinal: Int): Int =
        (toOrdinal - fromOrdinal).coerceIn(-1, 1)

    /** Start offset of the entering page, toward the direction of travel. */
    fun slideOffsetX(pageWidth: Int, direction: Int): Int =
        (pageWidth * SLIDE_DISTANCE_FRACTION).toInt() * direction

    /** Exit offset of the leaving page, moving away from the entering page. */
    fun exitSlideOffsetX(pageWidth: Int, direction: Int): Int =
        -slideOffsetX(pageWidth, direction)

    /** W2-03 pager: the entering page starts fully off-screen on the travel side. */
    fun enterSweepStartOffsetX(pageWidth: Int, direction: Int): Int =
        pageWidth * direction

    /** W2-03 pager: the leaving page sweeps fully out toward the opposite side. */
    fun exitSweepTargetOffsetX(pageWidth: Int, direction: Int): Int =
        -pageWidth * direction
}
