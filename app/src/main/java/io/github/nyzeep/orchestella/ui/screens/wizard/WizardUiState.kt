package io.github.nyzeep.orchestella.ui.screens.wizard

import io.github.nyzeep.orchestella.DistroCreatabilityProjection.VerificationState
import androidx.annotation.DrawableRes
import io.github.nyzeep.orchestella.DistroMirrorProvisioner
import io.github.nyzeep.orchestella.DistroResourceRequirements
import io.github.nyzeep.orchestella.ErrorCopy
import io.github.nyzeep.orchestella.ExecutionStrategyPresentation
import io.github.nyzeep.orchestella.GuestFeatureSessionPolicy
import io.github.nyzeep.orchestella.HostHardwareProfile
import io.github.nyzeep.orchestella.InstanceCreationWizardModel
import io.github.nyzeep.orchestella.runtime.capability.AvfCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.capability.DeviceCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.capability.ExecutionStrategyAdmissionEvaluator
import io.github.nyzeep.orchestella.runtime.capability.ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract
import io.github.nyzeep.orchestella.runtime.contract.StorageContract
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig
import io.github.nyzeep.orchestella.runtime.distro.DistroManifest
import io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog
import io.github.nyzeep.orchestella.runtime.engineavf.AvfLaunchAdmission
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog.VersionedInstall
import io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceRootfsProvisioner
import io.github.nyzeep.orchestella.runtime.engineuml.UmlKernelPayloadContract
import io.github.nyzeep.orchestella.runtime.engineuml.UmlLaunchSpec

/**
 * UI-12 步骤 0：四步创建向导的**只读投影**。
 *
 * 模型层（[InstanceCreationWizardModel] / `WizardDraft`）保持业务逻辑不动；
 * 本文件把「UI 渲染需要的一切判定」收敛为一个不可变快照，Flutter 桥接层只
 * 读它，绝不直接持有模型引用。任何 UI 判定绕过投影去摸模型，都等于重新
 * 打开旧 Activity 的十一条手工同步通道——契约测试（`WizardUiStateContractTest`）
 * 锁定这一点。
 *
 * 纯 JVM：不 import 任何 Android UI 类；`@DrawableRes` 只是常量标注。
 * Android 侧事实（StatFs、网络探测、AVF 探针、下载进度）由 `WizardController`
 * 采集后经 [WizardFacts] 注入。
 */
