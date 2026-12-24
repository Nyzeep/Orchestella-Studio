// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.compat

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/**
 * Inspect the stripped ELF program headers in the APK's read-only nativeLibraryDir.
 * Trust comes from installation. Neither data from a workspace nor a path taken
 * from DT_NEEDED can name a file here. musl supplies libc.so itself.
 */
internal object CompatLinuxImages {
    private val libraries = mapOf(
        "libc.so" to "musl",
        "liborchestella_sqlite.so" to "sqlite",
        "liborchestella_sqlfuncs.so" to "sqlfuncs",
        "liborchestella_zlib.so" to "zlib",
        "liborchestella_gzstream.so" to "gzstream",
    )

    // A valid SONAME alone does not establish that an upgraded or partially
    // installed executable still has its intended direct dependency graph.
    private fun expected(id: String): Set<String> = when (id) {
        "musl" -> emptySet()
        "sqlite", "zlib" -> setOf("musl")
        "sqlfuncs" -> setOf("sqlite", "musl")
        "sql", "query", "csvsql" -> setOf("sqlfuncs", "sqlite", "musl")
        "sha3sum", "base64", "unbase64" -> setOf("sqlfuncs", "musl")
        "gzstream", "crc32" -> setOf("zlib", "musl")
        "gzip", "gunzip" -> setOf("gzstream", "musl")
        "json" -> setOf("sqlite", "gzstream", "musl")
        else -> throw IOException("未识别的随包程序")
    }

    class Install(val loader: File, val dependencies: List<String>)

    fun inspect(directory: File, app: LinuxApp): Install = try {
        inspectInstall(directory, app)
    } catch (_: SecurityException) {
        throw IOException("系统拒绝读取应用依赖")
    }

    private fun inspectInstall(directory: File, app: LinuxApp): Install {
        if (!directory.isAbsolute || !directory.isDirectory || directory.canWrite() ||
            Files.isSymbolicLink(directory.toPath())) throw IOException("安装目录不可用或可写")
        val done = linkedSetOf<String>()
        val pending = mutableSetOf<String>()
        fun visit(id: String) {
            if (id in done) return
            if (!pending.add(id)) throw IOException("$id 存在循环依赖")
            val file = File(directory, "liborchestella_$id.so")
            if (!file.isFile) throw IOException("缺少 $id")
            if (Files.isSymbolicLink(file.toPath()) || file.canWrite() || !file.canRead() || !file.canExecute())
                throw IOException("$id 文件权限或链接异常")
            val needed = try {
                RandomAccessFile(file, "r").use {
                    dependencies(it, if (id == "musl") "libc.so" else file.name, id == app.command || id == "musl")
                }
            } catch (_: IOException) {
                throw IOException("$id 无法读取")
            } catch (_: IllegalArgumentException) {
                throw IOException("$id 的 ARM64 ELF、入口或依赖不受支持")
            }
            if (needed.toSet() != expected(id)) throw IOException("$id 的依赖与随包清单不符")
            needed.forEach { visit(it) }
            pending.remove(id)
            done.add(id)
        }
        visit(app.command)
        return Install(File(directory, "liborchestella_musl.so"), done.filter { it != app.command })
    }

    private class Segment(val offset: Long, val address: Long, val size: Long, val flags: Int) {
        fun contains(start: Long, count: Long) = start >= address && start - address <= size - count
    }

    private fun dependencies(file: RandomAccessFile, soname: String, executable: Boolean): List<String> {
        fun block(offset: Long, size: Int): ByteBuffer {
            require(offset >= 0 && offset <= file.length() - size)
            file.seek(offset)
            return ByteBuffer.wrap(ByteArray(size).also(file::readFully)).order(ByteOrder.LITTLE_ENDIAN)
        }
        val header = block(0, 64)
        require(header.getInt(0) == 0x464c457f && header.getInt(4) and 0xffffff == 0x010102)
        require(header.getShort(16).toInt() == 3 && header.getShort(18).toInt() == 183)
        val entry = header.getLong(24)
        val count = header.getShort(56).toInt()
        require(header.getShort(54).toInt() == 56 && count in 1..64)
        val table = block(header.getLong(32), count * 56)
        val loads = mutableListOf<Segment>()
        var dynamic: ByteBuffer? = null
        repeat(count) {
            val pos = it * 56
            val segment = Segment(table.getLong(pos + 8), table.getLong(pos + 16), table.getLong(pos + 32),
                table.getInt(pos + 4))
            when (table.getInt(pos)) {
                1 -> { // PT_LOAD
                    require(segment.address >= 0 && segment.size >= 0 && segment.offset >= 0)
                    require(segment.offset <= file.length() - segment.size && segment.flags and 3 != 3)
                    loads.add(segment)
                }
                2 -> { // PT_DYNAMIC
                    require(dynamic == null && segment.size in 16..4096L && segment.size % 16 == 0L)
                    dynamic = block(segment.offset, segment.size.toInt())
                }
                3 -> throw IllegalArgumentException() // no PT_INTERP
            }
        }
        require(if (executable) entry > 0 && loads.any { it.flags and 1 != 0 && it.contains(entry, 4) }
                else entry == 0L)
        val tags = requireNotNull(dynamic)
        var address = -1L
        var size = -1L
        var name = -1L
        val imports = mutableListOf<Long>()
        while (true) {
            require(tags.remaining() >= 16)
            val tag = tags.long
            val value = tags.long
            when (tag) {
                0L -> break
                1L -> imports.add(value)
                5L -> { require(address == -1L); address = value }
                10L -> { require(size == -1L); size = value }
                14L -> { require(name == -1L); name = value }
                15L, 22L, 29L -> throw IllegalArgumentException() // RPATH, TEXTREL, RUNPATH
            }
        }
        require(size in 1..65536L && imports.size <= libraries.size)
        val load = requireNotNull(loads.singleOrNull { it.contains(address, size) })
        val strings = block(load.offset + (address - load.address), size.toInt()).array()
        fun string(index: Long): String {
            require(index in 0 until size)
            val start = index.toInt()
            var end = start
            while (end < strings.size && strings[end] != 0.toByte()) end++
            require(end < strings.size && end - start in 1..64)
            return String(strings, start, end - start, Charsets.US_ASCII)
        }
        require(string(name) == soname)
        val ids = imports.map { requireNotNull(libraries[string(it)]) }
        require(ids.distinct().size == ids.size)
        require(if (soname == "libc.so") ids.isEmpty() else "musl" in ids)
        return ids
    }
}
