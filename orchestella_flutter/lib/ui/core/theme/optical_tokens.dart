import 'package:material_ui/material_ui.dart';

import '../../../data/bridge/orchestella_bridge.g.dart';
import 'theme_catalog.dart';

/// Unified Precision Optical Workbench visual tokens driven strictly by
/// Android [ThemeTokens] / [OrchestellaThemeCatalog] so Workstation and Theme
/// Studio live previews share identical color, opacity, and typography rules.
@immutable
class OpticalThemeData {
  const OpticalThemeData({
    required this.themeId,
    required this.isDark,
    required this.pureBlack,
    required this.background,
    required this.surface,
    required this.surfaceLow,
    required this.surfaceRaised,
    required this.surfaceFloating,
    required this.primary,
    required this.primaryContainer,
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
    required this.terminalBg,
    required this.terminalFg,
    required this.ansiColors,
    required this.cornerRadius,
    required this.surfaceOpacityPercent,
    required this.terminalScrimAlpha,
    required this.backgroundUri,
    required this.backgroundFilePath,
    required this.fontFamily,
  });

  factory OpticalThemeData.fromTokens(ThemeTokens tokens) {
    final normalizedThemeId =
        OrchestellaThemeCatalog.migratedId(tokens.themeId) ?? tokens.themeId;
    final isDark = tokens.isDark;
    final pureBlack = tokens.pureBlack && isDark;
    final bg = pureBlack
        ? const Color(0xFF000000)
        : Color(tokens.backgroundArgb);
    final surface = pureBlack
        ? const Color(0xFF0B0B0C)
        : Color(tokens.surfaceArgb);
    final surfaceRaised = pureBlack
        ? const Color(0xFF131315)
        : Color(tokens.surfaceRaisedArgb);
    final surfaceLow = Color(
      OrchestellaColorMath.blendArgb(bg.toARGB32(), surface.toARGB32(), 0.5),
    );
    final surfaceFloating = pureBlack
        ? const Color(0xFF1A1A1C)
        : isDark
        ? Color.alphaBlend(Colors.white.withValues(alpha: 0.04), surfaceRaised)
        : Color.alphaBlend(
            Color(tokens.primaryArgb).withValues(alpha: 0.04),
            surface,
          );
    final primary = Color(tokens.primaryArgb);
    final accent = Color(tokens.accentArgb);
    final primaryContainer = Color(
      OrchestellaColorMath.blendArgb(
        surface.toARGB32(),
        primary.toARGB32(),
        isDark ? 0.22 : 0.14,
      ),
    );

    final text = Color(
      OrchestellaColorMath.readableArgb(
        tokens.textArgb,
        surface.toARGB32(),
        minimum: 7.0,
      ),
    );
    var textDim = Color(
      OrchestellaColorMath.readableArgb(
        tokens.textDimArgb,
        surface.toARGB32(),
        minimum: 4.5,
      ),
    );
    if (contrastRatio(textDim, surfaceRaised) < 4.5) {
      textDim = Color(
        OrchestellaColorMath.readableArgb(
          textDim.toARGB32(),
          surfaceRaised.toARGB32(),
          minimum: 4.5,
        ),
      );
      if (contrastRatio(textDim, surface) < 4.5) {
        textDim = Color(
          OrchestellaColorMath.readableArgb(
            textDim.toARGB32(),
            surface.toARGB32(),
            minimum: 4.5,
          ),
        );
      }
    }
    final onPrimary = Color(
      OrchestellaColorMath.onColorArgb(primary.toARGB32()),
    );
    var focusRing = Color(
      OrchestellaColorMath.readableArgb(
        primary.toARGB32(),
        surfaceFloating.toARGB32(),
        minimum: 3.0,
      ),
    );
    if (contrastRatio(focusRing, surface) < 3.0) {
      focusRing = Color(
        OrchestellaColorMath.readableArgb(
          focusRing.toARGB32(),
          surface.toARGB32(),
          minimum: 3.0,
        ),
      );
    }

    final statusRunning = Color(
      OrchestellaColorMath.readableArgb(
        primary.toARGB32(),
        surface.toARGB32(),
        minimum: 4.5,
      ),
    );
    final statusBusy = Color(
      OrchestellaColorMath.readableArgb(
        accent.toARGB32(),
        surface.toARGB32(),
        minimum: 4.5,
      ),
    );
    final statusError = Color(
      OrchestellaColorMath.readableArgb(
        isDark ? 0xFFFFB4AB : 0xFFBA1A1A,
        surface.toARGB32(),
        minimum: 4.5,
      ),
    );
    final terminalBg = Color(tokens.terminalBgArgb);
    final terminalFg = Color(
      OrchestellaColorMath.readableArgb(
        tokens.terminalFgArgb,
        tokens.terminalBgArgb,
        minimum: 4.5,
      ),
    );

    final resolvedAnsi = tokens.ansiColors.length == 16
        ? tokens.ansiColors.map(Color.new).toList(growable: false)
        : OrchestellaThemeCatalog.defaultAnsi(isDark: isDark)
              .map(Color.new)
              .toList(growable: false);

    return OpticalThemeData(
      themeId: normalizedThemeId,
      isDark: isDark,
      pureBlack: pureBlack,
      background: bg,
      surface: surface,
      surfaceLow: surfaceLow,
      surfaceRaised: surfaceRaised,
      surfaceFloating: surfaceFloating,
      primary: primary,
      primaryContainer: primaryContainer,
      onPrimary: onPrimary,
      accent: accent,
      text: text,
      textDim: textDim,
      divider: text.withValues(alpha: isDark ? 0.12 : 0.10),
      rimHighlight: isDark
          ? Colors.white.withValues(alpha: pureBlack ? 0.20 : 0.16)
          : Colors.white.withValues(alpha: 0.85),
      rimBorder: isDark
          ? Colors.white.withValues(alpha: pureBlack ? 0.13 : 0.10)
          : text.withValues(alpha: 0.10),
      focusRing: focusRing,
      statusRunning: statusRunning,
      statusBusy: statusBusy,
      statusIdle: textDim,
      statusError: statusError,
      terminalBg: terminalBg,
      terminalFg: terminalFg,
      ansiColors: resolvedAnsi,
      cornerRadius: tokens.cornerRadiusDp.clamp(8, 24).toDouble(),
      surfaceOpacityPercent: tokens.surfaceOpacityPercent.clamp(55, 100),
      terminalScrimAlpha: tokens.terminalScrimAlpha.clamp(0, 255),
      backgroundUri: tokens.backgroundUri,
      backgroundFilePath: tokens.backgroundFilePath,
      fontFamily: tokens.fontChoice == 'mono' ? 'monospace' : null,
    );
  }

