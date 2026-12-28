import 'dart:async';

import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/backdrop/workbench_backdrop.dart';
import 'package:orchestella_flutter/ui/core/icons/orchestella_icon_assets.g.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';
import '../helpers/workspace_finder.dart';

const _id = 'inst-debian';
const _waiting = '已保存，启动会话后应用';
const _applied = '已在当前会话生效';

class _LifecycleBridge extends FakeWorkspaceBridgeService {
  _LifecycleBridge(this.engine, {WorkspaceSnapshot? snapshot})
    : super(
        initialSnapshot: snapshot ?? buildSampleSnapshot(reduceMotion: true),
      ) {
    move(InstanceStatus.stopped);
  }

  final String engine;
  int portReads = 0;
  bool failPortRead = false;
  Completer<void>? delayNextPortRead;
  final stopRequests = <CommandRequest>[];
  final starts = <CommandRequest>[];
  final restarts = <CommandRequest>[];
  Completer<WorkspaceSnapshot>? holdRefresh;
  bool earlyStopFailure = false;
  String earlyMessage = '控制通道未就绪';

  @override
  Future<CommandResult> startInstance(CommandRequest request) async {
    starts.add(request);
    return _accepted('正在启动实例…')..requestId = request.requestId;
  }

  @override
  Future<WorkspaceSnapshot> refreshWorkspace() =>
      holdRefresh?.future ?? super.refreshWorkspace();

  @override
  Future<CommandResult> restartInstance(CommandRequest request) {
    restarts.add(request);
    return super.restartInstance(request);
  }

  void finishRestart({bool failed = false}) {
    pushCommandEvent(
      CommandResult(
        requestId: restarts.last.requestId,
        status: failed ? CommandStatus.failed : CommandStatus.completed,
        resultingVersion: currentSnapshot.version + 1,
        errorCode: failed ? 'RESTART_FAILED' : null,
        message: failed ? '旧会话仍在运行' : null,
        retryable: failed,
      ),
    );
  }

  void failStop(String requestId, String message) {
    pushCommandEvent(
      CommandResult(
        requestId: requestId,
        status: CommandStatus.failed,
        resultingVersion: currentSnapshot.version,
        errorCode: 'STOP_FAILED',
        message: message,
        retryable: true,
      ),
    );
  }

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
    stopRequests.add(request);
    if (earlyStopFailure) failStop(request.requestId, earlyMessage);
    return _accepted('已发送正常关机请求')..requestId = request.requestId;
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
    if (failPortRead) throw StateError('fixture unavailable');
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

