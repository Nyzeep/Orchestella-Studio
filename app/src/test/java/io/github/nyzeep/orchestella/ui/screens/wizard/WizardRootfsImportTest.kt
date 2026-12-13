package io.github.nyzeep.orchestella.ui.screens.wizard

import io.github.nyzeep.orchestella.runtime.distro.DistroManifest
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WizardRootfsImportTest {
    @get:Rule val temp = TemporaryFolder()
    private val bytes = byteArrayOf(3, 4, 5)
    private val manifest = DistroManifest(
        "debian", "13", "aarch64", "https://example.invalid/rootfs.tar.xz",
        "rootfs.tar.xz", MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }, bytes.size.toLong(),
    )

    @Test fun exactBytesBecomeThePinnedCacheFile() {
        val path = temp.root.toPath().resolve("rootfs.tar.xz")
        WizardRootfsImport.stage(manifest, path, {}) { bytes.inputStream() }
        assertArrayEquals(bytes, Files.readAllBytes(path))
        assertEquals(listOf("rootfs.tar.xz"), temp.root.list()!!.toList())
    }

    @Test fun shortLongAndDifferentBytesDoNotReplaceTheCache() {
        val path = temp.root.toPath().resolve("rootfs.tar.xz")
        Files.write(path, byteArrayOf(42))
        for (invalid in listOf(byteArrayOf(4), bytes + 6.toByte(), byteArrayOf(3, 4, 8))) {
            assertThrows(WizardRootfsImport.IncompatibleArchive::class.java) {
                WizardRootfsImport.stage(manifest, path, {}) { invalid.inputStream() }
            }
            assertArrayEquals(byteArrayOf(42), Files.readAllBytes(path))
        }
        assertEquals(listOf("rootfs.tar.xz"), temp.root.list()!!.toList())
    }

    @Test fun stopLeavesNeitherAStagedFileNorAnImportTemporary() {
        val path = temp.root.toPath().resolve("rootfs.tar.xz")
        assertThrows(WizardDeployment.Stopped::class.java) {
            WizardRootfsImport.stage(manifest, path, { throw WizardDeployment.Stopped() }) { bytes.inputStream() }
        }
        assertTrue(temp.root.list()!!.isEmpty())
    }
}
