import 'dart:async';

import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';
import '../helpers/workspace_finder.dart';

const _id = 'inst-debian';
const _waiting = '已保存，启动会话后应用';
const _applied = '已在当前会话生效';

class _LifecycleBridge extends FakeWorkspaceBridgeService {
  _LifecycleBridge(this.engine)
    : super(initialSnapshot: buildSampleSnapshot(reduceMotion: true)) {
    nextStartResult = _accepted('正在启动实例…');
    move(InstanceStatus.stopped);
  }

  final String engine;
  int portReads = 0;
  Completer<void>? delayNextPortRead;

  CommandResult _accepted(String message) => CommandResult(
    requestId: 'fixture-lifecycle',
    status: CommandStatus.accepted,
    resultingVersion: currentSnapshot.version,
    retryable: false,
    message: message,
  );

  @override
  Future<CommandResult> stopInstance(CommandRequest request) async {
    stopInstanceCalls.add(request.instanceId);
    return _accepted('已发送正常关机请求');
  }

  void listening(bool value) {
    portForwards[_id] = [
      PortForwardRuleData(
        id: 'fixture',
        instanceId: _id,
        protocol: PortProtocolValue.tcp,
        hostPort: 39222,
        guestPort: 39223,
        description: 'fixture rule',
        statusLabel: value ? _applied : _waiting,
        enabled: value,
        canToggle: value,
      ),
    ];
  }

  void move(InstanceStatus status, {String instanceId = _id}) {
    final running = status == InstanceStatus.running;
    if (instanceId == _id) listening(running);
    pushHostSnapshot(
      copySnapshot(
        currentSnapshot,
        instances: [
          for (final summary in currentSnapshot.instances)
            if (summary.id == instanceId)
              InstanceSummary.decode(summary.encode())
                ..status = status
                ..engineId = engine
                ..engineLabel = engine.toUpperCase()
                ..canLaunch = status == InstanceStatus.stopped
                ..canStop = running
                ..canOpenTerminal = running
                ..canOpenDesktop = false
            else
              summary,
        ],
      ),
    );
  }

  @override
  Future<List<PortForwardRuleData>> listPortForwards(String id) async {
    portReads++;
    final delay = delayNextPortRead;
    delayNextPortRead = null;
    final answer = await super.listPortForwards(id);
    await delay?.future;
    return answer;
  }
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  Future<void> tap(WidgetTester tester, String key) async {
    final target = workspaceTarget(key);
    await tester.ensureVisible(target);
    await tester.tap(target);
    await tester.pumpAndSettle();
  }

  Future<_LifecycleBridge> open(WidgetTester tester, String engine) async {
    await tester.binding.setSurfaceSize(const Size(412, 892));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    final bridge = _LifecycleBridge(engine);
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
    await tap(tester, 'dock_item_instances');
    await tap(tester, 'instance_detail_btn_$_id');
    return bridge;
  }

  prism.Switch ruleSwitch(WidgetTester tester) =>
      tester.widget(find.byKey(const ValueKey('detail_pf_toggle_fixture')));

