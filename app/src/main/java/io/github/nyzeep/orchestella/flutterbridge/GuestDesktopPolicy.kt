package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.GuestFeatureSessionPolicy
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.runtime.instance.features.GuestFeatureStatus
import java.util.UUID

/** Fixed operations on the selected guest. Desktop opt-in and launch stay on the host. */
internal object GuestDesktopPolicy {
    const val DESKTOP = "desktop-labwc"
    private val profiles = setOf(DESKTOP, "podman", "code-server", "docker-cli")
    private val fields = setOf("instanceId", "profile", "sessionGeneration")

    enum class Action { STATUS, INSTALL, START, STOP, CANCEL, OPEN, ENABLE_OPEN, DRAFT }

    data class Request(val id: String, val profile: String, val action: Action, val generation: String?) {
        val opening get() = action == Action.OPEN || action == Action.ENABLE_OPEN

        fun matches(boot: String): Boolean =
            boot.isNotBlank() && (generation == boot || (generation == null && action == Action.STATUS))
    }

    fun decode(method: String, args: Any?): Request? {
        val map = args as? Map<*, *> ?: return null
        if (map.keys.any { it !in fields }) return null
        val id = map["instanceId"] as? String ?: return null
        if (id.length != 36 || runCatching { UUID.fromString(id).toString() }.getOrNull() != id) return null
        if (method == "DRAFT") {
            return if (map.size == 1) Request(id, "dev-toolchain", Action.DRAFT, null) else null
        }
        val profile = map["profile"] as? String ?: return null
        if (profile !in profiles) return null
        val action = Action.entries.firstOrNull { it.name == method } ?: return null
        val boot = map["sessionGeneration"]
        if (boot != null && (boot !is String || boot.isBlank() || boot.length > 128)) return null
        if (action != Action.STATUS && boot == null) return null
        return Request(id, profile, action, boot).takeIf { !it.opening || profile == DESKTOP }
    }

    fun supported(strategy: ExecutionStrategy?, distro: String, version: String, kernel: String?, fullQa: Boolean): List<String> {
        if (strategy != ExecutionStrategy.USER_MODE_KERNEL && strategy != ExecutionStrategy.SOFTWARE_VIRTUALIZATION) {
            return emptyList()
        }
        if (!(distro == "debian" && version == "13" || distro == "ubuntu" && version == "24.04")) return emptyList()
        return GuestFeatureSessionPolicy.supportedProfilesFor(strategy, distro, kernel, fullQa)
            .filter { it in profiles }
    }

    fun verify(profile: String, payload: String): GuestFeatureStatus {
        val status = GuestFeatureStatus.parse(payload)
        require(profile in profiles && status.profile() == profile)
        if (status.state() == "installed") require(status.installed())
        if (status.state() == "awaiting-frame") {
            require(profile == DESKTOP && status.installed() && status.captureVerified())
        }
        return status
    }

    fun actions(status: GuestFeatureStatus, phase: String, canOpen: Boolean, canEnable: Boolean): List<Action> {
        val state = status.state()
        if (state == "cancelled" && phase == "cancelling") return emptyList()
        if (state == "installing" || state == "starting") {
            return if (phase == "stop" || phase == "cancelling") emptyList() else listOf(Action.CANCEL)
        }
        return buildList {
            if (state == "awaiting-frame" || status.ready()) {
                if (status.profile() == DESKTOP && status.captureVerified()) {
                    if (canOpen) add(Action.OPEN) else if (canEnable) add(Action.ENABLE_OPEN)
                }
                add(Action.STOP)
            } else {
                if (status.installed()) add(Action.START)
                if (!status.installed() || state == "failed" || phase == "recovery-required" ||
                    status.reason() in setOf("interrupted", "busy")
                ) add(Action.INSTALL)
                if (status.installed() && state in setOf("failed", "cancelled")) add(Action.STOP)
            }
        }
    }
}