data class WizardUiState(
    val step: InstanceCreationWizardModel.CreationStep,
    val stepIndex: Int,
    val totalSteps: Int,
    val storage: StorageUi,
    val network: NetworkUi,
    val hardware: HardwareUi,
    val startup: StartupUi,
    val creation: CreationUi,
    val avf: AvfCardUi,
    val isCreating: Boolean,
    val canGoBack: Boolean,
    val shouldConfirmExit: Boolean,
    /** 键入防抖预检未落（旧按钮禁用语义）；上一次判定仍留在屏上。 */
    val storageCheckPending: Boolean,
    /** 设备低于 Full Linux 最低支持地板时的显式拒绝说明（W3-05 / R-05）。 */
    val deviceFloorRefusal: String? = null,
    val distroVersion: String = "",
    val localArchiveVerified: Boolean = false,
    val userConsole: Boolean = false,
    val voidAgentRequired: Boolean = false,
    val availability: DecisionAvailability = DecisionAvailability.unknown(),
    val submissionNotice: String? = null,
) {

    /**
     * 每步的通行门（旧 Activity 的按钮 isEnabled 语义）：
     * 存储步要求预检通过，硬件与创建步要求分配安全。创建进行中关闭通行门。
     */
    val canProceed: Boolean
        get() = when (step) {
            InstanceCreationWizardModel.CreationStep.STEP_STORAGE ->
                storage.gate == StorageGate.Ready && !storageCheckPending
            InstanceCreationWizardModel.CreationStep.STEP_NETWORK_MIRROR -> true
            InstanceCreationWizardModel.CreationStep.STEP_HARDWARE -> hardware.badge !is HardwareBadge.Error
            InstanceCreationWizardModel.CreationStep.STEP_STARTUP_TASKS ->
                deviceFloorRefusal == null && hardware.badge !is HardwareBadge.Error &&
                    hardware.executionStrategy?.awaitingDefaultPreflight != true
        } && !isCreating

    companion object {

        private const val BYTES_PER_GB: Double = 1024.0 * 1024.0 * 1024.0
        private const val QA_HOST_PAGE_SIZE_BYTES = 4096

        /**
         * 模型 + Android 事实 → UI 快照。唯一的投影入口；不写模型任何字段
         * （RAM 建议值等模型写入是 `WizardController` 的动作，不是投影）。
         */
        fun of(
            model: InstanceCreationWizardModel,
            facts: WizardFacts,
        ): WizardUiState {
            val avfUi = avfUi(model, facts)
            val strategyProjection = executionStrategyProjection(model, facts, avfUi)
            val storageUi = storageUi(model, facts, strategyProjection.strategyUi)
            val hardwareUi = hardwareUi(model, facts, avfUi, strategyProjection.strategyUi)
            return WizardUiState(
                step = model.currentStep,
                stepIndex = model.stepIndex,
                totalSteps = model.totalSteps,
                distroVersion = manifestOrNull(model, strategyProjection.strategyUi)?.version() ?: model.distroVersion,
                localArchiveVerified = UmlDistroCapabilityCatalog.versionedSeed(model.distroId, model.distroVersion)
                    ?.let { facts.inputs[it.rootfsFileName()] == VerificationState.VERIFIED_READY } == true,
                userConsole = (facts.publicFullProfileEnabled || facts.isolatedQaFullProfileEnabled) &&
                    VersionedInstall.resolve(model.distroId, model.distroVersion)
                        ?.usesUserConsole(facts.isolatedQaFullProfileEnabled) == true,
                voidAgentRequired = model.distroId == "void" && facts.distroCandidateValidationEnabled &&
                    facts.isolatedQaFullProfileEnabled && facts.umlPreflight?.hostPageSizeBytes() == 4096 &&
                    facts.inputs[io.github.nyzeep.orchestella.runtime.distro.OfficialVoidCatalog.AGENT] ==
                        VerificationState.NOT_STAGED,
                availability = availability(model, facts, strategyProjection, storageUi, hardwareUi),
                submissionNotice = facts.submissionNotice,
                storage = storageUi,
                network = networkUi(model, facts),
                hardware = hardwareUi,
                startup = startupUi(model, strategyProjection.strategyUi, facts.isolatedQaFullProfileEnabled),
                creation = creationUi(model, facts),
                avf = avfUi,
                isCreating = model.isCreating,
                canGoBack = model.canGoBack(),
                shouldConfirmExit = model.shouldConfirmExit(),
                storageCheckPending = facts.storageCheckPending,
                deviceFloorRefusal = strategyProjection.deviceFloorRefusal,
            )
        }

        private fun availability(model: InstanceCreationWizardModel, facts: WizardFacts,
            decision: StrategyProjection, storage: StorageUi, hardware: HardwareUi): DecisionAvailability {
            val ui = decision.strategyUi
            val admitted = ui?.takeIf { facts.deviceFloor?.canCreateFullLinuxInstance() == true &&
                it.shouldShowCard && !it.awaitingDefaultPreflight }
            val chosen = admitted?.selectedStrategy
            val manifest = manifestOrNull(model, ui)
            val input = manifest?.rootfsFileName()?.let { facts.inputs[it] }
            val gap = (storage.gate as? StorageGate.InsufficientSpace)?.let {
                java.lang.String.format(java.util.Locale.US, "还差 %.2f GiB 可用空间。", it.requiredGb - it.availableGb)
            }
            val hardwareError = (hardware.badge as? HardwareBadge.Error)?.message
            val explanation = decision.deviceFloorRefusal ?: (if (facts.storageKnown) gap else null) ?: hardwareError ?: ui?.notice
            return availabilityFor(chosen, chosen != FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL ||
                (admitted?.preflightCode == ExecutionPolicyContract.PreflightCode.READY &&
                    facts.umlPreflight?.hostPageSizeBytes() == QA_HOST_PAGE_SIZE_BYTES &&
                    (admitted.offerMode == ExecutionStrategyAdmissionEvaluator.OfferMode.CONDITIONAL_RECOMMENDED ||
                        admitted.offerMode == ExecutionStrategyAdmissionEvaluator.OfferMode.OPT_IN ||
                        decision.recommendation?.strategy == chosen)),
                input, if (!facts.storageKnown || facts.storageCheckPending) null else
                    (storage.gate == StorageGate.Ready && storage.diskSizeGb >= storage.minimumDiskGb && hardwareError == null),
                explanation)
        }

        // ---------- 存储步 ----------

        private fun storageUi(
            model: InstanceCreationWizardModel,
            facts: WizardFacts,
            strategy: ExecutionStrategyUi?,
        ): StorageUi {
            val image = manifestOrNull(model, strategy)
            val rootMinimum = if (strategy?.selectedStrategy == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL)
                WizardUmlRootVolumePolicy.minimumBytes(model.distroId, model.distroVersion) ?: 0L else 0L
            // The model reserves 2 GiB; final creation also requires the archive plus its staging allowance.
            // Pass only the excess reserve, never count both in full.
            val extraBytes = ((image?.sizeBytes() ?: 0L) + (128L shl 20) - InstanceCreationWizardModel.RESERVED_HOST_BYTES).coerceAtLeast(0L)
            val gate = storageGate(model, facts, extraBytes)
            val selectedInstall = VersionedInstall.resolve(model.distroId, model.distroVersion)
            val fullDevice = facts.deviceFloor?.canCreateFullLinuxInstance() == true &&
                facts.deviceFloor.emulatorNotice() == null &&
                facts.umlPreflight?.hostPageSizeBytes() == QA_HOST_PAGE_SIZE_BYTES
            fun include(entry: VersionedInstall) = fullDevice && entry.availableInBuild(
                facts.publicFullProfileEnabled || facts.isolatedQaFullProfileEnabled,
                facts.isolatedQaFullProfileEnabled,
                if (entry == selectedInstall) facts.distroCandidateValidationEnabled
                else io.github.nyzeep.orchestella.StandaloneUmlPreflightProbe.isDistroValidationBuild(
                    entry.seed().id(), entry.seed().version(),
                ),
            )
            val options = WizardDistroCatalog.optionsFor(
                includeAlpine = facts.umlFastProfileEnabled || model.distroId == "alpine",
                includeUbuntu2604 = include(VersionedInstall.RESOLUTE),
                includeFedora45 = include(VersionedInstall.FEDORA_45),
                includeVoidQa = include(VersionedInstall.VOID_MUSL),
            )
            val selectedKey = selectedInstall?.selector() ?: model.distroId
            return StorageUi(
                distroOptions = options,
                selectedDistroId = model.distroId,
                selectedDistro = options.firstOrNull { it.id == selectedKey },
                availableGb = facts.availableBytes.coerceAtLeast(0) / BYTES_PER_GB,
                budgetKnown = facts.storageKnown,
                diskSizeGb = model.diskSizeGb,
                presets = InstanceCreationWizardModel.DISK_PRESET_GBS,
                selectedPresetGb = InstanceCreationWizardModel.DISK_PRESET_GBS
                    .firstOrNull { it == model.diskSizeGb },
                gate = gate,
                recoveryDiskGb = if (gate is StorageGate.InsufficientSpace) {
                    InstanceCreationWizardModel.DISK_PRESET_GBS.lastOrNull { size ->
                        val bytes = size.toLong() shl 30
                        size < model.diskSizeGb && bytes >= rootMinimum &&
                            model.validateStorage(facts.availableBytes, bytes + extraBytes, facts.existingCommittedBytes) is
                                InstanceCreationWizardModel.StorageValidationResult.Valid
                    }
                } else null,
                minimumDiskGb = (rootMinimum ushr 30).toInt(),
                mountSharedDir = model.mountHostSharedDirectory,
            )
        }

        private fun storageGate(
            model: InstanceCreationWizardModel,
            facts: WizardFacts,
            extraBytes: Long,
        ): StorageGate {
            // 输入非正数/空：模型保持不动，通行门显式关闭（旧 afterTextChanged 语义）。
            if (facts.diskInputInvalid) return StorageGate.InvalidInput
            return when (
                val result = model.validateStorage(
                    facts.availableBytes,
                    model.requestedDiskBytes + extraBytes,
                    facts.existingCommittedBytes,
                )
            ) {
                is InstanceCreationWizardModel.StorageValidationResult.Valid -> StorageGate.Ready
                is InstanceCreationWizardModel.StorageValidationResult.InsufficientSpace ->
                    StorageGate.InsufficientSpace(
                        availableGb = result.availableBytes / BYTES_PER_GB,
                        requiredGb = result.requiredBytes / BYTES_PER_GB,
                        existingCommittedBytes = result.existingCommittedBytes,
                        // 已有实例承诺占用 → E-STORAGE-FULL 族受控文案（T4③ 受控注入腿）
                        error = if (result.existingCommittedBytes > 0L) {
                            ErrorCopy.resolve(
                                InstanceCreationWizardModel.storagePreflightRejection(
                                    WizardCopy.committedDetailGb(result.existingCommittedBytes),
                                ),
                            )
                        } else {
                            null
                        },
                    )
                is InstanceCreationWizardModel.StorageValidationResult.InvalidRequestedSize ->
                    StorageGate.InvalidInput
            }
        }

        // ---------- 网络步 ----------

        private fun networkUi(
            model: InstanceCreationWizardModel,
            facts: WizardFacts,
        ): NetworkUi {
            val path = DistroMirrorProvisioner.getTargetConfigPath(model.distroId, model.distroVersion)
            val install = VersionedInstall.resolve(model.distroId, model.distroVersion)
            val fixedSources = install != null
            val packageSpec = if (fixedSources || (facts.distroCandidateValidationEnabled &&
                    UmlDistroCapabilityCatalog.rpmFullProfileManifest(model.distroId) != null)) {
                UmlDistroCapabilityCatalog.packageManagerSpecFor(model.distroId, model.distroVersion)
            } else null
            return NetworkUi(
                modeLine = facts.network.modeLine,
                ipLine = facts.network.ipLine,
                gatewayLine = facts.network.gatewayLine,
                dnsLine = facts.network.dnsLine,
                testResult = facts.network.testResult,
                speedTestSummary = facts.network.speedTestSummary,
                mirrorOptions = when {
                    model.distroId == "void" -> listOf("Void 官方源（XBPS）")
                    install == VersionedInstall.FEDORA_45 -> listOf("Fedora 原生源（DNF5）")
                    fixedSources -> listOf("Ubuntu 官方源（resolute）")
                    else -> DistroMirrorProvisioner.MirrorSource.values().map { it.displayName() }
                },
                selectedMirrorOrdinal = if (fixedSources) 0 else model.selectedMirror.ordinal,
                mirrorPreview = if (install == VersionedInstall.FEDORA_45) {
                    "保留 /usr/share/dnf5/repos.d 的原生配置，校验 RPM 包签名。"
                } else WizardCopy.mirrorPreview(
                    path = path,
                    urls = model.resolveMirrorUrls(),
                ),
                packageManagerLabel = packageSpec?.displayLabel(),
                packageManagerConfigPath = packageSpec?.configPath(),
            )
        }

        // ---------- 硬件步 ----------

        /**
         * RAM 滑杆区间（旧 bindRamHardware 的纯派生腿）：宿主预算 256MB 取整、
         * 镜像最低要求作下界、建议值必然落在区间内；宿主装不下最低要求时禁用。
         */
        private data class RamRange(
            val minMb: Int,
            val maxMb: Int,
            val stepMb: Int,
            val enabled: Boolean,
            val minimumBootMb: Int?,
        )

        private fun ramRange(
            model: InstanceCreationWizardModel,
            executionStrategy: ExecutionStrategyUi?,
        ): RamRange {
            val manifest = manifestOrNull(model, executionStrategy)
            if (manifest == null) {
                return RamRange(minMb = 0, maxMb = 0, stepMb = 0, enabled = false, minimumBootMb = null)
            }
            val minimum = try {
                DistroResourceRequirements.minimumBootRamMb(manifest.sizeBytes())
            } catch (_: IllegalArgumentException) {
                return RamRange(minMb = 0, maxMb = 0, stepMb = 0, enabled = false, minimumBootMb = null)
            }
            if (minimum > VmHardwareConfig.MAX_RAM_MEGABYTES) {
                return RamRange(minMb = minimum, maxMb = minimum, stepMb = 0, enabled = false, minimumBootMb = minimum)
            }
            val safeMaximum = ((model.hardwareProfile.totalRamMb().toLong()
                - HostHardwareProfile.HOST_RESERVED_RAM_MB).coerceIn(
                    0L, VmHardwareConfig.MAX_RAM_MEGABYTES.toLong(),
                ) / 256L * 256L).toInt()
            val suggested = DistroResourceRequirements.suggestedWizardRamMb(
                manifest.sizeBytes(),
                model.hardwareConfig.ramMegabytes(),
                safeMaximum,
            )
            return RamRange(
                minMb = minimum,
                maxMb = maxOf(safeMaximum, minimum + 256, suggested),
                // 256MB 步进只在建议值与步进对齐时启用；未对齐的既有分配保持连续可调。
                stepMb = if (suggested % 256 == 0) 256 else 0,
                enabled = safeMaximum > minimum ||
                    (safeMaximum == minimum && suggested > minimum),
                minimumBootMb = minimum,
            )
        }

        private fun hardwareUi(
            model: InstanceCreationWizardModel,
            facts: WizardFacts,
            avfUi: AvfCardUi,
            executionStrategy: ExecutionStrategyUi?,
        ): HardwareUi {
            val ram = ramRange(model, executionStrategy)
            val manifest = manifestOrNull(model, executionStrategy)
            val minimum = ram.minimumBootMb
            val fullUmlSelected = executionStrategy?.selectedStrategy ==
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL &&
                executionStrategy.resolvedUmlKernelProfile == UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64
            val configuredCpuCores = model.hardwareConfig.cpuCores()
            val cpuCores = if (fullUmlSelected && !facts.cpuCoresEdited) {
                configuredCpuCores.coerceAtLeast(UmlLaunchSpec.MIN_SMP_VCPUS)
            } else {
                configuredCpuCores
            }
            val badge = hardwareBadge(model, manifest, minimum, fullUmlSelected, cpuCores)
            val cpuAvfNotice = executionStrategy?.selectedStrategy != FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL &&
                executionStrategy?.hasExplicitSelection != true && avfUi.severity == AvfSeverity.Green &&
                AvfLaunchAdmission.cpuSupport(model.hardwareConfig.cpuCores()) ==
                AvfLaunchAdmission.CpuSupport.NEEDS_SINGLE_VCPU
            // W02·03: software launches run the UML kernel, whose CPU ceiling is the payload
            // profile (UP = 1, SMP = 16) below the host core count; explain the effective
            // values in the wizard so a multi-core request on the UP profile stops being a
            // silent observation-only number.
            val cpuUmlNotice = cpuUmlNoticeFor(executionStrategy, model.distroId, model.distroVersion)
            val umlGpu = umlGpuToggleUi(model, facts, executionStrategy)
            return HardwareUi(
                cpuCores = cpuCores,
                cpuMax = model.hardwareProfile.totalCores().coerceAtLeast(1),
                ramMb = model.hardwareConfig.ramMegabytes(),
                hostAvailableRamMb = model.hardwareProfile.availRamMb(),
                hostSafeRamMb = model.hardwareProfile.rawRecommendedRamMb(),
                ramMinMb = ram.minMb,
                ramMaxMb = ram.maxMb,
                ramStepMb = ram.stepMb,
                ramEnabled = ram.enabled,
                minimumBootRamMb = minimum,
                cpuAvfNotice = cpuAvfNotice,
                cpuUmlNotice = cpuUmlNotice,
                badge = badge,
                needsAuthEntry = avfUi.needsAuthEntry,
                executionStrategy = executionStrategy,
                umlGpu = umlGpu,
            )
        }

        private fun umlGpuToggleUi(
            model: InstanceCreationWizardModel,
            facts: WizardFacts,
            executionStrategy: ExecutionStrategyUi?,
        ): UmlGpuToggleUi? {
            if (executionStrategy?.selectedStrategy != FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL) {
                return null
            }
            if (VersionedInstall.resolve(model.distroId, model.distroVersion) != null) return null
            val isFullProfile = executionStrategy.resolvedUmlKernelProfile ==
                UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64
            val assessment = facts.umlGpuCapability
            if (isFullProfile && assessment != null && assessment.available()) {
                val checked = model.umlGpuAccelerationOverride ?: assessment.defaultEnabled()
                val subtitle = if (checked) {
                    ExecutionStrategyPresentation.umlGpuPreflightLabel(assessment)
                } else {
                    "${UmlGpuCapabilityEvaluator.BADGE_LLVMPIPE_FALLBACK}（已手动关闭）"
                }
                return UmlGpuToggleUi(
                    enabled = true,
                    checked = checked,
                    label = assessment.toggleLabel(),
                    subtitle = subtitle,
                    assessment = assessment,
                )
            }
            val fallbackReason = when {
                !isFullProfile -> UmlGpuCapabilityEvaluator.FALLBACK_REASON_FULL_PROFILE_REQUIRED
                assessment != null -> assessment.fallbackReason()
                else -> UmlGpuCapabilityEvaluator.FALLBACK_REASON_HOST_VULKAN_UNAVAILABLE
            }
            return UmlGpuToggleUi(
                enabled = false,
                checked = false,
                label = UmlGpuCapabilityEvaluator.TOGGLE_LABEL,
                subtitle = "${UmlGpuCapabilityEvaluator.BADGE_LLVMPIPE_FALLBACK}（${umlGpuFallbackCopy(fallbackReason)}）",
                assessment = assessment,
            )
        }

        private fun umlGpuFallbackCopy(reason: String?): String = when (reason?.trim()) {
            UmlGpuCapabilityEvaluator.FALLBACK_REASON_QA_CHANNEL_REQUIRED -> "需 4 KB QA 隔离通道"
            UmlGpuCapabilityEvaluator.FALLBACK_REASON_FULL_PROFILE_REQUIRED -> "需使用 UML 完整档"
            UmlGpuCapabilityEvaluator.FALLBACK_REASON_BACKEND_NOT_BUNDLED -> "宿主 Vulkan 加速组件未打包"
            UmlGpuCapabilityEvaluator.FALLBACK_REASON_CPU_SOFTWARE_RENDERER_REJECTED ->
                "检测到 CPU 软件渲染，已诚实回退"
            UmlGpuCapabilityEvaluator.FALLBACK_REASON_USER_DISABLED -> "已手动关闭"
            UmlGpuCapabilityEvaluator.FALLBACK_REASON_PENDING_GUEST_PROBE -> "等待 Guest 图形探测回执"
            UmlGpuCapabilityEvaluator.FALLBACK_REASON_RUNTIME_FALLBACK -> "运行时已自动回退"
            UmlGpuCapabilityEvaluator.FALLBACK_REASON_HOST_VULKAN_UNAVAILABLE, "", null ->
                "宿主 Vulkan 预检未就绪"
            else -> "运行时已自动回退"
        }

        private data class StrategyProjection(
            val deviceFloorRefusal: String?,
            val strategyUi: ExecutionStrategyUi?,
            val recommendation: WizardStrategyRecommendation?,
        )

        /** The catalog uses the same projection with a fresh wizard model and collected host facts. */
        internal fun recommendExecutionStrategy(
            model: InstanceCreationWizardModel,
            facts: WizardFacts,
        ): WizardStrategyRecommendation? = executionStrategyProjection(model, facts, avfUi(model, facts))
            .recommendation

        private fun executionStrategyProjection(
            model: InstanceCreationWizardModel,
            facts: WizardFacts,
            avfUi: AvfCardUi,
        ): StrategyProjection {
            val install = VersionedInstall.resolve(model.distroId, model.distroVersion)
            val versionedOnly = model.distroId == "void" || install != null
            if (!versionedOnly && facts.deviceFloor == null && facts.promotionEvidence == null && facts.umlPreflight == null) {
                return StrategyProjection(deviceFloorRefusal = null, strategyUi = null, recommendation = null)
            }
            val floor = facts.deviceFloor ?: DeviceCapabilityEvaluator.evaluate(
                DeviceCapabilityEvaluator.DeviceProfile(
                    DeviceCapabilityEvaluator.MINIMUM_SDK,
                    listOf("arm64-v8a"),
                    DeviceCapabilityEvaluator.MINIMUM_MEMORY_BYTES,
                    false,
                ),
            )
            val existingStrategy = if (
                avfUi.severity == AvfSeverity.Green &&
                AvfLaunchAdmission.cpuSupport(model.hardwareConfig.cpuCores()) ==
                AvfLaunchAdmission.CpuSupport.SUPPORTED
            ) {
                FullLinuxContract.ExecutionStrategy.HARDWARE_VIRTUALIZATION
            } else {
                FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION
            }
            val distroVerdict = UmlDistroCapabilityCatalog.evaluate(
                model.distroId,
                model.distroVersion,
                UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
            )
            val fullProfileVerdict = if (!distroVerdict.isCreatable()) {
                UmlDistroCapabilityCatalog.evaluate(
                    model.distroId,
                    model.distroVersion,
                    UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                ).takeIf { it.status() != UmlDistroCapabilityCatalog.DistroProfileStatus.REFUSED }
            } else {
                null
            }
            val requiresSystemd = facts.requiresSystemdOverride
                ?: (model.distroId.lowercase() in SYSTEMD_DISTROS)
            val requiresGpu = facts.requiresGpuOverride ?: false
            val workload = ExecutionStrategyAdmissionEvaluator.WorkloadRequirements(
                model.distroId,
                distroVerdict.isCreatable(),
                requiresSystemd,
                model.podmanSelected,
                requiresGpu,
                model.desktopSelected,
                model.mountHostSharedDirectory,
                model.editorSelected,
            )
            val verdict = ExecutionStrategyAdmissionEvaluator.evaluate(
                floor,
                existingStrategy,
                facts.promotionEvidence,
                facts.umlPreflight,
                workload,
                facts.allowConditionalRecommendation,
                facts.recommendationRevoked,
            )
            val fullProfileWorkloadBlocker = fullProfileVerdict?.let {
                fullProfileBlocker(model, facts, floor, workload, it)
                    ?: if (facts.publicFullProfileEnabled && !facts.isolatedQaFullProfileEnabled &&
                        verdict.preflightVerdict().code() == ExecutionPolicyContract.PreflightCode.PROMOTION_GATE_LOCKED
                    ) "当前版本尚未通过此宿主的 UML 准入验证。" else null
            }
            val preflight = facts.umlPreflight
            val status = preflight?.status()
            val pageSize = preflight?.hostPageSizeBytes() ?: -1
            val fullProfilePreflightPending = fullProfileVerdict?.isCreatable() == true &&
                (facts.isolatedQaFullProfileEnabled || (versionedOnly && facts.publicFullProfileEnabled)) &&
                fullProfileWorkloadBlocker == null && preflight == null
            val fullProfileSelectable = fullProfileVerdict != null && fullProfileWorkloadBlocker == null &&
                status == StandalonePreflightStatus.READY && pageSize == QA_HOST_PAGE_SIZE_BYTES &&
                fullProfileVerdict.allowsHostPageSize(pageSize)
            val qaFullProfileEligible = fullProfileSelectable &&
                !versionedOnly && facts.isolatedQaFullProfileEnabled && fullProfileVerdict?.isCreatable() == true
            val publicFullProfileOptIn = fullProfileSelectable &&
                !facts.isolatedQaFullProfileEnabled &&
                facts.publicFullProfileEnabled &&
                fullProfileVerdict?.isCreatable() == true
            // Alpine's pinned minirootfs has no interchangeable QEMU/AVF catalog entry.
            val alpineOnly = facts.umlFastProfileEnabled && model.distroId.equals("alpine", ignoreCase = true)
            val umlOnlyAlpineFast = alpineOnly && facts.deviceFloor != null &&
                verdict.umlSelectable() && pageSize == QA_HOST_PAGE_SIZE_BYTES
            val alpineBlocked = alpineOnly && !umlOnlyAlpineFast
            val versionedBlocked = versionedOnly && !fullProfileSelectable
            val selectable = if (alpineBlocked || versionedBlocked) {
                emptyList()
            } else if (umlOnlyAlpineFast || versionedOnly) {
                listOf(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL)
            } else {
                buildList {
                    addAll(verdict.selectableStrategies())
                    if (verdict.canCreateInstance() && (fullProfileVerdict != null ||
                            model.selectedExecutionStrategy == FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION)
                    ) {
                        add(FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION)
                    }
                    if (fullProfileSelectable) add(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL)
                }.distinct()
            }
            val offerMode = when {
                qaFullProfileEligible -> ExecutionStrategyAdmissionEvaluator.OfferMode.CONDITIONAL_RECOMMENDED
                publicFullProfileOptIn || fullProfileSelectable -> ExecutionStrategyAdmissionEvaluator.OfferMode.OPT_IN
                else -> verdict.offerMode()
            }
            val defaultStrategy = when {
                umlOnlyAlpineFast || versionedOnly -> FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL
                qaFullProfileEligible -> FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL
                fullProfileVerdict != null -> FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION
                else -> verdict.defaultStrategy()
            }
            val explicitSelection = model.selectedExecutionStrategy?.takeIf { it in selectable }
            val selected = explicitSelection ?: defaultStrategy
            fun matrixFor(strategy: FullLinuxContract.ExecutionStrategy): FullLinuxContract.CapabilityMatrix =
                when (strategy) {
                    FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL -> verdict.umlCapabilityMatrix()
                    existingStrategy -> verdict.existingStrategyCapabilities()
                    else -> ExecutionStrategyPresentation.baselineMatrixFor(strategy)
                }
            val resolvedUmlProfile = if (fullProfileSelectable) {
                UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64
            } else {
                null
            }
            val distroLabel = fullProfileVerdict?.let { candidateDistroName(it) }
            val candidateLabel = if (fullProfileVerdict?.distroId() == "arch") {
                "$distroLabel ${fullProfileVerdict.signedSnapshot()?.id() ?: fullProfileVerdict.version()}"
            } else {
                distroLabel
            }
            val policyNotice = if (fullProfileVerdict?.missingRequirements()
                    ?.contains(UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_SECURITY_SELINUX) == true
            ) {
                " 当前内核未启用 SELinux。"
            } else {
                ""
            }
            val defaultNotice = when {
                !verdict.canCreateInstance() -> verdict.userVisibleNotice()
                versionedBlocked && fullProfilePreflightPending -> "正在检查完整档载荷和本机条件。"
                versionedBlocked -> fullProfileWorkloadBlocker ?: fullProfilePreflightBlocker(status)
                versionedOnly -> "$candidateLabel 仅支持 4 KB 真机的 UML 完整档。$policyNotice" +
                    if (facts.isolatedQaFullProfileEnabled) " 当前为隔离测试通道。" else ""
                alpineBlocked && preflight == null -> "正在检查 Alpine UML 快速档，请稍候。"
                alpineBlocked && preflight?.status() == StandalonePreflightStatus.UNAVAILABLE ->
                    preflight.detail().ifBlank { "当前设备不支持 Alpine UML 快速档。" }
                alpineBlocked && (facts.deviceFloor == null || floor.emulatorNotice() != null ||
                    pageSize != QA_HOST_PAGE_SIZE_BYTES) ->
                    "Alpine UML 快速档需要已验证的 4 KB ARM64 物理设备。可改选支持 QEMU 的发行版。"
                alpineBlocked -> "当前配置不支持 Alpine UML 快速档，请检查内核载荷并关闭未支持的启动选项。"
                umlOnlyAlpineFast ->
                    "Alpine Linux 3.22.2 已在 4 KB 物理设备开放 UML 快速档，适合终端与轻量命令行服务。"
                qaFullProfileEligible -> {
                    val distroName = WizardDistroCatalog.all.firstOrNull { it.id == model.distroId }?.name
                        ?: model.distroId
                    "$distroName ${fullProfileVerdict?.version().orEmpty()} 已通过 4 KB 物理设备的 UML 完整档隔离 QA 验证。预检和启动选项符合要求，建议用完整档新建实例。"
                }
                publicFullProfileOptIn -> {
                    val distroName = WizardDistroCatalog.all.firstOrNull { it.id == model.distroId }?.name
                        ?: model.distroId
                    "$distroName ${fullProfileVerdict?.version().orEmpty()} 已在 4 KB 物理设备开放 UML 完整档（支持原生 systemd）；默认使用 QEMU 兼容引擎，也可手动切换为 UML 完整档。"
                }
                fullProfileSelectable && candidateLabel != null ->
                    "$candidateLabel 候选，仅供 4 KB 真机隔离验收。新建实例默认使用软件模拟。$policyNotice"
                fullProfilePreflightPending -> "正在检查 UML 完整档。等待预检结果，或选择兼容模式立即继续。"
                fullProfileVerdict != null ->
                    "${fullProfileWorkloadBlocker ?: fullProfilePreflightBlocker(status)} 新建实例默认使用软件模拟。"
                !facts.isolatedQaFullProfileEnabled && !facts.publicFullProfileEnabled &&
                    verdict.preflightVerdict().code() == ExecutionPolicyContract.PreflightCode.PROMOTION_GATE_LOCKED ->
                    "新建实例沿用当前可用的执行策略。独立 UML 仅对已验证的 4 KB 物理设备桶位开放。"
                else -> verdict.userVisibleNotice()
            }
            val notice = when {
                explicitSelection == FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION &&
                    (fullProfilePreflightPending || qaFullProfileEligible) ->
                    "已选择兼容模式。新建实例将使用软件模拟。"
                explicitSelection == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL &&
                    publicFullProfileOptIn && !versionedOnly -> {
                    val distroName = WizardDistroCatalog.all.firstOrNull { it.id == model.distroId }?.name
                        ?: model.distroId
                    "已选择 UML 完整档（4 KB 物理设备）。$distroName ${fullProfileVerdict?.version().orEmpty()} 将使用用户态完整内核与原生 systemd（不含桌面与 9p 共享目录）。"
                }
                explicitSelection == FullLinuxContract.ExecutionStrategy.HARDWARE_VIRTUALIZATION &&
                    fullProfileVerdict != null -> "已选择硬件虚拟化。启动时会重新检查设备条件，必要时改用软件模拟。"
                else -> defaultNotice
            }
            val strategyUi = ExecutionStrategyUi(
                offerMode = offerMode,
                defaultStrategy = defaultStrategy,
                selectedStrategy = selected,
                selectableStrategies = selectable,
                activeCapabilityMatrix = matrixFor(selected),
                umlCapabilityMatrix = verdict.umlCapabilityMatrix(),
                preflightCode = if (fullProfileSelectable) {
                    ExecutionPolicyContract.PreflightCode.READY
                } else {
                    verdict.preflightVerdict().code()
                },
                fallbackReason = if (fullProfileSelectable) {
                    ExecutionPolicyContract.FallbackReason.NONE
                } else {
                    verdict.fallbackReason()
                },
                notice = notice,
                unsupportedUmlCapabilities = ExecutionStrategyPresentation.unverifiedCapabilities(
                    verdict.umlCapabilityMatrix(),
                ),
                shouldShowCard = verdict.canCreateInstance() && !alpineBlocked && !versionedBlocked,
                resolvedUmlKernelProfile = resolvedUmlProfile,
                hasExplicitSelection = explicitSelection != null,
                awaitingDefaultPreflight = fullProfilePreflightPending && explicitSelection == null,
                persistQemuDefault = fullProfileVerdict != null && !versionedOnly,
            )
            return StrategyProjection(
                deviceFloorRefusal = if (strategyUi.shouldShowCard) null else defaultNotice,
                strategyUi = strategyUi,
                recommendation = WizardStrategyRecommendation(
                    strategy = defaultStrategy.takeIf { strategyUi.shouldShowCard && !fullProfilePreflightPending },
                    kernelProfile = strategyUi.kernelProfileFor(defaultStrategy),
                    matrix = matrixFor(defaultStrategy).takeIf { strategyUi.shouldShowCard && !fullProfilePreflightPending },
                    reason = defaultNotice,
                ),
            )
        }

        private fun fullProfileBlocker(
            model: InstanceCreationWizardModel,
            facts: WizardFacts,
            floor: DeviceCapabilityEvaluator.Assessment,
            workload: ExecutionStrategyAdmissionEvaluator.WorkloadRequirements,
            distro: UmlDistroCapabilityCatalog.DistroGateVerdict,
        ): String? {
            val preflight = facts.umlPreflight
            val pageSize = preflight?.hostPageSizeBytes() ?: -1
            val candidateAllowed = facts.isolatedQaFullProfileEnabled && facts.distroCandidateValidationEnabled
            return when {
                !floor.canCreateFullLinuxInstance() -> floor.refusalReason() ?: "设备未满足实例创建条件。"
                !facts.isolatedQaFullProfileEnabled && !facts.publicFullProfileEnabled ->
                    "当前安装包未内置 UML 完整档内核，UML 完整档暂未开放。"
                facts.recommendationRevoked -> "UML 完整档的新建推荐已撤回。"
                facts.isolatedQaFullProfileEnabled && !candidateAllowed &&
                    VersionedInstall.resolve(model.distroId, model.distroVersion) != null ->
                    "此测试通道未开放该版本。"
                !distro.canRunInQa(candidateAllowed) -> "该发行版的 UML 完整档尚未通过验收。"
                facts.deviceFloor == null -> "尚未确认宿主是否为 4 KB 物理设备。"
                floor.emulatorNotice() != null -> "当前宿主为模拟器，UML 完整档仅在 4 KB 物理设备验证。"
                preflight != null && preflight.status() in setOf(StandalonePreflightStatus.UNAVAILABLE,
                    StandalonePreflightStatus.ASSETS_MISSING) && preflight.detail().isNotBlank() ->
                    preflight.detail()
                pageSize == 16384 -> "当前宿主使用 16 KB 页，UML 完整档目前仅在 4 KB 物理设备验证。"
                model.hardwareProfile.totalCores() < UmlLaunchSpec.MIN_SMP_VCPUS ->
                    "UML 完整档至少需要 ${UmlLaunchSpec.MIN_SMP_VCPUS} 个 vCPU，当前宿主无法分配。"
                workload.requiresDesktop() -> "已选择图形桌面，UML 完整档的桌面启动任务尚未验证。"
                workload.requiresContainer() -> "已选择 Podman，UML 完整档的 Podman 启动任务尚未验证。"
                workload.requiresGpu() -> "当前工作负载需要 GPU 加速，UML 完整档的 GPU 加速尚未验证。"
                workload.requiresSharedDirectory() -> "已选择挂载共享目录，UML 完整档的共享目录尚未验证。"
                workload.requiresEditor() -> "已选择编辑器，UML 完整档的编辑器启动任务尚未验证。"
                else -> null
            }
        }

        private fun fullProfilePreflightBlocker(status: StandalonePreflightStatus?): String = when (status) {
            StandalonePreflightStatus.READY, StandalonePreflightStatus.UNSUPPORTED_HOST_PAGE_SIZE ->
                "仅支持已确认使用 4 KB 页的真机。"
            StandalonePreflightStatus.TIMED_OUT -> "UML 完整档预检超时。"
            StandalonePreflightStatus.ASSETS_MISSING -> "UML 完整档所需的启动资源缺失。"
            StandalonePreflightStatus.UNAVAILABLE -> "当前设备的 UML 完整档预检未通过。"
            StandalonePreflightStatus.INCOMPLETE, null -> "UML 完整档预检未确认可用。"
        }

        private val SYSTEMD_DISTROS = setOf(
            "ubuntu", "debian", "fedora", "arch", "opensuse", "almalinux", "rocky",
        )

        /**
         * 硬件徽标 = 旧 hardwareValidationMessage 的三段拒绝（清单缺失 → 最低
         * 内存 → 宿主安全红区）+ GREEN/YELLOW 安全区映射。RED 区与「最低内存
         * 不足」在旧代码里同样表现为红字错误文案，这里统一为 [HardwareBadge.Error]。
         */
        private fun hardwareBadge(
            model: InstanceCreationWizardModel,
            manifest: DistroManifest?,
            minimumBootMb: Int?,
            fullUmlSelected: Boolean,
            cpuCores: Int,
        ): HardwareBadge {
            if (manifest == null) {
                return HardwareBadge.Error(WizardCopy.MANIFEST_MISSING)
            }
            try {
                DistroResourceRequirements.requireBootRam(manifest.sizeBytes(), model.hardwareConfig.ramMegabytes())
            } catch (rejected: IllegalArgumentException) {
                return HardwareBadge.Error(rejected.message ?: WizardCopy.MANIFEST_MISSING)
            }
            if (fullUmlSelected && cpuCores < UmlLaunchSpec.MIN_SMP_VCPUS) {
                return HardwareBadge.Error("UML 完整档（SMP）至少需要 ${UmlLaunchSpec.MIN_SMP_VCPUS} 个 vCPU 核心")
            }
            return when (model.hardwareProfile.evaluateOverallZone(cpuCores, model.hardwareConfig.ramMegabytes())) {
                HostHardwareProfile.SafetyZone.GREEN -> HardwareBadge.Green
                HostHardwareProfile.SafetyZone.YELLOW -> HardwareBadge.Yellow
                HostHardwareProfile.SafetyZone.RED -> HardwareBadge.Error(
                    WizardCopy.redZoneBelowMinimum(minimumBootMb ?: 0),
                )
            }
        }

        // ---------- 启动任务步 ----------

        private fun startupUi(
            model: InstanceCreationWizardModel,
            strategyUi: ExecutionStrategyUi?,
            isolatedQaFullProfileEnabled: Boolean,
        ): StartupUi {
            val debianOnly = model.distroId == "debian"
            val versioned = VersionedInstall.resolve(model.distroId, model.distroVersion) != null
            val aptFamily = !versioned && model.distroId in setOf("debian", "ubuntu")
            val umlSelected = strategyUi?.selectedStrategy ==
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL
            val desktopAfterBoot = !versioned && umlSelected && "desktop-labwc" in GuestFeatureSessionPolicy.supportedProfilesFor(
                strategyUi?.selectedStrategy,
                model.distroId,
                strategyUi?.let { it.kernelProfileFor(it.selectedStrategy) },
                isolatedQaFullProfileEnabled,
            )
            val sudoUnavailable = when {
                umlSelected && model.distroId == "arch" -> SudoUnavailableReason.ARCH_SNAPSHOT
                umlSelected && UmlDistroCapabilityCatalog.rpmFullProfileManifest(model.distroId) != null ->
                    SudoUnavailableReason.RPM_SEED
                else -> SudoUnavailableReason.NONE
            }
            val sudoBlocked = sudoUnavailable != SudoUnavailableReason.NONE
            return StartupUi(
                username = model.guestUsernameDraft,
                hostname = model.guestHostnameDraft,
                sudo = !sudoBlocked && model.guestSudoDraft,
                sudoSupported = !sudoBlocked,
                sudoUnavailableReason = sudoUnavailable,
                desktopEnabled = debianOnly && !desktopAfterBoot && !model.isCreating,
                desktopSelected = model.desktopSelected,
                desktopAfterBoot = desktopAfterBoot,
                podmanEnabled = aptFamily && !model.isCreating,
                podmanSelected = model.podmanSelected,
                editorEnabled = aptFamily && !model.isCreating,
                editorSelected = model.editorSelected,
                autoUpdate = model.autoUpdateOnFirstBoot,
                updateCommand = model.resolveUpdateCommand(),
            )
        }

        // ---------- 创建过程 ----------

        private fun creationUi(
            model: InstanceCreationWizardModel,
            facts: WizardFacts,
        ): CreationUi {
            val phase = facts.creationPhase
                ?: if (model.isCreating) CreationPhase.KeptRunning else CreationPhase.Idle
            val status = facts.creationStatus
            return CreationUi(
                phase = phase,
                statusLine = status?.statusLine,
                progressPercent = status?.progressPercent,
                speedEtaLine = status?.speedEtaLine,
                mirrorLine = status?.mirrorLine,
            )
        }

        // ---------- AVF 卡 ----------

        private fun avfUi(
            model: InstanceCreationWizardModel,
            facts: WizardFacts,
        ): AvfCardUi {
            val facts = facts.avf ?: return AvfCardUi.hidden
            return AvfCardUi(
                severity = severityOf(facts.status),
                badge = facts.badge,
                summary = facts.summary,
                details = facts.details,
                expanded = facts.expanded,
                fallbackVisible = facts.fallbackVisible,
                // 授权入口从状态派生（旧 bindWizardAvfCard：仅 NEEDS_AUTHORIZATION 可见）
                needsAuthEntry = facts.status == AvfCapabilityEvaluator.AvfStatus.NEEDS_AUTHORIZATION,
            )
        }

        /** 状态 → 徽标严重度；映射与旧 bindWizardAvfCard 的取色一一对应。 */
        private fun severityOf(status: AvfCapabilityEvaluator.AvfStatus): AvfSeverity = when (status) {
            AvfCapabilityEvaluator.AvfStatus.READY -> AvfSeverity.Green
            AvfCapabilityEvaluator.AvfStatus.NEEDS_AUTHORIZATION -> AvfSeverity.Yellow
            AvfCapabilityEvaluator.AvfStatus.MODE_UNSUPPORTED -> AvfSeverity.Neutral
            AvfCapabilityEvaluator.AvfStatus.MODE_UNKNOWN -> AvfSeverity.Yellow
            AvfCapabilityEvaluator.AvfStatus.HIDDEN_API_BLOCKED -> AvfSeverity.Red
            AvfCapabilityEvaluator.AvfStatus.REFLECTION_UNAVAILABLE -> AvfSeverity.Red
            else -> AvfSeverity.Yellow
        }

        private fun manifestOrNull(
            model: InstanceCreationWizardModel,
            executionStrategy: ExecutionStrategyUi?,
        ): DistroManifest? =
            WizardController.resolveEffectiveManifest(
                model.distroId, executionStrategy, model.distroVersion,
            )
    }
}

