package io.github.nyzeep.orchestella.compat

import java.nio.ByteBuffer

/** An absolute path keeps a draft bound to its file even after a cd. */
object CompatScript {
    private const val GUEST_HOME = "/home"
    const val PATH = "$GUEST_HOME/playground.lua"
    const val MAX_BYTES = 65536
    const val NEW_FILE = 3
    const val EXAMPLE = """local sum = 0
for i = 1, 10 do
  sum = sum + i
end
print(sum)"""

    fun resolvePath(argument: String, cwd: String): String? {
        if (argument.any { it.isISOControl() }) return null
        val name = argument.trim().removeSurrounding("'").removeSurrounding("\"")
        if (name.isBlank() || name.endsWith('/') || name.substringAfterLast('/') in listOf(".", "..")) return null
        val absolute = if (name.startsWith('/')) name else "$cwd/$name"
        if (absolute.any { it.isISOControl() || it in "'\"<>|;&" }) return null
        val parts = mutableListOf<String>()
        for (part in absolute.split('/')) when (part) {
            "", "." -> Unit
            ".." -> if (parts.isEmpty()) return null else parts.removeAt(parts.lastIndex)
            else -> {
                if (part.toByteArray().size > 255) return null
                parts.add(part)
            }
        }
        if (parts.size < 2 || parts.first() !in listOf("home", "tmp")) return null
        val path = parts.joinToString("/", prefix = "/")
        val bytes = path.toByteArray()
        return path.takeIf { bytes.size <= CompatProtocol.PATH_BYTES && bytes.toString(Charsets.UTF_8) == path }
    }

    fun runCommand(path: String): String? {
        if (resolvePath(path, "/") != path) return null
        return when {
            path.endsWith(".lua") -> "lua '$path'"
            path.endsWith(".sh") -> "sh '$path'"
            path.endsWith(".sql") -> "sql < '$path'"
            path.endsWith(".json") -> "json < '$path'"
            else -> null
        }
    }

    fun sourceBytes(source: String): ByteArray? {
        if (source.length > MAX_BYTES || '\u0000' in source) return null
        val bytes = source.toByteArray(Charsets.UTF_8)
        return bytes.takeIf { it.size <= MAX_BYTES && it.toString(Charsets.UTF_8) == source }
    }

    /** OCF1 request. A length of -1 requests a read, zero writes an empty file. */
    fun frame(path: String, source: String?): ByteArray? {
        if (resolvePath(path, "/") != path) return null
        val name = path.toByteArray()
        val data = if (source == null) null else sourceBytes(source) ?: return null
        return ByteBuffer.allocate(12 + name.size + (data?.size ?: 0)).apply {
            putInt(0x4f434631)
            putInt(name.size)
            putInt(data?.size ?: -1)
            put(name)
            if (data != null) put(data)
        }.array()
    }
}
