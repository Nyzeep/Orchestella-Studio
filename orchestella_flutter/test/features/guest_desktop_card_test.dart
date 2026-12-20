import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/features/settings/guest_desktop_card.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';
import '../helpers/workspace_finder.dart';

const _channel = MethodChannel('orchestella/guest_desktop/v1');

class _Host {
  final calls = <MethodCall>[];
  final responses = <Object>[];
  int leaves = 0;

  void attach(WidgetTester tester) {
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(_channel, (call) async {
      if (call.method == 'leave') {
        leaves++;
        return null;
      }
      calls.add(call);
      final args = call.arguments as Map;
      if (call.method == 'DRAFT') {
        return {'instanceId': args['instanceId'], 'drafted': true};
      }
      final next = responses.removeAt(0);
      if (next is PlatformException) throw next;
      return {
        'instanceId': args['instanceId'],
        'profile': args['profile'],
        'sessionGeneration': 'boot-a',
        ...await Future.value(next) as Map,
      };
    });
    addTearDown(() => messenger.setMockMethodCallHandler(_channel, null));
    addTearDown(() => tester.binding.setSurfaceSize(null));
  }

  List<String> get methods => calls.map((c) => c.method).toList();
}

Future<void> _tap(WidgetTester tester, String key) async {
  final target = workspaceTarget(key);
  await tester.ensureVisible(target);
  await tester.pumpAndSettle();
  await tester.tap(target);
  await tester.pumpAndSettle();
}

Future<void> _tick(WidgetTester tester) async {
  await tester.pump(const Duration(milliseconds: 2600));
  await tester.pumpAndSettle();
}