// ---------------------------------------------------------------------------
// 子视图快照
// ---------------------------------------------------------------------------

/** AVF 徽标严重度；颜色映射由视图层承担（severity → 语义色 token）。 */
enum class AvfSeverity { Green, Yellow, Red, Neutral }

/** 创建过程的诚实相位；`KeptRunning` 是进程恢复后「状态已保留、无活进度」的显式形态。 */
enum class CreationPhase {
    Idle, CheckingInput, Fetching, Provisioning, Stopping, Finalizing, Failed, KeptRunning, Ready;

    val canCancel: Boolean
        get() = this == CheckingInput || this == Fetching || this == Provisioning

    val isActive: Boolean
        get() = canCancel || this == Stopping || this == Finalizing
}

/** 网络连通性自检按钮的结果相位（按钮文案与颜色由视图层映射）。 */
enum class NetworkTestResult { Idle, Testing, Ok, Failed }

sealed interface StorageGate {
    /** 预检通过：可以下一步。 */
    data object Ready : StorageGate

    /** 自定义容量输入非法（空/非正数）：模型保持不动，门显式关闭。 */
    data object InvalidInput : StorageGate

    /**
     * 宿主空间不足：携带结构化数值供视图组文案；[error] 只在已有实例承诺
     * 占用被计入时携带（E-STORAGE-FULL 族受控注入腿）。
     */
    data class InsufficientSpace(
        val availableGb: Double,
        val requiredGb: Double,
        val existingCommittedBytes: Long,
        val error: ErrorCopy.Entry?,
    ) : StorageGate
}

