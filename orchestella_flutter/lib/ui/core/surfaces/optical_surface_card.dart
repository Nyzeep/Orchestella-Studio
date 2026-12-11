import 'dart:math' as math;

import 'package:material_ui/material_ui.dart';

import '../theme/optical_tokens.dart';

/// Machined Precision Optical Workbench card surface with directional 1px
/// specular top-left rim bevel and optional, static directional light on the hero.
class OpticalSurfaceCard extends StatelessWidget {
  const OpticalSurfaceCard({
    super.key,
    required this.child,
    this.padding = const EdgeInsets.all(16),
    this.borderRadius,
    this.emphasized = false,
    this.heroHighlight = false,
    this.focused = false,
    this.backgroundColor,
    this.hasBackdropArtwork = false,
  });

  final Widget child;
  final EdgeInsetsGeometry padding;
  final double? borderRadius;
  final bool emphasized;
  final bool heroHighlight;
  final bool focused;
  final Color? backgroundColor;
  final bool hasBackdropArtwork;

  // Keep label ink legible across the actual paint stack. The source bitmap
  // can be arbitrary, so bound it with the two extremes after the real scrim.
  static Color inkOnCard(
    BuildContext context,
    Color preferred, {
    bool hero = false,
  }) {
    final theme = OpticalTheme.of(context);
    if (OpticalTheme.plainSurfacesOf(context)) {
      return OpticalThemeData.legibleOn(preferred, theme.surface);
    }
    final art = OpticalTheme.artworkOf(context, fallback: theme.hasWallpaper);
    final fill = theme.effectiveCardSurface(hasBackdropArtwork: art);
    final scrim = theme.background.withValues(
      alpha: (theme.terminalScrimAlpha / 255.0).clamp(.32, .88),
    );
    final bases = [
      theme.background,
      if (art) Color.alphaBlend(scrim, Colors.white),
      if (art) Color.alphaBlend(scrim, Colors.black),
      if (!art && !theme.pureBlack)
        Color.alphaBlend(
          theme.primary.withValues(alpha: theme.isDark ? .065 : .055),
          theme.background,
        ),
    ];
    final highlight = Color.alphaBlend(
      theme.primary.withValues(
        alpha: theme.pureBlack ? .10 : (theme.isDark ? .16 : .10),
      ),
      fill,
    );
    final plates = [for (final base in bases) Color.alphaBlend(fill, base)];
    if (hero) {
      plates.addAll([
        for (final base in bases)
          Color.alphaBlend(highlight, Color.alphaBlend(fill, base)),
      ]);
    }
    // Endpoint luminance bounds every intermediate scrim/gradient sample.
    final worst = plates.reduce(
      (a, b) => theme.isDark
          ? (a.computeLuminance() >= b.computeLuminance() ? a : b)
          : (a.computeLuminance() <= b.computeLuminance() ? a : b),
    );
    return OpticalThemeData.legibleOn(preferred, worst);
  }

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final radius = borderRadius ?? theme.cornerRadius;
    final plain = OpticalTheme.plainSurfacesOf(context);
    final fill = plain
        ? (backgroundColor == null
              ? theme.surface
              : Color.alphaBlend(backgroundColor!, theme.surface))
        : backgroundColor ??
              theme.effectiveCardSurface(
                hasBackdropArtwork: OpticalTheme.artworkOf(
                  context,
                  fallback: hasBackdropArtwork,
                ),
              );

    return ClipRRect(
      borderRadius: BorderRadius.circular(radius),
      child: CustomPaint(
        painter: _OpticalCardPainter(
          fill: fill,
          primary: theme.primary,
          isDark: theme.isDark,
          pureBlack: theme.pureBlack,
          heroHighlight: heroHighlight && !plain,
        ),
        foregroundPainter: _OpticalDirectionalRimPainter(
          radius: radius,
          isDark: theme.isDark,
          pureBlack: theme.pureBlack,
          emphasized: emphasized,
          borderColor: focused ? theme.focusRing : theme.rimBorder,
          focused: focused,
        ),
        child: Material(
          type: MaterialType.transparency,
          child: Padding(padding: padding, child: child),
        ),
      ),
    );
  }
}

