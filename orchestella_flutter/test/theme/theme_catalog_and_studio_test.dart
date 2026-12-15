import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart' show LogicalKeyboardKey;
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/data/repositories/workspace_repository.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_host.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_tier.dart';
import 'package:orchestella_flutter/ui/core/icons/orchestella_icon_assets.g.dart';
import 'package:orchestella_flutter/ui/core/icons/orchestella_icons.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/core/theme/theme_catalog.dart';
import 'package:orchestella_flutter/ui/features/theme_studio/theme_studio_screen.dart';
import 'package:orchestella_flutter/ui/features/workstation/workstation_view_model.dart';

import '../helpers/workspace_finder.dart';
import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

String get _studioEvidenceDir =>
    "${Platform.environment['ORCHESTELLA_UI_EVIDENCE_DIR'] ?? 'build/ui-evidence'}/theme_studio";

Future<void> _exportPng(
  WidgetTester tester,
  GlobalKey boundaryKey,
  String filename,
) async {
  await tester.runAsync(() async {
    final boundary =
        boundaryKey.currentContext!.findRenderObject()!
            as RenderRepaintBoundary;
    final image = await boundary.toImage(pixelRatio: 2.0);
    final bytes = await image.toByteData(format: ui.ImageByteFormat.png);
    image.dispose();
    if (bytes != null) {
      final dir = Directory(_studioEvidenceDir);
      dir.createSync(recursive: true);
      File('${dir.path}${Platform.pathSeparator}$filename')
          .writeAsBytesSync(bytes.buffer.asUint8List());
    }
  });
}

