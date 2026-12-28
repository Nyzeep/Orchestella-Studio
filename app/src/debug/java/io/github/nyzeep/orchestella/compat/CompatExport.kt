// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.compat

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import io.github.nyzeep.orchestella.PhoneDocuments
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** One immutable input, held only while its owning console offers or saves it. */
internal class CompatExport private constructor(
    val name: String,
    val mime: String,
    val size: Long,
    private val input: InputStream,
    private val progress: ((writing: Boolean, bytes: Long) -> Unit)? = null,
) : Closeable {
    companion object {
        private val saving = ConcurrentHashMap.newKeySet<Pair<String, String>>()

        fun document(file: PhoneDocuments.Document): CompatExport {
            // Give CreateDocument the same type for HTML from /home and direct conversion.
            val mime = if (file.name.endsWith(".html", ignoreCase = true)) "text/html" else "application/octet-stream"
            return CompatExport(file.name, mime, file.data.size.toLong(), file.data.inputStream())
        }

        // Ownership of the open snapshot passes to the export until save or cancellation.
        fun html(path: String, stream: InputStream, length: Long,
                 progress: ((Boolean, Long) -> Unit)? = null): CompatExport {
            require(length >= 0)
            val leaf = path.substringAfterLast('/')
            val name = if (leaf.endsWith(".html", ignoreCase = true)) leaf else "result.html"
            return CompatExport(name, "text/html", length, stream, progress)
        }
    }

    override fun close() {
        try { input.close() } catch (_: IOException) { /* read-only snapshot */ }
    }

    fun save(context: Context, uri: Uri, flags: Int, active: () -> Boolean): FileStep.Message {
        val grants = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val authority = uri.authority
        if (flags and grants != grants || uri.scheme != ContentResolver.SCHEME_CONTENT || authority.isNullOrBlank() ||
            uri.pathSegments.size != 2 || uri.pathSegments.first() != "document" ||
            uri.query != null || uri.fragment != null
        ) return FileStep.Message("保存位置无效", "请用系统文件选择器新建可读写的文档。")
        val key = authority to uri.pathSegments.last()
        if (!saving.add(key)) return FileStep.Message("文件正在保存", "另一个终端正在保存此文件，请另选位置。")
        return try {
            writeAndVerify(context, uri, active)
        } finally {
            saving.remove(key)
        }
    }

    private fun writeAndVerify(context: Context, uri: Uri, active: () -> Boolean): FileStep.Message {
        val resolver = context.contentResolver
        fun checkAccess() {
            fun granted(flag: Int) =
                context.checkUriPermission(uri, Process.myPid(), Process.myUid(), flag) == PackageManager.PERMISSION_GRANTED
            if (Thread.currentThread().isInterrupted || !active() ||
                !granted(Intent.FLAG_GRANT_READ_URI_PERMISSION) || !granted(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            ) throw PhoneDocuments.AccessDenied()
        }
        var writing = false
        var closed = false
        try {
            checkAccess()
            val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            resolver.query(uri, columns, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) throw IOException()
                val length = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (length < 0 || cursor.isNull(length) || cursor.getLong(length) != 0L) throw PhoneDocuments.Occupied()
            } ?: throw IOException()
            checkAccess()
            // "wt" truncates on open. Require a seekable, actually empty file as well as empty metadata.
            val fd = resolver.openFileDescriptor(uri, "rw") ?: throw IOException()
            val expected = ParcelFileDescriptor.AutoCloseOutputStream(fd).use { output ->
                if (fd.statSize != 0L) throw PhoneDocuments.Occupied()
                checkAccess()
                writing = true
                digest(input, output, ::checkAccess)
            }
            closed = true
            checkAccess()
            val actual = resolver.openInputStream(uri)?.use { digest(it, null, ::checkAccess) } ?: throw IOException()
            checkAccess()
            if (!expected.contentEquals(actual)) throw PhoneDocuments.Incomplete()
            val label = resolver.query(uri, columns, null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index < 0 || !cursor.moveToFirst()) null else cursor.getString(index)
            }?.takeIf { safeLabel(it) }
            checkAccess()
            val renamed = if (label != null && label != name) "保存名称与建议名称不同。" else ""
            return FileStep.Message("已保存并核验", "${label ?: "所选文件"}\n$renamed$size 字节，重开后长度和 SHA-256 一致。")
        } catch (e: Exception) {
            if (e !is IOException && e !is RuntimeException) throw e
            val revoked = e is SecurityException || e is PhoneDocuments.AccessDenied
            val full = generateSequence<Throwable>(e) { it.cause }.take(8)
                .any { it is ErrnoException && it.errno == OsConstants.ENOSPC }
            return when {
                closed -> FileStep.Message("已写入，未能核验", when {
                    revoked -> "读取授权或会话已失效。请核对目标文件。工作区结果已保留。"
                    e is PhoneDocuments.Incomplete -> "回读内容与原结果不一致。请从工作区另存为新文件。"
                    else -> "无法重新读取或确认目标。请检查文件服务。工作区结果已保留。"
                })
                full -> FileStep.Message("保存空间不足", "目标可能不完整。工作区结果已保留，请另选有空间的位置新建文件。")
                writing -> FileStep.Message("保存未完成",
                    (if (revoked) "授权或会话已失效。" else "文件服务中断或写入失败。") +
                        "目标可能不完整。工作区结果已保留，请另存为新文件。")
                e is PhoneDocuments.Occupied -> FileStep.Message("未覆盖文件", "无法确认目标为空，请另选新文件。")
                revoked ->
                    FileStep.Message("保存授权已失效", "请回到原会话并选择可读写的新文件。")
                else -> FileStep.Message("无法确认保存位置", "请通过系统文件选择器在本机新建文件。")
            }
        }
    }

    private fun digest(source: InputStream, sink: ParcelFileDescriptor.AutoCloseOutputStream?, checkAccess: () -> Unit): ByteArray {
        val sha = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(CompatStreamRequest.CHUNK_BYTES)
        var remaining = size
        progress?.invoke(sink != null, 0L)
        while (remaining > 0) {
            checkAccess()
            val n = source.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (n <= 0) throw PhoneDocuments.Incomplete()
            checkAccess()
            if (sink != null && sink.channel.size() != size - remaining) throw PhoneDocuments.Occupied()
            sink?.write(buffer, 0, n)
            sha.update(buffer, 0, n)
            remaining -= n
            progress?.invoke(sink != null, size - remaining)
        }
        checkAccess()
        if (source.read() != -1) throw PhoneDocuments.Incomplete()
        return sha.digest()
    }

    private fun safeLabel(label: String) = label.isNotBlank() && label.length <= 255 &&
        label.toByteArray().size <= 255 && label.toByteArray().toString(Charsets.UTF_8) == label &&
        label.codePoints().noneMatch {
            Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() ||
                it == '/'.code || it == '\\'.code || it == 0x2028 || it == 0x2029
        }
}
