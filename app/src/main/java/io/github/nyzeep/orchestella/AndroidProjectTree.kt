package io.github.nyzeep.orchestella

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.IOException
import java.util.Locale

/** Never convert a tree URI into a filesystem path. All child identifiers remain
 * scoped to the selected grant. Provider metadata and directory order are untrusted. */
internal class AndroidProjectTree(
    private val resolver: ContentResolver,
    private val tree: Uri,
    private val valid: () -> Unit,
) {
    private val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    private val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)

    private data class Node(val uri: Uri, val name: String, val directory: Boolean, val length: Long?)
    private data class Scan(val files: ProjectFiles, val nodes: Map<String, Uri>)

    private fun rows(parent: Uri, children: Boolean): List<Node> {
        valid()
        val id = DocumentsContract.getDocumentId(parent)
        val query = if (children) DocumentsContract.buildChildDocumentsUriUsingTree(tree, id) else parent
        val cursor = resolver.query(query, columns, null, null, null)
            ?: throw ProjectProblem("无法读取目录，请检查存储设备和授权。")
        return cursor.use {
            val index = columns.map(it::getColumnIndexOrThrow)
            val result = mutableListOf<Node>()
            while (it.moveToNext()) {
                valid()
                if (result.size >= if (children) ProjectRules.COUNT else 1) {
                    throw ProjectProblem("项目目录超过 192 项。请选用子目录。")
                }
                val child = it.getString(index[0]) ?: throw IOException()
                if (child.isEmpty() || child.length > 4096 || (!children && id != child)) throw IOException()
                result += Node(
                    DocumentsContract.buildDocumentUriUsingTree(tree, child),
                    it.getString(index[1]) ?: throw IOException(),
                    it.getString(index[2]) == Document.MIME_TYPE_DIR,
                    if (it.isNull(index[3])) null else it.getLong(index[3]).takeIf { length -> length >= 0 },
                )
            }
            if (it.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                it.extras.containsKey(DocumentsContract.EXTRA_ERROR)) {
                throw ProjectProblem("文件提供方尚未完整列出目录，请稍后重试。")
            }
            result
        }
    }

    fun folderName(): String = rows(root, false).single().also {
        if (!it.directory) throw IOException()
        if (it.name.startsWith('.') || it.name.isBlank()) {
            throw ProjectProblem("不能关联隐藏目录，请选用普通项目文件夹。")
        }
    }.name

    private fun read(node: Node, max: Int): ByteArray {
        valid()
        if (node.length != null && node.length > max) throw PhoneDocuments.TooLarge()
        return (resolver.openInputStream(node.uri) ?: throw IOException()).use { input ->
            if (node.length == null) return@use PhoneDocuments.boundedBytes(input, max)
            val bytes = ByteArray(node.length.toInt())
            var offset = 0
            while (offset < bytes.size) {
                valid()
                val n = input.read(bytes, offset, minOf(CHUNK, bytes.size - offset))
                if (n <= 0) throw PhoneDocuments.Incomplete()
                offset += n
            }
            if (input.read() != -1) throw PhoneDocuments.Incomplete()
            bytes
        }
    }

    fun snapshot(): ProjectFiles = scan(root).files

    private fun scan(directory: Uri): Scan {
        folderName()
        val files = linkedMapOf<String, ByteArray?>()
        val nodes = mutableMapOf("" to directory)
        val seen = mutableSetOf(directory)
        var remaining = ProjectRules.TOTAL
        fun visit(parent: Uri, prefix: String, level: Int) {
            for (entry in rows(parent, true)) {
                val lower = entry.name.lowercase(Locale.ROOT)
                if (lower in setOf(".git", ".ssh", ".env") ||
                    lower.startsWith(".env.")) continue
                if (level > ProjectRules.DEPTH || files.size >= ProjectRules.COUNT) {
                    throw ProjectProblem("请选择最多 6 层、192 项的项目目录。")
                }
                ProjectRules.checkName(entry.name)
                val key = prefix + entry.name
                if (key in nodes || !seen.add(entry.uri)) throw ProjectProblem("检测到重名项或循环引用。")
                nodes[key] = entry.uri
                if (entry.directory) {
                    files[key] = null
                    visit(entry.uri, "$key/", level + 1)
                } else {
                    val bytes = read(entry, minOf(remaining.coerceAtLeast(1), ProjectRules.EACH))
                    if (bytes.size > remaining) throw PhoneDocuments.TooLarge()
                    remaining -= bytes.size
                    files[key] = bytes
                }
            }
        }
        visit(directory, "", 1)
        ProjectRules.check(files)
        return Scan(files, nodes)
    }

    private fun create(parent: Uri, leaf: String, directory: Boolean, known: Collection<Uri>): Uri {
        val siblings = rows(parent, true)
        if (siblings.any { it.name.equals(leaf, ignoreCase = true) }) throw PhoneDocuments.Occupied()
        valid()
        val raw = DocumentsContract.createDocument(
            resolver, parent, if (directory) Document.MIME_TYPE_DIR else "application/octet-stream", leaf,
        ) ?: throw IOException()
        if (raw.scheme != tree.scheme || raw.authority != tree.authority) throw IOException()
        val child = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getDocumentId(raw))
        if (child in known || siblings.any { it.uri == child }) throw ProjectProblem("文件提供方返回了已有路径，已停止写入。")
        val info = rows(child, false).single()
        val match = rows(parent, true).singleOrNull { it.name.equals(leaf, ignoreCase = true) }
        if (match?.uri != child || info.name != leaf || info.directory != directory ||
            (if (directory) rows(child, true).isNotEmpty() else read(info, 1).isNotEmpty())) {
            throw ProjectProblem("目标名称已占用或被系统更改，请检查目标文件夹。")
        }
        return child
    }

    private fun populate(directory: Uri, old: Scan, entries: ProjectFiles, beforeFile: () -> Unit = {}) {
        val changes = ProjectRules.changes(old.files, entries)
        val paths = old.nodes.toMutableMap()
        for (path in changes) {
            valid()
            beforeFile()
            val bytes = entries[path]
            val parent = paths.getValue(path.substringBeforeLast('/', ""))
            val leaf = path.substringAfterLast('/')
            val uri = paths[path]?.also {
                val node = rows(parent, true).singleOrNull { child -> child.name.equals(leaf, ignoreCase = true) }
                if (node?.uri != it || node.name != leaf || node.directory ||
                    !read(node, ProjectRules.EACH).contentEquals(old.files[path])) {
                    throw ProjectProblem("手机文件在保存时已变化。请检查已写入的项目和备份。")
                }
            } ?: create(parent, leaf, bytes == null, paths.values).also { paths[path] = it }
            if (bytes != null) {
                valid()
                (resolver.openOutputStream(uri, "wt") ?: throw IOException()).use { sink ->
                    var offset = 0
                    while (offset < bytes.size) {
                        valid()
                        val n = minOf(CHUNK, bytes.size - offset)
                        sink.write(bytes, offset, n)
                        offset += n
                    }
                }
                if (!read(rows(uri, false).single(), ProjectRules.EACH).contentEquals(bytes)) throw IOException()
            }
        }
        if (ProjectRules.digest(scan(directory).files) != ProjectRules.digest(entries)) {
            throw ProjectProblem("目录复核失败。请检查目标位置，保留原件后再试。")
        }
    }

    fun export(name: String, files: ProjectFiles) {
        ProjectRules.checkRoot(name)
        folderName()
        ProjectRules.check(files)
        if (rows(root, true).any { it.name.equals(name, ignoreCase = true) }) throw PhoneDocuments.Occupied()
        val directory = create(root, name, true, listOf(root))
        populate(directory, Scan(emptyMap(), mapOf("" to directory)), files)
    }

    fun update(expected: String, entries: ProjectFiles, beforeFile: () -> Unit = {}, beforeWrite: () -> Unit = {}) {
        val before = scan(root)
        if (ProjectRules.digest(before.files) != expected) throw ProjectProblem("手机目录已变化，请重新比较。")
        beforeWrite()
        populate(root, before, entries, beforeFile)
    }

    private companion object {
        const val CHUNK = 64 * 1024
    }
}
