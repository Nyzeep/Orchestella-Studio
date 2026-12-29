package io.github.nyzeep.orchestella

import android.content.Context
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.security.MessageDigest
import java.util.UUID

/** Only this projection may cross the workstation bridge. A token is never a grant. */
internal data class ProjectSummary(
    val instanceId: String,
    val name: String,
    val token: String,
    val mode: String,
    val state: String,
    val hasPreview: Boolean,
    val pendingWriteback: Boolean,
)

/** A verified mapping, not proof of a running session or of current file contents. */
internal data class ProjectIdentity(
    val instanceId: String,
    val volumeId: String,
    val name: String,
    val digest: String,
    val mode: String,
    val previewEntry: String?,
    val token: String,
) {
    val path get() = (if (instanceId == "lite") "/home" else TerminalFileProtocol.DIRECTORY) + "/" + name
}

internal data class VerifiedProject(val identity: ProjectIdentity, val files: ProjectFiles)

internal fun projectFingerprint(vararg fields: String): String {
    val md = MessageDigest.getInstance("SHA-256")
    for (field in fields) {
        val bytes = field.toByteArray()
        md.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
        md.update(bytes)
    }
    return md.digest().joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
}

/** Use the persisted mapping and filesystem identity. Inodes, modification times,
 * disk capacity and the mutable contents all change on normal maintenance. */
internal class ProjectVolumes(private val context: Context) {
    fun id(instanceId: String): String {
        if (instanceId == "lite") {
            val root = context.noBackupFilesDir.toPath().resolve("compat-lab-v1")
            require(Files.isDirectory(root, NOFOLLOW_LINKS) && Files.isDirectory(root.resolve("home"), NOFOLLOW_LINKS))
            return projectFingerprint(instanceId, root.fileName.toString())
        }
        require(instanceId.matches(Regex("[a-zA-Z0-9_-]{1,128}")))
        val files = context.filesDir.toPath().toRealPath()
        val instance = InstanceLifecycle.FileStore(files.resolve("instances")).load(instanceId)
        require(instance.id() == instanceId)
        return identify(instanceId, instance.createdAtMillis(), files, instance.rootVolume())
    }

    companion object {
        fun identify(id: String, created: Long, files: Path, volume: Path): String {
            require(volume.isAbsolute && Files.isRegularFile(volume, NOFOLLOW_LINKS))
            val path = volume.toRealPath()
            require(path == volume.normalize() && path.startsWith(files))
            val header = ByteBuffer.allocate(120)
            FileChannel.open(path, READ, NOFOLLOW_LINKS).use { channel ->
                channel.position(1024)
                while (header.hasRemaining()) require(channel.read(header) > 0)
            }
            // ext4 s_magic and s_uuid. A missing/empty volume must not become a
            // generic fallback that silently accepts a different filesystem.
            require(header.getShort(56).toInt() == 0x53ef)
            val uuid = UUID(header.getLong(104), header.getLong(112))
            require(uuid != UUID(0, 0))
            return projectFingerprint(id, created.toString(), files.relativize(path).toString(), uuid.toString())
        }
    }
}
