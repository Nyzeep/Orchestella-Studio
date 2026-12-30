import 'package:flutter/foundation.dart';

import '../bridge/orchestella_bridge.g.dart';
import '../services/workspace_bridge_service.dart';
import 'backup_transfers.dart';

/// Feedback state for the primary command contour arc.
enum CommandFeedbackPhase { idle, pending, success, failure }

typedef _CommandKey = ({String id, bool power});

@immutable
class CommandFeedback {
  const CommandFeedback({
    required this.phase,
    this.instanceId,
    this.action,
    this.message,
    this.errorCode,
    this.requestId,
    this.minimumVersion,
    this.dispatchedAt = 0,
    this.completed = false,
  });

  const CommandFeedback.idle()
    : phase = CommandFeedbackPhase.idle,
      instanceId = null,
      action = null,
      message = null,
      requestId = null,
      minimumVersion = null,
      dispatchedAt = 0,
      completed = false,
      errorCode = null;

  final CommandFeedbackPhase phase;
  final String? instanceId;
  final String? action;
  final String? message;
  final String? errorCode;
  final String? requestId;
  // Null until the host acknowledges this particular command.
  final int? minimumVersion;
  final int dispatchedAt;
  final bool completed;

  bool get isStop => action == 'stop' || action == 'force_stop';
  bool get isLaunch => action == 'start' || action == 'restart';
  bool get isPower => isLaunch || isStop;

  CommandFeedback settle(
    CommandFeedbackPhase phase,
    String? message, [
    String? code,
  ]) => CommandFeedback(
    phase: phase,
    instanceId: instanceId,
    action: action,
    requestId: requestId,
    message: message,
    errorCode: code,
  );
}

/// Single Dart-side projection of Android-authoritative workspace state.
///
/// Enforces:
/// - Monotonic [WorkspaceSnapshot.version] acceptance (stale snapshots dropped).
/// - Request deduplication while an identical command is in-flight.
/// - Honest status rendering (never optimistically paints starting as running).
class WorkspaceRepository extends ChangeNotifier {
  WorkspaceRepository({required WorkspaceBridgeService bridge})
    : _bridge = bridge;

  final WorkspaceBridgeService _bridge;
  late final backups = BackupTransfers(_bridge);

  WorkspaceSnapshot? _snapshot;
  WorkspaceSnapshot? get snapshot => _snapshot;

  AppSettingsData? _appSettings;
  AppSettingsData? get appSettings => _appSettings;

  int _settingsReadEpoch = 0;
  int _settingsWriteEpoch = 0;
  int _snapshotReadEpoch = 0;
  int _acceptedSnapshots = 0;

  bool _loading = false;
  bool get loading => _loading;

  bool _bridgeDisconnected = false;
  bool get bridgeDisconnected => _bridgeDisconnected;

  String? _connectionError;
  String? get connectionError => _connectionError;

  CommandFeedback _commandFeedback = const CommandFeedback.idle();
  CommandFeedback get commandFeedback => _commandFeedback;

  // Register before calling the host. A failure may arrive before the method
  // reply, while another instance is selected, or in the same frame as a peer.
  // Navigating to a terminal or editing a guest cannot acknowledge its power
  // request. Both lanes keep their own latest request for the same instance.
  final _commands = <_CommandKey, CommandFeedback>{};
  final _dismissedPower = <String>{};
  int _feedbackRevision = 0;
  int get feedbackRevision => _feedbackRevision;
  CommandFeedback? powerFor(String id) => _commands[(id: id, power: true)];
  CommandFeedback? feedbackFor(String id) =>
      powerFor(id) ?? _commands[(id: id, power: false)];
  bool powerDismissed(String id) => _dismissedPower.contains(id);

  void _replace(_CommandKey key, CommandFeedback? next) {
    final previous = _commands[key];
    if (identical(previous, next)) return;
    if (next == null) {
      _commands.remove(key);
    } else {
      _commands[key] = next;
    }
    if (identical(_commandFeedback, previous)) {
      _commandFeedback = next ?? const CommandFeedback.idle();
    }
    _feedbackRevision++;
  }

  int _requestSequence = 0;
  final Set<String> _inFlightActionKeys = <String>{};
  bool _attached = false;