  for (final mode in ['OLED', 'wallpaper', 'contrast']) {
    testWidgets(
      'home receipt has one live region and readable contrast on $mode',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));
        final wallpaper = mode == 'wallpaper';
        final bridge = _LifecycleBridge(
          'qemu',
          snapshot: buildSampleSnapshot(
            themeId: 'mascot-dark',
            isDark: true,
            pureBlack: mode == 'OLED',
            highContrast: mode == 'contrast',
            backgroundUri: wallpaper ? 'content://example/preview.png' : null,
            surfaceOpacityPercent: wallpaper ? 84 : 100,
            glassTier: GlassTierValue.full,
            reduceMotion: true,
          ),
        );
        await tester.pumpWidget(
          OrchestellaFlutterApp(
            bridgeService: bridge,
            previewWallpaperAsset: wallpaper
                ? OrchestellaIconAssets.mascotOriginal
                : null,
          ),
        );
        await tester.pumpAndSettle();
        if (wallpaper) {
          expect(
            tester
                .widget<OpticalWorkbenchBackdrop>(
                  find.byType(OpticalWorkbenchBackdrop),
                )
                .mode,
            OpticalBackdropMode.wallpaper,
          );
          expect(
            find.descendant(
              of: find.byType(OpticalWorkbenchBackdrop),
              matching: find.byType(Image),
            ),
            findsWidgets,
          );
        }
        await tap(tester, 'secondary_stop_btn');
        final request = bridge.stopRequests.single;
        const message = '发送停止指令时发生读写异常（错误码：STOP_IO）';
        bridge.failStop(request.requestId, message);
        bridge.pushHostSnapshot(
          copySnapshot(
            bridge.currentSnapshot,
            lastError: BridgeError(
              code: 'STOP_FAILED',
              instanceId: request.instanceId,
              message: message,
              retryable: true,
            ),
          ),
        );
        await tester.pumpAndSettle();
        expect(find.bySemanticsLabel(RegExp('STOP_IO')), findsOneWidget);
        expect(find.text(message), findsOneWidget);
        await expectLater(tester, meetsGuideline(textContrastGuideline));
        bridge.move(InstanceStatus.stopped, instanceId: request.instanceId);
        bridge.failStop(request.requestId, '迟到的 STOP_IO');
        await tester.pumpAndSettle();
        expect(find.bySemanticsLabel(RegExp('STOP_IO')), findsNothing);
      },
    );
  }

  testWidgets('guest shutdown removes the launch live region across switches', (
    tester,
  ) async {
    final bridge = _LifecycleBridge('qemu');
    void select(String id) => bridge.pushHostSnapshot(
      copySnapshot(bridge.currentSnapshot, activeInstanceId: id),
    );
    select(_id);
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
    await tap(tester, 'primary_cta_btn');
    bridge.move(InstanceStatus.running);
    await tester.pumpAndSettle();
    const success = '实例已启动运行';
    expect(find.text(success), findsOneWidget);
    expect(find.bySemanticsLabel(RegExp(success)), findsOneWidget);
    final oldBoot = bridge.currentSnapshot;
    select('inst-ubuntu');
    await tester.pumpAndSettle();
    expect(find.text(success), findsNothing);
    bridge.move(InstanceStatus.stopped);
    select(_id);
    bridge.pushHostSnapshot(oldBoot);
    await tester.pumpAndSettle();
    expect(find.text('启动实例'), findsOneWidget);
    expect(find.text(success), findsNothing);
    expect(find.bySemanticsLabel(RegExp(success)), findsNothing);
  });

  testWidgets(
    'detail retry retains STOP_IO before acceptance and ignores old errors',
    (tester) async {
      final bridge = await open(tester, 'qemu');
      bridge.move(InstanceStatus.running);
      await tester.pumpAndSettle();
      await tap(tester, 'detail_stop_btn');
      final first = bridge.stopRequests.single.requestId;
      bridge.failStop(first, '等待停止超时（错误码：STOP_TIMEOUT）');
      await tester.pumpAndSettle();
      expect(find.textContaining('STOP_TIMEOUT'), findsOneWidget);
      bridge
        ..earlyStopFailure = true
        ..earlyMessage = '关机通信失败（错误码：STOP_IO）';
      await tap(tester, 'detail_stop_btn');
      expect(find.textContaining('STOP_IO'), findsOneWidget);
      expect(find.textContaining('STOP_TIMEOUT'), findsNothing);
      expect(find.textContaining('已发送正常关机请求'), findsNothing);
      bridge.failStop(first, '旧请求');
      bridge.move(InstanceStatus.stopped, instanceId: 'inst-ubuntu');
      await tester.pumpAndSettle();
      expect(find.bySemanticsLabel(RegExp('STOP_IO')), findsOneWidget);
      expect(find.bySemanticsLabel(RegExp('旧请求|STOP_TIMEOUT')), findsNothing);
      await tap(tester, 'detail_stop_btn');
      expect(bridge.stopRequests, hasLength(3));
    },
  );

  testWidgets('an unrelated failure cannot settle the current detail retry', (
    tester,
  ) async {
    final bridge = await open(tester, 'qemu');
    bridge.move(InstanceStatus.running);
    await tester.pumpAndSettle();
    await tap(tester, 'detail_stop_btn');
    final id = bridge.stopRequests.single.requestId;
    bridge.failStop('unrelated', '别的实例');
    bridge.failStop(id, '控制通道失败（错误码：STOP_IO）');
    await tester.pumpAndSettle();
    expect(find.textContaining('别的实例'), findsNothing);
    expect(find.textContaining('STOP_IO'), findsOneWidget);
  });

  testWidgets(
    'list stop failure stays with its request and never marks the guest stopped',
    (tester) async {
      final bridge = _LifecycleBridge('qemu')..move(InstanceStatus.running);
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      await tap(tester, 'dock_item_instances');
      await tap(tester, 'instance_stop_btn_$_id');
      final first = bridge.stopRequests.single;
      expect(workspaceTarget('instance_stop_pending_$_id'), findsOneWidget);
      bridge.failStop('unrelated', '来自别的请求');
      await tester.pumpAndSettle();
      expect(find.textContaining('来自别的请求'), findsNothing);
      bridge.failStop(first.requestId, '等待实例停止超时（错误码：STOP_TIMEOUT）');
      await tester.pumpAndSettle();
      expect(workspaceTarget('instance_stop_pending_$_id'), findsNothing);
      expect(
        find.descendant(
          of: workspaceTarget('instance_card_$_id'),
          matching: find.textContaining('STOP_TIMEOUT'),
        ),
        findsOneWidget,
      );
      expect(workspaceTarget('instance_stop_btn_$_id'), findsOneWidget);
      expect(bridge.stopInstanceCalls, [_id]);
      await tap(tester, 'instance_stop_btn_$_id');
      expect(find.textContaining('STOP_TIMEOUT'), findsNothing);
      bridge.failStop(first.requestId, '旧请求');
      await tester.pumpAndSettle();
      expect(find.textContaining('旧请求'), findsNothing);
      bridge.failStop(bridge.stopRequests.last.requestId, '控制通道未就绪');
      await tester.pumpAndSettle();
      expect(find.textContaining('控制通道未就绪'), findsOneWidget);
      bridge.move(InstanceStatus.stopped);
      await tester.pumpAndSettle();
      expect(find.textContaining('控制通道未就绪'), findsNothing);
      expect(workspaceTarget('instance_stop_pending_$_id'), findsNothing);
      expect(bridge.stopInstanceCalls, [_id, _id]);
    },
  );

  testWidgets('same-frame start failures appear only on their own cards', (
    tester,
  ) async {
    await tester.binding.setSurfaceSize(const Size(940, 1040));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    final bridge = _LifecycleBridge('qemu')
      ..move(InstanceStatus.stopped, instanceId: 'inst-ubuntu');
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
    await tap(tester, 'dock_item_instances');
    const ids = [_id, 'inst-ubuntu'];
    for (final id in ids) {
      await tap(tester, 'instance_primary_$id');
    }
    expect(bridge.starts, hasLength(2));
    for (final request in bridge.starts.reversed) {
      bridge.pushCommandEvent(
        CommandResult(
          requestId: request.requestId,
          status: CommandStatus.failed,
          errorCode: 'START_FAILED',
          resultingVersion: bridge.currentSnapshot.version + 1,
          message: '启动失败 ${request.instanceId}',
          retryable: true,
        ),
      );
    }
    await tester.pumpAndSettle();
    for (final id in ids) {
      expect(
        find.descendant(
          of: workspaceTarget('instance_card_$id'),
          matching: find.text('启动失败 $id'),
        ),
        findsOneWidget,
      );
    }
  });

  testWidgets('temporary list omissions preserve two delayed stop errors', (
    tester,
  ) async {
    await tester.binding.setSurfaceSize(const Size(940, 1040));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    final bridge = _LifecycleBridge('qemu')..move(InstanceStatus.running);
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
    await tap(tester, 'dock_item_instances');
    const ids = [_id, 'inst-ubuntu'];
    for (final id in ids) {
      await tap(tester, 'instance_stop_btn_$id');
    }
    final guests = bridge.currentSnapshot.instances;
    bridge.pushHostSnapshot(
      copySnapshot(bridge.currentSnapshot, instances: []),
    );
    await tester.pumpAndSettle();
    bridge.pushHostSnapshot(
      copySnapshot(bridge.currentSnapshot, instances: guests),
    );
    await tester.pumpAndSettle();
    for (final request in bridge.stopRequests) {
      bridge.failStop(request.requestId, 'STOP_IO ${request.instanceId}');
    }
    await tester.pumpAndSettle();
    for (final id in ids) {
      expect(
        find.descendant(
          of: workspaceTarget('instance_card_$id'),
          matching: find.text('STOP_IO $id'),
        ),
        findsOneWidget,
      );
    }
  });

  testWidgets('two stop failures before a frame reach both cards', (
    tester,
  ) async {
    await tester.binding.setSurfaceSize(const Size(940, 1040));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    final bridge = _LifecycleBridge('qemu')..move(InstanceStatus.running);
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
    await tap(tester, 'dock_item_instances');
    const ids = [_id, 'inst-ubuntu'];
    for (final id in ids) {
      await tap(tester, 'instance_stop_btn_$id');
      expect(workspaceTarget('instance_stop_pending_$id'), findsOneWidget);
    }
    // Deliberately do not pump between native events. Flutter can coalesce
    // both notifications into the same rebuild.
    for (final request in bridge.stopRequests) {
      bridge.failStop(request.requestId, '停止未确认 ${request.instanceId}');
    }
    await tester.pumpAndSettle();
    for (final id in ids) {
      expect(workspaceTarget('instance_stop_pending_$id'), findsNothing);
      expect(find.bySemanticsLabel(RegExp('停止未确认 $id')), findsOneWidget);
      expect(
        find.descendant(
          of: workspaceTarget('instance_card_$id'),
          matching: find.textContaining('停止未确认 $id'),
        ),
        findsOneWidget,
      );
    }
    expect(bridge.stopInstanceCalls, ids);
    await tap(tester, 'dock_item_workstation');
    expect(find.textContaining('停止未确认 inst-ubuntu'), findsOneWidget);
    expect(find.textContaining('停止未确认 $_id'), findsNothing);
    bridge.pushHostSnapshot(
      copySnapshot(
        bridge.currentSnapshot,
        lastError: BridgeError(
          code: 'STOP_FAILED',
          message: '其他实例停止失败',
          instanceId: _id,
          retryable: true,
        ),
      ),
    );
    bridge.failStop(bridge.stopRequests.first.requestId, '重复错误');
    await tester.pumpAndSettle();
    expect(find.bySemanticsLabel(RegExp('重复错误|其他实例停止失败')), findsNothing);
    expect(find.textContaining('停止未确认 inst-ubuntu'), findsOneWidget);
  });

  testWidgets('menu stop keeps a failure delivered before the accepted reply', (
    tester,
  ) async {
    final bridge = _LifecycleBridge('qemu')
      ..move(InstanceStatus.running)
      ..earlyStopFailure = true;
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
    await tap(tester, 'dock_item_instances');
    await tap(tester, 'instance_more_$_id');
    await tap(tester, 'menu_action_stop');
    expect(find.textContaining('控制通道未就绪'), findsOneWidget);
    expect(find.textContaining('已发送正常关机请求'), findsNothing);
    final dismiss = find.descendant(
      of: workspaceTarget('instance_stop_error_$_id'),
      matching: find.byTooltip('关闭提示'),
    );
    await tester.ensureVisible(dismiss);
    await tester.tap(dismiss);
    await tester.pumpAndSettle();
    expect(find.textContaining('控制通道未就绪'), findsNothing);
    await tap(tester, 'dock_item_workstation');
    await tap(tester, 'dock_item_instances');
    expect(find.textContaining('控制通道未就绪'), findsNothing);
  });

  testWidgets('paused UML SSH has a recovery hint and no stale command', (
    tester,
  ) async {
    final bridge = await open(tester, 'user_mode_kernel');
    expect(workspaceTarget('detail_local_editor_btn'), findsNothing);
    bridge.move(InstanceStatus.running);
    bridge.portForwards[_id]!.single
      ..guestPort = 22
      ..enabled = false
      ..statusLabel = '本次会话已暂停，重启后自动恢复';
    await tester.pumpAndSettle();
    await tap(tester, 'detail_tab_network');
    expect(find.textContaining('已保存本机 SSH 转发'), findsOneWidget);
    expect(find.textContaining('尚未配置本机 SSH'), findsNothing);
    expect(find.textContaining('ssh -p 39222'), findsNothing);
    bridge.portForwards[_id]!.single
      ..enabled = true
      ..statusLabel = _applied;
    await tap(tester, 'detail_refresh_ports_btn');
    expect(find.textContaining('ssh -p 39222'), findsOneWidget);
    expect(find.textContaining('核对主机密钥'), findsWidgets);
    bridge.failPortRead = true;
    await tap(tester, 'detail_copy_ssh_btn');
    expect(find.textContaining('未能核对或复制 SSH 命令'), findsOneWidget);
    bridge.failPortRead = false;
    bridge.portForwards[_id]!.single.enabled = false;
    await tap(tester, 'detail_copy_ssh_btn');
    expect(find.textContaining('SSH 转发已变化'), findsOneWidget);
    expect(find.textContaining('ssh -p 39222'), findsNothing);
    for (final rule in [
      PortForwardRuleData.decode(bridge.portForwards[_id]!.single.encode())
        ..protocol = PortProtocolValue.udp,
      PortForwardRuleData.decode(bridge.portForwards[_id]!.single.encode())
        ..bindAddress = '0.0.0.0'
        ..lanExposed = true,
      PortForwardRuleData.decode(bridge.portForwards[_id]!.single.encode())
        ..instanceId = 'another',
    ]) {
      bridge.portForwards[_id] = [rule..enabled = true];
      await tap(tester, 'detail_refresh_ports_btn');
      expect(find.textContaining('尚未配置本机 SSH'), findsOneWidget);
      expect(find.textContaining('ssh -p 39222'), findsNothing);
    }
  });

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

  testWidgets(
    'list stop remains visible in detail when a background read fails',
    (tester) async {
      final bridge = _LifecycleBridge('qemu')..move(InstanceStatus.running);
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      await tap(tester, 'dock_item_instances');
      await tap(tester, 'instance_stop_btn_$_id');
      await tap(tester, 'instance_detail_btn_$_id');
      bridge.failStop(bridge.stopRequests.single.requestId, '停止失败 STOP_IO');
      await tester.pumpAndSettle();
      expect(find.bySemanticsLabel(RegExp('STOP_IO')), findsOneWidget);
      bridge
        ..failPortRead = true
        ..earlyMessage = '再次失败 STOP_IO'
        ..earlyStopFailure = true;
      await tap(tester, 'detail_stop_btn');
      expect(find.text('再次失败 STOP_IO'), findsOneWidget);
      expect(find.text('停止失败 STOP_IO'), findsNothing);
    },
  );

  for (final detail in [true, false]) {
    testWidgets(
      'dismissed STOP_IO stays dismissed across snapshots, detail = $detail',
      (tester) async {
        const id = 'inst-ubuntu';
        final bridge = _LifecycleBridge('qemu');
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();
        await tap(tester, 'dock_item_instances');
        if (detail) await tap(tester, 'instance_detail_btn_$id');
        await tap(tester, detail ? 'detail_stop_btn' : 'instance_stop_btn_$id');
        void publish() => bridge.pushHostSnapshot(
          copySnapshot(
            bridge.currentSnapshot,
            lastError: BridgeError(
              instanceId: id,
              code: 'STOP_FAILED',
              message: '通信故障 STOP_IO',
              retryable: true,
            ),
          ),
        );
        bridge.failStop(bridge.stopRequests.single.requestId, '通信故障 STOP_IO');
        publish();
        await tester.pumpAndSettle();
        final close = find.byTooltip('关闭提示').first;
        await tester.ensureVisible(close);
        await tester.pumpAndSettle();
        await tester.tap(close);
        await tester.pumpAndSettle();
        if (detail) await tap(tester, 'instance_detail_back_btn');
        await tap(tester, 'dock_item_workstation');
        publish();
        await tester.pumpAndSettle();
        expect(find.bySemanticsLabel(RegExp('STOP_IO')), findsNothing);
        expect(workspaceTarget('host_error_banner'), findsNothing);
        await tap(tester, 'secondary_stop_btn');
        bridge.failStop(bridge.stopRequests.last.requestId, '通信故障 STOP_IO');
        publish();
        await tester.pumpAndSettle();
        expect(find.bySemanticsLabel(RegExp('STOP_IO')), findsOneWidget);
      },
    );
  }

  testWidgets(
    'terminal handoff expires on resume before the delayed shutdown snapshot',
    (tester) async {
      final bridge = _LifecycleBridge('qemu');
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      await tap(tester, 'primary_cta_btn');
      expect(bridge.openTerminalCalls, ['inst-ubuntu']);
      final held = bridge.holdRefresh = Completer<WorkspaceSnapshot>();
      for (final state in [
        AppLifecycleState.inactive,
        AppLifecycleState.hidden,
        AppLifecycleState.paused,
        AppLifecycleState.hidden,
        AppLifecycleState.inactive,
        AppLifecycleState.resumed,
      ]) {
        tester.binding.handleAppLifecycleStateChanged(state);
      }
      await tester.pump();
      expect(find.bySemanticsLabel(RegExp('已打开原生终端')), findsNothing);
      final oldBoot = bridge.currentSnapshot;
      bridge.move(InstanceStatus.stopped, instanceId: 'inst-ubuntu');
      held.complete(oldBoot);
      for (final id in [_id, 'inst-ubuntu']) {
        bridge.pushHostSnapshot(
          copySnapshot(bridge.currentSnapshot, activeInstanceId: id),
        );
        await tester.pumpAndSettle();
        expect(find.textContaining('已打开原生终端'), findsNothing);
      }
    },
  );

  testWidgets(
    'running previous boot cannot settle a failed restart after another command',
    (tester) async {
      final bridge = await open(tester, 'uml');
      bridge.move(InstanceStatus.running);
      await tester.pumpAndSettle();
      await tap(tester, 'detail_restart_btn');
      bridge.move(InstanceStatus.running);
      await tester.pumpAndSettle();
      expect(find.text('实例已重新启动'), findsNothing);
      bridge.finishRestart(failed: true);
      bridge.move(InstanceStatus.stopping, instanceId: 'inst-ubuntu');
      await tester.pumpAndSettle();
      expect(find.text('旧会话仍在运行'), findsOneWidget);
      expect(find.text('实例已重新启动'), findsNothing);
    },
  );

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
    bridge.finishRestart();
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
