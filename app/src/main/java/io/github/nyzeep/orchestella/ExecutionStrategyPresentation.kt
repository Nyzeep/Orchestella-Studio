package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.runtime.contract.SessionCapabilities
import io.github.nyzeep.orchestella.runtime.contract.StorageContract
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog.KernelProfile
import io.github.nyzeep.orchestella.runtime.engineuml.UmlKernelPayloadContract
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle

/**
 * Pure-JVM presentation helpers shared across Wizard, Instance List, and Instance Detail
 * so strategy labels, capability gaps, and root-disk descriptions follow one CapabilityMatrix source.
 */
object ExecutionStrategyPresentation {

    data class RuntimeIdentity internal constructor(
        val strategy: ExecutionStrategy?,
        val label: String,
        val compactLabel: String,
        val graphicsLabel: String?,
        val kernelProfile: String? = null,
    ) {
        val labelWithGraphics: String
            get() = graphicsLabel?.let { "$label · $it" } ?: label
    }

    private val unresolved = RuntimeIdentity(null, "运行引擎待确认", "引擎待确认", null)
    private val unknown = RuntimeIdentity(null, "未识别策略（已阻断启动）", "未知引擎", null)

    @JvmStatic
    @JvmOverloads
    fun forStrategy(
        strategy: ExecutionStrategy?,
        kernelProfile: String? = null,
        matrix: FullLinuxContract.CapabilityMatrix? = null,
        umlGpuVerdict: UmlGpuCapabilityEvaluator.RuntimeVerdict? = null,
        umlGpuAssessment: UmlGpuCapabilityEvaluator.Assessment? = null,
    ): RuntimeIdentity {
        if (strategy == null) return unresolved
        val capabilities = matrix?.takeIf { it.executionStrategy() == strategy } ?: baselineMatrixFor(strategy)
        val engine = capabilities.performanceBadge()
        val profile = if (strategy == ExecutionStrategy.USER_MODE_KERNEL && !kernelProfile.isNullOrBlank()) {
            try {
                UmlKernelPayloadContract.fromProfileId(kernelProfile)
            } catch (_: IllegalArgumentException) {
                null
            }
        } else {
            null
        }
        val label = when (profile) {
            KernelProfile.FULL_SMP_ARM64 -> "$engine（完整档 SMP）"
            KernelProfile.FAST_UP_ARM64 -> "$engine（快启档）"
            null -> engine
        }
        val compactLabel = when (strategy) {
            ExecutionStrategy.USER_MODE_KERNEL -> when (profile) {
                KernelProfile.FULL_SMP_ARM64, null -> engine
                KernelProfile.FAST_UP_ARM64 -> "UML 快启"
            }
            ExecutionStrategy.SOFTWARE_VIRTUALIZATION -> "QEMU 模拟"
            ExecutionStrategy.HARDWARE_VIRTUALIZATION -> "AVF 硬件"
        }
        val graphicsLabel = when {
            strategy == ExecutionStrategy.USER_MODE_KERNEL &&
                umlGpuVerdict != null &&
                umlGpuVerdict.hardwareAccelerated() &&
                !UmlGpuCapabilityEvaluator.isSoftwareRendererToken(umlGpuVerdict.renderer()) ->
                umlGpuVerdict.statusBadgeText()
            strategy == ExecutionStrategy.USER_MODE_KERNEL &&
                umlGpuVerdict != null &&
                (umlGpuVerdict.state() == UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK ||
                    umlGpuVerdict.state() == UmlGpuCapabilityEvaluator.RuntimeState.DISABLED) ->
                UmlGpuCapabilityEvaluator.BADGE_LLVMPIPE_FALLBACK
            strategy == ExecutionStrategy.USER_MODE_KERNEL &&
                umlGpuVerdict == null &&
                umlGpuAssessment != null &&
                profile == KernelProfile.FULL_SMP_ARM64 &&
                umlGpuAssessment.available() &&
                umlGpuAssessment.tier().isHardwareAccelerated ->
                umlGpuPreflightLabel(umlGpuAssessment)
            capabilities.supportsGpuAcceleration() -> "GPU 硬件加速"
            capabilities.supportsRfbDisplay() ||
                capabilities.supports(FullLinuxContract.Capability.GRAPHICS_WAYLAND) -> "2D 软件渲染"
            else -> "纯终端"
        }
        return RuntimeIdentity(
            strategy, label, compactLabel, graphicsLabel,
            profile?.let { UmlKernelPayloadContract.descriptorFor(it).profileId() },
        )
    }

    internal fun umlGpuPreflightLabel(assessment: UmlGpuCapabilityEvaluator.Assessment): String =
        when (assessment.tier()) {
            UmlGpuCapabilityEvaluator.Tier.VULKAN_ZINK -> "Vulkan 宿主预检通过 · 待实例验证"
            UmlGpuCapabilityEvaluator.Tier.BASIC_3D -> "Vulkan 宿主预检通过 · 基础 3D 待验证"
            else -> assessment.statusBadgeText()
        }

    @JvmStatic
    fun forInstance(instance: InstanceLifecycle.Instance?, session: ExecutionSession?): RuntimeIdentity =
        presentInstance(
            instance,
            session?.capabilityMatrix(),
            session?.kernelProfile(),
            session?.umlGpuRuntimeVerdict(),
        )

