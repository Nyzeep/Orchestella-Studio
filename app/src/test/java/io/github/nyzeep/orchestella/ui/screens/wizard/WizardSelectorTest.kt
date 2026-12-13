package io.github.nyzeep.orchestella.ui.screens.wizard

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
class WizardSelectorTest {
    @get:Rule val compose = createComposeRule()

    @Test fun diskAndMirrorUseActualValuesAndFreezeDuringDeployment() {
        val initial = WizardPreviewStates.network
        var ui by mutableStateOf(initial.copy(storage = initial.storage.copy(diskSizeGb = 7, selectedPresetGb = null)))
        val mirrors = mutableListOf<Int>()
        val disks = mutableListOf<Int>()
        val model = object : WizardScreenModel by WizardScreenModelStub(ui, diskInputText = "7") {
            override fun selectDiskPreset(gb: Int) {
                disks.add(gb)
                ui = ui.copy(storage = ui.storage.copy(diskSizeGb = gb, selectedPresetGb = gb))
            }
            override fun selectMirror(ordinal: Int) {
                mirrors.add(ordinal)
                ui = ui.copy(network = ui.network.copy(selectedMirrorOrdinal = ordinal))
            }
        }
        compose.setContent {
            Oe3Theme(ThemeCatalog.mascotDark, reduceMotion = true) {
                Column(Modifier.verticalScroll(rememberScrollState())) { NetworkStepContent(ui, model) }
            }
        }
        compose.onNodeWithText("8 GB").assertIsNotSelected()
        compose.onNodeWithText("32 GB").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithText("指定镜像").performScrollTo().performClick().assertIsSelected()
        // At 320dp these are nested scroll axes. Reveal the row in the page,
        // then expose the last item within that row before sending real input.
        compose.onNodeWithTag("wizard:mirror-sources").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("官方").performScrollTo().assertIsDisplayed()
            .performTouchInput { click() }.assertIsSelected()
        compose.onNodeWithContentDescription(initial.network.mirrorOptions.last()).assertIsSelected()
        compose.onNodeWithText("自动回退").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithTag("wizard:mirror-sources").assertDoesNotExist()
        compose.runOnIdle { ui = ui.copy(isCreating = true) }
        compose.onNodeWithText("指定镜像").assertIsNotEnabled()
        compose.onNodeWithText("4 GB").assertIsNotEnabled()
        assertEquals(listOf(1, 6, 0), mirrors)
        assertEquals(listOf(32), disks)
    }
}
