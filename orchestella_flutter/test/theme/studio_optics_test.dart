import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:prism_ui/prism_ui.dart' as prism;
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/ui/core/backdrop/workbench_backdrop.dart';
import 'package:orchestella_flutter/ui/core/icons/orchestella_icon_assets.g.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_host.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_tier.dart';
import 'package:orchestella_flutter/ui/core/glass/traveling_glass_tabs.dart';
import 'package:orchestella_flutter/ui/features/workstation/widgets/floating_glass_dock.dart';
import 'package:orchestella_flutter/ui/features/workstation/workstation_screen.dart';

import '../helpers/workspace_finder.dart';
import '../helpers/fake_workspace_bridge.dart';

void main() {
  testWidgets(
    'saved app wallpaper follows creation, explicit gradient survives refresh',
    (tester) async {
      final sample = buildSampleSnapshot(
        backgroundUri: 'content://test/app-wallpaper',
        reduceMotion: true,
      )..instances.clear();
      final bridge = FakeWorkspaceBridgeService(initialSnapshot: sample);
      await tester.pumpWidget(
        OrchestellaFlutterApp(
          bridgeService: bridge,
          previewWallpaperAsset: OrchestellaIconAssets.mascotOriginal,
        ),
      );
      await tester.pumpAndSettle();
      final vm = tester
          .widget<WorkstationScreen>(find.byType(WorkstationScreen))
          .viewModel;
      expect(vm.backdropMode, OpticalBackdropMode.wallpaper);
      await tester.tap(workspaceTarget('empty_create_instance_btn'));
      await tester.pumpAndSettle();
      final wizard = workspaceTarget('create_instance_wizard_screen');
      OpticalWorkbenchBackdrop field() =>
          tester.widget<OpticalWorkbenchBackdrop>(
            find.descendant(
              of: wizard,
              matching: find.byType(OpticalWorkbenchBackdrop),
            ),
          );
      expect(field().mode, OpticalBackdropMode.wallpaper);
      expect(
        field().previewWallpaperAsset,
        OrchestellaIconAssets.mascotOriginal,
      );
      expect(find.byType(prism.LiquidGlassHost), findsOneWidget);
      expect(
        find.descendant(
          of: wizard,
          matching: workspaceTarget('prism_feature_pane'),
        ),
        findsOneWidget,
      );
      vm.setBackdropMode(OpticalBackdropMode.tonal);
      bridge.pushHostSnapshot(copySnapshot(sample, version: 2));
      await tester.pumpAndSettle();
      expect(field().mode, OpticalBackdropMode.tonal);
      expect(workspaceTarget('optical_tonal_light'), findsOneWidget);
      expect(bridge.nativeInstallRequests, isEmpty);
      expect(tester.takeException(), isNull);
    },
  );

  for (final width in [320.0, 360.0, 412.0]) {
    testWidgets('five-way lens and wallpaper preview fit at $width dp', (
      tester,
    ) async {
      await tester.binding.setSurfaceSize(Size(width, 800));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      await tester.pumpWidget(
        OrchestellaFlutterApp(
          bridgeService: FakeWorkspaceBridgeService(
            initialSnapshot: buildSampleSnapshot(),
          ),
        ),
      );
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 500));
      // Measure the actual transformed touch surface, not its virtual layout.
      Rect painted(Finder finder) {
        final box = tester.renderObject<RenderBox>(finder);
        return Rect.fromPoints(
          box.localToGlobal(Offset.zero),
          box.localToGlobal(box.size.bottomRight(Offset.zero)),
        );
      }

      for (final preview in [false, true]) {
        if (preview) {
          await tester.tap(workspaceTarget('workstation_theme_studio_btn'));
          await tester.pumpAndSettle();
          await tester.tap(workspaceTarget('studio_tab_background'));
          await tester.pumpAndSettle();
          await tester.ensureVisible(
            workspaceTarget('studio_workstation_mini_preview'),
          );
          await tester.pumpAndSettle();
        }
        final viewport = preview
            ? painted(workspaceTarget('studio_workstation_mini_preview'))
            : Rect.fromLTWH(0, 0, width, 800);
        final slots = [
          for (final item in kWorkstationDockItems)
            painted(workspaceTarget('dock_item_${item.keyId}')),
        ];
        for (final rect in slots) {
          expect(rect.shortestSide, greaterThanOrEqualTo(48));
          expect(viewport.contains(rect.topLeft), isTrue);
          expect(viewport.contains(rect.bottomRight), isTrue);
        }
        final finger = await tester.startGesture(slots.first.center);
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 220));
        final lens = painted(
          find.descendant(
            of: workspaceTarget('floating_glass_dock_pane'),
            matching: find.byWidgetPredicate(
              (w) => w is prism.LiquidGlass && w.style.refraction < 0,
            ),
          ),
        );
        expect((lens.center - slots.first.center).distance, lessThan(5));
        expect(lens.width, lessThan(slots.first.width * 1.5));
        expect(viewport.contains(lens.topLeft), isTrue);
        expect(viewport.contains(lens.bottomRight), isTrue);
        await finger.cancel();
        await tester.pump(const Duration(milliseconds: 600));
        expect(tester.takeException(), isNull);
      }
    });
  }

  testWidgets('preview drags use the real dock but never change workspace', (
    tester,
  ) async {
    await tester.binding.setSurfaceSize(const Size(360, 800));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    final bridge = FakeWorkspaceBridgeService(
      initialSnapshot: buildSampleSnapshot(themeId: 'everforest'),
    );
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 500));
    Finder key(String value) => workspaceTarget(value);
    Future<void> tap(String id) async {
      await tester.ensureVisible(key(id));
      await tester.pumpAndSettle();
      await tester.tap(key(id));
      await tester.pumpAndSettle();
    }

    await tester.tap(key('workstation_theme_studio_btn'));
    await tester.pumpAndSettle();
    await tap('studio_tab_material');
    final vm = tester
        .widget<WorkstationScreen>(find.byType(WorkstationScreen))
        .viewModel;
    final mini = key('studio_workstation_mini_preview');
    final host = tester.widget<OrchestellaGlassHost>(
      find.byType(OrchestellaGlassHost),
    );
    final atlas = find.byType(prism.LiquidGlassHost);
    expect(atlas, findsOneWidget);
    final segments = find.byType(TravelingGlassTabs);
    expect(segments, findsNWidgets(2));
    expect(find.byKey(const ValueKey('glass_tabs_marker')), findsNWidgets(2));
    expect(find.byKey(const ValueKey('glass_tabs_ink_clip')), findsNWidgets(2));
    expect(
      tester.widget(key('studio_gpu_refraction_switch')),
      isA<prism.Switch>(),
    );
    expect(tester.widget(key('studio_preview_slider')), isA<prism.Slider>());
    for (final id in ['studio_tab_material', 'studio_glass_full']) {
      final slot = tester.getRect(key(id));
      final target = find
          .byWidgetPredicate((w) => w is prism.PressSurface)
          .evaluate()
          .where((e) {
            final box = e.findRenderObject() as RenderBox;
            return box.hasSize &&
                ((box.localToGlobal(box.size.center(Offset.zero))) -
                            slot.center)
                        .distance <
                    .5;
          })
          .single;
      expect(
        (target.findRenderObject() as RenderBox).size.shortestSide,
        greaterThanOrEqualTo(48),
      );
    }
    expect(find.semantics.byLabel('液态玻璃'), findsOneWidget);
    expect(host.autoAttachFrameMetrics, isFalse);
    expect(
      find.descendant(
        of: mini,
        matching: find.byType(prism.FloatingNavigationBar),
      ),
      findsOneWidget,
    );
    final pane = key('floating_glass_dock_pane');
    await tester.ensureVisible(pane);
    await tester.pumpAndSettle();
    expect(tester.getRect(mini).contains(tester.getCenter(pane)), isTrue);
    expect(
      tester.getSize(pane).height,
      lessThan(tester.getSize(mini).height / 2),
    );
    final a = tester.getCenter(key('dock_item_workstation'));
    final b = tester.getCenter(key('dock_item_distros'));
    await tester.dragFrom(a, b - a);
    await tester.pumpAndSettle();
    FloatingGlassDock dock() =>
        tester.widget<FloatingGlassDock>(find.byType(FloatingGlassDock));
    expect(dock().activeKey, 'distros');
    expect(vm.activeTab, 'workstation');
    expect(vm.themeStudioOpen, isTrue);
    expect(bridge.legacyRouteCalls, isEmpty);
    expect(bridge.openTerminalCalls, isEmpty);

    Iterable<TravelingGlassTabs> controls() =>
        tester.widgetList<TravelingGlassTabs>(find.byType(TravelingGlassTabs));
    expect(controls(), hasLength(2));
    expect(controls().every((c) => c.refractionEnabled), isTrue);
    await tap('studio_gpu_refraction_switch');
    expect(dock().gpuRefractionEnabled, isFalse);
    expect(controls().any((c) => c.refractionEnabled), isFalse);
    await tap('studio_elastic_motion_switch');
    expect(dock().reduceMotion, isTrue);
    expect(controls().every((c) => c.reduceMotion), isTrue);
    await tap('studio_glass_solid');
    expect(dock().tierOverride, OpticalGlassTier.solid);
    expect(tester.widget<prism.LiquidGlassHost>(atlas).enabled, isFalse);
    expect(prism.LiquidGlassScope.of(tester.element(segments.first)), isFalse);
    expect(
      find.descendant(of: mini, matching: find.byType(prism.LiquidGlass)),
      findsNothing,
    );
    expect(tester.takeException(), isNull);
  });
  for (final rtl in [false, true]) {
    testWidgets(
      'overflowing glass choices: reveal, scroll and disable (rtl=$rtl)',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(320, 640));
        addTearDown(() => tester.binding.setSurfaceSize(null));
        final changes = <int>[];
        Widget build(bool enabled) => MaterialApp(
          home: Directionality(
            textDirection: rtl ? TextDirection.rtl : TextDirection.ltr,
            child: MediaQuery(
              data: const MediaQueryData(textScaler: TextScaler.linear(2)),
              child: OpticalTheme(
                data: OpticalThemeData.darkDefault(),
                child: Center(
                  child: GlassChoices<int>(
                    items: const [(1, '已缓存镜像'), (2, '长期支持版'), (3, '自定义壁纸')],
                    keyPrefix: 'test_choice_',
                    value: 3,
                    leading: (_, color) =>
                        Icon(Icons.memory_rounded, size: 18, color: color),
                    onChanged: enabled ? changes.add : null,
                  ),
                ),
              ),
            ),
          ),
        );
        await tester.pumpWidget(build(true));
        await tester.pumpAndSettle();
        Finder choice(int i) => find.byKey(ValueKey('test_choice_$i'));
        final marker = find.byKey(const ValueKey('glass_tabs_marker'));
        final clip = find.byKey(const ValueKey('glass_tabs_ink_clip'));
        expect(tester.getRect(choice(3)).left, greaterThanOrEqualTo(0));
        expect(tester.getRect(choice(3)).right, lessThanOrEqualTo(320));
        expect(tester.getRect(marker), tester.getRect(clip));
        expect(tester.getCenter(marker), tester.getCenter(choice(3)));
        final inside = find.descendant(of: clip, matching: find.byType(Icon));
        final all = find.byType(Icon);
        expect(inside, findsNWidgets(3));
        expect(tester.getCenter(inside.last), tester.getCenter(all.at(2)));
        final selected = find.descendant(
          of: clip,
          // Material icons also use a RenderParagraph for their glyph.
          matching: find.byWidgetPredicate(
            (w) => w is RichText && w.maxLines == 1,
          ),
        );
        final normal = find.descendant(
          of: find.byType(Text),
          matching: find.byType(RichText),
        );
        expect(selected, findsNWidgets(3));
        expect(normal, findsNWidgets(3));
        for (var i = 0; i < 3; i++) {
          final a = normal.at(i);
          final b = selected.at(i);
          double baseline(Finder f) {
            final box = tester.renderObject<RenderBox>(f);
            return tester.getTopLeft(f).dy +
                box.getDryBaseline(box.constraints, TextBaseline.alphabetic)!;
          }

          expect(
            (tester.getCenter(a) - tester.getCenter(b)).distance,
            lessThan(.1),
          );
          expect(baseline(a), closeTo(baseline(b), .1));
        }
        expect(
          tester.widget<Icon>(inside.last).color,
          isNot(tester.widget<Icon>(all.at(2)).color),
        );
        await tester.dragFrom(
          Offset(rtl ? 310 : 10, 320),
          Offset(rtl ? -245 : 245, 0),
        );
        await tester.pumpAndSettle();
        expect(changes, isEmpty);
        await tester.tap(choice(1));
        await tester.pumpAndSettle();
        expect(changes, [1]);
        await tester.pumpWidget(build(false));
        await tester.pumpAndSettle();
        await tester.tap(choice(1));
        await tester.pumpAndSettle();
        expect(changes, [1]);
        expect(tester.takeException(), isNull);
      },
    );

    testWidgets('Prism slots: drag, cancel and commit once (rtl=$rtl)', (
      tester,
    ) async {
      final selected = <int>[];
      const keys = [ValueKey('one'), ValueKey('two'), ValueKey('three')];
      await tester.pumpWidget(
        MaterialApp(
          home: Directionality(
            textDirection: rtl ? TextDirection.rtl : TextDirection.ltr,
            child: OpticalTheme(
              data: OpticalThemeData.darkDefault(),
              child: prism.LiquidGlassScope(
                enabled: true,
                child: Center(
                  child: SizedBox(
                    width: 310,
                    child: TravelingGlassTabs(
                      labels: const ['一', '二', '三'],
                      itemKeys: keys,
                      selectedIndex: 0,
                      onSelected: selected.add,
                    ),
                  ),
                ),
              ),
            ),
          ),
        ),
      );
      final a = tester.getCenter(find.byKey(keys.first));
      final b = tester.getCenter(find.byKey(keys.last));
      final pill = find.byKey(const ValueKey('dock_control_pill'));
      final lens = find.byKey(const ValueKey('dock_control_lens'));
      final colors = prism.Theme.of(tester.element(pill)).colorScheme;
      final rest = tester.widget<prism.LiquidGlass>(pill).style;
      expect(rest.hazeBlur, prism.LiquidGlassStyle.pill(colors).hazeBlur);
      expect(rest.rim, prism.LiquidGlassStyle.pill(colors).rim);
      expect(lens, findsNothing);
      final drag = await tester.startGesture(a);
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 260));
      final lifted = tester.widget<prism.LiquidGlass>(lens).style;
      expect(lifted.refraction, prism.LiquidGlassStyle.lens(colors).refraction);
      expect(lifted.dispersion, prism.LiquidGlassStyle.lens(colors).dispersion);
      expect(
        tester.widget<prism.LiquidGlass>(pill).glow!.strength,
        greaterThan(0),
      );
      expect(selected, isEmpty);
      await drag.moveTo(Offset.lerp(a, b, .4)!);
      await tester.pump();
      await drag.moveTo(Offset.lerp(a, b, .7)!);
      await tester.pump(const Duration(milliseconds: 16));
      expect(selected, isEmpty);
      expect(lens, findsOneWidget);
      final marker = find.byKey(const ValueKey('glass_tabs_marker'));
      final clip = find.byKey(const ValueKey('glass_tabs_ink_clip'));
      expect(tester.getRect(marker), tester.getRect(lens));
      expect(tester.getRect(clip), tester.getRect(lens));
      final ink = find.descendant(of: clip, matching: find.byType(RichText));
      expect(ink, findsNWidgets(3));
      for (var i = 0; i < 3; i++) {
        expect(
          (tester.getCenter(ink.at(i)) - tester.getCenter(find.byKey(keys[i])))
              .distance,
          lessThan(.1),
        );
      }
      expect(
        (tester.getCenter(lens) - Offset.lerp(a, b, .7)!).distance,
        lessThan(10),
      );
      await drag.cancel();
      await tester.pumpAndSettle();
      expect(lens, findsNothing);
      expect(selected, isEmpty);
      await tester.dragFrom(a, b - a);
      await tester.pumpAndSettle();
      expect(selected, [2]);
      await tester.tap(find.byKey(keys[1]));
      await tester.pumpAndSettle();
      expect(selected, [2, 1]);
      expect(lens, findsNothing);
      await tester.sendKeyEvent(LogicalKeyboardKey.tab);
      await tester.pumpAndSettle();
      await tester.sendKeyEvent(
        rtl ? LogicalKeyboardKey.arrowLeft : LogicalKeyboardKey.arrowRight,
      );
      await tester.pumpAndSettle();
      await tester.sendKeyEvent(LogicalKeyboardKey.enter);
      await tester.pumpAndSettle();
      expect(selected, [2, 1, 1]);
      expect(lens, findsNothing);
      expect(tester.takeException(), isNull);
    });
  }
}
