import 'package:pigeon/pigeon.dart';

@ConfigurePigeon(
  PigeonOptions(
    dartOut: 'lib/data/bridge/orchestella_bridge.g.dart',
    dartOptions: DartOptions(),
    kotlinOut: '../app/src/main/java/io/github/nyzeep/orchestella/flutterbridge/OrchestellaBridge.g.kt',
    kotlinOptions: KotlinOptions(
      package: 'io.github.nyzeep.orchestella.flutterbridge',
      errorClassName: 'OrchestellaBridgeException',
    ),
    dartPackageName: 'orchestella_flutter',
  ),
)
enum InstanceStatus {
  preparing,
  running,
  stopping,
  stopped,
  suspended,
  disconnected,
  error,
  unavailable,
}

enum CommandStatus {
  accepted,
  completed,
  deduplicated,
  staleVersion,
  rejected,
  failed,
}

enum ThemeModeValue { system, light, dark, fixed }

enum GlassModeValue { off, auto, always }

enum GlassTierValue { full, light, solid }

enum PortProtocolValue { tcp, udp }

class InstanceDetailData {
  InstanceDetailData({
    required this.summary,
    required this.defaultUser,
    required this.rootVolumePath,
    required this.rootVolumeFormat,
    required this.diskPhysicalBytes,
    required this.diskCapacityBytes,
    required this.gpuAccelerationEnabled,
    required this.ipAddress,
    this.sshCommand,
    required this.capabilitySummary,
    required this.displayTransportLabel,
    this.recoveryGuidance,
    this.crashSummary,
    required this.canModifyHardware,
    this.hardwareLockReason,
    required this.canClone,
    required this.canResetState,
    required this.canDelete,
    required this.canExportBackup,
    this.exportBlockReason,
    required this.portForwardCount,
  });

  final InstanceSummary summary;
  final String defaultUser;
  final String rootVolumePath;
  final String rootVolumeFormat;
  final int diskPhysicalBytes;
  final int diskCapacityBytes;
  final bool gpuAccelerationEnabled;
  final String ipAddress;
  final String? sshCommand;
  final String capabilitySummary;
  final String displayTransportLabel;
  final String? recoveryGuidance;
  final String? crashSummary;
  final bool canModifyHardware;
  final String? hardwareLockReason;
  final bool canClone;
  final bool canResetState;
  final bool canDelete;
  final bool canExportBackup;
  final String? exportBlockReason;
  final int portForwardCount;
}

class InstanceHardwareUpdateRequest {
  InstanceHardwareUpdateRequest({
    required this.requestId,
    required this.instanceId,
    required this.cpuCores,
    required this.ramMb,
    required this.diskGb,
    required this.gpuAccelerationEnabled,
  });

  final String requestId;
  final String instanceId;
  final int cpuCores;
  final int ramMb;
  final int diskGb;
  final bool gpuAccelerationEnabled;
}

class InstanceDeleteRequest {
  InstanceDeleteRequest({
    required this.requestId,
    required this.instanceId,
    required this.confirmPhrase,
  });

  final String requestId;
  final String instanceId;
  final String confirmPhrase;
}

class SshProfileData {
  SshProfileData({
    required this.id,
    required this.label,
    required this.host,
    required this.port,
    required this.username,
    required this.authMode,
    this.instanceId,
    required this.cliCommand,
    required this.uriString,
  });

  final String id;
  final String label;
  final String host;
  final int port;
  final String username;
  final String authMode;
  final String? instanceId;
  final String cliCommand;
  final String uriString;
}

class PortForwardRuleData {
  PortForwardRuleData({
    required this.id,
    required this.instanceId,
    required this.protocol,
    required this.hostPort,
    required this.guestPort,
    required this.description,
    required this.statusLabel,
    required this.enabled,
    required this.canToggle,
    this.bindAddress = '127.0.0.1',
    this.lanExposed = false,
  });

  final String id;
  final String instanceId;
  final PortProtocolValue protocol;
  final int hostPort;
  final int guestPort;
  final String description;
  final String statusLabel;
  final bool enabled;
  final bool canToggle;
  final String bindAddress;
  final bool lanExposed;
}

class PortForwardMutationRequest {
  PortForwardMutationRequest({
    required this.requestId,
    required this.instanceId,
    this.ruleId,
    required this.protocol,
    required this.hostPort,
    required this.guestPort,
    required this.description,
    this.bindAddress = '127.0.0.1',
    this.allowLanExposure = false,
  });

