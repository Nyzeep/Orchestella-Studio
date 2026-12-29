package io.github.nyzeep.orchestella

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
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
import org.junit.Assert.assertNotEquals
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
    private var volume = "original"
    private fun links() = ProjectLinks(app) { projectFingerprint(it, volume) }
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
    private var disguisedParent = false
    private var racedName: String? = null
    private var rename: Pair<String, String>? = null
    private var afterFileCreated: (() -> Unit)? = null
    private var writeOpens = 0
    private var beforeSecondWrite: (() -> Unit)? = null
    private var unknownLength = false
    private var duplicateSecretId = false
    private var reads = 0
    private val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
    private val write = Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    private inner class Copy(override val bindingKey: String, files: ProjectFiles) : ProjectTarget {
        override val basePath = ProjectRoots.original(bindingKey)
        var active = true
        val copies = mutableMapOf("copy" to files)
        override fun current() = active
        override fun publish(name: String, entries: ProjectFiles) {
            check(name !in copies)
            copies[name] = entries
        }
        override fun snapshot(name: String) = copies.getValue(name)
    }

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
                val child = File(parent, rename?.takeIf { it.first == name }?.second ?: name)
                if (child.exists()) return null
                val ok = if (mime == Document.MIME_TYPE_DIR) child.mkdir() else child.createNewFile()
                if (!ok) return null
                if (name == racedName) child.writeText("other writer")
                val created = DocumentsContract.buildDocumentUriUsingTree(tree, idOf(child))
                if (child.isFile) afterFileCreated?.invoke()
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
                        val size: Long? = if (c.isDirectory || unknownLength) null else c.length()
                        cursor.addRow(arrayOf<Any?>(cid, c.name, mime, size))
                    }
                    if (extraCaseConflict && target == backingRoot) {
                        val dup = File(app.cacheDir, "case-dup-${System.nanoTime()}").apply { writeText("x") }
                        idToFile["conflict-case"] = dup
                        cursor.addRow(arrayOf<Any?>("conflict-case", "NOTES.MD", "text/markdown", 1L))
                    }
                    if (duplicateSecretId && target == backingRoot) {
                        cursor.addRow(arrayOf<Any?>(idOf(File(backingRoot, "index.html")), ".env", "text/plain", 1L))
                    }
                } else {
                    val name = when {
                        target == backingRoot -> rootName
                        disguisedParent && target.isDirectory -> ".hidden"
                        else -> target.name
                    }
                    val mime = if (target.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream"
                    val size: Long? = if (target.isDirectory || name == racedName || unknownLength) null else target.length()
                    cursor.addRow(arrayOf<Any?>(id, name, mime, size))
                }
                return cursor
            }

            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                if (revoked) throw SecurityException("revoked")
                if (mode == "r") reads++
                val id = DocumentsContract.getDocumentId(uri)
                val target = idToFile[id] ?: throw IOException("missing")
                if (mode.contains("w")) {
                    writeOpens++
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

    @Test fun reviewNeverReadsBodiesAndRequiresExplicitStableExclusions() {
        val old = "手机内容".toByteArray()
        File(backingRoot, "index.html").writeBytes(old)
        File(backingRoot, ".env.local").writeText("secret")
        for (name in listOf(".git", ".ssh") + ProjectPreflight.optional) {
            val dir = File(backingRoot, name).apply { mkdir() }
            File(dir, "keep.txt").writeText("protected")
        }
        val all = safTree().preflight()
        assertFalse(all.allowed)
        assertTrue(all.describe().contains("__pycache__"))
        assertFalse("build" in all.skipped || "node_modules" in all.skipped)
        assertEquals(0, reads)
        val excluded = ProjectPreflight.optional.toSet()
        val phone = AndroidProjectTree(app.contentResolver, tree, excluded, rootName) {}
        val report = phone.preflight()
        assertTrue(report.allowed)
        assertEquals(1, report.files)
        assertEquals(0, report.folders)
        assertEquals(old.size.toLong(), report.bytes)
        assertEquals(1, report.depth)
        assertEquals(excluded + setOf(".git", ".ssh", ".env.*"), report.skipped.keys)
        assertEquals(0, reads)
        val baseline = phone.confirmed(report)
        assertEquals(setOf("index.html"), baseline.keys)
        assertEquals(1, reads)
        val target = Copy("lite", baseline)
        val store = links()
        val link = ProjectLink(tree, "copy", ProjectRules.digest(baseline), true, ProjectDiff.index(baseline),
            excluded = excluded, sourceName = rootName)
        store.withGrant(tree, read or write) { store.set(target, link) }
        assertEquals(link, links().get(target))
        val changed = mapOf("index.html" to "改".toByteArray())
        target.copies["copy"] = changed
        assertThrows(ProjectProblem::class.java) { store.writeBack(target, link, "backup", baseline, changed, safTree()) }
        assertThrows(ProjectProblem::class.java) { phone.update(link.digest, changed + ("build" to null)) }
        store.writeBack(target, link, "backup-scope", baseline, changed, phone)
        assertEquals("改", File(backingRoot, "index.html").readText())
        assertEquals("protected", File(backingRoot, "build/keep.txt").readText())
        assertEquals("secret", File(backingRoot, ".env.local").readText())
        assertEquals(excluded, links().get(target)?.excluded)
        rootName = "elsewhere"
        assertThrows(ProjectProblem::class.java) { phone.snapshot() }
    }

    @Test fun changedMetadataOrExcludedIdAliasCannotReachContent() {
        File(backingRoot, "index.html").writeText("a")
        val plan = safTree().preflight()
        File(backingRoot, "more").writeText("b")
        assertThrows(ProjectProblem::class.java) { safTree().confirmed(plan) }
        duplicateSecretId = true
        val ambiguous = safTree().preflight()
        assertFalse(ambiguous.allowed)
        assertTrue(ambiguous.incomplete)
        assertTrue(ambiguous.describe().contains("重复"))
        assertThrows(ProjectProblem::class.java) { safTree().confirmed(ambiguous) }
        assertThrows(ProjectProblem::class.java) { safTree().snapshot() }
        assertEquals(0, reads)
    }

    @Test fun reviewReportsLimitsEvenWhenKnownLengthsAreMissing() {
        val big = File(backingRoot, "big.bin")
        big.writeBytes(ByteArray(ProjectRules.EACH + 1))
        val known = safTree().preflight()
        assertFalse(known.allowed)
        assertTrue(known.describe().contains("big.bin"))
        assertEquals(0, reads)
        unknownLength = true
        val unknown = safTree().preflight()
        assertTrue(unknown.allowed)
        assertEquals(1, unknown.unknown)
        assertThrows(PhoneDocuments.TooLarge::class.java) { safTree().confirmed(unknown) }
        val nested = File(backingRoot, "a/b/c/d/e/f/g").apply { mkdirs() }
        assertTrue(nested.isDirectory)
        val deep = safTree().preflight()
        assertFalse(deep.allowed)
        assertEquals(7, deep.depth)
        assertTrue(deep.incomplete)
    }

    @Test fun recentRechecksVolumeTokenAndGrantWithoutPublishingPrivatePaths() {
        val files = mapOf("index.html" to "原文".toByteArray())
        val phone = Copy("lite", files)
        val other = Copy("other", files)
        val link = ProjectLink(tree, "copy", ProjectRules.digest(files), true, ProjectDiff.index(files))
        val store = links()
        assertEquals(null, store.recent("lite"))
        assertEquals(null, store.resolve("lite"))
        store.withGrant(tree, read or write) {
            store.set(phone, link)
            store.set(other, link)
        }
        val summary = requireNotNull(links().recent("lite"))
        assertEquals("invalid", ProjectLinks(app) { throw IOException() }.recent("lite")?.state)
        assertTrue(summary.hasPreview)
        assertFalse(summary.pendingWriteback)
        assertFalse(summary.toString().contains(tree.toString()))
        assertFalse(summary.toString().contains(guestHome))
        assertEquals("ready", summary.state)
        assertNotEquals(summary.token, store.recent("other")?.token)
        assertThrows(ProjectProblem::class.java) { store.resolve("other", summary.token) }
        phone.copies["copy"] = mapOf("index.html" to "已保存".toByteArray())
        val verified = links().verify(phone, summary.token)
        assertEquals("index.html", verified.identity.previewEntry)
        assertEquals(link.digest, verified.identity.digest)
        assertEquals("已保存", verified.files["index.html"]!!.decodeToString())
        assertEquals("$guestHome/copy", verified.identity.path)
        volume = "different"
        assertEquals(null, store.last(phone))
        assertEquals("volumeChanged", store.recent("lite")?.state)
        assertThrows(ProjectProblem::class.java) { store.checkAccess(phone, link, true) }
        assertThrows(ProjectProblem::class.java) { store.resolve("lite", summary.token) }
        volume = "original"
        assertEquals(summary, store.recent("lite"))
        app.contentResolver.releasePersistableUriPermission(tree, read or write)
        assertEquals("revoked", links().recent("lite")?.state)
        assertThrows(ProjectProblem::class.java) { store.resolve("lite", summary.token) }
        store.remember(phone, "网页", ProjectTemplates.web.files)
        assertEquals("template", links().recent("lite")?.mode)
        assertEquals("public/index.html", links().resolve("lite")?.previewEntry)
        assertEquals(link, links().get(phone))
        assertThrows(ProjectProblem::class.java) { store.resolve("lite", summary.token) }
        store.deleted("lite")
        assertEquals(null, links().recent("lite"))
        assertEquals("revoked", links().recent("other")?.state)
    }

    @Test fun previousUtf8RecordIsStillReadableButCannotAcquireWriteAuthorityByComparison() {
        val files = mapOf("中文.html" to "原始".toByteArray())
        val target = Copy("old", files)
        val raw = org.json.JSONObject().put("name", "copy").put("uri", tree.toString())
            .put("allowWrite", true).put("digestVersion", 2).put("digest", ProjectRules.digest(files))
            .put("base", org.json.JSONObject(ProjectDiff.index(files))).toString()
        val prefs = app.getSharedPreferences("project_directories_v1", 0)
        prefs.edit().putString("link.old", raw).putString("last.old", "copy").commit()
        app.contentResolver.takePersistableUriPermission(tree, read or write)
        val store = links()
        val link = requireNotNull(store.get(target))
        assertTrue(link.legacy)
        assertFalse(store.writable(link))
        assertEquals(null, store.last(target))
        assertEquals("legacy", store.recent("old")?.mode)
        store.checkAccess(target, link)
        assertThrows(ProjectProblem::class.java) { store.checkAccess(target, link, true) }
        assertThrows(ProjectProblem::class.java) { link.revision(files) }
        assertEquals(files, store.exportFiles(target, ProjectExport(store.location(target), "copy", "other",
            link.digest, link = link, phoneDigest = link.digest)) { files })
        assertEquals(raw, prefs.getString("link.old", null))
    }

    @Test fun independentExportRechecksTheVolumeEvenWithAnIdenticalNameAndDigest() {
        val files = mapOf("index.html" to "原始".toByteArray())
        val target = Copy("one", files)
        val store = links()
        val plan = ProjectExport(store.location(target), "copy", "out", ProjectRules.digest(files))
        volume = "new"
        assertThrows(ProjectProblem::class.java) { store.exportFiles(target, plan) { error("no phone") } }
        val selected = plan.copy(source = store.location(target))
        assertEquals(files, store.exportFiles(target, selected) { error("no phone") })
        assertThrows(ProjectProblem::class.java) { store.exportFiles(Copy("two", files), selected) { error("no phone") } }
    }

    @Test fun notesBackupUsesTheOriginalExchangeAndRefusesTheOtherRoot() {
        val files = mapOf("notes.sqlite3" to byteArrayOf(1, 2, 3))
        val ordinary = Copy("server", files)
        val privateTarget = object : ProjectTarget by ordinary { override val basePath = ProjectRoots.PRIVATE }
        val store = links()
        val name = "notes-backup-abcdef"
        ordinary.copies[name] = files
        val plan = ProjectExport(store.location(ordinary), name, name, ProjectRules.digest(files))
        assertEquals(TerminalFileProtocol.DIRECTORY, plan.source.root)
        assertThrows(ProjectProblem::class.java) { store.exportFiles(privateTarget, plan) { error("no link") } }
        safTree().export(name, store.exportFiles(ordinary, plan) { error("no link") })
        assertArrayEquals(files.getValue("notes.sqlite3"), safTree().snapshot()["$name/notes.sqlite3"])
    }

    @Test fun failedCommitAfterMemoryMutationRestoresPendingAndBothRevisions() {
        val original = mapOf("notes.md" to "original".toByteArray())
        val updated = mapOf("notes.md" to "new".toByteArray())
        File(backingRoot, "notes.md").writeText("original")
        val target = Copy("failure", updated)
        val link = ProjectLink(tree, "copy", ProjectRules.digest(original), true, ProjectDiff.index(original))
        links().withGrant(tree, read or write) { links().set(target, link) }
        val prefs = app.getSharedPreferences("project_directories_v1", 0)
        var failAt = 2
        val failing = object : SharedPreferences by prefs {
            override fun edit(): SharedPreferences.Editor {
                val editor = prefs.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putString(key: String, value: String?) = apply { editor.putString(key, value) }
                    override fun remove(key: String) = apply { editor.remove(key) }
                    override fun commit(): Boolean {
                        if (--failAt != 0) return editor.commit()
                        editor.apply()
                        return false
                    }
                }
            }
        }
        val context = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = failing
        }
        val store = ProjectLinks(context) { projectFingerprint(it, volume) }
        assertThrows(ProjectProblem::class.java) {
            store.writeBack(target, link, "backup-failed", original, updated, safTree())
        }
        assertEquals("new", File(backingRoot, "notes.md").readText())
        val restored = links()
        val record = requireNotNull(restored.pending(target))
        assertEquals(link, restored.get(target))
        assertEquals("pending", restored.recent("failure")?.state)
        assertEquals(original, restored.recoveryFiles(target, record, record.backup))
        assertEquals(updated, restored.recoveryFiles(target, record, record.staged!!))
        failAt = 1
        assertThrows(ProjectProblem::class.java) { store.acknowledge(target, record) }
        assertEquals(record, links().pending(target))
    }

    @Test fun reinitializingLiteDoesNotInheritThePreviousProject() {
        val root = app.noBackupFilesDir.resolve("compat-lab-v1")
        assertTrue(root.resolve("home").mkdirs())
        val store = ProjectLinks(app)
        val target = Copy("lite", emptyMap())
        store.remember(target, "copy", emptyMap())
        val token = requireNotNull(store.resolve("lite")).token
        assertTrue(root.renameTo(app.noBackupFilesDir.resolve("saved-root")))
        assertTrue(root.resolve("home").mkdirs())
        assertEquals("invalid", store.recent("lite")?.state)
        store.location(target)
        assertEquals("volumeChanged", store.recent("lite")?.state)
        assertThrows(ProjectProblem::class.java) { store.resolve("lite", token) }
    }

    @Test fun explicitSaveDraftReopensOnlyAgainstTheSameIdentityAndOriginal() {
        val original = "原始内容".toByteArray()
        val files = mapOf("index.html" to original)
        val target = Copy("draft", files)
        val link = ProjectLink(tree, "copy", ProjectRules.digest(files), false, ProjectDiff.index(files))
        val store = links()
        store.withGrant(tree, read) { store.set(target, link) }
        val identity = requireNotNull(store.resolve("draft"))
        assertEquals(null, store.loadDraft(identity))
        assertThrows(ProjectProblem::class.java) { store.saveDraft(identity, "other", original, "错误入口") }
        val first = store.saveDraft(identity, "index.html", original, "第一次")
        assertThrows(ProjectProblem::class.java) { links().saveDraft(identity, "index.html", original, "未选择续编") }
        assertEquals("第一次", links().loadDraft(identity)?.text)
        val latest = store.saveDraft(identity, "index.html", original, "第二次", first.revision)
        assertThrows(ProjectProblem::class.java) { links().saveDraft(identity, "index.html", original, "过期回调", first.revision) }
        assertTrue(latest.matches(original))
        assertFalse(latest.matches("别的版本".toByteArray()))
        assertThrows(ProjectProblem::class.java) { store.clearDraft(identity, first) }
        assertThrows(ProjectProblem::class.java) { store.saveDraft(identity, "index.html", byteArrayOf(), "变动", latest.revision) }
        assertThrows(ProjectProblem::class.java) {
            store.saveDraft(identity, "index.html", original, "a".repeat(ProjectDraft.MAX_BYTES + 1), latest.revision)
        }
        assertEquals("第二次", links().loadDraft(identity)?.text)
        app.contentResolver.releasePersistableUriPermission(tree, read)
        assertThrows(ProjectProblem::class.java) { links().loadDraft(identity) }
        assertEquals(latest.revision, links().rescueDraft(target)?.revision)
        volume = "other"
        assertThrows(ProjectProblem::class.java) { store.rescueDraft(target) }
        volume = "original"
        store.remember(target, "另一项目", files)
        val other = requireNotNull(store.resolve("draft"))
        assertEquals(null, store.loadDraft(other))
        assertThrows(ProjectProblem::class.java) { store.saveDraft(other, "index.html", original, "不同项目") }
        store.discardDraft(target, latest)
        val next = store.saveDraft(other, "index.html", original, "新内容")
        links().clearDraft(other, next)
        assertEquals(null, store.rescueDraft(target))
        assertThrows(ProjectProblem::class.java) { store.saveDraft(other, "index.html", original, "已清除", next.revision) }
        store.saveDraft(other, "index.html", original, "删除实例")
        links().deleted("draft")
        assertEquals(null, store.rescueDraft(target))
    }

    @Test fun exportRejectsRootAliasSubtreeOrAnUnverifiedNegativeFromTheSameProvider() {
        val another = DocumentsContract.buildTreeDocumentUri(authority, "another")
        val alias = tree.buildUpon().appendQueryParameter("alias", "1").build()
        fun check(uri: Uri, canonical: (Uri) -> Uri? = { null },
                  child: (Uri, Uri) -> Boolean = { _, value -> DocumentsContract.getDocumentId(value) == "known" }) =
            ProjectDestination.verify(tree, uri, canonical, child) { "known" }
        assertThrows(ProjectProblem::class.java) { check(tree) }
        assertThrows(ProjectProblem::class.java) { check(alias) }
        assertThrows(ProjectProblem::class.java) { check(another, { tree }) }
        assertThrows(ProjectProblem::class.java) { check(another) { _, _ -> true } }
        assertThrows(ProjectProblem::class.java) { check(another) { _, _ -> false } }
        assertThrows(ProjectProblem::class.java) { check(another) { _, _ -> throw SecurityException() } }
        check(another)
        val target = Copy("reader", emptyMap())
        val store = links()
        val link = ProjectLink(tree, "copy", ProjectRules.digest(emptyMap()))
        store.withGrant(tree, read) { store.set(target, link) }
        val plan = ProjectExport(store.location(target), "copy", "other", link.digest)
        assertThrows(ProjectProblem::class.java) { store.checkDestination(target, plan, alias) }
        store.checkDestination(target, plan, DocumentsContract.buildTreeDocumentUri("independent.documents", "root"))
        assertEquals(0, writeOpens)
    }

    @Test fun foregroundInputReadsOnlySelectedDocumentsWithoutBorrowingAPersistentLink() {
        val dir = File(backingRoot, "资料").apply { mkdir() }
        val doc = File(dir, "notes 1.md").apply { writeText("live") }
        File(dir, ".env").writeText("hidden")
        val other = Copy("other", emptyMap())
        val store = links()
        store.withGrant(tree, read or write) {
            store.set(other, ProjectLink(tree, "copy", ProjectRules.digest(emptyMap()), allowWrite = true))
        }
        val originalGrants = app.contentResolver.persistedUriPermissions.map { it.uri }
        val terminal = PhoneInput()
        val folder = PhoneFolder(app.contentResolver, tree) {}
        var sessionRead = true
        val lease = terminal.connect({ sessionRead }, folder::toolStream)
        fun read(path: String, list: Boolean = false): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            lease.read(list, path, ProjectRules.EACH) { data, count -> out.write(data, 0, count) }
            return out.toByteArray()
        }
        assertEquals("notes 1.md\n", read("资料", true).decodeToString())
        assertThrows(IOException::class.java) { read("资料/.env") }
        assertEquals("live", read("资料/notes 1.md").decodeToString())
        disguisedParent = true
        assertThrows(IOException::class.java) { read("资料/notes 1.md") }
        assertThrows(IOException::class.java) { read("资料", true) }
        disguisedParent = false
        val next = ByteArray(65537) { it.toByte() }
        doc.writeBytes(next)
        unknownLength = true
        assertArrayEquals(next, read("资料/notes 1.md"))
        sessionRead = false
        assertThrows(PhoneDocuments.AccessDenied::class.java) { read("资料/notes 1.md") }
        assertTrue(terminal.current() == null)
        assertEquals(originalGrants, app.contentResolver.persistedUriPermissions.map { it.uri })
        store.checkAccess(other, store.get(other)!!, write = true)
        assertArrayEquals(next, doc.readBytes())
        assertEquals(listOf(".env", "notes 1.md"), dir.list()!!.sorted())
        store.set(other, null)
    }

    @Test fun changingTreeIdentityOrLosingProviderAccessDoesNotReturnStaleBytes() {
        File(backingRoot, "notes.md").writeText("safe")
        val folder = PhoneFolder(app.contentResolver, tree) {}
        val lease = PhoneInput().connect({ true }, folder::toolStream)
        fun read() = lease.read(false, "notes.md", 65536) { _, _ -> }
        assertEquals(4L, read())
        val pending = folder.toolStream(false, "notes.md")
        File(backingRoot, "notes.md").appendText(" update")
        assertThrows(IOException::class.java) { pending.use { it.readBytes() } }
        rootName = "renamed"
        assertThrows(IOException::class.java) { read() }
        rootName = "synth-proj"
        extraCaseConflict = true
        assertThrows(IOException::class.java) { read() }
        extraCaseConflict = false
        revoked = true
        assertThrows(IOException::class.java) { read() }
        assertTrue(app.contentResolver.persistedUriPermissions.none { it.uri == tree })
    }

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
                override val basePath = ProjectRoots.original(bindingKey)
                override fun current() = true
                override fun publish(name: String, entries: ProjectFiles) { copies[name] = entries }
                override fun snapshot(name: String) = copies.getValue(name)
            }
            for (file in listOf("a.md", "b.md")) File(backingRoot, file).writeText("original")
            val old = safTree().snapshot()
            val edited = old.mapValues { "edited".toByteArray() }
            copies["copy"] = edited
            val store = links()
            val link = ProjectLink(tree, "copy", ProjectRules.digest(old), true, ProjectDiff.index(old))
            store.withGrant(tree, read or write) { store.set(target, link) }
            beforeSecondWrite = {
                assertEquals("edited", File(backingRoot, "a.md").readText())
                if (cancel) throw IOException("cancelled")
                copies["copy"] = edited + ("a.md" to "later edit".toByteArray())
            }
            assertThrows(IOException::class.java) {
                store.writeBack(target, link, "backup", old, edited, safTree())
            }
            val reopened = links()
            val pending = requireNotNull(reopened.pending(target))
            assertEquals(link, reopened.get(target))
            assertEquals(ProjectRules.digest(edited), pending.expected)
            assertEquals(link.digest, ProjectRules.digest(copies.getValue(pending.backup)))
            assertEquals(pending.expected, ProjectRules.digest(reopened.recoveryFiles(target, pending, pending.staged!!)))
            assertEquals(if (cancel) "original" else "edited", File(backingRoot, "b.md").readText())
            assertThrows(ProjectProblem::class.java) {
                reopened.writeBack(target, link, "backup2", old, edited, safTree())
            }
            reopened.acknowledge(target, pending)
            assertEquals(null, links().pending(target))
            beforeSecondWrite = null
        }
    }

    @Test fun anotherInstancesGrantCannotUpgradeALegacyReadOnlyLink() {
        val phone = File(backingRoot, "notes.md").apply { writeText("original") }
        val old = safTree().snapshot()
        val changed = mapOf("notes.md" to "changed".toByteArray())
        val target = object : ProjectTarget {
            override val bindingKey = "legacy"
            override val basePath = ProjectRoots.original(bindingKey)
            override fun current() = true
            override fun publish(name: String, entries: ProjectFiles) {}
            override fun snapshot(name: String) = if (name == "copy") changed else old
        }
        val store = links()
        val link = ProjectLink(tree, "copy", ProjectRules.digest(old))
        store.set(target, link)
        app.contentResolver.takePersistableUriPermission(tree, read or write)
        assertThrows(IOException::class.java) {
            links().writeBack(target, link, "backup", old, changed, safTree())
        }
        assertEquals("original", phone.readText())
        assertEquals(null, store.pending(target))
    }

    @Test fun chineseProjectReopensWritesWithBackupAndExportsWithoutNormalizing() {
        rootName = "中文项目"
        val directory = File(backingRoot, "资料").apply { mkdir() }
        val original = File(directory, "笔记.md").apply { writeText("原文") }
        val secret = File(directory, ".env.local").apply { writeText("排除") }
        val before = safTree().snapshot()
        assertEquals(setOf("资料", "资料/笔记.md"), before.keys)
        val edited = before + mapOf("资料/笔记.md" to "已修改".toByteArray(), "资料/说明.md" to "新增".toByteArray())
        val target = Copy("utf8", edited)
        val link = ProjectLink(tree, "中文项目", ProjectRules.digest(before), true, ProjectDiff.index(before))
        target.copies[link.name] = edited
        val store = links()
        store.withGrant(tree, read or write) { store.set(target, link) }
        assertEquals(link, links().get(target))
        val result = store.writeBack(target, link, "backup-中文", before, edited, safTree())
        assertEquals("已修改", original.readText())
        assertEquals("排除", secret.readText())
        assertEquals("原文", target.copies.getValue(result.backup)["资料/笔记.md"]!!.decodeToString())
        assertEquals(ProjectRules.digest(edited), links().get(target)?.digest)
        assertEquals(ProjectRules.digest(edited), ProjectRules.digest(safTree().snapshot()))
        safTree().export("另存", edited)
        assertEquals("新增", File(backingRoot, "另存/资料/说明.md").readText())
        rename = "新建é" to "新建e\u0301"
        assertThrows(ProjectProblem::class.java) { safTree().export("安全", mapOf("新建é" to byteArrayOf(42))) }
        assertEquals(0L, File(backingRoot, "安全/新建e\u0301").length())
        safTree().export("é", emptyMap())
        assertThrows(PhoneDocuments.Occupied::class.java) { safTree().export("e\u0301", emptyMap()) }
    }

    @Test fun legacyLinksAndBothPendingFormatsStayReadOnlyAndVerifyExactRecoveryBytes() {
        val prefs = app.getSharedPreferences("project_directories_v1", 0)
        val old = mapOf("a" to "old".toByteArray())
        val newer = mapOf("a" to "new".toByteArray())
        File(backingRoot, "a").writeText("old")
        val target = Copy("v1", newer)
        target.copies["backup"] = old
        target.copies["save"] = newer
        val json = org.json.JSONObject().put("uri", tree.toString()).put("name", "copy")
            .put("digest", ProjectRules.digest(old)).put("allowWrite", true)
        val original = json.toString()
        prefs.edit().putString("link.v1", original).commit()
        app.contentResolver.takePersistableUriPermission(tree, read or write)
        val store = links()
        val link = requireNotNull(store.get(target))
        assertTrue(link.legacy)
        assertFalse(store.writable(link))
        store.checkAccess(target, link)
        assertThrows(ProjectProblem::class.java) { store.checkAccess(target, link, true) }
        assertThrows(ProjectProblem::class.java) { store.writeBack(target, link, "reserve", old, newer, safTree()) }
        assertFalse("reserve" in target.copies)
        assertThrows(ProjectProblem::class.java) { link.revision(old) }
        val save = ProjectExport(store.location(target), "copy", "other", ProjectRules.digest(newer), null, link, link.digest)
        assertEquals(newer, store.exportFiles(target, save) { old })
        assertThrows(ProjectProblem::class.java) { store.exportFiles(target, save.copy(combine = true)) { old } }
        json.put("backup", "backup").put("expected", ProjectRules.digest(newer))
        prefs.edit().putString("pending.v1", json.toString()).commit()
        val first = requireNotNull(store.pending(target))
        assertEquals(null, first.staged)
        assertEquals(old, store.recoveryFiles(target, first, first.backup))
        assertTrue(store.inspect(target, first, safTree()).contains("写回前一致"))
        json.put("staged", "save")
        prefs.edit().putString("pending.v1", json.toString()).commit()
        val second = requireNotNull(store.pending(target))
        assertEquals(newer, store.recoveryFiles(target, second, "save"))
        assertThrows(ProjectProblem::class.java) { store.recoveryFiles(target, first, "backup") }
        val nonLegacy = mapOf("中文" to byteArrayOf())
        target.copies["save"] = nonLegacy
        json.put("expected", ProjectRules.digest(nonLegacy))
        prefs.edit().putString("pending.v1", json.toString()).commit()
        assertThrows(ProjectProblem::class.java) { store.recoveryFiles(target, store.pending(target)!!, "save") }
        assertEquals(original, prefs.getString("link.v1", null))
        assertEquals("old", File(backingRoot, "a").readText())
    }

    @Test fun malformedAndUnknownVersionsCannotBeReplacedOrRecoveredAsLegacy() {
        val prefs = app.getSharedPreferences("project_directories_v1", 0)
        val target = Copy("broken", emptyMap())
        val hash = ProjectRules.digest(emptyMap())
        fun raw() = org.json.JSONObject().put("uri", tree.toString()).put("name", "copy")
            .put("digest", hash).put("backup", "backup").put("expected", hash)
        val invalid = listOf<Any>(0, 3, "1", "2", false, 2.5, org.json.JSONObject.NULL)
            .map { raw().put("digestVersion", it) } + listOf(raw().put("name", "中文"),
                raw().put("base", org.json.JSONObject().put("文", hash)), raw().put("base", "bad"),
                raw().put("base", org.json.JSONObject().put("a/b", hash)))
        val store = links()
        for (record in invalid) {
            val data = record.toString()
            prefs.edit().putString("link.broken", data).putString("pending.broken", data).commit()
            assertEquals(null, store.get(target))
            assertThrows(ProjectProblem::class.java) { store.pending(target) }
            assertThrows(ProjectProblem::class.java) { store.set(target, ProjectLink(tree, "new", hash), null) }
            assertEquals(data, prefs.getString("link.broken", null))
        }
    }

    // Move a subtree while retaining the provider's opaque document IDs.
    private fun movePreservingIds(from: File, to: File) {
        val moved = idToFile.filterValues { it == from || it.toPath().startsWith(from.toPath()) }
        check(from.renameTo(to))
        for ((id, old) in moved) {
            val fresh = to.toPath().resolve(from.toPath().relativize(old.toPath())).toFile()
            fileToId.remove(old)
            idToFile[id] = fresh
            fileToId[fresh] = id
        }
    }

    @Test fun stableIdsCannotRedirectWritesThroughMovedChineseAncestors() {
        val top = File(backingRoot, "第一层")
        val inner = File(top, "第二层").apply { mkdirs() }
        File(inner, "原件.md").writeText("保留")
        val before = safTree().snapshot()
        val edits = before + ("第一层/第二层/原件.md" to "修改".toByteArray())
        val renamed = File(backingRoot, "已改名")
        assertThrows(IOException::class.java) {
            safTree().update(ProjectRules.digest(before), edits) { movePreservingIds(top, renamed) }
        }
        assertEquals(0, writeOpens)
        assertEquals("保留", File(renamed, "第二层/原件.md").readText())
    }

    @Test fun exportRechecksTheNewRootAgainstTheGrantAfterCreatingTheLeaf() {
        val changed = File(backingRoot, "已移动")
        afterFileCreated = { movePreservingIds(File(backingRoot, "新根"), changed) }
        assertThrows(IOException::class.java) {
            safTree().export("新根", mapOf("第一层" to null, "第一层/第二层" to null,
                "第一层/第二层/新件" to byteArrayOf(42)))
        }
        assertEquals(0, writeOpens)
        assertEquals(0L, File(changed, "第一层/第二层/新件").length())
    }

    @Test fun brokenOrFutureLinkDoesNotKeepUnrelatedNewGrants() {
        val prefs = app.getSharedPreferences("project_directories_v1", 0)
        val store = links()
        val b = DocumentsContract.buildTreeDocumentUri(authority, "other")
        val modes = read or write
        app.contentResolver.takePersistableUriPermission(tree, modes)
        for (raw in listOf("{", org.json.JSONObject().put("digestVersion", 3).put("uri", tree.toString()).toString())) {
            prefs.edit().putString("link.future", raw).putInt("owned.$tree", modes).commit()
            assertThrows(IOException::class.java) {
                store.withGrant(b, read) { store.withGrant(b, modes) { throw IOException() } }
            }
            assertTrue(app.contentResolver.persistedUriPermissions.none { it.uri == b })
            assertFalse(prefs.contains("owned.$b"))
            assertTrue(app.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission })
            assertEquals(modes, prefs.getInt("owned.$tree", 0))
        }
    }

    @Test fun deletingAnInstanceClearsOnlyItsOwnWebSuggestion() {
        val prefs = app.getSharedPreferences("project_directories_v1", 0)
        prefs.edit().putString("web.a", "web-lab-abc123").putString("web.ab", "web-lab-abc123").commit()
        links().deleted("a")
        assertFalse(prefs.contains("web.a"))
        assertTrue(prefs.contains("web.ab"))
    }

    @Test fun unlinkClearsOnlyThisInstanceDuringCompetingGrant() {
        val store = links()
        val lite = Copy("lite", emptyMap())
        val reader = Copy("reader", emptyMap())
        val link = ProjectLink(tree, "copy", ProjectRules.digest(emptyMap()), true)
        val other = link.copy(name = "other", allowWrite = false)
        store.withGrant(tree, read) { store.set(reader, other) }
        store.withGrant(tree, read or write) { store.set(lite, link) }
        val reopened = links()
        store.withGrant(tree, read or write) {
            reopened.set(lite, null, link)
            assertEquals(null, store.last(lite))
            reopened.set(lite, null, link)
            assertThrows(ProjectProblem::class.java) { store.set(lite, link, link) }
            assertTrue(store.writable(link))
        }
        assertFalse(store.writable(link))
        store.checkAccess(reader, other)
        assertEquals(other.name, store.last(reader))
        store.withGrant(tree, read) { store.set(lite, other, null) }
        assertThrows(ProjectProblem::class.java) { reopened.set(lite, null, link) }
        assertEquals(other, store.get(lite))
        store.remember(lite, "template", emptyMap())
        reopened.set(lite, null, other)
        assertEquals("template", store.last(lite))
    }

    @Test fun perInstanceGrantSurvivesReopenAndReleasesOnlyOwnedModes() {
        File(backingRoot, "notes.md").writeText("one")
        val old = safTree().snapshot()
        val changed = mapOf("notes.md" to "two".toByteArray())
        val reader = Copy("reader", old)
        val writer = Copy("writer", changed)
        val ro = ProjectLink(tree, "copy", ProjectRules.digest(old), false, ProjectDiff.index(old))
        val rw = ro.copy(allowWrite = true)
        val store = links()
        store.withGrant(tree, read) { store.set(reader, ro) }
        store.withGrant(tree, read or write) { store.set(writer, rw) }
        val reopened = links()
        reopened.checkAccess(reader, ro)
        assertThrows(ProjectProblem::class.java) { reopened.checkAccess(reader, ro, write = true) }
        reopened.writeBack(writer, rw, "backup-ok", old, changed, safTree())
        assertEquals("two", File(backingRoot, "notes.md").readText())
        assertEquals(rw.revision(changed), links().get(writer))
        assertEquals(null, reopened.pending(writer))
        assertEquals(ro, reopened.get(reader))
        reopened.deleted(writer.bindingKey)
        reopened.checkAccess(reader, ro)
        assertFalse(app.contentResolver.persistedUriPermissions.single { it.uri == tree }.isWritePermission)
        app.contentResolver.releasePersistableUriPermission(tree, read)
        assertThrows(PhoneDocuments.AccessDenied::class.java) { reopened.checkAccess(reader, ro) }
        reopened.set(reader, null)
    }

    @Test fun phoneChangedBeforeFirstWriteDoesNotClaimAnInterruptedWrite() {
        val phone = File(backingRoot, "notes.md").apply { writeText("original") }
        val old = safTree().snapshot()
        val edited = mapOf("notes.md" to "new".toByteArray())
        val target = Copy("changed", edited)
        val link = ProjectLink(tree, "copy", ProjectRules.digest(old), true, ProjectDiff.index(old))
        val store = links()
        store.withGrant(tree, read or write) { store.set(target, link) }
        phone.writeText("later")
        assertThrows(ProjectProblem::class.java) {
            store.writeBack(target, link, "backup-race", old, edited, safTree())
        }
        assertEquals(null, store.pending(target))
        assertEquals("later", phone.readText())
    }

    @Test fun shrinkFirstStillRechecksGrowingFileImmediatelyBeforeOverwrite() {
        val growing = File(backingRoot, "a").apply { writeText("old") }
        val shrinking = File(backingRoot, "z").apply { writeText("long") }
        val expected = ProjectRules.digest(safTree().snapshot())
        val desired = mapOf("a" to "longer".toByteArray(), "z" to "s".toByteArray())
        assertThrows(ProjectProblem::class.java) {
            safTree().update(expected, desired, beforeFile = {
                if (shrinking.readText() == "s") growing.writeText("new")
            })
        }
        assertEquals("new", growing.readText())
        assertEquals("s", shrinking.readText())
    }

    @Test fun interruptedFullProjectCanBeInspectedAt111BytesOverImportLimit() {
        val full = ByteArray(ProjectRules.EACH)
        val last = File(backingRoot, "z")
        last.writeBytes(full)
        File(backingRoot, "y").writeBytes(full)
        File(backingRoot, "x").createNewFile()
        val old = safTree().snapshot()
        val desired = old.toMutableMap()
        desired["z"] = full.copyOf(full.size - 111)
        repeat(189) { desired["a$it"] = ByteArray(if (it == 0) 111 else 0) }
        val target = Copy("full", desired)
        val link = ProjectLink(tree, "copy", ProjectRules.digest(old), true, ProjectDiff.index(old))
        val store = links()
        store.withGrant(tree, read or write) { store.set(target, link) }
        failWriteOnName = "a0"
        assertThrows(IOException::class.java) {
            store.writeBack(target, link, "backup-full", old, desired, safTree())
        }
        val firstLength = last.length()
        // Reconstruct the old writer's interrupted state, even after ordering changes.
        last.writeBytes(full)
        repeat(29) { File(backingRoot, "a$it").writeBytes(desired["a$it"]!!) }
        assertThrows(PhoneDocuments.TooLarge::class.java) { safTree().snapshot() }
        val reopened = links()
        val pending = requireNotNull(reopened.pending(target))
        assertTrue(reopened.inspect(target, pending, safTree()).contains("已有 29 项"))
        unknownLength = true
        assertTrue(reopened.inspect(target, pending, safTree()).contains("已有 29 项"))
        File(backingRoot, "a1").writeBytes(full)
        File(backingRoot, "a2").writeBytes(full)
        assertThrows(PhoneDocuments.TooLarge::class.java) { reopened.inspect(target, pending, safTree()) }
        assertEquals(3, reopened.recoveryFiles(target, pending, pending.backup).size)
        assertEquals(192, reopened.recoveryFiles(target, pending, pending.staged!!).size)
        assertEquals(full.size - 111L, firstLength)
    }

    @Test fun partialWriteReopensBothVersionsAndRechecksPickerSourceBeforeExport() {
        val phone = File(backingRoot, "notes.md").apply { writeText("original") }
        val old = safTree().snapshot()
        val edited = mapOf("notes.md" to "updated text".toByteArray())
        val target = Copy("interrupted", edited)
        val link = ProjectLink(tree, "copy", ProjectRules.digest(old), true, ProjectDiff.index(old))
        val store = links()
        store.withGrant(tree, read or write) { store.set(target, link) }
        interruptWriteAfterBytes = 7
        assertThrows(IOException::class.java) { store.writeBack(target, link, "backup-part", old, edited, safTree()) }
        interruptWriteAfterBytes = null
        val reopened = links()
        val pending = requireNotNull(reopened.pending(target))
        assertTrue(reopened.inspect(target, pending, safTree()).contains("notes.md"))
        val summary = requireNotNull(reopened.recent(target.bindingKey))
        assertTrue(summary.pendingWriteback)
        assertEquals("pending", summary.state)
        assertThrows(ProjectProblem::class.java) { reopened.resolve(target.bindingKey) }
        assertThrows(ProjectProblem::class.java) { reopened.set(target, null) }
        assertThrows(ProjectProblem::class.java) { reopened.remember(target, "template", emptyMap()) }
        volume = "another"
        assertThrows(ProjectProblem::class.java) { reopened.recoveryFiles(target, pending, pending.backup) }
        assertThrows(ProjectProblem::class.java) { reopened.acknowledge(target, pending) }
        volume = "original"
        val plan = ProjectExport(store.location(target), pending.backup, "out", link.digest, pending)
        val save = ProjectExport(store.location(target), requireNotNull(pending.staged), "result", pending.expected, pending)
        app.contentResolver.releasePersistableUriPermission(tree, read or write)
        reopened.set(target, null)
        assertEquals(pending, store.pending(target))
        assertThrows(ProjectProblem::class.java) { reopened.checkDestination(target, plan, tree) }
        assertEquals("pending", reopened.recent(target.bindingKey)?.state)
        target.copies["copy"] = emptyMap()
        assertEquals(pending.expected, ProjectRules.digest(reopened.exportFiles(target, save) { error("revoked") }))
        val verified = reopened.exportFiles(target, plan) { error("revoked") }
        assertEquals(link.digest, ProjectRules.digest(verified))
        safTree().export(plan.destination, verified)
        assertEquals("original", File(backingRoot, "out/notes.md").readText())
        assertEquals("PARTIAL", phone.readText())
        target.copies[pending.backup] = edited
        assertThrows(ProjectProblem::class.java) { reopened.exportFiles(target, plan) { emptyMap() } }
        reopened.acknowledge(target, pending)
        assertThrows(ProjectProblem::class.java) { reopened.exportFiles(target, save) { emptyMap() } }
    }

    @Test fun conflictPickerRejectsEitherStaleSnapshotAndSessionSwitch() {
        val base = mapOf("file" to "base".toByteArray())
        val linux = mapOf("file" to "linux".toByteArray())
        val phone = mapOf("file" to "phone".toByteArray())
        val target = Copy("picker", linux)
        val link = ProjectLink(tree, "copy", ProjectRules.digest(base), false, ProjectDiff.index(base))
        val store = links()
        store.withGrant(tree, read) { store.set(target, link) }
        val plan = ProjectExport(store.location(target), "copy", "new", ProjectRules.digest(linux), null, link, ProjectRules.digest(phone), true)
        val combined = store.exportFiles(target, plan) { phone }
        assertArrayEquals(phone["file"], combined["file"])
        assertArrayEquals(linux["file"], combined["file.linux"])
        assertThrows(ProjectProblem::class.java) { store.exportFiles(target, plan) { base } }
        target.copies["copy"] = base
        assertThrows(ProjectProblem::class.java) { store.exportFiles(target, plan) { phone } }
        target.copies["copy"] = linux
        target.active = false
        assertThrows(ProjectProblem::class.java) { store.exportFiles(target, plan) { phone } }
    }

    @Test fun providerCountsActualBytesWhenAllLengthsAreUnknown() {
        unknownLength = true
        val a = File(backingRoot, "a")
        val b = File(backingRoot, "b")
        val c = File(backingRoot, "c")
        val limit = ByteArray(ProjectRules.EACH) { (it * 17).toByte() }
        a.writeBytes(limit)
        b.writeBytes(limit)
        c.writeBytes(byteArrayOf())
        val exact = safTree().snapshot()
        assertArrayEquals(limit, exact["a"])
        assertArrayEquals(limit, exact["b"])
        assertArrayEquals(byteArrayOf(), exact["c"])
        c.appendBytes(byteArrayOf(42))
        assertThrows(PhoneDocuments.TooLarge::class.java) { safTree().snapshot() }
        a.appendBytes(byteArrayOf(42))
        assertThrows(PhoneDocuments.TooLarge::class.java) { safTree().snapshot() }
        assertEquals(ProjectRules.EACH + 1L, a.length())
    }

    @Test fun providerRefusesThe193rdItemEvenIfAllAreEmpty() {
        repeat(ProjectRules.COUNT) { File(backingRoot, "file$it").createNewFile() }
        assertEquals(ProjectRules.COUNT, safTree().snapshot().size)
        File(backingRoot, "extra").createNewFile()
        val report = safTree().preflight()
        assertFalse(report.allowed)
        assertEquals(193, report.files)
        assertThrows(ProjectProblem::class.java) { safTree().snapshot() }
    }

    @Test fun interruptedAfterOneRealBlockKeepsTheOriginalAndTheRequestedBytes() {
        val doc = File(backingRoot, "notes.md").apply { writeText("old") }
        val old = safTree().snapshot()
        val replacement = ByteArray(ProjectRules.EACH) { (it * 19).toByte() }
        val edited = mapOf("notes.md" to replacement)
        val target = Copy("block", edited)
        val link = ProjectLink(tree, "copy", ProjectRules.digest(old), true, ProjectDiff.index(old))
        val store = links()
        store.withGrant(tree, read or write) { store.set(target, link) }
        val interrupt = safTree { if (doc.length() == 65536L) throw IOException("interrupted between blocks") }
        assertThrows(IOException::class.java) { store.writeBack(target, link, "backup-block", old, edited, interrupt) }
        assertEquals(65536L, doc.length())
        assertArrayEquals(replacement.copyOf(65536), doc.readBytes())
        val reopened = links()
        val record = requireNotNull(reopened.pending(target))
        assertArrayEquals("old".toByteArray(), reopened.recoveryFiles(target, record, record.backup)["notes.md"])
        assertArrayEquals(replacement, reopened.recoveryFiles(target, record, record.staged!!)["notes.md"])
        assertTrue(reopened.inspect(target, record, safTree()).contains("notes.md"))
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
