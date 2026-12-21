package io.github.nyzeep.orchestella.compat

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CompatProtocolTest {
    @Test
    fun requiresTheBrokerAndAllWorkersBeforeAcceptingCommands() {
        val ready = CompatResult(0, "Linux aarch64\nseccomp-v1 broker interpreter lua wc", 0, "/home")
        assertTrue(CompatProtocol.restrictedStartup(ready))
        assertFalse(CompatProtocol.restrictedStartup(ready.copy(exitCode = 122)))
        assertFalse(CompatProtocol.restrictedStartup(ready.copy(cwd = "/tmp")))
        assertFalse(CompatProtocol.restrictedStartup(ready.copy(output = "Linux aarch64")))
        assertFalse(CompatProtocol.restrictedStartup(ready.copy(output = ready.output.removeSuffix(" wc"))))
        assertFalse(CompatProtocol.restrictedStartup(ready.copy(output = ready.output + "\nfailure")))
    }

    @Test
    fun limitsCommandBytesAndRejectsControlCharacters() {
        assertEquals(4096, CompatProtocol.encode("é".repeat(2048))?.size)
        assertEquals("\t中文", CompatProtocol.encode("\t中文")?.toString(Charsets.UTF_8))
        for (command in listOf("", "  ", "a\nid", "a\r", "a\u0000", "é".repeat(2049))) {
            assertNull(CompatProtocol.encode(command))
        }
    }

    @Test
    fun binaryPayloadCannotDesynchronizeNextFrame() {
        val output = ByteArrayOutputStream()
        val stream = DataOutputStream(output)
        val first = "OCS1\u0000\n中文\n\n".toByteArray()
        val path = "/home/文档".toByteArray()
        for (bytes in listOf(first, byteArrayOf())) {
            stream.writeInt(0x4f435331)
            stream.writeInt(if (bytes.isEmpty()) 127 else 0)
            stream.writeInt(path.size)
            stream.writeInt(bytes.size)
            stream.write(path)
            stream.write(bytes)
        }
        val input = DataInputStream(output.toByteArray().inputStream())
        val result = CompatProtocol.read(input, System.nanoTime())
        assertEquals("/home/文档", result.cwd)
        assertEquals("OCS1\u0000\n中文\n", result.output)
        assertEquals(0, result.exitCode)
        assertTrue(result.elapsedUs >= 0)
        assertEquals(127, CompatProtocol.read(input, System.nanoTime()).exitCode)
        assertEquals(0, input.available())
    }

    @Test
    fun scriptRoundTripPreservesLineEndingsWhileTerminalRemovesOneNewline() {
        for (ending in listOf("", "\n", "\n\n", "\r\n")) {
            val source = "print('中文')\nprint(42)" + ending
            val bytes = source.toByteArray()
            val frames = ByteArrayOutputStream()
            DataOutputStream(frames).use { stream ->
                repeat(2) {
                    stream.writeInt(0x4f435331)
                    stream.writeInt(0)
                    stream.writeInt(1)
                    stream.writeInt(bytes.size)
                    stream.writeByte('/'.code)
                    stream.write(bytes)
                }
            }
            val input = DataInputStream(frames.toByteArray().inputStream())
            val draft = CompatProtocol.read(input, System.nanoTime(), preserveOutput = true).output
            assertEquals(source, draft)
            assertTrue(CompatScript.sourceBytes(source)!!.contentEquals(CompatScript.sourceBytes(draft)))
            assertEquals(source.removeSuffix("\n"), CompatProtocol.read(input, System.nanoTime()).output)
            assertEquals(0, input.available())
        }
    }

    @Test fun editorRefusesLossyDecodingAndBinaryContent() {
        for (bytes in listOf(byteArrayOf(0), byteArrayOf(-1), byteArrayOf(-30, -126))) {
            val frames = ByteArrayOutputStream()
            DataOutputStream(frames).use { stream ->
                stream.writeInt(0x4f435331)
                stream.writeInt(0)
                stream.writeInt(1)
                stream.writeInt(bytes.size)
                stream.writeByte('/'.code)
                stream.write(bytes)
            }
            val input = DataInputStream(frames.toByteArray().inputStream())
            assertEquals(1, CompatProtocol.read(input, System.nanoTime(), preserveOutput = true).exitCode)
        }
    }

    @Test
    fun malformedFramesFailClosed() {
        fun malformed(
            magic: Int = 0x4f435331,
            code: Int = 0,
            pathSize: Int = 1,
            size: Int = 0,
            data: String = "/",
        ) {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).apply {
                writeInt(magic)
                writeInt(code)
                writeInt(pathSize)
                writeInt(size)
                write(data.toByteArray())
            }
            assertThrows(IOException::class.java) {
                CompatProtocol.read(DataInputStream(bytes.toByteArray().inputStream()), System.nanoTime())
            }
        }
        malformed(magic = 0)
        malformed(code = 256)
        malformed(code = -1)
        malformed(pathSize = 0)
        malformed(pathSize = 1024, data = "/".repeat(1024))
        malformed(size = -1)
        malformed(size = 65537, data = "/".repeat(65538))
        malformed(size = 1) // truncated output
        malformed(data = ".")
        malformed(pathSize = 2, data = "/\n")
    }
}
