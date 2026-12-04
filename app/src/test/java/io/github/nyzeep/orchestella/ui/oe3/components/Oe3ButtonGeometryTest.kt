package io.github.nyzeep.orchestella.ui.oe3.components

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ui.acceptance.AcceptanceTestSupport
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3ThemeValues
import io.github.nyzeep.orchestella.ui.shell.LocalOeSurfaceAlpha
import io.github.nyzeep.orchestella.ui.theme.AppTheme
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import io.github.nyzeep.orchestella.ui.theme.ThemeColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-mdpi")
class Oe3ButtonGeometryTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun lightThemeKeepsTheHitAreaOutsideBothVisualSurfaces() = assertButtonSizes(ThemeCatalog.mascotLight)

    @Test
    fun darkThemeKeepsTheHitAreaOutsideBothVisualSurfaces() = assertButtonSizes(ThemeCatalog.mascotDark)

    @Test
    fun textActionHasReadableInkOverABrightBackdrop() {
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.mascotDark, pureBlack = true, reduceMotion = true) {
                CompositionLocalProvider(LocalOeSurfaceAlpha provides 0.55f) {
                    Box(Modifier.background(Color.White)) {
                        Oe3Button("Action", {}, Modifier.testTag("text-action"), style = Oe3ButtonStyle.Text)
                    }
                }
            }
        }

        val bitmap = AcceptanceTestSupport.captureRootBitmap(compose)
        val bounds = compose.onNodeWithTag("text-action").fetchSemanticsNode().boundsInRoot
        val fill = bitmap.getPixel(bounds.center.x.roundToInt(), bounds.top.roundToInt() + 7)
        assertNotEquals(android.graphics.Color.WHITE, fill)
        val maxContrast = (12 until (bounds.width.toInt() - 12)).maxOf { x ->
            (14 until 34).maxOf { y -> ThemeColors.contrast(bitmap.getPixel(x, y), fill) }
        }
        assertTrue("Text contrast on the rendered button is $maxContrast", maxContrast >= 4.5)
    }

    private fun assertButtonSizes(theme: AppTheme) {
        val standardTag = "standard"
        val compactTag = "compact"
        val clicks = mutableListOf<String>()
        compose.setContent {
            Oe3Theme(theme = theme, reduceMotion = true) {
                Row(Modifier.background(Color(Oe3ThemeValues.colors.background)), Arrangement.spacedBy(8.dp)) {
                    Oe3Button(
                        text = "Start",
                        onClick = { clicks.add(standardTag) },
                        modifier = Modifier.testTag(standardTag),
                    )
                    Oe3Button(
                        text = "Save",
                        onClick = { clicks.add(compactTag) },
                        modifier = Modifier.testTag(compactTag),
                        style = Oe3ButtonStyle.Tonal,
                        size = Oe3ButtonSize.Compact,
                    )
                }
            }
        }

        val bitmap = AcceptanceTestSupport.captureRootBitmap(compose)
        for ((tag, visualInset) in listOf(standardTag to 2, compactTag to 6)) {
            val button = compose.onNodeWithTag(tag)
            button.assertHeightIsEqualTo(48.dp).assertWidthIsAtLeast(48.dp)
            val bounds = button.fetchSemanticsNode().boundsInRoot
            val centerX = bounds.center.x.roundToInt()
            val top = bounds.top.roundToInt()
            val bottom = bounds.bottom.roundToInt()
            val backdrop = bitmap.getPixel(centerX, top)
            assertEquals("$tag top inset", backdrop, bitmap.getPixel(centerX, top + visualInset - 1))
            assertNotEquals("$tag first painted row", backdrop, bitmap.getPixel(centerX, top + visualInset))
            assertNotEquals("$tag last painted row", backdrop, bitmap.getPixel(centerX, bottom - visualInset - 1))
            assertEquals("$tag bottom inset", backdrop, bitmap.getPixel(centerX, bottom - visualInset))
            assertEquals("Capsule must leave its corner clear", backdrop,
                bitmap.getPixel(bounds.left.roundToInt(), top + visualInset))
            button.performTouchInput { click(Offset(center.x, 1f)) }
        }
        compose.runOnIdle { assertEquals(listOf(standardTag, compactTag), clicks) }
    }
}
