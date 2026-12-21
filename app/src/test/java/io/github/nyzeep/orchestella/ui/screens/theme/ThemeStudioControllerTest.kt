package io.github.nyzeep.orchestella.ui.screens.theme

import io.github.nyzeep.orchestella.flutterbridge.CustomThemeSlotData
import io.github.nyzeep.orchestella.flutterbridge.GlassModeValue
import io.github.nyzeep.orchestella.flutterbridge.ThemeModeValue
import io.github.nyzeep.orchestella.ui.screens.WorkspaceTestPort
import io.github.nyzeep.orchestella.ui.theme.OeTextScaleMode
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Test persisted appearance via the same host API used by Flutter. */
class ThemeStudioControllerTest {
    private val port = WorkspaceTestPort()
    private val controller = port.controller()

    @Test fun everyPresetRoundTripsAcrossBothSystemModes() {
        assertEquals(42, ThemeCatalog.all.size)
        for (preset in ThemeCatalog.all) {
            port.dark = preset.isDark
            val theme = controller.setThemeId(preset.id).theme
            assertEquals(preset.id, theme.themeId)
            assertEquals(preset.id, ThemeStore(port.preferences).themeId())
            assertEquals(ThemeModeValue.SYSTEM, theme.mode)
            assertEquals(preset.ansi.map { it.toLong() and 0xffffffffL }, theme.ansiColors)
            port.dark = !port.dark
            val resolved = port.controller().getWorkspaceSnapshot().theme
            assertEquals(ThemeCatalog.resolveForMode(preset.id, port.dark).id, resolved.themeId)
        }
    }

    @Test fun pairedPresetsKeepExplicitModeAndDarkOnlyBlackPreference() {
        controller.setThemeId(ThemeCatalog.github.id)
        controller.setPureBlack(true)
        controller.setSurfaceOpacityPercent(65)
        port.theme.setBackgroundUri("content://test/wallpaper/99")
        val light = controller.setThemeMode(ThemeModeValue.LIGHT).theme
        assertEquals(ThemeCatalog.githubLight.id, light.themeId)
        assertFalse(light.pureBlack)
        assertTrue(port.theme.uiPureBlack())
        val dark = controller.setThemeMode(ThemeModeValue.DARK).theme
        assertEquals(ThemeCatalog.github.id, dark.themeId)
        assertTrue(dark.pureBlack)
        assertEquals(65L, dark.surfaceOpacityPercent)
        assertEquals("content://test/wallpaper/99", dark.backgroundUri)
        assertNull(controller.clearBackgroundWallpaper().theme.backgroundUri)
    }

    @Test fun legacyMascotResolvesWithoutPinningBrightness() {
        port.preferences.edit().putString(ThemeStore.KEY_THEME_ID, "mascot-lavender")
            .putString(ThemeStore.KEY_THEME_MODE, ThemeStore.Mode.FIXED.value).apply()
        val theme = controller.getWorkspaceSnapshot().theme
        assertEquals(ThemeCatalog.mascotLight.id, theme.themeId)
        assertEquals(ThemeModeValue.SYSTEM, theme.mode)
        assertEquals(ThemeModeValue.SYSTEM, controller.setThemeId(ThemeCatalog.mascotLight.id).theme.mode)
    }

    @Test fun persistedAppearanceReachesFreshWorkspaceAndTerminal() {
        assertEquals(-1L, controller.getWorkspaceSnapshot().theme.cornerRadiusDp)
        for (corner in ThemeStudioSpec.cornerOptions) {
            assertEquals(corner.toLong(), controller.setCornerRadiusDp(corner.toLong()).theme.cornerRadiusDp)
        }
        port.theme.setTextScale(OeTextScaleMode.Custom, 130)
        port.theme.setTerminalFontSizeSp(22)
        port.theme.setTerminalLetterSpacingEm(.2f)
        port.theme.setTerminalLineSpacingPx(8f)
        port.theme.setUiNavStyle("fixed")
        controller.setGlassMode(GlassModeValue.ALWAYS)
        controller.setFontChoice("mono")
        controller.setCursorBlink(false)
        controller.setTerminalScrimAlpha(128)
        controller.setCustomAccent(0xFF123456)
        val theme = port.controller().getWorkspaceSnapshot().theme
        assertEquals("custom", theme.textScaleMode)
        assertEquals(130L, theme.textScalePercent)
        assertEquals(22L, theme.terminalFontSizeSp)
        assertEquals(.2, requireNotNull(theme.terminalLetterSpacingEm), .0001)
        assertEquals(8.0, requireNotNull(theme.terminalLineSpacingPx), .0001)
        assertEquals("fixed", theme.navStyle)
        assertEquals(GlassModeValue.ALWAYS, theme.glassMode)
        assertEquals("mono", theme.fontChoice)
        assertFalse(theme.cursorBlink)
        assertFalse(port.settings.isTerminalCursorBlinkEnabled)
        assertEquals(128L, theme.terminalScrimAlpha)
        assertEquals(0xFF123456, theme.customAccentArgb)
        port.theme.setTextScaleMode(OeTextScaleMode.FollowSystem)
        assertEquals("follow_system", controller.refreshWorkspace().theme.textScaleMode)
        assertEquals(1f, port.theme.textScaleFactor(), .0001f)
    }

    @Test fun unsupportedFontCannotPersistAFileName() {
        controller.setFontChoice("inter.ttf")
        assertEquals("system", port.controller().getWorkspaceSnapshot().theme.fontChoice)
        assertFalse(port.preferences.all.containsValue("inter.ttf"))
    }

    @Test fun savingAndClearingAnActiveCustomSlotRestoresTheDefault() {
        val slot = CustomThemeSlotData(
            1, "Ocean", true, 0xFF001018, 0xFF002030, 0xFF55CCFF, 0xFF88DDFF,
            0xFFEAF8FF, 0xFF9AB8C8, 0xFF00080C, 0xFFEAF8FF,
        )
        val saved = controller.saveCustomSlot(slot, true).theme
        assertEquals(slot, saved.customSlots[1])
        assertEquals("custom:2", saved.themeId)
        assertEquals("Ocean", ThemeStore(port.preferences).customSlot(1)?.name)
        assertEquals(ThemeModeValue.DARK, saved.mode)
        val reset = controller.clearCustomSlot(1).theme
        assertNull(reset.customSlots[1])
        assertEquals(ThemeCatalog.default.id, port.theme.themeId())
    }
}