  Future<void> initialize() async {
    if (!_attached) {
      _bridge.attachCallbacks(
        onSnapshot: _applySnapshot,
        onCommandEvent: _handleCommandEvent,
      );
      _attached = true;
    }
    await Future.wait([loadInitialSnapshot(), _loadInitialAppSettings()]);
  }

  Future<void> _loadInitialAppSettings() async {
    try {
      await getAppSettings();
    } catch (_) {
      // Settings read failure must not block snapshot init or flag disconnect.
    }
  }

  Future<void> loadInitialSnapshot() =>
      _readSnapshot(_bridge.getWorkspaceSnapshot, '无法连接 Android 宿主状态源');

  Future<void> refresh() => _readSnapshot(_bridge.refreshWorkspace, '刷新宿主状态失败');

  Future<void> _readSnapshot(
    Future<WorkspaceSnapshot> Function() read,
    String failureMessage,
  ) async {
    final request = ++_snapshotReadEpoch;
    final acceptedBeforeRead = _acceptedSnapshots;
    _loading = true;
    notifyListeners();
    try {
      final snap = await read();
      if (request != _snapshotReadEpoch) return;
      _applySnapshot(
        snap,
        allowVersionReset: _snapshot == null || _bridgeDisconnected,
      );
    } catch (e) {
      // A valid host push can overtake the request. Its late failure must
      // neither flash a disconnect banner nor invalidate active transfers.
      if (request != _snapshotReadEpoch ||
          acceptedBeforeRead != _acceptedSnapshots) {
        return;
      }
      _bridgeDisconnected = true;
      _connectionError = workspaceFailureMessage(failureMessage, e);
      backups.connectionLost();
    } finally {
      if (request == _snapshotReadEpoch) {
        _loading = false;
        notifyListeners();
      }
    }
  }

  Future<CommandResult> selectActiveInstance(String instanceId) async {
    final result = await _bridge.selectActiveInstance(instanceId);
    if (result.status == CommandStatus.completed ||
        result.status == CommandStatus.accepted) {
      await refresh();
    } else if (result.status == CommandStatus.failed ||
        result.status == CommandStatus.rejected) {
      _commandFeedback = CommandFeedback(
        phase: CommandFeedbackPhase.failure,
        instanceId: instanceId,
        action: 'select',
        message: result.message ?? '切换实例失败',
        errorCode: result.errorCode,
      );
      notifyListeners();
    }
    return result;
  }

  Future<CommandResult> startInstance(String instanceId) => _dispatchCommand(
    actionKey: 'start:$instanceId',
    instanceId: instanceId,
    action: 'start',
    invoke: _bridge.startInstance,
  );

  Future<CommandResult> stopInstance(String instanceId, {bool force = false}) =>
      _dispatchCommand(
        actionKey: 'stop:$instanceId',
        instanceId: instanceId,
        action: force ? 'force_stop' : 'stop',
        force: force,
        invoke: _bridge.stopInstance,
      );

  Future<CommandResult> openTerminal(String instanceId) => _dispatchCommand(
    actionKey: 'terminal:$instanceId',
    instanceId: instanceId,
    action: 'open_terminal',
    invoke: _bridge.openTerminal,
  );

  Future<CommandResult> openDesktop(String instanceId) => _dispatchCommand(
    actionKey: 'desktop:$instanceId',
    instanceId: instanceId,
    action: 'open_desktop',
    invoke: _bridge.openDesktop,
  );

  Future<CommandResult> openLegacyRoute(String routeKey) async {
    final result = await _bridge.openLegacyRoute(routeKey);
    // Detail surfaces own their feedback. Host diagnostics must not replace a
    // pending instance operation or appear on the workstation after navigation.
    if (routeKey == 'instance_detail' ||
        routeKey.startsWith('instance_detail:')) {
      return result;
    }
    if (result.status == CommandStatus.failed ||
        result.status == CommandStatus.rejected) {
      _commandFeedback = CommandFeedback(
        phase: CommandFeedbackPhase.failure,
        action: 'route:$routeKey',
        message: result.message ?? '无法打开旧版路由',
        errorCode: result.errorCode,
      );
      notifyListeners();
    }
    return result;
  }

