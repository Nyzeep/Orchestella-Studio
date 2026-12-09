package io.github.nyzeep.orchestella.ui.screens.wizard

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.nyzeep.orchestella.InstanceCreationWizardModel.CreationStep
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3ThemeValues
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 向导金样覆盖四步设计态、创建与错误状态，以及由生产投影生成的 4 KB QA 默认策略。
 * 输出到 `src/test/screenshots/ui3/wizard/`。
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h1400dp-mdpi")
class WizardScreenshotTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun step1StorageDark() {
        val storage = WizardPreviewStates.storage.storage.copy(diskSizeGb = 16, selectedPresetGb = 16)
        capture(name = "step1-storage-dark", state = WizardPreviewStates.network.copy(storage = storage)) {
            compose.onNodeWithTag("wizard:storage-card").assertIsDisplayed()
            compose.onNodeWithTag("wizard:storage-warning").assertDoesNotExist()
            compose.onNodeWithTag("wizard:disk-input").assertIsDisplayed()
            compose.onNodeWithText("16 GB").assertIsDisplayed()
        }
    }

    @Test
    fun step1StorageQaUmlDefaultDark() {
        capture(
            name = "step1-storage-qa-uml-default-dark",
            state = WizardQualifiedQaFixture.state(CreationStep.STEP_STORAGE),
        )
    }

    @Test
    fun step1StorageInsufficientDark() {
        val blocked = WizardPreviewStates.storageInsufficient.storage.copy(availableGb = 4.2)
        capture(name = "step1-storage-insufficient-dark", state = WizardPreviewStates.network.copy(storage = blocked)) {
            compose.onNodeWithTag("wizard:storage-card").assertIsDisplayed()
            compose.onNodeWithTag("wizard:storage-warning").assertIsDisplayed()
            compose.onNodeWithText("还差 5.80 GiB", substring = true).assertIsDisplayed()
            compose.onNodeWithText("重新检查可用空间").assertIsDisplayed().assertIsEnabled()
        }
    }

    @Test
    fun step2NetworkDark() {
        capture(name = "step2-network-dark", state = WizardPreviewStates.network) {
            compose.onNodeWithTag("wizard:network-card").assertIsDisplayed()
            compose.onNodeWithTag("wizard:mirror-card").assertIsDisplayed()
        }
    }

    @Test
    fun step3HardwareDark() {
        capture(name = "step3-hardware-dark", state = WizardPreviewStates.hardware)
    }

    @Test
    fun step4StartupDark() {
        capture(name = "step4-startup-dark", state = WizardPreviewStates.startup)
    }

    @Test
    fun step4StartupQaUmlDefaultDark() {
        capture(
            name = "step4-startup-qa-uml-default-dark",
            state = WizardQualifiedQaFixture.state(CreationStep.STEP_STARTUP_TASKS),
        )
    }

    @Test
    fun creatingDark() {
        capture(name = "creating-dark", state = WizardPreviewStates.creating)
    }

    @Test
    fun keptRunningDark() {
        capture(name = "kept-running-dark", state = WizardPreviewStates.keptRunning)
    }

    private fun capture(name: String, state: WizardUiState, guard: () -> Unit = {}) {
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.moonshotDark, reduceMotion = true) {
                Box(
                    modifier = Modifier
                        .size(width = 412.dp, height = 1400.dp)
                        // 页面本体透明：golden 自己补壳层底色（UI-02 约定）。
                        .background(Color(Oe3ThemeValues.colors.background))
                        .testTag("wizard-shot"),
                ) {
                    WizardScreen(
                        controller = WizardScreenModelStub(state, diskInputText = state.storage.diskSizeGb.toString()),
                        onExit = {},
                    )
                }
            }
        }
        guard()
        compose.onNodeWithTag("wizard-shot").captureRoboImage(
            "src/test/screenshots/ui3/wizard/$name.png",
        )
    }
}
