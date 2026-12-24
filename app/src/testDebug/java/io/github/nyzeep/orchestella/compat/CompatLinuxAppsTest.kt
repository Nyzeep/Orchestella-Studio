// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.compat

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class CompatLinuxAppsTest {
    @Test fun commandsPreserveSqlOperatorsAndOnlyPipeBytesBetweenPackagedTools() {
        val sql = "select 'a|b', 9 > 4, 2 < 3"
        assertEquals(sql, LinuxRequest.parse("sql $sql", "/home")?.text)
        val home = CompatFiles.HOME
        val request = requireNotNull(LinuxRequest.parse("gunzip < '中文 file.gz' | json | crc32 > ../sum", "$home/p"))
        assertEquals(listOf("gunzip", "json", "crc32"), request.stages.map { it.command })
        assertEquals("$home/p/中文 file.gz", request.input)
        assertEquals("$home/sum", request.output)
        assertNull(request.text)
        for (line in listOf("gzip < a", "gzip < a >> b", "gunzip < f | sh", "sql < /etc/a",
            "crc32 < a | ../sql", "json < p | crc32 x", "json < p > $home/p", "gunzip < a > x;id",
            "gunzip < a > ./a", "crc32 < a |", "gunzip < ../secret", "./gzip < a > b", "ldd /tmp/a",
            "csvsql < sales.csv", "gunzip < sales.csv.gz | csvsql", "csvsql 'select * from data' < sales.csv")) {
            assertNull(line, LinuxRequest.parse(line, "/home"))
        }
    }

    @Test fun csvFilesSuggestAReadOnlyPreviewAndCompleteThePackagedCommand() {
        val file = "${CompatFiles.HOME}/sales.CSV"
        assertTrue(CompatFiles.instructions(file, 42).contains("csvsql 'select * from data limit 5' < $file"))
        val editor = CompatLineEditor()
        editor.feed("csv".toByteArray())
        editor.feed(byteArrayOf(9))
        assertEquals("csvsql ", editor.text)
        assertEquals(setOf(LinuxApp.QUERY, LinuxApp.CSVSQL), LinuxApp.entries.filter { it.needsQuery }.toSet())
    }

    @Test fun binaryFramesHaveNoCommandSyntaxAndDistinguishAnEmptyFileFromARead() {
        val name = "/tmp/测试.gz"
        for (data in listOf(null, byteArrayOf(), byteArrayOf(0, -1, 10, 59), ByteArray(65536))) {
            val input = DataInputStream(requireNotNull(LinuxRequest.frame(name, data)).inputStream())
            assertEquals(0x4f434231, input.readInt())
            assertEquals(name.toByteArray().size, input.readInt())
            assertEquals(data?.size ?: -1, input.readInt())
            assertArrayEquals(name.toByteArray(), ByteArray(name.toByteArray().size).also(input::readFully))
            assertArrayEquals(data ?: byteArrayOf(), input.readBytes())
        }
        assertNull(LinuxRequest.frame("/tmp/sub/../x", null))
        assertNull(LinuxRequest.frame(name, ByteArray(65537)))
    }

    @Test fun installedElfGraphIsTransitiveAndIsolatedPerApplication() {
        val bin = System.getenv("ORCHESTELLA_COMPAT_BIN_DIR")
        assumeTrue(System.getProperty("os.name") == "Linux" && !bin.isNullOrBlank())
        val dir = Files.createTempDirectory("compat-elf").toFile()
        try {
            fun image(id: String) = File(dir, "liborchestella_$id.so")
            fun install(id: String) {
                val file = image(id)
                File(bin, file.name).copyTo(file)
                assertTrue(file.setExecutable(true))
                assertTrue(file.setWritable(false, false))
            }
            for (id in listOf("musl", "sqlite", "sqlfuncs", "gzstream", "zlib") +
                LinuxApp.entries.map { it.command }) install(id)
            fun inspect(app: LinuxApp) = CompatLinuxImages.inspect(dir, app).dependencies.toSet()
            assertThrows(IOException::class.java) { inspect(LinuxApp.JSON) }
            assertTrue(dir.setWritable(false, false))
            assumeTrue(!dir.canWrite())
            assertEquals(setOf("sqlite", "gzstream", "zlib", "musl"), inspect(LinuxApp.JSON))
            assertEquals(setOf("gzstream", "zlib", "musl"), inspect(LinuxApp.GZIP))
            assertEquals(setOf("gzstream", "zlib", "musl"), inspect(LinuxApp.GUNZIP))
            assertEquals(setOf("zlib", "musl"), inspect(LinuxApp.CRC32))
            for (tool in listOf(LinuxApp.SQL, LinuxApp.QUERY, LinuxApp.CSVSQL,
                LinuxApp.BASE64, LinuxApp.UNBASE64, LinuxApp.SHA3SUM))
                assertEquals(setOf("sqlfuncs", "sqlite", "musl"), inspect(tool))
            assertTrue(dir.setWritable(true))
            assertTrue(image("zlib").delete())
            assertTrue(dir.setWritable(false, false))
            assertTrue(assertThrows(IOException::class.java) { inspect(LinuxApp.JSON) }.message!!.contains("zlib"))
            assertEquals(setOf("sqlfuncs", "sqlite", "musl"), inspect(LinuxApp.SQL))
            assertTrue(dir.setWritable(true))
            Files.createSymbolicLink(image("zlib").toPath(), image("sqlite").toPath())
            assertTrue(dir.setWritable(false, false))
            assertThrows(IOException::class.java) { inspect(LinuxApp.CRC32) }
            assertTrue(dir.setWritable(true))
            assertTrue(image("zlib").delete())
            image("sqlite").copyTo(image("zlib"))
            assertTrue(image("zlib").setExecutable(true))
            assertTrue(image("zlib").setWritable(false, false))
            assertTrue(dir.setWritable(false, false))
            assertThrows(IOException::class.java) { inspect(LinuxApp.JSON) }
        } finally {
            dir.setWritable(true)
            dir.deleteRecursively()
        }
    }
}
