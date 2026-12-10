import 'dart:math' as math;

import 'package:material_ui/material_ui.dart';

import '../theme/optical_tokens.dart';

/// Machined Precision Optical Workbench card surface with directional 1px
/// specular top-left rim bevel and optional upper-right hero accent micro-dots.
class OpticalSurfaceCard extends StatelessWidget {
  const OpticalSurfaceCard({
    super.key,
    required this.child,
    this.padding = const EdgeInsets.all(16),
    this.borderRadius,
    this.emphasized = false,
    this.heroHighlight = false,
    this.backgroundColor,
    this.hasBackdropArtwork = false,
  });

  final Widget child;
  final EdgeInsetsGeometry padding;
  final double? borderRadius;
  final bool emphasized;
  final bool heroHighlight;
  final Color? backgroundColor;
  final bool hasBackdropArtwork;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final radius = borderRadius ?? theme.cornerRadius;
    final fill =
        backgroundColor ??
        theme.effectiveCardSurface(hasBackdropArtwork: hasBackdropArtwork);

    return ClipRRect(
      borderRadius: BorderRadius.circular(radius),
      child: CustomPaint(
        painter: _OpticalCardPainter(
          fill: fill,
          primary: theme.primary,
          ink: theme.text,
          isDark: theme.isDark,
          pureBlack: theme.pureBlack,
          emphasized: emphasized,
          heroHighlight: heroHighlight,
        ),
        foregroundPainter: _OpticalDirectionalRimPainter(
          radius: radius,
          isDark: theme.isDark,
          pureBlack: theme.pureBlack,
          emphasized: emphasized,
          borderColor: theme.rimBorder,
        ),
        child: Padding(padding: padding, child: child),
      ),
    );
  }
}

class _OpticalCardPainter extends CustomPainter {
  const _OpticalCardPainter({
    required this.fill,
    required this.primary,
    required this.ink,
    required this.isDark,
    required this.pureBlack,
    required this.emphasized,
    required this.heroHighlight,
  });

  final Color fill;
  final Color primary;
  final Color ink;
  final bool isDark;
  final bool pureBlack;
  final bool emphasized;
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

    // Subtle precision micro-dot constellation in the upper-right halo.
    const step = 12.0;
    const baseDotRadius = 1.0;
    final originX = size.width * 0.96;
    final originY = size.height * 0.08;
    final reach = math.max(size.width * 0.62, 1.0);
    final peakAlpha = pureBlack ? 0.14 : (isDark ? 0.20 : 0.16);
    final dotPaint = Paint()..style = PaintingStyle.fill;

    for (var y = step * 0.6; y < size.height * 0.68; y += step) {
      for (var x = size.width * 0.36; x < size.width - step * 0.4; x += step) {
        final dist = math.sqrt(
          (x - originX) * (x - originX) + (y - originY) * (y - originY),
        );
        final distNorm = dist / reach;
        if (distNorm < 1.0) {
          final falloff = (1.0 - distNorm) * (1.0 - distNorm);
          final color = Color.lerp(
            ink,
            primary,
            (1.0 - distNorm).clamp(0.0, 1.0),
          )!;
          dotPaint.color = color.withValues(alpha: peakAlpha * falloff);
          canvas.drawCircle(
            Offset(x, y),
            baseDotRadius * (0.75 + 0.50 * falloff),
            dotPaint,
          );
        }
      }
    }
  }

  @override
  bool shouldRepaint(covariant _OpticalCardPainter oldDelegate) =>
      oldDelegate.fill != fill ||
      oldDelegate.primary != primary ||
      oldDelegate.ink != ink ||
      oldDelegate.isDark != isDark ||
      oldDelegate.pureBlack != pureBlack ||
      oldDelegate.emphasized != emphasized ||
      oldDelegate.heroHighlight != heroHighlight;
}

class _OpticalDirectionalRimPainter extends CustomPainter {
  const _OpticalDirectionalRimPainter({
    required this.radius,
    required this.isDark,
    required this.pureBlack,
    required this.emphasized,
    required this.borderColor,
  });

  final double radius;
  final bool isDark;
  final bool pureBlack;
  final bool emphasized;
  final Color borderColor;

  @override
  void paint(Canvas canvas, Size size) {
    if (size.isEmpty) return;
    final rect = Offset.zero & size;
    final rrect = RRect.fromRectAndRadius(
      rect.deflate(0.5),
      Radius.circular(math.max(0.0, radius - 0.5)),
    );

    // Base hairline border.
    canvas.drawRRect(
      rrect,
      Paint()
        ..style = PaintingStyle.stroke
        ..strokeWidth = 1.0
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
      oldDelegate.borderColor != borderColor;
}
