// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.compat

import java.nio.ByteBuffer

internal enum class LinuxAppKind(val wireName: String) {
    LIBRARY("library"),
    FRAMED_V1("framed-v1"),
    ELF_CLI_V1("elf-cli-v1"),
    WAYLAND_CLIENT_V1("wl-client-v1"),
}

internal data class CompatManifestEntry(
    val id: String,
    val command: String?,
    val kind: LinuxAppKind,
    val version: String,
    val soname: String,
    val file: String,
    val executable: Boolean,
    val ptInterp: String?,
    val rpathPolicy: String,
    val dtNeeded: List<String>,
    val sandboxProfile: String,
    val entrySource: String,
    val license: String,
)

/** Mirrors app/src/debug/cpp/compat_manifest_v1.json (verified by test_compat_native.py). */
internal object CompatAppManifest {
    const val SCHEMA = "orchestella.compat.manifest/v1"
    const val ABI = "arm64-v8a"
    const val MIN_PAGE_ALIGN = 16384L
    const val MUSL_INTERP = "/lib/ld-musl-aarch64.so.1"
    const val LIFECYCLE = "bundled-immutable"

    val entries: List<CompatManifestEntry> = listOf(
        CompatManifestEntry("musl", null, LinuxAppKind.LIBRARY, "1.2.6", "libc.so", "liborchestella_musl.so", true, null, "none", emptyList(), "loader", "interposed-upstream", "MIT"),
        CompatManifestEntry("sqlite", null, LinuxAppKind.LIBRARY, "3.55.0", "liborchestella_sqlite.so", "liborchestella_sqlite.so", false, null, "none", listOf("musl"), "library", "unmodified-upstream", "Public-Domain"),
        CompatManifestEntry("sqlfuncs", null, LinuxAppKind.LIBRARY, "3.55.0", "liborchestella_sqlfuncs.so", "liborchestella_sqlfuncs.so", false, null, "none", listOf("sqlite", "musl"), "library", "wrapper", "GPL-3.0-or-later AND Public-Domain"),
        CompatManifestEntry("zlib", null, LinuxAppKind.LIBRARY, "1.3.1", "liborchestella_zlib.so", "liborchestella_zlib.so", false, null, "none", listOf("musl"), "library", "unmodified-upstream", "Zlib"),
        CompatManifestEntry("zlibio", null, LinuxAppKind.LIBRARY, "1.3.1", "liborchestella_zlibio.so", "liborchestella_zlibio.so", false, null, "none", listOf("zlib", "musl"), "library", "unmodified-upstream", "Zlib"),
        CompatManifestEntry("gzstream", null, LinuxAppKind.LIBRARY, "1.0.0", "liborchestella_gzstream.so", "liborchestella_gzstream.so", false, null, "none", listOf("zlib", "musl"), "library", "wrapper", "GPL-3.0-or-later"),
        CompatManifestEntry("lua54", null, LinuxAppKind.LIBRARY, "5.4.9", "liborchestella_lua54.so", "liborchestella_lua54.so", false, null, "none", listOf("musl"), "library", "unmodified-upstream", "MIT"),
        CompatManifestEntry("md4c", null, LinuxAppKind.LIBRARY, "0.5.2", "liborchestella_md4c.so", "liborchestella_md4c.so", false, null, "none", listOf("musl"), "library", "unmodified-upstream", "MIT"),
        CompatManifestEntry("sql", "sql", LinuxAppKind.FRAMED_V1, "3.55.0", "liborchestella_sql.so", "liborchestella_sql.so", true, null, "none", listOf("sqlfuncs", "sqlite", "musl"), "framed-v1", "wrapper", "GPL-3.0-or-later"),
        CompatManifestEntry("query", "query", LinuxAppKind.FRAMED_V1, "3.55.0", "liborchestella_query.so", "liborchestella_query.so", true, null, "none", listOf("sqlfuncs", "sqlite", "musl"), "framed-v1", "wrapper", "GPL-3.0-or-later"),
        CompatManifestEntry("csvsql", "csvsql", LinuxAppKind.FRAMED_V1, "3.55.0", "liborchestella_csvsql.so", "liborchestella_csvsql.so", true, null, "none", listOf("sqlfuncs", "sqlite", "musl"), "framed-v1", "wrapper", "GPL-3.0-or-later"),
        CompatManifestEntry("sha3sum", "sha3sum", LinuxAppKind.FRAMED_V1, "3.55.0", "liborchestella_sha3sum.so", "liborchestella_sha3sum.so", true, null, "none", listOf("sqlfuncs", "musl"), "framed-v1", "wrapper", "GPL-3.0-or-later"),
        CompatManifestEntry("base64", "base64", LinuxAppKind.FRAMED_V1, "3.55.0", "liborchestella_base64.so", "liborchestella_base64.so", true, null, "none", listOf("sqlfuncs", "musl"), "framed-v1", "wrapper", "GPL-3.0-or-later"),
        CompatManifestEntry("unbase64", "unbase64", LinuxAppKind.FRAMED_V1, "3.55.0", "liborchestella_unbase64.so", "liborchestella_unbase64.so", true, null, "none", listOf("sqlfuncs", "musl"), "framed-v1", "wrapper", "GPL-3.0-or-later"),
        CompatManifestEntry("crc32", "crc32", LinuxAppKind.FRAMED_V1, "1.3.1", "liborchestella_crc32.so", "liborchestella_crc32.so", true, null, "none", listOf("zlib", "musl"), "framed-v1", "wrapper", "GPL-3.0-or-later"),
        CompatManifestEntry("gzip", "gzip", LinuxAppKind.FRAMED_V1, "1.3.1", "liborchestella_gzip.so", "liborchestella_gzip.so", true, null, "none", listOf("gzstream", "musl"), "framed-v1", "wrapper", "GPL-3.0-or-later"),
        CompatManifestEntry("gunzip", "gunzip", LinuxAppKind.FRAMED_V1, "1.3.1", "liborchestella_gunzip.so", "liborchestella_gunzip.so", true, null, "none", listOf("gzstream", "musl"), "framed-v1", "wrapper", "GPL-3.0-or-later"),
        CompatManifestEntry("json", "json", LinuxAppKind.FRAMED_V1, "3.55.0", "liborchestella_json.so", "liborchestella_json.so", true, null, "none", listOf("sqlite", "gzstream", "musl"), "framed-v1", "wrapper", "GPL-3.0-or-later"),
        CompatManifestEntry("lua54cli", "lua54", LinuxAppKind.ELF_CLI_V1, "5.4.9", "liborchestella_lua54cli.so", "liborchestella_lua54cli.so", true, MUSL_INTERP, "origin-only", listOf("lua54", "musl"), "elf-cli-v1", "unmodified-upstream", "MIT"),
        CompatManifestEntry("minigzip", "minigzip", LinuxAppKind.ELF_CLI_V1, "1.3.1", "liborchestella_minigzip.so", "liborchestella_minigzip.so", true, MUSL_INTERP, "origin-only", listOf("zlibio", "musl"), "elf-cli-v1", "unmodified-upstream", "Zlib"),
        CompatManifestEntry("md2html", "md2html", LinuxAppKind.ELF_CLI_V1, "0.5.2", "liborchestella_md2html.so", "liborchestella_md2html.so", true, MUSL_INTERP, "origin-only", listOf("md4c", "musl"), "elf-cli-v1", "unmodified-upstream", "MIT"),
        CompatManifestEntry("wlclient", "wlclient", LinuxAppKind.WAYLAND_CLIENT_V1, "1.0.0", "liborchestella_wlclient.so", "liborchestella_wlclient.so", true, MUSL_INTERP, "origin-only", listOf("musl"), "wl-client-v1", "project-native", "GPL-3.0-or-later"),
    )

