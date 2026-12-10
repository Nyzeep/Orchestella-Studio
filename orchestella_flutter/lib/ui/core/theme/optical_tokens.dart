import 'package:material_ui/material_ui.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';

/// Unified Precision Optical Workbench visual tokens driven strictly by
/// Android [ThemeTokens] so Workstation and Theme Preview share identical rules.
@immutable
class OpticalThemeData {
  const OpticalThemeData({
    required this.isDark,
    required this.pureBlack,
    required this.background,
    required this.surface,
    required this.surfaceRaised,
    required this.surfaceFloating,
    required this.primary,
    required this.onPrimary,
    required this.accent,
    required this.text,
    required this.textDim,
    required this.divider,
    required this.rimHighlight,
    required this.rimBorder,
    required this.focusRing,
    required this.statusRunning,
    required this.statusBusy,
    required this.statusIdle,
    required this.statusError,
    required this.cornerRadius,
    required this.fontFamily,
  });

  factory OpticalThemeData.fromTokens(ThemeTokens tokens) {
    final isDark = tokens.isDark;
    final pureBlack = tokens.pureBlack && isDark;
    final bg = pureBlack
        ? const Color(0xFF000000)
        : Color(tokens.backgroundArgb);
    final surface = pureBlack
        ? const Color(0xFF0B0D11)
        : Color(tokens.surfaceArgb);
    final surfaceRaised = pureBlack
        ? const Color(0xFF141820)
        : Color(tokens.surfaceRaisedArgb);
    final surfaceFloating = pureBlack
        ? const Color(0xFF161B24)
        : isDark
        ? Color.alphaBlend(Colors.white.withValues(alpha: 0.05), surfaceRaised)
        : Color.alphaBlend(
            const Color(0xFF0F172A).withValues(alpha: 0.03),
            surface,
          );
    final primary = Color(tokens.primaryArgb);
    final accent = Color(tokens.accentArgb);
    final text = _ensureReadable(Color(tokens.textArgb), surface, isDark);
    final textDim = _ensureReadable(
      Color(tokens.textDimArgb),
      surface,
      isDark,
      minRatio: 4.5,
    );
    final onPrimary = primary.computeLuminance() > 0.36
        ? const Color(0xFF0A0F14)
        : Colors.white;

    return OpticalThemeData(
      isDark: isDark,
      pureBlack: pureBlack,
      background: bg,
      surface: surface,
      surfaceRaised: surfaceRaised,
      surfaceFloating: surfaceFloating,
      primary: primary,
      onPrimary: onPrimary,
      accent: accent,
      text: text,
      textDim: textDim,
      divider: text.withValues(alpha: isDark ? 0.14 : 0.12),
      rimHighlight: isDark
          ? Colors.white.withValues(alpha: pureBlack ? 0.20 : 0.16)
          : const Color(0xFF0F172A).withValues(alpha: 0.14),
      rimBorder: isDark
          ? Colors.white.withValues(alpha: pureBlack ? 0.14 : 0.11)
          : const Color(0xFF0F172A).withValues(alpha: 0.13),
      focusRing: isDark ? const Color(0xFF7DD3FC) : const Color(0xFF0369A1),
      statusRunning: isDark ? const Color(0xFF34D399) : const Color(0xFF047857),
      statusBusy: isDark ? const Color(0xFF38BDF8) : const Color(0xFF0369A1),
      statusIdle: textDim,
      statusError: isDark ? const Color(0xFFFCA5A5) : const Color(0xFFB91C1C),
      cornerRadius: tokens.cornerRadiusDp.clamp(10, 24).toDouble(),
      fontFamily: tokens.fontChoice == 'mono' ? 'monospace' : null,
    );
  }

  /// Built-in default dark precision optical tokens (used before host arrives
  /// or in pure widget tests).
  factory OpticalThemeData.darkDefault() => OpticalThemeData.fromTokens(
    ThemeTokens(
      themeId: 'optical-slate-dark',
      mode: ThemeModeValue.dark,
      isDark: true,
      pureBlack: false,
      glassMode: GlassModeValue.auto,
      glassTier: GlassTierValue.full,
      navStyle: 'floating',
      fontChoice: 'system',
      surfaceOpacityPercent: 92,
      cornerRadiusDp: 18,
      textScaleMode: 'follow_system',
      textScalePercent: 100,
      backgroundArgb: 0xFF0B0F15,
      surfaceArgb: 0xFF131A24,
      surfaceRaisedArgb: 0xFF1B2432,
      primaryArgb: 0xFF38BDF8,
      accentArgb: 0xFF22D3EE,
      textArgb: 0xFFF1F5F9,
      textDimArgb: 0xFF94A3B8,
      terminalBgArgb: 0xFF0A0D12,
      terminalFgArgb: 0xFFE2E8F0,
    ),
  );

