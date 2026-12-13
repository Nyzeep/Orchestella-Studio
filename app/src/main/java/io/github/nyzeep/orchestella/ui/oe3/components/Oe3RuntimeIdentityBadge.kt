package io.github.nyzeep.orchestella.ui.oe3.components

import android.graphics.drawable.GradientDrawable
import android.widget.TextView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import io.github.nyzeep.orchestella.ExecutionStrategyPresentation.RuntimeIdentity
import io.github.nyzeep.orchestella.R
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.ui.design.components.TerminalChrome
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3ThemeValues
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3ColorTokens
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Colors
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Sizes
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Spacing
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3TextRole
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Typography
import io.github.nyzeep.orchestella.ui.theme.ThemeApplier
import io.github.nyzeep.orchestella.ui.theme.ThemeColors
import io.github.nyzeep.orchestella.ui.theme.ThemeStore

/** Fixed 22.dp radius keeps multi-line runtime identity badges from clipping corners. */
private object RuntimeIdentityBadgeSpec {
    val shape = RoundedCornerShape(22.dp)
}

/** Passive badge. The containing screen or strategy control owns any interaction. */
@Composable
fun Oe3RuntimeIdentityBadge(
    identity: RuntimeIdentity,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    emphasized: Boolean = true,
) {
    val colors = Oe3ThemeValues.colors
    val identityColor = runtimeBadgeFill(identity, colors, ContextCompat.getColor(LocalContext.current, R.color.status_running))
    val fill = if (emphasized) identityColor else ThemeColors.blend(colors.surfaceRaised, identityColor, 0.16f)
    val ink = if (emphasized) ThemeColors.onColor(fill) else ThemeColors.readable(colors.onSurface, fill)
    Column(
        modifier = modifier
            .background(fill.oe3Color(), RuntimeIdentityBadgeSpec.shape)
            .heightIn(min = Oe3Sizes.sectionActionVisual)
            .padding(horizontal = Oe3Spacing.md, vertical = Oe3Spacing.xs),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = if (compact) identity.compactLabel else identity.label,
            style = Oe3Typography.style(Oe3TextRole.BodyStrong),
            color = ink.oe3Color(),
        )
        if (identity.graphicsLabel != null) {
            Text(
                text = identity.graphicsLabel,
                style = Oe3Typography.style(Oe3TextRole.Caption),
                color = if (emphasized) ink.oe3Color() else ThemeColors.readable(colors.onSurfaceVariant, fill).oe3Color(),
            )
        }
    }
}

/** Native rendering for the detail and terminal headers. Callers own the text layout. */
object Oe3RuntimeIdentityView {
    @JvmStatic
    @JvmOverloads
    fun bind(view: TextView, identity: RuntimeIdentity, text: String = identity.label, chrome: TerminalChrome? = null) {
        val colors = chrome?.colors ?: ThemeStore(view.context).let { Oe3Colors.resolve(it.resolve(), it.uiPureBlack()) }
        val fill = runtimeBadgeFill(identity, colors, ContextCompat.getColor(view.context, R.color.status_running))
        val ink = ThemeColors.onColor(fill)
        val radius = view.resources.getDimension(R.dimen.oe_btn_pill_radius)
        ThemeApplier.setRole(view, ThemeApplier.Role.PRESERVE)
        view.background = chrome?.surface(fill, radius, ink) ?: GradientDrawable().apply {
            cornerRadius = radius
            setColor(fill)
        }
        view.setTextColor(ink)
        view.text = text
    }
}

private fun runtimeBadgeFill(identity: RuntimeIdentity, colors: Oe3ColorTokens, success: Int): Int =
    when (identity.strategy) {
        ExecutionStrategy.USER_MODE_KERNEL -> colors.primary
        ExecutionStrategy.HARDWARE_VIRTUALIZATION -> success
        ExecutionStrategy.SOFTWARE_VIRTUALIZATION, null -> colors.surfaceHigh
    }
