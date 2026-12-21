package io.github.nyzeep.orchestella.ui.screens.wizard

import io.github.nyzeep.orchestella.HostHardwareProfile
import io.github.nyzeep.orchestella.InstanceCreationWizardModel
import io.github.nyzeep.orchestella.InstanceCreationWizardModel.CreationStep
import io.github.nyzeep.orchestella.UmlReleaseEvidenceCatalog
import io.github.nyzeep.orchestella.runtime.capability.AvfCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.capability.DeviceCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.capability.ExecutionStrategyAdmissionEvaluator
import io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry

/** A fresh Debian wizard on the verified 4 KB isolated QA path. */
internal object WizardQualifiedQaFixture {
    private val host = HostHardwareProfile(2, 8L shl 30, 4L shl 30, 512L shl 20, false)

    val facts = WizardFacts(
        availableBytes = 64L shl 30,
        deviceFloor = DeviceCapabilityEvaluator.evaluate(
            DeviceCapabilityEvaluator.DeviceProfile(35, listOf("arm64-v8a"), 8L shl 30, false),
        ),
        avf = WizardAvfFacts(
            status = AvfCapabilityEvaluator.AvfStatus.UNSUPPORTED,
            badge = "AVF 预检未满足",
            summary = "设备未声明虚拟化框架支持",
            details = "设备未声明虚拟化框架支持",
        ),
        umlPreflight = ExecutionStrategyAdmissionEvaluator.StandaloneUmlPreflight(
            ExecutionStrategyAdmissionEvaluator.StandalonePreflightStatus.READY,
            4096,
            18L,
            "",
        ),
        promotionEvidence = UmlReleaseEvidenceCatalog.current(),
        isolatedQaFullProfileEnabled = true,
    )

    fun model(step: CreationStep = CreationStep.STEP_STORAGE): InstanceCreationWizardModel {
        val manifest = requireNotNull(DistroCatalogRegistry.getInstance().get("debian"))
        return InstanceCreationWizardModel(manifest.id(), manifest.version(), host, step)
    }
}
