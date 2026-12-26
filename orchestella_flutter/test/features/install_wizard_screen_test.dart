import 'dart:async';

import 'package:flutter/rendering.dart' show RenderParagraph;
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/glass/prism_controls.dart';

import 'package:orchestella_flutter/ui/features/workstation/widgets/resource_activity.dart';
import 'package:orchestella_flutter/ui/features/workstation/workstation_view_model.dart';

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
      case 'return':
        data['step'] = args['value'];
      case 'strategy':
        data['strategy'] = args['value'];
        data['pending'] = false;
        data['engine'] = args['value'] == 'SOFTWARE_VIRTUALIZATION'
            ? 'QEMU 软件模拟'
            : 'UML 独立内核';
      case 'preset':
        data['diskGb'] = data['preset'] = args['value'];
        data['disk'] = args['value'].toString();
        data['diskError'] = null;
      case 'mirror':
        data['mirror'] = args['value'];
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

  Future<void> open(
    WidgetTester tester, {
    double scale = 1,
    Size size = const Size(320, 680),
    GlassTierValue tier = GlassTierValue.full,
    bool reduceMotion = true,
  }) async {
    await tester.binding.setSurfaceSize(size);
    addTearDown(() => tester.binding.setSurfaceSize(null));
    tester.platformDispatcher.textScaleFactorTestValue = scale;
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    final sample = buildSampleSnapshot(reduceMotion: reduceMotion);
    await tester.pumpWidget(
      OrchestellaInstallApp(
        tokens: buildThemeTokens(
          glassTier: tier,
          glassMode: switch (tier) {
            GlassTierValue.solid => GlassModeValue.off,
            GlassTierValue.light => GlassModeValue.auto,
            GlassTierValue.full => GlassModeValue.always,
          },
        ),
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

  for (final cached in [false, true]) {
    testWidgets('Ubuntu QA uses the pinned local archive, cache ready $cached', (tester) async {
      host.data.addAll({
        'step': 3,
        'name': 'Ubuntu',
        'version': '26.04.1',
        'distro': 'ubuntu-26.04',
        'engine': 'UML',
        'strategy': 'USER_MODE_KERNEL',
        'strategies': ['USER_MODE_KERNEL'],
        'umlCandidateLocalImportOnly': true,
        'umlCandidateCacheReady': cached,
        'umlCandidateArchiveName': 'ubuntu-26.04-server-cloudimg-arm64-root.tar.xz',
        'umlCandidateShaPrefix': 'ba571e764a70',
      });
      await open(tester, size: const Size(360, 800), scale: 1.3);
      await tap(tester, 'next');
      expect(find.textContaining('联网下载'), findsNothing);
      expect(find.textContaining(cached ? '重新校验本版本' : 'ba571e764a70'), findsOneWidget);
      await tester.tap(find.byKey(const ValueKey('confirm_dialog_confirm_btn')));
      await tester.pumpAndSettle();
      expect(host.calls.last, cached ? 'create' : 'archive');
      expect(tester.takeException(), isNull);
    });
  }

  for (final cached in [false, true]) {
    testWidgets('Pinned QA seed offers HTTPS or verified reuse ($cached)', (tester) async {
      host.data.addAll({
        'step': 3,
        'name': 'Ubuntu 26.04.1 LTS (QA)',
        'version': '26.04.1',
        'distro': 'ubuntu-26.04',
        'engine': 'UML',
        'strategy': 'USER_MODE_KERNEL',
        'strategies': ['USER_MODE_KERNEL'],
        'umlCandidateLocalImportOnly': false,
        'umlCandidateCacheReady': cached,
        'umlCandidateArchiveName': 'ubuntu-26.04-server-cloudimg-arm64-root.tar.xz',
        'umlCandidateShaPrefix': 'ba571e764a70',
      });
      await open(tester, size: const Size(360, 800), scale: 1.3);
      await tap(tester, 'next');
      expect(find.textContaining('(QA) 26.04.1'), findsNothing);
      expect(find.textContaining(cached ? '重新校验本版本缓存' : '从官方 HTTPS 源下载'), findsOneWidget);
      expect(find.textContaining('ba571e764a70'), findsOneWidget);
      await tester.tap(find.byKey(const ValueKey('confirm_dialog_confirm_btn')));
      await tester.pumpAndSettle();
      expect(host.calls.last, 'create');
      expect(tester.takeException(), isNull);
    });
  }

  testWidgets('Fedora uses the project archive and shows the actual console user', (tester) async {
    host.data.addAll({
      'step': 3,
      'name': 'Fedora 45',
      'version': '45',
      'distro': 'fedora-45',
      'engine': 'UML 完整档',
      'strategy': 'USER_MODE_KERNEL',
      'strategies': ['USER_MODE_KERNEL'],
      'umlPublisher': 'Orchestella 项目',
      'terminalUser': 'student',
      'firstBootHint': '首次装配约 2 分钟。',
      'umlCandidateVersion': '45',
      'umlCandidateArchiveFormat': 'tar.gz',
      'umlCandidateArchiveName': 'Fedora-45-1.4-aarch64-uml-rootfs.tar.gz',
      'umlCandidateShaPrefix': '21506706d0e7',
    });
    await open(tester, size: const Size(360, 800), scale: 1.3);
    expect(find.text('额外系统升级'), findsNothing);
    expect(find.text('QEMU'), findsNothing);
    expect(find.textContaining('仅供隔离'), findsNothing);
    await tap(tester, 'next');
    expect(find.textContaining('终端登录用户  student'), findsWidgets);
    expect(find.textContaining('从Orchestella 项目 HTTPS 源下载'), findsOneWidget);
    expect(find.textContaining('21506706d0e7'), findsOneWidget);
    expect(find.textContaining('首次装配约 2 分钟'), findsWidgets);
    expect(tester.takeException(), isNull);
  });

  testWidgets('missing Void agent selects its own document before deployment', (tester) async {
    host.data.addAll({
      'name': 'Void Linux (QA)',
      'version': '20250202-musl',
      'distro': 'void',
      'strategy': null,
      'umlPublisher': 'Void Linux',
      'voidAgentRequired': true,
      'refusal': '请先导入 Void QA 关机代理。',
    });
    await open(tester);
    await tap(tester, 'voidAgent');
    expect(host.calls.last, 'voidAgent');
    expect(host.calls, isNot(contains('archive')));
    expect(host.calls, isNot(contains('create')));
    expect(tester.takeException(), isNull);
  });

  testWidgets('QA engine choice names the separate UML candidate', (
    tester,
  ) async {
    host.data['umlCandidateVersion'] = '16.1';
    await open(tester, size: const Size(360, 800), scale: 1.3);
    expect(find.text('UML · 测试'), findsOneWidget);
    expect(find.textContaining('UML 测试镜像 16.1'), findsOneWidget);
    expect(find.text('QEMU'), findsOneWidget);
    expect(host.calls, isNot(contains('create')));
    expect(tester.takeException(), isNull);
  });

  test('memory history keeps every cell square on phones and landscape', () {
    for (final size in const [
      Size(288, 63),
      Size(226, 54),
      Size(786, 106),
      Size(1440, 106),
    ]) {
      final grid = MemoryDotGrid(size);
      final cells = List.generate(ResourceHistory.limit, grid.cell);
      expect(cells.toSet().length, ResourceHistory.limit);
      for (final cell in cells) {
        expect(cell.width, closeTo(cell.height, .0001));
        expect(cell.left, greaterThanOrEqualTo(0));
        expect(cell.top, greaterThanOrEqualTo(0));
        expect(cell.right, lessThanOrEqualTo(size.width));
        expect(cell.bottom, lessThanOrEqualTo(size.height));
      }
    }
  });

  testWidgets(
    'each forward action names its destination, one action per frame',
    (tester) async {
      await open(tester, size: const Size(360, 800), reduceMotion: false);
      for (final title in ['分配资源', '配置存储', '核对配置', '创建实例']) {
        expect(
          find.descendant(of: target('next'), matching: find.text(title)),
          findsOneWidget,
        );
        if (title == '创建实例') break;
        await tester.tap(target('next'));
        for (var frame = 0; frame < 24; frame++) {
          await tester.pump(const Duration(milliseconds: 16));
          expect(target('next'), findsOneWidget);
          expect(find.byType(ErrorWidget), findsNothing);
          expect(tester.takeException(), isNull);
        }
      }
      expect(host.calls.where((c) => c == 'next'), hasLength(3));
      expect(host.calls, isNot(contains('create')));
      for (final option in ['editor', 'desktop', 'upgrade']) {
        expect(target(option), findsOneWidget);
      }
    },
  );

  testWidgets('hardware validation gives a recovery action without advancing', (
    tester,
  ) async {
    host.data.addAll({
      'step': 1,
      'hardwareError': '超过本机可用内存',
      'recoverRam': true,
    });
    await open(tester);
    await tap(tester, 'next');
    expect(find.text('超过本机可用内存'), findsOneWidget);
    expect(find.text('检查资源'), findsOneWidget);
    expect(target('recoverRam'), findsOneWidget);
    expect(host.calls, isNot(contains('next')));
  });

  testWidgets(
    'an early host event retires the pressed footer before its reply',
    (tester) async {
      host.data.addAll({'step': 2, 'canBack': true, 'distro': 'ubuntu'});
      await open(tester, size: const Size(360, 800), reduceMotion: false);
      final reply = Completer<Object?>();
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      messenger.setMockMethodCallHandler(channel, (call) {
        if (call.method == 'next') return reply.future;
        return host.handle(call);
      });
      final previousFooter = tester.element(target('actions_2'));
      await tester.tap(target('next'));
      await tester.pump(const Duration(milliseconds: 16));
      final snapshot = {...host.data, 'step': 3, 'revision': ++host.revision};
      await messenger.handlePlatformMessage(
        channel.name,
        channel.codec.encodeMethodCall(MethodCall('changed', snapshot)),
        (_) {},
      );
      await tester.pump(const Duration(milliseconds: 16));
      expect(previousFooter.mounted, isFalse);
      expect(find.text('核对配置'), findsNothing);
      expect(target('actions_3'), findsOneWidget);
      reply.complete(snapshot);
      for (var i = 0; i < 18; i++) {
        await tester.pump(const Duration(milliseconds: 16));
        expect(target('next'), findsOneWidget);
        expect(target('back'), findsOneWidget);
        expect(find.text('创建实例'), findsOneWidget);
        expect(find.text('核对配置'), findsNothing);
        expect(find.byType(ErrorWidget), findsNothing);
        expect(tester.takeException(), isNull);
      }
    },
  );

  for (final (tier, scale) in [
    (GlassTierValue.light, 1.0),
    (GlassTierValue.solid, 1.0),
    (GlassTierValue.light, 2.0),
  ]) {
    testWidgets('Debian viewport and step changes at 360dp, $tier, $scale×', (
      tester,
    ) async {
      const cpuNotice = 'AVF 硬件虚拟化当前仅支持 1 vCPU，此配置将回退到软件模拟。';
      const gpuNote = 'VirGL 驱动不可用，桌面与图形将使用 2D 渲染';
      host.data.addAll({'cpuNotice': cpuNotice, 'gpuNote': gpuNote});
      await open(
        tester,
        size: const Size(360, 800),
        scale: scale,
        tier: tier,
        reduceMotion: false,
      );
      final distro = target('distro_debian');
      expect(tester.widget<PreferenceChoice>(distro).selected, isTrue);
      final context = tester.element(distro);
      expect(MediaQuery.textScalerOf(context).scale(14), 14 * scale);
      final body = tester.getRect(
        find.byKey(const PageStorageKey('install_0')),
      );
      final button = tester.getRect(target('next'));
      expect(body.width, 360);
      expect(body.height, greaterThanOrEqualTo(3 * 48));
      expect(body.bottom, lessThanOrEqualTo(button.top));
      expect(button.height, greaterThanOrEqualTo(40));
      expect(button.bottom, lessThanOrEqualTo(800));
      expect(target('next').hitTestable(), findsOneWidget);

      await tester.tap(target('next'));
      for (var frame = 0; frame < 24; frame++) {
        await tester.pump(const Duration(milliseconds: 16));
        // The Prism form switches atomically. Two steps must never overlap.
        final count =
            distro.evaluate().length + target('cpu').evaluate().length;
        expect(count, 1, reason: 'frame $frame');
      }
      expect(target('cpu'), findsOneWidget);
      final semanticsHandle = tester.ensureSemantics();
      try {
        final cpuSemantics = tester.getSemantics(find.bySemanticsLabel('2 vCPU'));
        expect(cpuSemantics.identifier, 'install_cpu_value');
        expect(cpuSemantics.label, '2 vCPU');
      } finally {
        semanticsHandle.dispose();
      }
      expect(find.text(cpuNotice), findsOneWidget);
      expect(find.text(gpuNote), findsOneWidget);
      expect(target('back').hitTestable(), findsOneWidget);
      await tester.tap(target('back'));
      await tester.pumpAndSettle();
      expect(distro, findsOneWidget);
      expect(target('cpu'), findsNothing);
      expect(host.calls, ['read', 'next', 'back']);
    });
  }

  testWidgets('long text wraps at 320dp and 200% without hiding actions', (
    tester,
  ) async {
    const description = '基于 SUSE Linux Enterprise 构建。使用 Zypper 包管理器，定位企业环境。';
    final reason = '缺少本地种子，请先确认网络。' * 6;
    host.data.addAll({
      'description': description,
      'reason': reason,
      'test': 'Failed',
    });
    await open(tester, scale: 2);
    for (final text in [description, reason]) {
      final finder = find.text(text);
      await tester.ensureVisible(finder);
      final bounds = tester.getRect(finder);
      expect(bounds.left, greaterThanOrEqualTo(0));
      expect(bounds.right, lessThanOrEqualTo(320));
      expect(bounds.height, greaterThan(48));
      final paragraph = tester.renderObject<RenderParagraph>(finder);
      expect(paragraph.didExceedMaxLines, isFalse);
      expect(paragraph.text.toPlainText(), text);
    }
    expect(find.text('配置摘要'), findsNothing);
    await tap(tester, 'next');
    await tap(tester, 'next');
    await tap(tester, 'network');
    expect(host.calls.last, 'network');
    expect(target('next').hitTestable(), findsOneWidget);
  });

  testWidgets('identity keeps its input connection as the keyboard opens', (
    tester,
  ) async {
    host.data['step'] = 3;
    await open(tester, size: const Size(360, 800), reduceMotion: false);
    addTearDown(tester.view.resetViewInsets);
    for (final field in ['user', 'host']) {
      await tester.ensureVisible(target(field));
      final editor = find.descendant(
        of: target(field),
        matching: find.byType(EditableText),
      );
      await tester.showKeyboard(editor);
      await tester.pumpAndSettle();
      final initial = tester.state<EditableTextState>(editor);
      tester.testTextInput.enterText('orch');
      await tester.pump();
      for (final inset in [80.0, 240.0, 320.0, 600.0]) {
        tester.view.viewInsets = FakeViewPadding(
          bottom: inset * tester.view.devicePixelRatio,
        );
        await tester.pump(const Duration(milliseconds: 32));
        expect(tester.state<EditableTextState>(editor), same(initial));
        expect(tester.testTextInput.hasAnyClients, isTrue);
      }
      tester.testTextInput.enterText('orchdev');
      await tester.pumpAndSettle();
      expect(host.data[field], 'orchdev');
      tester.view.resetViewInsets();
      await tester.pumpAndSettle();
    }
  });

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
    'an explicit strategy unblocks pending preflight and survives going back',
    (tester) async {
      host.data.addAll({'step': 3, 'pending': true, 'engine': null});
      await open(tester);
      expect(find.text('正在预检本机能力…'), findsOneWidget);
      expect(target('archive'), findsNothing);
      await tap(tester, 'next');
      expect(find.text('确认部署'), findsNothing);
      await tap(tester, 'strategy_SOFTWARE_VIRTUALIZATION');
      expect(host.calls.last, 'strategy');
      expect(find.text('QEMU 软件模拟'), findsOneWidget);
      expect(target('archive'), findsOneWidget);
      await tap(tester, 'back');
      await tap(tester, 'next');
      expect(find.text('QEMU 软件模拟'), findsOneWidget);
      expect(host.calls, isNot(contains('create')));
    },
  );

  testWidgets('disk and mirror selectors carry actual values to review', (
    tester,
  ) async {
    host.data.addAll({'step': 2, 'disk': '7', 'diskGb': 7, 'preset': null});
    await open(tester);
    await tap(tester, 'preset_32');
    await tap(tester, 'manual_true');
    expect(host.data['mirror'], 1);
    final mirror = find.text('清华大学开源软件镜像站');
    await tester.ensureVisible(mirror);
    await tester.tap(mirror);
    await tester.pumpAndSettle();
    expect(host.data['mirror'], 2);
    await tap(tester, 'next');
    expect(find.textContaining('稀疏磁盘 32 GiB'), findsOneWidget);
    expect(find.textContaining('清华大学开源软件镜像站'), findsOneWidget);
    expect(find.textContaining('未挂载共享目录'), findsNothing);
    await tap(tester, 'step_2');
    await tap(tester, 'manual_false');
    expect(host.data['mirror'], 0);
    expect(mirror, findsNothing);
    expect(host.calls.where((c) => c == 'mirror'), hasLength(3));
  });

  testWidgets('a rebuilt installer restores only the last identity editor', (
    tester,
  ) async {
    host.data['step'] = 3;
    await open(tester);
    await tester.ensureVisible(target('host'));
    await tester.enterText(target('host'), 'focus-host');
    await tester.pumpAndSettle();
    expect(host.data['focus'], 'host');
    await tester.pumpWidget(const SizedBox.shrink());
    await open(tester);
    EditableText editor(String key) => tester.widget(
      find.descendant(of: target(key), matching: find.byType(EditableText)),
    );
    expect(editor('host').controller.text, 'focus-host');
    expect(editor('host').focusNode.hasFocus, isTrue);
    expect(editor('user').focusNode.hasFocus, isFalse);
  });

  for (final phase in ['CheckingInput', 'Provisioning']) {
    testWidgets('back requires confirmation before stopping $phase', (
      tester,
    ) async {
      host.data.addAll({
        'step': 3,
        'creating': true,
        'phase': phase,
        'canCancel': true,
      });
      await open(tester);
      expect(target('archive'), findsNothing);
      expect(target('user'), findsNothing);
      expect(find.text('停止部署').hitTestable(), findsOneWidget);
      await tester.binding.handlePopRoute();
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const ValueKey('confirm_dialog_cancel_btn')));
      await tester.pumpAndSettle();
      expect(host.calls, ['read']);
      await tester.binding.handlePopRoute();
      await tester.pumpAndSettle();
      await tester.tap(
        find.byKey(const ValueKey('confirm_dialog_confirm_btn')),
      );
      await tester.pumpAndSettle();
      expect(host.calls, ['read', 'stop']);
      expect(target('user'), findsOneWidget);
    });
  }

  for (final phase in ['Stopping', 'Finalizing']) {
    testWidgets('cannot cancel or submit again while $phase', (tester) async {
      host.data.addAll({
        'step': 3,
        'creating': true,
        'phase': phase,
        'canCancel': false,
      });
      await open(tester);
      expect(find.text('请稍候'), findsOneWidget);
      expect(target('archive'), findsNothing);
      expect(target('strategy_SOFTWARE_VIRTUALIZATION'), findsNothing);
      await tap(tester, 'next');
      await tester.binding.handlePopRoute();
      await tester.pumpAndSettle();
      expect(
        find.byKey(const ValueKey('confirm_dialog_confirm_btn')),
        findsNothing,
      );
      expect(host.calls, ['read']);
    });
  }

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
      expect(find.text('下载中').hitTestable(), findsOneWidget);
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
        'folderNotice': '旧目录授权提示',
        'folder': '旧目录名',
        'mirror': 1,
      });
      await open(tester);
      expect(target('smaller'), findsOneWidget);
      expect(target('folder'), findsNothing);
      expect(target('shared'), findsNothing);
      expect(find.textContaining('旧目录'), findsNothing);
      expect(find.textContaining('/mnt/shared'), findsNothing);
      expect(find.textContaining('终端 → 文件 → 项目目录与开发模板'), findsOneWidget);
      expect(find.textContaining('SFTP'), findsOneWidget);
      expect(find.text('联网后重试'), findsOneWidget);
      await tap(tester, 'next');
      expect(host.calls, ['read']);
      await tap(tester, 'smaller');
      expect(host.calls.last, 'preset');
      expect(host.data['preset'], 4);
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
