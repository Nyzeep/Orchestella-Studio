import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart' show Locale, Text;
import 'package:flutter_test/flutter_test.dart';
import 'package:orchestella_flutter/app.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';
import '../helpers/workspace_finder.dart';

const _channel = MethodChannel('orchestella/lan_ssh/v1');
const _example = <String, Object>{
  'instanceId': 'inst-ubuntu',
  'token': 'test-one-use-token',
  'account': 'visitor',
  'port': 2222,
  'address': '192.168.77.142',
  'clientFingerprint': 'SHA256:synthetic-client',
};

class _Server {
  final calls = <MethodCall>[];
  Map<String, Object>? active;
  String? message;
  bool failStart = false;
  bool invalidAccount = false;
  String? prerequisiteError;
  Completer<void>? delayStart;
  Map<String, Object?>? lastPrepareArgs;
  String? lastDisconnectedId;

  void ready() {
    active = {..._example, 'hostFingerprint': 'SHA256:synthetic-host'};
  }

  Future<Object?> handle(MethodCall call) async {
    calls.add(call);
    final args = call.arguments as Map;
    switch (call.method) {
      case 'prepare':
        if (invalidAccount) {
          throw PlatformException(
            code: 'SSH_INVALID_INPUT',
            message: 'private notes.zip archive import cancelled',
            details: {'field': 'account'},
          );
        }
        expect(args['instanceId'], _example['instanceId']);
        expect(args['account'], _example['account']);
        expect(args['port'], _example['port']);
        lastPrepareArgs = Map<String, Object?>.from(args);
        return _example;
      case 'start':
        expect(args['confirmed'], isTrue);
        expect(args['token'], _example['token']);
        expect(args.containsKey('publicKey'), isFalse);
        if (failStart) {
          throw PlatformException(code: 'BUSY', message: '测试：端口已被占用');
        }
        if (prerequisiteError case final reason?) {
          message = 'private notes.zip archive import cancelled';
          throw PlatformException(
            code: 'SSH_UNAVAILABLE',
            message: 'Generic guest failure',
            details: {'reason': reason},
          );
        }
        ready();
        if (delayStart != null) {
          final stale = active;
          await delayStart!.future;
          return {
            'active': stale,
            'activeIds': [stale!['instanceId']],
          };
        }
      case 'cancel':
        expect(args['token'], _example['token']);
        return null;
      case 'stop':
        expect(args['token'], _example['token']);
        expect(args['instanceId'], _example['instanceId']);
        active = null;
      case 'disconnectClient':
        lastDisconnectedId = args['connectionId'] as String?;
        if (active != null && active!['connections'] is List) {
          final remaining = (active!['connections'] as List)
              .where((c) => (c as Map)['id'] != lastDisconnectedId)
              .toList();
          active = {...active!, 'connections': remaining};
        }
      case 'status':
        break;
      default:
        throw UnsupportedError(call.method);
    }
    return <String, Object?>{
      'active': args['instanceId'] == active?['instanceId'] ? active : null,
      'activeIds': [if (active != null) active!['instanceId']],
      'message': message,
    };
  }

  int count(String name) => calls.where((call) => call.method == name).length;
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  Future<void> tap(WidgetTester tester, String name) async {
    final target = workspaceTarget(name);
    await tester.ensureVisible(target);
    await tester.pumpAndSettle();
    await tester.tap(target);
    await tester.pumpAndSettle();
  }

  Future<void> open(WidgetTester tester, _Server server) async {
    await tester.binding.setSurfaceSize(const Size(412, 892));
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(_channel, server.handle);
    addTearDown(() async {
      messenger.setMockMethodCallHandler(_channel, null);
      await tester.binding.setSurfaceSize(null);
    });
    final bridge = FakeWorkspaceBridgeService(
      initialSnapshot: buildSampleSnapshot(reduceMotion: true),
    );
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
    await tap(tester, 'dock_item_hardware');
    await tap(tester, 'hardware_tab_ssh');
  }