    private val byId = entries.associateBy { it.id }
    private val byCmd = entries.filter { it.command != null }.associateBy { it.command!! }

    fun entry(id: String): CompatManifestEntry? = byId[id]
    fun byCommand(cmd: String): CompatManifestEntry? = byCmd[cmd]
    val cliEntries: List<CompatManifestEntry> get() = entries.filter { it.kind == LinuxAppKind.ELF_CLI_V1 }
    val wlEntries: List<CompatManifestEntry> get() = entries.filter { it.kind == LinuxAppKind.WAYLAND_CLIENT_V1 }

    fun formatManifest(): String = buildString {
        appendLine("schema=$SCHEMA abi=$ABI page_align=$MIN_PAGE_ALIGN lifecycle=$LIFECYCLE")
        appendLine("动态下载执行: 已禁用（仅随签名安装包原子更新）")
        for (item in entries) {
            val label = item.command ?: item.id
            val deps = if (item.dtNeeded.isEmpty()) "-" else item.dtNeeded.joinToString(",")
            appendLine("$label  kind=${item.kind.wireName}  ver=${item.version}  src=${item.entrySource}  deps=[$deps]  interp=${item.ptInterp ?: "none"}")
        }
    }.trimEnd()

    fun formatInfo(name: String): String {
        val item = byCmd[name] ?: byId[name] ?: return "未找到随包条目: $name。输入 apps --manifest 查看全部。"
        return buildString {
            appendLine("id: ${item.id}" + (item.command?.let { " (命令: $it)" } ?: ""))
            appendLine("类型: ${item.kind.wireName} · 来源: ${item.entrySource}")
            appendLine("版本: ${item.version} · 许可: ${item.license}")
            appendLine("ABI: $ABI · 文件: ${item.file} · SONAME: ${item.soname}")
            appendLine("PT_INTERP: ${item.ptInterp ?: "none"} · RPATH 策略: ${item.rpathPolicy} · 页对齐 >= $MIN_PAGE_ALIGN")
            appendLine("直接依赖 DT_NEEDED: ${if (item.dtNeeded.isEmpty()) "无" else item.dtNeeded.joinToString(", ")}")
            appendLine("沙盒策略: ${item.sandboxProfile} · 生命周期: $LIFECYCLE")
        }.trimEnd()
    }

