package io.github.nyzeep.orchestella

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Only single-function, bidirectional serial adapters. No HID, ADB, mass
 * storage or composite devices, no arbitrary control transfers from Linux. */
internal enum class SerialDriver(val label: String) {
    ACM("CDC ACM"), CP210X("CP210x"), CH340("CH340"), FT232R("FT232R");

    data class Interface(val id: Int, val type: Int, val subclass: Int, val protocol: Int)
    data class Transfer(val request: Int, val value: Int, val bytes: ByteArray = byteArrayOf(), val index: Int? = null)

    fun setup(baud: Int): List<Transfer> {
        require(baud in rates)
        val speed = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(baud).array()
        return when (this) {
            ACM -> listOf(Transfer(0x20, 0, speed + byteArrayOf(0, 0, 8)), Transfer(0x22, 3))
            CP210X -> listOf(Transfer(0, 1), Transfer(0x1e, 0, speed), Transfer(3, 0x0800), Transfer(7, 0x0303))
            // CH340 versions 0x30/31. A 48 MHz clock, low prescaler and short-packet mode.
            CH340 -> listOf(
                Transfer(0xa1, 0, index = 0),
                Transfer(0x9a, 0x1312, index = when (baud) {
                    9600 -> 0xb282
                    19200 -> 0xd982
                    38400 -> 0x6483
                    57600 -> 0x9883
                    else -> 0xcc83
                }),
                Transfer(0x9a, 0x2518, index = 0xc3),
                Transfer(0xa4, 0xff9f, index = 0),
            )
            // FT232R has a single channel. Only the baud divisor uses index 0.
            FT232R -> listOf(
                Transfer(0, 0, index = 1), Transfer(2, 0, index = 1),
                Transfer(3, when (baud) {
                    9600 -> 0x4138
                    19200 -> 0x809c
                    38400 -> 0xc04e
                    57600 -> 0xc034
                    else -> 0x001a
                }, index = 0),
                Transfer(4, 8, index = 1), Transfer(1, 0x0303, index = 1),
            )
        }
    }

    val requestType get() = when (this) {
        ACM -> 0x21
        CP210X -> 0x41
        CH340, FT232R -> 0x40
    }

    fun shutdown() = when (this) {
        ACM -> Transfer(0x22, 0)
        CP210X -> Transfer(0, 0)
        CH340 -> Transfer(0xa4, 0xffff, index = 0)
        FT232R -> Transfer(1, 0x0300, index = 1)
    }

    fun verifyChip(bytes: ByteArray): Boolean = when (this) {
        FT232R -> bytes.size >= 18 && bytes[1].toInt() == 1 && bytes[12].toInt() == 0 && bytes[13].toInt() == 6
        CH340 -> bytes.size == 2 && bytes[0].toInt() in 0x30..0x31 && bytes[1].toInt() == 0
        else -> true
    }

    /** FTDI inserts two status bytes in every USB packet, including status-only reads. */
    fun payload(bytes: ByteArray, size: Int, packet: Int): ByteArray {
        if (size !in 0..bytes.size) throw IOException()
        if (this != FT232R) return bytes.copyOf(size)
        if (packet != 64) throw IOException()
        var written = 0
        for (start in 0 until size step packet) {
            val end = minOf(start + packet, size)
            if (end - start < 2 || (bytes[start + 1].toInt() and 0x1e) != 0) {
                throw ProjectProblem("串口报告线路错误或数据不完整，请检查波特率和连线。")
            }
            bytes.copyInto(bytes, written, start + 2, end)
            written += end - start - 2
        }
        return bytes.copyOf(written)
    }

    companion object {
        val rates = listOf(115200, 57600, 38400, 19200, 9600)
        fun match(vendor: Int, product: Int, interfaces: List<Interface>): SerialDriver? {
            val only = interfaces.singleOrNull()
            if (vendor == 0x10c4 && product == 0xea60 && only?.type == 255 &&
                only.subclass == 0 && only.protocol == 0) return CP210X
            if (only?.id == 0 && only.type == 255) {
                if (vendor == 0x1a86 && product == 0x7523 && only.subclass == 1 && only.protocol == 2) return CH340
                if (vendor == 0x0403 && product == 0x6001 && only.subclass == 255 && only.protocol == 255) return FT232R
            }
            if (interfaces.size != 2 || interfaces.distinctBy { it.id }.size != 2) return null
            val comm = interfaces.singleOrNull { it.type == UsbConstants.USB_CLASS_COMM } ?: return null
            val data = interfaces.singleOrNull { it.type == UsbConstants.USB_CLASS_CDC_DATA } ?: return null
            return ACM.takeIf { comm.subclass == 2 && data.subclass == 0 && data.protocol == 0 }
        }
    }
}

