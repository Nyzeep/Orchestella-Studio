import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:orchestella_flutter/ui/core/theme/optical_tokens.dart';
import 'package:orchestella_flutter/ui/core/theme/theme_catalog.dart';

import '../helpers/fake_workspace_bridge.dart';

void main() {
  test('both UI libraries share accessible action colors on all presets', () {
    for (final preset in OrchestellaThemeCatalog.presets) {
      final theme = OpticalThemeData.fromTokens(
        buildThemeTokens(themeId: preset.id, isDark: preset.isDark),
      );
      final material = theme.toMaterialTheme().colorScheme;
      final prism = theme.prismTheme.colorScheme;
      expect(material.primary, prism.primary, reason: preset.id);
      expect(material.onPrimary, prism.onPrimary, reason: preset.id);
      expect(material.onSurface, prism.onSurface, reason: preset.id);
      expect(
        OpticalThemeData.contrastRatio(material.onPrimary, material.primary),
        greaterThanOrEqualTo(4.5),
        reason: preset.id,
      );
      expect(theme.frostFill.a, greaterThanOrEqualTo(theme.featureFill.a));
      for (final field in [
        theme.background,
        theme.fieldStart,
        theme.fieldEnd,
        theme.fieldLight,
      ]) {
        final bottom = Color.alphaBlend(theme.featureFill, field);
        final top = Color.alphaBlend(
          theme.glassBody.withValues(alpha: .71),
          bottom,
        );
        for (final fill in [top, bottom]) {
          expect(
            OpticalThemeData.contrastRatio(
              OpticalThemeData.legibleOn(theme.textDim, fill),
              fill,
            ),
            greaterThanOrEqualTo(4.5),
            reason: preset.id,
          );
        }
      }
    }
  });

  test('common interactive targets are centered and at least 48 dp', () {
    final theme = OpticalThemeData.fromTokens(buildThemeTokens())
        .toMaterialTheme();
    const rest = <WidgetState>{};
    for (final style in [
      theme.iconButtonTheme.style!,
      theme.filledButtonTheme.style!,
      theme.outlinedButtonTheme.style!,
      theme.textButtonTheme.style!,
    ]) {
      expect(style.minimumSize?.resolve(rest)?.shortestSide, 48);
      expect(style.shape?.resolve(rest), isA<RoundedRectangleBorder>());
      expect(style.alignment, Alignment.center);
    }
  });
}
