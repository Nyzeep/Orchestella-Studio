package io.github.nyzeep.orchestella.flutterbridge

import android.content.Context
import io.github.nyzeep.orchestella.ExecutionStrategyPresentation
import io.github.nyzeep.orchestella.GpuDeviceModelProbeOwner
import io.github.nyzeep.orchestella.R
import io.github.nyzeep.orchestella.runtime.capability.GpuCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog
import io.github.nyzeep.orchestella.runtime.engineqemu.VirglJniBridge
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog.VersionedInstall
import io.github.nyzeep.orchestella.ui.screens.wizard.HardwareBadge
import io.github.nyzeep.orchestella.ui.screens.wizard.StorageGate
import io.github.nyzeep.orchestella.ui.screens.wizard.SudoUnavailableReason
import io.github.nyzeep.orchestella.ui.screens.wizard.WizardController.AuthDialog
import io.github.nyzeep.orchestella.ui.screens.wizard.WizardController.IdentityError
import io.github.nyzeep.orchestella.ui.screens.wizard.WizardDecisionFlow
import io.github.nyzeep.orchestella.ui.screens.wizard.WizardScreenModel
import io.github.nyzeep.orchestella.ui.screens.wizard.WizardUiState
import java.util.Locale

// Explicit projection only. Never serialize the draft, URI grants, password, or receipt.
internal fun WizardScreenModel.installationSnapshot(context: Context): Map<String, Any?> =
    state.value.installationSnapshot(context, diskInputText, identityError.value, authDialog.value)

