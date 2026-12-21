package io.github.nyzeep.orchestella.ui.theme

import android.app.Activity
import android.app.Application
import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.MainActivity
import io.github.nyzeep.orchestella.flutterbridge.NativeInstallActivity
import io.github.nyzeep.orchestella.flutterbridge.OrchestellaFlutterActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
class ThemeApplierExclusionTest {
    @Test fun flutterAndLauncherKeepTheirOwnWindowSurfaces() {
        // Do not start an embedded engine in a JVM test.
        for (type in listOf(MainActivity::class.java, OrchestellaFlutterActivity::class.java,
            NativeInstallActivity::class.java)) {
            Robolectric.buildActivity(type).use { host ->
                val screen = host.get()
                assertTrue(ThemeApplier.ownsWindowTheme(screen))
                val before = screen.window.decorView.background
                ThemeApplier.bind(screen)
                assertEquals(before, screen.window.decorView.background)
            }
        }
    }

    @Test fun nativeRuntimeSurfacesStillUseTheUserTheme() {
        val store = ThemeStore(ApplicationProvider.getApplicationContext<Context>())
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val window = host.get()
            assertFalse(ThemeApplier.ownsWindowTheme(window))
            val content = FrameLayout(window)
            window.setContentView(content)
            for (theme in listOf(ThemeCatalog.mascotLight, ThemeCatalog.github)) {
                store.setThemeId(theme.id)
                store.setMode(if (theme.isDark) ThemeStore.Mode.DARK else ThemeStore.Mode.LIGHT)
                ThemeApplier.bind(window)
                val actual = (content.background as? ColorDrawable)?.color
                    ?: (window.window.decorView.background as? ColorDrawable)?.color
                assertEquals(theme.background, actual)
            }
        }
    }
}