  final String requestId;
  final String instanceId;
  final String? ruleId;
  final PortProtocolValue protocol;
  final int hostPort;
  final int guestPort;
  final String description;
  final String bindAddress;
  final bool allowLanExposure;
}

class ServerPowerStatusData {
  ServerPowerStatusData({
    required this.isIgnoringBatteryOptimizations,
    required this.wakeLockHeld,
    required this.wifiLockHeld,
    required this.activeLeaseCount,
    required this.activeLeaseSummary,
  });

  final bool isIgnoringBatteryOptimizations;
  final bool wakeLockHeld;
  final bool wifiLockHeld;
  final int activeLeaseCount;
  final String activeLeaseSummary;
}

class WatchdogStatusData {
  WatchdogStatusData({
    required this.instanceId,
    required this.enabled,
    required this.bootAutoStart,
    required this.state,
    required this.attemptCount,
    required this.maxAttempts,
    this.nextRetryAtMillis,
    this.lastError,
  });

  final String instanceId;
  final bool enabled;
  final bool bootAutoStart;
  final String state;
  final int attemptCount;
  final int maxAttempts;
  final int? nextRetryAtMillis;
  final String? lastError;
}

class EngineCapabilityEntry {
  EngineCapabilityEntry({
    required this.engineId,
    required this.title,
    required this.available,
    required this.recommended,
    required this.statusLabel,
    required this.detail,
  });

  final String engineId;
  final String title;
  final bool available;
  final bool recommended;
  final String statusLabel;
  final String detail;
}

class HostHardwareInfoData {
  HostHardwareInfoData({
    required this.totalCores,
    required this.recommendedCores,
    required this.totalRamMb,
    required this.availRamMb,
    required this.recommendedRamMb,
    required this.maxSafeRamMb,
    required this.storageTotalBytes,
    required this.storageAvailBytes,
    required this.architecture,
    required this.pageSizeBytes,
    required this.kernelVersion,
    required this.recommendedEngineId,
    required this.recommendedEngineLabel,
    required this.engines,
  });

  final int totalCores;
  final int recommendedCores;
  final int totalRamMb;
  final int availRamMb;
  final int recommendedRamMb;
  final int maxSafeRamMb;
  final int storageTotalBytes;
  final int storageAvailBytes;
  final String architecture;
  final int pageSizeBytes;
  final String kernelVersion;
  final String recommendedEngineId;
  final String recommendedEngineLabel;
  final List<EngineCapabilityEntry> engines;
}

class DistroCatalogEntryData {
  DistroCatalogEntryData({
    required this.id,
    required this.displayName,
    required this.version,
    required this.architecture,
    required this.category,
    required this.rootfsFileName,
    required this.rootfsSizeBytes,
    required this.sha256Prefix,
    required this.supportsUml,
    required this.supportsQemu,
    required this.recommendedEngine,
    required this.localAssetReady,
    this.localAssetPath,
    required this.localAssetSummary,
    required this.creatable,
    this.refusalReason,
    this.umlCandidateVersion,
  });

  final String id;
  final String displayName;
  final String version;
  final String architecture;
  final String category;
  final String rootfsFileName;
  final int rootfsSizeBytes;
  final String sha256Prefix;
  final bool supportsUml;
  final bool supportsQemu;
  final String recommendedEngine;
  final bool localAssetReady;
  final String? localAssetPath;
  final String localAssetSummary;
  final bool creatable;
  final String? refusalReason;
  final String? umlCandidateVersion;
}

class CreateInstanceRequestData {
  CreateInstanceRequestData({
    required this.requestId,
    required this.distroId,
    required this.engineId,
    required this.mirrorSource,
    required this.useLocalRootfs,
    this.customRootfsUri,
    required this.cpuCores,
    required this.ramMb,
    required this.diskGb,
    required this.hostname,
    required this.defaultUser,
    required this.password,
    required this.enableSshForward,
    required this.sshHostPort,
    required this.autoUpdateOnFirstBoot,
  });

  final String requestId;
  final String distroId;
  final String engineId;
  final String mirrorSource;
  final bool useLocalRootfs;
  final String? customRootfsUri;
  final int cpuCores;
  final int ramMb;
  final int diskGb;
  final String hostname;
  final String defaultUser;
  final String password;
  final bool enableSshForward;
  final int sshHostPort;
  final bool autoUpdateOnFirstBoot;
}

