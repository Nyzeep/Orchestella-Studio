package io.github.nyzeep.orchestella

import android.content.Intent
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Preserve the exact revision and scope for a failed or interrupted save. */
internal class WebLabDraft(
    private val instance: String, private val boot: String, private val tab: Any,
    val identity: ProjectIdentity, original: ByteArray, val text: String,
    @Volatile var revision: String? = null,
) {
    val original = original.copyOf()
    fun checkReplacement(files: ProjectFiles, entry: String, next: ByteArray) {
        if (entry != identity.previewEntry || !original.contentEquals(files[entry]))
            throw ProjectProblem("网页已变化，请先核对新版本。")
        ProjectRules.check(files + (entry to next))
    }
    fun recover(id: String, generation: String, owner: Any) =
        takeIf { instance == id && boot == generation && tab === owner }
}

private class SavedPage(val identity: ProjectIdentity, val content: ByteArray) {
    val name get() = identity.name
    val entry = identity.previewEntry ?: throw ProjectProblem("未找到受支持的静态入口。")
    fun source(target: TerminalProjectTarget): WebLabGuest.Target {
        if (identity.root != ProjectRoots.PRIVATE || identity.root != target.basePath ||
            identity.instanceId != target.bindingKey) throw ProjectProblem("项目位置已变化。")
        return WebLabGuest.Target(target.projectAccount, name, entry)
    }
}

