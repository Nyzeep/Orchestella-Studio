package io.github.nyzeep.orchestella.ui.screens.dashboard

import android.graphics.Bitmap
import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.view.drawToBitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3WindowLayout
import io.github.nyzeep.orchestella.ui.screens.config.ConfigScreen
import io.github.nyzeep.orchestella.ui.screens.config.ConfigScreenState
import io.github.nyzeep.orchestella.ui.screens.distros.DistrosActions
import io.github.nyzeep.orchestella.ui.screens.distros.DistrosPreviewStates
import io.github.nyzeep.orchestella.ui.screens.distros.DistrosScreen
import io.github.nyzeep.orchestella.ui.screens.hardware.HardwareActions
import io.github.nyzeep.orchestella.ui.screens.hardware.HardwareScreen
import io.github.nyzeep.orchestella.ui.screens.hardware.HardwareTestFixtures
import io.github.nyzeep.orchestella.ui.screens.instances.InstancesActions
import io.github.nyzeep.orchestella.ui.screens.instances.InstancesScreen
import io.github.nyzeep.orchestella.ui.screens.instances.instancesWithRowsScreenshotState
import io.github.nyzeep.orchestella.ui.shell.Oe3App
import io.github.nyzeep.orchestella.ui.shell.Oe3Pages
import io.github.nyzeep.orchestella.ui.shell.Oe3Tab
import io.github.nyzeep.orchestella.ui.shell.nav.Oe3NavBar
import io.github.nyzeep.orchestella.ui.theme.AppTheme
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Independent UI refactor verification & visual/motion showcase captures.
 *
 * Writes diagnostic PNGs strictly under `build/reports/ui-refactor/` (never touching
 * tracked Roborazzi baselines) and validates responsive layout, large-font legibility,
 * honest non-running states, and interruptible motion.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "zh-rCN-w412dp-h915dp-mdpi")
class WorkstationRefactorPrototypeTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun windowLayoutBreakpointsAreFontScaleAware() {
        assertFalse(Oe3WindowLayout.of(320.dp, 820.dp, 1f).isWideWorkspace)
        assertTrue(Oe3WindowLayout.of(320.dp, 820.dp, 1f).isNarrowOrScaled)
        assertTrue(Oe3WindowLayout.of(600.dp, 820.dp, 1f).isWideWorkspace)
        // Small tablet at 200% font scale avoids cramped split columns.
        assertFalse(Oe3WindowLayout.of(600.dp, 820.dp, 2f).isWideWorkspace)
        // Wide landscape/tablet stays two-pane even at 200% font scale.
        assertTrue(Oe3WindowLayout.of(840.dp, 820.dp, 2f).isWideWorkspace)
        assertTrue(Oe3WindowLayout.of(840.dp, 393.dp, 1f).isCompactHeight)
    }

    @Test
    fun prototypeDarkLightAndPureBlackRenderStatusRibbonAndRecentVisible() {
        lateinit var root: View
        var theme by mutableStateOf(ThemeCatalog.mascotDark)
        var pureBlack by mutableStateOf(false)
        compose.setContent {
            root = LocalView.current.rootView
            Oe3App(
                selectedTab = Oe3Tab.Workstation,
                onTabSelected = {},
                theme = theme,
                pureBlack = pureBlack,
                reduceMotion = true,
                pages = samplePages(dashboardOverviewScreenshotState()),
            )
        }
        compose.onNodeWithTag("dashboard:dot-matrix").assertExists()
        compose.onNodeWithTag("dashboard:status-ribbon").assertIsDisplayed()
        compose.onNodeWithTag("dashboard:quick-create").assertIsDisplayed()
        compose.onNodeWithTag("dashboard:quick-refresh").assertIsDisplayed()
        compose.onNodeWithTag("dashboard:primary").assertIsDisplayed()
        compose.onNodeWithTag("dashboard:continuity").assertIsDisplayed()
        compose.onNodeWithTag("dashboard:primary-details").assertIsDisplayed()
        compose.onNodeWithText("Debian 12").assertIsDisplayed()
        saveViewBitmap(root, "after_workstation_dark.png")

        compose.runOnIdle {
            theme = ThemeCatalog.mascotLight
            pureBlack = false
        }
        compose.onNodeWithText("Debian 12").assertIsDisplayed()
        saveViewBitmap(root, "after_workstation_light.png")

        compose.runOnIdle {
            theme = ThemeCatalog.mascotDark
            pureBlack = true
        }
        compose.onNodeWithText("Debian 12").assertIsDisplayed()
        saveViewBitmap(root, "after_workstation_pure_black.png")
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w320dp-h820dp-mdpi")
    fun narrow320dpAt130And200FontScaleKeepsWorkstationAndHardwareReadable() {
        lateinit var root: View
        var scale by mutableStateOf(1.3f)
        var theme by mutableStateOf(ThemeCatalog.mascotLight)
        compose.setContent {
            root = LocalView.current.rootView
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, scale)) {
                Oe3App(
                    selectedTab = Oe3Tab.Workstation,
                    onTabSelected = {},
                    theme = theme,
                    reduceMotion = true,
                    pages = samplePages(dashboardOverviewScreenshotState()),
                )
            }
        }
        compose.onNodeWithTag("dashboard:status-ribbon").assertIsDisplayed()
        compose.onNodeWithTag("dashboard:primary").assertIsDisplayed()
        compose.onNodeWithTag("dashboard:continuity").assertIsDisplayed()
        saveViewBitmap(root, "after_workstation_narrow320_font130_light.png")

        compose.runOnIdle {
            theme = ThemeCatalog.mascotDark
            scale = 2f
        }
        compose.onNodeWithTag("dashboard:status-ribbon").assertIsDisplayed()
        compose.onNodeWithTag("dashboard:continuity").assertIsDisplayed()
        val continuity = compose.onNodeWithTag("dashboard:continuity").fetchSemanticsNode().touchBoundsInRoot
        assertTrue("Primary CTA touch height >= 48dp at 200% font scale: $continuity", continuity.height >= 48f)
        saveViewBitmap(root, "after_workstation_narrow320_font200_dark.png")
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w320dp-h820dp-mdpi")
    fun hardwareRingsReflowToVerticalRowsAtNarrow200FontScale() {
        compose.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, 2f)) {
                Oe3Theme(theme = ThemeCatalog.mascotDark, reduceMotion = true) {
                    HardwareScreen(HardwareTestFixtures.ready(), HardwareActions())
                }
            }
        }
        val mem = compose.onNodeWithTag("hardware:ring:memory").fetchSemanticsNode().boundsInRoot
        val storage = compose.onNodeWithTag("hardware:ring:storage").fetchSemanticsNode().boundsInRoot
        val battery = compose.onNodeWithTag("hardware:ring:battery").fetchSemanticsNode().boundsInRoot
        assertTrue("Memory ring should sit above storage ring at 320dp@200%", mem.bottom <= storage.top + 1f)
        assertTrue("Storage ring should sit above battery ring at 320dp@200%", storage.bottom <= battery.top + 1f)
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w840dp-h412dp-mdpi")
    fun landscapeWideWorkstationRendersTwoPaneAndExportsSample() {
        lateinit var root: View
        compose.setContent {
            root = LocalView.current.rootView
            Oe3App(
                selectedTab = Oe3Tab.Workstation,
                onTabSelected = {},
                theme = ThemeCatalog.mascotDark,
                reduceMotion = true,
                pages = samplePages(dashboardOverviewScreenshotState()),
            )
        }
        compose.onNodeWithTag("dashboard:two-pane").assertIsDisplayed()
        saveViewBitmap(root, "after_workstation_landscape_dark.png")
    }

    @Test
    fun honestUnavailableAndAttentionStatesNeverExposeTerminalAttach() {
        lateinit var root: View
        val base = dashboardOverviewScreenshotState()
        val attentionState = base.copy(
            runningCount = 0,
            primary = base.primary!!.copy(
                status = DashboardStatus.Crashed,
                workspace = WorkspaceInstanceStatus.NeedsAttention,
                canOpenTerminal = false,
                canLaunch = false,
                canOpenDesktop = false,
            ),
        )
        compose.setContent {
            root = LocalView.current.rootView
            Oe3App(
                selectedTab = Oe3Tab.Workstation,
                onTabSelected = {},
                theme = ThemeCatalog.mascotDark,
                reduceMotion = true,
                pages = samplePages(attentionState),
            )
        }
        compose.onNodeWithTag("dashboard:status-ribbon").assertIsDisplayed()
        compose.onNodeWithTag("dashboard:continuity").assertDoesNotExist()
        compose.onNodeWithText("查看详情").assertIsDisplayed()
        saveViewBitmap(root, "after_workstation_attention_dark.png")
    }

    @Test
    fun interruptibleTabTravelCapturesMidFlightReversalFrames() {
        lateinit var root: View
        var selected by mutableStateOf(Oe3Tab.Workstation)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            root = LocalView.current.rootView
            Oe3App(
                selectedTab = selected,
                onTabSelected = { selected = it },
                theme = ThemeCatalog.mascotDark,
                reduceMotion = false,
                pages = samplePages(dashboardOverviewScreenshotState()),
            )
        }
        compose.mainClock.advanceTimeBy(400)
        compose.waitForIdle()
        saveViewBitmap(root, "motion/frame_00_rest.png")

        // Capture live dot-matrix diagonal wave sweep across Workstation background (4000ms GLOW_CYCLE_MS).
        repeat(5) { idx ->
            compose.mainClock.advanceTimeBy(680)
            saveViewBitmap(root, "motion/wave_0${idx}.png")
        }

        // Trigger tab jump Workstation -> Hardware, capture mid-flight frames, then interrupt back to Instances!
        compose.runOnIdle { selected = Oe3Tab.Hardware }
        listOf(32L, 64L, 112L).forEachIndexed { idx, stepMs ->
            compose.mainClock.advanceTimeBy(stepMs)
            saveViewBitmap(root, "motion/frame_0${idx + 1}_travel.png")
        }
        // Interrupt mid-flight at ~45% progress and reverse to Instances!
        compose.runOnIdle { selected = Oe3Tab.Instances }
        listOf(32L, 64L, 128L, 260L).forEachIndexed { idx, stepMs ->
            compose.mainClock.advanceTimeBy(stepMs)
            saveViewBitmap(root, "motion/frame_0${idx + 4}_reverse.png")
        }
        assertEquals(Oe3Tab.Instances, selected)

        // Verify return to Workstation & primary CTA responsiveness.
        compose.mainClock.autoAdvance = true
        compose.runOnIdle { selected = Oe3Tab.Workstation }
        compose.waitForIdle()
        compose.onNodeWithTag("dashboard:continuity").assertIsDisplayed().performClick()
        assertEquals(Oe3Tab.Workstation, selected)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun navBarSupportsKeyboardArrowTraversal() {
        var selected by mutableStateOf(Oe3Tab.Instances)
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.mascotDark, reduceMotion = true) {
                Oe3NavBar(selected = selected, onSelect = { selected = it })
            }
        }
        compose.onNode(hasText(Oe3Tab.Instances.label) and isSelected())
            .performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNode(hasText(Oe3Tab.Instances.label) and isSelected())
            .assertIsFocused()
            .performKeyInput {
                pressKey(Key.DirectionRight)
            }
        compose.waitForIdle()
        assertEquals(Oe3Tab.Hardware, selected)

        compose.onNode(hasText(Oe3Tab.Hardware.label) and isSelected()).performKeyInput {
            pressKey(Key.DirectionLeft)
        }
        compose.waitForIdle()
        assertEquals(Oe3Tab.Instances, selected)
    }

    private fun renderInShell(filename: String, theme: AppTheme, pureBlack: Boolean) {
        lateinit var root: View
        compose.setContent {
            root = LocalView.current.rootView
            Oe3App(
                selectedTab = Oe3Tab.Workstation,
                onTabSelected = {},
                theme = theme,
                pureBlack = pureBlack,
                reduceMotion = true,
                pages = samplePages(dashboardOverviewScreenshotState()),
            )
        }
        compose.onNodeWithTag("dashboard:status-ribbon").assertIsDisplayed()
        compose.onNodeWithTag("dashboard:primary").assertIsDisplayed()
        compose.onNodeWithTag("dashboard:continuity").assertIsDisplayed()
        compose.onNodeWithText("Debian 12").assertIsDisplayed()
        saveViewBitmap(root, filename)
    }

    private fun samplePages(dashboardState: DashboardUiState) = Oe3Pages(
        workstation = {
            DashboardScreen(
                state = dashboardState,
                actions = DashboardActions(),
                edit = DashboardEditState(store = null),
            )
        },
        instances = { InstancesScreen(instancesWithRowsScreenshotState(), InstancesActions()) },
        hardware = { HardwareScreen(HardwareTestFixtures.ready(), HardwareActions()) },
        distros = { DistrosScreen(DistrosPreviewStates.collapsed, DistrosActions()) },
        config = {
            ConfigScreen(
                state = ConfigScreenState(versionName = "0.6.3", engineSummary = "AVF 未授权 · QEMU 回退"),
                onRoute = {},
                onOptionsChange = {},
            )
        },
    )

    private fun saveViewBitmap(view: View, relativePath: String) {
        val out = File("build/reports/ui-refactor/$relativePath")
        out.parentFile?.mkdirs()
        val bitmap = compose.runOnIdle { view.drawToBitmap() }
        out.outputStream().use { stream ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
        }
    }
}
