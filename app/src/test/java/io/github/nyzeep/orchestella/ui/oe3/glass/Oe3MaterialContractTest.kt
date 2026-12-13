package io.github.nyzeep.orchestella.ui.oe3.glass

import io.github.nyzeep.orchestella.FakeSharedPreferences
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3GlassLevel
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3MaterialRole
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import io.github.nyzeep.orchestella.ui.screens.theme.ThemeStudioSpec
import org.junit.Assert.assertEquals
import org.junit.Test

class Oe3MaterialContractTest {
    @Test fun materialRolesNeverOverrideUserOrEnvironment() {
        val flags = listOf(false, true)
        for (mode in GlassMode.entries) for (key in listOf(null, "none", "standard", "ultra")) {
            val level = Oe3GlassStrategy.resolveLevel(mode, key)
            for (api in listOf(28, 31, 32, 33)) for (cap in GlassDeviceCap.entries)
                for (enabled in flags) for (lowRam in flags) for (motion in flags)
                    for (transparent in flags) for (contrast in flags) for (dynamic in flags)
                        for (role in Oe3MaterialRole.entries) {
                            val expected = when {
                                role == Oe3MaterialRole.ContentPlane || level == Oe3GlassLevel.None ||
                                    contrast || transparent || dynamic -> GlassTier.Solid
                                !enabled || lowRam || motion || api < 31 || cap == GlassDeviceCap.L0 -> GlassTier.L0
                                api >= 33 -> GlassTier.L2
                                else -> GlassTier.L1
                            }
                            assertEquals(expected, Oe3GlassStrategy.resolveTier(
                                level, enabled, api, lowRam, cap, motion, role,
                                reduceTransparency = transparent, highContrast = contrast, overDynamicCanvas = dynamic,
                            ))
                        }
        }
    }

    @Test fun allPresetAndAccentChoicesSurviveStoreRecreationWithoutMigration() {
        for (theme in ThemeCatalog.all) for (accent in ThemeStudioSpec.accentSwatches) {
            val prefs = FakeSharedPreferences()
            val corner = ThemeStudioSpec.cornerOptions[(theme.id.length + accent.countOneBits()) % 5]
            ThemeStore(prefs).apply {
                setThemeId(theme.id); setCustomAccent(accent); setUiPureBlack(true); setCornerRadiusDp(corner)
            }
            val reopened = ThemeStore(prefs)
            assertEquals(theme.id, reopened.themeId())
            assertEquals(accent, reopened.customAccent())
            assertEquals(corner, reopened.cornerRadiusDp())
            assertEquals(true, reopened.uiPureBlack())
        }
    }

    @Test fun recreatedStoreResolvesTheSameMaterial() {
        for (mode in GlassMode.entries) for (key in listOf(null, "none", "standard", "ultra")) {
            val prefs = FakeSharedPreferences()
            ThemeStore(prefs).apply { setUiGlassMode(mode.key); key?.let(::setUiGlassLevel) }
            val reopened = ThemeStore(prefs)
            assertEquals(mode.key, reopened.uiGlassMode())
            assertEquals(key, reopened.uiGlassLevelKeyOrNull())
            assertEquals(Oe3GlassStrategy.resolveLevel(mode, key), Oe3GlassStrategy.resolveLevel(
                GlassMode.fromKey(reopened.uiGlassMode()), reopened.uiGlassLevelKeyOrNull(),
            ))
        }
    }
}
