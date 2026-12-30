package io.github.nyzeep.orchestella

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ui.design.components.OeDialogAction
import io.github.nyzeep.orchestella.ui.design.components.OeDialogHost
import io.github.nyzeep.orchestella.ui.design.components.OeDialogSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w800dp-h360dp-land-mdpi")
class ArtifactDialogTest {
    @get:Rule val ui = createAndroidComposeRule<TerminalActivity>()

    @Test fun onlyCapableSessionsShowTheEntry() {
        val title = "导出单个成果文件 · 最多 1 GiB"
        var calls = 0
        val other = Runnable { error("unrelated action") }
        ui.runOnIdle { PhoneDocuments.show(ui.activity, "普通文件", other, other, onProjects = {}) }
        ui.onNodeWithText(title).assertDoesNotExist()
        ui.runOnIdle {
            PhoneDocuments.show(ui.activity, "普通文件", other, other, onProjects = { error("project") },
                onUsb = { error("USB") }, onArtifact = { calls++ })
        }
        ui.onNodeWithText(title).performScrollTo().assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(1, calls) }
    }

    @Test fun aLongTransferKeepsTheCancelActionFocusedAcrossProgressUpdates() {
        val previous = RuntimeEnvironment.getFontScale()
        try {
            var tapped = false
            val dialog = OeDialogSpec("正在导出成果", "核对实例、文件和读写授权…",
                negative = OeDialogAction("取消导出") { tapped = true }, cancelable = false, modal = true)
            ui.runOnIdle {
                RuntimeEnvironment.setFontScale(2f)
                OeDialogHost.attach(ui.activity).show(dialog)
            }
            val action = ui.onNodeWithText("取消导出")
            action.performScrollTo().assertIsDisplayed().assertIsFocused()
            ui.runOnIdle { dialog.progressMessage = "正在从头回读并核对摘要\n1073741824 / 1073741824 字节" }
            ui.onNodeWithText("正在从头回读", substring = true).assertExists()
            action.assertIsFocused().performScrollTo().assertIsDisplayed().performClick()
            ui.runOnIdle { assertTrue(tapped) }
        } finally {
            ui.runOnIdle { RuntimeEnvironment.setFontScale(previous) }
        }
    }
}
