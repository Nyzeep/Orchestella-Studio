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

    @Test fun ubuntu2604CandidateProjectsResoluteLocalImportWithoutLabelingUbuntu2404AsQa() {
        val base = WizardUiState.of(WizardQualifiedQaFixture.model(), WizardQualifiedQaFixture.facts)
        val qa26State = base.copy(
            storage = base.storage.copy(selectedDistroId = "ubuntu"),
            distroVersion = "26.04.1",
        )
        val qa26Snapshot = qa26State.snapshot()
        assertEquals("26.04.1", qa26Snapshot["umlCandidateVersion"])
        assertEquals("resolute", qa26Snapshot["umlCandidateCodename"])
        assertEquals("tar.xz", qa26Snapshot["umlCandidateArchiveFormat"])
        assertEquals(true, qa26Snapshot["umlCandidateLocalImportOnly"])

        val legacy24State = base.copy(
            storage = base.storage.copy(selectedDistroId = "ubuntu"),
            distroVersion = "24.04",
        )
        val legacy24Snapshot = legacy24State.snapshot()
        assertNull(legacy24Snapshot["umlCandidateVersion"])
        assertNull(legacy24Snapshot["umlCandidateCodename"])
        assertEquals(false, legacy24Snapshot["umlCandidateLocalImportOnly"])
    }
}
