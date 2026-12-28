package io.github.nyzeep.orchestella.compat

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Optional host test using the same trusted ARM64 outputs as test_compat_files.py.
 * Requires an ARM64 Linux kernel with seccomp enabled (skips honestly on Windows
 * or x86_64 hosts; the identical OCP1 + command + OCX1 protocol exchange is also
 * exercised inside the offline ARM64 VM by test_compat_sql_vm.py).
 */
class CompatProjectNativeTest {
    @Test(timeout = 30000)
    fun kotlinAndLinuxExchangeLargeProjectsAlongsideOrdinaryCommands() {
        val bin = System.getenv("ORCHESTELLA_COMPAT_BIN_DIR")
        assumeTrue(System.getProperty("os.name") == "Linux" && !bin.isNullOrBlank())
        val shell = File(bin, "liborchestella_compat.so").absoluteFile
        val work = Files.createTempDirectory("compat-project").toFile()
        try {
            val child = ProcessBuilder(shell.path).directory(work).apply { environment().clear() }.start()
            try {
                val output = DataOutputStream(child.outputStream.buffered())
                val input = DataInputStream(child.inputStream)
                fun read() = CompatProtocol.readReply(input, 0).also { assertEquals(0, it.exitCode) }
                fun command(line: String): String {
                    val bytes = requireNotNull(CompatProtocol.encode(line))
                    output.writeInt(bytes.size)
                    output.write(bytes)
                    output.flush()
                    return read().text().output
                }
                assertEquals("/home", read().cwd)
                val target = CompatProjectTarget({ child.isAlive }) { request ->
                    request.exchange(input, output)
                }
                val binary = ByteArray(2 * 1024 * 1024 + 7) { it.toByte() }
                target.publish("Demo", mapOf("dir/file" to binary, "dir" to null))
                assertEquals("", command("cd Demo"))
                assertEquals(binary.size.toString(), command("wc -c dir/file"))
                assertEquals("", command("cp dir/file out"))
                val result = target.snapshot("Demo")
                assertArrayEquals(binary, result["dir/file"])
                assertArrayEquals(binary, result["out"])
                val small = byteArrayOf(0, -1, 10)
                output.write(requireNotNull(CompatFiles.frame("small", small)))
                output.write(requireNotNull(CompatFiles.frame("small")))
                output.flush()
                assertEquals(0, read().data.size)
                assertArrayEquals(small, read().data)
                assertEquals("${target.basePath}/Demo", command("pwd"))
                assertEquals("", command("mkdir ${target.basePath}/é"))
                assertEquals("", command("mkdir ${target.basePath}/e\u0301"))
                for (name in listOf("é", "e\u0301")) {
                    org.junit.Assert.assertThrows(java.io.IOException::class.java) { target.snapshot(name) }
                    assertEquals("${target.basePath}/Demo", command("pwd"))
                }
                output.close()
                assertTrue(child.waitFor(5, TimeUnit.SECONDS))
                assertEquals(0, child.exitValue())
            } finally {
                child.destroyForcibly()
            }
        } finally {
            work.deleteRecursively()
        }
    }
}
