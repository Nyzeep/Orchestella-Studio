import 'dart:async';

import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/data/services/workspace_bridge_service.dart';

class FakeWorkspaceBridgeService implements WorkspaceBridgeService {
  FakeWorkspaceBridgeService({WorkspaceSnapshot? initialSnapshot})
    : _snapshot = initialSnapshot ?? buildSampleSnapshot();

  WorkspaceSnapshot _snapshot;
  void Function(WorkspaceSnapshot snapshot)? _onSnapshot;
  void Function(CommandResult result)? _onCommandEvent;

  bool failNextSnapshot = false;
  Completer<CommandResult>? startCompleter;
  CommandResult? nextStartResult;
  CommandResult? nextTerminalResult;
  CommandResult? nextDesktopResult;

  final List<String> openTerminalCalls = <String>[];
  final List<String> openDesktopCalls = <String>[];
  final List<String> startInstanceCalls = <String>[];
  final List<String> stopInstanceCalls = <String>[];
  final List<String> selectInstanceCalls = <String>[];
  final List<String> legacyRouteCalls = <String>[];

  WorkspaceSnapshot get currentSnapshot => _snapshot;

  void pushHostSnapshot(WorkspaceSnapshot next) {
    _snapshot = next;
    _onSnapshot?.call(next);
  }

  void pushCommandEvent(CommandResult result) {
    _onCommandEvent?.call(result);
  }

  @override
  void attachCallbacks({
    required void Function(WorkspaceSnapshot snapshot) onSnapshot,
    required void Function(CommandResult result) onCommandEvent,
  }) {
    _onSnapshot = onSnapshot;
    _onCommandEvent = onCommandEvent;
  }

  @override
  void detachCallbacks() {
    _onSnapshot = null;
    _onCommandEvent = null;
  }

  @override
  Future<WorkspaceSnapshot> getWorkspaceSnapshot() async {
    if (failNextSnapshot) {
      failNextSnapshot = false;
      throw StateError('simulated_host_disconnect');
    }
    return _snapshot;
  }

  @override
  Future<WorkspaceSnapshot> refreshWorkspace() => getWorkspaceSnapshot();

  @override
  Future<CommandResult> selectActiveInstance(String instanceId) async {
    selectInstanceCalls.add(instanceId);
    final exists = _snapshot.instances.any((e) => e.id == instanceId);
    if (!exists) {
      return CommandResult(
        requestId: 'select:$instanceId',
        status: CommandStatus.rejected,
        resultingVersion: _snapshot.version,
        errorCode: 'INSTANCE_NOT_FOUND',
        message: '未找到实例 $instanceId',
        retryable: false,
      );
    }
    _snapshot = copySnapshot(_snapshot, activeInstanceId: instanceId);
    return CommandResult(
      requestId: 'select:$instanceId',
      status: CommandStatus.completed,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: '已切换当前实例',
    );
  }

  @override
  Future<CommandResult> startInstance(CommandRequest request) async {
    startInstanceCalls.add(request.instanceId);
    if (startCompleter != null) {
      return startCompleter!.future;
    }
    if (nextStartResult != null) {
      return nextStartResult!;
    }
    // Honest behavior: accepted means preparing, NEVER immediately running!
    _snapshot = copySnapshot(
      _snapshot,
      instances: _snapshot.instances.map((item) {
        if (item.id != request.instanceId) return item;
        return InstanceSummary(
          id: item.id,
          name: item.name,
          hostname: item.hostname,
          distroId: item.distroId,
          status: InstanceStatus.preparing,
          engineId: item.engineId,
          engineLabel: item.engineLabel,
          cpuCores: item.cpuCores,
          ramMb: item.ramMb,
          diskGb: item.diskGb,
          canOpenTerminal: false,
          canOpenDesktop: false,
          canLaunch: false,
          canStop: true,
          statusDetail: '宿主正在引导内核与根文件系统…',
        );
      }).toList(),
    );
    return CommandResult(
      requestId: request.requestId,
      status: CommandStatus.accepted,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: '启动请求已受理',
    );
  }

  @override
  Future<CommandResult> stopInstance(CommandRequest request) async {
    stopInstanceCalls.add(request.instanceId);
    _snapshot = copySnapshot(
      _snapshot,
      instances: _snapshot.instances.map((item) {
        if (item.id != request.instanceId) return item;
        return InstanceSummary(
          id: item.id,
          name: item.name,
          hostname: item.hostname,
          distroId: item.distroId,
          status: InstanceStatus.stopped,
          engineId: item.engineId,
          engineLabel: item.engineLabel,
          cpuCores: item.cpuCores,
          ramMb: item.ramMb,
          diskGb: item.diskGb,
          canOpenTerminal: false,
          canOpenDesktop: false,
          canLaunch: true,
          canStop: false,
        );
      }).toList(),
    );
    return CommandResult(
      requestId: request.requestId,
      status: CommandStatus.completed,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: '实例已停止',
    );
  }

