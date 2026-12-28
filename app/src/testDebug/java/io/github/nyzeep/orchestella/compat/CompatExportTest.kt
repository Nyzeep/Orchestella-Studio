// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.compat

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.PhoneDocuments
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.Random
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
class CompatExportTest {
    @get:Rule val tmp = TemporaryFolder()
    private val uri = Uri.parse("content://lite.test/document/1")
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private var read = true
    private var write = true
    private val host = object : ContextWrapper(app) {
        override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, flags: Int): Int {
            val ok = when (flags) {
                Intent.FLAG_GRANT_READ_URI_PERMISSION -> read
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION -> write
                else -> false
            }
            return if (ok) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        }
    }
    private lateinit var file: File
    private var size: Long? = 0
    private var displayName = "out.html"
    private val modes = mutableListOf<String>()
    private var onRead: () -> Unit = {}
    private var onOpen: () -> Unit = {}

    @Before fun setup() {
        file = tmp.newFile()
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "text/html"
            override fun insert(uri: Uri, values: ContentValues?) = error("unexpected")
            override fun delete(uri: Uri, where: String?, args: Array<out String>?) = error("unexpected")
            override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<out String>?) =
                error("unexpected")
            override fun query(uri: Uri, cols: Array<out String>?, where: String?,
                               args: Array<out String>?, order: String?) =
                MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
                    addRow(arrayOf<Any?>(displayName, size))
                }
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                modes.add(mode)
                if (mode == "r") onRead() else onOpen()
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
            }
        }
        provider.attachInfo(app, ProviderInfo().apply { authority = "lite.test" })
        ShadowContentResolver.registerProviderInternal("lite.test", provider)
    }

    private val both = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private fun save(bytes: ByteArray = "ok".toByteArray(), flags: Int = both, current: () -> Boolean = { true }) =
        CompatExport.document(PhoneDocuments.Document("out.html", bytes)).use { it.save(host, uri, flags, current) }

    @Test fun oldGrantCannotSupplyFlagsMissingFromThisPickerResult() {
        for (flags in listOf(0, Intent.FLAG_GRANT_READ_URI_PERMISSION, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)) {
            assertNotEquals("已保存并核验", save(flags = flags).title)
        }
        assertTrue(modes.isEmpty())
    }

    @Test fun aSecondSessionCannotOpenTheSameEmptyDocumentDuringTransfer() {
        onOpen = {
            onOpen = {}
            assertEquals("文件正在保存", save().title)
        }
        assertEquals("已保存并核验", save().title)
        assertEquals(listOf("rw", "r"), modes)
        size = file.length()
        assertEquals("未覆盖文件", save().title)
    }

    @Test fun reportsProviderNameOnlyAfterExactReadback() {
        val bytes = ByteArray(65537) { it.toByte() }
        onRead = {
            assertArrayEquals(bytes, file.readBytes())
            displayName = "报告 (1).html"
        }
        val receipt = save(bytes)
        assertEquals("已保存并核验", receipt.title)
        assertTrue(receipt.text.contains("报告 (1).html"))
        assertTrue(receipt.text.contains("保存名称与建议名称不同"))
        assertTrue(receipt.text.contains("SHA-256"))
        assertEquals(listOf("rw", "r"), modes)
    }

    @Test fun htmlMimeIsConsistentAndOtherFilesStayOpaque() {
        for (name in listOf("报告.html", "报告.HTML", "报告.html.bin")) {
            CompatExport.document(PhoneDocuments.Document(name, byteArrayOf())).use {
                assertEquals(if (name.endsWith(".bin")) "application/octet-stream" else "text/html", it.mime)
                assertEquals(name, it.name)
            }
        }
    }

    @Test fun partialWriteFailuresPreserveSourceAndRequireANewEmptyDestination() {
        val bytes = ByteArray(3 * CompatStreamRequest.CHUNK_BYTES) { it.toByte() }
        for (fault in listOf("space", "revoked", "provider")) {
            file = tmp.newFile()
            modes.clear()
            val failed = save(bytes) {
                if (file.length() > 0) when (fault) {
                    "space" -> throw IOException(ErrnoException("write", OsConstants.ENOSPC))
                    "revoked" -> write = false
                    else -> throw IOException("disconnected")
                }
                true
            }
            assertEquals(if (fault == "space") "保存空间不足" else "保存未完成", failed.title)
            assertTrue(failed.text.contains("工作区结果已保留"))
            assertEquals(listOf("rw"), modes)
            val partial = file
            write = true
            assertEquals(CompatStreamRequest.CHUNK_BYTES.toLong(), partial.length())
            assertEquals("未覆盖文件", save(bytes).title)
            file = tmp.newFile()
            assertEquals("已保存并核验", save(bytes).title)
            assertArrayEquals(bytes, file.readBytes())
            assertEquals(CompatStreamRequest.CHUNK_BYTES.toLong(), partial.length())
        }
    }

    // Dedicated disk exercise. No change to the interactive broker's 4 MiB cap.
    // Run 128 MiB first. Select 1024 only after the failure cases and small tier pass.
    @Test fun streamedSnapshotReopensAndChecksEveryByte() {
        val mib = System.getenv("ORCHESTELLA_STREAM_MIB")?.toInt() ?: 1
        require(mib in setOf(1, 128, 1024))
        val length = mib.toLong() shl 20
        val source = tmp.newFile()
        val expected = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        val random = Random(214)
        source.outputStream().buffered().use { stream ->
            repeat(mib * 16) {
                random.nextBytes(buffer)
                stream.write(buffer)
                expected.update(buffer)
            }
        }
        assertEquals(length, source.length())
        val runtime = Runtime.getRuntime()
        fun used() = runtime.totalMemory() - runtime.freeMemory()
        var reopen = 0L
        onRead = {
            reopen = System.nanoTime()
            assertEquals(length, file.length())
        }
        val baseline = used()
        var peak = baseline
        var checks = 0
        val start = System.nanoTime()
        val progress = mutableMapOf<Boolean, Long>()
        val receipt = CompatExport.html("${CompatFiles.HOME}/synthetic.html", source.inputStream(), length) { writing, n ->
            assertTrue(n > (progress[writing] ?: -1L))
            progress[writing] = n
        }.use { export ->
            export.save(host, uri, both) {
                checks++
                peak = maxOf(peak, used())
                true
            }
        }
        val end = System.nanoTime()
        assertEquals(mapOf(true to length, false to length), progress)
        assertEquals("已保存并核验", receipt.title)
        assertEquals(listOf("rw", "r"), modes)
        assertTrue(start < reopen && reopen < end)
        assertTrue(checks >= 4 * length / buffer.size)
        val actual = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                actual.update(buffer, 0, n)
            }
        }
        val sha = actual.digest()
        assertArrayEquals(expected.digest(), sha)
        val hex = sha.joinToString("") { "%02x".format(it) }
        println(String.format(Locale.ROOT,
            "STREAM_OK bytes=%d chunk=%d checks=%d write_MiB_s=%.2f reopen_MiB_s=%.2f " +
                "sampled_heap_baseline=%d sampled_heap_peak=%d sha256=%s",
            length, buffer.size, checks, mib * 1e9 / (reopen - start), mib * 1e9 / (end - reopen),
            baseline, peak, hex))
    }

    @Test fun aLaterReplacementCannotChangeTheConversionBeingSaved() {
        val dir = tmp.newFolder()
        val spool = CompatChunkedStream.reserve(dir)
        val bytes = ByteArray(4 * 1024 * 1024) { it.toByte() }
        java.nio.channels.Channels.newOutputStream(spool).write(bytes)
        val stream = java.nio.channels.Channels.newInputStream(spool.position(0))
        CompatExport.html("${CompatFiles.HOME}/page.html", stream, bytes.size.toLong()).use {
            // An unlinked file stays readable via its open descriptor on Android/Linux.
            // Windows may keep the name reserved until the descriptor is closed.
            if (File.separatorChar == '/') {
                assertTrue(dir.listFiles()!!.isEmpty())
                File(dir, "replacement").writeText("replacement")
            }
            assertEquals("已保存并核验", it.save(host, uri, both) { true }.title)
            assertArrayEquals(bytes, file.readBytes())
        }
    }

    @Test fun aTreeOrFileUriNeverReachesTheProvider() {
        for (bad in listOf("file:///tmp/out", "content://lite.test/tree/1/document/2",
            "content://lite.test/document/1?other=2")) {
            CompatExport.document(PhoneDocuments.Document("out", byteArrayOf(1))).use {
                assertEquals("保存位置无效", it.save(host, Uri.parse(bad), both) { true }.title)
            }
        }
        assertTrue(modes.isEmpty())
        assertEquals(0L, file.length())
    }

    @Test fun lateRevocationSuppressesSuccessEvenIfTheReadHasStarted() {
        onRead = { read = false }
        assertEquals("已写入，未能核验", save().title)
        assertEquals("ok", file.readText())
        assertEquals(listOf("rw", "r"), modes)
    }

    @Test fun disconnectBetweenChunksStopsBeforeTheNextWrite() {
        val receipt = save(ByteArray(65537)) { file.length() == 0L }
        assertEquals("保存未完成", receipt.title)
        assertEquals(65536L, file.length())
        assertEquals(listOf("rw"), modes)
    }

    @Test fun rejectsUnknownSizeAndExistingBytesEvenIfMetadataLies() {
        file.writeText("original")
        for (reported in listOf(null, -1L, 8L, 0L)) {
            size = reported
            assertNotEquals("已保存并核验", save().title)
            assertEquals("original", file.readText())
        }
        assertEquals(listOf("rw"), modes)
    }

    @Test fun lostOrStaleGrantsCannotStartOrResumeWrites() {
        read = false
        assertNotEquals("已保存并核验", save().title)
        read = true
        assertNotEquals("已保存并核验", save { false }.title)
        assertTrue(modes.isEmpty())
        onOpen = { write = false }
        assertNotEquals("已保存并核验", save().title)
        assertEquals(0L, file.length())
    }

    @Test fun shortCorruptLongAndUnreadableResultsAreNeverConfirmedOrRetried() {
        for (changed in listOf("o", "xx", "ok!", null)) {
            file.writeBytes(byteArrayOf())
            modes.clear()
            onRead = { if (changed == null) throw IOException() else file.writeText(changed) }
            assertEquals("已写入，未能核验", save().title)
            assertEquals(listOf("rw", "r"), modes)
        }
    }

    @Test fun chineseAndSpaceNamesAutoRenameWithoutOverwritingAndVerifySha256AfterReopen() {
        val original = tmp.newFile("报告.html").apply { writeText("ORIGINAL_KEEP") }
        val originalBytes = original.readBytes()
        val payload = "<!doctype html><title>中文 报告</title><p>内容 123</p>".toByteArray(Charsets.UTF_8)
        val expectedSha = java.security.MessageDigest.getInstance("SHA-256").digest(payload)
        displayName = "中文 报告 (1).html"
        size = 0L
        val receipt = CompatExport.document(PhoneDocuments.Document("中文 报告.html", payload)).use {
            it.save(host, uri, both) { true }
        }
        assertEquals("已保存并核验", receipt.title)
        assertTrue(receipt.text.contains("中文 报告 (1).html"))
        assertTrue(receipt.text.contains("${payload.size} 字节"))
        assertArrayEquals(originalBytes, original.readBytes())
        // Reopen independently from disk after save() closed both descriptors.
        val reopenedSha = file.inputStream().use { java.security.MessageDigest.getInstance("SHA-256").digest(it.readBytes()) }
        assertArrayEquals(expectedSha, reopenedSha)
        assertArrayEquals(payload, file.readBytes())
        // Unsafe provider labels must fall back to a neutral label.
        for (unsafe in listOf("../bad.html", "a\\b.html", "bad\u0000.html", "x".repeat(256))) {
            file.writeBytes(byteArrayOf())
            displayName = unsafe
            size = 0L
            val fallback = save(payload)
            assertEquals("已保存并核验", fallback.title)
            assertTrue(fallback.text.startsWith("所选文件\n"))
        }
    }

    @Test fun zeroByteAndFourMiBExportsMatchSha256AfterIndependentReopen() {
        for (payload in listOf(byteArrayOf(), ByteArray(CompatStreamRequest.MAX_BYTES) { (it * 31).toByte() })) {
            file.writeBytes(byteArrayOf())
            modes.clear()
            size = 0L
            displayName = "边界 校验.html"
            val expectedSha = java.security.MessageDigest.getInstance("SHA-256").digest(payload)
            val receipt = save(payload)
            assertEquals("已保存并核验", receipt.title)
            assertEquals(listOf("rw", "r"), modes)
            val reopenedSha = file.inputStream().use {
                java.security.MessageDigest.getInstance("SHA-256").digest(it.readBytes())
            }
            assertArrayEquals(expectedSha, reopenedSha)
        }
    }

    @Test fun revocationDuringMultiChunkWriteStopsAndReleasesLock() {
        val payload = ByteArray(131073) { it.toByte() }
        // Revoke write permission once the first 64 KiB chunk hits the backing file.
        val dynamic = object : ContextWrapper(app) {
            override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, flags: Int): Int {
                if (flags == Intent.FLAG_GRANT_WRITE_URI_PERMISSION && file.length() >= 65536L) {
                    write = false
                }
                val ok = when (flags) {
                    Intent.FLAG_GRANT_READ_URI_PERMISSION -> read
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION -> write
                    else -> false
                }
                return if (ok) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
            }
        }
        val receipt = CompatExport.document(PhoneDocuments.Document("分段.html", payload)).use {
            it.save(dynamic, uri, both) { true }
        }
        assertEquals("保存未完成", receipt.title)
        assertTrue(file.length() < payload.size.toLong())
        // Lock must be released so a subsequent valid empty document save succeeds.
        write = true
        file.writeBytes(byteArrayOf())
        size = 0L
        assertEquals("已保存并核验", save("retry".toByteArray()).title)
    }

    @Test fun providerDisconnectOnOpenWriteAndReadbackNeverCrashesOrLeaksLock() {
        onOpen = { throw IOException("provider died") }
        assertEquals("无法确认保存位置", save("abc".toByteArray()).title)
        assertEquals(0L, file.length())
        onOpen = {}
        onRead = { throw SecurityException("provider revoked") }
        assertEquals("已写入，未能核验", save("abc".toByteArray()).title)
        // Lock released for retry on a fresh empty file.
        onRead = {}
        file.writeBytes(byteArrayOf())
        size = 0L
        assertEquals("已保存并核验", save("ok".toByteArray()).title)
    }

    @Test fun cancelBeforeOpenAndOverLimitInputNeverTouchProvider() {
        val spool = tmp.newFile("未保存 中文.html").apply { writeText("keep") }
        CompatExport.html("${CompatFiles.HOME}/未保存 中文.html", spool.inputStream(), 4L).use {
            assertEquals("保存授权已失效", it.save(host, uri, both) { false }.title)
        }
        assertTrue(modes.isEmpty())
        assertEquals(0L, file.length())
        // 4 MiB + 1 byte is rejected before any provider call or workspace write.
        val over = ByteArray(CompatStreamRequest.MAX_BYTES + 1)
        assertThrows(PhoneDocuments.TooLarge::class.java) {
            PhoneDocuments.boundedBytes(over.inputStream(), CompatStreamRequest.MAX_BYTES)
        }
        val rejected = CompatChunkedStream.writeFrom(
            java.io.DataInputStream(byteArrayOf().inputStream()),
            java.io.DataOutputStream(java.io.ByteArrayOutputStream()),
            "${CompatFiles.HOME}/over.html",
            over.size.toLong(),
            over.inputStream(),
        )
        assertEquals(CompatFiles.TOO_LARGE, rejected.exitCode)
        assertTrue(modes.isEmpty())
    }
}
