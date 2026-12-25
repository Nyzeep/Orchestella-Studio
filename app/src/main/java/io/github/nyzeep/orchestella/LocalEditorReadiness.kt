package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.runtime.instance.features.GuestFeatureStatus

/** Only a managed, authenticated generation may own the editor origin. */
internal object LocalEditorReadiness {
    fun parse(payload: String?): GuestFeatureStatus? = try {
        GuestFeatureStatus.parse(payload).takeIf { it.profile() == "code-server" }
    } catch (_: IllegalArgumentException) {
        null
    }

    fun ready(status: GuestFeatureStatus?, generation: String? = null): Boolean =
        status != null && status.ready() && status.authenticationConfigured() &&
            (generation == null || status.generation() == generation && status.exposed())

    fun guidance(status: GuestFeatureStatus?, supported: Boolean): String {
        val summary = when (status?.state()) {
            "planned" -> "尚未安装受管的 code-server。"
            "installed" -> "code-server 已安装，尚未启动。"
            "installing" -> "正在安装 code-server，请等待安装结束。"
            "starting" -> "正在启动 code-server，请等待认证检查完成。"
            "failed" -> if (status.reason() == "auth-unverified")
                "code-server 认证配置未通过检查，请恢复密码认证。" else "code-server 检查失败，请查看服务状态。"
            "cancelled" -> "上一次 code-server 操作已取消。"
            "ready" -> "实例内的 code-server 已通过认证检查。"
            else -> "尚未取得有效的 code-server 认证回执。"
        }
        if (!supported) return summary + "\n\n当前运行环境不支持原生编辑器转发。可打开本实例的终端，用 nano 或 Vim 编辑文件。"
        return summary + when (status?.state()) {
            "planned" -> "请先在「功能」核对支持范围，或在实例终端按需安装并配置密码认证后再重新检查。当前功能页暂未提供一键安装 code-server 按钮。"
            "installed" -> "请先在实例终端启动 code-server 并确认密码认证，再返回这里重新检查。当前功能页暂未提供一键启停按钮。"
            "installing", "starting" -> "完成后请重新检查。"
            else -> "请在「功能」核对服务和认证状态，或在实例终端检查日志后重试。"
        }
    }
}
