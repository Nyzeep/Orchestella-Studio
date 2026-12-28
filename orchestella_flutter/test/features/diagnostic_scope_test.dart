import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/surfaces/catalog_view.dart';
import 'package:orchestella_flutter/ui/features/settings/log_summary.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';
import '../helpers/workspace_finder.dart';

class _DiagnosticsBridge extends FakeWorkspaceBridgeService {
  _DiagnosticsBridge()
    : super(initialSnapshot: buildSampleSnapshot(reduceMotion: true));

  final calls = <(String, String?)>[];
  bool failFeatures = false;
  bool toolchainUnavailable = false;
  String? fallbackGuestId;
  Completer<void>? pendingAppRead;
  final dockerCalls = <(String, DockerEngineAction, String?)>[];
  final replies = <DockerEngineSnapshot>[];
  Completer<DockerEngineSnapshot>? pendingDocker;

  @override
  Future<DockerEngineSnapshot> dockerEngine(
    String instanceId,
    DockerEngineAction action,
    String? sessionGeneration,
  ) async {
    dockerCalls.add((instanceId, action, sessionGeneration));
    if (pendingDocker != null) return pendingDocker!.future;
    if (replies.isNotEmpty) return replies.removeAt(0);
    return super.dockerEngine(instanceId, action, sessionGeneration);
  }

  @override
  Future<GuestFeaturesSnapshotData> getGuestFeatures(String? instanceId) async {
    calls.add(('features', instanceId));
    if (failFeatures) throw StateError('offline');
    final page = await super.getGuestFeatures(fallbackGuestId ?? instanceId);
    if (toolchainUnavailable) {
      page.toolchainCommand = 'stale toolchain';
      page.features.singleWhere((item) => item.profileId == 'dev-toolchain')
        ..available = false
        ..description = '请先启动所选实例，再检查开发工具。';
    }
    return page;
  }

  @override
  Future<LogSnapshotData> readLogs(String kind, String? instanceId) async {
    calls.add(('read:$kind', instanceId));
    if (kind == 'app') await pendingAppRead?.future;
    return super.readLogs(kind, instanceId);
  }

  @override
  Future<CommandResult> exportLogs(String kind, String? instanceId) {
    calls.add(('export:$kind', instanceId));
    return super.exportLogs(kind, instanceId);
  }

  @override
  Future<CommandResult> clearLogs(String kind, String? instanceId) {
    calls.add(('clear:$kind', instanceId));
    return super.clearLogs(kind, instanceId);
  }
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  Future<_DiagnosticsBridge> launch(WidgetTester tester) async {
    await tester.binding.setSurfaceSize(const Size(412, 892));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    final bridge = _DiagnosticsBridge();
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
    return bridge;
  }

  Future<void> tap(WidgetTester tester, String key) async {
    final target = workspaceTarget(key);
    await tester.ensureVisible(target);
    await tester.tap(target);
    await tester.pumpAndSettle();
  }

  Future<void> openDebianDiagnostics(WidgetTester tester) async {
    await tap(tester, 'dock_item_instances');
    await tap(tester, 'instance_detail_btn_inst-debian');
    await tap(tester, 'detail_tab_diagnostics');
  }

  DockerEngineSnapshot docker(
    String state, {
    String id = 'inst-debian',
    String? phase,
    String? reason,
    bool installed = false,
  }) => DockerEngineSnapshot(
    instanceId: id,
    state: state,
    installed: installed,
    sessionGeneration: 'selected-boot',
    phase: phase,
    reason: reason,
    engineVersion: installed ? '26.1.5' : null,
  );

  Future<void> poll(WidgetTester tester) async {
    await tester.pump(const Duration(milliseconds: 2600));
    await tester.pumpAndSettle();
  }

  Future<_DiagnosticsBridge> launchUml(WidgetTester tester) async {
    final bridge = await launch(tester);
    final sample = bridge.currentSnapshot;
    final debian = InstanceSummary.decode(sample.instances[1].encode())
      ..name = 'Debian 13'
      ..engineId = 'user_mode_kernel'
      ..engineLabel = 'UML'
      ..status = InstanceStatus.running
      ..canLaunch = false
      ..canOpenTerminal = true
      ..canStop = true;
    bridge.pushHostSnapshot(
      copySnapshot(
        sample,
        activeInstanceId: debian.id,
        instances: [sample.instances.first, debian],
      ),
    );
    await tester.binding.setSurfaceSize(const Size(320, 780));
    await tester.pumpAndSettle();
    return bridge;
  }

