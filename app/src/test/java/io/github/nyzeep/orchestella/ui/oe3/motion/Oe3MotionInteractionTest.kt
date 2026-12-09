package io.github.nyzeep.orchestella.ui.oe3.motion

import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
import androidx.activity.BackEventCompat
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import android.view.ViewGroup
import android.widget.Button
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ui.design.components.*
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3GlassTabs
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.shell.Oe3Tab
import io.github.nyzeep.orchestella.ui.shell.nav.Oe3NavBar
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w393dp-h700dp-mdpi")
class Oe3MotionInteractionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun regrabMovingSheetAtHalfwayKeepsOffsetAndRealReleaseVelocityChoosesDirectionalAnchor() {
        lateinit var sheet: Oe3GlassSheetState
        compose.mainClock.autoAdvance = false
        compose.setContent { sheet = rememberOe3GlassSheetState(Oe3SheetAnchor.Expanded) }
        compose.runOnIdle { sheet.settle(Oe3SheetAnchor.Hidden, false) }
        compose.mainClock.advanceTimeUntil(600) { sheet.offset >= .5f }
        compose.runOnIdle {
            val halfway = sheet.offset
            assertTrue(halfway in .50f.. .75f)
            sheet.grab()
            assertEquals(halfway, sheet.offset, 0f)
            sheet.dragBy(-20f, 200f)
            assertEquals(halfway - .1f, sheet.offset, .001f)
            sheet.release(-900f, 200f, 1f, false)
            assertEquals(Oe3SheetAnchor.Expanded, sheet.anchor)
        }
        compose.mainClock.advanceTimeBy(1000)
        compose.runOnIdle {
            assertEquals(0f, sheet.offset, 0f)
            sheet.grab(); sheet.dragBy(-50f, 200f)
            assertTrue(sheet.offset < 0f && sheet.offset > -.25f)
            val outset = sheet.offset; sheet.grab(); sheet.dragBy(0f, 200f)
            assertEquals(outset, sheet.offset, .0001f)
            sheet.release(0f, 200f, 1f, true)
            assertEquals(0f, sheet.offset, 0f)
            sheet.grab(); sheet.dragBy(110f, 200f); sheet.release(9000f, 200f, 1f, true)
            assertEquals(Oe3SheetAnchor.Half, sheet.anchor)
            assertEquals(.5f, sheet.offset, 0f)
        }
    }

    @Test fun programmaticSheetRetargetKeepsVelocityWhileANewGrabOrIntentClearsBackPreview() {
        lateinit var sheet: Oe3GlassSheetState
        compose.mainClock.autoAdvance = false
        compose.setContent { sheet = rememberOe3GlassSheetState(Oe3SheetAnchor.Expanded) }
        for (fraction in listOf(.25f, .50f, .75f)) {
            compose.runOnIdle { sheet.settle(Oe3SheetAnchor.Expanded, true); sheet.settle(Oe3SheetAnchor.Hidden, false) }
            compose.mainClock.advanceTimeUntil(800) { sheet.offset >= fraction }
            compose.runOnIdle {
                val position = sheet.offset
                val velocity = sheet.velocity
                assertTrue("sheet must actually be moving", velocity > .1f)
                sheet.settle(Oe3SheetAnchor.Expanded, false)
                assertEquals(position, sheet.offset, 0f)
                assertEquals("a programmatic target is not a zero-speed pointer release", velocity, sheet.velocity, 0f)
            }
            compose.mainClock.advanceTimeBy(900)
            compose.runOnIdle { assertEquals(0f, sheet.offset, 0f) }
        }
        compose.runOnIdle {
            sheet.backPreview(0f, .6f, false)
            assertEquals(.6f, sheet.backProgress, 0f)
            sheet.settle(Oe3SheetAnchor.Half, false)
            assertEquals("new intent drops edge scaling immediately", 0f, sheet.backProgress, 0f)
            sheet.backPreview(.5f, .4f, false)
            sheet.grab()
            assertEquals(0f, sheet.backProgress, 0f)
            sheet.release(0f, 400f, 1f, false)
            assertEquals("pointer release explicitly owns velocity", 0f, sheet.velocity, 0f)
        }
    }

    @Test fun sheetTouchAndPredictiveCancelUseLivePositionAndClosingLayerHasNoChildHits() {
        lateinit var sheet: Oe3GlassSheetState
        var clicksBehind = 0
        var clicksOnSheet = 0
        compose.mainClock.autoAdvance = false
        compose.setContent {
            sheet = rememberOe3GlassSheetState(Oe3SheetAnchor.Expanded)
            Box(Modifier.size(250.dp).testTag("viewport")) {
                Box(Modifier.matchParentSize().clickable { clicksBehind++ })
                Oe3AnchoredGlassSheet(sheet, false, Modifier.matchParentSize()) {
                    Box(Modifier.matchParentSize().testTag("sheet-body").clickable { clicksOnSheet++ })
                }
            }
        }
        compose.onNodeWithTag("sheet-body").performTouchInput {
            swipe(topCenter + androidx.compose.ui.geometry.Offset(0f, 8f), center, 300)
        }
        compose.mainClock.advanceTimeBy(900)
        compose.runOnIdle {
            assertNotEquals(Oe3SheetAnchor.Expanded, sheet.anchor)
            sheet.settle(Oe3SheetAnchor.Expanded, true)
        }
        compose.mainClock.advanceTimeByFrame()
        val dispatcher = compose.activity.onBackPressedDispatcher
        compose.runOnUiThread {
            dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, BackEventCompat.EDGE_LEFT))
            dispatcher.dispatchOnBackProgressed(BackEventCompat(30f, 0f, .4f, BackEventCompat.EDGE_LEFT))
        }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle { assertTrue("predictive edge preview", sheet.offset in .35f.. .45f) }
        compose.runOnUiThread { dispatcher.dispatchOnBackCancelled() }
        compose.mainClock.advanceTimeBy(900)
        compose.runOnIdle {
            assertEquals(Oe3SheetAnchor.Expanded, sheet.anchor); assertEquals(0f, sheet.offset, 0f)
            sheet.settle(Oe3SheetAnchor.Hidden, false)
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("sheet-body").assertDoesNotExist()
        compose.onNodeWithTag("viewport").performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(1, clicksBehind); assertEquals(0, clicksOnSheet) }
    }

    @Test fun changingToZeroScaleDuringPredictiveBackHonorsTheLatestPolicyUntilCommit() {
        lateinit var sheet: Oe3GlassSheetState
        val reduced = mutableStateOf(false)
        compose.setContent {
            sheet = rememberOe3GlassSheetState(Oe3SheetAnchor.Expanded)
            Oe3AnchoredGlassSheet(sheet, reduced.value, Modifier.size(250.dp)) {
                androidx.compose.material3.Text(if (reduced.value) "零" else "正常")
            }
        }
        val dispatcher = compose.activity.onBackPressedDispatcher
        compose.runOnUiThread {
            dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, BackEventCompat.EDGE_LEFT))
            dispatcher.dispatchOnBackProgressed(BackEventCompat(20f, 0f, .4f, BackEventCompat.EDGE_LEFT))
        }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(.4f, sheet.backProgress, .001f)
            reduced.value = true
        }
        compose.onNodeWithText("零").assertExists()
        compose.runOnIdle { assertEquals(0f, sheet.offset, 0f); assertEquals(0f, sheet.backProgress, 0f) }
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread {
            dispatcher.dispatchOnBackProgressed(BackEventCompat(60f, 0f, .85f, BackEventCompat.EDGE_LEFT))
        }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle { assertEquals(0f, sheet.offset, 0f); assertEquals(0f, sheet.backProgress, 0f) }
        compose.runOnUiThread { dispatcher.onBackPressed() }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle { assertEquals(Oe3SheetAnchor.Hidden, sheet.anchor); assertEquals(1f, sheet.offset, 0f) }
    }

    @Test fun heroLaunchIsImmediateAndLateFailureCannotRewindNextAttempt() {
        lateinit var hero: Oe3HeroLaunchController
        lateinit var first: Oe3HeroLaunchController.Attempt
        var starts = 0
        val reduced = mutableStateOf(false)
        val rect = Rect(10f, 20f, 170f, 110f)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            hero = rememberOe3HeroLaunchController(reduced.value)
            androidx.compose.material3.Text(if (reduced.value) "0×" else "1×",
                Modifier.clickable { reduced.value = !reduced.value })
        }
        compose.runOnIdle {
            hero.press("vm", rect)
            hero.launch("vm") { starts++; first = it }
            hero.launch("vm") { fail("duplicate coordinator invocation") }
            assertEquals(1, starts); assertEquals(rect, hero.sourceBounds)
            hero.progress(first, .37f)
            assertEquals(Oe3HeroPhase.Lifting("vm", .37f), hero.phase)
        }
        compose.mainClock.advanceTimeUntil(800) { hero.liftFraction >= .5f }
        compose.runOnIdle {
            val current = hero.liftFraction
            hero.finish(first, "资源缺失")
            assertEquals(Oe3HeroPhase.ReboundingFailure("vm", "资源缺失"), hero.phase)
            assertEquals(current, hero.liftFraction, 0f)
        }
        compose.mainClock.advanceTimeBy(900)
        compose.runOnIdle { assertEquals(0f, hero.liftFraction, 0f) }
        // The OS policy is a recomposition, not animation time. Let it reach composition
        // (and semantic observers) before freezing the clock for the synchronous contract.
        compose.mainClock.autoAdvance = true
        compose.onNodeWithText("1×").performClick()
        compose.waitForIdle()
        assertTrue(reduced.value)
        compose.onNodeWithText("0×").assertExists()
        compose.mainClock.autoAdvance = false
        compose.runOnIdle {
            hero.launch("vm", rect) {
                starts++
                assertEquals(1f, hero.liftFraction, 0f)
                hero.finish(first, "stale"); hero.progress(first, .9f)
                assertEquals(Oe3HeroPhase.Lifting("vm", null), hero.phase)
                hero.finish(it); hero.finish(it, "duplicate")
            }
            assertEquals(Oe3HeroPhase.HandedOff("vm"), hero.phase)
            assertEquals(2, starts); assertEquals(0f, hero.liftFraction, 0f)
        }
    }

    @Test fun externalSelectionAndZeroScaleDuringScrubWinWithoutSyntheticSelection() {
        val changes = mutableListOf<Int>()
        val selected = mutableStateOf(Oe3Tab.Workstation)
        val reduced = mutableStateOf(false)
        compose.setContent {
            Oe3Theme(ThemeCatalog.mascotLight, reduceMotion = reduced.value) {
                Oe3NavBar(selected.value, { changes.add(it.ordinal); selected.value = it })
            }
        }
        val bar = compose.onNodeWithTag("shell:nav-bar")
        compose.mainClock.autoAdvance = false
        bar.performTouchInput {
            down(centerLeft + androidx.compose.ui.geometry.Offset(30f, 0f))
            moveBy(androidx.compose.ui.geometry.Offset(100f, 0f))
        }
        compose.runOnIdle { selected.value = Oe3Tab.Config; reduced.value = true }
        compose.mainClock.advanceTimeBy(64)
        bar.performTouchInput { up() }
        compose.mainClock.autoAdvance = true
        compose.onNodeWithText(Oe3Tab.Config.label).assertIsSelected()
        assertTrue("cancellation is not a new selection", changes.isEmpty())
        val pill = compose.onNodeWithTag("shell:nav-pill", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val cell = compose.onNodeWithText(Oe3Tab.Config.label).getUnclippedBoundsInRoot()
        assertEquals((cell.left.value + cell.right.value) / 2f, (pill.left.value + pill.right.value) / 2f, 2f)
    }

    @Test fun fiveRapidTabsAndDestinationsDeliverEveryTapButOnlyTrueReselects() {
        compose.mainClock.autoAdvance = false
        val tabs = mutableListOf<Int>(); val nav = mutableListOf<Int>(); val again = mutableListOf<Int>()
        compose.setContent {
            var index by remember { mutableIntStateOf(0) }
            var destination by remember { mutableStateOf(Oe3Tab.entries[0]) }
            Oe3Theme(ThemeCatalog.mascotLight, reduceMotion = false) {
                Column {
                    Oe3GlassTabs(listOf("One","Two","Three"), index, { tabs.add(it); index = it })
                    Oe3NavBar(destination, { nav.add(it.ordinal); destination = it }, onTabReselected = { again.add(it.ordinal) })
                }
            }
        }
        val steps = listOf(2,1,2,2,0)
        steps.forEach { next ->
            compose.onNodeWithText(listOf("One","Two","Three")[next]).performClick()
            compose.onNodeWithText(Oe3Tab.entries[next].label).performClick()
            compose.mainClock.advanceTimeBy(32)
        }
        assertEquals(steps, tabs); assertEquals(steps, nav); assertEquals(listOf(2), again)
        compose.mainClock.advanceTimeBy(1000)
        compose.onNodeWithText("One").assertIsSelected()
        compose.onNodeWithText(Oe3Tab.entries[0].label).assertIsSelected()
        val a = compose.onNodeWithText("One").getUnclippedBoundsInRoot()
        val b = compose.onNodeWithTag("oe3:tabs-lens").getUnclippedBoundsInRoot()
        assertEquals((a.left.value+a.right.value)/2f, (b.left.value+b.right.value)/2f, 1f)
    }

    @Test fun stopDuringExitAndActivityRecreationKeepNoStaleLayerOrSecondCallback() {
        val host = OeDialogHost.attach(compose.activity)
        var closes = 0
        compose.setContent { Box(Modifier.size(80.dp)) }
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { host.show(OeDialogSpec("草稿", input = OeDialogInput(initial = "中文"), onDismissed = { closes++ })) }
        compose.mainClock.advanceTimeBy(64)
        compose.onNodeWithText("中文").assertExists()
        compose.runOnIdle { host.dismiss() }
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        compose.mainClock.advanceTimeBy(32)
        compose.runOnIdle { assertEquals(1, closes) }
        compose.onNodeWithText("草稿").assertDoesNotExist()
        compose.activityRule.scenario.recreate()
        compose.runOnIdle {
            assertEquals(1, closes)
            assertTrue(compose.activity.findViewById<ViewGroup>(android.R.id.content).childCount <= 1)
        }
    }

    @Test fun closingOverlayDeliversActualWindowTouchAndRestoresFocusBeforeNextClockTick() {
        val activity = compose.activity
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        val host = OeDialogHost.attach(activity)
        val scale = Settings.Global.ANIMATOR_DURATION_SCALE
        val old = Settings.Global.getString(activity.contentResolver, scale)
        val button = Button(activity)
        var clicks = 0
        var closes = 0
        val spec = OeDialogSpec("确认", modal = true, negative = OeDialogAction("取消"), onDismissed = { closes++ })
        try {
            compose.runOnUiThread {
                Settings.Global.putString(activity.contentResolver, scale, "1")
                button.isFocusableInTouchMode = true
                button.setOnClickListener { clicks++ }
                activity.setContentView(button)
            }
            compose.waitForIdle()
            compose.runOnUiThread {
                assertTrue("trigger must initially own keyboard focus", button.requestFocus())
                assertSame(button, activity.window.decorView.findFocus())
                host.show(spec)
            }
            compose.mainClock.autoAdvance = false
            compose.mainClock.advanceTimeBy(80)
            compose.onNodeWithText("取消").assertIsFocused()
            compose.runOnUiThread {
                host.dismiss(); host.dismiss()
                assertEquals(1, closes)
                assertSame(button, activity.window.decorView.findFocus())
                assertTrue("visual exit should still be mounted", root.childCount > 1)
                val now = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val e = MotionEvent.obtain(now, now, action, 20f, 20f, 0)
                    try { root.dispatchTouchEvent(e) } finally { e.recycle() }
                }
            }
            compose.waitForIdle()
            compose.runOnIdle { assertEquals(1, clicks); host.show(spec) }
            compose.mainClock.advanceTimeBy(500)
            compose.onNodeWithText("取消").assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(2, closes) }
            compose.mainClock.advanceTimeBy(1000)
            compose.runOnIdle { assertEquals(1, root.childCount) }
        } finally {
            compose.mainClock.autoAdvance = true
            compose.runOnUiThread { host.dismiss(); Settings.Global.putString(activity.contentResolver, scale, old) }
        }
    }
}
