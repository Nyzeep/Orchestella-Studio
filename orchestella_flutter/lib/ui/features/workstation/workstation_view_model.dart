import 'dart:async';
import 'dart:collection';

import 'package:flutter/foundation.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../../data/repositories/backup_transfers.dart';
import '../../../data/repositories/workspace_repository.dart';
import '../../../data/services/recent_history_store.dart';
import '../../../data/services/workstation_tasks.dart';
import '../../core/backdrop/workbench_backdrop.dart';
import '../../core/glass/optical_glass_frame_gate.dart';
import '../../core/glass/optical_glass_tier.dart';
import '../../core/theme/optical_tokens.dart';
import '../instances/instance_catalog.dart';
import 'dashboard_layout.dart';

/// One sample per 3-second host interval. Gaps stay empty across background
/// pauses. The chart has no timer, disk cache or fabricated historical data.
class ResourceHistory {
  static const intervalMs = 3000;
  static const limit = 224;
  final _samples = ListQueue<TelemetrySnapshot?>(limit);
  int? _lastTime;

  List<TelemetrySnapshot?> get samples => List.unmodifiable(_samples);

  void record(TelemetrySnapshot? next) {
    if (next == null || next.sampledAtEpochMs <= 0) return;
    final time = next.sampledAtEpochMs;
    final last = _lastTime;
    if (last != null) {
      if (time < last || time - last >= limit * intervalMs) {
        _samples.clear();
      } else {
        final steps = time ~/ intervalMs - last ~/ intervalMs;
        if (steps == 0) _samples.removeLast();
        for (int i = 1; i < steps; i++) {
          _samples.add(null);
        }
      }
    }
    _samples.add(next);
    while (_samples.length > limit) {
      _samples.removeFirst();
    }
    _lastTime = time;
  }
}

/// Presentation state and intent dispatcher for the workstation.
class WorkstationViewModel extends ChangeNotifier {
  WorkstationViewModel({
    required WorkspaceRepository repository,
    RecentHistoryStore? recentHistoryStore,
    GlassDeviceCapPersistence? glassCapPersistence,
  }) : _repository = repository,
       _historyStore = recentHistoryStore,
       _historyLoaded = recentHistoryStore == null,
       _glassCapPersistence =
           glassCapPersistence ?? InMemoryGlassDeviceCapPersistence() {
    _onRepositoryChanged();
    _repository.addListener(_onRepositoryChanged);
    backups.addListener(notifyListeners);
    tasks.addListener(notifyListeners);
  }

  final WorkspaceRepository _repository;
  final tasks = WorkstationTasks();
  final GlassDeviceCapPersistence _glassCapPersistence;

  bool get glassFrameBudgetDowngraded =>
      _glassCapPersistence.isFrameBudgetDowngraded;

  Future<void> recordGlassDeviceCapDowngrade() async {
    if (_glassCapPersistence.isFrameBudgetDowngraded) return;
    await _glassCapPersistence.markFrameBudgetDowngraded();
    notifyListeners();
  }

  Future<void> clearGlassDeviceCapDowngrade() async {
    if (!_glassCapPersistence.isFrameBudgetDowngraded) return;
    await _glassCapPersistence.clearFrameBudgetDowngrade();
    notifyListeners();
  }

  bool _detailSheetOpen = false;
  bool get detailSheetOpen => _detailSheetOpen;
  String? _sheetInstanceId;

  // Refresh by identity even if the host reorders the list or changes focus.
  InstanceSummary? get sheetInstance {
    final id = _sheetInstanceId;
    if (id == null) return null;
    return snapshot?.instances.where((item) => item.id == id).firstOrNull;
  }

  void openSheetInstanceDetail() {
    final target = sheetInstance;
    if (_detailSheetOpen && target != null) openInstanceDetail(target.id);
  }

  bool _themeStudioOpen = false;
  bool get themeStudioOpen => _themeStudioOpen;

  String _activeTab = 'workstation';
  String get activeTab => _activeTab;

