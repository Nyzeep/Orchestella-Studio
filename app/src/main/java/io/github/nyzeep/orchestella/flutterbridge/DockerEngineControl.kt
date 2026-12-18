package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.BuildConfig
import io.github.nyzeep.orchestella.ExecutionSessionRegistry
import io.github.nyzeep.orchestella.GuestFeatureSessionPolicy
import io.github.nyzeep.orchestella.InstanceLaunchGuard
import io.github.nyzeep.orchestella.PersistentTerminalSessionPool.StopIntent
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.runtime.instance.features.GuestFeatureStatus
import org.json.JSONObject
import java.io.IOException

/** The Flutter host can address this one profile only, on an already authenticated guest. */
internal object DockerEngineControl {
    private const val PROFILE = "docker-engine"
    private const val CHANGED = "实例会话已变更，请刷新状态后再操作。"
    private val versionPattern = Regex("[a-zA-Z0-9.+:~-]{1,96}")

    fun supported(
        strategy: ExecutionStrategy?,
        distro: String,
        version: String,
        kernel: String?,
        fullQa: Boolean = BuildConfig.IS_ISOLATED_QA_BUILD && BuildConfig.UML_BUNDLED_FULL_PROFILE,
    ): Boolean = version == "13" &&
        (strategy == ExecutionStrategy.SOFTWARE_VIRTUALIZATION || strategy == ExecutionStrategy.USER_MODE_KERNEL) &&
        PROFILE in GuestFeatureSessionPolicy.supportedProfilesFor(
            strategy = strategy,
            distroId = distro,
            kernelProfile = kernel,
            isolatedQaFullProfileEnabled = fullQa,
            publicFullProfileEnabled = BuildConfig.UML_BUNDLED_FULL_PROFILE,
        )

    fun request(
        store: InstanceLifecycle.Store,
        instanceId: String,
        action: DockerEngineAction,
        sessionGeneration: String?,
    ): DockerEngineSnapshot {
        fun unavailable(message: String, state: String = "unavailable") =
            DockerEngineSnapshot(instanceId, state, false, message = message)

        val target = try {
            store.load(instanceId).takeIf { it.id() == instanceId }
        } catch (_: Exception) {
            null
        } ?: return unavailable("所选实例不存在或无法读取，请返回实例列表。")
        val distro = target.distro()
        // Older QEMU instances may not persist an explicit strategy. Only
        // accept them when the live matrix below actually identifies QEMU.
        val declared = target.executionIdentity().strategy()
        val strategy = if (declared.isAbsent) ExecutionStrategy.SOFTWARE_VIRTUALIZATION else declared.strategy()
        if (!supported(strategy, distro.id(), distro.version(), target.kernelProfile())) {
            return unavailable("此实例不支持 Docker Engine。可使用 Debian 13 的 QEMU 或 4 KB UML 完整档实例。", "unsupported")
        }
        val live = ExecutionSessionRegistry.getLiveSession(instanceId)?.takeIf { it.isAlive }
            ?: return unavailable("请先启动所选实例，然后刷新状态。")
        val session = live.rawSession()
        val generation = live.holder().generation()
        val actual = session.capabilityMatrix().executionStrategy()
        if (actual != strategy || !supported(actual, distro.id(), distro.version(), session.kernelProfile())) {
            return unavailable("当前会话与实例配置不符，无法管理 Docker。")
        }
        // Mutations must match the boot that returned STATUS. Never switch to a
        // replacement session while a request is queued or waiting for a reply.
        fun current() = live.isAlive &&
            ExecutionSessionRegistry.generation(instanceId, session) == generation &&
            !InstanceLaunchGuard.isSuperseded(instanceId, generation) &&
            ExecutionSessionRegistry.stopIntent(instanceId, session) == StopIntent.NONE

        val reading = action == DockerEngineAction.STATUS
        // The first read may discover the boot. Follow-up polls pin it, too.
        if ((!reading && sessionGeneration == null) ||
            (sessionGeneration != null && sessionGeneration != generation) || !current()
        ) {
            return unavailable(CHANGED)
        }
        val response = try {
            val client = session.bridgeClient()?.takeIf { it.isReady }
                ?: return unavailable("控制连接尚未就绪，请等待终端启动完成后刷新。")
            if (!current()) return unavailable(CHANGED)
            client.feature(action.name, PROFILE)
        } catch (_: IOException) {
            return unavailable("未收到控制回执，请刷新状态确认结果。")
        }
        if (!current()) return unavailable(CHANGED)
        if (!response.accepted()) {
            val kind = response.responseKind()
            val rejected = unavailable(GuestFeatureSessionPolicy.formatBridgeRejection(kind, false))
            // Only an ambiguous read can be rechecked. A mutation might already
            // have taken effect even though the helper failed to return a result.
            return if (reading && kind == "features-unavailable") {
                rejected.copy(reason = kind, sessionGeneration = generation)
            } else rejected
        }
        return try {
            val payload = requireNotNull(response.payload())
            // A successful transport, an installed package, and a verified engine
            // are different states. Reuse the runtime's bounded evidence checks.
            val status = GuestFeatureStatus.parse(payload)
            require(status.profile() == PROFILE && status.state() != "awaiting-frame")
            require(status.state() != "installed" || status.installed())
            val json = JSONObject(payload)
            DockerEngineSnapshot(
                instanceId = instanceId,
                state = status.state(),
                installed = status.installed(),
                sessionGeneration = generation,
                phase = json.optString("phase", "none"),
                reason = status.reason(),
                engineVersion = json.optJSONObject("versions")?.optString("docker.io")?.takeIf(versionPattern::matches),
            )
        } catch (_: Exception) {
            unavailable("无法验证 Docker 状态回执，请刷新后重试。")
        }
    }
}
