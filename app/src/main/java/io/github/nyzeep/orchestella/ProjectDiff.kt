package io.github.nyzeep.orchestella

/** Pure diff and conflict summary between a phone SAF tree snapshot and a Linux workspace copy. */
internal object ProjectDiff {
    private const val TEXT_LIMIT = 64 * 1024
    // Store file fingerprints only. Missing, directory and empty file are distinct.
    fun index(files: ProjectFiles): Map<String, String> {
        ProjectRules.check(files)
        return files.mapValues { (_, bytes) ->
            if (bytes == null) "dir" else ProjectRules.digest(mapOf("file" to bytes))
        }
    }

    enum class Side(val label: String) {
        PHONE("只在手机改动"), LINUX("只在 Linux 改动"), BOTH("双方改动"), UNKNOWN(""),
    }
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
        val side: Side = Side.UNKNOWN,
        val alternate: String? = null,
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
            val origin = if (side == Side.UNKNOWN) "" else "${side.label} · "
            val copy = alternate?.let { " · Linux 版另存为 $it" }.orEmpty()
            return "${kind.marker} $path [$origin${kind.label} · $delta$copy]"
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
        val phoneDigest: String,
        val linuxDigest: String,
        val entries: List<Entry>,
        val caseConflicts: List<Pair<String, String>>,
        val hasStructuralChange: Boolean,
        val combined: ProjectFiles?,
    ) {
        val phoneDigestPrefix get() = phoneDigest.take(12)
        val linuxDigestPrefix get() = linuxDigest.take(12)

        fun formatPreview(maxEntries: Int = 8, maxChars: Int = 900): String = buildString {
            if (entries.any { it.side != Side.UNKNOWN }) {
                appendLine(listOf(Side.PHONE, Side.LINUX, Side.BOTH).joinToString(" · ") { side ->
                    "${side.label} ${entries.count { it.side == side }}"
                })
            }
            appendLine("原件位置: $sourceLabel")
            appendLine("Linux 副本: $copyPath（独立快照副本，非读写挂载）")
            appendLine("写回状态: $unwrittenStatus")
            appendLine("摘要: 手机 $phoneFileCount 文件/$phoneTotalBytes B ($phoneDigestPrefix) · Linux $linuxFileCount 文件/$linuxTotalBytes B ($linuxDigestPrefix)")
            if (caseConflicts.isNotEmpty()) {
                appendLine("大小写或 Unicode 规范化冲突 · " + caseConflicts.take(3).joinToString("、") { "${it.first} <-> ${it.second}" })
            }
            if (hasStructuralChange) {
                appendLine("结构变化: 含删除或类型变化，不会覆盖或删除手机原件。")
            }
            if (entries.isEmpty()) {
                append("差异明细: 两端文件内容一致。")
                return@buildString
            }
            appendLine("差异明细 (${entries.size} 项，手机 → Linux):")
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
        base: Map<String, String>? = null,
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
        val allKeys = (phone.keys + linux.keys).toSortedSet(ProjectRules.order)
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
        val conflicts = findCaseConflicts(allKeys)
        val changes = if (base == null) entries else {
            // Both complete trees have already been validated and hashed. Only
            // divergent paths need a per-file comparison against the sync base.
            fun revision(files: ProjectFiles, path: String): String? {
                if (path !in files) return null
                val bytes = files[path] ?: return "dir"
                return ProjectRules.digest(mapOf("file" to bytes))
            }
            entries.map { entry ->
                entry.copy(side = when (base[entry.path]) {
                    revision(phone, entry.path) -> Side.LINUX
                    revision(linux, entry.path) -> Side.PHONE
                    else -> Side.BOTH
                })
            }
        }
        val alternates = mutableMapOf<String, String>()
        val combined = if (state == ProjectRules.State.CONFLICT && base != null && conflicts.isEmpty()) {
            combine(phone, linux, changes, alternates)
        } else null
        return Report(
            sourceLabel = sourceLabel,
            copyPath = copyPath,
            state = state,
            unwrittenStatus = unwrittenStatus,
            phoneFileCount = phone.values.count { it != null },
            phoneTotalBytes = phone.values.sumOf { (it?.size ?: 0).toLong() },
            linuxFileCount = linux.values.count { it != null },
            linuxTotalBytes = linux.values.sumOf { (it?.size ?: 0).toLong() },
            phoneDigest = phoneDigest,
            linuxDigest = linuxDigest,
            entries = changes.sortedByDescending { it.side == Side.BOTH }.map {
                if (combined == null) it else it.copy(alternate = alternates[it.path])
            },
            caseConflicts = conflicts,
            hasStructuralChange = hasStructural,
            combined = combined,
        )
    }

    /** Only for a NEW directory. Never propagate a deletion, choose a winner by
     * mtime or replace a different type. An ambiguous union falls back to two trees. */
    private fun combine(
        phone: ProjectFiles, linux: ProjectFiles, changes: List<Entry>, alternates: MutableMap<String, String>,
    ): ProjectFiles? {
        val result = (linux + phone).toMutableMap()
        val reserved = result.keys.mapTo(mutableSetOf(), ProjectRules::alias)
        for (entry in changes) {
            val path = entry.path
            if (path !in phone || path !in linux) continue
            if (phone[path] == null || linux[path] == null) return null
            when (entry.side) {
                Side.PHONE -> Unit
                Side.LINUX -> result[path] = linux[path]
                Side.BOTH -> {
                    val leaf = path.substringAfterLast('/')
                    val prefix = path.removeSuffix(leaf)
                    val stem = leaf.trimStart('.')
                    val copy = (1..ProjectRules.COUNT).firstNotNullOfOrNull { i ->
                        val suffix = if (i == 1) ".linux" else ".linux-$i"
                        val candidate = prefix + ProjectRules.withSuffix(stem, suffix)
                        candidate.takeIf { reserved.add(ProjectRules.alias(it)) }
                    } ?: return null
                    result[copy] = linux[path]
                    alternates[path] = copy
                }
                Side.UNKNOWN -> return null
            }
        }
        return try {
            ProjectRules.check(result)
            result
        } catch (_: ProjectProblem) { null }
    }

    fun findCaseConflicts(paths: Collection<String>): List<Pair<String, String>> {
        val firstByLower = mutableMapOf<String, String>()
        val conflicts = mutableListOf<Pair<String, String>>()
        for (path in paths.sortedWith(ProjectRules.order)) {
            val lower = ProjectRules.alias(path)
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
