// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.compat

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/**
 * Inspect stripped ELF program headers in the APK's read-only nativeLibraryDir
 * against CompatAppManifest. Trust comes from installation. Neither data from
 * a workspace nor a path taken from DT_NEEDED/RPATH/RUNPATH can name a file here.
 */
internal object CompatLinuxImages {
    private val libraries: Map<String, String> = CompatAppManifest.entries
        .filter { it.kind == LinuxAppKind.LIBRARY }
        .associate { it.soname to it.id }

    class Install(
        val loader: File,
        val dependencies: List<String>,
        val ptInterp: String? = null,
        val rpathPolicy: String = "none",
        val minPageAlign: Long = CompatAppManifest.MIN_PAGE_ALIGN,
    )

    fun inspect(directory: File, app: LinuxApp): Install = inspectEntry(directory, app.command)

    fun inspect(directory: File, app: UpstreamCliApp): Install = inspectEntry(directory, app.manifestId)

    fun inspectEntry(directory: File, manifestId: String): Install = try {
        inspectInstall(directory, manifestId)
    } catch (_: SecurityException) {
        throw IOException("系统拒绝读取应用依赖")
    }

    private fun inspectInstall(directory: File, rootId: String): Install {
        if (!directory.isAbsolute || !directory.isDirectory || directory.canWrite() ||
            Files.isSymbolicLink(directory.toPath())) throw IOException("安装目录不可用或可写")
        val rootEntry = CompatAppManifest.entry(rootId) ?: throw IOException("未识别的随包程序: $rootId")
        val done = linkedSetOf<String>()
        val pending = mutableSetOf<String>()
        var rootInterp: String? = null
        var rootAlign = Long.MAX_VALUE

        fun visit(id: String) {
            if (id in done) return
            if (!pending.add(id)) throw IOException("$id 存在循环依赖")
            val entry = CompatAppManifest.entry(id) ?: throw IOException("未识别的随包依赖: $id")
            val file = File(directory, entry.file)
            if (!file.isFile) throw IOException("缺少 $id (${entry.file})")
            if (Files.isSymbolicLink(file.toPath()) || file.canWrite() || !file.canRead() || !file.canExecute())
                throw IOException("$id 文件权限或链接异常")
            val info = try {
                RandomAccessFile(file, "r").use { parseElf(it, entry) }
            } catch (e: IOException) {
                throw IOException("$id 无法读取")
            } catch (e: IllegalArgumentException) {
                throw IOException("$id: ${e.message ?: "ARM64 ELF、入口或依赖不受支持"}")
            }
            if (info.needed.toSet() != entry.dtNeeded.toSet()) {
                val missing = entry.dtNeeded.toSet() - info.needed.toSet()
                val extra = info.needed.toSet() - entry.dtNeeded.toSet()
                val detail = buildString {
                    if (missing.isNotEmpty()) append("缺少 ${missing.joinToString(",")}")
                    if (extra.isNotEmpty()) {
                        if (isNotEmpty()) append("，")
                        append("多余 ${extra.joinToString(",")}")
                    }
                }
                throw IOException("$id 的依赖与随包清单不符 ($detail)")
            }
            if (id == rootId) {
                rootInterp = info.ptInterp
            }
            if (info.minAlign < rootAlign) rootAlign = info.minAlign
            info.needed.forEach { visit(it) }
            pending.remove(id)
            done.add(id)
        }

        visit(rootId)
        val loaderEntry = CompatAppManifest.entry("musl")!!
        return Install(
            loader = File(directory, loaderEntry.file),
            dependencies = done.filter { it != rootId },
            ptInterp = rootInterp,
            rpathPolicy = rootEntry.rpathPolicy,
            minPageAlign = if (rootAlign == Long.MAX_VALUE) 0L else rootAlign,
        )
    }

    private class Segment(val offset: Long, val address: Long, val size: Long, val flags: Int, val align: Long) {
        fun contains(start: Long, count: Long) = start >= address && start - address <= size - count
    }

    private class ElfInfo(val needed: List<String>, val ptInterp: String?, val minAlign: Long)

