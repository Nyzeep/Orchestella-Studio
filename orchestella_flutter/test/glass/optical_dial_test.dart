import 'dart:math' as math;
import 'dart:ui' as ui;

import 'package:flutter/rendering.dart' show RenderRepaintBoundary;
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/ui/core/surfaces/optical_dial.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';

void main() {
  testWidgets(
    'resource dial starts at twelve and distinguishes missing from zero',
    (tester) async {
      final boundary = GlobalKey();
      const canvas = Color(0xff000000);
      const used = Color(0xffffffff);
      const unused = Color(0xff747474);
      final theme = OpticalThemeData.darkDefault();

      Future<void> draw(double? reading) async {
        await tester.pumpWidget(
          MaterialApp(
            home: Center(
              child: OpticalTheme(
                data: theme,
                reduceMotion: true,
                child: RepaintBoundary(
                  key: boundary,
                  child: ColoredBox(
                    color: canvas,
                    child: SizedBox.square(
                      dimension: 120,
                      child: OpticalDial(
                        fraction: reading,
                        color: used,
                        track: unused,
                        child: const SizedBox.shrink(),
                      ),
                    ),
                  ),
                ),
              ),
            ),
          ),
        );
        await tester.pumpAndSettle();
      }

      Future<List<int>> pixels(List<int> degrees) async =>
          (await tester.runAsync(() async {
            final box =
                boundary.currentContext!.findRenderObject()!
                    as RenderRepaintBoundary;
            final image = await box.toImage(pixelRatio: 2);
            try {
              final data = (await image.toByteData(
                format: ui.ImageByteFormat.rawRgba,
              ))!;
              return [
                for (final deg in degrees)
                  (() {
                    final angle = deg * math.pi / 180;
                    final point =
                        const Offset(120, 120) +
                        Offset.fromDirection(angle, 103);
                    return data.getUint8(
                      (point.dy.round() * image.width + point.dx.round()) * 4,
                    );
                  })(),
              ];
            } finally {
              image.dispose();
            }
          }))!;

      await draw(.5);
      final half = await pixels([180, 260, 300, 75]);
      expect(half, [
        closeTo(116, 6),
        closeTo(116, 6),
        greaterThan(245),
        greaterThan(245),
      ]);
      await draw(0);
      expect(await pixels([180, 300, 75]), everyElement(closeTo(116, 6)));
      await draw(1);
      expect(await pixels([180, 300, 75]), everyElement(greaterThan(245)));
      await draw(null);
      expect(await pixels([180, 300, 75]), [0, 0, 0]);
      await draw(double.nan);
      expect(await pixels([180, 300, 75]), [0, 0, 0]);
      expect(tester.takeException(), isNull);
    },
  );
}
