package io.github.nyzeep.orchestella.ui.screens.dashboard

import androidx.core.view.drawToBitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "zh-rCN-w840dp-h820dp-mdpi")
class WorkspaceContinuitySemanticsTest {
    @get:Rule val compose = createComposeRule()

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w393dp-h1080dp-mdpi")
    fun editTargetIsIndependentOfStorageActionAtEverySupportedFontSize() {
        val scale = androidx.compose.runtime.mutableFloatStateOf(1f)
        val edit = DashboardEditState().apply { setEditing(true) }
        var settings = 0
        lateinit var window: android.view.View
        compose.setContent {
            window = androidx.compose.ui.platform.LocalView.current.rootView
            val d = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
                androidx.compose.ui.unit.Density(d.density, scale.floatValue)) {
                Oe3Theme(theme = ThemeCatalog.moonshotDark, reduceMotion = true) {
                    DashboardScreen(dashboardOverviewScreenshotState(),
                        DashboardActions(openStorageSettings = { settings++ }), edit = edit)
                }
            }
        }
        listOf(1f, 1.3f, 2f).forEachIndexed { index, value ->
            compose.runOnIdle { scale.floatValue = value }
            val storage = compose.onNodeWithText("存储设置").performScrollTo().assertIsDisplayed()
            val hide = compose.onNodeWithTag("dashboard:hide:Storage").assertIsDisplayed()
            val a = storage.fetchSemanticsNode().touchBoundsInRoot
            val b = hide.fetchSemanticsNode().touchBoundsInRoot
            org.junit.Assert.assertTrue("Independent 48dp targets at $value: $a / $b",
                !a.overlaps(b) && a.height >= 48f && b.height >= 48f && b.width >= 48f)
            storage.performTouchInput { click(center) }
            assertEquals(index + 1, settings)
            org.junit.Assert.assertTrue(DashboardCardId.Storage in edit.visible)
            if (value == 2f) {
                // Diagnostic rendering only. Never write or update a comparison baseline.
                val png = java.io.File("build/reports/w05-04/editing-dark-font200.png")
                png.parentFile.mkdirs()
                // Draw the Robolectric native View tree directly: device PixelCopy has no hardware
                // frame callback in this zero-device test. The geometry assertions use touch bounds.
                val bitmap = compose.runOnIdle { window.drawToBitmap() }
                png.outputStream().use { stream ->
                    check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, stream))
                }
            }
        }
        compose.onNodeWithTag("dashboard:hide:Storage").performTouchInput { click(center) }
        org.junit.Assert.assertTrue(DashboardCardId.Storage in edit.hidden)
        assertEquals(3, settings)
    }

    @Test fun expandedLayoutUsesSavedOrderAfterMovingOrHidingThePrimaryCard() {
        val edit = DashboardEditState()
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.moonshotLight, reduceMotion = true) {
                DashboardScreen(dashboardOverviewScreenshotState(), DashboardActions(), edit = edit)
            }
        }
        compose.runOnIdle {
            edit.setEditing(true)
            edit.moveVisible(0, 1)
            edit.setEditing(false)
        }
        val storage = compose.onNodeWithText("存储").fetchSemanticsNode().boundsInRoot
        val primary = compose.onNodeWithTag("dashboard:primary").fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertTrue(storage.right < primary.left)
        compose.runOnIdle {
            edit.setEditing(true)
            edit.hide(DashboardCardId.Primary)
            edit.setEditing(false)
        }
        compose.onNodeWithTag("dashboard:two-pane").assertExists()
        compose.onNodeWithTag("dashboard:primary").assertDoesNotExist()
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w320dp-h820dp-mdpi")
    fun compactResourceTilesStackAtLargeFontScale() {
        val scale = mutableFloatStateOf(1f)
        val edit = DashboardEditState().apply {
            setEditing(true)
            hide(DashboardCardId.Primary)
            hide(DashboardCardId.Storage)
            hide(DashboardCardId.Recent)
            setEditing(false)
        }
        compose.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, scale.floatValue)) {
                Oe3Theme(theme = ThemeCatalog.moonshotDark, reduceMotion = true) {
                    DashboardScreen(dashboardOverviewScreenshotState(), DashboardActions(), edit = edit)
                }
            }
        }
        val cpu = compose.onNodeWithText("CPU")
        val memory = compose.onNodeWithText("内存")
        assertTrue(cpu.fetchSemanticsNode().boundsInRoot.right < memory.fetchSemanticsNode().boundsInRoot.left)

        compose.runOnIdle { scale.floatValue = 2f }
        cpu.assertIsDisplayed()
        memory.assertIsDisplayed()
        assertTrue(cpu.fetchSemanticsNode().boundsInRoot.bottom < memory.fetchSemanticsNode().boundsInRoot.top)
    }

    @Test fun emptyAndReadFailureHaveDifferentRecoveryActions() {
        val state = androidx.compose.runtime.mutableStateOf(dashboardOverviewScreenshotState().copy(
            instanceCount = 0, runningCount = 0, primary = null, recent = emptyList(), listFailed = true))
        var refreshes = 0
        var creates = 0
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.moonshotDark, reduceMotion = true) {
                DashboardScreen(state.value, DashboardActions(refresh = { refreshes++ }, createInstance = { creates++ }))
            }
        }
        compose.onNodeWithText("创建实例").assertDoesNotExist()
        compose.onNodeWithText("重新读取").performClick()
        assertEquals(1, refreshes)
        compose.runOnIdle { state.value = state.value.copy(listFailed = false) }
        compose.onNodeWithText("创建实例").performClick()
        assertEquals(1, creates)
    }

    @Test fun desktopActionExistsOnlyForALiveCardWithDesktopCapability() {
        val base = dashboardOverviewScreenshotState()
        val vm = base.primary!!
        val model = androidx.compose.runtime.mutableStateOf(vm)
        var desktop = 0
        var terminals = 0
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.moonshotDark, reduceMotion = true) {
                DashboardScreen(base.copy(primary = model.value), DashboardActions(
                    openDesktop = { desktop++ }, openTerminal = { terminals++ }))
            }
        }
        compose.onNodeWithTag("dashboard:desktop").assertDoesNotExist()
        compose.onNodeWithTag("dashboard:continuity").performClick()
        assertEquals(1, terminals)
        compose.runOnIdle { model.value = vm.copy(canOpenDesktop = true) }
        compose.onNodeWithTag("dashboard:desktop").performClick()
        assertEquals(1, desktop)
        compose.runOnIdle { model.value = vm.copy(workspace = WorkspaceInstanceStatus.Unavailable, canOpenDesktop = true) }
        compose.onNodeWithTag("dashboard:desktop").assertDoesNotExist()
        compose.onNodeWithTag("dashboard:continuity").assertDoesNotExist()
    }

    @Test fun failurePersistsAcrossRecreationWithoutReplayingLaunchAndCanRetryAtZeroMotion() {
        val base = dashboardOverviewScreenshotState()
        val state = base.copy(primary = base.primary!!.copy(status = DashboardStatus.Stopped,
            workspace = WorkspaceInstanceStatus.Offline, canOpenTerminal = false, canLaunch = true))
        var launches = 0
        var receipt: ((String?) -> Unit)? = null
        val actions = DashboardActions(launchWithReceipt = { _, finish -> launches++; receipt = finish })
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            val density = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
                androidx.compose.ui.unit.Density(density.density, 2f)) {
                Oe3Theme(theme = ThemeCatalog.moonshotLight, reduceMotion = true) {
                    check(io.github.nyzeep.orchestella.ui.oe3.theme.Oe3ThemeValues.info.fontScale >= 2f)
                    DashboardScreen(state, actions)
                }
            }
        }
        compose.onNodeWithTag("dashboard:two-pane").assertExists()
        compose.onNodeWithTag("dashboard:desktop").assertDoesNotExist()
        repeat(5) { compose.onNodeWithTag("dashboard:continuity").performClick() }
        assertEquals(1, launches)
        compose.runOnIdle { receipt!!("Port unavailable") }
        compose.onNodeWithText("Port unavailable").assertExists()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Port unavailable").assertExists()
        assertEquals(1, launches)
        compose.onNodeWithTag("dashboard:continuity").performClick()
        assertEquals(2, launches)
        compose.runOnIdle { receipt!!(null) }
        compose.onNodeWithText("Port unavailable").assertDoesNotExist()
    }
}
