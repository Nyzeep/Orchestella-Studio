package io.github.nyzeep.orchestella

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** A fresh document, never a replacement for the original or the last failed attempt. */
internal interface ArtifactDestination {
    val attempted: Boolean
    fun create(): OutputStream
    fun reopen(size: Long): InputStream
    fun checkComplete(size: Long)
    fun removeOwnPrefix(size: Long, sha256: ByteArray): Boolean
}

internal enum class ArtifactPhase { PREPARING, WRITING, VERIFYING, CLEANING, COMPLETE, CANCELLED, FAILED }
internal enum class ArtifactResidue { NONE, REMOVED, CHECK }
internal data class ArtifactStatus(
    val phase: ArtifactPhase,
    val bytes: Long = 0,
    val total: Long = 0,
    val residue: ArtifactResidue = ArtifactResidue.NONE,
) {
    // Only counters and fixed codes cross into Flutter. Never publish a URI or path.
    fun publicFields() = mapOf(
        "phase" to phase.name, "bytes" to bytes, "total" to total, "residue" to residue.name,
    )
}

internal class ArtifactFailure(
    val cleanup: ArtifactResidue,
    cause: Exception,
) : IOException("成果文件未核验", cause)

/** No full-size buffer or local staging file. The source attests its snapshot at EOF. */
internal object ArtifactTransfer {
    private const val BLOCK = 64 * 1024
    private const val CLEANUP_LIMIT = 8L * 1024 * 1024

    fun export(
        input: InputStream,
        size: Long,
        destination: ArtifactDestination,
        checkActive: () -> Unit,
        report: (ArtifactStatus) -> Unit,
    ) {
        require(size in 0..TerminalArtifactProtocol.LIMIT)
        val digest = MessageDigest.getInstance("SHA-256")
        var written = 0L
        var confirmedPrefix = -1L
        val block = ByteArray(BLOCK)
        try {
            checkActive()
            report(ArtifactStatus(ArtifactPhase.WRITING, 0, size))
            destination.create().use { output ->
                confirmedPrefix = 0L
                while (written < size) {
                    checkActive()
                    val count = readBlock(input, block, size - written)
                    checkActive()
                    // Even one partially acknowledged write makes automatic removal unsafe.
                    confirmedPrefix = -1
                    output.write(block, 0, count)
                    digest.update(block, 0, count)
                    written += count
                    confirmedPrefix = written
                    report(ArtifactStatus(ArtifactPhase.WRITING, written, size))
                }
                checkActive()
                if (input.read() != -1) throw IOException("源文件长度变化")
                checkActive()
                output.flush()
            }
            val expected = digest.digest()
            checkActive()
            report(ArtifactStatus(ArtifactPhase.VERIFYING, 0, size))
            destination.reopen(size).use {
                verify(it, size, expected, checkActive) { bytes ->
                    report(ArtifactStatus(ArtifactPhase.VERIFYING, bytes, size))
                }
            }
            checkActive()
            destination.checkComplete(size)
            checkActive()
        } catch (failure: Exception) {
            val cleanup = when {
                !destination.attempted -> ArtifactResidue.NONE
                // Never re-open a possibly complete file for deletion. Nor a torn
                // write, a failed close, a revoked grant or a long cleanup.
                written == size || written > CLEANUP_LIMIT || confirmedPrefix != written ||
                    failure is SecurityException || failure.suppressed.isNotEmpty() -> ArtifactResidue.CHECK
                else -> try {
                    report(ArtifactStatus(ArtifactPhase.CLEANING, written, size))
                    if (destination.removeOwnPrefix(written, digest.digest())) {
                        ArtifactResidue.REMOVED
                    } else ArtifactResidue.CHECK
                } catch (_: Exception) {
                    ArtifactResidue.CHECK
                }
            }
            throw ArtifactFailure(cleanup, failure)
        }
    }

    fun verify(
        stream: InputStream,
        size: Long,
        expected: ByteArray,
        checkActive: () -> Unit,
        progress: (Long) -> Unit = {},
    ) {
        val hash = MessageDigest.getInstance("SHA-256")
        val block = ByteArray(BLOCK)
        var read = 0L
        while (read < size) {
            checkActive()
            val count = readBlock(stream, block, size - read)
            hash.update(block, 0, count)
            read += count
            progress(read)
        }
        checkActive()
        if (stream.read() != -1 || !MessageDigest.isEqual(expected, hash.digest())) {
            throw IOException("回读内容或长度不一致")
        }
        checkActive()
    }

    private fun readBlock(stream: InputStream, bytes: ByteArray, remaining: Long): Int {
        val length = minOf(remaining, bytes.size.toLong()).toInt()
        var filled = 0
        while (filled < length) {
            val count = stream.read(bytes, filled, length - filled)
            if (count !in 1..(length - filled)) throw IOException("文件读取提前结束")
            filled += count
        }
        return filled
    }
}
