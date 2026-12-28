package io.github.nyzeep.orchestella.compat

import android.app.Application
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.withResumed
import io.github.nyzeep.orchestella.CompatTerminalPane
import io.github.nyzeep.orchestella.BuildConfig
import io.github.nyzeep.orchestella.PhoneDocuments
import io.github.nyzeep.orchestella.ProjectTarget
import io.github.nyzeep.orchestella.ProjectWorkspace
import io.github.nyzeep.orchestella.ui.design.tokens.OeFonts
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3BackButton
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Button
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3ButtonSize
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3ButtonStyle
import io.github.nyzeep.orchestella.ui.screens.theme.TerminalBackgroundState
import io.github.nyzeep.orchestella.ui.screens.theme.rememberTerminalBackground
import io.github.nyzeep.orchestella.ui.shell.setOe3HostContent
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.IOException

private const val ALPINE_PACKAGE = "io.github.nyzeep.orchestella.qa.litealpine"

private fun alpineAvailable(app: Application): Boolean {
    if (!BuildConfig.IS_ISOLATED_QA_BUILD || app.packageName != "io.github.nyzeep.orchestella.qa.litefiles") return false
    return app.checkSelfPermission("$ALPINE_PACKAGE.OPEN") == PackageManager.PERMISSION_GRANTED &&
        app.packageManager.checkSignatures(app.packageName, ALPINE_PACKAGE) == PackageManager.SIGNATURE_MATCH
}

