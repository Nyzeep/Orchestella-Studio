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
    ACM("CDC ACM"), CP210X("CP210x");

    data class Interface(val id: Int, val type: Int, val subclass: Int, val protocol: Int)
    data class Transfer(val request: Int, val value: Int, val bytes: ByteArray = byteArrayOf())

    fun setup(baud: Int): List<Transfer> {
        require(baud == 9600 || baud == 115200)
        val speed = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(baud).array()
        return when (this) {
            ACM -> listOf(Transfer(0x20, 0, speed + byteArrayOf(0, 0, 8)), Transfer(0x22, 3))
            CP210X -> listOf(Transfer(0, 1), Transfer(0x1e, 0, speed), Transfer(3, 0x0800), Transfer(7, 0x0303))
        }
    }

    companion object {
        fun match(vendor: Int, product: Int, interfaces: List<Interface>): SerialDriver? {
            val only = interfaces.singleOrNull()
            if (vendor == 0x10c4 && product == 0xea60 && only?.type == 255 &&
                only.subclass == 0 && only.protocol == 0) return CP210X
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
            val control = usb.first { driver == SerialDriver.CP210X || it.interfaceClass == UsbConstants.USB_CLASS_COMM }
            val data = usb.first { driver == SerialDriver.CP210X || it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA }
            val bulk = List(data.endpointCount) { data.getEndpoint(it) }.filter {
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
            }
            val input = bulk.singleOrNull { it.direction == UsbConstants.USB_DIR_IN } ?: return null
            val output = bulk.singleOrNull { it.direction == UsbConstants.USB_DIR_OUT } ?: return null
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
                val type = if (choice.driver == SerialDriver.ACM) 0x21 else 0x41
                for (transfer in choice.driver.setup(baud)) {
                    check()
                    val count = connection.controlTransfer(type, transfer.request, transfer.value, choice.control.id,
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
        return if (size > 0) bytes.copyOf(size) else byteArrayOf()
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
            if (driver == SerialDriver.CP210X) connection.controlTransfer(0x41, 0, 0, control.id, null, 0, 300)
            else connection.controlTransfer(0x21, 0x22, 0, control.id, null, 0, 300)
            if (data !== control) connection.releaseInterface(data)
            connection.releaseInterface(control)
        } finally {
            connection.close()
        }
    }
}
