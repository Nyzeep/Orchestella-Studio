package io.github.nyzeep.orchestella

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import io.github.nyzeep.orchestella.ui.design.components.OeDialogAction
import io.github.nyzeep.orchestella.ui.design.components.OeDialogHost
import io.github.nyzeep.orchestella.ui.design.components.OeDialogInput
import io.github.nyzeep.orchestella.ui.design.components.OeDialogSpec
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Explicit, foreground-only single-file export. Never persist or replay picker callbacks. */
internal class ArtifactWorkspace(
    private val activity: ComponentActivity,
    private val projectBusy: AtomicBoolean,
    private val links: () -> ProjectLinks,
    private val managed: (TerminalProjectTarget, String) -> Boolean,
) : DefaultLifecycleObserver {
    private val host get() = OeDialogHost.attach(activity)
    private var dialog: OeDialogHost.Handle? = null
    private var pending: ArtifactRequest? = null
    private var waitingForPicker = false
    private var running: ArtifactExport? = null
    private var selection = 0L
    private val picker = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val request = pending
        pending = null
        waitingForPicker = false
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val tree = result.data?.data
        val epoch = selection
        activity.lifecycleScope.launch {
            activity.lifecycle.withResumed {
                if (request == null || selection != epoch || !request.target.current() ||
                    managed(request.target, request.path.substringBefore('/'))) {
                    message("选择已失效", "请回到原实例重新选择。")
                } else if (tree == null || tree.scheme != "content" || !DocumentsContract.isTreeUri(tree)) {
                    message("未取得文件夹", "请使用系统选择器选择可读写的文件夹。")
                } else start(request, tree, result.data?.flags ?: 0)
            }
        }
    }

    init { activity.lifecycle.addObserver(this) }

    override fun onStop(owner: LifecycleOwner) {
        // Opening DocumentsUI is expected to stop this Activity. No transfer
        // starts until the same activity, instance and tab have resumed.
        running?.leave()
    }

    fun leave() {
        selection++
        pending = null
        running?.leave()
        dialog?.dismiss()
        dialog = null
    }

    private fun present(spec: OeDialogSpec) {
        dialog = OeDialogHost.Handle(host, spec)
        host.show(spec)
    }

    fun show(target: TerminalProjectTarget) {
        if (ArtifactReceipts.lane.occupied()) return stillRunning()
        if (!target.current() || !target.bound.available() || waitingForPicker || projectBusy.get()) {
            return message("暂不能导出", "请确认原会话仍在运行，且没有其他目录操作。")
        }
        val store = links()
        if (store.blocked(target) || store.pending(target) != null) {
            return message("请先核对项目", "请在「项目目录与开发模板」核对原关联和上次写回，再导出文件。")
        }
        if (target.projectAccount == null) return enter(target)
        present(OeDialogSpec("选择 Linux 来源", "只读取所选目录中的一个普通文件。",
            items = listOf("普通账号项目 · ${target.basePath}", "原交换目录 · ${target.original().basePath}"),
            onItemSelected = { enter(if (it == 0) target else target.original()) }, modal = true))
    }

    private fun enter(target: TerminalProjectTarget) {
        present(OeDialogSpec("导出单个成果文件", "输入相对于 ${target.basePath} 的路径，例如 demo/build.zip。" +
            "最多 1 GiB、7 段名称，不能使用链接。Linux 需安装 Python 3 和 stty。",
            input = OeDialogInput(label = "文件相对路径", monospace = true),
            positive = OeDialogAction("下一步") { path -> prepare(target, path) },
            negative = OeDialogAction("取消"), modal = true))
    }

    private fun prepare(target: TerminalProjectTarget, path: String) {
        val name = try {
            ArtifactDocuments.proposedName(path)
        } catch (_: ProjectProblem) {
            return message("请检查相对路径", "最多 7 段，每段以字母或数字开头。可用中文、点、连字符和下划线，不含空格、连续点或末尾点。")
        }
        if (managed(target, path.substringBefore('/'))) {
            return message("便签服务正在运行", "请先使用「备份便签数据库」，或停服后再导出。")
        }
        val epoch = selection
        activity.lifecycleScope.launch {
            val store = links()
            val location = withContext(Dispatchers.IO) { runCatching { store.location(target) }.getOrNull() }
            activity.lifecycle.withResumed {
                if (epoch != selection || location == null || !target.current()) {
                    return@withResumed message("无法核对来源", "请检查实例和原卷后重试。")
                }
                present(OeDialogSpec("选择项目以外的文件夹",
                    "将新建 $name，不覆盖同名文件。请选择不含隐私的独立目录，本次导出不持久保存目录授权。\n\n" +
                        "请保持终端在前台，导出后会重新打开副本并核对全文。取消或中断可能留下未完成的副本，请核对后手动处理。",
                    positive = OeDialogAction("选择文件夹") {
                        if (selection != epoch || !target.current() || waitingForPicker) {
                            return@OeDialogAction message("选择已失效", "请回到原会话重新选择。")
                        }
                        pending = ArtifactRequest(target, location, path, name)
                        waitingForPicker = true
                        try {
                            picker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION))
                        } catch (_: RuntimeException) {
                            pending = null
                            waitingForPicker = false
                            message("无法打开选择器", "请确认系统文件管理器可用。")
                        }
                    }, negative = OeDialogAction("取消"), modal = true))
            }
        }
    }

    private fun start(request: ArtifactRequest, tree: Uri, flags: Int) {
        if (projectBusy.get()) return message("暂不能导出", "请先完成其他目录操作。")
        val task = ArtifactExport(request)
        val result = task.start(activity.applicationContext, links(), tree, flags) ?: return stillRunning()
        running = task
        val epoch = selection
        var stopping: OeDialogHost.Handle? = null
        val progress = OeDialogSpec("正在导出成果", "核对实例、文件和读写授权…",
            negative = OeDialogAction("取消导出") {
                task.cancel()
                val notice = OeDialogSpec("正在停止导出", "正在等文件服务关闭。停止等待后仍可到任务中心查看结果。再次导出前请检查目标文件夹。",
                    negative = OeDialogAction("停止等待") { task.leave() }, cancelable = false, modal = true)
                present(notice)
                stopping = dialog
            },
            cancelable = false, modal = true, onDismissed = { user ->
                if (!user && running === task) task.leave()
            })
        present(progress)
        val handle = requireNotNull(dialog)
        activity.lifecycleScope.launch {
            val updates = launch {
                while (handle.isShowing()) {
                    val state = task.status
                    val amount = "${state.bytes} / ${state.total} 字节"
                    progress.progressMessage = when (state.phase) {
                        ArtifactPhase.WRITING -> "正在写入新文件\n$amount"
                        ArtifactPhase.VERIFYING -> "正在从头回读并核对摘要\n$amount"
                        ArtifactPhase.STOPPING -> "正在等待文件服务关闭。可以退出等待，稍后到任务中心核对结果。"
                        else -> null
                    }
                    delay(250)
                }
            }
            val detail = try {
                result.await()
            } finally {
                updates.cancel()
                if (running === task) running = null
            }
            activity.lifecycle.withResumed {
                if (selection != epoch || !request.target.current()) {
                    handle.dismiss()
                    stopping?.dismiss()
                } else if (handle.isShowing() || stopping?.isShowing() == true) {
                    val title = if (task.status.phase == ArtifactPhase.COMPLETE) "成果已核验" else "导出未完成"
                    message(title, detail)
                }
            }
        }
    }

    private fun message(title: String, text: String) {
        present(OeDialogSpec(title, text, positive = OeDialogAction("知道了"), modal = true))
    }

    private fun stillRunning() =
        message("上次导出尚未结束", "请在任务中心核对进度。文件服务关闭前不能重复导出。")
}
