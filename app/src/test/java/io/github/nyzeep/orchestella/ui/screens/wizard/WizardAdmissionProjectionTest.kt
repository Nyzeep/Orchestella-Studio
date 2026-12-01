package io.github.nyzeep.orchestella.ui.screens.wizard

import io.github.nyzeep.orchestella.HostHardwareProfile
import io.github.nyzeep.orchestella.InstanceCreationWizardModel
import io.github.nyzeep.orchestella.UmlReleaseEvidenceCatalog
import io.github.nyzeep.orchestella.runtime.capability.DeviceCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.capability.ExecutionStrategyAdmissionEvaluator
import io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM contract tests for W3-05 (R-05) wizard execution-strategy admission,
 * device support-floor refusal, capability-intersection gating, preflight fallback,
 * ride-along isolation, and Roborazzi default-facts compatibility.
 */
class WizardAdmissionProjectionTest {

    private val profile = HostHardwareProfile(
        8,
        8L * 1024L * 1024L * 1024L,
        4L * 1024L * 1024L * 1024L,
        512L * 1024L * 1024L,
        false,
    )

    private val compliantFloor = DeviceCapabilityEvaluator.evaluate(
        DeviceCapabilityEvaluator.DeviceProfile(
            35,
            listOf("arm64-v8a"),
            8L * 1024L * 1024L * 1024L,
            false,
        ),
    )