sealed interface HardwareBadge {
    /** 宿主保留充裕。 */
    data object Green : HardwareBadge

    /** 接近预算上沿，可能引发宿主后台回收。 */
    data object Yellow : HardwareBadge

    /** 清单缺失 / 最低内存不足 / 宿主安全红区：一律阻断下一步与创建。 */
    data class Error(val message: String) : HardwareBadge
}

data class DistroOptionUi(
    val id: String,
    val name: String,
    val tag: String,
    val desc: String,
    @DrawableRes val iconRes: Int,
)

/** AVF 卡的视图快照；探针事实由控制器注入，投影做严重度与授权入口的派生。 */
data class WizardAvfFacts(
    val status: AvfCapabilityEvaluator.AvfStatus,
    val badge: String,
    val summary: String,
    val details: String,
    val expanded: Boolean = false,
    val fallbackVisible: Boolean = false,
)

data class AvfCardUi(
    val severity: AvfSeverity,
    val badge: String,
    val summary: String,
    val details: String,
    val expanded: Boolean,
    val fallbackVisible: Boolean,
    val needsAuthEntry: Boolean,
) {
    companion object {
        /** 探针事实缺席（预览/测试外注入）时的中性占位。 */
        val hidden = AvfCardUi(
            severity = AvfSeverity.Neutral,
            badge = "",
            summary = "",
            details = "",
            expanded = false,
            fallbackVisible = false,
            needsAuthEntry = false,
        )
    }
}

