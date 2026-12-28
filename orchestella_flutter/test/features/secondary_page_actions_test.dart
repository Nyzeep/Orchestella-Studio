import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/services/secondary_page_service.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';
import '../helpers/workspace_finder.dart';

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  Future<void> tap(WidgetTester tester, String key) async {
    final target = workspaceTarget(key);
    await tester.ensureVisible(target);
    await tester.pumpAndSettle();
    await tester.tap(target);
    await tester.pumpAndSettle();
  }

  Future<FakeWorkspaceBridgeService> open(
    WidgetTester tester,
    Future<Object?> Function(MethodCall) handle,
  ) async {
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(secondaryPages, handle);
    addTearDown(() => messenger.setMockMethodCallHandler(secondaryPages, null));
    await tester.binding.setSurfaceSize(const Size(320, 584));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    final bridge = FakeWorkspaceBridgeService(
      initialSnapshot: buildSampleSnapshot(reduceMotion: true),
    );
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
    return bridge;
  }

  testWidgets('login is opt-in, scoped to the detail and hidden on pause', (
    tester,
  ) async {
    final calls = <MethodCall>[];
    final bridge = await open(tester, (call) async {
      calls.add(call);
      return call.method == 'login.show' ? 'test-only' : null;
    });
    await tap(tester, 'dock_item_instances');
    await tap(tester, 'instance_detail_btn_inst-debian');
    await tap(tester, 'detail_login_btn');
    expect(calls, isEmpty);
    expect(find.text('test-only'), findsNothing);
    await tap(tester, 'login_show');
    expect(find.text('test-only'), findsOneWidget);
    await tap(tester, 'login_copy');
    expect(calls.map((c) => c.method), ['login.show', 'login.copy']);
    expect(calls.every((c) => c.arguments == 'inst-debian'), isTrue);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    await tester.pump();
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pumpAndSettle();
    expect(find.text('test-only'), findsNothing);
    expect(calls.last.method, 'login.conceal');
    await tester.sendKeyEvent(LogicalKeyboardKey.escape);
    await tester.pumpAndSettle();
    expect(calls.last.method, 'login.hide');
    expect(bridge.legacyRouteCalls, isEmpty);
    expect(tester.takeException(), isNull);
  });

  testWidgets('dismissing a pending login discards its late response', (
    tester,
  ) async {
    final delayed = Completer<String>();
    await open(tester, (call) async {
      if (call.method == 'login.show') return delayed.future;
      return null;
    });
    await tap(tester, 'dock_item_instances');
    await tap(tester, 'instance_detail_btn_inst-debian');
    await tap(tester, 'detail_login_btn');
    await tap(tester, 'login_show');
    await tester.sendKeyEvent(LogicalKeyboardKey.escape);
    await tester.pumpAndSettle();
    delayed.complete('late-result');
    await tester.pumpAndSettle();
    expect(find.text('late-result'), findsNothing);
    expect(tester.takeException(), isNull);
  });

  testWidgets(
    'speed test is manual, retries and leaves the selected mirror alone',
    (tester) async {
      var tests = 0;
      final bridge = await open(tester, (call) async {
        if (call.method == 'compiler.included') return false;
        if (call.method != 'mirrors') return null;
        if (++tests == 1) throw PlatformException(code: 'offline');
        return ['测试节点  42 ms'];
      });
      await tap(tester, 'dock_item_config');
      await tap(tester, 'settings_nav_system');
      await tap(tester, 'settings_mirror_TUNA');
      expect(tests, 0);
      await tap(tester, 'mirror_test');
      expect(find.textContaining('测速未完成'), findsOneWidget);
      await tap(tester, 'mirror_test');
      expect(find.textContaining('42 ms'), findsOneWidget);
      expect(find.textContaining('此版本未包含编译桥'), findsOneWidget);
      expect(bridge.appSettings.defaultMirror, 'TUNA');
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets(
    'Shizuku connection and client consent are separate user actions',
    (tester) async {
      final calls = <String>[];
      await open(tester, (call) async {
        calls.add(call.method);
        if (call.method == 'compat.read') {
          return {'details': '测试预检', 'eligible': true, 'boundary': '需确认'};
        }
        return null;
      });
      await tap(tester, 'dock_item_config');
      await tap(tester, 'settings_nav_compat');
      final check = find.text('检查 Shizuku 连接');
      await tester.ensureVisible(check);
      await tester.tap(check);
      await tester.pumpAndSettle();
      expect(calls, ['compat.read', 'compat.check']);
      await tester.binding.defaultBinaryMessenger.handlePlatformMessage(
        secondaryPages.name,
        secondaryPages.codec.encodeMethodCall(
          const MethodCall('compat.changed', {
            'status': '等待用户选择',
            'requestable': true,
            'missing': false,
          }),
        ),
        (_) {},
      );
      await tester.pumpAndSettle();
      final request = find.text('请求客户端授权');
      await tester.ensureVisible(request);
      await tester.pumpAndSettle();
      expect(calls, isNot(contains('compat.request')));
      await tester.tap(request);
      await tester.pumpAndSettle();
      expect(calls.last, 'compat.request');
      await tap(tester, 'compat_back_btn');
      expect(calls.last, 'compat.close');
    },
  );

  for (final (code, state) in const [
    ('PROCESS_MONITOR_ON', '已开启'),
    ('PROCESS_MONITOR_OFF', '已关闭'),
    ('PROCESS_MONITOR_UNSUPPORTED', '不适用'),
    ('PROCESS_MONITOR_UNKNOWN', '未知'),
    ('content://example/private.txt', '未知'),
    (null, '未知'),
  ]) {
    testWidgets(
      'process monitor is read-only and scoped to a fixed code ($code)',
      (tester) async {
        final calls = <String>[];
        await open(tester, (call) async {
          calls.add(call.method);
          if (call.method != 'compat.read') return null;
          return {'eligible': false, 'details': '测试预检', 'processMonitor': code};
        });
        await tap(tester, 'dock_item_config');
        await tap(tester, 'settings_nav_compat');
        final target = workspaceTarget('process_monitor');
        await tester.ensureVisible(target);
        await tester.pumpAndSettle();
        expect(find.textContaining('子进程监控 · $state'), findsOneWidget);
        expect(find.bySemanticsLabel(RegExp('子进程监控 · $state')), findsOneWidget);
        expect(find.textContaining('private.txt'), findsNothing);
        expect(
          find.textContaining(
            state == '未知' ? 'PROCESS_MONITOR_UNKNOWN' : code!,
          ),
          findsOneWidget,
        );
        expect(calls, ['compat.read']);
      },
    );
  }

  for (final eligible in [true, false]) {
    testWidgets('compatibility preflight respects eligibility $eligible', (
      tester,
    ) async {
      final calls = <String>[];
      await open(tester, (call) async {
        calls.add(call.method);
        if (call.method == 'compat.read') {
          return {'details': '测试预检', 'eligible': eligible, 'boundary': '需确认'};
        }
        return null;
      });
      await tap(tester, 'dock_item_config');
      await tap(tester, 'settings_nav_compat');
      expect(find.text('本机虚拟化预检'), findsOneWidget);
      expect(
        find.text('检查 Shizuku 连接'),
        eligible ? findsOneWidget : findsNothing,
      );
      expect(calls, ['compat.read']);
      await tap(tester, 'compat_back_btn');
      expect(calls.last, 'compat.close');
    });
  }
}
