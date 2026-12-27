package io.github.nyzeep.orchestella

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
class ProjectTreeTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val authority = "project.test.documents"
    private val tree = DocumentsContract.buildTreeDocumentUri(authority, "root")
    private val source = File(app.cacheDir, "notes.txt")
    private val added = File(app.cacheDir, "new-file")
    private var addedName: String? = null
    private var onCreate: (String) -> String = { "new" }
    private var beforeOpen: () -> Unit = {}
    private var beforeRead: () -> Unit = {}
    private var listedName: String = "notes.txt"
    private var writes = 0
    private var reported: Long? = null
    private var repeated = false
    private var rootName = "demo"
    private var open = true

    @Before fun setUp() {
        source.writeText("one")
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "text/plain"
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?,
                selectionArgs: Array<out String>?) = 0
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
                val result = MatrixCursor(projection!!)
                val id = DocumentsContract.getDocumentId(uri)
                val list = uri.lastPathSegment == "children"
                if (id == "root" && list || id == "src" && !list) {
                    result.addRow(arrayOf("src", "src", Document.MIME_TYPE_DIR, null))
                } else if (id == "src" && list || id == "file" && !list) {
                    result.addRow(arrayOf<Any?>("file", if (list) listedName else "notes.txt", "text/plain", reported))
                    if (list && addedName != null) {
                        result.addRow(arrayOf<Any?>("new", addedName, "application/octet-stream", added.length()))
                    }
                    if (repeated) result.addRow(arrayOf("root", "loop", Document.MIME_TYPE_DIR, null))
                } else if (id == "new" && !list) {
                    result.addRow(arrayOf<Any?>("new", addedName, "application/octet-stream", added.length()))
                } else {
                    result.addRow(arrayOf("root", rootName, Document.MIME_TYPE_DIR, null))
                }
                return result
            }

            override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
                check(method == "android:createDocument")
                check(extras?.getParcelable("uri", Uri::class.java) == DocumentsContract.buildDocumentUriUsingTree(tree, "src"))
                val name = checkNotNull(extras?.getString(Document.COLUMN_DISPLAY_NAME))
                addedName = name
                added.writeBytes(byteArrayOf())
                val id = onCreate(name)
                return Bundle().apply { putParcelable("uri", DocumentsContract.buildDocumentUriUsingTree(tree, id)) }
            }

            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                if (DocumentsContract.getDocumentId(uri) == "new") {
                    if (mode != "r") {
                        check(mode == "wa")
                        writes++
                        beforeOpen()
                    } else beforeRead()
                    return ParcelFileDescriptor.open(added, ParcelFileDescriptor.parseMode(mode))
                }
                check(DocumentsContract.getDocumentId(uri) == "file")
                return ParcelFileDescriptor.open(source, ParcelFileDescriptor.parseMode(mode))
            }
        }
        provider.attachInfo(app, ProviderInfo().apply { this.authority = this@ProjectTreeTest.authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
    }

    private fun phone() = AndroidProjectTree(app.contentResolver, tree) {
        if (!open) throw IOException()
    }

    @Test fun lazyFolderDoesNotCacheBytesOrPersistGrant() {
        val folder = PhoneFolder(app.contentResolver, tree) { if (!open) throw IOException() }
        assertEquals(listOf("src"), folder.list("").map { it.name })
        val file = folder.list("src").single()
        assertEquals("one", folder.open("src/notes.txt", file).bufferedReader().use { it.readText() })
        source.writeText("changed")
        assertEquals("changed", folder.open("src/notes.txt").bufferedReader().use { it.readText() })
        listedName = "alias"
        assertThrows(IOException::class.java) { folder.open("src/alias") }
        listedName = "notes.txt"
        reported = 100
        assertThrows(PhoneDocuments.Incomplete::class.java) { folder.open("src/notes.txt").use { it.readBytes() } }
        reported = null
        assertThrows(IOException::class.java) { folder.open("src/../notes.txt") }
        assertThrows(IOException::class.java) { folder.list("src/notes.txt") }
        rootName = ".ssh"
        assertThrows(IOException::class.java) { folder.open("src/notes.txt") }
        rootName = "different"
        assertThrows(IOException::class.java) { folder.open("src/notes.txt") }
        rootName = "demo"
        repeated = true
        assertThrows(IOException::class.java) { folder.list("src") }
        repeated = false
        open = false
        assertThrows(IOException::class.java) { folder.open("src/notes.txt") }
    }

    private fun writable() = PhoneFolder(app.contentResolver, tree, { if (!open) throw SecurityException() }) {}

    @Test fun newFilesRequireSeparateConsentAndVerifiedReadback() {
        val bytes = ByteArray(70001) { it.toByte() }
        val path = "src/new.bin"
        assertThrows(IOException::class.java) { PhoneFolder(app.contentResolver, tree) {}.create(path, bytes) }
        val folder = writable()
        for (name in listOf("notes.txt", "Notes.TXT")) {
            assertThrows(FileAlreadyExistsException::class.java) { folder.create("src/$name", bytes) }
        }
        assertNull(addedName)
        folder.create(path, bytes)
        assertArrayEquals(bytes, folder.open(path).use { it.readBytes() })
        assertEquals("70001", folder.mountedRead(path, null, 0).readBytes().decodeToString())
        assertArrayEquals(bytes.copyOfRange(69998, 70001), folder.mountedRead(path, 69998, 100).readBytes())
        assertArrayEquals(byteArrayOf(), folder.mountedRead(path, Long.MAX_VALUE, 16).readBytes())
        assertThrows(IOException::class.java) { folder.mountedRead(path, -1, 1) }
        assertThrows(FileAlreadyExistsException::class.java) { folder.create(path, byteArrayOf()) }
        assertEquals(1, writes)
        assertEquals("one", source.readText())
    }

    @Test fun renamedReusedOrRevokedDocumentNeverGetsOpenedForWriting() {
        val folder = writable()
        onCreate = { "file" }
        assertThrows(IOException::class.java) { folder.create("src/a", byteArrayOf(1)) }
        onCreate = { addedName = "b (1)"; "new" }
        assertThrows(IOException::class.java) { folder.create("src/b", byteArrayOf(2)) }
        addedName = null
        onCreate = { open = false; "new" }
        assertThrows(SecurityException::class.java) { folder.create("src/c", byteArrayOf(3)) }
        assertEquals(0, writes)
        assertEquals("one", source.readText())
    }

    @Test fun contentArrivingAfterTheEmptyCheckIsNotTruncated() {
        beforeOpen = { added.writeText("concurrent") }
        assertThrows(IOException::class.java) { writable().create("src/new", byteArrayOf(1)) }
        assertEquals("concurrent", added.readText())
    }

    @Test fun readbackDetectsSameSizeCorruptionAndNeverTouchesTheOriginal() {
        beforeRead = { added.writeBytes(byteArrayOf(1, 2, 4)) }
        assertThrows(IOException::class.java) { writable().create("src/new.bin", byteArrayOf(1, 2, 3)) }
        assertEquals(1, writes)
        assertEquals("one", source.readText())
    }

    @Test fun chineseSpaceCreateSameNameAndOverLimitRespectBoundaries() {
        val folder = writable()
        val payload = "中文 空格 内容".toByteArray(Charsets.UTF_8)
        folder.create("src/中文 报告.txt", payload)
        assertArrayEquals(payload, folder.open("src/中文 报告.txt").use { it.readBytes() })
        assertThrows(FileAlreadyExistsException::class.java) {
            folder.create("src/中文 报告.txt", "overwrite".toByteArray())
        }
        assertArrayEquals(payload, folder.open("src/中文 报告.txt").use { it.readBytes() })
        assertThrows(IOException::class.java) {
            folder.create("src/超限.bin", ByteArray(GuestFolderBridge.MAX_FILE + 1))
        }
        assertEquals("one", source.readText())
    }

    @Test fun midChunkWriteRevocationStopsAfterFirstChunk() {
        // Revoke write permission after the first 64 KiB chunk lands on a 70 KiB create.
        var revokedMidChunk = false
        val revoking = PhoneFolder(app.contentResolver, tree, {
            if (added.length() >= 65536L) revokedMidChunk = true
            if (revokedMidChunk || !open) throw SecurityException()
        }) {}
        assertThrows(SecurityException::class.java) {
            revoking.create("src/分段撤权.bin", ByteArray(70001) { it.toByte() })
        }
        assertTrue(revokedMidChunk)
        assertEquals(65536L, added.length())
        assertEquals("one", source.readText())
    }

    @Test fun nestedDocumentRoundTripChecksBothRevisions() {
        assertEquals("demo", phone().folderName())
        val snapshot = phone().snapshot()
        assertEquals(setOf("src", "src/notes.txt"), snapshot.keys)
        val digest = ProjectRules.digest(snapshot)
        assertArrayEquals("one".toByteArray(), snapshot["src/notes.txt"])
        val newer = snapshot + ("src/notes.txt" to "hi".toByteArray())
        phone().update(digest, newer)
        assertEquals("hi", source.readText())
        assertThrows(ProjectProblem::class.java) { phone().update(digest, snapshot) }
        assertEquals("hi", source.readText())
    }

    @Test fun interruptedReadsAndDirectoryLoopsAreNeverPublished() {
        rootName = ".ssh"
        assertThrows(ProjectProblem::class.java) { phone().snapshot() }
        rootName = "demo"
        reported = 10
        assertThrows(PhoneDocuments.Incomplete::class.java) { phone().snapshot() }
        reported = null
        repeated = true
        assertThrows(ProjectProblem::class.java) { phone().snapshot() }
        open = false
        assertThrows(IOException::class.java) { phone().snapshot() }
        assertEquals("one", source.readText())
    }

    @Test fun secretDirsAreSkippedEvenUnderTurkishLocale() {
        val original = java.util.Locale.getDefault()
        java.util.Locale.setDefault(java.util.Locale("tr", "TR"))
        try {
            listedName = ".GIT"
            // .GIT must be excluded by Locale.ROOT folding rather than triggering ASCII name failure or inclusion.
            val snapshot = phone().snapshot()
            assertEquals(setOf("src"), snapshot.keys)
        } finally {
            java.util.Locale.setDefault(original)
            listedName = "notes.txt"
        }
    }
}
