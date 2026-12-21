package io.github.nyzeep.orchestella.compat

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.annotation.Keep
import androidx.annotation.WorkerThread
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3BackButton
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Button
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3ButtonStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The sample is a private pair of native Wayland endpoints in the Android host.
 * No display socket, path, pixels or executable can be supplied by a script. */
@Keep
internal object CompatWayland {
    const val WIDTH = 480
    const val HEIGHT = 300

    @JvmStatic private external fun renderNative(x: Int, y: Int): IntArray?

    @WorkerThread
    @Synchronized
    fun render(x: Int, y: Int): Bitmap? {
        if (x !in 0 until WIDTH || y !in 0 until HEIGHT) return null
        return try {
            System.loadLibrary("orchestella_wlshm")
            val pixels = renderNative(x, y)?.takeIf { it.size == WIDTH * HEIGHT } ?: return null
            Bitmap.createBitmap(pixels, WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        } catch (_: LinkageError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }
}

@Composable
internal fun WaylandPanel(onClose: (Boolean) -> Unit) {
    var x by rememberSaveable { mutableIntStateOf(322) }
    var y by rememberSaveable { mutableIntStateOf(82) }
    var revision by remember { mutableIntStateOf(0) }
    var image by remember { mutableStateOf<Bitmap?>(null) }
    var busy by remember { mutableStateOf(true) }
    val close = { onClose(image != null) }
    BackHandler(onBack = close)
    LaunchedEffect(revision) {
        val targetX = x
        val targetY = y
        image = withContext(Dispatchers.Default) { CompatWayland.render(targetX, targetY) }
        busy = false
    }
    fun move(nextX: Int, nextY: Int) {
        if (busy) return
        x = nextX.coerceIn(0, CompatWayland.WIDTH - 1)
        y = nextY.coerceIn(0, CompatWayland.HEIGHT - 1)
        busy = true
        revision++
    }

    val frame = image
    val header: @Composable () -> Unit = {
        Row(Modifier.widthIn(max = 720.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Oe3BackButton(onBack = close, contentDescription = "返回终端")
            Text("Wayland 窗口", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
        }
    }
    val preview: @Composable (Modifier) -> Unit = { modifier ->
        if (frame != null) {
            Image(
                frame.asImageBitmap(), contentDescription = "山间月色，月亮位于横坐标 $x、纵坐标 $y",
                contentScale = ContentScale.FillBounds,
                modifier = modifier.aspectRatio(CompatWayland.WIDTH.toFloat() / CompatWayland.HEIGHT)
                    .clip(MaterialTheme.shapes.large).pointerInput(Unit) {
                        detectTapGestures { point ->
                            move((point.x * CompatWayland.WIDTH / size.width).toInt(),
                                (point.y * CompatWayland.HEIGHT / size.height).toInt())
                        }
                    },
            )
        }
    }
    val controls: @Composable () -> Unit = {
        if (frame != null) {
            Text("轻触画面，移动月亮。", style = MaterialTheme.typography.bodyLarge)
            Text("随包单窗口 · wl_shm 双缓冲 · 480 × 300", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Oe3Button("移动月亮", { if (x > 240) move(117, 61) else move(322, 82) },
                enabled = !busy, style = Oe3ButtonStyle.Tonal)
        } else if (busy) {
            Text("正在等待窗口重绘…")
        } else {
            Text("未能完成 Wayland 共享内存提交。可重试或返回终端。", color = MaterialTheme.colorScheme.error)
            Oe3Button("重试", { move(x, y) }, style = Oe3ButtonStyle.Tonal)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp)) {
        val sideWidth = landscapeFrameWidth(maxWidth.value, maxHeight.value)
        if (frame != null && sideWidth > 0f) {
            Row(
                Modifier.fillMaxSize(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally),
            ) {
                preview(Modifier.width(sideWidth.dp))
                Column(
                    Modifier.weight(1f, fill = false).widthIn(max = 312.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    header()
                    controls()
                }
            }
        } else {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                header()
                preview(Modifier.widthIn(max = 720.dp).fillMaxWidth())
                controls()
            }
        }
    }
}

/** Inputs are usable dp after insets and padding. Reserve a 208 dp rail and its gap. */
internal fun landscapeFrameWidth(width: Float, height: Float): Float {
    if (width <= height || width < 448f || height < 140f) return 0f
    val ratio = CompatWayland.WIDTH.toFloat() / CompatWayland.HEIGHT
    return minOf(height * ratio, width - 224f, 720f)
}
