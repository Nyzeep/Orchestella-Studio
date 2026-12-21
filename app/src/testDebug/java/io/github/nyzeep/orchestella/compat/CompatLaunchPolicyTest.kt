package io.github.nyzeep.orchestella.compat

import io.github.nyzeep.orchestella.flutterbridge.CompatLaunchPolicy
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class CompatLaunchPolicyTest {
    private val base = "io.github.nyzeep.orchestella"

    private fun allowed(
        channel: String = "dev", id: String = "$base.dev", isolated: Boolean = false,
        debug: Boolean = true, type: String = "debug", is64Bit: Boolean = true, abi: String = "arm64-v8a",
    ) = CompatLaunchPolicy.allowed(debug, type, channel, id, isolated, is64Bit, arrayOf(abi))

    @Test fun onlyMatchedInternalDebugIdentitiesAndArm64ProcessesAreEligible() {
        assertTrue(allowed())
        assertTrue(allowed("qa", "$base.qa.w04", true))
        assertFalse(allowed("release", base))
        assertFalse(allowed("release"))
        assertFalse(allowed(id = base))
        assertFalse(allowed("qa", "$base.qa.w04"))
        assertFalse(allowed("qa", "$base.qa.", true))
        assertFalse(allowed("qa", "$base.qa.w04.extra", true))
        assertFalse(allowed("dev", "$base.qa.w04", true))
        assertFalse(allowed(type = "profile"))
        assertFalse(allowed(debug = false))
        assertFalse(allowed(is64Bit = false))
        assertFalse(allowed(abi = "x86_64"))
    }

    @Test fun onlyDedicatedNonDebugPreviewCanUseTheTrial() {
        val id = "$base.preview"
        assertTrue(allowed("preview", id, debug = false, type = "preview"))
        for (fakeId in listOf(base, "$base.dev", "$base.qa.w04", "$base.preview.extra"))
            assertFalse(allowed("preview", fakeId, debug = false, type = "preview"))
        assertFalse(allowed("preview", id, debug = true, type = "preview"))
        assertFalse(allowed("preview", id, debug = false, type = "release"))
        assertFalse(allowed("preview", id, isolated = true, debug = false, type = "preview"))
        assertFalse(allowed("release", id, debug = false, type = "preview"))
        assertFalse(allowed("preview", id, debug = false, type = "preview", is64Bit = false))
    }

    @Test fun requiresAllCommandsInAReadOnlyInstallDirectory() {
        assertNull(CompatLaunchPolicy.installedShell(File("relative")))
        assumeTrue(System.getProperty("os.name") == "Linux")
        val dir = Files.createTempDirectory("lite-install").toFile()
        try {
            val shell = File(dir, "liborchestella_compat.so")
            val wc = File(dir, "liborchestella_wc.so")
            val lua = File(dir, "liborchestella_lua.so")
            val elf = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x464c457f).put(2).put(1).putShort(16, 3).putShort(18, 183).putLong(24, 4096)
            for (tool in listOf(shell, wc, lua)) {
                tool.writeBytes(elf.array())
                assertTrue(tool.setExecutable(true))
                assertTrue(tool.setWritable(false, false))
            }
            assertNull(CompatLaunchPolicy.installedShell(dir))
            assertTrue(dir.setWritable(false, false))
            assumeTrue(!dir.canWrite()) // A privileged host cannot emulate app access checks.
            assertEquals(shell.canonicalFile, CompatLaunchPolicy.installedShell(dir))
            assertTrue(lua.setWritable(true))
            assertNull(CompatLaunchPolicy.installedShell(dir))
            lua.writeBytes(elf.putLong(24, 0).array())
            assertTrue(lua.setWritable(false, false))
            assertNull(CompatLaunchPolicy.installedShell(dir))
            assertTrue(lua.setWritable(true))
            lua.writeBytes(elf.putLong(24, 4096).array())
            assertTrue(lua.setWritable(false, false))
            assertTrue(wc.setExecutable(false, false))
            assertNull(CompatLaunchPolicy.installedShell(dir))
            assertTrue(dir.setWritable(true))
            assertTrue(wc.delete())
            assertTrue(dir.setWritable(false, false))
            assertNull(CompatLaunchPolicy.installedShell(dir))
            assertTrue(dir.setWritable(true))
            Files.createSymbolicLink(wc.toPath(), shell.toPath())
            assertTrue(dir.setWritable(false, false))
            assertNull(CompatLaunchPolicy.installedShell(dir))
        } finally {
            dir.setWritable(true)
            dir.deleteRecursively()
        }
    }
}
