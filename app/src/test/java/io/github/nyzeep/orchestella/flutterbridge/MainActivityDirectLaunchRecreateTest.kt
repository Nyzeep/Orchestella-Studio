package io.github.nyzeep.orchestella.flutterbridge

import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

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

        val controller = Robolectric.buildActivity(MainActivity::class.java, intent)
        try {
            val firstActivity = controller.create().start().resume().get()
            assertNotEquals(
                "Initial MainActivity with direct-launch extras must not redirect to Flutter",
                OrchestellaFlutterActivity::class.java.name,
                shadowOf(firstActivity).peekNextStartedActivity()?.component?.className,
            )

            controller.recreate()
            val recreatedActivity = controller.get()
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
        } finally {
            runCatching { controller.pause().stop().destroy() }
            shadowOf(Looper.getMainLooper()).idle()
            ExecutionSessionRegistry.unregister(instance.id())
        }
    }
}
