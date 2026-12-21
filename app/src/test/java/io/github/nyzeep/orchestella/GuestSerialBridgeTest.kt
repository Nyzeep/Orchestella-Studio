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

    @Test fun singlePortBridgesRequireKnownInterfacesAndRevisions() {
        val wch = usb(0, 255, 1, 2)
        val ftdi = usb(0, 255, 255, 255)
        assertEquals(SerialDriver.CH340, SerialDriver.match(0x1a86, 0x7523, listOf(wch)))
        assertEquals(SerialDriver.FT232R, SerialDriver.match(0x0403, 0x6001, listOf(ftdi)))
        assertNull(SerialDriver.match(0x0403, 0x6001, listOf(wch)))
        assertNull(SerialDriver.match(0x0403, 0x6001, listOf(ftdi, usb(1, 3))))
        assertNull(SerialDriver.match(0x1a86, 0x7523, listOf(usb(0, 255, 66, 1))))
        val device = ByteArray(18).apply { this[0] = 18; this[1] = 1; this[13] = 6 }
        assertTrue(SerialDriver.FT232R.verifyChip(device))
        device[13] = 7
        assertFalse(SerialDriver.FT232R.verifyChip(device))
        assertFalse(SerialDriver.CH340.verifyChip(byteArrayOf(0x27, 0)))
        assertTrue(SerialDriver.CH340.verifyChip(byteArrayOf(0x30, 0)))
        assertFalse(SerialDriver.CH340.verifyChip(byteArrayOf(0x31)))
    }

    @Test fun chipSpecificSpeedAndLineControlCannotBeSuppliedByTheGuest() {
        for (driver in SerialDriver.values()) {
            for (rate in SerialDriver.rates) assertTrue(driver.setup(rate).isNotEmpty())
            assertThrows(IllegalArgumentException::class.java) { driver.setup(12345) }
        }
        assertEquals(0xcc83, SerialDriver.CH340.setup(115200)[1].index)
        assertEquals(0xb282, SerialDriver.CH340.setup(9600)[1].index)
        assertEquals(0x4138, SerialDriver.FT232R.setup(9600)[2].value)
        assertEquals(26, SerialDriver.FT232R.setup(115200)[2].value)
        assertEquals(0, SerialDriver.FT232R.setup(115200)[2].index)
        assertEquals(0x0300, SerialDriver.FT232R.shutdown().value)
        assertEquals(0xffff, SerialDriver.CH340.shutdown().value)
    }

    @Test fun ftdiStatusBytesAreRemovedEvenForMultipleAndShortPackets() {
        val driver = SerialDriver.FT232R
        val status = byteArrayOf(1, 0x60)
        val payload = ByteArray(62) { it.toByte() }
        val input = status + payload + status + byteArrayOf(0, -1, 8)
        assertArrayEquals(payload + byteArrayOf(0, -1, 8), driver.payload(input.copyOf(), input.size, 64))
        assertArrayEquals(byteArrayOf(), driver.payload(status, 2, 64))
        assertThrows(IOException::class.java) { driver.payload(input, 65, 64) }
        assertThrows(IOException::class.java) { driver.payload(byteArrayOf(1, 2), 2, 64) }
        assertThrows(IOException::class.java) { driver.payload(status, 2, 0) }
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
