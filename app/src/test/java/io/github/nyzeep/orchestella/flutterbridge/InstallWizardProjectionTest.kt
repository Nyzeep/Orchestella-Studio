package io.github.nyzeep.orchestella.flutterbridge

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.InstanceCreationWizardModel.CreationStep
import io.github.nyzeep.orchestella.R
import io.github.nyzeep.orchestella.runtime.capability.GpuCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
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

    @Test fun voidMuslIsUmlOnlyWithNativeRepositoryAndIndependentCache() {
        val model = io.github.nyzeep.orchestella.InstanceCreationWizardModel(
            distroId = "void",
            distroVersion = "20250202-musl",
            hardwareProfile = WizardQualifiedQaFixture.model().hardwareProfile,
            initialStep = CreationStep.STEP_STARTUP_TASKS,
        )
        val facts = WizardQualifiedQaFixture.facts.copy(distroCandidateValidationEnabled = true)
        val state = WizardUiState.of(model, facts)
        val snapshot = state.snapshot()
        assertEquals("void", snapshot["distro"])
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
            qaFacts.copy(isolatedQaFullProfileEnabled = false, publicFullProfileEnabled = true),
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
