package io.github.nyzeep.orchestella.ui.screens.wizard

import io.github.nyzeep.orchestella.DistroCreatabilityProjection
import io.github.nyzeep.orchestella.ui.screens.common.StorageFacts
import java.util.UUID
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.StatFs
import android.widget.Toast
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.nyzeep.orchestella.AvfHostFactsProbe
import io.github.nyzeep.orchestella.BadgeCopy
import io.github.nyzeep.orchestella.BuildConfig
import io.github.nyzeep.orchestella.DistroInstanceCreator
import io.github.nyzeep.orchestella.DistroMirrorCatalog
import io.github.nyzeep.orchestella.DistroMirrorProvisioner
import io.github.nyzeep.orchestella.DistroResourceRequirements
import io.github.nyzeep.orchestella.ErrorCopy
import io.github.nyzeep.orchestella.FirstBootProvisionPipeline
import io.github.nyzeep.orchestella.GuestFeatureSelections
import io.github.nyzeep.orchestella.HostHardwareDetector
import io.github.nyzeep.orchestella.HostHardwareProfile
import io.github.nyzeep.orchestella.InstanceCreationWizardModel
import io.github.nyzeep.orchestella.PackagedAssetStreams
import io.github.nyzeep.orchestella.UmlRootfsProvisioner
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.MirrorSpeedTester
import io.github.nyzeep.orchestella.R
import io.github.nyzeep.orchestella.SettingsManager
import io.github.nyzeep.orchestella.StandaloneUmlPreflightProbe
import io.github.nyzeep.orchestella.UmlInstanceLauncher
import io.github.nyzeep.orchestella.UmlKernelAssets
import io.github.nyzeep.orchestella.UmlReleaseEvidenceCatalog
import io.github.nyzeep.orchestella.WizardAvfDiagnostics
import io.github.nyzeep.orchestella.WizardDraft
import io.github.nyzeep.orchestella.WizardDraftFields
import io.github.nyzeep.orchestella.runtime.capability.AvfAuthorizationWizardModel
import io.github.nyzeep.orchestella.runtime.capability.AvfCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.capability.DeviceCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.capability.ExecutionStrategyAdmissionEvaluator
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract
import io.github.nyzeep.orchestella.runtime.contract.StorageContract
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig
import io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry
import io.github.nyzeep.orchestella.runtime.distro.DistroManifest
import io.github.nyzeep.orchestella.runtime.distro.OfficialAlpineCatalog
import io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog
import io.github.nyzeep.orchestella.runtime.distro.OfficialVoidCatalog
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog.VersionedInstall
import io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig
import io.github.nyzeep.orchestella.runtime.network.download.DownloadProgressCallback
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URI
import java.util.Locale
import java.nio.file.Files
import java.nio.file.LinkOption
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 持有 [InstanceCreationWizardModel] 和 Android 侧探测结果，向 Flutter 提供 [WizardUiState]。
 * 通过 [saveDraft] 恢复安全配置，提交收据防止重建后重复部署。
 */
