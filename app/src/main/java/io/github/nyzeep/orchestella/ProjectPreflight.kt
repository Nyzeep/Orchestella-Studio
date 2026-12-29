package io.github.nyzeep.orchestella

/** Bounded metadata review before taking a durable grant or opening a single file. */
internal data class ProjectPreflight(
    val folder: String,
    val files: Int,
    val folders: Int,
    val depth: Int,
    val bytes: Long,
    val unknown: Int,
    val skipped: Map<String, Int>,
    val issues: List<String>,
    val incomplete: Boolean,
    val fingerprint: String,
) {
    val allowed get() = !incomplete && issues.isEmpty()

    fun describe(): String = buildString {
        appendLine(folder)
        append(if (incomplete) "已检查部分目录，" else "将复制")
        appendLine("$files 个文件、$folders 个子目录，最深 $depth 层。")
        append("已知大小 $bytes 字节。")
        if (unknown > 0) append("另有 $unknown 个大小未知，读取时复核上限。")
        if (skipped.isNotEmpty()) {
            append("\n保留在手机，不读取内容或写回\n")
            append(skipped.toSortedMap().entries.joinToString("、") { "${it.key}（${it.value}）" })
        }
        if (issues.isNotEmpty()) append("\n" + issues.joinToString("\n"))
        if (incomplete) append("\n未检查所有内容，请调整排除项或选择更小的文件夹。")
    }

    companion object {
        val optional = listOf("node_modules", "build", "__pycache__")
        const val LIMITS = "项目最多 192 项（含子目录）、6 层。单个文件最多 4 MiB，合计 8 MiB。"
        const val PROTECTED = ".git、.ssh、.env 和 .env.* 始终保留在手机。"

        fun omitted(name: String, directory: Boolean, excluded: Set<String>): String? {
            val lower = name.lowercase(java.util.Locale.ROOT)
            return when {
                lower == ".git" || lower == ".ssh" || lower == ".env" -> lower
                lower.startsWith(".env.") -> ".env.*"
                directory && name in excluded -> name
                else -> null
            }
        }

        fun checkIncluded(files: ProjectFiles, excluded: Set<String>) {
            require(optional.containsAll(excluded))
            for ((path, bytes) in files) {
                if (bytes == null && path.substringAfterLast('/') in excluded) {
                    throw ProjectProblem("Linux 副本含已排除的目录。请移出该目录，或将完整副本另存到新位置。")
                }
            }
        }
    }
}
