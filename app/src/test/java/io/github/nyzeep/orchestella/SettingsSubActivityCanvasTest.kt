package io.github.nyzeep.orchestella

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import com.github.takahirom.roborazzi.captureRoboImage
import com.google.android.material.color.MaterialColors
import com.google.android.material.materialswitch.MaterialSwitch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w412dp-h851dp-notnight-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class SettingsSubActivityCanvasTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private fun advancedSettings() = Robolectric.buildActivity(
        SettingsSubActivity::class.java,
        SettingsSubActivity.intent(app, SettingsSubActivity.SECTION_ADVANCED),
    )

    @Test
    fun rendererSwitchUsesTheCurrentPreferenceAfterRestoration() {
        val settings = SettingsManager(app)
        val savedState = Bundle()

        advancedSettings().setup().use { controller ->
            val switch = controller.get().rendererSwitch()
            assertEquals("Canvas 终端渲染器", switch.contentDescription.toString())
            assertTrue(switch.isChecked)
            switch.performClick()
            assertFalse(settings.isTerminalCanvasRendererEnabled)
            controller.saveInstanceState(savedState)
        }

        advancedSettings().setup(savedState).use { controller ->
            val switch = controller.get().rendererSwitch()
            assertFalse(switch.isChecked)
            switch.performClick()
            assertTrue(settings.isTerminalCanvasRendererEnabled)
        }

        advancedSettings().setup(savedState).use { controller ->
            assertTrue(controller.get().rendererSwitch().isChecked)
            assertTrue(settings.isTerminalCanvasRendererEnabled)
        }
    }

    @Test
    fun keepScreenOnSwitchUsesCurrentPreferenceAfterRestoration() {
        val settings = SettingsManager(app)
        val savedState = Bundle()

        advancedSettings().setup().use { controller ->
            val switch = controller.get().keepScreenOnSwitch()
            assertFalse(switch.isChecked)
            switch.performClick()
            assertTrue(settings.isTerminalKeepScreenOn)
            controller.saveInstanceState(savedState)
        }

        // Preference changed externally before recreation; stale saved view state must not overwrite it.
        settings.isTerminalKeepScreenOn = false
        advancedSettings().setup(savedState).use { controller ->
            assertFalse(controller.get().keepScreenOnSwitch().isChecked)
            assertFalse(settings.isTerminalKeepScreenOn)
        }
    }

    @Test
    fun defaultRendererSettingRow() {
        val context = ContextThemeWrapper(app, R.style.Theme_Orchestella)
        val settings = LayoutInflater.from(context).inflate(R.layout.layout_settings_section_advanced, null)
        val switch = settings.findViewById<MaterialSwitch>(R.id.switch_settings_terminal_canvas_renderer)
        switch.isChecked = true
        switch.jumpDrawablesToCurrentState()
        val row = switch.parent as LinearLayout
        row.measure(
            View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        row.layout(0, 0, row.measuredWidth, row.measuredHeight)
        val bitmap = Bitmap.createBitmap(row.width, row.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(MaterialColors.getColor(row, com.google.android.material.R.attr.colorSurfaceContainer))
        row.draw(canvas)
        bitmap.captureRoboImage("src/test/screenshots/terminal/canvas-setting-light-100.png")
    }

    private fun SettingsSubActivity.rendererSwitch(): MaterialSwitch =
        findViewById(R.id.switch_settings_terminal_canvas_renderer)

    private fun SettingsSubActivity.keepScreenOnSwitch(): MaterialSwitch =
        findViewById(R.id.switch_settings_terminal_keep_screen_on)
}
