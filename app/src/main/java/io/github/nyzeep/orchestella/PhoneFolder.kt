package io.github.nyzeep.orchestella

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.webkit.MimeTypeMap
import java.io.DataInputStream
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.util.Locale

/** A live SAF view. Only resolve the requested chain, never build paths from document IDs. */
internal class PhoneFolder(
    private val resolver: ContentResolver,
    private val tree: Uri,
    private val authorizeCreate: (() -> Unit)? = null,
    private val validate: () -> Unit,
) {
    data class Entry(val name: String, val directory: Boolean, val bytes: Long?, val uri: Uri)
    private val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    private var selectedName: String? = null

    private fun metadata(uri: Uri): Entry {
        validate()
        val cursor = resolver.query(uri, COLUMNS, null, null, null) ?: throw IOException()
        return cursor.use {
            val cols = COLUMNS.map(it::getColumnIndexOrThrow)
            if (!it.moveToFirst() || it.getString(cols[0]) != DocumentsContract.getDocumentId(uri) ||
                it.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                it.extras.containsKey(DocumentsContract.EXTRA_ERROR)) throw IOException()
            val name = it.getString(cols[1]) ?: throw IOException()
            val entry = Entry(name, it.getString(cols[2]) == Document.MIME_TYPE_DIR,
                if (it.isNull(cols[3])) null else it.getLong(cols[3]).takeIf { n -> n >= 0 }, uri)
            if (it.moveToNext()) throw IOException()
            entry
        }
    }

    fun title(): String {
        val entry = metadata(root)
        val storageRoot = tree.authority == "com.android.externalstorage.documents" &&
            DocumentsContract.getTreeDocumentId(tree).trimEnd('/').endsWith(':')
        if (!entry.directory || !safeName(entry.name) || storageRoot) {
            throw ProjectProblem("请选择普通项目目录，不能共享隐藏目录或存储根目录。")
        }
        if (selectedName != null && selectedName != entry.name) throw ProjectProblem("目录名称已变化，请重新选择。")
        selectedName = entry.name
        return entry.name
    }

    private fun children(uri: Uri, knownIds: MutableSet<String> = hashSetOf()): List<Entry> {
        validate()
        val query = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(uri))
        val cursor = resolver.query(query, COLUMNS, null, null, null) ?: throw IOException()
        return cursor.use {
            val cols = COLUMNS.map(it::getColumnIndexOrThrow)
            val names = hashSetOf<String>()
            val result = mutableListOf<Entry>()
            var count = 0
            while (it.moveToNext()) {
                validate()
                if (++count > 4096) throw ProjectProblem("此层条目超过 4096 个，请直接选择子目录。")
                val name = it.getString(cols[1]) ?: throw IOException()
                val id = it.getString(cols[0]) ?: throw IOException()
                // Hidden entries also reserve their IDs. A second, visible alias must not expose them.
                if (id.isEmpty() || id.length > 4096 || !knownIds.add(id) || !names.add(ProjectRules.alias(name))) {
                    throw ProjectProblem("文件提供方返回了重复或不明确的条目。")
                }
                val child = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                if (child == uri || child == root) throw IOException()
                if (!safeName(name)) continue
                result += Entry(name, it.getString(cols[2]) == Document.MIME_TYPE_DIR,
                    if (it.isNull(cols[3])) null else it.getLong(cols[3]).takeIf { n -> n >= 0 }, child)
            }
            if (it.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                it.extras.containsKey(DocumentsContract.EXTRA_ERROR)) throw ProjectProblem("目录仍在加载，请稍后刷新。")
            result.sortedWith(compareByDescending<Entry> { entry -> entry.directory }.thenBy(ProjectRules.order) { it.name })
        }
    }

    private fun resolve(path: String, checkParents: Boolean = false): Entry {
        val parts = components(path)
        var current = Entry(title(), true, null, root)
        val visited = hashSetOf(root)
        for (part in parts) {
            if (checkParents && current.uri != root && metadata(current.uri) != current) throw IOException()
            if (!current.directory) throw IOException()
            current = children(current.uri).singleOrNull { it.name == part } ?: throw FileNotFoundException()
            // A directory alias can also conceal a hidden subtree.
            if (!visited.add(current.uri) || metadata(current.uri) != current) throw IOException()
        }
        return current
    }

    fun list(path: String): List<Entry> {
        val dir = resolve(path)
        if (!dir.directory) throw IOException()
        return children(dir.uri)
    }

    /** The tool only sees a stream. Do not publish its result if the provider changed
     * the document identity, type or declared length during the read. */
    fun toolStream(listing: Boolean, path: String): InputStream {
        val entry = resolve(path, checkParents = true)
        if (entry.directory != listing || entry.uri != root && metadata(entry.uri) != entry) throw IOException()
        if (listing) return listingStream(children(entry.uri))
        validate()
        val input = resolver.openInputStream(entry.uri) ?: throw IOException()
        return object : java.io.FilterInputStream(input) {
            private var received = 0L
            override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                val n = super.read(bytes, off, len)
                if (n > 0) received += n
                if (entry.bytes != null && (received > entry.bytes || n < 0 && received != entry.bytes)) {
                    throw PhoneDocuments.Incomplete()
                }
                if (n < 0 && (resolve(path, checkParents = true) != entry || metadata(entry.uri) != entry)) {
                    throw ProjectProblem("读取期间手机文件已变化，请重试。")
                }
                return n
            }
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
            }
        }
    }

    fun open(path: String, expected: Entry? = null): InputStream {
        val file = resolve(path)
        if (file.directory || (expected != null && file != expected)) throw ProjectProblem("文件已变化，请刷新后重新选择。")
        validate()
        val input = resolver.openInputStream(file.uri) ?: throw IOException()
        val expectedBytes = file.bytes ?: return input
        return object : FilterInputStream(input) {
            var remaining = expectedBytes
            override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                val count = super.read(bytes, off, len)
                if ((count < 0 && remaining != 0L) || count > remaining) throw PhoneDocuments.Incomplete()
                if (count > 0) remaining -= count
                return count
            }
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
            }
        }
    }

    /** Create only through SAF. Never open an existing path for writing, rename over it,
     * truncate it, or use delete for cleanup. A broken provider can leave a new partial file. */
    fun create(path: String, bytes: ByteArray) {
        val permit = authorizeCreate ?: throw IOException()
        fun checkWrite() { validate(); permit() }
        checkWrite()
        val name = components(path).lastOrNull() ?: throw IOException()
        if (bytes.size > GuestFolderBridge.MAX_FILE || name.endsWith('.') ||
            name.any { it in ":*?\"<>|" } || name.toByteArray().size > 255) throw IOException()
        val parent = resolve(path.substringBeforeLast('/', ""))
        if (!parent.directory) throw IOException()
        val known = hashSetOf<String>()
        val before = children(parent.uri, known)
        if (before.any { ProjectRules.alias(it.name) == ProjectRules.alias(name) }) throw FileAlreadyExistsException(name)
        if (known.size >= 4096) throw IOException()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(
            name.substringAfterLast('.', "").lowercase(Locale.ROOT)) ?: "application/octet-stream"
        if (metadata(parent.uri).let { !it.directory || it.name != parent.name }) throw IOException()
        checkWrite()
        val created = DocumentsContract.createDocument(resolver, parent.uri, mime, name) ?: throw IOException()
        checkWrite()
        val id = DocumentsContract.getDocumentId(created)
        if (id in known || created == root || created == parent.uri ||
            created != DocumentsContract.buildDocumentUriUsingTree(tree, id)) throw IOException()
        // Providers can silently uniquify names. Require an exact new, empty child,
        // including after a concurrent change to any ancestor.
        val fresh = resolve(path)
        if (fresh.uri != created || fresh.directory || fresh.bytes != 0L) throw IOException()
        checkWrite()
        val descriptor = resolver.openFileDescriptor(created, "wa") ?: throw IOException()
        ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
            if (descriptor.statSize != 0L) throw IOException()
            for (offset in bytes.indices step 65536) {
                checkWrite()
                output.write(bytes, offset, minOf(65536, bytes.size - offset))
            }
        }
        checkWrite()
        val saved = resolve(path)
        if (saved.uri != created || saved.directory || saved.bytes != bytes.size.toLong()) throw IOException()
        val buffer = ByteArray(8192)
        (resolver.openInputStream(created) ?: throw IOException()).use { input ->
            var offset = 0
            while (offset < bytes.size) {
                validate()
                val n = input.read(buffer, 0, minOf(buffer.size, bytes.size - offset))
                if (n <= 0) throw IOException()
                for (i in 0 until n) if (buffer[i] != bytes[offset + i]) throw IOException()
                offset += n
            }
            if (input.read() != -1) throw IOException()
        }
        checkWrite()
    }

    private fun listingStream(entries: List<Entry>) =
        entries.joinToString("") { it.name + (if (it.directory) "/" else "") + "\n" }.byteInputStream()

    fun stream(listing: Boolean, path: String): InputStream =
        if (listing) listingStream(list(path)) else open(path)

    /** Null offset requests metadata. Standard tools require a declared size and
     * random access; stream-only providers are still readable via phone cat. */
    fun mountedRead(path: String, offset: Long?, count: Int): InputStream {
        val entry = resolve(path)
        if (offset == null) return (if (entry.directory) -1L else entry.bytes ?: -2L).toString().byteInputStream()
        val size = entry.bytes ?: throw IOException()
        if (entry.directory || offset < 0 || count !in 0..GuestFolderBridge.MAX_READ) throw IOException()
        if (offset >= size) return byteArrayOf().inputStream()
        val buffer = ByteArray(minOf(size - offset, count.toLong()).toInt())
        validate()
        val descriptor = resolver.openFileDescriptor(entry.uri, "r") ?: throw IOException()
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { file ->
            if (descriptor.statSize != size) throw IOException()
            file.channel.position(offset)
            DataInputStream(file).readFully(buffer)
        }
        validate()
        return buffer.inputStream()
    }

    companion object {
        private val COLUMNS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)
        internal fun safeName(name: String) = name.isNotBlank() && ProjectRules.fits(name) &&
            name.toByteArray().toString(Charsets.UTF_8) == name &&
            !name.startsWith('.') && name == name.trim() && name.codePoints().noneMatch {
                it == '/'.code || it == '\\'.code || Character.isISOControl(it) ||
                    Character.getType(it) == Character.FORMAT.toInt() || it == 0x2028 || it == 0x2029
            }

        fun components(path: String): List<String> {
            if (path.isEmpty()) return emptyList()
            if (path.length > 1024 || path.toByteArray().size > 1440) throw IOException()
            val parts = path.split('/')
            if (parts.size > 16 || !parts.all(::safeName)) throw IOException()
            return parts
        }
    }
}