  Future<void> setThemeId(String themeId) async {
    try {
      final snap = await _bridge.setThemeId(themeId);
      _applySnapshot(snap);
    } catch (e) {
      _connectionError = workspaceFailureMessage('切换主题预设失败', e);
      notifyListeners();
    }
  }

  Future<void> setThemeMode(ThemeModeValue mode) async {
    try {
      final snap = await _bridge.setThemeMode(mode);
      _applySnapshot(snap);
    } catch (e) {
      _connectionError = workspaceFailureMessage('更新明暗模式失败', e);
      notifyListeners();
    }
  }

  Future<void> setGlassMode(GlassModeValue mode) async {
    try {
      final snap = await _bridge.setGlassMode(mode);
      _applySnapshot(snap);
    } catch (e) {
      _connectionError = workspaceFailureMessage('更新玻璃档位失败', e);
      notifyListeners();
    }
  }

  Future<void> setPureBlack(bool enabled) async {
    try {
      final snap = await _bridge.setPureBlack(enabled);
      _applySnapshot(snap);
    } catch (e) {
      _connectionError = workspaceFailureMessage('更新 OLED 纯黑失败', e);
      notifyListeners();
    }
  }

  Future<void> setCustomAccent(int? argb) async {
    try {
      final snap = await _bridge.setCustomAccent(argb);
      _applySnapshot(snap);
    } catch (e) {
      _connectionError = workspaceFailureMessage('更新强调色失败', e);
      notifyListeners();
    }
  }

  Future<bool> setTerminalCustomForeground(int? argb) async {
    try {
      final snap = await _bridge.setTerminalCustomForeground(argb);
      _applySnapshot(snap);
      return true;
    } catch (e) {
      _connectionError = workspaceFailureMessage('更新终端字体颜色失败', e);
      notifyListeners();
      return false;
    }
  }

  Future<bool> setTerminalPromptAccent(int? argb) async {
    try {
      final snap = await _bridge.setTerminalPromptAccent(argb);
      _applySnapshot(snap);
      return true;
    } catch (e) {
      _connectionError = workspaceFailureMessage('更新终端符号颜色失败', e);
      notifyListeners();
      return false;
    }
  }

  Future<bool> setTelemetryGlow(int? argb) async {
    try {
      final snap = await _bridge.setTelemetryGlow(argb);
      _applySnapshot(snap);
      return true;
    } catch (e) {
      _connectionError = workspaceFailureMessage('更新遥测发光色失败', e);
      notifyListeners();
      return false;
    }
  }

  Future<void> setSurfaceOpacityPercent(int percent) async {
    try {
      final snap = await _bridge.setSurfaceOpacityPercent(percent);
      _applySnapshot(snap);
    } catch (e) {
      _connectionError = workspaceFailureMessage('更新表面不透明度失败', e);
      notifyListeners();
    }
  }

  Future<void> setCornerRadiusDp(int dp) async {
    try {
      final snap = await _bridge.setCornerRadiusDp(dp);
      _applySnapshot(snap);
    } catch (e) {
      _connectionError = workspaceFailureMessage('更新圆角半径失败', e);
      notifyListeners();
    }
  }

  Future<void> setFontChoice(String choice) async {
    try {
      final snap = await _bridge.setFontChoice(choice);
      _applySnapshot(snap);
    } catch (e) {
      _connectionError = workspaceFailureMessage('更新界面字体失败', e);
      notifyListeners();
    }
  }

  Future<void> setTerminalScrimAlpha(int alpha) async {
    try {
      final snap = await _bridge.setTerminalScrimAlpha(alpha);
      _applySnapshot(snap);
    } catch (e) {
      _connectionError = workspaceFailureMessage('更新壁纸压暗失败', e);
      notifyListeners();
    }
  }

  Future<void> setCursorBlink(bool enabled) async {
    try {
      final snap = await _bridge.setCursorBlink(enabled);
      _applySnapshot(snap);
    } catch (e) {
      _connectionError = workspaceFailureMessage('更新终端光标闪烁失败', e);
      notifyListeners();
    }
  }

