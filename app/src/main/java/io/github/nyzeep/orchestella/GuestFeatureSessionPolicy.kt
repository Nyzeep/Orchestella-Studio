package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract

/**
 * Single source of truth for optional feature profile admission and bridge rejection formatting
 * shared between [io.github.nyzeep.orchestella.ui.InstanceDetailViewModel] and [GuestFeaturesActivity]
 * (W02·04).
 */
object GuestFeatureSessionPolicy {

    private val DEBIAN_QEMU_PROFILES = listOf(
        "desktop-labwc",
        "podman",
        "code-server",
        "docker-cli",
        "docker-engine",
    )
    private val UBUNTU_QEMU_PROFILES = listOf("podman", "code-server")
    private val UML_QA_DEBIAN_PROFILES = listOf("desktop-labwc", "docker-engine")
    private val UML_QA_UBUNTU_PROFILES = listOf("desktop-labwc")
    private val DESKTOP_READY_STATES = setOf("installed", "starting", "awaiting-frame", "ready")

    /**
     * Returns the ordered list of guest feature profile IDs permitted on [GuestFeaturesActivity]
     * for the given instance [strategy], [distroId], [kernelProfile], and build flag.
     */
    @JvmStatic
    fun supportedProfilesFor(
        strategy: FullLinuxContract.ExecutionStrategy?,
        distroId: String?,
        kernelProfile: String?,
        isolatedQaFullProfileEnabled: Boolean,
    ): List<String> {
        val normalizedDistro = distroId?.trim()?.lowercase().orEmpty()
        if (strategy == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL) {
            val normalizedKernel = kernelProfile?.trim()?.lowercase().orEmpty()
            if (!isolatedQaFullProfileEnabled || normalizedKernel != "full-smp-arm64") {
                return emptyList()
            }
            return when (normalizedDistro) {
                "debian" -> UML_QA_DEBIAN_PROFILES
                "ubuntu" -> UML_QA_UBUNTU_PROFILES
                else -> emptyList()
            }
        }
        return when (normalizedDistro) {
            "debian" -> DEBIAN_QEMU_PROFILES
            "ubuntu" -> UBUNTU_QEMU_PROFILES
            else -> emptyList()
        }
    }

    /** Returns true when guest desktop feature state allows host RFB display attachment. */
    @JvmStatic
    fun isDesktopFeatureReadyState(state: String?): Boolean = state in DESKTOP_READY_STATES

    /** Formats a guest control-bridge rejection with actionable host-network context. */
    @JvmStatic
    fun formatBridgeRejection(responseKind: String?, hostOffline: Boolean): String {
        return when (responseKind) {
            "unsupported-command" ->
                "控制拒绝（unsupported-command）：guest-agent 版本不支持或尚未升级"
            "features-unavailable" ->
                "控制拒绝（features-unavailable）：guest 缺少 profilectl 或普通 Linux 用户身份"
            else -> {
                val suffix = if (hostOffline) "（当前宿主网络离线，仅可查询或启停本地已安装服务）" else ""
                "请求未受理：${responseKind ?: "unknown"}$suffix"
            }
        }
    }
}