  testWidgets('only the labelled UML container changes, after confirmation', (
    tester,
  ) async {
    final bridge = await launchUml(tester);
    bridge.replies.add(
      docker('installed', installed: true, phase: 'service-active'),
    );
    const channel = MethodChannel('orchestella/docker_services/v1');
    final messenger = tester.binding.defaultBinaryMessenger;
    final calls = <MethodCall>[];
    final id = 'ab' * 32;
    final other = 'cd' * 32;
    var generation = 'selected-boot';
    var state = 'exited';
    Completer<void>? pending;
    messenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      await pending?.future;
      return {
        'instanceId': 'inst-debian',
        'sessionGeneration': generation,
        'containers': [
          {
            'id': id,
            'name': 'backend',
            'state': state,
            'exitCode': 1,
            'health': 'unhealthy',
            'controllable': true,
            'ports': <int>[],
          },
          {
            'id': other,
            'name': 'frontend',
            'state': 'running',
            'exitCode': 0,
            'health': 'none',
            'controllable': false,
            'ports': [18080],
          },
        ],
      };
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    await tap(tester, 'secondary_services_btn');
    expect(calls, isEmpty);
    await tap(tester, 'docker_services_list');
    expect(find.textContaining('退出码 1'), findsOneWidget);
    expect(find.textContaining('回环端口 · 18080'), findsOneWidget);
    expect(find.textContaining('仅查看'), findsOneWidget);
    expect(workspaceTarget('docker_service_$other'), findsNothing);
    await tap(tester, 'docker_service_$id');
    await tap(tester, 'confirm_dialog_cancel_btn');
    expect(calls, hasLength(1));
    await tap(tester, 'docker_service_$id');
    state = 'running';
    pending = Completer<void>();
    await tap(tester, 'confirm_dialog_confirm_btn');
    expect(
      tester
          .widget<OutlinedButton>(workspaceTarget('docker_stop_btn'))
          .onPressed,
      isNull,
    );
    expect(
      tester
          .widget<OutlinedButton>(workspaceTarget('docker_services_list'))
          .onPressed,
      isNull,
    );
    pending.complete();
    await tester.pumpAndSettle();
    expect(find.textContaining('健康检查失败'), findsOneWidget);
    expect(calls.last.method, 'start');
    expect(calls.last.arguments, {
      'instanceId': 'inst-debian',
      'sessionGeneration': 'selected-boot',
      'containerId': id,
    });
    await tap(tester, 'docker_service_$id');
    expect(find.textContaining('10 秒'), findsOneWidget);
    state = 'exited';
    await tap(tester, 'confirm_dialog_confirm_btn');
    expect(find.textContaining('退出码 1'), findsOneWidget);
    generation = 'replacement';
    await tap(tester, 'docker_services_list');
    expect(workspaceTarget('docker_service_$id'), findsNothing);
    expect(find.textContaining('未确认容器状态'), findsOneWidget);
    await tester.pump(const Duration(seconds: 30));
    expect(calls.map((call) => call.method), ['list', 'start', 'stop', 'list']);
    expect(bridge.dockerCalls, [
      ('inst-debian', DockerEngineAction.status, null),
    ]);
    expect(tester.takeException(), isNull);
  });

  testWidgets('the public UML gate hides the whole Docker section', (
    tester,
  ) async {
    await launchUml(tester);
    await tap(tester, 'secondary_services_btn');
    expect(workspaceTarget('guest_docker_panel'), findsNothing);
    expect(workspaceTarget('docker_services_list'), findsNothing);
    expect(workspaceTarget('lan_ssh_card'), findsOneWidget);
  });

