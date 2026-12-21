package io.github.nyzeep.orchestella.ui.acceptance

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ui.oe3.glass.GlassDeviceCap
import io.github.nyzeep.orchestella.ui.oe3.glass.GlassMode
import io.github.nyzeep.orchestella.ui.oe3.glass.GlassTier
import io.github.nyzeep.orchestella.ui.oe3.glass.Oe3GlassFrameGate
import io.github.nyzeep.orchestella.ui.oe3.glass.Oe3GlassStrategy
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3ThemeValues
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3GlassLevel
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Runtime glass and motion changes. User-facing navigation runs in Flutter. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "zh-rCN-w412dp-h915dp-mdpi")
class Tier4UserJourneysTest {

    @get:Rule
    val compose = createAndroidComposeRule(ComponentActivity::class.java)

    @Test
    fun t4_05_runtimeDegradationCascadeL2ToFrameGateToPowerSaveToReduceMotion_m3() {
        val store = ThemeStore(AcceptanceTestSupport.InMemorySharedPreferences())
        store.setUiGlassMode("auto")

        // Step 1: Start at API 35 with Auto -> M3 expects L2
        val level = Oe3GlassStrategy.resolveLevel(
            GlassMode.fromKey(store.uiGlassMode()),
            store.uiGlassLevelKeyOrNull(),
        )
        assertEquals(Oe3GlassLevel.Standard, level)
        assertEquals(
            "M3 must start capable API 35 device at GlassTier.L2",
            GlassTier.L2,
            Oe3GlassStrategy.resolveTier(
                level = level,
                enabled = true,
                apiLevel = 35,
                isLowRamDevice = false,
                deviceCap = GlassDeviceCap.fromKey(store.uiGlassDeviceCap()),
            ),
        )

        // Step 2: FrameMetrics gate receives 60 slow frames -> persists L0 cap
        val gate = Oe3GlassFrameGate(budgetMs = 16.67) { verdict ->
            if (verdict.downgrade) store.setUiGlassDeviceCap(GlassDeviceCap.L0.key)
        }
        repeat(60) { gate.onFrame(22.0) }
        assertEquals("l0", store.uiGlassDeviceCap())
        assertEquals(
            GlassTier.L0,
            Oe3GlassStrategy.resolveTier(
                level = level,
                enabled = true,
                apiLevel = 35,
                isLowRamDevice = false,
                deviceCap = GlassDeviceCap.fromKey(store.uiGlassDeviceCap()),
            ),
        )

        // Isolate live power and motion changes from the persisted device cap.
        var reduceMotion by mutableStateOf(false)
        var glassEnabled by mutableStateOf(true)
        var observedDuration = -1
        var observedTier: GlassTier? = null
        compose.setContent {
            Oe3Theme(
                theme = ThemeCatalog.constructivistWorkstation,
                glassLevel = level,
                reduceMotion = reduceMotion,
            ) {
                observedDuration = Oe3ThemeValues.motion.pagePush.durationMillis
                observedTier = Oe3GlassStrategy.resolveTier(
                    level = Oe3ThemeValues.info.glassLevel,
                    enabled = glassEnabled,
                    apiLevel = 35,
                    isLowRamDevice = false,
                    deviceCap = GlassDeviceCap.Unlimited,
                    reducedMotion = Oe3ThemeValues.info.reducedMotion,
                )
            }
        }
        compose.waitForIdle()
        assertTrue(observedDuration > 0)
        assertEquals(GlassTier.L2, observedTier)

        compose.runOnUiThread { glassEnabled = false }
        compose.waitForIdle()
        assertTrue(observedDuration > 0)
        assertEquals(GlassTier.L0, observedTier)

        compose.runOnUiThread {
            glassEnabled = true
            reduceMotion = true
        }
        compose.waitForIdle()
        assertEquals(0, observedDuration)
        assertEquals(GlassTier.L0, observedTier)
    }
}
