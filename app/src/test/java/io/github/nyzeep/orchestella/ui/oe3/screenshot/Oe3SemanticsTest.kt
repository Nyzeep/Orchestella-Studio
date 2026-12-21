package io.github.nyzeep.orchestella.ui.oe3.screenshot

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ui.design.components.OeSlider
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Button
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Chip
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3GlassTabs
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3ListRow
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Ring
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3SwitchRow
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3Icon
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3Icons
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Accessibility contracts for Android controls and icons. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-mdpi")
class Oe3SemanticsTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun glassChoicesHaveLabeledTargetsAndOneSelectionAt130Percent() {
        val labels = listOf("状态", "实例", "硬件", "镜像", "日志")
        val selected = mutableIntStateOf(2)
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.constructivistWorkstation, textScale = 1.3f, reduceMotion = true) {
                Oe3GlassTabs(labels, selected.intValue, { selected.intValue = it })
            }
        }
        val tab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        val active = SemanticsMatcher.expectValue(SemanticsProperties.Selected, true)
        compose.onAllNodes(tab).assertCountEquals(labels.size)
        compose.onAllNodes(active).assertCountEquals(1)
        labels.forEach { label ->
            val node = compose.onNodeWithText(label).assertIsDisplayed().assert(tab)
            assertTouchTarget(node)
        }
        compose.onNodeWithText("硬件").assertIsSelected()
        compose.onNodeWithText("状态").performClick()
        compose.onNodeWithText("状态").assertIsSelected()
        compose.onNodeWithText("硬件").assertIsNotSelected()
        compose.onAllNodes(active).assertCountEquals(1)
    }

    @Test
    fun interactivePrimitivesMeet48DpFloor() {
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.constructivistWorkstation, reduceMotion = true) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Oe3Button(
                        text = "启动",
                        onClick = {},
                        modifier = Modifier.testTag("button"),
                    )
                    Oe3Chip(
                        label = "全部",
                        modifier = Modifier.testTag("chip"),
                        onClick = {},
                    )
                    Oe3ListRow(
                        title = "终端",
                        modifier = Modifier.testTag("row"),
                        onClick = {},
                    )
                    Oe3SwitchRow(
                        title = "后台保活",
                        checked = true,
                        onCheckedChange = {},
                    )
                }
            }
        }

        listOf("button", "chip", "row").forEach { tag ->
            assertTouchTarget(compose.onNodeWithTag(tag))
        }
        // The tag on the wrapper would measure the wrong node: the toggleable
        // semantics live on the inner row (Oe3Rows.kt).
        assertTouchTarget(compose.onNode(isToggleable()))
    }

    @Test
    fun sliderAccessibilityActionUsesTheActualRangeValue() {
        var selected = 2f
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.constructivistWorkstation, reduceMotion = true) {
                OeSlider(
                    value = 2f,
                    onValueChange = { selected = it },
                    modifier = Modifier.testTag("a11y-slider"),
                    valueRange = 1f..8f,
                    steps = 6,
                )
            }
        }

        compose.onNodeWithTag("a11y-slider").performSemanticsAction(SemanticsActions.SetProgress) { it(4f) }
        compose.runOnIdle { assertEquals(4f, selected, 0f) }
    }

    @Test
    fun ringAndStandaloneIconsExposeDescriptions() {
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.constructivistWorkstation, reduceMotion = true) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Oe3Ring(progress = 0.72f, contentDescription = "72%")
                    Oe3Icon(
                        image = Oe3Icons.Power,
                        contentDescription = "电源",
                        modifier = Modifier.testTag("power"),
                    )
                }
            }
        }

        compose.onNodeWithContentDescription("72%").assertIsDisplayed()
        compose.onNodeWithTag("power").assertContentDescriptionEquals("电源")
    }

    /**
     * WCAG 2.5.5 measures the hit target, not the drawn surface: the chip draws
     * 32dp and expands its touch bounds to 48dp, which is the contract.
     */
    private fun assertTouchTarget(node: SemanticsNodeInteraction) {
        val semanticsNode = node.fetchSemanticsNode()
        val density = semanticsNode.layoutInfo.density
        val width = with(density) { semanticsNode.touchBoundsInRoot.width.toDp() }
        val height = with(density) { semanticsNode.touchBoundsInRoot.height.toDp() }
        assertTrue(
            "touch target $width x $height is below 48dp",
            width >= 48.dp && height >= 48.dp,
        )
    }
}
