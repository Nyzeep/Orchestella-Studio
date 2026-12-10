import 'dart:io';
import 'dart:math' as math;
import 'dart:ui' as ui;

import 'package:material_ui/material_ui.dart';

import '../theme/optical_tokens.dart';

/// Backdrop visual style selectable in the Theme & Material Studio.
enum OpticalBackdropMode { dotMatrix, solid, wallpaper }

/// Static, low-cost precision optical dot-matrix & optional wallpaper backdrop
/// wrapped in a dedicated [RepaintBoundary] so idle pages perform 0 repaints.
class OpticalWorkbenchBackdrop extends StatelessWidget {
  const OpticalWorkbenchBackdrop({
    super.key,
    this.mode = OpticalBackdropMode.dotMatrix,
    this.wallpaperBlurSigma = 0.0,
    this.previewWallpaperAsset,
  });

  final OpticalBackdropMode mode;
  final double wallpaperBlurSigma;

  /// Optional bundled image asset used for Theme Studio wallpaper preview / tests
  /// when no Android SAF file is picked yet.
  final String? previewWallpaperAsset;

  @override
  Widget build(BuildContext context) {
    final theme = OpticalTheme.of(context);
    final filePath = theme.backgroundFilePath;
    final hasRealFile =
        filePath != null && filePath.isNotEmpty && File(filePath).existsSync();
    final showWallpaper =
        mode == OpticalBackdropMode.wallpaper ||
        (hasRealFile && mode != OpticalBackdropMode.solid);

    Widget? wallpaperLayer;
    if (showWallpaper) {
      Widget? imageWidget;
      if (hasRealFile) {
        imageWidget = Image.file(
          File(filePath),
          fit: BoxFit.cover,
          width: double.infinity,
          height: double.infinity,
          errorBuilder: (_, _, _) => const SizedBox.shrink(),
        );
      } else if (previewWallpaperAsset != null) {
        imageWidget = Image.asset(
          previewWallpaperAsset!,
          fit: BoxFit.cover,
          width: double.infinity,
          height: double.infinity,
        );
      }
      if (imageWidget != null) {
        if (wallpaperBlurSigma > 0.2) {
          imageWidget = ImageFiltered(
            imageFilter: ui.ImageFilter.blur(
              sigmaX: wallpaperBlurSigma,
              sigmaY: wallpaperBlurSigma,
            ),
            child: imageWidget,
          );
        }
        // Adaptive contrast scrim ensures >= 4.5:1 legibility even over bright wallpapers.
        final scrimAlpha = (theme.terminalScrimAlpha / 255.0).clamp(0.32, 0.88);
        wallpaperLayer = Stack(
          fit: StackFit.expand,
          children: [
            imageWidget,
            ColoredBox(color: theme.background.withValues(alpha: scrimAlpha)),
          ],
        );
      }
    }

    return RepaintBoundary(
      child: Stack(
        fit: StackFit.expand,
        children: [
          ColoredBox(color: theme.background),
          ?wallpaperLayer,
          if (mode != OpticalBackdropMode.solid)
            CustomPaint(
              key: const ValueKey('optical_dot_matrix_backdrop'),
              painter: _StaticDotMatrixPainter(
                primary: theme.primary,
                accent: theme.accent,
                ink: theme.text,
                isDark: theme.isDark,
                pureBlack: theme.pureBlack,
                subdued: wallpaperLayer != null,
              ),
            ),
        ],
      ),
    );
  }
}

class _StaticDotMatrixPainter extends CustomPainter {
  const _StaticDotMatrixPainter({
    required this.primary,
    required this.accent,
    required this.ink,
    required this.isDark,
    required this.pureBlack,
    required this.subdued,
  });

  final Color primary;
  final Color accent;
  final Color ink;
  final bool isDark;
  final bool pureBlack;
  final bool subdued;

  @override
  void paint(Canvas canvas, Size size) {
    if (size.isEmpty) return;

    // Subtle top-right ambient halo in active theme primary (matches after-v2).
    final haloAlpha = subdued
        ? 0.06
        : (!isDark ? 0.10 : (pureBlack ? 0.07 : 0.13));
    final haloRect = Rect.fromLTWH(0, 0, size.width, size.height * 0.62);
    final haloPaint = Paint()
      ..shader = RadialGradient(
        center: const Alignment(0.76, -0.82),
        radius: 1.05,
        colors: [
          primary.withValues(alpha: haloAlpha),
          primary.withValues(alpha: 0.0),
        ],
      ).createShader(haloRect);
    canvas.drawRect(haloRect, haloPaint);

    // Precision static dot-matrix constellation dissolving cleanly toward dock.
    const pitch = 18.0;
    const baseRadius = 1.1;
    const boostRadius = 0.72;
    final baseAlpha = subdued
        ? 0.06
        : (!isDark ? 0.11 : (pureBlack ? 0.09 : 0.13));
    final crestBoost = subdued
        ? 0.10
        : (!isDark ? 0.18 : (pureBlack ? 0.16 : 0.22));

    final fieldHeight = size.height * 0.62;
    final cols = (size.width / pitch).floor();
    final dotPaint = Paint()..style = PaintingStyle.fill;

    for (var y = pitch * 0.5; y <= fieldHeight; y += pitch) {
      final vNorm = (y / fieldHeight).clamp(0.0, 1.0);
      final verticalMask = (1.0 - vNorm * vNorm).clamp(0.0, 1.0);
      if (verticalMask <= 0.02) continue;

      for (var c = 0; c <= cols; c++) {
        final x = pitch * 0.5 + c * pitch;
        final uNorm = (x / size.width).clamp(0.0, 1.0);
        // Frozen diagonal optical focus band (static, zero continuous repaints).
        final diag = uNorm * 0.65 + vNorm * 0.35;
        final delta = diag - 0.34;
        final wave = math.exp(-delta * delta * 22.0);
        final alpha = ((baseAlpha + crestBoost * wave) * verticalMask).clamp(
          0.0,
          0.46,
        );
        if (alpha <= 0.01) continue;

        final accentMix = Color.lerp(
          primary,
          accent,
          (uNorm * 0.5 + vNorm * 0.5).clamp(0.0, 1.0),
        )!;
        final dotColor = Color.lerp(
          ink,
          accentMix,
          (0.22 + 0.78 * wave).clamp(0.0, 1.0),
        )!;
        dotPaint.color = dotColor.withValues(alpha: alpha);
        canvas.drawCircle(
          Offset(x, y),
          baseRadius + boostRadius * wave * verticalMask,
          dotPaint,
        );
      }
    }
  }

  @override
  bool shouldRepaint(covariant _StaticDotMatrixPainter oldDelegate) =>
      oldDelegate.primary != primary ||
      oldDelegate.accent != accent ||
      oldDelegate.ink != ink ||
      oldDelegate.isDark != isDark ||
      oldDelegate.pureBlack != pureBlack ||
      oldDelegate.subdued != subdued;
}
