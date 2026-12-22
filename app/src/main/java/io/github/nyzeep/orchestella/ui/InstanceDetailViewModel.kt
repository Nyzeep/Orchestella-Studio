package io.github.nyzeep.orchestella.ui

import io.github.nyzeep.orchestella.BuildConfig
import io.github.nyzeep.orchestella.DesktopEntryPolicy
import io.github.nyzeep.orchestella.ExecutionSession
import io.github.nyzeep.orchestella.ExecutionStrategyPresentation
import io.github.nyzeep.orchestella.GuestFeatureSessionPolicy
import io.github.nyzeep.orchestella.HostHardwareProfile
import io.github.nyzeep.orchestella.InstanceActionSafety
import io.github.nyzeep.orchestella.InstanceDetailActionRules
import io.github.nyzeep.orchestella.InstanceHardwareConfigEditor
import io.github.nyzeep.orchestella.LaunchDiagnosticStore
import io.github.nyzeep.orchestella.R
import io.github.nyzeep.orchestella.RfbDisplaySession
import io.github.nyzeep.orchestella.UmlDisplaySession
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract
import io.github.nyzeep.orchestella.runtime.contract.StorageContract
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule
import java.io.IOException
import java.nio.file.Files
import java.time.Clock

/**
 * Pure JVM UI ViewModel and state machine for Instance Detail Console (Ticket 04).
 *
 * <p>Decouples instance detail presentation, hardware modification guardrails,
 * two-step permanent deletion, and runtime lifecycle actions from Android Views.
 */
