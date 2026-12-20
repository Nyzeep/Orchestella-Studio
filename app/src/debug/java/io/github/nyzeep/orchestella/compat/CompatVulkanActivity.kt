package io.github.nyzeep.orchestella.compat

import android.app.Application
import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.nyzeep.orchestella.ui.design.tokens.OeFonts
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3BackButton
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Button
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3ButtonStyle
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Card
import io.github.nyzeep.orchestella.ui.shell.setOe3HostContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.math.roundToInt

/** Private companion to the terminal. No external intents, file names or shader inputs. */
class CompatVulkanActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setOe3HostContent {
            Surface(Modifier.fillMaxSize()) {
                Column(
                    Modifier.safeDrawingPadding().verticalScroll(rememberScrollState())
                        .widthIn(max = 720.dp).padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    var revision by remember { mutableIntStateOf(0) }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Oe3BackButton(onBack = { finish() }, contentDescription = "返回终端")
                        Text("数据绘图", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        Oe3Button("重新读取", { revision++ }, style = Oe3ButtonStyle.Tonal)
                    }
                    key(revision) {
                        var result by remember { mutableStateOf<PlotInput?>(null) }
                        LaunchedEffect(Unit) {
                            result = withContext(Dispatchers.IO) { readInput(application) }
                        }
                        when (val input = result) {
                            null -> Text("正在读取轻量 Linux 数据…")
                            is PlotInput.Error -> Text(input.detail, color = MaterialTheme.colorScheme.error)
                            is PlotInput.Ready -> SeriesChart(input.series)
                        }
                    }
                    Oe3Card(Modifier.fillMaxWidth()) {
                        Text("绘制自己的数据", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "在终端把 2 至 2,048 个数写入 ${VulkanSeries.PATH}，用空格或换行分隔。再输入 vkview。以下示例会覆盖该文件。",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Spacer(Modifier.height(12.dp))
                        SelectionContainer {
                            Text(
                                "echo 2 7 4 9 5 > ${VulkanSeries.PATH}\nvkview",
                                fontFamily = OeFonts.JetBrainsMono,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
    }
}

private sealed interface PlotInput {
    data class Ready(val series: VulkanSeries) : PlotInput
    data class Error(val detail: String) : PlotInput
}

private fun readInput(app: Application): PlotInput = try {
    // Ask the Linux path mapper. Reading from a Java File here would bypass its
    // traversal, symlink and size checks. Never use the sample for a bad file.
    CompatSession(app).use { session ->
        session.start()
        val file = session.execute("cat " + VulkanSeries.PATH)
        val example = file.exitCode == 1 && file.output == "No such file or directory"
        val result = if (example) session.execute(VulkanSeries.EXAMPLE) else file
        if (result.exitCode != 0) {
            PlotInput.Error(if (example) "无法运行 Lua 示例。" else "无法读取 ${VulkanSeries.PATH}，请检查文件和大小。")
        } else {
            VulkanSeries.parse(result.output, example)?.let(PlotInput::Ready)
                ?: PlotInput.Error("数据格式有误。请用空格或换行分隔 2 至 2,048 个有限数值。")
        }
    }
} catch (_: IOException) {
    PlotInput.Error("无法连接轻量 Linux。请返回终端重连后再试。")
}

@Composable
private fun SeriesChart(data: VulkanSeries) {
    val ink = MaterialTheme.colorScheme.primary
    val background = MaterialTheme.colorScheme.surface
    val radius = with(LocalDensity.current) { 1.15.dp.toPx().coerceIn(0.75f, 8f) }
    val hardware = LocalView.current.isHardwareAccelerated
    var pixels by remember { mutableStateOf(IntSize.Zero) }
    var point by rememberSaveable { mutableIntStateOf(data.values.lastIndex / 2) }
    val index = point.coerceIn(data.values.indices)
    val source = if (data.example) "Lua 示例" else VulkanSeries.PATH
    Oe3Card(Modifier.fillMaxWidth()) {
        Text(source, style = MaterialTheme.typography.titleMedium)
        Text(
            "共 ${data.values.size} 个点  ·  最低 ${VulkanSeries.format(data.low)}  ·  最高 ${VulkanSeries.format(data.high)}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        key(data, pixels, radius, ink, background, hardware) {
            var image by remember { mutableStateOf<Bitmap?>(null) }
            var complete by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                if (pixels.width < 1 || pixels.height < 1) return@LaunchedEffect
                if (hardware) {
                    image = withContext(Dispatchers.Default) {
                        VulkanPlot.render(data, pixels.width, pixels.height, radius, ink.toArgb(), background.toArgb())
                    }
                }
                complete = true
            }
            Box(
                Modifier.fillMaxWidth().height(216.dp).clip(MaterialTheme.shapes.medium)
                    .background(background)
                    .onSizeChanged { pixels = IntSize(it.width.coerceAtMost(2048), it.height.coerceAtMost(2048)) }
                    .pointerInput(data) {
                        detectTapGestures { tap ->
                            point = (tap.x / size.width * data.y.lastIndex).roundToInt()
                        }
                    },
            ) {
                val frame = image
                if (frame != null) {
                    Image(
                        frame.asImageBitmap(), null, Modifier.matchParentSize(),
                        contentScale = ContentScale.FillBounds,
                    )
                } else {
                    FallbackCurve(data, ink, radius, Modifier.matchParentSize())
                }
                Canvas(Modifier.matchParentSize()) {
                    val pos = Offset(size.width * index / data.y.lastIndex, size.height * data.y[index])
                    drawLine(ink.copy(alpha = 0.45f), pos.copy(y = 0f), pos.copy(y = size.height), 1.dp.toPx())
                    drawCircle(background, 6.dp.toPx(), pos)
                    drawCircle(ink, 4.dp.toPx(), pos)
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                when {
                    image != null -> "Vulkan 硬件绘制"
                    complete -> "兼容绘制 · 当前无法使用 Vulkan"
                    else -> "正在准备 Vulkan…"
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(16.dp))
        Text(
            "第 ${index + 1} 个点   ${VulkanSeries.format(data.values[index])}",
            style = MaterialTheme.typography.titleMedium,
        )
        Slider(
            value = index.toFloat(),
            onValueChange = { point = it.roundToInt() },
            valueRange = 0f..data.y.lastIndex.toFloat(),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun FallbackCurve(data: VulkanSeries, color: Color, radius: Float, modifier: Modifier) {
    Canvas(modifier) {
        val line = Path()
        line.moveTo(0f, size.height * data.y.first())
        for (i in 1..data.y.lastIndex) line.lineTo(size.width * i / data.y.lastIndex, size.height * data.y[i])
        drawPath(line, color, style = Stroke(width = 2f * radius))
    }
}
