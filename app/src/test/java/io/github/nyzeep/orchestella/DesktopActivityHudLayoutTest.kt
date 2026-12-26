package io.github.nyzeep.orchestella

import android.app.Application
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Looper
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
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
    @Config(qualifiers = "zh-rCN-w800dp-h360dp-mdpi")
    fun landscapeDockStaysOutsideTheDesktopAndEscReturnsTypingToTheGuest() {
        val id = "desktop-landscape-dock"
        val channel = RecordingChannel()
        val session = TestDesktopSession(umlDisplayMatrix()).also { it.activeChannel = channel }
        ExecutionSessionRegistry.register(id, session)
        try {
            Robolectric.buildActivity(DesktopActivity::class.java, desktopIntent(id)).setup().use { ctrl ->
                val activity = ctrl.get()
                val dock = activity.topBarView()
                val root = dock.parent as FrameLayout
                val surface = root.getChildAt(0)
                fun fit(w: Int, h: Int, ime: Int) {
                    val safe = WindowInsetsCompat.Builder()
                        .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(32, 0, 12, 0))
                        .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, ime))
                        .setVisible(WindowInsetsCompat.Type.ime(), ime > 0).build()
                    ViewCompat.dispatchApplyWindowInsets(root, safe)
                    root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                    root.layout(0, 0, w, h)
                }
                for ((w, h, ime) in listOf(Triple(800, 360, 0), Triple(1280, 800, 0), Triple(800, 360, 220))) {
                    fit(w, h, ime)
                    assertEquals(32, surface.left)
                    assertEquals(h - ime, surface.bottom)
                    val renderer = (surface as WaylandSurfaceView).controller.renderer
                    assertEquals(surface.width, renderer.viewportWidth)
                    assertEquals(surface.height, renderer.viewportHeight)
                    assertTrue("dock overlaps guest", dock.left >= surface.right)
                    assertTrue(dock.right <= w - 12 && dock.top >= 0 && dock.bottom <= h - ime)
                    assertTrue(dock.width in 48..80 && surface.width >= w - 124)
                    if (h == 360) {
                        assertEquals(48, dock.width)
                        assertEquals(48, dock.height)
                        val originalWidth = surface.width
                        activity.hudControllerForQa().hudContainer().performClick()
                        fit(w, h, ime)
                        assertEquals(originalWidth, surface.width)
                    }
                    assertTrue(dock.height in 96..(h - ime))
                    val rail = (dock.getChildAt(3) as android.widget.ScrollView).getChildAt(0) as DesktopActionRail
                    assertTrue(rail.childCount >= 6)
                    assertEquals("终端", (rail.getChildAt(0) as Button).text.toString())
                    assertEquals("返回终端", (rail.getChildAt(0) as Button).contentDescription.toString())
                    assertFalse((dock.getChildAt(3) as android.widget.ScrollView).isScrollbarFadingEnabled)
                    val expected = rail.getChildAt(0).height
                    val viewport = dock.getChildAt(3)
                    assertEquals(0, viewport.height % expected)
                    assertEquals(expected * 3, rail.viewportHeight(expected * 3 + expected / 2))
                    assertEquals(expected * rail.childCount, rail.height)
                    for (index in 0 until rail.childCount) {
                        val action = rail.getChildAt(index) as Button
                        assertEquals(expected, action.height)
                        assertTrue(action.height >= 48 && action.width >= 48)
                        assertTrue(action.left >= 0 && action.right <= rail.width)
                        assertTrue(!action.contentDescription.isNullOrBlank())
                        assertEquals(0f, action.elevation, 0f)
                    }
                    rail.focusItem(rail.getChildAt(2))
                }
                // Verify "返回终端" stays reachable at index 0 inside showMore() on singleTarget IME.
                fit(800, 360, 280)
                activity.hudControllerForQa().hudContainer().performClick()
                shadowOf(Looper.getMainLooper()).idle()
                val dialogHost = io.github.nyzeep.orchestella.ui.design.components.OeDialogHost.of(activity)
                assertNotNull(dialogHost)
                val currentField = io.github.nyzeep.orchestella.ui.design.components.OeDialogHost::class.java
                    .getDeclaredField("current").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                val state = currentField.get(dialogHost) as androidx.compose.runtime.State<
                    io.github.nyzeep.orchestella.ui.design.components.OeDialogSpec?>
                assertEquals("返回终端", state.value?.items?.firstOrNull())
                assertEquals("收起键盘", state.value?.items?.getOrNull(1))
                dialogHost?.dismiss()
                shadowOf(Looper.getMainLooper()).idle()
                // Reset expanded state after singleTarget dialog check before key focus tests.
                fit(800, 360, 0)
                val toggle = activity.hudControllerForQa().hudContainer()
                toggle.isFocusableInTouchMode = true
                assertTrue(toggle.requestFocus())
                for (action in 0..1) assertTrue(activity.dispatchKeyEvent(
                    android.view.KeyEvent(action, android.view.KeyEvent.KEYCODE_ESCAPE)))
                assertTrue(surface.hasFocus())
                for (action in 0..1) assertTrue(activity.dispatchKeyEvent(
                    android.view.KeyEvent(action, android.view.KeyEvent.KEYCODE_A)))
                assertEquals(listOf("PRESS", "RELEASE"), channel.seen.map { it.action().name })
                assertTrue(toggle.requestFocus())
                val down = android.view.MotionEvent.obtain(0, 1, 0, 20f, 20f, 0)
                try { surface.dispatchTouchEvent(down) } finally { down.recycle() }
                assertTrue(surface.hasFocus())
                fit(800, 360, 280)
                assertEquals(80, surface.height)
                assertTrue("short IME viewport must keep its last rows", surface.right <= dock.left)
                assertEquals(48, dock.width)
                assertEquals(48, dock.height)
                fit(800, 360, 330)
                assertEquals(30, surface.height)
                assertEquals(788, surface.right)
                assertEquals(0, dock.height)
                fit(360, 800, 0)
                assertEquals(348, surface.right)
                assertEquals(View.VISIBLE, dock.getChildAt(0).visibility)
            }
        } finally { ExecutionSessionRegistry.unregister(id, session); session.close() }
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
    fun publicUmlActivityDenialStaysStableAcrossResume() {
        org.junit.Assume.assumeFalse(BuildConfig.IS_ISOLATED_QA_BUILD)
        val instanceId = "desktop-public-uml-rejected"
        val temporary = org.junit.rules.TemporaryFolder()
        temporary.create()
        try {
            val session = UmlDisplayChannelContractTest.newSession(
                temporary.newFolder("runtime").toPath(), instanceId, "test-public-uml-generation",
                null, null, { false },
            )
            ExecutionSessionRegistry.register(instanceId, session)
            try {
                assertTrue(ExecutionSessionRegistry.get(instanceId) === session)
                org.junit.Assert.assertNull(DesktopActivity.desktopSessionForInstance(instanceId))
                Robolectric.buildActivity(DesktopActivity::class.java, desktopIntent(instanceId)).setup().use { controller ->
                    val activity = controller.get()
                    repeat(2) { controller.pause().resume() }
                    shadowOf(Looper.getMainLooper()).idle()
                    assertTrue(controller.get() === activity)
                    assertEquals(0, activity.recreateRequestCountForQa())
                }
            } finally {
                ExecutionSessionRegistry.unregister(instanceId, session)
                session.close()
            }
        } finally {
            temporary.delete()
        }
    }

    @Test
    fun keyboardHasAnAccessibleEntryBeforeTheScrollableGuestKeys() {
        val instanceId = "desktop-keyboard-entry"
        Robolectric.buildActivity(DesktopActivity::class.java, desktopIntent(instanceId)).setup().use { controller ->
            val content = controller.get().findViewById<FrameLayout>(android.R.id.content).getChildAt(0) as FrameLayout
            val island = content.getChildAt(1) as LinearLayout
            val keyBar = island.getChildAt(2) as HorizontalScrollView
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

    @Test
    fun eightyDpAfterImeKeepsIndependentTouchableAnchorAndTinyWindowHasHostAlternative() {
        val id = "desktop-ime-short"
        val session = TestDesktopSession(umlDisplayMatrix())
        session.activeChannel = RecordingChannel()
        ExecutionSessionRegistry.register(id, session)
        try {
            Robolectric.buildActivity(DesktopActivity::class.java, desktopIntent(id)).setup().use { ctrl ->
                val host = ctrl.get()
                val shell = host.topBarView()
                val root = shell.parent as FrameLayout
                val toggle = host.hudControllerForQa().hudContainer()
                val text = host.hudControllerForQa().hudTextView()
                text.setTextSize(TypedValue.COMPLEX_UNIT_PX, 24f) // 200% of the 12sp HUD at mdpi
                host.hudControllerForQa().showNegotiationFailure("网络通道等待恢复。".repeat(80))
                fun fit(remaining: Int) {
                    val i = WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.ime(),
                            Insets.of(0, 0, 0, 640 - remaining)).setVisible(WindowInsetsCompat.Type.ime(), true).build()
                    ViewCompat.dispatchApplyWindowInsets(shell, i)
                    root.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY))
                    root.layout(0, 0, 360, 640)
                }
                fun press(view: View) {
                    val g = android.graphics.Rect()
                    assertTrue(view.getGlobalVisibleRect(g))
                    assertTrue("actual visible 48dp target: $g", g.width() >= 48 && g.height() >= 48)
                    val loc = IntArray(2); root.getLocationOnScreen(loc)
                    for (act in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                        val e = android.view.MotionEvent.obtain(0, 1, act, (g.centerX() - loc[0]).toFloat(),
                            (g.centerY() - loc[1]).toFloat(), 0)
                        try { assertTrue(root.dispatchTouchEvent(e)) } finally { e.recycle() }
                    }
                    // View posts performClick after ACTION_UP; drain Android's queue before reading the result.
                    shadowOf(Looper.getMainLooper()).idle();
                }
                fit(80)
                val tools = shell.getChildAt(0) as HorizontalScrollView
                val screen = android.graphics.Rect()
                val firstAction = (tools.getChildAt(0) as LinearLayout).getChildAt(0)
                assertTrue(firstAction.getGlobalVisibleRect(screen))
                assertTrue("visible scroll tool: $screen", screen.width() >= 48 && screen.height() >= 48)
                press(toggle); assertEquals(View.GONE, tools.visibility)
                fit(80); press(toggle); assertEquals(View.VISIBLE, tools.visibility)
                fit(35)
                assertFalse(toggle.getGlobalVisibleRect(android.graphics.Rect()))
                val surface = root.getChildAt(0)
                val action = surface.createAccessibilityNodeInfo().actionList.first { it.label == "收拢桌面控制" }
                assertTrue(surface.performAccessibilityAction(action.id, null))
                fit(80); press(toggle); assertEquals(View.VISIBLE, tools.visibility)
            }
        } finally { ExecutionSessionRegistry.unregister(id, session); session.close() }
    }

    private class RecordingChannel : io.github.nyzeep.orchestella.runtime.contract.DisplayChannel {
        val seen = mutableListOf<io.github.nyzeep.orchestella.runtime.contract.KeyEvent>()
        var accept = true
        override fun state() = io.github.nyzeep.orchestella.runtime.contract.DisplayChannel.ConnectionState.CONNECTED
        override fun addStateListener(l: io.github.nyzeep.orchestella.runtime.contract.DisplayChannel.StateListener) {
            l.onStateChanged(state(), "ready")
        }
        override fun removeStateListener(l: io.github.nyzeep.orchestella.runtime.contract.DisplayChannel.StateListener) {}
        override fun registerFrameListener(l: io.github.nyzeep.orchestella.runtime.contract.DisplayChannel.FrameListener) {}
        override fun unregisterFrameListener(l: io.github.nyzeep.orchestella.runtime.contract.DisplayChannel.FrameListener) {}
        override fun sendInputEvent(e: io.github.nyzeep.orchestella.runtime.contract.InputEvent): Boolean {
            if (!accept) return false
            if (e is io.github.nyzeep.orchestella.runtime.contract.KeyEvent) seen.add(e)
            return true
        }
        override fun close() {}
    }

    @Test fun replacedDisplayExplainsSafeExitAndOrdinaryTerminalSwitchDoesNotDestroyTheGuest() {
        val id = "desktop-reenter"
        val session = TestDesktopSession(umlDisplayMatrix()).also { it.activeChannel = RecordingChannel() }
        ExecutionSessionRegistry.register(id, session)
        try {
            val intent = desktopIntent(id).putExtra(DesktopLaunchIntent.EXTRA_BRIDGE_TOKEN, "host-test-token")
            Robolectric.buildActivity(DesktopActivity::class.java, intent).setup().use { ctrl ->
                val host = ctrl.get()
                session.activeChannel = RecordingChannel()
                ctrl.pause().resume()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(host.sessionCoordinatorForQa().needsNewDisplayBinding())
                assertTrue(host.hudControllerForQa().recoveryDetail().contains("先安全离开旧桌面"))
                val row = (host.topBarView().getChildAt(0) as HorizontalScrollView).getChildAt(0) as LinearLayout
                assertTrue(row.getChildAt(0).performClick())
                val next = shadowOf(host).nextStartedActivity
                assertEquals(TerminalActivity::class.java.name, next.component!!.className)
                assertFalse(host.isFinishing)
                assertTrue(ExecutionSessionRegistry.get(id) === session && session.isRuntimeAlive())
            }
        } finally { ExecutionSessionRegistry.unregister(id, session); session.close() }
    }

    @Test
    fun guestKeyPairSurvivesHostFocusButNeverLeaksToAReplacementChannel() {
        val id = "desktop-key-ownership"
        val s = TestDesktopSession(umlDisplayMatrix())
        val c = RecordingChannel()
        s.activeChannel = c
        ExecutionSessionRegistry.register(id, s)
        try {
            Robolectric.buildActivity(DesktopActivity::class.java, desktopIntent(id)).setup().use { ctrl ->
                val a = ctrl.get()
                val root = a.topBarView().parent as ViewGroup
                fun focus(v: View) { v.isFocusableInTouchMode = true; assertTrue(v.requestFocus()) }
                fun send(key: Int, action: Int, device: Int = 1, repeat: Int = 0) =
                    a.dispatchKeyEvent(android.view.KeyEvent(0, 5, action, key, repeat, 0, device, key))
                val surface = root.getChildAt(0)
                val toggle = a.hudControllerForQa().hudContainer()
                val letter = android.view.KeyEvent.KEYCODE_A
                focus(surface); assertTrue(send(letter, 0))
                fun hotH(action: Int) = a.dispatchKeyEvent(android.view.KeyEvent(0, 5, action,
                    android.view.KeyEvent.KEYCODE_H, 0, android.view.KeyEvent.META_CTRL_ON or
                        android.view.KeyEvent.META_ALT_ON, 1, android.view.KeyEvent.KEYCODE_H))
                assertTrue(hotH(0)); assertTrue(hotH(1)); assertTrue(toggle.hasFocus())
                send(letter, 1, device = 2); assertEquals(1, c.seen.size)
                assertTrue(send(letter, 1)); assertEquals(listOf("PRESS", "RELEASE"), c.seen.map { it.action().name })
                val tab = android.view.KeyEvent.KEYCODE_TAB
                focus(toggle); send(tab, 0); focus(surface); send(tab, 1)
                assertEquals(2, c.seen.size)
                c.accept = false; send(letter, 0); c.accept = true; send(letter, 1)
                assertEquals(2, c.seen.size)
                send(letter, 0); send(letter, 0, repeat = 1)
                assertEquals(4, c.seen.size)
                val replacement = RecordingChannel(); s.activeChannel = replacement
                send(letter, 1)
                assertEquals(4, c.seen.size); assertTrue(replacement.seen.isEmpty())
            }
        } finally { ExecutionSessionRegistry.unregister(id, s); s.close() }
    }

    @Test
    @Config(qualifiers = "zh-rCN-w800dp-h360dp-land-mdpi")
    fun openingHostMenuDismissesGuestKeyboardAndNeverTogglesItBackOn() {
        val id = "desktop-menu-ime"
        val session = TestDesktopSession(umlDisplayMatrix()).apply { activeChannel = RecordingChannel() }
        ExecutionSessionRegistry.register(id, session)
        try {
            Robolectric.buildActivity(DesktopActivity::class.java, desktopIntent(id)).setup().use { ctrl ->
                val host = ctrl.get()
                val ime = host.getSystemService(android.view.inputmethod.InputMethodManager::class.java)!!
                val input = shadowOf(ime)
                ime.showSoftInput(host.window.decorView, 0)
                assertTrue(input.isSoftInputVisible)
                repeat(2) {
                    host.chooseDesktopAction("窗口快捷键", arrayOf("切换窗口")) {}
                    shadowOf(Looper.getMainLooper()).idle()
                    assertFalse(input.isSoftInputVisible)
                }
            }
        } finally {
            ExecutionSessionRegistry.unregister(id, session)
            session.close()
        }
    }

    @Test fun deliveredKeysSettleOnceOnTerminalOverlayAndNativeWindowHandoff() {
        val id = "desktop-window-keys"
        val s = TestDesktopSession(umlDisplayMatrix())
        val ch = RecordingChannel()
        s.activeChannel = ch; s.epoch = 7
        ExecutionSessionRegistry.register(id, s)
        val intent = desktopIntent(id).putExtra(DesktopLaunchIntent.EXTRA_BRIDGE_TOKEN, "host-test-token")
        try {
            Robolectric.buildActivity(DesktopActivity::class.java, intent).setup().use { ctrl ->
                val a = ctrl.get()
                val surface = (a.topBarView().parent as ViewGroup).getChildAt(0)
                fun refocus() { surface.isFocusableInTouchMode = true; assertTrue(surface.requestFocus()) }
                val control = android.view.KeyEvent.KEYCODE_CTRL_LEFT
                val alt = android.view.KeyEvent.KEYCODE_ALT_LEFT
                val mods = android.view.KeyEvent.META_CTRL_ON or android.view.KeyEvent.META_ALT_ON
                fun ev(action: Int, key: Int, meta: Int = 0) = android.view.KeyEvent(1, 2, action, key, 0, meta, 3, key)
                fun chord(key: Int) {
                    refocus()
                    assertTrue(a.dispatchKeyEvent(ev(0, control, android.view.KeyEvent.META_CTRL_ON)))
                    assertTrue(a.dispatchKeyEvent(ev(0, alt, mods)))
                    assertTrue(a.dispatchKeyEvent(ev(0, key, mods)))
                }
                fun paired() {
                    val expected = listOf(DesktopKeyMapper.linuxCode(control), DesktopKeyMapper.linuxCode(alt)).sorted()
                    assertEquals(expected, ch.seen.filter { it.isPressed }.map { it.keyCode() }.sorted())
                    val released = ch.seen.filter { !it.isPressed }
                    assertEquals(expected, released.map { it.keyCode() }.sorted())
                    assertTrue(released.all { it.modifiers() == 0 })
                }
                chord(android.view.KeyEvent.KEYCODE_T)
                assertEquals(TerminalActivity::class.java.name, shadowOf(a).nextStartedActivity.component!!.className)
                paired() // before physical key-up in the next window
                a.onWindowFocusChanged(false); ctrl.pause().resume()
                a.dispatchKeyEvent(ev(1, control)); a.dispatchKeyEvent(ev(1, alt)); paired()

                ch.seen.clear(); chord(android.view.KeyEvent.KEYCODE_COMMA)
                paired() // real same-window OeDialogHost picker
                val letter = android.view.KeyEvent.KEYCODE_B
                fun typeB() { a.dispatchKeyEvent(ev(0, letter)); a.dispatchKeyEvent(ev(1, letter)) }
                typeB(); paired()
                val row = (a.topBarView().getChildAt(0) as HorizontalScrollView).getChildAt(0) as LinearLayout
                row.getChildAt(row.childCount - 1).performClick() // replace picker with real confirmation
                typeB(); paired() // old picker's dismissal must not unblock the new layer
                io.github.nyzeep.orchestella.ui.design.components.OeDialogHost.of(a)!!.dismiss()
                refocus(); ch.seen.clear(); typeB()
                assertEquals(listOf("PRESS", "RELEASE"), ch.seen.map { it.action().name })

                // Independent Android window receives the real UP. Focus loss, pause and late UP cannot duplicate it.
                ch.seen.clear(); refocus(); assertTrue(a.dispatchKeyEvent(ev(0, letter)))
                val dialog = android.app.Dialog(a)
                val received = mutableListOf<Int>()
                dialog.setOnKeyListener { _, key, e -> if (e.action == 1) received.add(key); true }
                dialog.show(); a.onWindowFocusChanged(false)
                assertTrue(dialog.dispatchKeyEvent(ev(1, letter))); assertEquals(listOf(letter), received)
                dialog.dismiss(); ctrl.pause().resume(); a.dispatchKeyEvent(ev(1, letter))
                assertEquals(listOf("PRESS", "RELEASE"), ch.seen.map { it.action().name })
                refocus(); ch.seen.clear(); assertTrue(a.dispatchKeyEvent(ev(0, letter)))
                s.epoch++; a.onWindowFocusChanged(false); ctrl.pause().resume()
                assertEquals(listOf("PRESS"), ch.seen.map { it.action().name })
                refocus(); ch.seen.clear(); ch.accept = false
                a.dispatchKeyEvent(ev(0, letter)); ch.accept = true; a.onWindowFocusChanged(false)
                assertTrue(ch.seen.isEmpty())
            }
        } finally { ExecutionSessionRegistry.unregister(id, s); s.close() }
    }

    @Test
    fun enabledGlassIsBoundedL0AndResizeImmediatelyReplacesTheHighlightWithSolid() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val store = io.github.nyzeep.orchestella.ui.theme.ThemeStore(app)
        store.setUiGlassMode("always")
        try {
            // Observe the ordinary shell before SurfaceView negotiates a real first size.
            Robolectric.buildActivity(DesktopActivity::class.java, desktopIntent("material")).create().use { ctrl ->
                val activity = ctrl.get()
                val shell = activity.topBarView()
                val root = shell.parent as FrameLayout
                assertEquals(2, root.childCount)
                assertTrue(root.getChildAt(0) is WaylandSurfaceView)
                assertTrue((shell.layoutParams as FrameLayout.LayoutParams).gravity and android.view.Gravity.BOTTOM != 0)
                val l0 = (shell.background as GradientDrawable).colors!!
                assertEquals(245, android.graphics.Color.alpha(l0.last()))
                assertTrue(l0.first() != l0.last())
                root.layout(0, 0, 360, 720)
                root.layout(0, 0, 720, 360)
                val solid = (shell.background as GradientDrawable).colors!!
                assertEquals(255, android.graphics.Color.alpha(solid.last()))
                assertEquals(solid.first(), solid.last())
            }
        } finally { store.setUiGlassMode("auto") }
    }

    @Test
    fun hostChordConsumesBothHalvesOnlyOnceAndRestoresFocusOutsideTheGuest() {
        val instanceId = "desktop-island-shortcut"
        val key = android.view.KeyEvent.KEYCODE_H
        val mods = android.view.KeyEvent.META_CTRL_ON or android.view.KeyEvent.META_ALT_ON
        fun event(action: Int, repeat: Int, meta: Int) = android.view.KeyEvent(0, 0, action, key, repeat, meta)
        Robolectric.buildActivity(DesktopActivity::class.java, desktopIntent(instanceId)).setup().use { ctrl ->
            val host = ctrl.get()
            // A missing session intentionally shows the headless dialog; test canvas shortcuts after it is dismissed.
            io.github.nyzeep.orchestella.ui.design.components.OeDialogHost.of(host)!!.dismiss()
            val island = host.topBarView()
            val controls = island.getChildAt(0)
            val toggle = host.hudControllerForQa().hudContainer()
            repeat(5) {
                assertTrue(host.dispatchKeyEvent(event(0, 0, mods)))
                val visible = controls.visibility
                assertTrue(host.dispatchKeyEvent(event(0, 1, mods)))
                assertEquals(visible, controls.visibility)
                assertTrue(host.dispatchKeyEvent(event(1, 0, 0)))
            }
            assertEquals(View.GONE, controls.visibility)
            assertTrue(toggle.isFocusable)
            toggle.performClick()
            assertEquals(View.VISIBLE, controls.visibility)
            assertTrue(toggle.contentDescription.contains("收拢"))
        }
    }

    private class TestDesktopSession(
        private val matrix: CapabilityMatrix,
        private val profile: String? = null,
        private val verdict: UmlGpuCapabilityEvaluator.RuntimeVerdict? = null,
        private val liveDisplayStatus: String = "显示数据面不可用",
    ) : RuntimeOwnedSession {
        var activeChannel: io.github.nyzeep.orchestella.runtime.contract.DisplayChannel? = null
        var epoch = 0L
        override fun desktopTransportEpoch() = epoch
        override fun displayChannel() = activeChannel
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