  for (final engine in ['uml', 'qemu']) {
    testWidgets('retained $engine detail follows asynchronous start and stop', (
      tester,
    ) async {
      final bridge = await open(tester, engine);
      await tap(tester, 'detail_primary_action_btn');
      expect(find.text('正在启动实例…'), findsOneWidget);
      bridge.move(InstanceStatus.preparing);
      await tester.pumpAndSettle();
      await tap(tester, 'detail_tab_network');
      expect(ruleSwitch(tester).onChanged, isNull);
      bridge.move(InstanceStatus.running);
      await tester.pumpAndSettle();
      expect(find.text('正在启动实例…'), findsNothing);
      expect(find.text('fixture rule · $_applied'), findsOneWidget);
      expect(ruleSwitch(tester).value, isTrue);
      expect(ruleSwitch(tester).onChanged, isNotNull);

      await tap(tester, 'detail_tab_overview');
      await tap(tester, 'detail_delete_btn');
      expect(find.text('请先彻底关机后再删除该实例'), findsOneWidget);
      expect(workspaceTarget('confirm_dialog_phrase_field'), findsNothing);
      await tap(tester, 'detail_stop_btn');
      bridge.move(InstanceStatus.stopped);
      await tester.pumpAndSettle();
      await tap(tester, 'detail_tab_network');
      expect(find.text('fixture rule · $_waiting'), findsOneWidget);
      expect(ruleSwitch(tester).onChanged, isNull);
      expect(ruleSwitch(tester).value, isFalse);
      await tap(tester, 'detail_tab_overview');
      await tap(tester, 'detail_delete_btn');
      expect(workspaceTarget('confirm_dialog_phrase_field'), findsOneWidget);
      expect(bridge.deleteInstanceCalls, isEmpty);
    });
  }

  testWidgets('restart waits for the replacement guest before success', (
    tester,
  ) async {
    final bridge = await open(tester, 'uml');
    bridge.move(InstanceStatus.running);
    await tester.pumpAndSettle();
    await tap(tester, 'detail_restart_btn');
    expect(find.text('已发送重启请求'), findsOneWidget);
    expect(find.text('实例已重新启动'), findsNothing);
    bridge.move(InstanceStatus.preparing);
    await tester.pumpAndSettle();
    expect(find.text('实例已重新启动'), findsNothing);
    bridge.move(InstanceStatus.running);
    await tester.pumpAndSettle();
    expect(find.text('实例已重新启动'), findsOneWidget);
    expect(bridge.openTerminalCalls, isEmpty);
  });

  testWidgets(
    'late reads cannot replace the latest detail or reload it after leaving',
    (tester) async {
      final bridge = await open(tester, 'uml');
      await tap(tester, 'detail_tab_network');
      final before = bridge.portReads;
      bridge.move(InstanceStatus.stopped, instanceId: 'inst-ubuntu');
      await tester.pumpAndSettle();
      expect(bridge.portReads, before);

      final obsolete = bridge.delayNextPortRead = Completer<void>();
      bridge.move(InstanceStatus.preparing);
      await tester.pumpAndSettle();
      expect(bridge.portReads, before + 1);
      bridge.move(InstanceStatus.running);
      await tester.pumpAndSettle();
      expect(find.text('fixture rule · $_applied'), findsOneWidget);
      obsolete.complete();
      await tester.pumpAndSettle();
      expect(find.text('fixture rule · $_applied'), findsOneWidget);
      expect(ruleSwitch(tester).onChanged, isNotNull);

      final afterExit = bridge.delayNextPortRead = Completer<void>();
      bridge.move(InstanceStatus.stopped);
      await tester.pumpAndSettle();
      await tap(tester, 'instance_detail_back_btn');
      final closed = bridge.portReads;
      afterExit.complete();
      bridge.move(InstanceStatus.running);
      await tester.pumpAndSettle();
      expect(bridge.portReads, closed);
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets('returning from native shell refreshes the mounted detail', (
    tester,
  ) async {
    final bridge = await open(tester, 'uml');
    bridge.move(InstanceStatus.running);
    await tester.pumpAndSettle();
    await tap(tester, 'detail_tab_network');
    final before = bridge.portReads;
    bridge.listening(false);
    for (final phase in [
      AppLifecycleState.inactive,
      AppLifecycleState.hidden,
      AppLifecycleState.paused,
      AppLifecycleState.hidden,
      AppLifecycleState.inactive,
      AppLifecycleState.resumed,
    ]) {
      tester.binding.handleAppLifecycleStateChanged(phase);
    }
    await tester.pumpAndSettle();
    expect(bridge.portReads, before + 1);
    expect(find.text('fixture rule · $_waiting'), findsOneWidget);
  });
}
