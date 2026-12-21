package io.github.nyzeep.orchestella.ui.acceptance

import android.content.ContentProvider
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.ui.oe3.components.Oe3ListRow
import io.github.nyzeep.orchestella.ui.oe3.components.OeListGroup
import io.github.nyzeep.orchestella.ui.oe3.glass.GlassDeviceCap
import io.github.nyzeep.orchestella.ui.oe3.glass.GlassMode
import io.github.nyzeep.orchestella.ui.oe3.glass.GlassTier
import io.github.nyzeep.orchestella.ui.oe3.glass.Oe3GlassBlurSafety
import io.github.nyzeep.orchestella.ui.oe3.glass.Oe3GlassFrameGate
import io.github.nyzeep.orchestella.ui.oe3.glass.Oe3GlassStrategy
import io.github.nyzeep.orchestella.ui.oe3.glass.Oe3GlassSurface
import io.github.nyzeep.orchestella.ui.oe3.motion.Oe3MotionSystem
import io.github.nyzeep.orchestella.ui.oe3.theme.LocalOe3CornerRadius
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3ThemeValues
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Colors
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3GlassLevel
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Shapes
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3TypeScale
import io.github.nyzeep.orchestella.ui.screens.dashboard.DashboardCardId
import io.github.nyzeep.orchestella.ui.screens.dashboard.DashboardEditSpec
import io.github.nyzeep.orchestella.ui.screens.dashboard.DashboardEditState
import io.github.nyzeep.orchestella.ui.shell.OeAppBackground
import io.github.nyzeep.orchestella.ui.shell.OeAppBackgroundMode
import io.github.nyzeep.orchestella.ui.shell.OeAppBackgroundSpec
import io.github.nyzeep.orchestella.ui.theme.CustomThemeSlot
import io.github.nyzeep.orchestella.ui.theme.OeTextScale
import io.github.nyzeep.orchestella.ui.theme.SurfaceOpacity
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Native boundary and error paths, including wallpaper permission changes. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "zh-rCN-w412dp-h915dp-mdpi")
class Tier2BoundaryCasesTest {

    @get:Rule
    val compose = createAndroidComposeRule(ComponentActivity::class.java)

    // =========================================================================
    // R1 Boundary Cases
    // =========================================================================