  Future<void> fill(WidgetTester tester) async {
    await tap(tester, 'lan_ssh_configure');
    await tester.enterText(workspaceTarget('lan_ssh_account'), 'visitor');
    await tester.enterText(
      workspaceTarget('lan_ssh_key'),
      'ssh-ed25519 test-public',
    );
  }

  testWidgets('localized prerequisites appear before any enable request', (
    tester,
  ) async {
    final dispatcher = tester.binding.platformDispatcher;
    dispatcher.localeTestValue = const Locale('zh', 'CN');
    addTearDown(dispatcher.clearLocaleTestValue);
    final server = _Server();
    await open(tester, server);
    await tap(tester, 'lan_ssh_configure');
    final note = tester.widget<Text>(workspaceTarget('lan_ssh_prerequisite'));
    expect(note.data, contains('以 root 或经授权的 sudo'));
    expect(note.data, contains('apt install openssh-server'));
    expect(note.data, contains('ssh-keygen -A'));
    expect(server.count('prepare'), 0);
    expect(server.count('start'), 0);
  });

  testWidgets('SSH validation displays the field hint without echoing input', (
    tester,
  ) async {
    final server = _Server()..invalidAccount = true;
    await open(tester, server);
    await fill(tester);
    await tap(tester, 'lan_ssh_prepare');
    final notice = tester.widget<Text>(workspaceTarget('lan_ssh_notice'));
    expect(notice.data, '请填写实例里已有的普通用户名，不能使用 root');
    expect(find.textContaining('private notes.zip'), findsNothing);
    expect(server.count('start'), 0);
  });

  for (final reason in ['server', 'hostkey', 'service', 'docker', 'unknown']) {
    testWidgets('prerequisite $reason remains truthful after status refresh', (
      tester,
    ) async {
      final dispatcher = tester.binding.platformDispatcher;
      dispatcher.localeTestValue = const Locale('en', 'US');
      addTearDown(dispatcher.clearLocaleTestValue);
      final server = _Server()..prerequisiteError = reason;
      await open(tester, server);
      await fill(tester);
      await tap(tester, 'lan_ssh_prepare');
      await tap(tester, 'confirm_dialog_confirm_btn');
      final notice = tester.widget<Text>(workspaceTarget('lan_ssh_notice'));
      if (reason == 'hostkey') {
        expect(notice.data, contains('ssh-keygen -A'));
        expect(notice.data, isNot(contains('apt install')));
      } else if (reason == 'docker') {
        expect(notice.data, contains('docker group'));
        expect(notice.data, contains('setpriv'));
        expect(notice.data, isNot(contains('apt install')));
      } else if (reason == 'unknown') {
        expect(notice.data, '无法开启 SSH，请检查实例和网络后重试');
        expect(notice.data, isNot(contains('private')));
      } else {
        expect(notice.data, contains('apt install openssh-server'));
        expect(notice.data, contains('authorized sudo'));
      }
      expect(server.count('start'), 1);
      expect(workspaceTarget('lan_ssh_stop'), findsNothing);
      expect(workspaceTarget('lan_ssh_copy_ssh'), findsNothing);
    });
  }

  testWidgets(
    'no listener before explicit per-launch confirmation; cancel keeps local rules local',
    (tester) async {
      final server = _Server();
      await open(tester, server);
      expect(workspaceTarget('lan_ssh_copy_ssh'), findsNothing);
      await fill(tester);
      await tap(tester, 'lan_ssh_prepare');
      expect(find.textContaining('192.168.77.142:2222'), findsOneWidget);
      expect(find.textContaining('SHA256:synthetic-client'), findsOneWidget);
      expect(find.textContaining('断网或切至蜂窝/VPN 时暂停监听'), findsOneWidget);
      expect(find.textContaining('网络切换或实例停止时自动关闭'), findsNothing);
      expect(server.count('start'), 0);
      await tap(tester, 'confirm_dialog_cancel_btn');
      expect(server.count('cancel'), 1);
      expect(server.count('start'), 0);
      expect(workspaceTarget('lan_ssh_stop'), findsNothing);
      expect(workspaceTarget('lan_ssh_copy_ssh'), findsNothing);
    },
  );

