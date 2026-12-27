// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.compat

import io.github.nyzeep.orchestella.PhoneInput
import io.github.nyzeep.orchestella.ProjectRules
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class CompatPhoneTest {
    private val slot = PhoneInput()
    private val cwd = "${CompatFiles.HOME}/fixture"

    private fun preview(line: String) = CompatPhone.preview("phone $line", cwd, slot.current())

    @Test fun onlyTheCurrentProcessCanPreviewLiveRelativeFiles() {
        var contents = "first"
        val allowed = AtomicBoolean(true)
        var opened = 0
        val old = slot.connect(allowed::get) { listing, key ->
            opened++
            if (listing) "资料/\n".byteInputStream() else {
                assertEquals("资料/a b", key)
                contents.byteInputStream()
            }
        }
        assertEquals("资料/", preview("ls").output)
        assertEquals("first", preview("cat '资料/a b'").output)
        contents = "second"
        assertEquals("second", preview("cat '资料/a b'").output)
        for (bad in listOf("/data", "../x", ".env", "a/.ssh", "x//y", "a > b", "a | b", "a\\b")) {
            assertNotEquals(0, preview("cat $bad").exitCode)
        }
        assertEquals(3, opened)
        val other = CompatProjectTarget({ true }) { error("no broker call") }
        assertNull(other.phoneInput.current())
        allowed.set(false)
        assertNotEquals(0, preview("ls").exitCode)
        allowed.set(true)
        assertNull(slot.current())
        val next = slot.connect({ true }) { _, _ -> "new".byteInputStream() }
        old.close()
        assertFalse(old.valid())
        assertSame(next, slot.current())
        assertEquals("new", preview("cat new").output)
        slot.disconnect()
        assertFalse(next.valid())
    }

    @Test fun previewNeverDisplaysPartialOrBinaryData() {
        for (source in listOf(ByteArray(65537), byteArrayOf(-1), byteArrayOf(0))) {
            slot.connect({ true }) { _, _ -> source.inputStream() }
            assertNotEquals(0, preview("cat file").exitCode)
        }
        slot.connect({ true }) { _, _ -> "x".repeat(65536).byteInputStream() }
        assertEquals(65536, preview("cat file").output.length)
    }

    @Test fun phoneInputNeverFallsBackToWorkingDirectoryOrAcceptsWritePaths() {
        val good = request()
        assertTrue(good.fromPhone)
        assertEquals("资料/read me.md", good.input)
        assertEquals("$cwd/out.html", good.output)
        for (line in listOf("md2html < $cwd/file > out", "minigzip < ../private > file",
            "md2html < src/.secret > a", "md2html < x >> out", "lua54 < x > out",
            "md2html < x > /sdcard/out", "md2html < a | minigzip > x")) {
            assertTrue(line, CompatStreamRequest.parse("phone --stream $line", cwd) is CompatStreamRequest.ParseResult.Invalid)
        }
        val result = execute(null, byteArrayOf()) { error("must not start") }
        assertEquals(0, result.second.size)
        assertNotEquals(0, result.first.exitCode)
        assertEquals(cwd, result.first.cwd)
    }

    @Test(timeout = 20000) fun blockedProviderLosesItsLeaseOnDisconnect() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val lease = slot.connect({ true }) { _, _ ->
            object : InputStream() {
                override fun read() = throw IOException()
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    entered.countDown()
                    while (true) {
                        try { release.await(); break } catch (_: InterruptedException) { /* provider ignores it */ }
                    }
                    return 1
                }
                override fun close() = closed.countDown()
            }
        }
        val exec = Executors.newSingleThreadExecutor()
        try {
            val result = exec.submit<Pair<CompatResult, ByteArray>> { execute(lease, byteArrayOf()) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            slot.disconnect()
            val (receipt, wire) = result.get(5, TimeUnit.SECONDS)
            assertNotEquals(0, receipt.exitCode)
            assertEquals(0, wire.size)
        } finally {
            release.countDown()
            exec.shutdownNow()
        }
        assertTrue(closed.await(3, TimeUnit.SECONDS))
    }

    @Test(timeout = 30000) fun realChildReadsFourMiBWithoutImportAndOnlyCreatesTheOutput() {
        val source = ByteArray(ProjectRules.EACH) { it.toByte() }
        val lease = slot.connect({ true }) { list, key ->
            assertFalse(list)
            assertEquals("资料/read me.md", key)
            source.inputStream()
        }
        val (receipt, wire) = execute(lease, ack(0) + ack(0))
        assertEquals(receipt.output, 0, receipt.exitCode)
        val frames = DataInputStream(wire.inputStream())
        assertEquals(CompatChunkedStream.MAGIC_WRITE, frames.readInt())
        val nameSize = frames.readInt()
        assertEquals(source.size, frames.readInt())
        assertEquals("$cwd/out.html", ByteArray(nameSize).also(frames::readFully).decodeToString())
        val result = ByteArray(source.size)
        var offset = 0
        while (offset < source.size) {
            val size = frames.readInt()
            assertTrue(size in 1..65536)
            frames.readFully(result, offset, size)
            offset += size
        }
        assertArrayEquals(source, result)
        assertEquals(-1, frames.read())
    }

    @Test(timeout = 30000) fun failedReadRevokedGrantAndEarlyExitPublishNothing() {
        val allowed = AtomicBoolean(true)
        for (mode in listOf("short", "long", "revoked", "early")) {
            allowed.set(true)
            val lease = slot.connect(allowed::get) { _, _ ->
                when (mode) {
                    "long" -> ByteArray(ProjectRules.EACH + 1).inputStream()
                    "early" -> ByteArray(1024 * 1024).inputStream()
                    else -> object : InputStream() {
                        var calls = 0
                        override fun read() = throw IOException()
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (calls++ == 0) return len
                            if (mode == "short") throw IOException()
                            allowed.set(false)
                            return -1
                        }
                    }
                }
            }
            val (receipt, wire) = execute(lease, byteArrayOf()) {
                CompatPipeFixture.start(if (mode == "early") "early" else "echo")
            }
            assertNotEquals(mode, 0, receipt.exitCode)
            if (mode == "early") assertEquals(23, receipt.exitCode)
            assertEquals(mode, 0, wire.size)
        }
    }

    @Test fun cancelledBeforePublishKeepsTheCurrentDirectoryAndSendsNothing() {
        val wire = ByteArrayOutputStream()
        val result = CompatChunkedStream.writeFrom(
            DataInputStream(byteArrayOf().inputStream()), DataOutputStream(wire), "$cwd/test", 1,
            byteArrayOf(1).inputStream(), { true }, cwd,
        )
        assertEquals(cwd, result.cwd)
        assertNotEquals(0, result.exitCode)
        assertEquals(0, wire.size())
    }

    @Test(timeout = 15000) fun sameNameRefusalDoesNotSendFileBodyAndRetryWorks() {
        val lease = slot.connect({ true }) { _, _ -> "new".byteInputStream() }
        val (receipt, wire) = execute(lease, ack(CompatFiles.EXISTS))
        assertEquals(CompatFiles.EXISTS, receipt.exitCode)
        assertEquals(12 + request().output.length, wire.size)
        assertEquals(0, execute(lease, ack(0) + ack(0)).first.exitCode)
    }

    @Test(timeout = 15000) fun onlyACommittedPhoneConversionOffersItsOwnUnlinkedSnapshot() {
        val lease = slot.connect({ true }) { _, _ -> "HTML".byteInputStream() }
        var offered = 0
        val offer: (CompatExport) -> Unit = { file ->
            file.use {
                assertEquals("text/html", it.mime)
                assertEquals("out.html", it.name)
                assertEquals(4L, it.size)
                offered++
            }
        }
        val failed = execute(lease, ack(CompatFiles.EXISTS), offer)
        assertEquals(CompatFiles.EXISTS, failed.first.exitCode)
        assertEquals(0, offered)
        assertEquals(0, execute(lease, ack(0) + ack(0), offer).first.exitCode)
        assertEquals(1, offered)
    }

    private fun request() = (CompatStreamRequest.parse(
        "phone --stream md2html --github < '资料/read me.md' > out.html", cwd,
    ) as CompatStreamRequest.ParseResult.Valid).request

    private fun ack(code: Int) = ByteArrayOutputStream().apply {
        DataOutputStream(this).use {
            it.writeInt(0x4f435331)
            it.writeInt(code)
            it.writeInt(cwd.length)
            it.writeInt(0)
            it.writeBytes(cwd)
        }
    }.toByteArray()

    private fun execute(lease: PhoneInput.Lease?, responses: ByteArray,
                        offer: ((CompatExport) -> Unit)? = null,
                        launch: () -> Process = { CompatPipeFixture.start("echo") }): Pair<CompatResult, ByteArray> {
        val temp = Files.createTempDirectory("compat-phone").toFile()
        val sent = ByteArrayOutputStream()
        var child: Process? = null
        try {
            val receipt = CompatChunkedStream.execute(
                DataInputStream(responses.inputStream()), DataOutputStream(sent), request(), temp,
                { false }, { _, _ -> launch().also { child = it } }, {}, lease, cwd, offer,
            )
            assertFalse(child?.isAlive == true)
            assertTrue(temp.listFiles()!!.isEmpty())
            return receipt to sent.toByteArray()
        } finally {
            child?.destroyForcibly()
            temp.deleteRecursively()
        }
    }
}