class CreateInstanceResultData {
  CreateInstanceResultData({
    required this.requestId,
    required this.status,
    this.createdInstanceId,
    this.errorCode,
    required this.message,
    required this.retryable,
  });

  final String requestId;
  final CommandStatus status;
  final String? createdInstanceId;
  final String? errorCode;
  final String message;
  final bool retryable;
}

class AppSettingsData {
  AppSettingsData({
    required this.bootAutoStart,
    required this.updateCheckEnabled,
    required this.batteryPolicy,
    required this.terminalCursorBlink,
    required this.terminalKeepScreenOn,
    required this.terminalCanvasRenderer,
    required this.terminalBellHaptic,
    required this.terminalBellFlash,
    required this.acceleratorLaneEnabled,
    required this.stageTraceDiagnosticsEnabled,
    required this.desktopClipboardSync,
    required this.umlDisplayShmEnabled,
    required this.sectionMotion,
    required this.defaultMirror,
    required this.dashboardCardOrder,
    required this.dashboardHiddenCards,
    required this.flutterShellEnabled,
  });

  final bool bootAutoStart;
  final bool updateCheckEnabled;
  final String batteryPolicy;
  final bool terminalCursorBlink;
  final bool terminalKeepScreenOn;
  final bool terminalCanvasRenderer;
  final bool terminalBellHaptic;
  final bool terminalBellFlash;
  final bool acceleratorLaneEnabled;
  final bool stageTraceDiagnosticsEnabled;
  final bool desktopClipboardSync;
  final bool umlDisplayShmEnabled;
  final String sectionMotion;
  final String defaultMirror;
  final List<String> dashboardCardOrder;
  final List<String> dashboardHiddenCards;
  final bool flutterShellEnabled;
}

class GuestFeatureItemData {
  GuestFeatureItemData({
    required this.profileId,
    required this.title,
    required this.description,
    required this.statusLabel,
    required this.available,
    this.recommendedCommand,
  });

  final String profileId;
  final String title;
  final String description;
  final String statusLabel;
  final bool available;
  final String? recommendedCommand;
}

class GuestFeaturesSnapshotData {
  GuestFeaturesSnapshotData({
    this.instanceId,
    required this.instanceName,
    required this.toolchainCommand,
    required this.desktopEntryAllowed,
    required this.desktopDisabledReason,
    required this.features,
  });

  final String? instanceId;
  final String instanceName;
  final String toolchainCommand;
  final bool desktopEntryAllowed;
  final String desktopDisabledReason;
  final List<GuestFeatureItemData> features;
}

class CompatSectionData {
  CompatSectionData({
    required this.title,
    required this.body,
    required this.badge,
  });

  final String title;
  final String body;
  final String badge;
}

class AppAboutInfoData {
  AppAboutInfoData({
    required this.appName,
    required this.versionName,
    required this.versionCode,
    required this.buildChannel,
    required this.packageName,
    required this.architecture,
    required this.flutterEngineSummary,
    required this.licensesText,
  });

  final String appName;
  final String versionName;
  final int versionCode;
  final String buildChannel;
  final String packageName;
  final String architecture;
  final String flutterEngineSummary;
  final String licensesText;
}

class LogEntryData {
  LogEntryData({
    required this.timestamp,
    required this.level,
    required this.message,
  });

  final String timestamp;
  final String level;
  final String message;
}

class LogSnapshotData {
  LogSnapshotData({
    required this.kind,
    required this.sourceLabel,
    required this.rawText,
    required this.entries,
    required this.lineCount,
  });

  final String kind;
  final String sourceLabel;
  final String rawText;
  final List<LogEntryData> entries;
  final int lineCount;
}

class CustomThemeSlotData {
  CustomThemeSlotData({
    required this.slotIndex,
    required this.name,
    required this.isDark,
    required this.backgroundArgb,
    required this.surfaceArgb,
    required this.primaryArgb,
    required this.accentArgb,
    required this.textArgb,
    required this.textDimArgb,
    required this.terminalBgArgb,
    required this.terminalFgArgb,
  });