  @override
  Future<CommandResult> openTerminal(CommandRequest request) async {
    openTerminalCalls.add(request.instanceId);
    return nextTerminalResult ??
        CommandResult(
          requestId: request.requestId,
          status: CommandStatus.completed,
          resultingVersion: _snapshot.version,
          retryable: false,
          message: '已打开原生终端',
        );
  }

  @override
  Future<CommandResult> openDesktop(CommandRequest request) async {
    openDesktopCalls.add(request.instanceId);
    return nextDesktopResult ??
        CommandResult(
          requestId: request.requestId,
          status: CommandStatus.rejected,
          resultingVersion: _snapshot.version,
          errorCode: 'DESKTOP_GATE_CLOSED',
          message: '图形桌面公开入口尚未启用',
          retryable: false,
        );
  }

  @override
  Future<CommandResult> openLegacyRoute(String routeKey) async {
    legacyRouteCalls.add(routeKey);
    return CommandResult(
      requestId: 'route:$routeKey',
      status: CommandStatus.completed,
      resultingVersion: _snapshot.version,
      retryable: false,
    );
  }

  @override
  Future<WorkspaceSnapshot> setThemeMode(ThemeModeValue mode) async {
    final isDark = mode != ThemeModeValue.light;
    _snapshot = copySnapshot(
      _snapshot,
      theme: buildThemeTokens(
        isDark: isDark,
        pureBlack: isDark && _snapshot.theme.pureBlack,
        glassTier: _snapshot.theme.glassTier,
      ),
    );
    return _snapshot;
  }

  @override
  Future<WorkspaceSnapshot> setGlassMode(GlassModeValue mode) async {
    final tier = switch (mode) {
      GlassModeValue.off => GlassTierValue.solid,
      GlassModeValue.auto => GlassTierValue.light,
      GlassModeValue.always => GlassTierValue.full,
    };
    _snapshot = copySnapshot(
      _snapshot,
      theme: buildThemeTokens(
        isDark: _snapshot.theme.isDark,
        pureBlack: _snapshot.theme.pureBlack,
        glassTier: tier,
        glassMode: mode,
      ),
    );
    return _snapshot;
  }

  @override
  Future<WorkspaceSnapshot> setPureBlack(bool enabled) async {
    _snapshot = copySnapshot(
      _snapshot,
      theme: buildThemeTokens(
        isDark: _snapshot.theme.isDark,
        pureBlack: enabled,
        glassTier: _snapshot.theme.glassTier,
      ),
    );
    return _snapshot;
  }

  @override
  Future<ThemeExportResult> exportThemeJson() async => ThemeExportResult(
    schemaVersion: 1,
    jsonPayload: '{"schemaVersion":1,"theme_id":"${_snapshot.theme.themeId}"}',
  );

  @override
  Future<ThemeImportResult> importThemeJson(String jsonPayload) async {
    if (!jsonPayload.contains('"schemaVersion"')) {
      return ThemeImportResult(
        applied: false,
        restoredKeyCount: 0,
        errorCode: 'INVALID_SCHEMA',
        message: '缺少 schemaVersion',
      );
    }
    return ThemeImportResult(applied: true, restoredKeyCount: 12);
  }
}

WorkspaceSnapshot copySnapshot(
  WorkspaceSnapshot source, {
  int? version,
  String? activeInstanceId,
  List<InstanceSummary>? instances,
  TelemetrySnapshot? telemetry,
  ThemeTokens? theme,
  HostCapabilities? capabilities,
  BridgeError? lastError,
}) {
  return WorkspaceSnapshot(
    version: version ?? (source.version + 1),
    activeInstanceId: activeInstanceId ?? source.activeInstanceId,
    instances: instances ?? source.instances,
    telemetry: telemetry ?? source.telemetry,
    theme: theme ?? source.theme,
    capabilities: capabilities ?? source.capabilities,
    lastError: lastError,
    recommendationLabel: source.recommendationLabel,
    recommendationDetail: source.recommendationDetail,
  );
}

ThemeTokens buildThemeTokens({
  bool isDark = true,
  bool pureBlack = false,
  GlassTierValue glassTier = GlassTierValue.full,
  GlassModeValue glassMode = GlassModeValue.always,
}) {
  return ThemeTokens(
    themeId: pureBlack
        ? 'optical-oled'
        : isDark
        ? 'optical-slate-dark'
        : 'optical-porcelain-light',
    mode: isDark ? ThemeModeValue.dark : ThemeModeValue.light,
    isDark: isDark,
    pureBlack: pureBlack,
    glassMode: glassMode,
    glassTier: glassTier,
    navStyle: 'floating',
    fontChoice: 'system',
    surfaceOpacityPercent: 92,
    cornerRadiusDp: 18,
    textScaleMode: 'follow_system',
    textScalePercent: 100,
    backgroundArgb: pureBlack
        ? 0xFF000000
        : isDark
        ? 0xFF0B0F15
        : 0xFFEEF2F7,
    surfaceArgb: pureBlack
        ? 0xFF0B0D11
        : isDark
        ? 0xFF131A24
        : 0xFFFFFFFF,
    surfaceRaisedArgb: pureBlack
        ? 0xFF141820
        : isDark
        ? 0xFF1B2432
        : 0xFFF4F7FB,
    primaryArgb: isDark ? 0xFF38BDF8 : 0xFF0369A1,
    accentArgb: isDark ? 0xFF22D3EE : 0xFF0284C7,
    textArgb: isDark ? 0xFFF1F5F9 : 0xFF0F172A,
    textDimArgb: isDark ? 0xFF94A3B8 : 0xFF475569,
    terminalBgArgb: isDark ? 0xFF0A0D12 : 0xFF0F172A,
    terminalFgArgb: 0xFFE2E8F0,
  );
}

