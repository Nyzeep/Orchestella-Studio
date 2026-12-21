package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.GuestFeatureSessionPolicy
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.runtime.instance.features.GuestFeatureStatus
import java.util.UUID

/** Fixed operations on the selected guest. Desktop opt-in and launch stay on the host. */
internal object GuestDesktopPolicy {
    const val DESKTOP = "desktop-labwc"
    private val fields = setOf("instanceId", "profile", "sessionGeneration", "page")
    // Only package fields from the managed profiles may cross the Flutter boundary.
    private val packages = mapOf(
        DESKTOP to listOf(
            "dbus-user-session", "fonts-dejavu-core", "fonts-noto-core", "foot", "grim", "labwc",
            "pulseaudio", "pulseaudio-utils", "python3", "waybar", "wayland-utils", "wayvnc", "wl-clipboard", "wlr-randr",
        ),
        "podman" to listOf(
            "aardvark-dns", "dbus-user-session", "fuse-overlayfs", "libseccomp2", "netavark", "passt",
            "podman", "python3", "slirp4netns", "uidmap", "util-linux",
        ),
        "code-server" to listOf("ca-certificates", "code-server", "dbus-user-session", "libc6", "libstdc++6", "python3"),
        "docker-cli" to listOf("docker-cli", "python3"),
    )
    private val version = Regex("[a-zA-Z0-9.+:~-]{1,96}")
    private val profiles = packages.keys

    enum class Action { STATUS, INSTALL, START, STOP, CANCEL, OPEN, ENABLE_OPEN, DRAFT }

    data class Request(val id: String, val profile: String, val action: Action, val generation: String?, val page: Int) {
        val opening get() = action == Action.OPEN || action == Action.ENABLE_OPEN

        fun matches(boot: String): Boolean =
            boot.isNotBlank() && (generation == boot || (generation == null && action == Action.STATUS))
    }

    /** One owner per engine. Only STATUS may claim a new page. Flutter can dispose
     * the old card after mounting its replacement, even for the same instance. */
    class PageRequests {
        private var page = 0
        private var owner: String? = null
        @Volatile private var pending: Request? = null

        // All transitions run on the platform thread. The worker only reads current().
        fun begin(request: Request): Boolean {
            if (request.action == Action.STATUS && request.page > page) {
                page = request.page
                owner = request.id
                pending = null
            }
            if (owner != request.id || pending != null) return false
            if (request.action != Action.DRAFT && request.page != page) return false
            pending = request
            return true
        }

        fun current(request: Request) = pending === request

        fun finish(request: Request) {
            if (current(request)) pending = null
        }

        fun leave(retired: Int) {
            if (retired == page) {
                owner = null
                pending = null
            }
        }

        fun pause() { pending = null }
    }

    fun decode(method: String, args: Any?): Request? {
        val map = args as? Map<*, *> ?: return null
        if (map.keys.any { it !in fields }) return null
        val id = map["instanceId"] as? String ?: return null
        if (id.length != 36 || runCatching { UUID.fromString(id).toString() }.getOrNull() != id) return null
        if (method == "DRAFT") {
            return if (map.size == 1) Request(id, "dev-toolchain", Action.DRAFT, null, 0) else null
        }
        val page = (map["page"] as? Int)?.takeIf { it > 0 } ?: return null
        val profile = map["profile"] as? String ?: return null
        if (profile !in profiles) return null
        val action = Action.entries.firstOrNull { it.name == method } ?: return null
        val boot = map["sessionGeneration"]
        if (boot != null && (boot !is String || boot.isBlank() || boot.length > 128)) return null
        if (action != Action.STATUS && boot == null) return null
        return Request(id, profile, action, boot, page).takeIf { !it.opening || profile == DESKTOP }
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

    fun versions(profile: String, lookup: (String) -> Any?): String? =
        packages[profile].orEmpty().mapNotNull { name ->
            val value = lookup(name) as? String ?: return@mapNotNull null
            if (version.matches(value)) "$name $value" else null
        }.joinToString(" · ").ifEmpty { null }

    fun needsRecovery(status: GuestFeatureStatus, phase: String): Boolean =
        status.state() == "failed" || phase == "recovery-required" ||
            status.reason() == "interrupted" || status.reason() == "busy"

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
                if (!status.installed() || needsRecovery(status, phase)) add(Action.INSTALL)
                if (status.installed() && state in setOf("failed", "cancelled")) add(Action.STOP)
            }
        }
    }
}