  String? _detailInstanceId;
  String? get detailInstanceId => _detailInstanceId;
  bool _openOnServices = false;
  bool get openOnServices => _openOnServices;

  bool _wizardOpen = false;
  bool get wizardOpen => _wizardOpen;

  String? _wizardInitialDistroId;
  String? get wizardInitialDistroId => _wizardInitialDistroId;

  ({String page, String? instanceId})? _settingsSubpage;
  String? get settingsSubpage => _settingsSubpage?.page;
  String? get settingsInstanceId => _settingsSubpage?.instanceId;

  bool get hasOpenSubpage =>
      _themeStudioOpen ||
      _detailInstanceId != null ||
      _wizardOpen ||
      _settingsSubpage != null;

  // The host sends the app wallpaper, not the terminal's private URI. Honour
  // it on first launch, but never undo an explicit in-session choice on refresh.
  OpticalBackdropMode? _backdropOverride;
  OpticalBackdropMode get backdropMode =>
      _backdropOverride ??
      (_theme.hasWallpaper
          ? OpticalBackdropMode.wallpaper
          : OpticalBackdropMode.tonal);

  double _wallpaperBlurSigma = 0.0;
  double get wallpaperBlurSigma => _wallpaperBlurSigma;

  bool _gpuRefractionEnabled = true;
  bool get gpuRefractionEnabled => _gpuRefractionEnabled;

  bool _elasticMotionEnabled = true;
  bool get elasticMotionEnabled => _elasticMotionEnabled;

  WorkspaceSnapshot? get snapshot => _repository.snapshot;
  bool get loading => _repository.loading;
  bool get bridgeDisconnected => _repository.bridgeDisconnected;
  String? get connectionError => _repository.connectionError;
  CommandFeedback get commandFeedback {
    final latest = _repository.commandFeedback;
    final id = activeInstance?.id;
    final power = id == null ? null : powerFor(id);
    if (power != null && power.phase == CommandFeedbackPhase.failure) {
      return power;
    }
    if (latest.instanceId == null && latest.action != null) return latest;
    return id == null ? latest : feedbackFor(id) ?? latest;
  }

  CommandFeedback? feedbackFor(String id) => _repository.feedbackFor(id);
  CommandFeedback? powerFor(String id) => _repository.powerFor(id);
  void expireSuccesses() => _repository.expireSuccesses();
  void dismissCommand(CommandFeedback command) =>
      _repository.dismissCommand(command);

  BridgeError? dashboardError({required bool primaryVisible}) {
    final error = snapshot?.lastError;
    final id = error?.instanceId;
    if (error == null || id == null) return error;
    final instance = activeInstance;
    if (instance == null || instance.id != id) return null;
    if (error.code == 'STOP_FAILED' &&
        (instance.status == InstanceStatus.stopped ||
            instance.status == InstanceStatus.suspended)) {
      return null;
    }
    if (const {
      'START_FAILED',
      'RESTART_FAILED',
      'STOP_FAILED',
    }.contains(error.code)) {
      if (_repository.powerDismissed(id)) return null;
      final power = powerFor(id);
      if (power != null &&
          (primaryVisible || power.phase != CommandFeedbackPhase.failure)) {
        return null;
      }
    }
    return primaryVisible && feedbackFor(id)?.message == error.message
        ? null
        : error;
  }

  OpticalThemeData _theme = OpticalThemeData.darkDefault();
  final history = ResourceHistory();
  final _telemetry = ValueNotifier<TelemetrySnapshot?>(null);
  ValueListenable<TelemetrySnapshot?> get telemetryChanges => _telemetry;
  OpticalThemeData get opticalTheme => _theme;

  OpticalGlassTier get requestedGlassTier {
    final tokens = snapshot?.theme;
    if (tokens == null) return OpticalGlassTier.full;
    return tierFromBridge(tokens.glassTier);
  }