  final int slotIndex;
  final String name;
  final bool isDark;
  final int backgroundArgb;
  final int surfaceArgb;
  final int primaryArgb;
  final int accentArgb;
  final int textArgb;
  final int textDimArgb;
  final int terminalBgArgb;
  final int terminalFgArgb;
}

class InstanceSummary {
  InstanceSummary({
    required this.id,
    required this.name,
    required this.hostname,
    required this.distroId,
    required this.status,
    required this.engineId,
    required this.engineLabel,
    required this.cpuCores,
    required this.ramMb,
    required this.diskGb,
    required this.canOpenTerminal,
    required this.canOpenDesktop,
    required this.canLaunch,
    required this.canStop,
    this.statusDetail,
  });

  final String id;
  final String name;
  final String hostname;
  final String distroId;
  final InstanceStatus status;
  final String engineId;
  final String engineLabel;
  final int cpuCores;
  final int ramMb;
  final int diskGb;
  final bool canOpenTerminal;
  final bool canOpenDesktop;
  final bool canLaunch;
  final bool canStop;
  final String? statusDetail;
}

class TelemetrySnapshot {
  TelemetrySnapshot({
    required this.cpuKnown,
    required this.cpuHostCores,
    required this.cpuAllocatedCores,
    this.cpuFraction,
    required this.ramKnown,
    required this.ramUsedBytes,
    required this.ramTotalBytes,
    this.ramFraction,
    required this.storageKnown,
    required this.storageUsedBytes,
    required this.storageTotalBytes,
    this.storageFraction,
    required this.sampledAtEpochMs,
  });

  final bool cpuKnown;
  final int cpuHostCores;
  final int cpuAllocatedCores;
  final double? cpuFraction;
  final bool ramKnown;
  final int ramUsedBytes;
  final int ramTotalBytes;
  final double? ramFraction;
  final bool storageKnown;
  final int storageUsedBytes;
  final int storageTotalBytes;
  final double? storageFraction;
  final int sampledAtEpochMs;
}

class ThemeTokens {
  ThemeTokens({
    required this.themeId,
    required this.mode,
    required this.isDark,
    required this.pureBlack,
    required this.glassMode,
    required this.glassTier,
    required this.navStyle,
    required this.fontChoice,
    required this.surfaceOpacityPercent,
    required this.cornerRadiusDp,
    required this.textScaleMode,
    required this.textScalePercent,
    required this.backgroundArgb,
    required this.surfaceArgb,
    required this.surfaceRaisedArgb,
    required this.primaryArgb,
    required this.accentArgb,
    required this.textArgb,
    required this.textDimArgb,
    required this.terminalBgArgb,
    required this.terminalFgArgb,
    this.customAccentArgb,
    this.customTextArgb,
    this.backgroundUri,
    this.backgroundFilePath,
    required this.terminalScrimAlpha,
    required this.cursorBlink,
    required this.customSlots,
    required this.ansiColors,
    this.telemetryGlowArgb,
    this.terminalFontSizeSp,
    this.terminalLetterSpacingEm,
    this.terminalLineSpacingPx,
    this.terminalBackgroundFilePath,
    this.terminalCustomFgArgb,
    this.terminalPromptAccentArgb,
  });

  final String themeId;
  final ThemeModeValue mode;
  final bool isDark;
  final bool pureBlack;
  final GlassModeValue glassMode;
  final GlassTierValue glassTier;
  final String navStyle;
  final String fontChoice;
  final int surfaceOpacityPercent;
  // -1 means no explicit radius; card and control defaults may differ.
  final int cornerRadiusDp;
  final String textScaleMode;
  final int textScalePercent;
  final int backgroundArgb;
  final int surfaceArgb;
  final int surfaceRaisedArgb;
  final int primaryArgb;
  final int accentArgb;
  final int textArgb;
  final int textDimArgb;
  final int terminalBgArgb;
  final int terminalFgArgb;
  final int? customAccentArgb;
  final int? customTextArgb;
  final String? backgroundUri;
  final String? backgroundFilePath;
  final int terminalScrimAlpha;
  final bool cursorBlink;
  final List<CustomThemeSlotData?> customSlots;
  final List<int> ansiColors;
  final int? telemetryGlowArgb;
  // Native terminal preferences and the resolved cache path (override wins).
  final int? terminalFontSizeSp;
  final double? terminalLetterSpacingEm;
  final double? terminalLineSpacingPx;
  final String? terminalBackgroundFilePath;
  // Terminal-only command-line foreground and prompt-symbol overrides (never alter app UI text).
  final int? terminalCustomFgArgb;
  final int? terminalPromptAccentArgb;
}