    private val readyPreflight = ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
        ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
        4096,
        18L,
        "ready",
    )

    private val greenEvidence = ExecutionStrategyAdmissionEvaluator.PromotionEvidence(
        /* phase1SignedOff */ true,
        /* host4kMatrixPassed */ true,
        /* host16kMatrixPassed */ true,
        /* acrApproved */ true,
        /* acrReference */ "ACR-20261123",
        /* fullPkgPayloadGatePassed */ true,
        /* noticeAttributionClosed */ true,
        /* verifiedHostPageSizes */ setOf(4096, 16384),
        ExecutionStrategyAdmissionEvaluator.PairedPerformanceBucket(
            "cold-4k", 30, 2100L, 3800L, 9000L, 12500L, 0, 0, 0,
        ),
        ExecutionStrategyAdmissionEvaluator.PairedPerformanceBucket(
            "warm-4k", 30, 800L, 1600L, 4200L, 5800L, 0, 0, 0,
        ),
    )

    @Test
    fun defaultWizardFactsHideStrategyCardSoLegacyPreviewsStayUnchanged() {
        val model = InstanceCreationWizardModel("ubuntu", "24.04", profile)
        val state = WizardUiState.of(model, WizardFacts(availableBytes = 32L * 1024L * 1024L * 1024L))

        assertNull(state.deviceFloorRefusal)
        assertNull(state.hardware.executionStrategy)
        assertTrue(state.canProceed)
    }

    @Test
    fun belowSupportFloorRefusesInstanceCreationAndBlocksProceed() {
        val lowRamFloor = DeviceCapabilityEvaluator.evaluate(
            DeviceCapabilityEvaluator.DeviceProfile(
                35,
                listOf("arm64-v8a"),
                2L * 1024L * 1024L * 1024L,
                false,
            ),
        )
        val model = InstanceCreationWizardModel(
            "ubuntu",
            "24.04",
            profile,
            InstanceCreationWizardModel.CreationStep.STEP_STARTUP_TASKS,
        )
        val state = WizardUiState.of(
            model,
            WizardFacts(
                availableBytes = 32L * 1024L * 1024L * 1024L,
                deviceFloor = lowRamFloor,
                promotionEvidence = greenEvidence,
                umlPreflight = readyPreflight,
            ),
        )

        assertNotNull(state.deviceFloorRefusal)
        assertTrue(state.deviceFloorRefusal!!.contains("3 GiB"))
        assertFalse(state.canProceed)
        assertEquals(
            ExecutionPolicyContract.PreflightCode.DEVICE_FLOOR_UNSUPPORTED,
            state.hardware.executionStrategy!!.preflightCode,
        )
    }

    @Test
    fun currentRepositoryEvidenceKeepsStandaloneUmlLockedHonestAndFailClosed() {
        val current = UmlReleaseEvidenceCatalog.current()
        assertNotNull(current.coldProvisioned())
        assertNotNull(current.warmBoot())
        assertTrue(current.coldProvisioned()!!.speedupOverQemuRatio() >= 0.80)
        assertTrue(current.warmBoot()!!.speedupOverQemuRatio() >= 0.80)

        val model = InstanceCreationWizardModel("alpine", "3.22.2", profile)
        val state = WizardUiState.of(
            model,
            WizardFacts(
                availableBytes = 32L * 1024L * 1024L * 1024L,
                deviceFloor = compliantFloor,
                promotionEvidence = current,
                umlPreflight = readyPreflight,
                allowConditionalRecommendation = true,
            ),
        )

        val strategy = state.hardware.executionStrategy!!
        assertEquals(ExecutionStrategyAdmissionEvaluator.OfferMode.LOCKED, strategy.offerMode)
        assertFalse(strategy.umlSelectable)
        assertEquals(FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION, strategy.selectedStrategy)
        assertEquals(ExecutionPolicyContract.PreflightCode.PROMOTION_GATE_LOCKED, strategy.preflightCode)
        assertTrue(strategy.notice.contains("ACR-20261123"))
        assertTrue(strategy.notice.contains("16 KB"))
    }

    @Test
    fun unlocksOptInAndConditionalRecommendationForMatchingCliAlpineWhenAllGatesPass() {
        val model = InstanceCreationWizardModel("alpine", "3.22.2", profile)
        val optInState = WizardUiState.of(
            model,
            WizardFacts(
                availableBytes = 32L * 1024L * 1024L * 1024L,
                deviceFloor = compliantFloor,
                promotionEvidence = greenEvidence,
                umlPreflight = readyPreflight,
                allowConditionalRecommendation = false,
            ),
        )
        val optInStrategy = optInState.hardware.executionStrategy!!
        assertEquals(ExecutionStrategyAdmissionEvaluator.OfferMode.OPT_IN, optInStrategy.offerMode)
        assertTrue(optInStrategy.umlSelectable)
        assertEquals(FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION, optInStrategy.selectedStrategy)

        model.selectExecutionStrategy(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL)
        val selectedState = WizardUiState.of(
            model,
            WizardFacts(
                availableBytes = 32L * 1024L * 1024L * 1024L,
                deviceFloor = compliantFloor,
                promotionEvidence = greenEvidence,
                umlPreflight = readyPreflight,
                allowConditionalRecommendation = false,
            ),
        )
        assertEquals(
            FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            selectedState.hardware.executionStrategy!!.selectedStrategy,
        )
        assertTrue(
            selectedState.hardware.executionStrategy!!.activeCapabilityMatrix
                .supports(FullLinuxContract.Capability.TERMINAL),
        )
        assertFalse(
            selectedState.hardware.executionStrategy!!.activeCapabilityMatrix.supportsSharedDirectory(),
        )

        val recommendedModel = InstanceCreationWizardModel("alpine", "3.22.2", profile)
        val recommendedState = WizardUiState.of(
            recommendedModel,
            WizardFacts(
                availableBytes = 32L * 1024L * 1024L * 1024L,
                deviceFloor = compliantFloor,
                promotionEvidence = greenEvidence,
                umlPreflight = readyPreflight,
                allowConditionalRecommendation = true,
            ),
        )
        assertEquals(
            ExecutionStrategyAdmissionEvaluator.OfferMode.CONDITIONAL_RECOMMENDED,
            recommendedState.hardware.executionStrategy!!.offerMode,
        )
        assertEquals(
            FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            recommendedState.hardware.executionStrategy!!.selectedStrategy,
        )
    }

    @Test
    fun retainsExistingStrategyWhenUnverifiedCapabilitiesAreRequested() {
        // 1. Shared directory toggled on clears prior UML selection and retains existing strategy.
        val alpine = InstanceCreationWizardModel("alpine", "3.22.2", profile)
        alpine.selectExecutionStrategy(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL)
        alpine.setMountHostSharedDirectory(true)
        assertNull(alpine.selectedExecutionStrategy)

        val sharedDirState = WizardUiState.of(
            alpine,
            WizardFacts(
                availableBytes = 32L * 1024L * 1024L * 1024L,
                deviceFloor = compliantFloor,
                promotionEvidence = greenEvidence,
                umlPreflight = readyPreflight,
                allowConditionalRecommendation = true,
            ),
        )
        assertFalse(sharedDirState.hardware.executionStrategy!!.umlSelectable)
        assertEquals(
            ExecutionPolicyContract.PreflightCode.CAPABILITY_INTERSECTION_UNSATISFIED,
            sharedDirState.hardware.executionStrategy!!.preflightCode,
        )
        assertTrue(sharedDirState.hardware.executionStrategy!!.notice.contains("共享目录"))

        // 2. Debian desktop/container/systemd retains existing strategy.
        val debian = InstanceCreationWizardModel("debian", "13", profile)
        debian.setOptionalProfiles(desktop = true, podman = true, editor = false)
        val debianState = WizardUiState.of(
            debian,
            WizardFacts(
                availableBytes = 32L * 1024L * 1024L * 1024L,
                deviceFloor = compliantFloor,
                promotionEvidence = greenEvidence,
                umlPreflight = readyPreflight,
                allowConditionalRecommendation = true,
            ),
        )
        assertFalse(debianState.hardware.executionStrategy!!.umlSelectable)
        assertEquals(
            FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
            debianState.hardware.executionStrategy!!.selectedStrategy,
        )

        // 3. Explicit GPU requirement on Alpine retains existing strategy.
        val gpuAlpine = InstanceCreationWizardModel("alpine", "3.22.2", profile)
        val gpuState = WizardUiState.of(
            gpuAlpine,
            WizardFacts(
                availableBytes = 32L * 1024L * 1024L * 1024L,
                deviceFloor = compliantFloor,
                promotionEvidence = greenEvidence,
                umlPreflight = readyPreflight,
                allowConditionalRecommendation = true,
                requiresGpuOverride = true,
            ),
        )
        assertFalse(gpuState.hardware.executionStrategy!!.umlSelectable)
        assertTrue(gpuState.hardware.executionStrategy!!.notice.contains("GPU"))
    }

    @Test
    fun preflightIncompleteOrTimeoutRetainsExistingStrategyWithExplicitReason() {
        val model = InstanceCreationWizardModel("alpine", "3.22.2", profile)
        val incompleteState = WizardUiState.of(
            model,
            WizardFacts(
                availableBytes = 32L * 1024L * 1024L * 1024L,
                deviceFloor = compliantFloor,
                promotionEvidence = greenEvidence,
                umlPreflight = ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.INCOMPLETE,
                    -1,
                    0L,
                    "独立 UML 预检尚未完成",
                ),
                allowConditionalRecommendation = true,
            ),
        )
        assertTrue(incompleteState.canProceed)
        assertFalse(incompleteState.hardware.executionStrategy!!.umlSelectable)
        assertEquals(
            ExecutionPolicyContract.PreflightCode.UML_PREFLIGHT_INCOMPLETE,
            incompleteState.hardware.executionStrategy!!.preflightCode,
        )
        assertEquals(
            ExecutionPolicyContract.FallbackReason.UML_PREFLIGHT_INCOMPLETE,
            incompleteState.hardware.executionStrategy!!.fallbackReason,
        )

        val timeoutState = WizardUiState.of(
            model,
            WizardFacts(
                availableBytes = 32L * 1024L * 1024L * 1024L,
                deviceFloor = compliantFloor,
                promotionEvidence = greenEvidence,
                umlPreflight = ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.TIMED_OUT,
                    -1,
                    1500L,
                    "preflight-timeout-1500ms",
                ),
                allowConditionalRecommendation = true,
            ),
        )
        val strategy = timeoutState.hardware.executionStrategy!!
        assertTrue(timeoutState.canProceed)
        assertFalse(strategy.umlSelectable)
        assertEquals(FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION, strategy.selectedStrategy)
        assertEquals(ExecutionPolicyContract.PreflightCode.UML_PREFLIGHT_TIMEOUT, strategy.preflightCode)
        assertEquals(ExecutionPolicyContract.FallbackReason.UML_PREFLIGHT_TIMEOUT, strategy.fallbackReason)
        assertTrue(strategy.notice.contains("超时"))
    }

    @Test
    fun alignsUbuntuRamProjectionBetweenUmlFullProfileAndQemuBase() {
        val model = InstanceCreationWizardModel("ubuntu", "24.04", profile)
        val qemuState = WizardUiState.of(
            model,
            WizardFacts(
                availableBytes = 32L * 1024L * 1024L * 1024L,
                deviceFloor = compliantFloor,
                promotionEvidence = greenEvidence,
                umlPreflight = readyPreflight,
                isolatedQaFullProfileEnabled = true,
            ),
        )
        val qemuMinimum = io.github.nyzeep.orchestella.DistroResourceRequirements.minimumBootRamMb(
            io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog.ubuntu().sizeBytes(),
        )
        assertEquals(qemuMinimum, qemuState.hardware.minimumBootRamMb)

        model.selectExecutionStrategy(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL)
        val umlFullState = WizardUiState.of(
            model,
            WizardFacts(
                availableBytes = 32L * 1024L * 1024L * 1024L,
                deviceFloor = compliantFloor,
                promotionEvidence = greenEvidence,
                umlPreflight = readyPreflight,
                isolatedQaFullProfileEnabled = true,
            ),
        )
        val umlMinimum = io.github.nyzeep.orchestella.DistroResourceRequirements.minimumBootRamMb(
            io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog.ubuntuUmlFull().sizeBytes(),
        )
        assertEquals(umlMinimum, umlFullState.hardware.minimumBootRamMb)
        assertEquals(umlMinimum, umlFullState.hardware.ramMinMb)
    }

    @Test
    fun archCandidateIsAvailableOnlyForTheQualifiedQaRun() {
        val model = InstanceCreationWizardModel("arch", "rolling", profile)
        val regularQa = WizardFacts(
            deviceFloor = compliantFloor,
            umlPreflight = readyPreflight,
            isolatedQaFullProfileEnabled = true,
        )
        assertFalse(WizardUiState.of(model, regularQa).hardware.executionStrategy!!.umlSelectable)

        val candidateQa = regularQa.copy(distroCandidateValidationEnabled = true)
        val strategy = WizardUiState.of(model, candidateQa).hardware.executionStrategy!!
        assertTrue(strategy.umlSelectable)
        assertTrue(strategy.notice.contains("候选"))

        model.selectExecutionStrategy(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL)
        val archUml = WizardUiState.of(model, candidateQa).startup
        assertFalse(archUml.sudoSupported)
        assertFalse(archUml.sudo)

        val host16k = candidateQa.copy(umlPreflight = ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
            ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
            16384,
            18L,
            "ready",
        ))
        assertFalse(WizardUiState.of(model, host16k).hardware.executionStrategy!!.umlSelectable)
    }

    @Test
    fun almalinuxCandidateIsAvailableOnlyForTheQualifiedQaRun() {
        val model = InstanceCreationWizardModel("almalinux", "9.9", profile)
        val regularQa = WizardFacts(
            deviceFloor = compliantFloor,
            umlPreflight = readyPreflight,
            isolatedQaFullProfileEnabled = true,
        )
        val hidden = WizardUiState.of(model, regularQa).hardware.executionStrategy!!
        assertFalse(hidden.umlSelectable)
        assertFalse(hidden.notice.contains("AlmaLinux 9.9 候选"))

        // distroCandidateValidationEnabled 就是 w0208 隔离 QA 构建注入的事实。
        val candidateQa = regularQa.copy(distroCandidateValidationEnabled = true)
        val strategy = WizardUiState.of(model, candidateQa).hardware.executionStrategy!!
        assertTrue(strategy.umlSelectable)
        assertTrue(strategy.notice.contains("AlmaLinux 9.9 候选"))

        model.selectExecutionStrategy(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL)
        val startup = WizardUiState.of(model, candidateQa).startup
        assertFalse(startup.sudoSupported)
        assertFalse(startup.sudo)
        assertEquals(SudoUnavailableReason.RPM_SEED, startup.sudoUnavailableReason)

        val host16k = candidateQa.copy(umlPreflight = ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
            ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
            16384,
            18L,
            "ready",
        ))
        assertFalse(WizardUiState.of(model, host16k).hardware.executionStrategy!!.umlSelectable)
    }

    @Test
    fun fedoraCandidateIsDisclosedByTheVerdictWhileThePickerKeepsFedora43() {
        // 目录默认仍是 43：UML 45 候选只由判定文案披露，不重贴公开选项。
        assertEquals(
            "前沿技术 · RPM 生态 · Fedora 43",
            WizardDistroCatalog.official.first { it.id == "fedora" }.tag,
        )
        assertEquals(
            "43",
            io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry
                .getInstance().require("fedora").version(),
        )

        val model = InstanceCreationWizardModel("fedora", "43", profile)
        val candidateQa = WizardFacts(
            deviceFloor = compliantFloor,
            umlPreflight = readyPreflight,
            isolatedQaFullProfileEnabled = true,
            distroCandidateValidationEnabled = true,
        )
        val state = WizardUiState.of(model, candidateQa)
        assertTrue(state.hardware.executionStrategy!!.umlSelectable)
        assertTrue(state.hardware.executionStrategy!!.notice.contains("Fedora 45 候选"))
        assertEquals("Fedora DNF5", state.network.packageManagerLabel)
        assertEquals("/etc/dnf/dnf.conf", state.network.packageManagerConfigPath)
        assertEquals(
            12L * 1024L * 1024L * 1024L,
            WizardUmlRootVolumePolicy.defaultBytes("fedora"),
        )
        assertEquals(
            8L * 1024L * 1024L * 1024L,
            WizardUmlRootVolumePolicy.minimumBytes("fedora"),
        )

        model.selectExecutionStrategy(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL)
        val startup = WizardUiState.of(model, candidateQa).startup
        assertFalse(startup.sudoSupported)
        assertEquals(SudoUnavailableReason.RPM_SEED, startup.sudoUnavailableReason)
    }

    @Test
    fun opensuseCandidateIsDisclosedByTheVerdictWhileThePickerKeepsLeap156() {
        // 目录默认仍是 Leap 15.6：UML Leap 16.1 候选只由判定文案披露，不重贴公开选项。
        assertEquals(
            "严谨规范 · 版本化发布 · zypper",
            WizardDistroCatalog.official.first { it.id == "opensuse" }.tag,
        )
        assertEquals(
            "15.6",
            io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry
                .getInstance().require("opensuse").version(),
        )

        val model = InstanceCreationWizardModel("opensuse", "15.6", profile)
        val regularQa = WizardFacts(
            deviceFloor = compliantFloor,
            umlPreflight = readyPreflight,
            isolatedQaFullProfileEnabled = true,
        )
        val regularState = WizardUiState.of(model, regularQa)
        assertFalse(regularState.hardware.executionStrategy!!.umlSelectable)
        assertEquals(
            "15.6",
            WizardController.resolveEffectiveManifest("opensuse", regularState.hardware.executionStrategy)?.version(),
        )

        val candidateQa = regularQa.copy(distroCandidateValidationEnabled = true)
        val qemuState = WizardUiState.of(model, candidateQa)
        assertTrue(qemuState.hardware.executionStrategy!!.umlSelectable)
        assertTrue(qemuState.hardware.executionStrategy!!.notice.contains("openSUSE Leap 16.1 候选"))
        assertTrue(qemuState.hardware.executionStrategy!!.notice.contains("SELinux"))
        assertEquals("openSUSE Zypper", qemuState.network.packageManagerLabel)
        assertEquals("/usr/etc/zypp/zypp.conf", qemuState.network.packageManagerConfigPath)
        assertEquals(
            12L * 1024L * 1024L * 1024L,
            WizardUmlRootVolumePolicy.defaultBytes("opensuse"),
        )
        assertEquals(
            8L * 1024L * 1024L * 1024L,
            WizardUmlRootVolumePolicy.minimumBytes("opensuse"),
        )
        assertEquals(
            "15.6",
            WizardController.resolveEffectiveManifest("opensuse", qemuState.hardware.executionStrategy)?.version(),
        )

        model.selectExecutionStrategy(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL)
        val umlState = WizardUiState.of(model, candidateQa)
        assertFalse(umlState.startup.sudoSupported)
        assertFalse(umlState.startup.sudo)
        assertEquals(SudoUnavailableReason.RPM_SEED, umlState.startup.sudoUnavailableReason)
        val resolvedUml = WizardController.resolveEffectiveManifest("opensuse", umlState.hardware.executionStrategy)
        val expectedUml = io.github.nyzeep.orchestella.runtime.distro.OfficialOpenSuseCatalog.opensuseUmlFull()
        assertEquals("16.1", resolvedUml?.version())
        assertEquals(expectedUml.rootfsFileName(), resolvedUml?.rootfsFileName())
        assertEquals(expectedUml.sha256(), resolvedUml?.sha256())

        val host16k = candidateQa.copy(
            umlPreflight = ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
                16384,
                18L,
                "ready",
            ),
        )
        assertFalse(WizardUiState.of(model, host16k).hardware.executionStrategy!!.umlSelectable)
    }

    @Test
    fun almalinuxRootVolumeBudgetKeepsOneDnfUpgradeOfHeadroom() {
        assertEquals(
            12L * 1024L * 1024L * 1024L,
            WizardUmlRootVolumePolicy.defaultBytes("almalinux"),
        )
        assertEquals(
            8L * 1024L * 1024L * 1024L,
            WizardUmlRootVolumePolicy.minimumBytes("almalinux"),
        )
        assertEquals(12L * 1024L * 1024L * 1024L, WizardUmlRootVolumePolicy.defaultBytes("rocky"))
        assertEquals(8L * 1024L * 1024L * 1024L, WizardUmlRootVolumePolicy.minimumBytes("rocky"))
        assertNull(WizardUmlRootVolumePolicy.defaultBytes("ubuntu"))
        assertNull(WizardUmlRootVolumePolicy.minimumBytes("ubuntu"))
        // Arch 保持 W02·07 的既有预算，不因 Alma 接入而漂移。
        assertEquals(
            12L * 1024L * 1024L * 1024L,
            WizardUmlRootVolumePolicy.defaultBytes("arch"),
        )
        assertEquals(
            8L * 1024L * 1024L * 1024L,
            WizardUmlRootVolumePolicy.minimumBytes("arch"),
        )
    }

    @Test
    fun almalinuxNetworkProjectionExposesDnfPackageManager() {
        val model = InstanceCreationWizardModel("almalinux", "9.9", profile)
        val state = WizardUiState.of(model, WizardFacts(distroCandidateValidationEnabled = true))
        assertEquals("AlmaLinux DNF", state.network.packageManagerLabel)
        assertEquals("/etc/dnf/dnf.conf", state.network.packageManagerConfigPath)

        // 非候选发行版保持既有布局：不额外渲染包管理器行。
        val ubuntu = WizardUiState.of(InstanceCreationWizardModel("ubuntu", "24.04", profile), WizardFacts())
        assertNull(ubuntu.network.packageManagerLabel)
        assertNull(ubuntu.network.packageManagerConfigPath)
    }

    @Test
    fun rockyWizardSelectsTheSystemdSeedOnlyForTheQualifiedUmlStrategy() {
        val model = InstanceCreationWizardModel("rocky", "9.6", profile)
        val qa = WizardFacts(
            deviceFloor = compliantFloor,
            umlPreflight = readyPreflight,
            isolatedQaFullProfileEnabled = true,
            distroCandidateValidationEnabled = true,
        )
        val qemu = WizardUiState.of(model, qa).hardware.executionStrategy
        assertEquals("9.6", WizardController.resolveEffectiveManifest("rocky", qemu)?.version())

        model.selectExecutionStrategy(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL)
        val rpm = WizardUiState.of(model, qa)
        assertTrue(rpm.hardware.executionStrategy!!.notice.contains("Rocky Linux 9.9 候选"))
        assertEquals("Rocky Linux DNF", rpm.network.packageManagerLabel)
        assertFalse(rpm.startup.sudoSupported)
        assertEquals(
            "Rocky-9.9-20261112.0.aarch64-uml-systemd-rootfs.tar.gz",
            WizardController.resolveEffectiveManifest("rocky", rpm.hardware.executionStrategy)?.rootfsFileName(),
        )
        val regular = WizardUiState.of(model, qa.copy(distroCandidateValidationEnabled = false))
        assertFalse(regular.hardware.executionStrategy!!.umlSelectable)
        assertEquals("9.6", WizardController.resolveEffectiveManifest("rocky", regular.hardware.executionStrategy)?.version())
    }
}
