package io.github.nyzeep.orchestella.ui.acceptance

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ui.design.tokens.OeFonts
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3Card
import io.github.nyzeep.orchestella.ui.oe3.glass.GlassDeviceCap
import io.github.nyzeep.orchestella.ui.oe3.glass.GlassTier
import io.github.nyzeep.orchestella.ui.oe3.glass.LocalOe3GlassLowRam
import io.github.nyzeep.orchestella.ui.oe3.glass.Oe3GlassStrategy
import io.github.nyzeep.orchestella.ui.oe3.theme.LocalOe3CornerRadius
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3ThemeValues
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Colors
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3GlassLevel
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Motion
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3TextRole
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Typography
import io.github.nyzeep.orchestella.ui.shell.LocalOeSurfaceAlpha
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Native combinations of persisted theme options and device capabilities. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "zh-rCN-w412dp-h915dp-mdpi")
class Tier3CrossFeatureCombinationsTest {

    @get:Rule
    val compose = createAndroidComposeRule(ComponentActivity::class.java)

    @Test
    fun t3_01_pureBlackPlusLightPresetPlusWallpaper_m2() {
        val store = ThemeStore(AcceptanceTestSupport.InMemorySharedPreferences())
        store.setMode(ThemeStore.Mode.LIGHT)
        store.setThemeId(ThemeCatalog.mascotLight.id)
        store.setUiPureBlack(true)
        store.setBackgroundUri("content://test/bg.png")

        val light = store.resolve()
        assertFalse(light.isDark)
        assertEquals(ThemeCatalog.mascotLight.surface, Oe3Colors.resolve(light, store.uiPureBlack()).surface)

        store.setThemeId(ThemeCatalog.mascotDark.id)
        val dark = store.resolve()
        assertTrue(dark.isDark)
        assertEquals("content://test/bg.png", store.backgroundUri())
        assertEquals(0xFF0B0B0C.toInt(), Oe3Colors.resolve(dark, store.uiPureBlack()).surface)
    }

    @Test
    fun t3_05_reduceMotionPlusLowRamPlusPowerSave_baseline() {
        var observedReduced = false
        var observedTier: GlassTier? = null

        compose.setContent {
            CompositionLocalProvider(LocalOe3GlassLowRam provides true) {
                Oe3Theme(
                    theme = ThemeCatalog.constructivistWorkstation,
                    reduceMotion = true,
                    glassLevel = Oe3GlassLevel.Ultra,
                ) {
                    observedReduced = Oe3ThemeValues.info.reducedMotion
                    observedTier = Oe3GlassStrategy.resolveTier(
                        level = Oe3ThemeValues.info.glassLevel,
                        enabled = false,
                        apiLevel = 35,
                        isLowRamDevice = LocalOe3GlassLowRam.current,
                        deviceCap = GlassDeviceCap.Unlimited,
                    )
                }
            }
        }
        compose.waitForIdle()
        assertTrue(observedReduced)
        assertEquals(GlassTier.L0, observedTier)
    }

    @Test
    fun t3_06_systemModeFollowsDarkLightFlipWithoutLosingCustomBackgroundAndOpacity_baseline() {
        val store = ThemeStore(AcceptanceTestSupport.InMemorySharedPreferences())
        store.setMode(ThemeStore.Mode.SYSTEM)
        store.setThemeId(ThemeCatalog.catppuccin.id)
        store.setBackgroundUri("content://test/user_wall.png")
        store.setUiSurfaceOpacityPercent(75)
        store.setCornerRadiusDp(20)

        assertEquals(ThemeStore.Mode.SYSTEM, store.mode())
        val light = store.resolveForMode(systemDark = false)
        assertEquals(ThemeCatalog.catppuccinLatte.id, light.id)
        assertFalse(light.isDark)

        val dark = store.resolveForMode(systemDark = true)
        assertEquals(ThemeCatalog.catppuccin.id, dark.id)
        assertTrue(dark.isDark)

        val lightAgain = store.resolveForMode(systemDark = false)
        assertEquals(ThemeCatalog.catppuccinLatte.id, lightAgain.id)

        assertEquals("content://test/user_wall.png", store.backgroundUri())
        assertEquals(75, store.uiSurfaceOpacityPercent())
        assertEquals(20, store.cornerRadiusDp())
        assertEquals(ThemeStore.Mode.SYSTEM, store.mode())
    }

