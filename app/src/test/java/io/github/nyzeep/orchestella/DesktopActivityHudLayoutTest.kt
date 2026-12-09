package io.github.nyzeep.orchestella

import android.app.Application
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Looper
import android.util.TypedValue
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuRuntimeReceipt
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.CapabilityMatrix
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.runtime.contract.SessionCapabilities
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * W04-11 F-01 & F-02 regression tests:
 * Verifies DesktopActivity top-bar HUD stays strictly inside viewport bounds at 360dp portrait,
 * 360dp @ 130% font scale, and 800dp landscape with display cutouts, and refreshes session state
 * on resume without clipping or stale GPU verdicts.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w360dp-h800dp-mdpi")
class DesktopActivityHudLayoutTest {

    private val expandedLongHudCopy =
        "UML · Wayland · SHM · Vulkan/Zink · 60 FPS | 1920x1080 @ 1.0x | CONNECTED\n" +
            "SHM 共享内存显示通路 · display-shm-active\n" +
            "GPU 硬件加速 (Vulkan/Zink) · GL 4.5 / Vulkan 1.3.275"

    private fun umlDisplayMatrix(): CapabilityMatrix = CapabilityMatrix.from(
        SessionCapabilities.builder(ExecutionStrategy.USER_MODE_KERNEL)
            .terminal(true)
            .bridge(true)
            .display(SessionCapabilities.DisplayTransport.RFB)
            .build(),
    )

    private fun desktopIntent(instanceId: String): Intent =
        Intent(ApplicationProvider.getApplicationContext(), DesktopActivity::class.java)
            .putExtra(DesktopLaunchIntent.EXTRA_INSTANCE_ID, instanceId)

