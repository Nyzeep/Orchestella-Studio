package io.github.nyzeep.orchestella.flutterbridge

import io.github.nyzeep.orchestella.FakeSharedPreferences
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeJsonGlassImportTest {
    @Test
    fun defaultExportKeepsExplicitOptOutAndReportsTheMerge() {
        val json = ThemeJsonCodec.exportJson(ThemeStore(FakeSharedPreferences()))
        val unset = "\"ui_glass_level\":null"
        assertTrue(json.contains(unset))

        val empty = ThemeStore(FakeSharedPreferences())
        val fresh = ThemeJsonCodec.importJson(empty, json)
        assertTrue(fresh.applied)
        assertNull(empty.uiGlassLevelKeyOrNull())
        assertEquals(json, ThemeJsonCodec.exportJson(empty))

        val prefs = FakeSharedPreferences()
        val target = ThemeStore(prefs)
        target.setUiGlassLevel("none")
        target.setCornerRadiusDp(7)
        val merged = ThemeJsonCodec.importJson(target, json)

        assertTrue(merged.applied)
        assertEquals(fresh.restoredKeyCount, merged.restoredKeyCount)
        assertTrue(merged.message.orEmpty().contains("保留本机玻璃档位"))
        val reopened = ThemeStore(prefs)
        assertEquals("none", reopened.uiGlassLevelKeyOrNull())
        assertEquals("auto", reopened.uiGlassMode())
        assertNull(reopened.explicitCornerRadiusDp())
        assertEquals(
            json.replace(unset, "\"ui_glass_level\":\"none\""),
            ThemeJsonCodec.exportJson(reopened),
        )
    }

    @Test
    fun omittedOrUnrecognizedLevelDoesNotWriteOrCountAChoice() {
        for (stored in listOf(null, "none", "standard", "ultra")) {
            for (entry in listOf(null, "\"null\"", "null", "\"\"", "\"unknown\"", "\"NONE\"", "false", "3", "{}", "[]")) {
                val prefs = FakeSharedPreferences()
                val store = ThemeStore(prefs)
                if (stored != null) store.setUiGlassLevel(stored)
                val field = entry?.let { ""","ui_glass_level":$it""" }.orEmpty()
                val result = ThemeJsonCodec.importJson(store, """{"schemaVersion":1,"ui_pure_black":true$field}""")

                assertTrue(result.applied)
                assertTrue(store.uiPureBlack())
                assertEquals(1L, result.restoredKeyCount)
                assertEquals(stored != null, prefs.contains(ThemeStore.KEY_UI_GLASS_LEVEL))
                assertEquals(stored, ThemeStore(prefs).uiGlassLevelKeyOrNull())
                val message = result.message.orEmpty()
                when (entry) {
                    null -> assertFalse(message.contains("玻璃档位"))
                    "null" -> assertTrue(message.contains("保留本机玻璃档位"))
                    else -> assertTrue(message.contains("无效的玻璃档位"))
                }
                assertFalse(message.contains("unknown"))
            }
        }
    }

    @Test
    fun explicitSupportedLevelsOverrideExistingChoicesWithoutChangingGlassMode() {
        for (level in listOf("none", "standard", "ultra")) {
            val prefs = FakeSharedPreferences()
            val store = ThemeStore(prefs)
            store.setUiGlassLevel(if (level == "none") "standard" else "none")
            store.setUiGlassMode("off")
            val result = ThemeJsonCodec.importJson(store, """{"schemaVersion":1,"ui_glass_level":"$level"}""")

            assertTrue(result.applied)
            assertEquals(1L, result.restoredKeyCount)
            assertEquals(level, ThemeStore(prefs).uiGlassLevelKeyOrNull())
            assertEquals("off", store.uiGlassMode())
        }
    }

    @Test
    fun rejectedThemeCannotApplyAnOtherwiseValidLevel() {
        val prefs = FakeSharedPreferences()
        val store = ThemeStore(prefs)
        store.setUiGlassLevel("none")
        val before = prefs.all
        val result = ThemeJsonCodec.importJson(
            store,
            """{"schemaVersion":1,"ui_glass_level":"ultra","custom_slots":[{"slotIndex":-1}]}""",
        )

        assertFalse(result.applied)
        assertEquals(0L, result.restoredKeyCount)
        assertEquals("INVALID_SLOT_INDEX", result.errorCode)
        assertEquals(before, prefs.all)
    }
}
