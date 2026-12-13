import 'dart:math' as math;

import 'package:flutter/rendering.dart';
import 'package:flutter_svg/flutter_svg.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/ui/core/icons/orchestella_icon_assets.g.dart';
import 'package:orchestella_flutter/ui/core/icons/orchestella_icons.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/core/theme/theme_catalog.dart';

const actions = [
  OrchestellaIconAssets.icOePalette,
  OrchestellaIconAssets.icOeRefresh,
  OrchestellaIconAssets.icOeTools,
  OrchestellaIconAssets.icSymTerminal,
  OrchestellaIconAssets.icSymRocket,
  OrchestellaIconAssets.icSymRestartAlt,
  OrchestellaIconAssets.icOeEngine,
  OrchestellaIconAssets.icOeSsh,
  OrchestellaIconAssets.icOePort,
  OrchestellaGlyphs.features,
  OrchestellaGlyphs.editor,
  OrchestellaIconAssets.icSymContentCopy,
  OrchestellaIconAssets.icSymDelete,
  OrchestellaIconAssets.icSymPin,
  OrchestellaIconAssets.icSymTune,
  OrchestellaIconAssets.icSymWarning,
  OrchestellaIconAssets.icOeExport,
  OrchestellaIconAssets.icSymBolt,
];

const dock = [
  OrchestellaIconAssets.icSymDesktopWindows,
  OrchestellaIconAssets.icSymStorage,
  OrchestellaIconAssets.icSymMemory,
  OrchestellaIconAssets.icSymGlobe,
  OrchestellaIconAssets.icSymSettings,
];

void main() {
  test('optical grades share a silhouette, leaving distro marks untouched', () {
    final drawings = <String>{};
    for (final id in [...actions, ...dock]) {
      final regular = OrchestellaGlyphs.svgFor(id)!;
      final small = OrchestellaGlyphs.svgFor(id, size: 16)!;
      expect(drawings.add(regular), isTrue, reason: id);
      expect(regular, contains('stroke="currentColor"'));
      expect(regular, isNot(contains('filter=')));
      expect(
        small.replaceAll('stroke-width="2.15"', 'stroke-width="1.9"'),
        regular,
      );
    }
    expect(
      OrchestellaGlyphs.svgFor(OrchestellaIconAssets.oe3DistroUbuntu),
      isNull,
    );
  });

  test('normal and selected inks remain legible in each shipped preset', () {
    for (final preset in OrchestellaThemeCatalog.presets) {
      final t = OpticalThemeData.fromPreset(preset);
      final ratio = OpticalThemeData.contrastRatio;
      expect(ratio(t.bubbleInk, t.bubble), greaterThanOrEqualTo(4.5));
      expect(ratio(t.activeInk, t.activeFill), greaterThanOrEqualTo(4.5));
    }
  });

  testWidgets('single-ink SVGs rasterize without filters or clipped edges', (
    tester,
  ) async {
    const ids = [...actions, ...dock];
    const sizes = [16, 20, 23];
    const cell = 32;
    final ink = OpticalThemeData.darkDefault().activeInk;
    final boundary = GlobalKey();
    await tester.pumpWidget(
      Directionality(
        textDirection: TextDirection.ltr,
        child: Center(
          child: RepaintBoundary(
            key: boundary,
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                for (final size in sizes)
                  Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      for (final id in ids)
                        SizedBox.square(
                          dimension: cell.toDouble(),
                          child: Center(
                            child: OrchestellaIcon(
                              id,
                              color: ink,
                              size: size.toDouble(),
                            ),
                          ),
                        ),
                    ],
                  ),
              ],
            ),
          ),
        ),
      ),
    );
    await tester.pumpAndSettle();
    final pictures = tester.widgetList<SvgPicture>(find.byType(SvgPicture));
    expect(pictures.length, sizes.length * ids.length);
    for (final svg in pictures) {
      expect(svg.colorFilter, isNull);
      expect(svg.bytesLoader, isA<SvgStringLoader>());
      expect((svg.bytesLoader as SvgStringLoader).theme?.currentColor, ink);
    }
    final box =
        boundary.currentContext!.findRenderObject()! as RenderRepaintBoundary;
    final pixels = await tester.runAsync(() async {
      final image = await box.toImage();
      try {
        return (await image.toByteData())!.buffer.asUint8List();
      } finally {
        image.dispose();
      }
    });
    expect(pixels, isNotNull);
    for (final (row, size) in sizes.indexed) {
      for (final (column, id) in ids.indexed) {
        final origin = (row * ids.length * cell + column) * cell;
        var inkSum = 0;
        var radius = 0.0;
        for (var y = 0; y < cell; y++) {
          for (var x = 0; x < cell; x++) {
            final alpha = pixels![4 * (origin + y * cell * ids.length + x) + 3];
            inkSum += alpha;
            if (alpha > 127) {
              radius = math.max(
                radius,
                math.max((x + .5 - cell / 2).abs(), (y + .5 - cell / 2).abs()),
              );
            }
          }
        }
        final reason = '$id at $size dp';
        expect(
          inkSum / (255 * size * size),
          inInclusiveRange(.065, .46),
          reason: reason,
        );
        expect(radius, lessThan(size / 2), reason: reason);
      }
    }
  });
}