  InstanceSummary? get activeInstance {
    final snap = snapshot;
    if (snap == null || snap.instances.isEmpty) return null;
    final activeId = snap.activeInstanceId;
    if (activeId != null) {
      for (final item in snap.instances) {
        if (item.id == activeId) return item;
      }
    }
    return snap.instances.firstWhere(
      (item) => item.status == InstanceStatus.running && item.canOpenTerminal,
      orElse: () => snap.instances.first,
    );
  }

  String? get activeInstanceLabel {
    final item = activeInstance;
    if (item == null) return null;
    return disambiguatedInstanceLabel(item, snapshot!.instances);
  }

  final catalog = InstanceCatalog();

  // Only an uninitialized store may use the previous host-order shortcuts.
  // A persisted empty list is a real decision, not a cache miss.
  static const int recentPreviewLimit = 2;
  static const int recentExpandedLimit = 6;
  static const int _historyLimit = 32;
  final RecentHistoryStore? _historyStore;
  bool _historyLoaded;
  bool _disposed = false;
  List<String>? _history;
  Future<bool> _writes = Future.value(true);
  int _generation = 0;

  Future<void> _loadHistory() async {
    if (_historyLoaded) return;
    try {
      _history = await _historyStore!.read();
    } catch (_) {
      // Do not reveal host order on a failed read (it may have been cleared).
      _history = const [];
    }
    _historyLoaded = true;
    if (!_disposed && snapshot != null) notifyListeners();
  }

  List<String> get _ids =>
      _history ??
      [
        for (final i in (snapshot?.instances ?? const <InstanceSummary>[]).take(
          _historyLimit,
        ))
          i.id,
      ];

  List<InstanceSummary> get recentInstances {
    final snap = snapshot;
    if (!_historyLoaded || snap == null) return const [];
    final active = activeInstance?.id;
    if (_history == null) {
      return snap.instances
          .where((i) => i.id != active)
          .take(recentExpandedLimit)
          .toList(growable: false);
    }
    if (_history!.isEmpty) return const [];
    final available = {for (final item in snap.instances) item.id: item};
    return [
      for (final id in _history!)
        if (id != active && available.containsKey(id)) available[id]!,
    ].take(recentExpandedLimit).toList(growable: false);
  }

  Future<bool> _persist(List<String> next) {
    final store = _historyStore;
    if (store == null) return Future.value(true);
    // Serial order prevents a slow write from resurrecting a cleared ID.
    return _writes = _writes.then((_) async {
      try {
        await store.write(next);
        return true;
      } catch (_) {
        return false;
      }
    });
  }

  void _record(String id, {bool notify = true}) {
    if (_disposed ||
        !_historyLoaded ||
        !(snapshot?.instances.any((item) => item.id == id) ?? false)) {
      return;
    }
    final available = snapshot!.instances.map((item) => item.id).toSet();
    final ids = _ids.where(available.contains).toList(growable: false);
    if (_history != null &&
        ids.firstOrNull == id &&
        ids.length == _history!.length) {
      return;
    }
    final next = <String>{
      id,
      ...ids,
    }.take(_historyLimit).toList(growable: false);
    _history = next;
    unawaited(_persist(next));
    if (notify && _activeTab == 'workstation' && !hasOpenSubpage) {
      notifyListeners();
    }
  }

  Future<CommandResult> _used(String id, Future<CommandResult> command) async {
    final generation = _generation;
    final result = await command;
    if (generation == _generation &&
        (result.status == CommandStatus.completed ||
            result.status == CommandStatus.accepted)) {
      _record(id);
    }
    return result;
  }

  /// No calls to the repository: only this private list is eligible for undo.
  Future<Future<bool> Function()?> clearRecentHistory() async {
    if (!_historyLoaded || _disposed || recentInstances.isEmpty) return null;
    final previous = _ids;
    final generation = ++_generation;
    _history = const [];
    notifyListeners();
    if (!await _persist(const [])) {
      if (!_disposed && _generation == generation) {
        _history = <String>{..._ids, ...previous}.toList();
        notifyListeners();
      }
      return null;
    }
    return () async {
      if (_disposed || _generation != generation) return false;
      ++_generation;
      final available = snapshot?.instances.map((i) => i.id).toSet() ?? {};
      final current = _ids;
      final next = <String>{
        ...current,
        ...previous,
      }.where(available.contains).take(_historyLimit).toList(growable: false);
      _history = next;
      notifyListeners();
      final saved = await _persist(next);
      if (!saved && !_disposed && identical(_history, next)) {
        _history = current;
        notifyListeners();
      }
      return saved;
    };
  }

