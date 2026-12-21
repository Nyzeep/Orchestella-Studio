package io.github.nyzeep.orchestella.ui.shell

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.nyzeep.orchestella.ui.oe3.theme.LocalOe3CornerRadius
import io.github.nyzeep.orchestella.ui.oe3.tokens.LocalOe3PageBottomPadding
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3ThemeValues
import io.github.nyzeep.orchestella.ui.theme.ThemeCatalog
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OeAppBackgroundTest {

    private val openCount = AtomicInteger()
    @Volatile private var revalidation: CountDownLatch? = null

    @get:Rule
    val compose = createAndroidComposeRule(ComponentActivity::class.java)

    private lateinit var tempImageA: File
    private lateinit var tempImageB: File

    @Before
    fun setUp() {
        clearWallpaperCacheForTest()
        val context = ApplicationProvider.getApplicationContext<Context>()
        tempImageA = File(context.cacheDir, "wallpaper_a.png").also { writeSamplePng(it) }
        tempImageB = File(context.cacheDir, "wallpaper_b.png").also { writeSamplePng(it) }
        // Supply a fresh stream for each provider read. A deleted fixture
        // must fail revalidation even if its previously decoded image is cached.
        val resolver = shadowOf(context.contentResolver)
        for ((key, file) in listOf("a" to tempImageA, "b" to tempImageB)) {
            resolver.registerInputStreamSupplier(Uri.parse("content://test.wallpaper/$key")) {
                openCount.incrementAndGet()
                revalidation?.let { check(it.await(10, TimeUnit.SECONDS)) }
                file.inputStream()
            }
        }
        resolver.registerInputStreamSupplier(Uri.parse("content://test.wallpaper/missing")) {
            throw SecurityException("Revoked test grant")
        }
    }

    @After
    fun tearDown() {
        clearWallpaperCacheForTest()
        tempImageA.delete()
        tempImageB.delete()
    }

    private fun writeSamplePng(target: File) {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.GREEN)
        FileOutputStream(target).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
    }

    private fun showsWallpaper(): Boolean = compose.runOnIdle {
        val root = compose.activity.window.decorView
        val sample = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(sample)
            canvas.translate(-root.width / 2f, -root.height / 2f)
            root.draw(canvas)
            val pixel = sample.getPixel(0, 0)
            Color.green(pixel) - Color.red(pixel) > 24
        } finally {
            sample.recycle()
        }
    }

    @Test
    fun wallpaperImageBitmapIsCachedByUriAcrossThemeAndModeRecompositions() {
        var theme by mutableStateOf(ThemeCatalog.mascotDark)
        var mode by mutableStateOf<OeAppBackgroundMode>(
            OeAppBackgroundMode.Wallpaper("content://test.wallpaper/a"),
        )
        compose.setContent {
            Oe3Theme(theme = theme, reduceMotion = true) {
                OeAppBackground(mode = mode)
            }
        }
        compose.waitUntil(timeoutMillis = 5_000) { showsWallpaper() }
        val afterFirstDecode = openCount.get()

        // Repainting a theme does not touch the provider. Reattachment checks availability without decoding.
        compose.runOnIdle { Snapshot.withMutableSnapshot { theme = ThemeCatalog.mascotLight } }
        compose.waitForIdle()
        assertEquals(afterFirstDecode, openCount.get())
        compose.runOnIdle { Snapshot.withMutableSnapshot { mode = OeAppBackgroundMode.Gradient } }
        compose.waitUntil(timeoutMillis = 5_000) { !showsWallpaper() }
        compose.runOnIdle { Snapshot.withMutableSnapshot { mode = OeAppBackgroundMode.Wallpaper("content://test.wallpaper/a") } }
        compose.waitUntil(timeoutMillis = 5_000) { openCount.get() > afterFirstDecode }

        assertEquals(afterFirstDecode + 1, openCount.get())
        assertTrue(showsWallpaper())

        compose.runOnIdle { Snapshot.withMutableSnapshot { mode = OeAppBackgroundMode.Gradient } }
        compose.waitUntil(timeoutMillis = 5_000) { !showsWallpaper() }
        assertTrue(tempImageA.delete())
        compose.runOnIdle { Snapshot.withMutableSnapshot { mode = OeAppBackgroundMode.Wallpaper("content://test.wallpaper/a") } }
        compose.waitUntil(timeoutMillis = 5_000) {
            openCount.get() >= afterFirstDecode + 2 && !showsWallpaper()
        }
    }

    @Test
    fun differentWallpaperUriDecodesOnceAndInvalidUriFallsBackGracefully() {
        var mode by mutableStateOf<OeAppBackgroundMode>(
            OeAppBackgroundMode.Wallpaper("content://test.wallpaper/a"),
        )
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.constructivistWorkstation, reduceMotion = true) {
                OeAppBackground(mode = mode)
            }
        }
        compose.waitUntil(timeoutMillis = 5_000) { openCount.get() >= 2 }
        compose.waitForIdle()
        val countAfterA = openCount.get()

        mode = OeAppBackgroundMode.Wallpaper("content://test.wallpaper/b")
        compose.waitForIdle()
        compose.waitUntil(timeoutMillis = 5_000) { openCount.get() > countAfterA }
        compose.waitForIdle()
        assertTrue(openCount.get() > countAfterA)

        // Invalid/revoked URI falls back without throwing.
        mode = OeAppBackgroundMode.Wallpaper("content://test.wallpaper/missing")
        compose.waitForIdle()
    }

    @Test
    fun remountShowsTheCachedBitmapWhileRevalidatingTheGrant() {
        var mounted by mutableStateOf(true)
        compose.setContent {
            Oe3Theme(theme = ThemeCatalog.mascotDark, reduceMotion = true) {
                OeAppBackground(
                    if (mounted) OeAppBackgroundMode.Wallpaper("content://test.wallpaper/a")
                    else OeAppBackgroundMode.Gradient,
                )
            }
        }
        compose.waitUntil(timeoutMillis = 5_000) { showsWallpaper() }
        assertEquals(2, openCount.get())
        compose.runOnIdle { Snapshot.withMutableSnapshot { mounted = false } }
        compose.waitUntil(timeoutMillis = 5_000) { !showsWallpaper() }
        val gate = CountDownLatch(1)
        revalidation = gate
        try {
            compose.runOnIdle { Snapshot.withMutableSnapshot { mounted = true } }
            compose.waitForIdle()
            compose.waitUntil(timeoutMillis = 5_000) { openCount.get() == 3 }
            assertTrue(showsWallpaper())
        } finally {
            gate.countDown()
        }
        compose.waitForIdle()
        assertEquals(3, openCount.get())
    }

    @Test
    fun standaloneActivityAppliesChangedThemeCornerAndOpacityWithoutADock() {
        val store = ThemeStore(compose.activity)
        var pureBlack = true
        var opacity = 0f
        var corner: Dp? = null
        var bottom: Dp? = null
        compose.runOnUiThread {
            store.setThemeId(ThemeCatalog.mascotLight.id)
            store.setMode(ThemeStore.Mode.LIGHT)
            store.setUiPureBlack(true)
            store.clearCornerRadius()
            store.setUiSurfaceOpacityPercent(100)
            store.setBackgroundUri(null)
            compose.activity.setOe3HostContent {
                pureBlack = Oe3ThemeValues.info.pureBlack
                opacity = LocalOeSurfaceAlpha.current
                corner = LocalOe3CornerRadius.current
                bottom = LocalOe3PageBottomPadding.current
            }
        }
        compose.waitForIdle()
        assertEquals(false, pureBlack)
        assertEquals(null, corner)
        assertEquals(1f, opacity, 0.001f)
        assertEquals(0.dp, bottom)
        compose.runOnUiThread {
            store.setMode(ThemeStore.Mode.DARK)
            store.setCornerRadiusDp(8)
            store.setUiSurfaceOpacityPercent(75)
        }
        compose.waitForIdle()
        assertEquals(true, pureBlack)
        assertEquals(8.dp, corner)
        assertEquals(.75f, opacity, 0.001f)
        assertEquals(0.dp, bottom)
        assertEquals(0, openCount.get())
    }
}