  /// Resolves any of the 42 catalog presets through the exact same perceptual
  /// CIE L* Oe3 surface ramp as Android `Oe3Colors.resolve`.
  factory OpticalThemeData.fromPreset(
    ThemePresetData preset, {
    bool pureBlack = false,
    int? customAccentArgb,
    int surfaceOpacityPercent = 100,
    int cornerRadiusDp = 18,
    String fontChoice = 'system',
    String? backgroundUri,
    String? backgroundFilePath,
    int terminalScrimAlpha = 0xB0,
    GlassModeValue glassMode = GlassModeValue.always,
    GlassTierValue glassTier = GlassTierValue.full,
  }) {
    final effectivePrimary = customAccentArgb ?? preset.primaryArgb;
    final effectiveAccent = customAccentArgb ?? preset.accentArgb;
    final ramp = OrchestellaColorMath.resolveOe3Ramp(
      backgroundArgb: preset.backgroundArgb,
      surfaceArgb: preset.surfaceArgb,
      isDark: preset.isDark,
      pureBlack: pureBlack && preset.isDark,
      isCustom: false,
    );
    return OpticalThemeData.fromTokens(
      ThemeTokens(
        themeId: preset.id,
        mode: preset.isDark ? ThemeModeValue.dark : ThemeModeValue.light,
        isDark: preset.isDark,
        pureBlack: pureBlack && preset.isDark,
        glassMode: glassMode,
        glassTier: glassTier,
        navStyle: 'floating',
        fontChoice: fontChoice,
        surfaceOpacityPercent: surfaceOpacityPercent,
        cornerRadiusDp: cornerRadiusDp,
        textScaleMode: 'follow_system',
        textScalePercent: 100,
        backgroundArgb: ramp.background,
        surfaceArgb: ramp.surface,
        surfaceRaisedArgb: ramp.surfaceRaised,
        primaryArgb: effectivePrimary,
        accentArgb: effectiveAccent,
        textArgb: preset.textArgb,
        textDimArgb: preset.textDimArgb,
        terminalBgArgb: preset.terminalBgArgb,
        terminalFgArgb: preset.terminalFgArgb,
        customAccentArgb: customAccentArgb,
        backgroundUri: backgroundUri,
        backgroundFilePath: backgroundFilePath,
        terminalScrimAlpha: terminalScrimAlpha,
        cursorBlink: true,
        customSlots: const <CustomThemeSlotData?>[null, null, null],
        ansiColors: preset.ansiArgb,
      ),
    );
  }

