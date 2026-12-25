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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.github.nyzeep.orchestella.flutterbridge.CompatLaunchPolicy
import io.github.nyzeep.orchestella.ui.design.tokens.OeFonts
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3BackButton
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Button
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3ButtonStyle
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal enum class WaylandMode(val command: String, val label: String) {
    LINUX_CLIENT("wlclient", "Linux 客户端"),
    HOST_SAMPLE("wlview", "宿主示例"),
}

/**
 * Hosts two strictly distinct wl_shm modes:
 *  - wlclient: real persistent Linux musl user-space child process over AF_UNIX
 *    socketpair + sealed memfd pool + single-pass copy into one reusable Bitmap.
 *  - wlview: legacy in-process Android host sample retained for regression.
 * Neither provides generic Linux GPU / Vulkan acceleration.
 */
@Keep
internal object CompatWayland {
    const val WIDTH = 480
    const val HEIGHT = 300
    const val BTN_LEFT = 0x110

    @JvmStatic private external fun renderNative(x: Int, y: Int): IntArray?
    @JvmStatic private external fun startClientNative(loader: String, args: Array<String>): Long
    @JvmStatic private external fun stepClientNative(token: Long, bitmap: Bitmap, timeoutMs: Int): Int
    @JvmStatic private external fun pointerClientNative(token: Long, type: Int, x: Int, y: Int, button: Int, state: Int): Boolean
    @JvmStatic private external fun keyClientNative(token: Long, keycode: Int, state: Int): Boolean
    @JvmStatic private external fun closeClientNative(token: Long)

    @Volatile private var loaded = false