  testWidgets(
    'workstation services follow the original UML guest and leave LAN closed',
    (tester) async {
      const channel = MethodChannel('orchestella/lan_ssh/v1');
      final messenger = tester.binding.defaultBinaryMessenger;
      final ssh = <(String, String)>[];
      messenger.setMockMethodCallHandler(channel, (call) async {
        ssh.add((call.method, call.arguments['instanceId'] as String));
        return <String, Object?>{};
      });
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
      final bridge = await launchUml(tester);
      final debian = bridge.currentSnapshot.instances[1];
      bridge.replies.addAll([
        docker('installed', installed: true, phase: 'service-active'),
        docker('failed', installed: true, reason: 'docker-daemon-unavailable'),
        docker('starting', installed: true, phase: 'docker-daemon'),
        docker('ready', installed: true),
        docker('starting', installed: true, phase: 'stop'),
        docker('installed', installed: true, phase: 'stopped'),
      ]);
      await tap(tester, 'secondary_services_btn');
      expect(workspaceTarget('lan_ssh_card'), findsOneWidget);
      expect(workspaceTarget('guest_docker_panel'), findsOneWidget);
      expect(find.text('完整验证'), findsOneWidget);
      await tap(tester, 'docker_start_btn');
      expect(find.textContaining('失败时会停止服务'), findsOneWidget);
      await tap(tester, 'confirm_dialog_cancel_btn');
      expect(bridge.dockerCalls, [
        (debian.id, DockerEngineAction.status, null),
      ]);
      bridge.pushHostSnapshot(
        copySnapshot(bridge.currentSnapshot, activeInstanceId: 'inst-ubuntu'),
      );
      await tester.pumpAndSettle();
      await tap(tester, 'docker_status_btn');
      expect(find.text('重试启动'), findsOneWidget);
      expect(workspaceTarget('docker_install_btn'), findsNothing);
      await tap(tester, 'docker_start_btn');
      await poll(tester);
      expect(find.textContaining('已通过容器运行验证'), findsOneWidget);
      await tap(tester, 'docker_stop_btn');
      await tap(tester, 'confirm_dialog_confirm_btn');
      await poll(tester);
      expect(find.textContaining('服务已停止'), findsOneWidget);
      expect(bridge.dockerCalls, [
        (debian.id, DockerEngineAction.status, null),
        (debian.id, DockerEngineAction.status, null),
        (debian.id, DockerEngineAction.start, 'selected-boot'),
        (debian.id, DockerEngineAction.status, 'selected-boot'),
        (debian.id, DockerEngineAction.stop, 'selected-boot'),
        (debian.id, DockerEngineAction.status, 'selected-boot'),
      ]);
      expect(ssh, [('status', debian.id)]);
      expect(bridge.selectInstanceCalls, isEmpty);
      await tap(tester, 'instance_detail_back_btn');
      await tap(tester, 'secondary_services_btn');
      expect(workspaceTarget('guest_docker_panel'), findsNothing);
      expect(ssh.last, ('status', 'inst-ubuntu'));
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets(
    'missing Docker dependencies offer confirmed repair instead of another start',
    (tester) async {
      final bridge = await launch(tester);
      await openDebianDiagnostics(tester);
      bridge.replies.addAll([
        docker('failed', installed: true, reason: 'dependency-missing'),
        docker('installing', phase: 'packages'),
        docker('installed', installed: true, phase: 'stopped'),
      ]);
      await tap(tester, 'detail_open_guest_features_btn');
      expect(workspaceTarget('docker_start_btn'), findsNothing);
      await tap(tester, 'docker_install_btn');
      expect(find.textContaining('停止 Docker 并联网修复'), findsOneWidget);
      await tap(tester, 'confirm_dialog_cancel_btn');
      expect(bridge.dockerCalls, hasLength(1));
      await tap(tester, 'docker_install_btn');
      await tap(tester, 'confirm_dialog_confirm_btn');
      expect(bridge.dockerCalls.last, (
        'inst-debian',
        DockerEngineAction.install,
        'selected-boot',
      ));
      await poll(tester);
      expect(workspaceTarget('docker_start_btn'), findsOneWidget);
    },
  );

  testWidgets(
    'detail → Docker installs, verifies, and stops only the selected guest',
    (tester) async {
      final bridge = await launch(tester);
      await openDebianDiagnostics(tester);
      bridge.replies.addAll([
        docker('planned'),
        docker('installing', phase: 'packages'),
        docker('installed', installed: true),
        docker('starting', installed: true, phase: 'container-run'),
        docker('ready', installed: true),
        docker('starting', installed: true, phase: 'stop'),
        docker('installed', installed: true, phase: 'stopped'),
      ]);
      await tap(tester, 'detail_open_guest_features_btn');
      await tap(tester, 'docker_install_btn');
      await tap(tester, 'confirm_dialog_cancel_btn');
      expect(bridge.dockerCalls, [
        ('inst-debian', DockerEngineAction.status, null),
      ]);
      await tap(tester, 'docker_install_btn');
      await tap(tester, 'confirm_dialog_confirm_btn');
      expect(find.textContaining('正在下载并安装'), findsOneWidget);
      expect(workspaceTarget('docker_start_btn'), findsNothing);
      await poll(tester);
      expect(find.text('docker.io 26.1.5'), findsOneWidget);
      expect(find.textContaining('服务运行中'), findsNothing);
      await tap(tester, 'docker_start_btn');
      expect(find.textContaining('正在验证容器启动'), findsOneWidget);
      await poll(tester);
      expect(find.textContaining('服务运行中'), findsOneWidget);
      await tap(tester, 'docker_stop_btn');
      await tap(tester, 'confirm_dialog_confirm_btn');
      expect(find.textContaining('正在停止'), findsOneWidget);
      expect(workspaceTarget('docker_cancel_btn'), findsNothing);
      await poll(tester);
      expect(find.textContaining('服务已停止'), findsOneWidget);
      expect(bridge.dockerCalls, [
        ('inst-debian', DockerEngineAction.status, null),
        ('inst-debian', DockerEngineAction.install, 'selected-boot'),
        ('inst-debian', DockerEngineAction.status, 'selected-boot'),
        ('inst-debian', DockerEngineAction.start, 'selected-boot'),
        ('inst-debian', DockerEngineAction.status, 'selected-boot'),
        ('inst-debian', DockerEngineAction.stop, 'selected-boot'),
        ('inst-debian', DockerEngineAction.status, 'selected-boot'),
      ]);
      expect(bridge.selectInstanceCalls, isEmpty);
    },
  );

  testWidgets(
    'settings → Docker cancellation follows its origin and stops polling on exit',
    (tester) async {
      final bridge = await launch(tester);
      bridge.pushHostSnapshot(
        buildSampleSnapshot(
          version: 2,
          activeInstanceId: 'inst-debian',
          reduceMotion: true,
        ),
      );
      await tester.pumpAndSettle();
      await tap(tester, 'dock_item_config');
      bridge.replies.addAll([
        docker('installing', phase: 'packages'),
        docker('cancelled', phase: 'cancelling'),
        docker('cancelled', phase: 'stopped'),
        docker('installing'),
      ]);
      await tap(tester, 'settings_nav_guest_features');
      bridge.pushHostSnapshot(
        buildSampleSnapshot(
          version: 3,
          activeInstanceId: 'inst-ubuntu',
          reduceMotion: true,
        ),
      );
      await tester.pumpAndSettle();
      await tap(tester, 'docker_cancel_btn');
      expect(find.textContaining('正在取消任务'), findsOneWidget);
      expect(workspaceTarget('docker_cancel_btn'), findsNothing);
      await poll(tester);
      expect(find.textContaining('任务已取消'), findsOneWidget);
      await tap(tester, 'docker_status_btn');
      expect(workspaceTarget('docker_cancel_btn'), findsOneWidget);
      await tap(tester, 'guest_features_back_btn');
      await poll(tester);
      expect(bridge.dockerCalls, [
        ('inst-debian', DockerEngineAction.status, null),
        ('inst-debian', DockerEngineAction.cancel, 'selected-boot'),
        ('inst-debian', DockerEngineAction.status, 'selected-boot'),
        ('inst-debian', DockerEngineAction.status, null),
      ]);
    },
  );

  DockerEngineSnapshot ambiguousRead() =>
      docker('unavailable', reason: 'features-unavailable')
        ..message = '请求结果未确认（features-unavailable），请先刷新状态。';

  testWidgets('late install status recovers without resending installation', (
    tester,
  ) async {
    final bridge = await launch(tester);
    await openDebianDiagnostics(tester);
    bridge.replies.addAll([
      docker('planned'),
      docker('installing', phase: 'configuration'),
      ambiguousRead(),
      docker('installed', installed: true, phase: 'complete'),
    ]);
    await tap(tester, 'detail_open_guest_features_btn');
    await tap(tester, 'docker_install_btn');
    await tap(tester, 'confirm_dialog_confirm_btn');
    await poll(tester);
    expect(find.textContaining('正在重新查询'), findsOneWidget);
    expect(find.textContaining('上次进度：正在配置'), findsOneWidget);
    for (final action in ['start', 'install', 'cancel', 'stop']) {
      expect(workspaceTarget('docker_${action}_btn'), findsNothing);
    }
    await poll(tester);
    expect(find.textContaining('上次进度'), findsNothing);
    expect(workspaceTarget('docker_start_btn'), findsOneWidget);
    expect(bridge.dockerCalls, [
      ('inst-debian', DockerEngineAction.status, null),
      ('inst-debian', DockerEngineAction.install, 'selected-boot'),
      ('inst-debian', DockerEngineAction.status, 'selected-boot'),
      ('inst-debian', DockerEngineAction.status, 'selected-boot'),
    ]);
  });

  testWidgets(
    'ambiguous reads back off twice, then require an explicit refresh',
    (tester) async {
      final bridge = await launch(tester);
      await openDebianDiagnostics(tester);
      bridge.replies.addAll(List.generate(4, (_) => ambiguousRead()));
      await tap(tester, 'detail_open_guest_features_btn');
      await poll(tester);
      expect(bridge.dockerCalls, hasLength(2));
      await poll(tester);
      expect(bridge.dockerCalls, hasLength(2));
      await poll(tester);
      expect(bridge.dockerCalls, hasLength(3));
      expect(find.textContaining('正在重新查询'), findsNothing);
      expect(find.textContaining('features-unavailable'), findsOneWidget);
      await tester.pump(const Duration(seconds: 15));
      expect(bridge.dockerCalls, hasLength(3));
      await tap(tester, 'docker_status_btn');
      await tester.pump(const Duration(seconds: 15));
      expect(bridge.dockerCalls, hasLength(4));
    },
  );

  testWidgets(
    'a replaced boot clears progress; uncertain actions are never retried',
    (tester) async {
      final bridge = await launch(tester);
      await openDebianDiagnostics(tester);
      bridge.replies.addAll([
        docker('starting', phase: 'container-run'),
        ambiguousRead(),
        docker('ready', installed: true)..sessionGeneration = 'other-boot',
        docker('installed', installed: true),
        ambiguousRead()..sessionGeneration = null,
      ]);
      await tap(tester, 'detail_open_guest_features_btn');
      await poll(tester);
      expect(find.textContaining('上次进度'), findsOneWidget);
      await poll(tester);
      expect(find.textContaining('上次进度'), findsNothing);
      expect(find.textContaining('未能确认所选实例'), findsOneWidget);
      expect(workspaceTarget('docker_stop_btn'), findsNothing);
      await tap(tester, 'docker_status_btn');
      await tap(tester, 'docker_start_btn');
      await tester.pump(const Duration(seconds: 15));
      expect(find.textContaining('features-unavailable'), findsOneWidget);
      expect(bridge.dockerCalls, hasLength(5));
      expect(bridge.dockerCalls.last.$2, DockerEngineAction.start);
    },
  );

  testWidgets(
    'mismatched and failed replies never enable stale guest actions',
    (tester) async {
      final bridge = await launch(tester);
      await openDebianDiagnostics(tester);
      bridge.replies.addAll([
        docker('ready', installed: true, id: 'inst-ubuntu'),
        docker('failed', reason: 'package-install-failed'),
      ]);
      await tap(tester, 'detail_open_guest_features_btn');
      expect(find.textContaining('未能确认所选实例'), findsOneWidget);
      expect(workspaceTarget('docker_stop_btn'), findsNothing);
      await tap(tester, 'docker_status_btn');
      expect(find.textContaining('package-install-failed'), findsOneWidget);
      expect(find.text('重试安装'), findsOneWidget);
      bridge.pendingDocker = Completer<DockerEngineSnapshot>();
      await tap(tester, 'docker_install_btn');
      await tap(tester, 'confirm_dialog_confirm_btn');
      expect(find.textContaining('正在提交安装请求'), findsOneWidget);
      expect(
        tester
            .widget<FilledButton>(workspaceTarget('docker_install_btn'))
            .onPressed,
        isNull,
      );
      bridge.pendingDocker!.completeError(StateError('transport'));
      await tester.pumpAndSettle();
      expect(find.textContaining('未能确认所选实例'), findsOneWidget);
      expect(workspaceTarget('docker_install_btn'), findsNothing);
      expect(bridge.dockerCalls.last, (
        'inst-debian',
        DockerEngineAction.install,
        'selected-boot',
      ));
    },
  );

  testWidgets('inactive instance logs stay scoped for read, share and clear', (
    tester,
  ) async {
    final bridge = await launch(tester);
    await openDebianDiagnostics(tester);
    await tap(tester, 'detail_open_logs_btn');
    await tap(tester, 'log_export_btn');
    await tap(tester, 'log_clear_btn');
    expect(find.textContaining('将清空Linux 控制台日志（inst-debian）'), findsOneWidget);
    await tap(tester, 'confirm_dialog_confirm_btn');
    expect(bridge.calls, [
      ('read:guest', 'inst-debian'),
      ('export:guest', 'inst-debian'),
      ('clear:guest', 'inst-debian'),
      ('read:guest', 'inst-debian'),
    ]);
    expect(bridge.selectInstanceCalls, isEmpty);
  });

  testWidgets(
    'missing active id does not select the first guest for diagnostics',
    (tester) async {
      final bridge = await launch(tester);
      bridge.pushHostSnapshot(
        buildSampleSnapshot(version: 2, reduceMotion: true)
          ..activeInstanceId = null,
      );
      await tester.pumpAndSettle();
      await tap(tester, 'dock_item_config');
      await tap(tester, 'settings_nav_guest_features');
      expect(bridge.calls, isEmpty);
      expect(find.textContaining('请先创建或选择实例'), findsOneWidget);
      expect(workspaceTarget('guest_copy_toolchain_btn'), findsNothing);
      expect(workspaceTarget('guest_toolchain_draft_btn'), findsNothing);
    },
  );

  testWidgets(
    'unavailable diagnostics never expose a stale draft or copy action',
    (tester) async {
      final bridge = await launch(tester);
      bridge.toolchainUnavailable = true;
      await openDebianDiagnostics(tester);
      await tap(tester, 'detail_open_guest_features_btn');
      expect(find.textContaining('请先启动所选实例'), findsOneWidget);
      expect(find.text('stale toolchain'), findsNothing);
      expect(workspaceTarget('guest_copy_toolchain_btn'), findsNothing);
      expect(workspaceTarget('guest_toolchain_draft_btn'), findsNothing);
    },
  );

  testWidgets('guest feature failure and retry keep the detailed instance', (
    tester,
  ) async {
    final bridge = await launch(tester);
    await openDebianDiagnostics(tester);
    bridge.failFeatures = true;
    await tap(tester, 'detail_open_guest_features_btn');
    expect(find.textContaining('加载访客特性失败'), findsOneWidget);
    bridge.failFeatures = false;
    bridge.fallbackGuestId = 'inst-ubuntu';
    await tester.tap(find.text('重试'));
    await tester.pumpAndSettle();
    expect(find.textContaining('所选实例暂不可用'), findsOneWidget);
    expect(workspaceTarget('guest_open_editor_btn'), findsNothing);
    expect(workspaceTarget('guest_docker_panel'), findsNothing);
    expect(bridge.dockerCalls, isEmpty);
    bridge.fallbackGuestId = null;
    await tester.tap(find.text('重试'));
    await tester.pumpAndSettle();
    expect(find.textContaining('加载访客特性失败'), findsNothing);
    await tap(tester, 'guest_open_editor_btn');
    expect(bridge.localEditorCalls, ['inst-debian']);
    expect(bridge.calls, [
      ('features', 'inst-debian'),
      ('features', 'inst-debian'),
      ('features', 'inst-debian'),
    ]);
    expect(bridge.selectInstanceCalls, isEmpty);
  });

  testWidgets('removal during log confirmation invalidates the original read', (
    tester,
  ) async {
    final bridge = await launch(tester);
    await tap(tester, 'dock_item_config');
    await tap(tester, 'settings_nav_logs');
    await tap(tester, 'log_clear_btn');
    final remaining = buildSampleSnapshot(
      version: 2,
      activeInstanceId: 'inst-debian',
      reduceMotion: true,
    );
    remaining.instances = remaining.instances
        .where((item) => item.id != 'inst-ubuntu')
        .toList();
    bridge.pushHostSnapshot(remaining);
    await tester.pumpAndSettle();
    await tap(tester, 'confirm_dialog_confirm_btn');
    expect(bridge.calls, [('read:guest', 'inst-ubuntu')]);
    expect(find.textContaining('UML fast kernel'), findsNothing);
    expect(find.textContaining('请重新选择实例'), findsOneWidget);
    expect(
      tester.widget<IconButton>(workspaceTarget('log_clear_btn')).onPressed,
      isNull,
    );
    await tap(tester, 'log_kind_app');
    expect(bridge.calls.last.$1, 'read:app');
    await tap(tester, 'log_viewer_back_btn');
    await tap(tester, 'settings_nav_logs');
    expect(bridge.calls.last, ('read:guest', 'inst-debian'));
  });

  for (final left in [true, false]) {
    for (final scale in [1.0, 2.0]) {
      testWidgets('landscape IME with left cutout=$left, scale=$scale', (
        tester,
      ) async {
        await launch(tester);
        await tap(tester, 'dock_item_config');
        await tap(tester, 'settings_nav_logs');
        await tester.binding.setSurfaceSize(null);
        tester.platformDispatcher.textScaleFactorTestValue = scale;
        addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
        final view = tester.view;
        view.devicePixelRatio = 3;
        view.physicalSize = const Size(2400, 1080);
        view.padding = FakeViewPadding(
          top: 90,
          left: left ? 90 : 0,
          right: left ? 0 : 90,
        );
        addTearDown(view.resetDevicePixelRatio);
        addTearDown(view.resetPhysicalSize);
        addTearDown(view.resetPadding);
        addTearDown(view.resetViewInsets);
        await tester.pumpAndSettle();
        await tester.tap(workspaceTarget('log_level_E'));
        await tester.pumpAndSettle();
        final field = workspaceTarget('log_search_field');
        await tester.tap(field);
        await tester.enterText(field, 'UML');
        await tester.pumpAndSettle();
        view.viewInsets = const FakeViewPadding(bottom: 694);
        await tester.pumpAndSettle();

        void checkFocus() {
          expect(tester.takeException(), isNull);
          final input = tester.widget<EditableText>(find.byType(EditableText));
          expect(input.focusNode.hasFocus, isTrue);
        }

        void checkSearch() {
          checkFocus();
          expect(find.text('UML'), findsOneWidget);
          final bars = tester.widgetList<CatalogFilterBar>(
            find.byType(CatalogFilterBar),
          );
          final level = bars
              .expand((bar) => bar.children)
              .singleWhere((item) => item.key == const ValueKey('log_level_E'));
          expect(level.selected, isTrue);
        }

        checkSearch();
        for (final target in [
          field,
          workspaceTarget('log_viewer_back_btn'),
          workspaceTarget('log_viewer_refresh_btn'),
        ]) {
          final rect = tester.getRect(target);
          expect(rect.shortestSide, greaterThanOrEqualTo(48));
          expect(rect.top, greaterThanOrEqualTo(30));
          expect(rect.bottom, lessThanOrEqualTo(386 / 3));
          expect(rect.left, greaterThanOrEqualTo(left ? 30 : 0));
          expect(rect.right, lessThanOrEqualTo(left ? 800 : 770));
          for (final y in [-.98, .98]) {
            expect(target.hitTestable(at: Alignment(0, y)), findsOneWidget);
          }
        }
        // Leave just one touch target between the status bar and keyboard.
        view.viewInsets = const FakeViewPadding(bottom: 846);
        await tester.pumpAndSettle();
        checkFocus();
        expect(tester.getRect(field).bottom, lessThanOrEqualTo(78));
        expect(tester.getSize(field).height, 48);
        await tester.tap(find.byTooltip('清空搜索'));
        await tester.pumpAndSettle();
        checkFocus();
        expect(find.text('UML'), findsNothing);
        expect(tester.widget<TextField>(field).controller!.text, isEmpty);
        await tester.enterText(field, 'UML');
        await tester.pumpAndSettle();
        expect(tester.getSemantics(field).label, contains('inst-ubuntu'));
        checkFocus();
        if (left) {
          await tester.tap(workspaceTarget('log_viewer_back_btn'));
          view.resetViewInsets();
          await tester.pumpAndSettle();
          expect(workspaceTarget('settings_hub_scroll_view'), findsOneWidget);
          return;
        }
        view.resetViewInsets();
        await tester.pumpAndSettle();
        checkSearch();
        expect(field.hitTestable(), findsOneWidget);
        await tap(tester, 'log_viewer_back_btn');
        expect(workspaceTarget('settings_hub_scroll_view'), findsOneWidget);
      });
    }
  }

  testWidgets('short landscape log search, actions and back survive the IME', (
    tester,
  ) async {
    final bridge = await launch(tester);
    await tap(tester, 'dock_item_config');
    await tap(tester, 'settings_nav_logs');
    await tester.binding.setSurfaceSize(null);
    tester.platformDispatcher.textScaleFactorTestValue = 2;
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(640, 320);
    addTearDown(tester.view.resetPhysicalSize);
    tester.view.padding = const FakeViewPadding(left: 48, top: 24);
    tester.view.viewInsets = const FakeViewPadding(bottom: 136);
    addTearDown(tester.view.resetDevicePixelRatio);
    addTearDown(tester.view.resetPadding);
    addTearDown(tester.view.resetViewInsets);
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
    for (final id in ['log_search_field', 'log_export_btn', 'log_clear_btn']) {
      final target = workspaceTarget(id);
      await tester.ensureVisible(target);
      await tester.pumpAndSettle();
      expect(target.hitTestable(), findsOneWidget, reason: id);
      final rect = tester.getRect(target);
      expect(
        rect.top,
        greaterThanOrEqualTo(
          tester.getBottomLeft(workspaceTarget('detail_navigation_panel')).dy,
        ),
      );
      expect(rect.bottom, lessThanOrEqualTo(184), reason: id);
      expect(rect.left, greaterThanOrEqualTo(48), reason: id);
      expect(rect.shortestSide, greaterThanOrEqualTo(48), reason: id);
      if (id == 'log_search_field') {
        await tester.enterText(target, 'UML');
        await tester.pumpAndSettle();
        expect(find.text('UML'), findsOneWidget);
      }
    }
    await tap(tester, 'log_export_btn');
    expect(bridge.calls.last, ('export:guest', 'inst-ubuntu'));
    expect(
      workspaceTarget('log_viewer_back_btn').hitTestable(),
      findsOneWidget,
    );
    await tap(tester, 'log_viewer_back_btn');
    expect(workspaceTarget('settings_hub_scroll_view'), findsOneWidget);
  });

  testWidgets('settings pins the active instance until diagnostics close', (
    tester,
  ) async {
    final bridge = await launch(tester);
    await tap(tester, 'dock_item_config');
    await tap(tester, 'settings_nav_logs');
    await tap(tester, 'log_clear_btn');
    bridge.pushHostSnapshot(
      buildSampleSnapshot(
        version: 2,
        activeInstanceId: 'inst-debian',
        reduceMotion: true,
      ),
    );
    await tester.pumpAndSettle();
    await tap(tester, 'confirm_dialog_confirm_btn');
    await tap(tester, 'log_viewer_back_btn');
    await tap(tester, 'settings_nav_guest_features');
    expect(bridge.calls, [
      ('read:guest', 'inst-ubuntu'),
      ('clear:guest', 'inst-ubuntu'),
      ('read:guest', 'inst-ubuntu'),
      ('features', 'inst-debian'),
    ]);
  });

  testWidgets('clipboard gets counts for the current filter without log text', (
    tester,
  ) async {
    await launch(tester);
    await tap(tester, 'dock_item_config');
    await tap(tester, 'settings_nav_logs');
    final messenger = tester.binding.defaultBinaryMessenger;
    String? copied;
    messenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
      if (call.method == 'Clipboard.setData') {
        copied = call.arguments['text'] as String;
      }
      return null;
    });
    addTearDown(
      () => messenger.setMockMethodCallHandler(SystemChannels.platform, null),
    );
    expect(find.textContaining('UML fast kernel'), findsOneWidget);
    await tap(tester, 'log_copy_btn');
    expect(copied, contains('已省略原文'));
    expect(copied, isNot(contains('UML fast kernel')));
    await tester.enterText(
      workspaceTarget('log_search_field'),
      'no matching row',
    );
    await tester.pumpAndSettle();
    await tap(tester, 'log_copy_btn');
    expect(copied, '共 0 行日志，已省略原文 · E 0 · W 0 · I 0 · D 0');
  });