/** 网络诊断行的 Android 侧事实（由控制器探测后注入；投影不联网）。 */
data class WizardNetworkFacts(
    val modeLine: String = "",
    val ipLine: String = "",
    val gatewayLine: String = "",
    val dnsLine: String = "",
    val testResult: NetworkTestResult = NetworkTestResult.Idle,
    /** 测速结果块；null = 尚未测速（旧 txtWizardSpeedTestResults 隐藏态）。 */
    val speedTestSummary: String? = null,
)

/** 下载/装配进度的活事实；`progressPercent = null` 表示不确定进度。 */
data class CreationStatusFacts(
    val statusLine: String? = null,
    val progressPercent: Int? = null,
    val speedEtaLine: String? = null,
    val mirrorLine: String? = null,
)

/**
 * Android 侧事实的注入包；全部字段带默认值，纯 JVM 测试只填需要的腿。
 */
data class WizardFacts(
    val inputs: Map<String, VerificationState> = emptyMap(),
    val submissionNotice: String? = null,
    val availableBytes: Long = 0L,
    val existingCommittedBytes: Long = 0L,
    val storageKnown: Boolean = availableBytes > 0L && existingCommittedBytes >= 0L,
    /** 自定义容量输入非法（空/非正数）；模型保持不动，门显式关闭。 */
    val diskInputInvalid: Boolean = false,
    /** 键入防抖预检未落：上次判定留在屏上，通行门关闭。 */
    val storageCheckPending: Boolean = false,
    val network: WizardNetworkFacts = WizardNetworkFacts(),
    val avf: WizardAvfFacts? = null,
    /** 控制器持有的活相位；null 表示无活工作（恢复出 creating → KeptRunning）。 */
    val creationPhase: CreationPhase? = null,
    val creationStatus: CreationStatusFacts? = null,
    /** W3-05 (R-05) 设备支持地板、独立 UML 预检与准入门禁证据（缺席时隐藏新卡，保持既有预览截图零漂移）。 */
    val deviceFloor: DeviceCapabilityEvaluator.Assessment? = null,
    /** null 表示尚未收到结果。INCOMPLETE 表示探测已返回但未确认可用。 */
    val umlPreflight: ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight? = null,
    val promotionEvidence: ExecutionStrategyAdmissionEvaluator.PromotionEvidence? = null,
    val allowConditionalRecommendation: Boolean = false,
    val recommendationRevoked: Boolean = false,
    val requiresSystemdOverride: Boolean? = null,
    val requiresGpuOverride: Boolean? = null,
    val isolatedQaFullProfileEnabled: Boolean = false,
    val publicFullProfileEnabled: Boolean = false,
    val umlFastProfileEnabled: Boolean = false,
    val distroCandidateValidationEnabled: Boolean = false,
    val cpuCoresEdited: Boolean = false,
    /** W04-08：UML 宿主 Vulkan 预检能力评估；null 表示 fail-closed 不可用（保持既有快照零漂移）。 */
    val umlGpuCapability: UmlGpuCapabilityEvaluator.Assessment? = null,
)

