package io.github.nyzeep.orchestella

import android.app.Application
import android.graphics.Rect
import android.view.View
import android.widget.FrameLayout
import androidx.core.graphics.Insets
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.terminal.TerminalDrawerPanel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w640dp-h360dp-mdpi")
class TerminalActivitySettingsTest {
    @Test
    fun advancedSettingsOpensFromTheDrawerWithoutFinishingTheTerminal() {
        Robolectric.buildActivity(TerminalActivity::class.java).setup().use { controller ->
            val terminal = controller.get()
            val drawer = terminal.drawer()
            drawer.openDrawer(GravityCompat.END, false)

            advancedSettingsButton(drawer).performClick()

            val intent = shadowOf(terminal).nextStartedActivity
            assertEquals(SettingsSubActivity::class.java.name, intent.component?.className)
            assertEquals(SettingsSubActivity.SECTION_ADVANCED, intent.getStringExtra(SettingsSubActivity.EXTRA_SECTION))
            assertFalse(terminal.isFinishing)
        }
    }

    @Test
    fun advancedSettingsKeepsAFullTouchTargetInAShortWindowWithTheKeyboardOpen() {
        Robolectric.buildActivity(TerminalActivity::class.java).setup().use { controller ->
            val drawer = controller.get().drawer()
            val panel = drawer.getChildAt(1) as TerminalDrawerPanel
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 24, 0, 0))
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, 232))
                .build()
            ViewCompat.dispatchApplyWindowInsets(panel, insets)
            drawer.openDrawer(GravityCompat.END, false)
            drawer.measure(
                View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
            )
            drawer.layout(0, 0, 640, 360)

            val visibleTarget = Rect()
            assertTrue(advancedSettingsButton(panel).getGlobalVisibleRect(visibleTarget))
            assertTrue("visible target: $visibleTarget", visibleTarget.width() >= 48 && visibleTarget.height() >= 48)
            assertTrue(visibleTarget.top >= 24)
            assertTrue(visibleTarget.bottom <= 360 - 232)
        }
    }

    private fun advancedSettingsButton(root: View): View {
        val matches = ArrayList<View>()
        root.findViewsWithText(matches, "高级设置", View.FIND_VIEWS_WITH_TEXT)
        return matches.single()
    }

    private fun TerminalActivity.drawer(): DrawerLayout =
        findViewById<FrameLayout>(android.R.id.content).getChildAt(0) as DrawerLayout
}
