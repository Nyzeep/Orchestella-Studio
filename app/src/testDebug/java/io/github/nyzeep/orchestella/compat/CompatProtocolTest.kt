package io.github.nyzeep.orchestella.compat

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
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
    fun commandPipesKeepArgumentAndBinaryDataSeparateAndRespectFinalFrame() {
        val frames = ByteArrayOutputStream()
        val payload = ByteArray(65536) { it.toByte() }
        val sql = "select ?1 || ' | ; > '"
        DataOutputStream(frames).use { out ->
            for ((app, arg, bytes) in listOf(Triple("base64", "", payload), Triple("query", sql, "OCA1".toByteArray()))) {
                out.writeInt(0x4f434131)
                out.writeInt(app.length)
                out.writeInt(arg.length)
                out.writeInt(bytes.size)
                out.writeBytes(app + arg)
                out.write(bytes)
            }
            out.writeInt(0x4f435331)
            out.writeInt(1)
            out.writeInt(5)
            out.writeInt(4)
            out.writeBytes("/homeOCS1")
        }
        val input = DataInputStream(frames.toByteArray().inputStream())
        val sent = ByteArrayOutputStream()
        val reply = CompatProtocol.command("sh a".toByteArray(), input, DataOutputStream(sent), System.nanoTime()) {
                tool, arg, data ->
            if (tool == LinuxApp.BASE64) {
                assertEquals(0, arg.size)
                assertArrayEquals(payload, data)
                CompatProtocol.Reply(0, byteArrayOf(0, -1), 0, "/home")
            } else {
                assertEquals(LinuxApp.QUERY, tool)
                assertEquals(sql, arg.decodeToString())
                assertEquals("OCA1", data.decodeToString())
                CompatProtocol.Reply(1, byteArrayOf(), 0, "/home")
            }
        }
        assertEquals(1, reply.exitCode)
        assertEquals("OCS1", reply.text().output)
        assertEquals(0, input.available())
        val result = DataInputStream(sent.toByteArray().inputStream())
        assertEquals(0x4f435431, result.readInt())
        assertEquals(4, result.readInt())
        assertEquals("sh a", ByteArray(4).also(result::readFully).decodeToString())
        assertEquals(0, result.readInt())
        assertEquals(2, result.readInt())
        assertEquals(255, result.readUnsignedShort())
        assertEquals(1, result.readInt())
        assertEquals(0, result.readInt())
        assertEquals(0, result.available())
    }

    @Test
    fun csvQueryAndInputKeepTheirOwnByteLengths() {
        val sql = "select sum(数量) from data where 数量 > 0".toByteArray()
        val csv = "数量,说明\r\n42,\"OCA1|OCS1\"\r\n".toByteArray()
        val frames = ByteArrayOutputStream()
        DataOutputStream(frames).use {
            it.writeInt(0x4f434131)
            it.writeInt(6)
            it.writeInt(sql.size)
            it.writeInt(csv.size)
            it.writeBytes("csvsql")
            it.write(sql)
            it.write(csv)
            it.writeInt(0x4f435331)
            it.writeInt(0)
            it.writeInt(5)
            it.writeInt(3)
            it.writeBytes("/home42\n")
        }
        val sent = ByteArrayOutputStream()
        val reply = CompatProtocol.command("sh report".toByteArray(), DataInputStream(frames.toByteArray().inputStream()),
            DataOutputStream(sent), System.nanoTime()) { tool, argument, data ->
            assertEquals(LinuxApp.CSVSQL, tool)
            assertArrayEquals(sql, argument)
            assertArrayEquals(csv, data)
            CompatProtocol.Reply(0, "42\n".toByteArray(), 0, "/home")
        }
        assertEquals("42", reply.text().output)
        assertArrayEquals("42\n".toByteArray(), sent.toByteArray().takeLast(3).toByteArray())
    }

    @Test
    fun cliFramesPreserveMultipleUtf8ArgsAndPipedStdin() {
        val frames = ByteArrayOutputStream()
        val argvRaw = "--github\u0000--fwiki-links\u0000".toByteArray(Charsets.UTF_8)
        val stdinBytes = "# 标题\n".toByteArray(Charsets.UTF_8)
        DataOutputStream(frames).use { out ->
            out.writeInt(0x4f434331) // OCC1
            out.writeInt("md2html".length)
            out.writeInt(2) // argc
            out.writeInt(argvRaw.size)
            out.writeInt(stdinBytes.size)
            out.writeBytes("md2html")
            out.write(argvRaw)
            out.write(stdinBytes)
            val htmlBytes = "<h1>标题</h1>\n".toByteArray(Charsets.UTF_8)
            out.writeInt(0x4f434131) // OCA1 sha3sum downstream
            out.writeInt("sha3sum".length)
            out.writeInt(0)
            out.writeInt(htmlBytes.size)
            out.writeBytes("sha3sum")
            out.write(htmlBytes)
            out.writeInt(0x4f435331) // OCS1 final
            out.writeInt(0)
            out.writeInt(5)
            out.writeInt(4)
            out.writeBytes("/homeOK!\n")
        }
        val sent = ByteArrayOutputStream()
        val seenCli = mutableListOf<Triple<UpstreamCliApp, List<String>, String>>()
        val reply = CompatProtocol.command(
            "echo '# 标题' | md2html --github --fwiki-links | sha3sum".toByteArray(Charsets.UTF_8),
            DataInputStream(frames.toByteArray().inputStream()),
            DataOutputStream(sent),
            System.nanoTime(),
            cliStage = { app, args, data ->
                seenCli.add(Triple(app, args, data.decodeToString()))
                CompatProtocol.Reply(0, "<h1>标题</h1>\n".toByteArray(Charsets.UTF_8), 0, "/home")
            },
        ) { tool, _, data ->
            assertEquals(LinuxApp.SHA3SUM, tool)
            assertEquals("<h1>标题</h1>\n", data.decodeToString())
            CompatProtocol.Reply(0, "OK!\n".toByteArray(), 0, "/home")
        }
        assertEquals(0, reply.exitCode)
        assertEquals("OK!", reply.text().output)
        assertEquals(
            listOf(Triple(UpstreamCliApp.MD2HTML, listOf("--github", "--fwiki-links"), "# 标题\n")),
            seenCli,
        )
    }

    @Test
    fun invalidCliFramesNeverReachTheLauncher() {
        fun sendCli(id: String, argc: Int, argv: ByteArray, size: Int, withHandler: Boolean = true) {
            val frames = ByteArrayOutputStream()
            DataOutputStream(frames).use {
                it.writeInt(0x4f434331)
                it.writeInt(id.length)
                it.writeInt(argc)
                it.writeInt(argv.size)
                it.writeInt(size)
                it.writeBytes(id)
                it.write(argv)
            }
            assertThrows(IOException::class.java) {
                CompatProtocol.command(
                    "x".toByteArray(),
                    DataInputStream(frames.toByteArray().inputStream()),
                    DataOutputStream(ByteArrayOutputStream()),
                    0L,
                    cliStage = if (withHandler) { _, _, _ -> error("unexpected cli launch") } else null,
                ) { _, _, _ -> error("unexpected framed launch") }
            }
        }
        sendCli("md2html", 0, ByteArray(0), 0, withHandler = false) // no cliStage opted in
        sendCli("sh", 0, ByteArray(0), 0) // unknown CLI tool
        sendCli("../md2html", 0, ByteArray(0), 0) // path traversal
        sendCli("md2html", 17, ByteArray(17), 0) // argc > 16
        sendCli("md2html", 1, "--github".toByteArray(), 0) // missing trailing NUL
        sendCli("md2html", 2, "--github\u0000".toByteArray(), 0) // count mismatch
        sendCli("md2html", 0, "\u0000".toByteArray(), 0) // argc==0 with non-empty argv
        sendCli("md2html", 1, ("a".repeat(513) + "\u0000").toByteArray(), 0) // single arg > 512
        sendCli("md2html", 1, "--github\u0000".toByteArray(), 65537) // stdin > 64 KiB
    }

    @Test
    fun invalidAppFramesNeverReachTheLauncher() {
        for ((id, arg, size) in listOf(
            Triple("../sql", 0, 0), Triple("sh", 0, 0), Triple("sqlfuncs", 0, 0),
            Triple("query", 0, 0), Triple("query", 4097, 0), Triple("sql", 1, 0),
            Triple("csvsql", 0, 0), Triple("csvsql", 4097, 1), Triple("csvsql", 1, 65537),
            Triple("base64", 0, 65537), Triple("sha3sum", 0, -1), Triple("query", 1, 1),
        )) {
            val frames = ByteArrayOutputStream()
            DataOutputStream(frames).use {
                it.writeInt(0x4f434131)
                it.writeInt(id.length)
                it.writeInt(arg)
                it.writeInt(size)
                it.writeBytes(id)
            }
            assertThrows(IOException::class.java) {
                CompatProtocol.command("x".toByteArray(), DataInputStream(frames.toByteArray().inputStream()),
                    DataOutputStream(ByteArrayOutputStream()), 0L) { _, _, _ -> error("unexpected launch") }
            }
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
