import 'package:flutter/foundation.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../../data/repositories/workspace_repository.dart';
import '../../core/backdrop/optical_dot_matrix_backdrop.dart';
import '../../core/glass/optical_glass_frame_gate.dart';
import '../../core/glass/optical_glass_tier.dart';
import '../../core/theme/optical_tokens.dart';

/// Presentation state and intent dispatcher for the Precision Optical Workbench.
class WorkstationViewModel extends ChangeNotifier {
  WorkstationViewModel({
    required WorkspaceRepository repository,
    GlassDeviceCapPersistence? glassCapPersistence,
  }) : _repository = repository,
       _glassCapPersistence =
           glassCapPersistence ?? InMemoryGlassDeviceCapPersistence() {
    _repository.addListener(_onRepositoryChanged);
  }

  final WorkspaceRepository _repository;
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

  bool _themeStudioOpen = false;
  bool get themeStudioOpen => _themeStudioOpen;

  String _activeTab = 'workstation';
  String get activeTab => _activeTab;

  String? _detailInstanceId;
  String? get detailInstanceId => _detailInstanceId;

  bool _wizardOpen = false;
  bool get wizardOpen => _wizardOpen;

  String? _wizardInitialDistroId;
  String? get wizardInitialDistroId => _wizardInitialDistroId;

  String? _settingsSubpage;
  String? get settingsSubpage => _settingsSubpage;

  bool get hasOpenSubpage =>
      _themeStudioOpen ||
      _detailInstanceId != null ||
      _wizardOpen ||
      _settingsSubpage != null;

  OpticalBackdropMode? _backdropOverride;
  OpticalBackdropMode get backdropMode =>
      _backdropOverride ??
      (opticalTheme.hasWallpaper
          ? OpticalBackdropMode.wallpaper
          : OpticalBackdropMode.tonal);

  double _wallpaperBlurSigma = 0.0;
  double get wallpaperBlurSigma => _wallpaperBlurSigma;

  bool _gpuRefractionEnabled = true;
  bool get gpuRefractionEnabled => _gpuRefractionEnabled;

  bool _elasticMotionEnabled = true;
  bool get elasticMotionEnabled => _elasticMotionEnabled;

  OpticalGlassTier? _localGlassTierOverride;
  OpticalGlassTier? get localGlassTierOverride => _localGlassTierOverride;

  WorkspaceSnapshot? get snapshot => _repository.snapshot;
  bool get loading => _repository.loading;
  bool get bridgeDisconnected => _repository.bridgeDisconnected;
  String? get connectionError => _repository.connectionError;
  CommandFeedback get commandFeedback => _repository.commandFeedback;

  OpticalThemeData get opticalTheme {
    final tokens = snapshot?.theme;
    if (tokens == null) return OpticalThemeData.darkDefault();
    return OpticalThemeData.fromTokens(tokens);
  }

  OpticalGlassTier get requestedGlassTier {
    if (_localGlassTierOverride != null) return _localGlassTierOverride!;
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
    return snap.instances.first;
  }

