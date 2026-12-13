package io.github.nyzeep.orchestella.ui

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.core.graphics.ColorUtils
import androidx.core.view.children
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.nyzeep.orchestella.InstanceDetailActivity
import io.github.nyzeep.orchestella.MobileAuxiliaryKeyBar
import io.github.nyzeep.orchestella.R
import io.github.nyzeep.orchestella.StickyModifierStateMachine
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Colors
import io.github.nyzeep.orchestella.ui.theme.AppTheme
import io.github.nyzeep.orchestella.ui.theme.ThemeApplier
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import io.github.nyzeep.orchestella.ui.theme.ThemeColors
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import java.time.Clock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
class LegacyButtonLayoutTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun screenLayoutsUseOnlyStandardOrCompactButtons() {
        val context = ContextThemeWrapper(app, R.style.Theme_Orchestella)
        val layouts = listOf(
            R.layout.activity_about,
            R.layout.activity_instance_detail,
            R.layout.layout_settings_section_mirror,
            R.layout.layout_settings_section_system,
        )
        for (layout in layouts) {
            val root = LayoutInflater.from(context).inflate(layout, null) as ViewGroup
            val buttons = descendantsOf(root).filterIsInstance<MaterialButton>().toList()
            assertTrue("No buttons tested in ${context.resources.getResourceEntryName(layout)}", buttons.isNotEmpty())
            for (button in buttons) {
                generateSequence(button as View) { it.parent as? View }.forEach { it.visibility = View.VISIBLE }
            }
            root.measure(
                View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
            )
            root.layout(0, 0, root.measuredWidth, root.measuredHeight)
            buttons.forEach(::assertButtonGeometry)
        }
    }

    @Test
    fun destructiveMaterialDialogUsesCompactGeometryAndDistinctActionWeights() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val context = ContextThemeWrapper(controller.get(), R.style.Theme_Orchestella)
            val dialog = MaterialAlertDialogBuilder(context)
                .setMessage("Delete this instance?")
                .setPositiveButton("Delete", null)
                .setNegativeButton("Cancel", null)
                .show()
            try {
                ThemeApplier.apply(dialog, destructiveConfirmation = true)
                val decor = checkNotNull(dialog.window).decorView
                decor.measure(
                    View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.AT_MOST),
                )
                decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
                val delete = dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE) as MaterialButton
                val cancel = dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE) as MaterialButton
                for (button in listOf(delete, cancel)) {
                    assertButtonGeometry(button)
                    assertEquals(36, button.height - button.insetTop - button.insetBottom)
                }
                val theme = ThemeStore(context).resolve(context)
                assertEquals(Oe3Colors.resolve(theme).error, delete.backgroundTintList?.defaultColor)
                assertEquals(Color.TRANSPARENT, cancel.backgroundTintList?.defaultColor)
                saveTheme(ThemeCatalog.mascotDark)
                ThemeApplier.apply(dialog)
                assertEquals(Oe3Colors.resolve(ThemeCatalog.mascotDark).error, delete.backgroundTintList?.defaultColor)
                assertEquals(Color.TRANSPARENT, cancel.backgroundTintList?.defaultColor)
            } finally {
                dialog.dismiss()
            }
        }
    }

    @Test
    fun legacySecondaryActionContrastUsesItsCompositedFill() {
        val context = ContextThemeWrapper(app, R.style.Theme_Orchestella)
        ThemeStore(app).setUiSurfaceOpacityPercent(55)
        val theme = ThemeCatalog.mascotDark.copy(background = Color.BLACK, surface = Color.WHITE, text = 0xFF2E323B.toInt())
        val button = MaterialButton(context)
        ThemeApplier.setRole(button, ThemeApplier.Role.SECONDARY_ACTION)
        ThemeApplier.apply(button, theme)

        val fill = requireNotNull(button.backgroundTintList).defaultColor
        assertEquals(255, Color.alpha(fill))
        val ratio = ThemeColors.contrast(button.currentTextColor, fill)
        assertTrue("Secondary action contrast is $ratio", ratio >= 4.5)
    }

    @Test
    fun instanceSegmentsInLightTheme() = captureInstanceSegments(ThemeCatalog.mascotLight, "light")

    @Test
    fun instanceSegmentsInDarkTheme() = captureInstanceSegments(ThemeCatalog.mascotDark, "dark")

    @Test
    fun auxiliaryKeycapsInLightTheme() = captureAuxiliaryKeycaps(ThemeCatalog.mascotLight, "light")

    @Test
    fun auxiliaryKeycapsInDarkTheme() = captureAuxiliaryKeycaps(ThemeCatalog.mascotDark, "dark")

    private fun captureAuxiliaryKeycaps(theme: AppTheme, mode: String) {
        saveTheme(theme)
        Robolectric.buildActivity(Activity::class.java).create().start().use { controller ->
            val activity = controller.get()
            val context = ContextThemeWrapper(activity, R.style.Theme_Orchestella)
            val keybar = MobileAuxiliaryKeyBar(context)
            keybar.setStateMachine(StickyModifierStateMachine())
            activity.setContentView(keybar, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
            controller.visible()

            val keycaps = descendantsOf(keybar).filterIsInstance<Button>().toList()
            val ctrl = keycaps.single { it.text == "CTRL" }
            fun keyStops(key: Button): List<Int> {
                val face = (key.background as InsetDrawable).drawable!!.current as GradientDrawable
                face.colors?.let { return it.toList() }
                val colors = requireNotNull(face.color)
                return listOf(colors.getColorForState(key.drawableState, colors.defaultColor))
            }
            val releasedFill = keyStops(ctrl)
            assertTrue(ctrl.performClick())
            assertTrue(ctrl.isSelected)
            assertNotEquals(releasedFill, keyStops(ctrl))
            for (key in keycaps) {
                assertEquals(key.text.toString(), 48, key.height)
                assertTrue("${key.text} has only ${key.width}dp touch width", key.width >= 48)
                val inset = Rect()
                key.background.getPadding(inset)
                assertEquals(key.text.toString(), 36, key.height - inset.top - inset.bottom)
                val ratio = keyStops(key).minOf { stop ->
                    listOf(Color.BLACK, Color.WHITE).minOf { backdrop ->
                        ThemeColors.contrast(key.currentTextColor, ColorUtils.compositeColors(stop, backdrop))
                    }
                }
                assertTrue("${key.text} contrast is $ratio in $mode", ratio >= 4.5)
            }
            captureView(activity, keybar).captureRoboImage("src/test/screenshots/legacy/auxiliary-keys-$mode.png")
        }
    }

    private fun captureInstanceSegments(theme: AppTheme, mode: String) {
        saveTheme(theme)
        val instanceStore = InstanceLifecycle.FileStore(app.filesDir.toPath().resolve("instances"))
        val instances = InstanceLifecycle.Controller(instanceStore, Clock.systemUTC())
        val instance = instances.create(
            InstanceLifecycle.DistroReference("alpine", "3.22.2"),
            app.filesDir.toPath().resolve("test-volume.raw"),
        )
        val intent = Intent(app, InstanceDetailActivity::class.java)
            .putExtra(InstanceDetailActivity.EXTRA_INSTANCE_ID, instance.id())
        Robolectric.buildActivity(InstanceDetailActivity::class.java, intent).create().start().visible().use { controller ->
            val activity = controller.get()
            val strip = activity.findViewById<ViewGroup>(R.id.detail_nav_toggle_group)
            val scroller = strip.parent as ViewGroup
            val buttons = descendantsOf(strip).filterIsInstance<MaterialButton>().toList()
            assertEquals(5, buttons.size)
            buttons.forEach(::assertButtonGeometry)
            val overview = activity.findViewById<MaterialButton>(R.id.tab_detail_overview)
            val hardware = activity.findViewById<MaterialButton>(R.id.tab_detail_hardware)
            val hardwareSection = activity.findViewById<View>(R.id.container_detail_hardware)
            assertEquals(listOf(overview), buttons.filter { it.isChecked || it.isSelected })
            assertEquals(View.GONE, hardwareSection.visibility)
            assertTrue(hardware.performClick())
            assertEquals(listOf(hardware), buttons.filter { it.isChecked || it.isSelected })
            assertEquals(View.VISIBLE, hardwareSection.visibility)
            assertTrue(hardware.performClick())
            assertEquals(listOf(hardware), buttons.filter { it.isChecked || it.isSelected })

            fun fill(button: MaterialButton): Int {
                val tint = requireNotNull(button.backgroundTintList)
                return tint.getColorForState(button.drawableState, tint.defaultColor)
            }
            val inactiveFill = fill(overview)
            val activeFill = fill(hardware)
            assertNotEquals("Selected segment needs a distinct fill", inactiveFill, activeFill)
            for (button in buttons) {
                val ratio = ThemeColors.contrast(button.currentTextColor, fill(button))
                assertTrue("${button.text} contrast is $ratio in $mode", ratio >= 4.5)
                button.jumpDrawablesToCurrentState()
            }
            captureView(activity, scroller).captureRoboImage("src/test/screenshots/legacy/instance-segments-$mode.png")

            hardware.isFocusableInTouchMode = true
            assertTrue(hardware.requestFocus())
            hardware.jumpDrawablesToCurrentState()
            val focused = captureView(activity, hardware)
            val focusedFace = focused.getPixel(focused.width / 2, hardware.insetTop + 3)
            assertNotEquals("Keyboard focus must visibly change the face", activeFill, focusedFace)
            assertEquals(fill(hardware), focusedFace)
            assertTrue(ThemeColors.contrast(hardware.currentTextColor, focusedFace) >= 4.5)

            hardware.clearFocus()
            hardware.isPressed = true
            assertEquals(Color.TRANSPARENT, (hardware.background as RippleDrawable).effectColor.defaultColor)
            val pressed = captureView(activity, hardware)
            val pressedFace = pressed.getPixel(pressed.width / 2, hardware.insetTop + 3)
            assertNotEquals("Press must visibly change the face", activeFill, pressedFace)
            assertEquals(fill(hardware), pressedFace)
            assertTrue(ThemeColors.contrast(hardware.currentTextColor, pressedFace) >= 4.5)
            hardware.isPressed = false
        }
    }

    private fun saveTheme(theme: AppTheme) {
        ThemeStore(app).apply {
            setThemeId(theme.id)
            setMode(if (theme.isDark) ThemeStore.Mode.DARK else ThemeStore.Mode.LIGHT)
        }
    }

    private fun captureView(activity: Activity, view: View): Bitmap {
        val location = IntArray(2)
        view.getLocationInWindow(location)
        val (left, top) = location
        val area = Rect(left, top, left + view.width, top + view.height)
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        val mainLooper = Looper.getMainLooper()
        var copyStatus = -1
        PixelCopy.request(activity.window, area, bitmap, { copyStatus = it }, Handler(mainLooper))
        shadowOf(mainLooper).idle()
        assertEquals("PixelCopy status", PixelCopy.SUCCESS, copyStatus)
        return bitmap
    }

    private fun descendantsOf(container: ViewGroup): Sequence<View> = container.children.flatMap { child ->
        if (child is ViewGroup) sequenceOf(child) + descendantsOf(child) else sequenceOf(child)
    }

    private fun assertButtonGeometry(button: MaterialButton) {
        val label = button.text.toString()
        assertEquals(label, 48, button.height)
        assertTrue("$label has only ${button.width}dp touch width", button.width >= 48)
        val visualHeight = button.height - button.insetTop - button.insetBottom
        assertTrue("$label has ${visualHeight}dp of visible height", visualHeight in listOf(44, 36))
        val bounds = RectF(0f, 0f, button.width.toFloat(), visualHeight.toFloat())
        val shape = button.shapeAppearanceModel
        val cornerSizes = listOf(shape.topLeftCornerSize, shape.topRightCornerSize,
            shape.bottomRightCornerSize, shape.bottomLeftCornerSize)
        for (corner in cornerSizes) {
            val radius = corner.getCornerSize(bounds)
            assertTrue("$label has a ${radius}dp corner at ${visualHeight}dp visual height",
                radius == visualHeight / 2f || (visualHeight == 36 && radius == 12f))
        }
    }
}