data class StorageUi(
    val distroOptions: List<DistroOptionUi>,
    val selectedDistroId: String,
    val selectedDistro: DistroOptionUi?,
    val availableGb: Double,
    val diskSizeGb: Int,
    val presets: List<Int>,
    val selectedPresetGb: Int?,
    val gate: StorageGate,
    val mountSharedDir: Boolean,
    val budgetKnown: Boolean = true,
    val recoveryDiskGb: Int? = null,
    val minimumDiskGb: Int = 0,
)

data class NetworkUi(
    val modeLine: String,
    val ipLine: String,
    val gatewayLine: String,
    val dnsLine: String,
    val testResult: NetworkTestResult,
    val speedTestSummary: String?,
    val mirrorOptions: List<String>,
    val selectedMirrorOrdinal: Int,
    val mirrorPreview: String,
    /** QA 候选发行版的包管理器披露；普通发行版保持既有布局（null 不渲染）。 */
    val packageManagerLabel: String? = null,
    val packageManagerConfigPath: String? = null,
)

data class HardwareUi(
    val cpuCores: Int,
    val cpuMax: Int,
    val ramMb: Int,
    val ramMinMb: Int,
    val ramMaxMb: Int,
    val ramStepMb: Int,
    val ramEnabled: Boolean,
    val minimumBootRamMb: Int?,
    /** AVF 就绪但仅支持单 vCPU 时的专用提示（守卫测试锁定的可见性）。 */
    val cpuAvfNotice: Boolean,
    /** W02·03：软件（UML）策略下按内核档位解释有效可选 vCPU 的提示可见性。 */
    val cpuUmlNotice: Boolean = false,
    val badge: HardwareBadge,
    /** AVF 尚未授权时的「获取授权指引」入口可见性。 */
    val needsAuthEntry: Boolean,
    /** 执行策略准入与能力矩阵；发行版、硬件和启动步共用。 */
    val executionStrategy: ExecutionStrategyUi? = null,
    /** W04-08：仅选中 USER_MODE_KERNEL 策略时投影的 UML GPU 硬件加速开关；QEMU/AVF 为 null。 */
    val umlGpu: UmlGpuToggleUi? = null,
    val hostAvailableRamMb: Int? = null,
    val hostSafeRamMb: Int? = null,
)

