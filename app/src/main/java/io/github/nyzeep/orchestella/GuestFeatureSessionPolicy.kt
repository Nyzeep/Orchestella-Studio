package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract
import io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig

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
    // Independent from packaging the UML full runtime. Keep off until the public workload passes.
    const val PUBLIC_UML_DOCKER_ENABLED = false
    private val UML_QA_UBUNTU_PROFILES = listOf("desktop-labwc")
    private val DESKTOP_READY_STATES = setOf("installed", "starting", "awaiting-frame", "ready")

    // The generic QA flag also covers builds without W04's verified service path.
    @JvmStatic
    fun privateServices(fullW04: Boolean, distro: String?, version: String?, kernel: String?) =
        fullW04 && distro == "debian" && version == "13" && kernel == "full-smp-arm64"

    fun editorAccount(user: String?) =
        InstanceUserConfig.isValidUsername(user) && user != "root" && user != "nobody"

    /**
     * Returns the ordered list of guest feature profile IDs permitted on [GuestFeaturesActivity]
     * for the given instance [strategy], [distroId], [kernelProfile], and build flag.
     *
     * A bundled full runtime does not by itself authorize managed Docker or the desktop.
     */
    @JvmStatic
    @JvmOverloads
    fun supportedProfilesFor(
        strategy: FullLinuxContract.ExecutionStrategy?,
        distroId: String?,
        kernelProfile: String?,
        isolatedQaFullProfileEnabled: Boolean,
        publicFullProfileEnabled: Boolean = false,
    ): List<String> {
        val normalizedDistro = distroId?.trim()?.lowercase().orEmpty()
        if (strategy == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL) {
            val normalizedKernel = kernelProfile?.trim()?.lowercase().orEmpty()
            if (normalizedKernel != "full-smp-arm64") {
                return emptyList()
            }
            if (isolatedQaFullProfileEnabled) {
                return when (normalizedDistro) {
                    "debian" -> UML_QA_DEBIAN_PROFILES
                    "ubuntu" -> UML_QA_UBUNTU_PROFILES
                    else -> emptyList()
                }
            }
            if (publicFullProfileEnabled && PUBLIC_UML_DOCKER_ENABLED && normalizedDistro == "debian") {
                return listOf("docker-engine")
            }
            return emptyList()
        }
        return when (normalizedDistro) {
            "debian" -> DEBIAN_QEMU_PROFILES
            "ubuntu" -> UBUNTU_QEMU_PROFILES
            else -> emptyList()
        }
    }

    // Saved selections are not authority: the live strategy and build must still admit the profile.
    @JvmStatic
    fun automaticProfile(strategy: FullLinuxContract.ExecutionStrategy?, isolatedQaBuild: Boolean, profile: String) =
        allowsAutomaticOptionalFeatures(strategy, isolatedQaBuild) &&
            (strategy != FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL || profile != "code-server")

    @JvmStatic
    fun allowsAutomaticOptionalFeatures(
        strategy: FullLinuxContract.ExecutionStrategy?,
        isolatedQaBuild: Boolean,
    ): Boolean = strategy != null &&
        (strategy != FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL || isolatedQaBuild)

    /** Returns true when guest desktop feature state allows host RFB display attachment. */
    @JvmStatic
    fun isDesktopFeatureReadyState(state: String?): Boolean = state in DESKTOP_READY_STATES

    /** Formats a guest control-bridge rejection with actionable host-network context. */
    @JvmStatic
    fun formatBridgeRejection(responseKind: String?, hostOffline: Boolean): String {
        return when (responseKind) {
            "unsupported-command" ->
                "控制拒绝（unsupported-command）：guest-agent 版本不支持或尚未升级"
            // The agent also emits this for a slow helper, a nonzero exit or
            // malformed output. It does not establish a missing tool or user.
            "features-unavailable" ->
                "请求结果未确认（features-unavailable），请先刷新状态。若持续出现，请检查访客增强工具和普通用户配置。"
            else -> {
                val suffix = if (hostOffline) "（当前宿主网络离线，仅可查询或启停本地已安装服务）" else ""
                "请求未受理：${responseKind ?: "unknown"}$suffix"
            }
        }
    }
}