internal class UsbSerialPort private constructor(
    private val connection: UsbDeviceConnection,
    private val control: UsbInterface,
    private val data: UsbInterface,
    private val inbound: UsbEndpoint,
    private val outbound: UsbEndpoint,
    private val driver: SerialDriver,
) : Closeable {
    class Candidate(
        val device: UsbDevice, val driver: SerialDriver,
        val control: UsbInterface, val data: UsbInterface, val input: UsbEndpoint, val output: UsbEndpoint,
    ) {
        fun stillAttached(manager: UsbManager): Boolean {
            val live = manager.deviceList[device.deviceName] ?: return false
            val again = candidate(live) ?: return false
            return live.deviceId == device.deviceId && live.vendorId == device.vendorId &&
                live.productId == device.productId && again.driver == driver &&
                again.control.id == control.id && again.data.id == data.id &&
                again.input.address == input.address && again.output.address == output.address &&
                manager.hasPermission(live)
        }
    }

    companion object {
        fun candidate(device: UsbDevice): Candidate? {
            if (device.configurationCount != 1) return null
            val usb = List(device.interfaceCount) { device.getInterface(it) }
            if (usb.any { it.alternateSetting != 0 }) return null
            val driver = SerialDriver.match(device.vendorId, device.productId, usb.map {
                SerialDriver.Interface(it.id, it.interfaceClass, it.interfaceSubclass, it.interfaceProtocol)
            }) ?: return null
            val control = usb.first { driver != SerialDriver.ACM || it.interfaceClass == UsbConstants.USB_CLASS_COMM }
            val data = usb.first { driver != SerialDriver.ACM || it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA }
            val bulk = List(data.endpointCount) { data.getEndpoint(it) }.filter {
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
            }
            val input = bulk.singleOrNull { it.direction == UsbConstants.USB_DIR_IN } ?: return null
            val output = bulk.singleOrNull { it.direction == UsbConstants.USB_DIR_OUT } ?: return null
            if (driver == SerialDriver.FT232R && (data.endpointCount != 2 ||
                input.maxPacketSize != 64 || output.maxPacketSize != 64)) return null
            if (driver == SerialDriver.CH340 && (data.endpointCount != 3 ||
                (0 until data.endpointCount).none { index ->
                    val endpoint = data.getEndpoint(index)
                    endpoint.type == UsbConstants.USB_ENDPOINT_XFER_INT && endpoint.direction == UsbConstants.USB_DIR_IN
                })) return null
            return Candidate(device, driver, control, data, input, output)
        }

        fun open(manager: UsbManager, choice: Candidate, baud: Int, check: () -> Unit): UsbSerialPort {
            check()
            if (!choice.stillAttached(manager)) throw ProjectProblem("设备已断开或授权已失效。")
            val connection = manager.openDevice(choice.device) ?: throw IOException()
            try {
                if (!connection.claimInterface(choice.control, false) ||
                    (choice.control !== choice.data && !connection.claimInterface(choice.data, false))) {
                    throw ProjectProblem("串口正被占用，已保留原连接。")
                }
                check()
                val descriptor = when (choice.driver) {
                    SerialDriver.CH340 -> ByteArray(2).also {
                        if (connection.controlTransfer(0xc0, 0x5f, 0, 0, it, 2, 1000) != 2) throw IOException()
                    }
                    SerialDriver.FT232R -> connection.rawDescriptors ?: throw IOException()
                    else -> byteArrayOf()
                }
                if (!choice.driver.verifyChip(descriptor)) throw ProjectProblem("此芯片修订版尚未支持，未设置串口。")
                val type = choice.driver.requestType
                for (transfer in choice.driver.setup(baud)) {
                    check()
                    val count = connection.controlTransfer(type, transfer.request, transfer.value, transfer.index ?: choice.control.id,
                        transfer.bytes, transfer.bytes.size, 1000)
                    if (count != transfer.bytes.size) throw ProjectProblem("设备不接受当前串口参数。")
                }
                if (!choice.stillAttached(manager)) throw IOException()
                return UsbSerialPort(connection, choice.control, choice.data, choice.input, choice.output, choice.driver)
            } catch (t: Throwable) {
                connection.close()
                throw t
            }
        }
    }

    private var immediateFailures = 0

    fun read(): ByteArray {
        val bytes = ByteArray(512)
        val before = System.nanoTime()
        val size = connection.bulkTransfer(inbound, bytes, bytes.size, 50)
        // The Android bulk API also returns a negative value for a normal idle
        // timeout. Repeated immediate failures must not spin forever on a stalled endpoint.
        if (size < 0 && System.nanoTime() - before < 20_000_000L) {
            if (++immediateFailures >= 8) throw IOException()
            Thread.sleep(25)
        } else immediateFailures = 0
        return if (size > 0) driver.payload(bytes, size, inbound.maxPacketSize) else byteArrayOf()
    }

    fun write(bytes: ByteArray, check: () -> Unit) {
        var offset = 0
        while (offset < bytes.size) {
            check()
            val n = connection.bulkTransfer(outbound, bytes, offset, bytes.size - offset, 1000)
            if (n <= 0 || n > bytes.size - offset) throw IOException()
            offset += n
        }
    }

    override fun close() {
        try {
            val stop = driver.shutdown()
            connection.controlTransfer(driver.requestType, stop.request, stop.value, stop.index ?: control.id, null, 0, 300)
            if (data !== control) connection.releaseInterface(data)
            connection.releaseInterface(control)
        } finally {
            connection.close()
        }
    }
}
