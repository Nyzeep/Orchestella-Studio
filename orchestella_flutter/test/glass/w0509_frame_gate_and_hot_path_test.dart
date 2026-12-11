import 'dart:ui' as ui;

import 'package:flutter/rendering.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_frame_gate.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_host.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_tier.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  group('W05·09 OpticalGlassFrameGate policy parity with Oe3GlassFrameGate', () {
    test(
      'ignores warmup frames (6) and stays enabled when 60 steady frames are within budget',
      () {
        final gate = OpticalGlassFrameGate(frameBudgetMs: 16.67);
        expect(OpticalGlassGatePolicy.warmupFrames, 6);
        expect(OpticalGlassGatePolicy.sampleCount, 60);
        expect(OpticalGlassGatePolicy.p90BudgetFactor, 1.25);
        expect(OpticalGlassGatePolicy.droppedDurationFactor, 1.5);
        expect(OpticalGlassGatePolicy.droppedRatioLimit, 0.02);

        // Slow warmup frames (e.g., shader/font cold start) must NOT trigger downgrade.
        for (var i = 0; i < OpticalGlassGatePolicy.warmupFrames; i++) {
          expect(gate.onFrame(45.0), isNull);
        }
        expect(gate.isDowngraded, isFalse);

        // 59 steady frames are not enough for verdict.
        for (var i = 0; i < OpticalGlassGatePolicy.sampleCount - 1; i++) {
          expect(gate.onFrame(14.0), isNull);
        }
        expect(gate.isDowngraded, isFalse);

        // 60th frame produces verdict: within budget -> NOT downgraded.
        final verdict = gate.onFrame(15.0);
        expect(verdict, isNotNull);
        expect(verdict!.downgraded, isFalse);
        expect(verdict.sampleCount, 60);
        expect(gate.isDowngraded, isFalse);
      },
    );

    test(
      'latches downgrade when steady P90 exceeds 1.25 * budget (even on single window)',
      () {
        final gate = OpticalGlassFrameGate(frameBudgetMs: 16.67);
        for (var i = 0; i < 6; i++) {
          gate.onFrame(10.0);
        }
        // 54 fast frames + 6 frames at 22ms (> 16.67 * 1.25 = 20.8375ms) -> P90 > limit.
        for (var i = 0; i < 53; i++) {
          gate.onFrame(12.0);
        }
        for (var i = 0; i < 6; i++) {
          gate.onFrame(22.0);
        }
        final verdict = gate.onFrame(22.0);
        expect(verdict, isNotNull);
        expect(verdict!.downgraded, isTrue);
        expect(verdict.p90Ms, greaterThan(16.67 * 1.25));
        expect(gate.isDowngraded, isTrue);

        // Subsequent fast frames remain latched until explicit reset.
        gate.onFrame(8.0);
        expect(gate.isDowngraded, isTrue);
      },
    );

    test(
      'latches downgrade when dropped-frame ratio (> 1.5 * budget) exceeds 2% even if P90 is below 1.25 * budget',
      () {
        final gate = OpticalGlassFrameGate(frameBudgetMs: 16.67);
        for (var i = 0; i < 6; i++) {
          gate.onFrame(10.0);
        }
        // 58 fast frames (10ms) + 2 dropped frames (26ms > 16.67 * 1.5 = 25.005ms).
        // P90 index = ceil(60 * 0.9) - 1 = 53 -> 10ms (well under 20.84ms),
        // but droppedRatio = 2/60 = 3.33% > 2%.
        for (var i = 0; i < 58; i++) {
          gate.onFrame(10.0);
        }
        expect(gate.onFrame(26.0), isNull);
        final verdict = gate.onFrame(26.0);
        expect(verdict, isNotNull);
        expect(verdict!.downgraded, isTrue);
        expect(verdict.p90Ms, lessThanOrEqualTo(16.67 * 1.25));
        expect(verdict.droppedRatio, greaterThan(0.02));
        expect(gate.isDowngraded, isTrue);
      },
    );
  });

  group('W05·09 Runtime host gate, persistence hook & hot-path fallback', () {
    test('120 Hz gate distinguishes pipeline latency from a slow stage', () {
      final controller = OrchestellaGlassHostController(frameBudgetMs: 1000 / 120);
      addTearDown(controller.dispose);
      void window(int build, int raster) {
        final timing = ui.FrameTiming(
          vsyncStart: 0,
          buildStart: 8500,
          buildFinish: 8500 + build,
          rasterStart: 9000 + build,
          rasterFinish: 9000 + build + raster,
          rasterFinishWallTime: 9000 + build + raster,
        );
        controller.recordFrameTimings(List.filled(66, timing));
      }

      window(4800, 6500);
      expect(controller.lastGateVerdict!.p90Ms, 6.5);
      expect(controller.frameBudgetDowngraded, isFalse);
      window(12000, 3100);
      expect(controller.frameBudgetDowngraded, isTrue);
      controller.resetFrameBudgetDowngrade();
      window(3100, 12000);
      expect(controller.frameBudgetDowngraded, isTrue);
    });

    testWidgets(
      'S3 coalesces five tab changes and captures only the settled backdrop',
      (tester) async {
        final controller = OrchestellaGlassHostController();
        addTearDown(controller.dispose);
        Future<void> show(int version, {bool highContrast = false}) =>
            tester.pumpWidget(
              MaterialApp(
                home: OrchestellaGlassHost(
                  controller: controller,
                  autoAttachFrameMetrics: false,
                  contentVersion: version,
                  highContrast: highContrast,
                  backdrop: ColoredBox(color: Color(0xff001100 + version)),
                  overlay: const SizedBox.shrink(),
                ),
              ),
            );
        await show(0);
        await tester.pumpAndSettle();
        final initial = controller.captureCount;
        expect(initial, greaterThan(0));
        final original = controller.backdropImage;
        for (final tab in [1, 2, 3, 4, 0]) {
          await show(tab);
          await tester.pump(const Duration(milliseconds: 80));
          expect(controller.captureCount, initial);
          expect(controller.backdropImage, same(original));
        }
        await tester.pump(const Duration(milliseconds: 400));
        await tester.pumpAndSettle();
        expect(controller.captureCount, initial + 1);
        expect(controller.backdropImage, isNot(same(original)));
        await show(1);
        await show(1, highContrast: true);
        await tester.pump(const Duration(milliseconds: 500));
        expect(controller.captureCount, initial + 1);
        await show(1);
        await tester.pumpAndSettle();
        expect(controller.captureCount, initial + 2);
        await show(2);
        await tester.pumpWidget(const SizedBox.shrink());
        await tester.pump(const Duration(milliseconds: 500));
        expect(controller.captureCount, initial + 2);
      },
    );

    testWidgets(
      'controller invokes onDeviceCapDowngraded once, releases backdrop, and forces Solid frame_budget_exceeded',
      (tester) async {
        var downgradeCallbacks = 0;
        OpticalGlassResolution? latest;
        final controller = OrchestellaGlassHostController(
          requestedTier: OpticalGlassTier.full,
          forceShaderUnavailable: true,
          frameBudgetMs: 16.67,
          onDeviceCapDowngraded: () => downgradeCallbacks++,
        );
        addTearDown(controller.dispose);

        await tester.pumpWidget(
          OpticalTheme(
            data: OpticalThemeData.darkDefault(),
            child: MaterialApp(
              home: Scaffold(
                body: OrchestellaGlassHost(
                  controller: controller,
                  backdrop: const ColoredBox(color: Color(0xFF1A1624)),
                  overlay: Center(
                    child: OpticalGlassPane(
                      onResolvedTier: (res) => latest = res,
                      child: const SizedBox(width: 120, height: 60),
                    ),
                  ),
                ),
              ),
            ),
          ),
        );
        await tester.pumpAndSettle();

        // Feed warmup + slow steady window to trigger runtime budget latch.
        for (var i = 0; i < 6; i++) {
          controller.recordFrameDurationMs(12.0);
        }
        for (var i = 0; i < 60; i++) {
          controller.recordFrameDurationMs(24.0);
        }
        await tester.pump();

        expect(controller.frameBudgetDowngraded, isTrue);
        expect(downgradeCallbacks, 1);
        expect(latest?.effectiveTier, OpticalGlassTier.solid);
        expect(latest?.fallbackReason, 'frame_budget_exceeded');

        // Additional slow frames must NOT duplicate the persistence callback.
        for (var i = 0; i < 60; i++) {
          controller.recordFrameDurationMs(28.0);
        }
        expect(downgradeCallbacks, 1);
      },
    );

    testWidgets(
      'initialFrameBudgetDowngraded=true starts immediately in Solid with zero backdrop captures',
      (tester) async {
        OpticalGlassResolution? latest;
        final controller = OrchestellaGlassHostController(
          requestedTier: OpticalGlassTier.full,
          initialFrameBudgetDowngraded: true,
        );
        addTearDown(controller.dispose);

        await tester.pumpWidget(
          OpticalTheme(
            data: OpticalThemeData.darkDefault(),
            child: MaterialApp(
              home: Scaffold(
                body: OrchestellaGlassHost(
                  controller: controller,
                  backdrop: const ColoredBox(color: Color(0xFF1A1624)),
                  overlay: Center(
                    child: OpticalGlassPane(
                      onResolvedTier: (res) => latest = res,
                      child: const SizedBox(width: 120, height: 60),
                    ),
                  ),
                ),
              ),
            ),
          ),
        );
        await tester.pumpAndSettle();

        expect(controller.frameBudgetDowngraded, isTrue);
        expect(controller.captureCount, 0);
        expect(latest?.effectiveTier, OpticalGlassTier.solid);
        expect(latest?.fallbackReason, 'frame_budget_exceeded');
      },
    );

    testWidgets(
      'active drag/user scroll pauses captures and demotes pane to hot_scroll_fallback until ScrollEnd',
      (tester) async {
        OpticalGlassResolution? latest;
        final scrollController = ScrollController();
        addTearDown(scrollController.dispose);

        final controller = OrchestellaGlassHostController(
          requestedTier: OpticalGlassTier.full,
        );
        addTearDown(controller.dispose);

        await tester.pumpWidget(
          OpticalTheme(
            data: OpticalThemeData.darkDefault(),
            child: MaterialApp(
              home: Scaffold(
                body: OrchestellaGlassHost(
                  controller: controller,
                  backdrop: ListView.builder(
                    controller: scrollController,
                    itemCount: 30,
                    itemBuilder: (_, i) => SizedBox(
                      height: 80,
                      child: ColoredBox(
                        color: i.isEven
                            ? const Color(0xFF201A30)
                            : const Color(0xFF6A4896),
                      ),
                    ),
                  ),
                  overlay: Align(
                    alignment: Alignment.bottomCenter,
                    child: OpticalGlassPane(
                      onResolvedTier: (res) => latest = res,
                      child: const SizedBox(width: 240, height: 64),
                    ),
                  ),
                ),
              ),
            ),
          ),
        );
        await tester.pumpAndSettle();

        final initialCaptures = controller.captureCount;
        expect(initialCaptures, greaterThan(0));
        expect(latest?.effectiveTier, OpticalGlassTier.full);

        // Start an active pointer drag without releasing -> hot scroll active.
        final gesture = await tester.startGesture(const Offset(200, 300));
        await gesture.moveBy(const Offset(0, -120));
        await tester.pump();

        expect(controller.hotScrollActive, isTrue);
        expect(latest?.effectiveTier, OpticalGlassTier.solid);
        expect(latest?.fallbackReason, 'hot_scroll_fallback');
        // No intermediate backdrop captures occur while dragging.
        expect(controller.captureCount, initialCaptures);

        // Release pointer & settle -> hot scroll ends, full tier & single capture restore.
        await gesture.up();
        await tester.pumpAndSettle();

        expect(controller.hotScrollActive, isFalse);
        expect(latest?.effectiveTier, OpticalGlassTier.full);
        expect(controller.captureCount, greaterThan(initialCaptures));
      },
    );

    testWidgets(
      'IME open (viewInsets.bottom > 0) demotes pane to ime_window_fallback and skips captures until closed',
      (tester) async {
        OpticalGlassResolution? latest;
        final controller = OrchestellaGlassHostController(
          requestedTier: OpticalGlassTier.full,
        );
        addTearDown(controller.dispose);

        Widget buildHost() => OpticalTheme(
          data: OpticalThemeData.darkDefault(),
          child: MaterialApp(
            home: Scaffold(
              body: OrchestellaGlassHost(
                controller: controller,
                backdrop: const ColoredBox(color: Color(0xFF201A30)),
                overlay: Center(
                  child: OpticalGlassPane(
                    onResolvedTier: (res) => latest = res,
                    child: const SizedBox(width: 160, height: 64),
                  ),
                ),
              ),
            ),
          ),
        );

        tester.view.viewInsets = FakeViewPadding.zero;
        addTearDown(tester.view.resetViewInsets);

        await tester.pumpWidget(buildHost());
        await tester.pumpAndSettle();
        expect(latest?.effectiveTier, OpticalGlassTier.full);
        final capturesBeforeIme = controller.captureCount;

        // Open platform IME inside Scaffold -> demotes immediately and skips recapture.
        tester.view.viewInsets = const FakeViewPadding(bottom: 280);
        await tester.pump();
        expect(latest?.effectiveTier, OpticalGlassTier.solid);
        expect(latest?.fallbackReason, 'ime_window_fallback');

        controller.markBackdropDirty();
        await tester.pump();
        expect(controller.captureCount, capturesBeforeIme);

        // Close IME -> full glass restores.
        tester.view.viewInsets = FakeViewPadding.zero;
        await tester.pumpAndSettle();
        expect(latest?.effectiveTier, OpticalGlassTier.full);
      },
    );

    testWidgets(
      'ballistic fling keeps hot_scroll_fallback across UserScroll(idle) and ScrollUpdates until ScrollEnd',
      (tester) async {
        OpticalGlassResolution? latest;
        final controller = OrchestellaGlassHostController(
          requestedTier: OpticalGlassTier.full,
        );
        addTearDown(controller.dispose);
        final listKey = GlobalKey();
        final metrics = FixedScrollMetrics(
          minScrollExtent: 0,
          maxScrollExtent: 1000,
          pixels: 0,
          viewportDimension: 500,
          axisDirection: AxisDirection.down,
          devicePixelRatio: 1.0,
        );

        await tester.pumpWidget(
          OpticalTheme(
            data: OpticalThemeData.darkDefault(),
            child: MaterialApp(
              home: Scaffold(
                body: OrchestellaGlassHost(
                  controller: controller,
                  backdrop: SizedBox.expand(key: listKey),
                  overlay: Align(
                    alignment: Alignment.bottomCenter,
                    child: OpticalGlassPane(
                      onResolvedTier: (res) => latest = res,
                      child: const SizedBox(width: 240, height: 64),
                    ),
                  ),
                ),
              ),
            ),
          ),
        );
        await tester.pumpAndSettle();

        final initialCaptures = controller.captureCount;
        expect(latest?.effectiveTier, OpticalGlassTier.full);
        final ctx = listKey.currentContext!;

        // 1. User begins drag -> UserScroll(forward).
        ScrollStartNotification(
          metrics: metrics,
          context: ctx,
          dragDetails: DragStartDetails(),
        ).dispatch(ctx);
        UserScrollNotification(
          metrics: metrics,
          context: ctx,
          direction: ScrollDirection.forward,
        ).dispatch(ctx);
        await tester.pump();
        expect(controller.hotScrollActive, isTrue);
        expect(latest?.effectiveTier, OpticalGlassTier.solid);
        expect(latest?.fallbackReason, 'hot_scroll_fallback');

        // 2. Finger lifts -> UserScroll(idle), followed by ballistic ScrollUpdates.
        UserScrollNotification(
          metrics: metrics.copyWith(pixels: 40),
          context: ctx,
          direction: ScrollDirection.idle,
        ).dispatch(ctx);
        await tester.pump();
        expect(controller.hotScrollActive, isTrue);
        expect(latest?.effectiveTier, OpticalGlassTier.solid);
        expect(latest?.fallbackReason, 'hot_scroll_fallback');
        expect(controller.captureCount, initialCaptures);

        for (final px in [90.0, 150.0, 220.0]) {
          ScrollUpdateNotification(
            metrics: metrics.copyWith(pixels: px),
            context: ctx,
            scrollDelta: 50,
          ).dispatch(ctx);
          await tester.pump();
          expect(controller.hotScrollActive, isTrue);
          expect(controller.captureCount, initialCaptures);
        }

        // 3. Ballistic activity stops -> ScrollEndNotification restores full & captures once.
        ScrollEndNotification(
          metrics: metrics.copyWith(pixels: 220),
          context: ctx,
        ).dispatch(ctx);
        await tester.pumpAndSettle();
        expect(controller.hotScrollActive, isFalse);
        expect(latest?.effectiveTier, OpticalGlassTier.full);
        expect(controller.captureCount, initialCaptures + 1);
      },
    );

    testWidgets(
      'WorkstationScreen persists frame-budget downgrade through GlassDeviceCapPersistence across app cold reload',
      (tester) async {
        final persistence = InMemoryGlassDeviceCapPersistence();
        final resolutions = <OpticalGlassResolution>[];
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(
            themeId: 'mascot-dark',
            isDark: true,
            reduceMotion: true,
          ),
        );
        final controller = OrchestellaGlassHostController(
          requestedTier: OpticalGlassTier.full,
          forceShaderUnavailable: true,
          frameBudgetMs: 16.67,
        );
        addTearDown(controller.dispose);

        await tester.pumpWidget(
          OrchestellaFlutterApp(
            key: const ValueKey('cold_boot_1'),
            bridgeService: bridge,
            glassHostController: controller,
            glassCapPersistence: persistence,
            onResolvedDockGlassTier: resolutions.add,
          ),
        );
        await tester.pumpAndSettle();

        expect(persistence.isFrameBudgetDowngraded, isFalse);
        for (var i = 0; i < 6; i++) {
          controller.recordFrameDurationMs(12.0);
        }
        for (var i = 0; i < 60; i++) {
          controller.recordFrameDurationMs(24.0);
        }
        await tester.pump();

        expect(persistence.isFrameBudgetDowngraded, isTrue);
        expect(resolutions.last.effectiveTier, OpticalGlassTier.solid);
        expect(resolutions.last.fallbackReason, 'frame_budget_exceeded');

        // Cold-start reload with a fresh OrchestellaFlutterApp (no injected controller)
        // sharing the same GlassDeviceCapPersistence -> boots directly in Solid.
        final coldResolutions = <OpticalGlassResolution>[];
        await tester.pumpWidget(
          OrchestellaFlutterApp(
            key: const ValueKey('cold_boot_2'),
            bridgeService: bridge,
            glassCapPersistence: persistence,
            onResolvedDockGlassTier: coldResolutions.add,
          ),
        );
        await tester.pumpAndSettle();

        expect(coldResolutions.last.effectiveTier, OpticalGlassTier.solid);
        expect(coldResolutions.last.fallbackReason, 'frame_budget_exceeded');
      },
    );
  });
}
