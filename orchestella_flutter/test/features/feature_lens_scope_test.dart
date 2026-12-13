import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/ui/core/glass/optical_feature_lens.dart';
import 'package:orchestella_flutter/ui/core/surfaces/optical_surface_card.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';

import '../helpers/workspace_finder.dart';
import '../helpers/fake_workspace_bridge.dart';
import '../helpers/test_font_loader.dart';

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await ensureReadableTestFonts();
  });

  testWidgets(
    'feature is mounted synchronously and never samples without a host',
    (tester) async {
      await tester.pumpWidget(
        MaterialApp(
          home: OpticalTheme(
            data: OpticalThemeData.darkDefault(),
            child: const Center(
              child: SizedBox(
                width: 374,
                height: 220,
                child: OpticalSurfaceCard(
                  emphasized: true,
                  heroHighlight: true,
                  child: Text('Active session'),
                ),
              ),
            ),
          ),
        ),
      );
      expect(find.byType(OpticalFeatureLens), findsOneWidget);
      expect(find.byType(prism.LiquidGlass), findsNothing);
    },
  );

  testWidgets('feature optics share a single Prism host on every route', (
    tester,
  ) async {
    await tester.binding.setSurfaceSize(const Size(412, 892));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    final bridge = FakeWorkspaceBridgeService(
      initialSnapshot: buildSampleSnapshot(
        themeId: 'everforest',
        reduceMotion: true,
      ),
    );
    await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
    await tester.pumpAndSettle();
    Finder id(String name) => workspaceTarget(name);
    Future<void> tap(String name) async {
      await Scrollable.ensureVisible(tester.element(id(name)), alignment: .5);
      await tester.pumpAndSettle();
      await tester.tap(id(name));
      await tester.pumpAndSettle();
    }

    void check(String page, {bool session = false, bool requireLens = true}) {
      final lenses = tester
          .widgetList<OpticalFeatureLens>(find.byType(OpticalFeatureLens))
          .toList();
      if (requireLens) expect(lenses, isNotEmpty, reason: page);
      expect(find.byType(prism.LiquidGlassHost), findsOneWidget);
      expect(find.byType(prism.PrismScaffold), findsOneWidget);
      if (session) expect(id('primary_cta_btn'), findsOneWidget);
    }

    check('workstation', session: true);
    await tap('workstation_theme_studio_btn');
    await tap('studio_tab_material');
    expect(id('studio_workstation_mini_preview'), findsOneWidget);
    check('studio preview');
    await tap('theme_studio_back_btn');
    check('return from studio', session: true);
    await tap('dock_item_distros');
    check('distros');
    await tap('dock_item_config');
    check('settings');
    await tap('settings_nav_about');
    check('about');
    await tap('about_back_btn');
    check('settings after back');
    await tap('dock_item_instances');
    check('instances', requireLens: false);
    await tap('dock_item_hardware');
    check('hardware', requireLens: false);
    await tap('dock_item_workstation');
    check('return from hardware', session: true);
    expect(bridge.legacyRouteCalls, isEmpty);
    expect(tester.takeException(), isNull);
  });
}
