import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/data/repositories/workspace_repository.dart';
import 'package:orchestella_flutter/data/services/recent_history_store.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/features/instances/instances_screen.dart';
import 'package:orchestella_flutter/ui/features/workstation/widgets/instance_switcher_section.dart';
import 'package:orchestella_flutter/ui/features/workstation/workstation_view_model.dart';

import '../helpers/workspace_finder.dart';
import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

class _Store implements RecentHistoryStore {
  List<String>? ids;
  bool fail = false;
  @override
  Future<List<String>?> read() async => ids?.toList();
  @override
  Future<void> write(List<String> values) async {
    if (fail) throw StateError('not saved');
    ids = values.toList();
  }
}

WorkspaceSnapshot _fixture(int n) {
  final sample = buildSampleSnapshot(reduceMotion: true);
  return copySnapshot(
    sample,
    instances: [
      if (n > 0) sample.instances.first,
      for (int i = 1; i < n; i++)
        InstanceSummary.decode(sample.instances[1].encode())
          ..id = 'lab-$i'
          ..name = switch (i) {
            1 => '研究环境 · Linux 构建',
            2 => 'Alpine · 工具链',
            3 => '构建与测试 · OpenSSL 工具链',
            87 => '构建与测试 · العربية · 東京 · 긴 이름 · übermäßig lange Bezeichnung für ein Systemabbild',
            97 || 98 => '移动端 · Atlas',
            99 => '月光工作站 Tokyo',
            _ => '模拟实验室 $i',
          }
          ..distroId = i.isEven ? 'alpine' : 'debian'
          ..hostname = i == 97 || i == 98 ? 'same-host' : 'host-$i',
    ],
  );
}

Finder key(String id) => workspaceTarget(id);
final field = key('instances_search_field');

Future<void> tap(WidgetTester tester, String id) async {
  final target = key(id);
  if (target.hitTestable().evaluate().isEmpty) {
    await tester.ensureVisible(target);
    await tester.pumpAndSettle();
  }
  await tester.tap(target);
  await tester.pumpAndSettle();
}

Future<void> shot(WidgetTester tester, GlobalKey boundary, String name) async {
  final base = Platform.environment['ORCHESTELLA_UI_EVIDENCE_DIR'];
  if (base == null) return;
  await tester.runAsync(() async {
    final render =
        boundary.currentContext!.findRenderObject()! as RenderRepaintBoundary;
    final image = await render.toImage(pixelRatio: 2);
    final bytes = await image.toByteData(format: ui.ImageByteFormat.png);
    image.dispose();
    final dir = Directory('$base/instance_catalog')
      ..createSync(recursive: true);
    File('${dir.path}/$name.png').writeAsBytesSync(bytes!.buffer.asUint8List());
  });
}

