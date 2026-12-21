package io.github.nyzeep.orchestella

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Test

class GuestFolderBridgeTest {
    @Test fun onlyPlainRelativeNamesAreVisible() {
        assertEquals(listOf("工作目录", "hello world.txt"), PhoneFolder.components("工作目录/hello world.txt"))
        for (path in listOf("/tmp", "foo/..", "foo//bar", ".env", ".git/config", "doc/.ssh/key",
            "a\\b", "\u001b[2J", "a\u202eb", "a\nb", "a\u0000b", "z ".repeat(16), "d/".repeat(17) + "f")) {
            assertThrows(IOException::class.java) { PhoneFolder.components(path) }
        }
    }

    @Test fun invalidPathsAndUnknownVerbsCannotOpenFiles() {
        val payload = Base64.getEncoder().encodeToString("../outside".toByteArray())
        val input = "OEF6 cat $payload\nOEF6 put YQ==\n"
        val output = ByteArrayOutputStream()
        val bridge = GuestFolderBridge(input.byteInputStream(), output) {}
        assertThrows(IOException::class.java) { bridge.serve { _, _ -> error("unexpected open") } }
        assertArrayEquals(ByteArray(4) { -1 }, output.toByteArray())
    }

    @Test fun cancellingOneReaderDoesNotDrainTheSourceOrEndSharing() {
        val request = "OEF6 cat YQ==\nOEF6:SKIP\nOEF6 ls \nOEF6:ACK\n"
        val output = ByteArrayOutputStream()
        val content = ByteArrayInputStream(ByteArray(3 * GuestFolderBridge.BODY))
        val bridge = GuestFolderBridge(request.byteInputStream(), output) {}
        // EOF after two well-formed requests ends the test transport.
        assertThrows(IOException::class.java) {
            bridge.serve { list, _ -> if (list) "list".byteInputStream() else content }
        }
        assertEquals(2 * GuestFolderBridge.BODY, content.available())
        assertEquals(8 + GuestFolderBridge.BODY + 4 + 8 + 4 + 4, output.size())
        assertEquals("list", output.toByteArray().copyOfRange(output.size() - 8, output.size() - 4).decodeToString())
    }

    @Test fun stoppedSessionCannotWriteTheNextBlock() {
        val input = "OEF6 cat YQ==\nOEF6:ACK\n"
        val output = ByteArrayOutputStream()
        val bridge = GuestFolderBridge(input.byteInputStream(), output) {
            if (output.size() > 0) throw IOException()
        }
        assertThrows(IOException::class.java) { bridge.serve { _, _ -> ByteArray(65536).inputStream() } }
        assertEquals(GuestFolderBridge.BODY + 8, output.size())
    }

    @Test fun bootstrapAlsoWaitsForTheReaderBetweenSmallFrames() {
        val sink = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                assertTrue(len <= 2048)
                super.write(b, off, len)
            }
        }
        val reader = "OEF6:BOOT\nOEF6:WRONG\n".byteInputStream()
        assertThrows(IOException::class.java) { GuestFolderBridge(reader, sink) {}.start() }
        assertEquals(2048, sink.size() - sink.toByteArray().indexOf(13.toByte()) - 1)
    }

    @Test(timeout = 60000) fun realPtyReadsLiveFilesLargerThanASnapshotWithoutAnImport() {
        Assume.assumeTrue(File("/usr/bin/script").canExecute() && File("/usr/bin/python3").canExecute())
        val child = ProcessBuilder("/usr/bin/script", "-qefc", "exec /bin/bash --noprofile --norc -i", "/dev/null")
            .apply { environment()["SHELL"] = "/bin/sh" }.start()
        val exec = Executors.newSingleThreadExecutor()
        try {
            val bridge = GuestFolderBridge(child.inputStream, child.outputStream) {}
            val command = bridge.start()
            val bytes = ByteArray(9 * 1024 * 1024 + 7) { it.toByte() }
            val reads = AtomicInteger()
            val service = exec.submit {
                try {
                    bridge.serve { list, path ->
                        when {
                            list && path == "" -> "bin.dat\n".byteInputStream()
                            path == "large" -> bytes.inputStream()
                            path != "bin.dat" -> throw IOException()
                            reads.incrementAndGet() == 1 -> ByteArrayInputStream(bytes)
                            else -> "new bytes".byteInputStream()
                        }
                    }
                } catch (_: IOException) { }
            }
            fun run(success: Boolean, vararg args: String): ByteArray {
                val proc = ProcessBuilder("/usr/bin/python3", "-I", command, *args).start()
                val result = proc.inputStream.readBytes()
                assertEquals(success, proc.waitFor() == 0)
                return result
            }
            assertEquals("bin.dat\n", run(true, "ls").decodeToString())
            assertEquals(0, reads.get())
            assertEquals(0, run(false, "cat", "../outside").size)
            val early = ProcessBuilder("/usr/bin/python3", "-I", command, "cat", "large").start()
            early.inputStream.use { assertEquals(0, it.read()) }
            assertTrue(early.waitFor(5, TimeUnit.SECONDS))
            assertArrayEquals(bytes, run(true, "cat", "bin.dat"))
            assertEquals("new bytes", run(true, "cat", "bin.dat").decodeToString())
            assertEquals(2, reads.get())
            child.outputStream.close()
            if (!child.waitFor(2, TimeUnit.SECONDS)) child.destroy()
            service.get(6, TimeUnit.SECONDS)
        } finally {
            child.destroyForcibly()
            exec.shutdownNow()
        }
    }
}