  Future<void> saveCustomSlot(
    CustomThemeSlotData slot, {
    bool applyImmediately = true,
  }) async {
    try {
      final snap = await _bridge.saveCustomSlot(slot, applyImmediately);
      _applySnapshot(snap);
    } catch (e) {
      _connectionError = workspaceFailureMessage('保存自定义主题槽位失败', e);
      notifyListeners();
    }
  }

  Future<void> clearCustomSlot(int slotIndex) async {
    try {
      final snap = await _bridge.clearCustomSlot(slotIndex);
      _applySnapshot(snap);
    } catch (e) {
      _connectionError = workspaceFailureMessage('清除自定义主题槽位失败', e);
      notifyListeners();
    }
  }

  Future<CommandResult> pickBackgroundWallpaper() =>
      _bridge.pickBackgroundWallpaper();

  Future<void> clearBackgroundWallpaper() async {
    try {
      final snap = await _bridge.clearBackgroundWallpaper();
      _applySnapshot(snap);
    } catch (e) {
      _connectionError = workspaceFailureMessage('清除壁纸失败', e);
      notifyListeners();
    }
  }

  Future<ThemeExportResult> exportThemeJson() => _bridge.exportThemeJson();

  Future<ThemeImportResult> importThemeJson(String jsonPayload) async {
    final res = await _bridge.importThemeJson(jsonPayload);
    if (res.applied) {
      await refresh();
    }
    return res;
  }

  // --- Stage 2A: Instance Detail, Hardware, SSH & Port Forwarding ---

  Future<InstanceDetailData?> getInstanceDetail(String instanceId) =>
      _bridge.getInstanceDetail(instanceId);

  Future<CommandResult> restartInstance(String instanceId) => _dispatchCommand(
    actionKey: 'restart:$instanceId',
    instanceId: instanceId,
    action: 'restart',
    invoke: _bridge.restartInstance,
  );

  Future<CommandResult> cloneInstance(String instanceId) => _dispatchCommand(
    actionKey: 'clone:$instanceId',
    instanceId: instanceId,
    action: 'clone',
    invoke: _bridge.cloneInstance,
  );

  Future<CommandResult> resetInstanceState(String instanceId) =>
      _dispatchCommand(
        actionKey: 'reset:$instanceId',
        instanceId: instanceId,
        action: 'reset',
        invoke: _bridge.resetInstanceState,
      );

  Future<CommandResult> deleteInstance(
    String instanceId, {
    required String confirmPhrase,
  }) async {
    final reqId = 'req-${++_requestSequence}-delete-$instanceId';
    final res = await _bridge.deleteInstance(
      InstanceDeleteRequest(
        requestId: reqId,
        instanceId: instanceId,
        confirmPhrase: confirmPhrase,
      ),
    );
    // A list omission can be transient. Only a verified deletion retires both.
    if (res.status == CommandStatus.completed) {
      _replace((id: instanceId, power: true), null);
      _replace((id: instanceId, power: false), null);
      _dismissedPower.remove(instanceId);
      await refresh();
    }
    return res;
  }

  Future<CommandResult> updateInstanceHardware({
    required String instanceId,
    required int cpuCores,
    required int ramMb,
    required int diskGb,
    required bool gpuAccelerationEnabled,
  }) async {
    final reqId = 'req-${++_requestSequence}-hw-$instanceId';
    final res = await _bridge.updateInstanceHardware(
      InstanceHardwareUpdateRequest(
        requestId: reqId,
        instanceId: instanceId,
        cpuCores: cpuCores,
        ramMb: ramMb,
        diskGb: diskGb,
        gpuAccelerationEnabled: gpuAccelerationEnabled,
      ),
    );
    // Hardware edits have a separate banner in the editor.
    if (res.status == CommandStatus.completed) {
      await refresh();
    }
    return res;
  }

  Future<CommandResult> exportInstanceBackup(
    String instanceId, {
    Object? owner,
  }) => backups.start(owner, _snapshot?.version ?? 0, instanceId: instanceId);

  Future<CommandResult> openLocalEditor(String instanceId) =>
      _bridge.openLocalEditor(instanceId);

  Future<HostHardwareInfoData> getHostHardwareInfo() =>
      _bridge.getHostHardwareInfo();

