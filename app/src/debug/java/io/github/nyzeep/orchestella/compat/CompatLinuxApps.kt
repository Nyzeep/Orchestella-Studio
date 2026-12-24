// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.compat

import java.nio.ByteBuffer

/** Only these fixed IDs can cross the exec boundary. File and inline input go over stdin. */
internal enum class LinuxApp(val command: String, val usage: String) {
    SQL("sql", "sql select 6*7 或 sql < demo.sql · 独立内存库"),
    JSON("json", "json < data.json · 校验并排版，也可读 .gz"),
    CRC32("crc32", "crc32 < data.json · 计算文件校验值"),
    GZIP("gzip", "gzip < data.json > data.gz · 压缩"),
    GUNZIP("gunzip", "gunzip < data.gz > copy.json · 解压"),
    BASE64("base64", "base64 < data.gz > data.b64 · 编码"),
    UNBASE64("unbase64", "base64 -d < data.b64 | gunzip · 解码，也可用 unbase64"),
    SHA3SUM("sha3sum", "sha3sum data.gz · 计算 SHA3-256"),
    QUERY("query", "query 'select sum(value) from json_each(?1)' < numbers.json · ?1 是输入文本"),
    CSVSQL("csvsql", "csvsql 'select item, sum(qty) from data group by item' < sales.csv\n" +
        "UTF-8 表头最多 128 列，列名不可重复，每个 1–128 字节。data 表各列按文本读取，仅支持单条无参数只读查询。");

    val needsQuery: Boolean get() = this == QUERY || this == CSVSQL

    /** Known inputs and exact outputs. No user data or workspace writes during diagnosis. */
    fun probe(): Pair<ByteArray, ByteArray> {
        val json = """{"x":1}""".toByteArray()
        // gzip level 6, no timestamp, Unix OS byte. Includes the CRC and size trailer.
        val compressed = byteArrayOf(
            31, -117, 8, 0, 0, 0, 0, 0, 0, 3, -85, 86, -86, 80, -78, 50, -84, 5, 0, 92, 89, -21, 59, 7, 0, 0, 0,
        )
        return when (this) {
            SQL -> "select 6*7".toByteArray() to "42\n".toByteArray()
            JSON -> compressed to "{\n  \"x\": 1\n}\n".toByteArray()
            CRC32 -> "123456789".toByteArray() to "cbf43926\n".toByteArray()
            GZIP -> json to compressed
            GUNZIP -> compressed to json
            BASE64 -> "abc".toByteArray() to "YWJj\n".toByteArray()
            UNBASE64 -> "YQ==\n".toByteArray() to "a".toByteArray()
            SHA3SUM -> "abc".toByteArray() to
                "3a985da74fe225b2045c172d6bd390bd855f086e3e9d525b46bfe24511431532\n".toByteArray()
            QUERY -> "select sum(value) from json_each(?1)\u0000[14,28]".toByteArray() to "42\n".toByteArray()
            CSVSQL -> ("select item, sum(qty) from data group by item\u0000" +
                "item,qty\n\"tea,hot\",14\n\"tea,hot\",28\n").toByteArray() to "tea,hot|42\n".toByteArray()
        }
    }

    companion object {
        fun named(name: String) = entries.firstOrNull { it.command == name }

        val help: String get() = entries.joinToString("\n") { it.usage } +
            "\n可与 Lua、文本筛选和 wc 串联，也可写进可信的 .sh 脚本。" +
            "\n试试 printf abc | base64 | unbase64 | wc -c" +
            "\nSQL 支持 regexp、decimal_sum、generate_series、base64 和 sha3。" +
            "\n文件限 /home、/tmp，每步输入和输出各 64 KiB，只能新建文件。" +
            "\napps --check 试运行并检查依赖 · apps --license 查看许可"
    }
}

internal class LinuxRequest private constructor(
    val stages: List<LinuxApp>,
    val text: String? = null,
    val input: String? = null,
    val output: String? = null,
) {
    companion object {
        fun command(line: String) = line.takeWhile { it != ' ' && it != '\t' && it != '<' }

        fun parse(line: String, cwd: String): LinuxRequest? {
            val first = LinuxApp.named(command(line)) ?: return null
            if (first.needsQuery) return null // Needs the shell's quoted argument.
            val args = line.drop(first.command.length).trimStart()
            // Inline SQL and JSON can contain comparisons, pipes and quotes.
            // Only an explicit leading '<' starts the file/pipeline grammar.
            if (!args.startsWith('<')) {
                if (first != LinuxApp.SQL && first != LinuxApp.JSON && first != LinuxApp.CRC32) return null
                val text = when {
                    args.isNotEmpty() -> args
                    first == LinuxApp.SQL -> "select 'SQLite ' || sqlite_version(), 6*7"
                    else -> return null
                }
                return LinuxRequest(listOf(first), text = text)
            }
            val parts = args.drop(1).split('>', limit = 3)
            if (parts.size > 2) return null
            val stages = parts.first().split('|', limit = 6)
            if (stages.size > 5) return null
            val input = CompatScript.resolvePath(stages.first(), cwd) ?: return null
            val output = if (parts.size == 2) CompatScript.resolvePath(parts.last(), cwd) ?: return null else null
            val tools = listOf(first) + stages.drop(1).map { LinuxApp.named(it.trim()) ?: return null }
            if (tools.any { it.needsQuery }) return null
            if (input == output || (tools.last() == LinuxApp.GZIP && output == null)) return null
            return LinuxRequest(tools, input = input, output = output)
        }

        /** OCB1 reads a regular file or atomically creates a new file, including zero bytes. */
        fun frame(path: String, data: ByteArray?): ByteArray? {
            if (CompatScript.resolvePath(path, "/") != path || (data?.size ?: 0) > CompatFiles.LIMIT) return null
            val bytes = path.toByteArray()
            return ByteBuffer.allocate(12 + bytes.size + (data?.size ?: 0)).apply {
                putInt(0x4f434231)
                putInt(bytes.size)
                putInt(data?.size ?: -1)
                put(bytes)
                if (data != null) put(data)
            }.array()
        }
    }
}
