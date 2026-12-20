package io.github.nyzeep.orchestella.compat

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** An internal, non-exported console. No command or path is accepted from an Intent. */
class CompatConsoleActivity : ComponentActivity() {
    private val console by viewModels<CompatConsoleModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF80DDC7))) {
                Surface(Modifier.fillMaxSize()) {
                    Console(console, ::finish)
                }
            }
        }
    }
}

internal class CompatConsoleModel(application: Application) : AndroidViewModel(application) {
    private var session = CompatSession(application)
    var busy by mutableStateOf(false)
        private set
    var disconnected by mutableStateOf(false)
        private set
    var cwd by mutableStateOf("/home")
        private set
    val history = mutableStateListOf<Pair<String, CompatResult>>()

    init { submit(null) }

    fun submit(command: String?) {
        if (busy || command != null && (disconnected || command.isBlank())) return
        busy = true
        if (disconnected) session = CompatSession(getApplication())
        disconnected = false
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    if (command == null) session.start() else session.execute(command)
                }
                val prompt = if (command == null) "Linux ARM64" else "$cwd $ $command"
                history.add(prompt to result)
                while (history.size > 64) history.removeAt(0)
                cwd = result.cwd
            } catch (_: IOException) {
                session.close()
                disconnected = true
            } finally {
                busy = false
            }
        }
    }

    override fun onCleared() = session.close()
}

@Composable
private fun Console(model: CompatConsoleModel, onBack: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var input by rememberSaveable { mutableStateOf("") }
    val ready = !model.busy && !model.disconnected
    val list = rememberLazyListState()
    val latest = model.history.lastOrNull()
    LaunchedEffect(latest) {
        if (latest != null) list.scrollToItem(model.history.lastIndex)
    }
    fun send() {
        if (ready && input.isNotBlank()) {
            model.submit(input)
            input = ""
        }
    }
    Column(Modifier.safeDrawingPadding().imePadding().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("轻量 Linux", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = onBack) { Text("关闭会话") }
        }
        Text("实验版 · 共享 Android 内核，仅支持内置命令和随包程序。文件保存在应用内。",
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list,
            contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(model.history.size) { index ->
                val (prompt, result) = model.history[index]
                Text(prompt, fontFamily = FontFamily.Monospace, color = colors.primary)
                if (result.output.isNotEmpty()) {
                    SelectionContainer { Text(result.output, fontFamily = FontFamily.Monospace) }
                }
                Text("退出码 ${result.exitCode}  ·  往返 ${result.elapsedUs} µs",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (result.exitCode == 0) colors.onSurfaceVariant else colors.error)
            }
        }
        if (model.disconnected) {
            Text("会话无法连接，请重新启动。", color = colors.error)
            Button(onClick = { model.submit(null) }) { Text("重新启动") }
        } else {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (sample in listOf("help", "uname -a", "ls /", "wc /etc/os-release", "bench")) {
                    AssistChip(onClick = { model.submit(sample) }, enabled = ready,
                        label = { Text(sample, fontFamily = FontFamily.Monospace) })
                }
            }
            Row(Modifier.padding(bottom = 8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                OutlinedTextField(input, { if (it.length <= 4096) input = it },
                    modifier = Modifier.weight(1f).onPreviewKeyEvent {
                        if (it.type == KeyEventType.KeyDown && it.key == Key.Enter) {
                            send()
                            true
                        } else false
                    },
                    singleLine = true, label = { Text(model.cwd) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send, autoCorrectEnabled = false),
                    keyboardActions = KeyboardActions(onSend = { send() }))
                TextButton(onClick = ::send, enabled = ready && input.isNotBlank()) { Text("运行") }
            }
        }
    }
}
