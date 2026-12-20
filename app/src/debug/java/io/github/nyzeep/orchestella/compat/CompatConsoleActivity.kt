package io.github.nyzeep.orchestella.compat

import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.nyzeep.orchestella.CompatTerminalPane
import io.github.nyzeep.orchestella.ui.design.tokens.OeFonts
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3BackButton
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Button
import io.github.nyzeep.orchestella.ui.screens.theme.TerminalBackgroundState
import io.github.nyzeep.orchestella.ui.screens.theme.rememberTerminalBackground
import io.github.nyzeep.orchestella.ui.shell.setOe3HostContent
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** Private activity. Its only input is the user's own terminal or script editor. */
class CompatConsoleActivity : ComponentActivity() {
    private val console by viewModels<CompatConsoleModel>()

    internal fun handleTerminalInput(event: CompatLineEditor.Event) {
        console.handle(event, ::finish) {
            startActivity(Intent(this, CompatVulkanActivity::class.java))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setOe3HostContent {
            val context = LocalContext.current
            val store = remember(context) { ThemeStore(context) }
            val wallpaper by rememberTerminalBackground(store.resolvedTerminalWallpaperUri())
            Surface(Modifier.fillMaxSize()) {
                Box(Modifier.safeDrawingPadding().imePadding()) {
                    if (console.editing) {
                        ScriptEditor(console)
                    } else {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { CompatTerminalPane(this@CompatConsoleActivity, console) },
                            onReset = null,
                            onRelease = { it.release() },
                            update = { pane ->
                                pane.refresh(console.frame, (wallpaper as? TerminalBackgroundState.Loaded)?.bitmap)
                            },
                        )
                    }
                }
            }
        }
    }
}

internal class CompatConsoleModel(application: Application) : AndroidViewModel(application) {
    val buffer = CompatTerminalBuffer()
    val editor = CompatLineEditor()
    private var session = CompatSession(application)
    var frame by mutableIntStateOf(0)
        private set
    var busy by mutableStateOf(false)
        private set
    var disconnected by mutableStateOf(false)
        private set
    var editing by mutableStateOf(false)
        private set
    var draft by mutableStateOf(CompatScript.EXAMPLE)
    private var lastLoaded: String? = null
    private var lastCommand: CompatResult? = null
    val ready get() = !busy && !disconnected

    init { perform(null, null) }

    fun redraw() {
        if (ready && !editing) buffer.draw(editor)
        frame++
    }

    fun handle(event: CompatLineEditor.Event, close: () -> Unit, openViewer: () -> Unit) {
        when (event) {
            CompatLineEditor.Edit -> redraw()
            CompatLineEditor.Eof -> close()
            CompatLineEditor.Clear -> { buffer.clear(); redraw() }
            CompatLineEditor.Interrupt -> { buffer.notice("^C"); redraw() }
            is CompatLineEditor.Rejected -> { buffer.notice(event.message); redraw() }
            CompatLineEditor.Viewer -> {
                buffer.begin("vkview")
                val cwd = lastCommand?.cwd ?: "/home"
                val result = try {
                    openViewer()
                    CompatResult(0, "", 0L, cwd)
                } catch (_: RuntimeException) {
                    CompatResult(1, "无法打开 Vulkan 视图。", 0L, cwd)
                }
                lastCommand = result
                buffer.finish(result)
                redraw()
            }
            is CompatLineEditor.Submit -> when (event.command.trim()) {
                "exit" -> close()
                "clear" -> { buffer.clear(); redraw() }
                "edit" -> edit()
                "" -> { buffer.begin(""); buffer.finish(CompatResult(0, "", 0, lastCommand?.cwd ?: "/home")); redraw() }
                else -> perform(event.command, null)
            }
        }
    }

    fun retry() {
        if (!disconnected || busy) return
        editor.reset()
        lastCommand = null
        session = CompatSession(getApplication())
        disconnected = false
        perform(null, null)
    }

    private fun disconnect() {
        session.close()
        disconnected = true
        buffer.notice("轻量会话已断开，请点按「重连」。")
    }

    fun edit() {
        if (!ready) return
        if (lastLoaded != null && draft != lastLoaded) {
            editing = true
            return
        }
        busy = true
        viewModelScope.launch {
            try {
                val file = withContext(Dispatchers.IO) { session.readScript() }
                draft = if (file.exitCode == 0) file.output else CompatScript.EXAMPLE
                lastLoaded = draft
                editing = true
            } catch (_: IOException) {
                disconnect()
            } finally {
                busy = false
                redraw()
            }
        }
    }

    fun leaveEditor() {
        editing = false
        redraw()
    }

    fun runDraft() {
        val write = CompatScript.writeCommand(draft) ?: return
        if (!ready) return
        editing = false
        perform("lua ${CompatScript.PATH}", write)
    }

    private fun perform(command: String?, write: String?) {
        busy = true
        if (command != null) buffer.begin(command)
        frame++
        viewModelScope.launch {
            try {
                var saved = false
                val result = withContext(Dispatchers.IO) {
                    if (write != null) {
                        val receipt = session.execute(write)
                        if (receipt.exitCode != 0) return@withContext receipt
                        saved = true
                    }
                    if (command == null) session.start() else session.execute(command)
                }
                if (saved) lastLoaded = draft
                if (command == null) buffer.connected() else {
                    if (write != null && !saved) buffer.notice("脚本保存失败，未执行。")
                    buffer.finish(if (command.trim() == "help" && result.exitCode == 0) {
                        result.copy(output = result.output +
                            "\nedit 编辑 Lua 脚本 · vkview 打开 Vulkan 视图\nclear 清屏 · exit 关闭会话")
                    } else result)
                    lastCommand = result
                }
            } catch (_: IOException) {
                disconnect()
            } finally {
                busy = false
                redraw()
            }
        }
    }

    fun lastResult(): String? = lastCommand?.let { "退出码 " + it.exitCode + " · 往返 " + it.elapsedUs + " µs" }

    override fun onCleared() = session.close()
}

@Composable
private fun ScriptEditor(model: CompatConsoleModel) {
    BackHandler(onBack = model::leaveEditor)
    val size = model.draft.toByteArray(Charsets.UTF_8).size
    val valid = CompatScript.writeCommand(model.draft) != null
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Oe3BackButton(onBack = model::leaveEditor, contentDescription = "返回终端")
            Spacer(Modifier.weight(1f))
            Oe3Button(text = "保存并运行", onClick = model::runDraft, enabled = valid)
        }
        OutlinedTextField(
            value = model.draft,
            onValueChange = { if (it.length <= 65536) model.draft = it },
            label = { Text(CompatScript.PATH) },
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = OeFonts.JetBrainsMono),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
            isError = !valid && model.draft.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().weight(1f),
        )
        Text(
            "$size / " + CompatScript.MAX_BYTES + " 字节 · 保存会覆盖此文件。仅运行可信脚本。",
            style = MaterialTheme.typography.bodySmall,
            color = if (size > CompatScript.MAX_BYTES) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 8.dp),
        )
    }
}
