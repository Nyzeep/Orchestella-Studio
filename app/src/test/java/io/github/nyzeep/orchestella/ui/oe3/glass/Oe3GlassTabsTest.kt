package io.github.nyzeep.orchestella.ui.oe3.glass

import androidx.compose.runtime.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3GlassTabs
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3GlassTabSize
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w360dp-h480dp-mdpi")
class Oe3GlassTabsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun selectionGroupAndRealTouchBoundsForTwoThroughFiveChoices() {
        var count by mutableIntStateOf(2)
        var selected by mutableIntStateOf(0)
        compose.setContent {
            Oe3Theme(ThemeCatalog.mascotLight, reduceMotion = true) {
                Oe3GlassTabs(List(count) { "Tab $it" }, selected, { selected = it }, size = Oe3GlassTabSize.Compact)
            }
        }
        for (n in 2..5) {
            compose.runOnIdle { count = n }
            compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup)).assertCountEquals(1)
            compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)).assertCountEquals(n)
            val last = compose.onNodeWithText("Tab ${n - 1}")
            last.assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick().assertIsSelected()
            compose.onAllNodes(isSelected()).assertCountEquals(1)
            val lens = compose.onNodeWithTag("oe3:tabs-lens").getUnclippedBoundsInRoot()
            val tab = last.getUnclippedBoundsInRoot()
            assertEquals((tab.left.value + tab.right.value) / 2f, (lens.left.value + lens.right.value) / 2f, 1f)
        }
    }

    @Test fun narrowRtlAtDoubleTextScaleKeepsAllFiveChoicesReachable() {
        var selected by mutableIntStateOf(0)
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl,
                LocalDensity provides Density(density.density, 2f)) {
                Oe3Theme(ThemeCatalog.mascotDark, reduceMotion = true) {
                    Box(Modifier.width(176.dp)) {
                        Oe3GlassTabs(listOf("一", "二", "三", "四", "五"), selected, { selected = it })
                    }
                }
            }
        }
        compose.onNodeWithText("一").performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNodeWithText("一").performKeyInput { pressKey(Key.DirectionLeft) }
        compose.onNodeWithText("二").assertIsSelected()
        compose.onNodeWithText("五").performScrollTo().assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp).performClick().assertIsSelected()
    }

    @Test fun keyboardMovesSelectionAndFocusWithoutWaitingForMotion() {
        var selected by mutableIntStateOf(0)
        compose.setContent { Oe3Theme(ThemeCatalog.mascotDark) {
            Oe3GlassTabs(listOf("实例", "指标", "存储"), selected, { selected = it })
        } }
        compose.onNodeWithText("实例").performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNodeWithText("实例").performKeyInput { pressKey(Key.DirectionRight) }
        compose.onNodeWithText("指标").assertIsSelected().assertIsFocused()
        compose.onNodeWithText("指标").performKeyInput { pressKey(Key.Tab) }
        compose.onNodeWithText("存储").assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        compose.onNodeWithText("存储").assertIsSelected()
        compose.onAllNodesWithTag("oe3:tabs-lens").assertCountEquals(1)
    }
}