  /// Authentic Orchestella flagship dark theme (`看板娘 · 淡紫工控`, mascot-dark).
  factory OpticalThemeData.darkDefault() =>
      OpticalThemeData.fromPreset(OrchestellaThemeCatalog.mascotDark);

  /// Authentic Orchestella OLED pure-black theme (`mascot-dark` + pureBlack).
  factory OpticalThemeData.oledDefault() => OpticalThemeData.fromPreset(
    OrchestellaThemeCatalog.mascotDark,
    pureBlack: true,
  );

  /// Authentic Orchestella flagship light theme (`看板娘 · 淡紫工控`, mascot-light).
  factory OpticalThemeData.lightDefault() =>
      OpticalThemeData.fromPreset(OrchestellaThemeCatalog.mascotLight);

  final String themeId;
  final bool isDark;
  final bool pureBlack;
  final Color background;
  final Color surface;
  final Color surfaceLow;
  final Color surfaceRaised;
  final Color surfaceFloating;
  final Color primary;
  final Color primaryContainer;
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
  final Color terminalBg;
  final Color terminalFg;
  final List<Color> ansiColors;
  final double cornerRadius;
  final int surfaceOpacityPercent;
  final int terminalScrimAlpha;
  final String? backgroundUri;
  final String? backgroundFilePath;
  final String? fontFamily;

  bool get hasWallpaper =>
      (backgroundFilePath != null && backgroundFilePath!.isNotEmpty) ||
      (backgroundUri != null && backgroundUri!.isNotEmpty);

  /// Surface color adjusted by user's surfaceOpacityPercent while honoring
  /// readability over solid vs wallpaper backdrops. Automatically steps up plate
  /// opacity (to opaque if needed) whenever translucent blending would drop
  /// [text] or [textDim] below WCAG 2.2 AA (4.5:1).
  Color effectiveCardSurface({bool hasBackdropArtwork = false}) {
    if (surfaceOpacityPercent >= 100) return surface;
    final baseAlpha = hasBackdropArtwork
        ? (surfaceOpacityPercent / 100.0).clamp(0.55, 1.0)
        : (surfaceOpacityPercent / 100.0).clamp(0.78, 1.0);
    final scrim = background.withValues(
      alpha: (terminalScrimAlpha / 255.0).clamp(0.32, 0.88),
    );
    final underPlates = <Color>[
      background,
      if (hasBackdropArtwork) Color.alphaBlend(scrim, Colors.white),
      if (hasBackdropArtwork) Color.alphaBlend(scrim, Colors.black),
      if (!hasBackdropArtwork && !pureBlack)
        Color.alphaBlend(
          primary.withValues(alpha: isDark ? 0.065 : 0.055),
          background,
        ),
    ];

    bool passesAt(double alpha) {
      final fill = surface.withValues(alpha: alpha);
      for (final under in underPlates) {
        final composite = Color.alphaBlend(fill, under);
        if (contrastRatio(text, composite) < 4.5 ||
            contrastRatio(textDim, composite) < 4.5) {
          return false;
        }
      }
      return true;
    }

    if (passesAt(baseAlpha)) {
      return surface.withValues(alpha: baseAlpha);
    }
    var low = baseAlpha;
    var high = 1.0;
    for (var i = 0; i < 10; i++) {
      final mid = (low + high) * 0.5;
      if (passesAt(mid)) {
        high = mid;
      } else {
        low = mid;
      }
    }
    final resolvedAlpha = passesAt(high) ? high : 1.0;
    return resolvedAlpha >= 0.995
        ? surface
        : surface.withValues(alpha: resolvedAlpha);
  }

  /// Checks whether translucent glass at [glassAlpha] preserves WCAG 2.2 AA
  /// (>= 4.5:1) for text over the theme backdrop (and scrimmed wallpaper when
  /// present). Also ensures [surfaceOpacityPercent] isn't below safe contrast
  /// against contrasting backdrop extremes when translucent.
  bool supportsTranslucentGlass({required double glassAlpha}) {
    final underPlates = <Color>[
      background,
      surface,
      if (surfaceOpacityPercent < 70 || hasWallpaper) ...[
        Color.alphaBlend(
          background.withValues(
            alpha: (terminalScrimAlpha / 255.0).clamp(0.32, 0.88),
          ),
          Colors.white,
        ),
        Color.alphaBlend(
          background.withValues(
            alpha: (terminalScrimAlpha / 255.0).clamp(0.32, 0.88),
          ),
          Colors.black,
        ),
      ],
    ];
    final fill = surfaceFloating.withValues(alpha: glassAlpha);
    for (final under in underPlates) {
      final composite = Color.alphaBlend(fill, under);
      if (contrastRatio(text, composite) < 4.5 ||
          contrastRatio(textDim, composite) < 4.5) {
        return false;
      }
    }
    return true;
  }