    @Test
    fun portrait360dpTopBarStacksHudBelowControlsWithoutRightEdgeClipping() {
        val instanceId = "desktop-hud-portrait-360"
        val session = PresentationSession(umlDisplayMatrix(), "full-smp-arm64", liveDisplayStatus = "display-shm-active")
        ExecutionSessionRegistry.register(instanceId, session)
        try {
            Robolectric.buildActivity(DesktopActivity::class.java, desktopIntent(instanceId)).setup().use { controller ->
                val activity = controller.get()
                val hudController = activity.hudControllerForQa()
                val hudContainer = hudController.hudContainer()
                val hudText = hudController.hudTextView()
                hudText.text = expandedLongHudCopy

                val topBar = activity.topBarView()
                topBar.measure(
                    View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.AT_MOST),
                )
                topBar.layout(0, 0, topBar.measuredWidth, topBar.measuredHeight)

                val controlsScroll = topBar.getChildAt(0) as HorizontalScrollView
                assertEquals(LinearLayout.VERTICAL, topBar.orientation)
                assertTrue(
                    "HUD capsule must sit below the controls row: controlsBottom=${controlsScroll.bottom}, hudTop=${hudContainer.top}",
                    hudContainer.top >= controlsScroll.bottom,
                )
                assertTrue(
                    "HUD capsule must stay within left padding: left=${hudContainer.left}, pad=${topBar.paddingLeft}",
                    hudContainer.left >= topBar.paddingLeft,
                )
                assertTrue(
                    "HUD capsule must never clip past right edge of 360dp viewport: right=${hudContainer.right}",
                    hudContainer.right <= 360 - topBar.paddingRight,
                )
                assertTrue("HUD touch target height must be >= 48dp: minHeight=${hudContainer.minimumHeight}",
                    hudContainer.minimumHeight >= 48)
                assertFalse("HUD container must expose TalkBack contentDescription",
                    hudContainer.contentDescription.isNullOrBlank())
                val background = hudContainer.background as? GradientDrawable
                assertNotNull("HUD container must use a rounded GradientDrawable", background)
                assertTrue("HUD corner radius must be > 0", background!!.cornerRadius > 0f)
            }
        } finally {
            ExecutionSessionRegistry.unregister(instanceId, session)
        }
    }

    @Test
    fun portrait360dpAt130PercentFontScaleKeepsHudInsideViewportBounds() {
        val instanceId = "desktop-hud-fontscale-130"
        val session = PresentationSession(umlDisplayMatrix(), "full-smp-arm64", liveDisplayStatus = "display-shm-active")
        ExecutionSessionRegistry.register(instanceId, session)
        try {
            Robolectric.buildActivity(DesktopActivity::class.java, desktopIntent(instanceId)).setup().use { controller ->
                val activity = controller.get()
                val hudController = activity.hudControllerForQa()
                val hudContainer = hudController.hudContainer()
                val hudText = hudController.hudTextView()
                // Simulate 130% scaled text size.
                hudText.setTextSize(TypedValue.COMPLEX_UNIT_PX, 12f * 1.3f)
                hudText.text = expandedLongHudCopy

                val topBar = activity.topBarView()
                topBar.measure(
                    View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.AT_MOST),
                )
                topBar.layout(0, 0, topBar.measuredWidth, topBar.measuredHeight)

                assertTrue(
                    "HUD capsule at 130% font scale must stay within 360dp bounds: right=${hudContainer.right}",
                    hudContainer.right <= 360 - topBar.paddingRight,
                )
                assertTrue("HUD text must have positive measured height", hudText.measuredHeight > 0)
            }
        } finally {
            ExecutionSessionRegistry.unregister(instanceId, session)
        }
    }

    @Test
    @Config(qualifiers = "zh-rCN-w800dp-h360dp-mdpi")
    fun landscapeTopBarAppliesDisplayCutoutInsetsAndKeepsHudInsideSafeBounds() {
        val instanceId = "desktop-hud-landscape-cutout"
        val session = PresentationSession(umlDisplayMatrix(), "full-smp-arm64", liveDisplayStatus = "display-shm-active")
        ExecutionSessionRegistry.register(instanceId, session)
        try {
            Robolectric.buildActivity(DesktopActivity::class.java, desktopIntent(instanceId)).setup().use { controller ->
                val activity = controller.get()
                val hudController = activity.hudControllerForQa()
                val hudContainer = hudController.hudContainer()
                hudController.hudTextView().text = expandedLongHudCopy

                val topBar = activity.topBarView()
                val cutoutInsets = WindowInsetsCompat.Builder()
                    .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(32, 24, 32, 0))
                    .build()
                ViewCompat.dispatchApplyWindowInsets(topBar, cutoutInsets)
                topBar.measure(
                    View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.AT_MOST),
                )
                topBar.layout(0, 0, topBar.measuredWidth, topBar.measuredHeight)

                assertTrue("Left cutout inset must be applied: paddingLeft=${topBar.paddingLeft}",
                    topBar.paddingLeft >= 40)
                assertTrue("Top cutout inset must be applied: paddingTop=${topBar.paddingTop}",
                    topBar.paddingTop >= 32)
                assertTrue("HUD must respect left cutout: left=${hudContainer.left}",
                    hudContainer.left >= 40)
                assertTrue("HUD must respect right cutout: right=${hudContainer.right}",
                    hudContainer.right <= 800 - 40)
            }
        } finally {
            ExecutionSessionRegistry.unregister(instanceId, session)
        }
    }

    @Test
    fun onResumeReResolvesReplacedExecutionSessionForHudRuntimeContext() {
        val instanceId = "desktop-hud-resume-refresh"
        val initialSession = TestDesktopSession(umlDisplayMatrix(), "full-smp-arm64")
        ExecutionSessionRegistry.register(instanceId, initialSession)
        val preLaunch = UmlGpuCapabilityEvaluator.evaluatePreLaunch(
            true, true, true, "vulkan-zink", true, "Adreno Vulkan 1.3",
        )
        val activeVerdict = UmlGpuCapabilityEvaluator.evaluateRuntime(
            preLaunch,
            true,
            UmlGpuRuntimeReceipt("vulkan-zink", "4.5", "1.3.275", true, "", true, true),
        )
        val replacementSession = TestDesktopSession(
            umlDisplayMatrix(),
            "full-smp-arm64",
            activeVerdict,
            liveDisplayStatus = "display-shm-active",
        )
        try {
            Robolectric.buildActivity(DesktopActivity::class.java, desktopIntent(instanceId)).setup().use { controller ->
                val activity = controller.get()
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(activity.hudControllerForQa().runtimeContext().gpuAccelerated())

                ExecutionSessionRegistry.unregister(instanceId, initialSession)
                initialSession.close()
                ExecutionSessionRegistry.register(instanceId, replacementSession)
                controller.pause().resume()
                shadowOf(Looper.getMainLooper()).idle()

                assertEquals("onResume must recreate DesktopActivity when the bound ExecutionSession is replaced",
                    1, activity.recreateRequestCountForQa())
                controller.recreate()
                shadowOf(Looper.getMainLooper()).idle()

                val updated = controller.get().hudControllerForQa().runtimeContext()
                assertTrue("recreated DesktopActivity must pick up the active UML GPU verdict from replaced session",
                    updated.gpuAccelerated())
                assertEquals("Vulkan/Zink", updated.rendererLabel())
            }
        } finally {
            ExecutionSessionRegistry.unregister(instanceId, initialSession)
            ExecutionSessionRegistry.unregister(instanceId, replacementSession)
            initialSession.close()
            replacementSession.close()
        }
    }

    @Test
    fun onResumeDoesNotRecreateLoopWhenSessionRemainsNull() {
        val instanceId = "desktop-hud-null-session"
        Robolectric.buildActivity(DesktopActivity::class.java, desktopIntent(instanceId)).setup().use { controller ->
            val activity = controller.get()
            shadowOf(Looper.getMainLooper()).idle()
            controller.pause().resume()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("null session staying null must not trigger recreate()",
                0, activity.recreateRequestCountForQa())
        }
    }

    @Test
    fun keyboardHasAnAccessibleEntryBeforeTheScrollableGuestKeys() {
        val instanceId = "desktop-keyboard-entry"
        Robolectric.buildActivity(DesktopActivity::class.java, desktopIntent(instanceId)).setup().use { controller ->
            val content = controller.get().findViewById<FrameLayout>(android.R.id.content).getChildAt(0) as FrameLayout
            val keyBar = content.getChildAt(2) as HorizontalScrollView
            val keys = keyBar.getChildAt(0) as LinearLayout
            val firstKey = keys.getChildAt(0) as Button

            assertEquals("打开屏幕键盘", firstKey.contentDescription)
            assertEquals(controller.get().getString(R.string.key_ime), firstKey.text)
            assertTrue(firstKey.layoutParams.width >= 48)
        }
    }

    @Test
    fun initialDesktopConnectionExplainsWhatTheUserIsWaitingFor() {
        val instanceId = "desktop-initial-wait"
        val session = TestDesktopSession(umlDisplayMatrix(), "full-smp-arm64")
        ExecutionSessionRegistry.register(instanceId, session)
        try {
            Robolectric.buildActivity(DesktopActivity::class.java, desktopIntent(instanceId)).setup().use { controller ->
                shadowOf(Looper.getMainLooper()).idle()
                val text = controller.get().hudControllerForQa().hudTextView().text
                assertTrue(text.toString(), text.contains("正在连接桌面"))
            }
        } finally {
            ExecutionSessionRegistry.unregister(instanceId, session)
            session.close()
        }
    }

    private fun DesktopActivity.topBarView(): LinearLayout {
        val contentRoot = findViewById<FrameLayout>(android.R.id.content).getChildAt(0) as FrameLayout
        return contentRoot.getChildAt(1) as LinearLayout
    }

    private class TestDesktopSession(
        private val matrix: CapabilityMatrix,
        private val profile: String? = null,
        private val verdict: UmlGpuCapabilityEvaluator.RuntimeVerdict? = null,
        private val liveDisplayStatus: String = "显示数据面不可用",
    ) : RuntimeOwnedSession {
        private val console = PipedInputStream()
        private val guestOutput = PipedOutputStream(console)
        @Volatile private var running = true

        override fun capabilityMatrix() = matrix
        override fun kernelProfile() = profile
        override fun umlGpuRuntimeVerdict() = verdict
        override fun displayStatus() = liveDisplayStatus
        override fun waitFor() = 0
        override fun terminalInput() = ByteArrayOutputStream()
        override fun terminalOutput() = console
        override fun controlInput() = ByteArrayOutputStream()
        override fun controlOutput() = InputStream.nullInputStream()
        override fun isRuntimeAlive() = running

        override fun stopRuntime(graceMs: Long): RuntimeProcessSupervisor.StopResult {
            close()
            return RuntimeProcessSupervisor.StopResult.CONFIRMED
        }

        override fun close() {
            running = false
            try { guestOutput.close() } catch (_: Exception) {}
            try { console.close() } catch (_: Exception) {}
        }
    }
}
