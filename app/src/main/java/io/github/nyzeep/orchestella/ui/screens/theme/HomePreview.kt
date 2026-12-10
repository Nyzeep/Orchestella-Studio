package io.github.nyzeep.orchestella.ui.screens.theme

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.drawWithCache
import io.github.nyzeep.orchestella.ui.oe3.glass.rememberOe3GlassGuard
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Glass
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import io.github.nyzeep.orchestella.R
import io.github.nyzeep.orchestella.ui.design.tokens.OeMotion
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3DotMatrixBackdrop
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Ring
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3SegmentedTelemetryBar
import io.github.nyzeep.orchestella.ui.oe3.components.oe3OpticalSurfaceRim
import io.github.nyzeep.orchestella.ui.oe3.components.workspaceHeroLight
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3DistroIcons
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3Icon
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3Icons
import io.github.nyzeep.orchestella.ui.oe3.theme.LocalOe3Motion
import io.github.nyzeep.orchestella.ui.oe3.tokens.HomePreviewBlockKind
import io.github.nyzeep.orchestella.ui.oe3.tokens.HomePreviewSpec
import io.github.nyzeep.orchestella.ui.theme.AppTheme
import io.github.nyzeep.orchestella.ui.theme.SurfaceOpacity
import io.github.nyzeep.orchestella.ui.theme.ThemeColors
import kotlin.math.min

/**
 * The miniature workstation page. Structure comes only from [HomePreviewSpec];
 * colours come from [homePreviewColors], i.e. the same Oe3 roles as the real
 * page. The 300 ms colour tween is the spec's theme-transition duration and
 * collapses to a snap when motion is reduced.
 */
@Composable
fun HomePreview(
    theme: AppTheme,
    pureBlack: Boolean,
    cornerDp: Int,
    surfaceOpacityPercent: Int = SurfaceOpacity.DEFAULT_PERCENT,
    glass: GlassOption = GlassOption.None,
    navStyle: NavStyleOption = NavStyleOption.Floating,
    fontFamily: FontFamily = FontFamily.Default,
    reduceMotion: Boolean = false,
    contentDescription: String? = null,
    modifier: Modifier = Modifier,
) {
    val effectiveReduceMotion = reduceMotion || LocalOe3Motion.current.themeTween.durationMillis <= 0
    // The miniature is a color proof, not a second backdrop scene. Accessibility wins here too.
    val previewGlass = if (glass != GlassOption.None && rememberOe3GlassGuard().requiresSolid) GlassOption.None else glass
    val target = homePreviewColors(theme, pureBlack, surfaceOpacityPercent, previewGlass)
    val colors = animatedColors(target, effectiveReduceMotion)
    val cardRadius by animateDpAsState(
        targetValue = min(cornerDp, 24).dp,
        animationSpec = if (effectiveReduceMotion) {
            snap()
        } else {
            tween(OeMotion.THEME_TWEEN_MS, easing = OeMotion.standardEasing)
        },
        label = "previewCardRadius",
    )

    Box(
        modifier = modifier
            .testTag("theme-preview:home")
            .width(HomePreviewSpec.WIDTH_DP.dp)
            .aspectRatio(HomePreviewSpec.ASPECT_RATIO)
            .clip(RoundedCornerShape(HomePreviewSpec.CORNER_DP.dp))
            .background(Color(colors.background))
            .then(
                if (contentDescription != null) {
                    Modifier.semantics { this.contentDescription = contentDescription }
                } else {
                    Modifier
                },
            ),
    ) {
        Oe3DotMatrixBackdrop(
            primaryColor = colors.primary,
            accentColor = colors.accent,
            inkColor = colors.onSurface,
            isDark = theme.isDark,
            pureBlack = pureBlack && theme.isDark,
            reducedMotion = true,
            active = false,
            ambientHalo = false,
            topClearance = 24.dp,
        )
        Column(Modifier.fillMaxSize()) {
            HomePreviewSpec.blocks.forEach { block ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(block.heightFraction.coerceAtLeast(0.001f)),
                ) {
                    when (block.kind) {
                        HomePreviewBlockKind.Title -> PreviewTitle(colors, fontFamily)
                        HomePreviewBlockKind.Meta -> PreviewMeta(colors, theme.isDark, pureBlack && theme.isDark, fontFamily)
                        HomePreviewBlockKind.HeroCard -> PreviewHero(colors, theme.isDark, pureBlack && theme.isDark, cardRadius, fontFamily)
                        HomePreviewBlockKind.StorageRing -> PreviewStorage(colors, theme.isDark, pureBlack && theme.isDark, cardRadius, fontFamily)
                        HomePreviewBlockKind.Metrics -> PreviewMetrics(colors, theme.isDark, pureBlack && theme.isDark, cardRadius, fontFamily)
                        HomePreviewBlockKind.RecentInstances -> PreviewRecent(colors, theme.isDark, pureBlack && theme.isDark, cardRadius, fontFamily)
                    }
                }
            }
        }
        AnimatedContent(
            targetState = navStyle to previewGlass,
            modifier = Modifier.align(Alignment.BottomCenter),
            transitionSpec = {
                if (effectiveReduceMotion) {
                    EnterTransition.None togetherWith ExitTransition.None
                } else {
                    fadeIn(tween(OeMotion.PREVIEW_DOCK_SWITCH_MS, easing = OeMotion.standardEasing)) togetherWith
                        fadeOut(tween(OeMotion.PREVIEW_DOCK_SWITCH_MS, easing = OeMotion.standardEasing))
                }
            },
            label = "previewNavStyle",
        ) { (style, level) ->
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.BottomCenter,
            ) {
                if (style == NavStyleOption.Floating) {
                    FloatingNav(colors, Modifier.padding(bottom = 7.dp), level, theme.isDark)
                } else {
                    FixedNav(colors, glass = level, dark = theme.isDark)
                }
            }
        }
    }
}

