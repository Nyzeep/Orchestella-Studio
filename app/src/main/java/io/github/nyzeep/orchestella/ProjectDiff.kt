package io.github.nyzeep.orchestella

import java.util.Locale

/** Pure diff and conflict summary between a phone SAF tree snapshot and a Linux workspace copy. */
internal object ProjectDiff {
    private const val TEXT_LIMIT = 64 * 1024
    enum class Kind(val marker: String, val label: String) {
        ADDED("+", "新增"),
        MODIFIED("~", "修改"),
        REMOVED_OR_TYPE_CHANGED("!", "删除或类型变化"),
    }

    data class Entry(
        val path: String,
        val kind: Kind,
        val phoneBytes: Int?,
        val linuxBytes: Int?,
        val isDirectory: Boolean,
        val isBinary: Boolean,
        val linePreview: List<String>,
    ) {
        fun formatSummary(): String {
            val delta = when {
                isDirectory -> "目录"
                kind == Kind.ADDED -> "0 -> ${linuxBytes ?: 0} B"
                kind == Kind.REMOVED_OR_TYPE_CHANGED -> "${phoneBytes ?: 0} -> 已移除/变更"
                else -> {
                    val before = phoneBytes ?: 0
                    val after = linuxBytes ?: 0
                    val diff = after - before
                    val sign = if (diff >= 0) "+" else ""
                    "$before -> $after B (${sign}$diff B)"
                }
            }
            return "${kind.marker} $path [${kind.label} · $delta]"
        }
    }

    data class Report(
        val sourceLabel: String,
        val copyPath: String,
        val state: ProjectRules.State,
        val unwrittenStatus: String,
        val phoneFileCount: Int,
        val phoneTotalBytes: Long,
        val linuxFileCount: Int,
        val linuxTotalBytes: Long,
        val phoneDigestPrefix: String,
        val linuxDigestPrefix: String,
        val entries: List<Entry>,
        val caseConflicts: List<Pair<String, String>>,
        val hasStructuralChange: Boolean,
    ) {
        fun formatPreview(maxEntries: Int = 8, maxChars: Int = 900): String = buildString {
            appendLine("原件位置: $sourceLabel")
            appendLine("Linux 副本: $copyPath（独立快照副本，非读写挂载）")
            appendLine("写回状态: $unwrittenStatus")
            appendLine("摘要: 手机 $phoneFileCount 文件/$phoneTotalBytes B ($phoneDigestPrefix) · Linux $linuxFileCount 文件/$linuxTotalBytes B ($linuxDigestPrefix)")
            if (caseConflicts.isNotEmpty()) {
                appendLine("大小写冲突: " + caseConflicts.take(3).joinToString("、") { "${it.first} <-> ${it.second}" })
            }
            if (hasStructuralChange) {
                appendLine("结构变化: 含删除或类型变化，不会覆盖或删除手机原件。")
            }
            if (entries.isEmpty()) {
                append("差异明细: 两端文件内容一致。")
                return@buildString
            }
            appendLine("差异明细 (${entries.size} 项):")
            var shown = 0
            for (entry in entries) {
                if (shown >= maxEntries || length >= maxChars) {
                    appendLine("…其余 ${entries.size - shown} 项未展开")
                    break
                }
                appendLine(entry.formatSummary())
                if (maxOf(entry.phoneBytes ?: 0, entry.linuxBytes ?: 0) > TEXT_LIMIT) {
                    appendLine("  [超过 64 KiB，仅显示字节差异]")
                } else if (entry.isBinary && entry.kind == Kind.MODIFIED) {
                    appendLine("  [二进制内容已变化，仅显示字节差异]")
                } else {
                    for (line in entry.linePreview) {
                        if (length >= maxChars) break
                        appendLine("  $line")
                    }
                }
                shown++
            }
        }.trimEnd()
    }

