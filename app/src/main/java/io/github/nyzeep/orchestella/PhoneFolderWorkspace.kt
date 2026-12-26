package io.github.nyzeep.orchestella

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import io.github.nyzeep.orchestella.ui.design.components.OeDialogAction
import io.github.nyzeep.orchestella.ui.design.components.OeDialogHost
import io.github.nyzeep.orchestella.ui.design.components.OeDialogSpec
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

/** Uses a temporary, read-only system picker grant. This never takes over a sync association. */
internal class PhoneFolderWorkspace(private val activity: ComponentActivity) : DefaultLifecycleObserver {
    private val host get() = OeDialogHost.attach(activity)
    private val scope get() = activity.lifecycleScope
    private var pending: ProjectTarget? = null
    private var lite: PhoneInput.Lease? = null
    private var session: Session? = null
    private var worker: Job? = null

    private inner class Session(val target: ProjectTarget, uri: Uri) {
        @Volatile var open = true
        val mayRead = {
            activity.checkUriPermission(uri, android.os.Process.myPid(), android.os.Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        @Volatile var command: String? = null
        val folder = PhoneFolder(activity.contentResolver, uri, ::check)
        fun check() {
            if (!open || Thread.currentThread().isInterrupted || !target.current()) throw IOException()
        }
    }

    private val picker = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val target = pending
        pending = null
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val uri = result.data?.data
        val flags = result.data?.flags ?: 0
        scope.launch {
            activity.lifecycle.withResumed {
                if (target == null || !target.current() || uri?.scheme != "content" ||
                    uri.authority.isNullOrBlank() || !DocumentsContract.isTreeUri(uri) ||
                    flags and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0) {
                    fail("授权已失效或终端已切换，请重新选择。")
                } else {
                    stop()
                    val next = Session(target, uri)
                    session = next
                    browse(next, "", 0)
                }
            }
        }
    }

    init { activity.lifecycle.addObserver(this) }

    fun label() = if (session?.command != null) "管理只读共享" else "按需打开手机目录"

    fun show(target: ProjectTarget) {
        if (!target.current()) return
        val current = session
        if (current != null && current.target.current() && current.command != null &&
            current.target.bindingKey == target.bindingKey) return connected(current)
        stop()
        if (pending != null) return
        host.show(OeDialogSpec("按需打开手机目录",
            "选择手机或已挂载 U 盘中的一个文件夹，只读浏览并提取需要的文件。不会整目录复制，也不更改同步关联。" +
                "隐藏项和不安全名称不显示。请只选择可信内容。",
            positive = OeDialogAction("选择文件夹") {
                if (target.current()) {
                    pending = target
                    try {
                        picker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION))
                    } catch (_: RuntimeException) {
                        pending = null
                        fail("无法打开系统目录选择器。")
                    }
                }
            }, negative = OeDialogAction("取消"), modal = true))
    }

    override fun onStop(owner: LifecycleOwner) = stop()

    private fun stop() {
        session?.open = false
        session = null
        lite?.close()
        lite = null
        worker?.cancel()
        worker = null
    }

    private fun fail(message: String) {
        stop()
        if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            host.show(OeDialogSpec("只读共享", message, positive = OeDialogAction("知道了"), modal = true))
        }
    }

    private fun <T> read(s: Session, label: String, task: () -> T, display: (T) -> Unit) {
        if (session !== s) return
        host.show(OeDialogSpec(label, cancelable = false, modal = true, negative = OeDialogAction("取消") { stop() }))
        worker = scope.launch {
            try {
                val result = runInterruptible(Dispatchers.IO) { s.check(); task().also { s.check() } }
                if (session === s) display(result)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (session === s) fail(when (e) {
                    is ProjectProblem -> e.message.orEmpty()
                    is PhoneDocuments.TooLarge -> "单次提取最多 4 MiB。完整 Linux 可使用终端只读共享。"
                    else -> "文件、授权或会话已变化，请重新打开。"
                })
            }
        }
    }

    private fun browse(s: Session, path: String, start: Int) {
        read(s, "正在读取目录", { s.folder.title() to s.folder.list(path) }) { (name, rows) ->
            val offset = start.coerceAtMost(((rows.size - 1).coerceAtLeast(0) / PAGE) * PAGE)
            val items = mutableListOf<Pair<String, () -> Unit>>()
            if (s.target.bindingKey != "lite" && path.isEmpty()) {
                items.add("在 Linux 终端只读共享" to { confirm(s, name) })
            }
            if (path.isNotEmpty()) items.add("上一级" to { browse(s, path.substringBeforeLast('/', ""), 0) })
            if (path.isEmpty()) s.target.phoneInput?.let { input ->
                items.add("在轻量终端按需读取" to { confirmLite(s, name, input) })
            }
            if (offset > 0) items.add("上一页" to { browse(s, path, offset - PAGE) })
            for (row in rows.drop(offset).take(PAGE)) {
                val child = if (path.isEmpty()) row.name else "$path/${row.name}"
                items.add((if (row.directory) row.name + "/" else row.name) to {
                    if (row.directory) browse(s, child, 0) else choose(s, path, offset, child, row)
                })
            }
            if (offset + PAGE < rows.size) items.add("下一页" to { browse(s, path, offset + PAGE) })
            host.show(OeDialogSpec("按需浏览 · 只读", (if (path.isEmpty()) name else "$name/$path") +
                "\n${rows.size} 项 · 仅选中的文件会被读取",
                items = items.map { it.first }, onItemSelected = { items[it].second() },
                positive = OeDialogAction("刷新") { browse(s, path, offset) },
                negative = OeDialogAction("关闭") { stop() }, modal = true))
        }
    }

    private fun confirmLite(s: Session, name: String, input: PhoneInput) {
        if (session !== s || !s.target.current()) return
        host.show(OeDialogSpec("允许当前轻量终端只读访问？",
            "终端可按需读取「$name」及子目录中的非隐藏文件。不会挂载或复制整个目录。工具只在工作区新建结果，手机原件保持不变。" +
                "离开终端、重连或 30 分钟后断开。",
            positive = OeDialogAction("开始只读共享") {
                if (session !== s || !s.target.current()) return@OeDialogAction
                val end = android.os.SystemClock.elapsedRealtime() + 30 * 60_000L
                val lease = input.connect({
                    s.open && s.target.current() && android.os.SystemClock.elapsedRealtime() < end && s.mayRead()
                }, s.folder::toolStream)
                lite = lease
                s.command = "phone"
                worker = scope.launch {
                    while (session === s && isActive) {
                        val valid = kotlinx.coroutines.withContext(Dispatchers.IO) { lease.valid() }
                        if (session !== s) return@launch
                        if (!valid) return@launch fail("轻量共享已断开。需要时请重新选择目录。")
                        delay(1000)
                    }
                }
                connected(s)
            },
            negative = OeDialogAction("返回") { browse(s, "", 0) }, modal = true))
    }

    private fun choose(s: Session, path: String, offset: Int, child: String, row: PhoneFolder.Entry) {
        val leaf = try { ProjectRules.checkName(row.name); row.name } catch (_: IOException) { "document.bin" }
        val folder = "file-" + UUID.randomUUID().toString().take(6)
        val dest = "${s.target.basePath}/$folder/$leaf"
        val size = row.bytes?.let { "$it 字节" } ?: "大小由文件提供方决定"
        host.show(OeDialogSpec(row.name, "$size\n仅提取此文件，最多 4 MiB。\n$dest",
            positive = OeDialogAction("提取到工作区") {
                read(s, "正在提取文件", {
                    val bytes = s.folder.open(child, row).use { PhoneDocuments.boundedBytes(it, ProjectRules.EACH, row.bytes) }
                    s.check()
                    s.target.publish(folder, mapOf(leaf to bytes))
                }) {
                    host.show(OeDialogSpec("已提取文件", dest,
                        positive = OeDialogAction("继续浏览") { browse(s, path, offset) },
                        negative = OeDialogAction("完成") { stop() }, modal = true))
                }
            }, negative = OeDialogAction("返回") { browse(s, path, offset) }, modal = true))
    }

    private fun confirm(s: Session, name: String) {
        host.show(OeDialogSpec("允许当前实例只读访问？",
            "实例中使用同一账号的程序可按需读取「$name」及子目录中的非隐藏文件。无需导入或打开网络端口。" +
                "需要 Python 3。离开终端、切换会话或 30 分钟后断开。",
            positive = OeDialogAction("开始共享") { start(s) },
            negative = OeDialogAction("返回") { browse(s, "", 0) }, modal = true))
    }

    private fun start(s: Session) {
        if (session !== s || !s.target.current()) return stop()
        host.show(OeDialogSpec("正在连接 Linux", cancelable = false, modal = true,
            negative = OeDialogAction("取消") { stop() }))
        val watch = scope.launch {
            repeat(3600) { tick ->
                delay(500)
                if (!isActive || session !== s) return@launch
                if (!s.target.current() || (tick >= 59 && s.command == null)) {
                    return@launch fail("会话已切换或握手超时。完整 Linux 需要 Python 3。")
                }
            }
            if (session === s) fail("本次只读共享已到期。")
        }
        worker = scope.launch {
            try {
                runInterruptible(Dispatchers.IO) {
                    s.check()
                    val child = s.target.openGuestPort() ?: throw IOException()
                    try {
                        val bridge = GuestFolderBridge(child.terminalOutput(), child.terminalInput(), s::check)
                        val file = bridge.start()
                        s.command = "python3 -I $file"
                        activity.runOnUiThread { if (session === s) connected(s) }
                        bridge.serve(s.folder::stream)
                    } finally { child.close() }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (session === s) fail(if (s.command == null)
                    "请确认已安装 Python 3 且独立终端可用。也可以按需浏览并提取单个文件。"
                    else "本次共享已断开。若正在读取文件，请重新打开并核对内容。")
            } finally { watch.cancel() }
        }
    }

    private fun connected(s: Session) {
        if (s.target.phoneInput != null) {
            host.show(OeDialogSpec("轻量终端 · 按需只读",
                "列目录或查看文本（最多 64 KiB）\nphone ls\nphone cat README.md\n\n" +
                    "直接处理手机文件（输入和输出各限 4 MiB）\nphone --stream md2html < README.md > page.html\n\n" +
                    "每次从手机读取。仅在轻量工作区新建结果。同名时请换名重试。输入 phone 查看帮助。",
                positive = OeDialogAction("返回终端"),
                negative = OeDialogAction("断开") { if (session === s) stop() }, modal = true))
            return
        }
        val cmd = s.command ?: return
        host.show(OeDialogSpec("终端只读共享中", "列出目录\n$cmd ls\n\n读取文件示例\n$cmd cat README.md\n\n" +
            "重新运行命令可读取最新内容。返回此菜单可断开，离开终端后自动断开。",
            positive = OeDialogAction("复制列目录命令") {
                if (session === s && s.target.current()) {
                    activity.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("目录", "$cmd ls"))
                    Toast.makeText(activity, "已复制", Toast.LENGTH_SHORT).show()
                }
            }, neutral = OeDialogAction("返回终端"),
            negative = OeDialogAction("断开") { if (session === s) stop() }, modal = true))
    }

    private companion object { const val PAGE = 7 }
}