    internal fun presentInstance(
        instance: InstanceLifecycle.Instance?,
        liveMatrix: FullLinuxContract.CapabilityMatrix?,
        liveKernelProfile: String? = null,
        umlGpuVerdict: UmlGpuCapabilityEvaluator.RuntimeVerdict? = null,
    ): RuntimeIdentity {
        val declared = instance?.executionIdentity()?.strategy()
        // A legacy explicit UML declaration without a profile launches the fast UP payload.
        val savedProfile = if (declared?.strategy() == ExecutionStrategy.USER_MODE_KERNEL) {
            instance?.kernelProfile()?.takeUnless { it.isBlank() }
                ?: UmlKernelPayloadContract.descriptorFor(KernelProfile.FAST_UP_ARM64).profileId()
        } else {
            null
        }
        return when {
            liveMatrix != null -> forStrategy(
                liveMatrix.executionStrategy(),
                liveKernelProfile ?: savedProfile,
                liveMatrix,
                umlGpuVerdict,
            )
            declared?.isUnknown == true -> unknown
            else -> forStrategy(declared?.strategy(), savedProfile, umlGpuVerdict = umlGpuVerdict)
        }
    }

    fun baselineMatrixFor(
        strategy: FullLinuxContract.ExecutionStrategy?,
    ): FullLinuxContract.CapabilityMatrix = when (strategy) {
        FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL ->
            FullLinuxContract.CapabilityMatrix.userModeKernelBaseline()
        FullLinuxContract.ExecutionStrategy.HARDWARE_VIRTUALIZATION ->
            FullLinuxContract.CapabilityMatrix.hardwareVirtualizationBaseline()
        FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION, null ->
            FullLinuxContract.CapabilityMatrix.softwareVirtualizationBaseline()
    }

    fun strategySupportsGraphics(strategy: FullLinuxContract.ExecutionStrategy?): Boolean {
        val effective = strategy ?: FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION
        val candidate = FullLinuxContract.CapabilityMatrix.from(
            SessionCapabilities.builder(effective)
                .terminal(true)
                .bridge(true)
                .display(SessionCapabilities.DisplayTransport.RFB)
                .build(),
        )
        return candidate.supportsRfbDisplay()
    }

    fun strategyBindingLabel(
        identity: ExecutionPolicyContract.InstanceExecutionIdentity,
        runtime: RuntimeIdentity,
    ): String = when {
        identity.strategy().isUnknown -> unknown.label
        identity.strategy().strategy() == runtime.strategy && identity.strategy().isKnown ->
            "${runtime.label} · 显式指定"
        identity.strategy().isKnown -> "${runtime.label} · 本次运行"
        else -> "${runtime.label} · 默认路由"
    }

    fun rootVolumeFormatLabel(
        formatDecl: ExecutionPolicyContract.VolumeFormatDeclaration,
    ): String = when {
        formatDecl.isUnknown -> "未识别根盘格式（已拒绝启动）"
        formatDecl.isKnown && formatDecl.format() == StorageContract.RootVolumeFormat.RAW_SPARSE ->
            "稀疏原始盘（显式声明）"
        else -> "稀疏原始盘（历史默认）"
    }

    fun unverifiedCapabilities(matrix: FullLinuxContract.CapabilityMatrix): List<String> = buildList {
        val cliOnlyMinimal = !matrix.supportsRfbDisplay() &&
            !matrix.supports(FullLinuxContract.Capability.GRAPHICS_WAYLAND) &&
            !matrix.supportsSharedDirectory() &&
            !matrix.supportsGpuAcceleration() &&
            !matrix.supports(FullLinuxContract.Capability.HARDWARE_ACCELERATION)
        if (cliOnlyMinimal) {
            add("systemd")
            add("容器（Podman/Docker）")
        }
        if (!matrix.supportsGpuAcceleration()) {
            add("GPU 加速")
        }
        if (!matrix.supportsRfbDisplay() &&
            !matrix.supports(FullLinuxContract.Capability.GRAPHICS_WAYLAND)
        ) {
            add("图形桌面")
        }
        if (!matrix.supportsSharedDirectory()) {
            add("共享目录（9p）")
        }
    }

    fun fallbackReasonLabel(reason: ExecutionPolicyContract.FallbackReason): String = when (reason) {
        ExecutionPolicyContract.FallbackReason.NONE -> ""
        ExecutionPolicyContract.FallbackReason.HARDWARE_PERMISSION_DENIED -> "硬件虚拟化权限未授予"
        ExecutionPolicyContract.FallbackReason.HARDWARE_UNSUPPORTED -> "设备硬件暂不支持 AVF"
        ExecutionPolicyContract.FallbackReason.HARDWARE_CONFIG_MISMATCH -> "硬件虚拟化配置不兼容"
        ExecutionPolicyContract.FallbackReason.HARDWARE_UNAVAILABLE -> "硬件虚拟化通道暂不可用"
        ExecutionPolicyContract.FallbackReason.UML_PREFLIGHT_INCOMPLETE -> "独立 UML 预检尚未完成"
        ExecutionPolicyContract.FallbackReason.UML_PREFLIGHT_TIMEOUT -> "独立 UML 预检超时"
        ExecutionPolicyContract.FallbackReason.UML_LAUNCH_FAILED_ATOMIC_FALLBACK ->
            "独立 UML 启动失败并完成原子回退"
    }
}