    fun sampleProjectGuide(): String = """
示例 Markdown 与可信工具链流程（不会自动写入文件，可逐行复制执行）：
1. 新建专用目录。若目录已存在或任一步报错，请停止并重新输入 apps --sample 获取新目录名。
   mkdir mdproj
内建 printf 直接使用 > 会替换原文件。这里经随包工具编码再解码，内容不变，管道的 > 只新建文件。
   printf '# Release Notes\n\n- [x] md4c 0.5.2 ready\n- [x] seccomp active\n' | base64 | unbase64 > mdproj/notes.md
   printf 'item,qty\n"tea,hot",14\n"tea,hot",28\n' | base64 | unbase64 > mdproj/sales.csv
2. 内建文本输出直接管道接可信外部工具（无需临时文件）：
   echo '# Quick Preview' | md2html --github
   echo hello | minigzip | minigzip -d
3. 文件重定向渲染 HTML、校验摘要与压缩归档（> 仅新建，拒绝覆盖已有文件）：
   md2html --github < mdproj/notes.md > mdproj/notes.html
   md2html --github < mdproj/notes.md | sha3sum
   minigzip < mdproj/notes.html > mdproj/notes.html.gz
   minigzip -d < mdproj/notes.html.gz | wc -c
4. 使用 framed-v1 查询 CSV 与未修改上游 Lua 5.4.9：
   csvsql 'select item, sum(qty) from data group by item' < mdproj/sales.csv
   lua54 -e 'print("sum=" .. (14+28))'
5. 查看越界读取的拒绝结果。需要编辑时可用 edit mdproj/notes.md 打开本次新建的笔记。
   lua54 -e 'local f,e=io.open("/etc/passwd"); print(f,e)'
保留需要的文件。清理时先用 ls mdproj 核对，只用 rm 删除本次新建且不再需要的文件，再用 rmdir 删除空目录。
6. 打开独立 Linux 进程 Wayland 窗口（CPU wl_shm，区别于宿主示例 wlview 与 vkview）：
   wlclient
安全边界为共享应用 UID，工具受 seccomp 和 no_new_privs 限制，仅可运行随包的可信程序。
""".trim().replace("mdproj", "mdproj-" + java.util.UUID.randomUUID().toString().take(8))
}

