package io.github.nyzeep.orchestella

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.UUID

/** An explicit save attempt. No live editor state, login material or phone URI. */
internal class ProjectDraft(
    val source: ProjectLocation, val name: String, val entry: String, val token: String,
    val originalDigest: String, val text: String, val revision: String = UUID.randomUUID().toString(),
) {
    fun matches(original: ByteArray) = originalDigest == digest(original)
    fun belongsTo(identity: ProjectIdentity) = source.instanceId == identity.instanceId &&
        source.volume == identity.volumeId && source.root == identity.root && name == identity.name &&
        entry == identity.previewEntry && token == identity.token

    companion object {
        const val MAX_BYTES = 1024 * 1024
        fun digest(bytes: ByteArray) = ProjectRules.digest(mapOf("file" to bytes))
    }
}

/** One outstanding save per instance, serialized by ProjectLinks. Keep private until
 * verified success, explicit discard or instance deletion. Never run or replay text. */
internal class ProjectDraftStore(private val context: Context) {
    private fun file(id: String) = context.noBackupFilesDir.toPath().resolve("project-draft-" + projectFingerprint(id))

    fun load(id: String): ProjectDraft? {
        val file = file(id)
        if (Files.notExists(file, NOFOLLOW_LINKS)) return null
        try {
            require(Files.isRegularFile(file, NOFOLLOW_LINKS))
            val bytes = FileChannel.open(file, READ, NOFOLLOW_LINKS).use { channel ->
                val size = channel.size()
                require(size in 33L..(ProjectDraft.MAX_BYTES + 4096L))
                val buffer = ByteBuffer.allocate(size.toInt())
                while (buffer.hasRemaining()) require(channel.read(buffer) > 0)
                buffer.array()
            }
            val payload = bytes.size - 32
            val hash = MessageDigest.getInstance("SHA-256")
            hash.update(bytes, 0, payload)
            require(hash.digest().contentEquals(bytes.copyOfRange(payload, bytes.size)))
            return DataInputStream(ByteArrayInputStream(bytes, 0, payload)).use { input ->
                require(input.readInt() == 1 && input.readUTF() == id)
                val root = ProjectRoots.checked(id, input.readUTF())
                val source = ProjectLocation(id, root, input.readUTF())
                val name = input.readUTF().also(ProjectRules::checkRoot)
                val entry = input.readUTF()
                require(entry == "index.html" || entry == "public/index.html")
                val token = input.readUTF()
                val original = input.readUTF()
                require(listOf(token, original, source.volume).all { it.matches(Regex("[0-9a-f]{64}")) })
                val revision = input.readUTF()
                require(UUID.fromString(revision).toString() == revision)
                val count = input.available()
                require(count <= ProjectDraft.MAX_BYTES)
                val text = ProjectRules.decode(ByteArray(count).also(input::readFully))
                ProjectDraft(source, name, entry, token, original, text, revision)
            }
        } catch (_: Exception) {
            throw ProjectProblem("草稿记录不完整或版本不支持。已保留原记录，未覆盖文件。")
        }
    }

    fun save(draft: ProjectDraft, expectedRevision: String?) {
        val id = draft.source.instanceId
        val current = load(id)
        if (current?.revision != expectedRevision) {
            throw ProjectProblem("草稿已变化或尚未选择续编，请先查看草稿。")
        }
        if (current != null && (current.token != draft.token || current.originalDigest != draft.originalDigest)) {
            throw ProjectProblem("尚有另一版草稿。请先在「项目目录」中另存或清除。")
        }
        val text = draft.text.toByteArray()
        if (text.size > ProjectDraft.MAX_BYTES || ProjectRules.decode(text) != draft.text) {
            throw ProjectProblem("草稿需为有效 UTF-8 文本，最多 1 MiB。")
        }
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeInt(1)
            for (value in listOf(id, draft.source.root, draft.source.volume, draft.name, draft.entry,
                draft.token, draft.originalDigest, draft.revision)) out.writeUTF(value)
            out.write(text)
        }
        val bytes = buffer.toByteArray()
        val path = file(id)
        val temp = Files.createTempFile(path.parent, "project-save-", ".tmp")
        try {
            FileChannel.open(temp, WRITE, NOFOLLOW_LINKS).use { channel ->
                for (part in listOf(bytes, MessageDigest.getInstance("SHA-256").digest(bytes))) {
                    val data = ByteBuffer.wrap(part)
                    while (data.hasRemaining()) check(channel.write(data) > 0)
                }
                channel.force(true)
            }
            Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING)
            if (load(id)?.revision != draft.revision) throw ProjectProblem("未能核对草稿，请保留当前文本。")
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    fun clear(draft: ProjectDraft) {
        val id = draft.source.instanceId
        if (load(id)?.revision != draft.revision) throw ProjectProblem("草稿已有更新，请重新核对。")
        delete(id)
    }

    fun delete(id: String) { Files.deleteIfExists(file(id)) }
}