class WizardController internal constructor(
    private val context: Context,
    targetDistroId: String,
    private val callbacks: Callbacks,
    savedDraft: Map<String, String>?,
    private val receipts: WizardReceiptStore,
) : WizardScreenModel {
    constructor(context: Context, targetDistroId: String, callbacks: Callbacks, savedDraft: Map<String, String>? = null) :
        this(context, targetDistroId, callbacks, savedDraft, AndroidWizardReceipts(context))

    data class Callbacks(
        /** 安装完成后向工作站返回新实例 ID。 */
        val onCreated: (String) -> Unit,
        /** 在 Flutter 授权页面展示 Shizuku 客户端。 */
        val onShowShizukuClient: () -> Unit,
    )

    /** AVF 授权引导的对话框相位（旧 5 处平台 AlertDialog 中 4 处的去向）。 */
    sealed interface AuthDialog {
        data object None : AuthDialog
        data object ShizukuSteps : AuthDialog
        data class AdbSteps(val command: String) : AuthDialog
        data object AuthorizedSuccess : AuthDialog
        data object VendorFailure : AuthDialog
    }

    /** 创建门禁的身份校验结论（旧 editGuestUser.error / editGuestHostname.error）。 */
    enum class IdentityError { Username, HostnameBlank, HostnameInvalid, RootConflict }

    private val restoredId = savedDraft?.get(DRAFT_ID)?.let { value ->
        runCatching { UUID.fromString(value).toString() }.getOrNull()?.takeIf { it.equals(value, ignoreCase = true) }
    }
    private val untraceableDraft = savedDraft != null && restoredId == null
    private val draftId = restoredId ?: UUID.randomUUID().toString()
    private val receipt = WizardSubmissionReceipt()
    private var inputFacts = emptyMap<String, DistroCreatabilityProjection.VerificationState>()
    private var submissionNotice: String? = null
    private var activeDeployment: WizardDeployment? = null
    private val owner = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val settingsManager = SettingsManager(context)
    private val hostProfile: HostHardwareProfile = HostHardwareDetector.detect(context)
    private val deviceFloorAssessment: DeviceCapabilityEvaluator.Assessment =
        assessDeviceFloor(context, hostProfile)
    // The native selector can be opened from a QEMU distro as well as from Flutter.
    // Don't advertise Alpine there just because the compile-time opt-in was set.
    private val offerAlpine = umlFastProfileEnabled && StandaloneUmlPreflightProbe.installedProfiles(context).let {
        it.hostRestriction() == null && it.fast() &&
            StandaloneUmlPreflightProbe.allowsHostPageSize(
                StandaloneUmlPreflightProbe.detectHostPageSizeBytes().toLong(), false,
            )
    }

    // ---------------- 事实（快照状态；下载回调线程可写） ----------------

    private var lastAvailableBytes by mutableStateOf(-1L)
    private var lastCommittedBytes by mutableStateOf(0L)
    private var storageCheckPending by mutableStateOf(false)
    private var diskInputInvalid by mutableStateOf(false)
    private var networkFacts by mutableStateOf(WizardNetworkFacts())
    private var speedTestSummary by mutableStateOf<String?>(null)
    private var liveCreationPhase by mutableStateOf<CreationPhase?>(null)
    private var liveCreationStatus by mutableStateOf<CreationStatusFacts?>(null)
    private var avfFacts by mutableStateOf<WizardAvfFacts?>(null)
    private var umlPreflightFacts: ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight? = null
    private var creationPreflight: ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight? = null
    private var umlGpuCapabilityFacts: UmlGpuCapabilityEvaluator.Assessment? =
        UmlInstanceLauncher.cachedHostUmlGpuPreLaunchOrQuickReject(
            context,
            UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
        )
    private var cpuCoresEdited = false
    private var ramMegabytesEdited = false
    private var draftNotice by mutableStateOf<String?>(null)

    /** 创建门禁的身份校验结论（视图按字段渲染行内错误）。 */
    private val _identityError = mutableStateOf<IdentityError?>(null)
    override val identityError: State<IdentityError?> get() = _identityError

    /** AVF 详情折叠态（旧 avfDetailCollapse；动画由视图层 AnimatedVisibility 承担）。 */
    var avfDetailExpanded: Boolean by mutableStateOf(false)
        private set

    /**
     * 自定义磁盘输入的原文（旧 editCustomDiskGb 的文本腿）。模型只收合法值；
     * 非法输入以 gate=InvalidInput 显式关门前门，文本保留在输入框。
     */
    override var diskInputText: String by mutableStateOf("")
        private set

    private var authWizardModel: AvfAuthorizationWizardModel? = null
    private var avfReadiness: AvfCapabilityEvaluator.AvfReadiness? = null
    private var storageCheckJob: Job? = null
    private var umlPreflightJob: Job? = null

    // ---------------- 模型与投影 ----------------

    private var model: InstanceCreationWizardModel = createInitialModel(targetDistroId)

    private val _state = mutableStateOf(WizardUiState.of(model, currentFacts()))
    override val state: State<WizardUiState> = _state

    private val _authDialog = mutableStateOf<AuthDialog>(AuthDialog.None)
    override val authDialog: State<AuthDialog> = _authDialog

    init {
        WizardSubmissionReceipt.attach(draftId, owner)
        if (savedDraft != null) {
            restoreFromDraft(savedDraft)
        }
        diskInputText = savedDraft?.get(DRAFT_DISK_TEXT) ?: model.diskSizeGb.toString()
        diskInputInvalid = WizardDraftFields.diskSizeGb.parse(diskInputText)?.let { it in 2..64 } != true
        if (untraceableDraft) markSubmissionUnknown("旧草稿没有可核对的提交身份。请核对实例列表后，从发行版页重新新建。")
        else if (savedDraft != null) scope.launch {
            val saved = withContext(Dispatchers.IO) { WizardSubmissionReceipt.inspect(draftId, receipts) }
            if (receipt.token == null) when (saved) {
                ReceiptState.Unknown, ReceiptState.Pending -> markSubmissionUnknown()
                ReceiptState.Complete -> markSubmissionUnknown("原提交已完成。", confirmed = true)
                ReceiptState.Absent -> if (model.isCreating) markSubmissionUnknown()
                ReceiptState.Safe -> {
                    model.setCreating(false)
                    submissionNotice = "上次操作已在装配前结束；可修改草稿后再提交。"
                    render()
                }
            }
        }
        refreshAvfCard()
        probeNetwork()
        probeStandaloneUmlPreflight()
        revalidateStorage()
        render(suggestRam = true)
    }

    fun dispose() {
        WizardSubmissionReceipt.detach(draftId, owner)
        scope.cancel()
    }

    // ------------------------------------------------------------------
    // 渲染
    // ------------------------------------------------------------------

    // A Flutter host has no Compose recomposer. Notify it after the complete projection,
    // including background preflight and deployment updates, reaches the main thread.
    internal var onProjectionChanged: (() -> Unit)? = null

    /** 模型 + 事实 → 投影。所有命令路径的收尾都走这里。 */
    private fun render(suggestRam: Boolean = false) {
        val facts = currentFacts()
        val projected = WizardUiState.of(model, facts)
        if (suggestRam && !ramMegabytesEdited && !model.isCreating) {
            refreshRamSuggestion(resolveEffectiveManifest(model.distroId, projected.hardware.executionStrategy, model.distroVersion))
            _state.value = WizardUiState.of(model, facts)
        } else {
            _state.value = projected
        }
        onProjectionChanged?.invoke()
    }

    private fun currentFacts(): WizardFacts = WizardFacts(
        inputs = inputFacts,
        submissionNotice = submissionNotice,
        storageKnown = lastAvailableBytes >= 0 && lastCommittedBytes >= 0L,
        availableBytes = lastAvailableBytes,
        existingCommittedBytes = lastCommittedBytes,
        diskInputInvalid = diskInputInvalid,
        storageCheckPending = storageCheckPending,
        network = networkFacts.copy(speedTestSummary = speedTestSummary),
        avf = avfFacts,
        creationPhase = liveCreationPhase,
        creationStatus = liveCreationStatus,
        deviceFloor = deviceFloorAssessment,
        umlPreflight = if (model.isCreating) creationPreflight else umlPreflightFacts,
        promotionEvidence = UmlReleaseEvidenceCatalog.current(),
        isolatedQaFullProfileEnabled = isolatedQaFullProfileEnabled,
        publicFullProfileEnabled = publicFullProfileEnabled,
        umlFastProfileEnabled = offerAlpine || model.distroId == "alpine",
        distroCandidateValidationEnabled =
            StandaloneUmlPreflightProbe.isDistroValidationBuild(model.distroId, model.distroVersion),
        cpuCoresEdited = cpuCoresEdited,
        umlGpuCapability = umlGpuCapabilityFacts,
    )

    // ------------------------------------------------------------------
    // 命令：发行版与存储步
    // ------------------------------------------------------------------

    /** 旧 spinner 的 onItemSelected：发行版切换 = 重建模型 + 草稿骑乘。 */
    override fun selectDistro(distroId: String) {
        if (model.isCreating) return
        val normalized = distroId.trim().lowercase(Locale.ROOT)
        if (!isKnownWizardDistro(normalized)) return
        val manifest = baseManifestFor(normalized)
        val targetId = manifest?.id() ?: normalized
        val version = manifest?.version() ?: "latest"
        if (model.distroId == targetId && model.distroVersion == version) return
        val previous = model
        model = InstanceCreationWizardModel(
            distroId = targetId,
            distroVersion = version,
            hardwareProfile = hostProfile,
            initialStep = previous.currentStep,
        )
        // 凭据连续性：随机生成的密码不在草稿字段里（userConfig 由模型持有）。
        model.setUserConfig(previous.userConfig)
        WizardDraft.fromModel(previous).applyTo(model)
        applyInstallDefaults(model)
        if (targetId == "alpine") {
            model.selectExecutionStrategy(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL)
        }
        probeStandaloneUmlPreflight()
        revalidateStorage()
        render(suggestRam = true)
    }

    override fun selectDiskPreset(gb: Int) {
        if (model.isCreating) return
        model.selectDiskPresetGb(gb)
        diskInputText = gb.toString()
        diskInputInvalid = false
        revalidateStorage()
    }

    /**
     * 自定义容量键入（旧 TextWatcher 语义）：非法输入模型不动、门显式关闭；
     * 合法输入进模型并调度 300ms 防抖预检（检查未落时门保持关闭）。
     */
    override fun onCustomDiskInput(raw: String) {
        if (model.isCreating) return
        diskInputText = raw
        val gb = WizardDraftFields.diskSizeGb.parse(raw)?.takeIf { it in 2..64 }
        if (gb != null) {
            diskInputInvalid = false
            model.setCustomDiskSizeGb(gb)
            scheduleDebouncedStorageValidation()
        } else {
            diskInputInvalid = true
            storageCheckPending = false
        }
        render()
    }

    // ------------------------------------------------------------------
    // 命令：网络步
    // ------------------------------------------------------------------

    override fun selectMirror(ordinal: Int) {
        if (model.isCreating) return
        val sources = DistroMirrorProvisioner.MirrorSource.values()
        if (ordinal !in sources.indices) return
        model.selectMirror(sources[ordinal])
        render()
    }

    /** 旧 btnWizardSpeedTest：并发测速 → 最优节点回填 MULTI_TIER。 */
    override fun runMirrorSpeedTest() {
        if (model.isCreating) return
        speedTestSummary = "正在对主流云镜像源进行并发测速..."
        networkFacts = networkFacts.copy(testResult = NetworkTestResult.Testing)
        render()
        scope.launch {
            val fastest: Pair<String, Long?>? = withContext(Dispatchers.IO) {
                val candidates = MirrorSpeedTester.defaultSystemCandidates()
                if (candidates.isNotEmpty()) {
                    val results = MirrorSpeedTester.probeAll(candidates, 3000)
                    val winner = MirrorSpeedTester.selectFastest(results, candidates.first())
                    if (winner != null) {
                        val winnerResult = results.firstOrNull { it.candidate() == winner && it.isSuccess }
                        winnerResult?.let { winner.name() to it.latencyMs() }
                    } else {
                        null
                    }
                } else {
                    null
                }
            }
            if (fastest != null) {
                val latency = fastest.second?.let { " (${it}ms)" } ?: ""
                speedTestSummary = "测速完成！最优推荐节点：${fastest.first}$latency\n已优先锁定多层级容灾回退架构。"
                model.selectMirror(DistroMirrorProvisioner.MirrorSource.MULTI_TIER)
            } else {
                speedTestSummary = "未测得可用镜像；保留当前选择。请联网后重试。"
            }
            networkFacts = networkFacts.copy(testResult = NetworkTestResult.Idle)
            render()
        }
    }

    /** 旧 btnTestNetwork：系统声明连通性自检（后台）。 */
    override fun testNetworkConnectivity() {
        networkFacts = networkFacts.copy(testResult = NetworkTestResult.Testing)
        render()
        scope.launch {
            val ok = withContext(Dispatchers.IO) { systemReportsValidatedInternet() }
            networkFacts = networkFacts.copy(testResult = if (ok) NetworkTestResult.Ok else NetworkTestResult.Failed)
            render()
        }
    }

    // ------------------------------------------------------------------
    // 命令：硬件步
    // ------------------------------------------------------------------

    override fun onCpuCoresChange(cores: Int) {
        if (model.isCreating) return
        cpuCoresEdited = true
        model.updateCpuCores(cores)
        render()
    }

    override fun onRamMbChange(mb: Int) {
        if (model.isCreating) return
        ramMegabytesEdited = true
        model.updateRamMegabytes(mb)
        render()
    }

    override fun selectExecutionStrategy(strategy: FullLinuxContract.ExecutionStrategy?) {
        if (model.isCreating) return
        val selectable = state.value.hardware.executionStrategy?.selectableStrategies.orEmpty()
        if (strategy != null && strategy !in selectable) return
        model.selectExecutionStrategy(strategy)
        render(suggestRam = true)
    }

    override fun onUmlGpuAccelerationChange(enabled: Boolean) {
        if (model.isCreating) return
        if (state.value.hardware.umlGpu?.enabled != true) return
        model.setUmlGpuAccelerationEnabled(enabled)
        render()
    }

    override fun toggleAvfDetails() {
        avfDetailExpanded = !avfDetailExpanded
        render()
    }

    // ------------------------------------------------------------------
    // 命令：启动任务步
    // ------------------------------------------------------------------

    override fun onIdentityChange(username: String, hostname: String) {
        if (model.isCreating) return
        model.updateGuestIdentityDraft(username, hostname, model.guestSudoDraft)
        render()
    }

    override fun onSudoChange(enabled: Boolean) {
        if (model.isCreating || !state.value.startup.sudoSupported) return
        model.updateGuestIdentityDraft(model.guestUsernameDraft, model.guestHostnameDraft, enabled)
        render()
    }

    override fun onOptionalProfileChange(desktop: Boolean, podman: Boolean, editor: Boolean) {
        if (model.isCreating) return
        model.setOptionalProfiles(desktop, podman, editor)
        render(suggestRam = true)
    }

    override fun onAutoUpdateChange(enabled: Boolean) {
        if (model.isCreating || VersionedInstall.resolve(model.distroId, model.distroVersion) != null) return
        model.setAutoUpdateOnFirstBoot(enabled)
        render()
    }

    // ------------------------------------------------------------------
    // 命令：步进与创建
    // ------------------------------------------------------------------

    /** 上一步（底部操作条；返回键的逐级回退同路）。 */
    override fun goBack() {
        if (!model.canGoBack()) return
        WizardDecisionFlow.steps.getOrNull(WizardDecisionFlow.steps.indexOf(model.currentStep) - 1)?.let {
            model.goToStep(it)
            onStepChanged()
        }
    }

    override fun recoverRam() {
        if (model.isCreating) return
        ramMegabytesEdited = false
        val manifest = manifest() ?: return
        val budget = hostProfile.rawRecommendedRamMb().coerceIn(0, VmHardwareConfig.MAX_RAM_MEGABYTES)
        val suggested = DistroResourceRequirements.suggestedWizardRamMb(manifest.sizeBytes(), 0, budget)
        if (suggested <= VmHardwareConfig.MAX_RAM_MEGABYTES) model.updateRamMegabytes(suggested)
        render()
    }

    /**
     * 下一步。存储步先落账发行版切换（旧 btnStep1Next 的双跳语义）；
     * 硬件步先验安全门（旧 btnStep3Next）。
     */
    override fun goNext() {
        if (!model.canGoNext()) return
        when (model.currentStep) {
            // The selector already committed both fields. Re-selecting by the
            // canonical ID alone would silently replace resolute with noble.
            InstanceCreationWizardModel.CreationStep.STEP_STORAGE -> Unit
            InstanceCreationWizardModel.CreationStep.STEP_HARDWARE -> {
                val hardwareError = hardwareValidationMessage()
                if (hardwareError != null) {
                    toast(hardwareError)
                    return
                }
            }
            else -> Unit
        }
        if (model.canGoNext()) {
            if (model.currentStep == InstanceCreationWizardModel.CreationStep.STEP_NETWORK_MIRROR &&
                (state.value.storage.gate != StorageGate.Ready || storageCheckPending ||
                    !state.value.storage.budgetKnown || state.value.storage.diskSizeGb < state.value.storage.minimumDiskGb)) return
            model.goToStep(WizardDecisionFlow.steps[WizardDecisionFlow.steps.indexOf(model.currentStep) + 1])
            onStepChanged()
        }
    }

    /** 跳转到硬件步（创建门禁发现硬件错误时的旧 goToStep 语义）。 */
    fun jumpToHardwareStep() {
        model.goToStep(InstanceCreationWizardModel.CreationStep.STEP_HARDWARE)
        onStepChanged()
    }

    private fun onStepChanged() {
        if (model.currentStep == InstanceCreationWizardModel.CreationStep.STEP_NETWORK_MIRROR) {
            revalidateStorage()
        }
        render()
    }

    /**
     * 创建入口（旧 startDownloadAndInitialize 1:1）：身份校验 → 可选功能与
     * root 冲突 → 硬件门 → 最终存储门（含已承诺占用）→ tryBeginCreation →
     * 后台下载与装配。
     */
    override fun cancelPreparation() {
        val attempt = activeDeployment ?: return
        if (!model.isCreating || !attempt.requestStop()) return
        liveCreationPhase = CreationPhase.Stopping
        liveCreationStatus = CreationStatusFacts(statusLine = "正在停止部署，完成后将返回当前配置。")
        render()
        scope.launch(Dispatchers.IO) { runCatching { attempt.disconnect() } }
    }

    override fun leaveUnknown() {
        if (state.value.creation.phase !in setOf(CreationPhase.KeptRunning, CreationPhase.Ready)) return
        // The shell reuses a creating controller. Explicit exit detaches this draft;
        // its durable receipt still prevents replay of an older Bundle.
        model.setCreating(false)
        render()
    }

    override fun startCreation() = startCreation(localRootfs = null)

    override fun onLocalRootfsPicked(uri: Uri?) {
        if (uri != null) startCreation(localRootfs = uri)
    }

    private fun startCreation(localRootfs: Uri?) {
        if (untraceableDraft) { markSubmissionUnknown("旧草稿身份不明，请核对后另行新建。"); return }
        if (model.isCreating || model.currentStep != InstanceCreationWizardModel.CreationStep.STEP_STARTUP_TASKS) return
        state.value.hardware.executionStrategy?.takeIf { it.awaitingDefaultPreflight }?.let {
            toast(it.notice)
            return
        }
        if (!deviceFloorAssessment.canCreateFullLinuxInstance() || state.value.deviceFloorRefusal != null) {
            toast(
                state.value.deviceFloorRefusal
                    ?: deviceFloorAssessment.refusalReason()
                    ?: context.getString(R.string.error_device_floor_unsupported),
            )
            return
        }
        val username = model.guestUsernameDraft.trim()
        val hostname = model.guestHostnameDraft.trim()
        if (!InstanceUserConfig.isValidUsername(username)) {
            _identityError.value = IdentityError.Username
            render()
            return
        }
        if (hostname.isBlank()) {
            _identityError.value = IdentityError.HostnameBlank
            render()
            return
        }
        val userConfig = try {
            InstanceUserConfig(username, model.userConfig.password(), state.value.startup.sudo, hostname)
        } catch (invalid: IllegalArgumentException) {
            _identityError.value = IdentityError.HostnameInvalid
            render()
            return
        }
        if ((model.desktopSelected || model.podmanSelected || model.editorSelected) &&
            userConfig.username() == "root"
        ) {
            _identityError.value = IdentityError.RootConflict
            render()
            return
        }
        model.setUserConfig(userConfig)
        _identityError.value = null

        val hardwareError = hardwareValidationMessage()
        if (hardwareError != null) {
            jumpToHardwareStep()
            toast(hardwareError)
            return
        }
        val manifest = manifest()
        if (manifest == null) {
            toast(WizardCopy.MANIFEST_MISSING)
            return
        }
        val hardwareUi = state.value.hardware
        val strategyUi = hardwareUi.executionStrategy
        val umlSelected = strategyUi?.selectedStrategy ==
            FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL
        val install = VersionedInstall.resolve(manifest.id(), manifest.version())
        if (install != null && (!StandaloneUmlPreflightProbe.offers(install) ||
                !umlSelected || strategyUi?.umlSelectable != true ||
                strategyUi.resolvedUmlKernelProfile != UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64 ||
                umlPreflightFacts?.hostPageSizeBytes() != 4096)
        ) {
            toast("此镜像仅支持通过预检的 4 KB 真机和 UML 完整档。")
            return
        }
        val umlRootMinimum = if (umlSelected) {
            WizardUmlRootVolumePolicy.minimumBytes(manifest.id(), manifest.version())
        } else {
            null
        }
        // 容量受限的 UML 种子装配时直接读取已校验的暂存文件。
        val stagedUml = umlSelected && WizardUmlRootVolumePolicy.defaultBytes(manifest.id(), manifest.version()) != null
        if (umlRootMinimum != null && model.requestedDiskBytes < umlRootMinimum) {
            model.goToStep(InstanceCreationWizardModel.CreationStep.STEP_NETWORK_MIRROR)
            render()
            toast(
                context.getString(
                    when {
                        manifest.id() == "arch" -> R.string.wizard_disk_min_arch_uml
                        OfficialUbuntuCatalog.isUbuntu2604(manifest.id(), manifest.version()) ->
                            R.string.wizard_disk_min_ubuntu2604_uml
                        else -> R.string.wizard_disk_min_rpm_uml
                    },
                ),
            )
            return
        }
        revalidateStorage()
        if (!state.value.storage.budgetKnown || state.value.storage.gate != StorageGate.Ready) {
            model.goToStep(InstanceCreationWizardModel.CreationStep.STEP_NETWORK_MIRROR)
            render()
            return
        }
        val availableBytes = lastAvailableBytes
        val existingCommittedBytes = lastCommittedBytes
        val requiredBytes = model.requestedDiskBytes + manifest.sizeBytes() +
            128L * 1024L * 1024L + existingCommittedBytes
        if (availableBytes < requiredBytes) {
            model.goToStep(InstanceCreationWizardModel.CreationStep.STEP_NETWORK_MIRROR)
            revalidateStorage()
            if (existingCommittedBytes > 0L) {
                val detail = ErrorCopy.detailMessage(
                    context,
                    InstanceCreationWizardModel.storagePreflightRejection(
                        WizardCopy.committedDetailGb(existingCommittedBytes),
                    ),
                )
                toast("$detail ${context.getString(R.string.create_storage_low)}")
            } else {
                toast(R.string.create_storage_low)
            }
            return
        }
        if (!receipt.tryAcquire(draftId) || !model.tryBeginCreation()) return
        val attempt = WizardDeployment { committing ->
            scope.launch {
                if (activeDeployment !== committing || liveCreationPhase != CreationPhase.Provisioning) return@launch
                liveCreationPhase = CreationPhase.Finalizing
                liveCreationStatus = CreationStatusFacts(statusLine = "正在写入实例，请等待完成。此时不能停止部署。")
                render()
            }
        }
        activeDeployment = attempt
        submissionNotice = null
        creationPreflight = umlPreflightFacts
        val creationHardware = model.hardwareConfig.withCpuCores(hardwareUi.cpuCores)
        liveCreationPhase = CreationPhase.CheckingInput
        liveCreationStatus = CreationStatusFacts(
            statusLine = context.getString(R.string.wizard_checking_cached_input),
            progressPercent = null,
            speedEtaLine = null,
            mirrorLine = null,
        )
        render()
        launchCreationPipeline(manifest, strategyUi, creationHardware, stagedUml, attempt, localRootfs)
    }

    private fun launchCreationPipeline(
        manifest: DistroManifest,
        strategyUi: ExecutionStrategyUi?,
        creationHardware: VmHardwareConfig,
        stagedUml: Boolean,
        attempt: WizardDeployment,
        localRootfs: Uri?,
    ) {
        val selectedProfiles = buildSet {
            if (model.desktopSelected) add("desktop-labwc")
            if (model.podmanSelected) add("podman")
            if (model.editorSelected) add("code-server")
        }
        scope.launch {
            var acquired = false
            try {
                if (!reserveBeforeDeployment()) return@launch
                acquired = true
                attempt.checkpoint()
                val targetPath = context.filesDir.toPath().resolve("distro-inputs")
                    .resolve(manifest.rootfsFileName())
                val alreadyStagedVerified = localRootfs == null && withContext(Dispatchers.IO) {
                    Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS) &&
                        Files.size(targetPath) == manifest.sizeBytes() &&
                        UmlKernelAssets.sha256Hex(targetPath.toFile(), attempt::checkpoint)
                            .equals(manifest.sha256(), ignoreCase = true)
                }
                val bundledAlpineStaged = localRootfs == null && !alreadyStagedVerified &&
                    manifest.id() == "alpine" && withContext(Dispatchers.IO) {
                        val hasBundled = PackagedAssetStreams.openResource(context, manifest.rootfsFileName())
                            ?.use { true } == true
                        if (hasBundled) {
                            WizardRootfsImport.stage(manifest, targetPath, attempt::checkpoint) {
                                PackagedAssetStreams.openResource(context, manifest.rootfsFileName())
                                    ?: throw java.io.FileNotFoundException("Bundled Alpine minirootfs unavailable")
                            }
                            true
                        } else {
                            false
                        }
                    }
                attempt.checkpoint()
                if (localRootfs != null) {
                    liveCreationStatus = CreationStatusFacts(
                        statusLine = context.getString(R.string.wizard_checking_local_rootfs),
                    )
                    render()
                    withContext(Dispatchers.IO) {
                        WizardRootfsImport.stage(manifest, targetPath, attempt::checkpoint) {
                            context.contentResolver.openInputStream(localRootfs)
                                ?: throw java.io.FileNotFoundException("Selected rootfs is no longer available")
                        }
                    }
                } else if (!alreadyStagedVerified && !bundledAlpineStaged) {
                    liveCreationPhase = CreationPhase.Fetching
                    liveCreationStatus = CreationStatusFacts(
                        statusLine = context.getString(
                            R.string.wizard_download_status_fetching,
                            manifest.id().replaceFirstChar { it.uppercase() },
                        ),
                        progressPercent = null,
                        speedEtaLine = context.getString(R.string.wizard_download_connecting),
                        mirrorLine = context.getString(R.string.wizard_download_mirror_pending),
                    )
                    render()
                    val mirrors = DistroMirrorCatalog.mirrorsFor(manifest)
                    // 先排序后拉第一字节：目录是 CN-first，VPN 用户不该陪死节点耗时间。
                    val ranked = if (mirrors.size == 1) mirrors else attempt.rankMirrors(mirrors)
                    attempt.checkpoint()
                    liveCreationStatus = liveCreationStatus?.copy(
                        speedEtaLine = context.getString(R.string.wizard_download_probing, mirrors.size),
                        mirrorLine = context.getString(
                            R.string.wizard_download_mirror_info,
                            ranked.firstOrNull()?.let(::mirrorHost) ?: "--",
                        ),
                    )
                    render()
                    withContext(Dispatchers.IO) {
                        attempt.download(
                            ranked, targetPath, manifest.sha256(), progressCallback(attempt),
                            expectedSize = manifest.sizeBytes(), publisherUrl = manifest.source().toString(),
                        )
                    }
                }
                attempt.checkpoint()
                liveCreationPhase = CreationPhase.Provisioning
                liveCreationStatus = CreationStatusFacts(
                    statusLine = context.getString(R.string.wizard_provisioning_info),
                    progressPercent = null,
                    speedEtaLine = if (alreadyStagedVerified || bundledAlpineStaged) {
                        context.getString(R.string.wizard_uses_verified_cache)
                    } else null,
                    mirrorLine = null,
                )
                render()
                val created = withContext(Dispatchers.IO) {
                    provisionInstance(manifest, targetPath, selectedProfiles, strategyUi, creationHardware, stagedUml, attempt)
                }
                if (!settingsManager.isOnboardingCompleted()) {
                    settingsManager.setOnboardingCompleted(true)
                }
                finishKnownDeployment(created.id())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!attempt.stopping) android.util.Log.e("Orchestella", "Wizard initialization failed", failure)
                if (attempt.committing || !acquired) {
                    markSubmissionUnknown(ErrorCopy.detailMessage(context, failure))
                    return@launch
                }
                // The IO worker has unwound. Only a durable SAFE write allows this draft to retry.
                if (!releaseBeforeMutation()) return@launch
                receipt.release()
                model.setCreating(false)
                if (attempt.stopping) {
                    liveCreationPhase = null
                    liveCreationStatus = null
                    submissionNotice = "已停止部署，未创建实例。配置已保留。"
                    render()
                    return@launch
                }
                liveCreationPhase = CreationPhase.Failed
                val detail = if (failure is WizardRootfsImport.IncompatibleArchive) {
                    "所选镜像与 ${manifest.id()} ${manifest.version()} 不匹配。请选择 ${manifest.rootfsFileName()}，" +
                        "SHA-256 应以 ${manifest.sha256().take(12)} 开头。原缓存未替换。"
                } else ErrorCopy.detailMessage(context, failure)
                liveCreationStatus = CreationStatusFacts(
                    statusLine = context.getString(R.string.wizard_init_failed_human, detail),
                    progressPercent = null,
                    speedEtaLine = context.getString(ErrorCopy.resolve(failure).hintRes),
                    mirrorLine = null,
                )
                toast(context.getString(R.string.wizard_init_failed_human, detail))
                render()
            } finally {
                if (activeDeployment === attempt) activeDeployment = null
            }
        }
    }

    internal suspend fun reserveBeforeDeployment(): Boolean {
        val claim = if (untraceableDraft) ClaimResult.Unknown else
            withContext(Dispatchers.IO) { WizardSubmissionReceipt.reserve(draftId, receipts) }
        if (claim == ClaimResult.Acquired) return true
        if (claim == ClaimResult.Complete) markSubmissionUnknown("原提交已完成。", confirmed = true)
        else markSubmissionUnknown("未能取得唯一提交收据，没有启动新的部署。")
        return false
    }

    /** A failed SAFE write must never reopen this draft. */
    internal suspend fun releaseBeforeMutation(): Boolean {
        val released = withContext(Dispatchers.IO) { WizardSubmissionReceipt.finish(draftId, receipts, "safe") }
        if (!released) markSubmissionUnknown("无法持久化安全重试收据。")
        return released
    }

    /** Called only after the existing provisioning pipeline actually returned success. */
    internal suspend fun finishKnownDeployment(createdId: String) {
        val recorded = withContext(Dispatchers.IO) { WizardSubmissionReceipt.finish(draftId, receipts, "complete") }
        if (!recorded) {
            markSubmissionUnknown("本次装配已完成，但完成收据未能持久化。", confirmed = true)
            return
        }
        markSubmissionUnknown("原提交已完成。", confirmed = true)
        if (WizardSubmissionReceipt.isOwner(draftId, owner)) {
            toast(context.getString(R.string.wizard_created_toast))
            callbacks.onCreated(createdId)
        }
    }

    private fun markSubmissionUnknown(detail: String? = null, confirmed: Boolean = false) {
        if (!model.isCreating) model.goToStep(InstanceCreationWizardModel.CreationStep.STEP_STARTUP_TASKS)
        model.setCreating(true)
        liveCreationPhase = if (confirmed) CreationPhase.Ready else CreationPhase.KeptRunning
        liveCreationStatus = CreationStatusFacts(statusLine = listOfNotNull(detail,
            if (confirmed) "未重新提交，请到实例列表查看。" else "无法确认上次提交是否完成，未重新提交。请返回实例列表核对。").joinToString(" "))
        render()
    }

    private fun progressCallback(attempt: WizardDeployment): DownloadProgressCallback = object : DownloadProgressCallback {
        // A late network callback must not overwrite Stopping/Finalizing or a new attempt.
        private fun update(change: (CreationStatusFacts) -> CreationStatusFacts) {
            scope.launch {
                if (activeDeployment !== attempt || liveCreationPhase != CreationPhase.Fetching) return@launch
                liveCreationStatus = liveCreationStatus?.let(change)
                render()
            }
        }
        override fun onProgress(
            downloadedBytes: Long,
            totalBytes: Long,
            speedMBps: Double,
            etaSeconds: Long,
            currentMirror: String,
        ) {
            val percent = if (totalBytes > 0) ((downloadedBytes * 100) / totalBytes).toInt() else null
            val downloadedStr = String.format(Locale.US, "%.1f MB", downloadedBytes.toDouble() / (1024.0 * 1024.0))
            val totalStr = if (totalBytes > 0) {
                String.format(Locale.US, "%.1f MB", totalBytes.toDouble() / (1024.0 * 1024.0))
            } else {
                "--"
            }
            val etaStr = if (etaSeconds >= 0) "${etaSeconds}s" else "--"
            val hostName = mirrorHost(currentMirror)
            update { it.copy(
                progressPercent = percent,
                speedEtaLine = context.getString(
                    R.string.wizard_download_speed_info, speedMBps, downloadedStr, totalStr, etaStr,
                ),
                mirrorLine = context.getString(R.string.wizard_download_mirror_info, hostName),
            ) }
        }

        override fun onRetry(currentMirror: String, attempt: Int, backoffMillis: Long, error: Throwable) {
            update { it.copy(
                speedEtaLine = context.getString(
                    R.string.wizard_download_retry_info, mirrorHost(currentMirror), attempt,
                ),
            ) }
        }

        override fun onMirrorFailover(failedMirror: String, nextMirror: String?, error: Throwable) {
            val nextHost = nextMirror?.let { mirrorHost(it) } ?: "无"
            update { it.copy(
                speedEtaLine = context.getString(R.string.wizard_download_failover_info, nextHost),
            ) }
        }
    }

    private fun mirrorHost(mirror: String): String = try {
        URI(mirror).host ?: mirror
    } catch (_: Exception) {
        mirror
    }

    /** 下载完成后的装配腿：实例元数据 + 功能档案 + 镜像/首启脚本注入。 */
    private fun provisionInstance(
        manifest: DistroManifest,
        targetPath: java.nio.file.Path,
        selectedProfiles: Set<String>,
        strategyUi: ExecutionStrategyUi?,
        creationHardware: VmHardwareConfig,
        stagedUml: Boolean,
        attempt: WizardDeployment,
    ): InstanceLifecycle.Instance {
        val instancesDir = context.filesDir.toPath().resolve("instances")
        val instanceStore = InstanceLifecycle.FileStore(instancesDir)
        val lifecycleController = InstanceLifecycle.Controller(instanceStore, Clock.systemUTC())
        val creator = DistroInstanceCreator(
            manifest,
            lifecycleController,
            context.filesDir.toPath(),
            model.requestedDiskBytes,
            StorageContract.DefaultStorageSpaceChecker(),
            attempt,
        )
        val executionIdentity = strategyUi?.creationExecutionIdentity
        val effectiveHardware = if (
            executionIdentity?.strategy()?.strategy() == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL
        ) {
            VmHardwareConfig.builder()
                .cpuCores(creationHardware.cpuCores())
                .ramMegabytes(creationHardware.ramMegabytes())
                .diskCapacityBytes(creationHardware.diskCapacityBytes())
                .gpuAccelerationEnabled(state.value.hardware.umlGpu?.checked == true)
                .extraKernelArguments(creationHardware.extraKernelArguments())
                .build()
        } else {
            creationHardware
        }
        val kernelProfileId = strategyUi?.kernelProfileFor(strategyUi.selectedStrategy)
        // The wizard has already staged every UML archive in distro-inputs. Recheck its
        // length and digest in place rather than rewriting the same 50–90 MB seed.
        val createdInstance = if (
            executionIdentity?.strategy()?.strategy() == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL
        ) {
            creator.createFromStagedArchive(
                effectiveHardware,
                model.userConfig,
                deviceFloorAssessment,
                executionIdentity,
                kernelProfileId,
            )
        } else {
            Files.newInputStream(targetPath).use { input ->
                creator.create(
                    input,
                    manifest.sizeBytes(),
                    effectiveHardware,
                    model.userConfig,
                    deviceFloorAssessment,
                    executionIdentity,
                    kernelProfileId,
                )
            }
        }
        GuestFeatureSelections.save(context, createdInstance.id(), selectedProfiles)
        if (stagedUml && !OfficialUbuntuCatalog.isUbuntu2604(manifest.id(), manifest.version())) return createdInstance
        val payload = FirstBootProvisionPipeline.create(
            model.distroId,
            manifest.version(),
            model.selectedMirror,
            model.autoUpdateOnFirstBoot,
        )
        if (payload.hasMirrorConfig()) {
            Files.write(
                instancesDir.resolve("${createdInstance.id()}.mirror"),
                payload.mirrorConfigFileContent(),
            )
        }
        if (payload.hasFirstBootScript()) {
            Files.write(
                instancesDir.resolve("${createdInstance.id()}.firstboot"),
                payload.firstBootScript(),
            )
        }
        return createdInstance
    }

    // ------------------------------------------------------------------
    // AVF 授权引导（旧 4 处对话框的状态机）
    // ------------------------------------------------------------------

    /** 硬件步「获取授权指引」入口（旧 showAvfAuthorizationWizard）。 */
    override fun openAvfAuthorization() {
        refreshAvfCard()
        val readiness = avfReadiness ?: return
        val wizard = AvfAuthorizationWizardModel.fromAssessment(readiness)
        if (!wizard.canStart()) return
        authWizardModel = wizard.start()
        _authDialog.value = AuthDialog.ShizukuSteps
    }

    override fun authUseShizukuClient() {
        callbacks.onShowShizukuClient()
    }

    override fun authChooseAdbFallback() {
        authWizardModel = authWizardModel?.chooseAdbFallback()
        _authDialog.value = AuthDialog.AdbSteps(adbCommand())
    }

    override fun authBackToShizuku() {
        authWizardModel = authWizardModel?.backToShizuku()
        _authDialog.value = AuthDialog.ShizukuSteps
    }

    override fun authCopyCommand() {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(
            ClipData.newPlainText(context.getString(R.string.wizard_copy_command), adbCommand()),
        )
        toast(R.string.wizard_command_copied)
    }

    override fun authDone() {
        recheckAuthorization()
    }

    override fun dismissAuthDialog() {
        _authDialog.value = AuthDialog.None
    }

    /** 旧 recheckAuthorization：同一次探测刷新卡与授权入口，成功/失败各自弹确认。 */
    private fun recheckAuthorization() {
        val facts = AvfHostFactsProbe.probe(context)
        val granted = facts.hasBothVirtualMachinePermissions()
        authWizardModel = authWizardModel?.confirmAuthorized(
            facts.manageVirtualMachinePermission(),
            facts.useCustomVirtualMachinePermission(),
        )
        refreshAvfCard(facts)
        render()
        _authDialog.value = if (granted) AuthDialog.AuthorizedSuccess else AuthDialog.VendorFailure
    }

    private fun adbCommand(): String = AvfAuthorizationWizardModel.adbGrantCommand(context.packageName)

    // ------------------------------------------------------------------
    // 事实采集
    // ------------------------------------------------------------------

    /**
     * T4③ 预检补强：已存在实例承诺的虚拟磁盘容量（稀疏盘可长到标称值）。
     * 读取失败不阻断创建流程——退回不计入，最终创建门禁兜底。
     */
    private fun existingCommittedCapacityBytes(): Long = try {
        val instancesDir = context.filesDir.toPath().resolve("instances")
        val store = InstanceLifecycle.FileStore(instancesDir)
        InstanceCreationWizardModel.committedCapacityBytes(
            store.list().map { instance -> instance.hardwareConfig()?.diskCapacityBytes() ?: 0L },
        )
    } catch (_: Exception) {
        -1L // Unknown for display, never verified. The legacy creation budget still clamps at zero.
    }

    /** 同步预检（预设点击 / 步骤重入）。 */
    override fun revalidateStorage() {
        lastAvailableBytes = hostStorage(context)?.freeBytes ?: -1L
        lastCommittedBytes = existingCommittedCapacityBytes()
        render()
    }

    /**
     * 键入路径的 300ms 防抖预检（旧 scheduleDebouncedStorageValidation）：
     * 每串键入只做一次 StatFs + 实例目录扫描；检查未落时门保持关闭——
     * 未经验证的请求还不是已证明的请求。
     */
    private fun scheduleDebouncedStorageValidation() {
        storageCheckJob?.cancel()
        storageCheckPending = true
        render()
        storageCheckJob = scope.launch {
            delay(STORAGE_CHECK_DEBOUNCE_MS)
            val available = withContext(Dispatchers.IO) { hostStorage(context)?.freeBytes ?: -1L }
            val committed = withContext(Dispatchers.IO) { existingCommittedCapacityBytes() }
            lastAvailableBytes = available
            lastCommittedBytes = committed
            storageCheckPending = false
            render()
        }
    }

    private var agentImport: Job? = null

    fun onVoidAgentPicked(uri: Uri?) {
        if (uri == null || model.isCreating || model.distroId != "void" ||
            !StandaloneUmlPreflightProbe.offers(VersionedInstall.VOID_MUSL) || agentImport?.isActive == true
        ) return
        agentImport = scope.launch {
            // Process recreation can deliver the SAF result before the restored preflight finishes.
            umlPreflightJob?.join()
            if (model.isCreating || !state.value.voidAgentRequired) return@launch
            try {
                withContext(Dispatchers.IO) {
                    val path = context.filesDir.toPath().resolve("distro-inputs").resolve(OfficialVoidCatalog.AGENT)
                    WizardRootfsImport.stageVoidAgent(path, { ensureActive() }) {
                        context.contentResolver.openInputStream(uri) ?: throw java.io.FileNotFoundException()
                    }
                }
                if (model.distroId == "void" && !model.isCreating) {
                    probeStandaloneUmlPreflight()
                    render()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                toast("代理读取或校验失败。请选择 ${OfficialVoidCatalog.AGENT}，原缓存未替换。")
            }
        }
    }

    /** Probe the selected UML profile independently from the companion compiler. */
    private fun probeStandaloneUmlPreflight() {
        umlPreflightJob?.cancel()
        umlPreflightFacts = null
        val id = model.distroId
        val version = model.distroVersion
        val target = fullProfileProbeDistro(id, version)
        inputFacts = emptyMap()
        umlPreflightJob = scope.launch {
            val (preflight, gpuAssessment) = withContext(Dispatchers.IO) {
                Pair(
                    probeStandaloneUml(context, target),
                    UmlInstanceLauncher.evaluateHostUmlGpuPreLaunch(
                        context,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                    ),
                )
            }
            inputFacts = withContext(Dispatchers.IO) { inspectInputs(context, id, version) }
            umlPreflightFacts = preflight
            umlGpuCapabilityFacts = gpuAssessment
            render(suggestRam = true)
        }
    }

    /** 旧 bindStep2Network：连接方式 / IP / 网关 / DNS 探测（启动时一次）。 */
    private fun probeNetwork() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        var isWifi = false
        var isCellular = false
        var isVpn = false
        var isEthernet = false
        var isConnected = false
        var dnsList = "未提供"
        var gateway = "未提供"
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val net = cm?.activeNetwork
                val caps = cm?.getNetworkCapabilities(net)
                isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                isCellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
                isVpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                isEthernet = caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
                isConnected = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
                val linkProps = net?.let { cm.getLinkProperties(it) }
                if (linkProps != null) {
                    val detectedDns = linkProps.dnsServers.mapNotNull { it.hostAddress }.joinToString(", ")
                    if (detectedDns.isNotBlank()) dnsList = detectedDns
                    val detectedGw = linkProps.routes.asSequence()
                        .filter { it.isDefaultRoute }
                        .mapNotNull { it.gateway?.takeUnless { address -> address.isAnyLocalAddress }?.hostAddress }
                        .firstOrNull()
                    if (!detectedGw.isNullOrBlank()) gateway = detectedGw
                }
            } else {
                @Suppress("DEPRECATION")
                val info = cm?.activeNetworkInfo
                isWifi = info?.type == ConnectivityManager.TYPE_WIFI
                isCellular = info?.type == ConnectivityManager.TYPE_MOBILE
                isConnected = info?.isConnected == true
            }
        } catch (_: Exception) {
            // 网络状态权限受限时的防御回退；显式连通性测试给出用户可见结论。
        }
        val mode = when {
            isVpn -> "VPN (当前默认网络)"
            isWifi -> "Wi-Fi (无线局域网)"
            isCellular -> "移动蜂窝网络"
            isEthernet -> "以太网"
            isConnected -> "其他网络 (系统声明可访问互联网)"
            else -> "离线或无法读取网络状态"
        }
        networkFacts = WizardNetworkFacts(
            modeLine = context.getString(R.string.wizard_net_mode, mode),
            ipLine = context.getString(R.string.wizard_net_ip, localIpAddress() ?: "未提供"),
            gatewayLine = context.getString(R.string.wizard_net_gateway, gateway),
            dnsLine = context.getString(R.string.wizard_net_dns, dnsList),
        )
    }

    /** 旧 getLocalIpAddress：防御式枚举，失败即 null。 */
    private fun localIpAddress(): String? = try {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .flatMap { iface -> iface.inetAddresses.asSequence() }
            .firstOrNull { addr -> !addr.isLoopbackAddress && addr is Inet4Address }
            ?.hostAddress
    } catch (_: Exception) {
        null
    }

    /** 旧 testNetworkConnectivity 的系统判定腿（后台执行）。 */
    private fun systemReportsValidatedInternet(): Boolean = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val net = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) cm?.activeNetwork else null
        val caps = net?.let { cm?.getNetworkCapabilities(it) }
        if (caps != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } else {
            @Suppress("DEPRECATION")
            cm?.activeNetworkInfo?.isConnected == true
        }
    } catch (_: Exception) {
        false
    }

    /**
     * 旧 bindWizardAvfCard 1:1：探针 → 评估 → 摘要/徽标/详情装配。
     * W2(a)：平台摘要已内联 mode-facts kv 尾，仅在存在平台观察时传入。
     */
    private fun refreshAvfCard(
        facts: AvfCapabilityEvaluator.AvfHostFacts = AvfHostFactsProbe.probe(context),
    ) {
        val readiness = AvfCapabilityEvaluator.evaluate(facts)
        avfReadiness = readiness
        authWizardModel = AvfAuthorizationWizardModel.fromAssessment(readiness)
        val hasPlatformObservation = facts.platformFacts() != null
        val factsSummary = WizardAvfDiagnostics.factsSummary(
            avfFeatureDeclared = facts.virtualizationFrameworkFeature(),
            virtualizationProperty = facts.virtualizationProperty(),
            platformSummary = if (hasPlatformObservation) {
                AvfHostFactsProbe.platformSummary(facts.platformFacts())
            } else {
                null
            },
            modeSummary = AvfHostFactsProbe.modeSummary(facts.modeFacts()),
            managePermissionLabel = AvfHostFactsProbe.permissionLabel(facts.manageVirtualMachinePermissionState()),
            customPermissionLabel = AvfHostFactsProbe.permissionLabel(facts.useCustomVirtualMachinePermissionState()),
            sampledAtFormatter = ::formatSampledAtLocal,
        )
        val launchNotice = context.getString(R.string.avf_preflight_boundary)
        val reasons = readiness.reasons().joinToString("；")
        val (badge, details, fallbackVisible) = when (readiness.status()) {
            AvfCapabilityEvaluator.AvfStatus.READY -> Triple(
                "硬件虚拟化权限预检满足",
                "$factsSummary\n声明与权限条件满足。\n$launchNotice",
                false,
            )
            AvfCapabilityEvaluator.AvfStatus.NEEDS_AUTHORIZATION -> Triple(
                "AVF 尚未授权",
                "$factsSummary\n$reasons\n$launchNotice",
                true,
            )
            AvfCapabilityEvaluator.AvfStatus.MODE_UNSUPPORTED -> Triple(
                BadgeCopy.avfUnsupportedEntryLabel(),
                "$factsSummary\n此设备无法使用该 AVF 模式。\n$launchNotice",
                true,
            )
            AvfCapabilityEvaluator.AvfStatus.MODE_UNKNOWN -> Triple(
                "AVF 模式未验证",
                "$factsSummary\n$reasons\n授权不会改变 VM 模式。\n$launchNotice",
                true,
            )
            AvfCapabilityEvaluator.AvfStatus.HIDDEN_API_BLOCKED -> Triple(
                "AVF 平台接口受限",
                "$factsSummary\n$reasons\n此设备的隐藏 API 受到系统限制。\n$launchNotice",
                true,
            )
            AvfCapabilityEvaluator.AvfStatus.REFLECTION_UNAVAILABLE -> Triple(
                "AVF 平台接口缺失",
                "$factsSummary\n$reasons\n当前系统未提供该平台接口。\n$launchNotice",
                true,
            )
            AvfCapabilityEvaluator.AvfStatus.UNSUPPORTED -> Triple(
                "AVF 预检未满足",
                "$factsSummary\n$reasons\n$launchNotice",
                true,
            )
            else -> Triple(
                "AVF 预检未满足",
                "$factsSummary\n$launchNotice",
                true,
            )
        }
        avfFacts = WizardAvfFacts(
            status = readiness.status(),
            badge = badge,
            summary = if (readiness.status() == AvfCapabilityEvaluator.AvfStatus.READY) {
                WizardAvfDiagnostics.summaryLine(readiness.status())
            } else {
                readiness.reasons().firstOrNull().orEmpty()
            },
            details = details,
            expanded = avfDetailExpanded,
            fallbackVisible = fallbackVisible,
        )
    }

    /** W2(b)：采样=毫秒 时间戳改本地时间显示（仅显示层，探针值不改写）。 */
    private fun formatSampledAtLocal(millis: Long): String = try {
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.systemDefault())
            .format(Instant.ofEpochMilli(millis)) + "（本地时间）"
    } catch (_: Exception) {
        "$millis（时间戳）"
    }

    /** 旧 bindRamHardware 的模型写入腿：新镜像或策略选定后的建议值落账。 */
    private fun refreshRamSuggestion(manifest: DistroManifest?) {
        if (manifest == null) return
        val minimumRam = try {
            DistroResourceRequirements.minimumBootRamMb(manifest.sizeBytes())
        } catch (_: IllegalArgumentException) {
            return
        }
        if (minimumRam > VmHardwareConfig.MAX_RAM_MEGABYTES) return
        val safeMaximumRam = ((hostProfile.totalRamMb().toLong()
            - HostHardwareProfile.HOST_RESERVED_RAM_MB).coerceIn(
                0L, VmHardwareConfig.MAX_RAM_MEGABYTES.toLong(),
            ) / 256L * 256L).toInt()
        val suggestedRam = DistroResourceRequirements.suggestedWizardRamMb(
            manifest.sizeBytes(), model.hardwareConfig.ramMegabytes(), safeMaximumRam,
        )
        model.updateRamMegabytes(suggestedRam)
    }

    private fun hardwareValidationMessage(): String? =
        (state.value.hardware.badge as? HardwareBadge.Error)?.message

    private fun manifest(): DistroManifest? =
        resolveEffectiveManifest(model.distroId, state.value.hardware.executionStrategy, model.distroVersion)

    private fun createInitialModel(distroId: String): InstanceCreationWizardModel {
        val normalized = distroId.trim().lowercase(Locale.ROOT)
        val targetManifest = baseManifestFor(normalized)
            ?: DistroCatalogRegistry.getInstance().get("ubuntu")
        return InstanceCreationWizardModel(
            distroId = targetManifest?.id() ?: "ubuntu",
            distroVersion = targetManifest?.version() ?: "24.04",
            hardwareProfile = hostProfile,
        ).apply {
            if (targetManifest?.id() == "alpine") {
                selectExecutionStrategy(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL)
            }
            applyInstallDefaults(this)
            if (VersionedInstall.resolve(distroId, null) != null ||
                StandaloneUmlPreflightProbe.isDistroValidationBuild(
                    targetManifest?.id() ?: normalized,
                    targetManifest?.version(),
                )
            ) {
                WizardUmlRootVolumePolicy.defaultBytes(
                    targetManifest?.id() ?: normalized,
                    targetManifest?.version(),
                )?.let { setCustomDiskSizeGb((it ushr 30).toInt()) }
            }
        }
    }

    private fun toast(resId: Int) = toast(context.getString(resId))

    private fun toast(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    // ------------------------------------------------------------------
    // 草稿（进程死亡恢复，旧 onSaveInstanceState/restoreDraft 语义）
    // ------------------------------------------------------------------

    fun saveDraft(): Map<String, String> = model.saveDraft() + mapOf(
        DRAFT_ID to if (untraceableDraft) "" else draftId,
        DRAFT_DISK_TEXT to diskInputText,
        DRAFT_CPU_CORES_EDITED to cpuCoresEdited.toString(),
        DRAFT_RAM_EDITED to ramMegabytesEdited.toString(),
    )

    val distroId: String get() = model.distroId

    /**
     * 旧 restoreDraft：只恢复安全选择，清单/预算变化即弃草稿并明说；
     * 恢复失败且创建中 → 保留创建中状态（不重复下载，诚实展示）。
     */
    private fun restoreFromDraft(draft: Map<String, String>) {
        try {
            val versions = WizardDistroCatalog.all.mapNotNull { item ->
                baseManifestFor(item.id)?.let { item.id to it.version() }
            }.toMap().toMutableMap()
            val draftSeed = VersionedInstall.resolve(draft["distro"], draft["version"])
                ?.takeIf { StandaloneUmlPreflightProbe.offers(it) }?.seed()
            if (draftSeed != null) versions[draftSeed.id()] = draftSeed.version()
            val modelDraft = draft - DRAFT_CPU_CORES_EDITED - DRAFT_RAM_EDITED - DRAFT_ID - DRAFT_DISK_TEXT
            model = InstanceCreationWizardModel.restoreDraft(modelDraft, hostProfile, versions) { id ->
                val manifest = draftSeed?.takeIf { it.id() == id } ?: requireNotNull(baseManifestFor(id))
                DistroResourceRequirements.minimumBootRamMb(manifest.sizeBytes())
            }
            if (draftSeed != null) {
                model.setOptionalProfiles(false, false, false)
                model.setAutoUpdateOnFirstBoot(false)
            }
            // Older drafts already contain a hardware allocation. Preserve it as an edit.
            cpuCoresEdited = draft[DRAFT_CPU_CORES_EDITED]?.toBooleanStrictOrNull() ?: true
            ramMegabytesEdited = draft[DRAFT_RAM_EDITED]?.toBooleanStrictOrNull() ?: true
        } catch (_: Exception) {
            val wasCreating = try {
                draft["creating"] == "true"
            } catch (_: Exception) {
                true
            }
            if (wasCreating) {
                model.goToStep(InstanceCreationWizardModel.CreationStep.STEP_STARTUP_TASKS)
                model.setCreating(true)
            }
            // 不打印 Bundle 或原始输入。
            draftNotice = "草稿无法恢复或设备条件已变化，请重新确认发行版和硬件配置。"
        }
    }

    /** 身份输入变更时清除行内错误（旧 error = null 语义的输入侧）。 */
    override fun clearIdentityError() {
        _identityError.value = null
    }

    /** 恢复提示的消费点：首次渲染后由视图层取走（Toast 一次）。 */
    override fun consumeDraftNotice(): String? {
        val notice = draftNotice
        draftNotice = null
        return notice
    }

    companion object {
        /** grand-optimization-20261109 §8 risk 4：键入防抖窗宽（原样迁移）。 */
        const val STORAGE_CHECK_DEBOUNCE_MS = 300L
        private const val DRAFT_ID = "wizardSubmissionId"
        private const val DRAFT_DISK_TEXT = "wizardDiskInput"
        private const val DRAFT_CPU_CORES_EDITED = "wizardCpuCoresEdited"
        private const val DRAFT_RAM_EDITED = "wizardRamEdited"
        private val isolatedQaFullProfileEnabled =
            BuildConfig.IS_ISOLATED_QA_BUILD && BuildConfig.UML_BUNDLED_FULL_PROFILE
        private val publicFullProfileEnabled =
            !BuildConfig.IS_ISOLATED_QA_BUILD && BuildConfig.UML_BUNDLED_FULL_PROFILE
        private val umlFastProfileEnabled =
            BuildConfig.UML_BUNDLED_FAST_PROFILE && BuildConfig.UML_ROOTFS_DOWNLOAD_ENABLED

        internal fun applyInstallDefaults(
            target: InstanceCreationWizardModel,
            publicProfile: Boolean = publicFullProfileEnabled,
            isolatedQa: Boolean = isolatedQaFullProfileEnabled,
        ) {
            val entry = VersionedInstall.resolve(target.distroId, target.distroVersion) ?: return
            target.setOptionalProfiles(false, false, false)
            target.setAutoUpdateOnFirstBoot(false)
            if (entry == VersionedInstall.VOID_MUSL && isolatedQa) {
                // Never inherit the previous distribution's passwordless sudo default.
                val user = target.guestUsernameDraft.let { if (it == "root") "orchdev" else it }
                target.updateGuestIdentityDraft(user, target.guestHostnameDraft, false)
            } else if (publicProfile && target.guestUsernameDraft == "root") {
                target.updateGuestIdentityDraft("orchdev", target.guestHostnameDraft, entry == VersionedInstall.RESOLUTE)
            }
        }

        /** Authoritative check for distro IDs accepted by the native creation wizard. */
        @JvmStatic
        fun isKnownWizardDistro(distroId: String?): Boolean {
            if (distroId.isNullOrBlank()) return false
            val normalized = distroId.trim().lowercase(Locale.ROOT)
            if (DistroCatalogRegistry.getInstance().get(normalized)?.id() == distroId) {
                return true
            }
            VersionedInstall.resolve(normalized, null)?.let { return StandaloneUmlPreflightProbe.offers(it) }
            return distroId == "alpine" && umlFastProfileEnabled
        }

        private fun baseManifestFor(distroId: String): DistroManifest? {
            val normalized = distroId.trim().lowercase(Locale.ROOT)
            UmlDistroCapabilityCatalog.versionedSeed(normalized, null)?.let { seed ->
                return seed.takeIf { isKnownWizardDistro(normalized) }
            }
            return DistroCatalogRegistry.getInstance().get(normalized)
                ?: if (normalized == "alpine") OfficialAlpineCatalog.alpineUmlFast() else null
        }

        /** Per-distro recommendation for the dashboard and catalog, using current wizard host facts. */
        suspend fun recommendExecutionStrategies(
            context: Context,
            distroIds: Collection<String>,
        ): Map<String, WizardStrategyRecommendation> = withContext(Dispatchers.IO) {
            if (distroIds.isEmpty()) return@withContext emptyMap()
            val host = HostHardwareDetector.detect(context)
            val avfStatus = AvfCapabilityEvaluator.evaluate(AvfHostFactsProbe.probe(context)).status()
            val umlGpuAssessment = UmlInstanceLauncher.evaluateHostUmlGpuPreLaunch(
                context,
                UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
            )
            val free = hostStorage(context)?.freeBytes
            val committed = runCatching {
                val store = InstanceLifecycle.FileStore(context.filesDir.toPath().resolve("instances"))
                InstanceCreationWizardModel.committedCapacityBytes(store.list().map { it.hardwareConfig()?.diskCapacityBytes() ?: 0L })
            }.getOrNull()
            val hostFacts = WizardFacts(
                availableBytes = free ?: 0L, existingCommittedBytes = committed ?: 0L,
                storageKnown = free != null && committed != null,
                deviceFloor = assessDeviceFloor(context, host),
                avf = WizardAvfFacts(avfStatus, "", "", ""),
                promotionEvidence = UmlReleaseEvidenceCatalog.current(),
                isolatedQaFullProfileEnabled = isolatedQaFullProfileEnabled,
                publicFullProfileEnabled = publicFullProfileEnabled,
                umlFastProfileEnabled = umlFastProfileEnabled,
                umlGpuCapability = umlGpuAssessment,
            )
            val preflights = mutableMapOf<String?, ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight>()
            distroIds.distinct().associateWith { id ->
                val manifest = baseManifestFor(id)
                if (manifest == null) {
                    WizardStrategyRecommendation(null, null, null, "发行版镜像清单不可用，暂无法建议执行策略。")
                } else {
                    val model = InstanceCreationWizardModel(manifest.id(), manifest.version(), host).apply {
                        if (manifest.id() == "alpine") {
                            selectExecutionStrategy(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL)
                        }
                    }
                    val target = fullProfileProbeDistro(manifest.id(), manifest.version())
                    val facts = hostFacts.copy(
                        inputs = inspectInputs(context, manifest.id(), manifest.version()),
                        umlPreflight = preflights.getOrPut(target) { probeStandaloneUml(context, target) },
                        distroCandidateValidationEnabled = StandaloneUmlPreflightProbe.isDistroValidationBuild(
                            manifest.id(), manifest.version(),
                        ),
                    )
                    requireNotNull(WizardUiState.recommendExecutionStrategy(model, facts)).copy(
                        availability = WizardUiState.of(model, facts).availability)
                }
            }
        }

        private fun hostStorage(context: Context): StorageFacts? = try {
            val volume = StatFs(context.filesDir.path)
            StorageFacts(volume.totalBytes, volume.availableBytes)
        } catch (_: Exception) { null }

        private fun inspectInputs(
            context: Context,
            id: String,
            version: String? = null,
        ): Map<String, DistroCreatabilityProjection.VerificationState> {
            val normalized = id.trim().lowercase(Locale.ROOT)
            if (normalized == "alpine") {
                val alpine = OfficialAlpineCatalog.alpineUmlFast()
                val bundled = runCatching {
                    PackagedAssetStreams.openResource(context, alpine.rootfsFileName())?.use { true } == true
                }.getOrDefault(false)
                val state = if (bundled) {
                    DistroCreatabilityProjection.VerificationState.VERIFIED_READY
                } else {
                    val staged = DistroCreatabilityProjection.verifyInputFile(
                        context.filesDir.toPath().resolve("distro-inputs").resolve(alpine.rootfsFileName()),
                        alpine.sizeBytes(),
                        alpine.sha256(),
                    )
                    if (staged == DistroCreatabilityProjection.VerificationState.VERIFIED_READY) {
                        staged
                    } else {
                        val ready = runCatching {
                            UmlRootfsProvisioner.readiness(context.filesDir.toPath()).ready()
                        }.getOrDefault(false)
                        if (ready) DistroCreatabilityProjection.VerificationState.VERIFIED_READY else staged
                    }
                }
                return mapOf(alpine.rootfsFileName() to state)
            }
            val isolated = UmlDistroCapabilityCatalog.versionedSeed(normalized, version)
            val candidates = if (isolated != null) {
                listOf(isolated)
            } else {
                listOfNotNull(
                    DistroCatalogRegistry.getInstance().get(normalized),
                    if (normalized == "ubuntu") OfficialUbuntuCatalog.ubuntuUmlFull() else UmlDistroCapabilityCatalog.rpmFullProfileManifest(normalized),
                )
            }
            val checked = candidates.distinctBy { it.rootfsFileName() }.associate { m ->
                m.rootfsFileName() to DistroCreatabilityProjection.verifyInputFile(
                    context.filesDir.toPath().resolve("distro-inputs").resolve(m.rootfsFileName()), m.sizeBytes(), m.sha256())
            }
            return if (normalized == "void" && !StandaloneUmlPreflightProbe.hasVoidAgent(context.filesDir.toPath())) {
                checked + (OfficialVoidCatalog.AGENT to DistroCreatabilityProjection.VerificationState.NOT_STAGED)
            } else checked
        }

        private fun fullProfileProbeDistro(distroId: String, distroVersion: String? = null): String? {
            val fullBundled = isolatedQaFullProfileEnabled || publicFullProfileEnabled
            if (!fullBundled) return null
            val fullVerdict = UmlDistroCapabilityCatalog.evaluate(
                distroId, distroVersion, UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
            )
            val eligible = if (isolatedQaFullProfileEnabled) {
                fullVerdict.canRunInQa(
                    StandaloneUmlPreflightProbe.isDistroValidationBuild(distroId, distroVersion),
                )
            } else {
                fullVerdict.isCreatable()
            }
            val fastCreatable = UmlDistroCapabilityCatalog.evaluate(
                distroId, distroVersion, UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
            ).isCreatable()
            if (!eligible || fastCreatable) return null
            return VersionedInstall.resolve(distroId, distroVersion)?.selector() ?: distroId
        }

        private fun probeStandaloneUml(
            context: Context,
            fullProfileDistro: String?,
        ): ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight {
            val probe = if (fullProfileDistro == null) {
                // Before creation the wizard may still import or download the pinned seed.
                // First boot validates it again; an assembled volume does not need its seed.
                StandaloneUmlPreflightProbe.forAndroid(
                    context, UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64, "alpine", false,
                )
            } else {
                StandaloneUmlPreflightProbe.forWizard(context, fullProfileDistro)
            }
            return probe.probe()
        }

        private fun assessDeviceFloor(
            context: Context,
            hostProfile: HostHardwareProfile,
        ): DeviceCapabilityEvaluator.Assessment {
            val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memoryInfo = ActivityManager.MemoryInfo()
            activityManager?.getMemoryInfo(memoryInfo)
            val totalMem = memoryInfo.totalMem.takeIf { it > 0L }
                ?: hostProfile.totalRamMb().toLong() * 1024L * 1024L
            return DeviceCapabilityEvaluator.evaluate(
                DeviceCapabilityEvaluator.DeviceProfile(
                    Build.VERSION.SDK_INT,
                    Build.SUPPORTED_ABIS.toList(),
                    totalMem,
                    StandaloneUmlPreflightProbe.isEmulator(),
                ),
            )
        }

        /**
         * Resolves the effective [DistroManifest] for wizard download, size preflight, and creation.
         * The full-profile UML path can select its own native-init seed. The regular catalog
         * preserves the input identities of QEMU/AVF instances and earlier archives.
         */
        @JvmStatic
        @JvmOverloads
        internal fun resolveEffectiveManifest(
            distroId: String,
            strategyUi: ExecutionStrategyUi?,
            distroVersion: String? = null,
        ): DistroManifest? {
            UmlDistroCapabilityCatalog.versionedSeed(distroId, distroVersion)?.let { return it }
            if (distroId == "ubuntu" && !OfficialUbuntuCatalog.isLegacyUbuntu2404Version(distroVersion)) return null
            if (distroId == "fedora" && distroVersion != null &&
                distroVersion != DistroCatalogRegistry.getInstance().get("fedora")?.version()
            ) return null
            if (distroId.equals("alpine", ignoreCase = true)) {
                return if (strategyUi == null ||
                    strategyUi.selectedStrategy == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL
                ) {
                    OfficialAlpineCatalog.alpineUmlFast()
                } else {
                    null
                }
            }
            if (strategyUi != null &&
                strategyUi.selectedStrategy == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL &&
                strategyUi.umlSelectable &&
                strategyUi.resolvedUmlKernelProfile == UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64
            ) {
                if (distroId.equals("ubuntu", ignoreCase = true)) return OfficialUbuntuCatalog.ubuntuUmlFull()
                UmlDistroCapabilityCatalog.rpmFullProfileManifest(distroId)?.let { return it }
            }
            return DistroCatalogRegistry.getInstance().get(distroId)
        }
    }
}

