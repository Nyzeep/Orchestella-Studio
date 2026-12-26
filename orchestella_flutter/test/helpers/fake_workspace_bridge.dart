import 'dart:async';

import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/data/services/workspace_bridge_service.dart';
import 'package:orchestella_flutter/ui/core/theme/theme_catalog.dart';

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
  final List<String> themeIdCalls = <String>[];
  final List<String> deleteInstanceCalls = <String>[];
  final List<String> cloneInstanceCalls = <String>[];
  final List<String> exportBackupCalls = <String>[];
  final List<String> localEditorCalls = <String>[];
  final List<CreateInstanceRequestData> createInstanceCalls =
      <CreateInstanceRequestData>[];
  int pickWallpaperCalls = 0;
  int pickCustomRootfsCalls = 0;
  final nativeInstallRequests = <(String, String)>[];
  Future<CreateInstanceResultData> Function(String, String)? onNativeInstall;

  @override
  Future<CreateInstanceResultData> openNativeInstaller(
    String requestId,
    String distroId,
  ) async {
    nativeInstallRequests.add((requestId, distroId));
    final handler = onNativeInstall;
    if (handler != null) return handler(requestId, distroId);
    return CreateInstanceResultData(
      requestId: requestId,
      status: CommandStatus.rejected,
      errorCode: 'INSTALL_CANCELLED',
      message: '已退出',
      retryable: true,
    );
  }

  int importArchiveCalls = 0;
  int exportLogsCalls = 0;
  int openBatterySettingsCalls = 0;
  bool failNextCreate = false;

  ServerPowerStatusData serverPowerStatus = ServerPowerStatusData(
    isIgnoringBatteryOptimizations: false,
    wakeLockHeld: true,
    wifiLockHeld: false,
    activeLeaseCount: 1,
    activeLeaseSummary: 'VM_INSTANCE(inst-ubuntu)',
  );

  final Map<String, WatchdogStatusData> watchdogStatuses =
      <String, WatchdogStatusData>{
        'inst-ubuntu': WatchdogStatusData(
          instanceId: 'inst-ubuntu',
          enabled: false,
          bootAutoStart: false,
          state: 'IDLE',
          attemptCount: 0,
          maxAttempts: 3,
        ),
        'inst-debian': WatchdogStatusData(
          instanceId: 'inst-debian',
          enabled: false,
          bootAutoStart: false,
          state: 'IDLE',
          attemptCount: 0,
          maxAttempts: 3,
        ),
      };

  AppSettingsData appSettings = AppSettingsData(
    bootAutoStart: false,
    updateCheckEnabled: true,
    batteryPolicy: 'BALANCED',
    terminalCursorBlink: true,
    terminalKeepScreenOn: false,
    terminalCanvasRenderer: true,
    terminalBellHaptic: true,
    terminalBellFlash: true,
    acceleratorLaneEnabled: false,
    stageTraceDiagnosticsEnabled: false,
    desktopClipboardSync: true,
    umlDisplayShmEnabled: true,
    sectionMotion: 'standard',
    defaultMirror: 'MULTI_TIER',
    dashboardCardOrder: const ['Primary', 'Storage', 'Metrics', 'Recent'],
    dashboardHiddenCards: const <String>[],
    flutterShellEnabled: true,
  );

  List<LogEntryData> guestLogs = <LogEntryData>[
    LogEntryData(
      timestamp: '12-10 05:10:01.102',
      level: 'I',
      message:
          '12-10 05:10:01.102 I/Orchestella: UML fast kernel booted in 1.4s',
    ),
    LogEntryData(
      timestamp: '12-10 05:10:02.418',
      level: 'W',
      message: '12-10 05:10:02.418 W/Bridge: pVM accelerator unavailable; staying on UML fast lane',
    ),
    LogEntryData(
      timestamp: '12-10 05:10:03.900',
      level: 'E',
      message: '12-10 05:10:03.900 E/PortForward: bind 127.0.0.1:80 denied (non-privileged >=1024 required)',
    ),
  ];

  final List<SshProfileData> sshProfiles = <SshProfileData>[
    SshProfileData(
      id: 'ssh-ubuntu-local',
      label: 'Ubuntu 24.04 本机回环',
      host: '127.0.0.1',
      port: 2222,
      username: 'ubuntu',
      authMode: 'PASSWORD',
      instanceId: 'inst-ubuntu',
      cliCommand: 'ssh -p 2222 ubuntu@127.0.0.1',
      uriString: 'ssh://ubuntu@127.0.0.1:2222',
    ),
  ];

  final Map<String, List<PortForwardRuleData>> portForwards =
      <String, List<PortForwardRuleData>>{
        'inst-ubuntu': <PortForwardRuleData>[
          PortForwardRuleData(
            id: 'pf-ssh-2222',
            instanceId: 'inst-ubuntu',
            protocol: PortProtocolValue.tcp,
            hostPort: 2222,
            guestPort: 22,
            description: 'OpenSSH 服务',
            statusLabel: '已在当前会话生效',
            enabled: true,
            canToggle: true,
          ),
          PortForwardRuleData(
            id: 'pf-http-8080',
            instanceId: 'inst-ubuntu',
            protocol: PortProtocolValue.tcp,
            hostPort: 8080,
            guestPort: 80,
            description: '本地 Web 调试',
            statusLabel: '已在当前会话生效',
            enabled: true,
            canToggle: true,
          ),
        ],
        'inst-debian': <PortForwardRuleData>[
          PortForwardRuleData(
            id: 'pf-deb-2223',
            instanceId: 'inst-debian',
            protocol: PortProtocolValue.tcp,
            hostPort: 2223,
            guestPort: 22,
            description: 'Debian SSH',
            statusLabel: '已保存，启动会话后应用',
            enabled: false,
            canToggle: false,
          ),
        ],
      };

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
  Future<WorkspaceSnapshot> setThemeId(String themeId) async {
    themeIdCalls.add(themeId);
    final cur = _snapshot.theme;
    if (themeId.startsWith('custom:')) {
      final slotIdx = int.tryParse(themeId.substring('custom:'.length));
      final slot = (slotIdx != null && slotIdx >= 1 && slotIdx <= 3)
          ? cur.customSlots[slotIdx - 1]
          : null;
      if (slot != null) {
        final ramp = OrchestellaColorMath.resolveOe3Ramp(
          backgroundArgb: slot.backgroundArgb,
          surfaceArgb: slot.surfaceArgb,
          isDark: slot.isDark,
          pureBlack: cur.pureBlack && slot.isDark,
          isCustom: true,
        );
        _snapshot = copySnapshot(
          _snapshot,
          theme: ThemeTokens(
            themeId: themeId,
            mode: slot.isDark ? ThemeModeValue.dark : ThemeModeValue.light,
            isDark: slot.isDark,
            pureBlack: cur.pureBlack && slot.isDark,
            glassMode: cur.glassMode,
            glassTier: cur.glassTier,
            navStyle: cur.navStyle,
            fontChoice: cur.fontChoice,
            surfaceOpacityPercent: cur.surfaceOpacityPercent,
            cornerRadiusDp: cur.cornerRadiusDp,
            textScaleMode: cur.textScaleMode,
            textScalePercent: cur.textScalePercent,
            backgroundArgb: ramp.background,
            surfaceArgb: ramp.surface,
            surfaceRaisedArgb: ramp.surfaceRaised,
            primaryArgb: slot.primaryArgb,
            accentArgb: slot.accentArgb,
            textArgb: slot.textArgb,
            textDimArgb: slot.textDimArgb,
            terminalBgArgb: slot.terminalBgArgb,
            terminalFgArgb: slot.terminalFgArgb,
            telemetryGlowArgb: cur.telemetryGlowArgb,
            customAccentArgb: null,
            customTextArgb: null,
            backgroundUri: cur.backgroundUri,
            backgroundFilePath: cur.backgroundFilePath,
            terminalScrimAlpha: cur.terminalScrimAlpha,
            cursorBlink: cur.cursorBlink,
            customSlots: cur.customSlots,
            ansiColors: OrchestellaThemeCatalog.defaultAnsi(
              isDark: slot.isDark,
            ),
          ),
        );
        return _snapshot;
      }
    }
    final preset = OrchestellaThemeCatalog.resolve(themeId);
    _snapshot = copySnapshot(
      _snapshot,
      theme: buildThemeTokens(
        themeId: preset.id,
        isDark: preset.isDark,
        pureBlack: cur.pureBlack && preset.isDark,
        glassTier: cur.glassTier,
        glassMode: cur.glassMode,
        telemetryGlowArgb: cur.telemetryGlowArgb,
        surfaceOpacityPercent: cur.surfaceOpacityPercent,
        cornerRadiusDp: cur.cornerRadiusDp,
        fontChoice: cur.fontChoice,
        backgroundUri: cur.backgroundUri,
        backgroundFilePath: cur.backgroundFilePath,
        terminalScrimAlpha: cur.terminalScrimAlpha,
        cursorBlink: cur.cursorBlink,
        customSlots: cur.customSlots,
      ),
    );
    return _snapshot;
  }

  @override
  Future<WorkspaceSnapshot> setThemeMode(ThemeModeValue mode) async {
    final cur = _snapshot.theme;
    final isDark = mode != ThemeModeValue.light;
    final resolved = OrchestellaThemeCatalog.resolveForMode(
      cur.themeId,
      isDark: isDark,
    );
    _snapshot = copySnapshot(
      _snapshot,
      theme: buildThemeTokens(
        themeId: resolved.id,
        mode: mode,
        isDark: isDark,
        pureBlack: isDark && cur.pureBlack,
        glassTier: cur.glassTier,
        glassMode: cur.glassMode,
        customAccentArgb: cur.customAccentArgb,
        telemetryGlowArgb: cur.telemetryGlowArgb,
        surfaceOpacityPercent: cur.surfaceOpacityPercent,
        cornerRadiusDp: cur.cornerRadiusDp,
        fontChoice: cur.fontChoice,
        backgroundUri: cur.backgroundUri,
        backgroundFilePath: cur.backgroundFilePath,
        terminalScrimAlpha: cur.terminalScrimAlpha,
        cursorBlink: cur.cursorBlink,
        customSlots: cur.customSlots,
      ),
    );
    return _snapshot;
  }

  @override
  Future<WorkspaceSnapshot> setGlassMode(GlassModeValue mode) async {
    final cur = _snapshot.theme;
    final tier = switch (mode) {
      GlassModeValue.off => GlassTierValue.solid,
      GlassModeValue.auto => GlassTierValue.light,
      GlassModeValue.always => GlassTierValue.full,
    };
    _snapshot = copySnapshot(
      _snapshot,
      theme: _copyTheme(cur, glassMode: mode, glassTier: tier),
    );
    return _snapshot;
  }

  @override
  Future<WorkspaceSnapshot> setPureBlack(bool enabled) async {
    final cur = _snapshot.theme;
    _snapshot = copySnapshot(
      _snapshot,
      theme: buildThemeTokens(
        themeId: cur.themeId,
        mode: cur.mode,
        isDark: cur.isDark,
        pureBlack: cur.isDark && enabled,
        glassTier: cur.glassTier,
        glassMode: cur.glassMode,
        customAccentArgb: cur.customAccentArgb,
        telemetryGlowArgb: cur.telemetryGlowArgb,
        surfaceOpacityPercent: cur.surfaceOpacityPercent,
        cornerRadiusDp: cur.cornerRadiusDp,
        fontChoice: cur.fontChoice,
        backgroundUri: cur.backgroundUri,
        backgroundFilePath: cur.backgroundFilePath,
        terminalScrimAlpha: cur.terminalScrimAlpha,
        cursorBlink: cur.cursorBlink,
        customSlots: cur.customSlots,
      ),
    );
    return _snapshot;
  }

  @override
  Future<WorkspaceSnapshot> setCustomAccent(int? argb) async {
    final cur = _snapshot.theme;
    _snapshot = copySnapshot(
      _snapshot,
      theme: buildThemeTokens(
        themeId: cur.themeId,
        mode: cur.mode,
        isDark: cur.isDark,
        pureBlack: cur.pureBlack,
        glassTier: cur.glassTier,
        glassMode: cur.glassMode,
        customAccentArgb: argb,
        customTextArgb: cur.customTextArgb,
        terminalCustomFgArgb: cur.terminalCustomFgArgb,
        terminalPromptAccentArgb: cur.terminalPromptAccentArgb,
        telemetryGlowArgb: cur.telemetryGlowArgb,
        surfaceOpacityPercent: cur.surfaceOpacityPercent,
        cornerRadiusDp: cur.cornerRadiusDp,
        fontChoice: cur.fontChoice,
        backgroundUri: cur.backgroundUri,
        backgroundFilePath: cur.backgroundFilePath,
        terminalScrimAlpha: cur.terminalScrimAlpha,
        cursorBlink: cur.cursorBlink,
        customSlots: cur.customSlots,
      ),
    );
    return _snapshot;
  }

  @override
  Future<WorkspaceSnapshot> setTerminalCustomForeground(int? argb) async {
    final cur = _snapshot.theme;
    final normalized = argb == null ? null : (argb | 0xFF000000);
    _snapshot = copySnapshot(
      _snapshot,
      theme: buildThemeTokens(
        themeId: cur.themeId,
        mode: cur.mode,
        isDark: cur.isDark,
        pureBlack: cur.pureBlack,
        glassTier: cur.glassTier,
        glassMode: cur.glassMode,
        customAccentArgb: cur.customAccentArgb,
        customTextArgb: cur.customTextArgb,
        terminalCustomFgArgb: normalized,
        terminalPromptAccentArgb: cur.terminalPromptAccentArgb,
        telemetryGlowArgb: cur.telemetryGlowArgb,
        surfaceOpacityPercent: cur.surfaceOpacityPercent,
        cornerRadiusDp: cur.cornerRadiusDp,
        fontChoice: cur.fontChoice,
        backgroundUri: cur.backgroundUri,
        backgroundFilePath: cur.backgroundFilePath,
        terminalScrimAlpha: cur.terminalScrimAlpha,
        cursorBlink: cur.cursorBlink,
        customSlots: cur.customSlots,
      ),
    );
    return _snapshot;
  }

  @override
  Future<WorkspaceSnapshot> setTerminalPromptAccent(int? argb) async {
    final cur = _snapshot.theme;
    final normalized = argb == null ? null : (argb | 0xFF000000);
    _snapshot = copySnapshot(
      _snapshot,
      theme: buildThemeTokens(
        themeId: cur.themeId,
        mode: cur.mode,
        isDark: cur.isDark,
        pureBlack: cur.pureBlack,
        glassTier: cur.glassTier,
        glassMode: cur.glassMode,
        customAccentArgb: cur.customAccentArgb,
        customTextArgb: cur.customTextArgb,
        terminalCustomFgArgb: cur.terminalCustomFgArgb,
        terminalPromptAccentArgb: normalized,
        telemetryGlowArgb: cur.telemetryGlowArgb,
        surfaceOpacityPercent: cur.surfaceOpacityPercent,
        cornerRadiusDp: cur.cornerRadiusDp,
        fontChoice: cur.fontChoice,
        backgroundUri: cur.backgroundUri,
        backgroundFilePath: cur.backgroundFilePath,
        terminalScrimAlpha: cur.terminalScrimAlpha,
        cursorBlink: cur.cursorBlink,
        customSlots: cur.customSlots,
      ),
    );
    return _snapshot;
  }

  final telemetryGlowCalls = <int?>[];

  @override
  Future<WorkspaceSnapshot> setTelemetryGlow(int? argb) async {
    telemetryGlowCalls.add(argb);
    _snapshot = copySnapshot(
      _snapshot,
      theme: _copyTheme(_snapshot.theme, telemetryGlow: (argb,)),
    );
    return _snapshot;
  }

  @override
  Future<WorkspaceSnapshot> setSurfaceOpacityPercent(int percent) async {
    _snapshot = copySnapshot(
      _snapshot,
      theme: _copyTheme(
        _snapshot.theme,
        surfaceOpacityPercent: percent.clamp(55, 100),
      ),
    );
    return _snapshot;
  }

  @override
  Future<WorkspaceSnapshot> setCornerRadiusDp(int dp) async {
    _snapshot = copySnapshot(
      _snapshot,
      theme: _copyTheme(_snapshot.theme, cornerRadiusDp: dp.clamp(8, 24)),
    );
    return _snapshot;
  }

  @override
  Future<WorkspaceSnapshot> setFontChoice(String choice) async {
    _snapshot = copySnapshot(
      _snapshot,
      theme: _copyTheme(_snapshot.theme, fontChoice: choice),
    );
    return _snapshot;
  }

  @override
  Future<WorkspaceSnapshot> setTerminalScrimAlpha(int alpha) async {
    _snapshot = copySnapshot(
      _snapshot,
      theme: _copyTheme(
        _snapshot.theme,
        terminalScrimAlpha: alpha.clamp(0, 255),
      ),
    );
    return _snapshot;
  }

  @override
  Future<WorkspaceSnapshot> setCursorBlink(bool enabled) async {
    _snapshot = copySnapshot(
      _snapshot,
      theme: _copyTheme(_snapshot.theme, cursorBlink: enabled),
    );
    return _snapshot;
  }

  @override
  Future<WorkspaceSnapshot> saveCustomSlot(
    CustomThemeSlotData slot,
    bool applyImmediately,
  ) async {
    final slots = List<CustomThemeSlotData?>.from(_snapshot.theme.customSlots);
    while (slots.length < 3) {
      slots.add(null);
    }
    if (slot.slotIndex >= 0 && slot.slotIndex < 3) {
      slots[slot.slotIndex] = slot;
    }
    _snapshot = copySnapshot(
      _snapshot,
      theme: _copyTheme(_snapshot.theme, customSlots: slots),
    );
    if (applyImmediately) {
      return setThemeId('custom:${slot.slotIndex + 1}');
    }
    return _snapshot;
  }

  @override
  Future<WorkspaceSnapshot> clearCustomSlot(int slotIndex) async {
    final slots = List<CustomThemeSlotData?>.from(_snapshot.theme.customSlots);
    if (slotIndex >= 0 && slotIndex < slots.length) {
      slots[slotIndex] = null;
    }
    _snapshot = copySnapshot(
      _snapshot,
      theme: _copyTheme(_snapshot.theme, customSlots: slots),
    );
    if (_snapshot.theme.themeId == 'custom:${slotIndex + 1}') {
      return setThemeId('mascot-dark');
    }
    return _snapshot;
  }

  @override
  Future<CommandResult> pickBackgroundWallpaper() async {
    pickWallpaperCalls++;
    _snapshot = copySnapshot(
      _snapshot,
      theme: _copyTheme(
        _snapshot.theme,
        backgroundUri: 'content://com.orchestella.test/wallpaper.jpg',
      ),
    );
    _onSnapshot?.call(_snapshot);
    return CommandResult(
      requestId: 'theme:pick_wallpaper',
      status: CommandStatus.completed,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: '已更新壁纸授权',
    );
  }

  @override
  Future<WorkspaceSnapshot> clearBackgroundWallpaper() async {
    _snapshot = copySnapshot(
      _snapshot,
      theme: _copyTheme(
        _snapshot.theme,
        clearBackgroundUri: true,
        clearBackgroundFilePath: true,
      ),
    );
    return _snapshot;
  }

  @override
  Future<ThemeExportResult> exportThemeJson() async => ThemeExportResult(
    schemaVersion: 1,
    jsonPayload:
        '{"schemaVersion":1,"theme_id":"${_snapshot.theme.themeId}","ui_pure_black":${_snapshot.theme.pureBlack}}',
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
    return ThemeImportResult(
      applied: true,
      restoredKeyCount: 18,
      message: '已导入并同步主题配置（共 18 项）',
    );
  }

  // --- Stage 2A Fake implementations ---

  @override
  Future<InstanceDetailData?> getInstanceDetail(String instanceId) async {
    InstanceSummary? found;
    for (final item in _snapshot.instances) {
      if (item.id == instanceId) {
        found = item;
        break;
      }
    }
    if (found == null) return null;
    final rules = portForwards[instanceId] ?? const <PortForwardRuleData>[];
    final sshRule = rules.where((r) => r.guestPort == 22).firstOrNull;
    final isStopped = found.status == InstanceStatus.stopped;
    return InstanceDetailData(
      summary: found,
      defaultUser: found.distroId == 'alpine' ? 'root' : found.distroId,
      rootVolumePath:
          '/data/user/0/io.github.nyzeep.orchestella/files/instances/${found.id}.img',
      rootVolumeFormat: found.engineId == 'uml'
          ? 'EXT4 稀疏镜像（UML）'
          : 'RAW 稀疏镜像（QEMU）',
      diskPhysicalBytes: (found.diskGb * 1024 * 1024 * 1024 * 0.28).round(),
      diskCapacityBytes: found.diskGb * 1024 * 1024 * 1024,
      gpuAccelerationEnabled: found.engineId == 'uml',
      ipAddress: found.status == InstanceStatus.running
          ? '127.0.0.1（本机回环）'
          : '离线',
      sshCommand: sshRule != null
          ? 'ssh -p ${sshRule.hostPort} ${found.distroId}@127.0.0.1'
          : null,
      capabilitySummary: '原生终端 · 控制通道 · 端口转发 · 共享目录',
      displayTransportLabel: found.engineId == 'uml' ? 'SHM 共享内存显示' : '无头终端基线',
      recoveryGuidance: found.status == InstanceStatus.disconnected
          ? '上次宿主会话意外中断，可执行「复位状态」后重新启动。'
          : null,
      crashSummary: found.status == InstanceStatus.error
          ? '内核引导异常（退出码 137）'
          : null,
      canModifyHardware: isStopped,
      hardwareLockReason: isStopped ? null : '请先关机后再调整硬件配额',
      canClone: isStopped,
      canResetState:
          found.status == InstanceStatus.disconnected ||
          found.status == InstanceStatus.error ||
          found.status == InstanceStatus.suspended,
      canDelete: isStopped || found.status == InstanceStatus.error,
      canExportBackup: isStopped || found.status == InstanceStatus.error,
      exportBlockReason: isStopped || found.status == InstanceStatus.error
          ? null
          : '请先完全关机后再导出完整冷备份',
      portForwardCount: rules.length,
    );
  }

  @override
  Future<CommandResult> restartInstance(CommandRequest request) async {
    return CommandResult(
      requestId: request.requestId,
      status: CommandStatus.accepted,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: '已发送重启请求',
    );
  }

  @override
  Future<CommandResult> cloneInstance(CommandRequest request) async {
    cloneInstanceCalls.add(request.instanceId);
    final src = _snapshot.instances
        .where((i) => i.id == request.instanceId)
        .firstOrNull;
    if (src == null) {
      return CommandResult(
        requestId: request.requestId,
        status: CommandStatus.rejected,
        resultingVersion: _snapshot.version,
        errorCode: 'INSTANCE_NOT_FOUND',
        message: '未找到源实例',
        retryable: false,
      );
    }
    final cloned = InstanceSummary(
      id: '${src.id}-clone-${cloneInstanceCalls.length}',
      name: '${src.name} (副本)',
      hostname: '${src.hostname}-clone',
      distroId: src.distroId,
      status: InstanceStatus.stopped,
      engineId: src.engineId,
      engineLabel: src.engineLabel,
      cpuCores: src.cpuCores,
      ramMb: src.ramMb,
      diskGb: src.diskGb,
      canOpenTerminal: false,
      canOpenDesktop: false,
      canLaunch: true,
      canStop: false,
    );
    _snapshot = copySnapshot(
      _snapshot,
      instances: [..._snapshot.instances, cloned],
    );
    return CommandResult(
      requestId: request.requestId,
      status: CommandStatus.completed,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: '已克隆新实例：${cloned.name}',
    );
  }

  @override
  Future<CommandResult> resetInstanceState(CommandRequest request) async {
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
      message: '实例状态已复位为已停止',
    );
  }

  @override
  Future<CommandResult> deleteInstance(InstanceDeleteRequest request) async {
    if (request.confirmPhrase.trim() != '确认删除') {
      return CommandResult(
        requestId: request.requestId,
        status: CommandStatus.rejected,
        resultingVersion: _snapshot.version,
        errorCode: 'DELETE_CONFIRM_MISMATCH',
        message: '请输入「确认删除」以确认永久删除',
        retryable: false,
      );
    }
    final target = _snapshot.instances
        .where((i) => i.id == request.instanceId)
        .firstOrNull;
    if (target == null) {
      return CommandResult(
        requestId: request.requestId,
        status: CommandStatus.rejected,
        resultingVersion: _snapshot.version,
        errorCode: 'INSTANCE_NOT_FOUND',
        message: '实例不存在',
        retryable: false,
      );
    }
    if (target.status == InstanceStatus.running ||
        target.status == InstanceStatus.preparing) {
      return CommandResult(
        requestId: request.requestId,
        status: CommandStatus.rejected,
        resultingVersion: _snapshot.version,
        errorCode: 'DELETE_RUNNING_FORBIDDEN',
        message: '请先彻底关机后再删除运行中的实例',
        retryable: false,
      );
    }
    deleteInstanceCalls.add(request.instanceId);
    final remaining = _snapshot.instances
        .where((i) => i.id != request.instanceId)
        .toList();
    _snapshot = copySnapshot(
      _snapshot,
      activeInstanceId: _snapshot.activeInstanceId == request.instanceId
          ? (remaining.isNotEmpty ? remaining.first.id : null)
          : _snapshot.activeInstanceId,
      instances: remaining,
    );
    return CommandResult(
      requestId: request.requestId,
      status: CommandStatus.completed,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: '实例已永久删除',
    );
  }

  @override
  Future<CommandResult> updateInstanceHardware(
    InstanceHardwareUpdateRequest request,
  ) async {
    final target = _snapshot.instances
        .where((i) => i.id == request.instanceId)
        .firstOrNull;
    if (target == null) {
      return CommandResult(
        requestId: request.requestId,
        status: CommandStatus.rejected,
        resultingVersion: _snapshot.version,
        errorCode: 'INSTANCE_NOT_FOUND',
        message: '实例不存在',
        retryable: false,
      );
    }
    if (target.status != InstanceStatus.stopped) {
      return CommandResult(
        requestId: request.requestId,
        status: CommandStatus.rejected,
        resultingVersion: _snapshot.version,
        errorCode: 'HARDWARE_EDIT_REQUIRES_STOPPED',
        message: '请先关机后再调整硬件配额',
        retryable: false,
      );
    }
    if (request.diskGb < target.diskGb) {
      return CommandResult(
        requestId: request.requestId,
        status: CommandStatus.rejected,
        resultingVersion: _snapshot.version,
        errorCode: 'DISK_SHRINK_FORBIDDEN',
        message: '不支持缩减已有磁盘容量',
        retryable: false,
      );
    }
    _snapshot = copySnapshot(
      _snapshot,
      instances: _snapshot.instances.map((item) {
        if (item.id != request.instanceId) return item;
        return InstanceSummary(
          id: item.id,
          name: item.name,
          hostname: item.hostname,
          distroId: item.distroId,
          status: item.status,
          engineId: item.engineId,
          engineLabel: item.engineLabel,
          cpuCores: request.cpuCores,
          ramMb: request.ramMb,
          diskGb: request.diskGb,
          canOpenTerminal: item.canOpenTerminal,
          canOpenDesktop: item.canOpenDesktop,
          canLaunch: item.canLaunch,
          canStop: item.canStop,
          statusDetail: item.statusDetail,
        );
      }).toList(),
    );
    return CommandResult(
      requestId: request.requestId,
      status: CommandStatus.completed,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: '硬件配置已更新，将在实例下次启动时生效。',
    );
  }

  @override
  Future<CommandResult> exportInstanceBackup(CommandRequest request) async {
    exportBackupCalls.add(request.instanceId);
    return CommandResult(
      requestId: request.requestId,
      status: CommandStatus.accepted,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: '已打开系统文档选择器导出冷备份',
    );
  }

  @override
  Future<CommandResult> openLocalEditor(String instanceId) async {
    localEditorCalls.add(instanceId);
    return CommandResult(
      requestId: 'editor:$instanceId',
      status: CommandStatus.completed,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: '已打开原生本地编辑器',
    );
  }

  @override
  Future<HostHardwareInfoData> getHostHardwareInfo() async =>
      HostHardwareInfoData(
        totalCores: 8,
        recommendedCores: 6,
        totalRamMb: 12288,
        availRamMb: 6144,
        recommendedRamMb: 4608,
        maxSafeRamMb: 10240,
        storageTotalBytes: 128 * 1024 * 1024 * 1024,
        storageAvailBytes: 80 * 1024 * 1024 * 1024,
        architecture: 'arm64-v8a',
        pageSizeBytes: 4096,
        kernelVersion: '5.10.198-android12',
        recommendedEngineId: 'uml_fast',
        recommendedEngineLabel: 'UML 快速档',
        engines: <EngineCapabilityEntry>[
          EngineCapabilityEntry(
            engineId: 'uml_fast',
            title: 'UML 快速档（用户态内核）',
            available: true,
            recommended: true,
            statusLabel: '已内置就绪',
            detail: '免 Root 直接执行，兼容 4 KB/16 KB 页大小与本地离线根盘。',
          ),
          EngineCapabilityEntry(
            engineId: 'qemu',
            title: 'QEMU TCG 兼容引擎',
            available: true,
            recommended: false,
            statusLabel: '通用兼容可用',
            detail: '跨设备标准软件虚拟化基线，支持多发行版与端口转发。',
          ),
          EngineCapabilityEntry(
            engineId: 'avf',
            title: 'Android AVF / pVM 硬件加速',
            available: false,
            recommended: false,
            statusLabel: '设备未开放 pVM',
            detail: '需 Android 14+ 设备且厂商启用受保护虚拟机接口。',
          ),
        ],
      );

  @override
  Future<List<SshProfileData>> listSshProfiles(String? instanceId) async {
    if (instanceId == null || instanceId.isEmpty) {
      return List<SshProfileData>.from(sshProfiles);
    }
    return sshProfiles
        .where((p) => p.instanceId == instanceId || p.instanceId == null)
        .toList();
  }

  @override
  Future<CommandResult> saveSshProfile(SshProfileData profile) async {
    if (profile.host.trim().isEmpty || profile.username.trim().isEmpty) {
      return CommandResult(
        requestId: 'ssh:save:${profile.id}',
        status: CommandStatus.rejected,
        resultingVersion: _snapshot.version,
        errorCode: 'INVALID_SSH_PROFILE',
        message: 'SSH 主机与用户名不能为空',
        retryable: false,
      );
    }
    if (profile.port < 1 || profile.port > 65535) {
      return CommandResult(
        requestId: 'ssh:save:${profile.id}',
        status: CommandStatus.rejected,
        resultingVersion: _snapshot.version,
        errorCode: 'INVALID_SSH_PORT',
        message: '端口必须在 1 到 65535 之间',
        retryable: false,
      );
    }
    final idx = sshProfiles.indexWhere((p) => p.id == profile.id);
    final portFlag = profile.port == 22 ? '' : '-p ${profile.port} ';
    final saved = SshProfileData(
      id: profile.id.isEmpty ? 'ssh-${sshProfiles.length + 1}' : profile.id,
      label: profile.label,
      host: profile.host,
      port: profile.port,
      username: profile.username,
      authMode: profile.authMode,
      instanceId: profile.instanceId,
      cliCommand: 'ssh $portFlag${profile.username}@${profile.host}',
      uriString: 'ssh://${profile.username}@${profile.host}:${profile.port}',
    );
    if (idx >= 0) {
      sshProfiles[idx] = saved;
    } else {
      sshProfiles.add(saved);
    }
    return CommandResult(
      requestId: 'ssh:save:${saved.id}',
      status: CommandStatus.completed,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: 'SSH 配置已保存',
    );
  }

  @override
  Future<CommandResult> deleteSshProfile(String profileId) async {
    sshProfiles.removeWhere((p) => p.id == profileId);
    return CommandResult(
      requestId: 'ssh:delete:$profileId',
      status: CommandStatus.completed,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: 'SSH 配置已删除',
    );
  }

  @override
  Future<List<PortForwardRuleData>> listPortForwards(String instanceId) async =>
      List<PortForwardRuleData>.from(
        portForwards[instanceId] ?? const <PortForwardRuleData>[],
      );

  @override
  Future<CommandResult> addPortForward(
    PortForwardMutationRequest request,
  ) async {
    if (request.hostPort < 1024 || request.hostPort > 65535) {
      return CommandResult(
        requestId: request.requestId,
        status: CommandStatus.rejected,
        resultingVersion: _snapshot.version,
        errorCode: 'INVALID_HOST_PORT',
        message: '宿主端口必须在 1024 到 65535 之间',
        retryable: false,
      );
    }
    if (request.guestPort < 1 || request.guestPort > 65535) {
      return CommandResult(
        requestId: request.requestId,
        status: CommandStatus.rejected,
        resultingVersion: _snapshot.version,
        errorCode: 'INVALID_GUEST_PORT',
        message: 'Guest 端口必须在 1 到 65535 之间',
        retryable: false,
      );
    }
    if (request.bindAddress == '0.0.0.0' && !request.allowLanExposure) {
      return CommandResult(
        requestId: request.requestId,
        status: CommandStatus.rejected,
        resultingVersion: _snapshot.version,
        errorCode: 'LAN_EXPOSURE_UNCONFIRMED',
        message: '暴露到 0.0.0.0 必须先经用户明确确认',
        retryable: false,
      );
    }
    final list = portForwards.putIfAbsent(
      request.instanceId,
      () => <PortForwardRuleData>[],
    );
    if (list.any(
      (r) =>
          r.hostPort == request.hostPort &&
          r.protocol == request.protocol &&
          (r.bindAddress == request.bindAddress ||
              r.bindAddress == '0.0.0.0' ||
              request.bindAddress == '0.0.0.0'),
    )) {
      return CommandResult(
        requestId: request.requestId,
        status: CommandStatus.rejected,
        resultingVersion: _snapshot.version,
        errorCode: 'CONFLICT_HOST_PORT',
        message: '宿主端口 ${request.hostPort} 已被其他转发规则占用',
        retryable: false,
      );
    }
    list.add(
      PortForwardRuleData(
        id: 'pf-${request.hostPort}-${request.guestPort}',
        instanceId: request.instanceId,
        protocol: request.protocol,
        hostPort: request.hostPort,
        guestPort: request.guestPort,
        description: request.description,
        statusLabel: '已在当前会话生效',
        enabled: true,
        canToggle: true,
        bindAddress: request.bindAddress == '0.0.0.0'
            ? '192.0.2.5'
            : request.bindAddress,
        lanExposed: request.allowLanExposure && request.bindAddress == '0.0.0.0',
      ),
    );
    return CommandResult(
      requestId: request.requestId,
      status: CommandStatus.completed,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: '端口转发规则已添加',
    );
  }

  @override
  Future<CommandResult> togglePortForward(
    String instanceId,
    String ruleId,
    bool enabled,
  ) async {
    final list = portForwards[instanceId];
    if (list != null) {
      final idx = list.indexWhere((r) => r.id == ruleId);
      if (idx >= 0) {
        final cur = list[idx];
        list[idx] = PortForwardRuleData(
          id: cur.id,
          instanceId: cur.instanceId,
          protocol: cur.protocol,
          hostPort: cur.hostPort,
          guestPort: cur.guestPort,
          description: cur.description,
          statusLabel: enabled ? '已在当前会话生效' : '已暂停监听',
          enabled: enabled,
          canToggle: cur.canToggle,
          bindAddress: cur.lanExposed
              ? (enabled ? '192.0.2.5' : '0.0.0.0')
              : cur.bindAddress,
          lanExposed: cur.lanExposed,
        );
      }
    }
    return CommandResult(
      requestId: 'pf:toggle:$ruleId',
      status: CommandStatus.completed,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: enabled ? '端口转发监听已启用' : '端口转发监听已暂停',
    );
  }

  @override
  Future<CommandResult> deletePortForward(
    String instanceId,
    String ruleId,
  ) async {
    portForwards[instanceId]?.removeWhere((r) => r.id == ruleId);
    return CommandResult(
      requestId: 'pf:delete:$ruleId',
      status: CommandStatus.completed,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: '端口转发规则已删除',
    );
  }

  // --- Stage 2B Fake implementations ---

  @override
  Future<List<DistroCatalogEntryData>> listDistroCatalog() async => [
    DistroCatalogEntryData(
      id: 'ubuntu',
      displayName: 'Ubuntu',
      version: '24.04 LTS',
      architecture: 'arm64',
      category: 'server_lts',
      rootfsFileName: 'ubuntu-24.04-minimal-arm64.tar.gz',
      rootfsSizeBytes: 340 * 1024 * 1024,
      sha256Prefix: 'a1b2c3d4',
      supportsUml: true,
      supportsQemu: true,
      recommendedEngine: 'uml',
      localAssetReady: true,
      localAssetPath: '/data/local/orchestella/distro-inputs/ubuntu-24.04-minimal-arm64.tar.gz',
      localAssetSummary: '本机离线根盘已校验就绪（免下载复用）',
      creatable: true,
    ),
    DistroCatalogEntryData(
      id: 'debian',
      displayName: 'Debian',
      version: '12 Bookworm',
      architecture: 'arm64',
      category: 'server_lts',
      rootfsFileName: 'debian-12-arm64.tar.xz',
      rootfsSizeBytes: 210 * 1024 * 1024,
      sha256Prefix: 'b2c3d4e5',
      supportsUml: true,
      supportsQemu: true,
      recommendedEngine: 'uml',
      localAssetReady: true,
      localAssetPath:
          '/data/local/orchestella/distro-inputs/debian-12-arm64.tar.xz',
      localAssetSummary: '本机离线根盘已校验就绪（免下载复用）',
      creatable: true,
    ),
    DistroCatalogEntryData(
      id: 'alpine',
      displayName: 'Alpine Linux',
      version: '3.20',
      architecture: 'arm64',
      category: 'lightweight',
      rootfsFileName: 'alpine-minirootfs-3.20-aarch64.tar.gz',
      rootfsSizeBytes: 4 * 1024 * 1024,
      sha256Prefix: 'c3d4e5f6',
      supportsUml: true,
      supportsQemu: true,
      recommendedEngine: 'uml',
      localAssetReady: true,
      localAssetPath: '/data/local/orchestella/uml-rootfs/alpine-minirootfs-3.20-aarch64.tar.gz',
      localAssetSummary: '本机 UML 离线根盘已校验就绪（免下载复用）',
      creatable: true,
    ),
    DistroCatalogEntryData(
      id: 'arch',
      displayName: 'Arch Linux',
      version: 'Rolling',
      architecture: 'arm64',
      category: 'rolling',
      rootfsFileName: 'archlinux-aarch64.tar.gz',
      rootfsSizeBytes: 512 * 1024 * 1024,
      sha256Prefix: 'd4e5f6a7',
      supportsUml: false,
      supportsQemu: true,
      recommendedEngine: 'qemu',
      localAssetReady: false,
      localAssetSummary: '未检测到匹配的已校验目录根盘。',
      creatable: true,
    ),
    DistroCatalogEntryData(
      id: 'fedora',
      displayName: 'Fedora',
      version: '41',
      architecture: 'arm64',
      category: 'enterprise',
      rootfsFileName: 'fedora-41-aarch64.tar.xz',
      rootfsSizeBytes: 390 * 1024 * 1024,
      sha256Prefix: 'e5f6a7b8',
      supportsUml: false,
      supportsQemu: true,
      recommendedEngine: 'qemu',
      localAssetReady: false,
      localAssetSummary: '未检测到匹配的已校验目录根盘。',
      creatable: true,
    ),
    DistroCatalogEntryData(
      id: 'kali',
      displayName: 'Kali Linux',
      version: '2024.4',
      architecture: 'arm64',
      category: 'security',
      rootfsFileName: 'kali-rolling-arm64.tar.xz',
      rootfsSizeBytes: 480 * 1024 * 1024,
      sha256Prefix: 'f6a7b8c9',
      supportsUml: false,
      supportsQemu: true,
      recommendedEngine: 'qemu',
      localAssetReady: false,
      localAssetSummary: '未检测到匹配的已校验目录根盘。',
      creatable: true,
    ),
  ];

  @override
  Future<CommandResult> pickCustomRootfs() async {
    pickCustomRootfsCalls++;
    return CommandResult(
      requestId: 'distro:pick_rootfs',
      status: CommandStatus.completed,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: 'content://com.orchestella.test/custom-rootfs.tar.xz',
    );
  }

  @override
  Future<CommandResult> importInstanceArchive() async {
    importArchiveCalls++;
    return CommandResult(
      requestId: 'distro:import_archive',
      status: CommandStatus.completed,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: '已打开实例归档选择器',
    );
  }

  @override
  Future<CreateInstanceResultData> createInstance(
    CreateInstanceRequestData request,
  ) async {
    createInstanceCalls.add(request);
    if (failNextCreate) {
      failNextCreate = false;
      return CreateInstanceResultData(
        requestId: request.requestId,
        status: CommandStatus.failed,
        errorCode: 'ROOTFS_NOT_STAGED',
        message: '本机尚未缓存该发行版根盘，请选择离线根盘或重试',
        retryable: true,
      );
    }
    if (request.hostname.trim().isEmpty) {
      return CreateInstanceResultData(
        requestId: request.requestId,
        status: CommandStatus.rejected,
        errorCode: 'INVALID_HOSTNAME',
        message: '主机名不能为空',
        retryable: false,
      );
    }
    final newId = 'inst-${request.distroId}-${createInstanceCalls.length}';
    final created = InstanceSummary(
      id: newId,
      name: '${request.distroId.toUpperCase()} (${request.hostname})',
      hostname: request.hostname,
      distroId: request.distroId,
      status: InstanceStatus.stopped,
      engineId: request.engineId,
      engineLabel: request.engineId == 'uml' ? 'UML · arm64' : 'QEMU · arm64',
      cpuCores: request.cpuCores,
      ramMb: request.ramMb,
      diskGb: request.diskGb,
      canOpenTerminal: false,
      canOpenDesktop: false,
      canLaunch: true,
      canStop: false,
    );
    _snapshot = copySnapshot(
      _snapshot,
      activeInstanceId: newId,
      instances: [..._snapshot.instances, created],
    );
    return CreateInstanceResultData(
      requestId: request.requestId,
      status: CommandStatus.completed,
      createdInstanceId: newId,
      message: '实例 ${request.hostname} 装配完成，已设为当前焦点',
      retryable: false,
    );
  }

  // --- Stage 2C Fake implementations ---

  @override
  Future<AppSettingsData> getAppSettings() async => appSettings;

  @override
  Future<AppSettingsData> updateAppSettings(AppSettingsData settings) async {
    appSettings = settings;
    _snapshot = copySnapshot(
      _snapshot,
      theme: _copyTheme(
        _snapshot.theme,
        cursorBlink: settings.terminalCursorBlink,
      ),
    );
    return appSettings;
  }

  @override
  Future<CommandResult> setFlutterShellEnabled(bool enabled) async {
    appSettings = AppSettingsData(
      bootAutoStart: appSettings.bootAutoStart,
      updateCheckEnabled: appSettings.updateCheckEnabled,
      batteryPolicy: appSettings.batteryPolicy,
      terminalCursorBlink: appSettings.terminalCursorBlink,
      terminalKeepScreenOn: appSettings.terminalKeepScreenOn,
      terminalCanvasRenderer: appSettings.terminalCanvasRenderer,
      terminalBellHaptic: appSettings.terminalBellHaptic,
      terminalBellFlash: appSettings.terminalBellFlash,
      acceleratorLaneEnabled: appSettings.acceleratorLaneEnabled,
      stageTraceDiagnosticsEnabled: appSettings.stageTraceDiagnosticsEnabled,
      desktopClipboardSync: appSettings.desktopClipboardSync,
      umlDisplayShmEnabled: appSettings.umlDisplayShmEnabled,
      sectionMotion: appSettings.sectionMotion,
      defaultMirror: appSettings.defaultMirror,
      dashboardCardOrder: appSettings.dashboardCardOrder,
      dashboardHiddenCards: appSettings.dashboardHiddenCards,
      flutterShellEnabled: enabled,
    );
    return CommandResult(
      requestId: 'settings:flutter_shell',
      status: CommandStatus.completed,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: enabled ? '已保持 Flutter 光学工作台为默认入口' : '已切回旧版 Compose 退路入口',
    );
  }

  @override
  Future<GuestFeaturesSnapshotData> getGuestFeatures(
    String? instanceId,
  ) async => GuestFeaturesSnapshotData(
    instanceId: instanceId ?? _snapshot.activeInstanceId,
    instanceName: 'Ubuntu 24.04 LTS · ubuntu-dev',
    toolchainCommand: 'sudo apt update && sudo apt install -y build-essential git curl python3',
    desktopEntryAllowed: false,
    desktopDisabledReason: '公开默认构建未开放图形桌面入口（DesktopEntryPolicy），仅保留纯终端工作流。',
    features: <GuestFeatureItemData>[
      GuestFeatureItemData(
        profileId: 'dev-toolchain',
        title: '开发工具链一键命令',
        description: '安装编译器、Git、Curl 与 Python 基础环境。',
        statusLabel: '可用于 ubuntu-dev',
        available: true,
        recommendedCommand: 'sudo apt update && sudo apt install -y build-essential git curl python3',
      ),
      GuestFeatureItemData(
        profileId: 'code-server',
        title: '实例内代码编辑器',
        description: '打开时检查认证与转发。',
        statusLabel: '打开时检查',
        available: true,
      ),
      GuestFeatureItemData(
        profileId: 'desktop-labwc',
        title: '应用内图形桌面（Wayland / RFB）',
        description: '受 DesktopEntryPolicy 与实时能力矩阵门控。',
        statusLabel: '策略门控关闭',
        available: false,
      ),
    ],
  );

  @override
  Future<DockerEngineSnapshot> dockerEngine(
    String instanceId,
    DockerEngineAction action,
    String? sessionGeneration,
  ) async => DockerEngineSnapshot(
    instanceId: instanceId,
    state: 'unsupported',
    installed: false,
    message: '此实例不支持 Docker Engine。',
  );

  @override
  Future<List<CompatSectionData>> getCompatExplanations() async => [
    CompatSectionData(
      title: '为什么部分设备无法开启 pVM / AVF 硬件虚拟化？',
      badge: 'AVF / pVM',
      body: 'AVF 需 Android 14+ 且设备厂商开放受保护虚拟机权限；未开放机型将自动使用 UML/QEMU 路线。',
    ),
    CompatSectionData(
      title: 'UML 快速档与 16 KB 页大小兼容',
      badge: 'UML · 16 KB Gate',
      body: '全部 arm64-v8a 原生库均满足 16 KB ELF 对齐要求并保留 useLegacyPackaging=true。',
    ),
  ];

  @override
  Future<AppAboutInfoData> getAppAboutInfo() async => AppAboutInfoData(
    appName: 'Orchestella',
    versionName: '0.5.0-dev',
    versionCode: 500,
    buildChannel: 'dev',
    packageName: 'io.github.nyzeep.orchestella.dev',
    architecture: 'arm64-v8a',
    flutterEngineSummary: 'Flutter 3.50.2 · Add-to-App AAR · Impeller 三档液态玻璃',
    licensesText: 'Orchestella Studio Open Source Licenses\n- Flutter (BSD-3-Clause)\n- Pigeon (BSD-3-Clause)',
  );

  @override
  Future<LogSnapshotData> readLogs(String kind, String? instanceId) async {
    final entries = kind == 'app'
        ? <LogEntryData>[
            LogEntryData(
              timestamp: '12-10 05:11:00.012',
              level: 'I',
              message:
                  '12-10 05:11:00.012 I/FlutterBridge: Snapshot v${_snapshot.version} synced',
            ),
          ]
        : List<LogEntryData>.from(guestLogs);
    return LogSnapshotData(
      kind: kind,
      sourceLabel: kind == 'app'
          ? '应用进程诊断日志'
          : 'Linux 控制台日志（${instanceId ?? 'inst-ubuntu'}）',
      rawText: entries.map((e) => e.message).join('\n'),
      entries: entries,
      lineCount: entries.length,
    );
  }

  @override
  Future<CommandResult> clearLogs(String kind, String? instanceId) async {
    if (kind != 'app') {
      guestLogs.clear();
    }
    return CommandResult(
      requestId: 'logs:clear:$kind',
      status: CommandStatus.completed,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: '日志已清空',
    );
  }

  @override
  Future<CommandResult> exportLogs(String kind, String? instanceId) async {
    exportLogsCalls++;
    return CommandResult(
      requestId: 'logs:export:$kind',
      status: CommandStatus.completed,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: '已打开系统日志分享面板',
    );
  }

  @override
  Future<ServerPowerStatusData> getServerPowerStatus() async =>
      serverPowerStatus;

  @override
  Future<CommandResult> openBatteryOptimizationSettings() async {
    openBatterySettingsCalls++;
    return CommandResult(
      requestId: 'server:open_battery_settings',
      status: CommandStatus.completed,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: '已打开系统电池优化设置',
    );
  }

  @override
  Future<WatchdogStatusData> getWatchdogStatus(String instanceId) async =>
      watchdogStatuses[instanceId] ??
      WatchdogStatusData(
        instanceId: instanceId,
        enabled: false,
        bootAutoStart: false,
        state: 'IDLE',
        attemptCount: 0,
        maxAttempts: 3,
      );

  @override
  Future<CommandResult> setInstanceBootAutoStart(
    String instanceId,
    bool enabled,
  ) async {
    final prev = await getWatchdogStatus(instanceId);
    watchdogStatuses[instanceId] = WatchdogStatusData(
      instanceId: instanceId,
      enabled: prev.enabled,
      bootAutoStart: enabled,
      state: prev.state,
      attemptCount: prev.attemptCount,
      maxAttempts: prev.maxAttempts,
      nextRetryAtMillis: prev.nextRetryAtMillis,
      lastError: prev.lastError,
    );
    return CommandResult(
      requestId: 'server:boot_auto:$instanceId:$enabled',
      status: CommandStatus.completed,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: enabled ? '已开启该实例开机自启' : '已关闭该实例开机自启',
    );
  }

  @override
  Future<CommandResult> setInstanceCrashWatchdog(
    String instanceId,
    bool enabled,
  ) async {
    final prev = await getWatchdogStatus(instanceId);
    watchdogStatuses[instanceId] = WatchdogStatusData(
      instanceId: instanceId,
      enabled: enabled,
      bootAutoStart: prev.bootAutoStart,
      state: prev.state,
      attemptCount: prev.attemptCount,
      maxAttempts: prev.maxAttempts,
      nextRetryAtMillis: prev.nextRetryAtMillis,
      lastError: prev.lastError,
    );
    return CommandResult(
      requestId: 'server:watchdog:$instanceId:$enabled',
      status: CommandStatus.completed,
      resultingVersion: _snapshot.version,
      retryable: false,
      message: enabled ? '已开启该实例崩溃看门狗' : '已关闭该实例崩溃看门狗',
    );
  }
}

