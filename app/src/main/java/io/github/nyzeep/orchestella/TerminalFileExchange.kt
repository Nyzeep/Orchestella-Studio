package io.github.nyzeep.orchestella

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.net.Uri
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import io.github.nyzeep.orchestella.PersistentTerminalSessionPool.SessionHolder
import io.github.nyzeep.orchestella.PersistentTerminalSessionPool.StopIntent
import io.github.nyzeep.orchestella.PhoneDocuments.Document
import io.github.nyzeep.orchestella.TerminalFileProtocol.DIRECTORY
import io.github.nyzeep.orchestella.TerminalFileProtocol.Failure
import io.github.nyzeep.orchestella.TerminalFileProtocol.LIMIT
import io.github.nyzeep.orchestella.TerminalFileProtocol.Reason
import io.github.nyzeep.orchestella.ui.design.components.OeDialogAction
import io.github.nyzeep.orchestella.ui.design.components.OeDialogHost
import io.github.nyzeep.orchestella.ui.design.components.OeDialogInput
import io.github.nyzeep.orchestella.ui.design.components.OeDialogSpec
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout

/** The user chose a specific launch and terminal. Reattaching after a picker is not a new launch. */
internal class TerminalFileTarget(private val owner: SessionHolder, private val tab: SessionHolder) {
    internal val instanceId: String = owner.instanceId()
    private val session = owner.rawSession()
    internal val umlSerial = session is UmlInstanceLauncher.Session
    internal val umlProfile = if (umlSerial) session.kernelProfile() else null
    val generation: String = owner.generation()
    private val hub = session.secondaryTerminals()
    @Volatile var retired = false

    fun matches(owner: SessionHolder, tab: SessionHolder) =
        this.owner === owner && this.tab === tab && current()

    fun current(): Boolean {
        val id = instanceId
        if (retired || !owner.isAlive || !tab.isAlive || session.secondaryTerminals() !== hub ||
            generation != ExecutionSessionRegistry.generation(id, session) ||
            InstanceLaunchGuard.isSuperseded(id, generation) ||
            ExecutionSessionRegistry.stopIntent(id, session) != StopIntent.NONE) return false
        val workspace = owner.workspace() ?: return false
        return workspace.resolve(workspace.tabs.getActiveSession(id)) === tab
    }

    fun available() = (session is UmlInstanceLauncher.Session || session is QemuInstanceLauncher.Session) &&
        hub?.available() == true

    internal fun privateHub(): TerminalPtyHub? = hub?.takeIf { current() && available() }

    fun checkCurrent() {
        if (!current() || Thread.currentThread().isInterrupted) throw Failure(Reason.SESSION)
    }

    fun <T> exchange(action: (TerminalFileProtocol) -> T): T {
        checkCurrent()
        if (hub == null || !available()) throw ChannelUnavailable()
        val child = try {
            hub.open(132, 32)
        } catch (_: IOException) {
            throw ChannelUnavailable()
        }
        try {
            checkCurrent()
            return action(TerminalFileProtocol(child.terminalOutput(), child.terminalInput(), ::current))
        } finally {
            child.close()
        }
    }
}

private class ChannelUnavailable : IOException()

private const val DETAIL = "普通文件交换使用 $DIRECTORY，每个文件最多 ${LIMIT / 1024} KiB。导入不覆盖同名文件。项目目录交换可用 python3 或 GNU 命令行工具。"
private const val CHANNEL = "独立终端通道不可用。请等 UML 或 QEMU 启动完成，或关闭一个多余的终端标签后重试。"
private const val CHANGED = "终端会话已切换或停止。请核对原会话中的文件，再重新选择。"
private const val INTERRUPTED = "文件交换已中断。请先检查目标位置，再重新选择文件。"
private const val NAME_RULE = "文件名限 60 个字符，以英文字母或数字开头，可含点、下划线和连字符。不能包含连续的点或以点结尾。"

