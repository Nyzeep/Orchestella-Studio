package io.github.nyzeep.orchestella

/** Main-thread presentation only. Service health and login evidence are checked independently. */
internal enum class EditorWindowUi {
    SIGN_IN, WORKBENCH, SIGNING_OUT, SIGNED_OUT, RELEASING, CHECK_FAILED, RESULT;

    val canSignOut get() = this == WORKBENCH
    val canDisconnect get() = this != RELEASING && this != CHECK_FAILED && this != RESULT

    /** Only called for the selected window's allowed main frame. A redirect alone cannot confirm logout. */
    fun pageFinished(path: String?): EditorWindowUi = when {
        !canDisconnect || this == SIGNING_OUT -> this
        path == "/" -> WORKBENCH
        this == SIGNED_OUT -> this
        else -> SIGN_IN
    }

    fun status(projectName: String?) = when (this) {
        SIGNING_OUT -> "正在注销本窗…"
        SIGNED_OUT -> "本窗已注销 · 服务仍在运行"
        else -> "仅本机 · ${projectName ?: "空工作区"}"
    }

    val closeMessage get() = when (this) {
        SIGNING_OUT -> "本窗注销尚未确认。关闭窗口会收回手机上的临时入口，实例中的服务仍会运行。"
        SIGNED_OUT -> "关闭窗口会收回手机上的临时入口，实例中的服务仍会运行。"
        else -> "请先保存文件。关闭窗口会收回手机上的临时入口，不会注销登录。实例中的服务仍会运行。"
    }
}
