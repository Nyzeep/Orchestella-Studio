package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.flutterbridge.GuestDesktopPolicy
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.runtime.instance.features.GuestFeatureStatus

/** Only a managed, authenticated generation may own the editor origin. */
internal object LocalEditorReadiness {
    const val UNSUPPORTED = "当前运行环境不支持原生编辑器转发。可打开本实例的终端，用 nano 或 Vim 编辑文件。"

    fun supported(instance: InstanceLifecycle.Instance, session: ExecutionSession): Boolean {
        val declared = instance.executionIdentity().strategy()
        val expected = if (declared.isAbsent) ExecutionStrategy.SOFTWARE_VIRTUALIZATION else declared.strategy()
        if (expected == ExecutionStrategy.USER_MODE_KERNEL &&
            (session as? UmlInstanceLauncher.Session)?.editorService() == null) return false
        return supportsForwarding(expected, session.capabilityMatrix().executionStrategy(),
            instance.distro().id(), instance.distro().version(), instance.kernelProfile(),
            session.kernelProfile(), DesktopEntryPolicy.isolatedWaylandProfile, instance.defaultUser())
    }

    // Component admission alone does not provide the editor's private forwarding transport.
    fun supportsForwarding(
        expected: ExecutionStrategy?, live: ExecutionStrategy?, distro: String, version: String,
        storedKernel: String? = null, liveKernel: String? = null, fullW04: Boolean = false,
        user: String? = null,
    ) = live == expected && (expected != ExecutionStrategy.USER_MODE_KERNEL || storedKernel == liveKernel) &&
        "code-server" in GuestDesktopPolicy.supported(expected, distro, version, liveKernel, fullW04, user)

    fun parse(payload: String?): GuestFeatureStatus? = try {
        GuestFeatureStatus.parse(payload).takeIf { it.profile() == "code-server" }
    } catch (_: IllegalArgumentException) {
        null
    }

    fun ready(status: GuestFeatureStatus?, generation: String? = null): Boolean =
        status != null && status.ready() && status.authenticationConfigured() &&
            (generation == null || status.generation() == generation && status.exposed())

    fun guidance(status: GuestFeatureStatus?, supported: Boolean): String {
        if (!supported) return UNSUPPORTED
        val summary = when (status?.state()) {
            "planned" -> "尚未安装受管的 code-server。"
            "installed" -> if (status.reason() == "restart-required")
                "code-server 服务已变化，需要重新验证登录状态。" else "code-server 已安装，尚未启动。"
            "installing" -> "正在安装 code-server，请等待安装结束。"
            "starting" -> "正在启动 code-server，请等待认证检查完成。"
            "failed" -> when (status.reason()) {
                "editor-upgrade-required" -> "旧版服务还没有独立工作区。请在「功能」页确认修复 code-server，再启动服务。"
                "auth-unverified" -> "code-server 认证配置未通过检查，请恢复密码认证。"
                "port-conflict", "port-in-use" -> "code-server 监听端口已被占用，请先停止冲突进程后重试。"
                "service-not-active" -> "code-server 服务尚未运行，请在「功能」页组件卡片中重新启动。"
                "code-server-unhealthy" -> "实例内的 code-server 回环连接失败，请停止服务后重新启动。"
                else -> "code-server 检查失败，请查看服务状态。"
            }
            "cancelled" -> "上一次 code-server 操作已取消。"
            "ready" -> "实例内的 code-server 已通过认证检查。"
            else -> "尚未取得有效的 code-server 认证回执。"
        }
        return summary + when (status?.state()) {
            "planned" -> "请在「功能」页顶部组件卡片点击「切换组件 → code-server」，完成安装并启动服务，再返回这里重新检查。"
            "installed" -> "请在「功能」页顶部组件卡片点击「切换组件 → code-server」并启动服务，再返回这里重新检查。"
            "installing", "starting" -> "完成后请重新检查。"
            else -> "请在「功能」页顶部组件卡片核对「切换组件 → code-server」的服务与认证状态后重试。"
        }
    }
}
