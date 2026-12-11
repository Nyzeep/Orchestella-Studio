import 'dart:io';
import 'dart:ui' as ui;

import 'package:material_ui/material_ui.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/backdrop/optical_dot_matrix_backdrop.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_host.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_tier.dart';
import 'package:orchestella_flutter/ui/core/icons/orchestella_icon_assets.g.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

String get _evidenceDir =>
    "${Platform.environment['ORCHESTELLA_UI_EVIDENCE_DIR'] ?? 'build/ui-evidence'}/glass";

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  group('OpticalGlass three-tier resolution & safety contracts', () {
    test('never fakes Full glass when shader is unavailable', () {
      final resolved = resolveOpticalGlassTier(
        requestedTier: OpticalGlassTier.full,
        reduceTransparency: false,
        highContrast: false,
        lowRamDevice: false,
        shaderReady: false,
        nestedInsideGlass: false,
      );
      expect(resolved.effectiveTier, OpticalGlassTier.solid);
      expect(resolved.fallbackReason, 'shader_unavailable');
      expect(resolved.isFallback, isTrue);
    });

    test(
      'reduceTransparency, highContrast, lowRam, and nesting force Solid',
      () {
        expect(
          resolveOpticalGlassTier(
            requestedTier: OpticalGlassTier.full,
            reduceTransparency: true,
            highContrast: false,
            lowRamDevice: false,
            shaderReady: true,
            nestedInsideGlass: false,
          ).effectiveTier,
          OpticalGlassTier.solid,
        );
        expect(
          resolveOpticalGlassTier(
            requestedTier: OpticalGlassTier.light,
            reduceTransparency: false,
            highContrast: true,
            lowRamDevice: false,
            shaderReady: true,
            nestedInsideGlass: false,
          ).effectiveTier,
          OpticalGlassTier.solid,
        );
        expect(
          resolveOpticalGlassTier(
            requestedTier: OpticalGlassTier.full,
            reduceTransparency: false,
            highContrast: false,
            lowRamDevice: true,
            shaderReady: true,
            nestedInsideGlass: false,
          ).effectiveTier,
          OpticalGlassTier.solid,
        );
        final nested = resolveOpticalGlassTier(
          requestedTier: OpticalGlassTier.full,
          reduceTransparency: false,
          highContrast: false,
          lowRamDevice: false,
          shaderReady: true,
          nestedInsideGlass: true,
        );
        expect(nested.effectiveTier, OpticalGlassTier.solid);
        expect(nested.fallbackReason, 'nested_glass_prevented');
      },
    );

    testWidgets(
      'nested OpticalGlassPane auto-demotes inside OrchestellaGlassGroup',
      (tester) async {
        OpticalGlassResolution? outerResolution;
        OpticalGlassResolution? innerResolution;
        final controller = OrchestellaGlassHostController(
          requestedTier: OpticalGlassTier.light,
        );

        await tester.pumpWidget(
          MaterialApp(
            home: OpticalTheme(
              data: OpticalThemeData.darkDefault(),
              child: OrchestellaGlassHost(
                controller: controller,
                backdrop: const ColoredBox(color: Colors.indigo),
                overlay: Center(
                  child: OpticalGlassPane(
                    tierOverride: OpticalGlassTier.light,
                    onResolvedTier: (r) => outerResolution = r,
                    child: OpticalGlassPane(
                      tierOverride: OpticalGlassTier.light,
                      onResolvedTier: (r) => innerResolution = r,
                      child: const Text('Nested'),
                    ),
                  ),
                ),
              ),
            ),
          ),
        );
        await tester.pump();

        expect(outerResolution?.effectiveTier, OpticalGlassTier.light);
        expect(innerResolution?.effectiveTier, OpticalGlassTier.solid);
        expect(innerResolution?.fallbackReason, 'nested_glass_prevented');
        controller.dispose();
      },
    );

    testWidgets('idle workstation performs zero repeated backdrop captures', (
      tester,
    ) async {
      final controller = OrchestellaGlassHostController(
        requestedTier: OpticalGlassTier.full,
      );
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(
          primaryStatus: InstanceStatus.stopped,
          glassTier: GlassTierValue.full,
        ),
      );

      await tester.pumpWidget(
        OrchestellaFlutterApp(
          bridgeService: bridge,
          glassHostController: controller,
        ),
      );
      await tester.runAsync(() async {
        await controller.ensureShaderLoaded();
        await Future<void>.delayed(const Duration(milliseconds: 60));
      });
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 16));

      final settledCaptures = controller.captureCount;
      expect(settledCaptures, greaterThanOrEqualTo(1));

      // Pump idle frames without scrolling or changing contentVersion.
      for (var i = 0; i < 10; i++) {
        await tester.pump(const Duration(milliseconds: 16));
      }
      expect(controller.captureCount, settledCaptures);
      controller.dispose();
    });

    testWidgets(
      'MediaQuery highContrast forces Solid fallback and performs zero backdrop captures',
      (tester) async {
        final controller = OrchestellaGlassHostController(
          requestedTier: OpticalGlassTier.full,
        );
        OpticalGlassResolution? resolved;

        await tester.pumpWidget(
          MediaQuery(
            data: const MediaQueryData(
              size: Size(412, 892),
              highContrast: true,
            ),
            child: MaterialApp(
              home: OpticalTheme(
                data: OpticalThemeData.darkDefault(),
                child: OrchestellaGlassHost(
                  controller: controller,
                  backdrop: const ColoredBox(color: Colors.blueGrey),
                  overlay: Center(
                    child: OpticalGlassPane(
                      onResolvedTier: (r) => resolved = r,
                      child: const Text('High Contrast'),
                    ),
                  ),
                ),
              ),
            ),
          ),
        );
        await tester.runAsync(() async {
          await controller.ensureShaderLoaded();
          await Future<void>.delayed(const Duration(milliseconds: 50));
        });
        await tester.pump();

        expect(resolved?.effectiveTier, OpticalGlassTier.solid);
        expect(resolved?.fallbackReason, 'high_contrast');
        expect(controller.captureCount, 0);
        controller.dispose();
      },
    );

    testWidgets(
      'Full glass shader renders real refracted backdrop & changes on scroll',
      (tester) async {
        await tester.binding.setSurfaceSize(const Size(412, 892));
        addTearDown(() => tester.binding.setSurfaceSize(null));

        final boundaryKey = GlobalKey();
        final scrollController = ScrollController();
        final hostController = OrchestellaGlassHostController(
          requestedTier: OpticalGlassTier.full,
        );
        OpticalGlassResolution? dockResolution;

        Future<void> pumpAndCaptureScene({
          required bool isDark,
          required bool pureBlack,
          required OpticalGlassTier tier,
          required bool reduceTransparency,
          required String filename,
          double scrollOffset = 0,
        }) async {
          hostController.setRequestedTier(tier);
          final themeData = pureBlack
              ? OpticalThemeData.oledDefault()
              : isDark
              ? OpticalThemeData.darkDefault()
              : OpticalThemeData.lightDefault();

          await tester.pumpWidget(
            RepaintBoundary(
              key: boundaryKey,
              child: MaterialApp(
                debugShowCheckedModeBanner: false,
                theme: themeData.toMaterialTheme(),
                home: OpticalTheme(
                  data: themeData,
                  child: Scaffold(
                    backgroundColor: themeData.background,
                    body: OrchestellaGlassHost(
                      controller: hostController,
                      contentVersion:
                          scrollOffset.round() +
                          (isDark ? 100 : 200) +
                          (pureBlack ? 50 : 0),
                      reduceTransparency: reduceTransparency,
                      backdrop: Stack(
                        fit: StackFit.expand,
                        children: [
                          const OpticalWorkbenchBackdrop(
                            mode: OpticalBackdropMode.wallpaper,
                            previewWallpaperAsset:
                                OrchestellaIconAssets.mascotOriginal,
                          ),
                          ListView(
                            controller: scrollController,
                            padding: const EdgeInsets.fromLTRB(16, 24, 16, 140),
                            children: [
                              for (var i = 0; i < 12; i++)
                                Container(
                                  height: 110,
                                  margin: const EdgeInsets.only(bottom: 14),
                                  decoration: BoxDecoration(
                                    borderRadius: BorderRadius.circular(18),
                                    gradient: LinearGradient(
                                      colors: i.isEven
                                          ? [
                                              themeData.primary,
                                              themeData.accent,
                                            ]
                                          : [
                                              const Color(0xFF4F7E32),
                                              const Color(0xFF9B87C4),
                                            ],
                                    ),
                                  ),
                                  alignment: Alignment.centerLeft,
                                  padding: const EdgeInsets.all(16),
                                  child: Text(
                                    'Optical Stripe #$i · UML/QEMU Backdrop',
                                    style: const TextStyle(
                                      color: Colors.white,
                                      fontSize: 18,
                                      fontWeight: FontWeight.w700,
                                    ),
                                  ),
                                ),
                            ],
                          ),
                        ],
                      ),
                      overlay: Align(
                        alignment: Alignment.bottomCenter,
                        child: Padding(
                          padding: const EdgeInsets.fromLTRB(16, 0, 16, 20),
                          child: OpticalGlassPane(
                            key: const ValueKey('glass_matrix_pane'),
                            tierOverride: tier,
                            onResolvedTier: (r) => dockResolution = r,
                            padding: const EdgeInsets.symmetric(
                              horizontal: 20,
                              vertical: 16,
                            ),
                            child: Row(
                              mainAxisAlignment: MainAxisAlignment.spaceBetween,
                              children: [
                                Text(
                                  'Orchestella · ${tier.name.toUpperCase()}',
                                  style: TextStyle(
                                    color: themeData.text,
                                    fontWeight: FontWeight.w700,
                                  ),
                                ),
                                Text(
                                  reduceTransparency
                                      ? '减透明回退'
                                      : pureBlack
                                      ? 'OLED'
                                      : isDark
                                      ? '深色'
                                      : '浅色',
                                  style: TextStyle(color: themeData.primary),
                                ),
                              ],
                            ),
                          ),
                        ),
                      ),
                    ),
                  ),
                ),
              ),
            ),
          );

          if (scrollOffset > 0 && scrollController.hasClients) {
            scrollController.jumpTo(scrollOffset);
          }

          // Advance the widget clock past the host's content-change debounce.
          // The real-time shader waits below do not advance fake timers.
          await tester.pump(const Duration(milliseconds: 200));
          await tester.runAsync(() async {
            await hostController.ensureShaderLoaded();
            await Future<void>.delayed(const Duration(milliseconds: 50));
          });
          await tester.pump();
          await tester.runAsync(() async {
            await Future<void>.delayed(const Duration(milliseconds: 50));
          });
          await tester.pump();

          // Save PNG evidence for visual inspection.
          await tester.runAsync(() async {
            final boundary =
                boundaryKey.currentContext!.findRenderObject()!
                    as RenderRepaintBoundary;
            final image = await boundary.toImage(pixelRatio: 2.0);
            final byteData = await image.toByteData(
              format: ui.ImageByteFormat.png,
            );
            image.dispose();
            if (byteData != null) {
              final dir = Directory(_evidenceDir);
              dir.createSync(recursive: true);
              File('${dir.path}${Platform.pathSeparator}$filename')
                  .writeAsBytesSync(byteData.buffer.asUint8List());
            }
          });
        }

        // 1. Full glass fixed vs scrolled (proves real backdrop sampling changes pixels)
        await pumpAndCaptureScene(
          isDark: true,
          pureBlack: false,
          tier: OpticalGlassTier.full,
          reduceTransparency: false,
          filename: 'glass_dark_full_fixed.png',
          scrollOffset: 0,
        );
        expect(hostController.shaderReady, isTrue);
        expect(dockResolution?.effectiveTier, OpticalGlassTier.full);

        final fixedPixels = await tester.runAsync(() async {
          final paneRo = tester.renderObject<RenderRepaintBoundary>(
            find
                .descendant(
                  of: find.byKey(const ValueKey('glass_matrix_pane')),
                  matching: find.byType(RepaintBoundary),
                )
                .first,
          );
          final img = await paneRo.toImage(pixelRatio: 1.0);
          final bytes = await img.toByteData(
            format: ui.ImageByteFormat.rawRgba,
          );
          img.dispose();
          return bytes!.buffer.asUint8List();
        });

        await pumpAndCaptureScene(
          isDark: true,
          pureBlack: false,
          tier: OpticalGlassTier.full,
          reduceTransparency: false,
          filename: 'glass_dark_full_scrolled.png',
          scrollOffset: 135,
        );

        final scrolledPixels = await tester.runAsync(() async {
          final paneRo = tester.renderObject<RenderRepaintBoundary>(
            find
                .descendant(
                  of: find.byKey(const ValueKey('glass_matrix_pane')),
                  matching: find.byType(RepaintBoundary),
                )
                .first,
          );
          final img = await paneRo.toImage(pixelRatio: 1.0);
          final bytes = await img.toByteData(
            format: ui.ImageByteFormat.rawRgba,
          );
          img.dispose();
          return bytes!.buffer.asUint8List();
        });

        var changedBytes = 0;
        for (
          var i = 0;
          i < fixedPixels!.length && i < scrolledPixels!.length;
          i++
        ) {
          if ((fixedPixels[i] - scrolledPixels[i]).abs() > 4) {
            changedBytes++;
          }
        }
        expect(
          changedBytes,
          greaterThan(500),
          reason: 'Full glass must visually change when background scrolls behind it',
        );

        // 2. Light tier, Solid fallback, OLED, Light theme, Reduce Transparency
        await pumpAndCaptureScene(
          isDark: true,
          pureBlack: false,
          tier: OpticalGlassTier.light,
          reduceTransparency: false,
          filename: 'glass_dark_light_tier.png',
          scrollOffset: 135,
        );
        expect(dockResolution?.effectiveTier, OpticalGlassTier.light);

        await pumpAndCaptureScene(
          isDark: true,
          pureBlack: false,
          tier: OpticalGlassTier.solid,
          reduceTransparency: false,
          filename: 'glass_dark_solid_fallback.png',
          scrollOffset: 135,
        );
        expect(dockResolution?.effectiveTier, OpticalGlassTier.solid);

        await pumpAndCaptureScene(
          isDark: true,
          pureBlack: true,
          tier: OpticalGlassTier.full,
          reduceTransparency: false,
          filename: 'glass_oled_full.png',
          scrollOffset: 135,
        );
        expect(dockResolution?.effectiveTier, OpticalGlassTier.full);

        await pumpAndCaptureScene(
          isDark: false,
          pureBlack: false,
          tier: OpticalGlassTier.full,
          reduceTransparency: false,
          filename: 'glass_light_theme_full.png',
          scrollOffset: 135,
        );
        expect(dockResolution?.effectiveTier, OpticalGlassTier.full);

        await pumpAndCaptureScene(
          isDark: false,
          pureBlack: false,
          tier: OpticalGlassTier.full,
          reduceTransparency: true,
          filename: 'glass_light_reduce_transparency_solid.png',
          scrollOffset: 135,
        );
        expect(dockResolution?.effectiveTier, OpticalGlassTier.solid);
        expect(dockResolution?.fallbackReason, 'reduce_transparency');

        scrollController.dispose();
        hostController.dispose();
      },
    );
  });
}
