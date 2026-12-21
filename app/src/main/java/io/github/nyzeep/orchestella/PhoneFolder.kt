package io.github.nyzeep.orchestella

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.IOException
import java.io.InputStream
import java.util.Locale

/** A live, read-only SAF view. Only resolve the requested chain, never build paths from document IDs. */
internal class PhoneFolder(
    private val resolver: ContentResolver,
    private val tree: Uri,
    private val validate: () -> Unit,
) {
    data class Entry(val name: String, val directory: Boolean, val bytes: Long?, val uri: Uri)
    private val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    fun title(): String {
        validate()
        val cursor = resolver.query(root, COLUMNS, null, null, null) ?: throw IOException()
        return cursor.use {
            if (!it.moveToFirst() || it.getString(it.getColumnIndexOrThrow(COLUMNS[0])) != DocumentsContract.getDocumentId(root) ||
                it.getString(it.getColumnIndexOrThrow(COLUMNS[2])) != Document.MIME_TYPE_DIR) throw IOException()
            val name = it.getString(it.getColumnIndexOrThrow(COLUMNS[1])) ?: throw IOException()
            if (!safeName(name) || it.moveToNext()) throw ProjectProblem("请选择普通项目目录，不能共享隐藏目录或存储根目录。")
            name
        }
    }

    private fun children(uri: Uri): List<Entry> {
        validate()
        val query = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(uri))
        val cursor = resolver.query(query, COLUMNS, null, null, null) ?: throw IOException()
        return cursor.use {
            val cols = COLUMNS.map(it::getColumnIndexOrThrow)
            val ids = hashSetOf<String>()
            val names = hashSetOf<String>()
            val result = mutableListOf<Entry>()
            var count = 0
            while (it.moveToNext()) {
                validate()
                if (++count > 4096) throw ProjectProblem("此层条目超过 4096 个，请直接选择子目录。")
                val name = it.getString(cols[1]) ?: throw IOException()
                if (!safeName(name)) continue
                val id = it.getString(cols[0]) ?: throw IOException()
                if (id.isEmpty() || id.length > 4096 || !ids.add(id) || !names.add(name.lowercase(Locale.ROOT))) {
                    throw ProjectProblem("文件提供方返回了重复或不明确的条目。")
                }
                val child = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                if (child == uri || child == root) throw IOException()
                result += Entry(name, it.getString(cols[2]) == Document.MIME_TYPE_DIR,
                    if (it.isNull(cols[3])) null else it.getLong(cols[3]).takeIf { n -> n >= 0 }, child)
            }
            if (it.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                it.extras.containsKey(DocumentsContract.EXTRA_ERROR)) throw ProjectProblem("目录仍在加载，请稍后刷新。")
            result.sortedWith(compareByDescending<Entry> { entry -> entry.directory }.thenBy { entry -> entry.name })
        }
    }

    private fun resolve(path: String): Entry {
        val parts = components(path)
        var current = Entry(title(), true, null, root)
        val visited = hashSetOf(root)
        for (part in parts) {
            if (!current.directory) throw IOException()
            current = children(current.uri).singleOrNull { it.name == part } ?: throw IOException()
            if (!visited.add(current.uri)) throw IOException()
        }
        return current
    }

    fun list(path: String): List<Entry> {
        val dir = resolve(path)
        if (!dir.directory) throw IOException()
        return children(dir.uri)
    }

    fun open(path: String, expected: Entry? = null): InputStream {
        val file = resolve(path)
        if (file.directory || (expected != null && file != expected)) throw ProjectProblem("文件已变化，请刷新后重新选择。")
        validate()
        return resolver.openInputStream(file.uri) ?: throw IOException()
    }

    fun stream(listing: Boolean, path: String): InputStream {
        if (!listing) return open(path)
        return list(path).joinToString("") { it.name + (if (it.directory) "/" else "") + "\n" }.byteInputStream()
    }

    companion object {
        private val COLUMNS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)
        private fun safeName(name: String) = name.isNotBlank() && name.length <= 255 &&
            !name.startsWith('.') && name == name.trim() && name.none {
                it == '/' || it == '\\' || it.isISOControl() || it.category == CharCategory.FORMAT ||
                    it.category == CharCategory.LINE_SEPARATOR || it.category == CharCategory.PARAGRAPH_SEPARATOR
            }

        fun components(path: String): List<String> {
            if (path.isEmpty()) return emptyList()
            if (path.length > 1024) throw IOException()
            val parts = path.split('/')
            if (parts.size > 16 || !parts.all(::safeName)) throw IOException()
            return parts
        }
    }
}
