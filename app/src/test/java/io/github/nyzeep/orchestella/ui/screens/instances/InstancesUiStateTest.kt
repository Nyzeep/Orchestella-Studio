package io.github.nyzeep.orchestella.ui.screens.instances

import io.github.nyzeep.orchestella.ColdBackupGuard
import io.github.nyzeep.orchestella.InstanceActionSafety
import io.github.nyzeep.orchestella.InstanceCardUiModel
import io.github.nyzeep.orchestella.flutterbridge.InstanceStatus
import io.github.nyzeep.orchestella.flutterbridge.projectedInstanceStatus
import io.github.nyzeep.orchestella.PresentationSession
import io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract
import io.github.nyzeep.orchestella.runtime.contract.StorageContract
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Exercise real lifecycle transitions and the guards used by the Flutter host. */
class InstancesUiStateTest {

    private companion object {
        const val GB = 1024L * 1024L * 1024L
    }

    private class TickingClock(private val base: Instant) : Clock() {
        var tick: Long = 0

        override fun instant(): Instant = base.plusMillis(tick * 60_000L)
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
    }

    private val clock = TickingClock(Instant.parse("2026-11-16T08:00:00Z"))
    private lateinit var tempDir: Path
    private lateinit var store: InstanceLifecycle.FileStore
    private lateinit var controller: InstanceLifecycle.Controller

    @Before
    @Throws(IOException::class)
    fun setUp() {
        tempDir = Files.createTempDirectory("instances-ui-state-test-")
        store = InstanceLifecycle.FileStore(tempDir)
        controller = InstanceLifecycle.Controller(store, clock)
    }

    @After
    @Throws(IOException::class)
    fun tearDown() {
        if (Files.exists(tempDir)) {
            Files.walk(tempDir)
                .sorted(Comparator.reverseOrder<Path>())
                .forEach { path -> Files.deleteIfExists(path) }
        }
    }

    private fun created(distro: String): InstanceLifecycle.Instance {
        clock.tick += 1
        val disk = tempDir.resolve("$distro-${clock.tick}.raw")
        Files.createFile(disk)
        val hardware = VmHardwareConfig.builder()
            .cpuCores(4)
            .ramMegabytes(4096)
            .diskCapacityBytes(16L * GB)
            .gpuAccelerationEnabled(false)
            .build()
        return controller.create(InstanceLifecycle.DistroReference(distro, "24.04"), disk, hardware)
    }

    private fun provisioning(distro: String): InstanceLifecycle.Instance =
        controller.beginProvisioning(created(distro).id())

    private fun stopped(distro: String): InstanceLifecycle.Instance {
        val started = controller.beginProvisioning(created(distro).id())
        return controller.completeProvisioning(started.id())
    }

    private fun running(distro: String): InstanceLifecycle.Instance =
        controller.start(stopped(distro).id())

    private fun suspended(distro: String): InstanceLifecycle.Instance =
        controller.suspend(running(distro).id())

    private fun crashed(distro: String): InstanceLifecycle.Instance =
        controller.recordCrash(running(distro).id(), 137, tempDir.resolve("$distro-crash.log"))

    private fun interrupted(distro: String): InstanceLifecycle.Instance {
        val live = running(distro)
        controller.reconcileAfterHostDeath(live.id())
        return store.load(live.id())!!
    }

    private fun card(instance: InstanceLifecycle.Instance): InstanceCardUiModel =
        InstanceCardUiModel.from(instance)

    /** 七个状态各一份；先收敛非运行状态，最后才启动唯一允许的 RUNNING。 */
    private fun oneCardPerState(): List<InstanceCardUiModel> = listOf(
        card(created("alpine")),
        card(provisioning("debian")),
        card(stopped("fedora")),
        card(suspended("opensuse")),
        card(crashed("rocky")),
        card(interrupted("kali")),
        card(running("ubuntu")),
    )

