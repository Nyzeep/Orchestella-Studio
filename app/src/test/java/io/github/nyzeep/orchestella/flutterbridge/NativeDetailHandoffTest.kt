package io.github.nyzeep.orchestella.flutterbridge

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.InstanceDetailActivity
import io.github.nyzeep.orchestella.R
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig
import java.time.Clock
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class NativeDetailHandoffTest {
    private fun port(activity: Activity, store: InstanceLifecycle.FileStore) =
        AndroidWorkspaceHostPort(activity, store, { error("unexpected start") }, { _, _ -> error("unexpected stop") })

    @Test fun invalidOrMissingTargetDoesNotDispatchOrReportSuccess() {
        Robolectric.buildActivity(Activity::class.java).setup().use { source ->
            val activity = source.get()
            val host = port(activity, InstanceLifecycle.FileStore(activity.filesDir.toPath().resolve("instances")))
            for (route in listOf("instance_detail", "instance_detail:", "instance_detail:not-an-instance",
                "instance_detail:5c2a44cb-e550-4447-8855-d5155d628512")) {
                val result = host.openLegacyRoute(route)
                assertFalse("unexpected acceptance for '$route'", result.accepted)
                assertFalse(result.completed)
                assertEquals("INSTANCE_NOT_FOUND", result.errorCode)
                assertNull(shadowOf(activity).nextStartedActivity)
            }
        }
    }

    class UnavailableActivity : Activity() {
        override fun startActivity(intent: Intent) {
            throw ActivityNotFoundException("no handler")
        }
    }

    @Test fun rejectedDispatchDoesNotClaimTheDetailWasOpened() {
        Robolectric.buildActivity(UnavailableActivity::class.java).setup().use { source ->
            val activity = source.get()
            val files = activity.filesDir.toPath()
            val store = InstanceLifecycle.FileStore(files.resolve("instances"))
            val instance = InstanceLifecycle.Controller(store, Clock.systemUTC()).create(
                InstanceLifecycle.DistroReference("debian", "13"), files.resolve("unavailable.raw"))
            val result = port(activity, store).openLegacyRoute("instance_detail:${instance.id()}")
            assertFalse(result.accepted)
            assertFalse(result.completed)
            assertEquals("DETAIL_UNAVAILABLE", result.errorCode)
        }
    }

    @Test fun selectedSecondInstanceActuallyRendersInNativeDetail() {
        Robolectric.buildActivity(Activity::class.java).setup().use { source ->
            val activity = source.get()
            val files = activity.filesDir.toPath()
            val store = InstanceLifecycle.FileStore(files.resolve("instances"))
            val instances = InstanceLifecycle.Controller(store, Clock.systemUTC())
            fun create(host: String) = instances.create(InstanceLifecycle.DistroReference("debian", "13"),
                files.resolve("$host.raw"), VmHardwareConfig.defaultConfig(),
                InstanceUserConfig("root", InstanceUserConfig.defaultRoot().password(), true, host))
            val first = create("detail-first")
            val selected = create("detail-second")
            assertNotEquals(first.id(), selected.id())

            val outcome = port(activity, store).openLegacyRoute("instance_detail:${selected.id()}")
            assertTrue(outcome.accepted)
            val dispatched = requireNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(InstanceDetailActivity::class.java.name, dispatched.component?.className)
            Robolectric.buildActivity(InstanceDetailActivity::class.java, dispatched).create().start().visible().use {
                val detail = it.get()
                assertFalse("the target refused the selected identity", detail.isFinishing)
                assertEquals("ID: ${selected.id()} · root@detail-second",
                    detail.findViewById<TextView>(R.id.detail_instance_id).text.toString())
            }
        }
    }
}
