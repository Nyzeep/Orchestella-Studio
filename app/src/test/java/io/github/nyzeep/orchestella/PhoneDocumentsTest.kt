package io.github.nyzeep.orchestella

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.net.Uri
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.fakes.BaseCursor

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
class PhoneDocumentsTest {
    @Test
    fun onlyShellSafeLeavesSurviveProviderMetadata() {
        assertEquals("log_23.1-bin.csv", PhoneDocuments.safeName("log_23.1-bin.csv"))
        val fallback = Regex("import-[a-f0-9-]+\\.[a-zA-Z0-9]{1,10}")
        for (value in listOf(null, "", "-f", ".profile", "..", "a..b", "file.", "a/b", "a\\b", "\u202efoo",
            "\u0000", "a".repeat(61), "a;echo", "x\nfoo", "x.\$(id)")) {
            assertTrue(PhoneDocuments.safeName(value).matches(fallback))
        }
        assertTrue(PhoneDocuments.safeName("项目清单.txt").endsWith(".txt"))
    }

    @Test
    fun byteBudgetIsEnforcedOnTheStreamIncludingAnExtraByte() {
        val bytes = ByteArray(8192) { it.toByte() }
        assertArrayEquals(bytes, PhoneDocuments.boundedBytes(bytes.inputStream(), bytes.size))
        assertArrayEquals(byteArrayOf(), PhoneDocuments.boundedBytes(byteArrayOf().inputStream(), 1))
        val tooLarge = ByteArrayInputStream(bytes)
        assertThrows(PhoneDocuments.TooLarge::class.java) { PhoneDocuments.boundedBytes(tooLarge, 256) }
        assertEquals(bytes.size - 257, tooLarge.available())
        val stalled = object : InputStream() {
            override fun read() = -1
            override fun read(b: ByteArray, off: Int, len: Int) = 0
        }
        assertThrows(IOException::class.java) { PhoneDocuments.boundedBytes(stalled, 10) }
    }

    @Test
    fun streamMustMatchAnyKnownLength() {
        val bytes = byteArrayOf(4, 2, 0)
        for (declared in listOf(0L, 2L, 4L)) {
            assertThrows(PhoneDocuments.Incomplete::class.java) {
                PhoneDocuments.boundedBytes(bytes.inputStream(), 10, declared)
            }
        }
        assertArrayEquals(bytes, PhoneDocuments.boundedBytes(bytes.inputStream(), 10, 3))
    }

    @Test
    fun validatesDirectionAndUsesOnlyThePickedContentStream() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val picked = Uri.parse("content://test.documents/document/123")
        var grant = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val context = object : ContextWrapper(app) {
            override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, flags: Int): Int =
                if (uri == picked && flags == grant) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        }
        val data = byteArrayOf(0, 10, -1, 127, 0)
        val output = ByteArrayOutputStream()
        shadowOf(app.contentResolver).registerInputStream(picked, data.inputStream())
        shadowOf(app.contentResolver).registerOutputStream(picked, output)
        assertThrows(IOException::class.java) { PhoneDocuments.read(context, Uri.parse("file:///tmp/other"), 5) }
        assertThrows(PhoneDocuments.AccessDenied::class.java) { PhoneDocuments.write(context, picked, data) }
        assertArrayEquals(data, PhoneDocuments.read(context, picked, 5).data)
        grant = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        assertThrows(PhoneDocuments.AccessDenied::class.java) { PhoneDocuments.read(context, picked, 5) }
        fun metadata(length: Long) = object : BaseCursor() {
            override fun close() = Unit
            override fun moveToFirst() = true
            override fun getColumnIndex(name: String) = if (name == OpenableColumns.SIZE) 1 else 0
            override fun getString(column: Int) = "result.bin"
            override fun isNull(column: Int) = false
            override fun getLong(column: Int) = length
        }
        shadowOf(app.contentResolver).setCursor(picked, metadata(10))
        assertThrows(PhoneDocuments.Occupied::class.java) { PhoneDocuments.write(context, picked, data) }
        assertEquals(0, output.size())
        shadowOf(app.contentResolver).setCursor(picked, metadata(0))
        PhoneDocuments.write(context, picked, data)
        assertArrayEquals(data, output.toByteArray())
    }

    @Test
    fun compositeUsbDevicesAreCountedOnceWithoutClaimingAMount() {
        val status = PhoneDocuments.usbSummary(
            listOf(
                setOf(0, UsbConstants.USB_CLASS_HID, UsbConstants.USB_CLASS_MASS_STORAGE),
                setOf(UsbConstants.USB_CLASS_MASS_STORAGE),
                setOf(UsbConstants.USB_CLASS_CDC_DATA), setOf(255),
            ),
        )
        assertEquals("存储设备 × 2\n通信设备 × 1\n其他设备 × 1", status)
        assertTrue(PhoneDocuments.usbSummary(emptyList()).contains("没有检测到"))
    }
}