    @Test
    fun allPersistedStatesRespectTheCurrentLaunchAndColdBackupGuards() {
        val cards = oneCardPerState().associateBy { it.state }
        assertEquals(InstanceLifecycle.State.entries.toSet(), cards.keys)
        for ((state, card) in cards) {
            val idle = state in setOf(InstanceLifecycle.State.CREATED, InstanceLifecycle.State.STOPPED)
            val deletable = idle || state == InstanceLifecycle.State.CRASHED
            val exportable = deletable || state == InstanceLifecycle.State.INTERRUPTED
            assertEquals(deletable, InstanceActionSafety.canDelete(state))
            assertEquals(deletable, card.canDelete)
            assertEquals(idle, InstanceActionSafety.canClone(state))
            assertEquals(idle, InstanceActionSafety.canUpdateHardware(state))
            assertEquals(exportable, ColdBackupGuard.canExport(state, hasSession = false, launching = false))
            assertFalse(ColdBackupGuard.canExport(state, hasSession = true, launching = false))
            assertFalse(ColdBackupGuard.canExport(state, hasSession = false, launching = true))
            assertEquals(state == InstanceLifecycle.State.RUNNING, card.canOpenTerminal)
            assertEquals(4, card.cpuCores)
            assertEquals(4096, card.ramMb)
            assertEquals(16, card.diskGb)
        }
    }

    @Test
    fun offlineAndInFlightStatesNeverImplyARunningTerminal() {
        val expected = mapOf(
            InstanceLifecycle.State.CREATED to InstanceStatus.STOPPED,
            InstanceLifecycle.State.PROVISIONING to InstanceStatus.PREPARING,
            InstanceLifecycle.State.RUNNING to InstanceStatus.DISCONNECTED,
            InstanceLifecycle.State.STOPPED to InstanceStatus.STOPPED,
            InstanceLifecycle.State.SUSPENDED to InstanceStatus.SUSPENDED,
            InstanceLifecycle.State.CRASHED to InstanceStatus.ERROR,
            InstanceLifecycle.State.INTERRUPTED to InstanceStatus.ERROR,
        )
        assertEquals(InstanceLifecycle.State.entries.toSet(), expected.keys)
        for ((state, status) in expected) {
            assertEquals(status, projectedInstanceStatus(state, live = false, launching = false))
            val pending = if (status == InstanceStatus.ERROR) status else InstanceStatus.PREPARING
            assertEquals(pending, projectedInstanceStatus(state, live = false, launching = true))
            val live = if (state == InstanceLifecycle.State.RUNNING) InstanceStatus.RUNNING else status
            assertEquals(live, projectedInstanceStatus(state, live = true, launching = false))
        }
    }

    @Test
    fun runningInstancePrefersLiveEngineOverStoredIdentity() {
        val disk = tempDir.resolve("uml-fallback-alpine.raw")
        Files.createFile(disk)
        val hardware = VmHardwareConfig.builder()
            .cpuCores(1)
            .ramMegabytes(512)
            .diskCapacityBytes(8L * GB)
            .gpuAccelerationEnabled(false)
            .build()
        val created = controller.create(
            InstanceLifecycle.DistroReference("alpine", "3.22.2"),
            disk,
            hardware,
            InstanceUserConfig.defaultRoot(),
            ExecutionPolicyContract.InstanceExecutionIdentity.explicit(
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                StorageContract.RootVolumeFormat.RAW_SPARSE,
            ),
        )
        controller.beginProvisioning(created.id())
        val stoppedInstance = controller.completeProvisioning(created.id())

        assertEquals("UML 独立内核（快启档）", card(stoppedInstance).runtimeIdentity.label)

        // Running (e.g., atomic QEMU fallback) must display the live session badge, not persisted UML.
        val liveQemuMatrix = FullLinuxContract.CapabilityMatrix.softwareVirtualizationWithGraphics()
        val session = PresentationSession(liveQemuMatrix)
        val staleCard = InstanceCardUiModel.from(stoppedInstance, supportsDesktop = true, session = session)
        assertEquals("QEMU 软件模拟", staleCard.runtimeIdentity.label)
        assertFalse(staleCard.canLaunchDesktop)

        val runningInstance = controller.start(stoppedInstance.id())
        val runningCard = InstanceCardUiModel.from(
            instance = runningInstance,
            supportsDesktop = true,
            session = session,
        )
        assertEquals("QEMU 软件模拟", runningCard.runtimeIdentity.label)
        assertEquals("2D 软件渲染", runningCard.runtimeIdentity.graphicsLabel)
        assertTrue(runningCard.canLaunchDesktop)
    }
}
