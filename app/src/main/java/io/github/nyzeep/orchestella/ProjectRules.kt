package io.github.nyzeep.orchestella

import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale

/** All paths are relative to one project, with null marking a directory. */
internal typealias ProjectFiles = Map<String, ByteArray?>

internal interface ProjectTarget {
    val bindingKey: String
    val basePath: String
    val phoneInput: PhoneInput? get() = null
    fun current(): Boolean
    @Throws(IOException::class)
    fun publish(name: String, entries: ProjectFiles)
    @Throws(IOException::class)
    fun snapshot(name: String): ProjectFiles
    fun openGuestPort(): ExecutionSession? = null
}

internal class ProjectProblem(message: String) : IOException(message)

internal object ProjectRules {
    const val COUNT = 192
    const val EACH = 4 * 1024 * 1024
    const val TOTAL = 8 * 1024 * 1024
    const val DEPTH = 6
    private val part = Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,59}")
    private val extra = setOf(".gitignore", ".editorconfig")

    @Throws(IOException::class)
    fun checkName(name: String) {
        if (name !in extra && (!part.matches(name) || ".." in name || name.endsWith('.'))) {
            throw ProjectProblem("项目中含不支持的名称。请使用不超过 60 个字符的英文字母、数字、点、下划线或连字符，并以字母或数字开头。")
        }
    }

    fun checkRoot(name: String) {
        checkName(name)
        if (name.startsWith('.')) throw ProjectProblem("项目根目录不能是隐藏目录。")
    }

    @Throws(IOException::class)
    fun check(entries: ProjectFiles) {
        if (entries.size > COUNT) throw ProjectProblem("项目最多包含 $COUNT 个文件和子目录。")
        val seen = mutableSetOf<String>()
        var bytes = 0
        for ((path, data) in entries) {
            if (path.length > DEPTH * 61 || path.count { it == '/' } >= DEPTH) throw ProjectProblem("项目最多支持 6 层路径。")
            path.split('/').forEach(::checkName)
            if (!seen.add(path.lowercase(Locale.ROOT))) throw ProjectProblem("请先处理仅大小写不同的同名文件。")
            if ('/' in path) {
                val parent = path.substringBeforeLast('/')
                if (parent !in entries || entries[parent] != null) throw ProjectProblem("目录结构不完整，请重新读取。")
            }
            if (data != null) {
                if (data.size > EACH) throw ProjectProblem("单个项目文件不能超过 4 MiB。")
                bytes += data.size
                if (bytes > TOTAL) throw ProjectProblem("项目总大小不能超过 8 MiB。")
            }
        }
    }

    fun digest(files: ProjectFiles): String {
        check(files)
        val md = MessageDigest.getInstance("SHA-256")
        for ((name, bytes) in files.toSortedMap()) {
            val key = name.toByteArray(Charsets.US_ASCII)
            md.update(ByteBuffer.allocate(8).putInt(key.size).putInt(bytes?.size ?: -1).array())
            md.update(key)
            if (bytes != null) md.update(bytes)
        }
        return md.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    enum class State { SAME, PHONE, LINUX, CONFLICT }

    fun compare(base: String, phone: String, linux: String): State = when {
        phone == linux -> State.SAME
        base == phone -> State.LINUX
        base == linux -> State.PHONE
        else -> State.CONFLICT
    }

    /** No removal, implicit conversion or case-only rename on the provider. */
    fun changes(before: ProjectFiles, after: ProjectFiles): List<String> {
        check(before)
        check(after)
        if (before.any { (key, value) -> key !in after || (value == null) != (after[key] == null) }) {
            throw ProjectProblem("本次涉及删除、重命名或文件类型变化。请另存项目，手机原目录不会被删除。")
        }
        return after.keys.filter { it !in before || !after[it].contentEquals(before[it]) }.sorted()
    }
}
