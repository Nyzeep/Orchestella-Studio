import 'package:flutter/foundation.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import '../../../data/repositories/workspace_repository.dart';
import '../../core/glass/optical_glass_tier.dart';
import '../../core/theme/optical_tokens.dart';

/// Presentation state and intent dispatcher for the Precision Optical Workbench.
class WorkstationViewModel extends ChangeNotifier {
  WorkstationViewModel({required WorkspaceRepository repository})
    : _repository = repository {
    _repository.addListener(_onRepositoryChanged);
  }

  final WorkspaceRepository _repository;

  bool _detailSheetOpen = false;
  bool get detailSheetOpen => _detailSheetOpen;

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

  bool get reduceMotion => snapshot?.capabilities.reduceMotion ?? false;
  bool get reduceTransparency =>
      snapshot?.capabilities.reduceTransparency ?? false;
  bool get highContrast => snapshot?.capabilities.highContrast ?? false;
  bool get lowRamDevice => snapshot?.capabilities.lowRamDevice ?? false;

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

  void setLocalGlassTierOverride(OpticalGlassTier? tier) {
    if (_localGlassTierOverride != tier) {
      _localGlassTierOverride = tier;
      notifyListeners();
    }
  }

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
