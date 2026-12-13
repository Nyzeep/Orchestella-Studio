import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/data/bridge/orchestella_bridge.g.dart';
import 'package:orchestella_flutter/ui/core/icons/orchestella_icons.dart';
import 'package:orchestella_flutter/ui/core/motion/contour_sweep_arc.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/features/workstation/workstation_screen.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../helpers/fake_workspace_bridge.dart';

void main() {
  Finder surface(Finder button) =>
      find.descendant(of: button, matching: find.byType(prism.PressSurface));

  void centered(WidgetTester tester, Finder button, Finder icon, Finder label) {
    final glyph = tester.getRect(find.descendant(of: button, matching: icon));
    final text = tester.getRect(find.descendant(of: button, matching: label));
    final center = tester.getCenter(button);
    expect(
      (glyph.expandToInclude(text).center - center).distance,
      lessThan(.1),
    );
    expect(glyph.center.dy, closeTo(text.center.dy, .1));
  }

  testWidgets('diagnostics is a filled CTA and follows live card radius', (
    tester,
  ) async {
    await tester.binding.setSurfaceSize(const Size(320, 800));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    final sample = buildSampleSnapshot(
      primaryStatus: InstanceStatus.disconnected,
      reduceMotion: true,
    );
    await tester.pumpWidget(
      OrchestellaFlutterApp(
        bridgeService: FakeWorkspaceBridgeService(initialSnapshot: sample),
      ),
    );
    await tester.pumpAndSettle();
    final vm = tester
        .widget<WorkstationScreen>(find.byType(WorkstationScreen))
        .viewModel;
    final button = find.byKey(const ValueKey('primary_cta_btn'));
    for (final radius in [8, 24]) {
      await vm.setCornerRadiusDp(radius);
      await tester.pumpAndSettle();
      final theme = OpticalTheme.of(tester.element(button));
      final face = tester.widget<prism.PressSurface>(surface(button));
      final expected = BorderRadius.circular(radius.toDouble());
      expect(face.fill, theme.signal);
      expect(face.fill.a, 1);
      expect(face.side, BorderSide.none);
      expect((face.shape as RoundedRectangleBorder).borderRadius, expected);
      expect(
        tester
            .widget<ContourSweepArc>(
              find.byKey(const ValueKey('primary_contour_arc')),
            )
            .borderRadius,
        radius,
      );
      expect(
        tester
            .widgetList<ClipRRect>(
              find.ancestor(of: button, matching: find.byType(ClipRRect)),
            )
            .map((clip) => clip.borderRadius),
        contains(expected),
      );
      centered(
        tester,
        button,
        find.byType(OrchestellaIcon),
        find.text('查看状态与诊断'),
      );
    }
    expect(tester.takeException(), isNull);
  });

  for (final direction in TextDirection.values) {
    testWidgets(
      'icon and label groups centered with opaque tonal secondary plates ($direction)',
      (tester) async {
        final theme = OpticalThemeData.darkDefault();
        const icon = Icon(Icons.info, size: 18);
        const label = Text('检查状态');
        await tester.pumpWidget(
          MaterialApp(
            theme: theme.toMaterialTheme(),
            home: Directionality(
              textDirection: direction,
              child: OpticalTheme(
                data: theme,
                child: prism.Theme(
                  data: theme.prismTheme,
                  child: prism.ButtonTheme(
                    data: theme.prismButtons,
                    child: Material(
                      child: Center(
                        child: SizedBox(
                          width: 210,
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.stretch,
                            children: [
                              prism.FilledButton.icon(
                                key: const ValueKey(0),
                                onPressed: () {},
                                icon: icon,
                                label: label,
                              ),
                              prism.OutlinedButton.icon(
                                key: const ValueKey(1),
                                onPressed: () {},
                                icon: icon,
                                label: label,
                              ),
                              prism.TextButton.icon(
                                key: const ValueKey(2),
                                onPressed: () {},
                                icon: icon,
                                label: label,
                              ),
                              OutlinedButton.icon(
                                key: const ValueKey(3),
                                onPressed: () {},
                                icon: icon,
                                label: label,
                              ),
                              FilledButton.icon(
                                key: const ValueKey(4),
                                onPressed: () {},
                                icon: icon,
                                label: label,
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
        Finder button(int i) => find.byKey(ValueKey(i));
        for (var i = 0; i < 5; i++) {
          centered(tester, button(i), find.byType(Icon), find.text('检查状态'));
        }
        final secondary = tester.widget<prism.PressSurface>(surface(button(1)));
        expect(secondary.side, BorderSide.none);
        expect(secondary.fill, theme.tonalAction);
        expect(secondary.fill.a, 1);
        final material = tester.widget<Material>(
          find.descendant(of: button(3), matching: find.byType(Material)),
        );
        expect(material.color, theme.tonalAction);
        expect(
          (material.shape as RoundedRectangleBorder).side,
          BorderSide.none,
        );
        expect(find.byType(prism.LiquidGlass), findsNothing);
        expect(tester.takeException(), isNull);
      },
    );
  }
}
