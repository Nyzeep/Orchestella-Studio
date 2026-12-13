package io.github.nyzeep.orchestella.ui.screens.theme

import androidx.compose.runtime.getValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.FakeSharedPreferences
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w412dp-h480dp-mdpi")
class HomePreviewIsolationTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [35], qualifiers = "zh-rCN-w320dp-h820dp-mdpi")
    fun narrowPreviewKeepsTheSessionLabelIdentityAndActionInOrderAtLargeType() {
        var scale by mutableStateOf(1.3f)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                val theme = ThemeCatalog.constructivistWorkstationLight
                Oe3Theme(theme = theme, reduceMotion = true) {
                    HomePreview(theme = theme, pureBlack = false, cornerDp = 16, reduceMotion = true)
                }
            }
        }
        for (fontScale in listOf(1.3f, 2f)) {
            compose.runOnIdle { scale = fontScale }
            val labels = listOf("继续上次会话", "Ubuntu 24.04", "4 vCPU · 4096 MB · 16 GB", "QEMU 软件模拟", "打开终端")
            val bounds = labels.map { label ->
                val node = compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
                val layouts = mutableListOf<TextLayoutResult>()
                node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(layouts)) }
                val layout = layouts.single()
                val visible = !layout.didOverflowHeight && (0 until layout.lineCount).all { line ->
                    !layout.isLineEllipsized(line) && layout.getLineRight(line) <= layout.size.width + 0.5f
                }
                assertTrue("$label clipped at $fontScale: ${layout.size}, ${layout.layoutInput.constraints}, " +
                    "heightOverflow=${layout.didOverflowHeight}, lineRight=${layout.getLineRight(0)}", visible)
                node.fetchSemanticsNode().boundsInRoot
            }
            bounds.zipWithNext().forEach { (a, b) -> assertTrue("Overlapping hero rows at $fontScale", a.bottom <= b.top) }
            val status = compose.onNodeWithText("运行中", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("Status must sit beside the resume label", bounds.first().right <= status.left)
        }
    }

    @Test
    fun homePreviewTransitionsBetweenNavStylesAndThemesWithoutGhostNodes() {
        var navStyle by mutableStateOf(NavStyleOption.Floating)
        var theme by mutableStateOf(ThemeCatalog.constructivistWorkstation)
        var cornerDp by mutableStateOf(16)
        compose.setContent {
            Oe3Theme(theme = theme, reduceMotion = false) {
                HomePreview(
                    theme = theme,
                    pureBlack = false,
                    cornerDp = cornerDp,
                    navStyle = navStyle,
                    reduceMotion = false,
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("theme-preview:nav-floating").assertExists()

        navStyle = NavStyleOption.Fixed
        theme = ThemeCatalog.mascotLight
        cornerDp = 24
        compose.mainClock.advanceTimeBy(400)
        compose.waitForIdle()

        compose.onNodeWithTag("theme-preview:nav-fixed").assertExists()
        compose.onAllNodesWithTag("theme-preview:nav-floating").assertCountEquals(0)
    }

    @Test
    fun rememberThemeStudioHandleRefreshesOnReattachWhenStoreChangedWhileDetached() {
        val prefs = FakeSharedPreferences()
        val store = ThemeStore(prefs)
        store.setThemeId(ThemeCatalog.constructivistWorkstation.id)

        var mounted by mutableStateOf(true)
        var observedThemeId = ""
        val port = object : CursorBlinkPort {
            override fun read(): Boolean = true
            override fun write(enabled: Boolean) = Unit
        }
        compose.setContent {
            if (mounted) {
                val handle = rememberThemeStudioHandle(store = store, cursorBlink = port)
                observedThemeId = handle.state.theme.id
            }
        }
        compose.waitForIdle()
        assertEquals(ThemeCatalog.constructivistWorkstation.id, observedThemeId)

        // Detach (listener unregistered), mutate ThemeStore externally, then reattach.
        mounted = false
        compose.waitForIdle()
        store.setThemeId(ThemeCatalog.github.id)

        mounted = true
        compose.waitForIdle()
        assertEquals(ThemeCatalog.github.id, observedThemeId)
    }
}
