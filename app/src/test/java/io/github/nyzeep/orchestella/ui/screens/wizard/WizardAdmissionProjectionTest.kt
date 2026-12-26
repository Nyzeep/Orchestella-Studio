package io.github.nyzeep.orchestella.ui.screens.wizard

import io.github.nyzeep.orchestella.HostHardwareProfile
import io.github.nyzeep.orchestella.InstanceCreationWizardModel
import io.github.nyzeep.orchestella.UmlReleaseEvidenceCatalog
import io.github.nyzeep.orchestella.runtime.capability.AvfCapabilityEvaluator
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
    fun currentRepositoryEvidenceUnlocks4kOptInWhileKeeping16kFailClosed() {
        val current = UmlReleaseEvidenceCatalog.current()
        assertTrue(current.phase1SignedOff())
        assertTrue(current.host4kMatrixPassed())
        assertFalse(current.host16kMatrixPassed())
        assertEquals(setOf(4096), current.verifiedHostPageSizes())
        assertEquals("ACR-20261123", current.acrReference())
        assertNotNull(current.coldProvisioned())
        assertNotNull(current.warmBoot())
        assertTrue(current.coldProvisioned()!!.speedupOverQemuRatio() >= 0.80)
        assertTrue(current.warmBoot()!!.speedupOverQemuRatio() >= 0.80)

        // 4 KB physical host unlocks Alpine UML fast-profile as OPT_IN (default stays QEMU when not UML-only).
        val alpine4k = InstanceCreationWizardModel("alpine", "3.22.2", profile)
        val state4k = WizardUiState.of(
            alpine4k,
            WizardFacts(
                availableBytes = 32L * 1024L * 1024L * 1024L,
                deviceFloor = compliantFloor,
                promotionEvidence = current,
                umlPreflight = readyPreflight,
                allowConditionalRecommendation = false,
            ),
        )
        val strategy4k = state4k.hardware.executionStrategy!!
        assertEquals(ExecutionStrategyAdmissionEvaluator.OfferMode.OPT_IN, strategy4k.offerMode)
        assertTrue(strategy4k.umlSelectable)
        assertEquals(FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION, strategy4k.selectedStrategy)
        assertEquals(ExecutionPolicyContract.PreflightCode.READY, strategy4k.preflightCode)

        // 16 KB physical host remains strictly LOCKED & fail-closed on QEMU.
        val host16kPreflight = ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
            ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
            16384,
            18L,
            "ready-16k",
        )
        val alpine16k = InstanceCreationWizardModel("alpine", "3.22.2", profile)
        val state16k = WizardUiState.of(
            alpine16k,
            WizardFacts(
                availableBytes = 32L * 1024L * 1024L * 1024L,
                deviceFloor = compliantFloor,
                promotionEvidence = current,
                umlPreflight = host16kPreflight,
                allowConditionalRecommendation = true,
            ),
        )
        val strategy16k = state16k.hardware.executionStrategy!!
        assertEquals(ExecutionStrategyAdmissionEvaluator.OfferMode.LOCKED, strategy16k.offerMode)
        assertFalse(strategy16k.umlSelectable)
        assertEquals(FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION, strategy16k.selectedStrategy)
        assertEquals(ExecutionPolicyContract.PreflightCode.PROMOTION_GATE_LOCKED, strategy16k.preflightCode)
        assertTrue(strategy16k.notice.contains("4 KB"))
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
    fun releaseEvidenceUnlocks4kFastProfileAndKeeps16kLocked() {
        val alpine = InstanceCreationWizardModel("alpine", "3.22.2", profile)
        val facts4k = WizardFacts(
            availableBytes = 32L * 1024L * 1024L * 1024L,
            deviceFloor = compliantFloor,
            umlPreflight = readyPreflight,
            promotionEvidence = UmlReleaseEvidenceCatalog.current(),
            allowConditionalRecommendation = false,
            umlFastProfileEnabled = true,
        )
        val state4k = WizardUiState.of(alpine, facts4k)
        val strategy4k = requireNotNull(state4k.hardware.executionStrategy)
        assertTrue(strategy4k.umlSelectable)
        assertEquals(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL, strategy4k.selectedStrategy)
        assertEquals(
            listOf(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL),
            strategy4k.selectableStrategies,
        )
        val resolvedAlpine = WizardController.resolveEffectiveManifest("alpine", strategy4k)
        assertEquals(
            io.github.nyzeep.orchestella.runtime.distro.OfficialAlpineCatalog.alpineUmlFast().rootfsFileName(),
            resolvedAlpine?.rootfsFileName(),
        )

        val preflight16k = ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
            ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
            16384,
            18L,
            "ready-16k",
        )
        val facts16k = facts4k.copy(umlPreflight = preflight16k, allowConditionalRecommendation = true)
        for (snapshot in listOf(facts16k, facts16k.copy(isolatedQaFullProfileEnabled = true))) {
            val strategy = requireNotNull(WizardUiState.of(alpine, snapshot).hardware.executionStrategy)
            assertFalse(strategy.umlSelectable)
            assertEquals(FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION, strategy.selectedStrategy)
            assertTrue(strategy.selectableStrategies.isEmpty())
            assertNull(WizardUiState.recommendExecutionStrategy(alpine, snapshot)?.strategy)
        }
    }

    @Test
    fun oldAndroidExplainsUmlRestrictionAndKeepsOnlyRealQemuChoices() {
        val facts = WizardFacts(
            deviceFloor = compliantFloor,
            promotionEvidence = UmlReleaseEvidenceCatalog.current(),
            publicFullProfileEnabled = true,
            umlPreflight = ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.UNAVAILABLE,
                4096, 5L, "独立 UML 需要 Android 11（API 30）或更高版本",
            ),
        )
        val debian = WizardUiState.of(InstanceCreationWizardModel("debian", "13", profile), facts)
        val strategy = requireNotNull(debian.hardware.executionStrategy)
        assertFalse(strategy.umlSelectable)
        assertTrue(strategy.notice.contains("API 30"))
        assertTrue(debian.storage.distroOptions.none { it.id == "alpine" })
        val alpine = InstanceCreationWizardModel(
            "alpine", "3.22.2", profile, InstanceCreationWizardModel.CreationStep.STEP_STARTUP_TASKS,
        )
        val blocked = WizardUiState.of(alpine, facts.copy(umlFastProfileEnabled = true))
        assertFalse(blocked.canProceed)
        assertTrue(requireNotNull(blocked.deviceFloorRefusal).contains("API 30"))
    }

    @Test
    fun fullProfileCreationWaitsOnlyUntilPreflightReturns() {
        val model = InstanceCreationWizardModel(
            "debian", "13", profile, InstanceCreationWizardModel.CreationStep.STEP_STARTUP_TASKS,
        )
        val pending = WizardFacts(
            deviceFloor = compliantFloor,
            promotionEvidence = UmlReleaseEvidenceCatalog.current(),
            isolatedQaFullProfileEnabled = true,
        )
        val qemu = FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION

        assertFalse(WizardUiState.of(model, pending).canProceed)
        assertNull(WizardUiState.recommendExecutionStrategy(model, pending)?.strategy)

        val incomplete = pending.copy(
            umlPreflight = ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.INCOMPLETE,
                -1, 18L, "检查未确认可用",
            ),
        )
        val completed = WizardUiState.of(model, incomplete)
        val strategy = requireNotNull(completed.hardware.executionStrategy)
        assertTrue(completed.canProceed)
        assertFalse(strategy.umlSelectable)
        assertEquals(qemu, strategy.creationExecutionIdentity.strategy().strategy())
        assertTrue(strategy.notice, strategy.notice.contains("预检未确认可用"))
        assertEquals(qemu, WizardUiState.recommendExecutionStrategy(model, incomplete)?.strategy)

        model.selectExecutionStrategy(qemu)
        assertTrue(WizardUiState.of(model, pending).canProceed)
        val ready = WizardUiState.of(model, pending.copy(umlPreflight = readyPreflight))
        assertEquals(qemu, ready.hardware.executionStrategy?.creationExecutionIdentity?.strategy()?.strategy())
    }

    @Test
    fun fullProfileFallsBackWithTheReasonForTheCurrentHostOrWorkload() {
        val debian = InstanceCreationWizardModel("debian", "13", profile)
        val qa = WizardFacts(
            deviceFloor = compliantFloor,
            umlPreflight = readyPreflight,
            isolatedQaFullProfileEnabled = true,
        )
        val host16k = ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
            ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
            16384,
            18L,
            "ready",
        )
        val emulator = DeviceCapabilityEvaluator.evaluate(
            DeviceCapabilityEvaluator.DeviceProfile(35, listOf("arm64-v8a"), 8L shl 30, true),
        )
        val recommendation = requireNotNull(WizardUiState.recommendExecutionStrategy(debian, qa))
        assertEquals(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL, recommendation.strategy)
        assertEquals("full-smp-arm64", recommendation.kernelProfile)
        assertTrue(recommendation.reason, recommendation.reason.contains("Debian Stable 13"))
        for ((facts, reason) in listOf(
            qa.copy(isolatedQaFullProfileEnabled = false, publicFullProfileEnabled = false) to "未内置 UML 完整档",
            qa.copy(umlPreflight = host16k) to "16 KB",
            qa.copy(isolatedQaFullProfileEnabled = false, publicFullProfileEnabled = true, umlPreflight = host16k) to "16 KB",
            qa.copy(deviceFloor = emulator) to "模拟器",
            qa.copy(isolatedQaFullProfileEnabled = false, publicFullProfileEnabled = true, deviceFloor = emulator) to "模拟器",
        )) {
            val strategy = requireNotNull(WizardUiState.of(debian, facts).hardware.executionStrategy)
            assertEquals(FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION, strategy.selectedStrategy)
            assertFalse(strategy.umlSelectable)
            assertTrue(strategy.notice, strategy.notice.contains(reason))
        }

        // 4 KB public build with bundled full-profile offers OPT_IN while keeping QEMU default.
        val publicFullFacts = qa.copy(
            isolatedQaFullProfileEnabled = false,
            publicFullProfileEnabled = true,
            promotionEvidence = UmlReleaseEvidenceCatalog.current(),
        )
        val missingEvidence = WizardUiState.of(debian, publicFullFacts.copy(promotionEvidence = null))
        assertFalse(requireNotNull(missingEvidence.hardware.executionStrategy).umlSelectable)
        val publicDefault = requireNotNull(WizardUiState.of(debian, publicFullFacts).hardware.executionStrategy)
        assertEquals(ExecutionStrategyAdmissionEvaluator.OfferMode.OPT_IN, publicDefault.offerMode)
        assertEquals(FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION, publicDefault.defaultStrategy)
        assertEquals(FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION, publicDefault.selectedStrategy)
        assertTrue(publicDefault.umlSelectable)

        val debianOptIn = InstanceCreationWizardModel("debian", "13", profile).apply {
            selectExecutionStrategy(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL)
        }
        val debianManifest = io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry
            .getInstance().require("debian")
        val optedInState = WizardUiState.of(
            debianOptIn,
            publicFullFacts.copy(
                availableBytes = 32L * 1024L * 1024L * 1024L,
                storageKnown = true,
                inputs = mapOf(
                    debianManifest.rootfsFileName() to
                        io.github.nyzeep.orchestella.DistroCreatabilityProjection.VerificationState.VERIFIED_READY,
                ),
            ),
        )
        val optedInStrategy = requireNotNull(optedInState.hardware.executionStrategy)
        assertEquals(FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL, optedInStrategy.selectedStrategy)
        assertEquals(
            io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
            optedInStrategy.resolvedUmlKernelProfile,
        )
        assertEquals(AvailabilityTier.Verified, optedInState.availability.tier)

        debian.setOptionalProfiles(desktop = true, podman = false, editor = false)
        val desktop = requireNotNull(WizardUiState.of(debian, qa).hardware.executionStrategy)
        assertEquals(FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION, desktop.selectedStrategy)
        assertFalse(desktop.umlSelectable)
        assertTrue(desktop.notice, desktop.notice.contains("图形桌面"))
    }

    @Test
    fun fullProfileFallbackDefaultsToQemuButKeepsAnAdmittedAvfChoice() {
        val debian = InstanceCreationWizardModel("debian", "13", profile).apply { updateCpuCores(1) }
        val qa = WizardFacts(
            deviceFloor = compliantFloor,
            umlPreflight = readyPreflight,
            isolatedQaFullProfileEnabled = true,
            avf = WizardAvfFacts(AvfCapabilityEvaluator.AvfStatus.READY, "", "", ""),
        )
        val host16k = ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
            ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY, 16384, 18L, "",
        )
        val qemu = FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION
        val avf = FullLinuxContract.ExecutionStrategy.HARDWARE_VIRTUALIZATION
        for (facts in listOf(qa.copy(isolatedQaFullProfileEnabled = false), qa.copy(umlPreflight = host16k))) {
            val strategy = requireNotNull(WizardUiState.of(debian, facts).hardware.executionStrategy)
            assertEquals(qemu, strategy.defaultStrategy)
            assertEquals(qemu, strategy.creationExecutionIdentity.strategy().strategy())
            assertTrue(avf in strategy.selectableStrategies)
        }

        debian.setOptionalProfiles(desktop = true, podman = false, editor = false)
        assertEquals(qemu, WizardUiState.of(debian, qa).hardware.executionStrategy?.selectedStrategy)
        debian.selectExecutionStrategy(avf)
        val explicitAvf = requireNotNull(WizardUiState.of(debian, qa).hardware.executionStrategy)
        assertEquals(avf, explicitAvf.selectedStrategy)
        assertTrue(explicitAvf.creationExecutionIdentity.isLegacyAbsent)

        val alpine = InstanceCreationWizardModel("alpine", "3.22.2", profile).apply { updateCpuCores(1) }
        val automaticAvf = requireNotNull(WizardUiState.of(alpine, qa).hardware.executionStrategy)
        assertEquals(avf, automaticAvf.defaultStrategy)
        assertTrue(automaticAvf.creationExecutionIdentity.strategy().isAbsent)
    }

    @Test
    fun explicitQemuKeepsTheUserCpuAndStaysSelectedWhenUmlBecomesIneligible() {
        val debian = InstanceCreationWizardModel("debian", "13", profile).apply {
            updateCpuCores(1)
            selectExecutionStrategy(FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION)
        }
        val qa = WizardFacts(
            deviceFloor = compliantFloor,
            umlPreflight = readyPreflight,
            isolatedQaFullProfileEnabled = true,
            cpuCoresEdited = true,
            avf = WizardAvfFacts(AvfCapabilityEvaluator.AvfStatus.READY, "", "", ""),
        )
        val qualifiedState = WizardUiState.of(debian, qa)
        assertEquals(FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
            qualifiedState.hardware.executionStrategy?.selectedStrategy)
        assertEquals(1, qualifiedState.hardware.cpuCores)

        debian.setOptionalProfiles(desktop = true, podman = false, editor = false)
        val desktopState = WizardUiState.of(debian, qa)
        val compatible = requireNotNull(desktopState.hardware.executionStrategy)
        assertEquals(FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION, compatible.selectedStrategy)
        assertEquals(FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
            compatible.creationExecutionIdentity.strategy().strategy())
        assertEquals(1, desktopState.hardware.cpuCores)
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
    fun fedora45RequiresSeparateSelectionWhileTheDefaultRemains43() {
        assertEquals(
            "前沿技术 · RPM 生态 · Fedora 43",
            WizardDistroCatalog.official.first { it.id == "fedora" }.tag,
        )
        assertEquals(
            "43",
            io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry
                .getInstance().require("fedora").version(),
        )

        val model = InstanceCreationWizardModel("fedora", "45", profile)
        val candidateQa = WizardFacts(
            deviceFloor = compliantFloor,
            umlPreflight = readyPreflight,
            isolatedQaFullProfileEnabled = true,
            distroCandidateValidationEnabled = true,
        )
        val state = WizardUiState.of(model, candidateQa)
        assertTrue(state.hardware.executionStrategy!!.umlSelectable)
        assertTrue(state.hardware.executionStrategy!!.notice.contains("Fedora 45"))
        assertTrue(state.hardware.executionStrategy!!.notice.contains("SELinux"))
        val legacy = WizardUiState.of(InstanceCreationWizardModel("fedora", "43", profile), candidateQa)
        assertFalse(legacy.hardware.executionStrategy!!.umlSelectable)
        assertEquals("fedora", legacy.storage.selectedDistro?.id)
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

    @Test
    fun w0510StrategyMatrixCovers4k16kUnknownByQaStandardNewAndLegacy() {
        val qemu = FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION
        val uml = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL
        val currentEvidence = UmlReleaseEvidenceCatalog.current()

        // Public desktop and 16 KB sign-off remain fail-closed.
        assertFalse(io.github.nyzeep.orchestella.DesktopEntryPolicy.supportsDesktop())
        assertFalse(currentEvidence.host16kMatrixPassed())
        assertFalse(currentEvidence.verifiedHostPageSizes().contains(16384))

        // 1. 4096 + QA + New (Debian 13 & Ubuntu 24.04) -> UML full-profile recommended, QEMU still selectable.
        for ((distroId, version) in listOf("debian" to "13", "ubuntu" to "24.04")) {
            val model = InstanceCreationWizardModel(distroId, version, profile)
            val qa4kFacts = WizardFacts(
                availableBytes = 32L * 1024L * 1024L * 1024L,
                deviceFloor = compliantFloor,
                promotionEvidence = currentEvidence,
                umlPreflight = readyPreflight,
                isolatedQaFullProfileEnabled = true,
                allowConditionalRecommendation = true,
            )
            val qa4kStrategy = WizardUiState.of(model, qa4kFacts).hardware.executionStrategy!!
            assertEquals(uml, qa4kStrategy.defaultStrategy)
            assertEquals(uml, qa4kStrategy.selectedStrategy)
            assertTrue(qa4kStrategy.umlSelectable)
            assertTrue(qemu in qa4kStrategy.selectableStrategies)
            assertTrue(
                io.github.nyzeep.orchestella.DesktopEntryPolicy.resolveChannelReady(
                    isolatedQaBuild = true,
                    qaSwitchEnabled = true,
                    supportsRfbDisplay = true,
                ),
            )

            // 2a. 4096 + Standard (without full-profile bundle) -> fail-closed (QEMU default, UML not selectable, desktop closed).
            val standard4kUnbundled = WizardUiState.of(
                model,
                qa4kFacts.copy(isolatedQaFullProfileEnabled = false, publicFullProfileEnabled = false),
            ).hardware.executionStrategy!!
            assertFalse(standard4kUnbundled.umlSelectable)
            assertEquals(qemu, standard4kUnbundled.defaultStrategy)
            assertEquals(qemu, standard4kUnbundled.selectedStrategy)

            // 2b. 4096 + Standard (with full-profile bundle) -> OPT_IN with QEMU default, desktop stays closed.
            val standard4kBundled = WizardUiState.of(
                model,
                qa4kFacts.copy(isolatedQaFullProfileEnabled = false, publicFullProfileEnabled = true),
            ).hardware.executionStrategy!!
            assertEquals(ExecutionStrategyAdmissionEvaluator.OfferMode.OPT_IN, standard4kBundled.offerMode)
            assertTrue(standard4kBundled.umlSelectable)
            assertEquals(qemu, standard4kBundled.defaultStrategy)
            assertEquals(qemu, standard4kBundled.selectedStrategy)
            assertFalse(
                io.github.nyzeep.orchestella.DesktopEntryPolicy.resolveChannelReady(
                    isolatedQaBuild = false,
                    qaSwitchEnabled = true,
                    supportsRfbDisplay = true,
                ),
            )
        }

        // 3. 16384 + QA / Standard -> forced fail-closed fallback to QEMU with 16 KB explanation.
        val preflight16k = ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
            ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
            16384,
            15L,
            "16 KB host detected",
        )
        for (qaEnabled in listOf(true, false)) {
            for (distro in listOf("debian" to "13", "ubuntu" to "24.04", "alpine" to "3.22.2")) {
                val model = InstanceCreationWizardModel(distro.first, distro.second, profile)
                val strategy16k = WizardUiState.of(
                    model,
                    WizardFacts(
                        availableBytes = 32L * 1024L * 1024L * 1024L,
                        deviceFloor = compliantFloor,
                        promotionEvidence = currentEvidence,
                        umlPreflight = preflight16k,
                        isolatedQaFullProfileEnabled = qaEnabled,
                        publicFullProfileEnabled = !qaEnabled,
                        umlFastProfileEnabled = !qaEnabled,
                        allowConditionalRecommendation = true,
                    ),
                ).hardware.executionStrategy!!
                assertFalse("${distro.first} qa=$qaEnabled 16k must not select UML", strategy16k.umlSelectable)
                assertEquals(qemu, strategy16k.defaultStrategy)
                assertEquals(qemu, strategy16k.selectedStrategy)
                assertTrue(strategy16k.notice.isNotBlank())
            }
        }

        // 4. unknown (-1 / 0) + QA / Standard (even if status=READY) -> forced fail-closed fallback to QEMU.
        for (unknownSize in listOf(-1, 0)) {
            val unknownPreflight = ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
                unknownSize,
                10L,
                "unknown page size",
            )
            for (qaEnabled in listOf(true, false)) {
                val debian = InstanceCreationWizardModel("debian", "13", profile)
                val strategyUnknown = WizardUiState.of(
                    debian,
                    WizardFacts(
                        availableBytes = 32L * 1024L * 1024L * 1024L,
                        deviceFloor = compliantFloor,
                        promotionEvidence = currentEvidence,
                        umlPreflight = unknownPreflight,
                        isolatedQaFullProfileEnabled = qaEnabled,
                        allowConditionalRecommendation = true,
                    ),
                ).hardware.executionStrategy!!
                assertFalse("unknown=$unknownSize qa=$qaEnabled must lock UML", strategyUnknown.umlSelectable)
                assertEquals(qemu, strategyUnknown.defaultStrategy)
                assertEquals(qemu, strategyUnknown.selectedStrategy)
                assertTrue(strategyUnknown.notice.isNotBlank())
            }
        }

        // 5. Legacy (ABSENT_LEGACY & persisted explicit strategy) -> 100% preserved, zero silent rewrite.
        val legacyIdentity = ExecutionPolicyContract.InstanceExecutionIdentity.legacyAbsent()
        val legacyLaunch = ExecutionPolicyContract.evaluateLaunch(
            legacyIdentity,
            null,
            setOf(qemu),
            1_000L,
        )
        assertTrue(legacyLaunch.preflightVerdict().isAllowed)
        assertEquals(ExecutionPolicyContract.PreflightCode.LEGACY_DEFAULT_ROUTE, legacyLaunch.preflightVerdict().code())
        assertTrue(legacyIdentity.isLegacyAbsent)
        assertNull(legacyLaunch.resolvedStrategy())

        val explicitQemu = ExecutionPolicyContract.InstanceExecutionIdentity.explicit(
            qemu,
            io.github.nyzeep.orchestella.runtime.contract.StorageContract.RootVolumeFormat.RAW_SPARSE,
        )
        val explicitLaunch = ExecutionPolicyContract.evaluateLaunch(
            explicitQemu,
            null,
            setOf(qemu),
            1_000L,
        )
        assertTrue(explicitLaunch.preflightVerdict().isAllowed)
        assertEquals(qemu, explicitLaunch.resolvedStrategy())

        // 6. Platform AVF preflight READY does not equal AVF real-device product support.
        val avfModel = InstanceCreationWizardModel("ubuntu", "24.04", profile).apply {
            updateCpuCores(1)
            selectExecutionStrategy(FullLinuxContract.ExecutionStrategy.HARDWARE_VIRTUALIZATION)
        }
        val ubuntuManifest = io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog.ubuntu()
        val avfReadyState = WizardUiState.of(
            avfModel,
            WizardFacts(
                inputs = mapOf(
                    ubuntuManifest.rootfsFileName() to
                        io.github.nyzeep.orchestella.DistroCreatabilityProjection.VerificationState.VERIFIED_READY,
                ),
                availableBytes = 32L * 1024L * 1024L * 1024L,
                deviceFloor = compliantFloor,
                promotionEvidence = currentEvidence,
                umlPreflight = readyPreflight,
                isolatedQaFullProfileEnabled = false,
                avf = WizardAvfFacts(AvfCapabilityEvaluator.AvfStatus.READY, "", "", ""),
            ),
        )
        assertEquals(AvailabilityTier.Unavailable, avfReadyState.availability.tier)
        assertTrue(avfReadyState.availability.reason.contains("不代表真机签收"))
    }
}