/** W04-08：向导硬件步 UML GPU 硬件加速开关的只读投影。 */
data class UmlGpuToggleUi(
    val enabled: Boolean,
    val checked: Boolean,
    val label: String,
    val subtitle: String,
    val assessment: UmlGpuCapabilityEvaluator.Assessment? = null,
)

/**
 * W02·03 / W02·11：UML vCPU 有效可选值提示的可见性判定（守卫测试锁定）。
 * 仅当执行策略投影存在、实际选中独立 UML（USER_MODE_KERNEL）策略、且该发行版在 UML
 * 任一内核档位可建或已解析到 QA 候选档位时显示；公开版默认的 QEMU（SOFTWARE_VIRTUALIZATION）
 * 与 AVF（HARDWARE_VIRTUALIZATION）均不暴露 UML 提示。
 */
internal fun cpuUmlNoticeFor(
    executionStrategy: ExecutionStrategyUi?,
    distroId: String,
    distroVersion: String? = null,
): Boolean = executionStrategy != null &&
    executionStrategy.selectedStrategy ==
    FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL &&
    (executionStrategy.resolvedUmlKernelProfile != null ||
        UmlDistroCapabilityCatalog.evaluate(
            distroId,
            distroVersion,
            UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
        ).isCreatable() ||
        UmlDistroCapabilityCatalog.evaluate(
            distroId,
            distroVersion,
            UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
        ).isCreatable())

/**
 * 新建实例向导硬件步的执行策略与能力矩阵投影（W3-05 / R-05）。
 * 策略与能力文案单源复用 [FullLinuxContract.CapabilityMatrix]。
 */
data class ExecutionStrategyUi(
    val offerMode: ExecutionStrategyAdmissionEvaluator.OfferMode,
    val defaultStrategy: FullLinuxContract.ExecutionStrategy,
    val selectedStrategy: FullLinuxContract.ExecutionStrategy,
    val selectableStrategies: List<FullLinuxContract.ExecutionStrategy>,
    val activeCapabilityMatrix: FullLinuxContract.CapabilityMatrix,
    val umlCapabilityMatrix: FullLinuxContract.CapabilityMatrix,
    val preflightCode: ExecutionPolicyContract.PreflightCode,
    val fallbackReason: ExecutionPolicyContract.FallbackReason,
    val notice: String,
    val unsupportedUmlCapabilities: List<String>,
    val shouldShowCard: Boolean,
    val resolvedUmlKernelProfile: UmlDistroCapabilityCatalog.KernelProfile? = null,
    val hasExplicitSelection: Boolean = false,
    val awaitingDefaultPreflight: Boolean = false,
    private val persistQemuDefault: Boolean = false,
) {
    val umlSelectable: Boolean
        get() = selectableStrategies.contains(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL)

    val creationExecutionIdentity: ExecutionPolicyContract.InstanceExecutionIdentity
        get() {
            val persistSelection = when (selectedStrategy) {
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL -> true
                FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION -> hasExplicitSelection || persistQemuDefault
                FullLinuxContract.ExecutionStrategy.HARDWARE_VIRTUALIZATION -> false
            }
            return if (persistSelection && selectedStrategy in selectableStrategies) {
                ExecutionPolicyContract.InstanceExecutionIdentity.explicit(
                    selectedStrategy, StorageContract.RootVolumeFormat.RAW_SPARSE,
                )
            } else {
                ExecutionPolicyContract.InstanceExecutionIdentity.legacyAbsent()
            }
        }

    internal fun kernelProfileFor(strategy: FullLinuxContract.ExecutionStrategy): String? =
        if (strategy == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL) {
            UmlKernelPayloadContract.descriptorFor(
                resolvedUmlKernelProfile ?: UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
            ).profileId()
        } else {
            null
        }
}

/** Recommendation for a fresh wizard using the current host and default startup tasks. */
data class WizardStrategyRecommendation(
    val strategy: FullLinuxContract.ExecutionStrategy?,
    val kernelProfile: String?,
    val matrix: FullLinuxContract.CapabilityMatrix?,
    val reason: String,
    val availability: DecisionAvailability = DecisionAvailability.unknown(),
)

data class StartupUi(
    val username: String,
    val hostname: String,
    val sudo: Boolean,
    val sudoSupported: Boolean = true,
    /** sudo 被投影关闭的发行版原因；NONE 表示可正常选择。 */
    val sudoUnavailableReason: SudoUnavailableReason = SudoUnavailableReason.NONE,
    val desktopEnabled: Boolean,
    val desktopSelected: Boolean,
    val podmanEnabled: Boolean,
    val podmanSelected: Boolean,
    val editorEnabled: Boolean,
    val editorSelected: Boolean,
    val autoUpdate: Boolean,
    val updateCommand: String,
    val desktopAfterBoot: Boolean = false,
)

/** sudo 开关被禁用的发行版原因（UI 只按原因选文案，不做发行版判断）。 */
enum class SudoUnavailableReason {
    NONE,
    ARCH_SNAPSHOT,
    RPM_SEED,
}

/**
 * UML QA 候选根盘的默认和最小容量取自 runtime 装配器。
 */
object WizardUmlRootVolumePolicy {
    @JvmOverloads
    fun minimumBytes(distroId: String, distroVersion: String? = null): Long? {
        val normalized = distroId.trim().lowercase()
        return when {
            normalized == "void" -> UmlInstanceRootfsProvisioner.VOID_MIN_ROOT_VOLUME_BYTES
            normalized == "arch" -> UmlInstanceRootfsProvisioner.ARCH_MIN_ROOT_VOLUME_BYTES
            io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog
                .isUbuntu2604(normalized, distroVersion) ->
                UmlInstanceRootfsProvisioner.UBUNTU_2604_MIN_ROOT_VOLUME_BYTES
            UmlDistroCapabilityCatalog.rpmFullProfileManifest(normalized) != null ->
                UmlInstanceRootfsProvisioner.RPM_MIN_ROOT_VOLUME_BYTES
            else -> null
        }
    }

    @JvmOverloads
    fun defaultBytes(distroId: String, distroVersion: String? = null): Long? {
        val normalized = distroId.trim().lowercase()
        return when {
            normalized == "void" -> UmlInstanceRootfsProvisioner.VOID_MIN_ROOT_VOLUME_BYTES
            normalized == "arch" -> UmlInstanceRootfsProvisioner.ARCH_DEFAULT_ROOT_VOLUME_BYTES
            io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog
                .isUbuntu2604(normalized, distroVersion) ->
                UmlInstanceRootfsProvisioner.UBUNTU_2604_MIN_ROOT_VOLUME_BYTES
            UmlDistroCapabilityCatalog.rpmFullProfileManifest(normalized) != null ->
                UmlInstanceRootfsProvisioner.RPM_DEFAULT_ROOT_VOLUME_BYTES
            else -> null
        }
    }
}

private fun candidateDistroName(
    verdict: UmlDistroCapabilityCatalog.DistroGateVerdict,
): String? = when (verdict.distroId()) {
    "void" -> "Void Linux ${verdict.version()}"
    "arch" -> "Arch Linux ARM"
    "ubuntu" -> if (io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog
            .isUbuntu2604(verdict.distroId(), verdict.version())
    ) {
        "Ubuntu ${verdict.version()} LTS (${OfficialUbuntuCatalog.UBUNTU_2604_CODENAME})"
    } else null
    "almalinux" -> "AlmaLinux ${verdict.version()}"
    "rocky" -> "Rocky Linux ${verdict.version()}"
    "fedora" -> "Fedora ${verdict.version()}"
    "opensuse" -> "openSUSE Leap ${verdict.version()}"
    else -> null
}

data class CreationUi(
    val phase: CreationPhase,
    val statusLine: String?,
    val progressPercent: Int?,
    val speedEtaLine: String?,
    val mirrorLine: String?,
)

