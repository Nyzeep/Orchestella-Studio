package io.github.nyzeep.orchestella.ui.oe3.glass

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3GlassLevel
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class Oe3GlassPreferenceDiskTest {
    @Test fun freshPreferenceNamespaceRestoresThePersistedXmlNotTheProcessCache() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val live = context.getSharedPreferences("material-live", Context.MODE_PRIVATE)
        ThemeStore(live).apply {
            setThemeId(ThemeCatalog.mascotDark.id)
            setCustomAccent(0xff61afeF.toInt())
            setUiPureBlack(true)
            setCornerRadiusDp(24)
            setUiNavStyle("fixed")
            setUiGlassMode("always")
            setUiGlassLevel("standard")
        }
        // Flush pending apply() writes. Never reopen the live name: Context would return the cache.
        assertTrue(live.edit().putBoolean("fixture_flush", true).commit())
        val dir = File(context.dataDir, "shared_prefs")
        File(dir, "material-live.xml").copyTo(File(dir, "material-cold.xml"), overwrite = true)
        val cold = ThemeStore(context.getSharedPreferences("material-cold", Context.MODE_PRIVATE))
        assertEquals(ThemeCatalog.mascotDark.id, cold.themeId())
        assertEquals(0xff61afeF.toInt(), cold.customAccent())
        assertTrue(cold.uiPureBlack())
        assertEquals(24, cold.cornerRadiusDp())
        assertEquals("fixed", cold.uiNavStyle())
        assertEquals(Oe3GlassLevel.Standard, Oe3GlassStrategy.resolveLevel(
            GlassMode.fromKey(cold.uiGlassMode()), cold.uiGlassLevelKeyOrNull()))
    }
}