/** Private activity. Document results are accepted only for an outstanding user action. */
class CompatConsoleActivity : ComponentActivity() {
    private val console by viewModels<CompatConsoleModel>()
    private val projects = ProjectWorkspace(this)
    private val alpine = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        console.buffer.notice(when (it.resultCode) {
            RESULT_OK -> "Alpine 已停止，子进程已清退。"
            RESULT_FIRST_USER -> "未能进入 Alpine，子进程已清退。"
            else -> "未能确认 Alpine 会话状态。请先检查独立测试应用。"
        })
        console.redraw()
    }

    internal fun showFiles(directProjects: Boolean = false) {
        if (!console.ready || console.editing || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
        val target = console.projectTarget()
        if (directProjects) {
            projects.show(target)
            return
        }
        PhoneDocuments.show(
            this, "普通文件交换上限为 64 KiB。较大文件请选「项目目录与开发模板」，每个文件最多 4 MiB，合计 8 MiB。导入到 /home 后不会自动运行。",
            console::importFile, console::listFiles,
            onProjects = { projects.show(target) },
            onUsb = { projects.usb(target) },
        )
    }

    @Composable
    private fun PickDocument(request: FileStep.Picker) {
        // A stable key for rotation, a different key for every new request (including after process death).
        DisposableEffect(request) {
            val file = request.export
            val launcher = activityResultRegistry.register(request.key, ActivityResultContracts.StartActivityForResult()) {
                console.documentResult(request, if (it.resultCode == RESULT_OK) it.data else null)
            }
            val job = lifecycleScope.launch {
                lifecycle.withResumed {
                    if (console.fileStep !== request || !request.launchOnce()) return@withResumed
                    try {
                        val activity = this@CompatConsoleActivity
                        val intent = if (file == null) {
                            ActivityResultContracts.OpenDocument().createIntent(activity, arrayOf("*/*"))
                        } else {
                            ActivityResultContracts.CreateDocument(file.mime).createIntent(activity, file.name)
                        }
                        launcher.launch(intent)
                    } catch (_: RuntimeException) {
                        console.pickerUnavailable(request)
                    }
                }
            }
            onDispose {
                job.cancel()
                launcher.unregister()
            }
        }
    }

    internal fun handleTerminalInput(event: CompatLineEditor.Event) {
        val command = (event as? CompatLineEditor.Submit)?.command?.trim()
        if (command == "alpine" && alpineAvailable(application)) {
            if (!console.ready || console.editing) return
            console.buffer.notice("正在启动 Alpine 3.24.3 · 独立测试环境，不共享文件或授权。")
            console.redraw()
            try {
                alpine.launch(Intent().setClassName(
                    ALPINE_PACKAGE, "io.github.nyzeep.orchestella.qa.litesession.AlpineActivity",
                ))
            } catch (_: android.content.ActivityNotFoundException) {
                console.buffer.notice("未找到 Alpine 测试组件。")
                console.redraw()
            } catch (_: SecurityException) {
                console.buffer.notice("无法验证 Alpine 测试组件。")
                console.redraw()
            }
            return
        }
        if (command == "wlview" || command == "wlclient") {
            WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
            console.openWayland(if (command == "wlclient") WaylandMode.LINUX_CLIENT else WaylandMode.HOST_SAMPLE)
            return
        }
        if (command == "files" || command == "projects") {
            console.redraw()
            showFiles(directProjects = command == "projects")
            return
        }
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
                    if (console.viewingWayland) {
                        WaylandPanel(console.waylandMode, console::closeWayland)
                    } else if (console.editing) {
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
                        when (val step = console.fileStep) {
                            null -> Unit
                            is FileStep.Picker -> PickDocument(step)
                            else -> FileDialog(step, console::exportFile, console::saveHtml, console::dismissFiles)
                        }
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
    var viewingWayland by mutableStateOf(false)
        private set
    var waylandMode by mutableStateOf(WaylandMode.LINUX_CLIENT)
        private set
    var draft by mutableStateOf(CompatScript.EXAMPLE)
    var draftPath by mutableStateOf(CompatScript.PATH)
        private set
    private var lastLoaded = draft
    val hasUnsavedChanges get() = draft != lastLoaded
    private data class Draft(val loaded: String, val text: String)
    private val drafts = mutableMapOf<String, Draft>()
    private var lastCommand: CompatResult? = null
    var lastWaylandReceipt: WaylandCloseReceipt? = null
        private set
    private var currentStep by mutableStateOf<FileStep?>(null)
    var fileStep: FileStep?
        get() = currentStep
        private set(value) {
            currentStep = value
            redraw()
        }
    val ready get() = !busy && !disconnected && !viewingWayland && fileStep == null

    init { perform(null) }

    fun redraw() {
        if (ready && !editing) buffer.draw(editor)
        frame++
    }

    fun openWayland(mode: WaylandMode = WaylandMode.LINUX_CLIENT) {
        if (!ready || editing) return
        waylandMode = mode
        buffer.begin(mode.command)
        viewingWayland = true
    }

    fun closeWayland(receipt: WaylandCloseReceipt) {
        if (!viewingWayland) return
        viewingWayland = false
        lastWaylandReceipt = receipt
        val result = CompatResult(
            exitCode = receipt.terminalExitCode,
            output = receipt.formatTerminalLine(),
            elapsedUs = 0,
            cwd = lastCommand?.cwd ?: "/home",
        )
        lastCommand = result
        buffer.finish(result)
        redraw()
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
            is CompatLineEditor.Submit -> when (val command = event.command.trim()) {
                "exit" -> close()
                "clear" -> { buffer.clear(); redraw() }
                "edit" -> edit()
                "" -> { buffer.begin(""); buffer.finish(CompatResult(0, "", 0, lastCommand?.cwd ?: "/home")); redraw() }
                else -> if (command.startsWith("edit ")) edit(command.drop(5)) else perform(event.command)
            }
        }
    }

    fun retry() {
        if (!disconnected || busy || fileStep != null) return
        editor.reset()
        lastCommand = null
        session = CompatSession(getApplication())
        disconnected = false
        perform(null)
    }

    private fun disconnect(starting: Boolean = false) {
        session.close()
        disconnected = true
        buffer.notice(
            if (starting) "无法确认运行限制或打开工作区，轻量 Linux 未启动。请点按「重连」重试。"
            else "轻量会话已断开，请点按「重连」。",
        )
    }

    fun projectTarget(): ProjectTarget {
        val owner = session
        return owner.projectTarget {
            viewModelScope.launch {
                if (session === owner && !disconnected) {
                    disconnect()
                    redraw()
                }
            }
        }
    }

    fun importFile() {
        if (ready && !editing) fileStep = FileStep.Picker(session)
    }

    fun listFiles() {
        if (!ready || editing) return
        transfer("正在读取 /home…") { owner ->
            withContext(Dispatchers.IO) {
                val result = owner.transfer()
                when (result.exitCode) {
                    0 -> FileStep.Choose(CompatFiles.entries(result.data))
                    CompatFiles.TOO_LARGE -> FileStep.Message("文件列表过长", "请将部分文件移到子目录后重试。")
                    else -> FileStep.Message("无法列出文件", "请用 ls /home 检查目录后重试。")
                }
            }
        }
    }

    fun exportFile(name: String) {
        val choices = fileStep as? FileStep.Choose ?: return
        if (name !in choices.names || !CompatFiles.valid(name)) return
        transfer("正在读取文件…") { owner ->
            val result = withContext(Dispatchers.IO) { owner.transfer(name) }
            when (result.exitCode) {
                0 -> FileStep.Picker(owner, CompatExport.document(PhoneDocuments.Document(name, result.data)))
                CompatFiles.TOO_LARGE -> FileStep.Message("文件超过 64 KiB", "可将文件移到项目目录，再用 projects 导出项目。单个文件最多 4 MiB。")
                else -> FileStep.Message("无法读取文件", "请确认文件仍在 /home 中，再重新选择。")
            }
        }
    }

    fun saveHtml() {
        val offer = fileStep as? FileStep.Offer ?: return
        if (session.connected()) fileStep = FileStep.Picker(session, offer.html)
        else dismissFiles()
    }

    fun dismissFiles() {
        when (val step = fileStep) {
            is FileStep.Working -> {
                val notice = step.onCancel ?: return
                step.job?.cancel()
                fileStep = notice
                return
            }
            is FileStep.Picker -> return
            is FileStep.Offer -> step.html.close()
            else -> Unit
        }
        fileStep = null
    }

    fun pickerUnavailable(request: FileStep.Picker) {
        if (fileStep !== request) return
        request.export?.close()
        fileStep = FileStep.Message("无法打开文件选择器", "请启用系统文件管理器，并允许访问所选文件后重试。")
    }

    fun documentResult(request: FileStep.Picker, result: Intent?) {
        if (fileStep !== request) return
        val file = request.export
        val exporting = file != null
        if (!request.takeResult(session, fileStep) || !session.connected()) {
            file?.close()
            fileStep = FileStep.Message("文件选择已失效", "会话已更换，请重新选择文件。")
            return
        }
        val uri = result?.data
        if (uri == null) {
            file?.close()
            buffer.notice(if (exporting) "已取消导出，工作区结果已保留。" else "已取消导入")
            fileStep = null
            return
        }
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrEmpty() ||
            result.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0
        ) {
            file?.close()
            fileStep = FileStep.Message("无法访问所选位置", "请通过系统文件选择器重新选择。")
            return
        }
        if (file == null) readDocument(uri) else writeDocument(uri, result.flags, file)
    }

    private fun readDocument(uri: Uri) {
        transfer("正在读取所选文件…", FileStep.Message("已取消导入", "没有写入 /home。")) { owner ->
            val file = try {
                runInterruptible(Dispatchers.IO) { PhoneDocuments.read(getApplication(), uri, CompatFiles.LIMIT) }
            } catch (_: PhoneDocuments.TooLarge) {
                return@transfer FileStep.Message("文件超过 64 KiB", "请用 projects 浏览手机目录，选择要提取的文件。单个文件最多 4 MiB。")
            } catch (_: PhoneDocuments.Incomplete) {
                return@transfer FileStep.Message("文件读取不完整", "请检查存储设备或网络后再试。")
            } catch (_: PhoneDocuments.AccessDenied) {
                return@transfer FileStep.Message("没有读取权限", "请重新选择文件，并授权读取。")
            } catch (_: IOException) {
                return@transfer FileStep.Message("无法导入文件", "请确认文件仍可访问，再重新选择。")
            }
            if (!CompatFiles.valid(file.name) || file.data.size > CompatFiles.LIMIT) {
                return@transfer FileStep.Message("无法导入文件", "请检查文件名和大小后重试。")
            }
            val path = "${CompatFiles.HOME}/${file.name}"
            if (path in drafts) {
                return@transfer FileStep.Message("已保留同名草稿", "$path 有未保存的修改。请给手机文件改名后再导入。")
            }
            fileStep = FileStep.Working("正在写入 /home…")
            val result = withContext(Dispatchers.IO) { owner.transfer(file.name, file.data) }
            when (result.exitCode) {
                0 -> {
                    buffer.notice("已导入 $path · ${file.data.size} 字节")
                    FileStep.Message("已导入文件", CompatFiles.instructions(path, file.data.size))
                }
                CompatFiles.EXISTS -> FileStep.Message("未覆盖同名文件", "$path 已存在。请给手机文件改名后再导入。")
                else -> FileStep.Message("未能写入 /home", "请检查可用空间和文件名后重试。")
            }
        }
    }

    private fun writeDocument(uri: Uri, flags: Int, file: CompatExport) {
        val canceled = FileStep.Message("已停止等待", "文件服务可能仍在写入。请检查所选位置，再决定是否重新导出。")
        transfer("正在保存并回读文件…", canceled) { owner ->
            val context = currentCoroutineContext()
            file.use {
                runInterruptible(Dispatchers.IO) {
                    it.save(getApplication(), uri, flags) { context.isActive && owner.connected() }
                }
            }
        }
    }

    private fun transfer(label: String, onCancel: FileStep.Message? = null, block: suspend (CompatSession) -> FileStep) {
        val owner = session
        val progress = FileStep.Working(label, onCancel)
        fileStep = progress
        progress.job = viewModelScope.launch {
            try {
                val next = block(owner)
                ensureActive()
                fileStep = next
            } catch (_: IOException) {
                ensureActive()
                disconnect()
                fileStep = FileStep.Message("会话已断开", "请点按「重连」，用 ls /home 检查文件后再试。")
            }
        }
    }

    fun edit(name: String = CompatScript.PATH) {
        if (!ready) return
        val path = CompatScript.resolvePath(name, lastCommand?.cwd ?: "/home")
        if (path == null) {
            buffer.notice("请输入 /home 或 /tmp 下的文件名。")
            redraw()
            return
        }
        drafts[path]?.let { (original, pending) ->
            draftPath = path
            lastLoaded = original
            draft = pending
            editing = true
            return
        }
        if (drafts.size >= 8) {
            buffer.notice("已有 8 份草稿，请先保存一份。\n" + drafts.keys.joinToString("\n"))
            redraw()
            return
        }
        busy = true
        viewModelScope.launch {
            try {
                val file = withContext(Dispatchers.IO) { session.editFile(path) }
                draft = when (file.exitCode) {
                    0 -> file.output
                    CompatScript.NEW_FILE -> if (path == CompatScript.PATH) CompatScript.EXAMPLE else ""
                    else -> {
                        buffer.notice("无法打开文件 · " + file.output)
                        return@launch
                    }
                }
                draftPath = path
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
        if (draft == lastLoaded) drafts.remove(draftPath)
        else drafts[draftPath] = Draft(lastLoaded, draft)
        editing = false
        redraw()
    }

    fun saveDraft(run: Boolean) {
        if (!ready || !editing || CompatScript.sourceBytes(draft) == null) return
        val command = if (run) CompatScript.runCommand(draftPath) ?: return else null
        drafts[draftPath] = Draft(lastLoaded, draft)
        editing = false
        perform(command, save = true)
    }

    private fun perform(command: String?, save: Boolean = false) {
        val path = draftPath
        val source = draft
        busy = true
        if (save || command != null) buffer.begin(command ?: "edit '$path'")
        frame++
        viewModelScope.launch {
            var snapshot: CompatExport? = null
            val owner = session
            try {
                var saved = false
                val result = withContext(Dispatchers.IO) {
                    if (save) {
                        val receipt = session.editFile(path, source)
                        if (receipt.exitCode != 0) return@withContext receipt.copy(
                            output = "保存失败，草稿已保留。\n" + receipt.output,
                        )
                        saved = true
                        if (command == null) return@withContext receipt.copy(output = "已保存 $path")
                    }
                    if (command == null) owner.start() else owner.executeForConsole(command) { snapshot = it }
                }
                if (saved) drafts.remove(path)
                if (command == null && !save) {
                    buffer.connected()
                    if (alpineAvailable(getApplication())) buffer.notice("alpine 打开隔离测试终端 · 仅运行可信命令")
                } else {
                    buffer.finish(if (command?.trim() == "help" && result.exitCode == 0) {
                        result.copy(output = result.output +
                            "\nfiles 从手机导入或导出 /home 文件（最多 64 KiB）" +
                            "\nprojects 浏览手机目录、管理项目和模板（单文件 4 MiB，项目 8 MiB）" +
                              "\nphone 按需读取手机文件、直接转换或压缩，输入 phone 查看示例" +
                            "\n用 wc -c 文件名 查看字节数，或用 cp 源文件 目标文件 复制。" +
                            "\nedit [文件] 编辑文本、.lua、.sh 或 .sql 脚本" +
                            "\napps 查看查询、压缩、编码与校验命令" +
                            "\napps --stream <minigzip|md2html> 显式分块流（上限 4 MiB，64 KiB/块）" +
                            "\n试试 printf abc | base64 | unbase64 | wc -c" +
                            "\napps --check [--json] 检查动态库、PT_INTERP、RPATH、执行与运行限制" +
                            "\napps --manifest 查看随包清单 · apps --sample 查看示例流程" +
                            "\nwlclient 独立 Linux Wayland 窗口 · wlview 宿主示例 · vkview Vulkan 视图" +
                            (if (alpineAvailable(getApplication())) "\nalpine 打开独立 Alpine 3.24.3 测试终端" else "") +
                            "\nclear 清屏 · exit 关闭会话")
                    } else result)
                    lastCommand = result
                    snapshot?.let {
                        if (owner === session && owner.connected() && fileStep == null) {
                            fileStep = FileStep.Offer(it)
                            snapshot = null
                        }
                    }
                }
            } catch (_: IOException) {
                disconnect(starting = command == null && !save)
            } finally {
                snapshot?.close()
                busy = false
                redraw()
            }
        }
    }

    fun lastResult(): String? = lastCommand?.let { "退出码 " + it.exitCode + " · 往返 " + it.elapsedUs + " µs" }

    override fun onCleared() {
        (fileStep as? FileStep.Offer)?.html?.close()
        (fileStep as? FileStep.Picker)?.export?.close()
        session.close()
    }
}

@Composable
private fun ScriptEditor(model: CompatConsoleModel) {
    BackHandler(onBack = model::leaveEditor)
    val size = remember(model.draft) { model.draft.toByteArray().size }
    val valid = remember(model.draft) { CompatScript.sourceBytes(model.draft) != null }
    val runnable = CompatScript.runCommand(model.draftPath) != null
    var rejected by remember(model.draftPath) { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Oe3BackButton(onBack = model::leaveEditor, contentDescription = "返回终端")
            Spacer(Modifier.weight(1f))
            Oe3Button(text = "保存", onClick = { model.saveDraft(false) }, enabled = valid && !rejected,
                size = Oe3ButtonSize.Compact, style = if (runnable) Oe3ButtonStyle.Text else Oe3ButtonStyle.Pill)
            if (runnable) {
                Oe3Button(text = "保存并运行", onClick = { model.saveDraft(true) },
                    enabled = valid && !rejected && model.draft.isNotBlank(), size = Oe3ButtonSize.Compact)
            }
        }
        OutlinedTextField(
            value = model.draft,
            onValueChange = {
                rejected = it.length > CompatScript.MAX_BYTES
                if (!rejected) model.draft = it
            },
            label = { Text(model.draftPath, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = OeFonts.JetBrainsMono),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
            isError = rejected || !valid,
            modifier = Modifier.fillMaxWidth().weight(1f),
        )
        Text(
            buildString {
                if (rejected) append("输入超过 64 KiB，未接收此次更改。")
                if (model.hasUnsavedChanges) append("未保存，进程结束后草稿会丢失。")
                append("$size / ${CompatScript.MAX_BYTES} 字节 · 保存会覆盖此文件。")
                if (runnable) append("仅运行可信脚本。")
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (rejected || !valid) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 8.dp),
        )
    }
}
