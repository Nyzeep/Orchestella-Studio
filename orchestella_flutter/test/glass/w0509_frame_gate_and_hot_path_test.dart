import 'dart:ui' as ui;

import 'package:flutter/rendering.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_frame_gate.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_host.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_tier.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';

import '../helpers/workspace_finder.dart';
import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

bool _enabled(WidgetTester tester) => tester
    .widget<prism.LiquidGlassHost>(find.byType(prism.LiquidGlassHost))
    .enabled;

final _rendered = ui.ImageFilter.isShaderFilterSupported
    ? OpticalGlassTier.full
    : OpticalGlassTier.light;

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  group(
    'W05·09 OpticalGlassFrameGate policy parity with Oe3GlassFrameGate',
    () {
      test('ignores warmup frames (6) and stays enabled when 60 steady frames are within budget', () {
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
      });

      test('latches downgrade when steady P90 exceeds 1.25 * budget (even on single window)', () {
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
      });

      test('latches downgrade when dropped-frame ratio (> 1.5 * budget) exceeds 2% even if P90 is below 1.25 * budget', () {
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
      });
    },
  );

  group('W05·09 Runtime host gate, persistence hook & hot-path fallback', () {
    test('120 Hz gate distinguishes pipeline latency from a slow stage', () {
      final controller = OrchestellaGlassHostController(
        frameBudgetMs: 1000 / 120,
      );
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
      // One bad window picks the less expensive shader. A good one
      // breaks the streak but doesn't flash back to the richer shader.
      window(12000, 3100);
      expect(controller.preferStandard, isTrue);
      expect(controller.frameBudgetDowngraded, isFalse);
      window(4800, 6500);
      expect(controller.preferStandard, isTrue);
      window(12000, 3100);
      window(12000, 3100);
      expect(controller.frameBudgetDowngraded, isFalse);
      window(12000, 3100);
      expect(controller.frameBudgetDowngraded, isTrue);
      controller.resetFrameBudgetDowngrade();
      expect(controller.preferStandard, isFalse);
      for (var i = 0; i < 3; i++) {
        window(3100, 12000);
      }
      expect(controller.frameBudgetDowngraded, isTrue);
    });

    testWidgets(
      'animated layout metrics do not add any texture without glass panes',
      (tester) async {
        final controller = OrchestellaGlassHostController();
        addTearDown(controller.dispose);
        final listKey = GlobalKey();
        await tester.pumpWidget(
          MaterialApp(
            home: OrchestellaGlassHost(
              controller: controller,
              autoAttachFrameMetrics: false,
              backdrop: SizedBox.expand(key: listKey),
              overlay: const SizedBox.shrink(),
            ),
          ),
        );
        await tester.pumpAndSettle();
        expect(prism.LiquidGlassHost.debugHeldCaptures, 0);
        final ctx = listKey.currentContext!;
        for (var i = 0; i < 12; i++) {
          ScrollMetricsNotification(
            metrics: FixedScrollMetrics(
              minScrollExtent: 0,
              maxScrollExtent: 800.0 + i * 2,
              pixels: 20,
              viewportDimension: 520,
              axisDirection: AxisDirection.down,
              devicePixelRatio: 1,
            ),
            context: ctx,
          ).dispatch(ctx);
          await tester.pump(const Duration(milliseconds: 16));
        }
        expect(prism.LiquidGlassHost.debugHeldCaptures, 0);
        await tester.pump(const Duration(milliseconds: 250));
        await tester.pumpAndSettle();
        expect(prism.LiquidGlassHost.debugHeldCaptures, 0);
        await tester.pump(const Duration(milliseconds: 500));
        expect(prism.LiquidGlassHost.debugHeldCaptures, 0);
      },
    );

    testWidgets(
      'five tab changes reuse one Prism host, releasing the atlas at high contrast and teardown',
      (tester) async {
        final controller = OrchestellaGlassHostController();
        addTearDown(controller.dispose);
        final theme = OpticalThemeData.darkDefault();
        Future<void> show(int version, {bool highContrast = false}) async {
          await tester.pumpWidget(
            MaterialApp(
              home: OpticalTheme(
                data: theme,
                child: OrchestellaGlassHost(
                  controller: controller,
                  autoAttachFrameMetrics: false,
                  highContrast: highContrast,
                  backdrop: ColoredBox(color: Color(0xff001100 + version)),
                  overlay: const Center(
                    child: OpticalGlassPane(
                      child: SizedBox(width: 256, height: 70),
                    ),
                  ),
                ),
              ),
            ),
          );
          await tester.pumpAndSettle();
        }

        await show(0);
        final host = tester.element(find.byType(prism.LiquidGlassHost));
        for (final tab in [1, 2, 3, 4, 0]) {
          await show(tab);
          expect(
            tester.element(find.byType(prism.LiquidGlassHost)),
            same(host),
          );
          expect(prism.LiquidGlassHost.debugHeldCaptures, 1);
          expect(prism.LiquidGlassHost.debugLastCapture!.panes.length, 1);
        }
        await show(1, highContrast: true);
        expect(_enabled(tester), isFalse);
        expect(prism.LiquidGlassHost.debugHeldCaptures, 0);
        await show(1);
        expect(_enabled(tester), isTrue);
        expect(prism.LiquidGlassHost.debugHeldCaptures, 1);
        await tester.pumpWidget(const SizedBox.shrink());
        expect(prism.LiquidGlassHost.debugHeldCaptures, 0);
      },
    );

    testWidgets(
      'controller invokes onDeviceCapDowngraded once, releases backdrop, and forces satin frame_budget_exceeded',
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
        for (var i = 0; i < 3 * OpticalGlassGatePolicy.sampleCount; i++) {
          controller.recordFrameDurationMs(24.0);
        }
        await tester.pump();

        expect(controller.frameBudgetDowngraded, isTrue);
        expect(downgradeCallbacks, 1);
        expect(latest?.effectiveTier, OpticalGlassTier.light);
        expect(latest?.fallbackReason, 'frame_budget_exceeded');
        final satin = find.byKey(const ValueKey('optical_satin'));
        expect(satin, findsOneWidget);
        expect(find.byType(prism.LiquidGlass), findsNothing);
        expect(_enabled(tester), isFalse);

        // Additional slow frames must NOT duplicate the persistence callback.
        for (var i = 0; i < 60; i++) {
          controller.recordFrameDurationMs(28.0);
        }
        expect(downgradeCallbacks, 1);
      },
    );

    testWidgets(
      'initialFrameBudgetDowngraded=true starts immediately in satin with zero backdrop captures',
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
        expect(prism.LiquidGlassHost.debugHeldCaptures, 0);
        expect(latest?.effectiveTier, OpticalGlassTier.light);
        expect(latest?.fallbackReason, 'frame_budget_exceeded');
        final satin = find.byKey(const ValueKey('optical_satin'));
        expect(satin, findsOneWidget);
        expect(find.byType(prism.LiquidGlass), findsNothing);
        expect(_enabled(tester), isFalse);
      },
    );

    testWidgets(
      'dragging keeps the selected lens sampling a live moving backdrop',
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

        expect(_enabled(tester), isTrue);
        expect(prism.LiquidGlassHost.debugHeldCaptures, greaterThan(0));
        expect(latest?.effectiveTier, _rendered);

        // Start an active pointer drag without releasing -> hot scroll active.
        final gesture = await tester.startGesture(const Offset(200, 300));
        await gesture.moveBy(const Offset(0, -120));
        await tester.pump();

        expect(controller.hotScrollActive, isTrue);
        expect(latest?.effectiveTier, _rendered);
        expect(
          latest?.fallbackReason,
          ui.ImageFilter.isShaderFilterSupported
              ? null
              : 'impeller_unavailable',
        );
        expect(_enabled(tester), isTrue);
        final passes = prism.LiquidGlassHost.debugCaptures;
        await gesture.moveBy(const Offset(0, -65));
        await tester.pump(const Duration(milliseconds: 16));
        expect(prism.LiquidGlassHost.debugCaptures, greaterThan(passes));
        expect(prism.LiquidGlassHost.debugHeldCaptures, 1);
        // The same atlas stays enabled when the gesture ends.
        await gesture.up();
        await tester.pumpAndSettle();

        expect(controller.hotScrollActive, isFalse);
        expect(latest?.effectiveTier, _rendered);
        expect(_enabled(tester), isTrue);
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
        expect(latest?.effectiveTier, _rendered);
        expect(_enabled(tester), isTrue);

        // Open platform IME inside Scaffold -> demotes immediately and skips recapture.
        tester.view.viewInsets = const FakeViewPadding(bottom: 280);
        await tester.pump();
        expect(latest?.effectiveTier, OpticalGlassTier.solid);
        expect(latest?.fallbackReason, 'ime_window_fallback');

        await tester.pump();
        expect(_enabled(tester), isFalse);

        // Close IME -> full glass restores.
        tester.view.viewInsets = FakeViewPadding.zero;
        await tester.pumpAndSettle();
        expect(latest?.effectiveTier, _rendered);
      },
    );

    testWidgets(
      'a ballistic fling keeps one live atlas through UserScroll(idle) until ScrollEnd',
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

        expect(_enabled(tester), isTrue);
        expect(latest?.effectiveTier, _rendered);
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
        expect(latest?.effectiveTier, _rendered);
        expect(
          latest?.fallbackReason,
          ui.ImageFilter.isShaderFilterSupported
              ? null
              : 'impeller_unavailable',
        );

        // 2. Finger lifts -> UserScroll(idle), followed by ballistic ScrollUpdates.
        UserScrollNotification(
          metrics: metrics.copyWith(pixels: 40),
          context: ctx,
          direction: ScrollDirection.idle,
        ).dispatch(ctx);
        await tester.pump();
        expect(controller.hotScrollActive, isTrue);
        expect(latest?.effectiveTier, _rendered);
        expect(
          latest?.fallbackReason,
          ui.ImageFilter.isShaderFilterSupported
              ? null
              : 'impeller_unavailable',
        );
        expect(_enabled(tester), isTrue);
        expect(prism.LiquidGlassHost.debugHeldCaptures, 1);

        for (final px in [90.0, 150.0, 220.0]) {
          ScrollUpdateNotification(
            metrics: metrics.copyWith(pixels: px),
            context: ctx,
            scrollDelta: 50,
          ).dispatch(ctx);
          await tester.pump();
          expect(controller.hotScrollActive, isTrue);
          expect(_enabled(tester), isTrue);
          expect(prism.LiquidGlassHost.debugHeldCaptures, 1);
        }

        // 3. Ballistic activity stops without rebuilding the host.
        ScrollEndNotification(
          metrics: metrics.copyWith(pixels: 220),
          context: ctx,
        ).dispatch(ctx);
        await tester.pumpAndSettle();
        expect(controller.hotScrollActive, isFalse);
        expect(latest?.effectiveTier, _rendered);
        expect(prism.LiquidGlassHost.debugHeldCaptures, 1);
      },
    );

    testWidgets(
      'Prism keeps a single dock across scroll, overdrag and a transient timing spike',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));
        final controller = OrchestellaGlassHostController();
        addTearDown(controller.dispose);
        final bridge = FakeWorkspaceBridgeService(
          initialSnapshot: buildSampleSnapshot(),
        );
        await tester.pumpWidget(
          OrchestellaFlutterApp(
            bridgeService: bridge,
            glassHostController: controller,
          ),
        );
        Future<void> tick(int ms) => tester.pump(Duration(milliseconds: ms));
        await tester.pump();
        await tick(550);
        Finder by(String name) => workspaceTarget(name);
        final pane = by('floating_glass_dock_pane');
        final plate = find.byType(prism.FloatingNavigationBar);
        final lens = find.descendant(
          of: plate,
          matching: find.byWidgetPredicate(
            (w) => w is prism.LiquidGlass && w.style.refraction < 0,
          ),
        );
        final host = find.byType(prism.LiquidGlassHost);
        final frame = tester.getRect(plate);
        final node = tester.element(plate);
        final slots = [
          for (final key in [
            'workstation',
            'instances',
            'hardware',
            'distros',
            'config',
          ])
            by('dock_item_$key'),
        ];
        final start = slots.map(tester.getRect).toList();
        void fixed() {
          expect(tester.getRect(pane).contains(frame.center), isTrue);
          expect(tester.element(plate), same(node));
          expect(tester.getRect(plate), frame);
          expect(slots.map(tester.getRect), orderedEquals(start));
          expect(_enabled(tester), isTrue);
          // A paint transform can move a pane while preserving its layout.
          // Check the compositor's actual capture coordinates too.
          final panes = prism.LiquidGlassHost.debugLastCapture!.panes;
          expect(
            panes.any(
              (entry) =>
                  (entry.pane.center - frame.center).distance < 1 &&
                  (entry.pane.width - frame.width).abs() < 1 &&
                  (entry.pane.height - frame.height).abs() < 1,
            ),
            isTrue,
            reason: 'expected $frame in ${panes.map((entry) => entry.pane)}',
          );
        }

        fixed();
        await tester.tap(slots[3]);
        await tester.pump();
        await tick(650);
        fixed();
        final scroll = await tester.startGesture(const Offset(190, 480));
        await scroll.moveBy(const Offset(0, -85));
        await tick(32);
        await scroll.moveBy(const Offset(0, -100));
        await tick(45);
        expect(controller.hotScrollActive, isTrue);
        fixed();
        for (var i = 0; i < 66; i++) {
          controller.recordFrameDurationMs(i < 64 ? 9 : 29);
        }
        await tester.pump();
        expect(controller.frameBudgetDowngraded, isFalse);
        expect(
          prism.LiquidGlassScope.qualityOf(tester.element(host)),
          prism.LiquidGlassQuality.standard,
        );
        fixed();
        await scroll.up();
        await tick(500);
        final finger = await tester.startGesture(start[3].center);
        await tester.pump();
        await tick(150);
        for (final target in [
          Offset(frame.right + 50, frame.center.dy),
          Offset(frame.left - 35, frame.center.dy),
          start[2].center,
        ]) {
          await finger.moveTo(target);
          await tester.pump();
          await tick(120);
          // Prism's native bar intentionally stretches under overscroll.
          expect(tester.element(plate), same(node));
          expect(_enabled(tester), isTrue);
          expect(
            tester.widget<prism.LiquidGlass>(lens).style.refraction,
            lessThan(0),
          );
          expect(tester.getSize(lens).width, greaterThanOrEqualTo(48));
        }
        await finger.up();
        await tester.pump();
        for (var i = 0; i < 12; i++) {
          await tick(100);
        }
        expect(lens, findsNothing);
        expect(by('shell_hardware_screen'), findsOneWidget);
        fixed();
      },
    );

    for (final cancel in [false, true]) {
      testWidgets(
        'frame latch lets a live Prism drag ${cancel ? "cancel" : "commit"} before fallback',
        (tester) async {
          await tester.binding.setSurfaceSize(const Size(412, 892));
          addTearDown(() => tester.binding.setSurfaceSize(null));
          final controller = OrchestellaGlassHostController();
          addTearDown(controller.dispose);
          final bridge = FakeWorkspaceBridgeService(
            initialSnapshot: buildSampleSnapshot(),
          );
          final updates = <OpticalGlassResolution>[];
          await tester.pumpWidget(
            OrchestellaFlutterApp(
              bridgeService: bridge,
              glassHostController: controller,
              onResolvedDockGlassTier: updates.add,
            ),
          );
          await tester.pump();
          await tester.pump(const Duration(milliseconds: 500));
          final native = find.byType(prism.FloatingNavigationBar);
          final bounds = tester.getRect(native);
          final pane = find.byKey(const ValueKey('floating_glass_dock_pane'));
          expect(tester.getRect(pane).contains(bounds.center), isTrue);
          final initial = tester.element(native);
          expect(
            prism.LiquidGlassScope.qualityOf(initial),
            prism.LiquidGlassQuality.standard,
          );
          expect(
            prism.LiquidGlassScope.qualityOf(
              tester.element(find.byType(prism.LiquidGlassHost)),
            ),
            prism.LiquidGlassQuality.ultra,
          );
          final from = tester.getCenter(
            workspaceTarget('dock_item_workstation'),
          );
          final to = tester.getCenter(workspaceTarget('dock_item_config'));
          final finger = await tester.startGesture(from);
          await finger.moveTo(Offset.lerp(from, to, .5)!);
          await tester.pump();
          await tester.pump(const Duration(milliseconds: 160));
          controller.latchFrameBudgetDowngrade();
          await tester.pump();
          expect(controller.frameBudgetDowngraded, isTrue);
          expect(_enabled(tester), isTrue);
          expect(tester.element(native), same(initial));
          expect(
            tester.getRect(pane).contains(tester.getCenter(native)),
            isTrue,
          );
          expect(
            find.byWidgetPredicate(
              (w) => w is prism.LiquidGlass && w.style.refraction < 0,
            ),
            findsOneWidget,
          );
          await finger.moveTo(to);
          await tester.pump(const Duration(milliseconds: 120));
          if (cancel) {
            await finger.cancel();
          } else {
            await finger.up();
          }
          await tester.pump();
          await tester.pump(const Duration(milliseconds: 400));
          expect(_enabled(tester), isFalse);
          expect(tester.element(native), same(initial));
          expect(
            find.descendant(
              of: native,
              matching: find.byType(prism.LiquidGlass),
            ),
            findsNothing,
          );
          expect(tester.getRect(pane).contains(bounds.center), isTrue);
          expect(
            tester.getCenter(workspaceTarget('dock_item_workstation')),
            from,
          );
          expect(tester.getCenter(workspaceTarget('dock_item_config')), to);
          expect(updates.last.fallbackReason, 'frame_budget_exceeded');
          expect(
            find.byKey(const ValueKey('shell_settings_screen')),
            cancel ? findsNothing : findsOneWidget,
          );
          expect(bridge.openTerminalCalls, isEmpty);
          expect(bridge.legacyRouteCalls, isEmpty);
        },
      );
    }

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
        for (var i = 0; i < 3 * OpticalGlassGatePolicy.sampleCount; i++) {
          controller.recordFrameDurationMs(24.0);
        }
        await tester.pump();

        expect(persistence.isFrameBudgetDowngraded, isTrue);
        expect(resolutions.last.effectiveTier, OpticalGlassTier.light);
        expect(resolutions.last.fallbackReason, 'frame_budget_exceeded');

        // Cold-start reload with a fresh OrchestellaFlutterApp (no injected controller)
        // sharing the same GlassDeviceCapPersistence -> boots directly in satin.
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

        expect(coldResolutions.last.effectiveTier, OpticalGlassTier.light);
        expect(coldResolutions.last.fallbackReason, 'frame_budget_exceeded');
      },
    );
  });
}
