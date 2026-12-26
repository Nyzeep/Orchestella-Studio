import 'package:material_ui/material_ui.dart';
import 'package:prism_ui/prism_ui.dart' as prism;

import '../../../data/bridge/orchestella_bridge.g.dart';
import 'theme_catalog.dart';

/// Prism palette and type metrics derived from
/// Android [ThemeTokens] and [OrchestellaThemeCatalog] so Workstation and Theme
/// Studio live previews share identical color, opacity, and typography rules.
@immutable
class OpticalThemeData {
  OpticalThemeData({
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
    required this.telemetryGlowSeed,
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
    required this.cardCornerRadius,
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
        minimum: isDark ? 6.1 : 5.65,
      ),
    );
    if (contrastRatio(textDim, surfaceRaised) < 5.9) {
      textDim = Color(
        OrchestellaColorMath.readableArgb(
          textDim.toARGB32(),
          surfaceRaised.toARGB32(),
          minimum: 5.9,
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
        isDark ? 0xff37f65b : 0xff087841,
        surface.toARGB32(),
        minimum: 4.5,
      ),
    );
    final statusBusy = Color(
      OrchestellaColorMath.readableArgb(
        isDark ? 0xffffc454 : 0xff985313,
        surface.toARGB32(),
        minimum: 4.5,
      ),
    );
    final statusError = Color(
      OrchestellaColorMath.readableArgb(
        isDark ? 0xFFFFB4AB : 0xFFA91617,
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

    // The Android bridge sends -1 for an unset preference. Keep explicit
    // picks (including 16) and use the same 24dp default as native cards.
    final radius = tokens.cornerRadiusDp < 0
        ? 24.0
        : tokens.cornerRadiusDp.clamp(0, 24).toDouble();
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
      telemetryGlowSeed: Color(tokens.telemetryGlowArgb ?? tokens.accentArgb),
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
      cornerRadius: radius,
      cardCornerRadius: radius,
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
    int cornerRadiusDp = -1,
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

  /// Decorative data marks, separate from actions and semantic states.
  final Color telemetryGlowSeed;
  late final Color telemetryGlow = Color(
    OrchestellaColorMath.readableArgb(
      telemetryGlowSeed.toARGB32(),
      (isDark ? surfaceRaised : surfaceLow).toARGB32(),
      minimum: 3,
    ),
  );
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
  final double cardCornerRadius;
  final int surfaceOpacityPercent;
  final int terminalScrimAlpha;
  final String? backgroundUri;
  final String? backgroundFilePath;
  final String? fontFamily;

  // Keep the header neutral. One vertical blend picks up the active
  // theme at the chart baseline, with no wallpaper or painted motifs.
  late final Color fieldStart = pureBlack
      ? background
      : Color.lerp(background, isDark ? Colors.black : Colors.white, .94)!;
  late final Color fieldEnd = _field(primary, 4, isDark ? .12 : .13);
  late final Color fieldLight = _field(primary, -5, isDark ? .26 : .24);

  Color get positive =>
      isDark ? const Color(0xff37f65b) : const Color(0xff087841);
  Color get caution =>
      isDark ? const Color(0xffffc454) : const Color(0xff985313);
  Color get critical =>
      isDark ? const Color(0xffff6c64) : const Color(0xffbb3231);
  Color utilization(double fraction) => fraction >= .9
      ? critical
      : fraction >= .75
      ? caution
      : telemetryGlow;

  late final Color _fieldLimit = [background, fieldStart, fieldEnd, fieldLight]
      .reduce(
        (a, b) =>
            (a.computeLuminance() > b.computeLuminance()) == isDark ? a : b,
      );

  Color _field(Color seed, double turn, double amount) {
    if (pureBlack) return background;
    final hsl = HSLColor.fromColor(seed);
    final tone = hsl
        .withHue((hsl.hue + turn) % 360)
        .withSaturation((hsl.saturation * 1.62).clamp(0.0, .80))
        .toColor();
    for (var step = 8; step > 0; step--) {
      final color = Color.lerp(background, tone, amount * step * .125)!;
      if (contrastRatio(text, color) >= 7 &&
          contrastRatio(textDim, color) >= 4.55) {
        return color;
      }
    }
    return background;
  }

  final Map<int, Color> _canvasInkCache = <int, Color>{};

  Color canvasInk(Color preferred) => _canvasInkCache.putIfAbsent(
    preferred.toARGB32(),
    () => legibleOn(preferred, _fieldLimit),
  );

  // Near-neutral palettes intentionally stay near neutral.
  late final Color signal = _signal();
  Color _signal() {
    final hsl = HSLColor.fromColor(primary);
    if (hsl.saturation < .045) return primary;
    return hsl
        .withSaturation((hsl.saturation * 1.45 + .08).clamp(0.0, .88))
        .withLightness(isDark ? .75 : .39)
        .toColor();
  }

  late final Color activeFill = Color.lerp(
    isDark ? background : surfaceRaised,
    signal,
    isDark ? .20 : .19,
  )!;
  late final Color activeInk = legibleOn(signal, activeFill, minimum: 5.0);
  late final Color signalInk = Color(
    OrchestellaColorMath.onColorArgb(signal.toARGB32()),
  );

  /// One neutral-density face shared by the gloss and reading scrim. This
  /// follows the selected preset without introducing a second accent hue.
  late final Color glassBody = Color.lerp(
    surface,
    isDark ? Color.lerp(background, Colors.black, .44)! : Colors.white,
    isDark ? .72 : .64,
  )!;

  late final Color featureFill = _featureFill();
  Color _featureFill() {
    final neutral = glassBody;
    final initial = ((surfaceOpacityPercent / 100) * (isDark ? .51 : .48))
        .clamp(isDark ? .35 : .38, 1.0);
    for (var i = 0; i <= 5; i++) {
      final color = neutral.withValues(alpha: initial + (1 - initial) * i / 5);
      final plate = Color.alphaBlend(color, _fieldLimit);
      if (contrastRatio(text, plate) >= 6.5 &&
          contrastRatio(textDim, plate) >= 4.65) {
        return color;
      }
    }
    return surface;
  }

  // Frost scatters the field instead of focusing its edge. Never lower the
  // already contrast-checked base opacity when changing between the two.
  late final Color frostFill = featureFill.withValues(
    alpha: featureFill.a < .84 ? .84 : featureFill.a,
  );

  /// Shared grouped actions read as one continuous grip.
  late final Color grip = Color.lerp(bubble, signal, isDark ? .055 : .035)!;
  late final Color gripInk = legibleOn(text, grip, minimum: 6.5);

  /// Keep control fills opaque so the icons work on any custom wallpaper.
  late final Color bubble = Color.lerp(
    surfaceRaised,
    isDark ? primary : Colors.white,
    isDark ? .035 : .54,
  )!;
  late final Color bubbleInk = legibleOn(text, bubble);
  late final Color bubbleAccent = legibleOn(primary, bubble);
  // Every action gets a real plate below the sheen, including secondary
  // actions on white cards and while shaders are unavailable.
  late final Color tonalAction = Color.lerp(bubble, signal, .12)!;
  late final Color tonalInk = legibleOn(primary, tonalAction, minimum: 5.6);

  bool get hasWallpaper =>
      (backgroundFilePath != null && backgroundFilePath!.isNotEmpty) ||
      (backgroundUri != null && backgroundUri!.isNotEmpty);

  late final Color _cardSurfaceSolid = _computeEffectiveCardSurface(
    hasBackdropArtwork: false,
  );
  late final Color _cardSurfaceArtwork = _computeEffectiveCardSurface(
    hasBackdropArtwork: true,
  );

  /// Surface color adjusted by user's surfaceOpacityPercent while honoring
  /// readability over solid vs wallpaper backdrops. Automatically steps up plate
  /// opacity (to opaque if needed) whenever translucent blending would drop
  /// [text] or [textDim] below WCAG 2.2 AA (4.5:1).
  Color effectiveCardSurface({bool hasBackdropArtwork = false}) =>
      hasBackdropArtwork ? _cardSurfaceArtwork : _cardSurfaceSolid;

  Color _computeEffectiveCardSurface({required bool hasBackdropArtwork}) {
    final baseAlpha = hasBackdropArtwork
        ? (surfaceOpacityPercent / 100.0).clamp(0.55, 1.0)
        : (surfaceOpacityPercent / 100.0) * (isDark ? .55 : .80);
    final scrim = background.withValues(
      alpha: (terminalScrimAlpha / 255.0).clamp(0.32, 0.88),
    );
    final underPlates = <Color>[
      background,
      if (hasBackdropArtwork) Color.alphaBlend(scrim, Colors.white),
      if (hasBackdropArtwork) Color.alphaBlend(scrim, Colors.black),
      if (!hasBackdropArtwork && !pureBlack) ...[
        fieldStart,
        fieldEnd,
        fieldLight,
      ],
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

  final Map<double, bool> _translucentSupportCache = <double, bool>{};

  /// Checks whether translucent glass at [glassAlpha] preserves WCAG 2.2 AA
  /// (>= 4.5:1) for text over the theme backdrop (and scrimmed wallpaper when
  /// present). Also ensures [surfaceOpacityPercent] isn't below safe contrast
  /// against contrasting backdrop extremes when translucent.
  bool supportsTranslucentGlass({required double glassAlpha}) =>
      _translucentSupportCache.putIfAbsent(glassAlpha, () {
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
      });

  final Map<(int, int), Color> _cardInkCache = <(int, int), Color>{};
  final Map<int, Color> _cardWorstPlateCache = <int, Color>{};

  /// Cached worst-case card ink contrast resolver shared by [OpticalSurfaceCard].
  Color cardInk(
    Color preferred, {
    required bool plain,
    required bool art,
    required bool hero,
    required bool plates,
    required bool frosted,
  }) {
    final flags =
        (plain ? 1 : 0) |
        (art ? 2 : 0) |
        (hero ? 4 : 0) |
        (plates ? 8 : 0) |
        (frosted ? 16 : 0);
    return _cardInkCache.putIfAbsent((preferred.toARGB32(), flags), () {
      // Small accent labels (group headings and card actions) need extra
      // contrast after CJK glyph edges blend into the translucent plate.
      final minimum = preferred.toARGB32() == primary.toARGB32() ? 7.0 : 4.5;
      if (plain) return legibleOn(preferred, surface, minimum: minimum);
      final worst = _cardWorstPlateCache.putIfAbsent(flags, () {
        final fill = hero && !art && plates
            ? (frosted ? frostFill : featureFill)
            : effectiveCardSurface(hasBackdropArtwork: art);
        final scrim = background.withValues(
          alpha: (terminalScrimAlpha / 255.0).clamp(.32, .88),
        );
        final bases = <Color>[
          background,
          if (art) Color.alphaBlend(scrim, Colors.white),
          if (art) Color.alphaBlend(scrim, Colors.black),
          if (!art && !pureBlack) ...[fieldStart, fieldEnd, fieldLight],
        ];
        final highlight = Color.alphaBlend(
          signal.withValues(alpha: isDark ? .10 : .07),
          fill,
        );
        final resolvedPlates = <Color>[
          for (final base in bases) Color.alphaBlend(fill, base),
          if (hero)
            for (final base in bases)
              Color.alphaBlend(highlight, Color.alphaBlend(fill, base)),
        ];
        return resolvedPlates.reduce(
          (a, b) => isDark
              ? (a.computeLuminance() >= b.computeLuminance() ? a : b)
              : (a.computeLuminance() <= b.computeLuminance() ? a : b),
        );
      });
      return legibleOn(preferred, worst, minimum: minimum);
    });
  }

  /// WCAG 2.2 AA (>= 4.5:1) primary ink on [primaryContainer].
  late final Color primaryOnContainer = legibleOn(
    primary,
    primaryContainer,
    minimum: 5.5,
  );

  /// WCAG 2.2 AA (>= 4.5:1) primary ink on [surface].
  late final Color primaryOnSurface = legibleOn(primary, surface);

  /// WCAG 2.2 AA (>= 4.5:1) primary ink on [surfaceRaised].
  late final Color primaryOnRaised = legibleOn(primary, surfaceRaised);

  /// WCAG 2.2 SC 1.4.11 (>= 3.0:1) UI control border against [surface].
  late final Color controlBorder = Color(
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

  /// The app's chrome is Simplified Chinese, even when the host shell falls
  /// back to English localizations. Keep Android's Roboto / system CJK font
  /// matching (or the chosen mono face) but request the correct Han variants.
  /// With mixed scripts, split the extra leading above and below each line.
  static const uiLocale = Locale.fromSubtags(
    languageCode: 'zh',
    scriptCode: 'Hans',
    countryCode: 'CN',
  );

  late final roundedActionShape = RoundedRectangleBorder(
    borderRadius: BorderRadius.circular(cornerRadius),
  );
  // Button text can live outside Material's inherited body font.
  late final actionLabel = _type(
    text,
    14,
    FontWeight.w600,
    20 / 14,
  ).copyWith(fontFamily: fontFamily ?? 'Roboto');

  /// Shared default geometry for ordinary actions. Explicit capsule and
  /// circular controls, sliders and segmented rails retain their own shapes.
  late final prism.ButtonThemeData prismButtons = prism.ButtonThemeData(
    icon: prism.ButtonStyle.from(
      minimumSize: const Size.square(48),
      shape: roundedActionShape,
      backgroundColor: tonalAction,
      foregroundColor: tonalInk,
      disabledBackgroundColor: surfaceLow,
      backgroundBuilder: opticalRoundedButtonLayer,
    ),
    filled: prism.ButtonStyle.from(
      disabledBackgroundColor: surfaceRaised,
      backgroundBuilder: opticalRoundedButtonLayer,
    ).merge(_prismActionStyle),
    text: _prismActionStyle,
    outlined:
        const prism.ButtonStyle(side: WidgetStatePropertyAll(BorderSide.none))
            .merge(
              prism.ButtonStyle.from(
                foregroundColor: tonalInk,
                backgroundColor: tonalAction,
                disabledBackgroundColor: surfaceRaised,
                backgroundBuilder: opticalRoundedButtonLayer,
              ),
            )
            .merge(_prismActionStyle),
  );

  late final _prismActionStyle = prism.ButtonStyle.from(
    textStyle: actionLabel,
    // Prism otherwise offsets the icon + label group 4 dp toward the start.
    padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
    minimumSize: const Size(48, 48),
    shape: roundedActionShape,
  );

  // Derive Prism colors from the exact saved tokens, not a second seed.
  late final prism.ThemeData prismTheme = prism.ThemeData(
    scaffoldBackgroundColor: background,
    fontFamily: fontFamily,
    colorScheme: prism.ColorScheme(
      brightness: isDark ? Brightness.dark : Brightness.light,
      primary: signal,
      onPrimary: signalInk,
      primaryContainer: primaryContainer,
      onPrimaryContainer: primaryOnContainer,
      secondary: accent,
      onSecondary: Color(OrchestellaColorMath.onColorArgb(accent.toARGB32())),
      surface: surface,
      onSurface: text,
      onSurfaceVariant: textDim,
      surfaceContainerLowest: background,
      surfaceContainerLow: surfaceLow,
      surfaceContainer: surface,
      surfaceContainerHigh: surfaceRaised,
      surfaceContainerHighest: surfaceFloating,
      outline: controlBorder,
      error: statusError,
      onError: Color(OrchestellaColorMath.onColorArgb(statusError.toARGB32())),
      inverseSurface: text,
      onInverseSurface: surface,
    ),
  );

  ThemeData toMaterialTheme() {
    final brightness = isDark ? Brightness.dark : Brightness.light;
    final scheme = ColorScheme(
      brightness: brightness,
      primary: signal,
      onPrimary: signalInk,
      secondary: accent,
      onSecondary: Color(OrchestellaColorMath.onColorArgb(accent.toARGB32())),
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
      focusColor: focusRing.withValues(alpha: .22),
      iconButtonTheme: IconButtonThemeData(
        style:
            IconButton.styleFrom(
              backgroundColor: tonalAction,
              foregroundColor: tonalInk,
              disabledBackgroundColor: surfaceLow,
              shape: roundedActionShape,
              minimumSize: const Size.square(48),
            ).copyWith(
              alignment: Alignment.center,
              backgroundBuilder: opticalRoundedButtonLayer,
              side: WidgetStateProperty.resolveWith(
                (states) => states.contains(WidgetState.focused)
                    ? BorderSide(color: focusRing, width: 2)
                    : BorderSide.none,
              ),
            ),
      ),
      listTileTheme: ListTileThemeData(
        titleTextStyle: TextStyle(
          fontFamily: fontFamily,
          locale: uiLocale,
          leadingDistribution: TextLeadingDistribution.even,
          height: 1.4,
          letterSpacing: 0,
          color: text,
          fontSize: 15,
          fontWeight: FontWeight.w500,
        ),
        subtitleTextStyle: TextStyle(
          fontFamily: fontFamily,
          locale: uiLocale,
          leadingDistribution: TextLeadingDistribution.even,
          letterSpacing: 0,
          color: textDim,
          fontSize: 13,
          height: 1.45,
        ),
        contentPadding: const EdgeInsets.symmetric(horizontal: 6),
        shape: roundedActionShape,
      ),
      filledButtonTheme: FilledButtonThemeData(
        style: FilledButton.styleFrom(
          textStyle: actionLabel,
          disabledBackgroundColor: surfaceRaised,
          shape: roundedActionShape,
          minimumSize: const Size(48, 48),
          tapTargetSize: MaterialTapTargetSize.padded,
          alignment: Alignment.center,
          padding: const EdgeInsets.symmetric(horizontal: 18, vertical: 9),
          animationDuration: const Duration(milliseconds: 140),
        ).copyWith(backgroundBuilder: opticalRoundedButtonLayer),
      ),
      textButtonTheme: TextButtonThemeData(
        style: TextButton.styleFrom(
          textStyle: actionLabel,
          foregroundColor: primaryOnSurface,
          shape: roundedActionShape,
          minimumSize: const Size(48, 48),
          alignment: Alignment.center,
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 9),
        ),
      ),
      outlinedButtonTheme: OutlinedButtonThemeData(
        style:
            OutlinedButton.styleFrom(
              textStyle: actionLabel,
              foregroundColor: tonalInk,
              backgroundColor: tonalAction,
              disabledBackgroundColor: surfaceRaised,
              shape: roundedActionShape,
              minimumSize: const Size(48, 48),
              tapTargetSize: MaterialTapTargetSize.padded,
              alignment: Alignment.center,
              padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 9),
            ).copyWith(
              backgroundBuilder: opticalRoundedButtonLayer,
              side: WidgetStateProperty.resolveWith(
                (states) => states.contains(WidgetState.focused)
                    ? BorderSide(color: focusRing, width: 2)
                    : BorderSide.none,
              ),
            ),
      ),
      textTheme: TextTheme(
        headlineSmall: _type(text, 22, FontWeight.w700, 1.22),
        titleLarge: _type(text, 19, FontWeight.w700, 1.26),
        titleMedium: _type(text, 15, FontWeight.w600, 1.32),
        titleSmall: _type(text, 14, FontWeight.w500, 1.40),
        bodyLarge: _type(text, 16, FontWeight.w400, 1.5),
        bodyMedium: _type(text, 14, FontWeight.w600, 1.5),
        bodySmall: _type(textDim, 12, FontWeight.w700, 1.38),
        labelLarge: _type(text, 14, FontWeight.w500, 1.32),
        labelMedium: _type(text, 12, FontWeight.w700, 1.35),
        labelSmall: _type(text, 11, FontWeight.w500, 1.3),
      ),
    );
  }

  TextStyle _type(Color color, double size, FontWeight weight, double height) =>
      TextStyle(
        color: color,
        locale: uiLocale,
        fontFamily: fontFamily,
        fontSize: size,
        fontWeight: weight,
        fontFeatures: const [FontFeature.tabularFigures()],
        height: height,
        leadingDistribution: TextLeadingDistribution.even,
        letterSpacing: 0,
      );

  static double contrastRatio(Color fg, Color bg) =>
      OrchestellaColorMath.contrastArgb(fg.toARGB32(), bg.toARGB32());
}

/// Use Prism's touch response without giving every idle control its own
/// backdrop. Its child retains semantics, focus, and the original hit box.
Widget opticalActionLayer(
  BuildContext context,
  Set<WidgetState> states,
  Widget? child,
) {
  final enabled =
      prism.LiquidGlassScope.of(context) &&
      !states.contains(WidgetState.disabled) &&
      !states.contains(WidgetState.focused);
  return prism.ElasticPress(
    enabled: enabled,
    maxGrowth: 1.5,
    maxPull: 0,
    child: child ?? const SizedBox.shrink(),
  );
}

/// Broaden the glass look to regular icon, filled and outlined actions without
/// continually sampling the background behind every stationary button.
Widget opticalRoundedButtonLayer(
  BuildContext context,
  Set<WidgetState> states,
  Widget? child,
) {
  final content = child ?? const SizedBox.shrink();
  final theme = OpticalTheme.of(context);
  if (states.contains(WidgetState.disabled) ||
      states.contains(WidgetState.focused) ||
      theme.pureBlack ||
      !OpticalTheme.platesOf(context) ||
      OpticalTheme.plainSurfacesOf(context)) {
    return content;
  }
  final face = DecoratedBox(
    decoration: BoxDecoration(
      borderRadius: BorderRadius.circular(theme.cornerRadius),
      gradient: LinearGradient(
        begin: Alignment.topCenter,
        end: Alignment.bottomCenter,
        colors: [
          Colors.white.withValues(alpha: theme.isDark ? .10 : .16),
          Colors.transparent,
        ],
        stops: const [0, .69],
      ),
    ),
    child: content,
  );
  if (states.contains(WidgetState.pressed) &&
      prism.LiquidGlassScope.of(context) &&
      !OpticalTheme.motionOff(context)) {
    return prism.LiquidGlassGroup(
      child: prism.LiquidGlass(
        borderRadius: BorderRadius.circular(theme.cornerRadius),
        style: prism.LiquidGlassStyle.lens(prism.Theme.of(context).colorScheme),
        pressed: true,
        child: face,
      ),
    );
  }
  return face;
}

/// Adjacent actions share a quiet backing inside their parent plate. Never
/// stack another beveled contour or shadow above the card's glass.
class OpticalGrip extends StatelessWidget {
  const OpticalGrip({super.key, required this.child});
  final Widget child;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    return DecoratedBox(
      decoration: BoxDecoration(
        color: theme.grip,
        borderRadius: BorderRadius.circular(theme.cornerRadius),
        border: MediaQuery.highContrastOf(context)
            ? Border.all(color: theme.controlBorder)
            : null,
      ),
      child: child,
    );
  }
}

class OpticalTheme extends InheritedWidget {
  const OpticalTheme({
    super.key,
    required this.data,
    required super.child,
    this.preferPlainSurfaces = false,
    this.artworkVisible,
    this.plateTransmission = true,
    this.frosted = false,
    this.reduceMotion = false,
  });

  final bool preferPlainSurfaces;
  final bool reduceMotion;
  final bool plateTransmission;
  final bool frosted;
  static bool brilliantOf(BuildContext context) {
    final optical = context.dependOnInheritedWidgetOfExactType<OpticalTheme>();
    return optical != null &&
        optical.plateTransmission &&
        !optical.frosted &&
        !optical.data.pureBlack &&
        !optical.preferPlainSurfaces &&
        !(MediaQuery.maybeHighContrastOf(context) ?? false);
  }

  static bool frostedOf(BuildContext context) =>
      context.dependOnInheritedWidgetOfExactType<OpticalTheme>()?.frosted ??
      false;
  static bool platesOf(BuildContext context) =>
      context
          .dependOnInheritedWidgetOfExactType<OpticalTheme>()
          ?.plateTransmission ??
      true;

  static bool motionOff(BuildContext context) =>
      (context
              .dependOnInheritedWidgetOfExactType<OpticalTheme>()
              ?.reduceMotion ??
          false) ||
      MediaQuery.disableAnimationsOf(context);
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
      (MediaQuery.maybeHighContrastOf(context) ?? false);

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
      oldWidget.artworkVisible != artworkVisible ||
      oldWidget.plateTransmission != plateTransmission ||
      oldWidget.frosted != frosted ||
      oldWidget.reduceMotion != reduceMotion;
}
