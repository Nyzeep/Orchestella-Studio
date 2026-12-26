package io.github.nyzeep.orchestella.compat

import java.nio.ByteBuffer

/** OCX1 operates only on names directly inside /home, independently of cd. */
internal object CompatFiles {
    const val HOME = "/home"
    const val LIMIT = 65536
    const val EXISTS = 4
    const val TOO_LARGE = 5
    private val leaf = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,59}")

    fun valid(name: String): Boolean = leaf.matches(name) && ".." !in name && !name.endsWith('.')

    // A missing name requests a directory listing. A missing payload requests
    // a read. Zero bytes are a real file and must never be treated as a read.
    fun frame(name: String? = null, data: ByteArray? = null): ByteArray? {
        if (name == null && data != null || name != null && !valid(name)) return null
        if (data != null && data.size > LIMIT) return null
        val bytes = name.orEmpty().toByteArray(Charsets.US_ASCII)
        return ByteBuffer.allocate(12 + bytes.size + (data?.size ?: 0)).apply {
            putInt(0x4f435831)
            putInt(bytes.size)
            putInt(data?.size ?: -1)
            put(bytes)
            if (data != null) put(data)
        }.array()
    }

    fun entries(data: ByteArray): List<String> = data.toString(Charsets.US_ASCII)
        .splitToSequence('\n').filter(::valid).distinct().sorted().toList()

    fun instructions(path: String, size: Int): String {
        val hint = when {
            path.endsWith(".json") || path.endsWith(".json.gz") -> "可输入 json < $path 校验并排版。"
            path.endsWith(".md", ignoreCase = true) ->
                "可输入 md2html --github < $path > out.html 渲染为 HTML（>64 KiB 可用 apps --stream md2html --github < $path > out.html）。请使用新的输出文件名。"
            path.endsWith(".csv", ignoreCase = true) ->
                "首行为表头的 UTF-8 文件可输入 csvsql 'select * from data limit 5' < $path 查看前 5 行。"
            path.endsWith(".b64") -> "可输入 base64 -d < $path > out.bin 解码。请使用新的输出文件名。"
            path.endsWith(".gz") -> "可输入 gunzip < $path > out.bin（>64 KiB 可用 apps --stream minigzip -d < $path > out.bin）。请使用新的输出文件名。"
            path.endsWith(".sql") -> "可输入 edit $path 查看。仅运行可信脚本。"
            path == VulkanSeries.PATH -> "如果文件中有 2 至 2,048 个用空格或换行分隔的数，可输入 vkview 绘图。"
            path.endsWith(".lua") || path.endsWith(".sh") -> "可用 edit $path 查看。仅运行可信脚本。"
            else -> "处理结果保存在 /home 后，可点「文件」导出。"
        }
        return "$path\n$size 字节\n\n输入以下命令查看字节数\nwc -c $path\n\n$hint"
    }
}
