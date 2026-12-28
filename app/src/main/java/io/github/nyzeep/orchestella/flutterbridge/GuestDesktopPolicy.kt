package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.DesktopGraphicsEvidence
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

    fun supported(strategy: ExecutionStrategy?, distro: String, version: String, kernel: String?, fullQa: Boolean,
                  defaultUser: String? = null): List<String> {
        if (strategy != ExecutionStrategy.USER_MODE_KERNEL && strategy != ExecutionStrategy.SOFTWARE_VIRTUALIZATION) {
            return emptyList()
        }
        if (!(distro == "debian" && version == "13" || distro == "ubuntu" && version == "24.04")) return emptyList()
        val allowed = GuestFeatureSessionPolicy.supportedProfilesFor(strategy, distro, kernel, fullQa)
            .filter { it in profiles }
        return if (strategy == ExecutionStrategy.USER_MODE_KERNEL &&
            GuestFeatureSessionPolicy.editorAccount(defaultUser) &&
            GuestFeatureSessionPolicy.privateServices(fullQa, distro, version, kernel)
        ) allowed + "code-server" else allowed
    }

    /** Explanation only. Profile admission still uses supported() on both stored and live configurations. */
    fun unsupportedDesktop(
        strategy: ExecutionStrategy?, kernel: String?, fullBundled: Boolean, fullQa: Boolean,
    ): String = when {
        strategy == ExecutionStrategy.SOFTWARE_VIRTUALIZATION ->
            "QEMU 仅支持在 Debian 13 中管理 labwc。此实例可继续使用终端。"
        strategy != ExecutionStrategy.USER_MODE_KERNEL ->
            "当前引擎不支持 Wayland 桌面管理。请使用终端。"
        !fullBundled -> "此版本未包含 UML 完整档，无法配置 Wayland 桌面。可继续使用终端。"
        !kernel.equals("full-smp-arm64", ignoreCase = true) ->
            "当前实例未使用 UML 完整档，无法配置 Wayland 桌面。可继续使用终端。"
        !fullQa -> "此版本尚未开放 UML 桌面。使用完整档也不会开启桌面，请继续使用终端。"
        else -> "UML 完整档仅支持在 Debian 13 或 Ubuntu 24.04 中管理 labwc。请使用终端。"
    }

    /** A usable capture is necessary for both OPEN and the explicit QA opt-in.
     * A missing permission never blocks stopping a headless desktop. */
    fun entryBlocker(
        status: GuestFeatureStatus,
        evidence: DesktopGraphicsEvidence,
        hasDisplay: Boolean,
        channelAllowed: Boolean,
        canOptIn: Boolean,
        qaSetup: Boolean,
    ): String? = when {
        !channelAllowed && !qaSetup ->
            "当前版本未开放此实例的手机桌面。可管理 Linux 中的 labwc，启动后仍需使用终端。"
        !hasDisplay -> "当前会话没有显示连接。请使用终端，或保存工作后重启实例。"
        status.captureVerified() && !evidence.captured() ->
            "桌面画面尺寸或捕获状态无效。请刷新状态，必要时停止并重新启动桌面。"
        status.captureVerified() && !evidence.interactive() ->
            "键盘或指针尚未就绪。请刷新状态，或返回终端。"
        status.captureVerified() && !channelAllowed && !canOptIn ->
            "显示连接尚未就绪。请刷新状态，或返回终端。"
        else -> null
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
