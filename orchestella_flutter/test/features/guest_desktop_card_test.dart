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
  final retired = <Object?>[];

  void attach(WidgetTester tester) {
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(_channel, (call) async {
      if (call.method == 'leave') {
        leaves++;
        retired.add(call.arguments);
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
  Key? cardKey,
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
              child: GuestDesktopCard(
                key: cardKey,
                instanceId: id,
                instanceName: '测试实例',
              ),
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

  for (final exit in ['back', 'terminal', 'escape', 'keyboard', 'system']) {
    testWidgets(
      'terminal launch returns to the originating guest once via $exit',
      (tester) async {
        final host = _Host()..attach(tester);
        host.responses.add({
          'state': 'planned',
          'actions': ['INSTALL'],
        });
        final messenger = tester.binding.defaultBinaryMessenger;
        const entry = MethodChannel('orchestella/workspace_entry/v1');
        int pops = 0;
        messenger.setMockMethodCallHandler(
          entry,
          (call) async => ['guest_features', 'inst-debian'],
        );
        messenger.setMockMethodCallHandler(SystemChannels.platform, (
          call,
        ) async {
          if (call.method == 'SystemNavigator.pop') pops++;
          return null;
        });
        addTearDown(() {
          messenger.setMockMethodCallHandler(entry, null);
          messenger.setMockMethodCallHandler(SystemChannels.platform, null);
        });
        await tester.binding.setSurfaceSize(const Size(412, 892));
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(reduceMotion: true),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();
        expect(host.calls.single.arguments['instanceId'], 'inst-debian');
        switch (exit) {
          case 'back':
            await _tap(tester, 'guest_features_back_btn');
          case 'terminal':
            await _tap(tester, 'guest_return_terminal_btn');
          case 'escape':
            await tester.sendKeyEvent(LogicalKeyboardKey.escape);
          case 'keyboard':
            await tester.sendKeyDownEvent(LogicalKeyboardKey.altLeft);
            await tester.sendKeyEvent(LogicalKeyboardKey.arrowLeft);
            await tester.sendKeyUpEvent(LogicalKeyboardKey.altLeft);
          case 'system':
            await tester.binding.handlePopRoute();
        }
        await tester.pumpAndSettle();
        expect(pops, 1);
        expect(bridge.openTerminalCalls, isEmpty);
        expect(bridge.selectInstanceCalls, isEmpty);
      },
    );
  }

  testWidgets(
    'retiring a keyed card cannot invalidate a new card for the same guest',
    (tester) async {
      final host = _Host()..attach(tester);
      final delayed = Completer<Map<String, Object>>();
      host.responses.addAll([
        delayed.future,
        {
          'state': 'installed',
          'actions': ['START'],
        },
      ]);
      await _mount(tester, cardKey: const ValueKey('old'));
      await _mount(tester, cardKey: const ValueKey('new'));
      delayed.complete({
        'state': 'ready',
        'actions': ['OPEN'],
      });
      await tester.pumpAndSettle();
      expect(host.retired.single, isNotNull);
      expect(host.retired.single, host.calls.first.arguments['page']);
      expect(host.retired.single, isNot(host.calls.last.arguments['page']));
      expect(workspaceTarget('guest_feature_OPEN'), findsNothing);
      expect(workspaceTarget('guest_feature_START'), findsOneWidget);
    },
  );

  testWidgets(
    'a lost read and resume cannot silently switch the observed boot',
    (tester) async {
      final host = _Host()..attach(tester);
      host.responses.addAll([
        {
          'state': 'starting',
          'actions': ['CANCEL'],
        },
        PlatformException(code: 'TRANSPORT'),
        {
          'sessionGeneration': 'boot-b',
          'state': 'ready',
          'actions': ['OPEN'],
        },
        {
          'sessionGeneration': 'boot-b',
          'state': 'installed',
          'actions': ['START'],
        },
      ]);
      await _mount(tester);
      await _tick(tester);
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pumpAndSettle();
      expect(host.calls.last.arguments['sessionGeneration'], 'boot-a');
      expect(workspaceTarget('guest_feature_OPEN'), findsNothing);
      await _tap(tester, 'guest_feature_STATUS');
      expect(host.calls.last.arguments['sessionGeneration'], isNull);
      expect(workspaceTarget('guest_feature_START'), findsOneWidget);
    },
  );

  testWidgets(
    'transient read failures retry twice on the same boot and never repeat the action',
    (tester) async {
      final host = _Host()..attach(tester);
      final transient = {'retryable': true, 'message': '连接正在重新认证'};
      host.responses.addAll([
        {
          'state': 'installed',
          'actions': ['START'],
        },
        {
          'state': 'starting',
          'phase': 'compositor',
          'actions': ['CANCEL'],
        },
        transient,
        transient,
        transient,
      ]);
      await _mount(tester);
      await _tap(tester, 'guest_feature_START');
      await _tick(tester);
      expect(workspaceTarget('guest_feature_CANCEL'), findsNothing);
      await _tick(tester);
      await _tick(tester);
      await _tick(tester);
      expect(host.methods, ['STATUS', 'START', 'STATUS', 'STATUS', 'STATUS']);
      for (final call in host.calls.skip(1)) {
        expect(call.arguments['sessionGeneration'], 'boot-a');
      }
    },
  );

  testWidgets(
    'without a selected guest the catalog cannot fall back to a saved host instance',
    (tester) async {
      final host = _Host()..attach(tester);
      final snapshot = buildSampleSnapshot(reduceMotion: true)..instances = [];
      final bridge = FakeWorkspaceBridgeService(initialSnapshot: snapshot);
      await tester.binding.setSurfaceSize(const Size(412, 892));
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      await _tap(tester, 'dock_item_config');
      await _tap(tester, 'settings_nav_guest_features');
      expect(host.calls, isEmpty);
      expect(workspaceTarget('guest_docker_panel'), findsNothing);
      expect(workspaceTarget('guest_toolchain_draft_btn'), findsNothing);
      expect(workspaceTarget('guest_open_editor_btn'), findsNothing);
      expect(find.textContaining('请先创建或选择实例'), findsOneWidget);
      await _tap(tester, 'guest_features_back_btn');
    },
  );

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
      expect(find.text('检查开发工具'), findsOneWidget);
      expect(find.textContaining('只读检查当前终端'), findsOneWidget);
      expect(find.text('安装开发工具'), findsNothing);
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
      expect(find.textContaining('桌面已安装，请先启动'), findsOneWidget);
      expect(find.text('清理并重试安装'), findsNothing);
      await _tap(tester, 'guest_feature_START');
      expect(find.textContaining('检查桌面捕获'), findsOneWidget);
      await _tick(tester);
      expect(find.textContaining('等待手机显示首帧'), findsOneWidget);
      expect(find.textContaining('首帧已确认'), findsNothing);
      await _tap(tester, 'guest_feature_ENABLE_OPEN');
      await _tap(tester, 'confirm_dialog_confirm_btn');
      expect(find.text('打开桌面'), findsOneWidget);
      await _tap(tester, 'guest_desktop_landscape_help');
      expect(find.textContaining('Super + ←'), findsOneWidget);
      expect(find.textContaining('Esc'), findsOneWidget);
      await _tap(tester, 'guest_feature_OPEN');
      expect(find.textContaining('首帧已确认'), findsOneWidget);
      await _tap(tester, 'guest_feature_STOP');
      await _tap(tester, 'confirm_dialog_confirm_btn');
      expect(find.textContaining('正在停止桌面'), findsOneWidget);
      expect(workspaceTarget('guest_feature_OPEN'), findsNothing);
      expect(workspaceTarget('guest_desktop_landscape_help'), findsNothing);
      expect(workspaceTarget('guest_feature_START'), findsNothing);
      expect(workspaceTarget('guest_feature_CANCEL'), findsNothing);
      await _tick(tester);
      expect(find.textContaining('已停止'), findsOneWidget);
      expect(find.textContaining('可重新启动'), findsOneWidget);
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
          'page': host.calls.first.arguments['page'],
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
    'interrupted setup preserves evidence, old disks omit versions and refresh stays explicit',
    (tester) async {
      final host = _Host()..attach(tester);
      host.responses.addAll([
        {
          'state': 'failed',
          'phase': 'recovery-required',
          'reason': 'interrupted',
          'actions': ['INSTALL'],
          'recovery': true,
          'versions': 'foot 1:1.20.2-2+b1 · labwc 0.8.3~rc1-1 · wayvnc 0.9.1+dfsg1-9+deb13u1+b1',
        },
        {
          'state': 'planned',
          'actions': ['INSTALL'],
        },
      ]);
      await _mount(tester, dark: false);
      expect(find.textContaining('上次安装中断'), findsOneWidget);
      expect(find.text('清理并重试安装'), findsOneWidget);
      await _tap(tester, 'guest_versions_desktop-labwc');
      expect(
        find.text(
          'foot 1:1.20.2-2+b1\nlabwc 0.8.3~rc1-1\nwayvnc 0.9.1+dfsg1-9+deb13u1+b1',
        ),
        findsOneWidget,
      );
      await _tap(tester, 'guest_feature_STATUS');
      expect(find.text('软件包版本'), findsNothing);
      expect(find.text('安装 labwc'), findsOneWidget);
      expect(find.text('清理并重试安装'), findsNothing);
      expect(host.methods, ['STATUS', 'STATUS']);
    },
  );

  testWidgets(
    'a paused QA confirmation never opens a later desktop or replays opt-in',
    (tester) async {
      final host = _Host()..attach(tester);
      host.responses.addAll([
        {
          'state': 'awaiting-frame',
          'actions': ['ENABLE_OPEN', 'STOP'],
        },
        {
          'state': 'installed',
          'phase': 'stopped',
          'actions': ['START'],
        },
      ]);
      await _mount(tester);
      await _tap(tester, 'guest_feature_ENABLE_OPEN');
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pumpAndSettle();
      await _tap(tester, 'confirm_dialog_confirm_btn');
      expect(host.methods, ['STATUS', 'STATUS']);
      expect(host.calls.last.arguments['sessionGeneration'], 'boot-a');
      expect(workspaceTarget('guest_feature_START'), findsOneWidget);
      expect(workspaceTarget('guest_feature_ENABLE_OPEN'), findsNothing);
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
          'recovery': true,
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
    'a blocked display never waits for pixels or launches a stale action',
    (tester) async {
      final host = _Host()..attach(tester);
      host.responses.addAll([
        {
          'state': 'installed',
          'entryLimited': true,
          'entryBlocker': '此版本未开放手机桌面。',
          'graphicsDetail': '本次启动未启用 VirGL 加速。',
          'actions': ['START'],
        },
        {
          'state': 'awaiting-frame',
          'entryBlocker': '显示连接尚未就绪。',
          'graphicsDetail': '桌面合成 · Pixman（CPU）',
          'actions': ['STOP', 'OPEN', 'ENABLE_OPEN'],
        },
      ]);
      await _mount(tester, dark: false);
      expect(find.textContaining('未开放手机桌面'), findsOneWidget);
      expect(find.textContaining('未启用 VirGL'), findsOneWidget);
      await _tap(tester, 'guest_feature_START');
      expect(find.textContaining('不会在手机上显示'), findsOneWidget);
      await _tap(tester, 'confirm_dialog_cancel_btn');
      expect(host.methods, ['STATUS']);
      await _tap(tester, 'guest_feature_START');
      await _tap(tester, 'confirm_dialog_confirm_btn');
      expect(find.textContaining('显示连接尚未就绪'), findsOneWidget);
      expect(find.textContaining('Pixman'), findsOneWidget);
      expect(find.textContaining('等待手机显示首帧'), findsNothing);
      expect(find.textContaining('首帧已确认'), findsNothing);
      expect(workspaceTarget('guest_feature_OPEN'), findsNothing);
      expect(workspaceTarget('guest_feature_ENABLE_OPEN'), findsNothing);
      expect(workspaceTarget('guest_feature_STOP'), findsOneWidget);
      await _tick(tester);
      expect(host.methods, ['STATUS', 'START']);
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets(
    'a static blocker needs no running boot and cannot enable a GPU or desktop',
    (tester) async {
      final host = _Host()..attach(tester);
      host.responses.add({
        'message': '此版本未包含 UML 完整档，无法配置 Wayland 桌面。可继续使用终端。',
        'sessionGeneration': null,
        'graphicsDetail': '此版本未包含 Vulkan 加速组件。',
        'actions': ['INSTALL', 'START', 'OPEN', 'ENABLE_OPEN'],
      });
      await _mount(tester);
      expect(find.textContaining('未包含 UML 完整档'), findsOneWidget);
      expect(find.textContaining('未包含 Vulkan'), findsOneWidget);
      expect(find.textContaining('就绪时可打开桌面'), findsNothing);
      for (final action in ['INSTALL', 'START', 'OPEN', 'ENABLE_OPEN']) {
        expect(workspaceTarget('guest_feature_$action'), findsNothing);
      }
      await _tick(tester);
      expect(host.methods, ['STATUS']);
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

  testWidgets(
    'status guidance maps auth-unverified, port-conflict, port-in-use, and service-not-active honestly',
    (tester) async {
      final host = _Host()..attach(tester);
      host.responses.addAll([
        {
          'state': 'failed',
          'reason': 'auth-unverified',
          'actions': ['STATUS'],
        },
        {
          'state': 'failed',
          'reason': 'port-conflict',
          'actions': ['STATUS'],
        },
        {
          'state': 'failed',
          'reason': 'port-in-use',
          'actions': ['STATUS'],
        },
        {
          'state': 'failed',
          'reason': 'service-not-active',
          'actions': ['STATUS'],
        },
      ]);
      await _mount(tester);
      expect(find.textContaining('认证配置未通过检查'), findsOneWidget);

      await _tap(tester, 'guest_feature_STATUS');
      expect(find.textContaining('监听端口已被占用'), findsOneWidget);

      await _tap(tester, 'guest_feature_STATUS');
      expect(find.textContaining('监听端口已被占用'), findsOneWidget);

      await _tap(tester, 'guest_feature_STATUS');
      expect(find.textContaining('服务已停止，请重新启动'), findsOneWidget);
    },
  );
}
