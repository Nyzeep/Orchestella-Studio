package io.github.nyzeep.orchestella

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.security.MessageDigest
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
            "a\\b", "\u001b[2J", "a\u202eb", "a\nb", "a\u0000b", "z ".repeat(16), "d/".repeat(17) + "f",
            "名".repeat(86), "a\uDB40\uDC01", "a\uD800")) {
            assertThrows(IOException::class.java) { PhoneFolder.components(path) }
        }
    }

    @Test fun invalidPathsAndUnknownVerbsCannotOpenFiles() {
        val payload = Base64.getEncoder().encodeToString("../outside".toByteArray())
        val input = "OEF6 cat $payload\nOEF6 rm YQ==\n"
        val output = ByteArrayOutputStream()
        val bridge = GuestFolderBridge(input.byteInputStream(), output) {}
        assertThrows(IOException::class.java) { bridge.serve { _, _ -> error("unexpected open") } }
        assertArrayEquals(ByteArray(4) { -1 }, output.toByteArray())
    }

    private fun uploadHeader(data: ByteArray, path: String = "new.dat"): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256").digest(path.toByteArray() + 0.toByte() + data)
        val b64 = Base64.getEncoder()
        val name = b64.encodeToString(path.toByteArray())
        val digest = b64.encodeToString(hash)
        val size = data.size
        return "OEF6 put $name $size $digest\n".toByteArray()
    }

    @Test fun uploadRequiresConsentAcksIntegrityAndExplicitCommit() {
        val bytes = ByteArray(2 * GuestFolderBridge.FRAME + 17) { it.toByte() }
        val header = uploadHeader(bytes)
        val received = mutableListOf<ByteArray>()
        val create = { path: String, data: ByteArray ->
            assertEquals("new.dat", path)
            received += data
        }
        fun transfer(input: ByteArray, enabled: Boolean = true, stopAfter: Int? = null): List<Int> {
            val output = ByteArrayOutputStream()
            val bridge = GuestFolderBridge(input.inputStream(), output) {
                if (stopAfter != null && output.size() >= stopAfter * 4) throw IOException()
            }
            assertThrows(IOException::class.java) {
                bridge.serve(if (enabled) create else null) { _, _ -> error("unexpected open") }
            }
            val reply = DataInputStream(output.toByteArray().inputStream())
            return List(output.size() / 4) { reply.readInt() }
        }
        val full = header + bytes + "OEF6:COMMIT\n".toByteArray()
        assertEquals(listOf(-2), transfer(header, enabled = false))
        assertEquals(listOf(-1), transfer(uploadHeader(bytes, ".ssh/key")))
        assertEquals(listOf(1, 2), transfer(header + bytes.copyOf(2049)))
        assertEquals(listOf(1, 2), transfer(full, stopAfter = 2))
        assertEquals(listOf(1, 2, 3, -1), transfer(header + bytes.reversedArray()))
        assertEquals(listOf(1, 2, 3, 4), transfer(header + bytes))
        assertEquals(listOf(1, 2, 3, 4, -1), transfer(header + bytes + "OEF6:SKIP\n".toByteArray()))
        assertTrue(received.isEmpty())
        assertEquals(listOf(1, 2, 3, 4, 0), transfer(full))
        assertArrayEquals(bytes, received.single())
    }

    @Test fun senderNeverAdvancesBeforeTheCorrespondingPermissionOrRowAck() {
        val payload = ByteArray(2 * GuestFolderBridge.FRAME + 1) { it.toByte() }
        val input = ArrayDeque<ByteArray>()
        input += uploadHeader(payload)
        for (offset in payload.indices step GuestFolderBridge.FRAME) {
            input += payload.copyOfRange(offset, minOf(payload.size, offset + GuestFolderBridge.FRAME))
        }
        input += "OEF6:COMMIT\n".toByteArray()
        val output = ByteArrayOutputStream()
        var delivered = 0
        val gated = object : InputStream() {
            override fun read(): Int = error("unexpected unbuffered read")
            override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                assertEquals(4 * delivered, output.size())
                if (input.isEmpty()) return -1
                val row = input.removeFirst()
                assertTrue(row.size <= GuestFolderBridge.FRAME && row.size <= len)
                row.copyInto(bytes, off)
                delivered++
                return row.size
            }
        }
        val bridge = GuestFolderBridge(gated, output) {}
        var committed = false
        assertThrows(IOException::class.java) {
            bridge.serve({ _, data ->
                assertTrue(input.isEmpty())
                assertArrayEquals(payload, data)
                committed = true
            }) { _, _ -> error("unexpected read") }
        }
        assertTrue(committed)
        assertFalse(bridge.stalled(System.nanoTime() + TimeUnit.MINUTES.toNanos(1)))
    }

    @Test fun sessionQuotaIsCheckedBeforeAnotherProviderCallOrBufferAllocation() {
        val empty = uploadHeader(byteArrayOf()) + "OEF6:COMMIT\n".toByteArray()
        val input = ByteArrayOutputStream()
        repeat(GuestFolderBridge.MAX_FILES) { input.write(empty) }
        input.write(uploadHeader(byteArrayOf()))
        input.write("OEF6 put YQ== 2147483647 x\n".toByteArray())
        val sink = ByteArrayOutputStream()
        val bridge = GuestFolderBridge(input.toByteArray().inputStream(), sink) {}
        var calls = 0
        assertThrows(IOException::class.java) {
            bridge.serve({ _, _ -> calls++ }) { _, _ -> error("unexpected read") }
        }
        assertEquals(GuestFolderBridge.MAX_FILES, calls)
        val replies = DataInputStream(sink.toByteArray().inputStream())
        repeat(calls) {
            assertEquals(1, replies.readInt())
            assertEquals(0, replies.readInt())
        }
        repeat(2) { assertEquals(-5, replies.readInt()) }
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
            val mode = System.getenv("ORCHESTELLA_TEST_PHONE_MOUNT")
            val adapter = if (mode == "1" || mode == "fallback") listOf("app/src/main/assets", "src/main/assets")
                .map { File(it, "phone_mount.py") }.first { it.isFile }.readText() else ""
            val command = bridge.start(adapter, writing = true, checkout = true)
            assertEquals(mode == "1", bridge.mountPoint != null)
            val bytes = ByteArray(9 * 1024 * 1024 + 7) { it.toByte() }
            val reads = AtomicInteger()
            val created = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
            val service = exec.submit {
                try {
                    bridge.serve({ path, data ->
                        if (created.putIfAbsent(path, data) != null) throw FileAlreadyExistsException(path)
                    }, { path, offset, count ->
                        val data = created[path] ?: throw FileNotFoundException()
                        if (offset == null) data.size.toString().byteInputStream()
                        else {
                            val pos = minOf(offset, data.size.toLong()).toInt()
                            data.inputStream(pos, minOf(data.size - pos, count))
                        }
                    }) { list, path ->
                        when {
                            path in created.keys -> created.getValue(path).inputStream()
                            list && path == "" -> "bin.dat\n".byteInputStream()
                            list && path == "src" -> "子 目录/\nempty\n".byteInputStream()
                            list && path == "src/子 目录" -> "large.bin\n".byteInputStream()
                            path == "src/子 目录/large.bin" -> bytes.inputStream()
                            path == "src/empty" -> byteArrayOf().inputStream()
                            list && path == "hostile" -> "../outside\n".byteInputStream()
                            list && path == "broken" -> "missing\n".byteInputStream()
                            list && path == "over" -> "x\n".repeat(1025).byteInputStream()
                            path == "large" -> bytes.inputStream()
                            path != "bin.dat" -> throw IOException()
                            reads.incrementAndGet() == 1 -> ByteArrayInputStream(bytes)
                            else -> "new bytes".byteInputStream()
                        }
                    }
                } catch (_: IOException) { }
                finally { if (child.isAlive) child.destroy() }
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
            fun put(path: String, input: ByteArray, success: Boolean, operation: String = "put"): String {
                val proc = ProcessBuilder("/usr/bin/python3", "-I", command, operation, path).start()
                proc.outputStream.use { it.write(input) }
                assertEquals(proc.errorStream.bufferedReader().readText(), success, proc.waitFor() == 0)
                return proc.inputStream.bufferedReader().readText().trimEnd()
            }
            // A disconnected phone must leave a real, editable Linux tree. Only a
            // complete import is called "project". Do not reuse a past destination.
            val sandbox = java.nio.file.Files.createTempDirectory("phone-checkout-").toFile()
            try {
                fun checkout(folder: String, success: Boolean): String {
                    val proc = ProcessBuilder("/usr/bin/python3", "-I", command, "checkout", folder)
                        .directory(sandbox).start()
                    val output = proc.inputStream.bufferedReader().readText().trim()
                    assertEquals(proc.errorStream.bufferedReader().readText(), success, proc.waitFor() == 0)
                    if (!success) assertTrue(output.isEmpty())
                    return output
                }
                val copy = checkout("src", true)
                assertTrue(copy.matches(Regex("phone-[a-z0-9_]{8}/project")))
                val root = File(sandbox, copy)
                assertArrayEquals(bytes, File(root, "子 目录/large.bin").readBytes())
                assertTrue(File(root, "empty").isFile)
                File(root, "empty").writeText("local edit")
                assertNotEquals(copy, checkout("src", true))
                assertEquals("local edit", File(root, "empty").readText())
                for (bad in listOf("broken", "hostile", "over", "../outside", ".secret")) checkout(bad, false)
                assertEquals(2, sandbox.listFiles()!!.count { File(it, "project").isDirectory })
                assertFalse(File(sandbox, "outside").exists())
            } finally {
                sandbox.deleteRecursively()
            }
            val name = "目录/binary data.bin"
            val data = bytes.copyOf(GuestFolderBridge.MAX_FILE)
            put(name, data, true)
            put(".env", data.copyOf(20), false)
            put("../outside", byteArrayOf(), false)
            put(name, "bad".toByteArray(), false)
            put("overflow", data + 0.toByte(), false)
            put("empty", byteArrayOf(), true)
            assertEquals(setOf(name, "empty"), created.keys.toSet())
            val versions = (1..2).map { sequence ->
                val content = "revision $sequence".toByteArray()
                val path = put(name, content, true, "version")
                assertTrue(path.startsWith("目录/binary data.v") && path.endsWith(".bin"))
                assertArrayEquals(content, run(true, "cat", path))
                path
            }
            assertNotEquals(versions.first(), versions.last())
            assertArrayEquals(data, run(true, "cat", name))
            assertArrayEquals(byteArrayOf(), run(true, "cat", "empty"))
            bridge.mountPoint?.let { point ->
                val sample = data.copyOf(146513)
                put("sample", sample, true)
                fun tool(success: Boolean, vararg args: String): ByteArray {
                    val proc = ProcessBuilder(*args).directory(File(point)).start()
                    val output = proc.inputStream.readBytes()
                    assertEquals(proc.errorStream.bufferedReader().readText(), success, proc.waitFor() == 0)
                    return output
                }
                assertArrayEquals(sample, tool(true, "cat", "sample"))
                tool(true, "cp", "sample", "copied")
                assertArrayEquals(sample, run(true, "cat", "copied"))
                tool(false, "sh", "-c", "echo BAD > copied")
                tool(false, "rm", "copied")
                assertArrayEquals(sample, tool(true, "cat", "copied"))
            }
            val unfinished = bridge.mountPoint?.let { File(it, "unfinished").outputStream() }
            try {
                unfinished?.write("partial".toByteArray())
                child.outputStream.close()
                if (!child.waitFor(2, TimeUnit.SECONDS)) child.destroy()
                service.get(6, TimeUnit.SECONDS)
                bridge.mountPoint?.let { point ->
                    assertFalse(File("/proc/self/mountinfo").readText().contains(" $point "))
                    assertFalse(created.containsKey("unfinished"))
                }
            } finally {
                try { unfinished?.close() } catch (_: IOException) { /* unmounted */ }
            }
        } finally {
            child.destroyForcibly()
            exec.shutdownNow()
        }
    }
}
