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

@HostApi()
abstract class OrchestellaHostApi {
  WorkspaceSnapshot getWorkspaceSnapshot();

  WorkspaceSnapshot refreshWorkspace();

  CommandResult selectActiveInstance(String instanceId);

  CommandResult startInstance(CommandRequest request);

  CommandResult stopInstance(CommandRequest request);

  CommandResult openTerminal(CommandRequest request);

  CommandResult openDesktop(CommandRequest request);

  CommandResult openLegacyRoute(String routeKey);

  WorkspaceSnapshot setThemeId(String themeId);

  WorkspaceSnapshot setThemeMode(ThemeModeValue mode);

  WorkspaceSnapshot setGlassMode(GlassModeValue mode);

  WorkspaceSnapshot setPureBlack(bool enabled);

  WorkspaceSnapshot setCustomAccent(int? argb);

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
}

@FlutterApi()
abstract class OrchestellaFlutterApi {
  void onWorkspaceSnapshot(WorkspaceSnapshot snapshot);

  void onCommandEvent(CommandResult result);
}