  test('only complete recognized app diagnostics can enter a copied summary', () {
    const unsafe =
        'IMPORT failed [code=IMPORT_FAILED, detail=ARCHIVE_ENTRY_UNSAFE]: IOException';
    final messages = [
      unsafe,
      '12-05 13:12:11.000 W/OrchestellaFlutter( 1234): $unsafe',
      unsafe.replaceFirst('ENTRY_UNSAFE', 'CHECKSUM_MISMATCH'),
      unsafe.replaceFirst('ARCHIVE_ENTRY_UNSAFE', 'ARCHIVE_PRIVATE'),
      unsafe.replaceFirst('ARCHIVE_ENTRY_UNSAFE', 'STOP_TIMEOUT'),
      unsafe.replaceFirst('IMPORT failed', 'PRIVATE failed'),
      unsafe.replaceFirst('IOException', 'PrivateException'),
      'private.zip $unsafe',
      '$unsafe /opt/secret',
    ];
    final entries = [
      for (final message in messages)
        LogEntryData(timestamp: 'private', level: 'W', message: message),
    ];
    expect(safeLogSummary('app', entries).split('\n').skip(1), [
      'IMPORT_FAILED · ARCHIVE_ENTRY_UNSAFE · IOException × 2',
      'IMPORT_FAILED · ARCHIVE_CHECKSUM_MISMATCH · IOException × 1',
    ]);
    expect(safeLogSummary('guest', entries).split('\n'), hasLength(1));
  });

