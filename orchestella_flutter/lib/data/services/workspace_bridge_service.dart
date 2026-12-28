import 'dart:async';

import 'package:flutter/services.dart';

import '../bridge/orchestella_bridge.g.dart';

// Pigeon can include a native exception, arguments and stack in a transport
// error. Only a known failure category may leave this boundary.
String workspaceFailureMessage(String action, Object error) {
  final hint = switch (error) {
    TimeoutException() => '等待超时，请刷新后确认结果（错误码：BRIDGE_TIMEOUT）',
    PlatformException(code: 'PERMISSION') =>
      '请检查系统授权后重试（错误码：BRIDGE_PERMISSION）',
    _ => '请返回工作站刷新并核对结果（错误码：BRIDGE_DISCONNECTED）',
  };
  return '$action，$hint';
}

/// Host bridge abstraction separating Flutter presentation from Pigeon IPC.
abstract class WorkspaceBridgeService {
  Future<WorkspaceSnapshot> getWorkspaceSnapshot();

  Future<WorkspaceSnapshot> refreshWorkspace();

  Future<CommandResult> selectActiveInstance(String instanceId);

  Future<CommandResult> startInstance(CommandRequest request);

  Future<CommandResult> stopInstance(CommandRequest request);

  Future<CommandResult> openTerminal(CommandRequest request);

  Future<CommandResult> openDesktop(CommandRequest request);

  Future<CommandResult> openLegacyRoute(String routeKey);

  Future<WorkspaceSnapshot> setThemeId(String themeId);

  Future<WorkspaceSnapshot> setThemeMode(ThemeModeValue mode);

  Future<WorkspaceSnapshot> setGlassMode(GlassModeValue mode);

  Future<WorkspaceSnapshot> setPureBlack(bool enabled);

  Future<WorkspaceSnapshot> setCustomAccent(int? argb);
  Future<WorkspaceSnapshot> setTerminalCustomForeground(int? argb);
  Future<WorkspaceSnapshot> setTerminalPromptAccent(int? argb);
  Future<WorkspaceSnapshot> setTelemetryGlow(int? argb);

  Future<WorkspaceSnapshot> setSurfaceOpacityPercent(int percent);

  Future<WorkspaceSnapshot> setCornerRadiusDp(int dp);

  Future<WorkspaceSnapshot> setFontChoice(String choice);

  Future<WorkspaceSnapshot> setTerminalScrimAlpha(int alpha);

  Future<WorkspaceSnapshot> setCursorBlink(bool enabled);

  Future<WorkspaceSnapshot> saveCustomSlot(
    CustomThemeSlotData slot,
    bool applyImmediately,
  );

  Future<WorkspaceSnapshot> clearCustomSlot(int slotIndex);

  Future<CommandResult> pickBackgroundWallpaper();

  Future<WorkspaceSnapshot> clearBackgroundWallpaper();

  Future<ThemeExportResult> exportThemeJson();

  Future<ThemeImportResult> importThemeJson(String jsonPayload);

  // --- Stage 2A ---
  Future<InstanceDetailData?> getInstanceDetail(String instanceId);

  Future<CommandResult> restartInstance(CommandRequest request);

  Future<CommandResult> cloneInstance(CommandRequest request);

  Future<CommandResult> resetInstanceState(CommandRequest request);

  Future<CommandResult> deleteInstance(InstanceDeleteRequest request);

  Future<CommandResult> updateInstanceHardware(
    InstanceHardwareUpdateRequest request,
  );

  Future<CommandResult> exportInstanceBackup(CommandRequest request);

  Future<CommandResult> openLocalEditor(String instanceId);

  Future<HostHardwareInfoData> getHostHardwareInfo();

  Future<List<SshProfileData>> listSshProfiles(String? instanceId);

  Future<CommandResult> saveSshProfile(SshProfileData profile);

  Future<CommandResult> deleteSshProfile(String profileId);

  Future<List<PortForwardRuleData>> listPortForwards(String instanceId);

  Future<CommandResult> addPortForward(PortForwardMutationRequest request);

  Future<CommandResult> togglePortForward(
    String instanceId,
    String ruleId,
    bool enabled,
  );

  Future<CommandResult> deletePortForward(String instanceId, String ruleId);

  // --- Stage 2B ---
  Future<List<DistroCatalogEntryData>> listDistroCatalog();

  Future<CreateInstanceResultData> openNativeInstaller(
    String requestId,
    String distroId,
  );
  Future<CommandResult> pickCustomRootfs();

  Future<CommandResult> importInstanceArchive();

  Future<CreateInstanceResultData> createInstance(
    CreateInstanceRequestData request,
  );

  // --- Stage 2C ---
  Future<AppSettingsData> getAppSettings();

  Future<AppSettingsData> updateAppSettings(AppSettingsData settings);

