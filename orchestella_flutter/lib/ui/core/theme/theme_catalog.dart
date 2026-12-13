import 'dart:math' as math;

import 'package:material_ui/material_ui.dart';

import 'theme_catalog.g.dart';

/// Immutable catalog row matching Android `ThemePreset` / `AppTheme` 1:1.
@immutable
class ThemePresetData {
  const ThemePresetData({
    required this.id,
    required this.displayName,
    required this.familyId,
    required this.isDark,
    this.isFixed = false,
    required this.backgroundArgb,
    required this.surfaceArgb,
    required this.surfaceTranslucentArgb,
    required this.primaryArgb,
    required this.accentArgb,
    required this.textArgb,
    required this.textDimArgb,
    required this.glowArgb,
    required this.terminalBgArgb,
    required this.terminalFgArgb,
    required this.ansiArgb,
  });

  final String id;
  final String displayName;
  final String familyId;
  final bool isDark;
  final bool isFixed;
  final int backgroundArgb;
  final int surfaceArgb;
  final int surfaceTranslucentArgb;
  final int primaryArgb;
  final int accentArgb;
  final int textArgb;
  final int textDimArgb;
  final int glowArgb;
  final int terminalBgArgb;
  final int terminalFgArgb;
  final List<int> ansiArgb;

  String get selectionLabel =>
      '$displayName · ${isFixed ? '固定' : (isDark ? '暗' : '亮')}';

  List<Color> get stripColors => <Color>[
    Color(backgroundArgb),
    Color(surfaceArgb),
    Color(primaryArgb),
    Color(accentArgb),
  ];
}

/// One grouped family card in the Theme Studio picker (1 card per paired family).
@immutable
class ThemePresetGroup {
  const ThemePresetGroup({
    required this.familyId,
    required this.title,
    required this.isMascot,
    required this.theme,
  });

  final String familyId;
  final String title;
  final bool isMascot;
  final ThemePresetData theme;
}

/// 1:1 Dart mirror of Android `ThemeCatalog.kt` (all 42 shipped presets).
class OrchestellaThemeCatalog {
  const OrchestellaThemeCatalog._();

  static const String mascotFamilyId = 'mascot';
  static const int expectedPresetCount = 42;

  static const Map<String, String> _legacyIds = <String, String>{
    'mascot-lavender': 'mascot-light',
  };

  static List<ThemePresetData> get presets => kOrchestellaThemePresets;

  static ThemePresetData get mascotLight => byId('mascot-light')!;
  static ThemePresetData get mascotDark => byId('mascot-dark')!;
  static ThemePresetData get defaultPreset => mascotLight;

  static String? migratedId(String? id) => id == null ? null : _legacyIds[id];

  static ThemePresetData? byId(String? id) {
    if (id == null) return null;
    for (final preset in presets) {
      if (preset.id == id) return preset;
    }
    return null;
  }

  static ThemePresetData resolve(String? id) {
    final normalized = migratedId(id) ?? id;
    return byId(normalized) ?? defaultPreset;
  }

  static ThemePresetData resolveForMode(String? id, {required bool isDark}) {
    final base = resolve(id);
    if (base.isDark == isDark || base.isFixed) return base;
    for (final candidate in presets) {
      if (candidate.familyId == base.familyId && candidate.isDark == isDark) {
        return candidate;
      }
    }
    return base;
  }

  static List<int> defaultAnsi({required bool isDark}) =>
      (isDark ? byId('constructivist-workstation')! : mascotLight).ansiArgb;

  static final _lightGroups = _buildGroups(isDark: false);
  static final _darkGroups = _buildGroups(isDark: true);

  /// Matches Android `ThemePresetGrouping.groups(isDark)`:
  /// 1 card per family, resolved to active brightness, Mascot pinned first.
  static List<ThemePresetGroup> groups({required bool isDark}) =>
      isDark ? _darkGroups : _lightGroups;

