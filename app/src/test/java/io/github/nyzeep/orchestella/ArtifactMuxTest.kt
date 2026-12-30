package io.github.nyzeep.orchestella

import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Linux host integration through the actual guest PTY mux. No Android provider is simulated here. */
class ArtifactMuxTest {
    @get:Rule val temp = TemporaryFolder()

    @Test(timeout = 120_000)
    fun privatePtyThroughVerifiedEofToAFreshReopenedFile() {
        val agent = Path.of("guest-assets/agent/terminal-pty.c").let {
            if (Files.isRegularFile(it)) it else Path.of("..").resolve(it)
        }
        assumeTrue(Files.isRegularFile(agent) && Files.isExecutable(Path.of("/usr/bin/cc")) &&
            Files.isExecutable(Path.of("/usr/bin/python3")) && Files.isDirectory(Path.of("/proc/self/fd")))
        val root = temp.root.toPath()
        val attr = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        val source = Files.createDirectories(root.resolve("mnt/exchange/项目"), attr).resolve("产物.bin")
        val size = if (java.lang.Boolean.getBoolean("orchestella.test.artifactLimit")) {
            128L * 1024 * 1024 + 7
        } else ProjectRules.TOTAL + 7L
        RandomAccessFile(source.toFile(), "rw").use { file ->
            var offset = 0L
            while (offset < size - 4) {
                file.seek(offset)
                file.writeInt(offset.toInt().inv())
                offset += 8191
            }
            file.seek(size - 1)
            file.write(255)
        }
        val target = root.resolve("new.bin")
        val sink = object : ArtifactDestination {
            override var attempted = false
            var complete = false
            override fun create(): OutputStream {
                check(!attempted)
                attempted = true
                return Files.newOutputStream(target, CREATE_NEW)
            }
            override fun reopen(size: Long): InputStream {
                check(Files.size(target) == size)
                return Files.newInputStream(target)
            }
            override fun checkComplete(size: Long) {
                check(size == Files.size(source) && size == Files.size(target))
                complete = true
            }
            override fun removeOwnPrefix(size: Long, sha256: ByteArray) = error("unexpected failure")
        }
        val binary = root.resolve("mux")
        assertEquals(0, ProcessBuilder("/usr/bin/cc", "-DPTY_TEST", agent.toString(), "-o",
            binary.toString(), "-lutil").inheritIO().start().waitFor())
        val server = ProcessBuilder(binary.toString()).directory(root.toFile()).apply {
            environment().clear()
            environment().putAll(mapOf("PATH" to "/usr/bin:/bin", "HOME" to root.toString(), "SHELL" to "/bin/sh"))
        }.start()
        try {
            TerminalPtyHub(server.inputStream, server.outputStream, server.outputStream).use { hub ->
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!hub.available() && System.nanoTime() < deadline) Thread.sleep(10)
                assertTrue(hub.available())
                val child = hub.openTransfer(132, 32)
                try {
                    val sinkPort = object : FilterOutputStream(child.terminalInput()) {
                        var first = true
                        override fun write(b: Int) = error("unexpected command")
                        override fun write(b: ByteArray, off: Int, len: Int) {
                            if (!first) return out.write(b, off, len)
                            first = false
                            val loader = String(b, off, len, Charsets.US_ASCII)
                            check(loader.contains(" /mnt ") && !loader.contains("产物"))
                            out.write(loader.replace(" /mnt ", " ./mnt ").toByteArray(Charsets.US_ASCII))
                        }
                    }
                    val wire = TerminalArtifactProtocol(child.terminalOutput(), sinkPort, { true }, true, null)
                    wire.open("项目/产物.bin").use { stream ->
                        assertEquals(size, stream.size())
                        var last: ArtifactStatus? = null
                        ArtifactTransfer.export(stream, size, sink, {}, { last = it })
                        assertEquals(ArtifactStatus(ArtifactPhase.VERIFYING, size, size), last)
                        assertTrue(sink.complete)
                    }
                } finally {
                    child.close()
                }
            }
        } finally {
            if (!server.waitFor(2, TimeUnit.SECONDS)) server.destroyForcibly()
        }
    }
}