  int get runningCount =>
      snapshot?.instances
          .where((item) => item.status == InstanceStatus.running)
          .length ??
      0;

  bool get reduceMotion =>
      !_elasticMotionEnabled || (snapshot?.capabilities.reduceMotion ?? false);
  bool get reduceTransparency =>
      snapshot?.capabilities.reduceTransparency ?? false;
  bool get highContrast => snapshot?.capabilities.highContrast ?? false;
  bool get lowRamDevice => snapshot?.capabilities.lowRamDevice ?? false;
  ThemeTokens? get themeTokens => snapshot?.theme;

  /// Only true when the selected active instance is genuinely running per
  /// Android host truth (never during starting/stopped/disconnected/error).
  bool get isActiveInstanceTrulyRunning =>
      activeInstance?.status == InstanceStatus.running && !bridgeDisconnected;

  Future<void> initialize() async {
    await Future.wait([_loadHistory(), _repository.initialize()]);
  }

  Future<void> refresh() async {
    await _repository.refresh();
    if (!_disposed && !bridgeDisconnected) await tasks.refresh();
  }

  Future<CommandResult> selectInstance(String instanceId) {
    unawaited(tasks.leaveProject());
    return _used(instanceId, _repository.selectActiveInstance(instanceId));
  }

  Future<CommandResult> triggerPrimaryAction() async {
    final instance = activeInstance;
    if (instance == null) {
      openWizard();
      return CommandResult(
        requestId: 'new-instance',
        status: CommandStatus.completed,
        resultingVersion: snapshot?.version ?? 0,
        retryable: false,
      );
    }
    if (instance.status == InstanceStatus.running && instance.canOpenTerminal) {
      return openTerminalById(instance.id);
    }
    if (instance.canLaunch &&
        (instance.status == InstanceStatus.stopped ||
            instance.status == InstanceStatus.suspended)) {
      return startInstanceById(instance.id);
    }
    openDetailSheet();
    return CommandResult(
      requestId: 'inspect:${instance.id}',
      status: CommandStatus.completed,
      resultingVersion: snapshot?.version ?? 0,
      retryable: false,
      message: instance.statusDetail ?? '已打开实例状态详情',
    );
  }

  Future<CommandResult> stopActiveInstance({bool force = false}) {
    final instance = activeInstance;
    if (instance == null) {
      return Future.value(
        CommandResult(
          requestId: 'stop:none',
          status: CommandStatus.rejected,
          resultingVersion: snapshot?.version ?? 0,
          errorCode: 'NO_ACTIVE_INSTANCE',
          message: '当前没有可停止的实例',
          retryable: false,
        ),
      );
    }
    return _repository.stopInstance(instance.id, force: force);
  }

  Future<CommandResult> openActiveDesktop() {
    final instance = activeInstance;
    if (instance == null) {
      return Future.value(
        CommandResult(
          requestId: 'desktop:none',
          status: CommandStatus.rejected,
          resultingVersion: snapshot?.version ?? 0,
          errorCode: 'NO_ACTIVE_INSTANCE',
          message: '当前没有可用实例',
          retryable: false,
        ),
      );
    }
    return openDesktopById(instance.id);
  }

  void openDetailSheet() {
    final target = activeInstance;
    if (!_detailSheetOpen && target != null) {
      _sheetInstanceId = target.id;
      _detailSheetOpen = true;
      notifyListeners();
    }
  }

  void closeDetailSheet() {
    if (_detailSheetOpen) {
      _detailSheetOpen = false;
      notifyListeners();
    }
  }

  void toggleDetailSheet() {
    if (_detailSheetOpen) {
      closeDetailSheet();
    } else {
      openDetailSheet();
    }
  }

