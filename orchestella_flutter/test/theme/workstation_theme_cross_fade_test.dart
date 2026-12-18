import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:orchestella_flutter/ui/core/theme/workstation_theme_cross_fade.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

const _newThemeContent = ValueKey('new_theme_content');

Widget _frame({
  required bool dark,
  Size logicalSize = const Size(180, 100),
  double ratio = 1,
  bool reduceMotion = false,
}) => MediaQuery(
  data: MediaQueryData(devicePixelRatio: ratio),
  child: Directionality(
    textDirection: TextDirection.ltr,
    child: Center(
      child: SizedBox.fromSize(
        size: logicalSize,
        child: WorkstationThemeCrossFade(
          theme: prism.ThemeData(
            brightness: dark ? Brightness.dark : Brightness.light,
          ),
          animationsDisabled: reduceMotion,
          child: ColoredBox(
            key: dark ? null : _newThemeContent,
            color: dark ? const Color(0xFF222222) : const Color(0xFFeeeeee),
          ),
        ),
      ),
    ),
  ),
);

void main() {
  testWidgets('empty and zero-pixel snapshots fall back to the live theme', (
    tester,
  ) async {
    for (final (size, ratio) in [
      (const Size(0, 100), 1.0),
      (const Size(180, 0), 1.0),
      (const Size(180, 100), 0.0),
    ]) {
      await tester.pumpWidget(const SizedBox.shrink());
      await tester.pumpWidget(
        _frame(dark: true, logicalSize: size, ratio: ratio),
      );
      await tester.pumpWidget(
        _frame(dark: false, logicalSize: size, ratio: ratio),
      );

      expect(tester.takeException(), isNull);
      expect(tester.binding.transientCallbackCount, 0);
      expect(find.byKey(_newThemeContent), findsOneWidget);
    }
  });

  testWidgets(
    'painted positive viewport still crossfades toward the live theme',
    (tester) async {
      await tester.pumpWidget(_frame(dark: true));
      await tester.pumpWidget(_frame(dark: false));

      expect(tester.takeException(), isNull);
      expect(tester.binding.transientCallbackCount, greaterThan(0));
      expect(find.byKey(_newThemeContent), findsOneWidget);

      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);
      expect(tester.binding.transientCallbackCount, 0);
    },
  );

  testWidgets('reduced motion applies the new theme without a snapshot tick', (
    tester,
  ) async {
    await tester.pumpWidget(_frame(dark: true));
    await tester.pumpWidget(_frame(dark: false, reduceMotion: true));

    expect(tester.takeException(), isNull);
    expect(tester.binding.transientCallbackCount, 0);
    expect(find.byKey(_newThemeContent), findsOneWidget);
  });
}
