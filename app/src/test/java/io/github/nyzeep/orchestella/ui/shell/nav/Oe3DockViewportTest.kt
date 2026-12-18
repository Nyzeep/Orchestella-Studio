package io.github.nyzeep.orchestella.ui.shell.nav

import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ui.oe3.tokens.LocalOe3PageBottomPadding
import io.github.nyzeep.orchestella.ui.screens.dashboard.DashboardActions
import io.github.nyzeep.orchestella.ui.screens.dashboard.DashboardEditState
import io.github.nyzeep.orchestella.ui.screens.dashboard.DashboardScreen
import io.github.nyzeep.orchestella.ui.screens.dashboard.dashboardOverviewScreenshotState
import io.github.nyzeep.orchestella.ui.shell.Oe3App
import io.github.nyzeep.orchestella.ui.shell.Oe3NavStyle
import io.github.nyzeep.orchestella.ui.shell.Oe3Pages
import io.github.nyzeep.orchestella.ui.shell.Oe3Tab
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Bounds and real pointer/key events in one Oe3App, not visibility in separate page/dock fixtures. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "zh-rCN-w412dp-h915dp-mdpi")
class Oe3DockViewportTest {
    @get:Rule val compose = createComposeRule()
    private val tabRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
    private fun tab(tab: Oe3Tab) = compose.onNode(tabRole and hasText(tab.label))
    private fun dock() = compose.onNodeWithTag("shell:nav-bar").fetchSemanticsNode().boundsInRoot

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h820dp-mdpi")
    fun narrow200EveryLabelIsDrawnInFullAndStillNamesItsTab() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                Oe3App(Oe3Tab.Workstation, {}, ThemeCatalog.mascotDark, reduceMotion = true)
            }
        }
        Oe3Tab.entries.forEach { item ->
            val target = tab(item).assertHasClickAction().fetchSemanticsNode().boundsInRoot
            val text = compose.onNode(hasText(item.label) and hasAnyAncestor(tabRole), useUnmergedTree = true)
            val layouts = mutableListOf<TextLayoutResult>()
            text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            val bounds = text.fetchSemanticsNode().boundsInRoot
            assertFalse("${item.label} layout truncated: ${layout.size}", layout.hasVisualOverflow)
            assertFalse("${item.label} ellipsized", (0 until layout.lineCount).any(layout::isLineEllipsized))
            assertTrue("${item.label}: text=$bounds target=$target", bounds.height >= layout.size.height - 1 &&
                bounds.top >= target.top - 1 && bounds.bottom <= target.bottom + 1)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun tabAdvancesOncePerItemAndEnterAndSpaceDispatchExactlyOnce() {
        val selections = mutableListOf<Oe3Tab>()
        var selected by mutableStateOf(Oe3Tab.Workstation)
        compose.setContent {
            Oe3App(selected, { selections += it; selected = it }, ThemeCatalog.mascotLight, reduceMotion = true)
        }
        tab(Oe3Tab.Workstation).performSemanticsAction(SemanticsActions.RequestFocus)
        Oe3Tab.entries.zipWithNext().forEach { (from, to) ->
            tab(from).assertIsFocused().performKeyInput { pressKey(Key.Tab) }
            tab(to).assertIsFocused()
        }
        assertTrue(selections.isEmpty())
        tab(Oe3Tab.Config).performKeyInput { pressKey(Key.Enter) }
        assertEquals(listOf(Oe3Tab.Config), selections)
        tab(Oe3Tab.Config).performKeyInput { pressKey(Key.Spacebar) }
        assertEquals(listOf(Oe3Tab.Config, Oe3Tab.Config), selections)
    }

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h820dp-mdpi")
    fun scaledDockReservesItsActualTopAndFixedTargetsDoNotEnterSystemGestureArea() {
        var style by mutableStateOf(Oe3NavStyle.Floating)
        lateinit var view: View
        var clicks = 0
        compose.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                Oe3App(Oe3Tab.Workstation, {}, ThemeCatalog.mascotDark, reduceMotion = true, navStyle = style,
                    pages = Oe3Pages(workstation = {
                        Column(Modifier.fillMaxSize().testTag("list").verticalScroll(rememberScrollState())
                            .padding(bottom = LocalOe3PageBottomPadding.current)) {
                            Spacer(Modifier.height(1200.dp))
                            Button({ clicks++ }, Modifier.testTag("last")) { Text("Last") }
                        }
                    }))
            }
        }
        compose.runOnIdle {
            ViewCompat.dispatchApplyWindowInsets(view, WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 31)).build())
        }
        Oe3NavStyle.entries.forEachIndexed { index, current ->
            compose.runOnIdle { style = current }
            compose.onNodeWithTag("list").performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 2000f) }
            val end = compose.onNodeWithTag("last")
            val bounds = end.fetchSemanticsNode().boundsInRoot
            val bar = dock()
            val height = compose.onRoot().fetchSemanticsNode().boundsInRoot.bottom
            val item = tab(Oe3Tab.Workstation).fetchSemanticsNode().touchBoundsInRoot
            assertTrue("$current item=$item viewport=$height inset=31", item.bottom <= height - 31 + 1)
            assertEquals("$current last=$bounds dock=$bar", bar.top, bounds.bottom, 1.5f)
            end.performTouchInput { click() }
            assertEquals(index + 1, clicks)
        }
    }

    @Test fun defaultDashboardTerminalWorksOnFirstFrameWithoutScrolling() = checkDashboard(short = false)

    @Test
    @Config(qualifiers = "zh-rCN-w840dp-h412dp-mdpi")
    fun shortDashboardCanRevealAndTouchTheTerminalAboveTheDock() = checkDashboard(short = true)

    private fun checkDashboard(short: Boolean) {
        val opened = mutableListOf<String>()
        val details = mutableListOf<String>()
        val selected = mutableListOf<Oe3Tab>()
        val state = dashboardOverviewScreenshotState()
        compose.setContent {
            Oe3App(Oe3Tab.Workstation, { selected += it }, ThemeCatalog.mascotDark, reduceMotion = true,
                pages = Oe3Pages(workstation = {
                    DashboardScreen(
                        state,
                        DashboardActions(openTerminal = { opened += it }, openInstance = { details += it }),
                        edit = DashboardEditState(store = null),
                    )
                }))
        }
        val end = compose.onNodeWithTag("dashboard:continuity")
        if (short) {
            val list = compose.onNodeWithTag("dashboard:cards")
            // The scroll viewport itself ends at the dock: bring-into-view cannot stop behind it.
            val page = list.fetchSemanticsNode().boundsInRoot
            assertTrue("scroll viewport=$page dock=${dock()}", page.bottom <= dock().top + 1)
            end.performScrollTo()
        }
        val action = end.fetchSemanticsNode().touchBoundsInRoot
        assertTrue("terminal=$action dock=${dock()}", action.height >= 48 && action.bottom <= dock().top + 1)
        end.performTouchInput { click() }
        assertEquals(listOf(state.primary!!.id), opened)
        if (short) {
            // The final actionable row in the real sample is in the other column.
            val recent = state.recent.last()
            val last = compose.onNode(hasText(recent.name) and hasClickAction())
            last.performScrollTo()
            val hit = last.fetchSemanticsNode().touchBoundsInRoot
            assertTrue("last row=$hit dock=${dock()}", hit.height >= 48 && hit.bottom <= dock().top + 1)
            last.performTouchInput { click() }
            assertEquals(listOf(recent.id), details)
        }
        assertTrue("physical tap selected navigation: $selected", selected.isEmpty())
    }
}