  Future<List<SshProfileData>> listSshProfiles(String? instanceId) =>
      _bridge.listSshProfiles(instanceId);

  Future<CommandResult> saveSshProfile(SshProfileData profile) =>
      _bridge.saveSshProfile(profile);

  Future<CommandResult> deleteSshProfile(String profileId) =>
      _bridge.deleteSshProfile(profileId);

  Future<List<PortForwardRuleData>> listPortForwards(String instanceId) =>
      _bridge.listPortForwards(instanceId);

  Future<CommandResult> addPortForward({
    required String instanceId,
    String? ruleId,
    required PortProtocolValue protocol,
    required int hostPort,
    required int guestPort,
    required String description,
    String bindAddress = '127.0.0.1',
    bool allowLanExposure = false,
  }) async {
    final reqId = 'req-${++_requestSequence}-pf-$instanceId';
    final res = await _bridge.addPortForward(
      PortForwardMutationRequest(
        requestId: reqId,
        instanceId: instanceId,
        ruleId: ruleId,
        protocol: protocol,
        hostPort: hostPort,
        guestPort: guestPort,
        description: description,
        bindAddress: bindAddress,
        allowLanExposure: allowLanExposure,
      ),
    );
    return res;
  }

  Future<CommandResult> togglePortForward(
    String instanceId,
    String ruleId,
    bool enabled,
  ) => _bridge.togglePortForward(instanceId, ruleId, enabled);

  Future<CommandResult> deletePortForward(String instanceId, String ruleId) =>
      _bridge.deletePortForward(instanceId, ruleId);

  // --- Stage 2B: Distros & Creation Wizard ---

  Future<List<DistroCatalogEntryData>> listDistroCatalog() =>
      _bridge.listDistroCatalog();

  Future<CreateInstanceResultData> openNativeInstaller(String distroId) async {
    final requestId =
        'install-${DateTime.now().microsecondsSinceEpoch}-${++_requestSequence}';
    final result = await _bridge.openNativeInstaller(requestId, distroId);
    if (result.requestId != requestId ||
        (result.status == CommandStatus.completed &&
            (result.createdInstanceId?.isEmpty ?? true))) {
      return CreateInstanceResultData(
        requestId: requestId,
        status: CommandStatus.failed,
        errorCode: 'INSTALL_RESULT_UNKNOWN',
        message: '未能确认安装结果，请核对实例列表。',
        retryable: false,
      );
    }
    if (result.status == CommandStatus.completed) {
      await refresh();
      if (_bridgeDisconnected ||
          _snapshot?.activeInstanceId != result.createdInstanceId) {
        return CreateInstanceResultData(
          requestId: requestId,
          status: CommandStatus.failed,
          createdInstanceId: result.createdInstanceId,
          errorCode: 'INSTALL_SELECTION_UNCONFIRMED',
          message: '实例已经创建，但未确认切换到新实例。请到实例列表核对，不要重复安装。',
          retryable: false,
        );
      }
    }
    return result;
  }

  Future<CommandResult> importInstanceArchive({Object? owner}) =>
      backups.start(owner, _snapshot?.version ?? 0);

  Future<CreateInstanceResultData> createInstance(
    CreateInstanceRequestData request,
  ) async {
    final res = await _bridge.createInstance(request);
    if (res.status == CommandStatus.completed) {
      await refresh();
    }
    return res;
  }

  // --- Stage 2C: Settings, Guest Features, Compat, Logs & About ---

  Future<AppSettingsData> getAppSettings() async {
    final writeEpoch = _settingsWriteEpoch;
    final readEpoch = ++_settingsReadEpoch;
    final fetched = await _bridge.getAppSettings();
    if (writeEpoch != _settingsWriteEpoch) {
      return _appSettings ?? fetched;
    }
    if (readEpoch == _settingsReadEpoch && _appSettings != fetched) {
      _appSettings = fetched;
      notifyListeners();
    }
    return fetched;
  }

  Future<AppSettingsData> updateAppSettings(AppSettingsData settings) async {
    final writeEpoch = ++_settingsWriteEpoch;
    _settingsReadEpoch++;
    final updated = await _bridge.updateAppSettings(settings);
    if (writeEpoch == _settingsWriteEpoch && _appSettings != updated) {
      _appSettings = updated;
      notifyListeners();
    }
    await refresh();
    return updated;
  }