  void openThemeStudio() {
    if (!_themeStudioOpen) {
      _detailSheetOpen = false;
      _themeStudioOpen = true;
      notifyListeners();
    }
  }

  void closeThemeStudio() {
    if (_themeStudioOpen) {
      _themeStudioOpen = false;
      notifyListeners();
    }
  }

  bool _showConnections = false;
  bool get showConnections => _showConnections;

  void openConnections() => selectTab('hardware', connections: true);

  void selectTab(String tabKey, {bool connections = false}) {
    if (_activeTab != tabKey ||
        _detailInstanceId != null ||
        _themeStudioOpen ||
        _wizardOpen ||
        _settingsSubpage != null) {
      _activeTab = tabKey;
      _showConnections = connections;
      _detailInstanceId = null;
      _themeStudioOpen = false;
      _wizardOpen = false;
      _settingsSubpage = null;
      _detailSheetOpen = false;
      notifyListeners();
    }
  }

  void openSettingsSubpage(String subpageKey, {String? instanceId}) {
    _detailSheetOpen = false;
    _themeStudioOpen = false;
    _wizardOpen = false;
    _detailInstanceId = null;
    // Pin diagnostics to their origin. A later host snapshot may switch the
    // active instance while the user is reading or confirming a log action.
    final active = activeInstance?.id;
    _settingsSubpage = (
      page: subpageKey,
      instanceId:
          instanceId ??
          (subpageKey == 'guest_features' && active != snapshot?.activeInstanceId
              ? null
              : active),
    );
    notifyListeners();
  }

  void closeSettingsSubpage() {
    if (_settingsSubpage != null) {
      if (settingsSubpage == 'editor_services' || settingsSubpage == 'guest_features') {
        unawaited(tasks.refresh());
      }
      _settingsSubpage = null;
      notifyListeners();
    }
  }

  // --- Stage 2C queries & mutations ---

  AppSettingsData? get appSettings => _repository.appSettings;

  DashboardLayoutConfig _dashboardLayout =
      const DashboardLayoutConfig.defaults();
  DashboardLayoutConfig get dashboardLayout => _dashboardLayout;

  Future<AppSettingsData> getAppSettings() => _repository.getAppSettings();

  Future<AppSettingsData> updateAppSettings(AppSettingsData settings) =>
      _repository.updateAppSettings(settings);

  Future<AppSettingsData> restoreDashboardLayout() async {
    final base = await _repository.getAppSettings();
    final normalized = DashboardLayoutConfig.fromSettings(base);
    return _repository.updateAppSettings(
      copyAppSettings(
        base,
        dashboardCardOrder: normalized.order,
        dashboardHiddenCards: const <String>[],
      ),
    );
  }

  Future<GuestFeaturesSnapshotData> getGuestFeatures(String? instanceId) =>
      _repository.getGuestFeatures(instanceId);

  Future<DockerEngineSnapshot> dockerEngine(
    String instanceId,
    DockerEngineAction action,
    String? sessionGeneration,
  ) => _repository.dockerEngine(instanceId, action, sessionGeneration);

  Future<List<CompatSectionData>> getCompatExplanations() =>
      _repository.getCompatExplanations();

  Future<AppAboutInfoData> getAppAboutInfo() => _repository.getAppAboutInfo();

  Future<LogSnapshotData> readLogs(String kind, String? instanceId) =>
      _repository.readLogs(kind, instanceId);

  Future<CommandResult> clearLogs(String kind, String? instanceId) =>
      _repository.clearLogs(kind, instanceId);

  Future<CommandResult> exportLogs(String kind, String? instanceId) =>
      _repository.exportLogs(kind, instanceId);

  Future<ServerPowerStatusData> getServerPowerStatus() =>
      _repository.getServerPowerStatus();

  Future<CommandResult> openBatteryOptimizationSettings() =>
      _repository.openBatteryOptimizationSettings();

  Future<WatchdogStatusData> getWatchdogStatus(String instanceId) =>
      _repository.getWatchdogStatus(instanceId);

