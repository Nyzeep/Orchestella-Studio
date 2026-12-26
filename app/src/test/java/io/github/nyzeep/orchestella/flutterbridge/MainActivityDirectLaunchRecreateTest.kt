package io.github.nyzeep.orchestella.flutterbridge

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.BuildConfig
import io.github.nyzeep.orchestella.DesktopActivity
import io.github.nyzeep.orchestella.DesktopEntryPolicy
import io.github.nyzeep.orchestella.ExecutionSession
import io.github.nyzeep.orchestella.ExecutionSessionRegistry
import io.github.nyzeep.orchestella.MainActivity
import io.github.nyzeep.orchestella.TerminalActivity
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.time.Clock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class MainActivityDirectLaunchRecreateTest {

    private class NoOpSession(private val graphics: Boolean = false) : ExecutionSession {
        private val out = ByteArrayOutputStream()
        override fun capabilityMatrix(): FullLinuxContract.CapabilityMatrix =
            if (graphics) FullLinuxContract.CapabilityMatrix.softwareVirtualizationWithGraphics()
            else FullLinuxContract.CapabilityMatrix.softwareVirtualizationBaseline()
        override fun waitFor(): Int = 0
        override fun terminalInput(): OutputStream = out
        override fun terminalOutput(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun controlInput(): OutputStream = out
        override fun controlOutput(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun close() = Unit
    }

    @Test
    fun mainActivityDirectLaunchSurvivesRecreateWithoutFlutterRedirectOrLostInstanceId() {
        ShadowBuild.setFingerprint("test-device")
        assertLaunchSurvivesRecreate(qa = false)
    }

    @Test
    fun w04ColdLaunchAppliesQaFlagsWithoutLegacyContentOrPermissionEvenAfterRecreate() {
        assumeTrue(BuildConfig.IS_ISOLATED_QA_BUILD)
        DesktopEntryPolicy.setQaDesktopEntryEnabled(false)
        DesktopEntryPolicy.setQaExperimentalZrleEnabled(false)
        try {
            assertLaunchSurvivesRecreate(qa = true)
            assertTrue(DesktopEntryPolicy.isQaDesktopEntryEnabled())
            assertTrue(DesktopEntryPolicy.isQaExperimentalZrleEnabled())
        } finally {
            DesktopEntryPolicy.setQaDesktopEntryEnabled(false)
            DesktopEntryPolicy.setQaExperimentalZrleEnabled(false)
        }
    }

    @Test
    fun failedQaLaunchReturnsToPrismWithoutLegacyContentOrPermission() {
        assumeTrue(BuildConfig.IS_ISOLATED_QA_BUILD)
        ShadowBuild.setFingerprint("test-device")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val intent = Intent(context, MainActivity::class.java)
            .putExtra("qa_enable_desktop_entry", false)
            .putExtra("action_launch_instance_id", "missing-test-instance")
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent)
        try {
            val activity = controller.setup().get()
            assertNoNativeUi(activity)
            var started: Intent? = null
            val deadlineNs = System.nanoTime() + 3_000_000_000L
            while (started == null && System.nanoTime() < deadlineNs) {
                shadowOf(Looper.getMainLooper()).idle()
                started = shadowOf(activity).nextStartedActivity
                if (started == null) Thread.sleep(15)
            }
            assertEquals(OrchestellaFlutterActivity::class.java.name, started?.component?.className)
            assertTrue(activity.isFinishing)
            assertNoNativeUi(activity)
        } finally {
            runCatching { controller.pause().stop().destroy() }
        }
    }

    @Test
    fun taskHistoryDoesNotReplayExplicitOrSavedLaunchOrForwardGrants() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (legacy in listOf(false, true)) {
            val entry = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra("action_launch_instance_id", "old-guest")
            val state = Bundle().apply {
                if (legacy) putString("pending_direct_launch_instance_id_v1", "old-guest")
                else putBundle("prism_handoff_v1", FlutterShellConfig.save(
                    FlutterShellConfig.Launch(FlutterShellConfig.Kind.INSTANCE, "old-guest"),
                ))
            }
            val controller = Robolectric.buildActivity(MainActivity::class.java, entry)
            try {
                assertPrism(controller.create(state).get())
                assertNull(FlutterShellConfig.consume(entry))
            } finally {
                controller.destroy()
            }
        }
    }

    @Test
    fun noInstanceNotificationDeepLinkAndStaleRoutesOpenOnlyPrism() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (entry in listOf(
            Intent(),
            Intent().addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            Intent(Intent.ACTION_VIEW, Uri.parse("orchestella://workspace"))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).putExtra("bridgeToken", "ignore"),
            Intent().putExtra("action_launch_instance_id", "  "),
            Intent().putExtra(FlutterShellConfig.EXTRA_FORCE_LEGACY_SHELL, true)
                .putExtra(FlutterShellConfig.EXTRA_LEGACY_ROUTE, "config"),
        )) {
            val controller = Robolectric.buildActivity(MainActivity::class.java, entry.setClass(context, MainActivity::class.java))
            try {
                val activity = controller.create().get()
                assertPrism(activity)
            } finally {
                controller.destroy()
            }
        }
    }

    @Test
    fun policyOnlyRequestsApplyBothEnableAndDisableBeforeOpeningPrism() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        try {
            for (enabled in listOf(true, false)) {
                val entry = Intent(context, MainActivity::class.java)
                    .putExtra(FlutterShellConfig.EXTRA_FORCE_LEGACY_SHELL, true)
                    .putExtra("qa_enable_desktop_entry", enabled)
                val controller = Robolectric.buildActivity(MainActivity::class.java, entry)
                try {
                    val activity = controller.create().get()
                    assertEquals(enabled && BuildConfig.IS_ISOLATED_QA_BUILD, DesktopEntryPolicy.isQaDesktopEntryEnabled())
                    assertPrism(activity)
                } finally {
                    controller.destroy()
                }
            }
        } finally {
            DesktopEntryPolicy.setQaDesktopEntryEnabled(false)
        }
    }

    @Test
    fun newIntentCanReplacePendingLaunchWithPolicyOnlyAction() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val entry = Intent(context, MainActivity::class.java).putExtra("action_launch_instance_id", "missing")
        val controller = Robolectric.buildActivity(MainActivity::class.java, entry)
        try {
            val activity = controller.create().get()
            controller.newIntent(Intent(context, MainActivity::class.java)
                .putExtra("qa_enable_experimental_zrle", true)
                .putExtra("qa_force_raw_fallback", true))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(BuildConfig.IS_ISOLATED_QA_BUILD, DesktopEntryPolicy.isQaExperimentalZrleEnabled())
            assertEquals(BuildConfig.IS_ISOLATED_QA_BUILD, DesktopEntryPolicy.isQaForceRawFallbackEnabled())
            assertPrism(activity)
        } finally {
            controller.destroy()
            DesktopEntryPolicy.setQaExperimentalZrleEnabled(false)
            DesktopEntryPolicy.setQaForceRawFallbackEnabled(false)
        }
    }

    @Test
    fun dedicatedQaDesktopIntentKeepsPriorityOverIncidentalInstanceId() {
        assumeTrue(BuildConfig.IS_ISOLATED_QA_BUILD)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val files = context.filesDir.toPath()
        val store = InstanceLifecycle.FileStore(files.resolve("instances"))
        val instance = InstanceLifecycle.Controller(store, Clock.systemUTC()).create(
            InstanceLifecycle.DistroReference("debian", "13"), files.resolve("desktop-test.raw"),
        )
        ExecutionSessionRegistry.register(instance.id(), NoOpSession(graphics = true))
        try {
            for (enabled in listOf(false, true)) {
                val entry = Intent(context, MainActivity::class.java)
                    .putExtra("qa_enable_desktop_entry", enabled)
                    .putExtra("qa_open_desktop_instance_id", instance.id())
                    .putExtra("action_launch_instance_id", "incidental-test-instance")
                val controller = Robolectric.buildActivity(MainActivity::class.java, entry)
                try {
                    val activity = controller.setup().get()
                    assertNoNativeUi(activity)
                    if (enabled) {
                        val desktop = awaitDestination(activity)
                        assertEquals(DesktopActivity::class.java.name, desktop.component?.className)
                        assertEquals(instance.id(), desktop.getStringExtra("instanceId"))
                        assertTrue(activity.isFinishing)
                    } else {
                        assertPrism(activity)
                    }
                    assertNull(shadowOf(activity).peekNextStartedActivity())
                } finally {
                    runCatching { controller.pause().stop().destroy() }
                }
            }
        } finally {
            DesktopEntryPolicy.setQaDesktopEntryEnabled(false)
            ExecutionSessionRegistry.unregister(instance.id())
        }
    }

    @Test
    fun missingInstancesAndFailedStandaloneQaRequestsReturnToPrism() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (extra in listOf(null, "qa_launch_standalone_uml_alpine", "qa_launch_standalone_uml_debian")) {
            val entry = Intent(context, MainActivity::class.java)
                .putExtra("action_launch_instance_id", "missing-test-instance")
                .putExtra(FlutterShellConfig.EXTRA_FORCE_LEGACY_SHELL, true)
            if (extra != null) entry.putExtra(extra, true)
            val controller = Robolectric.buildActivity(MainActivity::class.java, entry)
            try {
                val activity = controller.setup().get()
                assertNoNativeUi(activity)
                assertEquals(OrchestellaFlutterActivity::class.java.name, awaitDestination(activity).component?.className)
                assertTrue(activity.isFinishing)
                assertNull(shadowOf(activity).peekNextStartedActivity())
            } finally {
                runCatching { controller.pause().stop().destroy() }
            }
        }
    }

    private fun awaitDestination(activity: MainActivity): Intent {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            shadowOf(activity).nextStartedActivity?.let { return it }
            Thread.sleep(15)
        }
        throw AssertionError("Launch bridge did not finish")
    }

    private fun assertPrism(activity: MainActivity) {
        assertNoNativeUi(activity)
        val started = requireNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals(OrchestellaFlutterActivity::class.java.name, started.component?.className)
        assertEquals(FlutterShellConfig.ACTION_OPEN_FLUTTER_WORKSTATION, started.action)
        assertNull(started.extras)
        assertNull(started.data)
        assertEquals(0, started.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertNull(shadowOf(activity).peekNextStartedActivity())
        assertTrue(activity.isFinishing)
    }

    @Test
    fun launcherStillOpensPrismWithAnObsoleteLegacyPreference() {
        ShadowBuild.setFingerprint("test-device")
        val context = ApplicationProvider.getApplicationContext<Context>()
        FlutterShellConfig.setEnabled(context, false)
        val intent = Intent(Intent.ACTION_MAIN).setClass(context, MainActivity::class.java)
            .addCategory(Intent.CATEGORY_LAUNCHER)
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent)
        try {
            val activity = controller.create().get()
            assertEquals(
                OrchestellaFlutterActivity::class.java.name,
                shadowOf(activity).nextStartedActivity?.component?.className,
            )
            assertNoNativeUi(activity)
        } finally {
            runCatching { controller.destroy() }
        }
    }

    private fun assertNoNativeUi(activity: MainActivity) {
        assertNull("Launch-only must not inflate a legacy layout or Compose shell", shadowOf(activity).contentView)
        assertNull("Launch-only must not request notification permission", shadowOf(activity).lastRequestedPermission)
    }

    private fun assertLaunchSurvivesRecreate(qa: Boolean) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        FlutterShellConfig.setEnabled(context, true)

        val files = context.filesDir.toPath()
        val store = InstanceLifecycle.FileStore(files.resolve("instances"))
        val instance = InstanceLifecycle.Controller(store, Clock.systemUTC()).create(
            InstanceLifecycle.DistroReference("debian", "13"),
            files.resolve("recreate-launch.raw"),
        )
        ExecutionSessionRegistry.register(instance.id(), NoOpSession())
        assertEquals(instance.id(), store.load(instance.id()).id())

        val intent = Intent(context, MainActivity::class.java)
            .putExtra("action_launch_instance_id", instance.id())
        if (qa) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                .putExtra(FlutterShellConfig.EXTRA_FORCE_LEGACY_SHELL, true)
                .putExtra("qa_enable_desktop_entry", true)
                .putExtra("qa_enable_experimental_zrle", true)
        }

        val controller = Robolectric.buildActivity(MainActivity::class.java, intent)
        try {
            val firstActivity = controller.create().start().resume().get()
            assertNoNativeUi(firstActivity)
            assertNotEquals(
                "Initial MainActivity with direct-launch extras must not redirect to Flutter",
                OrchestellaFlutterActivity::class.java.name,
                shadowOf(firstActivity).peekNextStartedActivity()?.component?.className,
            )

            controller.recreate()
            val recreatedActivity = controller.get()
            assertNoNativeUi(recreatedActivity)
            assertNotEquals(
                "Recreated MainActivity must not redirect to OrchestellaFlutterActivity after removeExtra",
                OrchestellaFlutterActivity::class.java.name,
                shadowOf(recreatedActivity).peekNextStartedActivity()?.component?.className,
            )

            var launchedTerminalIntent: Intent? = null
            val deadlineNs = System.nanoTime() + 3_000_000_000L
            while (System.nanoTime() < deadlineNs) {
                shadowOf(Looper.getMainLooper()).idle()
                val candidate = shadowOf(recreatedActivity).nextStartedActivity
                    ?: shadowOf(firstActivity).nextStartedActivity
                if (candidate != null) {
                    assertNotEquals(
                        "MainActivity must never redirect to OrchestellaFlutterActivity during direct launch",
                        OrchestellaFlutterActivity::class.java.name,
                        candidate.component?.className,
                    )
                    if (candidate.component?.className == TerminalActivity::class.java.name) {
                        launchedTerminalIntent = candidate
                        break
                    }
                }
                Thread.sleep(15)
            }

            assertNotNull(
                "Pending action_launch_instance_id must survive recreate() and launch TerminalActivity",
                launchedTerminalIntent,
            )
            assertEquals(instance.id(), launchedTerminalIntent?.getStringExtra("instanceId"))
            while (!firstActivity.isFinishing && !recreatedActivity.isFinishing &&
                System.nanoTime() < deadlineNs
            ) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(15)
            }
            assertTrue("The launch bridge must not remain on the terminal's back stack",
                firstActivity.isFinishing || recreatedActivity.isFinishing)
            assertNull(shadowOf(recreatedActivity).peekNextStartedActivity())
            assertNull(shadowOf(firstActivity).peekNextStartedActivity())
            assertNoNativeUi(firstActivity)
            assertNoNativeUi(recreatedActivity)
        } finally {
            runCatching { controller.pause().stop().destroy() }
            shadowOf(Looper.getMainLooper()).idle()
            ExecutionSessionRegistry.unregister(instance.id())
        }
    }
}