  static List<ThemePresetGroup> _buildGroups({required bool isDark}) {
    final seen = <String>{};
    final result = <ThemePresetGroup>[];
    for (final preset in presets) {
      if (!seen.add(preset.familyId)) continue;
      final resolved = resolveForMode(preset.id, isDark: isDark);
      result.add(
        ThemePresetGroup(
          familyId: preset.familyId,
          title: resolved.displayName,
          isMascot: preset.familyId == mascotFamilyId,
          theme: resolved,
        ),
      );
    }
    result.sort((a, b) {
      if (a.isMascot == b.isMascot) return 0;
      return a.isMascot ? -1 : 1;
    });
    return List.unmodifiable(result);
  }
}

/// Constants matching Android `ThemeStudioSpec.kt`.
class ThemeStudioConstants {
  const ThemeStudioConstants._();

  static const List<int> cornerOptions = <int>[8, 12, 16, 20, 24];

  static const int minSurfaceOpacityPercent = 55;
  static const int maxSurfaceOpacityPercent = 100;

  /// Curated 8 accent swatches matching legacy Orchestella Theme Studio.
  static const List<int> accentSwatches = <int>[
    0xFF9B87C4, // Mascot Lavender
    0xFFBD93F9,
    0xFF8BE9FD,
    0xFFFF79C6,
    0xFF50FA7B,
    0xFF61AFEF,
    0xFFFE8019,
    0xFFD62828,
  ];

  /// Compact swatch board for custom slot color editing.
  static const List<int> customSlotSwatches = <int>[
    0xFF0E0C12,
    0xFF1A1620,
    0xFFFFFFFF,
    0xFFF6F4F8,
    0xFF9B87C4,
    0xFFB9A6DC,
    0xFFD62828,
    0xFF22C55E,
    0xFF0047AB,
    0xFFFDBB24,
  ];
}

/// Pure color math mirroring Android `ThemeColors.kt` + `Oe3Colors.kt`.
class OrchestellaColorMath {
  const OrchestellaColorMath._();

  static int blendArgb(int first, int second, double fraction) {
    final f = fraction.clamp(0.0, 1.0);
    int ch(int shift) {
      final a = (first >> shift) & 0xFF;
      final b = (second >> shift) & 0xFF;
      return ((a * (1.0 - f)) + (b * f) + 0.5).toInt().clamp(0, 255);
    }

    return (ch(24) << 24) | (ch(16) << 16) | (ch(8) << 8) | ch(0);
  }

  // ARGB inputs have exactly 256 possible values per channel. Reuse the
  // exact sRGB transfer curve across every contrast check and tonal search.
  static final _linear = List<double>.generate(256, (byte) {
    final c = byte / 255.0;
    return c <= 0.04045
        ? c / 12.92
        : math.pow((c + 0.055) / 1.055, 2.4).toDouble();
  }, growable: false);

  static double luminanceArgb(int argb) =>
      0.2126 * _linear[(argb >> 16) & 0xFF] +
      0.7152 * _linear[(argb >> 8) & 0xFF] +
      0.0722 * _linear[argb & 0xFF];

  static double contrastArgb(int first, int second) {
    final a = luminanceArgb(first);
    final b = luminanceArgb(second);
    final lighter = a > b ? a : b;
    final darker = a > b ? b : a;
    return (lighter + 0.05) / (darker + 0.05);
  }

  static int onColorArgb(int background) =>
      contrastArgb(0xFF000000, background) >=
          contrastArgb(0xFFFFFFFF, background)
      ? 0xFF000000
      : 0xFFFFFFFF;

  static int readableArgb(
    int foreground,
    int background, {
    double minimum = 4.5,
  }) {
    final opaque = foreground | 0xFF000000;
    if (contrastArgb(opaque, background) >= minimum) return opaque;
    final target = onColorArgb(background);
    for (var step = 1; step <= 20; step++) {
      final candidate = blendArgb(opaque, target, step / 20.0);
      if (contrastArgb(candidate, background) >= minimum) return candidate;
    }
    return target;
  }