  Future<CommandResult> setInstanceBootAutoStart(
    String instanceId,
    bool enabled,
  ) => _repository.setInstanceBootAutoStart(instanceId, enabled);

  Future<CommandResult> setInstanceCrashWatchdog(
    String instanceId,
    bool enabled,
  ) => _repository.setInstanceCrashWatchdog(instanceId, enabled);

  void openWizard({String? distroId}) {
    _settingsSubpage = null;
    _detailSheetOpen = false;
    _themeStudioOpen = false;
    _detailInstanceId = null;
    _wizardInitialDistroId = distroId;
    _wizardOpen = true;
    notifyListeners();
  }

  void closeWizard() {
    if (_wizardOpen) {
      _wizardOpen = false;
      notifyListeners();
    }
  }

  Future<List<DistroCatalogEntryData>> listDistroCatalog() =>
      _repository.listDistroCatalog();

  Future<CreateInstanceResultData> openNativeInstaller(String distroId) =>
      tasks.observeInstall(distroId, () => _repository.openNativeInstaller(distroId));

  BackupTransfers get backups => _repository.backups;
  Future<CommandResult> importInstanceArchive({Object? owner}) =>
      _repository.importInstanceArchive(owner: owner);

  Future<CreateInstanceResultData> createInstance(
    CreateInstanceRequestData request,
  ) => _repository.createInstance(request);

  void openInstanceDetail(String instanceId, {bool services = false}) {
    _detailSheetOpen = false;
    _settingsSubpage = null;
    _themeStudioOpen = false;
    _record(instanceId, notify: false);
    _openOnServices = services;
    _detailInstanceId = instanceId;
    notifyListeners();
  }

  void closeInstanceDetail() {
    if (_detailInstanceId != null) {
      _detailInstanceId = null;
      notifyListeners();
    }
  }

  // --- Stage 2A mutations & queries ---

  Future<InstanceDetailData?> getInstanceDetail(String instanceId) =>
      _repository.getInstanceDetail(instanceId);

  Future<CommandResult> startInstanceById(String instanceId) =>
      _used(instanceId, _repository.startInstance(instanceId));

  Future<CommandResult> stopInstanceById(
    String instanceId, {
    bool force = false,
  }) => _repository.stopInstance(instanceId, force: force);

  Future<CommandResult> openTerminalById(String instanceId) =>
      _used(instanceId, _repository.openTerminal(instanceId));

  Future<CommandResult> openDesktopById(String instanceId) =>
      _used(instanceId, _repository.openDesktop(instanceId));

  Future<CommandResult> restartInstanceById(String instanceId) =>
      _used(instanceId, _repository.restartInstance(instanceId));

  Future<CommandResult> cloneInstanceById(String instanceId) =>
      _repository.cloneInstance(instanceId);

  Future<CommandResult> resetInstanceStateById(String instanceId) =>
      _repository.resetInstanceState(instanceId);

  Future<CommandResult> deleteInstanceById(
    String instanceId, {
    required String confirmPhrase,
  }) async {
    final res = await _repository.deleteInstance(
      instanceId,
      confirmPhrase: confirmPhrase,
    );
    if (res.status == CommandStatus.completed &&
        _detailInstanceId == instanceId) {
      _detailInstanceId = null;
      notifyListeners();
    }
    return res;
  }

  Future<CommandResult> updateInstanceHardware({
    required String instanceId,
    required int cpuCores,
    required int ramMb,
    required int diskGb,
    required bool gpuAccelerationEnabled,
  }) => _repository.updateInstanceHardware(
    instanceId: instanceId,
    cpuCores: cpuCores,
    ramMb: ramMb,
    diskGb: diskGb,
    gpuAccelerationEnabled: gpuAccelerationEnabled,
  );

  Future<CommandResult> exportInstanceBackup(
    String instanceId, {
    Object? owner,
  }) => _repository.exportInstanceBackup(instanceId, owner: owner);

  Future<CommandResult> openLocalEditor(String instanceId) =>
      _repository.openLocalEditor(instanceId);

