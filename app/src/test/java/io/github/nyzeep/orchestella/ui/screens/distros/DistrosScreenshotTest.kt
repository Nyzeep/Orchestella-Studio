package io.github.nyzeep.orchestella.ui.screens.distros

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3ThemeValues
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 公开渠道的折叠目录、4 KB 隔离 QA 的展开目录，以及空目录。
 * 固定样本同时覆盖页头建议和发行版卡片的引擎徽章。
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h1400dp-mdpi")
class DistrosScreenshotTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun collapsedDark() {
        val publicCatalog = DistrosPreviewStates.publicCatalog
        render(publicCatalog)

        compose.onNodeWithText("QEMU 软件模拟").assertIsDisplayed()
        compose.onNodeWithText("完整档仅在 4 KB 物理设备的隔离 QA 通道开放。", substring = true)
            .assertIsDisplayed()
        publicCatalog.distros.forEach { distro -> assertCardText(distro.id, "QEMU 模拟") }
        compose.onAllNodesWithText("UML", substring = true, useUnmergedTree = true).assertCountEquals(0)

        capture("collapsed-dark")
    }

    @Test
    fun expandedDark() {
        render(DistrosPreviewStates.expanded, expandedId = "ubuntu")

        val fullProfileLabel = "UML 独立内核（完整档 SMP）"
        compose.onNode(
            hasText(fullProfileLabel) and !hasAnyAncestor(hasTestTag("distro-card-ubuntu")),
            useUnmergedTree = true,
        ).assertIsDisplayed()
        assertCardText("ubuntu", fullProfileLabel)
        assertCardText("ubuntu", "纯终端")
        assertCardText("ubuntu", "4 KB 物理设备与当前启动选项通过隔离 QA 验证。")
        assertCardText("debian", "UML 独立内核")
        assertCardText("fedora", "QEMU 模拟")

        capture("expanded-dark")
    }

    @Test
    fun emptyDark() {
        render(DistrosPreviewStates.empty)
        capture("empty-dark")
    }

    private fun assertCardText(distroId: String, text: String) {
        compose.onNode(
            hasText(text) and hasAnyAncestor(hasTestTag("distro-card-$distroId")),
            useUnmergedTree = true,
        ).assertIsDisplayed()
    }

    private fun render(state: DistrosUiState, expandedId: String? = null) {
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.moonshotDark, reduceMotion = true) {
                Box(
                    modifier = Modifier
                        .size(width = 412.dp, height = 1400.dp)
                        // UI-02 起页面本体透明：golden 自己补壳层底色。
                        .background(Color(Oe3ThemeValues.colors.background))
                        .testTag("distros-shot"),
                ) {
                    DistrosScreen(
                        state = state,
                        actions = DistrosActions(),
                        initialExpandedId = expandedId,
                    )
                }
            }
        }
    }

    private fun capture(name: String) {
        compose.onNodeWithTag("distros-shot").captureRoboImage(
            "src/test/screenshots/ui3/distros/$name.png",
        )
    }
}