// ---------------------------------------------------------------------------
// 投影侧常量与目录
// ---------------------------------------------------------------------------

/**
 * 投影产出的既有文案字面量（从旧 Activity 原样迁移，保持文案零漂移）。
 * 这些是「模型判定派生的用户文案」，必须在 JVM 契约测试里可断言，所以
 * 不走 Android 资源；新 UI 自有的界面文案仍走 strings.xml。
 */
object WizardCopy {

    /** 旧 getManifest 的清单缺失文案。 */
    const val MANIFEST_MISSING: String =
        "无法确认该发行版的镜像清单及首次装配内存需求；请重新选择镜像。"

    /** 旧 updateHardwareLabels 的宿主安全红区文案。 */
    fun redZoneBelowMinimum(minimumBootMb: Int): String =
        "该镜像首次装配至少需要 $minimumBootMb MB；当前硬件分配超过宿主安全边界，请调整硬件或选择较小镜像。"

    /** E-STORAGE-FULL 受控注入腿的 detail 参数（旧Activity 同款）。 */
    fun committedDetailGb(existingCommittedBytes: Long): String =
        "已有实例承诺 ${existingCommittedBytes / (1024L * 1024L * 1024L)} GB"

    /** 镜像预览块（旧 updateMirrorPreview 同款两段结构）。 */
    fun mirrorPreview(path: String, urls: List<String>): String =
        "配置目标：$path\n解析节点：\n" + urls.joinToString("\n")
}

/**
 * 官方发行版目录（旧 Activity 内嵌 `officialDistros` 的数据化迁移）。
 * 纯数据：图标沿用既有 drawable 资产（不替换图标，只引用）。
 */
object WizardDistroCatalog {

    val official: List<DistroOptionUi> = listOf(
        DistroOptionUi(
            id = "ubuntu",
            name = "Ubuntu LTS",
            tag = "通用开发 · 云原生首选 · 24.04 LTS",
            desc = "工业标准、生态最广，预设多层 APT 源与 Docker 加速",
            iconRes = io.github.nyzeep.orchestella.R.drawable.ic_distro_ubuntu,
        ),
        DistroOptionUi(
            id = "debian",
            name = "Debian Stable",
            tag = "稳如磐石 · 经典基石 · Debian 13",
            desc = "全开源坚实底座，极高稳定性与完整 GNU 工具链",
            iconRes = io.github.nyzeep.orchestella.R.drawable.ic_distro_debian,
        ),
        DistroOptionUi(
            id = "fedora",
            name = "Fedora",
            tag = "前沿技术 · RPM 生态 · Fedora 43",
            desc = "集成最新内核与 DNF 现代工具链，Red Hat 社区前沿",
            iconRes = io.github.nyzeep.orchestella.R.drawable.ic_distro_fedora,
        ),
        DistroOptionUi(
            id = "arch",
            name = "Arch Linux",
            tag = "极客首选 · 滚动更新 · pacman",
            desc = "轻量 DIY，滚动更新最新软件包与强大的社区支持",
            iconRes = io.github.nyzeep.orchestella.R.drawable.ic_distro_arch,
        ),
        DistroOptionUi(
            id = "opensuse",
            name = "openSUSE Leap",
            tag = "严谨规范 · 版本化发布 · zypper",
            desc = "版本化稳定发布，zypper 依赖解析与企业级基线",
            iconRes = io.github.nyzeep.orchestella.R.drawable.ic_distro_opensuse,
        ),
        DistroOptionUi(
            id = "almalinux",
            name = "AlmaLinux",
            tag = "企业级 · RHEL 1:1 二进制兼容 · 9",
            desc = "稳定企业环境模拟，长期支持保障与 DNF 生态",
            iconRes = io.github.nyzeep.orchestella.R.drawable.ic_distro_almalinux,
        ),
        DistroOptionUi(
            id = "rocky",
            name = "Rocky Linux",
            tag = "生产级稳定 · 企业计算 · 9.6",
            desc = "CentOS 官方替代，生产级高可靠性与 RHEL 兼容",
            iconRes = io.github.nyzeep.orchestella.R.drawable.ic_distro_rocky,
        ),
    )

    val umlFastAlpine: DistroOptionUi = DistroOptionUi(
        id = "alpine",
        name = "Alpine Linux",
        tag = "极致轻量 · UML 快速档 · 3.22.2",
        desc = "内置离线 minirootfs，4 KB 设备约 2 秒冷启，精简 CLI 环境",
        iconRes = io.github.nyzeep.orchestella.R.drawable.oe3_distro_alpinelinux,
    )

    val ubuntu2604: DistroOptionUi = DistroOptionUi(
        id = OfficialUbuntuCatalog.UBUNTU_2604_ALIAS,
        name = "Ubuntu 26.04.1 LTS",
        tag = "resolute · UML 完整档 · 官方下载或导入",
        desc = "Canonical cloudimg tar.xz，独立校验与缓存，保留 24.04。",
        iconRes = io.github.nyzeep.orchestella.R.drawable.ic_distro_ubuntu,
    )

    val all: List<DistroOptionUi> = official + umlFastAlpine

    @JvmOverloads
    fun optionsFor(
        includeAlpine: Boolean,
        includeUbuntu2604: Boolean = false,
        includeVoidQa: Boolean = false,
        includeFedora45: Boolean = false,
    ): List<DistroOptionUi> = buildList {
        addAll(official)
        if (includeAlpine) add(umlFastAlpine)
        if (includeUbuntu2604) add(ubuntu2604)
        if (includeFedora45) add(DistroOptionUi(
            id = VersionedInstall.FEDORA_45.selector(),
            name = "Fedora 45",
            tag = "DNF5 · UML 完整档 · 项目镜像",
            desc = "基于 Fedora WSL Base 的独立归档。保留 Fedora 43，未启用 SELinux。",
            iconRes = io.github.nyzeep.orchestella.R.drawable.ic_distro_fedora,
        ))
        if (includeVoidQa) add(DistroOptionUi(
            id = "void",
            name = "Void Linux (QA)",
            tag = "musl · UML 完整档 · runit",
            desc = "Void 官方 ARM64 根文件系统，使用 XBPS 签名源。仅限隔离验证。",
            iconRes = io.github.nyzeep.orchestella.R.drawable.oe3_distro_linux,
        ))
    }
}

/** Display order only; the model still serializes its original named steps. */
internal object WizardDecisionFlow {
    val steps = listOf(InstanceCreationWizardModel.CreationStep.STEP_STORAGE,
            InstanceCreationWizardModel.CreationStep.STEP_HARDWARE,
            InstanceCreationWizardModel.CreationStep.STEP_NETWORK_MIRROR,
            InstanceCreationWizardModel.CreationStep.STEP_STARTUP_TASKS)
    val labels = listOf("发行版", "策略与资源", "存储与镜像", "确认与部署")
}

enum class AvailabilityTier(val title: String) {
    Verified("✓ 推荐可用"), Compatibility("⑂ 仅兼容路径"), Missing("⚠ 缺少资源或前置条件"), Unavailable("ⓘ 不可用或未实测")
}
data class DecisionAvailability(val tier: AvailabilityTier, val reason: String) {
    companion object { fun unknown() = DecisionAvailability(AvailabilityTier.Unavailable, "尚未取得本机准入与输入核验结果。") }
}

internal fun availabilityFor(strategy: FullLinuxContract.ExecutionStrategy?, verified: Boolean,
    seed: VerificationState?, space: Boolean?, detail: String?, localOnly: Boolean = false): DecisionAvailability {
    fun answer(tier: AvailabilityTier, message: String) =
        DecisionAvailability(tier, listOfNotNull(message, detail?.takeIf { it.isNotBlank() }).joinToString(" "))
    return when {
        strategy == null || !verified -> answer(AvailabilityTier.Unavailable, "此路径尚未通过本机或当前通道验证。")
        space == false -> answer(AvailabilityTier.Missing, "请调整硬件或存储预算后重新检查。")
        seed == null || space == null -> answer(AvailabilityTier.Unavailable, "本地输入或资源尚未核实。")
        localOnly && seed != VerificationState.VERIFIED_READY -> answer(AvailabilityTier.Missing,
            "请导入匹配本版本的 ARM64 cloudimg 根文件系统归档，大小和 SHA-256 均须一致。")
        seed != VerificationState.VERIFIED_READY -> answer(AvailabilityTier.Missing,
            if (seed == VerificationState.NOT_STAGED) "尚无本地种子；可在向导检查联网，提交后下载并校验。"
            else "本地输入未通过校验；请在向导检查镜像与联网。")
        strategy == FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION ->
            answer(AvailabilityTier.Compatibility, "QEMU 软件模拟；速度可能低于原生执行。")
        strategy == FullLinuxContract.ExecutionStrategy.HARDWARE_VIRTUALIZATION ->
            answer(AvailabilityTier.Unavailable, "AVF 仅完成预检；启动时需再次核验，不代表真机签收。")
        else -> answer(AvailabilityTier.Verified, "本机准入与本地镜像校验均已通过。")
    }
}
