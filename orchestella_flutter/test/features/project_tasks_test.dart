import 'dart:async';
import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/data/services/workstation_tasks.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';
import '../helpers/workspace_finder.dart';

const _channel = MethodChannel('orchestella/workstation_tasks/v1');

Map<String, Object?> _row(
  String id, {
  String state = 'ready',
  bool pending = false,
  bool editable = true,
  bool preview = true,
}) => {
  'instanceId': id,
  'editorSupported': true,
  'canInspect': id == 'inst-debian',
  'relay': 'waiting',
  'service': 'installed',
  'project': {
    'name': '中文工作区',
    'mode': 'readOnly',
    'token': id == 'inst-debian' ? 'second' : 'first',
    'state': state,
    'editable': editable,
    'hasPreview': preview,
    'pendingWriteback': pending,
  },
};

void _host(Future<Object?> Function(MethodCall) handle) {
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  messenger.setMockMethodCallHandler(_channel, handle);
  addTearDown(() => messenger.setMockMethodCallHandler(_channel, null));
}

Future<GlobalKey> _show(
  WidgetTester t, {
  double scale = 1,
  Size size = const Size(760, 340),
  bool qemu = false,
}) async {
  await t.binding.setSurfaceSize(size);
  t.platformDispatcher.textScaleFactorTestValue = scale;
  addTearDown(t.platformDispatcher.clearTextScaleFactorTestValue);
  addTearDown(() => t.binding.setSurfaceSize(null));
  final snapshot = buildSampleSnapshot(
    highContrast: scale == 2,
    reduceMotion: true,
  );
  for (final guest in snapshot.instances.take(2)) {
    guest
      ..name = 'Debian 13'
      ..distroId = 'debian'
      ..engineId = 'user_mode_kernel'
      ..engineLabel = 'UML · 完整档';
  }
  snapshot.instances.first.hostname = 'dev-main';
  if (qemu) {
    snapshot.instances[1]
      ..engineId = 'software_virtualization'
      ..engineLabel = 'QEMU · arm64';
  }
  final key = GlobalKey();
  await t.pumpWidget(
    RepaintBoundary(
      key: key,
      child: OrchestellaFlutterApp(
        bridgeService: FakeWorkspaceBridgeService(initialSnapshot: snapshot),
      ),
    ),
  );
  await t.pumpAndSettle();
  return key;
}

Future<void> _capture(WidgetTester t, GlobalKey key, String name) async {
  final base = Platform.environment['ORCHESTELLA_UI_EVIDENCE_DIR'];
  if (base == null) return;
  await t.runAsync(() async {
    final layer =
        key.currentContext!.findRenderObject()! as RenderRepaintBoundary;
    final image = await layer.toImage(pixelRatio: 1.5);
    final data = await image.toByteData(format: ui.ImageByteFormat.png);
    image.dispose();
    final dir = Directory('$base/projects')..createSync(recursive: true);
    File('${dir.path}/$name.png').writeAsBytesSync(data!.buffer.asUint8List());
  });
}

Future<void> _tap(WidgetTester t, String key) async {
  final item = workspaceTarget(key);
  await Scrollable.ensureVisible(t.element(item), alignment: .3);
  await t.pumpAndSettle();
  await t.tap(item);
  await t.pumpAndSettle();
}

