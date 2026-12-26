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
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

/**
 * End-to-end synthetic SAF document tree round-trip, diff preview, conflict
 * handling, fault injection, and boundary tests (no real device or user data).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
class ProjectRoundTripTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val authority = "project.r16.roundtrip.documents"
    private val tree = DocumentsContract.buildTreeDocumentUri(authority, "root")
    private lateinit var backingRoot: File
    private var revoked = false
    private var failWriteOnName: String? = null
    private var interruptWriteAfterBytes: Int? = null
    private var failWriteError = "ENOSPC: No space left on device"
    private var nextDocId = 1
    private val idToFile = mutableMapOf<String, File>()
    private val fileToId = mutableMapOf<File, String>()
    private val guestHome = "/home"
    private var rootName = "synth-proj"
    private var extraCaseConflict = false
    private var racedName: String? = null
    private var beforeSecondWrite: (() -> Unit)? = null

    private fun idOf(file: File): String = fileToId.getOrPut(file) {
        val id = if (file == backingRoot) "root" else "doc-${nextDocId++}"
        idToFile[id] = file
        id
    }

    @Before fun setUp() {
        backingRoot = File(app.cacheDir, "saf-r16-${System.nanoTime()}").apply { mkdirs() }
        idToFile.clear()
        fileToId.clear()
        revoked = false
        failWriteOnName = null
        interruptWriteAfterBytes = null
        extraCaseConflict = false
        rootName = "synth-proj"
        idOf(backingRoot)

        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "application/octet-stream"
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null

            override fun call(method: String, arg: String?, extras: android.os.Bundle?): android.os.Bundle? {
                if (method != "android:createDocument" || extras == null) return super.call(method, arg, extras)
                if (revoked) throw SecurityException("revoked")
                val parentUri = extras.getParcelable("uri", Uri::class.java) ?: return null
                val parent = idToFile[DocumentsContract.getDocumentId(parentUri)] ?: return null
                val name = extras.getString(Document.COLUMN_DISPLAY_NAME) ?: return null
                val mime = extras.getString(Document.COLUMN_MIME_TYPE) ?: "application/octet-stream"
                val child = File(parent, name)
                if (child.exists()) return null
                val ok = if (mime == Document.MIME_TYPE_DIR) child.mkdir() else child.createNewFile()
                if (!ok) return null
                if (name == racedName) child.writeText("other writer")
                val created = DocumentsContract.buildDocumentUriUsingTree(tree, idOf(child))
                return android.os.Bundle().apply { putParcelable("uri", created) }
            }

            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?,
                selectionArgs: Array<out String>?) = 0

            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
                if (revoked) throw SecurityException("revoked")
                val cols = projection ?: arrayOf(
                    Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
                    Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE,
                )
                val cursor = MatrixCursor(cols)
                val id = DocumentsContract.getDocumentId(uri)
                val target = idToFile[id] ?: return cursor
                val isChildren = uri.lastPathSegment == "children"
                if (isChildren) {
                    val children = target.listFiles()?.sortedBy { it.name }.orEmpty()
                    for (c in children) {
                        val cid = idOf(c)
                        val mime = if (c.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream"
                        val size: Long? = if (c.isDirectory) null else c.length()
                        cursor.addRow(arrayOf(cid, c.name, mime, size))
                    }
                    if (extraCaseConflict && target == backingRoot) {
                        val dup = File(app.cacheDir, "case-dup-${System.nanoTime()}").apply { writeText("x") }
                        idToFile["conflict-case"] = dup
                        cursor.addRow(arrayOf("conflict-case", "NOTES.MD", "text/markdown", 1L))
                    }
                } else {
                    val name = if (target == backingRoot) rootName else target.name
                    val mime = if (target.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream"
                    val size: Long? = if (target.isDirectory || name == racedName) null else target.length()
                    cursor.addRow(arrayOf(id, name, mime, size))
                }
                return cursor
            }

            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                if (revoked) throw SecurityException("revoked")
                val id = DocumentsContract.getDocumentId(uri)
                val target = idToFile[id] ?: throw IOException("missing")
                if (mode.contains("w")) {
                    if (target.name == "b.md") beforeSecondWrite?.invoke()
                    if (failWriteOnName == target.name) {
                        throw IOException(failWriteError)
                    }
                    val interruptAt = interruptWriteAfterBytes
                    if (interruptAt != null && target.name == "notes.md") {
                        // Simulate a partial write followed by failure.
                        FileOutputStream(target).use { it.write("PARTIAL".toByteArray()) }
                        throw IOException("Interrupted writeback after $interruptAt bytes")
                    }
                }
                return ParcelFileDescriptor.open(target, ParcelFileDescriptor.parseMode(mode))
            }
        }
        provider.attachInfo(app, ProviderInfo().apply { authority = this@ProjectRoundTripTest.authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
    }

    private fun safTree(valid: () -> Unit = { if (revoked) throw PhoneDocuments.AccessDenied() }) =
        AndroidProjectTree(app.contentResolver, tree, valid)

    @Test fun markdownCsvFullRoundTripWithDiffPreviewConflictAndReimportByteCompare() {
        // 1. Seed synthetic SAF document tree with Markdown + CSV.
        val srcNotes = "# Sprint Notes\n\n- item one\n"
        val srcCsv = "item,qty\ntea,14\ntea,28\n"
        File(backingRoot, "notes.md").writeText(srcNotes)
        File(backingRoot, "sales.csv").writeText(srcCsv)
        File(backingRoot, "sub").mkdir()
        File(backingRoot, "sub/meta.txt").writeText("v1\n")

        val imported = safTree().snapshot()
        val baseDigest = ProjectRules.digest(imported)
        assertEquals(3, imported.values.count { it != null })
        assertArrayEquals(srcNotes.toByteArray(), imported["notes.md"])
        assertArrayEquals(srcCsv.toByteArray(), imported["sales.csv"])

        // 2. Edit Markdown/CSV in Linux copy + generate HTML & stats outputs.
        val editedNotes = "# Sprint Notes\n\n- item one\n- [x] html verified\n"
        val generatedHtml = "<h1>Sprint Notes</h1>\n<ul>\n<li>item one</li>\n</ul>\n"
        val generatedStats = "tea|42\n"
        val linuxCopy = linkedMapOf<String, ByteArray?>(
            "notes.md" to editedNotes.toByteArray(),
            "sales.csv" to srcCsv.toByteArray(),
            "sub" to null,
            "sub/meta.txt" to "v1\n".toByteArray(),
            "notes.html" to generatedHtml.toByteArray(),
            "stats.txt" to generatedStats.toByteArray(),
        )

        // 3. Default diff preview for writeback (LINUX state).
        val writebackReport = ProjectDiff.compare(
            sourceLabel = "SAF:root",
            copyPath = "$guestHome/synth-proj",
            baseDigest = baseDigest,
            phone = imported,
            linux = linuxCopy,
        )
        assertEquals(ProjectRules.State.LINUX, writebackReport.state)
        assertFalse(writebackReport.hasStructuralChange)
        val previewText = writebackReport.formatPreview()
        assertTrue(previewText.contains("原件位置: SAF:root"))
        assertTrue(previewText.contains("Linux 副本: $guestHome/synth-proj"))
        assertTrue(previewText.contains("非读写挂载"))
        assertFalse(previewText.contains("可读写挂载"))
        assertTrue(previewText.contains("有未写回修改"))
        assertTrue(previewText.contains("+ notes.html"))
        assertTrue(previewText.contains("~ notes.md"))
        assertTrue(previewText.contains("- [x] html verified"))

        // 4. Dual-modified conflict: phone edited notes.md too -> CONFLICT offers keep-both or cancel.
        val phoneEdited = imported + ("notes.md" to "# Phone Revision\n".toByteArray())
        val conflictReport = ProjectDiff.compare(
            sourceLabel = "SAF:root",
            copyPath = "$guestHome/synth-proj",
            baseDigest = baseDigest,
            phone = phoneEdited,
            linux = linuxCopy,
        )
        assertEquals(ProjectRules.State.CONFLICT, conflictReport.state)
        assertTrue(conflictReport.formatPreview().contains("两端均有未合并修改"))

        // 5. Export Linux copy to a brand-new SAF directory, verify, re-import & byte-compare.
        val exportName = "exported-r16"
        safTree().export(exportName, linuxCopy)
        val exportDir = File(backingRoot, exportName)
        assertTrue(exportDir.isDirectory)

        // Duplicate export into same directory MUST be refused as Occupied.
        assertThrows(PhoneDocuments.Occupied::class.java) { safTree().export(exportName, linuxCopy) }

        // Re-import exported tree directly and byte-compare every single file.
        val exportTreeUri = DocumentsContract.buildTreeDocumentUri(authority, idOf(exportDir))
        val reimported = AndroidProjectTree(app.contentResolver, exportTreeUri) {}.snapshot()
        assertEquals(ProjectRules.digest(linuxCopy), ProjectRules.digest(reimported))
        assertEquals(linuxCopy.keys, reimported.keys)
        linuxCopy.forEach { (path, bytes) -> assertArrayEquals(path, bytes, reimported[path]) }
        // Originals in backingRoot remain untouched!
        assertEquals(srcNotes, File(backingRoot, "notes.md").readText())
    }

    @Test fun denseLargeTextShowsBytesWithoutBuildingMillionsOfLines() {
        val dense = ByteArray(ProjectRules.EACH) { 10 }
        val phone = mapOf("dense.md" to dense)
        val linux = mapOf("dense.md" to dense.copyOf().also { it[it.lastIndex] = 65 })
        val report = ProjectDiff.compare("source", "$guestHome/copy", ProjectRules.digest(phone), phone, linux)
        assertTrue(report.entries.single().linePreview.isEmpty())
        assertTrue(report.formatPreview().contains("4194304"))
        assertTrue(report.formatPreview().contains("仅显示字节差异"))
    }

    @Test fun concurrentEditAndCancellationKeepVerifiedBackupAcrossRecreation() {
        for (cancel in listOf(false, true)) {
            val copies = mutableMapOf<String, ProjectFiles>()
            val target = object : ProjectTarget {
                override val bindingKey = "lite-$cancel"
                override val basePath = "/home"
                override fun current() = true
                override fun publish(name: String, entries: ProjectFiles) { copies[name] = entries }
                override fun snapshot(name: String) = copies.getValue(name)
            }
            for (file in listOf("a.md", "b.md")) File(backingRoot, file).writeText("original")
            val old = safTree().snapshot()
            val edited = old.mapValues { "edited".toByteArray() }
            copies["copy"] = edited
            val store = ProjectLinks(app)
            val link = ProjectLink(tree, "copy", ProjectRules.digest(old))
            store.set(target, link)
            beforeSecondWrite = {
                assertEquals("edited", File(backingRoot, "a.md").readText())
                if (cancel) throw IOException("cancelled")
                copies["copy"] = edited + ("a.md" to "later edit".toByteArray())
            }
            assertThrows(IOException::class.java) {
                store.writeBack(target, link, "backup", old, edited, safTree())
            }
            val reopened = ProjectLinks(app)
            val pending = requireNotNull(reopened.pending(target))
            assertEquals(link, reopened.get(target))
            assertEquals(ProjectRules.digest(edited), pending.expected)
            assertEquals(link.digest, ProjectRules.digest(copies.getValue(pending.backup)))
            assertEquals(if (cancel) "original" else "edited", File(backingRoot, "b.md").readText())
            assertThrows(ProjectProblem::class.java) {
                reopened.writeBack(target, link, "backup2", old, edited, safTree())
            }
            reopened.acknowledge(target, pending)
            assertEquals(null, ProjectLinks(app).pending(target))
            beforeSecondWrite = null
        }
    }

    @Test fun unknownLengthDoesNotAuthorizeOverwritingNewContent() {
        racedName = "other.md"
        assertThrows(IOException::class.java) {
            safTree().export("dst", mapOf("other.md" to "mine".toByteArray()))
        }
        assertEquals("other writer", File(backingRoot, "dst/other.md").readText())
    }

    @Test fun boundaries65535To8MiBDepthCaseConflictRevokeOutOfSpaceAndInterrupt() {
        // 65,535 / 65,536 / 65,537 bytes: valid in ProjectRules (4 MiB cap), while CompatFiles caps at 65,536!
        for (sz in listOf(65535, 65536, 65537)) {
            val data = ByteArray(sz) { it.toByte() }
            ProjectRules.check(mapOf("b$sz.bin" to data))
        }
        // 4 MiB exact pass, 4 MiB + 1 fail.
        val fourM = ByteArray(ProjectRules.EACH)
        ProjectRules.check(mapOf("max.bin" to fourM))
        assertThrows(ProjectProblem::class.java) { ProjectRules.check(mapOf("over.bin" to ByteArray(ProjectRules.EACH + 1))) }
        // 8 MiB exact pass, 8 MiB + 1 fail.
        ProjectRules.check(mapOf("a.bin" to fourM, "b.bin" to fourM))
        assertThrows(ProjectProblem::class.java) {
            ProjectRules.check(mapOf("a.bin" to fourM, "b.bin" to fourM, "c.bin" to byteArrayOf(1)))
        }
        // Depth 6 pass, depth 7 fail.
        val d6 = (1..6).associate { n -> (1..n).joinToString("/") { "d$it" } to null }
        ProjectRules.check(d6)
        val d7 = (1..7).associate { n -> (1..n).joinToString("/") { "d$it" } to null }
        assertThrows(ProjectProblem::class.java) { ProjectRules.check(d7) }
        // 192 items pass, 193 fail.
        ProjectRules.check((1..ProjectRules.COUNT).associate { "f$it" to byteArrayOf() })
        assertThrows(ProjectProblem::class.java) {
            ProjectRules.check((1..(ProjectRules.COUNT + 1)).associate { "f$it" to byteArrayOf() })
        }

        // Case conflict detection in SAF tree scan + ProjectDiff.
        File(backingRoot, "notes.md").writeText("hello\n")
        extraCaseConflict = true
        assertThrows(ProjectProblem::class.java) { safTree().snapshot() }
        extraCaseConflict = false
        val conflicts = ProjectDiff.findCaseConflicts(listOf("notes.md", "NOTES.MD", "sub/a", "sub/A"))
        assertEquals(2, conflicts.size)

        // Revoked permission fails closed.
        val base = safTree().snapshot()
        val digest = ProjectRules.digest(base)
        revoked = true
        assertThrows(PhoneDocuments.AccessDenied::class.java) { safTree().snapshot() }
        revoked = false

        // Out-of-space on writeback fails without corrupting the file.
        failWriteOnName = "notes.md"
        failWriteError = "ENOSPC"
        val updated = base + ("notes.md" to "new content\n".toByteArray())
        assertThrows(IOException::class.java) { safTree().update(digest, updated) }
        assertEquals("hello\n", File(backingRoot, "notes.md").readText())
        failWriteOnName = null

        // Interrupted writeback leaves partial bytes caught by digest re-verification!
        interruptWriteAfterBytes = 7
        assertThrows(IOException::class.java) { safTree().update(digest, updated) }
        interruptWriteAfterBytes = null
        // Subsequent retry with stale digest refuses to overwrite blindly!
        assertThrows(ProjectProblem::class.java) { safTree().update(digest, updated) }

        // Session switch invalidation check.
        var sameSession = true
        val switched = safTree { if (!sameSession) throw ProjectProblem("会话已切换或停止。") }
        assertEquals(base.keys, switched.snapshot().keys)
        sameSession = false
        assertThrows(ProjectProblem::class.java) { switched.snapshot() }
    }
}
