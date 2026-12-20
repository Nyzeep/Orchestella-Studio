import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

const channel = MethodChannel('orchestella/install/v1');

class _Installer {
  int revision = 0;
  final calls = <String>[];
  final data = <String, dynamic>{
    'step': 0,
    'labels': ['发行版', '策略与资源', '存储与镜像', '确认与部署'],
    'distro': 'debian',
    'name': 'Debian Stable',
    'version': '13',
    'description': '可用于搭建命令行环境的通用系统。',
    'distros': [
      ['debian', 'Debian Stable', '13'],
      ['ubuntu', 'Ubuntu', '24.04'],
    ],
    'strategy': 'SOFTWARE_VIRTUALIZATION',
    'engine': 'QEMU 模拟',
    'strategies': ['SOFTWARE_VIRTUALIZATION', 'USER_MODE_KERNEL'],
    'tier': '仅兼容路径',
    'reason': '启动前将再次检查本机能力。',
    'cpu': 2,
    'cpuMax': 8,
    'ram': 2048,
    'ramMin': 1024,
    'ramMax': 4096,
    'ramStep': 256,
    'ramEnabled': true,
    'avf': '尚未完成预检',
    'disk': '8',
    'diskGb': 8,
    'available': 11.4,
    'minimum': 4,
    'presets': [4, 8, 16, 32],
    'preset': 8,
    'mirrors': ['自动回退', '发行版官方镜像源', '清华大学开源软件镜像站'],
    'mirror': 0,
    'user': 'student',
    'host': 'test-host',
    'sudoEnabled': true,
    'sudoLabel': '允许使用 sudo',
    'desktopEnabled': true,
    'editorEnabled': true,
    'podmanEnabled': true,
    'phase': 'Idle',
  };

