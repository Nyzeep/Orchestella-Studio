package io.github.nyzeep.orchestella.flutterbridge

import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CatalogPayloadFactsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val locations = mapOf(
        "Image" to "assets/Image", "initramfs.cpio.gz" to "initramfs.cpio.gz",
        "QEMU-BUILD-INPUTS" to "assets/QEMU-BUILD-INPUTS",
        "QEMU-GPL-SOURCES.md" to "assets/QEMU-GPL-SOURCES.md",
        "LICENSE.GPL-2.0" to "assets/LICENSE.GPL-2.0", "NOTICE.QEMU" to "assets/NOTICE.QEMU",
        "lib/arm64-v8a/libdroidlayer_qemu.so" to "lib/arm64-v8a/libdroidlayer_qemu.so",
    )
    private fun contents(): Map<String, ByteArray> {
        val payload = locations.keys.associateWith { "test:$it".toByteArray() }
        val manifest = payload.entries.joinToString("\n") { (key, bytes) ->
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) } + "  $key"
        }
        return payload.mapKeys { locations.getValue(it.key) } +
            ("assets/runtime-artifacts-v1.sha256" to manifest.toByteArray())
    }

    private fun archive(entries: Map<String, ByteArray>): File = tmp.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { out ->
            entries.forEach { (path, bytes) ->
                out.putNextEntry(ZipEntry(path))
                out.write(bytes)
                out.closeEntry()
            }
        }
    }

    @Test fun verifiesWholeInstalledSetWithoutMaterializingAnything() {
        val all = contents()
        val elf = locations.values.last()
        val base = archive(all - elf)
        val split = archive(mapOf(elf to all.getValue(elf)))
        val before = tmp.root.list()!!.toSet()
        assertEquals(CatalogPayloadStatus.VERIFIED, CatalogPayloadFacts.inspect(listOf(base, split)))
        assertEquals(before, tmp.root.list()!!.toSet())
        for (path in locations.values) {
            assertEquals(path, CatalogPayloadStatus.MISSING, CatalogPayloadFacts.inspect(listOf(archive(all - path))))
        }
        val manifest = "assets/runtime-artifacts-v1.sha256"
        assertEquals(CatalogPayloadStatus.MISSING, CatalogPayloadFacts.inspect(listOf(archive(mapOf(manifest to all.getValue(manifest))))))
        assertEquals(CatalogPayloadStatus.INVALID, CatalogPayloadFacts.inspect(listOf(archive(all + (elf to byteArrayOf(8))))))
        assertEquals(CatalogPayloadStatus.INVALID, CatalogPayloadFacts.inspect(listOf(archive(all + (manifest to "bad".toByteArray())))))
    }

    @Test fun ambiguousUnreadableOrMissingIdentityIsNotPassed() {
        val all = contents()
        assertEquals(CatalogPayloadStatus.UNKNOWN, CatalogPayloadFacts.inspect(listOf(archive(all), archive(all))))
        assertEquals(CatalogPayloadStatus.UNKNOWN, CatalogPayloadFacts.inspect(listOf(tmp.newFile())))
        assertEquals(CatalogPayloadStatus.UNKNOWN, CatalogPayloadFacts.inspect(emptyList()))
    }

    @Test fun ambiguousRootfsAliasAndOversizedManifestAreUnverified() {
        val all = contents()
        assertEquals(CatalogPayloadStatus.UNKNOWN, CatalogPayloadFacts.inspect(listOf(archive(all +
            ("assets/initramfs.cpio.gz" to all.getValue("initramfs.cpio.gz"))))))
        assertEquals(CatalogPayloadStatus.UNKNOWN, CatalogPayloadFacts.inspect(listOf(archive(all +
            ("assets/runtime-artifacts-v1.sha256" to ByteArray(65 * 1024))))))
    }

    @Test fun regularOrUnbundledBuildDoesNotConsultQaEligibilityEvenIfFixtureWouldAllowIt() {
        var consulted = 0
        fun candidate() = true.also { consulted++ }
        assertFalse(CatalogPayloadFacts.qaReviewAllowed(false, true, ::candidate))
        assertFalse(CatalogPayloadFacts.qaReviewAllowed(true, false, ::candidate))
        assertEquals(0, consulted)
        assertTrue(CatalogPayloadFacts.qaReviewAllowed(true, true, ::candidate))
        assertEquals(1, consulted)
        assertFalse(CatalogPayloadFacts.qaReviewAllowed(true, true) { false })
        assertEquals("", CatalogPayloadFacts.options(CatalogPayloadStatus.VERIFIED, true, false).recommended)
        assertEquals("", CatalogPayloadFacts.options(CatalogPayloadStatus.MISSING, false, true).recommended)
    }

    @Test fun oneReadPerInstalledSetAndTransientUnknownCanBeRetried() {
        val memo = CatalogPayloadFacts.Cache()
        val key = listOf(File("installed/base.apk"))
        var calls = 0
        fun read(answer: CatalogPayloadStatus) = memo.read(key) { calls++; answer }
        assertEquals(CatalogPayloadStatus.UNKNOWN, read(CatalogPayloadStatus.UNKNOWN))
        repeat(7) { assertEquals(CatalogPayloadStatus.VERIFIED, read(CatalogPayloadStatus.VERIFIED)) }
        assertEquals(2, calls)
        memo.read(listOf(File("updated/base.apk"))) { calls++; CatalogPayloadStatus.MISSING }
        assertEquals(3, calls)
    }

    @Test fun configurationIsNotAnImageCacheOrBootVerdict() {
        for (status in listOf(CatalogPayloadStatus.MISSING, CatalogPayloadStatus.INVALID, CatalogPayloadStatus.UNKNOWN)) {
            val unavailable = CatalogPayloadFacts.options(status, qemuEligible = true, umlEligible = false)
            assertFalse(unavailable.qemu)
            assertFalse(unavailable.configurable)
            assertEquals("", unavailable.recommended)
            assertNotNull(unavailable.reason)
            val independentUml = CatalogPayloadFacts.options(status, qemuEligible = true, umlEligible = true)
            assertTrue(independentUml.configurable)
            assertFalse(independentUml.qemu)
        }
        val valid = CatalogPayloadFacts.options(CatalogPayloadStatus.VERIFIED, true, false)
        assertTrue(valid.configurable)
        assertTrue(valid.qemu)
        assertNull(valid.reason)
        for (eligibility in listOf(false, null)) {
            val refused = CatalogPayloadFacts.options(CatalogPayloadStatus.VERIFIED, eligibility, false)
            assertFalse(refused.configurable)
            assertNotNull(refused.reason)
        }
    }
}
