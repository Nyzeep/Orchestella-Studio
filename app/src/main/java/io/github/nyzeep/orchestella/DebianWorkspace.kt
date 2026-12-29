package io.github.nyzeep.orchestella

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import io.github.nyzeep.orchestella.DebianSetup.Profile
import io.github.nyzeep.orchestella.DebianSetup.Report
import io.github.nyzeep.orchestella.DebianSetup.UnitState
import io.github.nyzeep.orchestella.flutterbridge.DockerEngineControl
import io.github.nyzeep.orchestella.flutterbridge.WorkstationRoute
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.runtime.network.PortForwardingManager
import io.github.nyzeep.orchestella.ui.design.components.OeDialogAction
import io.github.nyzeep.orchestella.ui.design.components.OeDialogHost
import io.github.nyzeep.orchestella.ui.design.components.OeDialogInput
import io.github.nyzeep.orchestella.ui.design.components.OeDialogSpec
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout

/** The demo owns one private PTY, scoped to this terminal activity and this launch. */
internal class DebianWorkspace(
    private val activity: ComponentActivity,
    private val projects: () -> ProjectLinks,
    private val templates: (TerminalProjectTarget) -> Unit,
    private val newNotes: (TerminalProjectTarget) -> Unit,
    private val backupNotes: (TerminalProjectTarget, String) -> Unit,
) : DefaultLifecycleObserver {
    private class Demo(val generation: String, val name: String, val port: ExecutionSession, val run: String) {
        val started = SystemClock.elapsedRealtime()
    }

    private enum class Relay(val result: String) {
        READ_ONLY("只读检查未探测转发通道"),
        UNAVAILABLE("实例转发通道不可用"),
        FAILED("转发未通过核验，可在网络详情中重试"),
        LOCAL("转发正常 · 手机离线"),
        NO_DNS("转发正常 · 缺少 IPv4 DNS"),
        READY("转发通道核验通过"),
    }

    private var dialog: OeDialogHost.Handle? = null
    private var running: Demo? = null
    private var watcher: Job? = null
    private var interruptedGeneration: String? = null
    private var reportTarget: TerminalProjectTarget? = null
    private var job: Job? = null
    @Volatile private var foreground = false

    init { activity.lifecycle.addObserver(this) }

    override fun onDestroy(owner: LifecycleOwner) = release()

    override fun onResume(owner: LifecycleOwner) {
        foreground = true
        // Do not silently probe a port after time away. A different service could own it now.
        expireReport()
    }

    override fun onPause(owner: LifecycleOwner) { foreground = false }

    fun release() {
        dialog?.dismiss()
        dialog = null
        reportTarget = null
        interruptedGeneration = null
        job?.cancel()
        watcher?.cancel()
        running?.port?.close()
        running = null
    }

    private fun watch(demo: Demo) {
        // The mux signals the private PTY closing, including an unexpected exit.
        // No timer, periodic HTTP, network lease or extra wake lock.
        watcher = activity.lifecycleScope.launch {
            runInterruptible(Dispatchers.IO) { demo.port.waitFor() }
            if (running !== demo) return@launch
            running = null
            interruptedGeneration = demo.generation
            if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) expireReport()
        }
    }

    fun manages(target: TerminalProjectTarget, name: String): Boolean {
        val demo = running ?: return false
        return target.bound.generation == demo.generation && name == demo.name
    }

    private fun expireReport() {
        val target = reportTarget ?: return
        reportTarget = null
        if (dialog?.isShowing() != true) return
        if (!target.current()) {
            dialog?.dismiss()
            return
        }
        val reason = if (interruptedGeneration == target.bound.generation) "便签服务的终端已断开。"
            else "离开期间，服务和网络可能已变化。"
        confirm("重新检查本机服务器？", reason + "复查实例内端口和服务状态，不会自动启动。", "重新检测") {
            check(target, Profile.SERVER)
        }
    }

    fun show(target: TerminalProjectTarget) {
        if (!current(target)) return
        if (running != null && running?.generation != target.bound.generation) release()
        val options = mutableListOf<Pair<String, () -> Unit>>()
        options.add("开发环境 · Git、Python 与编辑器" to { confirmCheck(target, Profile.DEVELOPMENT) })
        options.add("本机服务器 · 工具与服务状态" to { inspectServer(target) })
        running?.let { options.add("停止便签 API · ${it.name}" to { stop(target, it) }) }
        val detail = when {
            interruptedGeneration == target.bound.generation -> "便签服务的终端已断开。请先检测本机服务器，再选择是否续用。"
            running != null -> "便签服务使用独立终端。离开后可在本机服务器中复查状态。"
            else -> "普通账号可只读检查工具和服务。安装工具和管理便签需要实例内的管理员权限。"
        }
        menu("${requireNotNull(target.server).title} 开发与服务器", detail, options)
    }

    fun inspectServer(target: TerminalProjectTarget) = confirmCheck(target, Profile.SERVER)

    private fun confirmCheck(target: TerminalProjectTarget, profile: Profile) {
        val detail = if (profile == Profile.DEVELOPMENT) {
            "检查 Git、Python 3、venv 和终端编辑器。仅在管理员终端且工具齐全时试建临时 Git 仓库和虚拟环境，完成后清理。"
        } else {
            "检查 Python 3、SQLite、curl、ss 和系统服务。仅在管理员终端访问实例内 127.0.0.1:8001/health、核验转发和读取已有本机 SSH 标识，不登录或新增监听。"
        }
        confirm("检查${title(profile)}？", "使用独立终端的现有权限。普通账号只读检查，不安装或切换账号。\n\n$detail",
            "开始检测") { check(target, profile) }
    }

    private fun confirmInstall(target: TerminalProjectTarget, plan: Report) {
        if (!plan.canInstall()) return
        val bytes = plan.downloadBytes
        val size = when {
            bytes < 0 -> "本地索引不足，暂时无法估算下载量。"
            bytes == 0L -> "按本地索引可复用缓存。"
            else -> String.format(Locale.ROOT, "预计下载约 %.1f MiB，刷新索引后可能变化。", bytes / 1048576.0)
        }
        confirm("安装缺少的工具？",
            "${plan.missing.joinToString("、")} 及必要依赖。\n$size 实例剩余 ${plan.freeMiB} MiB。\n\n" +
                "将用实例现有管理员权限和 APT 软件源，可能消耗流量。保留签名验证，不配置 Docker 或 SSH。",
            "确认安装") { check(target, plan.profile, approved = plan) }
    }

    private fun developmentReport(target: TerminalProjectTarget, state: Report) {
        val detail = tools(state) + when {
            state.projectVerified() -> "\n\n临时 Git 仓库和虚拟环境已验证。可在交换目录外运行 python3 -m venv ~/myenv，方便单独同步项目源码。"
            !state.admin -> "\n\n未试建 Git 仓库或虚拟环境。安装工具需实例管理员权限。"
            else -> ""
        }
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (state.canInstall()) actions.add("查看安装清单" to { confirmInstall(target, state) })
        if (state.admin) {
            actions.add("从开发模板新建" to { templates(target) })
            val last = running?.name ?: projects().last(target)
            if (last != null && runCatching { ProjectRules.checkRoot(last) }.isSuccess) {
                actions.add("复制进入命令 · $last" to { copy(target, last) })
            }
        }
        actions.add("重新检测" to { check(target, state.profile) })
        menu(title(state.profile) + if (state.projectVerified()) " · 工具已就绪" else " · 检测结果", detail, actions)
    }

    private fun tools(state: Report) = buildString {
        val labels = if (state.profile == Profile.SERVER) listOf("Python 3 与 SQLite", "curl", "ss")
            else listOf("Git", "Python 3", "venv 与 ensurepip", "nano 或 Vim")
        val ready = labels.filterIndexed { i, _ ->
            val pkg = state.profile.packages[i]
            pkg !in state.missing && pkg !in state.unknown
        }
        append(if (state.admin) "独立终端 · 实例管理员" else "独立终端 · 普通账号（只读）")
        if (ready.isNotEmpty()) append("\n可用工具  " + ready.joinToString("、"))
        if (state.missing.isNotEmpty()) append("\n未找到  " + state.missing.joinToString("、"))
        if (state.unknown.isNotEmpty()) append("\n无法判定  " + state.unknown.joinToString("、"))
    }.trim()

    private fun serverReport(target: TerminalProjectTarget, state: Report, relay: Relay, ssh: String) {
        val demo = running
        if (!state.admin) {
            val detail = tools(state) + "\n\n" + units(state) +
                "\n\n未探测 HTTP、SSH 或转发端口。安装工具和管理便签需实例管理员权限。"
            menu("本机服务器 · 只读检查", detail,
                listOf("重新检测" to { check(target, Profile.SERVER) }))
            reportTarget = target
            return
        }
        val last = projects().lastNotes(target)
        val detail = buildString {
            append("实例内 127.0.0.1:8001\n")
            if (demo != null) {
                val minutes = (SystemClock.elapsedRealtime() - demo.started) / 60_000
                append(demo.name + if (minutes == 0L) " · 刚启动\n" else " · 已启动 $minutes 分钟\n")
            } else if (interruptedGeneration == target.bound.generation) append("上次便签终端已断开。")
            append(when {
                state.serving(demo?.run) -> "HTTP 200，便签数据库读取正常。"
                state.api == DebianSetup.Api.UP -> "健康响应正常，未确认属于本页启动的服务。请在原终端管理。"
                state.api == DebianSetup.Api.CLOSED && demo != null -> "未监听。请先关闭本页的便签终端，再复查端口。"
                state.api == DebianSetup.Api.CLOSED -> "未监听。"
                state.api == DebianSetup.Api.OTHER -> "未收到预期响应。请检查端口占用或数据库后重试。"
                else -> "无法检测，请先检查 Python。"
            })
            append("\n" + units(state))
            append("\n" + relay.result)
            append("\n本机 SSH · " + ssh)
        }
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (demo != null) {
            if (state.serving(demo.run)) actions.add("备份便签数据库" to {
                if (current(target)) backupNotes(target, demo.name)
            })
            actions.add("停止本页便签服务" to { stop(target, demo) })
        } else if (state.canStartNotes()) {
            if (last != null) {
                actions.add("续用 · $last" to { confirmStart(target, last) })
                actions.add("新建或选择其他项目" to { selectNotes(target) })
            } else {
                actions.add("新建便签 API 项目" to { newNotes(target) })
                actions.add("启动已有便签项目" to { selectNotes(target) })
            }
        }
        actions.add("重新检测" to { check(target, Profile.SERVER) })
        actions.add((if (state.canInstall()) "补齐工具、后台与网络" else "工具、后台与网络") to {
            if (current(target)) serverDetails(target, state, relay)
        })
        menu("本机服务器 · 检测结果", detail, actions)
        reportTarget = target
    }

    private fun serverDetails(target: TerminalProjectTarget, state: Report, relay: Relay) {
        val snapshot = OrchestellaForegroundService.leaseSnapshot()
        val bound = snapshot.serviceRunning() && snapshot.generationByInstance()[target.bindingKey] == target.bound.generation
        val detail = buildString {
            append(tools(state) + "。实例剩余 ${state.freeMiB} MiB。\n\n")
            append(if (bound) "本次实例已关联前台服务。" else "未确认本次实例的前台服务。")
            if (bound) append(if (snapshot.wakeLockHeld()) "应用持有 CPU 唤醒锁。" else "未确认 CPU 唤醒锁。")
            if (Build.VERSION.SDK_INT >= 28 && activity.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true)
                append("系统已限制应用后台运行。")
            if (activity.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true)
                append("手机正在省电模式下运行。")
            append("后台仍可能暂停，返回时请复查。\n")
            val online = try {
                val manager = activity.getSystemService(ConnectivityManager::class.java)
                manager?.getNetworkCapabilities(manager.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            } catch (_: SecurityException) { null }
            append(if (online == true) "手机网络已通过系统验证。" else "未检测到已验证的手机网络。")
            append("实例回环可离线使用。\n${relay.result}。局域网访问请在实例详情中单独确认。")
        }
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (state.canInstall()) actions.add("查看安装清单" to { confirmInstall(target, state) })
        val name = running?.name ?: projects().lastNotes(target)
        if (name != null) actions.add("复制进入命令 · $name" to { copy(target, name) })
        val release = requireNotNull(target.server)
        val docker = DockerEngineControl.supported(
            ExecutionStrategy.USER_MODE_KERNEL, release.distro, release.version, target.bound.umlProfile)
        actions.add((if (docker) "管理 Docker 与局域网 SSH" else "管理局域网 SSH") to {
            if (current(target)) activity.startActivity(WorkstationRoute.instanceDetail(activity, target.bindingKey))
        })
        if (relay != Relay.UNAVAILABLE) {
            actions.add("刷新网络并复查转发" to {
                confirm("刷新实例网络？", "重新读取手机网络，核验转发通道。网络已变化或通道失效时会尝试重连，现有连接可能中断。" +
                    "不会新增转发规则或开启局域网访问。完成后复查便签服务。", "刷新并复查") {
                    check(target, Profile.SERVER, recover = true)
                }
            })
        } else actions.add("重新检测本机服务器" to { check(target, Profile.SERVER) })
        menu("工具、后台与网络", detail, actions)
        reportTarget = target
    }

    private fun sshHealth(target: TerminalProjectTarget): String {
        val id = target.bindingKey
        val session = ExecutionSessionRegistry.get(id) ?: return "会话未连接"
        if (!foreground || !target.current() || ExecutionSessionRegistry.generation(id, session) != target.bound.generation)
            return "会话已变化，请重新检测"
        val engine = session.portForwardingEngine() as? UmlPasstNetwork ?: return "转发通道未连接"
        return try {
            val rules = PortForwardingManager.forInstance(id, activity.filesDir.toPath().resolve("network")).listRules()
            val rule = LocalSshCheck.select(rules, engine) ?: return LocalSshCheck.unavailable(rules, engine)
            val address = "127.0.0.1:${rule.hostPort()}"
            when {
                !LocalSshCheck.openSshBanner(engine, rule) -> "$address 未收到 OpenSSH 标识，请检查实例内 22 端口。"
                !target.current() || !foreground -> "会话已变化，请重新检测"
                else -> "$address 收到 OpenSSH 标识。登录时仍需核对主机密钥并认证。"
            }
        } catch (_: IOException) { "无法读取本机转发规则。" }
    }

    private fun relayHealth(target: TerminalProjectTarget, recover: Boolean): Relay {
        val id = target.bindingKey
        val session = ExecutionSessionRegistry.get(id) ?: return Relay.UNAVAILABLE
        if (!target.current() || ExecutionSessionRegistry.generation(id, session) != target.bound.generation)
            return Relay.UNAVAILABLE
        val network = session.portForwardingEngine() as? UmlPasstNetwork ?: return Relay.UNAVAILABLE
        val verified = try {
            if (recover) network.recoverRelay { foreground && target.current() } else network.checkRelay()
        } catch (_: IOException) { false }
        if (!verified) return Relay.FAILED
        return when (network.status()) {
            UmlPasstNetwork.Status.OFFLINE -> Relay.LOCAL
            UmlPasstNetwork.Status.NO_IPV4_DNS -> Relay.NO_DNS
            UmlPasstNetwork.Status.READY -> Relay.READY
            else -> Relay.FAILED
        }
    }

    private fun units(state: Report) = buildString {
        append("Docker " + unit(state.docker) + " · ssh.service " + unit(state.ssh))
        append("\nssh.socket " + if (state.sshSocket == UnitState.ACTIVE) "已启用按需监听" else unit(state.sshSocket))
        if (state.ssh == UnitState.FAILED) append("\n请在终端运行 systemctl status ssh.service 查看失败原因。")
    }

    private fun unit(state: UnitState) = when (state) {
        UnitState.ACTIVE -> "运行中"
        UnitState.STARTING -> "启动中"
        UnitState.FAILED -> "启动失败"
        UnitState.INACTIVE -> "未运行"
        UnitState.UNKNOWN -> "无法判定"
    }
    private fun title(profile: Profile) = if (profile == Profile.SERVER) "本机服务器" else "开发环境"

    fun created(target: TerminalProjectTarget, name: String) {
        display(OeDialogSpec("便签项目已创建", "${target.basePath}/$name\n\n可先查看 README.md。服务尚未启动。",
            positive = OeDialogAction("准备启动") { confirmStart(target, name) },
            neutral = OeDialogAction("复制进入命令") { copy(target, name) },
            negative = OeDialogAction("完成"), modal = true))
    }

    private fun selectNotes(target: TerminalProjectTarget) {
        val exchange = target.original()
        activity.lifecycleScope.launch {
            val last = runInterruptible(Dispatchers.IO) { projects().last(exchange)?.takeIf(DebianSetup::isNotesProject) }
            if (!current(exchange) || running != null || job?.isActive == true) return@launch
            display(OeDialogSpec("选择便签项目", "输入 ${exchange.basePath} 下由便签模板生成的目录名。",
                input = OeDialogInput("项目目录名", last.orEmpty()),
                positive = OeDialogAction("下一步") { confirmStart(exchange, it) },
                neutral = OeDialogAction("新建项目") { if (current(exchange)) newNotes(exchange) },
                negative = OeDialogAction("取消"), modal = true))
        }
    }

    private fun confirmStart(target: TerminalProjectTarget, name: String) {
        if (!DebianSetup.isNotesProject(name)) return toast("请填写便签模板的原始目录名。")
        if (running != null) return toast("请先停止当前便签服务。")
        val resume = name == projects().lastNotes(target)
        val data = if (resume) "将复用原数据库，读取失败时停止。" else "在项目中保存数据库。"
        confirm(if (resume) "续用便签 API？" else "启动并验证便签 API？",
            "${target.basePath}/$name\n\n在独立的实例管理员终端中，只运行与内置模板一致的源码。$data" +
            "仅监听实例内 127.0.0.1:8001，无账号认证，请勿存放私密内容。关闭终端页面或切换实例后停止。" +
            "验证成功后记住项目目录名，续用时需再次确认。",
            "启动并验证") { check(target, Profile.SERVER, start = name, resume = resume) }
    }

    private fun stop(target: TerminalProjectTarget, demo: Demo) {
        if (running !== demo) return confirmCheck(target, Profile.SERVER)
        confirm("停止便签 API？", "只关闭本页启动的 ${demo.name}，数据库保留在项目目录。", "停止服务") {
            if (running === demo) check(target, Profile.SERVER, stop = demo) else confirmCheck(target, Profile.SERVER)
        }
    }

    private fun check(
        target: TerminalProjectTarget, profile: Profile,
        approved: Report? = null, start: String? = null, stop: Demo? = null, resume: Boolean = false,
        recover: Boolean = false,
    ) {
        if (!current(target) || job?.isActive == true) return
        val title = when {
            start != null -> "正在启动并验证便签 API"
            stop != null -> "正在停止并复查服务"
            approved != null -> "正在安装并复查工具"
            recover -> "正在刷新网络并复查转发"
            else -> "正在检查${title(profile)}"
        }
        val hint = if (approved == null) "请保持当前终端和实例运行。"
            else "停止等待不会撤销已完成的操作，APT 可能继续运行。请勿关闭实例。"
        val progress = OeDialogSpec(title, hint,
            positive = OeDialogAction("停止等待") { job?.cancel() }, cancelable = false, modal = true)
        val waiting = display(progress)
        if (stop != null) {
            watcher?.cancel()
            running = null
        }
        job = activity.lifecycleScope.launch {
            var pending: Demo? = null
            try {
                val (state, relay, ssh) = withTimeout(if (approved == null) 60_000L else 900_000L) {
                    runInterruptible(Dispatchers.IO) {
                        if (stop != null) {
                            try { wire(stop.port, target).stopNotes() } finally { stop.port.close() }
                        }
                        if (start != null) {
                            val child = target.openGuestPort()
                            try {
                                val source = requireNotNull(ProjectTemplates.notes.files["server.py"])
                                val run = wire(child, target).startNotes(start, source, resume)
                                pending = Demo(target.bound.generation, start, child, run)
                            } finally {
                                if (pending == null) child.close()
                            }
                        }
                        val port = target.openGuestPort()
                        val report = try {
                            val channel = wire(port, target)
                            if (approved == null) channel.inspect(profile) else channel.install(approved)
                        } finally { port.close() }
                        val relay = when {
                            profile != Profile.SERVER -> null
                            !report.admin -> Relay.READ_ONLY
                            else -> relayHealth(target, recover)
                        }
                        val ssh = when {
                            !report.admin -> "只读检查未探测登录端口"
                            relay == null || relay == Relay.UNAVAILABLE || relay == Relay.FAILED -> "转发通道未核验"
                            report.ssh != UnitState.ACTIVE && report.sshSocket == UnitState.ACTIVE ->
                                "未探测登录端口，以免触发按需启动。"
                            else -> sshHealth(target)
                        }
                        Triple(report, relay, ssh)
                    }
                }
                if (start != null && !state.serving(pending?.run)) {
                    throw DebianSetup.Problem("健康检查未通过，已关闭本次启动通道。请检查端口和数据库。")
                }
                val inspected = SystemClock.elapsedRealtime()
                activity.lifecycle.withResumed {
                    if (!waiting.isShowing() || !current(target)) return@withResumed waiting.dismiss()
                    pending?.let {
                        projects().rememberNotes(target, it.name)
                        interruptedGeneration = null
                        running = it
                        pending = null
                        watch(it)
                    }
                    if (profile == Profile.SERVER && SystemClock.elapsedRealtime() - inspected > 30_000L) {
                        reportTarget = target
                        expireReport()
                    } else if (relay != null) serverReport(target, state, relay, ssh)
                    else developmentReport(target, state)
                }
            } catch (e: Exception) {
                val detail = when (e) {
                    is TimeoutCancellationException -> "等待超时。请检查实例状态，确认上次安装已结束再重试。"
                    is CancellationException -> throw e
                    is DebianSetup.Problem, is ProjectProblem -> e.message.orEmpty()
                    else -> "独立终端已中断。请检查实例和剩余终端名额后重试。"
                }
                activity.lifecycle.withResumed {
                    if (waiting.isShowing() && current(target)) {
                        confirm("操作未完成", detail, "重新检测") { check(target, profile) }
                    } else waiting.dismiss()
                }
            } finally {
                pending?.port?.close()
                stop?.port?.close()
            }
        }
    }

    fun copyDatabase(port: ExecutionSession, target: TerminalProjectTarget, name: String, destination: String) =
        wire(port, target).backupNotes(name, destination)

    private fun wire(port: ExecutionSession, target: TerminalProjectTarget) =
        DebianSetup(port.terminalOutput(), port.terminalInput(), target::current, requireNotNull(target.server))

    private fun copy(target: TerminalProjectTarget, name: String) {
        if (!current(target)) return
        val command = "cd ${target.basePath}/$name"
        try {
            val clipboard = activity.getSystemService(ClipboardManager::class.java) ?: return toast(command)
            clipboard.setPrimaryClip(ClipData.newPlainText("项目", command))
        } catch (_: SecurityException) { toast(command) }
    }

    private fun current(target: TerminalProjectTarget): Boolean {
        if (target.current()) return true
        toast("会话已更换，请重新打开项目目录。")
        return false
    }

    private fun menu(title: String, detail: String, actions: List<Pair<String, () -> Unit>>) {
        display(OeDialogSpec(title, detail, items = actions.map { it.first },
            onItemSelected = { actions[it].second() }, negative = OeDialogAction("返回终端"), modal = true))
    }

    private fun confirm(title: String, detail: String, label: String, run: () -> Unit) {
        display(OeDialogSpec(title, detail, positive = OeDialogAction(label) { run() },
            negative = OeDialogAction("取消"), modal = true))
    }

    private fun display(spec: OeDialogSpec): OeDialogHost.Handle {
        reportTarget = null
        val host = OeDialogHost.attach(activity)
        host.show(spec)
        return OeDialogHost.Handle(host, spec).also { dialog = it }
    }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
}