  testWidgets('a failed or late log read cannot act on a different source', (
    tester,
  ) async {
    final bridge = await launch(tester);
    await tap(tester, 'dock_item_config');
    await tap(tester, 'settings_nav_logs');
    bridge.pendingAppRead = Completer<void>();
    await tester.tap(workspaceTarget('log_kind_app'));
    await tester.pump();
    bridge.pendingAppRead!.completeError(
      PlatformException(code: 'LOGCAT_READ_FAILED', message: 'private.zip'),
    );
    await tester.pumpAndSettle();
    expect(find.textContaining('读取日志失败'), findsOneWidget);
    expect(find.textContaining('LOGCAT_READ_FAILED'), findsOneWidget);
    expect(find.textContaining('private.zip'), findsNothing);
    for (final id in ['log_copy_btn', 'log_export_btn']) {
      expect(tester.widget<ButtonStyleButton>(workspaceTarget(id)).onPressed, isNull);
    }
    expect(find.textContaining('UML fast kernel'), findsNothing);
    expect(
      tester.widget<IconButton>(workspaceTarget('log_clear_btn')).onPressed,
      isNull,
    );
    bridge.pendingAppRead = Completer<void>();
    await tester.tap(workspaceTarget('log_viewer_refresh_btn'));
    await tester.pump();
    await tap(tester, 'log_kind_guest');
    bridge.pendingAppRead!.complete();
    await tester.pumpAndSettle();
    expect(find.textContaining('读取日志失败'), findsNothing);
    expect(find.textContaining('UML fast kernel'), findsOneWidget);
    await tap(tester, 'log_export_btn');
    expect(bridge.calls.last, ('export:guest', 'inst-ubuntu'));
  });

