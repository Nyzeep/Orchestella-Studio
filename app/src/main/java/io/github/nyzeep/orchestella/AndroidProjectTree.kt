package io.github.nyzeep.orchestella

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale

/** Never convert a tree URI into a filesystem path. All child identifiers remain
 * scoped to the selected grant. Provider metadata and directory order are untrusted. */
internal class AndroidProjectTree(
    private val resolver: ContentResolver,
    private val tree: Uri,
    private val valid: () -> Unit,
) {
    private val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    private var selectedName: String? = null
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
        if (!PhoneFolder.safeName(it.name)) {
            throw ProjectProblem("不能关联隐藏目录，请选用普通项目文件夹。")
        }
        if (selectedName != null && selectedName != it.name) throw ProjectProblem("手机目录已改名，请重新选择。")
        selectedName = it.name
    }.name

    private fun verified(uri: Uri, name: String, directory: Boolean): Node =
        rows(uri, false).single().also {
            if (it.name != name || it.directory != directory) throw ProjectProblem("文件提供方返回的名称或类型已变化。")
        }

    private fun sibling(nodes: List<Node>, name: String): Node? {
        val expected = ProjectRules.alias(name)
        val matches = nodes.filter { ProjectRules.alias(it.name) == expected }
        if (matches.size > 1) throw ProjectProblem("手机目录存在重名项。")
        return matches.singleOrNull()
    }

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
        var remaining = ProjectRules.TOTAL
        val nodes = walk(directory) { key, entry ->
            files[key] = if (entry.directory) null else {
                val bytes = read(entry, minOf(remaining.coerceAtLeast(1), ProjectRules.EACH))
                if (bytes.size > remaining) throw PhoneDocuments.TooLarge()
                remaining -= bytes.size
                bytes
            }
        }
        ProjectRules.check(files)
        return Scan(files, nodes)
    }

    /** Only for interrupted writes. The union of two valid versions fits in twice
     * the import budget. Keep only SHA-256 bytes, with an empty list for directories. */
    fun progressIndex(): Map<String, List<Byte>> {
        folderName()
        val result = mutableMapOf<String, List<Byte>>()
        var remaining = 2 * ProjectRules.TOTAL
        val buffer = ByteArray(CHUNK)
        val digest = MessageDigest.getInstance("SHA-256")
        walk(root) { key, entry ->
            if (entry.directory) {
                result[key] = emptyList()
                return@walk
            }
            val limit = minOf(remaining, ProjectRules.EACH)
            if (entry.length != null && entry.length > limit) throw PhoneDocuments.TooLarge()
            valid()
            (resolver.openInputStream(entry.uri) ?: throw IOException()).use { input ->
                var size = 0
                while (true) {
                    valid()
                    val n = input.read(buffer, 0, minOf(CHUNK, limit - size + 1))
                    if (n == -1) break
                    if (n == 0) throw PhoneDocuments.Incomplete()
                    size += n
                    if (size > limit) throw PhoneDocuments.TooLarge()
                    digest.update(buffer, 0, n)
                }
                if (entry.length != null && entry.length != size.toLong()) throw PhoneDocuments.Incomplete()
                remaining -= size
                result[key] = digest.digest().toList()
            }
        }
        return result
    }

    private fun walk(directory: Uri, accept: (String, Node) -> Unit): Map<String, Uri> {
        val nodes = mutableMapOf("" to directory)
        val seen = mutableSetOf(directory)
        val names = mutableSetOf<String>()
        fun visit(parent: Uri, prefix: String, level: Int) {
            for (entry in rows(parent, true)) {
                val lower = entry.name.lowercase(Locale.ROOT)
                if (lower in setOf(".git", ".ssh", ".env") ||
                    lower.startsWith(".env.")) continue
                if (level > ProjectRules.DEPTH || nodes.size > ProjectRules.COUNT) {
                    throw ProjectProblem("请选择最多 6 层、192 项的项目目录。")
                }
                ProjectRules.checkName(entry.name)
                val key = prefix + entry.name
                if (!names.add(ProjectRules.alias(key)) || !seen.add(entry.uri)) throw ProjectProblem("检测到重名项或循环引用。")
                verified(entry.uri, entry.name, entry.directory)
                nodes[key] = entry.uri
                accept(key, entry)
                if (entry.directory) visit(entry.uri, "$key/", level + 1)
            }
        }
        visit(directory, "", 1)
        return nodes
    }

    private fun create(parent: Uri, leaf: String, directory: Boolean, known: Collection<Uri>): Uri {
        val siblings = rows(parent, true)
        if (sibling(siblings, leaf) != null) throw PhoneDocuments.Occupied()
        valid()
        val raw = DocumentsContract.createDocument(
            resolver, parent, if (directory) Document.MIME_TYPE_DIR else "application/octet-stream", leaf,
        ) ?: throw IOException()
        if (raw.scheme != tree.scheme || raw.authority != tree.authority) throw IOException()
        val child = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getDocumentId(raw))
        if (child in known || siblings.any { it.uri == child }) throw ProjectProblem("文件提供方返回了已有路径，已停止写入。")
        val info = verified(child, leaf, directory)
        val match = sibling(rows(parent, true), leaf)
        if (match?.uri != child || match.name != leaf || match.directory != directory ||
            (if (directory) rows(child, true).isNotEmpty() else read(info, 1).isNotEmpty())) {
            throw ProjectProblem("目标名称已占用或被系统更改，请检查目标文件夹。")
        }
        return child
    }

    // Opaque document IDs can survive moves. Prove membership from the grant
    // through every ancestor, including the new top-level directory on export.
    private fun requireChild(parent: Uri, name: String, expected: Uri, directory: Boolean): Uri {
        val row = sibling(rows(parent, true), name)
        if (row?.uri != expected || row.name != name || row.directory != directory) {
            throw ProjectProblem("手机项目中的目录或文件已移动或改名，请重新比较。")
        }
        verified(expected, name, directory)
        return expected
    }

    private fun populate(directory: Uri, old: Scan, entries: ProjectFiles, beforeFile: () -> Unit = {},
                         exportedRoot: String? = null) {
        val changes = ProjectRules.changes(old.files, entries)
        val paths = old.nodes.toMutableMap()
        fun currentParent(path: String): Uri {
            folderName()
            var parent = if (exportedRoot == null) root else requireChild(root, exportedRoot, directory, true)
            var prefix = ""
            for (part in path.split('/').dropLast(1)) {
                prefix += part
                parent = requireChild(parent, part, paths.getValue(prefix), true)
                prefix += "/"
            }
            return parent
        }
        // Stable sort keeps parents before children. Only existing files can shrink.
        for (path in changes.sortedBy { (entries[it]?.size ?: 0) >= (old.files[it]?.size ?: 0) }) {
            valid()
            beforeFile()
            val bytes = entries[path]
            val parent = currentParent(path)
            val leaf = path.substringAfterLast('/')
            val uri = paths[path]?.also {
                val node = sibling(rows(parent, true), leaf)
                if (node?.uri != it || node.name != leaf || node.directory ||
                    !read(verified(it, leaf, false), ProjectRules.EACH).contentEquals(old.files[path])) {
                    throw ProjectProblem("手机文件在保存时已变化。请检查已写入的项目和备份。")
                }
            } ?: create(parent, leaf, bytes == null, paths.values).also { paths[path] = it }
            if (bytes != null) {
                requireChild(currentParent(path), leaf, uri, false)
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
                if (!read(verified(uri, leaf, false), ProjectRules.EACH).contentEquals(bytes)) throw IOException()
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
        val directory = create(root, name, true, listOf(root))
        populate(directory, Scan(emptyMap(), mapOf("" to directory)), files, exportedRoot = name)
        requireChild(root, name, directory, true)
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