@Composable
private fun animatedColors(target: HomePreviewColors, reduceMotion: Boolean): HomePreviewColors {
    var fromColors by remember { mutableStateOf(target) }
    var toColors by remember { mutableStateOf(target) }
    val progress = remember { Animatable(1f) }

    LaunchedEffect(target, reduceMotion) {
        if (reduceMotion) {
            if (progress.value < 1f || fromColors != target || toColors != target) {
                fromColors = target
                toColors = target
                progress.snapTo(1f)
            }
            return@LaunchedEffect
        }
        if (target == toColors) return@LaunchedEffect
        fromColors = lerpHomePreviewColors(fromColors, toColors, progress.value)
        toColors = target
        progress.snapTo(0f)
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(OeMotion.THEME_TWEEN_MS, easing = OeMotion.standardEasing),
        )
    }
    return lerpHomePreviewColors(fromColors, toColors, progress.value)
}

private fun lerpHomePreviewColors(
    from: HomePreviewColors,
    to: HomePreviewColors,
    fraction: Float,
): HomePreviewColors {
    if (fraction <= 0f || from == to) return if (fraction <= 0f) from else to
    if (fraction >= 1f) return to
    fun blend(a: Int, b: Int): Int = lerp(Color(a), Color(b), fraction).toArgb()
    return HomePreviewColors(
        background = blend(from.background, to.background),
        surface = blend(from.surface, to.surface),
        surfaceRaised = blend(from.surfaceRaised, to.surfaceRaised),
        surfaceHigh = blend(from.surfaceHigh, to.surfaceHigh),
        onSurface = blend(from.onSurface, to.onSurface),
        onSurfaceVariant = blend(from.onSurfaceVariant, to.onSurfaceVariant),
        primary = blend(from.primary, to.primary),
        primaryContainer = blend(from.primaryContainer, to.primaryContainer),
        onPrimary = blend(from.onPrimary, to.onPrimary),
        accent = blend(from.accent, to.accent),
        ringTrack = blend(from.ringTrack, to.ringTrack),
        navFill = blend(from.navFill, to.navFill),
    )
}

@Composable
private fun PreviewTitle(colors: HomePreviewColors, fontFamily: FontFamily) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 10.dp)
            .padding(top = 7.dp),
    ) {
        Text(
            text = "工作站",
            style = TextStyle(fontFamily = fontFamily, fontSize = 9.sp, lineHeight = 11.sp),
            color = Color(colors.onSurface),
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Clip,
        )
    }
}

