package io.github.nyzeep.orchestella.ui.shell

import android.app.ActivityManager
import android.content.SharedPreferences
import android.graphics.Color
import android.os.PowerManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.nyzeep.orchestella.ui.oe3.glass.GlassDeviceCap
import io.github.nyzeep.orchestella.ui.oe3.glass.GlassMode
import io.github.nyzeep.orchestella.ui.oe3.glass.LocalOe3ControlBackdrop
import io.github.nyzeep.orchestella.ui.oe3.glass.LocalOe3GlassDeviceCap
import io.github.nyzeep.orchestella.ui.oe3.glass.LocalOe3GlassEnabled
import io.github.nyzeep.orchestella.ui.oe3.glass.LocalOe3GlassLowRam
import io.github.nyzeep.orchestella.ui.oe3.glass.Oe3GlassStrategy
import io.github.nyzeep.orchestella.ui.oe3.glass.oe3GlassSource
import io.github.nyzeep.orchestella.ui.oe3.glass.rememberOe3GlassState
import io.github.nyzeep.orchestella.ui.oe3.motion.rememberOe3ReducedMotion
import io.github.nyzeep.orchestella.ui.oe3.theme.Oe3Theme
import io.github.nyzeep.orchestella.ui.oe3.tokens.LocalOe3PageBottomPadding
import io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3GlassLevel
import io.github.nyzeep.orchestella.ui.theme.AppTheme
import io.github.nyzeep.orchestella.ui.theme.ThemeStore

private data class HostAppearance(
    val theme: AppTheme,
    val pureBlack: Boolean,
    val monoBody: Boolean,
    val textScale: Float,
    val powerSave: Boolean,
    val lowRam: Boolean,
    val deviceCap: GlassDeviceCap,
    val cornerRadiusDp: Int?,
    val glassLevel: Oe3GlassLevel,
    val surfaceAlpha: Float,
    val backgroundUri: String?,
)

private fun ComponentActivity.readAppearance(store: ThemeStore): HostAppearance {
    val theme = store.resolve()
    val mode = GlassMode.fromKey(store.uiGlassMode())
    return HostAppearance(
        theme = theme,
        pureBlack = theme.isDark && store.uiPureBlack(),
        monoBody = store.uiFontChoice() == "mono",
        textScale = store.textScaleFactor(),
        powerSave = getSystemService(PowerManager::class.java)?.isPowerSaveMode == true,
        lowRam = getSystemService(ActivityManager::class.java)?.isLowRamDevice == true,
        glassLevel = Oe3GlassStrategy.resolveLevel(mode, store.uiGlassLevelKeyOrNull()),
        deviceCap = if (mode == GlassMode.Always) GlassDeviceCap.Unlimited else
            GlassDeviceCap.fromKey(store.uiGlassDeviceCap()),
        cornerRadiusDp = store.cornerRadiusDpOrNull(),
        surfaceAlpha = OeAppBackgroundSpec.surfaceAlpha(store.uiSurfaceOpacityPercent()),
        backgroundUri = store.backgroundUri(),
    )
}

/**
 * Installs edge-to-edge transparent system bars and mounts a standalone
 * Compose screen inside [Oe3Theme] + [OeAppBackground], keeping live
 * [ThemeStore] updates in sync without repeating boilerplate per Activity.
 */
internal fun ComponentActivity.setOe3HostContent(
    content: @Composable () -> Unit,
) {
    WindowCompat.setDecorFitsSystemWindows(window, false)
    @Suppress("DEPRECATION")
    window.statusBarColor = Color.TRANSPARENT
    @Suppress("DEPRECATION")
    window.navigationBarColor = Color.TRANSPARENT

    val store = ThemeStore(this)
    setContent {
        var appearance by remember { mutableStateOf(readAppearance(store)) }
        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(store, lifecycleOwner) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
                appearance = readAppearance(store)
            }
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> {
                        store.addOnThemeChangeListener(listener)
                        appearance = readAppearance(store)
                    }
                    Lifecycle.Event.ON_STOP -> store.removeOnThemeChangeListener(listener)
                    else -> Unit
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose {
                store.removeOnThemeChangeListener(listener)
                lifecycleOwner.lifecycle.removeObserver(observer)
            }
        }

        val current = appearance
        val reducedMotion = rememberOe3ReducedMotion()
        val constrained = reducedMotion || current.powerSave || current.lowRam || current.deviceCap == GlassDeviceCap.L0
        val glassLevel = if (constrained) Oe3GlassLevel.None else current.glassLevel
        Oe3Theme(
            theme = current.theme,
            pureBlack = current.pureBlack,
            monoBody = current.monoBody,
            textScale = current.textScale,
            reduceMotion = reducedMotion,
            cornerRadiusDp = current.cornerRadiusDp,
            glassLevel = glassLevel,
        ) {
            val isDark = current.theme.isDark
            DisposableEffect(isDark) {
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.isAppearanceLightStatusBars = !isDark
                controller.isAppearanceLightNavigationBars = !isDark
                onDispose {}
            }
            // Only the wallpaper/tonal field is a source. Never sample the
            // wizard content itself or the text fields above this sibling.
            val backdrop = if (glassLevel == Oe3GlassLevel.None) null else rememberOe3GlassState()
            CompositionLocalProvider(
                LocalOe3ControlBackdrop provides backdrop,
                LocalOe3PageBottomPadding provides 0.dp,
                LocalOeSurfaceAlpha provides current.surfaceAlpha,
                LocalOe3GlassEnabled provides !constrained,
                LocalOe3GlassLowRam provides current.lowRam,
                LocalOe3GlassDeviceCap provides current.deviceCap,
            ) {
                Box(Modifier.fillMaxSize()) {
                    OeAppBackground(
                        modifier = Modifier.oe3GlassSource(backdrop),
                        mode = OeAppBackgroundSpec.resolve(current.backgroundUri, current.pureBlack),
                    )
                    Box(Modifier.fillMaxSize().navigationBarsPadding()) {
                        content()
                    }
                }
            }
        }
    }
}
