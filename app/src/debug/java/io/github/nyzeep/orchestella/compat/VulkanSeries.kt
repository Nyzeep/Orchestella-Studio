package io.github.nyzeep.orchestella.compat

import java.util.Locale

/** Accept decimal output from Linux tools, never a path or an expression from the file. */
internal class VulkanSeries private constructor(
    val values: DoubleArray,
    val example: Boolean,
) {
    val low = values.min()
    val high = values.max()
    // Normalize in double precision and reserve room for the stroke at both edges.
    private val scale = if ((high - low).isFinite()) 1.0 else 0.5
    val y = FloatArray(values.size) { i ->
        if (low == high) 0.5f
        else (0.91 - 0.82 * ((values[i] * scale - low * scale) / (high * scale - low * scale))).toFloat()
    }

    companion object {
        private const val GUEST_HOME = "/home"
        const val PATH = "$GUEST_HOME/plot.txt"
        const val EXAMPLE = "lua -e 'for i=0,240 do local x=i/12 print(math.sin(x)+0.35*math.cos(2.4*x)) end'"
        const val LIMIT = 2048
        private val decimal = Regex("""[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)?""")
        private val separators = Regex("[ \t\r\n]+")
        fun parse(text: String, example: Boolean = false): VulkanSeries? {
            if (text.length > 65536) return null
            val tokens = text.trim(' ', '\t', '\r', '\n').split(separators, LIMIT + 1)
            if (tokens.size !in 2..LIMIT) return null
            val numbers = DoubleArray(tokens.size)
            for ((i, token) in tokens.withIndex()) {
                if (token.length > 48 || !decimal.matches(token)) return null
                val number = token.toDoubleOrNull() ?: return null
                if (!number.isFinite()) return null
                numbers[i] = number
            }
            return VulkanSeries(numbers, example)
        }

        fun format(value: Double): String = String.format(Locale.ROOT, "%.6g", value)
            .replace(Regex("""(\.\d*?)0+(?=e|$)"""), "$1").replace(Regex("""\.(?=e|$)"""), "")
    }
}
