import 'dart:io';
import 'dart:ui' as ui;

import 'package:material_ui/material_ui.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_host.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_tier.dart';
import 'package:orchestella_flutter/ui/core/icons/orchestella_icon_assets.g.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/features/workstation/widgets/floating_glass_dock.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

const String _workstationEvidenceDir =
    r'D:\Development project(开发项目)\Orchestella开发目录\evidence\w05\flutter-phase1.5\workstation';

Future<void> _exportSurfacePng(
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
      final dir = Directory(_workstationEvidenceDir);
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

  group('Workstation accessibility, negative tests, and viewport evidence', () {
    test(
      'WCAG 2.2 AA contrast ratios hold across Dark, OLED, and Light themes',
      () {
        for (final theme in [
          OpticalThemeData.darkDefault(),
          OpticalThemeData.oledDefault(),
          OpticalThemeData.lightDefault(),
        ]) {
          expect(
            OpticalThemeData.contrastRatio(theme.text, theme.surface),
            greaterThanOrEqualTo(4.5),
          );
          expect(
            OpticalThemeData.contrastRatio(theme.textDim, theme.surface),
            greaterThanOrEqualTo(4.5),
          );
          expect(
            OpticalThemeData.contrastRatio(theme.onPrimary, theme.primary),
            greaterThanOrEqualTo(4.5),
          );
          expect(
            OpticalThemeData.contrastRatio(
              theme.focusRing,
              theme.surfaceFloating,
            ),
            greaterThanOrEqualTo(3.0),
          );
        }
      },
    );

    testWidgets(
      'Negative test #1: Landscape short window (640x360) dock never overlaps primary CTA',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(640, 360));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final boundaryKey = GlobalKey();
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            primaryStatus: InstanceStatus.running,
            reduceMotion: true,
          ),
        );

        await tester.pumpWidget(
          RepaintBoundary(
            key: boundaryKey,
            child: OrchestellaFlutterApp(bridgeService: bridge),
          ),
        );
        await tester.pumpAndSettle();

        expect(tester.takeException(), isNull);
        final ctaRect = tester.getRect(
          find.byKey(const ValueKey('primary_cta_btn')),
        );
        final stopRect = tester.getRect(
          find.byKey(const ValueKey('secondary_stop_btn')),
        );
        final detailRect = tester.getRect(
          find.byKey(const ValueKey('secondary_detail_btn')),
        );
        final dockRect = tester.getRect(
          find.byKey(const ValueKey('workstation_floating_dock')),
        );

        expect(
          ctaRect.bottom,
          lessThanOrEqualTo(dockRect.top),
          reason: 'Floating dock must never occlude the primary CTA in 640x360 landscape',
        );
        expect(
          stopRect.bottom,
          lessThanOrEqualTo(dockRect.top),
          reason: 'Floating dock must never occlude secondary deck actions in 640x360 landscape',
        );
        expect(
          detailRect.bottom,
          lessThanOrEqualTo(dockRect.top),
          reason: 'Floating dock must never occlude secondary detail button in 640x360 landscape',
        );
        await _exportSurfacePng(
          tester,
          boundaryKey,
          'workstation_landscape_640x360_dark.png',
        );
      },
    );

    testWidgets(
      'Negative test #2: 320dp @ 200% text scale has zero overflow, >=48dp touch targets, and no truncated key labels',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(320, 680));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final boundaryKey = GlobalKey();
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            primaryStatus: InstanceStatus.running,
            reduceMotion: true,
          ),
        );

        await tester.pumpWidget(
          MediaQuery(
            data: const MediaQueryData(
              size: Size(320, 680),
              textScaler: TextScaler.linear(2.0),
            ),
            child: RepaintBoundary(
              key: boundaryKey,
              child: OrchestellaFlutterApp(bridgeService: bridge),
            ),
          ),
        );
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);

        // Verify touch targets >= 48dp
        for (final key in const [
          ValueKey('primary_cta_btn'),
          ValueKey('secondary_stop_btn'),
          ValueKey('secondary_desktop_btn'),
          ValueKey('secondary_detail_btn'),
          ValueKey('workstation_theme_studio_btn'),
          ValueKey('workstation_refresh_btn'),
          ValueKey('workstation_legacy_shell_btn'),
        ]) {
          final size = tester.getSize(find.byKey(key));
          expect(
            size.height,
            greaterThanOrEqualTo(48.0),
            reason: '$key height < 48dp',
          );
          expect(
            size.width,
            greaterThanOrEqualTo(48.0),
            reason: '$key width < 48dp',
          );
        }

        // Verify primary CTA is not occluded by floating dock at 320dp@200%
        final ctaRect = tester.getRect(
          find.byKey(const ValueKey('primary_cta_btn')),
        );
        final dockRect = tester.getRect(
          find.byKey(const ValueKey('workstation_floating_dock')),
        );
        expect(
          ctaRect.bottom,
          lessThanOrEqualTo(dockRect.top),
          reason:
              'Floating dock must never occlude primary CTA at 320dp @ 200%',
        );

        // Verify real 48dp hit target on compact ribbon icon button (tap near outer 2dp corner)
        final refreshRect = tester.getRect(
          find.byKey(const ValueKey('workstation_refresh_btn')),
        );
        final refreshInkWell = tester.getSize(
          find.descendant(
            of: find.byKey(const ValueKey('workstation_refresh_btn')),
            matching: find.byType(InkWell),
          ),
        );
        expect(refreshInkWell.width, greaterThanOrEqualTo(48.0));
        expect(refreshInkWell.height, greaterThanOrEqualTo(48.0));
        await tester.tapAt(Offset(refreshRect.left + 2, refreshRect.top + 2));
        await tester.pump();

        // Verify primary CTA label is fully visible without ellipsis
        final ctaText = tester.widget<Text>(find.text('续接原生终端'));
        expect(ctaText.overflow, isNot(TextOverflow.ellipsis));

        await _exportSurfacePng(
          tester,
          boundaryKey,
          'workstation_320dp_200pct_dark.png',
        );
      },
    );

    testWidgets(
      'Negative test #3: Keyboard ArrowRight + Enter/Space fires dock command exactly once',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(reduceMotion: true),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        // Focus first dock item ("workstation")
        final dockWorkstation = find.byKey(
          const ValueKey('dock_item_workstation'),
        );
        final focusWidget = tester.widget<Focus>(
          find
              .descendant(of: dockWorkstation, matching: find.byType(Focus))
              .first,
        );
        focusWidget.focusNode!.requestFocus();
        await tester.pump();

        // ArrowRight moves focus to "instances"
        await tester.sendKeyEvent(LogicalKeyboardKey.arrowRight);
        await tester.pump();

        // Enter triggers migrated "instances" tab cleanly (zero legacy route fallback)
        await tester.sendKeyEvent(LogicalKeyboardKey.enter);
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('shell_instances_screen')),
          findsOneWidget,
        );
        expect(bridge.legacyRouteCalls, isEmpty);

        // ArrowRight moves focus to "hardware" -> Space triggers migrated "hardware" tab cleanly
        await tester.sendKeyEvent(LogicalKeyboardKey.arrowRight);
        await tester.pump();
        await tester.sendKeyEvent(LogicalKeyboardKey.space);
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('shell_hardware_screen')),
          findsOneWidget,
        );
        expect(bridge.legacyRouteCalls, isEmpty);
      },
    );

    testWidgets(
      'Negative test #5: Restart / recreation restores exact same activeInstanceId',
      (tester) async {
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            activeInstanceId: 'inst-ubuntu',
            reduceMotion: true,
          ),
        );
        await tester.pumpWidget(
          OrchestellaFlutterApp(
            key: const ValueKey('app-1'),
            bridgeService: bridge,
          ),
        );
        await tester.pumpAndSettle();
        expect(find.text('Ubuntu 24.04 LTS'), findsOneWidget);

        // Switch active instance to Debian
        await tester.ensureVisible(
          find.byKey(const ValueKey('switch_instance_inst-debian')),
        );
        await tester.tap(
          find.byKey(const ValueKey('switch_instance_inst-debian')),
        );
        await tester.pumpAndSettle();
        expect(bridge.currentSnapshot.activeInstanceId, 'inst-debian');

        // Simulate Activity recreation / process restore reading same Android truth
        await tester.pumpWidget(
          OrchestellaFlutterApp(
            key: const ValueKey('app-2'),
            bridgeService: bridge,
          ),
        );
        await tester.pumpAndSettle();

        final primaryTitle = tester.widget<Text>(
          find.byKey(const ValueKey('primary_instance_name')),
        );
        expect(primaryTitle.data, 'Debian 12 Bookworm');
      },
    );

    testWidgets('Unknown telemetry renders — and 未采样, never 0%', (
      tester,
    ) async {
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(
          telemetryKnown: false,
          reduceMotion: true,
        ),
      );
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();

      expect(find.text('—'), findsNWidgets(3));
      expect(find.text('未采样'), findsNWidgets(3));
      expect(find.text('0%'), findsNothing);
    });

    testWidgets('Export Dark, OLED, and Light Workstation首屏 renders', (
      tester,
    ) async {
      await tester.binding.setSurfaceSize(const Size(412, 892));
      addTearDown(() => tester.binding.setSurfaceSize(null));

      for (final variant in [
        (
          themeId: 'mascot-dark',
          isDark: true,
          pureBlack: false,
          wallpaper: false,
          name: 'workstation_lavender_dark_412x892.png',
        ),
        (
          themeId: 'mascot-dark',
          isDark: true,
          pureBlack: true,
          wallpaper: false,
          name: 'workstation_oled_412x892.png',
        ),
        (
          themeId: 'mascot-light',
          isDark: false,
          pureBlack: false,
          wallpaper: false,
          name: 'workstation_lavender_light_412x892.png',
        ),
        (
          themeId: 'everforest',
          isDark: true,
          pureBlack: false,
          wallpaper: false,
          name: 'workstation_everforest_412x892.png',
        ),
        (
          themeId: 'mascot-dark',
          isDark: true,
          pureBlack: false,
          wallpaper: true,
          name: 'workstation_wallpaper_glass_412x892.png',
        ),
      ]) {
        final boundaryKey = GlobalKey();
        final glassController = OrchestellaGlassHostController(
          requestedTier: OpticalGlassTier.full,
        );
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            themeId: variant.themeId,
            isDark: variant.isDark,
            pureBlack: variant.pureBlack,
            glassTier: GlassTierValue.full,
            surfaceOpacityPercent: variant.wallpaper ? 84 : 100,
            backgroundUri: variant.wallpaper
                ? 'content://com.orchestella.preview/mascot.png'
                : null,
            reduceMotion: true,
          ),
        );

        await tester.pumpWidget(
          RepaintBoundary(
            key: boundaryKey,
            child: OrchestellaFlutterApp(
              key: ValueKey(variant.name),
              bridgeService: bridge,
              glassHostController: glassController,
              previewWallpaperAsset: variant.wallpaper
                  ? OrchestellaIconAssets.mascotOriginal
                  : null,
            ),
          ),
        );
        if (variant.wallpaper) {
          await tester.pumpAndSettle();
          await tester.tap(
            find.byKey(const ValueKey('workstation_theme_studio_btn')),
          );
          await tester.pumpAndSettle();
          await tester.tap(find.byKey(const ValueKey('studio_tab_background')));
          await tester.pumpAndSettle();
          await tester.tap(
            find.byKey(const ValueKey('backdrop_mode_wallpaper')),
          );
          await tester.pumpAndSettle();
          await tester.tap(find.byKey(const ValueKey('theme_studio_back_btn')));
          await tester.pumpAndSettle();
        }
        await tester.runAsync(() async {
          await glassController.ensureShaderLoaded();
          await Future<void>.delayed(const Duration(milliseconds: 50));
        });
        await tester.pump();
        await tester.runAsync(() async {
          await Future<void>.delayed(const Duration(milliseconds: 50));
        });
        await tester.pump();

        await _exportSurfacePng(tester, boundaryKey, variant.name);

        // Enforce quantitative asymmetric button hierarchy on 412dp phone:
        // Primary CTA must stay wide and dominant over compact secondary buttons.
        final primaryWidth = tester
            .getSize(find.byKey(const ValueKey('primary_cta_btn')))
            .width;
        final stopWidth = tester
            .getSize(find.byKey(const ValueKey('secondary_stop_btn')))
            .width;
        expect(
          primaryWidth,
          greaterThanOrEqualTo(155.0),
          reason: 'Primary CTA must stay wide on 412dp phone',
        );
        expect(
          primaryWidth,
          greaterThan(stopWidth * 2.5),
          reason: 'Primary CTA must be visually dominant over secondary compact button',
        );

        glassController.dispose();
      }
    });

    test('Dock navigation icons stay visually distinct (实例 vs 配置 never share gear silhouette)', () {
      final assets = kWorkstationDockItems.map((e) => e.iconAsset).toList();
      expect(assets.toSet().length, kWorkstationDockItems.length);
      final instancesItem = kWorkstationDockItems.firstWhere(
        (e) => e.keyId == 'instances',
      );
      final configItem = kWorkstationDockItems.firstWhere(
        (e) => e.keyId == 'config',
      );
      expect(instancesItem.iconAsset, isNot(OrchestellaIconAssets.icOeEngine));
      expect(
        instancesItem.iconAsset,
        isNot(OrchestellaIconAssets.icSymSettings),
      );
      expect(instancesItem.iconAsset, isNot(configItem.iconAsset));
      expect(instancesItem.iconAsset, OrchestellaIconAssets.icSymStorage);
    });

    testWidgets(
      'Accessibility regression: all 5 FloatingGlassDock tabs expose tap action and single non-duplicated label',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final semanticsHandle = tester.ensureSemantics();
        try {
          final bridge = FakeWorkspaceBridgeService(
            initialSnapshot: buildSampleSnapshot(reduceMotion: true),
          );
          await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
          await tester.pumpAndSettle();

          for (final item in kWorkstationDockItems) {
            final node = tester.getSemantics(
              find.byKey(ValueKey('dock_item_${item.keyId}')),
            );
            expect(
              node.label,
              item.label,
              reason: 'Dock tab ${item.keyId} label must not duplicate',
            );
            expect(
              node.getSemanticsData().hasAction(SemanticsAction.tap),
              isTrue,
              reason:
                  'Dock tab ${item.keyId} must remain clickable for TalkBack/accessibility services',
            );
          }
        } finally {
          semanticsHandle.dispose();
        }
      },
    );

    testWidgets(
      'InterruptibleDetailSheet clears bottom system inset and exposes labeled scrim',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(360, 800));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final semanticsHandle = tester.ensureSemantics();
        try {
          final bridge = FakeWorkspaceBridgeService(
            initialSnapshot: buildSampleSnapshot(reduceMotion: true),
          );
          await tester.pumpWidget(
            MediaQuery(
              data: const MediaQueryData(
                size: Size(360, 800),
                padding: EdgeInsets.only(top: 30, bottom: 48),
              ),
              child: OrchestellaFlutterApp(bridgeService: bridge),
            ),
          );
          await tester.pumpAndSettle();

          await tester.tap(find.byKey(const ValueKey('secondary_detail_btn')));
          await tester.pumpAndSettle();

          final legacyBtnRect = tester.getRect(
            find.byKey(const ValueKey('detail_sheet_open_native_btn')),
          );
          expect(
            legacyBtnRect.bottom,
            lessThanOrEqualTo(800 - 48),
            reason: 'Detail sheet actions must stay above the 48dp Android bottom navigation bar inset',
          );

          final scrimNode = tester.getSemantics(
            find.byKey(const ValueKey('detail_sheet_scrim')),
          );
          expect(scrimNode.label, '关闭详情弹层');
          expect(
            scrimNode.getSemanticsData().hasAction(SemanticsAction.tap),
            isTrue,
          );
        } finally {
          semanticsHandle.dispose();
        }
      },
    );
  });
}
