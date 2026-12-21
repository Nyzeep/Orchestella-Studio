package io.github.nyzeep.orchestella

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import io.github.nyzeep.orchestella.ui.design.components.OeDialogAction
import io.github.nyzeep.orchestella.ui.design.components.OeDialogHost
import io.github.nyzeep.orchestella.ui.design.components.OeDialogInput
import io.github.nyzeep.orchestella.ui.design.components.OeDialogSpec
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

/** USB belongs only to the foreground terminal. No exported receiver, network
 * listener or reusable permission token. Unplugging never reconnects a new device. */
internal class UsbWorkspace(private val activity: ComponentActivity) : DefaultLifecycleObserver {
    private val manager = activity.getSystemService(UsbManager::class.java)
    private val host = OeDialogHost.attach(activity)
    private var active: Connection? = null
    private var permission: BroadcastReceiver? = null
    private var ticket: PendingIntent? = null
    private var permissionLimit: Job? = null
    private var foregroundEpoch = 0L
    private val lifecycle get() = activity.lifecycle

    private class Connection(val target: ProjectTarget, val choice: UsbSerialPort.Candidate, val baud: Int) {
        val writes = ArrayBlockingQueue<ByteArray>(8)
        @Volatile var address: String? = null
        @Volatile var received = 0L
        @Volatile var sent = 0L
        @Volatile var last = SystemClock.elapsedRealtime()
        @Volatile var open = true
        var worker: Job? = null
        private var tail = byteArrayOf()
        @Synchronized fun capture(bytes: ByteArray) {
            if (bytes.isNotEmpty()) {
                val combined = tail + bytes
                tail = combined.copyOfRange(maxOf(0, combined.size - 4096), combined.size)
            }
        }
        @Synchronized fun copy() = tail.copyOf()
    }

    init { lifecycle.addObserver(this) }

    override fun onStop(owner: LifecycleOwner) {
        foregroundEpoch++
        releaseRequest()
        disconnect()
    }
    override fun onDestroy(owner: LifecycleOwner) { releaseRequest() }

    private fun disconnect() {
        val existing = active ?: return
        existing.open = false
        existing.worker?.cancel()
    }

    private fun releaseRequest() {
        permissionLimit?.cancel()
        permissionLimit = null
        ticket?.cancel()
        ticket = null
        permission?.let { activity.unregisterReceiver(it) }
        permission = null
    }

    fun show(target: ProjectTarget) {
        if (!target.current()) return
        val existing = active
        if (existing != null && !existing.open) return toast("正在释放串口，请稍后重试。")
        if (existing != null && existing.target.current() && existing.target.bindingKey == target.bindingKey) {
            return status(existing)
        }
        disconnect()
        if (permission != null) return toast("请先完成 USB 授权。")
        val usb = manager
        if (usb == null || !activity.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)) {
            return notice("手机不支持 USB 主机模式，仍可用系统文件选择器交换文件。")
        }
        activity.lifecycleScope.launch {
            val devices = try {
                runInterruptible(Dispatchers.IO) { usb.deviceList.values.toList() }
            } catch (_: RuntimeException) { return@launch notice("无法读取设备列表，请重新连接后重试。") }
            if (!target.current() || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
            val summary = PhoneDocuments.usbSummary(devices.map { device ->
                val types = mutableSetOf(device.deviceClass)
                for (i in 0 until device.interfaceCount) types.add(device.getInterface(i).interfaceClass)
                types
            })
            val options = devices.mapNotNull(UsbSerialPort::candidate).take(4)
            val hint = if (target.bindingKey == "lite") "在此收发串口数据，可将接收内容保存到轻量工作区。"
                else "通过独立通道连接到 Linux 伪终端，需要 Python 3。"
            host.show(OeDialogSpec("USB 设备与串口",
                "$summary\n\n支持 CDC ACM、CP210x，另可试用单口 CH340 和 FT232R。$hint 已挂载 U 盘可从项目目录访问。其他设备由 Android 管理。",
                items = options.mapIndexed { i, item -> "连接 ${item.driver.label}  ·  ${i + 1}" },
                onItemSelected = { rates(target, options[it]) },
                positive = OeDialogAction("刷新") { show(target) },
                negative = OeDialogAction("返回"), modal = true))
        }
    }

    private fun rates(target: ProjectTarget, choice: UsbSerialPort.Candidate) {
        host.show(OeDialogSpec("连接 ${choice.driver.label} 串口？",
            "仅在当前终端前台连接，离开即断开。串口参数为 8N1。打开控制线可能让开发板复位。请只连接可信设备。",
            items = SerialDriver.rates.map { "$it 波特" },
            onItemSelected = { request(Connection(target, choice, SerialDriver.rates[it])) },
            negative = OeDialogAction("取消"), modal = true))
    }