  Future<CommandResult> setFlutterShellEnabled(bool enabled) =>
      _bridge.setFlutterShellEnabled(enabled);

  Future<GuestFeaturesSnapshotData> getGuestFeatures(String? instanceId) =>
      _bridge.getGuestFeatures(instanceId);

  Future<DockerEngineSnapshot> dockerEngine(
    String instanceId,
    DockerEngineAction action,
    String? sessionGeneration,
  ) => _bridge.dockerEngine(instanceId, action, sessionGeneration);

  Future<List<CompatSectionData>> getCompatExplanations() =>
      _bridge.getCompatExplanations();

  Future<AppAboutInfoData> getAppAboutInfo() => _bridge.getAppAboutInfo();

  Future<LogSnapshotData> readLogs(String kind, String? instanceId) =>
      _bridge.readLogs(kind, instanceId);

  Future<CommandResult> clearLogs(String kind, String? instanceId) =>
      _bridge.clearLogs(kind, instanceId);

  Future<CommandResult> exportLogs(String kind, String? instanceId) =>
      _bridge.exportLogs(kind, instanceId);

  Future<ServerPowerStatusData> getServerPowerStatus() =>
      _bridge.getServerPowerStatus();

  Future<CommandResult> openBatteryOptimizationSettings() =>
      _bridge.openBatteryOptimizationSettings();

  Future<WatchdogStatusData> getWatchdogStatus(String instanceId) =>
      _bridge.getWatchdogStatus(instanceId);

  Future<CommandResult> setInstanceBootAutoStart(
    String instanceId,
    bool enabled,
  ) => _bridge.setInstanceBootAutoStart(instanceId, enabled);

  Future<CommandResult> setInstanceCrashWatchdog(
    String instanceId,
    bool enabled,
  ) => _bridge.setInstanceCrashWatchdog(instanceId, enabled);

  void dismissCommand(CommandFeedback feedback) {
    final id = feedback.instanceId;
    if (id == null) return;
    final key = (id: id, power: feedback.isPower);
    if (identical(_commands[key], feedback)) {
      if (key.power) _dismissedPower.add(id);
      _replace(key, null);
      notifyListeners();
    }
  }

  void expireSuccesses() {
    final revision = _feedbackRevision;
    for (final key in _commands.keys.toList()) {
      if (_commands[key]?.phase == CommandFeedbackPhase.success) {
        _replace(key, null);
      }
    }
    if (revision != _feedbackRevision) notifyListeners();
  }

  Future<CommandResult> _dispatchCommand({
    required String actionKey,
    required String instanceId,
    required String action,
    bool force = false,
    required Future<CommandResult> Function(CommandRequest request) invoke,
  }) async {
    final currentVersion = _snapshot?.version ?? 0;
    if (_inFlightActionKeys.contains(actionKey)) {
      return CommandResult(
        requestId: 'dedup-$actionKey',
        status: CommandStatus.deduplicated,
        resultingVersion: currentVersion,
        errorCode: 'COMMAND_IN_FLIGHT',
        message: '指令正在执行，已忽略重复触发',
        retryable: false,
      );
    }

    _inFlightActionKeys.add(actionKey);
    final reqId = 'req-${++_requestSequence}-$action-$instanceId';
    _commandFeedback = CommandFeedback(
      phase: CommandFeedbackPhase.pending,
      requestId: reqId,
      dispatchedAt: currentVersion,
      instanceId: instanceId,
      action: action,
      message: _pendingCopy(action),
    );
    final key = (id: instanceId, power: _commandFeedback.isPower);
    if (key.power) {
      _dismissedPower.remove(instanceId);
      _replace((id: instanceId, power: false), null);
    } else if (powerFor(instanceId)?.phase == CommandFeedbackPhase.success) {
      _replace((id: instanceId, power: true), null);
    }
    _replace(key, _commandFeedback);
    notifyListeners();

    try {
      final reply = await invoke(
        CommandRequest(
          requestId: reqId,
          instanceId: instanceId,
          expectedVersion: currentVersion,
          force: force,
        ),
      );
      final result = reply.requestId == reqId
          ? reply
          : CommandResult(
              requestId: reqId,
              status: CommandStatus.failed,
              resultingVersion: currentVersion,
              errorCode: 'RECEIPT_MISMATCH',
              message: '无法确认这次操作的结果，请刷新后核对。',
              retryable: false,
            );
      _applyReply(key, result);
      if (result.status == CommandStatus.accepted ||
          result.status == CommandStatus.completed) {
        // Pull fresh authoritative snapshot; never fabricate state locally.
        try {
          final fresh = await _bridge.refreshWorkspace();
          _applySnapshot(fresh);
        } catch (_) {
          // Keep current state until host pushes next snapshot.
        }
      }
      return result;
    } catch (e) {
      final failure = CommandResult(
        requestId: reqId,
        status: CommandStatus.failed,
        resultingVersion: _snapshot?.version ?? currentVersion,
        errorCode: 'BRIDGE_EXCEPTION',
        message: workspaceFailureMessage('指令执行异常', e),
        retryable: true,
      );
      _applyReply(key, failure);
      return failure;
    } finally {
      _inFlightActionKeys.remove(actionKey);
    }
  }

