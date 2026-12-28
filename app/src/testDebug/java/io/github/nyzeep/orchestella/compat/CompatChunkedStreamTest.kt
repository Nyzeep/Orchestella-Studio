// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.compat

import io.github.nyzeep.orchestella.ProjectRules
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CompatChunkedStreamTest {
    private fun ocs1(code: Int, body: ByteArray = byteArrayOf(), cwd: String = "/home"): ByteArray =
        ByteArrayOutputStream().apply {
            DataOutputStream(this).use { out ->
                out.writeInt(0x4f435331)
                out.writeInt(code)
                val cwdBytes = cwd.toByteArray(Charsets.UTF_8)
                out.writeInt(cwdBytes.size)
                out.writeInt(body.size)
                out.write(cwdBytes)
                out.write(body)
            }
        }.toByteArray()

    private fun intBytes(v: Int): ByteArray = ByteArrayOutputStream().apply {
        DataOutputStream(this).writeInt(v)
    }.toByteArray()

    @Test fun streamRequestAllowsOnlyMinigzipAndMd2htmlWithExplicitCreateOnlyFiles() {
        val okGz = CompatStreamRequest.parse("apps --stream minigzip < big.md > big.md.gz", "${CompatFiles.HOME}/p")
        assertTrue(okGz is CompatStreamRequest.ParseResult.Valid)
        val gzReq = (okGz as CompatStreamRequest.ParseResult.Valid).request
        assertEquals(UpstreamCliApp.MINIGZIP, gzReq.app)
        assertEquals("${CompatFiles.HOME}/p/big.md", gzReq.input)
        assertEquals("${CompatFiles.HOME}/p/big.md.gz", gzReq.output)

        val okGunz = CompatStreamRequest.parse("apps --stream minigzip -d < big.md.gz > big.md", "/home")
        assertTrue(okGunz is CompatStreamRequest.ParseResult.Valid)
        assertEquals(listOf("-d"), (okGunz as CompatStreamRequest.ParseResult.Valid).request.args)

        val okMd = CompatStreamRequest.parse("apps --stream md2html --github < 'doc 1.md' > out.html", "/tmp")
        assertTrue(okMd is CompatStreamRequest.ParseResult.Valid)
        assertEquals(UpstreamCliApp.MD2HTML, (okMd as CompatStreamRequest.ParseResult.Valid).request.app)

        assertTrue(CompatStreamRequest.parse("echo hi", "/home") is CompatStreamRequest.ParseResult.NotStream)
        for (bad in listOf(
            "apps --stream",
            "apps --stream lua54 -e 'print(1)' < a > b",
            "apps --stream sql < a > b",
            "apps --stream csvsql 'select 1' < a > b",
            "apps --stream json < a > b",
            "apps --stream minigzip < a >> b",
            "apps --stream minigzip < a",
            "apps --stream minigzip > b",
            "apps --stream minigzip < a > a",
            "apps --stream md2html < a | sha3sum > b",
            "apps --stream md2html < /etc/passwd > out.html",
            "apps --stream md2html < a > ../escape",
            "apps --stream minigzip " + "x ".repeat(17) + "< a > b",
            "apps --stream minigzip " + "a".repeat(513) + " < a > b",
        )) {
            assertTrue(bad, CompatStreamRequest.parse(bad, "/home") is CompatStreamRequest.ParseResult.Invalid)
        }
        val caps = CompatStreamRequest.formatCapabilities()
        assertTrue(caps.contains("minigzip") && caps.contains("md2html"))
        assertTrue(caps.contains("lua54") && caps.contains("csvsql") && caps.contains("json"))
    }

    @Test fun cliDiagnosticPreservesFirstErrorAcrossEarlyEpipeAndOverflow() {
        // Exact R15 first-APK regression: md2html --nope exits 1 with stderr while stdin write hits EPIPE.
        val epipe = CliRunDiagnostic(
            manifestId = "md2html",
            stdinWriteError = "Broken pipe",
            exitCode = 1,
            stderrBytes = "Illegal option: --nope\nUse --help for more info.\n".toByteArray(),
            reaped = true,
        ).resolve()
        assertEquals(1, epipe.exitCode)
        assertEquals("exit", epipe.firstErrorStage)
        assertTrue(epipe.payload.toString(Charsets.UTF_8).contains("Illegal option: --nope"))
        assertFalse(epipe.payload.toString(Charsets.UTF_8).contains("执行中断"))

        // Stdout overflow kills child (137), must report output_limit rather than timeout 124.
        val overflow = CliRunDiagnostic(
            manifestId = "minigzip",
            stdoutOverflow = true,
            outputLimitBytes = CompatFiles.LIMIT,
            exitCode = 137,
            reaped = true,
        ).resolve()
        assertEquals(1, overflow.exitCode)
        assertEquals("output_limit", overflow.firstErrorStage)
        assertTrue(overflow.payload.toString(Charsets.UTF_8).contains("64 KiB"))

        val overflow4m = CliRunDiagnostic(
            manifestId = "minigzip",
            stdoutOverflow = true,
            outputLimitBytes = ProjectRules.EACH,
            exitCode = 137,
            reaped = true,
        ).resolve()
        assertEquals(1, overflow4m.exitCode)
        assertTrue(overflow4m.payload.toString(Charsets.UTF_8).contains("4 MiB"))

        // Exit 0 with broken stdin write must NOT silently claim complete delivery.
        val brokenOk = CliRunDiagnostic(
            manifestId = "md2html",
            stdinWriteError = "Broken pipe",
            exitCode = 0,
            stdoutBytes = "ok".toByteArray(),
            reaped = true,
        ).resolve()
        assertEquals(1, brokenOk.exitCode)
        assertEquals("stdin_pipe", brokenOk.firstErrorStage)
        val failedRead = CliRunDiagnostic("md2html", exitCode = 0, stdoutReadFailed = true).resolve()
        assertEquals(1, failedRead.exitCode)
        assertEquals("stdout_pipe", failedRead.firstErrorStage)

        // Loader / timeout / start / args precedence.
        assertEquals("start", CliRunDiagnostic("md2html", startError = "no exec", exitCode = 1).resolve().firstErrorStage)
        assertEquals("args", CliRunDiagnostic("md2html", argsError = "bad arg", exitCode = 1).resolve().firstErrorStage)
        assertEquals(122, CliRunDiagnostic("md2html", exitCode = 122, stderrBytes = "bad elf".toByteArray()).resolve().exitCode)
        assertEquals(124, CliRunDiagnostic("md2html", exitCode = 124).resolve().exitCode)
    }

    @Test fun chunkedReadAndWriteCover65535To4MiBAndReject4MiBPlusOne() {
        for (size in listOf(0, 65535, 65536, 65537, 256 * 1024, 1024 * 1024, ProjectRules.EACH)) {
            val payload = ByteArray(size) { (it * 31 + 7).toByte() }
            // Mock OCR1 reply stream: [total][chunks...][eof]
            val readWire = ByteArrayOutputStream().apply {
                write(ocs1(0, intBytes(size)))
                var off = 0
                while (off < size) {
                    val len = minOf(size - off, CompatChunkedStream.CHUNK_BYTES)
                    write(ocs1(0, payload.copyOfRange(off, off + len)))
                    off += len
                }
                write(ocs1(0, byteArrayOf()))
            }.toByteArray()
            val reqOut = ByteArrayOutputStream()
            val collected = ByteArrayOutputStream()
            val readRes = CompatChunkedStream.readTo(
                DataInputStream(readWire.inputStream()),
                DataOutputStream(reqOut),
                "${CompatFiles.HOME}/p/blob",
            ) { buf, off, len -> collected.write(buf, off, len) }
            assertEquals("size=$size", 0, readRes.exitCode)
            assertEquals("size=$size", size.toLong(), readRes.bytes)
            assertArrayEquals("size=$size", payload, collected.toByteArray())
            val reqIn = DataInputStream(reqOut.toByteArray().inputStream())
            assertEquals(CompatChunkedStream.MAGIC_READ, reqIn.readInt())

            // Mock OCW1 ack + final ok
            val writeWire = ocs1(0) + ocs1(0)
            val writeOut = ByteArrayOutputStream()
            val writeRes = CompatChunkedStream.writeFrom(
                DataInputStream(writeWire.inputStream()),
                DataOutputStream(writeOut),
                "${CompatFiles.HOME}/p/out",
                size.toLong(),
                ByteArrayInputStream(payload),
            )
            assertEquals("size=$size", 0, writeRes.exitCode)
            assertEquals("size=$size", size.toLong(), writeRes.bytes)
            val wIn = DataInputStream(writeOut.toByteArray().inputStream())
            assertEquals(CompatChunkedStream.MAGIC_WRITE, wIn.readInt())
            assertEquals("${CompatFiles.HOME}/p/out".length, wIn.readInt())
            assertEquals(size, wIn.readInt())
            assertEquals("${CompatFiles.HOME}/p/out", ByteArray("${CompatFiles.HOME}/p/out".length).also(wIn::readFully).decodeToString())
            val reassembled = ByteArrayOutputStream()
            while (reassembled.size() < size) {
                val cLen = wIn.readInt()
                assertTrue(cLen in 1..CompatChunkedStream.CHUNK_BYTES)
                reassembled.write(ByteArray(cLen).also(wIn::readFully))
            }
            assertArrayEquals("size=$size", payload, reassembled.toByteArray())
            assertEquals(0, wIn.available())
        }

        // 4 MiB + 1 rejected before touching wire.
        val overOut = ByteArrayOutputStream()
        val overRes = CompatChunkedStream.writeFrom(
            DataInputStream(byteArrayOf().inputStream()),
            DataOutputStream(overOut),
            "${CompatFiles.HOME}/p/too-big",
            ProjectRules.EACH.toLong() + 1L,
            ByteArrayInputStream(byteArrayOf()),
        )
        assertEquals(CompatFiles.TOO_LARGE, overRes.exitCode)
        assertEquals(0, overOut.size())

        // Cancel mid-stream sends chunkLen == 0 abort sentinel and cleans up.
        val cancelWire = ocs1(0) + ocs1(1, "Stream cancelled".toByteArray())
        val cancelOut = ByteArrayOutputStream()
        var reads = 0
        val cancelRes = CompatChunkedStream.writeFrom(
            DataInputStream(cancelWire.inputStream()),
            DataOutputStream(cancelOut),
            "${CompatFiles.HOME}/p/cancel",
            128 * 1024L,
            ByteArrayInputStream(ByteArray(128 * 1024)),
            cancelled = { reads++ >= 1 },
        )
        assertEquals(1, cancelRes.exitCode)
        assertEquals(1, cancelRes.chunks)
        assertTrue(cancelRes.message.contains("cancelled", ignoreCase = true))
        val cIn = DataInputStream(cancelOut.toByteArray().inputStream())
        cIn.readInt(); cIn.readInt(); cIn.readInt(); cIn.skipBytes("${CompatFiles.HOME}/p/cancel".length)
        val firstChunk = cIn.readInt()
        assertEquals(CompatChunkedStream.CHUNK_BYTES, firstChunk)
        cIn.skipBytes(firstChunk)
        assertEquals(0, cIn.readInt()) // abort sentinel!
    }

    @Test fun growingSpoolIsNeverPublishedAsAnEmptyOrTruncatedResult() {
        for (length in listOf(0, 65536, 65537, 4 * 1024 * 1024)) {
            val ack = DataInputStream((ocs1(0) + ocs1(1)).inputStream())
            val wire = ByteArrayOutputStream()
            val result = CompatChunkedStream.writeFrom(
                ack, DataOutputStream(wire), "${CompatFiles.HOME}/out", length.toLong(),
                ByteArray(length + 1).inputStream(),
            )
            assertTrue(result.exitCode != 0)
            if (length == 0) {
                assertEquals(0, wire.size())
            } else {
                assertTrue(result.bytes < length)
                assertEquals(0, ack.available())
                assertArrayEquals(intBytes(0), wire.toByteArray().takeLast(4).toByteArray())
            }
        }
    }

    @Test fun localReadFailureAbortsAndDrainsBeforeReusingBroker() {
        val ack = DataInputStream((ocs1(0) + ocs1(1) + ocs1(0, "ok".toByteArray())).inputStream())
        val wire = ByteArrayOutputStream()
        val bad = object : java.io.InputStream() {
            override fun read(): Int = throw IOException("cache read failure")
        }
        val result = CompatChunkedStream.writeFrom(ack, DataOutputStream(wire), "${CompatFiles.HOME}/x", 128, bad)
        assertEquals(1, result.exitCode)
        assertEquals("ok", CompatProtocol.readReply(ack, 0).text().output)
        assertArrayEquals(intBytes(0), wire.toByteArray().takeLast(4).toByteArray())
        wire.reset()
        assertEquals(1, CompatChunkedStream.writeFrom(
            ack, DataOutputStream(wire), "${CompatFiles.HOME}/empty", 0, byteArrayOf().inputStream(), { true },
        ).exitCode)
        assertEquals(0, wire.size())
    }

    @Test fun malformedAcksAndTruncatedInputMustDisconnectEvenAfterBrokenStdin() {
        val wire = ByteArrayOutputStream()
        assertThrows(IOException::class.java) {
            CompatChunkedStream.writeFrom(
                DataInputStream((ocs1(0, byteArrayOf(1)) + ocs1(0)).inputStream()),
                DataOutputStream(wire), "${CompatFiles.HOME}/x", 0, byteArrayOf().inputStream(),
            )
        }
        val temp = Files.createTempDirectory("compat-truncated").toFile()
        val request = CompatStreamRequest(UpstreamCliApp.MD2HTML, listOf("--nope"), "${CompatFiles.HOME}/x", "${CompatFiles.HOME}/y")
        try {
            val truncated = ocs1(0, intBytes(65537)) + ocs1(0, ByteArray(65536))
            assertThrows(IOException::class.java) {
                CompatChunkedStream.execute(
                    DataInputStream(truncated.inputStream()), DataOutputStream(wire), request, temp, { false },
                    { _, _ -> ProcessBuilder(
                        File(System.getProperty("java.home"), "bin/java").absolutePath, "-version",
                    ).start().also { it.waitFor() } }, {},
                )
            }
            assertTrue(temp.listFiles()!!.isEmpty())
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test fun spoolBoundedStopsAtLimitAndLeavesNoTempFileAfterExecuteFailure() {
        val tempDir = Files.createTempDirectory("compat-spool-test").toFile()
        try {
            val okSpool = CompatChunkedStream.reserve(tempDir)
            val sink = java.nio.channels.Channels.newOutputStream(okSpool)
            okSpool.use {
                val bytes = ByteArray(1024)
                val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                assertEquals(1024L, CompatChunkedStream.spoolBounded(bytes.inputStream(), sink, 1024))
                assertTrue(CompatChunkedStream.verify(it, 1024, sha) { false })
                it.write(java.nio.ByteBuffer.wrap(byteArrayOf(1)), 0L)
                assertFalse(CompatChunkedStream.verify(it, 1024, sha) { false })
            }
            assertThrows(IOException::class.java) { CompatChunkedStream.spoolBounded(byteArrayOf(1).inputStream(), sink) }
            assertNull(CompatChunkedStream.spoolBounded(ByteArray(1025).inputStream(), ByteArrayOutputStream(), 1024))
            if (File.separatorChar == '/') {
                val link = Files.createSymbolicLink(tempDir.toPath().resolve("alias"), tempDir.toPath())
                assertThrows(IOException::class.java) { CompatChunkedStream.reserve(link.toFile()).close() }
                Files.delete(link)
            }

            // End-to-end execute failure (broker refuses missing file) leaves 0 temp files in spoolDir.
            val req = (CompatStreamRequest.parse("apps --stream md2html < missing.md > out.html", "/home")
                as CompatStreamRequest.ParseResult.Valid).request
            val fakeBrokerIn = DataInputStream(ocs1(1, "No such file or directory".toByteArray()).inputStream())
            val fakeBrokerOut = DataOutputStream(ByteArrayOutputStream())
            val result = CompatChunkedStream.execute(
                brokerIn = fakeBrokerIn,
                brokerOut = fakeBrokerOut,
                request = req,
                spoolDir = tempDir,
                cancelled = { false },
                startChild = { _, _ -> throw IOException("simulated start error") },
                onCwd = {},
            )
            assertNotNull(result)
            assertEquals(122, result.exitCode)
            assertEquals(0, tempDir.listFiles()?.size ?: 0)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