class InstanceDetailViewModel(
    val instanceStore: InstanceLifecycle.FileStore,
    val controller: InstanceLifecycle.Controller = InstanceLifecycle.Controller(instanceStore, Clock.systemUTC()),
    val hostProfile: HostHardwareProfile? = null,
    val supportsDesktop: Boolean = false,
    val runningGuestIpProvider: (String) -> String? = { null },
    val activeSessionProvider: (String) -> ExecutionSession? = { null },
    val launchDiagnosticProvider: (String) -> ExecutionPolicyContract.LaunchDiagnostic? = {
        LaunchDiagnosticStore.latest(it)
    },
    private val isolatedQaFullProfileEnabled: Boolean =
        BuildConfig.IS_ISOLATED_QA_BUILD && BuildConfig.UML_BUNDLED_FULL_PROFILE,
    val portForwardingRulesProvider: (String) -> List<PortForwardingRule> = { emptyList() },
    private val publicFullProfileEnabled: Boolean = BuildConfig.UML_BUNDLED_FULL_PROFILE,
) {

    sealed class UpdateHardwareResult {
        data class Success(val instance: InstanceLifecycle.Instance, val message: String) : UpdateHardwareResult()
        data class Rejected(val reason: String) : UpdateHardwareResult()
        data class Error(val message: String) : UpdateHardwareResult()
    }

    data class InstanceDetailUiState(
        val instance: InstanceLifecycle.Instance,
        val instanceId: String,
        val distroId: String,
        val distroDisplayName: String,
        val distroVersion: String,
        val hostname: String,
        val defaultUser: String,
        val state: InstanceLifecycle.State,
        val stateBadgeText: String,
        val stateBadgeColorRes: Int,
        val ipAddress: String,
        val vCpu: Int,
        val ramMb: Int,
        val diskCapacityBytes: Long,
        val diskCapacityGb: Int,
        val diskPhysicalBytes: Long,
        val gpuAccelerationEnabled: Boolean,
        val canOpenTerminal: Boolean,
        val canLaunchDesktop: Boolean,
        val allowsDesktopEntry: Boolean = true,
        val canPowerOn: Boolean,
        val canPowerOff: Boolean,
        val canModifyHardware: Boolean,
        val hardwareModificationRejectionReason: String?,
        val canClone: Boolean,
        val canResetState: Boolean,
        val canDelete: Boolean,
        val hasCrashDiagnostic: Boolean,
        val crashDiagnostic: InstanceLifecycle.CrashDiagnostic?,
        val executionIdentity: ExecutionPolicyContract.InstanceExecutionIdentity =
            ExecutionPolicyContract.InstanceExecutionIdentity.legacyAbsent(),
        val effectiveStrategy: FullLinuxContract.ExecutionStrategy? = null,
        val runtimeIdentity: ExecutionStrategyPresentation.RuntimeIdentity,
        val executionStrategyLabel: String = "",
        val rootVolumeFormatLabel: String = "",
        val capabilityMatrix: FullLinuxContract.CapabilityMatrix =
            FullLinuxContract.CapabilityMatrix.softwareVirtualizationBaseline(),
        val capabilitySummary: String = "",
        val unsupportedCapabilitiesSummary: String = "",
        val launchDiagnostic: ExecutionPolicyContract.LaunchDiagnostic? = null,
        val recoveryGuidance: String? = null,
        val allowsFeatureControlPlaneEntry: Boolean = allowsDesktopEntry,
        val sshCommand: String? = null,
    ) {
        /** Structural equality over all rendered fields, ignoring fresh [InstanceLifecycle.Instance] and [FullLinuxContract.CapabilityMatrix] identity. */
        fun hasSamePresentationAs(other: InstanceDetailUiState?): Boolean =
            other != null &&
                capabilityMatrix.executionStrategy() == other.capabilityMatrix.executionStrategy() &&
                this == other.copy(instance = this.instance, capabilityMatrix = this.capabilityMatrix)
    }

    var uiState: InstanceDetailUiState? = null
        private set

    var onStateChanged: ((InstanceDetailUiState?) -> Unit)? = null

    fun loadInstance(instanceId: String): InstanceDetailUiState? {
        val instance = try {
            instanceStore.load(instanceId)
        } catch (_: IOException) {
            null
        }
        val previousState = uiState
        val newState = instance?.let { mapToUiState(it) }
        uiState = newState
        val unchanged = (previousState == null && newState == null) ||
            (previousState != null && previousState.hasSamePresentationAs(newState))
        if (!unchanged) {
            onStateChanged?.invoke(newState)
        }
        return newState
    }

    fun updateHardwareConfig(
        vCpu: Int,
        ramMb: Int,
        expandedDiskBytes: Long? = null,
        gpuAccelerationEnabled: Boolean? = null,
    ): UpdateHardwareResult {
        val currentInstance = uiState?.instance ?: return UpdateHardwareResult.Error("实例未加载")
        if (!InstanceActionSafety.canUpdateHardware(currentInstance.state())) {
            return UpdateHardwareResult.Rejected("请先关机后再调整硬件参数")
        }

        return try {
            val currentHw = currentInstance.hardwareConfig() ?: VmHardwareConfig.defaultConfig()
            val newConfig = VmHardwareConfig.builder()
                .cpuCores(vCpu)
                .ramMegabytes(ramMb)
                .diskCapacityBytes(currentHw.diskCapacityBytes())
                .gpuAccelerationEnabled(gpuAccelerationEnabled ?: currentHw.gpuAccelerationEnabled())
                .extraKernelArguments(currentHw.extraKernelArguments())
                .build()

            val editResult = InstanceHardwareConfigEditor.apply(
                currentInstance,
                newConfig,
                expandedDiskBytes,
                controller,
                hostProfile,
                null
            )
            val updatedUiState = mapToUiState(editResult.updatedInstance)
            uiState = updatedUiState
            onStateChanged?.invoke(updatedUiState)
            UpdateHardwareResult.Success(editResult.updatedInstance, editResult.noticeMessage)
        } catch (e: IllegalStateException) {
            UpdateHardwareResult.Rejected(e.message ?: "硬件参数修改被拒绝")
        } catch (e: Exception) {
            UpdateHardwareResult.Error(e.message ?: "硬件参数更新失败")
        }
    }

    companion object {
        const val DELETE_CONFIRM_PHRASE = "确认删除"
    }

    fun requestDelete(confirmName: String): Boolean {
        val current = uiState?.instance ?: return false
        // Field feedback: typing a full UUID on mobile is hostile; the confirmation
        // phrase is the fixed string 确认删除 instead.
        if (confirmName != DELETE_CONFIRM_PHRASE) {
            return false
        }
        if (!InstanceActionSafety.canDelete(current.state())) {
            return false
        }
        return try {
            controller.delete(current.id())
            uiState = null
            onStateChanged?.invoke(null)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun cloneInstance(): InstanceLifecycle.Instance? {
        val current = uiState?.instance ?: return null
        if (!InstanceActionSafety.canClone(current.state())) {
            return null
        }
        return try {
            val cloned = controller.cloneInstance(current.id())
            cloned
        } catch (_: Exception) {
            null
        }
    }

    fun resetDeadlockState(): InstanceLifecycle.Instance? {
        val current = uiState?.instance ?: return null
        return try {
            // 2026-11-08 真机走查缺陷根因：reconcileAfterHostDeath 只迁移
            // RUNNING/SUSPENDED（宿主死亡对账），对 INTERRUPTED/CRASHED 是
            // no-op——复位后状态不变，删除守卫因此永不解除，而 UI 还提示
            // 「已重置为已停止」。resetToStopped 才是清除中断/崩溃态的正确
            // 迁移；运行/挂起态（无会话的陈旧 RUNNING）保留原对账路径。
            val reconciled = when (current.state()) {
                InstanceLifecycle.State.RUNNING, InstanceLifecycle.State.SUSPENDED ->
                    controller.reconcileAfterHostDeath(current.id(), InstanceLifecycle.State.STOPPED)
                else -> controller.resetToStopped(current.id())
            }
            loadInstance(current.id())
            reconciled
        } catch (_: Exception) {
            null
        }
    }

    private fun mapToUiState(instance: InstanceLifecycle.Instance): InstanceDetailUiState {
        val state = instance.state()
        val isRunning = state == InstanceLifecycle.State.RUNNING
        val isStopped = state == InstanceLifecycle.State.STOPPED
        val isCreated = state == InstanceLifecycle.State.CREATED
        val isCrashed = state == InstanceLifecycle.State.CRASHED
        val isInterrupted = state == InstanceLifecycle.State.INTERRUPTED

        val distroId = instance.distro().id()
        val distroDisplayName = distroId.replaceFirstChar { it.uppercase() }
        val hw = instance.hardwareConfig() ?: VmHardwareConfig.defaultConfig()

        val diskPhysicalBytes = try {
            if (Files.exists(instance.rootVolume())) Files.size(instance.rootVolume()) else 0L
        } catch (_: Exception) {
            0L
        }

        val diskGb = (hw.diskCapacityBytes() / (1024L * 1024L * 1024L)).toInt()

        val canModifyHw = InstanceActionSafety.canUpdateHardware(state)
        val hwRejectionReason = if (!canModifyHw) "请先关机后再调整硬件参数" else null

        val (badgeText, badgeColorRes) = when (state) {
            InstanceLifecycle.State.RUNNING -> Pair("● 运行中", R.color.status_running)
            InstanceLifecycle.State.STOPPED -> Pair("○ 已关机", R.color.status_stopped)
            InstanceLifecycle.State.CRASHED -> Pair("⚠ 崩溃告警", R.color.status_crashed)
            InstanceLifecycle.State.INTERRUPTED -> Pair("⚠️ 运行中断", R.color.status_crashed)
            InstanceLifecycle.State.SUSPENDED -> Pair("⏸ 已挂起", R.color.status_suspended)
            InstanceLifecycle.State.CREATED -> Pair("○ 已创建", R.color.status_created)
            InstanceLifecycle.State.PROVISIONING -> Pair("⏳ 装配中", R.color.status_provisioning)
        }

        val ipAddress = when {
            !isRunning -> "离线"
            else -> runningGuestIpProvider(instance.id()) ?: "运行中"
        }

        val identity = instance.executionIdentity()
        val liveSession = activeSessionProvider(instance.id())
        val liveMatrix = liveSession?.capabilityMatrix()
        val launchDiagnostic = launchDiagnosticProvider(instance.id())
        val effectiveStrategy = liveMatrix?.executionStrategy()
            ?: launchDiagnostic?.resolvedStrategy()
            ?: identity.strategy().strategy()
        val capabilityMatrix = liveMatrix ?: ExecutionStrategyPresentation.baselineMatrixFor(effectiveStrategy)
        val liveUmlGpuVerdict = if (isRunning && effectiveStrategy == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL) {
            liveSession?.umlGpuRuntimeVerdict()
        } else {
            null
        }
        val runtimeIdentity = ExecutionStrategyPresentation.presentInstance(
            instance, liveMatrix, liveSession?.kernelProfile(), liveUmlGpuVerdict,
        )
        val executionStrategyLabel = ExecutionStrategyPresentation.strategyBindingLabel(identity, runtimeIdentity)
        val rootVolumeFormatLabel = ExecutionStrategyPresentation.rootVolumeFormatLabel(identity.volumeFormat())
        val capabilitySummary = buildCapabilitySummary(capabilityMatrix, liveUmlGpuVerdict)
        val unverified = ExecutionStrategyPresentation.unverifiedCapabilities(capabilityMatrix)
        val allowsDesktopEntry = liveMatrix?.supportsRfbDisplay()
            ?: ExecutionStrategyPresentation.strategySupportsGraphics(capabilityMatrix.executionStrategy())
        val allowsFeatureControlPlaneEntry = allowsDesktopEntry ||
            GuestFeatureSessionPolicy.supportedProfilesFor(
                effectiveStrategy,
                distroId,
                instance.kernelProfile(),
                isolatedQaFullProfileEnabled,
                publicFullProfileEnabled,
            ).isNotEmpty()
        val displayTransportBadge = resolveDisplayTransportBadge(isRunning, liveSession, capabilityMatrix)
        val unsupportedSummary = when {
            liveUmlGpuVerdict != null &&
                (liveUmlGpuVerdict.hardwareAccelerated() ||
                    liveUmlGpuVerdict.state() == UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK ||
                    liveUmlGpuVerdict.state() == UmlGpuCapabilityEvaluator.RuntimeState.DISABLED) ->
                "$displayTransportBadge · ${liveUmlGpuVerdict.statusBadgeText()}"
            unverified.isNotEmpty() && !allowsDesktopEntry ->
                "当前策略未声明能力：${unverified.joinToString("、")}"
            else ->
                "$displayTransportBadge · ${capabilityMatrix.gpuBadge()}"
        }
        val recoveryGuidance = launchDiagnostic?.recoveryGuidance()?.takeIf { it.isNotBlank() }
            ?: launchDiagnostic?.takeIf {
                it.fallbackReason() != ExecutionPolicyContract.FallbackReason.NONE
            }?.let { diag ->
                val reasonLabel = ExecutionStrategyPresentation.fallbackReasonLabel(diag.fallbackReason())
                val detail = diag.fallbackDetail()?.takeIf { it.isNotBlank() }?.let { "（$it）" } ?: ""
                "最近启动已回退（$reasonLabel）$detail，实例记录策略未改写。"
            }

        val sshCommand = try {
            InstanceDetailActionRules.sshCommand(instance.defaultUser(), portForwardingRulesProvider(instance.id()),
                effectiveStrategy, liveSession?.takeIf { isRunning }?.portForwardingEngine())
        } catch (_: Exception) {
            null
        }
        return InstanceDetailUiState(
            instance = instance,
            instanceId = instance.id(),
            distroId = distroId,
            distroDisplayName = distroDisplayName,
            distroVersion = instance.distro().version(),
            hostname = instance.hostname(),
            defaultUser = instance.defaultUser(),
            state = state,
            stateBadgeText = badgeText,
            stateBadgeColorRes = badgeColorRes,
            ipAddress = ipAddress,
            vCpu = hw.cpuCores(),
            ramMb = hw.ramMegabytes(),
            diskCapacityBytes = hw.diskCapacityBytes(),
            diskCapacityGb = diskGb,
            diskPhysicalBytes = diskPhysicalBytes,
            gpuAccelerationEnabled = hw.gpuAccelerationEnabled(),
            canOpenTerminal = isRunning,
            // G-04 + W3-05：桌面入口与 DesktopEntryPolicy 及 CapabilityMatrix 同源。
            canLaunchDesktop = DesktopEntryPolicy.canLaunchDesktop(isRunning, supportsDesktop) &&
                allowsDesktopEntry,
            allowsDesktopEntry = allowsDesktopEntry,
            canPowerOn = isStopped || isCreated || isInterrupted || isCrashed || state == InstanceLifecycle.State.SUSPENDED,
            canPowerOff = isRunning || state == InstanceLifecycle.State.SUSPENDED,
            canModifyHardware = canModifyHw,
            hardwareModificationRejectionReason = hwRejectionReason,
            canClone = InstanceActionSafety.canClone(state),
            canResetState = isRunning || isInterrupted || isCrashed || state == InstanceLifecycle.State.SUSPENDED,
            canDelete = InstanceActionSafety.canDelete(state),
            hasCrashDiagnostic = instance.crashDiagnostic() != null,
            crashDiagnostic = instance.crashDiagnostic(),
            executionIdentity = identity,
            effectiveStrategy = effectiveStrategy,
            runtimeIdentity = runtimeIdentity,
            executionStrategyLabel = executionStrategyLabel,
            rootVolumeFormatLabel = rootVolumeFormatLabel,
            capabilityMatrix = capabilityMatrix,
            capabilitySummary = capabilitySummary,
            unsupportedCapabilitiesSummary = unsupportedSummary,
            launchDiagnostic = launchDiagnostic,
            recoveryGuidance = recoveryGuidance,
            allowsFeatureControlPlaneEntry = allowsFeatureControlPlaneEntry,
            sshCommand = sshCommand,
        )
    }

    private fun resolveDisplayTransportBadge(
        isRunning: Boolean,
        liveSession: ExecutionSession?,
        matrix: FullLinuxContract.CapabilityMatrix,
    ): String {
        if (!isRunning || liveSession == null) {
            return matrix.graphicsBadge()
        }
        return when (val channel = liveSession.displayChannel()) {
            is UmlDisplaySession -> when (channel.activeTransportLabel()) {
                "SHM" -> "SHM 共享内存显示"
                "ZRLE" -> "RFB 显示（ZRLE）"
                "Raw" -> "RFB 显示（Raw）"
                else -> matrix.graphicsBadge()
            }
            is RfbDisplaySession -> if (!channel.isConnected) {
                matrix.graphicsBadge()
            } else if (channel.isExperimentalZrleEnabled) {
                "RFB 显示（ZRLE）"
            } else {
                "RFB 显示（Raw）"
            }
            else -> if (liveSession.displayStatus().startsWith("display-shm")) {
                "SHM 共享内存显示"
            } else {
                matrix.graphicsBadge()
            }
        }
    }

    private fun buildCapabilitySummary(
        matrix: FullLinuxContract.CapabilityMatrix,
        liveUmlGpuVerdict: UmlGpuCapabilityEvaluator.RuntimeVerdict? = null,
    ): String {
        val verifiedUmlGpu = liveUmlGpuVerdict != null &&
            liveUmlGpuVerdict.state() == UmlGpuCapabilityEvaluator.RuntimeState.ACTIVE &&
            liveUmlGpuVerdict.hardwareAccelerated() &&
            liveUmlGpuVerdict.tier().isHardwareAccelerated &&
            !UmlGpuCapabilityEvaluator.isSoftwareRendererToken(liveUmlGpuVerdict.renderer())
        val items = buildList {
            if (matrix.supports(FullLinuxContract.Capability.TERMINAL)) add("终端")
            if (matrix.supports(FullLinuxContract.Capability.BRIDGE_HANDSHAKE)) add("Bridge 控制面")
            if (matrix.supports(FullLinuxContract.Capability.PORT_FORWARDING)) add("回环端口转发")
            if (matrix.supports(FullLinuxContract.Capability.HARDWARE_ACCELERATION)) add("硬件虚拟化")
            if (matrix.supportsSharedDirectory()) add("共享目录")
            if (matrix.supportsGpuAcceleration() || verifiedUmlGpu) add("GPU 加速")
            if (matrix.supportsRfbDisplay() || matrix.supports(FullLinuxContract.Capability.GRAPHICS_WAYLAND)) {
                add("图形显示")
            }
        }
        return if (items.isEmpty()) {
            "当前策略尚未声明已验证实时能力（CLI 隔离基线）"
        } else {
            "已声明能力：${items.joinToString(" · ")}"
        }
    }
}
