package io.github.nyzeep.orchestella.flutterbridge

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig
import java.nio.charset.StandardCharsets
import java.nio.file.Files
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

    @Test fun updatingSavedPortPreservesIdentityAndRequiresLanConfirmationAgain() {
        Robolectric.buildActivity(Activity::class.java).setup().use { source ->
            val activity = source.get()
            val store = InstanceLifecycle.FileStore(activity.filesDir.toPath().resolve("instances"))
            val host = port(activity, store)
            val id = InstanceLifecycle.Controller(store, Clock.systemUTC()).create(
                InstanceLifecycle.DistroReference("debian", "13"), activity.filesDir.toPath().resolve("ports.raw"),
            ).id()
            val add = PortForwardMutationRequest("add", id, null, PortProtocolValue.TCP, 4022, 22,
                "SSH", "127.0.0.1", false)
            assertTrue(host.addPortForward(add).completed)
            val saved = host.listPortForwards(id).single()
            assertFalse(saved.canToggle || saved.enabled)
            val update = add.copy(requestId = "edit", ruleId = saved.id, guestPort = 2200, description = "test")
            assertTrue(host.addPortForward(update).completed)
            val edited = host.listPortForwards(id).single()
            assertEquals(saved.id, edited.id)
            assertEquals(2200L, edited.guestPort)
            assertEquals("test", edited.description)
            assertEquals("LAN_EXPOSURE_UNCONFIRMED", host.addPortForward(update.copy(bindAddress = "0.0.0.0")).errorCode)
            assertEquals("RULE_NOT_FOUND", host.addPortForward(update.copy(ruleId = "missing")).errorCode)
            assertEquals("CONFLICT_HOST_PORT", host.addPortForward(add).errorCode)
            assertEquals(edited, host.listPortForwards(id).single())
        }
    }

    @Test fun changingAnSshLabelDoesNotRebindTheProfileOrResetAuthentication() {
        Robolectric.buildActivity(Activity::class.java).setup().use { source ->
            val activity = source.get()
            val host = port(activity, InstanceLifecycle.FileStore(activity.filesDir.toPath().resolve("instances")))
            val profile = SshProfileData("test-profile", "first", "localhost", 22, "dev",
                "AGENT_NONE", "first-instance", "", "")
            assertTrue(host.saveSshProfile(profile).completed)
            assertTrue(host.saveSshProfile(profile.copy(
                label = "renamed", authMode = "PASSWORD", instanceId = "second-instance",
            )).completed)
            val saved = host.listSshProfiles("first-instance").single()
            assertEquals("renamed", saved.label)
            assertEquals("AGENT_NONE", saved.authMode)
            assertEquals("first-instance", saved.instanceId)
            assertEquals("ssh dev@localhost", saved.cliCommand)
            assertTrue(host.listSshProfiles("second-instance").isEmpty())
            assertFalse(host.saveSshProfile(profile.copy(host = "invalid/path")).accepted)
            assertEquals(saved, host.listSshProfiles(null).single())
        }
    }

    @Test fun invalidOrMissingTargetDoesNotDispatchOrReportSuccess() {
        Robolectric.buildActivity(Activity::class.java).setup().use { source ->
            val activity = source.get()
            val host = port(activity, InstanceLifecycle.FileStore(activity.filesDir.toPath().resolve("instances")))
            for (route in listOf("instance_detail", "instance_detail:", "instance_detail:not-an-instance",
                "instance_detail:5c2a44cb-e550-4447-8855-d5155d628512")) {
                val result = host.openLegacyRoute(route)
                assertFalse("unexpected acceptance for '$route'", result.accepted)
                assertFalse(result.completed)
                assertEquals("ROUTE_RETIRED", result.errorCode)
                assertNull(host.readInstanceDetail(route.substringAfter(':', "")))
                assertNull(shadowOf(activity).nextStartedActivity)
            }
        }
    }

    class UnavailableActivity : Activity() {
        var dispatches = 0
        override fun startActivity(intent: Intent) {
            dispatches++
            throw ActivityNotFoundException("no handler")
        }
    }

    @Test fun retiredRouteNeverAttemptsDispatchEvenForStoredInstances() {
        Robolectric.buildActivity(UnavailableActivity::class.java).setup().use { source ->
            val activity = source.get()
            val files = activity.filesDir.toPath()
            val store = InstanceLifecycle.FileStore(files.resolve("instances"))
            val instance = InstanceLifecycle.Controller(store, Clock.systemUTC()).create(
                InstanceLifecycle.DistroReference("debian", "13"), files.resolve("unavailable.raw"))
            val result = port(activity, store).openLegacyRoute("instance_detail:${instance.id()}")
            assertFalse(result.accepted)
            assertFalse(result.completed)
            assertEquals("ROUTE_RETIRED", result.errorCode)
            assertEquals(0, activity.dispatches)
        }
    }

    @Test fun flutterDetailReadsOnlySelectedInstanceWithoutOpeningANativePage() {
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

            val host = port(activity, store)
            val outcome = host.openLegacyRoute("instance_detail:${selected.id()}")
            assertFalse(outcome.accepted)
            assertEquals("ROUTE_RETIRED", outcome.errorCode)
            val detail = requireNotNull(host.readInstanceDetail(selected.id()))
            assertEquals(selected.id(), detail.summary.id)
            assertEquals("detail-second", detail.summary.hostname)
            assertEquals("root", detail.defaultUser)
            assertNull(shadowOf(activity).nextStartedActivity)
        }
    }

    @Test fun absentLegacyInstanceListsAndReadsDetailWithoutRewritingProperties() {
        Robolectric.buildActivity(Activity::class.java).setup().use { source ->
            val activity = source.get()
            val files = activity.filesDir.toPath()
            val instancesDir = files.resolve("instances")
            val store = InstanceLifecycle.FileStore(instancesDir)
            val id = "00000000-0000-4000-8000-000000000002"
            val propsPath = instancesDir.resolve("$id.properties")
            val rawProps = """
                # Synthetic legacy schema 0 metadata (no execution.strategy)
                id=$id
                distroId=alpine
                distroVersion=3.22.2
                rootVolume=${files.resolve("legacy-v0.raw").toString().replace("\\", "\\\\")}
                bridgeToken=fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210
                runtimeClass=FULL_LINUX
                state=STOPPED
                createdAtMillis=1700000000000
                updatedAtMillis=1700000001000
            """.trimIndent() + "\n"
            Files.write(propsPath, rawProps.toByteArray(StandardCharsets.UTF_8))
            val beforeBytes = Files.readAllBytes(propsPath)

            val host = port(activity, store)
            val listed = host.listInstances()
            assertEquals(1, listed.size)
            assertEquals(id, listed[0].id)
            assertEquals("software_virtualization", listed[0].engineId)
            assertEquals("引擎待确认", listed[0].engineLabel)

            val detail = requireNotNull(host.readInstanceDetail(id))
            assertEquals(id, detail.summary.id)
            assertEquals("software_virtualization", detail.summary.engineId)
            assertEquals("引擎待确认", detail.summary.engineLabel)
            assertArrayEquals(beforeBytes, Files.readAllBytes(propsPath))
        }
    }

    @Test fun unknownExecutionStrategyInstanceListsAndReadsDetailSafely() {
        Robolectric.buildActivity(Activity::class.java).setup().use { source ->
            val activity = source.get()
            val files = activity.filesDir.toPath()
            val instancesDir = files.resolve("instances")
            val store = InstanceLifecycle.FileStore(instancesDir)
            val id = "00000000-0000-4000-8000-000000000003"
            val propsPath = instancesDir.resolve("$id.properties")
            val rawProps = """
                metadata.schemaVersion=1
                id=$id
                distroId=debian
                distroVersion=13
                rootVolume=${files.resolve("future.raw").toString().replace("\\", "\\\\")}
                bridgeToken=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef
                runtimeClass=FULL_LINUX
                state=STOPPED
                createdAtMillis=1700000000000
                updatedAtMillis=1700000001000
                hardware.cpuCores=2
                hardware.ramMegabytes=2048
                hardware.diskCapacityBytes=8589934592
                hardware.gpuAccelerationEnabled=false
                execution.strategy=UNKNOWN_FUTURE_MODE
            """.trimIndent() + "\n"
            Files.write(propsPath, rawProps.toByteArray(StandardCharsets.UTF_8))
            val beforeBytes = Files.readAllBytes(propsPath)

            val host = port(activity, store)
            val listed = host.listInstances()
            assertEquals(1, listed.size)
            assertEquals(id, listed[0].id)
            assertEquals("unknown", listed[0].engineId)
            assertEquals("未知引擎", listed[0].engineLabel)

            val detail = requireNotNull(host.readInstanceDetail(id))
            assertEquals(id, detail.summary.id)
            assertEquals("unknown", detail.summary.engineId)
            assertEquals("未知引擎", detail.summary.engineLabel)
            assertArrayEquals(beforeBytes, Files.readAllBytes(propsPath))
        }
    }
}