WorkspaceSnapshot buildSampleSnapshot({
  int version = 1,
  String activeInstanceId = 'inst-ubuntu',
  InstanceStatus primaryStatus = InstanceStatus.running,
  bool telemetryKnown = true,
  bool isDark = true,
  bool pureBlack = false,
  GlassTierValue glassTier = GlassTierValue.full,
  bool reduceMotion = false,
  bool reduceTransparency = false,
  bool highContrast = false,
  bool lowRamDevice = false,
  BridgeError? lastError,
}) {
  return WorkspaceSnapshot(
    version: version,
    activeInstanceId: activeInstanceId,
    instances: [
      InstanceSummary(
        id: 'inst-ubuntu',
        name: 'Ubuntu 24.04 LTS',
        hostname: 'ubuntu-dev',
        distroId: 'ubuntu',
        status: primaryStatus,
        engineId: 'uml',
        engineLabel: 'UML · arm64',
        cpuCores: 4,
        ramMb: 4096,
        diskGb: 16,
        canOpenTerminal: primaryStatus == InstanceStatus.running,
        canOpenDesktop: false,
        canLaunch:
            primaryStatus == InstanceStatus.stopped ||
            primaryStatus == InstanceStatus.suspended,
        canStop:
            primaryStatus == InstanceStatus.running ||
            primaryStatus == InstanceStatus.preparing,
        statusDetail: primaryStatus == InstanceStatus.disconnected
            ? '终端控制通道已断开，请检查实例进程'
            : primaryStatus == InstanceStatus.error
            ? '内核引导异常，退出码 137'
            : null,
      ),
      InstanceSummary(
        id: 'inst-debian',
        name: 'Debian 12 Bookworm',
        hostname: 'debian-lab',
        distroId: 'debian',
        status: InstanceStatus.stopped,
        engineId: 'qemu',
        engineLabel: 'QEMU · arm64',
        cpuCores: 2,
        ramMb: 2048,
        diskGb: 12,
        canOpenTerminal: false,
        canOpenDesktop: false,
        canLaunch: true,
        canStop: false,
      ),
      InstanceSummary(
        id: 'inst-alpine',
        name: 'Alpine 3.20 Minimal',
        hostname: 'alpine-ci',
        distroId: 'alpine',
        status: InstanceStatus.disconnected,
        engineId: 'uml',
        engineLabel: 'UML · fast',
        cpuCores: 2,
        ramMb: 1024,
        diskGb: 4,
        canOpenTerminal: false,
        canOpenDesktop: false,
        canLaunch: false,
        canStop: true,
        statusDetail: '上次会话未正常退出',
      ),
    ],
    telemetry: TelemetrySnapshot(
      cpuKnown: telemetryKnown,
      cpuHostCores: telemetryKnown ? 8 : 0,
      cpuAllocatedCores: telemetryKnown ? 4 : 0,
      cpuFraction: telemetryKnown ? 0.5 : null,
      ramKnown: telemetryKnown,
      ramUsedBytes: telemetryKnown ? 5 * 1024 * 1024 * 1024 : 0,
      ramTotalBytes: telemetryKnown ? 8 * 1024 * 1024 * 1024 : 0,
      ramFraction: telemetryKnown ? 0.625 : null,
      storageKnown: telemetryKnown,
      storageUsedBytes: telemetryKnown ? 48 * 1024 * 1024 * 1024 : 0,
      storageTotalBytes: telemetryKnown ? 128 * 1024 * 1024 * 1024 : 0,
      storageFraction: telemetryKnown ? 0.375 : null,
      sampledAtEpochMs: 1733798400000,
    ),
    theme: buildThemeTokens(
      isDark: isDark,
      pureBlack: pureBlack,
      glassTier: glassTier,
    ),
    capabilities: HostCapabilities(
      supportsDesktopPublicEntry: false,
      reduceMotion: reduceMotion,
      reduceTransparency: reduceTransparency,
      highContrast: highContrast,
      lowRamDevice: lowRamDevice,
      legacyComposeShellAvailable: true,
    ),
    lastError: lastError,
    recommendationLabel: '当前设备推荐 · UML 快速档',
    recommendationDetail: '支持 4 KB 宿主内核直启，离线根盘可复用本地资产库。',
  );
}
