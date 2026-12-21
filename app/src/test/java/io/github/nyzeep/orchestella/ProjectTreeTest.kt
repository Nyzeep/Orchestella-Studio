package io.github.nyzeep.orchestella

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.io.IOException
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
                    result.addRow(arrayOf("file", "notes.txt", "text/plain", reported))
                    if (repeated) result.addRow(arrayOf("root", "loop", Document.MIME_TYPE_DIR, null))
                } else {
                    result.addRow(arrayOf("root", rootName, Document.MIME_TYPE_DIR, null))
                }
                return result
            }

            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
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
        assertThrows(IOException::class.java) { folder.open("src/../notes.txt") }
        assertThrows(IOException::class.java) { folder.list("src/notes.txt") }
        rootName = ".ssh"
        assertThrows(IOException::class.java) { folder.open("src/notes.txt") }
        rootName = "demo"
        repeated = true
        assertThrows(IOException::class.java) { folder.list("src") }
        repeated = false
        open = false
        assertThrows(IOException::class.java) { folder.open("src/notes.txt") }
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
}
