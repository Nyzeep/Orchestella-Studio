package io.github.nyzeep.orchestella

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Process
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import io.github.nyzeep.orchestella.ui.design.components.OeDialogAction
import io.github.nyzeep.orchestella.ui.design.components.OeDialogHost
import io.github.nyzeep.orchestella.ui.design.components.OeDialogSpec
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One user-selected document per transfer. A picked URI is never a Linux path. */
object PhoneDocuments {
    class Document(@JvmField val name: String, @JvmField val data: ByteArray)
    class TooLarge : IOException("文件超过大小上限")
    class AccessDenied : IOException("请重新选择文件并授权访问")

    @JvmStatic
    fun show(activity: ComponentActivity, detail: String, onImport: Runnable, onExport: Runnable) {
        OeDialogHost.attach(activity).show(
            OeDialogSpec(
                title = "文件交换",
                message = detail,
                items = listOf("从手机或 U 盘导入", "导出到手机或 U 盘", "查看 USB 设备"),
                onItemSelected = { index ->
                    when (index) {
                        0 -> onImport.run()
                        1 -> onExport.run()
                        2 -> usbDevices(activity) { show(activity, detail, onImport, onExport) }
                    }
                },
                modal = true,
            ),
        )
    }

    // Enumerate only on request. Never open an interface or read a serial number.
    private fun usbDevices(activity: ComponentActivity, back: () -> Unit) {
        activity.lifecycleScope.launch {
            val status = withContext(Dispatchers.IO) {
                try {
                    val usb = activity.getSystemService(UsbManager::class.java)
                    if (usb == null || !activity.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)) {
                        "这台设备未提供 USB 主机功能。仍可用系统文件选择器交换文件。"
                    } else {
                        usbSummary(usb.deviceList.values.map { device ->
                            val classes = mutableSetOf(device.deviceClass)
                            for (i in 0 until device.interfaceCount) classes.add(device.getInterface(i).interfaceClass)
                            classes
                        })
                    }
                } catch (_: RuntimeException) {
                    "系统暂时无法读取 USB 设备列表，请重新连接后刷新。"
                }
            }
            if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
            OeDialogHost.attach(activity).show(
                OeDialogSpec(
                    title = "USB 设备",
                    message = status + "\n\n已挂载的 U 盘可在系统文件选择器中打开。这里仅识别设备，不会把 USB 控制权交给 Linux。",
                    positive = OeDialogAction("刷新") { usbDevices(activity, back) },
                    negative = OeDialogAction("返回") { back() },
                    modal = true,
                ),
            )
        }
    }

    internal fun usbSummary(devices: List<Set<Int>>): String {
        if (devices.isEmpty()) return "没有检测到 USB 外设。请用支持数据传输的转接线连接设备，再点刷新。"
        val types = devices.map { classes ->
            when {
                UsbConstants.USB_CLASS_MASS_STORAGE in classes -> "存储设备"
                UsbConstants.USB_CLASS_HID in classes -> "输入设备"
                UsbConstants.USB_CLASS_VIDEO in classes -> "视频设备"
                UsbConstants.USB_CLASS_AUDIO in classes -> "音频设备"
                UsbConstants.USB_CLASS_COMM in classes || UsbConstants.USB_CLASS_CDC_DATA in classes -> "通信设备"
                else -> "其他设备"
            }
        }
        return types.groupingBy { it }.eachCount().entries.joinToString("\n") { (type, count) -> "$type × $count" }
    }

    @JvmStatic
    @Throws(IOException::class)
    fun read(context: Context, uri: Uri, limit: Int): Document = fromProvider {
        val resolver = grantedResolver(context, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val column = OpenableColumns.DISPLAY_NAME
        val label = try {
            resolver.query(uri, arrayOf(column), null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(column)
                if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
            }
        } catch (_: RuntimeException) {
            null // A provider can serve the file without offering metadata.
        }
        val stream = resolver.openInputStream(uri) ?: throw IOException("无法读取文件")
        Document(safeName(label), stream.use { boundedBytes(it, limit) })
    }

    @JvmStatic
    @Throws(IOException::class)
    fun write(context: Context, uri: Uri, data: ByteArray) = fromProvider {
        val resolver = grantedResolver(context, uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        val stream = resolver.openOutputStream(uri, "wt") ?: throw IOException("无法写入文件")
        stream.use { it.write(data) }
    }

    private fun grantedResolver(context: Context, uri: Uri, mode: Int): ContentResolver {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrEmpty() ||
            context.checkUriPermission(uri, Process.myPid(), Process.myUid(), mode) != PackageManager.PERMISSION_GRANTED
        ) throw AccessDenied()
        return context.contentResolver
    }

    private inline fun <T> fromProvider(block: () -> T): T = try {
        block()
    } catch (_: SecurityException) {
        throw AccessDenied()
    } catch (_: RuntimeException) {
        throw IOException("文件服务不可用，请重新选择文件")
    }

    // Provider metadata is untrusted. Preserve simple leaf names, never paths.
    private val leaf = Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,59}")
    private val suffix = Regex("[a-zA-Z0-9]{1,10}")

    internal fun safeName(label: String?): String {
        if (label != null && leaf.matches(label) && ".." !in label && !label.endsWith('.')) return label
        val extension = label?.substringAfterLast('.', "")?.takeIf { suffix.matches(it) } ?: "bin"
        return "import-" + UUID.randomUUID().toString().take(12) + "." + extension
    }

    internal fun boundedBytes(input: InputStream, limit: Int): ByteArray {
        require(limit in 1..(16 * 1024 * 1024))
        val buffer = ByteArray(8192)
        val output = ByteArrayOutputStream()
        while (true) {
            if (Thread.currentThread().isInterrupted) throw IOException("操作已取消")
            val remaining = limit - output.size()
            val size = input.read(buffer, 0, minOf(buffer.size, remaining + 1))
            if (size == -1) return output.toByteArray()
            if (size == 0) throw IOException("读取中断，请重试")
            if (size > remaining) throw TooLarge()
            output.write(buffer, 0, size)
        }
    }
}
