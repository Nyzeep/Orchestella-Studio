import 'dart:math' as math;

import 'package:flutter_test/flutter_test.dart';
import 'package:prism_ui/prism_ui.dart' as prism;
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/theme/theme_catalog.dart';
import 'package:orchestella_flutter/ui/core/glass/traveling_glass_tabs.dart';
import 'package:orchestella_flutter/ui/features/workstation/workstation_screen.dart';
import 'package:orchestella_flutter/ui/features/workstation/workstation_view_model.dart';

import '../helpers/fake_workspace_bridge.dart';

Finder _key(String value) => find.byKey(ValueKey(value));

Future<WorkstationViewModel> _openStudio(WidgetTester tester) async {
  await tester.binding.setSurfaceSize(const Size(412, 892));
  addTearDown(() => tester.binding.setSurfaceSize(null));
  await tester.pumpWidget(
    OrchestellaFlutterApp(
      bridgeService: FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(themeId: 'mascot-dark'),
      ),
    ),
  );
  // Home status is intentionally animated indefinitely with motion on.
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 500));
  await tester.tap(_key('workstation_theme_studio_btn'));
  await tester.pumpAndSettle();
  return tester
      .widget<WorkstationScreen>(find.byType(WorkstationScreen))
      .viewModel;
}

void main() {
  test('sRGB decoding stays exact for every eight-bit channel', () {
    for (var n = 0; n <= 255; ++n) {
      final c = n / 255.0;
      final channel = c <= 0.04045
          ? c / 12.92
          : math.pow((c + 0.055) / 1.055, 2.4).toDouble();
      for (final (shift, weight) in [(16, .2126), (8, .7152), (0, .0722)]) {
        expect(
          OrchestellaColorMath.luminanceArgb(0xFF000000 | (n << shift)),
          weight * channel,
        );
      }
    }
  });

  test('each brightness shares only immutable preset groups', () {
    for (final dark in [true, false]) {
      final groups = OrchestellaThemeCatalog.groups(isDark: dark);
      expect(OrchestellaThemeCatalog.groups(isDark: dark), same(groups));
      expect(groups.first.isMascot, isTrue);
      expect(groups.length, 21);
      expect(() => groups.removeAt(0), throwsUnsupportedError);
    }
  });

  testWidgets('interpolating typography does not rebuild preset rows', (
    tester,
  ) async {
    final vm = await _openStudio(tester);
    await vm.setThemeMode(ThemeModeValue.light);
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 32));
    final group = OrchestellaThemeCatalog.groups(isDark: false)
        .firstWhere((g) => !g.isMascot);
    final row = _key('preset_family_${group.familyId}');
    final plate = find
        .descendant(of: row, matching: find.byType(prism.PressSurface))
        .first;
    final before = tester.widget(row);
    final card = tester.widget(plate);
    // Looking up Theme.of(rowContext) would itself subscribe the card.
    final theme = find.ancestor(of: row, matching: find.byType(Theme)).first;
    Color primary() => tester.widget<Theme>(theme).data.colorScheme.primary;
    final oldColor = primary();
    await tester.pump(const Duration(milliseconds: 64));
    expect(primary(), isNot(oldColor));
    expect(tester.widget(row), same(before));
    expect(tester.widget(plate), same(card));
    await tester.pumpAndSettle();
    expect(vm.opticalTheme.isDark, isFalse);
    expect(tester.takeException(), isNull);
  });

  testWidgets(
    'rapid reversals and reduced motion settle on the latest palette',
    (tester) async {
      final vm = await _openStudio(tester);
      const delays = [72, 120, 168, 16, 16];
      for (var i = 0; i < delays.length; i++) {
        await tester.tap(
          _key(i.isEven ? 'studio_mode_light' : 'studio_mode_dark'),
        );
        await tester.pump();
        await tester.pump(Duration(milliseconds: delays[i]));
        expect(vm.opticalTheme.isDark, i.isOdd);
      }
      await tester.pumpAndSettle();
      expect(vm.opticalTheme.isDark, isFalse);
      vm.setElasticMotionEnabled(false);
      await tester.pump();
      await tester.tap(_key('studio_mode_dark'));
      await tester.pump();
      expect(vm.opticalTheme.isDark, isTrue);
      expect(
        tester.widget<AnimatedTheme>(find.byType(AnimatedTheme).first).duration,
        Duration.zero,
      );
      final group = OrchestellaThemeCatalog.groups(isDark: true)
          .firstWhere((g) => !g.isMascot);
      final plate = find
          .descendant(
            of: _key('preset_family_${group.familyId}'),
            matching: find.byType(prism.PressSurface),
          )
          .first;
      expect(
        tester.widget<prism.PressSurface>(plate).fill,
        vm.opticalTheme.surface,
      );
      for (final id in ['studio_tab_presets', 'studio_mode_dark']) {
        final tabs = find.ancestor(
          of: _key(id),
          matching: find.byType(TravelingGlassTabs),
        );
        final marker = find.descendant(
          of: tabs,
          matching: _key('glass_tabs_marker'),
        );
        expect(tester.getCenter(marker), tester.getCenter(_key(id)));
        expect(
          find.descendant(of: tabs, matching: find.byType(prism.LiquidGlass)),
          findsNothing,
        );
      }
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets(
    'plate and cursor edits skip Material transitions, palette and font still update',
    (tester) async {
      final vm = await _openStudio(tester);
      ThemeData material() =>
          tester.widget<AnimatedTheme>(find.byType(AnimatedTheme).first).data;
      final start = material();
      await vm.setSurfaceOpacityPercent(74);
      await tester.pump();
      expect(vm.opticalTheme.surfaceOpacityPercent, 74);
      expect(material(), same(start));
      await vm.setTerminalScrimAlpha(112);
      await vm.setCursorBlink(false);
      await tester.pump();
      expect(vm.opticalTheme.terminalScrimAlpha, 112);
      expect(vm.themeTokens!.cursorBlink, isFalse);
      expect(material(), same(start));
      await vm.setFontChoice('mono');
      await tester.pumpAndSettle();
      expect(material().textTheme.labelMedium!.fontFamily, 'monospace');
      await vm.setCustomAccent(0xFF026552);
      await tester.pumpAndSettle();
      // The saved swatch stays verbatim; both UI libraries use the same
      // derived action role so it remains readable with either material.
      expect(vm.opticalTheme.primary, const Color(0xFF026552));
      expect(material().colorScheme.primary, vm.opticalTheme.signal);
      expect(
        material().colorScheme.primary,
        vm.opticalTheme.prismTheme.colorScheme.primary,
      );
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets('preview interactions leave glass and terminal subtrees intact', (
    tester,
  ) async {
    await _openStudio(tester);
    await tester.tap(_key('studio_tab_material'));
    await tester.pumpAndSettle();
    final terminal = _key('studio_terminal_palette_preview');
    final mini = _key('studio_workstation_mini_preview');
    final control = _key('studio_preview_slider');
    await tester.ensureVisible(control);
    await tester.pumpAndSettle();
    final oldTerminal = tester.widget(terminal);
    final oldMini = tester.widget(mini);
    tester.widget<prism.Slider>(control).onChanged!(.8);
    await tester.pump();
    expect(tester.widget<prism.Slider>(control).value, .8);
    expect(tester.widget(mini), same(oldMini));
    expect(tester.widget(terminal), same(oldTerminal));
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
  });
}
