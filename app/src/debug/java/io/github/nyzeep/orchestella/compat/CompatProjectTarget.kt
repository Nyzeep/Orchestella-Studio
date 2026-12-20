package io.github.nyzeep.orchestella.compat

import io.github.nyzeep.orchestella.ProjectFiles
import io.github.nyzeep.orchestella.ProjectProblem
import io.github.nyzeep.orchestella.ProjectRules
import io.github.nyzeep.orchestella.ProjectTarget
import java.io.DataInputStream
import java.io.EOFException
import java.nio.ByteBuffer

/** One picker target stays bound to its original child, even while the activity is stopped. */
internal class CompatProjectTarget(
    private val connected: () -> Boolean,
    private val transfer: (frame: ByteArray, snapshot: Boolean) -> CompatProtocol.Reply,
) : ProjectTarget {
    override val bindingKey = "lite"
    override val basePath = CompatFiles.HOME
    override fun current(): Boolean = connected()

    override fun publish(name: String, entries: ProjectFiles) {
        if (request(name, entries).isNotEmpty()) malformed()
    }

    override fun snapshot(name: String): ProjectFiles = decode(request(name, null))

    private fun request(name: String, entries: ProjectFiles?): ByteArray {
        val frame = encode(name, entries)
        checkSession()
        val reply = transfer(frame, entries == null)
        checkSession()
        val message = when (reply.exitCode) {
            0 -> return reply.data
            2 -> "请检查目录和文件名，移除链接、特殊文件及仅大小写不同的重名项。"
            3 -> "找不到项目。请用 ls /home 检查目录名。"
            CompatFiles.EXISTS -> "已有同名项目或文件。请检查大小写，换一个项目名再试。"
            CompatFiles.TOO_LARGE -> "项目最多 64 项、6 层，每文件最多 64 KiB，总计最多 192 KiB。"
            6 -> "项目在传输时发生变化。请停止修改后重试。"
            7 -> "存储空间不足。请腾出空间后重试。"
            else -> "项目传输未完成。请用 ls /home 检查目录后重试。"
        }
        throw ProjectProblem(message)
    }

    private fun checkSession() {
        if (!current() || Thread.currentThread().isInterrupted) {
            throw ProjectProblem("项目传输已中断。请在当前会话用 ls /home 检查目录后重试。")
        }
    }

    companion object {
        private const val MAGIC = 0x4f435031 // OCP1
        private const val LEAF = 60
        const val MAX_BODY = 1 + ProjectRules.COUNT * (6 + LEAF) + ProjectRules.TOTAL

        // Each entry references a previous directory by index. Zero is the root.
        // Parents sort first, even if the document provider returned children first.
        private fun encode(root: String, files: ProjectFiles?): ByteArray {
            ProjectRules.checkRoot(root)
            if (files != null) ProjectRules.check(files)
            val body = files?.let { 1 + it.entries.sumOf { (path, data) ->
                6 + path.substringAfterLast('/').length + (data?.size ?: 0)
            } }
            val frame = ByteBuffer.allocate(12 + root.length + (body ?: 0))
            frame.putInt(MAGIC).putInt(root.length).putInt(body ?: -1).put(root.toByteArray())
            if (files == null) return frame.array()
            val dirs = mutableMapOf("" to 0)
            frame.put(files.size.toByte())
            files.toSortedMap().entries.forEachIndexed { index, (path, data) ->
                val parent = dirs[path.substringBeforeLast('/', "")] ?: malformed()
                val leaf = path.substringAfterLast('/').toByteArray()
                frame.put(parent.toByte()).put(leaf.size.toByte()).putInt(data?.size ?: -1).put(leaf)
                if (data == null) dirs[path] = index + 1 else frame.put(data)
            }
            return frame.array()
        }

        private fun malformed(): Nothing = throw ProjectProblem("项目数据不完整或格式无效。请重新读取。")

        private fun decode(body: ByteArray): ProjectFiles = try {
            if (body.size !in 1..MAX_BODY) malformed()
            val input = DataInputStream(body.inputStream())
            val count = input.readUnsignedByte()
            if (count > ProjectRules.COUNT) malformed()
            val dirs = mutableMapOf(0 to "")
            val files = linkedMapOf<String, ByteArray?>()
            repeat(count) { index ->
                val prefix = dirs[input.readUnsignedByte()] ?: malformed()
                val length = input.readUnsignedByte()
                val size = input.readInt()
                if (length !in 1..LEAF || size !in -1..ProjectRules.EACH) malformed()
                val leaf = ByteArray(length).also(input::readFully).toString(Charsets.US_ASCII)
                ProjectRules.checkName(leaf)
                val path = prefix + leaf
                if (path in files) malformed()
                if (size == -1) {
                    dirs[index + 1] = "$path/"
                    files[path] = null
                } else {
                    files[path] = ByteArray(size).also(input::readFully)
                }
            }
            if (input.available() != 0) malformed()
            ProjectRules.check(files)
            files
        } catch (_: EOFException) {
            malformed()
        }
    }
}
