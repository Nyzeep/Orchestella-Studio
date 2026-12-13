package io.github.nyzeep.orchestella.ui.screens.wizard

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.MainActivity
import io.github.nyzeep.orchestella.ui.shell.Oe3Tab
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Real Activity, persisted glass mode, real Debian entry; no provision/submit. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "zh-rCN-w360dp-h800dp-xxhdpi")
class WizardMainActivityViewportTest {
    @get:Rule val compose = createComposeRule()

    @Test fun realDebianL0() = viewport("auto", 1f)
    @Test fun realDebianSolid() = viewport("off", 1f)
    @Test fun realDebianL0AtDoubleType() = viewport("auto", 2f)

    private fun viewport(mode: String, font: Float) {
        RuntimeEnvironment.setFontScale(font)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = ThemeStore(context)
        store.setUiGlassLevel("standard")
        store.setUiGlassMode(mode)
        store.setUiGlassDeviceCap("l0")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val cfg = activity.resources.configuration
                assertEquals(480, cfg.densityDpi)
                assertEquals(font, cfg.fontScale, .01f)
                assertEquals(mode, ThemeStore(activity).uiGlassMode())
                val window = activity.windowManager.currentWindowMetrics
                val bars = window.windowInsets.getInsets(android.view.WindowInsets.Type.systemBars())
                assertEquals(1080, window.bounds.width())
                assertEquals(2400, window.bounds.height())
                println("window metrics: bounds=${window.bounds} insets=$bars")
                println("viewport config=${cfg.screenWidthDp}x${cfg.screenHeightDp}dp "+
                    "density=${cfg.densityDpi} font=${cfg.fontScale} mode=$mode")
            }
            compose.onNodeWithText(Oe3Tab.Distros.label).performClick()
            compose.onNodeWithTag("distro-card-debian").performScrollTo().performClick()
            compose.onNodeWithTag("distro-install-debian").performScrollTo().performSemanticsAction(
                androidx.compose.ui.semantics.SemanticsActions.OnClick)
            compose.waitForIdle()
            val heading = compose.onNodeWithTag("wizard:step-heading", useUnmergedTree = true)
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            heading.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            assertEquals(font, layouts.single().layoutInput.density.fontScale, .01f)
            val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
            val strip = compose.onNodeWithTag("wizard:step-strip", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val body = compose.onNodeWithTag("wizard:viewport", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val footer = compose.onNodeWithTag("wizard:footer", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val next = compose.onNodeWithTag("wizard:next")
            val button = next.fetchSemanticsNode().boundsInRoot
            println("live shell: root=$root strip=$strip body=$body footer=$footer button=$button")
            assertEquals("production-sized display width", 1080f, root.width, 1f)
            assertTrue("body must fit at least three 48dp rows: $body", body.height >= 3 * 48 * 3f)
            assertTrue("content-sized step header: $strip", strip.height > 0f && strip.height < root.height * .40f)
            assertTrue("content and footer do not overlap", body.bottom <= footer.top + 1f)
            assertTrue("button completely inside the viewport", button.width > 0f && button.height >= 40 * 3f &&
                button.left >= root.left && button.right <= root.right && button.top >= footer.top && button.bottom <= root.bottom)
            compose.onNodeWithTag("wizard:distro-card").assertIsDisplayed()
            compose.onNode(isSelected() and hasAnyAncestor(hasTestTag("wizard:distro-card"))).assertIsDisplayed()
            // Physical hit test, NOT a semantics click (which also works on covered controls).
            next.assertIsDisplayed().performTouchInput { click(center) }
            compose.onNodeWithTag("wizard:hardware-card").assertExists()
            val back = compose.onNodeWithTag("wizard:prev").assertIsDisplayed()
            back.performTouchInput { click(center) }
            compose.onNodeWithTag("wizard:distro-card").assertIsDisplayed()
            compose.onNodeWithTag("wizard:next").assertIsDisplayed()
            compose.onNodeWithTag("wizard:create").assertDoesNotExist()
        }
    }
}