  static double cieLightness(int argb) {
    final lum = luminanceArgb(argb);
    if (lum <= 216.0 / 24389.0) {
      return lum * (24389.0 / 27.0);
    }
    return 116.0 * math.pow(lum, 1.0 / 3.0) - 16.0;
  }

  static int withTone(int argb, double tone) {
    final source = argb | 0xFF000000;
    final currentLum = luminanceArgb(source);
    final targetLum = tone <= 8.0
        ? tone * (27.0 / 24389.0)
        : math.pow((tone + 16.0) / 116.0, 3.0).toDouble();
    if (currentLum == targetLum) return source;
    final lighten = targetLum > currentLum;
    final endpoint = lighten ? 0xFFFFFFFF : 0xFF000000;
    var low = 0.0;
    var high = 1.0;
    for (var i = 0; i < 12; i++) {
      final mid = (low + high) / 2.0;
      final candidate = blendArgb(source, endpoint, mid);
      final candidateLum = luminanceArgb(candidate);
      if ((candidateLum < targetLum) == lighten) {
        low = mid;
      } else {
        high = mid;
      }
    }
    final lowColor = blendArgb(source, endpoint, low);
    final highColor = blendArgb(source, endpoint, high);
    return (luminanceArgb(lowColor) - targetLum).abs() <=
            (luminanceArgb(highColor) - targetLum).abs()
        ? lowColor
        : highColor;
  }

  /// Resolves perceptual CIE L* tonal ramp matching Android `Oe3Colors.resolve`.
  static ({
    int background,
    int surface,
    int surfaceRaised,
    int surfaceHigh,
    int surfaceFloating,
  })
  resolveOe3Ramp({
    required int backgroundArgb,
    required int surfaceArgb,
    required bool isDark,
    required bool pureBlack,
    required bool isCustom,
  }) {
    if (pureBlack && isDark) {
      return (
        background: 0xFF000000,
        surface: 0xFF0B0B0C,
        surfaceRaised: 0xFF131315,
        surfaceHigh: 0xFF1C1C1F,
        surfaceFloating: 0xFF1A1A1C,
      );
    }
    if (isCustom) {
      final cardTone = cieLightness(surfaceArgb);
      final step = isDark ? 6.0 : 4.0;
      final preferred = isDark ? step : -step;
      final insetTone = cardTone + 2.0 * preferred;
      final signed = (insetTone >= 0.0 && insetTone <= 100.0)
          ? preferred
          : -preferred;
      final block = withTone(surfaceArgb, cardTone + signed);
      return (
        background: backgroundArgb,
        surface: surfaceArgb,
        surfaceRaised: block,
        surfaceHigh: withTone(surfaceArgb, cardTone + 2.0 * signed),
        surfaceFloating: block,
      );
    }
    if (isDark) {
      final pageTone = math.min(cieLightness(backgroundArgb), 12.0);
      final cardTone = pageTone + 9.0;
      final blockTone = cardTone + 6.0;
      final block = withTone(surfaceArgb, blockTone);
      return (
        background: withTone(backgroundArgb, pageTone),
        surface: withTone(surfaceArgb, cardTone),
        surfaceRaised: block,
        surfaceHigh: withTone(surfaceArgb, blockTone + 6.0),
        surfaceFloating: block,
      );
    }
    final cardTone = cieLightness(surfaceArgb);
    return (
      background: withTone(backgroundArgb, math.max(cardTone - 4.0, 0.0)),
      surface: surfaceArgb,
      surfaceRaised: withTone(surfaceArgb, math.max(cardTone - 4.0, 0.0)),
      surfaceHigh: withTone(surfaceArgb, math.max(cardTone - 8.0, 0.0)),
      surfaceFloating: withTone(surfaceArgb, math.max(cardTone - 3.0, 0.0)),
    );
  }
}
