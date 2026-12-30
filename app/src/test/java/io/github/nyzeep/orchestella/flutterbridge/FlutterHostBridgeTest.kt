package io.github.nyzeep.orchestella.flutterbridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.AndroidLaunchBindings
import io.github.nyzeep.orchestella.BuildConfig
import io.github.nyzeep.orchestella.DesktopEntryPolicy
import io.github.nyzeep.orchestella.InstanceLaunchGuard
import io.github.nyzeep.orchestella.RuntimeProcessSupervisor.StopResult
import io.github.nyzeep.orchestella.SettingsManager
import io.github.nyzeep.orchestella.runtime.engineuml.UmlRootReservationRegistry
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle.State
import io.github.nyzeep.orchestella.ui.theme.CustomThemeSlot
import io.github.nyzeep.orchestella.ui.theme.OeTextScaleMode
import io.github.nyzeep.orchestella.ui.theme.ThemeStore
import java.nio.file.Files
import java.time.Clock
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class FlutterHostBridgeTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val map = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
        override fun getString(key: String?, defValue: String?): String? =
            (map[key] as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (map[key] as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = map.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private val removals = linkedSetOf<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = values?.toSet()
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) removals.add(key)
            }

            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) map.clear()
                removals.forEach { map.remove(it) }
                pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
    }

    private class FakeHostPort : WorkspaceHostPort {
        val archiveRequests = mutableListOf<Pair<String?, String>>()
        override fun exportInstanceBackup(instanceId: String, requestId: String): HostActionOutcome {
            archiveRequests.add(instanceId to requestId)
            return HostActionOutcome(accepted = true)
        }
        override fun importInstanceArchive(requestId: String): HostActionOutcome {
            archiveRequests.add(null to requestId)
            return HostActionOutcome(accepted = true)
        }
        var records: MutableList<HostInstanceRecord> = mutableListOf(
            HostInstanceRecord(
                id = "inst-ubuntu",
                name = "Ubuntu 24.04 LTS",
                hostname = "ubuntu-dev",
                distroId = "ubuntu",
                defaultUser = "ubuntu",
                bridgeToken = "tok-ubuntu",
                status = InstanceStatus.RUNNING,
                engineId = "uml",
                engineLabel = "UML · arm64",
                cpuCores = 4L,
                ramMb = 4096L,
                diskGb = 16L,
                liveSessionAlive = true,
                supportsRfbDisplay = true,
                blocked = false,
            ),
            HostInstanceRecord(
                id = "inst-debian",
                name = "Debian 12",
                hostname = "debian-lab",
                distroId = "debian",
                defaultUser = "debian",
                bridgeToken = "tok-debian",
                status = InstanceStatus.STOPPED,
                engineId = "qemu",
                engineLabel = "QEMU · arm64",
                cpuCores = 2L,
                ramMb = 2048L,
                diskGb = 12L,
                liveSessionAlive = false,
                supportsRfbDisplay = false,
                blocked = false,
            ),
        )
        var telemetry: TelemetrySnapshot = TelemetrySnapshot(
            cpuKnown = false,
            cpuHostCores = 0L,
            cpuAllocatedCores = 0L,
            cpuFraction = null,
            ramKnown = false,
            ramUsedBytes = 0L,
            ramTotalBytes = 0L,
            ramFraction = null,
            storageKnown = false,
            storageUsedBytes = 0L,
            storageTotalBytes = 0L,
            storageFraction = null,
            sampledAtEpochMs = 1000L,
        )
        var capabilities = HostCapabilities(
            supportsDesktopPublicEntry = DesktopEntryPolicy.supportsDesktop(),
            reduceMotion = false,
            reduceTransparency = false,
            highContrast = false,
            lowRamDevice = false,
            legacyComposeShellAvailable = true,
        )
        val launchedTerminals = mutableListOf<HostInstanceRecord>()
        val launchedDesktops = mutableListOf<HostInstanceRecord>()
        val startedInstances = mutableListOf<String>()
        val legacyRoutes = mutableListOf<String>()
        val telemetryInstanceIds = mutableListOf<String?>()
        val logTargets = mutableListOf<Pair<String, String?>>()
        var deferStartStatusTransition = false
        var asyncStop = false

        override fun readLogs(kind: String, instanceId: String?): LogSnapshotData {
            logTargets.add("read:$kind" to instanceId)
            return super.readLogs(kind, instanceId)
        }

        override fun clearLogs(kind: String, instanceId: String?): HostActionOutcome {
            logTargets.add("clear:$kind" to instanceId)
            return super.clearLogs(kind, instanceId)
        }

        override fun exportLogs(kind: String, instanceId: String?): HostActionOutcome {
            logTargets.add("export:$kind" to instanceId)
            return super.exportLogs(kind, instanceId)
        }

        override fun listInstances(): List<HostInstanceRecord> = records.toList()
        override fun confirmedMissing(instanceId: String) = records.none { it.id == instanceId }
        override fun readTelemetry(): TelemetrySnapshot = telemetry
        override fun readTelemetry(activeInstanceId: String?): TelemetrySnapshot {
            telemetryInstanceIds.add(activeInstanceId)
            return telemetry
        }
        override fun readCapabilities(): HostCapabilities = capabilities
        override fun isSystemDark(): Boolean = true

        override fun requestStartInstance(instanceId: String): HostActionOutcome {
            startedInstances.add(instanceId)
            if (!deferStartStatusTransition) {
                val idx = records.indexOfFirst { it.id == instanceId }
                if (idx >= 0) {
                    records[idx] = records[idx].copy(status = InstanceStatus.PREPARING)
                }
            }
            return HostActionOutcome(accepted = true, completed = false, message = "启动请求已提交")
        }

        override fun requestStopInstance(instanceId: String, force: Boolean): HostActionOutcome {
            if (asyncStop) {
                return HostActionOutcome(accepted = true, completed = false, message = "已发送关机请求")
            }
            val idx = records.indexOfFirst { it.id == instanceId }
            if (idx >= 0) {
                records[idx] = records[idx].copy(status = InstanceStatus.STOPPED, liveSessionAlive = false)
            }
            return HostActionOutcome(accepted = true, completed = true, message = "已停止")
        }

        override fun launchNativeTerminal(record: HostInstanceRecord): HostActionOutcome {
            launchedTerminals.add(record)
            return HostActionOutcome(accepted = true, completed = true)
        }

        override fun launchNativeDesktop(record: HostInstanceRecord): HostActionOutcome {
            launchedDesktops.add(record)
            return HostActionOutcome(accepted = true, completed = true)
        }

        override fun openLegacyRoute(routeKey: String): HostActionOutcome {
            legacyRoutes.add(routeKey)
            return HostActionOutcome(accepted = true, completed = true)
        }

        override fun addPortForward(request: PortForwardMutationRequest): HostActionOutcome =
            HostActionOutcome(accepted = true, completed = true, message = "规则已添加")
    }

    @Test
    fun emptyRadiusRoundTripsAsDefaultAndOldNumericImportsRemainExplicit() {
        val store = ThemeStore(InMemorySharedPreferences())
        val unset = ThemeJsonCodec.exportJson(store)
        store.setCornerRadiusDp(16)
        val old = ThemeJsonCodec.exportJson(store)
        assertTrue(ThemeJsonCodec.importJson(store, unset).applied)
        assertEquals(null, store.explicitCornerRadiusDp())
        assertEquals(24, store.surfaceCornerRadiusDp())
        assertTrue(ThemeJsonCodec.importJson(store, old).applied)
        assertEquals(16, store.explicitCornerRadiusDp())
        assertEquals(16, store.surfaceCornerRadiusDp())
    }

    @Test
    fun themeStore50KeysAndVersionedJsonExportImportRoundtrip() {
        val sourcePrefs = InMemorySharedPreferences()
        val sourceStore = ThemeStore(sourcePrefs)
        sourceStore.setMode(ThemeStore.Mode.DARK)
        sourceStore.setUiPureBlack(true)
        sourceStore.setUiGlassMode("always")
        sourceStore.setUiGlassLevel("ultra")
        sourceStore.setUiGlassDeviceCap("unlimited")
        sourceStore.setUiNavStyle("fixed")
        sourceStore.setUiFontChoice("mono")
        sourceStore.setUiSurfaceOpacityPercent(86)
        sourceStore.setCornerRadiusDp(20)
        sourceStore.setTextScale(OeTextScaleMode.Custom, 120)
        sourceStore.setTerminalFontSizeSp(16)
        sourceStore.setTerminalLetterSpacingEm(0.05f)
        sourceStore.setTerminalLineSpacingPx(3f)
        sourceStore.setTerminalScrimAlpha(190)
        sourceStore.setBackgroundUri("content://com.example.docs/wallpaper")
        sourceStore.setTerminalBackgroundUri("content://com.example.docs/term_bg")

        for (slotIdx in 0 until CustomThemeSlot.SLOT_COUNT) {
            sourceStore.setCustomSlot(
                slotIdx,
                CustomThemeSlot(
                    name = "Optical-$slotIdx",
                    isDark = slotIdx != 1,
                    background = 0xFF0A0E14.toInt() + slotIdx,
                    surface = 0xFF131B24.toInt() + slotIdx,
                    primary = 0xFF38BDF8.toInt(),
                    accent = 0xFF22D3EE.toInt(),
                    text = 0xFFF1F5F9.toInt(),
                    textDim = 0xFF94A3B8.toInt(),
                    terminalBackground = 0xFF05070A.toInt(),
                    terminalForeground = 0xFFE2E8F0.toInt(),
                ),
            )
        }
        sourceStore.setThemeId("custom:1")
        sourceStore.setCustomAccent(0xFF0EA5E9.toInt())
        sourceStore.setCustomText(0xFFFFFFFF.toInt())

        val exportedJson = ThemeJsonCodec.exportJson(sourceStore)

        val targetPrefs = InMemorySharedPreferences()
        val targetStore = ThemeStore(targetPrefs)
        val importResult = ThemeJsonCodec.importJson(targetStore, exportedJson)

        assertTrue(importResult.applied)
        assertTrue(importResult.restoredKeyCount >= 45L)
        assertEquals("custom:1", targetStore.themeId())
        assertTrue(targetStore.uiPureBlack())
        assertEquals("always", targetStore.uiGlassMode())
        assertEquals("ultra", targetStore.uiGlassLevel())
        assertEquals("fixed", targetStore.uiNavStyle())
        assertEquals("mono", targetStore.uiFontChoice())
        assertEquals(86, targetStore.uiSurfaceOpacityPercent())
        assertEquals(20, targetStore.cornerRadiusDp())
        assertEquals(OeTextScaleMode.Custom, targetStore.textScaleMode())
        assertEquals(120, targetStore.textScalePercent())
        assertEquals(16, targetStore.terminalFontSizeSp())
        assertEquals("content://com.example.docs/wallpaper", targetStore.backgroundUri())
        assertEquals("content://com.example.docs/term_bg", targetStore.terminalBackgroundUri())
        assertEquals("Optical-0", targetStore.customSlot(0)?.name)
        assertEquals("Optical-1", targetStore.customSlot(1)?.name)
        assertEquals("Optical-2", targetStore.customSlot(2)?.name)
        assertEquals(0xFF0EA5E9.toInt(), targetStore.customAccent())
        assertEquals(0xFFFFFFFF.toInt(), targetStore.customText())
    }

    @Test
    fun telemetryGlowBridgePersistsIndependentlyAndRoundTripsThroughThemeJson() {
        val prefs = InMemorySharedPreferences()
        val store = ThemeStore(prefs)
        val controller = FlutterWorkspaceController(
            FakeHostPort(),
            SettingsManager(InMemorySharedPreferences()),
            store,
        )
        assertNull(controller.getWorkspaceSnapshot().theme.telemetryGlowArgb)

        val chosen = controller.setTelemetryGlow(0x0079C6D4)
        val opaque = 0xFF79C6D4L
        assertEquals(opaque, chosen.theme.telemetryGlowArgb)
        assertEquals(opaque.toInt(), ThemeStore(prefs).telemetryGlow())
        assertEquals(opaque, controller.setThemeId("mascot-light").theme.telemetryGlowArgb)
        assertNull(controller.getWorkspaceSnapshot().theme.customAccentArgb)

        val target = ThemeStore(InMemorySharedPreferences())
        assertTrue(ThemeJsonCodec.importJson(target, ThemeJsonCodec.exportJson(store)).applied)
        assertEquals(opaque.toInt(), target.telemetryGlow())

        val oldExport = """{"schemaVersion":1,"theme_id":"mascot-dark"}"""
        assertTrue(ThemeJsonCodec.importJson(target, oldExport).applied)
        assertEquals(opaque.toInt(), target.telemetryGlow())
        val malformedGlow = """{"schemaVersion":1,"telemetry_glow":"not a color"}"""
        assertTrue(ThemeJsonCodec.importJson(target, malformedGlow).applied)
        assertEquals(opaque.toInt(), target.telemetryGlow())

        assertNull(controller.setTelemetryGlow(null).theme.telemetryGlowArgb)
        assertNull(ThemeStore(prefs).telemetryGlow())
        assertTrue(ThemeJsonCodec.importJson(target, ThemeJsonCodec.exportJson(store)).applied)
        assertNull(target.telemetryGlow())
    }

    @Test
    fun malformedOrUnsafeThemeJsonIsRejectedWithoutMutatingStore() {
        val prefs = InMemorySharedPreferences()
        val store = ThemeStore(prefs)
        store.setUiPureBlack(true)

        val badSchema = ThemeJsonCodec.importJson(store, """{"schemaVersion":99,"ui_pure_black":false}""")
        assertFalse(badSchema.applied)
        assertEquals("UNSUPPORTED_SCHEMA", badSchema.errorCode)
        assertTrue(store.uiPureBlack())

        val badUri = ThemeJsonCodec.importJson(
            store,
            """{"schemaVersion":1,"background_uri":"file:///etc/passwd","ui_pure_black":false}""",
        )
        assertFalse(badUri.applied)
        assertEquals("INVALID_URI", badUri.errorCode)
        assertTrue(store.uiPureBlack())
    }

    @Test
    fun bridgeEnforcesHonestStartDeduplicationTerminalRoundtripAndDesktopGate() {
        val settingsPrefs = InMemorySharedPreferences()
        val themePrefs = InMemorySharedPreferences()
        val settings = SettingsManager(settingsPrefs)
        val themeStore = ThemeStore(themePrefs)
        val port = FakeHostPort()

        val controller = FlutterWorkspaceController(port, settings, themeStore)
        val initial = controller.getWorkspaceSnapshot()
        assertEquals(1L, initial.version)
        assertEquals("inst-ubuntu", initial.activeInstanceId)
        assertFalse(initial.telemetry.cpuKnown)
        assertNull(initial.telemetry.cpuFraction)

        // Open native terminal passes exact credentials & persists activeInstanceId
        val termResult = controller.openTerminal(
            CommandRequest("req-term-1", "inst-ubuntu", initial.version, false),
        )
        assertEquals(CommandStatus.COMPLETED, termResult.status)
        assertEquals(1, port.launchedTerminals.size)
        assertEquals("tok-ubuntu", port.launchedTerminals.first().bridgeToken)
        assertEquals("inst-ubuntu", settings.lastActiveInstanceId)

        // Duplicate requestId is deduplicated
        val dupTerm = controller.openTerminal(
            CommandRequest("req-term-1", "inst-ubuntu", initial.version, false),
        )
        assertEquals(CommandStatus.DEDUPLICATED, dupTerm.status)
        assertEquals(1, port.launchedTerminals.size)

        // Desktop entry strictly respects DesktopEntryPolicy (closed by default)
        assertFalse(DesktopEntryPolicy.supportsDesktop())
        val desktopResult = controller.openDesktop(
            CommandRequest("req-desk-1", "inst-ubuntu", initial.version, false),
        )
        assertEquals(CommandStatus.REJECTED, desktopResult.status)
        assertEquals("DESKTOP_GATE_CLOSED", desktopResult.errorCode)
        assertTrue(port.launchedDesktops.isEmpty())

        // Start stopped instance stays ACCEPTED + PREPARING, never optimistically RUNNING
        val startResult = controller.startInstance(
            CommandRequest("req-start-1", "inst-debian", initial.version, false),
        )
        assertEquals(CommandStatus.ACCEPTED, startResult.status)
        val afterStart = controller.getWorkspaceSnapshot()
        val debianSummary = afterStart.instances.first { it.id == "inst-debian" }
        assertEquals(InstanceStatus.PREPARING, debianSummary.status)
        assertFalse(debianSummary.canOpenTerminal)

        // Process recreation / new controller restores exact persisted activeInstanceId
        val recreated = FlutterWorkspaceController(port, settings, themeStore)
        assertEquals("inst-debian", recreated.getWorkspaceSnapshot().activeInstanceId)
    }

    @Test
    fun deadLiveSessionProjectsHonestlyAsDisconnectedNotRunning() {
        val settings = SettingsManager(InMemorySharedPreferences())
        val themeStore = ThemeStore(InMemorySharedPreferences())
        val port = FakeHostPort()
        port.records[0] = port.records[0].copy(
            status = InstanceStatus.RUNNING,
            liveSessionAlive = false,
        )

        val controller = FlutterWorkspaceController(port, settings, themeStore)
        val snap = controller.getWorkspaceSnapshot()
        val ubuntu = snap.instances.first { it.id == "inst-ubuntu" }
        assertEquals(InstanceStatus.DISCONNECTED, ubuntu.status)
        assertFalse(ubuntu.canOpenTerminal)

        // Attempting to open terminal on disconnected instance is rejected honestly
        val term = controller.openTerminal(
            CommandRequest("req-dead", "inst-ubuntu", snap.version, false),
        )
        assertEquals(CommandStatus.REJECTED, term.status)
        assertEquals("INSTANCE_NOT_RUNNING", term.errorCode)
    }

    @Test
    fun staleTaskCannotReplacePersistentSelection() {
        val activity = Robolectric.buildActivity(OrchestellaFlutterActivity::class.java).get()
        val settings = SettingsManager(activity)
        settings.lastActiveInstanceId = "inst-debian"
        val task = Bundle().apply { putString("flutter_active_instance_id", "deleted-clone") }
        activity.restoreHostState(task)
        assertEquals("inst-debian", settings.lastActiveInstanceId)
        settings.lastActiveInstanceId = null
        activity.restoreHostState(task)
        assertNull(settings.lastActiveInstanceId)
    }

    @Test
    fun recreatedWorkspaceUsesRegisteredSelectionAndPreservesUnreadableMetadata() {
        val activity = Robolectric.buildActivity(OrchestellaFlutterActivity::class.java).get()
        val root = activity.filesDir.toPath()
        val directory = root.resolve("instances")
        val store = InstanceLifecycle.FileStore(directory)
        val lifecycle = InstanceLifecycle.Controller(store, Clock.systemUTC())
        fun create(name: String) = lifecycle.create(
            InstanceLifecycle.DistroReference("debian", "13"), root.resolve("$name.raw"),
        ).id()
        val first = create("first")
        val second = create("second")
        val settings = SettingsManager(activity)
        settings.lastActiveInstanceId = second
        val task = Bundle().apply { putString("flutter_active_instance_id", first) }
        activity.restoreHostState(task)
        val port = AndroidWorkspaceHostPort(activity, store, { error("no start") }, { _, _ -> error("no stop") })
        val api = FlutterWorkspaceController(port, settings, ThemeStore(activity))
        assertEquals(second, api.getWorkspaceSnapshot().activeInstanceId)
        assertEquals(second, api.getGuestFeatures(null).instanceId)

        val worker = AndroidLaunchBindings(activity, store, settings) { null }.launchSettings(false)
        worker.setLastActiveInstanceId(first)
        assertEquals(second, settings.lastActiveInstanceId)
        val unreadable = directory.resolve("$second.properties")
        Files.write(unreadable, byteArrayOf(0))
        assertEquals(first, api.refreshWorkspace().activeInstanceId)
        assertEquals(second, settings.lastActiveInstanceId)
        Files.delete(unreadable)
        assertEquals(first, api.refreshWorkspace().activeInstanceId)
        assertNull(SettingsManager(activity).lastActiveInstanceId)
        assertNull(api.getGuestFeatures(second).instanceId)
        assertEquals("INSTANCE_NOT_FOUND", api.exportLogs("guest", null).errorCode)
        assertEquals("INSTANCE_NOT_FOUND", api.clearLogs("guest", null).errorCode)
        assertEquals(CommandStatus.COMPLETED, api.selectActiveInstance(first).status)
        assertEquals(first, SettingsManager(activity).lastActiveInstanceId)
    }

    @Test
    fun hostInvocationFailuresNeverPublishExceptionTextAndClearPendingState() {
        val raw = "private notes.zip content://example/unsafe"
        val port = object : WorkspaceHostPort by FakeHostPort() {
            override fun requestStartInstance(instanceId: String): HostActionOutcome = throw java.io.IOException(raw)
            override fun requestRestartInstance(instanceId: String): HostActionOutcome = throw IllegalStateException(raw)
            override fun requestStopInstance(instanceId: String, force: Boolean): HostActionOutcome =
                throw java.net.SocketTimeoutException(raw)
        }
        val logs = mutableListOf<String>()
        val controller = FlutterWorkspaceController(
            port, SettingsManager(InMemorySharedPreferences()), ThemeStore(InMemorySharedPreferences()),
            onDiagnostic = { logs.add(it) },
        )
        val start = controller.startInstance(CommandRequest("start", "inst-debian", 0, false))
        val restart = controller.restartInstance(CommandRequest("restart", "inst-ubuntu", 0, false))
        val stop = controller.stopInstance(CommandRequest("stop", "inst-ubuntu", 0, false))
        assertEquals("START_EXCEPTION", start.errorCode)
        assertEquals("RESTART_EXCEPTION", restart.errorCode)
        assertEquals("STOP_FAILED", stop.errorCode)
        assertTrue(stop.message.orEmpty().contains("STOP_TIMEOUT"))
        assertEquals(3, logs.size)
        assertTrue(logs.first().endsWith("IOException"))
        assertTrue(logs.last().endsWith("SocketTimeoutException"))
        assertTrue(logs.none { it.contains("private") })
        for (result in listOf(start, restart, stop)) {
            assertEquals(CommandStatus.FAILED, result.status)
            assertFalse(result.message.orEmpty().contains("private"))
        }
        assertNull(controller.refreshWorkspace().pendingCommand)
        assertEquals(stop.message, controller.getWorkspaceSnapshot().lastError?.message)
    }

    @Test
    fun malformedThemeNeverEchoesTheParserInput() {
        val store = ThemeStore(InMemorySharedPreferences())
        val before = ThemeJsonCodec.exportJson(store)
        val malformed = ThemeJsonCodec.importJson(store, """{"schemaVersion":1,"x":"\uZZZZ"}""")
        assertEquals("INVALID_JSON", malformed.errorCode)
        assertFalse(malformed.applied)
        assertFalse(malformed.message.orEmpty().contains("ZZZZ"))
        assertEquals(before, ThemeJsonCodec.exportJson(store))
    }

    @Test
    fun projectBootOwnsItsReceiptUntilControlReadyAndNeverInvokesOrdinaryTerminalLaunch() {
        val port = FakeHostPort()
        val controller = FlutterWorkspaceController(
            port, SettingsManager(InMemorySharedPreferences()), ThemeStore(InMemorySharedPreferences()),
        )
        val id = "inst-debian"
        val result = controller.startForProject(id) { HostActionOutcome(accepted = true) }
        assertEquals(CommandStatus.ACCEPTED, result.status)
        assertEquals(CommandStatus.DEDUPLICATED, controller.startForProject(id) { error("duplicate") }.status)
        assertEquals(CommandStatus.DEDUPLICATED, controller.startInstance(CommandRequest("ordinary", id, 1, false)).status)
        assertTrue(port.startedInstances.isEmpty())
        port.records[1] = port.records[1].copy(liveSessionAlive = true, status = InstanceStatus.RUNNING)
        val early = controller.refreshWorkspace()
        assertEquals(InstanceStatus.PREPARING, early.instances.last().status)
        assertEquals("project", early.pendingCommand?.action)
        assertNull(controller.finishStart(id, "stale", null))
        assertEquals(CommandStatus.COMPLETED, controller.finishStart(id, result.requestId, null)?.status)
        assertEquals(InstanceStatus.RUNNING, controller.refreshWorkspace().instances.last().status)
        assertEquals(CommandStatus.REJECTED, controller.startForProject(id) { error("running") }.status)
        assertEquals(CommandStatus.REJECTED, controller.startForProject("missing") { error("missing") }.status)
    }

    @Test
    fun componentWorkCannotLookLikeABootOrAdmitConcurrentDiskActions() {
        val port = FakeHostPort()
        val controller = FlutterWorkspaceController(
            port, SettingsManager(InMemorySharedPreferences()), ThemeStore(InMemorySharedPreferences()),
        )
        val id = "inst-debian"
        assertNull(maintenanceStatus("IDLE"))
        for (phase in listOf("CHECKING", "APPLYING", "STOP_UNCONFIRMED")) {
            val copy = requireNotNull(maintenanceStatus(phase))
            port.records[1] = port.records[1].copy(maintenance = copy)
            val summary = controller.refreshWorkspace().instances.last()
            assertEquals(InstanceStatus.UNAVAILABLE, summary.status)
            assertEquals(copy, summary.statusDetail)
            assertFalse(copy.contains("正在启动"))
            assertFalse(summary.canStop || summary.canLaunch || summary.canOpenTerminal)
            fun request(name: String) = CommandRequest("$phase-$name", id, 1, false)
            val blocked = listOf(
                controller.startInstance(request("start")), controller.stopInstance(request("stop")),
                controller.resetInstanceState(request("reset")), controller.restartInstance(request("restart")),
                controller.exportInstanceBackup(request("backup")), controller.cloneInstance(request("clone")),
                controller.deleteInstance(InstanceDeleteRequest("$phase-delete", id, "确认删除")),
                controller.openLocalEditor(id),
            )
            assertTrue(blocked.all { it.status == CommandStatus.REJECTED && it.errorCode == "COMPONENT_BUSY" })
            assertEquals(CommandStatus.REJECTED, controller.startForProject(id) { error("busy") }.status)
        }
        assertTrue(port.startedInstances.isEmpty())
    }

    @Test
    fun staleReconciliationDoesNotClearConcurrentExplicitSelection() {
        val settings = SettingsManager(InMemorySharedPreferences())
        settings.lastActiveInstanceId = "gone"
        val port = object : WorkspaceHostPort by FakeHostPort() {
            override fun confirmedMissing(instanceId: String): Boolean {
                settings.lastActiveInstanceId = "inst-debian"
                return true
            }
        }
        val controller = FlutterWorkspaceController(port, settings, ThemeStore(InMemorySharedPreferences()))
        assertEquals("inst-debian", controller.refreshWorkspace().activeInstanceId)
        assertEquals("inst-debian", settings.lastActiveInstanceId)
    }

    @Test
    fun staleSelectionUsesSameLiveTargetForHomeFeaturesAndGuestLogReads() {
        val settings = SettingsManager(InMemorySharedPreferences())
        settings.lastActiveInstanceId = "deleted-clone"
        val port = FakeHostPort()
        port.records.reverse()
        val controller = FlutterWorkspaceController(port, settings, ThemeStore(InMemorySharedPreferences()))
        assertEquals("inst-ubuntu", controller.getWorkspaceSnapshot().activeInstanceId)
        assertEquals("inst-ubuntu", controller.getGuestFeatures(null).instanceId)
        controller.readLogs("guest", null)
        assertEquals(listOf("read:guest" to "inst-ubuntu"), port.logTargets)
        assertNull(settings.lastActiveInstanceId)
    }

    @Test
    fun removedGuestCannotRedirectLogActionsOrLeakOrphanLogs() {
        val settings = SettingsManager(InMemorySharedPreferences())
        val port = FakeHostPort()
        val controller = FlutterWorkspaceController(port, settings, ThemeStore(InMemorySharedPreferences()))
        controller.selectActiveInstance("inst-debian")
        port.records.removeAll { it.id == "inst-debian" }
        controller.selectActiveInstance("inst-ubuntu")
        assertTrue(controller.readLogs("guest", "inst-debian").entries.isEmpty())
        assertEquals("INSTANCE_NOT_FOUND", controller.clearLogs("guest", "inst-debian").errorCode)
        assertEquals("INSTANCE_NOT_FOUND", controller.exportLogs("guest", "inst-debian").errorCode)
        controller.readLogs("app", "inst-debian")
        assertEquals(listOf("read:app" to null), port.logTargets)
        assertEquals("inst-ubuntu", settings.lastActiveInstanceId)
    }

    @Test
    fun noGuestsAllowsAppLogsButDoesNotSupplyAnImplicitGuest() {
        val settings = SettingsManager(InMemorySharedPreferences())
        settings.lastActiveInstanceId = "deleted-clone"
        val port = FakeHostPort().apply { records.clear() }
        val controller = FlutterWorkspaceController(port, settings, ThemeStore(InMemorySharedPreferences()))
        assertNull(controller.getWorkspaceSnapshot().activeInstanceId)
        assertNull(settings.lastActiveInstanceId)
        assertNull(controller.getGuestFeatures(null).instanceId)
        assertTrue(controller.readLogs("guest", null).rawText.isEmpty())
        assertEquals("INSTANCE_NOT_FOUND", controller.clearLogs("guest", null).errorCode)
        assertEquals("INVALID_LOG_KIND", controller.exportLogs("unknown", null).errorCode)
        assertEquals(CommandStatus.COMPLETED, controller.exportLogs("app", "deleted-clone").status)
        assertEquals(listOf("export:app" to null), port.logTargets)
    }

    @Test
    fun flutterShellConfigCoexistsSafelyWithSettingsManagerKeys() {
        val prefs = InMemorySharedPreferences()
        val settings = SettingsManager(prefs)
        settings.lastActiveInstanceId = "inst-ubuntu"
        settings.isTerminalKeepScreenOn = true

        assertTrue(FlutterShellConfig.isEnabled(prefs))
        val staleShortcut = Intent(Intent.ACTION_MAIN)
            .putExtra(FlutterShellConfig.EXTRA_LEGACY_ROUTE, "config")
            .putExtra(FlutterShellConfig.EXTRA_FORCE_LEGACY_SHELL, true)
        for (enabled in listOf(false, true)) {
            FlutterShellConfig.setEnabled(prefs, enabled)
            assertEquals(enabled, FlutterShellConfig.isEnabled(prefs))
            assertNull(FlutterShellConfig.consume(staleShortcut))
            assertEquals("inst-ubuntu", settings.lastActiveInstanceId)
            assertTrue(settings.isTerminalKeepScreenOn)
        }

        val context = ApplicationProvider.getApplicationContext<Context>()
        FlutterShellConfig.setEnabled(context, false)
        FlutterShellConfig.retireOptOut(context)
        assertTrue(FlutterShellConfig.isEnabled(context))
    }

    @Test
    fun namedLaunchAndSpecializedRoutesRemainDistinctFromWorkspaceEntries() {
        val main = Intent(Intent.ACTION_MAIN)
        assertNull(FlutterShellConfig.consume(main))
        assertNull(FlutterShellConfig.consume(Intent(main).putExtra("action_launch_instance_id", "  ")))
        val named = Intent(main).putExtra("action_launch_instance_id", "inst-123")
        val direct = FlutterShellConfig.Launch(FlutterShellConfig.Kind.INSTANCE, "inst-123")
        assertEquals(direct, FlutterShellConfig.consume(named))

        val routes = listOf(
            Intent(named).putExtra("qa_open_desktop_instance_id", "other") to
                FlutterShellConfig.Launch(FlutterShellConfig.Kind.DESKTOP, "other"),
            Intent(named).putExtra("qa_launch_standalone_uml_alpine", true) to
                FlutterShellConfig.Launch(FlutterShellConfig.Kind.ALPINE, "inst-123"),
            Intent(named).putExtra("qa_launch_standalone_uml_debian", true) to
                FlutterShellConfig.Launch(FlutterShellConfig.Kind.DEBIAN, "inst-123"),
        )
        for ((intent, specialized) in routes) {
            val expected = if (BuildConfig.IS_ISOLATED_QA_BUILD) specialized else direct
            assertEquals(expected, FlutterShellConfig.consume(intent))
            assertEquals(expected, FlutterShellConfig.restore(FlutterShellConfig.save(expected)))
            intent.removeExtra("action_launch_instance_id")
            if (!BuildConfig.IS_ISOLATED_QA_BUILD) assertNull(FlutterShellConfig.consume(intent))
        }
    }

    @Test
    fun freshThemeJsonRoundtripPreservesAutoGlassAndClearsStaleOptionalKeys() {
        // An unset AUTO preference opts into Prism on capable devices.
        val freshStore = ThemeStore(InMemorySharedPreferences())
        assertNull(freshStore.uiGlassLevelKeyOrNull())
        val freshExport = ThemeJsonCodec.exportJson(freshStore)

        // Target store starts with stale custom accent, wallpaper, and custom slot
        val targetStore = ThemeStore(InMemorySharedPreferences())
        targetStore.setCustomAccent(0xFFFF0000.toInt())
        targetStore.setBackgroundUri("content://stale.provider/bg")
        targetStore.setCustomSlot(
            0,
            CustomThemeSlot(
                name = "Stale",
                isDark = true,
                background = 0xFF000000.toInt(),
                surface = 0xFF111111.toInt(),
                primary = 0xFF222222.toInt(),
                accent = 0xFF333333.toInt(),
                text = 0xFFFFFFFF.toInt(),
                textDim = 0xFFAAAAAA.toInt(),
                terminalBackground = 0xFF000000.toInt(),
                terminalForeground = 0xFFFFFFFF.toInt(),
            ),
        )

        val result = ThemeJsonCodec.importJson(targetStore, freshExport)
        assertTrue(result.applied)
        assertNull(targetStore.uiGlassLevelKeyOrNull())
        assertNull(targetStore.customAccent())
        assertNull(targetStore.backgroundUri())
        assertNull(targetStore.customSlot(0))

        // Explicit choices must continue to round-trip independently.
        val controller = FlutterWorkspaceController(
            FakeHostPort(),
            SettingsManager(InMemorySharedPreferences()),
            targetStore,
        )
        assertEquals(GlassTierValue.FULL, controller.getWorkspaceSnapshot().theme.glassTier)
        assertEquals(GlassTierValue.LIGHT, controller.setGlassMode(GlassModeValue.AUTO).theme.glassTier)
        assertEquals(GlassTierValue.SOLID, controller.setGlassMode(GlassModeValue.OFF).theme.glassTier)
        assertEquals(GlassTierValue.FULL, controller.setGlassMode(GlassModeValue.ALWAYS).theme.glassTier)
    }

    @Test
    fun deferredAsyncStartRetainsPendingCommandDeduplicatesRapidTapAndTracksActiveTelemetry() {
        val settings = SettingsManager(InMemorySharedPreferences())
        val themeStore = ThemeStore(InMemorySharedPreferences())
        val port = FakeHostPort().apply {
            deferStartStatusTransition = true
            asyncStop = true
        }
        val controller = FlutterWorkspaceController(port, settings, themeStore)
        val initial = controller.getWorkspaceSnapshot()
        assertEquals("inst-ubuntu", port.telemetryInstanceIds.last())

        // Switch active instance -> telemetry queries active instance ID
        controller.selectActiveInstance("inst-debian")
        assertEquals("inst-debian", port.telemetryInstanceIds.last())

        // Start stopped instance when backend stays STOPPED immediately after accepted
        val firstStart = controller.startInstance(
            CommandRequest("req-async-1", "inst-debian", initial.version, false),
        )
        assertEquals(CommandStatus.ACCEPTED, firstStart.status)
        val pendingSnap = controller.getWorkspaceSnapshot()
        assertEquals("req-async-1", pendingSnap.pendingCommand?.requestId)
        assertEquals("start", pendingSnap.pendingCommand?.action)
        assertEquals(InstanceStatus.PREPARING, pendingSnap.instances.first { it.id == "inst-debian" }.status)
        assertFalse(pendingSnap.instances.first { it.id == "inst-debian" }.canStop)
        val prematureReset = controller.resetInstanceState(
            CommandRequest("req-reset-during-start", "inst-debian", pendingSnap.version, false),
        )
        assertEquals("START_IN_PROGRESS", prematureReset.errorCode)

        // Rapid second tap with a NEW requestId is still deduplicated while start is pending
        val secondStart = controller.startInstance(
            CommandRequest("req-async-2", "inst-debian", pendingSnap.version, false),
        )
        assertEquals(CommandStatus.DEDUPLICATED, secondStart.status)
        assertEquals(1, port.startedInstances.size)

        // Returning from background during a cold launch must not enable another launch.
        controller.reconcilePendingOnHostResume()
        assertEquals("req-async-1", controller.refreshWorkspace().pendingCommand?.requestId)
        val index = port.records.indexOfFirst { it.id == "inst-debian" }
        val progress = "首次装配 · 解包和配置系统 · 已用6分12秒"
        port.records[index] = port.records[index].copy(status = InstanceStatus.PREPARING, statusDetail = progress)
        val assembling = controller.refreshWorkspace().instances.first { it.id == "inst-debian" }
        assertEquals(progress, assembling.statusDetail)
        assertFalse(assembling.canStop || assembling.canOpenTerminal || assembling.canLaunch)
        port.records[index] = port.records[index].copy(status = InstanceStatus.RUNNING, liveSessionAlive = false)
        val connecting = controller.refreshWorkspace()
        assertEquals(InstanceStatus.PREPARING, connecting.instances.first { it.id == "inst-debian" }.status)
        assertEquals("req-async-1", connecting.pendingCommand?.requestId)
        port.records[index] = port.records[index].copy(
            status = InstanceStatus.DISCONNECTED, statusDetail = "stale transport status",
        )
        val stillConnecting = controller.refreshWorkspace()
        assertEquals(InstanceStatus.PREPARING, stillConnecting.instances.first { it.id == "inst-debian" }.status)
        assertEquals("正在启动 Linux，终端就绪后可连接",
            stillConnecting.instances.first { it.id == "inst-debian" }.statusDetail)
        assertEquals("req-async-1", stillConnecting.pendingCommand?.requestId)
        val earlyStop = controller.stopInstance(
            CommandRequest("too-early-stop", "inst-debian", stillConnecting.version, false),
        )
        assertEquals("START_IN_PROGRESS", earlyStop.errorCode)
        assertEquals("req-async-1", controller.getWorkspaceSnapshot().pendingCommand?.requestId)
        port.records[index] = port.records[index].copy(status = InstanceStatus.RUNNING, liveSessionAlive = true)
        assertNull(controller.refreshWorkspace().pendingCommand)

        // Async stop keeps pendingCommand until backend confirms STOPPED
        val stopRes = controller.stopInstance(
            CommandRequest("req-stop-1", "inst-ubuntu", controller.getWorkspaceSnapshot().version, false),
        )
        assertEquals(CommandStatus.ACCEPTED, stopRes.status)
        assertEquals("stop", controller.getWorkspaceSnapshot().pendingCommand?.action)
        port.records[0] = port.records[0].copy(status = InstanceStatus.STOPPED, liveSessionAlive = false)
        assertNull(controller.refreshWorkspace().pendingCommand)
    }

    @Test
    fun staleHomeAndDetailCommandsCannotBypassArchPowerBlock() {
        val port = FakeHostPort()
        val controller = FlutterWorkspaceController(
            port, SettingsManager(InMemorySharedPreferences()), ThemeStore(InMemorySharedPreferences()),
        )
        val initial = controller.getWorkspaceSnapshot()
        val i = port.records.indexOfFirst { it.id == "inst-ubuntu" }
        val original = port.records[i].copy(distroId = "arch")
        port.records[i] = original.copy(powerBlockReason = "升级中")
        fun command(name: String) = CommandRequest(name, original.id, initial.version, name == "force")
        for (name in listOf("stop", "force", "restart")) {
            val result = if (name == "restart") controller.restartInstance(command(name))
                else controller.stopInstance(command(name))
            assertEquals("ARCH_UPGRADE_BUSY", result.errorCode)
        }
        val snapshot = controller.refreshWorkspace()
        assertNull(snapshot.pendingCommand)
        val item = snapshot.instances.single { it.id == original.id }
        assertTrue(item.canOpenTerminal)
        assertFalse(item.canStop)
        assertEquals("升级中", item.statusDetail)
        port.records[i] = original
        assertTrue(controller.refreshWorkspace().instances.single { it.id == original.id }.canStop)
    }

    @Test
    fun incompleteListDoesNotDiscardTwoStopsOrAReportedFailure() {
        val port = FakeHostPort().apply {
            asyncStop = true
            records[1] = records[1].copy(status = InstanceStatus.RUNNING, liveSessionAlive = true)
        }
        val saved = port.records.toList()
        var deleted = false
        val controller = FlutterWorkspaceController(
            object : WorkspaceHostPort by port {
                override fun confirmedMissing(instanceId: String) = deleted
            },
            SettingsManager(InMemorySharedPreferences()), ThemeStore(InMemorySharedPreferences()),
        )
        val ids = saved.take(2).map { it.id }
        fun stop(id: String) {
            val result = controller.stopInstance(CommandRequest("wait-$id", id, controller.refreshWorkspace().version, false))
            assertEquals(CommandStatus.ACCEPTED, result.status)
        }
        ids.forEach(::stop)
        port.records.clear()
        assertEquals("wait-${ids.last()}", controller.refreshWorkspace().pendingCommand?.requestId)
        port.records.addAll(saved)
        controller.refreshWorkspace()
        for (id in ids) {
            assertEquals("wait-$id", controller.failStop(id, "wait-$id", "STOP_IO")?.requestId)
        }
        port.records.clear()
        assertEquals("STOP_IO", controller.refreshWorkspace().lastError?.message)
        port.records.addAll(saved)
        controller.stopInstance(CommandRequest("final", ids.first(), controller.refreshWorkspace().version, true))
        port.records.removeAt(0)
        deleted = true
        controller.refreshWorkspace()
        assertNull(controller.failStop(ids.first(), "final", "已删除"))
    }

    @Test
    fun restartFailureHasItsOwnReceiptWhenPeerStopClearsTheSharedError() {
        val port = FakeHostPort().apply {
            asyncStop = true
            records[1] = records[1].copy(status = InstanceStatus.RUNNING, liveSessionAlive = true)
        }
        val controller = FlutterWorkspaceController(
            object : WorkspaceHostPort by port {
                override fun requestRestartInstance(instanceId: String) = HostActionOutcome(accepted = true)
            },
            SettingsManager(InMemorySharedPreferences()), ThemeStore(InMemorySharedPreferences()),
        )
        val id = port.records.first().id
        val request = CommandRequest("restart-a", id, controller.refreshWorkspace().version, false)
        assertEquals(CommandStatus.ACCEPTED, controller.restartInstance(request).status)
        val receipt = checkNotNull(controller.finishStart(id, request.requestId, "旧会话仍在运行"))
        controller.stopInstance(CommandRequest("stop-b", port.records[1].id, controller.getWorkspaceSnapshot().version, false))
        val snap = controller.refreshWorkspace()
        assertNull(snap.lastError)
        assertEquals(InstanceStatus.RUNNING, snap.instances.first().status)
        assertEquals("restart-a", receipt.requestId)
        assertEquals("RESTART_FAILED", receipt.errorCode)
        assertEquals(CommandStatus.FAILED, receipt.status)
    }

    @Test
    fun concurrentStopsRetainBothReceiptsAndRetireOldAttempts() {
        val port = FakeHostPort().apply {
            asyncStop = true
            records[1] = records[1].copy(status = InstanceStatus.RUNNING, liveSessionAlive = true)
        }
        val controller = FlutterWorkspaceController(
            port, SettingsManager(InMemorySharedPreferences()), ThemeStore(InMemorySharedPreferences()),
        )
        val first = port.records[0].id
        val second = port.records[1].id
        fun stop(id: String, request: String) {
            val command = CommandRequest(request, id, controller.getWorkspaceSnapshot().version, false)
            assertEquals(CommandStatus.ACCEPTED, controller.stopInstance(command).status)
        }
        stop(first, "a")
        stop(second, "b")
        assertNull(controller.failStop(second, "a", "错配"))
        assertEquals("a", controller.failStop(first, "a", "STOP_IO")?.requestId)
        assertEquals("b", controller.refreshWorkspace().pendingCommand?.requestId)
        assertEquals("b", controller.failStop(second, "b", "STOP_TIMEOUT")?.requestId)
        assertNull(controller.failStop(first, "a", "重复"))
        stop(first, "old")
        stop(first, "new")
        assertNull(controller.failStop(first, "old", "过期"))
        stop(second, "peer")
        port.records[0] = port.records[0].copy(status = InstanceStatus.STOPPED, liveSessionAlive = false)
        assertEquals("peer", controller.refreshWorkspace().pendingCommand?.requestId)
        assertNull(controller.failStop(first, "new", "停机后迟到"))
        assertEquals("peer", controller.failStop(second, "peer", "STOP_IO")?.requestId)
    }

    @Test
    fun missingInstanceDoesNotReflectUntrustedIdentifiersIntoMessages() {
        val controller = FlutterWorkspaceController(
            FakeHostPort(), SettingsManager(InMemorySharedPreferences()), ThemeStore(InMemorySharedPreferences()),
        )
        val id = "content://example/private.zip"
        val request = CommandRequest("gone", id, controller.getWorkspaceSnapshot().version, false)
        val missing = controller.stopInstance(request)
        assertEquals("INSTANCE_NOT_FOUND", missing.errorCode)
        assertFalse(missing.message.orEmpty().contains(id))
        assertFalse(controller.selectActiveInstance(id).message.orEmpty().contains(id))
    }

    @Test
    fun stopFailureUnlocksTerminalAndOnlyClearsItsOwnRequest() {
        val port = FakeHostPort().apply { asyncStop = true }
        val controller = FlutterWorkspaceController(
            port, SettingsManager(InMemorySharedPreferences()), ThemeStore(InMemorySharedPreferences()),
        )
        val id = "inst-ubuntu"
        val stop = CommandRequest("stop-1", id, controller.getWorkspaceSnapshot().version, false)
        assertEquals(CommandStatus.ACCEPTED, controller.stopInstance(stop).status)
        assertNull(controller.failStop(id, "stale", "旧请求"))
        assertEquals("stop-1", controller.refreshWorkspace().pendingCommand?.requestId)
        val failed = controller.failStop(id, stop.requestId, "控制通道仍在初始化")
        assertEquals(CommandStatus.FAILED, failed?.status)
        val snap = controller.refreshWorkspace()
        assertNull(snap.pendingCommand)
        assertTrue(snap.instances.first().canOpenTerminal)
        assertEquals("STOP_FAILED", snap.lastError?.code)
        assertEquals(CommandStatus.COMPLETED, controller.openTerminal(
            CommandRequest("resume", id, snap.version, false),
        ).status)
        assertEquals(id, port.launchedTerminals.single().id)
    }

    @Test
    fun restartRemainsPendingAcrossOldBootAndStoppedUntilItsOwnLaunchReturns() {
        val port = FakeHostPort()
        val restarts = mutableListOf<String>()
        val controller = FlutterWorkspaceController(
            object : WorkspaceHostPort by port {
                override fun requestRestartInstance(instanceId: String): HostActionOutcome {
                    restarts.add(instanceId)
                    return HostActionOutcome(accepted = true)
                }
            },
            SettingsManager(InMemorySharedPreferences()), ThemeStore(InMemorySharedPreferences()),
        )
        val id = "inst-ubuntu"
        fun restart(request: String) = controller.restartInstance(
            CommandRequest(request, id, controller.getWorkspaceSnapshot().version, false),
        )
        fun checkPending() {
            val snap = controller.refreshWorkspace()
            assertEquals("restart", snap.pendingCommand?.action)
            assertEquals("first", snap.pendingCommand?.requestId)
            val target = snap.instances.first { it.id == id }
            assertEquals(InstanceStatus.PREPARING, target.status)
            assertFalse(target.canLaunch || target.canStop || target.canOpenTerminal)
        }
        assertEquals(CommandStatus.ACCEPTED, restart("first").status)
        checkPending()
        assertEquals(CommandStatus.DEDUPLICATED, restart("second").status)
        controller.reconcilePendingOnHostResume()
        controller.finishStart(id, "stale", "old failure")
        val old = port.records.first()
        port.records[0] = old.copy(status = InstanceStatus.STOPPED, liveSessionAlive = false)
        checkPending()
        assertEquals(CommandStatus.DEDUPLICATED, controller.startInstance(
            CommandRequest("start", id, controller.getWorkspaceSnapshot().version, false),
        ).status)
        port.records[0] = old
        val confirmation = checkNotNull(controller.finishStart(id, "first", null))
        val completed = controller.refreshWorkspace()
        assertEquals(CommandStatus.COMPLETED, confirmation.status)
        assertEquals(completed.version, confirmation.resultingVersion)
        assertNull(controller.finishStart(id, "first", "late failure"))
        assertEquals(InstanceStatus.RUNNING, completed.instances.first().status)
        assertNull(completed.pendingCommand)
        assertEquals(listOf(id), restarts)
        assertTrue(port.startedInstances.isEmpty())

        assertEquals(CommandStatus.ACCEPTED, restart("third").status)
        controller.finishStart(id, "third", "停止未确认")
        val failed = controller.refreshWorkspace()
        assertEquals("RESTART_FAILED", failed.lastError?.code)
        assertEquals("停止未确认", failed.lastError?.message)
        assertEquals(InstanceStatus.RUNNING, failed.instances.first().status)
        assertNull(failed.pendingCommand)
    }

    @Test
    fun failedGuestLaunchReleasesOnlyTheMatchingRequestAndAllowsRetry() {
        val controller = FlutterWorkspaceController(
            FakeHostPort().apply { deferStartStatusTransition = true },
            SettingsManager(InMemorySharedPreferences()), ThemeStore(InMemorySharedPreferences()),
        )
        val start = CommandRequest("first", "inst-debian", controller.getWorkspaceSnapshot().version, false)
        assertEquals(CommandStatus.ACCEPTED, controller.startInstance(start).status)
        controller.finishStart("inst-debian", "stale", "old failure")
        assertEquals("first", controller.refreshWorkspace().pendingCommand?.requestId)
        controller.finishStart("inst-debian", "first", "请检查根盘")
        val snapshot = controller.refreshWorkspace()
        assertNull(snapshot.pendingCommand)
        assertEquals("START_FAILED", snapshot.lastError?.code)
        assertEquals("inst-debian", snapshot.lastError?.instanceId)
        assertEquals(CommandStatus.ACCEPTED, controller.startInstance(
            CommandRequest("second", "inst-debian", snapshot.version, false),
        ).status)
        assertNull(controller.refreshWorkspace().lastError)
    }

    @Test
    fun terminalPreviewProjectsNativePreferencesAndWallpaperPrecedence() {
        val settings = SettingsManager(InMemorySharedPreferences())
        val store = ThemeStore(InMemorySharedPreferences())
        val workspace = "content://test/workspace"
        val terminal = "content://test/terminal"
        var overrideDecoded = true
        var systemDark = true
        val port = object : WorkspaceHostPort by FakeHostPort() {
            override fun isSystemDark(): Boolean = systemDark
            override fun resolveWallpaperFilePath(uriString: String?): String? = when (uriString) {
                workspace -> "/tmp/workspace.jpg"
                terminal -> if (overrideDecoded) "/tmp/terminal.jpg" else null
                else -> null
            }
        }
        val controller = FlutterWorkspaceController(port, settings, store)
        store.setBackgroundUri(workspace)
        store.setTerminalFontSizeSp(21)
        store.setTerminalLetterSpacingEm(0.125f)
        store.setTerminalLineSpacingPx(6f)
        store.setTerminalScrimAlpha(140)
        settings.isTerminalCursorBlinkEnabled = false
        val inherited = controller.getWorkspaceSnapshot().theme
        assertEquals("/tmp/workspace.jpg", inherited.terminalBackgroundFilePath)
        assertEquals(21L, inherited.terminalFontSizeSp)
        assertEquals(0.125, inherited.terminalLetterSpacingEm!!, 0.0)
        assertEquals(6.0, inherited.terminalLineSpacingPx!!, 0.0)
        assertEquals(140L, inherited.terminalScrimAlpha)
        assertFalse(inherited.cursorBlink)
        for (dark in listOf(true, false)) {
            systemDark = dark
            // Both Activity and bridge use application configuration; a context-free
            // ThemeStore.resolve() would instead infer night mode from the stored preset.
            val nativeTheme = store.resolveForMode(dark)
            val projectedTheme = controller.refreshWorkspace().theme
            assertEquals(nativeTheme.terminalForeground.toLong() and 0xFFFFFFFFL, projectedTheme.terminalFgArgb)
            assertEquals(nativeTheme.terminalBackground.toLong() and 0xFFFFFFFFL, projectedTheme.terminalBgArgb)
            assertEquals(nativeTheme.ansi.map { it.toLong() and 0xFFFFFFFFL }, projectedTheme.ansiColors)
        }

        store.setTerminalBackgroundUri(terminal)
        val explicit = controller.refreshWorkspace().theme
        assertEquals("/tmp/workspace.jpg", explicit.backgroundFilePath)
        assertEquals("/tmp/terminal.jpg", explicit.terminalBackgroundFilePath)
        overrideDecoded = false
        assertNull(controller.refreshWorkspace().theme.terminalBackgroundFilePath)
        store.setTerminalBackgroundUri(null)
        assertEquals("/tmp/workspace.jpg", controller.refreshWorkspace().theme.terminalBackgroundFilePath)
    }

    @Test
    fun themeStudioBridgeMutationsPersistToThemeStoreAndSettingsManager() {
        val settings = SettingsManager(InMemorySharedPreferences())
        val themeStore = ThemeStore(InMemorySharedPreferences())
        val controller = FlutterWorkspaceController(FakeHostPort(), settings, themeStore)

        // Default flagship preset resolves to mascot-dark under dark system mode with 16 ANSI colors
        val initial = controller.getWorkspaceSnapshot()
        assertEquals("mascot-dark", initial.theme.themeId)
        assertEquals(16, initial.theme.ansiColors.size)
        assertEquals(-1L, initial.theme.cornerRadiusDp)
        assertEquals(16, themeStore.cornerRadiusDp())
        assertEquals(16L, controller.setCornerRadiusDp(16L).theme.cornerRadiusDp)

        // Switch preset -> persisted in ThemeStore
        val everforestSnap = controller.setThemeId("everforest")
        assertEquals("everforest", themeStore.themeId())
        assertEquals("everforest", everforestSnap.theme.themeId)

        // Custom accent, opacity, corner radius, font, scrim, cursor blink
        val accentSnap = controller.setCustomAccent(0xFF9B87C4L)
        assertEquals(0xFF9B87C4.toInt(), themeStore.customAccent())
        assertEquals(0xFF9B87C4L, accentSnap.theme.customAccentArgb)

        val opacitySnap = controller.setSurfaceOpacityPercent(82L)
        assertEquals(82, themeStore.uiSurfaceOpacityPercent())
        assertEquals(82L, opacitySnap.theme.surfaceOpacityPercent)

        val cornerSnap = controller.setCornerRadiusDp(20L)
        assertEquals(20, themeStore.cornerRadiusDp())
        assertEquals(20L, cornerSnap.theme.cornerRadiusDp)

        val fontSnap = controller.setFontChoice("mono")
        assertEquals("mono", themeStore.uiFontChoice())
        assertEquals("mono", fontSnap.theme.fontChoice)

        val scrimSnap = controller.setTerminalScrimAlpha(140L)
        assertEquals(140, themeStore.terminalScrimAlpha())
        assertEquals(140L, scrimSnap.theme.terminalScrimAlpha)

        val blinkSnap = controller.setCursorBlink(false)
        assertFalse(settings.isTerminalCursorBlinkEnabled)
        assertFalse(blinkSnap.theme.cursorBlink)

        // Save custom slot 0 & apply immediately -> resolves custom:1
        val slot = CustomThemeSlotData(
            slotIndex = 0L,
            name = "Lavender Lab",
            isDark = true,
            backgroundArgb = 0xFF0E0C12L,
            surfaceArgb = 0xFF1A1620L,
            primaryArgb = 0xFF9B87C4L,
            accentArgb = 0xFFB9A6DCL,
            textArgb = 0xFFEFEAF5L,
            textDimArgb = 0xFFA79FB5L,
            terminalBgArgb = 0xFF0B0910L,
            terminalFgArgb = 0xFFEFEAF5L,
        )
        val slotSnap = controller.saveCustomSlot(slot, true)
        assertEquals("custom:1", themeStore.themeId())
        assertEquals("Lavender Lab", themeStore.customSlot(0)?.name)
        assertEquals("custom:1", slotSnap.theme.themeId)
        assertEquals(0xFFEFEAF5L, slotSnap.theme.terminalFgArgb)

        // Terminal-only font and prompt-symbol overrides never alter outer app UI text or accent
        val uiTextBefore = slotSnap.theme.textArgb
        val uiAccentBefore = slotSnap.theme.accentArgb
        val fgSnap = controller.setTerminalCustomForeground(0xFF50FA7BL)
        assertEquals(0xFF50FA7B.toInt(), themeStore.terminalCustomForeground())
        assertEquals(0xFF50FA7BL, fgSnap.theme.terminalCustomFgArgb)
        assertEquals(0xFF50FA7BL, fgSnap.theme.terminalFgArgb)
        assertEquals("outer UI text must stay unchanged", uiTextBefore, fgSnap.theme.textArgb)

        val symSnap = controller.setTerminalPromptAccent(0xFFFF79C6L)
        assertEquals(0xFFFF79C6.toInt(), themeStore.terminalPromptAccent())
        assertEquals(0xFFFF79C6L, symSnap.theme.terminalPromptAccentArgb)
        assertEquals(0xFFFF79C6L, symSnap.theme.ansiColors[2])
        assertEquals(0xFFFF79C6L, symSnap.theme.ansiColors[5])
        assertEquals("outer UI text must stay unchanged", uiTextBefore, symSnap.theme.textArgb)
        assertEquals("outer UI accent must stay unchanged", uiAccentBefore, symSnap.theme.accentArgb)

        val resetFgSnap = controller.setTerminalCustomForeground(null)
        assertNull(themeStore.terminalCustomForeground())
        assertNull(resetFgSnap.theme.terminalCustomFgArgb)
        assertEquals(0xFFEFEAF5L, resetFgSnap.theme.terminalFgArgb)
        val resetSymSnap = controller.setTerminalPromptAccent(null)
        assertNull(themeStore.terminalPromptAccent())
        assertNull(resetSymSnap.theme.terminalPromptAccentArgb)

        // Clear active custom slot -> falls back safely to catalog default
        val clearedSnap = controller.clearCustomSlot(0L)
        assertNull(themeStore.customSlot(0))
        assertTrue(clearedSnap.theme.themeId.startsWith("mascot-"))

        // Clear background wallpaper
        themeStore.setBackgroundUri("content://com.orchestella.test/wall.png")
        val clearedBg = controller.clearBackgroundWallpaper()
        assertNull(themeStore.backgroundUri())
        assertNull(clearedBg.theme.backgroundUri)
    }

    @Test
    fun stage2aGuardsDeletePhraseRunningHardwareEditAndPortForwardRange() {
        val settings = SettingsManager(InMemorySharedPreferences())
        val themeStore = ThemeStore(InMemorySharedPreferences())
        val port = FakeHostPort()
        val controller = FlutterWorkspaceController(port, settings, themeStore)

        // Delete rejects wrong confirm phrase
        val badPhrase = controller.deleteInstance(
            InstanceDeleteRequest("del-1", "inst-debian", "wrong"),
        )
        assertEquals(CommandStatus.REJECTED, badPhrase.status)
        assertEquals("DELETE_CONFIRM_MISMATCH", badPhrase.errorCode)

        // Delete rejects running instance even with exact phrase
        val delRunning = controller.deleteInstance(
            InstanceDeleteRequest("del-2", "inst-ubuntu", FlutterWorkspaceController.DELETE_CONFIRM_PHRASE),
        )
        assertEquals(CommandStatus.REJECTED, delRunning.status)
        assertEquals("DELETE_RUNNING_FORBIDDEN", delRunning.errorCode)

        // Hardware edit rejects running instance and disk shrink
        val hwRunning = controller.updateInstanceHardware(
            InstanceHardwareUpdateRequest("hw-1", "inst-ubuntu", 4L, 2048L, 16L, false),
        )
        assertEquals(CommandStatus.REJECTED, hwRunning.status)
        assertEquals("HARDWARE_EDIT_REQUIRES_STOPPED", hwRunning.errorCode)

        val hwShrink = controller.updateInstanceHardware(
            InstanceHardwareUpdateRequest("hw-2", "inst-debian", 2L, 2048L, 4L, false),
        )
        assertEquals(CommandStatus.REJECTED, hwShrink.status)
        assertEquals("DISK_SHRINK_FORBIDDEN", hwShrink.errorCode)

        // Port forward rejects privileged host port (<1024), accepts UDP, and rejects unconfirmed 0.0.0.0
        val badPort = controller.addPortForward(
            PortForwardMutationRequest("pf-1", "inst-ubuntu", null, PortProtocolValue.TCP, 80L, 80L, "http", "127.0.0.1", false),
        )
        assertEquals(CommandStatus.REJECTED, badPort.status)
        assertEquals("INVALID_HOST_PORT", badPort.errorCode)

        val udpAccepted = controller.addPortForward(
            PortForwardMutationRequest("pf-2", "inst-ubuntu", null, PortProtocolValue.UDP, 8080L, 8080L, "udp", "127.0.0.1", false),
        )
        assertEquals(CommandStatus.COMPLETED, udpAccepted.status)

        val unconfirmedLan = controller.addPortForward(
            PortForwardMutationRequest("pf-3", "inst-ubuntu", null, PortProtocolValue.TCP, 8081L, 8081L, "lan", "0.0.0.0", false),
        )
        assertEquals(CommandStatus.REJECTED, unconfirmedLan.status)
        assertEquals("LAN_EXPOSURE_UNCONFIRMED", unconfirmedLan.errorCode)

        // Cold backup rejects running instance
        val backupRunning = controller.exportInstanceBackup(
            CommandRequest("bk-1", "inst-ubuntu", 1L, false),
        )
        assertEquals(CommandStatus.REJECTED, backupRunning.status)
        assertEquals("COLD_BACKUP_REQUIRES_STOPPED", backupRunning.errorCode)

        // SSH save rejects invalid port
        val badSsh = controller.saveSshProfile(
            SshProfileData("s1", "bad", "127.0.0.1", 0L, "root", "PASSWORD", null, "", ""),
        )
        assertEquals(CommandStatus.REJECTED, badSsh.status)
        assertEquals("INVALID_SSH_PORT", badSsh.errorCode)
    }

    @Test
    fun archivePickerReceiptsMatchHostRequestsAndNeverImplyCompletion() {
        val port = FakeHostPort()
        val controller = FlutterWorkspaceController(
            port, SettingsManager(InMemorySharedPreferences()), ThemeStore(InMemorySharedPreferences()),
        )
        val export = controller.exportInstanceBackup(CommandRequest("export:one", "inst-debian", 1L, false))
        val first = controller.importInstanceArchive()
        val second = controller.importInstanceArchive()
        assertTrue(listOf(export, first, second).all { it.status == CommandStatus.ACCEPTED })
        assertEquals("export:one", export.requestId)
        assertTrue(first.requestId.startsWith("distro:import_archive:"))
        assertFalse(first.requestId == second.requestId)
        assertEquals(
            listOf("inst-debian" to export.requestId, null to first.requestId, null to second.requestId),
            port.archiveRequests,
        )
    }

    @Test
    fun stage2bCreateInstanceValidatesHostnameUsernameQuotaAndDeduplicates() {
        val settings = SettingsManager(InMemorySharedPreferences())
        val themeStore = ThemeStore(InMemorySharedPreferences())
        val controller = FlutterWorkspaceController(FakeHostPort(), settings, themeStore)

        val badHost = controller.createInstance(
            CreateInstanceRequestData(
                requestId = "wiz-1",
                distroId = "ubuntu",
                engineId = "uml",
                mirrorSource = "TUNA",
                useLocalRootfs = true,
                customRootfsUri = null,
                cpuCores = 2L,
                ramMb = 2048L,
                diskGb = 12L,
                hostname = "-bad-host",
                defaultUser = "ubuntu",
                password = "",
                enableSshForward = true,
                sshHostPort = 2222L,
                autoUpdateOnFirstBoot = false,
            ),
        )
        assertEquals(CommandStatus.REJECTED, badHost.status)
        assertEquals("INVALID_HOSTNAME", badHost.errorCode)

        val badUser = controller.createInstance(
            CreateInstanceRequestData(
                requestId = "wiz-2",
                distroId = "ubuntu",
                engineId = "uml",
                mirrorSource = "TUNA",
                useLocalRootfs = true,
                customRootfsUri = null,
                cpuCores = 2L,
                ramMb = 2048L,
                diskGb = 12L,
                hostname = "ubuntu-ok",
                defaultUser = "1BadUser",
                password = "",
                enableSshForward = true,
                sshHostPort = 2222L,
                autoUpdateOnFirstBoot = false,
            ),
        )
        assertEquals(CommandStatus.REJECTED, badUser.status)
        assertEquals("INVALID_USERNAME", badUser.errorCode)

        val dupReq = controller.createInstance(
            CreateInstanceRequestData(
                requestId = "wiz-2",
                distroId = "ubuntu",
                engineId = "uml",
                mirrorSource = "TUNA",
                useLocalRootfs = true,
                customRootfsUri = null,
                cpuCores = 2L,
                ramMb = 2048L,
                diskGb = 12L,
                hostname = "ubuntu-ok",
                defaultUser = "ubuntu",
                password = "",
                enableSshForward = true,
                sshHostPort = 2222L,
                autoUpdateOnFirstBoot = false,
            ),
        )
        assertEquals(CommandStatus.DEDUPLICATED, dupReq.status)
    }

    @Test
    fun stage2cSettingsRoundtripPersistsAllOrchestellaSettingsKeys() {
        val prefs = InMemorySharedPreferences()
        val settings = SettingsManager(prefs)
        val themeStore = ThemeStore(InMemorySharedPreferences())
        var storedMotion = "standard"
        var storedMirror = "MULTI_TIER"
        var storedOrder = listOf("Primary", "Storage", "Metrics", "Recent")
        var storedHidden = emptyList<String>()
        var shellEnabled = true

        val port = object : WorkspaceHostPort by FakeHostPort() {
            override fun readConfigPreferences() = Pair(storedMotion, storedMirror)
            override fun writeConfigPreferences(sectionMotion: String, defaultMirror: String) {
                storedMotion = sectionMotion
                storedMirror = defaultMirror
            }
            override fun readDashboardLayout() = Pair(storedOrder, storedHidden)
            override fun writeDashboardLayout(order: List<String>, hidden: List<String>) {
                storedOrder = order
                storedHidden = hidden
            }
            override fun isFlutterShellEnabled() = shellEnabled
            override fun setFlutterShellEnabled(enabled: Boolean): HostActionOutcome {
                shellEnabled = enabled
                return HostActionOutcome(accepted = true, completed = true)
            }
        }
        val controller = FlutterWorkspaceController(port, settings, themeStore)
        val updated = controller.updateAppSettings(
            AppSettingsData(
                bootAutoStart = true,
                updateCheckEnabled = false,
                batteryPolicy = "PERFORMANCE",
                terminalCursorBlink = false,
                terminalKeepScreenOn = true,
                terminalCanvasRenderer = false,
                terminalBellHaptic = false,
                terminalBellFlash = false,
                acceleratorLaneEnabled = true,
                stageTraceDiagnosticsEnabled = true,
                desktopClipboardSync = false,
                umlDisplayShmEnabled = false,
                sectionMotion = "reduced",
                defaultMirror = "TUNA",
                dashboardCardOrder = listOf("Metrics", "Primary", "Storage", "Recent"),
                dashboardHiddenCards = listOf("Recent"),
                flutterShellEnabled = false,
            ),
        )

        assertTrue(settings.isBootAutoStartEnabled)
        assertFalse(settings.isUpdateCheckEnabled)
        assertEquals("PERFORMANCE", settings.batteryPolicy.name)
        assertFalse(settings.isTerminalCursorBlinkEnabled)
        assertTrue(settings.isTerminalKeepScreenOn)
        assertFalse(settings.isTerminalCanvasRendererEnabled)
        assertFalse(settings.isTerminalBellHapticEnabled)
        assertFalse(settings.isTerminalBellFlashEnabled)
        assertTrue(settings.isAcceleratorLaneEnabled)
        assertTrue(settings.isStageTraceDiagnosticsEnabled)
        assertFalse(settings.isDesktopClipboardSyncEnabled)
        assertFalse(settings.isUmlDisplayShmEnabled)
        assertEquals("reduced", updated.sectionMotion)
        assertEquals("TUNA", updated.defaultMirror)
        assertEquals(listOf("Metrics", "Primary", "Storage", "Recent"), updated.dashboardCardOrder)
        assertEquals(listOf("Recent"), updated.dashboardHiddenCards)
        assertFalse(updated.flutterShellEnabled)
    }

    @Test
    fun offlineStopReconcilerGuardsInFlightLaunchAndResetsDisconnectedAndSuspended() {
        val root = ApplicationProvider.getApplicationContext<Context>().filesDir.toPath()
        val store = InstanceLifecycle.FileStore(root.resolve("instances"))
        val controller = InstanceLifecycle.Controller(store, Clock.systemUTC())
        val disk = root.resolve("offline.raw")
        val bytes = byteArrayOf(1, 2, 3)
        Files.write(disk, bytes)
        val id = controller.create(InstanceLifecycle.DistroReference("debian", "13"), disk).id()
        controller.beginProvisioning(id)
        controller.completeProvisioning(id)
        val missing = FlutterLifecycleDelegation.reconcileOfflineStop(store, java.util.UUID.randomUUID().toString()) {
            throw AssertionError("missing target must not be probed")
        }
        assertEquals("INSTANCE_NOT_FOUND", missing.errorCode)

        for (state in listOf(State.RUNNING, State.SUSPENDED, State.CRASHED, State.INTERRUPTED)) {
            controller.start(id)
            when (state) {
                State.SUSPENDED -> controller.suspend(id)
                State.CRASHED -> controller.recordCrash(id, 1, null, "exit 1")
                State.INTERRUPTED -> controller.reconcileAfterHostDeath(id, State.INTERRUPTED)
                else -> Unit
            }
            val refused = FlutterLifecycleDelegation.reconcileOfflineStop(store, id) { StopResult.UNCONFIRMED }
            assertEquals("STOP_UNCONFIRMED", refused.errorCode)
            assertFalse(refused.accepted || refused.completed)
            assertEquals(state, store.load(id).state())
            val unavailable = FlutterLifecycleDelegation.reconcileOfflineStop(store, id) { throw java.io.IOException() }
            assertEquals("STOP_UNCONFIRMED", unavailable.errorCode)
            assertEquals(state, store.load(id).state())
            val result = FlutterLifecycleDelegation.reconcileOfflineStop(store, id) { StopResult.ALREADY_STOPPED }
            assertTrue(result.accepted && result.completed)
            assertEquals(State.STOPPED, store.load(id).state())
            assertArrayEquals(bytes, Files.readAllBytes(disk))
        }
    }

    @Test
    fun resetRejectsLaunchDuringProbeAndExplicitDetailCannotBypassIt() {
        Robolectric.buildActivity(Activity::class.java).setup().use { source ->
            val activity = source.get()
            val root = activity.filesDir.toPath()
            val store = InstanceLifecycle.FileStore(root.resolve("instances"))
            val controller = InstanceLifecycle.Controller(store, Clock.systemUTC())
            val id = controller.create(InstanceLifecycle.DistroReference("debian", "13"), root.resolve("race.raw")).id()
            controller.beginProvisioning(id)
            controller.completeProvisioning(id)
            controller.start(id)
            val port = AndroidWorkspaceHostPort(
                activity, store, { error("unexpected launch") }, { _, _ -> error("unexpected stop") },
            )
            val leases = UmlRootReservationRegistry.defaultRegistry()
            val reservation = leases.acquire(store.load(id).rootVolume(), id, "offline-owner")
            try {
                assertEquals("STOP_UNCONFIRMED", port.resetInstanceState(id).errorCode)
                assertEquals(State.RUNNING, store.load(id).state())
            } finally {
                leases.release(reservation)
            }
            var generation: String? = null
            try {
                val raced = FlutterLifecycleDelegation.reconcileOfflineStop(store, id) {
                    generation = checkNotNull(InstanceLaunchGuard.begin(id))
                    StopResult.ALREADY_STOPPED
                }
                assertEquals("STOP_UNCONFIRMED", raced.errorCode)
                assertEquals("LAUNCH_IN_FLIGHT", port.resetInstanceState(id).errorCode)
                assertEquals(State.RUNNING, store.load(id).state())
            } finally {
                generation?.let { InstanceLaunchGuard.end(id, it) }
            }
            val changed = FlutterLifecycleDelegation.reconcileOfflineStop(store, id) {
                controller.suspend(id)
                StopResult.CONFIRMED
            }
            assertEquals("STOP_UNCONFIRMED", changed.errorCode)
            assertEquals(State.SUSPENDED, store.load(id).state())
        }
    }

    @Test
    fun restartOfflineLaunchesImmediatelyAfterSynchronousResetAndPropagatesRefusal() {
        var starts = 0

        // Disconnected instance reset completes synchronously -> restart MUST launch immediately.
        val disconnectedRestart = FlutterLifecycleDelegation.restartOffline(
            stopAction = { HostActionOutcome(accepted = true, completed = true, message = "已复位") },
            startAction = {
                starts++
                HostActionOutcome(accepted = true, completed = false, message = "已启动")
            },
        )
        assertTrue(disconnectedRestart.accepted)
        assertEquals("已启动", disconnectedRestart.message)
        assertEquals(1, starts)

        // Failed/refused stop (e.g. LAUNCH_IN_FLIGHT) must propagate error without starting.
        val refusedRestart = FlutterLifecycleDelegation.restartOffline(
            stopAction = {
                HostActionOutcome(accepted = false, errorCode = "LAUNCH_IN_FLIGHT", message = "正在启动中")
            },
            startAction = {
                starts++
                HostActionOutcome(accepted = true, completed = false)
            },
        )
        assertFalse(refusedRestart.accepted)
        assertEquals("LAUNCH_IN_FLIGHT", refusedRestart.errorCode)
        assertEquals(1, starts)

    }

    @Test
    fun dashboardLayoutPersistsThroughRealSharedPreferencesStoreAcrossColdRestart() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val editStore1 = io.github.nyzeep.orchestella.ui.screens.dashboard.SharedPreferencesDashboardEditStore(context)
        val settingsPrefs = InMemorySharedPreferences()
        val settings = SettingsManager(settingsPrefs)
        val themeStore = ThemeStore(InMemorySharedPreferences())

        fun portBackedBy(store: io.github.nyzeep.orchestella.ui.screens.dashboard.DashboardEditStore): WorkspaceHostPort =
            object : WorkspaceHostPort by FakeHostPort() {
                override fun readDashboardLayout(): Pair<List<String>, List<String>> {
                    val order = io.github.nyzeep.orchestella.ui.screens.dashboard.DashboardEditSpec
                        .ensureCompleteOrder(
                            io.github.nyzeep.orchestella.ui.screens.dashboard.DashboardEditSpec.parseOrder(
                                store.getString(
                                    io.github.nyzeep.orchestella.ui.screens.dashboard.DashboardEditSpec.KEY_ORDER,
                                ),
                            ),
                        ).map { it.name }
                    val hidden = io.github.nyzeep.orchestella.ui.screens.dashboard.DashboardEditSpec
                        .parseHidden(
                            store.getString(
                                io.github.nyzeep.orchestella.ui.screens.dashboard.DashboardEditSpec.KEY_HIDDEN,
                            ),
                        ).map { it.name }
                    return Pair(order, hidden)
                }

                override fun writeDashboardLayout(order: List<String>, hidden: List<String>) {
                    store.putString(
                        io.github.nyzeep.orchestella.ui.screens.dashboard.DashboardEditSpec.KEY_ORDER,
                        order.joinToString(","),
                    )
                    store.putString(
                        io.github.nyzeep.orchestella.ui.screens.dashboard.DashboardEditSpec.KEY_HIDDEN,
                        hidden.joinToString(","),
                    )
                }
            }

        val controller1 = FlutterWorkspaceController(portBackedBy(editStore1), settings, themeStore)
        val current = controller1.getAppSettings()
        val saved = controller1.updateAppSettings(
            current.copy(
                dashboardCardOrder = listOf("Metrics", "Primary", "Recent", "Storage"),
                dashboardHiddenCards = listOf("Storage"),
            ),
        )
        assertEquals(listOf("Metrics", "Primary", "Recent", "Storage"), saved.dashboardCardOrder)
        assertEquals(listOf("Storage"), saved.dashboardHiddenCards)

        // Simulate cold process restart with a fresh SharedPreferencesDashboardEditStore + Controller
        val editStore2 = io.github.nyzeep.orchestella.ui.screens.dashboard.SharedPreferencesDashboardEditStore(context)
        val controller2 = FlutterWorkspaceController(portBackedBy(editStore2), settings, themeStore)
        val reloaded = controller2.getAppSettings()
        assertEquals(listOf("Metrics", "Primary", "Recent", "Storage"), reloaded.dashboardCardOrder)
        assertEquals(listOf("Storage"), reloaded.dashboardHiddenCards)
    }

    @Test
    fun portForwardingAllowsUdpAndConfirmedLanAndRejectsUnconfirmedLan() {
        val captured = mutableListOf<PortForwardMutationRequest>()
        val port = object : WorkspaceHostPort by FakeHostPort() {
            override fun addPortForward(request: PortForwardMutationRequest): HostActionOutcome {
                captured.add(request)
                return HostActionOutcome(accepted = true, completed = true, message = "已添加")
            }
        }
        val controller = FlutterWorkspaceController(
            port,
            SettingsManager(InMemorySharedPreferences()),
            ThemeStore(InMemorySharedPreferences()),
        )

        val unconfirmed = controller.addPortForward(
            PortForwardMutationRequest(
                requestId = "pf-unconfirmed",
                instanceId = "inst-ubuntu",
                protocol = PortProtocolValue.UDP,
                hostPort = 5353L,
                guestPort = 5353L,
                description = "mDNS",
                bindAddress = "0.0.0.0",
                allowLanExposure = false,
            ),
        )
        assertEquals(CommandStatus.REJECTED, unconfirmed.status)
        assertEquals("LAN_EXPOSURE_UNCONFIRMED", unconfirmed.errorCode)
        assertTrue(captured.isEmpty())

        val badBind = controller.addPortForward(
            PortForwardMutationRequest(
                requestId = "pf-badbind",
                instanceId = "inst-ubuntu",
                protocol = PortProtocolValue.TCP,
                hostPort = 8080L,
                guestPort = 80L,
                description = "bad",
                bindAddress = "192.168.1.10",
                allowLanExposure = true,
            ),
        )
        assertEquals(CommandStatus.REJECTED, badBind.status)
        assertEquals("INVALID_BIND_ADDRESS", badBind.errorCode)
        assertTrue(captured.isEmpty())

        val confirmedLanUdp = controller.addPortForward(
            PortForwardMutationRequest(
                requestId = "pf-confirmed",
                instanceId = "inst-ubuntu",
                protocol = PortProtocolValue.UDP,
                hostPort = 5353L,
                guestPort = 5353L,
                description = "mDNS",
                bindAddress = "0.0.0.0",
                allowLanExposure = true,
            ),
        )
        assertEquals(CommandStatus.COMPLETED, confirmedLanUdp.status)
        assertEquals(1, captured.size)
        assertEquals(PortProtocolValue.UDP, captured.single().protocol)
        assertEquals("0.0.0.0", captured.single().bindAddress)
        assertTrue(captured.single().allowLanExposure)
    }

    @Test
    fun serverBasePowerAndWatchdogEndpointsDelegateToHostPort() {
        var batteryOpened = 0
        var bootAuto = false
        var watchdogEnabled = false
        val port = object : WorkspaceHostPort by FakeHostPort() {
            override fun readServerPowerStatus(): ServerPowerStatusData = ServerPowerStatusData(
                isIgnoringBatteryOptimizations = true,
                wakeLockHeld = true,
                wifiLockHeld = true,
                activeLeaseCount = 2L,
                activeLeaseSummary = "VM_INSTANCE(inst-ubuntu), LAN_SSH(inst-ubuntu:1)",
            )

            override fun openBatteryOptimizationSettings(): HostActionOutcome {
                batteryOpened++
                return HostActionOutcome(accepted = true, completed = true, message = "已打开电池设置")
            }

            override fun readWatchdogStatus(instanceId: String): WatchdogStatusData = WatchdogStatusData(
                instanceId = instanceId,
                enabled = watchdogEnabled,
                bootAutoStart = bootAuto,
                state = if (watchdogEnabled) "IDLE" else "DISABLED",
                attemptCount = 1L,
                maxAttempts = 3L,
                nextRetryAtMillis = null,
                lastError = null,
            )

            override fun setInstanceBootAutoStart(instanceId: String, enabled: Boolean): HostActionOutcome {
                bootAuto = enabled
                return HostActionOutcome(accepted = true, completed = true, message = "boot=$enabled")
            }

            override fun setInstanceCrashWatchdog(instanceId: String, enabled: Boolean): HostActionOutcome {
                watchdogEnabled = enabled
                return HostActionOutcome(accepted = true, completed = true, message = "watchdog=$enabled")
            }
        }
        val controller = FlutterWorkspaceController(
            port,
            SettingsManager(InMemorySharedPreferences()),
            ThemeStore(InMemorySharedPreferences()),
        )

        val power = controller.getServerPowerStatus()
        assertTrue(power.isIgnoringBatteryOptimizations)
        assertTrue(power.wakeLockHeld && power.wifiLockHeld)
        assertEquals(2L, power.activeLeaseCount)

        assertEquals(CommandStatus.COMPLETED, controller.openBatteryOptimizationSettings().status)
        assertEquals(1, batteryOpened)

        assertEquals(CommandStatus.COMPLETED, controller.setInstanceBootAutoStart("inst-ubuntu", true).status)
        assertEquals(CommandStatus.COMPLETED, controller.setInstanceCrashWatchdog("inst-ubuntu", true).status)
        val wd = controller.getWatchdogStatus("inst-ubuntu")
        assertTrue(wd.bootAutoStart)
        assertTrue(wd.enabled)
        assertEquals("IDLE", wd.state)
    }
}