    private fun parseElf(file: RandomAccessFile, entry: CompatManifestEntry): ElfInfo {
        fun block(offset: Long, size: Int): ByteBuffer {
            require(offset >= 0 && size >= 0 && offset <= file.length() - size) { "ELF 越界" }
            file.seek(offset)
            return ByteBuffer.wrap(ByteArray(size).also(file::readFully)).order(ByteOrder.LITTLE_ENDIAN)
        }
        val header = block(0, 64)
        require(header.getInt(0) == 0x464c457f && header.getInt(4) and 0xffffff == 0x010102) { "非 64 位小端 ELF" }
        val osAbi = header.get(7).toInt() and 0xff
        require(osAbi == 0 || osAbi == 3) { "不支持的 ELF OSABI ($osAbi)" }
        require(header.getShort(16).toInt() == 3 && header.getShort(18).toInt() == 183) { "非 ARM64 ET_DYN" }
        require(header.getInt(20) == 1 && header.getShort(52).toInt() == 64) { "不支持的 ELF 版本或头大小" }
        val entryAddr = header.getLong(24)
        val count = header.getShort(56).toInt()
        require(header.getShort(54).toInt() == 56 && count in 1..64) { "程序头表异常" }
        val table = block(header.getLong(32), count * 56)
        val loads = mutableListOf<Segment>()
        var dynamic: ByteBuffer? = null
        var interpSeg: Segment? = null
        var minAlign = Long.MAX_VALUE
        repeat(count) {
            val pos = it * 56
            val type = table.getInt(pos)
            val seg = Segment(
                offset = table.getLong(pos + 8),
                address = table.getLong(pos + 16),
                size = table.getLong(pos + 32),
                flags = table.getInt(pos + 4),
                align = table.getLong(pos + 48),
            )
            when (type) {
                1 -> { // PT_LOAD
                    require(seg.address >= 0 && seg.size >= 0 && seg.offset >= 0) { "PT_LOAD 越界" }
                    require(seg.offset <= file.length() - seg.size && seg.flags and 3 != 3) { "PT_LOAD 不可为 W+X" }
                    require(seg.align >= CompatAppManifest.MIN_PAGE_ALIGN) {
                        "PT_LOAD 页对齐 ${seg.align} 小于 16384"
                    }
                    if (seg.align < minAlign) minAlign = seg.align
                    loads.add(seg)
                }
                2 -> { // PT_DYNAMIC
                    require(dynamic == null && seg.size in 16..8192L && seg.size % 16 == 0L) { "PT_DYNAMIC 异常" }
                    dynamic = block(seg.offset, seg.size.toInt())
                }
                3 -> { // PT_INTERP
                    require(interpSeg == null && seg.size in 2..256L) { "PT_INTERP 段异常" }
                    interpSeg = seg
                }
            }
        }
        val actualInterp = interpSeg?.let { seg ->
            val raw = block(seg.offset, seg.size.toInt()).array()
            require(raw.last() == 0.toByte()) { "PT_INTERP 缺少结尾 NUL" }
            val text = String(raw, 0, raw.size - 1, Charsets.US_ASCII)
            require(text.none { it < ' ' }) { "PT_INTERP 含控制字符" }
            text
        }
        if (entry.ptInterp == null) {
            require(actualInterp == null) { "包含非预期的 PT_INTERP ($actualInterp)" }
        } else {
            require(actualInterp == entry.ptInterp) {
                "PT_INTERP 不符: 期望 ${entry.ptInterp}，实际 ${actualInterp ?: "none"}"
            }
        }
        require(if (entry.executable) entryAddr > 0 && loads.any { it.flags and 1 != 0 && it.contains(entryAddr, 4) }
                else entryAddr == 0L) { "ELF 入口点异常" }
        val tags = requireNotNull(dynamic) { "缺少 PT_DYNAMIC" }
        var strAddr = -1L
        var strSize = -1L
        var soNameOff = -1L
        val imports = mutableListOf<Long>()
        val rpaths = mutableListOf<Long>()
        while (true) {
            require(tags.remaining() >= 16) { "PT_DYNAMIC 未以 DT_NULL 结束" }
            val tag = tags.long
            val value = tags.long
            when (tag) {
                0L -> break
                1L -> imports.add(value)
                5L -> { require(strAddr == -1L) { "重复 DT_STRTAB" }; strAddr = value }
                10L -> { require(strSize == -1L) { "重复 DT_STRSZ" }; strSize = value }
                14L -> { require(soNameOff == -1L) { "重复 DT_SONAME" }; soNameOff = value }
                15L, 29L -> rpaths.add(value) // DT_RPATH / DT_RUNPATH
                22L -> throw IllegalArgumentException("包含禁止的 TEXTREL 重定位")
            }
        }
        require(strSize in 1..65536L && imports.size <= libraries.size) { "DT_STRTAB 或依赖数量异常" }
        val load = requireNotNull(loads.singleOrNull { it.contains(strAddr, strSize) }) { "DT_STRTAB 不在 PT_LOAD 中" }
        val strings = block(load.offset + (strAddr - load.address), strSize.toInt()).array()
        fun readStr(index: Long): String {
            require(index in 0 until strSize) { "字符串偏移越界" }
            val start = index.toInt()
            var end = start
            while (end < strings.size && strings[end] != 0.toByte()) end++
            require(end < strings.size && end - start in 1..64) { "字符串长度异常" }
            return String(strings, start, end - start, Charsets.US_ASCII)
        }
        for (rpOff in rpaths) {
            val rp = readStr(rpOff)
            require(entry.rpathPolicy == "origin-only" && rp == "\$ORIGIN") {
                "包含不受信任的 RPATH/RUNPATH ($rp)"
            }
        }
        val actualSoName = readStr(soNameOff)
        require(actualSoName == entry.soname) { "SONAME 不符: 期望 ${entry.soname}，实际 $actualSoName" }
        val ids = imports.map { off ->
            val dep = readStr(off)
            require('/' !in dep && ".." !in dep && dep.none { it < ' ' }) { "DT_NEEDED 包含非法路径 ($dep)" }
            requireNotNull(libraries[dep]) { "DT_NEEDED 未在受信任清单中 ($dep)" }
        }
        require(ids.distinct().size == ids.size) { "存在重复 DT_NEEDED" }
        require(if (entry.soname == "libc.so") ids.isEmpty() else "musl" in ids) { "基础 libc.so 依赖异常" }
        return ElfInfo(ids, actualInterp, minAlign)
    }
}