  List<InstanceSummary> get secondaryInstances {
    final snap = snapshot;
    if (snap == null) return const [];
    final activeId = activeInstance?.id;
    return snap.instances.where((item) => item.id != activeId).toList();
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

  Future<void> initialize() => _repository.initialize();

  Future<void> refresh() => _repository.refresh();

  Future<CommandResult> selectInstance(String instanceId) =>
      _repository.selectActiveInstance(instanceId);

  Future<CommandResult> triggerPrimaryAction() async {
    final instance = activeInstance;
    if (instance == null) {
      return _repository.openLegacyRoute('distros');
    }
    if (instance.status == InstanceStatus.running && instance.canOpenTerminal) {
      return _repository.openTerminal(instance.id);
    }
    if (instance.canLaunch &&
        (instance.status == InstanceStatus.stopped ||
            instance.status == InstanceStatus.suspended)) {
      return _repository.startInstance(instance.id);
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
    return _repository.openDesktop(instance.id);
  }

  Future<CommandResult> openLegacyRoute(String routeKey) =>
      _repository.openLegacyRoute(routeKey);

  void openDetailSheet() {
    if (!_detailSheetOpen) {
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
    _detailSheetOpen = !_detailSheetOpen;
    notifyListeners();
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

  void selectTab(String tabKey) {
    if (_activeTab != tabKey ||
        _detailInstanceId != null ||
        _themeStudioOpen ||
        _wizardOpen ||
        _settingsSubpage != null) {
      _activeTab = tabKey;
      _detailInstanceId = null;
      _themeStudioOpen = false;
      _wizardOpen = false;
      _settingsSubpage = null;
      _detailSheetOpen = false;
      notifyListeners();
    }
  }

  void openSettingsSubpage(String subpageKey) {
    _detailSheetOpen = false;
    _themeStudioOpen = false;
    _wizardOpen = false;
    _detailInstanceId = null;
    _settingsSubpage = subpageKey;
    notifyListeners();
  }

  void closeSettingsSubpage() {
    if (_settingsSubpage != null) {
      _settingsSubpage = null;
      notifyListeners();
    }
  }

  // --- Stage 2C queries & mutations ---

  Future<AppSettingsData> getAppSettings() => _repository.getAppSettings();

  Future<AppSettingsData> updateAppSettings(AppSettingsData settings) =>
      _repository.updateAppSettings(settings);

  Future<CommandResult> setFlutterShellEnabled(bool enabled) =>
      _repository.setFlutterShellEnabled(enabled);

  Future<GuestFeaturesSnapshotData> getGuestFeatures(String? instanceId) =>
      _repository.getGuestFeatures(instanceId);

  Future<List<CompatSectionData>> getCompatExplanations() =>
      _repository.getCompatExplanations();

  Future<AppAboutInfoData> getAppAboutInfo() => _repository.getAppAboutInfo();

  Future<LogSnapshotData> readLogs(String kind, String? instanceId) =>
      _repository.readLogs(kind, instanceId);

  Future<CommandResult> clearLogs(String kind, String? instanceId) =>
      _repository.clearLogs(kind, instanceId);

  Future<CommandResult> exportLogs(String kind, String? instanceId) =>
      _repository.exportLogs(kind, instanceId);

  void openWizard({String? distroId}) {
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
      _repository.openNativeInstaller(distroId);

  Future<CommandResult> importInstanceArchive() =>
      _repository.importInstanceArchive();

  Future<CreateInstanceResultData> createInstance(
    CreateInstanceRequestData request,
  ) => _repository.createInstance(request);

  void openInstanceDetail(String instanceId) {
    _detailSheetOpen = false;
    _themeStudioOpen = false;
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
      _repository.startInstance(instanceId);

  Future<CommandResult> stopInstanceById(
    String instanceId, {
    bool force = false,
  }) => _repository.stopInstance(instanceId, force: force);

  Future<CommandResult> openTerminalById(String instanceId) =>
      _repository.openTerminal(instanceId);

  Future<CommandResult> openDesktopById(String instanceId) =>
      _repository.openDesktop(instanceId);

  Future<CommandResult> restartInstanceById(String instanceId) =>
      _repository.restartInstance(instanceId);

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

  Future<CommandResult> exportInstanceBackup(String instanceId) =>
      _repository.exportInstanceBackup(instanceId);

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
    required PortProtocolValue protocol,
    required int hostPort,
    required int guestPort,
    required String description,
  }) => _repository.addPortForward(
    instanceId: instanceId,
    protocol: protocol,
    hostPort: hostPort,
    guestPort: guestPort,
    description: description,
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

  void setLocalGlassTierOverride(OpticalGlassTier? tier) {
    if (_localGlassTierOverride != tier) {
      _localGlassTierOverride = tier;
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

  void _onRepositoryChanged() {
    notifyListeners();
  }

  @override
  void dispose() {
    _repository.removeListener(_onRepositoryChanged);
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
