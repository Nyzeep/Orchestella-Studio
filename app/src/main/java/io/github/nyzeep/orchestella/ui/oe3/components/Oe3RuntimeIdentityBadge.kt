package io.github.nyzeep.orchestella.ui.oe3.components

import android.graphics.drawable.GradientDrawable
import android.widget.TextView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Shapes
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
    val stripShape = RoundedCornerShape(Oe3Shapes.sm)
}

/** Passive badge. The containing screen or strategy control owns any interaction. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Oe3RuntimeIdentityBadge(
    identity: RuntimeIdentity,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    emphasized: Boolean = true,
    inlineStrip: Boolean = false,
) {
    val colors = Oe3ThemeValues.colors
    val info = Oe3ThemeValues.info
    val identityColor = runtimeBadgeFill(identity, colors, ContextCompat.getColor(LocalContext.current, R.color.status_running))
    val fill = if (emphasized) identityColor else ThemeColors.blend(colors.surfaceRaised, identityColor, 0.16f)
    val ink = if (emphasized) ThemeColors.onColor(fill) else ThemeColors.readable(colors.onSurface, fill)
    if (inlineStrip && !emphasized) {
        val barColor = ThemeColors.readable(
            if (identity.strategy == ExecutionStrategy.SOFTWARE_VIRTUALIZATION || identity.strategy == null) {
                colors.onSurfaceVariant
            } else {
                identityColor
            },
            fill,
            3.0,
        )
        val mutedInk = ThemeColors.readable(colors.onSurfaceVariant, fill)
        Row(
            modifier = modifier
                .clip(RuntimeIdentityBadgeSpec.stripShape)
                .background(fill.oe3Color())
                .oe3OpticalSurfaceRim(RuntimeIdentityBadgeSpec.stripShape, info.isDark, info.pureBlack)
                .heightIn(min = 30.dp)
                .padding(horizontal = Oe3Spacing.sm, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(14.dp)
                    .clip(Oe3Shapes.pill)
                    .background(barColor.oe3Color()),
            )
            Spacer(Modifier.width(Oe3Spacing.xs))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(Oe3Spacing.xs),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (compact) identity.compactLabel else identity.label,
                    style = Oe3Typography.style(Oe3TextRole.BodyStrong),
                    color = ink.oe3Color(),
                )
                if (identity.graphicsLabel != null) {
                    Text(
                        text = "· ${identity.graphicsLabel}",
                        style = Oe3Typography.style(Oe3TextRole.Caption),
                        color = mutedInk.oe3Color(),
                    )
                }
            }
        }
        return
    }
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
