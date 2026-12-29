package io.github.nyzeep.orchestella

import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.text.Normalizer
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
    const val LEAF_BYTES = 255
    const val PATH_BYTES = DEPTH * (LEAF_BYTES + 1) - 1
    const val VERSION = 2
    private val part = Regex("""[\p{L}\p{Nd}][\p{L}\p{Nd}\p{M}_.-]*""")
    private val legacy = Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,59}")
    private val extra = setOf(".gitignore", ".editorconfig")

    // Scalar order equals unsigned UTF-8 byte order. UTF-16 natural order differs
    // for supplementary letters next to high BMP letters.
    @JvmField val order = Comparator<String> { left, right ->
        var i = 0
        while (i < left.length && i < right.length) {
            val a = left.codePointAt(i)
            val b = right.codePointAt(i)
            if (a != b) return@Comparator a.compareTo(b)
            i += Character.charCount(a)
        }
        left.length.compareTo(right.length)
    }

    // A collision blocks the operation. Never normalize the actual name or digest.
    fun alias(path: String): String = Normalizer.normalize(
        Normalizer.normalize(path, Normalizer.Form.NFC).lowercase(Locale.ROOT).uppercase(Locale.ROOT),
        Normalizer.Form.NFC,
    )

    fun decode(bytes: ByteArray): String = bytes.toString(Charsets.UTF_8).also {
        if (!it.toByteArray().contentEquals(bytes)) throw ProjectProblem("项目路径不是有效的 UTF-8。")
    }

    // GNU sh and the freestanding broker have no portable Unicode normalizer.
    // Authorize a bounded NUL-framed list and bind it to a second guest scan.
    fun checkRootSlot(name: String, writing: Boolean, names: ByteArray) {
        val wanted = alias(name)
        var found = false
        var start = 0
        for (end in names.indices) {
            if (names[end] != 0.toByte()) continue
            if (end - start !in 1..LEAF_BYTES) throw ProjectProblem("项目根目录列表无效。")
            val other = decode(names.copyOfRange(start, end))
            if ('/' in other) throw ProjectProblem("项目根目录名称无效。")
            if (alias(other) == wanted) {
                if (writing || found || other != name) throw ProjectProblem("项目根目录存在同名、大小写或 Unicode 规范化冲突。")
                found = true
            }
            start = end + 1
        }
        if (start != names.size) throw ProjectProblem("项目根目录列表不完整。")
        if (!writing && !found) throw ProjectProblem("未找到 Linux 项目，请检查目录名。")
    }

    fun fits(name: String) = name.length <= LEAF_BYTES && name.toByteArray().size <= LEAF_BYTES

    fun withSuffix(name: String, suffix: String): String {
        var end = name.length
        while (end > 0 && !fits(name.substring(0, end) + suffix)) {
            end -= Character.charCount(name.codePointBefore(end))
        }
        return name.substring(0, end).trimEnd('.') + suffix
    }

    @Throws(IOException::class)
    fun checkName(name: String) {
        if (name !in extra && (!fits(name) || !part.matches(name) || ".." in name || name.endsWith('.'))) {
            throw ProjectProblem("名称限 255 个 UTF-8 字节，以字母、汉字或数字开头。可含组合标记、点、下划线和连字符。不能含连续的点或以点结尾。")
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
            if (path.length > PATH_BYTES || path.count { it == '/' } >= DEPTH) throw ProjectProblem("项目最多支持 6 层路径。")
            path.split('/').forEach(::checkName)
            if (!seen.add(alias(path))) throw ProjectProblem("请先处理大小写或 Unicode 规范化后重名的文件。")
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

    // Version is persisted with the link and both pending snapshots. ASCII-only
    // v1 has identical framing, but must never verify a name it could not encode.
    fun legacyName(name: String) = name in extra || legacy.matches(name)

    fun checkVersion(paths: Collection<String>, version: Int) {
        if (version == VERSION) return
        if (version != 1 || paths.any { !it.split('/').all(::legacyName) }) {
            throw ProjectProblem("记录版本与文件名不符。请从「另存 Linux 项目到手机」单独保存，再重新关联。")
        }
    }

    fun matches(files: ProjectFiles, expected: String, version: Int): Boolean {
        checkVersion(files.keys, version)
        return digest(files) == expected
    }

    fun hex(bytes: ByteArray): String {
        val result = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val b = bytes[i].toInt() and 255
            result[2 * i] = Character.forDigit(b ushr 4, 16)
            result[2 * i + 1] = Character.forDigit(b and 15, 16)
        }
        return result.concatToString()
    }

    fun digest(files: ProjectFiles): String {
        check(files)
        val md = MessageDigest.getInstance("SHA-256")
        val frame = ByteBuffer.allocate(8)
        for ((name, bytes) in files.toSortedMap(order)) {
            val key = name.toByteArray(Charsets.UTF_8)
            frame.clear()
            md.update(frame.putInt(key.size).putInt(bytes?.size ?: -1).array())
            md.update(key)
            if (bytes != null) md.update(bytes)
        }
        return hex(md.digest())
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
        return after.keys.filter { it !in before || !after[it].contentEquals(before[it]) }.sortedWith(order)
    }
}