/** Unmodified upstream ARM64 ELFs loaded via the shared musl ld.so (--elf-run). */
internal enum class UpstreamCliApp(
    val command: String,
    val manifestId: String,
    val usage: String,
) {
    LUA54("lua54", "lua54cli", "lua54 -e 'print(6*7)' 或 lua54 - < script.lua · 未修改上游 Lua 5.4.9 CLI"),
    MINIGZIP("minigzip", "minigzip", "minigzip < in > out.gz / minigzip -d < in.gz · 未修改上游 zlib minigzip"),
    MD2HTML("md2html", "md2html", "md2html [--github] < note.md > note.html · 未修改上游 md4c 0.5.2 CommonMark CLI");

    fun probe(): Triple<List<String>, ByteArray, ByteArray> {
        val json = """{"x":1}""".toByteArray()
        val compressed = byteArrayOf(
            31, -117, 8, 0, 0, 0, 0, 0, 0, 3, -85, 86, -86, 80, -78, 50, -84, 5, 0, 92, 89, -21, 59, 7, 0, 0, 0,
        )
        return when (this) {
            LUA54 -> Triple(listOf("-e", "print(6*7)"), ByteArray(0), "42\n".toByteArray())
            MINIGZIP -> Triple(listOf("-d"), compressed, json)
            MD2HTML -> Triple(emptyList(), "# Hi\n".toByteArray(), "<h1>Hi</h1>\n".toByteArray())
        }
    }

    fun securityDenialProbe(): List<String> = when (this) {
        LUA54 -> listOf("-e", "local f,e,n=io.open('/etc/passwd'); if f or n~=1 then os.exit(9) end; print('DENIED')")
        MINIGZIP, MD2HTML -> listOf("/etc/passwd")
    }

    fun matchesDenial(code: Int, data: ByteArray): Boolean = when (this) {
        LUA54 -> code == 0 && data.contentEquals("DENIED\n".toByteArray())
        MINIGZIP -> code == 1 && data.contentEquals("/etc/passwd: Operation not permitted\n".toByteArray())
        MD2HTML -> code == 1 && data.contentEquals("Cannot open /etc/passwd.\n".toByteArray())
    }

    companion object {
        fun named(name: String) = entries.firstOrNull { it.command == name }
    }
}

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

        val help: String get() =
            "【随包动态工具 · framed-v1】\n" +
            entries.joinToString("\n") { it.usage } +
            "\n\n【原生上游 ARM64 ELF · elf-cli-v1（共用 musl 加载器 + seccomp）】\n" +
            UpstreamCliApp.entries.joinToString("\n") { it.usage } +
            "\n\n【Wayland 客户端与绘图路径（严格区分）】\n" +
            "wlclient 独立 Linux 进程 CPU wl_shm 窗口 · wlview 宿主内私有示例 · vkview 独立 Vulkan 绘图" +
            "\n\n支持 echo/printf/cat 与文本筛选安全管道接 md2html/minigzip/lua54 及 framed-v1 工具，也可写进可信 .sh 脚本。" +
            "\n文件限 /home、/tmp，单次帧每步输入和输出各 64 KiB。含随包工具的管道用 > 只新建文件，纯内建 echo 或 printf 用 > 会替换文件。共享应用 UID。" +
            "\n" + CompatStreamRequest.formatCapabilities() +
            "\napps --sessions 查询当前独立 Wayland 客户端会话数和代际" +
            "\napps --check [--json] [> 新文件] 分列检查依赖、执行、输出、交互与回收 · apps --manifest 清单 · apps --info <名> · apps --sample 示例 · apps --license 许可"
    }
}

