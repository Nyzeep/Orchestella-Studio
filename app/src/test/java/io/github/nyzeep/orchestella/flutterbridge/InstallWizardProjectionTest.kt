package io.github.nyzeep.orchestella.flutterbridge

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.InstanceCreationWizardModel.CreationStep
import io.github.nyzeep.orchestella.R
import io.github.nyzeep.orchestella.runtime.capability.GpuCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.capability.ExecutionStrategyAdmissionEvaluator
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.ui.screens.wizard.WizardController
import io.github.nyzeep.orchestella.ui.screens.wizard.WizardController.AuthDialog
import io.github.nyzeep.orchestella.ui.screens.wizard.WizardQualifiedQaFixture
import io.github.nyzeep.orchestella.ui.screens.wizard.WizardUiState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "zh-rCN")
class InstallWizardProjectionTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private fun WizardUiState.snapshot() =
        installationSnapshot(context, storage.diskSizeGb.toString(), null, AuthDialog.None)

    @Test fun explicitQemuSurvivesBackAndForwardDuringUmlPreflight() {
        val model = WizardQualifiedQaFixture.model(CreationStep.STEP_STARTUP_TASKS)
        val facts = WizardQualifiedQaFixture.facts.copy(umlPreflight = null)
        val pending = WizardUiState.of(model, facts)
        assertFalse(pending.canProceed)
        assertEquals(true, pending.snapshot()["pending"])
        assertNull(pending.snapshot()["engine"])
        model.selectExecutionStrategy(ExecutionStrategy.SOFTWARE_VIRTUALIZATION)
        model.goToStep(CreationStep.STEP_NETWORK_MIRROR)
        assertEquals(2, WizardUiState.of(model, facts).snapshot()["step"])
        model.goToStep(CreationStep.STEP_STARTUP_TASKS)
        for (current in listOf(facts, WizardQualifiedQaFixture.facts)) {
            val state = WizardUiState.of(model, current)
            assertTrue(state.canProceed)
            val snapshot = state.snapshot()
            assertEquals(3, snapshot["step"])
            assertEquals(false, snapshot["pending"])
            assertEquals("SOFTWARE_VIRTUALIZATION", snapshot["strategy"])
            assertTrue(snapshot["engine"].toString().contains("QEMU"))
        }
    }

    @Test fun gpuPreflightDoesNotPromiseRunningHardwareAcceleration() {
        val facts = WizardQualifiedQaFixture.facts.copy(
            umlGpuCapability = UmlGpuCapabilityEvaluator.Assessment(
                true, true, UmlGpuCapabilityEvaluator.Tier.BASIC_3D, false, "", "",
            ),
        )
        val snapshot = WizardUiState.of(WizardQualifiedQaFixture.model(), facts).snapshot()
        assertEquals("USER_MODE_KERNEL", snapshot["strategy"])
        val engine = snapshot["engine"].toString()
        assertTrue(engine.contains("Vulkan 宿主预检通过 · 基础 3D 待验证"))
        assertFalse(engine.contains("GPU 硬件加速"))
    }

    @Test fun gpuDriverAndDeviceModelHaveDistinctFallbacks() {
        fun note(native: Boolean, device: Boolean) =
            wizardGpuNoteRes(GpuCapabilityEvaluator.evaluate(native, device))
        assertEquals(R.string.wizard_gpu_note_available, note(true, true))
        assertEquals(R.string.wizard_gpu_note_unavailable, note(false, true))
        assertEquals(R.string.wizard_gpu_note_unavailable, note(false, false))
        assertEquals(R.string.wizard_gpu_note_device_model_unsupported, note(true, false))
        val model = WizardQualifiedQaFixture.model(CreationStep.STEP_HARDWARE)
        model.selectExecutionStrategy(ExecutionStrategy.SOFTWARE_VIRTUALIZATION)
        val hardware = WizardUiState.of(model, WizardQualifiedQaFixture.facts).snapshot()
        assertEquals(context.getString(R.string.wizard_gpu_note_unavailable), hardware["gpuNote"])
    }

    @Test fun ubuntu2604CandidateProjectsResoluteDownloadWithoutLabelingUbuntu2404AsQa() {
        val base = WizardUiState.of(WizardQualifiedQaFixture.model(), WizardQualifiedQaFixture.facts)
        val qa26State = base.copy(
            storage = base.storage.copy(selectedDistroId = "ubuntu"),
            distroVersion = "26.04.1",
        )
        val qa26Snapshot = qa26State.snapshot()
        assertEquals("ubuntu-26.04", qa26Snapshot["distro"])
        assertEquals("26.04.1", qa26Snapshot["umlCandidateVersion"])
        assertEquals("resolute", qa26Snapshot["umlCandidateCodename"])
        assertEquals("tar.xz", qa26Snapshot["umlCandidateArchiveFormat"])
        assertEquals(false, qa26Snapshot["umlCandidateLocalImportOnly"])
        assertEquals("ubuntu-26.04-server-cloudimg-arm64-root.tar.xz", qa26Snapshot["umlCandidateArchiveName"])
        assertEquals("ba571e764a70", qa26Snapshot["umlCandidateShaPrefix"])

        val legacy24State = base.copy(
            storage = base.storage.copy(selectedDistroId = "ubuntu"),
            distroVersion = "24.04",
        )
        val legacy24Snapshot = legacy24State.snapshot()
        assertEquals("ubuntu", legacy24Snapshot["distro"])
        assertNull(legacy24Snapshot["umlCandidateVersion"])
        assertNull(legacy24Snapshot["umlCandidateCodename"])
        assertEquals(false, legacy24Snapshot["umlCandidateLocalImportOnly"])
        assertNull(legacy24Snapshot["umlCandidateArchiveName"])
        assertEquals(false, legacy24Snapshot["umlCandidateCacheReady"])
    }

    @Test fun voidInitialSelectionAndDistroSwitchDropInheritedSudo() {
        val model = io.github.nyzeep.orchestella.InstanceCreationWizardModel(
            distroId = "void",
            distroVersion = "20250202-musl",
            hardwareProfile = WizardQualifiedQaFixture.model().hardwareProfile,
            initialStep = CreationStep.STEP_STARTUP_TASKS,
        )
        for ((previous, expected) in listOf("root" to "orchdev", "voiddev" to "voiddev")) {
            model.updateGuestIdentityDraft(previous, "work", true)
            WizardController.applyInstallDefaults(model, publicProfile = false, isolatedQa = true)
            assertEquals(expected, model.guestUsernameDraft)
            assertFalse(model.guestSudoDraft)
            assertEquals("work", model.guestHostnameDraft)
        }
        // Management is still an explicit choice after selecting a new disk.
        model.updateGuestIdentityDraft("voiddev", "work", true)
        assertTrue(model.guestSudoDraft)
    }

    @Test fun voidMuslIsUmlOnlyWithNativeRepositoryAndIndependentCache() {
        val model = io.github.nyzeep.orchestella.InstanceCreationWizardModel(
            distroId = "void",
            distroVersion = "20250202-musl",
            hardwareProfile = WizardQualifiedQaFixture.model().hardwareProfile,
            initialStep = CreationStep.STEP_STARTUP_TASKS,
        )
        val facts = WizardQualifiedQaFixture.facts.copy(distroCandidateValidationEnabled = true)
        model.updateGuestIdentityDraft("voiddev", "work", false)
        val state = WizardUiState.of(model, facts)
        val snapshot = state.snapshot()
        assertEquals("void", snapshot["distro"])
        assertEquals("voiddev", snapshot["terminalUser"])
        assertEquals(false, snapshot["sudo"])
        assertTrue(snapshot["sudoLabel"].toString().contains("默认关闭"))
        assertTrue(snapshot["firstBootHint"].toString().contains("无法创建实例"))
        assertTrue(snapshot["firstBootHint"].toString().contains("无法确认是否有更新"))
        assertTrue(snapshot["firstBootHint"].toString().contains("XBPS 自更新需另行确认"))
        assertEquals("USER_MODE_KERNEL", snapshot["strategy"])
        assertEquals(listOf("USER_MODE_KERNEL"), snapshot["strategies"])
        assertEquals("Void XBPS (musl)", snapshot["manager"])
        assertEquals("/usr/share/xbps.d/00-repository-main.conf", snapshot["managerPath"])
        assertEquals("void-aarch64-musl-ROOTFS-20250202.tar.xz", snapshot["umlCandidateArchiveName"])
        assertEquals("8f66e05401a9", snapshot["umlCandidateShaPrefix"])
        assertEquals(false, snapshot["umlCandidateCacheReady"])
        assertEquals(false, snapshot["umlCandidateLocalImportOnly"])
        assertEquals(4, state.storage.minimumDiskGb)
        assertEquals("void", state.storage.selectedDistro?.id)
        for (blocked in listOf(facts.copy(umlPreflight = null), facts.copy(distroCandidateValidationEnabled = false),
            facts.copy(isolatedQaFullProfileEnabled = false, publicFullProfileEnabled = true))) {
            val denied = WizardUiState.of(model, blocked)
            assertNull(denied.snapshot()["strategy"])
            assertFalse(denied.canProceed)
        }
    }

    @Test fun explicitPublicVersionsRequireReadyFull4kAndNeverOfferOtherEngines() {
        val public = WizardQualifiedQaFixture.facts.copy(
            publicFullProfileEnabled = true, isolatedQaFullProfileEnabled = false,
        )
        for ((id, version, alias) in listOf(
            Triple("ubuntu", "26.04.1", "ubuntu-26.04"), Triple("fedora", "45", "fedora-45"),
        )) {
            val model = io.github.nyzeep.orchestella.InstanceCreationWizardModel(
                id, version, WizardQualifiedQaFixture.model().hardwareProfile, CreationStep.STEP_STARTUP_TASKS,
            )
            model.updateGuestIdentityDraft("orchdev", "work", true)
            model.selectExecutionStrategy(ExecutionStrategy.SOFTWARE_VIRTUALIZATION)
            val state = WizardUiState.of(model, public)
            val snapshot = state.snapshot()
            assertTrue(state.deviceFloorRefusal, state.canProceed)
            assertEquals(alias, snapshot["distro"])
            assertEquals(alias, state.storage.selectedDistro?.id)
            assertEquals(listOf("USER_MODE_KERNEL"), snapshot["strategies"])
            assertEquals("orchdev", snapshot["terminalUser"])
            assertEquals(version, snapshot["umlCandidateVersion"])
            assertTrue(snapshot["firstBootHint"].toString().contains("工作站实例卡查看进度"))
            assertFalse(state.startup.podmanEnabled || state.startup.editorEnabled || state.startup.desktopAfterBoot)
            assertNull(state.hardware.umlGpu)
            if (id == "fedora") {
                assertEquals("Fedora-45-1.4-aarch64-uml-rootfs.tar.gz", snapshot["umlCandidateArchiveName"])
                assertEquals("21506706d0e7", snapshot["umlCandidateShaPrefix"])
                assertEquals("tar.gz", snapshot["umlCandidateArchiveFormat"])
                assertFalse(state.startup.sudoSupported)
                assertTrue(snapshot["sudoLabel"].toString().contains("不为普通用户配置"))
            } else {
                assertTrue(snapshot["sudoLabel"].toString().contains("免密"))
                assertFalse(snapshot["sudoLabel"].toString().contains("默认关闭"))
                assertEquals("Ubuntu 26.04.1 APT (Deb822)", snapshot["manager"])
                assertTrue(snapshot["firstBootHint"].toString().contains("6–7"))
            }
            for (denied in listOf(
                public.copy(publicFullProfileEnabled = false), public.copy(deviceFloor = null),
                public.copy(umlPreflight = null), public.copy(promotionEvidence = null),
                public.copy(umlPreflight = ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.ASSETS_MISSING, 4096, 1L, "载荷缺失")),
            ) + listOf(-1, 0, 8192, 16384).map {
                public.copy(umlPreflight = ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
                    ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY, it, 1L, ""))
            }) {
                val refused = WizardUiState.of(model, denied)
                assertFalse(refused.canProceed)
                assertNull(refused.snapshot()["strategy"])
                assertFalse(refused.deviceFloorRefusal.isNullOrBlank())
            }
        }
    }

    @Test fun buildChannelSelectorsRetainExistingFamiliesAndRestrictVoidToDedicatedQa() {
        val isolated = io.github.nyzeep.orchestella.BuildConfig.IS_ISOLATED_QA_BUILD
        val full = io.github.nyzeep.orchestella.BuildConfig.UML_BUNDLED_FULL_PROFILE
        val app = io.github.nyzeep.orchestella.BuildConfig.APPLICATION_ID
        val qaMatrix = isolated && app.substringAfterLast('.') in setOf("w0211", "w03", "w04")
        fun offered(id: String) =
            io.github.nyzeep.orchestella.ui.screens.wizard.WizardController.isKnownWizardDistro(id)
        assertTrue(offered("ubuntu"))
        assertTrue(offered("fedora"))
        assertEquals(full && (!isolated || qaMatrix), offered("ubuntu-26.04"))
        assertEquals(full && (!isolated || qaMatrix || app.endsWith(".qa.w0209")), offered("fedora-45"))
        assertEquals(full && qaMatrix, offered("void"))
        assertFalse(offered("fedora-46"))
        assertFalse(offered("ubuntu-26.04.2"))
    }

    @Test fun ubuntu2604WizardStateProjectsOptInQaCandidateAndFourGibMinimum() {
        val model26 = io.github.nyzeep.orchestella.InstanceCreationWizardModel(
            distroId = "ubuntu",
            distroVersion = "26.04.1",
            hardwareProfile = WizardQualifiedQaFixture.model().hardwareProfile,
            initialStep = CreationStep.STEP_STARTUP_TASKS,
        )
        val qaFacts = WizardQualifiedQaFixture.facts.copy(
            isolatedQaFullProfileEnabled = true,
            distroCandidateValidationEnabled = true,
        )
        val state = WizardUiState.of(model26, qaFacts)
        val ready = io.github.nyzeep.orchestella.DistroCreatabilityProjection.VerificationState.VERIFIED_READY
        val ubuntu = io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog.ubuntu2604CloudImg()
        val noble = io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog.ubuntuUmlFull()
        for (file in listOf(noble.rootfsFileName(), ubuntu.rootfsFileName())) {
            val cached = WizardUiState.of(model26, qaFacts.copy(inputs = mapOf(file to ready)))
            assertEquals(file == ubuntu.rootfsFileName(), cached.snapshot()["umlCandidateCacheReady"])
        }
        val strategy = state.hardware.executionStrategy!!
        assertEquals(
            io.github.nyzeep.orchestella.runtime.capability.ExecutionStrategyAdmissionEvaluator.OfferMode.OPT_IN,
            strategy.offerMode,
        )
        assertEquals(ExecutionStrategy.USER_MODE_KERNEL, strategy.defaultStrategy)
        assertEquals(listOf(ExecutionStrategy.USER_MODE_KERNEL), strategy.selectableStrategies)
        assertEquals("full-smp-arm64", strategy.kernelProfileFor(strategy.selectedStrategy))
        assertEquals(ExecutionStrategy.USER_MODE_KERNEL, strategy.creationExecutionIdentity.strategy().strategy())
        for (unqualified in listOf(
            qaFacts.copy(umlPreflight = null),
            qaFacts.copy(isolatedQaFullProfileEnabled = false, publicFullProfileEnabled = false),
            qaFacts.copy(distroCandidateValidationEnabled = false),
        )) {
            val refused = WizardUiState.of(model26, unqualified)
            assertFalse(refused.canProceed)
            assertNull(refused.snapshot()["strategy"])
        }
        model26.selectExecutionStrategy(ExecutionStrategy.SOFTWARE_VIRTUALIZATION)
        val oldDraft = model26.saveDraft()
        val restored = io.github.nyzeep.orchestella.InstanceCreationWizardModel.restoreDraft(
            oldDraft, model26.hardwareProfile, mapOf("ubuntu" to "26.04.1"),
        ) { 0 }
        assertEquals("USER_MODE_KERNEL", WizardUiState.of(restored, qaFacts).snapshot()["strategy"])
        assertThrows(IllegalArgumentException::class.java) {
            io.github.nyzeep.orchestella.InstanceCreationWizardModel.restoreDraft(
                oldDraft, model26.hardwareProfile, mapOf("ubuntu" to "24.04"),
            ) { 0 }
        }
        val payload = io.github.nyzeep.orchestella.FirstBootProvisionPipeline.create(
            "ubuntu", restored.distroVersion, restored.selectedMirror, false,
        )
        assertEquals("ubuntu.sources", payload.mirrorConfigFileName())
        assertTrue(String(payload.mirrorConfigFileContent()).contains("Signed-By:"))
        assertTrue(strategy.notice.contains("Ubuntu 26.04.1 LTS (resolute)"))
        assertFalse(strategy.notice.contains("已通过 4 KB 物理设备的 UML 完整档隔离 QA 验证"))
        assertTrue(state.storage.distroOptions.any { it.id == "ubuntu-26.04" })
        assertEquals("ubuntu-26.04", state.storage.selectedDistro?.id)
        assertFalse(
            io.github.nyzeep.orchestella.ui.screens.wizard.WizardDistroCatalog
                .optionsFor(includeAlpine = false)
                .any { it.id == "ubuntu-26.04" },
        )
        model26.selectExecutionStrategy(ExecutionStrategy.USER_MODE_KERNEL)
        val umlState = WizardUiState.of(model26, qaFacts)
        assertEquals(4, umlState.storage.minimumDiskGb)
        assertEquals(
            4L * 1024L * 1024L * 1024L,
            io.github.nyzeep.orchestella.ui.screens.wizard.WizardUmlRootVolumePolicy
                .minimumBytes("ubuntu", "26.04.1"),
        )
        assertNull(
            io.github.nyzeep.orchestella.ui.screens.wizard.WizardUmlRootVolumePolicy
                .minimumBytes("ubuntu", "24.04"),
        )
        val snapshot = umlState.snapshot()
        assertEquals("ubuntu-26.04", snapshot["distro"])
        assertEquals("resolute", snapshot["umlCandidateCodename"])
        assertEquals("tar.xz", snapshot["umlCandidateArchiveFormat"])
        assertEquals(false, snapshot["umlCandidateLocalImportOnly"])
    }
}
