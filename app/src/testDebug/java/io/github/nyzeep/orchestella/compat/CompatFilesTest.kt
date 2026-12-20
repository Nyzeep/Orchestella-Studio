package io.github.nyzeep.orchestella.compat

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompatFilesTest {
    @Test fun listReadAndEmptyCreateAreDifferentRequests() {
        val name = "input.dat"
        for ((leaf, data) in listOf(null to null, name to null, name to byteArrayOf(),
            name to ByteArray(65536) { it.toByte() })) {
            val frame = requireNotNull(CompatFiles.frame(leaf, data))
            val input = DataInputStream(frame.inputStream())
            assertEquals(0x4f435831, input.readInt())
            assertEquals(leaf.orEmpty().length, input.readInt())
            assertEquals(data?.size ?: -1, input.readInt())
            assertArrayEquals(leaf.orEmpty().toByteArray(), ByteArray(leaf.orEmpty().length).also(input::readFully))
            assertArrayEquals(data ?: byteArrayOf(), input.readBytes())
        }
        assertNull(CompatFiles.frame(null, byteArrayOf()))
        assertNull(CompatFiles.frame(name, ByteArray(65537)))
    }

    @Test fun untrustedNamesCannotBecomeCommandsOrPaths() {
        val valid = listOf("0.dat", "A_1-L.lua", "a".repeat(60))
        val rejected = listOf("", "-f", ".secret", ".", "..", "a..b", "a.", "../dir", "/tmp/a",
            "dir/a", "dir\\a", "x > y", "x;id", "a\u0000b", "x\ny", "a".repeat(61), "中文", "x\u202e")
        for (name in rejected) {
            assertNull(name, CompatFiles.frame(name))
            assertNull(name, CompatFiles.frame(name, byteArrayOf(0)))
        }
        val listing = (valid.reversed() + rejected.filterNot { '\n' in it } + valid)
            .joinToString("\n", postfix = "\n").toByteArray()
        assertEquals(valid, CompatFiles.entries(listing))
        assertTrue(CompatFiles.entries(byteArrayOf()).isEmpty())
    }

    @Test fun rawReplyPreservesInvalidUtf8NulsAndTrailingNewlines() {
        val data = ByteArray(65536) { it.toByte() }.apply { this[lastIndex] = 10 }
        val frames = ByteArrayOutputStream()
        DataOutputStream(frames).use { out ->
            for (bytes in listOf(data, byteArrayOf(), "done\n".toByteArray())) {
                out.writeInt(0x4f435331)
                out.writeInt(0)
                out.writeInt(4)
                out.writeInt(bytes.size)
                out.writeBytes("/tmp")
                out.write(bytes)
            }
        }
        val input = DataInputStream(frames.toByteArray().inputStream())
        val first = CompatProtocol.readReply(input, System.nanoTime())
        assertArrayEquals(data, first.data)
        assertEquals(1, first.text(preserveOutput = true).exitCode)
        assertArrayEquals(byteArrayOf(), CompatProtocol.readReply(input, System.nanoTime()).data)
        assertEquals("done", CompatProtocol.read(input, System.nanoTime()).output)
        assertEquals(0, input.available())
    }

    @Test fun hintsUseAbsolutePathsAndDoNotSubmitCommands() {
        val path = VulkanSeries.PATH
        assertTrue(CompatFiles.instructions(path, 10).contains("wc -c $path"))
        assertTrue(CompatFiles.instructions(path, 10).contains("vkview"))
        assertTrue(CompatFiles.instructions(CompatScript.PATH, 5).contains("edit ${CompatScript.PATH}"))
        val editor = CompatLineEditor()
        editor.feed("fil".toByteArray())
        editor.feed(byteArrayOf(9))
        assertEquals("files", editor.text.trim())
        assertTrue(editor.feed(byteArrayOf(13)) is CompatLineEditor.Submit)
    }
}
