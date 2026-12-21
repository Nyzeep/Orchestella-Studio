package io.github.nyzeep.orchestella.ui.screens

import io.github.nyzeep.orchestella.FakeSharedPreferences
import io.github.nyzeep.orchestella.SettingsManager
import io.github.nyzeep.orchestella.flutterbridge.FlutterWorkspaceController
import io.github.nyzeep.orchestella.flutterbridge.HostCapabilities
import io.github.nyzeep.orchestella.flutterbridge.HostInstanceRecord
import io.github.nyzeep.orchestella.flutterbridge.TelemetrySnapshot
import io.github.nyzeep.orchestella.flutterbridge.WorkspaceHostPort
import io.github.nyzeep.orchestella.ui.theme.ThemeStore

/** Exercise the production Prism snapshot on the JVM, with no device or guest. */
internal class WorkspaceTestPort : WorkspaceHostPort {
    var records = emptyList<HostInstanceRecord>()
    var dark = false
    var sampledInstance: String? = null
    val settings = SettingsManager(FakeSharedPreferences())
    val preferences = FakeSharedPreferences()
    val theme = ThemeStore(preferences)
    fun controller() = FlutterWorkspaceController(this, settings, theme)

    override fun listInstances() = records
    override fun readTelemetry() = TelemetrySnapshot(
        cpuKnown = false, cpuHostCores = 0, cpuAllocatedCores = 0,
        ramKnown = false, ramUsedBytes = 0, ramTotalBytes = 0,
        storageKnown = false, storageUsedBytes = 0, storageTotalBytes = 0,
        sampledAtEpochMs = 1,
    )
    override fun readTelemetry(activeInstanceId: String?): TelemetrySnapshot {
        sampledInstance = activeInstanceId
        return readTelemetry()
    }
    override fun readCapabilities() = HostCapabilities(
        supportsDesktopPublicEntry = false, reduceMotion = false, reduceTransparency = false,
        highContrast = false, lowRamDevice = false, legacyComposeShellAvailable = false,
    )
    override fun isSystemDark() = dark
    override fun requestStartInstance(instanceId: String) = error("Unexpected guest launch")
    override fun requestStopInstance(instanceId: String, force: Boolean) = error("Unexpected stop")
    override fun launchNativeTerminal(record: HostInstanceRecord) = error("Unexpected terminal")
    override fun launchNativeDesktop(record: HostInstanceRecord) = error("Unexpected desktop")
    override fun openLegacyRoute(routeKey: String) = error("Retired route")
}
