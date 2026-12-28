package io.github.nyzeep.orchestella.compat

import io.github.nyzeep.orchestella.PhoneInput
import io.github.nyzeep.orchestella.ProjectFiles
import io.github.nyzeep.orchestella.ProjectProblem
import io.github.nyzeep.orchestella.ProjectRules
import io.github.nyzeep.orchestella.ProjectTarget
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InterruptedIOException

/** One picker target stays bound to its original child, even while the activity is stopped. */
internal class CompatProjectTarget(
    private val connected: () -> Boolean,
    override val phoneInput: PhoneInput = PhoneInput(),
    private val transfer: (Request) -> Reply,
) : ProjectTarget {
    override val bindingKey = "lite"
    override val basePath = CompatFiles.HOME
    override fun current(): Boolean = connected()

    override fun publish(name: String, entries: ProjectFiles) {
        request(name, entries)
    }

    override fun snapshot(name: String): ProjectFiles = request(name, null)

    private fun request(name: String, entries: ProjectFiles?): ProjectFiles {
        checkSession()
        val reply = transfer(Request(name, entries))
        checkSession()
        val message = when (reply.exitCode) {
            0 -> return reply.files
            2 -> "请检查目录和文件名，移除链接、特殊文件及大小写或规范化后重名的项目。"
            3 -> "找不到项目。请用 ls /home 检查目录名。"
            CompatFiles.EXISTS -> "已有同名项目或文件。请检查大小写，换一个项目名再试。"
            CompatFiles.TOO_LARGE -> "项目最多 ${ProjectRules.COUNT} 项、${ProjectRules.DEPTH} 层，每文件最多 4 MiB，总计最多 8 MiB。"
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

    class Reply(val exitCode: Int, val files: ProjectFiles = emptyMap())

    // Retain just the sorted references during a publish. Read snapshots
    // directly into the final file arrays, never a second project-sized frame.
    class Request(private val root: String, entries: ProjectFiles?) {
        private val files: ProjectFiles?

        init {
            ProjectRules.checkRoot(root)
            if (entries != null) ProjectRules.check(entries)
            files = entries?.toSortedMap(ProjectRules.order)
        }

        fun writeTo(output: DataOutputStream) {
            val body = files?.let { 1 + it.entries.sumOf { (path, data) ->
                6 + path.substringAfterLast('/').toByteArray().size + (data?.size ?: 0)
            } }
            val name = root.toByteArray()
            output.writeInt(MAGIC)
            output.writeInt(name.size)
            output.writeInt(body ?: -1)
            output.write(name)
            if (files == null) return
            // Parents sort first and always reference an earlier record. Zero is the root.
            val dirs = mutableMapOf("" to 0)
            output.writeByte(files.size)
            files.entries.forEachIndexed { index, (path, data) ->
                val parent = dirs[path.substringBeforeLast('/', "")] ?: malformed()
                val leaf = path.substringAfterLast('/').toByteArray()
                output.writeByte(parent)
                output.writeByte(leaf.size)
                output.writeInt(data?.size ?: -1)
                output.write(leaf)
                if (data == null) dirs[path] = index + 1 else chunks(data.size) { offset, length ->
                    output.write(data, offset, length)
                }
            }
        }

        fun readFrom(input: DataInputStream): Reply {
            val header = CompatProtocol.readHeader(input, if (files == null) MAX_BODY else 0)
            if (header.code != 0 || files != null) {
                if (header.size != 0) malformed()
                return Reply(header.code)
            }
            return Reply(0, decode(input, header.size))
        }
    }

    companion object {
        private const val MAGIC = 0x4f435031 // OCP1
        private const val LEAF = ProjectRules.LEAF_BYTES
        const val MAX_BODY = 1 + ProjectRules.COUNT * (6 + LEAF) + ProjectRules.TOTAL

        private inline fun chunks(size: Int, transfer: (Int, Int) -> Unit) {
            var offset = 0
            while (offset < size) {
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                val length = minOf(size - offset, 64 * 1024)
                transfer(offset, length)
                offset += length
            }
        }

        private fun malformed(): Nothing = throw ProjectProblem("项目数据不完整或格式无效。请重新读取。")

        private fun decode(input: DataInputStream, bodySize: Int): ProjectFiles {
            if (bodySize == 0) malformed()
            var remaining = bodySize - 1
            var budget = ProjectRules.TOTAL
            val count = input.readUnsignedByte()
            if (count > ProjectRules.COUNT) malformed()
            val dirs = mutableMapOf(0 to "")
            val files = linkedMapOf<String, ByteArray?>()
            repeat(count) { index ->
                if (remaining < 6) malformed()
                val prefix = dirs[input.readUnsignedByte()] ?: malformed()
                val length = input.readUnsignedByte()
                val size = input.readInt()
                remaining -= 6 + length
                if (length !in 1..LEAF || remaining < 0 || size !in -1..ProjectRules.EACH ||
                    size > remaining || size > budget) malformed()
                val leaf = ProjectRules.decode(ByteArray(length).also(input::readFully))
                ProjectRules.checkName(leaf)
                val path = prefix + leaf
                if (path in files) malformed()
                if (size == -1) {
                    dirs[index + 1] = "$path/"
                    files[path] = null
                } else {
                    budget -= size
                    remaining -= size
                    val data = ByteArray(size)
                    chunks(size) { offset, n -> input.readFully(data, offset, n) }
                    files[path] = data
                }
            }
            if (remaining != 0) malformed()
            ProjectRules.check(files)
            return files
        }
    }
}
