package io.github.nyzeep.orchestella

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.PixelCopy
import android.view.ViewGroup
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Synthetic test surface only. An explicitly supplied local folder can retain pixel pairs. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
class TerminalWorkspaceRailVisualTest {
    @Test fun sameWidthAndThemeKeepOneFullHeightTouchRowInCompactMode() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        for (theme in listOf(ThemeCatalog.mascotLight,ThemeCatalog.mascotDark)) {
            ThemeStore(app).apply { setThemeId(theme.id); setMode(if(theme.isDark) ThemeStore.Mode.DARK else ThemeStore.Mode.LIGHT) }
            val heights = mutableListOf<Int>()
            for (modern in listOf(false,true)) {
                Robolectric.buildActivity(Activity::class.java).create().start().use { c ->
                    val host = c.get()
                    val bar = MobileAuxiliaryKeyBar(ContextThemeWrapper(host,R.style.Theme_Orchestella))
                    bar.setWorkspaceRailEnabled(modern)
                    host.setContentView(bar,ViewGroup.LayoutParams(-1,-2))
                    c.visible()
                    heights += bar.height
                    assertEquals(360,bar.width)
                    if (modern) assertEquals(48,bar.height)
                    val root = System.getenv("ORCHESTELLA_W05_RAIL_PIXEL_DIR") ?: return@use
                    val loc = IntArray(2).also(bar::getLocationInWindow)
                    val rect = Rect(loc[0],loc[1],loc[0]+bar.width,loc[1]+bar.height)
                    val bitmap = Bitmap.createBitmap(bar.width,bar.height,Bitmap.Config.ARGB_8888)
                    var result = -1
                    PixelCopy.request(host.window,rect,bitmap,{ result=it }, Handler(Looper.getMainLooper()))
                    shadowOf(Looper.getMainLooper()).idle()
                    assertEquals(PixelCopy.SUCCESS,result)
                    val style = if (modern) "compact" else "classic"
                    File(root,"rail-"+theme.id+"-"+style+".png").outputStream().use {
                        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))
                    }
                }
            }
            assertTrue("legacy fallback should still expose two rows",heights.first() >= 2*heights.last())
        }
    }
}
