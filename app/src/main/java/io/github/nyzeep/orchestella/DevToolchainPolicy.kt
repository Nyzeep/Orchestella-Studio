package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog

/** A catalog entry suggests names to look up. Only the chosen shell knows its UID and PATH. */
internal object DevToolchainPolicy {
    data class Guide(val command: String, val description: String)

    fun guide(distro: String?, version: String? = null): Guide {
        val id = distro?.trim()?.lowercase().orEmpty()
        val manager = when (id) {
            "arch", "archlinux" -> "pacman"
            "void" -> "xbps-query"
            else -> UmlDistroCapabilityCatalog.packageManagerSpecFor(id, version)?.commandName().orEmpty()
        }
        // Never interpolate a user, distribution, version or an arbitrary executable from metadata.
        val candidates = when (manager) {
            "apt-get", "apk", "pacman", "zypper", "dnf", "xbps-query" -> manager
            "dnf5" -> "dnf5 dnf"
            else -> ""
        }
        val tools = "cc c++ make git curl python3 $candidates".trimEnd()
        val command = "sh -c 'id -u 2>/dev/null || echo unknown; for t in $tools; do " +
            "command -v \"\$t\" >/dev/null 2>&1 && echo \"+ \$t\" || echo \"? \$t\"; done'"
        val packages = when (candidates) {
            "" -> "包管理器未知，请核对发行版。"
            "xbps-query" -> "候选包管理器为 XBPS。"
            else -> "候选包管理器为 ${candidates.replace(" ", " / ")}。"
        }
        return Guide(command, "确认发送后只读检查当前终端，不安装软件。首行 UID 为 0 表示实例管理员，" +
            "其他数字为普通账号，unknown 表示权限未知。+ 表示找到命令，? 表示未找到。$packages" +
            "缺少工具时请由管理员核对后按需安装。")
    }
}