  factory OpticalThemeData.oledDefault() => OpticalThemeData.fromTokens(
    ThemeTokens(
      themeId: 'optical-oled',
      mode: ThemeModeValue.dark,
      isDark: true,
      pureBlack: true,
      glassMode: GlassModeValue.auto,
      glassTier: GlassTierValue.full,
      navStyle: 'floating',
      fontChoice: 'system',
      surfaceOpacityPercent: 94,
      cornerRadiusDp: 18,
      textScaleMode: 'follow_system',
      textScalePercent: 100,
      backgroundArgb: 0xFF000000,
      surfaceArgb: 0xFF0B0D11,
      surfaceRaisedArgb: 0xFF141820,
      primaryArgb: 0xFF38BDF8,
      accentArgb: 0xFF22D3EE,
      textArgb: 0xFFF8FAFC,
      textDimArgb: 0xFFA1AEC0,
      terminalBgArgb: 0xFF000000,
      terminalFgArgb: 0xFFF8FAFC,
    ),
  );

  factory OpticalThemeData.lightDefault() => OpticalThemeData.fromTokens(
    ThemeTokens(
      themeId: 'optical-porcelain-light',
      mode: ThemeModeValue.light,
      isDark: false,
      pureBlack: false,
      glassMode: GlassModeValue.auto,
      glassTier: GlassTierValue.full,
      navStyle: 'floating',
      fontChoice: 'system',
      surfaceOpacityPercent: 92,
      cornerRadiusDp: 18,
      textScaleMode: 'follow_system',
      textScalePercent: 100,
      backgroundArgb: 0xFFEEF2F7,
      surfaceArgb: 0xFFFFFFFF,
      surfaceRaisedArgb: 0xFFF4F7FB,
      primaryArgb: 0xFF0369A1,
      accentArgb: 0xFF0284C7,
      textArgb: 0xFF0F172A,
      textDimArgb: 0xFF475569,
      terminalBgArgb: 0xFF0F172A,
      terminalFgArgb: 0xFFF1F5F9,
    ),
  );

  final bool isDark;
  final bool pureBlack;
  final Color background;
  final Color surface;
  final Color surfaceRaised;
  final Color surfaceFloating;
  final Color primary;
  final Color onPrimary;
  final Color accent;
  final Color text;
  final Color textDim;
  final Color divider;
  final Color rimHighlight;
  final Color rimBorder;
  final Color focusRing;
  final Color statusRunning;
  final Color statusBusy;
  final Color statusIdle;
  final Color statusError;
  final double cornerRadius;
  final String? fontFamily;

  Color statusColor(InstanceStatus status) => switch (status) {
    InstanceStatus.running => statusRunning,
    InstanceStatus.preparing || InstanceStatus.stopping => statusBusy,
    InstanceStatus.stopped || InstanceStatus.suspended => statusIdle,
    InstanceStatus.disconnected ||
    InstanceStatus.error ||
    InstanceStatus.unavailable => statusError,
  };

  ThemeData toMaterialTheme() {
    final brightness = isDark ? Brightness.dark : Brightness.light;
    final scheme = ColorScheme(
      brightness: brightness,
      primary: primary,
      onPrimary: onPrimary,
      secondary: accent,
      onSecondary: onPrimary,
      error: statusError,
      onError: isDark ? const Color(0xFF2B0B0B) : Colors.white,
      surface: surface,
      onSurface: text,
      surfaceContainerHighest: surfaceRaised,
      onSurfaceVariant: textDim,
      outline: rimBorder,
    );
    return ThemeData(
      useMaterial3: true,
      brightness: brightness,
      colorScheme: scheme,
      scaffoldBackgroundColor: background,
      fontFamily: fontFamily,
      focusColor: focusRing.withValues(alpha: 0.25),
      textTheme: TextTheme(
        headlineSmall: TextStyle(
          color: text,
          fontWeight: FontWeight.w700,
          letterSpacing: -0.3,
        ),
        titleMedium: TextStyle(color: text, fontWeight: FontWeight.w600),
        bodyMedium: TextStyle(color: text),
        bodySmall: TextStyle(color: textDim),
        labelLarge: TextStyle(color: text, fontWeight: FontWeight.w600),
      ),
    );
  }

  static double contrastRatio(Color fg, Color bg) {
    final l1 = fg.computeLuminance();
    final l2 = bg.computeLuminance();
    final lighter = l1 > l2 ? l1 : l2;
    final darker = l1 > l2 ? l2 : l1;
    return (lighter + 0.05) / (darker + 0.05);
  }

  static Color _ensureReadable(
    Color candidate,
    Color background,
    bool isDark, {
    double minRatio = 7.0,
  }) {
    if (contrastRatio(candidate, background) >= minRatio) {
      return candidate;
    }
    final target = isDark ? const Color(0xFFF8FAFC) : const Color(0xFF0F172A);
    for (var step = 1; step <= 10; step++) {
      final blended = Color.lerp(candidate, target, step / 10.0)!;
      if (contrastRatio(blended, background) >= minRatio) {
        return blended;
      }
    }
    return target;
  }
}

class OpticalTheme extends InheritedWidget {
  const OpticalTheme({super.key, required this.data, required super.child});

  final OpticalThemeData data;

  static OpticalThemeData of(BuildContext context) {
    final inherited = context
        .dependOnInheritedWidgetOfExactType<OpticalTheme>();
    assert(inherited != null, 'OpticalTheme missing in widget tree');
    return inherited!.data;
  }

  @override
  bool updateShouldNotify(OpticalTheme oldWidget) => oldWidget.data != data;
}
