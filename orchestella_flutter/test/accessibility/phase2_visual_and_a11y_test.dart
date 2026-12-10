import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/rendering.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_host.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_glass_tier.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

Future<void> _exportPng(
  WidgetTester tester,
  GlobalKey boundaryKey,
  String filename,
) async {
  final outDir = Platform.environment['ORCHESTELLA_PHASE2_EVIDENCE_DIR'];
  if (outDir == null || outDir.isEmpty) return;
  await tester.runAsync(() async {
    final boundary =
        boundaryKey.currentContext!.findRenderObject()!
            as RenderRepaintBoundary;
    final image = await boundary.toImage(pixelRatio: 2.0);
    final bytes = await image.toByteData(format: ui.ImageByteFormat.png);
    image.dispose();
    if (bytes != null) {
      final dir = Directory(outDir);
      dir.createSync(recursive: true);
      File('${dir.path}${Platform.pathSeparator}$filename')
          .writeAsBytesSync(bytes.buffer.asUint8List());
    }
  });
}

Future<void> _pumpWithGlass(
  WidgetTester tester,
  OrchestellaGlassHostController glassController,
) async {
  await tester.pumpAndSettle();
  await tester.runAsync(() async {
    await glassController.ensureShaderLoaded();
    await Future<void>.delayed(const Duration(milliseconds: 50));
  });
  await tester.pump();
  await tester.runAsync(() async {
    await Future<void>.delayed(const Duration(milliseconds: 40));
  });
  await tester.pump();
}

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  group(
    'Phase 2D: Accessibility, Extreme Viewports & Impeller Visual Evidence',
    () {
      testWidgets(
        'InstancesScreen at 320dp @ 200% text scale has zero overflow and >=48dp touch targets',
        (tester) async {
          await tester.binding.setSurfaceSize(const Size(320, 680));
          addTearDown(() => tester.binding.setSurfaceSize(null));

          final boundaryKey = GlobalKey();
          final glassController = OrchestellaGlassHostController(
            requestedTier: OpticalGlassTier.full,
          );
          addTearDown(glassController.dispose);

          final bridge = FakeWorkspaceBridgeService(
            initialSnapshot: buildSampleSnapshot(
              themeId: 'mascot-dark',
              isDark: true,
              glassTier: GlassTierValue.full,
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
                child: OrchestellaFlutterApp(
                  bridgeService: bridge,
                  glassHostController: glassController,
                ),
              ),
            ),
          );
          await tester.pumpAndSettle();
          await tester.tap(find.byKey(const ValueKey('dock_item_instances')));
          await _pumpWithGlass(tester, glassController);

          expect(tester.takeException(), isNull);
          for (final key in const [
            ValueKey('instances_create_btn'),
            ValueKey('instances_refresh_btn'),
            ValueKey('instances_filter_all'),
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
          await _exportPng(
            tester,
            boundaryKey,
            'instances_320dp_200pct_dark.png',
          );
        },
      );

      testWidgets(
        'Native installation handoff at 640x360 has no overflow, 48dp actions and back',
        (tester) async {
          await tester.binding.setSurfaceSize(const Size(640, 360));
          addTearDown(() => tester.binding.setSurfaceSize(null));

          final boundaryKey = GlobalKey();
          final bridge = FakeWorkspaceBridgeService(
            initialSnapshot: buildSampleSnapshot(
              themeId: 'mascot-dark',
              isDark: true,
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
          await tester.tap(find.byKey(const ValueKey('dock_item_distros')));
          await tester.pumpAndSettle();
          await tester.tap(
            find.byKey(const ValueKey('distros_open_wizard_btn')),
          );
          await tester.pumpAndSettle();
          await tester.ensureVisible(
            find.byKey(const ValueKey('wizard_native_install')),
          );
          await tester.pumpAndSettle();
          expect(tester.takeException(), isNull);
          for (final key in const [
            ValueKey('wizard_native_install'),
            ValueKey('wizard_back_btn'),
          ]) {
            final size = tester.getSize(find.byKey(key));
            expect(
              size.height,
              greaterThanOrEqualTo(48.0),
              reason: '$key height < 48dp',
            );
          }
          await _exportPng(
            tester,
            boundaryKey,
            'wizard_landscape_640x360_dark.png',
          );

          // Returning from the pre-install screen preserves the catalog route.
          await tester.tap(find.byKey(const ValueKey('wizard_back_btn')));
          await tester.pumpAndSettle();
          expect(
            find.byKey(const ValueKey('shell_distros_screen')),
            findsOneWidget,
          );
        },
      );

      testWidgets(
        'Export Phase 2 Impeller PNG evidence across all migrated screens (Dark & Light)',
        (tester) async {
          await tester.binding.setSurfaceSize(const Size(412, 892));
          addTearDown(() => tester.binding.setSurfaceSize(null));

          Future<void> captureScene({
            required String filename,
            required bool isDark,
            required Future<void> Function(WidgetTester tester) navigate,
          }) async {
            final boundaryKey = GlobalKey();
            final glassController = OrchestellaGlassHostController(
              requestedTier: OpticalGlassTier.full,
            );
            final bridge = FakeWorkspaceBridgeService(
              initialSnapshot: buildSampleSnapshot(
                themeId: isDark ? 'mascot-dark' : 'mascot-light',
                isDark: isDark,
                glassTier: GlassTierValue.full,
                reduceMotion: true,
              ),
            );
            await tester.pumpWidget(
              RepaintBoundary(
                key: boundaryKey,
                child: OrchestellaFlutterApp(
                  key: ValueKey(filename),
                  bridgeService: bridge,
                  glassHostController: glassController,
                ),
              ),
            );
            await tester.pumpAndSettle();
            await navigate(tester);
            await _pumpWithGlass(tester, glassController);
            expect(
              tester.takeException(),
              isNull,
              reason: 'Exception on $filename',
            );
            await _exportPng(tester, boundaryKey, filename);
            glassController.dispose();
          }

          await captureScene(
            filename: 'instances_dark_412x892.png',
            isDark: true,
            navigate: (t) async {
              await t.tap(find.byKey(const ValueKey('dock_item_instances')));
            },
          );
          await captureScene(
            filename: 'instances_light_412x892.png',
            isDark: false,
            navigate: (t) async {
              await t.tap(find.byKey(const ValueKey('dock_item_instances')));
            },
          );
          await captureScene(
            filename: 'instance_detail_dark_412x892.png',
            isDark: true,
            navigate: (t) async {
              await t.tap(find.byKey(const ValueKey('dock_item_instances')));
              await t.pumpAndSettle();
              await t.tap(
                find.byKey(const ValueKey('instance_detail_btn_inst-ubuntu')),
              );
            },
          );
          await captureScene(
            filename: 'hardware_connections_dark_412x892.png',
            isDark: true,
            navigate: (t) async {
              await t.tap(find.byKey(const ValueKey('dock_item_hardware')));
            },
          );
          await captureScene(
            filename: 'distros_dark_412x892.png',
            isDark: true,
            navigate: (t) async {
              await t.tap(find.byKey(const ValueKey('dock_item_distros')));
            },
          );
          await captureScene(
            filename: 'wizard_native_handoff_dark_412x892.png',
            isDark: true,
            navigate: (t) async {
              await t.tap(find.byKey(const ValueKey('dock_item_distros')));
              await t.pumpAndSettle();
              await t.tap(
                find.byKey(const ValueKey('distros_open_wizard_btn')),
              );
              await t.pumpAndSettle();
              await t.ensureVisible(
                find.byKey(const ValueKey('wizard_native_install')),
              );
            },
          );
          await captureScene(
            filename: 'settings_hub_dark_412x892.png',
            isDark: true,
            navigate: (t) async {
              await t.tap(find.byKey(const ValueKey('dock_item_config')));
            },
          );
          await captureScene(
            filename: 'settings_hub_light_412x892.png',
            isDark: false,
            navigate: (t) async {
              await t.tap(find.byKey(const ValueKey('dock_item_config')));
            },
          );
          await captureScene(
            filename: 'log_viewer_dark_412x892.png',
            isDark: true,
            navigate: (t) async {
              await t.tap(find.byKey(const ValueKey('dock_item_config')));
              await t.pumpAndSettle();
              await t.drag(
                find.byKey(const ValueKey('settings_hub_scroll_view')),
                const Offset(0, -350),
              );
              await t.pumpAndSettle();
              await t.tap(find.byKey(const ValueKey('settings_nav_logs')));
            },
          );
        },
      );
    },
  );
}