class HostCapabilities {
  HostCapabilities({
    required this.supportsDesktopPublicEntry,
    required this.reduceMotion,
    required this.reduceTransparency,
    required this.highContrast,
    required this.lowRamDevice,
    required this.legacyComposeShellAvailable,
  });

  final bool supportsDesktopPublicEntry;
  final bool reduceMotion;
  final bool reduceTransparency;
  final bool highContrast;
  final bool lowRamDevice;
  final bool legacyComposeShellAvailable;
}

class BridgeError {
  BridgeError({
    required this.code,
    required this.message,
    required this.retryable,
    this.instanceId,
  });

  final String code;
  final String message;
  final bool retryable;
  final String? instanceId;
}

class PendingCommandInfo {
  PendingCommandInfo({
    required this.requestId,
    required this.instanceId,
    required this.action,
  });

  final String requestId;
  final String instanceId;
  final String action;
}

class WorkspaceSnapshot {
  WorkspaceSnapshot({
    required this.version,
    this.activeInstanceId,
    required this.instances,
    required this.telemetry,
    required this.theme,
    required this.capabilities,
    this.lastError,
    this.pendingCommand,
    this.recommendationLabel,
    this.recommendationDetail,
  });

  final int version;
  final String? activeInstanceId;
  final List<InstanceSummary> instances;
  final TelemetrySnapshot telemetry;
  final ThemeTokens theme;
  final HostCapabilities capabilities;
  final BridgeError? lastError;
  final PendingCommandInfo? pendingCommand;
  final String? recommendationLabel;
  final String? recommendationDetail;
}

class CommandRequest {
  CommandRequest({
    required this.requestId,
    required this.instanceId,
    required this.expectedVersion,
    required this.force,
  });

  final String requestId;
  final String instanceId;
  final int expectedVersion;
  final bool force;
}

class CommandResult {
  CommandResult({
    required this.requestId,
    required this.status,
    required this.resultingVersion,
    this.errorCode,
    this.message,
    required this.retryable,
  });

  final String requestId;
  final CommandStatus status;
  final int resultingVersion;
  final String? errorCode;
  final String? message;
  final bool retryable;
}

class ThemeExportResult {
  ThemeExportResult({required this.schemaVersion, required this.jsonPayload});

  final int schemaVersion;
  final String jsonPayload;
}

class ThemeImportResult {
  ThemeImportResult({
    required this.applied,
    required this.restoredKeyCount,
    this.errorCode,
    this.message,
  });

  final bool applied;
  final int restoredKeyCount;
  final String? errorCode;
  final String? message;
}

enum DockerEngineAction { status, install, start, stop, cancel }

class DockerEngineSnapshot {
  DockerEngineSnapshot({
    required this.instanceId,
    required this.state,
    required this.installed,
    this.sessionGeneration,
    this.phase,
    this.reason,
    this.engineVersion,
    this.message,
  });

  final String instanceId;
  final String state;
  final bool installed;
  final String? sessionGeneration;
  final String? phase;
  final String? reason;
  final String? engineVersion;
  final String? message;
}

@HostApi()
abstract class OrchestellaHostApi {
  WorkspaceSnapshot getWorkspaceSnapshot();

  WorkspaceSnapshot refreshWorkspace();

  CommandResult selectActiveInstance(String instanceId);

  CommandResult startInstance(CommandRequest request);

  @TaskQueue(type: TaskQueueType.serialBackgroundThread)
  CommandResult stopInstance(CommandRequest request);

  CommandResult openTerminal(CommandRequest request);

  CommandResult openDesktop(CommandRequest request);

  CommandResult openLegacyRoute(String routeKey);

  WorkspaceSnapshot setThemeId(String themeId);

  WorkspaceSnapshot setThemeMode(ThemeModeValue mode);

  WorkspaceSnapshot setGlassMode(GlassModeValue mode);

  WorkspaceSnapshot setPureBlack(bool enabled);

  WorkspaceSnapshot setCustomAccent(int? argb);

  WorkspaceSnapshot setTerminalCustomForeground(int? argb);

  WorkspaceSnapshot setTerminalPromptAccent(int? argb);

