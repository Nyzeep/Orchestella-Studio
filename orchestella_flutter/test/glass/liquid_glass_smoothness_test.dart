import 'dart:math' as math;

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/backdrop/workbench_backdrop.dart';
import 'package:orchestella_flutter/ui/core/glass/dock_optics.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_host.dart';
import 'package:orchestella_flutter/ui/core/icons/orchestella_icon_assets.g.dart';
import 'package:orchestella_flutter/ui/core/icons/orchestella_icons.dart';
import 'package:orchestella_flutter/ui/core/motion/optical_breathing_rim.dart';
import 'package:orchestella_flutter/ui/core/surfaces/optical_dial.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/core/theme/theme_catalog.dart';
import 'package:orchestella_flutter/ui/features/workstation/widgets/primary_instance_deck.dart';
import 'package:orchestella_flutter/ui/features/workstation/widgets/resource_activity.dart';
import 'package:orchestella_flutter/ui/features/workstation/widgets/workstation_status_ribbon.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';
import '../helpers/workspace_finder.dart';

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  group('Liquid Glass capture batching & smoothness regressions', () {
    testWidgets(
      'Workstation collapses content-plane glass to level 0 without redundant control captures',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 1200));
        addTearDown(() => tester.binding.setSurfaceSize(null));
        final controller = OrchestellaGlassHostController();
        addTearDown(controller.dispose);
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            primaryStatus: InstanceStatus.stopped,
            reduceMotion: false,
          ),
        );
        await tester.pumpWidget(
          OrchestellaFlutterApp(
            bridgeService: bridge,
            glassHostController: controller,
          ),
        );
        await tester.pumpAndSettle();

        final capture = prism.LiquidGlassHost.debugLastCapture!;
        expect(capture.panes, isNotEmpty);

        // Content panes must not cascade across levels 0 -> 1 -> 2 -> 3.
        // Only the floating dock may sit at level 1 over scrolled content.
        final maxLevel = capture.panes.map((p) => p.level).reduce(math.max);
        expect(maxLevel, lessThanOrEqualTo(1));
        expect(capture.snapshots, lessThanOrEqualTo(2));

        // Toolbar glass buttons stay on the shared blurred band (haze == 0, blur > 0).
        final ribbonGlass = tester.widgetList<prism.LiquidGlass>(
          find.descendant(
            of: find.byType(WorkstationStatusRibbon),
            matching: find.byType(prism.LiquidGlass),
          ),
        );
        expect(ribbonGlass, hasLength(3));
        for (final pane in ribbonGlass) {
          expect(pane.style.haze, 0);
          expect(pane.style.blur, greaterThan(0));
          expect(pane.style.dispersion, 0);
        }

        // Compact dials and 8dp progress bars must not allocate LiquidGlass captures.
        expect(
          find.descendant(
            of: find.byType(OpticalDial),
            matching: find.byType(prism.LiquidGlass),
          ),
          findsNothing,
        );
        expect(
          find.descendant(
            of: find.byType(OpticalMeter),
            matching: find.byType(prism.LiquidGlass),
          ),
          findsNothing,
        );
        expect(tester.takeException(), isNull);
      },
    );

    testWidgets(
      'lifted segmented lens still elevates above its rail inside Workstation LiquidGlassGroup',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 1400));
        addTearDown(() => tester.binding.setSurfaceSize(null));
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            primaryStatus: InstanceStatus.stopped,
            reduceMotion: false,
          ),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        final tabs = workspaceTarget('resource_kind_tabs');
        await tester.ensureVisible(tabs);
        await tester.pumpAndSettle();

        Rect painted(Finder finder) {
          final box = tester.renderObject<RenderBox>(finder);
          return Rect.fromPoints(
            box.localToGlobal(Offset.zero),
            box.localToGlobal(box.size.bottomRight(Offset.zero)),
          );
        }

        final railFinder = find.descendant(
          of: tabs,
          matching: find.byKey(const ValueKey('dock_control_pill')),
        );
        final finger = await tester.startGesture(
          painted(railFinder).centerLeft + const Offset(16, 0),
        );
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 260));

        final lensFinder = find.descendant(
          of: tabs,
          matching: find.byKey(const ValueKey('dock_control_lens')),
        );
        expect(lensFinder, findsOneWidget);
        final railRect = painted(railFinder);
        final lensRect = painted(lensFinder);

        final capture = prism.LiquidGlassHost.debugLastCapture!;
        // ElasticPress scales the active strip in paint, so match by center
        // proximity and distinguish the wider rail from its narrower lifted lens.
        final overlapping = capture.panes
            .where((p) => p.pane.overlaps(railRect))
            .toList();
        final railPane = overlapping.firstWhere(
          (p) => (p.pane.center - railRect.center).distance < 4,
          orElse: () => throw StateError(
            'rail $railRect not in ${capture.panes.map((p) => (p.pane, p.level)).toList()}',
          ),
        );
        final lensPane = overlapping.firstWhere(
          (p) =>
              p != railPane &&
              p.pane.width < railPane.pane.width &&
              (p.pane.center - lensRect.center).distance < 12,
          orElse: () => throw StateError(
            'lens $lensRect not in ${capture.panes.map((p) => (p.pane, p.level)).toList()}',
          ),
        );
        expect(railPane.level, 0);
        expect(lensPane.level, greaterThan(railPane.level));

        await finger.cancel();
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
      },
    );

    testWidgets(
      'Theme Studio Material tab shares level 0 across controls while preview dock lens still elevates',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 915));
        addTearDown(() => tester.binding.setSurfaceSize(null));
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            primaryStatus: InstanceStatus.stopped,
            reduceMotion: false,
          ),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        await tester.tap(workspaceTarget('workstation_theme_studio_btn'));
        await tester.pumpAndSettle();
        await tester.tap(workspaceTarget('studio_tab_material'));
        await tester.pumpAndSettle();

        final capture = prism.LiquidGlassHost.debugLastCapture!;
        final maxLevel = capture.panes.map((p) => p.level).reduce(math.max);
        expect(maxLevel, lessThanOrEqualTo(1));

        // Verify _PreviewDock's lifted lens still elevates above its resting rail.
        final previewDock = workspaceTarget('floating_glass_dock_pane');
        await tester.ensureVisible(previewDock);
        await tester.pumpAndSettle();
        final slot = tester.getCenter(workspaceTarget('dock_item_workstation'));
        final drag = await tester.startGesture(slot);
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 220));
        final liftedLens = find.descendant(
          of: previewDock,
          matching: find.byWidgetPredicate(
            (w) => w is prism.LiquidGlass && w.style.refraction < 0,
          ),
        );
        expect(liftedLens, findsOneWidget);
        Rect painted(Finder finder) {
          final box = tester.renderObject<RenderBox>(finder);
          return Rect.fromPoints(
            box.localToGlobal(Offset.zero),
            box.localToGlobal(box.size.bottomRight(Offset.zero)),
          );
        }

        final lensRect = painted(liftedLens);
        final dragCapture = prism.LiquidGlassHost.debugLastCapture!;
        final lensEntry = dragCapture.panes.firstWhere(
          (p) =>
              p.pane.overlaps(lensRect) &&
              (p.pane.center - lensRect.center).distance < 12 &&
              (p.pane.width - lensRect.width).abs() < 12,
          orElse: () => throw StateError(
            'preview lens $lensRect not in ${dragCapture.panes.map((p) => (p.pane, p.level)).toList()}',
          ),
        );
        expect(lensEntry.level, greaterThan(0));

        await drag.cancel();
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
      },
    );

    testWidgets(
      'OpticalBreathingRim quantizes idle repaints far below 120Hz while keeping isAnimating true',
      (tester) async {
        var buildCount = 0;
        await tester.pumpWidget(
          MaterialApp(
            home: Scaffold(
              body: OpticalBreathingRim(
                key: const ValueKey('throttled_rim'),
                isRunning: true,
                accentColor: Colors.tealAccent,
                staticBorderColor: Colors.grey,
                borderRadius: 18,
                child: Builder(
                  builder: (_) {
                    buildCount++;
                    return const SizedBox(width: 120, height: 36);
                  },
                ),
              ),
            ),
          ),
        );
        final state = tester.state<OpticalBreathingRimState>(
          find.byKey(const ValueKey('throttled_rim')),
        );
        expect(state.isAnimating, isTrue);
        final initialBuilds = buildCount;

        // Pump 120 frames at ~120Hz (8ms each = 960ms).
        for (var i = 0; i < 120; i++) {
          await tester.pump(const Duration(milliseconds: 8));
        }
        expect(state.isAnimating, isTrue);
        expect(buildCount, initialBuilds);
        // Should repaint smoothly (> 5 steps) without waking the compositor every 8ms (< 40 steps).
        expect(state.debugPaintNotificationCount, greaterThan(5));
        expect(state.debugPaintNotificationCount, lessThan(40));
      },
    );

    test(
      'OpticalThemeData contrast caches and OrchestellaGlyphs SVG cache stay deterministic and WCAG-compliant',
      () {
        for (final preset in [
          OrchestellaThemeCatalog.mascotDark,
          OrchestellaThemeCatalog.mascotLight,
        ]) {
          final theme = OpticalThemeData.fromPreset(preset);
          expect(
            theme.effectiveCardSurface(hasBackdropArtwork: false),
            theme.effectiveCardSurface(hasBackdropArtwork: false),
          );
          expect(
            theme.effectiveCardSurface(hasBackdropArtwork: true),
            theme.effectiveCardSurface(hasBackdropArtwork: true),
          );
          expect(
            theme.supportsTranslucentGlass(glassAlpha: 0.47),
            theme.supportsTranslucentGlass(glassAlpha: 0.47),
          );
          final inkA = theme.cardInk(
            theme.textDim,
            plain: false,
            art: false,
            hero: true,
            plates: true,
            frosted: false,
          );
          final inkB = theme.cardInk(
            theme.textDim,
            plain: false,
            art: false,
            hero: true,
            plates: true,
            frosted: false,
          );
          expect(inkA, inkB);
          expect(
            OpticalThemeData.contrastRatio(inkA, theme.surface),
            greaterThanOrEqualTo(4.5),
          );
          expect(
            OpticalThemeData.contrastRatio(
              theme.primaryOnSurface,
              theme.surface,
            ),
            greaterThanOrEqualTo(4.5),
          );
          expect(
            OpticalThemeData.contrastRatio(
              theme.primaryOnContainer,
              theme.primaryContainer,
            ),
            greaterThanOrEqualTo(4.5),
          );
        }

        final svg1 = OrchestellaGlyphs.svgFor(
          OrchestellaIconAssets.icOePalette,
          size: 18,
        );
        final svg2 = OrchestellaGlyphs.svgFor(
          OrchestellaIconAssets.icOePalette,
          size: 16,
        );
        final svgLarge = OrchestellaGlyphs.svgFor(
          OrchestellaIconAssets.icOePalette,
          size: 24,
        );
        expect(svg1, isNotNull);
        expect(identical(svg1, svg2), isTrue);
        expect(svg1, isNot(svgLarge));
      },
    );

    testWidgets(
      'scrolling PrimaryInstanceDeck offscreen pauses breathing rim without rebuilding the deck',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(360, 360));
        addTearDown(() => tester.binding.setSurfaceSize(null));
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            primaryStatus: InstanceStatus.running,
            reduceMotion: false,
          ),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 50));

        final deckBefore = tester.widget<PrimaryInstanceDeck>(
          find.byType(PrimaryInstanceDeck),
        );
        final rim = tester.state<OpticalBreathingRimState>(
          find.byKey(const ValueKey('primary_breathing_rim')),
        );
        expect(rim.isAnimating, isTrue);

        await tester.drag(
          find.byKey(const ValueKey('workstation_scroll_view')),
          const Offset(0, -600),
        );
        await tester.pump();
        await tester.pump();
        expect(rim.isAnimating, isFalse);
        expect(
          tester.widget<PrimaryInstanceDeck>(find.byType(PrimaryInstanceDeck)),
          same(deckBefore),
        );
      },
    );

    testWidgets(
      'high-refresh controller starts in standard quality while keeping full Liquid Glass enabled',
      (tester) async {
        final controller = OrchestellaGlassHostController(
          frameBudgetMs: 1000 / 120,
          initialPreferStandard: true,
        );
        addTearDown(controller.dispose);
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            primaryStatus: InstanceStatus.stopped,
            reduceMotion: false,
          ),
        );
        await tester.pumpWidget(
          OrchestellaFlutterApp(
            bridgeService: bridge,
            glassHostController: controller,
          ),
        );
        await tester.pumpAndSettle();

        final hostElement = tester.element(find.byType(prism.LiquidGlassHost));
        expect(
          tester.widget<prism.LiquidGlassHost>(find.byType(prism.LiquidGlassHost)).enabled,
          isTrue,
        );
        expect(prism.LiquidGlassScope.of(hostElement), isTrue);
        expect(
          prism.LiquidGlassScope.qualityOf(hostElement),
          prism.LiquidGlassQuality.standard,
        );
        controller.resetFrameBudgetDowngrade();
        expect(controller.preferStandard, isTrue);
      },
    );

    testWidgets(
      'StorageDistribution shares Workstation content-plane LiquidGlassGroup with zero blurred shadows',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 1200));
        addTearDown(() => tester.binding.setSurfaceSize(null));
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            primaryStatus: InstanceStatus.stopped,
            reduceMotion: false,
          ),
        );
        await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
        await tester.pumpAndSettle();

        final storage = find.byKey(const ValueKey('host_storage_distribution'));
        expect(storage, findsNothing);
        await tester.tap(find.byKey(const ValueKey('telemetry_storage_slot')));
        await tester.pumpAndSettle();
        expect(storage, findsOneWidget);
        final groups = tester
            .widgetList<prism.LiquidGlassGroup>(
              find.descendant(
                of: storage,
                matching: find.byType(prism.LiquidGlassGroup),
              ),
            )
            .toList();
        expect(groups, hasLength(1));
        expect(
          groups.single.shared,
          same(OrchestellaGlassHost.contentPlaneGlassGroup),
        );

        final panes = tester
            .widgetList<prism.LiquidGlass>(
              find.descendant(
                of: storage,
                matching: find.byType(prism.LiquidGlass),
              ),
            )
            .toList();
        expect(panes, hasLength(2));
        for (final pane in panes) {
          expect(pane.shadows, isEmpty);
        }
        expect(tester.takeException(), isNull);
      },
    );

    testWidgets(
      'DockOptics.of memoizes identical inputs and invalidates on theme or enabled changes',
      (tester) async {
        late DockOptics first;
        late DockOptics second;
        late DockOptics disabled;
        late DockOptics light;
        late DockOptics altSurfaceBright;
        late DockOptics plainBase;
        late DockOptics plainAltOnPrimary;
        late DockOptics plainAltBubbleInk;

        Widget wrap(
          OpticalThemeData theme,
          ValueChanged<BuildContext> probe, {
          prism.ColorScheme? schemeOverride,
          bool plainSurfaces = false,
        }) => MaterialApp(
          home: prism.Theme(
            data: schemeOverride == null
                ? theme.prismTheme
                : prism.ThemeData(
                    scaffoldBackgroundColor:
                        theme.prismTheme.scaffoldBackgroundColor,
                    fontFamily: theme.prismTheme.fontFamily,
                    colorScheme: schemeOverride,
                  ),
            child: OpticalTheme(
              data: theme,
              preferPlainSurfaces: plainSurfaces,
              child: prism.LiquidGlassScope(
                enabled: true,
                child: Builder(
                  builder: (context) {
                    probe(context);
                    return const SizedBox.shrink();
                  },
                ),
              ),
            ),
          ),
        );

        await tester.pumpWidget(
          wrap(OpticalThemeData.darkDefault(), (ctx) {
            first = DockOptics.of(ctx, enabled: true);
            second = DockOptics.of(ctx, enabled: true);
            disabled = DockOptics.of(ctx, enabled: false);
          }),
        );
        expect(identical(first, second), isTrue);
        expect(identical(first, disabled), isFalse);

        final lightTheme = OpticalThemeData.lightDefault();
        await tester.pumpWidget(
          wrap(lightTheme, (ctx) {
            light = DockOptics.of(ctx, enabled: true);
          }),
        );
        expect(identical(first, light), isFalse);

        await tester.pumpWidget(
          wrap(
            lightTheme,
            (ctx) {
              altSurfaceBright = DockOptics.of(ctx, enabled: true);
            },
            schemeOverride: lightTheme.prismTheme.colorScheme.copyWith(
              surfaceBright: const Color(0xFFE0E5FF),
            ),
          ),
        );
        expect(identical(light, altSurfaceBright), isFalse);

        await tester.pumpWidget(
          wrap(lightTheme, (ctx) {
            plainBase = DockOptics.of(ctx, enabled: true);
          }, plainSurfaces: true),
        );
        await tester.pumpWidget(
          wrap(
            lightTheme,
            (ctx) {
              plainAltOnPrimary = DockOptics.of(ctx, enabled: true);
            },
            plainSurfaces: true,
            schemeOverride: lightTheme.prismTheme.colorScheme.copyWith(
              onPrimary: const Color(0xFF102030),
            ),
          ),
        );
        expect(identical(plainBase, plainAltOnPrimary), isFalse);
        expect(plainAltOnPrimary.selectedInk, const Color(0xFF102030));

        final altTextTheme = OpticalThemeData(
          themeId: lightTheme.themeId,
          isDark: lightTheme.isDark,
          pureBlack: lightTheme.pureBlack,
          background: lightTheme.background,
          surface: lightTheme.surface,
          surfaceLow: lightTheme.surfaceLow,
          surfaceRaised: lightTheme.surfaceRaised,
          surfaceFloating: lightTheme.surfaceFloating,
          primary: lightTheme.primary,
          primaryContainer: lightTheme.primaryContainer,
          onPrimary: lightTheme.onPrimary,
          accent: lightTheme.accent,
          telemetryGlowSeed: lightTheme.telemetryGlowSeed,
          text: const Color(0xFF0A4A2E),
          textDim: lightTheme.textDim,
          divider: lightTheme.divider,
          rimHighlight: lightTheme.rimHighlight,
          rimBorder: lightTheme.rimBorder,
          focusRing: lightTheme.focusRing,
          statusRunning: lightTheme.statusRunning,
          statusBusy: lightTheme.statusBusy,
          statusIdle: lightTheme.statusIdle,
          statusError: lightTheme.statusError,
          terminalBg: lightTheme.terminalBg,
          terminalFg: lightTheme.terminalFg,
          ansiColors: lightTheme.ansiColors,
          cornerRadius: lightTheme.cornerRadius,
          cardCornerRadius: lightTheme.cardCornerRadius,
          surfaceOpacityPercent: lightTheme.surfaceOpacityPercent,
          terminalScrimAlpha: lightTheme.terminalScrimAlpha,
          backgroundUri: lightTheme.backgroundUri,
          backgroundFilePath: lightTheme.backgroundFilePath,
          fontFamily: lightTheme.fontFamily,
        );
        await tester.pumpWidget(
          wrap(
            altTextTheme,
            (ctx) {
              plainAltBubbleInk = DockOptics.of(ctx, enabled: true);
            },
            plainSurfaces: true,
            schemeOverride: lightTheme.prismTheme.colorScheme,
          ),
        );
        expect(identical(plainBase, plainAltBubbleInk), isFalse);
        expect(plainAltBubbleInk.outsideInk, altTextTheme.bubbleInk);
      },
    );

    testWidgets(
      'ResourceActivity batched dot-matrix and sparkline render cleanly across capacity and timeline modes',
      (tester) async {
        final theme = OpticalThemeData.darkDefault();
        TelemetrySnapshot snap(int usedMb, int totalMb, int ts) =>
            TelemetrySnapshot(
              cpuKnown: true,
              cpuHostCores: 8,
              cpuAllocatedCores: 4,
              ramKnown: true,
              ramUsedBytes: usedMb * 1024 * 1024,
              ramTotalBytes: totalMb * 1024 * 1024,
              storageKnown: true,
              storageUsedBytes: usedMb * 1024 * 1024,
              storageTotalBytes: totalMb * 1024 * 1024,
              sampledAtEpochMs: ts,
            );

        for (final used in [0, 512, 1024]) {
          final current = snap(used, 1024, 3000);
          final history = <TelemetrySnapshot?>[
            null,
            snap(256, 1024, 3000),
            snap(used, 1024, 6000),
          ];
          await tester.pumpWidget(
            MaterialApp(
              home: prism.Theme(
                data: theme.prismTheme,
                child: OpticalTheme(
                  data: theme,
                  child: Scaffold(
                    body: SingleChildScrollView(
                      child: ResourceActivity(
                        current: current,
                        history: history,
                      ),
                    ),
                  ),
                ),
              ),
            ),
          );
          await tester.pumpAndSettle();
          expect(find.byKey(const ValueKey('resource_bars')), findsOneWidget);
          expect(find.byKey(const ValueKey('resource_matrix')), findsOneWidget);
        }

        await tester.tap(find.text('历史'));
        await tester.pumpAndSettle();
        expect(find.byKey(const ValueKey('resource_matrix')), findsOneWidget);
        expect(tester.takeException(), isNull);
      },
    );

    testWidgets(
      'OpticalWorkbenchBackdrop bounds wallpaper decoding along viewport primary axis for BoxFit.cover',
      (tester) async {
        final theme = OpticalThemeData.darkDefault();
        Widget buildBackdrop(Size size, double dpr) => MediaQuery(
          data: MediaQueryData(size: size, devicePixelRatio: dpr),
          child: Directionality(
            textDirection: TextDirection.ltr,
            child: OpticalTheme(
              data: theme,
              child: const OpticalWorkbenchBackdrop(
                mode: OpticalBackdropMode.wallpaper,
                previewWallpaperAsset: OrchestellaIconAssets.mascotOriginal,
              ),
            ),
          ),
        );

        await tester.pumpWidget(buildBackdrop(const Size(412, 915), 3.0));
        final portraitImg = tester.widget<Image>(find.byType(Image));
        final portraitResize = portraitImg.image as ResizeImage;
        expect(portraitResize.width, isNull);
        expect(portraitResize.height, 2048);

        await tester.pumpWidget(buildBackdrop(const Size(915, 412), 2.0));
        final landscapeImg = tester.widget<Image>(find.byType(Image));
        final landscapeResize = landscapeImg.image as ResizeImage;
        expect(landscapeResize.width, 1830);
        expect(landscapeResize.height, isNull);
      },
    );
  });
}