  testWidgets(
    'successful start shows host verification and clients; existing lease survives navigation; stop clears all',
    (tester) async {
      final server = _Server();
      await open(tester, server);
      await fill(tester);
      await tap(tester, 'lan_ssh_prepare');
      await tap(tester, 'confirm_dialog_confirm_btn');
      expect(server.count('start'), 1);
      expect(workspaceTarget('lan_ssh_fingerprint'), findsOneWidget);
      expect(workspaceTarget('lan_ssh_copy_ssh'), findsOneWidget);
      expect(workspaceTarget('lan_ssh_copy_sftp'), findsOneWidget);
      expect(workspaceTarget('lan_ssh_copy_scp'), findsOneWidget);
      await tap(tester, 'hardware_tab_ports');
      expect(workspaceTarget('lan_ssh_stop'), findsNothing);
      await tap(tester, 'hardware_tab_ssh');
      expect(workspaceTarget('lan_ssh_stop'), findsOneWidget);
      await tap(tester, 'lan_ssh_instance_inst-debian');
      expect(workspaceTarget('lan_ssh_stop'), findsNothing);
      expect(workspaceTarget('lan_ssh_copy_ssh'), findsNothing);
      await tap(tester, 'lan_ssh_instance_inst-ubuntu');
      await tap(tester, 'lan_ssh_stop');
      expect(server.count('stop'), 1);
      expect(server.count('start'), 1);
      expect(workspaceTarget('lan_ssh_copy_ssh'), findsNothing);
      expect(workspaceTarget('lan_ssh_configure'), findsOneWidget);
    },
  );

  testWidgets(
    'cancel in-place while a guest is starting; ignore a late success response',
    (tester) async {
      final server = _Server()..delayStart = Completer<void>();
      await open(tester, server);
      await fill(tester);
      await tap(tester, 'lan_ssh_prepare');
      await tap(tester, 'confirm_dialog_confirm_btn');
      expect(server.count('start'), 1);
      expect(find.text('取消开启'), findsOneWidget);
      expect(workspaceTarget('lan_ssh_copy_ssh'), findsNothing);
      await tap(tester, 'lan_ssh_stop');
      expect(server.count('stop'), 1);
      server.delayStart!.complete();
      await tester.pumpAndSettle();
      expect(workspaceTarget('lan_ssh_copy_ssh'), findsNothing);
      expect(workspaceTarget('lan_ssh_stop'), findsNothing);
    },
  );

  testWidgets(
    'no command during setup and revocation stops advertising within the next poll',
    (tester) async {
      final server = _Server()..active = {..._example, 'starting': true};
      await open(tester, server);
      expect(workspaceTarget('lan_ssh_stop'), findsOneWidget);
      expect(workspaceTarget('lan_ssh_copy_ssh'), findsNothing);
      server.ready();
      await tester.pump(const Duration(seconds: 5));
      await tester.pumpAndSettle();
      expect(workspaceTarget('lan_ssh_copy_ssh'), findsOneWidget);
      server.active = null;
      server.message = '新网络端口绑定失败，局域网接入已关闭';
      await tester.pump(const Duration(seconds: 5));
      await tester.pumpAndSettle();
      expect(workspaceTarget('lan_ssh_copy_ssh'), findsNothing);
      expect(workspaceTarget('lan_ssh_stop'), findsNothing);
      expect(find.text('新网络端口绑定失败，局域网接入已关闭'), findsOneWidget);
      expect(server.count('start'), 0);
    },
  );