  WorkspaceSnapshot setTelemetryGlow(int? argb);

  WorkspaceSnapshot setSurfaceOpacityPercent(int percent);

  WorkspaceSnapshot setCornerRadiusDp(int dp);

  WorkspaceSnapshot setFontChoice(String choice);

  WorkspaceSnapshot setTerminalScrimAlpha(int alpha);

  WorkspaceSnapshot setCursorBlink(bool enabled);

  WorkspaceSnapshot saveCustomSlot(
    CustomThemeSlotData slot,
    bool applyImmediately,
  );

  WorkspaceSnapshot clearCustomSlot(int slotIndex);

  CommandResult pickBackgroundWallpaper();

  WorkspaceSnapshot clearBackgroundWallpaper();

  ThemeExportResult exportThemeJson();

  ThemeImportResult importThemeJson(String jsonPayload);

  // --- Stage 2A: Instances, Instance Detail & Hardware / Connections ---

  InstanceDetailData? getInstanceDetail(String instanceId);

  @TaskQueue(type: TaskQueueType.serialBackgroundThread)
  CommandResult restartInstance(CommandRequest request);

  CommandResult cloneInstance(CommandRequest request);

  @TaskQueue(type: TaskQueueType.serialBackgroundThread)
  CommandResult resetInstanceState(CommandRequest request);

  CommandResult deleteInstance(InstanceDeleteRequest request);

  CommandResult updateInstanceHardware(InstanceHardwareUpdateRequest request);

  CommandResult exportInstanceBackup(CommandRequest request);

  CommandResult openLocalEditor(String instanceId);

  HostHardwareInfoData getHostHardwareInfo();

  List<SshProfileData> listSshProfiles(String? instanceId);

  CommandResult saveSshProfile(SshProfileData profile);

  CommandResult deleteSshProfile(String profileId);

  List<PortForwardRuleData> listPortForwards(String instanceId);

  CommandResult addPortForward(PortForwardMutationRequest request);

  CommandResult togglePortForward(
    String instanceId,
    String ruleId,
    bool enabled,
  );

  CommandResult deletePortForward(String instanceId, String ruleId);

  // --- Stage 2B: Distro Catalog & 4-Step Creation Wizard ---

  // Verifies cached archives against pinned hashes; keep disk IO off Android's UI thread.
  @TaskQueue(type: TaskQueueType.serialBackgroundThread)
  List<DistroCatalogEntryData> listDistroCatalog();

  @async
  CreateInstanceResultData openNativeInstaller(
    String requestId,
    String distroId,
  );

  // Historical API: unsupported by the host; unverified file input is not offered.
  CommandResult pickCustomRootfs();

  CommandResult importInstanceArchive();

  CreateInstanceResultData createInstance(CreateInstanceRequestData request);

  // --- Stage 2C: Settings Hub, Guest Features, Compat, Logs & About ---

  AppSettingsData getAppSettings();

  AppSettingsData updateAppSettings(AppSettingsData settings);

  CommandResult setFlutterShellEnabled(bool enabled);

  GuestFeaturesSnapshotData getGuestFeatures(String? instanceId);

  // A feature exchange can wait for the guest. Never block Android's UI thread.
  @TaskQueue(type: TaskQueueType.serialBackgroundThread)
  DockerEngineSnapshot dockerEngine(
    String instanceId,
    DockerEngineAction action,
    String? sessionGeneration,
  );

  List<CompatSectionData> getCompatExplanations();

  AppAboutInfoData getAppAboutInfo();

  LogSnapshotData readLogs(String kind, String? instanceId);

  CommandResult clearLogs(String kind, String? instanceId);

  CommandResult exportLogs(String kind, String? instanceId);

  // --- Server Base: Power, Battery Optimization, Boot Auto-Start & Crash Watchdog ---

  ServerPowerStatusData getServerPowerStatus();

  CommandResult openBatteryOptimizationSettings();

  WatchdogStatusData getWatchdogStatus(String instanceId);

  CommandResult setInstanceBootAutoStart(String instanceId, bool enabled);

  CommandResult setInstanceCrashWatchdog(String instanceId, bool enabled);
}

@FlutterApi()
abstract class OrchestellaFlutterApi {
  void onWorkspaceSnapshot(WorkspaceSnapshot snapshot);

  void onCommandEvent(CommandResult result);
}