  Future<CommandResult> setFlutterShellEnabled(bool enabled);

  Future<GuestFeaturesSnapshotData> getGuestFeatures(String? instanceId);

  Future<DockerEngineSnapshot> dockerEngine(
    String instanceId,
    DockerEngineAction action,
    String? sessionGeneration,
  );

  Future<List<CompatSectionData>> getCompatExplanations();

  Future<AppAboutInfoData> getAppAboutInfo();

  Future<LogSnapshotData> readLogs(String kind, String? instanceId);

  Future<CommandResult> clearLogs(String kind, String? instanceId);

  Future<CommandResult> exportLogs(String kind, String? instanceId);

  // --- Server Base: Power, Battery Optimization, Boot Auto-Start & Watchdog ---
  Future<ServerPowerStatusData> getServerPowerStatus();

  Future<CommandResult> openBatteryOptimizationSettings();

  Future<WatchdogStatusData> getWatchdogStatus(String instanceId);

  Future<CommandResult> setInstanceBootAutoStart(
    String instanceId,
    bool enabled,
  );

  Future<CommandResult> setInstanceCrashWatchdog(
    String instanceId,
    bool enabled,
  );

  void attachCallbacks({
    required void Function(WorkspaceSnapshot snapshot) onSnapshot,
    required void Function(CommandResult result) onCommandEvent,
  });

  void detachCallbacks();
}

/// Production Pigeon bridge implementation backed by Android host truth.
class PigeonWorkspaceBridgeService implements WorkspaceBridgeService {
  PigeonWorkspaceBridgeService({OrchestellaHostApi? hostApi})
    : _hostApi = hostApi ?? OrchestellaHostApi();

  final OrchestellaHostApi _hostApi;

  @override
  void attachCallbacks({
    required void Function(WorkspaceSnapshot snapshot) onSnapshot,
    required void Function(CommandResult result) onCommandEvent,
  }) {
    OrchestellaFlutterApi.setUp(
      _FlutterCallbackAdapter(
        onSnapshot: onSnapshot,
        onCommandEvent: onCommandEvent,
      ),
    );
  }

  @override
  void detachCallbacks() {
    OrchestellaFlutterApi.setUp(null);
  }

  @override
  Future<WorkspaceSnapshot> getWorkspaceSnapshot() =>
      _hostApi.getWorkspaceSnapshot();

  @override
  Future<WorkspaceSnapshot> refreshWorkspace() => _hostApi.refreshWorkspace();

  @override
  Future<CommandResult> selectActiveInstance(String instanceId) =>
      _guardCommand(
        requestId: 'select:$instanceId',
        action: () => _hostApi.selectActiveInstance(instanceId),
      );

  @override
  Future<CommandResult> startInstance(CommandRequest request) => _guardCommand(
    requestId: request.requestId,
    action: () => _hostApi.startInstance(request),
  );

  @override
  Future<CommandResult> stopInstance(CommandRequest request) => _guardCommand(
    requestId: request.requestId,
    action: () => _hostApi.stopInstance(request),
  );

  @override
  Future<CommandResult> openTerminal(CommandRequest request) => _guardCommand(
    requestId: request.requestId,
    action: () => _hostApi.openTerminal(request),
  );

  @override
  Future<CommandResult> openDesktop(CommandRequest request) => _guardCommand(
    requestId: request.requestId,
    action: () => _hostApi.openDesktop(request),
  );

  @override
  Future<CommandResult> openLegacyRoute(String routeKey) => _guardCommand(
    requestId: 'route:$routeKey',
    action: () => _hostApi.openLegacyRoute(routeKey),
  );

  @override
  Future<WorkspaceSnapshot> setThemeId(String themeId) =>
      _hostApi.setThemeId(themeId);

  @override
  Future<WorkspaceSnapshot> setThemeMode(ThemeModeValue mode) =>
      _hostApi.setThemeMode(mode);

  @override
  Future<WorkspaceSnapshot> setGlassMode(GlassModeValue mode) =>
      _hostApi.setGlassMode(mode);

  @override
  Future<WorkspaceSnapshot> setPureBlack(bool enabled) =>
      _hostApi.setPureBlack(enabled);

  @override
  Future<WorkspaceSnapshot> setCustomAccent(int? argb) =>
      _hostApi.setCustomAccent(argb);

  @override
  Future<WorkspaceSnapshot> setTerminalCustomForeground(int? argb) =>
      _hostApi.setTerminalCustomForeground(argb);

  @override
  Future<WorkspaceSnapshot> setTerminalPromptAccent(int? argb) =>
      _hostApi.setTerminalPromptAccent(argb);

  @override
  Future<WorkspaceSnapshot> setTelemetryGlow(int? argb) =>
      _hostApi.setTelemetryGlow(argb);

