package io.github.nyzeep.orchestella

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.graphics.Insets
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.flutterbridge.OrchestellaFlutterActivity
import io.github.nyzeep.orchestella.flutterbridge.WorkstationRoute
import io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract.InstanceExecutionIdentity
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.CapabilityMatrix
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.runtime.contract.StorageContract.RootVolumeFormat
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.terminal.MultiTerminalSessionManager
import io.github.nyzeep.orchestella.terminal.TerminalDrawerPanel
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.time.Clock
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w640dp-h360dp-mdpi")
class TerminalActivitySettingsTest {
    @Test fun toolchainDraftIsConsumedOnceOnlyForItsRequestedGuest() {
        val command = DevToolchainCard.commandFor("void")
        fun request() = terminalIntent("selected").putExtra(TerminalActivity.EXTRA_COMMAND_DRAFT, command)
        val fresh = request()
        assertEquals(command, TerminalActivity.takeCommandDraft(fresh, "selected"))
        assertNull(TerminalActivity.takeCommandDraft(fresh, "selected"))
        assertNull(TerminalActivity.takeCommandDraft(request(), "restored"))
        assertNull(TerminalActivity.takeCommandDraft(request(), null))
        assertNull(TerminalActivity.takeCommandDraft(
            terminalIntent(null).putExtra(TerminalActivity.EXTRA_COMMAND_DRAFT, command), "selected"))
    }

    @Test
    fun advancedSettingsOpensFromTheDrawerWithoutFinishingTheTerminal() {
        Robolectric.buildActivity(TerminalActivity::class.java).setup().use { controller ->
            val terminal = controller.get()
            val drawer = terminal.drawer()
            drawer.openDrawer(GravityCompat.END, false)

            advancedSettingsButton(drawer).performClick()

            val intent = shadowOf(terminal).nextStartedActivity
            assertEquals(OrchestellaFlutterActivity::class.java.name, intent.component?.className)
            assertEquals(listOf("system", null), WorkstationRoute.take(intent))
            assertNull(WorkstationRoute.take(intent))
            assertFalse(terminal.isFinishing)
        }
    }