  void _applySnapshot(
    WorkspaceSnapshot incoming, {
    bool allowVersionReset = false,
  }) {
    final existing = _snapshot;
    if (!allowVersionReset &&
        existing != null &&
        incoming.version < existing.version) {
      return;
    }
    _acceptedSnapshots++;
    _snapshot = incoming;
    _bridgeDisconnected = false;
    _connectionError = null;
    if (allowVersionReset &&
        existing != null &&
        incoming.version < existing.version) {
      _commands.clear();
      _dismissedPower.clear();
      _commandFeedback = const CommandFeedback.idle();
      _feedbackRevision++;
    }
    for (final key in _commands.keys.toList()) {
      _reconcile(key, incoming);
    }
    notifyListeners();
  }

  void _reconcile(_CommandKey key, WorkspaceSnapshot snapshot) {
    final id = key.id;
    final feedback = _commands[key]!;
    final target = snapshot.instances
        .where((item) => item.id == id)
        .firstOrNull;
    if (target == null) {
      // The bridge can temporarily omit unreadable metadata.
      if (feedback.phase == CommandFeedbackPhase.success) _replace(key, null);
      return;
    }
    final status = target.status;
    final running = status == InstanceStatus.running;
    final stopped =
        status == InstanceStatus.stopped || status == InstanceStatus.suspended;
    if (feedback.phase == CommandFeedbackPhase.success) {
      if ((feedback.isLaunch && !running) || (feedback.isStop && !stopped)) {
        _replace(key, null);
      }
      return;
    }
    if (feedback.phase == CommandFeedbackPhase.failure) {
      // A later confirmed shutdown supersedes a stop timeout. Polling the
      // still-running guest must never erase the failure or a start error.
      if (feedback.isStop && stopped) _replace(key, null);
      return;
    }
    final minimum = feedback.minimumVersion;
    if (minimum == null || snapshot.version < minimum) return;
    if (!feedback.isLaunch && !feedback.isStop) return;
    if (snapshot.pendingCommand?.instanceId == id) return;

    void success(String message) =>
        _replace(key, feedback.settle(CommandFeedbackPhase.success, message));
    void fail(String code, String message) => _replace(
      key,
      feedback.settle(CommandFeedbackPhase.failure, message, code),
    );

    if (feedback.isStop) {
      if (stopped) {
        success('实例已停止');
      } else if (status == InstanceStatus.error) {
        fail('STOP_ERROR', target.statusDetail ?? '停止实例异常');
      }
      return;
    }

    final restart = feedback.action == 'restart';
    final error = snapshot.lastError;
    if (error != null &&
        error.instanceId == id &&
        error.code == (restart ? 'RESTART_FAILED' : 'START_FAILED')) {
      fail(error.code, error.message);
    } else if (running) {
      // A failed restart can leave the previous session RUNNING. Its
      // replacement is only confirmed by the matching completion event.
      if (restart && !feedback.completed) return;
      success(restart ? '实例已重新启动' : '实例已启动运行');
    } else if (status == InstanceStatus.error ||
        status == InstanceStatus.unavailable ||
        status == InstanceStatus.disconnected ||
        stopped) {
      final code = restart
          ? (stopped || status == InstanceStatus.disconnected
                ? 'RESTART_NOT_RUNNING'
                : 'RESTART_ERROR')
          : 'START_NOT_RUNNING';
      fail(
        code,
        target.statusDetail ??
            (restart ? '重启后实例未能进入运行态，请检查日志后重试。' : '实例未能进入运行态'),
      );
    }
  }

