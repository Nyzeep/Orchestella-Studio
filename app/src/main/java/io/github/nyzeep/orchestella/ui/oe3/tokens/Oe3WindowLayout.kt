package io.github.nyzeep.orchestella.ui.oe3.tokens

import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Single source of truth for responsive, font-scale-aware pane layout decisions.
 *
 * Replaces fragmented per-screen width thresholds (`600.dp`, `700.dp`, `720.dp`)
 * so large accessibility fonts (130%–200%) naturally avoid cramped multi-column
 * splits while wide tablets/desktops retain structured two-pane compositions.
 */
@Immutable
data class Oe3WindowLayout(
    val width: Dp,
    val height: Dp,
    val fontScale: Float,
) {
    /** Effective width adjusted softly for extreme accessibility font scaling. */
    val effectiveWidth: Dp
        get() = width / fontScale.coerceIn(1f, 1.5f)

    /** True when two-pane workspace layouts have comfortable breathing room. */
    val isWideWorkspace: Boolean
        get() = width >= WIDE_WORKSPACE_MIN_DP.dp && effectiveWidth >= EFFECTIVE_WIDE_MIN_DP.dp

    /** True on compact narrow phones (<= 360dp) or when large fonts tighten horizontal flow. */
    val isNarrowOrScaled: Boolean
        get() = width <= NARROW_WIDTH_DP.dp || fontScale >= LARGE_FONT_THRESHOLD

    /** True on short landscape viewports where vertical chrome should stay tight. */
    val isCompactHeight: Boolean
        get() = height > 0.dp && height < COMPACT_HEIGHT_DP.dp

    companion object {
        const val WIDE_WORKSPACE_MIN_DP = 600
        const val EFFECTIVE_WIDE_MIN_DP = 520
        const val NARROW_WIDTH_DP = 360
        const val COMPACT_HEIGHT_DP = 480
        const val LARGE_FONT_THRESHOLD = 1.3f

        fun of(width: Dp, height: Dp, fontScale: Float): Oe3WindowLayout =
            Oe3WindowLayout(width = width, height = height, fontScale = fontScale.coerceAtLeast(1f))
    }
}
