import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/rendering.dart' show RenderRepaintBoundary;
import 'package:flutter_test/flutter_test.dart';
import 'package:prism_ui/prism_ui.dart' as prism;
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_host.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_tier.dart';
import 'package:orchestella_flutter/ui/core/glass/traveling_glass_tabs.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/data/repositories/workspace_repository.dart';
import 'package:orchestella_flutter/ui/core/icons/orchestella_icons.dart';
import 'package:orchestella_flutter/ui/core/surfaces/optical_surface_card.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_signature.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/core/theme/theme_catalog.dart';
import 'package:orchestella_flutter/ui/features/theme_studio/theme_studio_screen.dart';
import 'package:orchestella_flutter/ui/features/workstation/workstation_screen.dart';
import 'package:orchestella_flutter/ui/features/workstation/workstation_view_model.dart';

import '../helpers/workspace_finder.dart';
import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

Finder key(String id) => workspaceTarget(id);

void expectCentered(WidgetTester tester, String id) {
  final chip = key(id);
  final bar = find.ancestor(
    of: chip,
    matching: find.byType(TravelingGlassTabs),
  );
  final control = tester.widget<TravelingGlassTabs>(bar);
  final label = find.descendant(
    of: bar,
    matching: find.text(
      control.labels[control.itemKeys!.indexOf(ValueKey(id))],
    ),
  );
  expect(tester.getSize(chip).shortestSide, greaterThanOrEqualTo(48));
  expect(
    (tester.getCenter(label) - tester.getCenter(chip)).distance,
    lessThan(.6),
    reason: id,
  );
}