class _OpticalCardPainter extends CustomPainter {
  const _OpticalCardPainter({
    required this.fill,
    required this.primary,
    required this.isDark,
    required this.pureBlack,
    required this.heroHighlight,
  });

  final Color fill;
  final Color primary;
  final bool isDark;
  final bool pureBlack;
  final bool heroHighlight;

  @override
  void paint(Canvas canvas, Size size) {
    final rect = Offset.zero & size;
    canvas.drawRect(rect, Paint()..color = fill);

    if (!heroHighlight || size.isEmpty) return;

    // Subtle upper-right active-theme primary radial glow (matches after-v2
    // WorkspaceHeroLight; NEVER a muddy unrelated color blob).
    final highlightAlpha = pureBlack ? 0.10 : (isDark ? 0.16 : 0.10);
    final highlightColor = Color.alphaBlend(
      primary.withValues(alpha: highlightAlpha),
      fill,
    );
    final lightPaint = Paint()
      ..shader = RadialGradient(
        center: const Alignment(0.88, -0.88),
        radius: 1.05,
        colors: [highlightColor, fill.withValues(alpha: 0.0)],
      ).createShader(rect);
    canvas.drawRect(rect, lightPaint);
  }

  @override
  bool shouldRepaint(covariant _OpticalCardPainter oldDelegate) =>
      oldDelegate.fill != fill ||
      oldDelegate.primary != primary ||
      oldDelegate.isDark != isDark ||
      oldDelegate.pureBlack != pureBlack ||
      oldDelegate.heroHighlight != heroHighlight;
}

class _OpticalDirectionalRimPainter extends CustomPainter {
  const _OpticalDirectionalRimPainter({
    required this.radius,
    required this.isDark,
    required this.pureBlack,
    required this.emphasized,
    required this.borderColor,
    this.focused = false,
  });

  final double radius;
  final bool isDark;
  final bool pureBlack;
  final bool emphasized;
  final Color borderColor;
  final bool focused;

  @override
  void paint(Canvas canvas, Size size) {
    if (size.isEmpty) return;
    final rect = Offset.zero & size;
    final rrect = RRect.fromRectAndRadius(
      rect.deflate(focused ? 1.0 : 0.5),
      Radius.circular(math.max(0.0, radius - (focused ? 1.0 : 0.5))),
    );

    // Base hairline border (or 2dp high-contrast WCAG focus ring when focused).
    canvas.drawRRect(
      rrect,
      Paint()
        ..style = PaintingStyle.stroke
        ..strokeWidth = focused ? 2.2 : 1.0
        ..color = borderColor,
    );

    // Directional top-left optical specular rim + soft bottom-right counter edge.
    final topAlpha = !isDark
        ? (emphasized ? 0.86 : 0.72)
        : (pureBlack ? (emphasized ? 0.22 : 0.14) : (emphasized ? 0.24 : 0.14));
    final bottomAlpha = !isDark
        ? (emphasized ? 0.10 : 0.07)
        : (pureBlack ? (emphasized ? 0.08 : 0.05) : (emphasized ? 0.22 : 0.14));

    final bevelPaint = Paint()
      ..style = PaintingStyle.stroke
      ..strokeWidth = 1.2
      ..shader = LinearGradient(
        begin: Alignment.topLeft,
        end: Alignment.bottomRight,
        stops: const [0.0, 0.45, 1.0],
        colors: [
          Colors.white.withValues(alpha: topAlpha),
          Colors.transparent,
          Colors.black.withValues(alpha: bottomAlpha),
        ],
      ).createShader(rect);
    canvas.drawRRect(rrect, bevelPaint);
  }

  @override
  bool shouldRepaint(covariant _OpticalDirectionalRimPainter oldDelegate) =>
      oldDelegate.radius != radius ||
      oldDelegate.isDark != isDark ||
      oldDelegate.pureBlack != pureBlack ||
      oldDelegate.emphasized != emphasized ||
      oldDelegate.borderColor != borderColor ||
      oldDelegate.focused != focused;
}