/** Keep the launch and tab, never an Activity, a visible terminal stream or a reusable PTY. */
internal class TerminalProjectTarget @JvmOverloads constructor(
    internal val bound: TerminalFileTarget,
    internal val server: ServerWorkspacePolicy? = null,
    internal val projectAccount: String? = null,
) : ProjectTarget {
    override val bindingKey = bound.instanceId
    override val basePath = if (projectAccount == null) DIRECTORY else ProjectRoots.PRIVATE
    override fun current() = bound.current()

    fun original() = if (projectAccount == null) this else TerminalProjectTarget(bound, server)

    private fun checkCurrent() {
        try {
            bound.checkCurrent()
        } catch (_: Failure) {
            throw ProjectProblem(CHANGED)
        }
    }

    override fun openGuestPort(): ExecutionSession = openPort(transfer = false)

    internal fun openTransferPort(): ExecutionSession = openPort(transfer = true)

    private fun openPort(transfer: Boolean): ExecutionSession {
        checkCurrent()
        val hub = bound.privateHub() ?: throw ProjectProblem(CHANNEL)
        val child = try {
            if (transfer) hub.openTransfer(132, 32) else hub.open(132, 32, 5000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ProjectProblem(INTERRUPTED)
        } catch (_: IOException) {
            throw ProjectProblem(CHANNEL)
        }
        // CREATE can take several seconds. Never hand a late acknowledgement to the new launch.
        try {
            checkCurrent()
            return child
        } catch (e: IOException) {
            child.close()
            throw e
        }
    }

    override fun publish(name: String, entries: ProjectFiles) {
        ProjectRules.checkRoot(name)
        ProjectRules.check(entries)
        transfer { it.publish(name, entries) }
    }

    override fun snapshot(name: String): ProjectFiles {
        ProjectRules.checkRoot(name)
        return transfer { it.snapshot(name) }
    }

    private fun <T> transfer(action: (TerminalProjectProtocol) -> T): T {
        val child = openTransferPort()
        try {
            val wire = TerminalProjectProtocol(child.terminalOutput(), child.terminalInput(), ::current, bound.umlSerial, projectAccount)
            // Limit silence independently of the overall project deadline. QEMU
            // can take longer to verify a tree with many entries in the shell.
            wire.watchStall(if (bound.umlSerial) 30_000L else 90_000L, child::close).use {
                try {
                    return action(wire).also { checkCurrent() }
                } catch (e: IOException) {
                    if (wire.timedOut()) throw ProjectProblem("项目通道等待超时。请核对 $basePath 后再试。")
                    throw e
                }
            }
        } catch (e: ProjectProblem) {
            throw e
        } catch (_: IOException) {
            throw ProjectProblem("项目通道已中断。请检查 $basePath 中的项目后重试。")
        } finally {
            child.close()
        }
    }
}

internal sealed interface FileStep {
    data object Idle : FileStep
    class Name(val initial: String, val invalid: Boolean = false) : FileStep
    class Pick(val export: Document? = null) : FileStep {
        var launched = false
    }
    class Working(val label: String) : FileStep
    class Notice(val detail: String, val path: String? = null) : FileStep
}

/** Keep the outstanding picker and verified snapshot in memory across recreation. Never put a
 * document, URI or session token in saved state. A result without its matching request is inert. */
internal class TerminalFileTransfers(private val app: Application) : AndroidViewModel(app) {
    val step = MutableStateFlow<FileStep>(FileStep.Idle)
    var target: TerminalFileTarget? = null
        set(value) {
            if (field !== value) field?.retired = true
            field = value
        }
    private var active: Job? = null
    private var lastImport: Pair<String, String>? = null

    fun changedInstance() {
        target = null
        lastImport = null
        active?.cancel()
        // A pending system picker still owns its callback. Drain it before admitting another.
        val pending = step.value
        if (pending !is FileStep.Idle && !(pending is FileStep.Pick && pending.launched)) notice(CHANGED)
    }

    fun withTarget(bound: TerminalFileTarget?, action: (TerminalFileTarget) -> Unit) {
        if (bound == null) return notice(CHANNEL)
        if (bound !== target || !bound.current()) return notice(CHANGED)
        action(bound)
    }

    fun begin(bound: TerminalFileTarget?, importing: Boolean) = withTarget(bound) { selected ->
        if (!selected.available()) return@withTarget notice(CHANNEL)
        step.value = if (importing) FileStep.Pick() else FileStep.Name(
            lastImport?.takeIf { it.first == selected.generation }?.second.orEmpty(),
        )
    }

    fun export(name: String) {
        if (!TerminalFileProtocol.validName(name)) {
            step.value = FileStep.Name("", invalid = true)
            return
        }
        work("正在读取 Linux 文件") { bound ->
            val data = bound.exchange { it.get(name) }
            FileStep.Pick(Document(name, data))
        }
    }

    fun selected(uri: Uri?, exporting: Boolean) {
        val pending = step.value as? FileStep.Pick
        if (pending == null) {
            if (step.value is FileStep.Idle) notice(INTERRUPTED)
            return
        }
        if (!pending.launched || (pending.export != null) != exporting) return notice(INTERRUPTED)
        if (target?.current() != true) return notice(CHANGED)
        if (uri == null) return notice("已取消选择文件。")
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrEmpty()) {
            return notice("请选择系统文件选择器中的文档。")
        }
        val document = pending.export
        if (document == null) {
            work("正在导入到 Linux") { bound ->
                val source = PhoneDocuments.read(app, uri, LIMIT)
                bound.exchange { it.put(source.name, source.data) }
                FileStep.Notice("已导入到 Linux，可复制路径后在终端使用。", "$DIRECTORY/${source.name}")
            }
        } else {
            work("正在保存文件") {
                PhoneDocuments.write(app, uri, document.data)
                FileStep.Notice("已将 ${document.name} 保存到所选位置。")
            }
        }
    }

    private fun work(label: String, operation: (TerminalFileTarget) -> FileStep) {
        val bound = target ?: return notice(CHANGED)
        val running = FileStep.Working(label)
        step.value = running
        active = viewModelScope.launch {
            val next = try {
                withTimeout(90_000) {
                    runInterruptible(Dispatchers.IO) {
                        bound.checkCurrent()
                        operation(bound)
                    }
                }
            } catch (_: TimeoutCancellationException) {
                FileStep.Notice("传输超时。请检查目标位置和实例状态，再重试。")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Failure) {
                FileStep.Notice(failureMessage(e.reason))
            } catch (_: ChannelUnavailable) {
                FileStep.Notice(CHANNEL)
            } catch (_: SecurityException) {
                FileStep.Notice("没有文件访问权限，请重新选择并授权。")
            } catch (e: IOException) {
                // Provider and transport exceptions may contain private names or guest data.
                FileStep.Notice(when (e) {
                    is PhoneDocuments.TooLarge -> failureMessage(Reason.SIZE)
                    is PhoneDocuments.Incomplete -> "文件读取不完整，请检查存储设备或网络后再试。"
                    is PhoneDocuments.Occupied -> "目标文件已有内容，请另选文件名。"
                    is PhoneDocuments.AccessDenied -> "没有文件访问权限，请重新选择并授权。"
                    else -> "文件交换未完成，目标可能不完整。请检查文件授权、可用空间和独立终端通道。"
                })
            }
            if (step.value !== running) return@launch
            if (!bound.current()) return@launch notice(CHANGED)
            if (next is FileStep.Notice && next.path != null) {
                lastImport = bound.generation to next.path.substringAfterLast('/')
            }
            step.value = next
        }
    }

    fun cancel() {
        target?.retired = true
        active?.cancel()
        notice(INTERRUPTED)
    }

    override fun onCleared() {
        target?.retired = true
    }

    fun notice(message: String) { step.value = FileStep.Notice(message) }

    private fun failureMessage(reason: Reason): String = when (reason) {
        Reason.SESSION -> CHANGED
        Reason.TOOLS -> "Linux 工具不可用。请检查 sh、stty、base64、sha256sum 和 coreutils。"
        Reason.DIRECTORY -> "请检查 /mnt 和 $DIRECTORY。目录不能是链接，不能允许其他账号写入，当前账号需能写入交换目录。"
        Reason.NAME -> NAME_RULE
        Reason.EXISTS -> "Linux 目录 $DIRECTORY 中已有同名文件或链接。请改名后再导入。"
        Reason.MISSING -> "在 $DIRECTORY 中找不到这个文件。请先把文件放入此目录，并核对大小写。"
        Reason.UNSAFE -> "只支持交换目录中的普通文件。请选择没有符号链接或硬链接的文件。"
        Reason.SIZE -> "文件超过 ${LIMIT / 1024} KiB，请选择更小的文件。"
        Reason.IO -> "Linux 读写失败。请检查交换目录权限、磁盘空间和硬链接支持。"
        Reason.VERIFY -> "文件长度或 SHA-256 校验失败。请等文件停止变化后重试。"
        Reason.PROTOCOL -> "独立终端未确认传输结果。请检查 $DIRECTORY 和实例状态，再重试。"
    }
}