/** Main-thread tap reservation + process-wide serialization of the durable claim on IO. */
internal class WizardSubmissionReceipt(var token: String? = null) {
    @Synchronized fun tryAcquire(id: String = UUID.randomUUID().toString()): Boolean {
        if (token != null) return false
        token = id
        return true
    }
    @Synchronized fun release() { token = null }

    companion object {
        private val owners = java.util.WeakHashMap<String, java.lang.ref.WeakReference<Any>>()
        @Synchronized fun attach(id: String, owner: Any) {
            owners.remove(id)
            owners[id] = java.lang.ref.WeakReference(owner)
        }
        @Synchronized fun isOwner(id: String, owner: Any): Boolean = owners[id]?.get() === owner
        @Synchronized fun detach(id: String, owner: Any) { if (isOwner(id, owner)) owners.remove(id) }
        // SharedPreferences can expose an edit in memory even when disk commit fails. Quarantine
        // only that UUID in this process. A successful initial PENDING stays on disk before any IO.
        private val uncertain = mutableSetOf<String>()
        @Synchronized fun inspect(id: String, store: WizardReceiptStore): ReceiptState {
            if (id in uncertain) return ReceiptState.Unknown
            return try {
                when (store.read(id)) {
                    null -> ReceiptState.Absent
                    "safe" -> ReceiptState.Safe
                    "pending" -> ReceiptState.Pending
                    "complete" -> ReceiptState.Complete
                    else -> { uncertain.add(id); ReceiptState.Unknown }
                }
            } catch (_: Exception) { uncertain.add(id); ReceiptState.Unknown }
        }
        @Synchronized fun reserve(id: String, store: WizardReceiptStore): ClaimResult =
            when (inspect(id, store)) {
                ReceiptState.Absent, ReceiptState.Safe ->
                    if (write(id, store, "pending")) ClaimResult.Acquired else ClaimResult.Unknown
                ReceiptState.Complete -> ClaimResult.Complete
                ReceiptState.Pending, ReceiptState.Unknown -> ClaimResult.Unknown
            }

        @Synchronized fun finish(id: String, store: WizardReceiptStore, state: String): Boolean =
            state in setOf("safe", "complete") && inspect(id, store) == ReceiptState.Pending && write(id, store, state)

        private fun write(id: String, store: WizardReceiptStore, state: String): Boolean {
            val saved = try { store.write(id, state) } catch (_: Exception) { false }
            if (!saved) uncertain.add(id)
            return saved
        }
    }
}

internal enum class ReceiptState { Absent, Safe, Pending, Complete, Unknown }
internal enum class ClaimResult { Acquired, Complete, Unknown }
internal interface WizardReceiptStore {
    fun read(id: String): String?
    fun write(id: String, phase: String): Boolean
}
internal class AndroidWizardReceipts(private val context: Context) : WizardReceiptStore {
    private fun prefs() = context.getSharedPreferences("wizardSubmissionReceipts", Context.MODE_PRIVATE)
    override fun read(id: String): String? = prefs().getString(id, null)
    override fun write(id: String, phase: String): Boolean = prefs().edit().putString(id, phase).commit()
}
