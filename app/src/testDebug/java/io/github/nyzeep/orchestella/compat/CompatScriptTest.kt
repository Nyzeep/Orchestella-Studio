package io.github.nyzeep.orchestella.compat

import java.io.DataInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CompatScriptTest {
    @Test fun sourceAndFileNameHaveIndependentByteLengths() {
        val path = "/tmp/中文 script.lua"
        val sample = "print('你好 > foo | wc')\nprint(\"b\")\n"
        for (source in listOf(sample, "", null)) {
            val frame = requireNotNull(CompatScript.frame(path, source))
            val input = DataInputStream(frame.inputStream())
            assertEquals(0x4f434631, input.readInt())
            assertEquals(path.toByteArray().size, input.readInt())
            val payload = source.orEmpty().toByteArray()
            assertEquals(if (source == null) -1 else payload.size, input.readInt())
            assertArrayEquals(path.toByteArray(), ByteArray(path.toByteArray().size).also { input.readFully(it) })
            assertArrayEquals(payload, input.readBytes())
        }
    }

    @Test fun boundsAreInBytesAndFilesMayBeEmpty() {
        val max = "汉".repeat(21845) + "a"
        assertEquals(65536, CompatScript.sourceBytes(max)?.size)
        assertNull(CompatScript.frame(CompatScript.PATH, max + "b"))
        assertEquals(0, CompatScript.sourceBytes("")?.size)
        assertNull(CompatScript.sourceBytes("x\u0000y"))
        assertNull(CompatScript.sourceBytes("\ud800"))
    }

    @Test fun pathsStayInMappedWritableDirectoriesAndRunAsOneArgument() {
        val cwd = "/tmp/work"
        val path = "/tmp/hello world.lua"
        assertEquals(path, CompatScript.resolvePath("'../hello world.lua'", cwd))
        assertEquals("lua '$path'", CompatScript.runCommand(path))
        assertEquals("sh '/tmp/report.sh'", CompatScript.runCommand("/tmp/report.sh"))
        assertEquals("sql < '/tmp/my data.sql'", CompatScript.runCommand("/tmp/my data.sql"))
        assertEquals("json < '/tmp/data.json'", CompatScript.runCommand("/tmp/data.json"))
        assertNull(CompatScript.runCommand("/etc/unsafe.sql"))
        assertEquals("/tmp/work/文本", CompatScript.resolvePath("文本", cwd))
        assertNull(CompatScript.runCommand("/tmp/readme.txt"))
        for (name in listOf("/etc/x", "/tmp/", "/tmp", ".", "..", "../..", "../../../tmp/a",
            "/tmp/file.lua' | wc", "x\n", "x>out", "x;id", "x".repeat(256), "\ud800")) {
            assertNull(name, CompatScript.resolvePath(name, cwd))
        }
        assertNull(CompatScript.frame("relative", "test"))
        assertNull(CompatScript.frame("/tmp/../tmp/file", "test"))
    }
}
