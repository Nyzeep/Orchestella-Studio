package io.github.nyzeep.orchestella.ui.screens.wizard

import io.github.nyzeep.orchestella.runtime.distro.DistroManifest
import io.github.nyzeep.orchestella.runtime.distro.OfficialVoidCatalog
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Stages exactly the pinned rootfs for the selected distro/strategy without trusting its name. */
internal object WizardRootfsImport {
    class IncompatibleArchive : IOException("Local rootfs size or SHA-256 differs from the catalog")

    fun stage(manifest: DistroManifest, destination: Path, checkpoint: () -> Unit, open: () -> InputStream) {
        stagePinned(destination, manifest.rootfsFileName(), manifest.sizeBytes(), manifest.sha256(), checkpoint, open)
    }

    fun stageVoidAgent(destination: Path, checkpoint: () -> Unit, open: () -> InputStream) {
        stagePinned(destination, OfficialVoidCatalog.AGENT, OfficialVoidCatalog.AGENT_SIZE,
            OfficialVoidCatalog.AGENT_SHA256, checkpoint, open)
    }

    private fun stagePinned(
        destination: Path, name: String, size: Long, sha256: String,
        checkpoint: () -> Unit, open: () -> InputStream,
    ) {
        if (destination.fileName.toString() != name) throw IncompatibleArchive()
        val parent = destination.parent
        Files.createDirectories(parent)
        val temporary = Files.createTempFile(parent, ".rootfs-import-", ".part")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var remaining = size
            open().use { input ->
                Files.newOutputStream(temporary).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        checkpoint()
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count > remaining) throw IncompatibleArchive()
                        remaining -= count
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            if (remaining != 0L || !actual.equals(sha256, ignoreCase = true)) {
                throw IncompatibleArchive()
            }
            checkpoint()
            try {
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}