internal fun WizardUiState.installationSnapshot(
    context: Context, diskInputText: String, error: IdentityError?, auth: AuthDialog,
): Map<String, Any?> {
    val hw = hardware
    val disk = storage
    val strategy = hw.executionStrategy
    val gpu = hw.umlGpu
    val gate = disk.gate
    val diskError = when {
        gate == StorageGate.InvalidInput -> context.getString(R.string.wizard_disk_input_invalid)
        storageCheckPending -> "正在检查磁盘容量…"
        !disk.budgetKnown -> "未能读取宿主存储预算，请重新检查。"
        disk.diskSizeGb < disk.minimumDiskGb -> "所选策略的根卷至少需要 ${disk.minimumDiskGb} GiB。"
        gate is StorageGate.InsufficientSpace -> buildString {
            append(String.format(Locale.US, "需要 %.2f GiB，还差 %.2f GiB。",
                gate.requiredGb, gate.requiredGb - gate.availableGb))
            gate.error?.let {
                append(context.getString(it.headlineRes))
                append(context.getString(R.string.error_code_suffix, it.code))
                append(context.getString(it.hintRes))
            }
            if (disk.recoveryDiskGb == null) append("请清理宿主空间后重新检查。")
        }
        else -> null
    }
    val selected = strategy?.selectedStrategy
    val choice = strategy?.takeIf { it.shouldShowCard }
    val install = VersionedInstall.resolve(disk.selectedDistroId, distroVersion)
    val candidate = choice?.takeIf { ExecutionStrategy.USER_MODE_KERNEL in it.selectableStrategies }
        ?.let {
            UmlDistroCapabilityCatalog.evaluate(
                disk.selectedDistroId,
                distroVersion,
                UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
            )
        }?.takeIf { install != null || it.status() == UmlDistroCapabilityCatalog.DistroProfileStatus.QA_CANDIDATE }
    val seed = install?.seed()
    val selectedDistroChipId = install?.selector() ?: disk.selectedDistroId
    val assessment = gpu?.assessment
    val verdict = if (assessment != null && selected == ExecutionStrategy.USER_MODE_KERNEL) {
        when {
            gpu?.enabled == true && !gpu.checked -> UmlGpuCapabilityEvaluator.evaluateRuntime(assessment, false, null)
            !assessment.available() -> UmlGpuCapabilityEvaluator.evaluateRuntime(assessment, true, null)
            else -> null
        }
    } else null
    val identity = choice?.takeUnless { it.awaitingDefaultPreflight }?.let {
        ExecutionStrategyPresentation.forStrategy(it.selectedStrategy, it.kernelProfileFor(it.selectedStrategy),
            it.activeCapabilityMatrix, verdict, gpu?.takeIf { toggle -> toggle.enabled && toggle.checked }?.assessment,
        ).labelWithGraphics
    }
    return mapOf(
        "step" to WizardDecisionFlow.steps.indexOf(step),
        "labels" to WizardDecisionFlow.labels,
        "canBack" to canGoBack,
        "distro" to selectedDistroChipId,
        "name" to (disk.selectedDistro?.name ?: disk.selectedDistroId),
        "version" to distroVersion,
        "description" to disk.selectedDistro?.desc,
        "distros" to disk.distroOptions.map { listOf(it.id, it.name, it.tag) },
        "tier" to availability.tier.title,
        "reason" to availability.reason,
        "refusal" to deviceFloorRefusal,
        "strategy" to choice?.selectedStrategy?.name,
        "engine" to identity,
        "pending" to (strategy?.awaitingDefaultPreflight == true),
        "strategies" to choice?.selectableStrategies.orEmpty().map { it.name },
        "umlCandidateVersion" to candidate?.version(),
        "umlCandidateCodename" to candidate?.let {
            if (it.distroId() == "ubuntu") {
                runCatching { OfficialUbuntuCatalog.resolveCodename(it.version()) }.getOrNull()
            } else null
        },
        "umlCandidateArchiveFormat" to seed?.rootfsFileName()?.substringAfterLast(".tar.")?.let { "tar.$it" },
        "umlPublisher" to when (install) {
            VersionedInstall.RESOLUTE -> "Canonical"
            VersionedInstall.FEDORA_45 -> "Orchestella 项目"
            VersionedInstall.VOID_MUSL -> "Void Linux"
            null -> null
        },
        "firstBootHint" to when (install) {
            VersionedInstall.RESOLUTE -> "新盘首次装配实测约 6–7 分钟，复用镜像也需要装配。启动后可在工作站实例卡查看进度，请勿重复启动。"
            VersionedInstall.FEDORA_45 -> "新盘首次装配实测约 2 分钟，启动后可在工作站实例卡查看进度。未启用 SELinux，普通用户不授予 sudo。"
            VersionedInstall.VOID_MUSL -> "仅限隔离 QA。新盘默认以普通用户登录。未导入专用关机代理或校验失败时无法创建实例。XBPS 自更新需另行确认。若软件源连接或索引验签失败，无法确认是否有更新，请检查网络和系统时间后重试。"
            null -> null
        },
        "terminalUser" to if (install == null) null else if (userConsole) startup.username else "root",
        "voidAgentRequired" to voidAgentRequired,
        "umlCandidateLocalImportOnly" to false,
        "umlCandidateCacheReady" to (seed != null && localArchiveVerified),
        "umlCandidateArchiveName" to seed?.rootfsFileName(),
        "umlCandidateShaPrefix" to seed?.sha256()?.take(12),
        "strategyNotice" to choice?.notice,
        "unsupported" to choice?.takeIf {
            selected == ExecutionStrategy.USER_MODE_KERNEL && it.resolvedUmlKernelProfile == null
        }?.unsupportedUmlCapabilities?.takeIf { it.isNotEmpty() }?.joinToString("、"),
        "cpu" to hw.cpuCores,
        "cpuMax" to hw.cpuMax,
        "cpuNotice" to when {
            hw.cpuUmlNotice -> context.getString(R.string.wizard_config_vcpu_uml_notice)
            hw.cpuAvfNotice -> context.getString(R.string.wizard_config_vcpu_avf_notice)
            else -> null
        },
        "ram" to hw.ramMb,
        "ramMin" to hw.ramMinMb,
        "ramMax" to hw.ramMaxMb,
        "ramStep" to hw.ramStepMb,
        "ramEnabled" to hw.ramEnabled,
        "bootRam" to hw.minimumBootRamMb,
        "hostRam" to hw.hostAvailableRamMb,
        "safeRam" to hw.hostSafeRamMb,
        "hardwareError" to (hw.badge as? HardwareBadge.Error)?.message,
        "recoverRam" to (hw.badge != HardwareBadge.Green),
        "budget" to when (val badge = hw.badge) {
            HardwareBadge.Green -> context.getString(R.string.wizard_config_zone_green)
            HardwareBadge.Yellow -> context.getString(R.string.hardware_ram_zone_yellow)
            is HardwareBadge.Error -> badge.message
        },
        "gpu" to gpu?.checked,
        "gpuEnabled" to gpu?.enabled,
        "gpuLabel" to gpu?.label,
        "gpuNote" to (gpu?.subtitle ?: if (WizardDecisionFlow.steps.indexOf(step) == 1) qemuGpuNote(context) else null),
        "avf" to avf.badge,
        "avfSummary" to avf.summary,
        "avfDetails" to avf.details.takeIf { avf.expanded },
        "avfExpanded" to avf.expanded,
        "fallback" to avf.fallbackVisible,
        "authorize" to hw.needsAuthEntry,
        "auth" to when (auth) {
            AuthDialog.None -> null
            AuthDialog.ShizukuSteps -> listOf("guide", context.getString(R.string.wizard_title),
                context.getString(R.string.wizard_shizuku_steps))
            is AuthDialog.AdbSteps -> listOf("adb", context.getString(R.string.wizard_title),
                context.getString(R.string.wizard_adb_steps, auth.command))
            AuthDialog.AuthorizedSuccess -> listOf("result", context.getString(R.string.wizard_authorized_success_title),
                context.getString(R.string.wizard_authorized_success_msg))
            AuthDialog.VendorFailure -> listOf("result", context.getString(R.string.wizard_vendor_failure_title),
                context.getString(R.string.wizard_vendor_failure_steps))
        },
        "disk" to diskInputText,
        "diskGb" to disk.diskSizeGb,
        "available" to disk.availableGb.takeIf { disk.budgetKnown },
        "minimum" to disk.minimumDiskGb,
        "presets" to disk.presets,
        "preset" to disk.selectedPresetGb.takeUnless { gate == StorageGate.InvalidInput },
        "diskError" to diskError,
        "invalidDisk" to (gate == StorageGate.InvalidInput),
        "checkingDisk" to storageCheckPending,
        "smaller" to disk.recoveryDiskGb.takeIf { disk.budgetKnown },
        "network" to listOf(network.modeLine, network.ipLine, network.gatewayLine, network.dnsLine)
            .filter { it.isNotBlank() }.joinToString("\n"),
        "test" to network.testResult.name,
        "speed" to network.speedTestSummary,
        "mirrors" to network.mirrorOptions,
        "mirror" to network.selectedMirrorOrdinal,
        "preview" to network.mirrorPreview,
        "manager" to network.packageManagerLabel,
        "managerPath" to network.packageManagerConfigPath,
        "user" to startup.username,
        "host" to startup.hostname,
        "userError" to when (error) {
            IdentityError.Username -> context.getString(R.string.wizard_identity_username_error)
            IdentityError.RootConflict -> context.getString(R.string.wizard_identity_root_conflict)
            else -> null
        },
        "hostError" to when (error) {
            IdentityError.HostnameBlank -> context.getString(R.string.wizard_identity_hostname_blank)
            IdentityError.HostnameInvalid -> context.getString(R.string.wizard_identity_hostname_invalid)
            else -> null
        },
        "sudo" to startup.sudo,
        "sudoEnabled" to startup.sudoSupported,
        "sudoLabel" to when (install) {
            VersionedInstall.FEDORA_45 -> "Fedora 45 不为普通用户配置 sudo 权限"
            VersionedInstall.RESOLUTE -> "允许普通用户在来宾内免密使用 sudo"
            VersionedInstall.VOID_MUSL -> "允许普通用户在来宾内免密使用 sudo（默认关闭）"
            null -> context.getString(when (startup.sudoUnavailableReason) {
                SudoUnavailableReason.NONE -> R.string.wizard_identity_sudo
                SudoUnavailableReason.ARCH_SNAPSHOT -> R.string.wizard_identity_sudo_arch_unavailable
                SudoUnavailableReason.RPM_SEED -> R.string.wizard_identity_sudo_rpm_unavailable
            })
        },
        "desktop" to startup.desktopSelected,
        "desktopEnabled" to startup.desktopEnabled,
        "afterBoot" to startup.desktopAfterBoot,
        "podman" to startup.podmanSelected,
        "podmanEnabled" to startup.podmanEnabled,
        "editor" to startup.editorSelected,
        "editorEnabled" to startup.editorEnabled,
        "upgrade" to startup.autoUpdate,
        "upgradeCommand" to startup.updateCommand,
        "creating" to isCreating,
        "phase" to creation.phase.name,
        "canCancel" to creation.phase.canCancel,
        "status" to creation.statusLine,
        "progress" to creation.progressPercent,
        "eta" to creation.speedEtaLine,
        "source" to creation.mirrorLine,
        "notice" to submissionNotice,
    )
}

private fun qemuGpuNote(context: Context): String {
    val assessment = GpuCapabilityEvaluator.evaluate(
        VirglJniBridge.isAvailable(), GpuDeviceModelProbeOwner.supportedOrConservativeFalse(),
    )
    return context.getString(wizardGpuNoteRes(assessment))
}

internal fun wizardGpuNoteRes(assessment: GpuCapabilityEvaluator.Assessment): Int = when {
    assessment.available() -> R.string.wizard_gpu_note_available
    !assessment.virglNativeAvailable() -> R.string.wizard_gpu_note_unavailable
    else -> R.string.wizard_gpu_note_device_model_unsupported
}