internal sealed class RequestStage {
    data class Framed(val app: LinuxApp) : RequestStage()
    data class Cli(val app: UpstreamCliApp, val args: List<String>) : RequestStage()
}

internal class UpstreamCliRequest(
    val stages: List<RequestStage>,
    val input: String? = null,
    val output: String? = null,
) {
    companion object {
        private const val MAX_ARGS = 16
        private const val MAX_ARG_LEN = 512

        fun tokenize(raw: String): List<String>? {
            val out = mutableListOf<String>()
            val buf = StringBuilder()
            var quote = '\u0000'
            var inToken = false
            for (c in raw) {
                if (c < ' ' && c != '\t') return null
                when {
                    quote != '\u0000' -> if (c == quote) quote = '\u0000' else buf.append(c)
                    c == '\'' || c == '"' -> { quote = c; inToken = true }
                    c == ' ' || c == '\t' -> if (inToken) {
                        out.add(buf.toString())
                        buf.clear()
                        inToken = false
                    }
                    c == ';' || c == '&' || c == '`' -> return null
                    else -> { buf.append(c); inToken = true }
                }
            }
            if (quote != '\u0000') return null
            if (inToken) out.add(buf.toString())
            return out
        }

        fun parse(line: String, cwd: String): UpstreamCliRequest? {
            val cmd = LinuxRequest.command(line)
            if (UpstreamCliApp.named(cmd) == null) return null
            if (">>" in line) return null
            // Split top-level '>' and '|' outside quotes.
            val redirectParts = splitUnquoted(line, '>') ?: return null
            if (redirectParts.size > 2) return null
            val output = if (redirectParts.size == 2) {
                CompatScript.resolvePath(redirectParts[1], cwd) ?: return null
            } else null
            val pipeParts = splitUnquoted(redirectParts[0], '|') ?: return null
            if (pipeParts.size > 5) return null
            var input: String? = null
            val stages = mutableListOf<RequestStage>()
            for ((index, rawStage) in pipeParts.withIndex()) {
                val inputParts = splitUnquoted(rawStage, '<') ?: return null
                if (inputParts.size > 2 || (index > 0 && inputParts.size == 2)) return null
                if (inputParts.size == 2) {
                    input = CompatScript.resolvePath(inputParts[1], cwd) ?: return null
                }
                val tokens = tokenize(inputParts[0].trim()) ?: return null
                if (tokens.isEmpty() || tokens.size - 1 > MAX_ARGS) return null
                val name = tokens.first()
                val args = tokens.drop(1)
                if (args.any { it.toByteArray().size > MAX_ARG_LEN }) return null
                val cli = UpstreamCliApp.named(name)
                if (cli != null) {
                    stages.add(RequestStage.Cli(cli, args))
                } else {
                    val framed = LinuxApp.named(name) ?: return null
                    if (index == 0 || framed.needsQuery || args.isNotEmpty()) return null
                    stages.add(RequestStage.Framed(framed))
                }
            }
            if (input != null && input == output) return null
            val last = stages.lastOrNull() ?: return null
            if (output == null && last is RequestStage.Framed && last.app == LinuxApp.GZIP) return null
            if (output == null && last is RequestStage.Cli && last.app == UpstreamCliApp.MINIGZIP &&
                "-d" !in last.args && "-h" !in last.args && "-V" !in last.args) return null
            return UpstreamCliRequest(stages, input = input, output = output)
        }

        private fun splitUnquoted(text: String, sep: Char): List<String>? {
            val parts = mutableListOf<String>()
            val cur = StringBuilder()
            var quote = '\u0000'
            for (c in text) {
                when {
                    quote != '\u0000' -> {
                        if (c == quote) quote = '\u0000'
                        cur.append(c)
                    }
                    c == '\'' || c == '"' -> {
                        quote = c
                        cur.append(c)
                    }
                    c == sep -> {
                        parts.add(cur.toString())
                        cur.clear()
                    }
                    else -> cur.append(c)
                }
            }
            if (quote != '\u0000') return null
            parts.add(cur.toString())
            return parts
        }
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