    @Test
    fun t2_r1_01_checkTokensDetectsShadowViolationAndMissingPath_baseline() {
        // W1-02：规格仓检出前置（解析链与口径见 AcceptanceTestSupport.specsToolRoot）。
        AcceptanceTestSupport.assumeSpecsToolAvailable()
        val missingTokens = File(AcceptanceTestSupport.projectRoot(), "docs/design-system/tokens/nonexistent_oe3.json")
        val missingResult = AcceptanceTestSupport.runCheckTokens(tokensFile = missingTokens)
        assertEquals(1, missingResult.exitCode)
        assertTrue(
            "Expected FATAL in output:\n${missingResult.stdout}\n${missingResult.stderr}",
            missingResult.stdout.contains("FATAL") || missingResult.stderr.contains("FATAL"),
        )

        // Copy ui source to temp dir and inject a synthetic .shadow( violation
        val tempDir = Files.createTempDirectory("oe3_shadow_gate_").toFile()
        try {
            AcceptanceTestSupport.uiSourceRoot().copyRecursively(tempDir, overwrite = true)
            val probeFile = File(tempDir, "oe3/components/ShadowProbe.kt")
            probeFile.writeText("package test\nval x = Modifier.shadow(4.dp)\n")
            val shadowResult = AcceptanceTestSupport.runCheckTokens(kotlinRoot = tempDir)
            assertEquals("check_tokens.py must exit 1 on .shadow( violation", 1, shadowResult.exitCode)
            assertTrue(
                "Expected RESULT: FAIL on .shadow(:\n${shadowResult.stdout}",
                shadowResult.stdout.contains("RESULT: FAIL"),
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun t2_r1_02_themeStoreRejectsRemoteAndFileUrisAndClampsCorruptNums_baseline() {
        val prefs = AcceptanceTestSupport.InMemorySharedPreferences()
        val store = ThemeStore(prefs)
        store.setBackgroundUri("content://valid/wallpaper.png")

        listOf("https://evil.test/bg.png", "file:///sdcard/bg.jpg", "http://127.0.0.1/x.png").forEach { bad ->
            try {
                store.setBackgroundUri(bad)
                fail("Expected IllegalArgumentException for $bad")
            } catch (_: IllegalArgumentException) {
                // expected
            }
            assertEquals("content://valid/wallpaper.png", store.backgroundUri())
        }

        prefs.edit()
            .putInt(ThemeStore.KEY_CORNER_RADIUS_DP, -5)
            .putInt(ThemeStore.KEY_UI_SURFACE_OPACITY, 10)
            .putInt(ThemeStore.KEY_TEXT_SCALE_PERCENT, 50)
            .putString(ThemeStore.KEY_UI_GLASS_MODE, "invalid-mode")
            .putString(ThemeStore.KEY_UI_GLASS_LEVEL, "corrupt-level")
            .putString(ThemeStore.KEY_UI_NAV_STYLE, "corrupt-nav")
            .putString(ThemeStore.KEY_UI_FONT_CHOICE, "imported")
            .apply()

        assertEquals(0, store.cornerRadiusDp())
        assertEquals(55, store.uiSurfaceOpacityPercent())
        assertEquals(85, store.textScalePercent())
        assertEquals("auto", store.uiGlassMode())
        assertEquals("none", store.uiGlassLevel())
        assertEquals("floating", store.uiNavStyle())
        assertEquals("system", store.uiFontChoice())

        prefs.edit()
            .putInt(ThemeStore.KEY_CORNER_RADIUS_DP, 99)
            .putInt(ThemeStore.KEY_UI_SURFACE_OPACITY, 200)
            .putInt(ThemeStore.KEY_TEXT_SCALE_PERCENT, 300)
            .apply()

        assertEquals(24, store.cornerRadiusDp())
        assertEquals(100, store.uiSurfaceOpacityPercent())
        assertEquals(130, store.textScalePercent())
    }

    @Test
    fun t2_r1_03_themeStoreMigratesLegacyMascotIdAndDecaysFixedMode_baseline() {
        val prefs = AcceptanceTestSupport.InMemorySharedPreferences()
        prefs.edit()
            .putString(ThemeStore.KEY_THEME_ID, "mascot-lavender")
            .putString(ThemeStore.KEY_THEME_MODE, "fixed")
            .apply()

        val store = ThemeStore(prefs)
        assertEquals("mascot-light", store.themeId())
        assertEquals(ThemeStore.Mode.SYSTEM, store.mode())
        // Read path does not destructively erase stored prefs
        assertEquals("mascot-lavender", prefs.getString(ThemeStore.KEY_THEME_ID, null))
    }

    @Test
    fun t2_r1_04_dashboardEditStoreIgnoresCorruptTokensAndNonEditOps_baseline() {
        val store = AcceptanceTestSupport.InMemoryDashboardEditStore(
            mapOf(
                DashboardEditSpec.KEY_ORDER to "Unknown,,metrics,METRICS",
                DashboardEditSpec.KEY_HIDDEN to "bogus,recent",
            ),
        )
        val edit = DashboardEditState(store)
        assertEquals(
            listOf(
                DashboardCardId.Metrics,
                DashboardCardId.Primary,
                DashboardCardId.Storage,
                DashboardCardId.Recent,
            ),
            edit.order,
        )
        assertEquals(listOf(DashboardCardId.Recent), edit.hidden)

        // Mutations while isEditing == false must be strict no-ops
        val visibleBefore = edit.visible.toList()
        val hiddenBefore = edit.hidden.toList()
        edit.moveVisible(0, 1)
        edit.hide(DashboardCardId.Primary)
        edit.restore(DashboardCardId.Recent)
        assertEquals(visibleBefore, edit.visible)
        assertEquals(hiddenBefore, edit.hidden)
    }

    @Test
    fun t2_r1_05_themeCatalogFallbackHandlesUnknownAndNullIds_baseline() {
        assertEquals(ThemeCatalog.default.id, ThemeCatalog.resolve(null).id)
        assertEquals(ThemeCatalog.default.id, ThemeCatalog.resolve("does-not-exist").id)
        assertEquals(ThemeCatalog.default.id, ThemeCatalog.resolve("").id)

        val store = ThemeStore(AcceptanceTestSupport.InMemorySharedPreferences())
        assertNull(store.resolveCustomSlot("${CustomThemeSlot.ID_PREFIX}99"))
        assertNull(store.resolveCustomSlot("invalid-slot"))
    }

    // =========================================================================
    // R2 Boundary Cases
    // =========================================================================

    @Test
    fun t2_r2_02_pureBlackNeverAppliesToLightThemesOrMascotLight_baseline() {
        val normalLight = Oe3Colors.resolve(ThemeCatalog.mascotLight, pureBlack = false)
        val pureBlackAttempt = Oe3Colors.resolve(ThemeCatalog.mascotLight, pureBlack = true)
        assertEquals(normalLight.background, pureBlackAttempt.background)
        assertEquals(normalLight.surface, pureBlackAttempt.surface)
        assertEquals(normalLight.surfaceRaised, pureBlackAttempt.surfaceRaised)
        assertEquals(normalLight.surfaceHigh, pureBlackAttempt.surfaceHigh)

        val store = ThemeStore(AcceptanceTestSupport.InMemorySharedPreferences())
        store.setThemeId(ThemeCatalog.mascotLight.id)
        store.setMode(ThemeStore.Mode.LIGHT)
        store.setUiPureBlack(true)
        var pureBlack = true
        compose.setContent {
            Oe3Theme(theme = store.resolve(), pureBlack = store.uiPureBlack()) {
                pureBlack = Oe3ThemeValues.info.pureBlack
            }
        }
        compose.waitForIdle()
        assertFalse(pureBlack)
    }

    @Test
    fun t2_r2_03_textScaleNonFiniteAndZeroFactorsFallbackSafely_baseline() {
        assertEquals(1.0f, OeTextScale.safeFactor(Float.NaN), 0.0001f)
        assertEquals(1.0f, OeTextScale.safeFactor(Float.POSITIVE_INFINITY), 0.0001f)
        assertEquals(1.0f, OeTextScale.safeFactor(Float.NEGATIVE_INFINITY), 0.0001f)
        assertEquals(1.0f, OeTextScale.safeFactor(-1f), 0.0001f)
        assertEquals(1.0f, OeTextScale.safeFactor(0f), 0.0001f)
        assertEquals(0.85f, OeTextScale.safeFactor(0.5f), 0.0001f)
        assertEquals(1.30f, OeTextScale.safeFactor(2.5f), 0.0001f)

        assertEquals(0.85f, Oe3TypeScale.clamp(0.5f), 0.0001f)
        assertEquals(1.30f, Oe3TypeScale.clamp(2.5f), 0.0001f)
        // System accessibility fontScale is preserved (multiplied, never clamped down)
        assertEquals(1.7f * 1.30f, Oe3TypeScale.effective(1.7f, 2.0f), 0.001f)
    }

    @Test
    fun t2_r2_04_surfaceOpacityFallsBackTo55PercentWhenContrastBelow45_baseline() {
        // Synthetic low-contrast surface vs text (both dark grey)
        val lowContrastBg = 0xFF333333.toInt()
        val lowContrastSurface = 0xFF3A3A3A.toInt()
        val lowContrastText = 0xFF555555.toInt()
        val resolvedNoBackdrop = SurfaceOpacity.resolveEffectivePercent(
            surfaceArgb = lowContrastSurface,
            behindArgb = lowContrastBg,
            textArgb = lowContrastText,
            requestedPercent = 90,
        )
        assertEquals(SurfaceOpacity.MIN_PERCENT, resolvedNoBackdrop)

        // With wallpaper backdrop, requested percent in [55..100] is honored without contrast clamping
        val resolvedColor = SurfaceOpacity.resolveSurfaceColor(
            surfaceArgb = lowContrastSurface,
            behindArgb = lowContrastBg,
            textArgb = lowContrastText,
            requestedPercent = 80,
            hasBackdrop = true,
        )
        assertEquals((80 * 255) / 100, (resolvedColor ushr 24) and 0xFF)
    }

    @Test
    fun t2_r2_06_concentricCornerMathAndCornerRadiusClampAt24Dp_m2() {
        var observedCorner: Dp? = null
        compose.setContent {
            Oe3Theme(
                theme = ThemeCatalog.constructivistWorkstation,
                cornerRadiusDp = 40,
                reduceMotion = true,
            ) {
                observedCorner = LocalOe3CornerRadius.current
                OeListGroup(modifier = Modifier.fillMaxWidth()) {
                    Oe3ListRow(title = "Row 1", showDivider = true)
                    Oe3ListRow(title = "Row 2")
                }
            }
        }
        compose.waitForIdle()
        assertEquals(24.dp, observedCorner)
        assertEquals(0.dp, Oe3Shapes.groupedInner)
    }

    // =========================================================================
    // R3 Boundary Cases
    // =========================================================================

    @Test
    fun t2_r3_01_invalidOrRevokedWallpaperUriFallsBackToGradientWithoutCrash_baseline() {
        val authority = "acceptance.revoked.wallpaper.test"
        val provider = Robolectric.setupContentProvider(SyntheticWallpaperProvider::class.java, authority)
        val attempted = CountDownLatch(1)
        provider.openError = SecurityException("Permission Denial: revoked wallpaper URI")
        provider.attemptedLatch = attempted
        try {
            compose.setContent {
                Oe3Theme(theme = ThemeCatalog.mascotDark, reduceMotion = true) {
                    OeAppBackground(
                        mode = OeAppBackgroundMode.Wallpaper("content://$authority/revoked_wallpaper.png"),
                        modifier = Modifier.testTag("wallpaper"),
                    )
                }
            }
            assertTrue("Wallpaper loader must attempt the revoked URI", attempted.await(5, TimeUnit.SECONDS))
            compose.waitForIdle()
            compose.onNodeWithTag("wallpaper").assertIsDisplayed()
            val image = AcceptanceTestSupport.captureRootBitmap(compose)
            val top = image.getPixel(image.width / 2, image.height / 8)
            val middle = image.getPixel(image.width / 2, image.height / 2)
            assertTrue("Revoked wallpaper must fall back to the theme gradient", top != middle)
        } finally {
            provider.openError = null
            provider.attemptedLatch = null
        }
    }

    @Test
    fun t2_r3_06_validWallpaperRemountRendersCachedImageBeforeProviderReturns_baseline() {
        val authority = "acceptance.wallpaper.test"
        val fixture = File.createTempFile("wallpaper", ".fixture", compose.activity.cacheDir)
        val provider = Robolectric.setupContentProvider(SyntheticWallpaperProvider::class.java, authority)
        provider.fixture = fixture
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.MAGENTA)
        try {
            fixture.outputStream().use { output -> check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) }
        } finally {
            bitmap.recycle()
        }

        val uri = "content://$authority/sample"
        val store = ThemeStore(AcceptanceTestSupport.InMemorySharedPreferences())
        store.setThemeId(ThemeCatalog.mascotDark.id)
        store.setBackgroundUri(uri)
        var showingWallpaper by mutableStateOf(true)
        var isDarkPreset by mutableStateOf(false)

        fun wallpaperIsRendered(): Boolean {
            val screenshot = AcceptanceTestSupport.captureRootBitmap(compose)
            val color = Color(screenshot.getPixel(screenshot.width / 2, screenshot.height / 2))
            return color.red - color.green > 0.20f && color.blue - color.green > 0.20f
        }

        val revalidationGate = CountDownLatch(1)
        try {
            compose.setContent {
                Oe3Theme(
                    theme = if (isDarkPreset) store.resolveForMode(systemDark = true) else ThemeCatalog.mascotDark,
                    reduceMotion = true,
                ) {
                    val background = if (showingWallpaper) store.backgroundUri() else null
                    OeAppBackground(mode = OeAppBackgroundSpec.resolve(background, pureBlack = false))
                }
            }
            compose.waitUntil(timeoutMillis = 5_000) { wallpaperIsRendered() }

            compose.runOnUiThread {
                store.setThemeId(ThemeCatalog.catppuccin.id)
                store.setMode(ThemeStore.Mode.DARK)
                isDarkPreset = true
            }
            compose.waitForIdle()
            assertEquals(uri, store.backgroundUri())
            assertTrue("Wallpaper pixels must survive a preset and mode change", wallpaperIsRendered())

            compose.runOnUiThread { showingWallpaper = false }
            compose.waitForIdle()
            assertFalse("Disabling wallpaper must reveal the theme background", wallpaperIsRendered())

            provider.openGate = revalidationGate
            compose.runOnUiThread { showingWallpaper = true }
            compose.waitForIdle()
            assertTrue("Previously decoded wallpaper must render while its provider is still blocked", wallpaperIsRendered())
        } finally {
            revalidationGate.countDown()
            compose.runOnUiThread { showingWallpaper = false }
            compose.waitForIdle()
            fixture.delete()
        }
    }

    class SyntheticWallpaperProvider : ContentProvider() {
        lateinit var fixture: File
        @Volatile var openGate: CountDownLatch? = null
        @Volatile var openError: RuntimeException? = null
        @Volatile var attemptedLatch: CountDownLatch? = null

        override fun onCreate() = true
        override fun getType(uri: Uri) = "image/png"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

        override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor {
            attemptedLatch?.countDown()
            openError?.let { throw it }
            openGate?.let { check(it.await(10, TimeUnit.SECONDS)) { "Wallpaper test left its provider blocked" } }
            val descriptor = ParcelFileDescriptor.open(fixture, ParcelFileDescriptor.MODE_READ_ONLY)
            return AssetFileDescriptor(descriptor, 0, fixture.length())
        }
    }

    @Test
    fun t2_r3_04_switchingBetweenMultiplePresetsWithPureBlackAndWallpaper_baseline() {
        val store = ThemeStore(AcceptanceTestSupport.InMemorySharedPreferences())
        val slot = CustomThemeSlot(
            name = "Custom",
            isDark = true,
            background = 0xFF101010.toInt(),
            surface = 0xFF1A1A1A.toInt(),
            primary = 0xFF44AAFF.toInt(),
            accent = 0xFFFF8844.toInt(),
            text = 0xFFEEEEEE.toInt(),
            textDim = 0xFFAAAAAA.toInt(),
            terminalBackground = 0xFF101010.toInt(),
            terminalForeground = 0xFFEEEEEE.toInt(),
        )
        store.setCustomSlot(0, slot)
        store.setBackgroundUri("content://user/custom_wallpaper.jpg")
        store.setUiPureBlack(true)

        val targets = listOf(
            ThemeCatalog.catppuccin.id,
            ThemeCatalog.catppuccinLatte.id,
            ThemeCatalog.gruvbox.id,
            "${CustomThemeSlot.ID_PREFIX}1",
            ThemeCatalog.mascotLight.id,
        )
        for (id in targets) {
            store.setThemeId(id)
            val theme = store.resolve()
            assertEquals(id, theme.id)
            assertEquals("content://user/custom_wallpaper.jpg", store.backgroundUri())
            assertTrue(store.uiPureBlack())
            val colors = Oe3Colors.resolve(theme, pureBlack = store.uiPureBlack())
            assertEquals(if (theme.isDark) 0xFF0B0B0C.toInt() else theme.surface, colors.surface)
        }
    }

    // =========================================================================
    // R5 Boundary Cases
    // =========================================================================

    @Test
    fun t2_r5_01_glassBlurSafetyStepsDown28To16To8ToL0AndStopsOnNonIae_baseline() {
        val tried1 = mutableListOf<Dp>()
        val r1 = Oe3GlassBlurSafety.resolveBlurRadius(28.dp) { r ->
            tried1 += r
            if (r == 28.dp) throw IllegalArgumentException("too big")
        }
        assertEquals(16.dp, r1)
        assertEquals(listOf(28.dp, 16.dp), tried1)

        val tried2 = mutableListOf<Dp>()
        val r2 = Oe3GlassBlurSafety.resolveBlurRadius(28.dp) { r ->
            tried2 += r
            if (r >= 16.dp) throw IllegalArgumentException("too big")
        }
        assertEquals(8.dp, r2)
        assertEquals(listOf(28.dp, 16.dp, 8.dp), tried2)

        val r3 = Oe3GlassBlurSafety.resolveBlurRadius(28.dp) {
            throw IllegalArgumentException("unsupported")
        }
        assertNull(r3)

        val nonFatalLogs = mutableListOf<Pair<Throwable, Dp>>()
        val tried4 = mutableListOf<Dp>()
        val r4 = Oe3GlassBlurSafety.resolveBlurRadius(
            requested = 28.dp,
            logNonFatal = { t, r -> nonFatalLogs += t to r },
        ) { r ->
            tried4 += r
            throw IllegalStateException("unexpected state")
        }
        assertNull(r4)
        assertEquals(listOf(28.dp), tried4)
        assertEquals(1, nonFatalLogs.size)
        assertEquals(28.dp, nonFatalLogs[0].second)
    }

    @Test
    fun t2_r5_02_glassFrameGateIgnoresIncompleteWindowAndExcessFrames_baseline() {
        var callbackCount = 0
        var lastDowngrade = false
        val gate = Oe3GlassFrameGate(budgetMs = 16.67) { v ->
            callbackCount++
            lastDowngrade = v.downgrade
        }

        repeat(59) {
            assertFalse("Frame ${it + 1} must not complete 60-frame window", gate.onFrame(50.0))
        }
        assertEquals(0, callbackCount)
        assertFalse(gate.isDone)

        assertTrue("60th frame must complete window", gate.onFrame(50.0))
        assertEquals(1, callbackCount)
        assertTrue(lastDowngrade)
        assertTrue(gate.isDone)

        repeat(5) {
            assertTrue("Excess frames must return true without re-firing", gate.onFrame(50.0))
        }
        assertEquals(1, callbackCount)
    }

    @Test
    fun t2_r5_03_glassAlwaysModeBypassesDeviceCapButRespectsHardGates_baseline() {
        val level = Oe3GlassStrategy.resolveLevel(GlassMode.Always, "none")
        assertEquals(Oe3GlassLevel.Ultra, level)

        // When Activity respects GlassMode.Always by passing DeviceCap.Unlimited, API 31+ uses blur
        val tierBypass = Oe3GlassStrategy.resolveTier(
            level = level,
            enabled = true,
            apiLevel = 32,
            isLowRamDevice = false,
            deviceCap = GlassDeviceCap.Unlimited,
        )
        assertEquals(GlassTier.L1, tierBypass)

        // Hard gates still force L0 even under Ultra/Always
        assertEquals(
            GlassTier.L0,
            Oe3GlassStrategy.resolveTier(level, enabled = false, apiLevel = 35, isLowRamDevice = false, deviceCap = GlassDeviceCap.Unlimited),
        )
        assertEquals(
            GlassTier.L0,
            Oe3GlassStrategy.resolveTier(level, enabled = true, apiLevel = 35, isLowRamDevice = true, deviceCap = GlassDeviceCap.Unlimited),
        )
        assertEquals(
            GlassTier.L0,
            Oe3GlassStrategy.resolveTier(level, enabled = true, apiLevel = 29, isLowRamDevice = false, deviceCap = GlassDeviceCap.Unlimited),
        )
    }

    @Test
    fun t2_r5_04_glassMismatchedLevelFallsBackToSolid_baseline() {
        compose.setContent {
            Oe3Theme(
                theme = ThemeCatalog.constructivistWorkstation,
                glassLevel = Oe3GlassLevel.Standard,
                reduceMotion = true,
            ) {
                // Deliberately request Ultra inside Standard theme -> must render Solid without crashing
                Oe3GlassSurface(
                    level = Oe3GlassLevel.Ultra,
                    modifier = Modifier.fillMaxWidth().height(64.dp).testTag("glass:mismatch"),
                    state = null,
                ) {
                    Text("Solid fallback")
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("glass:mismatch").assertIsDisplayed()
    }

    @Test
    fun t2_r5_05_motionSystemParsesCorruptScales_m3() {
        assertEquals(1.0f, Oe3MotionSystem.parseScale(null), 0.0001f)
        assertEquals(1.0f, Oe3MotionSystem.parseScale(""), 0.0001f)
        assertEquals(1.0f, Oe3MotionSystem.parseScale("abc"), 0.0001f)
        assertEquals(1.0f, Oe3MotionSystem.parseScale("-1"), 0.0001f)
        assertTrue(Oe3MotionSystem.isReducedMotion("0"))
        assertFalse(Oe3MotionSystem.isReducedMotion("0.5"))
    }
}