Future<void> _mount(
  WidgetTester tester, {
  String id = 'guest',
  bool dark = true,
}) async {
  await tester.binding.setSurfaceSize(const Size(320, 640));
  await tester.pumpWidget(
    MaterialApp(
      home: OpticalTheme(
        data: dark
            ? OpticalThemeData.darkDefault()
            : OpticalThemeData.lightDefault(),
        reduceMotion: true,
        child: Scaffold(
          body: MediaQuery(
            data: const MediaQueryData(textScaler: TextScaler.linear(1.5)),
            child: SingleChildScrollView(
              padding: const EdgeInsets.all(16),
              child: GuestDesktopCard(instanceId: id, instanceName: '测试实例'),
            ),
          ),
        ),
      ),
    ),
  );
  await tester.pumpAndSettle();
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  testWidgets(
    'settings tracks one guest from install to first frame, stop and restart',
    (tester) async {
      final host = _Host()..attach(tester);
      host.responses.addAll([
        {
          'state': 'planned',
          'actions': ['INSTALL'],
        },
        {
          'state': 'installing',
          'phase': 'packages',
          'actions': ['CANCEL'],
        },
        {
          'state': 'installed',
          'versions': 'labwc 0.8.3',
          'actions': ['START'],
        },
        {
          'state': 'starting',
          'phase': 'guest-capture',
          'actions': ['CANCEL'],
        },
        {
          'state': 'awaiting-frame',
          'actions': ['ENABLE_OPEN', 'STOP'],
        },
        {
          'state': 'awaiting-frame',
          'actions': ['OPEN', 'STOP'],
        },
        {
          'state': 'ready',
          'actions': ['OPEN', 'STOP'],
        },
        {'state': 'starting', 'phase': 'stop'},
        {
          'state': 'installed',
          'phase': 'stopped',
          'actions': ['START'],
        },
      ]);
      await tester.binding.setSurfaceSize(const Size(412, 892));
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(
          activeInstanceId: 'inst-debian',
          reduceMotion: true,
        ),
      );
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      await _tap(tester, 'dock_item_config');
      await _tap(tester, 'settings_nav_guest_features');
      expect(find.text('Wayland 桌面'), findsOneWidget);
      expect(workspaceTarget('guest_copy_toolchain_btn'), findsOneWidget);
      expect(workspaceTarget('guest_open_editor_btn'), findsOneWidget);
      await _tap(tester, 'guest_feature_INSTALL');
      await _tap(tester, 'confirm_dialog_cancel_btn');
      expect(host.methods, ['STATUS']);
      await _tap(tester, 'guest_feature_INSTALL');
      await _tap(tester, 'confirm_dialog_confirm_btn');
      expect(find.textContaining('下载并安装'), findsOneWidget);
      bridge.pushHostSnapshot(
        buildSampleSnapshot(
          version: 2,
          activeInstanceId: 'inst-ubuntu',
          reduceMotion: true,
        ),
      );
      await _tick(tester);
      expect(find.text('labwc 0.8.3'), findsOneWidget);
      await _tap(tester, 'guest_feature_START');
      expect(find.textContaining('检查桌面捕获'), findsOneWidget);
      await _tick(tester);
      expect(find.textContaining('等待手机显示首帧'), findsOneWidget);
      expect(find.textContaining('首帧已确认'), findsNothing);
      await _tap(tester, 'guest_feature_ENABLE_OPEN');
      await _tap(tester, 'confirm_dialog_confirm_btn');
      expect(find.text('打开桌面'), findsOneWidget);
      await _tap(tester, 'guest_feature_OPEN');
      expect(find.textContaining('首帧已确认'), findsOneWidget);
      await _tap(tester, 'guest_feature_STOP');
      await _tap(tester, 'confirm_dialog_confirm_btn');
      expect(workspaceTarget('guest_feature_CANCEL'), findsNothing);
      await _tick(tester);
      expect(find.textContaining('已停止'), findsOneWidget);
      expect(workspaceTarget('guest_feature_START'), findsOneWidget);
      expect(host.methods, [
        'STATUS',
        'INSTALL',
        'STATUS',
        'START',
        'STATUS',
        'ENABLE_OPEN',
        'OPEN',
        'STOP',
        'STATUS',
      ]);
      for (final call in host.calls) {
        expect(call.arguments, {
          'instanceId': 'inst-debian',
          'profile': 'desktop-labwc',
          if (call != host.calls.first) 'sessionGeneration': 'boot-a',
        });
      }
      await _tap(tester, 'guest_toolchain_draft_btn');
      expect(host.calls.last.method, 'DRAFT');
      expect(host.calls.last.arguments, {'instanceId': 'inst-debian'});
      await _tap(tester, 'guest_features_back_btn');
      expect(host.leaves, 1);
    },
  );

  testWidgets(
    'narrow view keeps recovery guidance and cancellation accessible',
    (tester) async {
      final host = _Host()..attach(tester);
      host.responses.addAll([
        {
          'state': 'failed',
          'reason': 'ordinary-user-missing',
          'actions': ['INSTALL'],
        },
        {
          'state': 'installing',
          'actions': ['CANCEL'],
        },
        {'state': 'cancelled', 'phase': 'cancelling'},
        {
          'state': 'cancelled',
          'phase': 'stopped',
          'actions': ['INSTALL'],
        },
      ]);
      await _mount(tester);
      expect(find.textContaining('不会改用 root'), findsOneWidget);
      expect(find.text('清理并重试安装'), findsOneWidget);
      await _tap(tester, 'guest_feature_INSTALL');
      await _tap(tester, 'confirm_dialog_confirm_btn');
      await _tap(tester, 'guest_feature_CANCEL');
      expect(find.textContaining('正在取消任务'), findsOneWidget);
      expect(workspaceTarget('guest_feature_CANCEL'), findsNothing);
      await _tick(tester);
      expect(find.textContaining('任务已取消'), findsOneWidget);
      await _tick(tester);
      expect(host.methods, ['STATUS', 'INSTALL', 'CANCEL', 'STATUS']);
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets(
    'a different boot or instance requires refresh and a lost mutation is never replayed',
    (tester) async {
      final host = _Host()..attach(tester);
      host.responses.addAll([
        {
          'state': 'starting',
          'actions': ['CANCEL'],
        },
        {
          'sessionGeneration': 'boot-b',
          'state': 'ready',
          'actions': ['OPEN'],
        },
        {
          'instanceId': 'another',
          'state': 'ready',
          'actions': ['OPEN'],
        },
        {
          'state': 'installed',
          'actions': ['START'],
        },
        PlatformException(code: 'TRANSPORT'),
      ]);
      await _mount(tester, dark: false);
      await _tick(tester);
      expect(workspaceTarget('guest_feature_OPEN'), findsNothing);
      await _tap(tester, 'guest_feature_STATUS');
      expect(workspaceTarget('guest_feature_OPEN'), findsNothing);
      await _tap(tester, 'guest_feature_STATUS');
      await _tap(tester, 'guest_feature_START');
      await _tick(tester);
      expect(find.textContaining('未能确认'), findsOneWidget);
      expect(host.methods, ['STATUS', 'STATUS', 'STATUS', 'STATUS', 'START']);
    },
  );

  testWidgets(
    'closed desktop entry still allows supported component management',
    (tester) async {
      final host = _Host()..attach(tester);
      host.responses.addAll([
        {
          'state': 'installed',
          'entryLimited': true,
          'profiles': [
            'desktop-labwc',
            'podman',
            'code-server',
            'docker-cli',
            'unknown',
          ],
          'actions': ['START'],
        },
        {
          'state': 'planned',
          'actions': ['INSTALL'],
        },
      ]);
      await _mount(tester, dark: false);
      expect(find.textContaining('不支持打开桌面'), findsOneWidget);
      expect(workspaceTarget('guest_feature_ENABLE_OPEN'), findsNothing);
      expect(workspaceTarget('guest_profile_unknown'), findsNothing);
      await _tap(tester, 'guest_profile_code-server');
      expect(host.calls.last.arguments['profile'], 'code-server');
      expect(find.textContaining('私有配置'), findsOneWidget);
      expect(host.methods, ['STATUS', 'STATUS']);
    },
  );

  testWidgets(
    'old page replies and paused timers cannot drive another session',
    (tester) async {
      final host = _Host()..attach(tester);
      final waiting = Completer<Map<String, Object>>();
      host.responses.addAll([
        waiting.future,
        {
          'state': 'starting',
          'actions': ['CANCEL'],
        },
        {
          'state': 'awaiting-frame',
          'actions': ['STOP'],
        },
      ]);
      await _mount(tester);
      await _mount(tester, id: 'replacement');
      waiting.complete({
        'state': 'ready',
        'actions': ['OPEN'],
      });
      await tester.pumpAndSettle();
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
      await _tick(tester);
      expect(host.methods, ['STATUS', 'STATUS']);
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pumpAndSettle();
      expect(host.calls.last.arguments['instanceId'], 'replacement');
      expect(find.textContaining('不支持打开桌面'), findsOneWidget);
      expect(workspaceTarget('guest_feature_OPEN'), findsNothing);
      await tester.pumpWidget(const SizedBox());
      await _tick(tester);
      expect(host.calls, hasLength(3));
    },
  );
}