Future<void> export(WidgetTester t, GlobalKey k, String name) async {
  final dir = Platform.environment['ORCHESTELLA_UI_EVIDENCE_DIR'];
  if (dir == null) return;
  await t.runAsync(() async {
    final boundary =
        k.currentContext!.findRenderObject()! as RenderRepaintBoundary;
    final image = await boundary.toImage(pixelRatio: 2);
    final data = await image.toByteData(format: ui.ImageByteFormat.png);
    image.dispose();
    Directory('$dir/aureole').createSync(recursive: true);
    File('$dir/aureole/$name.png').writeAsBytesSync(data!.buffer.asUint8List());
  });
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  testWidgets('42 themes preserve saved names, colors and CJK metrics', (
    t,
  ) async {
    final palettes = OrchestellaThemeCatalog.presets;
    expect(palettes, hasLength(42));
    for (final p in palettes) {
      final tokens = buildThemeTokens(themeId: p.id, isDark: p.isDark);
      final theme = OpticalThemeData.fromTokens(tokens);
      final typography = theme.toMaterialTheme().textTheme;
      expect(typography.labelLarge!.locale?.scriptCode, 'Hans');
      expect(
        typography.labelLarge!.leadingDistribution,
        TextLeadingDistribution.even,
      );
      expect(typography.headlineSmall!.letterSpacing, 0);
      expect(
        OpticalThemeData.contrastRatio(
          theme.primaryOnContainer,
          theme.primaryContainer,
        ),
        greaterThanOrEqualTo(4.5),
        reason: p.id,
      );
      expect(OpticalSignature.nameOf(theme, tokens), p.displayName);
      expect(theme.primary, Color(tokens.primaryArgb));
      expect(theme.accent, Color(tokens.accentArgb));
    }
  });

  testWidgets(
    'settings and studio keep the applied theme label without a three-color badge',
    (t) async {
      await t.binding.setSurfaceSize(const Size(412, 892));
      addTearDown(() => t.binding.setSurfaceSize(null));
      final boundary = GlobalKey();
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(
          themeId: 'mascot-dark',
          reduceMotion: true,
        ),
      );
      await t.pumpWidget(
        RepaintBoundary(
          key: boundary,
          child: OrchestellaFlutterApp(bridgeService: bridge),
        ),
      );
      await t.pumpAndSettle();
      final vm = t
          .widget<WorkstationScreen>(find.byType(WorkstationScreen))
          .viewModel;
      final cta = key('primary_cta_btn');
      final bounds = t
          .getRect(
            find.descendant(of: cta, matching: find.byType(OrchestellaIcon)),
          )
          .expandToInclude(
            t.getRect(find.descendant(of: cta, matching: find.byType(Text))),
          );
      expect((bounds.center - t.getCenter(cta)).distance, lessThan(.6));
      expect(
        t.getCenter(key('secondary_stop_btn')).dx,
        greaterThan(t.getCenter(key('secondary_detail_btn')).dx),
      );
      void check(String id) {
        expect(key(id), findsNothing);
        expect(
          find.text(OpticalSignature.nameOf(vm.opticalTheme, vm.themeTokens)),
          findsWidgets,
        );
      }

      await t.tap(key('dock_item_config'));
      await t.pumpAndSettle();
      check('settings_signature');
      await t.tap(key('settings_open_theme_studio_btn'));
      await t.pumpAndSettle();
      for (final k in [
        'studio_tab_presets',
        'studio_tab_material',
        'studio_mode_dark',
        'studio_mode_light',
        'studio_mode_system',
      ]) {
        expectCentered(t, k);
      }
      check('studio_signature');
      await vm.setThemeId('everforest');
      await t.pumpAndSettle();
      check('studio_signature');
      await export(t, boundary, 'studio-everforest');
      await vm.setThemeMode(ThemeModeValue.light);
      await t.pumpAndSettle();
      expect(vm.opticalTheme.isDark, isFalse);
      check('studio_signature');
      await export(t, boundary, 'studio-everforest-light');
      await vm.setCustomAccent(0xFF117688);
      await t.pumpAndSettle();
      check('studio_signature');
      await vm.setFontChoice('mono');
      await t.pumpAndSettle();
      expect(
        t
            .widget<AnimatedTheme>(find.byType(AnimatedTheme).first)
            .data
            .textTheme
            .labelMedium!
            .fontFamily,
        'monospace',
      );
      expectCentered(t, 'studio_mode_light');
      await t.tap(key('theme_studio_back_btn'));
      await t.pumpAndSettle();
      check('settings_signature');
      expect(t.takeException(), isNull);
    },
  );

  testWidgets('uncapped 200% RTL mode controls center and wrap at 320 dp', (
    t,
  ) async {
    await t.binding.setSurfaceSize(const Size(320, 800));
    addTearDown(() => t.binding.setSurfaceSize(null));
    final repository = WorkspaceRepository(
      bridge: FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(reduceMotion: true),
      ),
    );
    final vm = WorkstationViewModel(repository: repository);
    addTearDown(repository.dispose);
    addTearDown(vm.dispose);
    await vm.initialize();
    final boundary = GlobalKey();
    await t.pumpWidget(
      MaterialApp(
        theme: vm.opticalTheme.toMaterialTheme(),
        home: MediaQuery(
          data: const MediaQueryData(
            size: Size(320, 800),
            textScaler: TextScaler.linear(2),
          ),
          child: Directionality(
            textDirection: TextDirection.rtl,
            child: RepaintBoundary(
              key: boundary,
              child: OpticalTheme(
                data: vm.opticalTheme,
                child: Material(
                  child: ThemeStudioScreen(viewModel: vm, onClose: () {}),
                ),
              ),
            ),
          ),
        ),
      ),
    );
    await t.pumpAndSettle();
    expect(t.takeException(), isNull);
    for (final id in [
      'studio_mode_light',
      'studio_mode_system',
      'studio_mode_dark',
    ]) {
      expectCentered(t, id);
    }
    await export(t, boundary, 'studio-rtl-200');
  });

  testWidgets(
    'Prism refraction stays local; no painted halo in any material mode',
    (t) async {
      final theme = OpticalThemeData.darkDefault();
      final mark = GlobalKey();
      final base = theme.background.toARGB32() & 255;
      for (final mode in ['liquid', 'frost', 'opaque', 'contrast']) {
        final controller = OrchestellaGlassHostController(
          requestedTier: switch (mode) {
            'frost' => OpticalGlassTier.light,
            'opaque' => OpticalGlassTier.solid,
            _ => OpticalGlassTier.full,
          },
        );
        addTearDown(controller.dispose);
        await t.pumpWidget(
          MaterialApp(
            theme: theme.toMaterialTheme(),
            home: Center(
              child: RepaintBoundary(
                key: mark,
                child: ColoredBox(
                  color: theme.background,
                  child: OpticalTheme(
                    data: theme,
                    reduceMotion: true,
                    preferPlainSurfaces: mode == 'contrast',
                    plateTransmission: mode != 'opaque',
                    frosted: mode == 'frost',
                    child: OrchestellaGlassHost(
                      sizeToOverlay: true,
                      autoAttachFrameMetrics: false,
                      controller: controller,
                      backdrop: const SizedBox.expand(),
                      overlay: const Padding(
                        padding: EdgeInsets.all(20),
                        child: OpticalSurfaceCard(
                          padding: EdgeInsets.zero,
                          heroHighlight: true,
                          child: SizedBox(width: 300, height: 132),
                        ),
                      ),
                    ),
                  ),
                ),
              ),
            ),
          ),
        );
        await t.pumpAndSettle();
        final lens = find.byType(prism.LiquidGlass);
        if (mode == 'liquid' || mode == 'frost') {
          expect(lens, findsOneWidget);
          final style = t.widget<prism.LiquidGlass>(lens).style;
          expect(t.getSize(lens), const Size(300, 132));
          if (mode == 'liquid') {
            expect(style.refraction, greaterThan(0));
            final scheme = prism.Theme.of(t.element(lens)).colorScheme;
            expect(
              style.dispersion,
              prism.LiquidGlassStyle.regular(scheme).dispersion,
            );
          } else {
            expect(style.refraction, 0);
            expect(style.blur, greaterThan(0));
            expect(style.dispersion, 0);
          }
        } else {
          expect(lens, findsNothing);
        }
        await t.runAsync(() async {
          final boundary =
              mark.currentContext!.findRenderObject()! as RenderRepaintBoundary;
          final image = await boundary.toImage(pixelRatio: 2);
          final bytes = (await image.toByteData(
            format: ui.ImageByteFormat.rawRgba,
          ))!;
          int blue(int x, int y) =>
              bytes.getUint8(4 * (image.width * y + x) + 2);
          final peak = blue(144, 40);
          final opposite = blue(420, 40);
          final spill = blue(144, 32);
          final outside = blue(144, 6);
          debugPrint(
            'plate $mode, B8 peak=$peak quiet=$opposite halo=$spill outer=$outside',
          );
          expect(outside, base);
          expect(spill, base);
          if (mode == 'liquid') {
            expect(
              peak,
              greaterThan(opposite),
              reason: 'The Prism rim follows the light direction',
            );
          } else {
            expect(
              peak,
              opposite,
              reason: 'No decorative liquid rim on plain or frosted cards',
            );
          }
          image.dispose();
        });
        expect(t.takeException(), isNull);
        await export(t, mark, 'plate-$mode');
      }
    },
  );

  testWidgets(
    'a cancelled press and reversed drag retain targets and issue no command',
    (t) async {
      await t.binding.setSurfaceSize(const Size(412, 892));
      addTearDown(() => t.binding.setSurfaceSize(null));
      final boundary = GlobalKey();
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(),
      );
      await t.pumpWidget(
        RepaintBoundary(
          key: boundary,
          child: OrchestellaFlutterApp(bridgeService: bridge),
        ),
      );
      await t.pump();
      await t.pump(const Duration(milliseconds: 600));
      final rect = t.getRect(key('primary_cta_btn'));
      final press = await t.startGesture(rect.center);
      await t.pump(const Duration(milliseconds: 115));
      await t.pump(const Duration(milliseconds: 70));
      await export(t, boundary, 'press');
      expect(t.getRect(key('primary_cta_btn')), rect);
      await press.cancel();
      await t.pump(const Duration(milliseconds: 350));
      expect(bridge.openTerminalCalls, isEmpty);
      expect(bridge.startInstanceCalls, isEmpty);
      final start = t.getCenter(key('dock_item_instances'));
      final drag = await t.startGesture(start);
      await drag.moveBy(const Offset(30, 0));
      await t.pump(const Duration(milliseconds: 30));
      await drag.moveBy(const Offset(115, 0));
      await t.pump(const Duration(milliseconds: 60));
      await export(t, boundary, 'drag');
      await drag.moveTo(start);
      await t.pump(const Duration(milliseconds: 30));
      await drag.cancel();
      await t.pump(const Duration(milliseconds: 500));
      expect(t.getRect(key('primary_cta_btn')), rect);
      expect(t.takeException(), isNull);
    },
  );
}