  @override
  Future<WorkspaceSnapshot> setSurfaceOpacityPercent(int percent) =>
      _hostApi.setSurfaceOpacityPercent(percent);

  @override
  Future<WorkspaceSnapshot> setCornerRadiusDp(int dp) =>
      _hostApi.setCornerRadiusDp(dp);

  @override
  Future<WorkspaceSnapshot> setFontChoice(String choice) =>
      _hostApi.setFontChoice(choice);

  @override
  Future<WorkspaceSnapshot> setTerminalScrimAlpha(int alpha) =>
      _hostApi.setTerminalScrimAlpha(alpha);

  @override
  Future<WorkspaceSnapshot> setCursorBlink(bool enabled) =>
      _hostApi.setCursorBlink(enabled);

  @override
  Future<WorkspaceSnapshot> saveCustomSlot(
    CustomThemeSlotData slot,
    bool applyImmediately,
  ) => _hostApi.saveCustomSlot(slot, applyImmediately);

  @override
  Future<WorkspaceSnapshot> clearCustomSlot(int slotIndex) =>
      _hostApi.clearCustomSlot(slotIndex);

  @override
  Future<CommandResult> pickBackgroundWallpaper() => _guardCommand(
    requestId: 'theme:pick_wallpaper',
    action: _hostApi.pickBackgroundWallpaper,
  );

  @override
  Future<WorkspaceSnapshot> clearBackgroundWallpaper() =>
      _hostApi.clearBackgroundWallpaper();

  @override
  Future<ThemeExportResult> exportThemeJson() => _hostApi.exportThemeJson();

  @override
  Future<ThemeImportResult> importThemeJson(String jsonPayload) =>
      _hostApi.importThemeJson(jsonPayload);

  @override
  Future<InstanceDetailData?> getInstanceDetail(String instanceId) =>
      _hostApi.getInstanceDetail(instanceId);

  @override
  Future<CommandResult> restartInstance(CommandRequest request) =>
      _guardCommand(
        requestId: request.requestId,
        action: () => _hostApi.restartInstance(request),
      );

  @override
  Future<CommandResult> cloneInstance(CommandRequest request) => _guardCommand(
    requestId: request.requestId,
    action: () => _hostApi.cloneInstance(request),
  );

  @override
  Future<CommandResult> resetInstanceState(CommandRequest request) =>
      _guardCommand(
        requestId: request.requestId,
        action: () => _hostApi.resetInstanceState(request),
      );

  @override
  Future<CommandResult> deleteInstance(InstanceDeleteRequest request) =>
      _guardCommand(
        requestId: request.requestId,
        action: () => _hostApi.deleteInstance(request),
      );

  @override
  Future<CommandResult> updateInstanceHardware(
    InstanceHardwareUpdateRequest request,
  ) => _guardCommand(
    requestId: request.requestId,
    action: () => _hostApi.updateInstanceHardware(request),
  );

  @override
  Future<CommandResult> exportInstanceBackup(CommandRequest request) =>
      _guardCommand(
        requestId: request.requestId,
        action: () => _hostApi.exportInstanceBackup(request),
      );

  @override
  Future<CommandResult> openLocalEditor(String instanceId) => _guardCommand(
    requestId: 'editor:$instanceId',
    action: () => _hostApi.openLocalEditor(instanceId),
  );

  @override
  Future<HostHardwareInfoData> getHostHardwareInfo() =>
      _hostApi.getHostHardwareInfo();

  @override
  Future<List<SshProfileData>> listSshProfiles(String? instanceId) =>
      _hostApi.listSshProfiles(instanceId);

  @override
  Future<CommandResult> saveSshProfile(SshProfileData profile) => _guardCommand(
    requestId: 'ssh:save:${profile.id}',
    action: () => _hostApi.saveSshProfile(profile),
  );

  @override
  Future<CommandResult> deleteSshProfile(String profileId) => _guardCommand(
    requestId: 'ssh:delete:$profileId',
    action: () => _hostApi.deleteSshProfile(profileId),
  );

  @override
  Future<List<PortForwardRuleData>> listPortForwards(String instanceId) =>
      _hostApi.listPortForwards(instanceId);

  @override
  Future<CommandResult> addPortForward(PortForwardMutationRequest request) =>
      _guardCommand(
        requestId: request.requestId,
        action: () => _hostApi.addPortForward(request),
      );

  @override
  Future<CommandResult> togglePortForward(
    String instanceId,
    String ruleId,
    bool enabled,
  ) => _guardCommand(
    requestId: 'pf:toggle:$ruleId',
    action: () => _hostApi.togglePortForward(instanceId, ruleId, enabled),
  );

  @override
  Future<CommandResult> deletePortForward(String instanceId, String ruleId) =>
      _guardCommand(
        requestId: 'pf:delete:$ruleId',
        action: () => _hostApi.deletePortForward(instanceId, ruleId),
      );

