package io.github.nyzeep.orchestella.flutterbridge

import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.BuildConfig
import io.github.nyzeep.orchestella.DesktopEntryPolicy
import io.github.nyzeep.orchestella.ExecutionSession
import io.github.nyzeep.orchestella.ExecutionSessionRegistry
import io.github.nyzeep.orchestella.MainActivity
import io.github.nyzeep.orchestella.TerminalActivity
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

    private class NoOpSession : ExecutionSession {
        private val out = ByteArrayOutputStream()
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
    fun explicitLegacyQaFixtureStillMountsNativeContent() {
        assumeTrue(BuildConfig.IS_ISOLATED_QA_BUILD)
        ShadowBuild.setFingerprint("test-device")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val intent = Intent(context, MainActivity::class.java)
            .putExtra("qa_enable_desktop_entry", false)
            .putExtra("action_launch_instance_id", "missing-test-instance")
            .putExtra(FlutterShellConfig.EXTRA_FORCE_LEGACY_SHELL, true)
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent)
        try {
            val activity = controller.create().get()
            assertNotNull(shadowOf(activity).contentView)
            assertNull(shadowOf(activity).peekNextStartedActivity())
        } finally {
            runCatching { controller.destroy() }
        }
    }

    @Test
    fun dedicatedQaDesktopIntentKeepsPriorityOverIncidentalInstanceId() {
        assumeTrue(BuildConfig.IS_ISOLATED_QA_BUILD)
        ShadowBuild.setFingerprint("test-device")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val intent = Intent(context, MainActivity::class.java)
            .putExtra("qa_enable_desktop_entry", false)
            .putExtra("qa_open_desktop_instance_id", "desktop-test-instance")
            .putExtra("action_launch_instance_id", "incidental-test-instance")
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent)
        try {
            val activity = controller.create().get()
            assertNotNull(shadowOf(activity).contentView)
            assertNull(shadowOf(activity).peekNextStartedActivity())
            assertTrue(activity.intent.hasExtra("action_launch_instance_id"))
        } finally {
            runCatching { controller.destroy() }
        }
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

        val intent = Intent(context, MainActivity::class.java)
            .putExtra("action_launch_instance_id", instance.id())
        if (qa) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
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