@Composable
private fun PreviewMeta(colors: HomePreviewColors, isDark: Boolean, pureBlack: Boolean, fontFamily: FontFamily) {
    val shape = RoundedCornerShape(6.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp)
            .clip(shape)
            .background(Color(colors.surface))
            .oe3OpticalSurfaceRim(shape, isDark, pureBlack)
            .padding(horizontal = 5.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Box(Modifier.size(3.dp).clip(CircleShape).background(Color(colors.primary)))
        Text(
            text = "2 个实例 · 1 个运行中",
            style = TextStyle(fontFamily = fontFamily, fontSize = 4.5.sp, lineHeight = 6.sp, fontFeatureSettings = "tnum"),
            color = Color(colors.onSurfaceVariant),
            maxLines = 1,
            overflow = TextOverflow.Clip,
        )
    }
}

@Composable
private fun PreviewHero(colors: HomePreviewColors, isDark: Boolean, pureBlack: Boolean, cardRadius: Dp, fontFamily: FontFamily) {
    // The real hero is opaque even when the user's other preview surfaces are translucent.
    val surface = colors.surface or 0xFF000000.toInt()
    val raised = colors.surfaceRaised or 0xFF000000.toInt()
    val identityFill = ThemeColors.blend(raised, colors.surfaceHigh or 0xFF000000.toInt(), 0.16f)
    val caption = TextStyle(fontFamily = fontFamily, fontSize = 5.sp, lineHeight = 6.sp)
    val heroShape = RoundedCornerShape(cardRadius)
    // The preview frame has a fixed aspect ratio; reclaim decorative space, not text height.
    val rowInset = if (LocalDensity.current.fontScale > 1.3f) 2.dp else 5.dp
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 8.dp, vertical = 3.dp)
            .clip(heroShape)
            .workspaceHeroLight(surface, colors.primary, colors.onSurface, colors.onSurfaceVariant, pureBlack)
            .oe3OpticalSurfaceRim(heroShape, isDark, pureBlack, emphasized = true)
            .padding(horizontal = 7.dp, vertical = rowInset),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.workspace_resume), modifier = Modifier.weight(1f),
                style = caption, color = Color(colors.onSurfaceVariant), fontWeight = FontWeight.SemiBold,
            )
            Row(
                Modifier.background(Color(colors.primaryContainer), RoundedCornerShape(4.dp))
                    .padding(horizontal = 3.dp, vertical = 1.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Box(Modifier.size(3.dp).background(Color(colors.primary), CircleShape))
                Text(stringResource(R.string.ui3_dashboard_status_running), style = caption,
                    color = Color(ThemeColors.readable(colors.onSurface, colors.primaryContainer)))
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(18.dp).background(Color(colors.primaryContainer), RoundedCornerShape(5.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Oe3Icon(Oe3DistroIcons.of("ubuntu"), contentDescription = null, modifier = Modifier.size(11.dp),
                    tint = Color(ThemeColors.readable(colors.primary, colors.primaryContainer, 3.0)))
            }
            Spacer(Modifier.width(4.dp))
            Column {
                Text("Ubuntu 24.04", style = TextStyle(fontFamily = fontFamily, fontSize = 8.sp, lineHeight = 10.sp),
                    color = Color(colors.onSurface), fontWeight = FontWeight.SemiBold)
                Text(stringResource(R.string.ui3_dashboard_instance_specs, 4, 4096, 16),
                    style = caption, color = Color(colors.onSurfaceVariant))
            }
        }
        Row(
            modifier = Modifier
                .background(Color(identityFill), RoundedCornerShape(5.dp))
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Box(Modifier.width(1.5.dp).height(6.dp).clip(CircleShape).background(Color(colors.onSurfaceVariant)))
            Text(
                stringResource(R.string.ui3_hardware_engine_qemu),
                style = caption, color = Color(ThemeColors.readable(colors.onSurface, identityFill)),
                fontWeight = FontWeight.Medium,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                Modifier.weight(1f).background(Color(raised), CircleShape).padding(1.5.dp)
                    .background(Color(colors.primary), CircleShape).heightIn(min = 15.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Oe3Icon(Oe3Icons.Terminal, contentDescription = null, modifier = Modifier.size(8.dp), tint = Color(colors.onPrimary))
                Text(stringResource(R.string.ui3_dashboard_open_terminal), style = caption, color = Color(colors.onPrimary),
                    fontWeight = FontWeight.SemiBold)
            }
            Box(
                Modifier.size(16.dp).clip(RoundedCornerShape(5.dp)).background(Color(colors.surfaceHigh)),
                contentAlignment = Alignment.Center,
            ) {
                Oe3Icon(Oe3Icons.Config, contentDescription = null, modifier = Modifier.size(8.dp), tint = Color(colors.onSurface))
            }
        }
    }
}

@Composable
private fun PreviewStorage(colors: HomePreviewColors, isDark: Boolean, pureBlack: Boolean, cardRadius: Dp, fontFamily: FontFamily) {
    val cardShape = RoundedCornerShape(cardRadius)
    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 8.dp, vertical = 3.dp)
            .clip(cardShape)
            .background(Color(colors.surface))
            .oe3OpticalSurfaceRim(cardShape, isDark, pureBlack)
            .padding(horizontal = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.5.dp)) {
            Text(
                text = "存储",
                style = TextStyle(fontFamily = fontFamily, fontSize = 5.5.sp, lineHeight = 7.sp),
                color = Color(colors.onSurfaceVariant),
                maxLines = 1,
            )
            Text(
                text = "66 GB",
                style = TextStyle(fontFamily = fontFamily, fontSize = 9.sp, lineHeight = 11.sp, fontFeatureSettings = "tnum"),
                color = Color(colors.onSurface),
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
            Oe3SegmentedTelemetryBar(
                progress = 66f / 128f,
                activeColor = Color(colors.primary),
                trackColor = Color(colors.surfaceHigh),
                segments = 10,
                barHeight = 2.5.dp,
            )
            Text(
                text = "共 128 GB",
                style = TextStyle(fontFamily = fontFamily, fontSize = 4.5.sp, lineHeight = 5.5.sp),
                color = Color(colors.onSurfaceVariant),
                maxLines = 1,
            )
        }
        Oe3Ring(
            progress = 66f / 128f,
            diameter = 29.dp,
            ringWidth = 3.dp,
            color = Color(colors.primary),
            trackColor = Color(colors.ringTrack),
            contentDescription = null,
        ) {
            Text(
                text = "52%",
                style = TextStyle(fontFamily = fontFamily, fontSize = 6.sp, lineHeight = 8.sp, fontFeatureSettings = "tnum"),
                color = Color(colors.onSurface),
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun PreviewMetrics(colors: HomePreviewColors, isDark: Boolean, pureBlack: Boolean, cardRadius: Dp, fontFamily: FontFamily) {
    val cardShape = RoundedCornerShape(cardRadius)
    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 8.dp, vertical = 3.dp)
            .clip(cardShape)
            .background(Color(colors.surface))
            .oe3OpticalSurfaceRim(cardShape, isDark, pureBlack)
            .padding(6.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        PreviewMetric("CPU", "4 vCPU", 0.5f, colors.primary, colors, isDark, pureBlack, cardRadius, fontFamily, Modifier.weight(1f))
        PreviewMetric("内存", "5 GB", 0.625f, colors.accent, colors, isDark, pureBlack, cardRadius, fontFamily, Modifier.weight(1f))
    }
}

@Composable
private fun PreviewMetric(
    label: String,
    value: String,
    fraction: Float,
    barColor: Int,
    colors: HomePreviewColors,
    isDark: Boolean,
    pureBlack: Boolean,
    cardRadius: Dp,
    fontFamily: FontFamily,
    modifier: Modifier = Modifier,
) {
    val tileShape = RoundedCornerShape(cardRadius)
    Column(
        modifier = modifier
            .fillMaxHeight()
            .clip(tileShape)
            .background(Color(colors.surfaceRaised))
            .oe3OpticalSurfaceRim(tileShape, isDark, pureBlack)
            .padding(6.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.5.dp)) {
            Box(Modifier.size(3.dp).clip(CircleShape).background(Color(barColor)))
            Text(
                text = label,
                style = TextStyle(fontFamily = fontFamily, fontSize = 4.5.sp, lineHeight = 5.5.sp),
                color = Color(colors.onSurfaceVariant),
                maxLines = 1,
            )
        }
        Text(
            text = value,
            style = TextStyle(fontFamily = fontFamily, fontSize = 8.sp, lineHeight = 10.sp, fontFeatureSettings = "tnum"),
            color = Color(colors.onSurface),
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Clip,
        )
        Spacer(Modifier.height(3.dp))
        Oe3SegmentedTelemetryBar(
            progress = fraction,
            activeColor = Color(barColor),
            trackColor = Color(colors.surfaceHigh),
            segments = 8,
            barHeight = 3.dp,
        )
    }
}

@Composable
private fun PreviewRecent(colors: HomePreviewColors, isDark: Boolean, pureBlack: Boolean, cardRadius: androidx.compose.ui.unit.Dp, fontFamily: FontFamily) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 8.dp)
            .padding(top = 2.dp, bottom = 31.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        PreviewRecentRow("Debian 12", "已停止", colors, isDark, pureBlack, cardRadius, fontFamily)
        PreviewRecentRow("Alpine 3.20", "已停止", colors, isDark, pureBlack, cardRadius, fontFamily)
    }
}