    private fun request(link: Connection) {
        val usb = manager ?: return
        if (!link.target.current() || active != null || permission != null) return
        val action = activity.packageName + ".USB_PERMISSION." + UUID.randomUUID()
        val epoch = foregroundEpoch
        val expires = SystemClock.elapsedRealtime() + 60_000
        try {
            if (usb.hasPermission(link.choice.device)) return start(link)
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (this !== permission || intent.action != action) return
                    releaseRequest()
                    activity.lifecycleScope.launch {
                        lifecycle.withResumed {
                            if (epoch != foregroundEpoch || SystemClock.elapsedRealtime() >= expires) return@withResumed
                            // An immutable PendingIntent needs no mutable broadcast extras.
                            if (link.target.current() && runCatching { link.choice.stillAttached(usb) }.getOrDefault(false)) {
                                start(link)
                            } else notice("未获授权、设备已拔出或会话已更换。没有建立连接。")
                        }
                    }
                }
            }
            ContextCompat.registerReceiver(activity, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
            permission = receiver
            val callback = PendingIntent.getBroadcast(activity, 0, Intent(action).setPackage(activity.packageName),
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE)
            ticket = callback
            permissionLimit = activity.lifecycleScope.launch {
                delay(60_000)
                if (permission === receiver) releaseRequest()
            }
            usb.requestPermission(link.choice.device, callback)
        } catch (_: RuntimeException) {
            releaseRequest()
            notice("无法请求 USB 授权，请重新插拔后重试。")
        }
    }

    private fun start(link: Connection) {
        val usb = manager ?: return
        if (active != null || !link.target.current() || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        active = link
        val scope = activity.lifecycleScope
        host.show(OeDialogSpec("正在连接串口", "等待设备和当前工作区确认。", cancelable = false,
            positive = OeDialogAction("取消") { if (active === link) disconnect() }, modal = true))
        val watchdog = scope.launch {
            while (isActive && active === link) {
                delay(500)
                if (active !== link) break
                if (!link.target.current() || SystemClock.elapsedRealtime() - link.last > 10_000 ||
                    !runCatching { link.choice.stillAttached(usb) }.getOrDefault(false)) {
                    disconnect()
                    notice("设备已断开、会话已切换或串口长时间无响应，连接已关闭。")
                }
            }
        }
        link.worker = scope.launch {
            try {
                runInterruptible(Dispatchers.IO) { relay(usb, link) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (active === link) notice((e as? ProjectProblem)?.message
                    ?: "串口连接中断。请检查设备授权和独立通道，完整 Linux 需安装 Python 3。")
            } finally {
                link.open = false
                watchdog.cancel()
                if (active === link) active = null
            }
        }
    }

    private fun relay(usb: UsbManager, link: Connection) {
        fun check() {
            if (!link.open || !link.target.current() || Thread.currentThread().isInterrupted) throw IOException()
        }
        check()
        val child = link.target.openGuestPort()
        try {
            if (child == null && link.target.bindingKey != "lite") throw IOException()
            val guest = child?.let { GuestSerialBridge(it.terminalOutput(), it.terminalInput()) }
            val path = guest?.start() ?: "轻量终端"
            check()
            UsbSerialPort.open(usb, link.choice, link.baud, ::check).use { serial ->
                check()
                link.address = path
                activity.runOnUiThread { if (active === link) status(link) }
                while (true) {
                    check()
                    val rx = serial.read()
                    check()
                    val tx = guest?.exchange(rx) ?: link.writes.poll() ?: byteArrayOf()
                    check()
                    if (tx.isNotEmpty()) serial.write(tx, ::check)
                    link.received += rx.size
                    link.sent += tx.size
                    if (guest == null) link.capture(rx)
                    link.last = SystemClock.elapsedRealtime()
                }
            }
        } finally { child?.close() }
    }

    private fun status(link: Connection) {
        if (active !== link || !link.open) return notice("串口已断开。")
        val path = link.address ?: return
        val lite = link.target.bindingKey == "lite"
        val header = "${link.choice.driver.label} · ${link.baud} 8N1\n接收 ${link.received} 字节 · 发送 ${link.sent} 字节"
        val hint = if (lite) {
            val preview = link.copy().takeLast(160).map { (it.toInt() and 255).let { b ->
                if (b in 32..126 || b == 10) b.toChar() else '·'
            } }.joinToString("")
            "最近的接收内容\n${preview.ifEmpty { "等待数据" }}"
        } else "Linux 设备 $path\n在当前实例内用 cat $path 读取。返回终端保持连接，离开终端自动断开。"
        host.show(OeDialogSpec("串口已连接", "$header\n\n$hint",
            items = if (lite) listOf("发送一行文本", "保存最近 4 KiB 到项目", "刷新收发状态") else listOf("刷新收发状态"),
            onItemSelected = { if (!lite || it == 2) status(link) else if (it == 0) sendLine(link) else save(link) },
            negative = OeDialogAction("断开") { if (active === link) disconnect() },
            positive = OeDialogAction("返回终端"), modal = true))
    }

    private fun sendLine(link: Connection) {
        host.show(OeDialogSpec("发送到串口", "最多 511 个 UTF-8 字节，自动追加换行。",
            input = OeDialogInput(label = "发送内容"), negative = OeDialogAction("取消") { status(link) },
            positive = OeDialogAction("发送") { text ->
                val data = (text + "\n").toByteArray()
                if (active !== link || !link.target.current() || data.size > 512 || !link.writes.offer(data)) {
                    toast("未发送，请检查连接、输入长度和队列。")
                }
                status(link)
            }, modal = true))
    }

    private fun save(link: Connection) {
        val data = link.copy()
        if (data.isEmpty()) return notice("暂未收到数据。")
        activity.lifecycleScope.launch {
            try {
                val name = "serial-" + UUID.randomUUID().toString().take(6)
                runInterruptible(Dispatchers.IO) {
                    if (!link.open || !link.target.current()) throw IOException()
                    link.target.publish(name, mapOf("serial.bin" to data))
                }
                notice("已保存 ${data.size} 字节到 ${link.target.basePath}/$name/serial.bin。")
            } catch (_: IOException) { notice("保存失败，请检查工作区。") }
        }
    }

    private fun notice(msg: String) {
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            host.show(OeDialogSpec("USB 设备", msg, positive = OeDialogAction("知道了"), modal = true))
        }
    }
    private fun toast(msg: String) = Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
}
