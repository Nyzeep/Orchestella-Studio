import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/glass/prism_controls.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_host.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/features/shared/storage_distribution.dart';
import 'package:orchestella_flutter/ui/features/workstation/widgets/resource_activity.dart';
import 'package:orchestella_flutter/ui/features/workstation/workstation_screen.dart';
import 'package:orchestella_flutter/ui/features/workstation/workstation_view_model.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

class _CountingBridge extends FakeWorkspaceBridgeService {
  _CountingBridge()
    : super(
        initialSnapshot: buildSampleSnapshot(
          primaryStatus: InstanceStatus.stopped,
          surfaceOpacityPercent: 82,
        ),
      );

  final opacity = <int>[];
  final scrim = <int>[];

  @override
  Future<WorkspaceSnapshot> setSurfaceOpacityPercent(int percent) {
    opacity.add(percent);
    return super.setSurfaceOpacityPercent(percent);
  }

  @override
  Future<WorkspaceSnapshot> setTerminalScrimAlpha(int alpha) {
    scrim.add(alpha);
    return super.setTerminalScrimAlpha(alpha);
  }
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  TelemetrySnapshot reading(int milliseconds) =>
      buildSampleSnapshot().telemetry..sampledAtEpochMs = milliseconds;

  test(
    'host refreshes coalesce, pauses remain gaps, and history is bounded',
    () {
      final history = ResourceHistory();
      history.record(reading(0));
      expect(history.samples, isEmpty);
      final latest = reading(5400);
      history
        ..record(reading(3000))
        ..record(latest)
        ..record(reading(12000));
      expect(history.samples, [
        same(latest),
        null,
        null,
        isA<TelemetrySnapshot>(),
      ]);
      for (var i = 5; i <= 280; i++) {
        history.record(reading(i * ResourceHistory.intervalMs));
      }
      expect(history.samples, hasLength(224));
      history.record(reading(1));
      expect(history.samples, hasLength(1));
      history.record(reading(1000000));
      expect(history.samples, hasLength(1));
    },
  );

  test('invalid samples are different from zero', () {
    final t = reading(3000)
      ..ramKnown = true
      ..ramUsedBytes = 0;
    expect(resourceUsage(t, memory: true), 0);
    t.ramUsedBytes = t.ramTotalBytes + 1;
    expect(resourceUsage(t, memory: true), isNull);
    t.storageKnown = false;
    expect(resourceUsage(t, memory: false), isNull);
    expect(resourceUsage(null, memory: true), isNull);
  });

  testWidgets(
    'resource controls leave 12dp before plots and meter labels share an axis',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(360, 1400));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
      final sample = buildSampleSnapshot(primaryStatus: InstanceStatus.stopped);
      sample.instances.clear();
      final bridge = FakeWorkspaceBridgeService(initialSnapshot: sample);
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();

      Finder named(String id) => find.byKey(ValueKey(id));
      void verifyPlotGap(String control, String plot) {
        expect(
          tester.getTopLeft(named(plot)).dy -
              tester.getBottomLeft(named(control)).dy,
          greaterThanOrEqualTo(12),
        );
      }

      verifyPlotGap('resource_kind_tabs', 'resource_bars');
      verifyPlotGap('resource_history_tabs', 'resource_matrix');
      final card = named('telemetry_ram_slot');
      final middle = tester.getCenter(card).dx;
      expect(
        find.text(capacityText(sample.telemetry.ramTotalBytes)),
        findsNothing,
      );
      final labelFinder = find.descendant(
        of: card,
        matching: find.text('内存已用'),
      );
      expect(tester.getCenter(labelFinder).dx, closeTo(middle, .5));
      expect(tester.widget<Text>(labelFinder).textAlign, TextAlign.center);

