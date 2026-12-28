package io.github.nyzeep.orchestella

import android.content.Context
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.ui.design.components.OeDialogAction
import io.github.nyzeep.orchestella.ui.design.components.OeDialogHost
import io.github.nyzeep.orchestella.ui.design.components.OeDialogInput
import io.github.nyzeep.orchestella.ui.design.components.OeDialogSpec
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** A failed save must never silently rebase the draft on a newer disk revision. */
internal class WebLabDraft(
    private val instance: String, private val boot: String, private val tab: Any,
    val name: String, original: ByteArray, val text: String,
) {
    val original = original.copyOf()
    fun recover(id: String, generation: String, owner: Any) =
        takeIf { instance == id && boot == generation && tab === owner }
}

/** Reopening a project remembers a name, never a port, grant, byte array or launch. */
internal class WebLabWorkspace(
    private val activity: ComponentActivity,
    private val busy: AtomicBoolean,
    private val create: (TerminalProjectTarget) -> Unit,
) : DefaultLifecycleObserver {
    private val prefs by lazy { activity.getSharedPreferences("project_directories_v1", Context.MODE_PRIVATE) }
    private val host get() = OeDialogHost.attach(activity)
    private var job: Job? = null
    private var dialog: OeDialogHost.Handle? = null
    private var draft: WebLabDraft? = null

    init { activity.lifecycle.addObserver(this) }

    override fun onStop(owner: LifecycleOwner) = dismiss()

    private fun dismiss() {
        job?.cancel()
        dialog?.dismiss()
    }

    fun release() {
        draft = null
        dismiss()
    }

    private fun session(target: TerminalProjectTarget): UmlInstanceLauncher.Session? {
        if (target.server != ServerWorkspacePolicy.DEBIAN || !target.current()) return null
        val running = ExecutionSessionRegistry.get(target.bindingKey) as? UmlInstanceLauncher.Session ?: return null
        return running.takeIf { it.launchGeneration() == target.bound.generation && it.privateServicesAvailable() }
    }

    fun supports(target: TerminalProjectTarget) = session(target) != null

    private fun requireSession(target: TerminalProjectTarget): UmlInstanceLauncher.Session {
        val running = session(target) ?: throw ProjectProblem("终端已切换，请重新进入项目目录。")
        val stored = InstanceLifecycle.FileStore(activity.filesDir.toPath().resolve("instances")).load(target.bindingKey)
        val strategy = stored.executionIdentity().strategy()
        if (stored.id() != target.bindingKey || strategy.isAbsent || strategy.strategy() != ExecutionStrategy.USER_MODE_KERNEL ||
            stored.kernelProfile() != running.kernelProfile() || !GuestFeatureSessionPolicy.privateServices(
                DesktopEntryPolicy.isolatedWaylandProfile, stored.distro().id(), stored.distro().version(), stored.kernelProfile()
            )) {
            throw ProjectProblem("实例与启动配置不一致。请重新检查实例。")
        }
        return running
    }

    fun show(target: TerminalProjectTarget) {
        if (recover(target, "上次保存没有得到确认。")) return
        val last = prefs.getString("web." + target.bindingKey, null)?.takeIf(WebLabGuest::valid).orEmpty()
        display(OeDialogSpec("打开本地网页", "输入 ${target.basePath} 下的网页模板目录名。先读取页面，检查 Python 3，不自动安装或运行。",
            input = OeDialogInput("项目目录名", last, monospace = true),
            positive = OeDialogAction("打开项目") { open(target, it) },
            neutral = OeDialogAction("新建网页") { if (supports(target)) create(target) },
            negative = OeDialogAction("取消"), modal = true))
    }

    fun created(target: TerminalProjectTarget, name: String) {
        remember(target, name)
        display(OeDialogSpec("网页项目已创建", "${target.basePath}/$name\n\n只创建了模板文件。打开项目会检查 Python 3。",
            positive = OeDialogAction("打开项目") { open(target, name) },
            negative = OeDialogAction("完成"), modal = true))
    }

    private fun remember(target: TerminalProjectTarget, name: String) {
        if (supports(target) && WebLabGuest.valid(name)) prefs.edit().putString("web." + target.bindingKey, name).apply()
    }

    private fun open(target: TerminalProjectTarget, name: String, approved: DebianSetup.Report? = null) {
        if (!WebLabGuest.valid(name)) return message("目录名无效", "请输入 web-lab- 开头、后接六位小写十六进制字符的模板目录名。")
        work(target, name, if (approved == null) "检查网页项目" else "安装并复查 Python 3") {
            val (report, page) = transaction(target, if (approved == null) 60_000 else 900_000) {
                val child = target.openGuestPort()
                val report = try {
                    val setup = DebianSetup(child.terminalOutput(), child.terminalInput(), target::current, ServerWorkspacePolicy.DEBIAN)
                    if (approved == null) setup.inspect(DebianSetup.Profile.WEB) else setup.install(approved)
                } finally { child.close() }
                val page = target.snapshot(name)["public/index.html"] ?: throw ProjectProblem("找不到 public/index.html。")
                WebLabGuest.checkPage(page)
                report to page
            }
            remember(target, name)
            if (report.missing.isNotEmpty() || report.unknown.isNotEmpty()) {
                if (!report.canInstall()) return@work message("无法使用 Python 3", "当前终端只能检查依赖。请在实例中安装 Python 3 后重新打开项目。")
                val estimate = when (report.downloadBytes) {
                    -1L -> "本地索引不足，下载量未知。"
                    0L -> "按当前索引可复用缓存。"
                    else -> "预计下载 ${report.downloadBytes} 字节，更新索引后可能变化。"
                }
                display(OeDialogSpec("安装 Python 3？",
                    "使用实例现有管理员权限和签名软件源，安装 python3 及必要依赖。$estimate 剩余 ${report.freeMiB} MiB。安装后需另行确认预览。",
                    positive = OeDialogAction("确认安装") { open(target, name, report) },
                    negative = OeDialogAction("取消"), modal = true))
            } else project(target, name, page)
        }
    }

    private fun project(target: TerminalProjectTarget, name: String, page: ByteArray, note: String = "已检查 Python 3") {
        display(OeDialogSpec(name, "$note · ${page.size} 字节\n${target.basePath}/$name/public/index.html\n\n只预览当前 HTML 和内联样式。修改后请保存再预览。",
            positive = OeDialogAction("在此手机预览") { confirmPreview(target, name, page) },
            neutral = OeDialogAction("编辑网页") { edit(target, name, page) },
            negative = OeDialogAction("返回终端"), modal = true))
    }

    private fun recover(target: TerminalProjectTarget, detail: String): Boolean {
        if (!supports(target)) return false
        val saved = draft?.recover(target.bindingKey, target.bound.generation, target.bound) ?: return false
        display(OeDialogSpec("保留了本次草稿", "$detail\n\n${saved.name} 的草稿只保留在当前终端。可以继续编辑或选中文字复制。原件发生变化时不会自动覆盖。",
            positive = OeDialogAction("继续编辑") {
                if (supports(target) && draft === saved) edit(target, saved.name, saved.original, saved.text)
            },
            neutral = OeDialogAction("放弃草稿并重读", destructive = true) {
                if (supports(target) && draft === saved) {
                    draft = null
                    open(target, saved.name)
                }
            },
            negative = OeDialogAction("返回终端"), modal = true))
        return true
    }

    private fun edit(target: TerminalProjectTarget, name: String, page: ByteArray, initial: String = page.decodeToString()) {
        if (!supports(target)) return
        display(OeDialogSpec("编辑网页", "$name/public/index.html · UTF-8 · 最多 32 KiB",
            input = OeDialogInput(initial = initial, monospace = true, multiline = true),
            positive = OeDialogAction("保存") { text ->
                if (!supports(target)) return@OeDialogAction
                val pending = WebLabDraft(target.bindingKey, target.bound.generation, target.bound, name, page, text)
                draft = pending
                val next = text.toByteArray()
                work(target, name, "核对原网页并保存") {
                    transaction(target) {
                        WebLabGuest.checkPage(next)
                        val child = target.openGuestPort()
                        try { wire(child, target).save(name, page, next) } finally { child.close() }
                        if (!next.contentEquals(target.snapshot(name)["public/index.html"])) {
                            throw ProjectProblem("保存后项目位置或内容发生变化，请重新打开项目核对。")
                        }
                    }
                    if (draft === pending) draft = null
                    project(target, name, next, "已保存并读回")
                }
            },
            negative = OeDialogAction("取消") { project(target, name, page) }, modal = true))
    }

    private fun confirmPreview(target: TerminalProjectTarget, name: String, page: ByteArray) {
        display(OeDialogSpec("启动只读预览？",
            "$name/public/index.html\n\n用 Python 3 在实例内监听 127.0.0.1:8000。仅在这台手机临时分配端口，不开放到局域网，不执行项目脚本。退出预览或离开应用后停止。",
            positive = OeDialogAction("启动并预览") {
                work(target, name, "启动并核对页面") { preview(target, name, page) }
            },
            negative = OeDialogAction("取消") { project(target, name, page) }, modal = true))
    }

    private fun wire(child: ExecutionSession, target: TerminalProjectTarget) =
        WebLabGuest(child.terminalOutput(), child.terminalInput(), target::current)

    private suspend fun preview(target: TerminalProjectTarget, name: String, expected: ByteArray) {
        var guard: UmlPasstNetwork.PrivateService? = null
        var port: ExecutionSession? = null
        var guest: WebLabGuest? = null
        var window: WebLabPreview? = null
        val done = CompletableDeferred<Unit>()
        val owner = currentCoroutineContext()
        try {
            val (ticket, forward, page) = transaction(target) { running ->
                val network = running.portForwardingEngine() as? UmlPasstNetwork
                    ?: throw ProjectProblem("转发通道尚未就绪，请稍后重试。")
                network.verifyWebExit { pid ->
                    val probe = target.openGuestPort()
                    try { wire(probe, target).verifyStopped(pid) } finally { probe.close() }
                }
                val lease = try { network.reserveService(WebLabGuest.PORT) }
                    catch (_: IOException) { throw ProjectProblem("请检查实例 8000 的局域网规则或已有预览。未修改转发规则。") }
                guard = lease
                val child = target.openGuestPort().also { port = it }
                val wire = wire(child, target)
                guest = wire
                val ticket = wire.start(name, expected)
                val forward = lease.open { owner.isActive && target.current() && running.privateServicesAvailable() }
                Triple(ticket, forward, ticket.read(forward.hostPort(), expected))
            }
            dialog?.dismiss()
            window = WebLabPreview(activity, name, forward.hostPort(), page) { done.complete(Unit) }
            window.show()
            while (withTimeoutOrNull(2500) { done.await() } == null) {
                runInterruptible(Dispatchers.IO) {
                    if (!forward.isActive) throw ProjectProblem("本机连接已断开，请重新绑定预览。")
                    ticket.read(forward.hostPort(), expected)
                }
            }
        } finally {
            try {
                window?.close()
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    try {
                        guard?.disconnect()
                        guest?.let { wire ->
                            val confirmed = try {
                                withTimeoutOrNull(5000) { runInterruptible { wire.stop() } }
                            } catch (_: IOException) { null }
                            if (confirmed == null) throw ProjectProblem(
                                "已关闭手机入口，来宾停服待核实。再次预览会复查原进程和端口，确认前继续禁止局域网转发。")
                        }
                    } finally {
                        try { port?.close() } finally { guard?.endWeb(guest?.pendingPid() ?: 0) }
                    }
                }
            }
        }
        project(target, name, expected, "预览已停止")
    }

    private suspend fun <T> transaction(target: TerminalProjectTarget, timeout: Long = 60_000,
                                        action: (UmlInstanceLauncher.Session) -> T): T =
        withTimeout(timeout) {
            runInterruptible(Dispatchers.IO) {
                if (!busy.compareAndSet(false, true)) throw ProjectProblem("请等待其他项目操作完成。")
                try {
                    val value = action(requireSession(target))
                    if (!supports(target)) throw ProjectProblem("会话已变化。")
                    value
                } finally { busy.set(false) }
            }
        }

    private fun work(target: TerminalProjectTarget, name: String, title: String, action: suspend () -> Unit) {
        if (!supports(target) || job?.isActive == true) {
            Toast.makeText(activity, "当前会话不可用或操作尚未完成。", Toast.LENGTH_SHORT).show()
            return
        }
        val waiting = display(OeDialogSpec(title, "请保持终端运行。停止等待不会撤销已完成的写入或安装。",
            positive = OeDialogAction("停止等待") { job?.cancel() }, modal = true, cancelable = false))
        job = activity.lifecycleScope.launch {
            try {
                action()
            } catch (error: Exception) {
                val detail = when (error) {
                    is TimeoutCancellationException -> "操作超时。请检查实例状态。"
                    is CancellationException -> throw error
                    is WebLabGuest.Problem, is DebianSetup.Problem, is ProjectProblem -> error.message.orEmpty()
                    else -> "未能确认操作结果。请检查独立终端、网页文件和本机转发通道。"
                }
                if (supports(target) && !recover(target, detail)) display(OeDialogSpec("网页操作未完成", detail,
                    positive = OeDialogAction("重新打开项目") { open(target, name) },
                    negative = OeDialogAction("返回终端"), modal = true))
            } finally { waiting.dismiss() }
        }
    }

    private fun message(title: String, detail: String) {
        display(OeDialogSpec(title, detail, positive = OeDialogAction("知道了"), modal = true))
    }

    private fun display(spec: OeDialogSpec): OeDialogHost.Handle {
        val owner = host
        owner.show(spec)
        return OeDialogHost.Handle(owner, spec).also { dialog = it }
    }
}
