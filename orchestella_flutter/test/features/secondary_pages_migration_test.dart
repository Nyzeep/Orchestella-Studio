import 'dart:ui' as ui;

import 'package:flutter/rendering.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/ui/core/glass/prism_controls.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';
import '../helpers/workspace_finder.dart';

// Render the replacement pages in both themes. Inspect pixels in memory so
// the checks do not depend on an Android screenshot directory or a device.
Future<double> _luminance(
  WidgetTester tester,
  GlobalKey key,
  Finder area,
) async {
  final rect = tester.getRect(area);
  final boundary =
      key.currentContext!.findRenderObject()! as RenderRepaintBoundary;
  final sample = rect.intersect(Offset.zero & boundary.size);
  expect(sample.width, greaterThan(32));
  expect(sample.height, greaterThan(24));
  final result = await tester.runAsync(() async {
    final image = await boundary.toImage();
    try {
      final bytes = (await image.toByteData(
        format: ui.ImageByteFormat.rawRgba,
      ))!;
      final levels = <int>[];
      for (int y = sample.top.ceil(); y < sample.bottom.floor(); y += 2) {
        for (int x = sample.left.ceil(); x < sample.right.floor(); x += 2) {
          final i = 4 * (y * image.width + x);
          levels.add(
            (bytes.getUint8(i) +
                    2 * bytes.getUint8(i + 1) +
                    bytes.getUint8(i + 2)) ~/
                4,
          );
        }
      }
      levels.sort();
      expect(
        levels.last - levels.first,
        greaterThan(60),
        reason: 'blank $area',
      );
      return levels[levels.length ~/ 2].toDouble();
    } finally {
      image.dispose();
    }
  });
  return result!;
}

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

  Future<void> show(
    WidgetTester tester,
    FakeWorkspaceBridgeService bridge,
    GlobalKey key,
  ) async {
    await tester.binding.setSurfaceSize(const Size(360, 800));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    await tester.pumpWidget(
      RepaintBoundary(
        key: key,
        child: OrchestellaFlutterApp(bridgeService: bridge),
      ),
    );
    await tester.pumpAndSettle();
  }

  for (final dark in [false, true]) {
    testWidgets(
      'terminal preferences restore from current values, dark=$dark',
      (tester) async {
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            isDark: dark,
            reduceMotion: true,
          ),
        );
        final key = GlobalKey();
        await show(tester, bridge, key);
        await tap(tester, 'dock_item_config');
        await tap(tester, 'settings_nav_system');
        const defaults = {
          'keep_screen': false,
          'canvas_renderer': true,
          'bell_haptic': true,
          'bell_flash': true,
        };
        for (final entry in defaults.entries) {
          final name = 'settings_switch_${entry.key}';
          final row = workspaceTarget(name);
          await tester.ensureVisible(row);
          await tester.pumpAndSettle();
          expect(tester.getSize(row).height, greaterThanOrEqualTo(48));
          expect(tester.widget<PreferenceSwitch>(row).value, entry.value);
          if (entry.key == 'canvas_renderer') {
            final level = await _luminance(tester, key, row);
            expect(level, dark ? lessThan(128) : greaterThan(128));
          }
          await tap(tester, name);
          expect(tester.widget<PreferenceSwitch>(row).value, !entry.value);
          if (entry.key == 'bell_haptic') {
            expect(bridge.appSettings.terminalBellFlash, isTrue);
          }
        }
        expect(bridge.appSettings.terminalCanvasRenderer, isFalse);
        expect(bridge.appSettings.terminalKeepScreenOn, isTrue);
        expect(bridge.appSettings.terminalBellHaptic, isFalse);
        expect(bridge.appSettings.terminalBellFlash, isFalse);
        await tap(tester, 'settings_sub_back_btn');
        bridge.appSettings
          ..terminalBellHaptic = true
          ..terminalKeepScreenOn = false;
        await tap(tester, 'settings_nav_system');
        for (final name in defaults.keys) {
          final row = workspaceTarget('settings_switch_$name');
          expect(
            tester.widget<PreferenceSwitch>(row).value,
            name == 'bell_haptic',
          );
        }
        expect(bridge.legacyRouteCalls, isEmpty);
      },
    );

    testWidgets(
      'SSH, ports and quota render with independent tabs, dark=$dark',
      (tester) async {
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            isDark: dark,
            reduceMotion: true,
          ),
        );
        final key = GlobalKey();
        await show(tester, bridge, key);
        Future<void> verifyPaint(String id) async {
          final target = workspaceTarget(id);
          await tester.ensureVisible(target);
          await tester.pumpAndSettle();
          final level = await _luminance(tester, key, target);
          expect(level, dark ? lessThan(128) : greaterThan(128));
        }

        await tap(tester, 'dock_item_hardware');
        await tap(tester, 'hardware_tab_ssh');
        await verifyPaint('ssh_profile_ssh-ubuntu-local');
        await tap(tester, 'hardware_tab_ports');
        await verifyPaint('hw_pf_rule_pf-ssh-2222');
        expect(find.text('当前实例暂无端口转发规则。'), findsNothing);
        await tap(tester, 'dock_item_instances');
        await tap(tester, 'instance_detail_btn_inst-debian');
        await tap(tester, 'detail_tab_hardware');
        await tap(tester, 'detail_tab_hardware');
        for (final tab in ['概览', '配额', '服务与端口', '诊断']) {
          final data = find.semantics
              .byLabel(tab)
              .evaluate()
              .single
              .getSemanticsData();
          expect(data.flagsCollection.isButton, isTrue);
          expect(data.hasAction(ui.SemanticsAction.tap), isTrue);
          expect(
            data.flagsCollection.isSelected,
            tab == '配额' ? ui.Tristate.isTrue : ui.Tristate.isFalse,
          );
        }
        await verifyPaint('detail_hw_gpu_switch');
        final sliders = tester
            .widgetList<IntensitySlider>(find.byType(IntensitySlider))
            .toList();
        expect(sliders, hasLength(3));
        expect(sliders.first.min, 1);
        expect(sliders.first.max, 8);
        expect(sliders.first.divisions, 7);
        expect(sliders[1].min, 512);
        expect(sliders[1].max, 10240);
        expect((sliders[1].max - sliders[1].min) / sliders[1].divisions, 256);
        expect(sliders[2].min, sliders[2].value);
        expect(sliders[2].max, 64);
        await tester.binding.handlePopRoute();
        await tester.pumpAndSettle();
        expect(workspaceTarget('shell_instances_screen'), findsOneWidget);
        await tap(tester, 'instance_detail_btn_inst-debian');
        await tap(tester, 'detail_tab_network');
        await tap(tester, 'instance_detail_back_btn');
        expect(workspaceTarget('shell_instances_screen'), findsOneWidget);
        expect(bridge.legacyRouteCalls, isEmpty);
        expect(tester.takeException(), isNull);
      },
    );
  }
}
