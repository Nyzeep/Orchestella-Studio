package io.github.nyzeep.orchestella

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class ArtifactTransferTest {
    private val body = ByteArray(131_079) { (it * 73).toByte() }

    private class Destination : ArtifactDestination {
        override var attempted = false
        var closed = false
        var reopened = false
        var complete = false
        var cleanup = 0
        var torn = false
        var failClose = false
        var failCreate = false
        var revokeOnRead = false
        var changed = false
        var transform: (ByteArray) -> ByteArray = { it }
        val bytes = ByteArrayOutputStream()

        override fun create(): OutputStream {
            check(!attempted)
            attempted = true
            if (failCreate) throw IOException()
            return object : OutputStream() {
                override fun write(b: Int) = error("block writes only")
                override fun write(b: ByteArray, off: Int, len: Int) {
                    check(len in 1..65536 && !closed)
                    if (torn) {
                        bytes.write(b, off, 4)
                        throw IOException()
                    }
                    bytes.write(b, off, len)
                }

                override fun close() {
                    closed = true
                    if (failClose) throw IOException()
                }
            }
        }

        override fun reopen(size: Long): InputStream {
            check(closed && !reopened && size == bytes.size().toLong())
            reopened = true
            if (revokeOnRead) throw SecurityException()
            return ByteArrayInputStream(transform(bytes.toByteArray()))
        }

        override fun checkComplete(size: Long) {
            check(reopened)
            if (changed) throw IOException()
            complete = true
        }

        override fun removeOwnPrefix(size: Long, sha256: ByteArray): Boolean {
            cleanup++
            if (changed || !closed) return false
            assertEquals(size, bytes.size().toLong())
            assertArrayEquals(sha256, MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()))
            bytes.reset()
            return true
        }
    }

    @Test fun requiresVerifiedSourceEofAndReopensEveryByteAfterClose() {
        for (data in listOf(body, byteArrayOf())) {
            val dest = Destination()
            val statuses = mutableListOf<ArtifactStatus>()
            val source = object : ByteArrayInputStream(data) {
                override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(7, len))
                override fun read(): Int {
                    assertFalse(dest.closed)
                    return super.read()
                }
            }
            ArtifactTransfer.export(source, data.size.toLong(), dest, {}, statuses::add)
            assertTrue(dest.complete)
            assertEquals(0, dest.cleanup)
            assertArrayEquals(data, dest.bytes.toByteArray())
            assertEquals(ArtifactPhase.WRITING, statuses.first().phase)
            assertEquals(ArtifactPhase.VERIFYING, statuses.last().phase)
            assertEquals(data.size.toLong(), statuses.last().bytes)
            assertEquals(setOf("phase", "bytes", "total", "residue"), statuses.last().publicFields().keys)
        }
    }

    @Test fun cancellationOnlyRemovesAnExactOwnedShortPrefix() {
        for (changed in listOf(false, true)) {
            val dest = Destination().also { it.changed = changed }
            val failure = assertThrows(ArtifactFailure::class.java) {
                ArtifactTransfer.export(body.inputStream(), body.size.toLong(), dest, {
                    if (dest.bytes.size() > 0) throw IOException()
                }, {})
            }
            assertEquals(1, dest.cleanup)
            assertEquals(if (changed) ArtifactResidue.CHECK else ArtifactResidue.REMOVED, failure.cleanup)
            assertEquals(if (changed) 65536 else 0, dest.bytes.size())
        }
    }

    @Test fun staleSessionAndLimitFailurePrecedeCreation() {
        val dest = Destination()
        assertThrows(IllegalArgumentException::class.java) {
            ArtifactTransfer.export(body.inputStream(), TerminalArtifactProtocol.LIMIT + 1, dest, {}, {})
        }
        val failure = assertThrows(ArtifactFailure::class.java) {
            ArtifactTransfer.export(body.inputStream(), body.size.toLong(), dest, { throw SecurityException() }, {})
        }
        assertEquals(ArtifactResidue.NONE, failure.cleanup)
        assertFalse(dest.attempted)
    }

    @Test fun incompleteCreationTornWriteFailedCloseAndRevocationNeverDelete() {
        val cases = listOf(
            Destination().apply { failCreate = true }, Destination().apply { torn = true },
            Destination().apply { failClose = true }, Destination().apply { revokeOnRead = true },
            Destination().apply { changed = true },
            Destination().apply { transform = { it.copyOf(it.size - 1) } },
            Destination().apply { transform = { it + 0.toByte() } },
            Destination().apply { transform = { data -> data.also { it[7]++ } } },
        )
        for (dest in cases) {
            val failure = assertThrows(ArtifactFailure::class.java) {
                ArtifactTransfer.export(body.inputStream(), body.size.toLong(), dest, {}, {})
            }
            assertEquals(ArtifactResidue.CHECK, failure.cleanup)
            assertFalse(dest.complete)
            assertEquals(0, dest.cleanup)
        }
    }

    @Test fun noDeleteIfRevokedMidWriteOrCancelledAfterLastByteOrSourceRejectsEof() {
        for (scenario in 0..4) {
            val dest = Destination().apply { failClose = scenario == 4 }
            val source = object : ByteArrayInputStream(body) {
                override fun read(): Int = if (scenario == 0) throw IOException() else super.read()
            }
            val failure = assertThrows(ArtifactFailure::class.java) {
                ArtifactTransfer.export(source, body.size.toLong(), dest, {
                    when (scenario) {
                        1 -> if (dest.bytes.size() > 0) throw SecurityException()
                        2 -> if (dest.bytes.size() == body.size) throw IOException()
                        3 -> if (dest.reopened) throw IOException()
                        4 -> if (dest.bytes.size() > 0) throw IOException()
                    }
                }, {})
            }
            assertEquals(ArtifactResidue.CHECK, failure.cleanup)
            assertFalse(dest.complete)
            assertEquals(0, dest.cleanup)
        }
    }

    @Test fun shortSourceAndNoProgressCannotBecomeSuccess() {
        for (count in listOf(-1, 0)) {
            val source = object : InputStream() {
                override fun read() = count
                override fun read(b: ByteArray, off: Int, len: Int) = count
            }
            val dest = Destination()
            assertThrows(ArtifactFailure::class.java) { ArtifactTransfer.export(source, 3, dest, {}, {}) }
            assertFalse(dest.reopened)
            assertFalse(dest.complete)
        }
    }

    @Test fun oneGiBUsesOnlyBoundedBlocksForBothPasses() {
        val total = TerminalArtifactProtocol.LIMIT
        fun generated() = object : InputStream() {
            var remaining = total
            override fun read() = if (remaining == 0L) -1 else error("unexpected tail")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                check(len in 1..65536 && remaining >= len)
                b.fill((remaining ushr 16).toByte(), off, off + len)
                remaining -= len
                return len
            }
        }
        var written = 0L
        var finalSize = -1L
        val dest = object : ArtifactDestination {
            override val attempted = true
            override fun create() = object : OutputStream() {
                override fun write(b: Int) = error("expected block")
                override fun write(b: ByteArray, off: Int, len: Int) {
                    check(len in 1..65536 && b[off] == ((total - written) ushr 16).toByte())
                    written += len
                }
            }
            override fun reopen(size: Long) = generated().also { assertEquals(size, written) }
            override fun checkComplete(size: Long) { finalSize = size }
            override fun removeOwnPrefix(size: Long, sha256: ByteArray) = error("no cleanup")
        }
        ArtifactTransfer.export(generated(), total, dest, {}, {})
        assertEquals(1L shl 30, finalSize)
    }

    @Test fun sameLengthSameInodeEditAfterReadingAPrefixCannotConfirmOrDeleteIt() {
        val original = ArtifactDocuments.Version(3, 5, 7, 8, 384, 4096, 11, 12, 900, 901)
        assertTrue(original.ownsPrefix(original))
        for (changed in listOf(original.copy(modifiedNanos = 902), original.copy(changedNanos = 902),
            original.copy(changed = 19), original.copy(group = 10), original.copy(inode = 15))) {
            assertNotEquals(original, changed)
            assertFalse(original.ownsPrefix(changed))
        }
        val secondsOnly = original.copy(modifiedNanos = null, changedNanos = null)
        assertFalse(secondsOnly.ownsPrefix(secondsOnly))
        val rounded = original.copy(modifiedNanos = 0, changedNanos = 0)
        assertFalse(rounded.ownsPrefix(rounded))
    }

    @Test fun directorySnapshotRequiresNewDirectUnambiguousIdAndStableListing() {
        val old = ArtifactDocuments.Child("kept", "original", 0, true, true)
        val doc = old.copy(id = "new", name = "résultat")
        val before = listOf(old)
        val snapshot = ArtifactDocuments.Snapshot("root", doc.name, before)
        assertEquals(doc, snapshot.fresh(doc.id, before + doc, doc, 0))
        assertTrue(snapshot.removed(before))
        assertFalse(snapshot.removed(before + doc))
        for (bad in listOf(doc.copy(id = old.id), doc.copy(id = "root"), doc.copy(name = "re\u0301sultat"),
            doc.copy(bytes = null), doc.copy(bytes = 1), doc.copy(writable = false))) {
            assertThrows(IllegalArgumentException::class.java) { snapshot.fresh(bad.id, before + bad, bad, 0) }
        }
        for (bad in listOf(before, listOf(doc), before + doc + doc, before + doc.copy(bytes = 5),
            listOf(old.copy(name = "changed"), doc))) {
            assertThrows(IllegalArgumentException::class.java) { snapshot.fresh(doc.id, bad, doc, 0) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            ArtifactDocuments.Snapshot("root", doc.name, listOf(doc.copy(name = "RE\u0301SULTAT")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ArtifactDocuments.Snapshot("root", doc.name, List(2049) { old.copy(id = "id$it") })
        }
        val name = ArtifactDocuments.proposedName("测试/归档.zip")
        assertTrue(name.endsWith("-归档.zip"))
        assertNotEquals(name, ArtifactDocuments.proposedName("测试/归档.zip"))
        assertTrue(ArtifactDocuments.proposedName("文".repeat(85)).toByteArray().size <= 255)
    }
}
