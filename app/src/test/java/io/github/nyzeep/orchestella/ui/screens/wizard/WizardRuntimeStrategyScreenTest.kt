package io.github.nyzeep.orchestella.ui.screens.wizard

import androidx.activity.ComponentActivity
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.InstanceCreationWizardModel
import io.github.nyzeep.orchestella.R
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w360dp-h800dp-mdpi")
class WizardRuntimeStrategyScreenTest {

    @get:Rule
    val compose = createAndroidComposeRule(ComponentActivity::class.java)

    @Test
    fun qualifiedDistroPreviewsUmlAndQemuCanBeKeptFromTheStartupStep() {
        val controller = PreviewController(WizardQualifiedQaFixture.model(), WizardQualifiedQaFixture.facts)
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.moonshotDark, reduceMotion = true) {
                WizardScreen(controller = controller, onExit = {})
            }
        }
        compose.onNodeWithText("UML 独立内核（完整档 SMP）").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("纯终端").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("wizard:next").performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.wizard_config_vcpu_info, 2)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("wizard:next").performClick()
        compose.onNodeWithTag("wizard:disk-input").assertExists()
        compose.onNodeWithTag("wizard:next").assertIsEnabled().performClick()

        compose.onNodeWithText("UML", substring = false).assertIsSelected()
        compose.onNodeWithText("首次开机后安装 labwc 桌面", substring = true).assertExists()
        compose.onNodeWithText("QEMU", substring = false).performScrollTo().performClick()
        compose.onNodeWithText("QEMU 软件模拟").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("首次开机后安装 labwc 桌面", substring = true).assertDoesNotExist()
        compose.onNodeWithTag("wizard:create").assertIsEnabled()

        compose.onNodeWithTag("wizard:prev").performClick()
        compose.onNodeWithTag("wizard:next").performClick()
        compose.onNodeWithText("QEMU", substring = false).assertIsSelected()
    }

    @Test
    fun basicGpuPreflightIsDistinctFromRunningHardwareAcceleration() {
        val assessment = UmlGpuCapabilityEvaluator.Assessment(
            true, true, UmlGpuCapabilityEvaluator.Tier.BASIC_3D, false, "", "",
        )
        val controller = PreviewController(
            WizardQualifiedQaFixture.model(),
            WizardQualifiedQaFixture.facts.copy(umlGpuCapability = assessment),
        )
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.moonshotDark, reduceMotion = true) {
                WizardScreen(controller = controller, onExit = {})
            }
        }

        compose.onNodeWithText("Vulkan 宿主预检通过 · 基础 3D 待验证").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("GPU 硬件加速 (Vulkan/Zink 基础 3D)").assertDoesNotExist()
    }

    @Test
    fun waitingForDownloadIsVisibleWithoutScrollingTheSetupForm() {
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.moonshotDark, reduceMotion = true) {
                WizardScreen(
                    controller = WizardScreenModelStub(WizardPreviewStates.creating),
                    onExit = {},
                )
            }
        }
        compose.onNodeWithText("正在下载发行版…").assertIsDisplayed()
    }

    @Test
    fun pendingFullProfileWaitsForPreflightUnlessQemuIsExplicitlySelected() {
        val controller = PreviewController(
            WizardQualifiedQaFixture.model(InstanceCreationWizardModel.CreationStep.STEP_STARTUP_TASKS),
            WizardQualifiedQaFixture.facts.copy(umlPreflight = null),
        )
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.moonshotDark, reduceMotion = true) {
                WizardScreen(controller = controller, onExit = {})
            }
        }

        val create = compose.onNodeWithTag("wizard:create")
        create.assertIsNotEnabled()
        compose.onNodeWithTag("wizard:execution-strategy-notice").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("wizard:strategy-option:SOFTWARE_VIRTUALIZATION").performClick()
        create.assertIsEnabled()

        compose.runOnIdle {
            controller.selectExecutionStrategy(null)
        }
        create.assertIsNotEnabled()
        compose.runOnIdle {
            controller.updateFacts(WizardQualifiedQaFixture.facts)
        }
        create.assertIsEnabled()
        compose.onNodeWithText("UML", substring = false).assertIsSelected()
    }

    private class PreviewController(
        private val model: InstanceCreationWizardModel,
        private var facts: WizardFacts,
    ) : WizardScreenModel by WizardScreenModelStub(WizardUiState.of(model, facts)) {
        private val projected = mutableStateOf(WizardUiState.of(model, facts))
        override val state: State<WizardUiState> get() = projected

        override fun goNext() {
            model.goToStep(WizardDecisionFlow.steps[WizardDecisionFlow.steps.indexOf(model.currentStep) + 1])
            projected.value = WizardUiState.of(model, facts)
        }

        override fun goBack() {
            model.goToStep(WizardDecisionFlow.steps[WizardDecisionFlow.steps.indexOf(model.currentStep) - 1])
            projected.value = WizardUiState.of(model, facts)
        }

        override fun selectExecutionStrategy(strategy: FullLinuxContract.ExecutionStrategy?) {
            model.selectExecutionStrategy(strategy)
            projected.value = WizardUiState.of(model, facts)
        }

        fun updateFacts(facts: WizardFacts) {
            this.facts = facts
            projected.value = WizardUiState.of(model, facts)
        }
    }
}
