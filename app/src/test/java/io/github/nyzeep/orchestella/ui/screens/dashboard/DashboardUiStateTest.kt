package io.github.nyzeep.orchestella.ui.screens.dashboard

import io.github.nyzeep.orchestella.HostHardwareProfile
import io.github.nyzeep.orchestella.flutterbridge.HostInstanceRecord
import io.github.nyzeep.orchestella.flutterbridge.InstanceStatus
import io.github.nyzeep.orchestella.startup.DashboardSnapshot
import io.github.nyzeep.orchestella.ui.screens.WorkspaceTestPort
import io.github.nyzeep.orchestella.ui.screens.common.StorageFacts
import io.github.nyzeep.orchestella.ui.screens.common.formatGigabytes
import io.github.nyzeep.orchestella.ui.theme.ThemeColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The active instance, telemetry and actions must come from one workspace snapshot. */
class DashboardUiStateTest {
    private val port = WorkspaceTestPort()
    private val controller = port.controller()
    private val offline = HostInstanceRecord(
        id = "first", name = "Debian", hostname = "lab", distroId = "debian",
        defaultUser = "root", bridgeToken = "", status = InstanceStatus.STOPPED,
        engineId = "qemu", engineLabel = "QEMU", cpuCores = 2, ramMb = 2048, diskGb = 8,
        liveSessionAlive = false, supportsRfbDisplay = false, blocked = false,
    )
    private val running = offline.copy(
        id = "second", status = InstanceStatus.RUNNING, liveSessionAlive = true, cpuCores = 4,
    )

    @Test fun emptySnapshotHasNoInstanceOrInventedTelemetry() {
        val snapshot = controller.getWorkspaceSnapshot()
        assertTrue(snapshot.instances.isEmpty())
        assertNull(snapshot.activeInstanceId)
        assertNull(port.sampledInstance)
        assertNull(snapshot.telemetry.cpuFraction)
        assertNull(snapshot.telemetry.ramFraction)
        assertNull(snapshot.telemetry.storageFraction)
        assertFalse(snapshot.capabilities.legacyComposeShellAvailable)
    }

    @Test fun selectionSurvivesControllerRecreationAndRemovalFallsBackToLiveSession() {
        port.records = listOf(offline, running)
        val first = controller.refreshWorkspace()
        assertEquals(running.id, first.activeInstanceId)
        assertEquals(first.activeInstanceId, port.sampledInstance)
        assertEquals(4L, first.instances.single { it.canOpenTerminal }.cpuCores)
        assertTrue(first.instances.single { it.canLaunch }.id == offline.id)
        controller.selectActiveInstance(offline.id)
        val restored = port.controller().getWorkspaceSnapshot()
        assertEquals(offline.id, restored.activeInstanceId)
        assertEquals(restored.activeInstanceId, port.sampledInstance)
        port.records = listOf(running)
        val changed = controller.refreshWorkspace()
        assertEquals(running.id, changed.activeInstanceId)
        assertEquals(running.id, port.sampledInstance)
        assertTrue(changed.version > first.version)
        port.records = emptyList()
        assertNull(controller.refreshWorkspace().activeInstanceId)
        assertNull(port.sampledInstance)
    }

    @Test fun staleOrBlockedRecordsCannotExposeLiveActions() {
        port.records = listOf(running)
        assertTrue(controller.refreshWorkspace().instances.single().canOpenTerminal)
        for ((record, status) in listOf(
            running.copy(liveSessionAlive = false) to InstanceStatus.DISCONNECTED,
            running.copy(blocked = true) to InstanceStatus.UNAVAILABLE,
            offline.copy(blocked = true) to InstanceStatus.UNAVAILABLE,
            offline.copy(status = InstanceStatus.ERROR) to InstanceStatus.ERROR,
        )) {
            port.records = listOf(record)
            val summary = controller.refreshWorkspace().instances.single()
            assertEquals(status, summary.status)
            assertFalse(summary.canOpenTerminal)
            assertFalse(summary.canLaunch)
            assertFalse(summary.canOpenDesktop)
            assertEquals(record.engineId, summary.engineId)
        }
    }

    @Test fun ordinaryStatusTextIsReadableAgainstItsActualOpaqueFill() {
        val fixtures = listOf(
            io.github.nyzeep.orchestella.ui.theme.ThemeCatalog.moonshotDark,
            io.github.nyzeep.orchestella.ui.theme.ThemeCatalog.moonshotLight,
            io.github.nyzeep.orchestella.ui.theme.ThemeCatalog.moonshotLight.copy(
                id = io.github.nyzeep.orchestella.ui.theme.AppTheme.CUSTOM_ID,
                primary = 0xff888888.toInt(), text = 0xff898989.toInt(), surface = 0xff858585.toInt()),
        )
        for (theme in fixtures) {
            val colors = io.github.nyzeep.orchestella.ui.oe3.tokens.Oe3Colors.resolve(theme)
            assertTrue("Fixture exercises unreadable brand text: " + theme.id,
                ThemeColors.contrast(colors.primary, colors.primaryContainer) < 4.5)
            for (fill in listOf(colors.primaryContainer, colors.surfaceHigh,
                ThemeColors.blend(colors.surface, colors.error, 0.18f))) {
                assertTrue("Unreadable status text in " + theme.id,
                    ThemeColors.contrast(ThemeColors.readable(colors.onSurface, fill), fill) >= 4.5)
            }
        }
    }

    @Test fun completeStorageRangeUsesSnapshotValues() {
        val gb = 1024L * 1024L * 1024L
        for (percent in listOf(0, 50, 75, 100)) {
            val snapshot = DashboardSnapshot(
                instances = emptyList(), stateKey = DashboardSnapshot.stateKeyOf(emptyList()),
                listFailed = false, primary = null, ssh = null, acceleratorLaneReady = false,
                hardwareProfile = HostHardwareProfile(8, 8 * gb, 6 * gb, 2 * gb, false),
                storageTotalBytes = 100 * gb, storageFreeBytes = (100 - percent) * gb,
            )
            val facts = StorageFacts.from(snapshot)
            assertEquals(percent, facts.usedPercent)
            assertEquals(percent * gb, facts.usedBytes)
            assertEquals(percent / 100f, facts.fraction, .0001f)
            assertEquals("$percent GB", formatGigabytes(facts.usedBytes))
        }
        assertEquals("66.1 GB", formatGigabytes((66.1 * gb).toLong()))
        assertEquals("0 GB", formatGigabytes(-5))
    }

    @Test
    fun storageClampsDegenerateAndOutOfRangeInput() {
        assertEquals(0, StorageFacts(totalBytes = 0L, freeBytes = 0L).usedPercent)
        assertEquals(0f, StorageFacts(totalBytes = 0L, freeBytes = 0L).fraction, 0.0001f)
        // free 大于 total（统计口径漂移）时不得出现负用量。
        assertEquals(0L, StorageFacts(totalBytes = 100L, freeBytes = 140L).usedBytes)
        assertEquals(0, StorageFacts(totalBytes = 100L, freeBytes = 140L).usedPercent)
        assertEquals(100, StorageFacts(totalBytes = 100L, freeBytes = -20L).usedPercent)
        assertEquals(1f, StorageFacts(totalBytes = 100L, freeBytes = -20L).fraction, 0.0001f)
        // 负总量同样退化到 0，而不是负环或 NaN。
        assertEquals(0L, StorageFacts(totalBytes = -1L, freeBytes = -5L).usedBytes)
        assertEquals(0, StorageFacts(totalBytes = -1L, freeBytes = -5L).usedPercent)
    }
}
