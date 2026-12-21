package io.github.nyzeep.orchestella.compat

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.annotation.Keep
import androidx.annotation.WorkerThread
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3BackButton
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Button
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3ButtonStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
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

/** Dragging outside the image stays on the edge until release. */
internal fun waylandPoint(x: Float, y: Float, width: Int, height: Int): IntOffset? {
    if (width <= 0 || height <= 0 || !x.isFinite() || !y.isFinite()) return null
    return IntOffset(
        (x * CompatWayland.WIDTH / width).toInt().coerceIn(0, CompatWayland.WIDTH - 1),
        (y * CompatWayland.HEIGHT / height).toInt().coerceIn(0, CompatWayland.HEIGHT - 1),
    )
}

@Composable
internal fun WaylandPanel(onClose: (Boolean) -> Unit) {
    var x by rememberSaveable { mutableIntStateOf(322) }
    var y by rememberSaveable { mutableIntStateOf(82) }
    var retry by remember { mutableIntStateOf(0) }
    var image by remember { mutableStateOf<Bitmap?>(null) }
    var shown by remember { mutableStateOf(IntOffset.Zero) }
    var failed by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    val close = { onClose(image != null) }
    BackHandler(onBack = close)
    LaunchedEffect(retry) {
        // Serialise the private native sessions. Keep at most one newer
        // position while rendering, including the final pointer release.
        failed = false
        snapshotFlow { IntOffset(x, y) }.conflate().collect { point ->
            val next = withContext(Dispatchers.Default) { CompatWayland.render(point.x, point.y) }
            failed = next == null
            if (next != null) {
                shown = point
                image = next
            }
            delay(32)
        }
    }
    fun move(nextX: Int, nextY: Int) {
        x = nextX.coerceIn(0, CompatWayland.WIDTH - 1)
        y = nextY.coerceIn(0, CompatWayland.HEIGHT - 1)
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
                frame.asImageBitmap(), contentDescription = "山间月色，月亮位于横坐标 ${shown.x}、纵坐标 ${shown.y}",
                contentScale = ContentScale.FillBounds,
                modifier = modifier.aspectRatio(CompatWayland.WIDTH.toFloat() / CompatWayland.HEIGHT)
                    .clip(MaterialTheme.shapes.large)
                    .then(if (focused) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, MaterialTheme.shapes.large)
                        else Modifier)
                    .focusRequester(focus)
                    .onFocusChanged { focused = it.isFocused }
                    .onPreviewKeyEvent { event ->
                        val step = when (event.key) {
                            Key.DirectionLeft -> IntOffset(-8, 0)
                            Key.DirectionRight -> IntOffset(8, 0)
                            Key.DirectionUp -> IntOffset(0, -8)
                            Key.DirectionDown -> IntOffset(0, 8)
                            else -> return@onPreviewKeyEvent false
                        }
                        if (event.type == KeyEventType.KeyDown) move(x + step.x, y + step.y)
                        true
                    }
                    .focusable()
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            focus.requestFocus()
                            var change = down
                            while (!change.isConsumed) {
                                waylandPoint(change.position.x, change.position.y, size.width, size.height)
                                    ?.let { move(it.x, it.y) }
                                change.consume()
                                if (!change.pressed) break
                                change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            }
                        }
                    },
            )
        }
    }
    val controls: @Composable () -> Unit = {
        if (failed) {
            Text("未能完成 Wayland 共享内存提交。可重试或返回终端。", color = MaterialTheme.colorScheme.error)
            Oe3Button("重试", { retry++ }, style = Oe3ButtonStyle.Tonal)
        } else if (frame != null) {
            Text("轻触、拖动或用方向键移动月亮。", style = MaterialTheme.typography.bodyLarge)
            Text("wl_shm · 480 × 300\n坐标  ${shown.x}, ${shown.y}", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            val home = x == 322 && y == 82
            Oe3Button(if (home) "移动月亮" else "恢复初始位置",
                { if (home) move(117, 61) else move(322, 82) }, style = Oe3ButtonStyle.Tonal)
        } else {
            Text("正在等待窗口重绘…")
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
