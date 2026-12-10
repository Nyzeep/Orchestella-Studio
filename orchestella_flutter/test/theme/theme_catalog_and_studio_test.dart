import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/rendering.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_host.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_tier.dart';
import 'package:orchestella_flutter/ui/core/icons/orchestella_icon_assets.g.dart';
import 'package:orchestella_flutter/ui/core/icons/orchestella_icons.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/core/theme/theme_catalog.dart';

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

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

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
        await tester.ensureVisible(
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

        await tester.tap(find.byKey(const ValueKey('studio_glass_light')));
        await tester.pumpAndSettle();
        expect(bridge.currentSnapshot.theme.glassTier, GlassTierValue.light);

        await tester.tap(find.byKey(const ValueKey('studio_glass_full')));
        await tester.pumpAndSettle();
        expect(bridge.currentSnapshot.theme.glassTier, GlassTierValue.full);

        // Interactive button in Ref-05 preview responds live
        await tester.ensureVisible(
          find.byKey(const ValueKey('studio_preview_button')),
        );
        await tester.pumpAndSettle();
        await tester.tap(find.byKey(const ValueKey('studio_preview_button')));
        await tester.pump();
        expect(find.text('按钮 · 1'), findsOneWidget);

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
        await tester.drag(
          find.byKey(const ValueKey('theme_studio_scroll_view')),
          const Offset(0, -1400),
        );
        await tester.pumpAndSettle();
        await tester.ensureVisible(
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
        await tester.tap(find.byKey(const ValueKey('dock_item_config')));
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
  });
}