  /// WCAG 2.2 AA (>= 4.5:1) primary ink on [primaryContainer].
  Color get primaryOnContainer =>
      legibleOn(primary, primaryContainer, minimum: 5.5);

  /// WCAG 2.2 AA (>= 4.5:1) primary ink on [surface].
  Color get primaryOnSurface => legibleOn(primary, surface);

  /// WCAG 2.2 AA (>= 4.5:1) primary ink on [surfaceRaised].
  Color get primaryOnRaised => legibleOn(primary, surfaceRaised);

  /// WCAG 2.2 SC 1.4.11 (>= 3.0:1) UI control border against [surface].
  Color get controlBorder => Color(
    OrchestellaColorMath.readableArgb(
      textDim.toARGB32(),
      surface.toARGB32(),
      minimum: 3.0,
    ),
  );

  /// Small text is evaluated against its painted plate, not the palette seed.
  static Color legibleOn(
    Color preferred,
    Color opaquePlate, {
    double minimum = 4.5,
  }) => Color(
    OrchestellaColorMath.readableArgb(
      preferred.toARGB32(),
      opaquePlate.toARGB32(),
      minimum: minimum,
    ),
  );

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
      onError: isDark ? const Color(0xFF410E0B) : Colors.white,
      surface: surface,
      onSurface: text,
      surfaceContainerHighest: surfaceRaised,
      onSurfaceVariant: textDim,
      outline: controlBorder,
    );
    return ThemeData(
      useMaterial3: true,
      brightness: brightness,
      colorScheme: scheme,
      scaffoldBackgroundColor: background,
      fontFamily: fontFamily,
      focusColor: focusRing,
      textButtonTheme: TextButtonThemeData(
        style: TextButton.styleFrom(foregroundColor: primaryOnSurface),
      ),
      outlinedButtonTheme: OutlinedButtonThemeData(
        style: OutlinedButton.styleFrom(
          foregroundColor: primaryOnSurface,
          side: BorderSide(color: controlBorder),
        ),
      ),
      sliderTheme: SliderThemeData(
        activeTrackColor: primary,
        inactiveTrackColor: surfaceRaised,
        thumbColor: primary,
        overlayColor: primary.withValues(alpha: 0.14),
      ),
      switchTheme: SwitchThemeData(
        thumbColor: WidgetStateProperty.resolveWith((states) {
          if (states.contains(WidgetState.selected)) return onPrimary;
          return textDim;
        }),
        trackColor: WidgetStateProperty.resolveWith((states) {
          if (states.contains(WidgetState.selected)) return primary;
          return surfaceRaised;
        }),
      ),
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

  static double contrastRatio(Color fg, Color bg) =>
      OrchestellaColorMath.contrastArgb(fg.toARGB32(), bg.toARGB32());
}

class OpticalTheme extends InheritedWidget {
  const OpticalTheme({
    super.key,
    required this.data,
    required super.child,
    this.preferPlainSurfaces = false,
    this.artworkVisible,
  });

  final bool preferPlainSurfaces;
  final bool? artworkVisible;

  static bool artworkOf(BuildContext context, {bool fallback = false}) =>
      context
          .dependOnInheritedWidgetOfExactType<OpticalTheme>()
          ?.artworkVisible ??
      fallback;
  static bool plainSurfacesOf(BuildContext context) =>
      (context
              .dependOnInheritedWidgetOfExactType<OpticalTheme>()
              ?.preferPlainSurfaces ??
          false) ||
      (MediaQuery.maybeOf(context)?.highContrast ?? false);

  final OpticalThemeData data;

  static OpticalThemeData of(BuildContext context) {
    final inherited = context
        .dependOnInheritedWidgetOfExactType<OpticalTheme>();
    assert(inherited != null, 'OpticalTheme missing in widget tree');
    return inherited!.data;
  }

  @override
  bool updateShouldNotify(OpticalTheme oldWidget) =>
      oldWidget.data != data ||
      oldWidget.preferPlainSurfaces != preferPlainSurfaces ||
      oldWidget.artworkVisible != artworkVisible;
}
