package io.github.nyzeep.orchestella

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Test

class GuestSerialBridgeTest {
    private fun usb(id: Int, type: Int, sub: Int = 0, protocol: Int = 0) = SerialDriver.Interface(id, type, sub, protocol)

    @Test fun admissionDoesNotClaimCompositeStorageOrDebugInterfaces() {
        val pair = listOf(usb(0, 2, 2, 1), usb(1, 10))
        assertEquals(SerialDriver.ACM, SerialDriver.match(1, 1, pair))
        for (other in listOf(usb(2, 3), usb(2, 8), usb(2, 255, 66, 1))) {
            assertNull(SerialDriver.match(1, 1, pair + other))
        }
        assertNull(SerialDriver.match(1, 1, listOf(usb(0, 2, 2), usb(0, 10))))
        assertNull(SerialDriver.match(0x10c4, 0xea60, listOf(usb(0, 255, 66, 1))))
        assertNull(SerialDriver.match(0x10c4, 0xea61, listOf(usb(0, 255))))
        assertEquals(SerialDriver.CP210X, SerialDriver.match(0x10c4, 0xea60, listOf(usb(0, 255))))
    }

    @Test fun lineCodingIsLittleEndianAndEightBits() {
        assertArrayEquals(byteArrayOf(0, -62, 1, 0, 0, 0, 8), SerialDriver.ACM.setup(115200).first().bytes)
        assertArrayEquals(byteArrayOf(-128, 37, 0, 0), SerialDriver.CP210X.setup(9600)[1].bytes)
        assertThrows(IllegalArgumentException::class.java) { SerialDriver.ACM.setup(-1) }
    }

    @Test fun boundedBinaryFramesRejectTruncationAndReplay() {
        for (payload in listOf(byteArrayOf(), ByteArray(512) { it.toByte() })) {
            val encoded = GuestSerialBridge.pack(18, payload)
            assertArrayEquals(payload, GuestSerialBridge.unpack(18, encoded))
            assertThrows(IOException::class.java) { GuestSerialBridge.unpack(19, encoded) }
            assertThrows(IOException::class.java) { GuestSerialBridge.unpack(18, encoded.dropLast(1)) }
        }
        assertThrows(IOException::class.java) {
            GuestSerialBridge.unpack(1, GuestSerialBridge.pack(1, ByteArray(513)))
        }
        val wire = GuestSerialBridge(ByteArrayInputStream("OEUSB:READY\nOEUSB:/dev/ttyS0\n".toByteArray()), ByteArrayOutputStream())
        assertThrows(IOException::class.java) { wire.start() }
    }

    @Test(timeout = 15000) fun actualLinuxPtyTransfersAllByteValuesAndClosesSlave() {
        Assume.assumeTrue(File("/usr/bin/script").canExecute() && File("/usr/bin/python3").canExecute())
        val process = ProcessBuilder("/usr/bin/script", "-qefc", "exec /bin/sh -i", "/dev/null")
            .apply { environment()["SHELL"] = "/bin/sh" }.start()
        try {
            val channel = GuestSerialBridge(process.inputStream, process.outputStream)
            val path = channel.start()
            val expected = ByteArray(512) { it.toByte() }
            val reply = expected.reversedArray()
            FileInputStream(path).use { reader ->
                FileOutputStream(path).use { writer ->
                    writer.write(reply)
                    writer.flush()
                    assertArrayEquals(reply, channel.exchange(expected))
                    val result = ByteArray(expected.size)
                    java.io.DataInputStream(reader).readFully(result)
                    assertArrayEquals(expected, result)
                    assertEquals(0, channel.exchange(byteArrayOf()).size)
                }
            }
        } finally {
            runCatching { process.outputStream.close() }
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
        }
    }
}
