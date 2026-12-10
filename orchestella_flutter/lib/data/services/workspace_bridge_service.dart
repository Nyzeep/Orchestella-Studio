import 'package:flutter/services.dart';

import '../bridge/orchestella_bridge.g.dart';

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

  Future<CommandResult> _guardCommand({
    required String requestId,
    required Future<CommandResult> Function() action,
  }) async {
    try {
      return await action();
    } on PlatformException catch (e) {
      return CommandResult(
        requestId: requestId,
        status: CommandStatus.failed,
        resultingVersion: 0,
        errorCode: e.code,
        message: e.message ?? '宿主桥接通道异常',
        retryable: true,
      );
    } catch (e) {
      return CommandResult(
        requestId: requestId,
        status: CommandStatus.failed,
        resultingVersion: 0,
        errorCode: 'BRIDGE_DISCONNECTED',
        message: '与宿主通信中断：$e',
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
