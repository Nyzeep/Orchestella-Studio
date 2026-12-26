package io.github.nyzeep.orchestella.compat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w800dp-h360dp-mdpi")
class WaylandActionsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun narrowLandscapeAndPortraitKeepAllThreeLabelsAndActions() {
        val width = mutableIntStateOf(208)
        val keys = mutableListOf<Int>()
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.constructivistWorkstation, textScale = 1.3f, reduceMotion = true) {
                Box(Modifier.width(width.intValue.dp)) {
                    WaylandClientActions { keys.add(it) }
                }
            }
        }
        for (dp in listOf(208, 220, 312, 360)) {
            compose.runOnIdle {
                width.intValue = dp
                keys.clear()
            }
            for (label in listOf("切卡 (Tab)", "网格 (Space)", "重置 (R)")) {
                val layout = mutableListOf<TextLayoutResult>()
                compose.onNodeWithText(label, useUnmergedTree = true)
                    .assertIsDisplayed()
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
                assertFalse("$label truncated at ${dp}dp", layout.single().isLineEllipsized(0))
                compose.onNodeWithText(label)
                    .assertWidthIsAtLeast(48.dp)
                    .assertHeightIsAtLeast(48.dp)
                    .performClick()
            }
            compose.runOnIdle { assertEquals(listOf(15, 57, 19), keys) }
        }
    }
}
