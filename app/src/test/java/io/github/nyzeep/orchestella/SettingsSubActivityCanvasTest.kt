package io.github.nyzeep.orchestella

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.view.View
import com.github.takahirom.roborazzi.captureRoboImage
import com.google.android.material.color.MaterialColors
import com.google.android.material.materialswitch.MaterialSwitch
import io.github.nyzeep.orchestella.ui.theme.OeTextScaleMode
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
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
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w393dp-h851dp-mdpi")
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
    fun defaultRendererSettingRow() {
        ThemeStore(app).apply {
            setThemeId(ThemeCatalog.mascotLight.id)
            setMode(ThemeStore.Mode.LIGHT)
            setTextScale(OeTextScaleMode.Custom, 100)
        }
        advancedSettings().setup().use { controller ->
            val activity = controller.get()
            val switch = activity.rendererSwitch()
            switch.jumpDrawablesToCurrentState()
            val row = switch.parent as View
            row.measure(
                View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            row.layout(0, 0, row.measuredWidth, row.measuredHeight)
            val bitmap = Bitmap.createBitmap(row.width, row.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(MaterialColors.getColor(row, com.google.android.material.R.attr.colorSurface))
            row.draw(canvas)
            bitmap.captureRoboImage("src/test/screenshots/terminal/canvas-setting-light-100.png")
        }
    }

    private fun SettingsSubActivity.rendererSwitch(): MaterialSwitch =
        findViewById(R.id.switch_settings_terminal_canvas_renderer)
}
