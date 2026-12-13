package io.github.nyzeep.orchestella.ui.oe3.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.nyzeep.orchestella.ui.oe3.glass.*
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3ThemeValues
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3GlassLevel
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog

/** Debug-only deterministic contact sheet. Each isolated scene has one sibling source and one lens. */
@Composable
internal fun Oe3GlassMaterialGallery(tier: GlassTier) {
    Column(Modifier.fillMaxWidth().testTag("optics:board")) {
        listOf("纯色渐变", "纯黑 AMOLED", "高纹理").forEachIndexed { scene, title ->
            Row {
                listOf(false, true).forEach { dark ->
                    Oe3Theme(theme = if (dark) ThemeCatalog.mascotDark else ThemeCatalog.mascotLight,
                        glassLevel = Oe3GlassLevel.Standard, reduceMotion = true) {
                        val colors = Oe3ThemeValues.colors
                        val source = rememberOe3GlassState()
                        Column(Modifier.weight(1f).background(Color(colors.surface)).padding(5.dp)) {
                            Text("${if (dark) "暗" else "亮"} · $title · ${tier.name}", fontSize = 12.sp,
                                color = Color(colors.onSurface))
                            Box(Modifier.fillMaxWidth().height(84.dp).clipToBounds(), contentAlignment = Alignment.Center) {
                                Canvas(Modifier.fillMaxSize().oe3GlassSource(source)) {
                                    when (scene) {
                                        0 -> drawRect(Brush.verticalGradient(listOf(Color(colors.background), Color(colors.surfaceHigh))))
                                        1 -> drawRect(Color.Black)
                                        else -> {
                                            drawRect(Color(0xff20374c))
                                            val step = 8.dp.toPx()
                                            repeat(((size.width + size.height) / step).toInt() + 1) { i ->
                                                val x = i * step
                                                drawLine(if (i % 2 == 0) Color(0xffda9675) else Color(0xff6caca2),
                                                    Offset(x, 0f), Offset(x - size.height, size.height), step / 2f)
                                            }
                                        }
                                    }
                                }
                                CompositionLocalProvider(LocalOe3GlassTierOverride provides tier) {
                                    Oe3GlassTabs(listOf("实例", "指标", "存储"), selectedIndex = scene, onSelect = {},
                                        modifier = Modifier.padding(horizontal = 4.dp), backdrop = source)
                                }
                            }
                            // The scroll sample sits on an opaque reading plane, not inside the lens.
                            val scroll = rememberScrollState(initial = if (scene == 2) 14 else 0)
                            Text("工作站：Ubuntu 实例已恢复。\n存储与计算资源仅作预览。\n长文本不参与折射。",
                                modifier = Modifier.height(32.dp).verticalScroll(scroll),
                                color = Color(colors.onSurface), fontSize = 12.sp, lineHeight = 16.sp)
                        }
                    }
                }
            }
        }
    }
}

@Preview(name = "2×3 · L0", widthDp = 520, heightDp = 450)
@Composable private fun L0Gallery() = Oe3GlassMaterialGallery(GlassTier.L0)
@Preview(name = "2×3 · L1", widthDp = 520, heightDp = 450)
@Composable private fun L1Gallery() = Oe3GlassMaterialGallery(GlassTier.L1)
@Preview(name = "2×3 · L2", widthDp = 520, heightDp = 450)
@Composable private fun L2Gallery() = Oe3GlassMaterialGallery(GlassTier.L2)
