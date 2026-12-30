package io.github.nyzeep.orchestella

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.io.FileDescriptor
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

/** Exercise the Android picker, grant and provider boundaries up to the first descriptor.
 * Robolectric 4.18's fstat(fd) has no inode/link information. Do not bypass the real
 * descriptor checks or claim a successful device transfer from this suite. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
class AndroidArtifactDestinationTest {
    @get:Rule val temporary = TemporaryFolder()
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val authority = "artifact.test.documents"
    private val tree = DocumentsContract.buildTreeDocumentUri(authority, "folder")
    private val root = DocumentsContract.buildDocumentUriUsingTree(tree, "folder")
    private val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, "folder")
    private val previous = DocumentsContract.buildDocumentUriUsingTree(tree, "original")
    private val fresh = DocumentsContract.buildDocumentUriUsingTree(tree, "added")
    private val name = "成果.bin"
    private val access = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private val flags = access or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
    private val signal = CancellationSignal()
    private val queries = mutableListOf<Uri>()
    private val opens = mutableListOf<Pair<Uri, String>>()
    private lateinit var original: File
    private lateinit var created: File
    private lateinit var opened: FileDescriptor
    private var current = true
    private var granted = true
    private var originalName = "原件.bin"
    private var returned = fresh
    private var loading = false
    private var fileFlags = Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE
    private var creates = 0
    private var deletes = 0
    private var beforeQueryReturns: (Uri) -> Unit = {}
    private var beforeGrantReturns: (Uri) -> Unit = {}
    private var beforeOpen: () -> Unit = {}
    private var afterOpen: () -> Unit = {}

    private val context = object : ContextWrapper(app) {
        override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, modeFlags: Int): Int {
            val valid = granted && pid == Process.myPid() && uid == Process.myUid() &&
                modeFlags == access && (uri == root || uri == children || uri == fresh || uri == previous)
            beforeGrantReturns(uri)
            return if (valid) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        }
    }

    private fun destination(grants: Int = flags) =
        AndroidArtifactDestination(context, tree, grants, name, signal, { current }, {})

    @Before fun setup() {
        original = temporary.newFile("original").apply { writeText("original") }
        created = File(temporary.root, "new")
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "application/octet-stream"
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun update(uri: Uri, values: ContentValues?, selection: String?,
                selectionArgs: Array<out String>?) = 0
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
                deletes++
                return 0
            }

            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
                queries += uri
                val cursor = MatrixCursor(checkNotNull(projection))
                fun row(id: String, label: String, size: Long?, capabilities: Int, type: String) {
                    cursor.newRow().add(Document.COLUMN_DOCUMENT_ID, id)
                        .add(Document.COLUMN_DISPLAY_NAME, label).add(Document.COLUMN_SIZE, size)
                        .add(Document.COLUMN_FLAGS, capabilities).add(Document.COLUMN_MIME_TYPE, type)
                }
                if (uri == root) {
                    row("folder", "结果", null, Document.FLAG_DIR_SUPPORTS_CREATE, Document.MIME_TYPE_DIR)
                } else {
                    check(uri == children || uri == fresh || uri == previous)
                    if (uri != fresh) {
                        row("original", originalName, original.length(), fileFlags, "application/octet-stream")
                        if (loading) cursor.extras = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
                    }
                    if (uri != previous && created.exists()) {
                        row("added", name, created.length(), fileFlags, "application/octet-stream")
                    }
                }
                beforeQueryReturns(uri)
                return cursor
            }

            override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
                if (method == "android:deleteDocument" || method == "android:removeDocument") {
                    deletes++
                    return Bundle()
                }
                check(method == "android:createDocument")
                assertEquals(root, extras?.getParcelable("uri", Uri::class.java))
                assertEquals(name, extras?.getString(Document.COLUMN_DISPLAY_NAME))
                creates++
                if (returned == fresh) check(created.createNewFile())
                return Bundle().apply { putParcelable("uri", returned) }
            }

            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                opens += uri to mode
                check(uri == fresh && created.exists())
                if (mode == "wa") beforeOpen()
                val descriptor = ParcelFileDescriptor.open(created, ParcelFileDescriptor.parseMode(mode))
                if (mode == "wa") {
                    opened = descriptor.fileDescriptor
                    afterOpen()
                }
                return descriptor
            }
        }
        provider.attachInfo(app, ProviderInfo().apply { authority = this@AndroidArtifactDestinationTest.authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
    }

    private fun failedExport(target: AndroidArtifactDestination = destination()): ArtifactFailure {
        return assertThrows(ArtifactFailure::class.java) {
            ArtifactTransfer.export(byteArrayOf(1, 2, 3).inputStream(), 3L, target, target::checkAccess, {})
        }.also {
            assertEquals(0, deletes)
            assertEquals("original", original.readText())
        }
    }

    @Test fun pickerFlagsAndLiveGrantsMustBothAllowTheOperation() {
        assertThrows(IllegalArgumentException::class.java) { destination(access) }
        assertThrows(SecurityException::class.java) { destination(flags xor Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        assertThrows(SecurityException::class.java) { destination(flags xor Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        granted = false
        assertTrue(failedExport().cause is SecurityException)
        granted = true
        current = false
        assertTrue(failedExport().cause is SecurityException)
        current = true
        signal.cancel()
        assertTrue(failedExport().cause is OperationCanceledException)
        assertTrue(queries.isEmpty())
        assertEquals(0, creates)
        assertTrue(opens.isEmpty())
    }

    @Test fun loadingOrMatchingEmptyDocumentBlocksCreation() {
        loading = true
        assertEquals(ArtifactResidue.NONE, failedExport().cleanup)
        loading = false
        originalName = name.uppercase()
        original.writeBytes(byteArrayOf())
        assertThrows(IllegalArgumentException::class.java) { destination().create() }
        assertEquals(listOf(root, children, root, children), queries)
        assertTrue(original.isFile)
        assertEquals(0L, original.length())
        assertEquals(0, creates)
        assertEquals(0, deletes)
        assertTrue(opens.isEmpty())
    }

    @Test fun returningAnExistingIdOrAnotherTreeCannotAuthorizeWritingOrDeletion() {
        // Both old and new URIs are explicitly granted. Reject the reused ID on identity alone.
        returned = previous
        val reused = failedExport()
        assertEquals(ArtifactResidue.CHECK, reused.cleanup)
        assertTrue(reused.cause is IllegalArgumentException)
        assertTrue(queries.contains(previous))
        returned = DocumentsContract.buildDocumentUriUsingTree(
            DocumentsContract.buildTreeDocumentUri(authority, "different"), "added")
        assertEquals(ArtifactResidue.CHECK, failedExport().cleanup)
        assertEquals(2, creates)
        assertFalse(created.exists())
        assertTrue(opens.isEmpty())
    }

    @Test fun replacementAtTheSameNameAndUriSurvivesAStaleEmptyListing() {
        val displaced = File(temporary.root, "initial-empty")
        val incoming = temporary.newFile("incoming")
        val replacement = byteArrayOf(9, 8, 7)
        incoming.writeBytes(replacement)
        beforeQueryReturns = { uri ->
            // The cursor already contains the empty child. Replace the file before the
            // direct query without changing its provider ID, name or permissions.
            if (uri == children && created.exists() && incoming.exists()) {
                Files.move(created.toPath(), displaced.toPath())
                Files.move(incoming.toPath(), created.toPath())
            }
        }
        val failure = failedExport()
        assertEquals(ArtifactResidue.CHECK, failure.cleanup)
        assertTrue(failure.cause is IllegalArgumentException)
        assertEquals(1, creates)
        assertEquals(listOf(root, children, root, children, fresh), queries)
        assertTrue(opens.isEmpty())
        assertEquals(0, deletes)
        assertTrue(displaced.isFile)
        assertEquals(0L, displaced.length())
        assertFalse(Files.isSameFile(displaced.toPath(), created.toPath()))
        assertArrayEquals(replacement, created.readBytes())
    }

    @Test fun cancellationWhileTheLastListingIsPendingPreventsCreation() {
        var cancelled = false
        beforeQueryReturns = { uri ->
            // The user cancelled while query() was in flight. Deliver the provider result
            // before the asynchronous CancellationSignal reaches the provider.
            if (uri == children) cancelled = true
        }
        assertCancelledBeforeCreation { cancelled }
    }

    @Test fun cancellationDuringTheFinalGrantCheckStillPreventsCreation() {
        var cancelled = false
        beforeGrantReturns = { uri ->
            // The permission check itself can block after the last successful listing.
            if (uri == root && queries.lastOrNull() == children) cancelled = true
        }
        assertCancelledBeforeCreation { cancelled }
    }

    private fun assertCancelledBeforeCreation(cancelled: () -> Boolean) {
        val target = AndroidArtifactDestination(context, tree, flags, name, signal, { current }, {},
            active = { current && !cancelled() })
        val failure = failedExport(target)
        assertTrue(cancelled())
        assertTrue(current)
        assertFalse(signal.isCanceled)
        assertEquals(listOf(root, children), queries)
        assertFalse(target.attempted)
        assertEquals(ArtifactResidue.NONE, failure.cleanup)
        assertEquals(0, creates)
        assertTrue(opens.isEmpty())
        assertFalse(created.exists())
    }

    @Test fun partialChildNeverOpensEvenWhenItIsEmptyAndWritable() {
        fileFlags = fileFlags or Document.FLAG_PARTIAL
        assertEquals(ArtifactResidue.CHECK, failedExport().cleanup)
        assertEquals(1, creates)
        assertTrue(created.isFile)
        assertTrue(queries.contains(fresh))
        assertTrue(opens.isEmpty())
    }

    @Test fun revocationDuringOpenClosesTheNewDescriptorBeforeAnyWrite() {
        afterOpen = { granted = false }
        val failure = failedExport()
        assertTrue(failure.cause is SecurityException)
        assertEquals(ArtifactResidue.CHECK, failure.cleanup)
        assertEquals(listOf(fresh to "wa"), opens)
        assertFalse(opened.valid())
        assertTrue(created.isFile)
        assertEquals(0L, created.length())
    }

    @Test fun contentArrivingAfterTheEmptyQuerySurvivesAndCanBeReadBack() {
        val bytes = ByteArray(65_537) { it.toByte() }
        beforeOpen = { created.writeBytes(bytes) }
        assertEquals(ArtifactResidue.CHECK, failedExport().cleanup)
        assertEquals(listOf(fresh to "wa"), opens)
        assertFalse(opened.valid())
        val fd = checkNotNull(app.contentResolver.openFileDescriptor(fresh, "r"))
        ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
            ArtifactTransfer.verify(input, bytes.size.toLong(), MessageDigest.getInstance("SHA-256").digest(bytes), {})
        }
        assertEquals(listOf(fresh to "wa", fresh to "r"), opens)
    }
}
