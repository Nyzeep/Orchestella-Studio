package io.github.nyzeep.orchestella.compat

import io.github.nyzeep.orchestella.ProjectRules
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CompatProjectTargetTest {
    private fun header(size: Int, code: Int = 0) = packet {
        writeInt(0x4f435331)
        writeInt(code)
        writeInt(4)
        writeInt(size)
        writeBytes("/tmp")
    }

    private fun CompatProjectTarget.Request.reply(bytes: ByteArray = byteArrayOf(), code: Int = 0) =
        readFrom(DataInputStream((header(bytes.size, code) + bytes).inputStream()))

    private fun packet(block: DataOutputStream.() -> Unit): ByteArray =
        ByteArrayOutputStream().apply { DataOutputStream(this).use(block) }.toByteArray()

    private fun DataOutputStream.item(parent: Int, name: String, bytes: ByteArray?) {
        writeByte(parent)
        writeByte(name.length)
        writeInt(bytes?.size ?: -1)
        writeBytes(name)
        if (bytes != null) write(bytes)
    }

    @Test fun unorderedTreeRoundTripsAsBinaryWithoutChangingTheCommandStream() {
        val binary = byteArrayOf(0, -1, 10) + "OCS1\nprojects\n".toByteArray()
        val files = linkedMapOf("src/sub/data" to binary, "src/sub" to null, "src" to null,
            "src/empty" to byteArrayOf(), ".gitignore" to byteArrayOf(10))
        val body = packet {
            writeByte(5)
            item(0, ".gitignore", byteArrayOf(10))
            item(0, "src", null)
            item(2, "empty", byteArrayOf())
            item(2, "sub", null)
            item(4, "data", binary)
        }
        var snapshot = false
        val target = CompatProjectTarget({ true }) { request ->
            val frame = packet { request.writeTo(this) }
            val input = DataInputStream(frame.inputStream())
            assertEquals(0x4f435031, input.readInt())
            assertEquals(4, input.readInt())
            assertEquals(if (snapshot) -1 else body.size, input.readInt())
            assertArrayEquals("Demo".toByteArray(), ByteArray(4).also(input::readFully))
            assertArrayEquals(if (snapshot) byteArrayOf() else body, input.readBytes())
            if (snapshot) request.reply(body) else request.reply()
        }
        assertEquals("lite", target.bindingKey)
        assertEquals("/home", target.basePath)
        target.publish("Demo", files)
        snapshot = true
        val read = target.snapshot("Demo")
        assertEquals(files.keys, read.keys)
        files.forEach { (name, bytes) -> assertArrayEquals(name, bytes, read[name]) }
    }

    @Test fun emptyAndMaximumSizeProjectsHaveDifferentBodiesFromReadRequests() {
        val data = ByteArray(ProjectRules.EACH) { it.toByte() }
        val large = (1..ProjectRules.COUNT).associate { it.toString().padStart(255, '0') to if (it <= 2) data else null }
        var body = byteArrayOf()
        val target = CompatProjectTarget({ true }) { request ->
            val frame = packet { request.writeTo(this) }
            if (frame.size == 13) request.reply(body) else {
                body = frame.copyOfRange(13, frame.size)
                request.reply()
            }
        }
        target.publish("p", emptyMap())
        assertArrayEquals(byteArrayOf(0), body)
        assertTrue(target.snapshot("p").isEmpty())
        target.publish("p", large)
        assertEquals(CompatProjectTarget.MAX_BODY, body.size)
        val read = target.snapshot("p")
        assertEquals(large.keys, read.keys)
        large.forEach { (name, bytes) -> assertArrayEquals(name, bytes, read[name]) }
    }

    @Test fun utf8WireLengthsCoverRootLeavesAndSupplementaryLetters() {
        val root = "项目"
        val files = mapOf("资料" to null, "资料/𠀀笔记.md" to "内容".toByteArray(), "字".repeat(85) to byteArrayOf())
        var body = byteArrayOf()
        val target = CompatProjectTarget({ true }) { request ->
            val input = DataInputStream(packet { request.writeTo(this) }.inputStream())
            input.readInt()
            assertEquals(6, input.readInt())
            val n = input.readInt()
            assertArrayEquals(root.toByteArray(), ByteArray(6).also(input::readFully))
            if (n < 0) request.reply(body) else {
                body = input.readBytes()
                assertEquals(n, body.size)
                request.reply()
            }
        }
        target.publish(root, files)
        assertEquals(ProjectRules.digest(files), ProjectRules.digest(target.snapshot(root)))
    }

    @Test fun rejectsBadPathsBeforeTransportAndStaleSessionsBeforeAndAfterTransfer() {
        var calls = 0
        var live = true
        val target = CompatProjectTarget({ live }) { request ->
            calls++
            live = false
            request.reply()
        }
        for (name in listOf("", ".gitignore", ".editorconfig", "../p", "p/a", "x\u0000", "p > out")) {
            assertThrows(IOException::class.java) { target.publish(name, emptyMap()) }
            assertThrows(IOException::class.java) { target.snapshot(name) }
        }
        for (bad in listOf(mapOf("a/b" to null), mapOf("a" to null, "A" to null), mapOf(".env" to null),
            mapOf("invalid" to ByteArray(ProjectRules.EACH + 1)), mapOf("a" to byteArrayOf(), "a/b" to null))) {
            assertThrows(IOException::class.java) { target.publish("p", bad) }
        }
        assertEquals(0, calls)
        assertThrows(IOException::class.java) { target.publish("p", emptyMap()) }
        assertFalse(target.current())
        assertThrows(IOException::class.java) { target.snapshot("p") }
        assertEquals(1, calls)
    }

    @Test fun corruptSnapshotCannotMergeNamesInjectPathsOrReturnPartialFiles() {
        val good = packet { writeByte(1); item(0, "x", byteArrayOf(0)) }
        val bad = listOf(
            byteArrayOf(), byteArrayOf((ProjectRules.COUNT + 1).toByte()), good.copyOf(good.size - 1), good + byteArrayOf(0),
            packet { writeByte(1); item(1, "x", null) },
            packet { writeByte(2); item(0, "a", byteArrayOf()); item(1, "x", null) },
            packet { writeByte(2); item(0, "a", null); item(0, "a", byteArrayOf()) },
            packet { writeByte(2); item(0, "a", null); item(0, "A", null) },
            packet { writeByte(2); item(0, "a", null); item(0, "a/b", null) },
            packet { writeByte(7); repeat(7) { item(it, "a", null) } },
            packet { writeByte(1); item(0, ".ssh", null) },
            packet { writeByte(1); item(0, "\u00ff", null) },
            packet { writeByte(1); item(0, "x", ByteArray(ProjectRules.EACH + 1)) },
        )
        for (bytes in bad) {
            val target = CompatProjectTarget({ true }) { it.reply(bytes) }
            assertThrows(IOException::class.java) { target.snapshot("p") }
        }
        for (status in listOf(1, 2, 3, 4, 5, 6, 7, 255)) {
            val target = CompatProjectTarget({ true }) { it.reply(code = status) }
            assertThrows(IOException::class.java) { target.snapshot("p") }
            assertThrows(IOException::class.java) { target.publish("p", emptyMap()) }
        }
    }

    @Test fun rootAndEntryAliasesRefuseOnlyTheirOwnFrame() {
        val aliases = "é\u0000e\u0301\u0000".toByteArray()
        for (root in listOf("é", "e\u0301")) {
            val input = DataInputStream((header(aliases.size) + aliases + header(0)).inputStream())
            val out = ByteArrayOutputStream()
            val request = CompatProjectTarget.Request(root, null)
            assertEquals(2, request.exchange(input, DataOutputStream(out)).exitCode)
            assertEquals(20, out.size())
            assertEquals(0, CompatProtocol.readReply(input, 0).exitCode)
        }
        val body = packet {
            writeByte(2)
            for (leaf in listOf("é", "e\u0301")) {
                val bytes = leaf.toByteArray()
                writeByte(0); writeByte(bytes.size); writeInt(-1); write(bytes)
            }
        }
        val names = "测试\u0000".toByteArray()
        val start = header(names.size) + names + header(body.size) + body
        val input = DataInputStream((start + header(0)).inputStream())
        val request = CompatProjectTarget.Request("测试", null)
        assertEquals(2, request.exchange(input, DataOutputStream(ByteArrayOutputStream())).exitCode)
        assertEquals(0, CompatProtocol.readReply(input, 0).exitCode)
        assertThrows(java.io.EOFException::class.java) {
            request.exchange(DataInputStream(start.copyOf(start.size - 1).inputStream()), DataOutputStream(ByteArrayOutputStream()))
        }
    }

    @Test fun maximumDepthAndLeafBytesFitBothCwdAndEditor() {
        val leaf = "界".repeat(85)
        val cwd = "/home/" + List(6) { leaf }.joinToString("/")
        val path = "$cwd/$leaf"
        assertEquals(1797, path.toByteArray().size)
        assertEquals(path, CompatScript.resolvePath(leaf, cwd))
        assertTrue(CompatScript.frame(path, "编辑") != null)
        val frame = packet {
            writeInt(0x4f435331); writeInt(0); writeInt(cwd.toByteArray().size); writeInt(0); write(cwd.toByteArray())
        }
        assertEquals(cwd, CompatProtocol.readReply(DataInputStream(frame.inputStream()), 0).cwd)
    }

    @Test fun onlySuccessfulProjectSnapshotsCanExceedTheOriginalReplyLimit() {
        fun read(size: Int, code: Int = 0) = DataInputStream(header(size, code).inputStream())
        val snapshot = CompatProjectTarget.Request("p", null)
        val publish = CompatProjectTarget.Request("p", emptyMap())
        assertThrows(IOException::class.java) { snapshot.readFrom(read(CompatProjectTarget.MAX_BODY + 1)) }
        assertThrows(IOException::class.java) { snapshot.readFrom(read(65537, 1)) }
        assertThrows(IOException::class.java) { publish.readFrom(read(1)) }
        assertThrows(IOException::class.java) { CompatProtocol.readReply(read(65537), 0) }
    }

    @Test fun fragmentedBinaryReadsStopExactlyAtFrameBoundaryWithoutAvailable() {
        val data = ByteArray(1048579) { it.toByte() }
        val body = packet { writeByte(1); item(0, "x", data) }
        val raw = header(body.size) + body + header(0)
        val input = DataInputStream(object : ByteArrayInputStream(raw) {
            override fun available() = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                assertTrue(len <= 65536)
                return super.read(b, off, minOf(len, 107))
            }
        })
        val target = CompatProjectTarget({ true }) { it.readFrom(input) }
        assertArrayEquals(data, target.snapshot("p")["x"])
        assertEquals(0, CompatProtocol.readReply(input, 0).exitCode)
        assertEquals(-1, input.read())
    }

    @Test fun interruptedPublishStopsBetweenChunks() {
        val data = ByteArray(ProjectRules.EACH)
        val sink = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                assertTrue(len <= 65536)
                super.write(b, off, len)
                if (size() > 65536) Thread.currentThread().interrupt()
            }
        }
        val target = CompatProjectTarget({ true }) { request ->
            request.writeTo(DataOutputStream(sink))
            request.reply()
        }
        try {
            assertThrows(InterruptedIOException::class.java) { target.publish("p", mapOf("x" to data)) }
            assertTrue(sink.size() in 65537..131072)
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun projectShortcutRequiresExplicitSubmission() {
        val editor = CompatLineEditor()
        editor.feed("pro".toByteArray())
        assertEquals(CompatLineEditor.Edit, editor.feed(byteArrayOf(9)))
        assertEquals("projects", editor.text.trim())
        assertTrue(editor.feed(byteArrayOf(13)) is CompatLineEditor.Submit)
        assertEquals(CompatLineEditor.Edit, editor.paste("projects"))
        assertEquals("projects", editor.text)
    }
}
