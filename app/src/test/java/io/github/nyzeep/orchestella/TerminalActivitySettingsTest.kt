package io.github.nyzeep.orchestella

import android.app.Application
import android.view.View
import android.widget.FrameLayout
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
class TerminalActivitySettingsTest {
    @Test
    fun advancedSettingsOpensFromTheDrawerWithoutFinishingTheTerminal() {
        Robolectric.buildActivity(TerminalActivity::class.java).setup().use { controller ->
            val terminal = controller.get()
            val drawer = terminal.findViewById<FrameLayout>(android.R.id.content).getChildAt(0) as DrawerLayout
            drawer.openDrawer(GravityCompat.END, false)

            val matches = ArrayList<View>()
            drawer.findViewsWithText(matches, "高级设置", View.FIND_VIEWS_WITH_TEXT)
            matches.single().performClick()

            val intent = shadowOf(terminal).nextStartedActivity
            assertEquals(SettingsSubActivity::class.java.name, intent.component?.className)
            assertEquals(SettingsSubActivity.SECTION_ADVANCED, intent.getStringExtra(SettingsSubActivity.EXTRA_SECTION))
            assertFalse(terminal.isFinishing)
        }
    }
}