    private fun ensureLoaded(): Boolean {
        if (loaded) return true
        return try {
            System.loadLibrary("orchestella_wlshm")
            loaded = true
            true
        } catch (_: LinkageError) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    @WorkerThread
    @Synchronized
    fun render(x: Int, y: Int): Bitmap? {
        if (x !in 0 until WIDTH || y !in 0 until HEIGHT) return null
        if (!ensureLoaded()) return null
        return try {
            val pixels = renderNative(x, y)?.takeIf { it.size == WIDTH * HEIGHT } ?: return null
            Bitmap.createBitmap(pixels, WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        } catch (_: LinkageError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    class ClientSession(private val token: Long, val bitmap: Bitmap) : AutoCloseable {
        @WorkerThread fun step(timeoutMs: Int = 16): Int = stepClientNative(token, bitmap, timeoutMs)
        @WorkerThread fun movePointer(x: Int, y: Int): Boolean =
            pointerClientNative(token, 0, x.coerceIn(0, WIDTH - 1), y.coerceIn(0, HEIGHT - 1), 0, 0)
        @WorkerThread fun buttonPointer(x: Int, y: Int, down: Boolean): Boolean =
            pointerClientNative(token, 1, x.coerceIn(0, WIDTH - 1), y.coerceIn(0, HEIGHT - 1), BTN_LEFT, if (down) 1 else 0)
        @WorkerThread fun sendKey(evdevCode: Int, down: Boolean): Boolean =
            keyClientNative(token, evdevCode, if (down) 1 else 0)
        override fun close() = closeClientNative(token)
    }

    @WorkerThread
    fun startLinuxClient(directory: File, themeArgs: Array<String>): ClientSession? {
        if (!ensureLoaded()) return null
        val install = try {
            CompatLinuxImages.inspectEntry(directory, "wlclient")
        } catch (_: IOException) {
            return null
        }
        val token = try {
            startClientNative(install.loader.absolutePath, themeArgs)
        } catch (_: LinkageError) {
            0L
        } catch (_: SecurityException) {
            0L
        }
        if (token == 0L) return null
        val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        return ClientSession(token, bitmap)
    }
}

/** Format an ARGB color int as strict #RRGGBB for wlclient theme synchronization. */
internal fun waylandHexColor(argb: Int): String = String.format("#%06X", argb and 0xFFFFFF)

/** Map Compose keys to Linux evdev keycodes (linux/input-event-codes.h). */
internal fun waylandEvdevKey(key: Key): Int? = when (key) {
    Key.DirectionLeft -> 105
    Key.DirectionRight -> 106
    Key.DirectionUp -> 103
    Key.DirectionDown -> 108
    Key.W -> 17
    Key.A -> 30
    Key.S -> 31
    Key.D -> 32
    Key.Tab -> 15
    Key.Spacebar -> 57
    Key.R -> 19
    Key.Q -> 16
    Key.Escape -> 1
    else -> null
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
internal fun WaylandPanel(
    initialMode: WaylandMode = WaylandMode.LINUX_CLIENT,
    onClose: (Boolean) -> Unit,
) {
    var mode by rememberSaveable(initialMode) { mutableStateOf(initialMode) }
    var x by rememberSaveable { mutableIntStateOf(322) }
    var y by rememberSaveable { mutableIntStateOf(82) }
    var retry by remember { mutableIntStateOf(0) }
    var image by remember { mutableStateOf<Bitmap?>(null) }
    var frameRev by remember { mutableIntStateOf(0) }
    var shown by remember { mutableStateOf(IntOffset(240, 148)) }
    var failed by remember { mutableStateOf<String?>(null) }
    var activeSession by remember { mutableStateOf<CompatWayland.ClientSession?>(null) }
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val store = remember(context) { ThemeStore(context) }
    val theme = remember(store) { store.resolve() }
    val bgHex = waylandHexColor(theme.terminalBackground)
    val surfaceHex = waylandHexColor(MaterialTheme.colorScheme.surfaceVariant.toArgb())
    val fgHex = waylandHexColor(MaterialTheme.colorScheme.onSurface.toArgb())
    val accentHex = waylandHexColor(MaterialTheme.colorScheme.primary.toArgb())
    val mutedHex = waylandHexColor(MaterialTheme.colorScheme.onSurfaceVariant.toArgb())
    val close = { onClose(image != null) }
    BackHandler(onBack = close)

    LaunchedEffect(mode, retry) {
        failed = null
        image = null
        activeSession = null
        if (mode == WaylandMode.HOST_SAMPLE) {
            snapshotFlow { IntOffset(x, y) }.conflate().collect { point ->
                val next = withContext(Dispatchers.Default) { CompatWayland.render(point.x, point.y) }
                failed = if (next == null) "未能完成宿主 Wayland 共享内存示例提交。" else null
                if (next != null) {
                    shown = point
                    image = next
                    frameRev++
                }
                delay(32)
            }
        } else {
            val directory = CompatLaunchPolicy.shell(context)?.parentFile
            if (directory == null) {
                failed = "未找到受信任的随包运行目录。"
                return@LaunchedEffect
            }
            val session = withContext(Dispatchers.IO) {
                CompatWayland.startLinuxClient(
                    directory,
                    arrayOf("--bg", bgHex, "--surface", surfaceHex, "--fg", fgHex, "--accent", accentHex, "--muted", mutedHex),
                )
            }
            if (session == null) {
                failed = "未能启动独立 Linux Wayland 客户端（需 memfd_create 与 seccomp 支持）。可切换宿主示例对照。"
                return@LaunchedEffect
            }
            activeSession = session
            try {
                while (isActive) {
                    val rc = withContext(Dispatchers.IO) { session.step(16) }
                    if (rc > 0) {
                        image = session.bitmap
                        frameRev++
                    } else if (rc == -1) {
                        close()
                        break
                    } else if (rc < -1) {
                        failed = "Wayland 客户端协议或共享内存校验异常。"
                        break
                    }
                }
            } finally {
                activeSession = null
                withContext(Dispatchers.IO) { session.close() }
            }
        }
    }

    fun move(nextX: Int, nextY: Int) {
        x = nextX.coerceIn(0, CompatWayland.WIDTH - 1)
        y = nextY.coerceIn(0, CompatWayland.HEIGHT - 1)
    }

    fun sendLinuxKey(code: Int) {
        val s = activeSession ?: return
        if (code == 1) { close(); return }
        Thread {
            s.sendKey(code, true)
            s.sendKey(code, false)
        }.start()
    }

    val frame = image
    val header: @Composable () -> Unit = {
        Row(Modifier.widthIn(max = 720.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Oe3BackButton(onBack = close, contentDescription = "返回终端")
            Text(
                if (mode == WaylandMode.LINUX_CLIENT) "Wayland 客户端" else "Wayland 示例",
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge,
            )
            Oe3Button(
                if (mode == WaylandMode.LINUX_CLIENT) "宿主示例" else "Linux 进程",
                { mode = if (mode == WaylandMode.LINUX_CLIENT) WaylandMode.HOST_SAMPLE else WaylandMode.LINUX_CLIENT },
                style = Oe3ButtonStyle.Text,
            )
        }
    }
    val preview: @Composable (Modifier) -> Unit = { modifier ->
        if (frame != null) {
            key(frameRev) {
                Image(
                    frame.asImageBitmap(),
                    contentDescription = if (mode == WaylandMode.LINUX_CLIENT) {
                        "独立 Linux musl 进程渲染的 Wayland 窗口，坐标 ${shown.x}, ${shown.y}"
                    } else {
                        "山间月色，月亮位于横坐标 ${shown.x}、纵坐标 ${shown.y}"
                    },
                    contentScale = ContentScale.FillBounds,
                    modifier = modifier.aspectRatio(CompatWayland.WIDTH.toFloat() / CompatWayland.HEIGHT)
                        .clip(MaterialTheme.shapes.large)
                        .border(
                            if (focused) 2.dp else 1.dp,
                            if (focused) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                            MaterialTheme.shapes.large,
                        )
                        .focusRequester(focus)
                        .onFocusChanged { focused = it.isFocused }
                        .onPreviewKeyEvent { event ->
                            if (event.key == Key.Escape && event.type == KeyEventType.KeyDown) {
                                close()
                                return@onPreviewKeyEvent true
                            }
                            if (mode == WaylandMode.LINUX_CLIENT) {
                                val code = waylandEvdevKey(event.key) ?: return@onPreviewKeyEvent false
                                if (event.type == KeyEventType.KeyDown) sendLinuxKey(code)
                                return@onPreviewKeyEvent true
                            }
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
                        .pointerInput(mode, activeSession) {
                            awaitEachGesture {
                                val down = awaitFirstDown()
                                focus.requestFocus()
                                val session = activeSession
                                waylandPoint(down.position.x, down.position.y, size.width, size.height)?.let { pt ->
                                    shown = pt
                                    if (mode == WaylandMode.LINUX_CLIENT && session != null) {
                                        session.buttonPointer(pt.x, pt.y, true)
                                    } else move(pt.x, pt.y)
                                }
                                var change = down
                                while (!change.isConsumed) {
                                    waylandPoint(change.position.x, change.position.y, size.width, size.height)
                                        ?.let { pt ->
                                            shown = pt
                                            if (mode == WaylandMode.LINUX_CLIENT && session != null) {
                                                if (change.pressed) session.movePointer(pt.x, pt.y)
                                                else session.buttonPointer(pt.x, pt.y, false)
                                            } else move(pt.x, pt.y)
                                        }
                                    change.consume()
                                    if (!change.pressed) break
                                    change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                }
                            }
                        },
                )
            }
        }
    }
    val controls: @Composable () -> Unit = {
        val error = failed
        if (error != null) {
            Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            Oe3Button("重试", { retry++ }, style = Oe3ButtonStyle.Tonal)
        } else if (frame != null) {
            Text(
                if (mode == WaylandMode.LINUX_CLIENT) "拖动、方向键/WASD 移动，Tab 切卡，Space 网格，R 重置，Esc 返回。"
                else "轻触、拖动或用方向键移动月亮。",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                if (mode == WaylandMode.LINUX_CLIENT) {
                    "wl_shm · 独立 Linux musl 进程 · memfd 单拷贝\n480 × 300 · 坐标 ${shown.x}, ${shown.y} · 非 GPU 加速"
                } else {
                    "wl_shm · 宿主内私有示例（与 vkview 独立）\n480 × 300 · 坐标 ${shown.x}, ${shown.y}"
                },
                fontFamily = OeFonts.JetBrainsMono,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (mode == WaylandMode.LINUX_CLIENT) {
                    Oe3Button("切卡 (Tab)", { sendLinuxKey(15) }, style = Oe3ButtonStyle.Tonal)
                    Oe3Button("网格 (Space)", { sendLinuxKey(57) }, style = Oe3ButtonStyle.Tonal)
                    Oe3Button("重置 (R)", { sendLinuxKey(19) }, style = Oe3ButtonStyle.Text)
                } else {
                    val home = x == 322 && y == 82
                    Oe3Button(
                        if (home) "移动月亮" else "恢复初始位置",
                        { if (home) move(117, 61) else move(322, 82) },
                        style = Oe3ButtonStyle.Tonal,
                    )
                }
            }
        } else {
            Text("正在启动 Wayland 会话并等待首帧…")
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