internal class WebLabWorkspace(
    private val activity: ComponentActivity,
    private val busy: AtomicBoolean,
    private val create: (TerminalProjectTarget) -> Unit,
) : DefaultLifecycleObserver {
    private val store by lazy { ProjectLinks(activity.applicationContext) }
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
        if (target.server != ServerWorkspacePolicy.DEBIAN || target.projectAccount == null || !target.current()) return null
        val running = ExecutionSessionRegistry.get(target.bindingKey) as? UmlInstanceLauncher.Session ?: return null
        return running.takeIf { it.launchGeneration() == target.bound.generation && it.privateServicesAvailable() }
    }

    fun supports(target: TerminalProjectTarget) = session(target) != null

    private fun requireSession(target: TerminalProjectTarget): UmlInstanceLauncher.Session {
        val running = session(target) ?: throw ProjectProblem("终端已切换，请重新进入项目目录。")
        val stored = InstanceLifecycle.FileStore(activity.filesDir.toPath().resolve("instances")).load(target.bindingKey)
        val strategy = stored.executionIdentity().strategy()
        if (stored.id() != target.bindingKey || strategy.isAbsent || strategy.strategy() != ExecutionStrategy.USER_MODE_KERNEL ||
            stored.defaultUser() != target.projectAccount || stored.kernelProfile() != running.kernelProfile() || !GuestFeatureSessionPolicy.privateServices(
                DesktopEntryPolicy.isolatedWaylandProfile, stored.distro().id(), stored.distro().version(), stored.kernelProfile()
            )) {
            throw ProjectProblem("实例与启动配置不一致。请重新检查实例。")
        }
        return running
    }

    fun show(target: TerminalProjectTarget) {
        if (recover(target, "上次保存没有得到确认。")) return
        work(target, "查找当前网页项目") {
            val summary = transaction(target) { store.recent(target.bindingKey) }
            val current = summary?.takeIf { it.state == "ready" && it.hasPreview }
            display(OeDialogSpec("打开本地网页",
                "打开当前项目，或输入已创建的网页模板目录名。仅预览已保存的 index.html 或 public/index.html，不运行项目脚本。",
                input = OeDialogInput("项目目录名", current?.name.orEmpty(), monospace = true),
                positive = OeDialogAction("打开项目") { name ->
                    when {
                        current != null && name == current.name -> open(target, current.token)
                        WebLabGuest.valid(name) -> selectTemplate(target, name)
                        else -> message("未找到当前网页", "请先关联带静态入口的手机目录，或选择 web-lab- 开头的网页模板。")
                    }
                },
                neutral = OeDialogAction("新建网页") { if (supports(target)) create(target) },
                negative = OeDialogAction("取消"), modal = true))
        }
    }

    fun created(target: TerminalProjectTarget, name: String) {
        display(OeDialogSpec("网页项目已创建", "${target.basePath}/$name\n\n只创建了模板文件。打开项目会检查 Python 3。",
            positive = OeDialogAction("打开项目") { open(target, null, expectedName = name) },
            negative = OeDialogAction("完成"), modal = true))
    }

    private fun selectTemplate(target: TerminalProjectTarget, name: String) {
        work(target, "核对所选模板") {
            val token = transaction(target) {
                val location = store.location(target)
                val files = target.snapshot(name)
                val page = files["public/index.html"] ?: throw ProjectProblem("找不到 public/index.html。")
                WebLabGuest.checkPage(page)
                store.checkLocation(target, location)
                store.remember(target, name, files)
                store.resolve(target.bindingKey)?.token ?: throw ProjectProblem("模板登记失败。")
            }
            job = null
            open(target, token)
        }
    }

    private fun open(target: TerminalProjectTarget, token: String?, approved: DebianSetup.Report? = null,
                     expectedName: String? = null) {
        work(target, if (approved == null) "检查网页项目" else "安装并复查 Python 3") {
            val (report, selected, page) = transaction(target, if (approved == null) 60_000 else 900_000) {
                val identity = store.resolve(target.bindingKey, token)
                    ?: throw ProjectProblem("请选择当前项目。")
                if (identity.root != ProjectRoots.PRIVATE || expectedName != null && identity.name != expectedName)
                    throw ProjectProblem("项目位置已变化。请重新选择。")
                val child = target.openGuestPort()
                val report = try {
                    val setup = DebianSetup(child.terminalOutput(), child.terminalInput(), target::current, ServerWorkspacePolicy.DEBIAN)
                    if (approved == null) setup.inspect(DebianSetup.Profile.WEB) else setup.install(approved)
                } finally { child.close() }
                if (report.missing.isNotEmpty() || report.unknown.isNotEmpty())
                    return@transaction Triple(report, identity, null)
                val verified = store.verify(target, identity.token)
                val bytes = verified.files[identity.previewEntry] ?: throw ProjectProblem("找不到受支持的静态网页。")
                WebLabGuest.checkPage(bytes)
                Triple(report, identity, SavedPage(identity, bytes))
            }
            if (page == null) {
                if (!report.canInstall()) return@work message("无法使用 Python 3", "请先在实例中安装 Python 3。")
                val estimate = when (report.downloadBytes) {
                    -1L -> "本地索引不足，下载量未知。"
                    0L -> "按当前索引可复用缓存。"
                    else -> "预计下载 ${report.downloadBytes} 字节，更新索引后可能变化。"
                }
                display(OeDialogSpec("安装 Python 3？",
                    "使用实例现有管理员权限和签名软件源，安装 python3 及必要依赖。$estimate 剩余 ${report.freeMiB} MiB。安装后需另行确认预览。",
                    positive = OeDialogAction("确认安装") { open(target, selected.token, report) },
                    negative = OeDialogAction("取消"), modal = true))
            } else {
                val saved = transaction(target) { store.loadDraft(selected) }
                if (saved == null) project(target, page) else offerDraft(target, page, saved)
            }
        }
    }

    private fun offerDraft(target: TerminalProjectTarget, page: SavedPage, saved: ProjectDraft) {
        val unchanged = saved.matches(page.content)
        val detail = when {
            saved.text.toByteArray().contentEquals(page.content) -> "文件与草稿内容相同。请核对文件后再清除草稿。"
            unchanged -> "上次保存未确认。可以继续编辑，点保存后才会写入 Linux。"
            else -> "文件已变化，未覆盖新内容。请从「项目目录」查看或另存草稿。"
        }
        display(OeDialogSpec("找到网页草稿", "${page.name}/${saved.entry}\n$detail",
            positive = OeDialogAction("查看已保存文件") { project(target, page) },
            neutral = if (unchanged) OeDialogAction("继续编辑草稿") {
                edit(target, page, saved.text, saved.revision)
            } else null,
            negative = OeDialogAction("返回终端"), modal = true))
    }

    private fun project(target: TerminalProjectTarget, page: SavedPage, note: String = "已检查 Python 3") {
        display(OeDialogSpec(page.name, "$note · ${page.content.size} 字节\n${page.identity.path}/${page.entry}\n\n只预览已保存的 HTML 和内联样式。手机原件保持不变。",
            items = listOf("在此手机预览", "用 code-server 打开项目", "编辑网页", "重读已保存的文件"),
            onItemSelected = { index ->
                if (supports(target)) when (index) {
                    0 -> confirmPreview(target, page)
                    1 -> activity.startActivity(Intent(activity, LocalEditorActivity::class.java)
                        .putExtra("instanceId", target.bindingKey)
                        .putExtra(LocalEditorActivity.EXTRA_PROJECT_TOKEN, page.identity.token))
                    2 -> edit(target, page)
                    3 -> open(target, page.identity.token)
                }
            }, negative = OeDialogAction("返回终端"), modal = true))
    }

    private fun recover(target: TerminalProjectTarget, detail: String): Boolean {
        if (!supports(target)) return false
        val saved = draft?.recover(target.bindingKey, target.bound.generation, target.bound) ?: return false
        display(OeDialogSpec("保留了本次草稿", "$detail\n\n${saved.identity.name} 的草稿仍可继续编辑或复制，原件变化时不会自动覆盖。",
            positive = OeDialogAction("继续编辑") {
                if (supports(target) && draft === saved)
                    edit(target, SavedPage(saved.identity, saved.original), saved.text, saved.revision)
            },
            neutral = OeDialogAction("放弃本次内存草稿并重读", destructive = true) {
                if (supports(target) && draft === saved) {
                    draft = null
                    open(target, saved.identity.token)
                }
            },
            negative = OeDialogAction("返回终端"), modal = true))
        return true
    }

    private fun edit(target: TerminalProjectTarget, page: SavedPage, initial: String = page.content.decodeToString(),
                     revision: String? = null) {
        if (!supports(target)) return
        display(OeDialogSpec("编辑网页", "${page.name}/${page.entry} · UTF-8 · 最多 256 KiB",
            input = OeDialogInput(initial = initial, monospace = true, multiline = true),
            positive = OeDialogAction("保存") { text ->
                if (!supports(target)) return@OeDialogAction
                val pending = WebLabDraft(target.bindingKey, target.bound.generation, target.bound,
                    page.identity, page.content, text, revision)
                draft = pending
                val next = text.toByteArray()
                work(target, "核对原网页并保存") {
                    transaction(target) {
                        val saved = store.saveDraft(page.identity, page.entry, page.content, text, pending.revision)
                        pending.revision = saved.revision
                        WebLabGuest.checkPage(next)
                        val original = store.verify(target, page.identity.token)
                        pending.checkReplacement(original.files, page.entry, next)
                        val child = target.openGuestPort()
                        try { wire(child, target).save(page.source(target), page.content, next) } finally { child.close() }
                        if (!next.contentEquals(store.verify(target, page.identity.token).files[page.entry])) {
                            throw ProjectProblem("保存后项目位置或内容发生变化，请重新打开项目核对。")
                        }
                        store.clearDraft(page.identity, saved)
                    }
                    if (draft === pending) draft = null
                    project(target, SavedPage(page.identity, next), "已保存并读回")
                }
            },
            negative = OeDialogAction("取消") { project(target, page) }, modal = true))
    }

    private fun confirmPreview(target: TerminalProjectTarget, page: SavedPage) {
        display(OeDialogSpec("在实例内启动只读预览？",
            "${page.name}/${page.entry}\n\n用 Python 3 在实例内监听 127.0.0.1:8000，不执行项目脚本。网页自检通过后，再决定是否允许手机访问。",
            positive = OeDialogAction("启动并自检") {
                work(target, "启动并核对页面") {
                    activity.lifecycle.withForegroundPreview { preview(target, page) }
                }
            },
            negative = OeDialogAction("取消") { project(target, page) }, modal = true))
    }

    private fun wire(child: ExecutionSession, target: TerminalProjectTarget) =
        WebLabGuest(child.terminalOutput(), child.terminalInput(), target::current)

    private suspend fun requestPreview(page: SavedPage): Boolean {
        val answer = CompletableDeferred<Boolean>()
        val prompt = display(OeDialogSpec("网页已就绪，允许本次预览？",
            "${page.name}/${page.entry}\n实例内 127.0.0.1:8000 已通过自检。\n\n" +
                "允许后才会在手机 127.0.0.1 分配临时端口，不开放到局域网。退出预览或离开应用后关闭。20 秒内未选择将停止服务。",
            positive = OeDialogAction("仅允许这一次") { answer.complete(true) },
            negative = OeDialogAction("停止服务") { answer.complete(false) },
            modal = true,
            onDismissed = { user ->
                // The dialog dismisses before dispatching its button. Let that click win;
                // Back and outside taps must withdraw the offer as well.
                if (user) activity.window.decorView.post { answer.complete(false) } else answer.cancel()
            }))
        return try { prompt.isShowing() && answer.await() } finally { prompt.dismiss() }
    }

    private fun checkProject(target: TerminalProjectTarget, selected: SavedPage) {
        if (store.resolve(target.bindingKey, selected.identity.token) != selected.identity)
            throw ProjectProblem("项目已变化，请重新打开。")
    }

    private suspend fun CoroutineScope.showPreview(
        target: TerminalProjectTarget, selected: SavedPage, ticket: WebLabGuest.Ticket,
        forward: ExecutionSession.ServiceForward, page: ByteArray,
    ) {
        val done = CompletableDeferred<WebLabExit>()
        val window = WebLabPreview(activity, "${selected.name}/${selected.entry}", forward.hostPort(), page) {
            done.complete(it)
        }
        // Keep dismissal independent of any in-flight HTTP read. The enclosing
        // service scope disconnects before waiting for this worker to unwind.
        val monitor = launch(Dispatchers.IO) {
            while (isActive) {
                delay(2500)
                if (!forward.isActive) throw ProjectProblem("本机连接已断开，请重新启动预览。")
                checkProject(target, selected)
                monitorWebLabRead { ticket.read(forward.hostPort(), selected.content) }
            }
        }
        try {
            window.show()
            if (done.await() == WebLabExit.RENDERER_GONE)
                throw ProjectProblem("网页显示进程已退出。请重新启动预览。")
        } finally {
            monitor.cancel()
            window.close()
        }
    }

    private suspend fun preview(target: TerminalProjectTarget, selected: SavedPage) {
        val expected = selected.content
        var guard: UmlPasstNetwork.PrivateService? = null
        var port: ExecutionSession? = null
        var guest: WebLabGuest? = null
        val allowed = try {
            val (ticket, current) = transaction(target) { running ->
                val checked = store.verify(target, selected.identity.token)
                if (checked.identity != selected.identity || !expected.contentEquals(checked.files[selected.entry]))
                    throw ProjectProblem("网页已变化，请重读已保存的文件。")
                val network = running.portForwardingEngine() as? UmlPasstNetwork
                    ?: throw ProjectProblem("转发通道尚未就绪，请稍后重试。")
                network.verifyWebExit { pid ->
                    val probe = target.openGuestPort()
                    try { wire(probe, target).verifyStopped(pid) } finally { probe.close() }
                }
                val lease = try { network.reserveService(WebLabGuest.PORT) }
                    catch (_: IOException) { throw ProjectProblem("实例 8000 暂不可用。请检查已有预览或局域网规则，若有本机转发可先暂停。未修改转发规则。") }
                guard = lease
                val child = target.openGuestPort().also { port = it }
                val wire = wire(child, target)
                guest = wire
                val ticket = wire.start(selected.source(target), expected)
                checkProject(target, selected)
                val epoch = network.loopbackEpoch()
                if (epoch == 0L) throw ProjectProblem("转发通道尚未就绪，请稍后重试。")
                ticket to { session(target) === running && network.loopbackEpoch() == epoch }
            }
            val lease = requireNotNull(guard)
            val child = requireNotNull(port)
            val wire = requireNotNull(guest)
            withWebLabAccess(
                current, { child.waitFor() }, lease::disconnect,
                request = { requestPreview(selected) },
                checkProject = { checkProject(target, selected) },
            ) { live ->
                val waiting = display(OeDialogSpec("正在核对本次预览", "正在确认原进程、项目和网页内容。",
                    positive = OeDialogAction("停止预览") { job?.cancel() }, modal = true, cancelable = false))
                val (forward, page) = try {
                    transaction(target, 12_000L) {
                        checkProject(target, selected)
                        wire.confirm(ticket)
                        checkProject(target, selected)
                        val forward = lease.open(live)
                        if (!forward.isActive) throw ProjectProblem("预览授权已失效，请重新启动。")
                        val verified = ticket.read(forward.hostPort(), expected)
                        if (!forward.isActive) throw ProjectProblem("本机连接已断开，请重新启动预览。")
                        checkProject(target, selected)
                        forward to verified
                    }
                } finally { waiting.dismiss() }
                showPreview(target, selected, ticket, forward, page)
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                try {
                    guard?.disconnect()
                    guest?.let { wire ->
                        val confirmed = try {
                            withTimeoutOrNull(5000) { runInterruptible { wire.stop() } }
                        } catch (_: IOException) { null }
                        if (confirmed == null) throw ProjectProblem(
                            "手机入口已关闭，实例内停服待核实。再次预览会复查原进程和端口，确认前继续阻止其他转发。")
                    }
                } finally {
                    try { port?.close() } finally { guard?.endWeb(guest?.pendingPid() ?: 0) }
                }
            }
        }
        if (supports(target)) project(target, selected, if (allowed) "预览已停止" else "未开启手机访问，预览服务已停止")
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

    private fun work(target: TerminalProjectTarget, title: String, action: suspend () -> Unit) {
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
                    positive = OeDialogAction("重新选择项目") { show(target) },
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
