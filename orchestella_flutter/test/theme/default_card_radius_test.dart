import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/features/shared/session_commands.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../helpers/fake_workspace_bridge.dart';

void main() {
  test('stock and glass actions use the 24dp theme default', () {
    final fresh = OpticalThemeData.fromTokens(
      buildThemeTokens(cornerRadiusDp: -1),
    );
    expect(fresh.cardCornerRadius, 24);
    expect(fresh.cornerRadius, 24);
    expect(fresh.prismButtons.filled!.shape, fresh.roundedActionShape);
    expect(fresh.prismButtons.icon!.minimumSize, const Size.square(48));
    expect(SessionCommands.style(fresh).shape, fresh.roundedActionShape);
    expect(
      fresh.toMaterialTheme().filledButtonTheme.style!.shape!.resolve({}),
      fresh.roundedActionShape,
    );
    expect(OpticalThemeData.darkDefault().cardCornerRadius, 24);
  });

  test('an explicit 16dp or other selected radius is not enlarged', () {
    for (final dp in [0, 8, 12, 16, 18, 20, 24]) {
      final theme = OpticalThemeData.fromTokens(
        buildThemeTokens(cornerRadiusDp: dp),
      );
      expect(theme.cardCornerRadius, dp.toDouble());
      expect(theme.cornerRadius, dp.toDouble());
      expect(
        (theme.prismButtons.filled!.shape! as RoundedRectangleBorder)
            .borderRadius,
        BorderRadius.circular(dp.toDouble()),
      );
    }
  });

  testWidgets(
    'action faces have sheen without a stroke; only presses capture',
    (tester) async {
      final theme = OpticalThemeData.darkDefault();
      final style = theme.prismButtons.filled!;
      expect(theme.prismButtons.icon!.backgroundBuilder, isNotNull);
      expect(theme.prismButtons.outlined!.backgroundBuilder, isNotNull);
      expect(theme.prismButtons.text!.backgroundBuilder, isNull);
      const faceKey = ValueKey('glass-action-face');
      Future<void> render(Set<WidgetState> states, {bool reduced = false}) =>
          tester.pumpWidget(
            MaterialApp(
              home: OpticalTheme(
                data: theme,
                reduceMotion: reduced,
                child: prism.Theme(
                  data: theme.prismTheme,
                  child: prism.LiquidGlassScope(
                    enabled: true,
                    quality: prism.LiquidGlassQuality.ultra,
                    child: Center(
                      child: KeyedSubtree(
                        key: faceKey,
                        child: Builder(
                          builder: (context) => style.backgroundBuilder!(
                            context,
                            states,
                            const SizedBox.square(dimension: 48),
                          ),
                        ),
                      ),
                    ),
                  ),
                ),
              ),
            ),
          );
      final face = find.descendant(
        of: find.byKey(faceKey),
        matching: find.byType(DecoratedBox),
      );
      await render({});
      expect(face, findsOneWidget);
      final decoration =
          tester.widget<DecoratedBox>(face).decoration as BoxDecoration;
      expect(decoration.border, isNull);
      expect(decoration.gradient, isA<LinearGradient>());
      expect(find.byType(prism.LiquidGlass), findsNothing);
      await render({WidgetState.pressed});
      expect(find.byType(prism.LiquidGlass), findsOneWidget);
      await render({WidgetState.pressed}, reduced: true);
      expect(find.byType(prism.LiquidGlass), findsNothing);
      expect(face, findsOneWidget);
      await render({WidgetState.disabled});
      expect(face, findsNothing);
    },
  );
}
