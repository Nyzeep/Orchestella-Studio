package io.github.nyzeep.orchestella.compat

/** Send UTF-8 source as data in a single bounded frame, without shell interpolation. */
object CompatScript {
    private const val GUEST_HOME = "/home"
    const val PATH = "$GUEST_HOME/playground.lua"
    const val MAX_BYTES = 1900
    const val EXAMPLE = """local sum = 0
for i = 1, 10 do
  sum = sum + i
end
print(sum)"""

    @JvmStatic
    fun writeCommand(source: String): String? {
        if (source.isBlank() || source.length > MAX_BYTES || '\u0000' in source) return null
        val bytes = source.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BYTES || bytes.toString(Charsets.UTF_8) != source) return null
        return buildString {
            append("writehex $PATH ")
            for (byte in bytes) {
                val n = byte.toInt() and 255
                append((n ushr 4).digitToChar(16))
                append((n and 15).digitToChar(16))
            }
        }
    }
}
