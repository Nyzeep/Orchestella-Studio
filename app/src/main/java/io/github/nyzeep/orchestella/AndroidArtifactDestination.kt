package io.github.nyzeep.orchestella

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.Os
import android.system.OsConstants
import android.webkit.MimeTypeMap
import io.github.nyzeep.orchestella.ArtifactDocuments.Child
import io.github.nyzeep.orchestella.ArtifactDocuments.Version
import java.io.FileDescriptor
import java.io.InputStream
import java.io.OutputStream

/**
 * A picker result grants a directory, not ownership of any existing file. Require
 * a new, unambiguous direct child and a real seekable descriptor. No persisted grant,
 * file-system path conversion, replacement, truncate mode or folder deletion.
 */
internal class AndroidArtifactDestination(
    private val context: Context,
    private val tree: Uri,
    flags: Int,
    private val name: String,
    private val signal: CancellationSignal,
    private val current: () -> Boolean,
    private val checkLocation: () -> Unit,
    private val cleanupSignal: CancellationSignal = CancellationSignal(),
    private val active: () -> Boolean = current,
) : ArtifactDestination {
    private val resolver = context.contentResolver
    private val access = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private val parentId = DocumentsContract.getTreeDocumentId(tree)
    private val root = DocumentsContract.buildDocumentUriUsingTree(tree, parentId)
    private val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
    private lateinit var snapshot: ArtifactDocuments.Snapshot
    private lateinit var document: Uri
    private lateinit var written: Version
    private lateinit var readVersion: Version
    private var cleaning = false
    private val cancellation get() = if (cleaning) cleanupSignal else signal

    override var attempted = false
        private set

    init {
        require(tree.scheme == "content" && !tree.authority.isNullOrBlank() && parentId.isNotBlank())
        require(DocumentsContract.buildTreeDocumentUri(tree.authority, parentId) == tree)
        require(flags and Intent.FLAG_GRANT_PREFIX_URI_PERMISSION != 0)
        if (flags and access != access) throw SecurityException()
    }

    private fun authorize(uri: Uri) {
        cancellation.throwIfCanceled()
        if (!(if (cleaning) current() else active()) ||
            context.checkUriPermission(uri, Process.myPid(), Process.myUid(), access) !=
            PackageManager.PERMISSION_GRANTED) throw SecurityException()
    }

    fun checkAccess() = authorize(if (::document.isInitialized) document else root)

    private fun list(uri: Uri, parent: Boolean = false): List<Child> {
        authorize(uri)
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_SIZE, Document.COLUMN_FLAGS, Document.COLUMN_MIME_TYPE)
        val rows = mutableListOf<Child>()
        requireNotNull(resolver.query(uri, columns, null, null, null, cancellation)).use { cursor ->
            val indices = columns.map(cursor::getColumnIndexOrThrow)
            while (cursor.moveToNext()) {
                cancellation.throwIfCanceled()
                require(rows.size < ArtifactDocuments.MAX_CHILDREN)
                val id = requireNotNull(cursor.getString(indices[0]))
                val label = requireNotNull(cursor.getString(indices[1]))
                require(id.length in 1..4096 && label.length in 1..1024 && !cursor.isNull(indices[3]))
                val size = if (cursor.isNull(indices[2])) null else cursor.getLong(indices[2])
                val flags = cursor.getInt(indices[3])
                val type = requireNotNull(cursor.getString(indices[4]))
                val complete = flags and Document.FLAG_VIRTUAL_DOCUMENT == 0 &&
                    (Build.VERSION.SDK_INT < 29 || flags and Document.FLAG_PARTIAL == 0)
                if (parent) require(id == parentId && type == Document.MIME_TYPE_DIR && complete &&
                    flags and Document.FLAG_DIR_SUPPORTS_CREATE != 0)
                rows += Child(id, label, size,
                    complete && type.isNotBlank() && type != Document.MIME_TYPE_DIR &&
                        flags and Document.FLAG_SUPPORTS_WRITE != 0,
                    flags and Document.FLAG_SUPPORTS_DELETE != 0)
            }
            require(!cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) &&
                !cursor.extras.containsKey(DocumentsContract.EXTRA_ERROR))
        }
        authorize(uri)
        return rows
    }

    private fun inspect(size: Long): Child {
        checkLocation()
        list(root, parent = true).single()
        return snapshot.fresh(DocumentsContract.getDocumentId(document), list(children),
            list(document).single(), size)
    }

    private fun regular(
        fd: FileDescriptor, bytes: Long, offset: Long, reading: Boolean = false, afterWrite: Boolean = false,
    ) {
        val stat = Os.fstat(fd)
        require(OsConstants.S_ISREG(stat.st_mode) && stat.st_nlink == 1L && stat.st_size == bytes)
        require(Os.lseek(fd, 0, OsConstants.SEEK_CUR) == offset)
        val observed = Version(stat.st_dev, stat.st_ino, stat.st_uid, stat.st_gid, stat.st_mode, stat.st_size,
            stat.st_mtime, stat.st_ctime,
            if (Build.VERSION.SDK_INT >= 27) stat.st_mtim.tv_nsec else null,
            if (Build.VERSION.SDK_INT >= 27) stat.st_ctim.tv_nsec else null)
        // Some providers expose a read-only media view. Pin both sides separately;
        // deletion additionally requires the original writable inode.
        if (reading) {
            if (::readVersion.isInitialized) require(readVersion == observed) else readVersion = observed
            if (cleaning) require(written.ownsPrefix(observed))
        } else {
            if (::written.isInitialized) require(if (afterWrite) written.sameFile(observed) else written == observed)
            written = observed
        }
    }

    private fun open(mode: String, size: Long): ParcelFileDescriptor {
        authorize(document)
        val pfd = requireNotNull(resolver.openFileDescriptor(document, mode, cancellation))
        try {
            authorize(document)
            regular(pfd.fileDescriptor, size, 0, reading = mode == "r")
            return pfd
        } catch (failure: Exception) {
            pfd.close()
            throw failure
        }
    }

    override fun create(): OutputStream {
        check(!attempted)
        checkLocation()
        list(root, parent = true).single()
        val before = list(children)
        require(before.size < ArtifactDocuments.MAX_CHILDREN)
        snapshot = ArtifactDocuments.Snapshot(parentId, name, before)
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.').lowercase())
            ?: "application/octet-stream"
        authorize(root)
        attempted = true
        document = requireNotNull(DocumentsContract.createDocument(resolver, root, mime, name))
        val id = DocumentsContract.getDocumentId(document)
        require(document == DocumentsContract.buildDocumentUriUsingTree(tree, id))
        inspect(0)
        val target = ParcelFileDescriptor.AutoCloseOutputStream(open("wa", 0))
        return object : OutputStream() {
            private var position = 0L

            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

            override fun write(b: ByteArray, off: Int, len: Int) {
                authorize(document)
                regular(target.fd, position, position)
                target.write(b, off, len)
                position += len
                regular(target.fd, position, position, afterWrite = true)
            }

            override fun flush() {
                authorize(document)
                target.fd.sync()
                regular(target.fd, position, position)
            }

            override fun close() = target.close()
        }
    }

    override fun reopen(size: Long): InputStream {
        inspect(size)
        return object : ParcelFileDescriptor.AutoCloseInputStream(open("r", size)) {
            override fun close() {
                try {
                    regular(fd, size, size, reading = true)
                } finally {
                    super.close()
                }
            }
        }
    }

    override fun checkComplete(size: Long) {
        inspect(size)
        open("r", size).close()
        authorize(document)
    }

    /** Best effort for a short, still-owned prefix. Any ambiguity leaves it in place. */
    override fun removeOwnPrefix(size: Long, sha256: ByteArray): Boolean {
        if (!::written.isInitialized || Build.VERSION.SDK_INT < 27 || !current()) return false
        cleaning = true
        if (!inspect(size).removable) return false
        open("r", size).use { descriptor ->
            val input = ParcelFileDescriptor.AutoCloseInputStream(descriptor)
            ArtifactTransfer.verify(input, size, sha256, { authorize(document) })
            regular(descriptor.fileDescriptor, size, size, reading = true)
            if (!inspect(size).removable) return false
            // The name must still resolve to the very same file we read back.
            open("r", size).close()
            authorize(document)
            if (!DocumentsContract.deleteDocument(resolver, document)) return false
        }
        return snapshot.removed(list(children))
    }
}