  Future<HostHardwareInfoData> getHostHardwareInfo() =>
      _repository.getHostHardwareInfo();

  Future<List<SshProfileData>> listSshProfiles(String? instanceId) =>
      _repository.listSshProfiles(instanceId);

  Future<CommandResult> saveSshProfile(SshProfileData profile) =>
      _repository.saveSshProfile(profile);

  Future<CommandResult> deleteSshProfile(String profileId) =>
      _repository.deleteSshProfile(profileId);

  Future<List<PortForwardRuleData>> listPortForwards(String instanceId) =>
      _repository.listPortForwards(instanceId);

  Future<CommandResult> addPortForward({
    required String instanceId,
    String? ruleId,
    required PortProtocolValue protocol,
    required int hostPort,
    required int guestPort,
    required String description,
    String bindAddress = '127.0.0.1',
    bool allowLanExposure = false,
  }) => _repository.addPortForward(
    instanceId: instanceId,
    ruleId: ruleId,
    protocol: protocol,
    hostPort: hostPort,
    guestPort: guestPort,
    description: description,
    bindAddress: bindAddress,
    allowLanExposure: allowLanExposure,
  );

  Future<CommandResult> togglePortForward(
    String instanceId,
    String ruleId,
    bool enabled,
  ) => _repository.togglePortForward(instanceId, ruleId, enabled);

  Future<CommandResult> deletePortForward(String instanceId, String ruleId) =>
      _repository.deletePortForward(instanceId, ruleId);

  void setBackdropMode(OpticalBackdropMode mode) {
    if (_backdropOverride != mode) {
      _backdropOverride = mode;
      notifyListeners();
    }
  }

  void setWallpaperBlurSigma(double sigma) {
    final clamped = sigma.clamp(0.0, 20.0);
    if ((_wallpaperBlurSigma - clamped).abs() > 0.05) {
      _wallpaperBlurSigma = clamped;
      notifyListeners();
    }
  }

  void setGpuRefractionEnabled(bool enabled) {
    if (_gpuRefractionEnabled != enabled) {
      _gpuRefractionEnabled = enabled;
      notifyListeners();
    }
  }

  void setElasticMotionEnabled(bool enabled) {
    if (_elasticMotionEnabled != enabled) {
      _elasticMotionEnabled = enabled;
      notifyListeners();
    }
  }

  // --- Theme & Material Studio mutations (backed by Android ThemeStore) ---

  Future<void> setThemeId(String themeId) => _repository.setThemeId(themeId);

  Future<void> setThemeMode(ThemeModeValue mode) =>
      _repository.setThemeMode(mode);

  Future<void> setGlassMode(GlassModeValue mode) =>
      _repository.setGlassMode(mode);

  Future<void> setPureBlack(bool enabled) => _repository.setPureBlack(enabled);

  Future<void> setCustomAccent(int? argb) => _repository.setCustomAccent(argb);

  Future<bool> setTerminalCustomForeground(int? argb) =>
      _repository.setTerminalCustomForeground(argb);

  Future<bool> setTerminalPromptAccent(int? argb) =>
      _repository.setTerminalPromptAccent(argb);

  Future<bool> setTelemetryGlow(int? argb) =>
      _repository.setTelemetryGlow(argb);

  Future<void> setSurfaceOpacityPercent(int percent) =>
      _repository.setSurfaceOpacityPercent(percent);

  Future<void> setCornerRadiusDp(int dp) => _repository.setCornerRadiusDp(dp);

  Future<void> setFontChoice(String choice) =>
      _repository.setFontChoice(choice);

  Future<void> setTerminalScrimAlpha(int alpha) =>
      _repository.setTerminalScrimAlpha(alpha);

  Future<void> setCursorBlink(bool enabled) =>
      _repository.setCursorBlink(enabled);

  Future<void> saveCustomSlot(
    CustomThemeSlotData slot, {
    bool applyImmediately = true,
  }) => _repository.saveCustomSlot(slot, applyImmediately: applyImmediately);

