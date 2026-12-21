package io.github.nyzeep.orchestella

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import io.github.nyzeep.orchestella.DebianSetup.Profile
import io.github.nyzeep.orchestella.DebianSetup.Report
import io.github.nyzeep.orchestella.flutterbridge.DockerEngineControl
import io.github.nyzeep.orchestella.flutterbridge.WorkstationRoute
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.ui.design.components.OeDialogAction
import io.github.nyzeep.orchestella.ui.design.components.OeDialogHost
import io.github.nyzeep.orchestella.ui.design.components.OeDialogInput
import io.github.nyzeep.orchestella.ui.design.components.OeDialogSpec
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
    private val lastProject: (TerminalProjectTarget) -> String?,
    private val templates: (TerminalProjectTarget) -> Unit,
    private val newNotes: (TerminalProjectTarget) -> Unit,
) : DefaultLifecycleObserver {
    private class Demo(val generation: String, val name: String, val port: ExecutionSession)

    private var dialog: OeDialogHost.Handle? = null
    private var running: Demo? = null
    private var job: Job? = null

    init { activity.lifecycle.addObserver(this) }

    override fun onDestroy(owner: LifecycleOwner) = release()

    fun release() {
        dialog?.dismiss()
        dialog = null
        job?.cancel()
        running?.port?.close()
        running = null
    }

    fun show(target: TerminalProjectTarget) {
        if (!current(target)) return
        if (running != null && running?.generation != target.bound.generation) release()
        val options = mutableListOf<Pair<String, () -> Unit>>()
        options.add("开发环境 · Git、Python 与编辑器" to { confirmCheck(target, Profile.DEVELOPMENT) })
        options.add("本机服务器 · 便签 API 与服务状态" to { confirmCheck(target, Profile.SERVER) })
        running?.let { options.add("停止便签 API · ${it.name}" to { stop(target, it) }) }
        menu("Debian 13 开发与服务器", "先检查实例已有的工具。缺少软件时会列出安装清单，确认后才访问软件源。", options)
    }

    private fun confirmCheck(target: TerminalProjectTarget, profile: Profile) {
        val detail = if (profile == Profile.DEVELOPMENT) {
            "检查 Git、Python 3、venv 和终端编辑器。工具齐全时会在临时目录试建 Git 仓库并运行虚拟环境，完成后清理。"
        } else {
            "检查 Python 3、SQLite、curl、ss 和服务状态。向实例内 127.0.0.1:8001 发送一次 GET /health。不会启动服务或开放端口。"
        }
        confirm("检查${title(profile)}？", detail, "开始检测") { check(target, profile) }
    }

    private fun confirmInstall(target: TerminalProjectTarget, plan: Report) {
        val bytes = plan.downloadBytes
        val size = when {
            bytes < 0 -> "本地索引不足，暂时无法估算下载量。"
            bytes == 0L -> "按本地索引可复用缓存。"
            else -> String.format(Locale.ROOT, "预计下载约 %.1f MiB，刷新索引后可能变化。", bytes / 1048576.0)
        }
        confirm("安装缺少的工具？",
            "${plan.missing.joinToString("、")} 及必要依赖。\n$size 实例剩余 ${plan.freeMiB} MiB。\n\n" +
                "将用实例现有管理员权限和 Debian APT 软件源，可能消耗流量。保留签名验证，不配置 Docker 或 SSH。",
            "确认安装") { check(target, plan.profile, approved = plan) }
    }

    private fun report(target: TerminalProjectTarget, state: Report) {
        val server = state.profile == Profile.SERVER
        val detail = buildString {
            val labels = if (server) listOf("Python 3 与 SQLite", "curl", "ss")
                else listOf("Git", "Python 3", "venv 与 ensurepip", "nano 或 Vim")
            val ready = labels.filterIndexed { i, _ -> state.profile.packages[i] !in state.missing }
            if (ready.isNotEmpty()) append("可用工具  " + ready.joinToString("、"))
            if (state.missing.isNotEmpty()) append("\n待安装  " + state.missing.joinToString("、"))
            if (server) {
                val api = when (state.api) {
                    DebianSetup.Api.UP -> "HTTP 200，健康响应正常"
                    DebianSetup.Api.CLOSED -> "未监听"
                    DebianSetup.Api.OTHER -> "未收到预期响应，请检查端口占用"
                    else -> "无法检测，请先检查 Python"
                }
                append("\n\n127.0.0.1:8001  $api")
                append("\nDocker " + unit(state.dockerActive) + " · ssh.service " + unit(state.sshActive))
                append("\n局域网接入状态以实例详情为准。")
            } else if (state.missing.isEmpty()) {
                append("\n\n临时 Git 仓库和虚拟环境已验证。可在交换目录外运行 python3 -m venv ~/myenv，方便单独同步项目源码。")
            }
        }.trim()
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (state.missing.isNotEmpty()) actions.add("查看安装清单" to { confirmInstall(target, state) })
        if (server) {
            val demo = running
            if (demo != null) actions.add("停止便签 API · ${demo.name}" to { stop(target, demo) })
            else if ("python3" !in state.missing) {
                actions.add("新建便签 API 项目" to { newNotes(target) })
                actions.add("启动已有便签项目" to { selectNotes(target) })
            }
            val docker = DockerEngineControl.supported(ExecutionStrategy.USER_MODE_KERNEL,
                "debian", "13", target.bound.umlProfile)
            actions.add((if (docker) "管理 Docker 与局域网 SSH" else "管理局域网 SSH") to {
                if (current(target)) activity.startActivity(WorkstationRoute.instanceDetail(activity, target.bindingKey))
            })
        } else actions.add("从开发模板新建" to { templates(target) })
        val last = running?.name ?: lastProject(target)
        if (last != null && runCatching { ProjectRules.checkRoot(last) }.isSuccess) {
            actions.add("复制进入命令 · $last" to { copy(target, last) })
        }
        actions.add("重新检测" to { check(target, state.profile) })
        menu(title(state.profile) + if (state.missing.isEmpty()) " · 工具已就绪" else " · 检测结果", detail, actions)
    }

    private fun unit(active: Boolean) = if (active) "运行中" else "未确认运行"
    private fun title(profile: Profile) = if (profile == Profile.SERVER) "本机服务器" else "开发环境"

    fun created(target: TerminalProjectTarget, name: String) {
        display(OeDialogSpec("便签项目已创建", "${target.basePath}/$name\n\n可先查看 README.md。服务尚未启动。",
            positive = OeDialogAction("准备启动") { confirmStart(target, name) },
            neutral = OeDialogAction("复制进入命令") { copy(target, name) },
            negative = OeDialogAction("完成"), modal = true))
    }

    private fun selectNotes(target: TerminalProjectTarget) {
        display(OeDialogSpec("选择便签项目", "输入 ${target.basePath} 下由便签模板生成的目录名。",
            input = OeDialogInput("项目目录名", lastProject(target)?.takeIf { it.startsWith("notes-api-") }.orEmpty()),
            positive = OeDialogAction("下一步") { confirmStart(target, it) },
            negative = OeDialogAction("取消"), modal = true))
    }

    private fun confirmStart(target: TerminalProjectTarget, name: String) {
        if (!name.matches(Regex("notes-api-[0-9a-f]{6}"))) return toast("请填写便签模板的原始目录名。")
        if (running != null) return toast("请先停止当前便签服务。")
        confirm("启动并验证便签 API？", "${target.basePath}/$name\n\n只运行与内置模板一致的源码，在项目中保存数据库。" +
            "仅监听实例内 127.0.0.1:8001，无账号认证，请勿存放私密内容。关闭终端页面或切换实例后停止。",
            "启动并验证") { check(target, Profile.SERVER, start = name) }
    }

    private fun stop(target: TerminalProjectTarget, demo: Demo) {
        confirm("停止便签 API？", "只关闭本页启动的 ${demo.name}，数据库保留在项目目录。", "停止服务") {
            if (running === demo) check(target, Profile.SERVER, stop = demo)
        }
    }

    private fun check(
        target: TerminalProjectTarget, profile: Profile,
        approved: Report? = null, start: String? = null, stop: Demo? = null,
    ) {
        if (!current(target) || job?.isActive == true) return
        val title = when {
            start != null -> "正在启动并验证便签 API"
            stop != null -> "正在停止并复查服务"
            approved != null -> "正在安装并复查工具"
            else -> "正在检查${title(profile)}"
        }
        val hint = if (approved == null) "请保持当前终端和实例运行。"
            else "停止等待不会撤销已完成的操作，APT 可能继续运行。请勿关闭实例。"
        val progress = OeDialogSpec(title, hint,
            positive = OeDialogAction("停止等待") { job?.cancel() }, cancelable = false, modal = true)
        val waiting = display(progress)
        job = activity.lifecycleScope.launch {
            var pending: Demo? = null
            try {
                val state = withTimeout(if (approved == null) 60_000L else 900_000L) {
                    runInterruptible(Dispatchers.IO) {
                        if (stop != null) {
                            try { wire(stop.port, target).stopNotes() } finally { stop.port.close() }
                        }
                        if (start != null) {
                            val demo = Demo(target.bound.generation, start, target.openGuestPort())
                            pending = demo
                            wire(demo.port, target).startNotes(start, requireNotNull(ProjectTemplates.notes.files["server.py"]))
                        }
                        val port = target.openGuestPort()
                        try {
                            val channel = wire(port, target)
                            if (approved == null) channel.inspect(profile) else channel.install(approved)
                        } finally { port.close() }
                    }
                }
                if (start != null && state.api != DebianSetup.Api.UP) {
                    throw DebianSetup.Problem("健康检查未通过，已关闭本次启动通道。请检查端口和数据库。")
                }
                activity.lifecycle.withResumed {
                    if (!waiting.isShowing() || !current(target)) return@withResumed waiting.dismiss()
                    if (stop != null || start != null) running = pending
                    pending = null
                    report(target, state)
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
                if (stop != null && running === stop) {
                    stop.port.close()
                    running = null
                }
            }
        }
    }

    private fun wire(port: ExecutionSession, target: TerminalProjectTarget) =
        DebianSetup(port.terminalOutput(), port.terminalInput(), target::current)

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
        val host = OeDialogHost.attach(activity)
        host.show(spec)
        return OeDialogHost.Handle(host, spec).also { dialog = it }
    }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
}
