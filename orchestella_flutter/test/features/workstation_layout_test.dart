import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/rendering.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/features/workstation/widgets/resource_activity.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';
import '../helpers/workspace_finder.dart';

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  for (final scale in [1.0, 1.3, 2.0]) {
    testWidgets('workstation insets and reachable controls at ${scale}x', (
      tester,
    ) async {
      final view = tester.view;
      view.devicePixelRatio = 1;
      addTearDown(view.resetDevicePixelRatio);
      addTearDown(view.resetPhysicalSize);
      addTearDown(view.resetPadding);
      addTearDown(view.resetViewPadding);
      addTearDown(view.resetSystemGestureInsets);
      tester.platformDispatcher.textScaleFactorTestValue = scale;
      addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
      final boundary = GlobalKey();
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(
          themeId: 'everforest',
          reduceMotion: true,
        ),
      );

      for (final (width, height, left, right) in const [
        (320.0, 680.0, 0.0, 0.0),
        (360.0, 800.0, 0.0, 0.0),
        (412.0, 892.0, 0.0, 0.0),
        (640.0, 320.0, 48.0, 0.0),
        (740.0, 360.0, 0.0, 56.0),
        (1080.0, 650.0, 0.0, 0.0),
        (440.0, 380.0, 0.0, 0.0),
      ]) {
        final id = '${width.toInt()}x${height.toInt()}-$scale';
        final insets = FakeViewPadding(
          top: 24,
          bottom: 24,
          left: left,
          right: right,
        );
        view.physicalSize = Size(width, height);
        view.padding = insets;
        view.viewPadding = insets;
        view.systemGestureInsets = const FakeViewPadding(bottom: 24);
        await tester.pumpWidget(
          RepaintBoundary(
            key: boundary,
            child: OrchestellaFlutterApp(bridgeService: bridge),
          ),
        );
        await tester.pumpAndSettle();
        final safe = Rect.fromLTRB(left, 24, width - right, height - 24);

        Rect check(String key) {
          final target = workspaceTarget(key);
          final box = tester.getRect(target);
          expect(
            box.shortestSide,
            greaterThanOrEqualTo(48),
            reason: '$id $key',
          );
          expect(box.intersect(safe), box, reason: '$id $key');
          expect(target.hitTestable(), findsOneWidget, reason: '$id $key');
          if (Platform.environment.containsKey('ORCHESTELLA_UI_EVIDENCE_DIR')) {
            debugPrint('$id $key $box');
          }
          return box;
        }

        Future<void> capture(String page) async {
          expect(tester.takeException(), isNull, reason: '$id $page');
          final base = Platform.environment['ORCHESTELLA_UI_EVIDENCE_DIR'];
          if (base == null) return;
          final labels = <String>[];
          for (final element in find.byType(Text).evaluate()) {
            final render = element.renderObject;
            if (render is! RenderBox || !render.hasSize) continue;
            if (!safe.contains(
              render.localToGlobal(render.size.center(Offset.zero)),
            )) {
              continue;
            }
            final text = element.widget as Text;
            labels.add(text.data ?? text.textSpan!.toPlainText());
          }
          debugPrint('$id $page ${labels.join(" | ")}');
          await tester.runAsync(() async {
            final layer =
                boundary.currentContext!.findRenderObject()!
                    as RenderRepaintBoundary;
            final image = await layer.toImage(pixelRatio: 2);
            final png = await image.toByteData(format: ui.ImageByteFormat.png);
            image.dispose();
            final dir = Directory(base)..createSync(recursive: true);
            File('${dir.path}/$id-$page.png')
                .writeAsBytesSync(png!.buffer.asUint8List());
          });
        }

        Future<void> tap(String key) async {
          final target = workspaceTarget(key);
          if (target.hitTestable().evaluate().isEmpty ||
              tester.getRect(target).intersect(safe) !=
                  tester.getRect(target)) {
            await Scrollable.ensureVisible(
              tester.element(target),
              alignment: .15,
            );
            await tester.pumpAndSettle();
          }
          check(key);
          await tester.tap(target);
          await tester.pumpAndSettle();
        }

        await capture('home');
        expect(workspaceTarget('host_storage_distribution'), findsNothing);
        final dock = tester.getRect(
          workspaceTarget('floating_glass_dock_pane'),
        );
        final viewport = tester.getRect(
          workspaceTarget('workstation_scroll_view'),
        );
        expect(viewport.overlaps(dock), isFalse, reason: '$id stationary dock');
        for (final key in [
          'primary_cta_btn',
          'secondary_detail_btn',
          'secondary_services_btn',
          'secondary_stop_btn',
        ]) {
          final action = check(key);
          expect(action.overlaps(dock), isFalse, reason: '$id $key under dock');
        }
        expect(
          MediaQuery.textScalerOf(
            tester.element(workspaceTarget('primary_instance_name')),
          ).scale(14),
          closeTo(14 * scale, .01),
        );
        final theme = check('workstation_theme_studio_btn');
        final refresh = check('workstation_refresh_btn');
        final menu = check('workstation_tools_btn');
        expect(theme.overlaps(refresh) || refresh.overlaps(menu), isFalse);
        await tap('workstation_tools_btn');
        expect(find.text('工作站工具'), findsOneWidget);
        await capture('tools');
        final close = find.byTooltip('关闭');
        final closeRect = tester.getRect(close);
        expect(closeRect.shortestSide, greaterThanOrEqualTo(48));
        expect(closeRect.intersect(safe), closeRect);
        expect(close.hitTestable(), findsOneWidget);
        await Scrollable.ensureVisible(
          tester.element(workspaceTarget('menu_action_about')),
        );
        await tester.pumpAndSettle();
        check('menu_action_about');
        await tester.binding.handlePopRoute();
        await tester.pumpAndSettle();
        final checkDetails = width == 412 || width == 640;
        if (checkDetails) {
          await tap('secondary_detail_btn');
          await capture('instance-detail');
          await tap('detail_sheet_close_btn');
          for (final resource in ['cpu', 'ram', 'storage']) {
            await tap('telemetry_${resource}_slot');
            final back = workspaceTarget('resource_overview');
            await Scrollable.ensureVisible(tester.element(back));
            await tester.pumpAndSettle();
            check('resource_overview');
            expect(find.textContaining('更新于'), findsOneWidget);
            await capture('$resource-detail');
            await tap('resource_overview');
          }
          Scrollable.of(
            tester.element(workspaceTarget('workstation_tools_btn')),
          ).position.jumpTo(0);
          await tester.pumpAndSettle();
        }
        await tap('dock_item_hardware');
        await capture('hardware');
        expect(
          tester
              .getRect(workspaceTarget('hardware_scroll_view'))
              .overlaps(dock),
          isFalse,
          reason: '$id hardware viewport under dock',
        );
        check('hardware_refresh_btn');
        if (checkDetails) {
          await tap('hardware_ram_available');
          final body = find.textContaining('分配安全上限');
          expect(body, findsOneWidget);
          await capture('hardware-detail');
          if (height == 320 && scale == 2) {
            final position = Scrollable.of(tester.element(body)).position;
            expect(position.maxScrollExtent, greaterThan(0));
            await tester.dragFrom(
              tester.getTopLeft(body) + const Offset(24, 16),
              const Offset(0, -240),
            );
            await tester.pumpAndSettle();
            expect(position.pixels, closeTo(position.maxScrollExtent, .01));
            await capture('hardware-detail-end');
          }
          await tap('hardware_resource_close');
          Scrollable.of(tester.element(workspaceTarget('hardware_refresh_btn')))
              .position
              .jumpTo(0);
          await tester.pumpAndSettle();
        }
        await tap('dock_item_config');
        Scrollable.of(tester.element(find.text('配置与系统'))).position.jumpTo(0);
        await tester.pumpAndSettle();
        await capture('config');
        expect(
          tester
              .getRect(workspaceTarget('settings_hub_scroll_view'))
              .overlaps(dock),
          isFalse,
          reason: '$id settings viewport under dock',
        );
        await tap('settings_nav_system');
        await capture('system');
        await tap('settings_sub_back_btn');
        await tap('dock_item_workstation');
      }
    });
  }

  testWidgets('split window keeps desktop and services beside the terminal', (
    tester,
  ) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(440, 380);
    tester.view.padding = const FakeViewPadding(top: 24, bottom: 24);
    tester.platformDispatcher.textScaleFactorTestValue = 2;
    addTearDown(tester.view.resetDevicePixelRatio);
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetPadding);
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    final snapshot = buildSampleSnapshot(reduceMotion: true);
    snapshot.capabilities.supportsDesktopPublicEntry = true;
    snapshot.instances.first.canOpenDesktop = true;
    final bridge = FakeWorkspaceBridgeService(initialSnapshot: snapshot);
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
    final dock = tester.getRect(workspaceTarget('floating_glass_dock_pane'));
    final buttons = <Rect>[];
    for (final key in [
      'primary_cta_btn',
      'secondary_desktop_btn',
      'secondary_detail_btn',
      'secondary_services_btn',
      'secondary_stop_btn',
    ]) {
      final target = workspaceTarget(key);
      expect(target.hitTestable(), findsOneWidget, reason: key);
      final rect = tester.getRect(target);
      expect(rect.shortestSide, greaterThanOrEqualTo(48), reason: key);
      expect(rect.bottom, lessThanOrEqualTo(dock.top), reason: key);
      expect(buttons.any(rect.overlaps), isFalse, reason: key);
      buttons.add(rect);
    }
    expect(find.bySemanticsLabel('续接原生终端'), findsOneWidget);
    await tester.tap(workspaceTarget('secondary_desktop_btn'));
    await tester.pumpAndSettle();
    expect(bridge.openDesktopCalls, ['inst-ubuntu']);
    // The desktop rejection adds inline feedback. At 2x text scale it can
    // wrap under Linux test fonts and push the next action behind the dock.
    final services = workspaceTarget('secondary_services_btn');
    expect(workspaceTarget('primary_command_feedback'), findsOneWidget);
    await Scrollable.ensureVisible(tester.element(services), alignment: .5);
    await tester.pumpAndSettle();
    expect(services.hitTestable(), findsOneWidget);
    expect(tester.getRect(services).bottom, lessThanOrEqualTo(dock.top));
    await tester.tap(services);
    await tester.pumpAndSettle();
    expect(workspaceTarget('instance_detail_inst-ubuntu'), findsOneWidget);
    expect(workspaceTarget('lan_ssh_card'), findsOneWidget);
    expect(workspaceTarget('detail_ssh_command_text'), findsOneWidget);
    // The Ubuntu fixture must not acquire Debian's service permissions.
    expect(workspaceTarget('docker_services_list'), findsNothing);
  });

  test('memory history cells stay square and inside every plot', () {
    for (final width in [240.0, 288.0, 328.0, 380.0, 608.0, 960.0]) {
      final size = Size(width, (width * 7 / 32).clamp(54, 106));
      final grid = MemoryDotGrid(size);
      final cells = <Rect>{};
      for (var i = 0; i < 224; i++) {
        final cell = grid.cell(i);
        expect(cell.width, closeTo(cell.height, .001));
        expect(cell.intersect(Offset.zero & size), cell);
        cells.add(cell);
      }
      expect(cells, hasLength(224));
    }
  });

  testWidgets(
    'home, CPU and backup identify same-name guests across switches',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(360, 800));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final snapshot = buildSampleSnapshot(reduceMotion: true);
      snapshot.instances[0].name = 'Ubuntu 24.04 LTS';
      snapshot.instances[1].name = 'Ubuntu 24.04 LTS';
      snapshot.instances[2].name = 'Ubuntu 26.04.1 LTS';
      final bridge = FakeWorkspaceBridgeService(initialSnapshot: snapshot);
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      String text(String key) =>
          tester.widget<Text>(workspaceTarget(key)).data!;
      expect(text('primary_instance_name'), 'Ubuntu 24.04 LTS · ubuntu-dev');
      expect(text('primary_engine'), contains('UML'));
      expect(find.text('Ubuntu 26.04.1 LTS'), findsOneWidget);
      await tester.tap(workspaceTarget('telemetry_cpu_slot'));
      await tester.pumpAndSettle();
      expect(find.text('Ubuntu 24.04 LTS · ubuntu-dev'), findsNWidgets(2));
      bridge.pushHostSnapshot(
        copySnapshot(snapshot, version: 2, activeInstanceId: 'inst-debian'),
      );
      await tester.pumpAndSettle();
      expect(find.text('当前实例分配'), findsNothing);
      expect(text('primary_instance_name'), 'Ubuntu 24.04 LTS · debian-lab');
      expect(text('primary_engine'), contains('QEMU'));
      await tester.tap(workspaceTarget('dock_item_config'));
      await tester.pumpAndSettle();
      final backup = workspaceTarget('settings_backup_export_btn');
      await tester.ensureVisible(backup);
      await tester.pumpAndSettle();
      expect(find.text('Ubuntu 24.04 LTS · debian-lab · ZIP'), findsOneWidget);
      expect(bridge.selectInstanceCalls, isEmpty);
    },
  );

  testWidgets('sheet follows its original ID across refresh and rotation', (
    tester,
  ) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(360, 800);
    addTearDown(tester.view.resetDevicePixelRatio);
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetPadding);
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    const ready = 'UML 联网就绪（正常连接）';
    final snapshot = buildSampleSnapshot(reduceMotion: true);
    snapshot.instances.first.statusDetail = ready;
    final bridge = FakeWorkspaceBridgeService(initialSnapshot: snapshot);
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
    expect(find.textContaining(ready), findsNothing);
    await tester.tap(workspaceTarget('secondary_detail_btn'));
    await tester.pumpAndSettle();
    expect(find.textContaining(ready), findsOneWidget);
    expect(find.textContaining('桌面入口未开放'), findsOneWidget);
    final updated = buildSampleSnapshot(
      version: 2,
      activeInstanceId: 'inst-debian',
      reduceMotion: true,
    );
    updated.instances.first.cpuCores = 6;
    bridge.pushHostSnapshot(updated);
    tester.view.physicalSize = const Size(640, 320);
    tester.view.padding = const FakeViewPadding(left: 52, top: 24, bottom: 24);
    tester.platformDispatcher.textScaleFactorTestValue = 2;
    await tester.pumpAndSettle();
    expect(find.textContaining('6 vCPU'), findsOneWidget);
    expect(find.textContaining('ubuntu-dev'), findsOneWidget);
    final button = workspaceTarget('detail_sheet_open_flutter_btn');
    await tester.ensureVisible(button);
    await tester.pumpAndSettle();
    expect(button.hitTestable(), findsOneWidget);
    await tester.tap(button);
    await tester.pumpAndSettle();
    expect(workspaceTarget('instance_detail_inst-ubuntu'), findsOneWidget);
    expect(workspaceTarget('instance_detail_inst-debian'), findsNothing);
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    expect(workspaceTarget('detail_sheet_specs'), findsNothing);
  });

  testWidgets(
    'unrecognized running warnings stay visible, missing target closes sheet',
    (tester) async {
      final snapshot = buildSampleSnapshot(reduceMotion: true);
      snapshot.instances.first.statusDetail = 'UML 网络受限';
      final bridge = FakeWorkspaceBridgeService(initialSnapshot: snapshot);
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      expect(find.text('UML 网络受限'), findsOneWidget);
      await tester.tap(workspaceTarget('secondary_detail_btn'));
      await tester.pumpAndSettle();
      final next = buildSampleSnapshot(version: 2, reduceMotion: true);
      next.instances.removeAt(0);
      bridge.pushHostSnapshot(next);
      await tester.pumpAndSettle();
      expect(workspaceTarget('detail_sheet_open_flutter_btn'), findsNothing);
      expect(
        workspaceTarget('primary_instance_name').hitTestable(),
        findsOneWidget,
      );
    },
  );

  testWidgets(
    'detail sheet pins close and manage button unclipped at 800x360 2.0x',
    (tester) async {
      tester.view.devicePixelRatio = 1;
      tester.view.physicalSize = const Size(800, 360);
      const insets = FakeViewPadding(left: 30, top: 30);
      tester.view.padding = insets;
      tester.view.viewPadding = insets;
      tester.platformDispatcher.textScaleFactorTestValue = 2;
      addTearDown(tester.view.resetDevicePixelRatio);
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetPadding);
      addTearDown(tester.view.resetViewPadding);
      addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);

      final snapshot = buildSampleSnapshot(
        primaryStatus: InstanceStatus.stopped,
        reduceMotion: true,
      );
      snapshot.instances.first.statusDetail =
          '检查点记录：${List.filled(6, '环境诊断详情较长用于验证弹层中部可滚动且头尾固定').join(' ')}';
      final bridge = FakeWorkspaceBridgeService(initialSnapshot: snapshot);
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();

      final detailTrigger = workspaceTarget('secondary_detail_btn');
      await tester.ensureVisible(detailTrigger);
      await tester.pumpAndSettle();
      await tester.tap(detailTrigger);
      await tester.pumpAndSettle();

      final closeBtn = workspaceTarget('detail_sheet_close_btn');
      final manageBtn = workspaceTarget('detail_sheet_open_flutter_btn');
      expect(closeBtn.hitTestable(), findsOneWidget);
      expect(manageBtn.hitTestable(), findsOneWidget);

      final sheet = find.ancestor(
        of: closeBtn,
        matching: find.byKey(const ValueKey('optical_solid')),
      );
      final sheetRect = tester.getRect(sheet);
      final closeRect = tester.getRect(closeBtn);
      final manageRect = tester.getRect(manageBtn);
      expect(manageRect.top, greaterThanOrEqualTo(closeRect.bottom - 0.5));
      expect(manageRect.bottom, lessThanOrEqualTo(sheetRect.bottom - 16 + 0.5));
      expect(manageRect.height, greaterThanOrEqualTo(48));

      final innerScroll = find.descendant(
        of: sheet,
        matching: find.byType(Scrollable),
      );
      final pos = tester.state<ScrollableState>(innerScroll).position;
      expect(pos.maxScrollExtent, greaterThan(0));
      await tester.drag(innerScroll, const Offset(0, -120));
      await tester.pumpAndSettle();
      expect(pos.pixels, greaterThan(0));
      expect(tester.getRect(closeBtn), closeRect);
      expect(tester.getRect(manageBtn), manageRect);
      expect(tester.takeException(), isNull);
    },
  );
}