@Composable
private fun PreviewRecentRow(
    name: String,
    status: String,
    colors: HomePreviewColors,
    isDark: Boolean,
    pureBlack: Boolean,
    cardRadius: androidx.compose.ui.unit.Dp,
    fontFamily: FontFamily,
) {
    val rowShape = RoundedCornerShape(cardRadius)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(18.dp)
            .clip(rowShape)
            .background(Color(colors.surface))
            .oe3OpticalSurfaceRim(rowShape, isDark, pureBlack)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = name,
            modifier = Modifier.weight(1f),
            style = TextStyle(fontFamily = fontFamily, fontSize = 4.5.sp, lineHeight = 5.5.sp),
            color = Color(colors.onSurface),
            maxLines = 1,
            overflow = TextOverflow.Clip,
        )
        Text(
            text = status,
            style = TextStyle(fontFamily = fontFamily, fontSize = 4.sp, lineHeight = 5.sp),
            color = Color(colors.onSurfaceVariant),
            maxLines = 1,
        )
    }
}

@Composable
private fun FloatingNav(colors: HomePreviewColors, modifier: Modifier = Modifier, glass: GlassOption, dark: Boolean) {
    Row(
        modifier = modifier
            .testTag("theme-preview:nav-floating")
            .width(146.dp)
            .height(22.dp)
            .clip(RoundedCornerShape(50))
            .previewChrome(colors, glass, dark)
            .padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NavItems(colors)
    }
}