Future<void> _shortcut(WidgetTester t, LogicalKeyboardKey key) async {
  await t.sendKeyDownEvent(LogicalKeyboardKey.controlLeft);
  await t.sendKeyDownEvent(LogicalKeyboardKey.shiftLeft);
  await t.sendKeyEvent(key);
  await t.sendKeyUpEvent(LogicalKeyboardKey.shiftLeft);
  await t.sendKeyUpEvent(LogicalKeyboardKey.controlLeft);
  await t.pumpAndSettle();
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  test('a progress event never settles installation and no failed task retries itself', () async {
    final tasks = WorkstationTasks();
    addTearDown(tasks.dispose);
    final pending = Completer<CreateInstanceResultData>();
    var calls = 0;
    final receipt = tasks.observeInstall('debian', () {
      calls++;
      return pending.future;
    });
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    await messenger.handlePlatformMessage(
      _channel.name,
      const StandardMethodCodec().encodeMethodCall(
        const MethodCall('deployment', {'phase': 'Fetching', 'percent': 100}),
      ),
      (_) {},
    );
    expect(tasks.install!.text, contains('下载镜像 100%'));
    expect(tasks.install!.busy, isTrue);
    expect(tasks.retryDistro, isNull);
    pending.complete(
      CreateInstanceResultData(
        requestId: 'current',
        status: CommandStatus.failed,
        retryable: true,
        message: 'provider/private',
      ),
    );
    await receipt;
    expect(tasks.install!.busy, isFalse);
    expect(tasks.install!.text, contains('上次进度 · 下载镜像 100%'));
    expect(tasks.install!.text, isNot(contains('provider/private')));
    expect(tasks.retryDistro, 'debian');
    expect(calls, 1);
  });

  testWidgets(
    'same-name cold project carries only its own identity at 2x in landscape',
    (t) async {
      final opened = <Object?>[];
      _host((call) async {
        if (call.method == 'read') {
          return [_row('inst-ubuntu'), _row('inst-debian')];
        }
        if (call.method == 'openProject') {
          opened.add(call.arguments);
          return 'changed';
        }
        return null;
      });
      final key = await _show(t, scale: 2);
      await _capture(t, key, 'landscape');
      expect(find.text('中文工作区'), findsNWidgets(2));
      expect(
        find.textContaining('Debian 13 · debian-lab · 手机原件只读'),
        findsOneWidget,
      );
      expect(find.textContaining('不会写回手机原件'), findsNWidgets(2));
      expect(find.text('网络 · 中继未就绪'), findsOneWidget);
      expect(find.text('服务 · 未启动'), findsOneWidget);
      expect(find.text('编辑器 · 打开时验证'), findsOneWidget);
      expect(
        t.getSize(workspaceTarget('project_open_inst-debian')).height,
        greaterThanOrEqualTo(48),
      );
      await _tap(t, 'project_open_inst-debian');
      expect(opened, [
        {'instanceId': 'inst-debian', 'projectToken': 'second', 'start': true},
      ]);
      expect(find.textContaining('项目或授权已变更'), findsOneWidget);
      expect(find.textContaining('second'), findsNothing);
      expect(t.takeException(), isNull);
    },
  );

  testWidgets(
    'pending writeback and revoked access refuse open and retain task after Escape',
    (t) async {
      final calls = <String>[];
      _host((call) async {
        calls.add(call.method);
        return [
          _row('inst-ubuntu', pending: true, state: 'volumeChanged'),
          _row('inst-debian', state: 'revoked'),
        ];
      });
      final key = await _show(t, scale: 2);
      expect(workspaceTarget('project_open_inst-ubuntu'), findsNothing);
      expect(workspaceTarget('project_open_inst-debian'), findsNothing);
      expect(find.textContaining('授权已失效'), findsOneWidget);
      expect(find.textContaining('请先核对原卷'), findsOneWidget);
      expect(find.textContaining('检查手机写入进度'), findsNothing);
      await t.sendKeyEvent(LogicalKeyboardKey.tab);
      await t.pumpAndSettle();
      await _shortcut(t, LogicalKeyboardKey.keyO);
      expect(calls, isNot(contains('openProject')));
      await _shortcut(t, LogicalKeyboardKey.keyJ);
      expect(find.text('写回未完成'), findsOneWidget);
      await _capture(t, key, 'pending');
      await t.sendKeyEvent(LogicalKeyboardKey.escape);
      await t.pumpAndSettle();
      await _tap(t, 'workspace_tasks');
      expect(find.text('写回未完成'), findsOneWidget);
      expect(t.takeException(), isNull);
    },
  );

  testWidgets(
    'private roots can open without preview while old roots stay in the terminal',
    (t) async {
      _host(
        (call) async => [
          _row('inst-ubuntu', editable: false),
          _row('inst-debian', preview: false),
        ],
      );
      await _show(t);
      expect(workspaceTarget('project_open_inst-ubuntu'), findsNothing);
      expect(workspaceTarget('project_terminal_inst-ubuntu'), findsOneWidget);
      expect(workspaceTarget('project_open_inst-debian'), findsOneWidget);
      expect(find.text('服务已停止时，请在编辑器中确认启动。'), findsOneWidget);
    },
  );

  testWidgets('more than two project rows expand without shifting the active target', (t) async {
    _host((call) async => [
      _row('inst-alpine', editable: false),
      _row('inst-debian'),
      _row('inst-ubuntu'),
    ]);
    await _show(t);
    expect(find.text('中文工作区'), findsNWidgets(2));
    expect(workspaceTarget('project_open_inst-ubuntu'), findsOneWidget);
    await _tap(t, 'project_expand');
    expect(find.text('中文工作区'), findsNWidgets(3));
    await _tap(t, 'project_expand');
    expect(find.text('中文工作区'), findsNWidgets(2));
  });

  testWidgets(
    'project shortcut is single flight and leaving invalidates foreground navigation',
    (t) async {
      final reply = Completer<String>();
      final actions = <String>[];
      _host((call) async {
        if (call.method == 'read') return [_row('inst-ubuntu')];
        actions.add(call.method);
        if (call.method != 'openProject') return null;
        expect(call.arguments, {
          'instanceId': 'inst-ubuntu',
          'projectToken': 'first',
          'start': false,
        });
        return reply.future;
      });
      final key = await _show(t, size: const Size(400, 840));
      await _capture(t, key, 'portrait');
      await _shortcut(t, LogicalKeyboardKey.keyO);
      await _shortcut(t, LogicalKeyboardKey.keyO);
      await _shortcut(t, LogicalKeyboardKey.keyJ);
      expect(actions, ['openProject', 'leave']);
      reply.complete('left');
      await t.pumpAndSettle();
      expect(find.textContaining('已离开项目入口'), findsOneWidget);
    },
  );

  test(
    'stale samples cannot restore a revoked project or an old service state',
    () async {
      final tasks = WorkstationTasks();
      addTearDown(tasks.dispose);
      final old = Completer<Object?>();
      var first = true;
      _host((call) async {
        if (call.method == 'sample') return old.future;
        final state = first ? 'ready' : 'revoked';
        first = false;
        return [_row('inst-ubuntu', state: state)];
      });
      await tasks.refresh();
      final pending = tasks.sample(buildSampleSnapshot().instances);
      await tasks.refresh();
      old.complete({
        'inst-ubuntu': {'relay': 'ready', 'service': 'verified'},
      });
      await pending;
      expect(tasks.status('inst-ubuntu')!.project!.state, 'revoked');
      expect(tasks.status('inst-ubuntu')!.service, 'installed');
    },
  );

  testWidgets(
    'service recovery opens code-server status for the project owner without a mutation',
    (t) async {
      _host((call) async => [_row('inst-ubuntu')..['service'] = 'repair']);
      const service = MethodChannel('orchestella/guest_desktop/v1');
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      final calls = <String>[];
      messenger.setMockMethodCallHandler(service, (call) async {
        calls.add(call.method);
        if (call.method != 'STATUS') return null;
        expect(call.arguments['instanceId'], 'inst-ubuntu');
        expect(call.arguments['profile'], 'code-server');
        return {
          'instanceId': 'inst-ubuntu',
          'profile': 'code-server',
          'profiles': ['code-server'],
          'sessionGeneration': 'boot',
          'state': 'failed',
          'recovery': true,
          'reason': 'editor-upgrade-required',
          'actions': ['INSTALL'],
        };
      });
      addTearDown(() => messenger.setMockMethodCallHandler(service, null));
      await _show(t, size: const Size(400, 800));
      await _tap(t, 'project_service_inst-ubuntu');
      expect(calls, ['STATUS']);
      expect(find.text('修复编辑器服务'), findsOneWidget);
      expect(find.textContaining('旧版编辑器服务需要修复'), findsOneWidget);
      await t.pumpWidget(const SizedBox.shrink());
    },
  );

  test(
    'a pending reread excludes sampling the previous list even on failure',
    () async {
      final tasks = WorkstationTasks();
      addTearDown(tasks.dispose);
      final read = Completer<Object?>();
      final seen = <String>[];
      _host((call) async {
        seen.add(call.method);
        if (seen.length == 1) return [_row('inst-ubuntu')];
        if (call.method == 'read') return read.future;
        return {
          'inst-ubuntu': {'service': 'verified'},
        };
      });
      await tasks.refresh();
      final reading = tasks.refresh();
      await tasks.sample(buildSampleSnapshot().instances);
      read.completeError(PlatformException(code: 'BUSY'));
      await reading;
      expect(seen, ['read', 'read']);
      expect(tasks.status('inst-ubuntu'), isNull);
    },
  );

  testWidgets(
    'update displays differences and requires a fresh explicit confirmation',
    (t) async {
      var checks = 0;
      final applied = <Object?>[];
      _host((call) async {
        if (call.method == 'read') return [_row('inst-debian')];
        if (call.method == 'inspect') {
          return {
            'instanceId': 'inst-debian',
            'state': 'AVAILABLE',
            'ticket': 'review-${++checks}',
            'current': '7a86441877ff2488d70eae172c083bc49e549c782ca7833ebd23a6530c1c9068',
            'target': '677ddab17263e37b5165ec7007c5fe4c1826422a472c7512bb0bfeceb3be4e76',
            'files': ['profilectl.py', 'feature-bundle-version'],
          };
        }
        if (call.method == 'apply') {
          applied.add(call.arguments);
          throw PlatformException(code: 'IO', message: 'private/path');
        }
        return null;
      });
      final key = await _show(t);
      await _tap(t, 'project_detail_inst-debian');
      await _tap(t, 'component_inspect');
      expect(find.text('profilectl.py').hitTestable(), findsOneWidget);
      expect(find.text('feature-bundle-version').hitTestable(), findsOneWidget);
      expect(
        find.descendant(
          of: workspaceTarget('component_review_scroll'),
          matching: find.textContaining('debian-lab · UML · 完整档'),
        ),
        findsOneWidget,
      );
      await _capture(t, key, 'confirm');
      await t.sendKeyEvent(LogicalKeyboardKey.pageDown);
      await t.pumpAndSettle();
      expect(find.textContaining('目标 SHA-256').hitTestable(), findsOneWidget);
      await _capture(t, key, 'confirm-end');
      await _tap(t, 'component_cancel');
      expect(applied, isEmpty);
      await _tap(t, 'component_inspect');
      await _tap(t, 'component_apply');
      expect(applied, [
        {'instanceId': 'inst-debian', 'ticket': 'review-2'},
      ]);
      expect(find.textContaining('private/path'), findsNothing);
      await _tap(t, 'detail_tasks');
      expect(find.textContaining('勿重复更新'), findsOneWidget);
      expect(applied, hasLength(1));
    },
  );

  testWidgets(
    'QEMU has no UML component update even if a stale inspection was offered',
    (t) async {
      _host((call) async {
        expect(call.method, 'read');
        return [_row('inst-debian')..['editorSupported'] = false];
      });
      final key = await _show(t, qemu: true);
      expect(workspaceTarget('project_open_inst-debian'), findsNothing);
      await _tap(t, 'project_detail_inst-debian');
      expect(workspaceTarget('component_inspect'), findsNothing);
      await _capture(t, key, 'qemu');
    },
  );

  test('leaving invalidates an inspection and a consumed ticket cannot be replayed', () async {
    final tasks = WorkstationTasks();
    addTearDown(tasks.dispose);
    var applied = 0;
    const id = 'inst-debian';
    _host((call) async {
      if (call.method == 'read') return [_row(id)];
      if (call.method == 'inspect') {
        return {
          'instanceId': id,
          'state': 'AVAILABLE',
          'files': ['profilectl'],
          'ticket': 'once',
          'current': 'a',
          'target': 'b',
        };
      }
      if (call.method == 'apply') applied++;
      return null;
    });
    await tasks.refresh();
    final stale = await tasks.components(id);
    expect(stale, isNotNull);
    await tasks.leaveProject();
    await tasks.components(id, review: stale);
    expect(applied, 0);
    final fresh = await tasks.components(id);
    await tasks.components(id, review: fresh);
    await tasks.components(id, review: fresh);
    expect(applied, 1);
  });
}