  Future<void> clearCustomSlot(int slotIndex) =>
      _repository.clearCustomSlot(slotIndex);

  Future<CommandResult> pickBackgroundWallpaper() =>
      _repository.pickBackgroundWallpaper();

  Future<void> clearBackgroundWallpaper() =>
      _repository.clearBackgroundWallpaper();

  Future<ThemeExportResult> exportThemeJson() => _repository.exportThemeJson();

  Future<ThemeImportResult> importThemeJson(String jsonPayload) =>
      _repository.importThemeJson(jsonPayload);

  WorkspaceSnapshot? _previous;
  AppSettingsData? _lastAppSettings;
  (bool, bool, String?, CommandFeedback, int)? _lastStatus;

  void _onRepositoryChanged() {
    final previous = _previous;
    final next = snapshot;
    final nextSettings = _repository.appSettings;
    final nextLayout = DashboardLayoutConfig.fromSettings(nextSettings);
    final status = (
      loading,
      bridgeDisconnected,
      connectionError,
      commandFeedback,
      _repository.feedbackRevision,
    );
    final statusChanged = _lastStatus != status;
    final themeChanged = previous?.theme != next?.theme;
    final settingsChanged = _lastAppSettings != nextSettings;
    final layoutChanged = _dashboardLayout != nextLayout;
    _previous = next;
    if (_detailSheetOpen && sheetInstance == null) {
      _detailSheetOpen = false;
    }
    _lastAppSettings = nextSettings;
    _dashboardLayout = nextLayout;
    _lastStatus = status;
    if (next != null && !bridgeDisconnected) {
      if (previous == null ||
          previous.activeInstanceId != next.activeInstanceId ||
          !listEquals(previous.instances, next.instances)) {
        unawaited(tasks.refresh());
      } else if (previous.telemetry != next.telemetry) {
        unawaited(tasks.sample(next.instances));
      }
    }
    if (themeChanged) {
      _theme = next == null
          ? OpticalThemeData.darkDefault()
          : OpticalThemeData.fromTokens(next.theme);
    }
    if (previous?.telemetry != next?.telemetry) {
      history.record(next?.telemetry);
      _telemetry.value = next?.telemetry;
    }

    // A host sample gets a new version even if only the counters changed.
    // Keep the latest snapshot for commands, but refresh just the meters.
    if (!statusChanged &&
        !themeChanged &&
        !settingsChanged &&
        !layoutChanged &&
        previous != null &&
        next != null &&
        previous.activeInstanceId == next.activeInstanceId &&
        previous.capabilities == next.capabilities &&
        previous.lastError == next.lastError &&
        previous.pendingCommand == next.pendingCommand &&
        previous.recommendationLabel == next.recommendationLabel &&
        previous.recommendationDetail == next.recommendationDetail &&
        listEquals(previous.instances, next.instances)) {
      return;
    }
    notifyListeners();
  }

  @override
  void dispose() {
    _disposed = true;
    _repository.removeListener(_onRepositoryChanged);
    backups.removeListener(notifyListeners);
    tasks.dispose();
    _telemetry.dispose();
    super.dispose();
  }
}

String instanceStatusLabel(InstanceStatus status) => switch (status) {
  InstanceStatus.preparing => '准备中',
  InstanceStatus.running => '运行中',
  InstanceStatus.stopping => '正在停止',
  InstanceStatus.stopped => '已停止',
  InstanceStatus.suspended => '已挂起',
  InstanceStatus.disconnected => '会话断开',
  InstanceStatus.error => '异常需检查',
  InstanceStatus.unavailable => '当前不可用',
};

String instanceStatusGlyph(InstanceStatus status) => switch (status) {
  InstanceStatus.running => '●',
  InstanceStatus.preparing || InstanceStatus.stopping => '◷',
  InstanceStatus.stopped => '○',
  InstanceStatus.suspended => 'Ⅱ',
  InstanceStatus.disconnected || InstanceStatus.error => '!',
  InstanceStatus.unavailable => '⊘',
};
