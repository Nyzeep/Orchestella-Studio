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
}

internal enum class ArtifactPhase { PREPARING, WRITING, VERIFYING, STOPPING, COMPLETE, CANCELLED, FAILED }
internal enum class ArtifactResidue { NONE, CHECK }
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

    fun export(
        input: InputStream,
        size: Long,
        destination: ArtifactDestination,
        checkActive: () -> Unit,
        report: (ArtifactStatus) -> Unit,
        handles: ArtifactHandles = ArtifactHandles(),
    ) {
        require(size in 0..TerminalArtifactProtocol.LIMIT)
        val digest = MessageDigest.getInstance("SHA-256")
        var written = 0L
        val block = ByteArray(BLOCK)
        try {
            checkActive()
            report(ArtifactStatus(ArtifactPhase.WRITING, 0, size))
            handles.track(destination.create()) { output ->
                while (written < size) {
                    checkActive()
                    val count = readBlock(input, block, size - written, checkActive)
                    checkActive()
                    output.write(block, 0, count)
                    digest.update(block, 0, count)
                    written += count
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
            handles.track(destination.reopen(size)) {
                verify(it, size, expected, checkActive) { bytes ->
                    report(ArtifactStatus(ArtifactPhase.VERIFYING, bytes, size))
                }
            }
            checkActive()
            destination.checkComplete(size)
            checkActive()
        } catch (failure: Exception) {
            // The provider may resolve a URI by path. No check on an open
            // descriptor can make a later deletion conditional on its version.
            val cleanup = if (destination.attempted) ArtifactResidue.CHECK else ArtifactResidue.NONE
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
            val count = readBlock(stream, block, size - read, checkActive)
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

    private fun readBlock(stream: InputStream, bytes: ByteArray, remaining: Long, checkActive: () -> Unit): Int {
        val length = minOf(remaining, bytes.size.toLong()).toInt()
        var filled = 0
        while (filled < length) {
            if (filled != 0) checkActive()
            val count = stream.read(bytes, filled, length - filled)
            if (count !in 1..(length - filled)) throw IOException("文件读取提前结束")
            filled += count
        }
        return filled
    }
}
