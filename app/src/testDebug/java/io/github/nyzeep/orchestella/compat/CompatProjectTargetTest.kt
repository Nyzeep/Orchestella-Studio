package io.github.nyzeep.orchestella.compat

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CompatProjectTargetTest {
    private fun reply(bytes: ByteArray = byteArrayOf(), code: Int = 0) =
        CompatProtocol.Reply(code, bytes, 0, "/tmp")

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
        val target = CompatProjectTarget({ true }) { frame, snapshot ->
            val input = DataInputStream(frame.inputStream())
            assertEquals(0x4f435031, input.readInt())
            assertEquals(4, input.readInt())
            assertEquals(if (snapshot) -1 else body.size, input.readInt())
            assertArrayEquals("Demo".toByteArray(), ByteArray(4).also(input::readFully))
            assertArrayEquals(if (snapshot) byteArrayOf() else body, input.readBytes())
            if (snapshot) reply(body) else reply()
        }
        assertEquals("lite", target.bindingKey)
        assertEquals("/home", target.basePath)
        target.publish("Demo", files)
        val read = target.snapshot("Demo")
        assertEquals(files.keys, read.keys)
        files.forEach { (name, bytes) -> assertArrayEquals(name, bytes, read[name]) }
    }

    @Test fun emptyAndMaximumSizeProjectsHaveDifferentBodiesFromReadRequests() {
        val data = ByteArray(65536) { it.toByte() }
        val large = (1..64).associate { it.toString().padStart(60, '0') to if (it <= 3) data else null }
        var body = byteArrayOf()
        val target = CompatProjectTarget({ true }) { frame, snapshot ->
            if (snapshot) reply(body) else {
                body = frame.copyOfRange(13, frame.size)
                reply()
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

    @Test fun rejectsBadPathsBeforeTransportAndStaleSessionsBeforeAndAfterTransfer() {
        var calls = 0
        var live = true
        val target = CompatProjectTarget({ live }) { _, _ ->
            calls++
            live = false
            reply()
        }
        for (name in listOf("", ".gitignore", ".editorconfig", "../p", "p/a", "x\u0000", "p > out")) {
            assertThrows(IOException::class.java) { target.publish(name, emptyMap()) }
            assertThrows(IOException::class.java) { target.snapshot(name) }
        }
        for (bad in listOf(mapOf("a/b" to null), mapOf("a" to null, "A" to null), mapOf(".env" to null),
            mapOf("invalid" to ByteArray(65537)), mapOf("a" to byteArrayOf(), "a/b" to null))) {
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
            byteArrayOf(), byteArrayOf(65), good.copyOf(good.size - 1), good + byteArrayOf(0),
            packet { writeByte(1); item(1, "x", null) },
            packet { writeByte(2); item(0, "a", byteArrayOf()); item(1, "x", null) },
            packet { writeByte(2); item(0, "a", null); item(0, "a", byteArrayOf()) },
            packet { writeByte(2); item(0, "a", null); item(0, "A", null) },
            packet { writeByte(2); item(0, "a", null); item(0, "a/b", null) },
            packet { writeByte(7); repeat(7) { item(it, "a", null) } },
            packet { writeByte(1); item(0, ".ssh", null) },
            packet { writeByte(1); item(0, "\u00ff", null) },
            packet { writeByte(1); item(0, "x", ByteArray(65537)) },
        )
        for (bytes in bad) {
            val target = CompatProjectTarget({ true }) { _, _ -> reply(bytes) }
            assertThrows(IOException::class.java) { target.snapshot("p") }
        }
        for (status in listOf(1, 2, 3, 4, 5, 6, 7, 255)) {
            val target = CompatProjectTarget({ true }) { _, _ -> reply(good, status) }
            assertThrows(IOException::class.java) { target.snapshot("p") }
            assertThrows(IOException::class.java) { target.publish("p", emptyMap()) }
        }
    }

    @Test fun onlySuccessfulProjectSnapshotsCanExceedTheOriginalReplyLimit() {
        fun read(size: Int, snapshot: Boolean, code: Int = 0) = CompatProtocol.readReply(
            DataInputStream(packet {
                writeInt(0x4f435331)
                writeInt(code)
                writeInt(1)
                writeInt(size)
                writeBytes("/")
                write(ByteArray(size))
            }.inputStream()), 0, projectSnapshot = snapshot,
        )
        val max = CompatProjectTarget.MAX_BODY
        assertEquals(max, read(max, true).data.size)
        assertThrows(IOException::class.java) { read(max + 1, true) }
        assertThrows(IOException::class.java) { read(65537, true, 1) }
        assertThrows(IOException::class.java) { read(65537, false) }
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