ThemeTokens _copyTheme(
  ThemeTokens src, {
  (int?,)? telemetryGlow,
  GlassModeValue? glassMode,
  GlassTierValue? glassTier,
  int? surfaceOpacityPercent,
  int? cornerRadiusDp,
  String? fontChoice,
  String? backgroundUri,
  bool clearBackgroundUri = false,
  String? backgroundFilePath,
  bool clearBackgroundFilePath = false,
  int? terminalScrimAlpha,
  bool? cursorBlink,
  List<CustomThemeSlotData?>? customSlots,
}) {
  return ThemeTokens(
    themeId: src.themeId,
    mode: src.mode,
    isDark: src.isDark,
    pureBlack: src.pureBlack,
    glassMode: glassMode ?? src.glassMode,
    glassTier: glassTier ?? src.glassTier,
    navStyle: src.navStyle,
    fontChoice: fontChoice ?? src.fontChoice,
    surfaceOpacityPercent: surfaceOpacityPercent ?? src.surfaceOpacityPercent,
    cornerRadiusDp: cornerRadiusDp ?? src.cornerRadiusDp,
    textScaleMode: src.textScaleMode,
    textScalePercent: src.textScalePercent,
    backgroundArgb: src.backgroundArgb,
    surfaceArgb: src.surfaceArgb,
    surfaceRaisedArgb: src.surfaceRaisedArgb,
    primaryArgb: src.primaryArgb,
    accentArgb: src.accentArgb,
    textArgb: src.textArgb,
    textDimArgb: src.textDimArgb,
    terminalBgArgb: src.terminalBgArgb,
    terminalFgArgb: src.terminalFgArgb,
    telemetryGlowArgb: telemetryGlow == null
        ? src.telemetryGlowArgb
        : telemetryGlow.$1,
    customAccentArgb: src.customAccentArgb,
    customTextArgb: src.customTextArgb,
    backgroundUri: clearBackgroundUri
        ? null
        : (backgroundUri ?? src.backgroundUri),
    backgroundFilePath: clearBackgroundFilePath
        ? null
        : (backgroundFilePath ?? src.backgroundFilePath),
    terminalScrimAlpha: terminalScrimAlpha ?? src.terminalScrimAlpha,
    cursorBlink: cursorBlink ?? src.cursorBlink,
    customSlots: customSlots ?? src.customSlots,
    ansiColors: src.ansiColors,
    terminalFontSizeSp: src.terminalFontSizeSp,
    terminalLetterSpacingEm: src.terminalLetterSpacingEm,
    terminalLineSpacingPx: src.terminalLineSpacingPx,
    terminalBackgroundFilePath: src.terminalBackgroundFilePath,
    terminalCustomFgArgb: src.terminalCustomFgArgb,
    terminalPromptAccentArgb: src.terminalPromptAccentArgb,
  );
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
  String? themeId,
  ThemeModeValue? mode,
  bool isDark = true,
  bool pureBlack = false,
  GlassTierValue glassTier = GlassTierValue.full,
  GlassModeValue glassMode = GlassModeValue.always,
  int? customAccentArgb,
  int? customTextArgb,
  int? terminalCustomFgArgb,
  int? terminalPromptAccentArgb,
  int? telemetryGlowArgb,
  int surfaceOpacityPercent = 100,
  int cornerRadiusDp = 18,
  String fontChoice = 'system',
  String? backgroundUri,
  String? backgroundFilePath,
  int terminalScrimAlpha = 0xB0,
  int? terminalFontSizeSp,
  double? terminalLetterSpacingEm,
  double? terminalLineSpacingPx,
  String? terminalBackgroundFilePath,
  bool cursorBlink = true,
  List<CustomThemeSlotData?> customSlots = const <CustomThemeSlotData?>[
    null,
    null,
    null,
  ],
}) {
  final preset = themeId != null
      ? OrchestellaThemeCatalog.resolveForMode(themeId, isDark: isDark)
      : (isDark
            ? OrchestellaThemeCatalog.mascotDark
            : OrchestellaThemeCatalog.mascotLight);
  final effectivePureBlack = pureBlack && preset.isDark;
  final ramp = OrchestellaColorMath.resolveOe3Ramp(
    backgroundArgb: preset.backgroundArgb,
    surfaceArgb: preset.surfaceArgb,
    isDark: preset.isDark,
    pureBlack: effectivePureBlack,
    isCustom: false,
  );
  final primary = customAccentArgb ?? preset.primaryArgb;
  final accent = customAccentArgb ?? preset.accentArgb;
  final resolvedAnsi = terminalPromptAccentArgb == null
      ? preset.ansiArgb
      : List<int>.generate(
          preset.ansiArgb.length,
          (i) => (i == 2 || i == 5 || i == 10 || i == 13)
              ? terminalPromptAccentArgb
              : preset.ansiArgb[i],
        );

  return ThemeTokens(
    themeId: preset.id,
    mode: mode ?? (preset.isDark ? ThemeModeValue.dark : ThemeModeValue.light),
    isDark: preset.isDark,
    pureBlack: effectivePureBlack,
    glassMode: glassMode,
    glassTier: glassTier,
    navStyle: 'floating',
    fontChoice: fontChoice,
    surfaceOpacityPercent: surfaceOpacityPercent,
    cornerRadiusDp: cornerRadiusDp,
    textScaleMode: 'follow_system',
    textScalePercent: 100,
    backgroundArgb: ramp.background,
    surfaceArgb: ramp.surface,
    surfaceRaisedArgb: ramp.surfaceRaised,
    primaryArgb: primary,
    accentArgb: accent,
    textArgb: customTextArgb ?? preset.textArgb,
    textDimArgb: preset.textDimArgb,
    terminalBgArgb: preset.terminalBgArgb,
    terminalFgArgb:
        terminalCustomFgArgb ?? customTextArgb ?? preset.terminalFgArgb,
    customAccentArgb: customAccentArgb,
    customTextArgb: customTextArgb,
    telemetryGlowArgb: telemetryGlowArgb,
    backgroundUri: backgroundUri,
    backgroundFilePath: backgroundFilePath,
    terminalScrimAlpha: terminalScrimAlpha,
    cursorBlink: cursorBlink,
    customSlots: customSlots,
    ansiColors: resolvedAnsi,
    terminalFontSizeSp: terminalFontSizeSp,
    terminalLetterSpacingEm: terminalLetterSpacingEm,
    terminalLineSpacingPx: terminalLineSpacingPx,
    terminalBackgroundFilePath: terminalBackgroundFilePath,
    terminalCustomFgArgb: terminalCustomFgArgb,
    terminalPromptAccentArgb: terminalPromptAccentArgb,
  );
}

WorkspaceSnapshot buildSampleSnapshot({
  int version = 1,
  String activeInstanceId = 'inst-ubuntu',
  InstanceStatus primaryStatus = InstanceStatus.running,
  bool telemetryKnown = true,
  String? themeId,
  bool isDark = true,
  bool pureBlack = false,
  GlassTierValue glassTier = GlassTierValue.full,
  int surfaceOpacityPercent = 100,
  String? backgroundUri,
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
      themeId: themeId,
      isDark: isDark,
      pureBlack: pureBlack,
      glassTier: glassTier,
      surfaceOpacityPercent: surfaceOpacityPercent,
      backgroundUri: backgroundUri,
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