  Future<Object?> handle(MethodCall call) async {
    final key = call.method;
    final args = call.arguments as Map;
    calls.add(key);
    switch (key) {
      case 'next':
        data['step'] = (data['step'] as int) + 1;
      case 'back':
        data['step'] = (data['step'] as int) - 1;
      case 'create':
        data.addAll({
          'phase': 'Fetching',
          'status': '下载中',
          'creating': true,
          'canCancel': true,
          'progress': 27,
        });
      case 'stop':
        data.addAll({
          'phase': 'Idle',
          'creating': false,
          'canCancel': false,
          'notice': '配置已保留',
        });
      case 'disk':
        data['disk'] = args['value'];
        data['invalidDisk'] = args['value'] == '';
        data['diskError'] = data['invalidDisk'] == true ? '请输入容量' : null;
      case 'user':
      case 'host':
      case 'focus':
        data[key] = args['value'];
    }
    data['canBack'] = data['step'] != 0;
    return {...data, 'revision': ++revision};
  }
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  setUpAll(ensureReadableTestFonts);
  late _Installer host;
  setUp(() {
    host = _Installer();
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, host.handle);
  });
  tearDown(() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, null);
  });

  Future<void> open(WidgetTester tester, {double scale = 1}) async {
    await tester.binding.setSurfaceSize(const Size(320, 680));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    tester.platformDispatcher.textScaleFactorTestValue = scale;
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    final sample = buildSampleSnapshot(reduceMotion: true);
    await tester.pumpWidget(
      OrchestellaInstallApp(
        tokens: sample.theme,
        capabilities: sample.capabilities,
      ),
    );
    await tester.pumpAndSettle();
  }

  Finder target(String key) => find.byKey(ValueKey('install_$key'));
  Future<void> tap(WidgetTester tester, String key) async {
    await tester.ensureVisible(target(key));
    await tester.tap(target(key));
    await tester.pumpAndSettle();
  }

  testWidgets('four steps at double type, invalid input, IME and wide review', (
    tester,
  ) async {
    await open(tester, scale: 2);
    expect(target('distro_debian'), findsOneWidget);
    await tap(tester, 'next');
    expect(target('cpu'), findsOneWidget);
    await tap(tester, 'next');
    await tester.ensureVisible(target('disk'));
    await tester.enterText(target('disk'), '');
    await tester.pumpAndSettle();
    await tap(tester, 'next');
    expect(find.text('请输入容量'), findsOneWidget);
    expect(host.data['step'], 2);
    await tester.enterText(target('disk'), '8');
    await tester.pumpAndSettle();
    await tap(tester, 'next');
    await tester.ensureVisible(target('user'));
    await tester.enterText(target('user'), 'builder');
    await tester.pumpAndSettle();
    tester.view.viewInsets = const FakeViewPadding(bottom: 320);
    addTearDown(tester.view.resetViewInsets);
    await tester.pumpAndSettle();
    await tester.binding.setSurfaceSize(const Size(920, 490));
    await tester.pumpAndSettle();
    expect(host.data['user'], 'builder');
    expect(host.calls, isNot(contains('create')));
  });

  testWidgets(
    'double tap confirms once and only displays reported download progress',
    (tester) async {
      host.data['step'] = 3;
      await open(tester);
      final point = tester.getCenter(target('next'));
      await tester.tapAt(point);
      await tester.tapAt(point);
      await tester.pumpAndSettle();
      expect(host.calls, isNot(contains('create')));
      await tester.tap(
        find.byKey(const ValueKey('confirm_dialog_confirm_btn')),
      );
      await tester.pumpAndSettle();
      expect(host.calls.where((c) => c == 'create'), hasLength(1));
      expect(find.text('27%'), findsOneWidget);
      expect(target('archive'), findsNothing);
      await tap(tester, 'next');
      await tester.tap(
        find.byKey(const ValueKey('confirm_dialog_confirm_btn')),
      );
      await tester.pumpAndSettle();
      expect(host.calls.where((c) => c == 'stop'), hasLength(1));
      expect(find.text('配置已保留'), findsOneWidget);
      expect(target('archive'), findsOneWidget);
    },
  );

  testWidgets(
    'a restored submission is read-only, and back requests a correlated exit',
    (tester) async {
      host.data.addAll({
        'step': 3,
        'creating': true,
        'phase': 'KeptRunning',
        'status': '请先核对实例列表。',
      });
      await open(tester);
      expect(target('user'), findsNothing);
      expect(target('archive'), findsNothing);
      await tester.binding.handlePopRoute();
      await tester.pumpAndSettle();
      await tester.tap(
        find.byKey(const ValueKey('confirm_dialog_confirm_btn')),
      );
      await tester.pumpAndSettle();
      expect(host.calls, ['read', 'leave']);
    },
  );

  testWidgets(
    'storage and mirror failures expose repair and retry, not a second deployment',
    (tester) async {
      host.data.addAll({
        'step': 2,
        'diskError': '还差 3 GiB。',
        'smaller': 4,
        'test': 'Failed',
        'folderNotice': '目录授权未保存。',
        'mirror': 1,
      });
      await open(tester);
      expect(target('smaller'), findsOneWidget);
      expect(target('folder'), findsOneWidget);
      expect(find.text('联网后重试'), findsOneWidget);
      await tap(tester, 'next');
      expect(host.calls, ['read']);
      await tap(tester, 'smaller');
      expect(host.calls.last, 'preset');
    },
  );

  testWidgets(
    'wide form shows summary, failed attempt keeps inputs and local picker needs consent',
    (tester) async {
      host.data.addAll({'step': 3, 'phase': 'Failed', 'status': '镜像校验失败'});
      await open(tester);
      await tester.binding.setSurfaceSize(const Size(930, 610));
      await tester.pumpAndSettle();
      expect(find.text('镜像校验失败'), findsOneWidget);
      expect(find.text('配置摘要'), findsOneWidget);
      await tap(tester, 'archive');
      expect(host.calls, isNot(contains('archive')));
      await tester.tap(
        find.byKey(const ValueKey('confirm_dialog_confirm_btn')),
      );
      await tester.pumpAndSettle();
      expect(host.calls.last, 'archive');
      expect(host.calls, isNot(contains('create')));
    },
  );

  testWidgets('first-page back waits for exit confirmation', (tester) async {
    await open(tester, scale: 2);
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    expect(host.calls, ['read']);
    await tester.tap(find.byKey(const ValueKey('confirm_dialog_confirm_btn')));
    await tester.pumpAndSettle();
    expect(host.calls, ['read', 'exit']);
  });
}