    fun compare(
        sourceLabel: String,
        copyPath: String,
        baseDigest: String,
        phone: ProjectFiles,
        linux: ProjectFiles,
    ): Report {
        val phoneDigest = ProjectRules.digest(phone)
        val linuxDigest = ProjectRules.digest(linux)
        val state = ProjectRules.compare(baseDigest, phoneDigest, linuxDigest)
        val unwrittenStatus = when (state) {
            ProjectRules.State.SAME -> "已一致 · 无未写回修改"
            ProjectRules.State.LINUX -> "有未写回修改（尚未写入手机原目录）"
            ProjectRules.State.PHONE -> "手机原件有更新（Linux 副本尚未更新）"
            ProjectRules.State.CONFLICT -> "两端均有未合并修改（已暂停写回，原件均未覆盖）"
        }
        val allKeys = (phone.keys + linux.keys).toSortedSet()
        val entries = mutableListOf<Entry>()
        var hasStructural = false
        for (path in allKeys) {
            val inPhone = path in phone
            val inLinux = path in linux
            val pBytes = phone[path]
            val lBytes = linux[path]
            when {
                inPhone && !inLinux -> {
                    hasStructural = true
                    entries += Entry(path, Kind.REMOVED_OR_TYPE_CHANGED, pBytes?.size, null, pBytes == null, false, emptyList())
                }
                inPhone && inLinux && (pBytes == null) != (lBytes == null) -> {
                    hasStructural = true
                    entries += Entry(path, Kind.REMOVED_OR_TYPE_CHANGED, pBytes?.size, lBytes?.size, lBytes == null, false, emptyList())
                }
                !inPhone && inLinux -> {
                    val preview = lBytes?.takeIf { it.size <= TEXT_LIMIT }
                    val binary = preview != null && !isPlainText(preview)
                    entries += Entry(
                        path = path,
                        kind = Kind.ADDED,
                        phoneBytes = null,
                        linuxBytes = lBytes?.size,
                        isDirectory = lBytes == null,
                        isBinary = binary,
                        linePreview = if (preview != null && !binary) addedPreview(preview) else emptyList(),
                    )
                }
                inPhone && inLinux && pBytes != null && lBytes != null && !pBytes.contentEquals(lBytes) -> {
                    val preview = maxOf(pBytes.size, lBytes.size) <= TEXT_LIMIT
                    val binary = preview && (!isPlainText(pBytes) || !isPlainText(lBytes))
                    entries += Entry(
                        path = path,
                        kind = Kind.MODIFIED,
                        phoneBytes = pBytes.size,
                        linuxBytes = lBytes.size,
                        isDirectory = false,
                        isBinary = binary,
                        linePreview = if (preview && !binary) textDiffPreview(pBytes, lBytes) else emptyList(),
                    )
                }
            }
        }
        return Report(
            sourceLabel = sourceLabel,
            copyPath = copyPath,
            state = state,
            unwrittenStatus = unwrittenStatus,
            phoneFileCount = phone.values.count { it != null },
            phoneTotalBytes = phone.values.sumOf { (it?.size ?: 0).toLong() },
            linuxFileCount = linux.values.count { it != null },
            linuxTotalBytes = linux.values.sumOf { (it?.size ?: 0).toLong() },
            phoneDigestPrefix = phoneDigest.take(12),
            linuxDigestPrefix = linuxDigest.take(12),
            entries = entries,
            caseConflicts = findCaseConflicts(allKeys),
            hasStructuralChange = hasStructural,
        )
    }

    fun findCaseConflicts(paths: Collection<String>): List<Pair<String, String>> {
        val firstByLower = mutableMapOf<String, String>()
        val conflicts = mutableListOf<Pair<String, String>>()
        for (path in paths.sorted()) {
            val lower = path.lowercase(Locale.ROOT)
            val prev = firstByLower.putIfAbsent(lower, path)
            if (prev != null && prev != path) {
                conflicts += prev to path
            }
        }
        return conflicts
    }

    private fun isPlainText(bytes: ByteArray): Boolean {
        if (bytes.contains(0)) return false
        val decoded = bytes.toString(Charsets.UTF_8)
        return decoded.toByteArray(Charsets.UTF_8).contentEquals(bytes)
    }

    private fun addedPreview(bytes: ByteArray): List<String> =
        bytes.toString(Charsets.UTF_8).lineSequence().take(2).map { "+ ${clip(it)}" }.toList()

    private fun textDiffPreview(before: ByteArray, after: ByteArray): List<String> {
        val oldLines = before.toString(Charsets.UTF_8).lineSequence().iterator()
        val newLines = after.toString(Charsets.UTF_8).lineSequence().iterator()
        var idx = 0
        while (oldLines.hasNext() || newLines.hasNext()) {
            val a = if (oldLines.hasNext()) oldLines.next() else null
            val b = if (newLines.hasNext()) newLines.next() else null
            idx++
            if (a != b) return listOfNotNull(a?.let { "- L$idx: ${clip(it)}" }, b?.let { "+ L$idx: ${clip(it)}" })
        }
        return listOf("换行格式有变化")
    }

    private fun clip(line: String, max: Int = 72): String =
        if (line.length <= max) line else line.take(max - 1) + "…"
}
