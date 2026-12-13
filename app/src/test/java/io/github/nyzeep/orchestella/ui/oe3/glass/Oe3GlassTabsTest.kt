package io.github.nyzeep.orchestella.ui.oe3.glass

import androidx.compose.runtime.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.geometry.Offset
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

    @Test fun sixChoicesAt320dpPreviewOneLensAndCommitOnlyOnRelease() {
        var selected by mutableIntStateOf(0)
        val writes = mutableListOf<Int>()
        compose.setContent {
            Oe3Theme(ThemeCatalog.mascotLight, reduceMotion = true) {
                Oe3GlassTabs(List(6) { "源$it" }, selected, { writes.add(it); selected = it },
                    modifier = Modifier.width(320.dp).testTag("rail"))
            }
        }
        val rail = compose.onNodeWithTag("rail")
        rail.performTouchInput {
            down(Offset(width / 12f, centerY))
            moveTo(Offset(width * 7f / 12f, centerY))
        }
        compose.onNodeWithText("源0").assertIsSelected()
        compose.onAllNodesWithTag("oe3:tabs-lens").assertCountEquals(1)
        val lens = compose.onNodeWithTag("oe3:tabs-lens").getUnclippedBoundsInRoot()
        val preview = compose.onNodeWithText("源3").getUnclippedBoundsInRoot()
        assertEquals((preview.left.value + preview.right.value) / 2f, (lens.left.value + lens.right.value) / 2f, 1f)
        assertTrue(writes.isEmpty())
        rail.performTouchInput { up() }
        compose.onNodeWithText("源3").assertIsSelected()
        assertEquals(listOf(3), writes)
        rail.performTouchInput {
            down(Offset(width * 7f / 12f, centerY))
            moveTo(Offset(width / 12f, centerY))
            cancel()
        }
        compose.onNodeWithText("源3").assertIsSelected()
        assertEquals(listOf(3), writes)
    }

    @Test fun customValueIsNotADefaultAndDisabledRailCannotCommit() {
        var selected by mutableStateOf<Int?>(null)
        var enabled by mutableStateOf(true)
        val writes = mutableListOf<Int>()
        compose.setContent {
            Oe3Theme(ThemeCatalog.mascotDark, reduceMotion = true) {
                Oe3GlassTabs(listOf("4 GB", "8 GB", "16 GB", "32 GB"), selected,
                    { writes.add(it); selected = it }, enabled = enabled,
                    modifier = Modifier.width(320.dp).testTag("rail"))
            }
        }
        compose.onAllNodes(isSelected()).assertCountEquals(0)
        compose.onNodeWithTag("oe3:tabs-lens").assertDoesNotExist()
        compose.onNodeWithText("16 GB").performClick().assertIsSelected()
        compose.runOnIdle { enabled = false }
        compose.onNodeWithText("4 GB").assertIsNotEnabled().performTouchInput { click() }
        compose.onNodeWithTag("rail").performTouchInput { swipeLeft() }
        compose.onNodeWithText("16 GB").assertIsSelected()
        assertEquals(listOf(2), writes)
    }

    @Test fun rtlSwipeRevertsWhenParentDeclinesAndVerticalMotionNeverSelects() {
        val writes = mutableListOf<Int>()
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                Oe3Theme(ThemeCatalog.mascotDark, reduceMotion = false) {
                    Oe3GlassTabs(listOf("一", "二", "三"), 0, { writes.add(it) },
                        modifier = Modifier.width(320.dp).testTag("rail"))
                }
            }
        }
        val rail = compose.onNodeWithTag("rail")
        rail.performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onNodeWithText("一").assertIsSelected()
        val lens = compose.onNodeWithTag("oe3:tabs-lens").getUnclippedBoundsInRoot()
        val first = compose.onNodeWithText("一").getUnclippedBoundsInRoot()
        assertEquals((first.left.value + first.right.value) / 2f, (lens.left.value + lens.right.value) / 2f, 1f)
        assertEquals(listOf(2), writes)
        rail.performTouchInput { swipeUp() }
        assertEquals(listOf(2), writes)
    }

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