Future<void> _revealStudioItem(WidgetTester tester, Finder item) async {
  final list = find.byKey(const ValueKey('theme_studio_scroll_view'));
  await tester.scrollUntilVisible(
    item,
    220,
    scrollable: find
        .descendant(of: list, matching: find.byType(Scrollable))
        .first,
  );
  await tester.pumpAndSettle();
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  testWidgets('Studio preview reset confirms locally and preserves on cancel', (
    tester,
  ) async {
    await tester.binding.setSurfaceSize(const Size(412, 892));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    final bridge = FakeWorkspaceBridgeService(
      initialSnapshot: buildSampleSnapshot(reduceMotion: true),
    );
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
    Finder by(String key) => find.byKey(ValueKey(key));

    await tester.tap(by('workstation_theme_studio_btn'));
    await tester.pumpAndSettle();
    await tester.tap(by('studio_tab_material'));
    await tester.pumpAndSettle();

    final snapshot = bridge.currentSnapshot;
    final preview = by('studio_interactive_controls_preview');
    final slider = by('studio_preview_slider');
    final sampleSwitch = by('studio_preview_switch');
    final reset = by('studio_preview_button');
    Finder inPreview(String value) =>
        find.descendant(of: preview, matching: find.text(value));

    await _revealStudioItem(tester, slider);
    expect(inPreview('54%'), findsOneWidget);
    expect(tester.widget<prism.Switch>(sampleSwitch).value, isTrue);
    await tester.tap(sampleSwitch);
    await tester.tapAt(tester.getTopRight(slider) + const Offset(-18, 24));
    await tester.pumpAndSettle();
    expect(inPreview('54%'), findsNothing);
    expect(tester.widget<prism.Switch>(sampleSwitch).value, isFalse);

    Future<void> openReset() async {
      await tester.tap(reset);
      await tester.pumpAndSettle();
      expect(find.byType(prism.AlertDialog), findsOneWidget);
      expect(find.text('重置示例控件？'), findsOneWidget);
    }

    await openReset();
    await tester.tap(by('confirm_dialog_cancel_btn'));
    await tester.pumpAndSettle();
    expect(inPreview('已取消，保留当前示例'), findsOneWidget);
    expect(inPreview('54%'), findsNothing);
    expect(tester.widget<prism.Switch>(sampleSwitch).value, isFalse);

    await openReset();
    await tester.tap(by('confirm_dialog_confirm_btn'));
    await tester.pumpAndSettle();
    expect(find.byType(prism.AlertDialog), findsNothing);
    expect(inPreview('示例已重置'), findsOneWidget);
    expect(inPreview('54%'), findsOneWidget);
    expect(tester.widget<prism.Switch>(sampleSwitch).value, isTrue);
    expect(bridge.currentSnapshot, same(snapshot));
  });

  testWidgets(
    'material preferences survive reopening the workspace and use different render paths',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(412, 892));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      var bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(
          themeId: 'mascot-light',
          isDark: false,
          reduceMotion: true,
        ),
      );
      Finder by(String key) => workspaceTarget(key);
      Future<void> mount() async {
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();
      }

      await mount();
      for (final frosted in [true, false]) {
        await tester.tap(by('workstation_theme_studio_btn'));
        await tester.pumpAndSettle();
        await tester.tap(by('studio_tab_material'));
        await tester.pumpAndSettle();
        expect(find.text('液态玻璃'), findsOneWidget);
        expect(find.text('磨砂玻璃'), findsOneWidget);
        await tester.tap(
          by(frosted ? 'studio_glass_light' : 'studio_glass_full'),
        );
        await tester.pumpAndSettle();
        final saved = bridge.currentSnapshot;
        expect(
          saved.theme.glassMode,
          frosted ? GlassModeValue.auto : GlassModeValue.always,
        );
        expect(
          saved.theme.glassTier,
          frosted ? GlassTierValue.light : GlassTierValue.full,
        );
        final previewHost = tester.widget<OrchestellaGlassHost>(
          find.descendant(
            of: by('studio_workstation_mini_preview'),
            matching: find.byType(OrchestellaGlassHost),
          ),
        );
        expect(
          previewHost.controller.requestedTier,
          frosted ? OpticalGlassTier.light : OpticalGlassTier.full,
        );
        expect(find.byType(prism.LiquidGlassHost), findsOneWidget);
        expect(find.byType(prism.PrismScaffold), findsOneWidget);
        await tester.pumpWidget(const SizedBox());
        bridge = FakeWorkspaceBridgeService(initialSnapshot: saved);
        await mount();
        final actual = tester.widget<OrchestellaGlassHost>(
          find.byType(OrchestellaGlassHost),
        );
        expect(
          actual.controller.requestedTier,
          frosted ? OpticalGlassTier.light : OpticalGlassTier.full,
        );
        expect(
          OpticalTheme.frostedOf(
            tester.element(by('floating_glass_dock_pane')),
          ),
          frosted,
        );
        if (frosted) {
          final style = tester
              .widget<prism.LiquidGlass>(by('optical_frost'))
              .style;
          expect(style.blur, greaterThan(0));
          expect(style.refraction, 0);
          expect(style.dispersion, 0);
          expect(style.rim, 0);
        } else {
          expect(by('optical_frost'), findsNothing);
        }
        expect(tester.takeException(), isNull);
      }
    },
  );

  testWidgets(
    'the moving glass and tint share one shoulder while reversing, cancel preserves selection',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(412, 892));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(
          themeId: 'mascot-light',
          isDark: false,
          reduceMotion: false,
        ),
      );
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      // Active telemetry is intentionally continuous; settle the navigation,
      // not the entire (live) workstation.
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 600));
      Finder by(String key) => workspaceTarget(key);
      final first = by('dock_item_workstation');
      final second = by('dock_item_instances');
      final pitch = tester.getCenter(second).dx - tester.getCenter(first).dx;
      final origin = tester.getCenter(first);

      final dock = by('floating_glass_dock_pane');
      expect(find.byType(prism.NavigationDock), findsOneWidget);
      expect(dock, findsOneWidget);
      final lens = find.descendant(
        of: dock,
        matching: find.byWidgetPredicate(
          (w) => w is prism.LiquidGlass && w.style.refraction < 0,
        ),
      );
      expect(lens, findsNothing);
      final down = await tester.startGesture(origin);
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 220));
      expect(lens, findsOneWidget);
      expect(tester.getSize(lens).width, greaterThan(pitch));
      expect(
        tester.getSize(lens).height,
        greaterThan(
          tester.getSize(find.byType(prism.FloatingNavigationBar)).height,
        ),
      );
      await down.moveBy(Offset(pitch * 2.5, 0));
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 160));
      final forward = tester.getCenter(lens).dx;
      expect(forward, greaterThan(origin.dx + pitch * 2));
      await down.moveBy(Offset(-pitch, 0));
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 150));
      expect(tester.getCenter(lens).dx, lessThan(forward - pitch * .6));
      expect(tester.getCenter(first), origin);
      await down.cancel();
      for (var i = 0; i < 16; i++) {
        await tester.pump(const Duration(milliseconds: 100));
      }
      expect(lens, findsNothing);
      expect(tester.widget<Semantics>(first).properties.selected, isTrue);
      expect(bridge.legacyRouteCalls, isEmpty);
      expect(tester.takeException(), isNull);
    },
  );

  group('ThemeCatalog 42-preset 1:1 parity with Android', () {
    test('contains all 42 shipped presets across 21 paired families with Mascot first', () {
      expect(
        OrchestellaThemeCatalog.presets.length,
        OrchestellaThemeCatalog.expectedPresetCount,
      );
      final ids = OrchestellaThemeCatalog.presets.map((p) => p.id).toSet();
      expect(ids.length, 42);

      // Flagship mascot exact colors
      expect(OrchestellaThemeCatalog.mascotLight.primaryArgb, 0xFF5B4B78);
      expect(OrchestellaThemeCatalog.mascotLight.backgroundArgb, 0xFFFFFFFF);
      expect(OrchestellaThemeCatalog.mascotDark.primaryArgb, 0xFF9B87C4);
      expect(OrchestellaThemeCatalog.mascotDark.backgroundArgb, 0xFF0E0C12);
      expect(
        OrchestellaThemeCatalog.migratedId('mascot-lavender'),
        'mascot-light',
      );
      expect(
        OrchestellaThemeCatalog.resolve('mascot-lavender').id,
        'mascot-light',
      );

      // Dark & Light grouping yields 21 families with Mascot pinned at index 0
      final darkGroups = OrchestellaThemeCatalog.groups(isDark: true);
      final lightGroups = OrchestellaThemeCatalog.groups(isDark: false);
      expect(darkGroups.length, 21);
      expect(lightGroups.length, 21);
      expect(darkGroups.first.familyId, 'mascot');
      expect(darkGroups.first.theme.id, 'mascot-dark');
      expect(lightGroups.first.familyId, 'mascot');
      expect(lightGroups.first.theme.id, 'mascot-light');

      // Every single preset has valid 16-color ANSI palette and passes WCAG contrast
      for (final preset in OrchestellaThemeCatalog.presets) {
        expect(preset.ansiArgb.length, 16, reason: '${preset.id} ANSI length');
        final optical = OpticalThemeData.fromPreset(preset);
        expect(
          OpticalThemeData.contrastRatio(optical.text, optical.surface),
          greaterThanOrEqualTo(4.5),
          reason: '${preset.id} text contrast < 4.5',
        );
        expect(
          OpticalThemeData.contrastRatio(optical.textDim, optical.surface),
          greaterThanOrEqualTo(4.5),
          reason: '${preset.id} muted contrast < 4.5',
        );
        expect(
          OpticalThemeData.contrastRatio(optical.onPrimary, optical.primary),
          greaterThanOrEqualTo(4.5),
          reason: '${preset.id} onPrimary contrast < 4.5',
        );
      }
    });
  });

  group('Orchestella synced SVG vector icon & brand assets', () {
    testWidgets(
      'all 52 SVG vector assets and DistroIcon aliases render cleanly',
      (tester) async {
        expect(OrchestellaIconAssets.allIcons.length, 52);

        await tester.pumpWidget(
          MaterialApp(
            home: OpticalTheme(
              data: OpticalThemeData.darkDefault(),
              child: Scaffold(
                body: SingleChildScrollView(
                  child: Wrap(
                    spacing: 4,
                    runSpacing: 4,
                    children: [
                      for (final path in OrchestellaIconAssets.allIcons)
                        OrchestellaIcon(path, size: 18, color: Colors.white),
                      for (final distro in const [
                        'ubuntu',
                        'debian',
                        'fedora',
                        'arch',
                        'archlinux',
                        'opensuse',
                        'almalinux',
                        'rocky',
                        'alpine',
                        'kali',
                        'unknown-distro',
                      ])
                        DistroEmblemBadge(distroId: distro),
                      Image.asset(
                        OrchestellaIconAssets.mascotOriginal,
                        width: 36,
                        height: 36,
                      ),
                    ],
                  ),
                ),
              ),
            ),
          ),
        );
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
      },
    );
  });

  group('Theme & Material Studio interactive flows & visual renders', () {
    testWidgets('RTL keyboard traversal reaches the last lazy family', (
      tester,
    ) async {
      await tester.binding.setSurfaceSize(const Size(520, 640));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(isDark: true, reduceMotion: true),
      );
      final repo = WorkspaceRepository(bridge: bridge);
      final vm = WorkstationViewModel(repository: repo);
      addTearDown(repo.dispose);
      addTearDown(vm.dispose);
      await vm.initialize();
      await tester.pumpWidget(
        MaterialApp(
          home: Directionality(
            textDirection: TextDirection.rtl,
            child: Scaffold(
              body: ThemeStudioScreen(viewModel: vm, onClose: () {}),
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      final groups = OrchestellaThemeCatalog.groups(isDark: true)
          .where((group) => !group.isMascot)
          .toList();
      Finder tile(int i) =>
          find.byKey(ValueKey('preset_family_${groups[i].familyId}'));
      await _revealStudioItem(tester, tile(0));
      expect(
        tester.getCenter(tile(0)).dx,
        greaterThan(tester.getCenter(tile(1)).dx),
      );
      FocusNode focus(int i) => Focus.of(
        tester.element(
          find.descendant(of: tile(i), matching: find.byType(Text)).first,
        ),
      );
      focus(0).requestFocus();
      await tester.pumpAndSettle();
      for (var i = 1; i < groups.length; i++) {
        await tester.sendKeyEvent(LogicalKeyboardKey.tab);
        await tester.pumpAndSettle();
        expect(
          focus(i).hasFocus,
          isTrue,
          reason: 'Family $i must be reachable by Tab',
        );
      }
      await tester.sendKeyEvent(LogicalKeyboardKey.enter);
      await tester.pumpAndSettle();
      expect(bridge.currentSnapshot.theme.themeId, groups.last.theme.id);
      expect(tester.takeException(), isNull);
    });

    for (final viewport in [const Size(320, 680), const Size(880, 620)]) {
      testWidgets('preset rows are lazy and selectable at $viewport', (
        tester,
      ) async {
        await tester.binding.setSurfaceSize(viewport);
        addTearDown(() => tester.binding.setSurfaceSize(null));
        final narrow = viewport.width < 400;
        tester.platformDispatcher.textScaleFactorTestValue = narrow ? 2 : 1;
        addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            themeId: 'mascot-dark',
            isDark: true,
            reduceMotion: true,
          ),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();
        await tester.tap(
          find.byKey(const ValueKey('workstation_theme_studio_btn')),
        );
        await tester.pumpAndSettle();
        final groups = OrchestellaThemeCatalog.groups(isDark: true)
            .where((group) => !group.isMascot)
            .toList();
        Finder tile(int i) =>
            find.byKey(ValueKey('preset_family_${groups[i].familyId}'));
        final last = tile(groups.length - 1);
        expect(
          last,
          findsNothing,
          reason: 'Do not mount the entire palette on entry',
        );
        await _revealStudioItem(tester, tile(0));
        final a = tester.getTopLeft(tile(0));
        final b = tester.getTopLeft(tile(1));
        if (narrow) {
          expect(b.dx, a.dx);
          expect(b.dy, greaterThan(a.dy));
        } else {
          expect(b.dy, a.dy);
          expect(b.dx, greaterThan(a.dx));
          expect(tester.getSize(tile(0)).width, lessThanOrEqualTo(355));
        }
        await _revealStudioItem(tester, last);
        await tester.tap(last);
        await tester.pumpAndSettle();
        expect(bridge.currentSnapshot.theme.themeId, groups.last.theme.id);
        // Prism annotates the render surface, not a Semantics wrapper.
        final semantics = tester.getSemantics(last).getSemanticsData();
        expect(semantics.flagsCollection.isButton, isTrue);
        expect(semantics.flagsCollection.isSelected, ui.Tristate.isTrue);
        expect(semantics.hasAction(ui.SemanticsAction.tap), isTrue);
        await _revealStudioItem(
          tester,
          find.byKey(const ValueKey('custom_slot_edit_2')),
        );
        expect(tester.takeException(), isNull);
      });
    }

    testWidgets(
      'opens from Workstation top palette & dock, switches presets, edits accent/wallpaper/glass, and imports/exports JSON',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            themeId: 'mascot-dark',
            isDark: true,
            reduceMotion: true,
          ),
        );

        await tester.pumpWidget(
          OrchestellaFlutterApp(
            bridgeService: bridge,
            previewWallpaperAsset: OrchestellaIconAssets.mascotOriginal,
          ),
        );
        await tester.pumpAndSettle();

        // 1. Open Theme Studio from Workstation top palette button
        await tester.tap(
          find.byKey(const ValueKey('workstation_theme_studio_btn')),
        );
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('workstation_theme_studio_screen')),
          findsOneWidget,
        );

        // 2. Switch to Everforest preset and verify bridge call
        await _revealStudioItem(
          tester,
          find.byKey(const ValueKey('preset_family_everforest')),
        );
        await tester.tap(
          find.byKey(const ValueKey('preset_family_everforest')),
        );
        await tester.pumpAndSettle();
        expect(bridge.themeIdCalls, contains('everforest'));
        expect(bridge.currentSnapshot.theme.themeId, 'everforest');

        // 3. Switch to Accent tab -> apply custom hex + toggle cursor blink
        await tester.tap(find.byKey(const ValueKey('studio_tab_accent')));
        await tester.pumpAndSettle();
        await tester.enterText(
          find.byKey(const ValueKey('accent_hex_input')),
          '#9B87C4',
        );
        await tester.tap(find.byKey(const ValueKey('accent_hex_apply_btn')));
        await tester.pumpAndSettle();
        expect(bridge.currentSnapshot.theme.customAccentArgb, 0xFF9B87C4);

        await tester.ensureVisible(
          find.byKey(const ValueKey('studio_cursor_blink_switch')),
        );
        await tester.tap(
          find.byKey(const ValueKey('studio_cursor_blink_switch')),
        );
        await tester.pumpAndSettle();
        expect(bridge.currentSnapshot.theme.cursorBlink, isFalse);

        // 4. Switch to Background tab -> pick wallpaper & clear wallpaper
        await tester.tap(find.byKey(const ValueKey('studio_tab_background')));
        await tester.pumpAndSettle();
        await tester.tap(
          find.byKey(const ValueKey('studio_pick_wallpaper_btn')),
        );
        await tester.pumpAndSettle();
        expect(bridge.pickWallpaperCalls, 1);
        expect(bridge.currentSnapshot.theme.backgroundUri, isNotNull);

        await tester.tap(
          find.byKey(const ValueKey('studio_clear_wallpaper_btn')),
        );
        await tester.pumpAndSettle();
        expect(bridge.currentSnapshot.theme.backgroundUri, isNull);

        // 5. Switch to Material tab -> test 3-tier glass + live interactive controls + export/import JSON
        await tester.tap(find.byKey(const ValueKey('studio_tab_material')));
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('studio_workstation_mini_preview')),
          findsOneWidget,
        );
        expect(
          find.byKey(const ValueKey('studio_terminal_palette_preview')),
          findsOneWidget,
        );

        expect(find.byKey(const ValueKey('studio_signature')), findsNothing);
        expect(find.text('纯平面'), findsOneWidget);
        await tester.tap(find.byKey(const ValueKey('studio_glass_solid')));
        await tester.pumpAndSettle();
        expect(bridge.currentSnapshot.theme.glassMode, GlassModeValue.off);
        expect(bridge.currentSnapshot.theme.glassTier, GlassTierValue.solid);
        expect(find.text('使用实色控件，关闭背景模糊与折射。'), findsOneWidget);
        await tester.tap(find.byKey(const ValueKey('studio_glass_light')));
        await tester.pumpAndSettle();
        expect(bridge.currentSnapshot.theme.glassTier, GlassTierValue.light);

        await tester.tap(find.byKey(const ValueKey('studio_glass_full')));
        await tester.pumpAndSettle();
        expect(bridge.currentSnapshot.theme.glassTier, GlassTierValue.full);

        // The preview opens the actual Prism confirmation component.
        await tester.ensureVisible(
          find.byKey(const ValueKey('studio_preview_button')),
        );
        await tester.pumpAndSettle();
        await tester.tap(find.byKey(const ValueKey('studio_preview_button')));
        await tester.pumpAndSettle();
        expect(find.byType(prism.AlertDialog), findsOneWidget);
        await tester.tap(
          find.byKey(const ValueKey('confirm_dialog_cancel_btn')),
        );
        await tester.pumpAndSettle();

        // Scroll back to top and verify Export JSON dialog
        await tester.drag(
          find.byKey(const ValueKey('theme_studio_scroll_view')),
          const Offset(0, 600),
        );
        await tester.pumpAndSettle();
        await tester.tap(find.byKey(const ValueKey('theme_studio_export_btn')));
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('theme_export_json_text')),
          findsOneWidget,
        );
        await tester.tap(find.text('完成'));
        await tester.pumpAndSettle();

        // Import invalid JSON shows structured error without crashing
        await tester.tap(find.byKey(const ValueKey('theme_studio_import_btn')));
        await tester.pumpAndSettle();
        await tester.enterText(
          find.byKey(const ValueKey('theme_import_json_field')),
          '{"bad":true}',
        );
        await tester.tap(
          find.byKey(const ValueKey('theme_import_confirm_btn')),
        );
        await tester.pumpAndSettle();
        expect(find.textContaining('schemaVersion'), findsOneWidget);

        // Switch back to Presets tab & create/save Custom Slot 1
        await tester.tap(find.byKey(const ValueKey('studio_tab_presets')));
        await tester.pumpAndSettle();
        await _revealStudioItem(
          tester,
          find.byKey(const ValueKey('custom_slot_edit_0')),
        );
        await tester.pumpAndSettle();
        await tester.tap(find.byKey(const ValueKey('custom_slot_edit_0')));
        await tester.pumpAndSettle();
        await tester.enterText(
          find.byKey(const ValueKey('custom_slot_name_field')),
          '夜紫实验',
        );
        await tester.tap(find.byKey(const ValueKey('custom_slot_save_btn')));
        await tester.pumpAndSettle();
        expect(bridge.currentSnapshot.theme.themeId, 'custom:1');

        // Return to Workstation -> open Config tab -> launch Theme Studio from Settings Hub
        await tester.tap(find.byKey(const ValueKey('theme_studio_back_btn')));
        await tester.pumpAndSettle();
        await tester.tap(workspaceTarget('dock_item_config'));
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('shell_settings_screen')),
          findsOneWidget,
        );
        await tester.tap(
          find.byKey(const ValueKey('settings_open_theme_studio_btn')),
        );
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('workstation_theme_studio_screen')),
          findsOneWidget,
        );
      },
    );

    testWidgets(
      'Export Theme Studio (Presets & Material tabs, Dark & Light) and Wallpaper Glass Workstation PNG renders',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        for (final scene in [
          (
            isDark: true,
            tabKey: 'studio_tab_presets',
            file: 'studio_presets_dark_412x892.png',
          ),
          (
            isDark: false,
            tabKey: 'studio_tab_presets',
            file: 'studio_presets_light_412x892.png',
          ),
          (
            isDark: true,
            tabKey: 'studio_tab_material',
            file: 'studio_material_dark_412x892.png',
          ),
          (
            isDark: false,
            tabKey: 'studio_tab_material',
            file: 'studio_material_light_412x892.png',
          ),
        ]) {
          final boundaryKey = GlobalKey();
          final glassController = OrchestellaGlassHostController(
            requestedTier: OpticalGlassTier.full,
          );
          final bridge = FakeWorkspaceBridgeService(
            initialSnapshot: buildSampleSnapshot(
              themeId: scene.isDark ? 'mascot-dark' : 'mascot-light',
              isDark: scene.isDark,
              glassTier: GlassTierValue.full,
              reduceMotion: true,
            ),
          );
          await tester.pumpWidget(
            RepaintBoundary(
              key: boundaryKey,
              child: OrchestellaFlutterApp(
                key: ValueKey(scene.file),
                bridgeService: bridge,
                glassHostController: glassController,
                previewWallpaperAsset: OrchestellaIconAssets.mascotOriginal,
              ),
            ),
          );
          await tester.pumpAndSettle();
          await tester.tap(
            find.byKey(const ValueKey('workstation_theme_studio_btn')),
          );
          await tester.pumpAndSettle();
          await tester.tap(find.byKey(ValueKey(scene.tabKey)));
          await tester.pumpAndSettle();
          await _exportPng(tester, boundaryKey, scene.file);
          glassController.dispose();
        }
      },
    );

    testWidgets(
      'Custom slot terminal colors and accent-tab terminal font color override persist cleanly',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            themeId: 'mascot-dark',
            isDark: true,
            reduceMotion: true,
          ),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        await tester.tap(
          find.byKey(const ValueKey('workstation_theme_studio_btn')),
        );
        await tester.pumpAndSettle();

        // 1. Edit Custom Slot 1: pick custom terminal background & terminal font color via hex
        await _revealStudioItem(
          tester,
          find.byKey(const ValueKey('custom_slot_edit_0')),
        );
        await tester.tap(find.byKey(const ValueKey('custom_slot_edit_0')));
        await tester.pumpAndSettle();

        final termBgInput = find.byKey(
          const ValueKey('custom_slot_term_bg_hex_input'),
        );
        await tester.ensureVisible(termBgInput);
        await tester.enterText(termBgInput, '#000000');
        await tester.tap(
          find.byKey(const ValueKey('custom_slot_term_bg_hex_apply')),
        );
        await tester.pumpAndSettle();

        final termFgInput = find.byKey(
          const ValueKey('custom_slot_term_fg_hex_input'),
        );
        await tester.ensureVisible(termFgInput);
        await tester.enterText(termFgInput, '#50FA7B');
        await tester.tap(
          find.byKey(const ValueKey('custom_slot_term_fg_hex_apply')),
        );
        await tester.pumpAndSettle();

        await tester.tap(find.byKey(const ValueKey('custom_slot_save_btn')));
        await tester.pumpAndSettle();
        expect(bridge.currentSnapshot.theme.themeId, 'custom:1');
        expect(bridge.currentSnapshot.theme.terminalBgArgb, 0xFF000000);
        expect(bridge.currentSnapshot.theme.terminalFgArgb, 0xFF50FA7B);

        // 2. Switch to Accent tab & test terminal-only font & symbol color overrides
        //    verifying outer app UI textArgb and accentArgb remain untouched.
        final uiTextBefore = bridge.currentSnapshot.theme.textArgb;
        final uiAccentBefore = bridge.currentSnapshot.theme.accentArgb;
        await tester.tap(find.byKey(const ValueKey('studio_tab_accent')));
        await tester.pumpAndSettle();
        final scroll = find
            .descendant(
              of: find.byKey(const ValueKey('theme_studio_scroll_view')),
              matching: find.byType(Scrollable),
            )
            .first;
        final fgHexInput = find.byKey(const ValueKey('terminal_fg_hex_input'));
        await tester.scrollUntilVisible(fgHexInput, 260, scrollable: scroll);
        await tester.enterText(fgHexInput, '#8BE9FD');
        await tester.tap(find.byKey(const ValueKey('terminal_fg_hex_apply')));
        await tester.pumpAndSettle();
        expect(bridge.currentSnapshot.theme.terminalCustomFgArgb, 0xFF8BE9FD);
        expect(bridge.currentSnapshot.theme.terminalFgArgb, 0xFF8BE9FD);
        expect(bridge.currentSnapshot.theme.textArgb, uiTextBefore);
        // Terminal color changes show a one-shot floating bubble, never the top banner
        expect(
          find.byKey(const ValueKey('theme_studio_bubble_toast')),
          findsOneWidget,
        );
        expect(
          find.byKey(const ValueKey('theme_studio_feedback_banner')),
          findsNothing,
        );

        // Color wheel exists on terminal font, prompt symbol, and telemetry glow controls
        final fgWheelUp = find.byKey(const ValueKey('terminal_fg_hue_up'));
        await tester.scrollUntilVisible(fgWheelUp, -200, scrollable: scroll);
        await tester.tap(fgWheelUp);
        await tester.pumpAndSettle();
        expect(bridge.currentSnapshot.theme.terminalCustomFgArgb, isNotNull);
        expect(bridge.currentSnapshot.theme.textArgb, uiTextBefore);

        final symHexInput = find.byKey(
          const ValueKey('terminal_prompt_hex_input'),
        );
        await tester.scrollUntilVisible(symHexInput, 260, scrollable: scroll);
        await tester.enterText(symHexInput, '#FF79C6');
        await tester.tap(
          find.byKey(const ValueKey('terminal_prompt_hex_apply')),
        );
        await tester.pumpAndSettle();
        expect(
          bridge.currentSnapshot.theme.terminalPromptAccentArgb,
          0xFFFF79C6,
        );
        expect(bridge.currentSnapshot.theme.ansiColors[2], 0xFFFF79C6);
        expect(bridge.currentSnapshot.theme.ansiColors[5], 0xFFFF79C6);
        expect(bridge.currentSnapshot.theme.textArgb, uiTextBefore);
        expect(bridge.currentSnapshot.theme.accentArgb, uiAccentBefore);
        expect(
          find.byKey(const ValueKey('theme_studio_feedback_banner')),
          findsNothing,
        );

        await tester.tap(
          find.byKey(const ValueKey('terminal_prompt_follow_theme_chip')),
        );
        await tester.pumpAndSettle();
        expect(bridge.currentSnapshot.theme.terminalPromptAccentArgb, isNull);

        await tester.scrollUntilVisible(
          find.byKey(const ValueKey('terminal_fg_follow_theme_chip')),
          -200,
          scrollable: scroll,
        );
        await tester.tap(
          find.byKey(const ValueKey('terminal_fg_follow_theme_chip')),
        );
        await tester.pumpAndSettle();
        expect(bridge.currentSnapshot.theme.terminalCustomFgArgb, isNull);
      },
    );
  });
}
