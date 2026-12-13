package io.github.nyzeep.orchestella

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ui.design.components.TerminalChrome
import io.github.nyzeep.orchestella.ui.theme.ThemeColors
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class TerminalChromeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val store = ThemeStore(context.getSharedPreferences("terminal-chrome-test", Context.MODE_PRIVATE))

    @Test
    fun terminalInheritsStudioWallpaperWithoutOverwritingEitherChoice() {
        assertNull(TerminalActivity.terminalWallpaper(store))
        store.setBackgroundUri("content://studio/wallpaper")
        assertEquals("content://studio/wallpaper", TerminalActivity.terminalWallpaper(store))
        assertNull(store.terminalBackgroundUri())
        store.setTerminalBackgroundUri("content://terminal/override")
        store.setBackgroundUri("content://studio/new")
        assertEquals("content://terminal/override", TerminalActivity.terminalWallpaper(store))
        store.setTerminalBackgroundUri(null)
        assertEquals("content://studio/new", TerminalActivity.terminalWallpaper(store))
        store.setBackgroundUri(null)
        assertNull(TerminalActivity.terminalWallpaper(store))
    }

    @Test
    fun controlsRespectExplicitOptOutPerformanceCapAndAccessibility() {
        val theme = store.resolve()
        fun chrome() = TerminalChrome.resolve(context, theme, store)
        store.setUiSurfaceOpacityPercent(74)
        assertTrue(chrome().isGlass)
        assertEquals(74, chrome().opacity)
        store.setUiGlassLevel("none")
        assertFalse(chrome().isGlass)
        store.setUiGlassLevel("ultra")
        store.setUiGlassDeviceCap("l0")
        assertFalse(chrome().isGlass)
        store.setUiGlassMode("always")
        assertTrue(chrome().isGlass)
        Settings.Secure.putInt(context.contentResolver, "high_text_contrast_enabled", 1)
        try {
            assertFalse(chrome().isGlass)
            assertEquals(100, chrome().opacity)
        } finally {
            Settings.Secure.putInt(context.contentResolver, "high_text_contrast_enabled", 0)
        }
        store.setUiGlassMode("off")
        assertFalse(chrome().isGlass)
    }

    @Test
    fun railKeyTracksMaterialAndPressWithoutChangingTouchTargetOrPadding() {
        val theme = store.resolve()
        val rail = MobileAuxiliaryKeyBar(context)
        rail.setWorkspaceRailEnabled(true)
        val key = firstButton(rail)!!
        val target = key.minimumHeight
        val padding = key.paddingStart
        fun face() = (key.background as InsetDrawable).drawable!!.current as GradientDrawable
        store.setUiGlassMode("always")
        rail.applyTheme(theme, TerminalChrome.resolve(context, theme, store))
        val rest = face().colors!!
        assertEquals(3, rest.size)
        key.isPressed = true
        assertFalse(rest.contentEquals(face().colors!!))
        key.isPressed = false
        assertTrue(rest.contentEquals(face().colors!!))
        store.setUiGlassMode("off")
        rail.applyTheme(theme, TerminalChrome.resolve(context, theme, store))
        assertNull(face().colors)
        assertEquals(target, key.minimumHeight)
        assertEquals(padding, key.paddingStart)
        assertFalse(key.isFocusable)
    }

    @Test
    fun translucentKeyStopsStayReadableOverLightAndDarkWallpapers() {
        store.setUiSurfaceOpacityPercent(55)
        val chrome = TerminalChrome.resolve(context, store.resolve(), store)
        for (fill in listOf(Color.WHITE, Color.BLACK, 0xff8954bd.toInt())) {
            val ink = ThemeColors.onColor(fill)
            for (stop in chrome.surface(fill, 12f, ink).colors!!) {
                for (underlay in listOf(Color.BLACK, Color.WHITE)) {
                    assertTrue(ThemeColors.contrast(ink, ColorUtils.compositeColors(stop, underlay)) >= 4.5)
                }
            }
        }
    }

    @Test
    fun selectableTranscriptFollowsSameAccentAsCanvasAndKeepsInputEnabled() {
        val terminal = ModernTerminalView(context)
        terminal.setTerminalInputEnabled(true)
        val transcript = terminal.getChildAt(0) as TextView
        fun bind(accent: Int): Int {
            store.setCustomAccent(accent)
            val theme = store.resolve()
            val chrome = TerminalChrome.resolve(context, theme, store)
            terminal.applyTheme(theme, 14, 0f, 0f, chrome)
            assertEquals(chrome.selectionColor, transcript.highlightColor)
            assertTrue(terminal.onCheckIsTextEditor())
            return transcript.highlightColor
        }
        assertNotEquals(bind(Color.RED), bind(Color.BLUE))
    }

    private fun firstButton(view: View): Button? {
        if (view is Button) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) {
            firstButton(view.getChildAt(i))?.let { return it }
        }
        return null
    }
}
