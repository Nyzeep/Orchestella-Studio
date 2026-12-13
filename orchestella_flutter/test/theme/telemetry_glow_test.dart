import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/app.dart';
import 'package:orchestella_flutter/ui/core/glass/prism_controls.dart';
import 'package:orchestella_flutter/ui/core/surfaces/optical_dial.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/features/workstation/workstation_screen.dart';

import '../helpers/fake_workspace_bridge.dart';
import '../helpers/workspace_finder.dart';

void main() {
  test('only normal measurements use the configurable glow', () {
    for (final dark in [true, false]) {
      final base = OpticalThemeData.fromTokens(buildThemeTokens(isDark: dark));
      expect(base.telemetryGlowSeed, base.accent);
      final custom = OpticalThemeData.fromTokens(
        buildThemeTokens(
          isDark: dark,
          telemetryGlowArgb: dark ? 0xFF000000 : 0xFFFFFFFF,
        ),
      );
      expect(custom.telemetryGlowSeed, dark ? Colors.black : Colors.white);
      expect(
        OpticalThemeData.contrastRatio(
          custom.telemetryGlow,
          dark ? custom.surfaceRaised : custom.surfaceLow,
        ),
        greaterThanOrEqualTo(3),
      );
      expect(custom.utilization(.74), custom.telemetryGlow);
      expect(custom.utilization(.75), base.utilization(.75));
      expect(custom.utilization(.9), base.utilization(.9));
      expect(custom.statusRunning, base.statusRunning);
      expect(custom.statusBusy, base.statusBusy);
      expect(custom.statusError, base.statusError);
      expect(custom.primary, base.primary);
    }
  });

  testWidgets(
    'studio saves, previews and clears glow in the real workspace flow',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(412, 892));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final bridge = FakeWorkspaceBridgeService(
        initialSnapshot: buildSampleSnapshot(reduceMotion: true),
      );
      await tester.pumpWidget(OrchestellaFlutterApp(bridgeService: bridge));
      await tester.pumpAndSettle();

      final vm = tester
          .widget<WorkstationScreen>(find.byType(WorkstationScreen))
          .viewModel;
      final core = workspaceTarget('cpu_core_0').first;
      Color? coreColor() =>
          (tester.widget<DecoratedBox>(core).decoration as BoxDecoration).color;
      expect(coreColor(), vm.opticalTheme.telemetryGlow);
      await tester.tap(workspaceTarget('workstation_theme_studio_btn'));
      await tester.pumpAndSettle();
      await tester.tap(workspaceTarget('studio_tab_accent'));
      await tester.pumpAndSettle();

      final follow = workspaceTarget('telemetry_glow_follow');
      final preview = workspaceTarget('telemetry_glow_preview');
      final hex = workspaceTarget('telemetry_glow_hex_input');
      final apply = workspaceTarget('telemetry_glow_hex_apply');
      bool following() => tester.widget<PreferenceChoice>(follow).selected;
      Future<void> reveal(Finder target) async {
        await tester.ensureVisible(target);
        await tester.pumpAndSettle();
      }

      expect(following(), isTrue);
      await reveal(hex);
      final semantics = tester.ensureSemantics();
      try {
        await tester.pump();
        expect(find.bySemanticsLabel(RegExp('遥测发光色，六位十六进制颜色')), findsOneWidget);
        expect(find.bySemanticsLabel(RegExp('应用遥测发光色')), findsOneWidget);
      } finally {
        semantics.dispose();
      }
      await tester.enterText(hex, 'FF79G6');
      await reveal(apply);
      await tester.tap(apply);
      await tester.pumpAndSettle();
      expect(bridge.telemetryGlowCalls, isEmpty);

      await tester.enterText(hex, '#FF79C6');
      await reveal(apply);
      await tester.tap(apply);
      await tester.pumpAndSettle();
      expect(bridge.telemetryGlowCalls, [0xFFFF79C6]);
      expect(bridge.currentSnapshot.theme.telemetryGlowArgb, 0xFFFF79C6);
      expect(following(), isFalse);
      expect(
        tester.widget<OpticalMeter>(preview).color,
        vm.opticalTheme.telemetryGlow,
      );
      expect(vm.opticalTheme.telemetryGlow, const Color(0xFFFF79C6));
      await tester.tap(workspaceTarget('theme_studio_back_btn'));
      await tester.pumpAndSettle();
      expect(coreColor(), const Color(0xFFFF79C6));
      await tester.tap(workspaceTarget('workstation_theme_studio_btn'));
      await tester.pumpAndSettle();
      await tester.tap(workspaceTarget('studio_tab_accent'));
      await tester.pumpAndSettle();
      expect(following(), isFalse);

      final before = vm.opticalTheme.telemetryGlowSeed;
      await vm.setThemeId('mascot-light');
      await tester.pumpAndSettle();
      expect(vm.opticalTheme.telemetryGlowSeed, before);
      await reveal(follow);
      await tester.tap(follow);
      await tester.pumpAndSettle();
      expect(bridge.telemetryGlowCalls, [0xFFFF79C6, null]);
      expect(vm.opticalTheme.telemetryGlowSeed, vm.opticalTheme.accent);
      expect(following(), isTrue);
      expect(tester.takeException(), isNull);
    },
  );
}
