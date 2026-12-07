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
    @Test
    fun advancedSettingsOpensFromTheDrawerWithoutFinishingTheTerminal() {
        Robolectric.buildActivity(TerminalActivity::class.java).setup().use { controller ->
            val terminal = controller.get()
            val drawer = terminal.drawer()
            drawer.openDrawer(GravityCompat.END, false)

            advancedSettingsButton(drawer).performClick()

            val intent = shadowOf(terminal).nextStartedActivity
            assertEquals(SettingsSubActivity::class.java.name, intent.component?.className)
            assertEquals(SettingsSubActivity.SECTION_ADVANCED, intent.getStringExtra(SettingsSubActivity.EXTRA_SECTION))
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
        val manager = MultiTerminalSessionManager.getInstance()
        val first = manager.createSession(instanceId, "终端 1")
        val second = manager.createSession(instanceId, "终端 2")
        val session = TestRuntime(CapabilityMatrix.userModeKernelBaseline())
        ExecutionSessionRegistry.register(instanceId, session)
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
        val manager = MultiTerminalSessionManager.getInstance()
        manager.createSession(umlId, "终端 1")
        manager.createSession(umlId, "诊断会话")
        ExecutionSessionRegistry.register(umlId, TestRuntime(CapabilityMatrix.userModeKernelBaseline()))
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
        override fun terminalInput() = ByteArrayOutputStream()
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
