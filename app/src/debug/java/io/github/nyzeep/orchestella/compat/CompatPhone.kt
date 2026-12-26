// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.compat

import io.github.nyzeep.orchestella.PhoneDocuments
import io.github.nyzeep.orchestella.PhoneFolder
import io.github.nyzeep.orchestella.PhoneInput
import io.github.nyzeep.orchestella.ProjectProblem
import java.io.ByteArrayOutputStream
import java.io.IOException

/** Top-level console actions only. No SAF URI or phone path goes to the interpreter or loader. */
internal object CompatPhone {
    const val CONNECT = "请在 projects → 按需打开手机目录 → 在轻量终端按需读取 中开始只读共享。"
    const val STREAM = "phone --stream"
    private const val HELP = CONNECT + "\nphone ls [子目录] · phone cat 文件（文本预览最多 64 KiB）" +
        "\nphone --stream md2html < README.md > page.html" +
        "\nphone --stream minigzip < '资料/data 1.csv' > data.gz" +
        "\n从手机按需读取，工作区只新建结果，输入输出各限 4 MiB。" +
        "\n可先用 mkdir out 建目录，结果写到 out/page.html 后用 projects 另存到手机。"

    fun path(argument: String): String? {
        val name = UpstreamCliRequest.tokenize(argument)?.singleOrNull() ?: return null
        return try {
            name.takeIf { PhoneFolder.components(it).isNotEmpty() }
        } catch (_: IOException) { null }
    }

    fun problem(e: IOException, limit: String) = when (e) {
        is PhoneDocuments.TooLarge -> "手机输入超过 $limit，请选择更小的文件或目录。"
        is PhoneDocuments.AccessDenied -> CONNECT
        is ProjectProblem -> e.message.orEmpty()
        else -> "手机文件读取失败或内容不完整，请检查目录和授权后重试。"
    }

    fun preview(line: String, cwd: String, lease: PhoneInput.Lease?): CompatResult {
        val start = System.nanoTime()
        fun result(code: Int, text: String) = CompatResult(code, text, (System.nanoTime() - start) / 1000, cwd)
        if (line == "phone" || line == "phone --help") return result(0, HELP)
        val list = line == "phone ls" || line.startsWith("phone ls ")
        if (!list && !line.startsWith("phone cat ")) return result(2, HELP)
        val name = if (line == "phone ls") "" else path(line.substringAfter(if (list) "phone ls " else "phone cat "))
            ?: return result(2, "请使用所选目录中的非隐藏相对路径，带空格时请加引号。")
        if (lease == null) return result(1, CONNECT)
        val data = ByteArrayOutputStream()
        try {
            lease.read(list, name, CompatFiles.LIMIT) { bytes, count -> data.write(bytes, 0, count) }
        } catch (e: IOException) {
            return result(1, problem(e, "64 KiB"))
        }
        val bytes = data.toByteArray()
        val text = bytes.decodeToString()
        if (0.toByte() in bytes || !text.toByteArray().contentEquals(bytes)) return result(1, "仅可预览 UTF-8 文本。")
        if (!lease.valid()) return result(1, CONNECT)
        return result(0, text.removeSuffix("\n"))
    }
}
