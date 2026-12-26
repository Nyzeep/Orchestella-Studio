// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.compat

import java.io.File
import kotlin.system.exitProcess
import org.junit.Assert.*
import org.junit.Test

class CompatCliIoTest {
    private fun run(mode: String): CliRunDiagnostic.Resolved {
        val child = CompatPipeFixture.start(mode)
        try {
            val result = CompatCliIo.exchange(child, "test", ByteArray(65536) { it.toByte() })
            assertFalse(child.isAlive)
            assertEquals(true, result.reaped)
            return result
        } finally {
            child.destroyForcibly()
        }
    }

    @Test(timeout = 20000) fun concurrentFullPipesDoNotDeadlockOrTruncate() {
        val receipt = run("full")
        assertEquals("ok", receipt.firstErrorStage)
        assertArrayEquals(ByteArray(65536) { it.toByte() }, receipt.payload)
    }

    @Test(timeout = 20000) fun excessOutputAndEarlyExitKeepTheirOwnErrors() {
        assertEquals("output_limit", run("overflow").firstErrorStage)
        val result = run("early")
        assertEquals(23, result.exitCode)
        assertEquals("early exit", result.payload.decodeToString())
    }

    @Test fun interruptedOrUnreapedSuccessIsNeverPublished() {
        val ok = CliRunDiagnostic("test", exitCode = 0)
        assertEquals(124, ok.copy(interrupted = true).resolve().exitCode)
        assertEquals("reap", ok.copy(reaped = false).resolve().firstErrorStage)
        assertEquals(23, ok.copy(exitCode = 23, interrupted = true).resolve().exitCode)
    }

    @Test fun cliArgumentLimitCountsUtf8Bytes() {
        val exact = "文".repeat(170) + "ab"
        assertNotNull(UpstreamCliRequest.parse("lua54 -e '$exact'", "/home"))
        assertNull(UpstreamCliRequest.parse("lua54 -e '${exact}c'", "/home"))
    }
}

/** A real short-lived process with bounded OS pipes, also used by the phone stream tests. */
internal object CompatPipeFixture {
    fun start(mode: String): Process {
        val path = listOf(CompatPipeFixture::class.java, Unit::class.java).joinToString(File.pathSeparator) {
            File(requireNotNull(it.protectionDomain).codeSource.location.toURI()).absolutePath
        }
        return ProcessBuilder(File(System.getProperty("java.home"), "bin/java").absolutePath,
            "-Xmx32m", "-cp", path, javaClass.name, mode).start()
    }

    @JvmStatic fun main(args: Array<String>) {
        when (args.single()) {
            "full" -> {
                val bytes = ByteArray(65536) { it.toByte() }
                System.out.write(bytes)
                System.out.flush()
                repeat(4) { System.err.write(bytes) }
                System.err.flush()
                if (!System.`in`.readBytes().contentEquals(bytes)) exitProcess(7)
            }
            "early" -> {
                System.err.print("early exit")
                exitProcess(23)
            }
            "overflow" -> System.out.write(ByteArray(65537))
            "echo" -> System.`in`.copyTo(System.out)
            else -> exitProcess(2)
        }
    }
}
