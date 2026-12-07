package io.github.nyzeep.orchestella.ui.screens.theme

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Button
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3ButtonStyle
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Geometry contract for the two embedded previews. The page is rendered at a
 * tall viewport so every section is placed (not clipped by the scroll port),
 * and the preset list is limited to three cards: this test is about the
 * preview boxes, not the catalog.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w412dp-h9000dp-mdpi")
class ThemeStudioGeometryTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun homePreviewKeepsTheTicketGeometry() {
        val state = themeStudioPreviewState(ThemeCatalog.constructivistWorkstation)
        compose.setContent {
            Oe3Theme(theme = state.theme, reduceMotion = true) {
                ThemeStudioScreen(
                    state = state,
                    onEvent = {},
                    reduceMotion = true,
                )
            }
        }
        val preview = compose.onNodeWithTag("theme-preview:home").fetchSemanticsNode().boundsInRoot
        assertEquals(168f, preview.width, 0.5f)
        assertEquals(364f, preview.height, 1f)
        compose.onNodeWithTag("theme-preview:home")
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription))
    }

    @Test
    fun terminalPreviewKeepsItsHeightAndAllSixteenAnsiIndices() {
        val state = themeStudioPreviewState(ThemeCatalog.github)
        compose.setContent {
            Oe3Theme(theme = state.theme, reduceMotion = true) {
                ThemeTerminalScreen(
                    state = state,
                    onEvent = {},
                    onBack = {},
                    renderTerminalView = false,
                )
            }
        }
        val preview = compose.onNodeWithTag("theme-terminal:preview").fetchSemanticsNode().boundsInRoot
        assertEquals(200f, preview.height, 0.5f)
        compose.onNodeWithTag("theme-terminal:sketch").assert(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription),
        )
        repeat(16) { index ->
            assertTrue(
                "ANSI $index swatch is missing from the palette strips",
                compose.onAllNodesWithContentDescription("ANSI $index").fetchSemanticsNodes().isNotEmpty(),
            )
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h2400dp-mdpi")
    fun textScaleControlsFitWithoutOverlapOrClippingAt360dpAnd130PercentFontScale() {
        val state = themeStudioPreviewState(ThemeCatalog.constructivistWorkstationLight).copy(
            textScalePercent = 130,
        )
        compose.setContent {
            Oe3Theme(theme = state.theme, textScale = 1.3f, reduceMotion = true) {
                Box(Modifier.width(360.dp)) {
                    ThemeStudioScreen(
                        state = state,
                        onEvent = {},
                        reduceMotion = true,
                    )
                }
            }
        }
        val follow = compose.onNodeWithTag("theme-row:text-scale:follow").fetchSemanticsNode().boundsInRoot
        val custom = compose.onNodeWithTag("theme-row:text-scale:custom").fetchSemanticsNode().boundsInRoot
        val percent = compose.onNodeWithTag("theme-value:text-scale:percent").fetchSemanticsNode().boundsInRoot

        assertTrue("follow chip must have positive width: $follow", follow.width > 0f)
        assertTrue("custom chip must have positive width: $custom", custom.width > 0f)
        assertTrue("percent label must have positive width: $percent", percent.width > 0f)
        assertTrue("follow chip must not clip right edge: $follow", follow.right <= 360f)
        assertTrue("custom chip must not clip right edge: $custom", custom.right <= 360f)
        assertTrue("percent label must not clip right edge: $percent", percent.right <= 360f)
        assertTrue(
            "custom chip and percent label must not overlap: custom=$custom percent=$percent",
            !custom.overlaps(percent),
        )
        assertTrue(
            "follow chip and custom chip must not overlap: follow=$follow custom=$custom",
            !follow.overlaps(custom),
        )
    }

    @Test
    @Config(qualifiers = "zh-rCN-w360dp-h2400dp-mdpi")
    fun presetGridEqualizesSameRowCardHeightsAcrossCjkAndLatinTitles() {
        val state = themeStudioPreviewState(ThemeCatalog.constructivistWorkstation)
        compose.setContent {
            Oe3Theme(theme = state.theme, reduceMotion = true) {
                ThemePresetScreen(
                    state = state,
                    onEvent = {},
                    onBack = {},
                )
            }
        }
        val groups = ThemePresetGrouping.groups(ThemeCatalog.presets, isDark = true)
            .filterNot { it.familyId == ThemePresetGrouping.MASCOT_FAMILY_ID }
        groups.chunked(2).filter { it.size == 2 }.forEach { (left, right) ->
            val leftBounds = compose.onNodeWithTag("theme-preset:${left.familyId}")
                .fetchSemanticsNode().boundsInRoot
            val rightBounds = compose.onNodeWithTag("theme-preset:${right.familyId}")
                .fetchSemanticsNode().boundsInRoot
            assertEquals(
                "Preset row [${left.title}] vs [${right.title}] must have equal card heights",
                leftBounds.height,
                rightBounds.height,
                0.5f,
            )
        }
    }

    @Test
    fun textStyleOe3ButtonPreserves48dpMinimumTouchTargetHeight() {
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.constructivistWorkstation, reduceMotion = true) {
                Oe3Button(
                    text = "存储设置",
                    onClick = {},
                    style = Oe3ButtonStyle.Text,
                )
            }
        }
        val bounds = compose.onNodeWithText("存储设置").fetchSemanticsNode().boundsInRoot
        assertTrue("Text Oe3Button touch target height must be >= 48dp (was ${bounds.height})", bounds.height >= 48f)
    }
}
