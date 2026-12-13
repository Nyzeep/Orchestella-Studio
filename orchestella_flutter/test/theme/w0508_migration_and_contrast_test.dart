import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_host.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_tier.dart';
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

  group('W05·08(a) Wave 04 Migration & Settings Protection', () {
    test('all 42 presets + legacy mascot-lavender + full ThemeTokens snapshot round-trip cleanly', () {
      expect(OrchestellaThemeCatalog.presets.length, 42);
      expect(
        OrchestellaThemeCatalog.migratedId('mascot-lavender'),
        'mascot-light',
      );
      expect(
        OrchestellaThemeCatalog.resolveForMode(
          'mascot-lavender',
          isDark: true,
        ).id,
        'mascot-dark',
      );
      expect(
        OrchestellaThemeCatalog.resolveForMode(
          'mascot-lavender',
          isDark: false,
        ).id,
        'mascot-light',
      );

      // Legacy Wave 04 token fixture with mascot-lavender, custom slots, pureBlack,
      // cornerRadius 20, textScale 120%, surfaceOpacity 75%, glass auto/light, fixed nav.
      final slot1 = CustomThemeSlotData(
        slotIndex: 0,
        name: 'Wave04 Custom',
        isDark: true,
        backgroundArgb: 0xFF0A0C10,
        surfaceArgb: 0xFF141820,
        primaryArgb: 0xFF8BE9FD,
        accentArgb: 0xFFFF79C6,
        textArgb: 0xFFF1F5F9,
        textDimArgb: 0xFF94A3B8,
        terminalBgArgb: 0xFF090B0F,
        terminalFgArgb: 0xFFE2E8F0,
      );
      final legacyTokens = ThemeTokens(
        themeId: 'mascot-lavender',
        mode: ThemeModeValue.fixed,
        isDark: false,
        pureBlack: true,
        glassMode: GlassModeValue.auto,
        glassTier: GlassTierValue.light,
        navStyle: 'fixed',
        fontChoice: 'mono',
        surfaceOpacityPercent: 75,
        cornerRadiusDp: 20,
        textScaleMode: 'custom',
        textScalePercent: 120,
        backgroundArgb: 0xFFFFFFFF,
        surfaceArgb: 0xFFF6F4F8,
        surfaceRaisedArgb: 0xFFECE8F1,
        primaryArgb: 0xFF5B4B78,
        accentArgb: 0xFF7B689E,
        textArgb: 0xFF1A1720,
        textDimArgb: 0xFF5A5266,
        terminalBgArgb: 0xFFFBF9FD,
        terminalFgArgb: 0xFF1A1720,
        customAccentArgb: 0xFF61AFEF,
        customTextArgb: null,
        backgroundUri: 'content://com.orchestella.legacy/wall.png',
        backgroundFilePath: null,
        terminalScrimAlpha: 0x90,
        cursorBlink: false,
        customSlots: [slot1, null, null],
        ansiColors: OrchestellaThemeCatalog.defaultAnsi(isDark: false),
      );

      final encoded = legacyTokens.encode();
      final decoded = ThemeTokens.decode(encoded);
      expect(decoded, legacyTokens);

      final optical = OpticalThemeData.fromTokens(decoded);
      expect(optical.themeId, 'mascot-light');
      expect(optical.cornerRadius, 20.0);
      expect(optical.surfaceOpacityPercent, 75);
      expect(optical.terminalScrimAlpha, 0x90);
      expect(optical.fontFamily, 'monospace');
      expect(optical.hasWallpaper, isTrue);

      // Every single one of the 42 presets preserves corner options [8,12,16,20,24]
      // and opacity bounds [55..100] and 8 accent swatches.
      expect(ThemeStudioConstants.cornerOptions, const [8, 12, 16, 20, 24]);
      expect(ThemeStudioConstants.accentSwatches.length, 8);
      for (final preset in OrchestellaThemeCatalog.presets) {
        final t = OpticalThemeData.fromPreset(
          preset,
          pureBlack: preset.isDark,
          cornerRadiusDp: 12,
          surfaceOpacityPercent: 80,
        );
        expect(t.themeId, preset.id);
        expect(t.cornerRadius, 12.0);
        expect(t.surfaceOpacityPercent, 80);
        expect(t.ansiColors.length, 16);
      }
    });

    testWidgets(
      'SettingsScreen exposes all 5 ConfigCatalog functional domains and SettingsSubScreen preserves all 17 AppSettingsData keys',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final legacySettings = AppSettingsData(
          bootAutoStart: true,
          updateCheckEnabled: false,
          batteryPolicy: 'PERFORMANCE',
          terminalCursorBlink: false,
          terminalKeepScreenOn: true,
          terminalCanvasRenderer: false,
          terminalBellHaptic: false,
          terminalBellFlash: false,
          acceleratorLaneEnabled: true,
          stageTraceDiagnosticsEnabled: true,
          desktopClipboardSync: false,
          umlDisplayShmEnabled: false,
          sectionMotion: 'reduced',
          defaultMirror: 'USTC',
          dashboardCardOrder: const ['Metrics', 'Primary', 'Storage', 'Recent'],
          dashboardHiddenCards: const ['Recent'],
          flutterShellEnabled: true,
        );

        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            themeId: 'mascot-lavender',
            isDark: false,
            reduceMotion: true,
          ),
        )..appSettings = legacySettings;

        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        // Navigate to Config tab
        await tester.tap(workspaceTarget('dock_item_config'));
        await tester.pumpAndSettle();

        // Verify all 5 ConfigCatalog functional domains are reachable from SettingsScreen:
        // 1. Appearance (Theme Studio)
        expect(
          find.byKey(const ValueKey('settings_open_theme_studio_btn')),
          findsOneWidget,
        );
        // 2. Runtime / Engine / Compat / Logs
        expect(
          find.byKey(const ValueKey('settings_nav_system')),
          findsOneWidget,
        );
        expect(
          find.byKey(const ValueKey('settings_nav_guest_features')),
          findsOneWidget,
        );
        expect(
          find.byKey(const ValueKey('settings_nav_compat')),
          findsOneWidget,
        );
        // 3. Data / Backup
        expect(
          find.byKey(const ValueKey('settings_backup_export_btn')),
          findsOneWidget,
        );
        expect(
          find.byKey(const ValueKey('settings_backup_import_btn')),
          findsOneWidget,
        );
        expect(find.byKey(const ValueKey('settings_nav_logs')), findsOneWidget);
        // 4. About & Legacy fallback
        expect(
          find.byKey(const ValueKey('settings_nav_about')),
          findsOneWidget,
        );
        // 5. Connection (SSH & Port Forwarding) must also be reachable from SettingsScreen
        final connectionNav = find.byKey(
          const ValueKey('settings_nav_connections'),
        );
        await tester.ensureVisible(connectionNav);
        expect(connectionNav, findsOneWidget);

        // Open System Settings SubScreen and mutate one option; verify all 16 other
        // legacy keys (including dashboardCardOrder, flutterShellEnabled, etc.) are preserved!
        await tester.ensureVisible(
          find.byKey(const ValueKey('settings_nav_system')),
        );
        await tester.tap(find.byKey(const ValueKey('settings_nav_system')));
        await tester.pumpAndSettle();

        await tester.tap(find.byKey(const ValueKey('settings_mirror_TUNA')));
        await tester.pumpAndSettle();

        expect(bridge.appSettings.defaultMirror, 'TUNA');
        expect(bridge.appSettings.bootAutoStart, isTrue);
        expect(bridge.appSettings.updateCheckEnabled, isFalse);
        expect(bridge.appSettings.batteryPolicy, 'PERFORMANCE');
        expect(bridge.appSettings.terminalCursorBlink, isFalse);
        expect(bridge.appSettings.terminalKeepScreenOn, isTrue);
        expect(bridge.appSettings.terminalCanvasRenderer, isFalse);
        expect(bridge.appSettings.terminalBellHaptic, isFalse);
        expect(bridge.appSettings.terminalBellFlash, isFalse);
        expect(bridge.appSettings.acceleratorLaneEnabled, isTrue);
        expect(bridge.appSettings.stageTraceDiagnosticsEnabled, isTrue);
        expect(bridge.appSettings.desktopClipboardSync, isFalse);
        expect(bridge.appSettings.umlDisplayShmEnabled, isFalse);
        expect(bridge.appSettings.sectionMotion, 'reduced');
        expect(bridge.appSettings.dashboardCardOrder, const [
          'Metrics',
          'Primary',
          'Storage',
          'Recent',
        ]);
        expect(bridge.appSettings.dashboardHiddenCards, const ['Recent']);
        expect(bridge.appSettings.flutterShellEnabled, isTrue);

        // Toggle remaining switches via keys to prove full 18+ key parity
        await tester.ensureVisible(
          find.byKey(const ValueKey('settings_switch_bell_haptic')),
        );
        await tester.tap(
          find.byKey(const ValueKey('settings_switch_bell_haptic')),
        );
        await tester.pumpAndSettle();
        expect(bridge.appSettings.terminalBellHaptic, isTrue);
      },
    );
  });

  group('W05·08(b) WCAG 2.2 AA Contrast & Opaque Fallback Matrix', () {
    test('all 42 presets pass WCAG 2.2 AA across normal/pureBlack/wallpaper modes including UI borders & focus rings', () {
      for (final preset in OrchestellaThemeCatalog.presets) {
        final variants = <OpticalThemeData>[
          OpticalThemeData.fromPreset(preset),
          if (preset.isDark)
            OpticalThemeData.fromPreset(preset, pureBlack: true),
          OpticalThemeData.fromPreset(
            preset,
            backgroundUri: 'content://test/wallpaper.jpg',
            surfaceOpacityPercent: 75,
            terminalScrimAlpha: 0xB0,
          ),
        ];

        for (final theme in variants) {
          final tag =
              '${preset.id} (pureBlack=${theme.pureBlack}, wall=${theme.hasWallpaper})';
          expect(
            OpticalThemeData.contrastRatio(theme.text, theme.surface),
            greaterThanOrEqualTo(4.5),
            reason: '$tag: text on surface < 4.5',
          );
          expect(
            OpticalThemeData.contrastRatio(theme.textDim, theme.surface),
            greaterThanOrEqualTo(4.5),
            reason: '$tag: textDim on surface < 4.5',
          );
          expect(
            OpticalThemeData.contrastRatio(theme.textDim, theme.surfaceRaised),
            greaterThanOrEqualTo(3.0),
            reason:
                '$tag: textDim (switch inactive thumb) on surfaceRaised < 3.0',
          );
          expect(
            OpticalThemeData.contrastRatio(theme.statusError, theme.surface),
            greaterThanOrEqualTo(4.5),
            reason: '$tag: statusError on surface < 4.5',
          );
          expect(
            OpticalThemeData.contrastRatio(theme.onPrimary, theme.primary),
            greaterThanOrEqualTo(4.5),
            reason: '$tag: onPrimary on primary < 4.5',
          );
          expect(
            OpticalThemeData.contrastRatio(
              theme.focusRing,
              theme.surfaceFloating,
            ),
            greaterThanOrEqualTo(3.0),
            reason: '$tag: focusRing on surfaceFloating < 3.0',
          );
          expect(
            OpticalThemeData.contrastRatio(theme.focusRing, theme.surface),
            greaterThanOrEqualTo(3.0),
            reason: '$tag: focusRing on surface < 3.0',
          );
          expect(
            OpticalThemeData.contrastRatio(
              theme.toMaterialTheme().colorScheme.outline,
              theme.surface,
            ),
            greaterThanOrEqualTo(3.0),
            reason: '$tag: Material outline border on surface < 3.0',
          );
          expect(
            OpticalThemeData.contrastRatio(theme.terminalFg, theme.terminalBg),
            greaterThanOrEqualTo(4.5),
            reason: '$tag: terminalFg on terminalBg < 4.5',
          );
        }
      }
    });

    testWidgets(
      'OpticalSurfaceCard raises plate opacity when low opacity + low scrim fails WCAG 4.5:1',
      (tester) async {
        // Light theme at 55% opacity over low scrim (64/255) over worst-case black
        // wallpaper would drop textDim below 4.5:1 unless card boosts plate opacity.
        final lightTheme = OpticalThemeData.fromPreset(
          OrchestellaThemeCatalog.mascotLight,
          surfaceOpacityPercent: 55,
          terminalScrimAlpha: 64,
          backgroundUri: 'content://test/dark_wallpaper.png',
        );

        final effectiveFill = lightTheme.effectiveCardSurface(
          hasBackdropArtwork: true,
        );
        // Worst-case wallpaper composite under scrim
        final scrim = lightTheme.background.withValues(
          alpha: (lightTheme.terminalScrimAlpha / 255.0).clamp(0.32, 0.88),
        );
        final underPlate = Color.alphaBlend(scrim, Colors.black);
        final composite = Color.alphaBlend(effectiveFill, underPlate);

        expect(
          OpticalThemeData.contrastRatio(lightTheme.textDim, composite),
          greaterThanOrEqualTo(4.5),
          reason: 'Card plate must auto-increase opacity when translucency breaks WCAG 4.5:1',
        );
      },
    );

    testWidgets(
      'OpticalGlassPane enforces solid/high-opacity fallback when translucent glass fails WCAG AA contrast',
      (tester) async {
        // Construct a theme whose translucent glass blend over scrimmed backdrop
        // genuinely fails supportsTranslucentGlass (>= 4.5:1) so OpticalGlassPane
        // must unconditionally fall back to solid with contrast_fallback.
        final lowContrastGlassTokens = buildThemeTokens(
          themeId: 'mascot-light',
          isDark: false,
          surfaceOpacityPercent: 60,
          terminalScrimAlpha: 0x52,
        )..textDimArgb = 0xFF6F687B;
        // The higher 5.9:1 metadata target now repairs this formerly unsafe
        // ink. Exercise a real adverse backdrop rather than requiring the
        // better ink to regress to its old, low-contrast value.
        final repaired = OpticalThemeData.fromTokens(lowContrastGlassTokens);
        expect(repaired.supportsTranslucentGlass(glassAlpha: 0.80), isTrue);
        lowContrastGlassTokens.backgroundArgb = 0xFF404050;
        final optical = OpticalThemeData.fromTokens(lowContrastGlassTokens);
        expect(optical.supportsTranslucentGlass(glassAlpha: 0.80), isFalse);
        expect(optical.supportsTranslucentGlass(glassAlpha: 1.0), isTrue);
        OpticalGlassResolution? resolution;

        final controller = OrchestellaGlassHostController(
          requestedTier: OpticalGlassTier.light,
        );
        addTearDown(controller.dispose);

        await tester.pumpWidget(
          MaterialApp(
            home: OpticalTheme(
              data: optical,
              child: OrchestellaGlassHost(
                controller: controller,
                backdrop: const ColoredBox(color: Colors.black),
                overlay: Center(
                  child: OpticalGlassPane(
                    tierOverride: OpticalGlassTier.light,
                    onResolvedTier: (r) => resolution = r,
                    child: const Text('Dock Label'),
                  ),
                ),
              ),
            ),
          ),
        );
        await tester.pump();

        expect(resolution, isNotNull);
        expect(resolution!.effectiveTier, OpticalGlassTier.solid);
        expect(resolution!.fallbackReason, 'contrast_fallback');
      },
    );
  });
}