    @Test
    fun t3_08_customCornerRadius20PlusMonoFontPlusMaxTextScale_baseline() {
        var observedCorner: Dp? = null
        var observedFontScale = 0f
        var bodyFontFamily: FontFamily? = null

        compose.setContent {
            Oe3Theme(
                theme = ThemeCatalog.constructivistWorkstation,
                cornerRadiusDp = 20,
                monoBody = true,
                textScale = 1.30f,
                reduceMotion = true,
            ) {
                observedCorner = LocalOe3CornerRadius.current
                observedFontScale = androidx.compose.ui.platform.LocalDensity.current.fontScale
                bodyFontFamily = Oe3Typography.style(Oe3TextRole.Body).fontFamily
            }
        }
        compose.waitForIdle()
        assertEquals(20.dp, observedCorner)
        assertEquals(1.30f, observedFontScale, 0.01f)
        assertEquals(OeFonts.JetBrainsMono, bodyFontFamily)
    }

    @Test
    fun t3_10_tokenGateComplianceWithL2GlassAndExpandedMotionTokens_m3() {
        // W1-02：规格仓检出前置（解析链与口径见 AcceptanceTestSupport.specsToolRoot）。
        AcceptanceTestSupport.assumeSpecsToolAvailable()
        val result = AcceptanceTestSupport.runCheckTokens()
        assertEquals(0, result.exitCode)
        assertTrue(result.stdout.contains("0 FAIL"))
        assertTrue(result.stdout.contains("0 occurrence(s)"))

        val reduced = Oe3Motion.reduced()
        assertEquals(0, reduced.navSelection.durationMillis)
        assertEquals(0, reduced.pagePush.durationMillis)
        assertEquals(null, reduced.navSelectionSpring)
        assertEquals(null, reduced.pagePushSpring)

        assertEquals(
            GlassTier.L2,
            Oe3GlassStrategy.resolveTier(Oe3GlassLevel.Standard, true, 35, false, GlassDeviceCap.Unlimited),
        )
    }

    @Test
    fun t3_11_surfaceAlpha55PercentWithGlassStandardAndCardLuminance_m2() {
        var capturedAlpha = 0f
        compose.setContent {
            Oe3Theme(
                theme = ThemeCatalog.constructivistWorkstation,
                glassLevel = Oe3GlassLevel.Standard,
                reduceMotion = true,
            ) {
                CompositionLocalProvider(LocalOeSurfaceAlpha provides 0.55f) {
                    capturedAlpha = LocalOeSurfaceAlpha.current
                    Box(Modifier.fillMaxSize().background(Color(0xFF00C896))) {
                        Column(Modifier.fillMaxSize()) {
                            Spacer(Modifier.weight(1f))
                            Oe3Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(220.dp)
                                    .testTag("t311:card"),
                            ) { Box(Modifier.fillMaxSize()) }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        assertEquals(0.55f, capturedAlpha, 0.001f)

        val cardBounds = compose.onNodeWithTag("t311:card").fetchSemanticsNode().boundsInRoot
        val img = AcceptanceTestSupport.captureRootBitmap(compose)

        val cardSample = AcceptanceTestSupport.sampleAverageColor(
            img,
            (cardBounds.left.roundToInt() + 30)..(cardBounds.right.roundToInt() - 30),
            (cardBounds.top.roundToInt() + 20)..(cardBounds.bottom.roundToInt() - 20),
        )
        // Card must show green tint from alpha = 0.55f over #00C896 backdrop
        assertTrue("Oe3Card must apply surfaceAlpha=0.55f (green=${cardSample.green})", cardSample.green >= 0.30f)
    }
}