    @Test
    fun advancedSettingsKeepsAFullTouchTargetInAShortWindowWithTheKeyboardOpen() {
        val instanceId = createUmlInstance("full-smp-arm64").id()
        val session = TestRuntime(CapabilityMatrix.userModeKernelBaseline())
        ExecutionSessionRegistry.register(instanceId, session)
        try {
            Robolectric.buildActivity(TerminalActivity::class.java, terminalIntent(instanceId)).setup().use { controller ->
                val drawer = controller.get().drawer()
                val panel = drawer.getChildAt(1) as TerminalDrawerPanel
                val insets = WindowInsetsCompat.Builder()
                    .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 24, 0, 0))
                    .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, 232))
                    .build()
                ViewCompat.dispatchApplyWindowInsets(panel, insets)
                drawer.openDrawer(GravityCompat.END, false)
                drawer.measure(
                    View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                )
                drawer.layout(0, 0, 640, 360)

                val visibleTarget = Rect()
                assertTrue(advancedSettingsButton(panel).getGlobalVisibleRect(visibleTarget))
                assertTrue("visible target: $visibleTarget", visibleTarget.width() >= 48 && visibleTarget.height() >= 48)
                assertTrue(visibleTarget.top >= 24)
                assertTrue(visibleTarget.bottom <= 360 - 232)
            }
        } finally {
            ExecutionSessionRegistry.unregister(instanceId, session)
            MultiTerminalSessionManager.getInstance().closeAllSessions(instanceId)
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-mdpi")
    fun drawerShowsFullUmlProfileAndKeepsSecondarySessionRowVisibleWithIme() {
        val instanceId = createUmlInstance("full-smp-arm64").id()
        val session = TestRuntime(CapabilityMatrix.userModeKernelBaseline())
        ExecutionSessionRegistry.register(instanceId, session)
        val workspace = requireNotNull(PersistentTerminalSessionPool.getInstance().getHolder(instanceId).workspace())
        val manager = workspace.tabs
        val first = manager.getPrimarySession(instanceId)
        val second = workspace.adopt(TestRuntime(CapabilityMatrix.userModeKernelBaseline()))
        assertTrue(manager.switchActiveSession(instanceId, first.sessionId))
        try {
            Robolectric.buildActivity(TerminalActivity::class.java, terminalIntent(instanceId)).setup().use { controller ->
                val drawer = controller.get().drawer()
                val chipText = "UML 独立内核 · 终端 1"
                val chip = textViewsWith(drawer.getChildAt(0), chipText).single()
                assertEquals(chipText, chip.text.toString())
                assertTrue(chip.contentDescription.startsWith("UML 独立内核（完整档 SMP），终端 1，"))
                val panel = drawer.getChildAt(1) as TerminalDrawerPanel
                val insets = WindowInsetsCompat.Builder()
                    .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 36, 0, 0))
                    .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, 290))
                    .build()
                ViewCompat.dispatchApplyWindowInsets(panel, insets)
                drawer.openDrawer(GravityCompat.END, false)
                drawer.measure(
                    View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                )
                drawer.layout(0, 0, 360, 800)
                shadowOf(Looper.getMainLooper()).idle()

                val identity = textViewsWith(panel, "UML 独立内核（完整档 SMP）").single()
                val identityRect = Rect()
                assertTrue(identity.getGlobalVisibleRect(identityRect))
                assertTrue(identityRect.top >= 36 && identityRect.bottom <= 800 - 290)

                val firstMatches = ArrayList<View>()
                val secondMatches = ArrayList<View>()
                panel.findViewsWithText(firstMatches, "切换到会话 ${first.title}", View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                panel.findViewsWithText(secondMatches, "切换到会话 ${second.title}", View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                assertEquals("first session row must be visible with IME open", 1, firstMatches.size)
                assertEquals("second session row must be visible with IME open", 1, secondMatches.size)
                val secondRect = Rect()
                assertTrue(secondMatches.single().getGlobalVisibleRect(secondRect))
                assertTrue("second row height too small: $secondRect", secondRect.height() >= 32)
            }
        } finally {
            ExecutionSessionRegistry.unregister(instanceId, session)
            manager.closeAllSessions(instanceId)
        }
    }

    @Test
    fun drawerSeparatesLiveRuntimeFromDisconnectedTerminalAndSavedProfile() {
        val instanceId = createUmlInstance("fast-up-arm64").id()
        val session = TestRuntime(CapabilityMatrix.softwareVirtualizationBaseline())
        ExecutionSessionRegistry.register(instanceId, session)
        try {
            Robolectric.buildActivity(TerminalActivity::class.java, terminalIntent(instanceId)).setup().use { controller ->
                val drawer = controller.get().drawer()
                drawer.openDrawer(GravityCompat.END, false)
                val panel = drawer.getChildAt(1)
                assertEquals(1, textViewsWith(panel, "QEMU 软件模拟").size)
                assertTrue(textViewsWith(panel, "UML 独立内核").isEmpty())

                session.disconnectTerminal()
                awaitText(panel, "QEMU 软件模拟 · 终端已断开")
                assertTrue(ExecutionSessionRegistry.unregister(instanceId, session))
                awaitText(panel, "已保存 · UML 独立内核（快启档）")
                assertTrue(textViewsWith(panel, "QEMU 软件模拟").isEmpty())

                val recovered = TestRuntime(CapabilityMatrix.userModeKernelBaseline(), "full-smp-arm64")
                ExecutionSessionRegistry.register(instanceId, recovered)
                controller.newIntent(terminalIntent(instanceId))
                assertEquals(1, textViewsWith(panel, "UML 独立内核（完整档 SMP）").size)
                assertTrue(textViewsWith(panel, "已保存").isEmpty())
            }
        } finally {
            ExecutionSessionRegistry.unregister(instanceId)
            MultiTerminalSessionManager.getInstance().closeAllSessions(instanceId)
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-mdpi")
    fun selectedSessionIdentitySurvivesSwitchingInstancesAndRecreatingTheTerminal() {
        val umlId = createUmlInstance("fast-up-arm64").id()
        ExecutionSessionRegistry.register(umlId, TestRuntime(CapabilityMatrix.userModeKernelBaseline()))
        val workspace = requireNotNull(PersistentTerminalSessionPool.getInstance().getHolder(umlId).workspace())
        val manager = workspace.tabs
        workspace.adopt(TestRuntime(CapabilityMatrix.userModeKernelBaseline())).title = "诊断会话"
        assertTrue(manager.switchActiveSession(umlId, manager.getPrimarySession(umlId).sessionId))
        var secondId: String? = null
        try {
            Robolectric.buildActivity(TerminalActivity::class.java, terminalIntent(null)).setup().use { controller ->
                val drawer = controller.get().drawer()
                awaitText(drawer.getChildAt(0), "UML 快启 · 终端 1")
                drawer.openDrawer(GravityCompat.END, false)
                drawer.measure(
                    View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                )
                drawer.layout(0, 0, 360, 800)
                val sessionRows = ArrayList<View>()
                drawer.getChildAt(1).findViewsWithText(
                    sessionRows, "切换到会话 诊断会话", View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION,
                )
                val umlRow = sessionRows.single()
                assertTrue(umlRow.performClick())
                assertChip(controller.get(), "UML 快启 · 诊断会话")

                val avfId = createInstance(ExecutionStrategy.HARDWARE_VIRTUALIZATION, null).id()
                secondId = avfId
                ExecutionSessionRegistry.register(avfId, TestRuntime(CapabilityMatrix.hardwareVirtualizationBaseline()))
                controller.newIntent(terminalIntent(avfId))
                umlRow.performClick()
                assertChip(controller.get(), "AVF 硬件 · 终端 1")
                val avfDrawer = controller.get().drawer()
                avfDrawer.openDrawer(GravityCompat.END, false)
                assertEquals(1, textViewsWith(avfDrawer.getChildAt(1), "AVF 硬件虚拟化").size)
                assertTrue(textViewsWith(avfDrawer.getChildAt(1), "UML 独立内核").isEmpty())

                controller.newIntent(terminalIntent(umlId))
                assertChip(controller.get(), "UML 快启 · 诊断会话")
                controller.newIntent(terminalIntent(null))
                controller.recreate()
                assertChip(controller.get(), "UML 快启 · 诊断会话")

                controller.newIntent(terminalIntent("terminal-no-saved-record"))
                val missingDrawer = controller.get().drawer()
                missingDrawer.openDrawer(GravityCompat.END, false)
                assertEquals(1, textViewsWith(missingDrawer.getChildAt(1), "运行引擎待确认").size)
            }
        } finally {
            for (id in listOfNotNull(umlId, secondId)) {
                ExecutionSessionRegistry.unregister(id)
                manager.closeAllSessions(id)
            }
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-mdpi")
    fun drawerRefreshesLiveUmlGpuVerdictTransitionsOnOpenAndResume() {
        val instanceId = createUmlInstance("full-smp-arm64").id()
        val umlDisplayMatrix = CapabilityMatrix.from(
            io.github.nyzeep.orchestella.runtime.contract.SessionCapabilities.builder(
                ExecutionStrategy.USER_MODE_KERNEL,
            )
                .terminal(true)
                .bridge(true)
                .display(io.github.nyzeep.orchestella.runtime.contract.SessionCapabilities.DisplayTransport.RFB)
                .build(),
        )
        val preLaunch = io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator.evaluatePreLaunch(
            true, true, true, "vulkan-zink", true, "Adreno Vulkan 1.3",
        )
        val pendingVerdict = io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator.evaluateRuntime(
            preLaunch, true, null,
        )
        val activeVerdict = io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator.evaluateRuntime(
            preLaunch,
            true,
            io.github.nyzeep.orchestella.runtime.capability.UmlGpuRuntimeReceipt(
                "vulkan-zink", "4.5", "1.3.275", true, "", true, true,
            ),
        )
        val fallbackVerdict = io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator.evaluateRuntime(
            preLaunch,
            true,
            io.github.nyzeep.orchestella.runtime.capability.UmlGpuRuntimeReceipt(
                "lavapipe", "4.5", "1.3.0", true, "NONE", true, true,
            ),
        )
        val session = TestRuntime(umlDisplayMatrix, "full-smp-arm64", pendingVerdict)
        ExecutionSessionRegistry.register(instanceId, session)
        try {
            Robolectric.buildActivity(TerminalActivity::class.java, terminalIntent(instanceId)).setup().use { controller ->
                val drawer = controller.get().drawer()
                drawer.measure(
                    View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                )
                drawer.layout(0, 0, 360, 800)
                drawer.openDrawer(GravityCompat.END, false)
                shadowOf(Looper.getMainLooper()).idle()
                val panel = drawer.getChildAt(1) as TerminalDrawerPanel
                assertTrue(textViewsWith(panel, "UML 独立内核（完整档 SMP） · 纯终端").isNotEmpty())
                assertTrue(textViewsWith(panel, "GPU 硬件加速").isEmpty())

                // Guest GPU probe completes asynchronously -> reopening drawer must immediately show Vulkan/Zink.
                drawer.closeDrawer(GravityCompat.END, false)
                session.gpuVerdict = activeVerdict
                drawer.openDrawer(GravityCompat.END, false)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(1, textViewsWith(panel, "GPU 硬件加速 (Vulkan/Zink)").size)

                // Runtime falls back to software renderer -> onResume must immediately drop GPU claim.
                session.gpuVerdict = fallbackVerdict
                controller.pause().resume()
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(1, textViewsWith(panel, "2D 回退 (llvmpipe)").size)
                assertTrue(textViewsWith(panel, "GPU 硬件加速").isEmpty())
            }
        } finally {
            ExecutionSessionRegistry.unregister(instanceId, session)
            MultiTerminalSessionManager.getInstance().closeAllSessions(instanceId)
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-mdpi")
    fun selectingViewBindsBeforeCloseAnimationAndFirstImeCommitGoesToLivePty() {
        val id = createUmlInstance("full-smp-arm64").id()
        val runtime = TestRuntime(CapabilityMatrix.userModeKernelBaseline())
        ExecutionSessionRegistry.register(id, runtime)
        val workspace = requireNotNull(PersistentTerminalSessionPool.getInstance().getHolder(id).workspace())
        val manager = workspace.tabs
        val other = TestRuntime(CapabilityMatrix.userModeKernelBaseline())
        val target = workspace.adopt(other)
        target.title = "合成测试会话"
        assertTrue(manager.switchActiveSession(id, manager.getPrimarySession(id).sessionId))
        try {
            Robolectric.buildActivity(TerminalActivity::class.java, terminalIntent(id)).setup().use { controller ->
                val host = controller.get()
                val drawer = host.drawer()
                val width = View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY)
                val height = View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY)
                drawer.openDrawer(GravityCompat.END, false)
                drawer.measure(width, height)
                drawer.layout(0, 0, 360, 800)
                shadowOf(Looper.getMainLooper()).idle()
                val rows = ArrayList<View>()
                drawer.getChildAt(1).findViewsWithText(rows, "切换到会话 " + target.title, View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                val holder = requireNotNull(PersistentTerminalSessionPool.getInstance().getHolder(id))
                val editor = requireNotNull(host.attachedTerminalView(holder))
                val before = runtime.acceptedInput.size()
                val stale = editor.onCreateInputConnection(android.view.inputmethod.EditorInfo())!!
                assertTrue(stale.setComposingText("xian", 1))
                assertTrue(rows.single().performClick())
                // Deliberately do not advance the main looper/settling drawer.
                assertEquals(target.sessionId, manager.getActiveSession(id).sessionId)
                assertTrue(target.screenModel !== holder.screenModel)
                assertTrue(target.screenModel === workspace.resolve(target).screenModel)
                assertTrue(host.attachedTerminalView(workspace.resolve(target)) === editor)
                assertFalse(stale.commitText("先", 1))
                assertTrue("IME target should be focused before drawer settles", editor.isFocused)
                assertTrue(editor.onCreateInputConnection(android.view.inputmethod.EditorInfo())!!.commitText("界", 1))
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                val first = "界".toByteArray(Charsets.UTF_8)
                while (other.acceptedInput.size() < first.size && System.nanoTime() < deadline) Thread.sleep(1)
                assertTrue(other.acceptedInput.toByteArray().contentEquals(first))
                assertEquals("original console cannot receive the new tab's commit", before, runtime.acceptedInput.size())
            }
        } finally {
            ExecutionSessionRegistry.unregister(id,runtime)
            manager.closeAllSessions(id)
            runtime.close()
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h320dp-mdpi")
    fun extremeImeHeightReclaimsDockRowAndKeepsInputAndAnHonestSessionEntry() {
        val id = createUmlInstance("full-smp-arm64").id()
        val runtime = TestRuntime(CapabilityMatrix.userModeKernelBaseline())
        ExecutionSessionRegistry.register(id,runtime)
        try {
            Robolectric.buildActivity(TerminalActivity::class.java,terminalIntent(id)).setup().use { c ->
                val host=c.get()
                val drawer=host.drawer()
                val root=drawer.getChildAt(0) as android.widget.LinearLayout
                val editor=requireNotNull(host.attachedTerminalView(PersistentTerminalSessionPool.getInstance().getHolder(id)))
                val w=View.MeasureSpec.makeMeasureSpec(360,View.MeasureSpec.EXACTLY)
                val h=View.MeasureSpec.makeMeasureSpec(320,View.MeasureSpec.EXACTLY)
                fun size(ime: Int) {
                    drawer.measure(w,h);drawer.layout(0,0,360,320)
                    val insets=WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.statusBars(),Insets.of(0,20,0,0))
                        .setInsets(WindowInsetsCompat.Type.ime(),Insets.of(0,0,0,ime))
                        .setVisible(WindowInsetsCompat.Type.ime(),ime>0).build()
                    ViewCompat.dispatchApplyWindowInsets(root,insets)
                    drawer.measure(w,h);drawer.layout(0,0,360,320)
                }
                // Canvas and the hidden classic TextView use different real font metrics.
                // Observe the selected renderer's own row metric; do not infer it from a hidden view.
                val rowHeight=ModernTerminalView::class.java.getDeclaredMethod("activeLineHeight").apply {
                    isAccessible=true
                }.invoke(editor) as Int
                size(220) // 80dp safe: share width, not the last 48dp of height.
                assertEquals(80,editor.height)
                assertTrue("visible height="+editor.height+" selected glyph row="+rowHeight,editor.height>=rowHeight)
                val matches=ArrayList<View>()
                root.findViewsWithText(matches,"紧凑会话入口",View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                val handle=matches.single()
                val hr=Rect();val tr=Rect()
                assertTrue(handle.getGlobalVisibleRect(hr) && editor.getGlobalVisibleRect(tr))
                assertTrue(hr.width()>=48 && hr.height()>=48 && !Rect.intersects(hr,tr))
                size(266) // only 34dp: do not claim a fictitious 48dp physical target.
                assertEquals(34,editor.height)
                assertTrue("visible height="+editor.height+" selected glyph row="+rowHeight,editor.height>=rowHeight)
                assertEquals(360,editor.width)
                assertFalse("side handle is not on screen",handle.isShown)
                val connection=editor.onCreateInputConnection(android.view.inputmethod.EditorInfo())!!
                val before=runtime.acceptedInput.size()
                assertTrue(connection.commitText("a",1))
                val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2)
                while(runtime.acceptedInput.size()==before && System.nanoTime()<deadline) Thread.sleep(1)
                assertEquals(listOf('a'.code.toByte()),runtime.acceptedInput.toByteArray().drop(before))
                val openAction=editor.createAccessibilityNodeInfo().actionList.single {
                    it.label?.toString()=="收起键盘并打开会话列表"
                }
                assertTrue(editor.performAccessibilityAction(openAction.id,null))
                drawer.closeDrawer(GravityCompat.END,false)
                assertTrue(host.onKeyUp(android.view.KeyEvent.KEYCODE_MENU,
                    android.view.KeyEvent(android.view.KeyEvent.ACTION_UP,android.view.KeyEvent.KEYCODE_MENU)))
                drawer.closeDrawer(GravityCompat.END,false)
                size(60) // roomy IME: return to a contiguous one-row dock.
                val dock=handle.parent as android.widget.LinearLayout
                val rail=(0 until dock.childCount).map { dock.getChildAt(it) }.filterIsInstance<MobileAuxiliaryKeyBar>().single()
                val chip=(0 until dock.childCount).map { dock.getChildAt(it) }.single { it!==rail && it!==handle }
                // The real chip may measure taller than 48 (font padding); the sibling row is not additive.
                assertTrue(rail.isShown && chip.isShown)
                assertEquals(48,rail.height)
                assertEquals(maxOf(chip.height,rail.height),dock.height)
                assertEquals(240,editor.height+dock.height)
                assertEquals(editor.bottom+root.paddingTop,dock.top)
                assertFalse("side handle is not on screen",handle.isShown)
                // On a 360dp handset the ordinal + engine text previously
                // clipped ALT and the entire final category down to a sliver.
                assertTrue("room for four keys and disclosure", rail.width >= 268)
                assertTrue(chip.contentDescription.contains("UML 独立内核"))
                assertTrue(chip.contentDescription.contains("终端 1"))
                val alt = textViewsWith(rail, "ALT").single()
                val visible = Rect()
                assertTrue(alt.getGlobalVisibleRect(visible))
                assertTrue("ALT: $visible", visible.width() >= 48)
                textViewsWith(rail, host.getString(R.string.terminal_rail_expand)).single().performClick()
                size(60)
                val functions = textViewsWith(rail, "功能").single()
                assertTrue(functions.getGlobalVisibleRect(visible))
                assertTrue("function category: $visible", visible.width() >= 48)
                assertEquals(96, rail.height)
                assertEquals(240,editor.height+dock.height)
                size(0)
                assertFalse(rail.isShown)
                assertTrue((chip as TextView).text.contains("UML"))
            }
        } finally {
            ExecutionSessionRegistry.unregister(id,runtime)
            MultiTerminalSessionManager.getInstance().closeAllSessions(id)
            runtime.close()
        }
    }

    private fun terminalIntent(instanceId: String?): Intent =
        Intent(ApplicationProvider.getApplicationContext(), TerminalActivity::class.java)
            .putExtra("instanceId", instanceId)

    private fun createUmlInstance(kernelProfile: String): InstanceLifecycle.Instance =
        createInstance(ExecutionStrategy.USER_MODE_KERNEL, kernelProfile)

    private fun createInstance(strategy: ExecutionStrategy, kernelProfile: String?): InstanceLifecycle.Instance {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val store = InstanceLifecycle.FileStore(app.filesDir.toPath().resolve("instances"))
        return InstanceLifecycle.Controller(store, Clock.systemUTC()).create(
            InstanceLifecycle.DistroReference("debian", "13"),
            app.filesDir.toPath().resolve("test-root.raw"),
            VmHardwareConfig.defaultConfig(),
            null,
            InstanceExecutionIdentity.explicit(strategy, RootVolumeFormat.RAW_SPARSE),
            kernelProfile,
        )
    }

    private fun textViewsWith(root: View, text: String): List<TextView> {
        val matches = ArrayList<View>()
        root.findViewsWithText(matches, text, View.FIND_VIEWS_WITH_TEXT)
        return matches.filterIsInstance<TextView>()
    }

    private fun assertChip(terminal: TerminalActivity, expected: String) {
        val matches = textViewsWith(terminal.drawer().getChildAt(0), expected)
        assertEquals(expected, matches.singleOrNull()?.text?.toString())
    }

    private fun awaitText(root: View, expected: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        val main = shadowOf(Looper.getMainLooper())
        do {
            main.idle()
            if (textViewsWith(root, expected).isNotEmpty()) return
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        fail("terminal never showed: $expected")
    }

    private class TestRuntime(
        private val matrix: CapabilityMatrix,
        private val profile: String? = null,
        @Volatile var gpuVerdict: io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator.RuntimeVerdict? = null,
    ) : RuntimeOwnedSession {
        private val console = PipedInputStream()
        private val guestOutput = PipedOutputStream(console)
        @Volatile private var running = true

        override fun capabilityMatrix() = matrix
        override fun kernelProfile() = profile
        override fun umlGpuRuntimeVerdict() = gpuVerdict
        override fun waitFor() = 0
        val acceptedInput = ByteArrayOutputStream()
        override fun terminalInput() = acceptedInput
        override fun terminalOutput() = console
        override fun controlInput() = ByteArrayOutputStream()
        override fun controlOutput() = InputStream.nullInputStream()
        override fun isRuntimeAlive() = running

        override fun stopRuntime(graceMs: Long): RuntimeProcessSupervisor.StopResult {
            close()
            return RuntimeProcessSupervisor.StopResult.CONFIRMED
        }

        fun disconnectTerminal() {
            guestOutput.close()
        }

        override fun close() {
            running = false
            disconnectTerminal()
            console.close()
        }
    }

    private fun advancedSettingsButton(root: View): View {
        val matches = ArrayList<View>()
        root.findViewsWithText(matches, "高级设置", View.FIND_VIEWS_WITH_TEXT)
        return matches.single()
    }

    private fun TerminalActivity.drawer(): DrawerLayout =
        findViewById<FrameLayout>(android.R.id.content).getChildAt(0) as DrawerLayout
}