/** Fixed bar: full width, flush to the bottom edge, no floating margin. */
@Composable
private fun FixedNav(colors: HomePreviewColors, modifier: Modifier = Modifier, glass: GlassOption, dark: Boolean) {
    Row(
        modifier = modifier
            .testTag("theme-preview:nav-fixed")
            .fillMaxWidth()
            .height(28.dp)
            .previewChrome(colors, glass, dark)
            .padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NavItems(colors)
    }
}

private fun Modifier.previewChrome(colors: HomePreviewColors, glass: GlassOption, dark: Boolean): Modifier {
    val fill = background(Color(colors.navFill))
    if (glass == GlassOption.None) return fill
    return fill.drawWithCache {
        val peak = if (dark) Oe3Glass.DARK_RIM_HIGHLIGHT_ALPHA else Oe3Glass.LIGHT_RIM_HIGHLIGHT_ALPHA
        val rim = Brush.horizontalGradient(listOf(Color.Transparent, Color.White.copy(alpha = peak), Color.Transparent))
        onDrawBehind { drawRect(rim, size = androidx.compose.ui.geometry.Size(size.width, 1.dp.toPx())) }
    }
}

@Composable
private fun NavItems(colors: HomePreviewColors) {
    repeat(5) { index ->
        val selected = index == 0
        Box(
            modifier = Modifier
                .width(if (selected) 34.dp else 14.dp)
                .height(16.dp)
                .clip(RoundedCornerShape(50))
                .background(if (selected) Color(colors.surfaceHigh) else Color.Transparent),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(if (selected) 4.dp else 3.dp)
                    .clip(CircleShape)
                    .background(
                        if (selected) Color(colors.primary) else Color(colors.onSurfaceVariant),
                    ),
            )
        }
    }
}
