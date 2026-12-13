import 'dart:ui' as ui;

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/ui/core/surfaces/optical_page_bar.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/core/theme/theme_catalog.dart';

import '../helpers/workspace_finder.dart';
import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  Finder byId(String id) => workspaceTarget(id);
  Future<void> tap(WidgetTester tester, String id) async {
    await Scrollable.ensureVisible(tester.element(byId(id)), alignment: .45);
    await tester.pumpAndSettle();
    await tester.tap(byId(id));
    await tester.pumpAndSettle();
  }

  test('presets keep readable ink along both slopes of the tonal field', () {
    for (final preset in OrchestellaThemeCatalog.presets) {
      final theme = OpticalThemeData.fromPreset(preset);
      for (final edge in [theme.fieldStart, theme.fieldEnd, theme.fieldLight]) {
        for (var i = 0; i <= 10; i++) {
          final sample = Color.lerp(theme.background, edge, i / 10)!;
          for (final ink in [
            theme.text,
            theme.textDim,
            theme.canvasInk(theme.primary),
          ]) {
            expect(
              OpticalThemeData.contrastRatio(ink, sample),
              greaterThanOrEqualTo(4.5),
              reason: '${preset.id}: $ink on $sample',
            );
          }
          final feature = Color.alphaBlend(theme.featureFill, sample);
          for (final ink in [theme.text, theme.textDim]) {
            expect(
              OpticalThemeData.contrastRatio(ink, feature),
              greaterThanOrEqualTo(4.5),
              reason: '${preset.id}: $ink on refractive plate $feature',
            );
          }
        }
      }
      for (final ink in [theme.bubbleInk, theme.bubbleAccent]) {
        expect(
          OpticalThemeData.contrastRatio(ink, theme.bubble),
          greaterThanOrEqualTo(4.5),
          reason: preset.id,
        );
      }
      for (final (ink, fill) in [
        (theme.activeInk, theme.activeFill),
        (theme.signalInk, theme.signal),
      ]) {
        expect(
          OpticalThemeData.contrastRatio(ink, fill),
          greaterThanOrEqualTo(4.5),
          reason: '${preset.id}: $ink on $fill',
        );
      }
      final style = theme.toMaterialTheme().outlinedButtonTheme.style!;
      expect(style.side!.resolve({}), BorderSide.none);
      expect(style.side!.resolve({WidgetState.focused})!.width, greaterThan(0));
    }
  });

  test('raised and resting Prism styles separate light from focus', () {
    for (final theme in [
      OpticalThemeData.lightDefault(),
      OpticalThemeData.darkDefault(),
    ]) {
      final colors = theme.prismTheme.colorScheme;
      final rest = prism.LiquidGlassStyle.pill(colors);
      final lens = prism.LiquidGlassStyle.lens(colors);
      expect(rest.refraction, greaterThan(0));
      expect(lens.refraction, lessThan(0));
      expect(lens.dispersion, greaterThan(0));
      expect(lens.scale(.5).refraction, greaterThan(lens.refraction));
    }
  });

  test('the feature refraction program is bundled and compiles', () async {
    final program = await ui.FragmentProgram.fromAsset(
      'packages/prism_ui/shaders/liquid_glass.frag',
    );
    final shader = program.fragmentShader();
    addTearDown(shader.dispose);
    shader
      ..setFloat(2, 3)
      ..setFloat(3, 24);
  });

  testWidgets('explicit gradient selection exits OLED and stays motion safe', (
    tester,
  ) async {
    await tester.binding.setSurfaceSize(const Size(412, 892));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    final bridge = FakeWorkspaceBridgeService(
      initialSnapshot: buildSampleSnapshot(pureBlack: true, reduceMotion: true),
    );
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
    expect(byId('optical_tonal_light'), findsNothing);
    await tap(tester, 'workstation_theme_studio_btn');
    await tap(tester, 'studio_tab_background');
    await tap(tester, 'backdrop_mode_tonal');
    expect(bridge.currentSnapshot.theme.pureBlack, isFalse);
    final fields = tester.widgetList<AnimatedContainer>(
      byId('optical_tonal_light'),
    );
    expect(fields, isNotEmpty);
    for (final field in fields) {
      expect(field.duration, Duration.zero);
    }
    await tap(tester, 'theme_studio_back_btn');
    expect(byId('optical_tonal_light'), findsOneWidget);
    expect(bridge.legacyRouteCalls, isEmpty);
  });

  testWidgets(
    'short home notes and secondary navigation retain their actions',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(360, 780));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final snapshot = buildSampleSnapshot(reduceMotion: true);
      final bridge = FakeWorkspaceBridgeService(initialSnapshot: snapshot);
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();
      expect(find.text(snapshot.recommendationDetail!), findsNothing);
      await tap(tester, 'workstation_recommendation');
      expect(find.text(snapshot.recommendationDetail!), findsOneWidget);
      await tap(tester, 'dock_item_config');
      for (final (route, back) in [
        ('system', 'settings_sub'),
        ('guest_features', 'guest_features'),
        ('compat', 'compat'),
        ('logs', 'log_viewer'),
        ('about', 'about'),
      ]) {
        await tap(tester, 'settings_nav_$route');
        expect(find.byType(OpticalPageBar), findsOneWidget);
        final key = '${back}_back_btn';
        final size = tester.getSize(byId(key));
        expect(size.width, greaterThanOrEqualTo(48));
        expect(size.height, greaterThanOrEqualTo(48));
        await tap(tester, key);
        expect(byId('shell_settings_screen'), findsOneWidget);
      }
      expect(tester.takeException(), isNull);
      expect(bridge.legacyRouteCalls, isEmpty);
    },
  );
}