  void _applyReply(_CommandKey key, CommandResult result) {
    final current = _commands[key];
    if (current == null ||
        current.requestId != result.requestId ||
        current.phase != CommandFeedbackPhase.pending ||
        current.completed) {
      return;
    }
    switch (result.status) {
      case CommandStatus.completed when current.action == 'open_terminal':
        // Navigation itself is the success signal. Its reply may arrive after
        // the activity has been paused and even after the guest has exited.
        _replace(key, null);
      case CommandStatus.completed when !key.power:
        _replace(
          key,
          current.settle(CommandFeedbackPhase.success, result.message),
        );
      case CommandStatus.completed:
      case CommandStatus.accepted:
        // The snapshot can beat the method reply. Check the newest accepted
        // snapshot now, even if the subsequent refresh fails or arrives late.
        final floor = current.minimumVersion ?? (current.dispatchedAt + 1);
        _replace(
          key,
          CommandFeedback(
            phase: CommandFeedbackPhase.pending,
            requestId: current.requestId,
            instanceId: key.id,
            action: current.action,
            dispatchedAt: current.dispatchedAt,
            completed: result.status == CommandStatus.completed,
            minimumVersion: result.resultingVersion > floor
                ? result.resultingVersion
                : floor,
            message: result.status == CommandStatus.accepted
                ? result.message ?? current.message
                : current.message,
          ),
        );
        if (_snapshot != null) _reconcile(key, _snapshot!);
      case CommandStatus.deduplicated:
        _replace(key, null);
      case CommandStatus.staleVersion:
      case CommandStatus.rejected:
      case CommandStatus.failed:
        _replace(
          key,
          current.settle(
            CommandFeedbackPhase.failure,
            result.message ?? '指令未完成',
            result.errorCode,
          ),
        );
    }
    notifyListeners();
  }

  void _handleCommandEvent(CommandResult result) {
    if (backups.handle(result)) return;
    final command = _commands.values
        .where((item) => item.requestId == result.requestId && item.isPower)
        .firstOrNull;
    if (command == null || command.phase != CommandFeedbackPhase.pending) {
      return;
    }
    final expected = command.isStop
        ? 'STOP_FAILED'
        : command.action == 'restart'
        ? 'RESTART_FAILED'
        : 'START_FAILED';
    final failure =
        result.status == CommandStatus.failed && result.errorCode == expected;
    final completion =
        result.status == CommandStatus.completed &&
        command.isLaunch &&
        result.errorCode == null;
    if (!failure && !completion) return;
    final snapshot = _snapshot;
    if (command.isStop &&
        snapshot != null &&
        snapshot.version >= result.resultingVersion) {
      final status = snapshot.instances
          .where((item) => item.id == command.instanceId)
          .firstOrNull
          ?.status;
      if (status == InstanceStatus.stopped ||
          status == InstanceStatus.suspended) {
        return;
      }
    }
    _applyReply((id: command.instanceId!, power: true), result);
  }

  String _pendingCopy(String action) => switch (action) {
    'start' => '已向宿主提交启动请求，等待实例启动…',
    'restart' => '正在重启实例…',
    'stop' || 'force_stop' => '已向宿主提交停止请求…',
    'open_terminal' => '正在连接原生终端…',
    'open_desktop' => '正在检查桌面入口策略…',
    _ => '正在处理请求…',
  };

  @override
  void dispose() {
    _snapshotReadEpoch++;
    _commands.clear();
    _dismissedPower.clear();
    backups.dispose();
    if (_attached) {
      _bridge.detachCallbacks();
      _attached = false;
    }
    super.dispose();
  }
}