/** Registered unconditionally and in a stable order before TerminalActivity starts. */
internal class TerminalFileExchange(private val activity: ComponentActivity, restoredPending: Boolean) {
    private val model = ViewModelProvider(activity)[TerminalFileTransfers::class.java]
    private val open = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) {
        model.selected(it, exporting = false)
    }
    private val create = activity.registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { model.selected(it, exporting = true) }
    private val projects = ProjectWorkspace(activity)
    private val host = OeDialogHost.attach(activity)

    init {
        if (restoredPending && !pending()) model.notice(INTERRUPTED)
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                model.step.collect { render(it) }
            }
        }
    }

    fun pending() = model.step.value !is FileStep.Idle

    fun changedInstance() {
        if (pending()) host.dismiss()
        projects.changedInstance()
        model.changedInstance()
    }

    fun show(owner: SessionHolder?, tab: SessionHolder?) {
        if (pending()) {
            val current = model.step.value
            if (current is FileStep.Pick && current.launched) {
                Toast.makeText(activity, "请先完成或取消系统文件选择。", Toast.LENGTH_LONG).show()
            } else render(current)
            return
        }
        val bound = if (owner != null && tab != null) {
            model.target?.takeIf { it.matches(owner, tab) } ?: TerminalFileTarget(owner, tab)
        } else null
        model.target = bound
        val target = bound?.let(::TerminalProjectTarget)
        fun guarded(action: (TerminalProjectTarget) -> Unit): (() -> Unit)? {
            if (target == null) return null
            return { model.withTarget(target.bound) { action(target) } }
        }
        PhoneDocuments.show(
            activity, DETAIL, { model.begin(bound, true) }, { model.begin(bound, false) },
            onProjects = guarded { projects.show(it) },
            onUsb = guarded { projects.usb(it) },
            onArtifact = if (bound?.available() == true) guarded { projects.exportFile(it) } else null,
        )
    }

    private fun render(state: FileStep) {
        if (activity.isFinishing || activity.isDestroyed) return
        when (state) {
            FileStep.Idle -> Unit
            is FileStep.Name -> host.show(OeDialogSpec(
                title = "从 Linux 导出",
                message = if (state.invalid) NAME_RULE else "请输入 $DIRECTORY 下的文件名，无需填写路径。",
                input = OeDialogInput(label = "文件名", initial = state.initial, monospace = true),
                positive = OeDialogAction("下一步") { model.export(it) },
                negative = OeDialogAction("取消"),
                modal = true,
                onDismissed = { if (it) model.step.compareAndSet(state, FileStep.Idle) },
            ))
            is FileStep.Working -> host.show(OeDialogSpec(
                title = state.label,
                message = "正在交换单个文件，请保持实例运行。",
                positive = OeDialogAction("停止等待") { model.cancel() },
                cancelable = false,
                modal = true,
            ))
            is FileStep.Pick -> launch(state)
            is FileStep.Notice -> host.show(OeDialogSpec(
                title = "文件交换",
                message = state.detail + (state.path?.let { "\n\n$it" } ?: ""),
                positive = if (state.path == null) OeDialogAction("知道了") else
                    OeDialogAction("复制路径") { copyPath(state.path) },
                negative = state.path?.let { OeDialogAction("完成") },
                modal = true,
                onDismissed = { if (it) model.step.compareAndSet(state, FileStep.Idle) },
            ))
        }
    }

    private fun launch(state: FileStep.Pick) {
        if (state.launched) return
        if (model.target?.current() != true) return model.notice(CHANGED)
        host.dismiss()
        state.launched = true
        try {
            if (state.export == null) open.launch(arrayOf("*/*")) else create.launch(state.export.name)
        } catch (_: ActivityNotFoundException) {
            model.notice("未找到系统文件选择器。请启用系统文件管理器后重试。")
        } catch (_: SecurityException) {
            model.notice("系统拒绝打开文件选择器，请检查文件访问权限。")
        }
    }

    private fun copyPath(path: String) {
        try {
            val clipboard = activity.getSystemService(ClipboardManager::class.java)
                ?: return model.notice("剪贴板不可用。文件已导入到 $path")
            clipboard.setPrimaryClip(ClipData.newPlainText("Linux 文件路径", path))
        } catch (_: SecurityException) {
            model.notice("系统不允许复制。文件已导入到 $path")
        }
    }
}