Future<GlobalKey> pumpApp(
  WidgetTester tester,
  FakeWorkspaceBridgeService bridge, {
  RecentHistoryStore? store,
}) async {
  final boundary = GlobalKey();
  // Give both MediaQuery and layout a phone viewport, including the dock.
  tester.view.devicePixelRatio = 1;
  tester.view.physicalSize = const Size(412, 892);
  addTearDown(tester.view.resetDevicePixelRatio);
  addTearDown(tester.view.resetPhysicalSize);
  await tester.pumpWidget(
    RepaintBoundary(
      key: boundary,
      child: OrchestellaFlutterApp(
        bridgeService: bridge,
        recentHistoryStore: store,
      ),
    ),
  );
  await tester.pumpAndSettle();
  return boundary;
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  testWidgets(
    'Escape preserves IME composition and a held key does not dismiss search twice',
    (tester) async {
      final bridge = FakeWorkspaceBridgeService(initialSnapshot: _fixture(4));
      await pumpApp(tester, bridge);
      await tap(tester, 'dock_item_instances');
      await tap(tester, 'instances_search_field');
      final editor = tester.widget<TextField>(field);
      const editing = TextEditingValue(
        text: '研究环境',
        selection: TextSelection.collapsed(offset: 4),
        composing: TextRange(start: 2, end: 4),
      );
      tester.testTextInput.updateEditingValue(editing);
      await tester.pumpAndSettle();
      tester.view.physicalSize = const Size(892, 412);
      tester.view.viewInsets = const FakeViewPadding(bottom: 190);
      addTearDown(tester.view.resetViewInsets);
      await tester.pumpAndSettle();
      await tester.sendKeyEvent(LogicalKeyboardKey.escape);
      await tester.pumpAndSettle();
      expect(editor.controller!.value, editing);
      expect(editor.focusNode!.hasPrimaryFocus, isTrue);
      tester.testTextInput.updateEditingValue(
        editing.copyWith(composing: TextRange.empty),
      );
      await tester.pumpAndSettle();
      await tester.sendKeyDownEvent(LogicalKeyboardKey.escape);
      await tester.sendKeyRepeatEvent(LogicalKeyboardKey.escape);
      await tester.sendKeyUpEvent(LogicalKeyboardKey.escape);
      await tester.pumpAndSettle();
      expect(editor.controller!.text, isEmpty);
      expect(editor.focusNode!.hasPrimaryFocus, isTrue);
      await tester.sendKeyEvent(LogicalKeyboardKey.escape);
      await tester.pumpAndSettle();
      expect(editor.focusNode!.hasFocus, isFalse);
    },
  );

  testWidgets(
    'shared-kernel terminal opens only on request and recovers from an unavailable tool',
    (tester) async {
      const channel = MethodChannel('orchestella/compat/v1');
      final messenger = tester.binding.defaultBinaryMessenger;
      var attempts = 0;
      messenger.setMockMethodCallHandler(channel, (call) async {
        if (call.method == 'available') return true;
        expect(call.method, 'open');
        expect(call.arguments, isNull);
        if (++attempts == 1) throw PlatformException(code: 'UNAVAILABLE');
        return null;
      });
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
      final bridge = FakeWorkspaceBridgeService(initialSnapshot: _fixture(0));
      await pumpApp(tester, bridge);
      tester.view.physicalSize = const Size(320, 840);
      await tester.pumpAndSettle();
      await tap(tester, 'dock_item_instances');
      final entry = key('instances_open_compat');
      expect(tester.getSize(entry).height, greaterThanOrEqualTo(48));
      expect(tester.getSize(key('compat_usage')), const Size.square(48));
      await tap(tester, 'compat_usage');
      expect(find.textContaining('仍以应用身份运行'), findsOneWidget);
      expect(find.textContaining('isolation'), findsOneWidget);
      expect(find.textContaining('4 MiB'), findsOneWidget);
      expect(find.textContaining('清除应用数据'), findsOneWidget);
      await tap(tester, 'confirm_dialog_cancel_btn');
      expect(attempts, 0);
      await tap(tester, 'instances_open_compat');
      expect(key('compat_open_error'), findsOneWidget);
      expect(find.textContaining('ARM64 命令行工具'), findsOneWidget);
      await tap(tester, 'compat_usage');
      await tap(tester, 'confirm_dialog_confirm_btn');
      expect(attempts, 2);
      expect(key('compat_open_error'), findsNothing);
      expect(key('instances_empty_create_btn'), findsOneWidget);
      await tester.enterText(field, 'debian');
      await tester.pumpAndSettle();
      expect(entry, findsNothing);
      expect(tester.takeException(), isNull);
    },
  );

  for (final state in ['missing', 'unavailable', 'failed', 'malformed']) {
    testWidgets('hide lite terminal when native probe is $state', (
      tester,
    ) async {
      const channel = MethodChannel('orchestella/compat/v1');
      final messenger = tester.binding.defaultBinaryMessenger;
      if (state != 'missing') {
        messenger.setMockMethodCallHandler(channel, (call) async {
          expect(call.method, 'available');
          expect(call.arguments, isNull);
          if (state == 'failed') throw PlatformException(code: 'UNAVAILABLE');
          return state == 'malformed' ? 'true' : false;
        });
        addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
      }
      await pumpApp(
        tester,
        FakeWorkspaceBridgeService(initialSnapshot: _fixture(0)),
      );
      await tap(tester, 'dock_item_instances');
      expect(key('instances_open_compat'), findsNothing);
      expect(key('compat_usage'), findsNothing);
      expect(key('instances_empty_create_btn'), findsOneWidget);
      expect(tester.takeException(), isNull);
    });
  }

  testWidgets(
    '100 rows: search below the fold by name, ID and host; details restore query and filters',
    (tester) async {
      final bridge = FakeWorkspaceBridgeService(initialSnapshot: _fixture(100));
      final boundary = await pumpApp(tester, bridge);
      await tap(tester, 'dock_item_instances');
      expect(key('instances_open_compat'), findsNothing);
      expect(key('instance_card_lab-99'), findsNothing);
      expect(field.hitTestable(), findsOneWidget);
      await shot(tester, boundary, 'catalog');
      await tester.enterText(field, '  月光   TOKYO ');
      await tester.pumpAndSettle();
      expect(key('instance_detail_btn_lab-99').hitTestable(), findsOneWidget);
      expect(find.text('找到 1 个实例'), findsOneWidget);
      await shot(tester, boundary, 'name_match');
      await tap(tester, 'instances_clear_search_btn');
      await tester.enterText(field, 'same-host');
      await tester.pumpAndSettle();
      expect(key('instance_identity_lab-97'), findsOneWidget);
      expect(key('instance_identity_lab-98'), findsOneWidget);
      await shot(tester, boundary, 'duplicates');
      await tap(tester, 'instances_filter_stopped');
      await tap(tester, 'instances_options_btn');
      await tap(tester, 'instances_distro_debian');
      await tap(tester, 'instances_options_btn');
      await tap(tester, 'instances_sort_name');
      expect(key('instance_card_lab-98'), findsNothing);
      await tap(tester, 'instance_detail_btn_lab-97');
      expect(key('instance_detail_lab-97'), findsOneWidget);
      await tester.binding.handlePopRoute();
      await tester.pumpAndSettle();
      expect(tester.widget<TextField>(field).controller!.text, 'same-host');
      expect(key('instance_card_lab-97'), findsOneWidget);
      expect(key('instance_card_lab-98'), findsNothing);
      expect(find.text('按名称'), findsOneWidget);
      await tester.enterText(field, 'none-1000');
      await tester.pumpAndSettle();
      expect(key('instances_filter_empty_state'), findsOneWidget);
      await shot(tester, boundary, 'no_match');
      await tap(tester, 'instances_reset_filter_btn');
      expect(find.text('按名称'), findsNothing);
      await tester.enterText(field, 'lab-98');
      await tester.pumpAndSettle();
      expect(key('instance_card_lab-98'), findsOneWidget);
      await tap(tester, 'dock_item_workstation');
      await tap(tester, 'workstation_all_instances_btn');
      expect(tester.widget<TextField>(field).controller!.text, isEmpty);
      expect(key('instance_card_inst-ubuntu'), findsOneWidget);
      expect(bridge.deleteInstanceCalls, isEmpty);
    },
  );

  testWidgets(
    'pinned search always reachable; detail preserves deep scroll and shorter lists recover',
    (tester) async {
      final bridge = FakeWorkspaceBridgeService(initialSnapshot: _fixture(105));
      final boundary = await pumpApp(tester, bridge);
      await tap(tester, 'dock_item_instances');
      final scroll = key('instances_scroll_view');
      double position() =>
          tester.widget<CustomScrollView>(scroll).controller!.offset;
      await tester.drag(scroll, const Offset(0, -1420));
      await tester.pumpAndSettle();
      final before = position();
      expect(before, greaterThan(600));
      expect(field.hitTestable(), findsOneWidget);
      await shot(tester, boundary, 'pinned');
      final detail = find
          .byWidgetPredicate(
            (w) => w.key.toString().contains('instance_detail_btn_lab-'),
          )
          .hitTestable()
          .first;
      await tester.tap(detail);
      await tester.pumpAndSettle();
      await tester.binding.handlePopRoute();
      await tester.pumpAndSettle();
      expect(position(), closeTo(before, 1));
      await tester.enterText(field, '月光');
      await tester.pumpAndSettle();
      expect(key('instance_detail_btn_lab-99').hitTestable(), findsOneWidget);
      await tap(tester, 'instances_clear_search_btn');
      await tester.drag(scroll, const Offset(0, -1450));
      await tester.pumpAndSettle();
      bridge.pushHostSnapshot(copySnapshot(_fixture(2), version: 4));
      await tester.pumpAndSettle();
      expect(field.hitTestable(), findsOneWidget);
      expect(key('instance_card_inst-ubuntu').hitTestable(), findsOneWidget);
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets(
    'history only: cancel, undo, persist empty, repopulate on use, preserve all 14 disks and IDs',
    (tester) async {
      final snapshot = _fixture(14);
      final bridge = FakeWorkspaceBridgeService(initialSnapshot: snapshot);
      final store = _Store();
      final originals = [for (final i in snapshot.instances) (i.id, i.diskGb)];
      final boundary = await pumpApp(tester, bridge, store: store);
      expect(key('recent_clear_btn').hitTestable(), findsOneWidget);
      await tap(tester, 'recent_clear_btn');
      expect(find.textContaining('不会删除实例或磁盘'), findsOneWidget);
      await shot(tester, boundary, 'clear_confirmation');
      await tap(tester, 'recent_clear_cancel_btn');
      expect(store.ids, isNull);
      await tap(tester, 'recent_expand_btn');
      expect(key('switch_instance_lab-6'), findsOneWidget);
      await tap(tester, 'recent_clear_btn');
      await tap(tester, 'recent_clear_confirm_btn');
      expect(store.ids, isEmpty);
      expect(key('switch_instance_lab-1'), findsNothing);
      expect(
        tester.getBottomRight(key('recent_clear_undo_btn')).dy,
        lessThan(tester.getTopLeft(key('workstation_floating_dock')).dy),
      );
      await shot(tester, boundary, 'clear_undo');
      await tap(tester, 'recent_clear_undo_btn');
      expect(key('recent_clear_notice'), findsNothing);
      expect(key('switch_instance_lab-1'), findsOneWidget);
      expect(key('switch_instance_lab-3'), findsNothing);
      await tap(tester, 'recent_clear_btn');
      await tap(tester, 'recent_clear_confirm_btn');
      expect(store.ids, isEmpty);
      await tester.pumpWidget(const SizedBox.shrink());
      await tester.pumpAndSettle();
      final again = FakeWorkspaceBridgeService(initialSnapshot: snapshot);
      await pumpApp(tester, again, store: store);
      expect(find.text('暂无最近记录'), findsOneWidget);
      expect(key('switch_instance_lab-1'), findsNothing);
      await tap(tester, 'workstation_all_instances_btn');
      await tester.enterText(field, 'host-13');
      await tester.pumpAndSettle();
      await tap(tester, 'instance_detail_btn_lab-13');
      await tester.binding.handlePopRoute();
      await tester.pumpAndSettle();
      await tap(tester, 'dock_item_workstation');
      expect(key('switch_instance_lab-13'), findsOneWidget);
      expect(key('switch_instance_lab-1'), findsNothing);
      expect(store.ids, ['lab-13']);
      for (final fake in [bridge, again]) {
        expect(fake.selectInstanceCalls, isEmpty);
        expect(fake.startInstanceCalls, isEmpty);
        expect(fake.stopInstanceCalls, isEmpty);
        expect(fake.deleteInstanceCalls, isEmpty);
        expect(fake.cloneInstanceCalls, isEmpty);
        expect(fake.exportBackupCalls, isEmpty);
        expect(fake.currentSnapshot.activeInstanceId, 'inst-ubuntu');
        expect([
          for (final i in fake.currentSnapshot.instances) (i.id, i.diskGb),
        ], originals);
      }
    },
  );

  testWidgets(
    'clear notice expires inside recent instances without another tap',
    (tester) async {
      final bridge = FakeWorkspaceBridgeService(initialSnapshot: _fixture(14));
      final store = _Store();
      await pumpApp(tester, bridge, store: store);
      tester.view.physicalSize = const Size(360, 800);
      await tester.pumpAndSettle();
      expect(key('recent_clear_btn').hitTestable(), findsOneWidget);
      await tap(tester, 'recent_clear_btn');
      await tap(tester, 'recent_clear_confirm_btn');
      await tester.pump(const Duration(seconds: 5));
      expect(key('recent_clear_undo_btn').hitTestable(), findsOneWidget);
      expect(
        find.descendant(
          of: find.byType(InstanceSwitcherSection),
          matching: key('recent_clear_notice'),
        ),
        findsOneWidget,
      );
      expect(find.byType(SnackBar), findsNothing);
      expect(find.text('已清空最近记录'), findsOneWidget);
      // A host refresh must not reset the timer or repopulate shortcuts.
      bridge.pushHostSnapshot(copySnapshot(_fixture(14), version: 4));
      await tester.pumpAndSettle();
      await tester.pump(const Duration(seconds: 3));
      await tester.pumpAndSettle();
      expect(key('recent_clear_undo_btn'), findsNothing);
      expect(find.text('已清空最近记录'), findsNothing);
      expect(find.text('暂无最近记录'), findsOneWidget);
      expect(store.ids, isEmpty);
      expect(bridge.deleteInstanceCalls, isEmpty);
    },
  );

  testWidgets('a history notice never follows the user into other tabs', (
    tester,
  ) async {
    final bridge = FakeWorkspaceBridgeService(initialSnapshot: _fixture(14));
    final store = _Store();
    await pumpApp(tester, bridge, store: store);
    await tap(tester, 'recent_clear_btn');
    await tap(tester, 'recent_clear_confirm_btn');
    expect(key('recent_clear_undo_btn'), findsOneWidget);
    await tap(tester, 'dock_item_instances');
    expect(key('recent_clear_notice'), findsNothing);
    await tap(tester, 'dock_item_workstation');
    expect(key('recent_clear_undo_btn'), findsNothing);
    await tester.pump(const Duration(seconds: 8));
    expect(tester.takeException(), isNull);
    expect(store.ids, isEmpty);
  });

  testWidgets(
    'undo failure stays inline, is bounded, and does not restore shortcuts',
    (tester) async {
      final bridge = FakeWorkspaceBridgeService(initialSnapshot: _fixture(14));
      final store = _Store()..fail = true;
      await pumpApp(tester, bridge, store: store);
      await tap(tester, 'recent_clear_btn');
      await tap(tester, 'recent_clear_confirm_btn');
      expect(find.text('未能保存，最近记录已保留'), findsOneWidget);
      expect(key('recent_clear_undo_btn'), findsNothing);
      expect(key('switch_instance_lab-1'), findsOneWidget);
      await tester.pump(const Duration(seconds: 8));
      expect(key('recent_clear_notice'), findsNothing);
      store.fail = false;
      await tap(tester, 'recent_clear_btn');
      await tap(tester, 'recent_clear_confirm_btn');
      store.fail = true;
      await tap(tester, 'recent_clear_undo_btn');
      expect(find.text('未能恢复最近记录'), findsOneWidget);
      expect(key('recent_clear_undo_btn'), findsNothing);
      expect(key('switch_instance_lab-1'), findsNothing);
      await tester.pump(const Duration(seconds: 8));
      expect(key('recent_clear_notice'), findsNothing);
      expect(store.ids, isEmpty);
      expect(bridge.deleteInstanceCalls, isEmpty);
    },
  );

  testWidgets(
    'stale active ID and history never reselect a removed guest on reopen',
    (tester) async {
      final store = _Store()..ids = ['lab-1', 'deleted', 'lab-2'];
      final sample = _fixture(3);
      sample.instances = sample.instances.reversed.toList();
      sample.activeInstanceId = 'deleted';
      final bridge = FakeWorkspaceBridgeService(initialSnapshot: sample);
      final repo = WorkspaceRepository(bridge: bridge);
      final vm = WorkstationViewModel(
        repository: repo,
        recentHistoryStore: store,
      );
      await vm.initialize();
      expect(vm.activeInstance?.id, 'inst-ubuntu');
      expect(vm.recentInstances.map((item) => item.id), ['lab-1', 'lab-2']);
      expect(store.ids, ['lab-1', 'deleted', 'lab-2']);
      vm.openInstanceDetail('lab-1');
      await tester.pump();
      expect(store.ids, ['lab-1', 'lab-2']);
      expect(bridge.selectInstanceCalls, isEmpty);
      vm.dispose();
      repo.dispose();
    },
  );

  testWidgets(
    'history failure rolls back, failed use does not revive shortcuts',
    (tester) async {
      final store = _Store()..fail = true;
      final bridge = FakeWorkspaceBridgeService(initialSnapshot: _fixture(14));
      final repo = WorkspaceRepository(bridge: bridge);
      final vm = WorkstationViewModel(
        repository: repo,
        recentHistoryStore: store,
      );
      await vm.initialize();
      expect(await vm.clearRecentHistory(), isNull);
      expect(vm.recentInstances.first.id, 'lab-1');
      store.fail = false;
      final undo = await vm.clearRecentHistory();
      expect(undo, isNotNull);
      await vm.selectInstance('missing-id');
      expect(vm.recentInstances, isEmpty);
      vm.openInstanceDetail('lab-9');
      vm.closeInstanceDetail();
      await tester.pump();
      expect(await undo!(), isTrue);
      expect(vm.recentInstances.first.id, 'lab-9');
      expect(vm.recentInstances.length, 6);
      expect(await undo(), isFalse);
      vm.dispose();
      repo.dispose();
    },
  );

  testWidgets(
    'Android history protocol distinguishes absent from cleared without any broad mutation',
    (tester) async {
      const channel = MethodChannel('orchestella/recent_instances/v1');
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      final calls = <String>[];
      List<String>? saved;
      messenger.setMockMethodCallHandler(channel, (call) async {
        calls.add(call.method);
        if (call.method == 'write') {
          saved = (call.arguments as List).cast<String>();
          return null;
        }
        return saved;
      });
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
      const store = AndroidRecentHistoryStore();
      expect(await store.read(), isNull);
      await store.write(['lab-7', 'lab-4']);
      expect(await store.read(), ['lab-7', 'lab-4']);
      await store.write([]);
      expect(await store.read(), isEmpty);
      expect(calls, ['read', 'write', 'read', 'write', 'read']);
    },
  );

  testWidgets(
    'empty, 320 dp RTL at 200%, and wide paired rows remain operable',
    (tester) async {
      final bridge = FakeWorkspaceBridgeService(initialSnapshot: _fixture(0));
      final repo = WorkspaceRepository(bridge: bridge);
      final vm = WorkstationViewModel(repository: repo);
      await vm.initialize();
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final theme = OpticalThemeData.lightDefault();
      Future<void> render(
        double width,
        double scale,
        TextDirection direction,
      ) async {
        await tester.binding.setSurfaceSize(Size(width, 1000));
        await tester.pumpWidget(
          MaterialApp(
            theme: theme.toMaterialTheme(),
            home: Directionality(
              textDirection: direction,
              child: MediaQuery(
                data: MediaQueryData(
                  size: Size(width, 1000),
                  textScaler: TextScaler.linear(scale),
                ),
                child: OpticalTheme(
                  data: theme,
                  reduceMotion: true,
                  child: Scaffold(
                    body: InstancesScreen(
                      viewModel: vm,
                      dockHeightReserve: 96,
                      compact: false,
                      onCreateInstance: () {},
                    ),
                  ),
                ),
              ),
            ),
          ),
        );
        await tester.pumpAndSettle();
      }

      await render(320, 2, TextDirection.rtl);
      expect(key('instances_empty_create_btn'), findsOneWidget);
      bridge.pushHostSnapshot(copySnapshot(_fixture(100), version: 3));
      await render(320, 2, TextDirection.rtl);
      await tester.enterText(field, 'العربية');
      await tester.pumpAndSettle();
      expect(key('instance_card_lab-87'), findsOneWidget);
      expect(
        tester.getSize(key('instances_clear_search_btn')).height,
        greaterThanOrEqualTo(48),
      );
      expect(tester.takeException(), isNull);
      await tap(tester, 'instances_clear_search_btn');
      await render(1120, 1, TextDirection.ltr);
      expect(
        tester.getTopLeft(key('instance_card_inst-ubuntu')).dy,
        tester.getTopLeft(key('instance_card_lab-1')).dy,
      );
      expect(tester.takeException(), isNull);
      await tester.pumpWidget(const SizedBox.shrink());
      vm.dispose();
      repo.dispose();
    },
  );
}
