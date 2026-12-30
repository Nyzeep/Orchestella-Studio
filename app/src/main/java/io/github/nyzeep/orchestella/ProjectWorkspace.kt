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
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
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
    private val web = WebLabWorkspace(activity, projectBusy) { create(it, ProjectTemplates.web) }
    private val setup = DebianWorkspace(activity,
        projects = { store },
        templates = { selectTarget(it, ::templates) },
        newNotes = { create(it.original(), ProjectTemplates.notes) },
        backupNotes = ::backupNotes)
    private class Request(val target: ProjectTarget, val export: ProjectExport?, val readOnly: Boolean,
                          val expected: ProjectLink?, val location: ProjectLocation)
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
                    export(pending.target, pending.export, uri, flags)
                } else review(pending.target, uri, if (pending.readOnly) Intent.FLAG_GRANT_READ_URI_PERMISSION else flags,
                    pending.expected, pending.location)
            }
        }
    }

    private val artifacts = ArtifactWorkspace(activity, projectBusy, { store }) { target, name ->
        target.projectAccount == null && setup.manages(target, name)
    }

    fun usb(target: ProjectTarget) = peripherals.show(target)

    fun changedInstance() {
        artifacts.leave()
        web.release()
        setup.release()
    }

    fun show(target: ProjectTarget) = selectTarget(target, ::showOptions)

    fun exportFile(target: TerminalProjectTarget) = selectTarget(target) { active ->
        if (active is TerminalProjectTarget) artifacts.show(active)
    }

    private fun selectTarget(target: ProjectTarget, next: (ProjectTarget) -> Unit) {
        if (target !is TerminalProjectTarget || !target.bound.umlSerial) {
            return next(target)
        }
        val w04 = DesktopEntryPolicy.isolatedWaylandProfile
        activity.lifecycleScope.launch {
            val selected = runInterruptible(Dispatchers.IO) {
                runCatching {
                    val store = InstanceLifecycle.FileStore(activity.filesDir.toPath().resolve("instances"))
                    val instance = store.load(target.bindingKey)
                    val distro = instance.distro()
                    val release = ServerWorkspacePolicy.select(target.bound.umlProfile, distro.id(), distro.version())
                    if (w04) require(instance.id() == target.bindingKey && target.bound.umlProfile != null &&
                        instance.kernelProfile() == target.bound.umlProfile)
                    val user = if (GuestFeatureSessionPolicy.privateServices(w04, distro.id(), distro.version(),
                            instance.kernelProfile())) {
                        instance.defaultUser().also { require(GuestFeatureSessionPolicy.editorAccount(it)) }
                    } else null
                    TerminalProjectTarget(target.bound, release, user)
                }.getOrNull()
            }
            activity.lifecycle.withResumed {
                if (!target.current()) return@withResumed
                if (w04 && selected == null) {
                    host.show(OeDialogSpec("尚不能核对实例和普通账号", "已暂停新建与关联。请重试，或手动另存原交换目录中的项目。",
                        positive = OeDialogAction("重新核对") { selectTarget(target, next) },
                        neutral = OeDialogAction("另存原项目") { chooseExport(target.original()) },
                        negative = OeDialogAction("返回"), modal = true))
                } else next(selected ?: target)
            }
        }
    }

    private fun showOptions(active: ProjectTarget) {
        val original = (active as? TerminalProjectTarget)?.original() ?: active
        val blocked = store.blocked(active)
        val link = if (blocked) null else store.get(active)
        val recovery = if (blocked) null else store.pending(active)
        val target = if ((recovery?.link ?: link)?.privateRoot == true) active else original
        if (!target.current()) return message("会话已更换", "请重新打开项目目录。")
        if (request != null || job?.isActive == true) return toast("请先完成当前操作。")
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (recovery != null) {
            if (link == recovery.link) actions.add("检查手机写入进度" to {
                work(target, "核对手机和恢复副本") {
                    store.checkAccess(target, link)
                    val detail = store.inspect(target, recovery, tree(target, link))
                    val done: () -> Unit = { message("检查结果", detail) }
                    done
                }
            })
            fun recover(label: String, name: String) {
                actions.add(label to {
                    work(target, "正在复核恢复副本") {
                        val digest = ProjectRules.digest(store.recoveryFiles(target, recovery, name))
                        val plan = ProjectExport(store.location(target), name, unique("rescue"), digest, recovery)
                        val next: () -> Unit = { pick(target, plan) }
                        next
                    }
                })
            }
            recover("核对并另存写回前备份", recovery.backup)
            recovery.staged?.let { recover("另存待写版本", it) }
            actions.add("已核对，清除写回提醒" to {
                confirm("已核对两端和备份？", "只清除提醒，保留全部文件。", "清除提醒") {
                    work(target, "更新提醒") {
                        store.acknowledge(target, recovery)
                        val next: () -> Unit = { show(target) }
                        next
                    }
                }
            })
        }
        if (active is TerminalProjectTarget && active.server != null) {
            if (web.supports(active) && recovery == null && !blocked) actions.add("打开本地网页项目" to { web.show(active) })
            actions.add("${active.server.title} 开发与服务器" to { setup.show(active.original()) })
        }
        if (link != null) actions.add("比较与同步" to { compare(target, link) })
        actions.add(phoneFolder.label() to { phoneFolder.show(target) })
        if (!blocked && recovery == null) {
            actions.add("关联手机项目目录" to { pick(active, null) })
            actions.add("只读关联手机目录" to { pick(active, null, readOnly = true) })
        }
        if (!blocked && recovery == null) actions.add("从开发模板新建" to { templates(active) })
        actions.add("另存 Linux 项目到手机" to { chooseExport(active) })
        val canExportFile = active is TerminalProjectTarget && active.bound.available() && !blocked && recovery == null
        if (canExportFile) {
            actions.add("导出单个成果文件" to { artifacts.show(active) })
        }
        if (active !== original) actions.add("另存原交换目录中的项目" to { chooseExport(original) })
        actions.add("查看项目草稿" to { showDraft(active) })
        if (link != null && recovery == null) actions.add("解除目录关联" to { forget(target, link) })
        val label = link?.let {
            val mode = when {
                it.legacy -> "旧版关联只读，重新关联后可写回"
                it.allowWrite -> "写回前需确认"
                else -> "本实例只读"
            }
            val exclusions = it.excluded.sorted().joinToString("、").ifEmpty { "无" }
            "手动同步 · $mode\n手机原件  ${it.sourceName ?: sourceLabel(it.uri)}\nLinux 副本  ${target.basePath}/${it.name}\n" +
                "两端独立保存，修改不会自动传到另一端。\n${ProjectPreflight.PROTECTED} 额外排除目录为$exclusions。"
        } ?: "关联后在 Linux 创建独立副本，修改后手动同步。只想临时读文件，可选「按需打开手机目录」。\n每个文件最多 4 MiB，共 8 MiB、192 项、6 层。支持中文，每个名称最多 255 个 UTF-8 字节。"
        val warning = if (blocked) {
            "关联或恢复记录无法识别，已保留记录并暂停同步。请检查 Linux 备份目录，仍可手动另存其他项目。\n\n"
        } else recovery?.let {
            "上次写回未确认完成，手机目录可能只更新了部分文件。\n" +
                "上次原件 ${sourceLabel(it.link.uri)} · 副本 ${target.basePath}/${it.link.name} (${it.expected.take(12)})\n" +
                "写回前备份 ${target.basePath}/${it.backup} (${it.link.digest.take(12)})\n" +
                it.staged?.let { name -> "待写版本 ${target.basePath}/$name\n" }.orEmpty() + "\n"
        }.orEmpty()
        val route = if (canExportFile) "\n仅导出 Linux 中的一个大文件，请选「导出单个成果文件」，最多 1 GiB。"
            else ""
        menu("项目目录", warning + label + route, actions)
    }

    private fun menu(title: String, detail: String, actions: List<Pair<String, () -> Unit>>) {
        host.show(OeDialogSpec(title, detail, items = actions.map { it.first },
            onItemSelected = { actions[it].second() }, modal = true))
    }

    private fun pick(target: ProjectTarget, export: ProjectExport?, readOnly: Boolean = false) {
        if (!target.current() || request != null || job?.isActive == true) return toast("请重新打开项目。")
        val rationale = if (export == null) {
            val mode = if (readOnly) "只记住读取权限，不能写回原目录。" else "记住系统授予的读写权限，写回前会再次确认。"
            "请选择可信的项目文件夹。$mode\n${ProjectPreflight.LIMITS}\n${ProjectPreflight.PROTECTED}\n" +
                "选好后先查看范围，可按需排除 node_modules、build 或 __pycache__ 目录。" +
                "确认后才读取文件并创建 Linux 副本。原关联的副本仍保留。"
        } else "请在原项目以外选择保存位置。将新建文件夹 ${export.destination}，保留已有文件。"
        confirm(if (export == null) "关联项目目录" else "另存项目", rationale, "选择文件夹") {
            if (!target.current()) return@confirm toast("会话已更换。")
            work(target, "核对项目位置") {
                val source = export?.source ?: store.location(target)
                store.checkLocation(target, source)
                val next: () -> Unit = {
                    request = Request(target, export, readOnly, store.get(target), source)
                    try {
                        picker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or (if (readOnly) 0 else Intent.FLAG_GRANT_WRITE_URI_PERMISSION) or
                                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION))
                    } catch (_: RuntimeException) {
                        request = null
                        message("未能打开文件选择器", "请检查系统文件管理器是否可用。")
                    }
                }
                next
            }
        }
    }

    private fun tree(target: ProjectTarget, link: ProjectLink) =
        AndroidProjectTree(activity.contentResolver, link.uri, link.excluded, link.sourceName) { checkTarget(target) }

    private fun review(
        target: ProjectTarget, uri: Uri, flags: Int, expected: ProjectLink?, source: ProjectLocation,
        excluded: Set<String> = emptySet(),
    ) {
        work(target, "正在检查目录范围") {
            store.checkLocation(target, source)
            if (store.blocked(target) || store.pending(target) != null || store.get(target) != expected) {
                throw ProjectProblem("项目关联或恢复状态已变化，请重新选择。")
            }
            val report = AndroidProjectTree(activity.contentResolver, uri, excluded, null) { checkTarget(target) }.preflight()
            val next: () -> Unit = {
                val options = mutableListOf<Pair<String, () -> Unit>>()
                if (report.allowed) options.add("确认创建副本" to {
                    connect(target, uri, flags, expected, source, excluded, report)
                })
                for (name in ProjectPreflight.optional) {
                    val selected = name in excluded
                    options.add((if (selected) "取消排除 $name" else "排除 $name 目录") to {
                        review(target, uri, flags, expected, source, if (selected) excluded - name else excluded + name)
                    })
                }
                options.add("取消" to {})
                val mode = if (flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION == 0) "只读关联" else "手动确认写回"
                val filter = excluded.sorted().joinToString("、").ifEmpty { "无" }
                val tip = if (report.allowed) "" else "\n只想临时读手机文件，可返回选择「按需打开手机目录」。"
                menu("确认项目范围", report.describe() + tip + "\n\n$mode。额外排除目录（各层同名）为$filter。" +
                    "\n${ProjectPreflight.LIMITS}\n${ProjectPreflight.PROTECTED}", options)
            }
            next
        }
    }

    private fun connect(
        target: ProjectTarget, uri: Uri, flags: Int, expected: ProjectLink?, source: ProjectLocation,
        excluded: Set<String>, report: ProjectPreflight,
    ) {
        work(target, "读取手机项目") {
            store.checkLocation(target, source)
            if (store.blocked(target) || store.pending(target) != null) throw ProjectProblem("请先核对原关联和恢复记录。")
            if (store.get(target) != expected) throw ProjectProblem("当前关联已变化。")
            val phone = AndroidProjectTree(activity.contentResolver, uri, excluded, report.folder) { checkTarget(target) }
            val files = phone.confirmed(report)
            val base = phone.folderName().takeIf { runCatching { ProjectRules.checkRoot(it) }.isSuccess } ?: "project"
            val name = ProjectRules.withSuffix(base, unique(""))
            val digest = ProjectRules.digest(files)
            val link = ProjectLink(uri, name, digest, flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0,
                ProjectDiff.index(files), privateRoot = source.root == ProjectRoots.PRIVATE,
                excluded = excluded, sourceName = report.folder)
            store.withGrant(uri, flags) {
                checkTarget(target)
                target.publish(name, files)
                checkTarget(target)
                if (ProjectRules.digest(target.snapshot(name)) != digest || ProjectRules.digest(phone.confirmed(report)) != digest) {
                    throw ProjectProblem("导入期间内容发生变化。未切换关联，请检查 Linux 副本 $name。")
                }
                store.checkLocation(target, source)
                store.set(target, link, expected)
            }
            val next: () -> Unit = {
                created(
                    target,
                    name,
                    if (link.allowWrite) "已关联手机目录" else "已只读关联手机目录",
                    "原件位置: ${sourceLabel(uri)}\nLinux 副本: ${target.basePath}/$name（独立快照副本，非读写挂载）\n" +
                        "写回状态: 已一致 · 摘要 ${digest.take(12)}\n${summary(files)}。修改后点「比较与同步」。",
                )
            }
            next
        }
    }

    private fun compare(target: ProjectTarget, link: ProjectLink) {
        work(target, "正在比较两端文件") {
            store.checkAccess(target, link)
            val phone = tree(target, link).snapshot()
            val linux = target.snapshot(link.name)
            ProjectRules.checkVersion(phone.keys, link.digestVersion)
            ProjectRules.checkVersion(linux.keys, link.digestVersion)
            val report = ProjectDiff.compare(
                sourceLabel = sourceLabel(link.uri),
                copyPath = "${target.basePath}/${link.name}",
                baseDigest = link.digest,
                phone = phone,
                linux = linux,
                base = link.base,
            )
            val a = report.phoneDigest
            val b = report.linuxDigest
            store.checkAccess(target, link)
            val pending = store.pending(target) != null
            if (!link.legacy && !pending && report.state == ProjectRules.State.SAME && (a != link.digest || link.base == null)) {
                store.set(target, link.revision(phone), link)
            }
            val preview = report.formatPreview()
            val plan = ProjectExport(store.location(target), link.name, unique("copy"), b, link = link, phoneDigest = a)
            val canCombine = report.combined != null
            val inScope = runCatching { ProjectPreflight.checkIncluded(linux, link.excluded) }.isSuccess
            val canWrite = !pending && inScope && store.writable(link) && !report.hasStructuralChange
            val state = report.state
            val legacyCheck = if (link.legacy) {
                val unchangedPhone = ProjectRules.matches(phone, link.digest, link.digestVersion)
                val unchangedLinux = ProjectRules.matches(linux, link.digest, link.digestVersion)
                when {
                    unchangedPhone && unchangedLinux -> "两端均与旧记录一致。"
                    unchangedPhone -> "仅手机原件与旧记录一致。"
                    unchangedLinux -> "仅 Linux 副本与旧记录一致。"
                    else -> "两端均未通过旧记录核验。"
                }
            } else null
            val save = OeDialogAction("另存 Linux 副本") { pick(target, plan) }
            val next: () -> Unit = {
                when {
                    pending -> previewDialog("请先核对上次写回", "返回「项目目录」可检查进度和另存恢复副本。\n\n$preview", save)
                    legacyCheck != null -> previewDialog("旧版关联只读", "$legacyCheck 请先另存需要保留的修改，再重新关联手机目录。\n\n$preview", save)
                    state == ProjectRules.State.SAME -> previewDialog("两端内容一致", preview, OeDialogAction("知道了"))
                    state == ProjectRules.State.CONFLICT && canCombine -> previewDialog(
                        "两端都有修改",
                        "合并到新目录，保留两端原件。只改一边的取新版，单边删除的仍保留。同名文件都改过时保留手机版，Linux 版加 .linux 后缀。\n\n$preview",
                        OeDialogAction("合并另存") { pick(target, plan.copy(combine = true)) }, save,
                    )
                    state == ProjectRules.State.CONFLICT -> previewDialog(
                        "两端都有修改", "缺少逐项记录、名称或结构冲突，或合并后超过限制。请另存 Linux 版本，保留手机原件。\n\n$preview", save,
                    )
                    state == ProjectRules.State.PHONE -> previewDialog(
                        "手机目录有更新", "将在 Linux 新建副本并切换关联，保留原副本 ${link.name}。\n\n$preview",
                        OeDialogAction("获取新版本") { pull(target, link, a) },
                    )
                    !inScope -> previewDialog("副本中出现已排除的目录", "可将完整 Linux 项目另存到新目录。手机原件将保留。\n\n$preview", save)
                    !canWrite -> previewDialog("请另存到新目录", "当前关联只读或涉及删除、改名、类型变化。手机原件将保留。\n\n$preview", save)
                    else -> previewDialog(
                        "写回前差异预览",
                        "建议另存到新目录。写回会先在 Linux 保存两份恢复副本，再逐项修改手机原件。中断可能只写入一部分。\n\n$preview",
                        save, OeDialogAction("备份并写回", true) { push(target, link, a, b) },
                    )
                }
            }
            next
        }
    }

    private fun previewDialog(title: String, detail: String, action: OeDialogAction, other: OeDialogAction? = null) {
        val observer = object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) = host.dismiss()
        }
        activity.lifecycle.addObserver(observer)
        host.show(OeDialogSpec(title, detail, positive = action, neutral = other, negative = OeDialogAction("取消"),
            modal = true, onDismissed = { activity.lifecycle.removeObserver(observer) }))
    }

    private fun pull(target: ProjectTarget, link: ProjectLink, expected: String) {
        work(target, "正在获取新版本") {
            store.checkAccess(target, link)
            val files = tree(target, link).snapshot()
            if (ProjectRules.digest(files) != expected || store.get(target) != link ||
                ProjectRules.digest(target.snapshot(link.name)) != link.digest) throw ProjectProblem("内容已变化，请重新比较。")
            val name = unique("project")
            checkTarget(target)
            target.publish(name, files)
            store.checkAccess(target, link)
            if (ProjectRules.digest(target.snapshot(name)) != expected ||
                ProjectRules.digest(target.snapshot(link.name)) != link.digest ||
                ProjectRules.digest(tree(target, link).snapshot()) != expected) {
                throw ProjectProblem("获取期间内容发生变化，未切换关联。请检查 Linux 副本 $name。")
            }
            store.set(target, link.copy(name = name).revision(files), link)
            val next: () -> Unit = { created(target, name, "已获取新版本", "原项目 ${link.name} 保持不变。") }
            next
        }
    }

    private fun push(target: ProjectTarget, link: ProjectLink, original: String, digest: String) {
        work(target, "正在备份并写回") {
            store.checkAccess(target, link, write = true)
            val old = tree(target, link).snapshot()
            val files = target.snapshot(link.name)
            if (ProjectRules.digest(old) != original || ProjectRules.digest(files) != digest) {
                throw ProjectProblem("预览后内容已变化，请重新比较。")
            }
            if (store.pending(target) != null) throw ProjectProblem("请返回「项目目录」核对上次写回的备份。")
            val backup = unique("backup")
            val path = "${target.basePath}/$backup"
            val record = try {
                store.writeBack(target, link, backup, old, files, tree(target, link))
            } catch (e: Exception) {
                if (store.pending(target)?.backup != backup) throw e
                throw ProjectProblem(
                    "写回未完成，请核对两端目录。\n" +
                        "原件位置: ${sourceLabel(link.uri)}\n" +
                        "Linux 副本: ${target.basePath}/${link.name}（完整保留，可重新另存）\n" +
                        "手机原内容备份: $path（摘要 ${link.digest.take(12)}）\n在「项目目录」检查写入进度，另存原件或待写版本。",
                )
            }
            val next: () -> Unit = {
                message(
                    "已写回并校验",
                    "原件位置: ${sourceLabel(link.uri)}\nLinux 副本: ${target.basePath}/${link.name}\n" +
                        "写回状态: 已写回并复核一致（摘要 ${digest.take(12)}）\n原内容备份在 $path。待写版本保存在 ${target.basePath}/${record.staged}。",
                )
            }
            next
        }
    }

    private fun forget(target: ProjectTarget, link: ProjectLink) {
        confirm("解除关联？", "保留两端所有文件，停止使用本实例对应的目录授权。", "解除关联") {
            work(target, "解除关联") {
                store.set(target, null, link)
                val done: () -> Unit = { message("已解除关联", "两端的项目文件都已保留。") }
                done
            }
        }
    }

    private fun showDraft(target: ProjectTarget) {
        work(target, "正在核对草稿") {
            val draft = store.rescueDraft(target)
            val next: () -> Unit = {
                if (draft == null) message("没有待处理草稿", "内置网页编辑器在确认保存时保留一份草稿，读回成功后清除。")
                else {
                    val source = if (target is TerminalProjectTarget && draft.source.root != ProjectRoots.PRIVATE) {
                        target.original()
                    } else target
                    val preview = draft.text.take(2048) + if (draft.text.length > 2048) "\n…仅展示开头，另存包含全文。" else ""
                    host.show(OeDialogSpec("未确认保存的草稿",
                        "${draft.name}/${draft.entry}\n可在原卷另存到新目录。草稿保留到确认保存、手动清除或删除实例。",
                        longText = preview, positive = OeDialogAction("另存到新目录") {
                            work(source, "正在核对并另存草稿") {
                                store.checkLocation(source, draft.source)
                                if (store.rescueDraft(source)?.revision != draft.revision) throw ProjectProblem("草稿已变化。")
                                val name = unique("draft")
                                val files = mapOf("index.html" to draft.text.toByteArray())
                                source.publish(name, files)
                                if (ProjectRules.digest(source.snapshot(name)) != ProjectRules.digest(files)) {
                                    throw ProjectProblem("另存后核对失败，请检查 $name。草稿已保留。")
                                }
                                val done: () -> Unit = { created(source, name, "草稿已另存", "新目录中有 index.html，原件与草稿都已保留。") }
                                done
                            }
                        }, neutral = OeDialogAction("清除草稿", true) {
                            confirm("清除草稿？", "此操作无法撤销。手机与 Linux 项目文件不变。", "确认清除", true) {
                                work(target, "正在清除草稿") {
                                    store.discardDraft(target, draft)
                                    val done: () -> Unit = { message("草稿已清除", "未更改项目文件。") }
                                    done
                                }
                            }
                        }, negative = OeDialogAction("返回"), modal = true))
                }
            }
            next
        }
    }

    private fun chooseExport(target: ProjectTarget) {
        work(target, "核对项目位置") {
            val source = store.location(target)
            val initial = store.last(target).orEmpty()
            val next: () -> Unit = { exportName(target, initial, source) }
            next
        }
    }

    private fun exportName(target: ProjectTarget, initial: String, source: ProjectLocation) {
        host.show(OeDialogSpec("另存 Linux 项目", "输入 ${target.basePath} 下的一级项目目录名。",
            input = OeDialogInput(label = "项目目录名", initial = initial),
            positive = OeDialogAction("下一步") { name ->
                try {
                    ProjectRules.checkRoot(name)
                    if (target is TerminalProjectTarget && target.projectAccount == null && setup.manages(target, name)) {
                        backupNotes(target, name)
                    } else {
                        work(target, "正在核对 Linux 项目") {
                            store.checkLocation(target, source)
                            val plan = ProjectExport(source, name, name, ProjectRules.digest(target.snapshot(name)))
                            store.checkLocation(target, source)
                            val next: () -> Unit = { pick(target, plan) }
                            next
                        }
                    }
                } catch (e: ProjectProblem) {
                    message("目录名不可用", e.message.orEmpty())
                }
            }, negative = OeDialogAction("取消"), modal = true))
    }

    private fun backupNotes(requested: TerminalProjectTarget, name: String) {
        val target = requested.original()
        val destination = unique("notes-backup")
        val path = "${target.basePath}/$destination"
        confirm("备份便签数据库？",
            "将 $name 中已提交的便签备份到 $path。\n\n服务可继续运行。只复制数据库，最多 4 MiB，不覆盖文件。完成后可单独选择是否另存到手机。",
            "在实例内备份") {
            if (!setup.manages(target, name)) return@confirm toast("便签服务已变化，请重新检测。")
            work(target, "正在备份并核验便签", timeoutMs = 60_000L) {
                val source = store.location(target)
                val child = target.openGuestPort()
                val count = try {
                    setup.copyDatabase(child, target, name, destination)
                } catch (problem: DebianSetup.Problem) {
                    throw ProjectProblem(problem.message.orEmpty())
                } finally { child.close() }
                store.checkLocation(target, source)
                val done: () -> Unit = {
                    host.show(OeDialogSpec("备份已核验", "$count 条便签\n$path/notes.sqlite3\n\n副本仅保存在实例内。请在删除实例前另存。",
                        positive = OeDialogAction("另存到手机") {
                            work(target, "正在核对便签备份") {
                                store.checkLocation(target, source)
                                val saved = target.snapshot(destination)
                                if (saved.keys != setOf("notes.sqlite3") || saved["notes.sqlite3"] == null) {
                                    throw ProjectProblem("备份已保存在 $path，请检查目录内容后重试。")
                                }
                                store.checkLocation(target, source)
                                val plan = ProjectExport(source, destination, destination, ProjectRules.digest(saved))
                                val chooseFolder: () -> Unit = { pick(target, plan) }
                                chooseFolder
                            }
                        },
                        negative = OeDialogAction("完成"), modal = true))
                }
                done
            }
        }
    }

    private fun export(target: ProjectTarget, plan: ProjectExport, uri: Uri, flags: Int) {
        if (target is TerminalProjectTarget && target.projectAccount == null && setup.manages(target, plan.name)) {
            return message("便签服务正在运行", "请使用本机服务器中的「备份便签数据库」，或停止服务后再另存整个项目。")
        }
        work(target, "正在另存项目") {
            if (flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION == 0) throw PhoneDocuments.AccessDenied()
            store.checkDestination(target, plan, uri)
            val files = store.exportFiles(target, plan) { tree(target, requireNotNull(plan.link)).snapshot() }
            val digest = ProjectRules.digest(files)
            store.checkDestination(target, plan, uri)
            AndroidProjectTree(activity.contentResolver, uri) { checkTarget(target) }.export(plan.destination, files)
            val done: () -> Unit = {
                message(
                    "项目已另存",
                    "原 Linux 副本: ${target.basePath}/${plan.name}（仍保留）\n" +
                        "目标位置: ${sourceLabel(uri)}/${plan.destination}\n" +
                        "状态: 已写入新目录并复核摘要 ${digest.take(12)}\n${summary(files)}",
                )
            }
            done
        }
    }

    private fun templates(target: ProjectTarget) {
        val options = ProjectTemplates.available(target.bindingKey == "lite")
        menu("开发模板", "只创建源文件。内容可以先查看，运行命令由你决定。", options.map { starter ->
            if (starter === ProjectTemplates.notes && target is TerminalProjectTarget && target.server != null) {
                "便签 API · 先检查权限和端口" to { setup.inspectServer(target.original()) }
            } else {
                starter.title to {
                    val destination = if (target is TerminalProjectTarget && starter !== ProjectTemplates.web) target.original() else target
                    create(destination, starter)
                }
            }
        })
    }

    private fun create(target: ProjectTarget, starter: ProjectTemplate) {
        val name = unique(starter.name)
        confirm(starter.title, starter.help + "\n\n${target.basePath}/$name", "创建项目") {
            work(target, "正在创建项目") {
                if (store.blocked(target) || store.pending(target) != null) throw ProjectProblem("请先核对原关联和恢复记录。")
                val source = store.location(target)
                val expected = ProjectRules.digest(starter.files)
                target.publish(name, starter.files)
                val saved = target.snapshot(name)
                if (ProjectRules.digest(saved) != expected) throw ProjectProblem("模板回读不一致，未切换项目。请检查 $name。")
                store.checkLocation(target, source)
                store.remember(target, name, saved)
                val done: () -> Unit = {
                    if (target is TerminalProjectTarget && target.server != null && starter === ProjectTemplates.notes) {
                        setup.created(target.original(), name)
                    } else if (starter === ProjectTemplates.web && target is TerminalProjectTarget && web.supports(target)) {
                        web.created(target, name)
                    } else {
                        created(target, name, "项目已创建", "进入目录后运行 sh run.sh。说明见 README.md。")
                    }
                }
                done
            }
        }
    }

    private fun unique(prefix: String) = prefix + "-" + UUID.randomUUID().toString().take(6)
    private fun sourceLabel(uri: Uri): String {
        val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment.orEmpty()
        val clipped = if (id.length > 64) "…" + id.takeLast(63) else id
        return if (clipped.isBlank()) "已授权手机目录" else "SAF:$clipped"
    }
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
                message("已停止等待", "请重新进入「项目目录」核对两端。未确认完成的写回会显示备份位置和摘要。")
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
                    is PhoneDocuments.Incomplete -> "文件长度与手机提供的信息不一致。请确认文件已保存完整，再重新比较。"
                    is PhoneDocuments.AccessDenied, is SecurityException -> "授权不可用，请重新关联目录。"
                    else -> "请检查目录访问权限、文件名和剩余空间。保存中断时目标可能不完整。"
                }
                val failed: () -> Unit = { message("项目操作未完成", detail) }
                failed
            }
            activity.lifecycle.withResumed {
                job = null
                if (target.current()) next() else message("会话已更换", "请在原实例重新打开项目目录，核对两端内容。")
            }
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