  testWidgets(
    'no multiline/private key crosses the bridge and busy port cannot look active',
    (tester) async {
      final server = _Server()..failStart = true;
      await open(tester, server);
      await fill(tester);
      await tester.enterText(
        workspaceTarget('lan_ssh_key'),
        'ssh-ed25519 invalid PRIVATE KEY example',
      );
      await tap(tester, 'lan_ssh_prepare');
      await tester.enterText(
        workspaceTarget('lan_ssh_key'),
        'ssh-ed25519 test\nanother',
      );
      await tap(tester, 'lan_ssh_prepare');
      expect(server.count('prepare'), 0);
      await tester.enterText(
        workspaceTarget('lan_ssh_key'),
        'ssh-ed25519 test-public',
      );
      await tap(tester, 'lan_ssh_prepare');
      await tap(tester, 'confirm_dialog_confirm_btn');
      expect(find.textContaining('端口已被占用，请换一个端口'), findsOneWidget);
      expect(find.text('测试：端口已被占用'), findsNothing);
      expect(workspaceTarget('lan_ssh_copy_ssh'), findsNothing);
      expect(workspaceTarget('lan_ssh_stop'), findsNothing);
    },
  );

  testWidgets(
    'active connections list supports per-client disconnect and WAITING_FOR_NETWORK banner',
    (tester) async {
      final server = _Server()
        ..active = {
          ..._example,
          'hostFingerprint': 'SHA256:synthetic-host',
          'allowTcpForwarding': true,
          'permitOpenTargets': ['127.0.0.1:8080'],
          'maxClients': 12,
          'networkState': 'WAITING_FOR_NETWORK',
          'connections': [
            {
              'id': 'conn-1',
              'remoteAddress': '192.168.77.50',
              'remotePort': 51234,
              'connectedAtMillis':
                  DateTime.now().millisecondsSinceEpoch - 12000,
              'lastActivityMillis': DateTime.now().millisecondsSinceEpoch,
              'bytesToGuest': 2048,
              'bytesFromGuest': 4096,
            },
          ],
        };
      await open(tester, server);
      expect(
        workspaceTarget('lan_ssh_waiting_network_banner'),
        findsOneWidget,
      );
      expect(workspaceTarget('lan_ssh_forwarding_badge'), findsOneWidget);
      expect(find.text('TCP 转发受限开启'), findsOneWidget);
      expect(find.textContaining('192.168.77.50:51234'), findsOneWidget);
      await tap(tester, 'lan_ssh_disconnect_conn-1');
      expect(server.lastDisconnectedId, 'conn-1');
      expect(find.textContaining('192.168.77.50:51234'), findsNothing);
    },
  );

  testWidgets(
    'forwarding toggle validates explicit 127.0.0.1 targets and forwards limits',
    (tester) async {
      final server = _Server();
      await open(tester, server);
      await fill(tester);
      await tap(tester, 'lan_ssh_max_clients_16');
      await tap(tester, 'lan_ssh_idle_1800000');
      await tap(tester, 'lan_ssh_allow_forwarding');
      await tester.ensureVisible(workspaceTarget('lan_ssh_permit_open'));
      await tester.enterText(
        workspaceTarget('lan_ssh_permit_open'),
        '0.0.0.0:8080',
      );
      await tap(tester, 'lan_ssh_prepare');
      expect(server.count('prepare'), 0);
      expect(find.textContaining('127.0.0.1:<port>'), findsOneWidget);

      await tester.enterText(
        workspaceTarget('lan_ssh_permit_open'),
        '127.0.0.1:8080, 127.0.0.1:3000',
      );
      await tap(tester, 'lan_ssh_auto_resume');
      await tap(tester, 'lan_ssh_prepare');
      expect(server.count('prepare'), 1);
      expect(server.lastPrepareArgs?['allowTcpForwarding'], isTrue);
      expect(server.lastPrepareArgs?['permitOpenTargets'], [
        '127.0.0.1:8080',
        '127.0.0.1:3000',
      ]);
      expect(server.lastPrepareArgs?['maxClients'], 16);
      expect(server.lastPrepareArgs?['idleTimeoutMs'], 1800000);
      expect(server.lastPrepareArgs?['autoResumeOnRestart'], isTrue);
      await tap(tester, 'confirm_dialog_confirm_btn');
      expect(server.count('start'), 1);
    },
  );
}
