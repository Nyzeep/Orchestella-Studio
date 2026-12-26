package io.github.nyzeep.orchestella.ui.screens.wizard

import io.github.nyzeep.orchestella.runtime.distro.DistroManifest
import io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog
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

    @Test fun voidAgentRejectsMismatchedLengthDigestAndDestinationWithoutReplacingCache() {
        val path = temp.root.toPath().resolve("void-runit-agent")
        Files.write(path, bytes)
        for (size in listOf(0, 663559, 663560, 663561)) {
            assertThrows(WizardRootfsImport.IncompatibleArchive::class.java) {
                WizardRootfsImport.stageVoidAgent(path, {}) { ByteArray(size).inputStream() }
            }
        }
        assertThrows(WizardRootfsImport.IncompatibleArchive::class.java) {
            WizardRootfsImport.stageVoidAgent(path.resolveSibling("other"), {}) { error("wrong target") }
        }
        assertArrayEquals(bytes, Files.readAllBytes(path))
        assertEquals(listOf("void-runit-agent"), temp.root.list()!!.toList())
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

    @Test fun wrongUbuntuSelectionCannotReplaceEitherCacheEvenWithValidBytes() {
        val noble = OfficialUbuntuCatalog.ubuntuUmlFull()
        val resolute = OfficialUbuntuCatalog.ubuntu2604CloudImg()
        val root = temp.root.toPath()
        val old = Files.write(root.resolve(noble.rootfsFileName()), byteArrayOf(24))
        val qa = Files.write(root.resolve(resolute.rootfsFileName()), byteArrayOf(26))
        for ((expected, wrong) in listOf(noble to qa, resolute to old)) {
            val selected = DistroManifest("ubuntu", expected.version(), "aarch64", expected.source().toString(),
                expected.rootfsFileName(), manifest.sha256(), manifest.sizeBytes())
            assertThrows(WizardRootfsImport.IncompatibleArchive::class.java) {
                WizardRootfsImport.stage(selected, wrong, {}) { bytes.inputStream() }
            }
            assertThrows(WizardRootfsImport.IncompatibleArchive::class.java) {
                WizardRootfsImport.stage(expected, root.resolve(expected.rootfsFileName()), {}) {
                    Files.newInputStream(wrong)
                }
            }
            assertArrayEquals(byteArrayOf(24), Files.readAllBytes(old))
            assertArrayEquals(byteArrayOf(26), Files.readAllBytes(qa))
            assertEquals(2, temp.root.list()!!.size)
        }
    }
}
