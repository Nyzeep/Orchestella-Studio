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
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.PhoneDocuments
import java.io.File
import java.io.IOException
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
                    addRow(arrayOf(displayName, size))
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
        assertEquals(listOf("rw", "r"), modes)
    }

    @Test fun aLaterReplacementCannotChangeTheConversionBeingSaved() {
        val spool = tmp.newFile()
        val bytes = ByteArray(4 * 1024 * 1024) { it.toByte() }
        spool.writeBytes(bytes)
        CompatExport.html("${CompatFiles.HOME}/page.html", spool, bytes.size.toLong()).use {
            // An unlinked file stays readable via its open descriptor on Android/Linux.
            // Windows may keep the name reserved until the descriptor is closed.
            if (File.separatorChar == '/') {
                assertFalse(spool.exists())
                spool.writeText("replacement")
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
}
