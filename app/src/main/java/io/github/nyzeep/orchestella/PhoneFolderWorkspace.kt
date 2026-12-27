package io.github.nyzeep.orchestella

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.os.SystemClock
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
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/** Temporary system picker grant. The guest starts read-only unless explicitly authorized
 * to create files. This never takes over a sync association. */
internal class PhoneFolderWorkspace(private val activity: ComponentActivity) : DefaultLifecycleObserver {
    private val host get() = OeDialogHost.attach(activity)
    private val scope get() = activity.lifecycleScope
    private var pending: ProjectTarget? = null
    private var lite: PhoneInput.Lease? = null
    private var session: Session? = null
    private var worker: Job? = null
    // Never persist this URI. Reopening requires an active tab and starts in read-only mode.
    private class Recent(val target: ProjectTarget, val uri: Uri, val expires: Long)
    private var recent: Recent? = null
    private val ProjectTarget.uml get() = (this as? TerminalProjectTarget)?.bound?.umlSerial == true

    private inner class Session(val target: ProjectTarget, val uri: Uri, val canCreate: Boolean) {
        @Volatile var open = true
        val mayRead = {
            activity.checkUriPermission(uri, android.os.Process.myPid(), android.os.Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        @Volatile var command: String? = null
        @Volatile var mount: String? = null
        @Volatile var writing = false
        @Volatile var bridge: GuestFolderBridge? = null
        val port = AtomicReference<ExecutionSession?>()
        val folder = PhoneFolder(activity.contentResolver, uri, ::checkWrite, ::check)
        fun check() {
            if (!open || Thread.currentThread().isInterrupted || !target.current()) throw IOException()
        }
        private fun granted(flag: Int) = activity.checkUriPermission(uri, Process.myPid(), Process.myUid(), flag) ==
            PackageManager.PERMISSION_GRANTED
        fun authorized() = try {
            granted(Intent.FLAG_GRANT_READ_URI_PERMISSION) &&
                (!writing || canCreate && granted(Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
        } catch (_: RuntimeException) {
            false
        }
        fun checkWrite() {
            if (!writing || !authorized()) throw SecurityException()
            check()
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
                    val next = Session(target, uri, flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
                    session = next
                    browse(next, "", 0)
                }
            }
        }
    }

    init { activity.lifecycle.addObserver(this) }

    fun label() = when {
        session?.command == null -> "按需打开手机目录"
        session?.writing == true -> "管理共享 · 可新建"
        else -> "管理只读共享"
    }

    fun show(target: ProjectTarget) {
        if (!target.current()) return
        val current = session
        if (current != null && current.target.current() && current.command != null &&
            current.target.bindingKey == target.bindingKey) return connected(current)
        stop()
        if (pending != null) return
        val last = recent?.takeIf {
            target.uml && it.target.bindingKey == target.bindingKey && it.target.current() &&
                SystemClock.elapsedRealtime() < it.expires
        }
        recent = null
        host.show(OeDialogSpec("按需打开手机目录",
            "选择手机或已挂载 U 盘中的一个文件夹，默认只读。完整 Linux 可另行申请新建文件。" +
                "隐藏项和不安全名称不显示。请选择不含秘密的可信目录。不会更改同步关联。",
            positive = OeDialogAction("选择文件夹") { pick(target) },
            neutral = last?.let { previous ->
                OeDialogAction("重新打开上次目录") {
                    if (!target.current() || !previous.target.current() || SystemClock.elapsedRealtime() >= previous.expires) {
                        return@OeDialogAction fail("会话已变化，请重新选择文件夹。")
                    }
                    val next = Session(target, previous.uri, canCreate = false)
                    if (!next.authorized()) return@OeDialogAction fail("目录授权已失效，请重新选择文件夹。")
                    session = next
                    browse(next, "", 0)
                }
            },
            negative = OeDialogAction("取消"), modal = true))
    }

    private fun pick(target: ProjectTarget, writable: Uri? = null) {
        if (!target.current() || pending != null) return
        stop()
        pending = target
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            if (writable != null) intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                .putExtra(DocumentsContract.EXTRA_INITIAL_URI, writable)
            picker.launch(intent)
        } catch (_: RuntimeException) {
            pending = null
            fail("无法打开系统目录选择器。")
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        val previous = session
        stop()
        recent = previous?.takeIf { it.command != null && it.target.uml }?.let {
            Recent(it.target, it.uri, SystemClock.elapsedRealtime() + 5 * 60_000L)
        }
    }

    private fun stop() {
        val previous = session
        previous?.open = false
        session = null
        lite?.close()
        lite = null
        worker?.cancel()
        worker = null
        // Close the dedicated channel even if a provider is stuck in a binder call.
        previous?.port?.getAndSet(null)?.close()
    }

    private fun fail(message: String) {
        stop()
        if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            host.show(OeDialogSpec("目录共享", message, positive = OeDialogAction("知道了"), modal = true))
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
                items.add("在 Linux 终端只读共享" to { confirm(s, name, false) })
                if (s.canCreate) {
                    items.add("共享并允许新建文件…" to { confirm(s, name, true) })
                } else {
                    items.add("重新选择可写目录…" to { if (session === s) pick(s.target, s.uri) })
                }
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
            "仅当前终端可按需读取「$name」及子目录中的非隐藏文件。手机原件保持不变。" +
                "保存到 /home 的结果对其他轻量终端可见。终端进入后台、重连或 30 分钟后断开。",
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

    private fun confirm(s: Session, name: String, writing: Boolean) {
        val access = if (writing) "并在已有目录中新建文件。每个文件最多 4 MiB，每次共享最多尝试 32 次、共 16 MiB。" +
            "禁止覆盖、删除。更新已有文件请用项目比较与备份同步。写入中断可能留下不完整的新文件。" else "。"
        host.show(OeDialogSpec(if (writing) "允许当前实例读取和新建？" else "允许当前实例只读访问？",
            "实例中同一账号的程序可读取「$name」及子目录中的非隐藏文件" + access +
                "需要 Python 3。支持 FUSE 时会挂载临时目录。离开终端、切换会话或 30 分钟后断开。",
            positive = OeDialogAction(if (writing) "允许新建" else "开始只读共享") { start(s, writing) },
            negative = OeDialogAction("返回") { browse(s, "", 0) }, modal = true))
    }

    private fun start(s: Session, writing: Boolean) {
        if (session !== s) return
        if (!s.target.current() || (writing && !s.canCreate)) return stop()
        s.writing = writing
        host.show(OeDialogSpec("正在连接 Linux", cancelable = false, modal = true,
            negative = OeDialogAction("取消") { stop() }))
        val watch = scope.launch {
            val start = SystemClock.elapsedRealtime()
            while (isActive && session === s) {
                delay(500)
                if (!isActive || session !== s) return@launch
                val elapsed = SystemClock.elapsedRealtime() - start
                val reason = when {
                    !s.target.current() -> "终端会话已切换。"
                    elapsed >= 30 * 60_000L -> "本次共享已到期。"
                    elapsed >= 30_000L && s.command == null -> "连接超时。完整 Linux 需要 Python 3。"
                    s.bridge?.stalled() == true -> "文件传输长时间无响应，请检查目标文件。"
                    !withContext(Dispatchers.IO) { s.authorized() } -> "目录授权已失效，请重新选择。"
                    else -> null
                }
                if (session === s && reason != null) return@launch fail(reason)
            }
        }
        worker = scope.launch {
            try {
                runInterruptible(Dispatchers.IO) {
                    s.check()
                    if (!s.authorized()) throw SecurityException()
                    val child = s.target.openGuestPort() ?: throw IOException()
                    s.port.set(child)
                    try {
                        s.check()
                        val bridge = GuestFolderBridge(child.terminalOutput(), child.terminalInput(), s::check)
                        s.bridge = bridge
                        val adapter = try {
                            activity.assets.open("phone_mount.py").bufferedReader().use { it.readText() }
                        } catch (_: IOException) {
                            "" // Keep the command client available without the optional adapter.
                        }
                        val file = bridge.start(adapter, writing, checkout = s.target.uml)
                        s.check()
                        s.mount = bridge.mountPoint
                        s.command = "python3 -I $file"
                        activity.runOnUiThread { if (session === s) connected(s) }
                        bridge.serve(if (writing) s.folder::create else null, s.folder::mountedRead, s.folder::stream)
                    } finally { s.port.getAndSet(null)?.close() }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SecurityException) {
                if (session === s) fail("目录授权已失效，请重新选择并核对正在写入的文件。")
            } catch (_: Exception) {
                if (session === s) fail(if (s.command == null)
                    "请确认已安装 Python 3 且独立终端可用。也可以按需浏览并提取单个文件。"
                    else "本次共享已断开。请检查读写中的文件，新文件可能不完整。")
            } finally { watch.cancel() }
        }
    }

    private fun connected(s: Session) {
        if (s.target.phoneInput != null) {
            host.show(OeDialogSpec("轻量终端 · 按需只读",
                "列目录或查看文本（最多 64 KiB）\nphone ls\nphone cat README.md\n\n" +
                    "直接处理手机文件（输入和输出各限 4 MiB）\nphone --stream md2html < README.md > page.html\n\n" +
                    "工作区只新建文件，同名时请换名重试。转换后点「保存到手机」可另存新文件。输入 phone 查看帮助。",
                positive = OeDialogAction("返回终端"),
                negative = OeDialogAction("断开") { if (session === s) stop() }, modal = true))
            return
        }
        val cmd = s.command ?: return
        val point = s.mount
        val setup = "alias phone='$cmd'" + if (point != null) " && export PHONE_DIR=$point" else ""
        val read = if (point != null) "ls \"\$PHONE_DIR\"\ncat \"\$PHONE_DIR/README.md\""
            else "未挂载，使用 phone 命令\nphone ls\nphone cat README.md"
        val write = if (!s.writing) "" else "\n\n新建文件（同名会失败）\n" +
            (if (point != null) "cp local.txt \"\$PHONE_DIR/new.txt\"" else "phone put new.txt < local.txt") +
            "\n另存新版本并显示新文件名\nphone version new.txt < local.txt"
        val terminal = (activity as? TerminalActivity)?.takeIf { s.target.uml }
        val editable = if (terminal == null) "" else
            "\n\n在 Linux 当前目录创建可编辑副本\nphone checkout\n" +
            "最多 128 MiB、1024 项，不含隐藏项。副本可离线修改，不自动写回手机。"
        host.show(OeDialogSpec(if (s.writing) "终端共享中 · 可新建" else "终端只读共享中",
            "先在当前终端运行\n$setup\n\n$read$write$editable\n\n" +
            "运行 phone 查看命令。离开终端后自动断开。" +
                if (terminal != null) "5 分钟内可在原终端尝试重新打开，需再次确认共享。" else "",
            items = if (terminal == null) emptyList() else listOf("填入设置命令…"),
            onItemSelected = {
                terminal?.offerPhoneSetup(setup) {
                    session === s && s.open && s.target.current() &&
                        activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                }
            },
            positive = OeDialogAction("复制设置命令") {
                if (session === s && s.target.current()) {
                    activity.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("目录", setup))
                    Toast.makeText(activity, "已复制", Toast.LENGTH_SHORT).show()
                }
            }, neutral = OeDialogAction("返回终端"),
            negative = OeDialogAction("断开") { if (session === s) stop() }, modal = true))
    }

    private companion object { const val PAGE = 4 }
}
