package io.github.nyzeep.orchestella

import android.content.Context
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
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
    val root: String,
) {
    val path get() = "$root/$name"
}

internal object ProjectRoots {
    const val PRIVATE = "/mnt/oe-projects"
    fun original(id: String) = if (id == "lite") "/home" else TerminalFileProtocol.DIRECTORY

    fun checked(id: String, root: String): String {
        require(root == original(id) || id != "lite" && root == PRIVATE)
        return root
    }
}

internal data class ProjectLocation(val instanceId: String, val root: String, val volume: String)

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
    fun id(instanceId: String, create: Boolean = false): String {
        if (instanceId == "lite") {
            val root = context.noBackupFilesDir.toPath().resolve("compat-lab-v1")
            require(Files.isDirectory(root, NOFOLLOW_LINKS) && Files.isDirectory(root.resolve("home"), NOFOLLOW_LINKS))
            // The broker only permits mutations under home and tmp. A cold copy
            // retains this ID, a newly provisioned broker cannot inherit it.
            val marker = root.resolve(".oe-project-volume-v1")
            if (create && Files.notExists(marker, NOFOLLOW_LINKS)) {
                val bytes = ByteBuffer.wrap(UUID.randomUUID().toString().toByteArray())
                try {
                    FileChannel.open(marker, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { channel ->
                        while (bytes.hasRemaining()) require(channel.write(bytes) > 0)
                        channel.force(true)
                    }
                } catch (_: java.nio.file.FileAlreadyExistsException) { /* verify the winner below */ }
            }
            require(Files.isRegularFile(marker, NOFOLLOW_LINKS))
            val buffer = ByteBuffer.allocate(36)
            FileChannel.open(marker, READ, NOFOLLOW_LINKS).use { channel ->
                require(channel.size() == 36L)
                while (buffer.hasRemaining()) require(channel.read(buffer) > 0)
            }
            val value = buffer.array().decodeToString()
            require(UUID.fromString(value).toString() == value)
            return projectFingerprint(instanceId, root.fileName.toString(), value)
        }
        require(instanceId.matches(Regex("[a-zA-Z0-9_-]{1,128}")))
        val files = context.filesDir.toPath()
        val instance = InstanceLifecycle.FileStore(files.resolve("instances")).load(instanceId)
        require(instance.id() == instanceId)
        return identify(instanceId, instance.createdAtMillis(), files, instance.rootVolume())
    }

    companion object {
        fun identify(id: String, created: Long, files: Path, volume: Path): String {
            require(volume.isAbsolute && Files.isRegularFile(volume, NOFOLLOW_LINKS))
            require(volume.normalize().startsWith(files))
            val relative = files.relativize(volume.normalize())
            val path = volume.toRealPath()
            require(path == files.toRealPath().resolve(relative))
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
            return projectFingerprint(id, created.toString(), relative.toString(), uuid.toString())
        }
    }
}