  @override
  Future<List<DistroCatalogEntryData>> listDistroCatalog() =>
      _hostApi.listDistroCatalog();

  @override
  Future<CreateInstanceResultData> openNativeInstaller(
    String requestId,
    String distroId,
  ) => _hostApi.openNativeInstaller(requestId, distroId);

  @override
  Future<CommandResult> pickCustomRootfs() => _guardCommand(
    requestId: 'distro:pick_rootfs',
    action: _hostApi.pickCustomRootfs,
  );

  @override
  Future<CommandResult> importInstanceArchive() => _guardCommand(
    requestId: 'distro:import_archive',
    action: _hostApi.importInstanceArchive,
  );

  @override
  Future<CreateInstanceResultData> createInstance(
    CreateInstanceRequestData request,
  ) => _hostApi.createInstance(request);

  @override
  Future<AppSettingsData> getAppSettings() => _hostApi.getAppSettings();

  @override
  Future<AppSettingsData> updateAppSettings(AppSettingsData settings) =>
      _hostApi.updateAppSettings(settings);

  @override
  Future<CommandResult> setFlutterShellEnabled(bool enabled) => _guardCommand(
    requestId: 'settings:flutter_shell',
    action: () => _hostApi.setFlutterShellEnabled(enabled),
  );

  @override
  Future<GuestFeaturesSnapshotData> getGuestFeatures(String? instanceId) =>
      _hostApi.getGuestFeatures(instanceId);

  @override
  Future<DockerEngineSnapshot> dockerEngine(
    String instanceId,
    DockerEngineAction action,
    String? sessionGeneration,
  ) => _hostApi.dockerEngine(instanceId, action, sessionGeneration);

  @override
  Future<List<CompatSectionData>> getCompatExplanations() =>
      _hostApi.getCompatExplanations();

  @override
  Future<AppAboutInfoData> getAppAboutInfo() => _hostApi.getAppAboutInfo();

  @override
  Future<LogSnapshotData> readLogs(String kind, String? instanceId) =>
      _hostApi.readLogs(kind, instanceId);

  @override
  Future<CommandResult> clearLogs(String kind, String? instanceId) =>
      _guardCommand(
        requestId: 'logs:clear:$kind',
        action: () => _hostApi.clearLogs(kind, instanceId),
      );

  @override
  Future<CommandResult> exportLogs(String kind, String? instanceId) =>
      _guardCommand(
        requestId: 'logs:export:$kind',
        action: () => _hostApi.exportLogs(kind, instanceId),
      );

  @override
  Future<ServerPowerStatusData> getServerPowerStatus() =>
      _hostApi.getServerPowerStatus();

  @override
  Future<CommandResult> openBatteryOptimizationSettings() => _guardCommand(
    requestId: 'server:open_battery_settings',
    action: _hostApi.openBatteryOptimizationSettings,
  );

  @override
  Future<WatchdogStatusData> getWatchdogStatus(String instanceId) =>
      _hostApi.getWatchdogStatus(instanceId);

  @override
  Future<CommandResult> setInstanceBootAutoStart(
    String instanceId,
    bool enabled,
  ) => _guardCommand(
    requestId: 'server:boot_auto:$instanceId:$enabled',
    action: () => _hostApi.setInstanceBootAutoStart(instanceId, enabled),
  );

  @override
  Future<CommandResult> setInstanceCrashWatchdog(
    String instanceId,
    bool enabled,
  ) => _guardCommand(
    requestId: 'server:watchdog:$instanceId:$enabled',
    action: () => _hostApi.setInstanceCrashWatchdog(instanceId, enabled),
  );

  Future<CommandResult> _guardCommand({
    required String requestId,
    required Future<CommandResult> Function() action,
  }) async {
    try {
      return await action();
    } catch (e) {
      return CommandResult(
        requestId: requestId,
        status: CommandStatus.failed,
        resultingVersion: 0,
        errorCode: 'BRIDGE_DISCONNECTED',
        message: workspaceFailureMessage('宿主未返回指令结果', e),
        retryable: true,
      );
    }
  }
}

class _FlutterCallbackAdapter extends OrchestellaFlutterApi {
  _FlutterCallbackAdapter({
    required void Function(WorkspaceSnapshot snapshot) onSnapshot,
    required void Function(CommandResult result) onCommandEvent,
  }) : _onSnapshot = onSnapshot,
       _onCommandEvent = onCommandEvent;

  final void Function(WorkspaceSnapshot snapshot) _onSnapshot;
  final void Function(CommandResult result) _onCommandEvent;

  @override
  void onWorkspaceSnapshot(WorkspaceSnapshot snapshot) => _onSnapshot(snapshot);

  @override
  void onCommandEvent(CommandResult result) => _onCommandEvent(result);
}
