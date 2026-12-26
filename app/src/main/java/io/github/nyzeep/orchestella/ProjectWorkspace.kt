package io.github.nyzeep.orchestella

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.ui.design.components.OeDialogAction
import io.github.nyzeep.orchestella.ui.design.components.OeDialogHost
import io.github.nyzeep.orchestella.ui.design.components.OeDialogInput
import io.github.nyzeep.orchestella.ui.design.components.OeDialogSpec
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout

/** One explicit link per instance. Never apply a picker result to the newly active tab. */
internal class ProjectWorkspace(private val activity: ComponentActivity) {
    private val store by lazy { ProjectLinks(activity.applicationContext) }
    private val host get() = OeDialogHost.attach(activity)
    private val phoneFolder = PhoneFolderWorkspace(activity)
    private val peripherals by lazy { UsbWorkspace(activity) }
    private val setup = DebianWorkspace(activity,
        projects = { store },
        templates = ::templates,
        newNotes = { create(it, ProjectTemplates.notes) },
        backupNotes = ::backupNotes)
    private class Request(val target: ProjectTarget, val export: String?, val destination: String?)
    private var request: Request? = null
    private var job: Job? = null
    private val picker = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val pending = request
        request = null
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val uri = result.data?.data
        val flags = result.data?.flags ?: 0
        activity.lifecycleScope.launch {
            activity.lifecycle.withResumed {
                if (pending == null || !pending.target.current()) {
                    message("选择已失效", "请在原来的实例和终端中重新选择。")
                } else if (uri == null || uri.scheme != "content" || uri.authority.isNullOrBlank() ||
                    !DocumentsContract.isTreeUri(uri) || flags and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0) {
                    message("无法访问目录", "请选择系统文件管理器中的一个项目文件夹。")
                } else if (pending.export != null) {
                    export(pending.target, pending.export, requireNotNull(pending.destination), uri, flags)
                } else connect(pending.target, uri, flags)
            }
        }
    }

    fun usb(target: ProjectTarget) = peripherals.show(target)

    fun changedInstance() = setup.release()

    fun show(target: ProjectTarget) {
        if (target !is TerminalProjectTarget || target.bound.umlProfile == null) {
            return showOptions(target)
        }
        activity.lifecycleScope.launch {
            val release = runInterruptible(Dispatchers.IO) {
                runCatching {
                    val store = InstanceLifecycle.FileStore(activity.filesDir.toPath().resolve("instances"))
                    val distro = store.load(target.bindingKey).distro()
                    ServerWorkspacePolicy.select(target.bound.umlProfile, distro.id(), distro.version())
                }.getOrNull()
            }
            activity.lifecycle.withResumed {
                if (target.current()) showOptions(TerminalProjectTarget(target.bound, release))
            }
        }
    }

    private fun showOptions(target: ProjectTarget) {
        if (!target.current()) return message("会话已更换", "请重新打开项目目录。")
        if (request != null || job?.isActive == true) return toast("请先完成当前操作。")
        val link = store.get(target)
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (target is TerminalProjectTarget && target.server != null) {
            actions.add("${target.server.title} 开发与服务器" to { setup.show(target) })
        }
        if (link != null) actions.add("比较与同步（独立副本）" to { compare(target, link) })
        actions.add(phoneFolder.label() to { phoneFolder.show(target) })
        actions.add("关联手机项目目录（复制同步，非实时挂载）" to { pick(target, null) })
        actions.add("从开发模板新建" to { templates(target) })
        actions.add("另存 Linux 项目到手机（单次导出）" to { exportName(target, store.last(target) ?: link?.name.orEmpty()) })
        if (link != null) actions.add("解除目录关联" to { forget(target, link) })
        val label = link?.let { "已关联独立副本 ${target.basePath}/${it.name}（非实时挂载）。点比较后选择同步方向。" }
            ?: "「按需打开」为只读浏览（支持 FUSE 时可临时只读挂载）；「关联目录」创建独立副本并比较同步（单文件 4 MiB、总计 8 MiB、192 项、6 层，仅 ASCII 文件名）。"
        menu("项目目录", label, actions)
    }

    private fun menu(title: String, detail: String, actions: List<Pair<String, () -> Unit>>) {
        host.show(OeDialogSpec(title, detail, items = actions.map { it.first },
            onItemSelected = { actions[it].second() }, modal = true))
    }

    private fun pick(target: ProjectTarget, export: String?, destination: String? = export) {
        if (!target.current() || request != null || job?.isActive == true) return toast("请重新打开项目。")
        val rationale = if (export == null) {
            "选择一个项目文件夹。应用会记住授权，并在 Linux 创建独立副本。写回前会再次确认。跳过 .git、.ssh 和 .env 系列。仅选择可信内容。"
        } else "选择保存位置，将把 $export 另存到新文件夹 $destination，保留已有文件。"
        confirm(if (export == null) "关联项目目录" else "另存项目", rationale, "选择文件夹") {
            if (!target.current()) return@confirm toast("会话已更换。")
            request = Request(target, export, destination)
            try {
                picker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION))
            } catch (_: RuntimeException) {
                request = null
                message("未能打开文件选择器", "请检查系统文件管理器是否可用。")
            }
        }
    }

    private fun tree(target: ProjectTarget, uri: Uri) =
        AndroidProjectTree(activity.contentResolver, uri) { checkTarget(target) }

    private fun connect(target: ProjectTarget, uri: Uri, flags: Int) {
        work(target, "读取手机项目") {
            val phone = tree(target, uri)
            val files = phone.snapshot()
            val base = phone.folderName().takeIf { it.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,30}")) } ?: "project"
            val name = unique(base)
            val digest = ProjectRules.digest(files)
            store.withGrant(uri, flags) {
                checkTarget(target)
                target.publish(name, files)
                checkTarget(target)
                store.set(target, ProjectLink(uri, name, digest))
            }
            val next: () -> Unit = { created(target, name, "已关联手机目录", summary(files) + "。修改后点「比较与同步」。") }
            next
        }
    }

    private fun compare(target: ProjectTarget, link: ProjectLink) {
        work(target, "正在比较两端文件") {
            if (store.get(target) != link) throw ProjectProblem("关联已变化，请重新打开。")
            val phone = tree(target, link.uri).snapshot()
            val linux = target.snapshot(link.name)
            val a = ProjectRules.digest(phone)
            val b = ProjectRules.digest(linux)
            val state = ProjectRules.compare(link.digest, a, b)
            if (state == ProjectRules.State.SAME && a != link.digest) store.set(target, link.copy(digest = a))
            val next: () -> Unit = {
                when (state) {
                    ProjectRules.State.SAME -> message("两端内容一致", summary(linux) + "\n${target.basePath}/${link.name}")
                    ProjectRules.State.CONFLICT -> confirm("两端都有修改",
                        "已暂停同步。可把 Linux 版本另存到新目录，原来的手机和 Linux 文件都会保留。",
                        "另存副本") { pick(target, link.name, unique("copy")) }
                    ProjectRules.State.PHONE -> confirm("手机目录有更新",
                        "在 Linux 新建一份副本并切换关联。原项目 ${link.name} 将保留。", "获取新版本") {
                        pull(target, link, a)
                    }
                    ProjectRules.State.LINUX -> {
                        val changed = try { ProjectRules.changes(phone, linux) } catch (_: ProjectProblem) { null }
                        if (changed == null) {
                            confirm("项目结构有变化", "不会自动删除或重命名手机文件。请另存到新目录。", "另存副本") {
                                pick(target, link.name, unique("copy"))
                            }
                        } else {
                            val list = changed.take(6).joinToString("\n")
                            confirm("写回手机目录？", "${changed.size} 项更新。先在 Linux 备份原目录，再逐项写入。中断时部分文件可能已更新。\n\n$list",
                                "备份并写回", true) { push(target, link, phone, linux) }
                        }
                    }
                }
            }
            next
        }
    }

    private fun pull(target: ProjectTarget, link: ProjectLink, expected: String) {
        work(target, "正在获取新版本") {
            val files = tree(target, link.uri).snapshot()
            if (ProjectRules.digest(files) != expected || store.get(target) != link ||
                ProjectRules.digest(target.snapshot(link.name)) != link.digest) throw ProjectProblem("内容已变化，请重新比较。")
            val name = unique("project")
            checkTarget(target)
            target.publish(name, files)
            store.set(target, link.copy(name = name, digest = expected))
            val next: () -> Unit = { created(target, name, "已获取新版本", "原项目 ${link.name} 保持不变。") }
            next
        }
    }

    private fun push(target: ProjectTarget, link: ProjectLink, old: ProjectFiles, files: ProjectFiles) {
        work(target, "正在备份并写回") {
            if (!store.writable(link.uri)) throw ProjectProblem("手机目录只读。请另存或重新关联并授权。")
            val digest = ProjectRules.digest(files)
            if (store.get(target) != link || ProjectRules.digest(target.snapshot(link.name)) != digest)
                throw ProjectProblem("Linux 项目已更改，请重新比较。")
            val backup = unique("backup")
            val path = "${target.basePath}/$backup"
            checkTarget(target)
            target.publish(backup, old)
            if (ProjectRules.digest(target.snapshot(backup)) != link.digest) throw ProjectProblem("备份校验失败，未写回。")
            try {
                checkTarget(target)
                tree(target, link.uri).update(link.digest, files)
                store.set(target, link.copy(digest = digest))
            } catch (_: Exception) {
                throw ProjectProblem("写回未完成，请核对手机目录。原内容已备份到 $path。")
            }
            val next: () -> Unit = { message("已写回并校验", "手机目录与本次 Linux 快照一致。\n原内容备份在 $path。") }
            next
        }
    }

    private fun forget(target: ProjectTarget, link: ProjectLink) {
        confirm("解除关联？", "保留两端所有文件，停止使用本实例对应的目录授权。", "解除关联") {
            work(target, "解除关联") {
                if (store.get(target) != link) throw ProjectProblem("当前关联已变化。")
                store.set(target, null)
                val done: () -> Unit = { message("已解除关联", "两端的项目文件都已保留。") }
                done
            }
        }
    }

    private fun exportName(target: ProjectTarget, initial: String) {
        host.show(OeDialogSpec("另存 Linux 项目", "输入 ${target.basePath} 下的一级项目目录名。",
            input = OeDialogInput(label = "项目目录名", initial = initial),
            positive = OeDialogAction("下一步") { name ->
                try {
                    ProjectRules.checkRoot(name)
                    if (target is TerminalProjectTarget && setup.manages(target, name)) {
                        backupNotes(target, name)
                    } else pick(target, name)
                } catch (e: ProjectProblem) {
                    message("目录名不可用", e.message.orEmpty())
                }
            }, negative = OeDialogAction("取消"), modal = true))
    }

    private fun backupNotes(target: TerminalProjectTarget, name: String) {
        val destination = unique("notes-backup")
        val path = "${target.basePath}/$destination"
        confirm("备份便签数据库？",
            "将 $name 中已提交的便签备份到 $path。\n\n服务可继续运行。只复制数据库，最多 4 MiB，不覆盖文件。完成后可单独选择是否另存到手机。",
            "在实例内备份") {
            if (!setup.manages(target, name)) return@confirm toast("便签服务已变化，请重新检测。")
            work(target, "正在备份并核验便签", timeoutMs = 60_000L) {
                val child = target.openGuestPort()
                val count = try {
                    setup.copyDatabase(child, target, name, destination)
                } catch (problem: DebianSetup.Problem) {
                    throw ProjectProblem(problem.message.orEmpty())
                } finally { child.close() }
                checkTarget(target)
                val done: () -> Unit = {
                    host.show(OeDialogSpec("备份已核验", "$count 条便签\n$path/notes.sqlite3\n\n副本仅保存在实例内。请在删除实例前另存。",
                        positive = OeDialogAction("另存到手机") { pick(target, destination) },
                        negative = OeDialogAction("完成"), modal = true))
                }
                done
            }
        }
    }

    private fun export(target: ProjectTarget, name: String, destination: String, uri: Uri, flags: Int) {
        if (target is TerminalProjectTarget && setup.manages(target, name)) {
            return message("便签服务正在运行", "请使用本机服务器中的「备份便签数据库」，或停止服务后再另存整个项目。")
        }
        work(target, "正在另存项目") {
            if (flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION == 0) throw PhoneDocuments.AccessDenied()
            val files = target.snapshot(name)
            tree(target, uri).export(destination, files)
            val done: () -> Unit = { message("项目已另存", "已创建 $destination 并核对文件内容。\n" + summary(files)) }
            done
        }
    }

    private fun templates(target: ProjectTarget) {
        val options = ProjectTemplates.available(target.bindingKey == "lite")
        menu("开发模板", "只创建源文件。内容可以先查看，运行命令由你决定。", options.map { starter ->
            if (starter === ProjectTemplates.notes && target is TerminalProjectTarget && target.server != null) {
                "便签 API · 先检查权限和端口" to { setup.inspectServer(target) }
            } else {
                starter.title to { create(target, starter) }
            }
        })
    }

    private fun create(target: ProjectTarget, starter: ProjectTemplate) {
        val name = unique(starter.name)
        confirm(starter.title, starter.help + "\n\n${target.basePath}/$name", "创建项目") {
            work(target, "正在创建项目") {
                ProjectRules.check(starter.files)
                target.publish(name, starter.files)
                store.remember(target, name)
                val done: () -> Unit = {
                    if (target is TerminalProjectTarget && target.server != null && starter === ProjectTemplates.notes) {
                        setup.created(target, name)
                    } else {
                        created(target, name, "项目已创建", "进入目录后运行 sh run.sh。说明见 README.md。")
                    }
                }
                done
            }
        }
    }

    private fun unique(prefix: String) = prefix + "-" + UUID.randomUUID().toString().take(6)
    private fun summary(files: ProjectFiles) =
        "${files.values.count { it != null }} 个文件 · ${files.values.sumOf { it?.size ?: 0 }} 字节"

    private fun created(target: ProjectTarget, name: String, title: String, note: String) {
        val command = "cd ${target.basePath}/$name"
        host.show(OeDialogSpec(title, "$command\n\n$note", positive = OeDialogAction("复制进入命令") {
            activity.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("项目", command))
        }, negative = OeDialogAction("完成"), modal = true))
    }

    private fun checkTarget(target: ProjectTarget) {
        if (!target.current() || Thread.currentThread().isInterrupted) throw ProjectProblem("会话已切换或停止。请重新打开项目。")
    }

    private fun work(target: ProjectTarget, title: String, timeoutMs: Long = 600_000L, operation: () -> (() -> Unit)) {
        if (job?.isActive == true) return toast("请先完成当前操作。")
        val progress = OeDialogSpec(title, "请保持当前会话。停止等待不会撤销已完成的写入。",
            positive = OeDialogAction("停止等待") {
                job?.cancel()
                message("已停止等待", "请核对两端目录后再试。")
            }, cancelable = false, modal = true)
        host.show(progress)
        job = activity.lifecycleScope.launch {
            val next = try {
                withTimeout(timeoutMs) { runInterruptible(Dispatchers.IO) {
                    checkTarget(target)
                    // One in-process transaction at a time, including across
                    // instances linked to the same tree and cancelled workers.
                    if (!projectBusy.compareAndSet(false, true)) throw ProjectProblem("另一项目录操作尚未结束，请稍后重试。")
                    try {
                        operation().also { checkTarget(target) }
                    } finally {
                        projectBusy.set(false)
                    }
                } }
            } catch (_: TimeoutCancellationException) {
                { message("项目操作超时", "请检查两端内容和存储设备。") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val detail = when (e) {
                    is ProjectProblem -> e.message.orEmpty()
                    is PhoneDocuments.Occupied -> "已有同名目标，请选择其他文件夹。"
                    is PhoneDocuments.TooLarge -> "请将每个文件控制在 4 MiB 以内，项目总计不超过 8 MiB。"
                    is PhoneDocuments.AccessDenied, is SecurityException -> "授权不可用，请重新关联目录。"
                    else -> "请检查目录访问权限、文件名和剩余空间。保存中断时目标可能不完整。"
                }
                val failed: () -> Unit = { message("项目操作未完成", detail) }
                failed
            }
            activity.lifecycle.withResumed { next() }
        }
    }

    private fun confirm(title: String, detail: String, action: String, risk: Boolean = false, run: () -> Unit) {
        host.show(OeDialogSpec(title, detail, positive = OeDialogAction(action, risk) { run() },
            negative = OeDialogAction("取消"), modal = true))
    }
    private fun message(title: String, detail: String) =
        host.show(OeDialogSpec(title, detail, positive = OeDialogAction("知道了"), modal = true))
    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()

    private companion object {
        val projectBusy = java.util.concurrent.atomic.AtomicBoolean()
    }
}