      tester.platformDispatcher.textScaleFactorTestValue = 2;
      await tester.binding.setSurfaceSize(const Size(320, 1500));
      await tester.pumpAndSettle();
      await tester.ensureVisible(named('resource_kind_tabs'));
      await tester.pumpAndSettle();
      verifyPlotGap('resource_kind_tabs', 'resource_bars');
      verifyPlotGap('resource_history_tabs', 'resource_matrix');
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets(
    'the dashboard uses Prism, real storage shares and live samples',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(412, 1050));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final sample = buildSampleSnapshot(primaryStatus: InstanceStatus.stopped);
      sample.instances.clear();
      sample.telemetry.sampledAtEpochMs = 3000;
      final bridge = FakeWorkspaceBridgeService(initialSnapshot: sample);
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      expect(find.byType(prism.PrismApp), findsOneWidget);
      expect(find.byType(prism.NavigationDock), findsOneWidget);
      expect(find.byType(prism.LiquidGlassHost), findsOneWidget);
      final parts = find.byKey(const ValueKey('host_storage_distribution'));
      expect(parts, findsNothing);
      await tester.tap(find.byKey(const ValueKey('telemetry_ram_slot')));
      await tester.pumpAndSettle();
      expect(find.text('宿主内存 · 可用'), findsOneWidget);
      expect(find.text('总容量'), findsOneWidget);
      expect(find.text('3.0 GiB'), findsOneWidget);
      expect(find.textContaining('更新于'), findsOneWidget);
      expect(find.textContaining('每 3 秒采样'), findsOneWidget);
      expect(find.textContaining('亮格为已用'), findsOneWidget);
      expect(
        find.byKey(const ValueKey('host_storage_distribution')),
        findsNothing,
      );
      await tester.tap(find.text('存储'));
      await tester.pumpAndSettle();
      expect(find.text('存储空间 · 可用'), findsOneWidget);
      expect(
        find.descendant(of: parts, matching: find.byType(prism.LiquidGlass)),
        findsNWidgets(2),
      );
      expect(find.text('已用  38%'), findsOneWidget);
      expect(find.text('可用  62%'), findsOneWidget);
      expect(find.text('62%'), findsOneWidget);
      expect(
        find.byKey(const ValueKey('host_storage_distribution')),
        findsOneWidget,
      );
      await tester.tap(find.byKey(const ValueKey('resource_overview')));
      await tester.pumpAndSettle();
      expect(find.text('CPU 分配'), findsOneWidget);
      await tester.tap(find.byKey(const ValueKey('telemetry_cpu_slot')));
      await tester.pumpAndSettle();
      expect(find.text('当前实例分配'), findsOneWidget);
      await tester.binding.handlePopRoute();
      await tester.pumpAndSettle();
      expect(find.text('CPU 分配'), findsOneWidget);
      await tester.tap(find.text('存储'));
      await tester.pumpAndSettle();
      expect(find.text('存储点阵'), findsOneWidget);
      await tester.tap(find.text('历史'));
      await tester.pumpAndSettle();
      expect(find.textContaining('每格 3 秒'), findsNothing);
      await tester.tap(find.byKey(const ValueKey('telemetry_storage_slot')));
      await tester.pumpAndSettle();
      expect(find.text('每格 3 秒 · 1 次采样'), findsOneWidget);
      final second = buildSampleSnapshot(
        version: 2,
        primaryStatus: InstanceStatus.stopped,
      );
      second.instances.clear();
      second.telemetry.sampledAtEpochMs = 12000;
      bridge.pushHostSnapshot(second);
      await tester.pumpAndSettle();
      expect(find.text('每格 3 秒 · 2 次采样'), findsOneWidget);
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets(
    'wheel previews do not write until release, +/- uses five degrees',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(412, 915));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(
          primaryStatus: InstanceStatus.stopped,
        ),
      );
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      Finder named(String id) => find.byKey(ValueKey(id));
      await tester.tap(named('workstation_theme_studio_btn'));
      await tester.pumpAndSettle();
      await tester.tap(named('studio_tab_accent'));
      await tester.pumpAndSettle();
      final dial = named('accent_wheel');
      expect(
        find.descendant(of: dial, matching: find.byType(prism.LiquidGlass)),
        findsOneWidget,
      );
      final center = tester.getCenter(dial);
      final down = await tester.startGesture(center + const Offset(0, -47));
      await down.moveTo(center + const Offset(47, 0));
      await tester.pumpAndSettle();
      expect(bridge.currentSnapshot.theme.customAccentArgb, isNull);
      await down.cancel();
      await tester.pumpAndSettle();
      expect(bridge.currentSnapshot.theme.customAccentArgb, isNull);
      // A drag starting on the left rim moves mostly vertically. The
      // containing settings ListView must remain stationary.
      final left = await tester.startGesture(center - const Offset(47, 0));
      for (final point in const [
        Offset(-44, -16),
        Offset(-38, -31),
        Offset(-20, -41),
        Offset(0, -47),
      ]) {
        await left.moveTo(center + point);
        await tester.pump(const Duration(milliseconds: 50));
      }
      await left.up();
      await tester.pumpAndSettle();
      expect(tester.getCenter(dial), center);
      expect(
        find.descendant(of: dial, matching: find.text('0°')),
        findsOneWidget,
      );
      await tester.tapAt(center + const Offset(47, 0));
      await tester.pumpAndSettle();
      expect(
        find.descendant(of: dial, matching: find.text('90°')),
        findsOneWidget,
      );
      final applied = bridge.currentSnapshot.theme.customAccentArgb;
      expect(applied, isNotNull);
      await tester.tap(named('accent_hue_up'));
      await tester.pumpAndSettle();
      expect(
        find.descendant(of: dial, matching: find.text('95°')),
        findsOneWidget,
      );
      expect(bridge.currentSnapshot.theme.customAccentArgb, isNot(applied));
      expect(tester.takeException(), isNull);
    },
  );

  Future<_CountingBridge> studio(WidgetTester tester, String tab) async {
    await tester.binding.setSurfaceSize(const Size(412, 915));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    final bridge = _CountingBridge();
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
    await tester.tap(
      find.byKey(const ValueKey('workstation_theme_studio_btn')),
    );
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(ValueKey('studio_tab_$tab')));
    await tester.pumpAndSettle();
    return bridge;
  }

  testWidgets('reversing the glass thumb edits just the local draft until up', (
    tester,
  ) async {
    final bridge = await studio(tester, 'accent');
    final slider = find.byKey(const ValueKey('studio_surface_opacity_slider'));
    final wheel = find.byKey(const ValueKey('accent_wheel'));
    final initialWheel = tester.widget(wheel);
    final track = tester.getRect(slider).deflate(17);
    final gesture = await tester.startGesture(track.centerRight);
    for (final fraction in [.5, .2, .8, .4]) {
      await gesture.moveTo(
        Offset.lerp(track.centerLeft, track.centerRight, fraction)!,
      );
      await tester.pump(const Duration(milliseconds: 16));
      expect(bridge.opacity, isEmpty);
      expect(tester.widget(wheel), same(initialWheel));
    }
    expect(tester.widget<prism.Slider>(slider).value, 73);
    expect(find.text('73%'), findsOneWidget);
    // A quarter notch moves the lens, not the caption or the saved value.
    await gesture.moveBy(Offset(track.width / (45 * 4), 0));
    await tester.pump(const Duration(milliseconds: 16));
    expect(tester.widget<prism.Slider>(slider).value, closeTo(73.25, .03));
    expect(tester.widget<prism.Slider>(slider).label, '73%');
    expect(bridge.opacity, isEmpty);
    await gesture.up();
    await tester.pumpAndSettle();
    expect(bridge.opacity, [73]);
    final cancel = await tester.startGesture(track.center);
    await cancel.moveTo(track.centerRight);
    await tester.pump();
    expect(tester.widget<prism.Slider>(slider).value, 100);
    await cancel.cancel();
    await tester.pumpAndSettle();
    expect(bridge.opacity, [73]);
    expect(tester.widget<prism.Slider>(slider).value, 73);
    await tester.tapAt(track.centerLeft);
    await tester.pumpAndSettle();
    expect(bridge.opacity, [73, 55]);
    final focus = find.descendant(
      of: slider,
      matching: find.byType(FocusableActionDetector),
    );
    Focus.of(
      tester.element(
        find
            .descendant(of: focus, matching: find.byType(GestureDetector))
            .first,
      ),
    ).requestFocus();
    await tester.pump();
    await tester.sendKeyEvent(LogicalKeyboardKey.arrowRight);
    await tester.pumpAndSettle();
    expect(bridge.opacity, [73, 55, 56]);
    tester.semantics.increase(
      find.semantics.byPredicate(
        (node) => node.label == '卡片表面不透明度' && node.value == '56%',
      ),
    );
    await tester.pumpAndSettle();
    expect(bridge.opacity, [73, 55, 56, 57]);
    expect(tester.takeException(), isNull);
  });

  testWidgets(
    'a vertical drag, a held tap cancel and a second finger never save',
    (tester) async {
      final bridge = await studio(tester, 'accent');
      final slider = find.byKey(
        const ValueKey('studio_surface_opacity_slider'),
      );
      final track = tester.getRect(slider).deflate(17);
      final touch = await tester.startGesture(track.centerLeft);
      await tester.pump(const Duration(milliseconds: 200));
      await touch.cancel();
      await tester.pumpAndSettle();
      expect(bridge.opacity, isEmpty);
      final a = await tester.startGesture(track.centerLeft);
      await a.moveTo(track.centerRight);
      await tester.pump();
      final b = await tester.startGesture(track.center);
      await b.up();
      await a.up();
      await tester.pumpAndSettle();
      expect(bridge.opacity, isEmpty);
      final scroll = await tester.startGesture(track.centerLeft);
      await tester.pump(const Duration(milliseconds: 200));
      await scroll.moveBy(const Offset(2, -65));
      await tester.pump();
      await scroll.up();
      await tester.pumpAndSettle();
      expect(bridge.opacity, isEmpty);
      expect(tester.widget<prism.Slider>(slider).value, 82);
    },
  );

  testWidgets('scrim and blur use their own units and commit only on release', (
    tester,
  ) async {
    final bridge = await studio(tester, 'background');
    final vm = tester
        .widget<WorkstationScreen>(find.byType(WorkstationScreen))
        .viewModel;
    for (final name in ['scrim', 'blur']) {
      final slider = find.byKey(ValueKey('studio_${name}_slider'));
      await tester.ensureVisible(slider);
      await tester.pumpAndSettle();
      final track = tester.getRect(slider).deflate(17);
      final finger = await tester.startGesture(track.centerLeft);
      await finger.moveTo(track.centerRight);
      await tester.pump();
      expect(bridge.scrim, name == 'scrim' ? isEmpty : [240]);
      expect(vm.wallpaperBlurSigma, 0);
      expect(
        tester.widget<prism.Slider>(slider).label,
        name == 'scrim' ? '94%' : '16.0 px',
      );
      await finger.up();
      await tester.pumpAndSettle();
      expect(bridge.scrim, [240]);
      expect(vm.wallpaperBlurSigma, name == 'scrim' ? 0 : 16);
    }
  });

  for (final rtl in [false, true]) {
    testWidgets('drag and tap share the same glass thumb in RTL=$rtl', (
      tester,
    ) async {
      final controller = OrchestellaGlassHostController();
      addTearDown(controller.dispose);
      final theme = OpticalThemeData.darkDefault();
      double value = 0;
      await tester.pumpWidget(
        Directionality(
          textDirection: rtl ? TextDirection.rtl : TextDirection.ltr,
          child: prism.Theme(
            data: theme.prismTheme,
            child: OpticalTheme(
              data: theme,
              child: OrchestellaGlassHost(
                controller: controller,
                autoAttachFrameMetrics: false,
                backdrop: ColoredBox(color: theme.background),
                overlay: Center(
                  child: SizedBox(
                    width: 300,
                    child: StatefulBuilder(
                      builder: (context, update) => IntensitySlider(
                        value: value,
                        divisions: 10,
                        label: value.toStringAsFixed(1),
                        onChanged: (next) => update(() => value = next),
                      ),
                    ),
                  ),
                ),
              ),
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      final slider = find.byType(prism.Slider);
      final pill = find.byKey(const ValueKey('dock_control_pill'));
      final lens = find.byKey(const ValueKey('dock_control_lens'));
      final thumb = find.byKey(const ValueKey('slider_thumb'));
      final start = tester.getCenter(thumb);
      final rect = tester.getRect(slider);
      expect(tester.widget<prism.LiquidGlass>(pill).style.haze, greaterThan(0));
      expect(lens, findsNothing);
      final drag = await tester.startGesture(start);
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 260));
      expect(
        tester.widget<prism.LiquidGlass>(lens).style.refraction,
        lessThan(0),
      );
      expect(tester.getCenter(lens), start);
      await drag.cancel();
      await tester.pumpAndSettle();
      expect(lens, findsNothing);
      expect(start.dx, closeTo(rtl ? rect.right - 17 : rect.left + 17, .1));
      await tester.tapAt(rect.center);
      await tester.pumpAndSettle();
      expect(value, .5);
      expect(tester.getCenter(thumb), rect.center);
      await tester.dragFrom(rect.center, Offset(rtl ? -140 : 140, 0));
      await tester.pumpAndSettle();
      expect(value, 1);
      expect(
        tester.getCenter(thumb).dx,
        closeTo(rtl ? rect.left + 17 : rect.right - 17, .1),
      );
      expect(lens, findsNothing);
      expect(tester.widget<prism.LiquidGlass>(pill).glow!.strength, 0);
      expect(tester.takeException(), isNull);
    });
  }
}
