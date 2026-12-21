package io.github.nyzeep.orchestella.ui.screens.theme

import io.github.nyzeep.orchestella.flutterbridge.GlassModeValue
import io.github.nyzeep.orchestella.flutterbridge.ThemeModeValue
import io.github.nyzeep.orchestella.ui.screens.WorkspaceTestPort
import io.github.nyzeep.orchestella.ui.theme.OeTextScaleMode
import io.github.nyzeep.orchestella.ui.theme.CustomThemeSlot
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import org.junit.Assert.assertTrue
import org.junit.Test

/** Prism writes both the glass policy and the resolved level to the native theme store. */
class ThemeStudioPreferenceKeysTest {

    @Test
    fun everyPersistingEventWritesOnlyWhitelistedThemeStoreKeys() {
        val port = WorkspaceTestPort()
        val controller = port.controller()
        val prefs = port.preferences
        val slot = CustomThemeSlot(
            name = "测试",
            isDark = true,
            background = 0xFF0D0E11.toInt(),
            surface = 0xFF16171D.toInt(),
            primary = 0xFFD62828.toInt(),
            accent = 0xFFFDBB24.toInt(),
            text = 0xFFF5F4F0.toInt(),
            textDim = 0xFF8E929B.toInt(),
            terminalBackground = 0xFF07080A.toInt(),
            terminalForeground = 0xFFF1F2F5.toInt(),
        )
        controller.setThemeId(ThemeCatalog.github.id)
        controller.setThemeMode(ThemeModeValue.DARK)
        controller.setPureBlack(true)
        controller.setGlassMode(GlassModeValue.ALWAYS)
        controller.setFontChoice("mono")
        controller.setCornerRadiusDp(20)
        controller.setSurfaceOpacityPercent(55)
        controller.setCustomAccent(0xFF123456)
        controller.setTerminalScrimAlpha(128)
        controller.clearBackgroundWallpaper()
        with(port.theme) {
            setUiNavStyle("fixed")
            setTextScale(OeTextScaleMode.Custom, 120)
            setTerminalFontSizeSp(18)
            setTerminalLetterSpacingEm(0.1f)
            setTerminalLineSpacingPx(4f)
            setTerminalBackgroundUri(null)
            setCustomSlot(0, slot)
        }
        controller.setThemeId("custom:1")

        val slotKeys = (1..CustomThemeSlot.SLOT_COUNT).flatMap { slotNumber ->
            listOf(
                "name", "dark", "bg", "surface", "primary",
                "accent", "text", "text_dim", "term_bg", "term_fg",
            ).map { "${ThemeStore.KEY_CUSTOM_SLOT_PREFIX}${slotNumber}_$it" }
        }
        val whitelistedKeys = setOf(
            ThemeStore.KEY_THEME_ID,
            ThemeStore.KEY_THEME_MODE,
            ThemeStore.KEY_CUSTOM_ACCENT,
            ThemeStore.KEY_CUSTOM_TEXT,
            ThemeStore.KEY_BACKGROUND_URI,
            ThemeStore.KEY_TERMINAL_BACKGROUND_URI,
            ThemeStore.KEY_TERMINAL_SCRIM_ALPHA,
            ThemeStore.KEY_UI_SURFACE_OPACITY,
            ThemeStore.KEY_CORNER_RADIUS_DP,
            ThemeStore.KEY_TEXT_SCALE_MODE,
            ThemeStore.KEY_TEXT_SCALE_PERCENT,
            ThemeStore.KEY_TERMINAL_FONT_SP,
            ThemeStore.KEY_TERMINAL_LETTER_SPACING,
            ThemeStore.KEY_TERMINAL_LINE_SPACING,
            ThemeStore.KEY_UI_PURE_BLACK,
            ThemeStore.KEY_UI_GLASS_LEVEL,
            ThemeStore.KEY_UI_GLASS_MODE,
            ThemeStore.KEY_UI_NAV_STYLE,
            ThemeStore.KEY_UI_FONT_CHOICE,
        ) + slotKeys

        assertTrue(
            "Theme Studio invented preference keys: ${prefs.all.keys - whitelistedKeys}",
            whitelistedKeys.containsAll(prefs.all.keys),
        )
        assertTrue(prefs.all[ThemeStore.KEY_UI_GLASS_MODE] == "always")
        listOf(
            ThemeStore.KEY_UI_PURE_BLACK,
            ThemeStore.KEY_UI_GLASS_LEVEL,
            ThemeStore.KEY_UI_GLASS_MODE,
            ThemeStore.KEY_UI_NAV_STYLE,
            ThemeStore.KEY_UI_FONT_CHOICE,
        ).forEach { key ->
            assertTrue("expected the sweep to persist $key", prefs.all.containsKey(key))
        }
        assertTrue(prefs.all.isNotEmpty())
    }
}
