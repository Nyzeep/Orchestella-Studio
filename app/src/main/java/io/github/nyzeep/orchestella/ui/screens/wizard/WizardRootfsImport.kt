package io.github.nyzeep.orchestella.ui.screens.wizard

import io.github.nyzeep.orchestella.runtime.distro.DistroManifest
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
        if (destination.fileName.toString() != manifest.rootfsFileName()) throw IncompatibleArchive()
        val parent = destination.parent
        Files.createDirectories(parent)
        val temporary = Files.createTempFile(parent, ".rootfs-import-", ".part")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var remaining = manifest.sizeBytes()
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
            if (remaining != 0L || !actual.equals(manifest.sha256(), ignoreCase = true)) {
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