  testWidgets(
    'Docker service-active phase stays honest and exposes both start and stop',
    (tester) async {
      final bridge = await launch(tester);
      await openDebianDiagnostics(tester);
      bridge.replies.addAll([
        docker('installed', installed: true, phase: 'service-active'),
        docker('starting', installed: true, phase: 'stop'),
        docker('installed', installed: true, phase: 'stopped'),
      ]);
      await tap(tester, 'detail_open_guest_features_btn');
      expect(find.textContaining('后台服务已运行（尚未完成容器验证）'), findsOneWidget);
      expect(find.textContaining('已通过容器运行验证'), findsNothing);
      expect(workspaceTarget('docker_start_btn'), findsOneWidget);
      expect(workspaceTarget('docker_stop_btn'), findsOneWidget);
      await tap(tester, 'docker_stop_btn');
      await tap(tester, 'confirm_dialog_confirm_btn');
      await poll(tester);
      expect(find.textContaining('服务已停止'), findsOneWidget);
      expect(workspaceTarget('docker_stop_btn'), findsNothing);
    },
  );

  testWidgets(
    'Docker network failure distinguishes container-dns and container-tls without auto-retrying mutations',
    (tester) async {
      final bridge = await launch(tester);
      await openDebianDiagnostics(tester);
      bridge.replies.addAll([
        docker(
          'failed',
          installed: true,
          phase: 'container-dns',
          reason: 'container-network-failed',
        ),
        docker(
          'failed',
          installed: true,
          phase: 'container-tls',
          reason: 'container-network-failed',
        ),
      ]);
      await tap(tester, 'detail_open_guest_features_btn');
      expect(
        find.textContaining('容器 DNS 解析失败（container-network-failed）'),
        findsOneWidget,
      );
      await tap(tester, 'docker_status_btn');
      expect(
        find.textContaining('容器 HTTPS/TLS 验证失败（container-network-failed）'),
        findsOneWidget,
      );
      await tester.pump(const Duration(seconds: 15));
      expect(bridge.dockerCalls, [
        ('inst-debian', DockerEngineAction.status, null),
        ('inst-debian', DockerEngineAction.status, null),
      ]);
    },
  );
}
