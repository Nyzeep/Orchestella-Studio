package io.github.nyzeep.orchestella.ui.oe3.motion

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3GlassTabs
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.oe3.tokens.OeSpring
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog

/** Five interactive review lanes. No fake call is wired to the real launch coordinator. */
@Preview(name = "可打断的工作区反馈", showBackground = true, widthDp = 380, heightDp = 700)
@Composable
internal fun Oe3MotionPlaygroundPreviews() {
    var reduced by remember { mutableStateOf(false) }
    Oe3Theme(theme = ThemeCatalog.mascotLight, reduceMotion = reduced) {
        var selected by remember { mutableIntStateOf(0) }
        val hero = rememberOe3HeroLaunchController(reduced)
        var receipt by remember { mutableStateOf<Oe3HeroLaunchController.Attempt?>(null) }
        val sheet = rememberOe3GlassSheetState(Oe3SheetAnchor.Peek)
        var expanded by remember { mutableStateOf(false) }
        val overlay = rememberOe3Transition(0f, OeSpring.SheetSettle)
        SideEffect { overlay.moveTo(if (expanded) 1f else 0f, reduced) }
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("体验实验台")
            Row { Text("0× 即时响应"); Switch(checked = reduced, onCheckedChange = { reduced = it }) }
            Oe3GlassTabs(listOf("实例", "存储", "状态"), selected, { selected = it })
            Row { Oe3LiveDot(Color(0xff118853), true, true, reduced); Text("  正在运行 · 演示实例") }
            Oe3HeroCardFeedback(hero, "preview", reduced, Color.Blue) { bounds ->
                Text("启动示例实例（长按预览）", Modifier.oe3HoldFeedback(reduced, Color.Blue, "预览",
                    onClick = { hero.launch("preview", bounds) { receipt = it } },
                    onHold = { hero.press("preview", bounds) }).padding(16.dp))
            }
            Row {
                TextButton(onClick = { receipt?.let { hero.progress(it, .5f) } }) { Text("进度 50%") }
                TextButton(onClick = { receipt?.let { hero.finish(it, "示例资源缺失") } }) { Text("模拟失败") }
                TextButton(onClick = { receipt?.let { hero.finish(it) } }) { Text("交接") }
            }
            when (val p = hero.phase) {
                is Oe3HeroPhase.ReboundingFailure -> Text(p.reason)
                is Oe3HeroPhase.Lifting -> p.progress?.let { LinearProgressIndicator(progress = { it }) } ?: Text("准备中")
                is Oe3HeroPhase.HandedOff -> Text("会话已交接")
                else -> Text("可启动")
            }
            Button(onClick = { expanded = !expanded }) { Text("反向切换浮层（可连点五次）") }
            Text("浮层预览", Modifier.graphicsLayer { alpha = overlay.value.coerceIn(0f, 1f) })
            Row { Oe3SheetAnchor.entries.forEach { anchor ->
                TextButton(onClick = { sheet.settle(anchor, reduced) }) {
                    Text(when (anchor) { Oe3SheetAnchor.Hidden -> "关闭"; Oe3SheetAnchor.Peek -> "预览"
                        Oe3SheetAnchor.Half -> "半屏"; Oe3SheetAnchor.Expanded -> "展开" })
                }
            } }
            Oe3AnchoredGlassSheet(sheet, reduced, Modifier.fillMaxWidth().height(176.dp)) {
                Box(Modifier.fillMaxSize().background(Color(0xffdce7fa)).padding(12.dp)) { Text("拖动或使用上方按钮落位") }
            }
        }
    }
}
